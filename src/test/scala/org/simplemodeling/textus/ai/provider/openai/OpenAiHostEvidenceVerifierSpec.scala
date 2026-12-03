package org.simplemodeling.textus.ai.provider.openai

import java.time.{Instant, ZoneOffset}
import org.goldenport.configuration.{Configuration, ConfigurationOrigin, ConfigurationResolution, ConfigurationTrace, ConfigurationValue, ResolvedConfiguration}
import org.goldenport.configuration.source.file.ConfigTextDecoder
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import io.circe.Json

/**
  * @since   Nov. 28, 2026
  * @version Dec.  3, 2026
  */
final class OpenAiHostEvidenceVerifierSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  private def _value(document: Json): ConfigurationValue = {
    val key = OpenAiHostEvidenceVerifier.configurationKey
    ConfigTextDecoder.decode("config.json", Json.obj(key -> document).noSpaces).TAKE.values(key)
  }

  "Host evidence" should {
    "require a host file origin and match current independent group and sizing evidence" in {
      Given("structured host evidence with independently stated current group and sizing bounds")
      val now = Instant.now()
      val day = now.atZone(ZoneOffset.UTC).toLocalDate
      val from = now.minusSeconds(60)
      val until = now.plusSeconds(300)
      val group = Json.obj(
        "organization" -> Json.fromString("org"), "project" -> Json.fromString("project"),
        "model" -> Json.fromString("model"), "modelPool" -> Json.fromString("group"),
        "day" -> Json.fromString(day.toString), "limitTokens" -> Json.fromLong(1000),
        "externalTokens" -> Json.fromLong(25), "validFrom" -> Json.fromString(from.toString),
        "expiresAt" -> Json.fromString(until.toString), "allocationProvenance" -> Json.fromString("allocation"),
        "externalProvenance" -> Json.fromString("conservative-bound"), "inputTokenCeiling" -> Json.fromLong(100),
        "maxOutputTokens" -> Json.fromInt(20))
      val sizing = Json.obj("endpoint" -> Json.fromString("https://api.openai.com"),
        "model" -> Json.fromString("model"), "format" -> Json.fromString("format"),
        "tokensPerByte" -> Json.fromLong(2), "overheadTokens" -> Json.fromLong(10),
        "provenance" -> Json.fromString("sizing"), "validFrom" -> Json.fromString(from.toString),
        "expiresAt" -> Json.fromString(until.toString))
      val value = _value(Json.obj("version" -> Json.fromInt(1),
        "groups" -> Json.arr(group), "sizing" -> Json.arr(sizing)))
      val key = OpenAiHostEvidenceVerifier.configurationKey
      val source = java.nio.file.Path.of(System.getProperty("user.home"), ".textus", "config.json").toString
      def _config_(origin: ConfigurationOrigin, v: ConfigurationValue = value, path: String = source) =
        ResolvedConfiguration(Configuration(Map(key -> v)), ConfigurationTrace(Map(key ->
          ConfigurationResolution(key, v, origin, Nil, Some("file"), Some(path)))))
      When("the ordinary Record configuration reader resolves the Home property")
      val verifier = OpenAiHostEvidenceVerifier.fromConfiguration(_config_(ConfigurationOrigin.Home)).get
      def _allocation_(external: Long = 25, expires: Instant = until) = verifier.verify(
        "org", "project", "model", "group", day, 1000, external, from, expires,
        "allocation", "conservative-bound", 100, 20)
      Then("only exact current bounds and the Home file provenance are accepted")
      _allocation_() shouldBe true
      _allocation_(external = 24) shouldBe false
      _allocation_(expires = now.minusSeconds(1)) shouldBe false
      verifier.verify("https://api.openai.com", "model", "format", 2, 10, "sizing") shouldBe true
      verifier.verify("https://api.openai.com", "model", "other", 2, 10, "sizing") shouldBe false
      verifier.verify("https://api.openai.com", "model", "format", 2, 0, "sizing") shouldBe false
      OpenAiHostEvidenceVerifier.fromConfiguration(_config_(ConfigurationOrigin.Environment)) shouldBe None
      OpenAiHostEvidenceVerifier.fromConfiguration(_config_(ConfigurationOrigin.Project)) shouldBe None
      OpenAiHostEvidenceVerifier.fromConfiguration(_config_(ConfigurationOrigin.Home, path = "/tmp/untrusted")) shouldBe None
      OpenAiHostEvidenceVerifier.fromConfiguration(ResolvedConfiguration(Configuration.empty, ConfigurationTrace.empty)) shouldBe None
      val expired = Json.obj("version" -> Json.fromInt(1), "groups" -> Json.arr(group),
        "sizing" -> Json.arr(sizing.mapObject(_.add("expiresAt", Json.fromString(now.minusSeconds(1).toString)))))
      When("the reader receives expired sizing")
      val old = OpenAiHostEvidenceVerifier.fromConfiguration(_config_(ConfigurationOrigin.Home,
        _value(expired))).get
      Then("the verifier preserves the corresponding expiry, uniqueness and scope checks")
      old.verify("https://api.openai.com", "model", "format", 2, 10, "sizing") shouldBe false
      val expiredgroup = group.mapObject(_.add("expiresAt", Json.fromString(now.minusSeconds(1).toString)))
      val stale = Json.obj("version" -> Json.fromInt(1), "groups" -> Json.arr(expiredgroup), "sizing" -> Json.arr(sizing))
      When("the reader receives expired group")
      val staleverifier = OpenAiHostEvidenceVerifier.fromConfiguration(_config_(ConfigurationOrigin.Home,
        _value(stale))).get
      Then("the verifier preserves the corresponding expiry, uniqueness and scope checks")
      staleverifier.verify("org", "project", "model", "group", day, 1000, 25, from,
        now.minusSeconds(1), "allocation", "conservative-bound", 100, 20) shouldBe false
      val duplicated = Json.obj("version" -> Json.fromInt(1), "groups" -> Json.arr(group, group), "sizing" -> Json.arr(sizing, sizing))
      When("the reader receives duplicate evidence")
      val duplicateverifier = OpenAiHostEvidenceVerifier.fromConfiguration(_config_(ConfigurationOrigin.Home,
        _value(duplicated))).get
      Then("the verifier preserves the corresponding expiry, uniqueness and scope checks")
      duplicateverifier.verify("org", "project", "model", "group", day, 1000, 25, from,
        until, "allocation", "conservative-bound", 100, 20) shouldBe false
      duplicateverifier.verify("https://api.openai.com", "model", "format", 2, 10, "sizing") shouldBe false
      val conflictinggroup = group.mapObject(_.add("externalTokens", Json.fromLong(100))
        .add("limitTokens", Json.fromLong(900)).add("validFrom", Json.fromString(now.minusSeconds(30).toString)))
      val conflictingsizing = sizing.mapObject(_.add("tokensPerByte", Json.fromLong(3))
        .add("overheadTokens", Json.fromLong(20)).add("validFrom", Json.fromString(now.minusSeconds(30).toString)))
      val conflicting = Json.obj("version" -> Json.fromInt(1), "groups" -> Json.arr(group, conflictinggroup),
        "sizing" -> Json.arr(sizing, conflictingsizing))
      When("the reader receives conflicting current evidence")
      val conflictingverifier = OpenAiHostEvidenceVerifier.fromConfiguration(_config_(ConfigurationOrigin.Home,
        _value(conflicting))).get
      Then("the verifier preserves the corresponding expiry, uniqueness and scope checks")
      conflictingverifier.verify("org", "project", "model", "group", day, 1000, 25, from,
        until, "allocation", "conservative-bound", 100, 20) shouldBe false
      conflictingverifier.verify("https://api.openai.com", "model", "format", 2, 10, "sizing") shouldBe false
      val previousgroup = group.mapObject(_.add("validFrom", Json.fromString(now.minusSeconds(120).toString))
        .add("expiresAt", Json.fromString(now.minusSeconds(90).toString)).add("externalTokens", Json.fromLong(100)))
      val previoussizing = sizing.mapObject(_.add("validFrom", Json.fromString(now.minusSeconds(120).toString))
        .add("expiresAt", Json.fromString(now.minusSeconds(90).toString)).add("tokensPerByte", Json.fromLong(3)))
      val historical = Json.obj("version" -> Json.fromInt(1), "groups" -> Json.arr(group, previousgroup),
        "sizing" -> Json.arr(sizing, previoussizing))
      When("the reader receives historical evidence alongside one current entry")
      val historicalverifier = OpenAiHostEvidenceVerifier.fromConfiguration(_config_(ConfigurationOrigin.Home,
        _value(historical))).get
      Then("the verifier preserves the corresponding expiry, uniqueness and scope checks")
      historicalverifier.verify("org", "project", "model", "group", day, 1000, 25, from,
        until, "allocation", "conservative-bound", 100, 20) shouldBe true
      historicalverifier.verify("https://api.openai.com", "model", "format", 2, 10, "sizing") shouldBe true
      val traced = _config_(ConfigurationOrigin.Home)
      val replaced = ResolvedConfiguration(Configuration(Map(key -> ConfigurationValue.StringValue("different"))), traced.trace)
      OpenAiHostEvidenceVerifier.fromConfiguration(replaced) shouldBe None
    }
  }
}
