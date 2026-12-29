package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Upstream v3.7.6 `responses_phase.rs` + `responses_translate.rs` behavior port.
 *
 * Phase decision rules live in [ReasoningCollapse] (single source of truth); the
 * tests here pin the delegation parity plus the Rust `&Value` semantics this
 * facade adds, and fully cover the pure translate-loop state machine
 * [ResponsesPhase.ResponsesToChatPolicy].
 */
class ResponsesPhaseTest {

    // ------------------------------------------------------------------
    // incomplete_reason (responses_phase.rs:3-14)
    // ------------------------------------------------------------------

    @Test
    fun incompleteReasonLengthFamilyMapsToMaxOutputTokens() {
        // Every LENGTH_FINISH_ALIASES entry (continuation.rs:89-98) plus the
        // separately-checked "max_length" spelling (responses_phase.rs:5-8).
        val aliases = listOf(
            "length",
            "max_tokens",
            "max_output_tokens",
            "max_token",
            "token_limit",
            "model_context_window_exceeded",
            "context_window_exceeded",
            "context_length_exceeded",
            "max_length",
        )
        for (alias in aliases) {
            assertEquals(alias, "max_output_tokens", ResponsesPhase.incompleteReason(alias))
            // ASCII case-insensitive + trimmed like upstream
            assertEquals(alias, "max_output_tokens", ResponsesPhase.incompleteReason(alias.uppercase()))
            assertEquals(alias, "max_output_tokens", ResponsesPhase.incompleteReason("  $alias\n"))
        }
    }

    @Test
    fun incompleteReasonContentFilter() {
        assertEquals("content_filter", ResponsesPhase.incompleteReason("content_filter"))
        assertEquals("content_filter", ResponsesPhase.incompleteReason("CONTENT_FILTER"))
        assertEquals("content_filter", ResponsesPhase.incompleteReason(" content_filter "))
    }

    @Test
    fun incompleteReasonUnknownBlankOrNullIsNull() {
        assertNull(ResponsesPhase.incompleteReason(null))
        assertNull(ResponsesPhase.incompleteReason(""))
        assertNull(ResponsesPhase.incompleteReason("   "))
        assertNull(ResponsesPhase.incompleteReason("stop"))
        assertNull(ResponsesPhase.incompleteReason("tool_calls"))
        // e.g. ZCode activity-plan channel's `network_error` (responses.rs:1084-1088)
        assertNull(ResponsesPhase.incompleteReason("network_error"))
    }

    // ------------------------------------------------------------------
    // message_phase (responses_phase.rs:16-34)
    // ------------------------------------------------------------------

    @Test
    fun messagePhaseStopWithoutToolsIsFinalAnswer() {
        assertEquals("final_answer", ResponsesPhase.messagePhase("stop", hasToolCalls = false, completed = true))
        assertEquals("final_answer", ResponsesPhase.messagePhase(" STOP ", hasToolCalls = false, completed = true))
    }

    @Test
    fun messagePhaseStopWithToolsIsCommentary() {
        assertEquals("commentary", ResponsesPhase.messagePhase("stop", hasToolCalls = true, completed = true))
    }

    @Test
    fun messagePhaseToolCallFinishesWithToolsAreCommentary() {
        assertEquals("commentary", ResponsesPhase.messagePhase("tool_calls", hasToolCalls = true, completed = true))
        assertEquals("commentary", ResponsesPhase.messagePhase("function_call", hasToolCalls = true, completed = true))
        assertEquals("TOOL_CALLS", "commentary", ResponsesPhase.messagePhase("TOOL_CALLS", hasToolCalls = true, completed = true))
        // same finishes without tool calls produce no marker
        assertNull(ResponsesPhase.messagePhase("tool_calls", hasToolCalls = false, completed = true))
        assertNull(ResponsesPhase.messagePhase("function_call", hasToolCalls = false, completed = true))
    }

    @Test
    fun messagePhaseNotCompletedNeverMarks() {
        // Missing [DONE], upstream error frame, failed eligibility -- never fold
        // a truncated/failed turn into a final answer.
        assertNull(ResponsesPhase.messagePhase("stop", hasToolCalls = false, completed = false))
        assertNull(ResponsesPhase.messagePhase("tool_calls", hasToolCalls = true, completed = false))
    }

    @Test
    fun messagePhaseNullOrUnknownFinishIsNull() {
        assertNull(ResponsesPhase.messagePhase(null, hasToolCalls = false, completed = true))
        assertNull(ResponsesPhase.messagePhase("", hasToolCalls = false, completed = true))
        assertNull(ResponsesPhase.messagePhase("   ", hasToolCalls = true, completed = true))
        assertNull(ResponsesPhase.messagePhase("length", hasToolCalls = false, completed = true))
        assertNull(ResponsesPhase.messagePhase("network_error", hasToolCalls = true, completed = true))
    }

    // ------------------------------------------------------------------
    // response_is_successful (responses_phase.rs:36-42)
    // ------------------------------------------------------------------

    @Test
    fun successfulPlainChatObject() {
        val body = buildJsonObject {
            put("id", "chatcmpl_a")
            put("choices", JsonArray(emptyList()))
        }
        assertTrue(ResponsesPhase.responseIsSuccessful(body))
    }

    @Test
    fun truthyErrorFieldFails() {
        // JS truthiness: any object/array/non-empty string/nonzero number is truthy,
        // so even `"error": "false"` / `"error": []` fail the check.
        for (bad in listOf<JsonElement>(
            JsonPrimitive(true),
            JsonPrimitive("boom"),
            JsonPrimitive("false"),
            JsonPrimitive(1),
            JsonObject(emptyMap()),
            JsonArray(emptyList()),
        )) {
            val body = buildJsonObject { put("error", bad) }
            assertFalse(bad.toString(), ResponsesPhase.responseIsSuccessful(body))
        }
    }

    @Test
    fun falsyErrorFieldPasses() {
        for (ok in listOf<JsonElement>(
            JsonNull,
            JsonPrimitive(false),
            JsonPrimitive(0),
            JsonPrimitive(""),
        )) {
            val body = buildJsonObject { put("error", ok) }
            assertTrue(ok.toString(), ResponsesPhase.responseIsSuccessful(body))
        }
    }

    @Test
    fun truthyWbIsErrorFieldFails() {
        val body = buildJsonObject { put(ResponsesPhase.FIELD_IS_ERROR, JsonPrimitive(true)) }
        assertFalse(ResponsesPhase.responseIsSuccessful(body))
        assertEquals("_wb_is_error", ResponsesPhase.FIELD_IS_ERROR)
    }

    @Test
    fun statusCompletedOrNullPassesOtherValuesFail() {
        assertTrue(ResponsesPhase.responseIsSuccessful(buildJsonObject { put("status", "completed") }))
        assertTrue(ResponsesPhase.responseIsSuccessful(buildJsonObject { put("status", JsonNull) }))
        assertTrue(ResponsesPhase.responseIsSuccessful(buildJsonObject { }))
        // case-sensitive, no trim
        assertFalse(ResponsesPhase.responseIsSuccessful(buildJsonObject { put("status", "COMPLETED") }))
        assertFalse(ResponsesPhase.responseIsSuccessful(buildJsonObject { put("status", "in_progress") }))
        assertFalse(ResponsesPhase.responseIsSuccessful(buildJsonObject { put("status", "incomplete") }))
        // non-string status -> as_str() != Some("completed") -> fails
        assertFalse(ResponsesPhase.responseIsSuccessful(buildJsonObject { put("status", 1) }))
        assertFalse(ResponsesPhase.responseIsSuccessful(buildJsonObject { put("status", true) }))
    }

    @Test
    fun rustValueFormNonObjectCountsAsSuccessful() {
        // Value::get on a non-object yields None for both "error" and "status".
        assertTrue(ResponsesPhase.responseIsSuccessful(JsonPrimitive("scalar") as JsonElement))
        assertTrue(ResponsesPhase.responseIsSuccessful(JsonArray(emptyList())))
        assertTrue(ResponsesPhase.responseIsSuccessful(null))
    }

    // ------------------------------------------------------------------
    // apply (responses_phase.rs:44-56)
    // ------------------------------------------------------------------

    private fun messageItem(contentText: String, existingPhase: JsonElement? = null): JsonObject =
        buildJsonObject {
            put("type", "message")
            put("id", "msg_x")
            put("status", "completed")
            put("role", "assistant")
            put("content", buildJsonArray {
                add(buildJsonObject {
                    put("type", "output_text")
                    put("text", contentText)
                })
            })
            if (existingPhase != null) put("phase", existingPhase)
        }

    @Test
    fun applyAddsFinalAnswerWhenTextPresent() {
        val item = messageItem("the answer")
        val marked = ResponsesPhase.apply(item, "final_answer")
        assertEquals(JsonPrimitive("final_answer"), marked["phase"])
        assertNotSame(item, marked)
        assertEquals("input untouched", null, item["phase"])
    }

    @Test
    fun applyAddsCommentaryEvenWithoutText() {
        val marked = ResponsesPhase.apply(messageItem(""), "commentary")
        assertEquals(JsonPrimitive("commentary"), marked["phase"])
    }

    @Test
    fun applyFinalAnswerWithEmptyOrWhitespaceTextIsDropped() {
        val empty = messageItem("")
        assertSame("empty content", empty, ResponsesPhase.apply(empty, "final_answer"))
        // contentText only counts text-type blocks; Rust str::trim makes
        // whitespace-only text empty too.
        val whitespace = messageItem("  \n\t ")
        assertSame("whitespace content", whitespace, ResponsesPhase.apply(whitespace, "final_answer"))
    }

    @Test
    fun applyNullPhaseIsNoop() {
        val item = messageItem("answer")
        assertSame(item, ResponsesPhase.apply(item, null))
    }

    @Test
    fun applyExistingNonNullPhaseWins() {
        val item = messageItem("answer", JsonPrimitive("commentary"))
        assertSame(item, ResponsesPhase.apply(item, "final_answer"))
        // JSON null counts as absent and gets overwritten
        val nullPhase = messageItem("answer", JsonNull)
        assertEquals(JsonPrimitive("final_answer"), ResponsesPhase.apply(nullPhase, "final_answer")["phase"])
    }

    @Test
    fun applyNonObjectItemUnchanged() {
        val scalar: JsonElement = JsonPrimitive("not an item")
        assertSame(scalar, ResponsesPhase.apply(scalar, "final_answer"))
        val array: JsonElement = JsonArray(emptyList())
        assertSame(array, ResponsesPhase.apply(array, "commentary"))
    }

    // ------------------------------------------------------------------
    // Decisions behind the upstream responses.rs phase tests
    // (responses.rs:2574-2626) expressed against the pure helpers
    // ------------------------------------------------------------------

    @Test
    fun textOnlyTurnDecisionIsFinalAnswer() {
        // responses.rs:2576 `text_without_tool_calls_is_final_answer`
        val phase = ResponsesPhase.messagePhase(
            finish = "stop",
            hasToolCalls = false,
            completed = true,
        )
        assertEquals("final_answer", phase)
        val item = ResponsesPhase.apply(messageItem("\u7b54\u6848"), phase)
        assertEquals(JsonPrimitive("final_answer"), item["phase"])
    }

    @Test
    fun textThenToolTurnDecisionIsCommentary() {
        // responses.rs:2601 `text_before_tool_calls_is_commentary`
        val phase = ResponsesPhase.messagePhase(
            finish = "tool_calls",
            hasToolCalls = true,
            completed = true,
        )
        assertEquals("commentary", phase)
    }

    @Test
    fun failedChunkClearsPhaseEligibility() {
        // responses.rs:1491/2415: phase_eligible &= response_is_successful(chunk)
        var eligible = true
        eligible = eligible && ResponsesPhase.responseIsSuccessful(buildJsonObject { put("id", "c1") })
        assertTrue(eligible)
        eligible = eligible && ResponsesPhase.responseIsSuccessful(buildJsonObject { put("error", JsonPrimitive("upstream boom")) })
        assertFalse(eligible)
        assertNull("ineligible turn never gets a phase", ResponsesPhase.messagePhase("stop", hasToolCalls = false, completed = eligible))
    }

    // ------------------------------------------------------------------
    // ResponsesToChatPolicy (responses_translate.rs:62-91 poll_next port)
    // ------------------------------------------------------------------

    /** Scripted pure machine recording every call, mirroring ChatFromResponsesStream's surface. */
    private class FakeMachine(
        private val script: MutableMap<String, List<String>> = mutableMapOf(),
        private val finishedAfterPush: Set<String> = emptySet(),
    ) : ResponsesPhase.ResponsesMachine<String> {
        val pushes = mutableListOf<String>()
        var finishCalls = 0
        var finished = false

        override fun push(chunk: String): List<String> {
            pushes.add(chunk)
            if (chunk in finishedAfterPush) finished = true
            return script[chunk] ?: emptyList()
        }

        override fun isFinished(): Boolean = finished

        override fun finish(): List<String> {
            finishCalls++
            return script["\u0000finish"] ?: emptyList()
        }
    }

    @Test
    fun pendingFramesDrainBeforeNextSourcePull() {
        val machine = FakeMachine(script = mutableMapOf("chunk1" to listOf("frame-a", "frame-b")))
        val policy = ResponsesPhase.ResponsesToChatPolicy(machine)

        assertEquals(ResponsesPhase.TranslatePoll.PullSource, policy.poll())
        assertFalse(policy.isEnded)
        policy.onSourceBytes("chunk1")

        assertEquals(ResponsesPhase.TranslatePoll.Frame("frame-a"), policy.poll())
        assertEquals(ResponsesPhase.TranslatePoll.Frame("frame-b"), policy.poll())
        assertEquals("pending empty -> pull source again", ResponsesPhase.TranslatePoll.PullSource, policy.poll())
        assertEquals(listOf("chunk1"), machine.pushes)
        assertEquals("finish not called while streaming", 0, machine.finishCalls)
    }

    @Test
    fun cleanUpstreamEndFlushesMachineFinishFramesThenDone() {
        val machine = FakeMachine(
            script = mutableMapOf("chunk1" to listOf("frame-1"), "\u0000finish" to listOf("final-frame")),
        )
        val policy = ResponsesPhase.ResponsesToChatPolicy(machine)

        policy.poll()
        policy.onSourceBytes("chunk1")
        assertEquals(ResponsesPhase.TranslatePoll.Frame("frame-1"), policy.poll())
        assertEquals(ResponsesPhase.TranslatePoll.PullSource, policy.poll())

        policy.onSourceEnd()
        assertTrue(policy.isEnded)
        assertEquals(ResponsesPhase.TranslatePoll.Frame("final-frame"), policy.poll())
        assertEquals(ResponsesPhase.TranslatePoll.Done, policy.poll())
        assertEquals("poll after Done stays Done", ResponsesPhase.TranslatePoll.Done, policy.poll())
        assertEquals(1, machine.finishCalls)
        assertEquals(listOf("chunk1"), machine.pushes)
    }

    @Test
    fun sourceErrorSurfacesWithoutMachineFinishFlush() {
        val machine = FakeMachine(script = mutableMapOf("chunk1" to listOf("frame-1")))
        val policy = ResponsesPhase.ResponsesToChatPolicy(machine)

        policy.poll()
        policy.onSourceBytes("chunk1")
        assertEquals(ResponsesPhase.TranslatePoll.Frame("frame-1"), policy.poll())
        assertEquals(ResponsesPhase.TranslatePoll.PullSource, policy.poll())

        val error = java.lang.RuntimeException("upstream disconnected before terminal state")
        policy.onSourceError(error)
        assertTrue(policy.isEnded)
        assertEquals(ResponsesPhase.TranslatePoll.Errored(error), policy.poll())
        assertEquals(ResponsesPhase.TranslatePoll.Done, policy.poll())
        assertEquals(
            "pre-terminal disconnect must never be folded into success: no finish() flush",
            0,
            machine.finishCalls,
        )
    }

    @Test
    fun errorWithPendingFramesDeliversPendingFirst() {
        val machine = FakeMachine(script = mutableMapOf("chunk1" to listOf("frame-1", "frame-2")))
        val policy = ResponsesPhase.ResponsesToChatPolicy(machine)

        policy.poll()
        policy.onSourceBytes("chunk1")
        // Defensive path: error reported while frames are still queued (cannot
        // happen to a compliant driver, but must not lose the queued frames).
        policy.onSourceError("boom")

        assertEquals(ResponsesPhase.TranslatePoll.Frame("frame-1"), policy.poll())
        assertEquals(ResponsesPhase.TranslatePoll.Frame("frame-2"), policy.poll())
        assertEquals(ResponsesPhase.TranslatePoll.Errored("boom"), policy.poll())
        assertEquals(ResponsesPhase.TranslatePoll.Done, policy.poll())
        assertEquals(0, machine.finishCalls)
    }

    @Test
    fun machineFinishedMidStreamDrainsQueuedFramesThenDone() {
        val machine = FakeMachine(
            script = mutableMapOf("terminal" to listOf("final-answer-frame", "usage-frame")),
            finishedAfterPush = setOf("terminal"),
        )
        val policy = ResponsesPhase.ResponsesToChatPolicy(machine)

        policy.poll()
        policy.onSourceBytes("terminal")
        assertTrue("machine emitted the terminal frame", policy.isEnded)

        // Frames from the finishing push are still delivered...
        assertEquals(ResponsesPhase.TranslatePoll.Frame("final-answer-frame"), policy.poll())
        assertEquals(ResponsesPhase.TranslatePoll.Frame("usage-frame"), policy.poll())
        // ...then the stream ends without touching the source again.
        assertEquals(ResponsesPhase.TranslatePoll.Done, policy.poll())
        assertEquals(0, machine.finishCalls)
        assertEquals(listOf("terminal"), machine.pushes)
    }

    @Test
    fun sourceEventsAfterEndAreIgnored() {
        val machine = FakeMachine(script = mutableMapOf("chunk1" to listOf("frame-1"), "\u0000finish" to listOf("tail")))
        val policy = ResponsesPhase.ResponsesToChatPolicy(machine)

        policy.poll()
        policy.onSourceBytes("chunk1")
        policy.onSourceEnd()
        assertEquals(ResponsesPhase.TranslatePoll.Frame("frame-1"), policy.poll())

        // A non-compliant driver feeding more events must not resurrect the stream.
        policy.onSourceBytes("late-chunk")
        policy.onSourceError("late-error")
        policy.onSourceEnd()

        assertEquals(ResponsesPhase.TranslatePoll.Frame("tail"), policy.poll())
        assertEquals(ResponsesPhase.TranslatePoll.Done, policy.poll())
        assertEquals("late chunks never reach the machine", listOf("chunk1"), machine.pushes)
        assertEquals(1, machine.finishCalls)
    }

    @Test
    fun fullStreamHappyPathKeepsCrossChunkOrder() {
        val machine = FakeMachine(
            script = mutableMapOf(
                "c1" to listOf("f1", "f2"),
                "c2" to listOf("f3"),
                "\u0000finish" to listOf("f4"),
            ),
        )
        val policy = ResponsesPhase.ResponsesToChatPolicy(machine)

        val delivered = mutableListOf<String>()
        var error: Any? = null
        loop@ while (true) {
            when (val poll = policy.poll()) {
                is ResponsesPhase.TranslatePoll.Frame<*> -> delivered.add(poll.frame as String)
                ResponsesPhase.TranslatePoll.Done -> break@loop
                is ResponsesPhase.TranslatePoll.Errored -> {
                    error = poll.error
                    break@loop
                }
                ResponsesPhase.TranslatePoll.PullSource -> when (machine.pushes.size) {
                    0 -> policy.onSourceBytes("c1")
                    1 -> policy.onSourceBytes("c2")
                    else -> policy.onSourceEnd()
                }
            }
        }
        assertNull(error)
        assertEquals(listOf("f1", "f2", "f3", "f4"), delivered)
        assertEquals(listOf("c1", "c2"), machine.pushes)
        assertEquals(1, machine.finishCalls)
        assertTrue(policy.isEnded)
    }

    @Test
    fun machineAdapterContractMatchesUpstreamSurface() {
        // The production adapter wraps ChatFromResponsesStream
        // (responses_outbound/stream.rs: new_strict(model), push(&[u8]) -> Vec<Bytes>,
        // is_finished(), finish() -> Vec<Bytes>). This pins the interface shape.
        val machine = object : ResponsesPhase.ResponsesMachine<ByteArray> {
            override fun push(chunk: String): List<ByteArray> = listOf(chunk.toByteArray())
            override fun isFinished(): Boolean = false
            override fun finish(): List<ByteArray> = listOf("[DONE]".toByteArray())
        }
        val policy = ResponsesPhase.ResponsesToChatPolicy(machine)
        policy.poll()
        policy.onSourceBytes("data")
        // Frame is a data class; ByteArray.equals is identity-based, so compare frame contents.
        val dataFrame = policy.poll() as ResponsesPhase.TranslatePoll.Frame<*>
        assertArrayEquals("data".toByteArray(), dataFrame.frame as ByteArray)
        policy.onSourceEnd()
        val doneFrame = policy.poll() as ResponsesPhase.TranslatePoll.Frame<*>
        assertArrayEquals("[DONE]".toByteArray(), doneFrame.frame as ByteArray)
        assertEquals(ResponsesPhase.TranslatePoll.Done, policy.poll())
    }
}
