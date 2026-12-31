package org.simplemodeling.textus.ai.provider.claude

import io.circe.Json
import io.circe.jawn.JawnParser
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.text.Normalizer
import java.util.Locale
import java.util.function.BiPredicate
import org.goldenport.Consequence
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.processexecution.*
import org.goldenport.cncf.resource.ResourceReadLimits
import org.goldenport.cncf.spi.ai.runner.{AiRecordRequest, AiRecordResponse}
import org.goldenport.cncf.unitofwork.UnitOfWorkOp
import org.goldenport.cncf.workspace.*
import org.goldenport.configuration.ResolvedConfiguration
import org.goldenport.protocol.Property
import org.simplemodeling.textus.ai.runtime.{AiDispatchContract, AiStructuredOutputSchema, AiWorkRouting}
import scala.annotation.tailrec
import scala.util.Try
import scala.util.control.NonFatal

/** Candidate-scoped file tools for the separately admitted Claude WorkOrder bridge. */
private[ai] object ClaudeFileWorkOrder {
  val contract = "textus-ai.claude-file-work-order.v2"
  val filesKey = "ai.task.work-order-files"
  val admittedTextProperty = "textus-ai.claude-file-work-order.admitted-text"
  val contentMismatch = "file-content-outside-admission"
  val interruptedKey = "textus-ai.internal.file-work-order-interrupted"
  private val _parser = JawnParser(allowDuplicateKeys = false)
  private val _envelope_limit = 131072
  private val _frame_limit = 1114112
  private val _read_limit = ResourceReadLimits(16 * 1024 * 1024)
  private val _limits = ProcessExecutionLimits(
    launchTimeoutMillis = Some(10000), executionTimeoutMillis = Some(180000), terminationGraceMillis = Some(1000),
    stdinBytes = Some(64L * 1024 * 1024), stdoutBytes = Some(4L * 1024 * 1024), stderrBytes = Some(65536),
    artifactCount = Some(1), artifactBytes = Some(1),
    workAreaBytes = Some(4194304))

  final case class Entry(path: WorkspaceFilePath, kind: String, editable: Boolean) {
    def json: Json = Json.obj("path" -> Json.fromString(path.value), "kind" -> Json.fromString(kind),
      "editable" -> Json.fromBoolean(editable))
  }

  final case class Manifest(workspace: WorkspaceId, originalBytes: Long, files: Vector[Entry]) {
    def authorityFields: Vector[(String, Json)] = Vector(
      "workspace_id" -> Json.fromString(workspace.value),
      "original_work_bytes" -> Json.fromLong(originalBytes),
      "file_scope" -> Json.fromValues(files.map(_.json)),
      "admitted_text" -> Json.True)
  }

  private val _sensitive_segments = Set(".git", ".aws", ".ssh", ".gnupg", ".textus", ".cncf", ".codex",
    ".claude", ".config", ".kube", "credentials", "secrets", ".netrc", ".npmrc", ".pypirc", ".git-credentials")

  private def _file(value: String): Option[WorkspaceFilePath] = {
    val segments = value.toLowerCase(Locale.ROOT).split("/", -1)
    Option.when(value.length <= 512 && !value.exists(c => c.isControl || c == '\\' || c == ':') &&
      segments.forall(name => !_sensitive_segments(name) && !name.startsWith(".env") &&
        !Vector(".pem", ".key", ".p12", ".pfx", ".jks").exists(name.endsWith)))(value)
      .flatMap(WorkspaceFilePath.parseC(_).toOption)
  }

  def parseManifest(value: String): Option[Manifest] = for {
    document <- Option.when(value.length <= _envelope_limit)(value).flatMap(_parser.parse(_).toOption)
    if document.asObject.exists(_.keys.toSet == Set("workspaceId", "originalWorkBytes", "files"))
    workspace <- document.hcursor.get[String]("workspaceId").toOption.flatMap(WorkspaceId.parseC(_).toOption)
    bytes <- document.hcursor.get[Long]("originalWorkBytes").toOption.filter(_ > 524288)
    files <- document.hcursor.get[Vector[Json]]("files").toOption.filter(xs => xs.nonEmpty && xs.size <= 256)
    entries = files.flatMap { value =>
      val cursor = value.hcursor
      for {
        path <- cursor.get[String]("path").toOption.flatMap(_file)
        if value.asObject.exists(_.keys.toSet == Set("path", "kind", "editable"))
        kind <- cursor.get[String]("kind").toOption.filter(Set("source", "diff", "evidence"))
        editable <- cursor.get[Boolean]("editable").toOption if !editable || kind == "source"
      } yield Entry(path, kind, editable)
    }
    keys = entries.map(entry => Normalizer.normalize(entry.path.value, Normalizer.Form.NFC).toLowerCase(Locale.ROOT))
    if entries.size == files.size && keys.distinct.size == keys.size
  } yield Manifest(workspace, bytes, entries)

  def admittedText(properties: Vector[Property]): Option[BiPredicate[String, String]] =
    properties.filter(_.name == admittedTextProperty).map(_.value) match {
      case Vector(value: BiPredicate[?, ?]) => Some(value.asInstanceOf[BiPredicate[String, String]])
      case _ => None
    }

  def initialEnvelope(request: AiRecordRequest, manifest: Manifest, schema: Json): Option[Vector[Byte]] = {
    if (request.prompt.length > _envelope_limit || request.prompt.trim.isEmpty) return None
    val packet = Json.obj("contract" -> Json.fromString(contract), "prompt" -> Json.fromString(request.prompt), "schema" -> schema,
      "files" -> Json.fromValues(manifest.files.map(_.json))).noSpaces.getBytes(UTF_8)
    Option.when(packet.length <= _envelope_limit)(packet.toVector)
  }

  enum PreflightFailure(val stage: String, val reason: String) {
    case InvalidRequest extends PreflightFailure("request", "invalid-file-work-order-request")
    case InvalidScope extends PreflightFailure("file-scope", "invalid-file-work-order-scope")
    case InvalidClassification extends PreflightFailure("work-routing", "invalid-work-classification")
    case InvalidModel extends PreflightFailure("work-routing", "invalid-work-routing-model")
    case Excluded extends PreflightFailure("work-routing", "work-routing-excluded")
    case InvalidSchema extends PreflightFailure("output-schema", "invalid-work-order-output-schema")
    case InvalidEnvelope extends PreflightFailure("input-envelope", "invalid-file-work-order-envelope")
    case InvalidDeadline extends PreflightFailure("deadline", "invalid-work-order-deadline")
    case DriverUnavailable extends PreflightFailure("process-resolution", "work-order-dialogue-unavailable")
    case ProgramUnavailable extends PreflightFailure("process-resolution", "work-order-program-unavailable")
    case AdmissionDenied extends PreflightFailure("process-admission", "work-order-process-admission-denied")
    case InvalidBinding extends PreflightFailure("process-binding", "invalid-work-order-program-binding")
  }

  def runC(request: AiRecordRequest, configuration: Option[ResolvedConfiguration])
      (using context: ExecutionContext): Consequence[AiRecordResponse] = {
    import PreflightFailure.*
    val prepared = for {
      operation <- request.metadata.get("ai.task.operation").filter(Set("preflight", "execute")).toRight(InvalidRequest)
      verifier <- admittedText(request.properties).filter(_ => request.properties.size == 1 &&
        request.temperature.isEmpty && request.maxTokens.isEmpty).toRight(InvalidRequest)
      manifest <- request.metadata.get(filesKey).flatMap(parseManifest).toRight(InvalidScope)
      work <- request.metadata.get(AiWorkRouting.metadataKey).flatMap(_parser.parse(_).toOption)
        .filter(_.asObject.exists(_.keys.toSet == (AiWorkRouting._fields + "workKind")))
        .flatMap(value => AiWorkRouting._read_c(value.hcursor).toOption).toRight(InvalidClassification)
      repair = Set(AiDispatchContract.WorkKind.ProgramRepair, AiDispatchContract.WorkKind.CompilerRepair)(work.kind)
      _ <- Either.cond(AiWorkRouting._supports_work_order(work.kind) &&
        (repair || !manifest.files.exists(_.editable)), (), InvalidScope)
      plan <- AiWorkRouting._resolve_c(work, configuration).toOption.toRight(InvalidModel)
      raw <- request.schema.getString("schemaJson").fold(request.schema.toJsonStringC.toOption)(Some(_)).toRight(InvalidSchema)
      schema <- _parser.parse(raw).toOption.filter(_.isObject).filter(_ => raw.getBytes(UTF_8).length <= 65536)
        .toRight(InvalidSchema)
      validator <- AiStructuredOutputSchema._read_json_c(schema).toOption.toRight(InvalidSchema)
      envelope <- initialEnvelope(request, manifest, schema).toRight(InvalidEnvelope)
      timeout <- request.metadata.get("ai.task.maximum_wait_millis").fold(Option(180000L)) { value =>
        value.toLongOption.filter(ms => ms > 0 && ms <= 180000L)
      }.toRight(InvalidDeadline)
      selection <- plan.cell(AiWorkRouting.Destination.Claude) match {
        case AiWorkRouting.Cell.Model(model, effort) => Right(model -> effort)
        case _ => Left(Excluded)
      }
    } yield (operation, verifier, manifest, plan, validator, envelope, timeout, selection)
    prepared match {
      case Left(failure) => Consequence.success(_not_started(failure))
      case Right((operation, verifier, manifest, plan, validator, envelope, timeout, (model, effort))) =>
        _run_c(request, operation, model, effort, timeout, manifest, envelope, validator, verifier).map { result =>
          result.copy(metadata = result.metadata ++ AiWorkRouting._metadata(plan) +
            ("ai.execution.selected_model" -> model) + ("ai.execution.selected_effort" -> effort))
        }
    }
  }

  private def _not_started(failure: PreflightFailure): AiRecordResponse =
    ClaudeCodeStructuredExecution._response("not-started", failure.reason)

  private def _run_c(request: AiRecordRequest, operation: String, model: String, effort: String, timeout: Long,
      manifest: Manifest, envelope: Vector[Byte], validator: AiStructuredOutputSchema,
      verifier: BiPredicate[String, String])
      (using context: ExecutionContext): Consequence[AiRecordResponse] = {
    import ClaudeCodeStructuredExecution._response
    _resolve_c(model, effort, timeout) match {
      case Left(failure) => Consequence.success(_not_started(failure))
      case Right(execution) =>
        val program = execution.definition.safeProgramIdentity
        if (operation == "preflight") Consequence.success(_response("ready", "ready", Some(program)))
        else if (!request.metadata.get("ai.task.expected_program").contains(program) ||
            !request.metadata.get("ai.task.expected_model").contains(model) ||
            !request.metadata.get("ai.task.expected_effort").contains(effort))
          Consequence.success(_response("not-started", "not-started"))
        else {
          val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
            execution.effectiveLimits.executionTimeoutMillis.getOrElse(timeout))
          val dialogue = new FileDialogue(manifest, deadline, verifier)
          val result = context.unitOfWorkInterpreter(UnitOfWorkOp.ProcessDialogue(execution, channel =>
            dialogue.runC(channel, envelope)))
          val response = if (dialogue.integrityFailed) _response("uncertain", contentMismatch, Some(program))
          else (result.toOption, dialogue.result) match {
            case (Some(observed), Some(output)) if observed.protocolFailure.isEmpty =>
              val bytes = output.noSpaces.getBytes(UTF_8).toVector
              val capture = ProcessExecutionCapture(bytes, bytes.size.toLong, false)
              val native = observed.processResult
              val replaced = native.copy(native.termination, capture, native.stderr, native.artifacts,
                native.elapsedMillis, native.safeProgramIdentity)
              ClaudeCodeStructuredExecution._observed(program, replaced, validator)
            case (Some(observed), _) if observed.processResult.termination == ProcessExecutionTermination.NotStarted =>
              _response("not-started", "not-started", Some(program))
            case (Some(observed), _) if observed.processResult.termination == ProcessExecutionTermination.TimedOut =>
              _response("timed-out", "timed-out", Some(program))
            case _ => _response("uncertain", "unconfirmed", Some(program))
          }
          Consequence.success(response.copy(metadata = response.metadata +
            ("ai.task.changed_paths" -> Json.fromValues(dialogue.changed.map(Json.fromString)).noSpaces) ++
            Option.when(dialogue.interrupted)(interruptedKey -> "true")))
        }
    }
  }

  private def _resolve_c(model: String, effort: String, timeout: Long)
      (using context: ExecutionContext): Either[PreflightFailure, ResolvedProcessExecution] = {
    import PreflightFailure.*
    for {
      capability <- ProcessCapabilityId.parseC(s"textus-ai-claude-file-work-order-$model-v2").toOption.toRight(InvalidModel)
      _ <- ProcessExecutionDriver.resolveC(context.scope).toOption.collect {
        case _: ProcessExecutionDialogueDriver => ()
      }.toRight(DriverUnavailable)
      request = ProcessExecutionRequest(capability, arguments = Vector("--effort", effort),
        requestedLimits = _limits.copy(executionTimeoutMillis = Some(timeout)))
      resolved <- ProcessExecutionAdmission.resolveC(context.scope, request) match {
        case Consequence.Success(value) => Right(value)
        case Consequence.Failure(problem) if problem.observation.taxonomy.category ==
            org.goldenport.observation.Taxonomy.Category.Service => Left(ProgramUnavailable)
        case Consequence.Failure(_) => Left(AdmissionDenied)
      }
      _ <- ProcessExternalEffectPolicy.validateGenericDefinitionC(resolved.definition).toOption.toRight(InvalidBinding)
      _ <- resolved.effectiveArguments match {
        case Vector("--claude", executable, "--model", `model`, "--effort", `effort`)
            if executable.startsWith("/") && !executable.exists(_.isControl) => Right(())
        case _ => Left(InvalidBinding)
      }
    } yield resolved
  }

  private final class FileDialogue(manifest: Manifest, deadline: Long, verifier: BiPredicate[String, String])
      (using context: ExecutionContext) {
    private val _target = FileTarget(manifest.workspace)
    private val _entries = manifest.files.map(entry => entry.path.value -> entry).toMap
    private var _pending = Vector.empty[Byte]
    private var _result = Option.empty[Json]
    private var _changed = Vector.empty[String]
    private var _written = Map.empty[String, String]
    private var _integrity_failed = false
    private var _interrupted = false

    def result: Option[Json] = _result
    def changed: Vector[String] = _changed
    def integrityFailed: Boolean = _integrity_failed
    def interrupted: Boolean = _interrupted

    def runC(channel: ProcessExecutionDialogue, envelope: Vector[Byte]): Consequence[Unit] = {
      @tailrec def _loop_(): Consequence[Unit] = _read_c(channel) match {
        case failure @ Consequence.Failure(_) => failure.map(_ => ())
        case Consequence.Success(document) =>
          val cursor = document.hcursor
          cursor.get[String]("op").toOption match {
            case Some("result") if document.asObject.exists(_.keys.toSet == Set("op", "response")) =>
              cursor.get[Json]("response").toOption.filter(_.isObject) match {
                case Some(output) => _result = Some(output); Consequence.unit
                case None => _invalid_c
              }
            case Some("read" | "edit") =>
              val reply = _tool(document)
              if (_integrity_failed) Consequence.stateConflict(contentMismatch)
              else channel.writeC(reply.noSpaces.getBytes(UTF_8).toVector :+ '\n'.toByte) match {
                case Consequence.Success(_) => _loop_()
                case failure @ Consequence.Failure(_) => failure
              }
            case _ => _invalid_c
          }
      }
      channel.writeC(envelope :+ '\n'.toByte).flatMap(_ => _loop_())
    }

    private def _active: Boolean =
      deadline - System.nanoTime() > 0 && !context.jobContext.cancellationScope.exists(_.isCancelled)

    private def _read_c(channel: ProcessExecutionDialogue): Consequence[Json] = {
      val newline = _pending.indexOf('\n'.toByte)
      if (newline > _frame_limit || (newline < 0 && _pending.size > _frame_limit)) _invalid_c
      else if (newline >= 0) {
        val bytes = _pending.take(newline)
        _pending = _pending.drop(newline + 1)
        Try(UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toArray)).toString).toOption
          .flatMap(_parser.parse(_).toOption).fold(_invalid_c[Json])(Consequence.success)
      } else channel.readC(8192).flatMap { chunk =>
        if (chunk.isEmpty) _invalid_c
        else { _pending ++= chunk; _read_c(channel) }
      }
    }

    private def _invalid_c[A]: Consequence[A] =
      Consequence.operationIllegal("ai.task.work-order-file-dialogue", "Invalid or incomplete managed WorkOrder dialogue")

    private def _tool(document: Json): Json = {
      val cursor = document.hcursor
      val refusal = Json.obj("error" -> Json.fromString("File operation not available within the issued scope"))
      val response = for {
        fields <- document.asObject if _active
        path <- cursor.get[String]("path").toOption
        entry <- _entries.get(path)
        operation <- cursor.get[String]("op").toOption
        result <- operation match {
          case "read" if fields.keys.toSet == Set("op", "path", "offset", "length") =>
            for {
              offset <- cursor.get[Int]("offset").toOption.filter(_ >= 0)
              length <- cursor.get[Int]("length").toOption.filter(value => value > 0 && value <= 16000)
              text <- _text(entry)
              total = text.codePointCount(0, text.length)
              if offset <= total
              next = offset + math.min(length, total - offset)
              start = text.offsetByCodePoints(0, offset)
              end = text.offsetByCodePoints(start, next - offset)
            } yield Json.obj("text" -> Json.fromString(text.substring(start, end)),
              "nextOffset" -> Json.fromInt(next), "totalCharacters" -> Json.fromInt(total))
          case "edit" if entry.editable && fields.keys.toSet == Set("op", "path", "before", "after") =>
            for {
              before <- cursor.get[String]("before").toOption.filter(value => value.nonEmpty && value.length <= 16000)
              after <- cursor.get[String]("after").toOption.filter(value => value != before && value.length <= 16000)
              current <- _text(entry)
              start = current.indexOf(before)
              if start >= 0 && current.indexOf(before, start + 1) < 0
              updated = current.substring(0, start) + after + current.substring(start + before.length)
              if _active
              written <- context.unitOfWorkInterpreter(UnitOfWorkOp.FileWriteText(
                _target, entry.path, updated, FileWriteMode.UpdateExisting(current))).toOption
              if written.outcome == FileWriteOutcome.Updated
            } yield {
              if (!_written.contains(path)) _changed :+= path
              _written = _written.updated(path, updated)
              Json.obj("updated" -> Json.True)
            }
          case _ => None
        }
      } yield result
      response.getOrElse(refusal)
    }

    private def _text(entry: Entry): Option[String] =
      context.unitOfWorkInterpreter(UnitOfWorkOp.FileReadTextWithPolicy(
        _target, entry.path, FileReadPolicy(_read_limit))).toOption.flatMap(_.text).filter { buffer =>
        val matched = _written.get(entry.path.value) match {
          case Some(expected) => buffer == expected
          case None => _verify(entry, buffer)
        }
        if (!matched) _integrity_failed = true
        matched && _active
      }

    private def _verify(entry: Entry, buffer: String): Boolean =
      try verifier.test(entry.path.value, buffer)
      catch {
        case _: InterruptedException =>
          _interrupted = true
          // Finish managed process termination and record the outcome before restoring the interrupt.
          Thread.interrupted()
          false
        case NonFatal(_) => false
      }
  }
}
