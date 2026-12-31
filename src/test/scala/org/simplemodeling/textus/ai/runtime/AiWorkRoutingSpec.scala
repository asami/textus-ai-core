package org.simplemodeling.textus.ai.runtime

import io.circe.Json
import org.goldenport.Consequence
import org.goldenport.cncf.component.Component
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.spi.SpiSelection
import org.goldenport.cncf.spi.ai.runner.{AiExecutionClass, AiRecordRequest, AiRecordResponse}
import org.goldenport.configuration.{Configuration, ConfigurationOrigin, ConfigurationResolution, ConfigurationTrace, ConfigurationValue, ResolvedConfiguration}
import org.goldenport.protocol.Property
import org.goldenport.record.Record
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import scala.jdk.CollectionConverters.*

final class AiWorkRoutingSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  import AiDispatchContract.WorkKind
  import AiExecutionClass.*
  import AiGenericRouteKind.*
  import AiWorkRouting.{Cell, Destination, Purpose}

  private val _astra = "gpt-6-astra"
  private val _terra = "gpt-5.6-terra"
  private val _sol = "gpt-6.2-sol"
  private val _one = AiProviderPing.DailyPool.OneMillion.identity
  private val _ten = AiProviderPing.DailyPool.TenMillion.identity

  "Purpose-aware generic dispatch" should {
    "use local first and prefer 1M over legacy daily ranking when cloud is needed" in {
      Given("a local route and the two verified daily pools in the legacy priority order")
      given ExecutionContext = ExecutionContext.create()
      val local = new Fixture(localresult = "completed")
      val cloud = new Fixture()
      When("the same standard review is issued to both")
      val localresult = local.run("implementation", "standard-work")
      val cloudresult = cloud.run("implementation", "standard-work")
      Then("local success stops dispatch and otherwise the first admitted daily pool is 1M")
      local.calls.asScala.toVector shouldBe Vector("local")
      localresult.model shouldBe Some("local")
      cloud.calls.asScala.toVector shouldBe Vector("local", _astra)
      cloudresult.model shouldBe Some(_astra)
      cloudresult.metadata("ai.task.work_purpose") shouldBe "implementation"
      val fallback = new Fixture(exhausted = Set(_astra))
      fallback.run("implementation", "standard-work").model shouldBe Some(_terra)
      fallback.calls.asScala.toVector shouldBe Vector("local", _astra, _terra)
    }

    "exclude Terra for difficult reviews, distinguish unconfirmed effects, and run only authorized Claude" in {
      Given("a difficult design review and fake providers with controlled outcomes")
      given ExecutionContext = ExecutionContext.create()
      val credit = new Fixture(exhausted = Set(_astra), prepaidmodel = Some(_sol))
      val claude = new Fixture(exhausted = Set(_astra), prepaidmodel = Some(_sol), creditresult = "declined")
      val uncertain = new Fixture(dailyresult = "uncertain", prepaidmodel = Some(_sol))
      val forbidden = new Fixture(prepaidmodel = Some(_terra))
      val forbiddenexact = new Fixture()
      val unavailable = new Fixture(exhausted = Set(_astra))
      When("credit, CLI permission, an unconfirmed reply, and hostile model choices are evaluated independently")
      credit.run("design", "advanced-thinking", allowclaude = true).model shouldBe Some(_sol)
      claude.run("design", "advanced-thinking", allowclaude = true).model shouldBe Some("claude-sonnet-4-6")
      uncertain.run("design", "advanced-thinking", allowclaude = true).metadata("ai.task.disposition") shouldBe "api-uncertain"
      forbidden.dispatch("design", "advanced-thinking").isSuccess shouldBe false
      forbiddenexact.dispatch("design", "advanced-thinking", exactmodel = Some(_terra)).isSuccess shouldBe false
      unavailable.run("design", "advanced-thinking").metadata("ai.task.disposition") shouldBe "api-declined"
      Then("the forbidden model never appears in a dispatch and the permitted outcomes are attributable")
      credit.calls.asScala.toVector shouldBe Vector("local", _astra, _sol)
      claude.calls.asScala.toVector shouldBe Vector("local", _astra, _sol, "sonnet")
      uncertain.calls.asScala.toVector shouldBe Vector("local", _astra)
      forbidden.calls.asScala shouldBe empty
      forbiddenexact.calls.asScala shouldBe empty
      unavailable.calls.asScala.toVector shouldBe Vector("local", _astra)
    }

    "exclude 1M for repair, require Astra for strategic design, and preserve verified-free credit limits" in {
      Given("one fake selection for each policy")
      given ExecutionContext = ExecutionContext.create()
      val repair = new Fixture()
      val design = new Fixture(exhausted = Set(_astra))
      val free = new Fixture(exhausted = Set(_astra), prepaidmodel = Some(_sol))
      val legacy = new Fixture(exhausted = Set(_astra), prepaidmodel = Some(_sol))
      When("dispatch follows the public wire classification")
      repair.run("test-failure", "standard-work", kind = "program-repair").model shouldBe Some(_terra)
      design.run("step-strategy", "advanced-thinking", kind = "strategic-design", allowclaude = true).model shouldBe Some("claude-sonnet-4-6")
      free.run("integration", "advanced-thinking", allowclaude = true, free = true).metadata("ai.task.disposition") shouldBe "api-declined"
      legacy.run("unused", "standard-work", legacy = true).metadata("ai.task.execution_class") shouldBe "advanced-thinking"
      Then("only the authorized models and routes were invoked")
      repair.calls.asScala.toVector shouldBe Vector("local", _terra)
      design.calls.asScala.toVector shouldBe Vector(_astra, "sonnet")
      free.calls.asScala.toVector shouldBe Vector("local", _astra)
      legacy.calls.asScala.toVector shouldBe Vector("local", _astra)
    }

    "enforce difficult review constraints across every purpose, execution class, capacity and permission" in {
      Given("all combinations of review subject and execution class")
      given ExecutionContext = ExecutionContext.create()
      val purposes = Vector("implementation", "design", "integration", "focused-rereview", "merge", "architecture")
      val advanced = Set("design", "integration", "architecture")
      val high = Set[AiExecutionClass](AdvancedThinking, DeepThinking)
      When("either daily pool has capacity and credit and CLI permission each vary independently")
      for {
        purpose <- purposes
        level <- AiExecutionClass.values.toVector
        exhausted <- Vector(Set.empty[String], Set(_astra), Set(_terra), Set(_astra, _terra))
        credit <- Vector(None, Some(_sol))
        cli <- Vector(false, true)
      } {
        val fixture = new Fixture(exhausted = exhausted, prepaidmodel = credit)
        val response = fixture.dispatch(purpose, level.id, allowclaude = cli)
        if (advanced(purpose) && !high(level)) response.isSuccess shouldBe false
        if (advanced(purpose) || high(level)) fixture.calls.asScala.toVector should not contain _terra
      }
      Then("a cell override modifies only the chosen destination")
      val config = _configuration("independent-review.focused-rereview.standard-work.claude-cli", _model("opus"))
      val focus = AiWorkRouting.classifyC(WorkKind.IndependentReview, Purpose.FocusedRereview, StandardWork, true).TAKE
      val merge = AiWorkRouting.classifyC(WorkKind.IndependentReview, Purpose.Merge, StandardWork, true).TAKE
      val selected = AiWorkRouting._resolve_c(focus, config).TAKE
      selected.cell(Destination.Claude) shouldBe Cell.Model("opus", "medium")
      selected.cell(Destination.DailyTenMillion) shouldBe Cell.Model(_terra, "provider-default")
      AiWorkRouting._resolve_c(merge, config).TAKE.cell(Destination.Claude) shouldBe Cell.Model("sonnet", "medium")
      val integration = AiWorkRouting.classifyC(WorkKind.IndependentReview, Purpose.Integration, AdvancedThinking, true).TAKE
      val modelonly = _configuration("independent-review.integration.advanced-thinking.claude-cli", _model("opus"))
      AiWorkRouting._resolve_c(integration, modelonly).TAKE.cell(Destination.Claude) shouldBe Cell.Model("opus", "medium")
    }

    "expand prepaid classes from the original Home provenance before allowing any provider route" in {
      Given("the effective profile settings and their separately retained raw Home provenance")
      val mode = "textus.ai.bounded-task.openai-credit-mode"
      val key = "textus.ai.bounded-task.openai-prepaid.execution-classes.advanced-thinking.model"
      val home = java.nio.file.Path.of(System.getProperty("user.home")).resolve(".textus/config.json").toString
      def _configuration_(model: String) = {
        val values = Map(mode -> ConfigurationValue.StringValue("prepaid-no-auto-recharge"),
          key -> ConfigurationValue.StringValue(model))
        val facts = values.map { (name, value) => name ->
          ConfigurationResolution(name, value, ConfigurationOrigin.Home, Nil, Some("file"), Some(home)) }
        val flattened = ResolvedConfiguration(Configuration(values), ConfigurationTrace.empty)
        new AiProfileConfig(Some(flattened), workroutingconfiguration =
          Some(ResolvedConfiguration(Configuration(values), ConfigurationTrace(facts))))
      }
      val work = AiWorkRouting.classifyC(WorkKind.IndependentReview, Purpose.Integration, AdvancedThinking, true).TAKE
      When("an allowed Sol class or a forbidden Terra class is resolved")
      val allowed = _configuration_(_sol)._work_route_c(work, None).TAKE
      val blocked = _configuration_("gpt-6.1-terra")._work_route_c(work, None)
      Then("only the trusted, eligible model and its configured class effort can reach prepaid dispatch")
      allowed.cell(Destination.Prepaid) shouldBe Cell.Model(_sol, "high")
      blocked.isSuccess shouldBe false
    }

    "leave the producer unknown when the Claude process returns no confirmed response" in {
      Given("a reviewed request with daily exhaustion and a CLI timeout")
      given ExecutionContext = ExecutionContext.create()
      val fixture = new Fixture(exhausted = Set(_astra), claudeResult = "timed-out")
      When("the runtime reaches the allowed CLI route")
      val response = fixture.run("integration", "advanced-thinking", allowclaude = true)
      Then("the route is uncertain and the receipt contains no provider launch attribution")
      response.metadata("ai.task.disposition") shouldBe "api-uncertain"
      val attempts = io.circe.parser.parse(response.metadata("ai.task.route_attempts")).toOption.get.hcursor
        .downField("attempts").focus.get.asArray.get
      attempts.last.hcursor.get[String]("route").toOption shouldBe Some("claude-cli")
      attempts.last.hcursor.get[String]("reason").toOption shouldBe Some("claude-process-timeout")
      attempts.last.hcursor.downField("receipt").get[String]("ai.execution.provider").toOption shouldBe None
    }

    "stop a legacy review with a single binding on uncertainty even when a Sol caller is eligible" in {
      Given("a single legacy OpenAI binding and an eligible caller")
      given ExecutionContext = ExecutionContext.create()
      val fixture = new Fixture(dailyresult = "uncertain", singleBinding = true)
      When("OpenAI receives the request but returns an inconclusive outcome")
      val response = fixture.dispatch("unused", "standard-work", legacy = true, allowcaller = true).TAKE
      Then("the response does not authorize another execution")
      response.metadata("ai.task.disposition") shouldBe "api-uncertain"
      fixture.calls.asScala.toVector shouldBe Vector(_astra)
    }

    "retain the daily proof requirement when a configured pool is disabled or has only exhausted its machine share" in {
      Given("the same daily-plus-prepaid host with different reasons for a missing daily result")
      given ExecutionContext = ExecutionContext.create()
      val disabled = new Fixture(prepaidmodel = Some(_sol), disableone = true)
      val machine = new Fixture(exhausted = Set(_terra), prepaidmodel = Some(_sol), machinelimit = Set(_astra))
      When("one request disables its only permissible pool and the other sees a machine-share refusal")
      disabled.run("integration", "advanced-thinking")
      machine.run("implementation", "standard-work")
      Then("machine-share exhaustion can reach the next pool but neither condition permits credit")
      disabled.calls.asScala.toVector shouldBe Vector("local")
      machine.calls.asScala.toVector shouldBe Vector("local", _astra, _terra)
    }

    "admit at most one started external review through the candidate owner" in {
      Given("offline providers and a durable-owner callback fixture")
      given ExecutionContext = ExecutionContext.create()
      def _owner_(events: java.util.concurrent.ConcurrentLinkedQueue[Json]): java.util.function.Function[String, String] =
        value => {
          val json = io.circe.parser.parse(value).toOption.get
          events.add(json)
          if (json.hcursor.get[String]("operation").contains("admit")) "{\"admitted\":true}"
          else "{\"recorded\":true}"
        }
      val local = new Fixture(localresult = "completed")
      val success = new Fixture()
      val localrejected = new Fixture(localresult = "completed")
      val rejected = new Fixture()
      val uncertain = new Fixture(dailyresult = "uncertain")
      val fallback = new Fixture(exhausted = Set(_astra))
      val needs = new Fixture()
      val continuation = new Fixture()
      val events = new java.util.concurrent.ConcurrentLinkedQueue[Json]()
      val owner = _owner_(events)
      When("local and external results are accepted, rejected, uncertain, or declined before sending")
      local.dispatch("integration", "advanced-thinking", review = Some(owner)).TAKE.metadata("ai.task.disposition") shouldBe "api-completed"
      success.dispatch("integration", "advanced-thinking", review = Some(owner)).TAKE.metadata("ai.task.disposition") shouldBe "api-completed"
      localrejected.dispatch("integration", "advanced-thinking", review = Some(owner), rejectLocal = true).TAKE.metadata("ai.task.disposition") shouldBe "api-completed"
      rejected.dispatch("integration", "advanced-thinking", review = Some(owner), reject = true).TAKE.metadata("ai.task.disposition") shouldBe "no-usable-answer"
      uncertain.dispatch("integration", "advanced-thinking", review = Some(owner)).TAKE.metadata("ai.task.disposition") shouldBe "api-uncertain"
      fallback.dispatch("integration", "advanced-thinking", review = Some(owner)).TAKE.metadata("ai.task.disposition") shouldBe "api-completed"
      needs.dispatch("integration", "advanced-thinking", review = Some(owner), needsEvidence = true).TAKE.metadata("ai.task.disposition") shouldBe "needs-additional-context"
      continuation.dispatch("integration", "advanced-thinking", review = Some(owner), continueEvidence = true).TAKE.metadata("ai.task.disposition") shouldBe "api-completed"
      Then("only confirmed pre-send refusal permits a different external route")
      local.calls.asScala.toVector shouldBe Vector("local")
      success.calls.asScala.toVector shouldBe Vector("local", _astra)
      localrejected.calls.asScala.toVector shouldBe Vector("local", _astra)
      rejected.calls.asScala.toVector shouldBe Vector("local", _astra)
      uncertain.calls.asScala.toVector shouldBe Vector("local", _astra)
      fallback.calls.asScala.toVector shouldBe Vector("local", _astra, "sonnet")
      needs.calls.asScala.toVector shouldBe Vector("local", _astra)
      continuation.calls.asScala.toVector shouldBe Vector(_astra)
      events.asScala.toVector.flatMap(_.hcursor.get[String]("disposition").toOption) should contain allOf
        ("completed", "failed", "uncertain", "not-started", "needs-evidence")
    }

    "retain local evidence continuations and distinct daily candidate attempts" in {
      Given("a durable owner that binds evidence to the original local attempt and model")
      given ExecutionContext = ExecutionContext.create()
      val events = new java.util.concurrent.ConcurrentLinkedQueue[Json]()
      val owner: java.util.function.Function[String, String] = value => {
        val json = io.circe.parser.parse(value).toOption.get
        events.add(json)
        val cursor = json.hcursor
        if (cursor.get[String]("operation").contains("observe")) "{\"recorded\":true}"
        else {
          val continuation = cursor.get[String]("evidence_continuation").toOption
          val prior = events.asScala.toVector.find(item =>
            item.hcursor.get[String]("disposition").toOption.contains("needs-evidence"))
          val allowed = continuation.isEmpty || continuation.contains("evidence-1") && prior.exists { item =>
            Vector("request_id", "work_identity", "candidate_identity", "candidate_revision", "route", "model")
              .forall(key => item.hcursor.get[String](key).toOption == cursor.get[String](key).toOption)
          }
          s"{\"admitted\":$allowed}"
        }
      }
      val first = new Fixture(localresult = "completed")
      val follow = new Fixture(localresult = "completed")
      val crossed = new Fixture(localresult = "completed", localmodel = "other")
      When("local asks for evidence and the caller continues on the same route")
      val requested = first.dispatch("implementation", "standard-work", review = Some(owner), needsEvidence = true).TAKE
      val continued = follow.dispatch("implementation", "standard-work", review = Some(owner),
        continueEvidence = true, continuationRoute = "local-ollama").TAKE
      val refused = crossed.dispatch("implementation", "standard-work", review = Some(owner),
        continueEvidence = true, continuationRoute = "local-ollama").TAKE
      Then("the owner sees both local attempts and no external invocation occurs")
      requested.metadata("ai.task.disposition") shouldBe "needs-additional-context"
      continued.metadata("ai.task.disposition") shouldBe "api-completed"
      first.calls.asScala.toVector shouldBe Vector("local")
      follow.calls.asScala.toVector shouldBe Vector("local")
      crossed.calls.asScala.toVector shouldBe empty
      refused.metadata("ai.task.disposition") should not be "api-completed"
      val admissions = events.asScala.toVector.filter(_.hcursor.get[String]("operation").contains("admit"))
      admissions.map(_.hcursor.get[String]("route").toOption.get) shouldBe Vector("local-ollama", "local-ollama", "local-ollama")
      admissions.take(2).map(_.hcursor.get[String]("attempt_id").toOption.get).distinct.size shouldBe 2
      first.requests.asScala.toVector.head should not be follow.requests.asScala.toVector.head
      admissions(1).hcursor.get[String]("evidence_continuation").toOption shouldBe Some("evidence-1")

      Given("two eligible daily models where the first has confirmed no capacity")
      val daily = new Fixture(exhausted = Set(_astra))
      val observations = new java.util.concurrent.ConcurrentLinkedQueue[Json]()
      val seen = java.util.concurrent.ConcurrentHashMap.newKeySet[String]()
      val dailyowner: java.util.function.Function[String, String] = value => {
        val json = io.circe.parser.parse(value).toOption.get
        observations.add(json)
        if (json.hcursor.get[String]("operation").contains("admit")) {
          val fresh = seen.add(json.hcursor.get[String]("attempt_id").toOption.get)
          s"{\"admitted\":$fresh}"
        } else "{\"recorded\":true}"
      }
      When("the next candidate is selected after the confirmed decline")
      val result = daily.dispatch("implementation", "standard-work", review = Some(dailyowner)).TAKE
      val entries = io.circe.parser.parse(result.metadata("ai.task.route_attempts")).toOption.get.hcursor
        .downField("attempts").focus.get.asArray.get.toVector.filter(_.hcursor.get[String]("route").contains("openai-daily"))
      Then("both ordered candidate identities and their observations are retained")
      entries.size shouldBe 2
      val ids = entries.map(_.hcursor.get[String]("attempt_id").toOption.get)
      ids.distinct.size shouldBe 2
      entries.map(_.hcursor.get[String]("disposition").toOption.get) shouldBe Vector("declined", "completed")
      val admitted = observations.asScala.toVector.filter(item => item.hcursor.get[String]("operation").contains("admit") &&
        item.hcursor.get[String]("route").contains("openai-daily"))
      admitted.map(_.hcursor.get[String]("attempt_id").toOption.get) shouldBe ids
      admitted.map(_.hcursor.get[String]("model").toOption.get) shouldBe Vector(_astra, _terra)

      Given("a second candidate declined during preflight after the first confirmed exhaustion")
      val preflight = new Fixture(exhausted = Set(_astra), preflightdeclined = Set(_terra))
      val refusedevents = new java.util.concurrent.ConcurrentLinkedQueue[Json]()
      val refusedowner: java.util.function.Function[String, String] = value => {
        val json = io.circe.parser.parse(value).toOption.get
        refusedevents.add(json)
        if (json.hcursor.get[String]("operation").contains("admit")) "{\"admitted\":true}"
        else "{\"recorded\":true}"
      }
      When("the second preflight refuses without an admission or provider send")
      val declined = preflight.dispatch("implementation", "standard-work", review = Some(refusedowner)).TAKE
      val declinedentries = io.circe.parser.parse(declined.metadata("ai.task.route_attempts")).toOption.get.hcursor
        .downField("attempts").focus.get.asArray.get.toVector.filter(_.hcursor.get[String]("route").contains("openai-daily"))
      Then("both declines retain distinct identities and only the first candidate was admitted")
      declinedentries.size shouldBe 2
      declinedentries.map(_.hcursor.get[String]("attempt_id").toOption.get).distinct.size shouldBe 2
      preflight.calls.asScala.toVector should contain (_astra)
      preflight.calls.asScala.toVector should not contain _terra
      refusedevents.asScala.toVector.count(item => item.hcursor.get[String]("operation").contains("admit") &&
        item.hcursor.get[String]("route").contains("openai-daily")) shouldBe 1
    }

    "correlate review executions and route-local late output in the real JSONL sink" in {
      Given("a temporary checkout and an owner recording the local review attempts")
      given ExecutionContext = ExecutionContext.create()
      val root = java.nio.file.Files.createTempDirectory(java.nio.file.Path.of("target").toAbsolutePath, "review-log-")
      val marker = java.nio.file.Files.createDirectory(root.resolve(".git"))
      val directory = root.resolve("target")
      val path = directory.resolve("provider-routing.jsonl")
      val events = new java.util.concurrent.ConcurrentLinkedQueue[Json]()
      val owner: java.util.function.Function[String, String] = value => {
        val json = io.circe.parser.parse(value).toOption.get
        events.add(json)
        if (json.hcursor.get[String]("operation").contains("admit")) "{\"admitted\":true}"
        else "{\"recorded\":true}"
      }
      try {
        val first = new Fixture(localresult = "completed", logdirectory = Some(directory))
        val follow = new Fixture(localresult = "completed", logdirectory = Some(directory))
        When("the initial request asks for evidence and the same local route continues")
        first.dispatch("implementation", "standard-work", review = Some(owner), needsEvidence = true).TAKE
        follow.dispatch("implementation", "standard-work", review = Some(owner),
          continueEvidence = true, continuationRoute = "local-ollama").TAKE
        ProviderRouteLog.awaitWrites(5000) shouldBe true
        val admissions = events.asScala.toVector.filter(_.hcursor.get[String]("operation").contains("admit"))
        val ids = admissions.map(_.hcursor.get[String]("attempt_id").toOption.get)
        val requests = Vector(first.requests.asScala.head, follow.requests.asScala.head)
        val rows = java.nio.file.Files.readAllLines(path).asScala.toVector.map(line =>
          io.circe.parser.parse(line).toOption.get.hcursor)
        Then("each actual preflight, launch and return carries the owner ID and prepared provider ID")
        ids.distinct.size shouldBe 2
        requests.distinct.size shouldBe 2
        ids.zip(requests).foreach { case (id, request) =>
          val matched = rows.filter(row => row.get[String]("review_attempt_id").toOption.contains(id) &&
            row.get[String]("provider_attempt_id").toOption.contains(request))
          matched.exists(_.get[String]("event").toOption.contains("preflight")) shouldBe true
          matched.exists(_.get[String]("event").toOption.contains("launch")) shouldBe true
          matched.exists(_.get[String]("event").toOption.contains("return")) shouldBe true
          matched.forall(_.get[String]("request_id").toOption.contains("work-routing")) shouldBe true
          matched.forall(_.get[String]("work_identity").toOption.contains("work")) shouldBe true
        }

        Given("two independent route deadlines with different candidate and provider bindings")
        val sink = ProviderRouteLog.file(path)
        var observed = 0L
        val older = AiTaskDeadline.after(0L, 10, () => observed)
        val newer = AiTaskDeadline.after(0L, 10, () => observed)
        AiTaskRunner._bind_review_log(older, sink, "work-routing", "work", LocalOllama, requests.head)
        AiTaskRunner._bind_review_log(newer, sink, "work-routing", "work", VerifiedDaily, requests.last)
        older.selectReviewCandidate(ids.head)
        newer.selectReviewCandidate(ids.last)
        val receipt = AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown)
        older.beginDispatch(receipt) shouldBe true
        newer.beginDispatch(receipt) shouldBe true
        older.closeForReporting()
        newer.closeForReporting()
        When("the older route returns late after the newer route was selected")
        observed = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(14)
        older.recordLateOutput(true)
        ProviderRouteLog.awaitWrites(5000) shouldBe true
        val late = java.nio.file.Files.readAllLines(path).asScala.toVector.map(line =>
          io.circe.parser.parse(line).toOption.get.hcursor).filter(_.get[String]("event").toOption.contains("late-return"))
        Then("its JSONL attribution remains bound to the older deadline")
        late.size shouldBe 1
        late.head.get[String]("review_attempt_id").toOption shouldBe Some(ids.head)
        late.head.get[String]("provider_attempt_id").toOption shouldBe Some(requests.head)
        late.head.get[String]("route").toOption shouldBe Some("local-ollama")
      } finally {
        java.nio.file.Files.deleteIfExists(path)
        java.nio.file.Files.deleteIfExists(directory)
        java.nio.file.Files.deleteIfExists(marker)
        java.nio.file.Files.deleteIfExists(root)
      }
    }

    "measure the complete bounded WorkOrder as exact UTF-8 bytes" in {
      Given("the same candidate-bound packet at the limit and one byte beyond it")
      given ExecutionContext = ExecutionContext.create()
      val schema = io.circe.parser.parse(Record.dataAuto("type" -> "object").toJsonStringC.TAKE).toOption.get
      val base = Json.obj("requestId" -> Json.fromString("work-routing"), "workIdentity" -> Json.fromString("work"),
        "candidateIdentity" -> Json.fromString("candidate"), "candidateRevision" -> Json.fromString("revision"),
        "work" -> Json.fromString(""), "acceptance" -> Json.obj(), "evidence" -> Json.arr(), "outputShape" -> schema)
        .noSpaces.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
      val owner: java.util.function.Function[String, String] = value =>
        if (io.circe.parser.parse(value).toOption.get.hcursor.get[String]("operation").contains("admit"))
          "{\"admitted\":true}" else "{\"recorded\":true}"
      val exact = new Fixture()
      val over = new Fixture()
      When("the bounded entry receives both packets")
      val admitted = exact.dispatch("integration", "advanced-thinking", review = Some(owner), workTextSize = 524288 - base).TAKE
      val refused = over.dispatch("integration", "advanced-thinking", review = Some(owner), workTextSize = 524289 - base).TAKE
      Then("only the exact boundary reaches a provider")
      admitted.metadata("ai.task.encoded_bytes") shouldBe "524288"
      refused.metadata("ai.task.encoded_bytes") shouldBe "524289"
      exact.calls.asScala.toVector shouldBe Vector("local", _astra)
      over.calls.asScala shouldBe empty
    }
  }

  "Candidate-bound review and repair WorkOrders" should {
    "claim and record a 31766-byte local repair on the issuing thread" in {
      Given("a thread-affine owner and a provider with worker-only preparation and execution")
      given ExecutionContext = ExecutionContext.create()
      val caller = Thread.currentThread()
      val events = new java.util.concurrent.ConcurrentLinkedQueue[String]()
      val accepted = new java.util.concurrent.ConcurrentLinkedQueue[String]()
      val current = new java.util.concurrent.atomic.AtomicReference[String]("revision")
      val callback: java.util.function.Function[String, String] = value => {
        Thread.currentThread() shouldBe caller
        val field = io.circe.parser.parse(value).toOption.get.hcursor
        val operation = field.get[String]("operation").toOption.get
        events.add(operation)
        if (operation == "admit") {
          val id = field.get[String]("attempt_id").toOption.get
          val fresh = field.get[String]("candidate_revision").contains(current.get()) && !accepted.contains(id)
          if (fresh) accepted.add(id)
          s"""{"admitted":$fresh}"""
        } else {
          field.get[String]("disposition") shouldBe Right("completed")
          """{"recorded":true}"""
        }
      }
      val fixture = new Fixture(localresult = "completed", localonly = true,
        onpreflight = (_, _) => { Thread.currentThread() should not be caller; events.add("preflight"); () },
        onsend = (_, _) => { Thread.currentThread() should not be caller; events.add("send"); () })
      When("the authorized repair, a duplicate, and a stale revision are submitted")
      val size = 31766 - fixture.emptyPacketBytes
      val result = fixture.dispatch("test-failure", "standard-work", kind = "program-repair", review = Some(callback),
        workTextSize = size, workOrder = true).TAKE
      val duplicate = fixture.dispatch("test-failure", "standard-work", kind = "program-repair", review = Some(callback),
        workTextSize = size, workOrder = true).TAKE
      current.set("updated")
      val stale = fixture.dispatch("test-failure", "standard-work", kind = "program-repair", review = Some(callback),
        workTextSize = size, workOrder = true).TAKE
      val updated = fixture.dispatch("test-failure", "standard-work", kind = "program-repair", review = Some(callback),
        workTextSize = size, workOrder = true, candidateRevision = "updated").TAKE
      Then("only the two distinct current revisions send, and approval remains between preflight and send")
      result.metadata("ai.task.encoded_bytes") shouldBe "31766"
      result.metadata("ai.task.disposition") shouldBe "api-completed"
      duplicate.metadata("ai.task.reason") shouldBe "review-state-admission-refused"
      stale.metadata("ai.task.reason") shouldBe "review-state-admission-refused"
      updated.metadata("ai.task.disposition") shouldBe "api-completed"
      fixture.sends.asScala.toVector shouldBe Vector("local", "local")
      accepted.asScala.toVector.distinct.size shouldBe 2
      events.asScala.toVector shouldBe Vector("preflight", "admit", "send", "observe", "preflight", "admit",
        "preflight", "admit", "preflight", "admit", "send", "observe")
    }

    "record no send before the worker starts execution and uncertainty after a send times out" in {
      Given("the same route deadline throughout preflight, admission, and execution")
      given ExecutionContext = ExecutionContext.create()
      val caller = Thread.currentThread()
      Vector("preflight", "admit", "send", "observe").foreach { phase =>
        val clock = new java.util.concurrent.atomic.AtomicLong(0L)
        val retained = new java.util.concurrent.atomic.AtomicReference[AiTaskDeadline]()
        val events = new java.util.concurrent.ConcurrentLinkedQueue[String]()
        val callback: java.util.function.Function[String, String] = value => {
          Thread.currentThread() shouldBe caller
          val field = io.circe.parser.parse(value).toOption.get.hcursor
          if (field.get[String]("operation").contains("admit")) {
            events.add("admit")
            if (phase == "admit") clock.set(retained.get().endNanos)
            """{"admitted":true}"""
          } else {
            events.add(field.get[String]("disposition").toOption.get)
            if (phase == "observe") {
              clock.set(retained.get().endNanos)
              """{"recorded":false}"""
            } else """{"recorded":true}"""
          }
        }
        val fixture = new Fixture(localresult = if (phase == "observe") "declined" else "completed",
          localonly = true, localtimeout = 250L,
          onpreflight = (_, deadline) => { retained.set(deadline); if (phase == "preflight") clock.set(deadline.endNanos) },
          onsend = (_, deadline) => if (phase == "send") clock.set(deadline.endNanos))
        When(s"the route expires during $phase")
        val result = fixture.dispatchWithClock(callback, () => clock.get())
        Then("only an already sent request is uncertain and no later route sends")
        val expected = phase match {
          case "preflight" => Vector.empty
          case "admit" | "observe" => Vector("admit", "not-started")
          case _ => Vector("admit", "uncertain")
        }
        events.asScala.toVector shouldBe expected
        fixture.sends.asScala.toVector shouldBe (if (phase == "send") Vector("local") else Vector.empty)
        phase match {
          case "observe" => result.decision shouldBe AiGenericTaskDecision.Unconfirmed("review-outcome-recording-failed")
          case "send" => result.decision shouldBe AiGenericTaskDecision.Unconfirmed("external result is unconfirmed")
          case _ => result.routeAttempts.last.outcome shouldBe "declined"
        }
      }
    }

    "keep a daily reservation receipt separate from confirmed non-dispatch at expiry" in {
      Given("a daily reservation followed by a confirmed transport non-dispatch")
      given ExecutionContext = ExecutionContext.create()
      val caller = Thread.currentThread()
      val daily = new java.util.concurrent.atomic.AtomicReference[AiTaskDeadline]()
      val events = new java.util.concurrent.ConcurrentLinkedQueue[Json]()
      val callback: java.util.function.Function[String, String] = value => {
        Thread.currentThread() shouldBe caller
        val message = io.circe.parser.parse(value).toOption.get
        events.add(message)
        val fields = message.hcursor
        if (fields.get[String]("operation").contains("admit")) """{"admitted":true}"""
        else {
          if (fields.get[String]("route").contains("openai-daily"))
            while (daily.get().remainingMillis > 0) Thread.sleep(math.max(1L, daily.get().remainingMillis))
          """{"recorded":true}"""
        }
      }
      val fixture = new Fixture(managedDeclined = Set(_astra), dailytimeout = 250L,
        onpreflight = (model, deadline) => if (model == _astra) daily.set(deadline))
      When("daily expires while the dispatch thread records the known pre-send decline")
      val result = fixture.dispatch("integration", "advanced-thinking", review = Some(callback), workOrder = true).TAKE
      Then("the daily attempt remains not started and only the next eligible route sends")
      val observed = events.asScala.toVector.map(_.hcursor).filter(_.get[String]("operation").contains("observe"))
      observed.filter(_.get[String]("route").contains("openai-daily")).map(_.get[String]("disposition")) shouldBe
        Vector(Right("not-started"))
      fixture.sends.asScala.toVector shouldBe Vector("sonnet")
      result.metadata("ai.task.disposition") shouldBe "api-completed"
    }

    "use the repair execution class for the sole eligible bounded Claude send" in {
      Given("program and compiler repairs whose eligible APIs confirm no dispatch")
      given ExecutionContext = ExecutionContext.create()
      val classes = Vector(("simple-work", "sonnet", "low"), ("simple-thinking", "sonnet", "medium"),
        ("standard-work", "sonnet", "medium"), ("advanced-thinking", "sonnet", "high"), ("deep-thinking", "opus", "medium"))
      Vector("program-repair" -> "test-failure", "compiler-repair" -> "compiler-diagnostic").foreach { case (kind, purpose) =>
        classes.foreach { case (level, model, effort) =>
          val messages = new java.util.concurrent.ConcurrentLinkedQueue[Json]()
          val fixture = new Fixture(dailyresult = "declined")
          When("the bounded WorkOrder reaches Claude with the selected model pinned")
          val result = fixture.dispatch(purpose, level, kind = kind, review = Some(_owner(messages)), workOrder = true).TAKE
          Then("the sent and observed models agree and the configured class remains attributable")
          result.metadata("ai.task.disposition") shouldBe "api-completed"
          result.model shouldBe Some(s"claude-$model-4-6")
          fixture.sends.asScala.toVector shouldBe Vector(model)
          fixture.claudeEfforts.asScala.toVector shouldBe Vector(effort)
          val observed = messages.asScala.toVector.last.hcursor
          observed.get[String]("model") shouldBe Right(model)
          observed.downField("receipt").get[String]("model") shouldBe Right(s"claude-$model-4-6")
        }
      }
      val classified = AiWorkRouting.classifyC(AiDispatchContract.WorkKind.ProgramRepair, AiWorkRouting.Purpose.TestFailure,
        org.goldenport.cncf.spi.ai.runner.AiExecutionClass.DeepThinking, independenceRequired = false).TAKE
      val key = "program-repair.test-failure.deep-thinking.claude-cli"
      AiWorkRouting._resolve_c(classified, _configuration(key, _model("sonnet"))).isSuccess shouldBe false
      val disabled = ConfigurationValue.ObjectValue(Map("enabled" -> ConfigurationValue.BooleanValue(false)))
      AiWorkRouting._resolve_c(classified, _configuration(key, disabled)).TAKE.cell(AiWorkRouting.Destination.Claude) shouldBe
        AiWorkRouting.Cell.Disabled
    }

    "stop at the local owner boundary and distinguish refusal from invalid acknowledgement" in {
      Given("a local model that passed provider preflight and a state owner refusing the claim")
      given ExecutionContext = ExecutionContext.create()
      Vector("""{"admitted":false}""" -> "review-state-admission-refused", "{}" -> "review-state-admission-error")
        .foreach { case (reply, reason) =>
          val fixture = new Fixture(localresult = "completed")
          val callback: java.util.function.Function[String, String] = _ => reply
          When("the WorkOrder asks the state owner to claim the local attempt")
          val response = fixture.dispatch("test-failure", "standard-work", kind = "program-repair",
            review = Some(callback), workOrder = true).TAKE
          Then("the stable reason reaches the caller without sending to the local or next provider")
          response.metadata("ai.task.reason") shouldBe reason
          fixture.calls.asScala shouldBe empty
          fixture.sends.asScala shouldBe empty
        }
    }

    "use prepaid after confirmed daily refusal without exhaustion evidence and preserve repair classification" in {
      Given("a program repair with admitted credit and daily sizing that did not lead to generation")
      given ExecutionContext = ExecutionContext.create()
      val owner = new java.util.concurrent.ConcurrentLinkedQueue[Json]()
      val fixture = new Fixture(dailyresult = "counted-decline", prepaidmodel = Some(_sol))
      When("Core routes the repair under the explicit default policy")
      val result = fixture.dispatch("test-failure", "standard-work", kind = "program-repair",
        review = Some(_owner(owner)), workOrder = true).TAKE
      Then("credit is the only external send and is durably attributed")
      fixture.sends.asScala.toVector shouldBe Vector(_sol)
      result.metadata("ai.task.contract") shouldBe AiDispatchContract.workOrderCapability
      result.metadata("ai.task.disposition") shouldBe "api-completed"
      result.metadata("ai.task.work_kind") shouldBe "program-repair"
      result.metadata("ai.task.work_purpose") shouldBe "test-failure"
      result.metadata("ai.task.route_attempts") should include (""""input_count":{"disposition":"counted","tokens":100}""")
      val observed = owner.asScala.toVector.filter(_.hcursor.get[String]("operation").contains("observe"))
      observed.last.hcursor.get[String]("route") shouldBe Right("openai-prepaid-credit")
      observed.last.hcursor.get[String]("disposition") shouldBe Right("completed")
      observed.last.hcursor.downField("receipt").get[String]("provider_request_id") shouldBe Right("fixture-receipt")
    }

    "prefer the second daily model after managed non-dispatch" in {
      Given("an eligible 1M candidate with a confirmed transport refusal")
      given ExecutionContext = ExecutionContext.create()
      val messages = new java.util.concurrent.ConcurrentLinkedQueue[Json]()
      val fixture = new Fixture(prepaidmodel = Some(_sol), managedDeclined = Set(_astra))
      When("Core routes the standard review")
      val result = fixture.dispatch("implementation", "standard-work", review = Some(_owner(messages)),
        workOrder = true).TAKE
      Then("the 10M model is the only generation send and the refused candidate remains attributable")
      fixture.calls.asScala.toVector shouldBe Vector("local", _astra, _terra)
      fixture.sends.asScala.toVector shouldBe Vector(_terra)
      result.metadata("ai.task.disposition") shouldBe "api-completed"
      val observations = messages.asScala.toVector.filter(_.hcursor.get[String]("operation").contains("observe"))
      observations.map(_.hcursor.get[String]("disposition")) shouldBe Vector(Right("not-started"),
        Right("not-started"), Right("completed"))
    }

    "stop after any real or uncertain daily send, even with prepaid and Claude available" in {
      Given("a difficult review with eligible daily and credit candidates")
      given ExecutionContext = ExecutionContext.create()
      When("the daily result is rejected, failed, uncertain, or conflicts with a pre-send claim")
      val cases = Vector("completed" -> "no-usable-answer", "failed" -> "api-failed",
        "uncertain" -> "api-uncertain", "contradictory-decline" -> "api-uncertain")
      val outcomes = cases.map { case (state, expected) =>
        val owner = new java.util.concurrent.ConcurrentLinkedQueue[Json]()
        val fixture = new Fixture(dailyresult = state, prepaidmodel = Some(_sol))
        val response = fixture.dispatch("integration", "advanced-thinking", review = Some(_owner(owner)),
          reject = true, workOrder = true).TAKE
        (fixture, owner, response, expected)
      }
      Then("each review sends only to Astra and retains its terminal daily binding")
      outcomes.foreach { case (fixture, owner, response, expected) =>
        fixture.sends.asScala.toVector shouldBe Vector(_astra)
        response.metadata("ai.task.disposition") shouldBe expected
        response.metadata("ai.task.execution_class") shouldBe "advanced-thinking"
        owner.asScala.toVector.last.hcursor.get[String]("route") shouldBe Right("openai-daily")
        owner.asScala.toVector.last.hcursor.get[String]("disposition") shouldBe
          Right(if (expected == "api-uncertain") "uncertain" else "failed")
      }
    }

    "preserve verified-free and prefer verified monthly before prepaid" in {
      Given("a verified monthly grant, or a host with no eligible free API")
      given ExecutionContext = ExecutionContext.create()
      val monthly = new Fixture(dailyresult = "declined", monthlyModel = Some(_sol), prepaidmodel = Some(_sol))
      val free = new Fixture(dailyresult = "declined", prepaidmodel = Some(_sol))
      When("Core evaluates review WorkOrders with each policy")
      val observed = new java.util.concurrent.ConcurrentLinkedQueue[Json]()
      val result = monthly.dispatch("integration", "advanced-thinking", review = Some(_owner(observed)),
        workOrder = true).TAKE
      val restricted = free.dispatch("integration", "advanced-thinking",
        review = Some(_owner(new java.util.concurrent.ConcurrentLinkedQueue[Json]())), workOrder = true, free = true).TAKE
      Then("monthly is tried first and verified-free never dispatches prepaid")
      monthly.sends.asScala.toVector shouldBe Vector(_sol)
      result.metadata("ai.usage.reservation_basis") shouldBe "verified-promotional-credit-reservation"
      observed.asScala.toVector.last.hcursor.get[String]("route") shouldBe Right("openai-complimentary-monthly")
      free.sends.asScala.toVector shouldBe Vector("sonnet")
      restricted.metadata("ai.task.disposition") shouldBe "api-completed"
    }

    "route on the exact supplied UTF-8 bytes" in {
      Given("the same review WorkOrder just inside and outside the two byte limits")
      given ExecutionContext = ExecutionContext.create()
      val schema = io.circe.parser.parse(Record.dataAuto("type" -> "object").toJsonStringC.TAKE).toOption.get
      val base = Json.obj("requestId" -> Json.fromString("work-routing"), "workIdentity" -> Json.fromString("work"),
        "candidateIdentity" -> Json.fromString("candidate"), "candidateRevision" -> Json.fromString("revision"),
        "work" -> Json.fromString(""), "acceptance" -> Json.obj(), "evidence" -> Json.arr(), "outputShape" -> schema)
        .noSpaces.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
      val sizes = Vector(100000, 100001, 524288, 524289)
      When("each request arrives via its supplier and state-owner properties")
      val outcomes = sizes.map { bytes =>
        val fixture = new Fixture(localresult = "completed")
        val result = fixture.dispatch("integration", "advanced-thinking", workOrder = true, multibyte = true,
          review = Some(_owner(new java.util.concurrent.ConcurrentLinkedQueue[Json]())), workTextSize = bytes - base).TAKE
        result.metadata("ai.task.encoded_bytes") shouldBe bytes.toString
        (fixture.sends.asScala.toVector, result)
      }
      Then("local is eligible only within its limit and bounded routing refuses the large packet")
      outcomes.map(_._1) shouldBe Vector(Vector("local"), Vector(_astra), Vector(_astra), Vector.empty)
      outcomes(1)._2.metadata("ai.task.route_attempts") should include ("local-work-order-input-limit")
      outcomes.last._2.metadata("ai.task.disposition") shouldBe "unavailable"
    }

    "continue evidence only on the admitted prepaid destination" in {
      Given("a prepaid binding that requests evidence after local and daily pre-send declines")
      given ExecutionContext = ExecutionContext.create()
      val messages = new java.util.concurrent.ConcurrentLinkedQueue[Json]()
      val owner = _owner(messages)
      val fixture = new Fixture(dailyresult = "declined", prepaidmodel = Some(_sol))
      When("the same WorkOrder continues with its evidence reference")
      val first = fixture.dispatch("integration", "advanced-thinking", review = Some(owner), workOrder = true,
        needsEvidence = true).TAKE
      val second = fixture.dispatch("integration", "advanced-thinking", review = Some(owner), workOrder = true,
        continueEvidence = true, continuationRoute = "openai-prepaid-credit").TAKE
      Then("only the retained route sends and the callback receives a distinct correlated attempt")
      first.metadata("ai.task.disposition") shouldBe "needs-additional-context"
      second.metadata("ai.task.disposition") shouldBe "api-completed"
      fixture.sends.asScala.toVector shouldBe Vector(_sol, _sol)
      val prepaid = messages.asScala.toVector.filter(value => value.hcursor.get[String]("route").contains("openai-prepaid-credit") &&
        value.hcursor.get[String]("operation").contains("admit")).map(_.hcursor)
      prepaid.map(_.get[String]("model")) shouldBe Vector(Right(_sol), Right(_sol))
      prepaid.map(_.get[String]("attempt_id").toOption.get).distinct.size shouldBe 2
      prepaid.last.get[String]("evidence_continuation") shouldBe Right("evidence-1")
    }
  }

  private def _owner(messages: java.util.concurrent.ConcurrentLinkedQueue[Json]): java.util.function.Function[String, String] = {
    val caller = Thread.currentThread()
    value => {
      Thread.currentThread() shouldBe caller
      val message = io.circe.parser.parse(value).toOption.get
      messages.add(message)
      if (message.hcursor.get[String]("operation").contains("admit")) "{\"admitted\":true}"
      else "{\"recorded\":true}"
    }
  }

  private def _model(model: String): ConfigurationValue =
    ConfigurationValue.ObjectValue(Map("enabled" -> ConfigurationValue.BooleanValue(true),
      "model" -> ConfigurationValue.StringValue(model), "effort" -> ConfigurationValue.StringValue("provider-default")))

  private def _configuration(cell: String, value: ConfigurationValue): Option[ResolvedConfiguration] =
    Some(ResolvedConfiguration(Configuration(Map(s"textus.ai.work-routing.$cell" -> value)), ConfigurationTrace.empty))

  private final class Fixture(localresult: String = "declined", dailyresult: String = "completed",
      exhausted: Set[String] = Set.empty, prepaidmodel: Option[String] = None, creditresult: String = "completed",
      claudeResult: String = "completed", singleBinding: Boolean = false, disableone: Boolean = false,
      machinelimit: Set[String] = Set.empty, localmodel: String = "local", preflightdeclined: Set[String] = Set.empty,
      logdirectory: Option[java.nio.file.Path] = None, monthlyModel: Option[String] = None,
      managedDeclined: Set[String] = Set.empty, localonly: Boolean = false, localtimeout: Long = 2000L,
      dailytimeout: Long = 2000L,
      onpreflight: (String, AiTaskDeadline) => Unit = (_, _) => (),
      onsend: (String, AiTaskDeadline) => Unit = (_, _) => ())
      (using ExecutionContext) {
    val calls = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    val requests = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    val sends = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    val claudeEfforts = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    private val _unknown = AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown)
    private val _output = Record.dataAuto("accepted" -> true)
    private val _schema = Record.dataAuto("type" -> "object")

    private def _binding(provider: String, models: Vector[String], state: String, monthly: Boolean = false): AiBoundedRecordBinding =
      new AiBoundedRecordBinding {
        val limits = AiBoundedRecordLimits(5000L, 0L, 4096)
        override private[ai] def enforcesComplimentaryMonthlyReservation: Boolean = monthly
        def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
          val candidates = models.map(model => AiTaskCandidate(provider, model, Set("structured-record"),
            Set.empty, Some(1L), 1L, request, Some(0L)))
          val invoker = new AiTaskInvoker {
            def preflight(request: AiTaskRequest, candidate: AiTaskCandidate) = {
              onpreflight(candidate.model, deadline)
              if (preflightdeclined(candidate.model)) Left("fixture-preflight-declined")
              else Right(AiTaskInvocationCapability(request, candidate, 524288, 1024, 0, request.maxLatencyMillis, true, true, true))
            }
            override private[ai] def candidatePriority(request: AiTaskRequest, candidate: AiTaskCandidate) =
              if (candidate.model == _terra) -100 else 0
            def invoke(request: AiTaskRequest, candidate: AiTaskCandidate): AiTaskDispatch = fail("Expected bounded dispatch")

            private def _exhaustion(candidate: AiTaskCandidate, allowmachine: Boolean): Option[AiTaskPreDispatchExhaustion] = {
              val machine = allowmachine && machinelimit(candidate.model)
              if (machine) deadline.recordMachineShareContinuation()
              Option.when(exhausted(candidate.model) || machine)(AiTaskPreDispatchExhaustion("openai", candidate.model,
                if (candidate.model == _astra) _one else _ten, "fixture", "fixture", 0L))
            }

            override private[ai] def takeExhaustionAfterDecline(request: AiTaskRequest, previous: AiTaskCandidate,
                next: AiTaskCandidate): Option[AiTaskPreDispatchExhaustion] = _exhaustion(previous, allowmachine = true)
            override private[ai] def takeTerminalExhaustion(request: AiTaskRequest,
                candidate: AiTaskCandidate): Option[AiTaskPreDispatchExhaustion] = _exhaustion(candidate, allowmachine = false)
            override private[ai] def dispatchAfterPreflight(request: AiTaskRequest, candidate: AiTaskCandidate,
                deadline: AiTaskDeadline): AiTaskDispatch = {
              calls.add(candidate.model)
              requests.add(request.id)
              val pool = Option.when(request.requiresVerifiedDaily)(if (candidate.model == _astra) _one else _ten)
              val basis = pool.map(_ => "verified-daily-reservation").orElse(
                Option.when(request.allowanceMode == AiTaskAllowanceMode.ProviderPrepaidCredit)("provider-prepaid-balance"))
                .orElse(Option.when(monthly)("verified-promotional-credit-reservation"))
              if (state == "counted-decline") {
                deadline.observeInputCount(AiInputCountObservation.Counted(100))
                AiTaskDispatch.Declined("Daily allowance exhausted", _unknown)
              } else if (exhausted(candidate.model) || machinelimit(candidate.model) || state == "declined")
                AiTaskDispatch.Declined("fixture-decline", _unknown)
              else {
                pool.foreach { value =>
                  deadline.selectGroup(AiTaskGroupEvidence(value, "fixture", "fixture", 0L))
                  deadline.recordDailyReservation()
                }
                deadline.beginDispatch(_unknown.copy(reservationBasis = basis)) shouldBe true
                if (managedDeclined(candidate.model)) {
                  deadline.confirmNonDispatch()
                  return AiTaskDispatch.Declined("Managed HTTP admission declined", _unknown)
                }
                sends.add(candidate.model)
                onsend(candidate.model, deadline)
                val receipt = AiTaskReceipt(Some(provider), Some(candidate.model), Some("fixture-receipt"), None,
                  AiTaskUsage.Measured(3L, None), basis, modelGroup = pool)
                deadline.observeReceipt(receipt)
                state match {
                  case "uncertain" => AiTaskDispatch.Uncertain("fixture-unknown", receipt)
                  case "failed" => AiTaskDispatch.Failed("fixture-failed", receipt)
                  case "contradictory-decline" => AiTaskDispatch.Declined("fixture-decline", receipt)
                  case _ => AiTaskDispatch.Completed(_output, receipt)
                }
              }
            }
          }
          Consequence.success(candidates -> invoker)
        }
      }

    private val _routes = new AiBoundedRecordBinding {
      val limits = AiBoundedRecordLimits(5000L, 0L, 4096)
      override private[ai] def genericRoutes = {
        val local = Vector(AiGenericRoute(LocalOllama, _binding("ollama", Vector(localmodel), localresult), "ollama", localtimeout))
        if (localonly) Some(local) else Some(local ++ Vector(AiGenericRoute(VerifiedDaily,
          _binding("openai", Vector(_terra, _astra), dailyresult), "openai", dailytimeout)) ++
          monthlyModel.map(model => AiGenericRoute(VerifiedComplimentaryMonthly,
            _binding("openai", Vector(model), "completed", monthly = true), "openai", 2000L)) ++
            prepaidmodel.map(model => AiGenericRoute(ProviderPrepaidCredit,
              _binding("openai", Vector(model), creditresult), "openai", 2000L)))
      }
      def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
          : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = fail("Expected a configured route")
    }

    def dispatch(purpose: String, level: String, allowclaude: Boolean = false, exactmodel: Option[String] = None,
        kind: String = "independent-review", free: Boolean = false, legacy: Boolean = false,
        allowcaller: Boolean = false, review: Option[java.util.function.Function[String, String]] = None,
        reject: Boolean = false, rejectLocal: Boolean = false, workTextSize: Int = 7,
        needsEvidence: Boolean = false, continueEvidence: Boolean = false,
        continuationRoute: String = "openai-daily", workOrder: Boolean = false, multibyte: Boolean = false,
        candidateRevision: String = "revision"): Consequence[AiRecordResponse] = {
      val prefix = s"textus.ai.work-routing.$kind.$purpose.$level"
      val settings = prepaidmodel.map(model => s"$prefix.openai-prepaid" -> _model(model)).toMap ++
        Option.when(disableone)(s"$prefix.openai-daily-1m" ->
          ConfigurationValue.ObjectValue(Map("enabled" -> ConfigurationValue.BooleanValue(false))))
      val configuration = Some(ResolvedConfiguration(Configuration(settings), ConfigurationTrace.empty))
      val profiles = AiProfileConfig.fromConfiguration(configuration)
      val provider = new TextusAiRunnerProvider(new Component() {}, profiles = profiles) {
        override private[runtime] def genericBinding: Option[AiBoundedRecordBinding] =
          Some(if (singleBinding) _binding("openai", Vector(_astra), dailyresult) else _routes)
        override private[runtime] def claudeStructuredC(request: AiRecordRequest)(using ExecutionContext): Consequence[AiRecordResponse] = {
          val operation = request.metadata("ai.task.operation")
          val model = request.metadata("ai.task.expected_model")
          if (operation == "execute") {
            calls.add(model)
            sends.add(model)
            claudeEfforts.add(request.metadata("ai.task.expected_effort"))
          }
          val observation = Json.obj("disposition" -> Json.fromString(if (operation == "preflight") "ready" else claudeResult),
            "program" -> Json.fromString("fixture-claude"), "model" -> Json.fromString(s"claude-$model-4-6"),
            "output" -> Json.obj("accepted" -> Json.True), "totalTokens" -> Json.fromInt(3))
          Consequence.success(AiRecordResponse(Record.data("observationJson" -> observation.noSpaces)))
        }
      }
      val runner = new TextusAiRunner(provider, SpiSelection(), profiles)
      val packet = _packet(if (multibyte && workTextSize >= 3) "界" + ("x" * (workTextSize - 3))
        else "x" * workTextSize, candidateRevision)
      val supplier: java.util.function.Supplier[Consequence[String]] = () => Consequence.success(if (review.nonEmpty) packet else "fixture")
      val wire = io.circe.parser.parse(s"""{"id":"work-routing","workIdentity":"work","resultIdentity":"result","contextAccess":"supplied-content",
        "workKind":"$kind","reasoning":"$level","requiredCapabilities":["structured-record"],"requiredTools":[],
        "maxLatencyMillis":5000,"budgetMicrounits":0,"maxOutputCharacters":1024,"maxInputBytes":100,"callerEligible":false}""").toOption.get
      val classified = if (legacy) wire else wire.mapObject { fields =>
        val basic = fields.add("executionClass", Json.fromString(level)).add("workPurpose", Json.fromString(purpose))
          .add("independenceRequired", Json.fromBoolean(kind == "independent-review"))
        if (review.nonEmpty) basic.add("maxInputBytes", Json.fromInt(524288))
        else basic.add("claudeAllowed", Json.fromBoolean(allowclaude))
      }
      val generic = classified.mapObject(fields => fields.add("routingPolicy",
        Json.fromString(if (workOrder && !free) "default-v1" else "verified-free-v1")))
      val pinned = exactmodel.fold(if (free) generic else classified)(value =>
        (if (free) generic else classified).mapObject(_.add("requestedModel", Json.fromString(value))))
      val request = if (allowcaller) pinned.mapObject(_.add("callerEligible", Json.True)
        .add("callerModel", Json.fromString(_sol))) else pinned
      val evaluator: java.util.function.Function[Record, Json] = _ =>
        if (needsEvidence) Json.obj("disposition" -> Json.fromString("needs-additional-context"))
        else if (reject || rejectLocal && calls.asScala.lastOption.contains("local"))
          Json.obj("disposition" -> Json.fromString("rejected"), "reason_id" -> Json.fromString("fixture-rejected"))
        else Json.obj("disposition" -> Json.fromString("accepted"))
      val contract = if (workOrder) AiDispatchContract.workOrderCapability
        else if (review.nonEmpty) AiDispatchContract.reviewCapability else "textus-ai.generic-dispatch.v1"
      val metadata = Map("ai.task.contract" -> contract,
        "ai.task.generic" -> (if (review.nonEmpty) generic.noSpaces else request.noSpaces)) ++
        review.map(_ => "ai.task.review" -> (if (continueEvidence)
          s"{\"candidateIdentity\":\"candidate\",\"candidateRevision\":\"revision\",\"evidenceContinuation\":\"evidence-1\",\"continuationRoute\":\"$continuationRoute\"}"
          else s"""{"candidateIdentity":"candidate","candidateRevision":"$candidateRevision"}"""))
      val properties = Vector(Property("textus-ai.generic-dispatch.encoder", supplier, None)) ++
        logdirectory.toVector.map(path => Property(ProviderRouteLog._directory_property, path, None)) ++
        review.toVector.flatMap(value => Vector(Property(AiDispatchContract.reviewOwnerProperty, value, None),
          Property(AiResultEvaluator.propertyName, evaluator, None)))
      runner.generateRecord(AiRecordRequest("", _schema, metadata = metadata, properties = properties))
    }

    def emptyPacketBytes: Int = _packet("", "revision").getBytes(java.nio.charset.StandardCharsets.UTF_8).length

    def dispatchWithClock(callback: java.util.function.Function[String, String], readNanos: () => Long): AiGenericTaskOutcome = {
      import AiDispatchContract.{RequestId, ReviewCandidate, ReviewStateOwner, WorkId}
      val work = AiWorkRouting.classifyC(WorkKind.ProgramRepair, Purpose.TestFailure, StandardWork,
        independenceRequired = false).TAKE
      val request = AiGenericTaskRequest("deadline-request", "deadline-work", "deadline-result",
        AiGenericContextAccess.SuppliedContent, StandardWork.id, _schema.toJsonStringC.TAKE,
        Set("structured-record"), Set.empty, 5000L, 0L, 1024, 524288, None, None, None, false,
        Some(WorkKind.ProgramRepair.wire))
      val owner = new AiReviewRun(RequestId(request.id), WorkId(request.workIdentity), ReviewCandidate("candidate", "revision"),
        ReviewStateOwner._read_carrier(callback).get, None, None, workOrder = true)
      AiTaskRunner._run_generic_with_schema_c(request,
        _ => Consequence.success(AiTaskPackage("reference", "fixture", _packet("deadline", "revision"))), Some(_routes), None,
        Some(WorkKind.ProgramRepair), readNanos = readNanos, workRouting = Some(AiWorkRouting._resolve_c(work, None).TAKE),
        review = Some(owner))
    }

    private def _packet(work: String, revision: String): String = Json.obj(
      "requestId" -> Json.fromString("work-routing"), "workIdentity" -> Json.fromString("work"),
      "candidateIdentity" -> Json.fromString("candidate"), "candidateRevision" -> Json.fromString(revision),
      "work" -> Json.fromString(work), "acceptance" -> Json.obj(), "evidence" -> Json.arr(),
      "outputShape" -> io.circe.parser.parse(_schema.toJsonStringC.TAKE).toOption.get).noSpaces

    def run(purpose: String, level: String, allowclaude: Boolean = false, kind: String = "independent-review",
        free: Boolean = false, legacy: Boolean = false): AiRecordResponse =
      dispatch(purpose, level, allowclaude, kind = kind, free = free, legacy = legacy).TAKE
  }
}
