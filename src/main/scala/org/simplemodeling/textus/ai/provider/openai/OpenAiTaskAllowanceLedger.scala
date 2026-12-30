package org.simplemodeling.textus.ai.provider.openai

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.{Instant, LocalDate, ZoneOffset}
import java.util.concurrent.{Callable, ExecutorService, TimeUnit}
import cats.{Id, data}
import cats.effect.Ref
import io.circe.{Json, parser}
import org.goldenport.Consequence
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.config.RuntimeConfig
import org.goldenport.cncf.datastore.ManagedComponentDataStore
import org.goldenport.cncf.entity.*
import org.goldenport.cncf.entity.runtime.*
import org.goldenport.observation.{Descriptor, Taxonomy}
import org.goldenport.record.Record
import org.goldenport.schema.{Multiplicity, ValueDomain, XString}
import org.simplemodeling.model.datatype.{EntityCollectionId, EntityId, EntityRevision}
import org.simplemodeling.textus.ai.runtime.AiTaskRunner
import scala.util.control.NonFatal

/**
  * @since Nov. 23, 2026
  * @version Dec.  6, 2026
  */

/** Host-supplied allocator evidence. Verification must be independent of the caller and
  * bind all of these fields; merely possessing provider credentials is not verification.
  */
final case class OpenAiAllowanceScope(organization: String, modelPool: String, day: LocalDate)
final case class OpenAiAllowanceRequest(scope: OpenAiAllowanceScope, requestId: String,
  requestDigest: String, inputTokens: Long, outputTokens: Long)
final case class OpenAiAllowanceGrant(request: OpenAiAllowanceRequest, allowanceTokens: Long,
  expiresAt: Instant, allocationProvenance: String)
trait OpenAiAllowanceGrantVerifier {
  def verify(grant: OpenAiAllowanceGrant): Boolean
}
final case class OpenAiAllowanceReservation(request: OpenAiAllowanceRequest, totalTokens: Long)

/** A verifier attests the complete allocation and request cost in integer USD microunits. */
final case class OpenAiCreditGrant(request: OpenAiAllowanceRequest, allocationId: String,
  validFrom: Instant, expiresAt: Instant, allocationMicrounits: Long, requestMicrounits: Long,
  allocationProvenance: String)
final case class OpenAiCreditAllocation(organization: String, project: String, allocationId: String,
  validFrom: Instant, expiresAt: Instant, allocationMicrounits: Long, allocationProvenance: String)
trait OpenAiCreditGrantVerifier {
  def verify(grant: OpenAiCreditGrant): Boolean
  def verifyAllocation(allocation: OpenAiCreditAllocation): Boolean = false
}
/** Host authority supplies request-bound ineligibility; absence means unknown. */
final case class OpenAiDailyIneligibility(request: OpenAiAllowanceRequest, validFrom: Instant,
  expiresAt: Instant, provenance: String)
trait OpenAiDailyIneligibilityAuthority {
  def determination(request: OpenAiAllowanceRequest): Option[OpenAiDailyIneligibility]
  def verify(evidence: OpenAiDailyIneligibility): Boolean
}
sealed trait OpenAiBudgetAdmission
final case class OpenAiDailyAdmission(reservation: OpenAiAllowanceReservation) extends OpenAiBudgetAdmission
final case class OpenAiCreditAdmission(request: OpenAiAllowanceRequest, microunits: Long) extends OpenAiBudgetAdmission

private[ai] enum OpenAiDailyRouteResult {
  case Reserved(reservation: OpenAiAllowanceReservation)
  case KnownExhausted
  case MachineShareExhausted
  case Denied
}

/** An authoritative acknowledgment is the only positive result. No reservation is released,
  * including after timeout or an uncertain provider effect. The caller must dispatch exactly the
  * request and output bound described in the verified grant.
  */
final class OpenAiTaskAllowanceLedger(store: EntityStore, verifier: OpenAiAllowanceGrantVerifier,
    executor: ExecutorService, now: () => Instant = () => RuntimeConfig.DEFAULT_EXECUTION_CLOCK.clock.instant(),
    nanoTime: () => Long = () => System.nanoTime(),
    creditVerifier: OpenAiCreditGrantVerifier = null,
    dailyIneligibility: OpenAiDailyIneligibilityAuthority = null,
    dailyStore: Option[ManagedComponentDataStore] = None,
    creditStore: Option[ManagedComponentDataStore] = None) {
  import OpenAiTaskAllowanceLedger.*

  private def _with_daily_store[A](context: ExecutionContext, unavailable: => A)
      (operation: ExecutionContext => A): A = dailyStore match {
    case Some(binding) => binding.useC(context)(scoped => Consequence(operation(scoped))).toOption.getOrElse(unavailable)
    case None => operation(context)
  }

  private def _with_credit_store[A](context: ExecutionContext, unavailable: => A)
      (operation: ExecutionContext => A): A = creditStore match {
    case Some(binding) => binding.useC(context)(scoped => Consequence(operation(scoped))).toOption.getOrElse(unavailable)
    case None => operation(context)
  }

  /** One live owner retains the durable organization/request claim for its entire route.
    * A failed or timed-out operation seals it; no later caller can recover the claim.
    */
  private[ai] final class DailyRouteOwner(organization: String, requestId: String) {
    private var claimed = false
    private var sealedRoute = false
    private var _retryable_reservation: Option[OpenAiAllowanceReservation] = None

    // The durable claim and token reservation remain charged. Only this live owner can try the next pool.
    def continueAfterConfirmedNonDispatch(reservation: OpenAiAllowanceReservation, deadline: Long): Boolean = synchronized {
      if (!sealedRoute || !_retryable_reservation.contains(reservation) || deadline - nanoTime() <= 0) false
      else {
        _retryable_reservation = None
        sealedRoute = false
        true
      }
    }

    def reserve(request: OpenAiAllowanceRequest, grant: OpenAiAllowanceGrant, externalTokens: Long,
        marginPercent: Int, deadline: Long, externalProvenance: String = "fixture-unspecified", machineShare: Int = 100,
        workOrder: Boolean = false)
        (using context: ExecutionContext): OpenAiDailyRouteResult = synchronized {
      if (sealedRoute || request == null || request.scope == null || grant == null ||
          request.requestDigest == null || grant.expiresAt == null ||
          request.scope.organization != organization || request.requestId != requestId ||
          externalTokens < 0 || externalProvenance == null || externalProvenance.isEmpty ||
          marginPercent < 1 || marginPercent > 99 || machineShare < 0 || machineShare > 100 || executor == null ||
          deadline - nanoTime() <= 0) { sealedRoute = true; return OpenAiDailyRouteResult.Denied }
      _retryable_reservation = None
      val alreadyClaimed = claimed
      val result = try {
        val future = executor.submit(new Callable[OpenAiDailyRouteResult] {
          def call(): OpenAiDailyRouteResult = _with_daily_store[OpenAiDailyRouteResult](context, OpenAiDailyRouteResult.Denied) { scoped =>
            given ExecutionContext = scoped
            try {
            val at = now()
            val validText = (s: String) => s != null && s.nonEmpty && s.length <= 512 && s.trim == s
            if (store == null || verifier == null || request.scope.day == null ||
                !validText(request.scope.organization) || !validText(request.scope.modelPool) ||
                !validText(request.requestId) || !request.requestDigest.matches("[0-9a-f]{64}") ||
                request.inputTokens <= 0 || request.outputTokens <= 0 || grant == null || grant.request != request ||
                grant.allowanceTokens <= 0 || !validText(grant.allocationProvenance) || grant.expiresAt == null ||
                !validTime(request, grant, at) || !verifier.verify(grant) || deadline - nanoTime() <= 0)
              OpenAiDailyRouteResult.Denied
            else if (!alreadyClaimed && !_claim(request, deadline)) OpenAiDailyRouteResult.Denied
            else {
              val total = Math.addExact(request.inputTokens, request.outputTokens)
              _select_daily(request, grant, total, deadline, marginPercent, externalTokens, Some(externalProvenance), machineShare) match {
                case DailySelection.Reserved(r) => OpenAiDailyRouteResult.Reserved(r)
                case DailySelection.Unavailable => OpenAiDailyRouteResult.KnownExhausted
                case DailySelection.MachineShareExhausted => OpenAiDailyRouteResult.MachineShareExhausted
                case DailySelection.Denied(_) => OpenAiDailyRouteResult.Denied
              }
            }
            } catch { case NonFatal(_) => OpenAiDailyRouteResult.Denied }
          }
        })
        val remaining = deadline - nanoTime()
        if (remaining <= 0) { future.cancel(false); OpenAiDailyRouteResult.Denied }
        else try future.get(remaining, TimeUnit.NANOSECONDS)
        catch { case NonFatal(_) => future.cancel(false); OpenAiDailyRouteResult.Denied }
      } catch { case NonFatal(_) => OpenAiDailyRouteResult.Denied }
      if (deadline - nanoTime() <= 0 || !validTime(request, grant, now())) {
        sealedRoute = true
        OpenAiDailyRouteResult.Denied
      } else result match {
        case OpenAiDailyRouteResult.KnownExhausted => claimed = true; result
        case OpenAiDailyRouteResult.MachineShareExhausted if workOrder => claimed = true; result
        case OpenAiDailyRouteResult.Reserved(reservation) if workOrder =>
          claimed = true
          sealedRoute = true
          _retryable_reservation = Some(reservation)
          result
        case _ => sealedRoute = true; result
      }
    }
  }

  private[openai] def dailyRoute(organization: String, requestId: String): DailyRouteOwner =
    new DailyRouteOwner(organization, requestId)

  /** Observation only. The caller verifies the current allocation and external bound. */
  private[openai] def dailyUsed(scope: OpenAiAllowanceScope, limit: Long)(using context: ExecutionContext): Either[String, Long] =
    _with_daily_store[Either[String, Long]](context, Left("Daily machine ledger is unavailable")) { scoped =>
      _read_daily_used(scope, limit)(using scoped)
    }

  private def _read_daily_used(scope: OpenAiAllowanceScope, limit: Long)(using ExecutionContext): Either[String, Long] = try {
    ensureCollection(store)
    for {
      id <- take(entityId(scope)).toRight("Invalid daily ledger identity")
      observed <- take(store.loadDetached[LedgerEntity](id)).toRight("Daily ledger read failed")
      used <- observed match {
        case None => Right(0L)
        case Some(carrier) =>
          decode(carrier.entity.canonical).filter { case (savedScope, savedLimit, entries) =>
            carrier.entity.id == id && carrier.revision.value > 0L && savedScope == scope &&
              savedLimit == limit && entries.size < MaxEntries
          }.map(entry => _daily_used(entry._3)).toRight("Daily ledger cannot serve the verified allocation")
      }
    } yield used
  } catch { case NonFatal(_) => Left("Daily ledger observation unavailable") }

  def reserve(request: OpenAiAllowanceRequest, grant: Option[OpenAiAllowanceGrant], deadlineNanos: Long)
      (using context: ExecutionContext): Either[String, OpenAiAllowanceReservation] = {
    if (executor == null || deadlineNanos - nanoTime() <= 0) return Left("Deadline or executor unavailable")
    try {
      val future = executor.submit(new Callable[Either[String, OpenAiAllowanceReservation]] {
        def call(): Either[String, OpenAiAllowanceReservation] =
          _with_daily_store[Either[String, OpenAiAllowanceReservation]](context, Left("Daily machine ledger is unavailable")) { scoped =>
            reserveWithinDeadline(request, grant, deadlineNanos)(using scoped)
          }
      })
      val remaining = deadlineNanos - nanoTime()
      if (remaining <= 0) { future.cancel(false); Left("Deadline expired") }
      else try {
        val result = future.get(remaining, TimeUnit.NANOSECONDS)
        if (deadlineNanos - nanoTime() <= 0) Left("Deadline expired")
        else result match {
          case Right(reservation) if !validTime(reservation.request, grant.get, now()) =>
            Left("Grant or provider day expired")
          case _ => result
        }
      } catch { case NonFatal(_) => future.cancel(false); Left("Reservation outcome unavailable") }
    } catch { case NonFatal(_) => Left("Reservation outcome unavailable") }
  }

  /** Claims the request once, then tries the daily allowance before the verified credit allocation.
    * A missing daily grant requires a verified host determination; a malformed or unverifiable grant is
    * a terminal failure. A returned failure never authorizes dispatch or claim reuse.
    */
  private final case class BoundedAdmission(admission: OpenAiBudgetAdmission, ineligibility: Option[OpenAiDailyIneligibility])

  def reserveDailyFirst(request: OpenAiAllowanceRequest, daily: Option[OpenAiAllowanceGrant],
      credit: Option[OpenAiCreditGrant], deadlineNanos: Long)
      (using context: ExecutionContext): Either[String, OpenAiBudgetAdmission] = {
    reserveDailyFirst(request, daily, credit, deadlineNanos, 0)
  }

  private[openai] def reserveDailyFirst(request: OpenAiAllowanceRequest, daily: Option[OpenAiAllowanceGrant],
      credit: Option[OpenAiCreditGrant], deadlineNanos: Long, marginPercent: Int, retainCreditObservation: Boolean = false,
      machineShare: Int = 100)
      (using context: ExecutionContext): Either[String, OpenAiBudgetAdmission] = {
    if (marginPercent < 0 || marginPercent > 99 || machineShare < 0 || machineShare > 100)
      return Left("Invalid daily margin or machine share")
    if (executor == null || deadlineNanos - nanoTime() <= 0) return Left("Deadline or executor unavailable")
    try {
      val future = executor.submit(new Callable[Either[String, BoundedAdmission]] {
        def call(): Either[String, BoundedAdmission] =
          _with_daily_store[Either[String, BoundedAdmission]](context, Left("Daily machine ledger is unavailable")) { scoped =>
            _reserve_daily_first(request, daily, credit, deadlineNanos, marginPercent, retainCreditObservation, machineShare)(using scoped)
          }
      })
      val remaining = deadlineNanos - nanoTime()
      if (remaining <= 0) { future.cancel(false); Left("Deadline expired") }
      else {
        val result = future.get(remaining, TimeUnit.NANOSECONDS)
        result.flatMap { bounded =>
          val instant = now()
          val valid = bounded.admission match {
            case _: OpenAiDailyAdmission => daily.exists(g => validTime(request, g, instant))
            case _: OpenAiCreditAdmission =>
              credit.exists(g => _credit_time(g, instant)) &&
                request.scope.day == instant.atZone(ZoneOffset.UTC).toLocalDate &&
                daily.forall(g => validTime(request, g, instant)) &&
                (daily.nonEmpty || bounded.ineligibility.exists(e =>
                  !instant.isBefore(e.validFrom) && instant.isBefore(e.expiresAt)))
          }
          if (!valid || deadlineNanos - nanoTime() <= 0) Left("Deadline, grant or provider day expired")
          else Right(bounded.admission)
        }
      }
    } catch { case NonFatal(_) => Left("Reservation outcome unavailable") }
  }

  /** Explicit credit route, sharing the same durable claim and credit balance as daily-first. */
  private[openai] def reserveComplimentaryCredit(request: OpenAiAllowanceRequest, grant: OpenAiCreditGrant,
      deadline: Long)(using ctx: ExecutionContext): Either[String, OpenAiCreditAdmission] = {
    if (executor == null || deadline - nanoTime() <= 0) return Left("Deadline or executor unavailable")
    try {
      val future = executor.submit(new Callable[Either[String, OpenAiCreditAdmission]] {
        def call(): Either[String, OpenAiCreditAdmission] =
          _with_credit_store(ctx, Left("Credit ledger binding unavailable")) { scoped =>
            _reserve_complimentary_credit(request, grant, deadline)(using scoped)
          }
      })
      val remaining = deadline - nanoTime()
      if (remaining <= 0) { future.cancel(false); Left("Deadline expired") }
      else {
        val answer = future.get(remaining, TimeUnit.NANOSECONDS)
        if (deadline - nanoTime() <= 0 || !_credit_time(grant, now())) Left("Credit reservation expired") else answer
      }
    } catch { case NonFatal(_) => Left("Credit reservation outcome unavailable") }
  }

  private def _reserve_complimentary_credit(request: OpenAiAllowanceRequest, grant: OpenAiCreditGrant,
      deadline: Long)(using ExecutionContext): Either[String, OpenAiCreditAdmission] = try {
    val at = now()
    def _text_(s: String): Boolean = s != null && s.nonEmpty && s == s.trim && s.length <= 512 && !s.exists(_.isControl)
    if (store == null || request == null || request.scope == null || request.scope.day == null ||
        request.scope.day != at.atZone(ZoneOffset.UTC).toLocalDate || !_text_(request.scope.organization) ||
        !_text_(request.scope.modelPool) || !_text_(request.requestId) || request.requestDigest == null ||
        !request.requestDigest.matches("[0-9a-f]{64}") || request.inputTokens <= 0 || request.outputTokens <= 0 ||
        grant == null || creditVerifier == null || grant.request != request || !_text_(grant.allocationId) ||
        !_text_(grant.allocationProvenance) || grant.validFrom == null || grant.expiresAt == null ||
        !_credit_time(grant, at) || grant.allocationMicrounits <= 0 || grant.requestMicrounits <= 0 ||
        grant.requestMicrounits > grant.allocationMicrounits || !creditVerifier.verify(grant))
      return Left("Invalid or unverified complimentary credit grant")
    if (!_claim(request, deadline)) return Left("Request claim unavailable or already claimed")
    _credit_change(request, grant, deadline, 4, reportexhaustion = true).flatMap { admission =>
      if (deadline - nanoTime() <= 0 || !_credit_time(grant, now())) Left("Credit reservation expired")
      else _update_credit_claim(grant, _claim_body(request), _credit_claim(grant, None),
        Some(deadline), 4).map(_ => admission)
    }
  } catch { case NonFatal(_) => Left("Credit reservation unavailable") }

  private def _reserve_daily_first(request: OpenAiAllowanceRequest, daily: Option[OpenAiAllowanceGrant],
      credit: Option[OpenAiCreditGrant], deadline: Long, marginpercent: Int, retaincreditobservation: Boolean,
      machineshare: Int)
      (using ctx: ExecutionContext): Either[String, BoundedAdmission] = try {
    val text = (s: String) => s != null && s.nonEmpty && s.length <= 512 && s.trim == s
    val instant = now()
    if (store == null || request == null || request.scope == null || !text(request.scope.organization) ||
        !text(request.scope.modelPool) || request.scope.day == null ||
        request.scope.day != instant.atZone(ZoneOffset.UTC).toLocalDate || !text(request.requestId) ||
        request.requestDigest == null || !request.requestDigest.matches("[0-9a-f]{64}") ||
        request.inputTokens <= 0 || request.outputTokens <= 0 || deadline - nanoTime() <= 0)
      return Left("Invalid request or deadline")
    val total = Math.addExact(request.inputTokens, request.outputTokens)
    daily.foreach { g =>
      if (g == null || verifier == null || g.request != request || g.expiresAt == null ||
          !validTime(request, g, instant) || !text(g.allocationProvenance) || g.allowanceTokens <= 0 || !verifier.verify(g))
        return Left("Invalid or unverified daily grant")
    }
    val ineligible = if (daily.isEmpty && dailyIneligibility != null)
      dailyIneligibility.determination(request) else None
    def validIneligibility(at: Instant): Boolean = ineligible.exists { e =>
      e != null && e.request == request && e.validFrom != null && e.expiresAt != null &&
        !at.isBefore(e.validFrom) && at.isBefore(e.expiresAt) && text(e.provenance) &&
        dailyIneligibility.verify(e)
    }
    if (daily.isEmpty && !validIneligibility(instant)) return Left("Daily eligibility unknown or unverified")
    if (deadline - nanoTime() <= 0 || !_claim(request, deadline)) return Left("Request claim unavailable or already claimed")
    daily match {
      case Some(g) => _select_daily(request, g, total, deadline, marginpercent, machineshare = machineshare) match {
        case DailySelection.Reserved(r) =>
          if (deadline - nanoTime() <= 0 || !validTime(request, g, now())) return Left("Daily boundary expired")
          return Right(BoundedAdmission(OpenAiDailyAdmission(r), None))
        case DailySelection.Unavailable => ()
        case DailySelection.MachineShareExhausted => return Left("Daily machine allowance exhausted")
        case DailySelection.Denied(error) => return Left(error)
      }
      case None => ()
    }
    if (deadline - nanoTime() <= 0 || request.scope.day != now().atZone(ZoneOffset.UTC).toLocalDate ||
        daily.exists(g => !validTime(request, g, now())) ||
        (daily.isEmpty && !validIneligibility(now()))) return Left("Daily boundary expired")
    val g = credit.getOrElse(return Left(
      if (retaincreditobservation && daily.nonEmpty) AiTaskRunner.knownAllowanceExhaustion else "Missing verified credit grant"))
    if (g == null || creditVerifier == null || g.request != request || !text(g.allocationId) ||
        !text(g.allocationProvenance) || g.validFrom == null || g.expiresAt == null ||
        !_credit_time(g, now()) || g.allocationMicrounits <= 0 || g.requestMicrounits <= 0 ||
        g.requestMicrounits > g.allocationMicrounits || !creditVerifier.verify(g))
      return Left("Invalid or unverified credit grant")
    if (deadline - nanoTime() <= 0) return Left("Deadline expired")
    val result = _credit_change(request, g, deadline, 4, retaincreditobservation).flatMap { admission =>
      if (retaincreditobservation)
        _update_credit_claim(g, _claim_body(request), _credit_claim(g, None), Some(deadline), 4).map(_ => admission)
      else Right(admission)
    }
    if (deadline - nanoTime() <= 0 || !_credit_time(g, now()) ||
        (daily.isEmpty && !validIneligibility(now())) || request.scope.day != now().atZone(ZoneOffset.UTC).toLocalDate) Left("Deadline, provider day or credit grant expired") else result.map(admission => BoundedAdmission(admission, ineligible))
  } catch { case NonFatal(_) => Left("Reservation outcome unavailable") }

  private enum DailySelection {
    case Reserved(reservation: OpenAiAllowanceReservation)
    case Unavailable
    case MachineShareExhausted
    case Denied(reason: String)
  }

  private def _select_daily(request: OpenAiAllowanceRequest, grant: OpenAiAllowanceGrant, total: Long,
      deadline: Long, marginPercent: Int, externalTokens: Long = 0L, externalProvenance: Option[String] = None,
      machineshare: Int = 100)
      (using ctx: ExecutionContext): DailySelection = {
    val organizationcutoff = math.max(0L, dailyCutoff(grant.allowanceTokens, marginPercent) - externalTokens)
    val cutoff = dailyMachineCutoff(grant.allowanceTokens, marginPercent, externalTokens, machineshare)
    def _exhausted_(): DailySelection =
      if (cutoff < organizationcutoff) DailySelection.MachineShareExhausted
      else DailySelection.Unavailable
    val source = externalProvenance.map(p => Json.obj("allocation" -> Json.fromString(grant.allocationProvenance),
      "externalTokens" -> Json.fromLong(externalTokens), "externalProvenance" -> Json.fromString(p)).noSpaces)
    if (total > cutoff) _exhausted_()
    else change(request, grant, total, deadline, 4, cutoff, retryConflicts = false, source = source) match {
      case Right(reservation) => DailySelection.Reserved(reservation)
      case Left("Allowance exhausted") => _exhausted_()
      case Left(reason) => DailySelection.Denied(reason)
    }
  }

  private def _credit_time(grant: OpenAiCreditGrant, instant: Instant): Boolean =
    !instant.isBefore(grant.validFrom) && instant.isBefore(grant.expiresAt)

  private def _claim(request: OpenAiAllowanceRequest, deadline: Long)(using ctx: ExecutionContext): Boolean = {
    if (deadline - nanoTime() <= 0) return false
    ensureCollection(store)
    val id = take(_key_id("claim", request.scope.organization, request.requestId)).getOrElse(return false)
    if (deadline - nanoTime() <= 0) return false
    store.create(LedgerEntity(id, _claim_body(request))) match {
      case Consequence.Success(_) => deadline - nanoTime() > 0
      case _ => false
    }
  }

  private[openai] def creditRemaining(allocation: OpenAiCreditAllocation)(using context: ExecutionContext): Either[String, Long] =
    _with_credit_store(context, Left("Credit ledger binding unavailable")) { scoped => _credit_remaining(allocation)(using scoped) }

  private def _credit_remaining(allocation: OpenAiCreditAllocation)(using ExecutionContext): Either[String, Long] = try {
    def _current_(): Boolean = {
      val at = now()
      !at.isBefore(allocation.validFrom) && at.isBefore(allocation.expiresAt)
    }
    if (creditVerifier == null || !_current_() || !creditVerifier.verifyAllocation(allocation))
      Left("Complimentary credit evidence is missing or expired")
    else {
      ensureCollection(store)
      for {
        id <- take(_key_id("credit", allocation.organization, allocation.allocationId)).toRight("Invalid allocation identity")
        observed <- take(store.loadDetached[LedgerEntity](id)).toRight("Credit ledger read failed")
        used <- observed match {
          case None => Right(0L)
          case Some(carrier) =>
            parser.parse(carrier.entity.canonical).toOption.flatMap(_.hcursor.get[Long]("used").toOption)
              .filter(n => carrier.entity.id == id && carrier.revision.value > 0L && n >= 0 &&
                n <= allocation.allocationMicrounits && carrier.entity.canonical ==
                  _credit_encode(allocation.organization, allocation.allocationId, allocation.validFrom,
                    allocation.expiresAt, allocation.allocationMicrounits, allocation.allocationProvenance, n))
              .toRight("Credit ledger does not match the verified allocation")
        }
        remaining <- Either.cond(_current_(), allocation.allocationMicrounits - used,
          "Complimentary credit evidence expired during the check")
      } yield remaining
    }
  } catch { case NonFatal(_) => Left("Credit ledger observation unavailable") }

  private def _credit_change(request: OpenAiAllowanceRequest, grant: OpenAiCreditGrant, deadline: Long,
      attempts: Int, reportexhaustion: Boolean)(using ctx: ExecutionContext): Either[String, OpenAiCreditAdmission] = {
    if (attempts <= 0 || deadline - nanoTime() <= 0 || !_credit_time(grant, now())) return Left("Credit boundary expired")
    try {
      val id = take(_key_id("credit", request.scope.organization, grant.allocationId)).getOrElse(return Left("Invalid allocation identity"))
      take(store.loadDetached[LedgerEntity](id)) match {
        case None => Left("Credit ledger read failed")
        case Some(None) =>
          val initial = _credit_encode(request.scope.organization, grant, 0L)
          if (deadline - nanoTime() <= 0 || !_credit_time(grant, now())) return Left("Credit boundary expired")
          store.create(LedgerEntity(id, initial)) match {
            case Consequence.Success(_) => _credit_change(request, grant, deadline, attempts - 1, reportexhaustion)
            case Consequence.Failure(c) if c.observation.taxonomy == Taxonomy.dataStoreDuplicate =>
              _credit_change(request, grant, deadline, attempts - 1, reportexhaustion)
            case _ => Left("Credit ledger creation outcome unavailable")
          }
        case Some(Some(carrier)) =>
          val c = parser.parse(carrier.entity.canonical).toOption.get.hcursor
          val used = c.get[Long]("used").toOption.get
          if (carrier.entity.id != id || carrier.revision.value <= 0 || used < 0 || used > grant.allocationMicrounits ||
              carrier.entity.canonical != _credit_encode(request.scope.organization, grant, used))
            return Left("Credit allocation conflict or exhausted")
          if (used > grant.allocationMicrounits - grant.requestMicrounits)
            return Left(if (reportexhaustion) AiTaskRunner.knownAllowanceExhaustion else "Credit allocation conflict or exhausted")
          val next = LedgerEntity(id, _credit_encode(request.scope.organization, grant, Math.addExact(used, grant.requestMicrounits)))
          val revision = carrier.revision
          val policy = EntityMutationExecutionPolicy(concurrencyPolicy = EntityConcurrencyPolicy.Optimistic,
            preconditionPolicy = RevisionPreconditionPolicy.ObservedRequired, observedRevision = Some(revision))
          if (deadline - nanoTime() <= 0 || !_credit_time(grant, now())) return Left("Credit boundary expired")
          store.updateDetached(next, Some(revision), policy) match {
            case Consequence.Success(ack) if ack.entity == next && ack.revision.value > revision.value =>
              Right(OpenAiCreditAdmission(request, grant.requestMicrounits))
            case Consequence.Failure(c) if c.observation.cause.descriptor.facets.contains(
                Descriptor.Facet.Reason("stale-entity-revision")) =>
              _credit_change(request, grant, deadline, attempts - 1, reportexhaustion)
            case _ => Left("Credit ledger update outcome unavailable")
          }
      }
    } catch { case NonFatal(_) => Left("Credit ledger operation unavailable") }
  }

  /** Attach one verified usage observation to the admitted claim without changing the credit debit. */
  private[openai] def settleCredit(admission: OpenAiCreditAdmission, grant: OpenAiCreditGrant,
      input: Long, output: Long, responseId: String)(using context: ExecutionContext): Either[String, Unit] =
    if (admission == null || grant == null || admission.request != grant.request ||
        admission.microunits != grant.requestMicrounits || admission.microunits <= 0)
      Left("Credit reservation mismatch")
    else if (!_valid_observation(admission.request, input, output, responseId)) Left("Invalid usage observation")
    else _with_credit_store(context, Left("Credit ledger binding unavailable")) { scoped =>
      val recorded = _credit_claim(grant, None)
      val observed = _credit_claim(grant, Some((input, output, responseId)))
      _update_credit_claim(grant, recorded, observed, None, 8, Some(responseId))(using scoped)
    }

  private def _attribute_credit_response(grant: OpenAiCreditGrant, responseId: String, observation: String)
      (using ExecutionContext): Either[String, Unit] = {
    val id = take(_key_id("credit-response", grant.request.scope.organization, responseId))
      .getOrElse(return Left("Invalid credit response identity"))
    val attributed = LedgerEntity(id, observation)
    store.create(attributed) match {
      case Consequence.Success(_) => Right(())
      case Consequence.Failure(c) if c.observation.taxonomy == Taxonomy.dataStoreDuplicate =>
        val existing = take(store.loadDetached[LedgerEntity](id)).flatten
        if (existing.exists(_.entity == attributed)) Right(()) else Left("Credit response already attributed")
      case _ => Left("Credit response claim unavailable")
    }
  }

  private def _update_credit_claim(grant: OpenAiCreditGrant, expected: String, replacement: String,
      deadline: Option[Long], attempts: Int, responseId: Option[String] = None)
      (using ExecutionContext): Either[String, Unit] = try {
    if (attempts <= 0 || deadline.exists(_ - nanoTime() <= 0)) return Left("Credit claim update unavailable")
    ensureCollection(store)
    val request = grant.request
    val id = take(_key_id("claim", request.scope.organization, request.requestId))
      .getOrElse(return Left("Invalid credit claim identity"))
    val carrier = take(store.loadDetached[LedgerEntity](id)).flatten.getOrElse(return Left("Credit claim unavailable"))
    if (carrier.entity.id != id || carrier.revision.value <= 0) return Left("Credit claim mismatch")
    val canonical = carrier.entity.canonical
    if (canonical != expected && canonical != replacement) return Left("Credit claim conflict")
    val attributed = responseId.fold[Either[String, Unit]](Right(()))(
      _attribute_credit_response(grant, _, replacement))
    attributed.flatMap { _ =>
      if (canonical == replacement) Right(())
      else if (deadline.exists(_ - nanoTime() <= 0)) Left("Credit claim update unavailable")
      else {
        val next = LedgerEntity(id, replacement)
        val revision = carrier.revision
        val policy = EntityMutationExecutionPolicy(concurrencyPolicy = EntityConcurrencyPolicy.Optimistic,
          preconditionPolicy = RevisionPreconditionPolicy.ObservedRequired, observedRevision = Some(revision))
        store.updateDetached(next, Some(revision), policy) match {
          case Consequence.Success(ack) if ack.entity == next && ack.revision.value > revision.value => Right(())
          case Consequence.Failure(c) if c.observation.cause.descriptor.facets.contains(
              Descriptor.Facet.Reason("stale-entity-revision")) =>
            _update_credit_claim(grant, expected, replacement, deadline, attempts - 1, responseId)
          case _ => Left("Credit claim update outcome unavailable")
        }
      }
    }
  } catch { case NonFatal(_) => Left("Credit claim update outcome unavailable") }

  private def _valid_observation(request: OpenAiAllowanceRequest, input: Long, output: Long, responseid: String): Boolean =
    input >= 0 && output >= 0 && input <= request.inputTokens && output <= request.outputTokens &&
      responseid != null && responseid.nonEmpty && responseid.length <= 512 && responseid.trim == responseid &&
      !responseid.exists(_.isControl)

  /** Records one request-bound observation on the original daily ledger row. */
  private[openai] def settle(reservation: OpenAiAllowanceReservation, input: Long, output: Long,
      responseId: String)(using ctx: ExecutionContext): Either[String, Unit] =
    _with_daily_store[Either[String, Unit]](ctx, Left("Daily machine ledger is unavailable")) { scoped =>
      _settle(reservation, input, output, responseId)(using scoped)
    }

  private def _settle(reservation: OpenAiAllowanceReservation, input: Long, output: Long,
      responseid: String)(using ctx: ExecutionContext): Either[String, Unit] = {
    val request = reservation.request
    if (!_valid_observation(request, input, output, responseid)) return Left("Invalid usage observation")
    def update(attempts: Int): Either[String, Unit] = try {
      if (attempts <= 0) return Left("Settlement conflict")
      ensureCollection(store)
      val id = take(entityId(request.scope)).getOrElse(return Left("Invalid ledger identity"))
      val carrier = take(store.loadDetached[LedgerEntity](id)).flatten.getOrElse(return Left("Ledger unavailable"))
      val current = decode(carrier.entity.canonical).getOrElse(return Left("Invalid stored ledger"))
      if (carrier.entity.id != id || carrier.revision.value <= 0 || current._1 != request.scope)
        return Left("Ledger scope conflict")
      val index = current._3.indexWhere(e => e._1 == request.requestId && e._2 == request.requestDigest && e._3 == reservation.totalTokens)
      if (index < 0 || Math.addExact(request.inputTokens, request.outputTokens) != reservation.totalTokens)
        return Left("Reservation mismatch")
      val entry = current._3(index)
      val observation = (input, output, responseid)
      entry._5 match {
        case Some(existing) => if (existing == observation) Right(()) else Left("Settlement conflict")
        case None =>
          val entries = current._3.updated(index, (entry._1, entry._2, entry._3, entry._4, Some(observation)))
          val next = LedgerEntity(id, encode(current._1, current._2, entries))
          val revision = carrier.revision
          val policy = EntityMutationExecutionPolicy(concurrencyPolicy = EntityConcurrencyPolicy.Optimistic,
            preconditionPolicy = RevisionPreconditionPolicy.ObservedRequired, observedRevision = Some(revision))
          store.updateDetached(next, Some(revision), policy) match {
            case Consequence.Success(ack) if ack.entity == next && ack.revision.value > revision.value => Right(())
            case Consequence.Failure(c) if c.observation.cause.descriptor.facets.contains(
                Descriptor.Facet.Reason("stale-entity-revision")) => update(attempts - 1)
            case _ => Left("Settlement outcome unavailable")
          }
      }
    } catch { case NonFatal(_) => Left("Settlement outcome unavailable") }
    update(8)
  }

  private def validTime(request: OpenAiAllowanceRequest, grant: OpenAiAllowanceGrant, instant: Instant): Boolean =
    request.scope.day == instant.atZone(ZoneOffset.UTC).toLocalDate && grant.expiresAt.isAfter(instant)

  private def reserveWithinDeadline(request: OpenAiAllowanceRequest, grant: Option[OpenAiAllowanceGrant],
      deadlineNanos: Long)(using context: ExecutionContext): Either[String, OpenAiAllowanceReservation] = {
    try {
      if (deadlineNanos - nanoTime() <= 0) return Left("Deadline expired")
      val g = grant.getOrElse(return Left("Missing verified grant"))
      val instant = now()
      val validText = (s: String) => s != null && s.nonEmpty && s.length <= 512 && s.trim == s
      if (store == null || verifier == null || request == null || request.scope == null ||
          !validText(request.scope.organization) || !validText(request.scope.modelPool) ||
          request.scope.day == null || request.scope.day != instant.atZone(ZoneOffset.UTC).toLocalDate ||
          !validText(request.requestId) || request.requestDigest == null ||
          !request.requestDigest.matches("[0-9a-f]{64}") || request.inputTokens <= 0 || request.outputTokens <= 0 ||
          g.request != request || g.expiresAt == null || !g.expiresAt.isAfter(instant) ||
          !validText(g.allocationProvenance) || g.allowanceTokens <= 0 || !verifier.verify(g))
        return Left("Invalid or unverified grant")
      val total = Math.addExact(request.inputTokens, request.outputTokens)
      if (total > g.allowanceTokens || deadlineNanos - nanoTime() <= 0) return Left("Allowance or deadline exhausted")
      if (!_claim(request, deadlineNanos)) return Left("Request claim unavailable or already claimed")
      val result = change(request, g, total, deadlineNanos, 4, g.allowanceTokens)
      if (deadlineNanos - nanoTime() <= 0 || !validTime(request, g, now())) Left("Deadline, grant or provider day expired")
      else result
    } catch { case NonFatal(_) => Left("Reservation outcome unavailable") }
  }

  private def change(request: OpenAiAllowanceRequest, grant: OpenAiAllowanceGrant, total: Long,
      deadline: Long, attempts: Int, cutoff: Long, retryConflicts: Boolean = true, source: Option[String] = None)
      (using ctx: ExecutionContext): Either[String, OpenAiAllowanceReservation] = {
    if (attempts <= 0 || deadline - nanoTime() <= 0 || !validTime(request, grant, now())) return Left("Reservation deadline or provider day expired")
    try {
      ensureCollection(store)
      val id = take(entityId(request.scope)).getOrElse(return Left("Invalid ledger identity"))
      take(store.loadDetached[LedgerEntity](id)) match {
        case None => Left("Ledger read failed")
        case Some(None) =>
          val empty = LedgerEntity(id, encode(request.scope, grant.allowanceTokens, Vector.empty))
          if (deadline - nanoTime() <= 0 || !validTime(request, grant, now())) return Left("Deadline, grant or provider day expired")
          store.create(empty) match {
            case Consequence.Success(_) => change(request, grant, total, deadline, attempts - 1, cutoff, retryConflicts, source)
            case Consequence.Failure(c) if c.observation.taxonomy == Taxonomy.dataStoreDuplicate && retryConflicts =>
              change(request, grant, total, deadline, attempts - 1, cutoff, retryConflicts, source)
            case _ => Left("Ledger creation outcome unavailable")
          }
        case Some(Some(carrier)) =>
          val current = decode(carrier.entity.canonical).getOrElse(return Left("Invalid stored ledger"))
          if (carrier.entity.id != id || carrier.revision.value <= 0 || current._1 != request.scope ||
              current._2 != grant.allowanceTokens || current._3.size >= MaxEntries ||
              current._3.exists(_._1 == request.requestId)) return Left("Ledger scope, capacity or request conflict")
          val used = _daily_used(current._3)
          if (total > cutoff || used > cutoff - total) return Left("Allowance exhausted")
          val next = LedgerEntity(id, encode(request.scope, grant.allowanceTokens,
            current._3 :+ ((request.requestId, request.requestDigest, total, source.getOrElse(grant.allocationProvenance), None))))
          val revision = carrier.revision
          val policy = EntityMutationExecutionPolicy(concurrencyPolicy = EntityConcurrencyPolicy.Optimistic,
            preconditionPolicy = RevisionPreconditionPolicy.ObservedRequired, observedRevision = Some(revision))
          if (deadline - nanoTime() <= 0 || !validTime(request, grant, now())) return Left("Deadline, grant or provider day expired")
          store.updateDetached(next, Some(revision), policy) match {
            case Consequence.Success(ack) if ack.entity == next && ack.revision.value > revision.value =>
              Right(OpenAiAllowanceReservation(request, total))
            case Consequence.Failure(c) if c.observation.cause.descriptor.facets.contains(
                Descriptor.Facet.Reason("stale-entity-revision")) && retryConflicts =>
              change(request, grant, total, deadline, attempts - 1, cutoff, retryConflicts, source)
            case _ => Left("Ledger update outcome unavailable")
          }
      }
    } catch { case NonFatal(_) => Left("Ledger operation unavailable") }
  }
}

object OpenAiTaskAllowanceLedger {
  private val MaxEntries = 10000

  private[openai] def prepaidExhaustedC(organization: String, day: LocalDate)(using ExecutionContext)
      : Consequence[Boolean] = Consequence.run {
    val store = new StandardEntityStore
    ensureCollection(store)
    _prepaid_exhaustion(organization, day).flatMap { expected =>
      store.loadDetached[LedgerEntity](expected.id).flatMap {
        case None => Consequence.success(false)
        case Some(saved) if saved.entity == expected && saved.revision.value > 0 => Consequence.success(true)
        case _ => Consequence.operationIllegal("ai.credit.prepaid.observation", "Invalid prepaid exhaustion observation")
      }
    }
  }

  private[openai] def recordPrepaidExhaustionC(organization: String, day: LocalDate)(using ExecutionContext)
      : Consequence[Unit] = Consequence.run {
    val store = new StandardEntityStore
    ensureCollection(store)
    _prepaid_exhaustion(organization, day).flatMap { observed =>
      store.create(observed) match {
        case Consequence.Success(_) => Consequence.unit
        case Consequence.Failure(c) if c.observation.taxonomy == Taxonomy.dataStoreDuplicate =>
          prepaidExhaustedC(organization, day).flatMap { exists =>
            if (exists) Consequence.unit else Consequence.Failure(c)
          }
        case Consequence.Failure(c) => Consequence.Failure(c)
      }
    }
  }

  private def _prepaid_exhaustion(organization: String, day: LocalDate): Consequence[LedgerEntity] =
    _key_id("prepaid-exhaustion", organization, day.toString).map { id =>
      LedgerEntity(id, Json.obj("prepaidOrganization" -> Json.fromString(organization),
        "exhaustedUtcDay" -> Json.fromString(day.toString)).noSpaces)
    }
  private[openai] def dailyCutoff(limit: Long, marginPercent: Int): Long = {
    val usablepercent = 100 - marginPercent
    (limit / 100) * usablepercent + (limit % 100) * usablepercent / 100
  }
  private[openai] def dailyMachineCutoff(limit: Long, marginPercent: Int, externalTokens: Long, share: Int): Long = {
    val usable = dailyCutoff(limit, marginPercent)
    val assigned = dailyCutoff(usable, 100 - share)
    math.min(assigned, math.max(0L, usable - externalTokens))
  }
  private def _daily_used(entries: Vector[Entry]): Long =
    entries.foldLeft(0L)((sum, entry) => Math.addExact(sum, entry._5.fold(entry._3) {
      case (input, output, _) => Math.addExact(input, output)
    }))
  private def take[A](c: Consequence[A]): Option[A] = c match {
    case Consequence.Success(v) => Some(v)
    case _ => None
  }
  private def sha(s: String): String = MessageDigest.getInstance("SHA-256")
    .digest(s.getBytes(StandardCharsets.UTF_8)).map(b => f"${b & 0xff}%02x").mkString
  private def entityId(scope: OpenAiAllowanceScope): Consequence[EntityId] = EntityId.bridgeFromParts(
    major = LedgerEntity.Collection.major, minor = LedgerEntity.Collection.minor,
    collection = LedgerEntity.Collection, timestamp = Instant.EPOCH,
    entropy = sha(Json.arr(Json.fromString(scope.organization), Json.fromString(scope.modelPool),
      Json.fromString(scope.day.toString)).noSpaces))
  private def _key_id(kind: String, organization: String, key: String): Consequence[EntityId] = EntityId.bridgeFromParts(
    major = LedgerEntity.Collection.major, minor = LedgerEntity.Collection.minor,
    collection = LedgerEntity.Collection, timestamp = Instant.EPOCH,
    entropy = sha(Json.arr(Json.fromString(kind), Json.fromString(organization), Json.fromString(key)).noSpaces))
  private def _credit_encode(organization: String, grant: OpenAiCreditGrant, used: Long): String =
    _credit_encode(organization, grant.allocationId, grant.validFrom, grant.expiresAt,
      grant.allocationMicrounits, grant.allocationProvenance, used)

  private def _credit_encode(organization: String, id: String, from: Instant, until: Instant,
      limit: Long, provenance: String, used: Long): String = Json.obj(
    "organization" -> Json.fromString(organization), "allocation" -> Json.fromString(id),
    "from" -> Json.fromString(from.toString), "expires" -> Json.fromString(until.toString),
    "limit" -> Json.fromLong(limit), "source" -> Json.fromString(provenance),
    "used" -> Json.fromLong(used)).noSpaces
  private def _claim_body(request: OpenAiAllowanceRequest): String =
    Json.obj("digest" -> Json.fromString(request.requestDigest)).noSpaces
  private def _credit_claim(grant: OpenAiCreditGrant, observation: Option[(Long, Long, String)]): String = {
    val request = grant.request
    val claim = Json.obj(
      "digest" -> Json.fromString(request.requestDigest),
      "credit" -> Json.obj(
        "organization" -> Json.fromString(request.scope.organization),
        "pool" -> Json.fromString(request.scope.modelPool),
        "day" -> Json.fromString(request.scope.day.toString),
        "request" -> Json.fromString(request.requestId),
        "inputBound" -> Json.fromLong(request.inputTokens),
        "outputBound" -> Json.fromLong(request.outputTokens),
        "allocation" -> Json.fromString(grant.allocationId),
        "from" -> Json.fromString(grant.validFrom.toString),
        "expires" -> Json.fromString(grant.expiresAt.toString),
        "limit" -> Json.fromLong(grant.allocationMicrounits),
        "source" -> Json.fromString(grant.allocationProvenance),
        "debit" -> Json.fromLong(grant.requestMicrounits)))
    observation.fold(claim) { case (input, output, response) =>
      claim.mapObject(_.add("usage", Json.obj("input" -> Json.fromLong(input), "output" -> Json.fromLong(output),
        "response" -> Json.fromString(response))))
    }.noSpaces
  }
  private type Entry = (String, String, Long, String, Option[(Long, Long, String)])
  private def encode(scope: OpenAiAllowanceScope, limit: Long, entries: Vector[Entry]): String = Json.obj(
    "organization" -> Json.fromString(scope.organization), "pool" -> Json.fromString(scope.modelPool),
    "day" -> Json.fromString(scope.day.toString), "limit" -> Json.fromLong(limit),
    "entries" -> Json.fromValues(entries.map { case (id, digest, tokens, source, settlement) => Json.fromJsonObject(
      settlement.fold(io.circe.JsonObject("id" -> Json.fromString(id), "digest" -> Json.fromString(digest),
        "tokens" -> Json.fromLong(tokens), "source" -> Json.fromString(source))) { case (input, output, response) =>
        io.circe.JsonObject("id" -> Json.fromString(id), "digest" -> Json.fromString(digest),
          "tokens" -> Json.fromLong(tokens), "source" -> Json.fromString(source),
          "settlement" -> Json.obj("input" -> Json.fromLong(input), "output" -> Json.fromLong(output),
            "response" -> Json.fromString(response)))
      }) })).noSpaces
  private def decode(s: String): Option[(OpenAiAllowanceScope, Long, Vector[Entry])] = try {
    val c = parser.parse(s).toOption.get.hcursor
    val scope = OpenAiAllowanceScope(c.get[String]("organization").toOption.get,
      c.get[String]("pool").toOption.get, LocalDate.parse(c.get[String]("day").toOption.get))
    val limit = c.get[Long]("limit").toOption.get
    val entries = c.downField("entries").focus.flatMap(_.asArray).get.map { j =>
      val e = j.hcursor
      (e.get[String]("id").toOption.get, e.get[String]("digest").toOption.get,
        e.get[Long]("tokens").toOption.get, e.get[String]("source").toOption.get,
        e.downField("settlement").focus.map { j =>
          val c = j.hcursor
          (c.get[Long]("input").toOption.get, c.get[Long]("output").toOption.get, c.get[String]("response").toOption.get)
        })
    }
    if (limit <= 0 || entries.size > MaxEntries || entries.exists(e => e._1.isEmpty ||
        !e._2.matches("[0-9a-f]{64}") || e._3 <= 0 || e._4.isEmpty || e._5.exists { case (input, output, response) =>
          input < 0 || output < 0 || response.isEmpty || Math.addExact(input, output) > e._3 }) ||
        entries.map(_._1).distinct.size != entries.size ||
        _daily_used(entries) > limit) None
    else Some((scope, limit, entries))
  } catch { case NonFatal(_) => None }

  private final case class LedgerEntity(id: EntityId, canonical: String) {
    def record: Record = Record.dataAuto("id" -> id.value, "canonical" -> canonical)
  }
  private object LedgerEntity {
    val Collection = EntityCollectionId("textus", "ai", "openAiAllowanceLedger")
    private val mapping = EntityStoreRowMapping(Vector(EntityStoreField("canonical", "canonical",
      ValueDomain(XString, Multiplicity.One), EntityStoreFieldBinding.string)),
      (SimpleEntityStorageShapePolicy.managementLogicalFields ++ SimpleEntityStorageShapePolicy.securityIdentityLogicalFields ++
        Vector("name", "permission", "revision")).flatMap(n => Vector(n, SimpleEntityStorageShapePolicy.targetName(n))).toSet - "canonical")
    given EntityPersistent[LedgerEntity] with {
      override def storeRowMapping: Option[EntityStoreRowMapping] = Some(mapping)
      def id(e: LedgerEntity): EntityId = e.id
      def toRecord(e: LedgerEntity): Record = e.record
      override def toStoreRecord(e: LedgerEntity): Record = e.record
      def fromRecord(r: Record): Consequence[LedgerEntity] = for {
        id <- EntityId.createC(r)
        canonical <- r.getString("canonical").filter(_.nonEmpty).map(Consequence.success)
          .getOrElse(Consequence.argumentMissing("canonical"))
      } yield LedgerEntity(id, canonical)
      override def fromStoreRecord(r: Record): Consequence[LedgerEntity] = fromRecord(r)
    }
    given EntityPersistentCreate[LedgerEntity] with {
      override def storeRowMapping: Option[EntityStoreRowMapping] = Some(mapping)
      def id(e: LedgerEntity): Option[EntityId] = Some(e.id)
      def collection(e: LedgerEntity): EntityCollectionId = Collection
      def toRecord(e: LedgerEntity): Record = e.record
      override def toStoreRecord(e: LedgerEntity): Record = e.record
    }
  }
  private def ensureCollection(store: EntityStore)(using ctx: ExecutionContext): Unit = ctx.entitySpace.synchronized {
    ctx.entitySpace.entityOption(LedgerEntity.Collection) match {
      case Some(c) if c.descriptor.revisionBinding.exists(_.representation == EntityRevisionRepresentation.Detached) &&
          c.descriptor.plan.memoryPolicy == EntityMemoryPolicy.StoreOnly &&
          c.descriptor.plan.concurrencyPolicy == EntityConcurrencyPolicy.Optimistic => ()
      case Some(_) => throw new IllegalStateException("Incompatible allowance collection")
      case None =>
        val realm = new EntityRealm[LedgerEntity](LedgerEntity.Collection.name,
          EntityLoader.fromEntityStore(store)(using summon[EntityPersistent[LedgerEntity]], ctx),
          new LocalRef(EntityRealmState(Map.empty)))
        val desc = EntityDescriptor(LedgerEntity.Collection, EntityRuntimePlan[LedgerEntity](
          entityName = LedgerEntity.Collection.name, memoryPolicy = EntityMemoryPolicy.StoreOnly, workingSet = None,
          partitionStrategy = PartitionStrategy.byEntityId, maxPartitions = 1, maxEntitiesPerPartition = MaxEntries,
          concurrencyPolicy = EntityConcurrencyPolicy.Optimistic), summon[EntityPersistent[LedgerEntity]],
          Some(EntityRevisionBinding(EntityRevisionRepresentation.Detached)))
        ctx.entitySpace.registerEntity(LedgerEntity.Collection.name, new EntityCollection(desc, EntityStorage(realm)))
    }
  }
  private final class LocalRef[A](initial: A) extends Ref[Id, A] {
    private var value = initial
    private var revision = 0L
    def get: A = synchronized(value)
    def set(a: A): Unit = synchronized { value = a; revision += 1 }
    def access: (A, A => Boolean) = synchronized {
      val old = value
      val observed = revision
      var used = false
      (old, a => synchronized {
        if (used) false
        else {
          used = true
          if (revision != observed) false
          else { value = a; revision += 1; true }
        }
      })
    }
    def update(f: A => A): Unit = synchronized { value = f(value); revision += 1 }
    def modify[B](f: A => (A, B)): B = synchronized {
      val (a, b) = f(value); value = a; revision += 1; b
    }
    def modifyState[B](state: data.State[A, B]): B = modify(a => state.run(a).value)
    def tryModify[B](f: A => (A, B)): Option[B] = {
      val (old, setOnce) = access
      val (next, result) = f(old)
      if (setOnce(next)) Some(result) else None
    }
    def tryModifyState[B](state: data.State[A, B]): Option[B] = tryModify(a => state.run(a).value)
    def tryUpdate(f: A => A): Boolean = tryModify(a => (f(a), ())).isDefined
  }
}
