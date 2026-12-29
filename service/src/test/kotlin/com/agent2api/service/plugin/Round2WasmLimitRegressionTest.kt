package com.agent2api.service.plugin

import dev.agent2api.provider.wasm.PluginCallException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第二轮 `protocol.request` 通道上限的黑盒回归：直接走 [WasmProtocolConverters.request]，
 * 对准精确字节边界（`{"result":...}` 回包信封固定 11 字节）、合法上限范围、
 * 参数校验失败码与 413 的完整错误语义。既有 WasmProtocolConvertersTest 只用了
 * 整 MiB 的粗粒度尺寸，这里补精确边界与非法上限值。
 */
class Round2WasmLimitRegressionTest {

    private val mib = 1024 * 1024
    private val envelopeBytes = 11
    private val maxMessageBytes = 16 * mib

    private fun chatBody(content: String): JsonObject = buildJsonObject {
        put("messages", JsonArray(listOf(buildJsonObject { put("role", "user"); put("content", content) })))
    }

    private fun params(protocol: String, model: String, body: JsonObject): JsonObject = buildJsonObject {
        put("protocol", protocol)
        put("model", model)
        put("body", body)
    }

    private fun requestError(params: JsonObject, channelLimit: Int?): PluginCallException {
        val converters = WasmProtocolConverters()
        val error = assertThrows(PluginCallException::class.java) {
            converters.request(params, channelLimit)
        }
        return error
    }

    private fun JsonObject.exactSize(): Int = toString().toByteArray(Charsets.UTF_8).size

    @Test
    fun exactEnvelopeBoundaryAcceptsAtLimitMinusElevenAndRejectsOneByteLess() {
        val model = "m"
        val body = chatBody("hello")
        val sized = JsonObject(body + ("model" to JsonPrimitive(model)))
        val sizedSize = sized.exactSize()
        val request = params("chat", model, body)

        // limit - 11 == sizedSize：回包 {"result":<sized>} 恰好等于通道上限，必须放行。
        val accepted: JsonElement = WasmProtocolConverters().request(request, sizedSize + envelopeBytes)
        assertEquals(sized, accepted)

        // limit 再少 1 字节：回包超限，必须以 413 拒绝。
        val error = requestError(request, sizedSize + envelopeBytes - 1)
        assertEquals("plugin_request_too_large", error.error.code)
        assertEquals(413, error.error.status)
    }

    @Test
    fun channelLimitAcceptsFullSixteenMiBAndRejectsOutOfRangeValues() {
        val request = params("chat", "m", chatBody("hi"))
        val accepted: JsonElement = WasmProtocolConverters().request(request, maxMessageBytes)
        assertEquals(
            JsonObject(chatBody("hi") + ("model" to JsonPrimitive("m"))),
            accepted,
        )

        for (invalid in listOf(0, -1, Int.MIN_VALUE, maxMessageBytes + 1)) {
            val converters = WasmProtocolConverters()
            val error = assertThrows(IllegalArgumentException::class.java) {
                converters.request(request, invalid)
            }
            assertEquals("channelLimit=$invalid 应报参数错误", "协议转换消息通道上限无效", error.message)
        }
    }

    @Test
    fun declaredButUnconvertibleProtocolStaysUnsupportedUnderChannelLimit() {
        val request = params("responses", "m", chatBody("hi"))
        val error = requestError(request, mib)
        assertEquals("unsupported", error.error.code)
        assertNull("unsupported 不带 HTTP 状态", error.error.status)
    }

    @Test
    fun malformedMessageArraysAreBadParamsEvenWithChannelLimit() {
        val nonObjectMessage = buildJsonObject {
            put("protocol", "chat")
            put("model", "m")
            put("body", buildJsonObject { put("messages", JsonArray(listOf(JsonPrimitive("hi")))) })
        }
        val badTools = buildJsonObject {
            put("protocol", "chat")
            put("model", "m")
            put("body", buildJsonObject { put("tools", JsonPrimitive("not-an-array")) })
        }
        for (request in listOf(nonObjectMessage, badTools)) {
            val error = requestError(request, mib)
            assertEquals("bad_params", error.error.code)
            assertNull(error.error.status)
            assertTrue(error.error.message.contains("对象数组"))
        }
    }

    @Test
    fun rawBodyWithinLimitButSizedBodyExceedingItIsRejected() {
        // 原始 body 恰好能装进 limit-11，但补上 model 字段后的转换结果放不下。
        val body = chatBody("hello")
        val rawSize = body.exactSize()
        val limit = rawSize + envelopeBytes
        val error = requestError(params("chat", "m", body), limit)
        assertEquals("plugin_request_too_large", error.error.code)
        assertEquals(413, error.error.status)
    }

    @Test
    fun tooLargeErrorCarriesReadableMessageAndUserFacingSuffix() {
        val bigBody = chatBody("x".repeat(mib + 4096))
        val error = requestError(params("chat", "m", bigBody), mib)
        assertEquals("plugin_request_too_large", error.error.code)
        assertEquals(413, error.error.status)
        val message = error.error.message
        assertTrue("消息应说明大小与上限：$message", message.startsWith("协议转换请求或结果约 "))
        assertTrue("上限按整 MiB 展示：$message", message.contains("超过协议转换上限 1 MiB"))
        assertTrue("应保留可操作提示：$message", message.contains("请新建会话或减少图片后重试"))
    }

    @Test
    fun chatConversionReturnsSizedObjectWithoutMutatingCallerBody() {
        val body = chatBody("hello")
        val snapshot = body.toString()
        val converters = WasmProtocolConverters()

        val result = converters.request(params("chat", "public-model", body), mib) as JsonObject

        assertEquals("public-model", (result["model"] as JsonPrimitive).content)
        assertEquals(body["messages"], result["messages"])
        assertEquals("入参 body 不应被写入 model", snapshot, body.toString())
        assertEquals("入参不应被改写", null, body["model"])
    }

    @Test
    fun repeatedRequestsAreIndependentAndDoNotLeakStateBetweenLimits() {
        val request = params("chat", "m", chatBody("hi"))
        val converters = WasmProtocolConverters()
        // 先成功一次，再以过小上限失败一次，最后再次成功：转换器不应残留错误状态。
        val first = converters.request(request, mib) as JsonObject
        val error = assertThrows(PluginCallException::class.java) { converters.request(request, 1) }
        assertEquals("plugin_request_too_large", error.error.code)
        assertEquals(413, error.error.status)
        val again = converters.request(request, mib) as JsonObject
        assertEquals(first, again)
    }
}