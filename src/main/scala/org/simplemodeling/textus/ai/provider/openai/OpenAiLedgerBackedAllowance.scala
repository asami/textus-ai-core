package org.simplemodeling.textus.ai.provider.openai

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.{Instant, LocalDate, ZoneOffset}
import java.util.concurrent.{ArrayBlockingQueue, ThreadPoolExecutor, TimeUnit}
import io.circe.{Json, parser}
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.datastore.ManagedComponentDataStore
import org.goldenport.cncf.entity.StandardEntityStore
import org.simplemodeling.textus.ai.runtime.*
import scala.util.Try

/** Independently registered evidence authority for provider framing and token bounds.
 * A verifier must validate all supplied values against its own evidence.
 */
trait OpenAiRequestSizingVerifier {
  def verify(endpoint: String, model: String, format: String, tokensPerByte: Long,
    overheadTokens: Long, provenance: String): Boolean
}

/** Independent host authority for the complete daily allocation and external-use bound. */
trait OpenAiGroupAllocationVerifier {
  def verify(organization: String, project: String, model: String, modelPool: String,
    day: LocalDate, limitTokens: Long, externalTokens: Long, validFrom: Instant, expiresAt: Instant,
    allocationProvenance: String, externalProvenance: String, inputTokenCeiling: Long,
    maxOutputTokens: Int): Boolean
}

/** Immutable operator-provided evidence; no credential or observed balance establishes authority.
  *
  * @since   Nov. 24, 2026
  *  version Nov. 29, 2026
  * @version Dec.  6, 2026
  */
private[ai] object OpenAiLedgerBackedAllowance {
  private val DefaultDailyMarginPercent = 10

  final case class Window(from: Instant, until: Instant, provenance: String)
  final case class Daily(day: LocalDate, limit: Long, window: Window)
  final case class Credit(id: String, limit: Long, window: Window)
  final case class Sizing(model: String, format: String, tokensPerByte: Long, overheadTokens: Long, provenance: String)
  final case class Allocation(organization: String, project: String, model: String, modelPool: String,
    inputLimit: Long, outputLimit: Int, fullCostMicros: Long, daily: Option[Daily],
    credit: Option[Credit], dailyIneligible: Option[Window], sizing: Option[Sizing],
    reviewOutputLimit: Option[Int], repairOutputLimit: Option[Int])
  final case class Group(allocation: Allocation, externalTokens: Long, externalProvenance: String,
      machineledger: Boolean = false)

  // Serialize blocking ledger I/O while the deadline owner can retain uncertain writes.
  private val executor = new ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS,
    new ArrayBlockingQueue[Runnable](64), (r: Runnable) => {
      val t = new Thread(r, "textus-openai-allowance"); t.setDaemon(true); t // cncf-car-lint: ignore
    }, new ThreadPoolExecutor.AbortPolicy())
  executor.allowCoreThreadTimeOut(true)

  private def text(s: String): Boolean = s != null && s.nonEmpty && s == s.trim &&
    s.length <= 512 && !s.exists(_.isControl)
  private def fields(j: Json, required: Set[String], optional: Set[String] = Set.empty): Boolean =
    j.asObject.exists(o => required.subsetOf(o.keys.toSet) && o.keys.toSet.subsetOf(required ++ optional))
  private def string(j: Json, key: String): Option[String] = j.hcursor.get[String](key).toOption.filter(text)
  private def long(j: Json, key: String): Option[Long] = j.hcursor.get[Long](key).toOption.filter(_ > 0)
  private def window(j: Json, extra: Set[String]): Option[Window] = for {
    _ <- Option.when(fields(j, Set("validFrom", "expiresAt", "provenance") ++ extra))(())
    from <- string(j, "validFrom").flatMap(x => Try(Instant.parse(x)).toOption)
    until <- string(j, "expiresAt").flatMap(x => Try(Instant.parse(x)).toOption)
    provenance <- string(j, "provenance")
    _ <- Option.when(from.isBefore(until))(())
  } yield Window(from, until, provenance)

  def parse(raw: String, connection: OpenAiRuntimeConfig): Option[Allocation] = parseInternal(raw, connection, false)
  def parseComplimentaryCredit(raw: String, connection: OpenAiRuntimeConfig): Option[Allocation] =
    parseInternal(raw, connection, false, monthlyOnly = true)

  private def _known_model_pool(model: String, pool: String, phasegroups: Boolean): Boolean = model match {
    case "gpt-5.6-terra" => pool == "openai-daily-group-2"
    case "gpt-5.6-sol" | "gpt-6-astra" => phasegroups && pool == "openai-daily-group-1"
    case _ => false
  }

  def isDailyPool(model: String, pool: String): Boolean = _known_model_pool(model, pool, true)

  private def parseInternal(raw: String, connection: OpenAiRuntimeConfig, phaseGroups: Boolean, monthlyOnly: Boolean = false): Option[Allocation] = try {
    val j = parser.parse(raw).toOption.get
    val required = Set("organization", "project", "origin", "model", "modelPool", "inputTokenCeiling", "maxOutputTokens", "fullCostMicros")
    if (!fields(j, required, Set("daily", "credit", "dailyIneligible", "sizing", "reviewMaxOutputTokens", "repairMaxOutputTokens"))) return None
    val org = string(j, "organization").get
    val project = string(j, "project").get
    val model = string(j, "model").get
    val pool = string(j, "modelPool").get
    val origin = string(j, "origin").get
    if (!org.matches("[A-Za-z0-9_-]+") || !project.matches("[A-Za-z0-9_-]+")) return None
    if (origin != "https://api.openai.com" || connection.endpoint.toString != origin ||
        connection.provider != "openai" || connection.mode != "remote" || connection.engine != "gpt" ||
        connection.model != model || !text(connection.apiKey)) return None
    if (phaseGroups && (connection.organization.exists(_ != org) || connection.project.exists(_ != project))) return None
    if (monthlyOnly && (!connection.organization.contains(org) || !connection.project.contains(project))) return None
    if (!_known_model_pool(model, pool, phaseGroups)) return None
    val input = long(j, "inputTokenCeiling").get
    val output = long(j, "maxOutputTokens").filter(_ <= Int.MaxValue).get.toInt
    val quote = long(j, "fullCostMicros").get
    if (output > 128000 || (if (phaseGroups) input > 20000000L else
        input != 1050000L || quote < Math.addExact(Math.multiplyExact(input, 5L), Math.multiplyExact(output.toLong, 18L)))) return None
    val dailyJson = j.hcursor.downField("daily").focus
    val daily = dailyJson.map { d =>
      val w = window(d, Set("day", "limitTokens")).get
      val day = LocalDate.parse(string(d, "day").get)
      Daily(day, long(d, "limitTokens").filter(n => phaseGroups || n <= 10000000L).get, w)
    }
    val credit = j.hcursor.downField("credit").focus.map { c =>
      Credit(string(c, "allocationId").get, long(c, "limitMicros").get,
        window(c, Set("allocationId", "limitMicros")).get)
    }
    val ineligible = j.hcursor.downField("dailyIneligible").focus.map(d => window(d, Set.empty).get)
    if (phaseGroups && (daily.isEmpty || credit.nonEmpty || ineligible.nonEmpty)) return None
    if (monthlyOnly && credit.isEmpty) return None
    if (!monthlyOnly && daily.isEmpty && (credit.isEmpty || ineligible.isEmpty)) return None
    val sizing = j.hcursor.downField("sizing").focus.map { v =>
      if (!fields(v, Set("model", "format", "tokensPerByte", "overheadTokens", "provenance"))) return None
      val m = string(v, "model").get
      val format = string(v, "format").get
      if (m != model || format != "chat-completions-bounded-record-v1") return None
      Sizing(m, format, long(v, "tokensPerByte").get, long(v, "overheadTokens").get,
        string(v, "provenance").get)
    }
    def taskLimit(key: String): Option[Int] = j.hcursor.downField(key).focus.map { v =>
      v.asNumber.flatMap(_.toInt).filter(n => n > 0 && n <= output).get
    }
    val review = taskLimit("reviewMaxOutputTokens")
    val repair = taskLimit("repairMaxOutputTokens")
    if (review.isDefined != repair.isDefined) return None
    Some(Allocation(org, project, model, pool, input, output, quote, daily, credit, ineligible, sizing, review, repair))
  } catch { case scala.util.control.NonFatal(_) => None }

  /** The verifier must attest a conservative external-use upper bound for the whole window. */
  def parseGroups(raw: String, connection: OpenAiRuntimeConfig,
      verifier: OpenAiGroupAllocationVerifier): Option[Vector[Group]] =
    parseGroupDeclarations(raw, connection).filter(groups => verifier != null &&
      Try(groups.forall(_verify_group(_, verifier))).getOrElse(false))

  def parseGroupDeclarations(raw: String, connection: OpenAiRuntimeConfig): Option[Vector[Group]] = try {
    val values = parser.parse(raw).toOption.flatMap(_.asArray).get
    if (values.size < 2 || values.size > 3) return None
    val groups = values.map { value =>
      val daily = value.hcursor.downField("daily").focus.get
      val external = daily.hcursor.get[Long]("externalTokens").toOption.filter(_ >= 0).get
      val externalSource = string(daily, "externalProvenance").get
      val strippedDaily = daily.mapObject(_.remove("externalTokens").remove("externalProvenance"))
      val stripped = value.mapObject(_.add("daily", strippedDaily))
      val model = string(value, "model").get
      val allocation = parseInternal(stripped.noSpaces, connection.copy(model = model), true).get
      Group(allocation, external, externalSource)
    }.toVector
    Option.when(validGroupSet(groups))(groups)
  } catch { case scala.util.control.NonFatal(_) => None }

  def validGroupSet(groups: Vector[Group]): Boolean = {
    val shared = groups.filter(_.allocation.modelPool == "openai-daily-group-1").map { group =>
      val daily = group.allocation.daily.get
      (daily.day, daily.limit, daily.window.from, daily.window.until, group.externalTokens, group.externalProvenance)
    }
    groups.size >= 2 && groups.size <= 3 && groups.map(_.allocation.model).distinct.size == groups.size &&
      groups.map(_.allocation.modelPool).toSet == Set("openai-daily-group-1", "openai-daily-group-2") &&
      groups.map(_.allocation.organization).distinct.size == 1 && groups.map(_.allocation.project).distinct.size == 1 &&
      shared.distinct.size == 1
  }

  private def _verify_group(group: Group, verifier: OpenAiGroupAllocationVerifier): Boolean = {
    val a = group.allocation
    a.daily.exists { daily =>
      verifier.verify(a.organization, a.project, a.model, a.modelPool, daily.day, daily.limit,
        group.externalTokens, daily.window.from, daily.window.until, daily.window.provenance,
        group.externalProvenance, a.inputLimit, a.outputLimit)
    }
  }

  def dailyIsCurrent(daily: Daily, now: Instant): Boolean =
    daily.day == now.atZone(ZoneOffset.UTC).toLocalDate &&
      !now.isBefore(daily.window.from) && now.isBefore(daily.window.until)

  def groupsAreCurrent(groups: Vector[Group], verifier: OpenAiGroupAllocationVerifier, now: Instant): Boolean =
    groups.forall(group => group.allocation.daily.exists(dailyIsCurrent(_, now)) &&
      Try(_verify_group(group, verifier)).getOrElse(false))

  private def _grant_matches(group: Group, grant: OpenAiAllowanceGrant, now: Instant): Boolean = {
    val a = group.allocation
    a.daily.exists(d => grant.request.scope == OpenAiAllowanceScope(a.organization, a.modelPool, d.day) &&
      grant.allowanceTokens == d.limit && grant.expiresAt == d.window.until &&
      grant.allocationProvenance == d.window.provenance && dailyIsCurrent(d, now))
  }

  def dailyMarginPercent(value: Option[String]): Option[Int] = value match {
    case None => Some(DefaultDailyMarginPercent)
    case Some(raw) if raw.matches("[0-9]+") => Try(raw.toInt).toOption.filter(n => n >= 1 && n <= 99)
    case _ => None
  }

  def create(config: OpenAiRuntimeConfig, allocation: Allocation, context: ExecutionContext,
      dailyMarginPercent: Int = DefaultDailyMarginPercent,
      sizingVerifier: Option[OpenAiRequestSizingVerifier] = None,
      creditEvidenceVerifier: Option[OpenAiCreditGrantVerifier] = None,
      machineShare: Int = 100): OpenAiTaskAllowanceAuthority = {
    require(dailyMarginPercent >= 1 && dailyMarginPercent <= 99, "Invalid daily margin")
    new OpenAiLedgerBackedAllowance(config, allocation, context, dailyMarginPercent, sizingVerifier,
      creditEvidenceVerifier = creditEvidenceVerifier, machineShare = machineShare)
  }

  final class RouteMember(val group: Group, owner: OpenAiTaskAllowanceLedger#DailyRouteOwner,
      verifier: OpenAiGroupAllocationVerifier, classified: Boolean) {
    private var _exhaustion: Option[OpenAiDailyRouteResult] = None
    def verifyCurrentAllocation(now: Instant): Boolean =
      Try(group.allocation.daily.exists(d => dailyIsCurrent(d, now) &&
        _verify_group(group, verifier))).getOrElse(false)

    def reserve(request: OpenAiAllowanceRequest, grant: OpenAiAllowanceGrant, margin: Int,
        deadline: Long, machineShare: Int, workOrder: Boolean = false)(using ExecutionContext): OpenAiDailyRouteResult = {
      val verified = deadline - System.nanoTime() > 0 &&
        Try(_grant_matches(group, grant, summon[ExecutionContext].clock.instant()) && _verify_group(group, verifier)).getOrElse(false)
      val result = if (verified)
        owner.reserve(request, grant, group.externalTokens, margin, deadline, group.externalProvenance, machineShare, workOrder)
      else OpenAiDailyRouteResult.Denied
      synchronized {
        _exhaustion = Option.when(result == OpenAiDailyRouteResult.KnownExhausted ||
          (classified && result == OpenAiDailyRouteResult.MachineShareExhausted))(result)
      }
      result
    }
    def continueAfterConfirmedNonDispatch(reservation: OpenAiAllowanceReservation, deadline: Long): Boolean =
      owner.continueAfterConfirmedNonDispatch(reservation, deadline)

    def takeExhaustion(allowMachineShare: Boolean): Option[OpenAiDailyRouteResult] = synchronized {
      val result = _exhaustion.filter(value => allowMachineShare || value == OpenAiDailyRouteResult.KnownExhausted)
      _exhaustion = None
      result
    }
  }

  def groupsForDailyPool(groups: Vector[Group], pool: AiProviderPing.DailyPool): Vector[Group] =
    groups.filter(group => group.allocation.modelPool == pool.identity &&
      group.allocation.daily.exists(_.limit == pool.limitTokens))

  private def _daily_ledger(groups: Vector[Group], context: ExecutionContext,
      dailystore: Option[ManagedComponentDataStore]): OpenAiTaskAllowanceLedger = {
    val grants = new OpenAiAllowanceGrantVerifier {
      def verify(g: OpenAiAllowanceGrant): Boolean = {
        val now = context.clock.instant()
        groups.exists(_grant_matches(_, g, now))
      }
    }
    new OpenAiTaskAllowanceLedger(new StandardEntityStore, grants, executor,
      now = () => context.clock.instant(), dailyStore = dailystore)
  }

  def dailyStatus(groups: Vector[Group], pool: AiProviderPing.DailyPool, margin: Int,
      verifier: OpenAiGroupAllocationVerifier, machineShare: Int = 100,
      managedStore: Option[ManagedComponentDataStore] = None)(using ExecutionContext): Either[String, AiProviderPing.DailyStatus] = {
    def _current_(group: Group, daily: Daily): Boolean = {
      val now = summon[ExecutionContext].clock.instant()
      dailyIsCurrent(daily, now) && _verify_group(group, verifier)
    }
    val selected = groupsForDailyPool(groups, pool)
    val current = selected.iterator.flatMap(group => group.allocation.daily
      .filter(daily => _current_(group, daily)).map(daily => group -> daily))
    for {
      allocation <- current.nextOption().toRight("The requested daily allocation is absent, expired or unverified")
      (group, daily) = allocation
      _ <- Either.cond(!group.machineledger || managedStore.nonEmpty, (), "Daily machine ledger is unavailable")
      scope = OpenAiAllowanceScope(group.allocation.organization, pool.identity, daily.day)
      used <- _daily_ledger(selected, summon[ExecutionContext], managedStore.filter(_ => group.machineledger)).dailyUsed(scope, daily.limit)
      _ <- Either.cond(_current_(group, daily), (), "The daily allocation expired or changed during observation")
      cutoff = OpenAiTaskAllowanceLedger.dailyMachineCutoff(daily.limit, margin, group.externalTokens, machineShare)
      remaining = math.max(0L, cutoff - used)
    } yield AiProviderPing.DailyStatus(daily.day.toString, group.externalTokens, used, margin, remaining)
  }

  def routeMembers(groups: Vector[Group], request: AiTaskRequest, context: ExecutionContext,
      verifier: OpenAiGroupAllocationVerifier, managedStore: Option[ManagedComponentDataStore] = None): Vector[RouteMember] = {
    if (groups.exists(_.machineledger) && managedStore.isEmpty) Vector.empty
    else {
      val owner = _daily_ledger(groups, context, managedStore.filter(_ => groups.exists(_.machineledger)))
        .dailyRoute(groups.head.allocation.organization, request.id)
      val classified = request.input._work_routing.exists(_.classification.purpose.nonEmpty)
      groups.map(new RouteMember(_, owner, verifier, classified))
    }
  }
}

private[ai] final class OpenAiLedgerBackedAllowance(
  config: OpenAiRuntimeConfig,
  allocation: OpenAiLedgerBackedAllowance.Allocation,
  context: ExecutionContext,
  dailyMarginPercent: Int,
  sizingVerifier: Option[OpenAiRequestSizingVerifier],
  routeMember: Option[OpenAiLedgerBackedAllowance.RouteMember] = None,
  countTransport: Option[AiTaskManagedPost] = None,
  retainCreditObservation: Boolean = false,
  creditEvidenceVerifier: Option[OpenAiCreditGrantVerifier] = None,
  machineShare: Int = 100,
  dailyStore: Option[ManagedComponentDataStore] = None,
  creditStore: Option[ManagedComponentDataStore] = None
) extends OpenAiTaskAllowanceAuthority {
  import OpenAiLedgerBackedAllowance.*
  private[ai] def hasVerifiedDailyRoute: Boolean = routeMember.nonEmpty
  override val connection: OpenAiRuntimeConfig = config.copy(organization = Some(allocation.organization), project = Some(allocation.project))
  private[openai] def forIncludedWork: OpenAiLedgerBackedAllowance =
    new OpenAiLedgerBackedAllowance(config, allocation, context, dailyMarginPercent, sizingVerifier,
      routeMember, countTransport, retainCreditObservation = true, creditEvidenceVerifier = creditEvidenceVerifier,
      machineShare = machineShare, dailyStore = dailyStore, creditStore = creditStore)
  private def live(w: Window, now: Instant): Boolean = !now.isBefore(w.from) && now.isBefore(w.until)
  private def covers(w: Window, now: Instant, end: Instant): Boolean =
    live(w, now) && !end.isAfter(w.until)
  private def dispatchEnd(now: Instant, deadlineNanos: Long): Option[Instant] = {
    val remaining = deadlineNanos - System.nanoTime()
    if (remaining <= 0) None else Try(now.plusNanos(remaining)).toOption.filter(end =>
      !end.isAfter(now.atZone(ZoneOffset.UTC).toLocalDate.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant))
  }
  private val dailyVerifier = new OpenAiAllowanceGrantVerifier {
    def verify(g: OpenAiAllowanceGrant): Boolean = allocation.daily.exists(d =>
      g.allowanceTokens == d.limit && g.expiresAt == d.window.until && g.allocationProvenance == d.window.provenance &&
      g.request.scope.day == d.day && live(d.window, context.clock.instant()))
  }
  private val creditVerifier = new OpenAiCreditGrantVerifier {
    override def verifyAllocation(evidence: OpenAiCreditAllocation): Boolean =
      creditEvidenceVerifier.exists(_.verifyAllocation(evidence))

    def verify(g: OpenAiCreditGrant): Boolean = allocation.credit.exists(c =>
      g.allocationId == c.id && g.validFrom == c.window.from && g.expiresAt == c.window.until &&
      g.allocationMicrounits == c.limit && g.requestMicrounits == allocation.fullCostMicros &&
      g.allocationProvenance == c.window.provenance && live(c.window, context.clock.instant()) &&
      creditEvidenceVerifier.forall(_.verify(g)))
  }
  private val ineligibility = new OpenAiDailyIneligibilityAuthority {
    def determination(r: OpenAiAllowanceRequest): Option[OpenAiDailyIneligibility] =
      allocation.dailyIneligible.map(w => OpenAiDailyIneligibility(r, w.from, w.until, w.provenance))
    def verify(e: OpenAiDailyIneligibility): Boolean = allocation.dailyIneligible.exists(w =>
      e.validFrom == w.from && e.expiresAt == w.until && e.provenance == w.provenance && live(w, context.clock.instant()))
  }
  private val ledger = new OpenAiTaskAllowanceLedger(new StandardEntityStore, dailyVerifier,
    OpenAiLedgerBackedAllowance.executor, now = () => context.clock.instant(),
    creditVerifier = creditVerifier, dailyIneligibility = ineligibility, dailyStore = dailyStore,
    creditStore = creditStore)

  private[ai] def creditStatus: Either[String, AiProviderPing.Credit] = {
    given ExecutionContext = context
    val now = context.clock.instant()
    for {
      credit <- allocation.credit.filter(c => live(c.window, now) && creditEvidenceVerifier.nonEmpty)
        .toRight("Verified complimentary credit is unavailable")
      evidence = OpenAiCreditAllocation(allocation.organization, allocation.project, credit.id,
        credit.window.from, credit.window.until, credit.limit, credit.window.provenance)
      remaining <- ledger.creditRemaining(evidence)
    } yield AiProviderPing.Credit(remaining, allocation.fullCostMicros)
  }

  private def _uses_responses(r: AiTaskRequest): Boolean =
    routeMember.nonEmpty && OpenAiBoundedRequest.usesResponses(r, allocation.model)

  private def _output_limit(r: AiTaskRequest): Option[Int] = {
    import org.simplemodeling.textus.ai.runtime.AiDispatchContract.WorkKind
    val limit = r._work_kind match {
      case Some(WorkKind.Review | WorkKind.IndependentReview | WorkKind.StrategicDesign) =>
        allocation.reviewOutputLimit
      case Some(WorkKind.CompilerRepair | WorkKind.ProgramRepair) => allocation.repairOutputLimit
      case Some(WorkKind.Classification | WorkKind.Extraction | WorkKind.ScopedAnalysis | WorkKind.TaskInstructionGeneration) =>
        Some(allocation.outputLimit)
      case None if r.kind == "task-instruction" => Some(allocation.outputLimit)
      case _ => None
    }
    if (AiProviderPing.isProbe(r)) limit.map(math.min(_, AiProviderPing.outputTokens)) else limit
  }

  private final case class RequestSizing(outputlimit: Int, inputbound: Long, body: Json)

  // Configuration is a claim; an independent registered authority must verify it.
  private def _sized(r: AiTaskRequest): Option[RequestSizing] = try {
    for {
      s <- allocation.sizing
      n <- _output_limit(r)
      verifier <- sizingVerifier
      if verifier.verify(connection.endpoint.toString, s.model, s.format, s.tokensPerByte, s.overheadTokens, s.provenance)
      body = OpenAiBoundedRequest.body(r, allocation.model, n)
      bytes = body.noSpaces.getBytes(StandardCharsets.UTF_8).length.toLong
      bound = Math.addExact(Math.multiplyExact(bytes, s.tokensPerByte), s.overheadTokens)
      if bound <= allocation.inputLimit
    } yield RequestSizing(n, bound, body)
  } catch { case scala.util.control.NonFatal(_) => None }

  private def _qualified_counter: Option[AiTaskManagedPost] =
    countTransport.filter(transport => Try(transport.isQualified).getOrElse(false))

  private def _counted_size(r: AiTaskRequest, deadline: Long,
      observe: AiInputCountObservation => Unit): Option[RequestSizing] = try {
    for {
      outputlimit <- _output_limit(r)
      counter <- _qualified_counter
      remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
      if remaining > 0
      input = OpenAiBoundedRequest.responsesInput(r, allocation.model)
      response = try counter.postObserved(input, remaining, 4096)
        catch { case scala.util.control.NonFatal(_) => AiTaskManagedPostResult.PossiblyDispatched }
      observed = response match {
        case AiTaskManagedPostResult.Response(status, id, raw) =>
          val tokens = Option.when(status / 100 == 2)(raw).flatMap(parser.parse(_).toOption).map(_.hcursor)
            .filter(_.get[String]("object").toOption.contains("response.input_tokens"))
            .flatMap(_.downField("input_tokens").focus).flatMap(_.asNumber).flatMap(_.toLong).filter(_ > 0)
          tokens.fold[AiInputCountObservation](AiInputCountObservation.Failed(id))(AiInputCountObservation.Counted.apply)
        case AiTaskManagedPostResult.NotDispatched => AiInputCountObservation.NotDispatched
        case _ => AiInputCountObservation.Uncertain
      }
      bound <- {
        observe(observed)
        observed match {
          case AiInputCountObservation.Counted(tokens) => Some(tokens)
          case _ => None
        }
      }
      if bound <= allocation.inputLimit
    } yield RequestSizing(outputlimit, bound, OpenAiBoundedRequest.responsesBody(input, outputlimit))
  } catch { case scala.util.control.NonFatal(_) => None }

  override def assess(r: AiTaskRequest, deadlineNanos: Long): Option[AiTaskCandidate] = {
    val now = context.clock.instant()
    val end = dispatchEnd(now, deadlineNanos)
    val daily = end.exists(e => allocation.daily.exists(d =>
      d.day == now.atZone(ZoneOffset.UTC).toLocalDate && covers(d.window, now, e)))
    val explicitMonthly = r.allowanceMode == AiTaskAllowanceMode.VerifiedComplimentaryMonthly
    val credit = end.exists(e => allocation.credit.exists(c => covers(c.window, now, e) &&
      c.limit >= allocation.fullCostMicros) &&
      (explicitMonthly || daily || allocation.dailyIneligible.exists(covers(_, now, e))))
    val exactConnection = config.organization.contains(allocation.organization) && config.project.contains(allocation.project) &&
      config.model == allocation.model && config.endpoint.toString == "https://api.openai.com"
    val eligibleAllowance = if (explicitMonthly)
      credit && exactConnection && routeMember.isEmpty && creditEvidenceVerifier.nonEmpty
    else if (routeMember.nonEmpty || r.requiresVerifiedDaily)
      daily
    else
      daily || credit
    val eligible = eligibleAllowance && r.requiredTools.isEmpty &&
      (if (_uses_responses(r)) _output_limit(r).nonEmpty && _qualified_counter.nonEmpty else _sized(r).nonEmpty)
    Option.when(eligible)(AiTaskCandidate("openai", allocation.model, Set("structured-record"), Set.empty,
      Some(1L), 1L, r, Some(0L)))
  }

  private[openai] final case class InvocationAllowance(allowance: AiTaskAllowance,
    settle: Option[(Long, Long, String) => Either[String, Unit]], exactbody: Option[Json],
    requireSettlement: Boolean, reservedTokens: Option[Long], continueAfterNonDispatch: Option[() => Boolean])

  override def reserve(r: AiTaskRequest, candidate: AiTaskCandidate, deadlineNanos: Long): Either[String, AiTaskAllowance] =
    reserveInvocation(r, candidate, deadlineNanos).map(_.allowance)

  private[openai] def reserveInvocation(r: AiTaskRequest, candidate: AiTaskCandidate, deadlineNanos: Long,
      observeCount: AiInputCountObservation => Unit = _ => (), workOrder: Boolean = false): Either[String, InvocationAllowance] = {
    given ExecutionContext = context
    if (!assess(r, deadlineNanos).contains(candidate)) return Left("Allocation or request is unavailable")
    val responses = _uses_responses(r)
    if (responses && !routeMember.exists(_.verifyCurrentAllocation(context.clock.instant())))
      return Left("Daily reservation unavailable")
    val sizing = (if (responses) _counted_size(r, deadlineNanos, observeCount) else _sized(r))
      .getOrElse(return Left("Verified request sizing unavailable"))
    val now = context.clock.instant()
    val day = now.atZone(ZoneOffset.UTC).toLocalDate
    val bound = Json.arr(Json.fromString(allocation.organization), Json.fromString(allocation.project),
      Json.fromString(connection.endpoint.toString), Json.fromString(r.input.reference),
      Json.fromString(r.input.provenance), Json.fromString(sizing.body.noSpaces)).noSpaces
    val digest = MessageDigest.getInstance("SHA-256").digest(bound.getBytes(StandardCharsets.UTF_8))
      .map(b => f"${b & 0xff}%02x").mkString
    val scope = OpenAiAllowanceScope(allocation.organization, allocation.modelPool, day)
    val request = OpenAiAllowanceRequest(scope, r.id, digest, sizing.inputbound, sizing.outputlimit.toLong)
    val end = dispatchEnd(now, deadlineNanos).getOrElse(return Left("Dispatch window unavailable"))
    val daily = allocation.daily.filter(d => d.day == day && covers(d.window, now, end))
      .map(d => OpenAiAllowanceGrant(request, d.limit, d.window.until, d.window.provenance))
    if (r.allowanceMode != AiTaskAllowanceMode.VerifiedComplimentaryMonthly && daily.isEmpty && !allocation.dailyIneligible.exists(covers(_, now, end)))
      return Left("Daily eligibility window unavailable")
    val credit = allocation.credit.filter(c => covers(c.window, now, end)).map(c => OpenAiCreditGrant(request, c.id, c.window.from, c.window.until,
      c.limit, allocation.fullCostMicros, c.window.provenance))
    val reserved: Either[String, OpenAiBudgetAdmission] = routeMember match {
      case Some(member) => daily match {
        case Some(g) => member.reserve(request, g, dailyMarginPercent, deadlineNanos, machineShare, workOrder) match {
          case OpenAiDailyRouteResult.Reserved(reservation) => Right(OpenAiDailyAdmission(reservation))
          case OpenAiDailyRouteResult.KnownExhausted => Left("Daily allowance exhausted")
          case OpenAiDailyRouteResult.MachineShareExhausted => Left("Daily machine allowance exhausted")
          case OpenAiDailyRouteResult.Denied => Left("Daily reservation unavailable")
        }
        case None => Left("Daily eligibility window unavailable")
      }
      case None if r.allowanceMode == AiTaskAllowanceMode.VerifiedComplimentaryMonthly =>
        credit.toRight("Verified complimentary credit unavailable").flatMap(g => ledger.reserveComplimentaryCredit(request, g, deadlineNanos))
      case None => ledger.reserveDailyFirst(request, daily,
        if (r.requiresVerifiedDaily) None else credit, deadlineNanos, dailyMarginPercent, retainCreditObservation, machineShare)
    }
    reserved.map { admission =>
      val (basis, until) = admission match {
        case _: OpenAiDailyAdmission => ("verified-daily-reservation", allocation.daily.get.window.until)
        case _: OpenAiCreditAdmission => ("verified-promotional-credit-reservation", allocation.credit.get.window.until)
      }
      val boundary = if (r.allowanceMode == AiTaskAllowanceMode.VerifiedComplimentaryMonthly) until
        else if (daily.nonEmpty) allocation.daily.get.window.until else allocation.dailyIneligible.get.until
      val midnight = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant
      val scopeEnd = if (until.isBefore(boundary)) until else boundary
      val allowance = AiTaskAllowance(r, candidate, sizing.outputlimit, 0L, Some(basis),
        Some(if (scopeEnd.isBefore(midnight)) scopeEnd else midnight))
      val settlement = admission match {
        case OpenAiDailyAdmission(reservation) =>
          Some((input: Long, output: Long, response: String) => ledger.settle(reservation, input, output, response))
        case creditadmission: OpenAiCreditAdmission
            if retainCreditObservation || r.allowanceMode == AiTaskAllowanceMode.VerifiedComplimentaryMonthly =>
          credit.map(grant => (input: Long, output: Long, response: String) =>
            ledger.settleCredit(creditadmission, grant, input, output, response))
        case _: OpenAiCreditAdmission => None
      }
      InvocationAllowance(allowance, settlement, Option.when(responses)(sizing.body),
        requireSettlement = AiProviderPing.isProbe(r) ||
          r.allowanceMode == AiTaskAllowanceMode.VerifiedComplimentaryMonthly ||
          (retainCreditObservation && (admission.isInstanceOf[OpenAiCreditAdmission] || r.kind == "program-repair")),
        reservedTokens = admission match {
          case OpenAiDailyAdmission(reservation) => Some(reservation.totalTokens)
          case _ => None
        },
        continueAfterNonDispatch = admission match {
          case OpenAiDailyAdmission(reservation) if workOrder =>
            routeMember.map(member => () => member.continueAfterConfirmedNonDispatch(reservation, deadlineNanos))
          case _ => None
        })
    }
  }
}
