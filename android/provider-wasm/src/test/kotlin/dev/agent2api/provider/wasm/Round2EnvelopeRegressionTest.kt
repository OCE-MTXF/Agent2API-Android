package dev.agent2api.provider.wasm

import com.agent2api.provider.AccountErrorSemantic
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * 第二轮 Wasm 错误信封的黑盒回归：不经 Wasm 运行时，只测 [WireError.fromJson]、
 * [unwrapReply]、[encodeError] 的公开契约。既有 EnvelopeAccountSemanticTest 覆盖
 * 白名单合法值与非法语义降级；这里补别名冲突优先级、数值字段类型严格性、
 * status 越界、error/result 同时存在等边界。
 */
class Round2EnvelopeRegressionTest {

    private fun obj(raw: String): JsonElement = Json.parseToJsonElement(raw)

    private fun protocolError(): WireError =
        WireError("Wasm 插件返回了无效的协议消息", code = "plugin_protocol_error")

    @Test
    fun camelCaseSemanticWinsWhenBothAliasesPresent() {
        val decoded = WireError.fromJson(
            obj("""{"message":"m","accountSemantic":"quota_exhausted","account_semantic":"account_ineligible"}"""),
        )
        assertEquals(AccountErrorSemantic.QUOTA_EXHAUSTED, decoded.accountSemantic)
    }

    @Test
    fun invalidCamelAliasDoesNotFallBackToValidSnakeAlias() {
        val decoded = WireError.fromJson(
            obj("""{"message":"m","accountSemantic":"bogus","account_semantic":"relogin_required"}"""),
        )
        assertEquals("camel 非法语义应整包降级为协议错误", protocolError(), decoded)
    }

    @Test
    fun nullCamelAliasFallsThroughToValidSnakeAlias() {
        val decoded = WireError.fromJson(
            obj("""{"message":"m","accountSemantic":null,"account_semantic":"no_usage_retry"}"""),
        )
        assertEquals(AccountErrorSemantic.NO_USAGE_RETRY, decoded.accountSemantic)
        assertEquals("m", decoded.message)
    }

    @Test
    fun nonStringSemanticIsProtocolError() {
        for (raw in listOf("""{"message":"m","accountSemantic":7}""", """{"message":"m","account_semantic":true}""", """{"message":"m","accountSemantic":["quota_exhausted"]}""")) {
            assertEquals("非字符串语义应降级：$raw", protocolError(), WireError.fromJson(obj(raw)))
        }
    }

    @Test
    fun outOfRangeOrNonIntegerStatusIsDroppedButOtherFieldsKept() {
        val decoded = WireError.fromJson(
            obj("""{"message":"denied","code":"provider_http:403","status":600,"upstreamCode":42,"accountSemantic":"service_restricted"}"""),
        )
        assertNull("status 600 超出 100..599", decoded.status)
        assertEquals("provider_http:403", decoded.code)
        assertEquals(42L, decoded.upstreamCode)
        assertEquals(AccountErrorSemantic.SERVICE_RESTRICTED, decoded.accountSemantic)

        assertNull(WireError.fromJson(obj("""{"message":"m","status":99}""")).status)
        assertNull(WireError.fromJson(obj("""{"message":"m","status":413.5}""")).status)
        assertNull(WireError.fromJson(obj("""{"message":"m","status":"413"}""")).status)
        assertEquals(413, WireError.fromJson(obj("""{"message":"m","status":413}""")).status)
    }

    @Test
    fun numericAndTextFieldsRequireJsonNumbersOrStrings() {
        val decoded = WireError.fromJson(
            obj(
                """{"message":123,"code":9,"status":500,"upstreamCode":"42","resetAt":1.5,
                    "credentialScope":7,"accountSemantic":"quota_exhausted"}""",
            ),
        )
        assertEquals("message 非字符串应回退默认文案", "插件调用失败", decoded.message)
        assertNull("code 非字符串应丢弃", decoded.code)
        assertEquals(500, decoded.status)
        assertNull("upstreamCode 为字符串时应丢弃", decoded.upstreamCode)
        assertNull("resetAt 非整数时应丢弃", decoded.resetAt)
        assertNull("credentialScope 非字符串时应丢弃", decoded.credentialScope)
        assertEquals(AccountErrorSemantic.QUOTA_EXHAUSTED, decoded.accountSemantic)
    }

    @Test
    fun nonObjectErrorPayloadBecomesGenericFailure() {
        val expected = WireError("插件调用失败")
        assertEquals(expected, WireError.fromJson(JsonPrimitive("boom")))
        assertEquals(expected, WireError.fromJson(JsonArray(emptyList())))
        assertEquals(expected, WireError.fromJson(JsonNull))
        assertEquals(expected, WireError.fromJson(null))
    }

    @Test
    fun toJsonOmitsAbsentOptionalFieldsAndRoundTripsThroughFromJson() {
        val minimal = WireError("boom").toJson()
        assertEquals(setOf("message"), minimal.keys)
        assertEquals("boom", minimal["message"]!!.jsonPrimitive.content)

        val full = WireError(
            message = "denied",
            code = "provider_http:403",
            status = 403,
            upstreamCode = 42L,
            resetAt = 1_700_000_000_000L,
            credentialScope = "account",
            accountSemantic = AccountErrorSemantic.VERIFICATION_REQUIRED,
        )
        val json = full.toJson()
        assertEquals("verification_required", json["accountSemantic"]!!.jsonPrimitive.content)
        assertEquals(403, json["status"]!!.jsonPrimitive.content.toInt())
        val envelope = encodeError(full)
        assertEquals(setOf("error"), envelope.keys)
        assertEquals(full, WireError.fromJson(envelope["error"]))
    }

    @Test
    fun unwrapReplyPrefersErrorOverResultAndDecodesStructuredSemantic() {
        val reply = obj("""{"result":{"ok":true},"error":{"message":"denied","code":"provider_http:403","status":403,"accountSemantic":"service_restricted"}}""")
        val error = assertThrows(PluginCallException::class.java) { unwrapReply(reply) }
        assertEquals("denied", error.error.message)
        assertEquals("provider_http:403", error.error.code)
        assertEquals(403, error.error.status)
        assertEquals(AccountErrorSemantic.SERVICE_RESTRICTED, error.error.accountSemantic)
    }

    @Test
    fun unwrapReplyTreatsNullErrorAsAbsentAndHonoursResultThenOkFallback() {
        assertEquals(obj("""{"a":1}"""), unwrapReply(obj("""{"error":null,"result":{"a":1}}""")))
        assertEquals(JsonPrimitive(true), unwrapReply(obj("""{"ok":true}""")))
        assertEquals(JsonNull, unwrapReply(obj("""{"result":null}""")))
    }

    @Test
    fun unwrapReplyRejectsNonObjectReplyWithPluginCallException() {
        val error = assertThrows(PluginCallException::class.java) { unwrapReply(JsonArray(emptyList())) }
        assertEquals("插件回包不是 JSON 对象", error.error.message)
        assertNull(error.error.code)
        assertNull(error.error.status)
    }
}
