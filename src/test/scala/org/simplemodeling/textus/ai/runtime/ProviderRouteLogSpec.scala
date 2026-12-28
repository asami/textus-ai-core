package org.simplemodeling.textus.ai.runtime

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import io.circe.parser.parse
import org.goldenport.Consequence
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.spi.ai.runner.AiRecordRequest
import org.goldenport.protocol.Property
import org.goldenport.record.Record
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import scala.jdk.CollectionConverters.*

/*
 * @since   Dec.  4, 2026
 * @version Dec.  6, 2026
 */
final class ProviderRouteLogSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  "Provider route logging" should {
    "keep parent and dependency worktree records separate and retain only selected evidence" in {
      Given("a runtime started in a parent checkout and an admitted dependency worktree in the same JVM")
      given ExecutionContext = ExecutionContext.create()
      val root = Files.createTempDirectory("provider-route-workspaces")
      try {
        val parent = Files.createDirectory(root.resolve("parent"))
        val git = Files.createDirectory(parent.resolve(".git"))
        val dependency = Files.createDirectories(parent.resolve("target/worktrees/dependency"))
        val admin = Files.createDirectories(git.resolve("worktrees/dependency"))
        Files.writeString(dependency.resolve(".git"), s"gitdir: $admin\n")
        val directory = dependency.resolve("target")
        val homelogs = Files.createDirectories(root.resolve("home/.textus/logs"))
        val historical = homelogs.resolve("provider-routing.jsonl")
        Files.writeString(historical, "historical\n")

        val binding = new AiBoundedRecordBinding {
          val limits = AiBoundedRecordLimits(5000, 0, 1024)
          override private[ai] def genericRoutes =
            Some(Vector(AiGenericRoute(AiGenericRouteKind.LocalOllama, this, "ollama", 1000)))
          def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
              : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
            val candidate = AiTaskCandidate("ollama", "fixture-model", Set("structured-record"), Set.empty,
              Some(1), 1, request, Some(0))
            val invoker = new AiTaskInvoker {
              def preflight(request: AiTaskRequest, candidate: AiTaskCandidate): Either[String, AiTaskInvocationCapability] =
                Left("fixture-private-preflight")
              def invoke(request: AiTaskRequest, candidate: AiTaskCandidate): AiTaskDispatch =
                fail("A declined fake provider cannot be sent a request")
            }
            Consequence.success(Vector(candidate) -> invoker)
          }
        }
        val provider = new TextusAiRunnerProvider(new org.goldenport.cncf.component.Component() {}) {
          override private[runtime] def genericBinding: Option[AiBoundedRecordBinding] = Some(binding)
        }
        val runner = new TextusAiRunner(provider, org.goldenport.cncf.spi.SpiSelection())
        val schema = Record.dataAuto("type" -> "object")
        val supplier = new java.util.function.Supplier[Consequence[String]] {
          def get(): Consequence[String] = Consequence.success("fixture-private-prompt")
        }
        def _request_(id: String, target: Vector[Property]): AiRecordRequest =
          AiRecordRequest("", schema, properties = Vector(Property("textus-ai.generic-dispatch.encoder", supplier, None)) ++ target,
            metadata = Map("ai.task.contract" -> "textus-ai.generic-dispatch.v1",
              "ai.task.generic" -> s"""{"id":"$id","workIdentity":"work","resultIdentity":"result","contextAccess":"supplied-content","reasoning":"low",
                "requiredCapabilities":["structured-record"],"requiredTools":[],"maxLatencyMillis":5000,"budgetMicrounits":0,
                "maxOutputCharacters":1024,"maxInputBytes":100,"callerEligible":true}"""))

        When("the parent uses its working directory and the dependency supplies its own per-call target")
        val parenttarget = ProviderRouteLog._select(Vector.empty, Some(homelogs.toString), Some(parent.toString))
        AiGenericRecordProtocol.runC(_request_("parent-request", Vector.empty), Some(binding),
          (_, _, _, _, _) => fail("The fixture uses the direct generic route"), parenttarget.sink).isSuccess shouldBe true
        val supplied = Property(ProviderRouteLog._directory_property, directory, None)
        runner.generateRecord(_request_("dependency-request", Vector(supplied))).isSuccess shouldBe true
        val unresolved = ProviderRouteLog._select(Vector.empty, Some(homelogs.toString), Some(root.toString))
        unresolved.sink.record("unresolved-request", "work", AiGenericRouteKind.LocalOllama, ProviderRouteEvent.Candidate)
        ProviderRouteLog.awaitWrites(5000) shouldBe true

        Then("each checkout has its own correlated log, and the legacy Home log is unchanged")
        val parentrows = Files.readAllLines(parent.resolve("target/provider-routing.jsonl")).asScala.toVector
        val dependencyrows = Files.readAllLines(directory.resolve("provider-routing.jsonl")).asScala.toVector
        def _ids_(rows: Vector[String]) = rows.map(row => parse(row).toOption.get.hcursor.get[String]("request_id").toOption.get).distinct
        _ids_(parentrows) shouldBe Vector("parent-request")
        _ids_(dependencyrows) shouldBe Vector("dependency-request")
        Files.readString(historical) shouldBe "historical\n"
        dependencyrows.mkString should not include "fixture-private-"

        When("the diagnosed return is retained under a dated backup target")
        val selected = dependencyrows.filter(row => parse(row).toOption.get.hcursor.get[String]("event").contains("return"))
        val archive = Files.createDirectories(root.resolve("home/backup/work.d/2026/12/16/textus-ai-core/dependency"))
          .resolve("provider-routing.jsonl")
        Files.write(archive, selected.asJava, StandardCharsets.UTF_8)
        Then("the selected return can be read and joined without copying the entire route log")
        Files.readAllLines(archive).asScala.toVector shouldBe selected
        selected should have size 1
        val retained = parse(selected.head).toOption.get.hcursor
        retained.get[String]("attempt_id").toOption shouldBe
          Some(ProviderRouteLog.attemptId("dependency-request", "work", AiGenericRouteKind.LocalOllama))
      } finally {
        scala.util.Using.resource(Files.walk(root)) { tree =>
          tree.iterator().asScala.toVector.reverse.foreach(Files.deleteIfExists)
        }
      }
    }

    "observe an attributed return without replacing timeout evidence" in {
      Given("a deadline whose accepted dispatch has only an unknown receipt")
      val deadline = AiTaskDeadline.after(System.nanoTime(), 5000)
      val initial = AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown)
      val observed = AiTaskReceipt(Some("ollama"), Some("model"), None, None, AiTaskUsage.Measured(3, None))
      var events = Vector.empty[ProviderRouteEvent]
      deadline.observeRoute(event => events :+= event)
      deadline.beginDispatch(initial) shouldBe true

      When("the returned receipt is observed only for route diagnostics")
      deadline.observeRouteResponse(observed)
      deadline.observeRouteResponse(observed)

      Then("the original timeout receipt is preserved and the launch is emitted once")
      deadline.closeForReporting() shouldBe Some(initial)
      events shouldBe Vector(ProviderRouteEvent.DispatchAdmitted, ProviderRouteEvent.ResponseObserved)
    }

    "retain a late confirmed response without changing the closed timeout receipt" in {
      Given("a dispatch closed for timeout reporting before a provider response")
      val deadline = AiTaskDeadline.after(System.nanoTime(), 5000)
      val initial = AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown)
      val response = AiTaskReceipt(Some("ollama"), Some("model"), None, None, AiTaskUsage.Measured(3, None))
      var events = Vector.empty[ProviderRouteEvent]
      deadline.observeRoute(event => events :+= event)
      deadline.beginDispatch(initial) shouldBe true
      deadline.closeForReporting() shouldBe Some(initial)

      When("the transport later observes an attributable response")
      deadline.observeReceipt(response)
      deadline.observeReceipt(response)

      Then("the diagnostic records one launch without changing retained timeout evidence")
      deadline.observedReceipt shouldBe Some(initial)
      events shouldBe Vector(ProviderRouteEvent.DispatchAdmitted, ProviderRouteEvent.ResponseObserved)
    }

    "record one late output verdict with elapsed time and the route limit" in {
      Given("a previously admitted local request and a closed deadline")
      val directory = Files.createTempDirectory(Path.of("target").toAbsolutePath, "late-route-")
      val path = directory.resolve("provider-routing.jsonl")
      try {
        val sink = ProviderRouteLog.file(path)
        var observed = 0L
        val deadline = AiTaskDeadline.after(observed, 10, () => observed)
        val initial = AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown)
        deadline.observeLateOutput((valid, elapsed, limit) =>
          sink.lateOutput("late-request", "late-work", AiGenericRouteKind.LocalOllama, valid, elapsed, limit))
        deadline.beginDispatch(initial) shouldBe true
        deadline.closeForReporting() shouldBe Some(initial)

        When("a structured output is verified at 14 milliseconds")
        observed = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(14)
        deadline.recordLateOutput(true)
        deadline.recordLateOutput(false)

        Then("the log records timing and validity once without replacing the timeout receipt")
        ProviderRouteLog.awaitWrites(5000) shouldBe true
        val rows = Files.readAllLines(path).asScala.toVector.map(line => parse(line).toOption.get.hcursor)
        rows.size shouldBe 1
        rows.head.get[String]("event").toOption shouldBe Some("late-return")
        rows.head.get[String]("reason").toOption shouldBe Some("structured-output-valid")
        rows.head.get[Long]("elapsed_millis").toOption shouldBe Some(14L)
        rows.head.get[Long]("limit_millis").toOption shouldBe Some(10L)
        deadline.observedReceipt shouldBe Some(initial)
      } finally {
        Files.deleteIfExists(path)
        Files.deleteIfExists(directory)
      }
    }

    "identify ineligible and ambiguous candidates without dispatch" in {
      Given("offline routes with unverified capacity or duplicate provider candidates")
      given ExecutionContext = ExecutionContext.create()
      val events = new java.util.concurrent.ConcurrentLinkedQueue[ProviderRouteEvent]()
      val sink = new ProviderRouteLog.Sink {
        def record(requestId: String, workIdentity: String,
            route: AiGenericRouteKind, event: ProviderRouteEvent): Unit = { events.add(event); () }
      }
      val request = AiGenericTaskRequest("admission-test", "work", "result", AiGenericContextAccess.SuppliedContent,
        "low", "{}", Set("structured-record"), Set.empty, 5000, 0, 1024, 100,
        None, Some("caller"), None, true, Some("review"))
      val encoder = new AiGenericTaskEncoder {
        def encode(request: AiGenericTaskRequest): Consequence[AiTaskPackage] =
          Consequence.success(AiTaskPackage("work", "result", "{}"))
      }
      def _binding_(ambiguous: Boolean): AiBoundedRecordBinding = new AiBoundedRecordBinding {
        val limits = AiBoundedRecordLimits(5000, 0, 1024)
        override private[ai] def genericRoutes = Some(Vector(AiGenericRoute(AiGenericRouteKind.VerifiedDaily, this, "openai", 1000)))
        def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
          val candidate = AiTaskCandidate("openai", "daily", Set("structured-record"), Set.empty,
            Option.when(ambiguous)(1L), 1, request, Some(0))
          val invoker = new AiTaskInvoker {
            def preflight(request: AiTaskRequest, candidate: AiTaskCandidate): Either[String, AiTaskInvocationCapability] =
              throw new IllegalStateException("ineligible candidates must not reach preflight")
            def invoke(request: AiTaskRequest, candidate: AiTaskCandidate): AiTaskDispatch =
              throw new IllegalStateException("ineligible candidates must not dispatch")
          }
          Consequence.success((if (ambiguous) Vector(candidate, candidate) else Vector(candidate)) -> invoker)
        }
      }

      When("the routes are evaluated")
      AiTaskRunner._run_generic_with_schema_c(request, encoder, Some(_binding_(false)), None, None, sink)
      val ineligible = events.asScala.toVector
      events.clear()
      AiTaskRunner._run_generic_with_schema_c(request, encoder, Some(_binding_(true)), None, None, sink)
      val ambiguous = events.asScala.toVector

      Then("the log identifies the exact admission categories without reporting dispatch")
      ineligible should contain (ProviderRouteEvent.NoEligibleCandidate)
      ambiguous should contain (ProviderRouteEvent.AmbiguousCandidates)
      (ineligible ++ ambiguous) should not contain ProviderRouteEvent.DispatchRequested
    }

    "record verified exhaustion before trying the next daily candidate" in {
      Given("two offline daily candidates and verified exhaustion of the first")
      given ExecutionContext = ExecutionContext.create()
      val events = new java.util.concurrent.ConcurrentLinkedQueue[ProviderRouteEvent]()
      val sink = new ProviderRouteLog.Sink {
        def record(requestId: String, workIdentity: String,
            route: AiGenericRouteKind, event: ProviderRouteEvent): Unit = { events.add(event); () }
      }
      val request = AiGenericTaskRequest("exhaustion-test", "work", "result", AiGenericContextAccess.SuppliedContent,
        "low", "{}", Set("structured-record"), Set.empty, 5000, 0, 1024, 100,
        None, Some("caller"), None, true, Some("review"))
      val encoder = new AiGenericTaskEncoder {
        def encode(request: AiGenericTaskRequest): Consequence[AiTaskPackage] =
          Consequence.success(AiTaskPackage("work", "result", "{}"))
      }
      val binding = new AiBoundedRecordBinding {
        val limits = AiBoundedRecordLimits(5000, 0, 1024)
        override private[ai] def genericRoutes = Some(Vector(AiGenericRoute(AiGenericRouteKind.VerifiedDaily, this, "openai", 1000)))
        def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
            : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
          val first = AiTaskCandidate("openai", "a", Set("structured-record"), Set.empty, Some(1), 1, request, Some(0))
          val second = first.copy(model = "b")
          val invoker = new AiTaskInvoker {
            def preflight(request: AiTaskRequest, candidate: AiTaskCandidate): Either[String, AiTaskInvocationCapability] =
              Right(AiTaskInvocationCapability(request, candidate, 100, 1024, 0, request.maxLatencyMillis, true, true, true))
            def invoke(request: AiTaskRequest, candidate: AiTaskCandidate): AiTaskDispatch =
              throw new IllegalStateException("unused")
            override private[ai] def dispatchAfterPreflight(request: AiTaskRequest,
                candidate: AiTaskCandidate, deadline: AiTaskDeadline): AiTaskDispatch = {
              val initial = AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown, Some("verified-daily-reservation"))
              if (candidate.model == "a") AiTaskDispatch.Declined("exhausted", initial)
              else {
                deadline.selectGroup(AiTaskGroupEvidence("group-b", "allocation-b", "external", 0L))
                deadline.recordDailyReservation()
                deadline.beginDispatch(initial) shouldBe true
                AiTaskDispatch.Completed(Record.empty, initial.copy(actualProvider = Some("openai"), actualModel = Some("b")))
              }
            }
            override private[ai] def takeExhaustionAfterDecline(request: AiTaskRequest,
                previous: AiTaskCandidate, next: AiTaskCandidate): Option[AiTaskPreDispatchExhaustion] =
              Some(AiTaskPreDispatchExhaustion("openai", previous.model, "group-a", "allocation-a", "external", 0L))
          }
          Consequence.success(Vector(first, second) -> invoker)
        }
      }

      When("the runner moves to the next candidate")
      val outcome = AiTaskRunner._run_generic_with_schema_c(request, encoder, Some(binding), None, None, sink)
      val recorded = events.asScala.toVector
      Then("the exhaustion precedes the next candidate and its dispatch")
      outcome.routeAttempts.map(_.outcome) shouldBe Vector("completed")
      recorded.count(_ == ProviderRouteEvent.VerifiedAllowanceExhausted) shouldBe 1
      val exhausted = recorded.indexOf(ProviderRouteEvent.VerifiedAllowanceExhausted)
      exhausted should be < recorded.lastIndexOf(ProviderRouteEvent.CandidateSelected)
      exhausted should be < recorded.lastIndexOf(ProviderRouteEvent.DispatchRequested)
    }

    "record route decisions and starts only when their evidence permits" in {
      Given("a private log path and three offline provider routes")
      given ExecutionContext = ExecutionContext.create()
      val root = Path.of("target", "provider-route-log-spec").toAbsolutePath
      Files.createDirectories(root)
      val directory = Files.createTempDirectory(root, "route-")
      val path = directory.resolve("provider-routing.jsonl")
      val sink = ProviderRouteLog.file(path)
      try {
        val request = AiGenericTaskRequest("fixture-request", "fixture-work", "result",
          AiGenericContextAccess.SuppliedContent, "low", "{}", Set("structured-record"), Set.empty,
          5000, 0, 1024, 100, None, Some("caller"), None, true, Some("review"))
        val encoder = new AiGenericTaskEncoder {
          def encode(request: AiGenericTaskRequest): Consequence[AiTaskPackage] =
            Consequence.success(AiTaskPackage("fixture-work", "result", "secret-prompt"))
        }
        def _binding_(provider: String, model: String, mode: String): AiBoundedRecordBinding =
          new AiBoundedRecordBinding {
            val limits = AiBoundedRecordLimits(5000, 0, 1024)
            override private[ai] def enforcesComplimentaryMonthlyReservation = true
            def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
                : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
              val candidate = AiTaskCandidate(provider, model, Set("structured-record"), Set.empty,
                Some(1), 1, request, Some(0))
              val invoker = new AiTaskInvoker {
                def preflight(request: AiTaskRequest, candidate: AiTaskCandidate)
                    : Either[String, AiTaskInvocationCapability] =
                  if (mode == "declined") Left("secret-preflight-reason")
                  else Right(AiTaskInvocationCapability(request, candidate, 100, 1024, 0,
                    request.maxLatencyMillis, true, true, true))
                def invoke(request: AiTaskRequest, candidate: AiTaskCandidate): AiTaskDispatch =
                  throw new IllegalStateException("unused")
                override private[ai] def dispatchAfterPreflight(request: AiTaskRequest,
                    candidate: AiTaskCandidate, deadline: AiTaskDeadline): AiTaskDispatch = {
                  val basis = if (model == "daily") "verified-daily-reservation"
                    else "verified-promotional-credit-reservation"
                  val receipt = AiTaskReceipt(Some(provider), Some(model), None, None,
                    AiTaskUsage.Unknown, Some(basis))
                  if (model == "daily") {
                    deadline.selectGroup(AiTaskGroupEvidence("group", "allocation", "external", 0L))
                    deadline.recordDailyReservation()
                  }
                  val initial = AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown, Some(basis))
                  deadline.beginDispatch(initial) shouldBe true
                  if (mode == "completed") deadline.observeReceipt(receipt)
                  if (mode == "not-dispatched") AiTaskDispatch.Declined("admission declined", initial)
                  else if (mode == "uncertain") AiTaskDispatch.Uncertain("secret-response", initial)
                  else if (mode == "timeout") AiTaskDispatch.Uncertain("provider-http-timeout", initial)
                  else AiTaskDispatch.Completed(Record.dataAuto("content" -> "secret-response"), receipt)
                }
              }
              Consequence.success(Vector(candidate) -> invoker)
            }
          }
        val routes = Vector(
          AiGenericRoute(AiGenericRouteKind.LocalOllama, _binding_("ollama", "local", "declined"), "ollama", 1000),
          AiGenericRoute(AiGenericRouteKind.VerifiedDaily, _binding_("openai", "daily", "uncertain"), "openai", 1000),
          AiGenericRoute(AiGenericRouteKind.VerifiedComplimentaryMonthly, _binding_("openai", "monthly", "completed"), "openai", 1000))
        val entry = new AiBoundedRecordBinding {
          val limits = AiBoundedRecordLimits(5000, 0, 1024)
          override private[ai] def genericRoutes = Some(routes)
          def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
              : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] =
            throw new IllegalStateException("unused")
        }

        When("the runner evaluates the fake routes")
        val outcome = AiTaskRunner._run_generic_with_schema_c(request, encoder, Some(entry), None, None, sink)
        ProviderRouteLog.awaitWrites(5000) shouldBe true
        val lines = Files.readAllLines(path, StandardCharsets.UTF_8).asScala.toVector
        lines.foreach(line => parse(line).isRight shouldBe true)
        java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(path)) shouldBe "rw-------"
        val records = lines.map(line => parse(line).toOption.get.hcursor)

        Then("each record is correlated and only accepted dispatches are marked launched")
        outcome.routeAttempts.map(_.outcome) shouldBe Vector("declined", "uncertain", "completed")
        records should not be empty
        records.forall(_.get[String]("request_id").toOption.contains(request.id)) shouldBe true
        records.forall(_.get[String]("work_identity").toOption.contains(request.workIdentity)) shouldBe true
        val attempts = outcome.routeAttempts.map(a => a.route.wire -> a.attemptId).toMap
        attempts("local-ollama") shouldBe "ecb15d4227c52f10e3935bb335ad7f29accaca58aefc5c420a8541af6fd6de93"
        records.foreach { record =>
          val route = record.get[String]("route").toOption.get
          record.get[String]("attempt_id").toOption shouldBe attempts.get(route)
        }
        val launches = records.filter(_.get[String]("event").toOption.contains("launch"))
        launches.flatMap(_.get[String]("route").toOption) shouldBe Vector("openai-complimentary-monthly")
        records.filter(_.get[String]("event").toOption.contains("return"))
          .flatMap(_.get[String]("reason").toOption) shouldBe Vector("declined", "uncertain", "completed")
        lines.mkString should not include "secret-"
        Files.exists(directory.resolve("ai-opportunities.jsonl")) shouldBe false
        Files.exists(directory.resolve("codex-ai-opportunities.jsonl")) shouldBe false

        When("the daily route succeeds before the monthly route is reached")
        val dailyroutes = routes.updated(1, AiGenericRoute(AiGenericRouteKind.VerifiedDaily,
          _binding_("openai", "daily", "completed"), "openai", 1000))
        val dailyentry = new AiBoundedRecordBinding {
          val limits = AiBoundedRecordLimits(5000, 0, 1024)
          override private[ai] def genericRoutes = Some(dailyroutes)
          def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
              : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] =
            throw new IllegalStateException("unused")
        }
        AiTaskRunner._run_generic_with_schema_c(request.copy(id = "fixture-skip"), encoder, Some(dailyentry), None, None, sink)
        ProviderRouteLog.awaitWrites(5000) shouldBe true
        val skipped = Files.readAllLines(path, StandardCharsets.UTF_8).asScala.toVector.map { line =>
          val decoded = parse(line)
          decoded.isRight shouldBe true
          decoded.toOption.get.hcursor
        }.filter(_.get[String]("request_id").toOption.contains("fixture-skip"))
        Then("the monthly route is recorded as skipped without a launch")
        skipped.exists(c => c.get[String]("route").toOption.contains("openai-complimentary-monthly") &&
          c.get[String]("event").toOption.contains("skip") &&
          c.get[String]("reason").toOption.contains("earlier-route-completed")) shouldBe true
        skipped.exists(c => c.get[String]("route").toOption.contains("openai-complimentary-monthly") &&
          c.get[String]("event").toOption.contains("launch")) shouldBe false

        When("the local provider reaches a known HTTP timeout after dispatch admission")
        def _timeout_entry_(following: Vector[AiGenericRoute]) = new AiBoundedRecordBinding {
          val limits = AiBoundedRecordLimits(5000, 0, 1024)
          override private[ai] def genericRoutes = Some(following.updated(0,
            AiGenericRoute(AiGenericRouteKind.LocalOllama, _binding_("ollama", "local", "timeout"), "ollama", 1000)))
          def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
              : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = throw new IllegalStateException("unused")
        }
        val timedout = AiTaskRunner._run_generic_with_schema_c(
          request.copy(id = "fixture-timeout"), encoder, Some(_timeout_entry_(dailyroutes)), None, None, sink)
        Then("the timeout declines with its receipt and only the next provider supplies an accepted result")
        timedout.routeAttempts.map(_.outcome) shouldBe Vector("declined", "completed")
        timedout.routeAttempts.head.reason shouldBe Some("provider-http-timeout")
        timedout.routeAttempts.head.receipt.nonEmpty shouldBe true
        timedout.decision shouldBe a[AiGenericTaskDecision.ApiResult]

        When("the next provider has a genuinely unconfirmed outcome")
        val mixed = AiTaskRunner._run_generic_with_schema_c(
          request.copy(id = "fixture-timeout-mixed"), encoder, Some(_timeout_entry_(routes)), None, None, sink)
        Then("the known timeout gives no authority to disregard the separate unresolved invocation")
        mixed.routeAttempts.map(_.outcome) shouldBe Vector("declined", "uncertain")
        mixed.decision shouldBe a[AiGenericTaskDecision.Indeterminate]

        When("the managed transport refuses after dispatch admission")
        val refusedroute = AiGenericRoute(AiGenericRouteKind.LocalOllama,
          _binding_("ollama", "local", "not-dispatched"), "ollama", 1000)
        val refusedentry = new AiBoundedRecordBinding {
          val limits = AiBoundedRecordLimits(5000, 0, 1024)
          override private[ai] def genericRoutes = Some(Vector(refusedroute))
          def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
              : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = throw new IllegalStateException("unused")
        }
        AiTaskRunner._run_generic_with_schema_c(request.copy(id = "fixture-refused"), encoder, Some(refusedentry), None, None, sink)
        ProviderRouteLog.awaitWrites(5000) shouldBe true
        val refused = Files.readAllLines(path, StandardCharsets.UTF_8).asScala.toVector.map(line => {
          val decoded = parse(line)
          decoded.isRight shouldBe true
          decoded.toOption.get.hcursor
        }).filter(_.get[String]("request_id").toOption.contains("fixture-refused"))
        Then("admission does not become a confirmed launch")
        refused.flatMap(_.get[String]("event").toOption) shouldBe
          Vector("candidate", "preflight", "preflight", "preflight", "preflight", "dispatch", "dispatch", "return")
        refused.exists(_.get[String]("event").toOption.contains("launch")) shouldBe false
      } finally {
        Files.deleteIfExists(path)
        Files.deleteIfExists(directory)
      }
    }

    "retain daily reservation usage in route and API observation envelopes" in {
      Given("an offline daily binding returning reservation accounting")
      given ExecutionContext = ExecutionContext.create()
      def _response_(uncertain: Boolean): org.goldenport.cncf.spi.ai.runner.AiRecordResponse = {
        val binding = new AiBoundedRecordBinding {
          val limits = AiBoundedRecordLimits(5000, 0, 1024)
          override private[ai] def genericRoutes = Some(Vector(AiGenericRoute(AiGenericRouteKind.VerifiedDaily, this, "openai", 1000)))
          def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
              : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
            val candidate = AiTaskCandidate("openai", "daily", Set("structured-record"), Set.empty,
              Some(1), 1, request, Some(0))
            val invoker = new AiTaskInvoker {
              def preflight(request: AiTaskRequest, candidate: AiTaskCandidate): Either[String, AiTaskInvocationCapability] =
                Right(AiTaskInvocationCapability(request, candidate, 100, 1024, 0, request.maxLatencyMillis, true, true, true))
              def invoke(request: AiTaskRequest, candidate: AiTaskCandidate): AiTaskDispatch =
                throw new IllegalStateException("unused")
              override private[ai] def dispatchAfterPreflight(request: AiTaskRequest,
                  candidate: AiTaskCandidate, deadline: AiTaskDeadline): AiTaskDispatch = {
                val initial = AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown, Some("verified-daily-reservation"))
                val receipt = AiTaskReceipt(Some("openai"), Some("daily"), None, None,
                  AiTaskUsage.DailyReservation(Option.when(!uncertain)(3L), settled = !uncertain), Some("verified-daily-reservation"))
                deadline.selectGroup(AiTaskGroupEvidence("group", "allocation", "external", 0L))
                deadline.recordDailyReservation()
                deadline.beginDispatch(initial) shouldBe true
                if (uncertain) AiTaskDispatch.Uncertain("uncertain", receipt)
                else AiTaskDispatch.Completed(Record.empty, receipt)
              }
            }
            Consequence.success(Vector(candidate) -> invoker)
          }
        }
        val generic = io.circe.Json.obj(
          "id" -> io.circe.Json.fromString("daily-usage"), "workIdentity" -> io.circe.Json.fromString("work"),
          "resultIdentity" -> io.circe.Json.fromString("result"), "contextAccess" -> io.circe.Json.fromString("supplied-content"),
          "reasoning" -> io.circe.Json.fromString("low"), "workKind" -> io.circe.Json.fromString("program-repair"),
          "requiredCapabilities" -> io.circe.Json.arr(io.circe.Json.fromString("structured-record")),
          "requiredTools" -> io.circe.Json.arr(), "maxLatencyMillis" -> io.circe.Json.fromInt(5000),
          "budgetMicrounits" -> io.circe.Json.fromInt(0), "maxOutputCharacters" -> io.circe.Json.fromInt(1024),
          "maxInputBytes" -> io.circe.Json.fromInt(100), "callerEligible" -> io.circe.Json.True)
        val supplier = new java.util.function.Supplier[Consequence[String]] {
          def get(): Consequence[String] = Consequence.success("{}")
        }
        val request = AiRecordRequest("", Record.dataAuto("type" -> "object"),
          properties = Vector(Property("textus-ai.generic-dispatch.encoder", supplier, None)),
          metadata = Map("ai.task.contract" -> "textus-ai.generic-dispatch.v1", "ai.task.generic" -> generic.noSpaces))
        AiGenericRecordProtocol.runC(request, Some(binding), (_, _, _, _, _) =>
          Consequence.operationIllegal("fixture", "unexpected typed dispatch")) match {
          case Consequence.Success(value) => value
          case Consequence.Failure(conclusion) => fail(conclusion.display)
        }
      }

      When("the daily route completes or returns an uncertain outcome")
      val completed = _response_(false)
      val uncertain = _response_(true)
      Then("both envelopes retain their usage state without throwing")
      val completedreceipt = parse(completed.metadata("ai.task.route_attempts")).toOption.get.hcursor
        .downField("attempts").downArray.downField("receipt")
      completedreceipt.get[String]("usage_kind").toOption shouldBe Some("measured")
      completedreceipt.get[String]("ai.usage.settlement_status").toOption shouldBe Some("settled")
      val uncertainreceipt = parse(uncertain.metadata("ai.task.api_result")).toOption.get.hcursor.downField("receipt")
      uncertainreceipt.get[String]("usage_kind").toOption shouldBe Some("unknown")
      uncertainreceipt.get[String]("ai.usage.settlement_status").toOption shouldBe Some("pending")
    }
  }
}
