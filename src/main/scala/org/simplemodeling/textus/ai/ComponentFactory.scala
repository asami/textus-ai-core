package org.simplemodeling.textus.ai

import java.time.{Clock, Instant, ZoneOffset}
import scala.util.Try
import org.goldenport.Consequence
import org.goldenport.cncf.component.{Component, ComponentCreate, ComponentInit, ComponentOrigin}
import org.goldenport.cncf.admission.ScopedConcurrencyAdmission
import org.goldenport.cncf.config.{ComponentParameterDecoder, ComponentParameterKey, ComponentParameterPathLeaf, ComponentParameterPathParameters, ComponentParameterPathRoute, RuntimeConfig}
import org.goldenport.cncf.context.{ExecutionContext, GlobalRuntimeContext, ScopeContext, ScopeKind}
import org.goldenport.cncf.mcp.client.McpClientSocket
import org.goldenport.cncf.operationtool.OperationToolSocket
import org.goldenport.cncf.processexecution.{LocalProcessExecutionDriver, ProcessExecutionAdmission, ProcessExecutionDriver, ProcessExecutionGrant, ProcessExecutionPolicy, ProcessProgramDefinition}
import org.goldenport.cncf.spi.SpiSelection
import org.goldenport.cncf.spi.ai.runner.AiRunnerApplicationPurposeRegistrationSocketSet
import org.goldenport.cncf.subsystem.Subsystem
import org.goldenport.configuration.{Configuration, ConfigurationTrace, ConfigurationValue, ResolvedConfiguration}
import org.simplemodeling.textus.ai.provider.gemma.{GemmaConfig, GemmaRuntimeConfig, OllamaBoundedRecordBinding, OllamaPhase254Binding, OllamaManagedServiceBootstrap, OllamaManagedServiceConfig}
import org.simplemodeling.textus.ai.provider.codex.{CodexConfig, CodexExecutionBinding, CodexExecutionProfile, CodexReasoningLevel, CodexRuntimeConfig}
import org.simplemodeling.textus.ai.provider.claude.{ClaudeCodeConfig, ClaudeCodeExecutionBinding, ClaudeCodeExecutionProfile, ClaudeCodeRuntimeConfig, ClaudeCodeStructuredExecution}
import org.simplemodeling.textus.ai.provider.antigravity.{AntigravityConfig, AntigravityExecutionBinding, AntigravityExecutionProfile, AntigravityRuntimeConfig}
import org.simplemodeling.textus.ai.provider.anthropic.AnthropicConfig
import org.simplemodeling.textus.ai.provider.google.GoogleConfig
import org.simplemodeling.textus.ai.provider.openai.{OpenAiBoundedRecordBinding, OpenAiBoundedRequest, OpenAiConfig, OpenAiDailyEvidenceSource, OpenAiDailyLocalPolicy, OpenAiDailyMachineLedger, OpenAiGroupAllocationVerifier, OpenAiHostCreditEvidence, OpenAiHostEvidenceVerifier, OpenAiLedgerBackedAllowance, OpenAiPrepaidCredit, OpenAiRequestSizingVerifier, OpenAiCreditGrantVerifier, OpenAiRuntimeConfig, OpenAiTaskAllowanceAuthority}
import org.simplemodeling.textus.ai.runtime.{AiApplicationPurposeCatalog, AiBoundedRecordBinding, AiBoundedRecordLimits, AiPhase254RoutingConfig, AiGenericRoute, AiGenericRouteKind, AiTaskRequest, AiTaskCandidate, AiTaskInvoker, AiTaskInvocationCapability, AiTaskDispatch, AiTaskDeadline, AiTaskReceipt, AiTaskUsage, AiTaskPreDispatchExhaustion, AiConcurrencyAdmissionState, AiProfileConfig, AiRuntimeChatBinding, AiRuntimeGenerateBinding, AiRuntimeProfileCatalog, TextusAiRunnerProvider}
import org.simplemodeling.textus.ai.runtime.{AiProviderPing, AiRoutingTimeouts}
import org.simplemodeling.textus.airuntime.AiRuntimeComponent

/*
 * @since   Apr.  9, 2026
 *  version Jul. 26, 2026
 *  version Aug. 21, 2026
 *  version Nov. 23, 2026
 * @version Dec. 16, 2026
 * @author  ASAMI, Tomoharu
 */
class ComponentFactory extends AiRuntimeComponent.Factory:
  override def initializationParameterDeclarations: Vector[ComponentParameterKey[?]] =
    Vector(ComponentFactory.profileParameterKey)

  override def initializationParameterPathRoutes: Vector[ComponentParameterPathRoute] =
    Vector(ComponentFactory.executionClassParameterPathRoute)

  override protected def create_Component(
    params: ComponentCreate
  ): Component =
    new TextusAiRuntimeComponent()

  override protected def initialize_component_c(
    component: Component,
    params: ComponentInit
  ): Consequence[Component] =
    for {
      initializedcomponent <- super.initialize_component_c(component, params)
      runtime <- initializedcomponent match {
        case value: TextusAiRuntimeComponent => Consequence.success(value)
        case value => Consequence.componentInvalid(
          new IllegalStateException(
            s"Textus AI factory initialized an incompatible component: ${value.getClass.getName}"
          )
        )
      }
      profile <- params.initializationParameters.resolve(ComponentFactory.profileParameterKey)
      executionclassparameters <- params.initializationParameters.resolvePath(
        ComponentFactory.executionClassParameterPathRoute
      )
      bootstrapcontext = initializedcomponent.subsystem
      rawconfiguration = bootstrapcontext.map(_.configuration)
      profileconfiguration <- ComponentFactory._execution_class_configuration_c(
        rawconfiguration,
        executionclassparameters
      )
      profiles = new AiProfileConfig(profileconfiguration,
        AiApplicationPurposeCatalog.fromSocket(runtime._registration_socket_set), profile.value, rawconfiguration)
      gemma = ComponentFactory._gemma_runtime_config(rawconfiguration, profiles, bootstrapcontext)
      timeouts <- ComponentFactory._routing_timeouts_c(rawconfiguration)
      _ <- ComponentFactory._acquire_daily_evidence_c(runtime, rawconfiguration, profiles)
      _ <- ComponentFactory._install_host_credit_c(runtime, rawconfiguration, profiles)
      _ <- ComponentFactory._validate_bounded_routes_c(runtime, rawconfiguration, gemma, profiles)
      _ <- if (profiles.hiddenRoutingProfile.forall(_.allowsOpenAi) &&
          ComponentFactory._bounded_enabled(rawconfiguration, "openai") &&
          ((!OpenAiDailyLocalPolicy.disabled(rawconfiguration) &&
            ComponentFactory._bounded_declared(rawconfiguration, OpenAiDailyLocalPolicy.configurationKey)) ||
            runtime.port.get[OpenAiHostCreditEvidence].nonEmpty || OpenAiPrepaidCredit.enabled(rawconfiguration)))
        runtime._initialize_daily_ledger_c(rawconfiguration)
      else Consequence.unit
      configured = {
        val codex = rawconfiguration.flatMap { value =>
          CodexConfig.fromConfiguration(value, ComponentFactory._codex_execution_profiles(profiles))
        }
        val ollama = ComponentFactory._ollama_managed_service_config(rawconfiguration, profiles)
        val claude = rawconfiguration.flatMap { value =>
          ClaudeCodeConfig.fromConfiguration(value, ComponentFactory._claude_code_execution_profiles(profiles))
        }
        val antigravity = ComponentFactory._antigravity_runtime_config(
          rawconfiguration,
          ComponentFactory._antigravity_execution_profiles(profiles)
        )
        runtime._configure(codex, antigravity, claude, ollama, profiles,
          ClaudeCodeStructuredExecution.usesHomeExecutable(rawconfiguration))
        val configured = ComponentFactory._configure_runtime_spi(
          runtime,
          rawconfiguration,
          codex,
          runtime._registration_socket_set,
          profiles,
          runtime._concurrency_state_value,
          gemma,
          claude,
          bootstrapcontext,
          antigravity,
          timeouts
        )
        configured
      }
    } yield configured

  override protected def create_Core(
    params: ComponentCreate,
    comp: Component
  ): Component.Core =
    spec_create(
      AiRuntimeComponent.name,
      AiRuntimeComponent.componentId,
      Vector(
        AiRuntimeComponent.AggregateService,
        AiRuntimeComponent.ViewService,
        AiRuntimeComponent.EntityService,
        AiProviderPingService.definition
      )
    )

object ComponentFactory:
  private def _required_declaration[A](
    definition: String,
    declaration: Consequence[A]
  ): A =
    declaration match {
      case Consequence.Success(value) => value
      case Consequence.Failure(conclusion) =>
        throw new IllegalStateException(
          s"Invalid Textus AI $definition declaration: ${conclusion.display}"
        )
    }

  private[ai] val _execution_class_parameter_path_leaves: Vector[ComponentParameterPathLeaf[String]] =
    Vector(
      ComponentParameterPathLeaf.optionalString("provider"),
      ComponentParameterPathLeaf.optionalString("mode"),
      ComponentParameterPathLeaf.optionalString("engine"),
      ComponentParameterPathLeaf.optionalString("model"),
      ComponentParameterPathLeaf.optionalString("reasoning-level", Vector("reasoningLevel")),
      ComponentParameterPathLeaf.optionalString("tools", Vector("enabled-tools")),
      ComponentParameterPathLeaf.optionalString("mcp-server-set", Vector("mcpServerSet")),
      ComponentParameterPathLeaf.optionalString("operation-tool-set", Vector("operationToolSet")),
      ComponentParameterPathLeaf.optionalString("max-input-tokens"),
      ComponentParameterPathLeaf.optionalString("max-output-tokens"),
      ComponentParameterPathLeaf.optionalString("max-reasoning-tokens"),
      ComponentParameterPathLeaf.optionalString("max-cost-microunits"),
      ComponentParameterPathLeaf.optionalString("rate-schedule"),
      ComponentParameterPathLeaf.optionalString("timeout-seconds"),
      ComponentParameterPathLeaf.optionalString("record-retry-limit"),
      ComponentParameterPathLeaf.optionalString("max-concurrent"),
      ComponentParameterPathLeaf.optionalString("strategy-max-repairs"),
      ComponentParameterPathLeaf.optionalString("strategy-max-provider-attempts"),
      ComponentParameterPathLeaf.optionalString("fallback-provider"),
      ComponentParameterPathLeaf.optionalString("fallback-mode"),
      ComponentParameterPathLeaf.optionalString("fallback-engine"),
      ComponentParameterPathLeaf.optionalString("fallback-model"),
      ComponentParameterPathLeaf.optionalString("fallback-reasoning-level"),
      ComponentParameterPathLeaf.optionalString("fallback-rate-schedule")
    ).map(declaration => _required_declaration("execution-class leaf", declaration))

  val executionClassParameterPathRoute: ComponentParameterPathRoute =
    _required_declaration("execution-class route", ComponentParameterPathRoute.createC(
      prefix = "textus.ai.execution-classes",
      segmentName = "execution-class",
      leaves = _execution_class_parameter_path_leaves,
      prefixAliases = Vector(
        "textus.ai.executionClasses",
        "textus.runtime.ai.execution-classes",
        "cncf.ai.execution-classes",
        "cncf.runtime.ai.execution-classes"
      )
    ))

  val profileParameterKey: ComponentParameterKey[String] =
    ComponentParameterKey.optional(
      "textus.ai.profile",
      ComponentParameterDecoder { value =>
        ComponentParameterDecoder.string.decode(value).flatMap { name =>
          AiRuntimeProfileCatalog.profile(name) match {
            case Some(profile) => Consequence.success(profile.name)
            case None => Consequence.configurationInvalid(s"AI runtime profile is not supported: $name")
          }
        }
      }
    )

  private[ai] def _execution_class_configuration_c(
    rawconfiguration: Option[ResolvedConfiguration],
    parameters: ComponentParameterPathParameters
  ): Consequence[Option[ResolvedConfiguration]] = {
    val entries = for {
      segment <- parameters.segments
      leaf <- _execution_class_parameter_path_leaves
    } yield _execution_class_string_entry_c(parameters, segment, leaf)
    _sequence(entries).map { values =>
      val typed = values.flatten.toMap
      rawconfiguration match {
        case Some(raw) =>
          val retained = _flatten_configuration(raw.configuration).filterNot { case (key, _) =>
            _is_execution_class_key(key)
          }
          Some(ResolvedConfiguration(Configuration(retained ++ typed), ConfigurationTrace.empty))
        case None if typed.nonEmpty =>
          Some(ResolvedConfiguration(Configuration(typed), ConfigurationTrace.empty))
        case None =>
          None
      }
    }
  }

  private def _execution_class_string_entry_c(
    parameters: ComponentParameterPathParameters,
    segment: org.goldenport.cncf.config.ComponentParameterPathSegment,
    leaf: ComponentParameterPathLeaf[String]
  ): Consequence[Option[(String, ConfigurationValue)]] =
    parameters.resolve(segment, leaf).map(_.value.map { value =>
      s"${executionClassParameterPathRoute.prefix}.${segment.value}.${leaf.name}" ->
        ConfigurationValue.StringValue(value)
    })

  private def _flatten_configuration(
    configuration: Configuration
  ): Map[String, ConfigurationValue] = {
    def _nested_(prefix: Vector[String], values: Map[String, ConfigurationValue]): Vector[(String, ConfigurationValue)] =
      values.toVector.flatMap {
        case (name, ConfigurationValue.ObjectValue(children)) =>
          _nested_(prefix :+ name, children)
        case (name, value) =>
          Vector((prefix :+ name).mkString(".") -> value)
      }

    val nested = _nested_(Vector.empty, configuration.values).toMap
    val direct = configuration.values.collect {
      case (name, value) if !value.isInstanceOf[ConfigurationValue.ObjectValue] =>
        name -> value
    }
    nested ++ direct
  }

  private def _is_execution_class_key(key: String): Boolean =
    (executionClassParameterPathRoute.prefix +: executionClassParameterPathRoute.prefixAliases)
      .exists(prefix => key == prefix || key.startsWith(s"$prefix."))

  private def _sequence[A](
    consequences: Vector[Consequence[A]]
  ): Consequence[Vector[A]] =
    consequences.foldLeft(Consequence.success(Vector.empty[A])) { (acc, consequence) =>
      acc.flatMap(values => consequence.map(values :+ _))
    }

  def create(componentCreate: ComponentCreate): Seq[Component] =
    new ComponentFactory().create(componentCreate).participants

  def createStandalone(): Component = {
    val subsystem = new Subsystem(
      name = "textus-ai-runtime-standalone",
      configuration = ResolvedConfiguration(Configuration.empty, ConfigurationTrace.empty)
    )
    val bundle = new ComponentFactory().create(ComponentCreate(subsystem, ComponentOrigin.Main))
    bundle.primary
  }

  private[ai] def _configure_runtime_spi(
    component: Component,
    configuration: Option[ResolvedConfiguration],
    codexconfig: Option[CodexRuntimeConfig],
    registrations: AiRunnerApplicationPurposeRegistrationSocketSet,
    profiles: AiProfileConfig,
    concurrencystate: AiConcurrencyAdmissionState,
    gemmaconfig: GemmaRuntimeConfig,
    claudeconfig: Option[ClaudeCodeRuntimeConfig],
    subsystem: Option[Subsystem]
  ): Component =
    _configure_runtime_spi(
      component,
      configuration,
      codexconfig,
      registrations,
      profiles,
      concurrencystate,
      gemmaconfig,
      claudeconfig,
      subsystem,
      None,
      _routing_timeouts_c(configuration).TAKE
    )

  private[ai] def _configure_runtime_spi(
    component: Component,
    configuration: Option[ResolvedConfiguration],
    codexconfig: Option[CodexRuntimeConfig],
    registrations: AiRunnerApplicationPurposeRegistrationSocketSet,
    profiles: AiProfileConfig,
    concurrencystate: AiConcurrencyAdmissionState,
    gemmaconfig: GemmaRuntimeConfig,
    claudeconfig: Option[ClaudeCodeRuntimeConfig],
    subsystem: Option[Subsystem],
    antigravityconfig: Option[AntigravityRuntimeConfig],
    timeouts: AiRoutingTimeouts
  ): Component =
    val openaiallowed = !profiles.hiddenRoutingProfile.contains(AiPhase254RoutingConfig.HiddenProfile.AirLocalClaude)
    val openai = configuration.filter(_ => openaiallowed).flatMap(OpenAiConfig.fromConfiguration)
    val anthropic = configuration.flatMap(AnthropicConfig.fromConfiguration)
    val google = configuration.flatMap(GoogleConfig.fromConfiguration)
    val codex = codexconfig.orElse(configuration.flatMap { value =>
      CodexConfig.fromConfiguration(value, _codex_execution_profiles(profiles))
    })
    val defaultselection = profiles.defaultSelectionC.toOption.getOrElse(
      SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama"))
    )
    val withgenerate = AiRuntimeGenerateBinding.register(
      component,
      Some(gemmaconfig),
      openai,
      google,
      codex,
      claudeconfig,
      anthropic,
      antigravityconfig
    )
    val withchat = AiRuntimeChatBinding.register(
      withgenerate,
      Some(gemmaconfig),
      openai,
      google,
      codex,
      claudeconfig,
      anthropic,
      antigravityconfig
    )
    val runnerprovider = new TextusAiRunnerProvider(
      withchat,
      defaultselection,
      profiles,
      concurrencystate,
      subsystem,
      configuration
    )
    val mcpclientport = _mcp_client_port_c(profiles) match {
      case Consequence.Success(port) => port
      case Consequence.Failure(conclusion) =>
        throw conclusion.getException.getOrElse(new IllegalArgumentException(conclusion.display))
    }
    val operationtoolport = _operation_tool_port_c(profiles) match {
      case Consequence.Success(port) => port
      case Consequence.Failure(conclusion) =>
        throw conclusion.getException.getOrElse(new IllegalArgumentException(conclusion.display))
    }
    withchat.withPort(
      Component.Port
        .of(
          runnerprovider
        )
      .orElse(mcpclientport)
      .orElse(operationtoolport)
      .orElse(Component.Port.input(registrations))
      .orElse(withchat.port)
      .orElse(configuration.filter(_ => openaiallowed).flatMap(value => OpenAiHostEvidenceVerifier.fromConfiguration(value,
        () => _component_clock(withchat).instant()))
        .map(Component.Port.input(_)).getOrElse(Component.Port.empty))
      .orElse(_bounded_record_port(withchat, configuration, gemmaconfig, profiles, timeouts))
    )

  private val _openai_groups_key = "textus.ai.bounded-task.openai-groups"
  private val _openai_allocation_key = "textus.ai.bounded-task.openai-allocation"
  private val _openai_margin_key = "textus.ai.bounded-task.openai-daily-margin-percent"
  private val _openai_machine_share_key = "textus.ai.bounded-task.openai-daily-machine-share-percent"
  private val _provider_routing_key = "textus.ai.bounded-task.provider-routing"
  private val _legacy_routing_key = "textus.ai.bounded-task.phase-25.4-routing"
  private val _ollama_think_key = "textus.ai.bounded-task.local-ollama-think"

  private def _explicit_routing_key(configuration: Option[ResolvedConfiguration]): Option[String] =
    Vector(_provider_routing_key, _legacy_routing_key).find(_bounded_declared(configuration, _))

  private def _bounded_setting(configuration: Option[ResolvedConfiguration], key: String): Option[String] =
    configuration.flatMap(RuntimeConfig.getString(_, key))

  private def _bounded_enabled(configuration: Option[ResolvedConfiguration], provider: String): Boolean =
    _bounded_setting(configuration, s"textus.ai.bounded-task.$provider").contains("true")

  private def _bounded_declared(configuration: Option[ResolvedConfiguration], key: String): Boolean = {
    def _declared_(values: Map[String, ConfigurationValue], path: List[String]): Boolean =
      values.contains(path.mkString(".")) || values.exists {
        case (name, ConfigurationValue.ObjectValue(children)) =>
          val prefix = name.split("\\.").toList
          path.startsWith(prefix) && path.size > prefix.size && _declared_(children, path.drop(prefix.size))
        case _ => false
      }
    _bounded_setting(configuration, key).isDefined ||
      configuration.exists(config => _declared_(config.configuration.values, key.split("\\.").toList))
  }

  private def _ollama_thinking_level(configuration: Option[ResolvedConfiguration]): Option[String] =
    _bounded_setting(configuration, _ollama_think_key).filter(AiPhase254RoutingConfig.ossThinkingLevels.contains)

  private def _bounded_routing(configuration: Option[ResolvedConfiguration], profiles: AiProfileConfig):
      Option[AiPhase254RoutingConfig.Value] = {
    val routing = profiles.hiddenRoutingProfile match {
      case Some(profile) => profile.routing
      case None => _explicit_routing_key(configuration).flatMap(_bounded_setting(configuration, _))
        .flatMap(AiPhase254RoutingConfig.parse)
    }
    val level = _ollama_thinking_level(configuration)
    routing.map(value => level.fold(value)(value.withOssThinkingLevel))
  }

  private def _routing_timeouts_c(configuration: Option[ResolvedConfiguration]): Consequence[AiRoutingTimeouts] =
    AiRoutingTimeouts.readC(_bounded_setting(configuration, _), _bounded_declared(configuration, _))

  private def _managed_http_timeout(configuration: Option[ResolvedConfiguration]): Option[Long] = for {
    raw <- _bounded_setting(configuration, "textus.subsystem.http-execution.plan")
    json <- io.circe.parser.parse(raw).toOption
    if json.hcursor.get[String]("schema").contains("cncf.runtime-http-execution.v1")
    limits = json.hcursor.downField("limits")
    connect <- limits.get[Int]("connectTimeoutMillis").toOption.filter(_ > 0)
    read <- limits.get[Int]("readTimeoutMillis").toOption.filter(_ > 0)
  } yield math.min(connect, read).toLong

  private def _daily_group_mode(configuration: Option[ResolvedConfiguration]): Boolean =
    !OpenAiDailyLocalPolicy.disabled(configuration) && (_bounded_declared(configuration, _openai_groups_key) ||
      _bounded_declared(configuration, OpenAiDailyEvidenceSource.configurationKey) ||
      _bounded_declared(configuration, OpenAiDailyLocalPolicy.configurationKey) ||
      (!_bounded_declared(configuration, _openai_allocation_key) &&
        _bounded_declared(configuration, OpenAiHostEvidenceVerifier.configurationKey)))

  private def _component_clock(component: Component): Clock = {
    def _find_(scope: ScopeContext): Option[Clock] = scope match {
      case global: GlobalRuntimeContext => Some(global.executionProfileRuntime.runtimeClock.clock)
      case value => value.parent.flatMap(_find_)
    }
    component.subsystem.flatMap(value => Try(value.globalRuntimeContext).toOption)
      .map(_.executionProfileRuntime.runtimeClock.clock)
      .orElse(_find_(component.scopeContext))
      .getOrElse(RuntimeConfig.DEFAULT_EXECUTION_CLOCK.clock)
  }

  private def _host_evidence(component: Component, configuration: Option[ResolvedConfiguration],
      clock: () => Instant): Option[OpenAiHostEvidenceVerifier] =
    component.port.get[OpenAiHostEvidenceVerifier].orElse(configuration.flatMap(value =>
      OpenAiHostEvidenceVerifier.fromConfiguration(value, clock)))

  private def _local_daily_policy(configuration: Option[ResolvedConfiguration]): Option[OpenAiDailyLocalPolicy.Policy] =
    configuration.flatMap(OpenAiHostEvidenceVerifier.trustedHomeRecord(_, OpenAiDailyLocalPolicy.configurationKey))
      .flatMap(OpenAiDailyLocalPolicy.parse)

  private def _install_host_credit_c(component: Component, configuration: Option[ResolvedConfiguration],
      profiles: AiProfileConfig): Consequence[Unit] = {
    val key = OpenAiHostCreditEvidence.configurationKey
    if (!profiles.hiddenRoutingProfile.forall(_.allowsOpenAi) || !_bounded_enabled(configuration, "openai") ||
        !_bounded_declared(configuration, key)) Consequence.unit
    else {
      val selected = for {
        host <- configuration.flatMap(OpenAiHostCreditEvidence.fromConfiguration)
        connection <- configuration.flatMap(OpenAiConfig.fromConfiguration)
        raw <- _bounded_setting(configuration, _openai_allocation_key)
        allocation <- OpenAiLedgerBackedAllowance.parseComplimentaryCredit(raw, connection).filter(host.matches)
        if allocation.sizing.nonEmpty && allocation.daily.isEmpty && allocation.dailyIneligible.isEmpty
        if component.port.get[OpenAiCreditGrantVerifier].isEmpty
      } yield host
      val missing = if (OpenAiPrepaidCredit.enabled(configuration)) Consequence.unit
        else Consequence.configurationInvalid[Unit](
          s"Invalid $key: expected trusted Home evidence matching the selected complimentary-only allocation, with sizing and one verifier")
      selected.fold(missing) { host =>
        val clock = _component_clock(component)
        component.withPort(component.port.orElse(Component.Port.input(host, host.verifier(() => clock.instant()))))
        Consequence.unit
      }
    }
  }

  private def _acquire_daily_evidence_c(component: Component, configuration: Option[ResolvedConfiguration],
      profiles: AiProfileConfig): Consequence[Unit] = {
    val key = OpenAiDailyEvidenceSource.configurationKey
    if (!profiles.hiddenRoutingProfile.forall(_.allowsOpenAi) || !_bounded_enabled(configuration, "openai") ||
        OpenAiDailyLocalPolicy.disabled(configuration) ||
        _bounded_declared(configuration, OpenAiDailyLocalPolicy.configurationKey) ||
        !_bounded_declared(configuration, key)) Consequence.unit
    else for {
      source <- configuration.flatMap(OpenAiHostEvidenceVerifier.trustedHomeRecord(_, key))
        .flatMap(OpenAiDailyEvidenceSource.parse).fold(Consequence.configurationInvalid[OpenAiDailyEvidenceSource.Source](
          s"Invalid $key for enabled OpenAI; configure the trusted endpoint and signing key in the home file"))(Consequence.success)
      connection <- configuration.flatMap(OpenAiConfig.fromConfiguration)
        .filter(value => OpenAiBoundedRecordBinding.validConnection(value) && value.organization.nonEmpty && value.project.nonEmpty)
        .fold(Consequence.configurationInvalid[OpenAiRuntimeConfig](
          s"Enabled $key requires the configured OpenAI organization and project"))(Consequence.success)
      clock = _component_clock(component)
      local = _host_evidence(component, configuration, () => clock.instant())
      verifier = component.port.get[OpenAiGroupAllocationVerifier].orElse(local)
      configured = verifier.flatMap(_effective_daily_groups(configuration, connection, local, _, clock.instant()))
      _ <- if (configured.nonEmpty) Consequence.unit
        else OpenAiDailyEvidenceSource.acquire(source, connection, component, clock).map { evidence =>
          component.withPort(component.port.orElse(Component.Port.input(evidence)))
          ()
        }
    } yield ()
  }

  private def _empty_daily_groups(raw: String): Boolean =
    io.circe.parser.parse(raw).toOption.flatMap(_.asArray).exists(_.isEmpty)

  private def _effective_daily_groups(configuration: Option[ResolvedConfiguration], connection: OpenAiRuntimeConfig,
      hostevidence: Option[OpenAiHostEvidenceVerifier], verifier: OpenAiGroupAllocationVerifier,
      now: Instant): Option[Vector[OpenAiLedgerBackedAllowance.Group]] = {
    import OpenAiLedgerBackedAllowance.*
    val raw = _bounded_setting(configuration, _openai_groups_key)
    val declared = raw.flatMap(parseGroupDeclarations(_, connection))
    val selected = declared.filter(_.forall(_.allocation.daily.exists(dailyIsCurrent(_, now)))).orElse {
      if (declared.nonEmpty || raw.exists(_empty_daily_groups) ||
          !_bounded_declared(configuration, _openai_groups_key))
        hostevidence.flatMap(_.refreshDailyGroups(connection, now))
      else None
    }
    selected.filter(groupsAreCurrent(_, verifier, now))
  }

  private def _validate_bounded_routes_c(component: Component, configuration: Option[ResolvedConfiguration],
    gemma: GemmaRuntimeConfig, profiles: AiProfileConfig): Consequence[Unit] = {
    val hidden = profiles.hiddenRoutingProfile
    val routing = _bounded_routing(configuration, profiles)
    val validateopenai = !hidden.contains(AiPhase254RoutingConfig.HiddenProfile.AirLocalClaude)
    val prepaid = validateopenai && OpenAiPrepaidCredit.enabled(configuration)
    val api = hidden.forall(_.allowsOpenAi) && _bounded_enabled(configuration, "openai")
    val local = _bounded_enabled(configuration, "local-ollama") &&
      hidden.forall(_ => routing.forall(_.localModels.nonEmpty))
    if (validateopenai && _bounded_declared(configuration, OpenAiPrepaidCredit.configurationKey) && !prepaid)
      Consequence.configurationInvalid(s"${OpenAiPrepaidCredit.configurationKey} requires the trusted Home value ${OpenAiPrepaidCredit.mode}")
    else if (prepaid && (!api || routing.isEmpty))
      Consequence.configurationInvalid(s"${OpenAiPrepaidCredit.configurationKey} requires an OpenAI routing profile")
    else if (_bounded_declared(configuration, _ollama_think_key) && _ollama_thinking_level(configuration).isEmpty)
      Consequence.configurationInvalid(
        s"$_ollama_think_key must be one of: ${AiPhase254RoutingConfig.ossThinkingLevels.mkString(", ")}")
    else if ((api || local) && (hidden.nonEmpty || _explicit_routing_key(configuration).nonEmpty) && routing.isEmpty)
      Consequence.configurationInvalid("Enabled AI provider requires a valid bounded task routing profile")
    else if (local && !OllamaBoundedRecordBinding.isNativeLoopback(gemma))
      Consequence.configurationInvalid(
        "Enabled local LLM requires native Ollama, a loopback textus.ai.gemma.endpoint, and a model")
    else if (!api) Consequence.unit
    else {
      val dailyDisabled = OpenAiDailyLocalPolicy.disabled(configuration)
      val groupdeclared = !dailyDisabled && _bounded_declared(configuration, _openai_groups_key)
      val prepaidOnly = prepaid && dailyDisabled
      val allocationdeclared = !prepaidOnly && _bounded_declared(configuration, _openai_allocation_key)
      val groupmode = _daily_group_mode(configuration)
      val localmode = !dailyDisabled && _bounded_declared(configuration, OpenAiDailyLocalPolicy.configurationKey)
      val clock = _component_clock(component)
      val hostevidence = _host_evidence(component, configuration, () => clock.instant())
      val groupverifier = component.port.get[OpenAiGroupAllocationVerifier].orElse(hostevidence)
      val hassizingverifier = component.port.get[OpenAiRequestSizingVerifier].nonEmpty || hostevidence.nonEmpty
      val injected = component.port.get[OpenAiTaskAllowanceAuthority].exists(authority =>
        OpenAiBoundedRecordBinding.validConnection(authority.connection))
      if (injected && !prepaid && !groupdeclared && !allocationdeclared && !localmode) Consequence.unit
      else for {
        connection <- configuration.flatMap(OpenAiConfig.fromConfiguration)
          .filter(OpenAiBoundedRecordBinding.validConnection).map(Consequence.success)
          .getOrElse(Consequence.configurationInvalid(
            if (prepaid) "Enabled prepaid OpenAI requires a trusted Home textus.ai.openai.api-key, textus.ai.openai.model and a valid HTTPS endpoint"
            else "Enabled OpenAI requires textus.ai.openai.api-key, textus.ai.openai.model and a valid HTTPS endpoint"))
        _ <- if (prepaid) OpenAiPrepaidCredit.connectionC(configuration, connection, separate = groupmode)
          .flatMap(_ => OpenAiPrepaidCredit.executionsC(configuration)).map(_ => ())
          else Consequence.unit
        _ <- if (groupdeclared || allocationdeclared || hostevidence.nonEmpty || localmode || prepaid) Consequence.unit
          else Consequence.configurationInvalid(
            s"Enabled OpenAI requires $_openai_groups_key or $_openai_allocation_key")
        _ <- if (prepaidOnly || OpenAiLedgerBackedAllowance.dailyMarginPercent(_bounded_setting(configuration, _openai_margin_key)).nonEmpty)
          Consequence.unit else Consequence.configurationInvalid(s"$_openai_margin_key must be an integer from 1 to 99")
        localpolicy = _local_daily_policy(configuration)
        _ <- if (!localmode || localpolicy.nonEmpty) Consequence.unit
          else Consequence.configurationInvalid(s"Invalid ${OpenAiDailyLocalPolicy.configurationKey} for enabled OpenAI")
        share <- OpenAiDailyLocalPolicy.machineShare(configuration, localpolicy).fold(
          Consequence.configurationInvalid[Int](s"$_openai_machine_share_key must be an integer from 0 to 100; assigned mode requires an explicit trusted Home value and machine shares require a shared local-policy store"))(Consequence.success)
        _ <- if (localmode || !groupdeclared || _bounded_setting(configuration, _openai_groups_key).exists(raw =>
          _empty_daily_groups(raw) || OpenAiLedgerBackedAllowance.parseGroupDeclarations(raw, connection).nonEmpty)) Consequence.unit
          else Consequence.configurationInvalid(s"Invalid $_openai_groups_key for enabled OpenAI")
        _ <- if (localmode || !groupmode || groupverifier.nonEmpty)
          Consequence.unit else Consequence.configurationInvalid(
            s"Enabled OpenAI daily groups require trusted ${OpenAiHostEvidenceVerifier.configurationKey} or a registered group verifier")
        now = clock.instant()
        day = now.atZone(ZoneOffset.UTC).toLocalDate
        localevidence = localpolicy.flatMap(_.evidence(connection, share, now, () => clock.instant()))
        groups = if (localmode) localevidence.flatMap(_.refreshDailyGroups(connection, now))
          else groupverifier.flatMap(_effective_daily_groups(configuration, connection, hostevidence, _, now))
        _ <- if (!groupmode || localmode || groups.nonEmpty) Consequence.unit
          else Consequence.configurationInvalid(s"Invalid $_openai_groups_key for enabled OpenAI: daily setup for $day UTC could not be refreshed from verified evidence")
        _ <- if (!groupmode || (localmode && groups.isEmpty) || groups.exists(_.exists { group =>
          val allocation = group.allocation
          (OpenAiBoundedRequest.supportsCountedReview(allocation.model) && allocation.reviewOutputLimit.nonEmpty) ||
            (allocation.sizing.nonEmpty && (hassizingverifier || localevidence.nonEmpty))
        })) Consequence.unit else Consequence.configurationInvalid(
          "Enabled OpenAI daily groups require a counted review route or declared sizing with a trusted sizing verifier")
        allocation = _bounded_setting(configuration, _openai_allocation_key).flatMap(raw =>
          OpenAiLedgerBackedAllowance.parse(raw, connection).orElse(
            routing.flatMap(_ => OpenAiLedgerBackedAllowance.parseComplimentaryCredit(raw, connection))))
        _ <- if (!allocationdeclared || allocation.nonEmpty)
          Consequence.unit else Consequence.configurationInvalid(s"Invalid $_openai_allocation_key for enabled OpenAI")
        _ <- if (prepaid && !dailyDisabled && !groupmode && allocation.exists(_.daily.nonEmpty))
          Consequence.configurationInvalid(
            "Prepaid fallback requires verified daily groups; set the Home daily share to zero for prepaid-only routing")
          else Consequence.unit
        _ <- if (groupmode || injected || prepaid ||
          (allocation.exists(_.sizing.nonEmpty) && (hassizingverifier || localevidence.nonEmpty))) Consequence.unit
          else Consequence.configurationInvalid(
            s"Enabled OpenAI allocation requires sizing in $_openai_allocation_key and a trusted sizing verifier")
        _ <- if (groupmode || injected || prepaid || allocation.exists(_.daily.nonEmpty) ||
          component.port.get[OpenAiCreditGrantVerifier].nonEmpty) Consequence.unit
          else Consequence.configurationInvalid("Enabled OpenAI credit-only allocation requires a registered credit verifier")
        _ <- if (dailyDisabled || allocation.flatMap(_.daily).forall(OpenAiLedgerBackedAllowance.dailyIsCurrent(_, now))) Consequence.unit
          else Consequence.configurationInvalid(s"Enabled OpenAI daily setup for $day UTC is missing or expired: $_openai_allocation_key")
      } yield ()
    }
  }

  private def _bounded_record_port(
    component: Component,
    configuration: Option[ResolvedConfiguration],
    gemma: GemmaRuntimeConfig,
    profiles: AiProfileConfig,
    timeouts: AiRoutingTimeouts
  ): Component.Port = {
    val hidden = profiles.hiddenRoutingProfile
    val cloudallowed = hidden.forall(_.allowsOpenAi)
    val parsed = _bounded_routing(configuration, profiles)
    val openaitimeout = configuration.flatMap(OpenAiConfig._explicit_timeout)
    val bindinglimit = if (parsed.nonEmpty) AiTaskDeadline.maxMillis else 120000L
    val openailimits = AiBoundedRecordLimits(bindinglimit, 0L, 65536)
    val httplimits = _managed_http_timeout(configuration).toVector.map("managed-http" -> _)
    val apilimits = httplimits ++ openaitimeout.filter(_ > 0).map(seconds =>
      "openai-transport" -> (math.min(seconds, AiTaskDeadline.maxMillis / 1000L) * 1000L))
    def _openai_connection_(settings: ResolvedConfiguration): Option[OpenAiRuntimeConfig] =
      OpenAiConfig.fromConfiguration(settings).map { config =>
        if (parsed.nonEmpty && openaitimeout.isEmpty) config.copy(timeoutSeconds = AiTaskDeadline.maxMillis / 1000L)
        else config
      }
    val ollama = Option.when(_bounded_enabled(configuration, "local-ollama") && OllamaBoundedRecordBinding.isNativeLoopback(gemma))(
      new OllamaBoundedRecordBinding(gemma))
    val allocation = for {
      config <- configuration.flatMap(_openai_connection_)
      raw <- _bounded_setting(configuration, _openai_allocation_key)
      evidence <- OpenAiLedgerBackedAllowance.parse(raw, config)
      margin <- OpenAiLedgerBackedAllowance.dailyMarginPercent(
        _bounded_setting(configuration, _openai_margin_key))
    } yield (config, evidence, margin)
    val groupmode = _daily_group_mode(configuration)
    val localpolicy = _local_daily_policy(configuration)
    val dailystore = component.port.get[OpenAiDailyMachineLedger].map(_.store)
    val machineshare = OpenAiDailyLocalPolicy.machineShare(configuration, localpolicy)
      .filter(share => share == 0 || localpolicy.isEmpty || dailystore.nonEmpty)
    val grouped = Option.when(groupmode) { (context: ExecutionContext) =>
      for {
        share <- machineshare
        config <- configuration.flatMap(_openai_connection_)
        now = context.clock.instant()
        hostevidence = _host_evidence(component, configuration, () => context.clock.instant())
        local = localpolicy.flatMap(_.evidence(config, share, now, () => context.clock.instant()))
        verifier <- if (localpolicy.nonEmpty) local else component.port.get[OpenAiGroupAllocationVerifier].orElse(hostevidence)
        evidence <- if (localpolicy.nonEmpty) local.flatMap(_.refreshDailyGroups(config, now))
          else _effective_daily_groups(configuration, config, hostevidence, verifier, now)
        margin <- OpenAiLedgerBackedAllowance.dailyMarginPercent(
          _bounded_setting(configuration, _openai_margin_key))
      } yield (config, evidence, margin, verifier, local.orElse(component.port.get[OpenAiRequestSizingVerifier]).orElse(hostevidence))
    }
    def _configured_authority_(context: ExecutionContext): Option[OpenAiTaskAllowanceAuthority] =
      machineshare.flatMap(share => allocation.map((config, evidence, margin) => OpenAiLedgerBackedAllowance.create(
        config, evidence, context, margin, component.port.get[OpenAiRequestSizingVerifier].orElse(
          configuration.flatMap(value => OpenAiHostEvidenceVerifier.fromConfiguration(value, () => context.clock.instant()))),
        component.port.get[OpenAiCreditGrantVerifier], share)))
    val openaienabled = cloudallowed && _bounded_enabled(configuration, "openai")
    val prepaidmode = cloudallowed && OpenAiPrepaidCredit.enabled(configuration)
    val prepaid = for {
      settings <- configuration if openaienabled && prepaidmode
      base <- _openai_connection_(settings)
      connection <- OpenAiPrepaidCredit.connectionC(configuration, base, separate = groupmode).toOption
      store <- dailystore
      executions <- OpenAiPrepaidCredit.executionsC(configuration).toOption
    } yield OpenAiPrepaidCredit._routed_binding(connection, store, executions)
    val dailyenabled = openaienabled && !machineshare.contains(0)
    val openai = Option.when(dailyenabled)(new OpenAiBoundedRecordBinding(
      context => component.port.get[OpenAiTaskAllowanceAuthority].orElse(_configured_authority_(context)),
      openailimits, grouped, _configured_authority_,
      dailyMachineShare = machineshare.getOrElse(0), dailyStore = dailystore
    ))
    val legacyBinding = AiBoundedRecordBinding.combine(Vector(ollama, openai).flatten)
    val phaseDeclared = _explicit_routing_key(configuration).nonEmpty
    val localAllowed = configuration.flatMap(RuntimeConfig.getString(_, "textus.ai.bounded-task.local-ollama")).forall(_ == "true")
    val sizing = component.port.get[OpenAiRequestSizingVerifier].orElse(
      configuration.flatMap(value => OpenAiHostEvidenceVerifier.fromConfiguration(value,
        () => _component_clock(component).instant())))
    val credit = for {
      config <- configuration.flatMap(_openai_connection_)
      raw <- _bounded_setting(configuration, _openai_allocation_key)
      evidence <- OpenAiLedgerBackedAllowance.parseComplimentaryCredit(raw, config)
      margin <- OpenAiLedgerBackedAllowance.dailyMarginPercent(
        _bounded_setting(configuration, _openai_margin_key))
    } yield (config, evidence, margin)
    def unavailable(reason: String): AiBoundedRecordBinding = new AiBoundedRecordBinding {
      val limits = openailimits
      def prepare(r: AiTaskRequest, d: AiTaskDeadline)(using org.goldenport.cncf.context.ExecutionContext)
          : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] =
        Consequence.operationIllegal("ai.task.route.unavailable", reason)
    }
    val creditverifier = component.port.get[OpenAiCreditGrantVerifier]
    val hostcredit = component.port.get[OpenAiHostCreditEvidence].nonEmpty
    def _monthly_authority_(context: ExecutionContext): Option[OpenAiLedgerBackedAllowance] =
      credit.filter(_ => openaienabled && (!hostcredit || dailystore.nonEmpty)).map { (config, evidence, margin) =>
        val currentTime = () => context.clock.instant()
        val hostSizing = for {
          policy <- localpolicy
          share <- machineshare
          verifier <- policy.evidence(config, share, currentTime(), currentTime)
        } yield verifier
        new OpenAiLedgerBackedAllowance(config, evidence, context, margin, hostSizing.orElse(sizing),
          creditEvidenceVerifier = creditverifier, creditStore = dailystore.filter(_ => hostcredit))
      }
    val monthly = new OpenAiBoundedRecordBinding(_monthly_authority_,
      openailimits, None, monthlyOnly = true)
    def _ping_port_(routes: () => Vector[AiGenericRoute]): Component.Port =
      Component.Port.input(AiProviderPing.Routes(routes,
        context => if (prepaidmode) Left("Provider prepaid balance has no verified local balance source; use api-prepaid")
          else _monthly_authority_(context).toRight("Verified complimentary credit is unavailable").flatMap(_.creditStatus),
        (pool, context) =>
          if (!openaienabled || !routes().exists(_.kind == AiGenericRouteKind.VerifiedDaily))
            Left("OpenAI daily allowance route is disabled")
          else grouped.flatMap(_.apply(context)).toRight("Verified daily allowance evidence is unavailable")
            .flatMap { case (_, groups, margin, verifier, _) =>
              machineshare.toRight("Daily machine share is unavailable").flatMap(share =>
                OpenAiLedgerBackedAllowance.dailyStatus(groups, pool, margin, verifier, share, dailystore)(using context))
            }))
    val monthlyconfigured = openaienabled &&
      credit.exists(_._2.sizing.nonEmpty) && (sizing.nonEmpty || localpolicy.nonEmpty) &&
      creditverifier.nonEmpty && (!hostcredit || dailystore.nonEmpty)
    if (!phaseDeclared && hidden.isEmpty) {
      val routes = ollama.toVector.map(AiGenericRoute(AiGenericRouteKind.LocalOllama, _, "ollama", 15000L)) ++
        openai.toVector.map(AiGenericRoute(AiGenericRouteKind.VerifiedDaily, _, "openai", 15000L)) ++
        Option.when(openaienabled)(AiGenericRoute(AiGenericRouteKind.VerifiedComplimentaryMonthly, monthly, "openai", 15000L))
      val localtimeout = timeouts.localMillis.getOrElse(gemma.timeoutSeconds.toLong * 1000L)
      val dailytimeout = timeouts.dailyMillis.getOrElse(openailimits.maxLatencyMillis)
      val credittimeout = timeouts.creditMillis.getOrElse(openailimits.maxLatencyMillis)
      val workorders = ollama.filter(_ => localAllowed).toVector.map { _ =>
        val tuned = new OllamaBoundedRecordBinding(GemmaConfig._routed(gemma, configuration, localtimeout))
        AiGenericRoute(AiGenericRouteKind.LocalOllama, tuned, "ollama", localtimeout, httplimits)
      } ++ openai.toVector.map(AiGenericRoute(AiGenericRouteKind.VerifiedDaily, _, "openai", dailytimeout, apilimits)) ++
        Option.when(monthlyconfigured)(
          AiGenericRoute(AiGenericRouteKind.VerifiedComplimentaryMonthly, monthly, "openai", credittimeout, apilimits)) ++
        prepaid.map(AiGenericRoute(AiGenericRouteKind.ProviderPrepaidCredit, _, "openai", credittimeout, apilimits))
      val binding = legacyBinding.orElse(Option.when(workorders.nonEmpty)(unavailable("Legacy bounded binding unavailable")))
      val port = binding.map { underlying =>
        Component.Port.input(new AiBoundedRecordBinding {
          val limits = underlying.limits
          override private[ai] def workOrderRoutes: Option[Vector[AiGenericRoute]] = Some(workorders)
          override private[ai] def routeTotalTimeoutMillis: Option[Long] = Some(timeouts.totalMillis)
          def prepare(r: AiTaskRequest, d: AiTaskDeadline)(using ExecutionContext)
              : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = underlying.prepare(r, d)
          override def prepareIncluded(r: AiTaskRequest, d: AiTaskDeadline)(using ExecutionContext)
              : Consequence[Option[(Vector[AiTaskCandidate], AiTaskInvoker)]] = underlying.prepareIncluded(r, d)
        })
      }.getOrElse(Component.Port.empty)
      return port.orElse(_ping_port_(() => routes))
    }
    val phaseBinding = new AiBoundedRecordBinding {
      val limits = AiBoundedRecordLimits(120000L, 0L, 65536)
      override private[ai] val routeTotalTimeoutMillis = Some(timeouts.totalMillis)
      override private[ai] val providerRoutingConfigured: Boolean = parsed.exists { profile =>
        val api = (dailyenabled && groupmode) || (!prepaidmode && monthlyconfigured) || prepaid.nonEmpty
        val local = profile.localModels.nonEmpty && localAllowed && OllamaBoundedRecordBinding.isNativeLoopback(gemma)
        api || local
      }
      override private[ai] def genericRoutes: Option[Vector[AiGenericRoute]] = _generic_routes(false)
      override private[ai] def workOrderRoutes: Option[Vector[AiGenericRoute]] = _generic_routes(true)
      private def _generic_routes(workorder: Boolean): Option[Vector[AiGenericRoute]] = Some(parsed.toVector.flatMap { p =>
        val localtimeout = timeouts.localMillis.getOrElse(p.localTimeout)
        val dailytimeout = timeouts.dailyMillis.getOrElse(p.dailyTimeout)
        val credittimeout = timeouts.creditMillis.getOrElse(p.monthlyTimeout)
        val localroutes = Option.when(hidden.isEmpty || p.localModels.nonEmpty) {
          val local = if (!localAllowed) unavailable("local Ollama disabled by the host")
            else if (OllamaBoundedRecordBinding.isNativeLoopback(gemma))
              new OllamaPhase254Binding(GemmaConfig._routed(gemma, configuration, localtimeout), p.localModels)
            else unavailable("local Ollama loopback configuration unavailable")
          AiGenericRoute(AiGenericRouteKind.LocalOllama, local, "ollama", localtimeout, httplimits)
        }.toVector
        val dailyBase = openai.getOrElse(unavailable("OpenAI verified daily binding unavailable"))
        val daily = new AiBoundedRecordBinding {
          val limits = dailyBase.limits
          def prepare(r: AiTaskRequest, d: AiTaskDeadline)(using org.goldenport.cncf.context.ExecutionContext)
              : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = dailyBase.prepare(r, d).map { case (cs, underlying) =>
            val invoker = new AiTaskInvoker {
              def preflight(r: AiTaskRequest, c: AiTaskCandidate): Either[String, AiTaskInvocationCapability] = underlying.preflight(r, c)
              def invoke(r: AiTaskRequest, c: AiTaskCandidate): AiTaskDispatch = underlying.invoke(r, c)
              override private[ai] def dispatchAfterPreflight(r: AiTaskRequest, c: AiTaskCandidate, d: AiTaskDeadline): AiTaskDispatch =
                underlying.dispatchAfterPreflight(r, c, d)
              override private[ai] def takeExhaustionAfterDecline(r: AiTaskRequest, previous: AiTaskCandidate,
                  next: AiTaskCandidate): Option[AiTaskPreDispatchExhaustion] = underlying.takeExhaustionAfterDecline(r, previous, next)
              override private[ai] def takeTerminalExhaustion(r: AiTaskRequest,
                  c: AiTaskCandidate): Option[AiTaskPreDispatchExhaustion] = underlying.takeTerminalExhaustion(r, c)
              override private[ai] def candidatePriority(r: AiTaskRequest, c: AiTaskCandidate): Int =
                if (Set("review", "independent-review", "program-repair", "compiler-repair")(r.kind) && p.dailyPreferredModel.contains(c.model)) -100
                else underlying.candidatePriority(r, c)
            }
            cs -> invoker
          }
        }
        val monthlybinding = if (openaienabled) monthly else unavailable("OpenAI complimentary credit binding unavailable")
        if (!cloudallowed) localroutes
        else {
          val monthlyroutes = Option.when(!prepaidmode || workorder && monthlyconfigured)(
            AiGenericRoute(AiGenericRouteKind.VerifiedComplimentaryMonthly, monthlybinding, "openai", credittimeout, apilimits))
          val creditroutes = monthlyroutes.toVector ++ prepaid.toVector.map(
            AiGenericRoute(AiGenericRouteKind.ProviderPrepaidCredit, _, "openai", credittimeout, apilimits))
          localroutes ++ Option.when(!machineshare.contains(0) && (!prepaidmode || groupmode))(
            AiGenericRoute(AiGenericRouteKind.VerifiedDaily, daily, "openai", dailytimeout, apilimits)).toVector ++ creditroutes
        }
      })
      def prepare(r: AiTaskRequest, d: AiTaskDeadline)(using org.goldenport.cncf.context.ExecutionContext)
          : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] =
        if (hidden.nonEmpty)
          Consequence.operationIllegal("ai.task.phase-routing", "The selected routing profile requires typed task dispatch")
        else if (parsed.nonEmpty) legacyBinding match {
          case Some(binding) => binding.prepare(r, d)
          case None => Consequence.operationIllegal("ai.task.phase-routing", "Legacy bounded binding unavailable")
        } else Consequence.operationIllegal("ai.task.phase-routing", "Invalid or unavailable Phase routing configuration")
    }
    Component.Port.input(phaseBinding).orElse(_ping_port_(() => phaseBinding.genericRoutes.toVector.flatten))
  }

  private[ai] def _mcp_client_port_c(
    profiles: AiProfileConfig
  ): Consequence[Component.Port] =
    profiles.mcpClientRequirementsC.flatMap {
      case Vector() => Consequence.success(Component.Port.empty)
      case requirements =>
        McpClientSocket.createC(requirements).map(Component.Port.input(_))
    }

  private[ai] def _operation_tool_port_c(
    profiles: AiProfileConfig
  ): Consequence[Component.Port] =
    profiles.operationToolRequirementsC.flatMap {
      case Vector() => Consequence.success(Component.Port.empty)
      case requirements =>
        OperationToolSocket.createC(requirements).map(Component.Port.input(_))
    }

  private[ai] def _ollama_managed_service_config(
    configuration: Option[ResolvedConfiguration],
    profiles: AiProfileConfig
  ): Option[OllamaManagedServiceConfig] =
    OllamaManagedServiceConfig.fromConfiguration(configuration, profiles)

  private[ai] def _gemma_runtime_config(
    configuration: Option[ResolvedConfiguration],
    profiles: AiProfileConfig,
    subsystem: Option[Subsystem]
  ): GemmaRuntimeConfig = {
    val gemma = configuration.flatMap(GemmaConfig.fromConfiguration).getOrElse(GemmaConfig.default)
    (_ollama_managed_service_config(configuration, profiles), subsystem) match {
      case (Some(config), Some(owner)) =>
        gemma.copy(bootstrap = Some(new OllamaManagedServiceBootstrap(owner, config)))
      case (Some(_), None) =>
        gemma.copy(configurationError = Some("Gemma managed-docker runtime requires a Component Subsystem"))
      case _ => gemma
    }
  }

  private[ai] def _codex_execution_profiles(
    profiles: AiProfileConfig
  ): Map[String, CodexExecutionProfile] =
    profiles.codexExecutionsC.toOption.getOrElse(Map.empty).map { case (name, execution) =>
      name -> CodexExecutionProfile(
        name,
        execution.model,
        execution.reasoningLevel.flatMap(CodexReasoningLevel.parse),
        execution.tools.toSet
      )
    }

  private[ai] def _claude_code_execution_profiles(
    profiles: AiProfileConfig
  ): Map[String, ClaudeCodeExecutionProfile] =
    profiles.claudeCodeExecutionsC.toOption.getOrElse(Map.empty).map { case (name, execution) =>
      name -> ClaudeCodeExecutionProfile(name, execution.model)
    }

  private[ai] def _antigravity_execution_profiles(
    profiles: AiProfileConfig
  ): Map[String, AntigravityExecutionProfile] =
    profiles.antigravityExecutionsC.toOption.getOrElse(Map.empty).map { case (name, execution) =>
      name -> AntigravityExecutionProfile(name, execution.model, execution.tools.toSet)
    }

  private[ai] def _antigravity_runtime_config(
    configuration: Option[ResolvedConfiguration],
    executions: Map[String, AntigravityExecutionProfile]
  ): Option[AntigravityRuntimeConfig] =
    configuration.flatMap { value =>
      AntigravityConfig.fromConfigurationC(value, executions) match {
        case Consequence.Success(config) => config
        case Consequence.Failure(conclusion) =>
          throw conclusion.getException.getOrElse(new IllegalArgumentException(conclusion.display))
      }
    }

private[ai] final class TextusAiRuntimeComponent() extends AiRuntimeComponent {
  private var _codex: Option[CodexRuntimeConfig] = None
  private var _antigravity: Option[AntigravityRuntimeConfig] = None
  private var _claude: Option[ClaudeCodeRuntimeConfig] = None
  private var _structured_claude = false
  private var _ollama: Option[OllamaManagedServiceConfig] = None
  private var _profiles: AiProfileConfig = AiProfileConfig.empty
  private val _registrations = new AiRunnerApplicationPurposeRegistrationSocketSet {}
  private val _concurrency_state = new AiConcurrencyAdmissionState()

  private[ai] def _initialize_daily_ledger_c(configuration: Option[ResolvedConfiguration]): Consequence[Unit] =
    OpenAiDailyMachineLedger.admitConfigurationC(configuration, core.componentId, Vector(
      applicationConfig.config.getOrElse(Configuration.empty),
      Configuration(artifactMetadata.map(_.effectiveConfig).getOrElse(Map.empty)
        .view.mapValues(ConfigurationValue.StringValue.apply).toMap)))
      .flatMap { admitted =>
        val existing = applicationConfig.config.map(_.values).getOrElse(Map.empty)
        withApplicationConfig(applicationConfig.copy(config = Some(Configuration(existing ++ admitted.values))))
        bind_managed_named_datastore_c(OpenAiDailyMachineLedger.storeName)
      }
      .map { store =>
        withPort(port.orElse(Component.Port.input(OpenAiDailyMachineLedger(store))))
        ()
      }

  private[ai] def _registration_socket_set: AiRunnerApplicationPurposeRegistrationSocketSet =
    _registrations

  private[ai] def _concurrency_state_value: AiConcurrencyAdmissionState =
    _concurrency_state

  private[ai] def _configure(
    codex: Option[CodexRuntimeConfig],
    antigravity: Option[AntigravityRuntimeConfig],
    claude: Option[ClaudeCodeRuntimeConfig],
    ollama: Option[OllamaManagedServiceConfig],
    profiles: AiProfileConfig,
    structuredClaude: Boolean
  ): Unit = {
    _codex = codex
    _antigravity = antigravity
    _claude = claude
    _structured_claude = structuredClaude
    _ollama = ollama
    _profiles = profiles
  }

  private lazy val _process_runtime: Option[(ProcessExecutionAdmission, ProcessExecutionDriver)] = {
    val codexbinding = _codex.map(CodexExecutionBinding.definitionsAndGrantsC).getOrElse(
      Consequence.success(Vector.empty -> Vector.empty)
    )
    val claudebinding = _claude.map(ClaudeCodeExecutionBinding.definitionsAndGrantsC).getOrElse(
      Consequence.success(Vector.empty -> Vector.empty)
    )
    val antigravitybinding = _antigravity.map(AntigravityExecutionBinding.definitionsAndGrantsC).getOrElse(
      Consequence.success(Vector.empty -> Vector.empty)
    )
    (for {
      codexparts <- codexbinding
      antigravityparts <- antigravitybinding
      claudeparts <- claudebinding
      definitions = codexparts._1 ++ antigravityparts._1 ++ claudeparts._1
      grants = codexparts._2 ++ antigravityparts._2 ++ claudeparts._2
      runtime <- if (definitions.nonEmpty || _structured_claude)
        for {
          policy <- ProcessExecutionPolicy.createC(definitions)
          admission <- ProcessExecutionAdmission.createC(policy, grants)
        } yield Some(admission -> new LocalProcessExecutionDriver())
      else
        Consequence.success(None)
    } yield runtime).toOption.flatten
  }

  private lazy val _concurrency: Option[(ScopedConcurrencyAdmission, Set[org.goldenport.cncf.admission.ConcurrencyScopeId])] =
    _profiles.concurrencyAdmissionWithScopesC.toOption.flatten

  override def withScopeContext(parent: ScopeContext): Component = {
    val localruntime = _process_runtime
    val runtimename = _runtime_name
    val scope = (localruntime, _concurrency) match {
      case (None, None) => parent
      case (runtime, admission) =>
        ScopeContext(
          kind = ScopeKind.Component,
          name = runtimename,
          parent = Some(parent),
          observabilitycontext = parent.observabilityContext.createChild(
            parent,
            ScopeKind.Component,
            runtimename
          ),
          processexecutiondriveroption = runtime.map(_._2),
          processexecutionadmissionoption = runtime.map(_._1),
          scopedconcurrencyadmissionoption = admission.map(_._1)
        )
    }
    _concurrency_state.registerBootstrap(_concurrency.map(_._2).getOrElse(Set.empty))
    super.withScopeContext(scope)
  }

  private def _runtime_name: String =
    if (Vector(_codex, _antigravity, _claude, _ollama).count(_.nonEmpty) > 1)
      "textus-ai-local-runtime"
    else if (_ollama.nonEmpty)
      "textus-ai-ollama-runtime"
    else if (_codex.nonEmpty)
      "textus-ai-codex-runtime"
    else if (_antigravity.nonEmpty)
      "textus-ai-antigravity-runtime"
    else if (_claude.nonEmpty)
      "textus-ai-claude-code-runtime"
    else
      "textus-ai-concurrency-runtime"
}
