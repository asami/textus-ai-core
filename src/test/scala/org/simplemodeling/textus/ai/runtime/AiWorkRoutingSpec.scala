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
      claude.run("design", "advanced-thinking", allowclaude = true).model shouldBe Some("claude-opus-4-6")
      uncertain.run("design", "advanced-thinking", allowclaude = true).metadata("ai.task.disposition") shouldBe "api-uncertain"
      forbidden.dispatch("design", "advanced-thinking").isSuccess shouldBe false
      forbiddenexact.dispatch("design", "advanced-thinking", exactmodel = Some(_terra)).isSuccess shouldBe false
      unavailable.run("design", "advanced-thinking").metadata("ai.task.disposition") shouldBe "api-declined"
      Then("the forbidden model never appears in a dispatch and the permitted outcomes are attributable")
      credit.calls.asScala.toVector shouldBe Vector("local", _astra, _sol)
      claude.calls.asScala.toVector shouldBe Vector("local", _astra, _sol, "opus")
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
      design.run("step-strategy", "advanced-thinking", kind = "strategic-design", allowclaude = true).model shouldBe Some("claude-opus-4-6")
      free.run("integration", "advanced-thinking", allowclaude = true, free = true).metadata("ai.task.disposition") shouldBe "api-declined"
      legacy.run("unused", "standard-work", legacy = true).metadata("ai.task.execution_class") shouldBe "advanced-thinking"
      Then("only the authorized models and routes were invoked")
      repair.calls.asScala.toVector shouldBe Vector("local", _terra)
      design.calls.asScala.toVector shouldBe Vector(_astra, "opus")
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
      selected.cell(Destination.Claude) shouldBe Cell.Model("opus", "provider-default")
      selected.cell(Destination.DailyTenMillion) shouldBe Cell.Model(_terra, "provider-default")
      AiWorkRouting._resolve_c(merge, config).TAKE.cell(Destination.Claude) shouldBe Cell.Model("sonnet", "provider-default")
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
  }

  private def _model(model: String): ConfigurationValue =
    ConfigurationValue.ObjectValue(Map("enabled" -> ConfigurationValue.BooleanValue(true),
      "model" -> ConfigurationValue.StringValue(model), "effort" -> ConfigurationValue.StringValue("provider-default")))

  private def _configuration(cell: String, value: ConfigurationValue): Option[ResolvedConfiguration] =
    Some(ResolvedConfiguration(Configuration(Map(s"textus.ai.work-routing.$cell" -> value)), ConfigurationTrace.empty))

  private final class Fixture(localresult: String = "declined", dailyresult: String = "completed",
      exhausted: Set[String] = Set.empty, prepaidmodel: Option[String] = None, creditresult: String = "completed",
      claudeResult: String = "completed", singleBinding: Boolean = false, disableone: Boolean = false,
      machinelimit: Set[String] = Set.empty)
      (using ExecutionContext) {
    val calls = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    private val _unknown = AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown)
    private val _output = Record.dataAuto("accepted" -> true)
    private val _schema = Record.dataAuto("type" -> "object")

    private def _binding(provider: String, models: Vector[String], state: String): AiBoundedRecordBinding =
      new AiBoundedRecordBinding {
        val limits = AiBoundedRecordLimits(5000L, 0L, 4096)
        def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
          val candidates = models.map(model => AiTaskCandidate(provider, model, Set("structured-record"),
            Set.empty, Some(1L), 1L, request, Some(0L)))
          val invoker = new AiTaskInvoker {
            def preflight(request: AiTaskRequest, candidate: AiTaskCandidate) =
              Right(AiTaskInvocationCapability(request, candidate, 100, 1024, 0, request.maxLatencyMillis, true, true, true))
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
              val pool = Option.when(request.requiresVerifiedDaily)(if (candidate.model == _astra) _one else _ten)
              val basis = pool.map(_ => "verified-daily-reservation").orElse(
                Option.when(request.allowanceMode == AiTaskAllowanceMode.ProviderPrepaidCredit)("provider-prepaid-balance"))
              if (exhausted(candidate.model) || machinelimit(candidate.model) || state == "declined")
                AiTaskDispatch.Declined("fixture-decline", _unknown)
              else {
                pool.foreach { value =>
                  deadline.selectGroup(AiTaskGroupEvidence(value, "fixture", "fixture", 0L))
                  deadline.recordDailyReservation()
                }
                deadline.beginDispatch(_unknown.copy(reservationBasis = basis)) shouldBe true
                val receipt = AiTaskReceipt(Some(provider), Some(candidate.model), Some("fixture-receipt"), None,
                  AiTaskUsage.Measured(3L, None), basis, modelGroup = pool)
                deadline.observeReceipt(receipt)
                if (state == "uncertain") AiTaskDispatch.Uncertain("fixture-unknown", receipt)
                else AiTaskDispatch.Completed(_output, receipt)
              }
            }
          }
          Consequence.success(candidates -> invoker)
        }
      }

    private val _routes = new AiBoundedRecordBinding {
      val limits = AiBoundedRecordLimits(5000L, 0L, 4096)
      override private[ai] def genericRoutes = Some(Vector(
        AiGenericRoute(LocalOllama, _binding("ollama", Vector("local"), localresult), "ollama", 2000L),
        AiGenericRoute(VerifiedDaily, _binding("openai", Vector(_terra, _astra), dailyresult), "openai", 2000L)
      ) ++ prepaidmodel.map(model => AiGenericRoute(ProviderPrepaidCredit, _binding("openai", Vector(model), creditresult), "openai", 2000L)))
      def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
          : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = fail("Expected a configured route")
    }

    def dispatch(purpose: String, level: String, allowclaude: Boolean = false, exactmodel: Option[String] = None,
        kind: String = "independent-review", free: Boolean = false, legacy: Boolean = false,
        allowcaller: Boolean = false): Consequence[AiRecordResponse] = {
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
          if (operation == "execute") calls.add(model)
          val observation = Json.obj("disposition" -> Json.fromString(if (operation == "preflight") "ready" else claudeResult),
            "program" -> Json.fromString("fixture-claude"), "model" -> Json.fromString(s"claude-$model-4-6"),
            "output" -> Json.obj("accepted" -> Json.True), "totalTokens" -> Json.fromInt(3))
          Consequence.success(AiRecordResponse(Record.data("observationJson" -> observation.noSpaces)))
        }
      }
      val runner = new TextusAiRunner(provider, SpiSelection(), profiles)
      val supplier: java.util.function.Supplier[Consequence[String]] = () => Consequence.success("fixture")
      val wire = io.circe.parser.parse(s"""{"id":"work-routing","workIdentity":"work","resultIdentity":"result","contextAccess":"supplied-content",
        "workKind":"$kind","reasoning":"$level","requiredCapabilities":["structured-record"],"requiredTools":[],
        "maxLatencyMillis":5000,"budgetMicrounits":0,"maxOutputCharacters":1024,"maxInputBytes":100,"callerEligible":false}""").toOption.get
      val classified = if (legacy) wire else wire.mapObject(_.add("executionClass", Json.fromString(level))
        .add("workPurpose", Json.fromString(purpose)).add("independenceRequired", Json.fromBoolean(kind == "independent-review"))
        .add("claudeAllowed", Json.fromBoolean(allowclaude)))
      val generic = classified.mapObject(fields => fields.add("routingPolicy", Json.fromString("verified-free-v1")))
      val pinned = exactmodel.fold(if (free) generic else classified)(value =>
        (if (free) generic else classified).mapObject(_.add("requestedModel", Json.fromString(value))))
      val request = if (allowcaller) pinned.mapObject(_.add("callerEligible", Json.True)
        .add("callerModel", Json.fromString(_sol))) else pinned
      runner.generateRecord(AiRecordRequest("", _schema,
        metadata = Map("ai.task.contract" -> "textus-ai.generic-dispatch.v1", "ai.task.generic" -> request.noSpaces),
        properties = Vector(Property("textus-ai.generic-dispatch.encoder", supplier, None))))
    }

    def run(purpose: String, level: String, allowclaude: Boolean = false, kind: String = "independent-review",
        free: Boolean = false, legacy: Boolean = false): AiRecordResponse =
      dispatch(purpose, level, allowclaude, kind = kind, free = free, legacy = legacy).TAKE
  }
}
