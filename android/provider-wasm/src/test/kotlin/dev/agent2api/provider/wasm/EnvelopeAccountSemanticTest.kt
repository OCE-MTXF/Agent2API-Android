package dev.agent2api.provider.wasm

import com.agent2api.provider.AccountErrorSemantic
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** `WireError.accountSemantic` 的严格解码与透传（源 `plugin_host/wasm/errors.rs`）。 */
class EnvelopeAccountSemanticTest {
    private fun obj(raw: String): JsonElement = Json.parseToJsonElement(raw)

    @Test
    fun parsesAllWhitelistValuesFromCamelAndSnakeAliases() {
        for (semantic in AccountErrorSemantic.values()) {
            val camel = WireError.fromJson(obj("""{"accountSemantic":"${semantic.wireName}"}"""))
            val snake = WireError.fromJson(obj("""{"account_semantic":"${semantic.wireName}"}"""))
            assertEquals(semantic, camel.accountSemantic)
            assertEquals(semantic, snake.accountSemantic)
            assertNull(camel.code)
            assertEquals("插件调用失败", camel.message)
        }
    }

    @Test
    fun keepsOtherStructuredFieldsAndRoundTripsToJson() {
        val wire = WireError.fromJson(
            obj(
                """{"message":"please relogin","status":401,"code":"vendor_expired","upstreamCode":6004,"resetAt":1700000900000,"credentialScope":"provider","account_semantic":"relogin_required"}""",
            ),
        )
        assertEquals("please relogin", wire.message)
        assertEquals(401, wire.status)
        assertEquals("vendor_expired", wire.code)
        assertEquals(6004L, wire.upstreamCode)
        assertEquals(1_700_000_900_000L, wire.resetAt)
        assertEquals("provider", wire.credentialScope)
        assertEquals(AccountErrorSemantic.RELOGIN_REQUIRED, wire.accountSemantic)

        val roundTrip = WireError.fromJson(wire.toJson())
        assertEquals(wire, roundTrip)
        val emitted = wire.toJson()
        assertEquals("relogin_required", emitted["accountSemantic"]?.toString()?.trim('"'))
        assertNull(emitted["account_semantic"])
    }

    @Test
    fun invalidSemanticIsProtocolErrorEvenWithoutStatus() {
        for (raw in listOf(
            """{"error":{"message":"bad","status":401,"account_semantic":"not_in_whitelist"}}""",
            """{"error":{"message":"bad","account_semantic":"RELOGIN_REQUIRED"}}""",
            """{"error":{"message":"bad","account_semantic":" relogin_required"}}""",
            """{"error":{"message":"bad","accountSemantic":"refresh_token_expired"}}""",
            """{"error":{"message":"bad","account_semantic":7}}""",
        )) {
            val wrapper = obj(raw).let { (it as kotlinx.serialization.json.JsonObject)["error"] }
            val wire = WireError.fromJson(wrapper)
            assertEquals("plugin_protocol_error", wire.code)
            assertEquals("Wasm 插件返回了无效的协议消息", wire.message)
            assertNull(wire.status)
            assertNull(wire.accountSemantic)
        }
    }

    @Test
    fun nullOrAbsentSemanticStaysAbsentAndUnknownFieldsRemainIgnored() {
        val absent = WireError.fromJson(obj("""{"message":"bad","status":502}"""))
        assertNull(absent.accountSemantic)
        val nullCamel = WireError.fromJson(obj("""{"message":"bad","accountSemantic":null}"""))
        assertNull(nullCamel.accountSemantic)
        val nullSnake = WireError.fromJson(obj("""{"message":"bad","account_semantic":null}"""))
        assertNull(nullSnake.accountSemantic)
        val extra = WireError.fromJson(obj("""{"message":"bad","futureField":true}"""))
        assertEquals("bad", extra.message)
        assertEquals(WireError("bad"), extra)
        assertNull(WireError("bad").toJson()["accountSemantic"])
    }

    @Test
    fun unwrapReplyTurnsInvalidSemanticIntoPluginProtocolError() {
        try {
            unwrapReply(
                obj("""{"error":{"message":"bad","status":401,"account_semantic":"bogus"}}"""),
            )
            fail("应当抛出 PluginCallException")
        } catch (error: PluginCallException) {
            assertEquals("plugin_protocol_error", error.error.code)
            assertEquals("Wasm 插件返回了无效的协议消息", error.error.message)
            assertNull(error.error.accountSemantic)
        }
    }

    @Test
    fun errorEnvelopePreservesValidSemantic() {
        val wire = WireError.fromJson(
            obj("""{"message":"expired","status":401,"code":"v_exp","account_semantic":"refresh_unconfirmed"}"""),
        )
        val envelope = encodeError(wire)
        assertEquals("refresh_unconfirmed", envelope["error"]!!.let { it as kotlinx.serialization.json.JsonObject }["accountSemantic"]?.toString()?.trim('"'))
        try {
            unwrapReply(envelope)
            fail("应当抛出 PluginCallException")
        } catch (error: PluginCallException) {
            assertEquals(AccountErrorSemantic.REFRESH_UNCONFIRMED, error.error.accountSemantic)
            assertEquals(401, error.error.status)
            assertEquals("v_exp", error.error.code)
            assertTrue(error.message!!.contains("expired"))
        }
    }
}
