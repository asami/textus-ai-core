package org.simplemodeling.textus.ai.runtime

import java.util.concurrent.ConcurrentLinkedQueue
import org.goldenport.Consequence
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.record.Record
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/**
  * @since   Dec.  2, 2026
  * @version Dec.  2, 2026
  */
final class AiProviderPingSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  import AiProviderPing.{Credit, DailyStatus, Routes, Target}

  "Provider ping" should {
    "run only the requested route with a fixed prompt and the matching receipt" in {
      Given("separately configured synthetic local, daily and monthly routes")
      given ExecutionContext = ExecutionContext.test()
      val calls = new ConcurrentLinkedQueue[AiTaskAllowanceMode]()
      val routes = Routes(() => Vector(
        _route(AiGenericRouteKind.LocalOllama, "ollama", None, calls),
        _route(AiGenericRouteKind.VerifiedDaily, "openai", Some("verified-daily-reservation"), calls),
        _route(AiGenericRouteKind.VerifiedComplimentaryMonthly, "openai", Some("verified-promotional-credit-reservation"), calls)
      ), _ => Left("Credit observation was not requested"), (_, _) => Left("Daily status was not requested"))
      When("each inference route is pinged once")
      val results = Vector(Target.Local, Target.DailyOneMillion, Target.DailyTenMillion, Target.Monthly)
        .map(AiProviderPing.run(_, routes))
      Then("each reports pong on its own route without any alternative")
      results.map(_.hcursor.get[String]("status").toOption) shouldBe Vector.fill(4)(Some("ok"))
      calls.toArray.toVector shouldBe Vector(AiTaskAllowanceMode.Standard,
        AiTaskAllowanceMode.VerifiedDaily, AiTaskAllowanceMode.VerifiedDaily, AiTaskAllowanceMode.VerifiedComplimentaryMonthly)
      results.map(_.hcursor.get[String]("reservationBasis").toOption) shouldBe Vector(
        None, Some("verified-daily-reservation"), Some("verified-daily-reservation"), Some("verified-promotional-credit-reservation"))
      results.flatMap(_.hcursor.get[String]("modelGroup").toOption) shouldBe
        Vector("openai-daily-group-1", "openai-daily-group-2")
      results.flatMap(_.hcursor.get[Long]("dailyLimitTokens").toOption) shouldBe Vector(1000000L, 10000000L)
    }

    "report both free daily pools, free monthly credit and general credit without dispatching" in {
      Given("only read operations with one exhausted daily pool and a known complimentary credit balance")
      given ExecutionContext = ExecutionContext.test()
      val routes = Routes(() => Vector.empty, _ => Right(Credit(1L, 2L)), (pool, _) =>
        Right(DailyStatus("2026-12-02", 40L, 60L, 10, if (pool.limitTokens == 1000000L) 0L else 50L)))
      When("inference, the free allowance statuses and general credit are selected independently")
      val missing = AiProviderPing.run(Target.DailyOneMillion, routes)
      val first = AiProviderPing.run(Target.FreeDailyOneMillionStatus, routes)
      val second = AiProviderPing.run(Target.FreeDailyTenMillionStatus, routes)
      val monthly = AiProviderPing.run(Target.FreeMonthlyStatus, routes)
      val credit = AiProviderPing.run(Target.Credit, routes)
      Then("each status reports its own scope and an unobserved paid balance remains unavailable")
      missing.hcursor.get[String]("status") shouldBe Right("unavailable")
      first.hcursor.get[String]("status") shouldBe Right("exhausted")
      second.hcursor.get[String]("status") shouldBe Right("available")
      second.hcursor.get[Long]("remainingTokens") shouldBe Right(50L)
      monthly.hcursor.get[String]("status") shouldBe Right("exhausted")
      monthly.hcursor.get[Long]("remainingMicrounits") shouldBe Right(1L)
      credit.hcursor.get[String]("status") shouldBe Right("partial")
      credit.hcursor.get[String]("paidCreditStatus") shouldBe Right("unavailable")
      credit.hcursor.downField("complimentaryCredit").get[Long]("remainingMicrounits") shouldBe Right(1L)
    }
  }

  private def _route(kind: AiGenericRouteKind, provider: String, basis: Option[String],
    calls: ConcurrentLinkedQueue[AiTaskAllowanceMode]): AiGenericRoute = {
    val binding = new AiBoundedRecordBinding {
      val limits = AiBoundedRecordLimits(2000L, 0L, 128)
      override private[ai] def enforcesComplimentaryMonthlyReservation: Boolean =
        kind == AiGenericRouteKind.VerifiedComplimentaryMonthly
      def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
          : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
        val callerinput = AiTaskPackage(request.input.reference, request.input.provenance, request.input.content)
        val callerrequest = request.copy(input = callerinput)
        AiProviderPing.isProbe(callerrequest) shouldBe false
        AiProviderPing.dailyPool(callerrequest) shouldBe None
        val candidate = AiTaskCandidate(provider, "test-model", Set("structured-record"), Set.empty,
          Some(1L), 1L, request, Some(0L))
        Consequence.success(Vector(candidate) -> new AiTaskInvoker {
          def preflight(request: AiTaskRequest, candidate: AiTaskCandidate): Either[String, AiTaskInvocationCapability] =
            if (AiProviderPing.isProbe(request) && !request.allowPaidOverage)
              Right(AiTaskInvocationCapability(request, candidate, 512, 128, 0, request.maxLatencyMillis,
                exactModel = true, singleAttempt = true, endToEndDeadline = true))
            else Left("Expected a bounded probe")
          override private[ai] def dispatchAfterPreflight(request: AiTaskRequest, candidate: AiTaskCandidate,
              deadline: AiTaskDeadline): AiTaskDispatch =
            if (!request.requiresVerifiedDaily) super.dispatchAfterPreflight(request, candidate, deadline)
            else {
              val reserved = AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown, basis)
              val pool = AiProviderPing.dailyPool(request).map(_.identity).getOrElse("test-group")
              deadline.selectGroup(AiTaskGroupEvidence(pool, "test-allocation", "test-usage", 0L))
              deadline.recordDailyReservation()
              deadline.beginDispatch(reserved) shouldBe true
              invoke(request, candidate)
            }
          def invoke(request: AiTaskRequest, candidate: AiTaskCandidate): AiTaskDispatch = {
            calls.add(request.allowanceMode)
            AiTaskDispatch.Completed(Record.data("status" -> "pong"),
              AiTaskReceipt(Some(provider), Some(candidate.model), None, None, AiTaskUsage.Unknown, basis,
                modelGroup = AiProviderPing.dailyPool(request).map(_.identity)))
          }
        })
      }
    }
    AiGenericRoute(kind, binding, provider, 2000L)
  }
}
