package org.simplemodeling.textus.ai.runtime

import io.circe.Json
import io.circe.parser.parse
import org.goldenport.Consequence
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.spi.ai.runner.{AiRecordRequest, AiRecordResponse}
import org.goldenport.record.Record
import org.simplemodeling.textus.ai.provider.claude.ClaudeCodeStructuredExecution

/** Adapts the existing, admitted no-tools operation to a bounded route. */
private[runtime] object ClaudeWorkRoute {
  private val _limits = AiBoundedRecordLimits(180000L, 0L, 65536)
  private val _unknown = AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown)

  def binding(execute: AiRecordRequest => Consequence[AiRecordResponse]): AiBoundedRecordBinding =
    new AiBoundedRecordBinding {
      val limits = _limits
      def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
          : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] =
        request.input._work_routing.flatMap(plan => plan.claudeModel.zip(plan.claudeEffort)) match {
          case Some((model, effort)) =>
            val candidate = AiTaskCandidate("claude-code", model, Set("structured-record"), Set.empty,
              Some(1L), 1L, request, Some(0L))
            Consequence.success(Vector(candidate) -> new Invoker(execute, deadline, effort))
          case None => Consequence.operationIllegal("ai.task.claude-route", "No authorized Claude model was selected")
        }
    }

  private final class Invoker(execute: AiRecordRequest => Consequence[AiRecordResponse], deadline: AiTaskDeadline, effort: String)
      extends AiTaskInvoker {
    private var _program: Option[String] = None
    def preflight(request: AiTaskRequest, candidate: AiTaskCandidate): Either[String, AiTaskInvocationCapability] =
      _observe(execute, request, candidate.model, effort, "preflight", deadline.remainingMillis, None).flatMap { response =>
        _program = response.hcursor.get[String]("program").toOption
        if (response.hcursor.get[String]("disposition").contains("ready") && _program.nonEmpty)
          Right(AiTaskInvocationCapability(request, candidate, 524288, request.maxOutputCharacters, 0L,
            request.maxLatencyMillis, exactModel = true, singleAttempt = true, endToEndDeadline = true))
        else Left("claude-program-unavailable")
      }

    def invoke(request: AiTaskRequest, candidate: AiTaskCandidate): AiTaskDispatch =
      _observe(execute, request, candidate.model, effort, "execute", deadline.remainingMillis, _program) match {
        case Left(_) => AiTaskDispatch.Uncertain("claude-result-unconfirmed", _unknown)
        case Right(value) =>
          if (value.hcursor.get[String]("disposition").exists(Set("completed", "refused")))
            deadline.observeDispatchSelection(AiProviderDispatchObservation(candidate.model, Some(effort), None))
          _dispatch(request, candidate, value)
      }
  }

  private def _observe(execute: AiRecordRequest => Consequence[AiRecordResponse], request: AiTaskRequest,
      model: String, effort: String, operation: String, remaining: Long, program: Option[String]): Either[String, Json] = for {
    plan <- request.input._work_routing.toRight("claude-classification-unavailable")
    purpose <- plan.classification.purpose.toRight("claude-classification-unavailable")
    _ <- Either.cond(remaining > 0, (), "claude-deadline-expired")
    work = plan.classification
    classification = Json.obj("workKind" -> Json.fromString(work.kind.wire), "workPurpose" -> Json.fromString(purpose.wire),
      "executionClass" -> Json.fromString(work.executionClass.id), "independenceRequired" -> Json.fromBoolean(work.independenceRequired))
    response <- execute(AiRecordRequest(request.input.content, Record.data("schemaJson" -> request.outputSchema),
      metadata = Map("ai.task.contract" -> ClaudeCodeStructuredExecution.contract, "ai.task.operation" -> operation,
        "ai.task.expected_model" -> model, "ai.task.expected_effort" -> effort, "ai.task.maximum_wait_millis" -> remaining.toString,
        AiWorkRouting.metadataKey -> classification.noSpaces) ++ program.map("ai.task.expected_program" -> _)))
      .toOption.toRight("claude-operation-unavailable")
    observation <- response.record.getString("observationJson").flatMap(raw => parse(raw).toOption)
      .toRight("claude-observation-unavailable")
  } yield observation

  private def _dispatch(request: AiTaskRequest, candidate: AiTaskCandidate, observation: Json): AiTaskDispatch = {
    val cursor = observation.hcursor
    val actual = cursor.get[String]("model").toOption.filter(AiWorkRouting._matches_claude(candidate.model, _))
    val usage = cursor.get[Long]("totalTokens").toOption.orElse(for {
      input <- cursor.get[Long]("inputTokens").toOption
      output <- cursor.get[Long]("outputTokens").toOption
      total <- scala.util.Try(Math.addExact(input, output)).toOption
    } yield total).filter(_ >= 0)
    val receipt = AiTaskReceipt(actual.map(_ => "claude-code"), actual, None, None,
      usage.fold(AiTaskUsage.Unknown)(units => AiTaskUsage.Measured(units, None)))
    cursor.get[String]("disposition").toOption match {
      case Some("not-started") => AiTaskDispatch.Declined("claude-not-started", _unknown)
      case Some("completed") if actual.nonEmpty =>
        val output = for {
          json <- cursor.downField("output").focus
          if json.noSpaces.length <= request.maxOutputCharacters
          schema <- parse(request.outputSchema).toOption
          record <- TextusAiRecordProjection.project(json, schema).toOption
        } yield record
        output.fold[AiTaskDispatch](AiTaskDispatch.Failed("claude-output-contract", receipt))(
          record => AiTaskDispatch.Completed(record, receipt))
      case Some("refused") =>
        val reason = cursor.get[String]("reason").toOption.filter(
          Set("authentication", "usage-limit", "schema-mismatch", "invalid-response", "process-failed"))
        AiTaskDispatch.Failed(reason.fold("claude-provider-refused")(value => "claude-" + value), receipt)
      case Some("timed-out") => AiTaskDispatch.Uncertain(ProviderRouteEvent.ClaudeProcessTimeout.reason, _unknown)
      case _ => AiTaskDispatch.Uncertain("claude-result-unconfirmed", _unknown)
    }
  }
}
