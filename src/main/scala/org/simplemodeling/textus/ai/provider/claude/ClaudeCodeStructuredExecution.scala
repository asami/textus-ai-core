package org.simplemodeling.textus.ai.provider.claude

import io.circe.Json
import io.circe.jawn.JawnParser
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import org.goldenport.Consequence
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.processexecution.*
import org.goldenport.cncf.spi.ai.runner.{AiRecordRequest, AiRecordResponse}
import org.goldenport.cncf.unitofwork.UnitOfWorkOp
import org.goldenport.configuration.{ConfigurationOrigin, ConfigurationValue, ResolvedConfiguration}
import org.goldenport.record.Record
import org.simplemodeling.textus.ai.runtime.{AiStructuredOutputSchema, AiWorkRouting}
import scala.util.Try

/** Shared, no-tools Claude Code execution through the CNCF AI runner.
  * @since   Dec. 16, 2026
  * @version Dec. 16, 2026
  */
object ClaudeCodeStructuredExecution {
  val contract = "textus-ai.claude-structured.v1"
  val largeContract = "textus-ai.claude-large-review.v1"
  val largeWorkOrderContract = "textus-ai.claude-large-work-order.v1"
  val largeProcessCapability = "textus-ai-claude-large-review-v1"
  val largeInputBytes = 2097152
  private val _executable_key = "textus.ai.claude-code.executable"
  private val _legacy_key = "sm-workflow.claude-code.executable"
  private val _capability = "textus-ai-claude-no-tools-v1"
  private val _legacy_capability = "sm-workflow-claude-code-no-tools-v1"
  private val _executable_keys = Vector(_executable_key, _legacy_key)
  private val _parser = JawnParser(allowDuplicateKeys = false)
  private val _limits = ProcessExecutionLimits(
    launchTimeoutMillis = Some(10000), executionTimeoutMillis = Some(180000), terminationGraceMillis = Some(1000),
    stdinBytes = Some(524288), stdoutBytes = Some(1048576), stderrBytes = Some(65536),
    argumentCount = Some(1), argumentBytes = Some(1), artifactCount = Some(1), artifactBytes = Some(1),
    workAreaBytes = Some(4194304))

  private[ai] def usesHomeExecutable(configuration: Option[ResolvedConfiguration]): Boolean =
    _configured_key(configuration).nonEmpty

  private def _configured_key(configuration: Option[ResolvedConfiguration]): Option[String] =
    _executable_keys.find(key => configuration.exists(_.configuration.values.contains(key)))

  def runC(request: AiRecordRequest, configuration: Option[ResolvedConfiguration])
      (using context: ExecutionContext): Consequence[AiRecordResponse] = _run_c(request, configuration, false)

  private[ai] def runLargeC(request: AiRecordRequest, configuration: Option[ResolvedConfiguration])
      (using context: ExecutionContext): Consequence[AiRecordResponse] = _run_c(request, configuration, true)

  private def _run_c(request: AiRecordRequest, configuration: Option[ResolvedConfiguration], large: Boolean)
      (using context: ExecutionContext): Consequence[AiRecordResponse] = for {
    operation <- request.metadata.get("ai.task.operation").filter(Set("preflight", "execute"))
      .map(Consequence.success).getOrElse(Consequence.valueInvalid("Invalid Claude Code structured operation"))
    _ <- if (request.properties.isEmpty && request.temperature.isEmpty && request.maxTokens.isEmpty) Consequence.unit
      else Consequence.valueInvalid("Claude Code structured execution uses the host's fixed no-tools recipe")
    timeout <- request.metadata.get("ai.task.maximum_wait_millis").fold(
      Consequence.success(_limits.executionTimeoutMillis.get)) { value =>
      value.toLongOption.filter(ms => ms > 0 && ms <= _limits.executionTimeoutMillis.get)
        .fold(Consequence.valueInvalid[Long]("Invalid Claude Code deadline"))(Consequence.success)
    }
    plan <- request.metadata.get(AiWorkRouting.metadataKey).fold(
      Consequence.success(Option.empty[AiWorkRouting.Plan])) { document =>
      for {
        json <- _parser.parse(document).toOption.filter(_.asObject.exists(value =>
          value.keys.toSet == (AiWorkRouting._fields + "workKind"))).fold(
          Consequence.valueInvalid[Json]("Invalid Claude work classification"))(Consequence.success)
        work <- AiWorkRouting._read_c(json.hcursor)
        selected <- AiWorkRouting._resolve_c(work, configuration)
      } yield Some(selected)
    }
    workorder = large && request.metadata.get("ai.task.contract").contains(largeWorkOrderContract)
    _ <- if (!large || plan.exists { value =>
      val work = value.classification
      if (workorder) AiWorkRouting._supports_work_order(work.kind)
      else work.kind == org.simplemodeling.textus.ai.runtime.AiDispatchContract.WorkKind.IndependentReview &&
        work.independenceRequired
    }) Consequence.unit
      else Consequence.valueInvalid("Large Claude requires a compatible WorkOrder classification")
    schema <- request.schema.getString("schemaJson").fold(request.schema.toJsonStringC)(Consequence.success)
    parsed <- _parser.parse(schema).toOption.filter(_.isObject).filter(_ =>
      schema.getBytes(UTF_8).length <= 65536).map(Consequence.success)
      .getOrElse(Consequence.valueInvalid("Claude Code requires a bounded object schema"))
    validator <- AiStructuredOutputSchema._read_json_c(parsed)
    payload = Json.obj("prompt" -> Json.fromString(request.prompt), "schema" -> parsed).noSpaces.getBytes(UTF_8).toVector
    _ <- if (request.prompt.nonEmpty && payload.size <= (if (large) largeInputBytes else 524288)) Consequence.unit
      else Consequence.valueInvalid("Claude Code structured request exceeds its input bound or has no prompt")
    cell = plan.fold(AiWorkRouting.Cell.Inherited)(_.cell(AiWorkRouting.Destination.Claude))
    model = cell match {
      case AiWorkRouting.Cell.Model(model, _) => Some(model)
      case _ => None
    }
    effort = plan.flatMap(_.claudeEffort)
    result <- if (cell == AiWorkRouting.Cell.Disabled)
      Consequence.success(_response("not-started", "work-routing-excluded"))
    else _resolve_c(configuration, request.prompt, parsed, payload, model, effort, timeout, large) match {
      case Consequence.Failure(_) => Consequence.success(_response("not-started", "not-started"))
      case Consequence.Success(_) if request.metadata.get("ai.task.expected_model").exists(value => !model.contains(value)) ||
          request.metadata.get("ai.task.expected_effort").exists(value => !effort.contains(value)) =>
        Consequence.success(_response("not-started", "work-routing-selection-changed"))
      case Consequence.Success(resolved) if operation == "preflight" =>
        Consequence.success(_response("ready", "ready", Some(resolved.definition.safeProgramIdentity)))
      case Consequence.Success(resolved) if request.metadata.get("ai.task.expected_program")
          .exists(_ != resolved.definition.safeProgramIdentity) =>
        Consequence.success(_response("not-started", "not-started"))
      case Consequence.Success(resolved) =>
        context.unitOfWorkInterpreter(UnitOfWorkOp.ProcessExec(resolved)) match {
          case Consequence.Success(observed) =>
            Consequence.success(_observed(resolved.definition.safeProgramIdentity, observed, validator))
          case Consequence.Failure(_) => Consequence.success(_response("uncertain", "unconfirmed"))
        }
    }
  } yield result.copy(metadata = result.metadata ++ Option.when(large)("ai.task.contract" -> (if (workorder) largeWorkOrderContract else largeContract)) ++
    plan.toVector.flatMap(AiWorkRouting._metadata) ++
    model.map("ai.execution.selected_model" -> _) ++ effort.map("ai.execution.selected_effort" -> _))

  private def _resolve_c(configuration: Option[ResolvedConfiguration], prompt: String, schema: Json,
      payload: Vector[Byte], model: Option[String], effort: Option[String], timeout: Long, large: Boolean)
      (using context: ExecutionContext): Consequence[ResolvedProcessExecution] = {
    val configured = if (large) None else _configured_key(configuration)
    val capability = if (large) largeProcessCapability
      else if (configured.contains(_legacy_key) || configured.isEmpty) _legacy_capability else _capability
    ProcessCapabilityId.parseC(capability).flatMap { id =>
      val request = ProcessExecutionRequest(id, input = ProcessExecutionInput.Bytes(payload),
        requestedLimits = _limits.copy(executionTimeoutMillis = Some(timeout),
          stdinBytes = Some(if (large) largeInputBytes.toLong else 524288L)))
      configured match {
        case None => ProcessExecutionAdmission.resolveC(context.scope, request).flatMap { resolved =>
          val args = resolved.effectiveArguments
          def _pinned_(flag: String, selected: String): Boolean =
            args.count(value => value == flag || value.startsWith(s"$flag=")) == 1 &&
              args.sliding(2).exists(_ == Vector(flag, selected))
          if (model.forall(_pinned_("--model", _)) && effort.forall(_pinned_("--effort", _))) Consequence.success(resolved)
          else Consequence.configurationInvalid("Claude managed program does not pin the selected model and effort")
        }
        case Some(key) =>
          val executable = configuration.flatMap(_.trace.get(key)).filter(resolution =>
            resolution.origin == ConfigurationOrigin.Home && resolution.sourceType.contains("file") &&
              configuration.exists(_.configuration.values.get(key).contains(resolution.finalValue))).flatMap { resolution =>
            for {
              source <- resolution.sourceId.flatMap(value => Try(Path.of(value)).toOption)
              if source.isAbsolute && source.endsWith(Path.of(".textus", "config.json"))
              path <- resolution.finalValue match {
                case ConfigurationValue.StringValue(value) => Try(Path.of(value)).toOption
                case _ => None
              }
              if path.isAbsolute && path.getFileName != null && path.getFileName.toString == "claude" &&
                Files.isRegularFile(path) && Files.isExecutable(path)
            } yield path -> source.getParent.getParent
          }
          executable.map(Consequence.success).getOrElse(Consequence.configurationInvalid(
            "Claude Code requires an absolute executable selected by the trusted Textus Home configuration"))
            .flatMap { case (path, home) =>
              val program = if (key == _legacy_key) "sm-workflow-air-claude-no-tools" else "textus-ai-claude-no-tools"
              ProcessExecutionDriver.resolveC(context.scope).flatMap(_ =>
                _resolve_local_c(request, path, home, program, prompt, schema, model, effort))
            }
      }
    }
  }

  private[claude] def _resolve_local_c(request: ProcessExecutionRequest, path: Path, home: Path, program: String,
      prompt: String, schema: Json, model: Option[String] = None, effort: Option[String] = None)
      : Consequence[ResolvedProcessExecution] = for {
    // Claude Code uses the account name to locate its existing macOS Keychain entry.
    owner <- Try(Files.getOwner(home).getName).toOption.filter(_.nonEmpty).map(Consequence.success) // cncf-car-lint: ignore
      .getOrElse(Consequence.configurationInvalid("Claude Code could not determine the Textus Home owner"))
    fixed = Vector("--print", "--output-format", "json", "--json-schema", schema.noSpaces,
      "--tools", "", "--disallowed-tools", "mcp__*", "--no-chrome", "--strict-mcp-config",
      "--mcp-config", "{\"mcpServers\":{}}", "--setting-sources", "", "--disable-slash-commands",
      "--no-session-persistence") ++ model.toVector.flatMap(value => Vector("--model", value)) ++
      effort.toVector.flatMap(value => Vector("--effort", value))
    definition <- ProcessProgramDefinition.fromRuntimeC(request.capability, program, path.toString,
      fixed, ProcessArgumentPolicy(fixed), _limits, Set.empty,
      environment = Map("HOME" -> home.toString, "PATH" -> "/usr/bin:/bin", "USER" -> owner))
    _ <- ProcessExternalEffectPolicy.validateGenericDefinitionC(definition)
    policy <- ProcessExecutionPolicy.createC(Vector(definition))
    admission <- ProcessExecutionAdmission.createC(policy, Vector(ProcessExecutionGrant(request.capability)))
    result <- admission.admitC(request.copy(input = ProcessExecutionInput.Bytes(prompt.getBytes(UTF_8).toVector)))
  } yield result

  private def _complete(capture: ProcessExecutionCapture): Boolean =
    capture != null && capture.content != null && !capture.truncated && capture.byteCount == capture.content.size.toLong

  private[claude] def _observed(program: String, observed: ProcessExecutionResult,
      validator: AiStructuredOutputSchema): AiRecordResponse =
    if (observed == null || observed.safeProgramIdentity != program || observed.elapsedMillis < 0 ||
        !_complete(observed.stdout) || !_complete(observed.stderr) || observed.artifacts == null || observed.artifacts.nonEmpty)
      _response("uncertain", "unconfirmed")
    else {
      val identity = Some(program)
      val elapsed = Some(observed.elapsedMillis)
      observed.termination match {
        case ProcessExecutionTermination.NotStarted => _response("not-started", "not-started", identity, elapsed)
        case ProcessExecutionTermination.TimedOut => _response("timed-out", "timed-out", identity, elapsed)
        case ProcessExecutionTermination.Exited(code) =>
          val envelope = Try(UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(observed.stdout.content.toArray)).toString)
            .toOption.flatMap(_parser.parse(_).toOption).getOrElse(Json.Null)
          val cursor = envelope.hcursor
          val subtype = cursor.get[String]("subtype").toOption
          val result = cursor.get[Json]("structured_output").toOption.filter(_.isObject)
          val response = cursor.get[String]("type").toOption.contains("result")
          if (code == 0 && response && subtype.contains("success") &&
              cursor.get[Boolean]("is_error").toOption.contains(false) && result.nonEmpty) {
            if (result.exists(validator.validateJsonC(_).isSuccess))
              _response("completed", "completed", identity, elapsed, Some(code), result, envelope)
            else _response("refused", "schema-mismatch", identity, elapsed, Some(code), envelope = envelope)
          }
          else {
            val default = if (code == 0) "invalid-response" else "process-failed"
            val reason = if (response && cursor.get[Boolean]("is_error").toOption.contains(true)) subtype match {
              case Some("error_authentication" | "error_auth" | "error_unauthorized") => "authentication"
              case Some("error_usage" | "error_rate_limit" | "error_max_budget_usd") => "usage-limit"
              case _ => default
            } else default
            _response("refused", reason, identity, elapsed, Some(code), envelope = envelope)
          }
        case _ => _response("uncertain", "unconfirmed", identity, elapsed)
      }
    }

  private[claude] def _response(status: String, reason: String, program: Option[String] = None,
      elapsed: Option[Long] = None, exit: Option[Int] = None, output: Option[Json] = None,
      envelope: Json = Json.Null): AiRecordResponse = {
    val cursor = envelope.hcursor
    val model = cursor.get[String]("model").toOption.orElse(cursor.downField("modelUsage").focus.flatMap(_.asObject)
      .filter(_.size == 1).flatMap(_.keys.headOption)).filter(_.matches("[A-Za-z0-9._:-]{1,128}"))
    def _tokens_(name: String): Json =
      cursor.downField("usage").get[Long](name).toOption.filter(_ >= 0).fold(Json.Null)(Json.fromLong)
    val observation = Json.obj(
      "disposition" -> Json.fromString(status), "reason" -> Json.fromString(reason),
      "provider" -> Json.fromString("claude-code"), "program" -> program.fold(Json.Null)(Json.fromString),
      "elapsedMillis" -> elapsed.fold(Json.Null)(Json.fromLong), "exitCode" -> exit.fold(Json.Null)(Json.fromInt),
      "model" -> model.fold(Json.Null)(Json.fromString), "output" -> output.getOrElse(Json.Null),
      "inputTokens" -> _tokens_("input_tokens"), "outputTokens" -> _tokens_("output_tokens"),
      "cacheReadInputTokens" -> _tokens_("cache_read_input_tokens"),
      "cacheCreationInputTokens" -> _tokens_("cache_creation_input_tokens"), "totalTokens" -> _tokens_("total_tokens"))
    AiRecordResponse(Record.data("observationJson" -> observation.noSpaces), model,
      Map("ai.task.contract" -> contract))
  }
}
