package org.simplemodeling.textus.ai.provider.openai

import java.net.URI
import java.nio.file.Path

import io.circe.{ACursor, HCursor, Json, JsonObject}
import scala.util.Try
import org.goldenport.Consequence
import org.goldenport.cncf.component.{ExtensionPoint, ServiceContract, VariationSelection}
import org.goldenport.cncf.config.RuntimeConfig
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.spi.ai.runner.AiTool
import org.goldenport.configuration.ResolvedConfiguration
import org.simplemodeling.model.value.MessageRole
import org.simplemodeling.textus.airuntime.ai.*
import org.simplemodeling.textus.ai.runtime.AiDispatchContract.WorkKind
import org.simplemodeling.textus.ai.runtime.{AiRequestProperties, AiTaskAllowanceAuthority, AiTaskDeadline, AiTaskManagedHttpPost, AiTaskManagedPost, AiTaskManagedPostResult, AiTaskRequest, ChatService, GenerateService, HttpSupport, ProviderHttpEvidence, ToolCallingChatService}

/*
 * @since   Jul.  2, 2026
 *  version Aug. 21, 2026
 *  version Nov. 22, 2026
 * @version Dec.  6, 2026
 * @author  ASAMI, Tomoharu
 */

final case class OpenAiRuntimeConfig(
  provider: String = "openai",
  mode: String = "remote",
  engine: String = "gpt",
  endpoint: URI,
  apiKey: String,
  model: String,
  timeoutSeconds: Long = 30L,
  organization: Option[String] = None,
  project: Option[String] = None
)

object OpenAiConfig:
  private val _timeout_keys = Vector(
    "textus.ai.openai.timeout-seconds",
    "textus.runtime.ai.openai.timeout-seconds",
    "cncf.ai.openai.timeout-seconds",
    "cncf.runtime.ai.openai.timeout-seconds"
  )

  private[ai] def _explicit_timeout(configuration: ResolvedConfiguration): Option[Long] =
    _config_strings(configuration, _timeout_keys).headOption.flatMap(_.toLongOption)
  def fromConfiguration(
    configuration: ResolvedConfiguration
  ): Option[OpenAiRuntimeConfig] =
    _from_configuration(configuration, OpenAiHostEvidenceVerifier._home_path)

  private[openai] def _from_configuration(configuration: ResolvedConfiguration,
    homeroot: Option[Path]
  ): Option[OpenAiRuntimeConfig] =
    for
      apiKey <- if (OpenAiPrepaidCredit._enabled(Some(configuration), homeroot))
        OpenAiHostEvidenceVerifier._trusted_home_api_key(configuration, OpenAiHostEvidenceVerifier.ApiKey.Daily, homeroot)
      else _config_strings(configuration, Vector(
        OpenAiHostEvidenceVerifier.ApiKey.Daily.key,
        "textus.ai.openai.apiKey",
        "textus.runtime.ai.openai.api-key",
        "cncf.ai.openai.api-key",
        "cncf.runtime.ai.openai.api-key"
      )).headOption
      model <- _config_strings(configuration, Vector(
        "textus.ai.openai.model",
        "textus.runtime.ai.openai.model",
        "cncf.ai.openai.model",
        "cncf.runtime.ai.openai.model",
        "textus.ai.llm.model",
        "cncf.ai.llm.model"
      )).headOption
      endpoint <- Try(URI.create(_config_strings(configuration, Vector(
        "textus.ai.openai.endpoint",
        "textus.runtime.ai.openai.endpoint",
        "cncf.ai.openai.endpoint",
        "cncf.runtime.ai.openai.endpoint"
      )).headOption.getOrElse("https://api.openai.com"))).toOption
    yield
      OpenAiRuntimeConfig(
        endpoint = endpoint,
        apiKey = apiKey,
        model = model,
        timeoutSeconds = _explicit_timeout(configuration).getOrElse(30L),
        organization = _config_strings(configuration, Vector("textus.ai.openai.organization")).headOption,
        project = _config_strings(configuration, Vector("textus.ai.openai.project")).headOption
      )

  private def _config_strings(
    configuration: ResolvedConfiguration,
    keys: Vector[String]
  ): Vector[String] =
    keys.flatMap(key => Try(RuntimeConfig.getString(configuration, key)).toOption.flatten)
      .flatMap(value => Option(value))
      .map(_.trim)
      .filter(_.nonEmpty)

private object OpenAiJson:
  def generateRequest(request: GenerateRequest, model: String): Json =
    val base = JsonObject(
      "model" -> Json.fromString(model),
      "messages" -> Json.arr(
        Json.obj(
          "role" -> Json.fromString("user"),
          "content" -> Json.fromString(request.prompt)
        )
      ),
      "stream" -> Json.False
    )
    Json.fromJsonObject(_with_generation_options(base, request.temperature, request.maxTokens))

  def chatRequest(request: ChatRequest, model: String): Json =
    val messages = request.messages.map { message =>
      Json.obj(
        "role" -> Json.fromString(_role(message.role)),
        "content" -> Json.fromString(message.content)
      )
    }
    Json.fromJsonObject(
      _with_generation_options(
        JsonObject(
        "model" -> Json.fromString(model),
        "messages" -> Json.fromValues(messages),
        "stream" -> Json.False
        ),
        request.temperature,
        request.maxTokens
      )
    )

  def extractText(json: Json): Consequence[String] =
    _string_at(json.hcursor, List("choices", "0", "message", "content"))

  def responseGenerateRequest(request: GenerateRequest, model: String): Json =
    _response_request(model, Json.fromString(request.prompt), request.properties, request.maxTokens)

  def responseChatRequest(request: ChatRequest, model: String): Json =
    val input = Json.fromValues(
      request.messages.map { message =>
        Json.obj(
          "role" -> Json.fromString(_role(message.role)),
          "content" -> Json.fromString(message.content)
        )
      }
    )
    _response_request(model, input, request.properties, request.maxTokens)

  def toolChatRequest(request: ToolChatRequest, model: String): Consequence[Json] =
    _tool_messages_c(request.messages).map { input =>
      val base = JsonObject(
        "model" -> Json.fromString(model),
        "input" -> Json.fromValues(input),
        "tools" -> Json.fromValues(
          _provider_tools(AiRequestProperties.tools(request.properties), request.properties).map(_._2) ++
            request.tools.map(_function_tool)
        )
      )
      Json.fromJsonObject(_with_response_options(base, request.properties, request.maxTokens))
    }

  def extractResponseText(json: Json): Consequence[String] =
    json.hcursor.get[String]("output_text") match
      case Right(s) => Consequence.success(s)
      case Left(_) =>
        _string_at(json.hcursor, List("output", "0", "content", "0", "text"))

  def extractToolResponse(json: Json): Consequence[ToolChatResponse] = {
    val output = json.hcursor.downField("output").focus.flatMap(_.asArray).getOrElse(Vector.empty)
    val text = _response_output_text(output)
    output.foldLeft(Consequence.success(Vector.empty[ToolCall])) { (z, item) =>
      if (!item.hcursor.get[String]("type").toOption.contains("function_call"))
        z
      else
        for {
          calls <- z
          callid <- _required_string_c(item, "call_id", "OpenAI function call has no call_id")
          name <- _required_string_c(item, "name", "OpenAI function call has no function name")
          arguments <- item.hcursor.get[String]("arguments") match {
            case Right(value) => io.circe.parser.parse(value).fold(
              _ => Consequence.valueInvalid("OpenAI function call has invalid JSON arguments"),
              Consequence.success
            )
            case Left(_) => Consequence.valueInvalid("OpenAI function call has no arguments")
          }
        } yield calls :+ ToolCall(name, arguments)._with_provider_call_id(Some(callid))
    }.map { calls =>
      ToolChatResponse(
        ToolChatMessage("assistant", text, calls)
          ._with_provider_continuation(Some(Json.fromValues(output))),
        json.hcursor.get[String]("model").toOption,
        responseMetadata(json, Vector.empty)
      )
    }
  }

  def responseMetadata(json: Json, properties: Vector[org.goldenport.protocol.Property]): Map[String, String] =
    val tools = AiRequestProperties.tools(properties)
    val webcalls =
      json.hcursor.downField("output").focus.flatMap(_.asArray).getOrElse(Vector.empty)
        .count(_.hcursor.get[String]("type").toOption.contains("web_search_call"))
    Map(
      "ai.tools" -> tools.map(_.id).mkString(","),
      "ai.provider_tools" -> _provider_tools(tools, properties).map(_._1).mkString(","),
      "openai.web_search_calls" -> webcalls.toString
    ) ++ _response_facts(json)

  private def _response_request(
    model: String,
    input: Json,
    properties: Vector[org.goldenport.protocol.Property],
    maxTokens: Option[Int]
  ): Json =
    val base = JsonObject(
      "model" -> Json.fromString(model),
      "input" -> input,
      "tools" -> Json.fromValues(_provider_tools(AiRequestProperties.tools(properties), properties).map(_._2))
    )
    Json.fromJsonObject(_with_response_options(base, properties, maxTokens))

  private def _provider_tools(
    tools: Vector[AiTool],
    properties: Vector[org.goldenport.protocol.Property]
  ): Vector[(String, Json)] =
    Option.when(tools.exists(t => t == AiTool.WebSearch || t == AiTool.UrlContext)) {
      "web_search" -> Json.fromJsonObject(
        _with_openai_web_search_options(JsonObject("type" -> Json.fromString("web_search")), properties)
      )
    }.toVector

  private def _function_tool(tool: ToolDefinition): Json = {
    val base = JsonObject(
      "type" -> Json.fromString("function"),
      "name" -> Json.fromString(tool.name),
      "parameters" -> tool.inputSchema
    )
    Json.fromJsonObject(tool.description.map(value => base.add("description", Json.fromString(value))).getOrElse(base))
  }

  private def _tool_messages_c(messages: Vector[ToolChatMessage]): Consequence[Vector[Json]] =
    messages.foldLeft(Consequence.success(Vector.empty[Json])) { (z, message) =>
      for {
        values <- z
        rendered <- _tool_message_c(message)
      } yield values ++ rendered
    }

  private def _tool_message_c(message: ToolChatMessage): Consequence[Vector[Json]] = message.role match {
    case "user" => Consequence.success(Vector(Json.obj(
      "role" -> Json.fromString("user"),
      "content" -> Json.fromString(message.content)
    )))
    case "assistant" =>
      message._provider_continuation_option.flatMap(_.asArray) match {
        case Some(output) => Consequence.success(output)
        case None => _render_assistant_calls_c(message)
      }
    case "tool" =>
      for {
        name <- message.toolName.map(Consequence.success).getOrElse(
          Consequence.valueInvalid("OpenAI function result has no function name")
        )
        callid <- message._provider_call_id_option.map(Consequence.success).getOrElse(
          Consequence.valueInvalid(s"OpenAI function result has no provider call id for $name")
        )
      } yield Vector(Json.obj(
        "type" -> Json.fromString("function_call_output"),
        "call_id" -> Json.fromString(callid),
        "output" -> Json.fromString(message.content)
      ))
    case value => Consequence.valueInvalid(s"OpenAI tool message role is unsupported: $value")
  }

  private def _render_assistant_calls_c(message: ToolChatMessage): Consequence[Vector[Json]] =
    message.toolCalls.foldLeft(Consequence.success(Vector.empty[Json])) { (z, call) =>
        for {
          values <- z
          callid <- call._provider_call_id_option.map(Consequence.success).getOrElse(
            Consequence.valueInvalid(s"OpenAI function continuation has no provider call id for ${call.name}")
          )
        } yield values :+ Json.obj(
          "type" -> Json.fromString("function_call"),
          "call_id" -> Json.fromString(callid),
          "name" -> Json.fromString(call.name),
          "arguments" -> Json.fromString(call.arguments.noSpaces)
        )
      }.map { calls =>
        val text = Option(message.content).map(_.trim).filter(_.nonEmpty).toVector.map { value =>
          Json.obj("role" -> Json.fromString("assistant"), "content" -> Json.fromString(value))
        }
        text ++ calls
      }

  private def _response_output_text(output: Vector[Json]): String =
    output.flatMap { item =>
      if (item.hcursor.get[String]("type").toOption.contains("message"))
        item.hcursor.downField("content").focus.flatMap(_.asArray).getOrElse(Vector.empty)
          .filter(_.hcursor.get[String]("type").toOption.contains("output_text"))
          .flatMap(_.hcursor.get[String]("text").toOption)
      else
        Vector.empty
    }.mkString

  private def _required_string_c(item: Json, field: String, message: String): Consequence[String] =
    item.hcursor.get[String](field) match {
      case Right(value) if value.trim.nonEmpty => Consequence.success(value.trim)
      case _ => Consequence.valueInvalid(message)
    }

  private def _with_response_options(
    base: JsonObject,
    properties: Vector[org.goldenport.protocol.Property],
    maxTokens: Option[Int]
  ): JsonObject = {
    val withmax = maxTokens.map(value => base.add("max_output_tokens", Json.fromInt(value))).getOrElse(base)
    AiRequestProperties.string(properties, Vector(
      "ai.openai.reasoning.effort",
      "textus.ai.openai.reasoning.effort",
      "openai.reasoning.effort"
    )).map(value =>
      withmax.add("reasoning", Json.obj("effort" -> Json.fromString(value)))
    ).getOrElse(withmax)
  }

  private def _with_openai_web_search_options(
    base: JsonObject,
    properties: Vector[org.goldenport.protocol.Property]
  ): JsonObject =
    Vector(
      "search_context_size" -> AiRequestProperties.string(properties, Vector(
        "ai.openai.web_search.search_context_size",
        "ai.openai.web-search.search-context-size",
        "textus.ai.openai.web_search.search_context_size",
        "openai.web_search.search_context_size"
      )),
      "return_token_budget" -> AiRequestProperties.string(properties, Vector(
        "ai.openai.web_search.return_token_budget",
        "ai.openai.web-search.return-token-budget",
        "textus.ai.openai.web_search.return_token_budget",
        "openai.web_search.return_token_budget"
      ))
    ).foldLeft(base) {
      case (z, (key, Some(value))) => z.add(key, Json.fromString(value))
      case (z, _) => z
    }

  private def _with_generation_options(
    base: JsonObject,
    temperature: Option[Double],
    maxTokens: Option[Int]
  ): JsonObject =
    val withTemperature = temperature.map(x => base.add("temperature", Json.fromDoubleOrNull(x))).getOrElse(base)
    maxTokens.map(x => withTemperature.add("max_completion_tokens", Json.fromInt(x))).getOrElse(withTemperature)

  private def _response_facts(json: Json): Map[String, String] =
    _optional_facts(Vector(
      "openai.response_id" -> json.hcursor.get[String]("id").toOption,
      "openai.finish_reason" -> _string_at_paths(json.hcursor, Vector(
        List("choices", "0", "finish_reason"),
        List("incomplete_details", "reason")
      )),
      "openai.usage.input_tokens" -> _long_at_paths(json.hcursor, Vector(
        List("usage", "input_tokens"),
        List("usage", "prompt_tokens")
      )),
      "openai.usage.output_tokens" -> _long_at_paths(json.hcursor, Vector(
        List("usage", "output_tokens"),
        List("usage", "completion_tokens")
      )),
      "openai.usage.cached_input_tokens" -> _long_at_paths(json.hcursor, Vector(
        List("usage", "input_tokens_details", "cached_tokens"),
        List("usage", "prompt_tokens_details", "cached_tokens")
      )),
      "openai.usage.reasoning_tokens" -> _long_at_paths(json.hcursor, Vector(
        List("usage", "output_tokens_details", "reasoning_tokens"),
        List("usage", "completion_tokens_details", "reasoning_tokens")
      )),
      "openai.usage.total_tokens" -> _long_at_paths(json.hcursor, Vector(List("usage", "total_tokens")))
    ))

  private def _optional_facts(values: Vector[(String, Option[String])]): Map[String, String] =
    values.collect { case (key, Some(value)) if value.trim.nonEmpty => key -> value.trim }.toMap

  private def _string_at_paths(cursor: HCursor, paths: Vector[List[String]]): Option[String] =
    paths.iterator.flatMap(path => _cursor_at(cursor, path).flatMap(_.as[String].toOption)).map(_.trim).find(_.nonEmpty)

  private def _long_at_paths(cursor: HCursor, paths: Vector[List[String]]): Option[String] =
    paths.iterator.flatMap(path => _cursor_at(cursor, path).flatMap(_.as[Long].toOption)).map(_.toString).toSeq.headOption

  private def _cursor_at(cursor: HCursor, path: List[String]): Option[ACursor] =
    path.foldLeft(Option(cursor: ACursor)) { (z, key) =>
      z.map { c =>
        key.toIntOption match
          case Some(i) => c.downN(i)
          case None => c.downField(key)
      }
    }.filter(_.succeeded)

  private def _role(role: MessageRole): String = role match
    case MessageRole.System => "system"
    case MessageRole.User => "user"
    case MessageRole.Assistant => "assistant"

  private def _string_at(cursor: HCursor, path: List[String]): Consequence[String] =
    path.foldLeft(Option(cursor: ACursor)) { (z, key) =>
      z.map { c =>
        key.toIntOption match
          case Some(i) => c.downN(i)
          case None => c.downField(key)
      }
    } match
      case Some(c) if c.succeeded =>
        c.as[String] match
          case Right(s) => Consequence.success(s)
          case Left(e) => Consequence.valueInvalid(e.getMessage)
      case None =>
        Consequence.valueInvalid(s"Missing path: ${path.mkString(".")}")
      case _ =>
        Consequence.valueInvalid(s"Missing path: ${path.mkString(".")}")

final class OpenAiGenerateService(config: OpenAiRuntimeConfig, context: ExecutionContext) extends GenerateService:
  override def generate(req: GenerateRequest): Consequence[GenerateResponse] =
    given ExecutionContext = context
    val model = AiRequestProperties.effectiveModel(config.model, req.properties, "openai")
    AiRequestProperties.validateTools(req.properties).flatMap { tools =>
      if tools.isEmpty then
        _generate(req, model, "/v1/chat/completions", OpenAiJson.generateRequest(req, model))(OpenAiJson.extractText)
      else
        _generate(req, model, "/v1/responses", OpenAiJson.responseGenerateRequest(req, model))(OpenAiJson.extractResponseText)
    }

  private def _generate(req: GenerateRequest, model: String, path: String, body: Json)(
    extract: Json => Consequence[String]
  )(using ExecutionContext): Consequence[GenerateResponse] =
    HttpSupport.postResponse(
      config.endpoint, path, body, AiRequestProperties.effectiveTimeoutSeconds(config.timeoutSeconds, req.properties),
      Vector("Authorization" -> s"Bearer ${config.apiKey}"), req.properties
    ).flatMap { response =>
      val text = response.getString
      val capturehttp = req.recordSchema.nonEmpty && ProviderHttpEvidence.requested(req.properties)
      val evidence =
        if capturehttp then
          ProviderHttpEvidence.capture(response, text, config.apiKey)
        else Map.empty[String, String]
      val result = HttpSupport.decode(response.code, text.getOrElse(""), includeParseError = !capturehttp).flatMap { json =>
        extract(json).map(value => GenerateResponse(value, Some(model), OpenAiJson.responseMetadata(json, req.properties) ++ evidence))
      }
      ProviderHttpEvidence.retainOnFailure(result, evidence)
    }

final class OpenAiChatService(config: OpenAiRuntimeConfig, context: ExecutionContext) extends ToolCallingChatService:
  override def chat(req: ChatRequest): Consequence[ChatResponse] =
    given ExecutionContext = context
    val model = AiRequestProperties.effectiveModel(config.model, req.properties, "openai")
    AiRequestProperties.validateTools(req.properties).flatMap { tools =>
    if (tools.isEmpty)
      HttpSupport.post(
        config.endpoint,
        "/v1/chat/completions",
        OpenAiJson.chatRequest(req, model),
        AiRequestProperties.effectiveTimeoutSeconds(config.timeoutSeconds, req.properties),
        headers = Vector("Authorization" -> s"Bearer ${config.apiKey}"),
        properties = req.properties
      ).flatMap { json =>
        OpenAiJson.extractText(json).map { text =>
          ChatResponse(Message(MessageRole.Assistant, text), Some(model), OpenAiJson.responseMetadata(json, req.properties))
        }
      }
    else
      HttpSupport.post(
        config.endpoint,
        "/v1/responses",
        OpenAiJson.responseChatRequest(req, model),
        AiRequestProperties.effectiveTimeoutSeconds(config.timeoutSeconds, req.properties),
        headers = Vector("Authorization" -> s"Bearer ${config.apiKey}"),
        properties = req.properties
      ).flatMap { json =>
        OpenAiJson.extractResponseText(json).map { text =>
          ChatResponse(Message(MessageRole.Assistant, text), Some(model), OpenAiJson.responseMetadata(json, req.properties))
        }
      }
    }

  override def chatWithTools(req: ToolChatRequest): Consequence[ToolChatResponse] =
    given ExecutionContext = context
    val model = AiRequestProperties.effectiveModel(config.model, req.properties, "openai")
    for {
      body <- OpenAiJson.toolChatRequest(req, model)
      json <- HttpSupport.post(
        config.endpoint,
        "/v1/responses",
        body,
        AiRequestProperties.effectiveTimeoutSeconds(config.timeoutSeconds, req.properties),
        headers = Vector("Authorization" -> s"Bearer ${config.apiKey}"),
        properties = req.properties
      )
      response <- OpenAiJson.extractToolResponse(json)
    } yield response.copy(model = Some(model), metadata = response.metadata ++ OpenAiJson.responseMetadata(json, req.properties))

final class OpenAiGenerateExtensionPoint(config: OpenAiRuntimeConfig)
  extends ExtensionPoint[GenerateService]:
  override def supports(contract: ServiceContract[GenerateService], variation: VariationSelection)(using ExecutionContext): Boolean =
    contract.name == "generate-service" &&
      variation.provider.contains("openai") &&
      variation.engine.contains("gpt")

  override def provide(contract: ServiceContract[GenerateService], variation: VariationSelection)(using ExecutionContext): Consequence[GenerateService] =
    Consequence.success(new OpenAiGenerateService(config, summon[ExecutionContext]))

final class OpenAiChatExtensionPoint(config: OpenAiRuntimeConfig)
  extends ExtensionPoint[ChatService]:
  override def supports(contract: ServiceContract[ChatService], variation: VariationSelection)(using ExecutionContext): Boolean =
    contract.name == "chat-service" &&
      variation.provider.contains("openai") &&
      variation.engine.contains("gpt")

  override def provide(contract: ServiceContract[ChatService], variation: VariationSelection)(using ExecutionContext): Consequence[ChatService] =
    Consequence.success(new OpenAiChatService(config, summon[ExecutionContext]))

/** A host-assembled adapter. No default instance or entitlement is provided. */
/** Canonical text-only request used for reservation binding and dispatch. */
private[ai] object OpenAiBoundedRequest {
  def supportsCountedReview(model: String): Boolean = model == "gpt-6-astra"

  def usesResponses(request: AiTaskRequest, model: String): Boolean =
    supportsCountedReview(model) && (request.kind == "review" || request.kind == "independent-review" ||
      request.input._work_routing.exists(plan => request.kind == "strategic-design" ||
        plan.classification.executionClass.id == "deep-thinking"))

  def usesPrepaidResponses(request: AiTaskRequest, model: String): Boolean =
    model == "gpt-6-astra" && request.input._work_routing.map(_.classification.executionClass.id)
      .getOrElse(request.reasoning) == "deep-thinking"

  private def _user_message(request: AiTaskRequest): Json = {
    val prompt = s"${request.input.content}\n\nReturn only JSON matching this schema:\n${request.outputSchema}"
    Json.obj("role" -> Json.fromString("user"), "content" -> Json.fromString(prompt))
  }

  private def _diagnostic_format(request: AiTaskRequest): Option[Json] =
    request.input._diagnostic_target.flatMap(_ => io.circe.parser.parse(request.outputSchema).toOption).map { schema =>
      if (_supports_strict_schema(schema)) {
        val config = Json.obj("name" -> Json.fromString("workflow_diagnostic"), "strict" -> Json.True, "schema" -> schema)
        Json.obj("type" -> Json.fromString("json_schema"), "json_schema" -> config)
      } else Json.obj("type" -> Json.fromString("json_object"))
    }

  private def _supports_strict_schema(schema: Json): Boolean = {
    def _children_(value: Json): Vector[Json] = {
      val cursor = value.hcursor
      cursor.get[io.circe.JsonObject]("properties").toOption.toVector.flatMap(_.values) ++
        cursor.get[Json]("items").toOption ++ cursor.get[Vector[Json]]("anyOf").toOption.toVector.flatten
    }
    def _nodes_(value: Json): Vector[Json] = Vector(value) ++ _children_(value).flatMap(_nodes_)
    val nodes = _nodes_(schema)
    val enums = nodes.flatMap(_.hcursor.downField("enum").focus)
    schema.noSpaces.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 120000 &&
      nodes.map(_.hcursor.get[io.circe.JsonObject]("properties").toOption.fold(0)(_.size)).sum <= 5000 &&
      enums.flatMap(_.asArray.toVector).map(_.size).sum <= 1000 &&
      enums.forall(value => value.asArray.exists(choices => choices.size <= 250 ||
        value.noSpaces.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 15000)) &&
      _supports_strict_objects(schema, 1)
  }

  private def _supports_strict_objects(schema: Json, depth: Int): Boolean = {
    val cursor = schema.hcursor
    depth <= 10 && (cursor.get[String]("type").toOption match {
      case Some("object") =>
        val properties = cursor.get[io.circe.JsonObject]("properties").toOption.getOrElse(io.circe.JsonObject.empty)
        cursor.get[Boolean]("additionalProperties").contains(false) &&
          cursor.get[Vector[String]]("required").exists(_.toSet == properties.keys.toSet) &&
          properties.values.forall(value => _supports_strict_objects(value, depth + 1))
      case Some("array") => cursor.get[Json]("items").exists(value => _supports_strict_objects(value, depth + 1))
      case Some(_) => true
      case None => cursor.get[Vector[Json]]("anyOf").exists(_.forall(value => _supports_strict_objects(value, depth + 1)))
    })
  }

  def body(request: AiTaskRequest, model: String, maxOutputTokens: Int): Json = {
    val body = Json.obj(
      "model" -> Json.fromString(model),
      "messages" -> Json.arr(_user_message(request)),
      "stream" -> Json.False,
      "service_tier" -> Json.fromString("default"),
      "max_completion_tokens" -> Json.fromInt(maxOutputTokens)
    )
    _diagnostic_format(request).fold(body)(format => body.mapObject(_.add("response_format", format)))
  }

  def responsesInput(request: AiTaskRequest, model: String, reasoningEffort: Option[String] = None): Json = {
    val input = Json.obj(
      "model" -> Json.fromString(model),
      "input" -> Json.arr(_user_message(request)),
      "truncation" -> Json.fromString("disabled")
    )
    val formatted = _diagnostic_format(request).fold(input) { format =>
      val responseformat = format.hcursor.get[Json]("json_schema").toOption
        .fold(format)(_.mapObject(_.add("type", Json.fromString("json_schema"))))
      input.mapObject(_.add("text", Json.obj("format" -> responseformat)))
    }
    reasoningEffort.orElse(request.input._work_routing.flatMap(_.dailyEffort(model))).fold(formatted)(effort =>
      formatted.mapObject(_.add("reasoning", Json.obj("effort" -> Json.fromString(effort)))))
  }

  def responsesBody(input: Json, maxOutputTokens: Int): Json = input.mapObject(_
    .add("max_output_tokens", Json.fromInt(maxOutputTokens))
    .add("store", Json.False)
    .add("stream", Json.False)
    .add("service_tier", Json.fromString("default")))
}

final class OpenAiBoundedTaskInvoker(
  authority: AiTaskAllowanceAuthority,
  transport: AiTaskManagedPost,
  maxResponseBytes: Int,
  taskDeadline: Option[AiTaskDeadline] = None,
  clock: java.time.Clock = RuntimeConfig.DEFAULT_EXECUTION_CLOCK.clock
) extends org.simplemodeling.textus.ai.runtime.AiTaskInvoker {
  import org.simplemodeling.textus.ai.runtime.*

  def this(authority: AiTaskAllowanceAuthority, transport: AiTaskManagedPost,
      maxResponseBytes: Int, taskDeadline: Option[AiTaskDeadline]) =
    this(authority, transport, maxResponseBytes, taskDeadline, RuntimeConfig.DEFAULT_EXECUTION_CLOCK.clock)

  private var used = false
  private val unknown = AiTaskReceipt(None, None, None, None, AiTaskUsage.Unknown)

  private[ai] def admitsPrepaid(request: AiTaskRequest, candidate: AiTaskCandidate): Boolean = authority match {
    case prepaid: OpenAiPrepaidCredit => prepaid.assess(request).contains(candidate)
    case _ => false
  }

  private final case class DispatchBounds(output: Int, basis: Option[String], until: Option[java.time.Instant],
      continueAfterNonDispatch: Option[() => Boolean] = None)

  private def _reservation_bounds(request: AiTaskRequest, candidate: AiTaskCandidate,
      grant: AiTaskAllowance): Either[String, DispatchBounds] =
    Either.cond(grant.request == request && grant.candidate == candidate && grant.maxOutputTokens > 0 &&
      grant.maxCostMicrounits >= 0 && grant.maxCostMicrounits <= request.budgetMicrounits,
      DispatchBounds(grant.maxOutputTokens, grant.reservationBasis, grant.validUntil),
      "Allowance reservation does not match request")

  private def capability(request: AiTaskRequest, candidate: AiTaskCandidate): AiTaskInvocationCapability =
    AiTaskInvocationCapability(request, candidate, 1000000, request.maxOutputCharacters,
      request.budgetMicrounits, request.maxLatencyMillis, true, true, true)

  private def initialPreflight(request: AiTaskRequest, candidate: AiTaskCandidate): Either[String, AiTaskInvocationCapability] = {
    val qualified = try transport != null && transport.isQualified catch { case scala.util.control.NonFatal(_) => false }
    if (authority == null || !qualified || maxResponseBytes <= 0 || candidate.provider != "openai" ||
        candidate.verifiedForRequest != request || request.requiredTools.nonEmpty || request.maxLatencyMillis > AiTaskDeadline.maxMillis ||
        taskDeadline.exists(_.remainingMillis <= 0) ||
        io.circe.parser.parse(request.outputSchema).toOption.flatMap(_.asObject).isEmpty)
      Left("Bounded OpenAI composition or request is unavailable")
    else Right(capability(request, candidate))
  }

  def preflight(request: AiTaskRequest, candidate: AiTaskCandidate): Either[String, AiTaskInvocationCapability] =
    if (synchronized { used }) Right(capability(request, candidate))
    else initialPreflight(request, candidate) match {
      case left @ Left(_) => if (synchronized { used }) Right(capability(request, candidate)) else left
      case right => right
    }

  def invoke(request: AiTaskRequest, candidate: AiTaskCandidate): AiTaskDispatch = {
    val deadline = taskDeadline.getOrElse(AiTaskDeadline.after(System.nanoTime(), request.maxLatencyMillis))
    if (request.requiresVerifiedDaily) deadline.requireDailyReservation()
    AiTaskDeadline.await(deadline)(invokeBounded(request, candidate, deadline)) match {
      case Right(result) => result
      case Left(Some(receipt)) => AiTaskDispatch.Uncertain("Deadline expired after possible dispatch", receipt)
      case Left(None) => AiTaskDispatch.Declined("Deadline expired before dispatch", unknown)
    }
  }

  override private[ai] def dispatchAfterPreflight(request: AiTaskRequest, candidate: AiTaskCandidate,
      deadline: AiTaskDeadline): AiTaskDispatch = invokeBounded(request, candidate, deadline)

  private def invokeBounded(request: AiTaskRequest, candidate: AiTaskCandidate, deadline: AiTaskDeadline): AiTaskDispatch = {
    val first = synchronized { if (used) false else { used = true; true } }
    if (!first) return AiTaskDispatch.Uncertain("Invoker already consumed; earlier dispatch may have occurred", unknown)
    if (!request.input._work_routing.forall { plan =>
        if (request.requiresVerifiedDaily) deadline.verifiedGroup.exists(plan.allowsDaily(candidate.model, _))
        else plan.allowsOpenAi(request.allowanceMode, candidate.model)
      }) return AiTaskDispatch.Declined("work-routing-model-ineligible", unknown)
    if (request.requiresVerifiedDaily &&
        ((request._work_kind.contains(WorkKind.StrategicDesign) && request.requestedModel.isEmpty && request.input._work_routing.isEmpty) ||
          request.requestedModel.exists(_ != candidate.model) || !deadline.hasVerifiedGroup || !(authority match {
            case ledger: OpenAiLedgerBackedAllowance => ledger.hasVerifiedDailyRoute
            case _ => false
          })))
      return AiTaskDispatch.Declined("Verified daily reservation route unavailable", unknown)
    if (initialPreflight(request, candidate).isLeft)
      return AiTaskDispatch.Declined("Bounded OpenAI preflight failed", unknown)
    if (deadline.remainingMillis <= 0) return AiTaskDispatch.Declined("Deadline expired before reservation", unknown)
    val prepaid = authority match {
      case value: OpenAiPrepaidCredit if admitsPrepaid(request, candidate) => Some(value -> value.utcDay)
      case _ => None
    }
    def _decline_(reason: String, receipt: AiTaskReceipt = unknown): AiTaskDispatch =
      deadline.inputCountObservation match {
        case Some(AiInputCountObservation.Failed(id)) =>
          AiTaskDispatch.Failed(reason, receipt.copy(actualProvider = Some("openai"), providerRequestId = id))
        case Some(AiInputCountObservation.Uncertain) =>
          AiTaskDispatch.Uncertain("OpenAI input counting send is unconfirmed", receipt)
        case _ => AiTaskDispatch.Declined(reason, receipt)
      }
    val admission = try authority match {
      case _: OpenAiPrepaidCredit =>
        prepaid.toRight("Provider prepaid credit is not authorized for this request").flatMap { (policy, day) =>
          policy.checkC(day) match {
            case org.goldenport.Consequence.Success(false) =>
              Right((DispatchBounds(policy.outputLimit(request), Some(OpenAiPrepaidCredit.basis), None), None, None, false, None))
            case org.goldenport.Consequence.Success(true) => Left(OpenAiPrepaidCredit.deferred)
            case org.goldenport.Consequence.Failure(_) => Left("Provider prepaid credit observation is unavailable")
          }
        }
      case ledger: OpenAiLedgerBackedAllowance =>
        ledger.reserveInvocation(request, candidate, deadline.endNanos, deadline.observeInputCount, deadline.workOrderRouting)
          .flatMap { value =>
            _reservation_bounds(request, candidate, value.allowance).map { bounds =>
              (bounds.copy(continueAfterNonDispatch = value.continueAfterNonDispatch), value.settle,
                value.exactbody, value.requireSettlement, value.reservedTokens)
            }
          }
      case _ => authority.reserve(request, candidate, deadline.endNanos).map(x => (x, None, None, false, None))
        .flatMap { (grant, settle, body, required, reserved) =>
          _reservation_bounds(request, candidate, grant).map((_, settle, body, required, reserved))
        }
    } catch {
      case scala.util.control.NonFatal(_) => Left("Allowance reservation failed")
    }
    val (bounds, settlement, exactbody, requiresettlement, reservedtokens) = admission match {
      case Left(reason) => return _decline_(reason)
      case Right(value) => value
    }
    if (request.allowanceMode == AiTaskAllowanceMode.VerifiedComplimentaryMonthly &&
        (!authority.isInstanceOf[OpenAiLedgerBackedAllowance] ||
          !bounds.basis.contains("verified-promotional-credit-reservation")))
      return _decline_("Verified complimentary monthly reservation unavailable")
    if (request.requiresVerifiedDaily) {
      if (!bounds.basis.contains("verified-daily-reservation"))
        return _decline_("Verified daily reservation unavailable")
      deadline.recordDailyReservation()
    }
    if (deadline.remainingMillis <= 0) return _decline_("Deadline expired before dispatch")
    val prepaidresponses = prepaid.nonEmpty && OpenAiBoundedRequest.usesPrepaidResponses(request, candidate.model)
    val responses = exactbody.nonEmpty || prepaidresponses
    val prepaideffort = prepaid.flatMap(_._1.reasoningEffort)
    val body = if (prepaidresponses) OpenAiBoundedRequest.responsesBody(
      OpenAiBoundedRequest.responsesInput(request, candidate.model, prepaideffort), bounds.output)
    else {
      val basebody = exactbody.getOrElse(OpenAiBoundedRequest.body(request, candidate.model, bounds.output))
      prepaideffort.fold(basebody)(effort => basebody.mapObject(_.add("reasoning_effort", Json.fromString(effort))))
    }
    val remaining = bounds.until.fold(deadline.remainingMillis) { until =>
      math.min(deadline.remainingMillis, java.time.Duration.between(clock.instant(), until).toMillis)
    }
    if (remaining <= 0) return _decline_("Deadline expired before dispatch")
    if (!deadline.beginDispatch(unknown.copy(reservationBasis = bounds.basis)))
      return _decline_("Deadline expired before dispatch", unknown.copy(reservationBasis = bounds.basis))
    val senteffort = body.hcursor.get[String]("reasoning_effort").toOption
      .orElse(body.hcursor.downField("reasoning").get[String]("effort").toOption)
    if (request.input._work_routing.nonEmpty)
      deadline.observeDispatchSelection(AiProviderDispatchObservation(candidate.model, senteffort.orElse(Some("provider-default")), reservedtokens))
    val response = try transport.postObserved(body, remaining, maxResponseBytes) catch {
      case scala.util.control.NonFatal(_) => AiTaskManagedPostResult.PossiblyDispatched
    }
    def expired: Boolean = deadline.remainingMillis <= 0 || bounds.until.exists(until => !clock.instant().isBefore(until))
    response match {
      case AiTaskManagedPostResult.NotDispatched =>
        if (bounds.continueAfterNonDispatch.forall(_())) deadline.confirmNonDispatch()
        _decline_("Managed HTTP admission declined", unknown.copy(reservationBasis = bounds.basis))
      case AiTaskManagedPostResult.TimedOut =>
        AiTaskDispatch.Uncertain("provider-http-timeout", unknown.copy(reservationBasis = bounds.basis))
      case AiTaskManagedPostResult.PossiblyDispatched => AiTaskDispatch.Uncertain("Transport did not produce a conclusive response", unknown.copy(reservationBasis = bounds.basis))
      case AiTaskManagedPostResult.Response(status, requestId, raw) =>
        val dailyprogram = requiresettlement && !responses && request.kind == "program-repair" &&
          bounds.basis.contains("verified-daily-reservation")
        val httpid = if (dailyprogram) requestId.filter(_.matches("req_[A-Za-z0-9_-]{1,128}")) else requestId
        deadline.observeReceipt(AiTaskReceipt(Some("openai"), None, httpid, None, AiTaskUsage.Unknown, bounds.basis))
        val decoded = io.circe.parser.parse(raw).toOption
        val mustsettle = exactbody.nonEmpty || requiresettlement
        val strictusage = responses || mustsettle
        val model = decoded.flatMap(_.hcursor.get[String]("model").toOption)
        val bodyid = decoded.flatMap(_.hcursor.get[String]("id").toOption)
        val responseid = if (dailyprogram) bodyid.filter(_.matches("chatcmpl-[A-Za-z0-9_-]{1,128}")) else bodyid
        val trace = if (dailyprogram && httpid.isEmpty) responseid else None
        val success = status / 100 == 2 && model.contains(candidate.model)
        val measured = if (success && (!responses || decoded.exists(_terminal_response))) {
          for {
            json <- decoded
            input <- _usage_tokens(json, if (responses) "input_tokens" else "prompt_tokens", strictusage)
            output <- _usage_tokens(json, if (responses) "output_tokens" else "completion_tokens", strictusage)
            total <- _usage_tokens(json, "total_tokens", strictusage)
            sum <- scala.util.Try(Math.addExact(input, output)).toOption
            if input >= 0 && output >= 0 && total == sum
          } yield (input, output, total)
        } else None
        val observation = for {
          (input, output, total) <- measured
          id <- responseid
          apply <- settlement
        } yield (apply, input, output, total, id)
        val total = if (dailyprogram) measured.map(_._3)
          else if (mustsettle) observation.map(_._4)
          else if (responses) measured.map(_._3)
          else decoded.flatMap(_usage_tokens(_, "total_tokens", false)).filter(_ >= 0)
        val usage = if (dailyprogram) AiTaskUsage.DailyReservation(total, settled = false)
          else total.map(AiTaskUsage.Measured(_, None)).getOrElse(AiTaskUsage.Unknown)
        val observed = AiTaskReceipt(Some("openai"), model, httpid, trace, usage, bounds.basis)
        val settled = observation match {
          case Some((apply, input, output, _, id)) =>
            // Freeze this exact observation against a concurrent timeout before ledger I/O.
            val admitted = deadline.synchronized {
              if (expired) false
              else {
                deadline.observeReceipt(observed)
                deadline.close().exists(_ eq observed)
              }
            }
            // A late response may settle the original reservation for accounting only.
            (admitted || deadline.permitsPhaseLateAccounting) && apply(input, output, id).isRight
          case None =>
            deadline.observeReceipt(observed)
            false
        }
        val receipt = if (dailyprogram && settled)
          observed.copy(usage = AiTaskUsage.DailyReservation(total, settled = true))
        else observed
        val unsettled = "OpenAI usage settlement could not be verified"
        if (status == 429 && prepaid.nonEmpty && decoded.exists(
            _.hcursor.downField("error").get[String]("code").contains(OpenAiPrepaidCredit.exhausted))) {
          val (policy, _) = prepaid.get
          // The provider observation may arrive after a UTC day boundary. Retain
          // the day on which exhaustion was observed, not the dispatch day.
          val reason = policy.recordExhaustionC(policy.utcDay) match {
            case org.goldenport.Consequence.Success(_) => OpenAiPrepaidCredit.exhausted
            case org.goldenport.Consequence.Failure(_) => OpenAiPrepaidCredit.exhausted + ": local observation unavailable"
          }
          AiTaskDispatch.Failed(reason, receipt)
        } else if (requiresettlement && !settled && bounds.basis.contains("verified-promotional-credit-reservation"))
          AiTaskDispatch.Uncertain(unsettled, receipt)
        else if (status / 100 != 2) AiTaskDispatch.Failed(s"Provider returned HTTP $status", receipt)
        else if (responses && mustsettle && !settled)
          AiTaskDispatch.Uncertain("Responses usage settlement could not be verified", receipt)
        else if (responses && measured.isEmpty)
          AiTaskDispatch.Uncertain("Responses terminal usage could not be verified", receipt)
        else if (requiresettlement && !settled && !dailyprogram)
          AiTaskDispatch.Uncertain(unsettled, receipt)
        else if (dailyprogram && (!success || (httpid.isEmpty && trace.isEmpty)))
          AiTaskDispatch.Uncertain("Program repair response identity or model could not be verified", receipt)
        else if (!receipt.actualModel.contains(candidate.model))
          AiTaskDispatch.Failed("Provider response model missing or differs from the exact requested model", receipt)
        else {
          val content = if (responses) decoded.flatMap(_responses_text).toRight("Provider did not complete the structured output")
            else _chat_text(decoded)
          val projected = for {
            text <- content
            _ <- Either.cond(text.length <= request.maxOutputCharacters, (), "Missing or oversized output")
            json <- io.circe.parser.parse(text).left.map(_ => "Invalid output JSON")
            schema <- io.circe.parser.parse(request.outputSchema).left.map(_ => "Invalid schema")
            record <- if (request.input._diagnostic_target.nonEmpty)
              TextusAiRecordProjection.projectDiagnostic(json, schema, senteffort)
              else TextusAiRecordProjection.project(json, schema)
          } yield record
          projected match {
            case Right(record) if !expired => AiTaskDispatch.Completed(record, receipt)
            case Right(_) =>
              deadline.recordLateOutput(true)
              AiTaskDispatch.Uncertain("Deadline expired during projection", receipt)
            case Left(reason) =>
              deadline.recordLateOutput(false)
              AiTaskDispatch.Failed(reason, receipt)
          }
        }
    }
  }

  private def _usage_tokens(json: Json, field: String, strict: Boolean): Option[Long] = {
    val usage = json.hcursor.downField("usage")
    if (strict) usage.downField(field).focus.flatMap(_.asNumber).flatMap(_.toLong)
    else usage.get[Long](field).toOption
  }

  private def _chat_text(decoded: Option[Json]): Either[String, String] = for {
    finished <- decoded.flatMap(_.hcursor.downField("choices").downN(0).success)
      .filter(_.get[String]("finish_reason").toOption.contains("stop"))
      .toRight("Provider did not complete the structured output")
    text <- finished.downField("message").get[String]("content").toOption.toRight("Missing or oversized output")
  } yield text

  private def _terminal_response(json: Json): Boolean = {
    val cursor = json.hcursor
    cursor.get[String]("object").toOption.contains("response") && cursor.get[String]("status").toOption.exists {
      case "completed" | "incomplete" | "failed" | "cancelled" => true
      case _ => false
    }
  }

  private def _responses_text(json: Json): Option[String] = for {
    _ <- Option.when(json.hcursor.get[String]("status").toOption.contains("completed"))(())
    output <- json.hcursor.downField("output").focus.flatMap(_.asArray)
    Vector(message) <- Some(output.filterNot(_.hcursor.get[String]("type").toOption.contains("reasoning")))
    cursor = message.hcursor
    if cursor.get[String]("type").toOption.contains("message") && cursor.get[String]("role").toOption.contains("assistant") &&
      cursor.get[String]("status").toOption.contains("completed")
    content <- cursor.downField("content").focus.flatMap(_.asArray)
    Vector(item) <- Some(content)
    if item.hcursor.get[String]("type").toOption.contains("output_text")
    text <- item.hcursor.get[String]("text").toOption
  } yield text
}

/** The host must qualify that this context uses CNCF's bounded managed HTTP
 * driver and grants the destination. Constructing this wrapper is not itself
 * evidence of entitlement. A fresh CNCF UoW context binds the interpreter to
 * the driver being inspected; the destination still requires HTTP admission.
 */
final class OpenAiManagedTaskPost private (config: OpenAiRuntimeConfig, context: ExecutionContext, path: String)
    extends org.simplemodeling.textus.ai.runtime.AiTaskManagedPost {
  def this(config: OpenAiRuntimeConfig, context: ExecutionContext) = this(config, context, "/v1/chat/completions")

  private val managed = new AiTaskManagedHttpPost(config.endpoint, path,
    Vector("Authorization" -> s"Bearer ${config.apiKey}") ++
      config.organization.toVector.map("OpenAI-Organization" -> _) ++
      config.project.toVector.map("OpenAI-Project" -> _), context)

  override def isQualified: Boolean = managed.isQualified

  override def post(body: Json, timeoutMillis: Long, maxResponseBytes: Int): Either[String, (Int, Option[String], String)] =
    managed.post(body, math.min(timeoutMillis, math.min(config.timeoutSeconds, 86400L) * 1000L), maxResponseBytes)

  override def postObserved(body: Json, timeoutMillis: Long, maxResponseBytes: Int): AiTaskManagedPostResult =
    managed.postObserved(body, math.min(timeoutMillis, math.min(config.timeoutSeconds, 86400L) * 1000L), maxResponseBytes)
}

object OpenAiManagedTaskPost {
  private[openai] def responses(config: OpenAiRuntimeConfig, context: ExecutionContext): OpenAiManagedTaskPost =
    new OpenAiManagedTaskPost(config, context, "/v1/responses")

  private[openai] def responsesCounter(config: OpenAiRuntimeConfig, context: ExecutionContext): OpenAiManagedTaskPost =
    new OpenAiManagedTaskPost(config, context, "/v1/responses/input_tokens")
}
