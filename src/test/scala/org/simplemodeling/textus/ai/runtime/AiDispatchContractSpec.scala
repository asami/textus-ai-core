package org.simplemodeling.textus.ai.runtime

import io.circe.Json
import org.goldenport.Consequence
import org.goldenport.cncf.component.Component
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.spi.SpiSelection
import org.goldenport.cncf.spi.ai.runner.AiRecordRequest
import org.goldenport.configuration.{Configuration, ConfigurationTrace, ConfigurationValue, ResolvedConfiguration}
import org.goldenport.datatype.ExternalId
import org.goldenport.protocol.Property
import org.goldenport.record.Record
import org.simplemodeling.textus.ai.provider.openai.OpenAiBoundedRequest
import org.simplemodeling.textus.ai.provider.openai.{OpenAiBoundedTaskInvoker, OpenAiCreditGrant, OpenAiCreditGrantVerifier, OpenAiGroupAllocationVerifier, OpenAiLedgerBackedAllowance, OpenAiRequestSizingVerifier, OpenAiRuntimeConfig}
import org.goldenport.cncf.datastore.sql.SqlDataStore
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import scala.concurrent.duration.*

/*
 * @since   Dec.  2, 2026
 * @version Dec. 14, 2026
 * @author  ASAMI, Tomoharu
 */
final class AiDispatchContractSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  import AiDispatchContract.*

  "The typed generic AI contract" should {
    "fail closed on malformed review owner replies and retain the bound route" in {
      Given("a cross-CAR callback and an exact external review binding")
      val messages = new java.util.concurrent.ConcurrentLinkedQueue[Json]()
      val function: java.util.function.Function[String, String] = value => {
        val json = io.circe.parser.parse(value).toOption.get
        messages.add(json)
        if (json.hcursor.get[String]("operation").contains("admit")) "{\"admitted\":true}"
        else "{\"recorded\":true}"
      }
      val owner = ReviewStateOwner._read_carrier(function).get
      val binding = ReviewExternalBinding(RequestId("request"), WorkId("work"), ReviewCandidate("candidate", "revision"),
        Route.OpenAiDaily, ConcreteModelId("gpt-6-astra"), AttemptId("attempt"), None)
      When("the owner admits and records the attempt")
      owner.admit(binding).toOption shouldBe Some(true)
      owner.observe(binding, ReviewExternalDisposition.Uncertain, None).isSuccess shouldBe true
      Then("the callback receives the exact binding")
      val values = messages.toArray.toVector.map(_.asInstanceOf[Json].hcursor)
      values.head.get[String]("route").toOption shouldBe Some("openai-daily")
      values.head.get[String]("candidate_revision").toOption shouldBe Some("revision")
      values.last.get[String]("disposition").toOption shouldBe Some("uncertain")

      Given("callbacks that return an explicit refusal and a malformed acknowledgement")
      val refused: java.util.function.Function[String, String] = _ => "{\"admitted\":false}"
      val malformed: java.util.function.Function[String, String] = _ => "{\"admitted\":true,\"extra\":true}"
      When("the dispatcher interprets the owner replies")
      val rejection = ReviewStateOwner._admit(ReviewStateOwner._read_carrier(refused).get, binding)
      val invalid = ReviewStateOwner._admit(ReviewStateOwner._read_carrier(malformed).get, binding)
      Then("neither reply admits execution, and a malformed reply is an admission error")
      rejection shouldBe Left("review-state-admission-refused")
      invalid shouldBe Left("review-state-admission-error")
    }

    "return a versioned assignment resolution across the record boundary" in {
      Given("an isolated home with a family override and no provider launch")
      val home = java.nio.file.Files.createTempDirectory("textus-assignment-record")
      val directory = java.nio.file.Files.createDirectories(home.resolve(".textus"))
      java.nio.file.Files.writeString(directory.resolve("config.json"),
        """{"textus":{"ai":{"model-families":{"astra":"fixture-astra"}}}}""")
      def _call_(json: Json) = AiAssignmentResolutionProtocol.runC(
        AiRecordRequest("", Record.empty, metadata = Map(
          "ai.task.contract" -> AiModelFamilyProfile.assignmentCapability,
          "ai.task.assignment" -> json.noSpaces)), home)
      val input = Json.obj("family" -> Json.fromString("astra"), "effort" -> Json.fromString("high"),
        "availability" -> Json.fromString("available"))
      When("a consumer receives the response metadata through a JSON wire fixture")
      val metadata = _call_(input).toOption.get.metadata
      val wire = Json.obj("metadata" -> Json.obj(metadata.toSeq.map { case (key, value) =>
        key -> Json.fromString(value)
      }*)).noSpaces
      def _decode_(wire: String) = for {
        json <- io.circe.parser.parse(wire)
        cursor = json.hcursor.downField("metadata")
        contract <- cursor.get[String]("ai.task.contract")
        kind <- cursor.get[String]("ai.task.selection_kind")
        family <- cursor.get[String]("ai.task.caller_family")
        source <- cursor.get[String]("ai.task.caller_family_source")
        revision <- cursor.get[String]("ai.task.caller_family_revision")
        model <- cursor.get[String]("ai.task.caller_model")
        effort <- cursor.get[String]("ai.task.caller_effort")
        availability <- cursor.get[String]("ai.task.caller_model_availability")
      } yield (contract, kind, family, source, revision, model, effort, availability)
      Then("a consumer decoder retains the contract, family, provenance and independent effort")
      _decode_(wire) shouldBe Right((AiModelFamilyProfile.assignmentCapability, "explicit", "astra", "home-json",
        "textus-ai.model-families.v1", "fixture-astra", "high", "available"))
      val missing = Json.obj("metadata" -> Json.obj(metadata.toSeq.filterNot(_._1 == "ai.task.caller_model")
        .map { case (key, value) => key -> Json.fromString(value) }*)).noSpaces
      _decode_(missing).isLeft shouldBe true
      _call_(input.mapObject(_.add("family", Json.fromString("unknown")))).isSuccess shouldBe false
      _call_(input.mapObject(_.add("effort", Json.fromString("unknown")))).isSuccess shouldBe false
      _call_(input.mapObject(_.add("availability", Json.fromString("unknown-value")))).isSuccess shouldBe false
      val unavailable = _call_(input.mapObject(_.add("availability", Json.fromString("unavailable")))).toOption.get
      unavailable.metadata("ai.task.caller_model_availability") shouldBe "unavailable"
      unavailable.metadata("ai.task.caller_model") shouldBe "fixture-astra"
      And("the component SPI exposes the same record contract")
      given ExecutionContext = ExecutionContext.create()
      val provider = new TextusAiRunnerProvider(new Component() {})
      val contract = org.goldenport.cncf.spi.SpiContract(AiModelFamilyProfile.assignmentCapability,
        classOf[org.goldenport.cncf.spi.ai.runner.AiRunner])
      provider.supports(contract, SpiSelection()) shouldBe true
      val runner = provider.provide(contract, SpiSelection()).toOption.get
      val property = "user.home"
      val previous = Option(System.getProperty(property))
      try {
        System.setProperty(property, home.toString)
        val response = runner.generateRecord(AiRecordRequest("", Record.empty, metadata = Map(
          "ai.task.contract" -> AiModelFamilyProfile.assignmentCapability,
          "ai.task.assignment" -> input.noSpaces))).toOption.get
        response.metadata shouldBe metadata
      } finally previous.fold(System.clearProperty(property))(System.setProperty(property, _))
    }

    "retain caller selection separately from an observed Codex launch without invoking a provider" in {
      import java.nio.file.{Files, Path}
      import scala.jdk.CollectionConverters.*
      given ExecutionContext = ExecutionContext.create()
      val checkout = Files.createTempDirectory(Path.of("target"), "codex-caller-routing-").toAbsolutePath
      val marker = Files.createDirectory(checkout.resolve(".git"))
      val directory = checkout.resolve("target")
      val path = directory.resolve("provider-routing.jsonl")
      val provider = new TextusAiRunnerProvider(new Component() {})
      val runner = new TextusAiRunner(provider, SpiSelection(), callerObservation = true)
      val selection = CodexCallerObservationProtocol.Selection("gpt-6.1-terra", "high", "textus-ai")
      val launch = CodexCallerObservationProtocol.Launch("gpt-6.1-terra", "high", "/root/fixture-worker")
      val cases = Vector("ordered-review:101" -> "fixture-session:ordered-review:101",
        "ordered-repair:669" -> "fixture-session:ordered-validation:666:validation",
        "ordered-review:102" -> "fixture-session:ordered-review:102")
      def _record_(value: CodexCallerObservationProtocol.Observation) = runner.generateRecord(
        AiRecordRequest("", Record.empty, metadata = Map(
          "ai.task.contract" -> CodexCallerObservationProtocol.contract, "ai.task.codex-observation" -> value.json.noSpaces),
          properties = Vector(Property(ProviderRouteLog._directory_property, directory, None))))
      try {
        cases.zipWithIndex.foreach { case ((continuation, opportunity), index) =>
          val selected = CodexCallerObservationProtocol.Observation("fixture-session", opportunity, continuation,
            "caller-selected", selection, None)
          _record_(selected).toOption.get.metadata("ai.task.disposition") shouldBe "recorded"
          if (index < 2) {
            val returned = selected.copy(event = "caller-result-admitted", confirmedLaunch = Some(launch))
            _record_(returned).isSuccess shouldBe true
            _record_(returned.copy(confirmedLaunch = Some(launch.copy(effort = "low")))).isSuccess shouldBe false
          }
        }
        val events = Files.readAllLines(path).asScala.toVector.map(line =>
          io.circe.parser.parse(line).toOption.get.hcursor)
        events.size shouldBe 5
        cases.zipWithIndex.foreach { case ((continuation, opportunity), index) =>
          val rows = events.filter(_.get[String]("request_id").contains(opportunity))
          all(rows.map(_.get[String]("opportunityId").toOption.get)) shouldBe opportunity
          all(rows.map(_.get[String]("work_identity").toOption.get)) shouldBe continuation
          all(rows.map(_.get[String]("route").toOption.get)) shouldBe "codex-caller"
          val selected = rows.head
          selected.downField("selection").get[String]("model").toOption shouldBe Some("gpt-6.1-terra")
          selected.downField("selection").get[String]("effort").toOption shouldBe Some("high")
          selected.downField("selection").get[String]("source").toOption shouldBe Some("textus-ai")
          selected.downField("confirmedLaunch").succeeded shouldBe false
          if (index < 2) {
            rows.size shouldBe 2
            rows.last.downField("confirmedLaunch").get[String]("executor").toOption shouldBe Some("/root/fixture-worker")
          } else rows.size shouldBe 1
        }
      } finally {
        Files.deleteIfExists(path)
        Files.deleteIfExists(directory)
        Files.deleteIfExists(marker)
        Files.deleteIfExists(checkout)
      }
    }

    "resolve an unchanged abstract thinking request against the current Textus AI binding" in {
      Given("one abstract caller-local request and two Textus AI configurations")
      given ExecutionContext = ExecutionContext.create()
      val shape = AiStructuredOutputSchema.fromRecordC(Record.dataAuto("type" -> "object")).toOption.get
      val intent = Intent(
        requestId = RequestId("attempt-1"),
        workId = WorkId("work-1"),
        resultContractId = ResultContractId("GoalPhaseWorkResult"),
        thinking = ThinkingModel.IndependentTechnicalReview,
        kind = Some(WorkKind.IndependentReview),
        context = AiGenericContextAccess.CallerLocal,
        schema = shape,
        capabilities = Set.empty,
        tools = Set.empty,
        limits = Limits(1.second, CostBudgetMicrounits(0), OutputCharacterLimit(4096), InputByteLimit(16384)),
        callerAllowed = true)
      var encodes = 0
      val encoder = new Encoder {
        def encode(request: Intent): Consequence[Payload] = {
          encodes += 1
          Payload.fromWireC("fixture content")
        }
      }
      def _profile_(model: String) = AiProfileConfig.fromConfiguration(Some(ResolvedConfiguration(
        Configuration(Map(
          "textus.ai.thinking-models.independent-technical-review.execution-class" -> ConfigurationValue.StringValue("advanced-thinking"),
          "textus.ai.thinking-models.independent-technical-review.codex.model" -> ConfigurationValue.StringValue(model),
          "textus.ai.thinking-models.independent-technical-review.codex.effort" -> ConfigurationValue.StringValue("high"),
          "textus.ai.thinking-models.independent-technical-review.api.model" -> ConfigurationValue.StringValue(model + "-api")
        )), ConfigurationTrace.empty)))
      val provider = new TextusAiRunnerProvider(new Component() {})
      When("the same request is routed with each concrete binding")
      val decisions = Vector("gpt-6.1-sol", "gpt-6.2-sol").map(model =>
        new TextusAiRunner(provider, SpiSelection(), _profile_(model)).dispatchTask(intent, encoder).toOption.get.decision)
      Then("the caller decision reflects the configuration without materializing API context")
      decisions.collect { case Decision.Caller(selection, _, _) => selection.model.value } shouldBe
        Vector("gpt-6.1-sol", "gpt-6.2-sol")
      val standard = new TextusAiRunner(provider, SpiSelection()).dispatchTask(intent, encoder).toOption.get.decision
      standard match {
        case Decision.Caller(selection, _, _) =>
          selection.model.value shouldBe "gpt-6.1-sol"
          selection.effort.id shouldBe "high"
        case other => fail(s"Expected the standard independent-review caller, got $other")
      }
      val incomplete = AiProfileConfig.fromConfiguration(Some(ResolvedConfiguration(
        Configuration(Map("textus.ai.thinking-models.independent-technical-review.codex.model" ->
          ConfigurationValue.StringValue("fixture-incomplete"))), ConfigurationTrace.empty)))
      new TextusAiRunner(provider, SpiSelection(), incomplete).dispatchTask(intent, encoder).isSuccess shouldBe false
      encodes shouldBe 0

      And("the CNCF record adapter receives the same abstract identifier")
      val schema = Record.dataAuto("type" -> "object")
      val supplied = new java.util.function.Supplier[Consequence[String]] {
        def get(): Consequence[String] = {
          encodes += 1
          Consequence.success("fixture content")
        }
      }
      val wire = Json.obj(
        "id" -> Json.fromString("attempt-1"), "workIdentity" -> Json.fromString("work-1"),
        "resultIdentity" -> Json.fromString("GoalPhaseWorkResult"), "thinkingModel" -> Json.fromString("independent-technical-review"),
        "workKind" -> Json.fromString("independent-review"),
        "contextAccess" -> Json.fromString("caller-local"), "reasoning" -> Json.fromString("independent-review"),
        "requiredCapabilities" -> Json.arr(), "requiredTools" -> Json.arr(), "maxLatencyMillis" -> Json.fromInt(1000),
        "budgetMicrounits" -> Json.fromInt(0), "maxOutputCharacters" -> Json.fromInt(4096),
        "maxInputBytes" -> Json.fromInt(16384), "callerEligible" -> Json.True)
      val home = java.nio.file.Files.createTempDirectory("textus-dispatch-home")
      val directory = java.nio.file.Files.createDirectories(home.resolve(".textus"))
      java.nio.file.Files.writeString(directory.resolve("config.conf"), "textus.ai.model-families.sol = gpt-6.3-sol\n")
      def _call_(doc: Json, config: AiProfileConfig) = AiGenericRecordProtocol.runC(
        AiRecordRequest("", schema, properties = Vector(Property("textus-ai.generic-dispatch.encoder", supplied, None)),
          metadata = Map("ai.task.contract" -> "textus-ai.generic-dispatch.v1", "ai.task.generic" -> doc.noSpaces)),
        provider.genericBinding, (intent, encoder, issued, target, evaluator) =>
          _execute_c(intent, encoder, config, provider.genericBinding, issued, target, home, evaluator = evaluator))
      val response = _call_(wire, _profile_("gpt-6.2-sol")).toOption.get
      response.metadata("ai.task.thinking_model") shouldBe "independent-technical-review"
      response.metadata("ai.task.caller_model") shouldBe "gpt-6.2-sol"
      val implementation = _call_(wire.mapObject(_.add("workKind", Json.fromString("implementation"))),
        _profile_("gpt-6.2-sol")).toOption.get
      implementation.metadata("ai.task.disposition") shouldBe "caller-execution"
      implementation.metadata("ai.task.caller_model") shouldBe "gpt-6.2-sol"
      And("an authorized logical Codex role pins Textus AI's choice without requesting an encoder")
      val callerrole = wire.mapObject(_.add("callerRole", Json.fromString("hardest")))
      val selected = _call_(callerrole, _profile_("gpt-6.2-sol")).toOption.get
      val resolved = CallerRole.Hardest.resolveC(home,
        AiModelFamilyProfile.Availability.Unknown).toOption.get.familySelection.get
      val legacy = CallerRole.Hardest._selection(home)
      selected.metadata("ai.task.caller_role") shouldBe "hardest"
      selected.metadata("ai.task.caller_model") shouldBe "gpt-6.3-sol"
      resolved.model.value shouldBe "gpt-6.3-sol"
      legacy.familySelection shouldBe Some(resolved)
      selected.metadata("ai.task.caller_effort") shouldBe "xhigh"
      selected.metadata("ai.task.caller_family_capability") shouldBe AiModelFamilyProfile.capability
      selected.metadata("ai.task.caller_family") shouldBe "sol"
      selected.metadata("ai.task.caller_family_source") shouldBe resolved.source.wire
      selected.metadata("ai.task.caller_family_revision") shouldBe resolved.profileRevision
      selected.metadata("ai.task.caller_model_availability") shouldBe "unknown"
      _call_(callerrole.mapObject(_.add("callerRole", Json.fromString("unknown"))), _profile_("gpt-6.2-sol"))
        .isSuccess shouldBe false
      _call_(callerrole.mapObject(_.add("contextAccess", Json.fromString("supplied-content"))), _profile_("gpt-6.2-sol"))
        .isSuccess shouldBe false
      _call_(callerrole.mapObject(_.add("callerEligible", Json.False)), _profile_("gpt-6.2-sol"))
        .isSuccess shouldBe false
      _call_(wire.mapObject(_.add("callerModel", Json.fromString("untrusted-model"))),
        _profile_("gpt-6.2-sol")).isSuccess shouldBe false
      _call_(wire.mapObject(_.add("thinkingModel", Json.fromString("unknown-model"))),
        _profile_("gpt-6.2-sol")).isSuccess shouldBe false
      val free = _call_(wire.mapObject(_.add("routingPolicy", Json.fromString("verified-free-v1"))),
        _profile_("gpt-6.2-sol")).toOption.get
      free.metadata("ai.task.routing_policy") shouldBe "verified-free-v1"
      _call_(wire.mapObject(_.add("routingPolicy", Json.fromString("unknown"))),
        _profile_("gpt-6.2-sol")).isSuccess shouldBe false
      _call_(wire.mapObject(_.add("workKind", Json.fromString("unknown-work"))),
        _profile_("gpt-6.2-sol")).isSuccess shouldBe false
      _call_(wire.mapObject(_.add("id", Json.fromString("a" * (DispatchId.MAX_UTF8_BYTES + 1)))),
        _profile_("gpt-6.2-sol")).isSuccess shouldBe false
      encodes shouldBe 0

      And("a bounded API binding receives its concrete model from the same Textus AI definition")
      var requested = Vector.empty[Option[String]]
      var identities = Vector.empty[(String, String, String)]
      var boundlimits = Vector.empty[(Long, Long, Int)]
      val api = new AiBoundedRecordBinding {
        val limits = AiBoundedRecordLimits(1000, 0, 4096)
        def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
          requested :+= request.requestedModel
          identities :+= ((request.id, request.input.reference, request.input.provenance))
          boundlimits :+= ((request.maxLatencyMillis, request.budgetMicrounits, request.maxOutputCharacters))
          Consequence.operationIllegal("fixture.prepare", "Fixture stopped before provider invocation")
        }
      }
      val suppliedIntent = intent.copy(context = AiGenericContextAccess.SuppliedContent, kind = Some(WorkKind.Implementation))
      val rejected = Vector("gpt-6.1-sol", "gpt-6.2-sol").map(model =>
        _execute_c(suppliedIntent, encoder, _profile_(model), Some(api)))
      requested shouldBe Vector(Some("gpt-6.1-sol-api"), Some("gpt-6.2-sol-api"))
      identities shouldBe Vector.fill(2)(("attempt-1", "work-1", "GoalPhaseWorkResult"))
      boundlimits.foreach { case (latency, budget, characters) =>
        latency should (be > 0L and be <= 1000L)
        budget shouldBe 0L
        characters shouldBe 4096
      }
      val failures = rejected.collect { case Consequence.Failure(conclusion) => conclusion }
      failures.size shouldBe rejected.size
      failures.foreach(_.causes.size should be >= 3)
    }

    "select verified-free routes without dispatching prepaid credit" in {
      Given("offline local and OpenAI routes with explicit reservation evidence")
      given ExecutionContext = ExecutionContext.create()
      val dispatched = new java.util.concurrent.ConcurrentLinkedQueue[String]()
      def _fixture_(kind: AiGenericRouteKind, model: String, available: Boolean, monthlyenforced: Boolean): AiBoundedRecordBinding =
        new AiBoundedRecordBinding {
          val limits = AiBoundedRecordLimits(5000, 0, 1024)
          override private[ai] def enforcesComplimentaryMonthlyReservation = monthlyenforced
          def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
              : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
            val provider = if (kind == AiGenericRouteKind.LocalOllama) "ollama" else "openai"
            val groups = Vector("gpt-5.6-terra" -> "openai-daily-group-2", "gpt-5.6-sol" -> "openai-daily-group-1")
            val models = if (kind == AiGenericRouteKind.VerifiedDaily) groups.map(_._1) else Vector(model)
            val candidates = models.map(name => AiTaskCandidate(provider, name, request.requiredCapabilities, Set.empty,
              Some(1), 1, request, Some(0)))
            val invoker = new AiTaskInvoker {
              override private[ai] def candidatePriority(request: AiTaskRequest, candidate: AiTaskCandidate): Int =
                if (kind == AiGenericRouteKind.VerifiedDaily)
                  org.simplemodeling.textus.ai.provider.openai.OpenAiBoundedRecordBinding.groupPriority(
                    request.kind, groups.find(_._1 == candidate.model).get._2, candidate.model)
                else 0
              override private[ai] def takeExhaustionAfterDecline(request: AiTaskRequest, previous: AiTaskCandidate,
                  next: AiTaskCandidate): Option[AiTaskPreDispatchExhaustion] =
                Option.when(kind == AiGenericRouteKind.VerifiedDaily && previous.model != model)(
                  AiTaskPreDispatchExhaustion("openai", previous.model, groups.find(_._1 == previous.model).get._2,
                    "allocation", "external", 0L))
              def preflight(request: AiTaskRequest, candidate: AiTaskCandidate) =
                Right(AiTaskInvocationCapability(request, candidate, 1024, 1024, 0, request.maxLatencyMillis, true, true, true))
              def invoke(request: AiTaskRequest, candidate: AiTaskCandidate): AiTaskDispatch = fail("unexpected invocation")
              override private[ai] def dispatchAfterPreflight(request: AiTaskRequest, candidate: AiTaskCandidate,
                  deadline: AiTaskDeadline): AiTaskDispatch = {
                if (kind == AiGenericRouteKind.VerifiedDaily && candidate.model != model)
                  return AiTaskDispatch.Declined("daily allocation exhausted", AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown))
                dispatched.add(candidate.model)
                val basis = if (kind == AiGenericRouteKind.VerifiedDaily) Some("verified-daily-reservation")
                  else None
                if (kind == AiGenericRouteKind.VerifiedDaily) {
                  deadline.selectGroup(AiTaskGroupEvidence(groups.find(_._1 == candidate.model).get._2, "allocation", "external", 0L))
                  deadline.recordDailyReservation()
                }
                val initial = AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown, basis)
                deadline.beginDispatch(initial) shouldBe true
                val receipt = AiTaskReceipt(Some(provider), Some(candidate.model), None, None, AiTaskUsage.Unknown, basis)
                deadline.observeReceipt(receipt)
                AiTaskDispatch.Completed(Record.empty, receipt)
              }
            }
            Consequence.success((if (available) candidates else Vector.empty) -> invoker)
          }
        }
      val intent = Intent(RequestId("free-request"), WorkId("free-work"), ResultContractId("record"),
        ThinkingModel.BoundedSourceCorrection, Some(WorkKind.ProgramRepair), AiGenericContextAccess.SuppliedContent,
        AiStructuredOutputSchema.fromRecordC(Record.dataAuto("type" -> "object")).toOption.get,
        Set(CapabilityId("structured-record")), Set.empty,
        Limits(5.seconds, CostBudgetMicrounits(0), OutputCharacterLimit(1024), InputByteLimit(1024)), false,
        RoutingPolicy.VerifiedFree)
      val encoder = new Encoder { def encode(request: Intent) = Payload.fromWireC("fixture") }
      import scala.jdk.CollectionConverters.*
      for (selected <- Vector("local", "gpt-5.6-sol", "gpt-5.6-terra", "monthly-unverified", "monthly-absent")) {
        dispatched.clear()
        val dailymodel = if (selected.startsWith("gpt-")) selected else "daily"
        val kinds = Vector(AiGenericRouteKind.LocalOllama -> "local", AiGenericRouteKind.VerifiedDaily -> dailymodel,
          AiGenericRouteKind.VerifiedComplimentaryMonthly -> "monthly", AiGenericRouteKind.ProviderPrepaidCredit -> "prepaid")
        val routes = kinds.map { case (kind, model) => AiGenericRoute(kind,
          _fixture_(kind, model, model == selected || model == "prepaid", selected != "monthly-unverified"),
          if (kind == AiGenericRouteKind.LocalOllama) "ollama" else "openai", 5000) }
        val binding = new AiBoundedRecordBinding {
          val limits = AiBoundedRecordLimits(5000, 0, 1024)
          override private[ai] def genericRoutes = Some(routes)
          def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
              : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = fail("legacy route")
        }
        When(s"$selected is the available complimentary route")
        val outcome = _execute_c(intent, encoder, AiProfileConfig.empty, Some(binding)).toOption.get
        Then("the selected policy and ordered attempt identities are retained and prepaid is excluded")
        outcome.routingPolicy shouldBe RoutingPolicy.VerifiedFree
        outcome.attempts.map(_.route) should not contain Route.OpenAiPrepaidCredit
        outcome.attempts.map(_.id.value).distinct.size shouldBe outcome.attempts.size
        dispatched.iterator.asScala.toVector shouldBe (if (selected.startsWith("monthly-")) Vector.empty else Vector(selected))
      }
    }

    "reserve each configured daily group before an offline provider attempt" in {
      Given("two parsed and verified daily group declarations and a local ledger")
      val path = java.nio.file.Files.createTempDirectory(java.nio.file.Path.of("target"), "free-daily-").resolve("ledger.db")
      val db = SqlDataStore.sqlite(path.toString)
      given ExecutionContext = ExecutionContext.test()
      summon[ExecutionContext].dataStoreSpace.useDataStore(db)
      try {
        val now = java.time.Instant.now()
        val config = OpenAiRuntimeConfig(endpoint = java.net.URI.create("https://api.openai.com"), apiKey = "fixture-key",
          model = "gpt-5.6-terra", organization = Some("fixture-org"), project = Some("fixture-project"))
        def _group_(model: String, pool: String): Json = Json.obj(
          "organization" -> Json.fromString("fixture-org"), "project" -> Json.fromString("fixture-project"),
          "origin" -> Json.fromString("https://api.openai.com"), "model" -> Json.fromString(model),
          "modelPool" -> Json.fromString(pool), "inputTokenCeiling" -> Json.fromLong(1050000),
          "maxOutputTokens" -> Json.fromInt(32), "fullCostMicros" -> Json.fromLong(5250576),
          "reviewMaxOutputTokens" -> Json.fromInt(32), "repairMaxOutputTokens" -> Json.fromInt(24),
          "sizing" -> Json.obj("model" -> Json.fromString(model), "format" -> Json.fromString("chat-completions-bounded-record-v1"),
            "tokensPerByte" -> Json.fromLong(1), "overheadTokens" -> Json.fromLong(100), "provenance" -> Json.fromString("fixture-sizing")),
          "daily" -> Json.obj("validFrom" -> Json.fromString(now.minusSeconds(60).toString),
            "expiresAt" -> Json.fromString(now.plusSeconds(300).toString), "provenance" -> Json.fromString("fixture-allocation"),
            "day" -> Json.fromString(now.atZone(java.time.ZoneOffset.UTC).toLocalDate.toString),
            "limitTokens" -> Json.fromLong(1166703), "externalTokens" -> Json.fromLong(0),
            "externalProvenance" -> Json.fromString("fixture-external")))
        val verifier = new OpenAiGroupAllocationVerifier {
          def verify(organization: String, project: String, model: String, modelPool: String,
              day: java.time.LocalDate, limitTokens: Long, externalTokens: Long, validFrom: java.time.Instant,
              expiresAt: java.time.Instant, allocationProvenance: String, externalProvenance: String,
              inputTokenCeiling: Long, maxOutputTokens: Int): Boolean =
            organization == "fixture-org" && project == "fixture-project" &&
              Set("gpt-5.6-sol" -> "openai-daily-group-1", "gpt-5.6-terra" -> "openai-daily-group-2")((model, modelPool)) &&
              externalTokens == 0 && allocationProvenance == "fixture-allocation" && externalProvenance == "fixture-external"
        }
        val sizing = new OpenAiRequestSizingVerifier {
          def verify(endpoint: String, model: String, format: String, tokensPerByte: Long,
              overheadTokens: Long, provenance: String): Boolean =
            tokensPerByte == 1 && overheadTokens == 100 && provenance == "fixture-sizing"
        }
        val declarations = Json.arr(_group_("gpt-5.6-sol", "openai-daily-group-1"),
          _group_("gpt-5.6-terra", "openai-daily-group-2"))
        val groups = OpenAiLedgerBackedAllowance.parseGroups(declarations.noSpaces, config, verifier).get
        var posted = Vector.empty[String]
        val post = new AiTaskManagedPost {
          override def isQualified = true
          def post(body: Json, timeoutMillis: Long, maxResponseBytes: Int) = {
            posted :+= body.hcursor.get[String]("model").toOption.get
            Left("offline fixture")
          }
        }
        When("each parsed group is selected by the verified-free route")
        groups.foreach { group =>
          val model = group.allocation.model
          val daily = new AiBoundedRecordBinding {
            val limits = AiBoundedRecordLimits(5000, 0, 1024)
            def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using context: ExecutionContext)
                : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
              val member = OpenAiLedgerBackedAllowance.routeMembers(Vector(group), request, context, verifier).head
              val authority = new OpenAiLedgerBackedAllowance(config.copy(model = model), group.allocation,
                context, 10, Some(sizing), Some(member))
              val delegate = new OpenAiBoundedTaskInvoker(authority, post, 4096, Some(deadline))
              val invoker = new AiTaskInvoker {
                def preflight(r: AiTaskRequest, c: AiTaskCandidate) = delegate.preflight(r, c)
                def invoke(r: AiTaskRequest, c: AiTaskCandidate) = delegate.invoke(r, c)
                override private[ai] def dispatchAfterPreflight(r: AiTaskRequest, c: AiTaskCandidate, d: AiTaskDeadline) = {
                  d.selectGroup(AiTaskGroupEvidence(group.allocation.modelPool, "fixture-allocation", "fixture-external", 0L))
                  delegate.dispatchAfterPreflight(r, c, d)
                }
              }
              Consequence.success(authority.assess(request, deadline.endNanos).toVector -> invoker)
            }
          }
          val binding = new AiBoundedRecordBinding {
            val limits = AiBoundedRecordLimits(5000, 0, 1024)
            override private[ai] def genericRoutes = Some(Vector(AiGenericRoute(AiGenericRouteKind.VerifiedDaily, daily, "openai", 5000)))
            def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
                : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = fail("legacy route")
          }
          val intent = Intent(RequestId("daily-" + model), WorkId("free-work"), ResultContractId("record"),
            ThinkingModel.BoundedSourceCorrection, Some(WorkKind.ProgramRepair), AiGenericContextAccess.SuppliedContent,
            AiStructuredOutputSchema.fromRecordC(Record.dataAuto("type" -> "object")).toOption.get,
            Set(CapabilityId("structured-record")), Set.empty,
            Limits(5.seconds, CostBudgetMicrounits(0), OutputCharacterLimit(1024), InputByteLimit(1024)), false,
            RoutingPolicy.VerifiedFree)
          val encoder = new Encoder { def encode(request: Intent) = Payload.fromWireC("fixture") }
          val outcome = _execute_c(intent, encoder, AiProfileConfig.empty, Some(binding)).toOption.get
          outcome.attempts.map(_.route) shouldBe Vector(Route.OpenAiDaily)
        }
        Then("both groups reserve through the real daily ledger before the offline post")
        posted shouldBe Vector("gpt-5.6-sol", "gpt-5.6-terra")
      } finally db.closeC()
    }

    "refuse unverified monthly credit before an offline provider dispatch" in {
      Given("a real ledger-backed monthly allowance and independently rejected credit evidence")
      val path = java.nio.file.Files.createTempDirectory(java.nio.file.Path.of("target"), "free-credit-").resolve("ledger.db")
      val db = SqlDataStore.sqlite(path.toString)
      given ExecutionContext = ExecutionContext.test()
      summon[ExecutionContext].dataStoreSpace.useDataStore(db)
      try {
        val now = java.time.Instant.now()
        val window = OpenAiLedgerBackedAllowance.Window(now.minusSeconds(60), now.plusSeconds(300), "fixture-evidence")
        val config = OpenAiRuntimeConfig(endpoint = java.net.URI.create("https://api.openai.com"), apiKey = "fixture-key",
          model = "gpt-5.6-terra", organization = Some("fixture-org"), project = Some("fixture-project"))
        val allocation = OpenAiLedgerBackedAllowance.Allocation("fixture-org", "fixture-project", config.model,
          "openai-daily-group-2", 100000, 32, 1000000, None,
          Some(OpenAiLedgerBackedAllowance.Credit("fixture-credit", 1000000, window)), None,
          Some(OpenAiLedgerBackedAllowance.Sizing(config.model, "chat-completions-bounded-record-v1", 1, 100,
            "fixture-sizing")), Some(32), Some(24))
        val sizing = new OpenAiRequestSizingVerifier {
          def verify(endpoint: String, model: String, format: String, tokensPerByte: Long,
              overheadTokens: Long, provenance: String): Boolean =
            endpoint == "https://api.openai.com" && model == config.model &&
              format == "chat-completions-bounded-record-v1" && tokensPerByte == 1 &&
              overheadTokens == 100 && provenance == "fixture-sizing"
        }
        var verifications = 0
        val rejected = new OpenAiCreditGrantVerifier {
          def verify(grant: OpenAiCreditGrant): Boolean = { verifications += 1; false }
        }
        val authority = OpenAiLedgerBackedAllowance.create(config, allocation, summon[ExecutionContext],
          sizingVerifier = Some(sizing), creditEvidenceVerifier = Some(rejected))
        var posts = 0
        val post = new AiTaskManagedPost {
          override def isQualified = true
          def post(body: Json, timeoutMillis: Long, maxResponseBytes: Int) = {
            posts += 1
            Left("unexpected offline provider dispatch")
          }
        }
        val monthly = new AiBoundedRecordBinding {
          val limits = AiBoundedRecordLimits(5000, 0, 1024)
          override private[ai] def enforcesComplimentaryMonthlyReservation = true
          def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
              : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] =
            Consequence.success(authority.assess(request, deadline.endNanos).toVector ->
              new OpenAiBoundedTaskInvoker(authority, post, 4096))
        }
        val binding = new AiBoundedRecordBinding {
          val limits = AiBoundedRecordLimits(5000, 0, 1024)
          override private[ai] def genericRoutes = Some(Vector(
            AiGenericRoute(AiGenericRouteKind.VerifiedComplimentaryMonthly, monthly, "openai", 5000)))
          def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
              : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = fail("legacy route")
        }
        val intent = Intent(RequestId("unverified-credit"), WorkId("free-work"), ResultContractId("record"),
          ThinkingModel.BoundedSourceCorrection, Some(WorkKind.ProgramRepair), AiGenericContextAccess.SuppliedContent,
          AiStructuredOutputSchema.fromRecordC(Record.dataAuto("type" -> "object")).toOption.get,
          Set(CapabilityId("structured-record")), Set.empty,
          Limits(5.seconds, CostBudgetMicrounits(0), OutputCharacterLimit(1024), InputByteLimit(1024)), false,
          RoutingPolicy.VerifiedFree)
        val encoder = new Encoder { def encode(request: Intent) = Payload.fromWireC("fixture") }
        When("the selected monthly candidate reaches its actual reservation verifier")
        val outcome = _execute_c(intent, encoder, AiProfileConfig.empty, Some(binding)).toOption.get
        Then("unverified credit is declined without a provider post")
        verifications should be > 0
        posts shouldBe 0
        outcome.attempts.map(_.route) shouldBe Vector(Route.OpenAiMonthly)
        outcome.attempts.head.state shouldBe AttemptState.Declined
        outcome.attempts.head.receipt.flatMap(_.reservation) shouldBe None
      } finally db.closeC()
    }

    "keep diagnostic pins and ordinary fallback inside the configured four-route selection" in {
      Given("local, daily, monthly and prepaid bindings with observable offline admissions")
      given ExecutionContext = ExecutionContext.create()
      val admitted = new java.util.concurrent.ConcurrentLinkedQueue[(AiGenericRouteKind, Option[AiProviderPing.DailyPool])]()
      var faileddaily = false
      var failedlocal = false
      var localonly = false
      def _fixture_(kind: AiGenericRouteKind): AiBoundedRecordBinding = new AiBoundedRecordBinding {
        val limits = AiBoundedRecordLimits(5000L, 0L, 1024)
        def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
          admitted.add(kind -> request.input._diagnostic_target.flatMap(_.dailyPool))
          if (faileddaily && kind == AiGenericRouteKind.VerifiedDaily)
            return Consequence.configurationInvalid("OpenAI daily allowance is not configured for the current UTC day")
          if (failedlocal && kind == AiGenericRouteKind.LocalOllama)
            return Consequence.configurationInvalid("Fixture local review route could not prepare")
          val invoker = new AiTaskInvoker {
            def preflight(request: AiTaskRequest, candidate: AiTaskCandidate): Either[String, AiTaskInvocationCapability] =
              fail("No fixture route should reach dispatch")
            def invoke(request: AiTaskRequest, candidate: AiTaskCandidate): AiTaskDispatch =
              fail("No fixture route should dispatch")
          }
          Consequence.success(Vector.empty[AiTaskCandidate] -> invoker)
        }
      }
      val kinds = Vector(AiGenericRouteKind.LocalOllama, AiGenericRouteKind.VerifiedDaily,
        AiGenericRouteKind.VerifiedComplimentaryMonthly, AiGenericRouteKind.ProviderPrepaidCredit)
      val binding = new AiBoundedRecordBinding {
        val limits = AiBoundedRecordLimits(5000L, 0L, 1024)
        override private[ai] def genericRoutes = Some((if (localonly) kinds.take(1) else kinds)
          .map(kind => AiGenericRoute(kind, _fixture_(kind),
          if (kind == AiGenericRouteKind.LocalOllama) "ollama" else "openai", 5000L)))
        def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = fail("Legacy route must not be used")
      }
      val intent = Intent(RequestId("diagnostic-fixture"), WorkId("diagnostic-fixture"), ResultContractId("fixture-record"),
        ThinkingModel.BoundedSourceCorrection, Some(WorkKind.ProgramRepair), AiGenericContextAccess.SuppliedContent,
        AiStructuredOutputSchema.fromRecordC(Record.dataAuto("type" -> "object")).toOption.get,
        Set(CapabilityId("structured-record")), Set.empty,
        Limits(5.seconds, CostBudgetMicrounits(0), OutputCharacterLimit(1024), InputByteLimit(1024)), false)
      val encoder = new Encoder {
        def encode(request: Intent): Consequence[Payload] = Payload.fromWireC("fixture prompt")
      }

      When("each pin is selected, followed by the normal selection")
      import scala.jdk.CollectionConverters.*
      for (target <- AiDiagnosticTarget.values) {
        admitted.clear()
        val output = _execute_c(intent, encoder, AiProfileConfig.empty, Some(binding),
          diagnosticTarget = Some(target)).toOption.get
        Then("each pin attempts only its own route and normal skips prepaid without exhaustion evidence")
        val expected = if (target == AiDiagnosticTarget.Normal)
          Vector(AiGenericRouteKind.LocalOllama, AiGenericRouteKind.VerifiedDaily)
        else target.route.toVector
        admitted.iterator.asScala.toVector shouldBe expected.map(_ -> target.dailyPool)
        output.attempts.size shouldBe expected.size
      }
      faileddaily = true
      val failure = _execute_c(intent, encoder, AiProfileConfig.empty, Some(binding),
        diagnosticTarget = Some(AiDiagnosticTarget.DailyOneMillion)) match {
        case Consequence.Failure(cause) => cause
        case Consequence.Success(_) => fail("Expected a pinned daily preparation failure")
      }
      failure.causes.flatMap(_.observation.cause.descriptor.facets).contains(
        org.goldenport.observation.Descriptor.Facet.Operation("ai.task.generic.preparation.no-send")) shouldBe true

      When("the normal single local route returns a preparation failure before any invocation")
      failedlocal = true
      localonly = true
      faileddaily = false
      val localfailure = _execute_c(intent, encoder, AiProfileConfig.empty, Some(binding))
      Then("the whole request carries explicit non-dispatch evidence")
      val marker = org.goldenport.observation.Descriptor.Facet.Operation("ai.task.generic.preparation.no-send")
      localfailure match {
        case Consequence.Failure(cause) => cause.causes.flatMap(_.observation.cause.descriptor.facets) should contain (marker)
        case _ => fail("Expected a local preparation failure")
      }
      When("the same local failure is followed by an unattested daily configuration failure")
      localonly = false
      faileddaily = true
      Then("the producer does not reuse the single-route attestation")
      _execute_c(intent, encoder, AiProfileConfig.empty, Some(binding)) match {
        case Consequence.Failure(cause) => cause.causes.flatMap(_.observation.cause.descriptor.facets) should not contain marker
        case _ => fail("Expected a daily preparation failure")
      }
    }

    "round trip explicit nulls and reject excess items in the same diagnostic JSON Schema" in {
      Given("the nullable edit id and bounded context list used by the prompt comparison")
      val schema = io.circe.parser.parse("""{"type":"object","properties":{
        "edit_id":{"anyOf":[{"type":"string","enum":["S1"]},{"type":"null"}]},
        "needed":{"type":"array","items":{"type":"string"},"maxItems":2}},
        "required":["edit_id","needed"],"additionalProperties":false}""").toOption.get
      val valid = io.circe.parser.parse("""{"edit_id":null,"needed":["contract"]}""").toOption.get
      val excessive = valid.mapObject(_.add("needed", Json.arr(Json.fromString("a"), Json.fromString("b"), Json.fromString("c"))))

      When("a diagnostic response is projected through the provider result path")
      val projected = TextusAiRecordProjection.projectDiagnostic(valid, schema).toOption.get
      Then("the result keeps the explicit null and rejects the oversized need list")
      projected.getString(TextusAiRecordProjection.diagnosticRecordKey) shouldBe Some(valid.noSpaces)
      TextusAiRecordProjection.projectDiagnostic(excessive, schema).isLeft shouldBe true
      val decoded = AiStructuredOutputSchema._read_json_c(schema).toOption.get
      TextusAiRecordProjection.validateDiagnosticC(projected, decoded).isSuccess shouldBe true
    }

    "keep provider-neutral optional fields while using strict OpenAI format for eligible diagnostics" in {
      Given("a closed schema and a variant with an optional nested field")
      val closed = io.circe.parser.parse("""{"type":"object","properties":{"details":{"type":"object",
        "properties":{"answer":{"type":"string"}},"required":["answer"],"additionalProperties":false}},
        "required":["details"],"additionalProperties":false}""").toOption.get
      val optional = io.circe.parser.parse(closed.noSpaces.replace("\"required\":[\"answer\"],", "")).toOption.get
      val bigenum = Json.obj("type" -> Json.fromString("object"), "additionalProperties" -> Json.False,
        "required" -> Json.arr(Json.fromString("answer")), "properties" -> Json.obj("answer" -> Json.obj(
          "type" -> Json.fromString("string"), "enum" -> Json.fromValues((1 to 1001).map(x => Json.fromString(s"v$x"))))))
      val input = AiTaskPackage("scope", "diagnostic", "Fixture")
      input._diagnostic_target = Some(AiDiagnosticTarget.Prepaid)
      val request = AiTaskRequest("diagnostic", "program-repair", input, closed.noSpaces,
        Set("structured-record"), Set.empty, "standard", 1000L, 0L, true, false)

      When("both OpenAI endpoints render each diagnostic schema")
      val formats = Vector(closed, optional, bigenum).map { schema =>
        val task = request.copy(outputSchema = schema.noSpaces)
        OpenAiBoundedRequest.body(task, "gpt-6.2-sol", 32).hcursor.downField("response_format").get[String]("type") ->
          OpenAiBoundedRequest.responsesInput(task, "gpt-6.2-sol").hcursor.downField("text").downField("format").get[String]("type")
      }
      Then("closed objects use strict schema format and optional fields use JSON object format with exact local validation")
      formats shouldBe Vector(Right("json_schema") -> Right("json_schema"), Right("json_object") -> Right("json_object"),
        Right("json_object") -> Right("json_object"))
      val omitted = Json.obj("details" -> Json.obj())
      TextusAiRecordProjection.projectDiagnostic(omitted, optional).isRight shouldBe true
      TextusAiRecordProjection.projectDiagnostic(omitted, closed).isLeft shouldBe true
      val value = Record.dataAuto("type" -> "object", "required" -> Vector("edit_id"), "properties" ->
        Record.dataAuto("edit_id" -> Record.dataAuto("type" -> "null")))
      AiStructuredOutputSchema.fromRecordC(value).isSuccess shouldBe false
      AiStructuredOutputSchema.fromDiagnosticRecordC(value).isSuccess shouldBe true
    }

    "keep dispatch and provider identifiers distinct and reject invalid numeric limits" in {
      val model: ExternalId = ConcreteModelId("gpt-oss:20b")
      val request: DispatchId = RequestId("ordered-review:1449")
      model.value shouldBe "gpt-oss:20b"
      request.value shouldBe "ordered-review:1449"
      _dispatch_id_c(" invalid")(RequestId.apply).isSuccess shouldBe false
      assertDoesNotCompile("val id: ExternalId = RequestId(\"ordered-review:1449\")")
      Limits.fromWireC(1000L, 0L, 1, 4096).toOption.map(_.inputLimit.value) shouldBe Some(4096)
      Limits.fromWireC(0L, 0L, 1, 4096).isSuccess shouldBe false
      Limits.fromWireC(1000L, -1L, 1, 4096).isSuccess shouldBe false
      Limits.fromWireC(1000L, 0L, 0, 4096).isSuccess shouldBe false
      Limits.fromWireC(1000L, 0L, 1, 0).isSuccess shouldBe false
    }

    "enforce nested field types and required fields in the declared output contract" in {
      Given("a closed object containing an array of required objects")
      val nested = Record.dataAuto("type" -> "object", "required" -> Vector("approved"),
        "properties" -> Record.dataAuto("approved" -> Record.dataAuto("type" -> "boolean")))
      val declared = Record.dataAuto("type" -> "object", "additionalProperties" -> false, "required" -> Vector("findings"),
        "properties" -> Record.dataAuto("findings" -> Record.dataAuto("type" -> "array", "items" -> nested)))
      val schema = AiStructuredOutputSchema.fromRecordC(declared).toOption.get
      When("structured results are validated")
      val valid = schema.validateC(Record.dataAuto("findings" -> Vector(Record.dataAuto("approved" -> true))))
      val mistyped = schema.validateC(Record.dataAuto("findings" -> Vector(Record.dataAuto("approved" -> "true"))))
      val missing = schema.validateC(Record.dataAuto("findings" -> Vector(Record.dataAuto("other" -> true))))
      Then("only the result that satisfies all field types and required properties passes")
      valid.isSuccess shouldBe true
      mistyped.isSuccess shouldBe false
      missing.isSuccess shouldBe false
    }
  }
}
