package org.simplemodeling.textus.ai.provider.openai

import java.nio.charset.StandardCharsets
import java.time.{LocalDate, ZoneOffset}
import org.goldenport.Consequence
import org.goldenport.configuration.ResolvedConfiguration
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.datastore.ManagedComponentDataStore
import org.simplemodeling.textus.ai.runtime.*

/** Dispatch authority under operator-managed prepaid billing. Provider balances are not reserved locally. */
private[ai] final class OpenAiPrepaidCredit(
  connection: OpenAiRuntimeConfig,
  store: ManagedComponentDataStore,
  context: ExecutionContext
) extends AiTaskAllowanceAuthority {
  import OpenAiPrepaidCredit.*

  private val _organization = connection.organization.get
  private def _day: LocalDate = context.clock.instant().atZone(ZoneOffset.UTC).toLocalDate

  def assess(request: AiTaskRequest): Option[AiTaskCandidate] = Option.when(
    request.allowanceMode == AiTaskAllowanceMode.ProviderPrepaidCredit && !request.requiresVerifiedDaily &&
      request.budgetMicrounits == 0 && !request.allowPaidOverage && request.requiredTools.isEmpty &&
      request.requestedModel.forall(_ == connection.model) &&
      request.input.content.getBytes(StandardCharsets.UTF_8).length <= 524288
  )(AiTaskCandidate("openai", connection.model, Set("structured-record"), Set.empty, None, 1L, request, None))

  def outputLimit(request: AiTaskRequest): Int = if (AiProviderPing.isProbe(request)) AiProviderPing.outputTokens else 8192

  def checkC(day: LocalDate): Consequence[Boolean] =
    store.useC(context)(scoped => OpenAiTaskAllowanceLedger.prepaidExhaustedC(_organization, day)(using scoped))

  def recordExhaustionC(day: LocalDate): Consequence[Unit] =
    store.useC(context)(scoped => OpenAiTaskAllowanceLedger.recordPrepaidExhaustionC(_organization, day)(using scoped))

  def utcDay: LocalDate = _day

  override def reserve(request: AiTaskRequest, candidate: AiTaskCandidate,
      deadlineNanos: Long): Either[String, AiTaskAllowance] =
    Left("Provider prepaid credit does not support local allowance reservations")
}

private[ai] object OpenAiPrepaidCredit {
  val configurationKey = "textus.ai.bounded-task.openai-credit-mode"
  val mode = "prepaid-no-auto-recharge"
  val basis = "provider-prepaid-balance"
  val exhausted = "credit_balance_exhausted"
  val deferred = "prepaid-credit-exhausted-until-next-utc-day"

  def enabled(configuration: Option[ResolvedConfiguration]): Boolean =
    configuration.flatMap(OpenAiHostEvidenceVerifier.trustedHomeString(_, configurationKey)).contains(mode)

  def validConnection(config: OpenAiRuntimeConfig): Boolean =
    OpenAiBoundedRecordBinding.validConnection(config) && config.endpoint.toString == "https://api.openai.com" &&
      config.organization.exists(_.matches("org-[A-Za-z0-9_-]+")) &&
      config.project.exists(_.matches("proj_[A-Za-z0-9_-]+"))

  def binding(connection: OpenAiRuntimeConfig, store: ManagedComponentDataStore): AiBoundedRecordBinding =
    binding(connection, store, context => new OpenAiManagedTaskPost(connection, context))

  private[openai] def binding(connection: OpenAiRuntimeConfig, store: ManagedComponentDataStore,
      transport: ExecutionContext => AiTaskManagedPost): AiBoundedRecordBinding =
    new AiBoundedRecordBinding {
      val limits = AiBoundedRecordLimits(120000L, 0L, 65536)
      override def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using context: ExecutionContext)
          : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
        val authority = new OpenAiPrepaidCredit(connection, store, context)
        val post = transport(context)
        val candidates = authority.assess(request).filter(_ => post.isQualified).toVector
        Consequence.success(candidates -> new OpenAiBoundedTaskInvoker(authority, post, 1024 * 1024, Some(deadline)))
      }
    }
}
