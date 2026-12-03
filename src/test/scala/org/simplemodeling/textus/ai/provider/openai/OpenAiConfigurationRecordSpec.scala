package org.simplemodeling.textus.ai.provider.openai

import java.nio.file.Path
import java.security.KeyPairGenerator
import java.util.Base64
import org.goldenport.configuration.{Configuration, ConfigurationOrigin, ConfigurationResolution, ConfigurationTrace, ConfigurationValue, ResolvedConfiguration}
import org.goldenport.configuration.source.file.ConfigTextDecoder
import org.goldenport.record.Record
import org.scalatest.GivenWhenThen
import org.scalatest.OptionValues
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/**
  * @since   Dec.  3, 2026
  * @version Dec.  3, 2026
  */
final class OpenAiConfigurationRecordSpec extends AnyWordSpec with Matchers with GivenWhenThen with OptionValues {
  private val _key = OpenAiDailyEvidenceSource.configurationKey
  private val _url = "https://evidence.example.test/openai/daily"
  private val _public_key = Base64.getEncoder.encodeToString(
    KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic.getEncoded)

  private def _configuration(format: String, body: String,
      origin: ConfigurationOrigin = ConfigurationOrigin.Home): ResolvedConfiguration = {
    val configuration = ConfigTextDecoder.decode(s"config.$format", body).toOption.value
    val selected = configuration.values(_key)
    val source = Path.of(System.getProperty("user.home"), ".textus", s"config.$format").toString
    ResolvedConfiguration(configuration, ConfigurationTrace(Map(_key -> ConfigurationResolution(
      _key, selected, origin, Nil, Some("file"), Some(source)))))
  }

  private def _definitions: Vector[(String, String)] = Vector(
    "conf" -> s""""${_key}" { url = "${_url}", ed25519PublicKey = "${_public_key}" }""",
    "yaml" -> s""""${_key}":
                 |  url: "${_url}"
                 |  ed25519PublicKey: "${_public_key}"
                 |""".stripMargin,
    "json" -> s"""{"${_key}":{"url":"${_url}","ed25519PublicKey":"${_public_key}"}}""")

  "Textus AI structured configuration" should {
    "consume the same Record from ordinary HOCON, YAML and JSON properties" in {
      Given("equivalent structured definitions parsed by the common configuration decoder")
      val configurations = _definitions.map { case (format, body) => _configuration(format, body) }
      When("the component reads each final property through the common Record reader")
      val records = configurations.map(OpenAiHostEvidenceVerifier.trustedHomeRecord(_, _key).value)
      Then("the component sees the same values and validates the same endpoint and signing key")
      records.map(_.asMap).distinct.size shouldBe 1
      records.foreach { record =>
        val source = OpenAiDailyEvidenceSource.parse(record).value
        source.url.toString shouldBe _url
        Base64.getEncoder.encodeToString(source.key.getEncoded) shouldBe _public_key
      }
    }

    "reject a project override without recovering the earlier home definition" in {
      Given("a valid structured property whose final origin is the project")
      val (format, body) = _definitions.head
      val configuration = _configuration(format, body, ConfigurationOrigin.Project)
      When("the component checks the final value and its origin")
      val result = OpenAiHostEvidenceVerifier.trustedHomeRecord(configuration, _key)
      Then("the value cannot become a trusted home configuration")
      result shouldBe None
    }

    "reject a changed final value paired with the previous home trace" in {
      Given("a home trace and a different final value for the same exact property")
      val (format, body) = _definitions.head
      val home = _configuration(format, body)
      val changed = home.copy(configuration = Configuration(home.configuration.values.updated(
        _key, ConfigurationValue.ObjectValue(Map("url" -> ConfigurationValue.StringValue("https://other.example.test/daily"))))))
      When("the final property is compared with the retained source")
      val result = OpenAiHostEvidenceVerifier.trustedHomeRecord(changed, _key)
      Then("the previous home provenance cannot authenticate the changed value")
      result shouldBe None
    }

    "reject invalid field types and unknown endpoint configuration members" in {
      Given("Records containing a non-string URL or an unsupported member")
      val invalid = Vector(
        Record.data("url" -> 42, "ed25519PublicKey" -> _public_key),
        Record.data("url" -> _url, "ed25519PublicKey" -> _public_key, "unexpected" -> true))
      When("the format-independent endpoint decoder validates them")
      val results = invalid.map(OpenAiDailyEvidenceSource.parse)
      Then("neither value is coerced or silently accepted")
      results shouldBe Vector(None, None)
    }

    "keep a JSON-encoded string distinct from a structured endpoint property" in {
      Given("the former escaped JSON string instead of an object property")
      val (format, body) = _definitions.head
      val home = _configuration(format, body)
      val value = ConfigurationValue.StringValue(s"""{"url":"${_url}","ed25519PublicKey":"${_public_key}"}""")
      val resolution = home.trace.get(_key).value.copy(finalValue = value)
      val configuration = ResolvedConfiguration(Configuration(Map(_key -> value)), ConfigurationTrace(Map(_key -> resolution)))
      When("the component requests a Record through the standard reader")
      val result = OpenAiHostEvidenceVerifier.trustedHomeRecord(configuration, _key)
      Then("the component does not add a second configuration parser")
      result shouldBe None
    }
  }
}
