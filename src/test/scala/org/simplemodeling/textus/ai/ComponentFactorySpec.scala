package org.simplemodeling.textus.ai

import cats.~>
import org.goldenport.Consequence
import org.goldenport.observation.{Cause, Descriptor, Taxonomy}
import org.goldenport.protocol.Protocol
import org.goldenport.cncf.component.{Component, ComponentCreate, ComponentDescriptor, ComponentId, ComponentInit, ComponentInstanceId, ComponentInstanceMetadata, ComponentOrigin}
import org.goldenport.cncf.admission.ConcurrencyScopeId
import org.goldenport.cncf.config.{ComponentParameterProvenance, RuntimeConfig}
import org.goldenport.cncf.context.{ExecutionContext, GlobalContext, RuntimeContext, ScopeContext, ScopeKind}
import org.goldenport.cncf.mcp.client.McpClientSocket
import org.goldenport.cncf.processexecution.{LocalProcessExecutionDriver, ProcessArtifactName, ProcessCapabilityId, ProcessExecutionAdmission, ProcessExecutionInputFile, ProcessExecutionRequest, WorkAreaRelativePath}
import org.goldenport.cncf.spi.{SpiContract, SpiResolver, SpiSelection}
import org.goldenport.cncf.subsystem.{GenericSubsystemDescriptor, Subsystem}
import org.goldenport.cncf.unitofwork.{UnitOfWork, UnitOfWorkInterpreter, UnitOfWorkOp}
import org.goldenport.cncf.workarea.WorkAreaSpace
import org.goldenport.configuration.{Configuration, ConfigurationOrigin, ConfigurationResolution, ConfigurationTrace, ResolvedConfiguration}
import org.goldenport.configuration.ConfigurationValue
import org.goldenport.cncf.spi.ai.runner.{AiChatRequest, AiGenerateRequest, AiManagedExecutionMetadata, AiMessage, AiRecordRequest, AiRunner, AiRunnerApplicationPurpose, AiRunnerApplicationPurposePolicy, AiRunnerApplicationPurposeRegistration, AiRunnerRequirement}
import org.goldenport.record.Record
import org.simplemodeling.textus.ai.provider.codex.CodexRuntimeConfig
import org.simplemodeling.textus.ai.runtime.{AiApplicationPurposeCatalog, AiProfileConfig, TextusAiRunnerProvider}
import org.scalatest.GivenWhenThen
import org.scalatest.OptionValues
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/*
 * @since   Jul. 16, 2026
 *  version Jul. 26, 2026
 *  version Aug.  8, 2026
 *  version Oct. 11, 2026
 * @version Dec. 13, 2026
 * @author  ASAMI, Tomoharu
 */
final class ComponentFactorySpec
  extends AnyWordSpec
  with Matchers
  with GivenWhenThen
  with OptionValues {
  private def _host_evidence_value(document: io.circe.Json): ConfigurationValue = {
    val key = "textus.ai.bounded-task.openai-host-evidence"
    org.goldenport.configuration.source.file.ConfigTextDecoder
      .decode("config.json", io.circe.Json.obj(key -> document).noSpaces).toOption.value.values(key)
  }

  private def _metadata(example: String) = afterWord(
    s"in spec:phase-56-component-identity-project-contract, example:$example, rules:CID07-R1, phase:56, slice:CID-07C"
  )

  private def _example(example: String, title: String)(body: => Any): Unit =
    s"$example $title" must _metadata(example) {
      title in body
    }

  "ComponentFactory" should {
    "discover per-host routing timeout overrides through the normal launcher configuration" in {
      import java.nio.file.Files
      import org.goldenport.cncf.cli.AiRoutingHomeFixture
      import org.simplemodeling.textus.ai.runtime.AiBoundedRecordBinding
      import scala.jdk.CollectionConverters.*

      Given("isolated Mini and Air Homes with ordinary JSON settings and separate HOCON timeouts")
      val root = Files.createTempDirectory("textus-routing-home")
      try {
        val cwd = Files.createDirectory(root.resolve("cwd"))
        val cases = Vector(
          ("mini-full", "", "", Vector(90000L, 60000L, 60000L), 240000L, 90000L),
          ("mini-api", "", "", Vector(60000L, 60000L), 240000L, 0L),
          ("mini-local", "", "", Vector(90000L), 240000L, 90000L),
          ("mini-full", "local-seconds = 95", "", Vector(95000L, 60000L, 60000L), 240000L, 95000L),
          ("air-full", "daily-seconds = 43\ncredit-seconds = 51\ntotal-seconds = 205",
            ""","textus.ai.gemma.timeout-seconds":80""", Vector(90000L, 43000L, 51000L), 205000L, 80000L)
        )
        cases.zipWithIndex.foreach { case ((profile, overrides, caps, routes, total, localbinding), index) =>
          val home = root.resolve(s"home-$index")
          val settings = Files.createDirectories(home.resolve(".textus"))
          Files.writeString(settings.resolve("config.json"), s"""{"textus.ai.profile":"$profile",
            "textus.ai.bounded-task.openai":false,"textus.ai.gemma.endpoint":"http://127.0.0.1:11434"$caps}""")
          val conf = settings.resolve("config.conf")
          if (overrides.nonEmpty) Files.writeString(conf, s"textus.ai.routing.timeout {\n$overrides\n}\n")

          When("the launcher resolves each Home and the component constructs the bounded routes")
          val subsystem = new Subsystem("routing-timeout-fixture", configuration = AiRoutingHomeFixture.resolve(home, cwd))
          try {
            val component = new ComponentFactory().createPrimaryC(ComponentCreate(subsystem, ComponentOrigin.Main)).TAKE
            val plan = component.port.get[AiBoundedRecordBinding].value
            val selected = plan.genericRoutes.value
            Then("per-route overrides, defaults and an explicit binding maximum coexist")
            selected.map(_.timeoutMillis) shouldBe routes
            plan.routeTotalTimeoutMillis shouldBe Some(total)
            selected.find(_.kind.wire == "local-ollama").foreach(_.binding.limits.maxLatencyMillis shouldBe localbinding)
          } finally subsystem.shutdownC()

          When("the same Home explicitly supplies a malformed timeout")
          Vector("0", "-1", "1.5", "[3]", "\"forever\"").foreach { malformed =>
            Files.writeString(conf, s"textus.ai.routing.timeout.daily-seconds = $malformed\n")
            val invalid = new Subsystem("invalid-routing-timeout", configuration = AiRoutingHomeFixture.resolve(home, cwd))
            try {
              Then("initialization reports the invalid field")
              new ComponentFactory().createPrimaryC(ComponentCreate(invalid, ComponentOrigin.Main)) match {
                case Consequence.Failure(conclusion) => conclusion.display should include ("textus.ai.routing.timeout.daily-seconds")
                case Consequence.Success(_) => fail("Invalid routing timeout was accepted")
              }
            } finally invalid.shutdownC()
          }
        }
      } finally {
        scala.util.Using.resource(Files.walk(root)) { paths =>
          paths.iterator().asScala.toVector.reverse.foreach(Files.deleteIfExists)
        }
      }
    }

    "reject missing configuration for enabled routes without making provider calls" in {
      import ConfigurationValue.*
      Given("explicit API and local LLM flags without all required static settings")
      val apikey = "textus.ai.bounded-task.openai"
      val localkey = "textus.ai.bounded-task.local-ollama"
      val connection = Map(apikey -> BooleanValue(true), "textus.ai.openai.api-key" -> StringValue("fixture-only"),
        "textus.ai.openai.model" -> StringValue("gpt-5.6-terra"))
      val allocation = """{"organization":"org-fixture","project":"project-fixture","origin":"https://api.openai.com",
        "model":"gpt-5.6-terra","modelPool":"openai-daily-group-2","inputTokenCeiling":1050000,"maxOutputTokens":32,
        "fullCostMicros":6000000,"daily":{"day":"2026-12-02","limitTokens":10000000,
        "validFrom":"2026-12-02T00:00:00Z","expiresAt":"2026-12-03T00:00:00Z","provenance":"fixture"}}"""
      val monthlyOnly = """{"organization":"org-fixture","project":"project-fixture","origin":"https://api.openai.com",
        "model":"gpt-5.6-terra","modelPool":"openai-daily-group-2","inputTokenCeiling":1050000,"maxOutputTokens":32,
        "fullCostMicros":6000000,"credit":{"allocationId":"credit-fixture","limitMicros":6000000,
        "validFrom":"2026-12-02T00:00:00Z","expiresAt":"2026-12-03T00:00:00Z","provenance":"fixture"},
        "sizing":{"model":"gpt-5.6-terra","format":"chat-completions-bounded-record-v1",
        "tokensPerByte":1,"overheadTokens":100,"provenance":"fixture"}}"""
      val monthlyLegacy = connection ++ Map("textus.ai.openai.organization" -> StringValue("org-fixture"),
        "textus.ai.openai.project" -> StringValue("project-fixture"),
        "textus.ai.bounded-task.openai-allocation" -> StringValue(monthlyOnly))
      val cases = Vector(
        (Map(apikey -> BooleanValue(true)), "textus.ai.openai.api-key"),
        (connection, "textus.ai.bounded-task.openai-groups"),
        (connection + ("textus.ai.openai.endpoint" -> StringValue("https://invalid host")), "valid HTTPS endpoint"),
        (connection + ("textus.ai.bounded-task.openai-groups" -> StringValue("{}")), "Invalid textus.ai.bounded-task.openai-groups"),
        (connection + ("textus.ai.bounded-task.openai-allocation" -> StringValue(allocation)), "requires sizing"),
        (monthlyLegacy, "Invalid textus.ai.bounded-task.openai-allocation"),
        (Map(localkey -> BooleanValue(true), "textus.ai.gemma.endpoint" -> StringValue("http://invalid host")), "textus.ai.gemma.endpoint"),
        (Map(localkey -> BooleanValue(true), "textus.ai.gemma.endpoint" -> StringValue("http://example.test:11434")), "textus.ai.gemma.endpoint"))
      When("each configuration is initialized through the normal component factory")
      Then("the missing or invalid requirement is a configuration error without credential content")
      cases.foreach { (values, expected) =>
        val subsystem = new Subsystem("missing-provider-configuration",
          configuration = ResolvedConfiguration(Configuration(values), ConfigurationTrace.empty))
        try new ComponentFactory().createPrimaryC(ComponentCreate(subsystem, ComponentOrigin.Main)) match {
          case Consequence.Failure(conclusion) =>
            conclusion.display should include (expected)
            conclusion.display should not include ("fixture-only")
          case Consequence.Success(_) => fail(s"Expected a configuration error for $expected")
        } finally subsystem.shutdownC()
      }
      And("disabled providers and valid local defaults initialize normally")
      Vector(Map(apikey -> BooleanValue(false), localkey -> BooleanValue(false)),
        Map(localkey -> BooleanValue(true))).foreach { values =>
        val subsystem = new Subsystem("valid-provider-configuration",
          configuration = ResolvedConfiguration(Configuration(values), ConfigurationTrace.empty))
        try new ComponentFactory().createPrimaryC(ComponentCreate(subsystem, ComponentOrigin.Main)).isSuccess shouldBe true
        finally subsystem.shutdownC()
      }
      And("an ordinary allowance alone cannot supply a grouped provider-routing contract")
      import org.simplemodeling.textus.ai.provider.openai.{OpenAiCreditGrant, OpenAiCreditGrantVerifier, OpenAiRequestSizingVerifier, OpenAiRuntimeConfig, OpenAiTaskAllowanceAuthority}
      import org.simplemodeling.textus.ai.runtime.{AiTaskAllowance, AiTaskCandidate, AiTaskRequest}
      val authority = new OpenAiTaskAllowanceAuthority {
        override val connection = OpenAiRuntimeConfig(endpoint = java.net.URI.create("https://api.openai.com"),
          apiKey = "fixture-only", model = "gpt-5.6-terra")
        override def assess(request: AiTaskRequest, deadlineNanos: Long): Option[AiTaskCandidate] =
          fail("Runner selection must not assess allowance")
        override def reserve(request: AiTaskRequest, candidate: AiTaskCandidate, deadlineNanos: Long)
            : Either[String, AiTaskAllowance] = fail("Runner selection must not reserve allowance")
      }
      val creditVerifier = new OpenAiCreditGrantVerifier {
        def verify(grant: OpenAiCreditGrant): Boolean = fail("Runner selection must not read a credit grant")
      }
      val sizingVerifier = new OpenAiRequestSizingVerifier {
        def verify(endpoint: String, model: String, format: String, tokensPerByte: Long,
            overheadTokens: Long, provenance: String): Boolean = fail("Runner selection must not size a request")
      }
      val withoutSizing = io.circe.parser.parse(monthlyOnly).toOption.value.mapObject(_.remove("sizing")).noSpaces
      val profile = Map("textus.ai.profile" -> StringValue("mini-api"))
      val routingCases = Vector(
        (Map(apikey -> BooleanValue(true)) ++ profile, false),
        (monthlyLegacy ++ profile + ("textus.ai.bounded-task.openai-allocation" -> StringValue(withoutSizing)), false),
        (monthlyLegacy ++ profile, true))
      routingCases.foreach { (values, available) =>
        val subsystem = new Subsystem("legacy-allowance-migration", configuration = ResolvedConfiguration(
          Configuration(values), ConfigurationTrace.empty))
        try {
          val factory = new ComponentFactory {
            override protected def create_Component(params: ComponentCreate): Component = {
              val component = super.create_Component(params)
              component.withPort(Component.Port.input(authority, creditVerifier, sizingVerifier).orElse(component.port))
            }
          }
          val component = factory.createPrimaryC(ComponentCreate(subsystem, ComponentOrigin.Main)).toOption.value
          given ExecutionContext = ExecutionContext.create()
          val provider = component.port.get[TextusAiRunnerProvider].value
          provider.supports(SpiContract("textus-ai.provider-routing.v1", classOf[AiRunner]), SpiSelection()) shouldBe available
        } finally subsystem.shutdownC()
      }
    }

    "publish the provider ping operation through the normal component command table" in {
      import org.goldenport.protocol.{Argument, Request}
      Given("the normal component factory without live provider configuration")
      val subsystem = new Subsystem("provider-ping-fixture",
        configuration = ResolvedConfiguration(Configuration.empty, ConfigurationTrace.empty))
      try {
        val component = new ComponentFactory().createPrimaryC(ComponentCreate(subsystem, ComponentOrigin.Main)).toOption.value
        val service = component.core.protocol.services.services.find(_.name == "Diagnostics").value
        val ping = service.operations.operations.toVector.find(_.name == "ping").value
        def _request_(targets: String*) = Request(Some(org.simplemodeling.textus.airuntime.AiRuntimeComponent.name),
          Some(service.name), ping.name,
          targets.toList.map(value => Argument("target", value)), Nil, Nil)
        When("the installed command definition parses the diagnostic selection")
        val selected = ping.createOperationRequest(_request_("local"))
        Then("one explicit target is required and a catch-all cannot route inference")
        selected.isSuccess shouldBe true
        ping.createOperationRequest(_request_("api-daily-1m")).isSuccess shouldBe true
        ping.createOperationRequest(_request_("api-daily-10m")).isSuccess shouldBe true
        Vector("api-free-daily-1m-status", "api-free-daily-10m-status", "api-free-monthly-status", "api-credit")
          .foreach(target => ping.createOperationRequest(_request_(target)).isSuccess shouldBe true)
        ping.createOperationRequest(_request_("all")).isSuccess shouldBe false
        ping.createOperationRequest(_request_("local", "api-daily")).isSuccess shouldBe false
      } finally subsystem.shutdownC()
    }

    "install independent local phase route profiles without provider calls" in {
      import org.simplemodeling.textus.ai.runtime.{AiBoundedRecordBinding, AiTaskDeadline, AiTaskPackage, AiTaskRequest}
      def profile(model: String, think: String, kinds: String): String =
        s"""{"localModels":[{"model":"$model","think":$think,"workKinds":[$kinds],"reasoning":["simple-work"],"capabilities":["structured-record"],"maxInputBytes":10000}],"routeTimeoutMillis":{"local":30000,"daily":30000,"monthly":30000}}"""
      val cases = Vector(("gpt-oss:20b", "\"low\"", "\"independent-review\"", "independent-review"),
        ("qwen3.5:4b", "false", "\"classification\"", "classification"))
      cases.foreach { case (model, think, kinds, kind) =>
        val settings = Map("textus.ai.bounded-task.provider-routing" -> profile(model, think, kinds),
          "textus.ai.bounded-task.phase-25.4-routing" -> "{}",
          "textus.ai.profile" -> "openai",
          "textus.ai.gemma.endpoint" -> "http://127.0.0.1:11434")
        val config = ResolvedConfiguration(Configuration(settings.map { case (k, v) => k -> ConfigurationValue.StringValue(v) }), ConfigurationTrace.empty)
        val subsystem = new Subsystem("phase-local-fixture", configuration = config)
        try {
          val component = new ComponentFactory().createPrimaryC(ComponentCreate(subsystem, ComponentOrigin.Main)).toOption.value
          val routes = component.port.get[AiBoundedRecordBinding].value.genericRoutes.value
          routes.map(_.kind.wire) shouldBe Vector("local-ollama", "openai-daily", "openai-complimentary-monthly")
          given ExecutionContext = ExecutionContext.create()
          val provider = component.port.get[TextusAiRunnerProvider].value
          val contract = SpiContract("textus-ai.provider-routing.v1", classOf[AiRunner])
          provider.supports(contract, SpiSelection()) shouldBe true
          provider.provide(contract, SpiSelection()).isSuccess shouldBe true
          val request = AiTaskRequest("local-fixture", kind, AiTaskPackage("ref", "fixture", "input"),
            "{}", Set("structured-record"), Set.empty, "simple-work", 5000L, 0L, true, false)
          routes.head.binding.prepare(request, AiTaskDeadline.after(System.nanoTime(), 5000L)).toOption.value._1.map(_.model) shouldBe Vector(model)
          if (model == "qwen3.5:4b")
            routes.head.binding.prepare(request.copy(kind = "program-repair"), AiTaskDeadline.after(System.nanoTime(), 5000L)).isSuccess shouldBe false
        } finally subsystem.shutdownC()
      }
    }

    "install hidden host routes without letting legacy settings override local-only profiles" in {
      import org.simplemodeling.textus.ai.runtime.{AiBoundedRecordBinding, AiTaskDeadline, AiTaskPackage, AiTaskRequest}
      Given("an explicitly selected host profile and incompatible legacy phase configuration")
      val expected = Vector(
        ("mini-local", Some("gpt-oss:20b"), "independent-review", Vector("local-ollama")),
        ("mini-full", Some("gpt-oss:20b"), "independent-review",
          Vector("local-ollama", "openai-daily", "openai-complimentary-monthly")),
        ("mini-api", None, "independent-review", Vector("openai-daily", "openai-complimentary-monthly")),
        ("air-full", Some("qwen3.5:4b"), "classification",
          Vector("local-ollama", "openai-daily", "openai-complimentary-monthly")),
        ("air-local-claude", Some("qwen3.5:4b"), "classification", Vector("local-ollama"))
      )
      expected.foreach { case (profile, model, kind, order) =>
        val air = Set("air-full", "air-local-claude")(profile)
        val connection = if (air) Map(
          "textus.ai.openai.api-key" -> "offline-fixture-key",
          "textus.ai.openai.model" -> "gpt-6.2-sol",
          "textus.ai.openai.organization" -> "org-offline-fixture",
          "textus.ai.openai.project" -> "proj_offline_fixture"
        ) else Map.empty[String, String]
        val retainedcredit = Option.when(profile == "air-local-claude")(
          "textus.ai.bounded-task.openai-credit-mode" -> "prepaid-no-auto-recharge")
        val settings = (connection ++ Map(
          "textus.ai.profile" -> profile,
          "textus.ai.bounded-task.phase-25.4-routing" -> """{"localModels":[]}""",
          "textus.ai.bounded-task.openai" -> Set("mini-local", "air-local-claude")(profile).toString,
          "textus.ai.bounded-task.local-ollama" -> "true",
          "textus.ai.gemma.endpoint" -> "http://127.0.0.1:11434"
        ) ++ retainedcredit).map { case (key, value) => key -> ConfigurationValue.StringValue(value) }
        val home = java.nio.file.Path.of(System.getProperty("user.home"), ".textus", "config.json").toString
        val trace = if (air) ConfigurationTrace(settings.map { (key, value) =>
          key -> ConfigurationResolution(key, value, ConfigurationOrigin.Home, Nil, Some("file"), Some(home))
        }) else ConfigurationTrace.empty
        val config = ResolvedConfiguration(Configuration(settings), trace)
        val subsystem = new Subsystem("hidden-route-fixture", configuration = config)
        try {
          When("the normal component factory constructs the bounded route")
          val component = new ComponentFactory().createPrimaryC(ComponentCreate(subsystem, ComponentOrigin.Main)).toOption.value
          given ExecutionContext = ExecutionContext.create()
          val provider = component.port.get[TextusAiRunnerProvider].value
          val contract = SpiContract("textus-ai.provider-routing.v1", classOf[AiRunner])
          provider.supports(contract, SpiSelection()) shouldBe model.nonEmpty
          provider.provide(contract, SpiSelection()).isSuccess shouldBe model.nonEmpty
          val binding = component.port.get[AiBoundedRecordBinding].value
          val routes = binding.genericRoutes.value
          Then("the profiles expose the selected model and ordered routes through typed dispatch only")
          if (air) {
            val explicitopenai = SpiSelection(provider = Some("openai"))
            provider.generateService(explicitopenai).isSuccess shouldBe (profile == "air-full")
            provider.chatService(explicitopenai).isSuccess shouldBe (profile == "air-full")
            if (profile == "air-local-claude")
              component.port.get[org.simplemodeling.textus.ai.provider.openai.OpenAiDailyMachineLedger] shouldBe None
          }
          routes.map(_.kind.wire) shouldBe order
          val request = AiTaskRequest("hidden-fixture", kind, AiTaskPackage("ref", "fixture", "input"),
            "{}", Set("structured-record"), Set.empty, "simple-work", 5000L, 0L, true, false)
          val deadline = AiTaskDeadline.after(System.nanoTime(), 5000L)
          val local = routes.find(_.kind.wire == "local-ollama")
          val candidates = local.toVector.flatMap(_.binding.prepare(request, deadline).toOption.value._1)
          candidates.map(_.model) shouldBe model.toVector
          binding.prepare(request, deadline).isSuccess shouldBe false
          if (Set("air-full", "air-local-claude")(profile))
            local.value.binding.prepare(request.copy(kind = "program-repair"), deadline).isSuccess shouldBe false
        } finally subsystem.shutdownC()
      }
    }

    "register host evidence verifiers from a home file and preserve explicit port precedence" in {
      Given("a structured evidence property attributed to the Home configuration file")
      import org.simplemodeling.textus.ai.provider.openai.{OpenAiGroupAllocationVerifier, OpenAiRequestSizingVerifier}
      val key = "textus.ai.bounded-task.openai-host-evidence"
      val value = _host_evidence_value(io.circe.Json.obj("version" -> io.circe.Json.fromInt(1),
        "groups" -> io.circe.Json.arr(), "sizing" -> io.circe.Json.arr()))
      val source = java.nio.file.Path.of(System.getProperty("user.home"), ".textus", "config.json").toString
      val trace = ConfigurationTrace(Map(key -> ConfigurationResolution(key, value, ConfigurationOrigin.Home,
        Nil, Some("file"), Some(source))))
      val config = ResolvedConfiguration(Configuration(Map(key -> value)), trace)
      val subsystem = new Subsystem("host-evidence-fixture", configuration = config)
      try {
        When("the component factory installs the host evidence")
        val component = new ComponentFactory().createPrimaryC(ComponentCreate(subsystem, ComponentOrigin.Main)).toOption.value
        Then("both evidence capabilities are installed and an explicit verifier retains precedence")
        component.port.get[OpenAiGroupAllocationVerifier] should not be empty
        component.port.get[OpenAiRequestSizingVerifier] should not be empty
        val explicit = new OpenAiRequestSizingVerifier {
          def verify(endpoint: String, model: String, format: String, tokensPerByte: Long,
            overheadTokens: Long, provenance: String): Boolean = false
        }
        component.withPort(Component.Port.input(explicit).orElse(component.port))
        component.port.get[OpenAiRequestSizingVerifier].value should be theSameInstanceAs explicit
      } finally subsystem.shutdownC()
    }
    "resolve group verifiers installed after factory creation on every prepare" in {
      Given("a component with structured Home evidence and a verifier installed after factory creation")
      import java.time.{Instant, LocalDate, ZoneOffset}
      import io.circe.Json
      import org.goldenport.cncf.http.UrlConnectionHttpDriver
      import org.simplemodeling.textus.ai.provider.openai.{OpenAiGroupAllocationVerifier, OpenAiRequestSizingVerifier}
      import org.simplemodeling.textus.ai.runtime.{AiBoundedRecordBinding, AiTaskDeadline, AiTaskPackage, AiTaskRequest}

      val now = Instant.now()
      def group(model: String, pool: String): Json = Json.obj(
        "organization" -> Json.fromString("org-fixture"), "project" -> Json.fromString("proj-fixture"),
        "origin" -> Json.fromString("https://api.openai.com"), "model" -> Json.fromString(model),
        "modelPool" -> Json.fromString(pool), "inputTokenCeiling" -> Json.fromLong(100000),
        "maxOutputTokens" -> Json.fromInt(32), "reviewMaxOutputTokens" -> Json.fromInt(32),
        "repairMaxOutputTokens" -> Json.fromInt(32), "fullCostMicros" -> Json.fromLong(1000),
        "daily" -> Json.obj("day" -> Json.fromString(now.atZone(ZoneOffset.UTC).toLocalDate.toString),
          "limitTokens" -> Json.fromLong(1000000), "validFrom" -> Json.fromString(now.minusSeconds(60).toString),
          "expiresAt" -> Json.fromString(now.plusSeconds(300).toString), "provenance" -> Json.fromString("allocation"),
          "externalTokens" -> Json.fromLong(0), "externalProvenance" -> Json.fromString("external")),
        "sizing" -> Json.obj("model" -> Json.fromString(model),
          "format" -> Json.fromString("chat-completions-bounded-record-v1"),
          "tokensPerByte" -> Json.fromLong(1), "overheadTokens" -> Json.fromLong(100),
          "provenance" -> Json.fromString("sizing")))
      val declarations = Vector(group("gpt-5.6-sol", "openai-daily-group-1"),
        group("gpt-5.6-terra", "openai-daily-group-2"))
      val raw = Json.fromValues(declarations).noSpaces
      val settings = Map("textus.ai.bounded-task.openai" -> "true", "textus.ai.openai.api-key" -> "fixture",
        "textus.ai.openai.model" -> "gpt-5.6-terra", "textus.ai.bounded-task.openai-groups" -> raw)
      val key = "textus.ai.bounded-task.openai-host-evidence"
      val verifiedgroups = declarations.map { declaration =>
        val identity = declaration.asObject.value.toVector.filter { case (key, _) =>
          Set("organization", "project", "model", "modelPool", "inputTokenCeiling", "maxOutputTokens").contains(key)
        }
        val daily = declaration.hcursor.downField("daily").focus.value.asObject.value.toVector.map {
          case ("provenance", value) => "allocationProvenance" -> value
          case other => other
        }
        Json.obj((identity ++ daily)*)
      }
      val evidence = _host_evidence_value(Json.obj("version" -> Json.fromInt(1),
        "groups" -> Json.fromValues(verifiedgroups), "sizing" -> Json.arr()))
      val source = java.nio.file.Path.of(System.getProperty("user.home"), ".textus", "config.json").toString
      val values = settings.map { case (k, v) => k -> ConfigurationValue.StringValue(v) } + (key -> evidence)
      val trace = ConfigurationTrace(Map(key -> ConfigurationResolution(key, evidence, ConfigurationOrigin.Home,
        Nil, Some("file"), Some(source))))
      val config = ResolvedConfiguration(Configuration(values), trace)
      val subsystem = new Subsystem("group-port-fixture", configuration = config)
      try {
        val component = new ComponentFactory().createPrimaryC(ComponentCreate(subsystem, ComponentOrigin.Main)).toOption.value
        val origin = "https://api.openai.com"
        val base = ExecutionContext.create()
        lazy val active: ExecutionContext = ExecutionContext.withRuntimeContext(base, runtime)
        lazy val unit = new UnitOfWork(active)
        lazy val runtime: RuntimeContext = new RuntimeContext(
          core = RuntimeContext.core("group-port-fixture", parent = Some(component.scopeContext),
            observabilitycontext = base.observability, httpdriveroption = Some(new UrlConnectionHttpDriver(origin))),
          unitofworksupplier = () => unit,
          unitofworkinterpreterfn = new (UnitOfWorkOp ~> Consequence) {
            override def apply[A](op: UnitOfWorkOp[A]): Consequence[A] = new UnitOfWorkInterpreter(unit).interpret(op)
          }, commitaction = _ => (), abortaction = _ => (), disposeaction = _ => (), token = "group-port-fixture")
        given ExecutionContext = active
        val binding = component.port.get[AiBoundedRecordBinding].value
        val request = AiTaskRequest("group-fixture", "review", AiTaskPackage("ref", "fixture", "hello"),
          "{}", Set("structured-record"), Set.empty, "standard", 10000L, 0L, true, false)
        def candidates = binding.prepare(request, AiTaskDeadline.after(System.nanoTime(), 10000L)).toOption.value._1
        When("the binding prepares the request before a current verifier is installed")
        val before = candidates
        Then("the unverified request has no candidates")
        before shouldBe empty
        var valid = false
        val verifier = new OpenAiGroupAllocationVerifier {
          def verify(organization: String, project: String, model: String, modelPool: String,
            day: LocalDate, limitTokens: Long, externalTokens: Long, validFrom: Instant, expiresAt: Instant,
            allocationProvenance: String, externalProvenance: String, inputTokenCeiling: Long,
            maxOutputTokens: Int): Boolean = valid
        }
        val sizing = new OpenAiRequestSizingVerifier {
          def verify(endpoint: String, model: String, format: String, tokensPerByte: Long,
            overheadTokens: Long, provenance: String): Boolean = true
        }
        component.withPort(Component.Port.input(verifier).orElse(Component.Port.input(sizing)).orElse(component.port))
        When("the newly installed verifier is initially invalid")
        val invalid = binding.prepare(request, AiTaskDeadline.after(System.nanoTime(), 10000L))
        Then("OpenAI preparation reports missing verified daily allowance")
        invalid match {
          case Consequence.Failure(conclusion) => conclusion.display should include ("OpenAI daily allowance is not configured for the current UTC day")
          case Consequence.Success(_) => fail("An invalid verifier must not prepare the daily route")
        }
        When("the installed verifier starts accepting the same request")
        valid = true
        val verified = candidates
        Then("a fresh prepare sees both verified model groups")
        verified.map(_.model).toSet shouldBe Set("gpt-5.6-sol", "gpt-5.6-terra")
      } finally subsystem.shutdownC()
    }

    "admit grouped requests only with independently trusted host evidence before dispatch" in {
      Given("independently assembled request policies and structured Home evidence")
      import java.time.{Instant, ZoneOffset}
      import io.circe.Json
      import org.goldenport.cncf.http.UrlConnectionHttpDriver
      import org.simplemodeling.textus.ai.runtime.{AiBoundedRecordBinding, AiGenericRoute, AiGenericRouteKind,
        AiProviderPing, AiTaskCandidate, AiTaskDeadline, AiTaskInvoker, AiTaskPackage, AiTaskRequest, AiTaskResult, AiTaskRunner}

      val now = Instant.now()
      val day = now.atZone(ZoneOffset.UTC).toLocalDate.toString
      val from = now.minusSeconds(60).toString
      val until = now.plusSeconds(300).toString
      val endpoint = "https://api.openai.com"
      val model = "gpt-5.6-sol"
      val format = "chat-completions-bounded-record-v1"
      // The request policy and the host's evidence are assembled independently.
      val group = Json.obj(
        "organization" -> Json.fromString("org-fixture"), "project" -> Json.fromString("proj-fixture"),
        "origin" -> Json.fromString(endpoint), "model" -> Json.fromString(model),
        "modelPool" -> Json.fromString("openai-daily-group-1"), "inputTokenCeiling" -> Json.fromLong(100000),
        "maxOutputTokens" -> Json.fromInt(32), "reviewMaxOutputTokens" -> Json.fromInt(32),
        "repairMaxOutputTokens" -> Json.fromInt(32), "fullCostMicros" -> Json.fromLong(1000),
        "daily" -> Json.obj("day" -> Json.fromString(day), "limitTokens" -> Json.fromLong(1000000),
          "validFrom" -> Json.fromString(from), "expiresAt" -> Json.fromString(until),
          "provenance" -> Json.fromString("allocation"), "externalTokens" -> Json.fromLong(25),
          "externalProvenance" -> Json.fromString("external-bound")),
        "sizing" -> Json.obj("model" -> Json.fromString(model), "format" -> Json.fromString(format),
          "tokensPerByte" -> Json.fromLong(1), "overheadTokens" -> Json.fromLong(100),
          "provenance" -> Json.fromString("sizing")))
      val hostGroup = Json.obj(
        "organization" -> Json.fromString("org-fixture"), "project" -> Json.fromString("proj-fixture"),
        "model" -> Json.fromString(model), "modelPool" -> Json.fromString("openai-daily-group-1"),
        "day" -> Json.fromString(day), "limitTokens" -> Json.fromLong(1000000),
        "externalTokens" -> Json.fromLong(25), "validFrom" -> Json.fromString(from),
        "expiresAt" -> Json.fromString(until), "allocationProvenance" -> Json.fromString("allocation"),
        "externalProvenance" -> Json.fromString("external-bound"), "inputTokenCeiling" -> Json.fromLong(100000),
        "maxOutputTokens" -> Json.fromInt(32))
      val hostSizing = Json.obj("endpoint" -> Json.fromString(endpoint), "model" -> Json.fromString(model),
        "format" -> Json.fromString(format), "tokensPerByte" -> Json.fromLong(1),
        "overheadTokens" -> Json.fromLong(100), "provenance" -> Json.fromString("sizing"),
        "validFrom" -> Json.fromString(from), "expiresAt" -> Json.fromString(until))
      val secondModel = "gpt-5.6-terra"
      val secondGroup = group.mapObject(_.add("model", Json.fromString(secondModel))
        .add("modelPool", Json.fromString("openai-daily-group-2"))
        .add("daily", group.hcursor.downField("daily").focus.get.mapObject(_.add("limitTokens", Json.fromLong(10000000L))))
        .add("sizing", group.hcursor.downField("sizing").focus.get.mapObject(_.add("model", Json.fromString(secondModel)))))
      val secondHostGroup = hostGroup.mapObject(_.add("model", Json.fromString(secondModel))
        .add("limitTokens", Json.fromLong(10000000L))
        .add("modelPool", Json.fromString("openai-daily-group-2")))
      val secondHostSizing = hostSizing.mapObject(_.add("model", Json.fromString(secondModel)))
      val key = "textus.ai.bounded-task.openai-host-evidence"
      val expired = Json.fromString(now.minusSeconds(1).toString)
      val previousday = Json.fromString(now.atZone(ZoneOffset.UTC).toLocalDate.minusDays(1).toString)
      val exhaustedexternal = Json.fromLong(1000000L)
      def _first_group_with_(field: String, value: Json): Json =
        group.mapObject(_.add("daily", group.hcursor.downField("daily").focus.value.mapObject(_.add(field, value))))
      val source = java.nio.file.Path.of(System.getProperty("user.home"), ".textus", "config.json").toString
      val request = AiTaskRequest("host-evidence", "review", AiTaskPackage("ref", "fixture", "hello"),
        "{}", Set("structured-record"), Set.empty, "standard", 10000L, 0L, true, false)

      def exercise(label: String, groups: Vector[Json], sizing: Vector[Json], origin: ConfigurationOrigin,
          present: Boolean, expected: Set[String]): Unit = {
        val evidence = _host_evidence_value(Json.obj("version" -> Json.fromInt(1),
          "groups" -> Json.fromValues(groups), "sizing" -> Json.fromValues(sizing)))
        val declarations = label match {
          case "stale-declaration" => Vector(_first_group_with_("expiresAt", expired), secondGroup)
          case "previous-day" => Vector(_first_group_with_("day", previousday), secondGroup)
          case "exhausted" => Vector(_first_group_with_("externalTokens", exhaustedexternal), secondGroup)
          case _ => Vector(group, secondGroup)
        }
        val configured = if (label == "no-configured-sizing") declarations.map(_.mapObject(_.remove("sizing")))
          else declarations
        val groupskey = "textus.ai.bounded-task.openai-groups"
        val sharekey = "textus.ai.bounded-task.openai-daily-machine-share-percent"
        val declarationssetting = label match {
          case "refresh-absent" => Map.empty[String, String]
          case "refresh-empty" | "refresh-unavailable" => Map(groupskey -> "[]")
          case _ => Map(groupskey -> Json.fromValues(configured).noSpaces)
        }
        val sharesetting = label match {
          case "machine-quarter" => Map(sharekey -> "25")
          case "machine-zero" => Map(sharekey -> "0")
          case "invalid-machine-share" => Map(sharekey -> "101")
          case _ => Map.empty[String, String]
        }
        val settings = (Map("textus.ai.bounded-task.openai" -> "true", "textus.ai.openai.api-key" -> "fixture",
          "textus.ai.openai.model" -> model) ++ declarationssetting ++ sharesetting)
          .map { case (k, v) => k -> ConfigurationValue.StringValue(v) }
        val values = if (present) settings + (key -> evidence) else settings
        val trace = if (present) ConfigurationTrace(Map(key -> ConfigurationResolution(key, evidence, origin,
          Nil, Some("file"), Some(source)))) else ConfigurationTrace.empty
        val subsystem = new Subsystem("host-admission-" + label, configuration = ResolvedConfiguration(Configuration(values), trace))
        var posts = 0
        try {
          When(s"the factory initializes the $label scenario")
          val created = new ComponentFactory().createPrimaryC(ComponentCreate(subsystem, ComponentOrigin.Main))
          Then("invalid declarations fail before dispatch and valid declarations retain verified routing")
          val configurationerror = label match {
            case "no-configured-sizing" => Some("declared sizing with a trusted sizing verifier")
            case "missing-group" | "stale-group" | "mismatched-group" | "refresh-unavailable" =>
              Some(s"daily setup for $day UTC could not be refreshed from verified evidence")
            case "invalid-machine-share" | "machine-quarter" | "machine-zero" => Some(s"$sharekey must be an integer from 0 to 100")
            case _ => Option.when(!present || origin != ConfigurationOrigin.Home)(key)
          }
          if (configurationerror.nonEmpty) {
            created match {
              case Consequence.Failure(conclusion) => conclusion.display should include (configurationerror.value)
              case Consequence.Success(_) => fail("Expected incomplete OpenAI configuration to fail")
            }
            posts shouldBe 0
            return
          }
          val component = created.toOption.value
          val base = ExecutionContext.create()
          lazy val active: ExecutionContext = ExecutionContext.withRuntimeContext(base, runtime)
          lazy val unit = new UnitOfWork(active)
          lazy val runtime: RuntimeContext = new RuntimeContext(
            core = RuntimeContext.core("host-admission-" + label, parent = Some(component.scopeContext),
              observabilitycontext = base.observability, httpdriveroption = Some(new UrlConnectionHttpDriver(endpoint))),
            unitofworksupplier = () => unit,
            unitofworkinterpreterfn = new (UnitOfWorkOp ~> Consequence) {
              def apply[A](op: UnitOfWorkOp[A]): Consequence[A] = op match {
                case UnitOfWorkOp.HttpPost(_, _, _, _) =>
                  posts += 1
                  Consequence.operationIllegal("fixture.no-dispatch", "Unexpected transport attempt")
                case _ => new UnitOfWorkInterpreter(unit).interpret(op)
              }
            }, commitaction = _ => (), abortaction = _ => (), disposeaction = _ => (), token = "host-admission-" + label)
          given ExecutionContext = active
          val binding = component.port.get[AiBoundedRecordBinding].value
          When("the verified runtime prepares the request before provider dispatch")
          val (candidates, invoker) = binding.prepare(request, AiTaskDeadline.after(System.nanoTime(), 10000L)).toOption.value
          Then("only independently verified models are eligible without a POST")
          withClue(label) {
            candidates.map(_.model).toSet shouldBe expected
            candidates.foreach(candidate => invoker.preflight(request, candidate).isRight shouldBe true)
            if (expected.isEmpty)
              AiTaskRunner.run(request, candidates, invoker).isInstanceOf[AiTaskResult.Declined] shouldBe true
            val inspected = new java.util.concurrent.atomic.AtomicReference(Set.empty[String])
            val inspect = new AiBoundedRecordBinding {
              val limits = binding.limits
              def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
                  : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = {
                inspected.set(binding.prepare(request, deadline).toOption.toVector.flatMap(_._1.map(_.model)).toSet)
                Consequence.operationIllegal("fixture.prepare-only", "No provider dispatch in selection fixture")
              }
            }
            val routes = AiProviderPing.Routes(
              () => Vector(AiGenericRoute(AiGenericRouteKind.VerifiedDaily, inspect, "openai", 2000L)),
              _ => Left("No credit observation in selection fixture"), (_, _) => Left("No daily status in selection fixture"))
            AiProviderPing.run(AiProviderPing.Target.DailyOneMillion, routes)
            inspected.get() shouldBe expected.intersect(Set(model))
            AiProviderPing.run(AiProviderPing.Target.DailyTenMillion, routes)
            inspected.get() shouldBe expected.intersect(Set(secondModel))
            if (Set("valid", "exhausted", "refresh-absent", "refresh-empty", "stale-declaration", "previous-day").contains(label)) {
              val fixtureparent = java.nio.file.Files.createDirectories(java.nio.file.Path.of("target", "test-work"))
              val fixturedirectory = java.nio.file.Files.createTempDirectory(fixtureparent, "daily-status-fixture-")
              val ledgerpath = fixturedirectory.resolve("ledger.db")
              val datastore = org.goldenport.cncf.datastore.sql.SqlDataStore.sqlite(ledgerpath.toString)
              try {
                active.dataStoreSpace.useDataStore(datastore)
                val statusroutes = component.port.get[AiProviderPing.Routes].value
                When("the runtime observes both daily pool balances")
                val first = AiProviderPing.run(AiProviderPing.Target.FreeDailyOneMillionStatus, statusroutes)
                val second = AiProviderPing.run(AiProviderPing.Target.FreeDailyTenMillionStatus, statusroutes)
                val expectedfirst = if (label == "exhausted") 0L else 899975L
                val expectedsecond = 8999975L
                Then("the balances preserve independently observed usage and the shared safety margin")
                first.hcursor.get[String]("status") shouldBe Right(if (expectedfirst == 0L) "exhausted" else "available")
                first.hcursor.get[Long]("remainingTokens") shouldBe Right(expectedfirst)
                second.hcursor.get[Long]("remainingTokens") shouldBe Right(expectedsecond)
              } finally {
                datastore.closeC()
                Vector(ledgerpath, ledgerpath.resolveSibling("ledger.db-wal"), ledgerpath.resolveSibling("ledger.db-shm"))
                  .foreach(java.nio.file.Files.deleteIfExists(_))
                java.nio.file.Files.deleteIfExists(fixturedirectory)
              }
            }
            posts shouldBe 0
          }
        } finally subsystem.shutdownC()
      }
      val both = Set(model, secondModel)
      val secondOnly = Set(secondModel)
      val none = Set.empty[String]
      val cases = Vector(
        ("valid", Vector(hostGroup, secondHostGroup), Vector(hostSizing, secondHostSizing), ConfigurationOrigin.Home, true, both),
        ("exhausted", Vector(hostGroup.mapObject(_.add("externalTokens", exhaustedexternal)), secondHostGroup), Vector(hostSizing, secondHostSizing), ConfigurationOrigin.Home, true, both),
        ("refresh-absent", Vector(hostGroup, secondHostGroup), Vector(hostSizing, secondHostSizing), ConfigurationOrigin.Home, true, both),
        ("refresh-empty", Vector(hostGroup, secondHostGroup), Vector(hostSizing, secondHostSizing), ConfigurationOrigin.Home, true, both),
        ("refresh-unavailable", Vector(hostGroup.mapObject(_.add("day", previousday)), secondHostGroup), Vector(hostSizing, secondHostSizing), ConfigurationOrigin.Home, true, none),
        ("machine-quarter", Vector(hostGroup, secondHostGroup), Vector(hostSizing, secondHostSizing), ConfigurationOrigin.Home, true, both),
        ("machine-zero", Vector(hostGroup, secondHostGroup), Vector(hostSizing, secondHostSizing), ConfigurationOrigin.Home, true, both),
        ("invalid-machine-share", Vector(hostGroup, secondHostGroup), Vector(hostSizing, secondHostSizing), ConfigurationOrigin.Home, true, none),
        ("no-configured-sizing", Vector(hostGroup, secondHostGroup), Vector(hostSizing, secondHostSizing), ConfigurationOrigin.Home, true, none),
        ("missing", Vector.empty[Json], Vector.empty[Json], ConfigurationOrigin.Home, false, none),
        ("missing-group", Vector(secondHostGroup), Vector(hostSizing, secondHostSizing), ConfigurationOrigin.Home, true, none),
        ("missing-sizing", Vector(hostGroup, secondHostGroup), Vector(secondHostSizing), ConfigurationOrigin.Home, true, secondOnly),
        ("stale-group", Vector(hostGroup.mapObject(_.add("expiresAt", expired)), secondHostGroup), Vector(hostSizing, secondHostSizing), ConfigurationOrigin.Home, true, none),
        ("stale-declaration", Vector(hostGroup, secondHostGroup), Vector(hostSizing, secondHostSizing), ConfigurationOrigin.Home, true, both),
        ("previous-day", Vector(hostGroup, secondHostGroup), Vector(hostSizing, secondHostSizing), ConfigurationOrigin.Home, true, both),
        ("stale-sizing", Vector(hostGroup, secondHostGroup), Vector(hostSizing.mapObject(_.add("expiresAt", expired)), secondHostSizing), ConfigurationOrigin.Home, true, secondOnly),
        ("mismatched-group", Vector(hostGroup.mapObject(_.add("externalTokens", Json.fromLong(24))), secondHostGroup), Vector(hostSizing, secondHostSizing), ConfigurationOrigin.Home, true, none),
        ("mismatched-sizing", Vector(hostGroup, secondHostGroup), Vector(hostSizing.mapObject(_.add("format", Json.fromString("other"))), secondHostSizing), ConfigurationOrigin.Home, true, secondOnly),
        ("untrusted", Vector(hostGroup, secondHostGroup), Vector(hostSizing, secondHostSizing), ConfigurationOrigin.Environment, true, none))
      cases.foreach { case (label, groups, sizing, origin, present, expected) =>
        exercise(label, groups, sizing, origin, present, expected)
      }
    }

    "resolve initialization profiles" which {
      _example("E1", "resolve the runtime-wide profile before constructing provider ports") {
        Given("a runtime-wide Textus AI profile and no component-instance setting")
        given ExecutionContext = ExecutionContext.create()
        val configuration = ResolvedConfiguration(
          Configuration(Map(
            "textus.ai.profile" -> ConfigurationValue.StringValue("gemini")
          )),
          ConfigurationTrace.empty
        )
        val subsystem = new Subsystem("textus-ai-initialization-runtime-default", configuration = configuration)

        When("the CNCF component initialization boundary creates Textus AI")
        val result = new ComponentFactory().createPrimaryC(
          ComponentCreate(subsystem, ComponentOrigin.Main)
        )

        Then("the resolved typed profile is used to construct the runtime provider")
        val component = result.toOption.value
        val resolution = component.initializationParameters
          .resolve(ComponentFactory.profileParameterKey)
          .toOption
          .value
        val provider = component.port.get[TextusAiRunnerProvider].value
        val contract = SpiContract("ai-runner", classOf[AiRunner])
        resolution.value shouldBe Some("gemini")
        resolution.provenance shouldBe ComponentParameterProvenance.RuntimeConfiguration
        provider.provide(contract, SpiSelection()).isFaillure shouldBe true
        provider.provide(contract, SpiSelection(provider = Some("gemma"))).isSuccess shouldBe true
      }

      _example("E2", "apply a component-instance profile over its packaged default") {
        Given("a packaged profile default and a named component-instance override")
        given ExecutionContext = ExecutionContext.create()
        val subsystem = new Subsystem(
          "textus-ai-initialization-instance-override",
          configuration = ResolvedConfiguration(Configuration.empty, ConfigurationTrace.empty)
        )
        val descriptor = ComponentDescriptor(
          componentName = Some("org.simplemodeling.textus.AiRuntime"),
          config = Map("textus.ai.profile" -> "gemma")
        )

        When("the named instance is initialized")
        val result = new ComponentFactory().createPrimaryC(ComponentCreate(
          subsystem,
          ComponentOrigin.Main,
          componentDescriptors = Vector(descriptor),
          instanceMetadata = Some(ComponentInstanceMetadata(
            "org.simplemodeling.textus.AiRuntime",
            "gemini-instance",
            Map("textus.ai.profile" -> "gemini")
          ))
        ))

        Then("provider construction uses the instance-selected profile")
        val component = result.toOption.value
        val resolution = component.initializationParameters
          .resolve(ComponentFactory.profileParameterKey)
          .toOption
          .value
        val provider = component.port.get[TextusAiRunnerProvider].value
        val contract = SpiContract("ai-runner", classOf[AiRunner])
        resolution.value shouldBe Some("gemini")
        resolution.provenance shouldBe ComponentParameterProvenance.SubsystemInstance
        provider.provide(contract, SpiSelection()).isFaillure shouldBe true
        provider.provide(contract, SpiSelection(provider = Some("gemma"))).isSuccess shouldBe true
      }

      _example("E3", "reject an invalid higher-precedence profile without falling back") {
        Given("a valid packaged default and an invalid named component-instance override")
        val subsystem = new Subsystem(
          "textus-ai-initialization-invalid-override",
          configuration = ResolvedConfiguration(Configuration.empty, ConfigurationTrace.empty)
        )
        val descriptor = ComponentDescriptor(
          componentName = Some("org.simplemodeling.textus.AiRuntime"),
          config = Map("textus.ai.profile" -> "gemma")
        )

        When("component initialization resolves the selected profile")
        val result = new ComponentFactory().createPrimaryC(ComponentCreate(
          subsystem,
          ComponentOrigin.Main,
          componentDescriptors = Vector(descriptor),
          instanceMetadata = Some(ComponentInstanceMetadata(
            "org.simplemodeling.textus.AiRuntime",
            "invalid-instance",
            Map("textus.ai.profile" -> "not-a-textus-ai-profile")
          ))
        ))

        Then("initialization fails instead of using the lower packaged default")
        result.isFaillure shouldBe true
      }

      _example("E4", "isolate profile resolution between named component instances") {
        Given("one Textus AI factory and two component instances with different profiles")
        given ExecutionContext = ExecutionContext.create()
        val subsystem = new Subsystem(
          "textus-ai-initialization-instance-isolation",
          configuration = ResolvedConfiguration(Configuration.empty, ConfigurationTrace.empty)
        )
        val factory = new ComponentFactory()
        def _create_(instance: String, profile: String) =
          factory.createPrimaryC(
            ComponentCreate(subsystem, ComponentOrigin.Main)
              .withInstanceMetadata(ComponentInstanceMetadata(
              "org.simplemodeling.textus.AiRuntime",
              instance,
              Map("textus.ai.profile" -> profile)
              ))
          )

        When("both instances are initialized independently")
        val gemma = _create_("gemma-instance", "gemma").toOption.value
        val gemini = _create_("gemini-instance", "gemini").toOption.value

        Then("each provider runtime retains only its resolved initialization profile")
        val contract = SpiContract("ai-runner", classOf[AiRunner])
        val gemmaprovider = gemma.port.get[TextusAiRunnerProvider].value
        val geminiprovider = gemini.port.get[TextusAiRunnerProvider].value
        gemma.initializationParameters
          .resolve(ComponentFactory.profileParameterKey)
          .toOption.value.value shouldBe Some("gemma")
        gemini.initializationParameters
          .resolve(ComponentFactory.profileParameterKey)
          .toOption.value.value shouldBe Some("gemini")
        gemmaprovider.provide(contract, SpiSelection()).isSuccess shouldBe true
        geminiprovider.provide(contract, SpiSelection()).isFaillure shouldBe true
      }
    }

    "resolve execution-class initialization paths" which {
      _example("E5", "project normal component initialization values from the typed route") {
        Given("a runtime execution-class value using the canonical public key")
        given ExecutionContext = ExecutionContext.create()
        val configuration = ResolvedConfiguration(
          Configuration(Map(
            "textus.ai.profile" -> ConfigurationValue.StringValue("gemini"),
            "textus.ai.execution-classes.standard-work.mcp-server-set" ->
              ConfigurationValue.StringValue("research")
          )),
          ConfigurationTrace.empty
        )
        val subsystem = new Subsystem(
          "textus-ai-execution-class-typed-route",
          configuration = configuration
        )

        When("the CNCF initialization boundary creates the Textus AI component")
        val component = new ComponentFactory().createPrimaryC(
          ComponentCreate(subsystem, ComponentOrigin.Main)
        ).toOption.value
        val route = ComponentFactory.executionClassParameterPathRoute
        val snapshot = component.initializationParameters.resolvePath(route).toOption.value
        val segment = snapshot.segments.find(_.value == "standard-work").value
        val leaf = ComponentFactory._execution_class_parameter_path_leaves
          .find(_.name == "mcp-server-set").value
        val resolution = snapshot.resolve(segment, leaf).toOption.value

        Then("the declared path snapshot and unchanged parser receive its canonical value")
        resolution.value shouldBe Some("research")
        resolution.provenance shouldBe ComponentParameterProvenance.RuntimeConfiguration
        component.port.get[McpClientSocket].map(_.serverSetIds.map(_.print)) shouldBe Some(Vector("research"))
      }

      _example("E6", "prefer a runtime compatibility spelling over a lower named-instance canonical spelling") {
        Given("a runtime compatibility key and a lower named-instance canonical key")
        given ExecutionContext = ExecutionContext.create()
        val configuration = ResolvedConfiguration(
          Configuration(Map(
            "textus.ai.profile" -> ConfigurationValue.StringValue("gemini"),
            "textus.ai.executionClasses.standard-work.mcpServerSet" ->
              ConfigurationValue.StringValue("runtime-research")
          )),
          ConfigurationTrace.empty
        )
        val subsystem = new Subsystem(
          "textus-ai-execution-class-runtime-compatibility",
          configuration = configuration
        )

        When("the named component instance is initialized")
        val component = new ComponentFactory().createPrimaryC(
          ComponentCreate(subsystem, ComponentOrigin.Main).withInstanceMetadata(
            ComponentInstanceMetadata(
              "org.simplemodeling.textus.AiRuntime",
              "runtime-compatibility",
              Map(
                "textus.ai.execution-classes.standard-work.mcp-server-set" -> "instance-research"
              )
            )
          )
        ).toOption.value
        val route = ComponentFactory.executionClassParameterPathRoute
        val snapshot = component.initializationParameters.resolvePath(route).toOption.value
        val segment = snapshot.segments.find(_.value == "standard-work").value
        val leaf = ComponentFactory._execution_class_parameter_path_leaves
          .find(_.name == "mcp-server-set").value
        val resolution = snapshot.resolve(segment, leaf).toOption.value

        Then("CNCF precedence selects the runtime alias and the parser sees canonical behavior")
        resolution.value shouldBe Some("runtime-research")
        resolution.provenance shouldBe ComponentParameterProvenance.RuntimeConfiguration
        component.port.get[McpClientSocket].map(_.serverSetIds.map(_.print)) shouldBe Some(Vector("runtime-research"))
      }

      _example("E7", "prefer a named instance over assembly and packaged execution-class defaults") {
        Given("packaged and assembly defaults plus a named component-instance value")
        given ExecutionContext = ExecutionContext.create()
        val subsystem = new Subsystem(
          "textus-ai-execution-class-instance-precedence",
          configuration = ResolvedConfiguration(
            Configuration(Map("textus.ai.profile" -> ConfigurationValue.StringValue("gemini"))),
            ConfigurationTrace.empty
          )
        ).withDescriptor(GenericSubsystemDescriptor(
          java.nio.file.Paths.get("/textus-ai-execution-class-instance-precedence.yaml"),
          "textus-ai-execution-class-instance-precedence",
          config = Map(
            "textus.ai.execution-classes.standard-work.mcp-server-set" -> "assembly-research"
          )
        ))
        val descriptor = ComponentDescriptor(
          componentName = Some("org.simplemodeling.textus.AiRuntime"),
          config = Map(
            "textus.ai.execution-classes.standard-work.mcp-server-set" -> "packaged-research"
          )
        )

        When("the named component instance is initialized without a higher overlay")
        val component = new ComponentFactory().createPrimaryC(ComponentCreate(
          subsystem,
          ComponentOrigin.Main,
          componentDescriptors = Vector(descriptor),
          instanceMetadata = Some(ComponentInstanceMetadata(
            "org.simplemodeling.textus.AiRuntime",
            "instance-precedence",
            Map(
              "textus.ai.execution-classes.standard-work.mcp-server-set" -> "instance-research"
            )
          ))
        )).toOption.value
        val route = ComponentFactory.executionClassParameterPathRoute
        val snapshot = component.initializationParameters.resolvePath(route).toOption.value
        val segment = snapshot.segments.find(_.value == "standard-work").value
        val leaf = ComponentFactory._execution_class_parameter_path_leaves
          .find(_.name == "mcp-server-set").value
        val resolution = snapshot.resolve(segment, leaf).toOption.value

        Then("the named-instance value is the immutable typed value consumed by the parser")
        resolution.value shouldBe Some("instance-research")
        resolution.provenance shouldBe ComponentParameterProvenance.SubsystemInstance
        component.port.get[McpClientSocket].map(_.serverSetIds.map(_.print)) shouldBe Some(Vector("instance-research"))
      }

      _example("E8", "prevent raw nested execution-class values from bypassing the typed projection") {
        Given("nested and direct raw execution-class values for the same declared leaf")
        given ExecutionContext = ExecutionContext.create()
        val rawtrace = ConfigurationTrace(Map(
          "textus.ai.execution-classes.standard-work.mcp-server-set" -> ConfigurationResolution(
            "textus.ai.execution-classes.standard-work.mcp-server-set",
            ConfigurationValue.StringValue("direct-research"),
            ConfigurationOrigin.Environment,
            Nil,
            sourceType = Some("fixture"),
            sourceId = Some("raw-route-fixture")
          )
        ))
        val configuration = ResolvedConfiguration(
          Configuration(Map(
            "textus.ai.profile" -> ConfigurationValue.StringValue("gemini"),
            "textus.ai.execution-classes.standard-work.mcp-server-set" ->
              ConfigurationValue.StringValue("direct-research"),
            "textus" -> ConfigurationValue.ObjectValue(Map(
              "ai" -> ConfigurationValue.ObjectValue(Map(
                "execution-classes" -> ConfigurationValue.ObjectValue(Map(
                  "standard-work" -> ConfigurationValue.ObjectValue(Map(
                    "mcp-server-set" -> ConfigurationValue.StringValue("nested-research")
                  ))
                ))
              ))
            ))
          )),
          rawtrace
        )
        val subsystem = new Subsystem(
          "textus-ai-execution-class-raw-projection",
          configuration = configuration
        )

        When("component initialization resolves the declared route and projects it for the parser")
        val component = new ComponentFactory().createPrimaryC(
          ComponentCreate(subsystem, ComponentOrigin.Main)
        ).toOption.value
        val route = ComponentFactory.executionClassParameterPathRoute
        val snapshot = component.initializationParameters.resolvePath(route).toOption.value
        val projected = ComponentFactory._execution_class_configuration_c(Some(configuration), snapshot)
          .toOption.flatten.value

        Then("the direct typed value is canonical, no nested raw route value survives, and the parser projection has no raw provenance")
        projected.configuration.values.get(
          "textus.ai.execution-classes.standard-work.mcp-server-set"
        ) shouldBe Some(ConfigurationValue.StringValue("direct-research"))
        projected.trace shouldBe ConfigurationTrace.empty
        configuration.trace shouldBe rawtrace
        component.port.get[McpClientSocket].map(_.serverSetIds.map(_.print)) shouldBe Some(Vector("direct-research"))
      }

      _example("E9", "ignore ambient execution-class properties outside the typed projection") {
        Given("a unique ambient execution-class JVM property and one real projected class key")
        given ExecutionContext = ExecutionContext.create()
        val ambientkey = "textus.ai.execution-classes.deep-thinking.model"
        val original = Option(System.getProperty(ambientkey))
        val configuration = ResolvedConfiguration(
          Configuration(Map(
            "textus.ai.profile" -> ConfigurationValue.StringValue("gemini"),
            "textus.ai.execution-classes.standard-work.model" ->
              ConfigurationValue.StringValue("projected-standard-model")
          )),
          ConfigurationTrace.empty
        )

        try {
          System.setProperty(ambientkey, "ambient-deep-thinking-model")

          When("normal component initialization discovers and projects the declared route")
          val component = new ComponentFactory().createPrimaryC(ComponentCreate(
            new Subsystem("textus-ai-execution-class-ambient-isolation", configuration = configuration),
            ComponentOrigin.Main
          )).toOption.value
          val snapshot = component.initializationParameters
            .resolvePath(ComponentFactory.executionClassParameterPathRoute)
            .toOption.value
          val projected = ComponentFactory._execution_class_configuration_c(Some(configuration), snapshot)
            .toOption.flatten.value
          val profiles = AiProfileConfig.fromConfiguration(Some(projected), selectedprofile = Some("gemini"))
          val standard = profiles.resolveRequired(AiRunnerRequirement(purpose = Some("standard-work")))
          val deep = profiles.resolveRequired(AiRunnerRequirement(purpose = Some("deep-thinking")))

          Then("only the actual projected segment is discovered, its value applies, and the ambient class value is ignored")
          snapshot.segments.map(_.value) shouldBe Vector("standard-work")
          standard.toOption.flatMap(_.requirement.model) shouldBe Some("projected-standard-model")
          deep.toOption.flatMap(_.requirement.model) shouldBe Some("gemini-2.5-pro")
        } finally {
          original match {
            case Some(value) => System.setProperty(ambientkey, value)
            case None => System.clearProperty(ambientkey)
          }
        }
      }

      _example("E10", "declare and resolve every execution-class vocabulary spelling through normal initialization") {
        Given("the frozen canonical leaves, leaf aliases, and five accepted route prefixes")
        given ExecutionContext = ExecutionContext.create()
        val route = ComponentFactory.executionClassParameterPathRoute
        val canonicalvalues = Vector(
          "provider" -> "google",
          "mode" -> "remote",
          "engine" -> "gemini",
          "model" -> "gemini-route-model",
          "reasoning-level" -> "medium",
          "tools" -> "web_search",
          "mcp-server-set" -> "route-research",
          "operation-tool-set" -> "route-operations",
          "max-input-tokens" -> "1",
          "max-output-tokens" -> "1",
          "max-reasoning-tokens" -> "1",
          "max-cost-microunits" -> "1",
          "rate-schedule" -> "route-rate",
          "timeout-seconds" -> "1",
          "record-retry-limit" -> "1",
          "max-concurrent" -> "1",
          "strategy-max-repairs" -> "1",
          "strategy-max-provider-attempts" -> "1",
          "fallback-provider" -> "openai",
          "fallback-mode" -> "remote",
          "fallback-engine" -> "gpt",
          "fallback-model" -> "gpt-route-fallback",
          "fallback-reasoning-level" -> "medium",
          "fallback-rate-schedule" -> "route-fallback-rate"
        )
        val aliases = Vector(
          "reasoningLevel" -> ("reasoning-level", "medium"),
          "enabled-tools" -> ("tools", "web_search"),
          "mcpServerSet" -> ("mcp-server-set", "route-research"),
          "operationToolSet" -> ("operation-tool-set", "route-operations")
        )
        val prefixes = Vector(
          "textus.ai.execution-classes",
          "textus.ai.executionClasses",
          "textus.runtime.ai.execution-classes",
          "cncf.ai.execution-classes",
          "cncf.runtime.ai.execution-classes"
        )
        val canonicalvaluebyname: Map[String, String] = canonicalvalues.toMap
        val aliasbyname: Map[String, (String, String)] = aliases.toMap

        When("each spelling is resolved by the declared CNCF route during normal factory initialization")
        val canonical = canonicalvalues.map { case (leafname, value) =>
          leafname -> _route_resolution(route, s"${route.prefix}.standard-work.$leafname", leafname, value)
        }
        val compatibleprefixes = prefixes.map { prefix =>
          prefix -> _route_resolution(route, s"$prefix.standard-work.model", "model", prefix)
        }
        val compatibleleaves = aliases.map { case (alias, (canonicalname, value)) =>
          alias -> _route_resolution(route, s"${route.prefix}.standard-work.$alias", canonicalname, value)
        }

        Then("the public declaration is complete and every canonical or compatibility spelling yields its canonical typed value")
        route.prefix shouldBe prefixes.head
        route.prefixAliases shouldBe prefixes.tail
        route.leaves.map(_.name) shouldBe canonicalvalues.map(_._1)
        route.leaves.map(leaf => leaf.name -> leaf.aliases).toMap shouldBe Map(
          "reasoning-level" -> Vector("reasoningLevel"),
          "tools" -> Vector("enabled-tools"),
          "mcp-server-set" -> Vector("mcpServerSet"),
          "operation-tool-set" -> Vector("operationToolSet")
        ) ++ canonicalvalues.map(_._1).filterNot(Set(
          "reasoning-level", "tools", "mcp-server-set", "operation-tool-set"
        )).map(_ -> Vector.empty).toMap
        canonical.foreach { case (leafname, resolution) =>
          val expected: Option[String] = canonicalvaluebyname.get(leafname)
          resolution.value shouldBe expected
        }
        compatibleprefixes.foreach { case (prefix, resolution) =>
          resolution.value shouldBe Some(prefix)
        }
        compatibleleaves.foreach { case (alias, resolution) =>
          val expected: Option[String] = aliasbyname.get(alias).map(_._2)
          resolution.value shouldBe expected
        }
      }

      _example("E11", "reject unknown leaves and invalid route shapes before constructing providers") {
        Given("one unknown execution-class leaf and one path with an extra segment")
        val unknown = ResolvedConfiguration(
          Configuration(Map(
            "textus.ai.profile" -> ConfigurationValue.StringValue("gemini"),
            "textus.ai.execution-classes.standard-work.unknown-leaf" ->
              ConfigurationValue.StringValue("unexpected")
          )),
          ConfigurationTrace.empty
        )
        val invalidshape = ResolvedConfiguration(
          Configuration(Map(
            "textus.ai.profile" -> ConfigurationValue.StringValue("gemini"),
            "textus.ai.execution-classes.standard-work.mcp-server-set.extra" ->
              ConfigurationValue.StringValue("unexpected")
          )),
          ConfigurationTrace.empty
        )

        When("the component factory admits each configuration")
        val unknownresult = new ComponentFactory().createPrimaryC(ComponentCreate(
          new Subsystem("textus-ai-execution-class-unknown-leaf", configuration = unknown),
          ComponentOrigin.Main
        ))
        val invalidshaperesult = new ComponentFactory().createPrimaryC(ComponentCreate(
          new Subsystem("textus-ai-execution-class-invalid-shape", configuration = invalidshape),
          ComponentOrigin.Main
        ))

        Then("CNCF rejects both paths before Textus AI can construct a provider")
        _assert_route_rejection(
          unknownresult,
          "textus.ai.execution-classes.standard-work.unknown-leaf"
        )
        _assert_route_rejection(
          invalidshaperesult,
          "textus.ai.execution-classes.standard-work.mcp-server-set.extra"
        )
      }
    }

    "publish runtime ports and providers" which {
      _example("E12", "publish only a normalized MCP client input socket for runtime-owned server sets") {
        Given("a Textus AI execution class configured with one logical MCP server set")
        val configuration = ResolvedConfiguration(
          Configuration(Map(
            "textus.ai.profile" -> ConfigurationValue.StringValue("gemini"),
            "textus.ai.execution-classes.standard-work.mcp-server-set" -> ConfigurationValue.StringValue("research")
          )),
          ConfigurationTrace.empty
        )

        When("the component factory constructs its CNCF Port")
        val component = _component(configuration)
        val socket = component.port.get[McpClientSocket]

        Then("the consumer exposes only the logical requirement and no installed provider details")
        socket.map(_.serverSetIds.map(_.print)) shouldBe Some(Vector("research"))
        socket.exists(_.isInstalled) shouldBe false
        component.port.inputEntries.collect { case value: McpClientSocket => value }.size shouldBe 1
      }

      _example("E13", "install configured purpose concurrency admission in the provider component scope") {
        Given("a Textus AI runtime with one bootstrap-registered bounded ArtScene purpose")
        given ExecutionContext = ExecutionContext.create()
        val configuration = ResolvedConfiguration(
          Configuration(Map(
            "textus.ai.profile" -> ConfigurationValue.StringValue("gemini")
          )),
          ConfigurationTrace.empty
        )
        val subsystem = new Subsystem(
          name = "textus-ai-concurrency-scope-spec",
          configuration = configuration
        )
        val component = new ComponentFactory().create(ComponentCreate(subsystem, ComponentOrigin.Main)).primary
        val applicationid = ComponentId("org.simplemodeling.textus.ArtScene")
        val application = new Component() {}.withPort(Component.Port.of(
          AiRunnerApplicationPurposeRegistration(Vector(AiRunnerApplicationPurpose(
            "artscene-exhibition-web-research",
            "web-analysis",
            AiRunnerApplicationPurposePolicy(maxConcurrent = Some(1))
          )))
        ))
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
        SpiResolver.resolve(Vector(application, component)) shouldBe a[Consequence.Success[_]]
        val parent = ScopeContext(
          ScopeKind.Runtime,
          "textus-ai-concurrency-scope-spec",
          None,
          summon[ExecutionContext].observability
        )
        component.withScopeContext(parent)
        val key = ConcurrencyScopeId.parseC("artscene-exhibition-web-research").toOption.get

        When("the component resolves and consumes the configured permit")
        val admission = component.scopeContext.scopedConcurrencyAdmissionOption
        val first = admission.flatMap(_.acquireC(key).toOption)
        val saturated = admission.map(_.acquireC(key))
        first.foreach(_.release())

        Then("the component owns a per-purpose runtime admission boundary")
        admission should not be empty
        saturated.exists(_.isFaillure) shouldBe true
      }

      _example("E14", "publish the artifact component name required by an assembly descriptor") {
        Given("a Textus AI Runtime component factory")
        val factory = new ComponentFactory()
        val subsystem = new Subsystem(
          name = "textus-ai-runtime-spec",
          configuration = ResolvedConfiguration(Configuration.empty, ConfigurationTrace.empty)
        )

        When("the factory creates its primary component")
        val bundle = factory.create(ComponentCreate(subsystem, ComponentOrigin.Main))

        Then("the component core matches the CAR descriptor component name")
        bundle.primary.core.name shouldBe "org.simplemodeling.textus.AiRuntime"
      }

      _example("E15", "canonicalize the codex-cli provider alias before deriving defaults") {
        Given("a configured and enabled Codex CLI provider alias")
        given ExecutionContext = ExecutionContext.create()
        val configuration = ResolvedConfiguration(
          Configuration(Map(
            "textus.ai.provider" -> ConfigurationValue.StringValue("codex-cli"),
            "textus.ai.codex.enabled" -> ConfigurationValue.StringValue("true"),
            "textus.ai.codex.executable" -> ConfigurationValue.StringValue("/runtime/codex-cli")
          )),
          ConfigurationTrace.empty
        )
        val component = _component(configuration)

        When("the component publishes its AI runner SPI provider")
        val provider = component.port.get[TextusAiRunnerProvider]

        Then("the default selection resolves to the Codex CLI engine")
        provider should not be empty
        provider.value.supports(
          SpiContract("ai-runner", classOf[AiRunner]),
          SpiSelection()
        ) shouldBe true
      }

      _example("E16", "bind commercial providers only from merged CNCF configuration") {
        Given("an empty runtime configuration and explicitly configured commercial runtimes")
        given ExecutionContext = ExecutionContext.create()
        val empty = _component()
        val openaiconfigured = _component(ResolvedConfiguration(
          Configuration(Map(
            "textus.ai.openai.api-key" -> ConfigurationValue.StringValue("test-openai-key"),
            "textus.ai.openai.model" -> ConfigurationValue.StringValue("gpt-test")
          )),
          ConfigurationTrace.empty
        ))
        val googleconfigured = _component(ResolvedConfiguration(
          Configuration(Map(
            "textus.ai.google.api-key" -> ConfigurationValue.StringValue("test-google-key"),
            "textus.ai.google.model" -> ConfigurationValue.StringValue("gemini-test")
          )),
          ConfigurationTrace.empty
        ))
        val anthropicconfigured = _component(ResolvedConfiguration(
          Configuration(Map(
            "textus.ai.anthropic.api-key" -> ConfigurationValue.StringValue("test-anthropic-key")
          )),
          ConfigurationTrace.empty
        ))
        val contract = SpiContract("ai-runner", classOf[AiRunner])
        val openaiselection = SpiSelection(provider = Some("openai"))
        val googleselection = SpiSelection(provider = Some("google"))
        val anthropicselection = SpiSelection(provider = Some("anthropic"))

        When("the component resolves commercial AI runners")
        val emptyopenai = empty.port.get[TextusAiRunnerProvider].value.provide(contract, openaiselection)
        val emptygoogle = empty.port.get[TextusAiRunnerProvider].value.provide(contract, googleselection)
        val emptyanthropic = empty.port.get[TextusAiRunnerProvider].value.provide(contract, anthropicselection)
        val configuredopenai = openaiconfigured.port.get[TextusAiRunnerProvider].value.provide(contract, openaiselection)
        val configuredgoogle = googleconfigured.port.get[TextusAiRunnerProvider].value.provide(contract, googleselection)
        val configuredanthropic = anthropicconfigured.port.get[TextusAiRunnerProvider].value.provide(contract, anthropicselection)

        Then("only explicit merged configuration admits the commercial provider")
        emptyopenai.isFaillure shouldBe true
        emptygoogle.isFaillure shouldBe true
        emptyanthropic.isFaillure shouldBe true
        configuredopenai.isSuccess shouldBe true
        configuredgoogle.isSuccess shouldBe true
        configuredanthropic.isSuccess shouldBe true
      }
    }

    "construct managed runtime capabilities" which {
      _example("E17", "install the enabled Codex capability into the component execution scope") {
        Given("an explicitly enabled Codex runtime with a trusted executable location")
        given ExecutionContext = ExecutionContext.create()
        val configuration = ResolvedConfiguration(
          Configuration(Map(
            "textus.ai.profile" -> ConfigurationValue.StringValue("codex-cli"),
            "textus.ai.codex.enabled" -> ConfigurationValue.StringValue("true"),
            "textus.ai.codex.executable" -> ConfigurationValue.StringValue("/runtime/codex-cli")
          )),
          ConfigurationTrace.empty
        )
        val subsystem = new Subsystem(
          name = "textus-ai-codex-scope-spec",
          configuration = configuration
        )
        val component = new ComponentFactory().create(ComponentCreate(subsystem, ComponentOrigin.Main)).primary
        val parent = ScopeContext(
          ScopeKind.Runtime,
          "textus-ai-codex-scope-spec",
          None,
          summon[ExecutionContext].observability
        )
        component.withScopeContext(parent)
        val capability = ProcessCapabilityId.parseC("codex-cli").toOption.get

        When("the runtime admits its plain and record provider suffixes")
        val plain = ProcessExecutionAdmission.resolveC(
          component.scopeContext,
          ProcessExecutionRequest(capability, Vector("-"))
        )
        val record = ProcessExecutionAdmission.resolveC(
          component.scopeContext,
          ProcessExecutionRequest(capability, Vector("--output-schema", "schema.json", "-"))
        )
        val unsafe = ProcessExecutionAdmission.resolveC(
          component.scopeContext,
          ProcessExecutionRequest(capability, Vector("-", "--output-schema", "schema.json"))
        )
        val schema = ProcessArtifactName.parseC("schema").toOption.get
        val alternatepath = WorkAreaRelativePath.parseC("alternate-schema.json").toOption.get
        val alternateinput = ProcessExecutionInputFile.createC(schema, alternatepath, Vector(1.toByte), 16L).toOption.get
        val relocated = ProcessExecutionAdmission.resolveC(
          component.scopeContext,
          ProcessExecutionRequest(
            capability,
            Vector("--output-schema", "schema.json", "-"),
            inputFiles = Vector(alternateinput)
          )
        )

        Then("the component contributes only the fixed Codex invocation protocol and local driver")
        plain.toOption.map(_.effectiveArguments) shouldBe Some(Vector("exec", "--sandbox", "read-only", "--ephemeral", "--skip-git-repo-check", "-"))
        record.toOption.map(_.effectiveArguments) shouldBe Some(Vector("exec", "--sandbox", "read-only", "--ephemeral", "--skip-git-repo-check", "--output-schema", "schema.json", "-"))
        unsafe.isFaillure shouldBe true
        relocated.isFaillure shouldBe true
        component.scopeContext.processExecutionDriverOption.exists(_.isInstanceOf[LocalProcessExecutionDriver]) shouldBe true
      }

      _example("E18", "declare a managed Ollama service only when the Docker runtime is explicit") {
        Given("a Gemma runtime profile with an explicit managed Docker selection")
        given ExecutionContext = ExecutionContext.create()
        val configuration = ResolvedConfiguration(
          Configuration(Map(
            "textus.ai.profile" -> ConfigurationValue.StringValue("gemma"),
            "textus.ai.gemma.runtime" -> ConfigurationValue.StringValue("managed-docker"),
            "textus.ai.gemma.service.image" -> ConfigurationValue.StringValue("example/ollama:test"),
            "textus.ai.gemma.service.volume-name" -> ConfigurationValue.StringValue("textus-ai-test-models")
          )),
          ConfigurationTrace.empty
        )
        val profiles = AiProfileConfig.fromConfiguration(Some(configuration), AiApplicationPurposeCatalog.empty)
        val managed = ComponentFactory._ollama_managed_service_config(Some(configuration), profiles)
        val subsystem = new Subsystem(
          name = "textus-ai-ollama-scope-spec",
          configuration = configuration
        )
        val component = new ComponentFactory().create(ComponentCreate(subsystem, ComponentOrigin.Main)).primary
        val parent = ScopeContext(
          ScopeKind.Runtime,
          "textus-ai-ollama-scope-spec",
          None,
          summon[ExecutionContext].observability
        )
        component.withScopeContext(parent)
        When("the component and its managed service definition are resolved")
        val definition = managed.map(_.definitionC)

        Then("lifecycle intent is typed while the component scope has no Docker command capability")
        managed should not be empty
        definition.exists(_.isSuccess) shouldBe true
        definition.flatMap(_.toOption).map(_.image.print) shouldBe Some("example/ollama:test")
        definition.flatMap(_.toOption).map(_.serviceId.print) shouldBe Some("ollama")
        definition.flatMap(_.toOption).map(_.persistence).collect {
          case x: org.goldenport.cncf.servicecontainer.ServiceContainerPersistence.NamedVolumes =>
            x.volumes.map(volume => volume.name.print -> volume.target.print)
        } shouldBe Some(Vector("textus-ai-test-models" -> "/root/.ollama"))
        component.scopeContext.processExecutionAdmissionOption shouldBe empty
        component.scopeContext.processExecutionDriverOption shouldBe empty
      }

      _example("E19", "use native Ollama by default without declaring a managed Docker service") {
        Given("a Gemma profile with no Docker or endpoint configuration")
        given ExecutionContext = ExecutionContext.create()
        val configuration = ResolvedConfiguration(
          Configuration(Map(
            "textus.ai.profile" -> ConfigurationValue.StringValue("gemma")
          )),
          ConfigurationTrace.empty
        )
        val subsystem = new Subsystem(
          name = "textus-ai-external-ollama-scope-spec",
          configuration = configuration
        )
        val component = new ComponentFactory().create(ComponentCreate(subsystem, ComponentOrigin.Main)).primary
        val parent = ScopeContext(
          ScopeKind.Runtime,
          "textus-ai-external-ollama-scope-spec",
          None,
          summon[ExecutionContext].observability
        )
        component.withScopeContext(parent)
        val profiles = AiProfileConfig.fromConfiguration(Some(configuration), AiApplicationPurposeCatalog.empty)

        When("the managed service configuration and component scope are inspected")
        val managed = ComponentFactory._ollama_managed_service_config(Some(configuration), profiles)
        val gemma = ComponentFactory._gemma_runtime_config(Some(configuration), profiles, Some(subsystem))

        Then("native Ollama remains selected and managed lifecycle is not installed")
        managed shouldBe empty
        gemma.runtime shouldBe "native"
        gemma.endpoint.toString shouldBe "http://127.0.0.1:11434"
        component.scopeContext.processExecutionDriverOption shouldBe empty
      }

      _example("E20", "reject a managed Docker selection that also supplies a native endpoint") {
        Given("a conflicting managed Docker and native endpoint configuration")
        val configuration = ResolvedConfiguration(
          Configuration(Map(
            "textus.ai.profile" -> ConfigurationValue.StringValue("gemma"),
            "textus.ai.gemma.endpoint" -> ConfigurationValue.StringValue("http://127.0.0.1:11434"),
            "textus.ai.gemma.runtime" -> ConfigurationValue.StringValue("managed-docker")
          )),
          ConfigurationTrace.empty
        )
        val profiles = AiProfileConfig.fromConfiguration(Some(configuration), AiApplicationPurposeCatalog.empty)
        val subsystem = new Subsystem(
          name = "textus-ai-native-ollama-fallback-config-spec",
          configuration = configuration
        )

        When("the Gemma runtime configuration is resolved")
        val managed = ComponentFactory._ollama_managed_service_config(Some(configuration), profiles)
        val gemma = ComponentFactory._gemma_runtime_config(Some(configuration), profiles, Some(subsystem))

        Then("the managed runtime records a structural configuration error and never bootstraps Docker")
        managed shouldBe empty
        gemma.bootstrap shouldBe empty
        gemma.configurationError shouldBe Some("Gemma managed-docker runtime may not set textus.ai.gemma.endpoint")
        subsystem.shutdown()
      }

      _example("E21", "combine managed Gemma lifecycle with the Codex CLI one-shot capability") {
        Given("a Gemma-simple Codex profile with an enabled Codex CLI runtime")
        given ExecutionContext = ExecutionContext.create()
        val configuration = ResolvedConfiguration(
          Configuration(Map(
            "textus.ai.profile" -> ConfigurationValue.StringValue("gemma-simple-codex-cli"),
            "textus.ai.codex.enabled" -> ConfigurationValue.StringValue("true"),
            "textus.ai.codex.executable" -> ConfigurationValue.StringValue("/runtime/codex-cli")
          )),
          ConfigurationTrace.empty
        )
        val subsystem = new Subsystem(
          name = "textus-ai-composite-local-scope-spec",
          configuration = configuration
        )
        val component = new ComponentFactory().create(ComponentCreate(subsystem, ComponentOrigin.Main)).primary
        val parent = ScopeContext(
          ScopeKind.Runtime,
          "textus-ai-composite-local-scope-spec",
          None,
          summon[ExecutionContext].observability
        )
        component.withScopeContext(parent)
        val codex = ProcessCapabilityId.parseC("codex-cli").toOption.get

        When("the composite runtime admits its one-shot Codex backend")
        val codexresult = ProcessExecutionAdmission.resolveC(component.scopeContext, ProcessExecutionRequest(codex, Vector("-")))

        Then("Ollama lifecycle remains outside Process Execution while Codex stays admitted")
        codexresult.toOption.map(_.effectiveArguments) shouldBe Some(Vector(
          "exec", "--sandbox", "read-only", "--ephemeral", "--skip-git-repo-check", "-"
        ))
      }

      _example("E22", "install the enabled Claude Code capability from its runtime profile") {
        Given("an enabled Claude Code runtime with a trusted executable location")
        given ExecutionContext = ExecutionContext.create()
        val configuration = ResolvedConfiguration(
          Configuration(Map(
            "textus.ai.profile" -> ConfigurationValue.StringValue("claude-code"),
            "textus.ai.claude.enabled" -> ConfigurationValue.StringValue("true"),
            "textus.ai.claude.executable" -> ConfigurationValue.StringValue("/runtime/claude")
          )),
          ConfigurationTrace.empty
        )
        val subsystem = new Subsystem(
          name = "textus-ai-claude-code-scope-spec",
          configuration = configuration
        )
        val component = new ComponentFactory().create(ComponentCreate(subsystem, ComponentOrigin.Main)).primary
        val parent = ScopeContext(
          ScopeKind.Runtime,
          "textus-ai-claude-code-scope-spec",
          None,
          summon[ExecutionContext].observability
        )
        component.withScopeContext(parent)
        val capability = ProcessCapabilityId.parseC("claude-code-profile-runtime-standard-work").toOption.get

        When("the runtime resolves its standard-work process request")
        val result = ProcessExecutionAdmission.resolveC(
          component.scopeContext,
          ProcessExecutionRequest(capability, Vector("-"))
        )

        Then("only Claude Code print-mode JSON arguments and the profile model are admitted")
        result.toOption.map(_.effectiveArguments) shouldBe Some(Vector(
          "-p", "--output-format", "json", "--model", "sonnet", "--max-turns", "1", "-"
        ))
        component.scopeContext.processExecutionDriverOption.exists(_.isInstanceOf[LocalProcessExecutionDriver]) shouldBe true
      }

      _example("E23", "compile a Codex runtime-profile binding into fixed model, reasoning, and Web arguments") {
        Given("an enabled Codex runtime and a deep-thinking Web binding")
        given ExecutionContext = ExecutionContext.create()
        val configuration = ResolvedConfiguration(
          Configuration(Map(
            "textus.ai.profile" -> ConfigurationValue.StringValue("codex-cli"),
            "textus.ai.codex.enabled" -> ConfigurationValue.StringValue("true"),
            "textus.ai.codex.executable" -> ConfigurationValue.StringValue("/runtime/codex-cli"),
            "textus.ai.execution-classes.deep-thinking.reasoning-level" -> ConfigurationValue.StringValue("high"),
            "textus.ai.execution-classes.deep-thinking.tools" -> ConfigurationValue.StringValue("url_context,web_search")
          )),
          ConfigurationTrace.empty
        )
        val component = new ComponentFactory().create(ComponentCreate(
          new Subsystem(name = "textus-ai-codex-profile-spec", configuration = configuration),
          ComponentOrigin.Main
        )).primary
        component.withScopeContext(ScopeContext(
          ScopeKind.Runtime,
          "textus-ai-codex-profile-spec",
          None,
          summon[ExecutionContext].observability
        ))
        val capability = ProcessCapabilityId.parseC("codex-cli-profile-runtime-deep-thinking-web").toOption.get
        val versioncapability = ProcessCapabilityId.parseC("codex-cli-profile-runtime-deep-thinking-version").toOption.get

        When("the runtime-profile Web capability is resolved")
        val result = ProcessExecutionAdmission.resolveC(
          component.scopeContext,
          ProcessExecutionRequest(capability, Vector("-"))
        )
        val version = ProcessExecutionAdmission.resolveC(
          component.scopeContext,
          ProcessExecutionRequest(versioncapability)
        )

        Then("only the fixed approved model, reasoning, and global Web option are admitted")
        result.toOption.map(_.effectiveArguments) shouldBe Some(Vector(
          "--search", "exec", "--json", "--model", "gpt-5.6-sol",
          "--config", "model_reasoning_effort=\"high\"",
          "--sandbox", "read-only", "--ephemeral", "--skip-git-repo-check", "-"
        ))
        version.toOption.map(_.effectiveArguments) shouldBe Some(Vector("--version"))
      }

      _example("E24", "leave Codex process execution unavailable when the provider is disabled") {
        Given("a Textus AI runtime without enabled Codex configuration")
        given ExecutionContext = ExecutionContext.create()
        val subsystem = new Subsystem(
          name = "textus-ai-codex-disabled-spec",
          configuration = ResolvedConfiguration(Configuration.empty, ConfigurationTrace.empty)
        )
        val component = new ComponentFactory().create(ComponentCreate(subsystem, ComponentOrigin.Main)).primary
        component.withScopeContext(ScopeContext(
          ScopeKind.Runtime,
          "textus-ai-codex-disabled-spec",
          None,
          summon[ExecutionContext].observability
        ))
        val capability = ProcessCapabilityId.parseC("codex-cli").toOption.get

        When("a Codex process request is resolved")
        val result = ProcessExecutionAdmission.resolveC(
          component.scopeContext,
          ProcessExecutionRequest(capability, Vector("-"))
        )

        Then("no component-owned Codex capability or local driver has been installed")
        result.isFaillure shouldBe true
        component.scopeContext.processExecutionDriverOption shouldBe None
      }
    }

    "execute through the provider-owned component scope" which {
      _example("E25", "execute Codex requests through the provider component scope from a sibling caller scope") {
        Given("Spec: docs/spec/ai-execution-facts.md; Rules: R8/R9; Examples: E9/E25; an enabled provider-owned local driver and controlled JSONL executable, not an AI model or sm-workflow acceptance")
        val executable = java.nio.file.Files.createTempFile("textus-ai-codex-spec", ".sh")
        java.nio.file.Files.writeString(executable,
          """#!/bin/sh
if [ "$1" = "--version" ]; then printf 'codex-cli 0.144.0'; exit 0; fi
if [ -f schema.json ]; then marker=record; else marker=plain; fi
if [ -z "$HOME" ]; then observedhome=empty; else observedhome=set; fi
args=$(printf '%s' "$*" | tr -d '"')
printf '%s\n' '{"type":"thread.started","thread_id":"controlled-provider-context"}'
printf '%s\n' '{"type":"turn.started"}'
printf '%s' '{"type":"item.completed","item":{"type":"agent_message","text":"{\"title\":\"'
printf '%s:%s:%s' "$marker" "$observedhome" "$args"
printf '%s\n' '\"}"}}'
printf '%s\n' '{"type":"turn.completed"}'
"""
        )
        executable.toFile.setExecutable(true)
        val configuration = ResolvedConfiguration(
          Configuration(Map(
            "textus.ai.profile" -> ConfigurationValue.StringValue("codex-cli"),
            "textus.ai.codex.enabled" -> ConfigurationValue.StringValue("true"),
            "textus.ai.codex.executable" -> ConfigurationValue.StringValue(executable.toString)
          )),
          ConfigurationTrace.empty
        )
        val subsystem = new Subsystem(
          name = "textus-ai-codex-live-spec",
          configuration = configuration
        )
        val component = new ComponentFactory().create(ComponentCreate(subsystem, ComponentOrigin.Main)).primary
        val parentcontext = ExecutionContext.create()
        val runtimescope = ScopeContext(
          ScopeKind.Runtime,
          "textus-ai-codex-live-spec",
          None,
          parentcontext.observability
        )
        component.withScopeContext(runtimescope)
        val callerscope = ScopeContext(
          ScopeKind.Component,
          "textus-ai-codex-caller-spec",
          Some(runtimescope),
          parentcontext.observability
        )
        given ExecutionContext = _runtime_context(callerscope)
        val runner = component.port.get[TextusAiRunnerProvider].value.provide(
          SpiContract("ai-runner", classOf[AiRunner]),
          SpiSelection()
        ).toOption.get

        When("plain, structured, and chat requests reach the component-owned local driver")
        val (generated, recorded, chatted) = try {
          (
            runner.generate(AiGenerateRequest("plain prompt", requirement = AiRunnerRequirement(
              purpose = Some("software-implementation"),
              purposeRequired = true
            ))),
            runner.generateRecord(AiRecordRequest(
              "record prompt",
              Record.dataAuto("required" -> Vector("title")),
              requirement = AiRunnerRequirement(
                purpose = Some("software-implementation"),
                purposeRequired = true
              )
            )),
            runner.chat(AiChatRequest(
              Vector(AiMessage("user", "chat prompt")),
              requirement = AiRunnerRequirement(
                purpose = Some("software-implementation"),
                purposeRequired = true
              )
            ))
          )
        } finally {
          java.nio.file.Files.deleteIfExists(executable)
        }

        Then("the fixed command, empty environment, and bounded schema file are executed in provider-owned managed WorkAreas")
        withClue(generated.toString) {
          generated.toOption.map(_.text) shouldBe Some("{\"title\":\"plain:empty:exec --json --model gpt-5.6-terra --config model_reasoning_effort=high --sandbox read-only --ephemeral --skip-git-repo-check -\"}")
        }
        recorded.toOption.flatMap(_.record.getAny("title")) shouldBe Some("record:empty:exec --json --model gpt-5.6-terra --config model_reasoning_effort=high --sandbox read-only --ephemeral --skip-git-repo-check --output-schema schema.json -")
        chatted.toOption.map(_.message.content) shouldBe Some("{\"title\":\"plain:empty:exec --json --model gpt-5.6-terra --config model_reasoning_effort=high --sandbox read-only --ephemeral --skip-git-repo-check -\"}")
        callerscope.processExecutionDriverOption shouldBe None
        callerscope.processExecutionAdmissionOption shouldBe None
        val observations = Vector(generated.toOption.value.metadata,
          recorded.toOption.value.metadata, chatted.toOption.value.metadata)
        observations.foreach { metadata =>
          metadata.get(AiManagedExecutionMetadata.programIdentity) shouldBe Some("codex-cli-profile-runtime-standard-work")
          metadata.get(AiManagedExecutionMetadata.providerProfile) shouldBe Some("runtime-standard-work")
          metadata.get(AiManagedExecutionMetadata.reasoningEffort) shouldBe Some("high")
          metadata.get(AiManagedExecutionMetadata.durationMillis).flatMap(_.toLongOption).exists(_ >= 0L) shouldBe true
          metadata.get(AiManagedExecutionMetadata.contextIdentity) shouldBe Some("controlled-provider-context")
        }
      }
    }
  }

  private def _component(
    configuration: ResolvedConfiguration = ResolvedConfiguration(Configuration.empty, ConfigurationTrace.empty)
  ): Component =
    new ComponentFactory().createPrimaryC(ComponentCreate(
      new Subsystem("textus-ai-normal-factory-spec", configuration = configuration),
      ComponentOrigin.Main
    )).toOption.value

  private def _route_resolution(
    route: org.goldenport.cncf.config.ComponentParameterPathRoute,
    path: String,
    leafname: String,
    value: String
  ) = {
    val component = _component(ResolvedConfiguration(
      Configuration(Map(
        "textus.ai.profile" -> ConfigurationValue.StringValue("gemini"),
        path -> ConfigurationValue.StringValue(value)
      )),
      ConfigurationTrace.empty
    ))
    val snapshot = component.initializationParameters.resolvePath(route).toOption.value
    val segment = snapshot.segments.find(_.value == "standard-work").value
    val leaf = ComponentFactory._execution_class_parameter_path_leaves.find(_.name == leafname).value
    snapshot.resolve(segment, leaf).toOption.value
  }

  private def _assert_route_rejection(
    result: Consequence[Component],
    path: String
  ): Unit =
    result match {
      case Consequence.Failure(conclusion) =>
        val facets = conclusion.observation.cause.descriptor.facets
        conclusion.observation.taxonomy.category shouldBe Taxonomy.Category.Configuration
        conclusion.observation.cause.kind shouldBe Some(Cause.Kind.Policy)
        facets should contain (Descriptor.Facet.Policy("component-initialization-parameter"))
        facets should contain (Descriptor.Facet.Reason("rejected"))
        facets should contain (Descriptor.Facet.Parameter.argument(path))
        result.toOption shouldBe empty
      case Consequence.Success(component) =>
        fail(s"route rejection unexpectedly constructed component: ${component.core.name}")
    }

  private def _runtime_context(scope: ScopeContext): ExecutionContext = {
    GlobalContext.set(GlobalContext(WorkAreaSpace.create(RuntimeConfig.default)))
    val base = ExecutionContext.create()
    var runtime: RuntimeContext = null
    lazy val context: ExecutionContext = ExecutionContext.withRuntimeContext(base, runtime)
    lazy val uow = new UnitOfWork(context)
    runtime = new RuntimeContext(
      core = RuntimeContext.core(
        name = "textus-ai-codex-live-spec",
        parent = Some(scope),
        observabilitycontext = base.observability
      ),
      unitofworksupplier = () => uow,
      unitofworkinterpreterfn = new (UnitOfWorkOp ~> Consequence) {
        def apply[A](operation: UnitOfWorkOp[A]): Consequence[A] =
          new UnitOfWorkInterpreter(uow).interpret(operation)
      },
      commitaction = _ => (),
      abortaction = _ => (),
      disposeaction = _ => (),
      token = "textus-ai-codex-live-spec"
    )
    context
  }
}
