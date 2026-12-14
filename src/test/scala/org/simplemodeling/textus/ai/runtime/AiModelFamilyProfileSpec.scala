package org.simplemodeling.textus.ai.runtime

import java.nio.file.Files
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.simplemodeling.textus.ai.provider.codex.CodexReasoningLevel

final class AiModelFamilyProfileSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  import AiModelFamilyProfile.*

  "The model family profile" should {
    "resolve fresh explicit families independently of effort and preserve the legacy role mapping" in {
      Given("a clean home and explicit Astra and Sol assignments")
      val home = Files.createTempDirectory("textus-assignment")
      val requests = for {
        family <- Vector(Family.Astra, Family.Sol)
        effort <- Vector(CodexReasoningLevel.Medium, CodexReasoningLevel.High)
      } yield AssignmentRequest(AssignmentTarget.Explicit(family), effort, Availability.Available)
      When("the assignments and fresh role defaults are resolved")
      val selected = requests.map(request => resolveAssignmentC(request, home).toOption.get)
      val roles = AiDispatchContract.CallerRole.values.toVector.map { role =>
        role -> resolveAssignmentC(AssignmentRequest(AssignmentTarget.Role(role), CodexReasoningLevel.High,
          Availability.Unknown), home).toOption.get.family
      }
      Then("each explicit family and effort is retained and only hardest defaults to Sol")
      selected.map(_.family) shouldBe Vector(Family.Astra, Family.Astra, Family.Sol, Family.Sol)
      selected.map(_.effort) shouldBe requests.map(_.effort)
      roles.filter(_._2 == Family.Sol).map(_._1) shouldBe Vector(AiDispatchContract.CallerRole.Hardest)
      AiDispatchContract.CallerRole.Difficult.family shouldBe Family.Sol
      AiDispatchContract.CallerRole.SolMedium.family shouldBe Family.Sol
    }

    "apply every precedence layer independently for every family" in {
      Given("an isolated home for each family and its packaged model")
      val models = Vector(Family.Sol -> "gpt-6.2-sol", Family.Astra -> "gpt-6.3-astra",
        Family.Terra -> "gpt-6.1-terra", Family.Luna -> "gpt-6-luna")
      models.foreach { case (family, packaged) =>
        val home = Files.createTempDirectory("textus-family-matrix")
        val directory = Files.createDirectories(home.resolve(".textus"))
        val conf = directory.resolve("config.conf")
        val json = directory.resolve("config.json")
        val other = models.find(_._1 != family).get._1
        def _resolve_() = resolveC(family, CodexReasoningLevel.Medium, home, Availability.Unknown)
        def _selected_() = _resolve_().toOption.get
        When("the family is missing, present in JSON, and then conflicting in conf")
        (_selected_().model.value, _selected_().source) shouldBe (packaged, Source.Packaged)
        Files.writeString(conf, s"textus.ai.model-families.${other.wire} = other-model\n")
        Files.writeString(json, s"""{"textus":{"ai":{"model-families":{"${family.wire}":"json-model"}}}}""")
        (_selected_().model.value, _selected_().source) shouldBe ("json-model", Source.HomeJson)
        Files.writeString(conf, s"textus.ai.model-families.${family.wire} = conf-model\n")
        (_selected_().model.value, _selected_().source) shouldBe ("conf-model", Source.HomeConf)
        Then("invalid winning values fail and a lower-priority invalid value does not override conf")
        Files.writeString(json, s"""{"textus":{"ai":{"model-families":{"${family.wire}":42}}}}""")
        (_selected_().model.value, _selected_().source) shouldBe ("conf-model", Source.HomeConf)
        Files.delete(conf)
        _resolve_().isSuccess shouldBe false
        Files.writeString(json, s"""{"textus":{"ai":{"model-families":{"${family.wire}":"json-model"}}}}""")
        Files.writeString(conf, s"textus.ai.model-families.${family.wire} = 42\n")
        _resolve_().isSuccess shouldBe false
      }
    }

    "resolve each family independently with Home conf, JSON and packaged precedence" in {
      Given("a home with partial and conflicting model-family settings")
      val home = Files.createTempDirectory("textus-family-home")
      val directory = Files.createDirectories(home.resolve(".textus"))
      Files.writeString(directory.resolve("config.json"),
        """{"textus":{"ai":{"model-families":{"sol":"json-sol","astra":"json-astra"}}}}""")
      Files.writeString(directory.resolve("config.conf"),
        "textus.ai.model-families.sol = conf-sol\n")
      When("each family is resolved")
      def _resolve_(family: Family) = resolveC(family, CodexReasoningLevel.High, home, Availability.Available).toOption.get
      val sol = _resolve_(Family.Sol)
      val astra = _resolve_(Family.Astra)
      val terra = _resolve_(Family.Terra)
      val luna = _resolve_(Family.Luna)
      Then("the selected source and version are retained")
      (sol.model.value, sol.source) shouldBe ("conf-sol", Source.HomeConf)
      (astra.model.value, astra.source) shouldBe ("json-astra", Source.HomeJson)
      (terra.model.value, terra.source) shouldBe ("gpt-6.1-terra", Source.Packaged)
      (luna.model.value, luna.source) shouldBe ("gpt-6-luna", Source.Packaged)
      sol.profileRevision shouldBe "textus-ai.model-families.v1"
    }

    "preserve effort and historical choices across explicit reselection" in {
      Given("a clean home and a previously selected assignment")
      val home = Files.createTempDirectory("textus-family-history")
      val before = resolveC(Family.Sol, CodexReasoningLevel.High, home, Availability.Available).toOption.get
      before.model.value shouldBe "gpt-6.2-sol"
      val astra = resolveC(Family.Astra, CodexReasoningLevel.High, home, Availability.Unavailable).toOption.get
      astra.model.value shouldBe "gpt-6.3-astra"
      astra.codexAvailability shouldBe Availability.Unavailable
      val directory = Files.createDirectories(home.resolve(".textus"))
      Files.writeString(directory.resolve("config.conf"), "textus.ai.model-families.sol = changed-sol\n")
      When("new selections are made for different efforts")
      val choices = Vector(CodexReasoningLevel.Medium, CodexReasoningLevel.High, CodexReasoningLevel.XHigh).map { effort =>
        reselectC(Family.Sol, effort, home, Availability.Unavailable).toOption.get
      }
      Then("the original remains unchanged and each new decision records unavailability without downgrade")
      before.model.value shouldBe "gpt-6.2-sol"
      before.source shouldBe Source.Packaged
      before.profileRevision shouldBe "textus-ai.model-families.v1"
      before.codexAvailability shouldBe Availability.Available
      choices.map(_.model.value) shouldBe Vector.fill(3)("changed-sol")
      choices.map(_.effort) shouldBe Vector(CodexReasoningLevel.Medium, CodexReasoningLevel.High, CodexReasoningLevel.XHigh)
      all(choices.map(_.codexAvailability)) shouldBe Availability.Unavailable
    }

    "reject invalid winning settings without silently falling back" in {
      Given("an invalid conf override above a valid JSON value")
      val home = Files.createTempDirectory("textus-family-invalid")
      val directory = Files.createDirectories(home.resolve(".textus"))
      Files.writeString(directory.resolve("config.conf"), "textus.ai.model-families.sol = 42\n")
      Files.writeString(directory.resolve("config.json"), """{"textus.ai.model-families.sol":"json-sol"}""")
      When("the affected family is resolved")
      val result = resolveC(Family.Sol, CodexReasoningLevel.High, home, Availability.Unknown)
      Then("configuration failure is reported while other families remain usable")
      result.isSuccess shouldBe false
      resolveC(Family.Terra, CodexReasoningLevel.High, home, Availability.Unknown).isSuccess shouldBe true
    }

    "reject malformed home files without replacing the operator configuration" in {
      Given("a malformed JSON configuration and no conf override")
      val home = Files.createTempDirectory("textus-family-malformed")
      val directory = Files.createDirectories(home.resolve(".textus"))
      val path = directory.resolve("config.json")
      val original = "{invalid"
      Files.writeString(path, original)
      When("a family is resolved")
      val result = resolveC(Family.Luna, CodexReasoningLevel.Medium, home, Availability.Unknown)
      Then("the invalid configuration is reported and the file remains unchanged")
      result.isSuccess shouldBe false
      Files.readString(path) shouldBe original
    }
  }
}
