package org.simplemodeling.textus.ai.provider.openai

import java.net.URI
import java.nio.file.{Files, Path}
import java.time.{Clock, Instant, ZoneOffset}
import java.util.concurrent.Executors
import io.circe.Json
import org.goldenport.Consequence
import org.goldenport.cncf.component.{ComponentCreate, ComponentInstanceMetadata, ComponentOrigin}
import org.goldenport.cncf.config.RuntimeConfig
import org.goldenport.cncf.context.{ExecutionContext, GlobalRuntimeContext}
import org.goldenport.cncf.datastore.ComponentDataStore
import org.goldenport.cncf.entity.StandardEntityStore
import org.goldenport.cncf.path.AliasResolver
import org.goldenport.cncf.subsystem.Subsystem
import org.goldenport.configuration.{Configuration, ConfigurationOrigin, ConfigurationResolution, ConfigurationTrace, ConfigurationValue, ResolvedConfiguration}
import org.goldenport.configuration.source.file.ConfigTextDecoder
import org.goldenport.record.Record
import org.goldenport.schema.XSemiStructuredData
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.simplemodeling.textus.ai.ComponentFactory
import org.simplemodeling.textus.ai.runtime.*
import org.simplemodeling.textus.airuntime.AiRuntimeComponent

/**
  * @since   Dec.  3, 2026
  * @version Dec.  3, 2026
  */
final class OpenAiDailyLocalPolicySpec extends AnyWordSpec with Matchers with GivenWhenThen {
  private val _connection = OpenAiRuntimeConfig(endpoint = URI.create("https://api.openai.com"),
    apiKey = "fixture-only", model = "gpt-5.6-terra", organization = Some("org-fixture"), project = Some("project-fixture"))
  private val _first = Instant.parse("2026-12-03T00:00:00Z")
  private val _second = _first.plusSeconds(86400)
  private val _end = _second.plusSeconds(86400)

  private def _policy_record(mode: String): Record = {
    def _group_(model: String, pool: String, limit: Long): Json = Json.obj("model" -> Json.fromString(model),
      "modelPool" -> Json.fromString(pool), "limitTokens" -> Json.fromLong(limit),
      "inputTokenCeiling" -> Json.fromLong(100000L), "maxOutputTokens" -> Json.fromInt(32))
    val json = Json.obj("version" -> Json.fromInt(1), "mode" -> Json.fromString(mode),
      "organization" -> Json.fromString("org-fixture"), "project" -> Json.fromString("project-fixture"),
      "validFrom" -> Json.fromString(_first.toString), "expiresAt" -> Json.fromString(_end.toString),
      "provenance" -> Json.fromString("operator-verified-allocation"), "sizing" -> Json.arr(),
      "groups" -> Json.arr(_group_("gpt-6-astra", "openai-daily-group-1", 1000000L),
        _group_("gpt-5.6-terra", "openai-daily-group-2", 10000000L)))
    val configuration = ConfigTextDecoder.decode("config.json",
      Json.obj(OpenAiDailyLocalPolicy.configurationKey -> json).noSpaces).TAKE
    ResolvedConfiguration(configuration, ConfigurationTrace.empty)
      .get[Record](OpenAiDailyLocalPolicy.configurationKey).TAKE.get
  }

  private def _policy(mode: String): OpenAiDailyLocalPolicy.Policy =
    OpenAiDailyLocalPolicy.parse(_policy_record(mode)).get

  private def _configuration(share: Option[ConfigurationValue], origin: ConfigurationOrigin): ResolvedConfiguration = {
    val key = OpenAiDailyLocalPolicy.machineShareKey
    val source = Path.of(System.getProperty("user.home"), ".textus", "config.conf").toString
    val values = share.map(key -> _).toMap
    val trace = share.map(value => key -> ConfigurationResolution(key, value, origin, Nil, Some("file"), Some(source))).toMap
    ResolvedConfiguration(Configuration(values), ConfigurationTrace(trace))
  }

  private def _subsystem(path: Option[Path], origin: ConfigurationOrigin = ConfigurationOrigin.Home,
      globalconfiguration: Map[String, ConfigurationValue] = Map.empty, instant: Instant = _first): Subsystem = {
    val selector = ComponentDataStore.Request.forComponent(AiRuntimeComponent.componentId,
      OpenAiDailyMachineLedger.storeName).canonicalComponentSelector.get
    val local = path.toVector.flatMap(value => Vector(
      s"cncf.component.$selector.datastores.daily-allowance.policy" -> "local-only",
      s"cncf.local-data.$selector.daily-allowance.path" -> value.toAbsolutePath.normalize().toString)).toMap
    val values = (Map("textus.ai.bounded-task.openai" -> "true", "textus.ai.openai.api-key" -> "fixture-only",
      "textus.ai.openai.organization" -> "org-fixture", "textus.ai.openai.project" -> "project-fixture",
      "textus.ai.openai.model" -> "gpt-5.6-terra",
      RuntimeConfig.operationModeKey -> "test", RuntimeConfig.EXECUTION_PROFILE_KEY -> "controlled",
      RuntimeConfig.EXECUTION_KEY -> "daily-ledger-fixture", RuntimeConfig.EXECUTION_TIME_MODE_KEY -> "manual",
      RuntimeConfig.EXECUTION_TIME_START_AT_KEY -> instant.toString, RuntimeConfig.EXECUTION_RANDOM_MODE_KEY -> "seeded",
      RuntimeConfig.EXECUTION_RANDOM_SEED_KEY -> "daily-ledger-fixture", RuntimeConfig.EXECUTION_IDS_MODE_KEY -> "deterministic",
      RuntimeConfig.EXECUTION_SCHEDULER_MODE_KEY -> "manual", RuntimeConfig.EXECUTION_ORDERING_MODE_KEY -> "deterministic") ++ local)
      .view.mapValues(ConfigurationValue.StringValue(_)).toMap
    val policykey = OpenAiDailyLocalPolicy.configurationKey
    val document = XSemiStructuredData.toJson(_policy_record("single-machine")).TAKE
    val policyvalue = ConfigTextDecoder.decode("config.json", Json.obj(policykey -> document).noSpaces).TAKE.values(policykey)
    val all = values + (policykey -> policyvalue)
    val source = Path.of(System.getProperty("user.home"), ".textus", "config.conf").toString
    val trace = all.map { case (key, value) =>
      val selected = if (local.contains(key)) origin else ConfigurationOrigin.Home
      key -> ConfigurationResolution(key, value, selected, Nil, Some("file"), Some(source))
    }
    val config = ResolvedConfiguration(Configuration(all), ConfigurationTrace(trace))
    val ownerconfiguration = config.copy(configuration = Configuration(all ++ globalconfiguration))
    val global = GlobalRuntimeContext.create("local-policy-fixture", RuntimeConfig.from(ownerconfiguration), ownerconfiguration,
      ExecutionContext.create().observability, AliasResolver.empty)
    new Subsystem("local-policy-fixture", scopeContext = Some(global), configuration = config)
  }

  private def _directory(): Path =
    Files.createTempDirectory(Files.createDirectories(Path.of("target", "test-work")), "openai-daily-ledger-")

  private def _cleanup(path: Path, directory: Path): Unit = {
    Vector(path, path.resolveSibling(path.getFileName.toString + "-wal"),
      path.resolveSibling(path.getFileName.toString + "-shm")).foreach(Files.deleteIfExists(_))
    Files.deleteIfExists(directory)
    ()
  }

  "Local daily OpenAI policy" should {
    "initialize the component after the policy expires and refuse daily API preparation" in {
      Given("an expired Home policy and the existing managed daily store")
      val directory = _directory()
      val path = directory.resolve("allowance.sqlite")
      val subsystem = _subsystem(Some(path), instant = _end)
      try {
        When("the component initializes independently of an OpenAI request")
        val component = new ComponentFactory().createPrimaryC(ComponentCreate(subsystem, ComponentOrigin.Main)).TAKE
        component.port.get[OpenAiDailyMachineLedger].nonEmpty shouldBe true
        val binding = component.port.get[AiBoundedRecordBinding].get
        given ExecutionContext = ExecutionContext.create(Clock.fixed(_end, ZoneOffset.UTC))
        val request = AiTaskRequest("expired-policy", "review", AiTaskPackage("ref", "fixture", "review"),
          "{}", Set("structured-record"), Set.empty, "standard", 10000L, 0L, true, false,
          allowanceMode = AiTaskAllowanceMode.VerifiedDaily)
        val deadline = AiTaskDeadline.after(System.nanoTime(), 10000L)
        Then("the OpenAI route returns a configuration error before making a candidate or invoker available")
        Vector(binding.prepare(request, deadline), binding.prepareIncluded(request, deadline)).foreach {
          case Consequence.Failure(conclusion) => conclusion.display should include ("OpenAI daily allowance is not configured for the current UTC day")
          case Consequence.Success(_) => fail("An expired policy must not prepare OpenAI inference")
        }
        val routed = new AiBoundedRecordBinding {
          val limits = binding.limits
          override private[ai] def genericRoutes: Option[Vector[AiGenericRoute]] =
            Some(Vector(AiGenericRoute(AiGenericRouteKind.VerifiedDaily, binding, "openai", 10000L)))
          def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
              : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = binding.prepare(request, deadline)
        }
        val encoder = new AiGenericTaskEncoder {
          def encode(request: AiGenericTaskRequest): Consequence[AiTaskPackage] =
            Consequence.success(AiTaskPackage("ref", "fixture", "review"))
        }
        val supplied = AiGenericTaskRequest("expired-policy", "work", "result", AiGenericContextAccess.SuppliedContent,
          "low", "{}", Set("structured-record"), Set.empty, 10000L, 0L, 1024, 100,
          None, Some("caller"), None, true, Some("review"))
        val outcome = AiTaskRunner.runGeneric(supplied, encoder, Some(routed))
        outcome.decision shouldBe a [AiGenericTaskDecision.PreparationFailed]
        outcome.routeAttempts.map(_.route) shouldBe Vector(AiGenericRouteKind.VerifiedDaily)
        outcome.evidence.receipt shouldBe None
      } finally {
        subsystem.shutdownC()
        _cleanup(path, directory)
      }
    }

    "derive and expire evidence at UTC rollover without opening a provider connection" in {
      Given("a verified single-machine policy spanning two UTC days and an explicitly supplied clock")
      val local = _policy("single-machine")
      val prior = _first.minusSeconds(1)
      When("the effective evidence is selected on either side of UTC rollover")
      val before = local.evidence(_connection, 100, prior, () => prior)
      val previousday = local.evidence(_connection, 100, _first, () => _first).get
      val nextday = local.evidence(_connection, 100, _second, () => _second).get
      val groups = nextday.refreshDailyGroups(_connection, _second).get
      Then("the next UTC day has fresh evidence and the previous evidence is expired")
      before shouldBe None
      groups.map(_.allocation.daily.get.day.toString).distinct shouldBe Vector("2026-12-04")
      groups.forall(g => g.machineledger && g.externalTokens == 0) shouldBe true
      previousday.refreshDailyGroups(_connection, _second) shouldBe None
      local.evidence(_connection, 100, _end, () => _end) shouldBe None
      local.evidence(_connection.copy(project = Some("other")), 100, _first, () => _first) shouldBe None
      local.evidence(_connection, 50, _first, () => _first) shouldBe None
      _policy("assigned").evidence(_connection, 50, _first, () => _first) should not be empty
    }

    "require an explicit trusted Home share for assigned mode without fallback or widening" in {
      Given("an assigned Home policy and final percentage values from different configuration sources")
      val local = Some(_policy("assigned"))
      val valid = _configuration(Some(ConfigurationValue.NumberValue(BigDecimal(25))), ConfigurationOrigin.Home)
      val invalid = Vector(
        _configuration(None, ConfigurationOrigin.Home),
        _configuration(Some(ConfigurationValue.StringValue("100")), ConfigurationOrigin.Project),
        _configuration(Some(ConfigurationValue.ObjectValue(Map.empty)), ConfigurationOrigin.Home),
        _configuration(Some(ConfigurationValue.ListValue(Nil)), ConfigurationOrigin.Home),
        _configuration(Some(ConfigurationValue.NumberValue(BigDecimal("25.5"))), ConfigurationOrigin.Home),
        _configuration(Some(ConfigurationValue.NumberValue(BigDecimal(101))), ConfigurationOrigin.Home))
      When("the policy resolves the machine share using the final value and its Home provenance")
      val accepted = OpenAiDailyLocalPolicy.machineShare(Some(valid), local)
      val rejected = invalid.map(value => OpenAiDailyLocalPolicy.machineShare(Some(value), local))
      val isolated = OpenAiDailyLocalPolicy.machineShare(Some(valid), None)
      Then("only the trusted 25 percent is admitted and an isolated workflow cannot claim a shared machine cap")
      accepted shouldBe Some(25)
      rejected shouldBe Vector.fill(invalid.size)(None)
      isolated shouldBe None
    }

    "share reserved and settled usage across managed component instances and separate workflow contexts" in {
      Given("two components with the same Home-owned named store and separate caller workflow contexts")
      val directory = _directory()
      val path = directory.resolve("allowance.sqlite")
      val firstsubsystem = _subsystem(Some(path))
      val secondsubsystem = _subsystem(Some(path))
      val executor = Executors.newSingleThreadExecutor()
      try {
        When("the factories preflight their named stores and a worker reserves the shared allowance")
        val firstcomponent = new ComponentFactory().createPrimaryC(ComponentCreate(firstsubsystem, ComponentOrigin.Main)).TAKE
        val secondcomponent = new ComponentFactory().createPrimaryC(ComponentCreate(secondsubsystem, ComponentOrigin.Main)).TAKE
        val firststore = firstcomponent.port.get[OpenAiDailyMachineLedger].get.store
        val secondstore = secondcomponent.port.get[OpenAiDailyMachineLedger].get.store
        val firstcontext = ExecutionContext.create(Clock.fixed(_first, ZoneOffset.UTC))
        val secondcontext = ExecutionContext.create(Clock.fixed(_first, ZoneOffset.UTC))
        val original = firstcontext.dataStoreSpace
        val day = _first.atZone(ZoneOffset.UTC).toLocalDate
        val scope = OpenAiAllowanceScope("org-fixture", "openai-daily-group-1", day)
        val request = OpenAiAllowanceRequest(scope, "shared-request", "a" * 64, 30L, 20L)
        val grant = OpenAiAllowanceGrant(request, 1000L, day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant, "fixture")
        val verifier = new OpenAiAllowanceGrantVerifier { def verify(value: OpenAiAllowanceGrant): Boolean = value == grant }
        val firstledger = new OpenAiTaskAllowanceLedger(new StandardEntityStore, verifier, executor,
          now = () => _first, dailyStore = Some(firststore))
        val secondledger = new OpenAiTaskAllowanceLedger(new StandardEntityStore, verifier, executor,
          now = () => _first, dailyStore = Some(secondstore))
        val reserved = firstledger.dailyRoute(scope.organization, request.requestId)
          .reserve(request, grant, 0L, 10, System.nanoTime() + 5000000000L)(using firstcontext)
        val reservation = reserved match {
          case OpenAiDailyRouteResult.Reserved(value) => value
          case other => fail(s"Expected a shared daily reservation, got $other")
        }
        val observed = secondledger.dailyUsed(scope, 1000L)(using secondcontext)
        Then("a separately initialized component observes the same reservation without replacing the caller's store")
        observed shouldBe Right(50L)
        firstcontext.dataStoreSpace should be theSameInstanceAs original
        val workflowledger = new OpenAiTaskAllowanceLedger(new StandardEntityStore, verifier, executor, now = () => _first)
        workflowledger.dailyUsed(scope, 1000L)(using firstcontext) shouldBe Right(0L)
        When("the second component settles that reservation")
        val settled = secondledger.settle(reservation, 10L, 5L, "fixture-response")(using secondcontext)
        val used = firstledger.dailyUsed(scope, 1000L)(using firstcontext)
        val next = firstledger.dailyUsed(scope.copy(day = day.plusDays(1)), 1000L)(using firstcontext)
        Then("both components observe the settled amount and the next UTC day starts empty")
        settled shouldBe Right(())
        used shouldBe Right(15L)
        next shouldBe Right(0L)
      } finally {
        executor.shutdownNow()
        firstsubsystem.shutdownC()
        secondsubsystem.shutdownC()
        _cleanup(path, directory)
      }
    }

    "reject missing, non-Home or unusable shared storage during component initialization" in {
      Given("a local policy with missing, overridden, or unusable named storage")
      val directory = _directory()
      val path = directory.resolve("not-a-directory")
      Files.writeString(path, "fixture")
      val subsystems = Vector(_subsystem(None), _subsystem(Some(directory.resolve("overridden.sqlite")), ConfigurationOrigin.Project),
        _subsystem(Some(path.resolve("allowance.sqlite"))))
      try {
        When("each component factory initializes the local daily route")
        val results = subsystems.map(subsystem =>
          new ComponentFactory().createPrimaryC(ComponentCreate(subsystem, ComponentOrigin.Main)))
        Then("initialization fails before a quota operation or provider request can be admitted")
        results.foreach(_.isSuccess shouldBe false)
      } finally {
        subsystems.foreach(_.shutdownC())
        _cleanup(path, directory)
      }
    }

    "reject instance overrides of the Home-owned store path and policy through either alias" in {
      Given("a valid Home-owned shared store and component instances requesting different selection inputs")
      val directory = _directory()
      val path = directory.resolve("shared.sqlite")
      val subsystem = _subsystem(Some(path))
      val selector = ComponentDataStore.Request.forComponent(AiRuntimeComponent.componentId,
        OpenAiDailyMachineLedger.storeName).canonicalComponentSelector.get
      try {
        val baseline = new ComponentFactory().createPrimaryC(ComponentCreate(subsystem, ComponentOrigin.Main))
        baseline.isSuccess shouldBe true
        val overrides = Vector("cncf", "textus").flatMap { prefix => Vector(
          s"$prefix.local-data.$selector.daily-allowance.path" -> directory.resolve(s"$prefix-other.sqlite").toAbsolutePath.toString,
          s"$prefix.component.$selector.datastores.daily-allowance.policy" -> "external-default") }
        When("the factory initializes instances with the same-key and alternate-alias overrides")
        val results = overrides.zipWithIndex.map { case ((key, value), index) =>
          val metadata = ComponentInstanceMetadata(AiRuntimeComponent.name, instance = s"override-$index",
            config = Map(key -> value), componentId = Some(AiRuntimeComponent.componentId))
          new ComponentFactory().createPrimaryC(ComponentCreate(subsystem, ComponentOrigin.Main).withInstanceMetadata(metadata))
        }
        Then("all overrides fail before opening a replacement ledger")
        results.foreach(_.isSuccess shouldBe false)
        Vector("cncf", "textus").foreach { prefix =>
          Files.exists(directory.resolve(s"$prefix-other.sqlite")) shouldBe false
        }
      } finally {
        subsystem.shutdownC()
        _cleanup(path, directory)
      }
    }

    "keep the admitted Home ledger when the owner global parameters select another alias and path" in {
      Given("a trusted Home ledger and a global runtime selecting a different policy and file")
      val directory = _directory()
      val path = directory.resolve("home.sqlite")
      val other = directory.resolve("global.sqlite")
      val selector = ComponentDataStore.Request.forComponent(AiRuntimeComponent.componentId,
        OpenAiDailyMachineLedger.storeName).canonicalComponentSelector.get
      val globalconfiguration = Map(
        s"textus.component.$selector.datastores.daily-allowance.policy" -> ConfigurationValue.StringValue("local-only"),
        s"textus.local-data.$selector.daily-allowance.path" -> ConfigurationValue.StringValue(other.toAbsolutePath.toString))
      val subsystem = _subsystem(Some(path), globalconfiguration = globalconfiguration)
      try {
        When("the component admits its Home selection before CNCF binds the managed store")
        val created = new ComponentFactory().createPrimaryC(ComponentCreate(subsystem, ComponentOrigin.Main))
        Then("only the admitted Home file is opened and the unrelated global file is not created")
        created.isSuccess shouldBe true
        Files.exists(path) shouldBe true
        Files.exists(other) shouldBe false
      } finally {
        subsystem.shutdownC()
        Files.deleteIfExists(other)
        _cleanup(path, directory)
      }
    }

    "reject outer whitespace instead of trimming a Home path into another database" in {
      Given("an existing Home-selected filename with an outer space and an absent trimmed filename")
      val directory = _directory()
      val path = directory.resolve("existing.sqlite ")
      val trimmed = directory.resolve("existing.sqlite")
      Files.createFile(path)
      val subsystem = _subsystem(Some(path))
      try {
        When("the factory validates the Home ledger path")
        val created = new ComponentFactory().createPrimaryC(ComponentCreate(subsystem, ComponentOrigin.Main))
        Then("initialization fails without opening the trimmed destination or modifying the original file")
        created.isSuccess shouldBe false
        Files.exists(trimmed) shouldBe false
        Files.size(path) shouldBe 0L
      } finally {
        subsystem.shutdownC()
        Files.deleteIfExists(trimmed)
        _cleanup(path, directory)
      }
    }
  }
}
