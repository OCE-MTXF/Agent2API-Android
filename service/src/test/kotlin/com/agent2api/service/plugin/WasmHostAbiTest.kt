package com.agent2api.service.plugin

import java.util.Base64
import java.util.Random
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * WASM 宿主 ABI 的纯逻辑校验（对齐桌面 `plugin_host/wasm/services.rs`）：
 * `random.bytes` 长度与编码、`ledger.*` 的 kind 规则、`account.update` 的 `expect` 兼容形态。
 */
class WasmHostAbiTest {
    @Test
    fun randomBytesRejectsOutOfRangeLengths() {
        for (length in listOf(null, 0L, -1L, 257L)) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                WasmHostAbi.randomBytes(length, Random(1))
            }
            assertEquals("随机字节长度无效", error.message)
        }
    }

    @Test
    fun randomBytesEncodesStandardBase64OfRequestedLength() {
        val expected = ByteArray(32).also { Random(42).nextBytes(it) }
        val encoded = WasmHostAbi.randomBytes(32, Random(42))
        assertEquals(44, encoded.length)
        assertEquals(Base64.getEncoder().encodeToString(expected), encoded)
        assertEquals(32, Base64.getDecoder().decode(encoded).size)
    }

    @Test
    fun ledgerKindValidatesPresenceAndLength() {
        val missing = assertThrows(IllegalArgumentException::class.java) {
            WasmHostAbi.ledgerKind(JsonObject(emptyMap()))
        }
        assertEquals("台账名称无效", missing.message)
        assertThrows(IllegalArgumentException::class.java) {
            WasmHostAbi.ledgerKind(buildJsonObject { put("kind", JsonPrimitive("")) })
        }
        assertThrows(IllegalArgumentException::class.java) {
            WasmHostAbi.ledgerKind(buildJsonObject { put("kind", JsonPrimitive("a".repeat(81))) })
        }
        assertEquals(
            "a".repeat(80),
            WasmHostAbi.ledgerKind(buildJsonObject { put("kind", JsonPrimitive("a".repeat(80))) }),
        )
        assertEquals("quota", WasmHostAbi.ledgerKind(buildJsonObject { put("kind", JsonPrimitive("quota")) }))
    }

    @Test
    fun expectedSecretAcceptsObjectAndLegacyJsonString() {
        val secret = buildJsonObject { put("accessToken", JsonPrimitive("t")) }
        assertEquals(secret, WasmHostAbi.expectedSecret(secret))
        assertEquals(secret, WasmHostAbi.expectedSecret(JsonPrimitive(secret.toString())))
        assertNull(WasmHostAbi.expectedSecret(JsonPrimitive("not json")))
        assertNull(WasmHostAbi.expectedSecret(JsonPrimitive("[1,2]")))
        assertNull(WasmHostAbi.expectedSecret(JsonPrimitive(5)))
        assertNull(WasmHostAbi.expectedSecret(JsonNull))
        val tooLong = "{\"a\":\"" + "x".repeat(256 * 1024) + "\"}"
        assertNull(WasmHostAbi.expectedSecret(JsonPrimitive(tooLong)))
    }
}
