package com.agent2api.core

import com.agent2api.core.SafeEntryPolicy.EntryNavigation
import com.agent2api.core.SafeEntryPolicy.EntryPathResult
import com.agent2api.core.SafeEntryPolicy.EntrySnapshot
import com.agent2api.core.SafeEntryPolicy.PathField
import com.agent2api.core.SafeEntryPolicy.SafeEntrySettings
import com.agent2api.core.SafeEntryPolicy.UpdatePlan
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SafeEntryPolicy 的独立 JUnit4 单测（不依赖 Android / Gradle / Robolectric）。
 *
 * 固定测试向量：
 * - secret = test-safe-entry-secret-0123456789abcdef
 * - 路径 secret-8a3f9c → token 3634b082f73fa5d55501cd193cf59c544713ed1f481fdfa914e597669087076b
 * - 路径 new-entry-7788 → token 743cb45c49d7b64165062e3dc4b42ac7794325c6460a2d5b1fb74208baefcac4
 * - 路径 env-secret-99 → token d884bdaee4738206a60fe86574a27462f9d58884833d880840869923dfd59d64
 */
class SafeEntryPolicyTest {

    private val secret = "test-safe-entry-secret-0123456789abcdef"
    private val path = "secret-8a3f9c"
    private val token = "3634b082f73fa5d55501cd193cf59c544713ed1f481fdfa914e597669087076b"
    private val newPath = "new-entry-7788"
    private val newToken = "743cb45c49d7b64165062e3dc4b42ac7794325c6460a2d5b1fb74208baefcac4"
    private val envPath = "env-secret-99"
    private val envToken = "d884bdaee4738206a60fe86574a27462f9d58884833d880840869923dfd59d64"
    private val emptySecretToken = "30c75ba78093073b897f83afe1a68bcf76afd39ac49202c0037f69c570a4d50e"

    private fun invalidReason(result: EntryPathResult): String {
        assertTrue("expected Invalid but got $result", result is EntryPathResult.Invalid)
        return (result as EntryPathResult.Invalid).reason
    }

    private fun validPath(result: EntryPathResult): String {
        assertTrue("expected Valid but got $result", result is EntryPathResult.Valid)
        return (result as EntryPathResult.Valid).path
    }

    private fun rejectedReason(plan: UpdatePlan): String {
        assertTrue("expected Rejected but got $plan", plan is UpdatePlan.Rejected)
        return (plan as UpdatePlan.Rejected).reason
    }

    private fun applied(plan: UpdatePlan): UpdatePlan.Applied {
        assertTrue("expected Applied but got $plan", plan is UpdatePlan.Applied)
        return plan as UpdatePlan.Applied
    }

    private data class NavigationCase(
        val navigation: EntryNavigation,
        val loggedIn: Boolean,
        val next: String?,
        val view: String?,
        val expected: String,
    )

    // ── access.rs：SHA-256 与常量时间比较 ──────────────────────────────────────────

    @Test
    fun sha256Hex_matchesReferenceVectors() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            SafeEntryPolicy.sha256Hex("abc"),
        )
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            SafeEntryPolicy.sha256Hex(""),
        )
        val hex = SafeEntryPolicy.sha256Hex(secret)
        assertEquals(64, hex.length)
        assertTrue(hex.all { it in '0'..'9' || it in 'a'..'f' })
        // 独立 .NET SHA256 向量：UTF-8 输入（"中文" 6 字节）而非 UTF-16 code unit。
        assertEquals(
            "72726d8818f693066ceb69afa364218b692e62ea92b385782363780f47529c21",
            SafeEntryPolicy.sha256Hex("中文"),
        )
        assertEquals(
            "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824",
            SafeEntryPolicy.sha256Hex("hello"),
        )
    }

    @Test
    fun constantTimeEq_matchesStringsAndBytes() {
        assertTrue(SafeEntryPolicy.constantTimeEq(token, token))
        assertTrue(SafeEntryPolicy.constantTimeEq(token.toByteArray(Charsets.UTF_8), token.toByteArray(Charsets.UTF_8)))
        assertFalse(SafeEntryPolicy.constantTimeEq(token, token.dropLast(1) + "c"))
        assertFalse(SafeEntryPolicy.constantTimeEq(token, token + "0"))
        assertFalse(SafeEntryPolicy.constantTimeEq("", "0"))
        assertTrue(SafeEntryPolicy.constantTimeEq("", ""))
        assertTrue(SafeEntryPolicy.constantTimeEq(byteArrayOf(1, 2, 3), byteArrayOf(1, 2, 3).copyOf()))
        assertFalse(SafeEntryPolicy.constantTimeEq(byteArrayOf(1, 2, 3), byteArrayOf(1, 2, 4)))
        assertFalse(SafeEntryPolicy.constantTimeEq(byteArrayOf(1, 2, 3), byteArrayOf(1, 2)))
        assertTrue(SafeEntryPolicy.constantTimeEq("中文", "中文"))
        assertFalse(SafeEntryPolicy.constantTimeEq("中文", "中文!"))
    }

    // ── 环境变量禁用标志 ─────────────────────────────────────────────────────────

    @Test
    fun envDisableFlag_acceptsOnlyTruthyWords() {
        for (raw in listOf("1", "true", "on", " TRUE ", "On", "\t1\n", "true\r")) {
            assertTrue("expected disabled for [$raw]", SafeEntryPolicy.envDisableFlag(raw))
        }
        for (raw in listOf(null, "", "   ", "0", "false", "off", "OFF", "yes", "enabled", "2", "true1", "on!")) {
            assertFalse("expected not disabled for [$raw]", SafeEntryPolicy.envDisableFlag(raw))
        }
    }

    // ── 路径规范化（safe_entry.rs normalize_entry_path）──────────────────────────

    @Test
    fun normalize_trimsOuterWhitespaceAndSlashesPreservingCase() {
        assertEquals("My_Entry-2026", validPath(SafeEntryPolicy.normalizeEntryPath(" /My_Entry-2026/ ")))
        assertEquals("abc123", validPath(SafeEntryPolicy.normalizeEntryPath("///abc123///")))
        assertEquals("abc123", validPath(SafeEntryPolicy.normalizeEntryPath("\t/abc123\t")))
        assertEquals("AbCdEf", validPath(SafeEntryPolicy.normalizeEntryPath("AbCdEf")))
        assertEquals("aB3-_9z", validPath(SafeEntryPolicy.normalizeEntryPath("  aB3-_9z  ")))
    }

    @Test
    fun normalize_rejectsBlankInputWithUpstreamMessage() {
        val message = "请输入安全入口路径"
        for (raw in listOf("", "   ", "/", "////", " / \t ", "\n/\r")) {
            assertEquals("raw=[$raw]", message, invalidReason(SafeEntryPolicy.normalizeEntryPath(raw)))
        }
    }

    @Test
    fun normalize_rejectsEmbeddedSlashesAndBackslashes() {
        val message = "安全入口仅支持单段路径，不能包含斜杠"
        for (raw in listOf("a/b/c123", "abc123/def", "abc123//def", "abc123\\", "abc123\\def", "a/b/c/d/e/f")) {
            assertEquals("raw=[$raw]", message, invalidReason(SafeEntryPolicy.normalizeEntryPath(raw)))
        }
    }

    @Test
    fun normalize_enforcesByteLengthBoundaries() {
        val message = "安全入口长度需在 6～64 个字符之间"
        assertEquals(message, invalidReason(SafeEntryPolicy.normalizeEntryPath("abcde")))
        assertEquals("abcdef", validPath(SafeEntryPolicy.normalizeEntryPath("abcdef")))
        assertEquals("a".repeat(64), validPath(SafeEntryPolicy.normalizeEntryPath("a".repeat(64))))
        assertEquals(message, invalidReason(SafeEntryPolicy.normalizeEntryPath("a".repeat(65))))
        // 中文字符按 UTF-8 字节计长（4 个汉字 = 12 字节 > 6），但字符集校验会继续拒绝。
        assertEquals(
            "安全入口仅支持英文字母、数字、连字符（-）和下划线（_）",
            invalidReason(SafeEntryPolicy.normalizeEntryPath("中文入口")),
        )
    }

    @Test
    fun normalize_acceptsAsciiLettersDigitsDashUnderscore() {
        for (raw in listOf("Ab_9-Z", "Ab-09_x", "---___", "Z9-_aB", "abc123")) {
            assertEquals(raw, validPath(SafeEntryPolicy.normalizeEntryPath(raw)))
        }
    }

    @Test
    fun normalize_rejectsNonAsciiAndPunctuation() {
        val message = "安全入口仅支持英文字母、数字、连字符（-）和下划线（_）"
        for (raw in listOf("hello world", "secret.html", "abc\$def", "abc123!", "中文入口abc", "abc123\u00A0def", "ab@cdef")) {
            assertEquals("raw=[$raw]", message, invalidReason(SafeEntryPolicy.normalizeEntryPath(raw)))
        }
    }

    @Test
    fun normalize_rejectsAllReservedSegmentsCaseInsensitively() {
        assertEquals(30, SafeEntryPolicy.RESERVED_SEGMENTS.size)
        assertEquals(30, SafeEntryPolicy.RESERVED_SEGMENTS.toSet().size)
        for (segment in SafeEntryPolicy.RESERVED_SEGMENTS) {
            val result = SafeEntryPolicy.normalizeEntryPath(segment)
            assertTrue("reserved segment [$segment] must be rejected, got $result", result is EntryPathResult.Invalid)
            if (segment.length >= 6) {
                assertEquals(
                    "「$segment」为系统保留路径，请换一个自定义安全入口",
                    invalidReason(result),
                )
            } else {
                // 短保留名（api/v1/m/...）先被 6～64 字节长度校验拦截，同样不可作为入口。
                assertEquals("安全入口长度需在 6～64 个字符之间", invalidReason(result))
            }
        }
        for (raw in listOf("PLUGINS", "Claude-Desktop", "Oauth-Callback", "Well-Known", "sTaTiC", "API")) {
            assertTrue("reserved variant [$raw] must be rejected", SafeEntryPolicy.normalizeEntryPath(raw) is EntryPathResult.Invalid)
        }
        assertEquals(
            "「PLUGINS」为系统保留路径，请换一个自定义安全入口",
            invalidReason(SafeEntryPolicy.normalizeEntryPath("PLUGINS")),
        )
        // 短保留名大写同样先被长度校验拦截；不会因为大小写变化而成为可用入口。
        assertEquals(
            "安全入口长度需在 6～64 个字符之间",
            invalidReason(SafeEntryPolicy.normalizeEntryPath("API")),
        )
    }

    @Test
    fun normalize_allowsOnlyWholeNonReservedSegments() {
        for (raw in listOf("plugins-1", "my-api", "static1", "api123", "index-1", "mobile_2", "well-known1", "docs2x")) {
            assertEquals(raw, validPath(SafeEntryPolicy.normalizeEntryPath(raw)))
        }
        assertEquals(
            "「static」为系统保留路径，请换一个自定义安全入口",
            invalidReason(SafeEntryPolicy.normalizeEntryPath("static")),
        )
        assertEquals("安全入口长度需在 6～64 个字符之间", invalidReason(SafeEntryPolicy.normalizeEntryPath("docs")))
    }

    // ── 生效路径与环境覆盖 ───────────────────────────────────────────────────────

    @Test
    fun effectivePath_envDisableOverridesEverything() {
        val settings = SafeEntrySettings(enabled = true, path = path)
        assertNull(SafeEntryPolicy.effectivePath(settings, envOverride = envPath, envDisabled = true))
        assertNull(SafeEntryPolicy.effectivePath(settings, envOverride = null, envDisabled = true))
        assertEquals(envPath, SafeEntryPolicy.effectivePath(settings, envOverride = envPath, envDisabled = false))
        assertEquals(path, SafeEntryPolicy.effectivePath(settings, envOverride = null, envDisabled = false))
    }

    @Test
    fun effectivePath_envOverrideWinsEvenWhenSettingsDisabled() {
        assertEquals(envPath, SafeEntryPolicy.effectivePath(SafeEntrySettings(), envOverride = envPath))
        assertEquals(envPath, SafeEntryPolicy.effectivePath(SafeEntrySettings(enabled = false, path = path), envOverride = envPath))
        assertEquals(envPath, SafeEntryPolicy.effectivePath(SafeEntrySettings(enabled = true, path = path), envOverride = " /env-secret-99/ "))
        // 非法或空白的环境覆盖会被 load() 忽略，回退到界面配置。
        assertNull(SafeEntryPolicy.effectivePath(SafeEntrySettings(), envOverride = "plugins"))
        assertEquals(path, SafeEntryPolicy.effectivePath(SafeEntrySettings(true, path), envOverride = "plugins"))
        assertNull(SafeEntryPolicy.effectivePath(SafeEntrySettings(), envOverride = "  "))
        assertEquals(path, SafeEntryPolicy.effectivePath(SafeEntrySettings(true, path), envOverride = ""))
        assertNull(SafeEntryPolicy.effectivePath(SafeEntrySettings(), envOverride = "short"))
    }

    @Test
    fun effectivePath_fallsBackToEnabledValidSettings() {
        assertNull(SafeEntryPolicy.effectivePath(SafeEntrySettings(enabled = true, path = "")))
        assertNull(SafeEntryPolicy.effectivePath(SafeEntrySettings(enabled = false, path = path)))
        assertNull(SafeEntryPolicy.effectivePath(SafeEntrySettings()))
        assertEquals(path, SafeEntryPolicy.effectivePath(SafeEntrySettings(enabled = true, path = path)))
        // 与 load() 一致：持久化路径经 normalize_entry_path 规范化后采用；非法路径 fail-closed。
        assertNull(SafeEntryPolicy.effectivePath(SafeEntrySettings(enabled = true, path = "plugins")))
        assertEquals(path, SafeEntryPolicy.effectivePath(SafeEntrySettings(enabled = true, path = "$path/")))
        assertEquals(path, SafeEntryPolicy.effectivePath(SafeEntrySettings(enabled = true, path = "/$path")))
        assertEquals(path, SafeEntryPolicy.effectivePath(SafeEntrySettings(enabled = true, path = " /$path/ ")))
    }

    @Test
    fun envOverride_ignoresBlankAndInvalidValues() {
        assertNull(SafeEntryPolicy.resolveEnvOverride(null))
        assertNull(SafeEntryPolicy.resolveEnvOverride(""))
        assertNull(SafeEntryPolicy.resolveEnvOverride("   "))
        assertNull(SafeEntryPolicy.resolveEnvOverride(" / "))
        assertNull(SafeEntryPolicy.resolveEnvOverride("plugins"))
        assertNull(SafeEntryPolicy.resolveEnvOverride("short"))
        assertNull(SafeEntryPolicy.resolveEnvOverride("env secret 99"))
        assertEquals("env-secret-99", SafeEntryPolicy.resolveEnvOverride("  env-secret-99  "))
        assertEquals("Env-Secret-99", SafeEntryPolicy.resolveEnvOverride(" /Env-Secret-99/ "))
    }

    // ── token 派生与 Cookie 头 ───────────────────────────────────────────────────

    @Test
    fun deriveToken_matchesUpstreamSha256Vectors() {
        assertEquals(token, SafeEntryPolicy.deriveToken(secret, path))
        assertEquals(newToken, SafeEntryPolicy.deriveToken(secret, newPath))
        assertEquals(envToken, SafeEntryPolicy.deriveToken(secret, envPath))
        assertEquals("3634b082f73fa5d55501cd193cf59c544713ed1f481fdfa914e597669087076b", SafeEntryPolicy.deriveToken(secret, "secret-8a3f9c"))
    }

    @Test
    fun deriveToken_failsClosedOnBlankSecretOrNonCanonicalPath() {
        for (weakSecret in listOf("", "   ", "\t\n")) {
            assertNull("secret=[$weakSecret]", SafeEntryPolicy.deriveToken(weakSecret, path))
        }
        for (badPath in listOf("", "plugins", "short", "$path/", "/$path", " $path ", "secret-8a3f9c?", "$path/m")) {
            assertNull("path=[$badPath]", SafeEntryPolicy.deriveToken(secret, badPath))
        }
        assertNull(SafeEntryPolicy.deriveToken("", "plugins"))
    }

    @Test
    fun deriveToken_usesSecretVerbatimWithoutTrimming() {
        val paddedSecret = " $secret "
        val paddedToken = SafeEntryPolicy.sha256Hex("agent2api-panel-entry-v1:$paddedSecret:$path")
        assertEquals(paddedToken, SafeEntryPolicy.deriveToken(paddedSecret, path))
        assertNotEquals(token, paddedToken)
        assertNotEquals(SafeEntryPolicy.deriveToken(secret, path), paddedToken)
    }

    @Test
    fun issueCookieFor_formatsExpectedHeader() {
        assertEquals(
            "agent2api-panel-entry=$token; Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000",
            SafeEntryPolicy.issueCookieFor(secret, path),
        )
        assertEquals(
            "agent2api-panel-entry=$envToken; Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000",
            SafeEntryPolicy.issueCookieFor(secret, envPath),
        )
        assertEquals(2592000L, SafeEntryPolicy.ENTRY_COOKIE_MAX_AGE_SECS)
        assertNull(SafeEntryPolicy.issueCookieFor("", path))
        assertNull(SafeEntryPolicy.issueCookieFor(secret, "plugins"))
        assertNull(SafeEntryPolicy.issueCookieFor(secret, "$path/"))
    }

    @Test
    fun clearCookie_formatsExpiredHeader() {
        assertEquals(
            "agent2api-panel-entry=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0",
            SafeEntryPolicy.clearCookie(),
        )
        assertFalse(SafeEntryPolicy.clearCookie().contains(token))
        assertTrue(SafeEntryPolicy.cookieValues(SafeEntryPolicy.clearCookie()).isEmpty())
    }

    @Test
    fun cookieForResponse_issuesOrClears() {
        assertEquals(SafeEntryPolicy.issueCookieFor(secret, path), SafeEntryPolicy.cookieForResponse(path, secret))
        assertEquals(SafeEntryPolicy.clearCookie(), SafeEntryPolicy.cookieForResponse(null, secret))
        // 生效路径存在但 secret 空白 / 路径非规范：不签发弱 Cookie，回退清除（fail-closed）。
        assertEquals(SafeEntryPolicy.clearCookie(), SafeEntryPolicy.cookieForResponse(path, ""))
        assertEquals(SafeEntryPolicy.clearCookie(), SafeEntryPolicy.cookieForResponse(path, "   "))
        assertEquals(SafeEntryPolicy.clearCookie(), SafeEntryPolicy.cookieForResponse("plugins", secret))
        assertEquals(SafeEntryPolicy.clearCookie(), SafeEntryPolicy.cookieForResponse("$path/", secret))
    }

    // ── Cookie 头解析（access.rs cookie_values_from_str）──────────────────────────

    @Test
    fun cookieValues_extractsAllMatchingDuplicatesAndIgnoresLookalikes() {
        val header = "foo=1; ${SafeEntryPolicy.ENTRY_COOKIE}=first; ${SafeEntryPolicy.ENTRY_COOKIE} = spaced; " +
            "x${SafeEntryPolicy.ENTRY_COOKIE}=wrong; ${SafeEntryPolicy.ENTRY_COOKIE}=second; " +
            "${SafeEntryPolicy.ENTRY_COOKIE}=; ${SafeEntryPolicy.ENTRY_COOKIE}==eq; ${SafeEntryPolicy.ENTRY_COOKIE}=  padded  "
        assertEquals(listOf("first", "second", "=eq", "padded"), SafeEntryPolicy.cookieValues(header))
        assertEquals(listOf("first", "second"), SafeEntryPolicy.cookieValues("foo=1; ${SafeEntryPolicy.ENTRY_COOKIE}=first; ${SafeEntryPolicy.ENTRY_COOKIE}=second; foo=2"))
        assertEquals(listOf("abc", "def"), SafeEntryPolicy.cookieValues("sid=abc; sid=def; other=1", "sid"))
        assertEquals(emptyList<String>(), SafeEntryPolicy.cookieValues(null))
        assertEquals(emptyList<String>(), SafeEntryPolicy.cookieValues(""))
        assertEquals(emptyList<String>(), SafeEntryPolicy.cookieValues("agent2api-panel-entry"))
        assertEquals(emptyList<String>(), SafeEntryPolicy.cookieValues("other=agent2api-panel-entry=first"))
    }

    @Test
    fun cookieValues_rejectsNonTextHeadersAndEmptyValues() {
        assertEquals(emptyList<String>(), SafeEntryPolicy.cookieValues("${SafeEntryPolicy.ENTRY_COOKIE}=$token\u0080"))
        assertEquals(emptyList<String>(), SafeEntryPolicy.cookieValues("${SafeEntryPolicy.ENTRY_COOKIE}=$token\u00E9"))
        assertEquals(emptyList<String>(), SafeEntryPolicy.cookieValues("foo=1\n${SafeEntryPolicy.ENTRY_COOKIE}=$token"))
        assertEquals(emptyList<String>(), SafeEntryPolicy.cookieValues("${SafeEntryPolicy.ENTRY_COOKIE}=; ${SafeEntryPolicy.ENTRY_COOKIE}=   "))
        // HTAB 属于 HeaderValue::to_str 允许的可打印字符，但值不会等于 token。
        assertEquals(listOf("first\tvalue"), SafeEntryPolicy.cookieValues("${SafeEntryPolicy.ENTRY_COOKIE}=first\tvalue"))
    }

    @Test
    fun cookieValues_canAuthenticateSecondDuplicate() {
        assertTrue(
            SafeEntryPolicy.hasValidPass(
                path,
                secret,
                cookieHeader = "foo=bar; ${SafeEntryPolicy.ENTRY_COOKIE}=stale; ${SafeEntryPolicy.ENTRY_COOKIE}=$token",
            ),
        )
        assertTrue(
            SafeEntryPolicy.hasValidPass(
                path,
                secret,
                cookieHeader = "${SafeEntryPolicy.ENTRY_COOKIE}=$token; ${SafeEntryPolicy.ENTRY_COOKIE}=stale",
            ),
        )
        assertFalse(SafeEntryPolicy.hasValidPass(path, secret, cookieHeader = "foo=bar; ${SafeEntryPolicy.ENTRY_COOKIE}=stale"))
    }

    // ── ?entry= 查询参数（safe_entry.rs percent_decode / query_entry_param）────────

    @Test
    fun queryEntryParam_returnsFirstNonEmptyTrimmedCandidate() {
        assertNull(SafeEntryPolicy.queryEntryParam(null))
        assertNull(SafeEntryPolicy.queryEntryParam(""))
        assertNull(SafeEntryPolicy.queryEntryParam("entry="))
        assertNull(SafeEntryPolicy.queryEntryParam("entry=/"))
        assertNull(SafeEntryPolicy.queryEntryParam("entry=%2F%2F%2F"))
        assertEquals("first123", SafeEntryPolicy.queryEntryParam("entry=%2Ffirst123%2F&entry=second123"))
        assertEquals("env-secret-99", SafeEntryPolicy.queryEntryParam("x=1&entry=&entry=env-secret-99/&entry=later"))
        assertEquals("real-entry-2", SafeEntryPolicy.queryEntryParam("entry=%2F%2F%2F&entry=real-entry-2"))
        assertEquals("real-one-2", SafeEntryPolicy.queryEntryParam("entry&entry=real-one-2"))
        assertEquals("abc123", SafeEntryPolicy.queryEntryParam("entry= /abc123/ "))
    }

    @Test
    fun queryEntryParam_percentDecodeBehavesLikeRustParser() {
        assertEquals(envPath, SafeEntryPolicy.queryEntryParam("entry=%2Fenv-secret-99%2F"))
        assertEquals("env+secret-99", SafeEntryPolicy.queryEntryParam("entry=env+secret-99"))
        assertEquals("env+secret-99", SafeEntryPolicy.queryEntryParam("entry=env%2Bsecret-99"))
        assertEquals("+env-secret-99", SafeEntryPolicy.queryEntryParam("entry=+env-secret-99"))
        assertEquals("bad%ZZentry", SafeEntryPolicy.queryEntryParam("entry=bad%ZZentry"))
        assertEquals("abc1234%", SafeEntryPolicy.queryEntryParam("entry=abc1234%"))
        assertEquals("abc12%2", SafeEntryPolicy.queryEntryParam("entry=abc12%2"))
        assertEquals("abc1234%-1", SafeEntryPolicy.queryEntryParam("entry=abc1234%-1"))
        // Rust u8::from_str_radix 对恰好两字节的 "+a"/"+A"/"+9"/"+az" 前导 '+' 允许。
        assertEquals(envPath, SafeEntryPolicy.queryEntryParam("entry=%+aenv-secret-99"))
        assertEquals(envPath, SafeEntryPolicy.queryEntryParam("entry=%+Aenv-secret-99"))
        assertEquals(envPath, SafeEntryPolicy.queryEntryParam("entry=%+9env-secret-99"))
        assertEquals("env\nsecret-99", SafeEntryPolicy.queryEntryParam("entry=env%+asecret-99"))
    }

    @Test
    fun queryEntryParam_ignoresNonExactKeysAndMissingEquals() {
        assertNull(SafeEntryPolicy.queryEntryParam("entry"))
        assertNull(SafeEntryPolicy.queryEntryParam("foo=1&bar=2"))
        assertNull(SafeEntryPolicy.queryEntryParam("myentry=secret-8a3f9c&entryx=secret-8a3f9c"))
        assertNull(SafeEntryPolicy.queryEntryParam("Entry=secret-8a3f9c&ENTRY=secret-8a3f9c"))
        assertNull(SafeEntryPolicy.queryEntryParam("entry%3Dsecret-8a3f9c"))
        assertNull(SafeEntryPolicy.queryEntryParam("entry%3Dsecret-8a3f9c&fooentry=secret-8a3f9c"))
        assertEquals("real-entry-2", SafeEntryPolicy.queryEntryParam("entry%3Dsecret-8a3f9c&fooentry=no-match&entry=real-entry-2"))
        assertEquals("secret-8a3f9c", SafeEntryPolicy.queryEntryParam("entry=secret-8a3f9c&entry=second-entry"))
    }

    // ── 入口命中（safe_entry.rs match_entry_request）────────────────────────────────

    @Test
    fun matchEntryRequest_acceptsSixNavigationForms() {
        val expectedCookie = SafeEntryPolicy.issueCookieFor(secret, path)
        val forms = listOf(
            "/$path" to EntryNavigation.Root,
            "/$path/" to EntryNavigation.Root,
            "//$path//" to EntryNavigation.Root,
            "/$path/m" to EntryNavigation.Mobile,
            "/$path/m/" to EntryNavigation.Mobile,
            "/$path/m.html" to EntryNavigation.Mobile,
            "/$path/login" to EntryNavigation.Login,
            "/$path/login/" to EntryNavigation.Login,
            "/$path/login.html" to EntryNavigation.Login,
        )
        for ((urlPath, expectedNav) in forms) {
            val match = SafeEntryPolicy.matchEntryRequest(urlPath, path, secret)
            assertTrue("urlPath=[$urlPath] should match", match != null)
            assertEquals(urlPath, expectedNav, match!!.navigation)
            assertEquals(urlPath, expectedCookie, match.setCookie)
            assertTrue(match.setCookie.contains("HttpOnly"))
            assertTrue(match.setCookie.contains("SameSite=Lax"))
        }
    }

    @Test
    fun matchEntryRequest_rejectsTraversalAndUnknownSuffixes() {
        val rejected = listOf(
            "",
            "/",
            "///",
            "/$path/foo",
            "/$path/index.html",
            "/$path/m/extra",
            "/$path/login/extra",
            "/$path//m",
            "/$path/../login",
            "/$path/..",
            "/$path-MORE",
            "/$path\\login",
            "/$path/login?next=/",
            "/$path/login#x",
            "/$path/M",
            "/$path/Login",
            "/$path/login%2F",
        )
        for (urlPath in rejected) {
            assertNull("urlPath=[$urlPath] must not match", SafeEntryPolicy.matchEntryRequest(urlPath, path, secret))
        }
    }

    @Test
    fun matchEntryRequest_rejectsCaseMismatchAndWrongEntry() {
        assertNull(SafeEntryPolicy.matchEntryRequest("/Secret-8a3f9c/m", path, secret))
        assertNull(SafeEntryPolicy.matchEntryRequest("/$path/m", "SECRET-8a3f9c", secret))
        assertNull(SafeEntryPolicy.matchEntryRequest("/env-secret-99/m", path, secret))
        // 期望路径大小写与请求逐字节一致时（均为 Secret-8a3f9c）才命中。
        assertEquals(
            EntryNavigation.Mobile,
            SafeEntryPolicy.matchEntryRequest("/Secret-8a3f9c/m", "Secret-8a3f9c", secret)?.navigation,
        )
        assertNull(SafeEntryPolicy.matchEntryRequest("/secret-8a3f9c-extra/m", path, secret))
    }

    @Test
    fun matchEntryRequest_failsClosedOnUnusableExpectedState() {
        assertNull(SafeEntryPolicy.matchEntryRequest("/plugins", "plugins", secret))
        assertNull(SafeEntryPolicy.matchEntryRequest("/$path", "$path/", secret))
        assertNull(SafeEntryPolicy.matchEntryRequest("/$path", "/$path", secret))
        assertNull(SafeEntryPolicy.matchEntryRequest("/$path", path, ""))
        assertNull(SafeEntryPolicy.matchEntryRequest("/$path", path, "  \t"))
        assertNull(SafeEntryPolicy.matchEntryRequest("/$path/m", path, ""))
        assertNull(SafeEntryPolicy.matchEntryRequest("/$path/login", "plugins", secret))
    }

    // ── 导航决策（http.rs enforce_panel_safe_entry L2027-2048）────────────────────────

    @Test
    fun navigationLocation_matchesUpstreamDecisionTable() {
        val cases = listOf(
            NavigationCase(EntryNavigation.Root, false, null, null, "/login"),
            NavigationCase(EntryNavigation.Root, false, "/m", null, "/login?next=%2Fm"),
            NavigationCase(EntryNavigation.Root, true, "/m", null, "/m"),
            NavigationCase(EntryNavigation.Mobile, true, null, null, "/m"),
            NavigationCase(EntryNavigation.Mobile, false, null, null, "/login?next=%2Fm"),
            NavigationCase(EntryNavigation.Mobile, true, "/", "desktop", "/m"),
            NavigationCase(EntryNavigation.Login, true, null, null, "/login"),
            NavigationCase(EntryNavigation.Login, true, "/", null, "/login?next=%2F"),
            NavigationCase(EntryNavigation.Login, false, null, "desktop", "/login?next=%2F"),
            NavigationCase(EntryNavigation.Root, false, "/", null, "/login?next=%2F"),
            NavigationCase(EntryNavigation.Root, true, "/", null, "/"),
            NavigationCase(EntryNavigation.Root, false, "/other", null, "/login"),
            NavigationCase(EntryNavigation.Root, false, null, "mobile", "/login?next=%2Fm"),
            NavigationCase(EntryNavigation.Login, false, null, "mobile", "/login?next=%2Fm"),
            NavigationCase(EntryNavigation.Root, false, "/m", "desktop", "/login?next=%2Fm"),
            NavigationCase(EntryNavigation.Root, true, null, "desktop", "/"),
            NavigationCase(EntryNavigation.Login, true, null, "mobile", "/m"),
            NavigationCase(EntryNavigation.Mobile, false, "/", "desktop", "/login?next=%2Fm"),
            NavigationCase(EntryNavigation.Login, false, "/m", null, "/login?next=%2Fm"),
        )
        for (case in cases) {
            assertEquals(
                "nav=${case.navigation} loggedIn=${case.loggedIn} next=${case.next} view=${case.view}",
                case.expected,
                SafeEntryPolicy.navigationLocation(case.navigation, case.loggedIn, case.next, case.view),
            )
        }
    }

    @Test
    fun navigationLocation_requiresExactNextAndViewTokens() {
        assertEquals("/login", SafeEntryPolicy.navigationLocation(EntryNavigation.Root, false, next = "/m/"))
        assertEquals("/login", SafeEntryPolicy.navigationLocation(EntryNavigation.Root, false, next = "/M"))
        assertEquals("/login", SafeEntryPolicy.navigationLocation(EntryNavigation.Root, false, view = "Mobile"))
        assertEquals("/login", SafeEntryPolicy.navigationLocation(EntryNavigation.Root, false, view = "mobile "))
        assertEquals("/login", SafeEntryPolicy.navigationLocation(EntryNavigation.Root, false, next = " /m"))
        assertEquals("/login", SafeEntryPolicy.navigationLocation(EntryNavigation.Root, false, next = "/m.html"))
        assertEquals("/login", SafeEntryPolicy.navigationLocation(EntryNavigation.Root, false, view = "Desktop"))
        assertEquals("/login", SafeEntryPolicy.navigationLocation(EntryNavigation.Root, false, next = "/m/all"))
        // Login 形态在已登录时仍停留在登录页（与上游一致）。
        assertEquals("/login", SafeEntryPolicy.navigationLocation(EntryNavigation.Login, true))
    }

    @Test
    fun allowsQueryEntryOnPath_restrictsToTurnstileAndPluginCaptchaFrame() {
        assertTrue(SafeEntryPolicy.allowsQueryEntryOnPath("/api/panel/turnstile"))
        assertTrue(SafeEntryPolicy.allowsQueryEntryOnPath("/api/plugin-captcha/frame/"))
        assertTrue(SafeEntryPolicy.allowsQueryEntryOnPath("/api/plugin-captcha/frame/abc123"))
        assertTrue(SafeEntryPolicy.allowsQueryEntryOnPath("/api/plugin-captcha/frame/x/y"))
        val blocked = listOf(
            "",
            "/api/panel/turnstile/",
            "/api/panel/turnstile2",
            "/api/panel/turnstile?x=1",
            "/api/panel/safe-entry",
            "/api/panel/plugins",
            "/api/plugin-captcha/frame",
            "/api/plugin-captcha/frameX/abc",
            "/api/plugin-captcha/frames/abc",
            "/api/plugin-captcha/frame/",
        )
        for (p in blocked.dropLast(1)) {
            assertFalse("path=[$p] must not allow ?entry=", SafeEntryPolicy.allowsQueryEntryOnPath(p))
        }
        assertTrue(SafeEntryPolicy.allowsQueryEntryOnPath(blocked.last()))
    }

    // ── 通行凭据校验（safe_entry.rs has_valid_pass）──────────────────────────────────

    @Test
    fun hasValidPass_passthroughWhenNoEffectivePath() {
        assertTrue(SafeEntryPolicy.hasValidPass(null, "", null, emptyList(), null, false))
        assertTrue(SafeEntryPolicy.hasValidPass(null, "   ", "garbage", emptyList(), null, false))
        assertTrue(SafeEntryPolicy.hasValidPass(null, "", null, emptyList(), "entry=whatever", false))
        assertTrue(SafeEntryPolicy.hasValidPass(effectivePath = null, tokenSecret = "", cookieHeader = "agent2api-panel-entry=x"))
    }

    @Test
    fun hasValidPass_cookieChannelUsesExactTokenMatch() {
        assertTrue(SafeEntryPolicy.hasValidPass(path, secret, cookieHeader = "${SafeEntryPolicy.ENTRY_COOKIE}=$token"))
        assertTrue(SafeEntryPolicy.hasValidPass(path, secret, cookieHeader = "foo=bar; ${SafeEntryPolicy.ENTRY_COOKIE}=$token; baz=1"))
        assertTrue(SafeEntryPolicy.hasValidPass(path, secret, cookieHeader = "${SafeEntryPolicy.ENTRY_COOKIE}=stale; ${SafeEntryPolicy.ENTRY_COOKIE}=$token"))
        assertFalse(SafeEntryPolicy.hasValidPass(path, secret, cookieHeader = null))
        assertFalse(SafeEntryPolicy.hasValidPass(path, secret, cookieHeader = "${SafeEntryPolicy.ENTRY_COOKIE}=stale"))
        assertFalse(SafeEntryPolicy.hasValidPass(path, secret, cookieHeader = "${SafeEntryPolicy.ENTRY_COOKIE}=$path"))
        assertFalse(SafeEntryPolicy.hasValidPass(path, secret, cookieHeader = "${SafeEntryPolicy.ENTRY_COOKIE}=${token}0"))
        assertFalse(SafeEntryPolicy.hasValidPass(path, secret, cookieHeader = "${SafeEntryPolicy.ENTRY_COOKIE}=${token.dropLast(1)}"))
        assertFalse(SafeEntryPolicy.hasValidPass(path, secret, cookieHeader = "${SafeEntryPolicy.ENTRY_COOKIE}=${token.uppercase(Locale.ROOT)}"))
        // 必须是精确的 "name="，`name = token` 不命中。
        assertFalse(SafeEntryPolicy.hasValidPass(path, secret, cookieHeader = "${SafeEntryPolicy.ENTRY_COOKIE} = $token"))
    }

    @Test
    fun hasValidPass_headerChannelAcceptsPathOrToken() {
        assertTrue(SafeEntryPolicy.hasValidPass(path, secret, entryHeaderValues = listOf(path)))
        assertTrue(SafeEntryPolicy.hasValidPass(path, secret, entryHeaderValues = listOf("  /$path/  ")))
        assertTrue(SafeEntryPolicy.hasValidPass(path, secret, entryHeaderValues = listOf(token)))
        assertTrue(SafeEntryPolicy.hasValidPass(path, secret, entryHeaderValues = listOf("wrong", "", "///", path)))
        assertTrue(SafeEntryPolicy.hasValidPass(path, secret, entryHeaderValues = listOf("$path\u0080", path)))
        assertTrue(SafeEntryPolicy.hasValidPass(path, secret, entryHeaderValues = listOf("wrong", token)))
        assertFalse(SafeEntryPolicy.hasValidPass(path, secret, entryHeaderValues = emptyList()))
        assertFalse(SafeEntryPolicy.hasValidPass(path, secret, entryHeaderValues = listOf("wrong")))
        assertFalse(SafeEntryPolicy.hasValidPass(path, secret, entryHeaderValues = listOf("Secret-8a3f9c")))
        assertFalse(SafeEntryPolicy.hasValidPass(path, secret, entryHeaderValues = listOf("$path/extra")))
        assertFalse(SafeEntryPolicy.hasValidPass(path, secret, entryHeaderValues = listOf("$path\u0080")))
        assertFalse(SafeEntryPolicy.hasValidPass(path, secret, entryHeaderValues = listOf("///", "")))
    }

    @Test
    fun hasValidPass_queryChannelRequiresAllowFlag() {
        assertTrue(SafeEntryPolicy.hasValidPass(path, secret, query = "entry=$path", allowQueryEntry = true))
        assertTrue(SafeEntryPolicy.hasValidPass(path, secret, query = "entry=%2F$path%2F&x=1", allowQueryEntry = true))
        assertTrue(SafeEntryPolicy.hasValidPass(path, secret, query = "x=1&entry=$token", allowQueryEntry = true))
        assertFalse(SafeEntryPolicy.hasValidPass(path, secret, query = "entry=$path", allowQueryEntry = false))
        assertFalse(SafeEntryPolicy.hasValidPass(path, secret, query = "entry=$path"))
        assertFalse(SafeEntryPolicy.hasValidPass(path, secret, query = "entry=wrong", allowQueryEntry = true))
        assertFalse(SafeEntryPolicy.hasValidPass(path, secret, query = "entry=wrong&entry=$path", allowQueryEntry = true))
        assertFalse(SafeEntryPolicy.hasValidPass(path, secret, allowQueryEntry = true))
        assertFalse(SafeEntryPolicy.hasValidPass(path, secret, query = "fooentry=$path", allowQueryEntry = true))
        // 不允许 query 通道时，其他通道仍独立生效。
        assertTrue(
            SafeEntryPolicy.hasValidPass(
                path,
                secret,
                cookieHeader = "${SafeEntryPolicy.ENTRY_COOKIE}=$token",
                query = "entry=wrong",
                allowQueryEntry = false,
            ),
        )
        assertTrue(SafeEntryPolicy.hasValidPass(path, secret, entryHeaderValues = listOf(path), query = "entry=wrong", allowQueryEntry = true))
    }

    @Test
    fun hasValidPass_invalidatesPreviousPathCredentials() {
        assertFalse(SafeEntryPolicy.hasValidPass(newPath, secret, cookieHeader = "${SafeEntryPolicy.ENTRY_COOKIE}=$token"))
        assertFalse(SafeEntryPolicy.hasValidPass(newPath, secret, entryHeaderValues = listOf(path, token)))
        assertFalse(SafeEntryPolicy.hasValidPass(newPath, secret, query = "entry=$path", allowQueryEntry = true))
        assertFalse(
            SafeEntryPolicy.hasValidPass(
                newPath,
                secret,
                query = "entry=$path&entry=$token",
                allowQueryEntry = true,
            ),
        )
        assertTrue(SafeEntryPolicy.hasValidPass(newPath, secret, cookieHeader = "${SafeEntryPolicy.ENTRY_COOKIE}=$newToken"))
        assertTrue(SafeEntryPolicy.hasValidPass(newPath, secret, entryHeaderValues = listOf(newPath)))
        assertTrue(SafeEntryPolicy.hasValidPass(newPath, secret, query = "entry=$newPath", allowQueryEntry = true))
    }

    @Test
    fun hasValidPass_envOverrideReplacesInterfacePath() {
        assertTrue(SafeEntryPolicy.hasValidPass(envPath, secret, entryHeaderValues = listOf(envPath)))
        assertTrue(SafeEntryPolicy.hasValidPass(envPath, secret, cookieHeader = "${SafeEntryPolicy.ENTRY_COOKIE}=$envToken"))
        assertFalse(
            SafeEntryPolicy.hasValidPass(
                envPath,
                secret,
                cookieHeader = "${SafeEntryPolicy.ENTRY_COOKIE}=$token",
                entryHeaderValues = listOf(path),
                query = "entry=$path",
                allowQueryEntry = true,
            ),
        )
        assertTrue(SafeEntryPolicy.hasValidPass(envPath, secret, entryHeaderValues = listOf(envToken)))
    }

    @Test
    fun hasValidPass_failsClosedOnWeakSecretOrInvalidPath() {
        val reservedToken = SafeEntryPolicy.sha256Hex("agent2api-panel-entry-v1:$secret:plugins")
        assertFalse(
            SafeEntryPolicy.hasValidPass(
                "plugins",
                secret,
                cookieHeader = "${SafeEntryPolicy.ENTRY_COOKIE}=$reservedToken",
                entryHeaderValues = listOf("plugins", reservedToken),
                query = "entry=plugins",
                allowQueryEntry = true,
            ),
        )
        assertEquals(
            "30c75ba78093073b897f83afe1a68bcf76afd39ac49202c0037f69c570a4d50e",
            SafeEntryPolicy.sha256Hex("agent2api-panel-entry-v1::$path"),
        )
        assertFalse(SafeEntryPolicy.hasValidPass("$path/", secret, entryHeaderValues = listOf(path)))
        assertFalse(SafeEntryPolicy.hasValidPass("/$path", secret, entryHeaderValues = listOf(path)))
        assertFalse(SafeEntryPolicy.hasValidPass("secret.html", secret, entryHeaderValues = listOf("secret.html")))
        assertFalse(SafeEntryPolicy.hasValidPass("", secret, entryHeaderValues = listOf(""), cookieHeader = "${SafeEntryPolicy.ENTRY_COOKIE}="))
        // 空白 secret 与空串 secret 派生出的 token 不得通过 Cookie/Query/Header 任一通道。
        for (weakSecret in listOf("", "   ")) {
            assertFalse(
                "weakSecret=[$weakSecret]",
                SafeEntryPolicy.hasValidPass(
                    path,
                    weakSecret,
                    cookieHeader = "${SafeEntryPolicy.ENTRY_COOKIE}=$emptySecretToken",
                    entryHeaderValues = listOf(path),
                    query = "entry=$path",
                    allowQueryEntry = true,
                ),
            )
            assertNull(SafeEntryPolicy.deriveToken(weakSecret, path))
        }
        // 空串路径不是「未启用」；调用方必须显式传 null 表示未启用。
        assertFalse(SafeEntryPolicy.hasValidPass("", "", cookieHeader = "${SafeEntryPolicy.ENTRY_COOKIE}=$emptySecretToken", entryHeaderValues = listOf(""), query = "entry=", allowQueryEntry = true))
    }

    // ── 更新规划（safe_entry.rs update L392-440）──────────────────────────────────────

    @Test
    fun planSettingsUpdate_rejectsWhenEnvOverridePresent() {
        val current = SafeEntrySettings(true, path)
        val expected = "当前安全入口由环境变量 AGENT2API_PANEL_ENTRY 控制，无法从界面修改"
        for (requested in listOf<Boolean?>(null, true, false)) {
            val byClear = SafeEntryPolicy.planSettingsUpdate(current, envOverridePresent = true, requestedEnabled = requested, pathField = PathField.Clear)
            assertEquals("requestedEnabled=[$requested]", expected, rejectedReason(byClear))
            val byText = SafeEntryPolicy.planSettingsUpdate(SafeEntrySettings(), true, requested, PathField.Text(newPath))
            assertEquals(expected, rejectedReason(byText))
            val byUnchanged = SafeEntryPolicy.planSettingsUpdate(current, true, requested, PathField.Unchanged)
            assertEquals(expected, rejectedReason(byUnchanged))
        }
    }

    @Test
    fun planSettingsUpdate_keepsUnspecifiedFieldsAndNormalizesNewPath() {
        val disabledCurrent = SafeEntrySettings(enabled = false, path = path)
        val keep = applied(SafeEntryPolicy.planSettingsUpdate(disabledCurrent, false, null, PathField.Unchanged))
        assertEquals(disabledCurrent, keep.settings)
        assertNull(keep.effectivePath)

        val enableExisting = applied(SafeEntryPolicy.planSettingsUpdate(disabledCurrent, false, true, PathField.Unchanged))
        assertEquals(SafeEntrySettings(true, path), enableExisting.settings)
        assertEquals(path, enableExisting.effectivePath)

        val fresh = applied(
            SafeEntryPolicy.planSettingsUpdate(
                SafeEntrySettings(),
                envOverridePresent = false,
                requestedEnabled = true,
                pathField = PathField.Text(" ///New-Entry-7788/// "),
            ),
        )
        assertEquals(SafeEntrySettings(true, "New-Entry-7788"), fresh.settings)
        assertEquals("New-Entry-7788", fresh.effectivePath)

        val changed = applied(SafeEntryPolicy.planSettingsUpdate(SafeEntrySettings(true, path), false, true, PathField.Text(" /env-secret-99/ ")))
        assertEquals(SafeEntrySettings(true, envPath), changed.settings)
        assertEquals(envPath, changed.effectivePath)

        val disabledWithNewPath = applied(SafeEntryPolicy.planSettingsUpdate(SafeEntrySettings(true, path), false, false, PathField.Text("New-Entry-7788")))
        assertEquals(SafeEntrySettings(false, "New-Entry-7788"), disabledWithNewPath.settings)
        assertNull(disabledWithNewPath.effectivePath)

        val unnormalizedExisting = "secret-8a3f9c/"
        val normalizedExisting = applied(SafeEntryPolicy.planSettingsUpdate(SafeEntrySettings(false, unnormalizedExisting), false, true, PathField.Unchanged))
        // PathField.Unchanged 原样保留持久化字段；生效路径由 effectivePath() 按 normalize 结果计算。
        assertEquals(SafeEntrySettings(true, unnormalizedExisting), normalizedExisting.settings)
        assertEquals(path, normalizedExisting.effectivePath)
    }

    @Test
    fun planSettingsUpdate_preventsSelfLockWhenEnabling() {
        val message = "启用安全入口前请先填写或随机生成安全入口路径"
        for (field in listOf<PathField>(PathField.Clear, PathField.Text(""), PathField.Text("  ///  "), PathField.Text(" / "))) {
            assertEquals("enabled+[$field]", message, rejectedReason(SafeEntryPolicy.planSettingsUpdate(SafeEntrySettings(true, path), false, null, field)))
            assertEquals("fresh+[$field]", message, rejectedReason(SafeEntryPolicy.planSettingsUpdate(SafeEntrySettings(), false, true, field)))
            val defaultKeep = applied(SafeEntryPolicy.planSettingsUpdate(SafeEntrySettings(true, path), false, null, PathField.Unchanged))
            assertEquals(path, defaultKeep.effectivePath)
        }
    }

    @Test
    fun planSettingsUpdate_allowsClearingPathWhenDisabling() {
        val cleared = applied(SafeEntryPolicy.planSettingsUpdate(SafeEntrySettings(true, path), false, requestedEnabled = false, pathField = PathField.Clear))
        assertEquals(SafeEntrySettings(false, ""), cleared.settings)
        assertNull(cleared.effectivePath)
        assertEquals(SafeEntryPolicy.clearCookie(), SafeEntryPolicy.cookieForResponse(cleared.effectivePath, secret))

        val explicitEmpty = applied(SafeEntryPolicy.planSettingsUpdate(SafeEntrySettings(true, path), false, requestedEnabled = false, pathField = PathField.Text("  ")))
        assertEquals(SafeEntrySettings(false, ""), explicitEmpty.settings)

        val keptPath = applied(SafeEntryPolicy.planSettingsUpdate(SafeEntrySettings(true, path), false, requestedEnabled = false, pathField = PathField.Unchanged))
        assertEquals(SafeEntrySettings(false, path), keptPath.settings)
        assertNull(keptPath.effectivePath)
        assertEquals(SafeEntryPolicy.clearCookie(), SafeEntryPolicy.cookieForResponse(keptPath.effectivePath, secret))

        val alreadyDisabled = applied(SafeEntryPolicy.planSettingsUpdate(SafeEntrySettings(false, path), false, null, PathField.Clear))
        assertEquals(SafeEntrySettings(false, ""), alreadyDisabled.settings)
    }

    @Test
    fun planSettingsUpdate_rejectsInvalidPathsEvenWhenDisabling() {
        val current = SafeEntrySettings(true, path)
        assertEquals(
            "「plugins」为系统保留路径，请换一个自定义安全入口",
            rejectedReason(SafeEntryPolicy.planSettingsUpdate(current, false, false, PathField.Text("plugins"))),
        )
        assertEquals(
            "安全入口仅支持单段路径，不能包含斜杠",
            rejectedReason(SafeEntryPolicy.planSettingsUpdate(current, false, false, PathField.Text("a/b/c123"))),
        )
        assertEquals(
            "安全入口长度需在 6～64 个字符之间",
            rejectedReason(SafeEntryPolicy.planSettingsUpdate(current, false, false, PathField.Text("12345"))),
        )
        assertEquals(
            "安全入口仅支持英文字母、数字、连字符（-）和下划线（_）",
            rejectedReason(SafeEntryPolicy.planSettingsUpdate(current, false, false, PathField.Text("hello world"))),
        )
        assertEquals(
            "「CLAUDE-DESKTOP」为系统保留路径，请换一个自定义安全入口",
            rejectedReason(SafeEntryPolicy.planSettingsUpdate(current, false, null, PathField.Text(" /CLAUDE-DESKTOP/ "))),
        )
    }

    @Test
    fun planSettingsUpdate_exposesEffectivePathAndCookieDecision() {
        val plan = applied(SafeEntryPolicy.planSettingsUpdate(SafeEntrySettings(true, path), false, true, PathField.Text(newPath), envDisabled = false))
        assertEquals(newPath, plan.effectivePath)
        assertEquals(SafeEntryPolicy.issueCookieFor(secret, newPath), SafeEntryPolicy.cookieForResponse(plan.effectivePath, secret))
        assertEquals(
            "agent2api-panel-entry=$newToken; Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000",
            SafeEntryPolicy.cookieForResponse(plan.effectivePath, secret),
        )

        val bypass = applied(SafeEntryPolicy.planSettingsUpdate(SafeEntrySettings(true, path), false, true, PathField.Text(newPath), envDisabled = true))
        assertEquals(SafeEntrySettings(true, newPath), bypass.settings)
        assertNull(bypass.effectivePath)
        assertEquals(SafeEntryPolicy.clearCookie(), SafeEntryPolicy.cookieForResponse(bypass.effectivePath, secret))

        // 改路径后签发新 Cookie，旧 token 立即失效。
        val oldTokenCookie = "${SafeEntryPolicy.ENTRY_COOKIE}=$token"
        assertFalse(
            SafeEntryPolicy.hasValidPass(
                plan.effectivePath,
                secret,
                cookieHeader = oldTokenCookie,
                entryHeaderValues = listOf(path, token),
                query = "entry=$path",
                allowQueryEntry = true,
            ),
        )
        assertTrue(
            SafeEntryPolicy.hasValidPass(
                plan.effectivePath,
                secret,
                cookieHeader = "${SafeEntryPolicy.ENTRY_COOKIE}=$newToken",
            ),
        )
    }

    // ── 快照与常量（safe_entry.rs snapshot_of / L25-67）──────────────────────────────

    @Test
    fun snapshotOf_reflectsSettingsAndEnvOverride() {
        val settings = SafeEntrySettings(enabled = true, path = path)
        assertEquals(
            EntrySnapshot(settings = settings, effectiveEnabled = true, effectivePath = path, envOverride = null, envDisabled = false),
            SafeEntryPolicy.snapshotOf(settings),
        )
        val disabled = SafeEntrySettings(enabled = false, path = path)
        assertEquals(
            EntrySnapshot(settings = disabled, effectiveEnabled = false, effectivePath = "", envOverride = null, envDisabled = false),
            SafeEntryPolicy.snapshotOf(disabled),
        )
        val envOnly = SafeEntryPolicy.snapshotOf(SafeEntrySettings(), " env-secret-99 ")
        assertEquals(
            EntrySnapshot(settings = SafeEntrySettings(), effectiveEnabled = true, effectivePath = envPath, envOverride = envPath, envDisabled = false),
            envOnly,
        )
        val invalidEnvIgnored = SafeEntryPolicy.snapshotOf(SafeEntrySettings(), "plugins")
        assertEquals(
            EntrySnapshot(settings = SafeEntrySettings(), effectiveEnabled = false, effectivePath = "", envOverride = null, envDisabled = false),
            invalidEnvIgnored,
        )
        val invalidEnvFallsBack = SafeEntryPolicy.snapshotOf(settings, "bad env")
        assertEquals(
            EntrySnapshot(settings = settings, effectiveEnabled = true, effectivePath = path, envOverride = null, envDisabled = false),
            invalidEnvFallsBack,
        )
        // settings 原样回显（即使 enabled=true 但路径非法），生效字段 fail-closed。
        val broken = SafeEntrySettings(enabled = true, path = "plugins")
        assertEquals(
            EntrySnapshot(settings = broken, effectiveEnabled = false, effectivePath = "", envOverride = null, envDisabled = false),
            SafeEntryPolicy.snapshotOf(broken),
        )
    }

    @Test
    fun snapshotOf_reportsEnvDisabledAndSuppressesEffectivePath() {
        val settings = SafeEntrySettings(true, path)
        assertEquals(
            EntrySnapshot(settings = settings, effectiveEnabled = false, effectivePath = "", envOverride = envPath, envDisabled = true),
            SafeEntryPolicy.snapshotOf(settings, " env-secret-99 ", envDisabled = true),
        )
        assertEquals(
            EntrySnapshot(settings = settings, effectiveEnabled = false, effectivePath = "", envOverride = null, envDisabled = true),
            SafeEntryPolicy.snapshotOf(settings, null, envDisabled = true),
        )
        assertEquals(
            EntrySnapshot(settings = SafeEntrySettings(), effectiveEnabled = false, effectivePath = "", envOverride = null, envDisabled = true),
            SafeEntryPolicy.snapshotOf(SafeEntrySettings(), "plugins", envDisabled = true),
        )
    }

    @Test
    fun constants_matchUpstreamNamesAndReservedList() {
        assertEquals("panelSafeEntry", SafeEntryPolicy.KV_SAFE_ENTRY_KEY)
        assertEquals("AGENT2API_PANEL_ENTRY", SafeEntryPolicy.ENV_PANEL_ENTRY)
        assertEquals("AGENT2API_PANEL_ENTRY_DISABLE", SafeEntryPolicy.ENV_PANEL_ENTRY_DISABLE)
        assertEquals("agent2api-panel-entry", SafeEntryPolicy.ENTRY_COOKIE)
        assertEquals("x-panel-entry", SafeEntryPolicy.ENTRY_HEADER)
        assertEquals(2_592_000L, SafeEntryPolicy.ENTRY_COOKIE_MAX_AGE_SECS)
        assertEquals(30L * 24L * 3600L, SafeEntryPolicy.ENTRY_COOKIE_MAX_AGE_SECS)
        assertEquals(6, SafeEntryPolicy.MIN_PATH_LEN)
        assertEquals(64, SafeEntryPolicy.MAX_PATH_LEN)
        assertEquals(32, SafeEntryPolicy.TOKEN_SECRET_BYTES)
        assertEquals(
            listOf(
                "api", "v1", "v1beta", "openai", "claude-desktop", "auth", "oauth-callback", "health",
                "login", "logout", "index", "m", "mobile", "plugins", "skill", "mcp", "islands", "assets",
                "i18n", "css", "js", "docs", "docs-images", "favicon", "manifest", "sw", "robots",
                "sitemap", "static", "well-known",
            ),
            SafeEntryPolicy.RESERVED_SEGMENTS,
        )
    }
}
