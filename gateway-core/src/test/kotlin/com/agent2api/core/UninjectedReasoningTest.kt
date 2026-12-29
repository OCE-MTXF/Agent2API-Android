package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Parity tests for [UninjectedReasoning] against upstream v3.7.6
 * `server/core/upstream/payload.rs::normalize_uninjected_reasoning` and its tests
 * (`object_injected_reasoning_is_marked_injected_and_not_renormalized`,
 * `uninjected_reasoning_normalizes_conflicting_switch_and_effort`).
 */
class UninjectedReasoningTest {

    private fun json(text: String) = Json.parseToJsonElement(text.trimIndent()) as JsonObject

    @Test
    fun uninjectedConflictingSwitchAndEffortAreNormalizedLikeUpstream() {
        val body = json(
            """
            {
              "model": "gpt-5.4",
              "messages": [{"role": "user", "content": "hi"}],
              "enable_thinking": false,
              "reasoning_effort": "high"
            }
            """,
        )

        val result = UninjectedReasoning.normalize(
            body = body,
            providerId = "openai-compatible",
            wireModel = "gpt-5.4",
        )

        assertNotNull(result)
        result!!
        assertEquals(ReasoningRules.REASON_THINKING_DISABLED_CONFLICT, result.reason)
        assertEquals("[Upstream]", result.logTarget)
        assertEquals(
            "provider=openai-compatible model=gpt-5.4 ${ReasoningRules.REASON_THINKING_DISABLED_CONFLICT}",
            result.logMessage,
        )
        assertEquals(
            json(
                """
                {
                  "model": "gpt-5.4",
                  "messages": [{"role": "user", "content": "hi"}],
                  "enable_thinking": false
                }
                """,
            ),
            result.value,
        )
        assertEquals("high", (body["reasoning_effort"] as JsonPrimitive).content)
    }

    @Test
    fun objectInjectedReasoningIsNotRenormalized() {
        val body = json(
            """
            {
              "enable_thinking": false,
              "reasoning": {"effort": "high", "encrypted_content": "ENC"}
            }
            """,
        )

        assertNull(
            UninjectedReasoning.normalize(
                body = body,
                providerId = "anthropic",
                wireModel = "claude-x",
                reasoningInjected = true,
            ),
        )
        assertSame(body, UninjectedReasoning.apply(body, "anthropic", "claude-x", reasoningInjected = true))
        assertEquals("high", ((body["reasoning"] as JsonObject)["effort"] as JsonPrimitive).content)
    }

    @Test
    fun noConflictOrNoSwitchReturnsNullAndKeepsIdentity() {
        val noConflict = json("""{"enable_thinking": true, "reasoning_effort": "high"}""")
        assertNull(UninjectedReasoning.normalize(noConflict, "openai", "gpt-5.4"))
        assertSame(noConflict, UninjectedReasoning.apply(noConflict, "openai", "gpt-5.4"))

        // Unsupported switch value is not a switch at all: nothing to reconcile.
        val unknownSwitch = json("""{"thinking": {"type": "auto"}, "reasoning_effort": "off"}""")
        assertNull(UninjectedReasoning.normalize(unknownSwitch, "anthropic", "claude"))
    }

    @Test
    fun onlyConflictingEffortValuesAreRemovedAcrossScopes() {
        val body = json(
            """
            {
              "enable_thinking": true,
              "reasoning_effort": "low",
              "extra_body": {"reasoning_effort": "off", "temperature": 0.2}
            }
            """,
        )

        val result = UninjectedReasoning.normalize(body, "provider-x", "wire-x")
        assertNotNull(result)
        result!!
        assertEquals(ReasoningRules.REASON_THINKING_ENABLED_CONFLICT, result.reason)
        assertEquals("provider=provider-x model=wire-x ${ReasoningRules.REASON_THINKING_ENABLED_CONFLICT}", result.logMessage)
        assertEquals(
            json(
                """
                {
                  "enable_thinking": true,
                  "reasoning_effort": "low",
                  "extra_body": {"temperature": 0.2}
                }
                """,
            ),
            result.value,
        )
    }

    @Test
    fun encryptedReasoningAndMessageContentArePreserved() {
        val body = json(
            """
            {
              "enable_thinking": false,
              "reasoning": {"effort": "high", "summary": "auto", "encrypted_content": "gAAAA-enc"},
              "messages": [{
                "role": "assistant",
                "reasoning_content": "raw-chain",
                "content": [{"type": "thinking", "thinking": "t", "signature": "sig=="}]
              }],
              "input": [{"type": "reasoning", "encrypted_content": "gAAAA-input", "summary": []}]
            }
            """,
        )

        val result = UninjectedReasoning.normalize(body, "responses-x", "gpt-5.4")
        assertNotNull(result)
        result!!
        assertEquals(ReasoningRules.REASON_THINKING_DISABLED_CONFLICT, result.reason)
        assertEquals(
            json("""{"summary": "auto", "encrypted_content": "gAAAA-enc"}"""),
            result.value["reasoning"],
        )
        assertEquals(body["messages"], result.value["messages"])
        assertEquals(body["input"], result.value["input"])
    }

    @Test
    fun enabledThinkingWithOffEffortKeepsEncryptedReasoning() {
        val body = json(
            """
            {
              "thinking": {"type": "enabled"},
              "reasoning": {"effort": "off", "encrypted_content": "E"}
            }
            """,
        )

        val result = UninjectedReasoning.normalize(body, "anthropic", "claude-x")
        assertNotNull(result)
        result!!
        assertEquals(ReasoningRules.REASON_THINKING_ENABLED_CONFLICT, result.reason)
        assertEquals(json("""{"encrypted_content": "E"}"""), result.value["reasoning"])
    }

    @Test
    fun rootReasoningStringConflictIsRemoved() {
        val body = json("""{"enable_thinking": false, "reasoning": "high"}""")
        val result = UninjectedReasoning.normalize(body, "provider-x", "wire-x")
        assertNotNull(result)
        assertEquals(json("""{"enable_thinking": false}"""), result!!.value)
    }

    @Test
    fun switchMatchingIsAsciiCaseInsensitiveAndTrimmed() {
        val body = json("""{"thinking": {"type": " Disabled "}, "reasoning_effort": "HIGH"}""")
        val result = UninjectedReasoning.normalize(body, "provider-x", "wire-x")
        assertNotNull(result)
        assertEquals(ReasoningRules.REASON_THINKING_DISABLED_CONFLICT, result!!.reason)
        assertEquals(json("""{"thinking": {"type": " Disabled "}}"""), result.value)
    }
}
