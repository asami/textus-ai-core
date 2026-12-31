package org.simplemodeling.textus.ai.runtime

import org.goldenport.Consequence
import org.goldenport.cncf.admission.{ConcurrencyGrant, ConcurrencyScopeId, ScopedConcurrencyAdmission}
import org.goldenport.cncf.config.RuntimeConfig
import org.goldenport.cncf.mcp.client.{McpClientRequirement, McpServerSetId}
import org.goldenport.cncf.operationtool.{OperationToolRequirement, OperationToolSetId}
import org.goldenport.cncf.spi.ai.runner.{AiExecutionClass, AiRunnerApplicationPurpose, AiRunnerApplicationPurposePolicy, AiRunnerApplicationPurposeRegistration, AiRunnerApplicationPurposeRegistrationSocketSet, AiRunnerRequirement, AiTool}
import org.goldenport.configuration.ResolvedConfiguration

/*
 * Runtime profile and application-purpose resolution for Textus AI.
 *
 * Applications select a purpose only. Textus AI resolves it through the
 * selected runtime profile, its standard execution class, and any narrowing
 * application-purpose policy. Provider, model, and tool selection are runtime
 * owned and cannot be supplied by application callers.
 *
 * Canonical configuration:
 * - textus.ai.profile
 * - textus.ai.execution-classes.<execution-class>.*
 * - textus.ai.application-purposes.<application-purpose>.<policy>
 *
 * @since   Jul.  4, 2026
 *  version Jul. 23, 2026
 * @version Dec. 13, 2026
 * @author  ASAMI, Tomoharu
 */
/**
 * A concrete, runtime-owned binding for one standard execution class.
 *
 * Applications never construct this value. The selected runtime profile and
 * merged CNCF configuration determine the provider-facing selection.
 */
private[textus] final case class AiRuntimeExecution(
  executionClass: AiExecutionClass,
  provider: String,
  mode: String,
  engine: String,
  model: String,
  reasoningLevel: Option[String] = None,
  tools: Vector[AiTool] = Vector.empty,
  mcpServerSet: Option[McpServerSetId] = None,
  operationToolSet: Option[OperationToolSetId] = None,
  purposeBinding: Option[String] = None
) {
  private def _execution_profile_id: String =
    purposeBinding.getOrElse(executionClass.id)

  def codexExecutionProfile: String = s"runtime-${_execution_profile_id}"

  def antigravityExecutionProfile: String = s"runtime-${_execution_profile_id}"

  def claudeCodeExecutionProfile: String = s"runtime-${_execution_profile_id}"
}

private[textus] final case class AiRuntimeProfile(
  name: String,
  executions: Map[AiExecutionClass, AiRuntimeExecution],
  fallbackExecutions: Map[AiExecutionClass, AiRuntimeExecution] = Map.empty,
  operationalStrategies: Map[String, AiOperationalStrategyKind] = Map.empty,
  maxRepairs: Int = 0,
  maxProviderAttempts: Int = 1
) {
  def execution(executionclass: AiExecutionClass): Option[AiRuntimeExecution] =
    executions.get(executionclass)

  def fallbackExecution(executionclass: AiExecutionClass): Option[AiRuntimeExecution] =
    fallbackExecutions.get(executionclass)

  def operationalStrategy(standardPurpose: String): Option[AiOperationalStrategyKind] =
    operationalStrategies.get(standardPurpose)
}

/** Textus AI's shipped runtime profiles. */
private[textus] object AiRuntimeProfileCatalog {
  private def _codex(
    executionclass: AiExecutionClass,
    model: String,
    reasoning: String
  ): AiRuntimeExecution =
    AiRuntimeExecution(
      executionclass,
      provider = "codex",
      mode = "local",
      engine = "codex-cli",
      model = model,
      reasoningLevel = Some(reasoning)
    )

  private def _gemini(
    executionclass: AiExecutionClass,
    model: String
  ): AiRuntimeExecution =
    AiRuntimeExecution(
      executionclass,
      provider = "google",
      mode = "remote",
      engine = "gemini",
      model = model
    )

  private def _antigravity(
    executionclass: AiExecutionClass,
    model: String = "auto"
  ): AiRuntimeExecution =
    AiRuntimeExecution(
      executionclass,
      provider = "google",
      mode = "local",
      engine = "antigravity-cli",
      model = model
    )

  private def _openai(
    executionclass: AiExecutionClass,
    model: String,
    reasoning: String
  ): AiRuntimeExecution =
    AiRuntimeExecution(
      executionclass,
      provider = "openai",
      mode = "remote",
      engine = "gpt",
      model = model,
      reasoningLevel = Some(reasoning)
    )

  private def _gemma(
    executionclass: AiExecutionClass,
    model: String
  ): AiRuntimeExecution =
    AiRuntimeExecution(
      executionclass,
      provider = "gemma",
      mode = "local",
      engine = "ollama",
      model = model
    )

  private def _claude_code(
    executionclass: AiExecutionClass,
    model: String
  ): AiRuntimeExecution =
    AiRuntimeExecution(
      executionclass,
      provider = "claude",
      mode = "local",
      engine = "claude-code",
      model = model
    )

  private def _anthropic(
    executionclass: AiExecutionClass,
    model: String
  ): AiRuntimeExecution =
    AiRuntimeExecution(
      executionclass,
      provider = "anthropic",
      mode = "remote",
      engine = "claude",
      model = model
    )

  val codexCli: AiRuntimeProfile = AiRuntimeProfile(
    "codex-cli",
    Map(
      AiExecutionClass.SimpleWork -> _codex(AiExecutionClass.SimpleWork, "gpt-5.6-luna", "medium"),
      AiExecutionClass.StandardWork -> _codex(AiExecutionClass.StandardWork, "gpt-5.6-terra", "high"),
      AiExecutionClass.SimpleThinking -> _codex(AiExecutionClass.SimpleThinking, "gpt-5.6-sol", "medium"),
      AiExecutionClass.AdvancedThinking -> _codex(AiExecutionClass.AdvancedThinking, "gpt-5.6-sol", "high"),
      AiExecutionClass.DeepThinking -> _codex(AiExecutionClass.DeepThinking, "gpt-5.6-sol", "xhigh")
    )
  )

  val gemini: AiRuntimeProfile = AiRuntimeProfile(
    "gemini",
    Map(
      AiExecutionClass.SimpleWork -> _gemini(AiExecutionClass.SimpleWork, "gemini-2.5-flash"),
      AiExecutionClass.StandardWork -> _gemini(AiExecutionClass.StandardWork, "gemini-2.5-flash"),
      AiExecutionClass.SimpleThinking -> _gemini(AiExecutionClass.SimpleThinking, "gemini-2.5-pro"),
      AiExecutionClass.AdvancedThinking -> _gemini(AiExecutionClass.AdvancedThinking, "gemini-2.5-pro"),
      AiExecutionClass.DeepThinking -> _gemini(AiExecutionClass.DeepThinking, "gemini-2.5-pro")
    )
  )

  val antigravityCli: AiRuntimeProfile = AiRuntimeProfile(
    "antigravity-cli",
    AiExecutionClass.values.map { executionclass =>
      executionclass -> _antigravity(executionclass)
    }.toMap
  )

  val openai: AiRuntimeProfile = AiRuntimeProfile(
    "openai",
    Map(
      AiExecutionClass.SimpleWork -> _openai(AiExecutionClass.SimpleWork, "gpt-5.6-luna", "medium"),
      AiExecutionClass.StandardWork -> _openai(AiExecutionClass.StandardWork, "gpt-5.6-terra", "high"),
      AiExecutionClass.SimpleThinking -> _openai(AiExecutionClass.SimpleThinking, "gpt-5.6-sol", "medium"),
      AiExecutionClass.AdvancedThinking -> _openai(AiExecutionClass.AdvancedThinking, "gpt-5.6-sol", "high"),
      AiExecutionClass.DeepThinking -> _openai(AiExecutionClass.DeepThinking, "gpt-5.6-sol", "xhigh")
    )
  )

  val gemma: AiRuntimeProfile = AiRuntimeProfile(
    "gemma",
    Map(
      AiExecutionClass.SimpleWork -> _gemma(AiExecutionClass.SimpleWork, "gemma:2b"),
      AiExecutionClass.StandardWork -> _gemma(AiExecutionClass.StandardWork, "gemma:2b"),
      AiExecutionClass.SimpleThinking -> _gemma(AiExecutionClass.SimpleThinking, "gemma:2b"),
      AiExecutionClass.AdvancedThinking -> _gemma(AiExecutionClass.AdvancedThinking, "gemma:2b"),
      AiExecutionClass.DeepThinking -> _gemma(AiExecutionClass.DeepThinking, "gemma:2b")
    )
  )

  val gemmaSimpleGemini: AiRuntimeProfile = AiRuntimeProfile(
    "gemma-simple-gemini",
    gemini.executions.updated(
      AiExecutionClass.SimpleWork,
      _gemma(AiExecutionClass.SimpleWork, "gemma:2b")
    )
  )

  val gemmaSimpleCodexCli: AiRuntimeProfile = AiRuntimeProfile(
    "gemma-simple-codex-cli",
    codexCli.executions.updated(
      AiExecutionClass.SimpleWork,
      _gemma(AiExecutionClass.SimpleWork, "gemma:2b")
    )
  )

  val gemmaWorkGemini: AiRuntimeProfile = AiRuntimeProfile(
    "gemma-work-gemini",
    gemini.executions
      .updated(AiExecutionClass.SimpleWork, _gemma(AiExecutionClass.SimpleWork, "gemma:2b"))
      .updated(AiExecutionClass.StandardWork, _gemma(AiExecutionClass.StandardWork, "gemma3:12b"))
  )

  val gemmaWorkCodexCli: AiRuntimeProfile = AiRuntimeProfile(
    "gemma-work-codex-cli",
    codexCli.executions
      .updated(AiExecutionClass.SimpleWork, _gemma(AiExecutionClass.SimpleWork, "gemma:2b"))
      .updated(AiExecutionClass.StandardWork, _gemma(AiExecutionClass.StandardWork, "gemma3:12b"))
  )

  private def _work_executions(
    executions: Map[AiExecutionClass, AiRuntimeExecution]
  ): Map[AiExecutionClass, AiRuntimeExecution] =
    executions.filter { case (executionclass, _) =>
      executionclass == AiExecutionClass.SimpleWork || executionclass == AiExecutionClass.StandardWork
    }

  private val _gemma_first_strategies = Map(
    "command-execution" -> AiOperationalStrategyKind.Structured,
    "software-implementation" -> AiOperationalStrategyKind.Structured,
    "structured-extraction" -> AiOperationalStrategyKind.ValidatorRepair
  )

  val gemmaFirstGemini: AiRuntimeProfile = AiRuntimeProfile(
    name = "gemma-first-gemini",
    executions = gemmaWorkGemini.executions,
    fallbackExecutions = _work_executions(gemini.executions),
    operationalStrategies = _gemma_first_strategies,
    maxRepairs = 1,
    maxProviderAttempts = 2
  )

  val gemmaFirstCodexCli: AiRuntimeProfile = AiRuntimeProfile(
    name = "gemma-first-codex-cli",
    executions = gemmaWorkCodexCli.executions,
    fallbackExecutions = _work_executions(codexCli.executions),
    operationalStrategies = _gemma_first_strategies,
    maxRepairs = 1,
    maxProviderAttempts = 2
  )

  val claudeCode: AiRuntimeProfile = AiRuntimeProfile(
    "claude-code",
    Map(
      AiExecutionClass.SimpleWork -> _claude_code(AiExecutionClass.SimpleWork, "sonnet"),
      AiExecutionClass.StandardWork -> _claude_code(AiExecutionClass.StandardWork, "sonnet"),
      AiExecutionClass.SimpleThinking -> _claude_code(AiExecutionClass.SimpleThinking, "sonnet"),
      AiExecutionClass.AdvancedThinking -> _claude_code(AiExecutionClass.AdvancedThinking, "opus"),
      AiExecutionClass.DeepThinking -> _claude_code(AiExecutionClass.DeepThinking, "opus")
    )
  )

  val anthropic: AiRuntimeProfile = AiRuntimeProfile(
    "anthropic",
    Map(
      AiExecutionClass.SimpleWork -> _anthropic(AiExecutionClass.SimpleWork, "claude-sonnet-4-20250514"),
      AiExecutionClass.StandardWork -> _anthropic(AiExecutionClass.StandardWork, "claude-sonnet-4-20250514"),
      AiExecutionClass.SimpleThinking -> _anthropic(AiExecutionClass.SimpleThinking, "claude-sonnet-4-20250514"),
      AiExecutionClass.AdvancedThinking -> _anthropic(AiExecutionClass.AdvancedThinking, "claude-sonnet-4-20250514"),
      AiExecutionClass.DeepThinking -> _anthropic(AiExecutionClass.DeepThinking, "claude-opus-4-20250514")
    )
  )

  val profiles: Map[String, AiRuntimeProfile] = Vector(
    codexCli,
    gemini,
    antigravityCli,
    openai,
    gemma,
    gemmaSimpleGemini,
    gemmaSimpleCodexCli,
    gemmaWorkGemini,
    gemmaWorkCodexCli,
    gemmaFirstGemini,
    gemmaFirstCodexCli,
    claudeCode,
    anthropic
  ).map { profile =>
    profile.name -> profile
  }.toMap
  private final case class _StandardPurpose(
    executionClass: AiExecutionClass,
    requiredTools: Vector[AiTool] = Vector.empty
  )

  private val _standard_purpose_profiles: Map[String, _StandardPurpose] = Map(
    "software-analysis" -> _StandardPurpose(AiExecutionClass.AdvancedThinking),
    "software-design" -> _StandardPurpose(AiExecutionClass.SimpleThinking),
    "software-implementation" -> _StandardPurpose(AiExecutionClass.StandardWork),
    "command-execution" -> _StandardPurpose(AiExecutionClass.SimpleWork),
    "web-analysis" -> _StandardPurpose(AiExecutionClass.DeepThinking),
    "structured-extraction" -> _StandardPurpose(AiExecutionClass.StandardWork),
    "grounded-research" -> _StandardPurpose(AiExecutionClass.AdvancedThinking, Vector(AiTool.WebSearch)),
    "evidence-synthesis" -> _StandardPurpose(AiExecutionClass.StandardWork),
    "candidate-proposal" -> _StandardPurpose(AiExecutionClass.StandardWork),
    "candidate-ranking" -> _StandardPurpose(AiExecutionClass.SimpleThinking),
    "constrained-planning" -> _StandardPurpose(AiExecutionClass.AdvancedThinking)
  )

  private val _standard_purposes: Map[String, AiExecutionClass] =
    _standard_purpose_profiles.view.mapValues(_.executionClass).toMap

  private val _execution_class_purposes: Map[String, AiExecutionClass] =
    AiExecutionClass.values.map(value => value.id -> value).toMap

  val standardPurposes: Map[String, AiExecutionClass] =
    _standard_purposes ++ _execution_class_purposes

  def profile(name: String): Option[AiRuntimeProfile] =
    profiles.get(name.trim.toLowerCase(java.util.Locale.ROOT)).orElse(
      AiPhase254RoutingConfig.HiddenProfile.fromName(name).map(value => codexCli.copy(name = value.id)))

  def standardPurpose(name: String): Option[AiExecutionClass] =
    standardPurposes.get(name.trim.toLowerCase(java.util.Locale.ROOT))

  def requiredTools(name: String): Vector[AiTool] =
    _standard_purpose_profiles
      .get(name.trim.toLowerCase(java.util.Locale.ROOT))
      .map(_.requiredTools)
      .getOrElse(Vector.empty)

  def implicitExecutionClass(name: String): Option[AiExecutionClass] =
    AiExecutionClass.parse(name.trim)
}

private[textus] final case class AiPurposeProfile(
  purpose: String,
  executionClass: Option[String] = None,
  provider: Option[String] = None,
  mode: Option[String] = None,
  engine: Option[String] = None,
  model: Option[String] = None,
  tools: Vector[AiTool] = Vector.empty,
  maxInputTokens: Option[String] = None,
  maxOutputTokens: Option[String] = None,
  maxReasoningTokens: Option[String] = None,
  maxCostMicrounits: Option[String] = None,
  rateSchedule: Option[String] = None,
  timeoutSeconds: Option[String] = None,
  recordRetryLimit: Option[String] = None,
  maxConcurrent: Option[String] = None,
  outputSchemaId: Option[String] = None,
  promptContractId: Option[String] = None,
  operationalStrategy: Option[String] = None,
  acceptanceOperation: Option[String] = None
) {
  def applyTo(requirement: AiRunnerRequirement): AiRunnerRequirement =
    requirement.copy(
      provider = requirement.provider.orElse(provider),
      mode = requirement.mode.orElse(mode),
      engine = requirement.engine.orElse(engine),
      model = requirement.model.orElse(model),
      executionClass = requirement.executionClass.orElse(executionClass.flatMap(AiExecutionClass.parse)),
      tools = if (requirement.tools.nonEmpty) requirement.tools else tools
    )
}

private[textus] object AiPurposeProfile {
  def fromRegistration(
    purpose: String,
    policy: AiRunnerApplicationPurposePolicy
  ): AiPurposeProfile =
    AiPurposeProfile(
      purpose = purpose,
      maxInputTokens = policy.maxInputTokens.map(_.toString),
      maxOutputTokens = policy.maxOutputTokens.map(_.toString),
      maxReasoningTokens = policy.maxReasoningTokens.map(_.toString),
      maxCostMicrounits = policy.maxCostMicrounits.map(_.toString),
      rateSchedule = policy.rateSchedule,
      timeoutSeconds = policy.timeoutSeconds.map(_.toString),
      recordRetryLimit = policy.recordRetryLimit.map(_.toString),
      maxConcurrent = policy.maxConcurrent.map(_.toString),
      outputSchemaId = policy.outputSchemaId,
      promptContractId = policy.promptContractId
    )
}

private[textus] final case class AiPurposePolicy(
  maxInputTokens: Option[Int] = None,
  maxOutputTokens: Option[Int] = None,
  maxReasoningTokens: Option[Int] = None,
  maxCostMicrounits: Option[Long] = None,
  rateSchedule: Option[String] = None,
  timeoutSeconds: Option[Long] = None,
  recordRetryLimit: Option[Int] = None,
  maxConcurrent: Option[Int] = None,
  concurrencyScope: Option[ConcurrencyScopeId] = None,
  outputSchemaId: Option[String] = None,
  promptContractId: Option[String] = None
) {
  def validateInputBudget(estimate: AiInputTokenEstimate): Consequence[Unit] =
    maxInputTokens match {
      case Some(limit) if estimate.tokens > limit =>
        Consequence.operationIllegal(
          "ai.input-budget",
          s"AI input budget exceeded: limit=$limit estimated=${estimate.tokens} basis=${AiInputTokenEstimator.basis}"
        )
      case _ =>
        Consequence.unit
    }

  def validateCostBudget(admission: Option[AiCostAdmission]): Consequence[Unit] =
    (maxCostMicrounits, admission) match {
      case (Some(limit), Some(estimate)) if estimate.upperBoundMicrounits > limit =>
        Consequence.operationIllegal(
          "ai.cost-budget",
          s"AI cost budget exceeded: limit=$limit estimated=${estimate.upperBoundMicrounits} basis=${AiCostAccounting.admissionBasis}"
        )
      case (Some(_), None) =>
        Consequence.configurationInvalid("AI cost budget has no admissible rate schedule estimate")
      case _ =>
        Consequence.unit
    }

  def requestProperties: Vector[org.goldenport.protocol.Property] =
    timeoutSeconds.map(value => org.goldenport.protocol.Property("ai.timeout-seconds", value.toString, None)).toVector ++
      recordRetryLimit.map(value => org.goldenport.protocol.Property("ai.record.retry-limit", value.toString, None)).toVector

  def validateGenerate(
    properties: Vector[org.goldenport.protocol.Property]
  ): Consequence[Unit] =
    for {
      _ <- _validate_prompt_contract(properties)
      _ <- _reject_structured_output("generate")
    } yield ()

  def validateRecord(
    properties: Vector[org.goldenport.protocol.Property]
  ): Consequence[Unit] =
    for {
      _ <- _validate_prompt_contract(properties)
      _ <- _validate_output_schema(properties)
    } yield ()

  def validateChat(
    properties: Vector[org.goldenport.protocol.Property]
  ): Consequence[Unit] =
    for {
      _ <- _validate_prompt_contract(properties)
      _ <- _reject_structured_output("chat")
    } yield ()

  private def _validate_prompt_contract(
    properties: Vector[org.goldenport.protocol.Property]
  ): Consequence[Unit] =
    _validate_identity(promptContractId, properties, "prompt-contract-id")

  private def _validate_output_schema(
    properties: Vector[org.goldenport.protocol.Property]
  ): Consequence[Unit] =
    _validate_identity(outputSchemaId, properties, "output-schema-id")

  private def _reject_structured_output(
    operation: String
  ): Consequence[Unit] =
    outputSchemaId match {
      case Some(_) =>
        Consequence.configurationInvalid(
          s"AI purpose output-schema-id requires generateRecord, not $operation"
        )
      case None =>
        Consequence.unit
    }

  private def _validate_identity(
    expected: Option[String],
    properties: Vector[org.goldenport.protocol.Property],
    label: String
  ): Consequence[Unit] =
    expected match {
      case Some(value) =>
        AiRequestProperties.string(properties, Vector(
          s"ai.$label",
          s"textus.ai.$label",
          s"cncf.ai.$label"
        )) match {
          case Some(actual) if actual == value => Consequence.unit
          case _ => Consequence.configurationInvalid(s"AI purpose requires $label '$value'")
        }
      case None =>
        Consequence.unit
    }
}

private[textus] final case class AiProfileResolution(
  requirement: AiRunnerRequirement,
  policy: AiPurposePolicy = AiPurposePolicy.empty,
  rateSchedule: Option[AiRateSchedule] = None,
  applicationPurpose: Option[String] = None,
  effectiveStandardPurpose: Option[String] = None,
  runtimeProfile: Option[String] = None,
  effectiveExecutionClass: Option[AiExecutionClass] = None,
  runtimeExecution: Option[AiRuntimeExecution] = None,
  operationalStrategy: Option[AiOperationalStrategy] = None
) {
  def forExecution(execution: AiRuntimeExecution): AiProfileResolution =
    copy(
      requirement = requirement.copy(
        provider = Some(execution.provider),
        mode = Some(execution.mode),
        engine = Some(execution.engine),
        model = Some(execution.model),
        executionClass = Some(execution.executionClass),
        tools = execution.tools
      ),
      runtimeExecution = Some(execution)
    )

  def maxTokens(request: Option[Int]): Option[Int] =
    request.orElse(policy.maxOutputTokens)

  def requestProperties(
    properties: Vector[org.goldenport.protocol.Property]
  ): Vector[org.goldenport.protocol.Property] =
    properties ++ policy.requestProperties ++ _codex_execution_profile_property ++ _antigravity_execution_profile_property ++ _claude_code_execution_profile_property ++ _openai_reasoning_property

  def isCodexProfile: Boolean =
    requirement.provider.exists(_is_codex)

  def isClaudeCodeProfile: Boolean =
    requirement.provider.exists(_is_claude)

  def isAntigravityProfile: Boolean =
    runtimeExecution.exists(_.engine.trim.equalsIgnoreCase("antigravity-cli"))

  def isManagedCliProfile: Boolean =
    isCodexProfile || isAntigravityProfile || isClaudeCodeProfile

  def controlsOpenAiReasoning: Boolean =
    requirement.provider.exists(_is_openai) && reasoningLevel.nonEmpty

  def codexExecutionProfile: Option[String] =
    Option.when(isCodexProfile)(runtimeExecution.map(_.codexExecutionProfile)).flatten

  def claudeCodeExecutionProfile: Option[String] =
    Option.when(isClaudeCodeProfile)(runtimeExecution.map(_.claudeCodeExecutionProfile)).flatten

  def antigravityExecutionProfile: Option[String] =
    Option.when(isAntigravityProfile)(runtimeExecution.map(_.antigravityExecutionProfile)).flatten

  def reasoningLevel: Option[String] =
    runtimeExecution.flatMap(_.reasoningLevel)

  def costAdmissionC(
    input: AiInputTokenEstimate,
    maxOutputTokens: Option[Int]
  ): Consequence[Option[AiCostAdmission]] =
    (policy.maxCostMicrounits, rateSchedule) match {
      case (None, _) => Consequence.success(None)
      case (Some(_), Some(schedule)) =>
        for {
          output <- _cost_bound_c(maxOutputTokens, schedule.outputMicrounitsPerMillion, "max-output-tokens")
          reasoning <- _cost_bound_c(policy.maxReasoningTokens, schedule.reasoningMicrounitsPerMillion, "max-reasoning-tokens")
          admission <- AiCostAccounting.admissionC(schedule, input, output, reasoning)
        } yield Some(admission)
      case (Some(_), None) =>
        Consequence.configurationInvalid("AI cost budget requires an operator rate schedule")
    }

  def accountingFacts(
    metadata: Map[String, String],
    admission: Option[AiCostAdmission]
  ): AiAccountingFacts =
    rateSchedule match {
      case Some(schedule) =>
        _reported_cost_c(schedule, metadata) match {
          case Consequence.Success(cost) => AiAccountingFacts(
            rateScheduleId = Some(schedule.id),
            costMicrounits = Some(cost),
            costBasis = Some(AiCostAccounting.measuredBasis)
          )
          case Consequence.Failure(_) => admission match {
            case Some(estimate) => AiAccountingFacts(
              rateScheduleId = Some(schedule.id),
              costMicrounits = Some(estimate.upperBoundMicrounits),
              costBasis = Some(AiCostAccounting.admissionBasis),
              limitations = Vector("cost_estimated")
            )
            case None => AiAccountingFacts(
              rateScheduleId = Some(schedule.id),
              limitations = Vector("cost_unavailable")
            )
          }
        }
      case None => AiAccountingFacts.empty
    }

  def executionMetadata(
    maxTokens: Option[Int],
    properties: Vector[org.goldenport.protocol.Property],
    recordRetryLimit: Option[Int] = None,
    inputEstimate: Option[AiInputTokenEstimate] = None
  ): Map[String, String] = {
    val policyfacts = Vector(
      AiExecutionFacts.POLICY_MAX_INPUT_TOKENS -> policy.maxInputTokens.map(_.toString),
      AiExecutionFacts.POLICY_INPUT_BUDGET_BASIS -> Option.when(policy.maxInputTokens.nonEmpty)(AiInputTokenEstimator.basis),
      AiExecutionFacts.POLICY_MAX_OUTPUT_TOKENS -> maxTokens.map(_.toString),
      AiExecutionFacts.POLICY_MAX_REASONING_TOKENS -> policy.maxReasoningTokens.map(_.toString),
      AiExecutionFacts.POLICY_MAX_COST_MICROUNITS -> policy.maxCostMicrounits.map(_.toString),
      AiExecutionFacts.POLICY_TIMEOUT_SECONDS -> AiRequestProperties.timeoutSeconds(properties).map(_.toString),
      AiExecutionFacts.POLICY_RECORD_RETRY_LIMIT -> recordRetryLimit.map(_.toString),
      AiExecutionFacts.POLICY_MAX_CONCURRENT -> policy.maxConcurrent.map(_.toString),
      AiExecutionFacts.POLICY_OUTPUT_SCHEMA_ID -> policy.outputSchemaId,
      AiExecutionFacts.POLICY_PROMPT_CONTRACT_ID -> policy.promptContractId,
      AiExecutionFacts.POLICY_APPLICATION_PURPOSE -> applicationPurpose,
      AiExecutionFacts.POLICY_EFFECTIVE_STANDARD_PURPOSE -> effectiveStandardPurpose,
      AiExecutionFacts.POLICY_RUNTIME_PROFILE -> runtimeProfile,
      AiExecutionFacts.POLICY_EFFECTIVE_EXECUTION_CLASS -> effectiveExecutionClass.map(_.id),
      AiExecutionFacts.POLICY_REASONING_LEVEL -> reasoningLevel,
      AiExecutionFacts.OPERATIONAL_STRATEGY -> operationalStrategy.map(_.id),
      AiExecutionFacts.STRATEGY_MAX_REPAIRS -> operationalStrategy.map(_.maxRepairs.toString),
      AiExecutionFacts.STRATEGY_MAX_PROVIDER_ATTEMPTS -> operationalStrategy.map(_.maxProviderAttempts.toString),
      AiExecutionFacts.MCP_SERVER_SET -> runtimeExecution.flatMap(_.mcpServerSet).map(_.print),
      AiExecutionFacts.ENABLED_TOOLS -> Option.when(isManagedCliProfile && requirement.tools.nonEmpty)(
        requirement.tools.map(_.id).mkString(",")
      ),
      AiExecutionFacts.INPUT_PAYLOAD_BYTES -> inputEstimate.map(_.payloadBytes.toString),
      AiExecutionFacts.INPUT_ENVELOPE_TOKENS -> inputEstimate.map(_.envelopeTokens.toString)
    ).collect {
      case (key, Some(value)) if value.trim.nonEmpty => key -> value.trim
    }.toMap
    policyfacts ++ AiExecutionFacts.policySnapshotId(policyfacts).map { value =>
      AiExecutionFacts.POLICY_SNAPSHOT_ID -> value
    }
  }

  private def _codex_execution_profile_property: Vector[org.goldenport.protocol.Property] =
    codexExecutionProfile.map { value =>
      org.goldenport.protocol.Property(AiRequestProperties.CODEX_EXECUTION_PROFILE, value, None)
    }.toVector

  private def _claude_code_execution_profile_property: Vector[org.goldenport.protocol.Property] =
    claudeCodeExecutionProfile.map { value =>
      org.goldenport.protocol.Property(AiRequestProperties.CLAUDE_CODE_EXECUTION_PROFILE, value, None)
    }.toVector

  private def _antigravity_execution_profile_property: Vector[org.goldenport.protocol.Property] =
    antigravityExecutionProfile.map { value =>
      org.goldenport.protocol.Property(AiRequestProperties.ANTIGRAVITY_EXECUTION_PROFILE, value, None)
    }.toVector

  private def _openai_reasoning_property: Vector[org.goldenport.protocol.Property] =
    Option.when(requirement.provider.exists(_is_openai))(reasoningLevel).flatten.map { value =>
      org.goldenport.protocol.Property("ai.openai.reasoning.effort", value, None)
    }.toVector

  private def _is_codex(value: String): Boolean =
    value.trim.equalsIgnoreCase("codex") || value.trim.equalsIgnoreCase("codex-cli")

  private def _is_claude(value: String): Boolean =
    value.trim.equalsIgnoreCase("claude") || value.trim.equalsIgnoreCase("claude-code")

  private def _is_openai(value: String): Boolean =
    value.trim.equalsIgnoreCase("openai")

  private def _required_cost_bound(value: Option[Int], label: String): Consequence[Int] =
    value match {
      case Some(bound) => Consequence.success(bound)
      case None => Consequence.configurationInvalid(s"AI cost budget requires $label")
    }

  private def _cost_bound_c(
    value: Option[Int],
    rate: Long,
    label: String
  ): Consequence[Int] =
    if (rate == 0) Consequence.success(0)
    else _required_cost_bound(value, label)

  private def _reported_cost_c(
    schedule: AiRateSchedule,
    metadata: Map[String, String]
  ): Consequence[Long] =
    for {
      input <- _reported_usage_c(metadata, AiExecutionFacts.INPUT_TOKENS, schedule.inputMicrounitsPerMillion > 0 || schedule.cachedInputMicrounitsPerMillion > 0)
      cached <- _reported_usage_c(metadata, AiExecutionFacts.CACHED_INPUT_TOKENS, schedule.cachedInputMicrounitsPerMillion > 0)
      output <- _reported_usage_c(metadata, AiExecutionFacts.OUTPUT_TOKENS, schedule.outputMicrounitsPerMillion > 0)
      reasoning <- _reported_usage_c(metadata, AiExecutionFacts.REASONING_TOKENS, schedule.reasoningMicrounitsPerMillion > 0)
      cost <- AiCostAccounting.measuredC(schedule, input, cached, output, reasoning)
    } yield cost

  private def _reported_usage_c(
    metadata: Map[String, String],
    key: String,
    required: Boolean
  ): Consequence[Long] =
    metadata.get(key).flatMap(_.toLongOption).filter(_ >= 0) match {
      case Some(value) if metadata.get(s"${key}_source").contains(AiUsageSource.Reported.id) =>
        Consequence.success(value)
      case None if !required => Consequence.success(0L)
      case _ => Consequence.configurationInvalid(s"AI provider did not report required usage: $key")
    }
}

private[textus] object AiPurposePolicy {
  val empty: AiPurposePolicy = AiPurposePolicy()
}

private[textus] final case class AiApplicationPurposeDefinition(
  name: String,
  standardPurpose: String,
  defaultPolicy: AiRunnerApplicationPurposePolicy
)

/*
 * Registration catalog assembled from application Component.Port outputs.
 * It stays live over the CNCF socket set, whose members are installed during
 * subsystem bootstrap before the runner accepts application requests.
 */
private[textus] trait AiApplicationPurposeCatalog {
  def findC(name: String): Consequence[Option[AiApplicationPurposeDefinition]]
  def definitionsC: Consequence[Vector[AiApplicationPurposeDefinition]]
}

private[textus] object AiApplicationPurposeCatalog {
  val empty: AiApplicationPurposeCatalog = fromRegistrations(Vector.empty)

  def fromSocket(
    socket: AiRunnerApplicationPurposeRegistrationSocketSet
  ): AiApplicationPurposeCatalog =
    new AiApplicationPurposeCatalog {
      def findC(name: String): Consequence[Option[AiApplicationPurposeDefinition]] =
        _definitions_c(socket.registrations).map(_.get(_normalize(name)))

      def definitionsC: Consequence[Vector[AiApplicationPurposeDefinition]] =
        _definitions_c(socket.registrations).map(_.values.toVector.sortBy(_.name))
    }

  def fromRegistrations(
    registrations: Vector[AiRunnerApplicationPurposeRegistration]
  ): AiApplicationPurposeCatalog =
    new AiApplicationPurposeCatalog {
      def findC(name: String): Consequence[Option[AiApplicationPurposeDefinition]] =
        _definitions_c(registrations).map(_.get(_normalize(name)))

      def definitionsC: Consequence[Vector[AiApplicationPurposeDefinition]] =
        _definitions_c(registrations).map(_.values.toVector.sortBy(_.name))
    }

  private def _definitions_c(
    registrations: Vector[AiRunnerApplicationPurposeRegistration]
  ): Consequence[Map[String, AiApplicationPurposeDefinition]] = {
    val definitions = registrations.flatMap(_.purposes).map(_definition)
    definitions.find(value => !_is_valid_name(value.name)) match {
      case Some(value) =>
        Consequence.configurationInvalid(s"Invalid AI application-purpose registration name: ${value.name}")
      case None =>
        definitions.groupBy(_.name).collectFirst { case (name, values) if values.size > 1 => name } match {
          case Some(name) =>
            Consequence.configurationInvalid(s"Duplicate AI application-purpose registration: $name")
          case None =>
            Consequence.success(definitions.map(value => value.name -> value).toMap)
        }
    }
  }

  private def _definition(
    registration: AiRunnerApplicationPurpose
  ): AiApplicationPurposeDefinition =
    AiApplicationPurposeDefinition(
      _normalize(registration.name),
      _normalize(registration.defaultStandardPurpose),
      registration.defaultPolicy
    )

  private def _normalize(value: String): String =
    Option(value).map(_.trim.toLowerCase(java.util.Locale.ROOT)).getOrElse("")

  private def _is_valid_name(value: String): Boolean =
    value.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
}

private[textus] final class AiProfileConfig(
  configuration: Option[ResolvedConfiguration],
  catalog: AiApplicationPurposeCatalog = AiApplicationPurposeCatalog.empty,
  selectedprofile: Option[String] = None,
  workroutingconfiguration: Option[ResolvedConfiguration] = None
) {
  private[ai] def _work_route_c(classification: AiWorkRouting.Classification,
      exactmodel: Option[String]): Consequence[AiWorkRouting.Plan] =
    AiWorkRouting._resolve_c(classification, workroutingconfiguration.orElse(configuration), exactmodel)

  private[runtime] def _thinking_model_c(
    thinking: AiDispatchContract.ThinkingModel
  ): Consequence[AiDispatchContract.ModelBinding] = {
    import AiDispatchContract.*
    val path = s"textus.ai.thinking-models.${thinking.wire}"
    val configured = configuration.exists(_.configuration.values.keysIterator.exists(_.startsWith(path + ".")))
    val settings: Consequence[String => Option[String]] =
      if (configured)
        Consequence.success((name: String) => _execution_class_string(Vector(s"$path.$name")))
      else
        AiProfileConfig._standard_thinking_definitions_c.map(values => (name: String) => values.get(s"$path.$name"))
    def _model_c_(value: String) = _external_id_c(value)(ConcreteModelId.apply)
    for {
      setting <- settings
      execution <- setting("execution-class").flatMap(AiExecutionClass.parse) match {
        case Some(value) => Consequence.success(value)
        case None => Consequence.configurationInvalid(s"No valid execution class for abstract thinking model ${thinking.wire}")
      }
      provider <- setting("api.model").fold(Consequence.success(Option.empty[ConcreteModelId]))(value => _model_c_(value).map(Some(_)))
      codex <- (setting("codex.model"), setting("codex.effort")) match {
        case (None, None) => Consequence.success(Option.empty[CodexModel])
        case (Some(value), Some(level)) =>
          org.simplemodeling.textus.ai.provider.codex.CodexReasoningLevel.parse(level) match {
            case Some(effort) => _model_c_(value).map(id => Some(CodexModel(id, effort)))
            case None => Consequence.configurationInvalid(s"Invalid Codex reasoning effort for abstract thinking model ${thinking.wire}")
          }
        case _ => Consequence.configurationInvalid(s"Incomplete Codex binding for abstract thinking model ${thinking.wire}")
      }
    } yield ModelBinding(execution, provider, codex)
  }

  def resolveRequired(
    requirement: AiRunnerRequirement
  ): Consequence[AiProfileResolution] =
    if (configuration.isEmpty && !requirement.purposeRequired)
      Consequence.success(AiProfileResolution(requirement))
    else
      _resolve_runtime_requirement(requirement)

  def defaultSelectionC: Consequence[org.goldenport.cncf.spi.SpiSelection] =
    _runtime_profile_c.flatMap { profile =>
      profile.execution(AiExecutionClass.StandardWork) match {
        case Some(execution) => Consequence.success(org.goldenport.cncf.spi.SpiSelection(
          provider = Some(execution.provider),
          mode = Some(execution.mode),
          engine = Some(execution.engine)
        ))
        case None => Consequence.configurationInvalid(s"AI runtime profile has no standard-work binding: ${profile.name}")
      }
    }

  def codexExecutionsC: Consequence[Map[String, AiRuntimeExecution]] =
    for {
      _ <- _reject_legacy_configuration
      profile <- _runtime_profile_c
      executions <- _managed_executions_c(
        profile,
        execution => _is_codex(Some(execution.provider)),
        _.codexExecutionProfile
      )
    } yield executions

  def claudeCodeExecutionsC: Consequence[Map[String, AiRuntimeExecution]] =
    for {
      _ <- _reject_legacy_configuration
      profile <- _runtime_profile_c
      executions <- _managed_executions_c(
        profile,
        execution => _is_claude(Some(execution.provider)),
        _.claudeCodeExecutionProfile
      )
    } yield executions

  def antigravityExecutionsC: Consequence[Map[String, AiRuntimeExecution]] =
    for {
      _ <- _reject_legacy_configuration
      profile <- _runtime_profile_c
      executions <- _managed_executions_c(profile, execution => _is_antigravity(execution), _.antigravityExecutionProfile)
    } yield executions

  private def _profile_executions_c(
    profile: AiRuntimeProfile,
    executionclass: AiExecutionClass
  ): Consequence[Vector[AiRuntimeExecution]] =
    for {
      primary <- profile.execution(executionclass) match {
        case Some(_) => _runtime_execution_c(profile, executionclass).map(Some(_))
        case None => Consequence.success(None)
      }
      fallback <- _runtime_fallback_execution_c(profile, executionclass)
    } yield primary.toVector ++ fallback.toVector

  private def _managed_executions_c(
    profile: AiRuntimeProfile,
    predicate: AiRuntimeExecution => Boolean,
    key: AiRuntimeExecution => String
  ): Consequence[Map[String, AiRuntimeExecution]] =
    for {
      defaults <- (profile.executions.keySet ++ profile.fallbackExecutions.keySet).toVector.foldLeft(
        Consequence.success(Vector.empty[AiRuntimeExecution])
      ) { (z, executionclass) =>
        z.flatMap(values => _profile_executions_c(profile, executionclass).map(values ++ _))
      }
      bindings <- _purpose_bound_executions_c(profile)
    } yield (defaults ++ bindings)
      .filter(predicate)
      .foldLeft(Map.empty[String, AiRuntimeExecution]) { (result, execution) =>
        result.updated(key(execution), execution)
      }

  private def _purpose_bound_executions_c(
    profile: AiRuntimeProfile
  ): Consequence[Vector[AiRuntimeExecution]] =
    _configured_purpose_binding_names.foldLeft(Consequence.success(Vector.empty[AiRuntimeExecution])) {
      (z, purpose) =>
        AiRuntimeProfileCatalog.standardPurpose(purpose) match {
          case Some(executionclass) =>
            z.flatMap(values =>
              _runtime_execution_c(profile, executionclass, Some(purpose)).map(values :+ _)
            )
          case None =>
            z
        }
    }

  /** Runtime-owned logical MCP requirements published through the CNCF Port. */
  def mcpClientRequirementsC: Consequence[Vector[McpClientRequirement]] =
    if (_selected_profile_name.isEmpty)
      Consequence.success(Vector.empty)
    else
      for {
        _ <- _reject_legacy_configuration
        profile <- _runtime_profile_c
        requirements <- profile.executions.keys.toVector.sortBy(_.id).foldLeft(
          Consequence.success(Vector.empty[McpClientRequirement])
        ) { (z, executionclass) =>
          for {
            values <- z
            execution <- _runtime_execution_c(profile, executionclass)
          } yield execution.mcpServerSet
            .map(id => values :+ McpClientRequirement(id))
            .getOrElse(values)
        }
      } yield requirements.distinct

  /** Runtime-owned in-process Operation tool requirements published separately from remote MCP. */
  def operationToolRequirementsC: Consequence[Vector[OperationToolRequirement]] =
    if (_selected_profile_name.isEmpty)
      Consequence.success(Vector.empty)
    else
      for {
        _ <- _reject_legacy_configuration
        profile <- _runtime_profile_c
        requirements <- profile.executions.keys.toVector.sortBy(_.id).foldLeft(
          Consequence.success(Vector.empty[OperationToolRequirement])
        ) { (z, executionclass) =>
          for {
            values <- z
            execution <- _runtime_execution_c(profile, executionclass)
          } yield execution.operationToolSet
            .map(id => values :+ OperationToolRequirement(id))
            .getOrElse(values)
        }
      } yield requirements.distinct

  def gemmaModelsC: Consequence[Option[Vector[String]]] =
    for {
      _ <- _reject_legacy_configuration
      profile <- _runtime_profile_c
      models <- {
        profile.executions.keys.toVector.foldLeft(Consequence.success(Vector.empty[String])) { (z, executionclass) =>
          z.flatMap { values =>
            _runtime_execution_c(profile, executionclass).map { execution =>
              if (_is_gemma(Some(execution.provider))) values :+ execution.model else values
            }
          }
        }.map(values => Option.when(values.nonEmpty)(values.distinct.sorted))
      }
    } yield models

  private def _resolve_runtime_requirement(
    requirement: AiRunnerRequirement
  ): Consequence[AiProfileResolution] =
    for {
      _ <- _reject_legacy_configuration
      _ <- _validate_application_configuration_c
      _ <- _reject_caller_selection(requirement)
      purpose <- requirement.purpose.map(_.trim).filter(_.nonEmpty) match {
        case Some(value) => Consequence.success(value)
        case None => Consequence.configurationInvalid("AI purpose is required")
      }
      runtimeprofile <- _runtime_profile_c
      identity <- _purpose_identity_c(purpose)
      execution <- _runtime_execution_c(
        runtimeprofile,
        identity.executionClass,
        Some(identity.standardPurpose)
      )
      baseprofile = _runtime_purpose_profile(identity, execution)
      basepolicy <- _purpose_policy(baseprofile)
      registrationprofile = identity.registration.map { value =>
        AiPurposeProfile.fromRegistration(identity.applicationPurpose, value.defaultPolicy)
      }.getOrElse(AiPurposeProfile(identity.applicationPurpose))
      registeredprofile = _inherit_purpose(baseprofile, registrationprofile)
      registeredpolicy <- _purpose_policy(registeredprofile)
      _ <- _validate_narrowing(
        AiProfileResolution(AiRunnerRequirement(), basepolicy),
        AiProfileResolution(AiRunnerRequirement(), registeredpolicy)
      )
      applicationprofile <- _application_purpose_profile_c(identity.applicationPurpose)
      _ <- _reject_application_selection(applicationprofile)
      effectiveprofile = _inherit_purpose(registeredprofile, applicationprofile)
      policy <- _purpose_policy(effectiveprofile)
      _ <- _validate_narrowing(
        AiProfileResolution(AiRunnerRequirement(), registeredpolicy),
        AiProfileResolution(AiRunnerRequirement(), policy)
      )
      rateschedule <- _rate_schedule_c(policy.rateSchedule)
      _ <- _validate_cost_policy(policy, rateschedule)
      effective = effectiveprofile.applyTo(requirement).copy(
        executionClass = Some(identity.executionClass)
      )
      _ <- _validate_runtime_execution(execution, effective)
      strategy <- _operational_strategy_c(
        runtimeprofile,
        identity,
        effectiveprofile,
        execution,
        rateschedule
      )
      _ <- _validate_gemma_tool_capability(execution, strategy)
    } yield AiProfileResolution(
      effective,
      policy,
      rateSchedule = rateschedule,
      applicationPurpose = Some(identity.applicationPurpose),
      effectiveStandardPurpose = Some(identity.standardPurpose),
      runtimeProfile = Some(runtimeprofile.name),
      effectiveExecutionClass = Some(identity.executionClass),
      runtimeExecution = Some(execution),
      operationalStrategy = strategy
    )

  private final case class _PurposeIdentity(
    applicationPurpose: String,
    standardPurpose: String,
    executionClass: AiExecutionClass,
    registration: Option[AiApplicationPurposeDefinition]
  )

  private def _purpose_identity_c(purpose: String): Consequence[_PurposeIdentity] = {
    val normalized = purpose.trim.toLowerCase(java.util.Locale.ROOT)
    catalog.findC(normalized).flatMap {
      case Some(registration) =>
        val standard = registration.standardPurpose
        AiRuntimeProfileCatalog.standardPurpose(standard) match {
          case Some(executionclass) =>
            Consequence.success(_PurposeIdentity(
              registration.name,
              standard,
              executionclass,
              Some(registration)
            ))
          case None =>
            Consequence.configurationInvalid(s"AI application purpose selects an unknown standard purpose: $standard")
        }
      case None =>
        AiRuntimeProfileCatalog.standardPurpose(normalized)
          .map(value => Consequence.success(_PurposeIdentity(normalized, normalized, value, None)))
          .getOrElse(Consequence.configurationInvalid(s"AI application purpose is not registered: $purpose"))
    }
  }

  private def _runtime_profile_c: Consequence[AiRuntimeProfile] =
    _selected_profile_name match {
      case Some(name) => AiRuntimeProfileCatalog.profile(name) match {
        case Some(profile) => Consequence.success(profile)
        case None => Consequence.configurationInvalid(s"AI runtime profile is not supported: $name")
      }
      case None => Consequence.configurationInvalid("AI runtime profile is required: textus.ai.profile")
    }

  private def _selected_profile_name: Option[String] =
    selectedprofile.orElse(_config_string(Vector("textus.ai.profile")))

  private[ai] def hiddenRoutingProfile: Option[AiPhase254RoutingConfig.HiddenProfile] =
    _selected_profile_name.flatMap(AiPhase254RoutingConfig.HiddenProfile.fromName)

  private def _is_gemma(provider: Option[String]): Boolean =
    provider.exists(_.trim.equalsIgnoreCase("gemma"))

  private def _is_claude(provider: Option[String]): Boolean =
    provider.exists(value => Set("claude", "claude-code").contains(value.trim.toLowerCase(java.util.Locale.ROOT)))

  private def _runtime_execution_c(
    profile: AiRuntimeProfile,
    executionclass: AiExecutionClass,
    standardpurpose: Option[String] = None
  ): Consequence[AiRuntimeExecution] =
    profile.execution(executionclass) match {
      case Some(default) =>
        val provider = _binding_string(standardpurpose, "provider", executionclass).getOrElse(default.provider)
        val mode = _binding_string(standardpurpose, "mode", executionclass).getOrElse(default.mode)
        val engine = _binding_string(standardpurpose, "engine", executionclass).getOrElse(default.engine)
        val model = _binding_string(standardpurpose, "model", executionclass).getOrElse(default.model)
        val reasoning = _binding_string(
          standardpurpose,
          "reasoning-level",
          executionclass,
          Vector("reasoningLevel")
        ).orElse(default.reasoningLevel)
        val toolsc = _binding_string(
          standardpurpose,
          "tools",
          executionclass,
          Vector("enabled-tools")
        ).map(_runtime_tools_c).getOrElse(Consequence.success(default.tools))
        val mcpserversetc = _execution_class_string(
          _execution_class_keys(executionclass.id, "mcp-server-set") ++
            _execution_class_keys(executionclass.id, "mcpServerSet")
        ) match {
          case Some(value) => McpServerSetId.parseC(value).map(Some(_))
          case None => Consequence.success(default.mcpServerSet)
        }
        val operationtoolsetc = _execution_class_string(
          _execution_class_keys(executionclass.id, "operation-tool-set") ++
            _execution_class_keys(executionclass.id, "operationToolSet")
        ) match {
          case Some(value) => OperationToolSetId.parseC(value).map(Some(_))
          case None => Consequence.success(default.operationToolSet)
        }
        for {
          tools <- toolsc
          mcpserverset <- mcpserversetc
          operationtoolset <- operationtoolsetc
          execution = default.copy(
            provider = provider,
            mode = mode,
            engine = engine,
            model = model,
            reasoningLevel = reasoning,
            tools = tools,
            mcpServerSet = mcpserverset,
            operationToolSet = operationtoolset,
            purposeBinding = standardpurpose.filter(_has_purpose_binding)
          )
        } yield execution
      case None =>
        Consequence.configurationInvalid(s"AI runtime profile '${profile.name}' has no execution class: ${executionclass.id}")
    }

  private def _binding_string(
    standardpurpose: Option[String],
    leaf: String,
    executionclass: AiExecutionClass,
    aliases: Vector[String] = Vector.empty
  ): Option[String] = {
    val leaves = leaf +: aliases
    val purposekeys = standardpurpose.toVector.flatMap { purpose =>
      leaves.flatMap(_purpose_binding_keys(purpose, _))
    }
    val classkeys = leaves.flatMap(_execution_class_keys(executionclass.id, _))
    _config_string(purposekeys).orElse(_execution_class_string(classkeys))
  }

  private def _runtime_tools_c(value: String): Consequence[Vector[AiTool]] = {
    val parsed = AiTool.parseResult(value)
    if (parsed.unknown.nonEmpty)
      Consequence.configurationInvalid(
        s"Unknown AI tools in runtime binding: ${parsed.unknown.mkString(",")}"
      )
    else
      Consequence.success(parsed.tools)
  }

  private def _operational_strategy_c(
    profile: AiRuntimeProfile,
    identity: _PurposeIdentity,
    purposeProfile: AiPurposeProfile,
    primary: AiRuntimeExecution,
    primaryRateSchedule: Option[AiRateSchedule]
  ): Consequence[Option[AiOperationalStrategy]] = {
    val kindc = purposeProfile.operationalStrategy match {
      case Some(value) => AiOperationalStrategyKind.parseC(value).map(Some(_))
      case None => Consequence.success(profile.operationalStrategy(identity.standardPurpose))
    }
    for {
      kind <- kindc
      result <- kind match {
        case None => Consequence.success(None)
        case Some(value) =>
          for {
            _ <- if (
              value == AiOperationalStrategyKind.PromptGrounded ||
              _is_gemma(Some(primary.provider))
            ) Consequence.unit
              else Consequence.configurationInvalid(
                s"AI operational strategy requires a Gemma primary execution: ${profile.name}"
              )
            maxrepairs <- _bounded_int(
              _execution_class_string(_execution_class_keys(identity.executionClass.id, "strategy-max-repairs"))
                .orElse(Some(profile.maxRepairs.toString)),
              "strategy-max-repairs",
              identity.applicationPurpose,
              0,
              3
            ).map(_.getOrElse(0))
            maxattempts <- _bounded_int(
              _execution_class_string(_execution_class_keys(identity.executionClass.id, "strategy-max-provider-attempts"))
                .orElse(Some(profile.maxProviderAttempts.toString)),
              "strategy-max-provider-attempts",
              identity.applicationPurpose,
              1,
              2
            ).map(_.getOrElse(1))
            fallback <- _runtime_fallback_execution_c(profile, identity.executionClass)
            fallbackratescheduleid <- _policy_id(
              _execution_class_string(_execution_class_keys(
                identity.executionClass.id,
                "fallback-rate-schedule"
              )),
              "fallback-rate-schedule",
              identity.applicationPurpose
            )
            fallbackrateschedule <- _rate_schedule_c(fallbackratescheduleid)
            _ <- if (maxattempts == 1 || fallback.nonEmpty) Consequence.unit
              else Consequence.configurationInvalid(
                s"AI operational strategy requires a configured commercial fallback: ${profile.name}"
              )
            _ <- if (maxattempts == 1 || fallback.forall(value => !_is_gemma(Some(value.provider))))
              Consequence.unit
            else Consequence.configurationInvalid(
              s"AI operational strategy commercial fallback may not select Gemma: ${profile.name}"
            )
            _ <- if (
              maxattempts == 1 ||
              fallback.isEmpty ||
              primaryRateSchedule.isEmpty ||
              fallbackrateschedule.nonEmpty
            ) Consequence.unit
            else Consequence.configurationInvalid(
              s"AI operational strategy with cost accounting requires fallback-rate-schedule: ${profile.name}"
            )
            acceptance <- purposeProfile.acceptanceOperation match {
              case Some(operation) => _policy_id(
                Some(operation), "acceptance-operation", identity.applicationPurpose
              )
              case None => Consequence.success(None)
            }
          } yield Some(AiOperationalStrategy(
            value,
            primary,
            fallback,
            fallbackrateschedule,
            maxrepairs,
            maxattempts,
            acceptance
          ))
      }
    } yield result
  }

  private def _runtime_fallback_execution_c(
    profile: AiRuntimeProfile,
    executionclass: AiExecutionClass
  ): Consequence[Option[AiRuntimeExecution]] =
    profile.fallbackExecution(executionclass) match {
      case None => Consequence.success(None)
      case Some(default) =>
        val provider = _execution_class_string(
          _execution_class_keys(executionclass.id, "fallback-provider")
        ).getOrElse(default.provider)
        val mode = _execution_class_string(
          _execution_class_keys(executionclass.id, "fallback-mode")
        ).getOrElse(default.mode)
        val engine = _execution_class_string(
          _execution_class_keys(executionclass.id, "fallback-engine")
        ).getOrElse(default.engine)
        val model = _execution_class_string(
          _execution_class_keys(executionclass.id, "fallback-model")
        ).getOrElse(default.model)
        val reasoning = _execution_class_string(
          _execution_class_keys(executionclass.id, "fallback-reasoning-level")
        ).orElse(default.reasoningLevel)
        Consequence.success(Some(default.copy(
          provider = provider,
          mode = mode,
          engine = engine,
          model = model,
          reasoningLevel = reasoning
        )))
    }

  private def _runtime_purpose_profile(
    identity: _PurposeIdentity,
    execution: AiRuntimeExecution
  ): AiPurposeProfile =
    AiPurposeProfile(
      purpose = identity.standardPurpose,
      executionClass = Some(identity.executionClass.id),
      provider = Some(execution.provider),
      mode = Some(execution.mode),
      engine = Some(execution.engine),
      model = Some(execution.model),
      tools = (execution.tools ++ AiRuntimeProfileCatalog.requiredTools(identity.standardPurpose)).distinct,
      maxInputTokens = _execution_class_string(_execution_class_keys(identity.executionClass.id, "max-input-tokens")),
      maxOutputTokens = _execution_class_string(_execution_class_keys(identity.executionClass.id, "max-output-tokens")),
      maxReasoningTokens = _execution_class_string(_execution_class_keys(identity.executionClass.id, "max-reasoning-tokens")),
      maxCostMicrounits = _execution_class_string(_execution_class_keys(identity.executionClass.id, "max-cost-microunits")),
      rateSchedule = _execution_class_string(_execution_class_keys(identity.executionClass.id, "rate-schedule")),
      timeoutSeconds = _execution_class_string(_execution_class_keys(identity.executionClass.id, "timeout-seconds")),
      recordRetryLimit = _execution_class_string(_execution_class_keys(identity.executionClass.id, "record-retry-limit")),
      maxConcurrent = _execution_class_string(_execution_class_keys(identity.executionClass.id, "max-concurrent"))
    )

  private def _application_purpose_profile_c(
    purpose: String
  ): Consequence[AiPurposeProfile] =
    Consequence.success(AiPurposeProfile(
      purpose = purpose,
      maxInputTokens = _config_string(_application_purpose_keys(purpose, "max-input-tokens")),
      maxOutputTokens = _config_string(_application_purpose_keys(purpose, "max-output-tokens")),
      maxReasoningTokens = _config_string(_application_purpose_keys(purpose, "max-reasoning-tokens")),
      maxCostMicrounits = _config_string(_application_purpose_keys(purpose, "max-cost-microunits")),
      rateSchedule = _config_string(_application_purpose_keys(purpose, "rate-schedule")),
      timeoutSeconds = _config_string(_application_purpose_keys(purpose, "timeout-seconds")),
      recordRetryLimit = _config_string(_application_purpose_keys(purpose, "record-retry-limit")),
      maxConcurrent = _config_string(_application_purpose_keys(purpose, "max-concurrent")),
      outputSchemaId = _config_string(_application_purpose_keys(purpose, "output-schema-id")),
      promptContractId = _config_string(_application_purpose_keys(purpose, "prompt-contract-id")),
      operationalStrategy = _config_string(_application_purpose_keys(purpose, "operational-strategy")),
      acceptanceOperation = _config_string(_application_purpose_keys(purpose, "acceptance-operation"))
    ))

  private def _reject_caller_selection(requirement: AiRunnerRequirement): Consequence[Unit] =
    if (
      requirement.provider.nonEmpty ||
      requirement.mode.nonEmpty ||
      requirement.engine.nonEmpty ||
      requirement.model.nonEmpty ||
      requirement.executionClass.nonEmpty ||
      requirement.tools.nonEmpty
    )
      Consequence.configurationInvalid("AI callers may select only an application purpose")
    else
      Consequence.unit

  private def _reject_application_selection(profile: AiPurposeProfile): Consequence[Unit] =
    if (
      profile.provider.nonEmpty ||
      profile.mode.nonEmpty ||
      profile.engine.nonEmpty ||
      profile.model.nonEmpty ||
      profile.executionClass.nonEmpty ||
      profile.tools.nonEmpty
    )
      Consequence.configurationInvalid("AI application purpose may not select runtime execution settings")
    else
      Consequence.unit

  private def _validate_runtime_execution(
    execution: AiRuntimeExecution,
    requirement: AiRunnerRequirement
  ): Consequence[Unit] =
    if (_is_codex(Some(execution.provider)) && !execution.reasoningLevel.forall(_is_codex_reasoning_level))
      Consequence.configurationInvalid(s"Codex runtime profile has an unsupported reasoning-level: ${execution.executionClass.id}")
    else if (
      _is_codex(Some(execution.provider)) &&
      execution.tools.contains(AiTool.UrlContext) &&
      !execution.tools.contains(AiTool.WebSearch)
    )
      Consequence.configurationInvalid("Codex URL context requires the web_search capability")
    else if (requirement.provider.isEmpty)
      Consequence.configurationInvalid("AI runtime profile did not select a provider")
    else
      Consequence.unit

  private def _validate_gemma_tool_capability(
    execution: AiRuntimeExecution,
    strategy: Option[AiOperationalStrategy]
  ): Consequence[Unit] =
    if (
      _is_gemma(Some(execution.provider)) &&
      (execution.mcpServerSet.nonEmpty || execution.operationToolSet.nonEmpty) &&
      !strategy.exists(_.kind == AiOperationalStrategyKind.PromptGrounded) &&
      !_is_gemma_tool_capable_model(execution.model)
    )
      Consequence.configurationInvalid(
        s"Gemma native MCP/Operation tool execution requires an admitted tool-capable Ollama model: ${execution.executionClass.id}"
      )
    else
      Consequence.unit

  private def _is_gemma_tool_capable_model(model: String): Boolean = {
    val normalized = Option(model).map(_.trim.toLowerCase(java.util.Locale.ROOT)).getOrElse("")
    _ollama_tool_capable_models.exists { candidate =>
      normalized == candidate || normalized.startsWith(s"$candidate:")
    }
  }

  // Operators may admit a tested local model while the shipped safe default is FunctionGemma.
  private def _ollama_tool_capable_models: Set[String] =
    _config_string(Vector(
      "textus.ai.ollama.tool-capable-models",
      "textus.ai.ollama.toolCapableModels"
    )).map(_.split(",").iterator.map(_.trim.toLowerCase(java.util.Locale.ROOT)).filter(_.nonEmpty).toSet)
      .filter(_.nonEmpty)
      .getOrElse(Set("functiongemma"))

  private def _reject_legacy_configuration: Consequence[Unit] = {
    val keys = configuration.toVector.flatMap(_.configuration.values.keys)
    val legacy = keys.find { key =>
      Vector(
        "textus.ai.model-profiles.",
        "textus.ai.model-profile.",
        "textus.ai.modelProfiles.",
        "textus.runtime.ai.model-profiles.",
        "textus.runtime.ai.modelProfiles.",
        "cncf.ai.model-profiles.",
        "cncf.runtime.ai.model-profiles.",
        "textus.ai.generic-purposes.",
        "textus.ai.genericPurposes.",
        "textus.runtime.ai.generic-purposes.",
        "textus.runtime.ai.genericPurposes.",
        "cncf.ai.generic-purposes.",
        "cncf.runtime.ai.generic-purposes.",
        "textus.ai.levels.",
        "textus.ai.logical-levels.",
        "textus.runtime.ai.levels.",
        "textus.runtime.ai.logical-levels.",
        "cncf.ai.levels.",
        "cncf.runtime.ai.levels."
      ).exists(key.startsWith) ||
        key.contains(".model-profile") ||
        key.contains(".modelProfile") ||
        key.contains(".base-purpose") ||
        key.contains(".basePurpose") ||
        key.endsWith(".level")
    }
    val standardpurpose = keys.find(_.startsWith("textus.ai.purposes."))
    val invalidpurposebinding = keys.find(_is_invalid_purpose_binding_key)
    val invalidapplication = keys.find(_is_invalid_application_purpose_key)
    legacy match {
      case Some(key) => Consequence.configurationInvalid(s"Legacy AI configuration is not supported: $key")
      case None => standardpurpose match {
        case Some(key) => Consequence.configurationInvalid(s"Standard AI purposes are runtime-owned and may not be configured: $key")
        case None => invalidpurposebinding match {
          case Some(key) => Consequence.configurationInvalid(s"Invalid AI purpose runtime binding: $key")
          case None => invalidapplication match {
            case Some(key) => Consequence.configurationInvalid(s"AI application purpose may not configure this key: $key")
            case None => Consequence.unit
          }
        }
      }
    }
  }

  private def _is_invalid_purpose_binding_key(key: String): Boolean = {
    val prefix = "textus.ai.purpose-bindings."
    val permitted = Set(
      "provider",
      "mode",
      "engine",
      "model",
      "reasoning-level",
      "reasoningLevel",
      "tools",
      "enabled-tools"
    )
    val parts = key.drop(prefix.length).split("\\.").filter(_.nonEmpty)
    key.startsWith(prefix) && parts.length >= 2 && (
      !AiRuntimeProfileCatalog.standardPurpose(parts.head).isDefined ||
        !permitted.contains(parts.last)
    )
  }

  private def _has_purpose_binding(purpose: String): Boolean =
    _configured_purpose_binding_names.contains(purpose)

  private def _configured_purpose_binding_names: Vector[String] = {
    val prefix = "textus.ai.purpose-bindings."
    configuration.toVector.flatMap(_.configuration.values.keys).flatMap { key =>
      Option.when(key.startsWith(prefix)) {
        key.drop(prefix.length).split("\\.").headOption.getOrElse("").trim.toLowerCase(java.util.Locale.ROOT)
      }
    }.filter(_.nonEmpty).distinct.sorted
  }

  private def _is_invalid_application_purpose_key(key: String): Boolean = {
    val prefix = "textus.ai.application-purposes."
    val permitted = Set(
      "max-input-tokens",
      "max-output-tokens",
      "max-reasoning-tokens",
      "max-cost-microunits",
      "rate-schedule",
      "timeout-seconds",
      "record-retry-limit",
      "max-concurrent",
      "output-schema-id",
      "prompt-contract-id",
      "operational-strategy",
      "acceptance-operation"
    )
    val parts = key.drop(prefix.length).split("\\.").filter(_.nonEmpty)
    key.startsWith(prefix) && parts.length >= 2 && !permitted.contains(parts.last)
  }

  private def _validate_application_configuration_c: Consequence[Unit] =
    catalog.definitionsC.flatMap { definitions =>
      val registered = definitions.map(_.name).toSet
      _configured_application_purposes.find(name => !registered.contains(name)) match {
        case Some(name) =>
          Consequence.configurationInvalid(
            s"AI application-purpose configuration does not register a purpose: $name"
          )
        case None =>
          Consequence.unit
      }
    }

  private def _inherit_purpose(
    base: AiPurposeProfile,
    application: AiPurposeProfile
  ): AiPurposeProfile =
    application.copy(
      executionClass = application.executionClass.orElse(base.executionClass),
      provider = application.provider.orElse(base.provider),
      mode = application.mode.orElse(base.mode),
      engine = application.engine.orElse(base.engine),
      model = application.model.orElse(base.model),
      tools = if (application.tools.nonEmpty) application.tools else base.tools,
      maxInputTokens = application.maxInputTokens.orElse(base.maxInputTokens),
      maxOutputTokens = application.maxOutputTokens.orElse(base.maxOutputTokens),
      maxReasoningTokens = application.maxReasoningTokens.orElse(base.maxReasoningTokens),
      maxCostMicrounits = application.maxCostMicrounits.orElse(base.maxCostMicrounits),
      rateSchedule = application.rateSchedule.orElse(base.rateSchedule),
      timeoutSeconds = application.timeoutSeconds.orElse(base.timeoutSeconds),
      recordRetryLimit = application.recordRetryLimit.orElse(base.recordRetryLimit),
      maxConcurrent = application.maxConcurrent.orElse(base.maxConcurrent),
      outputSchemaId = application.outputSchemaId.orElse(base.outputSchemaId),
      promptContractId = application.promptContractId.orElse(base.promptContractId),
      operationalStrategy = application.operationalStrategy.orElse(base.operationalStrategy),
      acceptanceOperation = application.acceptanceOperation.orElse(base.acceptanceOperation)
    )

  private def _validate_narrowing(
    base: AiProfileResolution,
    application: AiProfileResolution
  ): Consequence[Unit] =
    if (!_is_narrower_policy(base.policy, application.policy))
      Consequence.configurationInvalid("AI application purpose may not broaden inherited execution policy")
    else
      Consequence.unit

  private def _is_narrower_policy(
    base: AiPurposePolicy,
    application: AiPurposePolicy
  ): Boolean =
    _at_most(application.maxInputTokens, base.maxInputTokens) &&
      _at_most(application.maxOutputTokens, base.maxOutputTokens) &&
      _at_most(application.maxReasoningTokens, base.maxReasoningTokens) &&
      _at_most(application.maxCostMicrounits, base.maxCostMicrounits) &&
      _same_or_added(application.rateSchedule, base.rateSchedule) &&
      _at_most(application.timeoutSeconds, base.timeoutSeconds) &&
      _at_most(application.recordRetryLimit, base.recordRetryLimit) &&
      _at_most(application.maxConcurrent, base.maxConcurrent) &&
      _same_or_added(application.outputSchemaId, base.outputSchemaId) &&
      _same_or_added(application.promptContractId, base.promptContractId)

  private def _at_most[A: Ordering](application: Option[A], base: Option[A]): Boolean =
    (application, base) match {
      case (_, None) => true
      case (Some(value), Some(limit)) => summon[Ordering[A]].lteq(value, limit)
      case (None, Some(_)) => false
    }

  private def _same_or_added(application: Option[String], base: Option[String]): Boolean =
    base.forall(value => application.contains(value))

  private def _is_codex(provider: Option[String]): Boolean =
    provider.exists { value =>
      value.trim.equalsIgnoreCase("codex") || value.trim.equalsIgnoreCase("codex-cli")
    }

  private def _is_antigravity(execution: AiRuntimeExecution): Boolean =
    execution.engine.trim.equalsIgnoreCase("antigravity-cli")

  private def _is_codex_reasoning_level(value: String): Boolean =
    Set("minimal", "low", "medium", "high", "xhigh").contains(
      value.trim.toLowerCase(java.util.Locale.ROOT)
    )

  private def _rate_schedule_c(
    id: Option[String]
  ): Consequence[Option[AiRateSchedule]] =
    id match {
      case Some(value) => _resolve_rate_schedule_c(value).map(Some(_))
      case None => Consequence.success(None)
    }

  private def _resolve_rate_schedule_c(id: String): Consequence[AiRateSchedule] =
    for {
      input <- _rate_value_c(id, "input-microunits-per-million-tokens")
      cached <- _rate_value_c(id, "cached-input-microunits-per-million-tokens")
      output <- _rate_value_c(id, "output-microunits-per-million-tokens")
      reasoning <- _rate_value_c(id, "reasoning-microunits-per-million-tokens")
    } yield AiRateSchedule(id, input, cached, output, reasoning)

  private def _rate_value_c(id: String, leaf: String): Consequence[Long] =
    _config_string(_rate_schedule_keys(id, leaf)) match {
      case Some(raw) if raw.toLongOption.exists(_ >= 0) => Consequence.success(raw.toLong)
      case _ => Consequence.configurationInvalid(s"Invalid AI rate schedule $leaf: $id")
    }

  private def _validate_cost_policy(
    policy: AiPurposePolicy,
    schedule: Option[AiRateSchedule]
  ): Consequence[Unit] =
    (policy.maxCostMicrounits, schedule) match {
      case (Some(_), None) =>
        Consequence.configurationInvalid("AI cost budget requires an operator rate schedule")
      case _ => Consequence.unit
    }

  private def _purpose_policy(
    profile: AiPurposeProfile
  ): Consequence[AiPurposePolicy] =
    for {
      maxinputtokens <- _positive_int(profile.maxInputTokens, "max-input-tokens", profile.purpose)
      maxtokens <- _positive_int(profile.maxOutputTokens, "max-output-tokens", profile.purpose)
      maxreasoningtokens <- _positive_int(profile.maxReasoningTokens, "max-reasoning-tokens", profile.purpose)
      maxcostmicrounits <- _positive_long(profile.maxCostMicrounits, "max-cost-microunits", profile.purpose)
      rateschedule <- _policy_id(profile.rateSchedule, "rate-schedule", profile.purpose)
      timeoutseconds <- _positive_long(profile.timeoutSeconds, "timeout-seconds", profile.purpose)
      retrylimit <- _bounded_int(profile.recordRetryLimit, "record-retry-limit", profile.purpose, 0, 3)
      maxconcurrent <- _positive_int(profile.maxConcurrent, "max-concurrent", profile.purpose)
      concurrencyscope <- _concurrency_scope_c(profile.purpose, maxconcurrent)
      outputschemaid <- _policy_id(profile.outputSchemaId, "output-schema-id", profile.purpose)
      promptcontractid <- _policy_id(profile.promptContractId, "prompt-contract-id", profile.purpose)
    } yield AiPurposePolicy(
      maxInputTokens = maxinputtokens,
      maxOutputTokens = maxtokens,
      maxReasoningTokens = maxreasoningtokens,
      maxCostMicrounits = maxcostmicrounits,
      rateSchedule = rateschedule,
      timeoutSeconds = timeoutseconds,
      recordRetryLimit = retrylimit,
      maxConcurrent = maxconcurrent,
      concurrencyScope = concurrencyscope,
      outputSchemaId = outputschemaid,
      promptContractId = promptcontractid
    )

  private def _concurrency_scope_c(
    purpose: String,
    maxconcurrent: Option[Int]
  ): Consequence[Option[ConcurrencyScopeId]] =
    maxconcurrent match {
      case Some(_) =>
        ConcurrencyScopeId.parseC(purpose).map(Some(_))
      case None =>
        Consequence.success(None)
    }

  private def _positive_int(
    value: Option[String],
    label: String,
    purpose: String
  ): Consequence[Option[Int]] =
    value match {
      case Some(raw) =>
        raw.toIntOption.filter(_ > 0) match {
          case Some(parsed) => Consequence.success(Some(parsed))
          case None => Consequence.configurationInvalid(s"Invalid AI purpose $label for $purpose")
        }
      case None => Consequence.success(None)
    }

  private def _positive_long(
    value: Option[String],
    label: String,
    purpose: String
  ): Consequence[Option[Long]] =
    value match {
      case Some(raw) =>
        raw.toLongOption.filter(_ > 0) match {
          case Some(parsed) => Consequence.success(Some(parsed))
          case None => Consequence.configurationInvalid(s"Invalid AI purpose $label for $purpose")
        }
      case None => Consequence.success(None)
    }

  private def _bounded_int(
    value: Option[String],
    label: String,
    purpose: String,
    minimum: Int,
    maximum: Int
  ): Consequence[Option[Int]] =
    value match {
      case Some(raw) =>
        raw.toIntOption.filter(value => value >= minimum && value <= maximum) match {
          case Some(parsed) => Consequence.success(Some(parsed))
          case None => Consequence.configurationInvalid(s"Invalid AI purpose $label for $purpose")
        }
      case None => Consequence.success(None)
    }

  private def _policy_id(
    value: Option[String],
    label: String,
    purpose: String
  ): Consequence[Option[String]] =
    value match {
      case Some(raw) if raw.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}") =>
        Consequence.success(Some(raw))
      case Some(_) =>
        Consequence.configurationInvalid(s"Invalid AI purpose $label for $purpose")
      case None =>
        Consequence.success(None)
    }

  private def _application_purpose_keys(
    purpose: String,
    leaf: String
  ): Vector[String] =
    Vector(
      s"textus.ai.application-purposes.$purpose.$leaf"
    )

  private def _execution_class_keys(
    executionclass: String,
    leaf: String
  ): Vector[String] =
    Vector(
      s"textus.ai.execution-classes.$executionclass.$leaf",
      s"textus.ai.executionClasses.$executionclass.$leaf",
      s"textus.runtime.ai.execution-classes.$executionclass.$leaf",
      s"cncf.ai.execution-classes.$executionclass.$leaf",
      s"cncf.runtime.ai.execution-classes.$executionclass.$leaf"
    )

  private def _purpose_binding_keys(
    purpose: String,
    leaf: String
  ): Vector[String] =
    Vector(
      s"textus.ai.purpose-bindings.$purpose.$leaf"
    )

  private def _rate_schedule_keys(
    schedule: String,
    leaf: String
  ): Vector[String] =
    Vector(
      s"textus.ai.rate-schedules.$schedule.$leaf",
      s"textus.ai.rateSchedules.$schedule.$leaf",
      s"textus.runtime.ai.rate-schedules.$schedule.$leaf",
      s"cncf.ai.rate-schedules.$schedule.$leaf",
      s"cncf.runtime.ai.rate-schedules.$schedule.$leaf"
    )

  private def _config_string(
    keys: Vector[String]
  ): Option[String] =
    configuration.flatMap { resolved =>
      keys.iterator
        .flatMap(key => scala.util.Try(RuntimeConfig.getString(resolved, key)).toOption.flatten)
        .find(_.trim.nonEmpty)
        .map(_.trim)
    }

  /*
   * Execution-class values are already resolved by the typed CNCF route. This
   * parser-only projection must never reopen ambient RuntimeConfig sources.
   */
  private def _execution_class_string(
    keys: Vector[String]
  ): Option[String] =
    configuration.flatMap { resolved =>
      keys.iterator
        .flatMap(key => resolved.configuration.string(key))
        .find(_.trim.nonEmpty)
        .map(_.trim)
    }


  def concurrencyAdmissionC: Consequence[Option[ScopedConcurrencyAdmission]] =
    concurrencyAdmissionWithScopesC.map(_.map(_._1))

  private[textus] def concurrencyAdmissionWithScopesC: Consequence[Option[(ScopedConcurrencyAdmission, Set[ConcurrencyScopeId])]] =
    _runtime_concurrency_grants_c.flatMap { grants =>
      if (grants.nonEmpty)
        ScopedConcurrencyAdmission.createC(grants).map { admission =>
          Some(admission -> grants.map(_.scope).toSet)
        }
      else
        Consequence.success(None)
    }

  private def _runtime_concurrency_grants_c: Consequence[Vector[ConcurrencyGrant]] =
    _application_concurrency_purposes_c.flatMap { purposes =>
      purposes.foldLeft(Consequence.success(Vector.empty[ConcurrencyGrant])) { (z, purpose) =>
        z.flatMap { grants =>
          _resolve_runtime_requirement(AiRunnerRequirement(purpose = Some(purpose), purposeRequired = true)).map { resolution =>
            (resolution.policy.concurrencyScope, resolution.policy.maxConcurrent) match {
              case (Some(scope), Some(limit)) => grants :+ ConcurrencyGrant(scope, limit)
              case _ => grants
            }
          }
        }
      }
    }

  private def _application_concurrency_purposes_c: Consequence[Vector[String]] =
    catalog.definitionsC.map { definitions =>
      (definitions.collect {
        case value if value.defaultPolicy.maxConcurrent.nonEmpty => value.name
      } ++ _configured_application_concurrency_purposes).distinct.sorted
    }

  private def _configured_application_purposes: Vector[String] =
    configuration.toVector
      .flatMap(_.configuration.values.keys)
      .flatMap { key =>
        val prefix = "textus.ai.application-purposes."
        Option.when(key.startsWith(prefix)) {
          key.drop(prefix.length).split("\\.").dropRight(1).mkString(".").trim.toLowerCase(java.util.Locale.ROOT)
        }
      }
      .filter(_.nonEmpty)
      .distinct
      .sorted

  private def _configured_application_concurrency_purposes: Vector[String] =
    configuration.toVector
      .flatMap(_.configuration.values.keys)
      .flatMap { key =>
        val prefix = "textus.ai.application-purposes."
        val suffix = ".max-concurrent"
        Option.when(key.startsWith(prefix) && key.endsWith(suffix)) {
          key.drop(prefix.length).dropRight(suffix.length).trim.toLowerCase(java.util.Locale.ROOT)
        }
      }
      .filter(_.nonEmpty)
      .distinct
      .sorted


}

private[textus] object AiProfileConfig {
  private lazy val _standard_thinking_definitions_c: Consequence[Map[String, String]] = Consequence.run {
    val path = "textus-ai-thinking-models-2026-12-01.json"
    Option(getClass.getClassLoader.getResourceAsStream(path)) match {
      case None => Consequence.configurationInvalid(s"Missing standard AI thinking-model definitions: $path")
      case Some(stream) =>
        val content = scala.util.Using.resource(stream)(value =>
          new String(value.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8))
        io.circe.parser.decode[Map[String, String]](content).fold(
          _ => Consequence.configurationInvalid(s"Invalid standard AI thinking-model definitions: $path"),
          Consequence.success)
    }
  }

  val empty: AiProfileConfig = new AiProfileConfig(None)

  def fromConfiguration(
    configuration: Option[ResolvedConfiguration],
    catalog: AiApplicationPurposeCatalog = AiApplicationPurposeCatalog.empty,
    selectedprofile: Option[String] = None
  ): AiProfileConfig =
    new AiProfileConfig(configuration, catalog, selectedprofile)
}

/** Explicit host-only qualifications for the Phase 25.4 bounded route. */
private[ai] object AiPhase254RoutingConfig {
  import AiDispatchContract.WorkKind

  private val _oss_model = "gpt-oss:20b"
  val ossThinkingLevels: Vector[String] = Vector("low", "medium", "high")

  final case class Model(model: String, think: io.circe.Json, workKinds: Set[WorkKind],
    reasoning: Set[String], capabilities: Set[String], maxInputBytes: Int)
  final case class Value(localModels: Vector[Model], localTimeout: Long, dailyTimeout: Long,
    monthlyTimeout: Long, dailyPreferredModel: Option[String]) {
    def withOssThinkingLevel(level: String): Value =
      copy(localModels = localModels.map { model =>
        if (model.model == _oss_model) model.copy(think = io.circe.Json.fromString(level))
        else model
      })
  }

  enum HiddenProfile(val id: String, val allowsOpenAi: Boolean) {
    case MiniLocal extends HiddenProfile("mini-local", false)
    case MiniFull extends HiddenProfile("mini-full", true)
    case MiniApi extends HiddenProfile("mini-api", true)
    case AirFull extends HiddenProfile("air-full", true)
    case AirLocalClaude extends HiddenProfile("air-local-claude", false)

    lazy val routing: Option[Value] =
      if (this == AirLocalClaude) AirFull.routing else _load(id)
  }

  object HiddenProfile {
    def fromName(name: String): Option[HiddenProfile] =
      values.find(_.id == name.trim.toLowerCase(java.util.Locale.ROOT))
  }

  private def _load(id: String): Option[Value] =
    Option(getClass.getClassLoader.getResourceAsStream(s"textus-ai-$id-routing.json")).flatMap { stream =>
      scala.util.Using(stream)(value =>
        new String(value.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)).toOption.flatMap(parse)
    }

  def parse(raw: String): Option[Value] = try {
    val root = io.circe.parser.parse(raw).toOption.get
    val obj = root.asObject.get
    if (!Set("localModels", "routeTimeoutMillis").subsetOf(obj.keys.toSet) ||
        !(obj.keys.toSet -- Set("localModels", "routeTimeoutMillis", "dailyPreferredModel")).isEmpty) return None
    val cursor = root.hcursor
    val timeout = cursor.downField("routeTimeoutMillis")
    if (timeout.focus.flatMap(_.asObject).map(_.keys.toSet) != Some(Set("local", "daily", "monthly"))) return None
    def bound(key: String): Long = timeout.get[Long](key).toOption.filter(n => n > 0 && n <= AiTaskDeadline.maxMillis).get
    def names(c: io.circe.HCursor, key: String): Set[String] = {
      val values = c.get[Vector[String]](key).toOption.get
      if (values.isEmpty || values.distinct.size != values.size || !values.forall(_.matches("[a-z0-9]+(?:-[a-z0-9]+)*"))) throw new IllegalArgumentException(key)
      values.toSet
    }
    val models = cursor.get[Vector[io.circe.Json]]("localModels").toOption.get.map { value =>
      val m = value.hcursor
      if (value.asObject.map(_.keys.toSet) != Some(Set("model", "think", "workKinds", "reasoning", "capabilities", "maxInputBytes"))) throw new IllegalArgumentException("model fields")
      val id = m.get[String]("model").toOption.get
      val think = m.downField("think").focus.get
      val kinds = names(m, "workKinds").map(value =>
        WorkKind.fromWire(value).getOrElse(throw new IllegalArgumentException("Unknown local model work kind")))
      val levels = names(m, "reasoning")
      val capabilities = names(m, "capabilities")
      val max = m.get[Int]("maxInputBytes").toOption.filter(n => n > 0 && n <= 100000).get
      if (!capabilities.contains("structured-record")) throw new IllegalArgumentException("structured record capability")
      if (id == "qwen3.5:4b") {
        if (think != io.circe.Json.False || !kinds.subsetOf(Set(WorkKind.Classification, WorkKind.Extraction))) throw new IllegalArgumentException("qwen qualification")
      } else if (id == _oss_model) {
        if (!think.asString.exists(ossThinkingLevels.contains) || kinds.contains(WorkKind.StrategicDesign))
          throw new IllegalArgumentException("oss qualification")
      } else throw new IllegalArgumentException("unqualified local model")
      Model(id, think, kinds, levels, capabilities, max)
    }
    if (models.map(_.model).distinct.size != models.size) return None
    val preferred = if (obj.contains("dailyPreferredModel")) Some(cursor.get[String]("dailyPreferredModel").toOption.filter(_ == "gpt-5.6-terra").get) else None
    Some(Value(models, bound("local"), bound("daily"), bound("monthly"), preferred))
  } catch { case scala.util.control.NonFatal(_) => None }
}
