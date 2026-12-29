package dev.agent2api.provider.wasm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// 上游 webview_capture.rs / manifest.rs 的错误文案（逐字比对，保证错误文本 parity）。
private const val METHOD_ERROR = "网页抓登录规则的登录方式索引无效"
private const val TARGET_ORIGINS_COUNT_ERROR = "网页抓登录 target_origins 数量必须在 1–4 之间"
private const val UNIQUE_PUBLIC_HTTPS_ERROR = "网页抓登录 target_origins 必须是唯一的公网精确 HTTPS 来源"
private const val NOT_DECLARED_ERROR = "网页抓登录 target_origins 必须属于插件已声明的 HTTPS origins"
private const val ALLOWED_HOSTS_COUNT_ERROR = "网页抓登录 allowed_hosts 数量不能超过 16"
private const val ALLOWED_HOSTS_INVALID_ERROR = "网页抓登录 allowed_hosts 包含无效或非公网域名"
private const val COOKIE_DOMAINS_COUNT_ERROR = "网页抓登录 cookie_domains 数量不能超过 8"
private const val SAME_SITE_ERROR = "网页抓登录 cookie_domains 必须唯一且与 target_origins 同站（禁止读取第三方 SSO 域 Cookie）"
private const val COOKIE_NAMES_COUNT_ERROR = "网页抓登录 cookie_names 数量不能超过 32"
private const val COOKIE_NAMES_INVALID_ERROR = "网页抓登录 cookie_names 存在无效或重复名称"
private const val REQUIRED_COOKIES_COUNT_ERROR = "网页抓登录 required_cookies 数量不能超过 8"
private const val REQUIRED_COOKIES_WITHOUT_DOMAINS_ERROR = "网页抓登录声明了 required_cookies 但未声明 cookie_domains"
private const val REQUIRED_COOKIES_INVALID_ERROR = "网页抓登录 required_cookies 存在无效或重复名称"
private const val REQUIRED_COOKIES_NOT_IN_NAMES_ERROR = "网页抓登录 required_cookies 必须包含在 cookie_names 中"
private const val STORAGE_KEYS_COUNT_ERROR = "网页抓登录 local_storage_keys 数量不能超过 16"
private const val STORAGE_KEYS_INVALID_ERROR = "网页抓登录 local_storage_keys 存在无效或重复键名"
private const val REQUIRED_STORAGE_COUNT_ERROR = "网页抓登录 required_storage_keys 数量不能超过 8"
private const val REQUIRED_STORAGE_SUBSET_ERROR = "网页抓登录 required_storage_keys 必须是 local_storage_keys 的子集"
private const val NEED_SOURCE_ERROR = "网页抓登录必须至少声明 cookie_domains 或 local_storage_keys 之一"
private const val NEED_COMPLETION_ERROR = "网页抓登录必须至少声明 required_cookies 或 required_storage_keys 作为完成条件"
private const val STABLE_MS_ERROR = "网页抓登录 stable_ms 不能超过 10000"
private const val DECLARATION_FORMAT_ERROR = "网页抓登录声明格式无效"
private const val VERSION_OR_RULES_ERROR = "网页抓登录声明版本无效或规则数量超出 1–4"
private const val DUPLICATE_METHOD_ERROR = "网页抓登录规则存在重复的登录方式索引"
private const val MANIFEST_PAIRING_ERROR = "网页抓登录必须同时声明能力与 webview_capture 规则"
private const val MANIFEST_FORMAT_ERROR = "Wasm 权限清单格式无效"

private const val DEFAULT_ORIGIN = "https://chat.example.com"
private const val DEFAULT_EXTRA = ",\"cookie_domains\":[\"example.com\"],\"required_cookies\":[\"session\"]"
private val DEFAULT_MANIFEST: List<String> = listOf(DEFAULT_ORIGIN)

private fun parseDeclaration(json: String): WebviewCaptureDeclaration? =
    WebviewCaptureDeclaration.parse(Json.parseToJsonElement(json))

private fun ruleJson(
    method: String = "0",
    targetOrigins: String = "[\"$DEFAULT_ORIGIN\"]",
    extraFields: String = DEFAULT_EXTRA,
): String = """{"method":$method,"target_origins":$targetOrigins$extraFields}"""

private fun declarationJson(vararg rules: String, version: String = "1"): String =
    """{"version":$version,"rules":[${rules.joinToString(",")}]}"""

private fun validateRule(
    method: String = "0",
    targetOrigins: String = "[\"$DEFAULT_ORIGIN\"]",
    extraFields: String = DEFAULT_EXTRA,
    manifestOrigins: List<String> = DEFAULT_MANIFEST,
): String? {
    val declaration = parseDeclaration(declarationJson(ruleJson(method, targetOrigins, extraFields)))
    assertNotNull("declaration JSON should parse", declaration)
    return declaration!!.validate(manifestOrigins)
}

private fun jsonString(value: String): String = JsonPrimitive(value).toString()

private fun validDeclarationJson(
    method: String = "0",
    targetOrigins: String = "[\"$DEFAULT_ORIGIN\"]",
    extraFields: String = DEFAULT_EXTRA,
): String = declarationJson(ruleJson(method, targetOrigins, extraFields))

class WebviewCaptureTest {

    // ------------------------------------------------------------------
    // 上游 webview_capture.rs:347-383 的两个样例（DeepSeek / MonkeyCode 风格）
    // ------------------------------------------------------------------

    @Test
    fun validatesUpstreamDeepseekAndMonkeycodeStyleRules() {
        val deepseek = requireNotNull(parseDeclaration(
            """
            {
              "version": 1,
              "rules": [{
                "method": 1,
                "target_origins": ["https://chat.deepseek.com"],
                "allowed_hosts": ["accounts.google.com", "appleid.apple.com"],
                "cookie_domains": ["deepseek.com", "chat.deepseek.com"],
                "local_storage_keys": ["userToken"],
                "required_storage_keys": ["userToken"],
                "include_user_agent": true,
                "stable_ms": 4000
              }]
            }
            """.trimIndent(),
        )) { "deepseek declaration should parse" }
        assertEquals(1uL, deepseek.version)
        assertEquals(1, deepseek.rules.size)
        val deepseekRule = deepseek.rules[0]
        assertEquals(1uL, deepseekRule.method)
        assertEquals(listOf("https://chat.deepseek.com"), deepseekRule.targetOrigins)
        assertEquals(listOf("accounts.google.com", "appleid.apple.com"), deepseekRule.allowedHosts)
        assertEquals(listOf("deepseek.com", "chat.deepseek.com"), deepseekRule.cookieDomains)
        assertTrue(deepseekRule.cookieNames.isEmpty())
        assertFalse(deepseekRule.cookieAllPaths)
        assertTrue(deepseekRule.requiredCookies.isEmpty())
        assertEquals(listOf("userToken"), deepseekRule.localStorageKeys)
        assertEquals(listOf("userToken"), deepseekRule.requiredStorageKeys)
        assertTrue(deepseekRule.includeUserAgent)
        assertEquals(4000uL, deepseekRule.stableMs)
        assertFalse(deepseekRule.allowHttpsPopups)
        assertNull(deepseek.validate(listOf("https://chat.deepseek.com")))
        assertEquals(deepseekRule, deepseek.ruleForMethod(1uL))
        assertNull(deepseek.ruleForMethod(0uL))
        assertNull(deepseek.ruleForMethod(2uL))

        val monkeycode = requireNotNull(parseDeclaration(
            """
            {
              "version": 1,
              "rules": [{
                "method": 0,
                "target_origins": ["https://monkeycode-ai.com"],
                "allowed_hosts": ["baizhi.cloud"],
                "cookie_domains": ["monkeycode-ai.com"],
                "cookie_names": ["monkeycode_ai_session"],
                "required_cookies": ["monkeycode_ai_session"],
                "allow_https_popups": true
              }]
            }
            """.trimIndent(),
        )) { "monkeycode declaration should parse" }
        assertEquals(listOf("https://monkeycode-ai.com"), monkeycode.rules[0].targetOrigins)
        assertEquals(listOf("monkeycode_ai_session"), monkeycode.rules[0].cookieNames)
        assertEquals(listOf("monkeycode_ai_session"), monkeycode.rules[0].requiredCookies)
        assertTrue(monkeycode.rules[0].allowHttpsPopups)
        assertFalse(monkeycode.rules[0].includeUserAgent)
        assertEquals(0uL, monkeycode.rules[0].stableMs)
        assertNull(monkeycode.validate(listOf("https://monkeycode-ai.com")))
        assertEquals(monkeycode.rules[0], monkeycode.ruleForMethod(0uL))
    }

    // ------------------------------------------------------------------
    // 上游 webview_capture.rs:385-434 的拒绝样例
    // ------------------------------------------------------------------

    @Test
    fun rejectsUpstreamCrossSiteMissingOriginsAndBadKeyCases() {
        val ssoCookie = parseDeclaration(
            validDeclarationJson(
                targetOrigins = "[\"https://chat.example.com\"]",
                extraFields = ",\"allowed_hosts\":[\"accounts.google.com\"],\"cookie_domains\":[\"google.com\"],\"required_cookies\":[\"SID\"]",
            ),
        )!!
        assertEquals(SAME_SITE_ERROR, ssoCookie.validate(listOf("https://chat.example.com")))

        val unallowedOrigin = parseDeclaration(validDeclarationJson())!!
        assertEquals(NOT_DECLARED_ERROR, unallowedOrigin.validate(listOf("https://other.example.com")))

        val noRequired = parseDeclaration(
            validDeclarationJson(extraFields = ",\"cookie_domains\":[\"example.com\"]"),
        )!!
        assertEquals(NEED_COMPLETION_ERROR, noRequired.validate(listOf("https://chat.example.com")))

        val badStorageKey = parseDeclaration(
            validDeclarationJson(extraFields = ",\"local_storage_keys\":[\"bad'key\"],\"required_storage_keys\":[\"bad'key\"]"),
        )!!
        assertEquals(STORAGE_KEYS_INVALID_ERROR, badStorageKey.validate(listOf("https://chat.example.com")))
    }

    // ------------------------------------------------------------------
    // 版本、规则数量与登录方式索引
    // ------------------------------------------------------------------

    @Test
    fun enforcesVersionAndRuleCountLimits() {
        assertEquals(VERSION_OR_RULES_ERROR, parseDeclaration(validDeclarationJson())!!.let { it.copy(version = 0uL) }.validate(DEFAULT_MANIFEST))
        assertEquals(VERSION_OR_RULES_ERROR, parseDeclaration(validDeclarationJson())!!.let { it.copy(version = 2uL) }.validate(DEFAULT_MANIFEST))
        assertEquals(VERSION_OR_RULES_ERROR, parseDeclaration(validDeclarationJson())!!.let { it.copy(version = 4_294_967_295uL) }.validate(DEFAULT_MANIFEST))
        assertEquals(VERSION_OR_RULES_ERROR, parseDeclaration(declarationJson())!!.validate(DEFAULT_MANIFEST))

        val four = Array(4) { ruleJson(method = it.toString(), targetOrigins = "[\"https://chat$it.example.com\"]") }
        val fourOrigins = (0 until 4).map { "https://chat$it.example.com" }
        assertNull(parseDeclaration(declarationJson(*four))!!.validate(fourOrigins))

        val five = Array(5) { ruleJson(method = it.toString(), targetOrigins = "[\"https://chat$it.example.com\"]") }
        val fiveOrigins = (0 until 5).map { "https://chat$it.example.com" }
        assertEquals(VERSION_OR_RULES_ERROR, parseDeclaration(declarationJson(*five))!!.validate(fiveOrigins))
    }

    @Test
    fun rejectsDuplicateMethodIndexesAcrossRules() {
        val duplicate = parseDeclaration(declarationJson(ruleJson(method = "3"), ruleJson(method = "3")))!!
        assertEquals(DUPLICATE_METHOD_ERROR, duplicate.validate(DEFAULT_MANIFEST))

        // 两个规则的 target_origins 不同也仍然因重复的登录方式索引被拒绝（唯一性检查先于规则内容校验）。
        val duplicateDifferentOrigins = parseDeclaration(
            declarationJson(
                ruleJson(method = "3", targetOrigins = "[\"https://a.example.com\"]"),
                ruleJson(method = "3", targetOrigins = "[\"https://b.example.com\"]"),
            ),
        )!!
        assertEquals(DUPLICATE_METHOD_ERROR, duplicateDifferentOrigins.validate(listOf("https://a.example.com", "https://b.example.com")))

        assertNull(parseDeclaration(declarationJson(ruleJson(method = "3")))!!.validate(DEFAULT_MANIFEST))
    }

    @Test
    fun methodIndexUsesJsSafeIntegerBoundNotAFixedAllowlist() {
        // 上游没有固定枚举白名单：0、42 与 2^53-1 都合法。
        assertNull(validateRule(method = "0"))
        assertNull(validateRule(method = "42"))
        assertNull(validateRule(method = "9007199254740991"))
        assertEquals(METHOD_ERROR, validateRule(method = "9007199254740992"))
        assertEquals(METHOD_ERROR, validateRule(method = "18446744073709551615"))
    }

    // ------------------------------------------------------------------
    // target_origins
    // ------------------------------------------------------------------

    @Test
    fun targetOriginsCountUniquenessAndExactOriginRules() {
        val four = "[\"https://a.example.com\",\"https://b.example.com\",\"https://c.example.com\",\"https://d.example.com\"]"
        val fourManifest = listOf("https://a.example.com", "https://b.example.com", "https://c.example.com", "https://d.example.com")
        assertNull(validateRule(targetOrigins = four, manifestOrigins = fourManifest))

        val five = "[\"https://a.example.com\",\"https://b.example.com\",\"https://c.example.com\",\"https://d.example.com\",\"https://e.example.com\"]"
        assertEquals(TARGET_ORIGINS_COUNT_ERROR, validateRule(targetOrigins = five, manifestOrigins = fourManifest))
        assertEquals(TARGET_ORIGINS_COUNT_ERROR, validateRule(targetOrigins = "[]", manifestOrigins = fourManifest))

        // 重复（即使都合法且都在 manifest 中）或混合非法项一律是“唯一公网精确 HTTPS 来源”错误。
        assertEquals(
            UNIQUE_PUBLIC_HTTPS_ERROR,
            validateRule(targetOrigins = "[\"https://a.example.com\",\"https://a.example.com\"]", manifestOrigins = fourManifest),
        )
        assertEquals(
            UNIQUE_PUBLIC_HTTPS_ERROR,
            validateRule(targetOrigins = "[\"https://a.example.com\",\"http://b.example.com\"]", manifestOrigins = fourManifest),
        )

        val invalidOrigins = listOf(
            "http://chat.example.com",
            "https://chat.example.com:8443",
            "https://chat.example.com:443",
            "https://chat.example.com/",
            "https://chat.example.com/login",
            "https://chat.example.com?x=1",
            "https://chat.example.com?",
            "https://chat.example.com#frag",
            "https://chat.example.com#",
            "https://user:pass@chat.example.com",
            "https://user@chat.example.com",
            "https://chat.example.com@evil.example.com",
            "https://CHAT.example.com",
            "https://Chat.example.com",
            "https://localhost",
            "https://sub.localhost",
            "https://foo.local",
            "https://foo.internal",
            "https://foo.home.arpa",
            "https://foo.localdomain",
            "https://127.0.0.1",
            "https://10.0.0.1",
            "https://[::1]",
            "https://intranet",
            "https://-bad.example.com",
            "https://bad-.example.com",
            "https://bad_host.example.com",
            "https://a..example.com",
            "https://example.com.",
            "https://.example.com",
            "chat.example.com",
            "ftp://chat.example.com",
            "wss://chat.example.com",
            "https://例子.测试",
            "",
        )
        for (origin in invalidOrigins) {
            val targetOrigins = "[${jsonString(origin)}]"
            assertEquals(
                "origin should be rejected: $origin",
                UNIQUE_PUBLIC_HTTPS_ERROR,
                validateRule(targetOrigins = targetOrigins, manifestOrigins = listOf(origin)),
            )
        }
    }

    @Test
    fun targetOriginsMustBelongToManifestOriginsIncludingControlledWildcard() {
        assertEquals(NOT_DECLARED_ERROR, validateRule(manifestOrigins = listOf("https://other.example.com")))
        assertNull(validateRule(manifestOrigins = listOf("https://chat.example.com")))
        // 受控单级子域通配来源 https://*.example.com 覆盖 https://chat.example.com
        assertNull(validateRule(manifestOrigins = listOf("https://*.example.com")))
        // 裸域不是单级子域
        assertEquals(
            NOT_DECLARED_ERROR,
            validateRule(targetOrigins = "[\"https://example.com\"]", manifestOrigins = listOf("https://*.example.com")),
        )
        // 多级子域不被单级通配匹配
        assertEquals(
            NOT_DECLARED_ERROR,
            validateRule(targetOrigins = "[\"https://a.b.example.com\"]", manifestOrigins = listOf("https://*.example.com")),
        )
        // 通配基域本身必须通过 origin_policy 的受控校验：公共后缀 / 共享托管域不能作为通配基域
        assertEquals(
            NOT_DECLARED_ERROR,
            validateRule(targetOrigins = "[\"https://chat.co.uk\"]", manifestOrigins = listOf("https://*.co.uk")),
        )
        assertEquals(
            NOT_DECLARED_ERROR,
            validateRule(targetOrigins = "[\"https://app.github.io\"]", manifestOrigins = listOf("https://*.github.io")),
        )
        // 无效的通配条目被忽略，但同一 manifest 中的精确来源仍可命中
        assertNull(validateRule(manifestOrigins = listOf("https://*.co.uk", "https://chat.example.com")))
        // manifest origins 是精确字符串比较：显式 :443 不是规范化来源
        assertEquals(NOT_DECLARED_ERROR, validateRule(manifestOrigins = listOf("https://chat.example.com:443")))
    }

    // ------------------------------------------------------------------
    // allowed_hosts
    // ------------------------------------------------------------------

    @Test
    fun allowedHostsMustBeLowerCasePublicDnsNamesWithinLimit() {
        fun hosts(count: Int): String = (0 until count).joinToString(",") { jsonString("h$it.example.com") }

        assertNull(
            validateRule(
                extraFields = ",\"cookie_domains\":[\"example.com\"],\"required_cookies\":[\"session\"],\"allowed_hosts\":[${hosts(16)}]",
            ),
        )
        assertEquals(
            ALLOWED_HOSTS_COUNT_ERROR,
            validateRule(
                extraFields = ",\"cookie_domains\":[\"example.com\"],\"required_cookies\":[\"session\"],\"allowed_hosts\":[${hosts(17)}]",
            ),
        )

        val invalidHosts = listOf(
            "",
            "localhost",
            "chat.localhost",
            "example.local",
            "example.internal",
            "example.home.arpa",
            "example.localdomain",
            "127.0.0.1",
            "::1",
            "intranet",
            "chat.example.com.",
            ".example.com",
            "a..example.com",
            "Chat.example.com",
            "bad_host.example.com",
            "-bad.example.com",
            "bad-.example.com",
            "a".repeat(64) + ".example.com",
            "example.com:443",
            "https://example.com",
            "例子.测试",
            // 63*4+3 = 255 > 253
            (0 until 4).joinToString(".") { "a".repeat(63) },
        )
        for (host in invalidHosts) {
            val fields = ",\"cookie_domains\":[\"example.com\"],\"required_cookies\":[\"session\"],\"allowed_hosts\":[${jsonString(host)}]"
            assertEquals("host should be rejected: $host", ALLOWED_HOSTS_INVALID_ERROR, validateRule(extraFields = fields))
        }

        // 合法的非目标主机（SSO 跳转域名、无 cookie 声明需求）只要通过公网主机校验即可
        assertNull(
            validateRule(
                extraFields = ",\"allowed_hosts\":[\"accounts.google.com\",\"appleid.apple.com\",\"baizhi.cloud\"],\"cookie_domains\":[\"example.com\"],\"required_cookies\":[\"session\"]",
            ),
        )
    }

    // ------------------------------------------------------------------
    // cookie_domains
    // ------------------------------------------------------------------

    @Test
    fun cookieDomainsMustBeUniqueAfterDotTrimAndSameSiteWithinLimit() {
        val deepHost = "s1.s2.s3.s4.s5.s6.s7.chat.example.com"
        val deepOrigin = "https://$deepHost"
        val domains8 = listOf(
            "example.com",
            "chat.example.com",
            "s7.chat.example.com",
            "s6.s7.chat.example.com",
            "s5.s6.s7.chat.example.com",
            "s4.s5.s6.s7.chat.example.com",
            "s3.s4.s5.s6.s7.chat.example.com",
            "s2.s3.s4.s5.s6.s7.chat.example.com",
        )
        assertNull(
            validateRule(
                targetOrigins = "[\"$deepOrigin\"]",
                extraFields = ",\"cookie_domains\":[${domains8.joinToString(",") { jsonString(it) }}],\"required_cookies\":[\"session\"]",
                manifestOrigins = listOf(deepOrigin),
            ),
        )
        val domains9 = domains8 + deepHost
        assertEquals(
            COOKIE_DOMAINS_COUNT_ERROR,
            validateRule(
                targetOrigins = "[\"$deepOrigin\"]",
                extraFields = ",\"cookie_domains\":[${domains9.joinToString(",") { jsonString(it) }}],\"required_cookies\":[\"session\"]",
                manifestOrigins = listOf(deepOrigin),
            ),
        )

        // 前导点被裁掉后再判重：.example.com 与 example.com 视为重复。
        assertEquals(
            SAME_SITE_ERROR,
            validateRule(extraFields = ",\"cookie_domains\":[\".example.com\",\"example.com\"],\"required_cookies\":[\"session\"]"),
        )
        assertEquals(
            SAME_SITE_ERROR,
            validateRule(extraFields = ",\"cookie_domains\":[\"..example.com\",\"example.com\"],\"required_cookies\":[\"session\"]"),
        )

        val rejectedDomains = listOf(
            "google.com",
            "accounts.google.com",
            ".google.com",
            "evil-example.com",
            "notexample.com",
            "example.com.evil.com",
            "login.example.com", // 比目标主机更深，不覆盖 chat.example.com
            "localhost",
            "127.0.0.1",
            "",
            "Example.com",
            "example..com",
            "com",
        )
        for (domain in rejectedDomains) {
            val fields = ",\"cookie_domains\":[${jsonString(domain)}],\"required_cookies\":[\"session\"]"
            assertEquals("cookie domain should be rejected: $domain", SAME_SITE_ERROR, validateRule(extraFields = fields))
        }

        // 目标主机自身与它的上级注册域都合法；前导点允许。
        assertNull(validateRule(extraFields = ",\"cookie_domains\":[\".example.com\"],\"required_cookies\":[\"session\"]"))
        assertNull(validateRule(extraFields = ",\"cookie_domains\":[\"chat.example.com\"],\"required_cookies\":[\"session\"]"))
    }

    // ------------------------------------------------------------------
    // cookie_names / required_cookies
    // ------------------------------------------------------------------

    @Test
    fun cookieNamesAndRequiredCookiesFollowUpstreamValidationOrder() {
        fun names(count: Int, prefix: String = "c"): String =
            (0 until count).joinToString(",") { jsonString("$prefix$it") }

        assertNull(
            validateRule(
                extraFields = ",\"cookie_domains\":[\"example.com\"],\"cookie_names\":[${names(32)}],\"required_cookies\":[\"c0\"]",
            ),
        )
        assertEquals(
            COOKIE_NAMES_COUNT_ERROR,
            validateRule(
                extraFields = ",\"cookie_domains\":[\"example.com\"],\"cookie_names\":[${names(33)}],\"required_cookies\":[\"c0\"]",
            ),
        )
        assertEquals(
            COOKIE_NAMES_INVALID_ERROR,
            validateRule(
                extraFields = ",\"cookie_domains\":[\"example.com\"],\"cookie_names\":[\"a\",\"a\"],\"required_cookies\":[\"session\"]",
            ),
        )

        val invalidNames = listOf("", "a;b", "a=b", "a,b", "a b", "a\tb", "café", "a".repeat(129))
        for (name in invalidNames) {
            val fields = ",\"cookie_domains\":[\"example.com\"],\"cookie_names\":[${jsonString(name)}],\"required_cookies\":[\"session\"]"
            assertEquals("cookie name should be rejected: $name", COOKIE_NAMES_INVALID_ERROR, validateRule(extraFields = fields))
        }

        // required_cookies 上限 8；cookie_names 为空时 required_cookies 不必出现在名单里。
        assertNull(validateRule(extraFields = ",\"cookie_domains\":[\"example.com\"],\"required_cookies\":[${names(8, "r")}]"))
        assertEquals(
            REQUIRED_COOKIES_COUNT_ERROR,
            validateRule(extraFields = ",\"cookie_domains\":[\"example.com\"],\"required_cookies\":[${names(9, "r")}]"),
        )

        // 声明了 required_cookies 却没有 cookie_domains（即使有 localStorage 完成条件）→ 先报 domains 缺失。
        assertEquals(
            REQUIRED_COOKIES_WITHOUT_DOMAINS_ERROR,
            validateRule(extraFields = ",\"required_cookies\":[\"session\"],\"local_storage_keys\":[\"token\"],\"required_storage_keys\":[\"token\"]"),
        )

        // required_cookies 自身名称校验 / 判重
        assertEquals(
            REQUIRED_COOKIES_INVALID_ERROR,
            validateRule(extraFields = ",\"cookie_domains\":[\"example.com\"],\"required_cookies\":[\"bad cookie\"]"),
        )
        assertEquals(
            REQUIRED_COOKIES_INVALID_ERROR,
            validateRule(extraFields = ",\"cookie_domains\":[\"example.com\"],\"required_cookies\":[\"a\",\"a\"]"),
        )

        // cookie_names 非空时，required_cookies 必须是其子集
        assertEquals(
            REQUIRED_COOKIES_NOT_IN_NAMES_ERROR,
            validateRule(
                extraFields = ",\"cookie_domains\":[\"example.com\"],\"cookie_names\":[\"a\"],\"required_cookies\":[\"b\"]",
            ),
        )
        assertNull(
            validateRule(
                extraFields = ",\"cookie_domains\":[\"example.com\"],\"cookie_names\":[\"a\",\"b\"],\"required_cookies\":[\"a\",\"b\"]",
            ),
        )
    }

    // ------------------------------------------------------------------
    // local_storage_keys / required_storage_keys
    // ------------------------------------------------------------------

    @Test
    fun localStorageKeysAndRequiredStorageKeysFollowUpstreamRules() {
        fun keys(count: Int, prefix: String = "k"): String =
            (0 until count).joinToString(",") { jsonString("$prefix$it") }

        assertNull(
            validateRule(extraFields = ",\"local_storage_keys\":[${keys(16)}],\"required_storage_keys\":[\"k0\"]"),
        )
        assertEquals(
            STORAGE_KEYS_COUNT_ERROR,
            validateRule(extraFields = ",\"local_storage_keys\":[${keys(17)}],\"required_storage_keys\":[\"k0\"]"),
        )
        assertEquals(
            STORAGE_KEYS_INVALID_ERROR,
            validateRule(
                extraFields = ",\"local_storage_keys\":[\"token\",\"token\"],\"required_storage_keys\":[\"token\"]",
            ),
        )

        val invalidKeys = listOf("", "a b", "a\tb", "a'b", "a\"b", "a\\b", "café", "a".repeat(129), "a\u0000b")
        for (key in invalidKeys) {
            val fields = ",\"local_storage_keys\":[${jsonString(key)}],\"required_storage_keys\":[${jsonString(key)}]"
            assertEquals("storage key should be rejected: $key", STORAGE_KEYS_INVALID_ERROR, validateRule(extraFields = fields))
        }

        // required_storage_keys 上限 8：9 个且都是 local 子集时命中数量错误。
        assertEquals(
            REQUIRED_STORAGE_COUNT_ERROR,
            validateRule(extraFields = ",\"local_storage_keys\":[${keys(9)}],\"required_storage_keys\":[${keys(9)}]"),
        )
        // 必须是 local_storage_keys 子集；重复的 required 键也按子集/唯一性错误处理。
        assertEquals(
            REQUIRED_STORAGE_SUBSET_ERROR,
            validateRule(extraFields = ",\"local_storage_keys\":[\"token\"],\"required_storage_keys\":[\"other\"]"),
        )
        assertEquals(
            REQUIRED_STORAGE_SUBSET_ERROR,
            validateRule(extraFields = ",\"required_storage_keys\":[\"token\"]"),
        )
        assertEquals(
            REQUIRED_STORAGE_SUBSET_ERROR,
            validateRule(extraFields = ",\"local_storage_keys\":[\"token\"],\"required_storage_keys\":[\"token\",\"token\"]"),
        )
        // 合法 token 名的键集合（含 $ . - _ 等可见 ASCII）
        assertNull(
            validateRule(
                extraFields = ",\"local_storage_keys\":[\"userToken\",\"auth.token\",\"sb-x\${y}\"],\"required_storage_keys\":[\"auth.token\"]",
            ),
        )
    }

    // ------------------------------------------------------------------
    // 来源/完成条件与 stable_ms
    // ------------------------------------------------------------------

    @Test
    fun requiresASourceAndACompletionConditionAndStableMsWithinBound() {
        // 只有 allowed_hosts，没有任何 cookie_domains / local_storage_keys 来源。
        assertEquals(
            NEED_SOURCE_ERROR,
            validateRule(extraFields = ",\"allowed_hosts\":[\"accounts.google.com\"]"),
        )
        // 仅有 cookie_domains 或仅有 local_storage_keys 都满足“来源”条件。
        assertNull(validateRule(extraFields = ",\"cookie_domains\":[\"example.com\"],\"required_cookies\":[\"session\"]"))
        assertNull(validateRule(extraFields = ",\"local_storage_keys\":[\"userToken\"],\"required_storage_keys\":[\"userToken\"]"))

        // 有来源但没有任何完成条件。
        assertEquals(
            NEED_COMPLETION_ERROR,
            validateRule(extraFields = ",\"cookie_domains\":[\"example.com\"]"),
        )
        assertEquals(
            NEED_COMPLETION_ERROR,
            validateRule(extraFields = ",\"local_storage_keys\":[\"userToken\"]"),
        )

        // 两种来源 + 任一完成条件均可。
        assertNull(
            validateRule(
                extraFields = ",\"cookie_domains\":[\"example.com\"],\"local_storage_keys\":[\"userToken\"],\"required_storage_keys\":[\"userToken\"]",
            ),
        )
        assertNull(
            validateRule(
                extraFields = ",\"cookie_domains\":[\"example.com\"],\"local_storage_keys\":[\"userToken\"],\"required_cookies\":[\"session\"]",
            ),
        )

        // stable_ms 边界：0 与 10000 合法，10001 拒绝。
        assertNull(validateRule(extraFields = "$DEFAULT_EXTRA,\"stable_ms\":0"))
        assertNull(validateRule(extraFields = "$DEFAULT_EXTRA,\"stable_ms\":10000"))
        assertEquals(STABLE_MS_ERROR, validateRule(extraFields = "$DEFAULT_EXTRA,\"stable_ms\":10001"))
    }

    // ------------------------------------------------------------------
    // 缺省值与布尔开关
    // ------------------------------------------------------------------

    @Test
    fun optionalCaptureFieldsDefaultLikeSerdeDefault() {
        val declaration = requireNotNull(parseDeclaration(
            """
            {
              "version": 1,
              "rules": [{
                "method": 7,
                "target_origins": ["https://chat.example.com"],
                "cookie_domains": ["example.com"],
                "required_cookies": ["session"]
              }]
            }
            """.trimIndent(),
        )) { "declaration should parse" }
        val rule = declaration.rules.single()
        assertEquals(7uL, rule.method)
        assertTrue(rule.allowedHosts.isEmpty())
        assertTrue(rule.cookieNames.isEmpty())
        assertFalse(rule.cookieAllPaths)
        assertTrue(rule.requiredStorageKeys.isEmpty())
        assertTrue(rule.localStorageKeys.isEmpty())
        assertFalse(rule.includeUserAgent)
        assertEquals(0uL, rule.stableMs)
        assertFalse(rule.allowHttpsPopups)
        assertNull(declaration.validate(DEFAULT_MANIFEST))

        val explicit = parseDeclaration(
            validDeclarationJson(
                extraFields = "$DEFAULT_EXTRA,\"cookie_all_paths\":true,\"include_user_agent\":true,\"allow_https_popups\":true",
            ),
        )!!
        val explicitRule = explicit.rules.single()
        assertTrue(explicitRule.cookieAllPaths)
        assertTrue(explicitRule.includeUserAgent)
        assertTrue(explicitRule.allowHttpsPopups)
        assertNull(explicit.validate(DEFAULT_MANIFEST))
    }

    // ------------------------------------------------------------------
    // serde 语义：deny_unknown_fields / 必填字段 / 严格类型
    // ------------------------------------------------------------------

    @Test
    fun parseRejectsUnknownFieldsMissingFieldsAndWrongTypes() {
        val validRule = ruleJson()
        assertNotNull(parseDeclaration(declarationJson(validRule)))

        val malformed = listOf(
            // 顶层或规则不是对象
            "[]",
            "null",
            "\"text\"",
            "0",
            """{"version":1,"rules":[null]}""",
            """{"version":1,"rules":[[]]}""",
            // 缺失必填字段
            """{"rules":[{"method":0,"target_origins":["https://chat.example.com"]}]}""",
            """{"version":1}""",
            """{"version":1,"rules":null}""",
            """{"version":1,"rules":{}}""",
            """{"version":1,"rules":[{"target_origins":["https://chat.example.com"]}]}""",
            """{"version":1,"rules":[{"method":0}]}""",
            // deny_unknown_fields
            """{"version":1,"rules":[$validRule],"extra":true}""",
            """{"version":1,"rules":[{"method":0,"target_origins":["https://chat.example.com"],"custom_script":"alert(1)"}]}""",
            """{"version":1,"rules":[{"method":0,"target_origins":["https://chat.example.com"],"required_cookie":["x"]}]}""",
            // version: u32，只接受 JSON 整数
            """{"version":"1","rules":[$validRule]}""",
            """{"version":1.0,"rules":[$validRule]}""",
            """{"version":1e0,"rules":[$validRule]}""",
            """{"version":-1,"rules":[$validRule]}""",
            """{"version":4294967296,"rules":[$validRule]}""",
            """{"version":true,"rules":[$validRule]}""",
            """{"version":null,"rules":[$validRule]}""",
            // method / stable_ms: u64，只接受 JSON 非负整数
            """{"version":1,"rules":[{"method":"0","target_origins":["https://chat.example.com"]}]}""",
            """{"version":1,"rules":[{"method":-1,"target_origins":["https://chat.example.com"]}]}""",
            """{"version":1,"rules":[{"method":0.0,"target_origins":["https://chat.example.com"]}]}""",
            """{"version":1,"rules":[{"method":1e2,"target_origins":["https://chat.example.com"]}]}""",
            """{"version":1,"rules":[{"method":18446744073709551616,"target_origins":["https://chat.example.com"]}]}""",
            """{"version":1,"rules":[{"method":null,"target_origins":["https://chat.example.com"]}]}""",
            """{"version":1,"rules":[{"method":0,"target_origins":["https://chat.example.com"],"stable_ms":"4000"}]}""",
            """{"version":1,"rules":[{"method":0,"target_origins":["https://chat.example.com"],"stable_ms":-1}]}""",
            """{"version":1,"rules":[{"method":0,"target_origins":["https://chat.example.com"],"stable_ms":4000.5}]}""",
            """{"version":1,"rules":[{"method":0,"target_origins":["https://chat.example.com"],"stable_ms":18446744073709551616}]}""",
            // 字符串数组字段
            """{"version":1,"rules":[{"method":0,"target_origins":"https://chat.example.com"}]}""",
            """{"version":1,"rules":[{"method":0,"target_origins":[1]}]}""",
            """{"version":1,"rules":[{"method":0,"target_origins":[null]}]}""",
            """{"version":1,"rules":[{"method":0,"target_origins":["https://chat.example.com"],"allowed_hosts":"example.com"}]}""",
            """{"version":1,"rules":[{"method":0,"target_origins":["https://chat.example.com"],"allowed_hosts":null}]}""",
            """{"version":1,"rules":[{"method":0,"target_origins":["https://chat.example.com"],"cookie_domains":[1]}]}""",
            """{"version":1,"rules":[{"method":0,"target_origins":["https://chat.example.com"],"cookie_names":[true]}]}""",
            """{"version":1,"rules":[{"method":0,"target_origins":["https://chat.example.com"],"required_cookies":[[]]}]}""",
            """{"version":1,"rules":[{"method":0,"target_origins":["https://chat.example.com"],"local_storage_keys":{}}]}""",
            """{"version":1,"rules":[{"method":0,"target_origins":["https://chat.example.com"],"required_storage_keys":"k"}]}""",
            // 布尔字段只接受 JSON true/false
            """{"version":1,"rules":[{"method":0,"target_origins":["https://chat.example.com"],"cookie_all_paths":"true"}]}""",
            """{"version":1,"rules":[{"method":0,"target_origins":["https://chat.example.com"],"cookie_all_paths":1}]}""",
            """{"version":1,"rules":[{"method":0,"target_origins":["https://chat.example.com"],"include_user_agent":"false"}]}""",
            """{"version":1,"rules":[{"method":0,"target_origins":["https://chat.example.com"],"include_user_agent":null}]}""",
            """{"version":1,"rules":[{"method":0,"target_origins":["https://chat.example.com"],"allow_https_popups":0}]}""",
            """{"version":1,"rules":[{"method":0,"target_origins":["https://chat.example.com"],"allow_https_popups":"true"}]}""",
        )
        for (json in malformed) {
            assertNull("should be malformed: $json", parseDeclaration(json))
        }
    }

    @Test
    fun parseOrNullHandlesBlankInvalidAndTrailingText() {
        val text = validDeclarationJson()
        assertNotNull(WebviewCaptureDeclaration.parseOrNull(text))
        assertNull(WebviewCaptureDeclaration.parseOrNull(null))
        assertNull(WebviewCaptureDeclaration.parseOrNull(""))
        assertNull(WebviewCaptureDeclaration.parseOrNull("   "))
        assertNull(WebviewCaptureDeclaration.parseOrNull("{"))
        assertNull(WebviewCaptureDeclaration.parseOrNull(text + " trailing"))
        assertNull(WebviewCaptureDeclaration.parseOrNull("""{"version":1,"rules":[]} trailing"""))
        // 解析成功但语义无效（rules 为空 / version != 1）仍返回对象，由 validate 拒绝。
        val emptyRules = WebviewCaptureDeclaration.parseOrNull("""{"version":1,"rules":[]}""")
        assertNotNull(emptyRules)
        assertEquals(VERSION_OR_RULES_ERROR, emptyRules!!.validate(DEFAULT_MANIFEST))
        val wrongVersion = WebviewCaptureDeclaration.parseOrNull(validDeclarationJson().replace("\"version\":1", "\"version\":2"))
        assertNotNull(wrongVersion)
        assertEquals(VERSION_OR_RULES_ERROR, wrongVersion!!.validate(DEFAULT_MANIFEST))
    }

    // ------------------------------------------------------------------
    // 运行期回包规则的二次校验（上游 parse_runtime_rule）
    // ------------------------------------------------------------------

    @Test
    fun runtimeRuleValidationParsesAndValidatesWithoutManifestOrigins() {
        assertNull(validateWebviewCaptureRuntimeRule(Json.parseToJsonElement(ruleJson())))

        // 格式无效（未知字段）→ “网页抓登录声明格式无效”
        assertEquals(
            DECLARATION_FORMAT_ERROR,
            validateWebviewCaptureRuntimeRule(
                Json.parseToJsonElement("""{"method":0,"target_origins":["https://chat.example.com"],"unknown":1}"""),
            ),
        )
        assertEquals(DECLARATION_FORMAT_ERROR, validateWebviewCaptureRuntimeRule(Json.parseToJsonElement("[]")))
        assertEquals(DECLARATION_FORMAT_ERROR, validateWebviewCaptureRuntimeRule(JsonNull))

        // 格式合法但校验失败 → 对应的规则错误文案
        assertEquals(METHOD_ERROR, validateWebviewCaptureRuntimeRule(Json.parseToJsonElement(ruleJson(method = "9007199254740992"))))
        assertEquals(
            NEED_COMPLETION_ERROR,
            validateWebviewCaptureRuntimeRule(
                Json.parseToJsonElement(ruleJson(extraFields = ",\"cookie_domains\":[\"example.com\"]")),
            ),
        )

        // 运行期规则不比对 manifest origins：任意公网 HTTPS 来源都可通过（由宿主按声明另行校验）。
        val otherSite = ruleJson(
            targetOrigins = "[\"https://login.other-domain.com\"]",
            extraFields = ",\"cookie_domains\":[\"other-domain.com\"],\"required_cookies\":[\"sid\"]",
        )
        assertNull(validateWebviewCaptureRuntimeRule(Json.parseToJsonElement(otherSite)))
    }

    // ------------------------------------------------------------------
    // manifest.rs:284-289 的能力/声明配对与 origins 校验
    // ------------------------------------------------------------------

    @Test
    fun manifestPairingMirrorsUpstreamManifestValidation() {
        val validElement = Json.parseToJsonElement(validDeclarationJson())
        val capability = listOf(WEBVIEW_CAPTURE_CAPABILITY)

        assertNull(validateWebviewCaptureManifest(capability, DEFAULT_MANIFEST, validElement))
        // 声明了规则但未声明能力 / 声明了能力但没有规则 → 配对错误
        assertEquals(MANIFEST_PAIRING_ERROR, validateWebviewCaptureManifest(emptyList(), DEFAULT_MANIFEST, validElement))
        assertEquals(MANIFEST_PAIRING_ERROR, validateWebviewCaptureManifest(capability, DEFAULT_MANIFEST, null))
        assertEquals(MANIFEST_PAIRING_ERROR, validateWebviewCaptureManifest(capability, DEFAULT_MANIFEST, JsonNull))
        // 两者都没有 → 通过（与网页抓登录无关的普通插件）
        assertNull(validateWebviewCaptureManifest(emptyList(), DEFAULT_MANIFEST, null))
        assertNull(validateWebviewCaptureManifest(emptyList(), DEFAULT_MANIFEST, JsonNull))

        // 字段格式无效在任何情况下都是清单格式错误（serde 先于配对检查失败）
        val malformed = Json.parseToJsonElement(
            """{"version":1,"rules":[{"method":0,"target_origins":["https://chat.example.com"],"extra":1}]}""",
        )
        assertEquals(MANIFEST_FORMAT_ERROR, validateWebviewCaptureManifest(capability, DEFAULT_MANIFEST, malformed))
        assertEquals(MANIFEST_FORMAT_ERROR, validateWebviewCaptureManifest(emptyList(), DEFAULT_MANIFEST, malformed))

        // 结构合法但语义无效 → 返回声明校验的错误，而不是清单格式错误
        val invalidDeclaration = Json.parseToJsonElement(
            validDeclarationJson(extraFields = ",\"cookie_domains\":[\"google.com\"],\"required_cookies\":[\"SID\"]"),
        )
        assertEquals(SAME_SITE_ERROR, validateWebviewCaptureManifest(capability, DEFAULT_MANIFEST, invalidDeclaration))

        // manifest origins 在清单入口同样生效
        assertEquals(NOT_DECLARED_ERROR, validateWebviewCaptureManifest(capability, listOf("https://other.example.com"), validElement))

        // requires 中的其他能力不影响配对
        assertNull(validateWebviewCaptureManifest(capability + "login.forms.v1", DEFAULT_MANIFEST, validElement))
    }

    // ------------------------------------------------------------------
    // contract()
    // ------------------------------------------------------------------

    @Test
    fun contractAdvertisesUpstreamLimitsAndDisablesCustomScripts() {
        val contract = webviewCaptureContract()
        assertEquals("login.webview-capture.v1", contract["capability"]?.jsonPrimitive?.content)
        assertEquals(1, contract["version"]?.jsonPrimitive?.int)
        assertEquals("webview_capture", contract["manifestField"]?.jsonPrimitive?.content)
        assertEquals("webviewCapture", contract["startResponseField"]?.jsonPrimitive?.content)
        assertEquals(false, contract["customScriptAllowed"]?.jsonPrimitive?.boolean)
        assertEquals(true, contract["cookieSameSiteOnly"]?.jsonPrimitive?.boolean)

        val limits = contract["limits"]!!.jsonObject
        assertEquals(4, limits["maxRules"]?.jsonPrimitive?.int)
        assertEquals(4, limits["maxTargetOrigins"]?.jsonPrimitive?.int)
        assertEquals(16, limits["maxAllowedHosts"]?.jsonPrimitive?.int)
        assertEquals(8, limits["maxCookieDomains"]?.jsonPrimitive?.int)
        assertEquals(32, limits["maxCookieNames"]?.jsonPrimitive?.int)
        assertEquals(8, limits["maxRequiredCookies"]?.jsonPrimitive?.int)
        assertEquals(16, limits["maxStorageKeys"]?.jsonPrimitive?.int)
        assertEquals(8, limits["maxRequiredStorageKeys"]?.jsonPrimitive?.int)
        assertEquals(10000, limits["maxStableMs"]?.jsonPrimitive?.int)

        // 常量与 contract 及上游常量一致
        assertEquals("login.webview-capture.v1", WEBVIEW_CAPTURE_CAPABILITY)
        assertEquals(4, MAX_WEBVIEW_CAPTURE_RULES)
        assertEquals(4, MAX_WEBVIEW_CAPTURE_TARGET_ORIGINS)
        assertEquals(16, MAX_WEBVIEW_CAPTURE_ALLOWED_HOSTS)
        assertEquals(8, MAX_WEBVIEW_CAPTURE_COOKIE_DOMAINS)
        assertEquals(32, MAX_WEBVIEW_CAPTURE_COOKIE_NAMES)
        assertEquals(8, MAX_WEBVIEW_CAPTURE_REQUIRED_COOKIES)
        assertEquals(16, MAX_WEBVIEW_CAPTURE_STORAGE_KEYS)
        assertEquals(8, MAX_WEBVIEW_CAPTURE_REQUIRED_STORAGE_KEYS)
        assertEquals(10000, MAX_WEBVIEW_CAPTURE_STABLE_MS)
        assertEquals(128, MAX_WEBVIEW_CAPTURE_COOKIE_NAME_LEN)
        assertEquals(128, MAX_WEBVIEW_CAPTURE_STORAGE_KEY_LEN)
        assertEquals(9_007_199_254_740_991uL, MAX_WEBVIEW_CAPTURE_METHOD_INDEX)
    }

    // ------------------------------------------------------------------
    // valid_public_https_origin / is_same_site_cookie_domain 公共纯函数
    // ------------------------------------------------------------------

    @Test
    fun validPublicHttpsOriginAcceptsOnlyCanonicalPublicHttpsOrigins() {
        val valid = listOf(
            "https://chat.deepseek.com",
            "https://monkeycode-ai.com",
            "https://a.b.example.com",
            "https://x-1.y2.example.co.uk",
            "https://123.example.com",
            "https://a.b",
        )
        for (origin in valid) {
            assertTrue("origin should be valid: $origin", validPublicHttpsOrigin(origin))
        }

        val invalid = listOf(
            "",
            "chat.deepseek.com",
            "http://chat.deepseek.com",
            "ftp://chat.deepseek.com",
            "wss://chat.deepseek.com",
            "https://chat.deepseek.com:8443",
            "https://chat.deepseek.com:443",
            "https://chat.deepseek.com/",
            "https://chat.deepseek.com/login",
            "https://chat.deepseek.com?x=1",
            "https://chat.deepseek.com?",
            "https://chat.deepseek.com#frag",
            "https://chat.deepseek.com#",
            "https://user:pass@chat.deepseek.com",
            "https://user@chat.deepseek.com",
            "https://CHAT.example.com",
            "https://Chat.example.com",
            "https://localhost",
            "https://sub.localhost",
            "https://foo.local",
            "https://foo.internal",
            "https://foo.home.arpa",
            "https://foo.localdomain",
            "https://127.0.0.1",
            "https://10.0.0.1",
            "https://[::1]",
            "https://intranet",
            "https://-bad.example.com",
            "https://bad-.example.com",
            "https://bad_host.example.com",
            "https://a..example.com",
            "https://example.com.",
            "https://.example.com",
            "https://例子.测试",
        )
        for (origin in invalid) {
            assertFalse("origin should be rejected: $origin", validPublicHttpsOrigin(origin))
        }
    }

    @Test
    fun sameSiteCookieDomainIsSuffixBasedAndRejectsThirdPartyDomains() {
        val origins = listOf("https://chat.deepseek.com")
        assertTrue(isSameSiteCookieDomain("deepseek.com", origins))
        assertTrue(isSameSiteCookieDomain(".deepseek.com", origins))
        assertTrue(isSameSiteCookieDomain("..deepseek.com", origins))
        assertTrue(isSameSiteCookieDomain("chat.deepseek.com", origins))
        assertFalse(isSameSiteCookieDomain("google.com", origins))
        assertFalse(isSameSiteCookieDomain("accounts.google.com", origins))
        assertFalse(isSameSiteCookieDomain(".google.com", origins))
        assertFalse(isSameSiteCookieDomain("evil-deepseek.com", origins))
        assertFalse(isSameSiteCookieDomain("deepseek.com.evil.com", origins))
        // 比目标主机更深、不覆盖目标主机的域不是同站 Cookie 域。
        assertFalse(isSameSiteCookieDomain("login.deepseek.com", origins))
        assertFalse(isSameSiteCookieDomain("com", origins))
        assertFalse(isSameSiteCookieDomain("localhost", origins))
        assertFalse(isSameSiteCookieDomain("127.0.0.1", origins))
        assertFalse(isSameSiteCookieDomain("", origins))
        assertFalse(isSameSiteCookieDomain("DeepSeek.com", origins))
        assertFalse(isSameSiteCookieDomain("deepseek.com", emptyList()))

        val deepTarget = listOf("https://a.b.deepseek.com")
        assertTrue(isSameSiteCookieDomain("deepseek.com", deepTarget))
        assertTrue(isSameSiteCookieDomain("b.deepseek.com", deepTarget))
        assertTrue(isSameSiteCookieDomain("a.b.deepseek.com", deepTarget))
        assertFalse(isSameSiteCookieDomain("x.b.deepseek.com", deepTarget))
        assertFalse(isSameSiteCookieDomain("other.deepseek.com", deepTarget))

        // 多目标来源：命中任一即通过
        val multi = listOf("https://chat.deepseek.com", "https://chat.monkeycode-ai.com")
        assertTrue(isSameSiteCookieDomain("monkeycode-ai.com", multi))
        assertTrue(isSameSiteCookieDomain("deepseek.com", multi))
        assertFalse(isSameSiteCookieDomain("google.com", multi))
    }

    @Test
    fun documentsPublicSuffixGapOfLastTwoLabelApproximation() {
        // 上游用 psl crate：psl::domain_str("chat.example.co.uk") == "example.co.uk"，
        // psl::domain_str("app.github.io") == "app.github.io"（私有段）。
        // 本移植取末两段标签近似注册域，于是公共后缀本身被当成注册域，下面这些跨站声明会被接受；
        // 桌面端全部拒绝。Android 暂无运行期浏览器抓取，故缺口仅作文档记录，等待未来引入 PSL。
        assertTrue(isSameSiteCookieDomain("co.uk", listOf("https://chat.example.co.uk")))
        assertTrue(isSameSiteCookieDomain("github.io", listOf("https://app.github.io")))

        // 仍与桌面端一致的常见多段后缀场景
        assertTrue(isSameSiteCookieDomain("example.co.uk", listOf("https://chat.example.co.uk")))
        assertFalse(isSameSiteCookieDomain("other.co.uk", listOf("https://chat.example.co.uk")))
    }

    // ------------------------------------------------------------------
    // 直接构造 data class
    // ------------------------------------------------------------------

    @Test
    fun dataClassesCanBeBuiltDirectlyAndValidated() {
        val rule = WebviewCaptureRule(
            method = 1uL,
            targetOrigins = listOf("https://chat.deepseek.com"),
            cookieDomains = listOf("deepseek.com"),
            requiredCookies = listOf("session"),
            stableMs = 2500uL,
            includeUserAgent = true,
        )
        assertNull(rule.validate(listOf("https://chat.deepseek.com")))
        val declaration = WebviewCaptureDeclaration(version = 1uL, rules = listOf(rule))
        assertNull(declaration.validate(listOf("https://chat.deepseek.com")))
        assertEquals(rule, declaration.ruleForMethod(1uL))
        assertNull(declaration.ruleForMethod(2uL))

        val minimal = WebviewCaptureRule(
            method = 0uL,
            targetOrigins = listOf("https://chat.example.com"),
            cookieDomains = listOf("example.com"),
            requiredCookies = listOf("session"),
        )
        assertNull(minimal.validate(null))
        assertEquals(0uL, minimal.stableMs)
        assertFalse(minimal.cookieAllPaths)
        assertFalse(minimal.includeUserAgent)
        assertFalse(minimal.allowHttpsPopups)
        assertTrue(minimal.cookieNames.isEmpty())
        assertTrue(minimal.allowedHosts.isEmpty())
        assertTrue(minimal.requiredStorageKeys.isEmpty())
        assertTrue(minimal.localStorageKeys.isEmpty())

        // 默认参数构造的规则同样可以走 manifest origins 校验
        assertNull(minimal.validate(listOf("https://*.example.com")))
        assertEquals(NOT_DECLARED_ERROR, minimal.validate(listOf("https://other.example.com")))
    }
}
