package org.simplemodeling.textus.ai.provider.openai

import java.net.URI
import java.nio.file.{Files, Path}
import java.nio.file.attribute.PosixFilePermissions
import java.time.{Clock, Instant, ZoneOffset}
import java.util.concurrent.Executors
import io.circe.Json
import org.goldenport.Consequence
import org.goldenport.cncf.component.{Component, ComponentCreate, ComponentInstanceMetadata, ComponentOrigin}
import org.goldenport.cncf.config.{RuntimeConfig, RuntimeFileConfigLoader}
import org.goldenport.cncf.context.{ExecutionContext, GlobalRuntimeContext}
import org.goldenport.cncf.datastore.ComponentDataStore
import org.goldenport.cncf.entity.StandardEntityStore
import org.goldenport.cncf.path.AliasResolver
import org.goldenport.cncf.spi.SpiSelection
import org.goldenport.cncf.spi.ai.runner.{AiExecutionClass, AiRecordRequest}
import org.goldenport.cncf.subsystem.Subsystem
import org.goldenport.configuration.{Configuration, ConfigurationOrigin, ConfigurationResolution, ConfigurationResolver, ConfigurationTrace, ConfigurationValue, ResolvedConfiguration}
import org.goldenport.configuration.source.ConfigurationSource
import org.goldenport.configuration.source.file.ConfigTextDecoder
import org.goldenport.protocol.Property
import org.goldenport.record.Record
import org.goldenport.schema.XSemiStructuredData
import org.scalatest.{GivenWhenThen, OptionValues}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.simplemodeling.textus.ai.ComponentFactory
import org.simplemodeling.textus.ai.runtime.*
import org.simplemodeling.textus.airuntime.AiRuntimeComponent
import scala.jdk.CollectionConverters.*

/**
  * @since   Dec.  3, 2026
  * @version Dec.  8, 2026
  */
final class OpenAiDailyLocalPolicySpec extends AnyWordSpec with Matchers with GivenWhenThen with OptionValues {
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
      globalconfiguration: Map[String, ConfigurationValue] = Map.empty, instant: Instant = _first,
      policyMode: String = "single-machine", home: Map[String, ConfigurationValue] = Map.empty,
      daily: Boolean = true): Subsystem = {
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
    val document = XSemiStructuredData.toJson(_policy_record(policyMode)).TAKE
    val policyvalue = ConfigTextDecoder.decode("config.json", Json.obj(policykey -> document).noSpaces).TAKE.values(policykey)
    val all = values ++ home ++ Option.when(daily)(policykey -> policyvalue).toMap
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

  private def _with_home(test: Path => Unit): Unit = {
    val home = _directory().toAbsolutePath
    try test(home) finally {
      scala.util.Using.resource(Files.walk(home))(_.iterator().asScala.toVector.reverse.foreach(Files.deleteIfExists))
    }
  }

  private def _write_home_settings(home: Path, share: Int, keys: Vector[(String, Json)],
      project: String = "proj_credit", separate: Boolean = true): Path = {
    val strings = Vector("textus.ai.profile" -> "mini-api", "textus.ai.bounded-task.openai" -> "true",
      "textus.ai.openai.organization" -> "org-fixture", "textus.ai.openai.project" -> "proj_daily",
      "textus.ai.openai.model" -> "gpt-5.6-terra", OpenAiPrepaidCredit.configurationKey -> OpenAiPrepaidCredit.mode) ++
      Option.when(separate)(Vector("textus.ai.bounded-task.openai-prepaid.project" -> project,
        "textus.ai.bounded-task.openai-prepaid.model" -> "gpt-6.2-sol")).toVector.flatten
    val policy = XSemiStructuredData.toJson(_policy_record("assigned")).TAKE.mapObject(
      _.add("project", Json.fromString("proj_daily")))
    val settings = strings.map((key, value) => key -> Json.fromString(value)) ++ Vector(
      OpenAiDailyLocalPolicy.configurationKey -> policy,
      OpenAiDailyLocalPolicy.machineShareKey -> Json.fromInt(share),
      "textus.ai.bounded-task.openai-daily-margin-percent" -> Json.fromInt(10)) ++ keys
    val path = Files.createDirectories(home.resolve(".textus")).resolve("config.json")
    Files.writeString(path, Json.obj(settings*).noSpaces)
  }

  private def _file_source(path: Path, origin: ConfigurationOrigin = ConfigurationOrigin.Home): ConfigurationSource = {
    val rank = origin match {
      case ConfigurationOrigin.Home => ConfigurationSource.Rank.Home
      case ConfigurationOrigin.Arguments => ConfigurationSource.Rank.Arguments
      case ConfigurationOrigin.Cwd => ConfigurationSource.Rank.Cwd
      case _ => ConfigurationSource.Rank.Project
    }
    ConfigurationSource.File(origin, path, rank, new RuntimeFileConfigLoader)
  }

  private def _write_key_file(path: Path, values: Vector[(String, String)], mode: String = "rw-------"): Path = {
    Files.createDirectories(path.getParent)
    if (!Files.exists(path)) Files.createFile(path,
      PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(mode)))
    val content = if (path.getFileName.toString.endsWith(".json"))
      Json.obj(values.map((key, value) => key -> Json.fromString(value))*).noSpaces
    else values.map((key, value) => s"$key: $value").mkString("\n") + "\n"
    Files.writeString(path, content)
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
    "admit owner-only split and combined Home credentials through the actual resolver" in {
      Given("two distinct synthetic projects and credentials in a temporary Home configuration")
      _with_home { home =>
        import OpenAiHostEvidenceVerifier.ApiKey
        val values = Vector(ApiKey.Daily.key -> "fixture-daily-secret", ApiKey.Prepaid.key -> "fixture-prepaid-secret")
        val yaml = home.resolve(".cncf/config.yaml")
        val json = home.resolve(".cncf/config.json")
        val layouts = Vector(None, Some(yaml -> ConfigurationOrigin.Home), Some(json -> ConfigurationOrigin.Home),
          Some(yaml -> ConfigurationOrigin.Arguments))

        When("the resolver loads combined settings, split JSON or YAML, or launcher-forwarded YAML")
        for {
          layout <- layouts
          share <- Vector(50, 0)
        } {
          val keys = if (layout.nonEmpty) Vector.empty else values.map((name, value) => name -> Json.fromString(value))
          val settings = _write_home_settings(home, share, keys)
          val sources = Vector(_file_source(settings)) ++ layout.map { case (path, origin) =>
            _file_source(_write_key_file(path, values), origin)
          }
          val resolved = ConfigurationResolver.default.resolve(sources).TAKE
          Then("the final Home keys resolve to separate connections in either daily share mode")
          values.foreach { case (key, _) =>
            val (path, origin) = layout.getOrElse(settings -> ConfigurationOrigin.Home)
            resolved.trace.get(key).map(value => value.sourceId -> value.origin) shouldBe Some(Some(path.toString) -> origin)
          }
          val base = OpenAiConfig._from_configuration(resolved, Some(home)).value
          val credit = OpenAiPrepaidCredit._connection_c(Some(resolved), base, share > 0, Some(home)).TAKE
          (base.apiKey == values.head._2 && credit.apiKey == values.last._2) shouldBe true
          (base.project, credit.project) shouldBe (Some("proj_daily"), Some("proj_credit"))
        }
        When("prepaid-only is configured with just the base connection")
        val settings = _write_home_settings(home, 0, Vector.empty, separate = false)
        layouts.flatten.foreach { case (path, origin) =>
          val keyfile = _write_key_file(path, values.take(1))
          val resolved = ConfigurationResolver.default.resolve(Vector(_file_source(settings), _file_source(keyfile, origin))).TAKE
          val base = OpenAiConfig._from_configuration(resolved, Some(home)).value
          Then("the trusted base key still supports prepaid")
          OpenAiPrepaidCredit._connection_c(Some(resolved), base, false, Some(home)).TAKE shouldBe base
        }
      }
    }

    "refuse overrides concealed by launcher precedence while preserving the final file identity" in {
      Given("the launcher forwards a Home YAML credential file as an argument file")
      _with_home { home =>
        import OpenAiHostEvidenceVerifier.ApiKey
        val keys = Vector(ApiKey.Daily -> "fixture-daily-secret", ApiKey.Prepaid -> "fixture-prepaid-secret")
        val values = keys.map((key, value) => key.key -> value)
        val yaml = _write_key_file(home.resolve(".cncf/config.yaml"), values)
        val forwarded = _file_source(yaml, ConfigurationOrigin.Arguments)
        val settings = _file_source(_write_home_settings(home, 50, Vector.empty))

        When("another source would override the same credential at native Home precedence")
        for {
          (credential, value) <- keys
          competing <- Vector(
            _file_source(_write_key_file(home.resolve("project/config.yaml"), Vector(credential.key -> value)), ConfigurationOrigin.Project),
            _file_source(_write_key_file(home.resolve("cwd/config.yaml"), Vector(credential.key -> value)), ConfigurationOrigin.Cwd),
            ConfigurationSource.Env(Map(credential.key -> value)),
            _file_source(_write_key_file(home.resolve("extra/config.yaml"), Vector(credential.key -> value)), ConfigurationOrigin.Arguments)
          )
        } {
          val resolved = ConfigurationResolver.default.resolve(Vector(settings, competing, forwarded)).TAKE
          Then("a matching value and the forwarded file's winning path cannot hide the competing source")
          resolved.trace.get(credential.key).flatMap(_.sourceId) shouldBe Some(yaml.toString)
          OpenAiHostEvidenceVerifier._trusted_home_api_key(resolved, credential, Some(home)).isEmpty shouldBe true
        }

        When("an owner-only Home JSON file is read by discovery or supplied as an argument file")
        val json = _write_key_file(home.resolve(".cncf/config.json"), values)
        Then("the JSON is trusted only with its native Home origin")
        OpenAiConfig._from_configuration(ConfigurationResolver.default.resolve(Vector(settings, _file_source(json))).TAKE,
          Some(home)).nonEmpty shouldBe true
        OpenAiConfig._from_configuration(ConfigurationResolver.default.resolve(
          Vector(settings, _file_source(json, ConfigurationOrigin.Arguments))).TAKE, Some(home)).isEmpty shouldBe true

        When("the canonical Home files are group-readable")
        Files.setPosixFilePermissions(yaml, PosixFilePermissions.fromString("rw-r-----"))
        Files.setPosixFilePermissions(json, PosixFilePermissions.fromString("rw-r-----"))
        Then("neither file supplies a trusted credential")
        Vector(forwarded, _file_source(json)).foreach { source =>
          OpenAiConfig._from_configuration(ConfigurationResolver.default.resolve(Vector(settings, source)).TAKE,
            Some(home)).isEmpty shouldBe true
        }
      }
    }

    "refuse overriding or unseparated Home credentials without resurrecting earlier keys" in {
      Given("a resolved split configuration with independently provisioned daily and prepaid keys")
      _with_home { home =>
        import OpenAiHostEvidenceVerifier.ApiKey
        val daily = ApiKey.Daily.key -> "fixture-daily-secret"
        val prepaid = ApiKey.Prepaid.key -> "fixture-prepaid-secret"
        val yaml = home.resolve(".cncf/config.yaml")
        val settings = _write_home_settings(home, 50, Vector.empty)
        val loader = ConfigurationResolver.default
        _write_key_file(yaml, Vector(daily, prepaid))
        val sources = Vector(_file_source(settings), _file_source(yaml))
        val initial = loader.resolve(sources).TAKE
        val base = OpenAiConfig._from_configuration(initial, Some(home)).value
        def _base_(config: ResolvedConfiguration) = OpenAiConfig._from_configuration(config, Some(home))
        def _credit_(config: ResolvedConfiguration) =
          OpenAiPrepaidCredit._connection_c(Some(config), base, true, Some(home))

        When("Project, environment or arguments win for either credential")
        for {
          key <- Vector(ApiKey.Daily, ApiKey.Prepaid)
          after <- Vector(
            _file_source(_write_key_file(home.resolve("checkout/config.yaml"), Vector(key.key -> "fixture-later")), ConfigurationOrigin.Project),
            ConfigurationSource.Env(Map(key.key -> "fixture-later")),
            ConfigurationSource.Args(Map(key.key -> "fixture-later")))
        } {
          val overridden = loader.resolve(sources :+ after).TAKE
          Then("the final value is refused and the earlier value is unavailable to the connection")
          OpenAiHostEvidenceVerifier._trusted_home_api_key(overridden, key, Some(home)).isEmpty shouldBe true
          if (key == ApiKey.Daily) _base_(overridden).isEmpty shouldBe true
          else _credit_(overridden).isSuccess shouldBe false
        }

        When("resolved values and their recorded source disagree, or the keys use an unapproved Home file")
        val mixed = initial.copy(configuration = Configuration(initial.configuration.values.updated(daily._1,
          ConfigurationValue.StringValue("fixture-mismatched"))))
        _base_(mixed).isEmpty shouldBe true
        val other = _write_key_file(home.resolve(".cncf/other.yaml"), Vector(daily, prepaid))
        _base_(loader.resolve(Vector(_file_source(other), _file_source(settings))).TAKE).isEmpty shouldBe true
        val copied = loader.resolve(sources :+ ConfigurationSource.Env(Map(daily))).TAKE
        _base_(copied).isEmpty shouldBe true
        Files.delete(yaml)
        Files.createSymbolicLink(yaml, other.getFileName)
        _base_(loader.resolve(sources).TAKE).isEmpty shouldBe true
        Files.delete(yaml)
        _write_key_file(yaml, Vector(daily, prepaid))
        val outside = Files.createDirectory(home.resolve("other"))
        val child = Files.createDirectory(outside.resolve("child"))
        _write_key_file(outside.resolve("config.yaml"), Vector(daily, prepaid))
        val alias = Files.createSymbolicLink(yaml.resolveSibling("alias"), child)
        val aliaspath = alias.resolve("../config.yaml")
        val redirected = loader.resolve(Vector(_file_source(settings), _file_source(aliaspath))).TAKE
        redirected.trace.get(daily._1).flatMap(_.sourceId) shouldBe Some(aliaspath.toString)
        _base_(redirected).isEmpty shouldBe true

        When("the credential file is group-readable or repeats the daily key")
        Files.setPosixFilePermissions(yaml, PosixFilePermissions.fromString("rw-r-----"))
        _base_(loader.resolve(sources).TAKE).isEmpty shouldBe true
        Files.setPosixFilePermissions(yaml, PosixFilePermissions.fromString("rw-------"))
        _write_key_file(yaml, Vector(daily, prepaid._1 -> daily._2))
        val samekey = loader.resolve(sources).TAKE
        _credit_(samekey).isSuccess shouldBe false

        When("the prepaid project repeats the daily project or is taken from the CNCF credential file")
        _write_key_file(yaml, Vector(daily, prepaid))
        _write_home_settings(home, 50, Vector.empty, project = "proj_daily")
        _credit_(loader.resolve(sources).TAKE).isSuccess shouldBe false
        _write_key_file(yaml, Vector(daily, prepaid, "textus.ai.bounded-task.openai-prepaid.project" -> "proj_cncfoverride"))
        val overriddenproject = loader.resolve(Vector(_file_source(settings), _file_source(yaml))).TAKE
        _credit_(overriddenproject).isSuccess shouldBe false
      }
    }

    "bind a separate prepaid project only from a complete trusted Home connection" in {
      Given("a daily project and a separate complete prepaid connection declared at Home")
      val prefix = "textus.ai.bounded-task.openai-prepaid."
      val model = "gpt-6.1-sol"
      val prepaid = Map(
        prefix + "project" -> ConfigurationValue.StringValue("proj_credit"),
        prefix + "api-key" -> ConfigurationValue.StringValue("fixture-credit-key"),
        prefix + "model" -> ConfigurationValue.StringValue(model))
      val subsystem = _subsystem(None, home = prepaid + (
        "textus.ai.openai.project" -> ConfigurationValue.StringValue("proj_daily")))
      val settings = subsystem.configuration
      val base = OpenAiConfig.fromConfiguration(settings).getOrElse(fail("Missing fixture OpenAI connection"))

      When("the prepaid connection resolves against the daily connection")
      val selected = OpenAiPrepaidCredit.connectionC(Some(settings), base, separate = true).TAKE

      Then("it chooses the prepaid project and credential in the same organization")
      selected.project shouldBe Some("proj_credit")
      selected.organization shouldBe base.organization
      selected.apiKey shouldBe "fixture-credit-key"
      selected.model shouldBe model
      base.project shouldBe Some("proj_daily")
      OpenAiPrepaidCredit.executionsC(Some(settings)).TAKE(AiExecutionClass.StandardWork).model shouldBe model

      val untrusted = settings.copy(trace = ConfigurationTrace.empty)
      And("partial and untrusted overrides fail without changing the daily connection")
      OpenAiPrepaidCredit.connectionC(Some(untrusted), base).isSuccess shouldBe false
      val incomplete = settings.copy(configuration =
        Configuration(settings.configuration.values - (prefix + "api-key")))
      OpenAiPrepaidCredit.connectionC(Some(incomplete), base).isSuccess shouldBe false
      OpenAiPrepaidCredit.connectionC(None, base).TAKE shouldBe base
      OpenAiPrepaidCredit.connectionC(None, base, separate = true).isSuccess shouldBe false
      OpenAiPrepaidCredit.connectionC(Some(settings), base.copy(project = None),
        separate = true).isSuccess shouldBe false
      OpenAiPrepaidCredit.connectionC(Some(settings), base.copy(project = selected.project),
        separate = true).isSuccess shouldBe false
      OpenAiPrepaidCredit.connectionC(Some(settings), base.copy(apiKey = selected.apiKey),
        separate = true).isSuccess shouldBe false
      val padded = _subsystem(None, home = prepaid ++ Map(
        "textus.ai.openai.project" -> ConfigurationValue.StringValue("proj_daily"),
        prefix + "api-key" -> ConfigurationValue.StringValue(base.apiKey + " ")))
      try OpenAiPrepaidCredit.connectionC(Some(padded.configuration), base,
        separate = true).isSuccess shouldBe false
      finally padded.shutdownC()
    }

    "reject prepaid fallback from a legacy single daily allocation at initialization" in {
      Given("a valid legacy daily allocation and separate prepaid connection with nonzero daily share")
      val directory = _directory()
      val path = directory.resolve("legacy-daily-with-prepaid.sqlite")
      val allocation = """{"organization":"org-fixture","project":"proj_daily","origin":"https://api.openai.com",
        |"model":"gpt-5.6-terra","modelPool":"openai-daily-group-2","inputTokenCeiling":1050000,"maxOutputTokens":32,
        |"fullCostMicros":6000000,"daily":{"day":"2026-12-03","limitTokens":10000000,
        |"validFrom":"2026-12-03T00:00:00Z","expiresAt":"2026-12-04T00:00:00Z","provenance":"fixture"}}""".stripMargin
      val settings = Map(
        "textus.ai.profile" -> "mini-api",
        "textus.ai.openai.project" -> "proj_daily",
        "textus.ai.bounded-task.openai-daily-margin-percent" -> "10",
        "textus.ai.bounded-task.openai-allocation" -> allocation,
        "textus.ai.bounded-task.openai-prepaid.project" -> "proj_credit",
        "textus.ai.bounded-task.openai-prepaid.api-key" -> "fixture-credit-key",
        "textus.ai.bounded-task.openai-prepaid.model" -> "gpt-6.2-sol",
        OpenAiPrepaidCredit.configurationKey -> OpenAiPrepaidCredit.mode
      ).view.mapValues(ConfigurationValue.StringValue(_)).toMap
      val subsystem = _subsystem(Some(path), home = settings, daily = false)
      try {
        When("the component tries to install both routes")
        val result = new ComponentFactory().createPrimaryC(ComponentCreate(subsystem, ComponentOrigin.Main))
        Then("initialization refuses prepaid fallback without verified daily groups")
        result.isSuccess shouldBe false
        result.display should include("Prepaid fallback requires verified daily groups")
      } finally {
        subsystem.shutdownC()
        _cleanup(path, directory)
      }
    }

    "dispatch prepaid work with the model and effort assigned to its execution class" in {
      Given("a zero-share Home profile and a scoped prepaid transport fixture")
      val directory = _directory()
      val path = directory.resolve("prepaid-execution-classes.sqlite")
      val settings = Map(
        "textus.ai.profile" -> ConfigurationValue.StringValue("mini-api"),
        "textus.ai.openai.project" -> ConfigurationValue.StringValue("proj_fixture"),
        "textus.ai.openai.model" -> ConfigurationValue.StringValue("gpt-6.2-sol"),
        OpenAiDailyLocalPolicy.machineShareKey -> ConfigurationValue.NumberValue(BigDecimal(0)),
        OpenAiPrepaidCredit.configurationKey -> ConfigurationValue.StringValue(OpenAiPrepaidCredit.mode))
      val subsystem = _subsystem(Some(path), home = settings, daily = false)
      try {
        val component = new ComponentFactory().createPrimaryC(ComponentCreate(subsystem, ComponentOrigin.Main)).TAKE
        component.port.get[AiProviderPing.Routes].get.selected().map(_.kind) shouldBe Vector(AiGenericRouteKind.ProviderPrepaidCredit)
        val connection = OpenAiConfig.fromConfiguration(subsystem.configuration).get
        val store = component.port.get[OpenAiDailyMachineLedger].get.store
        val executions = OpenAiPrepaidCredit.executionsC(Some(subsystem.configuration)).TAKE
        val sent = scala.collection.mutable.ArrayBuffer.empty[(String, String, Boolean)]
        def _transport_(selected: OpenAiRuntimeConfig, responses: Boolean): AiTaskManagedPost = new AiTaskManagedPost {
          override def isQualified = true
          def post(body: Json, timeoutMillis: Long, maxResponseBytes: Int): Either[String, (Int, Option[String], String)] = {
            val model = body.hcursor.get[String]("model").toOption.get
            val effort = if (responses) body.hcursor.downField("reasoning").get[String]("effort").toOption.get
              else body.hcursor.get[String]("reasoning_effort").toOption.get
            model shouldBe selected.model
            sent.synchronized { sent += ((model, effort, responses)) }
            if (responses) {
              body.hcursor.downField("messages").succeeded shouldBe false
              body.hcursor.downField("reasoning_effort").succeeded shouldBe false
              Right((200, Some("req_class_fixture"),
                s"""{"object":"response","id":"response-fixture","model":"$model","status":"completed","usage":{"input_tokens":6,"output_tokens":2,"total_tokens":8},"output":[{"type":"message","role":"assistant","status":"completed","content":[{"type":"output_text","text":"{}"}]}]}"""))
            } else Right((200, Some("req_class_fixture"),
              s"""{"model":"$model","usage":{"total_tokens":8},"choices":[{"finish_reason":"stop","message":{"content":"{}"}}]}"""))
          }
        }
        val binding = OpenAiPrepaidCredit.binding(connection, store, executions, (selected, _) => _transport_(selected, false),
          responsesTransport = Some((selected, _) => _transport_(selected, true)))
        val route = AiGenericRoute(AiGenericRouteKind.ProviderPrepaidCredit, binding, "openai", 10000L)
        val generic = new AiBoundedRecordBinding {
          val limits = binding.limits
          override private[ai] def genericRoutes: Option[Vector[AiGenericRoute]] = Some(Vector(route))
          def prepare(request: AiTaskRequest, deadline: AiTaskDeadline)(using ExecutionContext)
              : Consequence[(Vector[AiTaskCandidate], AiTaskInvoker)] = binding.prepare(request, deadline)
        }
        val fixture = new Component() {}
        fixture.withPort(Component.Port.input(generic))
        val provider = new TextusAiRunnerProvider(fixture)
        given ExecutionContext = ExecutionContext.create(Clock.fixed(_first, ZoneOffset.UTC))
        val supplied = new java.util.function.Supplier[Consequence[String]] {
          def get(): Consequence[String] = Consequence.success("Review this fixture.")
        }
        def execute(id: String, reasoning: String, exactModel: Option[String] = None) = {
          val profile = AiProfileConfig.fromConfiguration(exactModel.map { model =>
            val values = Map(
              "textus.ai.thinking-models.independent-technical-review.execution-class" ->
                ConfigurationValue.StringValue("advanced-thinking"),
              "textus.ai.thinking-models.independent-technical-review.api.model" -> ConfigurationValue.StringValue(model))
            ResolvedConfiguration(Configuration(values), ConfigurationTrace.empty)
          })
          val wire = Json.obj(
            "id" -> Json.fromString(id), "workIdentity" -> Json.fromString(id),
            "resultIdentity" -> Json.fromString("fixture-review"),
            "thinkingModel" -> Json.fromString("independent-technical-review"),
            "workKind" -> Json.fromString("program-repair"), "contextAccess" -> Json.fromString("supplied-content"),
            "reasoning" -> Json.fromString(reasoning), "requiredCapabilities" -> Json.arr(Json.fromString("structured-record")),
            "requiredTools" -> Json.arr(), "maxLatencyMillis" -> Json.fromInt(10000), "budgetMicrounits" -> Json.fromInt(0),
            "maxOutputCharacters" -> Json.fromInt(4096), "maxInputBytes" -> Json.fromInt(4096), "callerEligible" -> Json.False)
          new TextusAiRunner(provider, SpiSelection(), profile).generateRecord(
            AiRecordRequest("", Record.dataAuto("type" -> "object"),
              properties = Vector(Property("textus-ai.generic-dispatch.encoder", supplied, None)),
              metadata = Map("ai.task.contract" -> "textus-ai.generic-dispatch.v1", "ai.task.generic" -> wire.noSpaces))).TAKE
        }

        When("the typed record interface receives all five issued work classes and an incompatible model pin")
        val results = AiExecutionClass.values.toVector.map(work => execute(work.id, work.id))
        val mismatched = execute("pinned-review", "simple-thinking", Some("gpt-6.2-sol"))

        Then("only the five eligible requests reach prepaid, with the configured model and reasoning effort")
        results.foreach { result =>
          result.metadata.get("ai.task.disposition") shouldBe Some("api-completed")
          result.metadata.get("ai.usage.reservation_basis") shouldBe Some(OpenAiPrepaidCredit.basis)
        }
        val expected = Map(
          AiExecutionClass.SimpleWork -> ("gpt-6.1-terra", "low", false),
          AiExecutionClass.SimpleThinking -> ("gpt-6.1-terra", "medium", false),
          AiExecutionClass.StandardWork -> ("gpt-6.2-sol", "medium", false),
          AiExecutionClass.AdvancedThinking -> ("gpt-6.2-sol", "high", false),
          AiExecutionClass.DeepThinking -> ("gpt-6-astra", "medium", true))
        sent.toVector shouldBe AiExecutionClass.values.toVector.map(expected)
        results(AiExecutionClass.values.toVector.indexOf(AiExecutionClass.DeepThinking)).metadata.get("ai.usage.total_tokens") shouldBe Some("8")
        mismatched.metadata.get("ai.task.disposition") shouldBe Some("api-declined")
        mismatched.metadata.get("ai.usage.reservation_basis") shouldBe None
      } finally {
        subsystem.shutdownC()
        _cleanup(path, directory)
      }
    }

    "accept prepaid execution settings only from trusted Home configuration" in {
      Given("an effective model or effort setting with a recorded origin")
      val model = "textus.ai.openai.model"
      val effort = "textus.ai.bounded-task.openai-prepaid.execution-classes.standard-work.effort"
      val source = Path.of(System.getProperty("user.home"), ".textus", "config.json").toString
      def settings(key: String, text: String, origin: ConfigurationOrigin) = {
        val value = ConfigurationValue.StringValue(text)
        ResolvedConfiguration(Configuration(Map(key -> value)),
          ConfigurationTrace(Map(key -> ConfigurationResolution(key, value, origin, Nil, Some("file"), Some(source)))))
      }

      When("the class table is resolved using each provenance")
      def standard(config: ResolvedConfiguration) =
        OpenAiPrepaidCredit.executionsC(Some(config)).TAKE(AiExecutionClass.StandardWork)

      Then("Home configures the default class and a project value does not override it")
      standard(settings(model, "gpt-6.1-terra", ConfigurationOrigin.Home)).model shouldBe "gpt-6.1-terra"
      standard(settings(model, "gpt-6.1-terra", ConfigurationOrigin.Project)).model shouldBe "gpt-6.2-sol"
      standard(settings(effort, "high", ConfigurationOrigin.Home)).effort shouldBe "high"
      OpenAiPrepaidCredit.executionsC(Some(settings(effort, "high", ConfigurationOrigin.Project))).isSuccess shouldBe false
      OpenAiPrepaidCredit.executionsC(Some(settings(effort, "invalid", ConfigurationOrigin.Home))).isSuccess shouldBe false
    }

    "offer prepaid ping at zero daily share with missing or invalid daily settings" in {
      Given("a prepaid host with zero daily share and a managed credit observation store")
      val directory = _directory()
      val path = directory.resolve("prepaid-without-daily.sqlite")
      val settings = Map(
        "textus.ai.profile" -> ConfigurationValue.StringValue("mini-api"),
        "textus.ai.openai.project" -> ConfigurationValue.StringValue("proj_fixture"),
        OpenAiPrepaidCredit.configurationKey -> ConfigurationValue.StringValue(OpenAiPrepaidCredit.mode),
        OpenAiDailyLocalPolicy.machineShareKey -> ConfigurationValue.NumberValue(BigDecimal(0)))
      val brokenDaily = Map(
        OpenAiDailyLocalPolicy.configurationKey -> ConfigurationValue.StringValue("invalid daily policy"),
        OpenAiDailyEvidenceSource.configurationKey -> ConfigurationValue.StringValue("invalid daily evidence source"),
        "textus.ai.bounded-task.openai-groups" -> ConfigurationValue.StringValue("invalid daily groups"),
        "textus.ai.bounded-task.openai-daily-margin-percent" -> ConfigurationValue.StringValue("invalid daily margin"))
      try {
        When("the hosted routes initialize with absent or invalid daily settings")
        Vector(Map.empty[String, ConfigurationValue], brokenDaily).foreach { dailySettings =>
          val subsystem = _subsystem(Some(path), home = settings ++ dailySettings, daily = false)
          try {
            val component = new ComponentFactory().createPrimaryC(ComponentCreate(subsystem, ComponentOrigin.Main)).TAKE
            Then("daily dispatch is unavailable and the prepaid route remains available")
            val routes = component.port.get[AiProviderPing.Routes].get
            routes.selected().map(_.kind) shouldBe Vector(AiGenericRouteKind.ProviderPrepaidCredit)
            given ExecutionContext = ExecutionContext.create(Clock.fixed(_first, ZoneOffset.UTC))
            val daily = AiProviderPing.run(AiProviderPing.Target.Daily, routes)
            daily.hcursor.get[String]("status").toOption shouldBe Some("unavailable")
            val credit = AiProviderPing.run(AiProviderPing.Target.Credit, routes)
            credit.hcursor.get[String]("reason").toOption.get should include ("use api-prepaid")
          } finally subsystem.shutdownC()
        }
        When("the same invalid daily settings are used with a positive share")
        val enabled = _subsystem(Some(path), home = settings ++ brokenDaily +
          (OpenAiDailyLocalPolicy.machineShareKey -> ConfigurationValue.NumberValue(BigDecimal(100))), daily = false)
        Then("initialization rejects the invalid daily configuration")
        try new ComponentFactory().createPrimaryC(ComponentCreate(enabled, ComponentOrigin.Main)).isSuccess shouldBe false
        finally enabled.shutdownC()
      } finally _cleanup(path, directory)
    }

    "retain exhaustion on the UTC day when the provider response arrives" in {
      Given("a prepaid response that crosses the UTC day boundary")
      val directory = _directory()
      val path = directory.resolve("prepaid-cross-midnight.sqlite")
      val connection = _connection.copy(project = Some("proj_fixture"))
      val settings = Map(
        "textus.ai.profile" -> ConfigurationValue.StringValue("mini-api"),
        "textus.ai.openai.project" -> ConfigurationValue.StringValue(connection.project.get),
        OpenAiPrepaidCredit.configurationKey -> ConfigurationValue.StringValue(OpenAiPrepaidCredit.mode))
      val subsystem = _subsystem(Some(path), home = settings, daily = false)
      try {
        val component = new ComponentFactory().createPrimaryC(ComponentCreate(subsystem, ComponentOrigin.Main)).TAKE
        val store = component.port.get[OpenAiDailyMachineLedger].get.store
        val now = new java.util.concurrent.atomic.AtomicReference[Instant](_second.minusSeconds(1))
        val clock = new Clock {
          def getZone: java.time.ZoneId = ZoneOffset.UTC
          override def withZone(zone: java.time.ZoneId): Clock = Clock.fixed(now.get(), zone)
          def instant(): Instant = now.get()
        }
        given ExecutionContext = ExecutionContext.create(clock)
        val calls = new java.util.concurrent.atomic.AtomicInteger()
        val post = new AiTaskManagedPost {
          override def isQualified = true
          def post(body: Json, timeoutMillis: Long, maxResponseBytes: Int): Either[String, (Int, Option[String], String)] = {
            calls.incrementAndGet()
            now.set(_second)
            Right((429, Some("req_fixture"), """{"error":{"code":"credit_balance_exhausted"}}"""))
          }
        }
        val route = AiGenericRoute(AiGenericRouteKind.ProviderPrepaidCredit,
          OpenAiPrepaidCredit.binding(connection, store, _ => post), "openai", 10000L)
        def ping(): Json = AiProviderPing.run(AiProviderPing.Target.PrepaidCredit, AiProviderPing.Routes(
          () => Vector(route), _ => Left("No local credit balance"), (_, _) => Left("No daily route")))
        When("the provider reports exhaustion just after midnight")
        ping().hcursor.get[String]("reason").toOption shouldBe Some(OpenAiPrepaidCredit.exhausted)
        ping().hcursor.get[String]("reason").toOption shouldBe Some(OpenAiPrepaidCredit.deferred)
        Then("the same day is deferred without another provider call")
        calls.get() shouldBe 1
      } finally {
        subsystem.shutdownC()
        _cleanup(path, directory)
      }
    }

    "recheck prepaid credit on the first access after 00:00 UTC without local reservations" in {
      Given("a scoped prepaid organization and project with a shared host store and no grant")
      val directory = _directory()
      val path = directory.resolve("prepaid.sqlite")
      val connection = _connection.copy(project = Some("proj_fixture"))
      val settings = Map(
        "textus.ai.profile" -> ConfigurationValue.StringValue("mini-api"),
        "textus.ai.openai.project" -> ConfigurationValue.StringValue(connection.project.get),
        OpenAiPrepaidCredit.configurationKey -> ConfigurationValue.StringValue(OpenAiPrepaidCredit.mode))
      val subsystem = _subsystem(Some(path), home = settings, daily = false)
      val reloaded = _subsystem(Some(path), home = settings, daily = false)
      try {
        val component = new ComponentFactory().createPrimaryC(ComponentCreate(subsystem, ComponentOrigin.Main)).TAKE
        val successor = new ComponentFactory().createPrimaryC(ComponentCreate(reloaded, ComponentOrigin.Main)).TAKE
        val kind = AiGenericRouteKind.ProviderPrepaidCredit
        component.port.get[AiBoundedRecordBinding].get.genericRoutes.get.map(_.kind) shouldBe Vector(kind)
        val ports = Vector(component, successor).map(_.port.get[OpenAiDailyMachineLedger].get.store)
        val calls = new java.util.concurrent.atomic.AtomicInteger()
        val post = new AiTaskManagedPost {
          override def isQualified = true
          def post(body: Json, timeoutMillis: Long, maxResponseBytes: Int): Either[String, (Int, Option[String], String)] = {
            body.hcursor.get[Int]("max_completion_tokens").toOption shouldBe Some(64)
            val (status, response) = calls.incrementAndGet() match {
              case 1 => 429 -> """{"error":{"code":"rate_limit_exceeded"}}"""
              case 2 => 429 -> """{"error":{"code":"credit_balance_exhausted"}}"""
              case 3 => 200 -> s"""{"model":"${connection.model}","usage":{"total_tokens":8},"choices":[{"finish_reason":"stop","message":{"content":"{\\"status\\":\\"pong\\"}"}}]}"""
              case _ => fail("Unexpected provider call")
            }
            Right((status, Some("req_fixture"), response))
          }
        }
        def _ping_(port: Int, time: Instant): Json = {
          given ExecutionContext = ExecutionContext.create(Clock.fixed(time, ZoneOffset.UTC))
          val route = AiGenericRoute(kind, OpenAiPrepaidCredit.binding(connection, ports(port), _ => post), "openai", 10000L)
          AiProviderPing.run(AiProviderPing.Target.PrepaidCredit, AiProviderPing.Routes(() => Vector(route),
            _ => Left("No local credit balance"), (_, _) => Left("No daily route")))
        }
        When("a throttle and then a confirmed provider balance failure occur before midnight")
        val throttle = _ping_(0, _second.minusSeconds(4))
        throttle.hcursor.get[String]("reason").toOption shouldBe Some("Provider returned HTTP 429")
        val exhausted = _ping_(0, _second.minusSeconds(3))
        exhausted.hcursor.get[String]("status").toOption shouldBe Some("exhausted")
        exhausted.hcursor.get[String]("reason").toOption shouldBe Some(OpenAiPrepaidCredit.exhausted)
        Then("a separately initialized component does not send again on that UTC date")
        val deferred = _ping_(1, _second.minusNanos(1))
        deferred.hcursor.get[String]("reason").toOption shouldBe Some(OpenAiPrepaidCredit.deferred)
        calls.get() shouldBe 2
        When("the first eligible access occurs at 00:00 UTC")
        val renewed = _ping_(1, _second)
        Then("the same route can return a real-shaped provider result with its prepaid basis")
        renewed.hcursor.get[String]("status").toOption shouldBe Some("ok")
        renewed.hcursor.get[String]("reservationBasis").toOption shouldBe Some(OpenAiPrepaidCredit.basis)
        calls.get() shouldBe 3
      } finally {
        subsystem.shutdownC()
        reloaded.shutdownC()
        _cleanup(path, directory)
      }
    }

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

    "use only local and verified credit routes at zero daily share and share the credit debit" in {
      Given("two components with the same operator-verified Home grant, zero daily share, and a shared store")
      val directory = _directory()
      val path = directory.resolve("credits.sqlite")
      val pool = "openai-daily-group-2"
      val amount = 12000000L
      val cost = 6000000L
      val evidence = Json.obj(
        "version" -> Json.fromInt(1), "organization" -> Json.fromString("org-fixture"),
        "project" -> Json.fromString("project-fixture"), "allocationId" -> Json.fromString("credit-fixture"),
        "modelPool" -> Json.fromString(pool), "limitMicros" -> Json.fromLong(amount),
        "requestMicros" -> Json.fromLong(cost), "validFrom" -> Json.fromString(_first.toString),
        "expiresAt" -> Json.fromString(_end.toString), "provenance" -> Json.fromString("operator-observed-credit"),
        "dailyAllowanceExcluded" -> Json.True)
      val allocation = Json.obj(
        "organization" -> Json.fromString("org-fixture"), "project" -> Json.fromString("project-fixture"),
        "origin" -> Json.fromString("https://api.openai.com"), "model" -> Json.fromString(_connection.model),
        "modelPool" -> Json.fromString(pool), "inputTokenCeiling" -> Json.fromLong(1050000L),
        "maxOutputTokens" -> Json.fromInt(32), "fullCostMicros" -> Json.fromLong(cost),
        "credit" -> evidence.mapObject(_.remove("version").remove("organization").remove("project")
          .remove("modelPool").remove("requestMicros").remove("dailyAllowanceExcluded")),
        "sizing" -> Json.obj("model" -> Json.fromString(_connection.model),
          "format" -> Json.fromString("chat-completions-bounded-record-v1"),
          "tokensPerByte" -> Json.fromLong(1L), "overheadTokens" -> Json.fromLong(4096L),
          "provenance" -> Json.fromString("fixture-size")))
      val key = OpenAiHostCreditEvidence.configurationKey
      val evidenceValue = ConfigTextDecoder.decode("config.json", Json.obj(key -> evidence).noSpaces).TAKE.values(key)
      val values = Map(key -> evidenceValue, "textus.ai.profile" -> ConfigurationValue.StringValue("mini-full"),
        OpenAiDailyLocalPolicy.machineShareKey -> ConfigurationValue.StringValue("0"),
        "textus.ai.bounded-task.openai-allocation" -> ConfigurationValue.StringValue(allocation.noSpaces))
      val first = _subsystem(Some(path), policyMode = "assigned", home = values)
      val second = _subsystem(Some(path), policyMode = "assigned", home = values)
      val executor = Executors.newSingleThreadExecutor()
      try {
        When("the component factory selects routes and the first component reserves its monthly credit")
        val a = new ComponentFactory().createPrimaryC(ComponentCreate(first, ComponentOrigin.Main)).TAKE
        val b = new ComponentFactory().createPrimaryC(ComponentCreate(second, ComponentOrigin.Main)).TAKE
        val kinds = a.port.get[AiBoundedRecordBinding].get.genericRoutes.get.map(_.kind)
        kinds shouldBe Vector(AiGenericRouteKind.LocalOllama, AiGenericRouteKind.VerifiedComplimentaryMonthly)
        val verifier = a.port.get[OpenAiCreditGrantVerifier].get
        val credit = a.port.get[OpenAiHostCreditEvidence].get.allocation
        val legacy = new OpenAiAllowanceGrantVerifier { def verify(value: OpenAiAllowanceGrant): Boolean = false }
        val ledger = new OpenAiTaskAllowanceLedger(new StandardEntityStore, legacy, executor, now = () => _first,
          creditVerifier = verifier, creditStore = a.port.get[OpenAiDailyMachineLedger].map(_.store))
        val observer = new OpenAiTaskAllowanceLedger(new StandardEntityStore, legacy, executor, now = () => _first,
          creditVerifier = b.port.get[OpenAiCreditGrantVerifier].get,
          creditStore = b.port.get[OpenAiDailyMachineLedger].map(_.store))
        val scope = OpenAiAllowanceScope(credit.organization, pool, _first.atZone(ZoneOffset.UTC).toLocalDate)
        val request = OpenAiAllowanceRequest(scope, "monthly-fixture-request", "a" * 64, 30L, 20L)
        val grant = OpenAiCreditGrant(request, credit.allocationId, _first, _end, amount, cost, credit.allocationProvenance)
        val ctx = ExecutionContext.create(Clock.fixed(_first, ZoneOffset.UTC))
        val deadline = System.nanoTime() + 5000000000L
        val reservation = ledger.reserveComplimentaryCredit(request, grant, deadline)(using ctx).toOption.get
        Then("the other component sees the reserved balance and can settle the same claim without refunding it")
        observer.creditRemaining(credit)(using ctx) shouldBe Right(amount - cost)
        observer.settleCredit(reservation, grant, 10L, 5L, "monthly-fixture-response")(using ctx) shouldBe Right(())
        ledger.creditRemaining(credit)(using ctx) shouldBe Right(amount - cost)
        ledger.reserveComplimentaryCredit(request, grant, deadline)(using ctx).isLeft shouldBe true
        verifier.verifyAllocation(credit.copy(project = "another-project")) shouldBe false
        verifier.verify(grant.copy(requestMicrounits = cost - 1L)) shouldBe false
        a.port.get[OpenAiHostCreditEvidence].get.verifier(() => _end).verifyAllocation(credit) shouldBe false
        OpenAiHostCreditEvidence.parse(evidence.mapObject(_.remove("dailyAllowanceExcluded"))) shouldBe None
      } finally {
        executor.shutdownNow()
        first.shutdownC()
        second.shutdownC()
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
