package org.simplemodeling.textus.ai.runtime

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import io.circe.{Json, JsonObject}
import io.circe.parser.parse
import org.goldenport.Consequence
import org.goldenport.cncf.admission.{ConcurrencyGrant, ConcurrencyScopeId, ScopedConcurrencyAdmission}
import org.goldenport.cncf.component.Component
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.mcp.client.{McpClientInvocation, McpClientService, McpClientSocket, McpServerSetId}
import org.goldenport.cncf.operationtool.{OperationToolInvocation, OperationToolService, OperationToolSetId, OperationToolSocket}
import org.goldenport.cncf.spi.{SpiContract, SpiProvider, SpiSelection}
import org.goldenport.cncf.spi.ai.runner.*
import org.goldenport.observation.Taxonomy
import org.goldenport.protocol.{Property, Request}
import org.goldenport.protocol.operation.OperationResponse
import org.goldenport.record.Record
import org.slf4j.LoggerFactory
import org.simplemodeling.model.value.MessageRole
import org.simplemodeling.textus.ai.provider.claude.{ClaudeCodeStructuredExecution, ClaudeFileWorkOrder}
import org.simplemodeling.textus.airuntime.ai.{ChatRequest, ChatResponse, GenerateRequest, GenerateResponse, Message}

/*
 * CNCF AI runner SPI adapter for the Textus AI runtime bindings.
 *
 * The provider resolves existing generate/chat bindings lazily, so the SPI is
 * an additional publication surface and does not replace the public component
 * operations.
 *
 * @since   Jul.  2, 2026
 *  version Aug. 21, 2026
 *  version Oct. 18, 2026
 *  version Nov. 23, 2026
 * @version Dec. 16, 2026
 * @author  ASAMI, Tomoharu
 */
final class TextusAiRunner(
  provider: TextusAiRunnerProvider,
  selection: SpiSelection,
  profiles: AiProfileConfig = AiProfileConfig.empty,
  callerObservation: Boolean = false
) extends AiRunner with AiGenericTaskCapability {
  private val _log = LoggerFactory.getLogger(classOf[TextusAiRunner])
  import TextusAiRecordProjection.*

  def runGeneric(request: AiGenericTaskRequest, encoder: AiGenericTaskEncoder)
      (using ExecutionContext): AiGenericTaskOutcome =
    AiTaskRunner._run_public_generic(request, encoder, provider.genericBinding, profiles)

  def dispatchTask(request: AiDispatchContract.Intent, encoder: AiDispatchContract.Encoder)
      (using ExecutionContext): Consequence[AiDispatchContract.Outcome] =
    AiDispatchContract._execute_c(request, encoder, profiles, provider.genericBinding)

  def generate(req: AiGenerateRequest)(using ExecutionContext): Consequence[AiGenerateResponse] =
    _effective_resolution(req.requirement).flatMap { resolution =>
      val maxtokens = resolution.maxTokens(req.maxTokens)
      val inputestimate = AiInputTokenEstimator.generate(req.prompt)
      val primaryproperties = _request_properties(req.properties, resolution)
      val policymetadata = resolution.executionMetadata(
        maxtokens,
        primaryproperties,
        inputEstimate = Some(inputestimate)
      )
      _with_generate_calltree(req, resolution.requirement, maxtokens, policymetadata) {
        for {
          _ <- _validate_external_cncf_evidence_strategy(req, resolution)
          _ <- resolution.policy.validateInputBudget(inputestimate)
          costadmission <- if (resolution.operationalStrategy.isEmpty)
            resolution.costAdmissionC(inputestimate, maxtokens)
          else
            Consequence.success(None)
          _ <- if (resolution.operationalStrategy.isEmpty)
            resolution.policy.validateCostBudget(costadmission)
          else
            Consequence.unit
          _ <- resolution.policy.validateGenerate(primaryproperties)
          response <- _with_concurrency_admission_c(resolution) {
            resolution.operationalStrategy match {
              case Some(strategy) =>
                _generate_with_operational_strategy(
                  req,
                  resolution,
                  strategy,
                  inputestimate
                )
              case None =>
                _generate_once(
                  req,
                  resolution,
                  req.prompt,
                  policymetadata,
                  inputestimate,
                  costadmission
                )
            }
          }
        } yield response
      }
    }

  /* Application-composed CNCF evidence must never re-enter a runner-owned tool loop. */
  private def _validate_external_cncf_evidence_strategy(
    req: AiGenerateRequest,
    resolution: AiProfileResolution
  ): Consequence[Unit] =
    if (
      req.metadata.get("cncf.evidence.composed").contains("true") &&
      resolution.operationalStrategy.exists { strategy =>
        strategy.primary.mcpServerSet.nonEmpty || strategy.primary.operationToolSet.nonEmpty
      }
    )
      Consequence.configurationInvalid(
        "Application-composed CNCF evidence cannot use a Textus AI Operation/MCP tool strategy."
      )
    else
      Consequence.unit

  private def _generate_once(
    req: AiGenerateRequest,
    resolution: AiProfileResolution,
    prompt: String,
    policyMetadata: Map[String, String],
    inputEstimate: AiInputTokenEstimate,
    costAdmission: Option[AiCostAdmission]
  )(using ExecutionContext): Consequence[_Accounted[AiGenerateResponse]] =
    _generate_raw(req, resolution, prompt).map { response =>
      _to_ai_generate_response(
        req,
        response,
        resolution.requirement,
        policyMetadata,
        inputEstimate,
        resolution,
        costAdmission
      )
    }

  private def _generate_raw(
    req: AiGenerateRequest,
    resolution: AiProfileResolution,
    prompt: String
  )(using ExecutionContext): Consequence[GenerateResponse] = {
    val effective = _effective_selection(resolution.requirement)
    val properties = _request_properties(req.properties, resolution)
    for {
      _ <- AiProviderAdmission.validate(effective, properties)
      service <- provider.generateService(effective)
      response <- service.generate(GenerateRequest(
        prompt = prompt,
        temperature = req.temperature,
        maxTokens = resolution.maxTokens(req.maxTokens),
        properties = properties
      ))
      _ <- AiExecutionFacts.validateMaxOutputTokens(
        effective,
        resolution.maxTokens(req.maxTokens),
        response.metadata
      )
      _ <- AiExecutionFacts.validateMaxReasoningTokens(
        effective,
        resolution.policy.maxReasoningTokens,
        response.metadata
      )
    } yield response
  }

  private def _generate_raw_attempt(
    req: AiGenerateRequest,
    resolution: AiProfileResolution,
    prompt: String
  )(using ExecutionContext): Either[(org.goldenport.Conclusion, AiAttemptFailureClass), GenerateResponse] = {
    val effective = _effective_selection(resolution.requirement)
    val properties = _request_properties(req.properties, resolution)
    AiProviderAdmission.validate(effective, properties) match {
      case Consequence.Failure(conclusion) =>
        Left(conclusion -> AiAttemptFailureClass.Capability)
      case Consequence.Success(_) =>
        provider.generateService(effective) match {
          case Consequence.Failure(conclusion) =>
            Left(conclusion -> AiAttemptFailureClass.Capability)
          case Consequence.Success(service) =>
            service.generate(GenerateRequest(
              prompt = prompt,
              temperature = req.temperature,
              maxTokens = resolution.maxTokens(req.maxTokens),
              properties = properties
            )) match {
              case Consequence.Failure(conclusion) =>
                Left(conclusion -> AiAttemptFailureClass.fromConclusion(conclusion))
              case Consequence.Success(response) =>
                val limits = for {
                  _ <- AiExecutionFacts.validateMaxOutputTokens(
                    effective,
                    resolution.maxTokens(req.maxTokens),
                    response.metadata
                  )
                  _ <- AiExecutionFacts.validateMaxReasoningTokens(
                    effective,
                    resolution.policy.maxReasoningTokens,
                    response.metadata
                  )
                } yield ()
                limits match {
                  case Consequence.Success(_) => Right(response)
                  case Consequence.Failure(conclusion) =>
                    Left(conclusion -> AiAttemptFailureClass.ResourceLimit)
                }
            }
        }
    }
  }

  private def _generate_with_operational_strategy(
    req: AiGenerateRequest,
    resolution: AiProfileResolution,
    strategy: AiOperationalStrategy,
    inputEstimate: AiInputTokenEstimate
  )(using ExecutionContext): Consequence[_Accounted[AiGenerateResponse]] = {
    val started = System.nanoTime()
    var attempts = Vector.empty[AiAttemptFact]
    var attemptindex = 0
    var repairs = 0
    var escalationreason: Option[String] = None
    var lastfailure = AiAttemptFailureClass.Unknown

    def _invoke_(
      execution: AiRuntimeExecution,
      stage: String,
      prompt: String,
      rateschedule: Option[AiRateSchedule] = resolution.rateSchedule
    ): Consequence[(GenerateResponse, AiProfileResolution, Option[AiCostAdmission])] = {
      attemptindex += 1
      val executionresolution = resolution.forExecution(execution).copy(rateSchedule = rateschedule)
      val admission = for {
        value <- executionresolution.costAdmissionC(
          inputEstimate,
          executionresolution.maxTokens(req.maxTokens)
        )
        _ <- executionresolution.policy.validateCostBudget(value)
      } yield value
      admission match {
        case Consequence.Failure(conclusion) =>
          lastfailure = AiAttemptFailureClass.Admission
          attempts = attempts :+ AiAttemptFact(attemptindex, execution.provider, stage, "failure")
          Consequence.Failure(conclusion)
        case Consequence.Success(costadmission) => _generate_raw_attempt(req, executionresolution, prompt) match {
          case Right(response) =>
            attempts = attempts :+ AiAttemptFact(attemptindex, execution.provider, stage, "success")
            Consequence.success((response, executionresolution, costadmission))
          case Left((conclusion, failure)) =>
            lastfailure = failure
            val exceptionclass = conclusion.getException
              .map(_.getClass.getName)
              .getOrElse("none")
            val safelog =
              s"AI provider failure: provider=${execution.provider} class=${failure.id} " +
                s"reason=${AiAttemptFailureClass.safeReason(conclusion)} " +
                s"status=${conclusion.status.webCode.code} exception=$exceptionclass"
            if (failure == AiAttemptFailureClass.Unknown)
              _log.warn(safelog)
            else
              _log.debug(safelog)
            attempts = attempts :+ AiAttemptFact(attemptindex, execution.provider, stage, "failure")
            Consequence.Failure(conclusion)
        }
      }
    }

    def _primary_candidate_(
      prompt: String
    ): Consequence[(GenerateResponse, AiProfileResolution, Option[AiCostAdmission])] =
      if (repairs > 0)
        _invoke_(strategy.primary, "repair", prompt)
      else
        strategy.kind match {
          case AiOperationalStrategyKind.Decomposed =>
            _invoke_(
              strategy.primary,
              "decompose",
              s"Decompose the following task into a concise execution plan. Do not answer the task yet.\n\n$prompt"
            ).flatMap { case (plan, _, _) =>
              _invoke_(
                strategy.primary,
                "compose",
                s"Complete the original task using the plan below. Return only the requested final artifact.\n\n" +
                  s"Plan:\n${plan.text}\n\nOriginal task:\n$prompt"
              )
            }
          case AiOperationalStrategyKind.CandidateRanking =>
            for {
              first <- _invoke_(strategy.primary, "candidate-1", prompt)
              second <- _invoke_(strategy.primary, "candidate-2", prompt)
              ranked <- _invoke_(
                strategy.primary,
                "rank",
                s"Choose and improve the better candidate for the original task. Return only the final artifact.\n\n" +
                  s"Candidate 1:\n${first._1.text}\n\nCandidate 2:\n${second._1.text}\n\nOriginal task:\n$prompt"
              )
            } yield ranked
          case AiOperationalStrategyKind.ToolGrounded
              if strategy.primary.mcpServerSet.nonEmpty || strategy.primary.operationToolSet.nonEmpty =>
            _invoke_tool_grounded_(strategy.primary, "tool-grounded", prompt)
          case AiOperationalStrategyKind.ToolGrounded
              if strategy.primary.tools.isEmpty =>
            Consequence.configurationInvalid(
              "Tool-grounded AI strategy requires a runtime-owned Operation tool set or MCP server set."
            )
          case AiOperationalStrategyKind.PromptGrounded
              if strategy.primary.mcpServerSet.nonEmpty || strategy.primary.operationToolSet.nonEmpty =>
            _invoke_prompt_grounded_(strategy.primary, "prompt-grounded", prompt)
          case AiOperationalStrategyKind.PromptGrounded =>
            Consequence.configurationInvalid(
              "Prompt-grounded AI strategy requires a runtime-owned Operation tool set or MCP server set."
            )
          case _ =>
            _invoke_(strategy.primary, "initial", prompt)
        }

    def _invoke_tool_grounded_(
      execution: AiRuntimeExecution,
      stage: String,
      prompt: String
    ): Consequence[(GenerateResponse, AiProfileResolution, Option[AiCostAdmission])] = {
      attemptindex += 1
      val executionresolution = resolution.forExecution(execution)
      val admission = for {
        aggregateoutput <- ToolOrchestrator.admissionMaxOutputTokensC(
          executionresolution.maxTokens(req.maxTokens)
        )
        value <- executionresolution.costAdmissionC(
          ToolOrchestrator.admissionInputEstimate(
            inputEstimate,
            executionresolution.maxTokens(req.maxTokens)
          ),
          aggregateoutput
        )
        _ <- executionresolution.policy.validateCostBudget(value)
      } yield value
      admission match {
        case Consequence.Failure(conclusion) =>
          lastfailure = AiAttemptFailureClass.Admission
          attempts = attempts :+ AiAttemptFact(attemptindex, execution.provider, stage, "failure")
          Consequence.Failure(conclusion)
        case Consequence.Success(costadmission) =>
          (execution.mcpServerSet, execution.operationToolSet) match {
            case (None, None) =>
              lastfailure = AiAttemptFailureClass.Capability
              attempts = attempts :+ AiAttemptFact(attemptindex, execution.provider, stage, "failure")
              Consequence.configurationInvalid("Tool-grounded execution has no admitted tool set")
            case (mcpserverset, operationtoolset) =>
              provider.generateWithToolsC(
                _effective_selection(executionresolution.requirement),
                mcpserverset,
                operationtoolset,
                prompt,
                req.temperature,
                executionresolution.maxTokens(req.maxTokens),
                _request_properties(req.properties, executionresolution)
              ) match {
                case Consequence.Success(response) =>
                  attempts = attempts :+ AiAttemptFact(attemptindex, execution.provider, stage, "success")
                  Consequence.success((response, executionresolution, costadmission))
                case Consequence.Failure(conclusion) =>
                  lastfailure = AiAttemptFailureClass.fromConclusion(conclusion)
                  attempts = attempts :+ AiAttemptFact(attemptindex, execution.provider, stage, "failure")
                  Consequence.Failure(conclusion)
              }
          }
      }
    }

    def _invoke_prompt_grounded_(
      execution: AiRuntimeExecution,
      stage: String,
      prompt: String
    ): Consequence[(GenerateResponse, AiProfileResolution, Option[AiCostAdmission])] = {
      attemptindex += 1
      val executionresolution = resolution.forExecution(execution)
      val admission = for {
        aggregateoutput <- ToolOrchestrator.admissionMaxOutputTokensC(
          executionresolution.maxTokens(req.maxTokens)
        )
        value <- executionresolution.costAdmissionC(
          ToolOrchestrator.admissionInputEstimate(
            inputEstimate,
            executionresolution.maxTokens(req.maxTokens)
          ),
          aggregateoutput
        )
        _ <- executionresolution.policy.validateCostBudget(value)
      } yield value
      admission match {
        case Consequence.Failure(conclusion) =>
          lastfailure = AiAttemptFailureClass.Admission
          attempts = attempts :+ AiAttemptFact(attemptindex, execution.provider, stage, "failure")
          Consequence.Failure(conclusion)
        case Consequence.Success(costadmission) =>
          provider.generateWithPromptLoopC(
            _effective_selection(executionresolution.requirement),
            execution.mcpServerSet,
            execution.operationToolSet,
            prompt,
            req.temperature,
            executionresolution.maxTokens(req.maxTokens),
            _request_properties(req.properties, executionresolution)
          ) match {
            case Consequence.Success(response) =>
              attempts = attempts :+ AiAttemptFact(attemptindex, execution.provider, stage, "success")
              Consequence.success((response, executionresolution, costadmission))
            case Consequence.Failure(conclusion) =>
              lastfailure = AiAttemptFailureClass.fromConclusion(conclusion)
              attempts = attempts :+ AiAttemptFact(attemptindex, execution.provider, stage, "failure")
              Consequence.Failure(conclusion)
          }
      }
    }

    def _finish_(
      response: GenerateResponse,
      finalresolution: AiProfileResolution,
      costadmission: Option[AiCostAdmission]
    ): Consequence[_Accounted[AiGenerateResponse]] = {
      val facts = AiStrategyFacts(
        attempts,
        repairs,
        escalationreason,
        finalresolution.requirement.provider.getOrElse(""),
        (System.nanoTime() - started) / 1000000L
      )
      val finalpolicymetadata = finalresolution.executionMetadata(
        finalresolution.maxTokens(req.maxTokens),
        _request_properties(req.properties, finalresolution),
        inputEstimate = Some(inputEstimate)
      )
      Consequence.success(_to_ai_generate_response(
        req,
        response,
        finalresolution.requirement,
        finalpolicymetadata ++ facts.metadata,
        inputEstimate,
        finalresolution,
        costadmission
      ))
    }

    def _fallback_(
      failure: AiAttemptFailureClass
    ): Consequence[_Accounted[AiGenerateResponse]] = {
      escalationreason = Some(failure.id)
      strategy.fallbackFor(failure) match {
        case None =>
          Consequence.operationIllegal(
            "ai.operational-strategy",
            s"AI strategy terminated without admitted fallback: ${failure.id}"
          )
        case Some(execution) =>
          _invoke_(
            execution,
            "commercial-fallback",
            req.prompt,
            strategy.commercialFallbackRateSchedule
          ) match {
            case Consequence.Failure(_) => Consequence.operationIllegal(
              "ai.operational-strategy",
              s"Commercial fallback execution failed: ${lastfailure.id}"
            )
            case Consequence.Success((response, finalresolution, costadmission)) =>
              provider.evaluateCandidateC(
                strategy.acceptanceOperation,
                resolution.applicationPurpose,
                response.text,
                repairs,
                strategy.maxRepairs
              ).flatMap {
                case acceptance if Set("accept", "confirm").contains(acceptance.decision) =>
                  _finish_(response, finalresolution, costadmission)
                case acceptance =>
                  Consequence.operationIllegal(
                    "ai.operational-strategy",
                    s"Commercial fallback failed acceptance: ${acceptance.decision}"
                  )
              }
          }
      }
    }

    def _run_(prompt: String): Consequence[_Accounted[AiGenerateResponse]] =
      _primary_candidate_(prompt) match {
        case Consequence.Failure(conclusion) =>
          val failureclass = lastfailure
          strategy.fallbackFor(failureclass) match {
            case Some(_) => _fallback_(failureclass)
            case None => Consequence.Failure(conclusion)
          }
        case Consequence.Success((response, finalresolution, costadmission)) =>
          provider.evaluateCandidateC(
            strategy.acceptanceOperation,
            resolution.applicationPurpose,
            response.text,
            repairs,
            strategy.maxRepairs
          ).flatMap {
            case acceptance if acceptance.decision == "accept" =>
              _finish_(response, finalresolution, costadmission)
            case acceptance if acceptance.decision == "repair" && repairs < strategy.maxRepairs =>
              repairs += 1
              _run_(_repair_prompt(req.prompt, response.text, acceptance))
            case acceptance if acceptance.decision == "confirm" =>
              _fallback_(AiAttemptFailureClass.Ambiguity)
            case acceptance if acceptance.decision == "escalate" =>
              _fallback_(AiAttemptFailureClass.fromEscalationReason(
                acceptance.escalationReason.getOrElse("")
              ))
            case acceptance if acceptance.decision == "repair" =>
              _fallback_(AiAttemptFailureClass.DomainValidation)
            case acceptance if acceptance.decision == "reject" =>
              Consequence.operationIllegal(
                "ai.operational-strategy",
                "AI candidate was rejected by the application acceptance policy."
              )
            case acceptance =>
              Consequence.configurationInvalid(
                s"Unsupported AI acceptance decision: ${acceptance.decision}"
              )
          }
      }

    _run_(req.prompt)
  }

  private def _repair_prompt(
    originalPrompt: String,
    candidate: String,
    acceptance: AiCandidateAcceptance
  ): String =
    s"Repair the candidate using only the validation diagnostics and allowed paths below. " +
      s"Return only the corrected final artifact.\n\nOriginal task:\n$originalPrompt\n\n" +
      s"Candidate:\n$candidate\n\nDiagnostics:\n${acceptance.diagnostics}\n\n" +
      s"Allowed repair paths:\n${acceptance.allowedRepairPaths}"

  def generateRecord(req: AiRecordRequest)(using ExecutionContext): Consequence[AiRecordResponse] =
    if (req.metadata.get("ai.task.contract").contains(ClaudeCodeStructuredExecution.contract))
      provider.claudeStructuredC(req)
    else if (req.metadata.get("ai.task.contract").contains(ClaudeFileWorkOrder.contract))
      AiLargeReviewRecordProtocol.runC(req, request => provider.claudeFileWorkOrderC(request))
    else if (req.metadata.get("ai.task.contract").exists(
        Set(ClaudeCodeStructuredExecution.largeContract, ClaudeCodeStructuredExecution.largeWorkOrderContract)))
      AiLargeReviewRecordProtocol.runC(req, request => provider.claudeLargeC(request))
    else if (req.metadata.get("ai.task.contract").exists(
        Set(AiDispatchContract.reviewCapability, AiDispatchContract.workOrderCapability))) {
      val sink = ProviderRouteLog.select(req.properties).sink
      val claude = ClaudeWorkRoute.binding(request => provider.claudeStructuredC(request))
      AiGenericRecordProtocol.runReviewC(req, provider.genericBinding, (intent, encoder, issuedclass, target, evaluator) =>
        AiDispatchContract._execute_c(intent, encoder, profiles, provider.genericBinding, issuedclass, target,
          sink = sink, evaluator = evaluator, claude = Some(claude)), sink, profiles, Some(claude))
    }
    else if (req.metadata.get("ai.task.contract").contains("textus-ai.generic-dispatch.v1")) {
      val sink = ProviderRouteLog.select(req.properties).sink
      val claude = ClaudeWorkRoute.binding(request => provider.claudeStructuredC(request))
      AiGenericRecordProtocol.runC(req, provider.genericBinding, (intent, encoder, issuedclass, target, evaluator) =>
        AiDispatchContract._execute_c(intent, encoder, profiles, provider.genericBinding, issuedclass, target,
          sink = sink, evaluator = evaluator, claude = Some(claude)), sink, profiles, Some(claude))
    } else if (callerObservation && req.metadata.get("ai.task.contract").contains(AiModelFamilyProfile.assignmentCapability))
      AiAssignmentResolutionProtocol.runC(req, AiModelFamilyProfile._host_home)
    else if (callerObservation && req.metadata.get("ai.task.contract").contains(CodexCallerObservationProtocol.contract))
      CodexCallerObservationProtocol.runC(req)
    else if (req.metadata.keys.exists(_.startsWith("ai.task."))) provider.boundedRecordC(req)
    else _legacy_record_c(req)

  private def _legacy_record_c(req: AiRecordRequest)(using ExecutionContext): Consequence[AiRecordResponse] =
    _effective_resolution(req.requirement).flatMap { resolution =>
      val requirement = resolution.requirement
      val effective = _effective_selection(requirement)
      val properties = _request_properties(req.properties, resolution)
      val maxtokens = resolution.maxTokens(req.maxTokens)
      val retries = _record_retry_limit(req, resolution)
      val inputestimate = AiInputTokenEstimator.record(req.prompt)
      val policymetadata = resolution.executionMetadata(
        maxtokens,
        properties,
        Some(retries),
        Some(inputestimate)
      )
      val costadmission = resolution.costAdmissionC(inputestimate, maxtokens)
      _with_record_calltree(req, requirement, maxtokens, policymetadata) {
        for {
          _ <- resolution.policy.validateInputBudget(inputestimate)
          admission <- costadmission
          _ <- resolution.policy.validateCostBudget(admission)
          _ <- resolution.policy.validateRecord(properties)
          _ <- AiProviderAdmission.validate(effective, properties)
          response <- _with_concurrency_admission_c(resolution) {
            provider.generateService(effective).flatMap { service =>
              _generate_record_raw_with_retry(
                service,
                req,
                resolution,
                retries
              )
            }
          }
          _ <- ProviderHttpEvidence.retainOnFailure(
            AiExecutionFacts.validateMaxOutputTokens(effective, maxtokens, response.metadata).flatMap { _ =>
              AiExecutionFacts.validateMaxReasoningTokens(effective, resolution.policy.maxReasoningTokens, response.metadata)
            }, response.metadata
          )
        } yield response
      } { response =>
        val normalized = costadmission.flatMap { admission =>
          _normalize_record_response(req, response, requirement, policymetadata, inputestimate, resolution, admission)
        }
        ProviderHttpEvidence.retainOnFailure(normalized, response.metadata)
      }
    }

  def chat(req: AiChatRequest)(using ExecutionContext): Consequence[AiChatResponse] =
    _effective_resolution(req.requirement).flatMap { resolution =>
      val requirement = resolution.requirement
      val effective = _effective_selection(requirement)
      val properties = _request_properties(req.properties, resolution)
      val maxtokens = resolution.maxTokens(req.maxTokens)
      val inputestimate = AiInputTokenEstimator.chat(_chat_input(req), req.messages.length)
      val policymetadata = resolution.executionMetadata(maxtokens, properties, inputEstimate = Some(inputestimate))
      _with_chat_calltree(req, requirement, maxtokens, policymetadata) {
        for {
          _ <- resolution.policy.validateInputBudget(inputestimate)
          costadmission <- resolution.costAdmissionC(inputestimate, maxtokens)
          _ <- resolution.policy.validateCostBudget(costadmission)
          _ <- resolution.policy.validateChat(properties)
          _ <- AiProviderAdmission.validate(effective, properties)
          response <- _with_concurrency_admission_c(resolution) {
            for {
              service <- provider.chatService(effective)
              response <- service.chat(
                ChatRequest(
                  messages = req.messages.map(_to_textus_message),
                  temperature = req.temperature,
                  maxTokens = maxtokens,
                  properties = properties
                )
              )
              _ <- AiExecutionFacts.validateMaxOutputTokens(effective, maxtokens, response.metadata)
              _ <- AiExecutionFacts.validateMaxReasoningTokens(
                effective,
                resolution.policy.maxReasoningTokens,
                response.metadata
              )
            } yield response
          }
        } yield _to_ai_chat_response(req, response, requirement, policymetadata, inputestimate, resolution, costadmission)
      }
    }

  private def _generate_record_raw_with_retry(
    service: GenerateService,
    req: AiRecordRequest,
    resolution: AiProfileResolution,
    remainingRetries: Int
  )(using ExecutionContext): Consequence[GenerateResponse] = {
    val generated = service.generate(
      GenerateRequest(
        prompt = req.prompt,
        temperature = req.temperature,
        maxTokens = resolution.maxTokens(req.maxTokens),
        properties = _request_properties(req.properties, resolution),
        recordSchema = Some(req.schema)
      )
    )
    generated match {
      case Consequence.Success(response) if response.text.trim.nonEmpty =>
        Consequence.success(response)
      case Consequence.Success(response) if remainingRetries > 0 && _is_record_retryable_empty_response(response) =>
        _generate_record_raw_with_retry(service, req, resolution, remainingRetries - 1)
      case Consequence.Success(response) =>
        Consequence.success(response)
      case Consequence.Failure(conclusion) if remainingRetries > 0 && _is_record_retryable_failure(conclusion) =>
        _generate_record_raw_with_retry(service, req, resolution, remainingRetries - 1)
      case Consequence.Failure(conclusion) =>
        Consequence.Failure(conclusion)
    }
  }

  private def _is_record_retryable_empty_response(
    response: GenerateResponse
  ): Boolean =
    response.text.trim.isEmpty

  private def _is_record_retryable_failure(
    conclusion: org.goldenport.Conclusion
  ): Boolean = {
    val message = conclusion.display.toLowerCase(Locale.ROOT)
    message.contains("timed out") ||
      message.contains("timeout") ||
      message.contains("did not contain model output text") ||
      message.contains("empty output")
  }

  private def _record_retry_limit(
    req: AiRecordRequest,
    resolution: AiProfileResolution
  ): Int =
    req.properties.find(_.name == "ai.record.retry-limit")
      .flatMap(x => Option(x.value).map(_.toString.trim).filter(_.nonEmpty).flatMap(_.toIntOption))
      .orElse(resolution.policy.recordRetryLimit)
      .getOrElse(1)
      .max(0)
      .min(3)

  private def _with_concurrency_admission_c[A](
    resolution: AiProfileResolution
  )(
    body: => Consequence[A]
  ): Consequence[A] =
    provider.withConcurrencyAdmissionC(resolution.policy)(body)

  private def _with_record_calltree(
    req: AiRecordRequest,
    requirement: AiRunnerRequirement,
    maxtokens: Option[Int],
    policymetadata: Map[String, String]
  )(
    body: => Consequence[GenerateResponse]
  )(
    normalize: GenerateResponse => Consequence[_Accounted[AiRecordResponse]]
  )(using ctx: ExecutionContext): Consequence[AiRecordResponse] = {
    val calltree = ctx.observability.callTreeContext
    if (calltree.isEnabled) {
      calltree.enter(
        "provider:textus-ai-runner:generate-record",
        _record_request_calltree_attributes(req, requirement, maxtokens, policymetadata)
      )
      try {
        val generated = body
        generated match {
          case Consequence.Success(rawresponse) =>
            val result = normalize(rawresponse)
            result match {
              case Consequence.Success(accounted) =>
                calltree.leave(_record_response_calltree_attributes(req, rawresponse, accounted.response, accounted.accounting))
                Consequence.success(accounted.response)
              case Consequence.Failure(conclusion) =>
                calltree.leave(
                  _record_failure_calltree_attributes(req, rawresponse) ++ Map(
                    "status" -> conclusion.status.webCode.code.toString
                  )
                )
                Consequence.Failure(conclusion)
            }
          case Consequence.Failure(conclusion) =>
            calltree.leave(Map(
              "outcome" -> "failure",
              "status" -> conclusion.status.webCode.code.toString
            ))
            Consequence.Failure(conclusion)
        }
      } catch {
        case e: Throwable =>
          calltree.leave(Map(
            "outcome" -> "failure",
            "status" -> "500"
          ))
          throw e
      }
    } else {
      body.flatMap(normalize).map(_.response)
    }
  }

  private def _with_generate_calltree(
    req: AiGenerateRequest,
    requirement: AiRunnerRequirement,
    maxtokens: Option[Int],
    policymetadata: Map[String, String]
  )(
    body: => Consequence[_Accounted[AiGenerateResponse]]
  )(using ctx: ExecutionContext): Consequence[AiGenerateResponse] = {
    val calltree = ctx.observability.callTreeContext
    if (calltree.isEnabled) {
      calltree.enter(
        "provider:textus-ai-runner:generate",
        _generate_request_calltree_attributes(req, requirement, maxtokens, policymetadata)
      )
      try {
        val result = body
        result match {
          case Consequence.Success(accounted) =>
            calltree.leave(_generate_response_calltree_attributes(req, accounted.response, accounted.accounting))
            Consequence.success(accounted.response)
          case Consequence.Failure(conclusion) =>
            calltree.leave(Map(
            "outcome" -> "failure",
            "status" -> conclusion.status.webCode.code.toString
            ))
            Consequence.Failure(conclusion)
        }
      } catch {
        case e: Throwable =>
          calltree.leave(Map(
            "outcome" -> "failure",
            "status" -> "500"
          ))
          throw e
      }
    } else {
      body.map(_.response)
    }
  }

  private def _with_chat_calltree(
    req: AiChatRequest,
    requirement: AiRunnerRequirement,
    maxtokens: Option[Int],
    policymetadata: Map[String, String]
  )(
    body: => Consequence[_Accounted[AiChatResponse]]
  )(using ctx: ExecutionContext): Consequence[AiChatResponse] = {
    val calltree = ctx.observability.callTreeContext
    if (calltree.isEnabled) {
      calltree.enter(
        "provider:textus-ai-runner:chat",
        _chat_request_calltree_attributes(req, requirement, maxtokens, policymetadata)
      )
      try {
        val result = body
        result match {
          case Consequence.Success(accounted) =>
            calltree.leave(_chat_response_calltree_attributes(req, accounted.response, accounted.accounting))
            Consequence.success(accounted.response)
          case Consequence.Failure(conclusion) =>
            calltree.leave(Map(
            "outcome" -> "failure",
            "status" -> conclusion.status.webCode.code.toString
            ))
            Consequence.Failure(conclusion)
        }
      } catch {
        case e: Throwable =>
          calltree.leave(Map(
            "outcome" -> "failure",
            "status" -> "500"
          ))
          throw e
      }
    } else {
      body.map(_.response)
    }
  }

  private def _generate_request_calltree_attributes(
    req: AiGenerateRequest,
    requirement: AiRunnerRequirement,
    maxtokens: Option[Int],
    policymetadata: Map[String, String]
  ): Map[String, String] =
    _common_request_calltree_attributes(
      requirement,
      req.temperature,
      maxtokens,
      policymetadata,
      req.trace.promptConfidentiality.label,
      req.trace.responseConfidentiality.label
    ) ++ Map(
      "operation" -> "generate",
      "input_chars" -> req.prompt.length.toString,
      "input_digest" -> AiExecutionFacts.digest(req.prompt)
    )

  private def _chat_request_calltree_attributes(
    req: AiChatRequest,
    requirement: AiRunnerRequirement,
    maxtokens: Option[Int],
    policymetadata: Map[String, String]
  ): Map[String, String] = {
    val prompttext = _chat_input(req)
    _common_request_calltree_attributes(
      requirement,
      req.temperature,
      maxtokens,
      policymetadata,
      req.trace.promptConfidentiality.label,
      req.trace.responseConfidentiality.label
    ) ++ Map(
      "operation" -> "chat",
      "message_count" -> req.messages.length.toString,
      "input_chars" -> prompttext.length.toString,
      "input_digest" -> AiExecutionFacts.digest(prompttext)
    )
  }

  private def _record_request_calltree_attributes(
    req: AiRecordRequest,
    requirement: AiRunnerRequirement,
    maxtokens: Option[Int],
    policymetadata: Map[String, String]
  ): Map[String, String] =
    _common_request_calltree_attributes(
      requirement,
      req.temperature,
      maxtokens,
      policymetadata,
      req.trace.promptConfidentiality.label,
      req.trace.responseConfidentiality.label
    ) ++ Map(
      "operation" -> "generate-record",
      "record_schema_required" -> _schema_required(req.schema).mkString(","),
      "input_chars" -> req.prompt.length.toString,
      "input_digest" -> AiExecutionFacts.digest(req.prompt)
    )

  private def _common_request_calltree_attributes(
    requirement: AiRunnerRequirement,
    temperature: Option[Double],
    maxtokens: Option[Int],
    policymetadata: Map[String, String],
    promptconfidentiality: String,
    responseconfidentiality: String
  ): Map[String, String] = {
    val effective = _effective_selection(requirement)
    Map(
      "calltree_kind" -> "provider-step",
      "provider" -> effective.provider.getOrElse(""),
      "mode" -> effective.mode.getOrElse(""),
      "engine" -> effective.engine.getOrElse(""),
      "purpose" -> requirement.purpose.getOrElse(""),
      "requested_model" -> requirement.model.getOrElse(""),
      "ai_tools" -> requirement.tools.map(_.id).mkString(","),
      "temperature" -> temperature.map(_.toString).getOrElse(""),
      "max_tokens" -> maxtokens.map(_.toString).getOrElse(""),
      "prompt_confidentiality" -> promptconfidentiality,
      "response_confidentiality" -> responseconfidentiality
    ) ++ policymetadata
  }

  private def _generate_response_calltree_attributes(
    req: AiGenerateRequest,
    response: AiGenerateResponse,
    accounting: AiAccountingFacts
  ): Map[String, String] =
    Map(
      "outcome" -> "success",
      "model" -> response.model.getOrElse(""),
      "output_chars" -> response.text.length.toString,
      "output_digest" -> AiExecutionFacts.digest(response.text)
    ) ++ AiExecutionFacts.calltreeMetadata(response.metadata, accounting)

  private def _chat_response_calltree_attributes(
    req: AiChatRequest,
    response: AiChatResponse,
    accounting: AiAccountingFacts
  ): Map[String, String] = {
    val responsetext = response.message.content
    Map(
      "outcome" -> "success",
      "model" -> response.model.getOrElse(""),
      "output_chars" -> responsetext.length.toString,
      "output_digest" -> AiExecutionFacts.digest(responsetext)
    ) ++ AiExecutionFacts.calltreeMetadata(response.metadata, accounting)
  }

  private def _record_response_calltree_attributes(
    req: AiRecordRequest,
    rawresponse: GenerateResponse,
    response: AiRecordResponse,
    accounting: AiAccountingFacts
  ): Map[String, String] =
    Map(
      "outcome" -> "success",
      "model" -> response.model.getOrElse(""),
      "normalization_mode" -> response.metadata.getOrElse(AiExecutionFacts.NORMALIZATION_MODE, ""),
      "output_chars" -> rawresponse.text.length.toString,
      "output_digest" -> AiExecutionFacts.digest(rawresponse.text)
    ) ++ AiExecutionFacts.calltreeMetadata(response.metadata, accounting)

  private def _record_failure_calltree_attributes(
    req: AiRecordRequest,
    rawresponse: GenerateResponse
  ): Map[String, String] =
    Map(
      "outcome" -> "failure",
      "model" -> _effective_model(rawresponse.model).getOrElse(""),
      "output_chars" -> rawresponse.text.length.toString,
      "output_digest" -> AiExecutionFacts.digest(rawresponse.text)
    ) ++ AiExecutionFacts.calltreeMetadata(rawresponse.metadata)

  private def _effective_selection(
    requirement: AiRunnerRequirement
  ): SpiSelection = {
    val requestedprovider = requirement.provider.map(_canonical_provider)
    val selectedprovider = selection.provider.map(_canonical_provider)
    val provider = requestedprovider.orElse(selectedprovider)
    val shouldinherit = requestedprovider.isEmpty || requestedprovider == selectedprovider
    val providername = provider.getOrElse("gemma")
    if (
      requirement.provider.isEmpty &&
      requirement.mode.isEmpty &&
      requirement.engine.isEmpty
    )
      selection.copy(provider = provider)
    else
      SpiSelection(
        provider = provider,
        mode = requirement.mode.
          orElse(if (shouldinherit) selection.mode else None).
          orElse(Some(_default_mode(providername))),
        engine = requirement.engine.
          orElse(if (shouldinherit) selection.engine else None).
          orElse(Some(_default_engine(providername)))
      )
  }

  private def _effective_resolution(
    requirement: AiRunnerRequirement
  ): Consequence[AiProfileResolution] =
    profiles.resolveRequired(requirement)

  private def _request_properties(
    properties: Vector[Property],
    resolution: AiProfileResolution
  ): Vector[Property] = {
    val requirement = resolution.requirement
    val modelproperty = Option.when(!resolution.isManagedCliProfile)(requirement.model).flatten.map { value =>
      Property("ai.model", value, None)
    }
    val purposeproperty = requirement.purpose.map(value => Property("ai.purpose", value, None))
    val toolsproperty =
      Option.when(requirement.tools.nonEmpty)(
        Property("ai.tools", requirement.tools.map(_.id).mkString(","), None)
      )
    val sanitized = AiRequestProperties.withoutInternalCodexProfile(properties)
    val controlled =
      if (resolution.controlsOpenAiReasoning)
        AiRequestProperties.withoutOpenAiReasoningOverride(sanitized)
      else
        sanitized
    resolution.requestProperties(controlled) ++
      modelproperty ++ purposeproperty ++ toolsproperty
  }

  private def _chat_input(req: AiChatRequest): String =
    req.messages.map(message => s"${message.role}: ${message.content}").mkString("\n")

  private def _to_ai_generate_response(
    req: AiGenerateRequest,
    response: GenerateResponse,
    requirement: AiRunnerRequirement,
    policymetadata: Map[String, String],
    inputestimate: AiInputTokenEstimate,
    resolution: AiProfileResolution,
    costadmission: Option[AiCostAdmission]
  ): _Accounted[AiGenerateResponse] = {
    val metadata = AiExecutionFacts.normalize(
        _effective_selection(requirement),
        requirement,
        response.model,
        response.metadata,
        policymetadata = policymetadata,
        estimatedusage = inputestimate.usageFacts
      ) ++ AiExecutionFacts.digestMetadata(req.prompt, response.text)
    val accounting = resolution.accountingFacts(metadata, costadmission)
    val responsemetadata = AiExecutionFacts.lifecycleLimitations(metadata ++ accounting.responseMetadata, accounting)
    val result = AiGenerateResponse(
      response.text,
      _effective_model(response.model),
      responsemetadata
    )
    _Accounted(result.copy(metadata = result.metadata ++ AiExecutionObservation.runtimeFacts(result)), accounting)
  }

  private def _to_ai_chat_response(
    req: AiChatRequest,
    response: ChatResponse,
    requirement: AiRunnerRequirement,
    policymetadata: Map[String, String],
    inputestimate: AiInputTokenEstimate,
    resolution: AiProfileResolution,
    costadmission: Option[AiCostAdmission]
  ): _Accounted[AiChatResponse] = {
    val metadata = AiExecutionFacts.normalize(
        _effective_selection(requirement),
        requirement,
        response.model,
        response.metadata,
        policymetadata = policymetadata,
        estimatedusage = inputestimate.usageFacts
      ) ++ AiExecutionFacts.digestMetadata(_chat_input(req), response.message.content)
    val accounting = resolution.accountingFacts(metadata, costadmission)
    val responsemetadata = AiExecutionFacts.lifecycleLimitations(metadata ++ accounting.responseMetadata, accounting)
    val result = AiChatResponse(
      _to_ai_message(response.message),
      _effective_model(response.model),
      responsemetadata
    )
    _Accounted(result.copy(metadata = result.metadata ++ AiExecutionObservation.runtimeFacts(
      AiGenerateResponse(result.message.content, result.model, result.metadata)
    )), accounting)
  }

  private def _normalize_record_response(
    req: AiRecordRequest,
    response: GenerateResponse,
    requirement: AiRunnerRequirement,
    policymetadata: Map[String, String],
    inputestimate: AiInputTokenEstimate,
    resolution: AiProfileResolution,
    costadmission: Option[AiCostAdmission]
  ): Consequence[_Accounted[AiRecordResponse]] =
    if (response.text.trim.isEmpty)
      Consequence.argumentInvalid("AI record response was empty.")
    else
      _record_candidates(response.text)
      .iterator
      .map { candidate =>
        parse(candidate.text).map(json => candidate.copy(json = Some(json)))
      }
      .collectFirst { case Right(candidate) => candidate } match {
      case Some(candidate) =>
        candidate.json match {
          case Some(json) =>
            val prepared = _omit_null_properties(json)
            val fields = prepared.asObject.getOrElse(JsonObject.singleton("value", prepared))
            val decoded = if (prepared.isNull)
              Left("expected a Record value at $, found null")
            else
              _validate_schema(fields, req.schema).flatMap { _ =>
                _json_to_record(fields, "$", wrappedRoot = !prepared.isObject)
              }
            decoded match {
              case Right(record) =>
                val metadata = AiExecutionFacts.normalize(
                  _effective_selection(requirement),
                  requirement,
                  response.model,
                  response.metadata,
                  Some(candidate.mode),
                  policymetadata,
                  estimatedusage = inputestimate.usageFacts
                ) ++ AiExecutionFacts.digestMetadata(req.prompt, response.text)
                val accounting = resolution.accountingFacts(metadata, costadmission)
                Consequence.success(_Accounted(
                  AiRecordResponse(
                    record,
                    _effective_model(response.model),
                    AiExecutionFacts.lifecycleLimitations(metadata ++ accounting.responseMetadata, accounting) ++
                      ProviderHttpEvidence.select(response.metadata)
                  ),
                  accounting
                ))
              case Left(message) =>
                Consequence.argumentInvalid(s"AI record schema mismatch: $message")
            }
          case None =>
            Consequence.argumentInvalid("AI record normalization failed unexpectedly.")
        }
      case None =>
        Consequence.argumentInvalid("AI record response did not contain usable JSON.")
      }

  private final case class _RecordCandidate(
    mode: String,
    text: String,
    json: Option[Json] = None
  )

  private final case class _Accounted[A](
    response: A,
    accounting: AiAccountingFacts
  )

  private def _record_candidates(text: String): Vector[_RecordCandidate] =
    (Vector(_RecordCandidate("strict-json", text)) ++
      _fenced_record_candidates(text) ++
      _embedded_record_candidates(text))
      .map(candidate => candidate.copy(text = candidate.text.trim))
      .filter(_.text.nonEmpty)
      .foldLeft(Vector.empty[_RecordCandidate]) { (z, candidate) =>
        if (z.exists(_.text == candidate.text)) z else z :+ candidate
      }

  private def _fenced_record_candidates(text: String): Vector[_RecordCandidate] =
    _fenced_code_block.findAllMatchIn(text).flatMap { m =>
      val language = Option(m.group(1)).map(_.trim.toLowerCase(Locale.ROOT)).getOrElse("")
      val body = Option(m.group(2)).getOrElse("").trim
      if (language == "json" || (language.isEmpty && body.startsWith("{")))
        Some(_RecordCandidate(if (language == "json") "fenced-json" else "fenced", body))
      else
        None
    }.toVector

  private def _embedded_record_candidates(text: String): Vector[_RecordCandidate] =
    _balanced_json_objects(text).map(_RecordCandidate("embedded-json", _))

  private val _fenced_code_block =
    """(?is)```[ \t]*(json)?[ \t]*(?:\r?\n)?(.*?)```""".r

  private def _balanced_json_objects(text: String): Vector[String] = {
    val results = Vector.newBuilder[String]
    var start = -1
    var depth = 0
    var instring = false
    var escaped = false
    var i = 0
    while (i < text.length) {
      val c = text.charAt(i)
      if (instring) {
        if (escaped)
          escaped = false
        else if (c == '\\')
          escaped = true
        else if (c == '"')
          instring = false
      } else {
        c match {
          case '"' =>
            instring = true
          case '{' =>
            if (depth == 0)
              start = i
            depth += 1
          case '}' if depth > 0 =>
            depth -= 1
            if (depth == 0 && start >= 0) {
              results += text.substring(start, i + 1)
              start = -1
            }
          case _ =>
        }
      }
      i += 1
    }
    results.result()
  }

  private def _effective_model(
    model: Option[String]
  ): Option[String] =
    model.orElse(selection.engine).orElse(selection.provider)

  private def _default_mode(provider: String): String =
    provider match {
      case "google" | "openai" | "anthropic" => "remote"
      case _ => "local"
    }

  private def _default_engine(provider: String): String =
    provider match {
      case "google" => "gemini"
      case "openai" => "gpt"
      case "anthropic" => "claude"
      case "codex" => "codex-cli"
      case _ => "ollama"
    }

  private def _canonical_provider(provider: String): String =
    provider.trim.toLowerCase(Locale.ROOT) match {
      case "codex-cli" => "codex"
      case value => value
    }

  private def _to_textus_message(
    message: AiMessage
  ): Message =
    Message(
      role = MessageRole.parse(message.role).getOrElse(MessageRole.User),
      content = message.content
    )

  private def _to_ai_message(
    message: Message
  ): AiMessage =
    AiMessage(
      role = message.role.toString.toLowerCase(java.util.Locale.ROOT),
      content = message.content
    )
}

class TextusAiRunnerProvider(
  component: Component,
  defaultselection: SpiSelection = SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama")),
  profiles: AiProfileConfig = AiProfileConfig.empty,
  concurrencystate: AiConcurrencyAdmissionState = new AiConcurrencyAdmissionState(),
  assembledSubsystem: Option[org.goldenport.cncf.subsystem.Subsystem] = None,
  configuration: Option[org.goldenport.configuration.ResolvedConfiguration] = None
) extends SpiProvider[AiRunner] {
  private val _late_concurrency_admissions =
    new ConcurrentHashMap[ConcurrencyScopeId, ScopedConcurrencyAdmission]()

  private[runtime] def genericBinding: Option[AiBoundedRecordBinding] = component.port.get[AiBoundedRecordBinding]

  private[runtime] def boundedRecordC(request: AiRecordRequest)(using ExecutionContext): Consequence[AiRecordResponse] =
    AiBoundedRecordProtocol.runC(request, component.port.get[AiBoundedRecordBinding])

  private[runtime] def claudeStructuredC(request: AiRecordRequest)(using caller: ExecutionContext): Consequence[AiRecordResponse] = {
    val context = if (ClaudeCodeStructuredExecution.usesHomeExecutable(configuration))
      component.logic.executionContext() else caller
    ClaudeCodeStructuredExecution.runC(request, configuration)(using context)
  }

  private[runtime] def claudeLargeC(request: AiRecordRequest)(using caller: ExecutionContext): Consequence[AiRecordResponse] =
    ClaudeCodeStructuredExecution.runLargeC(request, configuration)(using caller)

  private[runtime] def claudeFileWorkOrderC(request: AiRecordRequest)(using caller: ExecutionContext): Consequence[AiRecordResponse] =
    ClaudeFileWorkOrder.runC(request, configuration)(using caller)

  private[runtime] def componentScope = component.scopeContext

  private[runtime] def evaluateCandidateC(
    operation: Option[String],
    purpose: Option[String],
    candidate: String,
    repairCount: Int,
    maxRepairs: Int
  ): Consequence[AiCandidateAcceptance] =
    operation match {
      case None =>
        Consequence.success(AiCandidateAcceptance("accept", "", "", None))
      case Some(identity) =>
        identity.split("\\.", 3).toVector match {
          case Vector(componentname, service, operationname) =>
            val response = assembledSubsystem.orElse(component.subsystem)
              .map(_.executeOperationResponse(Request.of(
                component = componentname,
                service = service,
                operation = operationname,
                properties = List(
                  Property("purpose", purpose.getOrElse(""), None),
                  Property("candidate", candidate, None),
                  Property("candidateFormat", "yaml", None),
                  Property("repairCount", repairCount.toString, None),
                  Property("maxRepairs", maxRepairs.toString, None)
                )
              )))
              .getOrElse(Consequence.serviceUnavailable(
                "AI acceptance operation requires an assembled subsystem."
              ))
              .recoverWith { _ =>
                Consequence.operationIllegal(
                  "ai.acceptance-operation",
                  "Application acceptance operation invocation failed."
                )
              }
            response.flatMap {
                case OperationResponse.RecordResponse(record) =>
                  record.getString("decision").map(_.trim.toLowerCase(Locale.ROOT)).filter(_.nonEmpty) match {
                    case Some(decision) => Consequence.success(AiCandidateAcceptance(
                      decision,
                      record.getString("diagnostics").getOrElse(""),
                      record.getString("allowedRepairPaths").getOrElse(""),
                      record.getString("escalationReason").map(_.trim).filter(_.nonEmpty)
                    ))
                    case None => Consequence.configurationInvalid(
                      "Application acceptance operation response has no decision."
                    )
                  }
                case other => Consequence.configurationInvalid(
                  "Application acceptance operation returned a non-record response."
                )
              }
          case _ => Consequence.configurationInvalid(
            s"AI acceptance operation must be Component.Service.operation: $identity"
          )
        }
    }

  /*
   * Application purpose registrations may be bound after the runtime component
   * receives its scope. Preserve their declared limit instead of treating the
   * missing bootstrap admission as a provider failure.
   */
  private[runtime] def withConcurrencyAdmissionC[A](
    policy: AiPurposePolicy
  )(
    body: => Consequence[A]
  ): Consequence[A] =
    policy.concurrencyScope match {
      case Some(scope) =>
        component.scopeContext.scopedConcurrencyAdmissionOption match {
          case Some(admission) if concurrencystate.isBootstrapScope(scope) =>
            admission.withPermitC(scope)(body)
          case _ => _with_late_concurrency_admission_c(scope, policy.maxConcurrent)(body)
        }
      case None => body
    }

  private def _with_late_concurrency_admission_c[A](
    scope: ConcurrencyScopeId,
    limit: Option[Int]
  )(
    body: => Consequence[A]
  ): Consequence[A] =
    limit match {
      case Some(value) => _late_concurrency_admission_c(scope, value).flatMap(_.withPermitC(scope)(body))
      case None => body
    }

  private def _late_concurrency_admission_c(
    scope: ConcurrencyScopeId,
    limit: Int
  ): Consequence[ScopedConcurrencyAdmission] =
    Option(_late_concurrency_admissions.get(scope)) match {
      case Some(value) => Consequence.success(value)
      case None =>
        ScopedConcurrencyAdmission.createC(Vector(ConcurrencyGrant(scope, limit))).map { created =>
          Option(_late_concurrency_admissions.putIfAbsent(scope, created)).getOrElse(created)
        }
    }

  def supports(
    contract: SpiContract[AiRunner],
    selection: SpiSelection
  )(using ExecutionContext): Boolean =
    contract.runtimeClass == classOf[AiRunner] && (contract.name match {
      case "ai-runner" => _is_success(generateService(selection)) && _is_success(chatService(selection))
      case "textus-ai.provider-routing.v1" => _provider_routing_configured
      case AiResultEvaluator.capability => true
      case AiWorkRouting.capability => true
      case AiDispatchContract.reviewCapability | AiDispatchContract.workOrderCapability => true
      case ClaudeCodeStructuredExecution.contract => true
      case ClaudeCodeStructuredExecution.largeContract | ClaudeCodeStructuredExecution.largeWorkOrderContract |
          ClaudeFileWorkOrder.contract => true
      case AiDispatchContract.CallerRole.capability => true
      case AiModelFamilyProfile.assignmentCapability => true
      case _ => false
    })

  private def _provider_routing_configured: Boolean =
    genericBinding.exists(_.providerRoutingConfigured)

  def provide(
    contract: SpiContract[AiRunner],
    selection: SpiSelection
  )(using ExecutionContext): Consequence[AiRunner] = {
    val effective = _effective_selection(selection)
    if (contract.name == AiDispatchContract.CallerRole.capability || contract.name == AiModelFamilyProfile.assignmentCapability)
      Consequence.success(new TextusAiRunner(this, effective, profiles, callerObservation = true))
    else if (contract.name == "textus-ai.provider-routing.v1")
      if (_provider_routing_configured) Consequence.success(new TextusAiRunner(this, effective, profiles))
      else Consequence.configurationInvalid("Textus AI provider routing is not configured")
    else if (Set(ClaudeCodeStructuredExecution.contract, ClaudeCodeStructuredExecution.largeContract, AiResultEvaluator.capability, AiWorkRouting.capability,
        ClaudeCodeStructuredExecution.largeWorkOrderContract, ClaudeFileWorkOrder.contract, AiDispatchContract.reviewCapability,
        AiDispatchContract.workOrderCapability)(contract.name))
      Consequence.success(new TextusAiRunner(this, effective, profiles))
    else for {
      generate <- generateService(effective)
      chat <- chatService(effective)
    } yield new TextusAiRunner(this, effective, profiles)
  }

  def generateService(
    selection: SpiSelection
  )(using ExecutionContext): Consequence[GenerateService] =
    component.binding("generate") match {
      case Some(binding: Component.Binding[?, ?]) =>
        binding
          .asInstanceOf[Component.Binding[GenerateRequirement, GenerateService]]
          .bind(_requirement(_effective_selection(selection)))
      case None =>
        Consequence.serviceUnavailable("generate binding not found")
    }

  def chatService(
    selection: SpiSelection
  )(using ExecutionContext): Consequence[ChatService] =
    component.binding("chat") match {
      case Some(binding: Component.Binding[?, ?]) =>
        binding
          .asInstanceOf[Component.Binding[GenerateRequirement, ChatService]]
          .bind(_requirement(_effective_selection(selection)))
      case None =>
        Consequence.serviceUnavailable("chat binding not found")
    }

  private[runtime] def generateWithMcpToolsC(
    selection: SpiSelection,
    serverSet: McpServerSetId,
    prompt: String,
    temperature: Option[Double],
    maxTokens: Option[Int],
    properties: Vector[Property]
  )(using ExecutionContext): Consequence[GenerateResponse] =
    generateWithToolsC(selection, Some(serverSet), None, prompt, temperature, maxTokens, properties)

  private[runtime] def generateWithToolsC(
    selection: SpiSelection,
    mcpServerSet: Option[McpServerSetId],
    operationToolSet: Option[OperationToolSetId],
    prompt: String,
    temperature: Option[Double],
    maxTokens: Option[Int],
    properties: Vector[Property]
  )(using ExecutionContext): Consequence[GenerateResponse] =
    for {
      effective <- Consequence.success(_effective_selection(selection))
      _ <- AiProviderAdmission.validate(effective, properties)
      mcpservice <- _mcp_service_c(mcpServerSet)
      operationservice <- _operation_tool_service_c(operationToolSet)
      chat <- chatService(effective)
      toolservice <- chat match {
        case value: ToolCallingChatService => Consequence.success(value)
        case _ => Consequence.configurationInvalid(
          "Selected AI provider does not support the runtime-owned tool function protocol"
        )
      }
      response <- _with_tool_invocations_c(mcpservice, operationservice) { (mcpinvocation, operationinvocation) =>
        ToolOrchestrator.generateC(
          toolservice,
          mcpinvocation,
          operationinvocation,
          prompt,
          temperature,
          maxTokens,
          properties,
          effective.provider.map(_.trim.toLowerCase(Locale.ROOT)).filter(_.nonEmpty).getOrElse("ai")
        )
      }
      aggregateoutput <- ToolOrchestrator.admissionMaxOutputTokensC(maxTokens)
      _ <- AiExecutionFacts.validateMaxOutputTokens(effective, aggregateoutput, response.metadata)
    } yield response

  private[runtime] def generateWithPromptLoopC(
    selection: SpiSelection,
    mcpServerSet: Option[McpServerSetId],
    operationToolSet: Option[OperationToolSetId],
    prompt: String,
    temperature: Option[Double],
    maxTokens: Option[Int],
    properties: Vector[Property]
  )(using ExecutionContext): Consequence[GenerateResponse] =
    for {
      effective <- Consequence.success(_effective_selection(selection))
      _ <- AiProviderAdmission.validate(effective, properties)
      mcpservice <- _mcp_service_c(mcpServerSet)
      operationservice <- _operation_tool_service_c(operationToolSet)
      generate <- generateService(effective)
      response <- _with_tool_invocations_c(mcpservice, operationservice) { (mcpinvocation, operationinvocation) =>
        ToolOrchestrator.generatePromptLoopC(
          generate,
          mcpinvocation,
          operationinvocation,
          prompt,
          temperature,
          maxTokens,
          properties,
          effective.provider.map(_.trim.toLowerCase(Locale.ROOT)).filter(_.nonEmpty).getOrElse("ai")
        )
      }
      aggregateoutput <- ToolOrchestrator.admissionMaxOutputTokensC(maxTokens)
      _ <- AiExecutionFacts.validateMaxOutputTokens(effective, aggregateoutput, response.metadata)
    } yield response

  private def _mcp_service_c(
    serverSet: Option[McpServerSetId]
  ): Consequence[Option[McpClientService]] = serverSet match {
    case None => Consequence.success(None)
    case Some(value) =>
      component.port.get[McpClientSocket].map(Consequence.success).getOrElse(
        Consequence.serviceUnavailable("Textus AI MCP client socket is not installed")
      ).flatMap(_.service(value)).map(Some(_))
  }

  private def _operation_tool_service_c(
    toolSet: Option[OperationToolSetId]
  ): Consequence[Option[OperationToolService]] = toolSet match {
    case None => Consequence.success(None)
    case Some(value) =>
      component.port.get[OperationToolSocket].map(Consequence.success).getOrElse(
        Consequence.serviceUnavailable("Textus AI Operation tool socket is not installed")
      ).flatMap(_.service(value)).map(Some(_))
  }

  private def _with_tool_invocations_c[A](
    mcpservice: Option[McpClientService],
    operationservice: Option[OperationToolService]
  )(
    body: (Option[McpClientInvocation], Option[OperationToolInvocation]) => Consequence[A]
  )(using ExecutionContext): Consequence[A] = (mcpservice, operationservice) match {
    case (Some(mcp), Some(operation)) =>
      mcp.withInvocation { mcpinvocation =>
        operation.withInvocation { operationinvocation =>
          body(Some(mcpinvocation), Some(operationinvocation))
        }
      }
    case (Some(mcp), None) => mcp.withInvocation(invocation => body(Some(invocation), None))
    case (None, Some(operation)) => operation.withInvocation(invocation => body(None, Some(invocation)))
    case (None, None) => Consequence.configurationInvalid("Tool-grounded execution has no admitted tool service")
  }

  private def _effective_selection(
    selection: SpiSelection
  ): SpiSelection = {
    val provider = selection.provider.orElse(defaultselection.provider)
    val inheritsdefault =
      selection.provider.isEmpty ||
      selection.provider == defaultselection.provider
    val providername = provider.getOrElse("gemma")
    SpiSelection(
      provider = provider,
      mode = selection.mode.orElse(if (inheritsdefault) defaultselection.mode else Some(_default_mode(providername))),
      engine = selection.engine.orElse(if (inheritsdefault) defaultselection.engine else Some(_default_engine(providername)))
    )
  }

  private def _requirement(
    selection: SpiSelection
  ): GenerateRequirement = {
    val provider = selection.provider.getOrElse("gemma")
    GenerateRequirement(
      provider = Some(provider),
      mode = selection.mode.orElse(Some(_default_mode(provider))),
      engine = selection.engine.orElse(Some(_default_engine(provider)))
    )
  }

  private def _default_mode(provider: String): String =
    provider match {
      case "google" | "openai" | "anthropic" => "remote"
      case _ => "local"
    }

  private def _default_engine(provider: String): String =
    provider match {
      case "google" => "gemini"
      case "openai" => "gpt"
      case "anthropic" => "claude"
      case _ => "ollama"
    }

  private def _is_success[A](p: Consequence[A]): Boolean =
    p match {
      case Consequence.Success(_) => true
      case Consequence.Failure(_) => false
    }
}

private[ai] object TextusAiRecordProjection {
  val diagnosticRecordKey = "diagnosticRecordJson"

  val diagnosticEffortKey = "diagnosticReasoningEffort"

  def projectDiagnostic(json: Json, schema: Json, effort: Option[String] = None): Either[String, Record] = for {
    contract <- AiStructuredOutputSchema._read_json_c(schema).toOption.toRight("Invalid structured diagnostic schema")
    _ <- contract._validate_json_c(json).toOption.toRight("Provider output failed the structured result contract")
  } yield Record.createFull(Vector(diagnosticRecordKey -> json.noSpaces) ++ effort.map(diagnosticEffortKey -> _))

  def validateDiagnosticC(record: Record, schema: AiStructuredOutputSchema): Consequence[Unit] = {
    val json = for {
      _ <- Option.when(record.fields.map(_.key).filterNot(_ == diagnosticEffortKey) == Vector(diagnosticRecordKey))(())
      raw <- record.getString(diagnosticRecordKey)
      json <- parse(raw).toOption
    } yield json
    json.fold(Consequence.operationIllegal[Unit]("ai.output.schema", "Invalid structured diagnostic record"))(
      schema._validate_json_c)
  }

  def project(json: Json, schema: Json): Either[String, Record] = for {
    schemaFields <- schema.asObject.toRight("Expected an object schema")
    schemaRecord <- _json_to_record(schemaFields, "$schema")
    prepared = _omit_null_properties(json)
    fields <- prepared.asObject.toRight("Expected JSON object")
    _ <- _validate_schema(fields, schemaRecord)
    result <- _json_to_record(fields, "$")
  } yield result

  def _omit_null_properties(json: Json): Json =
    json.mapObject { fields =>
      JsonObject.fromIterable(fields.toVector.collect {
        case (key, value) if !value.isNull => key -> _omit_null_properties(value)
      })
    }.mapArray(_.map(_omit_null_properties))

  def _json_to_record(
    fields: JsonObject,
    path: String,
    wrappedRoot: Boolean = false
  ): Either[String, Record] =
    fields.toVector.foldLeft[Either[String, Vector[(String, Any)]]](Right(Vector.empty)) {
      case (acc, (key, value)) =>
        acc.flatMap { members =>
          val fieldPath = if (wrappedRoot) path else _property_path(path, key)
          _json_to_value(value, fieldPath).map(decoded => members :+ (key -> decoded))
        }
    }.map(Record.createFull)

  def _json_to_value(json: Json, path: String): Either[String, Any] =
    json.fold[Either[String, Any]](
      jsonNull = Left(s"expected a Record value at $path, found null"),
      jsonBoolean = value => Right(value),
      jsonNumber = value => Right(value.toInt.getOrElse(value.toLong.getOrElse(value.toDouble))),
      jsonString = value => Right(value),
      jsonArray = values =>
        values.zipWithIndex.foldLeft[Either[String, Vector[Any]]](Right(Vector.empty)) {
          case (acc, (value, index)) =>
            acc.flatMap(previous => _json_to_value(value, s"$path[$index]").map(previous :+ _))
        },
      jsonObject = fields => _json_to_record(fields, path)
    )

  def _property_path(path: String, key: String): String =
    if (key.matches("[A-Za-z_][A-Za-z0-9_]*")) s"$path.$key"
    else s"$path[${Json.fromString(key).noSpaces}]"

  def _validate_schema(
    fields: JsonObject,
    schema: Record
  ): Either[String, Unit] = {
    val missing = _schema_required(schema).filterNot { field =>
      fields(field).exists(value => value.asString.forall(_.trim.nonEmpty))
    }
    if (missing.nonEmpty)
      Left(s"missing required fields: ${missing.mkString(",")}")
    else {
      val legacyerrors = _schema_array_specs(schema).flatMap { case (name, items) =>
        _array_schema_error(fields, name, Some(items), true)
      }
      val propertyerrors = schema.getAny("properties").toVector.collect {
        case properties: Record => properties
      }.flatMap(_.fields).flatMap { field =>
        field.value.single match {
          case spec: Record if _string(spec.getAny("type")).contains("array") =>
            _array_schema_error(
              fields,
              field.key,
              spec.getAny("items").collect { case items: Record => items },
              _schema_required(schema).contains(field.key)
            )
          case _ => None
        }
      }
      (legacyerrors ++ propertyerrors).headOption match {
        case Some(message) => Left(message)
        case None => Right(())
      }
    }
  }

  def _schema_array_specs(schema: Record): Vector[(String, Record)] =
    _records(schema.getAny("arrays"))
      .flatMap { record =>
        _string(record.getAny("name"))
          .orElse(_string(record.getAny("field")))
          .map(name => name -> record)
      }

  def _array_schema_error(
    fields: JsonObject,
    name: String,
    items: Option[Record],
    required: Boolean
  ): Option[String] =
    fields(name) match {
      case Some(value) => _array_value_error(value, items, name)
      case None if required => Some(s"missing array field: $name")
      case None => None
    }

  def _array_value_error(
    value: Json,
    items: Option[Record],
    path: String
  ): Option[String] = {
    value.asArray match {
      case Some(xs) =>
        xs.zipWithIndex.flatMap { case (item, index) =>
          items.flatMap { schema =>
            val itempath = s"$path[$index]"
            _string(schema.getAny("type")) match {
              case Some("array") =>
                _array_value_error(item, schema.getAny("items").collect { case r: Record => r }, itempath)
              case itemtype if itemtype.contains("object") || _schema_required(schema).nonEmpty =>
                item.asObject match {
                  case Some(fields) => _validate_schema(fields, schema).left.toOption.map(message => s"$itempath $message")
                  case None => Some(s"$itempath must be an object")
                }
              case _ => None
            }
          }
        }.headOption
      case None =>
        Some(s"$path must be an array")
    }
  }

  def _schema_required(schema: Record): Vector[String] =
    _strings(schema.getAny("required"))

  def _records(value: Any): Vector[Record] =
    value match {
      case null => Vector.empty
      case r: Record => Vector(r)
      case Some(v) => _records(v)
      case xs: Vector[?] => xs.flatMap(_records)
      case xs: Seq[?] => xs.toVector.flatMap(_records)
      case xs: Array[?] => xs.toVector.flatMap(_records)
      case _ => Vector.empty
    }

  def _strings(value: Any): Vector[String] =
    value match {
      case null => Vector.empty
      case None => Vector.empty
      case r: Record => r.getAny("value").toVector.flatMap(_strings)
      case Some(v) => _strings(v)
      case xs: Vector[?] => xs.flatMap(_strings)
      case xs: Seq[?] => xs.toVector.flatMap(_strings)
      case xs: Array[?] => xs.toVector.flatMap(_strings)
      case s: String => s.split("[,\\s]+").toVector.map(_.trim).filter(_.nonEmpty)
      case other => Vector(other.toString)
    }

  def _string(value: Any): Option[String] =
    _strings(value).headOption

}

private[ai] final class AiConcurrencyAdmissionState {
  @volatile private var _bootstrap_scopes: Set[ConcurrencyScopeId] = Set.empty

  private[ai] def registerBootstrap(scopes: Set[ConcurrencyScopeId]): Unit =
    _bootstrap_scopes = scopes

  private[ai] def isBootstrapScope(scope: ConcurrencyScopeId): Boolean =
    _bootstrap_scopes.contains(scope)
}

/** Deterministic task admission and one actual provider invocation per call. */
/** Local, lazy carrier for the versioned generic request through AiRunner wrappers. */
private[runtime] object AiAssignmentResolutionProtocol {
  import AiModelFamilyProfile.*
  private val _key = "ai.task.assignment"

  def runC(request: AiRecordRequest, home: java.nio.file.Path): Consequence[AiRecordResponse] = {
    val invalid: Consequence[AiRecordResponse] = Consequence.operationIllegal("ai.task.invalid", "Invalid Codex assignment resolution request")
    if (request.prompt.nonEmpty || request.properties.nonEmpty ||
        request.metadata.keySet != Set("ai.task.contract", _key)) return invalid
    val parsed = for {
      json <- request.metadata.get(_key).flatMap(parse(_).toOption)
      obj <- json.asObject
      if obj.keys.toSet == Set("family", "effort", "availability") || obj.keys.toSet == Set("role", "effort", "availability")
      effort <- json.hcursor.get[String]("effort").toOption.flatMap(org.simplemodeling.textus.ai.provider.codex.CodexReasoningLevel.parse)
      availability <- json.hcursor.get[String]("availability").toOption.flatMap(value => Availability.values.find(_.wire == value))
      target <- if (obj.contains("family")) json.hcursor.get[String]("family").toOption
        .flatMap(value => Family.values.find(_.wire == value)).map(AssignmentTarget.Explicit.apply)
        else json.hcursor.get[String]("role").toOption.flatMap(value => AiDispatchContract.CallerRole.readC(value).toOption)
          .map(AssignmentTarget.Role.apply)
    } yield AssignmentRequest(target, effort, availability)
    parsed match {
      case None => invalid
      case Some(value) => resolveAssignmentC(value, home).map { selected =>
        val origin = value.target match {
          case AssignmentTarget.Explicit(_) => "explicit"
          case AssignmentTarget.Role(_) => "role"
        }
        AiRecordResponse(Record.empty, None, Map(
          "ai.task.contract" -> assignmentCapability,
          "ai.task.selection_kind" -> origin,
          "ai.task.caller_family" -> selected.family.wire,
          "ai.task.caller_family_source" -> selected.source.wire,
          "ai.task.caller_family_revision" -> selected.profileRevision,
          "ai.task.caller_model" -> selected.model.value,
          "ai.task.caller_effort" -> selected.effort.id,
          "ai.task.caller_model_availability" -> selected.codexAvailability.wire))
      }
    }
  }
}

private[runtime] object AiLargeReviewRecordProtocol {
  import AiDispatchContract.*
  private val _parser = io.circe.jawn.JawnParser(allowDuplicateKeys = false)

  def runC(request: AiRecordRequest, execute: AiRecordRequest => Consequence[AiRecordResponse]): Consequence[AiRecordResponse] = {
    def _invalid_ = Consequence.operationIllegal[AiRecordResponse]("ai.task.review", "Invalid large WorkOrder request")
    val filecontract = request.metadata.get("ai.task.contract").contains(ClaudeFileWorkOrder.contract)
    val workorder = request.metadata.get("ai.task.contract").contains(ClaudeCodeStructuredExecution.largeWorkOrderContract)
    val contract = if (filecontract) ClaudeFileWorkOrder.contract
      else if (workorder) ClaudeCodeStructuredExecution.largeWorkOrderContract else ClaudeCodeStructuredExecution.largeContract
    val manifest = request.metadata.get(ClaudeFileWorkOrder.filesKey).flatMap(ClaudeFileWorkOrder.parseManifest)
    if (filecontract && manifest.isEmpty)
      return Consequence.operationIllegal("ai.task.review.file-scope", ClaudeFileWorkOrder.PreflightFailure.InvalidScope.reason)
    val workbytes = manifest.fold(request.prompt.getBytes(java.nio.charset.StandardCharsets.UTF_8).length.toLong)(_.originalBytes)
    if (workorder && workbytes <= 524288)
      return Consequence.operationIllegal("ai.task.review.input-limit", "Large WorkOrder requires more than 524288 UTF-8 bytes")
    val keys = request.metadata.keySet.filter(_.startsWith("ai.task."))
    val required = Set("ai.task.contract", "ai.task.review", AiWorkRouting.metadataKey) ++
      Option.when(filecontract)(ClaudeFileWorkOrder.filesKey)
    if (filecontract && !keys.contains(AiWorkRouting.metadataKey))
      return Consequence.operationIllegal("ai.task.review.work-routing", ClaudeFileWorkOrder.PreflightFailure.InvalidClassification.reason)
    if (!required.subsetOf(keys) || !keys.subsetOf(required + "ai.task.maximum_wait_millis")) return _invalid_
    val owner = request.properties.filter(_.name == reviewOwnerProperty).map(_.value) match {
      case Vector(value) => ReviewStateOwner._read_carrier(value, manifest.toVector.flatMap(_.authorityFields))
      case _ => None
    }
    val evaluator = request.properties.filter(_.name == AiResultEvaluator.propertyName).map(_.value) match {
      case Vector(value) => AiResultEvaluator._read_carrier(value)
      case _ => None
    }
    val verifier = request.properties.filter(_.name == ClaudeFileWorkOrder.admittedTextProperty)
    val validproperties = if (filecontract)
      request.properties.size == 3 && ClaudeFileWorkOrder.admittedText(verifier).nonEmpty
    else request.properties.size == 2
    if (!validproperties || owner.isEmpty || evaluator.isEmpty) return _invalid_
    val metadata = request.metadata.get("ai.task.review").flatMap(value => _parser.parse(value).toOption)
    val input = for {
      json <- metadata
      fields <- json.asObject
      if Set("requestId", "workIdentity", "candidateIdentity", "candidateRevision", "attemptId").subsetOf(fields.keys.toSet)
      if fields.keys.toSet.subsetOf(Set("requestId", "workIdentity", "candidateIdentity", "candidateRevision", "attemptId", "evidenceContinuation"))
      id <- json.hcursor.get[String]("requestId").toOption.filter(DispatchId.isValidValue)
      work <- json.hcursor.get[String]("workIdentity").toOption.filter(DispatchId.isValidValue)
      candidate <- json.hcursor.get[String]("candidateIdentity").toOption.filter(DispatchId.isValidValue)
      revision <- json.hcursor.get[String]("candidateRevision").toOption.filter(DispatchId.isValidValue)
      attempt <- json.hcursor.get[String]("attemptId").toOption.filter(DispatchId.isValidValue)
      continuation = json.hcursor.get[String]("evidenceContinuation").toOption
      if !fields.contains("evidenceContinuation") || continuation.exists(DispatchId.isValidValue)
    } yield (id, work, ReviewCandidate(candidate, revision), attempt, continuation)
    if (input.isEmpty) return _invalid_
    val (id, work, candidate, attempt, continuation) = input.get
    val schemac = request.schema.getString("schemaJson").fold(request.schema.toJsonStringC)(Consequence.success)
    schemac.flatMap { schema =>
      if (!filecontract && !AiGenericRecordProtocol._valid_review_packet(request.prompt, id, work, candidate, schema)) _invalid_
      else {
        val parsedshape = _parser.parse(schema).toOption
        val encodedbytes = parsedshape.flatMap { shape =>
          manifest match {
            case Some(value) => ClaudeFileWorkOrder.initialEnvelope(request, value, shape).map(_.size)
            case None => Some(Json.obj("prompt" -> Json.fromString(request.prompt), "schema" -> shape).noSpaces
              .getBytes(java.nio.charset.StandardCharsets.UTF_8).length)
          }
        }.getOrElse(0)
        val preflight = request.copy(properties = if (filecontract) verifier else Vector.empty, metadata = request.metadata - "ai.task.review" +
          ("ai.task.operation" -> "preflight"))
        def _observation_(response: AiRecordResponse): Option[io.circe.Json] =
          response.record.getString("observationJson").flatMap(value => _parser.parse(value).toOption)
        def _result_(status: String, reason: String, output: Record = Record.empty,
            model: Option[String] = None, receipt: Option[AiTaskReceipt] = None): AiRecordResponse =
          AiRecordResponse(output, model, Map("ai.task.contract" -> contract,
            "ai.task.id" -> id, "ai.task.work_identity" -> work, "ai.task.candidate_identity" -> candidate.identity,
            "ai.task.candidate_revision" -> candidate.revision, "ai.task.attempt_id" -> attempt,
            "ai.task.route" -> "claude-cli", "ai.task.disposition" -> status, "ai.task.reason" -> reason,
            "ai.task.encoded_bytes" -> (if (workorder || filecontract) workbytes else encodedbytes.toLong).toString) ++
            Option.when(workorder || filecontract)("ai.task.process_input_bytes" -> encodedbytes.toString) ++
            manifest.map(value => "ai.task.workspace_id" -> value.workspace.value) ++
            continuation.map("ai.task.evidence_continuation" -> _) ++
            receipt.toVector.flatMap(AiBoundedRecordProtocol.receiptMetadata).toMap)
        def _preflight_failure_(failure: ClaudeFileWorkOrder.PreflightFailure): Consequence[AiRecordResponse] = {
          val response = _result_("not-started", failure.reason)
          Consequence.success(response.copy(metadata = response.metadata + ("ai.task.preflight_stage" -> failure.stage)))
        }
        def _dispatch_(): Consequence[AiRecordResponse] = {
          val prepared = try execute(preflight).toOption catch { case scala.util.control.NonFatal(_) => None }
          val observed = prepared.flatMap(_observation_)
          val program = observed.flatMap(_.hcursor.get[String]("program").toOption)
          val model = prepared.flatMap(_.metadata.get("ai.execution.selected_model"))
          val effort = prepared.flatMap(_.metadata.get("ai.execution.selected_effort"))
          if (!observed.exists(_.hcursor.get[String]("disposition").toOption.contains("ready")) ||
              program.isEmpty || model.isEmpty || (filecontract && effort.isEmpty)) {
            val reason = observed.flatMap(_.hcursor.get[String]("reason").toOption)
            val failure = ClaudeFileWorkOrder.PreflightFailure.values.find(value => reason.contains(value.reason))
            if (filecontract) failure.fold {
              val response = _result_("not-started", "work-order-preflight-unconfirmed")
              Consequence.success(response.copy(metadata = response.metadata + ("ai.task.preflight_stage" -> "process-resolution")))
            }(_preflight_failure_)
            else Consequence.success(_result_("not-started", "large-program-unavailable"))
          }
          else {
            val binding = ReviewExternalBinding(RequestId(id), WorkId(work), candidate, Route.ClaudeCli,
              ConcreteModelId(model.get), AttemptId(attempt), continuation)
            val admission = ReviewStateOwner._admit(owner.get, binding)
            if (admission.isLeft) Consequence.success(_result_("not-started", admission.swap.toOption.get))
            else {
              val invocation = preflight.copy(metadata = preflight.metadata + ("ai.task.operation" -> "execute") +
                ("ai.task.expected_program" -> program.get) + ("ai.task.expected_model" -> model.get) ++
                effort.map("ai.task.expected_effort" -> _))
              var interrupted = false
              def _observe_result_[A](read: => Option[A]): Option[A] = try read catch {
                case _: InterruptedException =>
                  interrupted = true
                  // Recording the admitted outcome precedes restoring cancellation to the caller.
                  Thread.interrupted()
                  None
                case scala.util.control.NonFatal(_) => None
              }
              val execution = _observe_result_(execute(invocation).toOption)
              val cursor = execution.flatMap(_observation_).map(_.hcursor)
              val changes = if (filecontract) execution.toVector.flatMap(_.metadata.get("ai.task.changed_paths"))
                else Vector.empty[String]
              val disposition = cursor.flatMap(_.get[String]("disposition").toOption).getOrElse("uncertain")
              val observedreason = cursor.flatMap(_.get[String]("reason").toOption).filter(
                Set("not-started", "authentication", "usage-limit", "schema-mismatch", "invalid-response", "process-failed",
                  "timed-out", ClaudeFileWorkOrder.contentMismatch))
              val actual = cursor.flatMap(_.get[String]("model").toOption)
                .filter(AiWorkRouting._matches_claude(model.get, _))
              val tokens = cursor.flatMap(_.get[Long]("totalTokens").toOption).filter(_ >= 0)
              val receipt = AiTaskReceipt(actual.map(_ => "claude-code"), actual, None, None,
                tokens.fold(AiTaskUsage.Unknown)(value => AiTaskUsage.Measured(value, None)))
              val output = for {
                json <- cursor.flatMap(_.downField("output").focus)
                shape <- _parser.parse(schema).toOption
                projected <- TextusAiRecordProjection.project(json, shape).toOption
              } yield projected
              val evaluated = if (disposition == "completed" && actual.nonEmpty && output.nonEmpty)
                _observe_result_(Some(evaluator.get.evaluate(output.get)))
                else None
              val (status, reason, finalstate, record) = (disposition, evaluated) match {
                case ("not-started", _) if (!workorder && !filecontract) || (actual.isEmpty && tokens.isEmpty &&
                    changes.forall(_ == "[]")) =>
                  ("not-started", "claude-not-started", ReviewExternalDisposition.NotStarted, Record.empty)
                case ("completed", Some(AiResultEvaluation.Accepted)) =>
                  ("completed", "accepted", ReviewExternalDisposition.Completed, output.get)
                case ("completed", Some(AiResultEvaluation.NeedsAdditionalContext)) =>
                  ("needs-additional-context", "needs-evidence", ReviewExternalDisposition.NeedsEvidence, output.get)
                case ("completed", Some(AiResultEvaluation.Rejected(reason))) if
                    Option(reason).exists(_.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) =>
                  ("no-usable-answer", reason, ReviewExternalDisposition.Failed, output.get)
                case ("completed", _) if actual.nonEmpty && output.nonEmpty =>
                  ("evaluation-failed", "review-evaluation-failed", ReviewExternalDisposition.Failed, output.get)
                case ("refused", _) => ("api-failed", observedreason.getOrElse("claude-refused"), ReviewExternalDisposition.Failed, Record.empty)
                case ("timed-out", _) => ("api-uncertain", "claude-process-timeout", ReviewExternalDisposition.Uncertain, Record.empty)
                case ("uncertain", _) if observedreason.contains(ClaudeFileWorkOrder.contentMismatch) =>
                  ("api-uncertain", ClaudeFileWorkOrder.contentMismatch, ReviewExternalDisposition.Uncertain, Record.empty)
                case _ => ("api-uncertain", "claude-result-unconfirmed", ReviewExternalDisposition.Uncertain, Record.empty)
              }
              val typed = AiDispatchContract._receipt_c(Some(receipt)).toOption.flatten
              val recorded = try ReviewStateOwner._observe(owner.get, binding, finalstate, typed)
                finally {
                  if (interrupted || filecontract && execution.exists(_.metadata.contains(ClaudeFileWorkOrder.interruptedKey)))
                    Thread.currentThread().interrupt()
                }
              val response = if (recorded) _result_(status, reason, record, actual, Some(receipt))
                else _result_("api-uncertain", "review-outcome-recording-failed", record, actual, Some(receipt))
              val classification = prepared.toVector.flatMap(_.metadata.filter { case (key, _) =>
                Set("ai.task.work_kind", "ai.task.work_purpose", "ai.task.execution_class", "ai.task.independence_required")(key)
              })
              val provenance = Map("ai.execution.selected_model" -> model.get, "ai.execution.program" -> program.get) ++
                effort.map("ai.execution.selected_effort" -> _) ++
                cursor.flatMap(_.get[Long]("elapsedMillis").toOption).map(value => "ai.execution.elapsed_millis" -> value.toString) ++
                cursor.flatMap(_.get[Int]("exitCode").toOption).map(value => "ai.execution.exit_code" -> value.toString)
              Consequence.success(response.copy(metadata = response.metadata ++ provenance ++ classification ++
                changes.headOption.map("ai.task.changed_paths" -> _) ++
                Option.when(!recorded && status == "no-usable-answer")("ai.task.result_rejection_reason" -> reason)))
            }
          }
        }
        if (encodedbytes <= 0 || encodedbytes > ClaudeCodeStructuredExecution.largeInputBytes) {
          if (filecontract)
            _preflight_failure_(if (parsedshape.isEmpty) ClaudeFileWorkOrder.PreflightFailure.InvalidSchema
              else ClaudeFileWorkOrder.PreflightFailure.InvalidEnvelope)
          else Consequence.operationIllegal("ai.task.review.input-limit", "Large review process input exceeds its UTF-8 byte limit")
        } else _dispatch_()
      }
    }
  }
}

private[runtime] object AiGenericRecordProtocol {
  private val _contract = "textus-ai.generic-dispatch.v1"
  private val _property = "textus-ai.generic-dispatch.encoder"
  private val _required_fields = Set("id", "workIdentity", "resultIdentity", "contextAccess",
    "requiredCapabilities", "requiredTools", "maxLatencyMillis", "budgetMicrounits",
    "maxOutputCharacters", "maxInputBytes", "callerEligible")
  private val _optional_fields = Set("reasoning", "requestedModel", "callerModel", "callerEffort", "workKind",
    "thinkingModel", "diagnosticTarget", "routingPolicy", "callerRole", "claudeAllowed") ++ AiWorkRouting._fields

  private[runtime] final case class ReviewInput(candidate: AiDispatchContract.ReviewCandidate,
    owner: AiDispatchContract.ReviewStateOwner, continuation: Option[String], route: Option[AiDispatchContract.Route],
    workOrder: Boolean)

  private[runtime] def _valid_review_packet(content: String, request: String, work: String,
      candidate: AiDispatchContract.ReviewCandidate, schema: String): Boolean = {
    val parser = io.circe.jawn.JawnParser(allowDuplicateKeys = false)
    val parsed = parser.parse(content).toOption
    val shape = parser.parse(schema).toOption
    parsed.exists { json =>
      val cursor = json.hcursor
      json.asObject.exists(_.keys.toSet == Set("requestId", "workIdentity", "candidateIdentity", "candidateRevision",
        "work", "acceptance", "evidence", "outputShape")) &&
        cursor.get[String]("requestId").toOption.contains(request) &&
        cursor.get[String]("workIdentity").toOption.contains(work) &&
        cursor.get[String]("candidateIdentity").toOption.contains(candidate.identity) &&
        cursor.get[String]("candidateRevision").toOption.contains(candidate.revision) &&
        Vector("work", "acceptance", "evidence").forall(name => cursor.downField(name).focus.exists(!_.isNull)) &&
        cursor.downField("outputShape").focus.exists(value => value.isObject && shape.contains(value))
    }
  }

  def runReviewC(req: AiRecordRequest, binding: Option[AiBoundedRecordBinding],
      dispatch: (AiDispatchContract.Intent, AiDispatchContract.Encoder, Option[AiExecutionClass],
        Option[AiDiagnosticTarget], Option[AiResultEvaluator]) => Consequence[AiDispatchContract.Outcome],
      sink: ProviderRouteLog.Sink, profiles: AiProfileConfig, claude: Option[AiBoundedRecordBinding])
      (using ExecutionContext): Consequence[AiRecordResponse] = {
    import AiDispatchContract.*
    val workorder = req.metadata.get("ai.task.contract").contains(workOrderCapability)
    val contract = if (workorder) workOrderCapability else reviewCapability
    val invalid = Consequence.operationIllegal[AiRecordResponse]("ai.task.review", "Invalid candidate-bound WorkOrder request")
    val owner = req.properties.filter(_.name == reviewOwnerProperty).map(_.value) match {
      case Vector(value) => ReviewStateOwner._read_carrier(value)
      case _ => None
    }
    val parsed = req.metadata.get("ai.task.review").flatMap(value =>
      io.circe.jawn.JawnParser(allowDuplicateKeys = false).parse(value).toOption)
    val input = for {
      json <- parsed
      fields <- json.asObject
      if Set("candidateIdentity", "candidateRevision").subsetOf(fields.keys.toSet)
      if fields.keys.toSet.subsetOf(Set("candidateIdentity", "candidateRevision", "evidenceContinuation", "continuationRoute"))
      identity <- json.hcursor.get[String]("candidateIdentity").toOption.filter(DispatchId.isValidValue)
      revision <- json.hcursor.get[String]("candidateRevision").toOption.filter(DispatchId.isValidValue)
      continuation = json.hcursor.get[String]("evidenceContinuation").toOption
      if !fields.contains("evidenceContinuation") || continuation.exists(DispatchId.isValidValue)
      route = json.hcursor.get[String]("continuationRoute").toOption.flatMap {
        case "local-ollama" => Some(Route.Local)
        case "openai-daily" => Some(Route.OpenAiDaily)
        case "openai-complimentary-monthly" => Some(Route.OpenAiMonthly)
        case "openai-prepaid-credit" if workorder => Some(Route.OpenAiPrepaidCredit)
        case "claude-cli" => Some(Route.ClaudeCli)
        case _ => None
      }
      if continuation.nonEmpty == route.nonEmpty
      if !fields.contains("continuationRoute") || route.nonEmpty
      selected <- owner
    } yield ReviewInput(ReviewCandidate(identity, revision), selected, continuation, route, workorder)
    if (req.metadata.keySet.filter(_.startsWith("ai.task.")) !=
        Set("ai.task.contract", "ai.task.generic", "ai.task.review") || input.isEmpty) invalid
    else {
      val generic = req.copy(metadata = req.metadata - "ai.task.review" + ("ai.task.contract" -> _contract),
        properties = req.properties.filterNot(_.name == reviewOwnerProperty))
      runC(generic, binding, dispatch, sink, profiles, claude, input).map(response =>
        response.copy(metadata = response.metadata + ("ai.task.contract" -> contract)))
    }
  }

  def runC(req: AiRecordRequest, binding: Option[AiBoundedRecordBinding],
      dispatch: (AiDispatchContract.Intent, AiDispatchContract.Encoder, Option[AiExecutionClass],
        Option[AiDiagnosticTarget], Option[AiResultEvaluator]) => Consequence[AiDispatchContract.Outcome],
      sink: ProviderRouteLog.Sink = ProviderRouteLog.default, profiles: AiProfileConfig = AiProfileConfig.empty,
      claude: Option[AiBoundedRecordBinding] = None, review: Option[ReviewInput] = None)
      (using ExecutionContext): Consequence[AiRecordResponse] = {
    def invalid = Consequence.operationIllegal("ai.task.invalid", "Invalid generic dispatch request")
    val taskKeys = req.metadata.keySet.filter(_.startsWith("ai.task."))
    val carriers = req.properties.filter(_.name == _property)
    if (taskKeys != Set("ai.task.contract", "ai.task.generic") || carriers.size != 1) return invalid
    val supplier = carriers.head.value match {
      case s: java.util.function.Supplier[?] => s
      case _ => return invalid
    }
    val evaluator = req.properties.filter(_.name == AiResultEvaluator.propertyName).map(_.value) match {
      case Vector() => None
      case Vector(value) => AiResultEvaluator._read_carrier(value) match {
        case Some(carrier) => Some(carrier)
        case None => return invalid
      }
      case _ => return invalid
    }
    val parsed = req.metadata.get("ai.task.generic").flatMap(s => Option(s)).flatMap(s => parse(s).toOption)
    val obj = parsed.flatMap(_.asObject).getOrElse(return invalid)
    if (!_required_fields.subsetOf(obj.keys.toSet) || (obj.keys.toSet -- _required_fields -- _optional_fields).nonEmpty) return invalid
    val cursor = Json.fromJsonObject(obj).hcursor
    def _string_(name: String): Option[String] = cursor.get[String](name).toOption.filter(s => s.nonEmpty && s == s.trim && !s.exists(_.isControl))
    def _optional_string_(name: String): Option[Option[String]] =
      if (!obj.contains(name)) Some(None) else _string_(name).map(Some(_))
    val work = if (obj.keys.exists(AiWorkRouting._fields)) AiWorkRouting._read_c(cursor) match {
      case Consequence.Success(value) => Some(value)
      case Consequence.Failure(conclusion) => return Consequence.Failure(conclusion)
    } else None
    if (work.exists(value => obj.contains("reasoning") &&
        !_string_("reasoning").contains(value.executionClass.id)))
      return Consequence.operationIllegal("ai.task.execution-class", "reasoning and executionClass disagree")
    val claudeallowed = if (!obj.contains("claudeAllowed")) false
      else if (work.isEmpty) return invalid
      else cursor.get[Boolean]("claudeAllowed") match {
        case Right(value) => value
        case Left(_) => return invalid
      }
    val values = for {
      id <- _string_("id"); workid <- _string_("workIdentity"); result <- _string_("resultIdentity")
      context <- _string_("contextAccess").flatMap {
        case "supplied-content" => Some(AiGenericContextAccess.SuppliedContent)
        case "caller-local" => Some(AiGenericContextAccess.CallerLocal)
        case _ => None
      }
      reasoning <- work.map(_.executionClass.id).orElse(_string_("reasoning"))
      capabilities <- cursor.get[Vector[String]]("requiredCapabilities").toOption
      tools <- cursor.get[Vector[String]]("requiredTools").toOption
      if (capabilities ++ tools).forall(s => s.nonEmpty && s == s.trim && !s.exists(_.isControl))
      latency <- cursor.get[Long]("maxLatencyMillis").toOption
      budget <- cursor.get[Long]("budgetMicrounits").toOption
      output <- cursor.get[Int]("maxOutputCharacters").toOption
      input <- cursor.get[Int]("maxInputBytes").toOption
      eligible <- cursor.get[Boolean]("callerEligible").toOption
      model <- _optional_string_("requestedModel"); caller <- _optional_string_("callerModel"); effort <- _optional_string_("callerEffort")
      kind <- _optional_string_("workKind")
      if kind.forall(_.matches("[a-z0-9]+(?:-[a-z0-9]+)*"))
      if latency > 0 && latency <= AiTaskDeadline.maxMillis && budget >= 0 && output > 0 && input > 0
    } yield (id, workid, result, context, reasoning, capabilities.toSet, tools.toSet, latency, budget, output, input, eligible, model, caller, effort, kind)
    val v = values.getOrElse(return invalid)
    val thinking = _optional_string_("thinkingModel") match {
      case Some(Some(value)) => AiDispatchContract.ThinkingModel.fromWireC(value) match {
        case Consequence.Success(model) => Some(model)
        case Consequence.Failure(conclusion) => return Consequence.Failure(conclusion)
      }
      case Some(None) => None
      case None => return invalid
    }
    if (thinking.nonEmpty && (v._14.nonEmpty || v._15.nonEmpty || (work.isEmpty && v._13.nonEmpty))) return invalid
    val callerrole = _optional_string_("callerRole") match {
      case Some(None) => None
      case Some(Some(role)) if thinking.nonEmpty && v._12 && v._4 == AiGenericContextAccess.CallerLocal =>
        AiDispatchContract.CallerRole.readC(role) match {
          case Consequence.Success(value) => Some(value)
          case Consequence.Failure(conclusion) => return Consequence.Failure(conclusion)
        }
      case _ => return invalid
    }
    val diagnostictarget = _optional_string_("diagnosticTarget") match {
      case Some(None) => None
      case Some(Some(value)) if work.isEmpty && thinking.nonEmpty && !v._12 && v._4 == AiGenericContextAccess.SuppliedContent =>
        Some(AiDiagnosticTarget.values.find(_.wire == value).getOrElse(return invalid))
      case _ => return invalid
    }
    val routingpolicy = _optional_string_("routingPolicy") match {
      case Some(None) => AiDispatchContract.RoutingPolicy.Default
      case Some(Some(value)) if (thinking.nonEmpty || work.nonEmpty) && diagnostictarget.isEmpty =>
        AiDispatchContract.RoutingPolicy.fromWireC(value) match {
          case Consequence.Success(policy) => policy
          case Consequence.Failure(conclusion) => return Consequence.Failure(conclusion)
        }
      case _ => return invalid
    }
    val workorder = review.exists(_.workOrder)
    val validreview = if (workorder) obj.contains("routingPolicy") && work.exists(value =>
      AiWorkRouting._supports_work_order(value.kind))
    else routingpolicy == AiDispatchContract.RoutingPolicy.VerifiedFree && work.exists(value =>
      value.kind == AiDispatchContract.WorkKind.IndependentReview && value.independenceRequired)
    if (review.nonEmpty && (!validreview || thinking.nonEmpty || evaluator.isEmpty || obj.contains("claudeAllowed") ||
        v._4 != AiGenericContextAccess.SuppliedContent || v._7.nonEmpty || v._12 || v._13.nonEmpty ||
        !AiDispatchContract.DispatchId.isValidValue(v._1) || !AiDispatchContract.DispatchId.isValidValue(v._2))) return invalid
    val reviewrun = review.map(value => new AiReviewRun(AiDispatchContract.RequestId(v._1),
      AiDispatchContract.WorkId(v._2), value.candidate, value.owner, value.continuation, value.route, value.workOrder))
    req.schema.toJsonStringC.flatMap { schema =>
      val request = AiGenericTaskRequest(v._1, v._2, v._3, v._4, v._5, schema, v._6, v._7,
        v._8, v._9, v._10, v._11, v._13, v._14, v._15, v._12, v._16)
      val encoder = new AiGenericTaskEncoder {
        def encode(r: AiGenericTaskRequest): Consequence[AiTaskPackage] = {
          val supplied = try supplier.get() catch {
            case scala.util.control.NonFatal(_) => return Consequence.operationIllegal("ai.task.encoder", "Generic encoder threw before dispatch")
          }
          supplied match {
            case result: Consequence[?] => result.flatMap {
              case content: String if content.nonEmpty && content.length <= 1000000 &&
                  review.forall(value => _valid_review_packet(content, r.id, r.workIdentity, value.candidate, schema)) =>
                Consequence.success(AiTaskPackage(r.workIdentity, r.resultIdentity, content))
              case _ => Consequence.operationIllegal("ai.task.encoder", "Invalid generic encoder content")
            }
            case _ => Consequence.operationIllegal("ai.task.encoder", "Invalid generic encoder result")
          }
        }
      }
      val routed = thinking match {
        case Some(model) => _dispatch_typed_c(req.schema, request, model, supplier, diagnostictarget,
          routingpolicy, callerrole, work, claudeallowed,
          (intent, encoder, issuedclass, target) => dispatch(intent, encoder, issuedclass, target, evaluator))
        case None =>
          val kind = request.workKind.flatMap(AiDispatchContract.WorkKind.fromWire)
          val classification = work.orElse(AiWorkRouting._legacy(kind, AiExecutionClass.parse(request.reasoning)))
          for {
            output <- if (evaluator.nonEmpty || work.nonEmpty) AiStructuredOutputSchema.fromRecordC(req.schema).map(Some(_))
              else Consequence.success(Option.empty[AiStructuredOutputSchema])
            plan <- classification.fold(Consequence.success(Option.empty[AiWorkRouting.Plan]))(value =>
              profiles._work_route_c(value, request.requestedModel).map(value => Some(value.copy(claudeAllowed = claudeallowed || review.nonEmpty))))
            bounded = request.copy(
              reasoning = plan.fold(request.reasoning)(_.classification.executionClass.id),
              callerModel = request.callerModel.filter(model => plan.forall(AiWorkRouting._safe_caller(_, model))),
              callerEligible = request.callerEligible && plan.forall(p => !p.classification.difficultReview ||
                request.callerModel.exists(AiWorkRouting._safe_caller(p, _))))
          } yield {
            val outcome = AiTaskRunner._run_generic_with_schema_c(bounded, encoder, binding, output, kind, sink,
              routingPolicy = routingpolicy, evaluator = evaluator, rawDispatch = true, workRouting = plan, claudeBinding = claude,
              review = reviewrun)
            outcome._work_routing = plan
            outcome -> Option.empty[AiModelFamilyProfile.Selection]
          }
      }
      routed.flatMap { case (outcome, familyselection) =>
      outcome.decision match {
      case AiGenericTaskDecision.EncodingFailed(failure) => failure.flatMap(_ => invalid)
      case AiGenericTaskDecision.PreparationFailed(failure) => failure.flatMap(_ => invalid)
      case _ =>
        val (status, reason, model, record, callerModel, callerEffort) = outcome.decision match {
          case AiGenericTaskDecision.CallerExecution(m, e, why) =>
            ("caller-execution", Some(why), None, Record.empty, m, e)
          case AiGenericTaskDecision.CallerAfterApi(m, e, why, _, _) =>
            ("caller-execution", Some(why), None, Record.empty, m, e)
          case AiGenericTaskDecision.Unavailable(why) => ("unavailable", Some(why), None, Record.empty, None, None)
          case AiGenericTaskDecision.Indeterminate(why, _) => ("api-uncertain", Some(why), None, Record.empty, None, None)
          case AiGenericTaskDecision.Unconfirmed(why) => ("api-uncertain", Some(why), None, Record.empty, None, None)
          case AiGenericTaskDecision.NoUsableAnswer => ("no-usable-answer", None, None, Record.empty, None, None)
          case AiGenericTaskDecision.NeedsAdditionalContext(answer) =>
            ("needs-additional-context", None, outcome.evidence.receipt.flatMap(_.actualModel), answer, None, None)
          case AiGenericTaskDecision.EvaluationFailed(why) => ("evaluation-failed", Some(why), None, Record.empty, None, None)
          case AiGenericTaskDecision.RoutePreparationFailed(why) =>
            ("route-preparation-failed", Some(why), None, Record.empty, None, None)
          case AiGenericTaskDecision.EncodingFailed(_) => ("unavailable", Some("generic encoder failed"), None, Record.empty, None, None)
          case AiGenericTaskDecision.PreparationFailed(_) => ("unavailable", Some("bounded API preparation failed"), None, Record.empty, None, None)
          case AiGenericTaskDecision.ApiResult(result) => result match {
            case AiTaskResult.Completed(_, attempt) => attempt.dispatch match {
              case AiTaskDispatch.Completed(output, receipt) => ("api-completed", None, receipt.actualModel, output, None, None)
              case _ => ("api-uncertain", Some("inconsistent completed result"), None, Record.empty, None, None)
            }
            case AiTaskResult.Declined(_, why) => ("api-declined", Some(why), None, Record.empty, None, None)
            case AiTaskResult.ProviderDeclined(_, attempt) => attempt.dispatch match {
              case AiTaskDispatch.Declined(why, _) => ("api-declined", Some(why), None, Record.empty, None, None)
              case _ => ("api-uncertain", Some("inconsistent declined result"), None, Record.empty, None, None)
            }
            case AiTaskResult.Failed(_, attempt) => attempt.dispatch match {
              case AiTaskDispatch.Failed(why, _) => ("api-failed", Some(why), None, Record.empty, None, None)
              case _ => ("api-uncertain", Some("inconsistent failed result"), None, Record.empty, None, None)
            }
            case AiTaskResult.Uncertain(_, attempt) => attempt.dispatch match {
              case AiTaskDispatch.Uncertain(why, _) => ("api-uncertain", Some(why), None, Record.empty, None, None)
              case _ => ("api-uncertain", Some("inconsistent uncertain result"), None, Record.empty, None, None)
            }
          }
        }
        val apiDisposition: Consequence[Map[String, String]] = outcome.decision match {
          case AiGenericTaskDecision.CallerAfterApi(_, _, why, previous, original) =>
            _api_observation_c(request, previous, why, original, outcome.evidence).map { observation =>
              Map("ai.task.api_disposition" -> previous.wire, "ai.task.api_result" -> observation.noSpaces)
            }
          case _ => Consequence.success(Map.empty[String, String])
        }
        for {
          api <- apiDisposition
          evaluations <- _evaluation_evidence_c(outcome.routeAttempts)
        } yield {
          val metadata = Map("ai.task.contract" -> _contract, "ai.task.id" -> request.id, "ai.task.disposition" -> status) ++
            Option.when(workorder)("ai.task.work_identity" -> request.workIdentity) ++
            thinking.map(model => "ai.task.thinking_model" -> model.wire) ++ outcome._work_routing.toVector.flatMap(AiWorkRouting._metadata) ++
            Option.when(thinking.nonEmpty || work.nonEmpty)("ai.task.routing_policy" -> routingpolicy.wire) ++
            diagnostictarget.map(target => "ai.task.diagnostic_target" -> target.wire) ++
            diagnostictarget.flatMap(_ => record.getString(TextusAiRecordProjection.diagnosticEffortKey))
              .map("ai.execution.reasoning_effort" -> _) ++
            api ++ (if (outcome.routeAttempts.isEmpty) Map.empty[String, String] else Map("ai.task.route_attempts" -> Json.obj((Vector[(String, Json)](
              "schema_version" -> Json.fromString("textus-ai.route-attempts.v1"), "request_id" -> Json.fromString(request.id),
              "work_identity" -> Json.fromString(request.workIdentity), "attempts" -> Json.fromValues(outcome.routeAttempts.map { a =>
                Json.obj((Vector[(String, Json)]("attempt_id" -> Json.fromString(a.attemptId), "route" -> Json.fromString(a.route.wire),
                  "disposition" -> Json.fromString(a.outcome), "elapsed_millis" -> Json.fromLong(a.elapsedMillis)) ++
                  a.reason.map(x => "reason" -> Json.fromString(x)) ++ a.inputLimit.map(limit => "input_limit" -> Json.obj(
                    "model" -> Json.fromString(limit.model), "encoded_bytes" -> Json.fromInt(limit.encodedBytes),
                    "maximum_bytes" -> Json.fromInt(limit.maximumBytes))) ++
                  a.dispatchObservation.map(value => "dispatch_selection" -> Json.obj((Vector(
                    "model" -> Json.fromString(value.model)) ++ value.effort.map("effort" -> Json.fromString(_)) ++
                    value.reservedTokens.map("reserved_tokens" -> Json.fromLong(_)))*)) ++
                  a.inputCount.map(value => "input_count" -> Json.obj(
                    (Vector("disposition" -> Json.fromString(value.wire)) ++ (value match {
                      case AiInputCountObservation.Counted(tokens) => Vector("tokens" -> Json.fromLong(tokens))
                      case _ => Vector.empty
                    }))*)) ++
                  evaluations.get(a.attemptId).map("evaluation" -> _) ++ a.receipt.map(r => "receipt" -> Json.obj((
                    AiBoundedRecordProtocol.receiptMetadata(r).toVector.map { case (k, v) => k -> Json.fromString(v) } :+
                    ("usage_kind" -> Json.fromString(AiBoundedRecordProtocol.usageKind(r.usage))))*)))*)
              })) ++ (outcome.decision match {
                case AiGenericTaskDecision.ApiResult(_: AiTaskResult.Completed) | AiGenericTaskDecision.NeedsAdditionalContext(_) =>
                  outcome.routeAttempts.lastOption
                  .filter(_.outcome == "completed").map(a => "active_attempt_id" -> Json.fromString(a.attemptId)).toVector
                case _ => Vector.empty
              }))*).noSpaces)) ++ reason.map("ai.task.reason" -> _) ++ outcome.evidence.encodedBytes.map(n => "ai.task.encoded_bytes" -> n.toString) ++
            callerrole.map(role => "ai.task.caller_role" -> role.wire) ++
            callerModel.map("ai.task.caller_model" -> _) ++ callerEffort.map("ai.task.caller_effort" -> _) ++
            familyselection.toVector.flatMap(selection => Vector(
              "ai.task.caller_family_capability" -> AiModelFamilyProfile.capability,
              "ai.task.caller_family" -> selection.family.wire,
              "ai.task.caller_family_source" -> selection.source.wire,
              "ai.task.caller_family_revision" -> selection.profileRevision,
              "ai.task.caller_model_availability" -> selection.codexAvailability.wire)) ++
            outcome.evidence.receipt.toVector.flatMap(AiBoundedRecordProtocol.receiptMetadata).toMap ++
            outcome.evidence.receipt.filter(_.reservationBasis.contains("verified-daily-reservation")).map(_ => "ai.usage.allowance_admission" -> "verified-included")
          AiRecordResponse(record, model, metadata)
        }
      }
      }
    }
  }

  private def _evaluation_evidence_c(attempts: Vector[AiGenericRouteAttempt]): Consequence[Map[String, Json]] = {
    def _observation_c_(evidence: AiResultEvaluationEvidence): Consequence[Json] = {
      import AiResultEvaluationObservation.*
      val fields = Vector("disposition" -> Json.fromString(evidence.observation.wire),
        "elapsed_millis" -> Json.fromLong(evidence.elapsedMillis))
      val observed = evidence.observation match {
        case Rejected(reason, answer) => Some((reason, None, answer))
        case Failed(reason, cause, answer) => Some((reason, cause, answer))
        case _ => None
      }
      observed match {
        case None => Consequence.success(Json.obj(fields*))
        case Some((reason, cause, answer)) =>
          answer.toJsonStringC.flatMap(raw => parse(raw) match {
            case Right(json) => Consequence.success(Json.obj((fields ++ Vector("reason_id" -> Json.fromString(reason),
              "answer" -> json) ++ cause.map("cause" -> Json.fromString(_)))*))
            case Left(_) => Consequence.operationIllegal("ai.task.result-evaluation", "Cannot encode evaluated result evidence")
          })
      }
    }
    attempts.foldLeft(Consequence.success(Map.empty[String, Json])) { (previous, attempt) =>
      attempt.evaluation.fold(previous)(evidence => for {
        result <- previous
        json <- _observation_c_(evidence)
      } yield result.updated(attempt.attemptId, json))
    }
  }

  private def _dispatch_typed_c(schema: Record, request: AiGenericTaskRequest, thinking: AiDispatchContract.ThinkingModel,
      supplier: java.util.function.Supplier[?], target: Option[AiDiagnosticTarget], policy: AiDispatchContract.RoutingPolicy,
      callerRole: Option[AiDispatchContract.CallerRole], work: Option[AiWorkRouting.Classification], claudeAllowed: Boolean,
      dispatch: (AiDispatchContract.Intent, AiDispatchContract.Encoder, Option[AiExecutionClass],
        Option[AiDiagnosticTarget]) => Consequence[AiDispatchContract.Outcome]): Consequence[(AiGenericTaskOutcome, Option[AiModelFamilyProfile.Selection])] = {
    import AiDispatchContract.*
    def _identities_c_[A <: org.goldenport.datatype.ExternalId](values: Set[String])
      (build: String => A): Consequence[Set[A]] =
      values.foldLeft(Consequence.success(Set.empty[A])) { (result, raw) =>
        for {
          accumulated <- result
          value <- _external_id_c(raw)(build)
        } yield accumulated + value
      }
    val encoder = new Encoder {
      def encode(intent: Intent): Consequence[Payload] = supplier.get() match {
        case result: Consequence[?] => result.flatMap {
          case value: String => Payload.fromWireC(value)
          case _ => Consequence.operationIllegal("ai.task.encoder", "Invalid generic encoder content")
        }
        case _ => Consequence.operationIllegal("ai.task.encoder", "Invalid generic encoder result")
      }
    }
    for {
      requestid <- _dispatch_id_c(request.id)(RequestId.apply)
      workid <- _dispatch_id_c(request.workIdentity)(WorkId.apply)
      resultcontractid <- _dispatch_id_c(request.resultIdentity)(ResultContractId.apply)
      kind <- request.workKind.fold(Consequence.success(Option.empty[WorkKind]))(
        value => WorkKind.fromWireC(value).map(Some(_)))
      output <- if (target.nonEmpty) AiStructuredOutputSchema.fromDiagnosticRecordC(schema)
        else AiStructuredOutputSchema.fromRecordC(schema)
      capabilities <- _identities_c_(request.requiredCapabilities)(CapabilityId.apply)
      tools <- _identities_c_(request.requiredTools)(ToolId.apply)
      limits <- Limits.fromWireC(request.maxLatencyMillis, request.budgetMicrounits, request.maxOutputCharacters, request.maxInputBytes)
      intent = Intent(requestId = requestid, workId = workid, resultContractId = resultcontractid,
        thinking = thinking, kind = kind, context = request.contextAccess, schema = output,
        capabilities = capabilities, tools = tools, limits = limits, callerAllowed = request.callerEligible, routingPolicy = policy,
        callerRole = callerRole)
      issuedclass = if (target.isEmpty) AiExecutionClass.parse(request.reasoning) else None
      outcome <- {
        intent._classified_work = work
        intent._exact_model = request.requestedModel
        intent._claude_allowed = claudeAllowed
        dispatch(intent, encoder, issuedclass, target)
      }
    } yield (outcome.transport, outcome.decision match {
      case Decision.Caller(selection, _, _) => selection.familySelection
      case _ => None
    })
  }

  private def _api_observation_c(request: AiGenericTaskRequest, disposition: AiGenericApiDisposition,
      reason: String, original: Option[AiTaskResult], evidence: AiGenericTaskEvidence): Consequence[Json] = {
    def str(s: String): Json = Json.fromString(s)
    def opt(s: Option[String]): Json = s.map(str).getOrElse(Json.Null)
    def long(s: Option[Long]): Json = s.map(Json.fromLong).getOrElse(Json.Null)
    def strings(s: Set[String]): Json = Json.fromValues(s.toVector.sorted.map(str))
    def digest(s: String): String = java.security.MessageDigest.getInstance("SHA-256")
      .digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8)).map(b => f"${b & 0xff}%02x").mkString
    def requestJson(r: AiTaskRequest): Json = Json.obj(
      "id" -> str(r.id), "kind" -> str(r.kind),
      "input" -> Json.obj("reference" -> str(r.input.reference), "provenance" -> str(r.input.provenance),
        "content_sha256" -> str(digest(r.input.content))),
      "output_schema_sha256" -> str(digest(r.outputSchema)), "required_capabilities" -> strings(r.requiredCapabilities),
      "required_tools" -> strings(r.requiredTools), "reasoning" -> str(r.reasoning),
      "max_latency_millis" -> Json.fromLong(r.maxLatencyMillis), "budget_microunits" -> Json.fromLong(r.budgetMicrounits),
      "prefer_included_quota" -> Json.fromBoolean(r.preferIncludedQuota), "allow_paid_overage" -> Json.fromBoolean(r.allowPaidOverage),
      "max_output_characters" -> Json.fromInt(r.maxOutputCharacters), "requested_model" -> opt(r.requestedModel),
      "allowance_mode" -> str(r.allowanceMode.toString))
    def receiptJson(r: AiTaskReceipt): Json = Json.obj((AiBoundedRecordProtocol.receiptMetadata(r).toVector.map {
      case (k, v) => k -> str(v)
    } :+ ("usage_kind" -> str(AiBoundedRecordProtocol.usageKind(r.usage))))* )
    val (kind, source, attempt, decline) = original match {
      case Some(AiTaskResult.Declined(r, why)) => (Some("declined"), Some(r), None, Some(why))
      case Some(AiTaskResult.Completed(r, a)) => (Some("completed"), Some(r), Some(a), None)
      case Some(AiTaskResult.ProviderDeclined(r, a)) => (Some("provider-declined"), Some(r), Some(a), None)
      case Some(AiTaskResult.Failed(r, a)) => (Some("failed"), Some(r), Some(a), None)
      case Some(AiTaskResult.Uncertain(r, a)) => (Some("uncertain"), Some(r), Some(a), None)
      case None => (None, None, None, None)
    }
    val dispatch: Consequence[Option[Json]] = attempt match {
      case None => Consequence.success(None)
      case Some(a) => a.dispatch match {
        case AiTaskDispatch.Completed(output, receipt) =>
          output.toJsonStringC.map { json =>
            Some(Json.obj("kind" -> str("completed"), "receipt" -> receiptJson(receipt), "unaccepted_output" -> str(json)))
          }.leftMap(_ ++ Consequence.operationIllegal("ai.task.api-observation",
            "Could not export original completed output; API disposition=" + disposition.wire +
              ", reason=" + reason + ", receipt=" + receiptJson(receipt).noSpaces).conclusion)
        case AiTaskDispatch.Declined(why, receipt) => Consequence.success(Some(Json.obj("kind" -> str("declined"), "reason" -> str(why), "receipt" -> receiptJson(receipt))))
        case AiTaskDispatch.Failed(why, receipt) => Consequence.success(Some(Json.obj("kind" -> str("failed"), "reason" -> str(why), "receipt" -> receiptJson(receipt))))
        case AiTaskDispatch.Uncertain(why, receipt) => Consequence.success(Some(Json.obj("kind" -> str("uncertain"), "reason" -> str(why), "receipt" -> receiptJson(receipt))))
      }
    }
    dispatch.map { dispatched =>
      val fields = Vector[(String, Json)](
        "schema_version" -> str("textus-ai.api-observation.v1"), "request_id" -> str(request.id),
        "work_identity" -> str(request.workIdentity), "result_identity" -> str(request.resultIdentity),
        "disposition" -> str(disposition.wire), "reason" -> str(reason)) ++
        kind.map(x => "result_kind" -> str(x)) ++ source.map(x => "request" -> requestJson(x)) ++
        decline.map(x => "original_reason" -> str(x)) ++ attempt.map { a =>
          val c = a.selected
          "attempt" -> Json.obj("index" -> Json.fromInt(a.index), "selected_provider" -> str(c.provider),
            "selected_model" -> str(c.model), "capabilities" -> strings(c.capabilities), "tools" -> strings(c.tools),
            "verified_included_units" -> long(c.verifiedIncludedUnits), "required_units" -> Json.fromLong(c.requiredUnits),
            "verified_for_request" -> requestJson(c.verifiedForRequest),
            "verified_cost_upper_bound_microunits" -> long(c.verifiedCostUpperBoundMicrounits),
            "verified_paid_entitlement" -> Json.fromBoolean(c.verifiedPaidEntitlement),
            "dispatch" -> dispatched.getOrElse(Json.Null))
        } ++ evidence.receipt.map(r => "receipt" -> receiptJson(r)) ++
        evidence.awaitFailure.map(f => "executor_failure" -> Json.obj("kind" -> str(f.kind), "exception_type" -> str(f.exceptionType)))
      Json.obj(fields*)
    }
  }

}

private[runtime] object AiBoundedRecordProtocol {
  private val _contract = "textus-ai.bounded-task.v1"
  private val _included_contract = "textus-ai.bounded-included-task.v1"
  private val _included_kinds = Set("independent-review", "compiler-repair", "program-repair")
  private val _included_reservations = Set("verified-daily-reservation", "verified-promotional-credit-reservation")
  private val _no_verified_candidate = "no-verified-candidate"
  private val _known_exhausted = "known-exhausted"
  private val _unknown_receipt = AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown)
  private val _fields = Set("ai.task.contract", "ai.task.id", "ai.task.kind", "ai.task.continuation",
    "ai.task.input-reference")

  def runC(request: AiRecordRequest, binding: AiBoundedRecordBinding)(using ExecutionContext): Consequence[AiRecordResponse] =
    runC(request, Some(binding))

  def runC(request: AiRecordRequest, bindings: Option[AiBoundedRecordBinding])(using ExecutionContext): Consequence[AiRecordResponse] = {
    val started = System.nanoTime()
    val metadata = request.metadata.filter((key, _) => key.startsWith("ai.task."))
    val canonical = metadata.values.forall(value => value != null && value.nonEmpty && value == value.trim &&
      value.length <= 4096 && !value.exists(_.isControl))
    val contract = metadata.get("ai.task.contract")
    val includedonly = contract.contains(_included_contract)
    val supported = contract.contains(_contract) || (includedonly && request.requirement.provider.contains("openai") &&
      metadata.get("ai.task.kind").exists(_included_kinds.contains))
    val strategic = metadata.get("ai.task.kind").flatMap(AiDispatchContract.WorkKind.fromWire)
      .contains(AiDispatchContract.WorkKind.StrategicDesign)
    val legacyreview = AiWorkRouting._legacy(metadata.get("ai.task.kind").flatMap(AiDispatchContract.WorkKind.fromWire),
      request.requirement.executionClass)
    val allowance = metadata.get("ai.task.allowance-mode")
    val validallowance = allowance.forall(_ == "verified-daily")
    val validmodel = request.requirement.model.exists(value => value != null && value.nonEmpty &&
      value == value.trim && value.length <= 4096 && !value.exists(_.isControl))
    if (bindings.isEmpty && !includedonly)
      Consequence.operationIllegal("ai.task.declined", "Bounded record runtime is unconfigured")
    else if ((metadata.keySet -- Set("ai.task.allowance-mode")) != _fields || !validallowance || !canonical || !supported ||
      (strategic && !validmodel) || request.requirement.tools.nonEmpty || request.prompt == null ||
        request.prompt.isEmpty || request.prompt.length > 1000000)
      Consequence.operationIllegal("ai.task.declined", "The bounded record request is unsupported")
    else if (bindings.isEmpty)
      _failure("ai.task.declined", "Verified included runtime is unconfigured", _unknown_receipt, Some(_no_verified_candidate))
    else {
      val binding = bindings.get
      val limits = binding.limits
      val deadline = AiTaskDeadline.after(started, limits.maxLatencyMillis)
      AiTaskDeadline.await(deadline) { for {
      schema <- request.schema.toJsonStringC
      plan <- legacyreview.fold(Consequence.success(Option.empty[AiWorkRouting.Plan]))(work =>
        AiWorkRouting._resolve_c(work, None, request.requirement.model).map(Some(_)))
      packet = {
        val input = AiTaskPackage(metadata("ai.task.input-reference"), metadata("ai.task.continuation"), request.prompt)
        input._work_routing = plan
        input
      }
      selected = AiTaskRequest(metadata("ai.task.id"), metadata("ai.task.kind"),
        packet, schema, Set("structured-record"), Set.empty,
        legacyreview.map(_.executionClass.id).orElse(request.requirement.executionClass.map(_.id)).getOrElse("standard-work"),
        limits.maxLatencyMillis, limits.budgetMicrounits, limits.preferIncludedQuota, !includedonly && limits.allowPaidOverage,
        limits.maxOutputCharacters, if (strategic || legacyreview.nonEmpty) request.requirement.model else None,
        if (allowance.isDefined) AiTaskAllowanceMode.VerifiedDaily else AiTaskAllowanceMode.Standard)
      _ <- _remaining_c(deadline)
      prepared <- if (includedonly) binding.prepareIncluded(selected, deadline).flatMap {
        case Some(value) => Consequence.success(value)
        case None => _failure("ai.task.declined", "Verified included task preparation is unavailable",
          _unknown_receipt, Some(_no_verified_candidate))
      } else binding.prepare(selected, deadline)
      _ <- _remaining_c(deadline)
      (candidates, invoker) = prepared
      eligible = if (includedonly) candidates.filter(_.provider == "openai") else candidates
      response <- AiTaskRunner.runWithDeadline(selected, eligible, invoker, request.requirement.provider, deadline) match {
        case AiTaskResult.Completed(_, attempt) => attempt.dispatch match {
          case AiTaskDispatch.Completed(output, receipt) if deadline.remainingMillis > 0 &&
              receipt.actualProvider.contains(attempt.selected.provider) && receipt.actualModel.contains(attempt.selected.model) &&
              (!includedonly || receipt.reservationBasis.exists(_included_reservations.contains)) =>
            val included = attempt.selected.verifiedIncludedUnits.exists(_ >= attempt.selected.requiredUnits)
            val admission = if (included) "verified-included" else "authorized-paid"
            Consequence.success(AiRecordResponse(output, receipt.actualModel,
              metadata ++ receiptMetadata(receipt) + ("ai.usage.allowance_admission" -> admission)))
          case AiTaskDispatch.Completed(_, receipt) if deadline.remainingMillis <= 0 =>
            _failure("ai.task.uncertain", "Bounded task deadline expired after dispatch", receipt)
          case AiTaskDispatch.Completed(_, receipt) if includedonly && !receipt.reservationBasis.exists(_included_reservations.contains) =>
            _failure("ai.task.uncertain", "The bounded producer did not report a verified included reservation", receipt)
          case AiTaskDispatch.Completed(_, receipt) =>
            _failure("ai.task.uncertain", "The actual bounded producer did not match its selection", receipt)
          case _ => Consequence.operationIllegal("ai.task.uncertain", "Unexpected bounded task completion")
        }
        case AiTaskResult.ProviderDeclined(_, attempt) => attempt.dispatch match {
            case AiTaskDispatch.Declined(reason, receipt) =>
              val terminalexhaustion = receipt.preDispatchExhaustions.exists(e =>
                e.provider == attempt.selected.provider && e.model == attempt.selected.model)
              val refusal = Option.when(includedonly &&
                (terminalexhaustion || reason == AiTaskRunner.knownAllowanceExhaustion))(_known_exhausted)
              val observed = if (receipt.preDispatchExhaustions.nonEmpty) receipt else _unknown_receipt
              _failure("ai.task.declined", "The bounded record task was declined before dispatch", observed, refusal)
            case _ => Consequence.operationIllegal("ai.task.declined", "The bounded record task was declined before dispatch")
          }
        case AiTaskResult.Declined(_, reason) if includedonly && reason == AiTaskRunner.noVerifiedCandidate =>
          _failure("ai.task.declined", "No candidate has verified included allowance", _unknown_receipt, Some(_no_verified_candidate))
        case AiTaskResult.Declined(_, _) =>
          Consequence.operationIllegal("ai.task.declined", "The bounded record task was declined before dispatch")
        case AiTaskResult.Failed(_, attempt) => attempt.dispatch match {
          case AiTaskDispatch.Failed(_, receipt) => _failure("ai.task.failed", "The bounded producer returned a failure", receipt)
          case _ => Consequence.operationIllegal("ai.task.uncertain", "Unexpected bounded task failure")
        }
        case AiTaskResult.Uncertain(_, attempt) => attempt.dispatch match {
          case AiTaskDispatch.Uncertain(_, receipt) => _failure("ai.task.uncertain", "The bounded producer outcome is uncertain", receipt)
          case _ => Consequence.operationIllegal("ai.task.uncertain", "Unexpected bounded task outcome")
        }
      }
      } yield response } match {
        case Right(result) => result
        case Left(Some(receipt)) => _failure("ai.task.uncertain", "Bounded task deadline expired after possible dispatch", receipt)
        case Left(None) if deadline.retainedExhaustions.nonEmpty =>
          _failure("ai.task.declined", "Bounded task ended before dispatch",
            AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown)
              .copy(preDispatchExhaustions = deadline.retainedExhaustions))
        case Left(None) => Consequence.operationIllegal("ai.task.declined", "Bounded task ended before dispatch")
      }
    }
  }

  private def _remaining_c(deadline: AiTaskDeadline): Consequence[Unit] =
    if (deadline.remainingMillis > 0) Consequence.unit
    else Consequence.operationIllegal("ai.task.declined", "Bounded task deadline expired before dispatch")

  private def _failure[A](operation: String, message: String, receipt: AiTaskReceipt,
      refusal: Option[String] = None): Consequence[A] = {
    val failure = Consequence.operationIllegal(operation, message).conclusion
    val observation = failure.observation
    Consequence.Failure(failure.copy(observation = observation.copy(properties =
      observation.properties ++ receiptMetadata(receipt) ++ refusal.map("ai.usage.allowance_refusal" -> _))))
  }

  private[runtime] def receiptMetadata(receipt: AiTaskReceipt): Map[String, String] = {
    val usage = receipt.usage match {
      case AiTaskUsage.Measured(units, cost) => _usage_metadata(units, cost, "observed")
      case AiTaskUsage.Estimated(units, cost) => _usage_metadata(units, cost, "estimated")
      case AiTaskUsage.DailyReservation(measured, settled) =>
        Map("ai.usage.settlement_status" -> (if (settled) "settled" else "pending")) ++
          measured.fold(Map.empty[String, String])(units => _usage_metadata(units, None, "observed")) ++
          receipt.trace.map("openai.response_id" -> _)
      case AiTaskUsage.Unknown => Map.empty
    }
    usage ++ receipt.reservationBasis.map("ai.usage.reservation_basis" -> _) ++ receipt.actualProvider.map("ai.execution.provider" -> _) ++
      receipt.actualModel.map(AiExecutionFacts.MODEL -> _) ++
      receipt.modelGroup.map("ai.usage.model_group" -> _) ++
      receipt.allocationProvenance.map("ai.usage.allocation_provenance" -> _) ++
      receipt.externalUsageProvenance.map("ai.usage.external_provenance" -> _) ++
      receipt.externalUsageTokens.map(value => "ai.usage.external_tokens_bound" -> value.toString) ++
      Option.when(receipt.preDispatchExhaustions.nonEmpty)("ai.usage.pre_dispatch_exhaustions" ->
        Json.fromValues(receipt.preDispatchExhaustions.map(e => Json.obj(
          "provider" -> Json.fromString(e.provider), "model" -> Json.fromString(e.model),
          "modelGroup" -> Json.fromString(e.modelGroup), "allocationProvenance" -> Json.fromString(e.allocationProvenance),
          "externalUsageProvenance" -> Json.fromString(e.externalUsageProvenance),
          "externalUsageTokens" -> Json.fromLong(e.externalUsageTokens), "providerInvoked" -> Json.False))).noSpaces) ++
      receipt.providerRequestId.map("ai.provider.http.request-id" -> _) ++
      receipt.trace.map("ai.task.trace" -> _)
  }

  private[runtime] def usageKind(usage: AiTaskUsage): String = usage match {
    case AiTaskUsage.Unknown => "unknown"
    case _: AiTaskUsage.Measured => "measured"
    case _: AiTaskUsage.Estimated => "estimated"
    case AiTaskUsage.DailyReservation(measured, _) => if (measured.nonEmpty) "measured" else "unknown"
  }

  private def _usage_metadata(units: Long, cost: Option[Long], origin: String): Map[String, String] =
    Map("ai.usage.total_tokens" -> units.toString, "ai.usage.total_tokens_source" -> origin) ++
      cost.map(value => "ai.usage.cost_microunits" -> value.toString)
}

object AiTaskRunner {
  private[ai] val knownAllowanceExhaustion = "Verified allowance exhausted"
  private[runtime] val noVerifiedCandidate = "No candidate has verified eligibility and budget"

  private[runtime] def _bind_review_log(deadline: AiTaskDeadline, sink: ProviderRouteLog.Sink,
      requestid: String, workidentity: String, route: AiGenericRouteKind, executionid: String): Unit =
    deadline.observeReviewCandidate { candidateid =>
      def _fields_ = Vector("review_attempt_id" -> Json.fromString(candidateid),
        "provider_attempt_id" -> Json.fromString(executionid))
      deadline.observeRoute(event => sink.workRouting(requestid, workidentity, route, event, _fields_))
      deadline.observeLateOutput((valid, elapsed, limit) => sink.workRouting(requestid, workidentity,
        route, if (valid) ProviderRouteEvent.LateValidOutput else ProviderRouteEvent.LateInvalidOutput,
        _fields_ ++ Vector("elapsed_millis" -> Json.fromLong(elapsed), "limit_millis" -> Json.fromLong(limit))))
    }

  import AiDispatchContract.WorkKind
  private[ai] def probe(request: AiGenericTaskRequest, encoder: AiGenericTaskEncoder,
      route: AiGenericRoute)(using ExecutionContext): AiGenericTaskOutcome =
    _run_generic_routes(request, encoder, Vector(route), None, Some(WorkKind.Review), ProviderRouteLog.default,
      None, AiDispatchContract.RoutingPolicy.Default, None, () => System.nanoTime(), None)

  /** One decision point. Encoding does not select a route or confer effect authority. */
  def runGeneric(request: AiGenericTaskRequest, encoder: AiGenericTaskEncoder,
      binding: Option[AiBoundedRecordBinding])(using ExecutionContext): AiGenericTaskOutcome =
    _run_generic_with_schema_c(request, encoder, binding, None,
      Option(request).flatMap(_.workKind).flatMap(WorkKind.fromWire))

  private[runtime] def _run_public_generic(request: AiGenericTaskRequest, encoder: AiGenericTaskEncoder,
      binding: Option[AiBoundedRecordBinding], profiles: AiProfileConfig)(using ExecutionContext): AiGenericTaskOutcome = {
    val kind = request.workKind.flatMap(WorkKind.fromWire)
    AiWorkRouting._legacy(kind, AiExecutionClass.parse(request.reasoning)) match {
      case None => runGeneric(request, encoder, binding)
      case Some(work) => profiles._work_route_c(work, request.requestedModel) match {
        case Consequence.Failure(conclusion) => AiGenericTaskOutcome(
          AiGenericTaskDecision.PreparationFailed(Consequence.Failure(conclusion)),
          AiGenericTaskEvidence(request.id, None, Some("Invalid work routing policy"), None))
        case Consequence.Success(plan) =>
          val model = request.callerModel.filter(AiWorkRouting._safe_caller(plan, _))
          val bounded = request.copy(reasoning = work.executionClass.id,
            callerModel = model, callerEligible = request.callerEligible && model.nonEmpty)
          val outcome = _run_generic_with_schema_c(bounded, encoder, binding, None, kind, workRouting = Some(plan))
          outcome._work_routing = Some(plan)
          outcome
      }
    }
  }

  private[runtime] def _run_generic_with_schema_c(request: AiGenericTaskRequest, encoder: AiGenericTaskEncoder,
      binding: Option[AiBoundedRecordBinding], schema: Option[AiStructuredOutputSchema], workkind: Option[WorkKind],
      sink: ProviderRouteLog.Sink = ProviderRouteLog.default, prepaidExecutionClass: Option[AiExecutionClass] = None,
      diagnosticTarget: Option[AiDiagnosticTarget] = None,
      routingPolicy: AiDispatchContract.RoutingPolicy = AiDispatchContract.RoutingPolicy.Default,
      evaluator: Option[AiResultEvaluator] = None, readNanos: () => Long = () => System.nanoTime(), rawDispatch: Boolean = false,
      workRouting: Option[AiWorkRouting.Plan] = None, claudeBinding: Option[AiBoundedRecordBinding] = None,
      review: Option[AiReviewRun] = None)
      (using ExecutionContext): AiGenericTaskOutcome = {
    def noSend(reason: String, bytes: Option[Int] = None): AiGenericTaskOutcome = {
      val decision = if (request.callerEligible)
        AiGenericTaskDecision.CallerExecution(request.callerModel, request.callerEffort, reason)
      else AiGenericTaskDecision.Unavailable(reason)
      AiGenericTaskOutcome(decision, AiGenericTaskEvidence(request.id, bytes, Some(reason), None))
    }
    def afterApi(disposition: AiGenericApiDisposition, reason: String, receipt: AiTaskReceipt,
      bytes: Option[Int], original: Option[AiTaskResult], withoutCaller: AiGenericTaskDecision): AiGenericTaskOutcome = {
      val decision = if ((evaluator.nonEmpty || workRouting.nonEmpty) && disposition == AiGenericApiDisposition.Uncertain)
        AiGenericTaskDecision.Indeterminate(reason, receipt)
      else if (request.callerEligible)
        AiGenericTaskDecision.CallerAfterApi(request.callerModel, request.callerEffort, reason, disposition, original)
      else withoutCaller
      AiGenericTaskOutcome(decision, AiGenericTaskEvidence(request.id, bytes, Some(reason), Some(receipt)))
    }
    if (request.contextAccess != AiGenericContextAccess.SuppliedContent)
      return noSend("caller-local context is not available to the bounded API")
    if (request.requiredTools.nonEmpty)
      return noSend("bounded record API does not support requested tools")
    val claude = for {
      _ <- workRouting.flatMap(_.claudeModel)
      installed <- claudeBinding
      if (review.nonEmpty || routingPolicy != AiDispatchContract.RoutingPolicy.VerifiedFree) && diagnosticTarget.isEmpty
    } yield AiGenericRoute(AiGenericRouteKind.ClaudeCli, installed, "claude-code", installed.limits.maxLatencyMillis)
    def _continuation_allowed_(route: AiGenericRoute): Boolean = review.flatMap(_.continuationRoute).forall {
      case AiDispatchContract.Route.Local => route.kind == AiGenericRouteKind.LocalOllama
      case AiDispatchContract.Route.OpenAiDaily => route.kind == AiGenericRouteKind.VerifiedDaily
      case AiDispatchContract.Route.OpenAiMonthly => route.kind == AiGenericRouteKind.VerifiedComplimentaryMonthly
      case AiDispatchContract.Route.OpenAiPrepaidCredit => route.kind == AiGenericRouteKind.ProviderPrepaidCredit
      case AiDispatchContract.Route.ClaudeCli => route.kind == AiGenericRouteKind.ClaudeCli
      case _ => false
    }
    val routes = binding.flatMap(value => if (review.exists(_.workOrder)) value.workOrderRoutes else value.genericRoutes)
    if (routes.forall(_.isEmpty) && claude.nonEmpty)
      return _run_generic_routes(request, encoder, claude.toVector.filter(_continuation_allowed_), schema, workkind, sink, prepaidExecutionClass,
        routingPolicy, evaluator, readNanos, binding.flatMap(_.routeTotalTimeoutMillis), workRouting, review)
    val selectedBinding = binding.getOrElse(return noSend("bounded API binding is unavailable"))
    routes match {
      case Some(routes) if routes.isEmpty => return noSend("invalid or unavailable Phase routing configuration")
      case Some(routes) if workRouting.isEmpty && (schema.isEmpty || rawDispatch) && workkind.contains(WorkKind.StrategicDesign) &&
          !request.requestedModel.contains("gpt-6-astra") =>
        return noSend("strategic design requires exact gpt-6-astra")
      case Some(routes) if workRouting.isEmpty && workkind.contains(WorkKind.StrategicDesign) && request.requestedModel.isEmpty =>
        return noSend("strategic design requires an exact configured API model")
      case Some(routes) =>
        val selected = diagnosticTarget.fold(routes ++ claude)(target => routes.filter(route => target.allows(route.kind)))
          .filter(_continuation_allowed_)
        if (selected.isEmpty) return noSend("The requested diagnostic provider route is unavailable")
        return _run_generic_routes(request, encoder, selected, schema, workkind, sink, prepaidExecutionClass,
          routingPolicy, evaluator, readNanos, selectedBinding.routeTotalTimeoutMillis, workRouting, review)
      case None if diagnosticTarget.nonEmpty => return noSend("Configured provider routing is required for diagnostics")
      case None if routingPolicy == AiDispatchContract.RoutingPolicy.VerifiedFree =>
        return noSend("Configured provider routing is required for verified-free policy")
      case None if workRouting.exists(_.classification.purpose.nonEmpty) =>
        return noSend("Configured provider routing is required for classified work")
      case None => ()
    }
    val started = readNanos()
    val total = AiTaskDeadline.after(started, request.maxLatencyMillis, readNanos)
    val deadline = AiTaskDeadline.after(started, math.min(request.maxLatencyMillis, selectedBinding.limits.maxLatencyMillis), readNanos)
    AiTaskDeadline.awaitClassified(deadline) {
      val attempted: Consequence[AiTaskPackage] = try encoder.encode(request) catch {
        case scala.util.control.NonFatal(_) => Consequence.operationIllegal("ai.task.encoder", "Generic encoder threw before dispatch")
      }
      val encoded: Consequence[AiTaskPackage] = Option(attempted).getOrElse(
        Consequence.operationIllegal("ai.task.encoder", "Generic encoder returned no consequence"))
      val encodedWithContext = encoded.leftMap(_ ++
        Consequence.operationIllegal("ai.task.generic.encoder", "Generic task encoding failed").conclusion)
      encodedWithContext match {
        case Consequence.Failure(_) => AiGenericTaskOutcome(AiGenericTaskDecision.EncodingFailed(encodedWithContext),
          AiGenericTaskEvidence(request.id, None, Some("Generic task encoding failed"), None))
        case Consequence.Success(input) =>
          val bytes = input.content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
          if (bytes > math.min(request.maxInputBytes, 524288)) noSend(_common_input_limit_reason(request, bytes), Some(bytes))
          else {
            val limits = selectedBinding.limits
            val routed = workRouting.fold(input) { plan =>
              val packet = input.copy()
              packet._work_routing = Some(plan)
              packet
            }
            val bounded = AiTaskRequest(request.id, workRouting.fold(WorkKind.Generic.wire)(_.classification.kind.wire),
              routed, request.outputSchema,
              request.requiredCapabilities, request.requiredTools, request.reasoning,
              math.min(request.maxLatencyMillis, limits.maxLatencyMillis), math.min(request.budgetMicrounits, limits.budgetMicrounits),
              true, false, math.min(request.maxOutputCharacters, limits.maxOutputCharacters),
              request.requestedModel, AiTaskAllowanceMode.VerifiedDaily)
            if (deadline.remainingMillis <= 0) noSend("deadline expired before preparation", Some(bytes))
            else selectedBinding.prepare(bounded, deadline).leftMap(_ ++
              Consequence.operationIllegal("ai.task.generic.preparation", "Generic task preparation failed").conclusion) match {
              case failure @ Consequence.Failure(_) =>
                AiGenericTaskOutcome(AiGenericTaskDecision.PreparationFailed(failure),
                  AiGenericTaskEvidence(request.id, Some(bytes), Some("bounded API preparation failed"), None))
              case Consequence.Success((candidates, invoker)) =>
                val result = runWithDeadline(bounded, candidates, invoker, Some("openai"), deadline)
                result match {
                  case AiTaskResult.Declined(_, reason) => noSend(reason, Some(bytes))
                  case other =>
                    val attempt = other match {
                      case AiTaskResult.Completed(_, a) => a
                      case AiTaskResult.ProviderDeclined(_, a) => a
                      case AiTaskResult.Failed(_, a) => a
                      case AiTaskResult.Uncertain(_, a) => a
                      case _ => throw new IllegalStateException("unexpected result")
                    }
                    val receipt = attempt.dispatch match {
                      case AiTaskDispatch.Completed(_, r) => r
                      case AiTaskDispatch.Declined(_, r) => r
                      case AiTaskDispatch.Failed(_, r) => r
                      case AiTaskDispatch.Uncertain(_, r) => r
                    }
                    val original = AiGenericTaskDecision.ApiResult(other)
                    attempt.dispatch match {
                      case AiTaskDispatch.Declined(reason, _) =>
                        afterApi(AiGenericApiDisposition.Declined, reason, receipt, Some(bytes), Some(other), original)
                      case AiTaskDispatch.Failed(reason, _) =>
                        afterApi(AiGenericApiDisposition.Failed, reason, receipt, Some(bytes), Some(other), original)
                      case AiTaskDispatch.Uncertain(reason, _) =>
                        afterApi(AiGenericApiDisposition.Uncertain, reason, receipt, Some(bytes), Some(other), original)
                      case AiTaskDispatch.Completed(_, _) if !receipt.actualProvider.contains(attempt.selected.provider) ||
                          !receipt.actualModel.contains(attempt.selected.model) =>
                        val reason = "actual producer did not match selection"
                        afterApi(AiGenericApiDisposition.Uncertain, reason, receipt, Some(bytes), Some(other),
                          AiGenericTaskDecision.Indeterminate(reason, receipt))
                      case AiTaskDispatch.Completed(record, _) =>
                        schema.fold(Consequence.unit)(_.validateC(record)) match {
                          case Consequence.Success(_) =>
                            AiGenericTaskOutcome(original, AiGenericTaskEvidence(request.id, Some(bytes), None, Some(receipt)))
                          case Consequence.Failure(conclusion) =>
                            val reason = "Provider output failed the structured result contract"
                            val fallback = afterApi(AiGenericApiDisposition.Failed, reason, receipt, Some(bytes), None,
                              AiGenericTaskDecision.Indeterminate(reason, receipt))
                            fallback.routePreparationFailures = Vector(Consequence.Failure(conclusion))
                            fallback
                        }
                    }
                }
            }
          }
      }
    } match {
      case Right(outcome) => (evaluator, outcome.decision) match {
        case (Some(check), AiGenericTaskDecision.ApiResult(AiTaskResult.Completed(bounded, attempt))) =>
          attempt.dispatch match {
            case AiTaskDispatch.Completed(answer, receipt) =>
              val elapsed = _elapsed_millis(started, readNanos)
              val evaluation = _evaluate_result(check, answer, total, readNanos)
              val (state, decision) = evaluation.observation match {
                case AiResultEvaluationObservation.Accepted => ("completed", outcome.decision)
                case AiResultEvaluationObservation.NeedsAdditionalContext =>
                  ("completed", AiGenericTaskDecision.NeedsAdditionalContext(answer))
                case _: AiResultEvaluationObservation.Rejected => ("failed", AiGenericTaskDecision.NoUsableAnswer)
                case AiResultEvaluationObservation.Failed(reason, _, _) => ("failed", AiGenericTaskDecision.EvaluationFailed(reason))
              }
              val result = outcome.copy(decision = decision)
              result.routeAttempts = Vector(AiGenericRouteAttempt(AiGenericRouteKind.VerifiedDaily, bounded.id,
                state, None, elapsed, Some(receipt), evaluation = Some(evaluation)))
              result
            case _ => outcome
          }
        case _ => outcome
      }
      case Left(failure) =>
        val reason = failure.kind match {
          case "timeout" => "deadline expired"
          case "interrupted" => "bounded task interrupted"
          case "rejected" => "bounded task executor rejected execution"
          case _ => "bounded task execution failed: " + failure.exceptionType
        }
        failure.receipt match {
          case Some(receipt) =>
            val detail = reason + " after possible dispatch"
            val outcome = afterApi(AiGenericApiDisposition.Uncertain, detail, receipt, None, None,
              AiGenericTaskDecision.Indeterminate(detail, receipt))
            outcome.copy(evidence = outcome.evidence.copy(awaitFailure = Some(failure)))
          case None => noSend(reason + " before dispatch")
        }
    }
  }

  private def _elapsed_millis(started: Long, readnanos: () => Long): Long =
    java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(readnanos() - started)

  private def _evaluate_result(evaluator: AiResultEvaluator, answer: Record, deadline: AiTaskDeadline,
      readnanos: () => Long): AiResultEvaluationEvidence = {
    import AiResultEvaluationObservation.*
    val started = readnanos()
    val observed = AiTaskDeadline.awaitClassified(deadline)(Option(evaluator.evaluate(answer))) match {
      case Right(Some(AiResultEvaluation.Accepted)) => Accepted
      case Right(Some(AiResultEvaluation.NeedsAdditionalContext)) => NeedsAdditionalContext
      case Right(Some(AiResultEvaluation.Rejected(reason))) if
          Option(reason).exists(_.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) =>
        Rejected(reason, answer)
      case Right(_) => Failed("invalid-evaluation", None, answer)
      case Left(failure) => Failed("evaluation-" + failure.kind, Some(failure.exceptionType.take(192)), answer)
    }
    AiResultEvaluationEvidence(observed, _elapsed_millis(started, readnanos))
  }

  private def _run_generic_routes(request: AiGenericTaskRequest, encoder: AiGenericTaskEncoder,
      routes: Vector[AiGenericRoute], schema: Option[AiStructuredOutputSchema], workkind: Option[WorkKind],
      sink: ProviderRouteLog.Sink, prepaidexecutionclass: Option[AiExecutionClass],
      routingpolicy: AiDispatchContract.RoutingPolicy, evaluator: Option[AiResultEvaluator],
      readnanos: () => Long, totaltimelimit: Option[Long], routing: Option[AiWorkRouting.Plan] = None,
      review: Option[AiReviewRun] = None)
      (using ExecutionContext): AiGenericTaskOutcome = {
    def fallback(reason: String, bytes: Option[Int], receipt: Option[AiTaskReceipt],
        original: Option[AiTaskResult] = None, disposition: AiGenericApiDisposition = AiGenericApiDisposition.Declined): AiGenericTaskOutcome = {
      val decision = if (request.callerEligible) {
        if (receipt.nonEmpty || original.nonEmpty || disposition != AiGenericApiDisposition.Declined)
          AiGenericTaskDecision.CallerAfterApi(request.callerModel, request.callerEffort, reason, disposition, original)
        else AiGenericTaskDecision.CallerExecution(request.callerModel, request.callerEffort, reason)
      } else original.map(AiGenericTaskDecision.ApiResult.apply).getOrElse(AiGenericTaskDecision.Unavailable(reason))
      AiGenericTaskOutcome(decision, AiGenericTaskEvidence(request.id, bytes, Some(reason), receipt))
    }
    val expected = Vector(AiGenericRouteKind.LocalOllama, AiGenericRouteKind.VerifiedDaily,
      AiGenericRouteKind.VerifiedComplimentaryMonthly, AiGenericRouteKind.ProviderPrepaidCredit, AiGenericRouteKind.ClaudeCli)
    if (routes.map(_.kind).distinct.size != routes.size || routes.map(r => expected.indexOf(r.kind)) !=
        routes.map(r => expected.indexOf(r.kind)).sorted || routes.exists(r =>
          (r.kind == AiGenericRouteKind.LocalOllama && r.provider != "ollama") ||
          (r.kind == AiGenericRouteKind.ClaudeCli && r.provider != "claude-code") ||
          (r.kind != AiGenericRouteKind.LocalOllama && r.kind != AiGenericRouteKind.ClaudeCli && r.provider != "openai")))
      return fallback("invalid route plan", None, None)
    def _event_(route: AiGenericRoute, event: ProviderRouteEvent): Unit =
      sink.record(request.id, request.workIdentity, route.kind, event)
    routes.foreach { route =>
      _event_(route, ProviderRouteEvent.Candidate)
      routing.foreach { plan =>
        val work = plan.classification
        sink.workRouting(request.id, request.workIdentity, route.kind, ProviderRouteEvent.WorkRoutingClassified, Vector(
          "work_kind" -> Json.fromString(work.kind.wire), "execution_class" -> Json.fromString(work.executionClass.id),
          "independence_required" -> Json.fromBoolean(work.independenceRequired)) ++
          work.purpose.map(value => "work_purpose" -> Json.fromString(value.wire)) ++
          Option.when(route.kind == AiGenericRouteKind.VerifiedDaily)("disabled_daily_pools" -> Json.fromValues(Vector(
            AiWorkRouting.Destination.DailyOneMillion -> AiProviderPing.DailyPool.OneMillion,
            AiWorkRouting.Destination.DailyTenMillion -> AiProviderPing.DailyPool.TenMillion
          ).collect { case (destination, pool) if plan.cell(destination) == AiWorkRouting.Cell.Disabled =>
            Json.fromString(pool.identity)
          })))
      }
    }
    def _skip_all_(event: ProviderRouteEvent): Unit = routes.foreach(route => _event_(route, event))
    val started = readnanos()
    val totalcaps = Vector("caller-total" -> request.maxLatencyMillis) ++ totaltimelimit.map("routing-total" -> _)
    val totalcap = totalcaps.map(_._2).min
    val total = AiTaskDeadline.after(started, totalcap, readnanos)
    val encoded = AiTaskDeadline.awaitClassified(total) {
      val result = try Option(encoder.encode(request)).getOrElse(
        Consequence.operationIllegal("ai.task.encoder", "Generic encoder returned no consequence"))
      catch { case scala.util.control.NonFatal(_) => Consequence.operationIllegal("ai.task.encoder", "Generic encoder threw before dispatch") }
      result.leftMap(_ ++ Consequence.operationIllegal("ai.task.generic.encoder", "Generic task encoding failed").conclusion)
    }
    val input = encoded match {
      case Left(failure) => _skip_all_(ProviderRouteEvent.EncodingUnavailable); return fallback("encoding " + failure.kind, None, failure.receipt)
      case Right(failure @ Consequence.Failure(_)) => _skip_all_(ProviderRouteEvent.EncodingFailed); return AiGenericTaskOutcome(
        AiGenericTaskDecision.EncodingFailed(failure), AiGenericTaskEvidence(request.id, None, Some("Generic task encoding failed"), None))
      case Right(Consequence.Success(value)) => routing.fold(value) { plan =>
        val packet = value.copy()
        packet._diagnostic_target = value._diagnostic_target
        packet._work_routing = Some(plan)
        packet
      }
    }
    val bytes = input.content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
    if (bytes > math.min(request.maxInputBytes, 524288)) {
      _skip_all_(ProviderRouteEvent.CommonInputLimit)
      return fallback(_common_input_limit_reason(request, bytes), Some(bytes), None)
    }
    val workorder = review.exists(_.workOrder)
    val timeoutevents = Vector(ProviderRouteEvent.HttpTimeout, ProviderRouteEvent.TimeoutBeforeDispatch, ProviderRouteEvent.TimeoutAfterDispatch)
    var attempts = Vector.empty[AiGenericRouteAttempt]
    var preparationFailures = Vector.empty[Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)]]
    var last: Option[AiTaskResult] = None
    var lastReceipt: Option[AiTaskReceipt] = None
    var lastReason = "No eligible route"
    var lastDisposition = AiGenericApiDisposition.Declined
    val checksdailybeforecredit = routes.exists(_.kind == AiGenericRouteKind.VerifiedDaily)
    var dailyexhausted = false
    def result(outcome: AiGenericTaskOutcome): AiGenericTaskOutcome = {
      outcome.routeAttempts = attempts; outcome.routePreparationFailures = preparationFailures; outcome
    }
    val routeiterator = routes.iterator.filter { route =>
      val eligible = routingpolicy != AiDispatchContract.RoutingPolicy.VerifiedFree ||
        route.kind != AiGenericRouteKind.ProviderPrepaidCredit &&
          (workorder || (evaluator.isEmpty && routing.isEmpty) || route.kind != AiGenericRouteKind.VerifiedComplimentaryMonthly)
      val workeligible = routing.forall { plan =>
        route.kind match {
          case AiGenericRouteKind.VerifiedDaily => plan.dailyAvailable
          case AiGenericRouteKind.ProviderPrepaidCredit =>
            plan.cell(AiWorkRouting.Destination.Prepaid) != AiWorkRouting.Cell.Disabled
          case AiGenericRouteKind.VerifiedComplimentaryMonthly =>
            plan.classification.kind != WorkKind.StrategicDesign
          case _ => true
        }
      }
      if (!eligible && (evaluator.nonEmpty || routing.nonEmpty)) _event_(route, ProviderRouteEvent.RoutingPolicyExcluded)
      else if (!workeligible) _event_(route, ProviderRouteEvent.WorkRoutingExcluded)
      eligible && workeligible
    }
    while (routeiterator.hasNext) {
      val route = routeiterator.next()
      review.foreach(_.beginRoute())
      val startedroute = readnanos()
      val remaining = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(math.max(0L, total.endNanos - startedroute))
      if (workorder && route.kind == AiGenericRouteKind.LocalOllama && bytes > 100000) {
        val id = ProviderRouteLog.attemptId(request.id, request.workIdentity, route.kind)
        val event = ProviderRouteEvent.LocalWorkOrderInputLimit
        _event_(route, event)
        attempts :+= AiGenericRouteAttempt(route.kind, id, "declined", Some(event.reason), 0L, None)
      } else if (!workorder && (route.kind == AiGenericRouteKind.ProviderPrepaidCredit ||
          (evaluator.nonEmpty || routing.nonEmpty) && route.kind == AiGenericRouteKind.VerifiedComplimentaryMonthly) &&
          checksdailybeforecredit && !dailyexhausted)
        _event_(route, ProviderRouteEvent.DailyExhaustionUnverified)
      else if (remaining > 0) {
        val caps = Vector("route" -> route.timeoutMillis, "binding" -> route.binding.limits.maxLatencyMillis) ++
          route.transportLimits ++ totalcaps.collect { case (name, cap) if cap == totalcap => name -> remaining }
        val timeout = caps.map(_._2).min
        if (timeout > 0) {
          val deadline = AiTaskDeadline.after(startedroute, timeout, readnanos)
          if (workorder) deadline.enableWorkOrderRouting()
          deadline.observeRoute(event => _event_(route, event))
          deadline.observeLateOutput((valid, elapsed, limit) => sink.lateOutput(
            request.id, request.workIdentity, route.kind, valid, elapsed, limit))
          _event_(route, ProviderRouteEvent.RouteEntered)
          sink.routeTimeout(request.id, request.workIdentity, route.kind, timeout,
            caps.collect { case (factor, maximum) if maximum == timeout => factor })
          deadline.allowPhaseLateAccounting()
          val mode = route.kind match {
            case AiGenericRouteKind.LocalOllama => AiTaskAllowanceMode.Standard
            case AiGenericRouteKind.VerifiedDaily => AiTaskAllowanceMode.VerifiedDaily
            case AiGenericRouteKind.VerifiedComplimentaryMonthly => AiTaskAllowanceMode.VerifiedComplimentaryMonthly
            case AiGenericRouteKind.ProviderPrepaidCredit => AiTaskAllowanceMode.ProviderPrepaidCredit
            case AiGenericRouteKind.ClaudeCli => AiTaskAllowanceMode.ClaudeCodeStructured
          }
          val attemptid = ProviderRouteLog.attemptId(request.id, request.workIdentity, route.kind)
          val reviewroute = route.kind match {
            case AiGenericRouteKind.LocalOllama => Some(AiDispatchContract.Route.Local)
            case AiGenericRouteKind.VerifiedDaily => Some(AiDispatchContract.Route.OpenAiDaily)
            case AiGenericRouteKind.VerifiedComplimentaryMonthly => Some(AiDispatchContract.Route.OpenAiMonthly)
            case AiGenericRouteKind.ProviderPrepaidCredit if workorder => Some(AiDispatchContract.Route.OpenAiPrepaidCredit)
            case AiGenericRouteKind.ClaudeCli => Some(AiDispatchContract.Route.ClaudeCli)
            case _ => None
          }
          val executionid = (for { state <- review; selectedroute <- reviewroute }
            yield state.attemptId(selectedroute, "route-execution")).getOrElse(attemptid)
          if (review.nonEmpty) _bind_review_log(deadline, sink, request.id, request.workIdentity, route.kind, executionid)
          val kind = workkind.map(_.wire).orElse(request.workKind).getOrElse(WorkKind.Generic.wire)
          val reasoning = if (route.kind == AiGenericRouteKind.ProviderPrepaidCredit && routing.isEmpty)
            prepaidexecutionclass.fold(request.reasoning)(_.id) else request.reasoning
          val bounded = AiTaskRequest(executionid, kind, input, request.outputSchema,
            request.requiredCapabilities, Set.empty, reasoning, timeout,
            math.min(request.budgetMicrounits, route.binding.limits.budgetMicrounits), true, false,
            math.min(request.maxOutputCharacters, route.binding.limits.maxOutputCharacters),
            if (route.kind == AiGenericRouteKind.ClaudeCli) None else request.requestedModel, mode)
          val inputlimit = if (route.kind == AiGenericRouteKind.LocalOllama && !workkind.contains(WorkKind.StrategicDesign))
            route.binding.inputLimitRefusal(bounded, bytes) else None
          def _run_route_(callbacks: Option[AiTaskDeadline.DispatchCallbacks]): Consequence[AiTaskResult] = {
            if (workkind.contains(WorkKind.StrategicDesign) && route.kind != AiGenericRouteKind.VerifiedDaily &&
                route.kind != AiGenericRouteKind.ClaudeCli) {
              deadline.routeEvent(ProviderRouteEvent.StrategicRouteExcluded)
              Consequence.success(AiTaskResult.Declined(bounded, "strategic design requires verified daily route"))
            }
            else if (route.kind == AiGenericRouteKind.VerifiedComplimentaryMonthly &&
                !route.binding.enforcesComplimentaryMonthlyReservation) {
              deadline.routeEvent(ProviderRouteEvent.MonthlyReservationUnavailable)
              Consequence.success(AiTaskResult.Declined(bounded, "verified complimentary monthly reservation is unavailable"))
            }
            else route.binding.prepare(bounded, deadline).leftMap(_ ++ Consequence.operationIllegal(
              "ai.task.generic.preparation", "Generic task preparation failed").conclusion).map { case (candidates, invoker) =>
              val eligible = candidates.filter(c => c.provider == route.provider && c.verifiedForRequest == bounded &&
                bounded.requestedModel.forall(_ == c.model) && bounded.requiredCapabilities.subsetOf(c.capabilities) &&
                bounded.requiredTools.subsetOf(c.tools) &&
                (route.provider != "openai" || routing.forall(_.allowsOpenAi(mode, c.model))))
                .sortBy(c => (routing.filter(_ => route.kind == AiGenericRouteKind.VerifiedDaily)
                  .fold(invoker.candidatePriority(bounded, c))(_.dailyPriority(c.model)), c.model))
              val selected = if (route.kind == AiGenericRouteKind.VerifiedDaily) eligible else eligible.take(1)
              runWithDeadline(bounded, selected, invoker, Some(route.provider), deadline,
                for { state <- review; selectedroute <- reviewroute } yield state -> selectedroute,
                callbacks)
            }
          }
          val run = inputlimit.fold {
            if (review.nonEmpty) AiTaskDeadline.awaitWithDispatchCallbacks(deadline)(callbacks => _run_route_(Some(callbacks)))
            else AiTaskDeadline.awaitClassified(deadline)(_run_route_(None))
          } { limit => Right(Consequence.success(AiTaskResult.Declined(bounded, limit.reason))) }
          val elapsed = _elapsed_millis(startedroute, readnanos)
          var preparationFailed = false
          var evaluation = Option.empty[AiResultEvaluationEvidence]
          var terminal = Option.empty[AiGenericTaskDecision]
          var timeoutevent = Option.empty[ProviderRouteEvent]
          val (state, why, receipt, current) = run match {
            case Left(failure) =>
              val revieweffect = deadline.reviewDispatch
              val possible = revieweffect match {
                case AiTaskDeadline.ReviewDispatch.Possible => true
                case AiTaskDeadline.ReviewDispatch.ConfirmedNotStarted => false
                case AiTaskDeadline.ReviewDispatch.Unrequested => failure.receipt.nonEmpty
              }
              _event_(route, if (!possible) ProviderRouteEvent.AwaitBeforeDispatch
                else ProviderRouteEvent.AwaitAfterPossibleDispatch)
              if (failure.kind == "timeout" && revieweffect != AiTaskDeadline.ReviewDispatch.Possible &&
                  (routing.isEmpty || route.kind == AiGenericRouteKind.LocalOllama || !possible)) {
                val event = if (!possible) ProviderRouteEvent.TimeoutBeforeDispatch
                  else ProviderRouteEvent.TimeoutAfterDispatch
                timeoutevent = Some(event)
                ("declined", Some(event.reason), failure.receipt, None)
              } else ("uncertain", Some("route " + failure.kind), failure.receipt, None)
            case Right(Consequence.Failure(conclusion)) =>
              preparationFailed = true
              preparationFailures :+= Consequence.Failure(conclusion)
              ("declined", Some(conclusion.causes.headOption.map(_.displayMessage).getOrElse(conclusion.display)), None, None)
            case Right(Consequence.Success(value)) => value match {
              case AiTaskResult.Declined(_, reason) => ("declined", Some(reason), None, Option.when(inputlimit.isEmpty)(value))
              case AiTaskResult.Completed(_, a) => a.dispatch match {
                case AiTaskDispatch.Completed(record, r) if r.actualProvider.contains(a.selected.provider) &&
                    r.actualModel.exists(model => model == a.selected.model ||
                      (route.kind == AiGenericRouteKind.ClaudeCli && AiWorkRouting._matches_claude(a.selected.model, model))) &&
                    deadline.remainingMillis > 0 &&
                    (route.kind != AiGenericRouteKind.VerifiedDaily || (r.reservationBasis.contains("verified-daily-reservation") &&
                      input._diagnostic_target.flatMap(_.dailyPool).forall(pool => r.modelGroup.contains(pool.identity)))) &&
                    (route.kind != AiGenericRouteKind.VerifiedComplimentaryMonthly || r.reservationBasis.contains("verified-promotional-credit-reservation")) &&
                    (route.kind != AiGenericRouteKind.ProviderPrepaidCredit || r.reservationBasis.contains(
                      org.simplemodeling.textus.ai.provider.openai.OpenAiPrepaidCredit.basis)) =>
                  val projected = schema.fold(Consequence.unit) { contract =>
                    if (input._diagnostic_target.nonEmpty) TextusAiRecordProjection.validateDiagnosticC(record, contract)
                    else contract.validateC(record)
                  }
                  projected match {
                    case Consequence.Success(_) =>
                      evaluation = evaluator.map(_evaluate_result(_, record, total, readnanos))
                      evaluation.map(_.observation) match {
                        case Some(AiResultEvaluationObservation.Rejected(reason, _)) =>
                          ("failed", Some(reason), Some(r), None)
                        case Some(AiResultEvaluationObservation.Failed(reason, _, _)) =>
                          terminal = Some(AiGenericTaskDecision.EvaluationFailed(reason))
                          ("failed", Some(reason), Some(r), None)
                        case Some(AiResultEvaluationObservation.NeedsAdditionalContext) =>
                          terminal = Some(AiGenericTaskDecision.NeedsAdditionalContext(record))
                          ("completed", None, Some(r), Some(value))
                        case _ => ("completed", None, Some(r), Some(value))
                      }
                    case Consequence.Failure(conclusion) =>
                      preparationFailures :+= Consequence.Failure(conclusion)
                      ("failed", Some("Provider output failed the structured result contract"), Some(r), None)
                  }
                case AiTaskDispatch.Completed(_, r) => ("uncertain", Some("actual producer mismatch or deadline expired"), Some(r), Some(value))
                case _ => ("uncertain", Some("inconsistent result"), None, Some(value))
              }
              case AiTaskResult.ProviderDeclined(_, a) => a.dispatch match {
                case AiTaskDispatch.Declined(reason, r) =>
                  if (Set("Deadline expired before local dispatch", "Deadline expired before reservation",
                    "Deadline expired before dispatch")(reason)) timeoutevent = Some(ProviderRouteEvent.TimeoutBeforeDispatch)
                  ("declined", Some(reason), Some(r), Some(value))
                case _ => ("uncertain", Some("inconsistent result"), None, Some(value))
              }
              case AiTaskResult.Failed(_, a) => a.dispatch match {
                case AiTaskDispatch.Failed(reason, r) => ("failed", Some(reason), Some(r), Some(value))
                case _ => ("uncertain", Some("inconsistent result"), None, Some(value))
              }
              case AiTaskResult.Uncertain(_, a) => a.dispatch match {
                case AiTaskDispatch.Uncertain(reason, r) if (routing.isEmpty || route.kind == AiGenericRouteKind.LocalOllama) &&
                    Set("provider-http-timeout",
                    "Deadline expired after dispatch", "Deadline expired after local dispatch",
                    "Deadline expired during projection")(reason) =>
                  val event = if (reason == "provider-http-timeout") ProviderRouteEvent.HttpTimeout
                    else ProviderRouteEvent.TimeoutAfterDispatch
                  timeoutevent = Some(event)
                  ("declined", Some(event.reason), Some(r), None)
                case AiTaskDispatch.Uncertain(reason, r) =>
                  if (route.kind == AiGenericRouteKind.ClaudeCli && reason == ProviderRouteEvent.ClaudeProcessTimeout.reason)
                    timeoutevent = Some(ProviderRouteEvent.ClaudeProcessTimeout)
                  ("uncertain", Some(reason), Some(r), Some(value))
                case _ => ("uncertain", Some("inconsistent result"), None, Some(value))
              }
            }
          }
          attempts ++= review.toVector.flatMap(_.takeDeclines())
          val observedid = review.flatMap(_.lastAttempt).getOrElse(attemptid)
          attempts :+= AiGenericRouteAttempt(route.kind, observedid, state, why, elapsed, receipt,
            inputlimit.filter(_ => state == "declined"), evaluation, deadline.dispatchObservation, deadline.inputCountObservation)
          routing.foreach { _ =>
            val usage = receipt.flatMap(_.usage match {
              case AiTaskUsage.Measured(units, _) => Some(units)
              case AiTaskUsage.DailyReservation(units, _) => units
              case _ => None
            })
            sink.workRouting(request.id, request.workIdentity, route.kind, ProviderRouteEvent.WorkRoutingObserved,
              Vector("disposition" -> Json.fromString(state)) ++
              review.flatMap(_.lastAttempt).map(value => "review_attempt_id" -> Json.fromString(value)) ++
              Option.when(review.nonEmpty)("provider_attempt_id" -> Json.fromString(executionid)) ++
              receipt.flatMap(_.modelGroup).filter(value => AiProviderPing.DailyPool.values.exists(_.identity == value))
                .map(value => "daily_pool" -> Json.fromString(value)) ++
              deadline.dispatchObservation.flatMap(_.reservedTokens).map(value => "reserved_tokens" -> Json.fromLong(value)) ++
              usage.map(value => "observed_usage_units" -> Json.fromLong(value)) ++
              evaluation.map(value => "evaluation" -> Json.fromString(value.observation.wire)))
          }
          if (route.kind == AiGenericRouteKind.VerifiedDaily)
            dailyexhausted = !deadline.usedMachineShareContinuation && current.exists {
              case AiTaskResult.ProviderDeclined(_, attempt) => attempt.dispatch match {
                case AiTaskDispatch.Declined(_, evidence) =>
                  evidence.actualProvider.isEmpty && evidence.providerRequestId.isEmpty && evidence.reservationBasis.isEmpty &&
                    evidence.preDispatchExhaustions.lastOption.exists(value =>
                      value.provider == attempt.selected.provider && value.model == attempt.selected.model)
                case _ => false
              }
              case _ => false
            }
          if (inputlimit.nonEmpty) _event_(route, ProviderRouteEvent.InputLimit)
          else if (preparationFailed) _event_(route, ProviderRouteEvent.PreparationFailed)
          val returnevent = state match {
            case "completed" => ProviderRouteEvent.Completed
            case "declined" => ProviderRouteEvent.Declined
            case "failed" => ProviderRouteEvent.Failed
            case _ => ProviderRouteEvent.Uncertain
          }
          review.flatMap(_.lastAttempt) match {
            case Some(id) => sink.workRouting(request.id, request.workIdentity, route.kind, returnevent,
              Vector("review_attempt_id" -> Json.fromString(id), "provider_attempt_id" -> Json.fromString(executionid)))
            case None => _event_(route, returnevent)
          }
          timeoutevent.foreach(_event_(route, _))
          if (evaluation.exists(_.observation match {
              case AiResultEvaluationObservation.Failed("evaluation-timeout", _, _) => true
              case _ => false
            })) _event_(route, ProviderRouteEvent.EvaluationTimeout)
          if (review.nonEmpty) {
            val owner = review.get
            val converted = AiDispatchContract._receipt_c(receipt)
            if (converted.isSuccess == false) {
              owner.close()
              owner.record(AiDispatchContract.ReviewExternalDisposition.Uncertain, None)
              owner.fail()
              return result(AiGenericTaskOutcome(AiGenericTaskDecision.Unconfirmed("invalid external receipt"),
                AiGenericTaskEvidence(request.id, Some(bytes), Some("invalid external receipt"), receipt)))
            }
            owner.claimFailure match {
              case Some(reason) =>
                val decision = if (reason == "review-state-claim-unconfirmed") AiGenericTaskDecision.Unconfirmed(reason)
                  else AiGenericTaskDecision.Unavailable(reason)
                return result(AiGenericTaskOutcome(decision, AiGenericTaskEvidence(request.id, Some(bytes), Some(reason), receipt)))
              case None => ()
            }
            if (run.isLeft && owner.claimed && !owner.blocked) {
              if (deadline.reviewDispatch == AiTaskDeadline.ReviewDispatch.Possible) {
                owner.close()
                owner.record(AiDispatchContract.ReviewExternalDisposition.Uncertain, converted.toOption.flatten)
                return result(AiGenericTaskOutcome(AiGenericTaskDecision.Unconfirmed("external result is unconfirmed"),
                  AiGenericTaskEvidence(request.id, Some(bytes), Some("external result is unconfirmed"), receipt)))
              }
              val nosend = if (deadline.reviewDispatch == AiTaskDeadline.ReviewDispatch.ConfirmedNotStarted)
                converted.toOption.flatten else None
              owner.record(AiDispatchContract.ReviewExternalDisposition.NotStarted, nosend)
            }
            if (owner.blocked)
              return result(AiGenericTaskOutcome(AiGenericTaskDecision.Unconfirmed("review-outcome-recording-failed"),
                AiGenericTaskEvidence(request.id, Some(bytes), Some("review-outcome-recording-failed"), receipt)))
            if (owner.claimed) {
              val disposition = evaluation.map(_.observation) match {
                case Some(AiResultEvaluationObservation.NeedsAdditionalContext) =>
                  AiDispatchContract.ReviewExternalDisposition.NeedsEvidence
                case _ if state == "completed" => AiDispatchContract.ReviewExternalDisposition.Completed
                case _ if state == "uncertain" || (route.kind == AiGenericRouteKind.LocalOllama &&
                    state == "declined" && current.isEmpty) => AiDispatchContract.ReviewExternalDisposition.Uncertain
                case _ => AiDispatchContract.ReviewExternalDisposition.Failed
              }
              val recorded = owner.record(disposition, converted.toOption.flatten)
              if (!recorded)
                return result(AiGenericTaskOutcome(AiGenericTaskDecision.Unconfirmed("review-outcome-recording-failed"),
                  AiGenericTaskEvidence(request.id, Some(bytes), Some("review-outcome-recording-failed"), receipt)))
              if ((route.kind != AiGenericRouteKind.LocalOllama || disposition == AiDispatchContract.ReviewExternalDisposition.Uncertain) &&
                  state != "completed" && terminal.isEmpty) {
                val decision = if (state == "uncertain") AiGenericTaskDecision.Unconfirmed(why.getOrElse("external result is unconfirmed"))
                  else if (evaluation.exists(_.observation.isInstanceOf[AiResultEvaluationObservation.Rejected]))
                    AiGenericTaskDecision.NoUsableAnswer
                  else current.map(AiGenericTaskDecision.ApiResult.apply).getOrElse(AiGenericTaskDecision.Unavailable(why.getOrElse("external execution failed")))
                return result(AiGenericTaskOutcome(decision, AiGenericTaskEvidence(request.id, Some(bytes), why, receipt)))
              }
            }
          }
          run match {
            case Right(Consequence.Failure(conclusion)) if route.kind == AiGenericRouteKind.VerifiedDaily &&
                conclusion.causes.exists(_.observation.taxonomy.category == Taxonomy.Category.Configuration) =>
              val failure = if (input._diagnostic_target.exists(_.dailyPool.nonEmpty) && attempts.size == 1)
                conclusion ++ Consequence.operationIllegal[Unit]("ai.task.generic.preparation.no-send",
                  "The pinned diagnostic route stopped before dispatch").conclusion
                else conclusion
              val decision = if (attempts.exists(_.evaluation.nonEmpty))
                AiGenericTaskDecision.RoutePreparationFailed("Daily route configuration is invalid")
              else AiGenericTaskDecision.PreparationFailed(Consequence.Failure(failure))
              return result(AiGenericTaskOutcome(decision,
                AiGenericTaskEvidence(request.id, Some(bytes), why, None)))
            case _ => ()
          }
          if ((evaluator.nonEmpty || routing.nonEmpty) && state == "uncertain") {
            val reason = why.getOrElse("Provider result is unconfirmed")
            routeiterator.foreach(r => _event_(r, ProviderRouteEvent.EarlierRouteStopped))
            return result(AiGenericTaskOutcome(AiGenericTaskDecision.Unconfirmed(reason),
              AiGenericTaskEvidence(request.id, Some(bytes), Some(reason), receipt)))
          }
          // A known timeout grants fallback for that attempt only.
          if (attempts.exists(attempt => attempt.evaluation.isEmpty &&
              timeoutevents.exists(event => attempt.reason.contains(event.reason)))) attempts.find(_.outcome == "uncertain") match {
            case Some(unresolved) =>
              val reason = "A separate provider result is unconfirmed"
              val decision = unresolved.receipt match {
                case Some(receipt) => AiGenericTaskDecision.Indeterminate(reason, receipt)
                case None => AiGenericTaskDecision.PreparationFailed(
                  Consequence.operationIllegal("ai.task.provider-result-unconfirmed", reason))
              }
              return result(AiGenericTaskOutcome(decision,
                AiGenericTaskEvidence(request.id, Some(bytes), Some(reason), unresolved.receipt)))
            case None => ()
          }
          val decision = terminal.orElse(current.filter(_ => state == "completed").map(AiGenericTaskDecision.ApiResult.apply))
          if (decision.nonEmpty) {
            routeiterator.foreach(r => _event_(r, if (state == "completed") ProviderRouteEvent.EarlierRouteCompleted
              else ProviderRouteEvent.EarlierRouteStopped))
            return result(AiGenericTaskOutcome(decision.get, AiGenericTaskEvidence(request.id, Some(bytes), why, receipt)))
          }
          if (!preparationFailed || last.isEmpty && lastReceipt.isEmpty && lastDisposition == AiGenericApiDisposition.Declined) {
            last = current.filter {
              case _: AiTaskResult.Completed => false
              case _ => true
            }; lastReceipt = receipt; lastReason = why.getOrElse(state)
            lastDisposition = state match {
              case "failed" => AiGenericApiDisposition.Failed
              case "uncertain" => AiGenericApiDisposition.Uncertain
              case _ => AiGenericApiDisposition.Declined
            }
          }
        } else _event_(route, ProviderRouteEvent.RouteDeadlineExpired)
      } else {
        lastReason = "total deadline expired before route"
        _event_(route, ProviderRouteEvent.TotalDeadlineExpired)
      }
    }
    if (attempts.exists(_.evaluation.exists(_.observation.isInstanceOf[AiResultEvaluationObservation.Rejected])))
      result(AiGenericTaskOutcome(AiGenericTaskDecision.NoUsableAnswer,
        AiGenericTaskEvidence(request.id, Some(bytes), None, None)))
    else if (!request.callerEligible && preparationFailures.nonEmpty && last.isEmpty && lastReceipt.isEmpty &&
        lastDisposition == AiGenericApiDisposition.Declined && !attempts.exists(_.inputLimit.nonEmpty)) {
      val combined = preparationFailures.tail.foldLeft(preparationFailures.head) { (a, b) =>
        b match {
          case Consequence.Failure(conclusion) => a.leftMap(_ ++ conclusion)
          case _ => a
        }
      }
      // Only explicit preparation failures on every attempted route prove that none dispatched.
      val failure = if (attempts.size == preparationFailures.size &&
          attempts.forall(attempt => attempt.outcome == "declined" && attempt.receipt.isEmpty))
        combined.leftMap(_ ++ Consequence.operationIllegal[Unit]("ai.task.generic.preparation.no-send",
          "Generic route preparation stopped before dispatch").conclusion)
      else combined
      result(AiGenericTaskOutcome(AiGenericTaskDecision.PreparationFailed(failure),
        AiGenericTaskEvidence(request.id, Some(bytes), Some(lastReason), None)))
    } else result(fallback(lastReason, Some(bytes), lastReceipt, last, lastDisposition))
  }

  private def _common_input_limit_reason(request: AiGenericTaskRequest, bytes: Int): String =
    s"Common input exceeds byte limit ($bytes UTF-8 bytes, limit ${math.min(request.maxInputBytes, 524288)} bytes)"

  def run(
    request: AiTaskRequest,
    candidates: Vector[AiTaskCandidate],
    invoker: AiTaskInvoker
  ): AiTaskResult = run(request, candidates, invoker, None)

  def run(
    request: AiTaskRequest,
    candidates: Vector[AiTaskCandidate],
    invoker: AiTaskInvoker,
    preferredProvider: Option[String]
  ): AiTaskResult = _run_internal(request, candidates, invoker, preferredProvider, None)

  private[runtime] def runWithDeadline(request: AiTaskRequest, candidates: Vector[AiTaskCandidate],
      invoker: AiTaskInvoker, preferredProvider: Option[String], deadline: AiTaskDeadline,
      review: Option[(AiReviewRun, AiDispatchContract.Route)] = None,
      callbacks: Option[AiTaskDeadline.DispatchCallbacks] = None): AiTaskResult =
    _run_internal(request, candidates, invoker, preferredProvider, Some(deadline), review, callbacks)

  private def _run_internal(request: AiTaskRequest, candidates: Vector[AiTaskCandidate],
      invoker: AiTaskInvoker, preferredprovider: Option[String], deadline: Option[AiTaskDeadline],
      review: Option[(AiReviewRun, AiDispatchContract.Route)] = None,
      callbacks: Option[AiTaskDeadline.DispatchCallbacks] = None): AiTaskResult = {
    def _on_dispatch_[A](body: => A): A = callbacks match {
      case Some(owner) => owner(body)
      case None => body
    }
    val strategic = request._work_kind.contains(WorkKind.StrategicDesign)
    val daily = request.requiresVerifiedDaily
    if (strategic && request.requestedModel.isEmpty && request.input._work_routing.isEmpty)
      return AiTaskResult.Declined(request, "Strategic design requires an exact model")
    val activeDeadline = deadline.orElse(Option.when(daily)(AiTaskDeadline.after(System.nanoTime(), request.maxLatencyMillis)))
    if (daily) activeDeadline.foreach(_.requireDailyReservation())
    val eligible = candidates.filter { candidate =>
      val included = candidate.verifiedIncludedUnits.exists(_ >= candidate.requiredUnits)
      val affordable = candidate.verifiedCostUpperBoundMicrounits.exists(_ <= request.budgetMicrounits)
      val prepaid = invoker match {
        case openai: org.simplemodeling.textus.ai.provider.openai.OpenAiBoundedTaskInvoker =>
          openai.admitsPrepaid(request, candidate)
        case _ => false
      }
      (!daily || candidate.provider == "openai") && request.requestedModel.forall(_ == candidate.model) &&
        (candidate.provider != "openai" || request.input._work_routing.forall(_.allowsOpenAi(request.allowanceMode, candidate.model))) &&
        candidate.verifiedForRequest == request &&
        request.requiredCapabilities.subsetOf(candidate.capabilities) &&
        request.requiredTools.subsetOf(candidate.tools) &&
        candidate.verifiedCostUpperBoundMicrounits.forall(_ <= request.budgetMicrounits) &&
        (included || prepaid || (!daily && request.allowPaidOverage && candidate.verifiedPaidEntitlement && candidate.verifiedIncludedUnits.isDefined && affordable))
    }
    val ranked = eligible.sortBy { candidate =>
      val included = candidate.verifiedIncludedUnits.exists(_ >= candidate.requiredUnits)
      (if (request.preferIncludedQuota && included) 0 else 1,
        if (preferredprovider.contains(candidate.provider)) 0 else 1, candidate.provider,
        request.input._work_routing.filter(_ => daily).fold(invoker.candidatePriority(request, candidate))(_.dailyPriority(candidate.model)),
        candidate.model)
    }
    val ambiguous = candidates.groupBy(candidate => (candidate.provider, candidate.model)).exists(_._2.size > 1)
    if (ambiguous) {
      activeDeadline.foreach(_.routeEvent(ProviderRouteEvent.AmbiguousCandidates))
      AiTaskResult.Declined(request, "Ambiguous provider and model candidate")
    } else {
      if (ranked.isEmpty) activeDeadline.foreach(_.routeEvent(ProviderRouteEvent.NoEligibleCandidate))
      def runCandidate(remaining: Vector[AiTaskCandidate], index: Int,
          previousExhaustions: Vector[AiTaskPreDispatchExhaustion]): AiTaskResult = remaining.headOption match {
      case None => AiTaskResult.Declined(request, noVerifiedCandidate)
      case Some(candidate) =>
        val candidateid = review.fold(request.id) { case (state, route) => state.attemptId(route, candidate.model) }
        review.foreach { case (state, _) => state.selectAttempt(candidateid) }
        review.foreach(_ => activeDeadline.foreach(_.selectReviewCandidate(candidateid)))
        activeDeadline.foreach(_.routeEvent(ProviderRouteEvent.CandidateSelected))
        val capability = try invoker.preflight(request, candidate) catch {
          case scala.util.control.NonFatal(_) => Left("Invoker preflight failed")
        }
        val admitted = capability.exists { c =>
          c.request == request && c.candidate == candidate &&
            c.maxInputCharacters >= request.input.content.length &&
            c.maxOutputCharacters > 0 && c.maxOutputCharacters <= request.maxOutputCharacters &&
            c.maxCostMicrounits >= 0 && c.maxCostMicrounits <= request.budgetMicrounits &&
            candidate.verifiedCostUpperBoundMicrounits.forall(_ <= c.maxCostMicrounits) &&
            c.deadlineMillis > 0 && c.deadlineMillis <= request.maxLatencyMillis &&
            c.exactModel && c.singleAttempt && c.endToEndDeadline
        }
        if (!admitted) {
          activeDeadline.foreach(_.routeEvent(ProviderRouteEvent.PreflightDeclined))
          val reason = capability.left.toOption.getOrElse("Invoker cannot guarantee request bounds")
          val receipt = AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown)
            .copy(preDispatchExhaustions = previousExhaustions)
          if (daily && remaining.size > 1 && review.exists(_._1.workOrder)) {
            review.foreach(_._1.retainDecline(candidateid, candidate.model, reason, receipt))
            return runCandidate(remaining.tail, index, previousExhaustions)
          }
          if (previousExhaustions.isEmpty) return AiTaskResult.Declined(request, reason)
          return AiTaskResult.ProviderDeclined(request, AiTaskAttempt(index, candidate, AiTaskDispatch.Declined(reason, receipt)))
        }
        activeDeadline.foreach(_.routeEvent(ProviderRouteEvent.PreflightAdmitted))
        if (review.exists { case (state, route) => !_on_dispatch_(state.claim(route, candidate.model, candidateid)) })
          return AiTaskResult.Declined(request, review.flatMap(_._1.claimFailure).getOrElse("review-state-claim-guard-refused"))
        if (review.nonEmpty && !activeDeadline.exists(_.requestReviewDispatch()))
          return AiTaskResult.Declined(request, "Deadline expired before dispatch")
        activeDeadline.foreach(_.routeEvent(ProviderRouteEvent.DispatchRequested))
        val dispatch = try activeDeadline match {
          case Some(d) => invoker.dispatchAfterPreflight(request, candidate, d)
          case None => invoker.invoke(request, candidate)
        } catch {
          case scala.util.control.NonFatal(_) =>
            AiTaskDispatch.Uncertain("Invoker failed without a dispatch disposition",
              activeDeadline.flatMap(_.observedReceipt).getOrElse(AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown)))
        }
        dispatch match {
          case AiTaskDispatch.Completed(_, receipt) => activeDeadline.foreach(_.observeRouteResponse(receipt))
          case AiTaskDispatch.Failed(_, receipt) => activeDeadline.foreach(_.observeRouteResponse(receipt))
          case AiTaskDispatch.Uncertain(_, receipt) => activeDeadline.foreach(_.observeRouteResponse(receipt))
          case _ => ()
        }
        def withHistory(receipt: AiTaskReceipt): AiTaskReceipt =
          if (previousExhaustions.isEmpty) receipt else receipt.copy(preDispatchExhaustions = previousExhaustions)
        val retained = dispatch match {
          case AiTaskDispatch.Completed(output, receipt) => AiTaskDispatch.Completed(output, withHistory(receipt))
          case AiTaskDispatch.Declined(reason, receipt) => AiTaskDispatch.Declined(reason, withHistory(receipt))
          case AiTaskDispatch.Failed(reason, receipt) => AiTaskDispatch.Failed(reason, withHistory(receipt))
          case AiTaskDispatch.Uncertain(reason, receipt) => AiTaskDispatch.Uncertain(reason, withHistory(receipt))
        }
        val attempt = AiTaskAttempt(index, candidate, retained)
        def _send_evidence_(receipt: AiTaskReceipt): Boolean =
          receipt.actualProvider.nonEmpty || receipt.actualModel.nonEmpty || receipt.providerRequestId.nonEmpty ||
            receipt.trace.nonEmpty || receipt.usage != AiTaskUsage.Unknown
        dispatch match {
          case AiTaskDispatch.Completed(_, _) => AiTaskResult.Completed(request, attempt)
          case AiTaskDispatch.Uncertain(_, _) => AiTaskResult.Uncertain(request, attempt)
          case AiTaskDispatch.Declined(reason, receipt) =>
            if (review.exists(_._1.workOrder)) {
              val observed = activeDeadline.flatMap(_.observedReceipt).filter(_send_evidence_)
                .orElse(Option.when(_send_evidence_(receipt))(receipt))
              if (observed.nonEmpty)
                return AiTaskResult.Uncertain(request, attempt.copy(dispatch = AiTaskDispatch.Uncertain(
                  "Provider evidence contradicts a pre-dispatch refusal", withHistory(observed.get))))
            }
            review.foreach { case (state, _) =>
              val converted = AiDispatchContract._receipt_c(Some(receipt))
              if (converted.isSuccess && !_send_evidence_(receipt) &&
                  !activeDeadline.flatMap(_.observedReceipt).exists(_send_evidence_))
                activeDeadline.foreach(_.confirmReviewNotStarted())
              _on_dispatch_ {
                if (converted.isSuccess)
                  state.record(AiDispatchContract.ReviewExternalDisposition.NotStarted, converted.toOption.flatten)
                else {
                  state.record(AiDispatchContract.ReviewExternalDisposition.Uncertain, None)
                  state.fail()
                }
              }
            }
            if (review.exists(_._1.blocked))
              return AiTaskResult.ProviderDeclined(request, attempt)
            val next = remaining.drop(1).headOption
            val count = activeDeadline.flatMap(_.inputCountObservation)
            val evidence = next.flatMap(n => invoker.takeExhaustionAfterDecline(request, candidate, n))
            evidence match {
              case Some(_) if review.exists(_._1.workOrder) && !activeDeadline.exists(_.continueAfterNonDispatch()) =>
                AiTaskResult.ProviderDeclined(request, attempt)
              case Some(value) if activeDeadline.exists(_.takeMachineShareContinuation()) =>
                review.foreach { case (state, _) => state.retainDecline(candidateid, candidate.model, reason,
                  receipt.copy(preDispatchExhaustions = previousExhaustions :+ value), count) }
                runCandidate(remaining.tail, index, previousExhaustions)
              case Some(value) =>
                activeDeadline.foreach(_.routeEvent(ProviderRouteEvent.VerifiedAllowanceExhausted))
                deadline.foreach(_.recordExhaustion(value))
                review.foreach { case (state, _) => state.retainDecline(candidateid, candidate.model, reason,
                  receipt.copy(preDispatchExhaustions = previousExhaustions :+ value), count) }
                runCandidate(remaining.tail, index, previousExhaustions :+ value)
              case None if daily && next.nonEmpty && review.exists(_._1.workOrder) &&
                  activeDeadline.exists(_.continueAfterNonDispatch()) =>
                review.foreach(_._1.retainDecline(candidateid, candidate.model, reason, withHistory(receipt), count))
                runCandidate(remaining.tail, index, previousExhaustions)
              case None => invoker.takeTerminalExhaustion(request, candidate) match {
                case Some(value) =>
                  activeDeadline.foreach(_.routeEvent(ProviderRouteEvent.VerifiedAllowanceExhausted))
                  deadline.foreach(_.recordExhaustion(value))
                  val exhaustions = withHistory(receipt).preDispatchExhaustions :+ value
                  val terminal = AiTaskDispatch.Declined(reason, receipt.copy(preDispatchExhaustions = exhaustions))
                  AiTaskResult.ProviderDeclined(request, attempt.copy(dispatch = terminal))
                case None => AiTaskResult.ProviderDeclined(request, attempt)
              }
            }
          case AiTaskDispatch.Failed(_, _) => AiTaskResult.Failed(request, attempt)
        }
      }
      runCandidate(remaining = ranked, index = 1, previousExhaustions = Vector.empty)
    }
  }
}
