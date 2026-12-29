package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `ReasoningRules` 与上游 v3.7.6 `model_rules/reasoning.rs` 的纯规则对照测试。
 *
 * 上游 `conflict_tests`（reasoning.rs:370-496）已逐条移植；另补充码点长度、Unicode 空白、
 * 清空请求控制、档位链读取与「只认字符串档位 / JSON 布尔开关」等边界用例。
 */
class ReasoningRulesTest {

    private fun json(text: String) = Json.parseToJsonElement(text.trimIndent()) as JsonObject

    @Test
    fun reasoningLevelsAndNormalizeFollowUpstream() {
        assertEquals(
            listOf("off", "none", "minimal", "low", "medium", "high", "xhigh", "max"),
            ReasoningRules.REASONING_LEVELS,
        )
        assertEquals("high", ReasoningRules.normalize(" high "))
        assertEquals("high", ReasoningRules.normalize("\u00A0\u202Fhigh\u3000\t"))
        assertEquals("custom-thinking-budget", ReasoningRules.normalize(" custom-thinking-budget "))
        assertNull(ReasoningRules.normalize("   "))
        assertNull(ReasoningRules.normalize("\u00A0\t\u2007\u202F"))
        assertEquals("x".repeat(32), ReasoningRules.normalize("x".repeat(32)))
        assertNull(ReasoningRules.normalize("x".repeat(33)))
        // 32 个 Unicode 码点（UTF-16 长度 64）合法；33 个码点超限。Rust chars().count() 同口径。
        assertEquals("\uD83D\uDE00".repeat(32), ReasoningRules.normalize("\uD83D\uDE00".repeat(32)))
        assertNull(ReasoningRules.normalize("\uD83D\uDE00".repeat(33)))
        assertNull(ReasoningRules.normalize(""))
        assertEquals(32, ReasoningRules.normalize("\uD83D\uDE00".repeat(32))!!.codePointCount(0, 64))
    }

    @Test
    fun isThinkingOffIgnoresCaseAndWhitespace() {
        assertTrue(ReasoningRules.isThinkingOff(" OFF "))
        assertTrue(ReasoningRules.isThinkingOff("none"))
        assertTrue(ReasoningRules.isThinkingOff("\u00A0NONE\u202F"))
        assertFalse(ReasoningRules.isThinkingOff("high"))
        assertFalse(ReasoningRules.isThinkingOff("of"))
        assertFalse(ReasoningRules.isThinkingOff(""))
        assertFalse(ReasoningRules.isThinkingOff("nonee"))
    }

    @Test
    fun effortRankUsesPositiveLevelsOnly() {
        val expected = listOf("minimal", "low", "medium", "high", "xhigh", "max")
        expected.forEachIndexed { index, level ->
            assertEquals(index, ReasoningRules.effortRank(level))
            assertEquals(index, ReasoningRules.effortRank("  ${level.uppercase()} \t"))
        }
        assertEquals(0, ReasoningRules.effortRank("\u00A0Minimal\u3000"))
        assertEquals(5, ReasoningRules.effortRank(" max "))
        assertNull(ReasoningRules.effortRank("off"))
        assertNull(ReasoningRules.effortRank("none"))
        assertNull(ReasoningRules.effortRank("custom"))
        assertNull(ReasoningRules.effortRank(""))
        assertNull(ReasoningRules.effortRank("   "))
    }

    @Test
    fun caseFoldingIsAsciiOnlyLikeRustEqIgnoreAsciiCase() {
        // Kotlin/Java 的 Unicode 折叠会把 ı→I、ſ→S；Rust eq_ignore_ascii_case 不会。
        assertNull(ReasoningRules.effortRank("m\u0131n\u0131mal"))
        assertNull(ReasoningRules.effortRank("h\u0131gh"))
        // 土耳其语 İ (U+0130) 同样不折叠：Java toLowerCase(İ) 会得到 "i̇"，Rust 不会。
        assertNull(ReasoningRules.effortRank("M\u0130NIMAL"))
        val unicodeFoldedSwitch = json(
            """{"thinking": {"type": "di\u017Fabled"}, "enable_thinking": true, "reasoning_effort": "high"}""",
        )
        // thinking.type 不算 disabled，回退到 enable_thinking=true；high 不冲突。
        assertNull(ReasoningRules.normalizeConflictingThinkingEffort(unicodeFoldedSwitch))
    }

    @Test
    fun clearReasoningControlsRemovesRootAndNestedControlsOnly() {
        val body = json(
            """
            {
              "model": "deepseek-v4.1-flash",
              "reasoning_effort": "high",
              "reasoningEffort": "low",
              "effort": "max",
              "reasoning": {"effort": "high"},
              "thinking": {"type": "enabled"},
              "enable_thinking": true,
              "thinking_budget": 4096,
              "chat_mode": "reasoner",
              "output_config": {"effort": "high", "format": "json"},
              "extra_body": {
                "reasoning_effort": "high",
                "reasoningEffort": "low",
                "reasoning": {"effort": "high"},
                "thinking": {"type": "enabled"},
                "enable_thinking": true,
                "thinking_budget": 1024,
                "effort": "keep-nested-effort",
                "chat_mode": "keep-nested-chat-mode",
                "keep": 1
              },
              "messages": [{"role": "user", "content": "hi"}],
              "tools": [{"type": "function", "function": {"name": "f", "parameters": {}}}],
              "response_format": {"type": "json_object"}
            }
            """,
        )
        val original = json(body.toString())
        val cleaned = ReasoningRules.clearReasoningControls(body)
        val expected = json(
            """
            {
              "model": "deepseek-v4.1-flash",
              "output_config": {"format": "json"},
              "extra_body": {"effort": "keep-nested-effort", "chat_mode": "keep-nested-chat-mode", "keep": 1},
              "messages": [{"role": "user", "content": "hi"}],
              "tools": [{"type": "function", "function": {"name": "f", "parameters": {}}}],
              "response_format": {"type": "json_object"}
            }
            """,
        )
        assertEquals(expected, cleaned)
        assertEquals(original, body)
    }

    @Test
    fun clearReasoningControlsRemovesEmptyShellsAndPreservesNonObjectShells() {
        val shells = json(
            """
            {
              "model": "m",
              "reasoning_effort": "high",
              "output_config": {"effort": "high"},
              "extra_body": {"reasoning": "high", "thinking": {"type": "enabled"}}
            }
            """,
        )
        assertEquals(json("""{"model": "m"}"""), ReasoningRules.clearReasoningControls(shells))

        val nonObjects = json(
            """
            {
              "model": "m",
              "output_config": "keep",
              "extra_body": ["keep"]
            }
            """,
        )
        assertEquals(nonObjects, ReasoningRules.clearReasoningControls(nonObjects))

        assertEquals(json("{}"), ReasoningRules.clearReasoningControls(json("""{"effort": "high"}""")))
    }

    @Test
    fun readClientLevelFollowsUnionChainAndPriority() {
        val all = json(
            """
            {
              "reasoning_effort": " high ",
              "reasoningEffort": "low",
              "effort": "medium",
              "reasoning": {"effort": "max"},
              "thinking": "minimal"
            }
            """,
        )
        assertEquals("high", ReasoningRules.readClientLevel(all))
        assertEquals(
            "low",
            ReasoningRules.readClientLevel(json("""{"reasoningEffort": "low", "effort": "medium", "reasoning": {"effort": "max"}, "thinking": "minimal"}""")),
        )
        assertEquals(
            "medium",
            ReasoningRules.readClientLevel(json("""{"effort": "medium", "reasoning": {"effort": "max"}, "thinking": "minimal"}""")),
        )
        assertEquals(
            "max",
            ReasoningRules.readClientLevel(json("""{"reasoning": {"effort": " max ", "summary": "auto"}, "thinking": "minimal"}""")),
        )
        assertEquals(
            "minimal",
            ReasoningRules.readClientLevel(json("""{"reasoning": {"summary": "auto"}, "thinking": "minimal"}""")),
        )
        assertEquals("low", ReasoningRules.readClientLevel(json("""{"reasoning": {"effort": ""}, "thinking": "low"}""")))
        assertEquals("low", ReasoningRules.readClientLevel(json("""{"reasoning": 42, "thinking": "low"}""")))
        assertEquals("low", ReasoningRules.readClientLevel(json("""{"reasoning": ["x"], "thinking": "low"}""")))
        assertNull(ReasoningRules.readClientLevel(json("""{"thinking": {"type": "enabled"}}""")))
        assertNull(ReasoningRules.readClientLevel(json("""{"model": "m"}""")))
    }

    @Test
    fun readClientLevelSkipsNonStringsButStopsAtInvalidFirstString() {
        val skipped = json(
            """
            {
              "reasoning_effort": true,
              "reasoningEffort": 125,
              "effort": null,
              "reasoning": {"effort": false},
              "thinking": " max "
            }
            """,
        )
        assertEquals("max", ReasoningRules.readClientLevel(skipped))
        // 字符串值即使归一失败也立即返回 null，不回退到后面的键（与 Rust return normalize 一致）。
        assertNull(ReasoningRules.readClientLevel(json("""{"reasoning_effort": "   ", "effort": "high"}""")))
        assertNull(ReasoningRules.readClientLevel(json("""{"reasoning_effort": "${"x".repeat(33)}", "effort": "high"}""")))
        assertNull(ReasoningRules.readClientLevel(json("""{"reasoning": "", "thinking": "low"}""")))
        assertNull(ReasoningRules.readClientLevel(json("""{"thinking": 123}""")))
    }

    @Test
    fun disabledThinkingDropsNonOffEffort() {
        val body = json(
            """
            {"model": "deepseek-v4.1-flash", "thinking": {"type": "disabled"}, "reasoning_effort": "high"}
            """,
        )
        val original = json(body.toString())
        val normalized = ReasoningRules.normalizeConflictingThinkingEffort(body)
        assertEquals(
            json("""{"model": "deepseek-v4.1-flash", "thinking": {"type": "disabled"}}"""),
            normalized?.value,
        )
        assertEquals(ReasoningRules.REASON_THINKING_DISABLED_CONFLICT, normalized?.reason)
        assertEquals(original, body)
    }

    @Test
    fun extraBodyThinkingAndCamelCaseEffortConflictIsCleaned() {
        val body = json(
            """
            {
              "reasoningEffort": "max",
              "extra_body": {
                "thinking": {"type": "disabled"},
                "reasoning_effort": "low",
                "keep": true
              }
            }
            """,
        )
        val normalized = ReasoningRules.normalizeConflictingThinkingEffort(body)
        assertEquals(
            json("""{"extra_body": {"thinking": {"type": "disabled"}, "keep": true}}"""),
            normalized?.value,
        )
        assertEquals(ReasoningRules.REASON_THINKING_DISABLED_CONFLICT, normalized?.reason)
    }

    @Test
    fun enabledThinkingDropsOffOrNoneEffort() {
        for (level in listOf("off", "none", "OFF", " None ")) {
            val body = json(
                """
                {"thinking": {"type": "enabled"}, "reasoning_effort": "$level"}
                """,
            )
            val normalized = ReasoningRules.normalizeConflictingThinkingEffort(body)
            assertEquals(json("""{"thinking": {"type": "enabled"}}"""), normalized?.value)
            assertEquals(ReasoningRules.REASON_THINKING_ENABLED_CONFLICT, normalized?.reason)
        }
    }

    @Test
    fun enableThinkingBoolAndCaseVariantsConflictAreCleaned() {
        val disabledBool = json(
            """
            {"enable_thinking": false, "reasoning_effort": "HIGH", "reasoning": {"effort": "medium"}}
            """,
        )
        assertEquals(
            json("""{"enable_thinking": false}"""),
            ReasoningRules.normalizeConflictingThinkingEffort(disabledBool)?.value,
        )

        val enabledBool = json(
            """
            {"extra_body": {"enable_thinking": true}, "reasoning": {"effort": "None", "summary": "concise"}}
            """,
        )
        val enabledResult = ReasoningRules.normalizeConflictingThinkingEffort(enabledBool)
        assertEquals(
            json("""{"extra_body": {"enable_thinking": true}, "reasoning": {"summary": "concise"}}"""),
            enabledResult?.value,
        )
        assertEquals(ReasoningRules.REASON_THINKING_ENABLED_CONFLICT, enabledResult?.reason)

        val mixedCase = json(
            """
            {"thinking": {"type": " Disabled "}, "reasoning": "High"}
            """,
        )
        assertEquals(
            json("""{"thinking": {"type": " Disabled "}}"""),
            ReasoningRules.normalizeConflictingThinkingEffort(mixedCase)?.value,
        )

        val enabledCase = json(
            """
            {"thinking": {"type": "ENABLED"}, "reasoning": {"effort": "off"}}
            """,
        )
        val enabledCaseResult = ReasoningRules.normalizeConflictingThinkingEffort(enabledCase)
        assertEquals(json("""{"thinking": {"type": "ENABLED"}}"""), enabledCaseResult?.value)
        assertEquals(ReasoningRules.REASON_THINKING_ENABLED_CONFLICT, enabledCaseResult?.reason)
    }

    @Test
    fun emptyExtraBodyAndReasoningShellsAreRemovedAfterCleanup() {
        val body = json(
            """
            {
              "enable_thinking": false,
              "extra_body": {"reasoning_effort": "high", "reasoning": {"effort": "low"}}
            }
            """,
        )
        assertEquals(
            json("""{"enable_thinking": false}"""),
            ReasoningRules.normalizeConflictingThinkingEffort(body)?.value,
        )
    }

    @Test
    fun consistentOrSingleSidedParamsAreUntouched() {
        for (body in listOf(
            json("""{"thinking": {"type": "disabled"}, "reasoning_effort": "off"}"""),
            json("""{"thinking": {"type": "enabled"}, "reasoning_effort": "max"}"""),
            json("""{"enable_thinking": false, "reasoning": {"effort": "off"}}"""),
            json("""{"enable_thinking": true, "reasoning": {"effort": "high"}}"""),
            json("""{"thinking": {"type": "disabled"}}"""),
            json("""{"enable_thinking": false}"""),
            json("""{"reasoning_effort": "high"}"""),
            json("""{"model": "deepseek-v4.1-flash"}"""),
        )) {
            assertNull(ReasoningRules.normalizeConflictingThinkingEffort(body))
        }
    }

    @Test
    fun unknownEffortValuesAndBudgetFieldsFollowUpstreamConflictRules() {
        // 表外自定义档位不是 off/none：关闭开关时按冲突清理（与 is_thinking_off 口径一致）。
        val customWithDisabled = json(
            """{"thinking": {"type": "disabled"}, "reasoning_effort": "custom-turbo"}""",
        )
        assertEquals(
            json("""{"thinking": {"type": "disabled"}}"""),
            ReasoningRules.normalizeConflictingThinkingEffort(customWithDisabled)?.value,
        )
        // 开启开关时表外档位（非 off/none）不冲突，原样保留。
        assertNull(
            ReasoningRules.normalizeConflictingThinkingEffort(
                json("""{"thinking": {"type": "enabled"}, "reasoning_effort": "custom-turbo"}"""),
            ),
        )

        // thinking_budget / thinking.budget_tokens 不参与冲突判断，也不被清理。
        assertNull(
            ReasoningRules.normalizeConflictingThinkingEffort(
                json("""{"thinking_budget": 4096, "reasoning_effort": "high"}"""),
            ),
        )
        val enabledBudget = json(
            """{"thinking": {"type": "enabled", "budget_tokens": 2048}, "reasoning_effort": "off"}""",
        )
        assertEquals(
            json("""{"thinking": {"type": "enabled", "budget_tokens": 2048}}"""),
            ReasoningRules.normalizeConflictingThinkingEffort(enabledBudget)?.value,
        )

        // 上游冲突档位范围只有 reasoning_effort / reasoningEffort / reasoning：
        // 顶层 `effort`（CatPaw 三键）不参与冲突判断，即使语义冲突也不清理。
        assertNull(
            ReasoningRules.normalizeConflictingThinkingEffort(
                json("""{"enable_thinking": false, "effort": "high"}"""),
            ),
        )

        // reasoning 对象的 effort 为 null（非字符串）不冲突、不清空整个对象。
        val nullEffort = json(
            """
            {"enable_thinking": false, "reasoning_effort": "high", "reasoning": {"effort": null, "summary": "auto"}}
            """,
        )
        assertEquals(
            json("""{"enable_thinking": false, "reasoning": {"effort": null, "summary": "auto"}}"""),
            ReasoningRules.normalizeConflictingThinkingEffort(nullEffort)?.value,
        )
    }

    @Test
    fun nonObjectSwitchFieldsFallBackToRootSwitchLikeRustGet() {
        // thinking 不是对象（字符串形态）时不算开关；回退 enable_thinking 布尔，
        // 非 JSON 布尔的开关字段原样保留。
        val stringThinking = json(
            """{"thinking": "disabled", "enable_thinking": false, "reasoning_effort": "high"}""",
        )
        assertEquals(
            json("""{"thinking": "disabled", "enable_thinking": false}"""),
            ReasoningRules.normalizeConflictingThinkingEffort(stringThinking)?.value,
        )

        // thinking.type 非 JSON 字符串（布尔）同样不算开关，回退 enable_thinking。
        val boolType = json(
            """{"thinking": {"type": true}, "enable_thinking": false, "reasoning_effort": "high"}""",
        )
        assertEquals(
            json("""{"thinking": {"type": true}, "enable_thinking": false}"""),
            ReasoningRules.normalizeConflictingThinkingEffort(boolType)?.value,
        )

        // extra_body 不是对象（数组形态）时不算开关来源，回退顶层开关；原值保留。
        val arrayExtraBody = json(
            """{"enable_thinking": false, "reasoning_effort": "high", "extra_body": ["keep"]}""",
        )
        assertEquals(
            json("""{"enable_thinking": false, "extra_body": ["keep"]}"""),
            ReasoningRules.normalizeConflictingThinkingEffort(arrayExtraBody)?.value,
        )
    }

    @Test
    fun thinkingSwitchTakesPrecedenceOverEnableThinkingFlag() {
        val body = json(
            """
            {"thinking": {"type": "enabled"}, "enable_thinking": false, "reasoning_effort": "off", "extra_body": {"reasoning_effort": "none"}}
            """,
        )
        // thinking.type 优先（先于 enable_thinking）；开启思考时 off/none 档位都冲突并被移除。
        val normalized = ReasoningRules.normalizeConflictingThinkingEffort(body)
        assertEquals(
            json("""{"thinking": {"type": "enabled"}, "enable_thinking": false}"""),
            normalized?.value,
        )
        assertEquals(ReasoningRules.REASON_THINKING_ENABLED_CONFLICT, normalized?.reason)
    }

    @Test
    fun extraBodySwitchTakesPrecedenceAndUnknownThinkingTypeFallsBack() {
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
        // extra_body 开关优先于顶层；它以 disabled 为准，因此 high/max 都冲突被移除。
        val normalized = ReasoningRules.normalizeConflictingThinkingEffort(body)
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
            normalized?.value,
        )
        assertEquals(ReasoningRules.REASON_THINKING_DISABLED_CONFLICT, normalized?.reason)

        // 同一对象里 thinking.type 不可识别时回退 enable_thinking 布尔。
        val fallback = json(
            """
            {"thinking": {"type": "auto"}, "enable_thinking": false, "reasoning_effort": "high"}
            """,
        )
        val fallbackResult = ReasoningRules.normalizeConflictingThinkingEffort(fallback)
        assertEquals(
            json("""{"thinking": {"type": "auto"}, "enable_thinking": false}"""),
            fallbackResult?.value,
        )
        assertEquals(ReasoningRules.REASON_THINKING_DISABLED_CONFLICT, fallbackResult?.reason)

        // 嵌套对象没有开关时回退顶层开关。
        val outer = json(
            """
            {"enable_thinking": true, "reasoning_effort": "off", "extra_body": {"keep": 1}}
            """,
        )
        assertEquals(
            json("""{"enable_thinking": true, "extra_body": {"keep": 1}}"""),
            ReasoningRules.normalizeConflictingThinkingEffort(outer)?.value,
        )
    }

    @Test
    fun onlyStringLevelsAndJsonBooleanSwitchesCount() {
        for (body in listOf(
            json("""{"enable_thinking": false, "reasoning_effort": 3}"""),
            json("""{"enable_thinking": false, "reasoning_effort": false}"""),
            json("""{"enable_thinking": false, "reasoning_effort": null}"""),
            json("""{"enable_thinking": false, "reasoning": 5}"""),
            json("""{"enable_thinking": false, "reasoning": {"effort": false}}"""),
            json("""{"enable_thinking": "false", "reasoning_effort": "high"}"""),
            json("""{"enable_thinking": 0, "reasoning_effort": "high"}"""),
            json("""{"thinking": {"type": 1}, "enable_thinking": "false", "reasoning_effort": "high"}"""),
        )) {
            assertNull(ReasoningRules.normalizeConflictingThinkingEffort(body))
        }
    }

    @Test
    fun conflictCleansBothScopesKeepsUnrelatedFieldsAndSummary() {
        val body = json(
            """
            {
              "model": "m",
              "thinking": {"type": "disabled", "budget_tokens": 1024},
              "reasoning_effort": "high",
              "reasoning": {"effort": "HIGH", "summary": "auto"},
              "extra_body": {
                "reasoning_effort": "low",
                "reasoningEffort": "max",
                "reasoning": {"effort": "low", "summary": "concise"},
                "thinking": {"type": "disabled", "keep": true},
                "keep": {"nested": [1, 2]}
              },
              "messages": [{"role": "user", "content": [{"type": "text", "text": "hi"}]}]
            }
            """,
        )
        val before = json(body.toString())
        val result = ReasoningRules.normalizeConflictingThinkingEffort(body)
        val expected = json(
            """
            {
              "model": "m",
              "thinking": {"type": "disabled", "budget_tokens": 1024},
              "reasoning": {"summary": "auto"},
              "extra_body": {
                "reasoning": {"summary": "concise"},
                "thinking": {"type": "disabled", "keep": true},
                "keep": {"nested": [1, 2]}
              },
              "messages": [{"role": "user", "content": [{"type": "text", "text": "hi"}]}]
            }
            """,
        )
        assertEquals(expected, result?.value)
        assertEquals(ReasoningRules.REASON_THINKING_DISABLED_CONFLICT, result?.reason)
        assertEquals(before, body)
    }

    @Test
    fun conflictRemovesEmptyReasoningShellsWithoutTouchingNonStringReasoning() {
        val strShell = json(
            """
            {"enable_thinking": false, "reasoning": "high", "reasoningEffort": "max"}
            """,
        )
        assertEquals(
            json("""{"enable_thinking": false}"""),
            ReasoningRules.normalizeConflictingThinkingEffort(strShell)?.value,
        )

        val objectShell = json(
            """
            {"enable_thinking": false, "reasoning": {"effort": "high"}}
            """,
        )
        assertEquals(
            json("""{"enable_thinking": false}"""),
            ReasoningRules.normalizeConflictingThinkingEffort(objectShell)?.value,
        )

        // 非字符串 reasoning 不参与冲突判断也不被清理。
        for (body in listOf(
            json("""{"enable_thinking": false, "reasoning": 7}"""),
            json("""{"enable_thinking": false, "reasoning": {"summary": "auto", "effort": 3}}"""),
            json("""{"thinking": {"type": "disabled"}, "reasoning": {"summary": "auto"}}"""),
        )) {
            assertNull(ReasoningRules.normalizeConflictingThinkingEffort(body))
        }
    }
}
