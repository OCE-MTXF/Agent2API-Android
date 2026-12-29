package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ProviderAbiRules] 与上游 v3.7.6 的对照测试：
 * - `core/capability.rs`（键规范化、值归一化、覆盖写回、图片通道、生效基础能力、已覆盖键）；
 * - `core/providers/retry.rs` + `core/plugin_host/rpc.rs:1785-1820`（`retry.decision` 解析与失败回退）。
 * 边界用例逐条覆盖上游 Rust 侧的分支（含非法键值静默丢弃、serde u64/bool 的严格 JSON 类型、固定 Stop 文案）。
 */
class ProviderAbiRulesTest {

    private fun json(text: String): JsonObject =
        Json.parseToJsonElement(text.trimIndent()) as JsonObject

    private fun primitiveContent(element: kotlinx.serialization.json.JsonElement?): String? =
        (element as? JsonPrimitive)?.content

    @Test
    fun overrideKeysAndAliasesFollowUpstream() {
        assertEquals("supportsImageGeneration", ProviderAbiRules.canonicalOverrideKey("supports_image_generation"))
        assertEquals("supportsImageEditing", ProviderAbiRules.canonicalOverrideKey("supports_image_editing"))
        assertEquals("supportsImages", ProviderAbiRules.canonicalOverrideKey("supportsImages"))
        assertNull(ProviderAbiRules.canonicalOverrideKey("supportsAudio"))
        assertNull(ProviderAbiRules.canonicalOverrideKey("maxInputToken"))
        assertTrue(ProviderAbiRules.isOverrideKey("supports_image_generation"))
        assertFalse(ProviderAbiRules.isOverrideKey("id"))
        assertTrue(ProviderAbiRules.isTokenKey("maxOutputTokens"))
        assertFalse(ProviderAbiRules.isTokenKey("supportsToolCall"))
        assertTrue(ProviderAbiRules.isBoolKey("supports_image_editing"))
        assertTrue(ProviderAbiRules.isReasoningLevelsKey("reasoningLevels"))
        assertFalse(ProviderAbiRules.isReasoningLevelsKey("reasoning_levels"))
        assertEquals(9, ProviderAbiRules.OVERRIDE_KEYS.size)
        assertEquals(6, ProviderAbiRules.BASE_KEYS.size)
    }

    @Test
    fun tokenValuesClampAndTruncateLikeRust() {
        assertEquals("100", primitiveContent(ProviderAbiRules.normalizeValue("maxInputTokens", JsonPrimitive(100.0))))
        assertEquals("1", primitiveContent(ProviderAbiRules.normalizeValue("maxInputTokens", JsonPrimitive(1.9))))
        assertEquals("100000000", primitiveContent(ProviderAbiRules.normalizeValue("maxOutputTokens", JsonPrimitive(100_000_000.0))))
        assertNull(ProviderAbiRules.normalizeValue("maxInputTokens", JsonPrimitive(0.0)))
        assertNull(ProviderAbiRules.normalizeValue("maxInputTokens", JsonPrimitive(0)))
        assertNull(ProviderAbiRules.normalizeValue("maxInputTokens", JsonPrimitive(-5)))
        assertNull(ProviderAbiRules.normalizeValue("maxInputTokens", JsonPrimitive(100_000_001.0)))
        // 严格 JSON 类型：字符串 / 布尔 / null 都不是数字
        assertNull(ProviderAbiRules.normalizeValue("maxInputTokens", JsonPrimitive("123")))
        assertNull(ProviderAbiRules.normalizeValue("maxInputTokens", JsonPrimitive(true)))
        assertNull(ProviderAbiRules.normalizeValue("maxInputTokens", null))
        // 别名键先规范化
        assertEquals("true", primitiveContent(ProviderAbiRules.normalizeValue("supports_image_generation", JsonPrimitive(true))))
        assertNull(ProviderAbiRules.normalizeValue("supports_image_generation", JsonPrimitive("true")))
    }

    @Test
    fun reasoningLevelsNormalizeDedupeAndRejectInvalid() {
        val levels = Json.parseToJsonElement("""["low"," HIGH ","high","none"]""") as JsonArray
        assertEquals(listOf("low", "HIGH", "none"), ProviderAbiRules.normalizeReasoningLevels(levels))
        assertEquals(emptyList<String>(), ProviderAbiRules.normalizeReasoningLevels(JsonArray(emptyList())))
        assertNull(ProviderAbiRules.normalizeReasoningLevels(JsonPrimitive("low")))
        assertNull(ProviderAbiRules.normalizeReasoningLevels(null))
        // 非字符串项
        val numeric = Json.parseToJsonElement("""["low", 1]""") as JsonArray
        assertNull(ProviderAbiRules.normalizeReasoningLevels(numeric))
        // 空白/控制字符
        assertNull(ProviderAbiRules.normalizeReasoningLevels(Json.parseToJsonElement("""["a b"]""") as JsonArray))
        assertNull(ProviderAbiRules.normalizeReasoningLevels(Json.parseToJsonElement("""["a\tb"]""") as JsonArray))
        assertNull(ProviderAbiRules.normalizeReasoningLevels(Json.parseToJsonElement("""["a\u0000b"]""") as JsonArray))
        // 空串 / 全空白
        assertNull(ProviderAbiRules.normalizeReasoningLevels(Json.parseToJsonElement("""["  "]""") as JsonArray))
        // 单档位超过 32 码点
        val longLevel = Json.parseToJsonElement("[\"${"x".repeat(33)}\"]") as JsonArray
        assertNull(ProviderAbiRules.normalizeReasoningLevels(longLevel))
        // 16 项上限
        val sixteen = JsonArray((1..16).map { JsonPrimitive("l$it") })
        assertEquals(16, ProviderAbiRules.normalizeReasoningLevels(sixteen)?.size)
        val seventeen = JsonArray((1..17).map { JsonPrimitive("l$it") })
        assertNull(ProviderAbiRules.normalizeReasoningLevels(seventeen))
    }

    @Test
    fun normalizeObjectDropsUnknownAndInvalidKeys() {
        val overrides = ProviderAbiRules.normalizeObject(
            json(
                """
                {
                  "supportsImages": true,
                  "supports_image_generation": true,
                  "maxInputTokens": 0,
                  "supportsReasoning": "false",
                  "reasoningLevels": ["low", "LOW"],
                  "unknownKey": 1
                }
                """
            )
        )
        assertEquals(
            listOf("supportsImages", "supportsImageGeneration", "reasoningLevels"),
            overrides.keys.toList(),
        )
        assertEquals("true", primitiveContent(overrides["supportsImages"]))
        assertEquals("true", primitiveContent(overrides["supportsImageGeneration"]))
        assertEquals(listOf("low"), (overrides["reasoningLevels"] as JsonArray).map { (it as JsonPrimitive).content })
        assertNull(ProviderAbiRules.normalizeObject(null).takeIf { it.isNotEmpty() })
        assertNull(ProviderAbiRules.normalizeObject(JsonPrimitive(1)).takeIf { it.isNotEmpty() })
    }

    @Test
    fun applyOverridesSupportsReasoningFalseClearsLevelsAndSources() {
        val item = json(
            """
            {
              "id": "m1",
              "supportsReasoning": true,
              "reasoningLevels": ["low"],
              "reasoningSource": "models.dev",
              "modelsDevLevelsProvider": "openai",
              "reasoningDefaultLevel": "low",
              "reasoningFixedLevel": "low",
              "supportsImages": true
            }
            """
        )
        val out = ProviderAbiRules.applyOverrides(item, mapOf("supportsReasoning" to JsonPrimitive(false)))
        assertEquals("false", primitiveContent(out["supportsReasoning"]))
        assertEquals(0, (out["reasoningLevels"] as JsonArray).size)
        assertEquals("user", primitiveContent(out["reasoningSource"]))
        assertNull(out["modelsDevLevelsProvider"])
        assertNull(out["reasoningDefaultLevel"])
        assertNull(out["reasoningFixedLevel"])
        // 不相关字段不被破坏
        assertEquals("true", primitiveContent(out["supportsImages"]))
        assertEquals("m1", primitiveContent(out["id"]))
        // 入参保持不变
        assertEquals("models.dev", primitiveContent(item["reasoningSource"]))
    }

    @Test
    fun applyOverridesKeepsOrDropsReasoningDefaultLevel() {
        val item = json(
            """
            {
              "reasoningSource": "models.dev",
              "reasoningDefaultLevel": "low",
              "modelsDevLevelsProvider": "openai",
              "reasoningFixedLevel": "low"
            }
            """
        )
        val levels = ProviderAbiRules.normalizeObject(
            json("""{"reasoningLevels": ["LOW", "high"]}"""),
        )
        val kept = ProviderAbiRules.applyOverrides(item, levels)
        assertEquals("user", primitiveContent(kept["reasoningSource"]))
        assertEquals("low", primitiveContent(kept["reasoningDefaultLevel"]))
        assertNull(kept["modelsDevLevelsProvider"])
        assertNull(kept["reasoningFixedLevel"])

        val dropped = ProviderAbiRules.applyOverrides(
            item.copyWith("reasoningDefaultLevel", JsonPrimitive("medium")),
            levels,
        )
        assertNull(dropped["reasoningDefaultLevel"])
    }

    @Test
    fun applyOverridesEmptyIsIdentityAndRawEntryNormalizes() {
        val item = json("""{"id": "m1"}""")
        assertSame(item, ProviderAbiRules.applyOverrides(item, emptyMap()))
        val out = ProviderAbiRules.applyRawOverrides(
            item,
            json("""{"supports_image_generation": true, "maxInputTokens": 1.9, "supportsReasoning": false}"""),
        )
        assertEquals("true", primitiveContent(out["supportsImageGeneration"]))
        assertEquals("1", primitiveContent(out["maxInputTokens"]))
        assertEquals(0, (out["reasoningLevels"] as JsonArray).size)
        assertEquals("user", primitiveContent(out["reasoningSource"]))
    }

    @Test
    fun imagesForChannelHandlesCodeartsSpecialCase() {
        val hidden = json("""{"supportsImages": false}""")
        assertNull(ProviderAbiRules.imagesForChannel("codearts", hidden))
        assertEquals(false, ProviderAbiRules.imagesForChannel("openai", hidden))
        assertNull(ProviderAbiRules.imagesForChannel("openai", json("""{"supportsImages": "false"}""")))
        assertNull(ProviderAbiRules.imagesForChannel("openai", json("""{"id": "m"}""")))

        val userSource = json("""{"supportsImages": false, "capSources": {"supportsImages": "user"}}""")
        assertEquals(false, ProviderAbiRules.imagesForChannel("codearts", userSource))
        val capability = json("""{"supportsImages": false, "capabilities": {"supportsImages": true}}""")
        assertEquals(false, ProviderAbiRules.imagesForChannel("codearts", capability))
        // 字符串 "user" 之外的来源不算用户显式
        val otherSource = json("""{"supportsImages": false, "capSources": {"supportsImages": "models.dev"}}""")
        assertNull(ProviderAbiRules.imagesForChannel("codearts", otherSource))
    }

    @Test
    fun effectiveEmitsSixNormalizedKeys() {
        val out = ProviderAbiRules.effective(
            json("""{"id": "m1", "maxInputTokens": 123.0, "supportsImages": true, "supportsVideo": "yes"}"""),
        )
        assertEquals(ProviderAbiRules.BASE_KEYS, out.keys.toList())
        assertEquals("123", primitiveContent(out["maxInputTokens"]))
        assertEquals("true", primitiveContent(out["supportsImages"]))
        assertEquals("null", primitiveContent(out["supportsVideo"]))
        assertEquals("null", primitiveContent(out["maxOutputTokens"]))
        assertEquals("null", primitiveContent(out["supportsReasoning"]))
    }

    @Test
    fun overriddenKeysUseUpstreamOrder() {
        val keys = ProviderAbiRules.overriddenKeys(
            mapOf(
                "reasoningLevels" to JsonArray(emptyList()),
                "supportsImageEditing" to JsonPrimitive(true),
                "maxInputTokens" to JsonPrimitive(100),
                "supportsImages" to JsonPrimitive(true),
            ),
        )
        assertEquals(listOf("maxInputTokens", "supportsImages", "supportsImageEditing", "reasoningLevels"), keys)
    }

    @Test
    fun retryDecisionParsesTaggedEnum() {
        assertEquals(
            ProviderAbiRules.RetryDecision.Default,
            ProviderAbiRules.parseRetryDecision(json("""{"action": "default", "extra": 1}""")),
        )
        assertEquals(
            ProviderAbiRules.RetryDecision.Retry(1500, "限流"),
            ProviderAbiRules.parseRetryDecision(json("""{"action": "retry", "delay_ms": 1500, "reason": "限流"}""")),
        )
        assertEquals(
            ProviderAbiRules.RetryDecision.Stop("凭据失效"),
            ProviderAbiRules.parseRetryDecision(json("""{"action": "stop", "reason": "凭据失效"}""")),
        )
        // 0 是合法 u64
        assertEquals(
            ProviderAbiRules.RetryDecision.Retry(0, "立即"),
            ProviderAbiRules.parseRetryDecision(json("""{"action": "retry", "delay_ms": 0, "reason": "立即"}""")),
        )
    }

    @Test
    fun malformedRetryDecisionStopsWithFixedMessage() {
        val cases = listOf(
            """{"action": "explode"}""",
            """{"action": "retry", "delay_ms": 100}""",
            """{"action": "retry", "reason": "x"}""",
            """{"action": "retry", "delay_ms": -1, "reason": "x"}""",
            """{"action": "retry", "delay_ms": 1.5, "reason": "x"}""",
            """{"action": "retry", "delay_ms": "100", "reason": "x"}""",
            """{"action": "stop"}""",
            """{"reason": "x"}""",
            """{"action": "retry", "delay_ms": 100, "reason": 5}""",
            """[]""",
        )
        for (text in cases) {
            val parsed = ProviderAbiRules.parseRetryDecision(Json.parseToJsonElement(text))
            assertEquals(
                "case: $text",
                ProviderAbiRules.RetryDecision.Stop(ProviderAbiRules.RETRY_DECISION_UNPARSEABLE),
                parsed,
            )
        }
        assertEquals(
            ProviderAbiRules.RetryDecision.Stop(ProviderAbiRules.RETRY_DECISION_UNPARSEABLE),
            ProviderAbiRules.parseRetryDecision(null),
        )
        assertEquals(
            ProviderAbiRules.RetryDecision.Stop(ProviderAbiRules.RETRY_DECISION_UNPARSEABLE),
            ProviderAbiRules.parseRetryDecision(JsonPrimitive("default")),
        )
    }

    @Test
    fun fallbackRetryDecisionMatchesRpcErrorBranches() {
        assertEquals("retry.decision", ProviderAbiRules.RETRY_DECISION_METHOD)
        assertEquals(
            ProviderAbiRules.RetryDecision.Retry(250, "旧建议"),
            ProviderAbiRules.fallbackRetryDecision(501, "unsupported", RetryAdvice(250, "旧建议")),
        )
        assertEquals(
            ProviderAbiRules.RetryDecision.Default,
            ProviderAbiRules.fallbackRetryDecision(501, "unsupported", null),
        )
        assertEquals(
            ProviderAbiRules.RetryDecision.Stop(
                ProviderAbiRules.RETRY_DECISION_UNAVAILABLE_PREFIX + "boom",
            ),
            ProviderAbiRules.fallbackRetryDecision(500, "boom", RetryAdvice(250, "旧建议")),
        )
    }
}