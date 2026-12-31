package org.simplemodeling.textus.ai.runtime

import org.goldenport.configuration.{Configuration, ConfigurationTrace, ConfigurationValue, ResolvedConfiguration}
import org.goldenport.cncf.spi.ai.runner.{AiExecutionClass, AiRunnerApplicationPurpose, AiRunnerApplicationPurposePolicy, AiRunnerApplicationPurposeRegistration, AiRunnerRequirement}
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/*
 * @since   Jul. 18, 2026
 *  version Jul. 23, 2026
 * @version Dec. 13, 2026
 * @author  ASAMI, Tomoharu
 */
final class AiRuntimeProfileSpec
  extends AnyWordSpec
  with Matchers
  with GivenWhenThen {

  "AiProfileConfig runtime profiles" should {
    "select each packaged runtime profile only by explicit name" in {
      import AiPhase254RoutingConfig.HiddenProfile
      import AiDispatchContract.WorkKind
      Given("the optional host profiles")
      val profiles = Vector(HiddenProfile.MiniLocal, HiddenProfile.MiniFull, HiddenProfile.MiniApi,
        HiddenProfile.AirFull, HiddenProfile.AirLocalClaude)
      When("the host chooses a profile")
      profiles.foreach { profile =>
        AiRuntimeProfileCatalog.profiles.contains(profile.id) shouldBe false
        AiRuntimeProfileCatalog.profile(profile.id).map(_.name) shouldBe Some(profile.id)
        _profiles("textus.ai.profile" -> profile.id).hiddenRoutingProfile shouldBe Some(profile)
      }
      Then("the packaged inventory and cloud policy match the named host")
      val local = HiddenProfile.MiniLocal.routing.getOrElse(fail("Missing mini-local routing"))
      val full = HiddenProfile.MiniFull.routing.getOrElse(fail("Missing mini-full routing"))
      val api = HiddenProfile.MiniApi.routing.getOrElse(fail("Missing mini-api routing"))
      val air = HiddenProfile.AirFull.routing.getOrElse(fail("Missing air-full routing"))
      local.localModels.map(_.model) shouldBe Vector("gpt-oss:20b")
      local.localModels.head.think.asString shouldBe Some("medium")
      local.localModels.head.workKinds should contain (WorkKind.IndependentReview)
      full.localModels shouldBe local.localModels
      full.dailyPreferredModel shouldBe Some("gpt-5.6-terra")
      api.localModels shouldBe empty
      api.dailyPreferredModel shouldBe full.dailyPreferredModel
      air.localModels.map(_.model) shouldBe Vector("qwen3.5:4b")
      air.localModels.head.think.asBoolean shouldBe Some(false)
      air.localModels.head.workKinds shouldBe Set(WorkKind.Classification, WorkKind.Extraction)
      HiddenProfile.AirLocalClaude.routing shouldBe Some(air)
      profiles.map(_.allowsOpenAi) shouldBe Vector(false, true, true, true, false)
      AiRuntimeProfileCatalog.profile("mini") shouldBe None
      AiProfileConfig.empty.hiddenRoutingProfile shouldBe None
      _profiles("textus.ai.profile" -> "codex-cli").hiddenRoutingProfile shouldBe None
    }

    "admit independent explicit Mini and Air local qualifications" in {
      Given("explicit Mini and Air profiles with provider-specific qualifications")
      val mini = """{"localModels":[{"model":"gpt-oss:20b","think":"low","workKinds":["independent-review","program-repair","compiler-repair"],"reasoning":["simple-work","simple-thinking","standard-work"],"capabilities":["structured-record"],"maxInputBytes":100000}],"routeTimeoutMillis":{"local":30000,"daily":60000,"monthly":60000},"dailyPreferredModel":"gpt-5.6-terra"}"""
      val air = """{"localModels":[{"model":"qwen3.5:4b","think":false,"workKinds":["classification","extraction"],"reasoning":["simple-work"],"capabilities":["structured-record"],"maxInputBytes":10000}],"routeTimeoutMillis":{"local":30000,"daily":60000,"monthly":60000}}"""
      When("the runtime parses the allowed levels and invalid variants of those profiles")
      Vector("low", "medium", "high").foreach { level =>
        val models = AiPhase254RoutingConfig.parse(mini.replace("\"low\"", s"\"$level\"")).toVector.flatMap(_.localModels)
        Then(s"Mini preserves gpt-oss:20b at $level")
        models.map(_.model) shouldBe Vector("gpt-oss:20b")
        models.flatMap(_.think.asString) shouldBe Vector(level)
      }
      Then("only qualified model settings, work kinds and limits are accepted")
      AiPhase254RoutingConfig.parse(mini.replace("\"low\"", "\"unsupported\"")) shouldBe None
      AiPhase254RoutingConfig.parse(mini.replace("\"low\"", "true")) shouldBe None
      AiPhase254RoutingConfig.parse(air).map(_.localModels.map(_.model)) shouldBe Some(Vector("qwen3.5:4b"))
      AiPhase254RoutingConfig.parse(air).map(_.localModels.head.workKinds) shouldBe
        Some(Set(AiDispatchContract.WorkKind.Classification, AiDispatchContract.WorkKind.Extraction))
      AiPhase254RoutingConfig.parse(air.replace("classification", "program-repair")) shouldBe None
      AiPhase254RoutingConfig.parse(mini.replace("independent-review", "unknown-review")) shouldBe None
      AiPhase254RoutingConfig.parse(air.replace("false", "true")) shouldBe None
      AiPhase254RoutingConfig.parse(mini.replace("gpt-5.6-terra", "unverified")) shouldBe None
      AiPhase254RoutingConfig.parse(mini.replace("30000", "0")) shouldBe None
    }

    "tool connectivity and model capability" which {
      "derive MCP connectivity only from runtime execution-class policy" in {
        Given("a runtime profile whose execution classes select one logical MCP server set")
        val profiles = _profiles(
          "textus.ai.profile" -> "gemini",
          "textus.ai.execution-classes.standard-work.mcp-server-set" -> "research.tools",
          "textus.ai.execution-classes.deep-thinking.mcp-server-set" -> "research.tools"
        )

        When("the runtime resolves its MCP client requirements")
        val requirements = profiles.mcpClientRequirementsC
        val resolution = profiles.resolveRequired(AiRunnerRequirement(purpose = Some("standard-work")))

        Then("only the normalized logical server-set identity crosses into the CNCF Port contract")
        requirements.toOption.toVector.flatten.map(_.serverSetId.print) shouldBe Vector("research.tools")
        resolution.toOption.flatMap(_.runtimeExecution).flatMap(_.mcpServerSet).map(_.print) shouldBe Some("research.tools")
      }

      "reject application-purpose MCP connectivity selection" in {
        Given("a registered purpose that attempts to select MCP connectivity")
        val profiles = _profiles(Vector(_registration(
          "sanpomap-location-investigation",
          "web-analysis"
        )),
          "textus.ai.profile" -> "gemini",
          "textus.ai.application-purposes.sanpomap-location-investigation.mcp-server-set" -> "research"
        )

        When("the runtime validates both request resolution and component requirements")
        val resolution = profiles.resolveRequired(AiRunnerRequirement(
          purpose = Some("sanpomap-location-investigation"),
          purposeRequired = true
        ))
        val requirements = profiles.mcpClientRequirementsC

        Then("application-owned MCP selection is rejected before Port activation")
        resolution.isFaillure shouldBe true
        requirements.isFaillure shouldBe true
        resolution.toString should include ("AI application purpose may not configure this key")
        requirements.toString should include ("AI application purpose may not configure this key")
      }

      "require a tool-capable Ollama model only for native Gemma tool calling" in {
        Given("Gemma profiles that select native and prompt-grounded CNCF tools")
        val unsupported = _profiles(
          "textus.ai.profile" -> "gemma",
          "textus.ai.execution-classes.standard-work.mcp-server-set" -> "research.tools"
        )
        val supported = _profiles(
          "textus.ai.profile" -> "gemma",
          "textus.ai.execution-classes.standard-work.model" -> "functiongemma",
          "textus.ai.execution-classes.standard-work.operation-tool-set" -> "textus.tools"
        )
        val operatoradmitted = _profiles(
          "textus.ai.profile" -> "gemma",
          "textus.ai.execution-classes.standard-work.model" -> "tested-local-tools",
          "textus.ai.execution-classes.standard-work.mcp-server-set" -> "research.tools",
          "textus.ai.ollama.tool-capable-models" -> "tested-local-tools"
        )
        val promptgrounded = _profiles(Vector(_registration(
          "sanpomap-scenario-research",
          "standard-work"
        )),
          "textus.ai.profile" -> "gemma",
          "textus.ai.execution-classes.standard-work.model" -> "gemma3:12b",
          "textus.ai.execution-classes.standard-work.operation-tool-set" -> "sanpomap.research",
          "textus.ai.application-purposes.sanpomap-scenario-research.operational-strategy" -> "prompt-grounded"
        )

        When("profile resolution and Port requirement publication are evaluated")
        val unsupportedresolution = unsupported.resolveRequired(AiRunnerRequirement(
          purpose = Some("standard-work")
        ))
        val unsupportedrequirements = unsupported.mcpClientRequirementsC
        val supportedresolution = supported.resolveRequired(AiRunnerRequirement(
          purpose = Some("standard-work")
        ))
        val supportedrequirements = supported.operationToolRequirementsC
        val operatoradmittedresolution = operatoradmitted.resolveRequired(AiRunnerRequirement(
          purpose = Some("standard-work")
        ))
        val promptgroundedresolution = promptgrounded.resolveRequired(AiRunnerRequirement(
          purpose = Some("sanpomap-scenario-research"),
          purposeRequired = true
        ))

        Then("plain native tool calling fails while the external prompt loop accepts gemma3:12b")
        unsupportedresolution.isFaillure shouldBe true
        unsupportedrequirements.toOption.toVector.flatten.map(_.serverSetId.print) shouldBe Vector("research.tools")
        unsupportedresolution.toString should include ("requires an admitted tool-capable Ollama model")
        supportedresolution.toOption.flatMap(_.requirement.model) shouldBe Some("functiongemma")
        supportedrequirements.toOption.toVector.flatten.map(_.toolSetId.print) shouldBe Vector("textus.tools")
        operatoradmittedresolution.toOption.flatMap(_.requirement.model) shouldBe Some("tested-local-tools")
        promptgroundedresolution.toOption.flatMap(_.requirement.model) shouldBe Some("gemma3:12b")
        promptgroundedresolution.toOption.flatMap(_.operationalStrategy).map(_.kind) shouldBe
          Some(AiOperationalStrategyKind.PromptGrounded)
      }

      "allow the provider-neutral prompt loop with a commercial API profile" in {
        Given("an OpenAI API profile and a runtime-owned Scenario research tool set")
        val profiles = _profiles(Vector(_registration(
          "sanpomap-scenario-research",
          "standard-work"
        )),
          "textus.ai.profile" -> "openai",
          "textus.ai.execution-classes.standard-work.operation-tool-set" -> "sanpomap.research",
          "textus.ai.application-purposes.sanpomap-scenario-research.operational-strategy" -> "prompt-grounded"
        )

        When("the application selects only its registered purpose")
        val resolution = profiles.resolveRequired(AiRunnerRequirement(
          purpose = Some("sanpomap-scenario-research"),
          purposeRequired = true
        )).toOption.get

        Then("the common prompt loop remains independent of the selected provider")
        resolution.requirement.provider shouldBe Some("openai")
        resolution.operationalStrategy.map(_.kind) shouldBe Some(AiOperationalStrategyKind.PromptGrounded)
        resolution.runtimeExecution.flatMap(_.operationToolSet).map(_.print) shouldBe Some("sanpomap.research")
      }

    }

    "built-in runtime profile matrix" which {
      "resolve every standard purpose through the built-in Codex CLI defaults" in {
        Given("a Codex CLI runtime profile with no model-profile configuration")
        val profiles = _profiles("textus.ai.profile" -> "codex-cli")

        When("each standard purpose is resolved")
        val resolutions = Vector(
          "command-execution" -> AiExecutionClass.SimpleWork,
          "software-implementation" -> AiExecutionClass.StandardWork,
          "software-analysis" -> AiExecutionClass.AdvancedThinking,
          "software-design" -> AiExecutionClass.SimpleThinking,
          "deep-thinking" -> AiExecutionClass.DeepThinking
        ).map { case (purpose, executionclass) =>
          profiles.resolveRequired(AiRunnerRequirement(purpose = Some(purpose))) -> executionclass
        }

        Then("the profile supplies the approved Codex model and class reasoning")
        resolutions.foreach { case (resolution, executionclass) =>
          resolution.toOption.flatMap(_.runtimeProfile) shouldBe Some("codex-cli")
          resolution.toOption.flatMap(_.requirement.executionClass) shouldBe Some(executionclass)
          resolution.toOption.flatMap(_.requirement.provider) shouldBe Some("codex")
        }
        resolutions.head._1.toOption.flatMap(_.requirement.model) shouldBe Some("gpt-5.6-luna")
        resolutions.head._1.toOption.flatMap(_.reasoningLevel) shouldBe Some("medium")
        resolutions(1)._1.toOption.flatMap(_.requirement.model) shouldBe Some("gpt-5.6-terra")
        resolutions(1)._1.toOption.flatMap(_.reasoningLevel) shouldBe Some("high")
        resolutions(2)._1.toOption.flatMap(_.requirement.model) shouldBe Some("gpt-5.6-sol")
        resolutions(2)._1.toOption.flatMap(_.reasoningLevel) shouldBe Some("high")
        resolutions(3)._1.toOption.flatMap(_.requirement.model) shouldBe Some("gpt-5.6-sol")
        resolutions(3)._1.toOption.flatMap(_.reasoningLevel) shouldBe Some("medium")
        resolutions.last._1.toOption.flatMap(_.requirement.model) shouldBe Some("gpt-5.6-sol")
        resolutions.last._1.toOption.flatMap(_.reasoningLevel) shouldBe Some("xhigh")
      }

      "resolve every shipped profile through the five-class selection matrix" in {
        Given("the built-in runtime profiles and their five execution classes")
        val expected = Map(
          "codex-cli" -> Vector(
            ("codex", "gpt-5.6-luna", Some("medium")),
            ("codex", "gpt-5.6-terra", Some("high")),
            ("codex", "gpt-5.6-sol", Some("medium")),
            ("codex", "gpt-5.6-sol", Some("high")),
            ("codex", "gpt-5.6-sol", Some("xhigh"))
          ),
          "gemini" -> Vector(
            ("google", "gemini-2.5-flash", None),
            ("google", "gemini-2.5-flash", None),
            ("google", "gemini-2.5-pro", None),
            ("google", "gemini-2.5-pro", None),
            ("google", "gemini-2.5-pro", None)
          ),
          "antigravity-cli" -> Vector.fill(5)(("google", "auto", None)),
          "openai" -> Vector(
            ("openai", "gpt-5.6-luna", Some("medium")),
            ("openai", "gpt-5.6-terra", Some("high")),
            ("openai", "gpt-5.6-sol", Some("medium")),
            ("openai", "gpt-5.6-sol", Some("high")),
            ("openai", "gpt-5.6-sol", Some("xhigh"))
          ),
          "gemma" -> Vector.fill(5)(("gemma", "gemma:2b", None)),
          "gemma-simple-gemini" -> Vector(
            ("gemma", "gemma:2b", None),
            ("google", "gemini-2.5-flash", None),
            ("google", "gemini-2.5-pro", None),
            ("google", "gemini-2.5-pro", None),
            ("google", "gemini-2.5-pro", None)
          ),
          "gemma-simple-codex-cli" -> Vector(
            ("gemma", "gemma:2b", None),
            ("codex", "gpt-5.6-terra", Some("high")),
            ("codex", "gpt-5.6-sol", Some("medium")),
            ("codex", "gpt-5.6-sol", Some("high")),
            ("codex", "gpt-5.6-sol", Some("xhigh"))
          ),
          "gemma-work-gemini" -> Vector(
            ("gemma", "gemma:2b", None),
            ("gemma", "gemma3:12b", None),
            ("google", "gemini-2.5-pro", None),
            ("google", "gemini-2.5-pro", None),
            ("google", "gemini-2.5-pro", None)
          ),
          "gemma-work-codex-cli" -> Vector(
            ("gemma", "gemma:2b", None),
            ("gemma", "gemma3:12b", None),
            ("codex", "gpt-5.6-sol", Some("medium")),
            ("codex", "gpt-5.6-sol", Some("high")),
            ("codex", "gpt-5.6-sol", Some("xhigh"))
          ),
          "gemma-first-gemini" -> Vector(
            ("gemma", "gemma:2b", None),
            ("gemma", "gemma3:12b", None),
            ("google", "gemini-2.5-pro", None),
            ("google", "gemini-2.5-pro", None),
            ("google", "gemini-2.5-pro", None)
          ),
          "gemma-first-codex-cli" -> Vector(
            ("gemma", "gemma:2b", None),
            ("gemma", "gemma3:12b", None),
            ("codex", "gpt-5.6-sol", Some("medium")),
            ("codex", "gpt-5.6-sol", Some("high")),
            ("codex", "gpt-5.6-sol", Some("xhigh"))
          ),
          "claude-code" -> Vector(
            ("claude", "sonnet", None),
            ("claude", "sonnet", None),
            ("claude", "sonnet", None),
            ("claude", "opus", None),
            ("claude", "opus", None)
          ),
          "anthropic" -> Vector(
            ("anthropic", "claude-sonnet-4-20250514", None),
            ("anthropic", "claude-sonnet-4-20250514", None),
            ("anthropic", "claude-sonnet-4-20250514", None),
            ("anthropic", "claude-sonnet-4-20250514", None),
            ("anthropic", "claude-opus-4-20250514", None)
          )
        )

        When("each profile resolves every direct execution-class purpose")

        Then("every selection remains provider-owned and matches its approved matrix")
        expected.foreach { case (profile, matrix) =>
          val profiles = _profiles("textus.ai.profile" -> profile)
          AiExecutionClass.values.toVector.zip(matrix).foreach { case (executionclass, (provider, model, reasoning)) =>
            val resolution = profiles.resolveRequired(AiRunnerRequirement(purpose = Some(executionclass.id)))
            resolution.toOption.flatMap(_.runtimeProfile) shouldBe Some(profile)
            resolution.toOption.flatMap(_.requirement.provider) shouldBe Some(provider)
            resolution.toOption.flatMap(_.requirement.model) shouldBe Some(model)
            resolution.toOption.flatMap(_.reasoningLevel) shouldBe reasoning
          }
        }
      }

      "resolve profile-name purposes and merged execution-class overrides through Gemini" in {
        Given("a Gemini profile with an operator class override")
        val profiles = _profiles(
          "textus.ai.profile" -> "gemini",
          "textus.ai.execution-classes.standard-work.model" -> "gemini-project-work",
          "textus.ai.execution-classes.standard-work.max-output-tokens" -> "240"
        )

        When("a caller uses the standard-work implicit purpose")
        val resolution = profiles.resolveRequired(AiRunnerRequirement(purpose = Some("standard-work")))

        Then("the selected profile remains Gemini while the merged class policy applies")
        resolution.toOption.flatMap(_.runtimeProfile) shouldBe Some("gemini")
        resolution.toOption.flatMap(_.requirement.provider) shouldBe Some("google")
        resolution.toOption.flatMap(_.requirement.model) shouldBe Some("gemini-project-work")
        resolution.toOption.flatMap(_.requirement.executionClass) shouldBe Some(AiExecutionClass.StandardWork)
        resolution.toOption.flatMap(_.policy.maxOutputTokens) shouldBe Some(240)
      }

      "resolve detailed purpose profiles with runtime-owned required tools" in {
        Given("the shipped detailed-purpose catalog and a Gemini runtime profile")
        val profiles = _profiles("textus.ai.profile" -> "gemini")
        val expected = Vector(
          "grounded-research" -> AiExecutionClass.AdvancedThinking,
          "evidence-synthesis" -> AiExecutionClass.StandardWork,
          "candidate-proposal" -> AiExecutionClass.StandardWork,
          "candidate-ranking" -> AiExecutionClass.SimpleThinking,
          "constrained-planning" -> AiExecutionClass.AdvancedThinking,
          "structured-extraction" -> AiExecutionClass.StandardWork
        )

        When("each detailed purpose is resolved without caller provider or tool selection")
        val resolutions = expected.map { case (purpose, executionclass) =>
          purpose -> profiles.resolveRequired(AiRunnerRequirement(purpose = Some(purpose)))
        }.toMap

        Then("the catalog selects its fixed execution class and only grounded research requires Web")
        expected.foreach { case (purpose, executionclass) =>
          resolutions(purpose).toOption.flatMap(_.requirement.executionClass) shouldBe Some(executionclass)
        }
        resolutions("grounded-research").toOption.map(_.requirement.tools) shouldBe Some(Vector(org.goldenport.cncf.spi.ai.runner.AiTool.WebSearch))
        resolutions("evidence-synthesis").toOption.map(_.requirement.tools) shouldBe Some(Vector.empty)
        resolutions("candidate-ranking").toOption.map(_.requirement.tools) shouldBe Some(Vector.empty)
      }

      "prefer an operator purpose binding to its shared execution-class default" in {
        Given("a Gemini profile with two standard-work purposes and one purpose binding")
        val profiles = _profiles(
          "textus.ai.profile" -> "gemini",
          "textus.ai.execution-classes.standard-work.model" -> "gemini-class-default",
          "textus.ai.purpose-bindings.evidence-synthesis.provider" -> "gemma",
          "textus.ai.purpose-bindings.evidence-synthesis.mode" -> "local",
          "textus.ai.purpose-bindings.evidence-synthesis.engine" -> "ollama",
          "textus.ai.purpose-bindings.evidence-synthesis.model" -> "gemma3:12b"
        )

        When("the two purposes are resolved")
        val synthesis = profiles.resolveRequired(AiRunnerRequirement(purpose = Some("evidence-synthesis")))
        val proposal = profiles.resolveRequired(AiRunnerRequirement(purpose = Some("candidate-proposal")))

        Then("only the explicitly bound purpose replaces the shared class provider selection")
        synthesis.toOption.flatMap(_.requirement.provider) shouldBe Some("gemma")
        synthesis.toOption.flatMap(_.requirement.mode) shouldBe Some("local")
        synthesis.toOption.flatMap(_.requirement.engine) shouldBe Some("ollama")
        synthesis.toOption.flatMap(_.requirement.model) shouldBe Some("gemma3:12b")
        proposal.toOption.flatMap(_.requirement.provider) shouldBe Some("google")
        proposal.toOption.flatMap(_.requirement.model) shouldBe Some("gemini-class-default")
      }

      "reject an unrecognized purpose runtime binding" in {
        Given("a configuration that tries to bind a name outside the standard-purpose catalog")
        val profiles = _profiles(
          "textus.ai.profile" -> "gemini",
          "textus.ai.purpose-bindings.unregistered-purpose.model" -> "unsafe-model"
        )

        When("the runtime resolves a request")
        val resolution = profiles.resolveRequired(AiRunnerRequirement(purpose = Some("standard-work")))

        Then("configuration fails before a provider can be selected")
        resolution.isFaillure shouldBe true
        resolution.toString should include ("Invalid AI purpose runtime binding")
      }

      "reject an unknown logical tool in a runtime purpose binding" in {
        Given("a recognized purpose binding with an unsupported logical tool")
        val profiles = _profiles(
          "textus.ai.profile" -> "gemini",
          "textus.ai.purpose-bindings.grounded-research.tools" -> "web_search,future-tool"
        )

        When("the runtime resolves the detailed purpose")
        val resolution = profiles.resolveRequired(AiRunnerRequirement(purpose = Some("grounded-research")))

        Then("configuration fails instead of silently dropping the unknown tool")
        resolution.isFaillure shouldBe true
        resolution.toString should include ("Unknown AI tools in runtime binding: future-tool")
      }

      "publish a distinct managed CLI execution profile for a purpose binding" in {
        Given("a Gemini profile whose evidence synthesis purpose selects Codex CLI")
        val profiles = _profiles(
          "textus.ai.profile" -> "gemini",
          "textus.ai.purpose-bindings.evidence-synthesis.provider" -> "codex",
          "textus.ai.purpose-bindings.evidence-synthesis.mode" -> "local",
          "textus.ai.purpose-bindings.evidence-synthesis.engine" -> "codex-cli",
          "textus.ai.purpose-bindings.evidence-synthesis.model" -> "gpt-5.6-terra"
        )

        When("the runtime publishes managed Codex execution profiles")
        val executions = profiles.codexExecutionsC.toOption.get

        Then("the purpose does not collide with the shared standard-work profile")
        executions("runtime-evidence-synthesis").model shouldBe "gpt-5.6-terra"
        executions("runtime-evidence-synthesis").purposeBinding shouldBe Some("evidence-synthesis")
      }

      "resolve every standard purpose through the built-in Gemma/Ollama defaults" in {
        Given("a Gemma runtime profile with an operator model override")
        val profiles = _profiles(
          "textus.ai.profile" -> "gemma",
          "textus.ai.execution-classes.standard-work.model" -> "gemma3:4b"
        )

        When("the simple and standard-work purposes are resolved")
        val simple = profiles.resolveRequired(AiRunnerRequirement(purpose = Some("simple-work")))
        val standard = profiles.resolveRequired(AiRunnerRequirement(purpose = Some("standard-work")))

        Then("the profile owns local Ollama selection while configuration tunes its model")
        simple.toOption.flatMap(_.runtimeProfile) shouldBe Some("gemma")
        simple.toOption.flatMap(_.requirement.provider) shouldBe Some("gemma")
        simple.toOption.flatMap(_.requirement.mode) shouldBe Some("local")
        simple.toOption.flatMap(_.requirement.engine) shouldBe Some("ollama")
        simple.toOption.flatMap(_.requirement.model) shouldBe Some("gemma:2b")
        standard.toOption.flatMap(_.requirement.model) shouldBe Some("gemma3:4b")
      }

      "resolve built-in simple-work Gemma composite profiles" in {
        Given("the supplied Gemma-simple composite profiles")
        val gemini = _profiles("textus.ai.profile" -> "gemma-simple-gemini")
        val codex = _profiles("textus.ai.profile" -> "gemma-simple-codex-cli")

        When("simple and standard purposes are resolved")
        val geminisimple = gemini.resolveRequired(AiRunnerRequirement(purpose = Some("simple-work")))
        val geministandard = gemini.resolveRequired(AiRunnerRequirement(purpose = Some("standard-work")))
        val codexsimple = codex.resolveRequired(AiRunnerRequirement(purpose = Some("simple-work")))
        val codexstandard = codex.resolveRequired(AiRunnerRequirement(purpose = Some("standard-work")))

        Then("only simple-work is local Gemma and the remaining classes use the named provider")
        geminisimple.toOption.flatMap(_.requirement.provider) shouldBe Some("gemma")
        geminisimple.toOption.flatMap(_.requirement.model) shouldBe Some("gemma:2b")
        geministandard.toOption.flatMap(_.requirement.provider) shouldBe Some("google")
        geministandard.toOption.flatMap(_.requirement.model) shouldBe Some("gemini-2.5-flash")
        codexsimple.toOption.flatMap(_.requirement.provider) shouldBe Some("gemma")
        codexstandard.toOption.flatMap(_.requirement.provider) shouldBe Some("codex")
        codexstandard.toOption.flatMap(_.reasoningLevel) shouldBe Some("high")
      }

      "resolve built-in Gemma-work composite profiles" in {
        Given("the supplied Gemma-work composite profiles")
        val gemini = _profiles("textus.ai.profile" -> "gemma-work-gemini")
        val codex = _profiles("textus.ai.profile" -> "gemma-work-codex-cli")

        When("simple work, standard work, and thinking purposes are resolved")
        val geminisimple = gemini.resolveRequired(AiRunnerRequirement(purpose = Some("simple-work")))
        val geminiwork = gemini.resolveRequired(AiRunnerRequirement(purpose = Some("standard-work")))
        val geminithinking = gemini.resolveRequired(AiRunnerRequirement(purpose = Some("simple-thinking")))
        val geminiadvancedthinking = gemini.resolveRequired(AiRunnerRequirement(purpose = Some("advanced-thinking")))
        val codexwork = codex.resolveRequired(AiRunnerRequirement(purpose = Some("standard-work")))
        val codexthinking = codex.resolveRequired(AiRunnerRequirement(purpose = Some("simple-thinking")))
        val codexadvancedthinking = codex.resolveRequired(AiRunnerRequirement(purpose = Some("advanced-thinking")))

        Then("Gemma handles bounded work while every thinking class is directly commercial")
        geminisimple.toOption.flatMap(_.requirement.provider) shouldBe Some("gemma")
        geminisimple.toOption.flatMap(_.requirement.model) shouldBe Some("gemma:2b")
        geminiwork.toOption.flatMap(_.requirement.provider) shouldBe Some("gemma")
        geminiwork.toOption.flatMap(_.requirement.model) shouldBe Some("gemma3:12b")
        geminithinking.toOption.flatMap(_.requirement.provider) shouldBe Some("google")
        geminithinking.toOption.flatMap(_.requirement.model) shouldBe Some("gemini-2.5-pro")
        geminiadvancedthinking.toOption.flatMap(_.requirement.provider) shouldBe Some("google")
        codexwork.toOption.flatMap(_.requirement.provider) shouldBe Some("gemma")
        codexwork.toOption.flatMap(_.requirement.model) shouldBe Some("gemma3:12b")
        codexthinking.toOption.flatMap(_.requirement.provider) shouldBe Some("codex")
        codexthinking.toOption.flatMap(_.reasoningLevel) shouldBe Some("medium")
        codexadvancedthinking.toOption.flatMap(_.reasoningLevel) shouldBe Some("high")
      }

      "resolve the built-in Claude Code profile through fixed model aliases" in {
        Given("the Claude Code runtime profile")
        val profiles = _profiles("textus.ai.profile" -> "claude-code")

        When("standard and deep purposes are resolved")
        val standard = profiles.resolveRequired(AiRunnerRequirement(purpose = Some("standard-work")))
        val deep = profiles.resolveRequired(AiRunnerRequirement(purpose = Some("deep-thinking")))

        Then("the profile owns local Claude Code selection and model aliases")
        standard.toOption.flatMap(_.requirement.provider) shouldBe Some("claude")
        standard.toOption.flatMap(_.requirement.engine) shouldBe Some("claude-code")
        standard.toOption.flatMap(_.requirement.model) shouldBe Some("sonnet")
        deep.toOption.flatMap(_.requirement.model) shouldBe Some("opus")
      }

      "keep direct Anthropic API and Claude Code CLI profiles distinct" in {
        Given("the built-in direct API and managed CLI profiles")
        val api = _profiles("textus.ai.profile" -> "anthropic")
        val cli = _profiles("textus.ai.profile" -> "claude-code")

        When("the same deep-thinking purpose is resolved")
        val apiresolution = api.resolveRequired(AiRunnerRequirement(purpose = Some("deep-thinking")))
        val cliresolution = cli.resolveRequired(AiRunnerRequirement(purpose = Some("deep-thinking")))

        Then("the API uses remote Anthropic while the CLI uses a managed local Claude Code runtime")
        apiresolution.toOption.flatMap(_.requirement.provider) shouldBe Some("anthropic")
        apiresolution.toOption.flatMap(_.requirement.mode) shouldBe Some("remote")
        apiresolution.toOption.flatMap(_.requirement.engine) shouldBe Some("claude")
        apiresolution.toOption.flatMap(_.requirement.model) shouldBe Some("claude-opus-4-20250514")
        cliresolution.toOption.flatMap(_.requirement.provider) shouldBe Some("claude")
        cliresolution.toOption.flatMap(_.requirement.mode) shouldBe Some("local")
        cliresolution.toOption.flatMap(_.requirement.engine) shouldBe Some("claude-code")
        cliresolution.toOption.flatMap(_.requirement.model) shouldBe Some("opus")
      }

    }

    "application-purpose policy" which {
      "map an application purpose to its standard purpose without granting caller selection" in {
        Given("a mapped application purpose with a narrower output bound")
        val profiles = _profiles(Vector(_registration(
          "sanpomap-scenario-generation",
          "structured-extraction",
          AiRunnerApplicationPurposePolicy(maxOutputTokens = Some(120), maxConcurrent = Some(1))
        )),
          "textus.ai.profile" -> "gemini",
          "textus.ai.application-purposes.sanpomap-scenario-generation.max-output-tokens" -> "100"
        )

        When("the application purpose is resolved and a caller attempts a provider selection")
        val mapped = profiles.resolveRequired(AiRunnerRequirement(
          purpose = Some("sanpomap-scenario-generation")
        ))
        val selected = profiles.resolveRequired(AiRunnerRequirement(
          purpose = Some("sanpomap-scenario-generation"),
          provider = Some("openai")
        ))

        Then("only the mapped standard purpose reaches the runtime profile")
        mapped.toOption.flatMap(_.requirement.executionClass) shouldBe Some(AiExecutionClass.StandardWork)
        mapped.toOption.flatMap(_.policy.maxOutputTokens) shouldBe Some(100)
        profiles.concurrencyAdmissionC.toOption.flatten should not be empty
        selected.isFaillure shouldBe true
        selected.toString should include ("callers may select only an application purpose")
      }

      "reject legacy configuration aliases before resolution and publish safe facts" in {
        Given("a selected profile together with replaced canonical and alias keys")
        val legacy = _profiles(
          "textus.ai.profile" -> "gemini",
          "textus.ai.model-profiles.old.provider" -> "google"
        )
        val replacedpurpose = _profiles(
          "textus.ai.profile" -> "gemini",
          "textus.ai.purposes.structured-extraction.provider" -> "openai"
        )
        val legacylevel = _profiles(
          "textus.ai.profile" -> "gemini",
          "cncf.runtime.ai.levels.standard-work.model-profile" -> "old"
        )
        val invalidapplication = _profiles(Vector(_registration(
          "sanpomap-scenario-generation",
          "structured-extraction"
        )),
          "textus.ai.profile" -> "gemini",
          "textus.ai.application-purposes.sanpomap-scenario-generation.provider" -> "openai"
        )
        val current = _profiles("textus.ai.profile" -> "gemini")

        When("the runtime resolves a request")
        val rejected = legacy.resolveRequired(AiRunnerRequirement(purpose = Some("structured-extraction")))
        val replaced = replacedpurpose.resolveRequired(AiRunnerRequirement(purpose = Some("structured-extraction")))
        val level = legacylevel.resolveRequired(AiRunnerRequirement(purpose = Some("structured-extraction")))
        val application = invalidapplication.resolveRequired(AiRunnerRequirement(purpose = Some("sanpomap-scenario-generation")))
        val metadata = current.resolveRequired(AiRunnerRequirement(purpose = Some("structured-extraction")))
          .toOption.get.executionMetadata(None, Vector.empty)

        Then("legacy configuration fails structurally and new facts disclose no model-profile identity")
        rejected.isFaillure shouldBe true
        rejected.toString should include ("Legacy AI configuration is not supported")
        replaced.isFaillure shouldBe true
        replaced.toString should include ("Standard AI purposes are runtime-owned")
        level.isFaillure shouldBe true
        level.toString should include ("Legacy AI configuration is not supported")
        application.isFaillure shouldBe true
        application.toString should include ("AI application purpose may not configure this key")
        metadata(AiExecutionFacts.POLICY_RUNTIME_PROFILE) shouldBe "gemini"
        metadata(AiExecutionFacts.POLICY_EFFECTIVE_EXECUTION_CLASS) shouldBe "standard-work"
        metadata should not contain "ai.policy.model_profile"
        metadata should not contain "ai.policy.logical_level"
      }

      "resolve registered defaults without application-purpose configuration" in {
        Given("a registered application purpose with a default policy")
        val profiles = _profiles(Vector(_registration(
          "sanpomap-location-investigation",
          "web-analysis",
          AiRunnerApplicationPurposePolicy(maxOutputTokens = Some(120))
        )), "textus.ai.profile" -> "gemini")

        When("the application calls its registered purpose")
        val resolution = profiles.resolveRequired(AiRunnerRequirement(
          purpose = Some("sanpomap-location-investigation"),
          purposeRequired = true
        ))

        Then("the registration supplies the standard purpose and policy defaults")
        resolution.toOption.flatMap(_.effectiveStandardPurpose) shouldBe Some("web-analysis")
        resolution.toOption.flatMap(_.policy.maxOutputTokens) shouldBe Some(120)
      }

      "reject duplicate invalid and configuration-only application purposes structurally" in {
        Given("duplicate, invalid, and unregistered application-purpose definitions")
        val duplicate = _profiles(Vector(
          _registration("sanpomap-scenario-generation", "structured-extraction"),
          _registration("sanpomap-scenario-generation", "web-analysis")
        ), "textus.ai.profile" -> "gemini")
        val invalid = _profiles(Vector(_registration(
          "sanpomap-scenario-generation",
          "not-a-standard-purpose"
        )), "textus.ai.profile" -> "gemini")
        val configurationonly = _profiles(
          "textus.ai.profile" -> "gemini",
          "textus.ai.application-purposes.sanpomap-scenario-generation.max-output-tokens" -> "120"
        )

        When("the runtime resolves application requests")
        val duplicated = duplicate.resolveRequired(AiRunnerRequirement(
          purpose = Some("sanpomap-scenario-generation"), purposeRequired = true
        ))
        val unsupported = invalid.resolveRequired(AiRunnerRequirement(
          purpose = Some("sanpomap-scenario-generation"), purposeRequired = true
        ))
        val configured = configurationonly.resolveRequired(AiRunnerRequirement(
          purpose = Some("sanpomap-scenario-generation"), purposeRequired = true
        ))

        Then("every malformed catalog condition fails before provider selection")
        duplicated.toString should include ("Duplicate AI application-purpose registration")
        unsupported.toString should include ("unknown standard purpose")
        configured.toString should include ("configuration does not register a purpose")
      }
    }
  }

  private def _profiles(values: (String, String)*): AiProfileConfig =
    _profiles(Vector.empty, values*)

  private def _profiles(
    registrations: Vector[AiRunnerApplicationPurposeRegistration],
    values: (String, String)*
  ): AiProfileConfig =
    AiProfileConfig.fromConfiguration(Some(ResolvedConfiguration(
      Configuration(values.map { case (key, value) => key -> ConfigurationValue.StringValue(value) }.toMap),
      ConfigurationTrace.empty
    )), AiApplicationPurposeCatalog.fromRegistrations(registrations))

  private def _registration(
    name: String,
    standardpurpose: String,
    policy: AiRunnerApplicationPurposePolicy = AiRunnerApplicationPurposePolicy()
  ): AiRunnerApplicationPurposeRegistration =
    AiRunnerApplicationPurposeRegistration(Vector(AiRunnerApplicationPurpose(
      name,
      standardpurpose,
      policy
    )))
}
