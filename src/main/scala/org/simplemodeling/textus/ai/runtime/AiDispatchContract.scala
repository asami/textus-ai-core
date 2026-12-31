package org.simplemodeling.textus.ai.runtime

import org.goldenport.{Conclusion, Consequence}
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.spi.ai.runner.AiExecutionClass
import org.goldenport.datatype.{ExternalId, IdentifierBase, SpecialId}
import org.goldenport.record.Record
import org.simplemodeling.textus.ai.provider.codex.CodexReasoningLevel
import scala.concurrent.duration.{FiniteDuration, MILLISECONDS}

/** Typed contract for generic provider and caller task routing.
  *
  * @since   Dec.  2, 2026
  * @version Dec.  6, 2026
  */
object AiDispatchContract {
  /** An identity in the dispatch protocol, assigned by the caller or dispatch runtime. */
  sealed abstract class DispatchId(value: String) extends SpecialId(value, DispatchId.MAX_UTF8_BYTES)

  object DispatchId {
    val MAX_UTF8_BYTES: Int = 4096
    def isValidValue(value: String): Boolean = IdentifierBase.isBoundedValue(value, MAX_UTF8_BYTES)
  }

  final case class RequestId(text: String) extends DispatchId(text)
  final case class WorkId(text: String) extends DispatchId(text)
  final case class ResultContractId(text: String) extends DispatchId(text)
  final case class ConcreteModelId(text: String) extends ExternalId(text)
  final case class CapabilityId(text: String) extends ExternalId(text)
  final case class ToolId(text: String) extends ExternalId(text)
  final case class AttemptId(text: String) extends DispatchId(text)
  final case class ProviderId(text: String) extends ExternalId(text)
  final case class ProviderRequestId(text: String) extends ExternalId(text)
  final case class TraceId(text: String) extends ExternalId(text)
  final case class ModelGroupId(text: String) extends ExternalId(text)
  final case class AllocationEvidenceId(text: String) extends ExternalId(text)
  final case class ExternalUsageEvidenceId(text: String) extends ExternalId(text)

  private[runtime] def _external_id_c[A <: ExternalId](value: String)(build: String => A): Consequence[A] =
    if (ExternalId.isValidValue(value)) Consequence.success(build(value))
    else Consequence.operationIllegal("ai.task.invalid", "Invalid external AI identifier")

  private[runtime] def _dispatch_id_c[A <: DispatchId](value: String)(build: String => A): Consequence[A] =
    if (DispatchId.isValidValue(value)) Consequence.success(build(value))
    else Consequence.operationIllegal("ai.task.invalid", "Invalid AI dispatch identifier")

  enum ThinkingModel(val wire: String) {
    case LightweightThinking extends ThinkingModel("lightweight-thinking")
    case StandardThinking extends ThinkingModel("standard-thinking")
    case IndependentTechnicalReview extends ThinkingModel("independent-technical-review")
    case BoundedSourceCorrection extends ThinkingModel("bounded-source-correction")
    case StrategicDesign extends ThinkingModel("strategic-design")
  }

  object ThinkingModel {
    def fromWireC(value: String): Consequence[ThinkingModel] =
      values.find(_.wire == value).fold(
        Consequence.operationIllegal("ai.task.invalid", "Unknown abstract thinking model"))(Consequence.success)
  }

  enum WorkKind(val wire: String) {
    case Generic extends WorkKind("generic")
    case Review extends WorkKind("review")
    case Repair extends WorkKind("repair")
    case IndependentReview extends WorkKind("independent-review")
    case Implementation extends WorkKind("implementation")
    case ProgramRepair extends WorkKind("program-repair")
    case CompilerRepair extends WorkKind("compiler-repair")
    case StrategicDesign extends WorkKind("strategic-design")
    case Classification extends WorkKind("classification")
    case Extraction extends WorkKind("extraction")
    case ScopedAnalysis extends WorkKind("scoped-analysis")
    case TaskInstructionGeneration extends WorkKind("task-instruction-generation")
  }

  object WorkKind {
    def fromWire(value: String): Option[WorkKind] = values.find(_.wire == value)

    def fromWireC(value: String): Consequence[WorkKind] =
      fromWire(value).fold(
        Consequence.operationIllegal("ai.task.invalid", "Unknown generic AI work kind"))(Consequence.success)
  }

  enum RoutingPolicy(val wire: String) {
    case Default extends RoutingPolicy("default-v1")
    case VerifiedFree extends RoutingPolicy("verified-free-v1")
  }

  object RoutingPolicy {
    def fromWireC(value: String): Consequence[RoutingPolicy] =
      values.find(_.wire == value).fold(
        Consequence.operationIllegal("ai.task.invalid", "Unknown AI routing policy"))(Consequence.success)
  }

  final case class CostBudgetMicrounits(value: Long) {
    require(value >= 0)
  }
  final case class OutputCharacterLimit(value: Int) {
    require(value > 0)
  }
  final case class InputByteLimit(value: Int) {
    require(value > 0)
  }

  final case class Limits(maxLatency: FiniteDuration, costBudget: CostBudgetMicrounits,
    outputLimit: OutputCharacterLimit, inputLimit: InputByteLimit) {
    require(maxLatency != null && maxLatency.toMillis > 0 && maxLatency.toMillis <= AiTaskDeadline.maxMillis)
  }

  object Limits {
    def fromWireC(latencyMillis: Long, costMicrounits: Long, outputCharacters: Int,
      inputBytes: Int): Consequence[Limits] =
      if (latencyMillis > 0 && latencyMillis <= AiTaskDeadline.maxMillis &&
          costMicrounits >= 0 && outputCharacters > 0 && inputBytes > 0)
        Consequence.success(Limits(FiniteDuration(latencyMillis, MILLISECONDS), CostBudgetMicrounits(costMicrounits),
          OutputCharacterLimit(outputCharacters), InputByteLimit(inputBytes)))
      else Consequence.operationIllegal("ai.task.invalid", "Invalid AI dispatch limits")
  }
  final case class CodexModel(model: ConcreteModelId, effort: CodexReasoningLevel,
    familySelection: Option[AiModelFamilyProfile.Selection] = None)
  enum CallerRole(val wire: String, private val effort: CodexReasoningLevel) {
    case Mechanical extends CallerRole("mechanical", CodexReasoningLevel.Medium)
    case Small extends CallerRole("small", CodexReasoningLevel.Medium)
    case Ordinary extends CallerRole("ordinary", CodexReasoningLevel.High)
    case SolMedium extends CallerRole("sol-medium", CodexReasoningLevel.Medium)
    case Difficult extends CallerRole("difficult", CodexReasoningLevel.High)
    case Hardest extends CallerRole("hardest", CodexReasoningLevel.XHigh)

    /** Legacy unchecked entry point. Invalid configuration raises its Consequence. */
    @deprecated("Use resolveC to handle configuration failures", "0.2.3")
    def selection: CodexModel = _selection(AiModelFamilyProfile._host_home)

    private[runtime] def _selection(home: java.nio.file.Path): CodexModel =
      resolveC(home, AiModelFamilyProfile.Availability.Unknown).take

    def family: AiModelFamilyProfile.Family = this match {
      case Mechanical => AiModelFamilyProfile.Family.Luna
      case Small | Ordinary => AiModelFamilyProfile.Family.Terra
      case SolMedium | Difficult | Hardest => AiModelFamilyProfile.Family.Sol
    }

    def resolveC(home: java.nio.file.Path,
      availability: AiModelFamilyProfile.Availability): Consequence[CodexModel] =
      AiModelFamilyProfile.resolveC(family, effort, home, availability).map { selected =>
        CodexModel(selected.model, selected.effort, Some(selected))
      }
  }

  object CallerRole {
    val capability = "textus-ai.codex-caller-selection.v1"

    def readC(value: String): Consequence[CallerRole] =
      values.find(_.wire == value).fold(
        Consequence.operationIllegal("ai.task.invalid", "Unknown logical Codex caller role"))(Consequence.success)
  }
  final case class ModelBinding(executionClass: AiExecutionClass, apiModel: Option[ConcreteModelId],
    codex: Option[CodexModel])

  /** A dispatch request for one caller-owned unit of work and its expected result contract.
    * The result contract ID names the expected result type, such as GoalPhaseWorkResult.
    */
  final case class Intent(requestId: RequestId, workId: WorkId, resultContractId: ResultContractId,
    thinking: ThinkingModel, kind: Option[WorkKind], context: AiGenericContextAccess,
    schema: AiStructuredOutputSchema, capabilities: Set[CapabilityId], tools: Set[ToolId],
    limits: Limits, callerAllowed: Boolean, routingPolicy: RoutingPolicy = RoutingPolicy.Default,
    callerRole: Option[CallerRole] = None) {
    private[runtime] var _classified_work: Option[AiWorkRouting.Classification] = None
    private[runtime] var _exact_model: Option[String] = None
    private[runtime] var _claude_allowed: Boolean = false
  }

  final class Payload private (private[runtime] val wire: String)

  object Payload {
    def fromWireC(content: String): Consequence[Payload] =
      if (Option(content).exists(c => c.nonEmpty && c.length <= 1000000)) Consequence.success(new Payload(content))
      else Consequence.operationIllegal("ai.task.encoder", "Invalid generic encoder content")
  }

  trait Encoder {
    def encode(request: Intent): Consequence[Payload]
  }

  final case class Reason private[AiDispatchContract] (description: String)
  final case class Receipt(provider: Option[ProviderId], model: Option[ConcreteModelId],
    request: Option[ProviderRequestId], trace: Option[TraceId], usage: AiTaskUsage,
    reservation: Option[ReservationBasis], group: Option[ModelGroupId],
    allocation: Option[AllocationEvidenceId], externalUsage: Option[ExternalUsageEvidenceId],
    externalUsageTokens: Option[Long])
  enum ReservationBasis {
    case DailyComplimentary, MonthlyComplimentary, ProviderPrepaidBalance
    case Other(value: Reason)
  }
  enum AttemptState {
    case Completed, Declined, Failed, Uncertain
  }
  enum Route {
    case Local, OpenAiDaily, OpenAiMonthly, OpenAiPrepaidCredit, ClaudeCli
  }

  /** The candidate owner supplies this identity from its retained work state. */
  final case class ReviewCandidate(identity: String, revision: String) {
    require(DispatchId.isValidValue(identity) && DispatchId.isValidValue(revision))
  }

  /** The identity that must be admitted atomically before an external effect. */
  final case class ReviewExternalBinding(request: RequestId, work: WorkId, candidate: ReviewCandidate,
      route: Route, model: ConcreteModelId, attempt: AttemptId, evidenceContinuation: Option[String]) {
    require(Set(Route.Local, Route.OpenAiDaily, Route.OpenAiMonthly, Route.OpenAiPrepaidCredit, Route.ClaudeCli).contains(route))
    require(evidenceContinuation.forall(DispatchId.isValidValue))
  }

  enum ReviewExternalDisposition {
    case NotStarted, Completed, Failed, Uncertain, NeedsEvidence
  }

  /**
    * Implemented by the owner of the candidate and its durable adoption state.
    * Admission must atomically reject stale, crossed or already admitted bindings.
    * Recording NotStarted is valid only for a confirmed pre-send denial. Other
    * dispositions must retain the original binding and must not authorize a
    * different external route. NeedsEvidence may authorize only a continuation
    * bound to the same candidate and route.
    */
  trait ReviewStateOwner {
    def admit(binding: ReviewExternalBinding): Consequence[Boolean]
    def observe(binding: ReviewExternalBinding, disposition: ReviewExternalDisposition,
      receipt: Option[Receipt]): Consequence[Unit]
  }
  val reviewCapability = "textus-ai.independent-review.v1"
  val workOrderCapability = "textus-ai.work-order-routing.v1"
  val reviewOwnerProperty = "textus-ai.independent-review.state-owner"

  /** Cross-CAR carrier uses only JDK types and a versioned JSON exchange. */
  object ReviewStateOwner {
    val adapter = "textus-ai.review-state-owner.v1"
    private val _parser = io.circe.jawn.JawnParser(allowDuplicateKeys = false)

    private[runtime] def _admit(owner: ReviewStateOwner, binding: ReviewExternalBinding): Either[String, Unit] =
      try owner.admit(binding) match {
        case Consequence.Success(true) => Right(())
        case Consequence.Success(false) => Left("review-state-admission-refused")
        case Consequence.Failure(_) => Left("review-state-admission-error")
      } catch {
        case _: InterruptedException =>
          Thread.currentThread().interrupt()
          Left("review-state-admission-error")
        case scala.util.control.NonFatal(_) => Left("review-state-admission-error")
      }

    private[runtime] def _observe(owner: ReviewStateOwner, binding: ReviewExternalBinding,
        disposition: ReviewExternalDisposition, receipt: Option[Receipt]): Boolean =
      try owner.observe(binding, disposition, receipt).isSuccess
      catch {
        case _: InterruptedException =>
          Thread.currentThread().interrupt()
          false
        case scala.util.control.NonFatal(_) => false
      }

    private[runtime] def _read_carrier(value: Any): Option[ReviewStateOwner] = _read_carrier(value, Vector.empty)

    private[runtime] def _read_carrier(value: Any,
        authorityfields: Vector[(String, io.circe.Json)]): Option[ReviewStateOwner] = value match {
      case owner: ReviewStateOwner if authorityfields.isEmpty => Some(owner)
      case carrier: java.util.function.Function[?, ?] =>
        val function = carrier.asInstanceOf[java.util.function.Function[String, String]]
        Some(new ReviewStateOwner {
          def admit(binding: ReviewExternalBinding): Consequence[Boolean] =
            _reply(function, _message(binding, "admit", None, None).deepMerge(io.circe.Json.obj(authorityfields*)), "admitted")
          def observe(binding: ReviewExternalBinding, disposition: ReviewExternalDisposition,
              receipt: Option[Receipt]): Consequence[Unit] =
            if (_reply(function, _message(binding, "observe", Some(disposition), receipt).deepMerge(io.circe.Json.obj(authorityfields*)), "recorded").toOption.contains(true)) Consequence.unit
            else Consequence.operationIllegal("ai.task.review-state", "Review outcome was not recorded")
        })
      case _ => None
    }

    private def _reply(function: java.util.function.Function[String, String], document: io.circe.Json,
        field: String): Consequence[Boolean] = {
      val reply = Option(function.apply(document.noSpaces))
        .flatMap(value => _parser.parse(value).toOption).filter(_.asObject.exists(_.keys.toSet == Set(field)))
        .flatMap(_.hcursor.get[Boolean](field).toOption)
      reply.fold(Consequence.valueInvalid[Boolean]("Invalid review state owner response"))(Consequence.success)
    }

    private def _message(binding: ReviewExternalBinding, operation: String,
        disposition: Option[ReviewExternalDisposition], receipt: Option[Receipt]): io.circe.Json = {
      import io.circe.Json
      val route = binding.route match {
        case Route.Local => "local-ollama"
        case Route.OpenAiDaily => "openai-daily"
        case Route.OpenAiMonthly => "openai-complimentary-monthly"
        case Route.OpenAiPrepaidCredit => "openai-prepaid-credit"
        case Route.ClaudeCli => "claude-cli"
        case _ => "invalid"
      }
      val fields = Vector[(String, Json)]("contract" -> Json.fromString(adapter), "operation" -> Json.fromString(operation),
        "request_id" -> Json.fromString(binding.request.value), "work_identity" -> Json.fromString(binding.work.value),
        "candidate_identity" -> Json.fromString(binding.candidate.identity),
        "candidate_revision" -> Json.fromString(binding.candidate.revision), "route" -> Json.fromString(route),
        "model" -> Json.fromString(binding.model.value), "attempt_id" -> Json.fromString(binding.attempt.value),
        "evidence_continuation" -> binding.evidenceContinuation.fold(Json.Null)(Json.fromString)) ++
        disposition.map(value => "disposition" -> Json.fromString(value match {
          case ReviewExternalDisposition.NotStarted => "not-started"
          case ReviewExternalDisposition.Completed => "completed"
          case ReviewExternalDisposition.Failed => "failed"
          case ReviewExternalDisposition.Uncertain => "uncertain"
          case ReviewExternalDisposition.NeedsEvidence => "needs-evidence"
        })) ++ Option.when(operation == "observe")("receipt" -> receipt.fold(Json.Null) { value =>
          Json.obj((Vector[(String, Json)]("usage_kind" -> Json.fromString(value.usage match {
            case AiTaskUsage.Unknown => "unknown"
            case _: AiTaskUsage.Measured => "measured"
            case _: AiTaskUsage.Estimated => "estimated"
            case _: AiTaskUsage.DailyReservation => "daily-reservation"
          })) ++ value.provider.map(v => "provider" -> Json.fromString(v.value)) ++
            value.model.map(v => "model" -> Json.fromString(v.value)) ++
            value.request.map(v => "provider_request_id" -> Json.fromString(v.value)) ++
            value.trace.map(v => "trace" -> Json.fromString(v.value)) ++
            value.group.map(v => "model_group" -> Json.fromString(v.value)) ++
            value.allocation.map(v => "allocation" -> Json.fromString(v.value)) ++
            value.externalUsage.map(v => "external_usage" -> Json.fromString(v.value)) ++
            value.externalUsageTokens.map(v => "external_usage_tokens" -> Json.fromLong(v)) ++
            value.reservation.map(v => "reservation_basis" -> Json.fromString(v match {
              case ReservationBasis.DailyComplimentary => "verified-daily-reservation"
              case ReservationBasis.MonthlyComplimentary => "verified-promotional-credit-reservation"
              case ReservationBasis.ProviderPrepaidBalance => "provider-prepaid-balance"
              case ReservationBasis.Other(reason) => reason.description
            })) ++
            (value.usage match {
              case AiTaskUsage.Measured(tokens, cost) => Vector("tokens" -> Json.fromLong(tokens)) ++
                cost.map("cost_microunits" -> Json.fromLong(_))
              case AiTaskUsage.Estimated(tokens, cost) => Vector("tokens" -> Json.fromLong(tokens)) ++
                cost.map("cost_microunits" -> Json.fromLong(_))
              case AiTaskUsage.DailyReservation(tokens, settled) =>
                Vector("settled" -> Json.fromBoolean(settled)) ++ tokens.map("tokens" -> Json.fromLong(_))
              case _ => Vector.empty
            }))* )
        })
      Json.obj(fields*)
    }
  }
  final case class RouteAttempt(id: AttemptId, route: Route, state: AttemptState,
    reason: Option[Reason], elapsedMillis: Long, receipt: Option[Receipt])

  enum Decision {
    case Completed(record: Record)
    case Caller(selection: CodexModel, reason: Reason, previous: Option[AiGenericApiDisposition])
    case Unavailable(reason: Reason)
    case NoUsableResult(disposition: AiGenericApiDisposition, reason: Reason)
    case NeedsAdditionalContext(record: Record)
    case EvaluationFailed(reason: Reason)
    case NoUsableAnswer
    case RoutePreparationFailed(reason: Reason)
  }
  final case class Outcome(decision: Decision, request: RequestId, attempts: Vector[RouteAttempt],
    receipt: Option[Receipt], preparationFailures: Vector[Conclusion], routingPolicy: RoutingPolicy,
    private[runtime] val transport: AiGenericTaskOutcome)

  /** Preserve the typed failure when binding, encoding or preparing fails.
    * Provider refusals and uncertain receipts remain attributable outcomes. */
  private[runtime] def _execute_c(intent: Intent, encoder: Encoder, profiles: AiProfileConfig,
      binding: Option[AiBoundedRecordBinding], issuedClass: Option[AiExecutionClass] = None,
      diagnosticTarget: Option[AiDiagnosticTarget] = None,
      home: java.nio.file.Path = AiModelFamilyProfile._host_home,
      sink: ProviderRouteLog.Sink = ProviderRouteLog.default, evaluator: Option[AiResultEvaluator] = None,
      claude: Option[AiBoundedRecordBinding] = None)
      (using ExecutionContext): Consequence[Outcome] =
    Consequence.run {
      for {
        base <- profiles._thinking_model_c(intent.thinking)
        selected <- intent.callerRole match {
          case None => Consequence.success(base)
          case Some(role) if intent.context == AiGenericContextAccess.CallerLocal && intent.callerAllowed =>
            role.resolveC(home,
              AiModelFamilyProfile.Availability.Unknown).map(choice => base.copy(codex = Some(choice)))
          case _ => Consequence.operationIllegal("ai.task.invalid", "Codex role selection requires authorized caller-local work")
        }
        classification = if (diagnosticTarget.nonEmpty) None else intent._classified_work.orElse(
          AiWorkRouting._legacy(intent.kind, issuedClass.orElse(Some(base.executionClass))))
        exactmodel = if (intent._classified_work.nonEmpty) intent._exact_model else selected.apiModel.map(_.value)
        plan <- classification.fold(Consequence.success(Option.empty[AiWorkRouting.Plan]))(work =>
          profiles._work_route_c(work, exactmodel.filter(_ => intent.context == AiGenericContextAccess.SuppliedContent ||
            intent._classified_work.nonEmpty)).map(value => Some(value.copy(claudeAllowed = intent._claude_allowed))))
        eligible = selected.copy(codex = selected.codex.filter(choice =>
          plan.forall(AiWorkRouting._safe_caller(_, choice.model.value))))
        outcome <- _run_bounded_c(intent, encoder, eligible, binding, issuedClass, diagnosticTarget, sink, evaluator, plan,
          exactmodel, claude)
        typed <- _outcome_c(intent, eligible, outcome)
      } yield typed
    }.leftMap(_ ++ Consequence.operationIllegal("ai.task.dispatch", "Typed AI dispatch failed").conclusion)

  private def _optional_id_c[A <: ExternalId](value: Option[String])(build: String => A): Consequence[Option[A]] =
    value.fold(Consequence.success(Option.empty[A]))(wire => _external_id_c(wire)(build).map(Some(_)))

  private[runtime] def _receipt_c(value: Option[AiTaskReceipt]): Consequence[Option[Receipt]] = value match {
    case None => Consequence.success(None)
    case Some(value) => for {
      provider <- _optional_id_c(value.actualProvider)(ProviderId.apply)
      model <- _optional_id_c(value.actualModel)(ConcreteModelId.apply)
      request <- _optional_id_c(value.providerRequestId)(ProviderRequestId.apply)
      trace <- _optional_id_c(value.trace)(TraceId.apply)
      group <- _optional_id_c(value.modelGroup)(ModelGroupId.apply)
      allocation <- _optional_id_c(value.allocationProvenance)(AllocationEvidenceId.apply)
      external <- _optional_id_c(value.externalUsageProvenance)(ExternalUsageEvidenceId.apply)
      basis = value.reservationBasis.map {
        case "verified-daily-reservation" => ReservationBasis.DailyComplimentary
        case "verified-promotional-credit-reservation" => ReservationBasis.MonthlyComplimentary
        case "provider-prepaid-balance" => ReservationBasis.ProviderPrepaidBalance
        case other => ReservationBasis.Other(Reason(other))
      }
    } yield Some(Receipt(provider, model, request, trace, value.usage, basis, group,
      allocation, external, value.externalUsageTokens))
  }

  private def _outcome_c(intent: Intent, selected: ModelBinding, outcome: AiGenericTaskOutcome): Consequence[Outcome] = {
    def _invalid_ = Consequence.operationIllegal("ai.task.invalid", "Invalid typed AI outcome")
    def _caller_(reason: String, previous: Option[AiGenericApiDisposition]): Consequence[Decision] =
      selected.codex.filter(_ => intent.callerAllowed).fold(_invalid_)(choice =>
        Consequence.success(Decision.Caller(choice, Reason(reason), previous)))
    val decision: Consequence[Decision] = outcome.decision match {
      case AiGenericTaskDecision.CallerExecution(_, _, reason) => _caller_(reason, None)
      case AiGenericTaskDecision.CallerAfterApi(_, _, reason, previous, _) => _caller_(reason, Some(previous))
      case AiGenericTaskDecision.Unavailable(reason) => Consequence.success(Decision.Unavailable(Reason(reason)))
      case AiGenericTaskDecision.Indeterminate(reason, _) =>
        Consequence.success(Decision.NoUsableResult(AiGenericApiDisposition.Uncertain, Reason(reason)))
      case AiGenericTaskDecision.Unconfirmed(reason) =>
        Consequence.success(Decision.NoUsableResult(AiGenericApiDisposition.Uncertain, Reason(reason)))
      case AiGenericTaskDecision.NoUsableAnswer => Consequence.success(Decision.NoUsableAnswer)
      case AiGenericTaskDecision.NeedsAdditionalContext(record) => Consequence.success(Decision.NeedsAdditionalContext(record))
      case AiGenericTaskDecision.EvaluationFailed(reason) => Consequence.success(Decision.EvaluationFailed(Reason(reason)))
      case AiGenericTaskDecision.RoutePreparationFailed(reason) =>
        Consequence.success(Decision.RoutePreparationFailed(Reason(reason)))
      case AiGenericTaskDecision.ApiResult(AiTaskResult.Completed(_, attempt)) => attempt.dispatch match {
        case AiTaskDispatch.Completed(record, _) => Consequence.success(Decision.Completed(record))
        case _ => _invalid_
      }
      case AiGenericTaskDecision.ApiResult(result) =>
        val disposition = result match {
          case _: AiTaskResult.Failed => AiGenericApiDisposition.Failed
          case _: AiTaskResult.Uncertain => AiGenericApiDisposition.Uncertain
          case _ => AiGenericApiDisposition.Declined
        }
        Consequence.success(Decision.NoUsableResult(disposition,
          Reason(outcome.evidence.reason.getOrElse("Provider supplied no usable result"))))
      case _ => _invalid_
    }
    for {
      resolved <- decision
      receipts <- _receipt_c(outcome.evidence.receipt)
      attempts <- outcome.routeAttempts.foldLeft(Consequence.success(Vector.empty[RouteAttempt])) { (before, attempt) => for {
        previous <- before
        id <- _dispatch_id_c(attempt.attemptId)(AttemptId.apply)
        state <- attempt.outcome match {
          case "completed" => Consequence.success(AttemptState.Completed)
          case "declined" => Consequence.success(AttemptState.Declined)
          case "failed" => Consequence.success(AttemptState.Failed)
          case "uncertain" => Consequence.success(AttemptState.Uncertain)
          case _ => _invalid_
        }
        receipt <- _receipt_c(attempt.receipt)
        route = attempt.route match {
          case AiGenericRouteKind.LocalOllama => Route.Local
          case AiGenericRouteKind.VerifiedDaily => Route.OpenAiDaily
          case AiGenericRouteKind.VerifiedComplimentaryMonthly => Route.OpenAiMonthly
          case AiGenericRouteKind.ProviderPrepaidCredit => Route.OpenAiPrepaidCredit
          case AiGenericRouteKind.ClaudeCli => Route.ClaudeCli
        }
      } yield previous :+ RouteAttempt(id, route, state, attempt.reason.map(Reason.apply), attempt.elapsedMillis, receipt) }
      failures = outcome.routePreparationFailures.collect { case Consequence.Failure(conclusion) => conclusion }
    } yield Outcome(resolved, intent.requestId, attempts, receipts, failures, intent.routingPolicy, outcome)
  }

  private def _run_bounded_c(intent: Intent, encoder: Encoder, selected: ModelBinding,
      binding: Option[AiBoundedRecordBinding], issuedClass: Option[AiExecutionClass],
      diagnosticTarget: Option[AiDiagnosticTarget], sink: ProviderRouteLog.Sink, evaluator: Option[AiResultEvaluator],
      plan: Option[AiWorkRouting.Plan], exactmodel: Option[String], claude: Option[AiBoundedRecordBinding])
      (using ExecutionContext): Consequence[AiGenericTaskOutcome] = {
    val caller = selected.codex.filter(_ => intent.callerAllowed)
    val limits = intent.limits
    val bounded = AiGenericTaskRequest(intent.requestId.value, intent.workId.value, intent.resultContractId.value,
      intent.context, plan.fold(selected.executionClass)(_.classification.executionClass).id, intent.schema._to_wire_json.noSpaces,
      intent.capabilities.map(_.value), intent.tools.map(_.value), limits.maxLatency.toMillis, limits.costBudget.value,
      limits.outputLimit.value, limits.inputLimit.value, exactmodel,
      caller.map(_.model.value), caller.map(_.effort.id), caller.nonEmpty, intent.kind.map(_.wire))
    val materializer = new AiGenericTaskEncoder {
      def encode(request: AiGenericTaskRequest): Consequence[AiTaskPackage] =
        Consequence.run(encoder.encode(intent)).map(payload =>
          AiTaskPackage(intent.workId.value, intent.resultContractId.value, payload.wire))
          .map { input =>
            input._diagnostic_target = diagnosticTarget
            input
          }
    }
    val outcome = AiTaskRunner._run_generic_with_schema_c(bounded, materializer, binding, Some(intent.schema), intent.kind,
      sink = sink, prepaidExecutionClass = issuedClass, diagnosticTarget = diagnosticTarget, routingPolicy = intent.routingPolicy,
      evaluator = evaluator, workRouting = plan, claudeBinding = claude)
    outcome._work_routing = plan
    outcome.decision match {
      case AiGenericTaskDecision.EncodingFailed(failure) => failure.map(_ => outcome)
      case AiGenericTaskDecision.PreparationFailed(failure) => failure.map(_ => outcome)
      case _ => Consequence.success(outcome)
    }
  }
}
