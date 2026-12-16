package org.simplemodeling.textus.ai.runtime

import io.circe.{Codec, Json}
import io.circe.syntax.*
import org.goldenport.Consequence
import org.goldenport.cncf.spi.ai.runner.{AiRecordRequest, AiRecordResponse}
import org.goldenport.record.Record

/** Workflow-owned caller facts, written by Textus AI with no inference effect. */
private[runtime] object CodexCallerObservationProtocol {
  val contract = "textus-ai.codex-caller-observation.v1"
  private val _wire_key = "ai.task.codex-observation"

  final case class Selection(model: String, effort: String, source: String) derives Codec.AsObject
  final case class Launch(model: String, effort: String, executor: String) derives Codec.AsObject
  final case class Observation(session: String, opportunityId: String, continuation: String, event: String,
    selection: Selection, confirmedLaunch: Option[Launch]) derives Codec.AsObject {
    def json: Json = this.asJson.dropNullValues
  }

  private def _valid_label(value: String): Boolean =
    value.matches("[A-Za-z0-9/][A-Za-z0-9._:/@%+-]{0,511}") && !value.toLowerCase(java.util.Locale.ROOT).startsWith("sk-")

  private def _decode_c(request: AiRecordRequest): Consequence[Observation] = {
    val invalid: Consequence[Observation] = Consequence.operationIllegal("ai.task.invalid", "Invalid Codex caller observation")
    if (request.prompt.nonEmpty || request.properties.exists(_.name != ProviderRouteLog._directory_property) ||
        request.metadata.keySet != Set("ai.task.contract", _wire_key)) return invalid
    val decoded = for {
      json <- request.metadata.get(_wire_key).filter(_.length <= 4096).flatMap(io.circe.parser.parse(_).toOption)
      fields <- json.asObject
      if fields.keys.toSet.subsetOf(Set("session", "opportunityId", "continuation", "event", "selection", "confirmedLaunch"))
      if json.hcursor.downField("selection").focus.flatMap(_.asObject).exists(_.keys.toSet == Set("model", "effort", "source"))
      if json.hcursor.downField("confirmedLaunch").focus.forall(_.asObject.exists(_.keys.toSet == Set("model", "effort", "executor")))
      event <- json.as[Observation].toOption
      if Vector(event.session, event.opportunityId, event.continuation, event.selection.model, event.selection.effort).forall(_valid_label)
      if Set("textus-ai", "workflow-policy")(event.selection.source)
      if (event.event == "caller-selected" && event.confirmedLaunch.isEmpty) || event.event == "caller-result-admitted"
      if event.confirmedLaunch.forall(launch => launch.model == event.selection.model && launch.effort == event.selection.effort &&
        _valid_label(launch.executor))
    } yield event
    decoded.fold(invalid)(Consequence.success)
  }

  def runC(request: AiRecordRequest): Consequence[AiRecordResponse] =
    _decode_c(request).flatMap(ProviderRouteLog.select(request.properties).recordCallerC).map(_ =>
      AiRecordResponse(Record.empty, None, Map("ai.task.contract" -> contract, "ai.task.disposition" -> "recorded")))
}
