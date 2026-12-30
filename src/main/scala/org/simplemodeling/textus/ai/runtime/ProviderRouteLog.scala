package org.simplemodeling.textus.ai.runtime

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, LinkOption, OpenOption, Path, StandardOpenOption}
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.concurrent.{ArrayBlockingQueue, ThreadPoolExecutor, TimeUnit}
import io.circe.Json
import org.goldenport.Consequence
import org.goldenport.protocol.Property
import scala.util.control.NonFatal
import scala.jdk.CollectionConverters.*

private[ai] enum ProviderRouteEvent(val event: String, val reason: String) {
  case Candidate extends ProviderRouteEvent("candidate", "planned")
  case RouteEntered extends ProviderRouteEvent("preflight", "route-entered")
  case RouteTimeoutSelected extends ProviderRouteEvent("preflight", "effective-route-timeout")
  case CandidateSelected extends ProviderRouteEvent("preflight", "candidate-selected")
  case PreflightDeclined extends ProviderRouteEvent("preflight", "declined")
  case PreflightAdmitted extends ProviderRouteEvent("preflight", "admitted")
  case InputLimit extends ProviderRouteEvent("preflight", "input-limit")
  case PreparationFailed extends ProviderRouteEvent("preflight", "preparation-failed")
  case StrategicRouteExcluded extends ProviderRouteEvent("preflight", "strategic-route-excluded")
  case MonthlyReservationUnavailable extends ProviderRouteEvent("preflight", "monthly-reservation-unavailable")
  case NoEligibleCandidate extends ProviderRouteEvent("preflight", "no-eligible-candidate")
  case AmbiguousCandidates extends ProviderRouteEvent("preflight", "ambiguous-candidates")
  case VerifiedAllowanceExhausted extends ProviderRouteEvent("preflight", "verified-allowance-exhausted")
  case VerifiedMachineShareExhausted extends ProviderRouteEvent("preflight", "verified-machine-share-exhausted")
  case DispatchRequested extends ProviderRouteEvent("dispatch", "requested")
  case DispatchAdmitted extends ProviderRouteEvent("dispatch", "admitted")
  case ResponseObserved extends ProviderRouteEvent("launch", "response-observed")
  case AwaitBeforeDispatch extends ProviderRouteEvent("dispatch", "await-before-dispatch")
  case AwaitAfterPossibleDispatch extends ProviderRouteEvent("dispatch", "await-after-possible-dispatch")
  case LateValidOutput extends ProviderRouteEvent("late-return", "structured-output-valid")
  case LateInvalidOutput extends ProviderRouteEvent("late-return", "structured-output-invalid")
  case Completed extends ProviderRouteEvent("return", "completed")
  case Declined extends ProviderRouteEvent("return", "declined")
  case Failed extends ProviderRouteEvent("return", "failed")
  case Uncertain extends ProviderRouteEvent("return", "uncertain")
  case HttpTimeout extends ProviderRouteEvent("timeout", "provider-http-timeout")
  case TimeoutBeforeDispatch extends ProviderRouteEvent("timeout", "provider-timeout-before-dispatch")
  case TimeoutAfterDispatch extends ProviderRouteEvent("timeout", "provider-timeout-after-dispatch")
  case EvaluationTimeout extends ProviderRouteEvent("timeout", "evaluation-timeout")
  case ClaudeProcessTimeout extends ProviderRouteEvent("timeout", "claude-process-timeout")
  case EncodingUnavailable extends ProviderRouteEvent("skip", "encoding-unavailable")
  case EncodingFailed extends ProviderRouteEvent("skip", "encoding-failed")
  case CommonInputLimit extends ProviderRouteEvent("skip", "input-limit")
  case EarlierRouteCompleted extends ProviderRouteEvent("skip", "earlier-route-completed")
  case EarlierRouteStopped extends ProviderRouteEvent("skip", "earlier-route-stopped")
  case RoutingPolicyExcluded extends ProviderRouteEvent("skip", "routing-policy-excluded")
  case WorkRoutingExcluded extends ProviderRouteEvent("skip", "work-routing-excluded")
  case WorkRoutingClassified extends ProviderRouteEvent("preflight", "work-routing-classified")
  case WorkRoutingObserved extends ProviderRouteEvent("preflight", "work-routing-observed")
  case LocalWorkOrderInputLimit extends ProviderRouteEvent("skip", "local-work-order-input-limit")
  case DailyExhaustionUnverified extends ProviderRouteEvent("skip", "daily-exhaustion-unverified")
  case RouteDeadlineExpired extends ProviderRouteEvent("skip", "route-deadline-expired")
  case TotalDeadlineExpired extends ProviderRouteEvent("skip", "total-deadline-expired")
}

/** Best-effort provider-owned diagnostic events, never provider payloads.
  *
  * @since   Dec.  4, 2026
  * @version Dec.  8, 2026
  */
private[ai] object ProviderRouteLog {
  // This diagnostic writer cannot hold up provider work when the local filesystem is slow.
  private val _executor = new ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS,
    new ArrayBlockingQueue[Runnable](4096),
    (r: Runnable) => { val thread = new Thread(r, "textus-ai-route-log"); thread.setDaemon(true); thread }, // cncf-car-lint: ignore
    new ThreadPoolExecutor.AbortPolicy())
  _executor.allowCoreThreadTimeOut(true)

  private[runtime] val _directory_property = "textus.ai.providerRouteLogDirectory"
  private val _filename = "provider-routing.jsonl"

  private val _discard: Sink = new Sink {
    def record(requestId: String, workIdentity: String, route: AiGenericRouteKind,
        event: ProviderRouteEvent): Unit = ()
  }

  private[runtime] final class Destination private[ProviderRouteLog] (path: Option[Path]) {
    def sink: Sink = path.fold(_discard)(file)

    def recordCallerC(observation: CodexCallerObservationProtocol.Observation): Consequence[Unit] =
      path.fold(Consequence.operationInvalid[Unit]("No checkout target for the Codex caller observation"))(
        _record_caller_c(_, observation))
  }

  private[runtime] def select(properties: Vector[Property] = Vector.empty): Destination = try {
    // The host log destination falls back to the launcher's checkout and startup override.
    val overridepath = Option(System.getProperty(_directory_property)) // cncf-car-lint: ignore
    val workingdirectory = Option(System.getProperty("user.dir")) // cncf-car-lint: ignore
    _select(properties, overridepath, workingdirectory)
  } catch { case NonFatal(_) => new Destination(None) }

  private[runtime] def _select(properties: Vector[Property], overridepath: Option[String],
      workingdirectory: Option[String]): Destination = {
    // Shared runtimes pass the caller's admitted work directory on each invocation.
    val supplied = properties.filter(_.name == _directory_property)
    val directory = supplied match {
      case Vector() =>
        overridepath.flatMap(_parse_path).flatMap(_checkout_target)
          .orElse(workingdirectory.flatMap(_parse_path).flatMap(_checkout_root).map(_.resolve("target")))
      case Vector(property) => property.value match {
        case path: Path => _checkout_target(path)
        case _ => None
      }
      case _ => None
    }
    new Destination(directory.map(_.resolve(_filename)))
  }

  private def _parse_path(value: String): Option[Path] =
    scala.util.Try(Path.of(value)).toOption.filter(_.isAbsolute)

  private def _checkout_target(path: Path): Option[Path] = {
    val normalized = path.normalize()
    if (normalized.isAbsolute && Option(normalized.getFileName).exists(_.toString == "target"))
      _real_path(normalized.getParent).filter(_has_git_marker)
        .map(_.resolve("target"))
    else None
  }

  private def _real_path(path: Path): Option[Path] =
    scala.util.Try(path.toRealPath()).toOption

  private def _checkout_root(directory: Path): Option[Path] =
    _real_path(directory).flatMap { current =>
      Iterator.iterate(Option(current))(_.flatMap(p => Option(p.getParent))).takeWhile(_.nonEmpty)
        .flatten.find(_has_git_marker)
    }

  private def _has_git_marker(directory: Path): Boolean = {
    val marker = directory.resolve(".git")
    Files.isDirectory(marker, LinkOption.NOFOLLOW_LINKS) ||
      Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)
  }

  private[ai] trait Sink {
    def record(requestId: String, workIdentity: String, route: AiGenericRouteKind,
      event: ProviderRouteEvent): Unit

    def routeTimeout(requestId: String, workIdentity: String, route: AiGenericRouteKind,
        effectiveMillis: Long, limitingFactors: Vector[String]): Unit = ()

    def workRouting(requestId: String, workIdentity: String, route: AiGenericRouteKind,
        event: ProviderRouteEvent, fields: Vector[(String, Json)]): Unit = ()

    def lateOutput(requestId: String, workIdentity: String, route: AiGenericRouteKind,
        valid: Boolean, elapsedMillis: Long, limitMillis: Long): Unit =
      record(requestId, workIdentity, route,
        if (valid) ProviderRouteEvent.LateValidOutput else ProviderRouteEvent.LateInvalidOutput)
  }

  private[ai] def attemptId(requestid: String, workidentity: String, route: AiGenericRouteKind): String =
    attemptId(requestid, workidentity, route.wire)

  private def attemptId(requestid: String, workidentity: String, route: String): String = {
    val bytes = (requestid + "\u0000" + workidentity + "\u0000" + route).getBytes(StandardCharsets.UTF_8)
    java.security.MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString
  }

  private[ai] def file(path: Path): Sink = new FileSink(path)
  private[ai] def default: Sink = select().sink

  private class FileSink(path: Path) extends Sink {
    def record(requestId: String, workIdentity: String, route: AiGenericRouteKind,
        event: ProviderRouteEvent): Unit = _record(requestId, workIdentity, route, event, Vector.empty)

    override def routeTimeout(requestId: String, workIdentity: String, route: AiGenericRouteKind,
        effectiveMillis: Long, limitingFactors: Vector[String]): Unit =
      _record(requestId, workIdentity, route, ProviderRouteEvent.RouteTimeoutSelected, Vector(
        "effective_timeout_millis" -> Json.fromLong(effectiveMillis),
        "limiting_factors" -> Json.fromValues(limitingFactors.map(Json.fromString))))

    override def workRouting(requestId: String, workIdentity: String, route: AiGenericRouteKind,
        event: ProviderRouteEvent, fields: Vector[(String, Json)]): Unit =
      _record(requestId, workIdentity, route, event, fields)

    override def lateOutput(requestId: String, workIdentity: String, route: AiGenericRouteKind,
        valid: Boolean, elapsedMillis: Long, limitMillis: Long): Unit = try {
      val event = if (valid) ProviderRouteEvent.LateValidOutput else ProviderRouteEvent.LateInvalidOutput
      _write(path, requestId, workIdentity, route, event, _observation_time().toEpochMilli, Vector(
        "elapsed_millis" -> Json.fromLong(elapsedMillis), "limit_millis" -> Json.fromLong(limitMillis)))
    } catch { case NonFatal(_) => () }

    private def _record(requestId: String, workIdentity: String, route: AiGenericRouteKind,
        event: ProviderRouteEvent, details: Vector[(String, Json)]): Unit = try {
      val observedat = _observation_time().toEpochMilli
      _executor.execute(() => try _write(path, requestId, workIdentity, route, event, observedat, details)
        catch { case NonFatal(_) => () })
    } catch { case NonFatal(_) => () }
  }

  // Use the host observation time for cross-process log correlation under controlled clocks.
  private def _observation_time(): Instant =
    Instant.now() // cncf-car-lint: ignore

  private def _write(path: Path, requestid: String, workidentity: String,
      route: AiGenericRouteKind, event: ProviderRouteEvent, observedat: Long,
      details: Vector[(String, Json)]): Unit = try {
    val line = Json.obj((Vector(
      "schema_version" -> Json.fromString("textus-ai.provider-route-event.v1"),
      "timestamp" -> Json.fromString(Instant.ofEpochMilli(observedat).toString),
      "request_id" -> Json.fromString(requestid),
      "work_identity" -> Json.fromString(workidentity),
      "attempt_id" -> Json.fromString(attemptId(requestid, workidentity, route)),
      "route" -> Json.fromString(route.wire),
      "event" -> Json.fromString(event.event),
      "reason" -> Json.fromString(event.reason)
    ) ++ details)*).noSpaces + "\n"
    _append(path, line)
  } catch { case NonFatal(_) => () }

  private def _record_caller_c(path: Path,
      observation: CodexCallerObservationProtocol.Observation): Consequence[Unit] =
    try {
      val fields = observation.json.asObject.get
      val envelope = fields
        .add("schema_version", Json.fromString("textus-ai.provider-route-event.v1"))
        .add("timestamp", Json.fromString(_observation_time().toString))
        .add("request_id", Json.fromString(observation.opportunityId))
        .add("work_identity", Json.fromString(observation.continuation))
        .add("attempt_id", Json.fromString(attemptId(observation.opportunityId, observation.continuation, "codex-caller")))
        .add("route", Json.fromString("codex-caller"))
      _append(path, Json.fromJsonObject(envelope).noSpaces + "\n")
      Consequence.unit
    } catch {
      case NonFatal(_) => Consequence.operationInvalid("Could not record the attributed Codex caller observation")
    }

  private def _append(path: Path, line: String): Unit = synchronized {
    // The route log is a provider-owned file in the admitted checkout target.
    Files.createDirectories(path.getParent) // cncf-car-lint: ignore
    if (!Files.isDirectory(path.getParent, LinkOption.NOFOLLOW_LINKS))
      throw new java.io.IOException("Provider route log directory is not a regular directory")
    val options: Set[OpenOption] = Set(StandardOpenOption.CREATE, StandardOpenOption.WRITE,
      StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS)
    val channel = FileChannel.open(path, options.asJava,
      PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
    try {
      val lock = channel.lock()
      try {
        val bytes = ByteBuffer.wrap(line.getBytes(StandardCharsets.UTF_8))
        while (bytes.hasRemaining) channel.write(bytes)
      } finally lock.release()
    } finally channel.close()
  }

  private[ai] def awaitWrites(timeoutmillis: Long): Boolean = {
    val latch = new java.util.concurrent.CountDownLatch(1)
    try {
      _executor.execute(() => latch.countDown())
      latch.await(timeoutmillis, TimeUnit.MILLISECONDS)
    } catch { case NonFatal(_) => false }
  }
}
