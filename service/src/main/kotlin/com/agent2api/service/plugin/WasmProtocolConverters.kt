package com.agent2api.service.plugin

import com.agent2api.core.ChatStreamEncoder
import com.agent2api.core.SseFrame
import com.agent2api.core.SseByteParser
import com.agent2api.provider.ProviderChunk
import com.agent2api.provider.ProviderUsage
import com.agent2api.provider.openai.AnthropicUpstream
import dev.agent2api.provider.wasm.PluginCallException
import dev.agent2api.provider.wasm.WireError
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.Locale

/**
 * `protocol.convert.v1` 的安卓实现。
 *
 * 桌面端由 JS 协议转换引擎承担（`wasm/protocol.rs` → `script::convert_request / open_stream / push_stream`），
 * 安卓没有 JS 引擎，改为复用网关现有的 Kotlin 转换器：请求体用 [AnthropicUpstream.requestBody]，
 * 流式响应用 [AnthropicUpstream.StreamDecoder] 解出中立 [ProviderChunk]，再交给 [ChatStreamEncoder] 输出
 * 标准 Chat SSE。目前只覆盖 zcode 套餐池通道实际使用的 `anthropic → chat` 方向（请求 chat→anthropic、
 * 流 anthropic SSE→chat SSE）；其它协议返回 `unsupported`，不会静默给出错误结果。
 *
 * 契约与桌面 `wasm/protocol.rs` 对齐：`protocol.request { protocol, body, model }` 返回转换后的请求体；
 * `protocol.open { protocol, model }` 返回 `{ id }`；`protocol.push { id, data(base64), finish }`
 * 返回 `{ data(base64) }`；`protocol.close { id }` 释放句柄。句柄与缓冲都归当前插件调用所有。
 *
 * `protocol.request` 的尺寸上限随插件消息通道而定：调用方传入 [WasmPlugin.messageLimit] 时，按桌面端
 * 规则用“通道上限减去 `{"result":...}` 回包信封字节”校验转换前请求体和转换后结果，超限返回
 * `plugin_request_too_large`（状态 413）；不传时保持旧调用方的 4 MiB / `plugin_resource_limit` 行为。
 */
internal class WasmProtocolConverters {

    private val streams = LinkedHashMap<String, Stream>()
    private val lock = Any()
    private var sequence = 0L

    fun request(params: JsonObject, channelLimit: Int? = null): JsonElement {
        require(channelLimit == null || channelLimit in 1..MAX_MESSAGE_BYTES) {
            "协议转换消息通道上限无效"
        }
        fields(params, required = listOf("protocol", "body", "model"), optional = emptyList())
        val protocol = protocolOf(params, streaming = false)
        val model = text(params, "model", MAX_MODEL_CHARS)
        val body = params["body"] as? JsonObject
            ?: bad("协议转换请求体必须是对象，消息和工具必须是对象数组")
        for (key in listOf("messages", "tools")) {
            val value = body[key] ?: continue
            val array = value as? JsonArray
                ?: bad("协议转换请求体必须是对象，消息和工具必须是对象数组")
            if (array.any { it !is JsonObject }) bad("协议转换请求体必须是对象，消息和工具必须是对象数组")
        }
        val sized = JsonObject(body + ("model" to JsonPrimitive(model)))
        if (channelLimit == null) {
            jsonSize(sized)
            return when (protocol) {
                "anthropic" -> AnthropicUpstream.requestBody(sized).also(::jsonSize)
                "chat" -> sized
                else -> unsupported()
            }
        }
        // 与桌面端 `wasm/protocol.rs` 一致：先校验转换前请求体，再校验转换后的结果；
        // 两者都需要随 `{"result":...}` 回包一起放进插件的消息通道。
        checkChannelSize(body, channelLimit)
        val converted = when (protocol) {
            "anthropic" -> AnthropicUpstream.requestBody(sized)
            "chat" -> sized
            else -> unsupported()
        }
        checkChannelSize(converted, channelLimit)
        return converted
    }

    fun open(params: JsonObject): JsonElement {
        fields(params, required = listOf("protocol", "model"), optional = listOf("session"))
        val protocol = protocolOf(params, streaming = true)
        val model = text(params, "model", MAX_MODEL_CHARS)
        if (params.containsKey("session")) text(params, "session", 1024)
        if (protocol != "anthropic") unsupported()
        synchronized(lock) {
            if (streams.size >= MAX_CONVERTERS) limited("单次调用协议转换器超过 8 个")
            val id = "wasm-convert-${++sequence}"
            streams[id] = Stream(id, model)
            return buildJsonObject { put("id", id) }
        }
    }

    fun push(params: JsonObject): JsonElement {
        val id = text(params, "id", 80)
        // 与桌面端 `wasm/protocol.rs` 一致：先从在线表摘除句柄，再做参数校验和推送。
        // 任何失败都会让句柄就此丢弃（上游报错即关闭）；只有成功且未 finish 才放回。
        val stream = synchronized(lock) { streams.remove(id) }
            ?: throw PluginCallException(WireError("协议转换器不属于当前调用或已结束", code = "forbidden"))
        fields(params, required = listOf("id", "data", "finish"), optional = emptyList())
        val finish = (params["finish"] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toBooleanStrictOrNull()
            ?: bad("协议转换 finish 必须是布尔值")
        val encoded = (params["data"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: bad("协议转换 data 必须是 base64 文本")
        if (encoded.length > MAX_CHUNK_BYTES.divCeil3Times4()) limited("协议转换输入分片超过 64 KiB")
        val bytes = try {
            Base64.getDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            bad("协议转换输入不是有效 base64")
        }
        if (bytes.size > MAX_CHUNK_BYTES) limited("协议转换输入分片超过 64 KiB")
        if (finish && bytes.isNotEmpty()) bad("协议转换收尾必须传空数据，请先提交最后一片内容")
        // 每次 push 只返回本次新产出的帧（单次输出独立计量，不再返回累计快照）。
        val output = stream.feed(bytes, finish)
        // 4 MiB 是“单次 push 输出”的上限；跨多次 push 的累计输出不受此限制，由 64 MiB
        // 输入总量上限约束整个流的规模。
        if (output.size > MAX_OUTPUT_BYTES) limited("协议转换结果超过 4 MiB 限制")
        if (!finish) synchronized(lock) { streams[id] = stream }
        return buildJsonObject { put("data", JsonPrimitive(Base64.getEncoder().encodeToString(output))) }
    }

    fun close(params: JsonObject): JsonElement {
        val id = text(params, "id", 80)
        // 上游对未知/已结束句柄的 close 返回 forbidden，而不是静默成功。
        synchronized(lock) { streams.remove(id) }
            ?: throw PluginCallException(WireError("协议转换器不属于当前调用或已结束", code = "forbidden"))
        fields(params, required = listOf("id"), optional = emptyList())
        return JsonNull
    }

    // ───────────────────────────── 校验 ─────────────────────────────

    private fun fields(params: JsonObject, required: List<String>, optional: List<String>) {
        val keys = params.keys
        if (required.any { it !in keys } || keys.any { it !in required && it !in optional }) {
            bad("协议转换缺少参数或包含未声明字段")
        }
    }

    private fun text(params: JsonObject, key: String, max: Int): String {
        val value = (params[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (value == null || value.length > max || value.any { it.isISOControl() }) {
            bad("协议转换文本字段无效或超过长度限制")
        }
        return value
    }

    private fun protocolOf(params: JsonObject, streaming: Boolean): String {
        val value = text(params, "protocol", 32)
        val supported = value == "chat" || value == "anthropic" || value == "responses" || (streaming && value == "gemini")
        if (!supported) unsupported()
        return value
    }

    private fun jsonSize(value: JsonElement) {
        if (value.toString().toByteArray(Charsets.UTF_8).size > MAX_OUTPUT_BYTES) {
            limited("协议转换请求或结果超过 4 MiB 限制")
        }
    }

    private fun checkChannelSize(value: JsonElement, channelLimit: Int) {
        val bytes = value.toString().toByteArray(Charsets.UTF_8).size
        val maxBytes = (channelLimit - REPLY_ENVELOPE_BYTES).coerceAtLeast(0)
        if (bytes > maxBytes) requestTooLarge(bytes, channelLimit)
    }

    private fun requestTooLarge(bytes: Int, channelLimit: Int): Nothing {
        val sizeMib = "%.1f".format(Locale.ROOT, bytes / MIB)
        val limitMib = "%.0f".format(Locale.ROOT, channelLimit / MIB)
        throw PluginCallException(
            WireError(
                "协议转换请求或结果约 $sizeMib MiB，超过协议转换上限 $limitMib MiB；请新建会话或减少图片后重试",
                code = "plugin_request_too_large",
                status = 413,
            ),
        )
    }

    private fun bad(message: String): Nothing =
        throw PluginCallException(WireError(message, code = "bad_params"))

    private fun limited(message: String): Nothing =
        limitedError(message)

    private fun unsupported(): Nothing =
        throw PluginCallException(WireError("不支持指定的协议转换", code = "unsupported"))

    private fun Int.divCeil3Times4(): Int = ((this + 2) / 3) * 4

    // ───────────────────────────── 流转换 ─────────────────────────────

    private class Stream(val id: String, val model: String) {
        private val parser = SseByteParser()
        private val decoder = AnthropicUpstream.StreamDecoder()
        private val encoder = ChatStreamEncoder()
        private val chatId = "chatcmpl-convert-$id"
        private val created = System.currentTimeMillis() / 1000
        private var started = false
        private var finished = false
        private var failed = false
        private var usage: ProviderUsage? = null
        private var finishReason: String? = null
        private var inputBytes = 0L

        fun feed(bytes: ByteArray, finish: Boolean): ByteArray {
            if (finished) return ByteArray(0)
            // 每次调用独立的输出缓冲：返回的只是本次 push 新产生的帧，绝不重复历史帧。
            val out = ByteArrayOutputStream()
            inputBytes += bytes.size
            // 64 MiB 是整条流的输入总量上限（跨 push 累计），超限是协议错误：
            // 与上游一致抛 plugin_resource_limit，而不是在流里伪造一条 SSE 错误。
            if (inputBytes > MAX_STREAM_BYTES) limitedError("单个协议转换流输入超过 64 MiB 限制")
            if (!failed) decodeFrames(out, parser.feed(bytes))
            if (finish) {
                if (!failed) decodeFrames(out, parser.finish())
                complete(out)
            }
            return out.toByteArray()
        }

        private fun decodeFrames(out: ByteArrayOutputStream, frames: List<SseFrame>) {
            for (frame in frames) {
                if (finished || failed) return
                val data = frame.data.trim()
                if (data.isEmpty() || data == "[DONE]") continue
                val chunks = try {
                    decoder.decode(frame.event, data)
                } catch (error: PluginCallException) {
                    throw error
                } catch (error: Exception) {
                    fail(out, error.message ?: "协议转换收到无效的上游事件")
                    return
                }
                for (chunk in chunks) {
                    if (absorb(chunk)) continue
                    ensureStarted(out)
                    write(out, encoder.onChunk(chunk))
                }
            }
        }

        private fun absorb(chunk: ProviderChunk): Boolean = when (chunk) {
            is ProviderChunk.Usage -> {
                usage = ProviderUsage(
                    promptTokens = chunk.promptTokens ?: 0,
                    completionTokens = chunk.completionTokens ?: 0,
                    totalTokens = chunk.totalTokens ?: ((chunk.promptTokens ?: 0) + (chunk.completionTokens ?: 0)),
                    cacheReadTokens = chunk.cacheReadTokens ?: 0,
                    cacheCreationTokens = chunk.cacheCreationTokens ?: 0,
                )
                true
            }
            is ProviderChunk.Finish -> {
                finishReason = chunk.reason
                true
            }
            else -> false
        }

        private fun ensureStarted(out: ByteArrayOutputStream) {
            if (started) return
            started = true
            write(out, encoder.start(model, chatId, created))
        }

        private fun complete(out: ByteArrayOutputStream) {
            if (finished) return
            if (!failed) {
                for (chunk in decoder.closing()) {
                    if (absorb(chunk)) continue
                    ensureStarted(out)
                    write(out, encoder.onChunk(chunk))
                }
                ensureStarted(out)
                write(out, encoder.onCompleted(usage, finishReason ?: "stop"))
            }
            finished = true
        }

        private fun fail(out: ByteArrayOutputStream, message: String) {
            if (failed) return
            failed = true
            ensureStarted(out)
            val error = SseFrame(
                null,
                buildJsonObject {
                    put(
                        "error",
                        buildJsonObject {
                            put("message", JsonPrimitive(message))
                            put("type", JsonPrimitive("proxy_error"))
                        },
                    )
                }.toString(),
            )
            write(out, listOf(error, SseFrame(null, "[DONE]")))
        }

        private fun write(out: ByteArrayOutputStream, frames: List<SseFrame>) {
            for (frame in frames) out.write(frame.encode().toByteArray(Charsets.UTF_8))
        }
    }

    companion object {
        private fun limitedError(message: String): Nothing =
            throw PluginCallException(WireError(message, code = "plugin_resource_limit"))

        private const val MAX_CONVERTERS = 8
        private const val MAX_MODEL_CHARS = 512
        private const val MAX_CHUNK_BYTES = 64 * 1024
        private const val MAX_OUTPUT_BYTES = 4 * 1024 * 1024
        private const val MAX_STREAM_BYTES = 64L * 1024 * 1024
        private const val MAX_MESSAGE_BYTES = 16 * 1024 * 1024
        /** `{"result":}` 信封的 UTF-8 字节数；与桌面端 `REPLY_ENVELOPE_BYTES` 同值。 */
        private const val REPLY_ENVELOPE_BYTES = 11
        private const val MIB = 1024.0 * 1024.0
    }
}
