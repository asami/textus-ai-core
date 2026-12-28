package org.simplemodeling.textus.ai.runtime

import io.circe.Json
import org.goldenport.protocol.Property
import org.goldenport.record.Record

/** In-process evaluation of a structurally valid generic provider result. */
trait AiResultEvaluator {
  def evaluate(answer: Record): AiResultEvaluation
}

object AiResultEvaluator {
  val capability = "textus-ai.generic-result-evaluation.v1"
  val propertyName = "textus-ai.generic-dispatch.result-evaluator"

  /** Build the property with JVM/CNCF-shared types across CAR class loaders. */
  def property(evaluator: AiResultEvaluator): Property = {
    val carrier: java.util.function.Function[Record, Json] = answer => evaluator.evaluate(answer) match {
      case AiResultEvaluation.Accepted => Json.obj("disposition" -> Json.fromString("accepted"))
      case AiResultEvaluation.NeedsAdditionalContext => Json.obj("disposition" -> Json.fromString("needs-additional-context"))
      case AiResultEvaluation.Rejected(reason) => Json.obj("disposition" -> Json.fromString("rejected"),
        "reason_id" -> Option(reason).fold(Json.Null)(Json.fromString))
    }
    Property(propertyName, carrier, None)
  }

  private[runtime] def _read_carrier(value: Any): Option[AiResultEvaluator] = value match {
    case evaluator: AiResultEvaluator => Some(evaluator)
    case carrier: java.util.function.Function[?, ?] =>
      val function = carrier.asInstanceOf[java.util.function.Function[Record, ?]]
      Some(answer => function.apply(answer) match {
        case result: Json =>
          val cursor = result.hcursor
          val fields = cursor.keys.map(_.toSet)
          (cursor.get[String]("disposition").toOption, fields) match {
            case (Some("accepted"), Some(keys)) if keys == Set("disposition") => AiResultEvaluation.Accepted
            case (Some("needs-additional-context"), Some(keys)) if keys == Set("disposition") =>
              AiResultEvaluation.NeedsAdditionalContext
            case (Some("rejected"), Some(keys)) if keys == Set("disposition", "reason_id") =>
              AiResultEvaluation.Rejected(cursor.get[String]("reason_id").getOrElse(""))
            case _ => AiResultEvaluation.Rejected("")
          }
        case _ => AiResultEvaluation.Rejected("")
      })
    case _ => None
  }
}

enum AiResultEvaluation {
  case Accepted
  case Rejected(reasonId: String)
  case NeedsAdditionalContext
}

private[ai] enum AiResultEvaluationObservation(val wire: String) {
  case Accepted extends AiResultEvaluationObservation("accepted")
  case Rejected(reasonId: String, answer: Record) extends AiResultEvaluationObservation("rejected")
  case NeedsAdditionalContext extends AiResultEvaluationObservation("needs-additional-context")
  case Failed(reasonId: String, cause: Option[String], answer: Record) extends AiResultEvaluationObservation("failed")
}

private[ai] final case class AiResultEvaluationEvidence(observation: AiResultEvaluationObservation, elapsedMillis: Long)
