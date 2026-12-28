package org.simplemodeling.textus.ai.runtime

import java.nio.file.Files
import java.net.URLClassLoader
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.TimeUnit
import io.circe.parser.parse
import org.goldenport.Consequence
import org.goldenport.cncf.component.Component
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.spi.{SpiContract, SpiSelection}
import org.goldenport.cncf.spi.ai.runner.{AiRecordRequest, AiRunner}
import org.goldenport.protocol.Property
import org.goldenport.record.Record
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import scala.jdk.CollectionConverters.*

private[runtime] object IsolatedAiResultEvaluatorFixture {
  def property: Property = AiResultEvaluator.property { answer =>
    if (answer.getString("answer").contains("local-answer")) AiResultEvaluation.Rejected("provider-http-timeout")
    else AiResultEvaluation.Accepted
  }
}

final class AiResultEvaluationRoutingSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  import AiGenericRouteKind.*
  import AiResultEvaluation.*

  private final class Fixture(val daily: String, val local: String = "local-answer",
      val localMillis: Long = 0L, val creditMillis: Long = 60000L, val totalMillis: Long = 240000L,
      val legacy: Boolean = false) {
    val clock = new AtomicLong()
    val calls = new java.util.concurrent.ConcurrentLinkedQueue[(AiGenericRouteKind, Long)]()
    val settlements = new java.util.concurrent.ConcurrentLinkedQueue[AiGenericRouteKind]()

    def advance(millis: Long): Unit = { clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis)); () }

    private def _route(kind: AiGenericRouteKind, model: String, response: String, timeout: Long): AiGenericRoute = {
      val provider = if (kind == LocalOllama) "ollama" else "openai"
      val basis = kind match {
        case VerifiedDaily => Some("verified-daily-reservation")
        case ProviderPrepaidCredit => Some("provider-prepaid-balance")
        case VerifiedComplimentaryMonthly => Some("verified-promotional-credit-reservation")
        case LocalOllama => None
      }
      val routebinding = new AiBoundedRecordBinding {
        val limits = AiBoundedRecordLimits(240000L, 0L, 1024)
        def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
          val candidate = AiTaskCandidate(provider, model, request.requiredCapabilities, Set.empty, Some(1), 1, request, Some(0))
          val invoker = new AiTaskInvoker {
            def preflight(r: AiTaskRequest, c: AiTaskCandidate) =
              Right(AiTaskInvocationCapability(r, c, 100, 1024, 0, r.maxLatencyMillis, true, true, true))
            def invoke(r: AiTaskRequest, c: AiTaskCandidate): AiTaskDispatch = fail("Missing bound deadline")
            override private[ai] def takeTerminalExhaustion(r: AiTaskRequest, c: AiTaskCandidate) =
              Option.when(kind == VerifiedDaily && response == "exhausted")(
                AiTaskPreDispatchExhaustion(provider, model, "openai-daily-group-2", "fixture", "fixture", 0))
            override private[ai] def dispatchAfterPreflight(r: AiTaskRequest, c: AiTaskCandidate, d: AiTaskDeadline): AiTaskDispatch = {
              calls.add(kind -> r.maxLatencyMillis)
              val initial = AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown)
              if (response == "exhausted") AiTaskDispatch.Declined("daily exhausted", initial)
              else {
                if (kind == VerifiedDaily) {
                  d.selectGroup(AiTaskGroupEvidence("group", "allocation", "external", 0))
                  d.recordDailyReservation()
                }
                d.beginDispatch(initial.copy(reservationBasis = basis)) shouldBe true
                if (kind == LocalOllama) advance(localMillis)
                response match {
                  case "timeout" => AiTaskDispatch.Uncertain("provider-http-timeout", initial)
                  case "uncertain" => AiTaskDispatch.Uncertain("fixture uncertain", initial)
                  case "provider-failed" => AiTaskDispatch.Failed("fixture provider failure", initial)
                  case _ =>
                    settlements.add(kind)
                    val usage = if (kind == VerifiedDaily) AiTaskUsage.DailyReservation(Some(7), settled = true)
                      else AiTaskUsage.Measured(7, Some(0))
                    val receipt = AiTaskReceipt(Some(provider), Some(model), Some("fixture-receipt"), None, usage, basis)
                    AiTaskDispatch.Completed(
                      if (response == "invalid") Record.dataAuto("answer" -> 7) else Record.dataAuto("answer" -> response), receipt)
                }
              }
            }
          }
          Consequence.success(Vector(candidate) -> invoker)
        }
      }
      AiGenericRoute(kind, routebinding, provider, timeout)
    }

    val binding: AiBoundedRecordBinding = if (legacy) _route(VerifiedDaily, "daily-model", daily, 60000L).binding
    else new AiBoundedRecordBinding {
      val limits = AiBoundedRecordLimits(240000L, 0L, 1024)
      override private[ai] val routeTotalTimeoutMillis = Some(totalMillis)
      override private[ai] val genericRoutes = Some(Vector(
        _route(LocalOllama, "local-model", local, 90000L),
        _route(VerifiedDaily, "daily-model", daily, 60000L),
        _route(ProviderPrepaidCredit, "credit-model", "credit-answer", creditMillis)))
      def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
          : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = fail("Expected configured routes")
    }
  }

  private val _schema = Record.dataAuto("type" -> "object",
    "properties" -> Record.dataAuto("answer" -> Record.dataAuto("type" -> "string")), "required" -> Vector("answer"))
  private val _evaluator: AiResultEvaluator = answer =>
    if (answer.getString("answer").contains("local-answer")) Rejected("not-useful") else Accepted

  private def _clocked(fixture: Fixture, caller: Long, evaluationmillis: Long = 0L)
      (using ExecutionContext): AiGenericTaskOutcome = {
    val schema = AiStructuredOutputSchema.fromRecordC(_schema).TAKE
    val request = AiGenericTaskRequest("clock-fixture", "work", "result", AiGenericContextAccess.SuppliedContent,
      "simple-work", _schema.toJsonStringC.TAKE, Set("structured-record"), Set.empty, caller, 0L, 1024, 100,
      None, None, None, false, Some("review"))
    val encoder: AiGenericTaskEncoder = value =>
      Consequence.success(AiTaskPackage(value.workIdentity, value.resultIdentity, "fixture-input"))
    val evaluator: AiResultEvaluator = _ => {
      fixture.advance(evaluationmillis)
      Accepted
    }
    AiTaskRunner._run_generic_with_schema_c(request, encoder, Some(fixture.binding), Some(schema), None,
      evaluator = Some(evaluator), readNanos = () => fixture.clock.get())
  }

  "Generic result evaluation" should {
    "retain rejected records and accounting through the real runner property boundary" in {
      Given("local, daily and prepaid fixtures and a caller opt-in")
      given ExecutionContext = ExecutionContext.create()
      val fixture = new Fixture("daily-answer")
      val root = Files.createTempDirectory("textus-evaluated-route-log")
      val git = Files.createDirectory(root.resolve(".git"))
      val directory = root.resolve("target")
      try {
        When("a caller in a separate component loader rejects the local result and accepts the daily result")
        val fixturemodule = IsolatedAiResultEvaluatorFixture.getClass
        val evaluatorclass = classOf[AiResultEvaluator]
        val urls = Array(fixturemodule, evaluatorclass).map(_.getProtectionDomain.getCodeSource.getLocation)
        val loader = new URLClassLoader(urls, evaluatorclass.getClassLoader) {
          override def loadClass(name: String, resolve: Boolean): Class[?] = synchronized {
            if (name == fixturemodule.getName || name.startsWith(evaluatorclass.getName) ||
                name.startsWith(classOf[AiResultEvaluation].getName)) {
              val loaded = Option(findLoadedClass(name)).getOrElse(findClass(name))
              if (resolve) resolveClass(loaded)
              loaded
            } else super.loadClass(name, resolve)
          }
        }
        val response = scala.util.Using.resource(loader) { isolated =>
          isolated.loadClass(evaluatorclass.getName) should not be evaluatorclass
          val module = isolated.loadClass(fixturemodule.getName)
          val instance = module.getField("MODULE$").get(null)
          val carrier = module.getMethod("property").invoke(instance).asInstanceOf[Property]
          _response(fixture, None, directory = Some(directory), carrier = Some(carrier))
        }
        val envelope = parse(response.metadata("ai.task.route_attempts")).toOption.get.hcursor
        val attempts = envelope.downField("attempts").focus.get.asArray.get.map(_.hcursor)

        Then("the original rejected answer, stable reason, settled receipt and attempt identity accompany the accepted answer")
        response.metadata("ai.task.disposition") shouldBe "api-completed"
        response.record.getString("answer") shouldBe Some("daily-answer")
        attempts.map(_.get[String]("disposition").toOption.get) shouldBe Vector("failed", "completed")
        val rejected = attempts.head.downField("evaluation")
        rejected.get[String]("reason_id").toOption shouldBe Some("provider-http-timeout")
        rejected.downField("answer").get[String]("answer").toOption shouldBe Some("local-answer")
        rejected.get[Long]("elapsed_millis").toOption.get should be >= 0L
        attempts.head.downField("receipt").get[String]("ai.provider.http.request-id").toOption shouldBe Some("fixture-receipt")
        attempts.last.downField("receipt").get[String]("ai.usage.settlement_status").toOption shouldBe Some("settled")
        envelope.get[String]("active_attempt_id") shouldBe attempts.last.get[String]("attempt_id")
        fixture.settlements.asScala.toVector shouldBe Vector(LocalOllama, VerifiedDaily)
        ProviderRouteLog.awaitWrites(5000) shouldBe true
        val rows = Files.readString(directory.resolve("provider-routing.jsonl"))
        rows should not include "local-answer"
        rows should not include "provider-http-timeout"
        rows should include ("effective_timeout_millis")
        rows should include (attempts.head.get[String]("attempt_id").toOption.get)
      } finally {
        Files.deleteIfExists(directory.resolve("provider-routing.jsonl"))
        Files.deleteIfExists(directory)
        Files.deleteIfExists(git)
        Files.deleteIfExists(root)
      }
    }

    "separate business rejection, additional context, evaluator failure and uncertain provider results" in {
      Given("a different return or evaluation at the provider boundary for each scenario")
      given ExecutionContext = ExecutionContext.create()
      val cases: Vector[(String, String, Option[AiResultEvaluator], Boolean, String, Vector[AiGenericRouteKind])] = Vector(
        ("local-answer", "daily-answer", Some(_ => Rejected("reject")), false, "no-usable-answer", Vector(LocalOllama, VerifiedDaily)),
        ("local-answer", "exhausted", Some(_ => Rejected("reject")), false, "no-usable-answer",
          Vector(LocalOllama, VerifiedDaily, ProviderPrepaidCredit)),
        ("local-answer", "exhausted", Some(_evaluator), false, "api-completed", Vector(LocalOllama, VerifiedDaily, ProviderPrepaidCredit)),
        ("local-answer", "exhausted", Some(_evaluator), true, "no-usable-answer", Vector(LocalOllama, VerifiedDaily)),
        ("local-answer", "uncertain", Some(_evaluator), false, "api-uncertain", Vector(LocalOllama, VerifiedDaily)),
        ("local-answer", "daily-answer", Some(_ => NeedsAdditionalContext), false, "needs-additional-context", Vector(LocalOllama)),
        ("local-answer", "daily-answer", Some(_ => throw new IllegalArgumentException("fixture-private-message")),
          false, "evaluation-failed", Vector(LocalOllama)),
        ("local-answer", "daily-answer", None, false, "api-completed", Vector(LocalOllama)),
        ("invalid", "daily-answer", Some(answer => { answer.getString("answer") shouldBe Some("daily-answer"); Accepted }),
          false, "api-completed", Vector(LocalOllama, VerifiedDaily)),
        ("provider-failed", "daily-answer", Some(_evaluator), false, "api-completed", Vector(LocalOllama, VerifiedDaily)))
      cases.foreach { case (local, daily, evaluator, verified, status, routes) =>
        val fixture = new Fixture(daily, local)
        When(s"the caller receives $status")
        val response = _response(fixture, evaluator, verified)
        Then("only the admitted routes run and the outcome remains distinguishable")
        response.metadata("ai.task.disposition") shouldBe status
        fixture.calls.asScala.toVector.map(_._1) shouldBe routes
        if (status == "needs-additional-context") response.record.getString("answer") shouldBe Some("local-answer")
        if (status == "evaluation-failed") {
          fixture.settlements.asScala.toVector shouldBe Vector(LocalOllama)
          response.metadata("ai.task.route_attempts") should include ("java.lang.IllegalArgumentException")
          response.metadata("ai.task.route_attempts") should not include "fixture-private-message"
        }
      }
    }

    "use the local, total and credit budgets with a deterministic provider clock" in {
      Given("fake providers with controlled elapsed time and an overall 240-second limit")
      given ExecutionContext = ExecutionContext.create()
      val slow = new Fixture("daily-answer", localMillis = 31000L)
      val fallback = new Fixture("daily-answer", "timeout", 90000L)
      val ended = new Fixture("daily-answer", "timeout", 32000L)
      val hostcap = new Fixture("daily-answer", "timeout", 41000L, totalMillis = 41000L)
      val credit = new Fixture("exhausted", "provider-failed", creditMillis = 47000L)
      When("the fake clock advances through the different deadline boundaries")
      val completed = _clocked(slow, 240000L, 700L)
      val continued = _clocked(fallback, 240000L)
      _clocked(ended, 32000L)
      _clocked(hostcap, 240000L)
      _clocked(credit, 240000L)
      Then("a result can finish past 30 seconds and a full local timeout still leaves the daily budget")
      completed.routeAttempts.map(_.elapsedMillis) shouldBe Vector(31000L)
      completed.routeAttempts.head.evaluation.map(_.elapsedMillis) shouldBe Some(700L)
      continued.routeAttempts.map(_.outcome) shouldBe Vector("declined", "completed")
      fallback.calls.asScala.toVector shouldBe Vector(LocalOllama -> 90000L, VerifiedDaily -> 60000L)
      And("an earlier total limit prevents another send, and eligible credit uses its own configured limit")
      ended.calls.asScala.toVector shouldBe Vector(LocalOllama -> 32000L)
      hostcap.calls.asScala.toVector shouldBe Vector(LocalOllama -> 41000L)
      credit.calls.asScala.toVector.last shouldBe (ProviderPrepaidCredit -> 47000L)
    }

    "stop after an unconfirmed effect in a legacy single binding even when the caller is eligible" in {
      Given("a legacy daily binding whose provider outcome cannot be confirmed")
      given ExecutionContext = ExecutionContext.create()
      val fixture = new Fixture("uncertain", legacy = true)
      val original = new Fixture("uncertain", legacy = true)
      When("a caller that could execute the task submits the request with and without an evaluator")
      val opted = _response(fixture, Some(_evaluator), callereligible = true)
      val previous = _response(original, None, callereligible = true)
      Then("the opted-in request surfaces uncertainty and the legacy request retains its caller fallback")
      opted.metadata("ai.task.disposition") shouldBe "api-uncertain"
      previous.metadata("ai.task.disposition") shouldBe "caller-execution"
    }

    "retain the exact model rule for raw strategic requests that opt in to schema-based evaluation" in {
      Given("a raw strategic design request that specifies the wrong model")
      given ExecutionContext = ExecutionContext.create()
      val fixture = new Fixture("daily-answer")
      When("the caller supplies a result evaluator")
      val response = _response(fixture, Some(_evaluator), strategic = true)
      Then("dispatch is refused before any provider invocation")
      response.metadata("ai.task.reason") shouldBe "strategic design requires exact gpt-6-astra"
      fixture.calls.asScala shouldBe empty
    }
  }

  private def _response(fixture: Fixture, evaluator: Option[AiResultEvaluator], verified: Boolean = false,
      directory: Option[java.nio.file.Path] = None, callereligible: Boolean = false, carrier: Option[Property] = None,
      strategic: Boolean = false)
      (using ExecutionContext) = {
    val provider = new TextusAiRunnerProvider(new Component() {}) {
      override private[runtime] def genericBinding: Option[AiBoundedRecordBinding] = Some(fixture.binding)
    }
    val selection = SpiSelection()
    val capability = SpiContract(AiResultEvaluator.capability, classOf[AiRunner])
    provider.supports(capability, selection) shouldBe true
    val runner = provider.provide(capability, selection).TAKE
    val supplier: java.util.function.Supplier[Consequence[String]] = () => Consequence.success("fixture-input")
    val properties = Vector(Property("textus-ai.generic-dispatch.encoder", supplier, None)) ++
      evaluator.map(AiResultEvaluator.property) ++ carrier ++
      directory.map(Property(ProviderRouteLog._directory_property, _, None))
    val routing = if (verified) ""","thinkingModel":"independent-technical-review","routingPolicy":"verified-free-v1"""" else ""
    val model = if (strategic) ""","requestedModel":"gpt-5.6-terra","workKind":"strategic-design"""" else ""
    val generic = s"""{"id":"eval-fixture","workIdentity":"work","resultIdentity":"result","contextAccess":"supplied-content",
      "reasoning":"simple-work","requiredCapabilities":["structured-record"],"requiredTools":[],"maxLatencyMillis":5000,
      "budgetMicrounits":0,"maxOutputCharacters":1024,"maxInputBytes":100,"callerEligible":$callereligible$routing$model}"""
    runner.generateRecord(AiRecordRequest("", _schema, properties = properties, metadata = Map(
      "ai.task.contract" -> "textus-ai.generic-dispatch.v1", "ai.task.generic" -> generic))).TAKE
  }
}
