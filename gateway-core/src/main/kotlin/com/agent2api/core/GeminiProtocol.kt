package com.agent2api.core

import com.agent2api.provider.ProviderResponse
import com.agent2api.provider.ProviderUsage
import com.agent2api.provider.ToolCall
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Google Gemini 原生入站（`/v1beta` 系列路由）的协议转换。
 *
 * 与桌面版 `core/protocol/gemini` 子模块对齐的**子集**：文本、思考内容、`inlineData` 图片、
 * `functionCall`/`functionResponse` 工具往返、`systemInstruction`、`tools.functionDeclarations`、
 * `toolConfig` 与常用 `generationConfig`。暂不支持的：`fileData` 远程文件下载、Google 服务端原生工具
 * （`googleSearch` 等）、思考签名透传。流式入口 `streamGenerateContent` 的帧编码见
 * [GeminiStreamEncoder]。
 */
object GeminiProtocol {

    /** HTTP 状态码 → Google RPC 状态字符串。 */
    fun errorStatus(status: Int): String = when (status) {
        400, 413 -> "INVALID_ARGUMENT"
        401 -> "UNAUTHENTICATED"
        403 -> "PERMISSION_DENIED"
        404 -> "NOT_FOUND"
        429 -> "RESOURCE_EXHAUSTED"
        500 -> "INTERNAL"
        502, 503 -> "UNAVAILABLE"
        504 -> "DEADLINE_EXCEEDED"
        in 400..499 -> "INVALID_ARGUMENT"
        else -> "INTERNAL"
    }

    /** `{ "error": { "code", "message", "status" } }`。 */
    fun errorBody(status: Int, message: String): JsonObject = buildJsonObject {
        put("error", buildJsonObject {
            put("code", JsonPrimitive(status))
            put("message", JsonPrimitive(message))
            put("status", JsonPrimitive(errorStatus(status)))
        })
    }

    fun stripModelsPrefix(raw: String): String = raw.trim().removePrefix("models/")

    /** `GET /v1beta/models` 里单个模型的视图。 */
    fun modelView(item: JsonObject): JsonObject {
        val id = item.string("id").orEmpty()
        val display = item.string("name")?.takeIf { it.isNotBlank() } ?: id
        val input = item.int("maxInputTokens")?.takeIf { it > 0 } ?: 1_048_576
        val output = item.int("maxOutputTokens")?.takeIf { it > 0 } ?: 65_536
        return buildJsonObject {
            put("name", JsonPrimitive("models/$id"))
            put("baseModelId", JsonPrimitive(id))
            put("version", JsonPrimitive("001"))
            put("displayName", JsonPrimitive(display))
            put("description", JsonPrimitive(""))
            put("inputTokenLimit", JsonPrimitive(input))
            put("outputTokenLimit", JsonPrimitive(output))
            put("supportedGenerationMethods", buildJsonArray {
                add(JsonPrimitive("generateContent"))
                add(JsonPrimitive("streamGenerateContent"))
                add(JsonPrimitive("countTokens"))
            })
        }
    }

    /**
     * Gemini `generateContent` 请求体 → 内部 Chat 口径。
     *
     * @throws IllegalArgumentException 请求体不合法（调用方转 400）
     */
    fun chatFromGemini(body: JsonObject, model: String): JsonObject {
        val messages = mutableListOf<JsonObject>()

        (body["systemInstruction"] ?: body["system_instruction"])?.let { system ->
            val text = systemText(system)
            if (text.isNotBlank()) messages += obj("role" to JsonPrimitive("system"), "content" to JsonPrimitive(text))
        }

        val contents = body["contents"] as? JsonArray ?: throw IllegalArgumentException("缺少 contents 数组")
        var nextCallSeq = 1
        val pending = ArrayDeque<Pair<String, String>>()
        contents.forEach { convertContent(it, messages, pending) { nextCallSeq++ } }
        // 与源项目 api/gemini.rs 一致：翻译后没有任何对话消息（只有 system 也算空对话）时按
        // INVALID_ARGUMENT 拒绝，避免把空对话发给上游后得到一个无法解释的 500。
        if (messages.none { it.string("role") != "system" }) throw IllegalArgumentException("contents 必须包含至少一条消息")

        return buildJsonObject {
            put("model", JsonPrimitive(if (model.isEmpty()) body.string("model").orEmpty() else model))
            put("messages", JsonArray(messages))
            put("stream", JsonPrimitive(false))

            (body["tools"] as? JsonArray)?.let { tools ->
                val converted = convertTools(tools)
                if (converted.isNotEmpty()) put("tools", JsonArray(converted))
            }
            (body["toolConfig"] ?: body["tool_config"])?.let { config ->
                convertToolChoice(config)?.let { put("tool_choice", it) }
            }
            (body["generationConfig"] ?: body["generation_config"])?.let { applyGenerationConfig(it, this) }
        }
    }

    /** 非流式 Chat 结果 → Gemini `GenerateContentResponse`。 */
    fun fromResponse(response: ProviderResponse, model: String, responseId: String): JsonObject {
        val parts = buildJsonArray {
            var added = false
            response.reasoning?.takeIf { it.isNotEmpty() }?.let {
                add(obj("text" to JsonPrimitive(it), "thought" to JsonPrimitive(true)))
                added = true
            }
            response.content?.takeIf { it.isNotEmpty() }?.let {
                add(obj("text" to JsonPrimitive(it)))
                added = true
            }
            response.toolCalls.forEach { call ->
                val functionCall = buildJsonObject {
                    put("name", JsonPrimitive(call.name))
                    put("args", parseArgs(call.arguments))
                    if (call.id.isNotEmpty()) put("id", JsonPrimitive(call.id))
                }
                add(obj("functionCall" to functionCall))
                added = true
            }
            if (!added) add(obj("text" to JsonPrimitive("")))
        }

        return buildJsonObject {
            put("candidates", buildJsonArray {
                add(buildJsonObject {
                    put("content", buildJsonObject {
                        put("role", JsonPrimitive("model"))
                        put("parts", parts)
                    })
                    put("finishReason", JsonPrimitive(finishReason(response.finishReason)))
                    put("index", JsonPrimitive(0))
                })
            })
            put("usageMetadata", usageMetadata(response.usage))
            put("modelVersion", JsonPrimitive(model))
            put("responseId", JsonPrimitive(responseId))
        }
    }

    // ---- 内部：入站 ----

    private fun systemText(system: JsonElement): String {
        if (system is JsonPrimitive) return system.content
        val parts = (system as? JsonObject)?.get("parts") as? JsonArray
            ?: return (system as? JsonObject)?.string("text").orEmpty()
        return parts.mapNotNull { (it as? JsonObject)?.string("text") }
            .filter { it.isNotEmpty() }
            .joinToString("\n\n")
    }

    private fun convertContent(
        content: JsonElement,
        messages: MutableList<JsonObject>,
        pending: ArrayDeque<Pair<String, String>>,
        nextSeq: () -> Int,
    ) {
        val container = content as? JsonObject ?: return
        val chatRole = when (container.string("role")?.trim()?.lowercase()) {
            "model", "assistant" -> "assistant"
            "system" -> "system"
            "developer" -> "developer"
            else -> "user"
        }
        val parts = container["parts"] as? JsonArray
        if (parts == null) {
            val text = container.string("text")
            if (!text.isNullOrEmpty()) messages += obj("role" to JsonPrimitive(chatRole), "content" to JsonPrimitive(text))
            return
        }

        val functionCalls = mutableListOf<JsonObject>()
        val functionResponses = mutableListOf<JsonObject>()
        val reasoning = mutableListOf<String>()
        val normalParts = mutableListOf<JsonObject>()
        var sawToolResponse = false

        parts.forEach { element ->
            val part = element as? JsonObject
            if (part == null) {
                (element as? JsonPrimitive)?.content?.takeIf { it.isNotEmpty() }?.let {
                    normalParts += obj("type" to JsonPrimitive("text"), "text" to JsonPrimitive(it))
                }
                return@forEach
            }
            val call = part.obj("functionCall", "function_call")
            if (call != null) {
                val name = call.string("name").orEmpty()
                val explicitId = call.string("id").orEmpty().trim()
                val id = if (explicitId.isEmpty()) "call_gemini_${nextSeq()}" else explicitId
                pending.addLast(name to id)
                val args = when (val raw = call["args"]) {
                    null, JsonNull -> "{}"
                    is JsonPrimitive -> raw.content
                    else -> raw.toString()
                }
                functionCalls += obj(
                    "id" to JsonPrimitive(id),
                    "type" to JsonPrimitive("function"),
                    "function" to obj("name" to JsonPrimitive(name), "arguments" to JsonPrimitive(args)),
                )
                return@forEach
            }
            val response = part.obj("functionResponse", "function_response")
            if (response != null) {
                sawToolResponse = true
                functionResponses += response
                return@forEach
            }
            val text = part.string("text")
            if (text != null) {
                if (part.boolean("thought") == true) {
                    if (text.isNotEmpty()) reasoning += text
                } else if (text.isNotEmpty()) {
                    normalParts += obj("type" to JsonPrimitive("text"), "text" to JsonPrimitive(text))
                }
                return@forEach
            }
            val inline = part.obj("inlineData", "inline_data")
            if (inline != null) {
                val mime = inline.string("mimeType") ?: inline.string("mime_type").orEmpty()
                val data = inline.string("data").orEmpty()
                if (data.isNotEmpty()) {
                    val uri = "data:${mime.ifEmpty { "application/octet-stream" }};base64,$data"
                    if (mime.lowercase().startsWith("image/")) {
                        normalParts += obj("type" to JsonPrimitive("image_url"), "image_url" to obj("url" to JsonPrimitive(uri)))
                    } else {
                        normalParts += obj(
                            "type" to JsonPrimitive("file"),
                            "file" to obj("file_data" to JsonPrimitive(uri), "mime_type" to JsonPrimitive(mime)),
                        )
                    }
                }
                return@forEach
            }
            val fileData = part.obj("fileData", "file_data")
            if (fileData != null) {
                val uri = fileData.string("fileUri") ?: fileData.string("file_uri").orEmpty()
                if (uri.isNotEmpty()) {
                    val mime = fileData.string("mimeType") ?: fileData.string("mime_type").orEmpty()
                    if (mime.isEmpty() || mime.lowercase().startsWith("image/")) {
                        normalParts += obj("type" to JsonPrimitive("image_url"), "image_url" to obj("url" to JsonPrimitive(uri)))
                    } else {
                        normalParts += obj("type" to JsonPrimitive("text"), "text" to JsonPrimitive("[file: $uri]"))
                    }
                }
            }
        }

        // 工具结果独立成 role:"tool"，即便客户端错标为 role:"model" 也按工具返回处理，且排在本回合正文前。
        functionResponses.forEach { response ->
            val name = response.string("name").orEmpty()
            val callId = matchToolResponseId(response, name, pending, nextSeq)
            var text = when (val raw = response["response"]) {
                null, JsonNull -> ""
                is JsonPrimitive -> raw.content
                else -> raw.toString()
            }
            (response["parts"] as? JsonArray)?.forEach { sub ->
                val subObj = sub as? JsonObject ?: return@forEach
                val subText = subObj.string("text")
                if (!subText.isNullOrEmpty()) {
                    if (text.isNotEmpty()) text += "\n"
                    text += subText
                }
            }
            val entry = buildJsonObject {
                put("role", JsonPrimitive("tool"))
                put("tool_call_id", JsonPrimitive(callId))
                if (name.isNotEmpty()) put("name", JsonPrimitive(name))
                put("content", JsonPrimitive(text))
            }
            messages += entry
        }

        val reasoningText = reasoning.joinToString("\n")
        if (functionCalls.isNotEmpty()) {
            val textOnly = collapseTextOnly(normalParts)
            messages += buildJsonObject {
                put("role", JsonPrimitive("assistant"))
                put("content", if (textOnly.isEmpty()) JsonNull else JsonPrimitive(textOnly))
                if (reasoningText.isNotEmpty()) put("reasoning_content", JsonPrimitive(reasoningText))
                put("tool_calls", JsonArray(functionCalls))
            }
        } else if (normalParts.isNotEmpty() || reasoningText.isNotEmpty()) {
            val role = if (sawToolResponse && chatRole == "assistant") "user" else chatRole
            messages += buildJsonObject {
                put("role", JsonPrimitive(role))
                put("content", collapseParts(normalParts))
                if (role == "assistant" && reasoningText.isNotEmpty()) put("reasoning_content", JsonPrimitive(reasoningText))
            }
        }
    }

    private fun matchToolResponseId(
        response: JsonObject,
        name: String,
        pending: ArrayDeque<Pair<String, String>>,
        nextSeq: () -> Int,
    ): String {
        val explicit = response.string("id").orEmpty().trim()
        if (explicit.isNotEmpty()) {
            pending.removeAll { it.second == explicit }
            return explicit
        }
        if (name.isNotEmpty()) {
            val index = pending.indexOfFirst { it.first == name }
            if (index >= 0) return pending.removeAt(index).second
        }
        pending.removeFirstOrNull()?.let { return it.second }
        return "call_gemini_${nextSeq()}"
    }

    private fun collapseTextOnly(parts: List<JsonObject>): String = parts
        .mapNotNull { part ->
            if (part.string("type") == "text") part.string("text") else null
        }
        .joinToString("")

    private fun collapseParts(parts: List<JsonObject>): JsonElement {
        if (parts.all { it.string("type") == "text" }) return JsonPrimitive(collapseTextOnly(parts))
        return JsonArray(parts)
    }

    private fun convertTools(tools: JsonArray): List<JsonObject> {
        val converted = mutableListOf<JsonObject>()
        tools.forEach { tool ->
            val container = tool as? JsonObject ?: return@forEach
            val declarations = (container["functionDeclarations"] ?: container["function_declarations"]) as? JsonArray
                ?: return@forEach
            declarations.forEach { element ->
                val decl = element as? JsonObject ?: return@forEach
                val name = decl.string("name").orEmpty().trim()
                if (name.isEmpty()) return@forEach
                val parameters = convertToolParameters(decl)
                converted += buildJsonObject {
                    put("type", JsonPrimitive("function"))
                    put("function", buildJsonObject {
                        put("name", JsonPrimitive(name))
                        decl.string("description")?.takeIf { it.isNotEmpty() }?.let { put("description", JsonPrimitive(it)) }
                        put("parameters", parameters)
                    })
                }
            }
        }
        return converted
    }

    /** 源项目 convert_tools：parametersJsonSchema 原样透传；parameters 按 Gemini schema 归一；
     *  都没给时也补一个空对象 schema（部分上游要求 parameters 必填）。 */
    private fun convertToolParameters(decl: JsonObject): JsonObject {
        val direct = (decl["parametersJsonSchema"] ?: decl["parameters_json_schema"]) as? JsonObject
        if (direct != null) return direct
        (decl["parameters"] as? JsonObject)?.let { return jsonSchemaFromGemini(it) }
        return obj("type" to JsonPrimitive("object"), "properties" to JsonObject(emptyMap()))
    }

    private fun convertToolChoice(config: JsonElement): JsonElement? {
        val calling = ((config as? JsonObject)?.obj("functionCallingConfig", "function_calling_config")) ?: return null
        val mode = calling.string("mode")?.trim()?.uppercase() ?: return null
        return when (mode) {
            "NONE" -> JsonPrimitive("none")
            "AUTO" -> JsonPrimitive("auto")
            "ANY" -> {
                val allowed = (calling["allowedFunctionNames"] ?: calling["allowed_function_names"]) as? JsonArray
                val names = allowed?.mapNotNull { element ->
                    (element as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }
                } ?: emptyList()
                // 源项目：仅当 allowedFunctionNames 恰好一个时才钉死成指定函数；多个/零个都退化成 required。
                val only = names.singleOrNull()
                if (only == null) {
                    JsonPrimitive("required")
                } else {
                    obj("type" to JsonPrimitive("function"), "function" to obj("name" to JsonPrimitive(only)))
                }
            }
            else -> null
        }
    }

    private fun applyGenerationConfig(config: JsonElement, out: kotlinx.serialization.json.JsonObjectBuilder) {
        val obj = config as? JsonObject ?: return
        obj.double("temperature")?.let { out.put("temperature", JsonPrimitive(it)) }
        obj.double("topP")?.let { out.put("top_p", JsonPrimitive(it)) }
        obj.int("maxOutputTokens")?.takeIf { it > 0 }?.let { out.put("max_tokens", JsonPrimitive(it)) }
        obj.int("candidateCount")?.let { out.put("n", JsonPrimitive(it)) }
        obj.double("presencePenalty")?.let { out.put("presence_penalty", JsonPrimitive(it)) }
        obj.double("frequencyPenalty")?.let { out.put("frequency_penalty", JsonPrimitive(it)) }
        obj.long("seed")?.let { out.put("seed", JsonPrimitive(it)) }
        (obj["stopSequences"] as? JsonArray)?.let { stops ->
            if (stops.isNotEmpty()) out.put("stop", stops)
        }
        when (obj.string("responseMimeType")) {
            "application/json" -> {
                val schema = (obj["responseJsonSchema"] as? JsonObject)
                    ?: (obj["responseSchema"] as? JsonObject)?.let { jsonSchemaFromGemini(it) }
                val format = if (schema == null) {
                    buildJsonObject { put("type", JsonPrimitive("json_object")) }
                } else {
                    buildJsonObject {
                        put("type", JsonPrimitive("json_schema"))
                        put("json_schema", buildJsonObject {
                            put("name", JsonPrimitive("response"))
                            put("schema", schema)
                        })
                    }
                }
                out.put("response_format", format)
            }
        }
        thinkingEffort(obj)?.let { out.put("reasoning_effort", JsonPrimitive(it)) }
    }

    /** 源项目 read_thinking_effort：thinkingLevel 归一，缺省则按 thinkingBudget 分档。 */
    private fun thinkingEffort(config: JsonObject): String? {
        val thinking = config.obj("thinkingConfig", "thinking_config") ?: return null
        val level = thinking.string("thinkingLevel") ?: thinking.string("thinking_level")
        if (!level.isNullOrBlank()) {
            return when (val normalized = level.trim().lowercase()) {
                "xhigh", "x-high", "extra-high" -> "xhigh"
                else -> normalized
            }
        }
        val budget = thinking.long("thinkingBudget") ?: thinking.long("thinking_budget") ?: return null
        return when {
            budget == 0L -> "none"
            budget < 0L -> "medium"
            budget <= 1024L -> "low"
            budget <= 4096L -> "medium"
            budget <= 16384L -> "high"
            budget <= 32768L -> "xhigh"
            else -> "max"
        }
    }

    // ---- 内部：出站 ----

    private fun parseArgs(raw: String): JsonElement =
        if (raw.isBlank()) JsonObject(emptyMap()) else runCatching { Json.parseToJsonElement(raw) }.getOrNull() ?: JsonPrimitive(raw)

    /** 已完成归一化的 finish_reason → Gemini `finishReason`（源 `finish_reason_from_chat`）。 */
    fun finishReason(raw: String?): String = when (raw?.trim()?.lowercase()) {
        "length" -> "MAX_TOKENS"
        "content_filter" -> "SAFETY"
        else -> "STOP"
    }

    /** 内部 usage → Gemini `usageMetadata`（源 `usage_to_gemini`）。 */
    fun usageMetadata(usage: ProviderUsage?): JsonObject = buildJsonObject {
        val prompt = usage?.promptTokens ?: 0
        val completion = usage?.completionTokens ?: 0
        // 源项目 TokenUsage::total_tokens = max(上报的 total, prompt + completion)。
        val total = maxOf(usage?.totalTokens ?: 0, prompt + completion)
        put("promptTokenCount", JsonPrimitive(prompt))
        put("candidatesTokenCount", JsonPrimitive(completion))
        put("totalTokenCount", JsonPrimitive(total))
        // 源项目 usage.gemini()：缓存命中 > 0 才出 cachedContentTokenCount（不把未上报伪造成命中）。
        usage?.cacheReadTokens?.takeIf { it > 0 }?.let { put("cachedContentTokenCount", JsonPrimitive(it)) }
    }

    /**
     * Gemini 的 schema 方言（大写 TYPE、nullable 标记）→ 标准 JSON Schema。
     * 对应源项目 `json_schema_from_gemini`：丢掉 nullable、type 小写（nullable 时扩成 [type, "null"]），
     * 并递归 properties / $defs / definitions / items / additionalProperties / anyOf / oneOf / allOf。
     */
    private fun jsonSchemaFromGemini(schema: JsonObject): JsonObject {
        val out = LinkedHashMap<String, JsonElement>()
        val nullable = schema.boolean("nullable") == true
        schema.forEach { (key, value) ->
            when (key) {
                "nullable" -> Unit
                "type" -> {
                    val base = (value as? JsonPrimitive)?.content?.trim()?.lowercase()
                    when {
                        base.isNullOrEmpty() -> out[key] = value
                        nullable -> out[key] = JsonArray(listOf(JsonPrimitive(base), JsonPrimitive("null")))
                        else -> out[key] = JsonPrimitive(base)
                    }
                }
                "properties", "\$defs", "definitions" ->
                    out[key] = JsonObject((value as? JsonObject)?.mapValues { convertSchemaValue(it.value) } ?: emptyMap<String, JsonElement>())
                "items", "additionalProperties", "anyOf", "oneOf", "allOf" ->
                    out[key] = convertSchemaValue(value)
                else -> out[key] = value
            }
        }
        return JsonObject(out)
    }

    private fun convertSchemaValue(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> jsonSchemaFromGemini(value)
        is JsonArray -> JsonArray(value.map { convertSchemaValue(it) })
        else -> value
    }

    private fun obj(vararg pairs: Pair<String, JsonElement>): JsonObject = JsonObject(pairs.toMap())

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.trim()?.toLongOrNull()
    private fun JsonObject.double(key: String): Double? = (this[key] as? JsonPrimitive)?.jsonPrimitive?.content?.toDoubleOrNull()
    private fun JsonObject.boolean(key: String): Boolean? = (this[key] as? JsonPrimitive)?.content?.toBooleanStrictOrNull()
    private fun JsonObject.obj(vararg keys: String): JsonObject? = keys.firstNotNullOfOrNull { this[it] as? JsonObject }
}

private object Json {
    fun parseToJsonElement(raw: String): JsonElement = kotlinx.serialization.json.Json.parseToJsonElement(raw)
}
