package org.simplemodeling.textus.ai.runtime

import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.{Instant, LocalDate, ZoneOffset}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import cats.~>
import io.circe.Json
import io.circe.parser.parse
import scala.concurrent.{Await, Future}
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*
import org.goldenport.Consequence
import org.goldenport.cncf.admission.{ConcurrencyGrant, ConcurrencyScopeId, ScopedConcurrencyAdmission}
import org.goldenport.cncf.component.{Component, ComponentId, ComponentInit, ComponentInstanceId, ComponentOrigin, ExtensionPoint, Port}
import org.goldenport.cncf.context.{ExecutionContext, RuntimeContext, ScopeContext, ScopeKind}
import org.goldenport.cncf.http.HttpDriver
import org.goldenport.cncf.datastore.sql.SqlDataStore
import org.goldenport.cncf.mcp.client.McpServerSetId
import org.goldenport.cncf.operationtool.OperationToolSetId
import org.goldenport.cncf.observability.ObservabilityEngine
import org.goldenport.cncf.spi.{SpiContract, SpiResolver, SpiSelection}
import org.goldenport.cncf.spi.ai.runner.{AiChatRequest, AiExecutionClass, AiGenerateRequest, AiMessage, AiRecordRequest, AiRecordResponse, AiRunner, AiRunnerApplicationPurpose, AiRunnerApplicationPurposePolicy, AiRunnerApplicationPurposeRegistration, AiRunnerApplicationPurposeRegistrationSocketSet, AiRunnerRequirement, AiRunnerTracePolicy, AiTool}
import org.goldenport.cncf.subsystem.Subsystem
import org.goldenport.cncf.unitofwork.{UnitOfWork, UnitOfWorkInterpreter, UnitOfWorkOp}
import org.goldenport.configuration.{Configuration, ConfigurationTrace, ConfigurationValue, ResolvedConfiguration}
import org.goldenport.bag.Bag
import org.goldenport.datatype.{ContentType, MimeType}
import org.goldenport.http.{HttpResponse, HttpStatus}
import org.goldenport.protocol.{Property, Protocol}
import org.goldenport.record.Record
import org.goldenport.record.io.RecordEncoder
import org.goldenport.schema.DataConfidentiality
import org.scalatest.GivenWhenThen
import org.scalatest.OptionValues
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.simplemodeling.model.value.MessageRole
import org.simplemodeling.textus.ai.ComponentFactory
import org.simplemodeling.textus.airuntime.ai.{ChatRequest, ChatResponse, GenerateRequest, GenerateResponse, Message}
import org.simplemodeling.textus.ai.provider.anthropic.{AnthropicConfig, AnthropicGenerateService, AnthropicRuntimeConfig}
import org.simplemodeling.textus.ai.provider.claude.{ClaudeCodeGenerateService, ClaudeCodeRuntimeConfig}
import org.simplemodeling.textus.ai.provider.gemma.{GemmaConfig, GemmaOllamaGenerateService, GemmaRuntimeConfig}
import org.simplemodeling.textus.ai.provider.google.{GoogleConfig, GoogleGenerateService, GoogleRuntimeConfig}
import org.simplemodeling.textus.ai.provider.openai.{OpenAiBoundedRecordBinding, OpenAiBoundedTaskInvoker, OpenAiGenerateService, OpenAiRuntimeConfig, OpenAiLedgerBackedAllowance, OpenAiGroupAllocationVerifier, OpenAiRequestSizingVerifier}
import org.simplemodeling.textus.ai.provider.openai.OpenAiConfig

/*
 * @since   Jul.  2, 2026
 *  version Aug. 21, 2026
 *  version Oct. 18, 2026
 *  version Nov. 29, 2026
 * @version Dec.  8, 2026
 * @author  ASAMI, Tomoharu
 */
final class TextusAiRunnerSpec
  extends AnyWordSpec
  with Matchers
  with OptionValues
  with GivenWhenThen {

  "TextusAiRunner" should {
    "close an in-flight review admission without adopting a late grant" in {
      Given("a state owner whose admission finishes after the route deadline")
      import AiDispatchContract.*
      val entered = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      val observed = new java.util.concurrent.ConcurrentLinkedQueue[ReviewExternalDisposition]()
      val owner = new ReviewStateOwner {
        def admit(binding: ReviewExternalBinding): Consequence[Boolean] = {
          entered.countDown()
          release.await(5, TimeUnit.SECONDS)
          Consequence.success(true)
        }
        def observe(binding: ReviewExternalBinding, disposition: ReviewExternalDisposition,
            receipt: Option[Receipt]): Consequence[Unit] = {
          observed.add(disposition)
          Consequence.unit
        }
      }
      val state = new AiReviewRun(RequestId("request"), WorkId("work"), ReviewCandidate("candidate", "revision"),
        owner, None, None)
      val admitted = new java.util.concurrent.atomic.AtomicBoolean(true)
      val thread = new Thread(() => admitted.set(state.claim(Route.OpenAiDaily, "gpt-6-astra", "attempt")))
      When("the deadline closes while admission is pending")
      thread.start()
      entered.await(5, TimeUnit.SECONDS) shouldBe true
      state.close()
      release.countDown()
      thread.join(5000)
      Then("the late grant cannot start a provider and is retained as uncertain")
      admitted.get() shouldBe false
      observed.asScala.toVector shouldBe Vector(ReviewExternalDisposition.Uncertain)
    }

    "bind a large Claude review to the candidate owner's durable admission" in {
      Given("a large WorkOrder, a fake managed process and an owner rejecting stale or repeated attempts")
      val schema = Json.obj("type" -> Json.fromString("object"), "properties" -> Json.obj(
        "ok" -> Json.obj("type" -> Json.fromString("boolean"))))
      val packet = Json.obj("requestId" -> Json.fromString("request"), "workIdentity" -> Json.fromString("work"),
        "candidateIdentity" -> Json.fromString("candidate"), "candidateRevision" -> Json.fromString("revision"),
        "work" -> Json.fromString("x" * 530000), "acceptance" -> Json.obj(), "evidence" -> Json.arr(),
        "outputShape" -> schema).noSpaces
      val seen = new java.util.concurrent.ConcurrentLinkedQueue[String]()
      val effects = new java.util.concurrent.ConcurrentLinkedQueue[String]()
      val owner: java.util.function.Function[String, String] = value => {
        val json = parse(value).toOption.get.hcursor
        val operation = json.get[String]("operation").toOption.get
        val identity = json.get[String]("attempt_id").toOption.get
        if (operation == "observe") { seen.add(json.get[String]("disposition").toOption.get); "{\"recorded\":true}" }
        else if (json.get[String]("candidate_revision").toOption.contains("revision") && !seen.contains(identity)) {
          seen.add(identity); "{\"admitted\":true}"
        } else "{\"admitted\":false}"
      }
      val evaluator: java.util.function.Function[Record, Json] = _ => Json.obj("disposition" -> Json.fromString("accepted"))
      val classification = Json.obj("workKind" -> Json.fromString("independent-review"),
        "workPurpose" -> Json.fromString("integration"), "executionClass" -> Json.fromString("advanced-thinking"),
        "independenceRequired" -> Json.True).noSpaces
      val review = Json.obj("requestId" -> Json.fromString("request"), "workIdentity" -> Json.fromString("work"),
        "candidateIdentity" -> Json.fromString("candidate"), "candidateRevision" -> Json.fromString("revision"),
        "attemptId" -> Json.fromString("attempt"))
      val request = AiRecordRequest(packet, Record.data("schemaJson" -> schema.noSpaces), metadata = Map(
        "ai.task.contract" -> org.simplemodeling.textus.ai.provider.claude.ClaudeCodeStructuredExecution.largeContract,
        AiWorkRouting.metadataKey -> classification, "ai.task.review" -> review.noSpaces),
        properties = Vector(Property(AiDispatchContract.reviewOwnerProperty, owner, None),
          Property(AiResultEvaluator.propertyName, evaluator, None)))
      def _execute_(value: AiRecordRequest): Consequence[AiRecordResponse] = {
        val operation = value.metadata("ai.task.operation")
        if (operation == "execute") effects.add(value.prompt)
        val observation = if (operation == "preflight") Json.obj("disposition" -> Json.fromString("ready"),
          "program" -> Json.fromString("fixture")) else Json.obj("disposition" -> Json.fromString("completed"),
          "model" -> Json.fromString("claude-opus-4-6"), "output" -> Json.obj("ok" -> Json.True),
          "totalTokens" -> Json.fromInt(3))
        Consequence.success(AiRecordResponse(Record.data("observationJson" -> observation.noSpaces),
          metadata = Map("ai.execution.selected_model" -> "opus")))
      }
      When("the same attempt is submitted twice and a crossed candidate is supplied")
      val first = AiLargeReviewRecordProtocol.runC(request, _execute_).TAKE
      val duplicate = AiLargeReviewRecordProtocol.runC(request, _execute_).TAKE
      val crossed = request.copy(metadata = request.metadata + ("ai.task.review" ->
        review.mapObject(_.add("candidateRevision", Json.fromString("other"))).noSpaces))
      val stalepacket = parse(packet).toOption.get.mapObject(_.add("candidateRevision", Json.fromString("old"))).noSpaces
      val stale = request.copy(prompt = stalepacket, metadata = request.metadata + ("ai.task.review" ->
        review.mapObject(_.add("candidateRevision", Json.fromString("old"))
          .add("attemptId", Json.fromString("stale"))).noSpaces))
      def _attempt_(name: String): AiRecordRequest = request.copy(metadata = request.metadata +
        ("ai.task.review" -> review.mapObject(_.add("attemptId", Json.fromString(name))).noSpaces))
      def _outcome_(disposition: String)(value: AiRecordRequest): Consequence[AiRecordResponse] =
        if (value.metadata("ai.task.operation") == "preflight") _execute_(value)
        else {
          effects.add(value.prompt)
          Consequence.success(AiRecordResponse(Record.data("observationJson" -> Json.obj(
            "disposition" -> Json.fromString(disposition), "reason" -> Json.fromString(disposition)).noSpaces)))
        }
      val failed = AiLargeReviewRecordProtocol.runC(_attempt_("failed"), _outcome_("refused")).TAKE
      val unknown = AiLargeReviewRecordProtocol.runC(_attempt_("unknown"), _outcome_("timed-out")).TAKE
      val repair = _attempt_("repair")
      val largecontract = org.simplemodeling.textus.ai.provider.claude.ClaudeCodeStructuredExecution.largeWorkOrderContract
      val workorder = repair.copy(metadata = repair.metadata ++ Map("ai.task.contract" -> largecontract,
        AiWorkRouting.metadataKey -> Json.obj("workKind" -> Json.fromString("program-repair"),
          "workPurpose" -> Json.fromString("test-failure"), "executionClass" -> Json.fromString("standard-work"),
          "independenceRequired" -> Json.False).noSpaces))
      val provider = new TextusAiRunnerProvider(new org.goldenport.cncf.component.Component() {}) {
        override private[runtime] def claudeLargeC(request: AiRecordRequest)
            (using ExecutionContext): Consequence[AiRecordResponse] = _execute_(request)
      }
      given ExecutionContext = ExecutionContext.create()
      val runner = new TextusAiRunner(provider, org.goldenport.cncf.spi.SpiSelection(), AiProfileConfig.empty)
      val repaired = runner.generateRecord(workorder).TAKE
      val short = parse(packet).toOption.get.mapObject(_.add("work", Json.fromString("short"))).noSpaces
      Then("the large entry admits each distinct attempt once and rejects crossed or undersized work")
      packet.getBytes(StandardCharsets.UTF_8).length should be > 524288
      first.metadata("ai.task.disposition") shouldBe "completed"
      duplicate.metadata("ai.task.disposition") shouldBe "not-started"
      AiLargeReviewRecordProtocol.runC(crossed, _execute_).isSuccess shouldBe false
      AiLargeReviewRecordProtocol.runC(stale, _execute_).TAKE.metadata("ai.task.disposition") shouldBe "not-started"
      failed.metadata("ai.task.disposition") shouldBe "api-failed"
      unknown.metadata("ai.task.disposition") shouldBe "api-uncertain"
      repaired.metadata("ai.task.contract") shouldBe largecontract
      repaired.metadata("ai.task.disposition") shouldBe "completed"
      repaired.metadata("ai.task.encoded_bytes") shouldBe packet.getBytes(StandardCharsets.UTF_8).length.toString
      repaired.metadata("ai.task.process_input_bytes").toInt should be > packet.getBytes(StandardCharsets.UTF_8).length
      runner.generateRecord(workorder.copy(prompt = short)).isSuccess shouldBe false
      effects.asScala.toVector shouldBe Vector(packet, packet, packet, packet)
      seen.asScala should contain ("completed")
      seen.asScala should contain ("failed")
      seen.asScala should contain ("uncertain")
    }

    "classify bounded wait failures without guessing a deadline" in {
      val receipt = AiTaskReceipt(None, None, Some("retained"), None, AiTaskUsage.Unknown)
      val failureDeadline = AiTaskDeadline.after(System.nanoTime(), 5000)
      val failure = AiTaskDeadline.awaitClassified(failureDeadline) {
        failureDeadline.beginDispatch(receipt)
        throw new IllegalArgumentException("fixture")
      }.left.toOption.value
      failure.kind shouldBe "execution-failed"
      failure.exceptionType shouldBe "java.lang.IllegalArgumentException"
      failure.receipt.value.providerRequestId shouldBe Some("retained")
      val timeoutDeadline = AiTaskDeadline.after(System.nanoTime(), 10)
      val timeout = AiTaskDeadline.awaitClassified(timeoutDeadline) { Thread.sleep(1000) }.left.toOption.value
      timeout.kind shouldBe "timeout"
      timeout.exceptionType shouldBe "java.util.concurrent.TimeoutException"
      val interruptedDeadline = AiTaskDeadline.after(System.nanoTime(), 5000)
      Thread.currentThread().interrupt()
      try {
        val interrupted = AiTaskDeadline.awaitClassified(interruptedDeadline) { Thread.sleep(1000) }.left.toOption.value
        interrupted.kind shouldBe "interrupted"
        Thread.currentThread().isInterrupted shouldBe true
      } finally Thread.interrupted()
    }

    "send each qualified local model with its explicit thinking setting" in {
      import org.simplemodeling.textus.ai.provider.gemma.OllamaBoundedTaskInvoker
      val models = Vector(("gpt-oss:20b", Json.fromString("low")), ("qwen3.5:4b", Json.False))
      models.foreach { case (model, think) =>
        val request = AiTaskRequest("ollama-fixture-" + model, "classification", AiTaskPackage("ref", "fixture", "input"),
          "{}", Set("structured-record"), Set.empty, "simple-work", 5000, 0, true, false)
        val candidate = AiTaskCandidate("ollama", model, Set("structured-record"), Set.empty, Some(1), 1, request, Some(0))
        var seen: Option[Json] = None
        val transport = new AiTaskManagedPost {
          override def isQualified = true
          def post(body: Json, timeoutMillis: Long, maxResponseBytes: Int) = {
            seen = Some(body)
            Right((200, Some("fixture"), Json.obj("model" -> Json.fromString(model), "done" -> Json.True,
              "prompt_eval_count" -> Json.fromInt(2), "eval_count" -> Json.fromInt(1),
              "message" -> Json.obj("content" -> Json.fromString("{}"))).noSpaces))
          }
        }
        val deadline = AiTaskDeadline.after(System.nanoTime(), 5000)
        val invoker = new OllamaBoundedTaskInvoker(candidate, transport, AiBoundedRecordLimits(5000, 0, 1024), deadline, Some(think))
        invoker.invoke(request.copy(maxOutputCharacters = 1024), candidate).isInstanceOf[AiTaskDispatch.Declined] shouldBe true
        val exact = request.copy(maxOutputCharacters = 1024)
        val exactCandidate = candidate.copy(verifiedForRequest = exact)
        val active = new OllamaBoundedTaskInvoker(exactCandidate, transport, AiBoundedRecordLimits(5000, 0, 1024), deadline, Some(think))
        active.invoke(exact, exactCandidate).isInstanceOf[AiTaskDispatch.Completed] shouldBe true
        seen.value.hcursor.downField("think").focus shouldBe Some(think)
        seen.value.hcursor.get[String]("model").toOption shouldBe Some(model)
      }
    }

    "use the configured Ollama thinking level on both bounded dispatch routes" in {
      import org.goldenport.cncf.component.ComponentCreate
      import org.goldenport.cncf.http.UrlConnectionHttpDriver

      Given("a Mini local profile and a transport that captures Ollama's think field")
      val key = "textus.ai.bounded-task.local-ollama-think"
      val endpoint = "http://127.0.0.1:11434"
      val response = """{"model":"gpt-oss:20b","done":true,"message":{"content":"{}"}}"""
      val base = ExecutionContext.create()
      var sent = Vector.empty[String]
      lazy val context: ExecutionContext = ExecutionContext.withRuntimeContext(base, runtime)
      lazy val unit = new UnitOfWork(context)
      lazy val runtime: RuntimeContext = new RuntimeContext(
        core = RuntimeContext.core("ollama-thinking-fixture", parent = None, observabilitycontext = base.observability,
          httpdriveroption = Some(new UrlConnectionHttpDriver(endpoint))),
        unitofworksupplier = () => unit,
        unitofworkinterpreterfn = new (UnitOfWorkOp ~> Consequence) {
          def apply[A](op: UnitOfWorkOp[A]): Consequence[A] = op match {
            case UnitOfWorkOp.HttpPost(path, body, _, _) =>
              path shouldBe s"$endpoint/api/chat"
              sent :+= parse(body.value).toOption.value.hcursor.get[String]("think").toOption.value
              Consequence.success(_http_response(response))
            case other => new UnitOfWorkInterpreter(unit).interpret(other)
          }
        }, commitaction = _ => (), abortaction = _ => (), disposeaction = _ => (), token = "ollama-thinking-fixture")
      given ExecutionContext = context

      val cases = Vector(None -> "medium", Some("low") -> "low", Some("medium") -> "medium",
        Some("high") -> "high", Some("unsupported") -> "")
      cases.foreach { case (level, expected) =>
        val settings = Map("textus.ai.profile" -> "mini-local", "textus.ai.gemma.endpoint" -> endpoint,
          "textus.ai.bounded-task.local-ollama" -> "true") ++ level.map(key -> _)
        val configuration = Configuration(settings.map { case (name, value) =>
          name -> ConfigurationValue.StringValue(value)
        })
        val subsystem = new Subsystem("ollama-thinking-fixture",
          configuration = ResolvedConfiguration(configuration, ConfigurationTrace.empty))
        try {
          When(s"the runtime starts with thinking level ${level.getOrElse("unset")}")
          val created = new ComponentFactory().createPrimaryC(ComponentCreate(subsystem, ComponentOrigin.Main))
          if (expected.isEmpty) {
            Then("the runtime rejects an unsupported value before dispatch")
            created match {
              case Consequence.Failure(conclusion) => conclusion.display should include (key)
              case Consequence.Success(_) => fail("Unsupported thinking level was accepted")
            }
          } else {
            val binding = created.toOption.value.port.get[AiBoundedRecordBinding].value
            val routes = Vector(binding.genericRoutes.value.head, binding.workOrderRoutes.value.head)
            And("a task is dispatched through each bounded route")
            routes.foreach { route =>
              val request = AiTaskRequest("ollama-thinking-fixture", "independent-review",
                AiTaskPackage("ref", "fixture", "input"), "{}", Set("structured-record"), Set.empty,
                "standard-work", 5000, 0, true, false, maxOutputCharacters = 1024)
              val deadline = AiTaskDeadline.after(System.nanoTime(), 5000)
              val (candidates, invoker) = route.binding.prepare(request, deadline).toOption.value
              invoker.invoke(request, candidates.head).isInstanceOf[AiTaskDispatch.Completed] shouldBe true
            }
          }
        } finally subsystem.shutdownC()
      }
      Then("generic and WorkOrder requests carry the default or explicit level")
      sent shouldBe Vector("medium", "medium", "low", "low", "medium", "medium", "high", "high")
    }

    "retain opt-in route attempts and fence expired outputs" in {
      given ExecutionContext = ExecutionContext.create()
      val request = AiGenericTaskRequest("route-fixture", "work", "result", AiGenericContextAccess.SuppliedContent,
        "low", "{}", Set("structured-record"), Set.empty, 3000, 0, 1024, 100,
        None, Some("caller"), None, true, Some("review"))
      var encodes = 0
      val encoder = new AiGenericTaskEncoder {
        def encode(r: AiGenericTaskRequest): Consequence[AiTaskPackage] = {
          encodes += 1
          Consequence.success(AiTaskPackage("work", "result", "body"))
        }
      }
      var localCalls = 0
      var dailyCalls = 0
      def binding(provider: String, model: String, slow: Boolean): AiBoundedRecordBinding = new AiBoundedRecordBinding {
        val limits = AiBoundedRecordLimits(3000, 0, 1024)
        def prepare(r: AiTaskRequest, d: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
          val c = AiTaskCandidate(provider, model, Set("structured-record"), Set.empty, Some(10), 1, r, Some(0))
          val invoker = new AiTaskInvoker {
            def preflight(r: AiTaskRequest, c: AiTaskCandidate): Either[String, AiTaskInvocationCapability] =
              Right(AiTaskInvocationCapability(r, c, 100, 1024, 0, r.maxLatencyMillis, true, true, true))
            def invoke(r: AiTaskRequest, c: AiTaskCandidate): AiTaskDispatch =
              throw new IllegalStateException("fixture uses deadline dispatch")
            override private[ai] def dispatchAfterPreflight(r: AiTaskRequest, c: AiTaskCandidate,
                d: AiTaskDeadline): AiTaskDispatch = {
              if (slow) {
                localCalls += 1
                d.beginDispatch(AiTaskReceipt(Some(provider), Some(model), None, None, AiTaskUsage.Unknown))
                try Thread.sleep(500) catch { case _: InterruptedException => () }
              } else dailyCalls += 1
              AiTaskDispatch.Completed(Record.dataAuto("ok" -> true),
                AiTaskReceipt(Some(provider), Some(model), None, None, AiTaskUsage.Measured(2, None),
                  Option.when(provider == "openai")("verified-daily-reservation")))
            }
          }
          Consequence.success(Vector(c) -> invoker)
        }
      }
      val local = binding("ollama", "gpt-oss:20b", true)
      val daily = binding("openai", "terra", false)
      val plan = Vector(AiGenericRoute(AiGenericRouteKind.LocalOllama, local, "ollama", 40),
        AiGenericRoute(AiGenericRouteKind.VerifiedDaily, daily, "openai", 1000))
      val entry = new AiBoundedRecordBinding {
        val limits = AiBoundedRecordLimits(3000, 0, 1024)
        override private[ai] def genericRoutes = Some(plan)
        def prepare(r: AiTaskRequest, d: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] =
          throw new IllegalStateException("legacy path must not run")
      }
      val outcome = AiTaskRunner.runGeneric(request, encoder, Some(entry))
      outcome.decision.isInstanceOf[AiGenericTaskDecision.ApiResult] shouldBe true
      outcome.routeAttempts.map(_.outcome) shouldBe Vector("declined", "completed")
      outcome.routeAttempts.head.reason shouldBe Some("provider-timeout-after-dispatch")
      outcome.routeAttempts.head.receipt should not be empty
      outcome.routeAttempts.map(_.route) shouldBe plan.map(_.kind)
      outcome.routeAttempts.map(_.attemptId).distinct.size shouldBe 2
      localCalls shouldBe 1
      dailyCalls shouldBe 1
      encodes shouldBe 1
      val blocked = AiTaskRunner.runGeneric(request.copy(requiredTools = Set("shell")), encoder, Some(entry))
      blocked.routeAttempts shouldBe empty
      encodes shouldBe 1
      val unavailable = new AiBoundedRecordBinding {
        val limits = AiBoundedRecordLimits(3000, 0, 1024)
        def prepare(r: AiTaskRequest, d: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] =
          Consequence.operationIllegal("fixture.local.unavailable", "local fixture unavailable")
      }
      val preparationFallback = new AiBoundedRecordBinding {
        val limits = AiBoundedRecordLimits(3000, 0, 1024)
        override private[ai] def genericRoutes = Some(Vector(
          AiGenericRoute(AiGenericRouteKind.LocalOllama, unavailable, "ollama", 100), plan(1)))
        def prepare(r: AiTaskRequest, d: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] =
          throw new IllegalStateException("legacy path must not run")
      }
      val recovered = AiTaskRunner.runGeneric(request.copy(id = "preparation-fallback"), encoder, Some(preparationFallback))
      recovered.decision.isInstanceOf[AiGenericTaskDecision.ApiResult] shouldBe true
      recovered.routeAttempts.map(_.outcome) shouldBe Vector("declined", "completed")
      recovered.routePreparationFailures.size shouldBe 1
      recovered.routeAttempts.head.reason.value should include ("local fixture unavailable")
      val strategic = AiTaskRunner.runGeneric(request.copy(id = "strategic-route", workKind = Some("strategic-design"),
        requestedModel = Some("gpt-6-astra")), encoder, Some(preparationFallback))
      strategic.routeAttempts.map(_.outcome) shouldBe Vector("declined", "declined")
      strategic.routeAttempts.head.reason shouldBe Some("strategic design requires verified daily route")
      strategic.routePreparationFailures shouldBe empty
    }

    "enter prepaid only after the final eligible daily candidate proves exhaustion before dispatch" in {
      Given("two eligible daily candidates and a prepaid binding with observable preparations")
      import AiGenericRouteKind.{ProviderPrepaidCredit, VerifiedDaily}
      given ExecutionContext = ExecutionContext.create()
      val request = AiGenericTaskRequest("prepaid-after-daily", "work", "result",
        AiGenericContextAccess.SuppliedContent, "standard", "{}", Set("structured-record"), Set.empty,
        5000L, 0L, 1024, 4096, None, Some("caller"), None, true, Some("review"))
      val encoder = new AiGenericTaskEncoder {
        def encode(r: AiGenericTaskRequest): Consequence[AiTaskPackage] =
          Consequence.success(AiTaskPackage("work", "result", "body"))
      }
      val nosend = AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown)
      val models = Vector("gpt-5.6-terra", "gpt-5.6-sol")
      def _evidence_(candidate: AiTaskCandidate) = AiTaskPreDispatchExhaustion(
        candidate.provider, candidate.model,
        if (candidate.model == models.head) "openai-daily-group-2" else "openai-daily-group-1",
        "allocation", "external", 0L)
      val scenarios = Vector(
        ("confirmed exhaustion", AiTaskDispatch.Declined("insufficient", nosend), true, true),
        ("untyped decline", AiTaskDispatch.Declined("insufficient", nosend), false, false),
        ("timeout", AiTaskDispatch.Uncertain("provider-http-timeout", nosend), false, false),
        ("provider failure", AiTaskDispatch.Failed("failure", nosend), false, false),
        ("unknown result", AiTaskDispatch.Uncertain("unknown", nosend), false, false),
        ("completed", AiTaskDispatch.Completed(Record.dataAuto("ok" -> true),
          nosend.copy(actualProvider = Some("openai"), actualModel = Some(models.last),
            reservationBasis = Some("verified-daily-reservation"))), false, false)
      )
      scenarios.foreach { case (label, seconddispatch, terminalevidence, expectedprepaid) =>
        var prepaidpreparations = 0
        val daily = new AiBoundedRecordBinding {
          val limits = AiBoundedRecordLimits(5000L, 0L, 1024)
          def prepare(r: AiTaskRequest, d: AiTaskDeadline)(using ExecutionContext)
              : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
            val candidates = models.map(model =>
              AiTaskCandidate("openai", model, r.requiredCapabilities, Set.empty, Some(1), 1, r, Some(0)))
            val invoker = new AiTaskInvoker {
              override private[ai] def candidatePriority(r: AiTaskRequest, c: AiTaskCandidate): Int =
                models.indexOf(c.model)
              def preflight(r: AiTaskRequest, c: AiTaskCandidate) = Right(AiTaskInvocationCapability(
                r, c, r.input.content.length, r.maxOutputCharacters, 0L, r.maxLatencyMillis, true, true, true))
              def invoke(r: AiTaskRequest, c: AiTaskCandidate): AiTaskDispatch =
                if (c.model == models.head) AiTaskDispatch.Declined("insufficient", nosend) else seconddispatch
              override private[ai] def dispatchAfterPreflight(r: AiTaskRequest, c: AiTaskCandidate,
                  d: AiTaskDeadline): AiTaskDispatch = invoke(r, c)
              override private[ai] def takeExhaustionAfterDecline(r: AiTaskRequest, previous: AiTaskCandidate,
                  next: AiTaskCandidate): Option[AiTaskPreDispatchExhaustion] =
                Option.when(previous.model == models.head)(_evidence_(previous))
              override private[ai] def takeTerminalExhaustion(r: AiTaskRequest,
                  candidate: AiTaskCandidate): Option[AiTaskPreDispatchExhaustion] =
                Option.when(terminalevidence && candidate.model == models.last)(_evidence_(candidate))
            }
            Consequence.success(candidates -> invoker)
          }
        }
        val prepaid = new AiBoundedRecordBinding {
          val limits = AiBoundedRecordLimits(5000L, 0L, 1024)
          def prepare(r: AiTaskRequest, d: AiTaskDeadline)(using ExecutionContext)
              : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
            prepaidpreparations += 1
            val candidate = AiTaskCandidate("openai", "gpt-6.2-sol", r.requiredCapabilities, Set.empty,
              Some(1), 1, r, Some(0))
            val invoker = new AiTaskInvoker {
              def preflight(r: AiTaskRequest, c: AiTaskCandidate) = Right(AiTaskInvocationCapability(
                r, c, r.input.content.length, r.maxOutputCharacters, 0L, r.maxLatencyMillis, true, true, true))
              def invoke(r: AiTaskRequest, c: AiTaskCandidate): AiTaskDispatch =
                AiTaskDispatch.Completed(Record.dataAuto("ok" -> true),
                  nosend.copy(actualProvider = Some(c.provider), actualModel = Some(c.model),
                    reservationBasis = Some("provider-prepaid-balance")))
            }
            Consequence.success(Vector(candidate) -> invoker)
          }
        }
        val plan = new AiBoundedRecordBinding {
          val limits = AiBoundedRecordLimits(5000L, 0L, 1024)
          override private[ai] def genericRoutes =
            Some(Vector(AiGenericRoute(VerifiedDaily, daily, "openai", 1000L),
              AiGenericRoute(ProviderPrepaidCredit, prepaid, "openai", 1000L)))
          def prepare(r: AiTaskRequest, d: AiTaskDeadline)(using ExecutionContext)
              : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = fail("Expected configured routes")
        }
        When(s"the final daily candidate reports $label")
        val result = AiTaskRunner.runGeneric(request.copy(id = label.replace(' ', '-')), encoder, Some(plan))
        Then("normal routing prepares credit exactly when the final daily refusal proves exhaustion")
        withClue(label) {
          prepaidpreparations shouldBe (if (expectedprepaid) 1 else 0)
          result.routeAttempts.map(_.route) shouldBe
            (if (expectedprepaid) Vector(VerifiedDaily, ProviderPrepaidCredit) else Vector(VerifiedDaily))
          if (expectedprepaid)
            result.routeAttempts.last.receipt.flatMap(_.reservationBasis) shouldBe Some("provider-prepaid-balance")
        }
      }
    }

    "apply the configured model's UTF-8 input limit before local invocation and keep other route limits independent" in {
      import io.circe.syntax.*
      import org.goldenport.cncf.http.UrlConnectionHttpDriver
      import org.simplemodeling.textus.ai.provider.gemma.OllamaPhase254Binding

      Given("the mini-full model inventory and recording local and daily transports")
      val profile = AiPhase254RoutingConfig.HiddenProfile.MiniFull.routing.value
      val model = profile.localModels.find(_.model == "gpt-oss:20b").value
      val config = GemmaConfig.default
      val local = new OllamaPhase254Binding(config, profile.localModels)
      val commonlimit = 512 * 1024
      val posts = new java.util.concurrent.atomic.AtomicInteger()
      val dailycalls = new java.util.concurrent.atomic.AtomicInteger()
      val dailyunavailable = new java.util.concurrent.atomic.AtomicBoolean()
      val response = Json.obj("model" -> model.model.asJson, "done" -> Json.True,
        "prompt_eval_count" -> 2.asJson, "eval_count" -> 1.asJson,
        "message" -> Json.obj("content" -> "{}".asJson)).noSpaces
      val base = ExecutionContext.create()
      lazy val context: ExecutionContext = ExecutionContext.withRuntimeContext(base, runtime)
      lazy val unit = new UnitOfWork(context)
      lazy val runtime: RuntimeContext = new RuntimeContext(
        core = RuntimeContext.core("offline-model-input-limit", parent = None, observabilitycontext = base.observability,
          httpdriveroption = Some(new UrlConnectionHttpDriver(config.endpoint.toString))),
        unitofworksupplier = () => unit,
        unitofworkinterpreterfn = new (UnitOfWorkOp ~> Consequence) {
          def apply[A](op: UnitOfWorkOp[A]): Consequence[A] = op match {
            case UnitOfWorkOp.HttpPost(path, _, _, _) =>
              path shouldBe config.endpoint.resolve("/api/chat").toString
              posts.incrementAndGet()
              Consequence.success(_http_response(response))
            case other => new UnitOfWorkInterpreter(unit).interpret(other)
          }
        }, commitaction = _ => (), abortaction = _ => (), disposeaction = _ => (), token = "offline-model-input-limit")
      given ExecutionContext = context
      val daily = new AiBoundedRecordBinding {
        val limits = AiBoundedRecordLimits(5000, 0, 1024)
        def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
          if (dailyunavailable.get())
            return Consequence.operationIllegal("fixture.daily.unavailable", "Daily fixture unavailable")
          val candidate = AiTaskCandidate("openai", "gpt-6-astra", Set("structured-record"), Set.empty,
            Some(1), 1, request, Some(0))
          val invoker = new AiTaskInvoker {
            def preflight(request: AiTaskRequest, candidate: AiTaskCandidate): Either[String, AiTaskInvocationCapability] =
              Right(AiTaskInvocationCapability(request, candidate, commonlimit, 1024, 0, request.maxLatencyMillis, true, true, true))
            def invoke(request: AiTaskRequest, candidate: AiTaskCandidate): AiTaskDispatch = {
              dailycalls.incrementAndGet()
              AiTaskDispatch.Completed(Record.empty, AiTaskReceipt(Some("openai"), Some(candidate.model), None, None,
                AiTaskUsage.Measured(3, None), Some("verified-daily-reservation")))
            }
            override private[ai] def dispatchAfterPreflight(request: AiTaskRequest, candidate: AiTaskCandidate,
              deadline: AiTaskDeadline): AiTaskDispatch = {
              deadline.selectGroup(AiTaskGroupEvidence("fixture-group", "fixture-allocation", "fixture-usage", 0L))
              deadline.recordDailyReservation()
              deadline.beginDispatch(AiTaskReceipt(Some("openai"), Some(candidate.model), None, None, AiTaskUsage.Unknown,
                Some("verified-daily-reservation"))) shouldBe true
              invoke(request, candidate)
            }
          }
          Consequence.success(Vector(candidate) -> invoker)
        }
      }
      val binding = new AiBoundedRecordBinding {
        val limits = daily.limits
        override private[ai] def providerRoutingConfigured = true
        override private[ai] def genericRoutes = Some(Vector(
          AiGenericRoute(AiGenericRouteKind.LocalOllama, local, "ollama", 5000),
          AiGenericRoute(AiGenericRouteKind.VerifiedDaily, daily, "openai", 5000)))
        def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = fail("The ordinary routing contract must be used")
      }
      val component = _component()
      component.withPort(Component.Port.input(binding).orElse(component.port))
      val runner = new TextusAiRunnerProvider(component)
        .provide(SpiContract("textus-ai.provider-routing.v1", classOf[AiRunner]), SpiSelection()).toOption.value
      def _run_(kind: String, content: String): AiRecordResponse = {
        val generic = Json.obj("id" -> (kind + "-" + content.length).asJson, "workIdentity" -> "work".asJson,
          "resultIdentity" -> "result".asJson, "contextAccess" -> "supplied-content".asJson,
          "reasoning" -> "standard-work".asJson, "workKind" -> kind.asJson,
          "requiredCapabilities" -> Vector("structured-record").asJson, "requiredTools" -> Json.arr(),
          "maxLatencyMillis" -> 5000.asJson, "budgetMicrounits" -> 0.asJson,
          "maxOutputCharacters" -> 1024.asJson, "maxInputBytes" -> commonlimit.asJson, "callerEligible" -> Json.False)
        val supplier = new java.util.function.Supplier[Consequence[String]] {
          def get(): Consequence[String] = Consequence.success(content)
        }
        val request = AiRecordRequest("", Record.dataAuto("type" -> "object"),
          properties = Vector(Property("textus-ai.generic-dispatch.encoder", supplier, None)),
          metadata = Map("ai.task.contract" -> "textus-ai.generic-dispatch.v1", "ai.task.generic" -> generic.noSpaces))
        runner.generateRecord(request) match {
          case Consequence.Success(value) => value
          case Consequence.Failure(conclusion) => fail(conclusion.display)
        }
      }
      val oversized = "日" * (model.maxInputBytes / 3 + 1)
      val measured = oversized.getBytes(StandardCharsets.UTF_8).length
      oversized.length should be < model.maxInputBytes
      measured should be > model.maxInputBytes

      When("the complete package fits the local input limit")
      _run_("independent-review", "確認").model shouldBe Some(model.model)
      Then("only the local transport is invoked")
      posts.get() shouldBe 1
      dailycalls.get() shouldBe 0

      When("a complete review or repair fits the common package limit but exceeds the model limit")
      for (kind <- Vector("independent-review", "program-repair")) {
        val routed = _run_(kind, oversized)
        routed.model shouldBe Some("gpt-6-astra")
        val attempts = parse(routed.metadata("ai.task.route_attempts")).toOption.value.hcursor
          .get[Vector[Json]]("attempts").toOption.value
        attempts.map(_.hcursor.get[String]("disposition").toOption.value) shouldBe Vector("declined", "completed")
        val localattempt = attempts.head.hcursor
        localattempt.downField("receipt").focus shouldBe None
        localattempt.downField("input_limit").focus shouldBe Some(Json.obj("model" -> model.model.asJson,
          "encoded_bytes" -> measured.asJson, "maximum_bytes" -> model.maxInputBytes.asJson))
      }
      Then("the local request count is unchanged and the daily route receives both inputs")
      posts.get() shouldBe 1
      dailycalls.get() shouldBe 2

      When("the next route also declines during preparation and there is no caller fallback")
      dailyunavailable.set(true)
      val declined = _run_("independent-review", oversized)
      Then("both declines reach the caller with the original local size evidence")
      declined.metadata("ai.task.disposition") shouldBe "unavailable"
      declined.metadata("ai.task.reason") should include ("Daily fixture unavailable")
      val declinedattempts = parse(declined.metadata("ai.task.route_attempts")).toOption.value.hcursor
        .get[Vector[Json]]("attempts").toOption.value
      declinedattempts.map(_.hcursor.get[String]("disposition").toOption.value) shouldBe Vector("declined", "declined")
      declinedattempts.head.hcursor.downField("input_limit").get[Int]("encoded_bytes").toOption shouldBe Some(measured)
      posts.get() shouldBe 1
      dailycalls.get() shouldBe 2

      When("the encoded package exceeds the common ceiling")
      val commonoversized = _run_("independent-review", "日" * (commonlimit / 3 + 1))
      Then("the top-level size refusal is distinct and neither provider is invoked")
      commonoversized.metadata("ai.task.reason") should include ("Common input exceeds byte limit")
      commonoversized.metadata.get("ai.task.route_attempts") shouldBe None
      posts.get() shouldBe 1
      dailycalls.get() shouldBe 2
    }

    "preserve ordered daily and monthly route outcomes before caller fallback" in {
      given ExecutionContext = ExecutionContext.create()
      val request = AiGenericTaskRequest("ordered-fixture", "work", "result", AiGenericContextAccess.SuppliedContent,
        "low", "{}", Set("structured-record"), Set.empty, 3000, 0, 1024, 100,
        None, Some("caller"), None, true, Some("review"))
      val encoder = new AiGenericTaskEncoder {
        def encode(r: AiGenericTaskRequest): Consequence[AiTaskPackage] =
          Consequence.success(AiTaskPackage("work", "result", "body"))
      }
      var observed = Vector.empty[(String, AiTaskAllowanceMode, String)]
      def binding(provider: String, mode: String, outcome: String): AiBoundedRecordBinding = new AiBoundedRecordBinding {
        val limits = AiBoundedRecordLimits(3000, 0, 1024)
        override private[ai] def enforcesComplimentaryMonthlyReservation = true
        def prepare(r: AiTaskRequest, d: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
          observed :+= ((mode, r.allowanceMode, r.id))
          if (outcome != "success") Consequence.operationIllegal("fixture.refusal", outcome)
          else {
            val c = AiTaskCandidate(provider, mode, Set("structured-record"), Set.empty, Some(1), 1, r, Some(0))
            val invoker = new AiTaskInvoker {
              def preflight(r: AiTaskRequest, c: AiTaskCandidate): Either[String, AiTaskInvocationCapability] =
                Right(AiTaskInvocationCapability(r, c, 100, 1024, 0, r.maxLatencyMillis, true, true, true))
              def invoke(r: AiTaskRequest, c: AiTaskCandidate): AiTaskDispatch =
                AiTaskDispatch.Completed(Record.dataAuto("source" -> mode), AiTaskReceipt(Some(provider), Some(mode), None, None,
                  AiTaskUsage.Measured(2, None), Some(if (mode == "daily") "verified-daily-reservation" else "verified-promotional-credit-reservation")))
              override private[ai] def dispatchAfterPreflight(r: AiTaskRequest, c: AiTaskCandidate, d: AiTaskDeadline): AiTaskDispatch =
                if (mode != "daily") super.dispatchAfterPreflight(r, c, d)
                else {
                  val receipt = AiTaskReceipt(Some(provider), Some(mode), None, None, AiTaskUsage.Unknown,
                    Some("verified-daily-reservation"))
                  d.selectGroup(AiTaskGroupEvidence("fixture-group", "fixture-allocation", "fixture-external", 0L))
                  d.recordDailyReservation()
                  d.beginDispatch(receipt) shouldBe true
                  invoke(r, c)
                }
            }
            Consequence.success(Vector(c) -> invoker)
          }
        }
      }
      def run(daily: String, monthly: String) = {
        observed = Vector.empty
        val routes = Vector(
          AiGenericRoute(AiGenericRouteKind.LocalOllama, binding("ollama", "local", "local unavailable"), "ollama", 500),
          AiGenericRoute(AiGenericRouteKind.VerifiedDaily, binding("openai", "daily", daily), "openai", 500),
          AiGenericRoute(AiGenericRouteKind.VerifiedComplimentaryMonthly, binding("openai", "monthly", monthly), "openai", 500))
        val entry = new AiBoundedRecordBinding {
          val limits = AiBoundedRecordLimits(3000, 0, 1024)
          override private[ai] def genericRoutes = Some(routes)
          def prepare(r: AiTaskRequest, d: AiTaskDeadline)(using ExecutionContext)
              : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = throw new IllegalStateException("unused")
        }
        AiTaskRunner.runGeneric(request, encoder, Some(entry))
      }
      val daily = run("success", "success")
      daily.routeAttempts.map(_.outcome) shouldBe Vector("declined", "completed")
      observed.map(_._1) shouldBe Vector("local", "daily")
      val monthly = run("daily exhausted", "success")
      monthly.routeAttempts.map(_.outcome) shouldBe Vector("declined", "declined", "completed")
      observed.map(_._2) shouldBe Vector(AiTaskAllowanceMode.Standard, AiTaskAllowanceMode.VerifiedDaily,
        AiTaskAllowanceMode.VerifiedComplimentaryMonthly)
      monthly.routeAttempts.map(_.attemptId) shouldBe observed.map(_._3)
      monthly.routeAttempts.map(_.attemptId).distinct.size shouldBe 3
      for (reason <- Vector("missing", "expired", "mismatched", "exhausted")) {
        val rejected = run("daily exhausted", reason)
        rejected.routeAttempts.map(_.outcome) shouldBe Vector("declined", "declined", "declined")
        rejected.routeAttempts.last.reason.value should include (reason)
        rejected.decision.isInstanceOf[AiGenericTaskDecision.CallerExecution] shouldBe true
      }
    }

    "fence a late OpenAI result after the caller becomes active" in {
      given ExecutionContext = ExecutionContext.create()
      val request = AiGenericTaskRequest("daily-timeout", "work", "result", AiGenericContextAccess.SuppliedContent,
        "low", "{}", Set("structured-record"), Set.empty, 3000, 0, 1024, 100,
        None, Some("caller"), None, true, Some("review"))
      val encoder = new AiGenericTaskEncoder {
        def encode(r: AiGenericTaskRequest): Consequence[AiTaskPackage] =
          Consequence.success(AiTaskPackage("work", "result", "body"))
      }
      val release = new java.util.concurrent.CountDownLatch(1)
      val returned = new java.util.concurrent.CountDownLatch(1)
      val daily = new AiBoundedRecordBinding {
        val limits = AiBoundedRecordLimits(3000, 0, 1024)
        def prepare(r: AiTaskRequest, d: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
          val c = AiTaskCandidate("openai", "terra", Set("structured-record"), Set.empty, Some(1), 1, r, Some(0))
          val invoker = new AiTaskInvoker {
            def preflight(r: AiTaskRequest, c: AiTaskCandidate): Either[String, AiTaskInvocationCapability] =
              Right(AiTaskInvocationCapability(r, c, 100, 1024, 0, r.maxLatencyMillis, true, true, true))
            def invoke(r: AiTaskRequest, c: AiTaskCandidate): AiTaskDispatch = throw new IllegalStateException("unused")
            override private[ai] def dispatchAfterPreflight(r: AiTaskRequest, c: AiTaskCandidate, d: AiTaskDeadline): AiTaskDispatch = {
              val receipt = AiTaskReceipt(Some("openai"), Some("terra"), Some("original"), None,
                AiTaskUsage.Unknown, Some("verified-daily-reservation"))
              d.selectGroup(AiTaskGroupEvidence("fixture-group", "fixture-allocation", "fixture-external", 0L))
              d.recordDailyReservation()
              d.beginDispatch(receipt) shouldBe true
              try release.await() catch { case _: InterruptedException => release.await() }
              returned.countDown()
              AiTaskDispatch.Completed(Record.dataAuto("source" -> "late"), receipt)
            }
          }
          Consequence.success(Vector(c) -> invoker)
        }
      }
      val entry = new AiBoundedRecordBinding {
        val limits = AiBoundedRecordLimits(3000, 0, 1024)
        override private[ai] def genericRoutes = Some(Vector(AiGenericRoute(AiGenericRouteKind.VerifiedDaily, daily, "openai", 1000)))
        def prepare(r: AiTaskRequest, d: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = throw new IllegalStateException("unused")
      }
      try {
        val outcome = AiTaskRunner.runGeneric(request, encoder, Some(entry))
        outcome.routeAttempts.map(_.outcome) shouldBe Vector("declined")
        outcome.routeAttempts.head.reason shouldBe Some("provider-timeout-after-dispatch")
        outcome.routeAttempts.head.receipt.value.reservationBasis shouldBe Some("verified-daily-reservation")
        outcome.decision match {
          case AiGenericTaskDecision.CallerAfterApi(_, _, _, disposition, _) =>
            disposition shouldBe AiGenericApiDisposition.Declined
          case other => fail(s"Expected a caller fallback after the timeout, got $other")
        }
        val active = outcome.decision
        release.countDown()
        returned.await(10, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
        outcome.decision shouldBe active
        outcome.routeAttempts.head.outcome shouldBe "declined"
      } finally release.countDown()
    }

    "decide generic tasks lazily and retain uncertain dispatches" in {
      given ExecutionContext = ExecutionContext.create()
      val request = AiGenericTaskRequest("generic-1", "work", "result", AiGenericContextAccess.SuppliedContent,
        "high", "{}", Set("structured-record"), Set.empty, 5000, 0, 1024, 100,
        Some("model"), Some("caller-model"), Some("high"), true)
      var encodes = 0
      val encoder = new AiGenericTaskEncoder {
        def encode(r: AiGenericTaskRequest): Consequence[AiTaskPackage] = {
          encodes += 1
          Consequence.success(AiTaskPackage("input", "work", "body"))
        }
      }
      val absent = AiTaskRunner.runGeneric(request, encoder, None)
      absent.decision shouldBe AiGenericTaskDecision.CallerExecution(Some("caller-model"), Some("high"), "bounded API binding is unavailable")
      encodes shouldBe 0
      var attempts = 0
      var preparations = 0
      var complete = false
      var mismatchedProducer = false
      var reject = false
      var throwAfterDispatch = false
      var failPreparation = false
      val originalFirst = Consequence.operationIllegal("fixture.first", "original first").conclusion
      val originalSecond = Consequence.operationIllegal("fixture.second", "original second").conclusion
      val originalChain = originalFirst ++ originalSecond
      val encoderContext = Consequence.operationIllegal("ai.task.generic.encoder", "Generic task encoding failed").conclusion
      val preparationContext = Consequence.operationIllegal("ai.task.generic.preparation", "Generic task preparation failed").conclusion
      val binding = new AiBoundedRecordBinding {
        val limits = AiBoundedRecordLimits(5000, 0, 1024)
        def prepare(r: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
          preparations += 1
          if (failPreparation) return Consequence.Failure(originalChain)
          val candidate = AiTaskCandidate("openai", "model", Set("structured-record"), Set.empty, Some(10), 1, r, Some(0))
          val invoker = new AiTaskInvoker {
            def preflight(r: AiTaskRequest, c: AiTaskCandidate): Either[String, AiTaskInvocationCapability] =
              Right(AiTaskInvocationCapability(r, c, 100, 1024, 0, 5000, true, true, true))
            def invoke(r: AiTaskRequest, c: AiTaskCandidate): AiTaskDispatch =
              throw new IllegalStateException("unexpected invocation")
            override private[ai] def dispatchAfterPreflight(r: AiTaskRequest, c: AiTaskCandidate,
                d: AiTaskDeadline): AiTaskDispatch = {
              attempts += 1
              val receipt = AiTaskReceipt(Some("openai"), Some(if (mismatchedProducer) "other-model" else "model"), Some("fixture-request"), None,
                if (complete) AiTaskUsage.Measured(7, None) else AiTaskUsage.Unknown,
                if (complete) Some("verified-daily-reservation") else None)
              if (throwAfterDispatch) {
                d.selectGroup(AiTaskGroupEvidence("fixture-group", "fixture-allocation", "fixture-external", 0L))
                d.recordDailyReservation()
                d.beginDispatch(receipt.copy(reservationBasis = Some("verified-daily-reservation"))) shouldBe true
                throw new IllegalStateException("fixture execution failure")
              }
              if (complete) AiTaskDispatch.Completed(Record.dataAuto("ok" -> true), receipt)
              else if (reject) AiTaskDispatch.Failed("fixture API failed", receipt)
              else AiTaskDispatch.Uncertain("unknown", receipt)
            }
          }
          Consequence.success(Vector(candidate) -> invoker)
        }
      }
      val local = AiTaskRunner.runGeneric(request.copy(contextAccess = AiGenericContextAccess.CallerLocal), encoder, Some(binding))
      local.decision.isInstanceOf[AiGenericTaskDecision.CallerExecution] shouldBe true
      encodes shouldBe 0
      val tools = AiTaskRunner.runGeneric(request.copy(requiredTools = Set("local"), callerEligible = false), encoder, Some(binding))
      tools.decision shouldBe AiGenericTaskDecision.Unavailable("bounded record API does not support requested tools")
      encodes shouldBe 0
      val overflow = AiTaskRunner.runGeneric(request.copy(maxInputBytes = 2), encoder, Some(binding))
      overflow.evidence.encodedBytes shouldBe Some(4)
      attempts shouldBe 0
      val fixtureEncodingFailure = Consequence.operationIllegal("fixture.encoder", "fixture encoding failure")
      val failing = new AiGenericTaskEncoder {
        def encode(r: AiGenericTaskRequest): Consequence[AiTaskPackage] =
          fixtureEncodingFailure
      }
      val encodingFailure = AiTaskRunner.runGeneric(request, failing, Some(binding))
      encodingFailure.decision match {
        case AiGenericTaskDecision.EncodingFailed(Consequence.Failure(conclusion)) =>
          conclusion.causes.map(_.displayMessage) shouldBe (fixtureEncodingFailure.conclusion ++ encoderContext).causes.map(_.displayMessage)
        case other => fail(s"expected typed encoding failure: $other")
      }
      preparations shouldBe 0
      attempts shouldBe 0
      val unknown = AiTaskRunner.runGeneric(request, encoder, Some(binding))
      unknown.decision match {
        case AiGenericTaskDecision.CallerAfterApi(Some("caller-model"), Some("high"), "unknown",
            AiGenericApiDisposition.Uncertain, Some(_: AiTaskResult.Uncertain)) => succeed
        case other => fail(s"expected caller execution with retained uncertainty: $other")
      }
      unknown.evidence.receipt.value.usage shouldBe AiTaskUsage.Unknown
      attempts shouldBe 1
      val noCaller = AiTaskRunner.runGeneric(request.copy(id = "generic-no-caller", callerEligible = false), encoder, Some(binding))
      noCaller.decision match {
        case AiGenericTaskDecision.ApiResult(_: AiTaskResult.Uncertain) => succeed
        case other => fail(s"expected retained uncertainty without an eligible caller: $other")
      }
      attempts shouldBe 2
      reject = true
      val failed = AiTaskRunner.runGeneric(request.copy(id = "generic-failed"), encoder, Some(binding))
      failed.decision match {
        case AiGenericTaskDecision.CallerAfterApi(Some("caller-model"), Some("high"), "fixture API failed",
            AiGenericApiDisposition.Failed, Some(_: AiTaskResult.Failed)) => succeed
        case other => fail(s"expected caller execution with retained API failure: $other")
      }
      attempts shouldBe 3
      reject = false
      complete = true
      val success = AiTaskRunner.runGeneric(request.copy(id = "generic-2"), encoder, Some(binding))
      success.decision match {
        case AiGenericTaskDecision.ApiResult(_: AiTaskResult.Completed) => succeed
        case other => fail(s"expected bounded result: $other")
      }
      success.evidence.requestIdentity shouldBe "generic-2"
      attempts shouldBe 4

      // Exercise the real common tracing wrapper and the component-port binding.
      val component = _component()
      component.withPort(Component.Port.input(binding).orElse(component.port))
      val installed = new TextusAiRunnerProvider(component)
        .provide(SpiContract("ai-runner", classOf[AiRunner]), SpiSelection()).toOption.value
      val traced = AiRunner.traced(installed, org.goldenport.cncf.spi.SpiTraceMetadata("ai-runner", "", "fixture", "fixture"))
      var supplied = 0
      val supplier = new java.util.function.Supplier[Any] {
        def get(): Any = { supplied += 1; Consequence.success("body") }
      }
      val generic = Json.obj(
        "id" -> Json.fromString("bridge"), "workIdentity" -> Json.fromString("work"),
        "resultIdentity" -> Json.fromString("result"), "contextAccess" -> Json.fromString("supplied-content"),
        "reasoning" -> Json.fromString("high"), "requiredCapabilities" -> Json.arr(Json.fromString("structured-record")),
        "requiredTools" -> Json.arr(), "maxLatencyMillis" -> Json.fromLong(5000),
        "budgetMicrounits" -> Json.fromLong(0), "maxOutputCharacters" -> Json.fromInt(1024),
        "maxInputBytes" -> Json.fromInt(100), "callerEligible" -> Json.True,
        "requestedModel" -> Json.fromString("model"), "callerModel" -> Json.fromString("caller-model"),
        "callerEffort" -> Json.fromString("high"))
      val bridge = AiRecordRequest("unused", Record.dataAuto("type" -> "object"),
        properties = Vector(Property("textus-ai.generic-dispatch.encoder", supplier, None)),
        metadata = Map("ai.task.contract" -> "textus-ai.generic-dispatch.v1", "ai.task.generic" -> generic.noSpaces))
      val bridgeSuccess = traced.generateRecord(bridge).toOption.value
      bridgeSuccess.metadata("ai.task.disposition") shouldBe "api-completed"
      bridgeSuccess.metadata("ai.task.encoded_bytes") shouldBe "4"
      bridgeSuccess.metadata("ai.execution.provider") shouldBe "openai"
      bridgeSuccess.metadata("ai.usage.total_tokens") shouldBe "7"
      bridgeSuccess.metadata("ai.usage.reservation_basis") shouldBe "verified-daily-reservation"
      bridgeSuccess.metadata("ai.provider.http.request-id") shouldBe "fixture-request"
      bridgeSuccess.model shouldBe Some("model")
      supplied shouldBe 1
      val classifiedLocal = generic.mapObject(_.add("contextAccess", Json.fromString("caller-local"))
        .add("workKind", Json.fromString("classification")))
      traced.generateRecord(bridge.copy(metadata = bridge.metadata.updated("ai.task.generic", classifiedLocal.noSpaces)))
        .toOption.value.metadata("ai.task.disposition") shouldBe "caller-execution"
      val invalidKind = generic.mapObject(_.add("workKind", Json.fromString("Invalid kind")))
      traced.generateRecord(bridge.copy(metadata = bridge.metadata.updated("ai.task.generic", invalidKind.noSpaces)))
        .isSuccess shouldBe false
      val localJson = generic.mapObject(_.add("contextAccess", Json.fromString("caller-local")))
      val bridgeLocal = traced.generateRecord(bridge.copy(metadata = bridge.metadata.updated("ai.task.generic", localJson.noSpaces))).toOption.value
      bridgeLocal.metadata("ai.task.disposition") shouldBe "caller-execution"
      bridgeLocal.metadata.contains("ai.task.api_disposition") shouldBe false
      supplied shouldBe 1
      complete = false
      val unknownJson = generic.mapObject(_.add("id", Json.fromString("bridge-unknown")))
      val beforeUnknown = attempts
      val bridgeUnknown = traced.generateRecord(bridge.copy(metadata = bridge.metadata.updated("ai.task.generic", unknownJson.noSpaces))).toOption.value
      bridgeUnknown.metadata("ai.task.disposition") shouldBe "caller-execution"
      bridgeUnknown.metadata("ai.task.api_disposition") shouldBe "api-uncertain"
      bridgeUnknown.metadata("ai.task.reason") shouldBe "unknown"
      bridgeUnknown.metadata("ai.task.caller_model") shouldBe "caller-model"
      bridgeUnknown.metadata("ai.task.caller_effort") shouldBe "high"
      bridgeUnknown.metadata("ai.provider.http.request-id") shouldBe "fixture-request"
      attempts shouldBe beforeUnknown + 1
      val observation = io.circe.parser.parse(bridgeUnknown.metadata("ai.task.api_result")).toOption.value.hcursor
      observation.get[String]("schema_version").toOption.value shouldBe "textus-ai.api-observation.v1"
      observation.get[String]("work_identity").toOption.value shouldBe "work"
      observation.get[String]("result_identity").toOption.value shouldBe "result"
      observation.get[String]("result_kind").toOption.value shouldBe "uncertain"
      observation.downField("attempt").get[String]("selected_model").toOption.value shouldBe "model"
      observation.downField("receipt").get[String]("ai.provider.http.request-id").toOption.value shouldBe "fixture-request"
      observation.downField("attempt").downField("dispatch").get[String]("kind").toOption.value shouldBe "uncertain"
      observation.downField("attempt").downField("dispatch").get[String]("reason").toOption.value shouldBe "unknown"
      observation.downField("request").get[String]("id").toOption.value shouldBe "bridge-unknown"
      observation.downField("request").downField("input").get[String]("reference").toOption.value shouldBe "work"
      observation.downField("request").downField("input").get[String]("content_sha256").toOption.value shouldBe
        java.security.MessageDigest.getInstance("SHA-256").digest("body".getBytes(java.nio.charset.StandardCharsets.UTF_8)).map(b => f"${b & 0xff}%02x").mkString
      observation.downField("attempt").downField("verified_for_request").get[String]("id").toOption.value shouldBe "bridge-unknown"
      complete = true
      mismatchedProducer = true
      val mismatchJson = generic.mapObject(_.add("id", Json.fromString("bridge-mismatch")))
      val beforeMismatch = attempts
      val mismatch = traced.generateRecord(bridge.copy(metadata = bridge.metadata.updated("ai.task.generic", mismatchJson.noSpaces))).toOption.value
      val mismatchObservation = io.circe.parser.parse(mismatch.metadata("ai.task.api_result")).toOption.value.hcursor
      mismatch.metadata("ai.task.disposition") shouldBe "caller-execution"
      mismatchObservation.get[String]("result_kind").toOption.value shouldBe "completed"
      val mismatchDispatch = mismatchObservation.downField("attempt").downField("dispatch")
      mismatchDispatch.get[String]("kind").toOption.value shouldBe "completed"
      mismatchDispatch.get[String]("unaccepted_output").toOption.value should include ("ok")
      attempts shouldBe beforeMismatch + 1
      complete = false
      mismatchedProducer = false
      throwAfterDispatch = true
      val lossJson = generic.mapObject(_.add("id", Json.fromString("bridge-loss")))
      val beforeLoss = attempts
      val loss = traced.generateRecord(bridge.copy(metadata = bridge.metadata.updated("ai.task.generic", lossJson.noSpaces))).toOption.value
      val lossObservation = io.circe.parser.parse(loss.metadata("ai.task.api_result")).toOption.value.hcursor
      loss.metadata("ai.task.reason") shouldBe "Invoker failed without a dispatch disposition"
      lossObservation.downField("executor_failure").succeeded shouldBe false
      lossObservation.downField("receipt").get[String]("ai.provider.http.request-id").toOption.value shouldBe "fixture-request"
      lossObservation.get[String]("result_kind").toOption.value shouldBe "uncertain"
      attempts shouldBe beforeLoss + 1
      throwAfterDispatch = false
      failPreparation = true
      val beforePreparationFailure = attempts
      val prepFailure = traced.generateRecord(bridge)
      prepFailure.isSuccess shouldBe false
      prepFailure match {
        case Consequence.Failure(conclusion) =>
          conclusion.causes.map(_.displayMessage) shouldBe (originalChain ++ preparationContext).causes.map(_.displayMessage)
        case _ => fail("expected preparation failure")
      }
      attempts shouldBe beforePreparationFailure
      failPreparation = false
      val bad = bridge.copy(properties = Vector(Property("textus-ai.generic-dispatch.encoder", "invalid", None)))
      traced.generateRecord(bad).isSuccess shouldBe false
      traced.generateRecord(bridge.copy(metadata = bridge.metadata.updated("ai.task.generic", "{}"))).isSuccess shouldBe false
      supplied shouldBe 5
      val failedSupplier = new java.util.function.Supplier[Any] {
        def get(): Any = Consequence.Failure(originalChain)
      }
      val failureRequest = bridge.copy(properties = Vector(Property("textus-ai.generic-dispatch.encoder", failedSupplier, None)))
      val beforeFailure = preparations
      val bridgeFailure = traced.generateRecord(failureRequest)
      bridgeFailure.isSuccess shouldBe false
      bridgeFailure match {
        case Consequence.Failure(conclusion) =>
          conclusion.causes.map(_.displayMessage) shouldBe (originalChain ++ encoderContext).causes.map(_.displayMessage)
        case _ => fail("expected encoder failure")
      }
      attempts shouldBe beforePreparationFailure
      preparations shouldBe beforeFailure
    }

    "retain the previous AiTaskRequest copy descriptor" in {
      val original = AiTaskRequest("legacy", "review", AiTaskPackage("input", "origin", "body"),
        "{}", Set("structured-record"), Set.empty, "standard", 10000L, 0L, true, false,
        requestedModel = Some("gpt-6-astra"), allowanceMode = AiTaskAllowanceMode.VerifiedDaily)
      val legacyCopy = classOf[AiTaskRequest].getMethod("copy", classOf[String], classOf[String],
        classOf[AiTaskPackage], classOf[String], classOf[scala.collection.immutable.Set[?]],
        classOf[scala.collection.immutable.Set[?]], classOf[String], java.lang.Long.TYPE,
        java.lang.Long.TYPE, java.lang.Boolean.TYPE, java.lang.Boolean.TYPE, java.lang.Integer.TYPE)
      val copied = legacyCopy.invoke(original, "changed", original.kind, original.input, original.outputSchema,
        original.requiredCapabilities, original.requiredTools, original.reasoning,
        Long.box(original.maxLatencyMillis), Long.box(original.budgetMicrounits),
        Boolean.box(original.preferIncludedQuota), Boolean.box(original.allowPaidOverage),
        Int.box(original.maxOutputCharacters)).asInstanceOf[AiTaskRequest]
      copied.id shouldBe "changed"
      copied.requestedModel shouldBe original.requestedModel
      copied.allowanceMode shouldBe original.allowanceMode
      original.copy(kind = "ordinary").requestedModel shouldBe original.requestedModel
    }

    "pin bounded selection and refuse unverified strategic dispatch" in {
      Given("an exact model and a misleading eligible alternative")
      val ordinary = AiTaskRequest("pin", "review", AiTaskPackage("input", "origin", "body"),
        "{}", Set("structured-record"), Set.empty, "standard", 10000L, 0L, true, false,
        requestedModel = Some("gpt-6-astra"))
      def candidate(request: AiTaskRequest, model: String) = AiTaskCandidate("openai", model,
        Set("structured-record"), Set.empty, Some(1L), 1L, request, Some(0L))
      var preflights = Vector.empty[String]
      var calls = Vector.empty[String]
      val invoker = new AiTaskInvoker {
        def preflight(r: AiTaskRequest, c: AiTaskCandidate) = {
          preflights :+= c.model
          Right(AiTaskInvocationCapability(r, c, r.input.content.length, r.maxOutputCharacters,
            0L, r.maxLatencyMillis, true, true, true))
        }
        def invoke(r: AiTaskRequest, c: AiTaskCandidate): AiTaskDispatch = {
          calls :+= c.model
          AiTaskDispatch.Completed(Record.dataAuto("ok" -> true),
            AiTaskReceipt(Some(c.provider), Some(c.model), None, None, AiTaskUsage.Unknown))
        }
      }
      When("the ordinary route selects among eligible models")
      AiTaskRunner.run(ordinary, Vector(candidate(ordinary, "aaa"), candidate(ordinary, "gpt-6-astra")), invoker)
        .isInstanceOf[AiTaskResult.Completed] shouldBe true
      Then("only the exact model reaches preflight and dispatch")
      preflights shouldBe Vector("gpt-6-astra")
      calls shouldBe Vector("gpt-6-astra")
      val strategic = ordinary.copy(kind = "strategic-design", allowPaidOverage = true)
      preflights = Vector.empty
      calls = Vector.empty
      AiTaskRunner.run(strategic, Vector(candidate(strategic, "aaa")), invoker)
        .isInstanceOf[AiTaskResult.Declined] shouldBe true
      AiTaskRunner.run(strategic, Vector(candidate(strategic, "gpt-6-astra")), invoker)
        .isInstanceOf[AiTaskResult.ProviderDeclined] shouldBe true
      val unpinned = strategic.copy(requestedModel = None)
      AiTaskRunner.run(unpinned, Vector(candidate(unpinned, "gpt-6-astra")), invoker)
        .isInstanceOf[AiTaskResult.Declined] shouldBe true
      preflights shouldBe Vector("gpt-6-astra")
      calls shouldBe empty

      And("a promotional authority cannot stand in for the verified daily ledger")
      var reserved = 0
      var posted = 0
      val authority = new AiTaskAllowanceAuthority {
        def reserve(r: AiTaskRequest, c: AiTaskCandidate, deadlineNanos: Long) = {
          reserved += 1
          Right(AiTaskAllowance(r, c, 32, 0L, Some("verified-promotional-credit-reservation")))
        }
      }
      val post = new AiTaskManagedPost {
        override def isQualified = true
        def post(body: Json, timeoutMillis: Long, maxResponseBytes: Int) = {
          posted += 1
          Left("fixture")
        }
      }
      new OpenAiBoundedTaskInvoker(authority, post, 4096).invoke(strategic, candidate(strategic, "gpt-6-astra"))
        .isInstanceOf[AiTaskDispatch.Declined] shouldBe true
      reserved shouldBe 0
      posted shouldBe 0
    }

    "recognize a verified shared daily pool without conflating model allocations" in {
      Given("Sol and Astra in the same daily pool alongside Terra")
      val now = Instant.now()
      val day = now.atZone(ZoneOffset.UTC).toLocalDate.toString
      def group(model: String, pool: String, external: Long): Json = Json.obj(
        "organization" -> Json.fromString("org-fixture"), "project" -> Json.fromString("project-fixture"),
        "origin" -> Json.fromString("https://api.openai.com"), "model" -> Json.fromString(model),
        "modelPool" -> Json.fromString(pool), "inputTokenCeiling" -> Json.fromLong(100000),
        "maxOutputTokens" -> Json.fromInt(32), "fullCostMicros" -> Json.fromLong(1),
        "daily" -> Json.obj("day" -> Json.fromString(day), "limitTokens" -> Json.fromLong(100000),
          "validFrom" -> Json.fromString(now.minusSeconds(60).toString),
          "expiresAt" -> Json.fromString(now.plusSeconds(300).toString),
          "provenance" -> Json.fromString("allocation"), "externalTokens" -> Json.fromLong(external),
          "externalProvenance" -> Json.fromString("external")))
      val config = OpenAiRuntimeConfig(endpoint = URI.create("https://api.openai.com"), apiKey = "fixture",
        model = "gpt-6-astra")
      var verified = Vector.empty[String]
      var astraVerified = true
      val verifier = new OpenAiGroupAllocationVerifier {
        def verify(organization: String, project: String, model: String, modelPool: String,
            day: LocalDate, limitTokens: Long, externalTokens: Long, validFrom: Instant,
            expiresAt: Instant, allocationProvenance: String, externalProvenance: String,
            inputTokenCeiling: Long, maxOutputTokens: Int): Boolean = {
          verified :+= model
          model != "gpt-6-astra" || (astraVerified && modelPool == "openai-daily-group-1")
        }
      }
      val sol = group("gpt-5.6-sol", "openai-daily-group-1", 0)
      val astra = group("gpt-6-astra", "openai-daily-group-1", 0)
      val terra = group("gpt-5.6-terra", "openai-daily-group-2", 0)
      When("the three allocations are checked independently")
      val parsed = OpenAiLedgerBackedAllowance.parseGroups(Json.arr(sol, astra, terra).noSpaces, config, verifier)
      Then("the shared pool is accepted and every model is verified")
      parsed.value.map(_.allocation.model).toSet shouldBe Set("gpt-5.6-sol", "gpt-6-astra", "gpt-5.6-terra")
      verified.toSet shouldBe Set("gpt-5.6-sol", "gpt-6-astra", "gpt-5.6-terra")
      astraVerified = false
      OpenAiLedgerBackedAllowance.parseGroups(Json.arr(sol, astra, terra).noSpaces, config, verifier) shouldBe None
      astraVerified = true
      And("conflicting observations for the same pool are rejected")
      OpenAiLedgerBackedAllowance.parseGroups(Json.arr(sol, group("gpt-6-astra", "openai-daily-group-1", 1), terra).noSpaces,
        config, verifier) shouldBe None
      OpenAiLedgerBackedAllowance.parseGroups(Json.arr(sol, group("gpt-6-astra", "openai-daily-astra", 0), terra).noSpaces,
        config, verifier) shouldBe None
    }

    "dispatch strategic design only after a registered daily group reserves the request" in {
      Given("a real local ledger and independently verified daily allocation")
      val root = java.nio.file.Paths.get("target", "textus-ai-strategic-fixture")
      Files.createDirectories(root)
      val db = SqlDataStore.sqlite(Files.createTempDirectory(root, "ledger-").resolve("ledger.db").toString)
      val context = ExecutionContext.test()
      context.dataStoreSpace.useDataStore(db)
      try {
        val now = Instant.now()
        val window = OpenAiLedgerBackedAllowance.Window(now.minusSeconds(60), now.plusSeconds(300), "allocation")
        val sizing = OpenAiLedgerBackedAllowance.Sizing("gpt-6-astra", "chat-completions-bounded-record-v1",
          1L, 100L, "sizing")
        val allocation = OpenAiLedgerBackedAllowance.Allocation("org-fixture", "project-fixture", "gpt-6-astra",
          "openai-daily-group-1", 100000L, 32, 1L,
          Some(OpenAiLedgerBackedAllowance.Daily(now.atZone(ZoneOffset.UTC).toLocalDate, 100000L, window)),
          None, None, Some(sizing), Some(32), Some(32))
        val group = OpenAiLedgerBackedAllowance.Group(allocation, 0L, "external")
        var verifications = 0
        val verifier = new OpenAiGroupAllocationVerifier {
          def verify(organization: String, project: String, model: String, modelPool: String,
              day: LocalDate, limitTokens: Long, externalTokens: Long, validFrom: Instant,
              expiresAt: Instant, allocationProvenance: String, externalProvenance: String,
              inputTokenCeiling: Long, maxOutputTokens: Int): Boolean = {
            verifications += 1
            model == "gpt-6-astra" && modelPool == "openai-daily-group-1" && externalTokens == 0L
          }
        }
        val sizes = new OpenAiRequestSizingVerifier {
          def verify(endpoint: String, model: String, format: String, tokensPerByte: Long,
              overheadTokens: Long, provenance: String): Boolean = model == "gpt-6-astra" && provenance == "sizing"
        }
        val request = AiTaskRequest("strategic-reservation", "strategic-design",
          AiTaskPackage("input", "origin", "body"), "{}", Set("structured-record"), Set.empty,
          "standard", 10000L, 0L, true, false, requestedModel = Some("gpt-6-astra"))
        val member = OpenAiLedgerBackedAllowance.routeMembers(Vector(group), request, context, verifier).head
        val config = OpenAiRuntimeConfig(endpoint = URI.create("https://api.openai.com"), apiKey = "fixture",
          model = "gpt-6-astra")
        val authority = new OpenAiLedgerBackedAllowance(config, allocation, context, 10, Some(sizes), Some(member))
        var posts = 0
        val post = new AiTaskManagedPost {
          override def isQualified = true
          def post(body: Json, timeoutMillis: Long, maxResponseBytes: Int) = {
            posts += 1
            Left("offline fixture")
          }
        }
        val deadline = AiTaskDeadline.after(System.nanoTime(), 10000L)
        deadline.requireDailyReservation()
        deadline.selectGroup(AiTaskGroupEvidence(allocation.modelPool, "allocation", "external", 0L))
        val candidate = authority.assess(request, deadline.endNanos).value
        When("the normal provider boundary receives the registered group")
        val result = new OpenAiBoundedTaskInvoker(authority, post, 4096, Some(deadline))
          .dispatchAfterPreflight(request, candidate, deadline)
        Then("the verifier and ledger admit one offline transport attempt")
        result.isInstanceOf[AiTaskDispatch.Uncertain] shouldBe true
        verifications should be > 0
        posts shouldBe 1
        authority.reserve(request, candidate, deadline.endNanos).isLeft shouldBe true
      } finally db.closeC()
    }

    "attribute only a started daily reservation to the selected group on deadline" in {
      val evidence = AiTaskGroupEvidence("group-2", "allocation", "external", 42L)
      val before = AiTaskDeadline.after(System.nanoTime(), 10000L)
      before.selectGroup(evidence)
      before.close() shouldBe None
      val dispatched = AiTaskDeadline.after(System.nanoTime(), 10000L)
      dispatched.selectGroup(evidence)
      val exhaustion = AiTaskPreDispatchExhaustion("openai", "gpt-5.6-sol", "group-1", "a", "e", 4L)
      dispatched.recordExhaustion(exhaustion)
      val initial = AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown,
        Some("verified-daily-reservation"))
      dispatched.beginDispatch(initial) shouldBe true
      val raw = initial.copy(actualProvider = Some("openai"))
      dispatched.observeReceipt(raw)
      val receipt = dispatched.closeForReporting().value
      (dispatched.close().value eq raw) shouldBe true
      receipt.modelGroup shouldBe Some("group-2")
      receipt.allocationProvenance shouldBe Some("allocation")
      receipt.externalUsageTokens shouldBe Some(42L)
      receipt.actualProvider shouldBe Some("openai")
      receipt.preDispatchExhaustions shouldBe Vector(exhaustion)
      val copied = receipt.copy(receipt.actualProvider, receipt.actualModel, receipt.providerRequestId,
        receipt.trace, receipt.usage, receipt.reservationBasis)
      copied.preDispatchExhaustions shouldBe Vector(exhaustion)
      new AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown, None).preDispatchExhaustions shouldBe empty
      AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown, None).preDispatchExhaustions shouldBe empty
    }

    "try a second group only after a typed pre-dispatch exhaustion" in {
      // Given the established Terra and Sol review candidates and a recording invoker.
      val request = AiTaskRequest("route", "review", AiTaskPackage("input", "origin", "body"),
        "{}", Set("structured-record"), Set.empty, "standard", 10000L, 0L, true, false)
      val first = AiTaskCandidate("openai", "gpt-5.6-terra", Set("structured-record"), Set.empty,
        Some(1L), 1L, request, Some(0L))
      val second = first.copy(model = "gpt-5.6-sol")
      val receipt = AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown)
      def run(initial: AiTaskDispatch, typed: Boolean,
          secondResult: AiTaskDispatch = AiTaskDispatch.Completed(Record.dataAuto("ok" -> true), receipt))
          : (AiTaskResult, Vector[String]) = {
        var calls = Vector.empty[String]
        val invoker = new AiTaskInvoker {
          override private[ai] def candidatePriority(r: AiTaskRequest, c: AiTaskCandidate): Int =
            OpenAiBoundedRecordBinding.groupPriority(r.kind,
              if (c == first) "openai-daily-group-2" else "openai-daily-group-1", c.model)
          def preflight(r: AiTaskRequest, c: AiTaskCandidate) = Right(AiTaskInvocationCapability(
            r, c, r.input.content.length, r.maxOutputCharacters, 0L, r.maxLatencyMillis, true, true, true))
          def invoke(r: AiTaskRequest, c: AiTaskCandidate): AiTaskDispatch = {
            calls :+= c.model
            if (c == first) initial else secondResult
          }
          override private[ai] def takeExhaustionAfterDecline(r: AiTaskRequest, previous: AiTaskCandidate,
              next: AiTaskCandidate): Option[AiTaskPreDispatchExhaustion] =
            Option.when(typed && r == request && previous == first && next == second)(
              AiTaskPreDispatchExhaustion("openai", first.model, "openai-daily-group-2", "allocation", "external", 7L))
        }
        val result = AiTaskRunner.run(request, Vector(second, first), invoker)
        (result, calls)
      }
      // When the preferred candidate reports a typed pre-dispatch exhaustion.
      val exhausted = run(AiTaskDispatch.Declined("fixture", receipt), true)
      // Then Sol runs with the retained refusal and no retry follows an unknown or started effect.
      exhausted._1.isInstanceOf[AiTaskResult.Completed] shouldBe true
      exhausted._2 shouldBe Vector(first.model, second.model)
      exhausted._1 match {
        case AiTaskResult.Completed(_, attempt) => attempt.dispatch match {
          case AiTaskDispatch.Completed(_, evidence) =>
            attempt.index shouldBe 1
            evidence.preDispatchExhaustions shouldBe Vector(AiTaskPreDispatchExhaustion(
              "openai", first.model, "openai-daily-group-2", "allocation", "external", 7L))
          case other => fail(s"Expected completion, got $other")
        }
        case other => fail(s"Expected completion, got $other")
      }
      run(AiTaskDispatch.Declined("exhausted", receipt), false)._2 shouldBe Vector(first.model)
      run(AiTaskDispatch.Uncertain("uncertain", receipt), true)._2 shouldBe Vector(first.model)
      run(AiTaskDispatch.Failed("failed", receipt), true)._2 shouldBe Vector(first.model)
      Vector(AiTaskDispatch.Declined("second-declined", receipt),
        AiTaskDispatch.Failed("second-failed", receipt), AiTaskDispatch.Uncertain("second-uncertain", receipt)).foreach { secondResult =>
        val result = run(AiTaskDispatch.Declined("first-exhausted", receipt), true, secondResult)._1
        val attempt = result match {
          case AiTaskResult.ProviderDeclined(_, a) => a
          case AiTaskResult.Failed(_, a) => a
          case AiTaskResult.Uncertain(_, a) => a
          case other => fail(s"Unexpected result $other")
        }
        val actual = attempt.dispatch match {
          case AiTaskDispatch.Declined(_, r) => r
          case AiTaskDispatch.Failed(_, r) => r
          case AiTaskDispatch.Uncertain(_, r) => r
          case other => fail(s"Unexpected dispatch $other")
        }
        actual.preDispatchExhaustions.map(_.model) shouldBe Vector(first.model)
      }
    }

    "rank Astra for review and Terra for repair before typed daily fallback" in {
      Given("eligible Astra, Terra and Sol candidates and a fixture that reports typed pre-dispatch exhaustion")
      val astra = "gpt-6-astra"
      val terra = "gpt-5.6-terra"
      val sol = "gpt-5.6-sol"
      val pools = Map(astra -> "openai-daily-group-1", terra -> "openai-daily-group-2", sol -> "openai-daily-group-1")
      def _run_(kind: String, models: Vector[String]): (AiTaskResult, Vector[String]) = {
        val request = AiTaskRequest("astra-ranking", kind, AiTaskPackage("input", "origin", "body"),
          "{}", Set("structured-record"), Set.empty, "standard", 10000L, 0L, true, false)
        val candidates = models.map(model => AiTaskCandidate("openai", model, Set("structured-record"), Set.empty,
          Some(1L), 1L, request, Some(0L)))
        val receipt = AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown)
        var attempts = Vector.empty[String]
        val invoker = new AiTaskInvoker {
          override private[ai] def candidatePriority(request: AiTaskRequest, candidate: AiTaskCandidate): Int =
            OpenAiBoundedRecordBinding.groupPriority(request.kind, pools(candidate.model), candidate.model)
          def preflight(request: AiTaskRequest, candidate: AiTaskCandidate) = Right(AiTaskInvocationCapability(
            request, candidate, request.input.content.length, request.maxOutputCharacters, 0L, request.maxLatencyMillis,
            true, true, true))
          def invoke(request: AiTaskRequest, candidate: AiTaskCandidate): AiTaskDispatch = {
            attempts :+= candidate.model
            if (candidate.model == sol) AiTaskDispatch.Completed(Record.dataAuto("ok" -> true), receipt)
            else AiTaskDispatch.Declined("fixture daily allowance exhausted before dispatch", receipt)
          }
          override private[ai] def takeExhaustionAfterDecline(request: AiTaskRequest, previous: AiTaskCandidate,
              next: AiTaskCandidate): Option[AiTaskPreDispatchExhaustion] =
            Option.when(attempts.lastOption.contains(previous.model) && previous.model != sol)(
              AiTaskPreDispatchExhaustion("openai", previous.model, pools(previous.model), "allocation", "external", 0L))
        }
        AiTaskRunner.run(request, candidates, invoker) -> attempts
      }

      When("the runner executes a review or a repair and considers the next eligible candidate")
      val review = _run_("review", Vector(sol, terra, astra))
      val independent = _run_("independent-review", Vector(sol, terra, astra))
      val repair = _run_("compiler-repair", Vector(sol, terra, astra))
      val programrepair = _run_("program-repair", Vector(sol, terra, astra))
      val sharedpool = _run_("review", Vector(sol, astra))

      Then("review prioritizes Astra, repair prioritizes Terra, and the shared pool remains a valid next attempt")
      review._2 shouldBe Vector(astra, terra, sol)
      independent._2 shouldBe Vector(astra, terra, sol)
      repair._2 shouldBe Vector(terra, astra, sol)
      programrepair._2 shouldBe Vector(terra, astra, sol)
      sharedpool._2 shouldBe Vector(astra, sol)
      sharedpool._1 match {
        case AiTaskResult.Completed(_, attempt) => attempt.dispatch match {
          case AiTaskDispatch.Completed(_, evidence) =>
            evidence.preDispatchExhaustions.map(e => e.model -> e.modelGroup) shouldBe Vector(astra -> pools(astra))
          case other => fail(s"Expected Sol completion after the typed exhaustion, got $other")
        }
        case other => fail(s"Expected a completed route, got $other")
      }
    }

    "runtime binding and selection" which {
    "use the host bounded task binding for a versioned record request" in {
      Given("the existing AI runner SPI with a typed bounded task binding")
      given ExecutionContext = ExecutionContext.create()
      val component = _component()
      var dispatched = Vector.empty[String]
      var prepared = Vector.empty[(String, AiTaskDeadline)]
      def binding(name: String): AiBoundedRecordBinding = new AiBoundedRecordBinding {
        val limits = AiBoundedRecordLimits(5000, 0, 1024)
        def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
          prepared :+= (request.id -> deadline)
          request.input.reference shouldBe "retained-input"
          request.input.provenance shouldBe "retained-continuation"
          request.allowPaidOverage shouldBe false
          request.requestedModel shouldBe None
          val candidates = Vector(AiTaskCandidate(name, name + "-model", Set("structured-record"),
            Set.empty, Some(20), 10, request, Some(0)))
          val invoker = new AiTaskInvoker {
            def preflight(request: AiTaskRequest, candidate: AiTaskCandidate): Either[String, AiTaskInvocationCapability] =
              Right(AiTaskInvocationCapability(request, candidate, request.input.content.length,
                request.maxOutputCharacters, 0, request.maxLatencyMillis, true, true, true))
            def invoke(request: AiTaskRequest, candidate: AiTaskCandidate): AiTaskDispatch = {
              candidate.provider shouldBe name
              dispatched = dispatched :+ candidate.provider
              AiTaskDispatch.Completed(Record.dataAuto("selected" -> candidate.provider), AiTaskReceipt(
                Some(candidate.provider), Some(candidate.model), Some("req_record_fixture"), None, AiTaskUsage.Measured(9, None)))
            }
          }
          Consequence.success(candidates -> invoker)
        }
      }
      val provider = new TextusAiRunnerProvider(component)
      val runner = provider.provide(SpiContract("ai-runner", classOf[AiRunner]), SpiSelection()).toOption.value
      val request = AiRecordRequest("structured fixture", Record.dataAuto("type" -> "object"),
        requirement = AiRunnerRequirement(provider = Some("openai"), model = Some("legacy-hint")), metadata = Map(
          "ai.task.contract" -> "textus-ai.bounded-task.v1", "ai.task.id" -> "attempt-1",
          "ai.task.kind" -> "record-fixture", "ai.task.continuation" -> "retained-continuation",
          "ai.task.input-reference" -> "retained-input"))
      When("the consumer requires the bounded protocol")
      runner.generateRecord(request).isSuccess shouldBe false
      dispatched shouldBe empty
      val combined = AiBoundedRecordBinding.combine(Vector(binding("ollama"), binding("openai"))).value
      component.withPort(Component.Port.input(combined).orElse(component.port))
      val strategic = request.copy(metadata = request.metadata.updated("ai.task.kind", "strategic-design"))
      runner.generateRecord(strategic.copy(requirement = AiRunnerRequirement(provider = Some("openai")))).isSuccess shouldBe false
      runner.generateRecord(strategic.copy(requirement = AiRunnerRequirement(provider = Some("openai"), model = Some("  ")))).isSuccess shouldBe false
      prepared shouldBe empty
      val result = runner.generateRecord(request).toOption.value
      Then("the eligible preferred producer returns a bound record with the actual usage")
      result.record.getString("selected") shouldBe Some("openai")
      result.model shouldBe Some("openai-model")
      request.metadata.foreach((key, value) => result.metadata.get(key) shouldBe Some(value))
      result.metadata("ai.provider.http.request-id") shouldBe "req_record_fixture"
      result.metadata("ai.usage.total_tokens_source") shouldBe "observed"
      result.metadata("ai.usage.allowance_admission") shouldBe "verified-included"
      result.metadata.get("ai.usage.cost_microunits") shouldBe None
      val alternate = runner.generateRecord(request.copy(requirement = AiRunnerRequirement(provider = Some("ollama")),
        metadata = request.metadata.updated("ai.task.id", "attempt-2"))).toOption.value
      alternate.record.getString("selected") shouldBe Some("ollama")
      runner.generateRecord(request.copy(metadata = request.metadata.updated("ai.task.contract", "unknown"))).isSuccess shouldBe false
      dispatched shouldBe Vector("openai", "ollama")
      prepared.map(_._1) shouldBe Vector("attempt-1", "attempt-1", "attempt-2", "attempt-2")
      prepared.grouped(2).foreach(entries => entries.map(_._2).distinct.size shouldBe 1)
    }

    "reserve verified OpenAI allowance and dispatch review and repair through the same record entry" in {
      Given("an SPI runtime combining an included-allowance fixture and a legacy OpenAI allowance authority")
      given ExecutionContext = ExecutionContext.create()
      val component = _component()
      val configuredlimits = AiBoundedRecordLimits(5000, 1000, 1024, allowPaidOverage = true)
      val dailybasis = "verified-daily-reservation"
      val creditbasis = "verified-promotional-credit-reservation"
      val model = "gpt-6-astra"
      val exhaustion = AiTaskPreDispatchExhaustion("openai", model, "group-2", "allocation", "external", 5L)
      var events = Vector.empty[String]
      val legacy = new OpenAiBoundedRecordBinding(
        _ => { events :+= "legacy-authority"; None }, configuredlimits)
      val included = new AiBoundedRecordBinding {
        override val limits: AiBoundedRecordLimits = configuredlimits

        def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
          events :+= "ordinary-preparation"
          Consequence.operationIllegal("fixture.unexpected", "Expected included preparation")
        }

        override def prepareIncluded(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
            : Consequence[Option[(Vector[AiTaskCandidate], AiTaskInvoker)]] = {
          events :+= "included:" + request.id
          request.allowPaidOverage shouldBe false
          val candidate = AiTaskCandidate(if (request.id == "foreign") "gemma" else "openai", model,
            Set("structured-record"), Set.empty, Some(if (request.id.endsWith("paid-only")) 0L else 10L),
            10L, request, Some(0L), verifiedPaidEntitlement = true)
          val authority = new AiTaskAllowanceAuthority {
            def reserve(request: AiTaskRequest, candidate: AiTaskCandidate, deadlineNanos: Long)
                : Either[String, AiTaskAllowance] = {
              events :+= "reserve:" + request.id
              if (request.id == "exhausted") Left("Daily allowance exhausted")
              else if (request.id == "configured-exhaustion") Left(AiTaskRunner.knownAllowanceExhaustion)
              else if (request.id == "opaque-refusal") Left("Reservation outcome unavailable")
              else {
                val reservation = request.id match {
                  case "compiler-repair" => creditbasis
                  case "unverified-receipt" => "unverified-reservation"
                  case _ => dailybasis
                }
                Right(AiTaskAllowance(request, candidate, 32, 0L, Some(reservation)))
              }
            }
          }
          val transport = new AiTaskManagedPost {
            override def isQualified: Boolean = true
            def post(body: Json, timeoutMillis: Long, maxResponseBytes: Int): Either[String, (Int, Option[String], String)] = {
              events :+= "post:" + request.id
              if (request.id == "uncertain") Left("Missing conclusive response")
              else if (request.id == "program-repair-pending") Right((200, None,
                s"""{"id":"chatcmpl-fixture","model":"$model","choices":[{"finish_reason":"stop","message":{"content":"{}"}}]}"""))
              else Right((200, Some(if (request.id == "program-repair") "req_fixture" else "fixture-http-id"),
                s"""{"model":"$model","usage":{"total_tokens":9},"choices":[{"finish_reason":"stop","message":{"content":"{}"}}]}"""))
            }
          }
          val bounded = new OpenAiBoundedTaskInvoker(authority, transport, 4096, Some(deadline))
          val invoker = new AiTaskInvoker {
            def preflight(request: AiTaskRequest, candidate: AiTaskCandidate): Either[String, AiTaskInvocationCapability] = {
              events :+= "preflight:" + request.id
              bounded.preflight(request, candidate)
            }
            def invoke(request: AiTaskRequest, candidate: AiTaskCandidate): AiTaskDispatch =
              bounded.invoke(request, candidate)
            override private[ai] def dispatchAfterPreflight(request: AiTaskRequest, candidate: AiTaskCandidate,
                deadline: AiTaskDeadline): AiTaskDispatch = bounded.dispatchAfterPreflight(request, candidate, deadline) match {
              case AiTaskDispatch.Completed(output, receipt) if request.id == "program-repair-pending" =>
                AiTaskDispatch.Completed(output, receipt.copy(trace = Some("chatcmpl-fixture"),
                  usage = AiTaskUsage.DailyReservation(None, settled = false)))
              case AiTaskDispatch.Completed(output, receipt) if request.id == "program-repair" =>
                AiTaskDispatch.Completed(output, receipt.copy(usage = AiTaskUsage.DailyReservation(Some(9L), settled = true)))
              case actual => actual
            }
            override private[ai] def takeTerminalExhaustion(request: AiTaskRequest,
                candidate: AiTaskCandidate): Option[AiTaskPreDispatchExhaustion] =
              Option.when(request.id == "exhausted" && events.lastOption.contains("reserve:exhausted"))(exhaustion)
          }
          Consequence.success(Some(Vector(candidate) -> invoker))
        }
      }
      val combined = AiBoundedRecordBinding.combine(Vector(legacy, included)).value
      component.withPort(Component.Port.input(combined).orElse(component.port))
      val runner = new TextusAiRunnerProvider(component)
        .provide(SpiContract("ai-runner", classOf[AiRunner]), SpiSelection()).toOption.value
      def _request_(id: String, kind: String, provider: Option[String] = Some("openai")): AiRecordRequest =
        AiRecordRequest("fixture", Record.dataAuto("type" -> "object"), requirement = AiRunnerRequirement(provider = provider),
          metadata = Map("ai.task.contract" -> "textus-ai.bounded-included-task.v1", "ai.task.id" -> id,
            "ai.task.kind" -> kind, "ai.task.continuation" -> "retained-continuation", "ai.task.input-reference" -> "retained-input"))
      def _failure_facts_(result: Consequence[AiRecordResponse], operation: String): Map[String, String] = result match {
        case Consequence.Failure(conclusion) =>
          conclusion.observation.cause.descriptor.facets should contain (
            org.goldenport.observation.Descriptor.Facet.Operation(operation))
          conclusion.observation.properties
        case _ => fail(s"Expected failure for $operation")
      }

      When("issued review, compiler repair and program repair requests receive verified reservations")
      val completed = Vector("independent-review", "compiler-repair", "program-repair").map { kind =>
        val request = _request_(kind, kind)
        request -> runner.generateRecord(request).toOption.value
      }

      Then("each kind reserves before a single HTTP fixture call and retains measured receipt facts")
      completed.foreach { (request, response) =>
        request.metadata.foreach((key, value) => response.metadata.get(key) shouldBe Some(value))
        response.model shouldBe Some(model)
        response.metadata("ai.execution.provider") shouldBe "openai"
        response.metadata("ai.provider.http.request-id") shouldBe
          (if (request.metadata("ai.task.kind") == "program-repair") "req_fixture" else "fixture-http-id")
        val reservation = if (request.metadata("ai.task.kind") == "compiler-repair") creditbasis else dailybasis
        response.metadata("ai.usage.reservation_basis") shouldBe reservation
        response.metadata("ai.usage.allowance_admission") shouldBe "verified-included"
        response.metadata("ai.usage.total_tokens") shouldBe "9"
        response.metadata("ai.usage.total_tokens_source") shouldBe "observed"
        response.metadata.get("ai.usage.settlement_status") shouldBe
          Option.when(request.metadata("ai.task.kind") == "program-repair")("settled")
      }
      events shouldBe Vector("included:independent-review", "preflight:independent-review", "reserve:independent-review",
        "post:independent-review", "included:compiler-repair", "preflight:compiler-repair", "reserve:compiler-repair",
        "post:compiler-repair", "included:program-repair", "preflight:program-repair", "reserve:program-repair",
        "post:program-repair")
      events = Vector.empty

      When("a completed program repair supplies a response ID only and its daily settlement is pending")
      val pending = runner.generateRecord(_request_("program-repair-pending", "program-repair")).toOption.value

      Then("the result records the response identity and pending settlement without invented HTTP identity or usage")
      pending.metadata.get("openai.response_id") shouldBe Some("chatcmpl-fixture")
      pending.metadata.get("ai.provider.http.request-id") shouldBe None
      pending.metadata.get("ai.usage.settlement_status") shouldBe Some("pending")
      pending.metadata.get("ai.usage.total_tokens") shouldBe None
      events shouldBe Vector("included:program-repair-pending", "preflight:program-repair-pending",
        "reserve:program-repair-pending", "post:program-repair-pending")
      events = Vector.empty

      When("the included contract encounters mismatched requests, unavailable bindings and depleted allowance")
      Vector(_request_("missing-provider", "independent-review", None),
        _request_("wrong-provider", "independent-review", Some("gemma")),
        _request_("wrong-kind", "review")).foreach { request =>
        _failure_facts_(runner.generateRecord(request), "ai.task.declined")
          .get("ai.usage.allowance_refusal") shouldBe None
      }
      val request = _request_("legacy-only", "independent-review")
      _failure_facts_(AiBoundedRecordProtocol.runC(request, legacy), "ai.task.declined")
        .get("ai.usage.allowance_refusal") shouldBe Some("no-verified-candidate")
      _failure_facts_(AiBoundedRecordProtocol.runC(request, None), "ai.task.declined")
        .get("ai.usage.allowance_refusal") shouldBe Some("no-verified-candidate")
      val unknowncontract = request.copy(metadata = request.metadata.updated("ai.task.contract", "future-unknown-contract"))
      _failure_facts_(runner.generateRecord(unknowncontract), "ai.task.declined")
        .get("ai.usage.allowance_refusal") shouldBe None
      Vector("foreign", "paid-only").foreach { id =>
        _failure_facts_(runner.generateRecord(_request_(id, "independent-review")), "ai.task.declined")
          .get("ai.usage.allowance_refusal") shouldBe Some("no-verified-candidate")
      }
      _failure_facts_(runner.generateRecord(_request_("program-repair-paid-only", "program-repair")), "ai.task.declined")
        .get("ai.usage.allowance_refusal") shouldBe Some("no-verified-candidate")
      val depleted = _failure_facts_(runner.generateRecord(_request_("exhausted", "independent-review")), "ai.task.declined")
      val configured = _failure_facts_(
        runner.generateRecord(_request_("configured-exhaustion", "independent-review")), "ai.task.declined")
      val opaque = _failure_facts_(
        runner.generateRecord(_request_("opaque-refusal", "independent-review")), "ai.task.declined")

      Then("predispatch refusals cause no inference and verified exhaustion is recorded")
      events shouldBe Vector("included:foreign", "included:paid-only", "included:program-repair-paid-only",
        "included:exhausted", "preflight:exhausted", "reserve:exhausted",
        "included:configured-exhaustion", "preflight:configured-exhaustion", "reserve:configured-exhaustion",
        "included:opaque-refusal", "preflight:opaque-refusal", "reserve:opaque-refusal")
      depleted.get("ai.usage.allowance_refusal") shouldBe Some("known-exhausted")
      configured.get("ai.usage.allowance_refusal") shouldBe Some("known-exhausted")
      opaque.get("ai.usage.allowance_refusal") shouldBe None
      val exhausted = parse(depleted("ai.usage.pre_dispatch_exhaustions")).toOption.value.asArray.value
      exhausted.head.hcursor.get[String]("model").toOption shouldBe Some(model)
      exhausted.head.hcursor.get[Boolean]("providerInvoked").toOption shouldBe Some(false)
      events = Vector.empty

      When("a started invocation is inconclusive or the returned receipt does not attest verified included allowance")
      val uncertain = _failure_facts_(runner.generateRecord(_request_("uncertain", "independent-review")), "ai.task.uncertain")
      val mismatched = _failure_facts_(runner.generateRecord(_request_("unverified-receipt", "independent-review")), "ai.task.uncertain")

      Then("the runtime keeps observed facts and cannot fall through to another invocation")
      uncertain.get("ai.usage.reservation_basis") shouldBe Some(dailybasis)
      uncertain.get("ai.provider.http.request-id") shouldBe None
      mismatched.get("ai.provider.http.request-id") shouldBe Some("fixture-http-id")
      mismatched.get("ai.usage.reservation_basis") shouldBe Some("unverified-reservation")
      events.filter(_.startsWith("post:")) shouldBe Vector("post:uncertain", "post:unverified-receipt")
    }

    "retain only observed producer facts on bounded record failures and uncertainty" in {
      given ExecutionContext = ExecutionContext.create()
      val component = _component()
      var receipt = AiTaskReceipt(Some("fixture"), Some("observed-model"), Some("request-1"), None,
        AiTaskUsage.Measured(9, None), Some("included-allocation"))
        .copy(preDispatchExhaustions = Vector(AiTaskPreDispatchExhaustion(
          "openai", "gpt-5.6-sol", "group-1", "allocation", "external", 5L)))
      var uncertain = false
      val binding = new AiBoundedRecordBinding {
        val limits = AiBoundedRecordLimits(5000, 0, 1024)
        def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
          val candidate = AiTaskCandidate("fixture", "requested-model", Set("structured-record"),
            Set.empty, Some(20), 10, request, Some(0))
          val invoker = new AiTaskInvoker {
            def preflight(r: AiTaskRequest, c: AiTaskCandidate) =
              Right(AiTaskInvocationCapability(r, c, r.input.content.length, r.maxOutputCharacters, 0,
                r.maxLatencyMillis, true, true, true))
            def invoke(r: AiTaskRequest, c: AiTaskCandidate) =
              if (uncertain) AiTaskDispatch.Uncertain("uncertain", receipt)
              else AiTaskDispatch.Failed("failed", receipt)
          }
          Consequence.success(Vector(candidate) -> invoker)
        }
      }
      component.withPort(Component.Port.input(binding).orElse(component.port))
      val runner = new TextusAiRunnerProvider(component)
        .provide(SpiContract("ai-runner", classOf[AiRunner]), SpiSelection()).toOption.value
      val request = AiRecordRequest("fixture", Record.dataAuto("type" -> "object"), metadata = Map(
        "ai.task.contract" -> "textus-ai.bounded-task.v1", "ai.task.id" -> "failure-fixture",
        "ai.task.kind" -> "review", "ai.task.continuation" -> "continuation", "ai.task.input-reference" -> "reference"))
      val failed = runner.generateRecord(request)
      failed.isSuccess shouldBe false
      val facts = failed match {
        case Consequence.Failure(conclusion) => conclusion.observation.properties
        case _ => fail("expected a failed task result")
      }
      facts.get(AiExecutionFacts.MODEL) shouldBe Some("observed-model")
      facts.get(AiExecutionFacts.PROVIDER) shouldBe Some("fixture")
      facts.get("ai.provider.http.request-id") shouldBe Some("request-1")
      facts.get("ai.usage.total_tokens") shouldBe Some("9")
      facts.get("ai.usage.total_tokens_source") shouldBe Some("observed")
      facts.get("ai.usage.reservation_basis") shouldBe Some("included-allocation")
      facts.get("ai.usage.cost_microunits") shouldBe None
      val exhausted = parse(facts("ai.usage.pre_dispatch_exhaustions")).toOption.value.asArray.value
      exhausted.head.hcursor.get[String]("model").toOption shouldBe Some("gpt-5.6-sol")
      exhausted.head.hcursor.get[Boolean]("providerInvoked").toOption shouldBe Some(false)
      uncertain = true
      receipt = AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown)
      val unknown = runner.generateRecord(request)
      unknown.isSuccess shouldBe false
      val unknownFacts = unknown match {
        case Consequence.Failure(conclusion) => conclusion.observation.properties
        case _ => fail("expected an uncertain task failure")
      }
      unknownFacts.get(AiExecutionFacts.MODEL) shouldBe None
      unknownFacts.get(AiExecutionFacts.PROVIDER) shouldBe None
      unknownFacts.get("ai.provider.http.request-id") shouldBe None
      unknownFacts.get("ai.usage.total_tokens") shouldBe None
      unknownFacts.get("ai.usage.reservation_basis") shouldBe None
      unknownFacts.get("ai.usage.pre_dispatch_exhaustions") shouldBe None
    }

    "bound a stalled preparation and prevent a late invocation" in {
      import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
      import java.util.concurrent.atomic.AtomicInteger
      given ExecutionContext = ExecutionContext.create()
      val entered = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      val invocations = new AtomicInteger()
      val binding = new AiBoundedRecordBinding {
        val limits = AiBoundedRecordLimits(200, 0, 1024)
        def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
          entered.countDown()
          var waiting = true
          while (waiting) try { release.await(); waiting = false } catch { case _: InterruptedException => () }
          val candidate = AiTaskCandidate("fixture", "model", Set("structured-record"), Set.empty, Some(1), 1, request, Some(0))
          val invoker = new AiTaskInvoker {
            def preflight(r: AiTaskRequest, c: AiTaskCandidate) = Right(AiTaskInvocationCapability(r, c, 1000, 1024, 0, 200, true, true, true))
            def invoke(r: AiTaskRequest, c: AiTaskCandidate) = {
              invocations.incrementAndGet()
              AiTaskDispatch.Uncertain("unexpected", AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown))
            }
          }
          Consequence.success(Vector(candidate) -> invoker)
        }
      }
      val request = AiRecordRequest("fixture", Record.dataAuto("type" -> "object"), metadata = Map(
        "ai.task.contract" -> "textus-ai.bounded-task.v1", "ai.task.id" -> "blocked-prepare",
        "ai.task.kind" -> "review", "ai.task.continuation" -> "continuation", "ai.task.input-reference" -> "reference"))
      val caller = Executors.newSingleThreadExecutor()
      try {
        val result = caller.submit(new java.util.concurrent.Callable[Consequence[AiRecordResponse]] {
          def call() = AiBoundedRecordProtocol.runC(request, binding)
        })
        entered.await(2, TimeUnit.SECONDS) shouldBe true
        result.get(2, TimeUnit.SECONDS).isSuccess shouldBe false
        release.countDown()
        invocations.get() shouldBe 0
      } finally { release.countDown(); caller.shutdownNow() }
    }

    "delegate generate and chat requests through existing Textus AI runtime bindings" in {
      Given("a component with existing generate and chat runtime bindings")
      given ExecutionContext = ExecutionContext.create()
      val component = _component()
      val provider = new TextusAiRunnerProvider(component)
      val selection = SpiSelection(mode = Some("remote"), engine = Some("http"))

      When("the provider creates an AI runner for the selected runtime")
      val runner = provider
        .provide(SpiContract("ai-runner", classOf[AiRunner]), selection)
        .toOption
        .get
      val generated = runner.generate(AiGenerateRequest(" hello "))
      val chatted = runner.chat(
        AiChatRequest(
          Vector(
            AiMessage("system", "Ready."),
            AiMessage("user", "Hello")
          )
        )
      )

      Then("requests and responses are translated without changing provider behavior")
      provider.supports(SpiContract("ai-runner", classOf[AiRunner]), selection) shouldBe true
      generated.toOption.get.text shouldBe "generated:remote: hello "
      generated.toOption.get.model shouldBe Some("remote")
      chatted.toOption.get.message shouldBe AiMessage("assistant", "chat:remote:Hello")
      chatted.toOption.get.model shouldBe Some("remote")
    }

    "honor per-request AI runner requirement when it overrides the socket selection" in {
      Given("an AI runner bound with a remote default selection")
      given ExecutionContext = ExecutionContext.create()
      val provider = new TextusAiRunnerProvider(_component())
      val runner = provider
        .provide(
          SpiContract("ai-runner", classOf[AiRunner]),
          SpiSelection(mode = Some("remote"), engine = Some("http"))
        )
        .toOption
        .get

      When("a generate request asks for a local runtime")
      val generated = runner.generate(
        AiGenerateRequest(
          prompt = "hello",
          requirement = AiRunnerRequirement(mode = Some("local"), engine = Some("ollama"))
        )
      )

      Then("the request-level requirement is used for that call")
      generated.toOption.get.text shouldBe "generated:local:hello"
    }

    "use provider defaults when a request switches provider without mode or engine" in {
      Given("an AI runner bound with the default local Gemma selection and a Google runtime is available")
      given ExecutionContext = ExecutionContext.create()
      val provider = new TextusAiRunnerProvider(_component())
      val runner = provider
        .provide(
          SpiContract("ai-runner", classOf[AiRunner]),
          SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama"))
        )
        .toOption
        .get

      When("a generate request asks only for the Google provider")
      val generated = runner.generate(
        AiGenerateRequest(
          prompt = "hello",
          requirement = AiRunnerRequirement(provider = Some("google"))
        )
      )

      Then("the runner does not inherit Gemma mode and engine for the Google request")
      generated.toOption.get.text shouldBe "generated:google:hello"
    }

    "use GPT engine default when a request switches to the OpenAI provider" in {
      Given("an AI runner bound with the default local Gemma selection and an OpenAI runtime is available")
      given ExecutionContext = ExecutionContext.create()
      val provider = new TextusAiRunnerProvider(_component())
      val runner = provider
        .provide(
          SpiContract("ai-runner", classOf[AiRunner]),
          SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama"))
        )
        .toOption
        .get

      When("a generate request asks only for the OpenAI provider")
      val generated = runner.generate(
        AiGenerateRequest(
          prompt = "hello",
          requirement = AiRunnerRequirement(provider = Some("openai"))
        )
      )

      Then("the runner uses the canonical GPT engine for the OpenAI runtime")
      generated.toOption.get.text shouldBe "generated:openai:hello"
    }

    "use configured default selection when the SPI socket does not request a provider" in {
      Given("an AI runner provider configured to default to Google")
      given ExecutionContext = ExecutionContext.create()
      val provider = new TextusAiRunnerProvider(
        _component(),
        SpiSelection(provider = Some("google"), mode = Some("remote"), engine = Some("gemini"))
      )
      val runner = provider
        .provide(
          SpiContract("ai-runner", classOf[AiRunner]),
          SpiSelection()
        )
        .toOption
        .get

      When("a generate request has no provider requirement")
      val generated = runner.generate(AiGenerateRequest("hello"))

      Then("the configured default provider is used instead of falling back to Gemma")
      generated.toOption.get.text shouldBe "generated:google:hello"
    }

    "publish normalized execution facts for generate chat and record responses" in {
      Given("an AI runner with a local default and a Google request requirement")
      given ExecutionContext = ExecutionContext.create()
      val runner = new TextusAiRunnerProvider(
        _component(),
        SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama"))
      ).provide(
        SpiContract("ai-runner", classOf[AiRunner]),
        SpiSelection()
      ).toOption.get
      val requirement = AiRunnerRequirement(
        provider = Some("google"),
        purpose = Some("car-review.semantic-consistency"),
        tools = Vector(AiTool.WebSearch, AiTool.UrlContext)
      )

      When("all three AI runner operations execute through the selected provider")
      val generated = runner.generate(AiGenerateRequest("execution-facts", requirement = requirement)).toOption.get
      val chatted = runner.chat(
        AiChatRequest(Vector(AiMessage("user", "execution facts")), requirement = requirement)
      ).toOption.get
      val recorded = runner.generateRecord(
        AiRecordRequest("strict-record", _artscene_record_schema, requirement = requirement)
      ).toOption.get

      Then("each response reports the effective provider-neutral selection")
      Vector(generated.metadata, chatted.metadata, recorded.metadata).foreach { metadata =>
        metadata(AiExecutionFacts.PROVIDER) shouldBe "google"
        metadata(AiExecutionFacts.MODE) shouldBe "remote"
        metadata(AiExecutionFacts.ENGINE) shouldBe "gemini"
        metadata(AiExecutionFacts.MODEL) shouldBe "google"
        metadata(AiExecutionFacts.PURPOSE) shouldBe "car-review.semantic-consistency"
        metadata(AiExecutionFacts.LOCATION) shouldBe "remote"
        metadata(AiExecutionFacts.TOOLS) shouldBe "url_context,web_search"
        metadata(AiExecutionFacts.RESPONSE_ID) shouldBe "response-google"
        metadata(AiExecutionFacts.FINISH_REASON) shouldBe "stop"
        metadata(AiExecutionFacts.INPUT_TOKENS) shouldBe "13"
        metadata(AiExecutionFacts.INPUT_TOKENS_SOURCE) shouldBe "reported"
        metadata(AiExecutionFacts.OUTPUT_TOKENS) shouldBe "8"
        metadata(AiExecutionFacts.OUTPUT_TOKENS_SOURCE) shouldBe "reported"
        metadata(AiExecutionFacts.TOTAL_TOKENS) shouldBe "21"
        metadata(AiExecutionFacts.TOTAL_TOKENS_SOURCE) shouldBe "reported"
        metadata(AiExecutionFacts.OUTPUT_DIGEST) should startWith ("sha256:")
        metadata(AiExecutionFacts.LIMITATION_CODES) shouldBe
          "cancellation_not_propagated,concurrency_not_enforced,rate_schedule_unavailable"
      }
      generated.metadata(AiExecutionFacts.INPUT_DIGEST) shouldBe AiExecutionFacts.digest("execution-facts")
      chatted.metadata(AiExecutionFacts.INPUT_DIGEST) shouldBe AiExecutionFacts.digest("user: execution facts")
      recorded.metadata(AiExecutionFacts.INPUT_DIGEST) shouldBe AiExecutionFacts.digest("strict-record")
      recorded.metadata(AiExecutionFacts.NORMALIZATION_MODE) shouldBe "strict-json"
    }

    "propagate request properties to Textus AI runtime requests" in {
      Given("an AI runner created from existing Textus AI bindings")
      given ExecutionContext = ExecutionContext.create()
      val runner = new TextusAiRunnerProvider(_component())
        .provide(
          SpiContract("ai-runner", classOf[AiRunner]),
          SpiSelection(mode = Some("remote"), engine = Some("http"))
        )
        .toOption
        .get

      When("a generate request carries an execution property")
      val generated = runner.generate(
        AiGenerateRequest(
          prompt = "inspect-properties",
          properties = Vector(Property("ai.timeout-seconds", "180", None))
        )
      )

      Then("the property is preserved for provider-side execution")
      generated.toOption.get.text shouldBe "timeout:180"
    }

    "propagate request purpose and model to provider-side execution" in {
      Given("an AI runner created from existing Textus AI bindings")
      given ExecutionContext = ExecutionContext.create()
      val runner = new TextusAiRunnerProvider(_component())
        .provide(
          SpiContract("ai-runner", classOf[AiRunner]),
          SpiSelection(mode = Some("remote"), engine = Some("http"))
        )
        .toOption
        .get

      When("a generate request carries a purpose-specific model requirement")
      val generated = runner.generate(
        AiGenerateRequest(
          prompt = "inspect-ai-selection",
          requirement = AiRunnerRequirement(
            purpose = Some("linear-feature.worker.anchor-plan"),
            model = Some("gpt-4.1-mini")
          )
        )
      )

      Then("the requirement is visible to the concrete provider request")
      generated.toOption.get.text shouldBe "purpose:linear-feature.worker.anchor-plan;model:gpt-4.1-mini"
    }

    "resolve an application purpose through a runtime-profile class binding" in {
      Given("an AI runner configured with a Gemini profile and application-purpose mapping")
      given ExecutionContext = ExecutionContext.create()
      val configuration = ResolvedConfiguration(
        Configuration(Map(
          "textus.ai.profile" -> ConfigurationValue.StringValue("gemini"),
          "textus.ai.execution-classes.standard-work.model" -> ConfigurationValue.StringValue("gemini-worker")
        )),
        ConfigurationTrace.empty
      )
      val runner = new TextusAiRunnerProvider(
        _component(),
        SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama")),
        _profiles(configuration, "linear-feature.worker.anchor-plan" -> "structured-extraction")
      ).provide(
        SpiContract("ai-runner", classOf[AiRunner]),
        SpiSelection()
      ).toOption.get

      When("a generate request specifies only the purpose")
      val generated = runner.generate(
        AiGenerateRequest(
          prompt = "inspect-ai-selection",
          requirement = AiRunnerRequirement(
            purpose = Some("linear-feature.worker.anchor-plan")
          )
        )
      )

      Then("the runtime profile chooses the provider and model for that purpose")
      generated.toOption.get.text shouldBe "purpose:linear-feature.worker.anchor-plan;model:gemini-worker"
      generated.toOption.get.model shouldBe Some("google")
    }

    "route a Gemma profile purpose through the registered Ollama binding" in {
      Given("a Gemma profile and the existing Gemma/Ollama HTTP bindings")
      val driver = new _FakeHttpDriver(
        """{"response":"local answer","done_reason":"stop","prompt_eval_count":7,"eval_count":3}"""
      )
      given ExecutionContext = _context(driver)
      val configuration = ResolvedConfiguration(
        Configuration(Map("textus.ai.profile" -> ConfigurationValue.StringValue("gemma"))),
        ConfigurationTrace.empty
      )
      val component = new Component() {}
        .withBinding("generate", AiRuntimeGenerateBinding.create(Some(GemmaConfig.default), None, None, None))
        .withBinding("chat", AiRuntimeChatBinding.create(Some(GemmaConfig.default), None, None, None))
      val runner = new TextusAiRunnerProvider(
        component,
        SpiSelection(),
        AiProfileConfig.fromConfiguration(Some(configuration))
      ).provide(
        SpiContract("ai-runner", classOf[AiRunner]),
        SpiSelection()
      ).toOption.get

      When("a caller specifies only the standard simple-work purpose")
      val response = runner.generate(AiGenerateRequest(
        "answer locally",
        requirement = AiRunnerRequirement(purpose = Some("simple-work"))
      )).toOption.get

      Then("the profile-owned Gemma model reaches the registered Ollama endpoint")
      response.text shouldBe "local answer"
      response.model shouldBe Some("gemma:2b")
      response.metadata(AiExecutionFacts.PROVIDER) shouldBe "gemma"
      driver.calls.head should include ("/api/generate")
      driver.body.value should include ("\"model\":\"gemma:2b\"")
    }

    "reject a detailed purpose when its runtime binding lacks the required provider tool" in {
      Given("a local Gemma runtime profile and the grounded-research purpose")
      given ExecutionContext = ExecutionContext.create()
      val configuration = ResolvedConfiguration(
        Configuration(Map("textus.ai.profile" -> ConfigurationValue.StringValue("gemma"))),
        ConfigurationTrace.empty
      )
      val runner = new TextusAiRunnerProvider(
        _component(),
        SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama")),
        AiProfileConfig.fromConfiguration(Some(configuration))
      ).provide(
        SpiContract("ai-runner", classOf[AiRunner]),
        SpiSelection()
      ).toOption.get

      When("the caller selects only grounded research")
      val result = runner.generate(AiGenerateRequest(
        "find current evidence",
        requirement = AiRunnerRequirement(purpose = Some("grounded-research"))
      ))

      Then("provider admission fails before the Gemma service can execute")
      result.isFaillure shouldBe true
      result.toString should include ("AI tools are not supported by provider 'gemma': web_search")
    }

    }

    "operational strategies" which {
    "execute an explicit Gemma-first profile and expose safe attempt lineage" in {
      Given("a Gemma-first profile whose local provider is unavailable")
      given ExecutionContext = ExecutionContext.create()
      val prompt = "gemma-unavailable"
      _GenerateServiceState.reset(prompt)
      val configuration = ResolvedConfiguration(
        Configuration(Map(
          "textus.ai.profile" -> ConfigurationValue.StringValue("gemma-first-gemini"),
          "textus.ai.execution-classes.standard-work.max-cost-microunits" -> ConfigurationValue.StringValue("1000000"),
          "textus.ai.execution-classes.standard-work.max-output-tokens" -> ConfigurationValue.StringValue("100"),
          "textus.ai.execution-classes.standard-work.rate-schedule" -> ConfigurationValue.StringValue("gemma-standard"),
          "textus.ai.execution-classes.standard-work.fallback-rate-schedule" -> ConfigurationValue.StringValue("gemini-standard"),
          "textus.ai.rate-schedules.gemma-standard.input-microunits-per-million-tokens" -> ConfigurationValue.StringValue("0"),
          "textus.ai.rate-schedules.gemma-standard.cached-input-microunits-per-million-tokens" -> ConfigurationValue.StringValue("0"),
          "textus.ai.rate-schedules.gemma-standard.output-microunits-per-million-tokens" -> ConfigurationValue.StringValue("0"),
          "textus.ai.rate-schedules.gemma-standard.reasoning-microunits-per-million-tokens" -> ConfigurationValue.StringValue("0"),
          "textus.ai.rate-schedules.gemini-standard.input-microunits-per-million-tokens" -> ConfigurationValue.StringValue("100"),
          "textus.ai.rate-schedules.gemini-standard.cached-input-microunits-per-million-tokens" -> ConfigurationValue.StringValue("20"),
          "textus.ai.rate-schedules.gemini-standard.output-microunits-per-million-tokens" -> ConfigurationValue.StringValue("500"),
          "textus.ai.rate-schedules.gemini-standard.reasoning-microunits-per-million-tokens" -> ConfigurationValue.StringValue("0")
        )),
        ConfigurationTrace.empty
      )
      val runner = new TextusAiRunnerProvider(
        _component(),
        SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama")),
        _profiles(configuration, "sanpomap-scenario-generation" -> "software-implementation")
      ).provide(SpiContract("ai-runner", classOf[AiRunner]), SpiSelection()).toOption.value

      When("the application requests only its registered purpose")
      val response = runner.generate(AiGenerateRequest(
        prompt,
        requirement = AiRunnerRequirement(
          purpose = Some("sanpomap-scenario-generation"),
          purposeRequired = true
        )
      )).toOption.value

      Then("Gemma is attempted first and the admitted Gemini fallback becomes final")
      response.text shouldBe "generated:google:gemma-unavailable"
      response.metadata(AiExecutionFacts.OPERATIONAL_STRATEGY) shouldBe "structured"
      response.metadata(AiExecutionFacts.ATTEMPT_LINEAGE) shouldBe
        "1:gemma:initial:failure,2:google:commercial-fallback:success"
      response.metadata(AiExecutionFacts.ESCALATION_REASON) shouldBe "availability"
      response.metadata(AiExecutionFacts.FINAL_PROVIDER) shouldBe "google"
      response.metadata(AiExecutionFacts.REPAIR_COUNT) shouldBe "0"
      response.metadata(AiExecutionFacts.LIMITATION_CODES) should include ("cost_estimated")
      response.metadata(AiExecutionFacts.LIMITATION_CODES) should not include ("rate_schedule_unavailable")
      response.metadata(AiExecutionFacts.DURATION_MILLIS).toLong should be >= 0L
      response.metadata.keys.exists(key =>
        key.toLowerCase.contains("credential") ||
          key.toLowerCase.contains("raw_payload") ||
          key.toLowerCase.contains("prompt_text")
      ) shouldBe false
      response.metadata.values.exists(_.contains(prompt)) shouldBe false
      _GenerateServiceState.count(prompt) shouldBe 2
    }

    "execute a tool-grounded strategy through the runtime-owned MCP path" in {
      Given("a Gemma-first standard-work purpose with one operator-owned MCP server set")
      given ExecutionContext = ExecutionContext.create()
      var selectedserverset: Option[String] = None
      var selectedoperationtoolset: Option[String] = None
      val configuration = ResolvedConfiguration(
        Configuration(Map(
          "textus.ai.profile" -> ConfigurationValue.StringValue("gemma-first-gemini"),
          "textus.ai.execution-classes.standard-work.model" ->
            ConfigurationValue.StringValue("functiongemma"),
          "textus.ai.execution-classes.standard-work.mcp-server-set" ->
            ConfigurationValue.StringValue("research-tools"),
          "textus.ai.application-purposes.sanpomap-location-investigation.operational-strategy" ->
            ConfigurationValue.StringValue("tool-grounded")
        )),
        ConfigurationTrace.empty
      )
      val provider = new TextusAiRunnerProvider(
        _component(),
        SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama")),
        _profiles(configuration, "sanpomap-location-investigation" -> "software-implementation")
      ) {
        override private[runtime] def generateWithToolsC(
          selection: SpiSelection,
          mcpServerSet: Option[McpServerSetId],
          operationToolSet: Option[OperationToolSetId],
          prompt: String,
          temperature: Option[Double],
          maxTokens: Option[Int],
          properties: Vector[Property]
        )(using ExecutionContext): Consequence[GenerateResponse] = {
          selectedserverset = mcpServerSet.map(_.print)
          selectedoperationtoolset = operationToolSet.map(_.print)
          Consequence.success(GenerateResponse(
            "tool-grounded result",
            Some("gemma-fixture"),
            Map(
              "gemma.usage.input_tokens" -> "4",
              "gemma.usage.output_tokens" -> "2",
              "gemma.usage.total_tokens" -> "6",
              "gemma.tool_calls" -> "1",
              "gemma.tool_turns" -> "2",
              "gemma.mcp_calls" -> "1",
              "gemma.operation_calls" -> "0",
              "gemma.mcp_turns" -> "2",
              "gemma.mcp_catalog_digest" -> "sha256:fixture"
            )
          ))
        }
      }
      val runner = provider.provide(
        SpiContract("ai-runner", classOf[AiRunner]),
        SpiSelection()
      ).toOption.value

      When("the application requests only its registered investigation purpose")
      val response = runner.generate(AiGenerateRequest(
        "research a station",
        requirement = AiRunnerRequirement(
          purpose = Some("sanpomap-location-investigation"),
          purposeRequired = true
        )
      )).toOption.value

      Then("the selected runtime path receives the resolved server set and publishes safe evidence")
      selectedserverset shouldBe Some("research-tools")
      selectedoperationtoolset shouldBe None
      response.text shouldBe "tool-grounded result"
      response.metadata(AiExecutionFacts.OPERATIONAL_STRATEGY) shouldBe "tool-grounded"
      response.metadata(AiExecutionFacts.ATTEMPT_LINEAGE) shouldBe "1:gemma:tool-grounded:success"
      response.metadata("gemma.mcp_calls") shouldBe "1"
      response.metadata("gemma.mcp_turns") shouldBe "2"
      response.metadata.values.exists(_.contains("research a station")) shouldBe false
    }

    "execute a prompt-grounded strategy with a plain Gemma model" in {
      Given("a standard-work purpose with one runtime-owned CNCF Operation tool set")
      given ExecutionContext = ExecutionContext.create()
      var selectedoperationtoolset: Option[String] = None
      val configuration = ResolvedConfiguration(
        Configuration(Map(
          "textus.ai.profile" -> ConfigurationValue.StringValue("gemma"),
          "textus.ai.execution-classes.standard-work.model" ->
            ConfigurationValue.StringValue("gemma3:12b"),
          "textus.ai.execution-classes.standard-work.operation-tool-set" ->
            ConfigurationValue.StringValue("sanpomap-research"),
          "textus.ai.application-purposes.sanpomap-scenario-research.operational-strategy" ->
            ConfigurationValue.StringValue("prompt-grounded")
        )),
        ConfigurationTrace.empty
      )
      val provider = new TextusAiRunnerProvider(
        _component(),
        SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama")),
        _profiles(configuration, "sanpomap-scenario-research" -> "standard-work")
      ) {
        override private[runtime] def generateWithPromptLoopC(
          selection: SpiSelection,
          mcpServerSet: Option[McpServerSetId],
          operationToolSet: Option[OperationToolSetId],
          prompt: String,
          temperature: Option[Double],
          maxTokens: Option[Int],
          properties: Vector[Property]
        )(using ExecutionContext): Consequence[GenerateResponse] = {
          selectedoperationtoolset = operationToolSet.map(_.print)
          Consequence.success(GenerateResponse(
            "prompt-grounded result",
            Some("gemma3:12b"),
            Map(
              "gemma.prompt_loop_calls" -> "1",
              "gemma.operation_calls" -> "1",
              "gemma.usage.input_tokens" -> "12",
              "gemma.usage.output_tokens" -> "4",
              "gemma.usage.total_tokens" -> "16"
            )
          ))
        }
      }
      val runner = provider.provide(
        SpiContract("ai-runner", classOf[AiRunner]),
        SpiSelection()
      ).toOption.value

      When("the application requests only its registered scenario-research purpose")
      val response = runner.generate(AiGenerateRequest(
        "research intermediate scenario stops",
        requirement = AiRunnerRequirement(
          purpose = Some("sanpomap-scenario-research"),
          purposeRequired = true
        )
      )).toOption.value

      Then("Textus AI selects the provider-neutral prompt loop without native Gemma function calling")
      selectedoperationtoolset shouldBe Some("sanpomap-research")
      response.text shouldBe "prompt-grounded result"
      response.model shouldBe Some("gemma3:12b")
      response.metadata(AiExecutionFacts.OPERATIONAL_STRATEGY) shouldBe "prompt-grounded"
      response.metadata(AiExecutionFacts.ATTEMPT_LINEAGE) shouldBe "1:gemma:prompt-grounded:success"
      response.metadata("gemma.prompt_loop_calls") shouldBe "1"
      response.metadata.values.exists(_.contains("research intermediate scenario stops")) shouldBe false
    }

    "reject a runner-owned tool strategy when the application composes CNCF evidence" in {
      Given("a prompt-grounded profile and a request whose evidence is already composed by the application")
      given ExecutionContext = ExecutionContext.create()
      var promptloopcalled = false
      val configuration = ResolvedConfiguration(
        Configuration(Map(
          "textus.ai.profile" -> ConfigurationValue.StringValue("gemma"),
          "textus.ai.execution-classes.standard-work.operation-tool-set" ->
            ConfigurationValue.StringValue("sanpomap-research"),
          "textus.ai.application-purposes.sanpomap-scenario-research.operational-strategy" ->
            ConfigurationValue.StringValue("prompt-grounded")
        )),
        ConfigurationTrace.empty
      )
      val provider = new TextusAiRunnerProvider(
        _component(),
        SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama")),
        _profiles(configuration, "sanpomap-scenario-research" -> "standard-work")
      ) {
        override private[runtime] def generateWithPromptLoopC(
          selection: SpiSelection,
          mcpServerSet: Option[McpServerSetId],
          operationToolSet: Option[OperationToolSetId],
          prompt: String,
          temperature: Option[Double],
          maxTokens: Option[Int],
          properties: Vector[Property]
        )(using ExecutionContext): Consequence[GenerateResponse] = {
          promptloopcalled = true
          Consequence.success(GenerateResponse("must not execute", Some("fixture")))
        }
      }
      val runner = provider.provide(
        SpiContract("ai-runner", classOf[AiRunner]),
        SpiSelection()
      ).toOption.value

      When("the application submits external evidence to its registered purpose")
      val result = runner.generate(AiGenerateRequest(
        "Research using supplied evidence.",
        requirement = AiRunnerRequirement(
          purpose = Some("sanpomap-scenario-research"),
          purposeRequired = true
        ),
        metadata = Map("cncf.evidence.composed" -> "true")
      ))

      Then("the incompatible strategy is rejected before a runner-owned tool loop starts")
      result should matchPattern { case Consequence.Failure(_) => }
      promptloopcalled shouldBe false
    }

    "reject prompt-grounded execution when aggregate admission exceeds the purpose budget" in {
      Given("a prompt-grounded purpose whose bounded multi-turn envelope exceeds its cost budget")
      given ExecutionContext = ExecutionContext.create()
      var providercalled = false
      val configuration = ResolvedConfiguration(
        Configuration(Map(
          "textus.ai.profile" -> ConfigurationValue.StringValue("gemma"),
          "textus.ai.execution-classes.standard-work.operation-tool-set" ->
            ConfigurationValue.StringValue("sanpomap-research"),
          "textus.ai.execution-classes.standard-work.max-cost-microunits" ->
            ConfigurationValue.StringValue("1"),
          "textus.ai.execution-classes.standard-work.rate-schedule" ->
            ConfigurationValue.StringValue("costed"),
          "textus.ai.rate-schedules.costed.input-microunits-per-million-tokens" ->
            ConfigurationValue.StringValue("1000000"),
          "textus.ai.rate-schedules.costed.cached-input-microunits-per-million-tokens" ->
            ConfigurationValue.StringValue("0"),
          "textus.ai.rate-schedules.costed.output-microunits-per-million-tokens" ->
            ConfigurationValue.StringValue("1000000"),
          "textus.ai.rate-schedules.costed.reasoning-microunits-per-million-tokens" ->
            ConfigurationValue.StringValue("0"),
          "textus.ai.application-purposes.sanpomap-scenario-research.operational-strategy" ->
            ConfigurationValue.StringValue("prompt-grounded")
        )),
        ConfigurationTrace.empty
      )
      val provider = new TextusAiRunnerProvider(
        _component(),
        SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama")),
        _profiles(configuration, "sanpomap-scenario-research" -> "standard-work")
      ) {
        override private[runtime] def generateWithPromptLoopC(
          selection: SpiSelection,
          mcpServerSet: Option[McpServerSetId],
          operationToolSet: Option[OperationToolSetId],
          prompt: String,
          temperature: Option[Double],
          maxTokens: Option[Int],
          properties: Vector[Property]
        )(using ExecutionContext): Consequence[GenerateResponse] = {
          providercalled = true
          Consequence.success(GenerateResponse("must not execute", Some("fixture")))
        }
      }
      val runner = provider.provide(
        SpiContract("ai-runner", classOf[AiRunner]),
        SpiSelection()
      ).toOption.value

      When("the application submits the admitted purpose")
      val result = runner.generate(AiGenerateRequest(
        "research a bounded route",
        requirement = AiRunnerRequirement(
          purpose = Some("sanpomap-scenario-research"),
          purposeRequired = true
        )
      ))

      Then("admission remains terminal and no provider attempt is made")
      result should matchPattern { case Consequence.Failure(_) => }
      providercalled shouldBe false
    }

    "never convert an input or policy failure into commercial fallback" in {
      Given("the same explicit Gemma-first profile and a terminal primary failure")
      given ExecutionContext = ExecutionContext.create()
      val prompt = "strategy-input-denied"
      _GenerateServiceState.reset(prompt)
      val configuration = ResolvedConfiguration(
        Configuration(Map(
          "textus.ai.profile" -> ConfigurationValue.StringValue("gemma-first-gemini")
        )),
        ConfigurationTrace.empty
      )
      val runner = new TextusAiRunnerProvider(
        _component(),
        SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama")),
        _profiles(configuration, "sanpomap-scenario-generation" -> "software-implementation")
      ).provide(SpiContract("ai-runner", classOf[AiRunner]), SpiSelection()).toOption.value

      When("the primary provider returns a terminal input failure")
      val result = runner.generate(AiGenerateRequest(
        prompt,
        requirement = AiRunnerRequirement(
          purpose = Some("sanpomap-scenario-generation"),
          purposeRequired = true
        )
      ))

      Then("the original structured failure remains terminal and the commercial provider is not called")
      result should matchPattern { case Consequence.Failure(_) => }
      val detail = result match {
        case Consequence.Failure(conclusion) => conclusion.display
        case _ => fail("expected a terminal strategy failure")
      }
      detail should include ("fixture input denied")
      detail should not include "without admitted fallback"
      _GenerateServiceState.count(prompt) shouldBe 1
    }

    "report a safe class when the admitted commercial fallback also fails" in {
      Given("a Gemma availability failure followed by a remote availability failure")
      given ExecutionContext = ExecutionContext.create()
      val prompt = "all-providers-unavailable"
      _GenerateServiceState.reset(prompt)
      val configuration = ResolvedConfiguration(
        Configuration(Map(
          "textus.ai.profile" -> ConfigurationValue.StringValue("gemma-first-gemini")
        )),
        ConfigurationTrace.empty
      )
      val runner = new TextusAiRunnerProvider(
        _component(),
        SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama")),
        _profiles(configuration, "sanpomap-scenario-generation" -> "software-implementation")
      ).provide(SpiContract("ai-runner", classOf[AiRunner]), SpiSelection()).toOption.value

      When("both provider attempts fail")
      val result = runner.generate(AiGenerateRequest(
        prompt,
        requirement = AiRunnerRequirement(
          purpose = Some("sanpomap-scenario-generation"),
          purposeRequired = true
        )
      ))

      Then("the response exposes only the terminal fallback class")
      val detail = result match {
        case Consequence.Failure(conclusion) => conclusion.display
        case _ => fail("expected fallback execution failure")
      }
      detail should include ("Commercial fallback execution failed: availability")
      detail should not include prompt
      _GenerateServiceState.count(prompt) shouldBe 2
    }

    "use the factory-owned subsystem for application acceptance operations" in {
      Given("a provider whose captured component predates subsystem attachment")
      given ExecutionContext = ExecutionContext.create()
      val subsystem = new Subsystem(
        "textus-ai-acceptance-owner-spec",
        configuration = ResolvedConfiguration(Configuration.empty, ConfigurationTrace.empty)
      )
      val provider = new TextusAiRunnerProvider(
        _component(),
        assembledSubsystem = Some(subsystem)
      )

      When("an acceptance operation is resolved")
      val result = provider.evaluateCandidateC(
        Some("Missing.Evaluation.evaluate"),
        Some("fixture-purpose"),
        "candidate",
        0,
        1
      )

      Then("the explicit subsystem is used instead of the stale component copy")
      val detail = result match {
        case Consequence.Failure(conclusion) => conclusion.display
        case _ => fail("expected the missing fixture operation to fail")
      }
      detail should include ("Application acceptance operation invocation failed")
      detail should not include "requires an assembled subsystem"
    }

    "repair a deterministic malformed scenario candidate through the bounded runner path" in {
      Given("a Gemma-first profile, a malformed provider candidate, and an acceptance gate")
      given ExecutionContext = ExecutionContext.create()
      val configuration = ResolvedConfiguration(
        Configuration(Map(
          "textus.ai.profile" -> ConfigurationValue.StringValue("gemma-first-gemini"),
          "textus.ai.application-purposes.sanpomap-scenario-generation.acceptance-operation" ->
            ConfigurationValue.StringValue("Sanpomap.Evaluation.evaluateAiCandidate")
        )),
        ConfigurationTrace.empty
      )
      val provider = new TextusAiRunnerProvider(
        _component(),
        SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama")),
        _profiles(configuration, "sanpomap-scenario-generation" -> "software-implementation")
      ) {
        override private[runtime] def evaluateCandidateC(
          operation: Option[String],
          purpose: Option[String],
          candidate: String,
          repairCount: Int,
          maxRepairs: Int
        ): Consequence[AiCandidateAcceptance] =
          if (!candidate.contains("route_intent:"))
            Consequence.success(AiCandidateAcceptance(
              "repair",
              "diagnostics: [{code: missing-route}]",
              "scenario.route_intent",
              None
            ))
          else
            Consequence.success(AiCandidateAcceptance("accept", "", "", None))
      }
      val runner = provider.provide(
        SpiContract("ai-runner", classOf[AiRunner]),
        SpiSelection()
      ).toOption.value

      When("the provider returns an incomplete Scenario DSL before a repaired one")
      val response = runner.generate(AiGenerateRequest(
        "scenario-repair-once",
        requirement = AiRunnerRequirement(
          purpose = Some("sanpomap-scenario-generation"),
          purposeRequired = true
        )
      )).toOption.value

      Then("the runner sends a repair request and accepts only the corrected Scenario DSL")
      response.text should include ("route_intent:")
      response.text should include ("from: start")
      response.metadata(AiExecutionFacts.REPAIR_COUNT) shouldBe "1"
      response.metadata(AiExecutionFacts.FINAL_PROVIDER) shouldBe "gemma"
      response.metadata(AiExecutionFacts.ATTEMPT_LINEAGE) shouldBe
        "1:gemma:initial:success,2:gemma:repair:success"
      response.metadata.get(AiExecutionFacts.ESCALATION_REASON) shouldBe None
    }

    "escalate only after the configured Gemma repair bound is exhausted" in {
      Given("an acceptance gate that keeps rejecting Gemma domain output but accepts Gemini")
      given ExecutionContext = ExecutionContext.create()
      val configuration = ResolvedConfiguration(
        Configuration(Map(
          "textus.ai.profile" -> ConfigurationValue.StringValue("gemma-first-gemini"),
          "textus.ai.application-purposes.sanpomap-scenario-generation.acceptance-operation" ->
            ConfigurationValue.StringValue("Sanpomap.Evaluation.evaluateAiCandidate")
        )),
        ConfigurationTrace.empty
      )
      val provider = new TextusAiRunnerProvider(
        _component(),
        SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama")),
        _profiles(configuration, "sanpomap-scenario-generation" -> "software-implementation")
      ) {
        override private[runtime] def evaluateCandidateC(
          operation: Option[String],
          purpose: Option[String],
          candidate: String,
          repairCount: Int,
          maxRepairs: Int
        ): Consequence[AiCandidateAcceptance] =
          if (candidate.startsWith("generated:google:"))
            Consequence.success(AiCandidateAcceptance("accept", "", "", None))
          else
            Consequence.success(AiCandidateAcceptance(
              "repair",
              "diagnostics: [{code: domain-invalid}]",
              "scenario.route_intent",
              None
            ))
      }
      val runner = provider.provide(
        SpiContract("ai-runner", classOf[AiRunner]),
        SpiSelection()
      ).toOption.value

      When("Gemma still fails after its one admitted repair")
      val response = runner.generate(AiGenerateRequest(
        "repair-then-escalate",
        requirement = AiRunnerRequirement(
          purpose = Some("sanpomap-scenario-generation"),
          purposeRequired = true
        )
      )).toOption.value

      Then("the explicit profile performs one commercial attempt and records why")
      response.metadata(AiExecutionFacts.REPAIR_COUNT) shouldBe "1"
      response.metadata(AiExecutionFacts.ESCALATION_REASON) shouldBe "domain-validation"
      response.metadata(AiExecutionFacts.FINAL_PROVIDER) shouldBe "google"
      response.metadata(AiExecutionFacts.ATTEMPT_LINEAGE) shouldBe
        "1:gemma:initial:success,2:gemma:repair:success,3:google:commercial-fallback:success"
    }

    }

    "purpose policy and admission" which {
    "reject a caller attempt to override an application-purpose runtime binding" in {
      Given("an AI runner with a mapped application purpose and operator class binding")
      given ExecutionContext = ExecutionContext.create()
      val configuration = ResolvedConfiguration(
        Configuration(Map(
          "textus.ai.profile" -> ConfigurationValue.StringValue("gemini"),
          "textus.ai.execution-classes.standard-work.model" -> ConfigurationValue.StringValue("operator-profile-model")
        )),
        ConfigurationTrace.empty
      )
      val runner = new TextusAiRunnerProvider(
        _component(),
        SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama")),
        _profiles(configuration, "sanpomap-scenario-generation" -> "structured-extraction")
      ).provide(
        SpiContract("ai-runner", classOf[AiRunner]),
        SpiSelection()
      ).toOption.get

      When("a request selects the purpose without provider selection fields")
      val profiled = runner.generate(
        AiGenerateRequest(
          prompt = "inspect-ai-selection",
          requirement = AiRunnerRequirement(purpose = Some("sanpomap-scenario-generation"))
        )
      )

      And("another request attempts to select local Gemma")
      val overridden = runner.generate(
        AiGenerateRequest(
          prompt = "inspect-ai-selection",
          requirement = AiRunnerRequirement(
            purpose = Some("sanpomap-scenario-generation"),
            mode = Some("local"),
            engine = Some("ollama"),
            model = Some("operator-request-model")
          )
        )
      )

      Then("the runtime profile controls the first request and rejects caller selection")
      profiled.toOption.get.model shouldBe Some("google")
      profiled.toOption.get.text shouldBe "purpose:sanpomap-scenario-generation;model:operator-profile-model"
      overridden.isFaillure shouldBe true
      overridden.toString should include ("callers may select only an application purpose")
    }

    "reject operator attempts to replace the selected runtime provider" in {
      Given("a configured application purpose that attempts to choose a provider")
      given ExecutionContext = ExecutionContext.create()
      val configuration = ResolvedConfiguration(
        Configuration(Map(
          "textus.ai.profile" -> ConfigurationValue.StringValue("gemini"),
          "textus.ai.application-purposes.sanpomap-location-investigation.provider" -> ConfigurationValue.StringValue("unavailable-provider")
        )),
        ConfigurationTrace.empty
      )
      val runner = new TextusAiRunnerProvider(
        _component(),
        SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama")),
        _profiles(configuration, "sanpomap-location-investigation" -> "software-analysis")
      ).provide(
        SpiContract("ai-runner", classOf[AiRunner]),
        SpiSelection()
      ).toOption.get

      When("a request selects the invalid application purpose")
      val result = runner.generate(
        AiGenerateRequest(
          prompt = "inspect-ai-selection",
          requirement = AiRunnerRequirement(purpose = Some("sanpomap-location-investigation"))
        )
      )

      Then("the request fails instead of accepting an application-owned provider")
      result shouldBe a[Consequence.Failure[_]]
      result match
        case Consequence.Failure(conclusion) =>
          conclusion.display should include ("application purpose may not configure this key")
        case _ => fail("application purposes must not choose a provider")
    }

    "reject an unknown required application purpose before any AI operation reaches a provider" in {
      Given("an AI runner with a selected runtime profile but no application mapping")
      given ExecutionContext = ExecutionContext.create()
      val prompt = "required-application-purpose-unconfigured"
      _GenerateServiceState.reset(prompt)
      val configuration = ResolvedConfiguration(
        Configuration(Map("textus.ai.profile" -> ConfigurationValue.StringValue("gemini"))),
        ConfigurationTrace.empty
      )
      val runner = new TextusAiRunnerProvider(
        _component(),
        SpiSelection(mode = Some("remote"), engine = Some("http")),
        AiProfileConfig.fromConfiguration(Some(configuration))
      ).provide(
        SpiContract("ai-runner", classOf[AiRunner]),
        SpiSelection()
      ).toOption.get
      val requirement = AiRunnerRequirement(
        purpose = Some("artscene-exhibition-web-research"),
        purposeRequired = true
      )

      When("generate, record generation, and chat request that purpose")
      val generated = runner.generate(AiGenerateRequest(prompt, requirement = requirement))
      val recorded = runner.generateRecord(AiRecordRequest(prompt, _artscene_record_schema, requirement = requirement))
      val chatted = runner.chat(AiChatRequest(Vector(AiMessage("user", prompt)), requirement = requirement))

      Then("each unknown application purpose fails structurally without invoking the provider")
      Vector(generated, recorded, chatted).foreach {
        case Consequence.Failure(conclusion) =>
          conclusion.display should include ("AI application purpose is not registered")
        case _ => fail("an unknown application purpose must fail before execution")
      }
      _GenerateServiceState.count(prompt) shouldBe 0
    }

    "admit a purpose registered through a Port after the runtime scope and enforce its concurrency limit" in {
      Given("a runtime scope with no bootstrap application admission")
      given ExecutionContext = ExecutionContext.create()
      given scalacontext: scala.concurrent.ExecutionContext = scala.concurrent.ExecutionContext.global
      val configuration = ResolvedConfiguration(
        Configuration(Map(
          "textus.ai.profile" -> ConfigurationValue.StringValue("gemini"),
          "textus.ai.execution-classes.standard-work.provider" -> ConfigurationValue.StringValue("gemma"),
          "textus.ai.execution-classes.standard-work.mode" -> ConfigurationValue.StringValue("local"),
          "textus.ai.execution-classes.standard-work.engine" -> ConfigurationValue.StringValue("ollama"),
          "textus.ai.execution-classes.standard-work.model" -> ConfigurationValue.StringValue("fixture")
        )),
        ConfigurationTrace.empty
      )
      val subsystem = new Subsystem(
        name = "textus-ai-late-concurrency-port-spec",
        configuration = configuration
      )
      val registrations = new AiRunnerApplicationPurposeRegistrationSocketSet {}
      val profiles = AiProfileConfig.fromConfiguration(
        Some(configuration),
        AiApplicationPurposeCatalog.fromSocket(registrations)
      )
      val state = new AiConcurrencyAdmissionState()
      val component = _component()
      val runtimeid = ComponentId("org.simplemodeling.textus.TextusAiRunnerLateRegistrationRuntimeSpec")
      component.initialize(ComponentInit(
        subsystem = subsystem,
        core = Component.Core.create(
          name = runtimeid.name,
          componentid = runtimeid,
          instanceid = ComponentInstanceId.default(runtimeid),
          protocol = Protocol.empty
        ),
        origin = ComponentOrigin.Main
      ))
      component.withScopeContext(ScopeContext(
        ScopeKind.Component,
        "textus-ai-late-concurrency-port-spec",
        None,
        summon[ExecutionContext].observability
      ))
      state.registerBootstrap(Set.empty)
      val provider = new TextusAiRunnerProvider(
        component,
        SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama")),
        profiles,
        state
      )
      val runtime = component.withPort(
        Component.Port
          .of(provider)
          .orElse(Component.Port.input(registrations))
          .orElse(component.port)
      )
      val application = new Component() {}.withPort(Component.Port.of(
        AiRunnerApplicationPurposeRegistration(Vector(AiRunnerApplicationPurpose(
          "sanpomap-location-investigation",
          "software-implementation",
          AiRunnerApplicationPurposePolicy(maxConcurrent = Some(1))
        )))
      ))
      val applicationid = ComponentId("org.simplemodeling.textus.TextusAiRunnerLateRegistrationApplicationSpec")
      application.initialize(ComponentInit(
        subsystem = subsystem,
        core = Component.Core.create(
          name = applicationid.name,
          componentid = applicationid,
          instanceid = ComponentInstanceId.default(applicationid),
          protocol = Protocol.empty
        ),
        origin = ComponentOrigin.Main
      ))

      When("the application registration is bound through its Port after the runtime scope exists")
      SpiResolver.resolve(Vector(application, runtime)) shouldBe a[Consequence.Success[_]]
      val runner = provider.provide(
        SpiContract("ai-runner", classOf[AiRunner]),
        SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama"))
      ).toOption.get
      val policy = profiles.resolveRequired(AiRunnerRequirement(
        purpose = Some("sanpomap-location-investigation"),
        purposeRequired = true
      )).toOption.get.policy
      val started = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      val first = Future {
        provider.withConcurrencyAdmissionC(policy) {
          started.countDown()
          release.await(2, TimeUnit.SECONDS)
          Consequence.success("first")
        }
      }
      started.await(1, TimeUnit.SECONDS) shouldBe true
      val second = provider.withConcurrencyAdmissionC(policy)(Consequence.success("second"))
      release.countDown()

      Then("the late purpose is resolved from the Port and its one-request admission is enforced")
      second shouldBe a[Consequence.Failure[_]]
      Await.result(first, 2.seconds) shouldBe a[Consequence.Success[_]]
      runner.generate(AiGenerateRequest(
        "late-concurrency-registration",
        requirement = AiRunnerRequirement(
          purpose = Some("sanpomap-location-investigation"),
          purposeRequired = true
        )
      )) shouldBe a[Consequence.Success[_]]
    }

    "preserve a bootstrap admission while admitting a late-registered application purpose" in {
      Given("a component scope with one bootstrap concurrency grant and a distinct late application purpose")
      given ExecutionContext = ExecutionContext.create()
      val bootstrapscope = ConcurrencyScopeId.parseC("bootstrap-web-analysis").toOption.get
      val admission = ScopedConcurrencyAdmission.createC(Vector(ConcurrencyGrant(bootstrapscope, 1))).toOption.get
      val state = new AiConcurrencyAdmissionState()
      state.registerBootstrap(Set(bootstrapscope))
      val scope = ScopeContext(
        ScopeKind.Component,
        "textus-ai-late-concurrency-spec",
        None,
        summon[ExecutionContext].observability,
        scopedconcurrencyadmissionoption = Some(admission)
      )
      val configuration = ResolvedConfiguration(
        Configuration(Map(
          "textus.ai.profile" -> ConfigurationValue.StringValue("gemini"),
          "textus.ai.execution-classes.standard-work.provider" -> ConfigurationValue.StringValue("gemma"),
          "textus.ai.execution-classes.standard-work.mode" -> ConfigurationValue.StringValue("local"),
          "textus.ai.execution-classes.standard-work.engine" -> ConfigurationValue.StringValue("ollama"),
          "textus.ai.execution-classes.standard-work.model" -> ConfigurationValue.StringValue("fixture")
        )),
        ConfigurationTrace.empty
      )
      val profiles = AiProfileConfig.fromConfiguration(
        Some(configuration),
        AiApplicationPurposeCatalog.fromRegistrations(Vector(
          AiRunnerApplicationPurposeRegistration(Vector(
            AiRunnerApplicationPurpose(
              "bootstrap-web-analysis",
              "software-implementation",
              AiRunnerApplicationPurposePolicy(maxConcurrent = Some(1))
            ),
            AiRunnerApplicationPurpose(
              "late-web-analysis",
              "software-implementation",
              AiRunnerApplicationPurposePolicy(maxConcurrent = Some(1))
            )
          ))
        ))
      )
      val runner = new TextusAiRunnerProvider(
        _component().withScopeContext(scope),
        SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama")),
        profiles,
        state
      ).provide(
        SpiContract("ai-runner", classOf[AiRunner]),
        SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama"))
      ).toOption.get
      val lease = admission.acquireC(bootstrapscope).toOption

      When("the bootstrap and late purposes run after the bootstrap scope is established")
      val bootstrap = runner.generate(AiGenerateRequest(
        "bootstrap-concurrency-registration",
        requirement = AiRunnerRequirement(
          purpose = Some("bootstrap-web-analysis"),
          purposeRequired = true
        )
      ))
      lease.foreach(_.release())
      val late = runner.generate(AiGenerateRequest(
        "late-concurrency-registration-with-bootstrap",
        requirement = AiRunnerRequirement(
          purpose = Some("late-web-analysis"),
          purposeRequired = true
        )
      ))

      Then("the bootstrap limit remains active and the late purpose receives its own admission")
      bootstrap.isFaillure shouldBe true
      late shouldBe a[Consequence.Success[_]]
    }

    "apply an application-purpose policy to a runtime profile without caller selection" in {
      Given("a Gemini profile, a bounded standard class, and a mapped record purpose")
      given ExecutionContext = ExecutionContext.create()
      val configuration = ResolvedConfiguration(
        Configuration(Map(
          "textus.ai.profile" -> ConfigurationValue.StringValue("gemini"),
          "textus.ai.execution-classes.standard-work.max-input-tokens" -> ConfigurationValue.StringValue("128"),
          "textus.ai.execution-classes.standard-work.max-output-tokens" -> ConfigurationValue.StringValue("240"),
          "textus.ai.execution-classes.standard-work.timeout-seconds" -> ConfigurationValue.StringValue("90"),
          "textus.ai.execution-classes.standard-work.record-retry-limit" -> ConfigurationValue.StringValue("2"),
          "textus.ai.application-purposes.artscene-exhibition-extraction.output-schema-id" -> ConfigurationValue.StringValue("artscene.exhibitions.v1"),
          "textus.ai.application-purposes.artscene-exhibition-extraction.prompt-contract-id" -> ConfigurationValue.StringValue("artscene.exhibition.extract.v1")
        )),
        ConfigurationTrace.empty
      )
      val runner = new TextusAiRunnerProvider(
        _component(),
        SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama")),
        _profiles(configuration, "artscene-exhibition-extraction" -> "structured-extraction")
      ).provide(SpiContract("ai-runner", classOf[AiRunner]), SpiSelection()).toOption.get
      val requirement = AiRunnerRequirement(
        purpose = Some("artscene-exhibition-extraction"),
        purposeRequired = true
      )
      val identities = Vector(
        Property("ai.output-schema-id", "artscene.exhibitions.v1", None),
        Property("ai.prompt-contract-id", "artscene.exhibition.extract.v1", None)
      )

      When("a caller requests the mapped structured record without concrete selection")
      val result = runner.generateRecord(
        AiRecordRequest("strict-record", _artscene_record_schema, requirement = requirement, properties = identities)
      )

      Then("the runtime profile selects Gemini and publishes the merged policy")
      result.toOption.get.metadata(AiExecutionFacts.PROVIDER) shouldBe "google"
      result.toOption.get.metadata(AiExecutionFacts.POLICY_RUNTIME_PROFILE) shouldBe "gemini"
      result.toOption.get.metadata(AiExecutionFacts.POLICY_EFFECTIVE_EXECUTION_CLASS) shouldBe "standard-work"
      result.toOption.get.metadata(AiExecutionFacts.POLICY_MAX_INPUT_TOKENS) shouldBe "128"
      result.toOption.get.metadata(AiExecutionFacts.POLICY_MAX_OUTPUT_TOKENS) shouldBe "240"
      result.toOption.get.metadata(AiExecutionFacts.POLICY_TIMEOUT_SECONDS) shouldBe "90"
      result.toOption.get.metadata(AiExecutionFacts.POLICY_RECORD_RETRY_LIMIT) shouldBe "2"
    }

    "reject an application purpose that broadens its runtime-class policy" in {
      Given("a bounded standard runtime execution and a broader application purpose")
      val configuration = ResolvedConfiguration(
        Configuration(Map(
          "textus.ai.profile" -> ConfigurationValue.StringValue("gemini"),
          "textus.ai.execution-classes.deep-thinking.max-output-tokens" -> ConfigurationValue.StringValue("240"),
          "textus.ai.application-purposes.invalid-web-analysis.max-output-tokens" -> ConfigurationValue.StringValue("241")
        )),
        ConfigurationTrace.empty
      )

      When("the application purpose is resolved")
      val result = _profiles(configuration, "invalid-web-analysis" -> "web-analysis").resolveRequired(
        AiRunnerRequirement(purpose = Some("invalid-web-analysis"), purposeRequired = true)
      )

      Then("the policy is rejected before provider selection")
      result.isFaillure shouldBe true
      result.toString should include ("may not broaden inherited execution policy")
    }

    "apply runtime-owned tool defaults through a standard purpose" in {
      Given("a Gemini deep-thinking override that enables logical Web tools")
      given ExecutionContext = ExecutionContext.create()
      val configuration = ResolvedConfiguration(
        Configuration(Map(
          "textus.ai.profile" -> ConfigurationValue.StringValue("gemini"),
          "textus.ai.execution-classes.deep-thinking.tools" -> ConfigurationValue.StringValue("url_context,web_search")
        )),
        ConfigurationTrace.empty
      )
      val runner = new TextusAiRunnerProvider(
        _component(),
        SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama")),
        AiProfileConfig.fromConfiguration(Some(configuration))
      ).provide(SpiContract("ai-runner", classOf[AiRunner]), SpiSelection()).toOption.get

      When("a caller selects web-analysis without a tool override")
      val result = runner.generate(AiGenerateRequest(
        "inspect-ai-tools",
        requirement = AiRunnerRequirement(purpose = Some("web-analysis"), purposeRequired = true)
      ))

      Then("the profile supplies the admitted logical tool set")
      result.toOption.get.text shouldBe "tools:url_context,web_search"
      result.toOption.get.metadata(AiExecutionFacts.TOOLS) shouldBe "url_context,web_search"
    }

    "permit an application purpose to narrow but not broaden its standard-purpose policy" in {
      Given("a bounded Web-analysis execution class and application-purpose mappings")
      val values = Map(
        "textus.ai.profile" -> ConfigurationValue.StringValue("gemini"),
        "textus.ai.execution-classes.deep-thinking.max-input-tokens" -> ConfigurationValue.StringValue("100"),
        "textus.ai.execution-classes.deep-thinking.max-output-tokens" -> ConfigurationValue.StringValue("480"),
        "textus.ai.execution-classes.deep-thinking.timeout-seconds" -> ConfigurationValue.StringValue("90"),
        "textus.ai.execution-classes.deep-thinking.max-concurrent" -> ConfigurationValue.StringValue("2"),
        "textus.ai.application-purposes.artscene-exhibition-web-research.max-input-tokens" -> ConfigurationValue.StringValue("50"),
        "textus.ai.application-purposes.artscene-exhibition-web-research.max-output-tokens" -> ConfigurationValue.StringValue("240"),
        "textus.ai.application-purposes.artscene-exhibition-web-research.timeout-seconds" -> ConfigurationValue.StringValue("45"),
        "textus.ai.application-purposes.artscene-exhibition-web-research.max-concurrent" -> ConfigurationValue.StringValue("1"),
        "textus.ai.application-purposes.invalid-web-analysis.timeout-seconds" -> ConfigurationValue.StringValue("120"),
        "textus.ai.application-purposes.invalid-input-web-analysis.max-input-tokens" -> ConfigurationValue.StringValue("101")
      )
      val profiles = _profiles(ResolvedConfiguration(
        Configuration(values),
        ConfigurationTrace.empty
      ),
        "artscene-exhibition-web-research" -> "web-analysis",
        "invalid-web-analysis" -> "web-analysis",
        "invalid-input-web-analysis" -> "web-analysis"
      )

      When("the narrowed and broadened application purposes are resolved")
      val narrowed = profiles.resolveRequired(AiRunnerRequirement(
        purpose = Some("artscene-exhibition-web-research"),
        purposeRequired = true
      ))
      val broadened = profiles.resolveRequired(AiRunnerRequirement(
        purpose = Some("invalid-web-analysis"),
        purposeRequired = true
      ))
      val broadenedinput = profiles.resolveRequired(AiRunnerRequirement(
        purpose = Some("invalid-input-web-analysis"),
        purposeRequired = true
      ))

      Then("only the application policy that stays within the standard bound is admitted")
      narrowed.toOption.map(_.policy.maxInputTokens) shouldBe Some(Some(50))
      narrowed.toOption.map(_.policy.maxOutputTokens) shouldBe Some(Some(240))
      narrowed.toOption.map(_.policy.timeoutSeconds) shouldBe Some(Some(45L))
      narrowed.toOption.map(_.policy.maxConcurrent) shouldBe Some(Some(1))
      profiles.concurrencyAdmissionC.toOption.flatten should not be empty
      broadened.isFaillure shouldBe true
      broadened.toString should include ("may not broaden inherited execution policy")
      broadenedinput.isFaillure shouldBe true
      broadenedinput.toString should include ("may not broaden inherited execution policy")
    }

    }

    "provider protocol adapters" which {
    "send Gemini tool requests through the Interactions API" in {
      Given("a Google provider service with a fake HTTP driver")
      val driver = new _FakeHttpDriver(
        """{"output_text":"grounded","steps":[{"type":"google_search_call"},{"type":"model_output","content":[{"type":"text","text":"grounded","annotations":[{"type":"url_citation"}]}]}]}"""
      )
      given ExecutionContext = _context(driver)
      val service = new GoogleGenerateService(
        GoogleRuntimeConfig(
          endpoint = URI.create("https://generativelanguage.googleapis.com"),
          apiKey = "test-google-key",
          model = "gemini-test"
        ),
        summon[ExecutionContext]
      )

      When("a generate request enables URL context and web search")
      val response = service.generate(
        GenerateRequest(
          prompt = "find official page",
          maxTokens = Some(120),
          properties = Vector(Property("ai.tools", "url_context,web_search", None))
        )
      ).toOption.get

      Then("the provider maps logical tools to Gemini tool names")
      driver.calls.head should include ("/v1beta/interactions")
      driver.headers.get("x-goog-api-key") shouldBe Some("test-google-key")
      driver.body.value should include (""""type":"url_context"""")
      driver.body.value should include (""""type":"google_search"""")
      driver.body.value should include ("\"generation_config\":{\"max_output_tokens\":120}")
      response.metadata("ai.provider_tools") shouldBe "url_context,google_search"
      response.metadata("google.google_search_calls") shouldBe "1"
      response.metadata("google.url_citations") shouldBe "1"
    }

    "read Gemini Interactions model output when output_text is absent" in {
      Given("a Google provider response with a thought step before model output")
      val driver = new _FakeHttpDriver(
        """{"id":"v1_test","status":"completed","steps":[{"type":"thought","signature":"opaque"},{"type":"model_output","content":[{"type":"text","text":"{\"exhibitions\":[]}"}]},{"type":"url_context_call"},{"type":"url_context_result","result":[{"url":"https://example.com","status":"success"}]}],"model":"gemini-test"}"""
      )
      given ExecutionContext = _context(driver)
      val service = new GoogleGenerateService(
        GoogleRuntimeConfig(
          endpoint = URI.create("https://generativelanguage.googleapis.com"),
          apiKey = "test-google-key",
          model = "gemini-test"
        ),
        summon[ExecutionContext]
      )

      When("a generate request enables Gemini tools")
      val response = service.generate(
        GenerateRequest(
          prompt = "find official page",
          properties = Vector(Property("ai.tools", "url_context,web_search", None))
        )
      ).toOption.get

      Then("the model output text is used as the AI response")
      response.text shouldBe """{"exhibitions":[]}"""
      response.metadata("google.url_context_calls") shouldBe "1"
    }

    "classify Gemini Interactions responses with no model output text" in {
      Given("a Google provider response where tools ran but the model returned no text")
      val driver = new _FakeHttpDriver(
        """{"id":"v1_test","status":"completed","steps":[{"type":"google_search_call"},{"type":"google_search_result"},{"type":"url_context_call"}],"model":"gemini-test"}"""
      )
      given ExecutionContext = _context(driver)
      val service = new GoogleGenerateService(
        GoogleRuntimeConfig(
          endpoint = URI.create("https://generativelanguage.googleapis.com"),
          apiKey = "test-google-key",
          model = "gemini-test"
        ),
        summon[ExecutionContext]
      )

      When("a generate request enables Gemini tools")
      val response = service.generate(
        GenerateRequest(
          prompt = "find official page",
          properties = Vector(Property("ai.tools", "url_context,web_search", None))
        )
      )

      Then("the provider returns a structured diagnostic instead of a fixed-path missing-property error")
      response shouldBe a[Consequence.Failure[_]]
      response match
        case Consequence.Failure(conclusion) =>
          conclusion.display should include ("Google Interactions response did not contain model output text")
          conclusion.display should include ("google_search_call")
          conclusion.display should not include ("steps.0.content.0.text")
        case _ => fail("missing model output should fail")
    }

    "prefer Gemini Interactions model output when output_text is blank" in {
      Given("a Google provider response with blank output_text and model output in steps")
      val driver = new _FakeHttpDriver(
        """{"id":"v1_test","status":"completed","output_text":"  ","steps":[{"type":"model_output","content":[{"type":"text","text":"{\"exhibitions\":[]}"}]}],"model":"gemini-test"}"""
      )
      given ExecutionContext = _context(driver)
      val service = new GoogleGenerateService(
        GoogleRuntimeConfig(
          endpoint = URI.create("https://generativelanguage.googleapis.com"),
          apiKey = "test-google-key",
          model = "gemini-test"
        ),
        summon[ExecutionContext]
      )

      When("a generate request enables Gemini tools")
      val response = service.generate(
        GenerateRequest(
          prompt = "find official page",
          properties = Vector(Property("ai.tools", "url_context,web_search", None))
        )
      ).toOption.get

      Then("the blank top-level output does not hide usable model output text")
      response.text shouldBe """{"exhibitions":[]}"""
    }

    "send OpenAI tool requests through the Responses API" in {
      Given("an OpenAI provider service with a fake HTTP driver")
      val driver = new _FakeHttpDriver(
        """{"id":"resp_test","output_text":"grounded","output":[{"type":"web_search_call"}]}"""
      )
      given ExecutionContext = _context(driver)
      val service = new OpenAiGenerateService(
        OpenAiRuntimeConfig(
          endpoint = URI.create("https://api.openai.com"),
          apiKey = "test-openai-key",
          model = "gpt-test"
        ),
        summon[ExecutionContext]
      )

      When("a generate request enables URL context through the provider-neutral tool contract")
      val response = service.generate(
        GenerateRequest(
          prompt = "find official page",
          maxTokens = Some(120),
          properties = Vector(
            Property("ai.tools", "url_context", None),
            Property("ai.openai.web_search.search_context_size", "low", None)
          )
        )
      ).toOption.get

      Then("the provider maps the logical tool to OpenAI web search")
      driver.calls.head should include ("/v1/responses")
      driver.headers.get("Authorization") shouldBe Some("Bearer test-openai-key")
      driver.body.value should include (""""type":"web_search"""")
      driver.body.value should include (""""search_context_size":"low"""")
      driver.body.value should include ("\"max_output_tokens\":120")
      response.metadata("ai.provider_tools") shouldBe "web_search"
      response.metadata("openai.web_search_calls") shouldBe "1"
      response.metadata("openai.response_id") shouldBe "resp_test"
    }

    "send Anthropic API requests through Messages without selecting Claude Code" in {
      Given("an Anthropic Messages service with a fake HTTP driver")
      val driver = new _FakeHttpDriver(
        """{"id":"msg_test","content":[{"type":"text","text":"anthropic answer"}],"stop_reason":"end_turn","usage":{"input_tokens":11,"cache_read_input_tokens":2,"output_tokens":7}}"""
      )
      given ExecutionContext = _context(driver)
      val service = new AnthropicGenerateService(
        AnthropicRuntimeConfig(
          endpoint = URI.create("https://api.anthropic.com"),
          apiKey = "test-anthropic-key",
          model = "claude-test"
        ),
        summon[ExecutionContext]
      )

      When("a plain generate request uses the direct Anthropic API")
      val response = service.generate(GenerateRequest("direct API prompt", maxTokens = Some(120))).toOption.get
      val toolrequest = service.generate(GenerateRequest(
        "tool prompt",
        properties = Vector(Property("ai.tools", "web_search", None))
      ))
      val structuredrequest = service.generate(GenerateRequest(
        "structured prompt",
        recordSchema = Some(Record.dataAuto("type" -> "object"))
      ))

      Then("the provider uses Messages credentials and returns safe response facts")
      driver.calls.head should include ("/v1/messages")
      driver.headers.get("x-api-key") shouldBe Some("test-anthropic-key")
      driver.headers.get("anthropic-version") shouldBe Some("2023-06-01")
      driver.body.value should include ("\"model\":\"claude-test\"")
      driver.body.value should include ("\"max_tokens\":120")
      response.text shouldBe "anthropic answer"
      response.metadata("anthropic.response_id") shouldBe "msg_test"
      response.metadata("anthropic.usage.total_tokens") shouldBe "18"
      toolrequest.isFaillure shouldBe true
      toolrequest.toString should include ("AI tools are not supported by provider 'anthropic'")
      structuredrequest.isFaillure shouldBe true
      structuredrequest.toString should include ("AI structured record generation is not supported by provider 'anthropic'")
      driver.calls should have size 1
    }

    "keep Claude Code as a fixed managed CLI without runtime-owned tool catalog access" in {
      Given("a Claude Code service without an admitted execution profile")
      given ExecutionContext = ExecutionContext.create()
      val service = new ClaudeCodeGenerateService(
        ClaudeCodeRuntimeConfig("/usr/local/bin/claude"),
        summon[ExecutionContext]
      )

      When("a structured record or function-tool request is made")
      val structured = service.generate(GenerateRequest(
        "structured prompt",
        recordSchema = Some(Record.dataAuto("type" -> "object"))
      ))
      val tools = service.generate(GenerateRequest(
        "tool prompt",
        properties = Vector(Property("ai.tools", "web_search", None))
      ))

      Then("it fails before attempting a local process execution")
      structured.isFaillure shouldBe true
      structured.toString should include ("AI structured record generation is not supported by provider 'claude'")
      tools.isFaillure shouldBe true
      tools.toString should include ("AI tools are not supported by provider 'claude'")
    }

    }

    "provider policy and failure handling" which {
    "map Gemma output and timeout policies to the CNCF HTTP boundary" in {
      Given("a Gemma service with a deterministic HTTP driver")
      val driver = new _FakeHttpDriver(
        """{"response":"gemma answer","done_reason":"stop","prompt_eval_count":9,"eval_count":5}"""
      )
      given ExecutionContext = _context(driver)
      val service = new GemmaOllamaGenerateService(
        GemmaRuntimeConfig(endpoint = URI.create("http://ollama:11434")),
        summon[ExecutionContext]
      )

      When("a bounded generation request reaches the local provider")
      val response = service.generate(
        GenerateRequest(
          "bounded local answer",
          maxTokens = Some(17),
          properties = Vector(Property("ai.timeout-seconds", "44", None))
        )
      ).toOption.get

      Then("Ollama receives its output cap and CNCF receives the effective timeout")
      response.text shouldBe "gemma answer"
      driver.body.value should include ("\"options\":{\"num_predict\":17}")
      driver.lastProperties.find(_.name == "http.timeout-seconds").map(_.value.toString) shouldBe Some("44")
    }

    "reject provider responses that exceed an effective output-token maximum" in {
      Given("a runner whose deterministic Google binding reports eight output tokens")
      given ExecutionContext = ExecutionContext.create()
      val runner = new TextusAiRunnerProvider(
        _component(),
        SpiSelection(provider = Some("google"), mode = Some("remote"), engine = Some("gemini"))
      ).provide(
        SpiContract("ai-runner", classOf[AiRunner]),
        SpiSelection()
      ).toOption.get
      val requirement = AiRunnerRequirement(provider = Some("google"))

      When("generate, record, and chat each request a lower output-token maximum")
      val results = Vector(
        runner.generate(AiGenerateRequest("execution-facts", maxTokens = Some(7), requirement = requirement)),
        runner.generateRecord(AiRecordRequest("strict-record", _artscene_record_schema, maxTokens = Some(7), requirement = requirement)),
        runner.chat(AiChatRequest(Vector(AiMessage("user", "limited")), maxTokens = Some(7), requirement = requirement))
      )

      Then("all operations return a structured limit failure rather than a successful over-budget response")
      results.foreach {
        case Consequence.Failure(conclusion) =>
          conclusion.display should include ("AI provider output tokens exceeded maximum: limit=7 actual=8")
        case _ =>
          fail("an over-budget provider response must not be returned as success")
      }
    }

    "preserve provider response facts for plain provider endpoints" in {
      Given("plain Google OpenAI and Gemma provider responses")
      val googledriver = new _FakeHttpDriver(
        """{"responseId":"google_plain","candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"google answer"}]}}],"usageMetadata":{"promptTokenCount":11,"cachedContentTokenCount":3,"candidatesTokenCount":7,"thoughtsTokenCount":2,"totalTokenCount":18}}"""
      )
      val googlecontext = _context(googledriver)
      val google = new GoogleGenerateService(
        GoogleRuntimeConfig(
          endpoint = URI.create("https://generativelanguage.googleapis.com"),
          apiKey = "test-google-key",
          model = "gemini-test"
        ),
        googlecontext
      ).generate(GenerateRequest("plain")).toOption.get

      val openaidriver = new _FakeHttpDriver(
        """{"id":"chatcmpl_plain","choices":[{"finish_reason":"stop","message":{"content":"openai answer"}}],"usage":{"prompt_tokens":12,"prompt_tokens_details":{"cached_tokens":4},"completion_tokens":6,"completion_tokens_details":{"reasoning_tokens":2},"total_tokens":18}}"""
      )
      val openaicontext = _context(openaidriver)
      val openai = new OpenAiGenerateService(
        OpenAiRuntimeConfig(
          endpoint = URI.create("https://api.openai.com"),
          apiKey = "test-openai-key",
          model = "gpt-test"
        ),
        openaicontext
      ).generate(GenerateRequest("plain")).toOption.get

      val gemmadriver = new _FakeHttpDriver(
        """{"response":"gemma answer","done_reason":"stop","prompt_eval_count":9,"eval_count":5}"""
      )
      val gemmacontext = _context(gemmadriver)
      val gemma = new GemmaOllamaGenerateService(
        GemmaRuntimeConfig(endpoint = URI.create("http://ollama:11434")),
        gemmacontext
      ).generate(GenerateRequest("plain")).toOption.get

      When("each provider returns a successful plain response")

      Then("its safe response facts remain available for Textus normalization")
      google.metadata("google.response_id") shouldBe "google_plain"
      google.metadata("google.finish_reason") shouldBe "STOP"
      google.metadata("google.usage.total_tokens") shouldBe "18"
      google.metadata("google.usage.cached_input_tokens") shouldBe "3"
      google.metadata("google.usage.reasoning_tokens") shouldBe "2"
      openai.metadata("openai.response_id") shouldBe "chatcmpl_plain"
      openai.metadata("openai.finish_reason") shouldBe "stop"
      openai.metadata("openai.usage.input_tokens") shouldBe "12"
      openai.metadata("openai.usage.cached_input_tokens") shouldBe "4"
      openai.metadata("openai.usage.reasoning_tokens") shouldBe "2"
      gemma.metadata("gemma.finish_reason") shouldBe "stop"
      gemma.metadata("gemma.usage.output_tokens") shouldBe "5"
      gemma.metadata("gemma.usage.total_tokens") shouldBe "14"
    }

    "run Gemma structured records through the registered runtime binding" in {
      Given("a Gemma runtime binding backed by a deterministic Ollama response")
      val config = GemmaRuntimeConfig(endpoint = URI.create("http://ollama:11434"))
      val successcontext = _context(new _FakeHttpDriver(
        """{"response":"{\"exhibitions\":[{\"title\":\"Gemma Exhibition\",\"period_start\":\"2026-07-01\",\"period_end\":\"2026-07-31\",\"confidence\":88}]}","done_reason":"stop","prompt_eval_count":10,"eval_count":8}"""
      ))
      val successrunner = _gemma_runner(config, successcontext)

      When("a structured record request selects the local Gemma provider")
      val success = {
        given ExecutionContext = successcontext
        successrunner.generateRecord(AiRecordRequest("structured review", _artscene_record_schema))
      }

      Then("the actual Gemma binding produces a normalized schema-valid record")
      success.toOption.get.record.getAny("exhibitions") should not be empty
      success.toOption.get.metadata(AiExecutionFacts.PROVIDER) shouldBe "gemma"
      success.toOption.get.metadata("gemma.usage.total_tokens") shouldBe "18"

      Given("the same registered binding with an explicit provider failure")
      val failurecontext = _context(new _FakeHttpDriver("private provider body", HttpStatus.BadRequest))
      val failurerunner = _gemma_runner(config, failurecontext)

      When("structured record generation reaches the failing Gemma endpoint")
      val failure = {
        given ExecutionContext = failurecontext
        failurerunner.generateRecord(AiRecordRequest("structured review", _artscene_record_schema))
      }

      Then("the failure is explicit and does not expose the provider body")
      failure shouldBe a[Consequence.Failure[_]]
      failure match
        case Consequence.Failure(conclusion) =>
          conclusion.display should include ("category=invalid_request")
          conclusion.display should not include "private provider body"
        case _ => fail("Gemma provider failure was expected")
    }

    "retain opted-in OpenAI HTTP evidence across the record SPI" in {
      Given("a structured OpenAI review request using a local HTTP fixture and explicitly requesting transport evidence")
      val endpoint = URI.create("https://provider.example")
      val credential = "private-fixture-key"
      val schema = Record.dataAuto("required" -> Vector("answer"))
      val settings = Vector(
        Property(ProviderHttpEvidence.captureProperty, "true", None),
        Property("ai.record.retry-limit", "0", None)
      )
      def execute(
        body: String,
        status: HttpStatus = HttpStatus.Ok,
        properties: Vector[Property] = settings,
        headers: Record = Record.dataAuto("X-Request-Id" -> "req_transport_fixture")
      ): Consequence[org.goldenport.cncf.spi.ai.runner.AiRecordResponse] = {
        val driver = new _FakeHttpDriver(body, status, headers)
        given ExecutionContext = _context(driver)
        val config = OpenAiRuntimeConfig(endpoint = endpoint, apiKey = credential, model = "gpt-test")
        val component = new Component() {}
          .withBinding("generate", AiRuntimeGenerateBinding.create(None, Some(config), None, None))
          .withBinding("chat", AiRuntimeChatBinding.create(None, Some(config), None, None))
        val binding = new TextusAiRunnerProvider(component, SpiSelection(
          provider = Some("openai"), mode = Some("remote"), engine = Some("gpt")
        )).provide(SpiContract("ai-runner", classOf[AiRunner]), SpiSelection())
        val runner = binding match {
          case Consequence.Success(value) => value
          case Consequence.Failure(conclusion) => fail(conclusion.display)
        }
        val result = runner.generateRecord(AiRecordRequest("structured review", schema, properties = properties))
        driver.calls shouldBe Vector("POST https://provider.example/v1/chat/completions")
        result
      }
      def reply(text: String): String =
        s" ${Json.obj("choices" -> Json.arr(Json.obj("message" -> Json.obj("content" -> Json.fromString(text))))).noSpaces}\n"

      val bodyKey = "ai.provider.http.body"
      val statusKey = "ai.provider.http.status"
      val idKey = "ai.provider.http.request-id"
      val validBody = reply("""{"answer":"complete"}""")
      When("the record runner receives a well-formed response")
      val result = execute(validBody) match {
        case Consequence.Success(value) => value
        case Consequence.Failure(conclusion) => fail(conclusion.display)
      }
      Then("the transport evidence preserves the safe wire text without adding it to CallTree metadata")
      result.record.getString("answer") shouldBe Some("complete")
      result.metadata(bodyKey) shouldBe validBody
      result.metadata(statusKey) shouldBe "200"
      result.metadata(idKey) shouldBe "req_transport_fixture"
      AiExecutionFacts.calltreeMetadata(result.metadata).values should not contain validBody

      val invalidSchemaBody = reply("""{"other":"received"}""")
      val escapedCredential = "\\" + "u0070" + credential.drop(1)
      val escapedOtherKey = "\\" + "u0073k-0123456789abcdef"
      val untouchedEscape = "\\" + "u0024"
      val escapedError = s""" { "$escapedCredential": ["$escapedCredential", "$escapedOtherKey", "$untouchedEscape"] } """ + "\n"
      val redactedError = s""" { "[REDACTED]": ["[REDACTED]", "[REDACTED]", "$untouchedEscape"] } """ + "\n"
      val incompleteError = "{\"error\":\"" + escapedCredential
      val failures = Vector(
        (s"rejected: $credential", HttpStatus.BadRequest, "rejected: [REDACTED]"),
        (escapedError, HttpStatus.BadRequest, redactedError),
        (incompleteError, HttpStatus.BadRequest, "[REDACTED]"),
        (incompleteError, HttpStatus.Ok, "[REDACTED]"),
        ("not a provider JSON response", HttpStatus.Ok, "not a provider JSON response"),
        (reply("not a model record"), HttpStatus.Ok, reply("not a model record")),
        (invalidSchemaBody, HttpStatus.Ok, invalidSchemaBody)
      )
      failures.foreach { case (body, status, expected) =>
        When("the record runner receives an HTTP error or cannot accept the provider response")
        val failure = execute(body, status)
        Then("the failed result retains available HTTP evidence with credentials redacted")
        failure match
          case Consequence.Failure(conclusion) =>
            val evidence = conclusion.observation.properties
            evidence(bodyKey) shouldBe expected
            evidence(statusKey) shouldBe status.code.toString
            evidence(idKey) shouldBe "req_transport_fixture"
            conclusion.display should not include credential
            conclusion.display should not include escapedCredential
          case _ => fail("Expected a failed structured review")
      }

      execute(validBody, properties = settings.tail).toOption.value.metadata.keySet should not contain bodyKey
      val absentId = execute(validBody, headers = Record.empty).toOption.value
      absentId.metadata.keySet should not contain idKey
    }

    "reject unknown AI tool names before provider execution" in {
      Given("a local provider service and a request with an unknown tool")
      given ExecutionContext = ExecutionContext.create()
      val service = new GemmaOllamaGenerateService(
        GemmaRuntimeConfig(endpoint = URI.create("http://ollama:11434")),
        summon[ExecutionContext]
      )

      When("the generate request is executed")
      val result = service.generate(
        GenerateRequest(
          prompt = "hello",
          properties = Vector(Property("ai.tools", "vendor_special", None))
        )
      )

      Then("the request fails before the provider silently ignores the tool")
      result shouldBe a[Consequence.Failure[_]]
      result match
        case Consequence.Failure(conclusion) =>
          conclusion.display should include ("Unknown AI tools: vendor_special")
        case _ =>
          fail("unknown AI tool request should fail")
    }

    "classify provider HTTP failures without exposing provider error bodies" in {
      Given("provider HTTP failures containing sensitive error details")
      val cases = Vector(
        429 -> ("quota exhausted for account secret-account", "quota_exhausted"),
        429 -> ("too many requests for secret-account", "rate_limited"),
        504 -> ("upstream body must not be published", "timeout"),
        404 -> ("model gemini-private is unavailable", "model_unavailable"),
        503 -> ("provider internal detail", "unavailable")
      )

      When("failure categories are resolved and an HTTP boundary returns a bad request")
      val categoryresults = cases.map { case (status, (body, _)) =>
        HttpSupport.failureCategory(status, body)
      }
      given ExecutionContext = _context(new _FakeHttpDriver("provider body with secret-account", HttpStatus.BadRequest))
      val httpresult = HttpSupport.post(
        URI.create("https://provider.example"),
        "/v1/generate?key=secret-key",
        io.circe.Json.obj(),
        30L
      )

      Then("categories are stable and the HTTP failure excludes the body and credential")
      categoryresults.zip(cases).foreach { case (actual, (_, (_, expected))) =>
        actual shouldBe expected
      }
      httpresult match
        case Consequence.Failure(conclusion) =>
          conclusion.display should include ("category=invalid_request")
          conclusion.display should include ("status=400")
          conclusion.display should not include "secret-account"
          conclusion.display should not include "secret-key"
        case _ => fail("bad request should fail")
    }

    }

    "explicit JSON values and declared arrays" which {
      "preserve clean CBD review arrays through the registered Gemma binding and JSON encoding" in {
        Given("the admitted CBD review schema and a deterministic Gemma response with empty findings and nested arrays")
        val candidate = parse("""{"subjectId":"fixture-subject","subjectRevision":"fixture-revision","checks":[{"checkId":"coverage","status":"covered","paths":["source.scala"],"modelSubjects":[],"limitations":[]}],"findings":[]}""").toOption.get
        val driver = _record_http_driver(candidate)
        given ExecutionContext = _context(driver)
        val runner = _gemma_runner(GemmaRuntimeConfig(endpoint = URI.create("http://ollama:11434")), summon[ExecutionContext])

        When("the actual registered binding normalizes the structured review and its Record is JSON encoded")
        val result = runner.generateRecord(AiRecordRequest("clean scoped review", _cbd_record_schema))
        val record = result.toOption.value.record
        val encoded = parse(RecordEncoder.json(record)).toOption.value

        Then("explicit empty findings, modelSubjects and limitations survive the roundtrip")
        record.getAny("findings") shouldBe Some(Vector.empty)
        val check = record.getAny("checks").value.asInstanceOf[Vector[Record]].head
        check.getAny("modelSubjects") shouldBe Some(Vector.empty)
        check.getAny("limitations") shouldBe Some(Vector.empty)
        encoded shouldBe candidate
        result.toOption.value.metadata(AiExecutionFacts.PROVIDER) shouldBe "gemma"
        driver.calls should have size 1
      }

      Vector(
        "object fields" -> """{"empty":[],"object":{},"nested":{"empty":[],"object":{}},"values":[{},[]]}""",
        "empty root object" -> "{}",
        "empty root array" -> "[]"
      ).foreach { case (label, text) =>
        s"preserve explicit JSON values in $label" in {
          Given(s"a deterministic Gemma response containing $label and no required fields")
          val candidate = parse(text).toOption.get
          val driver = _record_http_driver(candidate)
          given ExecutionContext = _context(driver)
          val runner = _gemma_runner(GemmaRuntimeConfig(endpoint = URI.create("http://ollama:11434")), summon[ExecutionContext])

          When("the registered binding normalizes the JSON and the resulting Record is encoded")
          val result = runner.generateRecord(AiRecordRequest("explicit JSON values", Record.empty))
          val encoded = parse(RecordEncoder.json(result.toOption.value.record)).toOption.value

          Then("all explicit values are retained, with a value envelope for a non-object root")
          encoded shouldBe candidate.asObject.map(_ => candidate).getOrElse(Json.obj("value" -> candidate))
          driver.calls should have size 1
        }
      }

      "omit null object properties at the root and within array items" in {
        val candidate = parse("""{"note":null,"items":[{"note":null},{"note":"keep"}],"empty":[]}""").toOption.value
        val driver = _record_http_driver(candidate)
        given ExecutionContext = _context(driver)
        val runner = _gemma_runner(GemmaRuntimeConfig(endpoint = URI.create("http://ollama:11434")), summon[ExecutionContext])

        val result = runner.generateRecord(AiRecordRequest("null object properties", Record.empty))
        val encoded = RecordEncoder.jsonC(result.toOption.value.record).toOption.value
        parse(encoded).toOption.value shouldBe parse("""{"items":[{},{"note":"keep"}],"empty":[]}""").toOption.value
        driver.calls should have size 1
      }

      Vector(
        ("root null", "null", "at $, found null"),
        ("array null", """{"nested":{"a.b":[{},null,{}]}}""", """at $.nested["a.b"][1], found null""")
      ).foreach { case (label, text, expected) =>
        s"report the position of a $label without a declared element type" in {
          val driver = _record_http_driver(parse(text).toOption.value)
          given ExecutionContext = _context(driver)
          val runner = _gemma_runner(GemmaRuntimeConfig(endpoint = URI.create("http://ollama:11434")), summon[ExecutionContext])

          val result = runner.generateRecord(AiRecordRequest("explicit null", Record.empty))
          result.isSuccess shouldBe false
          result.toString should include (expected)
          driver.calls should have size 1
        }
      }

      "accept an explicitly empty required legacy array" in {
        Given("a legacy schema with required exhibition item fields and a Gemma response containing an empty array")
        val driver = _record_http_driver(Json.obj("exhibitions" -> Json.arr()))
        given ExecutionContext = _context(driver)
        val runner = _gemma_runner(GemmaRuntimeConfig(endpoint = URI.create("http://ollama:11434")), summon[ExecutionContext])

        When("the registered binding normalizes and validates the empty required array")
        val result = runner.generateRecord(AiRecordRequest("empty exhibitions", _artscene_record_schema))

        Then("presence succeeds without requiring an item or fabricating content")
        result.toOption.value.record.getAny("exhibitions") shouldBe Some(Vector.empty)
        driver.calls should have size 1
      }

      Vector("name", "field").foreach { alias =>
        Vector(
          ("absent", "{}", "missing array field: exhibitions"),
          ("null", """{"exhibitions":null}""", "missing array field: exhibitions"),
          ("object", """{"exhibitions":{}}""", "must be an array"),
          ("scalar", """{"exhibitions":"invalid"}""", "must be an array"),
          ("scalar item", """{"exhibitions":[1]}""", "exhibitions[0] must be an object"),
          ("null item", """{"exhibitions":[null]}""", "exhibitions[0] must be an object"),
          ("missing item field", """{"exhibitions":[{}]}""", "exhibitions[0] missing required fields: title"),
          ("null item field", """{"exhibitions":[{"title":null}]}""", "exhibitions[0] missing required fields: title"),
          ("blank item field", """{"exhibitions":[{"title":"  "}]}""", "exhibitions[0] missing required fields: title")
        ).foreach { case (label, text, expected) =>
          s"reject $label in a legacy array declared by $alias without retry" in {
            Given(s"a legacy $alias declaration requiring title on its items and a $label Gemma candidate")
            val schema = Record.dataAuto("arrays" -> Vector(Record.dataAuto(alias -> "exhibitions", "required" -> Vector("title"))))
            val driver = _record_http_driver(parse(text).toOption.get)
            given ExecutionContext = _context(driver)
            val runner = _gemma_runner(GemmaRuntimeConfig(endpoint = URI.create("http://ollama:11434")), summon[ExecutionContext])

            When("the registered binding validates the declared legacy array")
            val result = runner.generateRecord(AiRecordRequest("invalid legacy array", schema))

            Then("the schema mismatch preserves the missing-field diagnostic where applicable and is terminal")
            result shouldBe a[Consequence.Failure[_]]
            result.toString should include (expected)
            driver.calls should have size 1
          }
        }
      }

      Vector(
        ("absent root array", """{"subjectId":"fixture-subject","subjectRevision":"fixture-revision","checks":[]}""", "missing required fields: findings"),
        ("null root array", """{"subjectId":"fixture-subject","subjectRevision":"fixture-revision","checks":[],"findings":null}""", "missing required fields: findings"),
        ("non-array root field", """{"subjectId":"fixture-subject","subjectRevision":"fixture-revision","checks":[],"findings":{}}""", "findings must be an array"),
        ("scalar object item", """{"subjectId":"fixture-subject","subjectRevision":"fixture-revision","checks":[],"findings":[1]}""", "findings[0] must be an object"),
        ("null object item", """{"subjectId":"fixture-subject","subjectRevision":"fixture-revision","checks":[],"findings":[null]}""", "findings[0] must be an object"),
        ("absent nested array", """{"subjectId":"fixture-subject","subjectRevision":"fixture-revision","checks":[{"checkId":"coverage","status":"covered","paths":["source.scala"],"limitations":[]}],"findings":[]}""", "checks[0] missing required fields: modelSubjects"),
        ("null nested array", """{"subjectId":"fixture-subject","subjectRevision":"fixture-revision","checks":[{"checkId":"coverage","status":"covered","paths":["source.scala"],"modelSubjects":null,"limitations":[]}],"findings":[]}""", "checks[0] missing required fields: modelSubjects"),
        ("non-array nested field", """{"subjectId":"fixture-subject","subjectRevision":"fixture-revision","checks":[{"checkId":"coverage","status":"covered","paths":["source.scala"],"modelSubjects":"invalid","limitations":[]}],"findings":[]}""", "checks[0] modelSubjects must be an array"),
        ("blank required scalar", """{"subjectId":"fixture-subject","subjectRevision":"fixture-revision","checks":[{"checkId":"  ","status":"covered","paths":["source.scala"],"modelSubjects":[],"limitations":[]}],"findings":[]}""", "checks[0] missing required fields: checkId")
      ).foreach { case (label, text, expected) =>
        s"reject a CBD-shaped candidate with $label without retry" in {
          Given(s"the admitted CBD review schema and a deterministic Gemma candidate with $label")
          val driver = _record_http_driver(parse(text).toOption.get)
          given ExecutionContext = _context(driver)
          val runner = _gemma_runner(GemmaRuntimeConfig(endpoint = URI.create("http://ollama:11434")), summon[ExecutionContext])

          When("the registered binding validates root and object-item array requirements")
          val result = runner.generateRecord(AiRecordRequest("invalid scoped review", _cbd_record_schema))

          Then("the malformed declared array or required field is rejected without another provider request")
          result shouldBe a[Consequence.Failure[_]]
          result.toString should include (expected)
          driver.calls should have size 1
        }
      }

      Vector(
        ("absent", "{}", true),
        ("empty", """{"notes":[]}""", true),
        ("null", """{"notes":null}""", true),
        ("non-array", """{"notes":"invalid"}""", false)
      ).foreach { case (label, text, accepted) =>
        s"distinguish $label optional standard arrays from required presence" in {
          Given(s"an optional properties-array declaration and a $label Gemma response")
          val schema = Record.dataAuto("properties" -> Record.dataAuto("notes" -> Record.dataAuto("type" -> "array")))
          val driver = _record_http_driver(parse(text).toOption.get)
          given ExecutionContext = _context(driver)
          val runner = _gemma_runner(GemmaRuntimeConfig(endpoint = URI.create("http://ollama:11434")), summon[ExecutionContext])

          When("the registered binding validates the optional declared array")
          val result = runner.generateRecord(AiRecordRequest("optional notes", schema))

          Then("null and absence have the same result, and a scalar fails")
          result.isSuccess shouldBe accepted
          if (accepted) {
            val expected = if (label == "null") Json.obj() else parse(text).toOption.value
            parse(RecordEncoder.json(result.toOption.value.record)).toOption.value shouldBe expected
          } else
            result.toString should include ("notes must be an array")
          driver.calls should have size 1
        }
      }

      Vector(
        ("empty outer", "[]", true),
        ("empty inner", "[[]]", true),
        ("object inner item", "[[{\"name\":\"subject\"}]]", true),
        ("null inner", "[null]", false),
        ("non-array inner", "[{}]", false),
        ("scalar inner item", "[[1]]", false),
        ("missing inner item field", "[[{}]]", false)
      ).foreach { case (label, text, accepted) =>
        s"validate recursive array items for $label arrays" in {
          Given(s"an array whose items are arrays of named objects and a $label Gemma candidate")
          val schema = Record.dataAuto(
            "required" -> Vector("matrix"),
            "properties" -> Record.dataAuto("matrix" -> Record.dataAuto(
              "type" -> "array",
              "items" -> Record.dataAuto(
                "type" -> "array",
                "items" -> Record.dataAuto("type" -> "object", "required" -> Vector("name"))
              )
            ))
          )
          val candidate = Json.obj("matrix" -> parse(text).toOption.get)
          val driver = _record_http_driver(candidate)
          given ExecutionContext = _context(driver)
          val runner = _gemma_runner(GemmaRuntimeConfig(endpoint = URI.create("http://ollama:11434")), summon[ExecutionContext])

          When("the registered binding validates the nested items declarations")
          val result = runner.generateRecord(AiRecordRequest("nested arrays", schema))

          Then("only arrays of arrays with valid object items are accepted, including empty arrays")
          result.isSuccess shouldBe accepted
          if (accepted)
            parse(RecordEncoder.json(result.toOption.value.record)).toOption.value shouldBe candidate
          else
            result.toString should include ("AI record schema mismatch")
          driver.calls should have size 1
        }
      }
    }

    "observability and structured generation" which {
    "record direct SPI generate calls in the CNCF CallTree" in {
      Given("an AI runner invoked directly through the SPI surface")
      given ExecutionContext =
        ExecutionContext.withFrameworkCallTreeEnabled(ExecutionContext.create(), enabled = true)
      val runner = new TextusAiRunnerProvider(_component())
        .provide(
          SpiContract("ai-runner", classOf[AiRunner]),
          SpiSelection(mode = Some("remote"), engine = Some("http"))
        )
        .toOption
        .get

      When("generate is called without a component-local wrapper")
      val generated = runner.generate(
        AiGenerateRequest(
          prompt = "trace this prompt",
          trace = AiRunnerTracePolicy(
            promptConfidentiality = DataConfidentiality.Public,
            responseConfidentiality = DataConfidentiality.Public
          ),
          metadata = Map("operation" -> "direct-generate", "task" -> "calltree-spec")
        )
      )

      Then("only bounded execution facts and payload digests are visible through CallTree metadata")
      generated.toOption.get.model shouldBe Some("remote")
      val calltree = summon[ExecutionContext].observability.callTreeContext.build().value
      val record = ObservabilityEngine.callTreeRecord(calltree)
      val nodes = record.asMap("calltree").asInstanceOf[Seq[Record]]
      val node = nodes.find(_.getString("label").contains("provider:textus-ai-runner:generate")).value
      node.getString("operation") shouldBe Some("generate")
      node.getString("input_digest") shouldBe Some(AiExecutionFacts.digest("trace this prompt"))
      node.getString("output_digest") shouldBe Some(AiExecutionFacts.digest("generated:remote:trace this prompt"))
      node.getString("prompt") shouldBe empty
      node.getString("response") shouldBe empty
      node.getString("task") shouldBe empty
      node.getString("model") shouldBe Some("remote")
    }

    "record structured generation digests instead of raw payloads in the CNCF CallTree" in {
      Given("an AI runner invoked for structured record generation")
      given ExecutionContext =
        ExecutionContext.withFrameworkCallTreeEnabled(ExecutionContext.create(), enabled = true)
      val runner = new TextusAiRunnerProvider(_component())
        .provide(
          SpiContract("ai-runner", classOf[AiRunner]),
          SpiSelection(mode = Some("remote"), engine = Some("http"))
        )
        .toOption
        .get

      When("generateRecord normalizes a provider response")
      val generated = runner.generateRecord(
        AiRecordRequest(
          prompt = "strict-record",
          schema = _artscene_record_schema,
          trace = AiRunnerTracePolicy(
            promptConfidentiality = DataConfidentiality.Public,
            responseConfidentiality = DataConfidentiality.Public
          ),
          metadata = Map("operation" -> "record-fetch", "task" -> "calltree-record-spec")
        )
      )

      Then("the normalized facts and digests are visible without raw payloads")
      generated.toOption.get.record.getAny("exhibitions") should not be empty
      val calltree = summon[ExecutionContext].observability.callTreeContext.build().value
      val record = ObservabilityEngine.callTreeRecord(calltree)
      val nodes = record.asMap("calltree").asInstanceOf[Seq[Record]]
      val node = nodes.find(_.getString("label").contains("provider:textus-ai-runner:generate-record")).value
      node.getString("operation") shouldBe Some("generate-record")
      node.getString("input_digest") shouldBe Some(AiExecutionFacts.digest("strict-record"))
      node.getString("output_digest") should not be empty
      node.getString("prompt") shouldBe empty
      node.getString("response") shouldBe empty
      node.getString("output_chars").value.toInt should be > 0
      node.getString("normalization_mode") shouldBe Some("strict-json")
      node.getString("model") shouldBe Some("remote")
    }

    "publish effective purpose policy facts in response metadata and the CNCF CallTree" in {
      Given("a mapped record purpose with bounded policy and caller-owned contract identities")
      given ExecutionContext =
        ExecutionContext.withFrameworkCallTreeEnabled(ExecutionContext.create(), enabled = true)
      val configuration = ResolvedConfiguration(
        Configuration(Map(
          "textus.ai.profile" -> ConfigurationValue.StringValue("gemini"),
          "textus.ai.execution-classes.standard-work.max-input-tokens" ->
            ConfigurationValue.StringValue("128"),
          "textus.ai.execution-classes.standard-work.max-output-tokens" ->
            ConfigurationValue.StringValue("240"),
          "textus.ai.execution-classes.standard-work.timeout-seconds" ->
            ConfigurationValue.StringValue("90"),
          "textus.ai.execution-classes.standard-work.record-retry-limit" ->
            ConfigurationValue.StringValue("2"),
          "textus.ai.application-purposes.artscene-exhibition-extraction-from-source.output-schema-id" ->
            ConfigurationValue.StringValue("artscene.exhibitions.v1"),
          "textus.ai.application-purposes.artscene-exhibition-extraction-from-source.prompt-contract-id" ->
            ConfigurationValue.StringValue("artscene.exhibition.extract.v1")
        )),
        ConfigurationTrace.empty
      )
      val runner = new TextusAiRunnerProvider(
        _component(),
        SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama")),
        _profiles(configuration, "artscene-exhibition-extraction-from-source" -> "structured-extraction")
      ).provide(
        SpiContract("ai-runner", classOf[AiRunner]),
        SpiSelection()
      ).toOption.get
      val requirement = AiRunnerRequirement(
        purpose = Some("artscene-exhibition-extraction-from-source"),
        purposeRequired = true
      )
      val identities = Vector(
        Property("ai.output-schema-id", "artscene.exhibitions.v1", None),
        Property("ai.prompt-contract-id", "artscene.exhibition.extract.v1", None)
      )

      When("the caller generates a matching structured record")
      val generated = runner.generateRecord(
        AiRecordRequest("strict-record", _artscene_record_schema, requirement = requirement, properties = identities)
      ).toOption.get

      Then("safe effective policy values are attributable without prompt or schema content")
      generated.metadata(AiExecutionFacts.POLICY_MAX_OUTPUT_TOKENS) shouldBe "240"
      generated.metadata(AiExecutionFacts.POLICY_MAX_INPUT_TOKENS) shouldBe "128"
      generated.metadata(AiExecutionFacts.POLICY_INPUT_BUDGET_BASIS) shouldBe AiInputTokenEstimator.basis
      generated.metadata(AiExecutionFacts.INPUT_TOKENS_SOURCE) shouldBe "reported"
      generated.metadata(AiExecutionFacts.POLICY_TIMEOUT_SECONDS) shouldBe "90"
      generated.metadata(AiExecutionFacts.POLICY_RECORD_RETRY_LIMIT) shouldBe "2"
      generated.metadata(AiExecutionFacts.POLICY_OUTPUT_SCHEMA_ID) shouldBe "artscene.exhibitions.v1"
      generated.metadata(AiExecutionFacts.POLICY_PROMPT_CONTRACT_ID) shouldBe "artscene.exhibition.extract.v1"
      val calltree = summon[ExecutionContext].observability.callTreeContext.build().value
      val record = ObservabilityEngine.callTreeRecord(calltree)
      val nodes = record.asMap("calltree").asInstanceOf[Seq[Record]]
      val node = nodes.find(_.getString("label").contains("provider:textus-ai-runner:generate-record")).value
      node.getString(AiExecutionFacts.POLICY_MAX_OUTPUT_TOKENS) shouldBe Some("240")
      node.getString(AiExecutionFacts.POLICY_MAX_INPUT_TOKENS) shouldBe Some("128")
      node.getString(AiExecutionFacts.POLICY_INPUT_BUDGET_BASIS) shouldBe Some(AiInputTokenEstimator.basis)
      node.getString(AiExecutionFacts.POLICY_TIMEOUT_SECONDS) shouldBe Some("90")
      node.getString(AiExecutionFacts.POLICY_RECORD_RETRY_LIMIT) shouldBe Some("2")
      node.getString(AiExecutionFacts.POLICY_OUTPUT_SCHEMA_ID) shouldBe Some("artscene.exhibitions.v1")
      node.getString(AiExecutionFacts.POLICY_PROMPT_CONTRACT_ID) shouldBe Some("artscene.exhibition.extract.v1")
      node.getString(AiExecutionFacts.POLICY_APPLICATION_PURPOSE) shouldBe
        Some("artscene-exhibition-extraction-from-source")
      node.getString(AiExecutionFacts.POLICY_EFFECTIVE_STANDARD_PURPOSE) shouldBe
        Some("structured-extraction")
      node.getString(s"response_metadata.${AiExecutionFacts.INPUT_TOKENS_SOURCE}") shouldBe Some("reported")
      node.getString("prompt") shouldBe empty
      node.getString("response") shouldBe empty
    }

    "record structured generation failure facts without raw payloads" in {
      Given("an AI runner whose structured response does not satisfy the schema")
      given ExecutionContext =
        ExecutionContext.withFrameworkCallTreeEnabled(ExecutionContext.create(), enabled = true)
      val runner = new TextusAiRunnerProvider(_component())
        .provide(
          SpiContract("ai-runner", classOf[AiRunner]),
          SpiSelection(mode = Some("remote"), engine = Some("http"))
        )
        .toOption
        .get

      When("generateRecord rejects the provider response")
      val generated = runner.generateRecord(
        AiRecordRequest(
          prompt = "missing-record-field",
          schema = _artscene_record_schema,
          trace = AiRunnerTracePolicy(
            promptConfidentiality = DataConfidentiality.Public,
            responseConfidentiality = DataConfidentiality.Public
          ),
          metadata = Map("operation" -> "record-fetch", "task" -> "calltree-record-failure-spec")
        )
      )

      Then("the failure retains only bounded facts and no error body or raw response")
      generated shouldBe a[Consequence.Failure[_]]
      val calltree = summon[ExecutionContext].observability.callTreeContext.build().value
      val record = ObservabilityEngine.callTreeRecord(calltree)
      val nodes = record.asMap("calltree").asInstanceOf[Seq[Record]]
      val node = nodes.find(_.getString("label").contains("provider:textus-ai-runner:generate-record")).value
      node.getString("outcome") shouldBe Some("failure")
      node.getString("error") shouldBe empty
      node.getString("prompt") shouldBe empty
      node.getString("response") shouldBe empty
      node.getString("input_digest") shouldBe Some(AiExecutionFacts.digest("missing-record-field"))
      node.getString("output_digest") should not be empty
      node.getString("output_chars").value.toInt should be > 0
      node.getString("model") shouldBe Some("remote")
    }

    "normalize structured record generation responses through the AI runner operation" in {
      Given("an AI runner backed by the existing generate service")
      given ExecutionContext = ExecutionContext.create()
      val runner = new TextusAiRunnerProvider(_component())
        .provide(
          SpiContract("ai-runner", classOf[AiRunner]),
          SpiSelection(mode = Some("remote"), engine = Some("http"))
        )
        .toOption
        .get

      When("strict JSON is requested as a structured record")
      val result = runner.generateRecord(
        AiRecordRequest(
          prompt = "strict-record",
          schema = _artscene_record_schema,
          requirement = AiRunnerRequirement(purpose = Some("artscene-exhibition-fetch"))
        )
      )

      Then("the JSON is returned as a CNCF Record")
      val response = result.toOption.get
      response.record.getAny("exhibitions") should not be empty
      response.model shouldBe Some("remote")
      response.metadata(AiExecutionFacts.NORMALIZATION_MODE) shouldBe "strict-json"
      response.metadata should not contain "normalization_mode"
    }

    "accept fenced and embedded JSON for structured record generation" in {
      Given("an AI runner backed by provider output variants")
      given ExecutionContext = ExecutionContext.create()
      val runner = new TextusAiRunnerProvider(_component())
        .provide(
          SpiContract("ai-runner", classOf[AiRunner]),
          SpiSelection(mode = Some("remote"), engine = Some("http"))
        )
        .toOption
        .get

      When("providers wrap JSON in markdown or prose")
      val fenced = runner.generateRecord(AiRecordRequest("fenced-record", _artscene_record_schema))
      val embedded = runner.generateRecord(AiRecordRequest("embedded-record", _artscene_record_schema))

      Then("textus-ai normalizes both before consumers see the record")
      fenced.toOption.get.metadata(AiExecutionFacts.NORMALIZATION_MODE) shouldBe "fenced-json"
      embedded.toOption.get.metadata(AiExecutionFacts.NORMALIZATION_MODE) shouldBe "embedded-json"
      fenced.toOption.get.metadata should not contain "normalization_mode"
      embedded.toOption.get.metadata should not contain "normalization_mode"
    }

    "reject structured record responses that do not satisfy the schema" in {
      Given("an AI runner that receives incomplete JSON")
      given ExecutionContext = ExecutionContext.create()
      val runner = new TextusAiRunnerProvider(_component())
        .provide(
          SpiContract("ai-runner", classOf[AiRunner]),
          SpiSelection(mode = Some("remote"), engine = Some("http"))
        )
        .toOption
        .get

      When("a required field is missing")
      val result = runner.generateRecord(AiRecordRequest("missing-record-field", _artscene_record_schema))

      Then("the operation fails deterministically")
      result shouldBe a[Consequence.Failure[_]]
      result match
        case Consequence.Failure(conclusion) =>
          conclusion.display should include ("AI record schema mismatch")
        case _ =>
          fail("schema mismatch should fail")
    }

    "retry structured record generation once for empty provider output" in {
      Given("an AI runner whose first provider response is blank")
      given ExecutionContext = ExecutionContext.create()
      val prompt = "empty-then-strict-record"
      _GenerateServiceState.reset(prompt)
      val runner = new TextusAiRunnerProvider(_component())
        .provide(
          SpiContract("ai-runner", classOf[AiRunner]),
          SpiSelection(mode = Some("remote"), engine = Some("http"))
        )
        .toOption
        .get

      When("the retry returns a valid structured record")
      val result = runner.generateRecord(AiRecordRequest(prompt, _artscene_record_schema))

      Then("the retry result is normalized")
      result.toOption.get.record.getAny("exhibitions") should not be empty
      _GenerateServiceState.count(prompt) shouldBe 2
    }

    "not retry structured record generation for schema mismatches" in {
      Given("an AI runner that receives schema-invalid JSON")
      given ExecutionContext = ExecutionContext.create()
      val prompt = "missing-record-field-no-retry"
      _GenerateServiceState.reset(prompt)
      val runner = new TextusAiRunnerProvider(_component())
        .provide(
          SpiContract("ai-runner", classOf[AiRunner]),
          SpiSelection(mode = Some("remote"), engine = Some("http"))
        )
        .toOption
        .get

      When("the response parses but does not satisfy the requested schema")
      val result = runner.generateRecord(AiRecordRequest(prompt, _artscene_record_schema))

      Then("the schema failure is returned without another provider call")
      result shouldBe a[Consequence.Failure[_]]
      _GenerateServiceState.count(prompt) shouldBe 1
    }

    "allow structured record retry to be disabled per request" in {
      Given("an AI runner whose first provider response is blank")
      given ExecutionContext = ExecutionContext.create()
      val prompt = "empty-then-strict-record"
      _GenerateServiceState.reset(prompt)
      val runner = new TextusAiRunnerProvider(_component())
        .provide(
          SpiContract("ai-runner", classOf[AiRunner]),
          SpiSelection(mode = Some("remote"), engine = Some("http"))
        )
        .toOption
        .get

      When("the request disables structured generation retry")
      val result = runner.generateRecord(
        AiRecordRequest(
          prompt,
          _artscene_record_schema,
          properties = Vector(Property("ai.record.retry-limit", "0", None))
        )
      )

      Then("the empty response is reported without a second provider call")
      result shouldBe a[Consequence.Failure[_]]
      _GenerateServiceState.count(prompt) shouldBe 1
    }

    }

    "component assembly and configuration" which {
    "register an AI runner provider on standalone component creation" in {
      Given("a standalone Textus AI component")
      given ExecutionContext = ExecutionContext.create()
      val component = ComponentFactory.createStandalone()

      When("the component port is inspected")
      val provider = component.port.get[TextusAiRunnerProvider]

      Then("the CNCF AI runner SPI provider is published")
      provider should not be empty
      provider.value.supports(
        SpiContract("ai-runner", classOf[AiRunner]),
        SpiSelection()
      ) shouldBe true
      provider.value.provide(
        SpiContract("ai-runner", classOf[AiRunner]),
        SpiSelection()
      ).toOption should not be empty
      component.port.get[AiRunner] shouldBe empty
    }

    "read OpenAI credentials from CNCF configuration while provider selection stays separate" in {
      Given("a merged configuration with personal OpenAI secrets and project AI selection")
      val configuration = ResolvedConfiguration(
        Configuration(Map(
          "textus.ai.openai.api-key" -> ConfigurationValue.StringValue("test-openai-key"),
          "textus.ai.openai.model" -> ConfigurationValue.StringValue("gpt-test"),
          "textus.ai.openai.timeout-seconds" -> ConfigurationValue.StringValue("180"),
          "textus.ai.provider" -> ConfigurationValue.StringValue("openai"),
          "textus.ai.mode" -> ConfigurationValue.StringValue("remote"),
          "textus.ai.engine" -> ConfigurationValue.StringValue("gpt")
        )),
        ConfigurationTrace.empty
      )

      When("the OpenAI runtime config is created")
      val config = OpenAiConfig.fromConfiguration(configuration)

      Then("only the OpenAI runtime keys are used for credentials and model settings")
      config.map(_.apiKey) shouldBe Some("test-openai-key")
      config.map(_.model) shouldBe Some("gpt-test")
      config.map(_.timeoutSeconds) shouldBe Some(180L)
    }

    "default commercial provider timeouts from CNCF configuration only" in {
      Given("OpenAI and Google configurations without timeout settings")
      val openaiconfiguration = ResolvedConfiguration(
        Configuration(Map(
          "textus.ai.openai.api-key" -> ConfigurationValue.StringValue("test-openai-key"),
          "textus.ai.openai.model" -> ConfigurationValue.StringValue("gpt-test")
        )),
        ConfigurationTrace.empty
      )
      val googleconfiguration = ResolvedConfiguration(
        Configuration(Map(
          "textus.ai.google.api-key" -> ConfigurationValue.StringValue("test-google-key"),
          "textus.ai.google.model" -> ConfigurationValue.StringValue("gemini-test")
        )),
        ConfigurationTrace.empty
      )

      When("the commercial runtime configurations are resolved")
      val openai = OpenAiConfig.fromConfiguration(openaiconfiguration)
      val google = GoogleConfig.fromConfiguration(googleconfiguration)

      Then("both use the code-owned timeout default without ambient input")
      openai.map(_.timeoutSeconds) shouldBe Some(30L)
      google.map(_.timeoutSeconds) shouldBe Some(30L)
    }

    "read direct Anthropic API configuration with its model fallback" in {
      Given("merged configuration for the direct Anthropic Messages API")
      val configuration = ResolvedConfiguration(
        Configuration(Map(
          "textus.ai.anthropic.api-key" -> ConfigurationValue.StringValue("test-anthropic-key"),
          "textus.ai.anthropic.timeout-seconds" -> ConfigurationValue.StringValue("45")
        )),
        ConfigurationTrace.empty
      )

      When("the direct API configuration is resolved")
      val config = AnthropicConfig.fromConfiguration(configuration)

      Then("it remains a remote Claude API runtime")
      config.map(_.provider) shouldBe Some("anthropic")
      config.map(_.engine) shouldBe Some("claude")
      config.map(_.model) shouldBe Some(AnthropicConfig.defaultModel)
      config.map(_.timeoutSeconds) shouldBe Some(45L)
    }

    "read Gemma/Ollama endpoint and local runtime selection from CNCF configuration" in {
      Given("a merged configuration with a project-local Gemma runtime profile")
      val configuration = ResolvedConfiguration(
        Configuration(Map(
          "textus.ai.gemma.endpoint" -> ConfigurationValue.StringValue("http://127.0.0.1:11434"),
          "textus.ai.gemma.runtime" -> ConfigurationValue.StringValue("native"),
          "textus.ai.gemma.fallback-endpoint" -> ConfigurationValue.StringValue("http://localhost:11435"),
          "textus.ai.gemma.provider" -> ConfigurationValue.StringValue("gemma"),
          "textus.ai.gemma.mode" -> ConfigurationValue.StringValue("local"),
          "textus.ai.gemma.engine" -> ConfigurationValue.StringValue("ollama"),
          "textus.ai.gemma.model" -> ConfigurationValue.StringValue("gemma3:4b"),
          "textus.ai.gemma.timeout-seconds" -> ConfigurationValue.StringValue("45"),
          "textus.ai.gemma.max-concurrency" -> ConfigurationValue.StringValue("3")
        )),
        ConfigurationTrace.empty
      )

      When("the Gemma runtime config is created")
      val config = GemmaConfig.fromConfiguration(configuration)

      Then("only Gemma runtime settings are selected without environment access")
      config.map(_.endpoint.toString) shouldBe Some("http://127.0.0.1:11434")
      config.flatMap(_.fallbackEndpoint.map(_.toString)) shouldBe Some("http://localhost:11435")
      config.map(_.model) shouldBe Some("gemma3:4b")
      config.map(_.timeoutSeconds) shouldBe Some(45L)
      config.map(_.maxConcurrency) shouldBe Some(3)
    }

    "redact provider secrets from HTTP error diagnostics" in {
      Given("a Google API failure message containing query credentials")
      val message =
        "HTTP 429 for https://generativelanguage.googleapis.com/v1beta/models/gemini:generateContent?key=secret-key&other=value: quota"

      When("the diagnostic text is redacted")
      val redacted = HttpSupport.redactSensitive(message)

      Then("the API key is not exposed")
      redacted should include ("key=<redacted>")
      redacted should include ("other=value")
      redacted should not include ("secret-key")
    }
    }
  }

  private def _profiles(
    configuration: ResolvedConfiguration,
    purposes: (String, String)*
  ): AiProfileConfig =
    AiProfileConfig.fromConfiguration(
      Some(configuration),
      AiApplicationPurposeCatalog.fromRegistrations(Vector(
        AiRunnerApplicationPurposeRegistration(purposes.map { case (name, standardpurpose) =>
          AiRunnerApplicationPurpose(name, standardpurpose)
        }.toVector)
      ))
    )

  private def _component(): Component =
    new Component() {}
      .withBinding("generate", _generate_binding())
      .withBinding("chat", _chat_binding())

  private def _gemma_runner(
    config: GemmaRuntimeConfig,
    context: ExecutionContext
  ): AiRunner = {
    val component = new Component() {}
      .withBinding("generate", AiRuntimeGenerateBinding.create(Some(config), None, None, None))
      .withBinding("chat", AiRuntimeChatBinding.create(Some(config), None, None, None))
    val provider = new TextusAiRunnerProvider(
      component,
      SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama"))
    )
    given ExecutionContext = context
    provider.provide(
      SpiContract("ai-runner", classOf[AiRunner]),
      SpiSelection(provider = Some("gemma"), mode = Some("local"), engine = Some("ollama"))
    ).toOption.get
  }

  private def _artscene_record_schema: Record =
    Record.dataAuto(
      "required" -> Vector("exhibitions"),
      "arrays" -> Vector(Record.dataAuto(
        "name" -> "exhibitions",
        "required" -> Vector("title", "period_start", "period_end", "confidence")
      ))
    )

  private def _record_http_driver(candidate: Json): _FakeHttpDriver =
    new _FakeHttpDriver(Json.obj(
      "response" -> Json.fromString(candidate.noSpaces),
      "done_reason" -> Json.fromString("stop")
    ).noSpaces)

  private def _cbd_record_schema: Record = {
    val string = Record.dataAuto("type" -> "string")
    val strings = Record.dataAuto("type" -> "array", "items" -> string)
    Record.dataAuto(
      "type" -> "object",
      "required" -> Vector("subjectId", "subjectRevision", "checks", "findings"),
      "properties" -> Record.dataAuto(
        "subjectId" -> string,
        "subjectRevision" -> string,
        "checks" -> Record.dataAuto(
          "type" -> "array",
          "items" -> Record.dataAuto(
            "type" -> "object",
            "required" -> Vector("checkId", "status", "paths", "modelSubjects", "limitations"),
            "properties" -> Record.dataAuto(
              "checkId" -> string,
              "status" -> Record.dataAuto("type" -> "string", "enum" -> Vector("covered", "failed", "unsupported")),
              "paths" -> strings,
              "modelSubjects" -> strings,
              "limitations" -> strings
            )
          )
        ),
        "findings" -> Record.dataAuto(
          "type" -> "array",
          "items" -> Record.dataAuto(
            "type" -> "object",
            "required" -> Vector("identity", "checkId", "severity", "message"),
            "properties" -> Record.dataAuto(
              "identity" -> string,
              "checkId" -> string,
              "severity" -> Record.dataAuto("type" -> "string", "enum" -> Vector("blocker", "development-candidate", "hygiene")),
              "path" -> string,
              "modelSubject" -> string,
              "message" -> string
            )
          )
        )
      )
    )
  }

  private def _generate_binding(): Component.Binding[GenerateRequirement, GenerateService] =
    Component.Binding(
      Port(
        api = new GeneratePortApi {},
        spi = Vector(
          _GenerateExtension("local", "local", "ollama"),
          _GenerateExtension("remote", "remote", "http"),
          _GenerateExtension("google", "remote", "gemini", provider = "google"),
          _GenerateExtension("openai", "remote", "gpt", provider = "openai")
        ),
        variation = new GenerateVariationPoint {}
      )
    )

  private def _chat_binding(): Component.Binding[GenerateRequirement, ChatService] =
    Component.Binding(
      Port(
        api = new ChatPortApi {},
        spi = Vector(
          _ChatExtension("local", "local", "ollama"),
          _ChatExtension("remote", "remote", "http"),
          _ChatExtension("google", "remote", "gemini", provider = "google"),
          _ChatExtension("openai", "remote", "gpt", provider = "openai")
        ),
        variation = new GenerateVariationPoint {}
      )
    )

  private final case class _GenerateExtension(
    name: String,
    mode: String,
    engine: String,
    provider: String = "gemma"
  ) extends ExtensionPoint[GenerateService] {
    def supports(
      contract: org.goldenport.cncf.component.ServiceContract[GenerateService],
      variation: org.goldenport.cncf.component.VariationSelection
    )(using ExecutionContext): Boolean =
      contract.name == "generate-service" &&
        variation.provider.contains(provider) &&
        variation.mode.contains(mode) &&
        variation.engine.contains(engine)

    def provide(
      contract: org.goldenport.cncf.component.ServiceContract[GenerateService],
      variation: org.goldenport.cncf.component.VariationSelection
    )(using ExecutionContext): Consequence[GenerateService] =
      Consequence.success(_GenerateService(name))
  }

  private final case class _ChatExtension(
    name: String,
    mode: String,
    engine: String,
    provider: String = "gemma"
  ) extends ExtensionPoint[ChatService] {
    def supports(
      contract: org.goldenport.cncf.component.ServiceContract[ChatService],
      variation: org.goldenport.cncf.component.VariationSelection
    )(using ExecutionContext): Boolean =
      contract.name == "chat-service" &&
        variation.provider.contains(provider) &&
        variation.mode.contains(mode) &&
        variation.engine.contains(engine)

    def provide(
      contract: org.goldenport.cncf.component.ServiceContract[ChatService],
      variation: org.goldenport.cncf.component.VariationSelection
    )(using ExecutionContext): Consequence[ChatService] =
      Consequence.success(_ChatService(name))
  }

  private object _GenerateServiceState {
    private var _counts: Map[String, Int] = Map.empty

    def record(prompt: String): Unit =
      _counts = _counts.updated(prompt, count(prompt) + 1)

    def count(prompt: String): Int =
      _counts.getOrElse(prompt, 0)

    def reset(prompt: String): Unit =
      _counts = _counts - prompt
  }

  private object _ChatServiceState {
    private var _counts: Map[String, Int] = Map.empty

    def record(input: String): Unit =
      _counts = _counts.updated(input, count(input) + 1)

    def count(input: String): Int =
      _counts.getOrElse(input, 0)

    def reset(input: String): Unit =
      _counts = _counts - input
  }

  private final case class _GenerateService(
    name: String
  ) extends GenerateService {
    def generate(req: GenerateRequest): Consequence[GenerateResponse] = {
      _GenerateServiceState.record(req.prompt)
      if (req.prompt == "inspect-properties")
        Consequence.success(GenerateResponse(s"timeout:${_property(req, "ai.timeout-seconds").getOrElse("none")}", Some(name)))
      else if (req.prompt == "inspect-profile-policy")
        Consequence.success(GenerateResponse(
          s"max:${req.maxTokens.map(_.toString).getOrElse("none")};timeout:${_property(req, "ai.timeout-seconds").getOrElse("none")}",
          Some(name)
        ))
      else if (req.prompt == "inspect-ai-selection")
        Consequence.success(GenerateResponse(
          s"purpose:${_property(req, "ai.purpose").getOrElse("none")};model:${_property(req, "ai.model").getOrElse("none")}",
          Some(name)
        ))
      else if (req.prompt == "inspect-ai-tools")
        Consequence.success(GenerateResponse(
          s"tools:${_property(req, "ai.tools").getOrElse("none")}",
          Some(name)
        ))
      else if (req.prompt == "strict-record")
        Consequence.success(GenerateResponse(_record_json("Strict Record Exhibition"), Some(name), _provider_metadata(name)))
      else if (req.prompt == "execution-facts")
        Consequence.success(GenerateResponse(s"generated:$name:${req.prompt}", Some(name), _provider_metadata(name)))
      else if (req.prompt == "all-providers-unavailable")
        Consequence.serviceUnavailable("fixture provider unavailable")
      else if (req.prompt == "gemma-unavailable" && name == "local")
        Consequence.serviceUnavailable("fixture Gemma unavailable")
      else if (req.prompt == "strategy-input-denied" && name == "local")
        Consequence.operationIllegal("fixture-input", "fixture input denied")
      else if (req.prompt == "fenced-record")
        Consequence.success(GenerateResponse(s"```json\n${_record_json("Fenced Record Exhibition")}\n```", Some(name)))
      else if (req.prompt == "embedded-record")
        Consequence.success(GenerateResponse(s"Here is the structured result:\n${_record_json("Embedded Record Exhibition")}\nUse it as JSON.", Some(name)))
      else if (req.prompt == "empty-then-strict-record" && _GenerateServiceState.count(req.prompt) == 1)
        Consequence.success(GenerateResponse("  ", Some(name)))
      else if (req.prompt == "empty-then-strict-record")
        Consequence.success(GenerateResponse(_record_json("Retried Record Exhibition"), Some(name)))
      else if (req.prompt == "empty-twice-then-strict-record" && _GenerateServiceState.count(req.prompt) <= 2)
        Consequence.success(GenerateResponse("  ", Some(name)))
      else if (req.prompt == "empty-twice-then-strict-record")
        Consequence.success(GenerateResponse(_record_json("Retried Twice Record Exhibition"), Some(name)))
      else if (req.prompt == "scenario-repair-once")
        Consequence.success(GenerateResponse(
          """title: Incomplete scenario
            |language: en
            |stops:
            |  - id: start
            |    name: Start
            |    type: station
            |""".stripMargin,
          Some(name)
        ))
      else if (req.prompt.startsWith("Repair the candidate") && req.prompt.contains("scenario-repair-once"))
        Consequence.success(GenerateResponse(
          """title: Repaired scenario
            |language: en
            |stops:
            |  - id: start
            |    name: Start
            |    type: station
            |  - id: goal
            |    name: Goal
            |    type: station
            |route_intent:
            |  - from: start
            |    to: goal
            |    mode: walk
            |""".stripMargin,
          Some(name)
        ))
      else if (req.prompt == "missing-record-field" || req.prompt == "missing-record-field-no-retry")
        Consequence.success(GenerateResponse("""{"exhibitions":[{"title":"Missing Date","confidence":51}]}""", Some(name)))
      else
        Consequence.success(GenerateResponse(s"generated:$name:${req.prompt}", Some(name)))
    }

    private def _record_json(
      title: String
    ): String =
      s"""{"exhibitions":[{"title":"$title","period_start":"2026-07-01","period_end":"2026-07-31","confidence":77}]}"""

    private def _property(
      req: GenerateRequest,
      name: String
    ): Option[String] =
      req.properties.find(_.name == name).map(x => String.valueOf(x.value))

    private def _provider_metadata(name: String): Map[String, String] =
      Map(
        s"$name.response_id" -> s"response-$name",
        s"$name.finish_reason" -> "stop",
        s"$name.usage.input_tokens" -> "13",
        s"$name.usage.output_tokens" -> "8",
        s"$name.usage.total_tokens" -> "21"
      )
  }

  private final case class _ChatService(
    name: String
  ) extends ChatService {
    def chat(req: ChatRequest): Consequence[ChatResponse] = {
      val last =
        req.messages.reverse.find(_.role == MessageRole.User).map(_.content).getOrElse("hello")
      _ChatServiceState.record(last)
      Consequence.success(
        ChatResponse(
          Message(MessageRole.Assistant, s"chat:$name:$last"),
          Some(name),
          _provider_metadata(name)
        )
      )
    }

    private def _provider_metadata(name: String): Map[String, String] =
      Map(
        s"$name.response_id" -> s"response-$name",
        s"$name.finish_reason" -> "stop",
        s"$name.usage.input_tokens" -> "13",
        s"$name.usage.output_tokens" -> "8",
        s"$name.usage.total_tokens" -> "21"
      )
  }

  private final class _FakeHttpDriver(
    response: String,
    status: HttpStatus = HttpStatus.Ok,
    responseHeaders: Record = Record.empty
  ) extends HttpDriver {
    var calls: Vector[String] = Vector.empty
    var body: Option[String] = None
    var headers: Map[String, String] = Map.empty
    private var _last_properties: Vector[Property] = Vector.empty

    def lastProperties: Vector[Property] = _last_properties

    override def get(
      path: String,
      headers: Map[String, String],
      properties: Vector[Property] = Vector.empty
    ): HttpResponse =
      _http_response(response, status).withHeader(responseHeaders)

    override def post(
      path: String,
      body: Option[String],
      headers: Map[String, String],
      properties: Vector[Property] = Vector.empty
    ): HttpResponse = {
      calls = calls :+ s"POST $path"
      this.body = body
      this.headers = headers
      _last_properties = properties
      _http_response(response, status).withHeader(responseHeaders)
    }

    override def put(
      path: String,
      body: Option[String],
      headers: Map[String, String],
      properties: Vector[Property] = Vector.empty
    ): HttpResponse =
      _http_response(response, status)
  }

  private def _http_response(body: String, status: HttpStatus = HttpStatus.Ok): HttpResponse =
    HttpResponse.Text(
      status,
      ContentType(MimeType("application/json"), Some(StandardCharsets.UTF_8)),
      Bag.text(body, StandardCharsets.UTF_8)
    )


  private def _context(driver: _FakeHttpDriver): ExecutionContext = {
    val base = ExecutionContext.create()
    var runtime: RuntimeContext = null
    lazy val context: ExecutionContext = ExecutionContext.withRuntimeContext(base, runtime)
    lazy val uow = new UnitOfWork(context)
    runtime = new RuntimeContext(
      core = RuntimeContext.core(
        name = "textus-ai-runtime-spec",
        parent = None,
        observabilitycontext = base.observability,
        httpdriveroption = Some(driver)
      ),
      unitofworksupplier = () => uow,
      unitofworkinterpreterfn = new (UnitOfWorkOp ~> Consequence) {
        def apply[A](fa: UnitOfWorkOp[A]): Consequence[A] = fa match {
          // These specs exercise provider requests at the UoW boundary.
          // Only their recording transport handles the HTTP operation.
          case UnitOfWorkOp.HttpPost(path, body, headers, properties) =>
            Consequence(driver.post(path, body, headers, properties))
          case operation => new UnitOfWorkInterpreter(uow).interpret(operation)
        }
      },
      commitaction = _ => (),
      abortaction = _ => (),
      disposeaction = _ => (),
      token = "textus-ai-runtime-spec"
    )
    context
  }
}
