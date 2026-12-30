package com.agent2api.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `ModelListReadPolicy` 的规格测试：全量镜像 v3.7.7 `custom_providers.rs` 的 6 个模型清单测试
 * （:2624 / :2677 / :2708 / :2743 / :2772 / :2804），再补 cap+1 边界、分块边界、无
 * Content-Length、非 2xx 超大响应、脱敏与 UTF-8 截断等用例。
 */
class ModelListReadPolicyTest {

    private val mib = 1024L * 1024L
    private val kib = 1024L

    private fun feed(initial: ModelListReadPolicy.MlrpReadState, chunks: List<Int>): ModelListReadPolicy.MlrpReadState =
        chunks.fold(initial) { state, size -> ModelListReadPolicy.onChunk(state, size) }

    private fun feedRepeated(
        initial: ModelListReadPolicy.MlrpReadState,
        chunk: Int,
        times: Int,
    ): ModelListReadPolicy.MlrpReadState {
        var state = initial
        repeat(times) { state = ModelListReadPolicy.onChunk(state, chunk) }
        return state
    }

    /** 按固定块长喂满 total 字节（最后一块取余数）。 */
    private fun feedAll(initial: ModelListReadPolicy.MlrpReadState, total: Int, chunk: Int): ModelListReadPolicy.MlrpReadState {
        var state = initial
        var remaining = total
        while (remaining > 0) {
            val take = minOf(chunk, remaining)
            state = ModelListReadPolicy.onChunk(state, take)
            remaining -= take
        }
        return state
    }

    // ------------------------------------------------------------------
    // 常量与文案（上游 :348-352 / :1889）
    // ------------------------------------------------------------------

    @Test
    fun mirrors_upstream_constants_and_limit_formatting() {
        assertEquals(8L * 1024L * 1024L, ModelListReadPolicy.MAX_MODEL_LIST_RESPONSE_BYTES)
        assertEquals(16L * 1024L, ModelListReadPolicy.MAX_MODEL_UPSTREAM_RESPONSE_BYTES)
        assertEquals("[已脱敏]", ModelListReadPolicy.REDACTION_MARK)
        assertEquals("\n\n[AGENT2API_MODEL_UPSTREAM_RESPONSE_V1]:", ModelListReadPolicy.DIAGNOSTIC_MARKER)

        assertEquals("8 MB", ModelListReadPolicy.formatModelListLimit(8 * mib))
        assertEquals("1 MB", ModelListReadPolicy.formatModelListLimit(mib))
        assertEquals("16384 字节", ModelListReadPolicy.formatModelListLimit(16 * kib))
        assertEquals("24576 字节", ModelListReadPolicy.formatModelListLimit(24 * kib))
        assertEquals("1048577 字节", ModelListReadPolicy.formatModelListLimit(mib + 1))
    }

    @Test
    fun classifies_status_like_upstream_response_ok() {
        assertEquals(ModelListReadPolicy.MlrpStatusClass.INFORMATIONAL, ModelListReadPolicy.classifyStatus(199))
        assertEquals(ModelListReadPolicy.MlrpStatusClass.SUCCESS, ModelListReadPolicy.classifyStatus(200))
        assertEquals(ModelListReadPolicy.MlrpStatusClass.SUCCESS, ModelListReadPolicy.classifyStatus(299))
        assertEquals(ModelListReadPolicy.MlrpStatusClass.REDIRECT, ModelListReadPolicy.classifyStatus(302))
        assertEquals(ModelListReadPolicy.MlrpStatusClass.CLIENT_ERROR, ModelListReadPolicy.classifyStatus(404))
        assertEquals(ModelListReadPolicy.MlrpStatusClass.SERVER_ERROR, ModelListReadPolicy.classifyStatus(502))
        assertEquals(ModelListReadPolicy.MlrpStatusClass.INVALID, ModelListReadPolicy.classifyStatus(99))
        assertEquals(ModelListReadPolicy.MlrpStatusClass.INVALID, ModelListReadPolicy.classifyStatus(600))
        assertTrue(ModelListReadPolicy.isSuccess(200))
        assertTrue(ModelListReadPolicy.isSuccess(299))
        assertFalse(ModelListReadPolicy.isSuccess(199))
        assertFalse(ModelListReadPolicy.isSuccess(300))
    }

    // ------------------------------------------------------------------
    // 上游 :2624 keeps_exact_cap_without_dropping_last_byte
    // ------------------------------------------------------------------

    @Test
    fun keeps_exact_cap_without_dropping_last_byte() {
        // 模型清单侧：恰好 8 MiB 的 2xx 响应必须完整接受，最后一个字节不能被丢。
        val catalogState = feedRepeated(
            ModelListReadPolicy.begin(200, contentType = "application/json"),
            chunk = 1_048_576,
            times = 8,
        )
        assertEquals(ModelListReadPolicy.MAX_MODEL_LIST_RESPONSE_BYTES, catalogState.bytesRead)
        assertFalse(catalogState.truncated)
        assertFalse(catalogState.capped)
        val accepted = ModelListReadPolicy.decide(ModelListReadPolicy.onEof(catalogState))
        assertEquals(ModelListReadPolicy.MlrpOutcome.AcceptCatalog(8 * mib, reachedEof = true), accepted)

        // 诊断侧：读取在 16 KiB 处截断时，恰好 16 KiB 的证据正文保留最后一个字节。
        val truncatedAtCap = ModelListReadPolicy.onChunk(
            ModelListReadPolicy.begin(502),
            (16 * kib + 1).toInt(),
        )
        val exact = ModelListReadPolicy.evidence(truncatedAtCap, "a".repeat(16 * 1024))
        assertEquals(16 * 1024L, exact.bodyBytes)
        assertEquals(16 * 1024, exact.body.toByteArray(Charsets.UTF_8).size)
        assertTrue(exact.truncated)
        assertTrue(exact.body.endsWith("a"))

        // 超出 100 字节：正文压到 16 KiB 没错位，丢弃尾部且 bodyBytes 记录原长。
        val over = ModelListReadPolicy.evidence(truncatedAtCap, "a".repeat(16 * 1024 + 100))
        assertEquals((16 * 1024 + 100).toLong(), over.bodyBytes)
        assertEquals(16 * 1024, over.body.toByteArray(Charsets.UTF_8).size)
        assertTrue(over.truncated)
    }

    // ------------------------------------------------------------------
    // 上游 :2677 parses_large_2xx_model_catalog_beyond_diagnostic_cap
    // ------------------------------------------------------------------

    @Test
    fun parses_large_2xx_model_catalog_beyond_diagnostic_cap() {
        // ~60 KB 的合法清单（远超 16 KiB 诊断上限、远小于 8 MiB 清单上限）必须完整接受；
        // 诊断上限只约束失败证据，不能误伤正常清单。
        val ids = (0 until 50).map { "provider-model-$it-" + "x".repeat(1100) }
        val json = buildString {
            append("{\"data\":[")
            ids.forEachIndexed { index, id ->
                if (index > 0) append(',')
                append("{\"id\":\"").append(id).append("\"}")
            }
            append("]}")
        }
        val total = ModelListReadPolicy.utf8Length(json).toInt()
        assertTrue(total > ModelListReadPolicy.MAX_MODEL_UPSTREAM_RESPONSE_BYTES)
        assertTrue(total < ModelListReadPolicy.MAX_MODEL_LIST_RESPONSE_BYTES)

        val state = ModelListReadPolicy.onEof(feedAll(ModelListReadPolicy.begin(200), total, 8192))
        assertEquals(total.toLong(), state.bytesRead)
        assertFalse(state.truncated)
        assertFalse(state.capped)
        assertTrue(state.complete)
        assertEquals(
            ModelListReadPolicy.MlrpOutcome.AcceptCatalog(total.toLong(), reachedEof = true),
            ModelListReadPolicy.decide(state),
        )

        // 同一份正文若当作诊断证据，必须压到 16 KiB 且标记 truncated（两个上限互不干扰）。
        val evidence = ModelListReadPolicy.evidence(state, json)
        assertTrue(evidence.truncated)
        assertTrue(ModelListReadPolicy.utf8Length(evidence.body) <= 16 * kib)
        assertEquals(total.toLong(), evidence.bodyBytes)
    }

    // ------------------------------------------------------------------
    // 上游 :2708 caps_invalid_large_2xx_diagnostic_and_redacts_key
    // ------------------------------------------------------------------

    @Test
    fun caps_invalid_large_2xx_diagnostic_and_redacts_key() {
        val secret = "sk-live-model-list-secret-123456"
        val payload = "{\"key\":\"" + secret + "\",\"data\":\"" + "x".repeat(32 * 1024) + "\"}"
        val total = ModelListReadPolicy.utf8Length(payload).toInt()
        assertTrue(total > ModelListReadPolicy.MAX_MODEL_UPSTREAM_RESPONSE_BYTES)

        // 2xx 但正文不是清单：读取本身完整（远小于 8 MiB），诊断证据要截断并脱敏。
        val state = ModelListReadPolicy.onEof(ModelListReadPolicy.onChunk(ModelListReadPolicy.begin(200), total))
        assertTrue(state.complete)
        assertEquals(ModelListReadPolicy.MlrpStatusClass.SUCCESS, state.statusClass)
        assertFalse(state.capped)

        val evidence = ModelListReadPolicy.evidence(state, payload, apiKey = secret)
        assertEquals(200, evidence.status)
        assertEquals(total.toLong(), evidence.bodyBytes)
        assertTrue(evidence.truncated)
        assertTrue(ModelListReadPolicy.utf8Length(evidence.body) <= 16 * kib)
        assertFalse(evidence.body.contains(secret))
        assertTrue(evidence.body.contains(ModelListReadPolicy.REDACTION_MARK))
        assertTrue(evidence.complete)

        val rendered = ModelListReadPolicy.renderDiagnostic(
            message = "上游响应不是合法的模型清单 JSON，key=$secret",
            evidence = evidence,
            apiKey = secret,
        )
        assertTrue(rendered.contains(ModelListReadPolicy.DIAGNOSTIC_MARKER))
        assertFalse(rendered.contains(secret))
        assertTrue(rendered.contains(ModelListReadPolicy.REDACTION_MARK))
    }

    // ------------------------------------------------------------------
    // 上游 :2743 caps_non_2xx_error_read_at_16kb
    // ------------------------------------------------------------------

    @Test
    fun caps_non_2xx_error_read_at_16kb() {
        val errorText = "gateway exploded: " + "e".repeat(40 * 1024)
        val state = ModelListReadPolicy.onChunk(
            ModelListReadPolicy.begin(502, contentLength = 40 * 1024, contentType = "text/plain"),
            40 * 1024,
        )
        assertEquals(ModelListReadPolicy.MAX_MODEL_UPSTREAM_RESPONSE_BYTES, state.capBytes)
        assertEquals(16 * 1024L, state.bytesRead)
        assertTrue(state.capped)
        assertTrue(state.truncated)
        assertTrue(state.stopped)
        assertTrue(state.complete)
        assertTrue(state.exceededDeclaredLength)

        val outcome = ModelListReadPolicy.decide(state)
        assertTrue(outcome is ModelListReadPolicy.MlrpOutcome.Diagnostic)
        assertEquals(ModelListReadPolicy.MlrpStatusClass.SERVER_ERROR, (outcome as ModelListReadPolicy.MlrpOutcome.Diagnostic).statusClass)

        // 证据只保留真正读到的 16 KiB，bodyBytes 也是 16 KiB（上游断言值）。
        val readPart = errorText.take(16 * 1024)
        val evidence = ModelListReadPolicy.evidence(state, readPart, apiKey = "sk-error-body-key")
        assertEquals(502, evidence.status)
        assertEquals(16 * 1024L, evidence.bodyBytes)
        assertEquals(16 * 1024, evidence.body.toByteArray(Charsets.UTF_8).size)
        assertTrue(evidence.truncated)
        assertTrue(evidence.complete)

        // 停止后继续喂块不得增长。
        assertEquals(state, ModelListReadPolicy.onChunk(state, 8192))
    }

    // ------------------------------------------------------------------
    // 上游 :2772 rejects_2xx_response_exceeding_model_list_limit
    // ------------------------------------------------------------------

    @Test
    fun rejects_2xx_response_exceeding_model_list_limit() {
        val smallLimit = 24L * 1024L
        val payload = "{\"data\":[" + "p".repeat(32 * 1024) + "]}"
        val state = ModelListReadPolicy.onEof(
            feedRepeated(ModelListReadPolicy.begin(200, listCapBytes = smallLimit), chunk = 8192, times = 8),
        )
        assertEquals(smallLimit, state.bytesRead)
        assertTrue(state.capped)

        val outcome = ModelListReadPolicy.decide(state)
        assertTrue(outcome is ModelListReadPolicy.MlrpOutcome.RejectTooLarge)
        val tooLarge = outcome as ModelListReadPolicy.MlrpOutcome.RejectTooLarge
        assertTrue(tooLarge.message.contains("上游模型列表响应过大"))
        assertTrue(tooLarge.message.contains("24576 字节"))

        // 错误证据仍按 16 KiB 诊断上限收缩；完整性与原始字节数如实上报。
        val evidence = ModelListReadPolicy.evidence(state, payload.take(24 * 1024), apiKey = "sk-custom-limit")
        assertEquals(24 * 1024L, evidence.bodyBytes)
        assertEquals(16 * 1024, evidence.body.toByteArray(Charsets.UTF_8).size)
        assertTrue(evidence.truncated)
        assertTrue(evidence.complete)
    }

    // ------------------------------------------------------------------
    // 上游 :2804 reports_incomplete_2xx_response_on_connection_drop
    // ------------------------------------------------------------------

    @Test
    fun reports_incomplete_2xx_response_on_connection_drop() {
        val declared = 40 * 1024L
        val state = ModelListReadPolicy.onError(
            ModelListReadPolicy.onChunk(ModelListReadPolicy.begin(200, contentLength = declared), 23),
            detail = "connection reset",
        )
        assertFalse(state.complete)
        assertEquals(23L, state.bytesRead)
        assertEquals(declared, state.contentLength)

        val outcome = ModelListReadPolicy.decide(state)
        assertTrue(outcome is ModelListReadPolicy.MlrpOutcome.RejectIncomplete)
        assertTrue((outcome as ModelListReadPolicy.MlrpOutcome.RejectIncomplete).detail.contains("connection reset"))
        assertFalse(ModelListReadPolicy.evidence(state, "partial").complete)
    }

    // ------------------------------------------------------------------
    // 任务点名的补充用例：cap+1 / 分块边界 / 无 Content-Length / 非 2xx 超大
    // ------------------------------------------------------------------

    @Test
    fun rejects_2xx_at_cap_plus_one_byte() {
        val limit = ModelListReadPolicy.MAX_MODEL_LIST_RESPONSE_BYTES
        // 恰好 cap：接受。
        val exact = ModelListReadPolicy.onEof(feedRepeated(ModelListReadPolicy.begin(200), 1_048_576, 8))
        assertEquals(ModelListReadPolicy.MlrpOutcome.AcceptCatalog(limit, true), ModelListReadPolicy.decide(exact))

        // cap + 1：超限拒绝，且 bytesRead 停在 cap（不保存第 cap+1 字节）。
        val over = ModelListReadPolicy.onChunk(feedRepeated(ModelListReadPolicy.begin(200), 1_048_576, 8), 1)
        assertEquals(limit, over.bytesRead)
        assertTrue(over.capped)
        assertTrue(over.truncated)
        val outcome = ModelListReadPolicy.decide(ModelListReadPolicy.onEof(over))
        assertTrue(outcome is ModelListReadPolicy.MlrpOutcome.RejectTooLarge)
        assertTrue((outcome as ModelListReadPolicy.MlrpOutcome.RejectTooLarge).message.contains("8 MB"))

        // 单块直接 cap + 1 也一视同仁。
        val single = ModelListReadPolicy.onChunk(ModelListReadPolicy.begin(200), (limit + 1).toInt())
        assertEquals(limit, single.bytesRead)
        assertTrue(single.capped)
    }

    @Test
    fun accepts_chunk_boundaries_that_land_exactly_on_cap() {
        val limit = ModelListReadPolicy.MAX_MODEL_LIST_RESPONSE_BYTES
        val split = feed(ModelListReadPolicy.begin(200), listOf(4 * 1024 * 1024, 4 * 1024 * 1024))
        assertEquals(limit, split.bytesRead)
        assertFalse(split.capped)
        assertEquals(ModelListReadPolicy.MlrpOutcome.AcceptCatalog(limit, false), ModelListReadPolicy.decide(split))
        assertEquals(ModelListReadPolicy.MlrpOutcome.AcceptCatalog(limit, true), ModelListReadPolicy.decide(ModelListReadPolicy.onEof(split)))

        // 跨越 cap 的块：只采纳到 cap 为止。
        val straddle = feed(ModelListReadPolicy.begin(200), listOf(7 * 1024 * 1024, 2 * 1024 * 1024))
        assertEquals(limit, straddle.bytesRead)
        assertTrue(straddle.capped)
        assertEquals(2 * 1024 * 1024, straddle.lastChunkBytes)

        // 空块不改变状态；负数块直接拒绝。
        assertEquals(split, ModelListReadPolicy.onChunk(split, 0))
        var rejected = false
        try {
            ModelListReadPolicy.onChunk(split, -1)
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)
    }

    @Test
    fun accepts_2xx_without_content_length_and_checks_declared_length_on_eof() {
        // 无 Content-Length：EOF 即完整，接受。
        val noLength = ModelListReadPolicy.onEof(feedRepeated(ModelListReadPolicy.begin(200), 10, 10))
        assertEquals(100L, noLength.bytesRead)
        assertNull(noLength.contentLength)
        assertTrue(noLength.complete)
        assertEquals(ModelListReadPolicy.MlrpOutcome.AcceptCatalog(100, true), ModelListReadPolicy.decide(noLength))

        // Content-Length 与实读一致：完整。
        val matched = ModelListReadPolicy.onEof(ModelListReadPolicy.onChunk(ModelListReadPolicy.begin(200, contentLength = 100), 100))
        assertTrue(matched.complete)
        assertEquals(ModelListReadPolicy.MlrpOutcome.AcceptCatalog(100, true), ModelListReadPolicy.decide(matched))

        // Content-Length 声明更大但 EOF 提前：判中断（hyper 层会先报 error，这里补齐等价判定）。
        val short = ModelListReadPolicy.onEof(ModelListReadPolicy.onChunk(ModelListReadPolicy.begin(200, contentLength = 40000), 23))
        assertFalse(short.complete)
        assertEquals(ModelListReadPolicy.INCOMPLETE_MESSAGE, short.error)
        assertTrue(ModelListReadPolicy.decide(short) is ModelListReadPolicy.MlrpOutcome.RejectIncomplete)

        // 声明超过 cap 只是前瞻标记，是否超限仍按实读字节判定。
        val declaredOver = ModelListReadPolicy.begin(200, contentLength = ModelListReadPolicy.MAX_MODEL_LIST_RESPONSE_BYTES + 1)
        assertTrue(declaredOver.exceededDeclaredLength)
        assertEquals(ModelListReadPolicy.MAX_MODEL_LIST_RESPONSE_BYTES + 1, declaredOver.readLimitBytes)
    }

    @Test
    fun caps_non_2xx_oversize_without_loading_beyond_diagnostic_cap() {
        // 非 2xx 超大响应：读取上限固定为 16 KiB，不受调用方 listCap 影响。
        val state = ModelListReadPolicy.begin(502, contentLength = 10 * mib, listCapBytes = 24 * kib)
        assertEquals(ModelListReadPolicy.MAX_MODEL_UPSTREAM_RESPONSE_BYTES, state.capBytes)
        assertTrue(state.exceededDeclaredLength)
        val read = ModelListReadPolicy.onChunk(state, 1 * 1024 * 1024)
        assertEquals(16 * 1024L, read.bytesRead)
        assertTrue(read.capped)
        assertEquals(16 * 1024L + 1, read.readLimitBytes)
        // 非 2xx 即便读取被截断也走诊断，不会被误判成「响应过大」。
        assertTrue(ModelListReadPolicy.decide(ModelListReadPolicy.onEof(read)) is ModelListReadPolicy.MlrpOutcome.Diagnostic)
    }

    @Test
    fun rejects_zero_or_negative_limits_and_normalizes_bad_content_length() {
        var rejected = false
        try {
            ModelListReadPolicy.begin(200, listCapBytes = 0)
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)
        assertNull(ModelListReadPolicy.begin(200, contentLength = -1).contentLength)
    }

    @Test
    fun redacts_api_key_and_sensitive_headers() {
        val headers = linkedMapOf(
            "Authorization" to "Bearer header-secret",
            "X-Api-Key" to " header-key ",
            "X-Trace" to "trace-value",
            "User-Agent" to "agent2api",
            "Cookie" to "session=abc",
            "X-Client-Secret" to "",
        )
        val secrets = ModelListReadPolicy.secretsOf(" sk-body ", headers)
        assertEquals(listOf("sk-body", "Bearer header-secret", "header-key", "session=abc"), secrets)

        val text = "key=sk-body auth=Bearer header-secret x=header-key cookie=session=abc keep=trace-value"
        val redacted = ModelListReadPolicy.redact(text, secrets)
        assertFalse(redacted.contains("sk-body"))
        assertFalse(redacted.contains("header-secret"))
        assertFalse(redacted.contains("header-key"))
        assertFalse(redacted.contains("session=abc"))
        assertTrue(redacted.contains("trace-value"))
        assertEquals(4, redacted.split(ModelListReadPolicy.REDACTION_MARK).size - 1)

        // 空 secret 不得把整串正文切碎。
        assertEquals(text, ModelListReadPolicy.redact(text, listOf("", "   ")))
    }

    @Test
    fun truncates_redacted_body_on_utf8_char_boundary() {
        val limited = ModelListReadPolicy.MAX_MODEL_UPSTREAM_RESPONSE_BYTES
        val text = ("模型清单" + "😀").repeat(5_000)
        assertTrue(ModelListReadPolicy.utf8Length(text) > limited)

        val cut = ModelListReadPolicy.truncateUtf8(text, limited)
        assertTrue(ModelListReadPolicy.utf8Length(cut) <= limited)
        assertEquals(cut, String(cut.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
        assertTrue(text.startsWith(cut))
        assertTrue(limited - ModelListReadPolicy.utf8Length(cut) < 4)

        // 证据层同样在字符边界截断，不产生半个 emoji。
        val state = ModelListReadPolicy.onEof(ModelListReadPolicy.begin(502))
        val evidence = ModelListReadPolicy.evidence(state, text)
        assertEquals(ModelListReadPolicy.utf8Length(text), evidence.bodyBytes)
        assertTrue(ModelListReadPolicy.utf8Length(evidence.body) <= limited)
        assertEquals(evidence.body, String(evidence.body.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
        assertTrue(text.startsWith(evidence.body))
        assertTrue(evidence.truncated)
    }

    @Test
    fun non_2xx_diagnostic_wins_over_incomplete_read() {
        val state = ModelListReadPolicy.onError(
            ModelListReadPolicy.onChunk(ModelListReadPolicy.begin(500, contentType = "text/html"), 12),
            detail = "unexpected end of stream",
        )
        assertFalse(state.complete)
        val outcome = ModelListReadPolicy.decide(state)
        assertTrue(outcome is ModelListReadPolicy.MlrpOutcome.Diagnostic)
        val evidence = ModelListReadPolicy.evidence(state, "<html>boom</html>")
        assertFalse(evidence.complete)
        assertEquals(500, evidence.status)
        assertEquals("text/html", evidence.contentType)
    }

    @Test
    fun renders_evidence_json_with_marker_and_escaped_body() {
        val state = ModelListReadPolicy.onEof(ModelListReadPolicy.onChunk(ModelListReadPolicy.begin(502, contentType = "application/json"), 10))
        val evidence = ModelListReadPolicy.evidence(state, "a\"b\nc\\d\te\u0001")
        val rendered = ModelListReadPolicy.renderDiagnostic("模型清单读取失败", evidence)
        assertTrue(rendered.startsWith("模型清单读取失败"))
        assertTrue(rendered.contains(ModelListReadPolicy.DIAGNOSTIC_MARKER))
        assertTrue(
            rendered.contains(
                "{\"status\":502,\"contentType\":\"application/json\",\"body\":\"a\\\"b\\nc\\\\d\\te\\u0001\",\"bodyBytes\":10,\"truncated\":false,\"complete\":true}",
            ),
        )
        assertEquals(
            ModelListReadPolicy.renderEvidenceJson(evidence),
            rendered.substringAfter(ModelListReadPolicy.DIAGNOSTIC_MARKER),
        )
    }

    @Test
    fun eof_after_cap_keeps_complete_true_and_reports_truncated() {
        // 上游在 truncated break 之后 complete 仍为 true：超限不是中断。
        val state = ModelListReadPolicy.onEof(
            ModelListReadPolicy.onChunk(ModelListReadPolicy.begin(200, contentLength = 9 * mib), (9 * mib).toInt()),
        )
        assertTrue(state.complete)
        assertTrue(state.truncated)
        assertTrue(state.reachedEof)
        assertEquals(ModelListReadPolicy.MlrpStatusClass.SUCCESS, state.statusClass)
        assertTrue(ModelListReadPolicy.decide(state) is ModelListReadPolicy.MlrpOutcome.RejectTooLarge)
    }
}