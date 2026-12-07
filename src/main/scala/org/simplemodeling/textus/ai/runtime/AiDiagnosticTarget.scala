package org.simplemodeling.textus.ai.runtime

/** Restricts a structured diagnostic to a subset of the effective routing plan. */
private[ai] enum AiDiagnosticTarget(
  val wire: String,
  val route: Option[AiGenericRouteKind],
  val dailyPool: Option[AiProviderPing.DailyPool] = None
) {
  case Normal extends AiDiagnosticTarget("normal", None)
  case Local extends AiDiagnosticTarget("local", Some(AiGenericRouteKind.LocalOllama))
  case DailyOneMillion extends AiDiagnosticTarget("api-daily-1m", Some(AiGenericRouteKind.VerifiedDaily),
    Some(AiProviderPing.DailyPool.OneMillion))
  case DailyTenMillion extends AiDiagnosticTarget("api-daily-10m", Some(AiGenericRouteKind.VerifiedDaily),
    Some(AiProviderPing.DailyPool.TenMillion))
  case Prepaid extends AiDiagnosticTarget("api-prepaid", Some(AiGenericRouteKind.ProviderPrepaidCredit))

  def allows(kind: AiGenericRouteKind): Boolean =
    route.fold(kind != AiGenericRouteKind.VerifiedComplimentaryMonthly)(_ == kind)
}
