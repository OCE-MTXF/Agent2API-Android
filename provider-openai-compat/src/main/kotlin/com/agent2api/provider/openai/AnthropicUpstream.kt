package com.agent2api.provider.openai

import com.agent2api.core.GatewayJson
import com.agent2api.core.NativeTools
import com.agent2api.core.ReasoningCollapse
import com.agent2api.core.ReasoningRules
import com.agent2api.core.UsageFields
import com.agent2api.provider.ProviderChunk
import com.agent2api.provider.ProviderResponse
import com.agent2api.provider.ProviderUsage
import com.agent2api.provider.ToolCall
import com.agent2api.provider.UpstreamException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * 上游协议 `anthropic`：把 OpenAI Chat 请求体翻译成 `/v1/messages` 请求，
 * 再把 Anthropic 的 JSON / SSE 响应翻译回中立的 [ProviderResponse] / [ProviderChunk]。
 *
 * 语义对齐上游 v3.7.6 的 `core/protocol/anthropic_outbound.rs` + `anthropic_thinking.rs`
 * + `anthropic.rs`：角色/tool_use/tool_result/图片内容块、`tools` / `tool_choice`（含 native tool
 * 还原与丢弃）、`thinking` / `output_config.effort`（含 Claude 4.6+ 自适应与 4.7+ 采样参数剔除）、
 * `stop_sequences`、流式事件收尾与错误语义、缓存 token 计入用量。
 *
 * 与上游仍存在差异（受本文件可改范围限制）：
 * - 上游空流错误经 `ChatEndpoints` 聚合成 502；这里直接抛 502 [UpstreamException]。
 * - 上游 `message_start` 会补一帧 `{"role":"assistant"}`，这里不发（chunk 契约无 role 帧）。
 * - 上游 `_wb_cache_control` 在出站时还原为 Anthropic `cache_control`；Android 无该字段常量，
 *   出站丢弃（解析侧不受影响）。
 * - 上游失败时的 `fail()` 日志钩子缺失（本文件无日志设施）。
 */
/** 对齐 `anthropic_thinking::claude`：只在模型名里识别 `(claude-)?<family>-<major>[-.<minor>]`。 */
private val CLAUDE_PATTERN = Regex(
    "(?:^|[^a-z0-9])(?:claude-)?(opus|sonnet|haiku|fable|mythos)[-.](\\d{1,2})(?:[-.](\\d{1,2}))?(?:[^0-9]|$)",
    RegexOption.IGNORE_CASE,
)

object AnthropicUpstream {

    const val PROTOCOL = "anthropic"
    const val API_VERSION = "2023-06-01"

    /** 上游 `protocol::anthropic::DEFAULT_MAX_TOKENS`（v3.7.6 = 8192；Anthropic `max_tokens` 必填）。 */
    private const val DEFAULT_MAX_TOKENS = 8192L

    /** 上游 `ChatFromAnthropicStream::complete` 的空流兜底文案。 */
    const val INCOMPLETE_STREAM_MESSAGE = "上游未返回有效 Anthropic 消息"

    /** 上游 `fail()` 的默认兜底文案。 */
    private const val STREAM_ERROR_MESSAGE = "上游流式返回错误"

    fun endpoint(baseUrl: String?): String {
        val base = (baseUrl?.takeIf { it.isNotBlank() } ?: "https://api.anthropic.com").trim().trimEnd('/')
        val root = if (base.endsWith("/v1")) base.dropLast(3) else base
        return "$root/v1/messages"
    }

    fun requestBody(chatBody: JsonObject): JsonObject {
        val system = ArrayList<String>()
        val messages = ArrayList<PendingMessage>()
        (chatBody["messages"] as? JsonArray)?.forEach { element ->
            val message = element as? JsonObject ?: return@forEach
            val rawRole = jsField(message, "role").lowercase()
            val role = when {
                rawRole == "developer" -> "system"
                rawRole.isEmpty() -> "user"
                else -> rawRole
            }
            if (role == "system") {
                val text = contentText(message["content"])
                if (text.trim().isNotEmpty()) system += text
                return@forEach
            }
            val blocks = anthropicBlocksOf(message, role)
            if (blocks.isEmpty()) return@forEach
            appendMerged(messages, if (role == "assistant") "assistant" else "user", blocks)
        }

        val model = stringValue(chatBody["model"])
        val out = LinkedHashMap<String, JsonElement>()
        out["model"] = chatBody["model"] ?: JsonPrimitive("")
        out["messages"] = JsonArray(messages.map { it.toJson() })
        out["stream"] = JsonPrimitive(jsonBool(chatBody["stream"]) ?: false)
        if (system.isNotEmpty()) out["system"] = JsonPrimitive(system.joinToString("\n\n"))

        // thinking / reasoning_effort：对齐 anthropic_outbound.rs 的 request_thinking 分支。
        val adaptive = supportsAdaptive(model)
        val effort = (chatBody["reasoning_effort"] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.let { ReasoningRules.normalize(it.content) }
            ?.let(::asciiLower)
            ?.takeIf { !ReasoningRules.isThinkingOff(it) }
        val budget = effort?.let(::thinkingBudget)
        var maxTokens = positiveLong(chatBody["max_tokens"])
            ?: positiveLong(chatBody["max_completion_tokens"])
            ?: DEFAULT_MAX_TOKENS
        if (budget != null && !adaptive && maxTokens <= budget) maxTokens = budget + 1024
        out["max_tokens"] = JsonPrimitive(maxTokens)
        if (effort != null && adaptive) {
            out["thinking"] = buildJsonObject {
                put("type", "adaptive")
                put("display", "summarized")
            }
            out["output_config"] = buildJsonObject { put("effort", fittedEffort(model, effort)) }
        } else if (budget != null) {
            out["thinking"] = buildJsonObject {
                put("type", "enabled")
                put("budget_tokens", budget)
            }
        } else {
            for (key in listOf("temperature", "top_p")) {
                chatBody[key]?.takeIf { it !is JsonNull }?.let { out[key] = it }
            }
        }

        // stop -> stop_sequences：空数组/空串/null 都不下发（上游 filter(|v| is_truthy(v))）。
        val stop = chatBody["stop"]
        if (stop != null && isTruthy(stop)) {
            val sequences = if (stop is JsonArray) stop.toList() else listOf(stop)
            if (sequences.isNotEmpty()) out["stop_sequences"] = JsonArray(sequences)
        }

        convertTools(chatBody, out)

        // anthropic_thinking::normalize 的 manual_removed 分支：Claude 4.7+ 不再接受采样参数。
        if (claudeProfile(model)?.manualRemoved == true) {
            out.remove("temperature")
            out.remove("top_p")
            out.remove("top_k")
        }
        return JsonObject(out)
    }

    fun parseResponse(text: String): ProviderResponse {
        val root = parseObject(text)
        if (jsField(root, "type") == "error") throw anthropicError(root, text, "上游返回错误")
        val blocks = root["content"] as? JsonArray ?: JsonArray(emptyList())
        val content = StringBuilder()
        val reasoning = StringBuilder()
        val toolCalls = ArrayList<ToolCall>()
        blocks.forEach { item ->
            val block = item as? JsonObject ?: return@forEach
            when (jsField(block, "type")) {
                "text" -> content.append(jsField(block, "text"))
                "thinking" -> reasoning.append(jsField(block, "thinking"))
                "tool_use" -> toolCalls += ToolCall(
                    id = jsField(block, "id"),
                    name = jsField(block, "name"),
                    arguments = (block["input"] ?: JsonObject(emptyMap())).toString(),
                    index = toolCalls.size,
                )
            }
        }
        val usage = (root["usage"] as? JsonObject)?.let { usageObject ->
            val input = UsageFields.tokenCount(usageObject["input_tokens"]) ?: 0L
            val output = UsageFields.tokenCount(usageObject["output_tokens"]) ?: 0L
            val cacheRead = UsageFields.cacheRead(usageObject).toLong()
            val cacheCreation = UsageFields.cacheCreation(usageObject).toLong()
            val prompt = input + cacheRead + cacheCreation
            ProviderUsage(
                promptTokens = prompt.toCount(),
                completionTokens = output.toCount(),
                totalTokens = (prompt + output).toCount(),
                cacheReadTokens = cacheRead.toCount(),
                cacheCreationTokens = cacheCreation.toCount(),
            )
        }
        return ProviderResponse(
            content = content.toString().ifEmpty { null },
            reasoning = reasoning.toString().ifEmpty { null },
            toolCalls = toolCalls,
            finishReason = finishReason(root.field("stop_reason")),
            usage = usage,
        )
    }

    fun finishReason(stopReason: String?): String? = when (stopReason) {
        null -> null
        "end_turn", "stop_sequence" -> "stop"
        "max_tokens" -> "length"
        "tool_use" -> "tool_calls"
        "refusal" -> "content_filter"
        else -> stopReason
    }

    private fun parseObject(text: String): JsonObject =
        runCatching { GatewayJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
            ?: throw UpstreamException(502, text, emptyMap(), null)

    /** 把 content 字段（字符串或 content blocks）压平成纯文本。 */
    fun textOf(content: JsonElement?): String = when (content) {
        null -> ""
        is JsonPrimitive -> content.contentOrNull ?: content.toString()
        is JsonArray -> content.mapNotNull { part ->
            val obj = part as? JsonObject ?: return@mapNotNull null
            if (obj.field("type") == "text") obj.field("text") ?: "" else null
        }.joinToString("\n")
        else -> ""
    }

    // ── 请求体构造 ──────────────────────────────────────────────────────────

    private class PendingMessage(val role: String) {
        val blocks = ArrayList<JsonElement>()

        fun toJson(): JsonObject = buildJsonObject {
            put("role", JsonPrimitive(role))
            put("content", JsonArray(blocks))
        }
    }

    private fun appendMerged(messages: MutableList<PendingMessage>, role: String, blocks: List<JsonElement>) {
        if (blocks.isEmpty()) return
        val last = messages.lastOrNull()
        if (last != null && last.role == role) {
            last.blocks.addAll(blocks)
        } else {
            messages += PendingMessage(role).also { it.blocks.addAll(blocks) }
        }
    }

    /** 对齐 `anthropic.rs` 的 `message_blocks`：tool_result 独立成块，其余按 content parts 展开。 */
    private fun anthropicBlocksOf(message: JsonObject, role: String): List<JsonElement> {
        if (role == "tool" || role == "function") {
            val toolCallId = jsField(message, "tool_call_id")
            if (toolCallId.trim().isNotEmpty()) {
                return listOf(buildJsonObject {
                    put("type", "tool_result")
                    put("tool_use_id", JsonPrimitive(toolCallId))
                    put("content", toolResultContent(message["content"]))
                    jsonBool(message[ReasoningCollapse.FIELD_IS_ERROR])?.let { put("is_error", it) }
                })
            }
        }
        val blocks = ArrayList<JsonElement>()
        when (val content = message["content"]) {
            null -> Unit
            is JsonPrimitive -> if (content.isString && content.content.isNotEmpty()) blocks += textBlock(content.content)
            is JsonArray -> content.forEach { part ->
                when (part) {
                    is JsonPrimitive -> if (part.isString && part.content.isNotEmpty()) blocks += textBlock(part.content)
                    is JsonObject -> when (jsField(part, "type").lowercase()) {
                        "text", "input_text", "output_text" -> {
                            val text = jsField(part, "text")
                            if (text.isNotEmpty()) blocks += textBlock(text)
                        }
                        "image", "image_url", "input_image" -> imageToAnthropic(part)?.let { blocks += it }
                    }
                    else -> Unit
                }
            }
            else -> Unit
        }
        if (role == "assistant") {
            (message["tool_calls"] as? JsonArray)?.forEach { item ->
                val call = item as? JsonObject ?: return@forEach
                val function = (call["function"] as? JsonObject) ?: call
                val name = jsField(function, "name")
                if (name.isNotEmpty()) {
                    val id = jsField(call, "id").ifEmpty { randomId("call") }
                    blocks += buildJsonObject {
                        put("type", "tool_use")
                        put("id", JsonPrimitive(id))
                        put("name", JsonPrimitive(name))
                        put("input", parseToolInput(function["arguments"]))
                    }
                }
            }
        }
        return blocks
    }

    private fun textBlock(text: String): JsonObject = buildJsonObject {
        put("type", "text")
        put("text", JsonPrimitive(text))
    }

    /**
     * 对齐 `anthropic.rs` 的 `tool_result_content`：纯文本直接给字符串；
     * 含图片时给 `[text?, image...]` 块数组；空内容给 `"(empty)"`。
     */
    private fun toolResultContent(content: JsonElement?): JsonElement {
        val textOnly = { text: String -> JsonPrimitive(text) }
        return when (content) {
            null, is JsonNull -> textOnly("(empty)")
            is JsonPrimitive -> if (content.isString) {
                textOnly(content.content.ifEmpty { "(empty)" })
            } else {
                textOnly(jsonText(content).ifEmpty { "(empty)" })
            }
            is JsonArray -> {
                val images = content.mapNotNull { imageToAnthropic(it) }
                val text = contentText(content)
                if (text.isEmpty() && images.isEmpty()) {
                    textOnly(jsonText(content).ifEmpty { "(empty)" })
                } else if (images.isEmpty()) {
                    textOnly(text)
                } else {
                    val blocks = ArrayList<JsonElement>()
                    if (text.isNotEmpty()) blocks += textBlock(text)
                    blocks += images
                    JsonArray(blocks)
                }
            }
            else -> textOnly(jsonText(content).ifEmpty { "(empty)" })
        }
    }

    /** 对齐 `anthropic.rs` 的 `image_block`：支持 data URI（base64）与 http(s) URL。 */
    private fun imageToAnthropic(part: JsonElement): JsonObject? {
        val source = (part as? JsonObject)?.get("image_url") ?: part
        val url = when {
            source is JsonPrimitive && source.isString -> source.content
            else -> jsField(source as? JsonObject, "url")
        }.trim()
        if (url.isEmpty()) return null
        if (url.startsWith("data:")) {
            val rest = url.substring(5)
            val comma = rest.indexOf(',')
            if (comma < 0) return null
            val meta = rest.substring(0, comma)
            if (!meta.endsWith(";base64")) return null
            val data = rest.substring(comma + 1)
            if (data.isEmpty()) return null
            val mediaType = meta.removeSuffix(";base64").ifEmpty { "image/png" }
            return buildJsonObject {
                put("type", "image")
                put("source", buildJsonObject {
                    put("type", "base64")
                    put("media_type", JsonPrimitive(mediaType))
                    put("data", JsonPrimitive(data))
                })
            }
        }
        if (url.startsWith("http://") || url.startsWith("https://")) {
            return buildJsonObject {
                put("type", "image")
                put("source", buildJsonObject {
                    put("type", "url")
                    put("url", JsonPrimitive(url))
                })
            }
        }
        return null
    }

    /** 对齐 `anthropic.rs` 的 `parse_json_object`：对象原样；字符串解析成对象；否则 `{"raw": ...}`。 */
    private fun parseToolInput(value: JsonElement?): JsonElement {
        if (value is JsonObject) return value
        val text = jsonText(value)
        if (text.isEmpty()) return JsonObject(emptyMap())
        val parsed = runCatching { GatewayJson.parseToJsonElement(text) }.getOrNull()
        return if (parsed is JsonObject) parsed else buildJsonObject { put("raw", JsonPrimitive(text)) }
    }

    /** 对齐 `anthropic.rs` 的 `convert_tools` + native tool 还原/丢弃。 */
    private fun convertTools(chatBody: JsonObject, out: LinkedHashMap<String, JsonElement>) {
        val natives = ArrayList<JsonElement>()
        val tools = ArrayList<JsonElement>()
        val toolsIn = chatBody["tools"] as? JsonArray
        if (toolsIn != null) {
            for (item in toolsIn) {
                toolToAnthropic(item, natives)?.let { tools += it }
            }
        }
        if (tools.isNotEmpty()) out["tools"] = JsonArray(tools)
        val choice = chatBody["tool_choice"]
        if (choice != null && isTruthy(choice)) {
            val converted = toolChoiceToAnthropic(choice)
            if (NativeTools.choiceConflict(choice, natives) == null) out["tool_choice"] = converted
        }
    }

    private fun toolToAnthropic(tool: JsonElement, natives: MutableList<JsonElement>): JsonObject? {
        if (NativeTools.isNative(tool)) {
            val origin = NativeTools.originOf(tool)
            if (origin != null && asciiEqualsIgnoreCase(origin, NativeTools.ORIGIN_ANTHROPIC)) {
                return NativeTools.restore(tool) as? JsonObject
            }
            natives += tool
            return null
        }
        val obj = tool as? JsonObject ?: return null
        val function = (obj["function"] as? JsonObject) ?: obj
        val name = jsField(function, "name")
        if (name.isEmpty()) return null
        return buildJsonObject {
            put("name", JsonPrimitive(name))
            function["description"]?.takeIf(::isTruthy)?.let { put("description", it) }
            put("input_schema", normalizeInputSchema(function["parameters"]))
        }
    }

    /** 对齐 `anthropic.rs` 的 `normalize_tool_schema`。 */
    private fun normalizeInputSchema(schema: JsonElement?): JsonObject {
        val obj = schema as? JsonObject
        val declared = jsField(obj, "type").lowercase()
        if (obj == null || (declared.isNotEmpty() && declared != "object")) {
            return buildJsonObject {
                put("type", "object")
                put("properties", JsonObject(emptyMap()))
            }
        }
        val copy = LinkedHashMap(obj)
        copy["type"] = JsonPrimitive("object")
        if (!copy.containsKey("properties")) copy["properties"] = JsonObject(emptyMap())
        return JsonObject(copy)
    }

    /** 对齐 `anthropic_outbound.rs` 的 `tool_choice_to_anthropic`：未知形态回落 `auto`。 */
    private fun toolChoiceToAnthropic(choice: JsonElement): JsonObject {
        if (choice is JsonPrimitive) {
            if (!choice.isString) return autoToolChoice()
            return when (choice.content) {
                "required" -> buildJsonObject { put("type", "any") }
                "none" -> buildJsonObject { put("type", "none") }
                else -> autoToolChoice()
            }
        }
        val obj = choice as? JsonObject ?: return autoToolChoice()
        val nested = jsField(obj["function"] as? JsonObject, "name")
        val name = nested.ifEmpty { jsField(obj, "name") }
        if (name.isEmpty()) return autoToolChoice()
        return buildJsonObject {
            put("type", "tool")
            put("name", JsonPrimitive(name))
        }
    }

    private fun autoToolChoice(): JsonObject = buildJsonObject { put("type", "auto") }

    // ── Anthropic 错误 → 上游错误状态 ──────────────────────────────────────

    private fun anthropicError(root: JsonObject, body: String, defaultMessage: String): UpstreamException {
        // 对齐上游 `fail()`：`error` 为真值时取它的 message（缺省取整段 error），否则取整个事件。
        val errorValue = root["error"]
        val error = errorValue as? JsonObject
        val raw = when {
            error != null -> jsField(error, "message").ifEmpty { stringValue(error) }
            isTruthy(errorValue) -> stringValue(errorValue)
            else -> stringValue(root)
        }
        val message = raw.trim().ifEmpty { defaultMessage }
        return UpstreamException(anthropicErrorStatus(jsField(error, "type")), body, emptyMap(), null, message)
    }

    /** `error.type` → HTTP 状态码；未知类型按上游聚合结果回落 502。 */
    private fun anthropicErrorStatus(errorType: String): Int = when (asciiLower(errorType)) {
        "invalid_request_error", "invalid_request" -> 400
        "authentication_error" -> 401
        "permission_error" -> 403
        "not_found_error" -> 404
        "request_too_large" -> 413
        "rate_limit_error" -> 429
        "api_error" -> 500
        "overloaded_error" -> 529
        else -> 502
    }

    /** 逐帧解码 Anthropic SSE；`event` 可空（兼容只发 data 的上游）。 */
    class StreamDecoder {
        private var inputTokens = 0L
        private var outputTokens = 0L
        private var cacheReadTokens = 0L
        private var cacheCreationTokens = 0L
        private var finished = false

        /** 对齐上游 `ChatFromAnthropicStream::started`：没收到任何有效内容即视为空流。 */
        private var started = false
        private var stopReason: String? = null
        private val tools = HashSet<Int>()
        private val toolArgs = HashSet<Int>()

        /** 对齐上游 `absorb_usage`：逐字段覆盖，缺失字段沿用旧值。 */
        private fun absorbUsage(usage: JsonObject?) {
            if (usage == null) return
            UsageFields.tokenCount(usage["input_tokens"])?.let { inputTokens = it }
            UsageFields.tokenCount(usage["output_tokens"])?.let { outputTokens = it }
            if (usage.containsKey("cache_read_input_tokens")) {
                cacheReadTokens = UsageFields.cacheRead(usage).toLong()
            }
            if (usage.containsKey("cache_creation_input_tokens") || usage.containsKey("cache_creation")) {
                cacheCreationTokens = UsageFields.cacheCreation(usage).toLong()
            }
        }

        fun decode(event: String?, data: String): List<ProviderChunk> {
            if (finished) return emptyList()
            val root = runCatching { GatewayJson.parseToJsonElement(data) as? JsonObject }.getOrNull()
                ?: return emptyList()
            // 上游 `consume` 用 `string_field(event, "type").to_lowercase()` 派发；
            // 少数网关只在 `event:` 行给类型，这里保留 data 缺失时的兜底。
            val type = (jsField(root, "type").ifEmpty { event ?: "" }).lowercase()
            return when (type) {
                "message_start" -> {
                    started = true
                    absorbUsage((root["message"] as? JsonObject)?.get("usage") as? JsonObject)
                    emptyList()
                }
                "content_block_start" -> contentBlockStart(root)
                "content_block_delta" -> contentBlockDelta(root)
                "content_block_stop" -> contentBlockStop(root)
                "message_delta" -> {
                    absorbUsage(root["usage"] as? JsonObject)
                    val reason = stringValue((root["delta"] as? JsonObject)?.get("stop_reason")).trim()
                    if (reason.isNotEmpty()) stopReason = asciiLower(reason)
                    emptyList()
                }
                "message_stop" -> complete()
                "error" -> {
                    finished = true
                    throw anthropicError(root, data, STREAM_ERROR_MESSAGE)
                }
                else -> emptyList()
            }
        }

        private fun contentBlockStart(root: JsonObject): List<ProviderChunk> {
            val block = root["content_block"] as? JsonObject
            // 只有 tool_use 块的宣告帧才 `start()`；普通文本块开始不算「有内容」。
            if (jsField(block, "type").lowercase() != "tool_use") return emptyList()
            started = true
            val index = intOf(root["index"])
            val id = jsField(block, "id").ifEmpty { randomId("toolu") }
            val name = jsField(block, "name")
            tools += index
            val chunks = ArrayList<ProviderChunk>()
            chunks += ProviderChunk.ToolCallDelta(
                index = index,
                id = id,
                name = name,
                argumentsDelta = "",
            )
            // 上游只在 `block.input` 是非空对象时把它当首段参数下发（空对象留给 stop 帧补 "{}"）。
            val input = block?.get("input") as? JsonObject
            if (input != null && input.isNotEmpty()) {
                toolArgs += index
                chunks += ProviderChunk.ToolCallDelta(
                    index = index,
                    id = null,
                    name = null,
                    argumentsDelta = input.toString(),
                )
            }
            return chunks
        }

        private fun contentBlockDelta(root: JsonObject): List<ProviderChunk> {
            val delta = root["delta"] as? JsonObject ?: return emptyList()
            val index = intOf(root["index"])
            return when (jsField(delta, "type").lowercase()) {
                "text_delta" -> {
                    val text = jsField(delta, "text")
                    if (text.isEmpty()) return emptyList()
                    started = true
                    listOf(ProviderChunk.Text(text))
                }
                "thinking_delta" -> {
                    val thinking = jsField(delta, "thinking")
                    if (thinking.isEmpty()) return emptyList()
                    started = true
                    listOf(ProviderChunk.Reasoning(thinking))
                }
                "input_json_delta" -> {
                    val partial = jsField(delta, "partial_json")
                    if (partial.isEmpty()) return emptyList()
                    started = true
                    toolArgs += index
                    listOf(
                        ProviderChunk.ToolCallDelta(
                            index = index,
                            id = null,
                            name = null,
                            argumentsDelta = partial,
                        ),
                    )
                }
                else -> emptyList()
            }
        }

        /** 对齐上游：`tool_use` 块没有下发过任何入参时补一帧 `"{}"`（零参数工具）。 */
        private fun contentBlockStop(root: JsonObject): List<ProviderChunk> {
            val index = intOf(root["index"])
            if (index !in tools || index in toolArgs) return emptyList()
            toolArgs += index
            return listOf(
                ProviderChunk.ToolCallDelta(
                    index = index,
                    id = null,
                    name = null,
                    argumentsDelta = "{}",
                ),
            )
        }

        private fun complete(): List<ProviderChunk> {
            finished = true
            if (!started) {
                throw UpstreamException(502, INCOMPLETE_STREAM_MESSAGE, emptyMap(), null, INCOMPLETE_STREAM_MESSAGE)
            }
            val reason = stopReason?.let(::streamFinishReason)
                ?: if (tools.isEmpty()) "stop" else "tool_calls"
            return listOf(usageChunk(), ProviderChunk.Finish(reason))
        }

        private fun usageChunk(): ProviderChunk.Usage {
            val prompt = inputTokens + cacheReadTokens + cacheCreationTokens
            return ProviderChunk.Usage(
                promptTokens = prompt.toCount(),
                completionTokens = outputTokens.toCount(),
                totalTokens = (prompt + outputTokens).toCount(),
                cacheReadTokens = cacheReadTokens.toCount().takeIf { it > 0 },
                cacheCreationTokens = cacheCreationTokens.toCount().takeIf { it > 0 },
            )
        }

        /**
         * 流结束仍没收到 `message_stop` 时按上游 `complete()` 收尾：
         * 有内容就补 Usage + Finish，空流则抛错（不再是假成功）。
         */
        fun closing(): List<ProviderChunk> = if (finished) emptyList() else complete()
    }
}

// ── 请求/响应解析工具（对齐 `core/protocol/mod.rs` 的同名辅助函数） ─────────

/** 对齐 `string_value`：缺失/null → ""，字符串取内容，其余取 JSON 文本。 */
private fun stringValue(value: JsonElement?): String = when (value) {
    null, is JsonNull -> ""
    is JsonPrimitive -> value.content
    else -> value.toString()
}

/** 对齐 `string_field`：非对象或缺失都返回 ""。 */
private fun jsField(obj: JsonObject?, key: String): String = obj?.get(key)?.let(::stringValue) ?: ""

/** 对齐 `json_text`：字符串原样，null → ""，其余 JSON 文本。 */
private fun jsonText(value: JsonElement?): String = when (value) {
    null, is JsonNull -> ""
    is JsonPrimitive -> value.content
    else -> value.toString()
}

/** 对齐 `is_truthy`：用 JS `Boolean(v)` 语义（空串/0/false/null 为假，空对象/数组为真）。 */
private fun isTruthy(value: JsonElement?): Boolean = when (value) {
    null, is JsonNull -> false
    is JsonPrimitive -> when {
        value.isString -> value.content.isNotEmpty()
        value.content == "true" -> true
        value.content == "false" -> false
        else -> value.content.toDoubleOrNull()?.let { it != 0.0 } ?: true
    }
    else -> true
}

/** 对齐 `as_bool`：只有 JSON 布尔返回非 null。 */
private fun jsonBool(value: JsonElement?): Boolean? {
    val primitive = value as? JsonPrimitive ?: return null
    if (primitive is JsonNull || primitive.isString) return null
    return when (primitive.content) {
        "true" -> true
        "false" -> false
        else -> null
    }
}

/** 对齐 `content_text`：字符串原样，块数组只拼 `text` / `input_text` / `output_text`。 */
private fun contentText(content: JsonElement?): String = when (content) {
    null, is JsonNull -> ""
    is JsonPrimitive -> if (content.isString) content.content else ""
    is JsonArray -> buildString {
        content.forEach { part ->
            when (part) {
                is JsonPrimitive -> if (part.isString) append(part.content)
                is JsonObject -> when (jsField(part, "type").lowercase()) {
                    "text", "input_text", "output_text" -> append(jsField(part, "text"))
                }
                else -> Unit
            }
        }
    }
    else -> ""
}

private fun asciiLower(value: String): String = buildString(value.length) {
    value.forEach { char ->
        append(if (char in 'A'..'Z') char + 32 else char)
    }
}

private fun asciiEqualsIgnoreCase(left: String, right: String): Boolean =
    left.length == right.length && asciiLower(left) == asciiLower(right)

/** 对齐 `random_id`：`<prefix>_<32 hex>`。 */
private fun randomId(prefix: String): String =
    prefix + "_" + UUID.randomUUID().toString().replace("-", "")

/** 对齐 `idx`：非数字（含字符串数字）都当 0。 */
private fun intOf(value: JsonElement?): Int {
    val primitive = value as? JsonPrimitive ?: return 0
    if (primitive is JsonNull || primitive.isString) return 0
    return primitive.content.toIntOrNull() ?: 0
}

/** 对齐 `token_count` 的正整数门：非数字/非正一律视为缺失。 */
private fun positiveLong(value: JsonElement?): Long? {
    val primitive = value as? JsonPrimitive ?: return null
    if (primitive is JsonNull || primitive.isString) return null
    return primitive.content.toLongOrNull()?.takeIf { it > 0 }
}

private fun Long.toCount(): Int = coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

// ── anthropic_thinking.rs 的模型能力判定 ──────────────────────────────────

private class ClaudeProfile(val family: String, val major: Int, val minor: Int) {
    /** Claude 4.6+ 走 `thinking.type=adaptive` + `output_config.effort`。 */
    val adaptive: Boolean get() = major > 4 || (major == 4 && minor >= 6)

    /** Claude 4.7+ 不再接受 `temperature` / `top_p` / `top_k`。 */
    val manualRemoved: Boolean get() = major > 4 || (major == 4 && minor >= 7)

    /** Claude 4.6 只认到 `max`，需要把 `xhigh` 收窄成 `max`。 */
    val noXhigh: Boolean get() = major == 4 && minor == 6
}

private fun claudeProfile(model: String): ClaudeProfile? {
    val found = CLAUDE_PATTERN.find(model) ?: return null
    val family = found.groupValues[1]
    val major = found.groupValues[2].toIntOrNull() ?: return null
    val minor = found.groupValues[3].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
    return ClaudeProfile(asciiLower(family), major, minor)
}

/** 对齐 `anthropic_thinking::supports_adaptive`。 */
private fun supportsAdaptive(model: String): Boolean =
    claudeProfile(model)?.adaptive == true || asciiLower(model).contains("claude-mythos-preview")

/** 对齐 `anthropic_thinking::budget_for_effort`。 */
private fun thinkingBudget(effort: String): Long? = when (ReasoningRules.effortRank(effort)) {
    0, 1 -> 1024L
    2 -> 4096L
    3 -> 10240L
    4, 5 -> 32768L
    else -> null
}

/** 对齐 `anthropic_thinking::fitted_effort`。 */
private fun fittedEffort(model: String, level: String): String {
    val normalized = asciiLower(level.trim())
    return when {
        normalized == "minimal" -> "low"
        normalized == "xhigh" && claudeProfile(model)?.noXhigh == true -> "max"
        else -> normalized
    }
}

/** 对齐 `ChatFromAnthropicStream` 的 finish_reason 映射（未知 stop_reason 一律 stop）。 */
private fun streamFinishReason(reason: String): String = when (reason.trim().lowercase()) {
    "max_tokens" -> "length"
    "tool_use" -> "tool_calls"
    else -> "stop"
}

private fun JsonElement.jsonInt(): Int? = (this as? JsonPrimitive)?.contentOrNull?.toIntOrNull()

/** 读取字符串字段（非字符串/缺省都返回 null）。 */
internal fun JsonObject.field(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
