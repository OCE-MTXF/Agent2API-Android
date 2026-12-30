package com.agent2api.core.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ApiKeyStrengthPolicy] 的上游 v3.7.7 对齐测试（JUnit 4，纯 Kotlin，无 Gradle）。
 *
 * 覆盖：
 *  - `validate_custom_key`（api_keys.rs:717-755）的边界、检查顺序与逐字错误文案；
 *  - `is_monotonic_ascii`（:757-765）与 `is_weak_key_body`（:767-813）的全部分支；
 *  - `generate()`（:816-821）的前缀/十六进制/唯一性；
 *  - `constant_time_eq`（access.rs:448-458）的相等/不等/空串/长串；
 *  - `entry_for_key_from`（:693-714）的全量比对（无短路）、跳过不可用、首个命中、
 *    环境变量 Key 语义，以及存量 8 位 Key 读取不被重新校验。
 *
 * 所有测试辅助均以 `aksp` 前缀命名，避免与同包其他暂存文件/测试冲突。
 */
class ApiKeyStrengthPolicyTest {

    // ── 长度边界与 trim ────────────────────────────────────────────

    @Test
    fun validate_enforces_minimum_and_maximum_length_boundaries() {
        assertEquals(AKSP_MSG_MIN, akspMessage("k9x2p-7m4q-8r5t")) // 15
        assertEquals("k9x2p-7m4q-8r5tz", akspValid("k9x2p-7m4q-8r5tz")) // 16

        val max256 = akspMaxLengthKey()
        assertEquals(256, max256.length)
        assertEquals(max256, akspValid(max256)) // 256
        assertEquals(AKSP_MSG_MAX, akspMessage(max256 + "q")) // 257
    }

    @Test
    fun validate_trims_unicode_whitespace_and_returns_trimmed_key() {
        assertEquals("k9x2p-7m4q-8r5tz", akspValid("  k9x2p-7m4q-8r5tz  "))
        // NBSP 属于 Rust White_Space（Kotlin 默认 trim() 不会裁掉，这里必须按上游裁掉）
        assertEquals(
            "k9x2p-7m4q-8r5tz",
            akspValid("\u00A0k9x2p-7m4q-8r5tz\u00A0"),
        )
        // trim 后只剩 15 字符 → 长度错误（证明长度检查在内容检查之前）
        assertEquals(AKSP_MSG_MIN, akspMessage("  k9x2p-7m4q-8r5t  "))
    }

    @Test
    fun validate_length_check_precedes_whitespace_check() {
        assertEquals(AKSP_MSG_MIN, akspMessage("k9x2p 7m4q8r5t")) // 15 字符且含空格
        assertEquals(AKSP_MSG_MAX, akspMessage(" " + akspMaxLengthKey() + "q")) // trim 后 257
    }

    @Test
    fun validate_rejects_interior_whitespace_controls_and_nbsp() {
        assertEquals(AKSP_MSG_WHITESPACE, akspMessage("k9x2p 7m4q 8r5tz"))
        assertEquals(AKSP_MSG_WHITESPACE, akspMessage("k9x2p\n7m4q-8r5tz"))
        assertEquals(AKSP_MSG_WHITESPACE, akspMessage("k9x2p\u007F7m4q-8r5tz"))
        assertEquals(AKSP_MSG_WHITESPACE, akspMessage("k9x2p\u00007m4q-8r5tz"))
        // Unicode NBSP 在内部：按 Rust White_Space 必须拒绝
        assertEquals(AKSP_MSG_WHITESPACE, akspMessage("k9x2p\u00A07m4q-8r5tz"))
    }

    // ── 前缀 stripping ────────────────────────────────────────────

    @Test
    fun validate_strips_exactly_one_known_prefix_in_upstream_order() {
        // 最长前缀 sk-a2a- 先匹配：剥掉后 body 是 password+数字 → 弱口令
        assertEquals(AKSP_MSG_WEAK, akspMessage("sk-a2a-password12345678"))
        // sk-proj- 必须先于 sk-：否则 body 变成 proj-password...，不会被判弱
        assertEquals(AKSP_MSG_WEAK, akspMessage("sk-proj-password12345678"))
        assertEquals(AKSP_MSG_WEAK, akspMessage("bearer-password12345678"))
        assertEquals(AKSP_MSG_WEAK, akspMessage("token-password12345678"))
        assertEquals(AKSP_MSG_WEAK, akspMessage("api-12345678901234"))
        // 只剥一个：剥掉首层 sk- 后 body 以 "sk-" 开头，不再二次剥离
        assertEquals("sk-sk-password12345678", akspValid("sk-sk-password12345678"))
    }

    // ── 有效字符/不同字符/单调/弱口令/重复单元 ─────────────────────

    @Test
    fun validate_rejects_too_few_effective_characters() {
        assertEquals(AKSP_MSG_FEW, akspMessage("-".repeat(16))) // 去分隔符后 0 个
        assertEquals(AKSP_MSG_FEW, akspMessage("-".repeat(15) + "a")) // 去分隔符后 1 个
    }

    @Test
    fun validate_rejects_fewer_than_four_distinct_characters() {
        assertEquals(AKSP_MSG_DISTINCT, akspMessage("aaaaaaaaaaaaaaaaab"))
        // 不同字符检查先于重复单元检查：testtesttesttest 只有 3 种字符
        assertEquals(AKSP_MSG_DISTINCT, akspMessage("testtesttesttest"))
        assertEquals(AKSP_MSG_DISTINCT, akspMessage("sk-keykeykeykeykey"))
    }

    @Test
    fun validate_rejects_monotonic_ascii_runs() {
        assertEquals(AKSP_MSG_MONOTONIC, akspMessage("ABCDEFGHIJKLMNOP"))
        assertEquals(AKSP_MSG_MONOTONIC, akspMessage("ZYXWVUTSRQPONMLK"))
        assertEquals(AKSP_MSG_MONOTONIC, akspMessage("sk-abcdefghijklmnop"))
    }

    @Test
    fun validate_rejects_weak_words_with_digit_suffix() {
        assertEquals(AKSP_MSG_WEAK, akspMessage("password12345678"))
        assertEquals(AKSP_MSG_WEAK, akspMessage("sk-admin-20260101"))
        assertEquals(AKSP_MSG_WEAK, akspMessage("sk-a2a-1234567890123456"))
        assertEquals(AKSP_MSG_WEAK, akspMessage("secret123456789012"))
        assertEquals(AKSP_MSG_WEAK, akspMessage("changeme7777777777"))
    }

    @Test
    fun validate_rejects_weak_words_with_repeated_character_tail() {
        assertEquals(AKSP_MSG_WEAK, akspMessage("sk-admin-aaaaaaaaaaaa"))
        assertEquals(AKSP_MSG_WEAK, akspMessage("adminxxxxxxxxxxxx"))
    }

    @Test
    fun validate_rejects_repeated_units_at_or_below_24_bytes() {
        assertEquals(AKSP_MSG_WEAK, akspMessage("demo".repeat(4))) // 16
        assertEquals(AKSP_MSG_WEAK, akspMessage("demo".repeat(6))) // 24
        assertEquals(AKSP_MSG_WEAK, akspMessage("abcd".repeat(4)))
        assertEquals(AKSP_MSG_WEAK, akspMessage("0123".repeat(4)))
    }

    @Test
    fun validate_does_not_apply_repeated_unit_rule_above_24_bytes() {
        // 上游只在 compact.len() <= 24 时检查重复单元；28 字符的 demo*7 通过校验
        val accepted = "demo".repeat(7)
        assertEquals(28, accepted.length)
        assertEquals(accepted, akspValid(accepted))
    }

    // ── 上游样例、Unicode 计数、存量 Key 读取 ────────────────────

    @Test
    fun validate_accepts_upstream_valid_samples() {
        assertEquals("sk-scope-group-only-01", akspValid("sk-scope-group-only-01"))
        assertEquals("my-prod-key-9x2p-7m4q", akspValid("my-prod-key-9x2p-7m4q"))
    }

    @Test
    fun validate_counts_unicode_scalars_like_rust_chars_count() {
        // 8 个 emoji = 8 个码点（UTF-16 长度 16），按上游 chars().count() 应报最小长度
        assertEquals(AKSP_MSG_MIN, akspMessage("\uD83D\uDE00".repeat(8)))
        val cjk = "密钥甲乙丙丁戊己庚辛壬癸子丑寅卯"
        assertEquals(16, cjk.codePointCount(0, cjk.length))
        assertEquals(cjk, akspValid(cjk))
    }

    @Test
    fun legacy_eight_char_key_is_not_revalidated_on_read_path() {
        assertEquals(AKSP_MSG_MIN, akspMessage("legacy-8"))
        val entries = listOf(AkspEntry("legacy", "legacy-8"))
        val matched = ApiKeyStrengthPolicy.entryForKey(
            entries = entries,
            presented = "legacy-8",
            keyOf = { it.key },
            isUsable = { it.enabled },
        )
        assertEquals("legacy", matched?.id)
    }

    // ── 生成 ──────────────────────────────────────────────────────

    @Test
    fun generate_produces_prefixed_32_lowercase_hex() {
        val key = ApiKeyStrengthPolicy.generate()
        assertTrue("prefix", key.startsWith("sk-a2a-"))
        assertEquals(39, key.length)
        val hex = key.removePrefix("sk-a2a-")
        assertEquals(32, hex.length)
        assertTrue("lowercase hex only", hex.all { it in '0'..'9' || it in 'a'..'f' })
        assertTrue("generated key must validate", ApiKeyStrengthPolicy.validateCustomKey(key).isSuccess)
    }

    @Test
    fun generate_produces_unique_values() {
        val keys = List(64) { ApiKeyStrengthPolicy.generate() }
        assertEquals(64, keys.toSet().size)
        assertTrue(keys.all { ApiKeyStrengthPolicy.validateCustomKey(it).isSuccess })
    }

    // ── 常量时间相等 ──────────────────────────────────────────────

    @Test
    fun constant_time_equality_accepts_equal_empty_unicode_and_long_inputs() {
        assertTrue(ApiKeyStrengthPolicy.constantTimeEquals("abc", "abc"))
        assertTrue(ApiKeyStrengthPolicy.constantTimeEquals("", ""))
        assertTrue(ApiKeyStrengthPolicy.constantTimeEquals("密钥-1234567890", "密钥-1234567890"))
        val long = "k9x2p".repeat(2000)
        assertTrue(ApiKeyStrengthPolicy.constantTimeEquals(long, long))
        assertTrue(
            ApiKeyStrengthPolicy.constantTimeEquals(
                "sk-a2a-0123456789abcdef".toByteArray(),
                "sk-a2a-0123456789abcdef".toByteArray(),
            ),
        )
    }

    @Test
    fun constant_time_equality_rejects_length_and_content_differences() {
        assertFalse(ApiKeyStrengthPolicy.constantTimeEquals("", "a"))
        assertFalse(ApiKeyStrengthPolicy.constantTimeEquals("abc", "abd"))
        assertFalse(ApiKeyStrengthPolicy.constantTimeEquals("abc", "abc "))
        assertFalse(ApiKeyStrengthPolicy.constantTimeEquals("ABC", "abc"))
        assertFalse(
            ApiKeyStrengthPolicy.constantTimeEquals(
                ByteArray(0),
                "a".toByteArray(),
            ),
        )
        val long = "k9x2p".repeat(2000)
        assertFalse(ApiKeyStrengthPolicy.constantTimeEquals(long, long + "q"))
    }

    // ── 条目匹配（全量扫描、无短路）────────────────────────────────

    @Test
    fun entry_for_key_scans_every_candidate_without_early_return() {
        val entries = List(5) { index -> AkspEntry("k${index + 1}", "sk-entry-${index + 1}-9x2p") }
        var compared = 0
        val matched = ApiKeyStrengthPolicy.entryForKey(
            entries = entries,
            presented = "sk-entry-1-9x2p", // 第一个就命中
            keyOf = { entry -> compared += 1; entry.key },
        )
        assertEquals("k1", matched?.id)
        // 命中后仍比较完全部 5 条：无短路可观测
        assertEquals(5, compared)
    }

    @Test
    fun entry_for_key_skips_unusable_entries_without_comparing_them() {
        val entries = listOf(
            AkspEntry("off", "sk-off-key-9x2p", enabled = false),
            AkspEntry("on", "sk-on-key-7m4q", enabled = true),
        )
        var compared = 0
        val matched = ApiKeyStrengthPolicy.entryForKey(
            entries = entries,
            presented = "sk-on-key-7m4q",
            keyOf = { entry -> compared += 1; entry.key },
            isUsable = { it.enabled },
        )
        assertEquals("on", matched?.id)
        assertEquals(1, compared) // 停用条目未参与比对（上游 continue）

        var disabledCompared = 0
        assertNull(
            ApiKeyStrengthPolicy.entryForKey(
                entries = entries,
                presented = "sk-off-key-9x2p", // 明文对得上，但记录已停用
                keyOf = { entry -> disabledCompared += 1; entry.key },
                isUsable = { it.enabled },
            ),
        )
        assertEquals(1, disabledCompared)
    }

    @Test
    fun entry_for_key_returns_first_match_among_duplicates() {
        val entries = listOf(
            AkspEntry("first", "dup-key-9x2p"),
            AkspEntry("second", "dup-key-9x2p"),
        )
        val matched = ApiKeyStrengthPolicy.entryForKey(
            entries = entries,
            presented = "dup-key-9x2p",
            keyOf = { it.key },
        )
        assertEquals("first", matched?.id)
    }

    @Test
    fun entry_for_key_environment_key_match_returns_null_without_scanning() {
        val entries = listOf(AkspEntry("k1", "sk-real-key-9x2p"))
        var compared = 0
        val matched = ApiKeyStrengthPolicy.entryForKey(
            entries = entries,
            presented = "sk-env-key-12345678",
            keyOf = { entry -> compared += 1; entry.key },
            environmentKey = "sk-env-key-12345678",
        )
        assertNull(matched)
        assertEquals(0, compared)
    }

    @Test
    fun entry_for_key_environment_key_mismatch_scans_normally() {
        val entries = listOf(AkspEntry("k1", "sk-real-key-9x2p"))
        var compared = 0
        val matched = ApiKeyStrengthPolicy.entryForKey(
            entries = entries,
            presented = "sk-real-key-9x2p",
            keyOf = { entry -> compared += 1; entry.key },
            environmentKey = "sk-env-key-12345678",
        )
        assertEquals("k1", matched?.id)
        assertEquals(1, compared)
    }

    @Test
    fun generic_first_match_also_scans_the_whole_candidate_list() {
        val candidates = listOf("alpha", "beta", "gamma")
        var compared = 0
        val matched = ApiKeyStrengthPolicy.firstConstantTimeMatch(
            candidates = candidates,
            presented = "alpha",
            keyOf = { candidate -> compared += 1; candidate },
        )
        assertEquals("alpha", matched)
        assertEquals(3, compared)
    }

    // ── 辅助（全部 aksp 前缀）─────────────────────────────────────

    private fun akspMessage(raw: String): String {
        val result = ApiKeyStrengthPolicy.validateCustomKey(raw)
        assertTrue("expected rejection: ${akspLabel(raw)}", result.isFailure)
        return result.exceptionOrNull()?.message ?: ""
    }

    private fun akspValid(raw: String): String {
        val result = ApiKeyStrengthPolicy.validateCustomKey(raw)
        assertTrue(
            "expected acceptance: ${akspLabel(raw)} -> ${result.exceptionOrNull()?.message}",
            result.isSuccess,
        )
        return result.getOrThrow()
    }

    private fun akspLabel(raw: String): String =
        raw.replace("\n", "\\n").replace("\u0000", "\\0").take(48)

    /** 256 字符、合法且非弱口令的 Key（用于上界测试）。 */
    private fun akspMaxLengthKey(): String = "a9Z3q7".repeat(42) + "a9Z3"

    private data class AkspEntry(
        val id: String,
        val key: String,
        val enabled: Boolean = true,
    )

    private companion object {
        private const val AKSP_MSG_MIN = "API Key 至少需要 16 个字符"
        private const val AKSP_MSG_MAX = "API Key 长度不能超过 256 个字符"
        private const val AKSP_MSG_WHITESPACE = "API Key 不能包含空白或控制字符"
        private const val AKSP_MSG_FEW = "API Key 有效字符过少，请使用更强的随机字符串"
        private const val AKSP_MSG_DISTINCT = "API Key 字符过于单一，请至少包含 4 种不同字符"
        private const val AKSP_MSG_MONOTONIC = "API Key 不能是连续递增或递减序列"
        private const val AKSP_MSG_WEAK = "API Key 过于常见或容易被猜测，请改用更强的随机字符串或留空自动生成"
    }
}