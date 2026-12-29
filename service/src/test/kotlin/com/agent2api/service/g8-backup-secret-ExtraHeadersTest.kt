package com.agent2api.service

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * g8-backup-secret：`ExtraHeaders` 的校验口径对齐上游 `core/custom_providers.rs::validate_headers`
 * ——非法头名/控制字符/受保护传输头在解析阶段就被丢弃，不再流到 OkHttp `Request.Builder.header`
 * 才抛 `IllegalArgumentException`。
 */
class G8BackupSecretExtraHeadersTest {

    @Test
    fun `drops header names that are not rfc tokens`() {
        val parsed = ExtraHeaders.parse("Bad Name: x\nX-Ok: 1\nX-Ctl\u0001: 2\nX-Tab\tName: 3")
        assertEquals(setOf("X-Ok"), parsed.keys)
        assertEquals("1", (parsed["X-Ok"] as JsonPrimitive).content)
    }

    @Test
    fun `drops empty values and values with control characters but keeps tabs`() {
        val parsed = ExtraHeaders.parse("X-A: ok\u0000x\nX-B: ok\u007fx\nX-C: \u000b\nX-D:\nX-E: a\tb")
        assertEquals(setOf("X-E"), parsed.keys)
        assertEquals("a\tb", (parsed["X-E"] as JsonPrimitive).content)
    }

    @Test
    fun `forbids transport headers regardless of case`() {
        val parsed = ExtraHeaders.parse(
            "Host: evil\ncontent-length: 10\nTransfer-Encoding: chunked\nCONNECTION: close\nX-Host: keep",
        )
        assertEquals(setOf("X-Host"), parsed.keys)
    }

    @Test
    fun `enforces upstream name and value length limits`() {
        val tooLongName = "X-" + "a".repeat(63) // 65 > 64
        val maxName = "X-" + "a".repeat(62) // 64
        val tooLongValue = "v".repeat(ExtraHeaders.MAX_VALUE_CHARS + 1)
        val maxValue = "v".repeat(ExtraHeaders.MAX_VALUE_CHARS)
        val parsed = ExtraHeaders.parse(
            "$tooLongName: 1\n$maxName: 2\nX-Long: $tooLongValue\nX-Len: $maxValue",
        )
        assertEquals(setOf(maxName, "X-Len"), parsed.keys)
        assertEquals(maxValue, (parsed["X-Len"] as JsonPrimitive).content)
    }

    @Test
    fun `caps entries at sixteen and dedupes names case-insensitively keeping the last`() {
        val lines = (1..20).joinToString("\n") { "X-H$it: v$it" }
        val parsed = ExtraHeaders.parse(lines)
        assertEquals(ExtraHeaders.MAX_ENTRIES, parsed.size)
        assertTrue(parsed.containsKey("X-H1"))
        assertFalse(parsed.containsKey("X-H17"))

        val dup = ExtraHeaders.parse("X-A: 1\nx-a: 2\nX-A: 3")
        assertEquals(1, dup.size)
        assertEquals("3", (dup["X-A"] as JsonPrimitive).content)
    }

    @Test
    fun `format sanitizes line breaks and drops entries that could not be sent`() {
        val json = buildJsonObject {
            put("X-Multi", JsonPrimitive("a\r\nInjected: 1"))
            put("Host", JsonPrimitive("evil"))
            put("Bad Name", JsonPrimitive("v"))
            put("X-Ok", JsonPrimitive("v"))
        }
        val text = ExtraHeaders.format(json)
        assertEquals("X-Multi: a  Injected: 1\nX-Ok: v", text)
        val reparsed = ExtraHeaders.parse(text)
        assertEquals(setOf("X-Multi", "X-Ok"), reparsed.keys)
        assertEquals("a  Injected: 1", (reparsed["X-Multi"] as JsonPrimitive).content)
    }

    @Test
    fun `validity helper follows token and control character rules`() {
        assertTrue(ExtraHeaders.isValidHeader("X-Api_Key.1", "Bearer t-1"))
        assertFalse(ExtraHeaders.isValidHeader("", "v"))
        assertFalse(ExtraHeaders.isValidHeader("X A", "v"))
        assertFalse(ExtraHeaders.isValidHeader("X-A", ""))
        assertFalse(ExtraHeaders.isValidHeader("X-A", "line\nbreak"))
        assertFalse(ExtraHeaders.isValidHeader("X-A", "carriage\rreturn"))
        assertFalse(ExtraHeaders.isValidHeader("Content-Length", "5"))
    }
}