package com.agent2api.service.plugin

import dev.agent2api.provider.wasm.PluginCallException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** `protocol.convert.v1`：chat 请求 → Anthropic 请求、Anthropic SSE → chat SSE。 */
class WasmProtocolConvertersTest {

    private val sse = listOf(
        "event: message_start",
        "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":10}}}",
        "",
        "event: content_block_delta",
        "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"Hello\"}}",
        "",
        "event: message_delta",
        "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":3}}",
        "",
        "event: message_stop",
        "data: {\"type\":\"message_stop\"}",
        "",
        "",
    ).joinToString("\n")

    @Test
    fun requestConvertsChatBodyToAnthropicMessages() {
        val converters = WasmProtocolConverters()
        val body = buildJsonObject {
            put("model", JsonPrimitive("orig"))
            put("stream", JsonPrimitive(true))
            put(
                "messages",
                buildJsonArray {
                    add(buildJsonObject { put("role", JsonPrimitive("system")); put("content", JsonPrimitive("sys")) })
                    add(buildJsonObject { put("role", JsonPrimitive("user")); put("content", JsonPrimitive("hi")) })
                },
            )
        }
        val params = buildJsonObject {
            put("protocol", JsonPrimitive("anthropic"))
            put("body", body)
            put("model", JsonPrimitive("claude-x"))
        }
        val out = converters.request(params) as JsonObject
        assertEquals("claude-x", out["model"]!!.jsonPrimitive.content)
        assertEquals("sys", out["system"]!!.jsonPrimitive.content)
        assertEquals(1, (out["messages"] as JsonArray).size)
        val message = (out["messages"] as JsonArray)[0].jsonObject
        val blocks = message["content"] as JsonArray
        assertEquals("text", blocks[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("hi", blocks[0].jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals(8192, out["max_tokens"]!!.jsonPrimitive.content.toInt())
        assertTrue(out["stream"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun requestAllowsPayloadAboveLegacyLimitWithinChannelLimit() {
        val converters = WasmProtocolConverters()
        val largeText = "a".repeat(4 * 1024 * 1024 + 512 * 1024)
        val out = converters.request(
            requestParams("anthropic", "claude-sonnet-4-5", chatBody(largeText)),
            channelLimit = 16 * 1024 * 1024,
        ) as JsonObject
        assertEquals("claude-sonnet-4-5", out["model"]!!.jsonPrimitive.content)
        val message = (out["messages"] as JsonArray)[0].jsonObject
        val blocks = message["content"] as JsonArray
        assertEquals(largeText, blocks[0].jsonObject["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun requestOverChannelLimitReturnsRequestTooLarge() {
        val converters = WasmProtocolConverters()
        val oversizeText = "b".repeat(1024 * 1024 + 4096)
        val error = assertThrows(PluginCallException::class.java) {
            converters.request(
                requestParams("anthropic", "claude-sonnet-4-5", chatBody(oversizeText)),
                channelLimit = 1024 * 1024,
            )
        }
        assertEquals("plugin_request_too_large", error.error.code)
        assertEquals(413, error.error.status ?: -1)
        assertTrue(error.error.message.contains("协议转换请求或结果约"))
        assertTrue(error.error.message.contains("超过协议转换上限 1 MiB"))
        assertTrue(error.error.message.contains("请新建会话或减少图片后重试"))
    }

    @Test
    fun requestChecksConvertedResultAgainstChannelLimit() {
        val converters = WasmProtocolConverters()
        val channelLimit = 1024 * 1024
        val maxBytes = channelLimit - 11
        // 请求体刚好小于通道上限（留 40 字节余量），但 chat 结果还要加上 model 字段，转换后会超限。
        val baseSize = chatBody("x").toString().toByteArray(Charsets.UTF_8).size
        val padding = maxBytes - 40 - baseSize
        assertTrue(padding > 1)
        val body = chatBody("x".repeat(1 + padding))
        val bodyBytes = body.toString().toByteArray(Charsets.UTF_8).size
        assertTrue(bodyBytes in 1..maxBytes)
        val error = assertThrows(PluginCallException::class.java) {
            converters.request(
                requestParams("chat", "m".repeat(64), body),
                channelLimit = channelLimit,
            )
        }
        assertEquals("plugin_request_too_large", error.error.code)
        assertEquals(413, error.error.status ?: -1)
        assertTrue(error.error.message.contains("超过协议转换上限 1 MiB"))
    }

    @Test
    fun requestWithoutChannelLimitKeepsLegacyLimit() {
        val converters = WasmProtocolConverters()
        val largeText = "c".repeat(4 * 1024 * 1024 + 512 * 1024)
        val error = assertThrows(PluginCallException::class.java) {
            converters.request(requestParams("anthropic", "claude-sonnet-4-5", chatBody(largeText)))
        }
        assertEquals("plugin_resource_limit", error.error.code)
        assertNull(error.error.status)
        assertTrue(error.error.message.contains("超过 4 MiB 限制"))
    }

    @Test
    fun requestRejectsUnknownFieldsAndUnsupportedProtocol() {
        val converters = WasmProtocolConverters()
        val body = buildJsonObject { put("messages", buildJsonArray {}) }
        val unknown = assertThrows(PluginCallException::class.java) {
            converters.request(
                buildJsonObject {
                    put("protocol", JsonPrimitive("anthropic"))
                    put("body", body)
                    put("model", JsonPrimitive("m"))
                    put("extra", JsonPrimitive(1))
                },
            )
        }
        assertEquals("bad_params", unknown.error.code)

        val unsupported = assertThrows(PluginCallException::class.java) {
            converters.request(
                buildJsonObject {
                    put("protocol", JsonPrimitive("gemini"))
                    put("body", body)
                    put("model", JsonPrimitive("m"))
                },
            )
        }
        assertEquals("unsupported", unsupported.error.code)

        val badBody = assertThrows(PluginCallException::class.java) {
            converters.request(
                buildJsonObject {
                    put("protocol", JsonPrimitive("anthropic"))
                    put("body", buildJsonObject { put("messages", JsonPrimitive("oops")) })
                    put("model", JsonPrimitive("m"))
                },
            )
        }
        assertEquals("bad_params", badBody.error.code)
    }

    @Test
    fun streamConvertsAnthropicSseToChatSseWithUsageAndDone() {
        val converters = WasmProtocolConverters()
        val id = (converters.open(
            buildJsonObject { put("protocol", JsonPrimitive("anthropic")); put("model", JsonPrimitive("claude-x")) },
        ) as JsonObject)["id"]!!.jsonPrimitive.content

        val first = converters.push(pushParams(id, sse.toByteArray(), finish = false)) as JsonObject
        val second = converters.push(pushParams(id, ByteArray(0), finish = true)) as JsonObject
        val text = decode(first) + decode(second)

        val dataLines = text.split("\n").filter { it.startsWith("data: ") }.map { it.removePrefix("data: ").trim() }
        assertEquals("[DONE]", dataLines.last())
        assertTrue(dataLines.any { it.contains("\"content\":\"Hello\"") })
        val usageLine = dataLines.first { it.contains("\"usage\"") }
        assertTrue(usageLine.contains("\"prompt_tokens\":10"))
        assertTrue(usageLine.contains("\"completion_tokens\":3"))
        assertTrue(usageLine.contains("\"total_tokens\":13"))
        // finish=true 后句柄释放，再推同一 id 应被拒绝。
        val gone = assertThrows(PluginCallException::class.java) {
            converters.push(pushParams(id, ByteArray(0), finish = true))
        }
        assertEquals("forbidden", gone.error.code)
    }

    @Test
    fun streamEmitsProxyErrorOnUpstreamErrorAndBadBase64() {
        val converters = WasmProtocolConverters()
        val id = openStream(converters)
        val errorSse = "event: error\ndata: {\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"busy\"}}\n\n"
        val first = converters.push(pushParams(id, errorSse.toByteArray(), finish = false)) as JsonObject
        val second = converters.push(pushParams(id, ByteArray(0), finish = true)) as JsonObject
        val out = decode(first) + decode(second)
        assertTrue(out.contains("proxy_error"))
        assertTrue(out.contains("[DONE]"))

        // 未知句柄先于参数校验返回 forbidden（上游先摘除句柄、再做字段/base64 校验）。
        val broken = assertThrows(PluginCallException::class.java) {
            converters.push(
                buildJsonObject {
                    put("id", JsonPrimitive("missing"))
                    put("data", JsonPrimitive("!!!"))
                    put("finish", JsonPrimitive(false))
                },
            )
        }
        assertEquals("forbidden", broken.error.code)
        assertEquals("协议转换器不属于当前调用或已结束", broken.error.message)

        // 在线句柄的非法 base64 仍是 bad_params，但失败后句柄按上游语义丢弃。
        val badId = openStream(converters)
        val badBase64 = assertThrows(PluginCallException::class.java) {
            converters.push(
                buildJsonObject {
                    put("id", JsonPrimitive(badId))
                    put("data", JsonPrimitive("!!!"))
                    put("finish", JsonPrimitive(false))
                },
            )
        }
        assertEquals("bad_params", badBase64.error.code)
        assertEquals("协议转换输入不是有效 base64", badBase64.error.message)
        val gone = assertThrows(PluginCallException::class.java) {
            converters.push(pushParams(badId, ByteArray(0), finish = false))
        }
        assertEquals("forbidden", gone.error.code)
    }

    @Test
    fun closeReleasesHandleSilently() {
        val converters = WasmProtocolConverters()
        val id = openStream(converters, "m")
        converters.close(buildJsonObject { put("id", JsonPrimitive(id)) })
        val gone = assertThrows(PluginCallException::class.java) {
            converters.push(pushParams(id, ByteArray(0), finish = true))
        }
        assertEquals("forbidden", gone.error.code)
    }

    @Test
    fun pushReturnsOnlyFramesProducedByThatCall() {
        val converters = WasmProtocolConverters()
        val id = openStream(converters)
        val hello = "event: message_start\n" +
            "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":10}}}\n\n" +
            "event: content_block_delta\n" +
            "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"Hello\"}}\n\n"
        val world = "event: content_block_delta\n" +
            "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"World\"}}\n\n" +
            "event: message_delta\n" +
            "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":3}}\n\n" +
            "event: message_stop\n" +
            "data: {\"type\":\"message_stop\"}\n\n"

        val first = decode(converters.push(pushParams(id, hello.toByteArray(), finish = false)) as JsonObject)
        assertTrue(first.contains("\"role\":\"assistant\""))
        assertTrue(first.contains("\"content\":\"Hello\""))
        assertFalse(first.contains("World"))
        assertFalse(first.contains("[DONE]"))

        val second = decode(converters.push(pushParams(id, world.toByteArray(), finish = false)) as JsonObject)
        // 第二次 push 只返回本次新产出的帧：不重放 Hello / 起始 role 块 / [DONE]。
        assertTrue(second.contains("\"content\":\"World\""))
        assertFalse(second.contains("Hello"))
        assertFalse(second.contains("\"role\":\"assistant\""))
        assertFalse(second.contains("[DONE]"))

        val closing = decode(converters.push(pushParams(id, ByteArray(0), finish = true)) as JsonObject)
        // 收尾只返回收尾帧（finish_reason + usage + [DONE]），不重放历史内容。
        assertTrue(closing.contains("\"finish_reason\":\"stop\""))
        assertTrue(closing.contains("\"prompt_tokens\":10"))
        assertTrue(closing.contains("\"completion_tokens\":3"))
        assertTrue(closing.trimEnd().endsWith("[DONE]"))
        assertFalse(closing.contains("Hello"))
        assertFalse(closing.contains("World"))
        assertFalse(closing.contains("\"role\":\"assistant\""))

        val all = first + second + closing
        assertEquals(1, Regex(Regex.escape("\"content\":\"Hello\"")).findAll(all).count())
        assertEquals(1, Regex(Regex.escape("\"content\":\"World\"")).findAll(all).count())
        assertEquals(1, Regex(Regex.escape("\"role\":\"assistant\"")).findAll(all).count())
        assertEquals(1, Regex(Regex.escape("[DONE]")).findAll(all).count())
    }

    @Test
    fun pushRejectsOversizedSingleChunkAndDropsHandle() {
        val converters = WasmProtocolConverters()
        val id = openStream(converters)
        val error = assertThrows(PluginCallException::class.java) {
            converters.push(pushParams(id, ByteArray(64 * 1024 + 1), finish = false))
        }
        assertEquals("plugin_resource_limit", error.error.code)
        assertEquals("协议转换输入分片超过 64 KiB", error.error.message)
        val gone = assertThrows(PluginCallException::class.java) {
            converters.push(pushParams(id, ByteArray(0), finish = true))
        }
        assertEquals("forbidden", gone.error.code)
        assertEquals("协议转换器不属于当前调用或已结束", gone.error.message)
    }

    @Test
    fun pushAndCloseFollowUpstreamHandleLifecycle() {
        val converters = WasmProtocolConverters()
        val id = openStream(converters)

        // finish=true 且 data 非空：bad_params，且句柄已被摘除（上游报错即关闭）。
        val nonEmptyFinish = assertThrows(PluginCallException::class.java) {
            converters.push(pushParams(id, "tail".toByteArray(), finish = true))
        }
        assertEquals("bad_params", nonEmptyFinish.error.code)
        assertEquals("协议转换收尾必须传空数据，请先提交最后一片内容", nonEmptyFinish.error.message)
        val afterRejectedFinish = assertThrows(PluginCallException::class.java) {
            converters.push(pushParams(id, ByteArray(0), finish = false))
        }
        assertEquals("forbidden", afterRejectedFinish.error.code)

        // 未知/已结束句柄的 close 不再静默成功，与上游一致返回 forbidden。
        val unknownClose = assertThrows(PluginCallException::class.java) {
            converters.close(buildJsonObject { put("id", JsonPrimitive("missing")) })
        }
        assertEquals("forbidden", unknownClose.error.code)
        assertEquals("协议转换器不属于当前调用或已结束", unknownClose.error.message)

        // close 也先摘除句柄再校验字段：带多余字段的 close 报 bad_params，句柄随之释放。
        val live = openStream(converters)
        val badClose = assertThrows(PluginCallException::class.java) {
            converters.close(
                buildJsonObject {
                    put("id", JsonPrimitive(live))
                    put("extra", JsonPrimitive(1))
                },
            )
        }
        assertEquals("bad_params", badClose.error.code)
        val afterBadClose = assertThrows(PluginCallException::class.java) {
            converters.push(pushParams(live, ByteArray(0), finish = false))
        }
        assertEquals("forbidden", afterBadClose.error.code)
    }

    @Test
    fun pushAcceptsAggregateOutputAboveFourMibWithoutResendingPastFrames() {
        val converters = WasmProtocolConverters()
        val id = openStream(converters)
        val delta = fullSizeTextDelta('z')
        assertEquals(64 * 1024, delta.size)

        val start = "event: message_start\n" +
            "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":10}}}\n\n"
        val first = decode(
            converters.push(pushParams(id, (start + smallTextDelta("A")).toByteArray(), finish = false)) as JsonObject,
        )
        assertTrue(first.contains("\"role\":\"assistant\""))
        assertTrue(first.contains("\"content\":\"A\""))

        var aggregateOutput = 0L
        repeat(66) { index ->
            val out = decode(converters.push(pushParams(id, delta, finish = false)) as JsonObject)
            val size = out.toByteArray(Charsets.UTF_8).size
            assertTrue("push #$index returned $size bytes; expected only this push's frames", size in 1..(70 * 1024))
            assertTrue(out.contains("\"content\":\"zzz"))
            // 先前 push 的 role 起始块 / 文本 A 绝不能再出现在后续 push 的返回值里。
            assertFalse(out.contains("\"role\":\"assistant\""))
            assertFalse(out.contains("\"content\":\"A\""))
            aggregateOutput += size
        }
        // 66 次 push 的累计输出已超过旧的“累计 4 MiB”阈值；单次仍都远小于 4 MiB，应全部成功。
        assertTrue("aggregate output was $aggregateOutput bytes", aggregateOutput > 4L * 1024 * 1024)

        val closing = decode(converters.push(pushParams(id, ByteArray(0), finish = true)) as JsonObject)
        assertTrue(closing.contains("\"finish_reason\":\"stop\""))
        assertTrue(closing.trimEnd().endsWith("[DONE]"))
        assertFalse(closing.contains("zzzz"))
        assertFalse(closing.contains("\"role\":\"assistant\""))
    }

    @Test
    fun pushAggregateInputOverSixtyFourMibIsRejectedAndDropsHandle() {
        val converters = WasmProtocolConverters()
        val id = openStream(converters)
        val delta = fullSizeTextDelta('z')
        assertEquals(64 * 1024, delta.size)
        val start = "event: message_start\n" +
            "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":10}}}\n\n"
        converters.push(pushParams(id, (start + smallTextDelta("A")).toByteArray(), finish = false))

        // 分片上限 64 KiB：start/A 已占用少量配额，1023 个满额分片仍在 64 MiB 内。
        repeat(1023) {
            converters.push(pushParams(id, delta, finish = false))
        }
        // 第 1024 个满额分片使累计输入超过 64 MiB：必须是 protocol 级错误，而非流内伪 SSE error。
        val overflow = assertThrows(PluginCallException::class.java) {
            converters.push(pushParams(id, delta, finish = false))
        }
        assertEquals("plugin_resource_limit", overflow.error.code)
        assertEquals("单个协议转换流输入超过 64 MiB 限制", overflow.error.message)
        val gone = assertThrows(PluginCallException::class.java) {
            converters.push(pushParams(id, ByteArray(0), finish = true))
        }
        assertEquals("forbidden", gone.error.code)
        assertEquals("协议转换器不属于当前调用或已结束", gone.error.message)
    }

    private fun openStream(converters: WasmProtocolConverters, model: String = "claude-x"): String =
        (converters.open(
            buildJsonObject { put("protocol", JsonPrimitive("anthropic")); put("model", JsonPrimitive(model)) },
        ) as JsonObject)["id"]!!.jsonPrimitive.content

    private fun smallTextDelta(text: String): String =
        "event: content_block_delta\n" +
            "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"$text\"}}\n\n"

    /** 构造恰好 64 KiB 的合法 Anthropic text_delta 分片（JSON 转义与分片上限按 UTF-8 字节计）。 */
    private fun fullSizeTextDelta(byte: Char = 'z'): ByteArray {
        val prefix = "event: content_block_delta\n" +
            "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\""
        val suffix = "\"}}\n\n"
        val textSize = 64 * 1024 -
            prefix.toByteArray(Charsets.UTF_8).size -
            suffix.toByteArray(Charsets.UTF_8).size
        return (prefix + byte.toString().repeat(textSize) + suffix).toByteArray(Charsets.UTF_8)
    }

    private fun pushParams(id: String, bytes: ByteArray, finish: Boolean): JsonObject = buildJsonObject {
        put("id", JsonPrimitive(id))
        put("data", JsonPrimitive(Base64.getEncoder().encodeToString(bytes)))
        put("finish", JsonPrimitive(finish))
    }

    private fun chatBody(text: String): JsonObject = buildJsonObject {
        put(
            "messages",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("role", JsonPrimitive("user"))
                        put("content", JsonPrimitive(text))
                    },
                )
            },
        )
    }

    private fun requestParams(protocol: String, model: String, body: JsonObject): JsonObject = buildJsonObject {
        put("protocol", JsonPrimitive(protocol))
        put("body", body)
        put("model", JsonPrimitive(model))
    }

    private fun decode(obj: JsonObject): String =
        String(Base64.getDecoder().decode(obj["data"]!!.jsonPrimitive.content), Charsets.UTF_8)
}
