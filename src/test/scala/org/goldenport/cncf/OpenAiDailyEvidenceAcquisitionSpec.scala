package org.goldenport.cncf

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import java.security.{KeyPairGenerator, Signature}
import java.time.{Instant, ZoneOffset}
import java.util.Base64
import io.circe.Json
import org.goldenport.Consequence
import org.goldenport.bag.Bag
import org.goldenport.cncf.component.{ComponentCreate, ComponentId, ComponentOrigin}
import org.goldenport.cncf.config.RuntimeConfig
import org.goldenport.cncf.context.{ExecutionContext, GlobalRuntimeContext}
import org.goldenport.cncf.http.{HttpDriver, HttpExecutionAdmission, HttpExecutionGrant, HttpExecutionLimits, HttpExecutionMethod}
import org.goldenport.cncf.path.AliasResolver
import org.goldenport.cncf.subsystem.Subsystem
import org.goldenport.configuration.{Configuration, ConfigurationOrigin, ConfigurationResolution, ConfigurationTrace, ConfigurationValue, ResolvedConfiguration}
import org.goldenport.datatype.{ContentType, MimeType}
import org.goldenport.http.{HttpResponse, HttpStatus}
import org.goldenport.protocol.Property
import org.scalatest.matchers.should.Matchers
import org.scalatest.GivenWhenThen
import org.scalatest.wordspec.AnyWordSpec
import org.simplemodeling.textus.ai.ComponentFactory
import org.simplemodeling.textus.ai.provider.openai.OpenAiGroupAllocationVerifier

/**
  * @since   Dec.  3, 2026
  * @version Dec.  3, 2026
  */
final class OpenAiDailyEvidenceAcquisitionSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  private val _source_key = "textus.ai.bounded-task.openai-daily-evidence-source"
  private val _origin = "https://evidence.example.test"
  private val _url = s"$_origin/openai/daily"
  private val _organization = "org-fixture"
  private val _project = "project-fixture"
  private val _signing = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
  private val _encoder = Base64.getEncoder

  private def _envelope(day: Instant, subject: String = _project, validsignature: Boolean = true): String = {
    val utc = day.atZone(ZoneOffset.UTC).toLocalDate.toString
    def _group_(model: String, pool: String, limit: Long): Json = Json.obj(
      "organization" -> Json.fromString(_organization), "project" -> Json.fromString(_project),
      "model" -> Json.fromString(model), "modelPool" -> Json.fromString(pool), "day" -> Json.fromString(utc),
      "limitTokens" -> Json.fromLong(limit), "externalTokens" -> Json.fromLong(limit),
      "validFrom" -> Json.fromString(day.minusSeconds(30).toString), "expiresAt" -> Json.fromString(day.plusSeconds(120).toString),
      "allocationProvenance" -> Json.fromString("fixture-enrollment"), "externalProvenance" -> Json.fromString("fixture-usage-bound"),
      "inputTokenCeiling" -> Json.fromLong(100000L), "maxOutputTokens" -> Json.fromInt(32))
    val document = Json.obj("version" -> Json.fromInt(1), "organization" -> Json.fromString(_organization),
      "project" -> Json.fromString(subject), "utcDay" -> Json.fromString(utc),
      "groups" -> Json.arr(_group_("gpt-6-astra", "openai-daily-group-1", 1000000L),
        _group_("gpt-5.6-terra", "openai-daily-group-2", 10000000L)), "sizing" -> Json.arr())
    val payload = document.noSpaces.getBytes(UTF_8)
    val signer = Signature.getInstance("Ed25519")
    signer.initSign(if (validsignature) _signing.getPrivate else KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPrivate)
    signer.update(payload)
    Json.obj("payload" -> Json.fromString(_encoder.encodeToString(payload)),
      "signature" -> Json.fromString(_encoder.encodeToString(signer.sign()))).noSpaces
  }

  private final class Driver(status: HttpStatus, body: String) extends HttpDriver {
    var gets = 0
    override def get(path: String, headers: Map[String, String], properties: Vector[Property]): HttpResponse = {
      gets += 1
      path shouldBe _url
      headers shouldBe Map("Accept" -> "application/json")
      properties.map(p => p.name -> p.value.toString).toMap should contain("http.follow-redirects" -> "false")
      HttpResponse.Text(status, ContentType(MimeType("application/json"), Some(UTF_8)), Bag.text(body, UTF_8))
    }
    override def post(path: String, body: Option[String], headers: Map[String, String], properties: Vector[Property]): HttpResponse =
      fail("The evidence acquisition must never send a POST")
    override def put(path: String, body: Option[String], headers: Map[String, String], properties: Vector[Property]): HttpResponse =
      fail("The evidence acquisition must never send a PUT")
  }

  private def _bootstrap(driver: Driver, admitted: Boolean = true,
      sourceorigin: ConfigurationOrigin = ConfigurationOrigin.Home, clock: Option[Instant] = None): Option[String] = {
    val setting = ConfigurationValue.ObjectValue(Map(
      "url" -> ConfigurationValue.StringValue(_url),
      "ed25519PublicKey" -> ConfigurationValue.StringValue(_encoder.encodeToString(_signing.getPublic.getEncoded))))
    val controlled = clock.map { instant => Map(
      RuntimeConfig.operationModeKey -> "test", RuntimeConfig.EXECUTION_PROFILE_KEY -> "controlled",
      RuntimeConfig.EXECUTION_KEY -> "daily-evidence-clock-fixture", RuntimeConfig.EXECUTION_TIME_MODE_KEY -> "manual",
      RuntimeConfig.EXECUTION_TIME_START_AT_KEY -> instant.toString, RuntimeConfig.EXECUTION_RANDOM_MODE_KEY -> "seeded",
      RuntimeConfig.EXECUTION_RANDOM_SEED_KEY -> "daily-evidence-clock", RuntimeConfig.EXECUTION_IDS_MODE_KEY -> "deterministic",
      RuntimeConfig.EXECUTION_SCHEDULER_MODE_KEY -> "manual", RuntimeConfig.EXECUTION_ORDERING_MODE_KEY -> "deterministic")
    }.getOrElse(Map.empty)
    val data = (Map("textus.ai.bounded-task.openai" -> "true", "textus.ai.bounded-task.openai-groups" -> "[]",
      "textus.ai.openai.api-key" -> "fixture-only", "textus.ai.openai.organization" -> _organization,
      "textus.ai.openai.project" -> _project, "textus.ai.openai.model" -> "gpt-5.6-terra") ++ controlled)
      .view.mapValues(ConfigurationValue.StringValue(_)).toMap + (_source_key -> setting)
    val homefile = Path.of(System.getProperty("user.home"), ".textus", "config.json")
    val config = ResolvedConfiguration(Configuration(data), ConfigurationTrace(Map(_source_key ->
      ConfigurationResolution(_source_key, setting, sourceorigin, Nil, Some("file"), Some(homefile.toString)))))
    val owner = ComponentId("org.simplemodeling.textus.AiRuntime")
    val admission = Option.when(admitted)(HttpExecutionAdmission.fromRuntimeC(_origin, HttpExecutionLimits(5000, 5000, 65536L),
      Map(owner -> HttpExecutionGrant(Vector(_origin), Set(HttpExecutionMethod.Get)))).toOption.get)
    val root = GlobalRuntimeContext.create("daily-evidence-fixture", RuntimeConfig.from(config), config,
      ExecutionContext.create().observability, AliasResolver.empty, httpAdmission = admission)
    clock.foreach(instant => root.executionProfileRuntime.runtimeClock.clock.instant() shouldBe instant)
    val subsystem = new Subsystem("daily-evidence-fixture", scopeContext = Some(root), httpDriver = Some(driver), configuration = config)
    try new ComponentFactory().createPrimaryC(ComponentCreate(subsystem, ComponentOrigin.Main)) match {
      case Consequence.Success(component) =>
        component.port.get[OpenAiGroupAllocationVerifier] should not be empty
        None
      case Consequence.Failure(error) => Some(error.display)
    } finally subsystem.shutdownC()
  }

  "Daily evidence acquisition during Textus AI initialization" should {
    "admit a current signed allocation with no remaining tokens through one managed GET" in {
      Given("a current signed allocation and an admitted CNCF HTTP grant")
      val driver = new Driver(HttpStatus.Ok, _envelope(Instant.now()))
      When("Textus AI initializes using the structured endpoint property")
      val result = _bootstrap(driver)
      Then("initialization succeeds through exactly one GET without dispatching inference")
      result shouldBe None
      driver.gets shouldBe 1
    }

    "validate the signed UTC day using the CNCF execution clock instead of the host date" in {
      Given("an admitted controlled runtime whose date is independent of the host clock")
      val instant = Instant.parse("2040-01-02T12:00:00Z")
      val driver = new Driver(HttpStatus.Ok, _envelope(instant))
      When("Textus AI initializes and validates signed evidence for the controlled UTC day")
      val result = _bootstrap(driver, clock = Some(instant))
      Then("the same runtime clock admits the evidence through one managed GET")
      result shouldBe None
      driver.gets shouldBe 1
    }

    "stop for an unavailable source, invalid signature, wrong project or stale UTC evidence" in {
      Given("sources with unavailable transport or invalid signed evidence")
      val now = Instant.now()
      val cases = Vector(
        new Driver(HttpStatus.ServiceUnavailable, "fixture-only") -> "Cannot acquire",
        new Driver(HttpStatus.Ok, _envelope(now, validsignature = false)) -> "Cannot validate",
        new Driver(HttpStatus.Ok, _envelope(now, subject = "another-project")) -> "Cannot validate",
        new Driver(HttpStatus.Ok, _envelope(now.minusSeconds(86400))) -> "Cannot validate"
      )
      cases.foreach { case (driver, reason) =>
        When("Textus AI tries to acquire that source")
        val error = _bootstrap(driver).getOrElse(fail("Unverified daily evidence was admitted"))
        Then("initialization fails with a safe reason after exactly one GET")
        error should include (reason)
        error should not include "fixture-only"
        driver.gets shouldBe 1
      }
    }

    "reject a missing CNCF grant and a project override before invoking the driver" in {
      Given("a signed fixture whose grant is missing or whose final configuration origin is Project")
      val driver = new Driver(HttpStatus.Ok, _envelope(Instant.now()))
      When("Textus AI initializes with each invalid admission")
      val ungranted = _bootstrap(driver, admitted = false)
      val overridden = _bootstrap(driver, sourceorigin = ConfigurationOrigin.Project)
      Then("both requests are rejected before contacting the driver")
      ungranted.get should include ("configured HTTP grant")
      overridden.get should include ("home file")
      driver.gets shouldBe 0
    }
  }
}
