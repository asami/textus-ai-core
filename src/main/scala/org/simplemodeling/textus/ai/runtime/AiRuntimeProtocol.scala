package org.simplemodeling.textus.ai.runtime

import org.goldenport.Consequence
import org.goldenport.cncf.component.{PortApi, ServiceContract, VariationPoint, VariationSelection}
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.record.Record
import org.simplemodeling.textus.airuntime.ai.*

/*
 * @since   Jul.  2, 2026
 *  version Aug. 21, 2026
 *  version Nov. 23, 2026
 * @version Dec.  5, 2026
 * @author  ASAMI, Tomoharu
 */

final case class GenerateRequirement(
  provider: Option[String] = Some("gemma"),
  mode: Option[String] = Some("local"),
  engine: Option[String] = Some("ollama")
)

trait GenerateService:
  def generate(req: GenerateRequest): Consequence[GenerateResponse]

trait ChatService:
  def chat(req: ChatRequest): Consequence[ChatResponse]

/** Optional internal capability for bounded runtime-owned function loops. */
trait ToolCallingChatService extends ChatService:
  def chatWithTools(req: ToolChatRequest): Consequence[ToolChatResponse]

trait GeneratePortApi extends PortApi[GenerateRequirement, GenerateService]:
  private val _contract =
    ServiceContract[GenerateService](
      name = "generate-service",
      runtimeClass = classOf[GenerateService]
    )

  override def resolve(req: GenerateRequirement): Consequence[ServiceContract[GenerateService]] =
    Consequence.success(_contract)

trait ChatPortApi extends PortApi[GenerateRequirement, ChatService]:
  private val _contract =
    ServiceContract[ChatService](
      name = "chat-service",
      runtimeClass = classOf[ChatService]
    )

  override def resolve(req: GenerateRequirement): Consequence[ServiceContract[ChatService]] =
    Consequence.success(_contract)

trait GenerateVariationPoint extends VariationPoint[GenerateRequirement]:
  override def current(req: GenerateRequirement)(using ExecutionContext): Consequence[VariationSelection] =
    Consequence.success(
      VariationSelection(
        provider = req.provider,
        mode = req.mode,
        engine = req.engine
      )
    )

  override def inject(
    req: GenerateRequirement,
    selection: VariationSelection
  )(using ExecutionContext): Consequence[GenerateRequirement] =
    Consequence.success(
      req.copy(
        provider = selection.provider.orElse(req.provider),
        mode = selection.mode.orElse(req.mode),
        engine = selection.engine.orElse(req.engine)
      )
    )

/** A bounded consumer-owned package; the reference and provenance are retained in every result. */
final case class AiTaskPackage(reference: String, provenance: String, content: String) {
  require(reference.nonEmpty && provenance.nonEmpty && content.length <= 1000000)
  private[runtime] var _provider_ping: Option[AiProviderPing.Target] = None
  private[ai] var _diagnostic_target: Option[AiDiagnosticTarget] = None
  private[ai] var _work_routing: Option[AiWorkRouting.Plan] = None
}

enum AiTaskAllowanceMode {
  case Standard, VerifiedDaily, VerifiedComplimentaryMonthly, ProviderPrepaidCredit, ClaudeCodeStructured
}

final case class AiTaskRequest(
  id: String,
  kind: String,
  input: AiTaskPackage,
  outputSchema: String,
  requiredCapabilities: Set[String],
  requiredTools: Set[String],
  reasoning: String,
  maxLatencyMillis: Long,
  budgetMicrounits: Long,
  preferIncludedQuota: Boolean,
  allowPaidOverage: Boolean,
  maxOutputCharacters: Int = 100000,
  requestedModel: Option[String] = None,
  allowanceMode: AiTaskAllowanceMode = AiTaskAllowanceMode.Standard
) {
  def this(id: String, kind: String, input: AiTaskPackage, outputSchema: String,
      requiredCapabilities: Set[String], requiredTools: Set[String], reasoning: String,
      maxLatencyMillis: Long, budgetMicrounits: Long, preferIncludedQuota: Boolean,
      allowPaidOverage: Boolean, maxOutputCharacters: Int) =
    this(id, kind, input, outputSchema, requiredCapabilities, requiredTools, reasoning,
      maxLatencyMillis, budgetMicrounits, preferIncludedQuota, allowPaidOverage, maxOutputCharacters, None, AiTaskAllowanceMode.Standard)
  def this(id: String, kind: String, input: AiTaskPackage, outputSchema: String,
      requiredCapabilities: Set[String], requiredTools: Set[String], reasoning: String,
      maxLatencyMillis: Long, budgetMicrounits: Long, preferIncludedQuota: Boolean,
      allowPaidOverage: Boolean, maxOutputCharacters: Int, requestedModel: Option[String]) =
    this(id, kind, input, outputSchema, requiredCapabilities, requiredTools, reasoning,
      maxLatencyMillis, budgetMicrounits, preferIncludedQuota, allowPaidOverage, maxOutputCharacters, requestedModel, AiTaskAllowanceMode.Standard)
  def copy(id: String, kind: String, input: AiTaskPackage, outputSchema: String,
      requiredCapabilities: Set[String], requiredTools: Set[String], reasoning: String,
      maxLatencyMillis: Long, budgetMicrounits: Long, preferIncludedQuota: Boolean,
      allowPaidOverage: Boolean, maxOutputCharacters: Int): AiTaskRequest =
    new AiTaskRequest(id, kind, input, outputSchema, requiredCapabilities, requiredTools, reasoning,
      maxLatencyMillis, budgetMicrounits, preferIncludedQuota, allowPaidOverage, maxOutputCharacters,
      requestedModel, allowanceMode)
  // The legacy request keeps its wire field for JVM callers and retained evidence.
  private[ai] val _work_kind: Option[AiDispatchContract.WorkKind] = AiDispatchContract.WorkKind.fromWire(kind)
  def requiresVerifiedDaily: Boolean = allowanceMode != AiTaskAllowanceMode.ClaudeCodeStructured &&
    _work_kind.contains(AiDispatchContract.WorkKind.StrategicDesign) ||
    allowanceMode == AiTaskAllowanceMode.VerifiedDaily
  require(allowanceMode != null)
  require(requestedModel.forall(x => x != null && x.nonEmpty && x == x.trim))
  require(id.nonEmpty && kind.nonEmpty && outputSchema.nonEmpty && reasoning.nonEmpty)
  require(maxLatencyMillis > 0 && budgetMicrounits >= 0 && maxOutputCharacters > 0)
}

object AiTaskRequest {
  def apply(id: String, kind: String, input: AiTaskPackage, outputSchema: String,
      requiredCapabilities: Set[String], requiredTools: Set[String], reasoning: String,
      maxLatencyMillis: Long, budgetMicrounits: Long, preferIncludedQuota: Boolean,
      allowPaidOverage: Boolean, maxOutputCharacters: Int): AiTaskRequest =
    new AiTaskRequest(id, kind, input, outputSchema, requiredCapabilities, requiredTools, reasoning,
      maxLatencyMillis, budgetMicrounits, preferIncludedQuota, allowPaidOverage, maxOutputCharacters, None, AiTaskAllowanceMode.Standard)
  def apply(id: String, kind: String, input: AiTaskPackage, outputSchema: String,
      requiredCapabilities: Set[String], requiredTools: Set[String], reasoning: String,
      maxLatencyMillis: Long, budgetMicrounits: Long, preferIncludedQuota: Boolean,
      allowPaidOverage: Boolean, maxOutputCharacters: Int, requestedModel: Option[String]): AiTaskRequest =
    new AiTaskRequest(id, kind, input, outputSchema, requiredCapabilities, requiredTools, reasoning,
      maxLatencyMillis, budgetMicrounits, preferIncludedQuota, allowPaidOverage, maxOutputCharacters, requestedModel, AiTaskAllowanceMode.Standard)
}

/** The caller attests quota, entitlement and cost bounds for exactly verifiedForRequest. */
final case class AiTaskCandidate(
  provider: String,
  model: String,
  capabilities: Set[String],
  tools: Set[String],
  verifiedIncludedUnits: Option[Long],
  requiredUnits: Long,
  verifiedForRequest: AiTaskRequest,
  verifiedCostUpperBoundMicrounits: Option[Long],
  verifiedPaidEntitlement: Boolean = false
) {
  require(provider.nonEmpty && model.nonEmpty && requiredUnits > 0)
  require(verifiedIncludedUnits.forall(_ >= 0) && verifiedCostUpperBoundMicrounits.forall(_ >= 0))
}

enum AiTaskUsage {
  case Measured(units: Long, costMicrounits: Option[Long])
  case Estimated(units: Long, costMicrounits: Option[Long])
  case Unknown
  case DailyReservation(measuredUnits: Option[Long], settled: Boolean)
}

/** Provider-reported facts are optional rather than inferred from selection. */
final case class AiTaskReceipt(
  actualProvider: Option[String],
  actualModel: Option[String],
  providerRequestId: Option[String],
  trace: Option[String],
  usage: AiTaskUsage,
  reservationBasis: Option[String] = None,
  modelGroup: Option[String] = None,
  allocationProvenance: Option[String] = None,
  externalUsageProvenance: Option[String] = None,
  externalUsageTokens: Option[Long] = None,
  preDispatchExhaustions: Vector[AiTaskPreDispatchExhaustion] = Vector.empty
) {
  def this(actualProvider: Option[String], actualModel: Option[String], providerRequestId: Option[String],
      trace: Option[String], usage: AiTaskUsage, reservationBasis: Option[String]) =
    this(actualProvider, actualModel, providerRequestId, trace, usage, reservationBasis,
      None, None, None, None, Vector.empty)

  def copy(actualProvider: Option[String] = this.actualProvider, actualModel: Option[String] = this.actualModel,
      providerRequestId: Option[String] = this.providerRequestId, trace: Option[String] = this.trace,
      usage: AiTaskUsage = this.usage, reservationBasis: Option[String] = this.reservationBasis,
      modelGroup: Option[String] = this.modelGroup, allocationProvenance: Option[String] = this.allocationProvenance,
      externalUsageProvenance: Option[String] = this.externalUsageProvenance,
      externalUsageTokens: Option[Long] = this.externalUsageTokens,
      preDispatchExhaustions: Vector[AiTaskPreDispatchExhaustion] = this.preDispatchExhaustions): AiTaskReceipt =
    new AiTaskReceipt(actualProvider, actualModel, providerRequestId, trace, usage, reservationBasis,
      modelGroup, allocationProvenance, externalUsageProvenance, externalUsageTokens, preDispatchExhaustions)

  def copy(actualProvider: Option[String], actualModel: Option[String], providerRequestId: Option[String],
      trace: Option[String], usage: AiTaskUsage, reservationBasis: Option[String]): AiTaskReceipt =
    new AiTaskReceipt(actualProvider, actualModel, providerRequestId, trace, usage, reservationBasis,
      modelGroup, allocationProvenance, externalUsageProvenance, externalUsageTokens, preDispatchExhaustions)
}

object AiTaskReceipt {
  def apply(actualProvider: Option[String], actualModel: Option[String], providerRequestId: Option[String],
      trace: Option[String], usage: AiTaskUsage, reservationBasis: Option[String]): AiTaskReceipt =
    new AiTaskReceipt(actualProvider, actualModel, providerRequestId, trace, usage, reservationBasis)
}

/** An eligible candidate was refused on verified capacity before provider invocation. */
final case class AiTaskPreDispatchExhaustion(provider: String, model: String, modelGroup: String,
  allocationProvenance: String, externalUsageProvenance: String, externalUsageTokens: Long)

private[ai] final case class AiTaskGroupEvidence(group: String, allocation: String,
  externalProvenance: String, externalTokens: Long)

enum AiTaskDispatch {
  case Completed(output: Record, receipt: AiTaskReceipt)
  case Declined(reason: String, receipt: AiTaskReceipt)
  case Failed(reason: String, receipt: AiTaskReceipt)
  case Uncertain(reason: String, receipt: AiTaskReceipt)
}

final case class AiTaskAttempt(index: Int, selected: AiTaskCandidate, dispatch: AiTaskDispatch)

enum AiTaskResult {
  case Declined(request: AiTaskRequest, reason: String)
  case Completed(request: AiTaskRequest, attempt: AiTaskAttempt)
  case ProviderDeclined(request: AiTaskRequest, attempt: AiTaskAttempt)
  case Failed(request: AiTaskRequest, attempt: AiTaskAttempt)
  case Uncertain(request: AiTaskRequest, attempt: AiTaskAttempt)
}

/** Provider-neutral requirements. Context requiring caller-local access cannot be
  * satisfied by the bounded remote record binding. The encoder is never authority
  * to dispatch and must be deterministic and effect-free. */
enum AiGenericContextAccess { case SuppliedContent, CallerLocal }

final case class AiGenericTaskRequest(
  id: String, workIdentity: String, resultIdentity: String,
  contextAccess: AiGenericContextAccess, reasoning: String,
  outputSchema: String, requiredCapabilities: Set[String], requiredTools: Set[String],
  maxLatencyMillis: Long, budgetMicrounits: Long, maxOutputCharacters: Int,
  maxInputBytes: Int, requestedModel: Option[String], callerModel: Option[String],
  callerEffort: Option[String], callerEligible: Boolean, workKind: Option[String] = None
) {
  def this(id: String, workIdentity: String, resultIdentity: String, contextAccess: AiGenericContextAccess,
      reasoning: String, outputSchema: String, requiredCapabilities: Set[String], requiredTools: Set[String],
      maxLatencyMillis: Long, budgetMicrounits: Long, maxOutputCharacters: Int, maxInputBytes: Int,
      requestedModel: Option[String], callerModel: Option[String], callerEffort: Option[String], callerEligible: Boolean) =
    this(id, workIdentity, resultIdentity, contextAccess, reasoning, outputSchema, requiredCapabilities, requiredTools,
      maxLatencyMillis, budgetMicrounits, maxOutputCharacters, maxInputBytes, requestedModel, callerModel, callerEffort, callerEligible, None)
  require(workKind.forall(_.matches("[a-z0-9]+(?:-[a-z0-9]+)*")))
  require(id.nonEmpty && workIdentity.nonEmpty && resultIdentity.nonEmpty && reasoning.nonEmpty && outputSchema.nonEmpty)
  require(maxLatencyMillis > 0 && maxLatencyMillis <= AiTaskDeadline.maxMillis && budgetMicrounits >= 0 && maxOutputCharacters > 0 && maxInputBytes > 0)
}


object AiGenericTaskRequest {
  // Retain the original JVM apply signature for callers built against v1.
  def apply(id: String, workIdentity: String, resultIdentity: String, contextAccess: AiGenericContextAccess,
      reasoning: String, outputSchema: String, requiredCapabilities: Set[String], requiredTools: Set[String],
      maxLatencyMillis: Long, budgetMicrounits: Long, maxOutputCharacters: Int, maxInputBytes: Int,
      requestedModel: Option[String], callerModel: Option[String], callerEffort: Option[String], callerEligible: Boolean): AiGenericTaskRequest =
    new AiGenericTaskRequest(id, workIdentity, resultIdentity, contextAccess, reasoning, outputSchema,
      requiredCapabilities, requiredTools, maxLatencyMillis, budgetMicrounits, maxOutputCharacters, maxInputBytes,
      requestedModel, callerModel, callerEffort, callerEligible, None)
}

trait AiGenericTaskEncoder {
  def encode(request: AiGenericTaskRequest): Consequence[AiTaskPackage]
}

/** Per-invocation coordination; durable admission and adoption belong to the caller. */
private[runtime] final class AiReviewRun(
    request: AiDispatchContract.RequestId, work: AiDispatchContract.WorkId,
    candidate: AiDispatchContract.ReviewCandidate, owner: AiDispatchContract.ReviewStateOwner,
    continuation: Option[String], val continuationRoute: Option[AiDispatchContract.Route], val workOrder: Boolean = false) {
  import AiDispatchContract.*
  private var _binding: Option[ReviewExternalBinding] = None
  private var _blocked = false
  private var _closed = false
  private var _claiming = false
  private var _claim_failure = Option.empty[String]
  private var _last_attempt: Option[String] = None
  private var _declines = Vector.empty[AiGenericRouteAttempt]

  def attemptId(route: Route, model: String): String = {
    val fields = Vector(request.value, work.value, candidate.identity, candidate.revision,
      route.toString, model, continuation.getOrElse(""))
    val bytes = fields.mkString("\u0000").getBytes(java.nio.charset.StandardCharsets.UTF_8)
    java.security.MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString
  }

  def beginRoute(): Unit = synchronized { _last_attempt = None }
  def selectAttempt(attempt: String): Unit = synchronized { _last_attempt = Some(attempt) }
  def lastAttempt: Option[String] = synchronized(_last_attempt)
  def takeDeclines(): Vector[AiGenericRouteAttempt] = synchronized {
    val result = _declines
    _declines = Vector.empty
    result
  }
  def retainDecline(id: String, model: String, reason: String, receipt: AiTaskReceipt,
      count: Option[AiInputCountObservation] = None): Unit = synchronized {
    _declines :+= AiGenericRouteAttempt(AiGenericRouteKind.VerifiedDaily, id, "declined", Some(reason), 0L,
      Some(receipt), dispatchObservation = Some(AiProviderDispatchObservation(model, None, None)), inputCount = count)
  }

  def blocked: Boolean = synchronized(_blocked)
  def claimed: Boolean = synchronized(_binding.nonEmpty)
  def claimFailure: Option[String] = synchronized(_claim_failure)

  def claim(route: Route, model: String, attempt: String): Boolean = {
    val reserved = synchronized {
      if (_closed || _blocked || _claiming || _binding.nonEmpty || !DispatchId.isValidValue(attempt)) {
        _claim_failure = Some("review-state-claim-guard-refused")
        false
      }
      else { _claiming = true; true }
    }
    if (!reserved) false else {
      val binding = ReviewExternalBinding(request, work, candidate, route, ConcreteModelId(model),
        AttemptId(attempt), continuation)
      val admission = ReviewStateOwner._admit(owner, binding)
      val admitted = admission.isRight
      val accepted = synchronized {
        _claiming = false
        if (!admitted) { _blocked = true; _claim_failure = admission.swap.toOption }
        if (admitted && _closed) _claim_failure = Some("review-state-claim-unconfirmed")
        if (admitted && !_closed) { _binding = Some(binding); _last_attempt = Some(attempt); true } else false
      }
      if (admitted && !accepted) ReviewStateOwner._observe(owner, binding, ReviewExternalDisposition.Uncertain, None)
      accepted
    }
  }

  def record(disposition: ReviewExternalDisposition, receipt: Option[Receipt]): Boolean = {
    val current = synchronized(_binding)
    current match {
      case None => synchronized(!_blocked)
      case Some(binding) =>
        val recorded = ReviewStateOwner._observe(owner, binding, disposition, receipt)
        synchronized {
          if (!recorded) _blocked = true
          if (recorded && !_closed && (disposition == ReviewExternalDisposition.NotStarted ||
              binding.route == Route.Local && (disposition == ReviewExternalDisposition.Failed ||
                disposition == ReviewExternalDisposition.Completed))) _binding = None
          else _closed = true
        }
        recorded
    }
  }

  def close(): Unit = synchronized { _closed = true }
  def fail(): Unit = synchronized { _blocked = true; _closed = true }
}

enum AiGenericApiDisposition(val wire: String) {
  case Declined extends AiGenericApiDisposition("api-declined")
  case Failed extends AiGenericApiDisposition("api-failed")
  case Uncertain extends AiGenericApiDisposition("api-uncertain")
}

enum AiGenericTaskDecision {
  case CallerExecution(model: Option[String], effort: Option[String], reason: String)
  case CallerAfterApi(model: Option[String], effort: Option[String], reason: String,
    apiDisposition: AiGenericApiDisposition, originalResult: Option[AiTaskResult])
  case Unavailable(reason: String)
  case ApiResult(result: AiTaskResult)
  case Indeterminate(reason: String, receipt: AiTaskReceipt)
  case EncodingFailed(failure: Consequence[AiTaskPackage])
  case PreparationFailed(failure: Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)])
  case Unconfirmed(reason: String)
  case NoUsableAnswer
  case NeedsAdditionalContext(record: Record)
  case EvaluationFailed(reasonId: String)
  case RoutePreparationFailed(reason: String)
}

/** Only observed values are populated; the original result retains the receipt. */
final case class AiGenericTaskEvidence(requestIdentity: String, encodedBytes: Option[Int],
  reason: Option[String], receipt: Option[AiTaskReceipt], awaitFailure: Option[AiTaskAwaitFailure] = None)
private[ai] enum AiGenericRouteKind(val wire: String) {
  case LocalOllama extends AiGenericRouteKind("local-ollama")
  case VerifiedDaily extends AiGenericRouteKind("openai-daily")
  case VerifiedComplimentaryMonthly extends AiGenericRouteKind("openai-complimentary-monthly")
  case ProviderPrepaidCredit extends AiGenericRouteKind("openai-prepaid-credit")
  case ClaudeCli extends AiGenericRouteKind("claude-cli")
}
private[ai] final case class AiGenericRoute(kind: AiGenericRouteKind, binding: AiBoundedRecordBinding,
  provider: String, timeoutMillis: Long, transportLimits: Vector[(String, Long)] = Vector.empty) {
  require(binding != null && provider.nonEmpty && timeoutMillis > 0 && timeoutMillis <= AiTaskDeadline.maxMillis)
}
private[ai] final case class AiGenericRouteAttempt(route: AiGenericRouteKind, attemptId: String,
  outcome: String, reason: Option[String], elapsedMillis: Long, receipt: Option[AiTaskReceipt],
  inputLimit: Option[AiRouteInputLimit] = None,
  private[runtime] val evaluation: Option[AiResultEvaluationEvidence] = None,
  private[runtime] val dispatchObservation: Option[AiProviderDispatchObservation] = None,
  private[runtime] val inputCount: Option[AiInputCountObservation] = None)

private[ai] enum AiInputCountObservation(val wire: String) {
  case Counted(tokens: Long) extends AiInputCountObservation("counted")
  case NotDispatched extends AiInputCountObservation("not-dispatched")
  case Failed(requestId: Option[String]) extends AiInputCountObservation("failed")
  case Uncertain extends AiInputCountObservation("uncertain")
}

private[ai] final case class AiProviderDispatchObservation(model: String, effort: Option[String],
  reservedTokens: Option[Long])

private[ai] final case class AiRouteInputLimit(model: String, encodedBytes: Int, maximumBytes: Int) {
  def reason: String = s"Local model $model skipped because $encodedBytes UTF-8 bytes exceed its $maximumBytes-byte input limit"
}

final case class AiGenericTaskOutcome(decision: AiGenericTaskDecision, evidence: AiGenericTaskEvidence) {
  private[runtime] var _work_routing: Option[AiWorkRouting.Plan] = None
  private[ai] var routeAttempts: Vector[AiGenericRouteAttempt] = Vector.empty
  private[ai] var routePreparationFailures: Vector[Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)]] = Vector.empty
}

trait AiGenericTaskCapability {
  def runGeneric(request: AiGenericTaskRequest, encoder: AiGenericTaskEncoder)
      (using ExecutionContext): AiGenericTaskOutcome
}

/** A provider adapter's pre-dispatch attestation, bound to the exact request and selection.
 * The adapter must enforce these limits, including an end-to-end deadline, and make
 * exactly one transport attempt. A timeout after possible dispatch is Uncertain.
 * An adapter unable to guarantee any of these facts must decline preflight.
 */
final case class AiTaskInvocationCapability(
  request: AiTaskRequest,
  candidate: AiTaskCandidate,
  maxInputCharacters: Int,
  maxOutputCharacters: Int,
  maxCostMicrounits: Long,
  deadlineMillis: Long,
  exactModel: Boolean,
  singleAttempt: Boolean,
  endToEndDeadline: Boolean
)

trait AiTaskInvoker {
  /** Must not send a provider request. */
  def preflight(request: AiTaskRequest, candidate: AiTaskCandidate): Either[String, AiTaskInvocationCapability]
  /** Invoke once; return Uncertain if dispatch may have occurred without a conclusive result. */
  def invoke(request: AiTaskRequest, candidate: AiTaskCandidate): AiTaskDispatch

  private[ai] def candidatePriority(request: AiTaskRequest, candidate: AiTaskCandidate): Int = 0

  /** Only an exact, known pre-dispatch exhaustion may authorize another candidate. */
  private[ai] def takeExhaustionAfterDecline(request: AiTaskRequest, previous: AiTaskCandidate,
      next: AiTaskCandidate): Option[AiTaskPreDispatchExhaustion] = None

  private[ai] def takeTerminalExhaustion(request: AiTaskRequest,
      candidate: AiTaskCandidate): Option[AiTaskPreDispatchExhaustion] = None

  private[ai] def dispatchAfterPreflight(request: AiTaskRequest, candidate: AiTaskCandidate,
      deadline: AiTaskDeadline): AiTaskDispatch = {
    val unknown = AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown)
    if (!deadline.beginDispatch(unknown)) AiTaskDispatch.Declined("Deadline expired before dispatch", unknown)
    else invoke(request, candidate)
  }
}

/** One monotonic time window shared by selection, reservation and dispatch. */
final class AiTaskDeadline private (val endNanos: Long, startNanos: Long, readNanos: () => Long) {
  import AiTaskDeadline.ReviewDispatch.*
  private var _closed = false
  private var _route_observer: Option[ProviderRouteEvent => Unit] = None
  private var _launch_observed = false
  private var _late_output_observer: Option[(Boolean, Long, Long) => Unit] = None
  private var _late_output_observed = false
  private var _review_candidate_observer: Option[String => Unit] = None
  private var _review_dispatch: AiTaskDeadline.ReviewDispatch = Unrequested

  private[runtime] def requestReviewDispatch(): Boolean = synchronized {
    if (_closed || remainingMillis <= 0) false
    else { _review_dispatch = Possible; true }
  }

  private[runtime] def confirmReviewNotStarted(): Unit = synchronized {
    _review_dispatch = ConfirmedNotStarted
  }

  private[runtime] def reviewDispatch: AiTaskDeadline.ReviewDispatch = synchronized(_review_dispatch)

  private[ai] def observeReviewCandidate(observer: String => Unit): Unit = synchronized {
    _review_candidate_observer = Some(observer)
  }
  private[ai] def selectReviewCandidate(attempt: String): Unit = synchronized {
    _review_candidate_observer.foreach(_(attempt))
  }

  private[ai] def observeLateOutput(observer: (Boolean, Long, Long) => Unit): Unit = synchronized {
    _late_output_observer = Some(observer)
  }

  private[ai] def recordLateOutput(valid: Boolean): Unit = {
    val event = synchronized {
      val observed = readNanos()
      Option.when(!_late_output_observed && _receipt.nonEmpty && observed >= endNanos) {
        _late_output_observed = true
        val elapsed = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(observed - startNanos)
        val limit = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(endNanos - startNanos)
        (elapsed, limit)
      }.flatMap(value => _late_output_observer.map(_ -> value))
    }
    event.foreach { case (notify, (elapsed, limit)) => notify(valid, elapsed, limit) }
  }
  private[ai] def observeRoute(observer: ProviderRouteEvent => Unit): Unit = synchronized {
    _route_observer = Some(observer)
  }
  private[ai] def routeEvent(event: ProviderRouteEvent): Unit = synchronized {
    if (!_closed) _route_observer.foreach(_(event))
  }
  private var _phase_late_accounting = false
  private var _machine_share_continuation = false
  private var _pending_machine_share_continuation = false
  private[ai] def recordMachineShareContinuation(): Unit = synchronized {
    _machine_share_continuation = true
    _pending_machine_share_continuation = true
    routeEvent(ProviderRouteEvent.VerifiedMachineShareExhausted)
  }
  private[ai] def usedMachineShareContinuation: Boolean = synchronized(_machine_share_continuation)
  private[ai] def takeMachineShareContinuation(): Boolean = synchronized {
    val result = _pending_machine_share_continuation
    _pending_machine_share_continuation = false
    result
  }
  private[ai] def allowPhaseLateAccounting(): Unit = synchronized { _phase_late_accounting = true }
  private[ai] def permitsPhaseLateAccounting: Boolean = synchronized { _phase_late_accounting }
  private var _work_order_routing = false
  private var _confirmed_non_dispatch = false
  private var _input_count: Option[AiInputCountObservation] = None

  private[ai] def enableWorkOrderRouting(): Unit = synchronized { _work_order_routing = true }
  private[ai] def workOrderRouting: Boolean = synchronized(_work_order_routing)

  private[ai] def observeInputCount(value: AiInputCountObservation): Unit = synchronized {
    if (_work_order_routing && !_closed) _input_count = Some(value)
  }
  private[ai] def inputCountObservation: Option[AiInputCountObservation] = synchronized(_input_count)

  private[ai] def confirmNonDispatch(): Unit = synchronized {
    if (_work_order_routing && !_closed && !_launch_observed && _receipt.nonEmpty)
      _confirmed_non_dispatch = true
  }

  private[ai] def continueAfterNonDispatch(): Boolean = synchronized {
    if (!_work_order_routing || _closed || remainingMillis <= 0 ||
        (_receipt.nonEmpty && !_confirmed_non_dispatch)) false
    else {
      _receipt = None
      _group_evidence = None
      _daily_reserved = false
      _dispatch_observation = None
      _input_count = None
      _confirmed_non_dispatch = false
      true
    }
  }

  private var _daily_required = false
  private var _daily_reserved = false
  private var _dispatch_observation: Option[AiProviderDispatchObservation] = None
  private[ai] def observeDispatchSelection(selection: AiProviderDispatchObservation): Unit = synchronized {
    if (!_closed) _dispatch_observation = Some(selection)
  }
  private[ai] def dispatchObservation: Option[AiProviderDispatchObservation] = synchronized(_dispatch_observation)
  private[ai] def requireDailyReservation(): Unit = synchronized { _daily_required = true }
  private[ai] def recordDailyReservation(): Unit = synchronized { _daily_reserved = true }
  private[ai] def hasVerifiedGroup: Boolean = synchronized { !_closed && _group_evidence.nonEmpty }
  private[ai] def verifiedGroup: Option[String] = synchronized {
    Option.when(!_closed)(_group_evidence.map(_.group)).flatten
  }
  private var _receipt: Option[AiTaskReceipt] = None
  private var _group_evidence: Option[AiTaskGroupEvidence] = None
  private var _pre_dispatch_exhaustions = Vector.empty[AiTaskPreDispatchExhaustion]
  private[ai] def recordExhaustion(value: AiTaskPreDispatchExhaustion): Unit = synchronized {
    if (!_closed && _receipt.isEmpty) _pre_dispatch_exhaustions :+= value
  }
  private[ai] def retainedExhaustions: Vector[AiTaskPreDispatchExhaustion] = synchronized(_pre_dispatch_exhaustions)
  private[ai] def selectGroup(value: AiTaskGroupEvidence): Unit = synchronized {
    if (!_closed && _receipt.isEmpty) _group_evidence = Some(value)
  }
  private def _attributed(value: AiTaskReceipt): AiTaskReceipt =
    if (!value.reservationBasis.contains("verified-daily-reservation") && value.actualProvider.isEmpty) value
    else _group_evidence.fold(value.copy(preDispatchExhaustions = _pre_dispatch_exhaustions))(g =>
      value.copy(modelGroup = Some(g.group), allocationProvenance = Some(g.allocation),
        externalUsageProvenance = Some(g.externalProvenance), externalUsageTokens = Some(g.externalTokens),
        preDispatchExhaustions = _pre_dispatch_exhaustions))
  def remainingMillis: Long =
    java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(math.max(0L, endNanos - readNanos()))
  private[ai] def beginDispatch(initial: AiTaskReceipt): Boolean = synchronized {
    if (_closed || remainingMillis <= 0 || _receipt.nonEmpty || (_daily_required && (!_daily_reserved || _group_evidence.isEmpty || !initial.reservationBasis.contains("verified-daily-reservation")))) false
    else { _receipt = Some(initial); _route_observer.foreach(_(ProviderRouteEvent.DispatchAdmitted)); true }
  }
  private[ai] def observeReceipt(value: AiTaskReceipt): Unit = synchronized {
    if (_receipt.nonEmpty) {
      if (!_closed) _receipt = Some(value)
      _observe_route_response(value)
    }
  }
  private[ai] def observeRouteResponse(value: AiTaskReceipt): Unit = synchronized {
    if (!_closed && _receipt.nonEmpty) _observe_route_response(value)
  }
  private def _observe_route_response(value: AiTaskReceipt): Unit = {
    if (!_launch_observed && value.actualProvider.nonEmpty) {
      _launch_observed = true
      _route_observer.foreach(_(ProviderRouteEvent.ResponseObserved))
    }
  }
  private[ai] def observedReceipt: Option[AiTaskReceipt] = synchronized {
    _receipt.map(_attributed)
  }
  private[ai] def close(): Option[AiTaskReceipt] = synchronized {
    _closed = true
    _receipt
  }
  private[ai] def closeForReporting(): Option[AiTaskReceipt] = synchronized {
    _closed = true
    _receipt.map(_attributed)
  }
}

final case class AiTaskAwaitFailure(kind: String, exceptionType: String, receipt: Option[AiTaskReceipt])

object AiTaskDeadline {
  import java.util.concurrent.{FutureTask, LinkedBlockingQueue, TimeUnit, TimeoutException}
  private[runtime] enum ReviewDispatch {
    case Unrequested, Possible, ConfirmedNotStarted
  }
  private[ai] val maxMillis = 86400000L
  // Isolate blocking provider I/O from the deadline owner so it can cancel and retain the last receipt.
  private val _executor = new java.util.concurrent.ThreadPoolExecutor(4, 4, 30L,
    java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.ArrayBlockingQueue[Runnable](64),
    (r: Runnable) => { val t = new Thread(r, "textus-ai-bounded-task"); t.setDaemon(true); t }, // cncf-car-lint: ignore
    new java.util.concurrent.ThreadPoolExecutor.AbortPolicy())
  _executor.allowCoreThreadTimeOut(true)

  /** Left contains the last receipt if dispatch may have begun. */
  private[ai] def await[A](deadline: AiTaskDeadline)(body: => A): Either[Option[AiTaskReceipt], A] = {
    awaitClassified(deadline)(body).left.map(_.receipt)
  }

  private[ai] def awaitClassified[A](deadline: AiTaskDeadline)(body: => A): Either[AiTaskAwaitFailure, A] = {
    val task = new FutureTask[A](() => body)
    _await_task(deadline, task, None)
  }

  /** Lets provider workers request only synchronous callbacks on the waiting dispatch thread. */
  private[runtime] final class DispatchCallbacks(private val _pending: LinkedBlockingQueue[Option[Runnable]]) {
    def apply[A](body: => A): A = {
      val callback = new FutureTask[A](() => body)
      _pending.add(Some(callback))
      try callback.get() catch {
        case e: InterruptedException =>
          callback.cancel(false)
          throw e
      }
    }
  }

  private[runtime] def awaitWithDispatchCallbacks[A](deadline: AiTaskDeadline)
      (body: DispatchCallbacks => A): Either[AiTaskAwaitFailure, A] = {
    val pending = new LinkedBlockingQueue[Option[Runnable]]()
    val callbacks = new DispatchCallbacks(pending)
    val task = new FutureTask[A](() => body(callbacks)) {
      override protected def done(): Unit = { pending.add(None); () }
    }
    _await_task(deadline, task, Some(pending))
  }

  private def _await_task[A](deadline: AiTaskDeadline, task: FutureTask[A],
      callbacks: Option[LinkedBlockingQueue[Option[Runnable]]]): Either[AiTaskAwaitFailure, A] = {
    try {
      _executor.execute(task)
      callbacks.foreach { pending =>
        while (!task.isDone) {
          val remaining = deadline.remainingMillis
          if (remaining <= 0) throw new TimeoutException()
          val event = Option(pending.poll(remaining, TimeUnit.MILLISECONDS)).getOrElse(throw new TimeoutException())
          if (deadline.remainingMillis <= 0) throw new TimeoutException()
          if (!task.isDone) event.foreach(_.run())
        }
      }
      val remaining = deadline.remainingMillis
      if (remaining <= 0) throw new java.util.concurrent.TimeoutException()
      val result = task.get(remaining, java.util.concurrent.TimeUnit.MILLISECONDS)
      if (deadline.remainingMillis <= 0) Left(AiTaskAwaitFailure("timeout", classOf[java.util.concurrent.TimeoutException].getName, deadline.closeForReporting())) else Right(result)
    } catch {
      case e: InterruptedException =>
        val observed = deadline.closeForReporting(); task.cancel(true); _executor.remove(task)
        Thread.currentThread().interrupt(); Left(AiTaskAwaitFailure("interrupted", e.getClass.getName, observed))
      case e: java.util.concurrent.TimeoutException =>
        val observed = deadline.closeForReporting(); task.cancel(true); _executor.remove(task)
        Left(AiTaskAwaitFailure("timeout", e.getClass.getName, observed))
      case e: java.util.concurrent.RejectedExecutionException =>
        Left(AiTaskAwaitFailure("rejected", e.getClass.getName, deadline.closeForReporting()))
      case e: java.util.concurrent.ExecutionException =>
        Left(AiTaskAwaitFailure("execution-failed", Option(e.getCause).getOrElse(e).getClass.getName, deadline.closeForReporting()))
    }
  }

  private[ai] def after(startNanos: Long, durationMillis: Long, readNanos: () => Long = () => System.nanoTime())
      : AiTaskDeadline = {
    require(durationMillis > 0 && durationMillis <= maxMillis)
    new AiTaskDeadline(startNanos + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(durationMillis), startNanos, readNanos)
  }
}

/** Installed on the provider component by a host with a qualified usage policy.
  * Constructing this binding grants no provider effect. Preparation establishes
  * request-bound candidates without dispatch and supplies their bounded invoker.
  */
trait AiBoundedRecordBinding {
  private[ai] def genericRoutes: Option[Vector[AiGenericRoute]] = None
  private[ai] def workOrderRoutes: Option[Vector[AiGenericRoute]] = genericRoutes
  private[ai] def routeTotalTimeoutMillis: Option[Long] = None
  private[ai] def providerRoutingConfigured: Boolean = false
  private[ai] def inputLimitRefusal(request: AiTaskRequest, encodedBytes: Int): Option[AiRouteInputLimit] = None
  // An unwired monthly provider must never dispatch under Standard allowance.
  private[ai] def enforcesComplimentaryMonthlyReservation: Boolean = false
  def limits: AiBoundedRecordLimits
  def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
      : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)]
  /** Prepare only invokers that reserve verified included allowance before provider dispatch. */
  def prepareIncluded(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
      : Consequence[Option[(Vector[AiTaskCandidate], AiTaskInvoker)]] = Consequence.success(None)
}

object AiBoundedRecordBinding {
  private[ai] def combine(bindings: Vector[AiBoundedRecordBinding]): Option[AiBoundedRecordBinding] =
    bindings match {
      case Vector() => None
      case Vector(binding) => Some(binding)
      case values => Some(new AiBoundedRecordBinding {
        override val limits = AiBoundedRecordLimits(
          values.map(_.limits.maxLatencyMillis).min,
          values.map(_.limits.budgetMicrounits).min,
          values.map(_.limits.maxOutputCharacters).min,
          preferIncludedQuota = values.exists(_.limits.preferIncludedQuota),
          allowPaidOverage = values.forall(_.limits.allowPaidOverage)
        )

        override def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] =
          _prepare_c(_.prepare(request, deadline).map(Some(_))).map(_combined)

        override def prepareIncluded(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
            : Consequence[Option[(Vector[AiTaskCandidate], AiTaskInvoker)]] =
          _prepare_c(_.prepareIncluded(request, deadline)).map(prepared =>
            Option.when(prepared.nonEmpty)(_combined(prepared)))

        private def _prepare_c(
            prepare: AiBoundedRecordBinding => Consequence[Option[(Vector[AiTaskCandidate], AiTaskInvoker)]]
        ): Consequence[Vector[(Vector[AiTaskCandidate], AiTaskInvoker)]] =
          values.foldLeft(Consequence.success(Vector.empty[(Vector[AiTaskCandidate], AiTaskInvoker)])) {
            (previous, binding) => for {
              accumulated <- previous
              entry <- prepare(binding)
            } yield accumulated ++ entry
          }

        private def _combined(prepared: Vector[(Vector[AiTaskCandidate], AiTaskInvoker)])
            : (Vector[AiTaskCandidate], AiTaskInvoker) = {
          val entries = prepared.flatMap((candidates, invoker) => candidates.map(_ -> invoker))
          val bycandidate = entries.toMap
          val invoker = new AiTaskInvoker {
            override private[ai] def candidatePriority(r: AiTaskRequest, candidate: AiTaskCandidate): Int =
              bycandidate.get(candidate).fold(0)(_.candidatePriority(r, candidate))
            def preflight(r: AiTaskRequest, candidate: AiTaskCandidate): Either[String, AiTaskInvocationCapability] =
              bycandidate.get(candidate).toRight("Provider was absent from this bounded selection").flatMap(_.preflight(r, candidate))

            def invoke(r: AiTaskRequest, candidate: AiTaskCandidate): AiTaskDispatch =
              bycandidate(candidate).invoke(r, candidate)

            override private[ai] def takeExhaustionAfterDecline(r: AiTaskRequest, previous: AiTaskCandidate,
                next: AiTaskCandidate): Option[AiTaskPreDispatchExhaustion] =
              bycandidate.get(previous).flatMap(_.takeExhaustionAfterDecline(r, previous, next))

            override private[ai] def takeTerminalExhaustion(request: AiTaskRequest,
                candidate: AiTaskCandidate): Option[AiTaskPreDispatchExhaustion] =
              bycandidate.get(candidate).flatMap(_.takeTerminalExhaustion(request, candidate))

            override private[ai] def dispatchAfterPreflight(r: AiTaskRequest, candidate: AiTaskCandidate,
                deadline: AiTaskDeadline): AiTaskDispatch =
              bycandidate(candidate).dispatchAfterPreflight(r, candidate, deadline)
          }
          entries.map(_._1) -> invoker
        }
      })
    }
}

final case class AiBoundedRecordLimits(maxLatencyMillis: Long, budgetMicrounits: Long,
  maxOutputCharacters: Int, preferIncludedQuota: Boolean = true, allowPaidOverage: Boolean = false) {
  require(maxLatencyMillis > 0 && maxLatencyMillis <= AiTaskDeadline.maxMillis &&
    budgetMicrounits >= 0 && maxOutputCharacters > 0)
}

/** Host-provided reservation. Acquisition must be atomic across all users of the
 * same provider allowance, request-bound and bounded by the supplied deadline.
 * The authority must reject reuse of the same request across invoker instances;
 * a reservation remains consumed after a possible dispatch, including timeout.
 * Implementations must guarantee the reserved bound cannot incur paid overage
 * when the request disallows it; estimates and observed balances are not proof.
 */
final case class AiTaskAllowance(
  request: AiTaskRequest,
  candidate: AiTaskCandidate,
  maxOutputTokens: Int,
  maxCostMicrounits: Long,
  reservationBasis: Option[String] = None,
  validUntil: Option[java.time.Instant] = None
)
trait AiTaskAllowanceAuthority {
  def reserve(request: AiTaskRequest, candidate: AiTaskCandidate, deadlineNanos: Long): Either[String, AiTaskAllowance]
}

/** Supplied only by a host that owns and qualifies the actual bounded interpreter.
 * The implementation must make one POST, disallow redirects, bound the complete
 * response body, and respect the supplied remaining total timeout. A failure
 * after entry is conservatively treated as possibly dispatched.
 */
sealed trait AiTaskManagedPostResult
object AiTaskManagedPostResult {
  case object NotDispatched extends AiTaskManagedPostResult
  case object PossiblyDispatched extends AiTaskManagedPostResult
  case object TimedOut extends AiTaskManagedPostResult
  final case class Response(status: Int, requestId: Option[String], body: String) extends AiTaskManagedPostResult
}

trait AiTaskManagedPost {
  def isQualified: Boolean = false
  def post(body: io.circe.Json, timeoutMillis: Long, maxResponseBytes: Int): Either[String, (Int, Option[String], String)]
  def postObserved(body: io.circe.Json, timeoutMillis: Long, maxResponseBytes: Int): AiTaskManagedPostResult =
    post(body, timeoutMillis, maxResponseBytes) match {
      case Left(_) => AiTaskManagedPostResult.PossiblyDispatched
      case Right((status, requestId, response)) => AiTaskManagedPostResult.Response(status, requestId, response)
    }
}
