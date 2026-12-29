package com.agent2api.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Upstream v3.7.6 `stream_timing_tests.rs` / `stall.rs` behavior port. */
class StreamTimingTest {

    private fun StreamTimingTracker.feedText(text: String, at: Long): Long? =
        feed(text.toByteArray(Charsets.UTF_8), at)

    @Test
    fun anthropicSkipsMetadataAndMeasuresRealDecodeSpeed() {
        val tracker = StreamTimingTracker()
        // t=50ms: message_start & content_block_start(text) 都不算首字
        assertNull(
            tracker.feedText(
                "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"m1\"}}\n\n",
                1050,
            ),
        )
        assertNull(tracker.feedText("event: ping\ndata: {\"type\":\"ping\"}\n\n", 2000))
        assertNull(
            tracker.feedText(
                "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n",
                3000,
            ),
        )
        // t=9000ms (相对开始 8s): 首个正文增量到达；之后 6 秒均匀输出 360 token
        assertEquals(
            9000L,
            tracker.feedText(
                "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"Hello\"}}\n\n",
                9000,
            ),
        )
        for (step in 1..60) {
            assertNull(
                tracker.feedText(
                    "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\" word\"}}\n\n",
                    9000 + step * 100L,
                ),
            )
        }
        // t=17000ms: 尾部结算等待 2 秒后才发 message_stop
        tracker.feedText("event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n", 17000)
        val summary = tracker.finish(17000)
        assertTrue(summary.isStream)
        assertEquals(9000L, summary.firstContentAt)
        assertEquals(15000L, summary.lastContentAt)
        // 即使流式段 6s < 总用时 16s 的一半，也应精准算出 360 / 6s = 60 tok/s，并剔除尾部 2s
        assertEquals(
            DecodeMetricsOutcome.exact(360, 6000),
            computeDecodeMetrics(360, 0, 1000, 1000, 17000, "anthropic", summary),
        )
    }

    @Test
    fun chatSkipsHeartbeatAndNewlineKeepaliveAndMeasuresRealDecodeSpeed() {
        val tracker = StreamTimingTracker()
        assertNull(tracker.feedText(": waiting for tool validation\n\n", 1200))
        assertNull(
            tracker.feedText(
                "data: {\"choices\":[{\"delta\":{\"role\":\"assistant\",\"content\":\"\"}}]}\n\n",
                1500,
            ),
        )
        assertNull(
            tracker.feedText(
                "data: {\"choices\":[{\"delta\":{\"content\":\"\\n\"}}]}\n\n",
                1800,
            ),
        )
        assertEquals(
            3000L,
            tracker.feedText(
                "data: {\"choices\":[{\"delta\":{\"content\":\"Hi\"}}]}\n\n",
                3000,
            ),
        )
        for (step in 1..20) {
            tracker.feedText(
                "data: {\"choices\":[{\"delta\":{\"content\":\"x\"}}]}\n\n",
                3000 + step * 100L,
            )
        }
        tracker.feedText(
            "data: {\"choices\":[{\"delta\":{\"content\":\"\\n\"}}]}\n\n",
            5900,
        )
        tracker.feedText(
            "data: {\"choices\":[],\"usage\":{\"completion_tokens\":100}}\n\ndata: [DONE]\n\n",
            6000,
        )
        val summary = tracker.finish(6000)
        assertEquals(3000L, summary.firstContentAt)
        assertEquals(5000L, summary.lastContentAt)
        assertEquals(
            DecodeMetricsOutcome.exact(100, 2000),
            computeDecodeMetrics(100, 0, 1000, null, 6000, "chat_completions", summary),
        )
    }

    @Test
    fun rejectsHeldBurstAfterLongWait() {
        val tracker = StreamTimingTracker()
        // 等待 8.2 秒后在 250ms 内一次性吐出 392 token（经典中转缓冲突发场景）
        assertEquals(
            9200L,
            tracker.feedText("data: {\"choices\":[{\"delta\":{\"content\":\"a\"}}]}\n\n", 9200),
        )
        tracker.feedText("data: {\"choices\":[{\"delta\":{\"content\":\"bcdef\"}}]}\n\n", 9450)
        val summary = tracker.finish(9500)
        assertEquals(
            DecodeMetricsOutcome.empty(DecodeStatus.UPSTREAM_BURST),
            computeDecodeMetrics(392, 0, 1000, 1000, 9500, "chat_completions", summary),
        )
    }

    @Test
    fun rejectsHeldBurstByFlowShare() {
        val tracker = StreamTimingTracker()
        // 首字很快到了，随后静默 4.8 秒，最后 200ms 倾泻 20 个大块
        assertEquals(
            1300L,
            tracker.feedText("data: {\"choices\":[{\"delta\":{\"content\":\"a\"}}]}\n\n", 1300),
        )
        for (step in 0 until 20) {
            tracker.feedText(
                "data: {\"choices\":[{\"delta\":{\"content\":\"012345678901234567890123456789\"}}]}\n\n",
                6100 + step * 10L,
            )
        }
        val summary = tracker.finish(6400)
        assertEquals(
            DecodeMetricsOutcome.empty(DecodeStatus.UPSTREAM_BURST),
            computeDecodeMetrics(500, 0, 1000, 1000, 6400, "chat_completions", summary),
        )
    }

    @Test
    fun moderatePauseBetweenSegmentsBecomesEstimatedInsteadOfDropped() {
        val tracker = StreamTimingTracker()
        // 先输出一小段，中间停顿 2.1 秒，随后在 400ms 内流出主体内容（流入跨度落入估算区间）
        assertEquals(
            1500L,
            tracker.feedText("data: {\"choices\":[{\"delta\":{\"content\":\"a\"}}]}\n\n", 1500),
        )
        for (step in 0 until 8) {
            tracker.feedText(
                "data: {\"choices\":[{\"delta\":{\"content\":\"012345678901234567890123456789\"}}]}\n\n",
                3650 + step * 50L,
            )
        }
        val summary = tracker.finish(4100)
        assertEquals(
            DecodeMetricsOutcome.estimated(500, 2500),
            computeDecodeMetrics(500, 0, 1000, 1000, 4100, "chat_completions", summary),
        )
    }

    @Test
    fun responsesExcludesReasoningTokensAndMeasuresAnswer() {
        val tracker = StreamTimingTracker()
        assertNull(
            tracker.feedText(
                "event: response.created\ndata: {\"type\":\"response.created\"}\n\n",
                1100,
            ),
        )
        assertEquals(
            4000L,
            tracker.feedText(
                "event: response.reasoning_summary_text.delta\ndata: {\"type\":\"response.reasoning_summary_text.delta\",\"delta\":\"thinking\"}\n\n",
                4000,
            ),
        )
        for (step in 0..40) {
            tracker.feedText(
                "event: response.output_text.delta\ndata: {\"type\":\"response.output_text.delta\",\"delta\":\"ans \"}\n\n",
                8000 + step * 100L,
            )
        }
        val summary = tracker.finish(12100)
        // 总输出 1500（其中思考 1200，正文 300），正文在 8000..12000ms (4s) 流出 → 75 tok/s
        assertEquals(
            DecodeMetricsOutcome.exact(300, 4000),
            computeDecodeMetrics(1500, 1200, 1000, 1000, 12100, "responses", summary),
        )
    }

    @Test
    fun toolCallsAfterBriefReasoningMeasureSpeedAccurately() {
        val tracker = StreamTimingTracker()
        // 简短思考 (< 200ms) 后直接流式调用工具（没有普通文本正文）
        assertEquals(
            2000L,
            tracker.feedText(
                "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"check file\"}}]}\n\n",
                2000,
            ),
        )
        for (step in 0..20) {
            tracker.feedText(
                "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"arg\"}}]}}]}\n\n",
                2100 + step * 100L,
            )
        }
        val summary = tracker.finish(4200)
        // 思考 20 token，工具调用 500 token，持续 2100..4100ms (2s)
        assertEquals(
            DecodeMetricsOutcome.exact(500, 2000),
            computeDecodeMetrics(520, 20, 1000, 1000, 4200, "chat_completions", summary),
        )
    }

    @Test
    fun redactedThinkingWithoutReasoningSplitReturnsHiddenReasoning() {
        val tracker = StreamTimingTracker()
        tracker.feedText(
            "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"content_block\":{\"type\":\"redacted_thinking\"}}\n\n",
            5000,
        )
        for (step in 0..15) {
            tracker.feedText(
                "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"ok \"}}\n\n",
                6000 + step * 100L,
            )
        }
        val summary = tracker.finish(7600)
        assertTrue(summary.reasoningHidden)
        assertEquals(
            DecodeMetricsOutcome.empty(DecodeStatus.HIDDEN_REASONING),
            computeDecodeMetrics(2000, 0, 1000, 1000, 7600, "anthropic", summary),
        )
    }

    @Test
    fun plainJsonIsMarkedNonStream() {
        val tracker = StreamTimingTracker()
        assertNull(tracker.feedText("{\"choices\":[{\"message\":{\"content\":\"hi\"}}]}", 1500))
        val summary = tracker.finish(1500)
        assertFalse(summary.isStream)
        assertEquals(
            DecodeMetricsOutcome.empty(DecodeStatus.NON_STREAM),
            computeDecodeMetrics(200, 0, 1000, 1000, 1500, "chat_completions", summary),
        )
    }

    @Test
    fun tinyOutputIsClassifiedAsTooShort() {
        val tracker = StreamTimingTracker()
        assertEquals(
            1200L,
            tracker.feedText("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\n", 1200),
        )
        tracker.feedText("data: {\"choices\":[{\"delta\":{\"content\":\"!\"}}]}\n\n", 1500)
        val summary = tracker.finish(1600)
        assertEquals(
            DecodeMetricsOutcome.empty(DecodeStatus.TOO_SHORT),
            computeDecodeMetrics(5, 0, 1000, 1000, 1600, "chat_completions", summary),
        )
    }

    @Test
    fun failoverAttemptStartPreventsFalseBurstRejection() {
        val tracker = StreamTimingTracker()
        // 第一轮尝试在 1000ms 发起并耗时 10s 失败，第二轮在 11000ms 发起，
        // 11300ms 出首字，700ms 内稳定输出 50 token → 真实等待仅 300ms，应正常测出速度。
        for (step in 0..7) {
            tracker.feedText(
                "data: {\"choices\":[{\"delta\":{\"content\":\"tok\"}}]}\n\n",
                11300 + step * 100L,
            )
        }
        val summary = tracker.finish(12100)
        assertEquals(
            DecodeMetricsOutcome.exact(50, 700),
            computeDecodeMetrics(50, 0, 1000, 11000, 12100, "chat_completions", summary),
        )
    }

    @Test
    fun allowsShortNormalDecodeAfterLongPrefillWait() {
        // 场景 1：大上下文等待 6s 后，700ms 内流式输出 154 token (220 tok/s) → 正常测速
        val tracker = StreamTimingTracker()
        for (step in 0..7) {
            tracker.feedText(
                "data: {\"choices\":[{\"delta\":{\"content\":\"word \"}}]}\n\n",
                7000 + step * 100L,
            )
        }
        val summary = tracker.finish(7750)
        assertEquals(
            DecodeMetricsOutcome.exact(154, 700),
            computeDecodeMetrics(154, 0, 1000, 1000, 7750, "chat_completions", summary),
        )

        // 场景 2：大上下文等待 10s 后，300ms 内流式输出 120 token (400 tok/s) → 较短窗口标为估算
        val shortTracker = StreamTimingTracker()
        for (step in 0..3) {
            shortTracker.feedText(
                "data: {\"choices\":[{\"delta\":{\"content\":\"tok\"}}]}\n\n",
                11000 + step * 100L,
            )
        }
        val shortSummary = shortTracker.finish(11350)
        assertEquals(
            DecodeMetricsOutcome.estimated(120, 300),
            computeDecodeMetrics(120, 0, 1000, 1000, 11350, "chat_completions", shortSummary),
        )
    }

    @Test
    fun geminiPacedVisibleReasoningWithSingleToolCallMeasuresFullStream() {
        val tracker = StreamTimingTracker()
        // 持续 5 秒流式输出思考分片，最后单帧返回一个 functionCall
        for (step in 0..25) {
            tracker.feedText(
                "data: {\"candidates\":[{\"content\":{\"parts\":[{\"thought\":true,\"text\":\"plan \"}]}}]}\n\n",
                6000 + step * 200L,
            )
        }
        tracker.feedText(
            "data: {\"candidates\":[{\"content\":{\"parts\":[{\"functionCall\":{\"name\":\"read_file\",\"args\":{\"path\":\"a.rs\"}}}]}}]}\n\n",
            11100,
        )
        val summary = tracker.finish(11200)
        // 总输出 1020（思考 950 + 工具调用 70），完整吐字窗口 6000..11100ms (5.1s) → 200 tok/s
        assertEquals(
            DecodeMetricsOutcome.exact(1020, 5100),
            computeDecodeMetrics(1020, 950, 1000, 1000, 11200, "gemini", summary),
        )
    }

    @Test
    fun geminiWithoutVisibleThoughtChunksStillExcludesReasoningTokens() {
        val tracker = StreamTimingTracker()
        // 未返回思考分片，仅正文在 8000..10000ms (2s) 流出
        for (step in 0..20) {
            tracker.feedText(
                "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"ans \"}]}}]}\n\n",
                8000 + step * 100L,
            )
        }
        val summary = tracker.finish(10100)
        // 总输出 1500（隐藏思考 1200 + 正文 300），应仅按正文 300 / 2s 计算
        assertEquals(
            DecodeMetricsOutcome.exact(300, 2000),
            computeDecodeMetrics(1500, 1200, 1000, 1000, 10100, "gemini", summary),
        )
    }

    @Test
    fun eventSplitAcrossChunksUsesCompletionTimeAsFirstContent() {
        val tracker = StreamTimingTracker()
        assertNull(tracker.feedText("data: {\"choices\":[{\"delta\":{\"content\":\"he", 1000))
        assertEquals(2500L, tracker.feedText("llo\"}}]}\n\n", 2500))
        val summary = tracker.finish(2600)
        assertEquals(2500L, summary.firstContentAt)
        assertEquals(2500L, summary.lastContentAt)
    }

    @Test
    fun supportsCrlfAndMultiLineDataFrames() {
        val tracker = StreamTimingTracker()
        assertEquals(
            3000L,
            tracker.feedText(
                "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\r\n\r\n",
                3000,
            ),
        )
        assertNull(tracker.feedText("data: [DONE]\r\n\r\n", 3100))
        // 多行 data: 按 SSE 规则以 \n 拼接后才是完整 JSON；
        // 首字已在 3000ms 记录，feed 只在首次观测到真实内容时返回时刻，故这里为 null，
        // 该事件是否被识别由下方 lastContentAt == 4000L 验证。
        assertNull(
            tracker.feedText(
                "data: {\"choices\":[{\"delta\":\ndata: {\"content\":\"ok\"}}]}\n\n",
                4000,
            ),
        )
        val summary = tracker.finish(4200)
        assertEquals(3000L, summary.firstContentAt)
        assertEquals(4000L, summary.lastContentAt)
    }

    @Test
    fun finishConsumesTailEventWithoutTrailingBlankLine() {
        val tracker = StreamTimingTracker()
        assertNull(tracker.feedText("data: {\"choices\":[{\"delta\":{\"content\":\"tail\"}}]}", 5000))
        val summary = tracker.finish(5600)
        assertTrue(summary.isStream)
        assertEquals(5600L, summary.firstContentAt)
        assertEquals(5600L, summary.lastContentAt)
    }

    @Test
    fun oversizedUnterminatedEventTruncatesTracking() {
        val tracker = StreamTimingTracker()
        val chunk = ByteArray(StreamTimingPolicy.MAX_EVENT_BYTES + 1) { 'a'.code.toByte() }
        assertNull(tracker.feed(chunk, 1000))
        val summary = tracker.finish(2000)
        assertTrue(summary.isStream)
        assertTrue(summary.truncated)
        assertNull(summary.firstContentAt)
        assertEquals(0L, summary.flowFromContentMs)
    }

    @Test
    fun idleGuardIsArmedAtStartAndTimesOutOnceAtBoundary() {
        val guard = StreamIdleGuard(idleMillis = 1000, startedAtMs = 5000)
        assertEquals(6000L, guard.deadlineAtMs)
        assertEquals(IdleGuardPoll.Pending, guard.poll(5999))
        assertEquals(IdleGuardPoll.TimedOut("流式响应空闲超时(1秒)"), guard.poll(6000))
        assertEquals(IdleGuardPoll.Finished, guard.poll(7000))
        assertTrue(guard.isFinished)
    }

    @Test
    fun idleGuardResetsOnDataAndStopsAfterFinish() {
        val guard = StreamIdleGuard(idleMillis = 1500, startedAtMs = 5000)
        assertEquals(6500L, guard.onData(5000))
        assertEquals(IdleGuardPoll.Pending, guard.poll(6499))
        assertEquals(7500L, guard.onData(6000))
        assertEquals(IdleGuardPoll.Pending, guard.poll(7499))
        assertEquals(IdleGuardPoll.TimedOut("流式响应空闲超时(1秒)"), guard.poll(7500))

        val finished = StreamIdleGuard(idleMillis = 1000, startedAtMs = 5000)
        finished.finish()
        assertEquals(IdleGuardPoll.Finished, finished.poll(99_999))
    }

    @Test
    fun keepaliveWindowFiresOnlyAfterQuietIntervalAndResetsOnFrame() {
        val window = StreamKeepaliveWindow(intervalMillis = 15_000, startedAtMs = 0)
        assertEquals(15_000L, window.dueAtMs)
        assertFalse(window.poll(14_999))
        assertTrue(window.poll(15_000))
        assertEquals(30_000L, window.dueAtMs)
        assertFalse(window.poll(29_999))
        window.onFrame(20_000)
        assertEquals(35_000L, window.dueAtMs)
        assertFalse(window.poll(34_999))
        assertTrue(window.poll(35_000))
    }

    @Test
    fun disabledKeepaliveWindowNeverFires() {
        val window = StreamKeepaliveWindow(intervalMillis = 0, startedAtMs = 1000)
        assertFalse(window.enabled)
        assertNull(window.dueAtMs)
        window.onFrame(2000)
        assertNull(window.dueAtMs)
        assertFalse(window.poll(99_999))
    }

    @Test
    fun firstByteDelayUsesSemanticFirstContent() {
        assertEquals(8000L, StreamTimingPolicy.firstByteDelayMs(1000, 9000))
        assertEquals(0L, StreamTimingPolicy.firstByteDelayMs(1000, 900))
        assertNull(StreamTimingPolicy.firstByteDelayMs(1000, null))
    }

    @Test
    fun statusWireValuesMatchUpstream() {
        assertEquals("exact", DecodeStatus.EXACT.wireValue)
        assertEquals("estimated", DecodeStatus.ESTIMATED.wireValue)
        assertEquals("non_stream", DecodeStatus.NON_STREAM.wireValue)
        assertEquals("too_short", DecodeStatus.TOO_SHORT.wireValue)
        assertEquals("upstream_burst", DecodeStatus.UPSTREAM_BURST.wireValue)
        assertEquals("hidden_reasoning", DecodeStatus.HIDDEN_REASONING.wireValue)
        assertEquals("no_data", DecodeStatus.NO_DATA.wireValue)
    }

    @Test
    fun zeroCompletionTokensIsNoData() {
        val summary = StreamTimingSummary(isStream = true, firstContentAt = 1000)
        assertEquals(
            DecodeMetricsOutcome.empty(DecodeStatus.NO_DATA),
            computeDecodeMetrics(0, 0, 1000, 1000, 2000, "chat_completions", summary),
        )
    }
}
