package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * `ReasoningWire` 的上游对照测试（T11）。
 *
 * 覆盖上游 `core/upstream/payload.rs` 的两个既有测试：
 * - `uninjected_reasoning_normalizes_conflicting_switch_and_effort`
 * - `object_injected_reasoning_is_marked_injected_and_not_renormalized`
 *
 * 另补充：注入闸门零改写、无冲突零拷贝、`extra_body` 开关优先级、幂等、以及
 * 「归一 ≠ clearReasoningControls」的边界（不得误删 `chat_mode` / `thinking_budget` /
 * `output_config.effort`）。
 */
class ReasoningWireTest {

    private fun json(text: String) = Json.parseToJsonElement(text.trimIndent()) as JsonObject

    @Test
    fun injectedOutcomeNeverRewritesConflictingBody() {
        // 上游 payload.rs: object_injected_reasoning_is_marked_injected_and_not_renormalized
        val body = json(
            """{"enable_thinking": false, "reasoning": {"effort": "high"}}""",
        )
        val snapshot = json(body.toString())
        assertNull(ReasoningWire.normalizeUninjected(body, injected = true))
        assertEquals(snapshot, body)
    }

    @Test
    fun uninjectedOutcomeNormalizesLikeUpstreamPayloadTest() {
        // 上游 payload.rs: uninjected_reasoning_normalizes_conflicting_switch_and_effort
        val body = json(
            """{"enable_thinking": false, "reasoning": {"effort": "high"}}""",
        )
        val snapshot = json(body.toString())
        val normalized = ReasoningWire.normalizeUninjected(body, injected = false)
        assertEquals(json("""{"enable_thinking": false}"""), normalized?.value)
        assertEquals(ReasoningRules.REASON_THINKING_DISABLED_CONFLICT, normalized?.reason)
        assertEquals(snapshot, body)
        // Android 当前没有注入通道：normalizeOutgoing 必须等价于 injected=false。
        assertEquals(normalized, ReasoningWire.normalizeOutgoing(body))
    }

    @Test
    fun enabledSwitchDropsOffEffortInRootAndExtraBody() {
        val body = json(
            """
            {
              "thinking": {"type": "enabled"},
              "reasoning_effort": "off",
              "extra_body": {"reasoning_effort": "none", "keep": 1}
            }
            """,
        )
        val normalized = ReasoningWire.normalizeOutgoing(body)
        assertEquals(
            json("""{"thinking": {"type": "enabled"}, "extra_body": {"keep": 1}}"""),
            normalized?.value,
        )
        assertEquals(ReasoningRules.REASON_THINKING_ENABLED_CONFLICT, normalized?.reason)
    }

    @Test
    fun extraBodySwitchTakesPrecedenceOverTopLevelSwitch() {
        val body = json(
            """
            {
              "thinking": {"type": "enabled"},
              "enable_thinking": true,
              "reasoning_effort": "high",
              "extra_body": {
                "thinking": {"type": "DISABLED"},
                "reasoningEffort": "max",
                "keep": 1
              }
            }
            """,
        )
        assertEquals(
            json(
                """
                {
                  "thinking": {"type": "enabled"},
                  "enable_thinking": true,
                  "extra_body": {"thinking": {"type": "DISABLED"}, "keep": 1}
                }
                """,
            ),
            ReasoningWire.normalizeOutgoing(body)?.value,
        )
    }

    @Test
    fun consistentSingleSidedOrNoSwitchBodiesReturnNull() {
        for (body in listOf(
            json("""{"thinking": {"type": "disabled"}, "reasoning_effort": "off"}"""),
            json("""{"thinking": {"type": "enabled"}, "reasoning_effort": "high"}"""),
            json("""{"reasoning_effort": "high"}"""),
            json("""{"model": "deepseek-v4.1-flash"}"""),
            json("""{"messages": [{"role": "user", "content": "hi"}]}"""),
        )) {
            assertNull(ReasoningWire.normalizeOutgoing(body))
        }
    }

    @Test
    fun conflictNormalizationDoesNotUseClearReasoningControlsSemantics() {
        // normalize_conflicting_thinking_effort 只移除冲突的档位键；若误用
        // clear_reasoning_controls，会连 chat_mode / thinking_budget / output_config.effort 一起删掉。
        val body = json(
            """
            {
              "model": "m",
              "thinking": {"type": "disabled"},
              "reasoning_effort": "high",
              "chat_mode": "reasoner",
              "thinking_budget": 4096,
              "output_config": {"effort": "high", "format": "json"},
              "messages": [{"role": "user", "content": "hi"}]
            }
            """,
        )
        val normalized = ReasoningWire.normalizeOutgoing(body)
        assertEquals(
            json(
                """
                {
                  "model": "m",
                  "thinking": {"type": "disabled"},
                  "chat_mode": "reasoner",
                  "thinking_budget": 4096,
                  "output_config": {"effort": "high", "format": "json"},
                  "messages": [{"role": "user", "content": "hi"}]
                }
                """,
            ),
            normalized?.value,
        )
        assertEquals(ReasoningRules.REASON_THINKING_DISABLED_CONFLICT, normalized?.reason)
    }

    @Test
    fun normalizedResultIsIdempotent() {
        val body = json(
            """{"enable_thinking": false, "reasoning_effort": "HIGH", "reasoning": {"effort": "medium"}}""",
        )
        val first = ReasoningWire.normalizeOutgoing(body)
        assertEquals(json("""{"enable_thinking": false}"""), first?.value)
        assertNull(ReasoningWire.normalizeOutgoing(first!!.value))
    }

    @Test
    fun displayClientLevelIsReadOnlyUnionChain() {
        assertEquals(
            "high",
            ReasoningWire.displayClientLevel(
                json("""{"reasoning_effort": " high ", "thinking": {"type": "enabled"}}"""),
            ),
        )
        assertEquals(
            "max",
            ReasoningWire.displayClientLevel(json("""{"reasoning": {"effort": "max"}, "thinking": "low"}""")),
        )
        assertNull(ReasoningWire.displayClientLevel(json("""{"thinking": {"type": "enabled"}}""")))
        assertNull(ReasoningWire.displayClientLevel(json("""{"model": "m"}""")))
    }
}
