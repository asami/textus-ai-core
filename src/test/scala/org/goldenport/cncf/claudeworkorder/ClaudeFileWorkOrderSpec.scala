package org.goldenport.cncf.claudeworkorder

import cats.~>
import io.circe.Json
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.BiPredicate
import org.goldenport.Consequence
import org.goldenport.cncf.component.{Component, ComponentId, ComponentInstanceId, ComponentOrigin}
import org.goldenport.cncf.config.RuntimeConfig
import org.goldenport.cncf.context.{ExecutionContext, GlobalContext, GlobalRuntimeContext, RuntimeContext}
import org.goldenport.cncf.path.AliasResolver
import org.goldenport.cncf.processexecution.*
import org.goldenport.cncf.spi.SpiSelection
import org.goldenport.cncf.spi.ai.runner.{AiRecordRequest, AiRecordResponse}
import org.goldenport.cncf.unitofwork.{UnitOfWork, UnitOfWorkInterpreter, UnitOfWorkOp}
import org.goldenport.cncf.workarea.WorkAreaSpace
import org.goldenport.cncf.workspace.{WorkspaceId, WorkspacePermission}
import org.goldenport.configuration.{Configuration, ConfigurationOrigin, ConfigurationResolution, ConfigurationTrace, ConfigurationValue, ResolvedConfiguration}
import org.goldenport.protocol.{Property, Protocol}
import org.goldenport.record.Record
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.simplemodeling.textus.ai.runtime.{AiDispatchContract, AiResultEvaluator, TextusAiRunner, TextusAiRunnerProvider}
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** Uses a real CNCF process and workspace grant, with an offline Claude executable. */
final class ClaudeFileWorkOrderSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  private val _contract = "textus-ai.claude-file-work-order.v2"
  private val _marker = "tail-proof-from-real-file"
  private val _admitted_text = "textus-ai.claude-file-work-order.admitted-text"
  private val _workspace = WorkspaceId.parseC("issued-candidate").TAKE
  private val _schema = Record.data("schemaJson" ->
    """{"type":"object","properties":{"observed":{"type":"string"}},"required":["observed"]}""")

  private def _repair_schema(typed: Boolean): Record = {
    val text = Record.dataAuto("type" -> "string")
    val values = Vector("completed", "decision-needed")
    val outcome = if (typed) Record.dataAuto("type" -> "string", "enum" -> values)
      else Record.dataAuto("enum" -> values)
    val report = Record.dataAuto("type" -> "object")
    Record.dataAuto("type" -> "object", "required" -> Vector("outcome", "summary", "findings", "acceptance", "issueReport"),
      "properties" -> Record.dataAuto("outcome" -> outcome, "summary" -> text,
        "findings" -> Record.dataAuto("type" -> "array", "items" -> text), "issueReport" -> report,
        "acceptance" -> report, "fixAssessment" -> report))
  }

  "The managed Claude file WorkOrder" should {
    "read referenced large evidence with no source mutation during review" in {
      Given("a read-only candidate grant and a referenced file crossing two MiB")
      _with_fixture("review", WorkspacePermission.ReadOnly) { fixture =>
        When("the existing state owner admits the exact candidate and manifest")
        val result = fixture.run(prepareEdits = false)
        Then("the result proves content in the file that was never in the initial process envelope")
        result.metadata("ai.task.disposition") shouldBe "completed"
        result.metadata("ai.execution.selected_model") shouldBe "sonnet"
        result.metadata("ai.execution.program") shouldBe "textus-ai-claude-file-work-order-sonnet-v2"
        result.metadata("ai.task.encoded_bytes").toLong should be > 2097152L
        result.metadata("ai.task.process_input_bytes").toLong should be < 2048L
        result.record.getString("observed") shouldBe Some(_marker)
        result.metadata("ai.task.changed_paths") shouldBe "[]"
        parse(Files.readString(fixture.source)).toOption.get.hcursor.get[String]("value") shouldBe Right("unrepaired")
        fixture.messages.asScala.toVector.map(_.hcursor.get[String]("operation")) shouldBe
          Vector(Right("admit"), Right("observe"))
        fixture.messages.asScala.toVector.foreach { message =>
          message.hcursor.get[String]("workspace_id") shouldBe Right("issued-candidate")
          message.hcursor.get[Vector[Json]]("file_scope").toOption.get.size shouldBe 4
          message.hcursor.downField("admitted_text").focus shouldBe Some(Json.True)
        }
      }
    }

    "apply issued edits directly and preserve confirmed edits even if the Claude result fails" in {
      Vector("repair", "partial repair").foreach { work =>
        Given("a repair with an explicit editable source and independent downstream content validation")
        _with_fixture(work, WorkspacePermission.Manage) { fixture =>
          When("Claude reads the large evidence and edits the exact original text in the candidate")
          val result = fixture.run(prepareEdits = true)
          Then("a downstream reader sees the actual edit and the unissued and read-only data stay intact")
          val verified = parse(Files.readString(fixture.source)).toOption.get.hcursor.get[String]("value")
          verified shouldBe Right(_marker)
          result.metadata("ai.task.changed_paths") shouldBe """["src/example.json"]"""
          result.metadata("ai.execution.selected_model") shouldBe "sonnet"
          result.metadata("ai.execution.program") shouldBe "textus-ai-claude-file-work-order-sonnet-v2"
          result.metadata("ai.task.disposition") shouldBe (if (work == "repair") "completed" else "api-failed")
          Files.readString(fixture.unissued) shouldBe "outside selection"
          Files.size(fixture.evidence) shouldBe 2250000L + _marker.length
          fixture.messages.asScala.count(_.hcursor.get[String]("operation").contains("admit")) shouldBe 1
          val replay = fixture.run(prepareEdits = true)
          replay.metadata("ai.task.disposition") shouldBe "not-started"
          replay.metadata("ai.task.reason") shouldBe "review-state-admission-refused"
          fixture.messages.asScala.count(_.hcursor.get[String]("operation").contains("observe")) shouldBe 1
          // The rejected edit, initial read and successful edit each check the issued buffer.
          fixture.verified.asScala.count(_ == "src/example.json") shouldBe 3
        }
      }
    }

    "record an uncertain outcome before restoring a verifier interruption" in {
      Given("an admitted verifier interrupted while checking the requested evidence")
      _with_fixture("interrupted review", WorkspacePermission.ReadOnly) { fixture =>
        When("the bridge requests the evidence")
        try {
          val result = fixture.run(prepareEdits = false)
          Then("the owner records the failure before the calling thread is interrupted again")
          result.metadata("ai.task.disposition") shouldBe "api-uncertain"
          result.metadata("ai.task.reason") shouldBe "file-content-outside-admission"
          result.record.getString("observed") shouldBe None
          fixture.messages.asScala.toVector.last.hcursor.get[String]("disposition") shouldBe Right("uncertain")
          fixture.interruptedAtObservation.get() shouldBe false
          Thread.currentThread().isInterrupted shouldBe true
        } finally Thread.interrupted()
      }
    }

    "abort when the live buffer differs from the issued evidence even if it is restored at return" in {
      Given("an owner that changes the evidence after issuing it and restores it when observing the outcome")
      _with_fixture("changed review", WorkspacePermission.ReadOnly) { fixture =>
        When("the bridge requests the changed evidence")
        val result = fixture.run(prepareEdits = false)
        Then("the verifier sees the changed buffer, Claude receives no result, and the original file is restored")
        result.metadata("ai.task.disposition") shouldBe "api-uncertain"
        result.metadata("ai.task.reason") shouldBe "file-content-outside-admission"
        result.metadata("ai.task.changed_paths") shouldBe "[]"
        result.record.getString("observed") shouldBe None
        fixture.verified.asScala should contain ("task/evidence.txt")
        Files.size(fixture.evidence) shouldBe 2250000L + _marker.length
        fixture.messages.asScala.toVector.last.hcursor.get[String]("disposition") shouldBe Right("uncertain")
      }
    }

    "retain a rejected result and edited paths when recording is interrupted after a successful process" in {
      Given("a repair that edits an issued file and returns a record the consumer rejects")
      _with_fixture("rejected interrupted-observation repair", WorkspacePermission.Manage) { fixture =>
        When("the owner is interrupted while recording that rejection")
        try {
          val result = fixture.run(prepareEdits = true)
          Then("the returned edit and rejected record remain available with an uncertain disposition")
          result.metadata("ai.task.disposition") shouldBe "api-uncertain"
          result.metadata("ai.task.reason") shouldBe "review-outcome-recording-failed"
          result.metadata("ai.task.result_rejection_reason") shouldBe "wrong-evidence"
          result.metadata("ai.execution.exit_code") shouldBe "0"
          result.metadata("ai.task.changed_paths") shouldBe """["src/example.json"]"""
          result.record.getString("observed") shouldBe Some(_marker)
          Thread.currentThread().isInterrupted shouldBe true
        } finally Thread.interrupted()
      }
    }

    "record an evaluation failure before restoring an interrupted evaluator" in {
      Given("a repair that returns a valid record after confirming a scoped edit")
      _with_fixture("interrupted-evaluation repair", WorkspacePermission.Manage) { fixture =>
        When("the consumer's evaluator is interrupted after the process exits")
        try {
          val result = fixture.run(prepareEdits = true)
          Then("the owner records the failure and the caller retains the observed result and edit")
          result.metadata("ai.task.disposition") shouldBe "evaluation-failed"
          result.metadata("ai.execution.exit_code") shouldBe "0"
          result.metadata("ai.task.changed_paths") shouldBe """["src/example.json"]"""
          result.record.getString("observed") shouldBe Some(_marker)
          fixture.messages.asScala.toVector.last.hcursor.get[String]("disposition") shouldBe Right("failed")
          fixture.interruptedAtObservation.get() shouldBe false
          Thread.currentThread().isInterrupted shouldBe true
        } finally Thread.interrupted()
      }
    }

    "refuse unsafe scope and under-threshold file routing before admission" in {
      Given("an issued workspace and a request with invalid path or original byte count")
      _with_fixture("review", WorkspacePermission.ReadOnly) { fixture =>
        When("the request references a parent, secret, or a bounded original size")
        Vector(("..//private-key", 2250100L), (".textus/config.json", 2250100L), ("task/evidence.txt", 524288L))
          .foreach { case (path, bytes) => fixture.request(false, path, bytes).isSuccess shouldBe false }
        Then("invalid metadata reaches no owner and a different valid scope is refused by the owner")
        fixture.request(false, attachVerifier = false).isSuccess shouldBe false
        fixture.messages.asScala shouldBe empty
        val refused = fixture.request(false, "unissued.txt").TAKE
        refused.metadata("ai.task.disposition") shouldBe "not-started"
        refused.metadata("ai.task.reason") shouldBe "review-state-admission-refused"
        fixture.messages.asScala.count(_.hcursor.get[String]("operation").contains("admit")) shouldBe 1
        Files.readString(fixture.source) should include ("unrepaired")
      }
    }

    "require the typed repair enum and use the effective class on the actual file-editing process" in {
      Given("program and compiler repairs with the direct-result field structure and a controlled edit")
      Vector(("program-repair", "test-failure"), ("compiler-repair", "compiler-diagnostic")).foreach { case (kind, purpose) =>
        Vector("simple-work", "simple-thinking", "standard-work", "advanced-thinking", "deep-thinking").foreach { level =>
          val model = if (level == "deep-thinking") "opus" else "sonnet"
          val effort = level match {
            case "simple-work" => "low"
            case "advanced-thinking" => "high"
            case _ => "medium"
          }
          _with_fixture(s"repair $level", WorkspacePermission.Manage) { fixture =>
            val invalid = fixture.request(true, schema = _repair_schema(false), workKind = kind, workPurpose = purpose,
              executionClass = level).TAKE
            invalid.metadata("ai.task.disposition") shouldBe "not-started"
            invalid.metadata("ai.task.preflight_stage") shouldBe "output-schema"
            invalid.metadata("ai.task.reason") shouldBe "invalid-work-order-output-schema"
            fixture.messages.asScala shouldBe empty
            fixture.verified.asScala shouldBe empty
            When("the repaired schema is serialized with the outcome type and the WorkOrder runs")
            val result = fixture.request(true, schema = _repair_schema(true), workKind = kind, workPurpose = purpose,
              executionClass = level, originalBytes = 524289).TAKE
            Then("the process edits within the grant and returns nested evidence with the pinned model and binding")
            result.metadata("ai.task.disposition") shouldBe "completed"
            result.metadata("ai.execution.selected_model") shouldBe model
            result.metadata("ai.execution.selected_effort") shouldBe effort
            result.metadata("ai.execution.exit_code") shouldBe "0"
            result.model shouldBe Some(model)
            result.record.getString("outcome") shouldBe Some("completed")
            result.record.getRecord("acceptance").flatMap(_.getString("proof")) shouldBe Some(_marker)
            Files.readString(fixture.source) should include (_marker)
            val callbacks = fixture.messages.asScala.toVector.map(_.hcursor)
            callbacks.map(_.get[String]("operation")) shouldBe Vector(Right("admit"), Right("observe"))
            callbacks.foreach { callback =>
              callback.get[String]("model") shouldBe Right(model)
              callback.get[String]("candidate_revision") shouldBe Right("tree:issued-revision")
              callback.get[String]("work_identity") shouldBe Right("work:Zm9vL2Jhcg")
            }
          }
        }
      }
    }

    "classify bad deadline, classification and process grant before claiming" in {
      Given("a valid referenced WorkOrder without a Claude process grant")
      _with_fixture("review", WorkspacePermission.ReadOnly, grantprogram = false) { fixture =>
        When("the request fails each successive preflight boundary")
        val cases = Vector(
          (Map("ai.task.maximum_wait_millis" -> "0"), "deadline", "invalid-work-order-deadline"),
          (Map("ai.task.work-routing" -> "{}"), "work-routing", "invalid-work-classification"),
          (Map.empty[String, String], "process-admission", "work-order-process-admission-denied"))
        Then("each outcome has a bounded reason and no owner invocation or file read")
        cases.foreach { case (metadata, stage, reason) =>
          val result = fixture.request(false, overrideMetadata = metadata).TAKE
          result.metadata("ai.task.disposition") shouldBe "not-started"
          result.metadata("ai.task.preflight_stage") shouldBe stage
          result.metadata("ai.task.reason") shouldBe reason
        }
        fixture.messages.asScala shouldBe empty
        fixture.verified.asScala shouldBe empty
      }
    }

    "send Opus high or max only with the exact Home declaration" in {
      Given("the deep-thinking repair cell with an explicit effort")
      val key = "textus.ai.work-routing.program-repair.test-failure.deep-thinking.claude-cli"
      Vector("high", "max").foreach { effort =>
        Vector(ConfigurationOrigin.Home, ConfigurationOrigin.Project).foreach { origin =>
          val cell = ConfigurationValue.ObjectValue(Map("enabled" -> ConfigurationValue.BooleanValue(true),
            "model" -> ConfigurationValue.StringValue("opus"), "effort" -> ConfigurationValue.StringValue(effort)))
          val resolved = ResolvedConfiguration(Configuration(Map(key -> cell)), ConfigurationTrace(Map(key ->
            ConfigurationResolution(key, cell, origin, Nil, Some("file"), Some("fixture-config.json")))))
          _with_fixture(s"repair $effort override deep-thinking", WorkspacePermission.Manage, configuration = Some(resolved)) { fixture =>
            When("the admitted bridge runs, or the project override is refused before the claim")
            val result = fixture.request(true, schema = _repair_schema(true), executionClass = "deep-thinking").TAKE
            Then("only an explicit Home value can reach the final CLI argument vector")
            if (origin == ConfigurationOrigin.Home) {
              result.metadata("ai.task.disposition") shouldBe "completed"
              result.metadata("ai.execution.selected_effort") shouldBe effort
              result.model shouldBe Some("opus")
            } else {
              result.metadata("ai.task.reason") shouldBe "invalid-work-routing-model"
              fixture.messages.asScala shouldBe empty
            }
          }
        }
      }
    }
  }

  private final class Fixture(val source: Path, val evidence: Path, diff: Path, val unissued: Path,
      work: String, context: ExecutionContext, runner: TextusAiRunner) {
    val messages = new ConcurrentLinkedQueue[Json]()
    val verified = new ConcurrentLinkedQueue[String]()
    val interruptedAtObservation = new AtomicBoolean(false)
    private val _issued = Map("src/example.json" -> Files.readString(source),
      "task/evidence.txt" -> Files.readString(evidence), "task/change.diff" -> Files.readString(diff))
    private val _verifier: BiPredicate[String, String] = (path, text) => {
      verified.add(path)
      if (work == "interrupted review" && path == "task/evidence.txt") {
        Thread.currentThread().interrupt()
        throw new InterruptedException("fixture verifier interrupted")
      }
      _issued.get(path).contains(text)
    }
    private val _admitted = new AtomicBoolean(false)
    private val _owner: java.util.function.Function[String, String] = value => {
      val message = parse(value).toOption.get
      messages.add(message)
      val admittedtext = message.hcursor.downField("admitted_text").focus.contains(Json.True)
      if (message.hcursor.get[String]("operation").contains("admit")) {
        val scope = message.hcursor.get[Vector[Json]]("file_scope").toOption.toVector.flatten
        val matches = message.hcursor.get[String]("workspace_id").contains(_workspace.value) &&
          scope.map(_.hcursor.get[String]("path").toOption) ==
            Vector(Some("task/evidence.txt"), Some("src/example.json"), Some("task/change.diff"), Some("linked.txt"))
        val admitted = admittedtext && matches && _admitted.compareAndSet(false, true)
        if (admitted && work == "changed review") Files.writeString(evidence, "crossed evidence")
        Json.obj("admitted" -> Json.fromBoolean(admitted)).noSpaces
      } else {
        interruptedAtObservation.set(Thread.currentThread().isInterrupted)
        if (work.contains("interrupted-observation")) throw new InterruptedException("fixture owner interrupted")
        if (work == "changed review") Files.writeString(evidence, _issued("task/evidence.txt"))
        Json.obj("recorded" -> Json.fromBoolean(admittedtext)).noSpaces
      }
    }
    private val _evaluator: java.util.function.Function[Record, Json] = answer => {
      if (work.contains("interrupted-evaluation")) throw new InterruptedException("fixture evaluator interrupted")
      if (!work.startsWith("rejected") && (answer.getString("observed").contains(_marker) ||
          answer.getRecord("acceptance").flatMap(_.getString("proof")).contains(_marker)))
        Json.obj("disposition" -> Json.fromString("accepted"))
      else Json.obj("disposition" -> Json.fromString("rejected"), "reason_id" -> Json.fromString("wrong-evidence"))
    }

    def run(prepareEdits: Boolean): AiRecordResponse = request(prepareEdits).TAKE

    def request(prepareEdits: Boolean, evidencePath: String = "task/evidence.txt", originalBytes: Long = 2250100L,
        attachVerifier: Boolean = true, schema: Record = _schema, workKind: String = "program-repair",
        workPurpose: String = "test-failure", executionClass: String = "standard-work",
        overrideMetadata: Map[String, String] = Map.empty) = {
      val classification = if (prepareEdits)
        s"""{"workKind":"$workKind","workPurpose":"$workPurpose","executionClass":"$executionClass","independenceRequired":false}"""
      else """{"workKind":"independent-review","workPurpose":"integration","executionClass":"advanced-thinking","independenceRequired":true}"""
      val metadata = Map("ai.task.contract" -> _contract, "ai.task.work-routing" -> classification,
        "ai.task.review" -> """{"requestId":"file-spec","workIdentity":"work:Zm9vL2Jhcg","candidateIdentity":"candidate","candidateRevision":"tree:issued-revision","attemptId":"attempt"}""",
        "ai.task.work-order-files" -> Json.obj("workspaceId" -> Json.fromString(_workspace.value),
          "originalWorkBytes" -> Json.fromLong(originalBytes), "files" -> Json.arr(
            Json.obj("path" -> Json.fromString(evidencePath), "kind" -> Json.fromString("evidence"), "editable" -> Json.False),
            Json.obj("path" -> Json.fromString("src/example.json"), "kind" -> Json.fromString("source"),
              "editable" -> Json.fromBoolean(prepareEdits)),
            Json.obj("path" -> Json.fromString("task/change.diff"), "kind" -> Json.fromString("diff"), "editable" -> Json.False),
            Json.obj("path" -> Json.fromString("linked.txt"), "kind" -> Json.fromString("evidence"), "editable" -> Json.False)
          )).noSpaces,
        "ai.task.maximum_wait_millis" -> "12000")
      val properties = Vector(Property(AiDispatchContract.reviewOwnerProperty, _owner, None),
        Property(AiResultEvaluator.propertyName, _evaluator, None)) ++
        Option.when(attachVerifier)(Property(_admitted_text, _verifier, None))
      runner.generateRecord(AiRecordRequest(s"$work. A large file hides the required value.", schema,
        metadata = metadata ++ overrideMetadata, properties = properties))(using context)
    }
  }

  private def _with_fixture(work: String, permission: WorkspacePermission, grantprogram: Boolean = true,
      configuration: Option[ResolvedConfiguration] = None)(body: Fixture => Unit): Unit = {
    val root = Files.createTempDirectory("claude-file-work-order-").toRealPath()
    val candidate = Files.createDirectory(root.resolve("candidate"))
    val source = Files.writeString(Files.createDirectory(candidate.resolve("src")).resolve("example.json"),
      """{"value":"unrepaired"}""")
    val evidence = Files.writeString(Files.createDirectory(candidate.resolve("task")).resolve("evidence.txt"),
      ("x" * 2250000) + _marker)
    val diff = Files.writeString(candidate.resolve("task/change.diff"), "+ fixture diff")
    val unissued = Files.writeString(candidate.resolve("unissued.txt"), "outside selection")
    val outside = Files.writeString(root.resolve("outside.txt"), "outside workspace")
    Files.createSymbolicLink(candidate.resolve("linked.txt"), outside)
    val fake = root.resolve("claude")
    Using.resource(getClass.getResourceAsStream("/claude-file-work-order-fixture.py"))(stream => Files.copy(stream, fake))
    fake.toFile.setExecutable(true) shouldBe true
    val bridge = root.resolve("textus-ai-claude-work-order")
    Using.resource(getClass.getResourceAsStream("/META-INF/textus-ai-runtime/textus-ai-claude-work-order"))(
      stream => Files.copy(stream, bridge))
    bridge.toFile.setExecutable(true) shouldBe true
    val driver = new LocalProcessExecutionDriver()
    try {
      val owner = ComponentId("org.goldenport.spec.ClaudeWorkOrder")
      val component = Component.create(owner.name, owner, ComponentInstanceId.default(owner), Protocol.empty)
      val home = Files.createDirectory(root.resolve("home"))
      val plan = _plan(owner, candidate, permission, bridge, fake, home, grantprogram)
      val base = ExecutionContext.create()
      GlobalContext.set(GlobalContext(WorkAreaSpace.create(RuntimeConfig.default)))
      val global = GlobalRuntimeContext.create("claude-file-spec", RuntimeConfig.default,
        ResolvedConfiguration(Configuration.empty, ConfigurationTrace.empty), base.observability, AliasResolver.empty,
        processdriver = Some(driver), processadmission = Some(plan.admission), workspaceAdmission = plan.workspaceAdmissionOption)
      val scope = Component.Context(owner.name, global, component, ComponentOrigin.Unknown)
      lazy val context: ExecutionContext = ExecutionContext.withRuntimeContext(base, runtime).withScope(scope)
      lazy val uow = new UnitOfWork(context)
      lazy val runtime: RuntimeContext = new RuntimeContext(
        core = RuntimeContext.core(name = "claude-file-spec", parent = Some(scope), observabilitycontext = base.observability),
        unitofworksupplier = () => uow,
        unitofworkinterpreterfn = new (UnitOfWorkOp ~> Consequence) {
          def apply[A](operation: UnitOfWorkOp[A]): Consequence[A] = new UnitOfWorkInterpreter(uow).interpret(operation)
        },
        commitaction = _ => (), abortaction = _ => (), disposeaction = _ => (), token = "claude-file-spec")
      val runner = new TextusAiRunner(new TextusAiRunnerProvider(component, configuration = configuration), SpiSelection())
      body(new Fixture(source, evidence, diff, unissued, work, context, runner))
    } finally driver.close()
  }

  private def _plan(owner: ComponentId, candidate: Path, permission: WorkspacePermission,
      bridge: Path, fake: Path, home: Path, grantprogram: Boolean): RuntimeProcessExecutionPlan = {
    val template = Using.resource(getClass.getResourceAsStream(
      "/META-INF/textus-ai-runtime/claude-work-order-programs.json"))(stream =>
      new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8))
    val programs = parse(template).toOption.get.asArray.get.map { program =>
      val arguments = program.hcursor.get[Vector[String]]("fixedArguments").toOption.get.updated(1, fake.toString)
      val limits = program.hcursor.downField("limits")
      val levels = Vector("low", "medium", "high") ++ Option.when(arguments.last == "opus")("max")
      val templates = levels.map(level => Vector("--effort", level).map(value => Json.obj("literal" -> Json.fromString(value))))
      program.hcursor.get[Vector[Vector[Json]]]("argumentTemplates") shouldBe Right(templates)
      limits.get[Int]("argumentCount") shouldBe Right(arguments.size + 2)
      limits.get[Long]("argumentBytes").toOption.get should be >=
        (arguments ++ Vector("--effort", "medium")).map(_.getBytes(java.nio.charset.StandardCharsets.UTF_8).length.toLong).sum
      program.mapObject(_.add("executable", Json.fromString(bridge.toString))
        .add("fixedArguments", Json.fromValues(arguments.map(Json.fromString)))
        .add("environment", Json.obj("HOME" -> Json.fromString(home.toString), "USER" -> Json.fromString("fixture"),
          "PATH" -> Json.fromString("/usr/bin:/bin"))))
    }
    val capabilities = programs.map(_.hcursor.downField("capability").focus.get)
    val grant = Json.obj("componentId" -> Json.fromString(owner.name), "capabilities" -> Json.fromValues(capabilities))
    val workspace = Json.obj("identity" -> Json.fromString(_workspace.value), "root" -> Json.fromString(candidate.toString))
    val workspacegrant = Json.obj("componentId" -> Json.fromString(owner.name), "workspaceId" -> Json.fromString(_workspace.value),
      "access" -> Json.fromString(if (permission == WorkspacePermission.Manage) "manage" else "read-only"))
    val json = Json.obj("schema" -> Json.fromString(RuntimeProcessExecutionPlanCodec.SCHEMA_V2),
      "programs" -> Json.fromValues(programs), "grants" -> (if (grantprogram) Json.arr(grant) else Json.arr()), "workspaces" -> Json.arr(workspace),
      "workspaceGrants" -> Json.arr(workspacegrant), "sbtPrograms" -> Json.arr())
    RuntimeProcessExecutionPlanCodec.decode(ConfigurationValue.StringValue(json.noSpaces)).TAKE
  }
}
