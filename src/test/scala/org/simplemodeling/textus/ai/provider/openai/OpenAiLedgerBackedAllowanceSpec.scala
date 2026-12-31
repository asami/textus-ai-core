package org.simplemodeling.textus.ai.provider.openai

import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.{Instant, ZoneOffset}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicLong
import io.circe.Json
import org.goldenport.Consequence
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.datastore.sql.SqlDataStore
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.simplemodeling.textus.ai.runtime.*

/*
 * @since   Nov. 24, 2026
 *  version Nov. 29, 2026
 * @version Dec.  6, 2026
 */
final class OpenAiLedgerBackedAllowanceSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  private val config = OpenAiRuntimeConfig(endpoint = URI.create("https://api.openai.com"),
    apiKey = "fixture-key", model = "gpt-5.6-terra")
  private def window: Vector[(String, Json)] = {
    val now = Instant.now()
    Vector("validFrom" -> Json.fromString(now.minusSeconds(60).toString),
      "expiresAt" -> Json.fromString(now.plusSeconds(300).toString), "provenance" -> Json.fromString("operator-evidence"))
  }
  private def allocation(daily: Boolean, ineligible: Boolean): String = {
    val w = window
    val common = Vector("organization" -> Json.fromString("org-fixture"), "project" -> Json.fromString("proj-fixture"),
      "origin" -> Json.fromString("https://api.openai.com"), "model" -> Json.fromString(config.model),
      "modelPool" -> Json.fromString("openai-daily-group-2"), "inputTokenCeiling" -> Json.fromLong(1050000),
      "maxOutputTokens" -> Json.fromInt(32), "fullCostMicros" -> Json.fromLong(5250576),
      "reviewMaxOutputTokens" -> Json.fromInt(32), "repairMaxOutputTokens" -> Json.fromInt(24),
      "sizing" -> Json.obj("model" -> Json.fromString(config.model),
        "format" -> Json.fromString("chat-completions-bounded-record-v1"),
        "tokensPerByte" -> Json.fromLong(1), "overheadTokens" -> Json.fromLong(1049000),
        "provenance" -> Json.fromString("synthetic-fixture-only")))
    val d = if (daily) Vector("daily" -> Json.obj((w ++ Vector(
      "day" -> Json.fromString(Instant.now().atZone(ZoneOffset.UTC).toLocalDate.toString),
      "limitTokens" -> Json.fromLong(1166703)))*)) else Vector.empty
    val c = Vector("credit" -> Json.obj((w ++ Vector("allocationId" -> Json.fromString("credit-fixture"),
      "limitMicros" -> Json.fromLong(5250576)))*))
    val noDaily = if (ineligible) Vector("dailyIneligible" -> Json.obj(w*)) else Vector.empty
    Json.obj((common ++ d ++ c ++ noDaily)*).noSpaces
  }
  private def request(id: String) = AiTaskRequest(id, "review", AiTaskPackage("reference", "fixture", "hello"),
    "{}", Set("structured-record"), Set.empty, "standard", 10000L, 0L, true, false)
  private def fixture(f: ExecutionContext => Unit): Unit = {
    val path = Files.createTempDirectory("openai-host-ledger-").resolve("ledger.db")
    val db = SqlDataStore.sqlite(path.toString)
    val ctx = ExecutionContext.test()
    ctx.dataStoreSpace.useDataStore(db)
    try f(ctx) finally db.closeC()
  }
  private val fixtureVerifier = new OpenAiRequestSizingVerifier {
    def verify(endpoint: String, model: String, format: String, tokensPerByte: Long,
        overheadTokens: Long, provenance: String): Boolean =
      endpoint == "https://api.openai.com" && model == "gpt-5.6-terra" &&
        format == "chat-completions-bounded-record-v1" && tokensPerByte == 1 &&
        Set(100L, 1049000L).contains(overheadTokens) && provenance == "synthetic-fixture-only"
  }
  private def deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)

  private def _post_fixture(f: Json => Either[String, (Int, Option[String], String)]): AiTaskManagedPost =
    new AiTaskManagedPost {
      override def isQualified: Boolean = true
      def post(body: Json, timeoutMillis: Long, maxResponseBytes: Int): Either[String, (Int, Option[String], String)] =
        f(body)
    }

  private def _count_response(tokens: Long): Either[String, (Int, Option[String], String)] =
    Right((200, Some("count-id"), s"""{"object":"response.input_tokens","input_tokens":$tokens}"""))

  private def _astra_authority(ctx: ExecutionContext, r: AiTaskRequest, cutoff: Long, inputlimit: Long,
      counter: Option[AiTaskManagedPost]): OpenAiLedgerBackedAllowance = {
    val base = OpenAiLedgerBackedAllowance.parse(allocation(true, false), config).get
    val gross = (cutoff * 100L + 89L) / 90L
    val selected = base.copy(model = "gpt-6-astra", modelPool = "openai-daily-group-1", inputLimit = inputlimit,
      daily = base.daily.map(_.copy(limit = gross)), credit = None, sizing = None)
    val group = OpenAiLedgerBackedAllowance.Group(selected, 0L, "external-fixture")
    val verifier = new OpenAiGroupAllocationVerifier {
      def verify(organization: String, project: String, model: String, modelPool: String,
          day: java.time.LocalDate, limitTokens: Long, externalTokens: Long, validFrom: Instant,
          expiresAt: Instant, allocationProvenance: String, externalProvenance: String,
          inputTokenCeiling: Long, maxOutputTokens: Int): Boolean =
        model == selected.model && modelPool == selected.modelPool && limitTokens == gross &&
          externalTokens == 0 && inputTokenCeiling == inputlimit && maxOutputTokens == 32
    }
    val member = OpenAiLedgerBackedAllowance.routeMembers(Vector(group), r, ctx, verifier).head
    new OpenAiLedgerBackedAllowance(config.copy(model = selected.model), selected, ctx, 10, None, Some(member), counter)
  }

  private def _astra_response(input: Long): Either[String, (Int, Option[String], String)] =
    Right((200, Some("response-http-id"), s"""{
      "object":"response","id":"astra-fixture-response","model":"gpt-6-astra","status":"completed",
      "usage":{"input_tokens":$input,"output_tokens":2,"total_tokens":${input + 2}},
      "output":[{"type":"reasoning","summary":[]},
        {"type":"message","role":"assistant","status":"completed","content":[{"type":"output_text","text":"{}"}]}]
    }"""))

  private def _deep_review_plan: AiWorkRouting.Plan = {
    val work = AiWorkRouting.classifyC(AiDispatchContract.WorkKind.IndependentReview, AiWorkRouting.Purpose.Integration,
      org.goldenport.cncf.spi.ai.runner.AiExecutionClass.DeepThinking, independenceRequired = true).TAKE
    AiWorkRouting._resolve_c(work, None).TAKE
  }

  "A host-owned OpenAI allocation" should {
    "require a matching connection for explicit complimentary credit" in fixture { ctx =>
      val matched = config.copy(organization = Some("org-fixture"), project = Some("proj-fixture"))
      val raw = allocation(false, false)
      OpenAiLedgerBackedAllowance.parseComplimentaryCredit(raw, config) shouldBe None
      OpenAiLedgerBackedAllowance.parseComplimentaryCredit(raw, matched.copy(project = Some("other"))) shouldBe None
      val allocationValue = OpenAiLedgerBackedAllowance.parseComplimentaryCredit(raw, matched).get
      val task = request("monthly-only").copy(allowanceMode = AiTaskAllowanceMode.VerifiedComplimentaryMonthly)
      OpenAiLedgerBackedAllowance.create(matched, allocationValue, ctx, sizingVerifier = Some(fixtureVerifier))
        .assess(task, deadline) shouldBe None
      val rejectedEvidence = new OpenAiCreditGrantVerifier { def verify(g: OpenAiCreditGrant): Boolean = false }
      val rejected = OpenAiLedgerBackedAllowance.create(matched, allocationValue, ctx,
        sizingVerifier = Some(fixtureVerifier), creditEvidenceVerifier = Some(rejectedEvidence))
      rejected.reserve(task, rejected.assess(task, deadline).get, deadline).isLeft shouldBe true
      val creditEvidence = new OpenAiCreditGrantVerifier {
        def verify(g: OpenAiCreditGrant): Boolean = g.allocationId == "credit-fixture" &&
          g.allocationProvenance == "operator-evidence" && g.request.scope.organization == "org-fixture"
      }
      val authority = OpenAiLedgerBackedAllowance.create(matched, allocationValue, ctx,
        sizingVerifier = Some(fixtureVerifier), creditEvidenceVerifier = Some(creditEvidence))
      val candidate = authority.assess(task, deadline).get
      authority.reserve(task, candidate, deadline).toOption.get.reservationBasis shouldBe Some("verified-promotional-credit-reservation")
      authority.reserve(task, candidate, deadline).isLeft shouldBe true
      authority.assess(task.copy(id = "second-monthly"), deadline).nonEmpty shouldBe true
      authority.reserve(task.copy(id = "second-monthly"),
        authority.assess(task.copy(id = "second-monthly"), deadline).get, deadline).isLeft shouldBe true
    }

    "reserve and invoke only the second group after a confirmed first-group exhaustion" in fixture { ctx =>
      val base = OpenAiLedgerBackedAllowance.parse(allocation(true, false), config).get
      val sizing = base.sizing.get.copy(overheadTokens = 100)
      val first = base.copy(model = "gpt-5.6-sol", modelPool = "openai-daily-group-1",
        credit = None, sizing = Some(sizing.copy(model = "gpt-5.6-sol")))
      val second = base.copy(credit = None, sizing = Some(sizing))
      val groups = Vector(OpenAiLedgerBackedAllowance.Group(first, first.daily.get.limit, "external-1"),
        OpenAiLedgerBackedAllowance.Group(second, 0L, "external-2"))
      val verifier = new OpenAiGroupAllocationVerifier {
        def verify(organization: String, project: String, model: String, modelPool: String,
            day: java.time.LocalDate, limitTokens: Long, externalTokens: Long, validFrom: Instant,
            expiresAt: Instant, allocationProvenance: String, externalProvenance: String,
            inputTokenCeiling: Long, maxOutputTokens: Int): Boolean = true
      }
      val sizeVerifier = new OpenAiRequestSizingVerifier {
        def verify(endpoint: String, model: String, format: String, tokensPerByte: Long,
            overheadTokens: Long, provenance: String): Boolean = Set(first.model, second.model)(model) &&
          tokensPerByte == 1 && overheadTokens == 100 && provenance == "synthetic-fixture-only"
      }
      val r = request("two-group-invocation")
      val members = OpenAiLedgerBackedAllowance.routeMembers(groups, r, ctx, verifier)
      val authorities = members.map { m =>
        new OpenAiLedgerBackedAllowance(config.copy(model = m.group.allocation.model), m.group.allocation,
          ctx, 10, Some(sizeVerifier), Some(m))
      }
      var posted = Vector.empty[String]
      val post = new AiTaskManagedPost {
        override def isQualified = true
        def post(body: Json, timeoutMillis: Long, maxResponseBytes: Int) = {
          posted :+= body.hcursor.get[String]("model").toOption.get
          Left("offline uncertainty")
        }
      }
      val firstCandidate = authorities(0).assess(r, deadline).get
      val secondCandidate = authorities(1).assess(r, deadline).get
      new OpenAiBoundedTaskInvoker(authorities(0), post, 4096).invoke(r, firstCandidate)
        .isInstanceOf[AiTaskDispatch.Declined] shouldBe true
      members(0).takeExhaustion(allowMachineShare = false) shouldBe Some(OpenAiDailyRouteResult.KnownExhausted)
      new OpenAiBoundedTaskInvoker(authorities(1), post, 4096).invoke(r, secondCandidate)
        .isInstanceOf[AiTaskDispatch.Uncertain] shouldBe true
      posted shouldBe Vector("gpt-5.6-terra")
      authorities(1).reserve(r, secondCandidate, deadline).isLeft shouldBe true
    }

    "continue a live WorkOrder daily claim only on confirmed generation non-dispatch or known share exhaustion" in {
      Vector("not-dispatched", "machine-share", "uncertain").foreach { scenario => fixture { ctx =>
        Given("two verified daily groups sharing one real allowance ledger claim")
        val task = request(s"work-order-two-pool-$scenario").copy(allowanceMode = AiTaskAllowanceMode.VerifiedDaily)
        val base = OpenAiLedgerBackedAllowance.parse(allocation(true, false), config).get
        val sizing = base.sizing.get.copy(overheadTokens = 100)
        val firstmodel = "gpt-5.6-sol"
        val firstbound = OpenAiBoundedRequest.body(task, firstmodel, 32).noSpaces
          .getBytes(StandardCharsets.UTF_8).length + 132L
        val limit = (firstbound * 100L + 89L) / 90L
        val first = base.copy(model = firstmodel, modelPool = "openai-daily-group-1", credit = None,
          daily = base.daily.map(_.copy(limit = limit)), sizing = Some(sizing.copy(model = firstmodel)))
        val second = base.copy(credit = None, sizing = Some(sizing))
        val groups = Vector(OpenAiLedgerBackedAllowance.Group(first, 0L, "external-1"),
          OpenAiLedgerBackedAllowance.Group(second, 0L, "external-2"))
        val verifier = new OpenAiGroupAllocationVerifier {
          def verify(organization: String, project: String, model: String, modelPool: String,
              day: java.time.LocalDate, limitTokens: Long, externalTokens: Long, validFrom: Instant,
              expiresAt: Instant, allocationProvenance: String, externalProvenance: String,
              inputTokenCeiling: Long, maxOutputTokens: Int): Boolean = true
        }
        val sizeverifier = new OpenAiRequestSizingVerifier {
          def verify(endpoint: String, model: String, format: String, tokensPerByte: Long,
              overheadTokens: Long, provenance: String): Boolean = Set(first.model, second.model)(model) &&
            tokensPerByte == 1 && overheadTokens == 100
        }
        val members = OpenAiLedgerBackedAllowance.routeMembers(groups, task, ctx, verifier)
        val authorities = members.map { member =>
          new OpenAiLedgerBackedAllowance(config.copy(model = member.group.allocation.model), member.group.allocation,
            ctx, 10, Some(sizeverifier), Some(member), machineShare = if (scenario == "machine-share") 50 else 100)
        }
        val window = AiTaskDeadline.after(System.nanoTime(), 5000L)
        window.enableWorkOrderRouting()
        window.requireDailyReservation()
        var posts = Vector.empty[String]
        val transport = new AiTaskManagedPost {
          override def isQualified: Boolean = true
          def post(body: Json, timeoutMillis: Long, maxResponseBytes: Int): Either[String, (Int, Option[String], String)] =
            fail("Expected observed transport")
          override def postObserved(body: Json, timeoutMillis: Long, maxResponseBytes: Int): AiTaskManagedPostResult = {
            val model = body.hcursor.get[String]("model").toOption.get
            posts :+= model
            if (model == firstmodel && scenario == "not-dispatched") AiTaskManagedPostResult.NotDispatched
            else AiTaskManagedPostResult.PossiblyDispatched
          }
        }

        When("the first pool does not send or has an uncertain effect")
        def _attempt_(index: Int): AiTaskDispatch = {
          val authority = authorities(index)
          window.selectGroup(AiTaskGroupEvidence(groups(index).allocation.modelPool, "fixture", "fixture", 0))
          new OpenAiBoundedTaskInvoker(authority, transport, 4096, Some(window))
            .dispatchAfterPreflight(task, authority.assess(task, window.endNanos).get, window)
        }
        val result = _attempt_(0)

        Then("only confirmed no-send can continue and a fresh owner cannot reclaim the request")
        if (scenario == "uncertain") {
          result shouldBe a[AiTaskDispatch.Uncertain]
          window.continueAfterNonDispatch() shouldBe false
          posts shouldBe Vector(firstmodel)
        } else {
          result shouldBe a[AiTaskDispatch.Declined]
          window.continueAfterNonDispatch() shouldBe true
          _attempt_(1) shouldBe a[AiTaskDispatch.Uncertain]
          posts shouldBe (if (scenario == "machine-share") Vector(second.model) else Vector(firstmodel, second.model))
        }
        val replay = OpenAiLedgerBackedAllowance.routeMembers(groups, task, ctx, verifier)(1)
        val authority = new OpenAiLedgerBackedAllowance(config, second, ctx, 10, Some(sizeverifier), Some(replay))
        authority.reserve(task, authority.assess(task, deadline).get, deadline).isLeft shouldBe true
      }}
    }

    "separate completion from settlement for included Terra program repair" in {
      Vector("settled", "missing", "inconsistent", "http-only", "unattributable", "invalid-output", "http-error").foreach { scenario => fixture { ctx =>
        Given("an included program repair with one available Terra reservation in the SQLite daily pool")
        val first = request("program-repair-first").copy(kind = "program-repair")
        val next = first.copy(id = "program-repair-next")
        val body = OpenAiBoundedRequest.body(first, config.model, 24)
        val bound = body.noSpaces.getBytes(java.nio.charset.StandardCharsets.UTF_8).length.toLong + 124L
        val cutoff = bound + 2L
        val gross = (cutoff * 100L + 89L) / 90L
        val base = OpenAiLedgerBackedAllowance.parse(allocation(true, false), config).get
        val selected = base.copy(daily = base.daily.map(_.copy(limit = gross)), credit = None,
          sizing = base.sizing.map(_.copy(overheadTokens = 100)))
        val group = OpenAiLedgerBackedAllowance.Group(selected, 0L, "external-fixture")
        val verifier = new OpenAiGroupAllocationVerifier {
          def verify(organization: String, project: String, model: String, modelPool: String,
              day: java.time.LocalDate, limitTokens: Long, externalTokens: Long, validFrom: Instant,
              expiresAt: Instant, allocationProvenance: String, externalProvenance: String,
              inputTokenCeiling: Long, maxOutputTokens: Int): Boolean =
            model == config.model && modelPool == "openai-daily-group-2" && limitTokens == gross && externalTokens == 0
        }
        def _authority_(r: AiTaskRequest): OpenAiLedgerBackedAllowance = {
          val member = OpenAiLedgerBackedAllowance.routeMembers(Vector(group), r, ctx, verifier).head
          new OpenAiLedgerBackedAllowance(config, selected, ctx, 10, Some(fixtureVerifier), Some(member)).forIncludedWork
        }
        val authority = _authority_(first)
        val competing = _authority_(next)
        val candidate = authority.assess(first, deadline).get
        val nextcandidate = competing.assess(next, deadline).get
        var posted = Vector.empty[Json]
        var during = Option.empty[Either[String, AiTaskAllowance]]
        val transport = _post_fixture { actual =>
          posted :+= actual
          during = Some(competing.reserve(next, nextcandidate, deadline))
          val total = if (scenario == "inconsistent") 3 else 2
          val usage = if (scenario == "missing" || scenario == "invalid-output") ""
            else s""","usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":$total}"""
          val bodyid = scenario match {
            case "http-only" => ""
            case "unattributable" => """"id":"resp_wrong-route","""
            case _ => """"id":"chatcmpl-program-repair","""
          }
          val content = if (scenario == "invalid-output") "not-json" else "{}"
          val status = if (scenario == "http-error") 503 else 200
          val httpid = scenario match {
            case "missing" => None
            case "unattributable" => Some("req_" + "x" * 129)
            case _ => Some("req_program-repair")
          }
          Right((status, httpid,
            s"""{$bodyid"model":"${config.model}"$usage,"choices":[{"finish_reason":"stop","message":{"content":"$content"}}]}"""))
        }
        val invoker = new OpenAiBoundedTaskInvoker(authority, transport, 4096)

        When("the provider returns one structured response and the caller presents the same invocation again")
        val result = invoker.invoke(first, candidate)
        val repeated = invoker.invoke(first, candidate)

        Then("valid attributed output remains usable, only settlement reduces the hold, and inference is never repeated")
        during shouldBe Some(Left("Daily allowance exhausted"))
        posted shouldBe Vector(body)
        repeated shouldBe a[AiTaskDispatch.Uncertain]
        (scenario, result) match {
          case ("settled", AiTaskDispatch.Completed(_, receipt)) =>
            receipt.usage shouldBe AiTaskUsage.DailyReservation(Some(2L), settled = true)
            receipt.reservationBasis shouldBe Some("verified-daily-reservation")
            competing.reserve(next, nextcandidate, deadline).isRight shouldBe true
          case ("http-error", AiTaskDispatch.Failed(reason, _)) =>
            reason shouldBe "Provider returned HTTP 503"
            competing.reserve(next, nextcandidate, deadline) shouldBe Left("Daily allowance exhausted")
          case ("missing" | "inconsistent" | "http-only", AiTaskDispatch.Completed(_, receipt)) =>
            receipt.usage shouldBe AiTaskUsage.DailyReservation(
              Option.when(scenario == "http-only")(2L), settled = false)
            receipt.reservationBasis shouldBe Some("verified-daily-reservation")
            receipt.providerRequestId shouldBe Option.unless(scenario == "missing")("req_program-repair")
            receipt.trace shouldBe Option.when(scenario == "missing")("chatcmpl-program-repair")
            competing.reserve(next, nextcandidate, deadline) shouldBe Left("Daily allowance exhausted")
          case ("unattributable", AiTaskDispatch.Uncertain(_, receipt)) =>
            receipt.providerRequestId shouldBe None
            receipt.trace shouldBe None
            receipt.usage shouldBe AiTaskUsage.DailyReservation(Some(2L), settled = false)
            competing.reserve(next, nextcandidate, deadline) shouldBe Left("Daily allowance exhausted")
          case ("invalid-output", AiTaskDispatch.Failed(reason, receipt)) =>
            reason shouldBe "Invalid output JSON"
            receipt.usage shouldBe AiTaskUsage.DailyReservation(None, settled = false)
            competing.reserve(next, nextcandidate, deadline) shouldBe Left("Daily allowance exhausted")
          case other => fail(s"Unexpected program repair outcome $other")
        }
      }}
    }

    "require exact model evidence and consistent shared daily group evidence" in {
      Given("operator allocations with separately verified Sol, Astra and Terra model evidence")
      val base = io.circe.parser.parse(allocation(true, false)).toOption.get
      def _group_(model: String, pool: String): Json = {
        val daily = base.hcursor.downField("daily").focus.get.mapObject(_.add("externalTokens", Json.fromLong(17))
          .add("externalProvenance", Json.fromString("external-fixture")))
        val sizing = base.hcursor.downField("sizing").focus.get.mapObject(_.add("model", Json.fromString(model)))
        base.mapObject(_.add("model", Json.fromString(model)).add("modelPool", Json.fromString(pool))
          .add("daily", daily).add("sizing", sizing).remove("credit"))
      }
      val sol = _group_("gpt-5.6-sol", "openai-daily-group-1")
      val terra = _group_("gpt-5.6-terra", "openai-daily-group-2")
      val astra = _group_("gpt-6-astra", "openai-daily-group-1").mapObject(_.add("inputTokenCeiling", Json.fromLong(1050001))
        .add("maxOutputTokens", Json.fromInt(40)))
      def _with_daily_(group: Json, key: String, value: Json): Json =
        group.mapObject(_.add("daily", group.hcursor.downField("daily").focus.get.mapObject(_.add(key, value))))
      val verifiedastra = _with_daily_(astra, "provenance", Json.fromString("astra-evidence"))
      val values = Vector(sol, terra)
      val verifier = new OpenAiGroupAllocationVerifier {
        def verify(organization: String, project: String, model: String, modelPool: String,
            day: java.time.LocalDate, limitTokens: Long, externalTokens: Long, validFrom: Instant,
            expiresAt: Instant, allocationProvenance: String, externalProvenance: String,
            inputTokenCeiling: Long, maxOutputTokens: Int): Boolean =
          organization == "org-fixture" && project == "proj-fixture" && Set(17L, 19L)(externalTokens) &&
            Set("external-fixture", "external-alternate")(externalProvenance) &&
            (if (model == "gpt-6-astra") allocationProvenance == "astra-evidence" &&
              inputTokenCeiling == 1050001 && maxOutputTokens == 40 else allocationProvenance == "operator-evidence")
      }
      def _parse_(xs: Vector[Json]) = OpenAiLedgerBackedAllowance.parseGroups(Json.fromValues(xs).noSpaces, config, verifier)

      When("the same daily pool is configured with either or both eligible models")
      val legacy = _parse_(values)
      val astraonly = _parse_(Vector(verifiedastra, terra))
      val combined = _parse_(Vector(sol, verifiedastra, terra))

      Then("each model retains its own allocation evidence and sizing limits")
      legacy.map(_.map(_.allocation.model).toSet) shouldBe Some(Set("gpt-5.6-sol", "gpt-5.6-terra"))
      astraonly.map(_.map(_.allocation.model).toSet) shouldBe Some(Set("gpt-6-astra", "gpt-5.6-terra"))
      combined.map(_.map(_.allocation.model).toSet) shouldBe Some(Set("gpt-6-astra", "gpt-5.6-sol", "gpt-5.6-terra"))
      val exact = combined.get.find(_.allocation.model == "gpt-6-astra").get.allocation
      exact.daily.get.window.provenance shouldBe "astra-evidence"
      exact.inputLimit shouldBe 1050001L
      exact.outputLimit shouldBe 40
      exact.sizing.get.model shouldBe "gpt-6-astra"

      When("the shared evidence diverges or the model, pool or authority is ineligible")
      val divergences = Vector("limitTokens" -> Json.fromLong(1166704),
        "day" -> Json.fromString(Instant.now().atZone(ZoneOffset.UTC).toLocalDate.plusDays(1).toString),
        "validFrom" -> Json.fromString(Instant.now().minusSeconds(120).toString),
        "expiresAt" -> Json.fromString(Instant.now().plusSeconds(600).toString),
        "externalTokens" -> Json.fromLong(19), "externalProvenance" -> Json.fromString("external-alternate"))
      val wrongpool = verifiedastra.mapObject(_.add("modelPool", Json.fromString("openai-daily-group-2")))
      val unknown = _group_("gpt-6.2-astra", "openai-daily-group-1")
      val forged = _with_daily_(sol, "externalTokens", Json.fromLong(0))
      val paid = values.head.mapObject(_.add("credit", base.hcursor.downField("credit").focus.get))

      Then("only individually verified and coherent daily groups are accepted")
      divergences.foreach { case (key, value) =>
        val divergent = _with_daily_(verifiedastra, key, value)
        _parse_(Vector(divergent, terra)) shouldBe defined
        _parse_(Vector(sol, divergent, terra)) shouldBe None
      }
      _parse_(Vector(sol, sol, terra)) shouldBe None
      _parse_(Vector(sol, verifiedastra)) shouldBe None
      _parse_(Vector(wrongpool, terra)) shouldBe None
      _parse_(Vector(unknown, terra)) shouldBe None
      _parse_(Vector(astra, terra)) shouldBe None
      _parse_(Vector(forged, terra)) shouldBe None
      _parse_(Vector(paid, terra)) shouldBe None
      OpenAiLedgerBackedAllowance.parseGroups(Json.fromValues(values).noSpaces, config, null) shouldBe None
    }

    "charge a Sol hold to the shared Astra daily allowance until trusted settlement" in fixture { ctx =>
      Given("one shared UTC daily pool with enough allowance for either model invocation")
      val base = OpenAiLedgerBackedAllowance.parse(allocation(true, false), config).get
      val requestsol = request("shared-sol-hold")
      val requestastra = request("shared-astra-run")
      def _bound_(r: AiTaskRequest, model: String): Long =
        OpenAiBoundedRequest.body(r, model, 32).noSpaces.getBytes(java.nio.charset.StandardCharsets.UTF_8).length.toLong + 132L
      val solbound = _bound_(requestsol, "gpt-5.6-sol")
      val astrabound = 150L
      val cutoff = math.max(solbound, astrabound) + 2L
      val gross = (cutoff * 100L + 89L) / 90L
      val daily = base.daily.map(_.copy(limit = gross))
      val groups = Vector("gpt-5.6-sol", "gpt-6-astra").map { model =>
        val selected = base.copy(model = model, modelPool = "openai-daily-group-1", daily = daily, credit = None,
          sizing = if (model == "gpt-6-astra") None else base.sizing.map(_.copy(model = model, overheadTokens = 100)))
        OpenAiLedgerBackedAllowance.Group(selected, 0L, "external-fixture")
      }
      var verifyastra = false
      val verifier = new OpenAiGroupAllocationVerifier {
        def verify(organization: String, project: String, model: String, modelPool: String,
            day: java.time.LocalDate, limitTokens: Long, externalTokens: Long, validFrom: Instant,
            expiresAt: Instant, allocationProvenance: String, externalProvenance: String,
            inputTokenCeiling: Long, maxOutputTokens: Int): Boolean = model == "gpt-5.6-sol" || verifyastra
      }
      val sizeverifier = new OpenAiRequestSizingVerifier {
        def verify(endpoint: String, model: String, format: String, tokensPerByte: Long,
            overheadTokens: Long, provenance: String): Boolean = model == "gpt-5.6-sol" &&
          tokensPerByte == 1 && overheadTokens == 100 && provenance == "synthetic-fixture-only"
      }
      var counted = Vector.empty[Json]
      val counter = _post_fixture { body =>
        counted :+= body
        _count_response(astrabound - 32L)
      }
      def _authority_(r: AiTaskRequest, model: String): OpenAiLedgerBackedAllowance = {
        val member = OpenAiLedgerBackedAllowance.routeMembers(groups, r, ctx, verifier).find(_.group.allocation.model == model).get
        new OpenAiLedgerBackedAllowance(config.copy(model = model), member.group.allocation, ctx, 10, Some(sizeverifier),
          Some(member), Option.when(model == "gpt-6-astra")(counter))
      }
      val sol = _authority_(requestsol, "gpt-5.6-sol")
      val astra = _authority_(requestastra, "gpt-6-astra")

      When("Astra has no current model-specific verification despite Sol's matching pool grant")
      val unverified = astra.reserve(requestastra, astra.assess(requestastra, deadline).get, deadline)

      Then("the shared pool does not authorize Astra")
      unverified shouldBe Left("Daily reservation unavailable")
      counted shouldBe empty

      When("Astra has its own verified grant but Sol's reservation is outstanding")
      verifyastra = true
      val held = sol.reserveInvocation(requestsol, sol.assess(requestsol, deadline).get, deadline).toOption.get
      val exhausted = astra.reserve(requestastra, astra.assess(requestastra, deadline).get, deadline)

      Then("the hold leaves too little known quota for Astra")
      exhausted shouldBe Left("Daily allowance exhausted")
      counted shouldBe Vector(OpenAiBoundedRequest.responsesInput(requestastra, "gpt-6-astra"))

      When("the ledger settles the actual Sol use")
      val settled = held.settle.get.apply(1L, 1L, "shared-sol-response")
      val later = request("shared-astra-new")
      val laterastra = _authority_(later, "gpt-6-astra")

      Then("a distinct Astra request can reserve the remaining quota")
      settled shouldBe Right(())
      laterastra.reserve(later, laterastra.assess(later, deadline).get, deadline).map(_.reservationBasis) shouldBe
        Right(Some("verified-daily-reservation"))
    }

    "dispatch the exact counted Responses input after reserving its count plus the enforced output limit" in fixture { ctx =>
      Given("an Astra review with headroom for exactly its counted input and output cap")
      val review = request("responses-review").copy(kind = "independent-review")
      review.input._work_routing = Some(_deep_review_plan)
      val next = request("after-responses-review")
      var counted = Vector.empty[Json]
      val counter = _post_fixture { body =>
        counted :+= body
        _count_response(100L)
      }
      val smallcounter = _post_fixture(_ => _count_response(1L))
      val authority = _astra_authority(ctx, review, 132L, 100L, Some(counter))
      val candidate = authority.assess(review, deadline).get
      counted shouldBe empty
      var generated = Vector.empty[Json]
      var during = Option.empty[Either[String, AiTaskAllowance]]
      val transport = _post_fixture { body =>
        generated :+= body
        val competing = _astra_authority(ctx, next, 132L, 100L, Some(smallcounter))
        during = Some(competing.reserve(next, competing.assess(next, deadline).get, deadline))
        _astra_response(96L)
      }

      When("the qualified counter and generation return typed provider results")
      val result = new OpenAiBoundedTaskInvoker(authority, transport, 4096).invoke(review, candidate)

      Then("only one count occurs and the exact reserved body adds only enforced generation options")
      counted should have size 1
      generated should have size 1
      val input = counted.head
      input.hcursor.get[String]("model").toOption shouldBe Some("gpt-6-astra")
      input.hcursor.downField("reasoning").get[String]("effort") shouldBe Right("medium")
      input.hcursor.get[String]("truncation").toOption shouldBe Some("disabled")
      input.hcursor.get[Vector[Json]]("input").toOption shouldBe Some(Vector(Json.obj(
        "role" -> Json.fromString("user"),
        "content" -> Json.fromString(s"${review.input.content}\n\nReturn only JSON matching this schema:\n${review.outputSchema}"))))
      generated.head shouldBe input.mapObject(_.add("max_output_tokens", Json.fromInt(32)).add("store", Json.False)
        .add("stream", Json.False).add("service_tier", Json.fromString("default")))
      during shouldBe Some(Left("Daily allowance exhausted"))
      result match {
        case AiTaskDispatch.Completed(_, receipt) =>
          receipt.usage shouldBe AiTaskUsage.Measured(98L, None)
          receipt.reservationBasis shouldBe Some("verified-daily-reservation")
        case other => fail(s"Expected settled Responses completion, got $other")
      }
      val later = request("after-responses-settlement")
      val after = _astra_authority(ctx, later, 132L, 100L, Some(smallcounter))
      after.reserve(later, after.assess(later, deadline).get, deadline).isRight shouldBe true
    }

    "keep deep thinking off the monthly route when the allocation contract cannot qualify Astra" in {
      Given("matching monthly connection credentials and a candidate Astra allocation")
      val matched = config.copy(model = "gpt-6-astra", organization = Some("org-fixture"), project = Some("proj-fixture"))
      val raw = allocation(false, false).replace(config.model, matched.model)
      When("the production monthly parser checks both daily pool identities")
      Vector(raw, raw.replace("openai-daily-group-2", "openai-daily-group-1")).foreach { declaration =>
        OpenAiLedgerBackedAllowance.parseComplimentaryCredit(declaration, matched) shouldBe None
      }
      Then("a permitted monthly model does not substitute for Astra in deep thinking")
      _deep_review_plan.allowsOpenAi(AiTaskAllowanceMode.VerifiedComplimentaryMonthly, "gpt-5.6-terra") shouldBe false
    }

    "decline Astra generation when exact sizing or daily admission cannot be verified" in fixture { ctx =>
      Given("a bounded Astra review and a qualified generation transport")
      var generated = 0
      val generation = _post_fixture { _ =>
        generated += 1
        _astra_response(96L)
      }
      val review = request("responses-rejection")
      _astra_authority(ctx, review, 132L, 100L, None).assess(review, deadline) shouldBe None

      When("the counter is uncertain, untyped, zero, or over the input cap, or the daily total is one token short")
      val cases = Vector(
        (Left("uncertain transport"), 132L, "Verified request sizing unavailable"),
        (Right((403, None, "")), 132L, "Verified request sizing unavailable"),
        (Right((200, None, """{"object":"response.input_tokens","input_tokens":"100"}""")), 132L,
          "Verified request sizing unavailable"),
        (_count_response(0L), 132L, "Verified request sizing unavailable"),
        (_count_response(101L), 132L, "Verified request sizing unavailable"),
        (_count_response(100L), 131L, "Daily allowance exhausted")
      )
      val results = cases.zipWithIndex.map { case ((response, cutoff, reason), i) =>
        val selected = review.copy(id = s"${review.id}-$i")
        val authority = _astra_authority(ctx, selected, cutoff, 100L, Some(_post_fixture(_ => response)))
        val result = new OpenAiBoundedTaskInvoker(authority, generation, 4096)
          .invoke(selected, authority.assess(selected, deadline).get)
        result -> reason
      }

      Then("every outcome is a pre-dispatch refusal")
      results.foreach { case (result, expected) => result match {
        case AiTaskDispatch.Declined(reason, _) => reason shouldBe expected
        case other => fail(s"Expected pre-dispatch refusal, got $other")
      }}
      generated shouldBe 0
    }

    "distinguish a completed input count from uncertain counting before generation" in fixture { ctx =>
      Given("a WorkOrder whose counted input and maximum output exceed the remaining daily balance")
      var generated = 0
      val generation = _post_fixture { _ =>
        generated += 1
        _astra_response(96L)
      }
      val counters = Vector(_post_fixture(_ => _count_response(100L)), _post_fixture(_ => Left("uncertain transport")))
      When("the provider returns a count or an unconfirmed count attempt")
      val outcomes = counters.zipWithIndex.map { case (counter, i) =>
        val review = request(s"work-order-count-$i")
        val window = AiTaskDeadline.after(System.nanoTime(), 5000L)
        window.enableWorkOrderRouting()
        window.requireDailyReservation()
        window.selectGroup(AiTaskGroupEvidence("openai-daily-group-1", "fixture", "fixture", 0L))
        val authority = _astra_authority(ctx, review, 131L, 100L, Some(counter))
        val result = new OpenAiBoundedTaskInvoker(authority, generation, 4096, Some(window))
          .dispatchAfterPreflight(review, authority.assess(review, window.endNanos).get, window)
        (result, window.inputCountObservation)
      }
      Then("only the completed count permits fallback and generation is never invoked")
      outcomes.head._1 match {
        case AiTaskDispatch.Declined(reason, _) => reason shouldBe "Daily allowance exhausted"
        case other => fail(s"Expected confirmed pre-generation refusal, got $other")
      }
      outcomes.head._2 shouldBe Some(AiInputCountObservation.Counted(100L))
      outcomes.last._1 shouldBe a[AiTaskDispatch.Uncertain]
      outcomes.last._2 shouldBe Some(AiInputCountObservation.Uncertain)
      generated shouldBe 0
    }

    "settle an incomplete Astra response while failing the structured review" in fixture { ctx =>
      Given("an Astra review holding all available tokens for input and maximum output")
      val review = request("incomplete-responses-review")
      val counter = _post_fixture(_ => _count_response(100L))
      val authority = _astra_authority(ctx, review, 132L, 100L, Some(counter))
      val transport = _post_fixture(_ => Right((200, Some("incomplete-http-id"), """{
        "object":"response","id":"astra-incomplete-response","model":"gpt-6-astra","status":"incomplete",
        "usage":{"input_tokens":96,"output_tokens":2,"total_tokens":98},
        "output":[{"type":"reasoning","summary":[]}]
      }""")))

      When("the provider ends generation without complete review content and reports coherent usage")
      val result = new OpenAiBoundedTaskInvoker(authority, transport, 4096)
        .invoke(review, authority.assess(review, deadline).get)

      Then("the review fails with measured usage and the settled remainder becomes available")
      result match {
        case AiTaskDispatch.Failed(reason, receipt) =>
          reason shouldBe "Provider did not complete the structured output"
          receipt.usage shouldBe AiTaskUsage.Measured(98L, None)
          receipt.reservationBasis shouldBe Some("verified-daily-reservation")
        case other => fail(s"Expected a settled but incomplete Responses failure, got $other")
      }
      val next = request("after-incomplete-responses-review")
      val competing = _astra_authority(ctx, next, 132L, 100L, Some(_post_fixture(_ => _count_response(1L))))
      competing.reserve(next, competing.assess(next, deadline).get, deadline).isRight shouldBe true
    }

    "retain an Astra hold when the response cannot be settled" in {
      val response = _astra_response(96L).toOption.get._3
      val bodies = Vector(_astra_response(101L).toOption.get._3, "{",
        response.replace("\"model\":\"gpt-6-astra\",", ""), response.replace("gpt-6-astra", "different-model"))
      bodies.foreach { body => fixture { ctx =>
        Given("an Astra review funded by the exact count and output cap")
        val review = request("unsettled-responses-review")
        val counter = _post_fixture(_ => _count_response(100L))
        val authority = _astra_authority(ctx, review, 132L, 100L, Some(counter))

        When("a successful HTTP exchange lacks a settling usage observation for the exact model")
        val transport = _post_fixture(_ => Right((200, Some("unsettled-http-id"), body)))
        val result = new OpenAiBoundedTaskInvoker(authority, transport, 4096)
          .invoke(review, authority.assess(review, deadline).get)

        Then("the completion is uncertain and even a small distinct request stays unfunded")
        result shouldBe a[AiTaskDispatch.Uncertain]
        val next = request("after-unsettled-responses-review")
        val competing = _astra_authority(ctx, next, 132L, 100L, Some(_post_fixture(_ => _count_response(1L))))
        competing.reserve(next, competing.assess(next, deadline).get, deadline) shouldBe Left("Daily allowance exhausted")
      }}
    }

    "settle a trusted response before rejecting its application output" in fixture { ctx =>
      val base = io.circe.parser.parse(allocation(true, false)).toOption.get
      val sizing = base.hcursor.downField("sizing").focus.get.mapObject(_.add("overheadTokens", Json.fromLong(100)))
      val first = request("application-rejected")
      val second = request("after-rejection")
      def total(r: AiTaskRequest): Long =
        OpenAiBoundedRequest.body(r, config.model, 32).noSpaces.getBytes(java.nio.charset.StandardCharsets.UTF_8).length.toLong + 132L
      val cutoff = total(second) + 2L
      val gross = (cutoff * 100L + 89L) / 90L
      val actualCutoff = gross * 90L / 100L
      actualCutoff shouldBe cutoff
      total(first) should be <= actualCutoff
      (total(first) + total(second)) should be > actualCutoff
      val daily = base.hcursor.downField("daily").focus.get.mapObject(_.add("limitTokens", Json.fromLong(gross)))
      val json = base.mapObject(_.add("sizing", sizing).add("daily", daily).remove("credit"))
      val authority = OpenAiLedgerBackedAllowance.create(config,
        OpenAiLedgerBackedAllowance.parse(json.noSpaces, config).get, ctx, sizingVerifier = Some(fixtureVerifier))
      val post = new AiTaskManagedPost {
        override def isQualified = true
        def post(body: Json, timeoutMillis: Long, maxResponseBytes: Int) = Right((200, Some("http-id"),
          s"""{"id":"response-1","model":"${config.model}","usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2},"choices":[{"finish_reason":"stop","message":{"content":"not-json"}}]}"""))
      }
      val result = new OpenAiBoundedTaskInvoker(authority, post, 4096).invoke(first, authority.assess(first, deadline).get)
      result match {
        case AiTaskDispatch.Failed(reason, receipt) =>
          reason shouldBe "Invalid output JSON"
          receipt.usage shouldBe AiTaskUsage.Measured(2L, None)
        case other => fail(s"Expected invalid output JSON failure, got $other")
      }
      authority.reserve(second, authority.assess(second, deadline).get, deadline).isRight shouldBe true
    }

    "retain reservations when dispatch or provider usage is uncertain or mismatched" in {
      Vector("missing", "mismatch", "uncertain").foreach { scenario => fixture { ctx =>
        val base = io.circe.parser.parse(allocation(true, false)).toOption.get
        val sizing = base.hcursor.downField("sizing").focus.get.mapObject(_.add("overheadTokens", Json.fromLong(100)))
        val first = request("uncertain-first")
        val second = request("uncertain-next-")
        def total(r: AiTaskRequest): Long =
          OpenAiBoundedRequest.body(r, config.model, 32).noSpaces.getBytes(java.nio.charset.StandardCharsets.UTF_8).length.toLong + 132L
        val gross = (total(first) * 100L + 89L) / 90L
        val daily = base.hcursor.downField("daily").focus.get.mapObject(_.add("limitTokens", Json.fromLong(gross)))
        val json = base.mapObject(_.add("sizing", sizing).add("daily", daily).remove("credit"))
        val authority = OpenAiLedgerBackedAllowance.create(config,
          OpenAiLedgerBackedAllowance.parse(json.noSpaces, config).get, ctx, sizingVerifier = Some(fixtureVerifier))
        val post = new AiTaskManagedPost {
          override def isQualified = true
          def post(body: Json, timeoutMillis: Long, maxResponseBytes: Int) = {
            if (scenario == "uncertain") Left("unknown dispatch")
            else {
              val model = if (scenario == "mismatch") "other-model" else config.model
              val usage = if (scenario == "mismatch") ",\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}" else ""
              Right((200, Some("http-id"), s"""{"id":"response","model":"$model"$usage,"choices":[]}"""))
            }
          }
        }
        new OpenAiBoundedTaskInvoker(authority, post, 4096).invoke(first, authority.assess(first, deadline).get)
        authority.reserve(second, authority.assess(second, deadline).get, deadline).isLeft shouldBe true
      }}
    }

    "retain the reservation when a valid response arrives after deadline closure" in {
      Vector((true, false), (false, false), (true, true)).foreach { case (expire, phaseAccounting) => fixture { ctx =>
      val base = io.circe.parser.parse(allocation(true, false)).toOption.get
      val sizing = base.hcursor.downField("sizing").focus.get.mapObject(_.add("overheadTokens", Json.fromLong(100)))
      val first = request("deadline-first")
      val second = request("deadline-next-")
      def total(r: AiTaskRequest): Long =
        OpenAiBoundedRequest.body(r, config.model, 32).noSpaces.getBytes(java.nio.charset.StandardCharsets.UTF_8).length.toLong + 132L
      val cutoff = total(second) + 2L
      val gross = (cutoff * 100L + 89L) / 90L
      (gross * 90L / 100L) shouldBe cutoff
      total(first) should be <= cutoff
      (total(first) + total(second)) should be > cutoff
      val daily = base.hcursor.downField("daily").focus.get.mapObject(_.add("limitTokens", Json.fromLong(gross)))
      val json = base.mapObject(_.add("sizing", sizing).add("daily", daily).remove("credit"))
      val authority = OpenAiLedgerBackedAllowance.create(config,
        OpenAiLedgerBackedAllowance.parse(json.noSpaces, config).get, ctx, sizingVerifier = Some(fixtureVerifier))
      val entered = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      val post = new AiTaskManagedPost {
        override def isQualified = true
        def post(body: Json, timeoutMillis: Long, maxResponseBytes: Int) = {
          entered.countDown()
          release.await()
          Right((200, Some("http-id"),
            s"""{"id":"late-response","model":"${config.model}","usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2},"choices":[{"finish_reason":"stop","message":{"content":"{}"}}]}"""))
        }
      }
      val clock = new AtomicLong(System.nanoTime())
      val taskDeadline = AiTaskDeadline.after(clock.get(), 10000L, () => clock.get())
      if (phaseAccounting) taskDeadline.allowPhaseLateAccounting()
      val invoker = new OpenAiBoundedTaskInvoker(authority, post, 4096)
      val candidate = authority.assess(first, deadline).get
      val result = new java.util.concurrent.atomic.AtomicReference[AiTaskDispatch]()
      val worker = new Thread(() => result.set(invoker.dispatchAfterPreflight(first, candidate, taskDeadline)))
      worker.start()
      try {
        entered.await(10, TimeUnit.SECONDS) shouldBe true
        if (expire) clock.addAndGet(TimeUnit.SECONDS.toNanos(11))
        val closed = taskDeadline.close()
        closed.nonEmpty shouldBe true
        closed.get.usage shouldBe AiTaskUsage.Unknown
      } finally {
        release.countDown()
        worker.join(10000)
      }
      worker.isAlive shouldBe false
      if (expire) result.get().isInstanceOf[AiTaskDispatch.Uncertain] shouldBe true
      val nextReservation = authority.reserve(second, authority.assess(second, deadline).get, deadline)
      if (phaseAccounting) nextReservation.isRight shouldBe true else nextReservation.isLeft shouldBe true
      }}
    }

    "settle a verified monthly reservation from a late trusted response without adopting it" in fixture { ctx =>
      val matched = config.copy(organization = Some("org-fixture"), project = Some("proj-fixture"))
      val base = io.circe.parser.parse(allocation(false, false)).toOption.get
      val credit = base.hcursor.downField("credit").focus.get.mapObject(_.add("limitMicros", Json.fromLong(10501152L)))
      val grant = OpenAiLedgerBackedAllowance.parseComplimentaryCredit(base.mapObject(_.add("credit", credit)).noSpaces, matched).get
      val verifier = new OpenAiCreditGrantVerifier {
        def verify(g: OpenAiCreditGrant): Boolean = g.allocationId == "credit-fixture" &&
          g.request.scope.organization == "org-fixture" && g.allocationProvenance == "operator-evidence"
      }
      val authority = OpenAiLedgerBackedAllowance.create(matched, grant, ctx,
        sizingVerifier = Some(fixtureVerifier), creditEvidenceVerifier = Some(verifier)) match {
        case concrete: OpenAiLedgerBackedAllowance => concrete
        case other => fail("Expected ledger-backed allowance, got: " + other)
      }
      val first = request("monthly-late-original").copy(allowanceMode = AiTaskAllowanceMode.VerifiedComplimentaryMonthly)
      val second = first.copy(id = "monthly-late-next")
      val entered = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      val post = new AiTaskManagedPost {
        override def isQualified = true
        def post(body: Json, timeoutMillis: Long, maxResponseBytes: Int) = {
          entered.countDown()
          release.await()
          Right((200, Some("monthly-http-id"),
            s"""{"id":"monthly-late-response","model":"${matched.model}","usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2},"choices":[{"finish_reason":"stop","message":{"content":"{}"}}]}"""))
        }
      }
      val clock = new AtomicLong(System.nanoTime())
      val limit = AiTaskDeadline.after(clock.get(), 10000L, () => clock.get())
      limit.allowPhaseLateAccounting()
      val invoker = new OpenAiBoundedTaskInvoker(authority, post, 4096)
      val candidate = authority.assess(first, deadline).get
      val result = new java.util.concurrent.atomic.AtomicReference[AiTaskDispatch]()
      val worker = new Thread(() => result.set(invoker.dispatchAfterPreflight(first, candidate, limit)))
      worker.start()
      try {
        entered.await(10, TimeUnit.SECONDS) shouldBe true
        clock.addAndGet(TimeUnit.SECONDS.toNanos(11))
        val closed = limit.close().get
        closed.reservationBasis shouldBe Some("verified-promotional-credit-reservation")
        closed.usage shouldBe AiTaskUsage.Unknown
      } finally {
        release.countDown()
        worker.join(10000)
      }
      worker.isAlive shouldBe false
      result.get() match {
        case AiTaskDispatch.Uncertain(_, receipt) =>
          receipt.providerRequestId shouldBe Some("monthly-http-id")
          receipt.usage shouldBe AiTaskUsage.Measured(2, None)
        case other => fail("Late output must remain uncertain: " + other)
      }
      authority.reserve(first, candidate, deadline).isLeft shouldBe true
      val secondGrant = authority.reserveInvocation(second, authority.assess(second, deadline).get, deadline).toOption.get
      secondGrant.allowance.reservationBasis shouldBe Some("verified-promotional-credit-reservation")
      val settle = secondGrant.settle.get
      settle(1, 1, "monthly-late-response").isLeft shouldBe true
      settle(1, 1, "second-response").isRight shouldBe true
      settle(1, 1, "second-response").isRight shouldBe true
      settle(2, 1, "second-response").isLeft shouldBe true
      val third = first.copy(id = "monthly-late-after-settlement")
      authority.reserve(third, authority.assess(third, deadline).get, deadline).isLeft shouldBe true
    }

    "route daily exhaustion through a real verified monthly reservation and then caller" in fixture { ctx =>
      given ExecutionContext = ctx
      val matched = config.copy(organization = Some("org-fixture"), project = Some("proj-fixture"))
      val grant = OpenAiLedgerBackedAllowance.parseComplimentaryCredit(allocation(false, false), matched).get
      val verifier = new OpenAiCreditGrantVerifier {
        def verify(g: OpenAiCreditGrant): Boolean = g.allocationId == "credit-fixture" &&
          g.request.scope.organization == "org-fixture" && g.allocationProvenance == "operator-evidence"
      }
      val authority = OpenAiLedgerBackedAllowance.create(matched, grant, ctx,
        sizingVerifier = Some(fixtureVerifier), creditEvidenceVerifier = Some(verifier))
      var posts = 0
      val post = new AiTaskManagedPost {
        override def isQualified = true
        def post(body: Json, timeoutMillis: Long, maxResponseBytes: Int) = {
          posts += 1
          Right((200, Some("monthly-route-http"),
            s"""{"id":"monthly-route-response","model":"${matched.model}","usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2},"choices":[{"finish_reason":"stop","message":{"content":"{}"}}]}"""))
        }
      }
      val monthly = new AiBoundedRecordBinding {
        val limits = AiBoundedRecordLimits(3000, 0, 1024)
        override private[ai] def enforcesComplimentaryMonthlyReservation = true
        def prepare(r: AiTaskRequest, d: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] =
          Consequence.success(authority.assess(r, d.endNanos).toVector -> new OpenAiBoundedTaskInvoker(authority, post, 4096))
      }
      val daily = new AiBoundedRecordBinding {
        val limits = AiBoundedRecordLimits(3000, 0, 1024)
        def prepare(r: AiTaskRequest, d: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] =
          Consequence.operationIllegal("fixture.daily", "daily exhausted")
      }
      val entry = new AiBoundedRecordBinding {
        val limits = AiBoundedRecordLimits(3000, 0, 1024)
        override private[ai] def genericRoutes = Some(Vector(
          AiGenericRoute(AiGenericRouteKind.VerifiedDaily, daily, "openai", 500),
          AiGenericRoute(AiGenericRouteKind.VerifiedComplimentaryMonthly, monthly, "openai", 2000)))
        def prepare(r: AiTaskRequest, d: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = throw new IllegalStateException("unused")
      }
      val encoder = new AiGenericTaskEncoder {
        def encode(r: AiGenericTaskRequest): Consequence[AiTaskPackage] =
          Consequence.success(AiTaskPackage("reference", "fixture", "hello"))
      }
      def task(id: String) = AiGenericTaskRequest(id, "work", "result", AiGenericContextAccess.SuppliedContent,
        "standard", "{}", Set("structured-record"), Set.empty, 3000, 0, 1024, 100,
        None, Some("caller"), None, true, Some("review"))
      val first = AiTaskRunner.runGeneric(task("real-monthly-first"), encoder, Some(entry))
      first.routeAttempts.map(_.outcome) shouldBe Vector("declined", "completed")
      first.routeAttempts.last.receipt.get.reservationBasis shouldBe Some("verified-promotional-credit-reservation")
      first.decision.isInstanceOf[AiGenericTaskDecision.ApiResult] shouldBe true
      posts shouldBe 1
      val exhausted = AiTaskRunner.runGeneric(task("real-monthly-second"), encoder, Some(entry))
      exhausted.routeAttempts.map(_.outcome) shouldBe Vector("declined", "declined")
      exhausted.routeAttempts.last.reason.get should not be empty
      exhausted.decision.isInstanceOf[AiGenericTaskDecision.CallerAfterApi] shouldBe true
      posts shouldBe 1
    }

    "require explicit model and format scoped sizing and separate caps" in fixture { ctx =>
      val base = io.circe.parser.parse(allocation(true, false)).toOption.get
      def auth(j: Json) = OpenAiLedgerBackedAllowance.parse(j.noSpaces, config)
        .map(OpenAiLedgerBackedAllowance.create(config, _, ctx, sizingVerifier = Some(fixtureVerifier)))
      val r = request("missing-sizing")
      val unverified = OpenAiLedgerBackedAllowance.create(config,
        OpenAiLedgerBackedAllowance.parse(base.noSpaces, config).get, ctx)
      unverified.assess(r, deadline) shouldBe None
      val forged = base.mapObject(_.add("sizing", base.hcursor.downField("sizing").focus.get
        .mapObject(_.add("provenance", Json.fromString("forged")))))
      auth(forged).get.assess(r, deadline) shouldBe None
      auth(base.mapObject(_.remove("sizing"))).get.assess(r, deadline) shouldBe None
      auth(base.mapObject(_.remove("reviewMaxOutputTokens").remove("repairMaxOutputTokens"))).get
        .assess(r, deadline) shouldBe None
      val sizing = base.hcursor.downField("sizing").focus.get
      auth(base.mapObject(_.add("sizing", sizing.mapObject(_.add("model", Json.fromString("unknown")))))) shouldBe None
      auth(base.mapObject(_.add("sizing", sizing.mapObject(_.add("format", Json.fromString("unknown")))))) shouldBe None
      auth(base.mapObject(_.remove("repairMaxOutputTokens"))) shouldBe None
      val oversized = sizing.mapObject(_.add("tokensPerByte", Json.fromLong(Long.MaxValue)))
      auth(base.mapObject(_.add("sizing", oversized))).get.assess(r, deadline) shouldBe None
    }

    "reserve small separately bounded requests and bind the repair cap to the dispatched body" in fixture { ctx =>
      val base = io.circe.parser.parse(allocation(true, false)).toOption.get
      val sizing = base.hcursor.downField("sizing").focus.get.mapObject(_.add("overheadTokens", Json.fromLong(100)))
      val small = base.mapObject(_.add("sizing", sizing))
      val authority = OpenAiLedgerBackedAllowance.create(config,
        OpenAiLedgerBackedAllowance.parse(small.noSpaces, config).get, ctx, sizingVerifier = Some(fixtureVerifier))
      val review = request("small-review")
      val repair = request("small-repair").copy(kind = "compiler-repair")
      authority.reserve(review, authority.assess(review, deadline).get, deadline).toOption.get.maxOutputTokens shouldBe 32
      var posted = Vector.empty[Json]
      val post = new AiTaskManagedPost {
        override def isQualified = true
        def post(body: Json, timeoutMillis: Long, maxResponseBytes: Int) = {
          posted :+= body
          Left("synthetic uncertain result")
        }
      }
      val invoker = new OpenAiBoundedTaskInvoker(authority, post, 4096)
      invoker.invoke(repair, authority.assess(repair, deadline).get).isInstanceOf[AiTaskDispatch.Uncertain] shouldBe true
      posted shouldBe Vector(OpenAiBoundedRequest.body(repair, config.model, 24))
      invoker.invoke(repair, authority.assess(repair, deadline).get).isInstanceOf[AiTaskDispatch.Uncertain] shouldBe true
      posted.size shouldBe 1
    }

    "reserve exact request sized totals at the margin adjusted boundary" in fixture { ctx =>
      val base = io.circe.parser.parse(allocation(true, false)).toOption.get
      val sizing = base.hcursor.downField("sizing").focus.get.mapObject(_.add("overheadTokens", Json.fromLong(100)))
      val requests = Vector(request("sized-1"), request("sized-2").copy(
        input = AiTaskPackage("reference", "fixture", "a longer second prompt")))
      def total(r: AiTaskRequest): Long =
        OpenAiBoundedRequest.body(r, config.model, 32).noSpaces.getBytes(java.nio.charset.StandardCharsets.UTF_8).length.toLong + 100L + 32L
      val sum = requests.map(total).sum
      // Choose a gross limit whose 90% cutoff equals the exact two reservations.
      val gross = (sum * 100L + 89L) / 90L
      val cutoff = gross * 90L / 100L
      val daily = base.hcursor.downField("daily").focus.get.mapObject(_.add("limitTokens", Json.fromLong(gross)))
      val json = base.mapObject(_.add("sizing", sizing).add("daily", daily).remove("credit"))
      val authority = OpenAiLedgerBackedAllowance.create(config,
        OpenAiLedgerBackedAllowance.parse(json.noSpaces, config).get, ctx, sizingVerifier = Some(fixtureVerifier))
      def reserve(r: AiTaskRequest) = authority.reserve(r, authority.assess(r, deadline).get, deadline)
      cutoff shouldBe sum
      requests.foreach(r => reserve(r).toOption.get.reservationBasis shouldBe Some("verified-daily-reservation"))
      reserve(requests.head).isLeft shouldBe true
      reserve(request("sized-3")).isLeft shouldBe true
    }

    "reject the second distinct reservation when the daily cutoff is one token lower" in fixture { ctx =>
      val base = io.circe.parser.parse(allocation(true, false)).toOption.get
      val sizing = base.hcursor.downField("sizing").focus.get.mapObject(_.add("overheadTokens", Json.fromLong(100)))
      val requests = Vector(request("sized-1"), request("sized-2").copy(
        input = AiTaskPackage("reference", "fixture", "a longer second prompt")))
      def total(r: AiTaskRequest): Long =
        OpenAiBoundedRequest.body(r, config.model, 32).noSpaces.getBytes(java.nio.charset.StandardCharsets.UTF_8).length.toLong + 100L + 32L
      val cutoff = requests.map(total).sum - 1L
      val gross = (cutoff * 100L + 89L) / 90L
      val daily = base.hcursor.downField("daily").focus.get.mapObject(_.add("limitTokens", Json.fromLong(gross)))
      val json = base.mapObject(_.add("sizing", sizing).add("daily", daily).remove("credit"))
      val authority = OpenAiLedgerBackedAllowance.create(config,
        OpenAiLedgerBackedAllowance.parse(json.noSpaces, config).get, ctx, sizingVerifier = Some(fixtureVerifier))
      def reserve(r: AiTaskRequest) = authority.reserve(r, authority.assess(r, deadline).get, deadline)
      gross * 90L / 100L shouldBe cutoff
      total(requests(0)) should not be total(requests(1))
      reserve(requests(0)).toOption.get.reservationBasis shouldBe Some("verified-daily-reservation")
      reserve(requests(1)).isLeft shouldBe true
    }

    "resolve the daily margin with a default and reject invalid explicit values" in {
      OpenAiLedgerBackedAllowance.dailyMarginPercent(None) shouldBe Some(10)
      Vector("1", "99").map(x => OpenAiLedgerBackedAllowance.dailyMarginPercent(Some(x))) shouldBe Vector(Some(1), Some(99))
      Vector("", "0", "100", "-1", "10.0", " 10 ", "invalid", "999999999999999999999")
        .foreach(x => OpenAiLedgerBackedAllowance.dailyMarginPercent(Some(x)) shouldBe None)
    }

    "retain same-day claims and gross ledger while changing the daily margin" in fixture { ctx =>
      val json = io.circe.parser.parse(allocation(true, false)).toOption.get
      val d = json.hcursor.downField("daily").focus.get.mapObject(_.add("limitTokens", Json.fromLong(2333405)))
      val evidence = OpenAiLedgerBackedAllowance.parse(json.mapObject(_.add("daily", d)).noSpaces, config).get
      def authority(margin: Int) = OpenAiLedgerBackedAllowance.create(config, evidence, ctx, margin, Some(fixtureVerifier))
      def reserve(a: OpenAiTaskAllowanceAuthority, id: String) = {
        val r = request(id)
        a.reserve(r, a.assess(r, deadline).get, deadline)
      }
      val initial = authority(10)
      reserve(initial, "margin-first").toOption.get.reservationBasis shouldBe Some("verified-daily-reservation")
      val tighter = authority(50)
      reserve(tighter, "margin-first").isLeft shouldBe true
      reserve(tighter, "margin-second").toOption.get.reservationBasis shouldBe Some("verified-promotional-credit-reservation")
      val relaxed = authority(1)
      reserve(relaxed, "margin-second").isLeft shouldBe true
      reserve(relaxed, "margin-third").toOption.get.reservationBasis shouldBe Some("verified-daily-reservation")
      reserve(initial, "margin-fourth").isLeft shouldBe true
    }

    "reject missing daily evidence and mismatched origin or model before dispatch" in {
      OpenAiLedgerBackedAllowance.parse(allocation(false, false), config) shouldBe None
      OpenAiLedgerBackedAllowance.parse(allocation(true, false), config.copy(model = "other")) shouldBe None
      OpenAiLedgerBackedAllowance.parse(allocation(true, false), config.copy(endpoint = URI.create("https://example.com"))) shouldBe None
    }

    "reject unsupported groups, bounds and incomplete quotes" in {
      val valid = io.circe.parser.parse(allocation(true, false)).toOption.get
      def changed(key: String, value: Json) = valid.mapObject(_.add(key, value)).noSpaces
      OpenAiLedgerBackedAllowance.parse(changed("modelPool", Json.fromString("other")), config) shouldBe None
      OpenAiLedgerBackedAllowance.parse(changed("inputTokenCeiling", Json.fromLong(1049999)), config) shouldBe None
      OpenAiLedgerBackedAllowance.parse(changed("inputTokenCeiling", Json.fromLong(1050001)), config) shouldBe None
      OpenAiLedgerBackedAllowance.parse(changed("maxOutputTokens", Json.fromInt(128001)), config) shouldBe None
      OpenAiLedgerBackedAllowance.parse(changed("maxOutputTokens", Json.fromInt(0)), config) shouldBe None
      OpenAiLedgerBackedAllowance.parse(changed("fullCostMicros", Json.fromLong(5250575)), config) shouldBe None
      val daily = valid.hcursor.downField("daily").focus.get.mapObject(_.add("limitTokens", Json.fromLong(10000001)))
      OpenAiLedgerBackedAllowance.parse(changed("daily", daily), config) shouldBe None
    }

    "share daily and credit limits and claims across projects" in fixture { ctx =>
      val firstJson = io.circe.parser.parse(allocation(true, false)).toOption.get
      val secondJson = firstJson.mapObject(_.add("project", Json.fromString("proj-second")))
      def authority(j: Json) = OpenAiLedgerBackedAllowance.create(config,
        OpenAiLedgerBackedAllowance.parse(j.noSpaces, config).get, ctx, sizingVerifier = Some(fixtureVerifier))
      val first = authority(firstJson)
      val second = authority(secondJson)
      first.connection.project shouldBe Some("proj-fixture")
      second.connection.project shouldBe Some("proj-second")
      def reserve(a: OpenAiTaskAllowanceAuthority, id: String) = {
        val r = request(id)
        a.reserve(r, a.assess(r, deadline).get, deadline)
      }
      reserve(first, "org-first").toOption.get.reservationBasis shouldBe Some("verified-daily-reservation")
      reserve(second, "org-first").isLeft shouldBe true
      reserve(second, "org-second").toOption.get.reservationBasis shouldBe Some("verified-promotional-credit-reservation")
      reserve(first, "org-third").isLeft shouldBe true
    }

    "reserve daily and credit independently in the actual shared entity store" in fixture { ctx =>
      val daily = OpenAiLedgerBackedAllowance.create(config,
        OpenAiLedgerBackedAllowance.parse(allocation(true, false), config).get, ctx, sizingVerifier = Some(fixtureVerifier))
      val r = request("daily-fixture")
      val c = daily.assess(r, deadline).get
      val admitted = daily.reserve(r, c, deadline).toOption.get
      admitted.reservationBasis shouldBe Some("verified-daily-reservation")
      daily.reserve(r, c, deadline).isLeft shouldBe true
      val monthly = OpenAiLedgerBackedAllowance.create(config,
        OpenAiLedgerBackedAllowance.parse(allocation(false, true), config).get, ctx, sizingVerifier = Some(fixtureVerifier))
      val cr = request("credit-fixture")
      val cc = monthly.assess(cr, deadline).get
      monthly.reserve(cr, cc, deadline).toOption.get.reservationBasis shouldBe Some("verified-promotional-credit-reservation")
      monthly.reserve(cr, cc, deadline).isLeft shouldBe true
    }

    "dispatch exactly the reserved canonical body and preserve uncertainty" in fixture { ctx =>
      val authority = OpenAiLedgerBackedAllowance.create(config,
        OpenAiLedgerBackedAllowance.parse(allocation(true, false), config).get, ctx, sizingVerifier = Some(fixtureVerifier))
      val r = request("body-fixture")
      val candidate = authority.assess(r, deadline).get
      var observed = Vector.empty[Json]
      val post = new AiTaskManagedPost {
        override def isQualified = true
        def post(body: Json, timeoutMillis: Long, maxResponseBytes: Int) = {
          observed :+= body
          Left("fixture transport uncertainty")
        }
      }
      val invoker = new OpenAiBoundedTaskInvoker(authority, post, 4096)
      invoker.invoke(r, candidate) match {
        case AiTaskDispatch.Uncertain(_, receipt) => receipt.reservationBasis shouldBe Some("verified-daily-reservation")
        case other => fail(s"unexpected $other")
      }
      observed shouldBe Vector(OpenAiBoundedRequest.body(r, config.model, 32))
      observed.head.hcursor.get[String]("service_tier").toOption shouldBe Some("default")
      observed.head.hcursor.get[Int]("max_completion_tokens").toOption shouldBe Some(32)
      invoker.invoke(r, candidate).isInstanceOf[AiTaskDispatch.Uncertain] shouldBe true
      observed.size shouldBe 1
    }
  }
}
