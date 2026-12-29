package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [ReasoningCollapse] (upstream v3.7.6 `api/reasoning_collapse.rs` +
 * `core/protocol/responses_phase.rs`). Expectations are transcribed from the
 * Rust tests in `core/protocol/responses.rs:2524-2655` plus direct assertions
 * on every helper's edge cases.
 *
 * Source encoding note: upstream Chinese 400 messages are checked through
 * `\uXXXX` escapes so this file stays pure ASCII.
 */
class ReasoningCollapseTest {

    // ------------------------------------------------------------------
    // Constants / switch state (api/reasoning_collapse.rs)
    // ------------------------------------------------------------------

    @Test
    fun constantsMatchUpstream() {
        assertEquals("thirdPartyReasoningCollapse", ReasoningCollapse.KEY_THIRD_PARTY_REASONING_COLLAPSE)
        assertEquals("commentary", ReasoningCollapse.PHASE_COMMENTARY)
        assertEquals("final_answer", ReasoningCollapse.PHASE_FINAL_ANSWER)
        assertEquals("max_output_tokens", ReasoningCollapse.INCOMPLETE_MAX_OUTPUT_TOKENS)
        assertEquals("content_filter", ReasoningCollapse.INCOMPLETE_CONTENT_FILTER)
        assertEquals("_wb_is_error", ReasoningCollapse.FIELD_IS_ERROR)
        assertEquals(
            listOf(
                "length",
                "max_tokens",
                "max_output_tokens",
                "max_token",
                "token_limit",
                "model_context_window_exceeded",
                "context_window_exceeded",
                "context_length_exceeded",
            ),
            ReasoningCollapse.LENGTH_FINISH_ALIASES,
        )
        assertEquals(
            "\u8BF7\u6C42\u4F53\u5FC5\u987B\u662F JSON \u5BF9\u8C61",
            ReasoningCollapse.ERROR_BODY_NOT_OBJECT,
        )
        assertEquals(
            "\u7F3A\u5C11 thirdPartyReasoningCollapse",
            ReasoningCollapse.ERROR_MISSING_KEY,
        )
        assertEquals(
            "thirdPartyReasoningCollapse \u5FC5\u987B\u662F true \u6216 false",
            ReasoningCollapse.ERROR_NOT_BOOLEAN,
        )
    }

    @Test
    fun switchStateJsonHasSingleBooleanField() {
        assertEquals(
            obj("""{"thirdPartyReasoningCollapse": true}"""),
            ReasoningCollapse.switchStateJson(true),
        )
        assertEquals(
            obj("""{"thirdPartyReasoningCollapse": false}"""),
            ReasoningCollapse.switchStateJson(false),
        )
    }

    @Test
    fun parseSwitchUpdateAcceptsOnlyLiteralBoolean() {
        val on = ReasoningCollapse.parseSwitchUpdate(obj("""{"thirdPartyReasoningCollapse": true}"""))
        val acceptedOn = on as ReasoningCollapse.SwitchUpdate.Accepted
        assertTrue(acceptedOn.enabled)

        val off = ReasoningCollapse.parseSwitchUpdate(obj("""{"thirdPartyReasoningCollapse": false}"""))
        val acceptedOff = off as ReasoningCollapse.SwitchUpdate.Accepted
        assertFalse(acceptedOff.enabled)

        assertEquals(
            ReasoningCollapse.SwitchUpdate.Accepted(false),
            ReasoningCollapse.parseSwitchUpdate(obj("""{"thirdPartyReasoningCollapse": false}""")),
        )
    }

    @Test
    fun parseSwitchUpdateRejectsNonObjectBody() {
        val bodies = listOf(
            el("[]"),
            el("\"thirdPartyReasoningCollapse\""),
            el("1"),
            el("null"),
            el("true"),
        )
        for (body in bodies) {
            val update = ReasoningCollapse.parseSwitchUpdate(body)
            assertEquals(
                "for payload $body",
                ReasoningCollapse.SwitchUpdate.Rejected(ReasoningCollapse.ERROR_BODY_NOT_OBJECT),
                update,
            )
        }
    }

    @Test
    fun parseSwitchUpdateRejectsMissingKey() {
        for (payload in listOf("{}", """{"other": true}""", """{"thirdPartyReasoningCollapse2": true}""")) {
            val update = ReasoningCollapse.parseSwitchUpdate(obj(payload))
            assertTrue("payload $payload", update is ReasoningCollapse.SwitchUpdate.Rejected)
            assertEquals(
                "\u7F3A\u5C11 thirdPartyReasoningCollapse",
                (update as ReasoningCollapse.SwitchUpdate.Rejected).message,
            )
        }
    }

    @Test
    fun parseSwitchUpdateRejectsWrongValueTypes() {
        val payloads = listOf(
            """{"thirdPartyReasoningCollapse": "true"}""",
            """{"thirdPartyReasoningCollapse": "false"}""",
            """{"thirdPartyReasoningCollapse": 1}""",
            """{"thirdPartyReasoningCollapse": 0}""",
            """{"thirdPartyReasoningCollapse": 1.5}""",
            """{"thirdPartyReasoningCollapse": null}""",
            """{"thirdPartyReasoningCollapse": {}}""",
            """{"thirdPartyReasoningCollapse": []}""",
        )
        for (payload in payloads) {
            val update = ReasoningCollapse.parseSwitchUpdate(obj(payload))
            assertTrue("payload $payload", update is ReasoningCollapse.SwitchUpdate.Rejected)
            assertEquals(
                "thirdPartyReasoningCollapse \u5FC5\u987B\u662F true \u6216 false",
                (update as ReasoningCollapse.SwitchUpdate.Rejected).message,
            )
        }
    }

    @Test
    fun parseSwitchUpdateIgnoresExtraKeys() {
        val update = ReasoningCollapse.parseSwitchUpdate(
            obj("""{"thirdPartyReasoningCollapse": true, "keep": {"nested": [1, 2]}}"""),
        )
        assertTrue((update as ReasoningCollapse.SwitchUpdate.Accepted).enabled)
    }

    @Test
    fun gateRequiresCodexClientAndSwitchAndReceived() {
        assertTrue(ReasoningCollapse.isEnabled(isCodexClient = true, settingEnabled = true))
        assertTrue(ReasoningCollapse.isEnabled(true, true, upstreamReceived = true))
        assertFalse(ReasoningCollapse.isEnabled(isCodexClient = false, settingEnabled = true))
        assertFalse(ReasoningCollapse.isEnabled(isCodexClient = true, settingEnabled = false))
        assertFalse(ReasoningCollapse.isEnabled(false, false))
        // Non-stream collector: switch on but no upstream stream received yet.
        assertFalse(ReasoningCollapse.isEnabled(true, true, upstreamReceived = false))
        assertFalse(ReasoningCollapse.isEnabled(false, true, upstreamReceived = false))
    }

    // ------------------------------------------------------------------
    // Finish mapping (responses_phase.rs L3-14)
    // ------------------------------------------------------------------

    @Test
    fun isLengthFinishMatchesEveryAlias() {
        for (alias in ReasoningCollapse.LENGTH_FINISH_ALIASES) {
            assertTrue(alias, ReasoningCollapse.isLengthFinish(alias))
            assertTrue("${alias.uppercase()}", ReasoningCollapse.isLengthFinish(alias.uppercase()))
        }
        // Upstream checks max_length outside the table.
        assertFalse(ReasoningCollapse.isLengthFinish("max_length"))
        assertFalse(ReasoningCollapse.isLengthFinish("lengths"))
        assertFalse(ReasoningCollapse.isLengthFinish("xlength"))
        assertFalse(ReasoningCollapse.isLengthFinish("stop"))
        assertFalse(ReasoningCollapse.isLengthFinish("tool_calls"))
        assertFalse(ReasoningCollapse.isLengthFinish(""))
        assertFalse(ReasoningCollapse.isLengthFinish(" length"))
    }

    @Test
    fun incompleteReasonMapsOutputBudgetFamily() {
        for (alias in ReasoningCollapse.LENGTH_FINISH_ALIASES) {
            assertEquals(
                alias,
                ReasoningCollapse.INCOMPLETE_MAX_OUTPUT_TOKENS,
                ReasoningCollapse.incompleteReason(alias),
            )
        }
        assertEquals(
            ReasoningCollapse.INCOMPLETE_MAX_OUTPUT_TOKENS,
            ReasoningCollapse.incompleteReason("max_length"),
        )
        assertEquals(
            ReasoningCollapse.INCOMPLETE_MAX_OUTPUT_TOKENS,
            ReasoningCollapse.incompleteReason("MAX_LENGTH"),
        )
        // Rust str::trim strips Unicode White_Space (including NBSP / U+3000).
        assertEquals(
            ReasoningCollapse.INCOMPLETE_MAX_OUTPUT_TOKENS,
            ReasoningCollapse.incompleteReason("\u00A0length\u3000"),
        )
        assertEquals(
            ReasoningCollapse.INCOMPLETE_MAX_OUTPUT_TOKENS,
            ReasoningCollapse.incompleteReason(" \tmax_tokens\r\n"),
        )
    }

    @Test
    fun incompleteReasonMapsContentFilter() {
        assertEquals("content_filter", ReasoningCollapse.incompleteReason("content_filter"))
        assertEquals("content_filter", ReasoningCollapse.incompleteReason(" CONTENT_FILTER "))
        assertEquals("content_filter", ReasoningCollapse.incompleteReason("\u2007content_filter"))
    }

    @Test
    fun incompleteReasonIgnoresOtherFinishes() {
        val others = listOf(null, "", "   ", "\u00A0\u2007\u202F", "stop", "tool_calls", "function_call",
            "network_error", "end_turn", "lengthy", "content_filtered")
        for (finish in others) {
            assertNull("finish=$finish", ReasoningCollapse.incompleteReason(finish))
        }
    }

    // ------------------------------------------------------------------
    // Phase judgement (responses_phase.rs L16-34)
    // ------------------------------------------------------------------

    @Test
    fun messagePhaseStopFinishes() {
        assertEquals("final_answer", ReasoningCollapse.messagePhase("stop", false, true))
        assertEquals("final_answer", ReasoningCollapse.messagePhase(" STOP ", false, true))
        assertEquals("final_answer", ReasoningCollapse.messagePhase("\u00A0stop\u3000", false, true))
        assertEquals("commentary", ReasoningCollapse.messagePhase("stop", true, true))
    }

    @Test
    fun messagePhaseToolFinishes() {
        assertEquals("commentary", ReasoningCollapse.messagePhase("tool_calls", true, true))
        assertEquals("commentary", ReasoningCollapse.messagePhase(" TOOL_CALLS ", true, true))
        assertEquals("commentary", ReasoningCollapse.messagePhase("function_call", true, true))
        assertEquals("commentary", ReasoningCollapse.messagePhase("Function_Call", true, true))
        assertNull(ReasoningCollapse.messagePhase("tool_calls", false, true))
        assertNull(ReasoningCollapse.messagePhase("function_call", false, true))
    }

    @Test
    fun messagePhaseRequiresCompletedAndNonBlankFinish() {
        assertNull(ReasoningCollapse.messagePhase("stop", false, false))
        assertNull(ReasoningCollapse.messagePhase("stop", true, false))
        assertNull(ReasoningCollapse.messagePhase("tool_calls", true, false))
        assertNull(ReasoningCollapse.messagePhase(null, false, true))
        assertNull(ReasoningCollapse.messagePhase(null, true, true))
        assertNull(ReasoningCollapse.messagePhase("", false, true))
        assertNull(ReasoningCollapse.messagePhase("   ", true, true))
        assertNull(ReasoningCollapse.messagePhase("\u2007", true, true))
        assertNull(ReasoningCollapse.messagePhase("length", false, true))
        assertNull(ReasoningCollapse.messagePhase("length", true, true))
        assertNull(ReasoningCollapse.messagePhase("content_filter", true, true))
        assertNull(ReasoningCollapse.messagePhase("network_error", true, true))
    }

    // ------------------------------------------------------------------
    // Envelope success check (responses_phase.rs L36-42)
    // ------------------------------------------------------------------

    @Test
    fun responseIsSuccessfulStatusRules() {
        for (payload in listOf("{}", """{"status": "completed"}""", """{"status": null}""",
            """{"status": "completed", "error": null}""")) {
            assertTrue(payload, ReasoningCollapse.responseIsSuccessful(obj(payload)))
        }
        for (payload in listOf(
            """{"status": "in_progress"}""",
            """{"status": "Completed"}""",
            """{"status": ""}""",
            """{"status": "completed "}""",
            """{"status": 1}""",
            """{"status": true}""",
            """{"status": []}""",
            """{"status": {}}""",
        )) {
            assertFalse(payload, ReasoningCollapse.responseIsSuccessful(obj(payload)))
        }
    }

    @Test
    fun responseIsSuccessfulTruthyErrorRules() {
        for (payload in listOf(
            """{"error": {"message": "boom"}}""",
            """{"error": "boom"}""",
            """{"error": "false"}""",
            """{"error": true}""",
            """{"error": 1}""",
            """{"error": 1.5}""",
            """{"error": []}""",
            """{"error": {}}""",
        )) {
            assertFalse(payload, ReasoningCollapse.responseIsSuccessful(obj(payload)))
        }
        for (payload in listOf(
            """{"error": null}""",
            """{"error": false}""",
            """{"error": 0}""",
            """{"error": 0.0}""",
            """{"error": ""}""",
        )) {
            assertTrue(payload, ReasoningCollapse.responseIsSuccessful(obj(payload)))
        }
    }

    @Test
    fun responseIsSuccessfulInBandErrorField() {
        for (payload in listOf(
            """{"_wb_is_error": true}""",
            """{"_wb_is_error": "false"}""",
            """{"_wb_is_error": 2}""",
            """{"_wb_is_error": {}}""",
        )) {
            assertFalse(payload, ReasoningCollapse.responseIsSuccessful(obj(payload)))
        }
        for (payload in listOf(
            """{"_wb_is_error": false}""",
            """{"_wb_is_error": ""}""",
            """{"_wb_is_error": 0}""",
            """{"_wb_is_error": null}""",
        )) {
            assertTrue(payload, ReasoningCollapse.responseIsSuccessful(obj(payload)))
        }
        assertFalse(
            ReasoningCollapse.responseIsSuccessful(
                obj("""{"error": false, "_wb_is_error": false, "status": "failed"}"""),
            ),
        )
    }

    // ------------------------------------------------------------------
    // Text extraction (protocol/mod.rs L136-156)
    // ------------------------------------------------------------------

    @Test
    fun contentTextExtraction() {
        assertEquals("", ReasoningCollapse.contentText(null))
        assertEquals("plain", ReasoningCollapse.contentText(el("\"plain\"")))
        assertEquals("", ReasoningCollapse.contentText(el("5")))
        assertEquals("", ReasoningCollapse.contentText(el("true")))
        assertEquals("", ReasoningCollapse.contentText(el("null")))
        assertEquals("", ReasoningCollapse.contentText(el("""{"a": 1}""")))
        assertEquals("", ReasoningCollapse.contentText(el("[]")))
        assertEquals("ab", ReasoningCollapse.contentText(el("""["a", "b"]""")))
        assertEquals(
            "abc",
            ReasoningCollapse.contentText(
                el(
                    """[{"type": "text", "text": "a"}, """ +
                        """{"type": "input_text", "text": "b"}, """ +
                        """{"type": "output_text", "text": "c"}]""",
                ),
            ),
        )
        assertEquals(
            "x",
            ReasoningCollapse.contentText(el("""[{"type": "OUTPUT_TEXT", "text": "x"}]""")),
        )
        assertEquals(
            "st",
            ReasoningCollapse.contentText(el("""["s", {"type": "text", "text": "t"}]""")),
        )
    }

    @Test
    fun contentTextUnknownPartsIgnored() {
        assertEquals(
            "",
            ReasoningCollapse.contentText(
                el("""[{"type": "image_url", "image_url": {"url": "u"}}, {"type": "input_image"}]"""),
            ),
        )
        assertEquals(
            "",
            ReasoningCollapse.contentText(el("""[42, true, null, ["x"], {"type": 1, "text": "x"}]""")),
        )
        assertEquals("", ReasoningCollapse.contentText(el("""[{"type": "text"}]""")))
        assertEquals("", ReasoningCollapse.contentText(el("""[{"type": "text", "text": null}]""")))
        assertEquals(
            "123",
            ReasoningCollapse.contentText(el("""[{"type": "text", "text": 123}]""")),
        )
        assertEquals(
            "true",
            ReasoningCollapse.contentText(el("""[{"type": "text", "text": true}]""")),
        )
        assertEquals(
            "{\"a\":1}",
            ReasoningCollapse.contentText(el("""[{"type": "text", "text": {"a": 1}}]""")),
        )
    }

    // ------------------------------------------------------------------
    // Phase application (responses_phase.rs L44-56)
    // ------------------------------------------------------------------

    @Test
    fun applyPhaseAppendsMarkerWithoutMutatingInput() {
        val item = obj(
            """{"type": "message", "id": "msg_1", """ +
                """"content": [{"type": "output_text", "text": "hi"}]}""",
        )
        val snapshot = obj(
            """{"type": "message", "id": "msg_1", """ +
                """"content": [{"type": "output_text", "text": "hi"}]}""",
        )
        val out = ReasoningCollapse.applyPhase(item, ReasoningCollapse.PHASE_FINAL_ANSWER)
        assertEquals(
            obj(
                """{"type": "message", "id": "msg_1", """ +
                    """"content": [{"type": "output_text", "text": "hi"}], """ +
                    """"phase": "final_answer"}""",
            ),
            out,
        )
        assertEquals("final_answer", (out["phase"] as JsonPrimitive).content)
        assertEquals("input item must not be mutated", snapshot, item)
        assertNull(item["phase"])
    }

    @Test
    fun applyPhaseKeepsExistingNonNullPhase() {
        for (payload in listOf(
            """{"type": "message", "phase": "commentary", "content": "hi"}""",
            """{"type": "message", "phase": false, "content": "hi"}""",
            """{"type": "message", "phase": 0, "content": "hi"}""",
            """{"type": "message", "phase": "", "content": "hi"}""",
        )) {
            val item = obj(payload)
            assertSame(payload, item, ReasoningCollapse.applyPhase(item, "final_answer"))
        }
        // JSON null counts as absent and is overwritten.
        val withNull = obj("""{"type": "message", "phase": null, "content": "hi"}""")
        val out = ReasoningCollapse.applyPhase(withNull, "final_answer")
        assertEquals("final_answer", (out["phase"] as JsonPrimitive).content)
    }

    @Test
    fun applyPhaseNullPhaseIsNoop() {
        val item = obj("""{"type": "message", "content": "hi"}""")
        assertSame(item, ReasoningCollapse.applyPhase(item, null))
        val asElement: JsonElement = item
        assertSame(asElement, ReasoningCollapse.applyPhase(asElement, null))
    }

    @Test
    fun applyPhaseFinalAnswerRequiresNonEmptyText() {
        for (payload in listOf(
            """{"type": "message"}""",
            """{"type": "message", "content": []}""",
            """{"type": "message", "content": ""}""",
            """{"type": "message", "content": "   "}""",
            """{"type": "message", "content": "\u00A0\u2007\u202F"}""",
            """{"type": "message", "content": [{"type": "output_text", "text": "  "}]}""",
            """{"type": "message", "content": [{"type": "image_url", "image_url": {"url": "u"}}]}""",
        )) {
            val item = obj(payload)
            assertSame(payload, item, ReasoningCollapse.applyPhase(item, "final_answer"))
        }
        val filled = obj("""{"type": "message", "content": [{"type": "output_text", "text": "x"}]}""")
        val out = ReasoningCollapse.applyPhase(filled, "final_answer")
        assertEquals("final_answer", (out["phase"] as JsonPrimitive).content)
    }

    @Test
    fun applyPhaseCommentaryAllowsEmptyText() {
        val empty = obj("""{"type": "message", "content": ""}""")
        val out = ReasoningCollapse.applyPhase(empty, ReasoningCollapse.PHASE_COMMENTARY)
        assertEquals("commentary", (out["phase"] as JsonPrimitive).content)
    }

    @Test
    fun applyPhaseNonObjectItemsUntouched() {
        for (payload in listOf("42", "\"x\"", "[]", "null", "true")) {
            val item = el(payload)
            assertSame(payload, item, ReasoningCollapse.applyPhase(item, "final_answer"))
        }
    }

    // ------------------------------------------------------------------
    // Feature-level flows (mirrors responses.rs L2524-2655)
    // ------------------------------------------------------------------

    @Test
    fun textOnlyStopTurnBecomesFinalAnswer() {
        val chat = obj(
            """{"id": "chatcmpl_a", "choices": [{"message": {"role": "assistant", """ +
                """"content": "answer"}, "finish_reason": "stop"}]}""",
        )
        val completed = ReasoningCollapse.responseIsSuccessful(chat) &&
            ReasoningCollapse.responseIsSuccessful(choiceMessage(chat))
        assertTrue(completed)
        val phase = ReasoningCollapse.messagePhase("stop", hasToolCalls = false, completed = completed)
        assertEquals("final_answer", phase)
        assertNull(ReasoningCollapse.incompleteReason("stop"))

        val item = messageItem("answer")
        val decorated = ReasoningCollapse.applyPhase(item, phase)
        assertEquals("final_answer", (decorated["phase"] as JsonPrimitive).content)
        assertEquals(
            "message text must survive untouched",
            "answer",
            ReasoningCollapse.contentText(decorated["content"]),
        )
    }

    @Test
    fun toolTurnWithTextBecomesCommentary() {
        val chat = obj(
            """{"id": "chatcmpl_b", "choices": [{"finish_reason": "tool_calls", """ +
                """"message": {"role": "assistant", "content": "take a look", """ +
                """"tool_calls": [{"id": "call_1", "type": "function", """ +
                """"function": {"name": "shell", "arguments": "{}"}}]}}]}""",
        )
        val message = choiceMessage(chat)
        val hasToolCalls = (message["tool_calls"] as? JsonArray)?.isNotEmpty() == true
        val completed = ReasoningCollapse.responseIsSuccessful(chat) &&
            ReasoningCollapse.responseIsSuccessful(message)
        assertTrue(completed)
        val phase = ReasoningCollapse.messagePhase("tool_calls", hasToolCalls, completed)
        assertEquals("commentary", phase)

        val decorated = ReasoningCollapse.applyPhase(messageItem("take a look"), phase)
        assertEquals("commentary", (decorated["phase"] as JsonPrimitive).content)
    }

    @Test
    fun truncatedTurnGetsNoPhase() {
        val phase = ReasoningCollapse.messagePhase("length", hasToolCalls = false, completed = true)
        assertNull(phase)
        val item = messageItem("partial")
        assertSame(item, ReasoningCollapse.applyPhase(item, phase))
        // Truncation with a pending tool call also stays unmarked.
        assertNull(ReasoningCollapse.messagePhase("length", hasToolCalls = true, completed = true))
    }

    @Test
    fun errorFrameAndInProgressEnvelopeGetNoPhase() {
        var eligible = true
        eligible = eligible &&
            ReasoningCollapse.responseIsSuccessful(obj("""{"id": "c1", "choices": [{"delta": {"content": "hi"}}]}"""))
        assertTrue(eligible)
        eligible = eligible && ReasoningCollapse.responseIsSuccessful(obj("""{"error": "boom"}"""))
        assertFalse(eligible)
        val sawDone = true
        assertNull(ReasoningCollapse.messagePhase("stop", false, completed = sawDone && eligible))

        // Missing [DONE] never counts as completed.
        assertNull(ReasoningCollapse.messagePhase("stop", false, completed = false && true))

        // A chat object still in progress cannot supply a phase.
        val inProgress = obj("""{"id": "chatcmpl_c", "status": "in_progress"}""")
        assertFalse(ReasoningCollapse.responseIsSuccessful(inProgress))
    }

    @Test
    fun switchingOffKeepsMarkersOutOfThePipeline() {
        assertFalse(ReasoningCollapse.isEnabled(isCodexClient = false, settingEnabled = true))
        val item = messageItem("answer")
        assertSame(item, ReasoningCollapse.applyPhase(item, null))
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun el(text: String): JsonElement = Json.parseToJsonElement(text.trimIndent())

    private fun obj(text: String): JsonObject = el(text) as JsonObject

    private fun choiceMessage(chat: JsonObject): JsonObject {
        val choices = chat["choices"] as JsonArray
        val choice = choices[0] as JsonObject
        return choice["message"] as JsonObject
    }

    private fun messageItem(text: String): JsonObject = obj(
        """{"type": "message", "id": "msg_x", "role": "assistant", "status": "completed", """ +
            """"content": [{"type": "output_text", "text": "$text"}]}""",
    )
}
