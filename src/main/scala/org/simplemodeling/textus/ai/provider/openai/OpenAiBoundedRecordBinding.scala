package org.simplemodeling.textus.ai.provider.openai

import org.goldenport.Consequence
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.datastore.ManagedComponentDataStore
import org.simplemodeling.textus.ai.runtime.*
import scala.util.control.NonFatal

/** Host authority for one pinned OpenAI connection. Selection may read trusted
  * allowance state but must never dispatch inference. The same authority must
  * reserve the full bound atomically, against this connection, before any POST.
  *
  * @since   Nov. 23, 2026
  *  version Nov. 29, 2026
  * @version Dec.  8, 2026
  */
trait OpenAiTaskAllowanceAuthority extends AiTaskAllowanceAuthority {
  def connection: OpenAiRuntimeConfig
  def assess(request: AiTaskRequest, deadlineNanos: Long): Option[AiTaskCandidate]
}

private[ai] final class OpenAiBoundedRecordBinding(
  authority: ExecutionContext => Option[OpenAiTaskAllowanceAuthority],
  override val limits: AiBoundedRecordLimits,
  groups: Option[ExecutionContext => Option[(OpenAiRuntimeConfig, Vector[OpenAiLedgerBackedAllowance.Group], Int,
    OpenAiGroupAllocationVerifier, Option[OpenAiRequestSizingVerifier])]] = None,
  configuredAuthority: ExecutionContext => Option[OpenAiTaskAllowanceAuthority] = _ => None,
  monthlyOnly: Boolean = false,
  dailyMachineShare: Int = 100,
  dailyStore: Option[ManagedComponentDataStore] = None
) extends AiBoundedRecordBinding {
  override private[ai] def enforcesComplimentaryMonthlyReservation: Boolean = monthlyOnly

  private def _daily_pool(request: AiTaskRequest): Option[AiProviderPing.DailyPool] =
    request.input._diagnostic_target.flatMap(_.dailyPool).orElse(AiProviderPing.dailyPool(request))

  private def _daily_pool_code(request: AiTaskRequest): String =
    if (request.input._diagnostic_target.nonEmpty) "ai.task.daily-pool" else "ai.task.ping.daily-pool"
  override def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using context: ExecutionContext)
      : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] =
    if (monthlyOnly != (request.allowanceMode == AiTaskAllowanceMode.VerifiedComplimentaryMonthly))
      Consequence.success(Vector.empty[AiTaskCandidate] -> OpenAiBoundedRecordBinding.Unavailable)
    else if (groups.nonEmpty)
      _prepare_grouped_c(request, deadline, includedwork = false)
        .map(_.getOrElse(Vector.empty[AiTaskCandidate] -> OpenAiBoundedRecordBinding.Unavailable))
    else if (_daily_pool(request).nonEmpty)
      Consequence.operationIllegal(_daily_pool_code(request), "Verified grouped daily allowance is unavailable")
    else Consequence.success(_prepare_authority(() => authority(context), request, deadline)
      .getOrElse(Vector.empty[AiTaskCandidate] -> OpenAiBoundedRecordBinding.Unavailable))

  override def prepareIncluded(request: AiTaskRequest, deadline: AiTaskDeadline)(using context: ExecutionContext)
      : Consequence[Option[(Vector[AiTaskCandidate], AiTaskInvoker)]] =
    if (monthlyOnly) Consequence.success(None)
    else if (groups.nonEmpty) _prepare_grouped_c(request, deadline, includedwork = true)
    else if (_daily_pool(request).nonEmpty) Consequence.success(None)
    else Consequence.success(_prepare_authority(
      () => configuredAuthority(context).collect { case ledger: OpenAiLedgerBackedAllowance => ledger.forIncludedWork },
      request, deadline))

  private def _prepare_authority(lookup: () => Option[OpenAiTaskAllowanceAuthority], request: AiTaskRequest,
      deadline: AiTaskDeadline)(using context: ExecutionContext): Option[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
    val selected = try {
      for {
        _ <- Option.when(deadline.remainingMillis > 0)(())
        verified <- lookup()
        config = verified.connection
        if OpenAiBoundedRecordBinding.validConnection(config)
        post = new OpenAiManagedTaskPost(config, context)
        if post.isQualified
        if deadline.remainingMillis > 0
        candidate <- verified.assess(request, deadline.endNanos)
        if deadline.remainingMillis > 0 && candidate.verifiedForRequest == request &&
          candidate.provider == "openai" && candidate.model == config.model
      } yield candidate -> new OpenAiBoundedTaskInvoker(verified, post, 1024 * 1024, Some(deadline), context.clock)
    } catch { case NonFatal(_) => None }
    selected.map((candidate, invoker) => Vector(candidate) -> invoker)
  }

  private def _prepare_grouped_c(request: AiTaskRequest, deadline: AiTaskDeadline,
      includedwork: Boolean)(using ExecutionContext)
      : Consequence[Option[(Vector[AiTaskCandidate], AiTaskInvoker)]] = {
    val resolved = try groups.flatMap(_.apply(summon[ExecutionContext])) catch { case NonFatal(_) => None }
    resolved match {
      case Some(config) => _prepare_groups_c(request, deadline, config, includedwork).map(Some(_))
      case None if deadline.workOrderRouting => Consequence.success(None)
      case None => Consequence.configurationInvalid("OpenAI daily allowance is not configured for the current UTC day")
    }
  }

  private def _prepare_groups_c(request: AiTaskRequest, deadline: AiTaskDeadline,
      config: (OpenAiRuntimeConfig, Vector[OpenAiLedgerBackedAllowance.Group], Int,
        OpenAiGroupAllocationVerifier, Option[OpenAiRequestSizingVerifier]),
      includedwork: Boolean)(using context: ExecutionContext)
      : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
    val (connection, allocations, margin, verifier, sizing) = config
    try {
      val poolallocations = _daily_pool(request).fold(allocations)(
        OpenAiLedgerBackedAllowance.groupsForDailyPool(allocations, _))
      val selectedallocations = poolallocations.filter(group =>
          request.requestedModel.forall(_ == group.allocation.model) &&
            request.input._work_routing.forall(_.allowsDaily(group.allocation.model, group.allocation.modelPool)))
      if (selectedallocations.isEmpty && (poolallocations.nonEmpty || request.input._work_routing.nonEmpty))
        return Consequence.success(Vector.empty[AiTaskCandidate] -> OpenAiBoundedRecordBinding.Unavailable)
      if (selectedallocations.isEmpty)
        return Consequence.operationIllegal(_daily_pool_code(request), "The requested verified daily pool is unavailable")
      val members = OpenAiLedgerBackedAllowance.routeMembers(selectedallocations, request, context, verifier, dailyStore)
      val entries = members.flatMap { member =>
        val allocation = member.group.allocation
        val selected = connection.copy(model = allocation.model, organization = Some(allocation.organization),
          project = Some(allocation.project))
        val responses = OpenAiBoundedRequest.usesResponses(request, selected.model)
        val counter = Option.when(responses)(OpenAiManagedTaskPost.responsesCounter(selected, context))
        val ledger = new OpenAiLedgerBackedAllowance(selected, allocation, context, margin, sizing, Some(member), counter,
          machineShare = dailyMachineShare, dailyStore = dailyStore.filter(_ => member.group.machineledger))
        val authority = if (includedwork && request.kind == "program-repair") ledger.forIncludedWork else ledger
        val post = if (responses) OpenAiManagedTaskPost.responses(authority.connection, context)
          else new OpenAiManagedTaskPost(authority.connection, context)
        if (!OpenAiBoundedRecordBinding.validConnection(authority.connection) || !post.isQualified || deadline.remainingMillis <= 0) None
        else authority.assess(request, deadline.endNanos).map { candidate =>
          (candidate, member, new OpenAiBoundedTaskInvoker(authority, post, 1024 * 1024, Some(deadline), context.clock))
        }
      }
      val invoker = new AiTaskInvoker {
        private def entry(c: AiTaskCandidate) = entries.find(_._1 == c)
        private def attributed(c: AiTaskCandidate, dispatch: AiTaskDispatch): AiTaskDispatch = {
          val group = entry(c).get._2.group
          def receipt(value: AiTaskReceipt): AiTaskReceipt =
            if (!value.reservationBasis.contains("verified-daily-reservation")) value
            else value.copy(modelGroup = Some(group.allocation.modelPool),
              allocationProvenance = group.allocation.daily.map(_.window.provenance),
              externalUsageProvenance = Some(group.externalProvenance), externalUsageTokens = Some(group.externalTokens))
          dispatch match {
            case AiTaskDispatch.Completed(output, r) => AiTaskDispatch.Completed(output, receipt(r))
            case AiTaskDispatch.Declined(reason, r) => AiTaskDispatch.Declined(reason, receipt(r))
            case AiTaskDispatch.Failed(reason, r) => AiTaskDispatch.Failed(reason, receipt(r))
            case AiTaskDispatch.Uncertain(reason, r) => AiTaskDispatch.Uncertain(reason, receipt(r))
          }
        }
        def preflight(r: AiTaskRequest, c: AiTaskCandidate): Either[String, AiTaskInvocationCapability] =
          entry(c).toRight("Candidate unavailable").flatMap(_._3.preflight(r, c))
        override private[ai] def candidatePriority(r: AiTaskRequest, c: AiTaskCandidate): Int =
          if (r == request) entry(c).fold(0)(e =>
            OpenAiBoundedRecordBinding.groupPriority(r.kind, e._2.group.allocation.modelPool, c.model)) else 0
        def invoke(r: AiTaskRequest, c: AiTaskCandidate): AiTaskDispatch = attributed(c, entry(c).get._3.invoke(r, c))
        override private[ai] def dispatchAfterPreflight(r: AiTaskRequest, c: AiTaskCandidate,
            d: AiTaskDeadline): AiTaskDispatch = {
          val group = entry(c).get._2.group
          d.selectGroup(AiTaskGroupEvidence(group.allocation.modelPool, group.allocation.daily.get.window.provenance,
            group.externalProvenance, group.externalTokens))
          attributed(c, entry(c).get._3.dispatchAfterPreflight(r, c, d))
        }
        override private[ai] def takeExhaustionAfterDecline(r: AiTaskRequest, previous: AiTaskCandidate,
            next: AiTaskCandidate): Option[AiTaskPreDispatchExhaustion] = {
          if (r != request || previous.provider != "openai" || next.provider != "openai" ||
              previous.model == next.model || entry(next).isEmpty) None
          else _take_group_exhaustion(previous, allowmachineshare = true)
        }
        override private[ai] def takeTerminalExhaustion(request: AiTaskRequest,
            candidate: AiTaskCandidate): Option[AiTaskPreDispatchExhaustion] =
          if (candidate.verifiedForRequest == request) _take_group_exhaustion(candidate, allowmachineshare = false)
          else None

        private def _take_group_exhaustion(candidate: AiTaskCandidate, allowmachineshare: Boolean): Option[AiTaskPreDispatchExhaustion] =
          entry(candidate).flatMap { e =>
            val group = e._2.group
            e._2.takeExhaustion(allowmachineshare).map { result =>
              if (result == OpenAiDailyRouteResult.MachineShareExhausted) deadline.recordMachineShareContinuation()
              AiTaskPreDispatchExhaustion("openai", candidate.model, group.allocation.modelPool,
                group.allocation.daily.get.window.provenance, group.externalProvenance, group.externalTokens)
            }
          }
      }
      Consequence.success(entries.map(_._1) -> invoker)
    } catch { case NonFatal(_) => Consequence.success(Vector.empty[AiTaskCandidate] -> OpenAiBoundedRecordBinding.Unavailable) }
  }

}

private[ai] object OpenAiBoundedRecordBinding {
  def validConnection(config: OpenAiRuntimeConfig): Boolean =
    config.provider == "openai" && config.mode == "remote" && config.engine == "gpt" &&
      config.endpoint.getScheme == "https" && config.endpoint.getHost != null &&
      config.endpoint.getRawUserInfo == null && config.endpoint.getRawQuery == null &&
      config.endpoint.getRawFragment == null && config.timeoutSeconds > 0 &&
      config.model.trim.nonEmpty && config.apiKey.trim.nonEmpty
  private[ai] def groupPriority(kind: String, pool: String, model: String): Int = (kind, pool, model) match {
    case ("review" | "independent-review", "openai-daily-group-1", "gpt-6-astra") => -2
    case ("review" | "independent-review", "openai-daily-group-2", "gpt-5.6-terra") => -1
    case ("compiler-repair" | "program-repair", "openai-daily-group-2", "gpt-5.6-terra") => -2
    case (_, "openai-daily-group-1", "gpt-6-astra") => -1
    case _ => 0
  }

  private[openai] object Unavailable extends AiTaskInvoker {
    override def preflight(r: AiTaskRequest, c: AiTaskCandidate): Either[String, AiTaskInvocationCapability] =
      Left("OpenAI connection has no verified allowance for this request")

    override def invoke(r: AiTaskRequest, c: AiTaskCandidate): AiTaskDispatch =
      AiTaskDispatch.Declined("OpenAI connection has no verified allowance for this request",
        AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown))
  }
}
