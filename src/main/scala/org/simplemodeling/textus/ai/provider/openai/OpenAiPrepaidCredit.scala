package org.simplemodeling.textus.ai.provider.openai

import java.nio.charset.StandardCharsets
import java.time.{LocalDate, ZoneOffset}
import org.goldenport.Consequence
import org.goldenport.configuration.ResolvedConfiguration
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.datastore.ManagedComponentDataStore
import org.goldenport.cncf.spi.ai.runner.AiExecutionClass
import org.simplemodeling.textus.ai.runtime.*

/** Dispatch authority for operator-managed prepaid billing.
  *
  * @since   Dec.  6, 2026
  * @version Dec.  8, 2026
  */
private[ai] final class OpenAiPrepaidCredit(
  connection: OpenAiRuntimeConfig,
  store: ManagedComponentDataStore,
  context: ExecutionContext,
  val reasoningEffort: Option[String]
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
  private val _execution_key = "textus.ai.bounded-task.openai-prepaid.execution-classes"
  private val _connection_prefix = "textus.ai.bounded-task.openai-prepaid."
  private val _connection_fields = Vector("project", "api-key", "model")

  final case class Execution(model: String, effort: String)
  private def _default_execution(executionClass: AiExecutionClass, defaultModel: String): Execution =
    executionClass match {
      case AiExecutionClass.SimpleWork => Execution("gpt-6.1-terra", "low")
      case AiExecutionClass.SimpleThinking => Execution("gpt-6.1-terra", "medium")
      case AiExecutionClass.StandardWork => Execution(defaultModel, "medium")
      case AiExecutionClass.AdvancedThinking => Execution("gpt-6.2-sol", "high")
      case AiExecutionClass.DeepThinking => Execution("gpt-6-astra", "medium")
    }

  def executionsC(configuration: Option[ResolvedConfiguration]): Consequence[Map[AiExecutionClass, Execution]] = {
    val defaultModel = configuration.flatMap(config =>
      OpenAiHostEvidenceVerifier.trustedHomeString(config, _connection_prefix + "model")
        .orElse(OpenAiHostEvidenceVerifier.trustedHomeString(config, "textus.ai.openai.model")))
      .map(_.trim).filter(_.nonEmpty).getOrElse("gpt-6.2-sol")
    def read(key: String, accepts: String => Boolean, default: String): Consequence[String] =
      if (!configuration.exists(_.configuration.values.contains(key))) Consequence.success(default)
      else configuration.flatMap(OpenAiHostEvidenceVerifier.trustedHomeString(_, key)).filter(accepts)
        .fold(Consequence.configurationInvalid[String](s"Invalid trusted Home setting $key"))(Consequence.success)
    AiExecutionClass.values.foldLeft(Consequence.success(Map.empty[AiExecutionClass, Execution])) { (previous, executionClass) =>
      val key = s"$_execution_key.${executionClass.id}"
      val default = _default_execution(executionClass, defaultModel)
      for {
        values <- previous
        model <- read(s"$key.model", _.matches("gpt-[a-z0-9][a-z0-9.-]{0,78}"), default.model)
        effort <- read(s"$key.effort", Set("low", "medium", "high", "xhigh", "max"), default.effort)
        _ <- if (executionClass != AiExecutionClass.DeepThinking || model == "gpt-6-astra" && effort == "medium") Consequence.unit
          else Consequence.configurationInvalid(s"Invalid deep-thinking execution at $key")
      } yield values.updated(executionClass, Execution(model, effort))
    }
  }

  def enabled(configuration: Option[ResolvedConfiguration]): Boolean =
    _enabled(configuration, OpenAiHostEvidenceVerifier._home_path)

  private[openai] def _enabled(configuration: Option[ResolvedConfiguration],
      homeroot: Option[java.nio.file.Path]): Boolean =
    configuration.flatMap(OpenAiHostEvidenceVerifier._trusted_home_string(_, configurationKey, homeroot)).contains(mode)

  def connectionC(configuration: Option[ResolvedConfiguration], base: OpenAiRuntimeConfig,
      separate: Boolean = false): Consequence[OpenAiRuntimeConfig] =
    _connection_c(configuration, base, separate, OpenAiHostEvidenceVerifier._home_path)

  private[openai] def _connection_c(configuration: Option[ResolvedConfiguration], base: OpenAiRuntimeConfig,
      separate: Boolean, homeroot: Option[java.nio.file.Path]): Consequence[OpenAiRuntimeConfig] = {
    val overrides = configuration.filter(config =>
      _connection_fields.exists(field => config.configuration.values.contains(_connection_prefix + field)))
    val selected = overrides.fold(Option(base)) { config =>
      def _read_(field: String): Option[String] =
        OpenAiHostEvidenceVerifier._trusted_home_string(config, _connection_prefix + field, homeroot)
      for {
        project <- _read_("project")
        key <- OpenAiHostEvidenceVerifier._trusted_home_api_key(config, OpenAiHostEvidenceVerifier.ApiKey.Prepaid, homeroot)
        model <- _read_("model").filter(_.matches("gpt-[a-z0-9][a-z0-9.-]{0,78}"))
      } yield base.copy(project = Some(project), apiKey = key, model = model)
    }
    val valid = selected.filter(validConnection).filter(config =>
      !separate || (validConnection(base) && config.project != base.project && config.apiKey != base.apiKey))
    valid.fold(Consequence.configurationInvalid[OpenAiRuntimeConfig](
      if (separate)
        "Prepaid fallback requires an explicit daily project and a distinct prepaid project and API key, with a model, in the trusted Home configuration"
      else
        "Prepaid OpenAI requires a valid HTTPS connection and an explicit organization and project; a separate connection requires all three trusted Home settings (project, api-key and model)"
    ))(Consequence.success)
  }

  def validConnection(config: OpenAiRuntimeConfig): Boolean =
    OpenAiBoundedRecordBinding.validConnection(config) && config.endpoint.toString == "https://api.openai.com" &&
      config.organization.exists(_.matches("org-[A-Za-z0-9_-]+")) &&
      config.project.exists(_.matches("proj_[A-Za-z0-9_-]+"))

  def binding(connection: OpenAiRuntimeConfig, store: ManagedComponentDataStore): AiBoundedRecordBinding =
    binding(connection, store, Map.empty[AiExecutionClass, Execution])

  def binding(connection: OpenAiRuntimeConfig, store: ManagedComponentDataStore,
      executions: Map[AiExecutionClass, Execution]): AiBoundedRecordBinding =
    binding(connection, store, executions, (selected, context) => new OpenAiManagedTaskPost(selected, context),
      responsesTransport = Some(OpenAiManagedTaskPost.responses))

  private[ai] def _routed_binding(connection: OpenAiRuntimeConfig, store: ManagedComponentDataStore,
      executions: Map[AiExecutionClass, Execution]): AiBoundedRecordBinding =
    binding(connection, store, executions, (selected, context) => new OpenAiManagedTaskPost(selected, context),
      AiTaskDeadline.maxMillis, responsesTransport = Some(OpenAiManagedTaskPost.responses))

  private[openai] def binding(connection: OpenAiRuntimeConfig, store: ManagedComponentDataStore,
      transport: ExecutionContext => AiTaskManagedPost): AiBoundedRecordBinding =
    binding(connection, store, Map.empty, (_, context) => transport(context))

  private[openai] def binding(connection: OpenAiRuntimeConfig, store: ManagedComponentDataStore,
      executions: Map[AiExecutionClass, Execution], transport: (OpenAiRuntimeConfig, ExecutionContext) => AiTaskManagedPost,
      maxLatencyMillis: Long = 120000L,
      responsesTransport: Option[(OpenAiRuntimeConfig, ExecutionContext) => AiTaskManagedPost] = None)
      : AiBoundedRecordBinding =
    new AiBoundedRecordBinding {
      val limits = AiBoundedRecordLimits(maxLatencyMillis, 0L, 65536)
      override def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using context: ExecutionContext)
          : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
        val execution = if (AiProviderPing.isProbe(request)) None
          else request.input._work_routing.map(_.cell(AiWorkRouting.Destination.Prepaid)) match {
            case Some(AiWorkRouting.Cell.Disabled) =>
              return Consequence.success(Vector.empty[AiTaskCandidate] -> OpenAiBoundedRecordBinding.Unavailable)
            case Some(AiWorkRouting.Cell.Model(model, effort)) => Some(Execution(model, effort))
            case _ => AiExecutionClass.parse(request.reasoning).flatMap(level => executions.get(level).orElse(
              Option.when(level == AiExecutionClass.DeepThinking)(_default_execution(level, connection.model))))
          }
        val selected = execution.fold(connection)(value => connection.copy(model = value.model))
        if (!request.input._work_routing.forall(_.allowsOpenAi(request.allowanceMode, selected.model)))
          return Consequence.success(Vector.empty[AiTaskCandidate] -> OpenAiBoundedRecordBinding.Unavailable)
        val authority = new OpenAiPrepaidCredit(selected, store, context, execution.map(_.effort).filterNot(_ == "provider-default"))
        val post = if (OpenAiBoundedRequest.usesPrepaidResponses(request, selected.model))
          responsesTransport.getOrElse(transport)(selected, context)
        else transport(selected, context)
        val candidates = authority.assess(request).filter(_ => post.isQualified).toVector
        Consequence.success(candidates -> new OpenAiBoundedTaskInvoker(authority, post, 1024 * 1024, Some(deadline), context.clock))
      }
    }
}
