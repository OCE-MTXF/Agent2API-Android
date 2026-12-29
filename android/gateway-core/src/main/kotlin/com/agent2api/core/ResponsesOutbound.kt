package com.agent2api.core

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.util.UUID

/**
 * Responses 协议的**出站**转换（对齐上游 v3.7.6 `core/protocol/responses_outbound.rs` +
 * `responses_outbound/stream.rs`）：
 *
 *  - 请求：[responsesRequestFromChat] 把 Chat Completions 请求体（网关内部枢纽形态）折成
 *    Responses API 请求体；上游恒以 `stream:true` 被请求，非流式下游由收流聚合层处理。
 *  - 响应：[ChatFromResponsesStream] 把上游 Responses SSE 字节流折成标准 Chat SSE 帧
 *    （`choices[].delta` / `finish_reason` / 独立 usage 帧 / `[DONE]`）。
 *
 * 本文件是**自包含**的纯 Kotlin/JVM 模块：不依赖日志、网络、Android API，也不依赖尚未
 * 移植的 `tool_plan` / `native_tool` / `freeform` / `usage` 模块；这些依赖在文件末尾以
 * 私有 helper 的形式按上游语义移植（function 工具 + 原生声明标记的子集），零 unwrap /
 * 零显式 panic。缺口与后续集成点见 `reports/sub-resp-outbound.md`。
 */

// ─── 公共常量（对齐 protocol/mod.rs）────────────────────────────

/** 内部暂存字段前缀（`_wb_`）：出站重新构造请求体时自然不外泄。 */
private const val RO_INTERNAL_FIELD_PREFIX = "_wb_"

/** reasoning `encrypted_content` 的暂存字段（assistant 消息上，值 = 原样的加密串）。 */
private const val RO_FIELD_ENCRYPTED_CONTENT = "_wb_encrypted_content"

/** 原生（服务端执行）工具声明的来源标记。 */
private const val RO_FIELD_NATIVE_TOOL = "_wb_native_tool"
private const val RO_ORIGIN_RESPONSES = "responses"

/** 单行字节上限：与上游 `protocol::RO_MAX_LINE_BYTES` 一致。 */
private const val RO_MAX_LINE_BYTES = 8 * 1024 * 1024

/** 单行超限时折出的错误文案（上游 `RO_LINE_TOO_LONG_MESSAGE`）。 */
private const val RO_LINE_TOO_LONG_MESSAGE = "上游返回的单行数据过大，已中断"

/** 缺少名称时暂存的工具参数上限（上游 8 MiB）。 */
private const val RO_MAX_PENDING_ARGUMENTS_BYTES = 8 * 1024 * 1024

private const val RO_FREEFORM_FIELD = "input"

private val RO_DONE_FRAME: ByteArray = "data: [DONE]\n\n".toByteArray(Charsets.UTF_8)

// ─── 请求：Chat → Responses ─────────────────────────────────

/**
 * Chat Completions 请求体 → Responses 请求体。
 *
 * 逐字段映射（对着上游 `responses::chat_from_responses` 的完整清单反推）：
 *  - `model` 由调用方给出上游真名；
 *  - `messages` → `instructions`（system/developer 消息）+ `input`（message /
 *    function_call / function_call_output 项）；
 *  - `stream` / `max_output_tokens`（← `max_completion_tokens`，退到 `max_tokens`）；
 *  - `temperature` / `top_p` / `service_tier` / `parallel_tool_calls` / `user` / `metadata`；
 *  - `tools`（chat 嵌套 function → Responses 扁平 function；Responses 来源的原生声明原样恢复，
 *    其它原生声明剔除并撤销冲突的 `tool_choice`）；
 *  - `tool_choice`、`response_format` → `text.format`；
 *  - `reasoning_effort` → `reasoning:{effort, summary:"auto"}`；
 *  - `store:false`；`prompt_cache_key` 保留客户端显式值，否则稳定派生。
 *
 * 不支持的 chat 字段（`n` / `logprobs` 等）原样丢弃。缺少 `messages` 数组时抛
 * [GatewayError]（400，文案与上游 `ConvertError` 一致）。
 */
fun responsesRequestFromChat(chat: JsonObject, model: String): JsonObject {
    val messages = chat["messages"] as? JsonArray
        ?: throw GatewayError.badRequest("缺少 messages 数组")
    val instructions = ArrayList<String>()
    val items = ArrayList<JsonElement>()

    for (message in messages) {
        val rawRole = roStringField(message, "role").lowercase()
        val role = when {
            rawRole == "developer" -> "system"
            rawRole.isEmpty() -> "user"
            else -> rawRole
        }
        when (role) {
            "system" -> {
                val text = roContentText(roField(message, "content"))
                if (text.trim().isNotEmpty()) instructions.add(text)
            }
            "tool" -> {
                val output = roToolOutputToResponses(roToolOutputParts(roField(message, "content")))
                items.add(buildJsonObject {
                    put("type", "function_call_output")
                    put("call_id", roStringField(message, "tool_call_id"))
                    put("output", output)
                })
            }
            "assistant" -> roPushAssistantItems(items, message)
            // user 与「认不出的角色」都当 user（与 chat_from_responses 的兜底同一取向）
            else -> {
                val content = roChatContentToResponses(roField(message, "content"), "user")
                items.add(buildJsonObject {
                    put("type", "message")
                    put("role", "user")
                    put("content", content)
                })
            }
        }
    }

    val out = LinkedHashMap<String, JsonElement>()
    out["model"] = JsonPrimitive(model)
    out["input"] = JsonArray(items)
    val stream = roStrictBoolean(roField(chat, "stream")) ?: false
    out["stream"] = JsonPrimitive(stream)

    val joinedInstructions = if (instructions.isEmpty()) null else instructions.joinToString("\n\n")
    if (joinedInstructions != null) out["instructions"] = JsonPrimitive(joinedInstructions)

    // max_output_tokens ← max_completion_tokens，退到 max_tokens；非正数视为没给。
    val maxOutput = listOf("max_completion_tokens", "max_tokens")
        .firstNotNullOfOrNull { key -> roIntegerValue(roField(chat, key))?.takeIf { it > 0 } }
    if (maxOutput != null) out["max_output_tokens"] = JsonPrimitive(maxOutput)

    for (key in listOf("temperature", "top_p", "service_tier", "parallel_tool_calls", "user", "metadata")) {
        val value = roField(chat, key)
        if (value != null && value !is JsonNull) out[key] = value
    }

    // 工具声明：函数工具 → Responses 扁平形态；原生声明只恢复 responses 来源，
    // 跨协议的原生声明剔除并留痕（留痕日志在本纯模块中省略，见报告）。
    val natives = ArrayList<JsonElement>()
    val tools = roField(chat, "tools") as? JsonArray
    if (tools != null) {
        val converted = tools.mapNotNull { roToolToResponses(it, natives) }
        if (converted.isNotEmpty()) out["tools"] = JsonArray(converted)
    }

    val choice = roField(chat, "tool_choice")?.takeIf { roIsTruthy(it) }
    if (choice != null) {
        // 点名的工具被剔除时 tool_choice 一并撤掉，避免上游按「指定工具不存在」整轮 400。
        if (roChoiceConflict(choice, natives) == null) {
            out["tool_choice"] = roToolChoiceToResponses(choice)
        }
    }

    // response_format → text.format（json_schema 的嵌套 → 扁平）
    val format = roField(chat, "response_format")?.takeIf { roIsTruthy(it) }
    if (format != null) {
        out["text"] = buildJsonObject { put("format", roFormatToResponses(format)) }
    }

    // reasoning_effort → reasoning.effort，summary:"auto" 让上游回思考摘要。
    val effort = roStringOrNull(roField(chat, "reasoning_effort"))?.trim()?.takeIf { it.isNotEmpty() }
    if (effort != null) {
        out["reasoning"] = buildJsonObject {
            put("effort", effort)
            put("summary", "auto")
        }
    }

    // store:false：网关无状态，也不许上游存。
    out["store"] = JsonPrimitive(false)

    roResolvePromptCacheKey(chat, joinedInstructions, items)?.let { key ->
        out["prompt_cache_key"] = JsonPrimitive(key)
    }
    return JsonObject(out)
}

/**
 * 为 Responses 出站请求解析或派生稳定的 `prompt_cache_key`。
 *
 * 优先级：
 * 1. 客户端显式传入的非空 `prompt_cache_key`（trim 后保留）；
 * 2. `metadata.user_id` 或 `user` 做 SHA-256 并格式化为 UUID（避免超长被上游拒绝）；
 * 3. `instructions` + 到第一条 `user` 消息为止的 `input` 项做 SHA-256 并格式化为 UUID；
 *    多轮追加历史时前缀不变，key 保持稳定。
 *
 * 第 3 步的 JSON 序列化按 serde_json 默认（`Map` 为 BTreeMap）**按键排序**，与上游
 * 在未启用 `preserve_order` 时的哈希字节口径一致。
 */
private fun roResolvePromptCacheKey(
    chat: JsonObject,
    instructions: String?,
    input: List<JsonElement>,
): String? {
    val explicit = roStringOrNull(roField(chat, "prompt_cache_key"))?.trim()?.takeIf { it.isNotEmpty() }
    if (explicit != null) return explicit

    // 只有 metadata.user_id 缺失或非字符串时才落到 user；空字符串不会触发回退（上游链式语义）。
    val metaStr = roStringOrNull(roPointerValue(chat, "metadata", "user_id"))
    val userStr = roStringOrNull(roField(chat, "user"))
    val identity = (metaStr ?: userStr)?.trim()?.takeIf { it.isNotEmpty() }
    if (identity != null) {
        val digest = roSha256("user:".toByteArray(Charsets.UTF_8) + identity.toByteArray(Charsets.UTF_8))
        return roFormatUuidHex(roHex(digest))
    }

    val digest = MessageDigest.getInstance("SHA-256")
    digest.update((instructions ?: "").toByteArray(Charsets.UTF_8))
    digest.update(byteArrayOf(0))
    for (item in input) {
        digest.update(roCanonicalJson(item).toByteArray(Charsets.UTF_8))
        if (roStringOrNull(roField(item, "role")) == "user") {
            return roFormatUuidHex(roHex(digest.digest()))
        }
    }
    return null
}

/**
 * 一条 assistant 消息 → 零到多个 input 项（顺序：reasoning → message → function_call）。
 *
 * 回程 `chat_from_responses` 按「reasoning 项在前、本轮 assistant 项在后」消费，反向也必须
 * 产出同一形状，多轮历史才能被上游正确读取。
 */
private fun roPushAssistantItems(items: MutableList<JsonElement>, message: JsonElement) {
    val fromField = roStringField(message, "reasoning_content")
    val reasoning = if (fromField.isEmpty()) roStringField(message, "reasoning") else fromField
    // 加密连续性载体（store=false 多轮）恢复进 reasoning 项：与 summary 文本可并存，
    // 只有加密体时 summary 给空数组。不恢复它，Codex / Grok CLI 下一轮就接不上推理链。
    val encrypted = roStringOrNull(roField(message, RO_FIELD_ENCRYPTED_CONTENT))?.takeIf { it.isNotEmpty() }
    if (reasoning.isNotEmpty() || encrypted != null) {
        val summary = if (reasoning.isEmpty()) {
            JsonArray(emptyList())
        } else {
            buildJsonArray {
                add(buildJsonObject {
                    put("type", "summary_text")
                    put("text", reasoning)
                })
            }
        }
        val item = LinkedHashMap<String, JsonElement>()
        item["type"] = JsonPrimitive("reasoning")
        item["id"] = JsonPrimitive(roRandomId("rs"))
        item["summary"] = summary
        if (encrypted != null) item["encrypted_content"] = JsonPrimitive(encrypted)
        items.add(JsonObject(item))
    }

    // 正文：Responses 不需要空的 assistant message（只带工具调用的轮次只发 function_call 项）。
    val text = roContentText(roField(message, "content"))
    if (text.isNotEmpty()) {
        items.add(buildJsonObject {
            put("type", "message")
            put("id", roRandomId("msg"))
            put("role", "assistant")
            put("content", buildJsonArray {
                add(buildJsonObject {
                    put("type", "output_text")
                    put("text", text)
                })
            })
        })
    }

    val calls = roField(message, "tool_calls") as? JsonArray
    if (calls != null) {
        for (call in calls) {
            val rawId = roStringField(call, "id")
            val callId = if (rawId.isEmpty()) roRandomId("call") else rawId
            val name = roStringValue(roPointerValue(call, "function", "name"))
            val rawArguments = roJsonText(roPointerValue(call, "function", "arguments"))
            val arguments = if (rawArguments.isEmpty()) "{}" else rawArguments
            items.add(buildJsonObject {
                put("type", "function_call")
                put("id", roRandomId("fc"))
                put("call_id", callId)
                put("name", name)
                put("arguments", arguments)
            })
        }
    }
}

/**
 * 拆开的工具输出 → Responses 的 `function_call_output.output`。
 *
 * 与入站方向相反：出站这边**不**把图片挪出工具结果 —— Responses 官方 schema 里
 * `output` 本来就是 `String | Array[ResponseInputText | ResponseInputImage | …]`，
 * 图表留在工具结果里才是保真形态。没有图片时保持字符串形态。
 */
private fun roToolOutputToResponses(output: RoToolOutput): JsonElement {
    if (output.images.isEmpty()) return JsonPrimitive(output.text)
    val parts = ArrayList<JsonElement>()
    if (output.text.isNotEmpty()) {
        parts.add(buildJsonObject {
            put("type", "input_text")
            put("text", output.text)
        })
    }
    for (image in output.images) {
        val url = roImageUrlOf(image)
        if (url.isNotEmpty()) {
            parts.add(buildJsonObject {
                put("type", "input_image")
                put("image_url", url)
            })
        }
    }
    if (parts.isEmpty()) return JsonPrimitive(output.text)
    return JsonArray(parts)
}

/**
 * Chat content（字符串或块数组）→ Responses 的 input content。
 *
 *  - 纯文本（字符串 / 全文本块）保持该有的形态（user 可用字符串，assistant 用 output_text 块）；
 *  - 图片块 → `input_image`（url 取 `image_url` 的字符串或 `{url}` 形态）；
 *  - 其余块（音频/文件等）丢弃 —— chat 侧本来就没有来源，透传未知类型会让整条请求 400。
 */
private fun roChatContentToResponses(content: JsonElement?, role: String): JsonElement {
    val textKind = if (role == "assistant") "output_text" else "input_text"
    if (content is JsonPrimitive && content.isString) {
        val text = content.content
        if (role == "assistant") {
            return if (text.isEmpty()) {
                JsonPrimitive("")
            } else {
                buildJsonArray {
                    add(buildJsonObject {
                        put("type", "output_text")
                        put("text", text)
                    })
                }
            }
        }
        return JsonPrimitive(text)
    }
    val parts = roContentParts(content)
    if (parts.isEmpty()) return JsonPrimitive("")
    val out = ArrayList<JsonElement>()
    for (part in parts) {
        if (part is JsonPrimitive && part.isString) {
            out.add(buildJsonObject {
                put("type", textKind)
                put("text", part.content)
            })
            continue
        }
        val kind = roStringField(part, "type").lowercase()
        when {
            kind == "text" || kind == "input_text" || kind == "output_text" -> {
                out.add(buildJsonObject {
                    put("type", textKind)
                    put("text", roStringField(part, "text"))
                })
            }
            (kind == "image_url" || kind == "input_image") && role == "user" -> {
                val url = roImageUrlOf(part)
                if (url.isNotEmpty()) {
                    out.add(buildJsonObject {
                        put("type", "input_image")
                        put("image_url", url)
                    })
                }
            }
            else -> Unit
        }
    }
    if (out.isEmpty()) return JsonPrimitive("")
    return JsonArray(out)
}

/**
 * Chat 工具声明 → Responses 工具声明（扁平）。
 *
 * 原生声明：来源是 Responses 的原样恢复（保真）；其余收进 `natives` 由调用方留痕剔除。
 * 函数声明只认嵌套形态（`{type:"function", function:{…}}`），`parameters` 缺省给空对象
 * schema，`strict` 原样搬运（含显式 null，与上游 `if let Some(strict)` 一致）。
 */
private fun roToolToResponses(tool: JsonElement, natives: MutableList<JsonElement>): JsonElement? {
    if (roIsNativeTool(tool)) {
        if (roOriginOf(tool) == RO_ORIGIN_RESPONSES) return roRestoreNativeTool(tool)
        natives.add(tool)
        return null
    }
    if (!roIsNestedFunction(tool)) return null
    val function = roField(tool, "function") ?: return null
    val name = roStringField(function, "name")
    if (name.isEmpty()) return null

    val out = LinkedHashMap<String, JsonElement>()
    out["type"] = JsonPrimitive("function")
    out["name"] = JsonPrimitive(name)
    val description = roField(function, "description")
    if (description != null && roIsTruthy(description)) out["description"] = description
    val parameters = roField(function, "parameters")
    out["parameters"] = if (parameters != null && roIsTruthy(parameters)) {
        parameters
    } else {
        buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject { })
        }
    }
    if (function is JsonObject && function.containsKey("strict")) {
        out["strict"] = function["strict"] ?: JsonNull
    }
    return JsonObject(out)
}

/**
 * Chat 的 tool_choice → Responses 的 tool_choice
 * （`{type:"function", function:{name}}` → `{type:"function", name}`；字符串原样保留）。
 */
private fun roToolChoiceToResponses(choice: JsonElement): JsonElement {
    if (choice is JsonPrimitive && choice.isString) return choice
    val nested = roStringValue(roPointerValue(choice, "function", "name"))
    val name = if (nested.isEmpty()) roStringField(choice, "name") else nested
    if (name.isEmpty()) return choice
    return buildJsonObject {
        put("type", "function")
        put("name", name)
    }
}

/**
 * Chat 的 `response_format` → Responses 的 `text.format`
 * （`{type:"json_schema", json_schema:{…}}` → `{type:"json_schema", …}`）。
 */
private fun roFormatToResponses(format: JsonElement): JsonElement {
    val kind = roStringField(format, "type")
    if (kind != "json_schema") return format
    val out = LinkedHashMap<String, JsonElement>()
    out["type"] = JsonPrimitive("json_schema")
    val schema = roField(format, "json_schema") as? JsonObject
    if (schema != null) {
        for (key in listOf("name", "description", "schema", "strict")) {
            val value = schema[key]
            if (value != null && value !is JsonNull) out[key] = value
        }
    }
    return JsonObject(out)
}

// ─── 响应：Responses SSE → Chat SSE（流式）────────────────────

/**
 * 上游 Responses SSE 字节流 → 标准 Chat SSE 字节流。
 *
 * 输出继续使用 `choices[].delta`、`finish_reason`、独立 usage 帧与 `[DONE]`，形状与上游
 * `chat_frame` 一致（`data: <JSON>\n\n`，无 `event:` 行）。每个 `push` / `finish` 返回本次
 * 新产出的完整帧字节列表，按顺序拼接即得下游 SSE 字节流。
 *
 * @param model 下游 chunk 里的 model 字段。
 * @param strict 严格模式（`new_strict`）：要求明确终态、事件类型与对象 JSON；兼容模式
 *   （默认 `new`）保留坏的 JSON 跳过、EOF 按 stop 兜底等历史行为。
 * @param createdSeconds chunk 的 `created` 字段（秒）；默认当前时间，测试可注入固定值。
 */
class ChatFromResponsesStream(
    private val model: String,
    private val strict: Boolean = false,
    createdSeconds: Long = System.currentTimeMillis() / 1000,
) {
    private var buffer = RoSseLineBuffer()
    private var id: String = ""
    private val created: Long = createdSeconds
    private var started: Boolean = false
    private var finished: Boolean = false
    private val tools = ArrayList<RoToolSlot>()
    private val toolAliases = HashMap<RoToolKeyBox, Int>()
    private var usage: JsonObject? = null

    /** 正常终态或错误终态之后都为 true；包装层据此及时关闭仍未断开的上游。 */
    val isFinished: Boolean
        get() = finished

    /**
     * 吃入一段上游字节，返回本次产出的完整 Chat SSE 帧。
     * 流已结束后之后的字节不再产出任何帧。
     */
    fun push(chunk: ByteArray): List<ByteArray> {
        if (finished) return emptyList()
        val payloads = buffer.push(chunk)
        val out = consumePayloads(payloads)
        // 单行超过上限：滞留的半行已被行缓冲丢弃，这条流不可能再完整。兼容模式在 EOF 按
        // stop 兜底是给「上游没发完」的流的；一条已知残缺的流不能被报成成功的补全。
        // 严格模式不动：它本来就在 EOF 按「完成事件到达前结束」报错。
        if (!strict && buffer.overflowed()) {
            out.addAll(failMessage(RO_LINE_TOO_LONG_MESSAGE))
        }
        return out
    }

    /** 字符串便捷入口（UTF-8 编码后走 [push]）。 */
    fun push(chunk: String): List<ByteArray> = push(chunk.toByteArray(Charsets.UTF_8))

    /**
     * 冲刷最后一行。严格模式在没有明确终态时输出错误，而不是 stop/tool_calls；
     * 兼容模式在 EOF 用成功收尾兜底。
     */
    fun finish(): List<ByteArray> {
        if (finished) return emptyList()
        val payloads = buffer.finish()
        val out = consumePayloads(payloads)
        if (!finished) out.addAll(endStream())
        return out
    }

    private fun consumePayloads(payloads: List<String?>): MutableList<ByteArray> {
        val out = ArrayList<ByteArray>()
        for (payload in payloads) {
            if (finished) break
            if (payload == null) {
                // [DONE] 只表示传输结束，不能代替 Responses 的完成事件。
                out.addAll(endStream())
                continue
            }
            val value = roParseJsonOrNull(payload)
            when {
                value == null -> if (strict) out.addAll(failMessage("上游 Responses 流包含无效 JSON 事件"))
                !strict || value is JsonObject -> out.addAll(consume(value))
                else -> out.addAll(failMessage("上游 Responses 流包含无效 JSON 事件"))
            }
        }
        return out
    }

    private fun endStream(): List<ByteArray> =
        if (strict) {
            failMessage("上游 Responses 流在完成事件到达前结束，回复可能不完整")
        } else {
            complete(null)
        }

    private fun consume(event: JsonElement): List<ByteArray> {
        if (finished) return emptyList()
        val topUsage = roField(event, "usage") as? JsonObject
        val responseUsage = roPointerValue(event, "response", "usage") as? JsonObject
        val nextUsage = topUsage ?: responseUsage
        if (nextUsage != null) usage = nextUsage

        val rawType = roStringOrNull(roField(event, "type"))
        if (strict && (rawType == null || rawType.isEmpty())) {
            return failMessage("上游 Responses 事件缺少类型，无法确认响应状态")
        }
        val kind = roStringField(event, "type").lowercase()
        return when (kind) {
            "response.created" -> {
                val createdId = roStringOrNull(roPointerValue(event, "response", "id"))?.takeIf { it.isNotEmpty() }
                if (createdId != null) id = createdId
                start()
            }
            "response.output_text.delta", "response.refusal.delta" -> textDelta(event, "content")
            "response.reasoning_summary_text.delta", "response.reasoning_text.delta" ->
                textDelta(event, "reasoning_content")
            "response.output_item.added" -> {
                val item = roField(event, "item") ?: JsonNull
                val itemType = roStringField(item, "type").lowercase()
                if (itemType == "function_call" || itemType == "custom_tool_call") {
                    toolEvent(event, item, null)
                } else {
                    emptyList()
                }
            }
            "response.function_call_arguments.delta" -> {
                val delta = roStringField(event, "delta")
                if (delta.isEmpty()) emptyList() else toolEvent(event, event, delta to false)
            }
            "response.custom_tool_call_input.delta" -> {
                // 自由文本增量沿用原逻辑；完整 JSON 包壳只用于从未收到增量的 done。
                val delta = roJsonText(roField(event, "delta") ?: roField(event, "input"))
                if (delta.isEmpty()) emptyList() else toolEvent(event, event, delta to false)
            }
            "response.function_call_arguments.done" ->
                toolEvent(event, event, roFunctionArguments(event) to true)
            "response.custom_tool_call_input.done" ->
                toolEvent(event, event, roWrapFreeformInput(roJsonText(roField(event, "input"))) to true)
            "response.output_item.done" -> itemDone(event)
            "error", "response.failed" -> fail(event)
            "response.completed", "response.done" -> terminal(event)
            "response.incomplete" -> incomplete(event)
            else -> emptyList()
        }
    }

    private fun textDelta(event: JsonElement, targetField: String): List<ByteArray> {
        val text = roStringOrNull(roField(event, "delta"))?.takeIf { it.isNotEmpty() } ?: return emptyList()
        val out = ArrayList(start())
        out.add(deltaFrame(buildJsonObject { put(targetField, text) }))
        return out
    }

    private fun itemDone(event: JsonElement): List<ByteArray> {
        val item = roField(event, "item") ?: JsonNull
        return when (roStringField(item, "type").lowercase()) {
            "reasoning" -> {
                val encrypted = roStringOrNull(roField(item, "encrypted_content"))?.takeIf { it.isNotEmpty() }
                    ?: return emptyList()
                val out = ArrayList(start())
                // 只传回上游真实密文，不从摘要、item id 或其他提供商签名构造替代物。
                out.add(deltaFrame(buildJsonObject { put(RO_FIELD_ENCRYPTED_CONTENT, encrypted) }))
                out
            }
            "function_call" -> toolEvent(event, item, roFunctionArguments(item) to true)
            "custom_tool_call" -> toolEvent(
                event,
                item,
                roWrapFreeformInput(roJsonText(roField(item, "input"))) to true,
            )
            else -> emptyList()
        }
    }

    private fun terminal(event: JsonElement): List<ByteArray> {
        if (strict) {
            // response.done 是兼容终态别名，但其中的 failed/incomplete 不能被当 completed。
            val response = roField(event, "response")
            if (response != null && response !is JsonObject) {
                return failMessage("上游 Responses 终态载荷无效")
            }
            val responseError = roPointerValue(event, "response", "error")
            val topError = roField(event, "error")
            if ((responseError != null && roIsTruthy(responseError)) ||
                (topError != null && roIsTruthy(topError))
            ) {
                return fail(event)
            }
            when (val status = roPointerValue(event, "response", "status")) {
                null -> Unit
                is JsonPrimitive -> {
                    if (!status.isString) return failMessage("上游 Responses 终态没有确认回复已完成")
                    when (status.content) {
                        "failed", "cancelled", "canceled" -> return fail(event)
                        "incomplete" -> return incomplete(event)
                        "completed" -> Unit
                        else -> return failMessage("上游 Responses 终态没有确认回复已完成")
                    }
                }
                else -> return failMessage("上游 Responses 终态没有确认回复已完成")
            }
        }
        return complete(null)
    }

    private fun incomplete(event: JsonElement): List<ByteArray> {
        val topReason = roPointerValue(event, "response", "incomplete_details", "reason")
        val flatReason = roPointerValue(event, "incomplete_details", "reason")
        val reason = if (topReason != null) {
            roStringValue(topReason)
        } else {
            flatReason?.let { roStringValue(it) } ?: ""
        }
        return when (reason) {
            "max_output_tokens" -> complete("length")
            "content_filter" -> complete("content_filter")
            else -> when {
                strict -> failMessage("上游 Responses 未完成，未提供可识别的截断原因")
                // 老的宽松出口保留非标准 reason 与缺省 length 的兼容语义。
                reason.isEmpty() -> complete("length")
                else -> complete(reason)
            }
        }
    }

    private fun start(): List<ByteArray> {
        if (started) return emptyList()
        started = true
        if (id.isEmpty()) id = roRandomId("chatcmpl")
        return listOf(deltaFrame(buildJsonObject {
            put("role", "assistant")
            put("content", "")
        }))
    }

    private fun toolEvent(
        event: JsonElement,
        item: JsonElement,
        arguments: Pair<String, Boolean>?,
    ): List<ByteArray> {
        val index = when (val bound = bindTool(event, item)) {
            is BindResult.Bound -> bound.index
            is BindResult.Rejected -> return failMessage(bound.message)
        }
        val out = ArrayList(start())
        out.addAll(declareTool(index, false))
        if (arguments != null) {
            out.addAll(pushArguments(index, arguments.first, arguments.second))
        }
        return out
    }

    /**
     * 优先用 item.id / event.item_id 查槽；call_id / output_index 只给它补别名。
     * 不按「最近的工具」猜并行参数归属，也不把三种键的字面值混在一个命名空间。
     */
    private fun bindTool(event: JsonElement, item: JsonElement): BindResult {
        val keys = ArrayList(roToolKeys(event, item))
        if (keys.isEmpty()) {
            if (tools.size == 1) {
                keys.add(RoToolKeyBox.Anonymous)
            } else if (strict) {
                return BindResult.Rejected("上游工具事件缺少可配对的调用标识")
            } else {
                keys.add(RoToolKeyBox.Anonymous)
            }
        }
        var found: Int? = null
        for (key in keys) {
            val index = toolAliases[key] ?: continue
            val current = found
            if (current != null && current != index) {
                return BindResult.Rejected("上游工具事件的标识相互冲突，已停止输出以免工具参数错配")
            }
            found = index
        }
        val index: Int = found ?: if (keys.size == 1 && keys[0] == RoToolKeyBox.Anonymous && tools.size == 1) {
            0
        } else {
            val next = tools.size
            tools.add(RoToolSlot())
            next
        }
        for (key in keys) toolAliases[key] = index
        val slot = tools.getOrNull(index) ?: return BindResult.Rejected("上游工具槽位状态异常")
        if (!slot.declared) {
            val callId = roStringOrNull(roField(item, "call_id"))?.takeIf { it.isNotEmpty() }
                ?: roStringOrNull(roField(event, "call_id"))?.takeIf { it.isNotEmpty() }
                ?: ""
            if (callId.isNotEmpty()) slot.callId = callId
            val eventItem = roField(event, "item")
            val itemId = roStringOrNull(roField(eventItem, "id"))?.takeIf { it.isNotEmpty() }
                ?: roStringOrNull(roField(event, "item_id"))?.takeIf { it.isNotEmpty() }
                ?: ""
            if (itemId.isNotEmpty()) slot.itemId = itemId
            val name = roStringField(item, "name")
            if (name.isNotEmpty()) slot.name = name
        }
        return BindResult.Bound(index)
    }

    /** 名称首次就绪才输出；后续 added/done 不重复输出 name（Chat 消费方会拼接）。 */
    private fun declareTool(index: Int, legacyFallback: Boolean): List<ByteArray> {
        val slot = tools.getOrNull(index) ?: return emptyList()
        if (slot.declared || (slot.name.isEmpty() && !legacyFallback)) return emptyList()
        slot.declared = true
        val callId = slot.callId.ifEmpty { slot.itemId.ifEmpty { roRandomId("call") } }
        val name = slot.name
        val pending = slot.pendingArguments
        slot.pendingArguments = ""
        val out = ArrayList<ByteArray>()
        out.add(deltaFrame(buildJsonObject {
            put("tool_calls", buildJsonArray {
                add(buildJsonObject {
                    put("index", index)
                    put("id", callId)
                    put("type", "function")
                    put("function", buildJsonObject {
                        put("name", name)
                        put("arguments", "")
                    })
                })
            })
        }))
        if (pending.isNotEmpty()) out.add(argumentsFrame(index, pending))
        return out
    }

    private fun pushArguments(index: Int, delta: String, snapshot: Boolean): List<ByteArray> {
        val slot = tools.getOrNull(index) ?: return emptyList()
        if (slot.argumentsDone || delta.isEmpty()) return emptyList()
        if (snapshot && slot.hasArguments) {
            slot.argumentsDone = true
            return emptyList()
        }
        slot.hasArguments = true
        slot.argumentsDone = snapshot
        if (!slot.declared) {
            val total = roUtf8Size(slot.pendingArguments).toLong() + roUtf8Size(delta).toLong()
            if (total > RO_MAX_PENDING_ARGUMENTS_BYTES) {
                return failMessage("上游工具参数在缺少名称时超过缓冲上限")
            }
            slot.pendingArguments += delta
            return emptyList()
        }
        return listOf(argumentsFrame(index, delta))
    }

    private fun complete(incompleteReason: String?): List<ByteArray> {
        if (finished) return emptyList()
        if (strict && incompleteReason == null && tools.any { !it.declared }) {
            return failMessage("上游 Responses 工具调用缺少名称，未将不完整工具调用作为成功结果")
        }
        val out = ArrayList<ByteArray>()
        out.addAll(start())
        if (!strict) {
            // 缺声明的旧上游仍可在 EOF 用原有空名称兜底；严格入口绝不这样做。
            for (index in tools.indices) out.addAll(declareTool(index, true))
        }
        finished = true
        buffer = RoSseLineBuffer()
        val finishReason = incompleteReason ?: if (tools.isEmpty()) "stop" else "tool_calls"
        out.add(finishFrame(finishReason))
        val currentUsage = usage
        usage = null
        if (currentUsage != null) {
            out.add(roChatFrame(buildJsonObject {
                put("id", id)
                put("object", "chat.completion.chunk")
                put("created", created)
                put("model", model)
                put("choices", JsonArray(emptyList()))
                put("usage", roNormalizeChatUsage(currentUsage))
            }))
        }
        out.add(RO_DONE_FRAME)
        return out
    }

    private fun fail(event: JsonElement): List<ByteArray> {
        val topError = roField(event, "error")
        val responseError = roPointerValue(event, "response", "error")
        val error = when {
            topError != null && roIsTruthy(topError) -> topError
            responseError != null && roIsTruthy(responseError) -> responseError
            else -> null
        }
        val message = when {
            error != null -> {
                val text = roStringField(error, "message")
                if (text.isEmpty()) roStringValue(error) else text
            }
            strict -> roStringOrNull(roField(event, "message")) ?: "上游 Responses 返回失败或取消终态"
            else -> roStringValue(event)
        }
        return failMessage(if (message.trim().isEmpty()) "上游流式返回错误" else message)
    }

    private fun failMessage(message: String): List<ByteArray> {
        if (finished) return emptyList()
        finished = true
        buffer = RoSseLineBuffer()
        tools.clear()
        toolAliases.clear()
        usage = null
        return listOf(
            roChatFrame(buildJsonObject {
                put("error", buildJsonObject {
                    put("message", message)
                    put("type", "upstream_error")
                })
            }),
            RO_DONE_FRAME,
        )
    }

    private fun deltaFrame(delta: JsonElement): ByteArray = roChatFrame(buildJsonObject {
        put("id", id)
        put("object", "chat.completion.chunk")
        put("created", created)
        put("model", model)
        put("choices", buildJsonArray {
            add(buildJsonObject {
                put("index", 0)
                put("delta", delta)
                put("finish_reason", JsonNull)
            })
        })
    })

    private fun argumentsFrame(index: Int, arguments: String): ByteArray = deltaFrame(buildJsonObject {
        put("tool_calls", buildJsonArray {
            add(buildJsonObject {
                put("index", index)
                put("function", buildJsonObject { put("arguments", arguments) })
            })
        })
    })

    private fun finishFrame(finishReason: String): ByteArray = roChatFrame(buildJsonObject {
        put("id", id)
        put("object", "chat.completion.chunk")
        put("created", created)
        put("model", model)
        put("choices", buildJsonArray {
            add(buildJsonObject {
                put("index", 0)
                put("delta", buildJsonObject { })
                put("finish_reason", finishReason)
            })
        })
    })

    private sealed interface BindResult {
        data class Bound(val index: Int) : BindResult
        data class Rejected(val message: String) : BindResult
    }
}

// 把四种键放在一个密封类里，避免三种键的字面值混用。
private sealed class RoToolKeyBox {
    data class Item(val id: String) : RoToolKeyBox()
    data class Call(val id: String) : RoToolKeyBox()
    data class Output(val index: ULong) : RoToolKeyBox()
    data object Anonymous : RoToolKeyBox()
}

private class RoToolSlot {
    var callId: String = ""
    var itemId: String = ""
    var name: String = ""
    var declared: Boolean = false
    var hasArguments: Boolean = false
    var argumentsDone: Boolean = false

    /** 未收到工具名称时先保存参数；名称一到就宣告一次并冲刷，不发空名称工具。 */
    var pendingArguments: String = ""
}

private fun roFunctionArguments(item: JsonElement): String {
    val raw = roJsonText(roField(item, "arguments"))
    return if (raw.isEmpty()) "{}" else raw
}

/**
 * added/done 的 item.id 与 delta 的 event.item_id 共用 Item 命名空间。
 * 每一帧出现的全部身份都绑定同一槽，因此仅 call_id/output_index 的变体也能续接。
 */
private fun roToolKeys(event: JsonElement, item: JsonElement): List<RoToolKeyBox> {
    val keys = ArrayList<RoToolKeyBox>()
    val itemIds = listOf(
        roStringOrNull(roPointerValue(event, "item", "id")),
        roStringOrNull(roField(event, "item_id")),
    )
    for (id in itemIds) {
        if (!id.isNullOrEmpty()) keys.add(RoToolKeyBox.Item(id))
    }
    val callIds = listOf(
        roStringOrNull(roField(item, "call_id")),
        roStringOrNull(roField(event, "call_id")),
    )
    for (id in callIds) {
        if (!id.isNullOrEmpty()) {
            val key = RoToolKeyBox.Call(id)
            if (key !in keys) keys.add(key)
        }
    }
    val outputIndexes = listOf(
        roOutputIndex(roField(event, "output_index")),
        roOutputIndex(roField(item, "output_index")),
    )
    for (index in outputIndexes) {
        if (index != null) {
            val key = RoToolKeyBox.Output(index)
            if (key !in keys) keys.add(key)
        }
    }
    return keys
}

private fun roOutputIndex(value: JsonElement?): ULong? {
    val primitive = value as? JsonPrimitive ?: return null
    if (primitive is JsonNull) return null
    return primitive.content.toULongOrNull()
}

// ─── 私有 helper：JSON / 值语义（对齐 protocol/mod.rs）──────────

/** 对象成员；缺失或非对象返回 null（与 serde `Value::get` 的 `Option` 对齐）。 */
private fun roField(element: JsonElement?, key: String): JsonElement? = (element as? JsonObject)?.get(key)

private fun roPointerValue(element: JsonElement?, vararg keys: String): JsonElement? {
    var current: JsonElement? = element
    for (key in keys) {
        current = (current as? JsonObject)?.get(key) ?: return null
    }
    return current
}

private fun roStringOrNull(element: JsonElement?): String? {
    val primitive = element as? JsonPrimitive ?: return null
    return if (primitive.isString) primitive.content else null
}

/** JS 的 `String(value)`：非字符串也照转（null → 空串）。 */
private fun roStringValue(element: JsonElement?): String = when (element) {
    null, JsonNull -> ""
    is JsonPrimitive -> if (element.isString) element.content else element.toString()
    else -> element.toString()
}

/** 取一个对象成员并转成字符串（缺失 → 空串）。 */
private fun roStringField(element: JsonElement?, key: String): String = roStringValue(roField(element, key))

/** JS 的 `roJsonText(value)`：字符串原样返回，其余 JSON 序列化；null → 空串。 */
private fun roJsonText(element: JsonElement?): String = when (element) {
    null, JsonNull -> ""
    is JsonPrimitive -> if (element.isString) element.content else element.toString()
    else -> element.toString()
}

/** JS 真值判定（`Boolean(x)`）：null / false / 0 / 空串为假，对象与数组恒真。 */
private fun roIsTruthy(element: JsonElement?): Boolean = when (element) {
    null, JsonNull -> false
    is JsonPrimitive -> if (element.isString) {
        element.content.isNotEmpty()
    } else {
        when (element.content) {
            "true" -> true
            "false" -> false
            else -> element.content.toDoubleOrNull()?.let { it != 0.0 } ?: false
        }
    }
    is JsonArray, is JsonObject -> true
}

/** 仅接受 JSON 布尔（字符串 "true" / 数字不算），对齐 serde `as_bool`。 */
private fun roStrictBoolean(element: JsonElement?): Boolean? {
    val primitive = element as? JsonPrimitive ?: return null
    if (primitive is JsonNull || primitive.isString) return null
    return when (primitive.content) {
        "true" -> true
        "false" -> false
        else -> null
    }
}

/** 仅接受 JSON 整数，对齐 serde `as_i64`（字符串与小数不算）。 */
private fun roIntegerValue(element: JsonElement?): Long? {
    val primitive = element as? JsonPrimitive ?: return null
    if (primitive is JsonNull || primitive.isString) return null
    return primitive.content.toLongOrNull()
}

private fun roContentParts(content: JsonElement?): List<JsonElement> =
    (content as? JsonArray)?.toList() ?: emptyList()

/** 从内容块数组里抽出纯文本（只认 text 类块）；字符串直接返回。 */
private fun roContentText(content: JsonElement?): String = when (content) {
    is JsonPrimitive -> if (content.isString) content.content else ""
    is JsonArray -> {
        val out = StringBuilder()
        for (part in content) {
            if (part is JsonPrimitive && part.isString) {
                out.append(part.content)
                continue
            }
            val kind = roStringField(part, "type").lowercase()
            if (kind == "text" || kind == "input_text" || kind == "output_text") {
                out.append(roStringField(part, "text"))
            }
        }
        out.toString()
    }
    else -> ""
}

/** 图片块的 url（`image_url` 可以是字符串或 `{url}` 对象）。 */
private fun roImageUrlOf(part: JsonElement): String {
    val withKey = part as? JsonObject
    val source: JsonElement? = if (withKey != null && withKey.containsKey("image_url")) withKey["image_url"] else part
    return when (source) {
        is JsonPrimitive -> if (source.isString) source.content else roStringField(source, "url")
        else -> roStringField(source, "url")
    }
}

private fun roRandomId(prefix: String): String = prefix + "_" + UUID.randomUUID().toString().replace("-", "")

private fun roParseJsonOrNull(data: String): JsonElement? = try {
    GatewayJson.parseToJsonElement(data)
} catch (_: SerializationException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

private fun roUtf8Size(text: String): Int = text.toByteArray(Charsets.UTF_8).size

private fun roSha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

private fun roHex(bytes: ByteArray): String {
    val out = StringBuilder(bytes.size * 2)
    for (byte in bytes) {
        val value = byte.toInt() and 0xFF
        out.append("0123456789abcdef"[value ushr 4])
        out.append("0123456789abcdef"[value and 0x0F])
    }
    return out.toString()
}

private fun roFormatUuidHex(hashHex: String): String =
    "${hashHex.substring(0, 8)}-${hashHex.substring(8, 12)}-${hashHex.substring(12, 16)}-" +
        "${hashHex.substring(16, 20)}-${hashHex.substring(20, 32)}"

/**
 * serde_json 默认（未启用 `preserve_order`）的紧凑序列化：对象键按字典序排序，
 * 其余与 `JsonElement.toString()` 一致。`prompt_cache_key` 的哈希必须用这份字节口径
 * 才能与上游 Rust 实现产出同一个 UUID。
 */
private fun roCanonicalJson(element: JsonElement): String = when (element) {
    is JsonObject -> element.keys.sorted().joinToString(",", "{", "}") { key ->
        JsonPrimitive(key).toString() + ":" + roCanonicalJson(element.getValue(key))
    }
    is JsonArray -> element.joinToString(",", "[", "]") { roCanonicalJson(it) }
    else -> element.toString()
}

// ─── 私有 helper：tool_plan / native_tool / freeform 子集 ────────

/** `tool_plan::is_nested_function`：type 为 function 且带 `function` 成员（含显式 null）。 */
private fun roIsNestedFunction(tool: JsonElement): Boolean {
    if (!roStringField(tool, "type").equals("function", ignoreCase = true)) return false
    return (tool as? JsonObject)?.containsKey("function") == true
}

/** `native_tool::origin_of`：读取 `_wb_native_tool` 来源标记（空串视为无来源）。 */
private fun roOriginOf(tool: JsonElement): String? =
    roStringOrNull(roField(tool, RO_FIELD_NATIVE_TOOL))?.takeIf { it.trim().isNotEmpty() }

/**
 * `native_tool::is_native` 子集：带来源标记，或字符串简写（`tools:["web_search"]`），
 * 或 `type` 存在且不是 function。
 */
private fun roIsNativeTool(tool: JsonElement): Boolean {
    if (roOriginOf(tool) != null) return true
    if (tool is JsonPrimitive) return tool.isString
    val kind = roStringField(tool, "type")
    return kind.isNotEmpty() && !kind.equals("function", ignoreCase = true)
}

/** `native_tool::restore`：去掉本对象上的 `_wb_` 前缀字段，其余逐字保留（浅层）。 */
private fun roRestoreNativeTool(tool: JsonElement): JsonElement {
    val obj = tool as? JsonObject ?: return tool
    val out = LinkedHashMap<String, JsonElement>()
    for ((key, value) in obj) {
        if (!key.startsWith(RO_INTERNAL_FIELD_PREFIX)) out[key] = value
    }
    return JsonObject(out)
}

private fun roIsNativeChoice(choice: JsonElement): Boolean {
    if (choice is JsonPrimitive && choice.isString) return false
    val kind = roStringField(choice, "type").lowercase()
    return kind.isNotEmpty() && kind !in setOf("function", "auto", "none", "required")
}

private fun roChoiceTarget(choice: JsonElement): String? {
    val primitive = choice as? JsonPrimitive
    if (primitive != null && primitive.isString) {
        val text = primitive.content.trim()
        if (text.isEmpty() || text.lowercase() in setOf("auto", "none", "required")) return null
        return text
    }
    val nested = roStringValue(roPointerValue(choice, "function", "name"))
    if (nested.trim().isNotEmpty()) return nested
    val flat = roStringField(choice, "name")
    return if (flat.isEmpty()) null else flat
}

private fun roNativeNameOf(tool: JsonElement): String {
    val name = roStringField(tool, "name")
    if (name.isNotEmpty()) return name
    if (tool is JsonPrimitive && tool.isString) return tool.content.trim()
    return roStringField(tool, "type")
}

/**
 * `native_tool::choice_conflict`：tool_choice 本身指向原生工具，或点名了本次被剔除的工具
 * 时返回原因（调用方据此撤掉 tool_choice）。没有冲突返回 null。
 */
private fun roChoiceConflict(choice: JsonElement, dropped: List<JsonElement>): String? {
    if (roIsNativeChoice(choice)) {
        val kind = roStringField(choice, "type")
        return "它本身指向原生工具（type=$kind）"
    }
    val name = roChoiceTarget(choice) ?: return null
    return if (dropped.any { roNativeNameOf(it) == name }) {
        "它点名的「$name」是本次被剔除的原生工具"
    } else {
        null
    }
}

/** `freeform::wrap_freeform_input`：Responses 的裸 `input` → Chat 的 `arguments` JSON。 */
private fun roWrapFreeformInput(input: String): String =
    buildJsonObject { put(RO_FREEFORM_FIELD, input) }.toString()

// ─── 私有 helper：工具输出拆分（对齐 responses.rs）──────────────

private class RoToolOutput(val text: String, val images: List<JsonElement>)

private fun roTextOnly(text: String): RoToolOutput = RoToolOutput(text, emptyList())

private fun roIsImagePart(part: JsonElement): Boolean {
    val kind = roStringField(part, "type").lowercase()
    return kind == "input_image" || kind == "image_url"
}

/**
 * 工具输出 → 文本 + 图片块（`responses::tool_output_parts`）。
 *
 * 文本与图片分开提取：图片块留在工具结果里（出站方向不搬消息），取不到 url 的图片剔除；
 * 一个块都认不出时保持原来的 JSON 拍平兜底，免得整段输出凭空消失。
 */
private fun roToolOutputParts(output: JsonElement?): RoToolOutput {
    if (output == null) return roTextOnly("(empty)")
    return when (output) {
        is JsonPrimitive -> when {
            output is JsonNull -> roTextOnly("(empty)")
            output.isString -> if (output.content.isEmpty()) roTextOnly("(empty)") else roTextOnly(output.content)
            else -> roTextOnly(roJsonText(output))
        }
        is JsonArray -> {
            val images = output.filter { roIsImagePart(it) && roImageUrlOf(it).isNotEmpty() }
            val text = roContentText(output)
            if (text.isEmpty() && images.isEmpty()) {
                roTextOnly(roJsonText(output))
            } else {
                RoToolOutput(text, images)
            }
        }
        else -> roTextOnly(roJsonText(output))
    }
}

// ─── 私有 helper：usage 归一（对齐 usage.rs 的 Chat 口径子集）────

private val RO_PROMPT_KEYS = listOf("prompt_tokens", "input_tokens", "promptTokens", "inputTokens")
private val RO_COMPLETION_KEYS = listOf("completion_tokens", "output_tokens", "completionTokens", "outputTokens")
private val RO_TOTAL_KEYS = listOf("total_tokens", "totalTokens")
private val RO_CACHE_CONTAINERS = listOf("prompt_tokens_details", "input_tokens_details")
private val RO_CACHE_READ_KEYS = listOf(
    "cached_tokens",
    "cached_input_tokens",
    "cache_read_tokens",
    "cache_read_input_tokens",
    "cacheReadTokens",
    "cacheReadInputTokens",
    "cachedInputTokens",
    "prompt_cache_hit_tokens",
    "prompt_tokens_details.cached_tokens",
)
private val RO_CACHE_CREATION_KEYS = listOf(
    "cache_creation_input_tokens",
    "cache_creation_tokens",
    "cache_write_tokens",
    "cached_creation_tokens",
    "cache_write_input_tokens",
    "cacheCreationInputTokens",
    "cacheCreationTokens",
    "cacheWriteTokens",
    "cacheWriteInputTokens",
)

private fun roFiniteCount(number: Double): Long? =
    if (number.isFinite() && number >= 0.0) number.toLong() else null

private fun roTokenCount(value: JsonElement?): Long? {
    val primitive = value as? JsonPrimitive ?: return null
    if (primitive is JsonNull) return null
    val text = primitive.content.trim()
    if (primitive.isString) {
        return text.toLongOrNull()?.takeIf { it >= 0 } ?: text.toDoubleOrNull()?.let { roFiniteCount(it) }
    }
    return text.toLongOrNull()?.takeIf { it >= 0 } ?: text.toDoubleOrNull()?.let { roFiniteCount(it) }
}

private fun roPreferredCount(values: List<Long?>): Long? {
    var zero: Long? = null
    for (value in values) {
        if (value == null) continue
        if (value > 0) return value
        zero = 0L
    }
    return zero
}

private fun roFirstCount(obj: JsonObject, keys: List<String>): Long? =
    roPreferredCount(keys.map { roTokenCount(obj[it]) })

private fun roCacheCount(obj: JsonObject, keys: List<String>): Long? {
    val nested = RO_CACHE_CONTAINERS.map { container ->
        (obj[container] as? JsonObject)?.let { roFirstCount(it, keys) }
    }
    return roPreferredCount(nested + roFirstCount(obj, keys))
}

private fun roCreationBreakdown(obj: JsonObject): Long? {
    val details = obj["cache_creation"] as? JsonObject ?: return null
    val short = roTokenCount(details["ephemeral_5m_input_tokens"])
    val long = roTokenCount(details["ephemeral_1h_input_tokens"])
    if (short == null && long == null) return null
    return (short ?: 0L) + (long ?: 0L)
}

private fun roSetCount(target: MutableMap<String, JsonElement>, key: String, count: Long?) {
    if (count == null) return
    val value = JsonPrimitive(count)
    if (target[key] == value) return
    target[key] = value
}

private fun roSetDetail(
    target: MutableMap<String, JsonElement>,
    container: String,
    key: String,
    count: Long?,
) {
    if (count == null) return
    val existing = target[container]
    val details: LinkedHashMap<String, JsonElement> = if (existing is JsonObject) {
        LinkedHashMap(existing)
    } else {
        LinkedHashMap()
    }
    details[key] = JsonPrimitive(count)
    target[container] = JsonObject(details)
}

/**
 * `usage::normalize_chat` 子集：把 Responses / 别名的 usage 读数补齐成 Chat 口径
 * （prompt_tokens / completion_tokens / total_tokens / details / cache_creation_input_tokens /
 * magpie_deferred / magpie_cache_unknown），并保留上游的其他字段。
 *
 * 未移植：`cache_creation_1h_tokens` 的读数（上游 `write_chat` 也不写它）。
 */
private fun roNormalizeChatUsage(usage: JsonObject): JsonObject {
    val prompt = roFirstCount(usage, RO_PROMPT_KEYS)
    val completion = roFirstCount(usage, RO_COMPLETION_KEYS)
    val total = roFirstCount(usage, RO_TOTAL_KEYS)
    val cacheRead = roCacheCount(usage, RO_CACHE_READ_KEYS)
    val cacheCreation = roPreferredCount(listOf(roCacheCount(usage, RO_CACHE_CREATION_KEYS), roCreationBreakdown(usage)))
    val reasoning = roPreferredCount(listOf(
        roTokenCount(roPointerValue(usage, "completion_tokens_details", "reasoning_tokens")),
        roTokenCount(roPointerValue(usage, "output_tokens_details", "reasoning_tokens")),
        roTokenCount(usage["reasoning_tokens"]),
        roTokenCount(usage["reasoningTokens"]),
        roTokenCount(usage["thoughtsTokenCount"]),
    ))
    val deferredPrompt = roTokenCount(roPointerValue(usage, "magpie_deferred", "prompt_tokens"))
    val deferredCompletion = roTokenCount(roPointerValue(usage, "magpie_deferred", "completion_tokens"))
    val deferredCacheRead = roTokenCount(roPointerValue(usage, "magpie_deferred", "cached_tokens"))
    val deferredCacheWrite = roTokenCount(roPointerValue(usage, "magpie_deferred", "cache_write_tokens"))
    val cacheUnknown = roStrictBoolean(usage["magpie_cache_unknown"]) == true
    val out = LinkedHashMap<String, JsonElement>(usage)
    roSetCount(out, "prompt_tokens", prompt)
    roSetCount(out, "completion_tokens", completion)
    if (total != null || prompt != null || completion != null) {
        val totalTokens = maxOf(total ?: 0L, (prompt ?: 0L) + (completion ?: 0L))
        roSetCount(out, "total_tokens", totalTokens)
    }
    roSetDetail(out, "prompt_tokens_details", "cached_tokens", cacheRead)
    roSetCount(out, "cache_creation_input_tokens", cacheCreation)
    roSetDetail(out, "completion_tokens_details", "reasoning_tokens", reasoning)
    roSetDetail(out, "magpie_deferred", "prompt_tokens", deferredPrompt)
    roSetDetail(out, "magpie_deferred", "completion_tokens", deferredCompletion)
    roSetDetail(out, "magpie_deferred", "cached_tokens", deferredCacheRead)
    roSetDetail(out, "magpie_deferred", "cache_write_tokens", deferredCacheWrite)
    if (cacheUnknown && out["magpie_cache_unknown"] != JsonPrimitive(true)) {
        out["magpie_cache_unknown"] = JsonPrimitive(true)
    }
    return JsonObject(out)
}

// ─── 私有 helper：Chat SSE 帧组装 / 字节行缓冲 ──────────────────

/** 组装一条 Chat SSE 帧：`data: <JSON>\n\n`（无 `event:` 行）。 */
private fun roChatFrame(value: JsonElement): ByteArray =
    "data: ${value.toString()}\n\n".toByteArray(Charsets.UTF_8)

/**
 * 字节级 SSE 行缓冲（对齐 `protocol::RoSseLineBuffer`）：只取完整的 `data:` 行载荷，
 * `data: [DONE]` 产出 null；非 data 行（event / 注释 / 空行）跳过。滞留的半行超过
 * [RO_MAX_LINE_BYTES] 后丢弃并置 overflowed，此后 push/finish 都不再产出载荷。
 *
 * 缓冲按字节而不是 String：分片可能把多字节汉字切成两半，按行完整后再 UTF-8 解码。
 */
private class RoSseLineBuffer(private val maxLineBytes: Int = RO_MAX_LINE_BYTES) {
    private val tail = java.io.ByteArrayOutputStream()
    private var overflowed: Boolean = false

    fun overflowed(): Boolean = overflowed

    fun push(chunk: ByteArray): List<String?> {
        val out = ArrayList<String?>()
        if (overflowed) return out
        tail.write(chunk)
        val data = tail.toByteArray()
        var start = 0
        var index = 0
        while (index < data.size) {
            if (data[index] == NEWLINE) {
                takeLine(String(data, start, index - start, Charsets.UTF_8), out)
                start = index + 1
            }
            index++
        }
        tail.reset()
        if (start < data.size) tail.write(data, start, data.size - start)
        // 判据放在消费完整行之后：一个分片里可以有很多条完整的短行，只有剩下没见到
        // 换行的那一截才占着内存。
        if (tail.size() > maxLineBytes) {
            tail.reset()
            overflowed = true
        }
        return out
    }

    fun finish(): List<String?> {
        val out = ArrayList<String?>()
        if (overflowed || tail.size() == 0) return out
        val line = String(tail.toByteArray(), Charsets.UTF_8)
        tail.reset()
        takeLine(line, out)
        return out
    }

    private fun takeLine(rawLine: String, out: MutableList<String?>) {
        val line = rawLine.removeSuffix("\r")
        if (!line.startsWith("data:")) return
        val data = line.substring(5).trim()
        if (data.isEmpty()) return
        if (data == "[DONE]") {
            out.add(null)
            return
        }
        out.add(data)
    }

    private companion object {
        private val NEWLINE: Byte = '\n'.code.toByte()
    }
}
