package org.simplemodeling.textus.ai.runtime

import io.circe.Json
import org.goldenport.Consequence
import org.goldenport.cncf.context.ExecutionContext

/** A diagnostic uses the selected runtime route and the same inference and accounting as a task.
  * @since   Dec.  2, 2026
  * @version Dec.  2, 2026
  */
private[ai] object AiProviderPing {
  enum DailyPool(val identity: String, val limitTokens: Long) {
    case OneMillion extends DailyPool("openai-daily-group-1", 1000000L)
    case TenMillion extends DailyPool("openai-daily-group-2", 10000000L)
  }

  enum Target(val wire: String, val route: Option[AiGenericRouteKind], val dailyPool: Option[DailyPool] = None) {
    case Local extends Target("local", Some(AiGenericRouteKind.LocalOllama))
    case Daily extends Target("api-daily", Some(AiGenericRouteKind.VerifiedDaily))
    case DailyOneMillion extends Target("api-daily-1m", Some(AiGenericRouteKind.VerifiedDaily), Some(DailyPool.OneMillion))
    case DailyTenMillion extends Target("api-daily-10m", Some(AiGenericRouteKind.VerifiedDaily), Some(DailyPool.TenMillion))
    case Monthly extends Target("api-monthly", Some(AiGenericRouteKind.VerifiedComplimentaryMonthly))
    case PrepaidCredit extends Target("api-prepaid", Some(AiGenericRouteKind.ProviderPrepaidCredit))
    case Credit extends Target("api-credit", None)
    case FreeDailyOneMillionStatus extends Target("api-free-daily-1m-status", None, Some(DailyPool.OneMillion))
    case FreeDailyTenMillionStatus extends Target("api-free-daily-10m-status", None, Some(DailyPool.TenMillion))
    case FreeMonthlyStatus extends Target("api-free-monthly-status", None)
  }

  final case class Credit(remainingMicrounits: Long, requiredMicrounits: Long)
  final case class DailyStatus(day: String, externalTokens: Long, localTokens: Long,
    marginPercent: Int, remainingTokens: Long)
  final case class Routes(selected: () => Vector[AiGenericRoute],
    complimentaryCredit: ExecutionContext => Either[String, Credit],
    dailyAllowance: (DailyPool, ExecutionContext) => Either[String, DailyStatus])

  val outputTokens = 64
  private val _provenance = "textus-ai.provider-ping.v1"
  private val _prompt = """Return {"status":"pong"}."""
  private val _schema =
    """{"type":"object","properties":{"status":{"type":"string","enum":["pong"]}},"required":["status"],"additionalProperties":false}"""

  private def _target_provenance(target: Target): String =
    if (target.dailyPool.nonEmpty) s"${_provenance}:${target.wire}" else _provenance

  private def _probe_target(request: AiTaskRequest): Option[Target] =
    request.input._provider_ping.filter(target => target.route.nonEmpty &&
      request.input.provenance == _target_provenance(target) &&
      request.input.content == _prompt && request.outputSchema == _schema)

  def isProbe(request: AiTaskRequest): Boolean = _probe_target(request).nonEmpty

  def dailyPool(request: AiTaskRequest): Option[DailyPool] =
    _probe_target(request).flatMap(_.dailyPool)

  def run(target: Target, routes: Routes)(using context: ExecutionContext): Json =
    target.route match {
      case None => target.dailyPool match {
        case Some(pool) => _observe(target)(routes.dailyAllowance(pool, context)) { daily =>
          val status = if (daily.remainingTokens > 0) "available" else "exhausted"
          _result(target, status, None, None).mapObject(_.add("utcDay", Json.fromString(daily.day))
            .add("modelGroup", Json.fromString(pool.identity)).add("externalTokens", Json.fromLong(daily.externalTokens))
            .add("localTokens", Json.fromLong(daily.localTokens)).add("marginPercent", Json.fromInt(daily.marginPercent))
            .add("remainingTokens", Json.fromLong(daily.remainingTokens)))
        }
        case None if target == Target.FreeMonthlyStatus =>
          _observe(target)(routes.complimentaryCredit(context))(credit => _credit(target, credit))
        case None =>
          _observe(target)(routes.complimentaryCredit(context)) { credit =>
            _result(target, "partial", None, None).mapObject(_.add("complimentaryCredit", _credit_balance(credit)))
          }.mapObject(_.add("paidCreditStatus", Json.fromString("unavailable"))
            .add("paidCreditReason", Json.fromString("No verified paid credit balance source is configured")))
      }
      case Some(kind) => routes.selected().find(_.kind == kind) match {
        case None => _result(target, "unavailable", Some("The requested provider route is unavailable"), None)
        case Some(route) =>
          val id = summon[ExecutionContext].idGeneration.opaqueId("textus-ai.provider-ping")
          val request = AiGenericTaskRequest(id, id, id, AiGenericContextAccess.SuppliedContent,
            "simple-work", _schema, Set("structured-record"), Set.empty, 15000L, 0L, 128, 512,
            None, None, None, callerEligible = false, workKind = Some("review"))
          val encoder = new AiGenericTaskEncoder {
            def encode(request: AiGenericTaskRequest): Consequence[AiTaskPackage] = {
              val input = AiTaskPackage(request.id, _target_provenance(target), _prompt)
              input._provider_ping = Some(target)
              Consequence.success(input)
            }
          }
          val outcome = AiTaskRunner.probe(request, encoder, route)
          val attempt = outcome.routeAttempts.lastOption
          val elapsed = attempt.map(a => Json.fromLong(a.elapsedMillis)).getOrElse(Json.Null)
          val (status, reason) = outcome.decision match {
            case AiGenericTaskDecision.ApiResult(AiTaskResult.Completed(_, produced)) => produced.dispatch match {
              case AiTaskDispatch.Completed(_, receipt) if !target.dailyPool.forall(pool => receipt.modelGroup.contains(pool.identity)) =>
                "failed" -> Some("Provider receipt did not identify the requested daily pool")
              case AiTaskDispatch.Completed(record, _) if record.getString("status").contains("pong") =>
                "ok" -> None
              case _ => "failed" -> Some("Provider response did not contain pong")
            }
            case _ =>
              val reason = outcome.evidence.reason
              val exhausted = target == Target.PrepaidCredit && reason.exists(value =>
                value == org.simplemodeling.textus.ai.provider.openai.OpenAiPrepaidCredit.deferred ||
                  value.startsWith(org.simplemodeling.textus.ai.provider.openai.OpenAiPrepaidCredit.exhausted))
              (if (exhausted) "exhausted" else attempt.map(_.outcome).getOrElse("unavailable")) -> reason
          }
          _result(target, status, reason, outcome.evidence.receipt).mapObject(_.add("elapsedMillis", elapsed))
      }
    }

  private def _observe[A](target: Target)(read: => Either[String, A])(render: A => Json): Json =
    AiTaskDeadline.awaitClassified(AiTaskDeadline.after(System.nanoTime(), 15000L))(read) match {
      case Left(failure) => _result(target, "unavailable", Some("Allowance observation " + failure.kind), None)
      case Right(Left(reason)) => _result(target, "unavailable", Some(reason), None)
      case Right(Right(observed)) => render(observed)
    }

  private def _credit_balance(credit: Credit): Json = Json.obj(
    "remainingMicrounits" -> Json.fromLong(credit.remainingMicrounits),
    "requiredMicrounits" -> Json.fromLong(credit.requiredMicrounits))

  private def _credit(target: Target, credit: Credit): Json = {
    val status = if (credit.remainingMicrounits >= credit.requiredMicrounits) "available" else "exhausted"
    _result(target, status, None, None).deepMerge(_credit_balance(credit))
  }

  private def _result(target: Target, status: String, reason: Option[String], receipt: Option[AiTaskReceipt]): Json =
    Json.obj(
      "target" -> Json.fromString(target.wire),
      "status" -> Json.fromString(status),
      "reason" -> reason.map(Json.fromString).getOrElse(Json.Null),
      "provider" -> receipt.flatMap(_.actualProvider).map(Json.fromString).getOrElse(Json.Null),
      "model" -> receipt.flatMap(_.actualModel).map(Json.fromString).getOrElse(Json.Null),
      "modelGroup" -> receipt.flatMap(_.modelGroup).map(Json.fromString).getOrElse(Json.Null),
      "dailyLimitTokens" -> target.dailyPool.map(pool => Json.fromLong(pool.limitTokens)).getOrElse(Json.Null),
      "reservationBasis" -> receipt.flatMap(_.reservationBasis).map(Json.fromString).getOrElse(Json.Null)
    )
}
