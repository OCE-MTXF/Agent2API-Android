package com.agent2api.core

import com.agent2api.core.DebugTrafficClassify.AttemptErrorInput
import com.agent2api.core.DebugTrafficClassify.ErrorAttemptCollector
import com.agent2api.core.DebugTrafficClassify.ErrorAttemptEntry
import com.agent2api.core.DebugTrafficClassify.ErrorCaptureCategory as Cat
import com.agent2api.core.DebugTrafficClassify.IDLE_TIMEOUT_PREFIX
import com.agent2api.core.DebugTrafficClassify.LINE_TOO_LONG_MESSAGE
import com.agent2api.core.DebugTrafficClassify.MANUAL_TERMINATED
import com.agent2api.core.DebugTrafficClassify.MAX_ERROR_ATTEMPTS_PER_REQUEST
import com.agent2api.core.DebugTrafficClassify.MergeOutcome
import com.agent2api.core.DebugTrafficClassify.buildAttemptEntry
import com.agent2api.core.DebugTrafficClassify.classify2xxReason
import com.agent2api.core.DebugTrafficClassify.classifyAttemptError
import com.agent2api.core.DebugTrafficClassify.dedupKey
import com.agent2api.core.DebugTrafficClassify.extractJsonErrorMessage
import com.agent2api.core.DebugTrafficClassify.hasStructuredBusinessError
import com.agent2api.core.DebugTrafficClassify.headerContentType
import com.agent2api.core.DebugTrafficClassify.inspect2xxResponseError
import com.agent2api.core.DebugTrafficClassify.isBinaryContentType
import com.agent2api.core.DebugTrafficClassify.isCancelError
import com.agent2api.core.DebugTrafficClassify.isTimeoutOrNetworkError
import com.agent2api.core.DebugTrafficClassify.mergeErrorAttemptInto
import com.agent2api.core.DebugTrafficClassify.sseEventHasValidOutput
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `DebugTrafficClassify` 的对照测试。
 * Oracle：上游 v3.7.8 `core/debug_traffic/classify.rs` + `core/debug_traffic/tests.rs`
 * + `core/debug_traffic.rs:553-583, 711-720` 的条目去重 / 上限语义。
 */
class DebugTrafficClassifyTest {

    // ---------------------------------------------------------------- helpers

    private fun json(raw: String): JsonElement = Json.parseToJsonElement(raw)

    private fun ct(value: String): JsonElement = json("""{"content-type":"$value"}""")

    private val sseHeaders: JsonElement = ct("text/event-stream")
    private val jsonHeaders: JsonElement = ct("application/json")

    private fun input(
        gatewayStatus: Int? = null,
        errorKind: ErrorKind? = null,
        retryable: Boolean = false,
        cancelled: Boolean = false,
        retriesUsed: Int = 0,
        exhaustedRetries: Boolean = false,
        errorCode: String? = null,
        reason: String = "",
        account: String? = null,
    ): AttemptErrorInput = AttemptErrorInput(
        gatewayStatus = gatewayStatus,
        errorKind = errorKind,
        retryable = retryable,
        cancelled = cancelled,
        retriesUsed = retriesUsed,
        exhaustedRetries = exhaustedRetries,
        errorCode = errorCode,
        reason = reason,
        account = account,
    )

    /** 构造一条 400 BadRequest 条目（oracle tests.rs 第 2 个用例的形态）。 */
    private fun badRequestEntry(
        account: String,
        attempt: Int,
        nowMs: Long,
        occurrences: Int = 1,
        reason: String = "invalid tool schema",
    ): ErrorAttemptEntry = buildAttemptEntry(
        category = Cat.UPSTREAM_4XX,
        status = 400,
        provider = "codex",
        currentAccount = account,
        url = "https://api.example.com/v1/chat",
        requestHeaders = json("""{"Authorization":"Bearer top-secret"}"""),
        requestBody = json("""{"model":"gpt-5","tools":[{"bad":true}]}"""),
        responseHeaders = jsonHeaders,
        responseBody = """{"error":{"message":"invalid tool schema"}}""",
        inputReason = reason,
        inputAccount = null,
        attemptSeq = attempt,
        nowMs = nowMs,
    ).copy(occurrences = occurrences)

    // ---------------------------------------------------------------- 契约枚举

    @Test
    fun categoryWireValuesMatchUpstreamAsStr() {
        assertEquals(
            listOf(
                "non_retryable_error", "upstream_4xx", "stream_error", "empty_stream",
                "sse_parse_error", "business_error", "unclassified_after_retries",
            ),
            Cat.entries.map { it.asStr() },
        )
        for (c in Cat.entries) assertEquals(c, Cat.fromWire(c.wireValue))
        assertNull(Cat.fromWire("bogus"))
        assertNull(Cat.fromWire("STREAM_ERROR"))
        assertEquals(16, MAX_ERROR_ATTEMPTS_PER_REQUEST)
        assertEquals("请求已被手动终止", MANUAL_TERMINATED)
        assertEquals("流式响应空闲超时", IDLE_TIMEOUT_PREFIX)
        assertEquals("上游返回的单行数据过大，已中断", LINE_TOO_LONG_MESSAGE)
    }

    // ---------------------------------------------------------------- isCancelError

    @Test
    fun cancelDetectedBy499OnResponseOrGatewayStatus() {
        assertTrue(isCancelError(499, null, "", null))
        assertTrue(isCancelError(null, 499, "", null))
        assertTrue(isCancelError(499, 499, "whatever", null))
        assertFalse(isCancelError(200, null, "ok", null))
        assertFalse(isCancelError(500, 500, "upstream boom", "e1"))
        assertFalse(isCancelError(null, null, "", null))
    }

    @Test
    fun cancelDetectedByErrorCodeAsciiCaseInsensitiveWithTrim() {
        val codes = listOf(
            "cancelled", "canceled", "manual_terminated", "client_closed", "request_cancelled",
            "  Cancelled  ", "MANUAL_TERMINATED", "\tClient_Closed\n", "Request_Cancelled",
        )
        for (code in codes) {
            assertTrue("code=$code", isCancelError(200, null, "some failure", code))
        }
        assertFalse(isCancelError(200, null, "some failure", "timeout"))
        assertFalse(isCancelError(200, null, "some failure", "cancel"))
        assertFalse(isCancelError(200, null, "some failure", ""))
        assertFalse(isCancelError(200, null, "some failure", null))
    }

    @Test
    fun cancelDetectedByReasonMarkers() {
        assertTrue(isCancelError(500, null, MANUAL_TERMINATED, null))
        assertTrue(isCancelError(500, null, "  请求已被手动终止  ", null))
        assertTrue(isCancelError(500, null, "上游已手动终止该请求", null))
        assertTrue(isCancelError(500, null, "用户取消", null))
        assertTrue(isCancelError(500, null, "客户端断开连接", null))
        assertTrue(isCancelError(500, null, "stream Client Closed by peer", null))
        assertTrue(isCancelError(500, null, "CLIENT CLOSED", null))
        assertFalse(isCancelError(500, null, "upstream returned 500", null))
        // 「手动终止」按子串命中（不要求整句相等）。
        assertTrue(isCancelError(500, null, "请求已被手动终止(重试中)", null))
        // 非中文标记、也非 MANUAL_TERMINATED 精确值的英文描述不命中。
        assertFalse(isCancelError(500, null, "manual terminated", null))
    }

    // ---------------------------------------------------------------- isTimeoutOrNetworkError

    @Test
    fun timeoutDetectedBy408AndIdleTimeoutPrefixAndErrorCode() {
        assertTrue(isTimeoutOrNetworkError(408, null, "", null))
        assertTrue(isTimeoutOrNetworkError(null, 408, "", null))
        assertTrue(isTimeoutOrNetworkError(200, null, "$IDLE_TIMEOUT_PREFIX(30秒)", null))
        assertTrue(isTimeoutOrNetworkError(200, null, "$IDLE_TIMEOUT_PREFIX", null))
        val codes = listOf(
            "timeout", "upstream_timeout", "stream_idle_timeout", "connect_timeout", "network_error",
            "  TIMEOUT ", "Network_Error",
        )
        for (code in codes) {
            assertTrue("code=$code", isTimeoutOrNetworkError(500, null, "some failure", code))
        }
        assertFalse(isTimeoutOrNetworkError(500, null, "some failure", "cancelled"))
        assertFalse(isTimeoutOrNetworkError(500, null, "some failure", ""))
        assertFalse(isTimeoutOrNetworkError(500, null, "some failure", null))
        assertFalse(isTimeoutOrNetworkError(500, 500, "some failure", null))
    }

    @Test
    fun timeoutDetectedByNetworkNeedles() {
        val needles = listOf(
            "request timeout",
            "operation timed out",
            "请求超时",
            "connection reset by peer",
            "连接重置",
            "broken pipe",
            "connection refused",
            "连接被拒绝",
            "connection aborted",
            "connection closed",
            "unexpected eof",
            "dns error looking up host",
            "failed to lookup address information",
            "error sending request for url",
            "proxy connect failed",
            "网络断开",
            "连接断开",
            "连接中断",
            "上游流式传输中断",
            "  CONNECTION RESET BY PEER  ",
        )
        for (reason in needles) {
            assertTrue("reason=$reason", isTimeoutOrNetworkError(200, null, reason, null))
        }
        assertFalse(isTimeoutOrNetworkError(200, null, "rate limit exceeded", null))
        assertFalse(isTimeoutOrNetworkError(200, null, "service temporarily unavailable", null))
        assertFalse(isTimeoutOrNetworkError(200, null, "invalid api key", null))
    }

    @Test
    fun timeoutExcludesParseProtocolAndLineTooLongErrors() {
        assertFalse(isTimeoutOrNetworkError(200, null, "failed to parse timeout response", null))
        assertFalse(isTimeoutOrNetworkError(200, null, "failed to parse SSE timeout frame", null))
        // 上游排除关键字是子串 "parse"；"parsing" 不含 "parse"，仍因 timeout 命中。
        assertTrue(isTimeoutOrNetworkError(200, null, "timeout while parsing SSE", null))
        assertFalse(isTimeoutOrNetworkError(200, null, "解析超时响应失败", null))
        assertFalse(isTimeoutOrNetworkError(200, null, "timeout: 单行超过上限", null))
        assertFalse(isTimeoutOrNetworkError(200, null, LINE_TOO_LONG_MESSAGE, null))
        // 同一句话去掉 parse 关键字后才被当作网络断开。
        assertTrue(isTimeoutOrNetworkError(200, null, "timeout response", null))
    }

    // ---------------------------------------------------------------- classifyAttemptError：排除项

    @Test
    fun oracleErrorsOnlySkipsCleanSuccessAndNoiseErrors() {
        // 1. 正常成功请求：不记录（200 + 有效 SSE 输出 + 无流错误）。
        val clean = "data: {\"choices\":[{\"delta\":{\"content\":\"hello\"}}]}\n\ndata: [DONE]\n\n"
        // 干净成功：valid SSE 输出 + stream_error=None → 不记录。
        assertNull(inspect2xxResponseError(200, sseHeaders, clean, null))
        // 成功尝试不进入 classify_attempt_error；若把干净 2xx 当失败尝试分类，
        // 会回落到 classify_2xx_reason(reason)，"HTTP 200" 无标记 → business_error（上游语义）。
        assertEquals(Cat.BUSINESS_ERROR, classifyAttemptError(200, sseHeaders, clean, input(reason = "HTTP 200")))

        // 2. 429 / 408 / 超时 / 499 / 临时 5xx 抖动：均不记录。
        val noiseCases: List<Triple<Pair<Int?, String>, AttemptErrorInput, JsonElement?>> = listOf(
            Triple(429 to "rate limit exceeded", input(gatewayStatus = 429, errorKind = ErrorKind.RATE_LIMIT, retryable = false, reason = "rate limit exceeded"), jsonHeaders),
            Triple(408 to "request timeout", input(gatewayStatus = 408, errorKind = ErrorKind.TRANSIENT, retryable = true, reason = "request timeout"), jsonHeaders),
            Triple(null to "connection reset by peer", input(gatewayStatus = null, errorKind = ErrorKind.TRANSIENT, retryable = true, reason = "connection reset by peer"), null),
            Triple(499 to "请求已被手动终止", input(gatewayStatus = 499, errorKind = null, retryable = false, cancelled = true, reason = "请求已被手动终止"), jsonHeaders),
            Triple(503 to "service temporarily unavailable", input(gatewayStatus = 503, errorKind = ErrorKind.TRANSIENT, retryable = true, reason = "service temporarily unavailable"), jsonHeaders),
        )
        for ((spec, attemptInput, headers) in noiseCases) {
            val (status, reason) = spec
            val body = if (status != null) """{"error":{"message":"noise"}}""" else null
            assertNull(
                "不应记录噪声错误: status=$status, reason=$reason",
                classifyAttemptError(status, headers, body, attemptInput),
            )
        }
    }

    @Test
    fun classifySkipsEveryCancelSignalForm() {
        val body = """{"error":{"message":"request failed"}}"""
        // cancelled 标志本身即跳过，即使状态是 400。
        assertNull(classifyAttemptError(400, jsonHeaders, body, input(cancelled = true, reason = "bad request")))
        // 499 状态 / 499 gateway_status。
        assertNull(classifyAttemptError(499, jsonHeaders, body, input(reason = "bad request")))
        assertNull(classifyAttemptError(null, jsonHeaders, body, input(gatewayStatus = 499, reason = "bad request")))
        // error_code 信号。
        assertNull(classifyAttemptError(400, jsonHeaders, body, input(errorCode = "client_closed", reason = "bad request")))
        // reason 信号。
        assertNull(classifyAttemptError(400, jsonHeaders, body, input(reason = "用户取消")))
    }

    @Test
    fun classifySkips429ByStatusKindOrGatewayStatus() {
        val body = """{"error":{"message":"slow down"}}"""
        // 状态 429。
        assertNull(classifyAttemptError(429, jsonHeaders, body, input(reason = "too many requests")))
        // error_kind=RateLimit，即使状态是 400。
        assertNull(classifyAttemptError(400, jsonHeaders, body, input(errorKind = ErrorKind.RATE_LIMIT, reason = "quota burst")))
        // gatewayStatus=429 且 responseStatus 为 None 或同为 429。
        assertNull(classifyAttemptError(null, jsonHeaders, body, input(gatewayStatus = 429, reason = "too many requests")))
        assertNull(classifyAttemptError(429, jsonHeaders, body, input(gatewayStatus = 429, reason = "too many requests")))
        // gatewayStatus=429 但 responseStatus 为 400：不因 gateway 429 短路（走 4xx 分支）。
        assertEquals(
            Cat.UPSTREAM_4XX,
            classifyAttemptError(400, jsonHeaders, body, input(gatewayStatus = 429, reason = "bad request")),
        )
    }

    @Test
    fun classifySkipsTimeoutAndNetworkSignalsIncludingErrorCode() {
        val body = """{"error":{"message":"x"}}"""
        assertNull(classifyAttemptError(408, jsonHeaders, body, input(reason = "bad request")))
        assertNull(classifyAttemptError(200, jsonHeaders, body, input(reason = "request timed out")))
        assertNull(classifyAttemptError(null, jsonHeaders, body, input(gatewayStatus = 408, reason = "bad request")))
        assertNull(classifyAttemptError(500, jsonHeaders, body, input(errorCode = "upstream_timeout", reason = "request failed")))
        assertNull(classifyAttemptError(500, jsonHeaders, body, input(reason = "$IDLE_TIMEOUT_PREFIX(60秒)")))
        assertNull(classifyAttemptError(200, jsonHeaders, body, input(reason = "连接重置")))
    }

    @Test
    fun classifySkipsNoStatusWithMissingOrBlankBody() {
        val badRequestNoRetry = input(errorKind = ErrorKind.BAD_REQUEST, retryable = false, reason = "bad request")
        assertNull(classifyAttemptError(null, null, null, badRequestNoRetry))
        assertNull(classifyAttemptError(null, null, "", badRequestNoRetry))
        assertNull(classifyAttemptError(null, null, "   \n\t ", badRequestNoRetry))
        // 有响应体即进入后续协议分支。
        assertEquals(
            Cat.NON_RETRYABLE_ERROR,
            classifyAttemptError(null, null, """{"error":"acp failure"}""", badRequestNoRetry),
        )
    }

    // ---------------------------------------------------------------- classifyAttemptError：2xx 分支

    @Test
    fun oracle200StreamErrorEmptyStreamSseParseAndUnclassifiedRetries() {
        // 1. HTTP 200 流内 error 帧。
        val streamErrBody = "data: {\"error\":{\"message\":\"upstream stream failure\"}}\n\n"
        val streamErr = inspect2xxResponseError(200, sseHeaders, streamErrBody, null)
        assertNotNull(streamErr)
        assertEquals(Cat.STREAM_ERROR, streamErr!!.category)
        assertTrue(streamErr.reason.contains("upstream stream failure"))
        assertEquals(
            Cat.STREAM_ERROR,
            classifyAttemptError(200, sseHeaders, streamErrBody, input(reason = "HTTP 200")),
        )

        // 2. 空流 / 无有效输出。
        val emptyBody = "data: [DONE]\n\n"
        assertEquals(Cat.EMPTY_STREAM, inspect2xxResponseError(200, sseHeaders, emptyBody, null)!!.category)
        assertEquals(Cat.EMPTY_STREAM, classifyAttemptError(200, sseHeaders, emptyBody, input(reason = "HTTP 200")))

        // 3. SSE 解析失败。
        val parseErrBody = "data: {broken json\n\n"
        assertEquals(Cat.SSE_PARSE_ERROR, inspect2xxResponseError(200, sseHeaders, parseErrBody, null)!!.category)
        assertEquals(Cat.SSE_PARSE_ERROR, classifyAttemptError(200, sseHeaders, parseErrBody, input(reason = "HTTP 200")))

        // 4. 多次重试后仍无法归类的错误。
        val unclassified = classifyAttemptError(
            500,
            jsonHeaders,
            """{"mystery":"boom"}""",
            input(
                gatewayStatus = 500,
                errorKind = ErrorKind.UNKNOWN,
                retryable = true,
                retriesUsed = 2,
                exhaustedRetries = true,
                reason = "unknown upstream error",
            ),
        )
        assertEquals(Cat.UNCLASSIFIED_AFTER_RETRIES, unclassified)
    }

    @Test
    fun classify2xxWithoutInspectableErrorFallsBackToReasonClassification() {
        // 200 + 合法 JSON 成功体：inspect 返回 null → classify_2xx_reason。
        assertEquals(
            Cat.BUSINESS_ERROR,
            classifyAttemptError(200, jsonHeaders, """{"ok":true}""", input(reason = "invalid api key")),
        )
        assertEquals(
            Cat.SSE_PARSE_ERROR,
            classifyAttemptError(200, jsonHeaders, """{"ok":true}""", input(reason = "invalid json in response")),
        )
        assertEquals(
            Cat.EMPTY_STREAM,
            classifyAttemptError(200, jsonHeaders, """{"ok":true}""", input(reason = "空流")),
        )
        assertEquals(
            Cat.STREAM_ERROR,
            classifyAttemptError(200, jsonHeaders, """{"ok":true}""", input(reason = "流式响应中断")),
        )
        // 204 被 inspect 直接跳过，仍按 reason 归类。
        assertEquals(
            Cat.BUSINESS_ERROR,
            classifyAttemptError(204, null, "", input(reason = "no content")),
        )
    }

    // ---------------------------------------------------------------- classifyAttemptError：4xx 分支

    @Test
    fun fourXxMappedStatusesBecomeUpstream4xxRegardlessOfInputs() {
        for (status in listOf(400, 404, 405, 406, 413, 414, 415, 422)) {
            assertEquals(
                "status=$status",
                Cat.UPSTREAM_4XX,
                classifyAttemptError(status, jsonHeaders, """{"error":{"message":"bad"}}""", input(reason = "bad request")),
            )
            assertEquals(
                "status=$status retryable",
                Cat.UPSTREAM_4XX,
                classifyAttemptError(status, jsonHeaders, """{"error":{"message":"bad"}}""", input(retryable = true, reason = "bad request")),
            )
        }
    }

    @Test
    fun fourXxBadRequestOrUnsupportedKindOverridesStatus() {
        assertEquals(
            Cat.UPSTREAM_4XX,
            classifyAttemptError(409, jsonHeaders, """{"error":{"message":"conflict"}}""", input(errorKind = ErrorKind.BAD_REQUEST, reason = "conflict")),
        )
        assertEquals(
            Cat.UPSTREAM_4XX,
            classifyAttemptError(402, jsonHeaders, """{"error":{"message":"unsupported"}}""", input(errorKind = ErrorKind.UNSUPPORTED, retryable = true, reason = "unsupported")),
        )
        // 未列入的 4xx 且无业务/参数 kind：按 retryable 归类。
        assertEquals(
            Cat.NON_RETRYABLE_ERROR,
            classifyAttemptError(401, jsonHeaders, """{"error":{"message":"unauthorized"}}""", input(reason = "unauthorized")),
        )
    }

    @Test
    fun fourXxBusinessKindsBecomeBusinessErrorEvenWhenNonRetryable() {
        for (kind in listOf(ErrorKind.CONTENT, ErrorKind.AUTH, ErrorKind.BALANCE, ErrorKind.QUOTA)) {
            assertEquals(
                "kind=$kind",
                Cat.BUSINESS_ERROR,
                classifyAttemptError(402, jsonHeaders, """{"error":{"message":"biz"}}""", input(errorKind = kind, retryable = false, reason = "biz")),
            )
        }
        assertEquals(
            Cat.BUSINESS_ERROR,
            classifyAttemptError(403, jsonHeaders, """{"error":{"message":"content filter"}}""", input(errorKind = ErrorKind.CONTENT, reason = "content filter")),
        )
    }

    @Test
    fun fourXxFallbackUsesRetryableFlag() {
        for (kind in listOf(ErrorKind.TRANSIENT, ErrorKind.UNKNOWN, null)) {
            assertEquals(
                "kind=$kind retryable",
                Cat.BUSINESS_ERROR,
                classifyAttemptError(409, jsonHeaders, """{"error":{"message":"x"}}""", input(errorKind = kind, retryable = true, reason = "conflict")),
            )
            assertEquals(
                "kind=$kind non-retryable",
                Cat.NON_RETRYABLE_ERROR,
                classifyAttemptError(409, jsonHeaders, """{"error":{"message":"x"}}""", input(errorKind = kind, retryable = false, reason = "conflict")),
            )
        }
    }

    // ---------------------------------------------------------------- classifyAttemptError：5xx 分支

    @Test
    fun fiveXxTransientKindAlwaysSkipped() {
        assertNull(classifyAttemptError(500, jsonHeaders, """{"error":{"message":"boom"}}""", input(errorKind = ErrorKind.TRANSIENT, retryable = false, reason = "boom")))
        assertNull(classifyAttemptError(503, jsonHeaders, """{"error":{"message":"unavailable"}}""", input(gatewayStatus = 503, errorKind = ErrorKind.TRANSIENT, retryable = true, exhaustedRetries = true, retriesUsed = 3, reason = "unavailable")))
    }

    @Test
    fun fiveXxBusinessKindsBecomeBusinessError() {
        val kinds = listOf(
            ErrorKind.BAD_REQUEST, ErrorKind.CONTENT, ErrorKind.UNSUPPORTED,
            ErrorKind.AUTH, ErrorKind.BALANCE, ErrorKind.QUOTA,
        )
        for (kind in kinds) {
            assertEquals(
                "kind=$kind",
                Cat.BUSINESS_ERROR,
                classifyAttemptError(500, jsonHeaders, """{"error":{"message":"biz"}}""", input(errorKind = kind, retryable = true, retriesUsed = 1, reason = "biz")),
            )
        }
    }

    @Test
    fun fiveXxRetryableUnknownOnlyRecordedAfterExhaustedRetries() {
        // 仍在重试中的可重试 5xx：不记录。
        assertNull(
            classifyAttemptError(
                502, jsonHeaders, """{"mystery":"boom"}""",
                input(errorKind = ErrorKind.UNKNOWN, retryable = true, retriesUsed = 1, exhaustedRetries = false, reason = "bad gateway"),
            ),
        )
        // 重试耗尽且确实重试过：unclassified_after_retries。
        assertEquals(
            Cat.UNCLASSIFIED_AFTER_RETRIES,
            classifyAttemptError(
                502, jsonHeaders, """{"mystery":"boom"}""",
                input(errorKind = ErrorKind.UNKNOWN, retryable = true, retriesUsed = 1, exhaustedRetries = true, reason = "bad gateway"),
            ),
        )
        // errorKind 为 None 同理。
        assertEquals(
            Cat.UNCLASSIFIED_AFTER_RETRIES,
            classifyAttemptError(
                500, jsonHeaders, """{"mystery":"boom"}""",
                input(errorKind = null, retryable = true, retriesUsed = 4, exhaustedRetries = true, reason = "unknown upstream error"),
            ),
        )
    }

    @Test
    fun fiveXxExhaustedUnknownWithoutRetriesUsedIsNotClassified() {
        // retriesUsed = 0：没有真正重试过，不归为 unclassified。
        assertNull(
            classifyAttemptError(
                500, jsonHeaders, """{"mystery":"boom"}""",
                input(errorKind = ErrorKind.UNKNOWN, retryable = true, retriesUsed = 0, exhaustedRetries = true, reason = "unknown upstream error"),
            ),
        )
        // exhaustedRetries=false 且 retryable=true：不记录。
        assertNull(
            classifyAttemptError(
                500, jsonHeaders, """{"mystery":"boom"}""",
                input(errorKind = ErrorKind.UNKNOWN, retryable = true, retriesUsed = 2, exhaustedRetries = false, reason = "unknown upstream error"),
            ),
        )
        // retryable=false、未耗尽、未知 kind：有结构化业务错误才记录，否则不记录。
        assertNull(
            classifyAttemptError(
                500, jsonHeaders, """{"mystery":"boom"}""",
                input(errorKind = ErrorKind.UNKNOWN, retryable = false, reason = "unknown upstream error"),
            ),
        )
    }

    @Test
    fun fiveXxNonRetryableUnknownWithStructuredBusinessErrorIsBusinessError() {
        assertEquals(
            Cat.BUSINESS_ERROR,
            classifyAttemptError(
                500, jsonHeaders, """{"code":"E1001","message":"余额不足"}""",
                input(errorKind = ErrorKind.UNKNOWN, retryable = false, reason = "upstream returned 500"),
            ),
        )
        assertEquals(
            Cat.BUSINESS_ERROR,
            classifyAttemptError(
                500, jsonHeaders, """{"error":{"message":"quota exceeded"}}""",
                input(errorKind = null, retryable = false, reason = "upstream returned 500"),
            ),
        )
        assertNull(
            classifyAttemptError(
                500, jsonHeaders, """{"code":0,"message":"ok"}""",
                input(errorKind = null, retryable = false, reason = "upstream returned 500"),
            ),
        )
    }

    // ---------------------------------------------------------------- classifyAttemptError：无状态码 / 其它状态

    @Test
    fun noStatusWithBodyExhaustedUnknownBecomesUnclassified() {
        val body = """{"type":"error","message":"stream protocol blew up"}"""
        assertEquals(
            Cat.UNCLASSIFIED_AFTER_RETRIES,
            classifyAttemptError(
                null, null, body,
                input(errorKind = ErrorKind.UNKNOWN, retryable = true, retriesUsed = 1, exhaustedRetries = true, reason = "stream protocol error"),
            ),
        )
        assertEquals(
            Cat.UNCLASSIFIED_AFTER_RETRIES,
            classifyAttemptError(
                null, null, body,
                input(errorKind = null, retryable = true, retriesUsed = 2, exhaustedRetries = true, reason = "stream protocol error"),
            ),
        )
        // 未耗尽 / 未重试：不归类。
        assertNull(
            classifyAttemptError(
                null, null, body,
                input(errorKind = ErrorKind.UNKNOWN, retryable = true, retriesUsed = 0, exhaustedRetries = true, reason = "stream protocol error"),
            ),
        )
        assertNull(
            classifyAttemptError(
                null, null, body,
                input(errorKind = ErrorKind.UNKNOWN, retryable = true, retriesUsed = 1, exhaustedRetries = false, reason = "stream protocol error"),
            ),
        )
    }

    @Test
    fun noStatusWithBodyNonRetryableBusinessKindBecomesNonRetryableError() {
        val body = """{"error":"acp failure"}"""
        val kinds = listOf(
            ErrorKind.BAD_REQUEST, ErrorKind.CONTENT, ErrorKind.UNSUPPORTED,
            ErrorKind.AUTH, ErrorKind.BALANCE, ErrorKind.QUOTA,
        )
        for (kind in kinds) {
            assertEquals(
                "kind=$kind",
                Cat.NON_RETRYABLE_ERROR,
                classifyAttemptError(null, null, body, input(errorKind = kind, retryable = false, reason = "acp failure")),
            )
            assertNull(
                "kind=$kind retryable",
                classifyAttemptError(null, null, body, input(errorKind = kind, retryable = true, reason = "acp failure")),
            )
        }
        assertNull(classifyAttemptError(null, null, body, input(errorKind = ErrorKind.TRANSIENT, retryable = false, reason = "acp failure")))
    }

    @Test
    fun otherStatusesWithBodyFallThroughToProtocolBranch() {
        val body = """{"error":"redirected"}"""
        assertNull(classifyAttemptError(302, jsonHeaders, body, input(reason = "redirect")))
        assertNull(classifyAttemptError(302, jsonHeaders, body, input(errorKind = ErrorKind.AUTH, retryable = true, reason = "redirect")))
        assertEquals(
            Cat.NON_RETRYABLE_ERROR,
            classifyAttemptError(302, jsonHeaders, body, input(errorKind = ErrorKind.AUTH, retryable = false, reason = "redirect")),
        )
        // 1xx 同理落入最后一段。
        assertEquals(
            Cat.NON_RETRYABLE_ERROR,
            classifyAttemptError(101, null, body, input(errorKind = ErrorKind.BAD_REQUEST, retryable = false, reason = "switching protocols")),
        )
    }

    // ---------------------------------------------------------------- inspect_2xx_response_error

    @Test
    fun inspectRejectsNon2xx204AndMissingStatus() {
        assertNull(inspect2xxResponseError(null, sseHeaders, "data: {}", null))
        assertNull(inspect2xxResponseError(199, sseHeaders, "data: {}", null))
        assertNull(inspect2xxResponseError(300, sseHeaders, "data: {}", null))
        assertNull(inspect2xxResponseError(404, jsonHeaders, """{"error":"x"}""", null))
        assertNull(inspect2xxResponseError(500, jsonHeaders, """{"error":"x"}""", null))
        assertNull(inspect2xxResponseError(204, null, "", null))
        assertNull(inspect2xxResponseError(204, sseHeaders, "data: {\"error\":\"x\"}\n\n", null))
        // 206 属于 2xx 且非 204，照常巡检。
        assertEquals(Cat.EMPTY_STREAM, inspect2xxResponseError(206, sseHeaders, "", null)!!.category)
    }

    @Test
    fun inspectStreamErrorThatIsTimeoutOrCancelSuppressesCapture() {
        val cleanSse = "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\n"
        assertNull(inspect2xxResponseError(200, sseHeaders, cleanSse, "request timeout"))
        assertNull(inspect2xxResponseError(200, sseHeaders, cleanSse, "$IDLE_TIMEOUT_PREFIX(10秒)"))
        assertNull(inspect2xxResponseError(200, sseHeaders, cleanSse, "connection reset by peer"))
        assertNull(inspect2xxResponseError(200, sseHeaders, cleanSse, "用户取消"))
        assertNull(inspect2xxResponseError(200, sseHeaders, cleanSse, MANUAL_TERMINATED))
        // 空 body + 超时类 stream_error 也直接返回 null（先于空流判定）。
        assertNull(inspect2xxResponseError(200, sseHeaders, "", "request timeout"))
    }

    @Test
    fun inspectEmptyBodyReturnsEmptyStreamWithReasonOverride() {
        val e1 = inspect2xxResponseError(200, sseHeaders, "", null)
        assertEquals(Cat.EMPTY_STREAM, e1!!.category)
        assertEquals("HTTP 200 返回空流或无有效输出", e1.reason)

        val e2 = inspect2xxResponseError(200, sseHeaders, null, null)
        assertEquals(Cat.EMPTY_STREAM, e2!!.category)
        assertEquals("HTTP 200 返回空流或无有效输出", e2.reason)

        val e3 = inspect2xxResponseError(200, sseHeaders, "  \n\t ", "自定义空流原因")
        assertEquals(Cat.EMPTY_STREAM, e3!!.category)
        assertEquals("自定义空流原因", e3.reason)

        val e4 = inspect2xxResponseError(200, sseHeaders, "   ", "   ")
        assertEquals("HTTP 200 返回空流或无有效输出", e4!!.reason)
    }

    @Test
    fun inspectBinaryContentTypeOnlyReportsWhenStreamErrorPresent() {
        val png = ct("image/png")
        assertNull(inspect2xxResponseError(200, png, "data: {\"choices\":[{\"delta\":{\"content\":\"x\"}}]}\n\n", null))
        assertNull(inspect2xxResponseError(200, ct("audio/mpeg"), "garbage", null))
        assertNull(inspect2xxResponseError(200, ct("application/octet-stream"), "\u0000\u0001", null))

        val reported = inspect2xxResponseError(200, png, "garbage", "stream parse failed")
        assertEquals(Cat.SSE_PARSE_ERROR, reported!!.category)
        assertEquals("stream parse failed", reported.reason)

        // 二进制分支不解析 body：即使 body 是合法 SSE，也按 stream_error 归类。
        val binarySse = inspect2xxResponseError(200, png, "data: {\"choices\":[{\"delta\":{\"content\":\"x\"}}]}\n\n", "空流")
        assertEquals(Cat.EMPTY_STREAM, binarySse!!.category)
        assertEquals("空流", binarySse.reason)

        // 上游 `stream_error.map` 不做空白过滤：空串 stream_error 仍返回 (classify_2xx_reason(""), "")。
        val blank = inspect2xxResponseError(200, png, "garbage", "")
        assertEquals(Cat.BUSINESS_ERROR, blank!!.category)
        assertEquals("", blank.reason)
    }

    @Test
    fun inspectSseErrorFrameReturnsStreamError() {
        val found = inspect2xxResponseError(200, sseHeaders, "data: {\"error\":{\"message\":\"upstream stream failure\"}}\n\n", null)
        assertEquals(Cat.STREAM_ERROR, found!!.category)
        assertEquals("upstream stream failure", found.reason)

        // 带 type=error / response.failed 的流内事件。
        val typed = inspect2xxResponseError(200, sseHeaders, "data: {\"type\":\"response.failed\",\"response\":{\"error\":{\"message\":\"model failed\"}}}\n\n", null)
        assertEquals(Cat.STREAM_ERROR, typed!!.category)
        assertEquals("model failed", typed.reason)

        // 错误帧先于「之后的有效输出」立即返回。
        val early = inspect2xxResponseError(
            200, sseHeaders,
            "data: {\"error\":\"boom\"}\n\ndata: {\"choices\":[{\"delta\":{\"content\":\"later ok\"}}]}\n\n",
            null,
        )
        assertEquals(Cat.STREAM_ERROR, early!!.category)
        assertEquals("boom", early.reason)
    }

    @Test
    fun inspectSseValidOutputReturnsNull() {
        assertNull(
            inspect2xxResponseError(
                200, sseHeaders,
                "data: {\"choices\":[{\"delta\":{\"content\":\"hello\"}}]}\n\ndata: [DONE]\n\n",
                null,
            ),
        )
        // 无 Content-Type，仅靠前 12 行 data:/event: 嗅探。
        assertNull(
            inspect2xxResponseError(
                200, null,
                "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\n",
                null,
            ),
        )
        assertNull(
            inspect2xxResponseError(
                200, ct("text/plain"),
                "event: message\ndata: {\"text\":\"hi\"}\n\n",
                null,
            ),
        )
        // 带角色/元数据但无内容的事件之后仍有有效输出。
        assertNull(
            inspect2xxResponseError(
                200, sseHeaders,
                "data: {\"choices\":[{\"delta\":{\"role\":\"assistant\"}}]}\n\ndata: {\"choices\":[{\"delta\":{\"content\":\"hey\"}}]}\n\n",
                null,
            ),
        )
    }

    @Test
    fun inspectSseSniffingOnlyLooksAtFirstTwelveLines() {
        val lateError = ": keepalive\n".repeat(12) + "data: {\"error\":{\"message\":\"late\"}}\n"
        // 前 12 行全是注释，未嗅探到 data:/event:，非流式 JSON 解析也失败 → 不报错（上游同样行为）。
        assertNull(inspect2xxResponseError(200, null, lateError, null))
        // 有 text/event-stream 头时按 SSE 解析并命中错误帧。
        val withCt = inspect2xxResponseError(200, sseHeaders, lateError, null)
        assertEquals(Cat.STREAM_ERROR, withCt!!.category)
        assertEquals("late", withCt.reason)
        // 第 12 行仍是 data: 时仍会被嗅探。
        val atTwelfth = ": keepalive\n".repeat(11) + "data: {\"error\":{\"message\":\"line12\"}}\n"
        val atTwelfthResult = inspect2xxResponseError(200, null, atTwelfth, null)
        assertEquals(Cat.STREAM_ERROR, atTwelfthResult!!.category)
        assertEquals("line12", atTwelfthResult.reason)
    }

    @Test
    fun inspectSseParseFailureOnlySseParseErrorAndOverrides() {
        val p1 = inspect2xxResponseError(200, sseHeaders, "data: {broken json\n\n", null)
        assertEquals(Cat.SSE_PARSE_ERROR, p1!!.category)
        assertEquals("SSE 响应帧 JSON 解析失败", p1.reason)

        val p2 = inspect2xxResponseError(200, sseHeaders, "data: {broken json\n\n", "捕获到的流错误")
        assertEquals(Cat.SSE_PARSE_ERROR, p2!!.category)
        assertEquals("捕获到的流错误", p2.reason)

        // 空白 stream_error 不覆盖默认文案。
        val p3 = inspect2xxResponseError(200, sseHeaders, "data: {broken json\n\n", "  \n ")
        assertEquals("SSE 响应帧 JSON 解析失败", p3!!.reason)

        // 坏帧之后出现有效输出 → 不算解析失败，整体返回 null。
        assertNull(
            inspect2xxResponseError(
                200, sseHeaders,
                "data: {broken\n\ndata: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\n",
                null,
            ),
        )
        // 坏帧 + 合法但无有效输出的事件 → 仍是解析失败（parseFailures > 0 && !sawValidOutput）。
        val p4 = inspect2xxResponseError(
            200, sseHeaders,
            "data: {broken\n\ndata: {\"type\":\"ping\"}\n\n",
            null,
        )
        assertEquals(Cat.SSE_PARSE_ERROR, p4!!.category)
    }

    @Test
    fun inspectSseErrorEventWithoutErrorFrameReturnsStreamError() {
        val e1 = inspect2xxResponseError(200, sseHeaders, "event: error\ndata: {\"type\":\"ping\"}\n\n", null)
        assertEquals(Cat.STREAM_ERROR, e1!!.category)
        assertEquals("HTTP 200 流内返回 error 事件", e1.reason)

        // 大小写不敏感的事件名。
        val e2 = inspect2xxResponseError(200, sseHeaders, "event: FAILED\ndata: {\"type\":\"ping\"}\n\n", null)
        assertEquals(Cat.STREAM_ERROR, e2!!.category)

        val e3 = inspect2xxResponseError(200, sseHeaders, "event: response.failed\ndata: {\"type\":\"ping\"}\n\n", null)
        assertEquals(Cat.STREAM_ERROR, e3!!.category)

        // 即使之后有有效输出，error 事件仍判定为 stream_error（错误事件在循环结束后统一判定）。
        val e4 = inspect2xxResponseError(
            200, sseHeaders,
            "event: error\ndata: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\n",
            null,
        )
        assertEquals(Cat.STREAM_ERROR, e4!!.category)

        // stream_error 非空白时覆盖默认文案，但分类仍是 stream_error。
        val e5 = inspect2xxResponseError(200, sseHeaders, "event: error\n\n", "boom empty")
        assertEquals(Cat.STREAM_ERROR, e5!!.category)
        assertEquals("boom empty", e5.reason)
    }

    @Test
    fun inspectSseNoValidOutputReturnsEmptyStreamWithTwoVariants() {
        // 有数据帧但没有有效输出。
        val e1 = inspect2xxResponseError(200, sseHeaders, "data: {\"type\":\"ping\"}\n\n", null)
        assertEquals(Cat.EMPTY_STREAM, e1!!.category)
        assertEquals("HTTP 200 SSE 流无有效输出", e1.reason)

        // 只有 [DONE] / 注释 / 非 data 行：没有任何数据帧。
        val e2 = inspect2xxResponseError(
            200, sseHeaders,
            ": keepalive\n\nevent: message\ndata: [DONE]\n\nretry: 3000\n\n",
            null,
        )
        assertEquals(Cat.EMPTY_STREAM, e2!!.category)
        assertEquals("HTTP 200 SSE 空流（无有效数据帧）", e2.reason)

        // 空白 stream_error 不覆盖默认文案；非空白覆盖。
        val e3 = inspect2xxResponseError(200, sseHeaders, "data: [DONE]\n\n", "   ")
        assertEquals("HTTP 200 SSE 空流（无有效数据帧）", e3!!.reason)
        val e4 = inspect2xxResponseError(200, sseHeaders, "data: [DONE]\n\n", "捕获原因")
        assertEquals("捕获原因", e4!!.reason)
    }

    @Test
    fun inspectSseValidOutputWithStreamErrorUsesClassify2xxReason() {
        val body = "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\n"
        val e1 = inspect2xxResponseError(200, sseHeaders, body, "stream ended early")
        assertEquals(Cat.STREAM_ERROR, e1!!.category)
        assertEquals("stream ended early", e1.reason)

        val e2 = inspect2xxResponseError(200, sseHeaders, body, "空流")
        assertEquals(Cat.EMPTY_STREAM, e2!!.category)
        assertEquals("空流", e2.reason)

        val e3 = inspect2xxResponseError(200, sseHeaders, body, "malformed sse frame")
        assertEquals(Cat.SSE_PARSE_ERROR, e3!!.category)
        assertEquals("malformed sse frame", e3.reason)

        // 空白 stream_error 被过滤。
        assertNull(inspect2xxResponseError(200, sseHeaders, body, "   \n"))
        assertNull(inspect2xxResponseError(200, sseHeaders, body, ""))
    }

    @Test
    fun inspectSseHandlesCrlfNoSpaceDataAndIndentedLines() {
        assertNull(
            inspect2xxResponseError(
                200, sseHeaders,
                "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\r\n\r\ndata: [DONE]\r\n\r\n",
                null,
            ),
        )
        val crlfError = inspect2xxResponseError(200, sseHeaders, "data: {\"error\":{\"message\":\"crlf boom\"}}\r\n\r\n", null)
        assertEquals(Cat.STREAM_ERROR, crlfError!!.category)
        assertEquals("crlf boom", crlfError.reason)
        // `data:` 后没有空格也合法。
        val noSpace = inspect2xxResponseError(200, sseHeaders, "data:{\"error\":\"no space\"}\n\n", null)
        assertEquals("no space", noSpace!!.reason)
        // 行首缩进在循环里先 trim。
        val indented = inspect2xxResponseError(200, sseHeaders, "  data: {\"error\":\"indented\"}  \n\n", null)
        assertEquals("indented", indented!!.reason)
        // 冒号注释行被忽略。
        assertNull(
            inspect2xxResponseError(
                200, sseHeaders,
                ": data: {\"error\":\"commented out\"}\n\ndata: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\n",
                null,
            ),
        )
    }

    @Test
    fun inspectSseContentTypeWithPlainJsonBodyFallsIntoEmptyStreamQuirk() {
        // 头部声明 text/event-stream 但 body 是单行 JSON（无 data: 前缀）：looks_sse 为真，
        // 循环中无任何数据帧 → 按 SSE 空流处理（上游同样行为）。
        val e = inspect2xxResponseError(200, sseHeaders, """{"ok":true}""", null)
        assertEquals(Cat.EMPTY_STREAM, e!!.category)
        assertEquals("HTTP 200 SSE 空流（无有效数据帧）", e.reason)
    }

    @Test
    fun inspectNdjsonByContentType() {
        val ndjson = ct("application/x-ndjson")
        // 每行是对象 → 有有效输出 → null。
        assertNull(
            inspect2xxResponseError(
                200, ndjson,
                "{\"type\":\"text\",\"text\":\"hi\"}\n{\"type\":\"done\"}\n",
                null,
            ),
        )
        // 错误行 → stream_error，消息取 extract_json_error_message。
        val err = inspect2xxResponseError(
            200, ndjson,
            "{\"type\":\"text\",\"text\":\"hi\"}\n{\"error\":{\"message\":\"ndjson boom\"}}\n",
            null,
        )
        assertEquals(Cat.STREAM_ERROR, err!!.category)
        assertEquals("ndjson boom", err.reason)

        // 全是坏行 → 流式响应解析失败。
        val parseErr = inspect2xxResponseError(200, ndjson, "not json\n{broken\n", null)
        assertEquals(Cat.SSE_PARSE_ERROR, parseErr!!.category)
        assertEquals("流式响应解析失败", parseErr.reason)

        val parseErrCustom = inspect2xxResponseError(200, ndjson, "not json\n{broken\n", "ndjson parse failed")
        assertEquals("ndjson parse failed", parseErrCustom!!.reason)

        // 坏行 + 有对象行 → 有有效输出 → null。
        assertNull(inspect2xxResponseError(200, ndjson, "{\"a\":1}\n{broken\n", null))

        // 合法 JSON 但都不是对象（数字/字符串/数组）→ 无有效对象行 → 空流。
        val empty = inspect2xxResponseError(200, ndjson, "123\n\"text\"\n[1]\n", null)
        assertEquals(Cat.EMPTY_STREAM, empty!!.category)
        assertEquals("HTTP 200 返回空流", empty.reason)

        val emptyCustom = inspect2xxResponseError(200, ndjson, "123\n", "自定义空流")
        assertEquals("自定义空流", emptyCustom!!.reason)

        // 有有效对象行 + 非空白 stream_error → classify_2xx_reason。
        val withStreamErr = inspect2xxResponseError(200, ndjson, "{\"a\":1}\n", "流式响应被上游中断")
        assertEquals(Cat.STREAM_ERROR, withStreamErr!!.category)
        assertEquals("流式响应被上游中断", withStreamErr.reason)

        // 空白 stream_error 被过滤。
        assertNull(inspect2xxResponseError(200, ndjson, "{\"a\":1}\n", "  "))
    }

    @Test
    fun inspectNdjsonDetectedByShapeWithoutContentType() {
        // 换行 + 以 { 开头 + 整段不是单个 JSON → NDJSON。
        assertNull(inspect2xxResponseError(200, null, "{\"a\":1}\n{\"b\":2}\n", null))
        val err = inspect2xxResponseError(200, null, "{\"error\":{\"message\":\"raw multi\"}}\n{\"b\":2}\n", null)
        assertEquals(Cat.STREAM_ERROR, err!!.category)
        assertEquals("raw multi", err.reason)
        val parseErr = inspect2xxResponseError(200, null, "{\"a\":1}\n{bad\n", null)
        // 第一行是有效对象 → 有有效输出 → null（坏行不致命）。
        assertNull(parseErr)
        // 整段作为单个 JSON 能解析时不算 NDJSON：走非流式 JSON 分支。
        val single = inspect2xxResponseError(200, null, "{\n  \"ok\": true\n}\n", null)
        assertNull(single)
        // 不满足 `{` 开头的多行文本：不嗅探为 NDJSON，非 JSON 且无 json 头 → null。
        assertNull(inspect2xxResponseError(200, null, "plain line one\nplain line two\n", null))
        assertNull(inspect2xxResponseError(200, ct("text/plain"), "plain line one\nplain line two\n", null))
    }

    @Test
    fun inspectHtmlOrScriptPretendingToBe200() {
        val h1 = inspect2xxResponseError(200, null, "<!DOCTYPE html><html><body>oops</body></html>", null)
        assertEquals(Cat.SSE_PARSE_ERROR, h1!!.category)
        assertEquals("HTTP 200 返回非预期 HTML/脚本响应", h1.reason)

        val h2 = inspect2xxResponseError(200, ct("text/html; charset=utf-8"), "hello", null)
        assertEquals(Cat.SSE_PARSE_ERROR, h2!!.category)

        val h3 = inspect2xxResponseError(200, ct("application/javascript"), "alert(1)", null)
        assertEquals(Cat.SSE_PARSE_ERROR, h3!!.category)

        val h4 = inspect2xxResponseError(200, null, "<html>", "custom html reason")
        assertEquals("custom html reason", h4!!.reason)

        // 前后空白不影响 `<` 判定。
        val h5 = inspect2xxResponseError(200, null, "   \n <html>\n", null)
        assertEquals(Cat.SSE_PARSE_ERROR, h5!!.category)

        // 非 HTML、非 JSON、无 json 头、无 stream_error → null。
        assertNull(inspect2xxResponseError(200, ct("text/plain"), "hello plain world", null))
        assertNull(inspect2xxResponseError(200, null, "hello plain world", null))
    }

    @Test
    fun inspectNonStreamJsonBusinessErrorAndSuccess() {
        val b1 = inspect2xxResponseError(200, jsonHeaders, """{"error":{"message":"quota exceeded"}}""", null)
        assertEquals(Cat.BUSINESS_ERROR, b1!!.category)
        assertEquals("quota exceeded", b1.reason)

        val b2 = inspect2xxResponseError(200, jsonHeaders, """{"type":"error","message":"typed failure"}""", null)
        assertEquals(Cat.BUSINESS_ERROR, b2!!.category)
        assertEquals("typed failure", b2.reason)

        // 成功 JSON：无错误结构且无 stream_error → null。
        assertNull(inspect2xxResponseError(200, jsonHeaders, """{"choices":[{"message":{"content":"hi"}}]}""", null))
        assertNull(inspect2xxResponseError(200, jsonHeaders, """{"code":0,"message":"ok"}""", null))
        assertNull(inspect2xxResponseError(200, jsonHeaders, "[1,2,3]", null))
        // 无 content-type 也能解析 trimmed JSON。
        assertNull(inspect2xxResponseError(200, null, """  {"ok":true}  """, null))

        // 成功 JSON + 非空白 stream_error → classify_2xx_reason(msg)。
        val withErr = inspect2xxResponseError(200, jsonHeaders, """{"ok":true}""", "空响应")
        assertEquals(Cat.EMPTY_STREAM, withErr!!.category)
        assertEquals("空响应", withErr.reason)

        // 成功 JSON + 空白 stream_error → null。
        assertNull(inspect2xxResponseError(200, jsonHeaders, """{"ok":true}""", "   "))
    }

    @Test
    fun inspectBrokenJsonBodyClassification() {
        // text/html 在此不适用；body 非 `<` 开头，但含 json 头 → JSON 解析失败。
        val p1 = inspect2xxResponseError(200, jsonHeaders, "{broken", null)
        assertEquals(Cat.SSE_PARSE_ERROR, p1!!.category)
        assertEquals("HTTP 200 JSON 响应解析失败", p1.reason)

        // 无 json 头但 stream_error 非 null（即使空白）→ SSE 解析失败。
        val p2 = inspect2xxResponseError(200, ct("text/plain"), "{broken", "   ")
        assertEquals(Cat.SSE_PARSE_ERROR, p2!!.category)
        assertEquals("HTTP 200 JSON 响应解析失败", p2.reason)

        val p3 = inspect2xxResponseError(200, ct("text/plain"), "{broken", "bad json body")
        assertEquals(Cat.SSE_PARSE_ERROR, p3!!.category)
        assertEquals("bad json body", p3.reason)

        // 无 json 头且 stream_error 为 null → 不报错。
        assertNull(inspect2xxResponseError(200, ct("text/plain"), "{broken", null))
    }

    // ---------------------------------------------------------------- classify2xxReason

    @Test
    fun classify2xxReasonMatchesParseMarkers() {
        val reasons = listOf(
            LINE_TOO_LONG_MESSAGE,
            "Failed to PARSE response",
            "invalid JSON in body",
            "malformed chunk",
            "解析响应失败",
            "返回格式异常",
            "上游返回非 SSE 内容",
            "got html page",
        )
        for (reason in reasons) {
            assertEquals("reason=$reason", Cat.SSE_PARSE_ERROR, classify2xxReason(reason))
        }
        // `html` 仅小写匹配（上游对 html 那一项没有走 lower）。
        assertEquals(Cat.BUSINESS_ERROR, classify2xxReason("HTML page"))
        assertEquals(Cat.SSE_PARSE_ERROR, classify2xxReason("html page"))
        // 不 trim：前后空白不改变 contains 判定，但整句相等判断（LINE_TOO_LONG_MESSAGE）会失效。
        assertEquals(Cat.BUSINESS_ERROR, classify2xxReason("  $LINE_TOO_LONG_MESSAGE  "))
    }

    @Test
    fun classify2xxReasonMatchesEmptyMarkers() {
        val reasons = listOf("Empty response", "返回空流", "空响应", "无有效输出", "上游没有返回内容", "  empty body")
        for (reason in reasons) {
            assertEquals("reason=$reason", Cat.EMPTY_STREAM, classify2xxReason(reason))
        }
        assertEquals(Cat.EMPTY_STREAM, classify2xxReason("EMPTY response"))
        assertEquals(Cat.BUSINESS_ERROR, classify2xxReason("无效输出"))
    }

    @Test
    fun classify2xxReasonMatchesStreamMarkersAndFallsBackToBusinessError() {
        val reasons = listOf("Stream closed", "unexpected event", "流内返回错误", "流式传输失败", "模型拒答", "EVENT stream")
        for (reason in reasons) {
            assertEquals("reason=$reason", Cat.STREAM_ERROR, classify2xxReason(reason))
        }
        assertEquals(Cat.BUSINESS_ERROR, classify2xxReason("invalid api key"))
        assertEquals(Cat.BUSINESS_ERROR, classify2xxReason(""))
        // 解析关键字优先于空流/流关键字。
        assertEquals(Cat.SSE_PARSE_ERROR, classify2xxReason("parse empty stream error"))
    }

    // ---------------------------------------------------------------- extractJsonErrorMessage

    @Test
    fun extractErrorFromStringAndObjectShapes() {
        assertEquals("boom", extractJsonErrorMessage(json("""{"error":"boom"}""")))
        assertEquals("quota exceeded", extractJsonErrorMessage(json("""{"error":{"message":"  quota exceeded  "}}""")))
        assertEquals("m", extractJsonErrorMessage(json("""{"error":{"msg":"m"}}""")))
        assertEquals("d", extractJsonErrorMessage(json("""{"error":{"detail":"d"}}""")))
        assertEquals("t", extractJsonErrorMessage(json("""{"error":{"type":"t"}}""")))
        assertEquals("first", extractJsonErrorMessage(json("""{"error":{"message":"first","msg":"second"}}""")))
        // 优先级：message > msg > detail > type。
        assertEquals("msg wins", extractJsonErrorMessage(json("""{"error":{"msg":"msg wins","detail":"d"}}""")))
        assertEquals("detail wins", extractJsonErrorMessage(json("""{"error":{"detail":"detail wins","type":"t"}}""")))
        // 选中第一个字符串但为空/空白 → 固定兜底，不再回退到后续候选字段。
        assertEquals("上游返回错误对象", extractJsonErrorMessage(json("""{"error":{"message":"","detail":"fallback ignored"}}""")))
        assertEquals("上游返回错误对象", extractJsonErrorMessage(json("""{"error":{"message":"   "}}""")))
        // 非字符串字段不参与候选；对象无可用消息 → 兜底。
        assertEquals("上游返回错误对象", extractJsonErrorMessage(json("""{"error":{"code":"x"}}""")))
        assertEquals("上游返回错误对象", extractJsonErrorMessage(json("""{"error":42}""")))
        assertEquals("上游返回错误对象", extractJsonErrorMessage(json("""{"error":["a"]}""")))
        assertEquals("上游返回错误对象", extractJsonErrorMessage(json("""{"error":{}}""")))
    }

    @Test
    fun extractErrorIgnoresNullErrorAndFindsTypedStreamEvents() {
        assertNull(extractJsonErrorMessage(json("""{"error":null}""")))
        assertEquals("stream broke", extractJsonErrorMessage(json("""{"type":"error","message":"stream broke"}""")))
        assertEquals("resp failed detail", extractJsonErrorMessage(json("""{"type":"response.failed","response":{"error":{"message":"resp failed detail"}}}""")))
        assertEquals("flat msg", extractJsonErrorMessage(json("""{"type":"failed","message":"flat msg"}""")))
        assertEquals("上游流内返回错误事件", extractJsonErrorMessage(json("""{"type":"error"}""")))
        assertEquals("上游流内返回错误事件", extractJsonErrorMessage(json("""{"type":"error","message":"   "}""")))
        // type 不是三种失败类型时不走该分支。
        assertNull(extractJsonErrorMessage(json("""{"type":"message","message":"hello"}""")))
        assertNull(extractJsonErrorMessage(json("""{"type":"response.completed","message":"ok"}""")))
        // 顶层 error 对象无可用字符串消息 → 走「上游返回错误对象」兜底，不进入 type 分支。
        assertEquals(
            "上游返回错误对象",
            extractJsonErrorMessage(json("""{"type":"error","error":{"message":123},"message":"flat"}""")),
        )
        // /response/error/message 存在但非字符串 → 不回退到 message。
        assertEquals(
            "上游流内返回错误事件",
            extractJsonErrorMessage(json("""{"type":"response.failed","response":{"error":{"message":123}},"message":"flat"}""")),
        )
    }

    @Test
    fun extractErrorFromResponseErrorPointer() {
        assertEquals("resp err", extractJsonErrorMessage(json("""{"response":{"error":{"message":"resp err"}}}""")))
        assertEquals("raw resp err", extractJsonErrorMessage(json("""{"response":{"error":"raw resp err"}}""")))
        assertEquals("resp err trim", extractJsonErrorMessage(json("""{"response":{"error":{"message":"  resp err trim  "}}}""")))
        assertEquals("上游响应包内返回错误", extractJsonErrorMessage(json("""{"response":{"error":{}}}""")))
        assertEquals("上游响应包内返回错误", extractJsonErrorMessage(json("""{"response":{"error":{"message":"   "}}}""")))
        // error 为 null → 不算错误结构。
        assertNull(extractJsonErrorMessage(json("""{"response":{"error":null}}""")))
        assertNull(extractJsonErrorMessage(json("""{"data":{"error":"x"}}""")))
        assertEquals("上游响应包内返回错误", extractJsonErrorMessage(json("""{"response":{"error":42,"message":"outer"}}""")))
        assertEquals("上游响应包内返回错误", extractJsonErrorMessage(json("""{"response":{"error":42}}""")))
    }

    @Test
    fun extractErrorReturnsNullForOrdinaryPayloads() {
        assertNull(extractJsonErrorMessage(json("""{"choices":[{"delta":{"content":"hello"}}]}""")))
        assertNull(extractJsonErrorMessage(json("""{"code":0,"message":"ok"}""")))
        assertNull(extractJsonErrorMessage(json("""{"ok":true}""")))
        assertNull(extractJsonErrorMessage(json(""""plain string"""")))
        assertNull(extractJsonErrorMessage(json("[1,2,3]")))
        assertNull(extractJsonErrorMessage(JsonNull))
    }

    // ---------------------------------------------------------------- hasStructuredBusinessError

    @Test
    fun structuredBusinessErrorTrueCases() {
        assertTrue(hasStructuredBusinessError("""{"error":{"message":"x"}}"""))
        assertTrue(hasStructuredBusinessError("""{"error":"x"}"""))
        assertTrue(hasStructuredBusinessError("""{"type":"error","message":"x"}"""))
        assertTrue(hasStructuredBusinessError("""{"code":"E1","message":"bad"}"""))
        assertTrue(hasStructuredBusinessError("""{"code":1001,"msg":"bad"}"""))
        assertTrue(hasStructuredBusinessError("""{"code":"E1","message":"bad","msg":"ignored"}"""))
        assertTrue(hasStructuredBusinessError("""  {"code":"E1","message":"bad"}  """))
        // code 为 0.0：serde as_i64 为 None，不视为成功值 → 仍算业务错误。
        assertTrue(hasStructuredBusinessError("""{"code":0.0,"message":"weird"}"""))
    }

    @Test
    fun structuredBusinessErrorFalseCases() {
        assertFalse(hasStructuredBusinessError(null))
        assertFalse(hasStructuredBusinessError(""))
        assertFalse(hasStructuredBusinessError("   \n\t"))
        assertFalse(hasStructuredBusinessError("not json"))
        assertFalse(hasStructuredBusinessError("{broken"))
        assertFalse(hasStructuredBusinessError("""{"code":0,"message":"ok"}"""))
        assertFalse(hasStructuredBusinessError("""{"code":"0","message":"bad"}"""))
        assertFalse(hasStructuredBusinessError("""{"code":"ok","message":"bad"}"""))
        assertFalse(hasStructuredBusinessError("""{"code":"OK","message":"bad"}"""))
        assertFalse(hasStructuredBusinessError("""{"code":"","message":"bad"}"""))
        assertFalse(hasStructuredBusinessError("""{"code":"E1","message":"   "}"""))
        assertFalse(hasStructuredBusinessError("""{"code":"E1"}"""))
        assertFalse(hasStructuredBusinessError("""{"code":"E1","msg":""}"""))
        assertFalse(hasStructuredBusinessError("""{"code":"E1","msg":"ok","message":null}"""))
        assertFalse(hasStructuredBusinessError("""{"message":"no code"}"""))
        assertFalse(hasStructuredBusinessError("""{"code":"E1","message":123,"msg":"fallback"}"""))
        // code 为布尔：serde as_i64(None) / as_str(None) 都不同时匹配成功值 → 仍算业务错误。
        assertTrue(hasStructuredBusinessError("""{"code":true,"message":"bool code"}"""))
        assertFalse(hasStructuredBusinessError("""[1,2]"""))
    }

    // ---------------------------------------------------------------- sseEventHasValidOutput

    @Test
    fun sseValidOutputChoicesTextAndTools() {
        val positives = listOf(
            """{"choices":[{"delta":{"content":"hi"}}]}""",
            """{"choices":[{"delta":{"reasoning_content":"r"}}]}""",
            """{"choices":[{"delta":{"reasoning":"r"}}]}""",
            """{"choices":[{"delta":{"content":"hi","reasoning_content":"r"}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{}]}}]}""",
            """{"choices":[{"delta":{"function_call":{"name":"f"}}}]}""",
            """{"choices":[{"delta":{"function_call":{"arguments":"{}"}}}]}""",
            """{"choices":[{"message":{"role":"assistant"}}]}""",
            """{"choices":[{"message":null}]}""",
            """{"choices":[{"finish_reason":"stop"}]}""",
            """{"choices":[{"delta":{"role":"assistant"}},{"delta":{"content":"x"}}]}""",
            """{"choices":[{"text":"ignored"},{"delta":{"tool_calls":[{"id":"1"}]}}]}""",
        )
        for (raw in positives) {
            assertTrue("raw=$raw", sseEventHasValidOutput(json(raw)))
        }
    }

    @Test
    fun sseValidOutputNonChoiceProtocolFields() {
        val positives = listOf(
            """{"candidates":[{}]}""",
            """{"response":{"candidates":[{}]}}""",
            """{"output":[{}]}""",
            """{"delta":0}""",
            """{"delta":""}""",
            """{"content":0}""",
            """{"content_block":{"type":"text"}}""",
            """{"text":"hi"}""",
            """{"thought":"hmm"}""",
            """{"toolCall":null}""",
            """{"tool_calls":[{}]}""",
        )
        for (raw in positives) {
            assertTrue("raw=$raw", sseEventHasValidOutput(json(raw)))
        }
        // 十二种事件 type。
        val types = listOf(
            "response.completed", "response.output_text.delta", "response.output_item.added",
            "response.output_item.done", "response.reasoning_summary_text.delta",
            "content_block_delta", "content_block_start", "message_stop",
            "text", "thought", "tool_call", "done",
        )
        for (type in types) {
            assertTrue("type=$type", sseEventHasValidOutput(json("""{"type":"$type"}""")))
        }
    }

    @Test
    fun sseValidOutputNegativeCases() {
        val negatives = listOf(
            """{}""",
            """{"type":"ping"}""",
            """{"type":"message_start","message":{"id":"msg_1"}}""",
            """{"choices":[]}""",
            """{"choices":[{"delta":{"content":""}}]}""",
            """{"choices":[{"delta":{"content":123}}]}""",
            """{"choices":[{"delta":{"reasoning_content":""}}]}""",
            """{"choices":[{"delta":{"reasoning":123}}]}""",
            """{"choices":[{"delta":{"tool_calls":[]}}]}""",
            """{"choices":[{"delta":{"function_call":{"name":"","arguments":""}}}]}""",
            """{"choices":[{"delta":{"function_call":{}}}]}""",
            """{"choices":[{"delta":{"content":"", "tool_calls":[]}}]}""",
            """{"choices":[{"delta":null}]}""",
            """{"choices":[{"finish_reason":""}]}""",
            """{"choices":[{"finish_reason":null}]}""",
            """{"choices":[null]}""",
            """{"candidates":[]}""",
            """{"response":{"candidates":[]}}""",
            """{"response":"candidates"}""",
            """{"output":[]}""",
            """{"delta":null}""",
            """{"content":null}""",
            """{"content_block":null}""",
            """{"text":""}""",
            """{"text":123}""",
            """{"thought":""}""",
            """{"tool_calls":[]}""",
            """{"message":"top level message is not counted"}""",
            """{"type":"done_extra"}""",
        )
        for (raw in negatives) {
            assertFalse("raw=$raw", sseEventHasValidOutput(json(raw)))
        }
        // 非对象一律 false。
        assertFalse(sseEventHasValidOutput(JsonNull))
        assertFalse(sseEventHasValidOutput(json(""""text"""")))
        assertFalse(sseEventHasValidOutput(json("[1,2]")))
        assertFalse(sseEventHasValidOutput(json("5")))
        assertFalse(sseEventHasValidOutput(json("true")))
    }

    // ---------------------------------------------------------------- headerContentType / isBinaryContentType

    @Test
    fun headerContentTypeIsAsciiCaseInsensitiveAndLowercased() {
        assertEquals("text/event-stream; charset=utf-8", headerContentType(json("""{"Content-Type":"Text/Event-Stream; charset=utf-8"}""")))
        assertEquals("application/json", headerContentType(json("""{"content-type":"Application/JSON"}""")))
        assertEquals("text/event-stream", headerContentType(json("""{"x":"1","CONTENT-TYPE":"TEXT/EVENT-STREAM"}""")))
        // 匹配键的值不是字符串时继续找后续键（对齐 find_map + flatten）。
        assertEquals("application/json", headerContentType(json("""{"content-type":123,"CONTENT-TYPE":"Application/JSON"}""")))
        assertNull(headerContentType(json("""{"content-type":123}""")))
        assertNull(headerContentType(json("""{"content-type":null}""")))
        assertNull(headerContentType(json("""{"x":"y"}""")))
        assertNull(headerContentType(JsonNull))
        assertNull(headerContentType(null))
        assertNull(headerContentType(json(""""not an object"""")))
        assertNull(headerContentType(json("""["content-type","text/event-stream"]""")))
    }

    @Test
    fun binaryContentTypePredicate() {
        val binaries = listOf(
            "audio/mpeg", "image/png", "video/mp4", "application/octet-stream",
            "image/png; charset=binary", "  application/octet-stream  ",
        )
        for (mime in binaries) {
            assertTrue("mime=$mime", isBinaryContentType(mime))
        }
        assertFalse(isBinaryContentType(null))
        assertFalse(isBinaryContentType("application/json"))
        assertFalse(isBinaryContentType("text/event-stream"))
        assertFalse(isBinaryContentType("text/html"))
        assertFalse(isBinaryContentType("application/octet-streamx"))
        assertFalse(isBinaryContentType("application/x-octet-stream"))
        // 大小写敏感（上游 starts_with 不折叠）。
        assertFalse(isBinaryContentType("Image/png"))
        assertFalse(isBinaryContentType("AUDIO/mpeg"))
    }

    // ---------------------------------------------------------------- dedupKey

    @Test
    fun dedupKeyNormalizesReasonWhitespaceProviderCaseAndStatus() {
        assertEquals(
            "stream_error|workbuddy|400|upstream stream failure",
            dedupKey(Cat.STREAM_ERROR, "  WorkBuddy ", 400, "  upstream   stream\n failure\t "),
        )
        assertEquals(
            "business_error|codex||oops",
            dedupKey(Cat.BUSINESS_ERROR, "codex", null, "oops"),
        )
        assertEquals(
            "upstream_4xx|antigravity|422|invalid schema",
            dedupKey(Cat.UPSTREAM_4XX, "Antigravity", 422, " invalid schema "),
        )
        // 空原因得到尾部空串。
        assertEquals("empty_stream|p|200|", dedupKey(Cat.EMPTY_STREAM, "p", 200, "   "))
        // ASCII 折叠仅作用于 A-Z；非 ASCII 大写保持原样。
        assertEquals("business_error|Éprov|500|É", dedupKey(Cat.BUSINESS_ERROR, "ÉPROV", 500, "É"))
    }

    @Test
    fun dedupKeyTruncatesNormalizedReasonTo180CodePoints() {
        val long = "a".repeat(250)
        val key = dedupKey(Cat.BUSINESS_ERROR, "p", 500, long)
        val norm = key.substringAfterLast('|')
        assertEquals(180, norm.length)
        assertEquals("a".repeat(180), norm)

        // 先折叠空白再截断：120 个 "a " → 归一化后截到 180 个 UTF-16 单元（90 个 "a "）。
        val spaced = "a ".repeat(120)
        val norm2 = dedupKey(Cat.BUSINESS_ERROR, "p", 500, spaced).substringAfterLast('|')
        assertEquals(180, norm2.length)
        assertEquals("a ".repeat(90), norm2)

        // 按码点截断，不拆代理对：200 个 emoji → 180 个 emoji（UTF-16 长度 360）。
        val emoji = "\uD83D\uDE00".repeat(200)
        val norm3 = dedupKey(Cat.BUSINESS_ERROR, "p", 500, emoji).substringAfterLast('|')
        assertEquals(180, norm3.codePointCount(0, norm3.length))
        assertEquals(360, norm3.length)
        assertEquals("\uD83D\uDE00".repeat(180), norm3)
    }

    @Test
    fun dedupKeyCollapsesUnicodeWhitespaceAndDistinguishesTupleParts() {
        // Rust split_whitespace 识别的 Unicode 空白（NBSP / 全角空格 / 换行等）都折叠成单空格。
        assertEquals("business_error|p|200|a b c d", dedupKey(Cat.BUSINESS_ERROR, "p", 200, "a\u00A0b\u3000c\n\td"))
        // 零宽空格不是 White_Space，保留在 token 内。
        assertEquals("business_error|p|200|a\u200Bb", dedupKey(Cat.BUSINESS_ERROR, "p", 200, "a\u200Bb"))

        val base = dedupKey(Cat.BUSINESS_ERROR, "p", 400, "x")
        val variants = setOf(
            dedupKey(Cat.UPSTREAM_4XX, "p", 400, "x"),
            dedupKey(Cat.BUSINESS_ERROR, "q", 400, "x"),
            dedupKey(Cat.BUSINESS_ERROR, "p", 500, "x"),
            dedupKey(Cat.BUSINESS_ERROR, "p", null, "x"),
            dedupKey(Cat.BUSINESS_ERROR, "p", 400, "y"),
        )
        assertEquals(6, (variants + base).size)
    }

    // ---------------------------------------------------------------- 条目构造 / 去重 / 上限（oracle tests.rs）

    @Test
    fun buildAttemptEntryAppliesFallbacksAndNormalization() {
        val headers = json("""{"Authorization":"Bearer top-secret"}""")
        val requestBody = json("""{"model":"gpt-5"}""")
        val entry = buildAttemptEntry(
            category = Cat.UPSTREAM_4XX,
            status = 400,
            provider = "codex",
            currentAccount = "acc-a",
            url = "https://api.example.com/v1/chat",
            requestHeaders = headers,
            requestBody = requestBody,
            responseHeaders = jsonHeaders,
            responseBody = """{"error":{"message":"invalid tool schema"}}""",
            inputReason = "  invalid   tool schema  ",
            inputAccount = null,
            attemptSeq = 3,
            nowMs = 1_700_000_000_000L,
        )
        assertEquals(3, entry.attempt)
        assertEquals(1_700_000_000_000L, entry.ts)
        assertEquals(1_700_000_000_000L, entry.lastTs)
        assertEquals(1, entry.occurrences)
        assertEquals("upstream_4xx", entry.category)
        assertEquals("invalid   tool schema", entry.reason) // 仅 trim，不折叠内部空白
        assertEquals("codex", entry.provider)
        assertEquals("acc-a", entry.account) // inputAccount 为空 → 当前账号
        assertEquals("https://api.example.com/v1/chat", entry.url)
        assertEquals(headers, entry.requestHeaders)
        assertEquals(requestBody, entry.requestBody)
        assertEquals(400, entry.status)
        assertEquals(jsonHeaders, entry.responseHeaders)
        assertEquals("""{"error":{"message":"invalid tool schema"}}""", entry.responseBody)
        assertEquals(
            dedupKey(Cat.UPSTREAM_4XX, "codex", 400, "invalid   tool schema"),
            entry.dedupKey,
        )
    }

    @Test
    fun buildAttemptEntryDefaultsReasonToHttpStatusAndTrimsInputAccount() {
        // 空白 reason → "HTTP {status}"；attemptSeq 0 → 1。
        val noReason = buildAttemptEntry(
            category = Cat.STREAM_ERROR, status = 502, provider = "p", currentAccount = "acc-main",
            url = "u", requestHeaders = JsonNull, requestBody = JsonNull,
            responseHeaders = null, responseBody = null, inputReason = "   \n",
            inputAccount = "  acc-b  ", attemptSeq = 0, nowMs = 42L,
        )
        assertEquals("HTTP 502", noReason.reason)
        assertEquals("acc-b", noReason.account)
        assertEquals(1, noReason.attempt)
        assertEquals(42L, noReason.ts)
        assertEquals("stream_error|p|502|HTTP 502", noReason.dedupKey)
        assertEquals(JsonNull, noReason.requestHeaders)
        assertNull(noReason.responseHeaders)
        assertNull(noReason.responseBody)

        // status 为 null 且 reason 空白 → "HTTP 0"。
        val noStatus = buildAttemptEntry(
            category = Cat.BUSINESS_ERROR, status = null, provider = "p", currentAccount = "acc-main",
            url = "u", requestHeaders = JsonNull, requestBody = JsonNull,
            responseHeaders = null, responseBody = "body", inputReason = "",
            inputAccount = "   ", attemptSeq = 7, nowMs = 99L,
        )
        assertEquals("HTTP 0", noStatus.reason)
        assertEquals("acc-main", noStatus.account) // 空白 inputAccount → 当前账号
        assertEquals(7, noStatus.attempt)
        assertEquals("business_error|p||HTTP 0", noStatus.dedupKey)
    }

    @Test
    fun oracleFailedAttemptPreservedWhenLaterRetrySucceedsAndDeduplicated() {
        val collector = ErrorAttemptCollector()

        // 尝试 1：400 参数/schema 错误（应捕获）。
        val first = badRequestEntry(account = "acc-a", attempt = 1, nowMs = 1_000L)
        assertEquals(MergeOutcome.APPENDED, collector.merge(first))

        // 尝试 2：相同错误再次触发 → 去重且 occurrences 累加为 2；首次命中字段保持不变。
        val second = badRequestEntry(account = "acc-b", attempt = 2, nowMs = 2_000L)
        assertEquals(MergeOutcome.UPDATED, collector.merge(second))

        // 尝试 3：切到另一个提供商并成功 200 → 成功原文不得覆盖前面捕获的真实错误。
        val clean = "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n"
        // 成功尝试不产生条目：由 inspect 返回 null 表达（成功路径不调用 classify_attempt_error）。
        assertNull(inspect2xxResponseError(200, sseHeaders, clean, null))

        assertEquals(1, collector.size)
        val entry = collector.entries.single()
        assertEquals("upstream_4xx", entry.category)
        assertEquals(400, entry.status)
        assertEquals("codex", entry.provider)
        assertEquals("invalid tool schema", entry.reason)
        assertEquals(2, entry.occurrences)
        assertEquals("acc-a", entry.account) // 保留首次命中时的账号
        assertEquals(1, entry.attempt) // 保留首次命中的尝试序号
        assertEquals(1_000L, entry.ts)
        assertEquals(2_000L, entry.lastTs)
        assertEquals(json("""{"model":"gpt-5","tools":[{"bad":true}]}"""), entry.requestBody)
        assertEquals("""{"error":{"message":"invalid tool schema"}}""", entry.responseBody)
        assertEquals(json("""{"Authorization":"Bearer top-secret"}"""), entry.requestHeaders)
        assertEquals("upstream_4xx|codex|400|invalid tool schema", entry.dedupKey)
    }

    @Test
    fun oracleParallelLosingBranch422IsMergedIntoParent() {
        val parentCollector = ErrorAttemptCollector()
        // winner 分支先写入一个正常结果之外的错误？这里只模拟 loser 分支的真实错误并入父请求。
        val loserEntry = buildAttemptEntry(
            category = Cat.UPSTREAM_4XX,
            status = 422,
            provider = "antigravity",
            currentAccount = "bad-acc",
            url = "https://api.example.com/v1/chat?api_key=secret123",
            requestHeaders = json("""{"x-api-key":"secret-xyz"}"""),
            requestBody = json("""{"model":"gemini-3"}"""),
            responseHeaders = jsonHeaders,
            responseBody = """{"error":{"message":"invalid schema"}}""",
            inputReason = "invalid schema",
            inputAccount = null,
            attemptSeq = 1,
            nowMs = 500L,
        )
        assertEquals(Cat.UPSTREAM_4XX, classifyAttemptError(422, jsonHeaders, """{"error":{"message":"invalid schema"}}""", input(gatewayStatus = 422, errorKind = ErrorKind.BAD_REQUEST, retryable = false, reason = "invalid schema")))
        assertEquals(MergeOutcome.APPENDED, parentCollector.merge(loserEntry))
        assertEquals(1, parentCollector.size)
        val loaded = parentCollector.entries.single()
        assertEquals("upstream_4xx", loaded.category)
        assertEquals(422, loaded.status)
        assertEquals("antigravity", loaded.provider)
        assertEquals("bad-acc", loaded.account)
        assertEquals("upstream_4xx|antigravity|422|invalid schema", loaded.dedupKey)

        // 同一错误再次并入（另一分支）→ 去重累加。
        assertEquals(MergeOutcome.UPDATED, parentCollector.merge(loserEntry.copy(ts = 900L, lastTs = 900L)))
        assertEquals(1, parentCollector.size)
        assertEquals(2, parentCollector.entries.single().occurrences)
        assertEquals(900L, parentCollector.entries.single().lastTs)
        assertEquals(500L, parentCollector.entries.single().ts)
    }

    @Test
    fun distinctErrorsCapAtSixteenEntriesPerRequest() {
        assertEquals(16, MAX_ERROR_ATTEMPTS_PER_REQUEST)
        val collector = ErrorAttemptCollector()
        for (i in 1..16) {
            val entry = ErrorAttemptEntry(
                attempt = i, ts = i.toLong(), lastTs = i.toLong(), occurrences = 1,
                category = Cat.BUSINESS_ERROR.wireValue, reason = "err $i",
                provider = "p$i", dedupKey = "business_error|p$i|500|err $i",
            )
            assertEquals("i=$i", MergeOutcome.APPENDED, collector.merge(entry))
        }
        assertEquals(16, collector.size)

        // 第 17..20 个不同键全部丢弃。
        for (i in 17..20) {
            val entry = ErrorAttemptEntry(
                attempt = i, ts = i.toLong(), lastTs = i.toLong(), occurrences = 1,
                category = Cat.BUSINESS_ERROR.wireValue, reason = "err $i",
                provider = "p$i", dedupKey = "business_error|p$i|500|err $i",
            )
            assertEquals("i=$i", MergeOutcome.DROPPED, collector.merge(entry))
        }
        assertEquals(16, collector.size)
        assertFalse(collector.entries.any { it.provider == "p17" })
        assertEquals("p16", collector.last!!.provider)

        // 已满后，已有键仍能累加计数与 lastTs。
        val dup = ErrorAttemptEntry(
            attempt = 99, ts = 100L, lastTs = 500L, occurrences = 3,
            category = Cat.BUSINESS_ERROR.wireValue, reason = "err 1",
            provider = "p1", dedupKey = "business_error|p1|500|err 1",
        )
        assertEquals(MergeOutcome.UPDATED, collector.merge(dup))
        assertEquals(16, collector.size)
        val first = collector.entries.first()
        assertEquals(4, first.occurrences) // 1 + max(3, 1)
        assertEquals(500L, first.lastTs)
        assertEquals(1L, first.ts)
        assertEquals(1, first.attempt)
    }

    @Test
    fun mergeSaturatesOccurrencesTakesMaxLastTsAndNormalizesItemOccurrences() {
        val list = mutableListOf<ErrorAttemptEntry>()
        val base = ErrorAttemptEntry(
            attempt = 1, ts = 100L, lastTs = 200L, occurrences = Int.MAX_VALUE - 1,
            category = Cat.STREAM_ERROR.wireValue, reason = "boom", dedupKey = "k",
        )
        assertEquals(MergeOutcome.APPENDED, mergeErrorAttemptInto(list, base))
        // 饱和累加：Int.MAX_VALUE - 1 + 5 → Int.MAX_VALUE。
        assertEquals(MergeOutcome.UPDATED, mergeErrorAttemptInto(list, base.copy(occurrences = 5, lastTs = 150L)))
        assertEquals(Int.MAX_VALUE, list.single().occurrences)
        assertEquals(200L, list.single().lastTs) // lastTs 取 max，不回退
        // item.occurrences = 0 按 max(0, 1) 计 1；lastTs 更大时更新。
        val before = list.single().occurrences
        assertEquals(MergeOutcome.UPDATED, mergeErrorAttemptInto(list, base.copy(occurrences = 0, lastTs = 900L)))
        assertEquals(Int.MAX_VALUE, list.single().occurrences)
        assertEquals(900L, list.single().lastTs)
        assertTrue(before == Int.MAX_VALUE)

        // 不同 dedupKey 追加；空 dedupKey 也按普通键处理。
        assertEquals(MergeOutcome.APPENDED, mergeErrorAttemptInto(list, base.copy(dedupKey = "", occurrences = 0, lastTs = 50L)))
        assertEquals(2, list.size)
        // 追加路径原样入队（Rust `list.push(item)`），occurrences=0 保持 0；
        // max(…, 1) 只在去重累加时生效。
        assertEquals(0, list[1].occurrences)
        assertEquals(50L, list[1].lastTs)
    }

    @Test
    fun collectorMergeAllAndClear() {
        val collector = ErrorAttemptCollector()
        val entries = listOf(
            ErrorAttemptEntry(attempt = 1, ts = 1L, lastTs = 1L, occurrences = 1, category = "business_error", reason = "a", dedupKey = "k1"),
            ErrorAttemptEntry(attempt = 2, ts = 2L, lastTs = 2L, occurrences = 1, category = "business_error", reason = "a", dedupKey = "k1"),
            ErrorAttemptEntry(attempt = 3, ts = 3L, lastTs = 3L, occurrences = 1, category = "business_error", reason = "b", dedupKey = "k2"),
        )
        collector.mergeAll(entries)
        assertEquals(2, collector.size)
        assertEquals(2, collector.entries[0].occurrences)
        assertEquals(2L, collector.entries[0].lastTs)
        assertEquals("k2", collector.last!!.dedupKey)
        collector.clear()
        assertEquals(0, collector.size)
        assertNull(collector.last)
        assertTrue(collector.entries.isEmpty())
    }

    // ---------------------------------------------------------------- 补充：oracle 失败尝试 5xx 非重试业务错误

    @Test
    fun oracleFiveHundredWithAuthKindIsCapturedAsBusinessError() {
        // 5xx 携带明确业务 kind：即使 retryable=true 也记录为 business_error。
        assertEquals(
            Cat.BUSINESS_ERROR,
            classifyAttemptError(
                500, jsonHeaders, """{"error":{"message":"token invalid"}}""",
                input(gatewayStatus = 500, errorKind = ErrorKind.AUTH, retryable = true, reason = "token invalid"),
            ),
        )
        // 5xx、非重试、未知 kind：body 能抽取出 error 消息即属结构化业务错误 → business_error。
        assertEquals(
            Cat.BUSINESS_ERROR,
            classifyAttemptError(
                500, jsonHeaders, """{"error":{"message":"noise"}}""",
                input(gatewayStatus = 500, errorKind = ErrorKind.UNKNOWN, retryable = false, reason = "noise"),
            ),
        )
        // body 既无 error 结构也无 code → 不记录（只有耗尽重试才升级为 unclassified）。
        assertNull(
            classifyAttemptError(
                500, jsonHeaders, """{"mystery":"boom"}""",
                input(gatewayStatus = 500, errorKind = ErrorKind.UNKNOWN, retryable = false, reason = "unknown upstream error"),
            ),
        )
    }

    @Test
    fun categoryOfInspectResultMatchesClassifyAttemptBranch() {
        // 2xx 路径：classifyAttemptError 返回的分类与 inspect 结果的分类完全一致。
        val cases = listOf(
            Triple(sseHeaders, "data: {\"error\":{\"message\":\"boom\"}}\n\n", Cat.STREAM_ERROR),
            Triple(sseHeaders, "data: {\"type\":\"ping\"}\n\n", Cat.EMPTY_STREAM),
            Triple(sseHeaders, "data: {broken\n\n", Cat.SSE_PARSE_ERROR),
            Triple(jsonHeaders, """{"error":{"message":"biz"}}""", Cat.BUSINESS_ERROR),
            Triple(jsonHeaders, "<html>login page</html>", Cat.SSE_PARSE_ERROR),
        )
        for ((headers, body, expected) in cases) {
            val inspected = inspect2xxResponseError(200, headers, body, "HTTP 200")
            assertNotNull(inspected)
            assertEquals(expected, inspected!!.category)
            assertEquals(
                expected,
                classifyAttemptError(200, headers, body, input(reason = "HTTP 200")),
            )
        }
    }

    @Test
    fun resultIsDeterministicAcrossRepeatedCalls() {
        val body = "data: {\"choices\":[{\"delta\":{\"content\":\"hello\"}}]}\n\ndata: [DONE]\n\n"
        val first = dedupKey(Cat.STREAM_ERROR, "ProviderX", 200, "  a  b  ")
        repeat(5) {
            assertEquals(first, dedupKey(Cat.STREAM_ERROR, "ProviderX", 200, "  a  b  "))
            // 成功尝试由 inspect 返回 null 表达；作为失败尝试分类时回落到 reason（无标记 → business_error）。
            assertNull(inspect2xxResponseError(200, sseHeaders, body, null))
            assertEquals(Cat.BUSINESS_ERROR, classifyAttemptError(200, sseHeaders, body, input(reason = "HTTP 200")))
            assertEquals(Cat.STREAM_ERROR, classify2xxReason("stream error"))
        }
        // 输入 JsonElement 不会被修改（无副作用）。
        val headers = json("""{"Content-Type":"Text/Event-Stream"}""")
        val snapshot = headers.toString()
        headerContentType(headers)
        inspect2xxResponseError(200, headers, body, null)
        assertEquals(snapshot, headers.toString())
    }

    @Test
    fun upstreamTypeCheckForUnreachableNonRetryableFallback() {
        // 文档化：ErrorKind 的 9 个取值在 5xx 分支里全部被前置条件覆盖，
        // 上游 classify.rs:270 的 `(!retryable).then_some(NonRetryableError)` 不可达。
        val covered = setOf(
            ErrorKind.TRANSIENT, ErrorKind.BAD_REQUEST, ErrorKind.CONTENT, ErrorKind.UNSUPPORTED,
            ErrorKind.AUTH, ErrorKind.BALANCE, ErrorKind.QUOTA, ErrorKind.UNKNOWN,
        )
        val all = ErrorKind.entries.toSet()
        // 唯一不在覆盖集合中的取值是 RATE_LIMIT，它已被 429 分支在进入 5xx 前拦截。
        assertEquals(setOf(ErrorKind.RATE_LIMIT), all - covered)
        assertNull(
            classifyAttemptError(
                500, jsonHeaders, """{"error":{"message":"slow down"}}""",
                input(errorKind = ErrorKind.RATE_LIMIT, retryable = false, reason = "slow down"),
            ),
        )
    }

    // 保持对未使用 import 的编译期校验（JsonElement / assertSame 仅用于类型断言）。
    @Test
    fun publicApiKeepsJsonElementTypes() {
        val entry: ErrorAttemptEntry = badRequestEntry("acc", 1, 1L)
        val headers: JsonElement = json("""{"content-type":"text/event-stream"}""")
        val nullElement: JsonElement = JsonNull
        assertSame(JsonNull, nullElement)
        assertEquals(json("""{"Authorization":"Bearer top-secret"}"""), entry.requestHeaders)
        assertTrue(entry.requestHeaders is kotlinx.serialization.json.JsonObject)
        assertTrue(headers is kotlinx.serialization.json.JsonObject)
        assertNotNull(headerContentType(headers))
    }
}
