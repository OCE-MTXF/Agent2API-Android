package com.agent2api.service

import com.agent2api.data.store.RequestDailyEntity
import java.io.ByteArrayOutputStream
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * g8-ui-core: UsageReporter 的响应截断上限与上报 payload 字段完整性。
 *
 * reportNow() 依赖 GatewayStorage（Room/Android）无法在纯 JVM 单测里直接跑，
 * 这里覆盖它内部抽出的纯函数 [appendCapped] 与 [buildReportPayload]。
 */
class G8UiCoreUsageReporterTest {

    @Test
    fun `appendCapped 单块超过上限时只保留上限字节`() {
        val buffer = ByteArrayOutputStream()
        appendCapped(buffer, ByteArray(20) { it.toByte() }, limit = 8)
        assertArrayEquals(ByteArray(8) { it.toByte() }, buffer.toByteArray())
    }

    @Test
    fun `appendCapped 跨块累计不超过上限`() {
        val buffer = ByteArrayOutputStream()
        appendCapped(buffer, ByteArray(6) { 1 }, limit = 8)
        appendCapped(buffer, ByteArray(6) { 2 }, limit = 8)
        appendCapped(buffer, ByteArray(6) { 3 }, limit = 8)
        assertArrayEquals(byteArrayOf(1, 1, 1, 1, 1, 1, 2, 2), buffer.toByteArray())
    }

    @Test
    fun `appendCapped 已经满时不再写入`() {
        val buffer = ByteArrayOutputStream()
        appendCapped(buffer, byteArrayOf(9, 9), limit = 2)
        appendCapped(buffer, byteArrayOf(7, 7, 7), limit = 2)
        assertArrayEquals(byteArrayOf(9, 9), buffer.toByteArray())
    }

    @Test
    fun `appendCapped 空块与零上限不报错`() {
        val buffer = ByteArrayOutputStream()
        appendCapped(buffer, ByteArray(0), limit = 8)
        assertEquals(0, buffer.size())
        appendCapped(buffer, byteArrayOf(9), limit = 0)
        assertEquals(0, buffer.size())
        appendCapped(buffer, byteArrayOf(9), limit = -1)
        assertEquals(0, buffer.size())
    }

    @Test
    fun `上报 payload 含缓存读写 tokens 字段`() {
        val payload = buildReportPayload(
            reportedAt = 1_700_000_000_000,
            daily = listOf(
                RequestDailyEntity(
                    day = "2026-12-27",
                    requests = 4,
                    success = 3,
                    promptTokens = 100,
                    completionTokens = 50,
                    totalTokens = 150,
                    cacheReadTokens = 40,
                    cacheCreationTokens = 10,
                ),
            ),
        )
        val row = (payload["daily"] as JsonArray)[0] as JsonObject
        assertEquals(40L, row["cacheReadTokens"]!!.jsonPrimitive.long)
        assertEquals(10L, row["cacheCreationTokens"]!!.jsonPrimitive.long)
        // 原有字段保持不变，新增字段只是追加。
        assertEquals(150L, row["totalTokens"]!!.jsonPrimitive.long)
        assertEquals(100L, row["promptTokens"]!!.jsonPrimitive.long)
    }
}