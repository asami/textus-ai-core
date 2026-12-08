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
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import scala.concurrent.duration.*

/*
 * @since   Dec.  2, 2026
 * @version Dec.  8, 2026
 * @author  ASAMI, Tomoharu
 */
final class AiDispatchContractSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  import AiDispatchContract.*

  "The typed generic AI contract" should {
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
      val decisions = Vector("fixture-first", "fixture-second").map(model =>
        new TextusAiRunner(provider, SpiSelection(), _profile_(model)).dispatchTask(intent, encoder).toOption.get.decision)
      Then("the caller decision reflects the configuration without materializing API context")
      decisions.collect { case Decision.Caller(selection, _, _) => selection.model.value } shouldBe
        Vector("fixture-first", "fixture-second")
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
      def _call_(doc: Json, config: AiProfileConfig) = new TextusAiRunner(provider, SpiSelection(), config).generateRecord(
        AiRecordRequest("", schema, properties = Vector(Property("textus-ai.generic-dispatch.encoder", supplied, None)),
          metadata = Map("ai.task.contract" -> "textus-ai.generic-dispatch.v1", "ai.task.generic" -> doc.noSpaces)))
      val response = _call_(wire, _profile_("fixture-second")).toOption.get
      response.metadata("ai.task.thinking_model") shouldBe "independent-technical-review"
      response.metadata("ai.task.caller_model") shouldBe "fixture-second"
      val implementation = _call_(wire.mapObject(_.add("workKind", Json.fromString("implementation"))),
        _profile_("fixture-second")).toOption.get
      implementation.metadata("ai.task.disposition") shouldBe "caller-execution"
      implementation.metadata("ai.task.caller_model") shouldBe "fixture-second"
      _call_(wire.mapObject(_.add("callerModel", Json.fromString("untrusted-model"))),
        _profile_("fixture-second")).isSuccess shouldBe false
      _call_(wire.mapObject(_.add("thinkingModel", Json.fromString("unknown-model"))),
        _profile_("fixture-second")).isSuccess shouldBe false
      _call_(wire.mapObject(_.add("workKind", Json.fromString("unknown-work"))),
        _profile_("fixture-second")).isSuccess shouldBe false
      _call_(wire.mapObject(_.add("id", Json.fromString("a" * (DispatchId.MAX_UTF8_BYTES + 1)))),
        _profile_("fixture-second")).isSuccess shouldBe false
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
      val suppliedIntent = intent.copy(context = AiGenericContextAccess.SuppliedContent)
      val rejected = Vector("fixture-first", "fixture-second").map(model =>
        _execute_c(suppliedIntent, encoder, _profile_(model), Some(api)))
      requested shouldBe Vector(Some("fixture-first-api"), Some("fixture-second-api"))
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

    "keep diagnostic pins and ordinary fallback inside the configured four-route selection" in {
      Given("local, daily, monthly and prepaid bindings with observable offline admissions")
      given ExecutionContext = ExecutionContext.create()
      val admitted = new java.util.concurrent.ConcurrentLinkedQueue[(AiGenericRouteKind, Option[AiProviderPing.DailyPool])]()
      var faileddaily = false
      def _fixture_(kind: AiGenericRouteKind): AiBoundedRecordBinding = new AiBoundedRecordBinding {
        val limits = AiBoundedRecordLimits(5000L, 0L, 1024)
        def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
          admitted.add(kind -> request.input._diagnostic_target.flatMap(_.dailyPool))
          if (faileddaily && kind == AiGenericRouteKind.VerifiedDaily)
            return Consequence.configurationInvalid("OpenAI daily allowance is not configured for the current UTC day")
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
        override private[ai] def genericRoutes = Some(kinds.map(kind => AiGenericRoute(kind, _fixture_(kind),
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
