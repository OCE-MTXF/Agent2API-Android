package com.agent2api.provider.openai

import com.agent2api.core.GatewayJson
import com.agent2api.core.UsageFields
import com.agent2api.provider.ProviderChunk
import com.agent2api.provider.ProviderResponse
import com.agent2api.provider.ProviderUsage
import com.agent2api.provider.ToolCall
import com.agent2api.provider.UpstreamException
import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * OpenAI Responses API（`/v1/responses`）上游适配。
 *
 * 门面侧的请求体仍是 chat-completions 形状；这里把它翻译成 Responses 请求体，
 * 并把非流式 JSON / SSE 事件还原成统一的 [ProviderChunk] / [ProviderResponse]。
 *
 * ── 与上游桌面端 `core/protocol/responses_outbound.rs` 的对应关系 ─────────
 * 请求方向逐字段对着上游 `responses_request_from_chat` 反推：
 *   - `messages` → `instructions`（system/developer 用空行拼接）+ `input`
 *     （message / reasoning / function_call / function_call_output 项）；
 *   - `max_completion_tokens` / `max_tokens` → `max_output_tokens`（只认正数）；
 *   - `temperature` / `top_p` / `service_tier` / `parallel_tool_calls` / `user` /
 *     `metadata` 原样搬运；
 *   - chat 嵌套 `tools` → Responses 扁平工具（`parameters` 缺省给空 object schema）；
 *   - `tool_choice` 的 `{type,function:{name}}` → `{type:"function",name}`；
 *   - `response_format` → `text.format`（`json_schema` 的嵌套层拍平）；
 *   - `reasoning_effort` → `reasoning:{effort,summary:"auto"}`；
 *   - `store:false`（本网关无状态，也不许上游存）；
 *   - `prompt_cache_key`：客户端显式给就保留，否则按 `metadata.user_id` / `user`
 *     或「instructions + 到第一条 user 项为止的 input 前缀」稳定派生。
 *
 * 响应方向对齐上游 `responses.rs` / `responses_outbound/stream.rs` 的口径：
 * `output_text` / `refusal`、`reasoning` 的 summary 与 content、`function_call`
 * 与 `custom_tool_call`、`incomplete_details.reason` → finish_reason、
 * 终态（completed / done / incomplete / failed / error）与 usage 明细字段。
 */
object ResponsesUpstream {

    const val PROTOCOL = "responses"

    private const val DEFAULT_BASE_URL = "https://api.openai.com/v1"

    /** Responses 端点：`https://api.openai.com/v1` → `…/v1/responses`。 */
    fun endpoint(baseUrl: String?): String {
        val base = (baseUrl?.takeIf { it.isNotBlank() } ?: DEFAULT_BASE_URL).trimEnd('/')
        return if (base.endsWith("/responses")) base else "$base/responses"
    }

    /** 把 chat-completions 请求体翻译成 Responses 请求体（保留 model / stream / 生成参数 / 工具）。 */
    fun requestBody(chatBody: JsonObject): JsonObject {
        val messages = chatBody["messages"] as? JsonArray ?: JsonArray(emptyList())
        val instructions = mutableListOf<String>()
        val input = mutableListOf<JsonElement>()
        messages.forEachIndexed { messageIndex, element ->
            val message = element as? JsonObject ?: return@forEachIndexed
            when (normalizeRole(message.field("role"))) {
                // system / developer → 顶层 instructions（多条用空行拼接）
                "system" -> textOf(message["content"])
                    ?.takeIf { it.trim().isNotEmpty() }
                    ?.let { instructions += it }
                // 工具结果 → function_call_output 项（call_id 是配对的钥匙）
                "tool" -> input += buildJsonObject {
                    put("type", "function_call_output")
                    put("call_id", message.field("tool_call_id") ?: "")
                    put("output", toolOutputOf(message["content"]))
                }
                "assistant" -> input += assistantItems(message, messageIndex)
                // user 与认不出的角色都当 user（能跑比报错好，与上游兜底同取向）
                else -> {
                    val parts = inputParts(message["content"], assistant = false)
                    if (parts.isNotEmpty()) {
                        input += buildJsonObject {
                            put("type", "message")
                            put("role", "user")
                            put("content", JsonArray(parts))
                        }
                    }
                }
            }
        }
        val instructionsText = instructions.joinToString("\n\n")
        return buildJsonObject {
            chatBody.field("model")?.let { put("model", it) }
            put("input", JsonArray(input))
            if (instructions.isNotEmpty()) put("instructions", instructionsText)
            // JsonObjectBuilder.put 返回的是「旧值」而不是 builder，不能拿来做 elvis 判空
            put("stream", chatBody["stream"] ?: JsonPrimitive(false))
            // max_output_tokens 只认正数：0 / 负数发上去只会被上游拒
            listOf("max_completion_tokens", "max_tokens").firstNotNullOfOrNull { key ->
                (chatBody[key] as? JsonPrimitive)?.content?.trim()?.toLongOrNull()?.takeIf { it > 0 }
            }?.let { put("max_output_tokens", it) }
            for (key in PASSTHROUGH_FIELDS) {
                val value = chatBody[key]
                if (value != null && value !is JsonNull) put(key, value)
            }
            toolsOf(chatBody["tools"])?.let { put("tools", it) }
            val choice = chatBody["tool_choice"]
            if (truthy(choice)) put("tool_choice", toolChoiceOf(choice ?: JsonPrimitive("auto")))
            val format = chatBody["response_format"]
            if (truthy(format)) {
                put("text", buildJsonObject { put("format", formatToResponses(format ?: JsonPrimitive("text"))) })
            }
            chatBody.field("reasoning_effort")?.trim()?.takeIf { it.isNotEmpty() }?.let { effort ->
                // summary:"auto" 与参考实现同款：让上游回思考摘要
                put("reasoning", buildJsonObject {
                    put("effort", effort)
                    put("summary", "auto")
                })
            }
            // 网关无状态，也不许上游存（与上游 responses_request_from_chat 一致）
            put("store", false)
            resolvePromptCacheKey(chatBody, instructionsText, input)?.let { put("prompt_cache_key", it) }
        }
    }

    private val PASSTHROUGH_FIELDS = listOf(
        "temperature", "top_p", "service_tier", "parallel_tool_calls", "user", "metadata",
    )

    /** chat 的 role 归一：`developer` → system，空 → user，其余小写原样。 */
    private fun normalizeRole(raw: String?): String {
        val role = raw?.trim()?.lowercase().orEmpty()
        return when (role) {
            "developer" -> "system"
            "" -> "user"
            else -> role
        }
    }

    /**
     * chat 的 `content`（字符串或 parts 数组）→ Responses message 的 `content` 数组。
     *
     * 文本块统一成 `input_text`（assistant 用 `output_text`）；图片块只属于 user
     * （Responses 的 assistant output 只接受文本块）。空文本块不产出空 part。
     */
    private fun inputParts(content: JsonElement?, assistant: Boolean): List<JsonElement> {
        val textType = if (assistant) "output_text" else "input_text"
        fun textPart(text: String): JsonElement? {
            if (text.isEmpty()) return null
            return buildJsonObject {
                put("type", textType)
                put("text", text)
            }
        }
        return when (content) {
            null -> emptyList()
            is JsonPrimitive -> listOfNotNull(content.contentOrNull?.let { textPart(it) })
            is JsonArray -> content.mapNotNull { part ->
                when (part) {
                    is JsonPrimitive -> part.contentOrNull?.let { textPart(it) }
                    is JsonObject -> when (part.field("type")?.lowercase()) {
                        "text", "input_text", "output_text" -> textPart(part.field("text") ?: "")
                        "image_url", "input_image" -> {
                            if (assistant) {
                                null
                            } else {
                                imageUrlOf(part)?.takeIf { it.isNotEmpty() }?.let { url ->
                                    buildJsonObject {
                                        put("type", "input_image")
                                        put("image_url", url)
                                    }
                                }
                            }
                        }
                        else -> null
                    }
                    else -> null
                }
            }
            else -> emptyList()
        }
    }

    /**
     * 一条 assistant 消息 → 零到多个 input 项（顺序：reasoning → message → function_call）。
     *
     * 顺序不是随意的：回程按「reasoning 项在前、本轮 assistant 项在后」消费，
     * 反向也必须产出同一形状，多轮历史才能被上游正确读取。
     *
     * reasoning 的加密体（`encrypted_content` / `_wb_encrypted_content`）一并恢复：
     * store=false 的多轮里，上游靠客户端原样带回的密文延续推理链。
     */
    private fun assistantItems(message: JsonObject, messageIndex: Int): List<JsonElement> {
        val items = mutableListOf<JsonElement>()
        val reasoning = reasoningTextOf(message)
        val encrypted = message.field("_wb_encrypted_content")?.takeIf { it.isNotEmpty() }
            ?: message.field("encrypted_content")?.takeIf { it.isNotEmpty() }
        if (reasoning.isNotEmpty() || encrypted != null) {
            items += buildJsonObject {
                put("type", "reasoning")
                put(
                    "summary",
                    if (reasoning.isEmpty()) {
                        JsonArray(emptyList())
                    } else {
                        JsonArray(
                            listOf(
                                buildJsonObject {
                                    put("type", "summary_text")
                                    put("text", reasoning)
                                },
                            ),
                        )
                    },
                )
                encrypted?.let { put("encrypted_content", it) }
            }
        }
        // 空正文的 assistant 轮次只发 function_call 项：空消息会被部分上游判成错误
        val text = textOf(message["content"]).orEmpty()
        if (text.isNotEmpty()) {
            items += buildJsonObject {
                put("type", "message")
                put("role", "assistant")
                put("content", JsonArray(listOf(buildJsonObject {
                    put("type", "output_text")
                    put("text", text)
                })))
            }
        }
        (message["tool_calls"] as? JsonArray)?.forEachIndexed { callIndex, element ->
            val call = element as? JsonObject ?: return@forEachIndexed
            val function = call["function"] as? JsonObject ?: return@forEachIndexed
            // 缺 id 的历史调用给一个稳定兜底（上游用随机 id；这里用位置保证可复现）
            val callId = call.field("id")?.takeIf { it.isNotEmpty() } ?: "call_m${messageIndex}_c$callIndex"
            items += buildJsonObject {
                put("type", "function_call")
                put("call_id", callId)
                put("name", function.field("name") ?: "")
                put("arguments", argumentsOf(function["arguments"]))
            }
        }
        return items
    }

    /** assistant 历史里的思考正文：`reasoning_content` 优先，退到 `reasoning`（也可能是块数组）。 */
    private fun reasoningTextOf(message: JsonObject): String {
        message.field("reasoning_content")?.takeIf { it.isNotEmpty() }?.let { return it }
        message.field("reasoning")?.takeIf { it.isNotEmpty() }?.let { return it }
        return textBlocksOf(message["reasoning"])
    }

    /** `arguments` 可能是对象（部分客户端）：对象照原样序列化，缺省给 `{}`。 */
    private fun argumentsOf(element: JsonElement?): String = when (element) {
        null -> "{}"
        is JsonPrimitive -> element.contentOrNull?.takeIf { it.isNotEmpty() } ?: "{}"
        else -> element.toString().takeIf { it.isNotEmpty() } ?: "{}"
    }

    /**
     * 工具输出 → `function_call_output.output`。
     *
     * Responses 的 `output` 允许 `String | Array[input_text | input_image]`，所以图片
     * 留在工具结果里才是保真形态（不能把 base64 拍平成文本，否则模型看不到图）。
     * 没有图片时保持字符串形态（对各家上游最友好）；空结果发 `(empty)` 占位
     * （与上游 `tool_output_parts` 同一口径）。
     */
    private fun toolOutputOf(content: JsonElement?): JsonElement {
        if (content == null) return JsonPrimitive("(empty)")
        if (content is JsonPrimitive) {
            return JsonPrimitive(content.contentOrNull?.takeIf { it.isNotEmpty() } ?: "(empty)")
        }
        if (content !is JsonArray) return JsonPrimitive(content.toString())
        val text = StringBuilder()
        val images = mutableListOf<String>()
        for (part in content) {
            when (part) {
                is JsonPrimitive -> text.append(part.contentOrNull ?: "")
                is JsonObject -> when (part.field("type")?.lowercase()) {
                    "text", "input_text", "output_text" -> text.append(part.field("text") ?: "")
                    "image_url", "input_image" ->
                        imageUrlOf(part)?.takeIf { it.isNotEmpty() }?.let { images += it }
                    else -> {}
                }
                else -> {}
            }
        }
        if (images.isEmpty()) return JsonPrimitive(text.toString().ifEmpty { "(empty)" })
        val parts = mutableListOf<JsonElement>()
        if (text.isNotEmpty()) {
            parts += buildJsonObject {
                put("type", "input_text")
                put("text", text.toString())
            }
        }
        images.forEach { url ->
            parts += buildJsonObject {
                put("type", "input_image")
                put("image_url", url)
            }
        }
        return if (parts.isEmpty()) JsonPrimitive(text.toString().ifEmpty { "(empty)" }) else JsonArray(parts)
    }

    /** 图片块取 url：`{image_url:{url}}` / `{image_url:"…"}` / `{url:"…"}` 都认。 */
    private fun imageUrlOf(part: JsonObject): String? {
        val source = part["image_url"] ?: part
        return when (source) {
            is JsonPrimitive -> source.contentOrNull
            is JsonObject -> source.field("url")?.takeIf { it.isNotEmpty() }
            else -> null
        }
    }

    /** chat 的 `tools`（`{"type":"function","function":{…}}`）→ Responses 的扁平工具定义。 */
    private fun toolsOf(tools: JsonElement?): JsonArray? {
        val array = tools as? JsonArray ?: return null
        val mapped = array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            // 非嵌套形态（原生工具等）：没有可靠翻译口径，原样保留交给上游裁决
            val function = obj["function"] as? JsonObject ?: return@mapNotNull obj
            val name = function.field("name")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            buildJsonObject {
                put("type", "function")
                put("name", name)
                function.field("description")?.takeIf { it.isNotEmpty() }?.let { put("description", it) }
                val parameters = function["parameters"]
                put(
                    "parameters",
                    if (truthy(parameters)) {
                        parameters as JsonElement
                    } else {
                        // 缺省给空 object schema：上游按这个形状校验参数
                        buildJsonObject {
                            put("type", "object")
                            put("properties", buildJsonObject { })
                        }
                    },
                )
                function["strict"]?.takeIf { it !is JsonNull }?.let { put("strict", it) }
            }
        }
        return if (mapped.isEmpty()) null else JsonArray(mapped)
    }

    /**
     * chat 的 `tool_choice` → Responses 的 `tool_choice`：
     * `{type:"function",function:{name}}` → `{type:"function",name}`；
     * 字符串形态两协议同名，原样保留；认不出的形态也不猜，原样透传。
     */
    private fun toolChoiceOf(choice: JsonElement): JsonElement {
        val obj = choice as? JsonObject ?: return choice
        val nested = (obj["function"] as? JsonObject)?.field("name")
        val name = nested?.takeIf { it.isNotEmpty() } ?: obj.field("name")?.takeIf { it.isNotEmpty() }
        return name?.let {
            buildJsonObject {
                put("type", "function")
                put("name", it)
            }
        } ?: choice
    }

    /** chat 的 `response_format` → Responses 的 `text.format`（`json_schema` 的嵌套层拍平）。 */
    private fun formatToResponses(format: JsonElement): JsonElement {
        val obj = format as? JsonObject ?: return format
        if (obj.field("type") != "json_schema") return format
        val schema = obj["json_schema"] as? JsonObject ?: return format
        return buildJsonObject {
            put("type", "json_schema")
            for (key in listOf("name", "description", "schema", "strict")) {
                val value = schema[key]
                if (value != null && value !is JsonNull) put(key, value)
            }
        }
    }

    /**
     * `prompt_cache_key`：OpenAI Responses 依赖顶层该字段把同一会话路由到同一缓存节点。
     * 客户端已传则原样保留；缺省时按 `metadata.user_id` / `user` 稳定派生，
     * 再退到「instructions + 到第一条 user 项为止的 input 前缀」——
     * 多轮追加历史时前缀不变，key 保持稳定（对齐上游 `resolve_prompt_cache_key`）。
     */
    private fun resolvePromptCacheKey(
        chatBody: JsonObject,
        instructions: String,
        input: List<JsonElement>,
    ): String? {
        chatBody.field("prompt_cache_key")?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val identity = (chatBody["metadata"] as? JsonObject)?.field("user_id")
            ?.trim()?.takeIf { it.isNotEmpty() }
            ?: chatBody.field("user")?.trim()?.takeIf { it.isNotEmpty() }
        if (identity != null) {
            return cacheKeyHash(listOf("user:".toByteArray(Charsets.UTF_8), identity.toByteArray(Charsets.UTF_8)))
        }
        if (instructions.isEmpty() && input.isEmpty()) return null
        val chunks = mutableListOf(instructions.toByteArray(Charsets.UTF_8), byteArrayOf(0))
        for (item in input) {
            chunks += item.toString().toByteArray(Charsets.UTF_8)
            if ((item as? JsonObject)?.field("role") == "user") return cacheKeyHash(chunks)
        }
        return null
    }

    /** SHA-256 → 36 字符 UUID 形态（避免超长 key 被上游拒绝）。 */
    private fun cacheKeyHash(chunks: List<ByteArray>): String? = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        chunks.forEach { digest.update(it) }
        formatUuidHex(digest.digest().joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) })
    }.getOrNull()

    private fun formatUuidHex(hex: String): String? = if (hex.length == 64) {
        "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-" +
            "${hex.substring(16, 20)}-${hex.substring(20, 32)}"
    } else {
        null
    }

    /** 非流式响应 → 统一响应体。 */
    fun parseResponse(text: String): ProviderResponse {
        val root = runCatching { GatewayJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
            ?: throw UpstreamException(502, text, emptyMap(), null)
        // 个别网关把响应包在 {"response": …} 里；没有 output 时退一层取。
        val response = if (root["output"] != null) root else (root["response"] as? JsonObject) ?: root
        val status = response.field("status")?.lowercase().orEmpty()
        if (status == "failed" || status == "cancelled" || status == "canceled") {
            val message = (response["error"] as? JsonObject)?.field("message")?.takeIf { it.isNotBlank() }
                ?: "上游 Responses 请求失败（status=$status）"
            throw UpstreamException(502, message, emptyMap(), null)
        }
        // 无 status 的错误体（如 401/429 原样透传）按请求错误处理
        root["error"]?.takeIf { it !is JsonNull }?.let { error ->
            val message = (error as? JsonObject)?.field("message")?.takeIf { it.isNotBlank() } ?: text
            throw UpstreamException(400, message, emptyMap(), null)
        }
        val content = StringBuilder()
        val reasoning = StringBuilder()
        val toolCalls = mutableListOf<ToolCall>()
        val output = response["output"] as? JsonArray ?: JsonArray(emptyList())
        for ((index, item) in output.withIndex()) {
            val obj = item as? JsonObject ?: continue
            when (obj.field("type")?.lowercase()) {
                "message" -> (obj["content"] as? JsonArray)?.forEach { part ->
                    val partObj = part as? JsonObject ?: return@forEach
                    when (partObj.field("type")?.lowercase()) {
                        "output_text", "text" -> content.append(partObj.field("text") ?: "")
                        "refusal" -> content.append(partObj.field("refusal") ?: partObj.field("text") ?: "")
                    }
                }
                // message 项的思考正文只认 summary；reasoning 项才允许退到 content
                "reasoning" -> {
                    val body = textBlocksOf(obj["summary"]).ifEmpty { textBlocksOf(obj["content"]) }
                    if (body.isNotEmpty()) {
                        if (reasoning.isNotEmpty()) reasoning.append('\n')
                        reasoning.append(body)
                    }
                }
                "function_call" -> toolCalls += ToolCall(
                    id = callIdOf(obj),
                    name = obj.field("name") ?: "",
                    arguments = obj.field("arguments")?.takeIf { it.isNotEmpty() } ?: "{}",
                    index = index,
                )
                // 自由文本（custom）工具：参数是纯文本，包成 `{"input": …}` 才是合法 chat 参数
                "custom_tool_call" -> toolCalls += ToolCall(
                    id = callIdOf(obj),
                    name = obj.field("name") ?: "",
                    arguments = freeformArgumentsOf(obj),
                    index = index,
                )
            }
        }
        val finish = when {
            status == "incomplete" -> incompleteFinish(response)
            toolCalls.isNotEmpty() -> "tool_calls"
            else -> "stop"
        }
        return ProviderResponse(
            content = content.toString().ifEmpty { null },
            reasoning = reasoning.toString().ifEmpty { null },
            toolCalls = toolCalls,
            finishReason = finish,
            usage = usageOf(response["usage"]),
        )
    }

    /** 调用 id：`call_id` 优先，退到 `id`，都没有则空串（上游用随机兜底，这里不做假配对）。 */
    private fun callIdOf(item: JsonObject): String =
        item.field("call_id")?.takeIf { it.isNotEmpty() }
            ?: item.field("id")?.takeIf { it.isNotEmpty() }
            ?: ""

    /** custom_tool_call 的 `input` → chat 参数：本身是 JSON 对象就照用，否则包成 `{"input": …}`。 */
    private fun freeformArgumentsOf(item: JsonObject): String {
        val raw = item.field("input")?.takeIf { it.isNotEmpty() }
            ?: item.field("arguments")?.takeIf { it.isNotEmpty() }
            ?: ""
        val parsed = runCatching { GatewayJson.parseToJsonElement(raw) }.getOrNull()
        return if (parsed is JsonObject) raw else buildJsonObject { put("input", raw) }.toString()
    }

    /** `incomplete_details.reason` → chat finish_reason（认不出的取值原样带出）。 */
    private fun incompleteFinish(response: JsonObject): String {
        val reason = (response["incomplete_details"] as? JsonObject)?.field("reason").orEmpty()
        return when (reason) {
            "", "max_output_tokens" -> "length"
            "content_filter" -> "content_filter"
            else -> reason
        }
    }

    /**
     * usage：Responses 主形态是 `input_tokens` / `output_tokens` / `total_tokens`，
     * 但兼容实现也常给 chat 形态；缓存明细交给 [UsageFields]（含
     * `input_tokens_details.cached_tokens`）。全 0 / 缺失视为没上报。
     */
    private fun usageOf(element: JsonElement?): ProviderUsage? {
        val obj = element as? JsonObject ?: return null
        val prompt = positiveOf(obj, listOf("input_tokens", "prompt_tokens", "promptTokens", "inputTokens")) ?: 0
        val completion = positiveOf(obj, listOf("output_tokens", "completion_tokens", "completionTokens", "outputTokens")) ?: 0
        if (prompt == 0 && completion == 0) return null
        return ProviderUsage(
            promptTokens = prompt,
            completionTokens = completion,
            totalTokens = positiveOf(obj, listOf("total_tokens", "totalTokens")) ?: (prompt + completion),
            cacheReadTokens = UsageFields.cacheRead(obj),
            cacheCreationTokens = UsageFields.cacheCreation(obj),
        )
    }

    private fun positiveOf(obj: JsonObject, keys: List<String>): Int? =
        keys.firstNotNullOfOrNull { key ->
            (obj[key] as? JsonPrimitive)?.content?.trim()?.toIntOrNull()?.takeIf { it > 0 }
        }

    /** content 字段（字符串或 parts 数组）压平成纯文本；裸字符串块也认。 */
    private fun textOf(element: JsonElement?): String? = when (element) {
        null -> null
        is JsonPrimitive -> element.contentOrNull
        is JsonArray -> element.mapNotNull { part ->
            when (part) {
                is JsonPrimitive -> part.contentOrNull
                is JsonObject -> part.field("text")
                else -> null
            }
        }.joinToString("").ifEmpty { null }
        else -> null
    }

    /** 块数组里各块的 `text` 用换行拼接（`summary` / `content` 共用）。 */
    private fun textBlocksOf(element: JsonElement?): String {
        val array = element as? JsonArray ?: return ""
        return array.mapNotNull { part ->
            when (part) {
                is JsonPrimitive -> part.contentOrNull?.takeIf { it.isNotEmpty() }
                is JsonObject -> part.field("text")?.takeIf { it.isNotEmpty() }
                else -> null
            }
        }.joinToString("\n")
    }

    /** upstream `is_truthy` 同口径：null / false / 0 / 空串为假，其余（含非空对象/数组）为真。 */
    private fun truthy(element: JsonElement?): Boolean = when (element) {
        null -> false
        is JsonPrimitive -> when {
            element.isString -> element.content.isNotEmpty()
            element.booleanOrNull != null -> element.booleanOrNull == true
            else -> (element.content.toDoubleOrNull() ?: 0.0) != 0.0
        }
        else -> true
    }

    /** 逐帧解码 Responses SSE 事件（`event:` 可空，仅 `data:` 也能识别）。 */
    class StreamDecoder {

        private var finished = false

        /** 工具槽位：item.id / call_id / output_index 是同一槽位的别名，不是三次独立调用。 */
        private val slots = mutableListOf<ToolSlot>()
        private val aliases = mutableMapOf<String, Int>()

        private class ToolSlot {
            var callId = ""
            var itemId = ""
            var name = ""
            var declared = false
            var hasArguments = false
            var argumentsDone = false

            /** 未收到工具名称时先保存参数；名称一到就宣告一次并冲刷，不发空名称工具。 */
            val pendingArguments = StringBuilder()
        }

        fun decode(event: String?, data: String): List<ProviderChunk> {
            if (finished || data.isBlank()) return emptyList()
            if (data.trim() == DONE_SENTINEL) return finishStream()
            val root = runCatching { GatewayJson.parseToJsonElement(data) as? JsonObject }.getOrNull()
                ?: return emptyList()
            val type = (event?.takeIf { it.isNotBlank() } ?: root.field("type"))?.lowercase()
                ?: return emptyList()
            return when (type) {
                "response.created" -> emptyList()
                "response.output_text.delta", "response.refusal.delta" -> textChunk(root, reasoning = false)
                "response.reasoning_summary_text.delta", "response.reasoning_text.delta" ->
                    textChunk(root, reasoning = true)
                "response.output_item.added" -> itemAdded(root)
                "response.function_call_arguments.delta" -> argumentsDelta(root, fromInput = false)
                "response.custom_tool_call_input.delta" -> argumentsDelta(root, fromInput = true)
                "response.function_call_arguments.done" -> argumentsSnapshot(root, freeform = false)
                "response.custom_tool_call_input.done" -> argumentsSnapshot(root, freeform = true)
                "response.output_item.done" -> itemDone(root)
                "response.completed", "response.done" -> terminal(root)
                "response.incomplete" -> incomplete(root)
                "response.failed" -> failEvent(root, status = 502)
                "error" -> failEvent(root, status = 400)
                else -> emptyList()
            }
        }

        fun closing(): List<ProviderChunk> = emptyList()

        private fun textChunk(root: JsonObject, reasoning: Boolean): List<ProviderChunk> =
            root.field("delta")?.takeIf { it.isNotEmpty() }?.let {
                listOf(if (reasoning) ProviderChunk.Reasoning(it) else ProviderChunk.Text(it))
            } ?: emptyList()

        private fun itemAdded(event: JsonObject): List<ProviderChunk> {
            val item = event["item"] as? JsonObject ?: return emptyList()
            when (item.field("type")?.lowercase()) {
                "function_call", "custom_tool_call" -> {}
                else -> return emptyList()
            }
            val index = bindSlot(event, item)
            captureIdentity(event, item, index)
            return declareSlot(index)
        }

        private fun itemDone(event: JsonObject): List<ProviderChunk> {
            val item = event["item"] as? JsonObject ?: return emptyList()
            return when (item.field("type")?.lowercase()) {
                // reasoning 项的 encrypted_content 无法用 ProviderChunk 承载（网关还没有
                // 对应的暂存通道），这里忽略而不是把密文当思考文本发给客户端。
                "reasoning" -> emptyList()
                "function_call" -> {
                    val index = bindSlot(event, item)
                    captureIdentity(event, item, index)
                    val declared = declareSlot(index)
                    val raw = item.field("arguments")?.takeIf { it.isNotEmpty() } ?: "{}"
                    declared + pushArguments(index, raw, snapshot = true)
                }
                "custom_tool_call" -> {
                    val index = bindSlot(event, item)
                    captureIdentity(event, item, index)
                    val declared = declareSlot(index)
                    val raw = wrapFreeformInput(item.field("input")?.takeIf { it.isNotEmpty() } ?: "")
                    declared + pushArguments(index, raw, snapshot = true)
                }
                else -> emptyList()
            }
        }

        private fun argumentsDelta(event: JsonObject, fromInput: Boolean): List<ProviderChunk> {
            val delta = event.field("delta")?.takeIf { it.isNotEmpty() }
                ?: (if (fromInput) event.field("input")?.takeIf { it.isNotEmpty() } else null)
                ?: return emptyList()
            val item = event["item"] as? JsonObject ?: event
            val index = bindSlot(event, item)
            captureIdentity(event, item, index)
            return pushArguments(index, delta, snapshot = false)
        }

        private fun argumentsSnapshot(event: JsonObject, freeform: Boolean): List<ProviderChunk> {
            val item = event["item"] as? JsonObject ?: event
            val index = bindSlot(event, item)
            captureIdentity(event, item, index)
            val raw = item.field("arguments")?.takeIf { it.isNotEmpty() }
                ?: event.field("arguments")?.takeIf { it.isNotEmpty() }
                ?: (if (freeform) event.field("input")?.takeIf { it.isNotEmpty() } else null)
                ?: "{}"
            val delta = if (freeform) wrapFreeformInput(raw) else raw
            return pushArguments(index, delta, snapshot = true)
        }

        /**
         * 槽位绑定：优先按 item.id / item_id 查，call_id / output_index 只补别名。
         * 不按「最近的工具」猜并行参数归属；标识互相冲突时直接失败，
         * 避免把参数拼到别的调用上。
         */
        private fun bindSlot(event: JsonObject, item: JsonObject?): Int {
            val keys = mutableListOf<String>()
            fun addKey(key: String) {
                if (key !in keys) keys += key
            }
            listOfNotNull(item, event).forEach { source ->
                source.field("id")?.takeIf { it.isNotEmpty() }?.let { addKey("i:$it") }
                source.field("item_id")?.takeIf { it.isNotEmpty() }?.let { addKey("i:$it") }
                source.field("call_id")?.takeIf { it.isNotEmpty() }?.let { addKey("c:$it") }
                source.field("output_index")?.toIntOrNull()?.let { addKey("o:$it") }
            }
            if (keys.isEmpty()) {
                // 无任何身份：只有一个槽时沿用，否则按新槽处理（与上游兼容模式一致）
                return if (slots.size == 1) 0 else newSlot()
            }
            var found: Int? = null
            for (key in keys) {
                val mapped = aliases[key] ?: continue
                if (found != null && found != mapped) {
                    finished = true
                    throw UpstreamException(
                        502,
                        "上游工具事件的标识相互冲突，已停止输出以免工具参数错配",
                        emptyMap(),
                        null,
                    )
                }
                found = mapped
            }
            val index = found ?: newSlot()
            for (key in keys) aliases[key] = index
            return index
        }

        private fun newSlot(): Int {
            val index = slots.size
            slots += ToolSlot()
            return index
        }

        private fun captureIdentity(event: JsonObject, item: JsonObject, index: Int) {
            val slot = slots[index]
            if (slot.declared) return
            item.field("call_id")?.takeIf { it.isNotEmpty() }?.let { slot.callId = it }
            event.field("call_id")?.takeIf { it.isNotEmpty() }?.let { if (slot.callId.isEmpty()) slot.callId = it }
            item.field("id")?.takeIf { it.isNotEmpty() }?.let { slot.itemId = it }
            event.field("item_id")?.takeIf { it.isNotEmpty() }?.let { if (slot.itemId.isEmpty()) slot.itemId = it }
            item.field("name")?.takeIf { it.isNotEmpty() }?.let { slot.name = it }
        }

        /** 名称首次就绪才输出；后续 added/done 不重复输出 name（Chat 消费方会拼接）。 */
        private fun declareSlot(index: Int): List<ProviderChunk> {
            if (index !in slots.indices) return emptyList()
            val slot = slots[index]
            if (slot.declared || slot.name.isEmpty()) return emptyList()
            slot.declared = true
            val callId = slot.callId.ifEmpty { slot.itemId.ifEmpty { "call_$index" } }
            val pending = slot.pendingArguments.toString()
            slot.pendingArguments.clear()
            val chunks = mutableListOf(
                ProviderChunk.ToolCallDelta(index, callId, slot.name, ""),
            )
            if (pending.isNotEmpty()) chunks += ProviderChunk.ToolCallDelta(index, null, null, pending)
            return chunks
        }

        private fun pushArguments(index: Int, delta: String, snapshot: Boolean): List<ProviderChunk> {
            if (index !in slots.indices || delta.isEmpty()) return emptyList()
            val slot = slots[index]
            if (slot.argumentsDone) return emptyList()
            if (snapshot && slot.hasArguments) {
                // 已经流式收到参数，done 只是同一份快照
                slot.argumentsDone = true
                return emptyList()
            }
            slot.hasArguments = true
            slot.argumentsDone = snapshot
            if (!slot.declared) {
                if (slot.pendingArguments.length + delta.length > MAX_PENDING_ARGUMENTS) {
                    finished = true
                    throw UpstreamException(
                        502,
                        "上游工具参数在缺少名称时超过缓冲上限",
                        emptyMap(),
                        null,
                    )
                }
                slot.pendingArguments.append(delta)
                return emptyList()
            }
            return listOf(ProviderChunk.ToolCallDelta(index, null, null, delta))
        }

        private fun terminal(event: JsonObject): List<ProviderChunk> {
            val response = event["response"] as? JsonObject ?: event
            if (truthyObject(response["error"]) != null || truthyObject(event["error"]) != null) {
                return failEvent(event, status = 502)
            }
            when (response.field("status")?.lowercase()) {
                "failed", "cancelled", "canceled" -> return failEvent(event, status = 502)
                "incomplete" -> return incomplete(event)
            }
            return complete(null, response, event)
        }

        private fun incomplete(event: JsonObject): List<ProviderChunk> {
            if (finished) return emptyList()
            val response = event["response"] as? JsonObject ?: event
            val reason = (response["incomplete_details"] as? JsonObject)?.field("reason").orEmpty()
            val finish = when (reason) {
                "", "max_output_tokens" -> "length"
                "content_filter" -> "content_filter"
                else -> reason
            }
            return complete(finish, response, event)
        }

        private fun complete(
            incompleteReason: String?,
            response: JsonObject,
            event: JsonObject,
        ): List<ProviderChunk> {
            if (finished) return emptyList()
            finished = true
            val chunks = mutableListOf<ProviderChunk>()
            (usageOf(response["usage"]) ?: usageOf(event["usage"]))?.let { chunks += it.asChunk() }
            val reason = incompleteReason ?: if (slots.any { it.declared }) "tool_calls" else "stop"
            chunks += ProviderChunk.Finish(reason)
            return chunks
        }

        /** `[DONE]` 只表示传输结束；若没有显式终态，按兼容模式收尾。 */
        private fun finishStream(): List<ProviderChunk> {
            if (finished) return emptyList()
            finished = true
            return listOf(ProviderChunk.Finish(if (slots.any { it.declared }) "tool_calls" else "stop"))
        }

        private fun failEvent(event: JsonObject, status: Int): List<ProviderChunk> {
            finished = true
            val error = truthyObject(event["error"])
                ?: truthyObject((event["response"] as? JsonObject)?.get("error"))
            val message = error?.field("message")?.takeIf { it.isNotBlank() }
                ?: event.field("message")?.takeIf { it.isNotBlank() }
                ?: if (status == 400) "上游返回错误" else "上游 Responses 流失败"
            throw UpstreamException(status, message, emptyMap(), null)
        }

        private fun truthyObject(element: JsonElement?): JsonObject? {
            val obj = element as? JsonObject ?: return null
            return obj.takeIf { it.isNotEmpty() }
        }

        private fun wrapFreeformInput(raw: String): String = buildJsonObject { put("input", raw) }.toString()
    }

    private const val DONE_SENTINEL = "[DONE]"

    /** 未宣告名称时缓存的工具参数上限（8 MiB，与上游一致）。 */
    private const val MAX_PENDING_ARGUMENTS = 8 * 1024 * 1024
}
