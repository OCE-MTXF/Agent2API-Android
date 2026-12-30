package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [ReasoningCoalescer] / [SseFrameRules] / [FramePolicy]
 * (upstream v3.7.8 `server/core/upstream/sse.rs`, 1141 lines).
 *
 * Every expectation is transcribed from the Rust `#[cfg(test)]` module at
 * `sse.rs:685-1141`, plus extra cases for the pieces the Rust suite leaves
 * implicit (batch ids, clock injection, chunk-boundary UTF-8, single-push
 * multi-frame ordering).
 *
 * Source encoding note: Chinese payloads are written as `\uXXXX` escapes so
 * this file stays pure ASCII (same convention as `ReasoningCollapseTest`).
 */
class SseFrameCoalescerTest {

    // ------------------------------------------------------------------
    // Helpers (mirror the Rust `frame` / `raw` / `feed` helpers)
    // ------------------------------------------------------------------

    private fun feed(coalescer: ReasoningCoalescer, text: String): String =
        coalescer.push(text).joinToString("")

    private fun raw(json: String): String = "data: $json\n\n"

    /** Upstream (WorkBuddy) shaped frame: `usage:null` + `finish_reason:null` tails. */
    private fun frame(deltaJson: String): String = raw(
        "{\"id\":\"cmb-1\",\"object\":\"chat.completion.chunk\",\"created\":1700000000," +
            "\"model\":\"deepseek-v4.1-flash\",\"choices\":[{\"index\":0,\"delta\":$deltaJson," +
            "\"finish_reason\":null}],\"usage\":null}",
    )

    private fun coalescer(strip: Boolean): ReasoningCoalescer =
        ReasoningCoalescer().withPolicy(FramePolicy(stripNewlineChunks = strip))

    /** Frameless reasoning-only chunk: no id / model / created / usage to feed metadata. */
    private fun reasoningJson(text: String): String = raw(
        "{\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"$text\"},\"finish_reason\":null}]}",
    )

    private fun obj(text: String): JsonElement = Json.parseToJsonElement(text)

    // ------------------------------------------------------------------
    // Constants + FramePolicy assembly
    // ------------------------------------------------------------------

    @Test
    fun constantsMatchUpstream() {
        assertEquals(20, SseFrameCoalescer.REASONING_COALESCE_CHARS)
        assertEquals(180L, SseFrameCoalescer.REASONING_COALESCE_MAX_WAIT_MS)
        assertEquals(8 * 1024 * 1024, SseFrameCoalescer.LINE_BYTE_LIMIT)
    }

    @Test
    fun framePolicyWithRewriteLeavesStripAndNativeToolsAtTheirDefaults() {
        val policy = FramePolicy.withRewrite(ModelRewrite("client-model"))
        assertEquals("client-model", policy.rewrite?.requested)
        assertFalse(policy.stripNewlineChunks)
        assertTrue(policy.nativeTools.isEmpty())
        // no-rewrite shortcut gives an all-default policy
        val plain = FramePolicy.withRewrite(null)
        assertNull(plain.rewrite)
        assertTrue(plain.nativeTools.isEmpty())
        assertFalse(FramePolicy().stripNewlineChunks)
    }

    /**
     * The switch can only narrow, never widen: both the capability bit and the
     * deployment switch must be true before a single byte is dropped.
     */
    @Test
    fun theStripNeedsBothTheCapabilityBitAndTheSwitch() {
        val rewrite = ModelRewrite("m")
        assertFalse(
            "switch must not start dropping frames for a provider without the capability bit",
            FramePolicy.assembled(rewrite, false, true).stripNewlineChunks,
        )
        assertFalse(
            "with the switch off even the two capable providers stay byte identical",
            FramePolicy.assembled(rewrite, true, false).stripNewlineChunks,
        )
        assertTrue(FramePolicy.assembled(rewrite, true, true).stripNewlineChunks)
        // the switch only governs the drop; model rewrite is a separate concern
        assertEquals("m", FramePolicy.assembled(rewrite, true, false).rewrite?.requested)
    }

    // ------------------------------------------------------------------
    // Newline keepalive strip
    // ------------------------------------------------------------------

    @Test
    fun aNewlineOnlyChunkPassesThroughWhenThePolicyIsOff() {
        val keepalive = frame("{\"content\":\"\\n\"}")
        val out = feed(coalescer(false), keepalive)
        assertEquals("with the policy off the frame bytes must be identical", keepalive, out)
        assertTrue(out.contains("\"content\":\"\\n\""))
    }

    @Test
    fun aNewlineOnlyChunkIsDroppedWhenThePolicyIsOn() {
        val on = coalescer(true)
        assertTrue(feed(on, frame("{\"content\":\"\\n\"}")).isEmpty())
        assertTrue(feed(on, frame("{\"content\":\"\\n\\n\\n\"}")).isEmpty())
        assertTrue(feed(on, frame("{\"content\":\"\\r\\n\"}")).isEmpty())
    }

    @Test
    fun autoclawShapeIsDroppedTooRoleIncluded() {
        // This provider puts `role:"assistant"` on every frame and has no
        // `finish_reason` key at all; counting role as payload would make the
        // strip a no-op for the whole provider.
        val dropped = raw(
            "{\"id\":\"20260927001447d076\",\"created\":1790439287," +
                "\"object\":\"chat.completion.chunk\",\"model\":\"glm-5.3-flash\"," +
                "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"\\n\"}}]}",
        )
        assertTrue(feed(coalescer(true), dropped).isEmpty())
        assertFalse(feed(coalescer(false), dropped).isEmpty())
    }

    @Test
    fun aDroppedKeepaliveDoesNotFlushTheReasoningAccumulator() {
        val reasoning = frame("{\"reasoning_content\":\"abc\"}")
        val keepalive = frame("{\"content\":\"\\n\"}")
        val on = coalescer(true)
        val out = StringBuilder()
        out.append(feed(on, reasoning))
        out.append(feed(on, keepalive))
        assertTrue("pure noise must neither be sent nor close a half batch: $out", out.isEmpty())
        // Control: with the strip off this is an ordinary non-reasoning event,
        // so it does flush -- proving the drop really changed this path.
        val off = coalescer(false)
        val offOut = StringBuilder()
        offOut.append(feed(off, reasoning))
        offOut.append(feed(off, keepalive))
        assertTrue("with the strip off the reasoning frame is flushed first: $offOut", offOut.contains("reasoning_content"))
    }

    @Test
    fun terminalUsageAndErrorFramesAreNeverDropped() {
        val cases = listOf(
            // terminal frame: losing it means the client never sees the stop reason
            raw("{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\\n\"},\"finish_reason\":\"stop\"}]}"),
            // usage frame: losing it loses a statistics row
            raw("{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\\n\"}}],\"usage\":{\"total_tokens\":3}}"),
            // in-stream error frame
            raw("{\"error\":{\"message\":\"\\n\"},\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\\n\"}}]}"),
        )
        for (text in cases) {
            val out = feed(coalescer(true), text)
            assertFalse("such a frame must never be treated as keepalive noise: $text", out.isEmpty())
            assertEquals("kept frames pass through unchanged: $text", text, out)
        }
    }

    @Test
    fun textBearingFramesAreUntouchedByTheStrip() {
        val on = coalescer(true)
        for (delta in listOf("{\"content\":\" real\"}", "{\"content\":\".\\n\\n\"}", "{\"content\":\"\\n \\n\"}", "{\"content\":\"\u7AEF\"}")) {
            val text = frame(delta)
            assertEquals("text-bearing frames pass through byte for byte: $delta", text, feed(on, text))
        }
    }

    /**
     * Production capture (NAS `request_raw`, WorkBuddy `deepseek-v4.1-flash`):
     * seven consecutive frames with keepalive newlines interleaved. The last one
     * is `":\n"` -- real text plus a newline -- dropping it would swallow the colon.
     */
    private val captured = listOf(
        "data: {\"id\":\"cmb-22097200b9bf11f1a8cfb69a5c373198\",\"model\":\"deepseek-v4.1-flash\",\"object\":\"chat.completion.chunk\",\"created\":1790436599,\"choices\":[{\"index\":0,\"delta\":{\"content\":\"A\",\"reasoning_content\":\"\",\"function_call\":null,\"refusal\":\"\",\"tool_calls\":[],\"extra_fields\":null},\"logprobs\":null,\"finish_reason\":\"\"}],\"usage\":null}",
        "data: {\"id\":\"cmb-22097200b9bf11f1a8cfb69a5c373198\",\"model\":\"deepseek-v4.1-flash\",\"object\":\"chat.completion.chunk\",\"created\":1790436599,\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\\n\",\"reasoning_content\":\"\",\"function_call\":null,\"refusal\":\"\",\"tool_calls\":[],\"extra_fields\":null},\"logprobs\":null,\"finish_reason\":\"\"}],\"usage\":null}",
        "data: {\"id\":\"cmb-22097200b9bf11f1a8cfb69a5c373198\",\"model\":\"deepseek-v4.1-flash\",\"object\":\"chat.completion.chunk\",\"created\":1790436599,\"choices\":[{\"index\":0,\"delta\":{\"content\":\" real\",\"reasoning_content\":\"\",\"function_call\":null,\"refusal\":\"\",\"tool_calls\":[],\"extra_fields\":null},\"logprobs\":null,\"finish_reason\":\"\"}],\"usage\":null}",
        "data: {\"id\":\"cmb-22097200b9bf11f1a8cfb69a5c373198\",\"model\":\"deepseek-v4.1-flash\",\"object\":\"chat.completion.chunk\",\"created\":1790436599,\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\\n\",\"reasoning_content\":\"\",\"function_call\":null,\"refusal\":\"\",\"tool_calls\":[],\"extra_fields\":null},\"logprobs\":null,\"finish_reason\":\"\"}],\"usage\":null}",
        "data: {\"id\":\"cmb-22097200b9bf11f1a8cfb69a5c373198\",\"model\":\"deepseek-v4.1-flash\",\"object\":\"chat.completion.chunk\",\"created\":1790436599,\"choices\":[{\"index\":0,\"delta\":{\"content\":\" finding\",\"reasoning_content\":\"\",\"function_call\":null,\"refusal\":\"\",\"tool_calls\":[],\"extra_fields\":null},\"logprobs\":null,\"finish_reason\":\"\"}],\"usage\":null}",
        "data: {\"id\":\"cmb-22097200b9bf11f1a8cfb69a5c373198\",\"model\":\"deepseek-v4.1-flash\",\"object\":\"chat.completion.chunk\",\"created\":1790436599,\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\\n\",\"reasoning_content\":\"\",\"function_call\":null,\"refusal\":\"\",\"tool_calls\":[],\"extra_fields\":null},\"logprobs\":null,\"finish_reason\":\"\"}],\"usage\":null}",
        "data: {\"id\":\"cmb-22097200b9bf11f1a8cfb69a5c373198\",\"model\":\"deepseek-v4.1-flash\",\"object\":\"chat.completion.chunk\",\"created\":1790436599,\"choices\":[{\"index\":0,\"delta\":{\"content\":\":\\n\",\"reasoning_content\":\"\",\"function_call\":null,\"refusal\":\"\",\"tool_calls\":[],\"extra_fields\":null},\"logprobs\":null,\"finish_reason\":\"\"}],\"usage\":null}",
    )

    /** Rust `normalized_captured`: fix `finish_reason:""` and drop empty delta noise. */
    private fun normalizedCaptured(line: String): String {
        val value = Json.parseToJsonElement(line.removePrefix("data: ")) as JsonObject
        val choices = (value["choices"] as JsonArray).map { choice ->
            val map = LinkedHashMap(choice as JsonObject)
            val finish = map["finish_reason"]
            if (finish is JsonPrimitive && finish.isString && finish.content.isEmpty()) {
                map["finish_reason"] = JsonNull
            }
            val delta = map["delta"] as? JsonObject
            if (delta != null) {
                map["delta"] = JsonObject(
                    LinkedHashMap(delta.filterNot { (key, item) -> SseFrameRules.isEmptyDeltaNoise(key, item) }),
                )
            }
            JsonObject(map)
        }
        val out = LinkedHashMap(value)
        out["choices"] = JsonArray(choices)
        return "data: ${Json.encodeToString(JsonElement.serializer(), JsonObject(out))}\n\n"
    }

    /** Concatenate every `choices[0].delta.content` string, in frame order. */
    private fun contentOf(text: String): String {
        val builder = StringBuilder()
        for (line in text.split("\n")) {
            if (!line.startsWith("data: ")) continue
            val chunk = runCatching { Json.parseToJsonElement(line.removePrefix("data: ")) }.getOrNull() as? JsonObject ?: continue
            val choice = (chunk["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: continue
            val delta = choice["delta"] as? JsonObject ?: continue
            val content = delta["content"] as? JsonPrimitive ?: continue
            if (content.isString) builder.append(content.content)
        }
        return builder.toString()
    }

    @Test
    fun aReplayedProductionStreamKeepsOnlyTheTextBearingFrames() {
        val stream = captured.joinToString("") { "$it\n\n" }
        val normalizedAll = captured.joinToString("") { normalizedCaptured(it) }
        val textBearing = listOf(0, 2, 4, 6).joinToString("") { normalizedCaptured(captured[it]) }

        val on = coalescer(true)
        val dropped = feed(on, stream)
        assertEquals("with the strip on only the four text-bearing frames survive", textBearing, dropped)

        val off = coalescer(false)
        assertEquals("with the strip off all seven survive (only the illegal finish_reason is fixed)", normalizedAll, feed(off, stream))

        assertEquals("A real finding:\n", contentOf(dropped))
        assertEquals("A\n real\n finding\n:\n", contentOf(stream))
    }

    /**
     * End-to-end proof of "zero effect by default": capability bit on, switch
     * off. This walks the real state machine, so moving the drop somewhere else
     * (e.g. before the reasoning accumulator) breaks it even if the pure
     * predicate tests stay green.
     */
    @Test
    fun aCapableProviderWithTheSwitchOffStillStreamsByteIdenticalFrames() {
        val stream = captured.joinToString("") { "$it\n\n" }
        val expected = captured.joinToString("") { normalizedCaptured(it) }
        val declaredButSwitchedOff = FramePolicy.assembled(null, true, false).stripNewlineChunks
        val coalescer = ReasoningCoalescer().withPolicy(FramePolicy(stripNewlineChunks = declaredButSwitchedOff))
        assertEquals(expected, coalescer.push(stream).joinToString(""))
    }

    @Test
    fun emptyFinishReasonIsNormalizedToNullWhileValidFramesStayByteIdentical() {
        val coalescer = ReasoningCoalescer()

        val bad = "data: {\"id\":\"cmb-1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0," +
            "\"delta\":{\"content\":\"hi\"},\"finish_reason\":\"\"}]}"
        val out = feed(coalescer, "$bad\n\n")
        assertTrue("an empty finish_reason must become null: $out", out.contains("\"finish_reason\":null"))
        assertFalse("no empty-string finish_reason may survive: $out", out.contains("\"finish_reason\":\"\""))

        val goodNull = frame("{\"content\":\"ok\"}")
        assertEquals(goodNull, feed(coalescer, goodNull))
        val goodStop = raw("{\"id\":\"cmb-1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}")
        assertEquals(goodStop, feed(coalescer, goodStop))
    }

    // ------------------------------------------------------------------
    // Terminal signals / reasoning absorption
    // ------------------------------------------------------------------

    /**
     * OfficeAce terminal frame (verbatim, NAS `debug_traffic`): `delta` carries
     * both `content:""` and `reasoning_content:""`, and the stop reason plus
     * usage hang off this single frame.
     */
    private fun officeaceTerminalFrame(): String = raw(
        "{\"id\":\"as-92kpqm9s7j\",\"object\":\"chat.completion.chunk\",\"created\":1791906909," +
            "\"model\":\"deepseek-v4.1-flash\",\"choices\":[{\"index\":0," +
            "\"delta\":{\"content\":\"\",\"role\":\"assistant\",\"reasoning_content\":\"\"}," +
            "\"finish_reason\":\"tool_calls\",\"flag\":0}]," +
            "\"usage\":{\"prompt_tokens\":293,\"completion_tokens\":48,\"total_tokens\":341," +
            "\"completion_tokens_details\":{\"reasoning_tokens\":11}},\"service_tier\":\"default\"}",
    )

    @Test
    fun aTerminalFrameWithAnEmptyReasoningDeltaStillReachesTheClient() {
        val terminal = officeaceTerminalFrame()
        val coalescer = ReasoningCoalescer()
        val out = StringBuilder()
        out.append(feed(coalescer, terminal))
        out.append(feed(coalescer, "data: [DONE]\n\n"))
        assertTrue("the terminal frame must not be absorbed: $out", out.contains("\"finish_reason\":\"tool_calls\""))
        assertTrue("usage rides on the same frame: $out", out.contains("\"usage\":{"))
        assertTrue(out.contains("data: [DONE]"))
        assertTrue("kept byte for byte, not re-synthesised: $out", out.contains(terminal.trimEnd()))
    }

    @Test
    fun aPureReasoningDeltaIsStillAbsorbed() {
        val coalescer = ReasoningCoalescer()
        assertTrue(
            "a reasoning frame without terminal info is still held back",
            feed(coalescer, frame("{\"reasoning_content\":\"\u8FB9\u60F3\"}")).isEmpty(),
        )
    }

    @Test
    fun theTerminalSignalPredicateAnswersEachClauseOnItsOwn() {
        // finish_reason clause, alone (no usage)
        assertTrue(SseFrameRules.carriesTerminalSignal(obj("{\"choices\":[{\"delta\":{\"content\":\"\"},\"finish_reason\":\"stop\"}]}")))
        // falsy shapes never count: null / empty string (truthiness, not key presence)
        assertFalse(SseFrameRules.carriesTerminalSignal(obj("{\"choices\":[{\"delta\":{\"content\":\"\"},\"finish_reason\":null}]}")))
        assertFalse(SseFrameRules.carriesTerminalSignal(obj("{\"choices\":[{\"delta\":{\"content\":\"\"},\"finish_reason\":\"\"}]}")))
        // usage clause: non-null hits, null and missing do not
        assertTrue(SseFrameRules.carriesTerminalSignal(obj("{\"usage\":{\"prompt_tokens\":1}}")))
        assertFalse(SseFrameRules.carriesTerminalSignal(obj("{\"usage\":null}")))
        assertFalse(SseFrameRules.carriesTerminalSignal(obj("{}")))
        // error clause
        assertTrue(SseFrameRules.carriesTerminalSignal(obj("{\"error\":{\"message\":\"boom\"}}")))
        // non-object payloads must not be mistaken for a hit
        assertFalse(SseFrameRules.carriesTerminalSignal(obj("[1,2]")))
        assertFalse(SseFrameRules.carriesTerminalSignal(obj("\"data\"")))
        assertFalse(SseFrameRules.carriesTerminalSignal(null))
    }

    @Test
    fun anErrorFrameWithAnEmptyReasoningDeltaIsNotAbsorbed() {
        val coalescer = ReasoningCoalescer()
        val errorFrame = raw(
            "{\"error\":{\"message\":\"upstream exploded\",\"type\":\"server_error\"}," +
                "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\",\"reasoning_content\":\"\"}," +
                "\"finish_reason\":null}]}",
        )
        assertTrue(feed(coalescer, errorFrame).contains("upstream exploded"))
    }

    @Test
    fun theAccumulatedReasoningIsFlushedBeforeTheTerminalFrame() {
        val terminal = officeaceTerminalFrame()
        val coalescer = ReasoningCoalescer()
        val out = StringBuilder()
        out.append(feed(coalescer, frame("{\"reasoning_content\":\"\u5148\u60F3\u4E00\u53E5\"}")))
        assertTrue("below the threshold nothing is sent yet", out.isEmpty())
        out.append(feed(coalescer, terminal))
        val reasoningAt = out.indexOf("\u5148\u60F3\u4E00\u53E5")
        val terminalAt = out.indexOf("\"finish_reason\":\"tool_calls\"")
        assertTrue("the held reasoning must be flushed", reasoningAt >= 0)
        assertTrue("the terminal frame must be sent", terminalAt >= 0)
        assertTrue("order: reasoning first, terminal frame second: $out", reasoningAt < terminalAt)
        assertEquals("acc is empty, so [DONE] adds no empty reasoning frame", "data: [DONE]", feed(coalescer, "data: [DONE]\n\n").trim())
    }

    /** The keepalive predicate must require *every* signal to be empty. */
    @Test
    fun thePredicateRequiresEverySignalToBeEmpty() {
        assertTrue(SseFrameRules.isNewlineKeepalive(obj("{\"choices\":[{\"delta\":{\"content\":\"\\n\"}}]}")))
        assertFalse(SseFrameRules.isNewlineKeepalive(obj("{\"choices\":[{\"delta\":{\"content\":\"\\n \"}}]}")))
        assertFalse(SseFrameRules.isNewlineKeepalive(obj("{\"choices\":[{\"delta\":{\"content\":\"\"}}]}")))
        assertFalse(SseFrameRules.isNewlineKeepalive(obj("{\"choices\":[{\"delta\":{\"content\":7}}]}")))
        assertFalse(SseFrameRules.isNewlineKeepalive(obj("{\"choices\":[{\"delta\":{}}]}")))
        assertFalse(SseFrameRules.isNewlineKeepalive(obj("{\"choices\":[]}")))
        assertFalse(
            SseFrameRules.isNewlineKeepalive(
                obj("{\"choices\":[{\"delta\":{\"content\":\"\\n\"},\"finish_reason\":\"length\"}]}"),
            ),
        )
        assertFalse(
            SseFrameRules.isNewlineKeepalive(
                obj("{\"choices\":[{\"delta\":{\"content\":\"\\n\",\"reasoning_content\":\"x\"}}]}"),
            ),
        )
        assertFalse(
            SseFrameRules.isNewlineKeepalive(
                obj("{\"choices\":[{\"delta\":{\"content\":\"\\n\",\"tool_calls\":[{\"index\":0}]}}]}"),
            ),
        )
        assertFalse(
            SseFrameRules.isNewlineKeepalive(
                obj("{\"choices\":[{\"delta\":{\"content\":\"\\n\",\"function_call\":{\"name\":\"x\"}}}]}"),
            ),
        )
        assertFalse(SseFrameRules.isNewlineKeepalive(null))
        assertFalse(SseFrameRules.isNewlineKeepalive(obj("\"\"")))
        // WorkBuddy's empty-object function_call is not a real call
        assertTrue(
            SseFrameRules.isNewlineKeepalive(
                obj("{\"choices\":[{\"delta\":{\"content\":\"\\n\",\"function_call\":{\"name\":\"\",\"arguments\":\"\"}}}]}"),
            ),
        )
    }

    // ------------------------------------------------------------------
    // Line buffer limits
    // ------------------------------------------------------------------

    @Test
    fun coalescerPassesAHalfLineAtExactlyTheLineBufferLimit() {
        val coalescer = ReasoningCoalescer().withLineByteLimitForTest(8)
        val head = frame("{\"content\":\"\u7532\"}")
        assertEquals("the frame before the half line passes through", head, feed(coalescer, head))
        val half = "aaaaaaaa".toByteArray(Charsets.UTF_8)
        assertTrue(coalescer.push(half.copyOfRange(0, 4)).isEmpty())
        assertTrue("a half line without a newline produces no frame", coalescer.push(half.copyOfRange(4, 8)).isEmpty())
        assertFalse(coalescer.overflowed)
        val tail = frame("{\"content\":\"\u4E59\"}")
        val out = coalescer.push("\n\n$tail")
        assertEquals("aaaaaaaa\n\n", out.first())
        assertTrue("a half line exactly at the limit still emits, and the next frame follows", out.last() == tail)
    }

    @Test
    fun coalescerDropsAnOversizedHalfLineAtTheLineBufferLimit() {
        val coalescer = ReasoningCoalescer().withLineByteLimitForTest(8)
        val oversized = "a".repeat(9).toByteArray(Charsets.UTF_8)
        assertTrue(coalescer.push(oversized).isEmpty())
        assertTrue(coalescer.overflowed)
        assertTrue(
            "after the limit the newline and every later frame are void",
            coalescer.push("data: [DONE]\n\n").isEmpty(),
        )
        assertTrue(coalescer.push("data: {\"late\":1}\n\n").isEmpty())
    }

    // ------------------------------------------------------------------
    // v3.7.8: done_seen + post-[DONE] comment heartbeats
    // ------------------------------------------------------------------

    @Test
    fun coalescerTracksDoneSeenAndIgnoresPostDoneCommentKeepalives() {
        val coalescer = ReasoningCoalescer()
        assertFalse(coalescer.doneSeen)

        val pre = feed(coalescer, ": pre-keepalive\n\n")
        assertEquals(": pre-keepalive\n\n", pre)
        assertFalse(coalescer.doneSeen)

        assertEquals("data: [DONE]\n\n", feed(coalescer, "data: [DONE]\n\n"))
        assertTrue(coalescer.doneSeen)

        val post = feed(coalescer, ": keepalive\n\n: ping\r\n\r\n")
        assertTrue("post-[DONE] comment heartbeats must not be forwarded: $post", post.isEmpty())
    }

    @Test
    fun onlyCommentsAreSuppressedAfterDoneNeverRealFrames() {
        val coalescer = ReasoningCoalescer()
        feed(coalescer, "data: [DONE]\n\n")
        val late = feed(coalescer, "data: {\"late\":1}\n\n")
        assertTrue("only comment lines are suppressed after [DONE]: $late", late.contains("\"late\":1"))
        assertTrue(feed(coalescer, "event: ping\n\n").contains("event: ping"))
        assertEquals("data: [DONE]\n\n", feed(coalescer, "data: [DONE]\n\n"))
    }

    @Test
    fun aCommentBeforeDoneIsStillForwardedAsAPlainFrame() {
        val coalescer = ReasoningCoalescer()
        assertEquals(": keepalive\n\n", feed(coalescer, ": keepalive\n\n"))
        assertFalse(coalescer.doneSeen)
    }

    // ------------------------------------------------------------------
    // Reasoning batching / batch ids / flush
    // ------------------------------------------------------------------

    @Test
    fun reasoningBatchesUntilTheCharacterThresholdThenEmitsOneFrame() {
        val coalescer = ReasoningCoalescer()
        val nineteen = "0123456789012345678"
        assertEquals(19, nineteen.length)
        assertTrue(feed(coalescer, frame("{\"reasoning_content\":\"$nineteen\"}")).isEmpty())
        assertNotNull(coalescer.pendingReasoningBatch())

        val out = feed(coalescer, frame("{\"reasoning_content\":\"9\"}"))
        assertTrue(
            "the 20th character triggers the frame: $out",
            out.contains("\"reasoning_content\":\"${nineteen}9\""),
        )
        assertNull("the accumulator is empty again", coalescer.pendingReasoningBatch())
    }

    @Test
    fun reasoningBatchIdOnlyAdvancesWhenTheAccumulatorRestarts() {
        val coalescer = ReasoningCoalescer()
        feed(coalescer, frame("{\"reasoning_content\":\"ab\"}"))
        val first = coalescer.pendingReasoningBatch()
        assertNotNull(first)
        feed(coalescer, frame("{\"reasoning_content\":\"cd\"}"))
        assertEquals("appending to the same batch keeps the id", first, coalescer.pendingReasoningBatch())

        assertNotNull(coalescer.flushReasoning())
        assertNull(coalescer.pendingReasoningBatch())
        feed(coalescer, frame("{\"reasoning_content\":\"ef\"}"))
        assertEquals("a new batch gets a new id", first!! + 1L, coalescer.pendingReasoningBatch())
    }

    @Test
    fun flushReasoningEmitsAndClearsAndReturnsNullWhenEmpty() {
        val coalescer = ReasoningCoalescer()
        assertNull(coalescer.flushReasoning())
        feed(coalescer, frame("{\"reasoning_content\":\"xyz\"}"))
        val flushed = coalescer.flushReasoning()
        assertNotNull(flushed)
        assertTrue(flushed!!.startsWith("data: ") && flushed.endsWith("\n\n"))
        assertTrue(flushed.contains("\"reasoning_content\":\"xyz\""))
        assertNull("a second flush has nothing to emit", coalescer.flushReasoning())
    }

    @Test
    fun finishFlushesRemainingReasoningAndIgnoresADanglingHalfLine() {
        val coalescer = ReasoningCoalescer()
        feed(coalescer, frame("{\"reasoning_content\":\"abc\"}"))
        coalescer.push("data: {\"partial\"")
        val out = coalescer.finish()
        assertEquals("only the reasoning flush is emitted, the half line is dropped", 1, out.size)
        assertTrue(out[0].contains("\"reasoning_content\":\"abc\""))
        assertTrue("a finished stream has nothing left to flush", coalescer.finish().isEmpty())
    }

    // ------------------------------------------------------------------
    // Wire helpers / parser edge cases
    // ------------------------------------------------------------------

    @Test
    fun plainFrameAndSseFrameKeepTheirUpstreamByteShape() {
        assertEquals(": heartbeat\n\n", SseFrameCoalescer.plainFrame(": heartbeat"))
        assertEquals("data: {}\n\n", SseFrameCoalescer.sseFrame(obj("{}")))
        assertEquals("data: {\"a\":1}\n\n", SseFrameCoalescer.sseFrame(obj("{\"a\":1}")))
        // null members survive sseFrame (unlike GatewayJson, which drops them)
        assertEquals("data: {\"a\":null}\n\n", SseFrameCoalescer.sseFrame(obj("{\"a\":null}")))
    }

    @Test
    fun aMultiByteCharacterSplitAcrossChunksIsNotCorrupted() {
        val text = frame("{\"content\":\"\u4E2D\u6587\"}")
        val bytes = text.toByteArray(Charsets.UTF_8)
        val needle = "\u4E2D".toByteArray(Charsets.UTF_8)
        var at = -1
        for (i in 0..bytes.size - needle.size) {
            if ((needle.indices).all { bytes[i + it] == needle[it] }) {
                at = i
                break
            }
        }
        assertTrue("the Chinese payload must be present as raw UTF-8", at > 0)
        val cut = at + 1 // inside the 3-byte character
        val coalescer = ReasoningCoalescer()
        assertTrue(coalescer.push(bytes.copyOfRange(0, cut)).isEmpty())
        val out = coalescer.push(bytes.copyOfRange(cut, bytes.size)).joinToString("")
        assertEquals("byte buffering keeps the character intact", text, out)
    }

    @Test
    fun doneIsRecognizedWithAndWithoutASpaceAndAcrossCrlf() {
        val a = ReasoningCoalescer()
        assertEquals("data: [DONE]\n\n", feed(a, "data:[DONE]\n\n"))
        assertTrue(a.doneSeen)
        val b = ReasoningCoalescer()
        assertEquals("data: [DONE]\n\n", feed(b, "data: [DONE]\r\n\r\n"))
        assertTrue(b.doneSeen)
    }

    @Test
    fun aNonJsonDataLineIsPassedThroughVerbatim() {
        val coalescer = ReasoningCoalescer()
        val broken = "data: {not json}\n\n"
        assertEquals(broken, feed(coalescer, broken))
        // a broken line must not poison the stream: the next frame still parses
        val good = frame("{\"content\":\"ok\"}")
        assertEquals(good, feed(coalescer, good))
    }

    @Test
    fun onePushWithManyFramesYieldsThemAllInOrder() {
        val coalescer = ReasoningCoalescer()
        val first = frame("{\"content\":\"a\"}")
        val second = frame("{\"content\":\"b\"}")
        val out = coalescer.push("$first$second")
        assertEquals(listOf(first, second), out)
    }

    @Test
    fun emptyLinesAndBlankLinesAreSkipped() {
        val coalescer = ReasoningCoalescer()
        assertTrue(feed(coalescer, "\n\n   \n\n").isEmpty())
        assertEquals("data: [DONE]\n\n", feed(coalescer, "data: [DONE]\n\n"))
    }

    // ------------------------------------------------------------------
    // Metadata / coalesced frame synthesis
    // ------------------------------------------------------------------

    @Test
    fun coalescedFrameUsesTheLatestTruthyMetadata() {
        val coalescer = ReasoningCoalescer()
        feed(coalescer, raw("{\"id\":\"cmb-1\",\"model\":\"m1\",\"created\":1700000000}"))
        feed(coalescer, raw("{\"id\":\"\",\"model\":\"m2\",\"created\":0}"))
        val out = feed(coalescer, reasoningJson("01234567890123456789"))
        assertTrue("latest truthy id is reused: $out", out.contains("\"id\":\"cmb-1\""))
        assertTrue("latest truthy model wins: $out", out.contains("\"model\":\"m2\""))
        assertTrue("latest truthy created wins: $out", out.contains("\"created\":1700000000"))
        assertTrue("the synthesized frame keeps the Node member order: $out", out.startsWith("data: {\"id\":\"cmb-1\",\"object\":\"chat.completion.chunk\",\"created\":1700000000,"))
        assertTrue("the coalesced frame always ends with a null finish_reason: $out", out.trimEnd().endsWith("\"finish_reason\":null}]}"))
    }

    @Test
    fun coalescedFrameFallsBackToTheNodeFormulasWithoutMetadata() {
        val coalescer = ReasoningCoalescer(nowMs = { 1234L })
        val out = feed(coalescer, reasoningJson("01234567890123456789"))
        assertTrue("id fallback is wb-coalesce-<ms>: $out", out.contains("\"id\":\"wb-coalesce-1234\""))
        assertTrue("created fallback is the current second: $out", out.contains("\"created\":1,"))
        assertTrue("model falls back to the empty string: $out", out.contains("\"model\":\"\","))
    }

    @Test
    fun modelRewriteAppliesOnlyWhenTheValueDiffersAndTheKeyIsPresent() {
        val coalescer = ReasoningCoalescer().withPolicy(FramePolicy(rewrite = ModelRewrite("client-model")))
        val differing = raw("{\"id\":\"cmb-1\",\"model\":\"upstream-name\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"x\"}}]}")
        val rewritten = feed(coalescer, differing)
        assertTrue("the upstream model name is replaced: $rewritten", rewritten.contains("\"model\":\"client-model\""))
        assertFalse(rewritten.contains("upstream-name"))

        // no model key at all -> not added
        val noModel = raw("{\"id\":\"cmb-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"x\"}}]}")
        assertEquals("a missing model key is never invented", noModel, feed(coalescer, noModel))

        // already the requested name -> byte identical
        val same = raw("{\"id\":\"cmb-1\",\"model\":\"client-model\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"x\"}}]}")
        assertEquals("an equal model name is left untouched", same, feed(coalescer, same))
    }

    @Test
    fun theCoalescedFrameUsesTheRequestedModelWhenRewriteIsConfigured() {
        val coalescer = ReasoningCoalescer().withPolicy(FramePolicy(rewrite = ModelRewrite("client-model")))
        feed(coalescer, raw("{\"id\":\"cmb-1\",\"model\":\"upstream-name\",\"created\":1700000000}"))
        val out = feed(coalescer, frame("{\"reasoning_content\":\"01234567890123456789\"}"))
        assertTrue(out.contains("\"model\":\"client-model\""))
        assertFalse(out.contains("upstream-name"))
    }

    @Test
    fun deltaNoiseFieldsAreRemovedWhileRealValuesSurvive() {
        val coalescer = ReasoningCoalescer()
        val noisy = raw(
            "{\"id\":\"cmb-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"x\",\"function_call\":null," +
                "\"tool_calls\":[],\"refusal\":\"\",\"extra_fields\":null},\"finish_reason\":null}],\"usage\":null}",
        )
        val out = feed(coalescer, noisy)
        assertFalse("null function_call is noise: $out", out.contains("function_call"))
        assertFalse("an empty tool_calls array is noise: $out", out.contains("tool_calls"))
        assertFalse("an empty refusal string is noise: $out", out.contains("refusal"))
        assertFalse("null extra_fields is noise: $out", out.contains("extra_fields"))
        assertTrue("the real content survives: $out", out.contains("\"content\":\"x\""))

        // a real function_call / tool_calls is payload, not noise
        val realCall = raw(
            "{\"id\":\"cmb-1\",\"choices\":[{\"index\":0,\"delta\":{\"function_call\":{\"name\":\"f\",\"arguments\":\"{}\"}}," +
                "\"finish_reason\":null}]}",
        )
        assertEquals(realCall, feed(ReasoningCoalescer(), realCall))
        val realTools = raw(
            "{\"id\":\"cmb-1\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"t\"}]}," +
                "\"finish_reason\":null}]}",
        )
        assertEquals(realTools, feed(ReasoningCoalescer(), realTools))
    }

    @Test
    fun theUsageObserverSeesUsageWithoutChangingAnyByte() {
        val seen = ArrayList<JsonElement>()
        val coalescer = ReasoningCoalescer(usageObserver = { seen.add(it) })
        val withUsage = raw("{\"id\":\"cmb-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"x\"}}],\"usage\":{\"total_tokens\":3}}")
        assertEquals("observing usage must not alter the frame", withUsage, feed(coalescer, withUsage))
        assertEquals(1, seen.size)
        assertTrue(seen[0] is JsonObject)

        // usage:null is reported too (upstream reports the member, whatever it is)
        val nullUsage = frame("{\"content\":\"\\n\"}")
        assertEquals(nullUsage, feed(coalescer, nullUsage))
        assertEquals(2, seen.size)
        assertEquals(JsonNull, seen[1])
    }

    @Test
    fun aStreamWithoutTheObserverProducesTheSameBytesAsOneWithIt() {
        val payload = frame("{\"content\":\"x\"}") + ": ping\n\n" + frame("{\"reasoning_content\":\"abc\"}")
        val silent = ReasoningCoalescer().push(payload)
        val observed = ReasoningCoalescer(usageObserver = { }).push(payload)
        assertEquals(silent, observed)
    }
}
