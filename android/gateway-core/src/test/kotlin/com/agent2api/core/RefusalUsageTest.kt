package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavioural tests for the pure port of upstream `refusal.rs`, `usage_normalize.rs` and the chat
 * helpers of `protocol/usage.rs`. Expectations are pinned to the upstream implementation, including
 * its boundaries (scan-before-cap, fail-open on EOF/error, cap inclusivity, alias precedence, total
 * derivation and sorted-key reserialisation).
 */
class RefusalUsageTest {

    private fun parseObject(json: String): JsonObject = Json.parseToJsonElement(json) as JsonObject

    private fun chat(json: String): ChatTokenUsage = UsageNormalize.fromChat(parseObject(json))

    private fun count(literal: String): Long? = UsageNormalize.tokenCount(Json.parseToJsonElement(literal))

    private fun bytes(text: String): ByteArray = text.toByteArray(Charsets.UTF_8)

    private fun text(result: ByteArray?): String? = result?.let { String(it, Charsets.UTF_8) }

    private fun pushText(normalizer: UsageStreamNormalizer, chunk: String): String? =
        text(normalizer.push(bytes(chunk)))

    private fun finishFrame(reason: String): String =
        "data: {\"choices\":[{\"finish_reason\":\"$reason\"}]}\n\n"

    private fun eventChunk(text: String): HoldEvent = HoldEvent.Chunk(bytes(text))

    // ------------------------------------------------------------------ constants

    @Test
    fun upstreamConstantsMatch() {
        assertEquals(32 * 1024, RefusalGate.HOLD_CAP_BYTES)
        assertEquals(8 * 1024 * 1024, UsageNormalize.MAX_LINE_BYTES)
    }

    // ------------------------------------------------------------- finish_reason scan

    @Test
    fun scanFindsFirstNonEmptyFinishReason() {
        assertEquals(
            "stop",
            RefusalGate.scanFinishReason(
                "data: {\"choices\":[{\"finish_reason\":null},{\"finish_reason\":\"stop\"}]}\n\n" +
                    "data: {\"choices\":[{\"finish_reason\":\"content_filter\"}]}\n\n",
            ),
        )
        assertEquals(
            "content_filter",
            RefusalGate.scanFinishReason("data: {\"choices\":[{\"finish_reason\":\"content_filter\"}]}\n\n"),
        )
        assertEquals(
            "length",
            RefusalGate.scanFinishReason("data: {\"choices\":[{\"finish_reason\":null},{\"finish_reason\":\"length\"}]}\n\n"),
        )
    }

    @Test
    fun scanIgnoresIncompleteTrailingFrameAndNoise() {
        val text = ": keepalive\n\n" +
            "data: {\"choices\":[{\"finish_reason\":\"\"}]}\n\n" +
            "data: {\"choices\":[{\"finish_reason\":null}]}\n\n" +
            "data: [DONE]\n\n" +
            "data: 不是一个 json\n\n" +
            "data: {broken\n\n" +
            "data: {\"choices\":[{\"finish_reason\":\"content_fil"
        assertNull(RefusalGate.scanFinishReason(text))
    }

    @Test
    fun scanToleratesRealChunkShapeWithUsageTail() {
        val real = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\"},\"finish_reason\":\"content_filter\"}]," +
            "\"usage\":null}\n\n" +
            "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":0,\"total_tokens\":10}}\n\n" +
            "data: [DONE]\n\n"
        assertEquals("content_filter", RefusalGate.scanFinishReason(real))
        assertNull(
            RefusalGate.scanFinishReason(
                "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":0,\"total_tokens\":10}}\n\n" +
                    "data: [DONE]\n\n",
            ),
        )
    }

    @Test
    fun scanHandlesCrlfCompactDataAndMultipleDataLinesPerBlock() {
        assertEquals(
            "content_filter",
            RefusalGate.scanFinishReason("data: {\"choices\":[{\"finish_reason\":\"content_filter\"}]}\r\n\r\ndata: [DONE]\r\n\r\n"),
        )
        assertEquals(
            "length",
            RefusalGate.scanFinishReason("data:{\"choices\":[{\"finish_reason\":\"length\"}]}\n\n"),
        )
        assertEquals(
            "content_filter",
            RefusalGate.scanFinishReason("data:   {\"choices\":[{\"finish_reason\":\"content_filter\"}]}   \n\n"),
        )
        assertEquals(
            "content_filter",
            RefusalGate.scanFinishReason(
                "data: {\"choices\":[{\"finish_reason\":null}]}\ndata: {\"choices\":[{\"finish_reason\":\"content_filter\"}]}\n\n",
            ),
        )
    }

    @Test
    fun scanIgnoresNonStringFinishReasonsAndUnusableFrames() {
        val nonStrings = "data: {\"choices\":[{\"finish_reason\":123},{\"finish_reason\":true}," +
            "{\"finish_reason\":{\"x\":1}}]}\n\n"
        assertNull(RefusalGate.scanFinishReason(nonStrings))
        assertNull(RefusalGate.scanFinishReason("data: {\"choices\":{\"finish_reason\":\"stop\"}}\n\n"))
        assertNull(RefusalGate.scanFinishReason("data: [{\"choices\":[{\"finish_reason\":\"stop\"}]}]\n\n"))
        assertNull(RefusalGate.scanFinishReason("data: {\"choices\":[\"x\",null,42]}\n\n"))
        assertEquals(
            "stop",
            RefusalGate.scanFinishReason("data: {\"choices\":[\"x\",{\"finish_reason\":\"stop\"}]}\n\n"),
        )
        assertNull(RefusalGate.scanFinishReason("data: {\"choices\":[{\"finish_reason\":\"\"}]}\n\n"))
        assertNull(RefusalGate.scanFinishReason("data: [DONE]\ndata:[DONE]\n\n"))
        assertNull(RefusalGate.scanFinishReason(""))
    }

    @Test
    fun framePayloadsFiltersAndTrimsLikeUpstream() {
        val text = "event: x\ndata:  {\"a\":1}  \n\ndata:[DONE]\ndata: [DONE]\ndata: {\"b\":2}\ndata: \n\n: ping\n\n"
        assertEquals(listOf("{\"a\":1}", "{\"b\":2}"), RefusalGate.framePayloads(text))
        assertEquals(emptyList<String>(), RefusalGate.framePayloads("event: message\n\n: keepalive\n\n"))
    }

    // -------------------------------------------------------------- refusal matching

    @Test
    fun isRefusalFoldsAsciiCaseOnly() {
        val finishes = listOf("content_filter")
        assertTrue(RefusalGate.isRefusal(finishes, "content_filter"))
        assertTrue(RefusalGate.isRefusal(finishes, "CONTENT_FILTER"))
        assertTrue(RefusalGate.isRefusal(finishes, "Content_Filter"))
        assertFalse(RefusalGate.isRefusal(finishes, "length"))
        assertFalse(RefusalGate.isRefusal(finishes, "content_filters"))
        assertFalse(RefusalGate.isRefusal(emptyList(), "content_filter"))
        // ASCII-only folding: non-ASCII look-alikes and the Kelvin sign do not match.
        assertFalse(RefusalGate.isRefusal(listOf("k"), "\u212A"))
        assertFalse(RefusalGate.isRefusal(finishes, "content_fílter"))
        assertTrue(RefusalGate.isRefusal(listOf("REFUSAL", "content_filter"), "refusal"))
        // Upstream equality helper: a blank marker matches a blank finish (scanner never yields "").
        assertTrue(RefusalGate.isRefusal(listOf(""), ""))
    }

    @Test
    fun matchedRefusalMarkerIsLiteralAndDeclarationOrdered() {
        val markers = listOf("quota exhausted", "今日额度已用完")
        assertEquals("今日额度已用完", RefusalGate.matchedRefusalMarker(bytes("抱歉，今日额度已用完，请稍后再试"), markers))
        assertEquals("quota exhausted", RefusalGate.matchedRefusalMarker(bytes("upstream quota exhausted now"), markers))
        assertEquals(
            "quota exhausted",
            RefusalGate.matchedRefusalMarker(bytes("QUOTA EXHAUSTED and quota exhausted"), markers),
        )
        assertNull(RefusalGate.matchedRefusalMarker(bytes("QUOTA EXHAUSTED"), markers))
        assertNull(RefusalGate.matchedRefusalMarker(bytes("quota  exhausted"), markers))
        assertNull(RefusalGate.matchedRefusalMarker(bytes("anything"), listOf("", "missing")))
        assertEquals("hit", RefusalGate.matchedRefusalMarker(bytes("hit"), listOf("", "hit")))
        // Declaration order wins over textual order.
        assertEquals("second", RefusalGate.matchedRefusalMarker(bytes("first then second"), listOf("second", "first")))
        // Raw byte search works even when the payload is not valid UTF-8.
        val raw = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + bytes("今日额度已用完") + byteArrayOf(0, 1)
        assertEquals("今日额度已用完", RefusalGate.matchedRefusalMarker(raw, markers))
    }

    @Test
    fun containsBytesHandlesEmptyAndBoundaryInputs() {
        assertFalse(RefusalGate.containsBytes(byteArrayOf(), bytes("a")))
        assertFalse(RefusalGate.containsBytes(bytes("a"), byteArrayOf()))
        assertFalse(RefusalGate.containsBytes(bytes("ab"), bytes("abc")))
        assertTrue(RefusalGate.containsBytes(bytes("abc"), bytes("abc")))
        assertTrue(RefusalGate.containsBytes(bytes("xxabc"), bytes("abc")))
        assertTrue(RefusalGate.containsBytes(bytes("abcxx"), bytes("abc")))
        assertTrue(RefusalGate.containsBytes(bytes("aabaa"), bytes("aba")))
        assertTrue(RefusalGate.containsBytes(bytes("aaaab"), bytes("aab")))
        assertFalse(RefusalGate.containsBytes(bytes("abab"), bytes("abb")))
        val binary = byteArrayOf(0, 1, 2, 1, 2)
        assertTrue(RefusalGate.containsBytes(binary, byteArrayOf(1, 2)))
        assertTrue(RefusalGate.containsBytes(binary, byteArrayOf(2, 1)))
        assertFalse(RefusalGate.containsBytes(binary, byteArrayOf(2, 2)))
    }

    // ------------------------------------------------------------------ gate decision

    @Test
    fun shouldHoldHeadRequiresDeclaredSignalsChatProtocolAndSuccessStatus() {
        val finishes = listOf("content_filter")
        val markers = listOf("quota exhausted")
        assertTrue(RefusalGate.shouldHoldHead(true, 200, finishes, emptyList()))
        assertTrue(RefusalGate.shouldHoldHead(true, 299, emptyList(), markers))
        assertTrue(RefusalGate.shouldHoldHead(true, 204, finishes, markers))
        assertFalse(RefusalGate.shouldHoldHead(true, 200, emptyList(), emptyList()))
        assertFalse(RefusalGate.shouldHoldHead(true, 199, finishes, markers))
        assertFalse(RefusalGate.shouldHoldHead(true, 300, finishes, markers))
        assertFalse(RefusalGate.shouldHoldHead(true, 429, finishes, markers))
        assertFalse(RefusalGate.shouldHoldHead(false, 200, finishes, markers))
    }

    // ----------------------------------------------------------------------- holding

    @Test
    fun holdStopsAtFirstFinishReasonAndKeepsRawPrefix() {
        val first = "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\n"
        val second = finishFrame("content_filter") +
            "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":1}}\n\n"
        val tail = "data: never consumed\n\n"
        val outcome = RefusalGate.hold(
            listOf(eventChunk(first), eventChunk(second), eventChunk(tail)),
        )
        assertEquals(HoldTermination.FINISH_REASON, outcome.termination)
        assertEquals("content_filter", outcome.finishReason)
        assertEquals(first + second, text(outcome.buffered))
    }

    @Test
    fun holdReassemblesFinishReasonSplitAcrossChunks() {
        val partial = "data: {\"choices\":[{\"finish_reason\":\"content_fil"
        val rest = "ter\"}]}\n\n"
        val split = RefusalGate.hold(listOf(eventChunk(partial), eventChunk(rest)))
        assertEquals(HoldTermination.FINISH_REASON, split.termination)
        assertEquals("content_filter", split.finishReason)
        assertEquals(partial + rest, text(split.buffered))

        val eof = RefusalGate.hold(listOf(eventChunk(partial), HoldEvent.EndOfStream))
        assertEquals(HoldTermination.END_OF_STREAM, eof.termination)
        assertNull(eof.finishReason)
        assertEquals(partial, text(eof.buffered))
    }

    @Test
    fun holdScansBeforeCapSoFinishInOversizedChunkWins() {
        val big = "data: {\"choices\":[{\"finish_reason\":\"content_filter\"}],\"padding\":\"" +
            "x".repeat(100) + "\"}\n\n"
        val outcome = RefusalGate.hold(
            listOf(eventChunk(big), eventChunk(finishFrame("stop"))),
            capBytes = 32,
        )
        assertEquals(HoldTermination.FINISH_REASON, outcome.termination)
        assertEquals("content_filter", outcome.finishReason)
        assertEquals(big, text(outcome.buffered))
    }

    @Test
    fun holdStopsAtCapWithoutPullingLaterFinishChunk() {
        val filler = "data: {\"choices\":[{\"delta\":{\"content\":\"" + "y".repeat(30) + "\"}}]}\n\n"
        val outcome = RefusalGate.hold(
            listOf(eventChunk(filler), eventChunk(finishFrame("content_filter"))),
            capBytes = 10,
        )
        assertEquals(HoldTermination.CAP_REACHED, outcome.termination)
        assertNull(outcome.finishReason)
        assertEquals(filler, text(outcome.buffered))

        val first = "data: {\"choices\":[{\"delta\":{\"content\":\"a\"}}]}\n\n"
        val exact = RefusalGate.hold(
            listOf(eventChunk(first), eventChunk(finishFrame("content_filter"))),
            capBytes = bytes(first).size,
        )
        assertEquals(HoldTermination.CAP_REACHED, exact.termination)
        assertNull(exact.finishReason)
        assertEquals(first, text(exact.buffered))

        // Upstream checks the cap (`buffered.len() >= HOLD_CAP_BYTES`) before pulling the next chunk,
        // so a single chunk that already reaches or exceeds the cap ends the hold without a later finish.
        val below = RefusalGate.hold(
            listOf(eventChunk(first), eventChunk(finishFrame("content_filter"))),
            capBytes = bytes(first).size - 1,
        )
        assertEquals(HoldTermination.CAP_REACHED, below.termination)
        assertNull(below.finishReason)
        assertEquals(first, text(below.buffered))
    }

    @Test
    fun holdFailsOpenOnEndOfStreamAndTransportError() {
        val normal = "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\n"
        val eof = RefusalGate.hold(
            listOf(eventChunk(normal), HoldEvent.EndOfStream, eventChunk(finishFrame("content_filter"))),
        )
        assertEquals(HoldTermination.END_OF_STREAM, eof.termination)
        assertNull(eof.finishReason)
        assertEquals(normal, text(eof.buffered))

        val failed = RefusalGate.hold(
            listOf(eventChunk(normal), HoldEvent.TransportError, eventChunk(finishFrame("content_filter"))),
        )
        assertEquals(HoldTermination.TRANSPORT_ERROR, failed.termination)
        assertNull(failed.finishReason)
        assertEquals(normal, text(failed.buffered))

        val finishThenError = RefusalGate.hold(
            listOf(eventChunk(finishFrame("content_filter")), HoldEvent.TransportError),
        )
        assertEquals(HoldTermination.FINISH_REASON, finishThenError.termination)
        assertEquals("content_filter", finishThenError.finishReason)

        val empty = RefusalGate.hold(emptyList())
        assertEquals(HoldTermination.END_OF_STREAM, empty.termination)
        assertNull(empty.finishReason)
        assertArrayEquals(ByteArray(0), empty.buffered)

        val emptyChunk = RefusalGate.hold(listOf(HoldEvent.Chunk(ByteArray(0))))
        assertEquals(HoldTermination.END_OF_STREAM, emptyChunk.termination)
        assertNull(emptyChunk.finishReason)
        assertArrayEquals(ByteArray(0), emptyChunk.buffered)
    }

    @Test
    fun holdScansLossyTextEvenWhenPrefixIsInvalidUtf8() {
        val garbage = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 10)
        val finish = bytes(finishFrame("content_filter"))
        val outcome = RefusalGate.hold(listOf(HoldEvent.Chunk(garbage), HoldEvent.Chunk(finish)))
        assertEquals(HoldTermination.FINISH_REASON, outcome.termination)
        assertEquals("content_filter", outcome.finishReason)
        assertArrayEquals(garbage + finish, outcome.buffered)
    }

    @Test
    fun holdUsesThirtyTwoKiBDefaultCap() {
        val exactlyCap = byteArrayOf(*ByteArray(RefusalGate.HOLD_CAP_BYTES) { 'z'.code.toByte() })
        val outcome = RefusalGate.hold(
            listOf(HoldEvent.Chunk(exactlyCap), eventChunk(finishFrame("content_filter"))),
        )
        assertEquals(HoldTermination.CAP_REACHED, outcome.termination)
        assertNull(outcome.finishReason)
        assertArrayEquals(exactlyCap, outcome.buffered)
    }

    // ------------------------------------------------------------------ classification

    @Test
    fun classifyPrefersBodyMarkerOverFinishReason() {
        val payload = bytes(
            "上游返回：今日额度已用完\n\n" + finishFrame("content_filter"),
        )
        val hit = RefusalGate.classifyRefusal(
            payload,
            "content_filter",
            listOf("content_filter"),
            listOf("今日额度已用完"),
        )
        assertNotNull(hit)
        assertEquals(RefusalErrorClass.QUOTA_LIMITED, hit!!.errorClass)
        assertTrue(hit.isQuota)
        assertEquals("上游以正文拒绝本次答复（命中标记「今日额度已用完」）：本次答复不采纳", hit.message)
        assertEquals("命中正文配额标记", hit.refusalLabel)
    }

    @Test
    fun classifyMarksDeclaredFinishReasonsAsContentBlocked() {
        val hit = RefusalGate.classifyRefusal(
            bytes("normal answer"),
            "CONTENT_FILTER",
            listOf("content_filter"),
            emptyList(),
        )
        assertNotNull(hit)
        assertEquals(RefusalErrorClass.CONTENT_BLOCKED, hit!!.errorClass)
        assertFalse(hit.isQuota)
        assertEquals("上游拒答（finish_reason=CONTENT_FILTER，疑似内容策略拦截）：本次答复不采纳", hit.message)
        assertEquals("finish_reason=CONTENT_FILTER", hit.refusalLabel)
    }

    @Test
    fun classifyReturnsNullForNormalAnswers() {
        assertNull(RefusalGate.classifyRefusal(bytes("normal"), "length", listOf("content_filter"), emptyList()))
        assertNull(RefusalGate.classifyRefusal(bytes("normal"), null, listOf("content_filter"), emptyList()))
        assertNull(RefusalGate.classifyRefusal(bytes("normal"), "content_filter", emptyList(), emptyList()))
        assertNull(RefusalGate.classifyRefusal(bytes("normal"), "stop", listOf("content_filter"), listOf("")))
        assertNull(
            RefusalGate.classifyRefusal(
                bytes("quota exhausted"),
                null,
                emptyList(),
                listOf("QUOTA EXHAUSTED"),
            ),
        )
    }

    @Test
    fun classifyWorksOnHeldOutcome() {
        val outcome = RefusalGate.hold(listOf(eventChunk(finishFrame("content_filter"))))
        val hit = RefusalGate.classifyRefusal(
            outcome.buffered,
            outcome.finishReason,
            listOf("content_filter"),
            emptyList(),
        )!!
        assertEquals(RefusalErrorClass.CONTENT_BLOCKED, hit.errorClass)
        val decision = RefusalGate.retryDecision(hit)
        assertEquals(502, decision.httpStatus)
        assertEquals("finish_reason=content_filter", decision.refusalLabel)
    }

    // ---------------------------------------------------------------- retry decision

    @Test
    fun retryDecisionMapsQuotaRefusalToPenalisedFetchWithReset() {
        val hit = RefusalHit(RefusalErrorClass.QUOTA_LIMITED, "quota hit", "命中正文配额标记")
        val decision = RefusalGate.retryDecision(hit, quotaResetAt = 1_700_000_000L)
        assertEquals(429, decision.httpStatus)
        assertEquals("quota_exhausted", decision.errorCode)
        assertTrue(decision.penalizeAccount)
        assertTrue(decision.switchProvider)
        assertEquals(1_700_000_000L, decision.resetAt ?: -1L)
        assertEquals(RefusalErrorClass.QUOTA_LIMITED, decision.errorClass)
        assertEquals("quota hit", decision.message)
        assertEquals("命中正文配额标记", decision.refusalLabel)
        assertEquals(parseObject("{\"code\":\"quota_exhausted\",\"message\":\"quota hit\"}"), decision.toErrorBody())

        assertNull(RefusalGate.retryDecision(hit, 0L).resetAt)
        assertNull(RefusalGate.retryDecision(hit, -5L).resetAt)
        assertNull(RefusalGate.retryDecision(hit).resetAt)
    }

    @Test
    fun retryDecisionMapsContentRefusalToNonPenalisedFetch() {
        val hit = RefusalHit(RefusalErrorClass.CONTENT_BLOCKED, "content hit", "finish_reason=content_filter")
        val decision = RefusalGate.retryDecision(hit, quotaResetAt = 1_700_000_000L)
        assertEquals(502, decision.httpStatus)
        assertEquals("content_blocked", decision.errorCode)
        assertFalse(decision.penalizeAccount)
        assertTrue(decision.switchProvider)
        assertNull(decision.resetAt)
        assertEquals(parseObject("{\"code\":\"content_blocked\",\"message\":\"content hit\"}"), decision.toErrorBody())
        assertEquals(setOf("code", "message"), decision.toErrorBody().keys)
    }

    // ------------------------------------------------------------ token_count parsing

    @Test
    fun tokenCountParsesNonNegativeNumbersAndStrings() {
        assertEquals(42L, count("42") ?: -1L)
        assertEquals(0L, count("0") ?: -1L)
        assertEquals(1L, count("1.9") ?: -1L)
        assertEquals(0L, count("0.9") ?: -1L)
        assertEquals(1000L, count("1e3") ?: -1L)
        assertEquals(1000L, count("1.0e3") ?: -1L)
        assertEquals(Long.MAX_VALUE, count("9223372036854775807") ?: -1L)
        assertEquals(Long.MAX_VALUE, count("9223372036854775808") ?: -1L)
        assertEquals(Long.MAX_VALUE, count("18446744073709551615") ?: -1L)
        assertEquals(Long.MAX_VALUE, count("1e30") ?: -1L)
        assertEquals(42L, count("\"42\"") ?: -1L)
        assertEquals(42L, count("\" 42 \"") ?: -1L)
        assertEquals(42L, count("\"+42\"") ?: -1L)
        assertEquals(7L, count("\"007\"") ?: -1L)
        assertEquals(1L, count("\"1.9\"") ?: -1L)
        assertEquals(1000L, count("\"1e3\"") ?: -1L)
        assertEquals(0L, count("\"0.9\"") ?: -1L)
        assertEquals(1L, count("\"1.\"") ?: -1L)
        assertEquals(0L, count("\".5\"") ?: -1L)
        assertEquals(Long.MAX_VALUE, count("\"99999999999999999999\"") ?: -1L)
        assertEquals(Long.MAX_VALUE, count("\"9223372036854775808\"") ?: -1L)
        assertEquals(Long.MAX_VALUE, count("\"1e30\"") ?: -1L)
        assertNull(count("-1"))
        assertNull(count("-0.5"))
        assertNull(count("\"-1\""))
        assertNull(count("\"-0.5\""))
        assertNull(count("\"\""))
        assertNull(count("\"   \""))
        assertNull(count("\"abc\""))
        assertNull(count("\"12abc\""))
        assertNull(count("\"nan\""))
        assertNull(count("\"inf\""))
        assertNull(count("\"Infinity\""))
        assertNull(count("\"0x1p3\""))
        assertNull(count("\"5d\""))
        assertNull(count("true"))
        assertNull(count("false"))
        assertNull(count("null"))
        assertNull(count("[1]"))
        assertNull(count("{\"prompt_tokens\":1}"))
    }

    // --------------------------------------------------------------------- from_chat

    @Test
    fun fromChatPrefersFirstPositiveAliasAndKeepsExplicitZero() {
        assertEquals(5L, chat("{\"prompt_tokens\":0,\"input_tokens\":5,\"promptTokens\":9,\"inputTokens\":12}").prompt ?: -1L)
        assertEquals(5L, chat("{\"input_tokens\":5,\"promptTokens\":9}").prompt ?: -1L)
        assertEquals(0L, chat("{\"prompt_tokens\":0}").prompt ?: -1L)
        assertEquals(0L, chat("{\"prompt_tokens\":0,\"input_tokens\":0}").prompt ?: -1L)
        assertNull(chat("{}").prompt)
        assertNull(chat("{\"prompt_tokens\":-5}").prompt)
        assertEquals(7L, chat("{\"prompt_tokens\":-5,\"input_tokens\":\"7\"}").prompt ?: -1L)

        assertEquals(8L, chat("{\"completion_tokens\":0,\"output_tokens\":8}").completion ?: -1L)
        assertEquals(9L, chat("{\"completionTokens\":9}").completion ?: -1L)
        assertEquals(10L, chat("{\"outputTokens\":10}").completion ?: -1L)
        assertEquals(11L, chat("{\"output_tokens\":11}").completion ?: -1L)
        assertEquals(0L, chat("{\"completion_tokens\":0}").completion ?: -1L)

        assertEquals(20L, chat("{\"total_tokens\":0,\"totalTokens\":20}").total ?: -1L)
        assertEquals(21L, chat("{\"totalTokens\":\"21\"}").total ?: -1L)
        assertNull(chat("{}").total)
    }

    @Test
    fun fromChatCacheReadPrefersDetailContainersThenTopLevelAliases() {
        assertEquals(
            99L,
            chat(
                "{\"prompt_tokens_details\":{\"cached_tokens\":0}," +
                    "\"input_tokens_details\":{\"cached_tokens\":99},\"cache_read_input_tokens\":481}",
            ).cacheRead ?: -1L,
        )
        assertEquals(
            481L,
            chat("{\"prompt_tokens_details\":{\"cached_tokens\":0},\"cache_read_input_tokens\":481}").cacheRead ?: -1L,
        )
        assertEquals(77L, chat("{\"prompt_tokens_details.cached_tokens\":77}").cacheRead ?: -1L)
        assertEquals(66L, chat("{\"input_tokens_details\":{\"cached_input_tokens\":66}}").cacheRead ?: -1L)
        assertEquals(55L, chat("{\"prompt_cache_hit_tokens\":55}").cacheRead ?: -1L)
        assertEquals(44L, chat("{\"cacheReadInputTokens\":\"44\"}").cacheRead ?: -1L)
        assertEquals(33L, chat("{\"cached_tokens\":33}").cacheRead ?: -1L)
        assertEquals(0L, chat("{\"cached_tokens\":0}").cacheRead ?: -1L)
        assertNull(chat("{\"prompt_tokens_details\":\"bad\",\"cached_tokens\":-1}").cacheRead)
        assertNull(chat("{}").cacheRead)
    }

    @Test
    fun fromChatCacheCreationBreakdownAndOneHourPrecedence() {
        val breakdown = chat(
            "{\"cache_creation\":{\"ephemeral_5m_input_tokens\":200,\"ephemeral_1h_input_tokens\":300}}",
        )
        assertEquals(500L, breakdown.cacheCreation ?: -1L)
        assertEquals(300L, breakdown.cacheCreation1h ?: -1L)
        assertEquals(
            9L,
            chat(
                "{\"cache_creation_input_tokens\":9," +
                    "\"cache_creation\":{\"ephemeral_5m_input_tokens\":200,\"ephemeral_1h_input_tokens\":300}}",
            ).cacheCreation ?: -1L,
        )
        assertEquals(
            500L,
            chat(
                "{\"cache_creation_input_tokens\":0," +
                    "\"cache_creation\":{\"ephemeral_5m_input_tokens\":200,\"ephemeral_1h_input_tokens\":300}}",
            ).cacheCreation ?: -1L,
        )
        assertEquals(12L, chat("{\"cache_creation\":{\"ephemeral_1h_input_tokens\":12}}").cacheCreation ?: -1L)
        assertEquals(
            0L,
            chat(
                "{\"cache_creation\":{\"ephemeral_5m_input_tokens\":0,\"ephemeral_1h_input_tokens\":0}}",
            ).cacheCreation ?: -1L,
        )
        assertNull(chat("{\"cache_creation\":{}}").cacheCreation)
        assertNull(chat("{\"cache_creation\":\"bad\"}").cacheCreation)
        assertEquals(50L, chat("{\"cache_creation_1h_tokens\":50}").cacheCreation1h ?: -1L)
        assertEquals(60L, chat("{\"cacheCreation1hTokens\":\"60\"}").cacheCreation1h ?: -1L)
        assertEquals(
            70L,
            chat(
                "{\"cache_creation\":{\"ephemeral_1h_input_tokens\":70},\"cache_creation_1h_tokens\":50}",
            ).cacheCreation1h ?: -1L,
        )
        assertEquals(
            50L,
            chat(
                "{\"cache_creation\":{\"ephemeral_1h_input_tokens\":0},\"cache_creation_1h_tokens\":50}",
            ).cacheCreation1h ?: -1L,
        )
        assertNull(chat("{}").cacheCreation1h)
        assertEquals(5L, chat("{\"prompt_tokens_details\":{\"cache_write_tokens\":5}}").cacheCreation ?: -1L)
    }

    @Test
    fun fromChatReasoningPriorityAndDeferredFields() {
        assertEquals(
            11L,
            chat(
                "{\"completion_tokens_details\":{\"reasoning_tokens\":11}," +
                    "\"output_tokens_details\":{\"reasoning_tokens\":22}," +
                    "\"reasoning_tokens\":33,\"thoughtsTokenCount\":44}",
            ).reasoning ?: -1L,
        )
        assertEquals(
            22L,
            chat(
                "{\"completion_tokens_details\":{\"reasoning_tokens\":0}," +
                    "\"output_tokens_details\":{\"reasoning_tokens\":22},\"reasoning_tokens\":33}",
            ).reasoning ?: -1L,
        )
        assertEquals(33L, chat("{\"reasoning_tokens\":33,\"reasoningTokens\":44,\"thoughtsTokenCount\":55}").reasoning ?: -1L)
        assertEquals(44L, chat("{\"reasoningTokens\":44,\"thoughtsTokenCount\":55}").reasoning ?: -1L)
        assertEquals(55L, chat("{\"thoughtsTokenCount\":\"55\"}").reasoning ?: -1L)
        assertEquals(5L, chat("{\"completion_tokens_details\":\"bad\",\"reasoning_tokens\":5}").reasoning ?: -1L)
        assertEquals(0L, chat("{\"completion_tokens_details\":{\"reasoning_tokens\":0}}").reasoning ?: -1L)
        assertNull(chat("{}").reasoning)

        val deferred = chat(
            "{\"magpie_deferred\":{\"prompt_tokens\":1,\"completion_tokens\":2," +
                "\"cached_tokens\":3,\"cache_write_tokens\":4}}",
        )
        assertEquals(1L, deferred.deferredPrompt ?: -1L)
        assertEquals(2L, deferred.deferredCompletion ?: -1L)
        assertEquals(3L, deferred.deferredCacheRead ?: -1L)
        assertEquals(4L, deferred.deferredCacheWrite ?: -1L)
        assertNull(chat("{\"magpie_deferred\":\"bad\"}").deferredPrompt)
        assertNull(chat("{\"magpie_deferred\":{\"prompt_tokens\":-1}}").deferredPrompt)
    }

    @Test
    fun fromChatCacheUnknownRequiresStrictBooleanTrue() {
        assertTrue(chat("{\"magpie_cache_unknown\":true}").cacheUnknown)
        assertFalse(chat("{\"magpie_cache_unknown\":\"true\"}").cacheUnknown)
        assertFalse(chat("{\"magpie_cache_unknown\":1}").cacheUnknown)
        assertFalse(chat("{\"magpie_cache_unknown\":false}").cacheUnknown)
        assertFalse(chat("{}").cacheUnknown)
    }

    // ------------------------------------------------------------------------ absorb

    @Test
    fun absorbReplacesOlderPositiveFieldsButKeepsOmittedOnes() {
        val first = chat(
            "{\"prompt_tokens\":100,\"completion_tokens\":5,\"total_tokens\":105," +
                "\"cache_read_input_tokens\":80,\"cache_creation_input_tokens\":3," +
                "\"reasoning_tokens\":2,\"magpie_deferred\":{\"prompt_tokens\":1,\"cached_tokens\":4}," +
                "\"magpie_cache_unknown\":true}",
        )
        val merged = first.absorb(chat("{\"completion_tokens\":9}"))
        assertEquals(100L, merged.prompt ?: -1L)
        assertEquals(9L, merged.completion ?: -1L)
        assertNull(merged.total)
        assertEquals(80L, merged.cacheRead ?: -1L)
        assertEquals(3L, merged.cacheCreation ?: -1L)
        assertEquals(2L, merged.reasoning ?: -1L)
        assertEquals(1L, merged.deferredPrompt ?: -1L)
        assertEquals(4L, merged.deferredCacheRead ?: -1L)
        assertNull(merged.deferredCompletion)
        assertNull(merged.deferredCacheWrite)
        assertTrue(merged.cacheUnknown)
        assertEquals(109L, merged.totalTokens())
    }

    @Test
    fun absorbResetsTotalWhenNewFrameReportsMainCounter() {
        val first = chat("{\"prompt_tokens\":100,\"completion_tokens\":5,\"total_tokens\":105}")

        val promptOnly = first.absorb(chat("{\"prompt_tokens\":120}"))
        assertEquals(120L, promptOnly.prompt ?: -1L)
        assertEquals(5L, promptOnly.completion ?: -1L)
        assertNull(promptOnly.total)
        assertEquals(125L, promptOnly.totalTokens())

        val completionOnly = first.absorb(chat("{\"completion_tokens\":9}"))
        assertEquals(100L, completionOnly.prompt ?: -1L)
        assertEquals(9L, completionOnly.completion ?: -1L)
        assertNull(completionOnly.total)
        assertEquals(109L, completionOnly.totalTokens())

        val totalOnly = first.absorb(chat("{\"total_tokens\":200}"))
        assertEquals(100L, totalOnly.prompt ?: -1L)
        assertEquals(5L, totalOnly.completion ?: -1L)
        assertEquals(200L, totalOnly.total ?: -1L)
        assertEquals(200L, totalOnly.totalTokens())

        val kept = first.absorb(ChatTokenUsage())
        assertEquals(100L, kept.prompt ?: -1L)
        assertEquals(5L, kept.completion ?: -1L)
        assertEquals(105L, kept.total ?: -1L)
        assertEquals(105L, kept.totalTokens())
    }

    @Test
    fun absorbExplicitZerosOverrideOldValuesAndCacheUnknownAccumulates() {
        val first = chat(
            "{\"prompt_tokens\":100,\"completion_tokens\":5,\"total_tokens\":105," +
                "\"cache_read_input_tokens\":80,\"cache_creation_input_tokens\":3," +
                "\"reasoning_tokens\":2,\"magpie_deferred\":{\"prompt_tokens\":1,\"cached_tokens\":4}," +
                "\"magpie_cache_unknown\":true}",
        )
        val zeroed = first.absorb(chat("{\"prompt_tokens\":0,\"completion_tokens\":0}"))
        assertEquals(0L, zeroed.prompt ?: -1L)
        assertEquals(0L, zeroed.completion ?: -1L)
        assertNull(zeroed.total)
        assertEquals(0L, zeroed.totalTokens())
        assertEquals(80L, zeroed.cacheRead ?: -1L)
        assertEquals(3L, zeroed.cacheCreation ?: -1L)
        assertEquals(2L, zeroed.reasoning ?: -1L)
        assertEquals(1L, zeroed.deferredPrompt ?: -1L)
        assertEquals(4L, zeroed.deferredCacheRead ?: -1L)
        assertTrue(zeroed.cacheUnknown)
        assertTrue(first.absorb(chat("{\"completion_tokens\":9}")).cacheUnknown)
        assertTrue(first.cacheUnknown)
    }

    @Test
    fun absorbCacheCreationOneHourUsesSameOverrideSemantics() {
        val first = chat(
            "{\"cache_creation\":{\"ephemeral_1h_input_tokens\":70},\"cacheCreation1hTokens\":50}",
        )
        assertEquals(70L, first.cacheCreation1h ?: -1L)
        val next = first.absorb(chat("{\"cache_creation_1h_tokens\":40}"))
        assertEquals(40L, next.cacheCreation1h ?: -1L)
        assertEquals(0L, ChatTokenUsage(cacheCreation1h = 0L).cacheCreation1h ?: -1L)
    }

    @Test
    fun totalTokensUsesReportedTotalWhenLargerAndNeverSmaller() {
        assertEquals(0L, ChatTokenUsage().totalTokens())
        assertEquals(5L, ChatTokenUsage(prompt = 5L).totalTokens())
        assertEquals(7L, ChatTokenUsage(prompt = 5L, completion = 2L).totalTokens())
        assertEquals(20L, ChatTokenUsage(prompt = 5L, completion = 2L, total = 20L).totalTokens())
        assertEquals(7L, ChatTokenUsage(prompt = 5L, completion = 2L, total = 3L).totalTokens())
        assertEquals(7L, ChatTokenUsage(prompt = 5L, completion = 2L, total = -10L).totalTokens())
        assertEquals(Long.MAX_VALUE, ChatTokenUsage(prompt = Long.MAX_VALUE, completion = 1L).totalTokens())
        assertEquals(
            Long.MAX_VALUE,
            ChatTokenUsage(prompt = Long.MAX_VALUE, completion = Long.MAX_VALUE, total = 1L).totalTokens(),
        )
    }

    // --------------------------------------------------------------------- write_chat

    @Test
    fun writeChatWritesAllCanonicalFields() {
        val tokens = ChatTokenUsage(
            prompt = 5L,
            completion = 2L,
            cacheRead = 80L,
            cacheCreation = 3L,
            reasoning = 1L,
            deferredPrompt = 4L,
            deferredCompletion = 6L,
            deferredCacheRead = 7L,
            deferredCacheWrite = 8L,
            cacheUnknown = true,
        )
        val write = tokens.writeChat(parseObject("{\"id\":\"x\"}"))
        assertTrue(write.changed)
        assertEquals(
            parseObject(
                "{\"id\":\"x\",\"prompt_tokens\":5,\"completion_tokens\":2,\"total_tokens\":7," +
                    "\"prompt_tokens_details\":{\"cached_tokens\":80}," +
                    "\"cache_creation_input_tokens\":3," +
                    "\"completion_tokens_details\":{\"reasoning_tokens\":1}," +
                    "\"magpie_deferred\":{\"prompt_tokens\":4,\"completion_tokens\":6," +
                    "\"cached_tokens\":7,\"cache_write_tokens\":8}," +
                    "\"magpie_cache_unknown\":true}",
            ),
            write.usage,
        )
    }

    @Test
    fun writeChatNoOpsOnEmptyUsageAndWritesTotalOnlyWhenPresent() {
        val empty = parseObject("{}")
        val noop = ChatTokenUsage().writeChat(empty)
        assertFalse(noop.changed)
        assertEquals(empty, noop.usage)

        val totalOnly = ChatTokenUsage(total = 50L).writeChat(empty)
        assertTrue(totalOnly.changed)
        assertEquals(parseObject("{\"total_tokens\":50}"), totalOnly.usage)

        val flagOnly = ChatTokenUsage(cacheUnknown = true).writeChat(empty)
        assertTrue(flagOnly.changed)
        assertEquals(parseObject("{\"magpie_cache_unknown\":true}"), flagOnly.usage)
        assertFalse(
            ChatTokenUsage(cacheUnknown = true)
                .writeChat(parseObject("{\"magpie_cache_unknown\":true}"))
                .changed,
        )
    }

    @Test
    fun writeChatReplacesNonObjectDetailsAndLeavesMissingCacheFieldsAlone() {
        val usage = parseObject("{\"prompt_tokens\":5,\"cache_read_input_tokens\":80,\"prompt_tokens_details\":\"oops\"}")
        val out = UsageNormalize.normalizeChat(usage)!!
        assertEquals(
            parseObject(
                "{\"prompt_tokens\":5,\"cache_read_input_tokens\":80," +
                    "\"prompt_tokens_details\":{\"cached_tokens\":80},\"total_tokens\":5}",
            ),
            out,
        )

        val reasoning = parseObject("{\"reasoning_tokens\":2,\"completion_tokens_details\":{\"other\":1}}")
        val reasoningOut = UsageNormalize.normalizeChat(reasoning)!!
        assertEquals(
            parseObject("{\"reasoning_tokens\":2,\"completion_tokens_details\":{\"other\":1,\"reasoning_tokens\":2}}"),
            reasoningOut,
        )

        val nonObjectReasoning = parseObject("{\"reasoning_tokens\":2,\"completion_tokens_details\":\"oops\"}")
        assertEquals(
            parseObject("{\"reasoning_tokens\":2,\"completion_tokens_details\":{\"reasoning_tokens\":2}}"),
            UsageNormalize.normalizeChat(nonObjectReasoning),
        )
    }

    // ------------------------------------------------------------------- normalize_chat

    @Test
    fun normalizeChatAddsCanonicalFieldsAndKeepsUpstreamAliases() {
        val normalized = UsageNormalize.normalizeChat(parseObject("{\"input_tokens\":5,\"output_tokens\":2}"))
        assertEquals(
            parseObject("{\"input_tokens\":5,\"output_tokens\":2,\"prompt_tokens\":5,\"completion_tokens\":2,\"total_tokens\":7}"),
            normalized,
        )
        assertNull(UsageNormalize.normalizeChat(normalized!!))
    }

    @Test
    fun normalizeChatReturnsNullForAlreadyCanonicalUsage() {
        assertNull(UsageNormalize.normalizeChat(parseObject("{\"prompt_tokens\":5,\"completion_tokens\":2,\"total_tokens\":7}")))
        assertNull(UsageNormalize.normalizeChat(parseObject("{}")))
        assertNull(UsageNormalize.normalizeChat(parseObject("{\"id\":\"x\"}")))
        assertNull(UsageNormalize.normalizeChat(parseObject("{\"magpie_cache_unknown\":true}")))
        assertNull(UsageNormalize.normalizeChat(parseObject("{\"magpie_cache_unknown\":\"true\"}")))
        assertNull(
            UsageNormalize.normalizeChat(
                parseObject(
                    "{\"prompt_tokens\":5,\"completion_tokens\":2,\"total_tokens\":7," +
                        "\"prompt_tokens_details\":{\"cached_tokens\":80},\"cache_read_input_tokens\":80}",
                ),
            ),
        )
    }

    @Test
    fun normalizeChatTotalRules() {
        assertEquals(
            parseObject("{\"prompt_tokens\":5,\"completion_tokens\":2,\"total_tokens\":7}"),
            UsageNormalize.normalizeChat(parseObject("{\"prompt_tokens\":5,\"completion_tokens\":2}")),
        )
        assertNull(
            UsageNormalize.normalizeChat(parseObject("{\"prompt_tokens\":5,\"completion_tokens\":2,\"total_tokens\":20}")),
        )
        assertEquals(
            parseObject("{\"prompt_tokens\":5,\"completion_tokens\":2,\"total_tokens\":7}"),
            UsageNormalize.normalizeChat(parseObject("{\"prompt_tokens\":5,\"completion_tokens\":2,\"total_tokens\":3}")),
        )
        assertEquals(
            parseObject("{\"prompt_tokens\":5,\"completion_tokens\":2,\"total_tokens\":7}"),
            UsageNormalize.normalizeChat(parseObject("{\"prompt_tokens\":5,\"completion_tokens\":2,\"total_tokens\":\"bad\"}")),
        )
    }

    @Test
    fun normalizeChatOverridesPlaceholderZerosWithAliasPositives() {
        val out = UsageNormalize.normalizeChat(
            parseObject("{\"prompt_tokens\":0,\"input_tokens\":120,\"completion_tokens\":0,\"output_tokens\":30}"),
        )!!
        assertEquals(
            parseObject(
                "{\"prompt_tokens\":120,\"input_tokens\":120,\"completion_tokens\":30," +
                    "\"output_tokens\":30,\"total_tokens\":150}",
            ),
            out,
        )
    }

    @Test
    fun normalizeChatNormalisesNumericStringsAndDecimals() {
        assertEquals(
            parseObject("{\"prompt_tokens\":10,\"completion_tokens\":2,\"total_tokens\":12}"),
            UsageNormalize.normalizeChat(parseObject("{\"prompt_tokens\":\"10\",\"completion_tokens\":\"2\"}")),
        )
        assertEquals(
            parseObject("{\"prompt_tokens\":10,\"completion_tokens\":2,\"total_tokens\":12}"),
            UsageNormalize.normalizeChat(parseObject("{\"prompt_tokens\":10.0,\"completion_tokens\":2,\"total_tokens\":1}")),
        )
    }

    @Test
    fun normalizeChatWritesNestedDetailsAndCacheUnknownFlag() {
        val out = UsageNormalize.normalizeChat(
            parseObject(
                "{\"prompt_tokens\":5,\"completion_tokens\":2,\"cache_read_input_tokens\":80," +
                    "\"cache_creation_input_tokens\":3,\"reasoning_tokens\":1," +
                    "\"magpie_deferred\":{\"prompt_tokens\":4,\"completion_tokens\":6," +
                    "\"cached_tokens\":7,\"cache_write_tokens\":8}," +
                    "\"magpie_cache_unknown\":true}",
            ),
        )!!
        assertEquals(
            parseObject(
                "{\"prompt_tokens\":5,\"completion_tokens\":2,\"total_tokens\":7," +
                    "\"cache_read_input_tokens\":80,\"prompt_tokens_details\":{\"cached_tokens\":80}," +
                    "\"cache_creation_input_tokens\":3,\"reasoning_tokens\":1," +
                    "\"completion_tokens_details\":{\"reasoning_tokens\":1}," +
                    "\"magpie_deferred\":{\"prompt_tokens\":4,\"completion_tokens\":6," +
                    "\"cached_tokens\":7,\"cache_write_tokens\":8},\"magpie_cache_unknown\":true}",
            ),
            out,
        )
        assertNull(UsageNormalize.normalizeChat(out))
    }

    @Test
    fun normalizeChatCacheOnlyAndStrictBooleanFlag() {
        assertEquals(
            parseObject("{\"cache_read_input_tokens\":40,\"prompt_tokens_details\":{\"cached_tokens\":40}}"),
            UsageNormalize.normalizeChat(parseObject("{\"cache_read_input_tokens\":40}")),
        )
        assertEquals(
            parseObject("{\"magpie_cache_unknown\":true,\"input_tokens\":\"1\",\"prompt_tokens\":1,\"total_tokens\":1}"),
            UsageNormalize.normalizeChat(parseObject("{\"magpie_cache_unknown\":true,\"input_tokens\":\"1\"}")),
        )
        assertEquals(
            parseObject("{\"magpie_cache_unknown\":\"true\",\"input_tokens\":\"1\",\"prompt_tokens\":1,\"total_tokens\":1}"),
            UsageNormalize.normalizeChat(parseObject("{\"magpie_cache_unknown\":\"true\",\"input_tokens\":\"1\"}")),
        )
    }

    // --------------------------------------------------------------------- merge_chat

    @Test
    fun mergeChatCanonicalisesFirstFrame() {
        assertEquals(
            parseObject(
                "{\"id\":\"a\",\"input_tokens\":50,\"output_tokens\":7," +
                    "\"prompt_tokens\":50,\"completion_tokens\":7,\"total_tokens\":57}",
            ),
            UsageNormalize.mergeChat(null, parseObject("{\"id\":\"a\",\"input_tokens\":50,\"output_tokens\":7}")),
        )
    }

    @Test
    fun mergeChatExplicitZeroInNewFrameBeatsOldAliasPositive() {
        val current = parseObject(
            "{\"id\":\"a\",\"input_tokens\":50,\"output_tokens\":7," +
                "\"prompt_tokens\":50,\"completion_tokens\":7,\"total_tokens\":57}",
        )
        assertEquals(
            parseObject("{\"id\":\"b\",\"prompt_tokens\":0,\"completion_tokens\":7,\"total_tokens\":7}"),
            UsageNormalize.mergeChat(current, parseObject("{\"id\":\"b\",\"prompt_tokens\":0}")),
        )
    }

    @Test
    fun mergeChatCarriesOldCanonicalFieldsWhenUpdateOmitsThem() {
        val current = parseObject("{\"prompt_tokens\":100,\"completion_tokens\":5,\"total_tokens\":105}")
        assertEquals(
            parseObject("{\"id\":\"x\",\"prompt_tokens\":100,\"completion_tokens\":5,\"total_tokens\":105}"),
            UsageNormalize.mergeChat(current, parseObject("{\"id\":\"x\"}")),
        )
        assertEquals(
            parseObject("{\"id\":\"y\",\"completion_tokens\":9,\"prompt_tokens\":100,\"total_tokens\":109}"),
            UsageNormalize.mergeChat(current, parseObject("{\"id\":\"y\",\"completion_tokens\":9}")),
        )
    }

    @Test
    fun mergeChatCarriesAliasDerivedPositiveAsCanonicalFields() {
        val current = UsageNormalize.mergeChat(
            null,
            parseObject("{\"prompt_tokens\":0,\"input_tokens\":50,\"completion_tokens\":1}"),
        )
        assertEquals(
            parseObject("{\"input_tokens\":50,\"prompt_tokens\":50,\"completion_tokens\":1,\"total_tokens\":51}"),
            current,
        )
        assertEquals(
            parseObject("{\"completion_tokens\":2,\"prompt_tokens\":50,\"total_tokens\":52}"),
            UsageNormalize.mergeChat(current, parseObject("{\"completion_tokens\":2}")),
        )
    }

    @Test
    fun mergeChatPreservesCacheDetailsCacheUnknownAndEmptyUpdate() {
        val current = parseObject(
            "{\"prompt_tokens\":100,\"completion_tokens\":5,\"total_tokens\":105," +
                "\"prompt_tokens_details\":{\"cached_tokens\":80},\"magpie_cache_unknown\":true}",
        )
        assertEquals(
            parseObject(
                "{\"id\":\"c\",\"prompt_tokens_details\":{\"cached_tokens\":80}," +
                    "\"prompt_tokens\":100,\"completion_tokens\":5,\"total_tokens\":105," +
                    "\"magpie_cache_unknown\":true}",
            ),
            UsageNormalize.mergeChat(current, parseObject("{\"id\":\"c\",\"prompt_tokens_details\":{\"cached_tokens\":80}}")),
        )
        assertEquals(
            parseObject("{\"prompt_tokens\":100,\"completion_tokens\":5,\"total_tokens\":105}"),
            UsageNormalize.mergeChat(
                parseObject("{\"prompt_tokens\":100,\"completion_tokens\":5,\"total_tokens\":105}"),
                parseObject("{}"),
            ),
        )
        assertEquals(parseObject("{}"), UsageNormalize.mergeChat(null, parseObject("{}")))
    }

    // ---------------------------------------------------------------- usage stream

    @Test
    fun streamFastPathReturnsCleanChunkUntouched() {
        val normalizer = UsageStreamNormalizer()
        val chunk = bytes("data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\n")
        assertSame(chunk, normalizer.push(chunk))
        assertEquals(ChatTokenUsage(), normalizer.accumulatedUsage)
        assertFalse(normalizer.isEnded)
        assertNull(normalizer.end())
        assertTrue(normalizer.isEnded)
        assertNull(normalizer.push(bytes("data: x\n")))
        assertNull(normalizer.fail())
    }

    @Test
    fun streamBuffersPartialLineAndEmitsItUnchangedWithoutUsageMarker() {
        val normalizer = UsageStreamNormalizer()
        val start = "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}"
        assertNull(pushText(normalizer, start))
        assertEquals(start + "\n\n", pushText(normalizer, "\n\n"))
        assertEquals(ChatTokenUsage(), normalizer.accumulatedUsage)
    }

    @Test
    fun streamNormalisesUsageFrameAndPreservesBlankLine() {
        val normalizer = UsageStreamNormalizer()
        val chunk = "data: {\"id\":\"c1\",\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5}}\n\n"
        assertEquals(
            "data: {\"choices\":[],\"id\":\"c1\",\"usage\":{\"completion_tokens\":5," +
                "\"prompt_tokens\":10,\"total_tokens\":15}}\n\n",
            pushText(normalizer, chunk),
        )
        assertEquals(10L, normalizer.accumulatedUsage.prompt ?: -1L)
        assertEquals(5L, normalizer.accumulatedUsage.completion ?: -1L)
        assertNull(normalizer.accumulatedUsage.total)
        assertEquals(15L, normalizer.accumulatedUsage.totalTokens())
    }

    @Test
    fun streamKeepsCrlfEndingsWhenRewriting() {
        val normalizer = UsageStreamNormalizer()
        assertEquals(
            "data: {\"usage\":{\"prompt_tokens\":5,\"total_tokens\":5}}\r\n\r\n",
            pushText(normalizer, "data: {\"usage\":{\"prompt_tokens\":5}}\r\n\r\n"),
        )
        assertEquals(5L, normalizer.accumulatedUsage.prompt ?: -1L)
    }

    @Test
    fun streamLeavesAlreadyNormalisedLineByteUntouchedButAbsorbsIt() {
        val normalizer = UsageStreamNormalizer()
        val line = "data: {\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":5,\"total_tokens\":105}}\n"
        assertEquals(line, pushText(normalizer, line))
        assertEquals(100L, normalizer.accumulatedUsage.prompt ?: -1L)
        assertEquals(105L, normalizer.accumulatedUsage.total ?: -1L)
        assertEquals(
            "data: {\"usage\":{\"completion_tokens\":9,\"prompt_tokens\":100,\"total_tokens\":109}}\n",
            pushText(normalizer, "data: {\"usage\":{\"completion_tokens\":9}}\n"),
        )
    }

    @Test
    fun streamNormalisesMultipleFramesInOneChunk() {
        val normalizer = UsageStreamNormalizer()
        val chunk = "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":5}}\n\n" +
            "data: {\"choices\":[],\"usage\":{\"completion_tokens\":9}}\n\n" +
            "data: [DONE]\n\n"
        assertEquals(
            "data: {\"choices\":[],\"usage\":{\"completion_tokens\":5,\"prompt_tokens\":100," +
                "\"total_tokens\":105}}\n\n" +
                "data: {\"choices\":[],\"usage\":{\"completion_tokens\":9,\"prompt_tokens\":100," +
                "\"total_tokens\":109}}\n\n" +
                "data: [DONE]\n\n",
            pushText(normalizer, chunk),
        )
        assertEquals(100L, normalizer.accumulatedUsage.prompt ?: -1L)
        assertEquals(9L, normalizer.accumulatedUsage.completion ?: -1L)
        assertNull(normalizer.accumulatedUsage.total)
        assertEquals(109L, normalizer.accumulatedUsage.totalTokens())
    }

    @Test
    fun streamExplicitZeroInLaterFrameOverridesPreviousValue() {
        val normalizer = UsageStreamNormalizer()
        val first = "data: {\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":5,\"total_tokens\":105}}\n"
        assertEquals(first, pushText(normalizer, first))
        assertEquals(
            "data: {\"usage\":{\"completion_tokens\":9,\"prompt_tokens\":0,\"total_tokens\":9}}\n",
            pushText(normalizer, "data: {\"usage\":{\"prompt_tokens\":0,\"completion_tokens\":9}}\n"),
        )
        assertEquals(0L, normalizer.accumulatedUsage.prompt ?: -1L)
        assertEquals(9L, normalizer.accumulatedUsage.completion ?: -1L)
        assertEquals(9L, normalizer.accumulatedUsage.totalTokens())
    }

    @Test
    fun streamPropagatesCacheReadAndReasoningIntoLaterFrames() {
        val normalizer = UsageStreamNormalizer()
        val frame = "data: {\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2," +
            "\"cache_read_input_tokens\":80,\"reasoning_tokens\":1}}\n"
        assertEquals(
            "data: {\"usage\":{\"cache_read_input_tokens\":80,\"completion_tokens\":2," +
                "\"completion_tokens_details\":{\"reasoning_tokens\":1},\"prompt_tokens\":10," +
                "\"prompt_tokens_details\":{\"cached_tokens\":80},\"reasoning_tokens\":1," +
                "\"total_tokens\":12}}\n",
            pushText(normalizer, frame),
        )
        assertEquals(
            "data: {\"usage\":{\"completion_tokens\":3," +
                "\"completion_tokens_details\":{\"reasoning_tokens\":1},\"prompt_tokens\":10," +
                "\"prompt_tokens_details\":{\"cached_tokens\":80},\"total_tokens\":13}}\n",
            pushText(normalizer, "data: {\"usage\":{\"completion_tokens\":3}}\n"),
        )
        assertEquals(80L, normalizer.accumulatedUsage.cacheRead ?: -1L)
        assertEquals(1L, normalizer.accumulatedUsage.reasoning ?: -1L)
    }

    @Test
    fun streamRewritesKeysRecursivelyInSortedOrder() {
        val normalizer = UsageStreamNormalizer()
        assertEquals(
            "data: {\"usage\":{\"prompt_tokens\":10,\"total_tokens\":10}," +
                "\"x-extra\":{\"a\":[3,{\"c\":5,\"d\":4}],\"b\":2}}\n",
            pushText(normalizer, "data: {\"usage\":{\"prompt_tokens\":10},\"x-extra\":{\"b\":2,\"a\":[3,{\"d\":4,\"c\":5}]}}\n"),
        )
    }

    @Test
    fun streamNormalisesCompactDataPrefixAndKeepsUnicode() {
        val normalizer = UsageStreamNormalizer()
        assertEquals(
            "data: {\"usage\":{\"prompt_tokens\":5,\"total_tokens\":5}}\n",
            pushText(normalizer, "data:{\"usage\":{\"prompt_tokens\":5}}\n"),
        )
        assertEquals(
            "data: {\"id\":\"测试\",\"usage\":{\"completion_tokens\":1,\"prompt_tokens\":1,\"total_tokens\":2}}\n",
            pushText(normalizer, "data: {\"id\":\"测试\",\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1}}\n"),
        )
    }

    @Test
    fun streamIgnoresNonDataLinesAndUsageOutsideDataFrames() {
        val normalizer = UsageStreamNormalizer()
        val mixed = "event: \"usage\"\ncomment: \"usage\"\ndata: {\"choices\":[],\"usage\":null}\n"
        assertEquals(mixed, pushText(normalizer, mixed))
        assertEquals("DATA: {\"usage\":{\"prompt_tokens\":5}}\n", pushText(normalizer, "DATA: {\"usage\":{\"prompt_tokens\":5}}\n"))
        assertEquals("data: {\"usages\":{\"prompt_tokens\":5}}\n", pushText(normalizer, "data: {\"usages\":{\"prompt_tokens\":5}}\n"))
        assertEquals(ChatTokenUsage(), normalizer.accumulatedUsage)
    }

    @Test
    fun streamLeavesMalformedUsagePayloadRawAndContinues() {
        val normalizer = UsageStreamNormalizer()
        assertEquals("data: {\"usage\": broken}\n\n", pushText(normalizer, "data: {\"usage\": broken}\n\n"))
        assertEquals(
            "data: {\"usage\":{\"prompt_tokens\":5,\"total_tokens\":5}}\n",
            pushText(normalizer, "data: {\"usage\":{\"prompt_tokens\":5}}\n"),
        )
        assertEquals(5L, normalizer.accumulatedUsage.prompt ?: -1L)
    }

    @Test
    fun streamLeavesNonObjectUsageAndNonObjectChunksRaw() {
        val normalizer = UsageStreamNormalizer()
        val cases = listOf(
            "data: {\"usage\":null}\n",
            "data: {\"usage\":[]}\n",
            "data: {\"usage\":\"x\"}\n",
            "data: {\"usage\":true}\n",
            "data: [{\"usage\":{\"prompt_tokens\":5}}]\n",
        )
        for (chunk in cases) {
            assertEquals(chunk, pushText(normalizer, chunk))
        }
        assertEquals(ChatTokenUsage(), normalizer.accumulatedUsage)
    }

    @Test
    fun streamLeavesInvalidUtf8UsageLineRawAndStillProcessesNextLine() {
        val normalizer = UsageStreamNormalizer()
        val invalid = bytes("data: {\"usage\":\"").plus(byteArrayOf(0xFF.toByte())).plus(bytes("\"}\n"))
        val out = normalizer.push(invalid)
        assertArrayEquals(invalid, out ?: ByteArray(0))
        assertEquals(ChatTokenUsage(), normalizer.accumulatedUsage)
        assertEquals(
            "data: {\"usage\":{\"prompt_tokens\":5,\"total_tokens\":5}}\n",
            pushText(normalizer, "data: {\"usage\":{\"prompt_tokens\":5}}\n"),
        )
    }

    @Test
    fun streamOversizeLinePassesThroughRawAndResetsAtNewline() {
        val normalizer = UsageStreamNormalizer(maxLineBytes = 16)
        val first = "data: {\"usage\":"
        assertEquals(15, bytes(first).size)
        assertNull(pushText(normalizer, first))
        val rest = "{\"prompt_tokens\":5}}\n"
        assertEquals(first + rest, pushText(normalizer, rest))
        assertEquals(ChatTokenUsage(), normalizer.accumulatedUsage)
        assertNull(pushText(normalizer, "data: hi"))
        assertEquals("data: hi", text(normalizer.end()))
        assertTrue(normalizer.isEnded)
    }

    @Test
    fun streamOversizeLineSpanningMultipleChunksStaysPassThroughUntilNewline() {
        val normalizer = UsageStreamNormalizer(maxLineBytes = 16)
        val first = "data: {\"usage\":"
        assertNull(pushText(normalizer, first))
        val second = "{\"prompt_tokens\":"
        assertEquals(first + second, pushText(normalizer, second))
        assertEquals("5}}\n", pushText(normalizer, "5}}\n"))
        assertEquals(ChatTokenUsage(), normalizer.accumulatedUsage)
        assertEquals("data: hi\n", pushText(normalizer, "data: hi\n"))
    }

    @Test
    fun streamLineExactlyAtCapIsRewrittenButOneByteOverPassesThrough() {
        val line = "data: {\"usage\":{\"prompt_tokens\":5}}\n"
        assertEquals(36, bytes(line).size)

        val atCap = UsageStreamNormalizer(maxLineBytes = bytes(line).size)
        assertEquals(
            "data: {\"usage\":{\"prompt_tokens\":5,\"total_tokens\":5}}\n",
            pushText(atCap, line),
        )
        assertEquals(5L, atCap.accumulatedUsage.prompt ?: -1L)

        val overCap = UsageStreamNormalizer(maxLineBytes = bytes(line).size - 1)
        assertEquals(line, pushText(overCap, line))
        assertEquals(ChatTokenUsage(), overCap.accumulatedUsage)
    }

    @Test
    fun streamEndRewritesUnterminatedTrailingLine() {
        val normalizer = UsageStreamNormalizer()
        val trailing = "data: {\"usage\":{\"prompt_tokens\":5}}"
        assertNull(pushText(normalizer, trailing))
        assertEquals(
            "data: {\"usage\":{\"prompt_tokens\":5,\"total_tokens\":5}}",
            text(normalizer.end()),
        )
        assertEquals(5L, normalizer.accumulatedUsage.prompt ?: -1L)
        assertTrue(normalizer.isEnded)
        assertNull(normalizer.end())
        assertNull(normalizer.fail())
        assertNull(normalizer.push(bytes("data: x\n")))
    }

    @Test
    fun streamFailFlushesTrailingLineRawWithoutRewriting() {
        val normalizer = UsageStreamNormalizer()
        val trailing = "data: {\"usage\":{\"prompt_tokens\":5}}"
        assertNull(pushText(normalizer, trailing))
        assertArrayEquals(bytes(trailing), normalizer.fail() ?: ByteArray(0))
        assertEquals(ChatTokenUsage(), normalizer.accumulatedUsage)
        assertTrue(normalizer.isEnded)
        assertNull(normalizer.fail())
        assertNull(normalizer.end())
        assertNull(normalizer.push(bytes("data: x\n")))
    }

    @Test
    fun streamFailKeepsTokensFromPreviouslyCompletedLines() {
        val normalizer = UsageStreamNormalizer()
        assertEquals(
            "data: {\"usage\":{\"prompt_tokens\":2,\"total_tokens\":2}}\n",
            pushText(normalizer, "data: {\"usage\":{\"prompt_tokens\":2}}\n"),
        )
        val trailing = "data: {\"usage\":{\"prompt_tokens\":5}}"
        assertNull(pushText(normalizer, trailing))
        assertArrayEquals(bytes(trailing), normalizer.fail() ?: ByteArray(0))
        assertEquals(2L, normalizer.accumulatedUsage.prompt ?: -1L)
        assertNull(normalizer.accumulatedUsage.completion)
    }

    @Test
    fun streamEndWithNoPendingLineReturnsNull() {
        val normalizer = UsageStreamNormalizer()
        assertEquals("data: hi\n\n", pushText(normalizer, "data: hi\n\n"))
        assertNull(normalizer.end())
        assertTrue(normalizer.isEnded)
    }
}
