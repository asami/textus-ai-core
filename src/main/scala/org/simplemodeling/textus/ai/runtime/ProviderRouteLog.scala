package org.simplemodeling.textus.ai.runtime

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, LinkOption, OpenOption, Path, StandardOpenOption}
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.concurrent.{ArrayBlockingQueue, ThreadPoolExecutor, TimeUnit}
import io.circe.Json
import scala.util.control.NonFatal
import scala.jdk.CollectionConverters.*

private[ai] enum ProviderRouteEvent(val event: String, val reason: String) {
  case Candidate extends ProviderRouteEvent("candidate", "planned")
  case RouteEntered extends ProviderRouteEvent("preflight", "route-entered")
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
  case EncodingUnavailable extends ProviderRouteEvent("skip", "encoding-unavailable")
  case EncodingFailed extends ProviderRouteEvent("skip", "encoding-failed")
  case CommonInputLimit extends ProviderRouteEvent("skip", "input-limit")
  case EarlierRouteCompleted extends ProviderRouteEvent("skip", "earlier-route-completed")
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
  private val _executor = new ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS,
    new ArrayBlockingQueue[Runnable](4096),
    (r: Runnable) => { val thread = new Thread(r, "textus-ai-route-log"); thread.setDaemon(true); thread },
    new ThreadPoolExecutor.AbortPolicy())
  _executor.allowCoreThreadTimeOut(true)

  private def _path: Path = {
    val configured = Option(System.getProperty("textus.ai.providerRouteLogDirectory")).filter(_.nonEmpty)
    configured.map(Path.of(_)).filter(_.isAbsolute).getOrElse(
      Path.of(System.getProperty("user.home"), ".textus", "logs")).resolve("provider-routing.jsonl")
  }

  private[ai] trait Sink {
    def record(requestId: String, workIdentity: String, route: AiGenericRouteKind,
      event: ProviderRouteEvent): Unit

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

  private[ai] def file(path: Path): Sink = new FileSink(() => path)
  private[ai] val default: Sink = new FileSink(() => _path)

  private class FileSink(path: () => Path) extends Sink {
    def record(requestId: String, workIdentity: String, route: AiGenericRouteKind,
        event: ProviderRouteEvent): Unit = _record(requestId, workIdentity, route, event, Vector.empty)

    override def lateOutput(requestId: String, workIdentity: String, route: AiGenericRouteKind,
        valid: Boolean, elapsedMillis: Long, limitMillis: Long): Unit = try {
      val event = if (valid) ProviderRouteEvent.LateValidOutput else ProviderRouteEvent.LateInvalidOutput
      _write(path(), requestId, workIdentity, route, event, System.currentTimeMillis(), Vector(
        "elapsed_millis" -> Json.fromLong(elapsedMillis), "limit_millis" -> Json.fromLong(limitMillis)))
    } catch { case NonFatal(_) => () }

    private def _record(requestId: String, workIdentity: String, route: AiGenericRouteKind,
        event: ProviderRouteEvent, details: Vector[(String, Json)]): Unit = try {
      val observedat = System.currentTimeMillis()
      _executor.execute(() => try _write(path(), requestId, workIdentity, route, event, observedat, details)
        catch { case NonFatal(_) => () })
    } catch { case NonFatal(_) => () }
  }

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

  private[runtime] def codexCallerC(observation: CodexCallerObservationProtocol.Observation):
      org.goldenport.Consequence[Unit] =
    try {
      val fields = observation.json.asObject.get
      val envelope = fields
        .add("schema_version", Json.fromString("textus-ai.provider-route-event.v1"))
        .add("timestamp", Json.fromString(Instant.now().toString))
        .add("request_id", Json.fromString(observation.opportunityId))
        .add("work_identity", Json.fromString(observation.continuation))
        .add("attempt_id", Json.fromString(attemptId(observation.opportunityId, observation.continuation, "codex-caller")))
        .add("route", Json.fromString("codex-caller"))
      _append(_path, Json.fromJsonObject(envelope).noSpaces + "\n")
      org.goldenport.Consequence.unit
    } catch {
      case NonFatal(_) => org.goldenport.Consequence.operationInvalid("Could not record the attributed Codex caller observation")
    }

  private def _append(path: Path, line: String): Unit = synchronized {
    Files.createDirectories(path.getParent)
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
