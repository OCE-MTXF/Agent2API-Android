package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 独立复核：`ReasoningRules.kt` 相对上游 v3.7.6 `core/model_rules/reasoning.rs` 的边界行为。
 *
 * 现有 `ReasoningRulesTest.kt` 已覆盖：上游 `conflict_tests` 全量、普通 Unicode 空白
 * （U+00A0/U+202F/U+3000/U+2007）、码点长度 32/33、ASCII-only 折叠、`read_client_level`
 * 的键优先级/非字符串跳过/根键非法字符串截断、非对象开关回退、`extra_body` 优先级、
 * 空壳清理、`effort` 顶层键不触发冲突等。这里只补它**没有**钉住、且能区分实现是否
 * 真的对齐 Rust `str::trim()`（Unicode `White_Space`）的边界：
 *
 * 1. Rust `White_Space` 含 U+0085（NEL）、**不含** U+001C–U+001F；Kotlin/Java 的
 *    `String.trim()` 恰好相反（U+001C–U+001F 当空白，U+0085 不当）。现有测试只用了
 *    两者都当空白的字符，无法区分 `trimRustWhitespace` 是否被正确使用。
 * 2. `read_client_level` 中嵌套 `reasoning.effort` 归一失败（超长/空白）时继续尝试
 *    `thinking`（上游 `reasoning.rs:232-238`）；而根键 `reasoning_effort` 的字符串归一
 *    失败会立即返回 None（`reasoning.rs:229`）。此外 `read_client_level` 只读顶层键，
 *    不读 `extra_body`（`reasoning.rs:227-229`）。
 * 3. 冲突判断只认 `reasoning_effort` / `reasoningEffort` / `reasoning`（字符串或
 *    `reasoning.effort`），`effort` 即使在 `extra_body` 里且已存在关闭开关也不触发冲突
 *    （`reasoning.rs:279-296`）。
 *
 * 说明：当前 `ReasoningRules` 已自带 `trimRustWhitespace`，以下测试预期全部通过；
 * 若哪天有人把归一改回 Kotlin 默认 `trim()`，第 1、2 组会立即变红。
 */
class ReasoningRulesReviewTest {

    private fun json(raw: String): JsonObject =
        Json.parseToJsonElement(raw.trimIndent()) as JsonObject

    /**
     * 上游 `reasoning.rs::normalize`（L133-139）用 `value.trim()`，`is_thinking_off`
     * （L149-152）与 `effort_rank`（L164-172）也先 `trim()`，均是 Rust 的 `White_Space`。
     */
    @Test
    fun normalizeRankingAndOffCheckUseRustWhiteSpaceSet() {
        // U+0085 NEL：Rust 当空白（应去掉）；Kotlin 默认 trim 不认，会原样留下。
        assertEquals("high", ReasoningRules.normalize("\u0085high\u0085"))
        assertTrue(ReasoningRules.isThinkingOff("\u0085OFF\u0085"))
        assertEquals(3, ReasoningRules.effortRank("\u0085HIGH\u0085"))

        // U+001C..U+001F：Rust 不当空白（应保留）；Kotlin 默认 trim 会误删。
        assertEquals("\u001Chigh\u001C", ReasoningRules.normalize("\u001Chigh\u001C"))
        assertEquals("\u001C\u001F", ReasoningRules.normalize("\u001C\u001F"))
        assertFalse(ReasoningRules.isThinkingOff("\u001Coff\u001C"))
        assertNull(ReasoningRules.effortRank("\u001Chigh\u001C"))

        // 都由 Rust 当空白的 C0 分隔符 + 真空白混在一起时，U+001C..U+001F 仍应保留。
        assertEquals("\u001C \u001F", ReasoningRules.normalize("\u0085\u001C \u001F\u0085"))
        assertNull(ReasoningRules.normalize("\u0085\u202F"))
    }

    /**
     * 冲突路径同样依赖 Rust 空白语义：
     * - `parse_thinking_switch_object`（L246-262）先 `trim()` 再 ASCII 忽略大小写比较；
     * - `is_conflicting_effort_str`（L271-277）经 `is_thinking_off(level)` 判断 off/none。
     */
    @Test
    fun thinkingSwitchAndConflictClassificationUseRustWhiteSpaceSet() {
        // U+0085 包裹的 disabled 应被识别为关闭开关 -> 非关闭档位 high 冲突被移除。
        val nelDisabled = json(
            """{"thinking":{"type":"\u0085disabled\u0085"},"reasoning_effort":"high"}""",
        )
        val nelDisabledResult = ReasoningRules.normalizeConflictingThinkingEffort(nelDisabled)
        assertEquals(
            json("""{"thinking":{"type":"\u0085disabled\u0085"}}"""),
            nelDisabledResult?.value,
        )
        assertEquals(
            ReasoningRules.REASON_THINKING_DISABLED_CONFLICT,
            nelDisabledResult?.reason,
        )

        // U+001C 包裹的 disabled 不是合法开关值（Rust 不 trim 它）：
        // 回退 enable_thinking=true -> off 冲突被移除，keep 的 type 保持原样。
        val fsDisabled = json(
            """{"thinking":{"type":"\u001Cdisabled\u001C"},"enable_thinking":true,"reasoning_effort":"off"}""",
        )
        val fsDisabledResult = ReasoningRules.normalizeConflictingThinkingEffort(fsDisabled)
        assertEquals(
            json("""{"thinking":{"type":"\u001Cdisabled\u001C"},"enable_thinking":true}"""),
            fsDisabledResult?.value,
        )
        assertEquals(
            ReasoningRules.REASON_THINKING_ENABLED_CONFLICT,
            fsDisabledResult?.reason,
        )

        // 关闭开关 + NEL 包裹的 off：off 一致，完全不改。
        assertNull(
            ReasoningRules.normalizeConflictingThinkingEffort(
                json("""{"thinking":{"type":"disabled"},"reasoning_effort":"\u0085off\u0085"}"""),
            ),
        )

        // 关闭开关 + U+001C 包裹的 off：不是 off（Rust 不 trim），按自定义档位冲突移除。
        val fsOff = ReasoningRules.normalizeConflictingThinkingEffort(
            json("""{"thinking":{"type":"disabled"},"reasoning_effort":"\u001Coff\u001C"}"""),
        )
        assertEquals(
            json("""{"thinking":{"type":"disabled"}}"""),
            fsOff?.value,
        )
        assertEquals(ReasoningRules.REASON_THINKING_DISABLED_CONFLICT, fsOff?.reason)
    }

    /**
     * 上游 `read_client_level`（L226-244）：
     * - 顶层 `reasoning_effort`/`reasoningEffort`/`effort`/字符串 `reasoning` 一旦是字符串，
     *   直接 `return normalize(text)`，非法即 None，不再看后面；
     * - 但 `reasoning` 是对象时，`reasoning.effort` 归一失败只是继续循环（看 `thinking`）。
     * 现有测试只验证了“根键超长截断”和“嵌套空串回退”，这里补“嵌套超长回退”和
     * “`extra_body` 不参与客户端档位读取”。
     */
    @Test
    fun readClientLevelSkipsOverlongNestedEffortAndIgnoresExtraBody() {
        assertEquals(
            "low",
            ReasoningRules.readClientLevel(
                json("""{"reasoning":{"effort":"${"x".repeat(33)}"},"thinking":" low "}"""),
            ),
        )
        assertEquals(
            "low",
            ReasoningRules.readClientLevel(
                json("""{"extra_body":{"reasoning_effort":"high"},"thinking":" low "}"""),
            ),
        )
        assertEquals(
            "low",
            ReasoningRules.readClientLevel(
                json("""{"extra_body":{"reasoning":{"effort":"high"}},"thinking":"low"}"""),
            ),
        )
    }

    /**
     * 上游 `scope_has_conflicting_effort`（L279-296）的冲突键集合不含 `effort`：
     * 即使 `extra_body` 里同时有 `effort: "high"` 和已生效的关闭开关，也不触发冲突清理。
     * 现有测试只验证了顶层 `effort` + `enable_thinking=false`，没有覆盖 `extra_body` 内。
     */
    @Test
    fun effortInsideExtraBodyIsNotAConflictTrigger() {
        assertNull(
            ReasoningRules.normalizeConflictingThinkingEffort(
                json("""{"extra_body":{"thinking":{"type":"disabled"},"effort":"high"}}"""),
            ),
        )
        assertNull(
            ReasoningRules.normalizeConflictingThinkingEffort(
                json("""{"enable_thinking":false,"extra_body":{"effort":"high"}}"""),
            ),
        )
    }
}
