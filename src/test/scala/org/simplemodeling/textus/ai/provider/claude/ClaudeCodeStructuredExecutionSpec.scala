package org.simplemodeling.textus.ai.provider.claude

import io.circe.jawn.JawnParser
import io.circe.Json
import java.nio.file.{Files, Path}
import java.nio.charset.StandardCharsets.UTF_8
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.spi.ai.runner.AiRecordRequest
import org.goldenport.record.Record
import org.goldenport.cncf.processexecution.*
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.simplemodeling.textus.ai.runtime.AiStructuredOutputSchema

/*
 * @since   Dec. 16, 2026
 * @version Dec. 16, 2026
 */
final class ClaudeCodeStructuredExecutionSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  "Claude Code structured execution" should {
    "enforce the full UTF-8 managed input limit for the separate large program" in {
      Given("a schema, exact serialized input boundary, and no managed program grant")
      given ExecutionContext = ExecutionContext.create()
      val schema = Json.obj("type" -> Json.fromString("object"))
      def _bytes_(prompt: String): Int = Json.obj("prompt" -> Json.fromString(prompt), "schema" -> schema)
        .noSpaces.getBytes(UTF_8).length
      val prompt = "x" * (ClaudeCodeStructuredExecution.largeInputBytes - _bytes_(""))
      val classification = """{"workKind":"independent-review","workPurpose":"integration","executionClass":"advanced-thinking","independenceRequired":true}"""
      def _request_(value: String) = AiRecordRequest(value, Record.data("schemaJson" -> schema.noSpaces), metadata = Map(
        "ai.task.operation" -> "preflight", "ai.task.work-routing" -> classification))
      When("the exact boundary, one byte over it, and a multibyte character are measured")
      val exact = ClaudeCodeStructuredExecution.runLargeC(_request_(prompt), None)
      val over = ClaudeCodeStructuredExecution.runLargeC(_request_(prompt + "x"), None)
      Then("the boundary is admitted for preflight but the absent grant prevents launch")
      _bytes_(prompt) shouldBe ClaudeCodeStructuredExecution.largeInputBytes
      _bytes_("あ") - _bytes_("a") shouldBe 2
      exact.toOption.get.record.getString("observationJson").get should include ("not-started")
      over.isSuccess shouldBe false
    }

    "supply the Home owner to the no-tools process and project only structured evidence" in {
      Given("a controlled executable under an isolated Home with a closed schema")
      val root = Files.createTempDirectory(Files.createDirectories(Path.of("target", "claude-structured-spec")), "home-")
      val cli = Files.writeString(root.resolve("claude"),
        """#!/bin/sh
          |[ "$USER" = "$(/usr/bin/id -un)" ] || exit 10
          |[ "$1" = '--print' ] && [ "$4" = '--json-schema' ] || exit 11
          |[ "$6" = '--tools' ] && [ -z "$7" ] && [ "$9" = 'mcp__*' ] || exit 12
          |[ -z "$ANTHROPIC_API_KEY" ] || exit 13
          |[ "${18}" = '--model' ] && [ "${19}" = 'sonnet' ] && [ "${20}" = '--effort' ] && [ "${21}" = 'high' ] || exit 15
          |read -r prompt
          |[ "$prompt" = 'Synthetic review' ] || exit 14
          |printf '%s' 'private-stderr' >&2
          |printf '%s' '{"type":"result","subtype":"success","is_error":false,"structured_output":{"ok":true},"model":"claude-sonnet-fixture","usage":{"input_tokens":4}}'
          |""".stripMargin)
      cli.toFile.setExecutable(true) shouldBe true
      val parser = JawnParser(allowDuplicateKeys = false)
      val schema = parser.parse("""{"type":"object","properties":{"ok":{"type":"boolean"}},"required":["ok"],"additionalProperties":false}""").toOption.get
      val validator = AiStructuredOutputSchema._read_json_c(schema).toOption.get
      val capability = ProcessCapabilityId.parseC("textus-ai-claude-no-tools-v1").toOption.get
      val program = "textus-ai-claude-no-tools"

      When("the common recipe admits and runs the executable")
      val admitted = ClaudeCodeStructuredExecution._resolve_local_c(ProcessExecutionRequest(capability),
        cli.toAbsolutePath, root.toAbsolutePath, program, "Synthetic review\n", schema, model = Some("sonnet"), effort = Some("high")).toOption.get
      val driver = new LocalProcessExecutionDriver()
      val observed = try driver.startC(admitted).flatMap(_.awaitC).toOption.get finally driver.close()
      val response = ClaudeCodeStructuredExecution._observed(program, observed, validator)
      val text = response.record.getString("observationJson").get
      val cursor = parser.parse(text).toOption.get.hcursor

      Then("the response preserves the program and usage while omitting raw process output")
      observed.termination shouldBe ProcessExecutionTermination.Exited(0)
      admitted.definition.allowsWorkingDirectory shouldBe false
      admitted.definition.allowedInputFiles shouldBe empty
      admitted.effectiveArguments.takeRight(4) shouldBe Vector("--model", "sonnet", "--effort", "high")
      response.model shouldBe Some("claude-sonnet-fixture")
      cursor.get[String]("program").toOption shouldBe Some(program)
      cursor.get[String]("disposition").toOption shouldBe Some("completed")
      cursor.get[Long]("inputTokens").toOption shouldBe Some(4L)
      cursor.downField("output").get[Boolean]("ok").toOption shouldBe Some(true)
      text should not include ("private-stderr")

      And("a response that violates the schema is refused")
      val invalid = AiStructuredOutputSchema._read_json_c(parser.parse(
        """{"type":"object","properties":{"ok":{"type":"string"}},"required":["ok"]}""").toOption.get).toOption.get
      val rejected = ClaudeCodeStructuredExecution._observed(program, observed, invalid)
      val result = parser.parse(rejected.record.getString("observationJson").get).toOption.get.hcursor
      result.get[String]("disposition").toOption shouldBe Some("refused")
      result.get[String]("reason").toOption shouldBe Some("schema-mismatch")
      result.downField("output").focus.exists(_.isNull) shouldBe true
    }
  }
}
