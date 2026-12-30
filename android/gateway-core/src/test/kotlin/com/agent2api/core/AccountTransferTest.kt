package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the pure-Kotlin port of upstream v3.7.6
 * `core/account_transfer/{export,identity,normalize}.rs`, `core/account_transfer.rs`
 * and the pure contracts of `api/accounts_export.rs`.
 */
class AccountTransferTest {
    private val t = AccountTransfer

    // ── helpers ──────────────────────────────────────────────────────────────────────────────

    private fun o(vararg pairs: Pair<String, JsonElement>): JsonObject =
        JsonObject(linkedMapOf(*pairs))

    private fun s(v: String): JsonElement = JsonPrimitive(v)
    private fun n(v: Long): JsonElement = JsonPrimitive(v)
    private fun b(v: Boolean): JsonElement = JsonPrimitive(v)
    private fun arr(items: List<JsonElement>): JsonArray = JsonArray(items)

    private fun catchEx(block: () -> Unit): AccountTransferException {
        try {
            block()
        } catch (e: AccountTransferException) {
            return e
        }
        throw AssertionError("expected AccountTransferException, none thrown")
    }

    private fun assertError(expected: String, block: () -> Unit) =
        assertEquals(expected, catchEx(block).message)

    private fun assertErrorContains(fragment: String, block: () -> Unit) =
        assertTrue(catchEx(block).message!!.contains(fragment))

    private fun workbuddyRecord(id: String, uid: String, access: String = "tok-$id") =
        o(
            "id" to s(id),
            "provider" to s("workbuddy"),
            "uid" to s(uid),
            "name" to s("账号-$id"),
            "accessToken" to s(access),
            "priority" to n(100),
            "addedAt" to n(1),
        )

    // ── provider registry / regions ──────────────────────────────────────────────────────────

    @Test
    fun `provider registry covers defaults and suspended ids`() {
        assertTrue(t.isKnownProviderId("workbuddy"))
        assertTrue(t.isKnownProviderId("trae"))
        assertTrue(t.isKnownProviderId("qoder"))
        assertTrue(t.isKnownProviderId("copilot-subscription"))
        assertFalse(t.isKnownProviderId("ghost"))
        assertFalse(t.isKnownProviderId(""))
        assertTrue(t.isKnownProviderId("custom-x", setOf("custom-x")))
    }

    @Test
    fun `resolveProvider defaults to workbuddy`() {
        assertEquals("workbuddy", t.resolveProvider(o()))
        assertEquals("workbuddy", t.resolveProvider(o("provider" to JsonNull)))
        assertEquals("workbuddy", t.resolveProvider(o("provider" to s("   "))))
        assertEquals("trae", t.resolveProvider(o("provider" to s("  trae  "))))
        assertEquals("custom-abc", t.resolveProvider(o("provider" to s("custom-abc"))))
    }

    @Test
    fun `resolveProvider rejects unknown ids with upstream message`() {
        assertError(
            "未知的提供商 id「ghost」：注册表不认识，不能当作 WorkBuddy 导入",
        ) { t.resolveProvider(o("provider" to s("ghost"))) }
        assertError("provider 字段必须是字符串") { t.resolveProvider(o("provider" to n(7))) }
    }

    @Test
    fun `resolveProvider migrates workbuddy editions`() {
        assertEquals(
            "workbuddy-intl",
            t.resolveProvider(o("provider" to s("workbuddy"), "edition" to s("intl"))),
        )
        assertEquals(
            "workbuddy-intl",
            t.resolveProvider(o("provider" to s("workbuddy-intl"), "edition" to s("cn"))),
        )
        // pluginSecret present pins workbuddy (plugin account keeps its provider).
        assertEquals(
            "workbuddy",
            t.resolveProvider(
                o(
                    "provider" to s("workbuddy"),
                    "edition" to s("intl"),
                    "pluginSecret" to o("token" to s("x")),
                ),
            ),
        )
    }

    @Test
    fun `resolveProvider migrates qoder regions`() {
        assertEquals(
            "qoder",
            t.resolveProvider(o("provider" to s("qoder-intl"), "mode" to s("cn"))),
        )
        assertEquals(
            "qoder-intl",
            t.resolveProvider(o("provider" to s("qoder"), "mode" to s("global"))),
        )
        assertEquals("qoder-intl", t.resolveProvider(o("provider" to s("qoder-intl"))))
    }

    @Test
    fun `workbuddy and qoder region parsing`() {
        assertEquals(AccountTransfer.WorkBuddyRegion.Intl, AccountTransfer.WorkBuddyRegion.fromEditionId("intl"))
        assertEquals(AccountTransfer.WorkBuddyRegion.Cn, AccountTransfer.WorkBuddyRegion.fromEditionId("zh"))
        assertEquals(AccountTransfer.WorkBuddyRegion.Cn, AccountTransfer.WorkBuddyRegion.fromEditionId(null))
        assertEquals("workbuddy-intl", AccountTransfer.WorkBuddyRegion.Intl.providerId)
        assertEquals("qoder", AccountTransfer.QoderRegion.Cn.providerId)
        assertEquals("qoder-intl", AccountTransfer.QoderRegion.Global.providerId)
        assertEquals(AccountTransfer.QoderRegion.Global, AccountTransfer.QoderRegion.parse(""))
        assertEquals(AccountTransfer.QoderRegion.Global, AccountTransfer.QoderRegion.parse("intl"))
        assertEquals(AccountTransfer.QoderRegion.Cn, AccountTransfer.QoderRegion.parse("cn"))
        assertErrorContains("Qoder 地区必须为 global（国际版）或 cn（中国版）") { AccountTransfer.QoderRegion.parse("de") }
        assertEquals("intl", t.resolveEdition("ai").id)
        assertEquals("cn", t.resolveEdition("zh").id)
        assertEquals("cn", t.resolveEdition("cn-intl").id)
        assertEquals("cn", t.resolveEdition("  ").id)
        assertEquals("cn", t.resolveEdition(null).id)
    }

    // ── identity.rs ──────────────────────────────────────────────────────────────────────────

    @Test
    fun `identityOfItem per provider`() {
        assertEquals(
            "solo:51029416092912",
            t.identityOfItem("trae", o("uid" to s("51029416092912"), "userId" to s(""))),
        )
        assertEquals(
            "app-key-1",
            t.identityOfItem("officeace", o("modelAppKey" to s("app-key-1"))),
        )
        assertEquals("sk-abc", t.identityOfItem("custom-openai", o("apiKey" to s("sk-abc"))))
        assertEquals(
            "user_abc",
            t.identityOfItem("commandcode", o("accessToken" to s("user_abc"))),
        )
        assertEquals("atomcode-1", t.identityOfItem("atomcode", o("id" to s("atomcode-1"))))
        assertEquals(
            "cn:u-1",
            t.identityOfItem("qoder", o("userId" to s("u-1"), "mode" to s("cn"), "nickname" to s("n"))),
        )
    }

    @Test
    fun `identityOfItem errors`() {
        assertError("桌面端账号缺少独立 id") {
            t.identityOfItem("raccoon-desktop", o("desktop" to b(true)))
        }
        assertErrorContains("uid") { t.identityOfItem("workbuddy", o("name" to s("x"))) }
        catchEx { t.identityOfItem("officeace", o("name" to s("only-name"))) }
    }

    @Test
    fun `identityForImport falls back to id for unknown providers`() {
        assertEquals("plain-id", t.accountIdentityForImport("mystery", o("id" to s("plain-id"))))
    }

    @Test
    fun `accountIdentitySame and conflicts`() {
        val left = workbuddyRecord("a", "u1")
        val right = workbuddyRecord("b", "u1")
        val other = workbuddyRecord("c", "u2")
        assertTrue(t.accountIdentitySame("workbuddy", left, right))
        assertTrue(t.accountIdentityConflicts("workbuddy", left, other))
        assertFalse(t.accountIdentitySame("workbuddy", left, other))
        // pluginSecret presence alone does not break "same": stable uid still matches.
        assertTrue(
            t.accountIdentitySame(
                "workbuddy",
                left,
                JsonObject(LinkedHashMap(left).apply { put("pluginSecret", o("token" to s("x"))) }),
            ),
        )
    }

    @Test
    fun `desktop detection`() {
        // is_desktop_item only looks at desktop flags (reference()), not the provider name.
        assertFalse(t.isDesktopItem(o("provider" to s("raccoon-desktop"))))
        assertTrue(t.isDesktopItem(o("desktop" to b(true))))
        assertTrue(t.isDesktopItem(o("pluginSecret" to o("desktop" to b(true)))))
        assertTrue(t.isDesktopItem(o("pluginPublic" to o("desktop" to b(true)))))
        assertFalse(t.isDesktopItem(o("provider" to s("workbuddy"))))
        assertFalse(t.isDesktopItem(o()))
        assertTrue(t.isReservedDesktopId("desktop-auth"))
        assertTrue(t.isReservedDesktopId("autoclaw-desktop"))
        assertTrue(t.isReservedDesktopId("cline-free-desktop"))
        assertTrue(t.isReservedDesktopId("cline-pass-desktop"))
        assertFalse(t.isReservedDesktopId("w1"))
    }

    // ── priority & id allocation ─────────────────────────────────────────────────────────────

    @Test
    fun `normalizePriority clamps into 0-9999`() {
        assertEquals(100L, t.normalizePriority(null, 100))
        assertEquals(100L, t.normalizePriority(s("  "), 100))
        assertEquals(250L, t.normalizePriority(s("250"), 100))
        assertEquals(250L, t.normalizePriority(n(250), 100))
        assertEquals(150L, t.normalizePriority(JsonPrimitive(150.4), 100))
        assertEquals(0L, t.normalizePriority(n(-5), 100))
        assertEquals(9999L, t.normalizePriority(JsonPrimitive(10000.0), 100))
        assertEquals(123L, t.storedPriority(o("priority" to s("123"))))
        assertEquals(100L, t.storedPriority(o()))
    }

    @Test
    fun `allocatePriority walks upward then wraps`() {
        assertEquals(100L, t.allocatePriority(emptyList()))
        assertEquals(101L, t.allocatePriority(listOf(100L)))
        assertEquals(501L, t.allocatePriority(listOf(500L, 200L)))
        assertEquals(0L, t.allocatePriority(listOf(9999L)))
        assertEquals(3L, t.allocatePriority(listOf(0L, 1L, 2L)))
        assertNull(t.allocatePriority((0L..9999L).toList()))
    }

    @Test
    fun `allocateUniqueId prefers suffixes then timestamp base`() {
        assertEquals("a", t.allocateUniqueId("a", emptySet(), 1000))
        assertEquals("a-2", t.allocateUniqueId("a", setOf("a"), 1000))
        assertEquals("a-3", t.allocateUniqueId("a", setOf("a", "a-2"), 1000))
        val heavy = buildSet {
            add("a")
            for (i in 2..9999) add("a-$i")
            add("a-1000")
        }
        assertEquals("a-1000-2", t.allocateUniqueId("a", heavy, 1000))
        assertNull(
            t.allocateUniqueId(
                "a",
                setOf("a") + (2..9999).map { "a-$it" } + "a-1000" + (2..9999).map { "a-1000-$it" },
                1000,
            ),
        )
    }

    // ── small text helpers ───────────────────────────────────────────────────────────────────

    @Test
    fun `tokenTailOf takes last four chars`() {
        assertEquals("efgh", t.tokenTailOf("abcdefgh"))
        assertEquals("abc", t.tokenTailOf("abc"))
        assertEquals("", t.tokenTailOf(""))
    }

    @Test
    fun `truncateText cuts to max length`() {
        assertEquals("abc", t.truncateText("abcdef", 3))
        assertEquals("abc", t.truncateText("abc", 10))
    }

    @Test
    fun `safeFileStem sanitizes`() {
        assertEquals("a_b__c__d_e_f_g", t.safeFileStem("a<b>:c/\\d|e?f*g"))
        assertEquals("spaced", t.safeFileStem("  spaced  "))
        assertEquals("account", t.safeFileStem("..."))
        assertEquals("dir_name", t.safeFileStem("dir/name"))
        assertEquals("_ctl", t.safeFileStem("\u0001ctl"))
        assertEquals(90, t.safeFileStem("x".repeat(120)).length)
    }

    // ── normalize_base_url ───────────────────────────────────────────────────────────────────

    @Test
    fun `normalizeBaseUrl trims and requires http schemes`() {
        assertEquals("https://api.example.com", t.normalizeBaseUrl("https://api.example.com/"))
        assertEquals("http://x.cn/v1", t.normalizeBaseUrl(" http://x.cn/v1/ "))
        assertError("缺少 baseUrl") { t.normalizeBaseUrl("   ") }
        assertError("baseUrl 必须以 http:// 或 https:// 开头") { t.normalizeBaseUrl("ftp://x") }
        assertErrorContains("baseUrl 不是合法的 URL") { t.normalizeBaseUrl("not a url") }
    }

    // ── normalize_account_proxy ──────────────────────────────────────────────────────────────

    @Test
    fun `proxy null and empty normalize to null`() {
        assertNull(t.normalizeAccountProxy(null))
        assertNull(t.normalizeAccountProxy(JsonNull))
        assertNull(t.normalizeAccountProxy(s("")))
        assertNull(t.normalizeAccountProxy(o("source" to s("system"))))
        assertError("代理配置必须是对象或 null") { t.normalizeAccountProxy(s("x")) }
        assertError("代理配置必须是对象或 null") { t.normalizeAccountProxy(n(1)) }
    }

    @Test
    fun `proxy direct and missing source`() {
        assertEquals(o("source" to s("direct")), t.normalizeAccountProxy(o("source" to s("DIRECT"))))
        assertError(
            "代理配置缺少 source（clash / custom / pool / rotate）",
        ) { t.normalizeAccountProxy(o("protocol" to s("http"))) }
        assertErrorContains("不支持的代理来源") { t.normalizeAccountProxy(o("source" to s("weird"))) }
    }

    @Test
    fun `proxy rotate`() {
        assertEquals(
            o("source" to s("rotate"), "all" to b(true)),
            t.normalizeAccountProxy(o("source" to s("rotate"))),
        )
        assertEquals(
            o("source" to s("rotate"), "all" to b(false), "proxyIds" to arr(listOf(s("p1"), s("p2")))),
            t.normalizeAccountProxy(o("source" to s("rotate"), "all" to b(false), "proxyIds" to arr(listOf(s("p1"), s("p1"), s("p2"))))),
        )
        assertError("轮询的 all 必须是布尔值") {
            t.normalizeAccountProxy(o("source" to s("rotate"), "all" to s("yes")))
        }
        assertError("轮询的 proxyIds 必须是数组") {
            t.normalizeAccountProxy(o("source" to s("rotate"), "all" to b(false), "proxyIds" to s("p1")))
        }
        assertError("轮询至少要选择一条代理（或改选「全部」）") {
            t.normalizeAccountProxy(o("source" to s("rotate"), "all" to b(false)))
        }
    }

    @Test
    fun `proxy subscription retired clash pool`() {
        assertError(t.PROXY_RETIRED_HINT) { t.normalizeAccountProxy(o("source" to s("subscription"))) }
        assertEquals(
            o("source" to s("clash"), "listenerUid" to s("abc")),
            t.normalizeAccountProxy(o("source" to s("clash"), "listenerUid" to s(" abc "))),
        )
        assertError("缺少 EasyClash 监听器 uid") { t.normalizeAccountProxy(o("source" to s("clash"))) }
        assertEquals(
            o("source" to s("pool"), "proxyId" to s("p9")),
            t.normalizeAccountProxy(o("source" to s("pool"), "proxyId" to s(" p9 "))),
        )
        assertError("缺少代理池条目 id") { t.normalizeAccountProxy(o("source" to s("pool"))) }
        // listenerUid infers clash, host infers custom.
        assertEquals(
            o("source" to s("clash"), "listenerUid" to s("u1")),
            t.normalizeAccountProxy(o("listenerUid" to s("u1"))),
        )
    }

    @Test
    fun `proxy custom full shape`() {
        assertEquals(
            o(
                "source" to s("custom"),
                "protocol" to s("socks5"),
                "host" to s("example.com"),
                "port" to n(1080),
                "username" to s("u"),
                "password" to s("p"),
                "label" to s("我的代理"),
                "nonDirect" to b(true),
            ),
            t.normalizeAccountProxy(
                o(
                    "source" to s("custom"),
                    "protocol" to s("SOCKS5"),
                    "host" to s("example.com"),
                    "port" to s("1080"),
                    "username" to s("u"),
                    "password" to s("p"),
                    "label" to s("我的代理"),
                    "nonDirect" to b(true),
                ),
            ),
        )
        val defaults = t.normalizeAccountProxy(
            o("source" to s("custom"), "host" to s("1.2.3.4"), "port" to n(8080)),
        )!!
        assertEquals("http", defaults["protocol"]?.let { (it as JsonPrimitive).content })
        assertEquals(n(8080), defaults["port"])
        assertEquals(s("http://1.2.3.4:8080"), defaults["label"])
        assertEquals(s(""), defaults["username"])
        assertEquals(b(false), defaults["nonDirect"])
    }

    @Test
    fun `proxy custom validation errors`() {
        assertError("代理协议只支持 http 或 socks5") {
            t.normalizeAccountProxy(o("source" to s("custom"), "protocol" to s("ftp"), "host" to s("h"), "port" to n(1)))
        }
        assertError("缺少代理主机地址") {
            t.normalizeAccountProxy(o("source" to s("custom"), "port" to n(1)))
        }
        assertErrorContains("代理主机只能填写域名或 IP 地址") {
            t.normalizeAccountProxy(o("source" to s("custom"), "host" to s("http://1.2.3.4:8080"), "port" to n(1)))
        }
        assertErrorContains("代理主机只能填写域名或 IP 地址") {
            t.normalizeAccountProxy(o("source" to s("custom"), "host" to s("in valid"), "port" to n(1)))
        }
        assertErrorContains("代理主机地址无效") {
            t.normalizeAccountProxy(o("source" to s("custom"), "host" to s("bad..host"), "port" to n(1)))
        }
        assertError("代理端口必须是 1-65535 的整数") {
            t.normalizeAccountProxy(o("source" to s("custom"), "host" to s("h"), "port" to n(0)))
        }
        assertError("代理端口必须是 1-65535 的整数") {
            t.normalizeAccountProxy(o("source" to s("custom"), "host" to s("h"), "port" to JsonPrimitive(80.5)))
        }
        assertError("代理端口必须是 1-65535 的整数") {
            t.normalizeAccountProxy(o("source" to s("custom"), "host" to s("h"), "port" to n(65536)))
        }
        assertError("非直连代理选项必须是布尔值") {
            t.normalizeAccountProxy(o("source" to s("custom"), "host" to s("h"), "port" to n(1), "nonDirect" to s("yes")))
        }
        assertError("代理账号和密码不能超过 200 个字符") {
            t.normalizeAccountProxy(o("source" to s("custom"), "host" to s("h"), "port" to n(1), "username" to s("x".repeat(201))))
        }
        // IPv6 host in brackets passes; 200-char credential is fine.
        assertNotNull(
            t.normalizeAccountProxy(o("source" to s("custom"), "host" to s("[::1]"), "port" to n(8080))),
        )
        assertNotNull(
            t.normalizeAccountProxy(o("source" to s("custom"), "host" to s("h"), "port" to n(1), "username" to s("x".repeat(200)))),
        )
    }

    // ── normalize_user_agent_override ────────────────────────────────────────────────────────

    @Test
    fun `userAgent override rules`() {
        assertEquals("", t.normalizeUserAgentOverride(null))
        assertEquals("", t.normalizeUserAgentOverride(JsonNull))
        assertEquals("", t.normalizeUserAgentOverride(s("   ")))
        assertEquals("MyUA/1.0", t.normalizeUserAgentOverride(s("  MyUA/1.0  ")))
        assertEquals(
            "Mozilla/5.0 (Linux; Android 14)",
            t.normalizeUserAgentOverride(s("Mozilla/5.0 (Linux; Android 14)")),
        )
        assertError("自定义 User-Agent 必须是字符串") { t.normalizeUserAgentOverride(n(1)) }
        assertError("自定义 User-Agent 必须是字符串") { t.normalizeUserAgentOverride(b(true)) }
        assertError("自定义 User-Agent 不能包含换行等控制字符") { t.normalizeUserAgentOverride(s("a\nb")) }
        assertError("自定义 User-Agent 不能超过 1024 字节") { t.normalizeUserAgentOverride(s("x".repeat(1025))) }
        assertError("自定义 User-Agent 含有不能放进请求头的字符") { t.normalizeUserAgentOverride(s("a\uD83D\uDE00b")) }
    }

    // ── normalize_imported ───────────────────────────────────────────────────────────────────

    @Test
    fun `normalizeImported builds a fresh workbuddy record`() {
        val record = t.normalizeImported(
            o(
                "provider" to s("workbuddy"),
                "uid" to s("u1"),
                "name" to s("张三"),
                "accessToken" to s("tok-abcdef"),
                "apiBase" to s("https://api.x.cn/"),
            ),
            "workbuddy",
            null,
        )
        assertEquals("workbuddy", (record["provider"] as JsonPrimitive).content)
        assertEquals(s("cn"), record["edition"])
        assertEquals(s(""), record["prefixPath"])
        assertEquals(s("https://api.x.cn"), record["endpoint"])
        assertEquals(s(""), record["platform"])
        assertEquals(s(""), record["nickname"])
        assertEquals(s(""), record["enterpriseId"])
        assertEquals(s(""), record["enterpriseName"])
        assertEquals(s(""), record["domain"])
        assertEquals(s("personal"), record["type"])
        assertEquals(JsonNull, record["expiresAt"])
        assertEquals(JsonNull, record["refreshExpiresAt"])
        assertEquals(b(true), record["enabled"])
        assertEquals(JsonNull, record["proxy"])
        assertEquals(s("tok-abcdef"), record["accessToken"])
        // Non-empty credentials are inserted only; an absent refreshToken stays absent.
        assertFalse(record.containsKey("refreshToken"))
        assertEquals(s("cdef"), record["tokenTail"])
        assertEquals(s("u1"), record["uid"])
        assertEquals(s("张三"), record["name"])
        assertFalse(record.containsKey("id"))
        assertFalse(record.containsKey("priority"))
        assertFalse(record.containsKey("addedAt"))
    }

    @Test
    fun `normalizeImported intl edition`() {
        val record = t.normalizeImported(
            o("provider" to s("workbuddy-intl"), "uid" to s("u1"), "accessToken" to s("t")),
            "workbuddy-intl",
            null,
        )
        assertEquals(s("intl"), record["edition"])
    }

    @Test
    fun `normalizeImported merges updates without clobbering secrets`() {
        val before = o(
            "id" to s("a1"),
            "provider" to s("workbuddy"),
            "uid" to s("u1"),
            "accessToken" to s("oldtok-1111"),
            "refreshToken" to s("rt-2222"),
            "tokenTail" to s("2222"),
            "name" to s("旧名"),
            "enabled" to b(true),
            "priority" to n(5),
            "customFlag" to s("keep"),
            "rateLimits" to o("k" to s("v")),
            "userAgent" to s("OldUA"),
        )
        val record = t.normalizeImported(
            o(
                "uid" to s("u1"),
                "name" to s("  "),
                "enabled" to b(false),
                "endpoint" to s("api.example.com/"),
                "tokenTail" to s(""),
            ),
            "workbuddy",
            before,
        )
        assertEquals(s("oldtok-1111"), record["accessToken"])
        assertEquals(s("rt-2222"), record["refreshToken"])
        assertEquals(s("1111"), record["tokenTail"])
        assertEquals(s("旧名"), record["name"])
        assertEquals(b(false), record["enabled"])
        assertEquals(s("https://api.example.com"), record["endpoint"])
        assertEquals(s("keep"), record["customFlag"])
        assertEquals(s("OldUA"), record["userAgent"])
        assertEquals(s("cn"), record["edition"])
        // `normalizeImported` returns only normalized fields; the caller
        // (importAccounts) merges them into the local record and preserves runtime fields.
        assertFalse(record.containsKey("rateLimits"))
        assertFalse(record.containsKey("id"))
        assertFalse(record.containsKey("priority"))
    }

    @Test
    fun `normalizeImported proxy handling`() {
        val cleared = t.normalizeImported(
            o("uid" to s("u1"), "proxy" to JsonNull),
            "workbuddy",
            o("provider" to s("workbuddy"), "uid" to s("u1"), "proxy" to o("source" to s("direct"))),
        )
        assertEquals(JsonNull, cleared["proxy"])
        assertErrorContains("不支持的代理来源") {
            t.normalizeImported(
                o("uid" to s("u1"), "proxy" to o("source" to s("nope"))),
                "workbuddy",
                null,
            )
        }
        val normalized = t.normalizeImported(
            o("uid" to s("u1"), "proxy" to o("source" to s("direct"))),
            "workbuddy",
            null,
        )
        assertEquals(o("source" to s("direct")), normalized["proxy"])
    }

    @Test
    fun `normalizeImported name truncates to 100 chars`() {
        val record = t.normalizeImported(
            o("provider" to s("workbuddy"), "uid" to s("u1"), "name" to s("很长的名字".repeat(100))),
            "workbuddy",
            null,
        )
        assertEquals(100, (record["name"] as JsonPrimitive).content.length)
    }

    @Test
    fun `normalizeImported custom provider fields`() {
        val record = t.normalizeImported(
            o(
                "provider" to s("custom-abc"),
                "id" to s("c1"),
                "apiKey" to s("sk-12345678"),
                "baseUrl" to s("https://relay.example.com/v1/"),
                "edition" to s("cn"),
                "endpoint" to s("https://ignored.example.com"),
            ),
            "custom-abc",
            null,
        )
        assertEquals(s("sk-12345678"), record["apiKey"])
        assertEquals(s("5678"), record["tokenTail"])
        assertEquals(s("https://relay.example.com/v1"), record["baseUrl"])
        assertFalse(record.containsKey("noAuth"))
        // Foreign endpoint keys are stripped for non-workbuddy providers.
        assertFalse(record.containsKey("edition"))
        assertFalse(record.containsKey("endpoint"))
        assertFalse(record.containsKey("prefixPath"))
        assertFalse(record.containsKey("platform"))
    }

    @Test
    fun `normalizeImported custom noAuth clears apiKey and tokenTail`() {
        val record = t.normalizeImported(
            o("provider" to s("custom-abc"), "noAuth" to b(true)),
            "custom-abc",
            o("provider" to s("custom-abc"), "apiKey" to s("sk-keep"), "tokenTail" to s("keep"), "baseUrl" to s("https://a.b")),
        )
        assertEquals(b(true), record["noAuth"])
        assertEquals(s(""), record["apiKey"])
        assertFalse(record.containsKey("tokenTail"))
        assertEquals(s("https://a.b"), record["baseUrl"])
    }

    @Test
    fun `normalizeImported custom apiKey too long`() {
        assertError("apiKey 过长") {
            t.normalizeImported(
                o("provider" to s("custom-abc"), "apiKey" to s("k".repeat(t.MAX_TOKEN_LENGTH + 1))),
                "custom-abc",
                null,
            )
        }
    }

    @Test
    fun `normalizeImported custom baseUrl normalization`() {
        val record = t.normalizeImported(
            o("provider" to s("custom-abc"), "baseUrl" to s("  ")),
            "custom-abc",
            null,
        )
        assertFalse(record.containsKey("baseUrl"))
        assertErrorContains("baseUrl 必须以 http:// 或 https:// 开头") {
            t.normalizeImported(o("provider" to s("custom-abc"), "baseUrl" to s("ftp://x")), "custom-abc", null)
        }
    }

    // ── export.rs ────────────────────────────────────────────────────────────────────────────

    @Test
    fun `exportTokens prefers pluginSecret keys`() {
        assertEquals(
            "at1" to "rt1",
            t.exportTokens(
                o("provider" to s("workbuddy"), "pluginSecret" to o("access_token" to s("at1"), "refresh_token" to s("rt1"))),
            ),
        )
        // Key-order priority inside the secret: accessToken beats token.
        assertEquals(
            "t" to "",
            t.exportTokens(o("provider" to s("workbuddy"), "pluginSecret" to o("token" to s("t")))),
        )
        // copilot-subscription excludes the bare "refresh" key.
        assertEquals(
            "" to "r",
            t.exportTokens(
                o(
                    "provider" to s("copilot-subscription"),
                    "pluginSecret" to o("refreshToken" to s("r"), "refresh" to s("r2")),
                ),
            ),
        )
    }

    @Test
    fun `toExportRecord shape`() {
        val out = t.toExportRecord(
            o(
                "id" to s("a1"),
                "provider" to s("workbuddy"),
                "name" to s("A"),
                "_internal" to s("x"),
                "rateLimits" to o("r" to s("v")),
                "accessToken" to s("tok-99"),
                "proxy" to o("source" to s("direct")),
            ),
        )
        assertEquals(s("tok-99"), out["accessToken"])
        assertEquals(s(""), out["refreshToken"])
        assertEquals(s("workbuddy"), out["provider"])
        assertEquals(o("source" to s("direct")), out["proxy"])
        assertEquals(s("a1"), out["id"])
        assertFalse(out.containsKey("_internal"))
        assertFalse(out.containsKey("rateLimits"))
        // accessToken/refreshToken are always present, even when empty.
        val bare = t.toExportRecord(o("id" to s("a2"), "provider" to s("trae"), "uid" to s("9")))
        assertEquals(s(""), bare["accessToken"])
        assertEquals(s("trae"), bare["provider"])
    }

    @Test
    fun `accountFile basic shape and naming`() {
        val record = o(
            "id" to s("u1"),
            "provider" to s("workbuddy"),
            "name" to s(" 测试 账号 "),
            "accessToken" to s("abcdefgh"),
            "uid" to s("u1"),
            "desktop" to b(false),
        )
        val file = t.accountFile(record, emptyList(), 42, 3)
        assertEquals("u1", file.id)
        assertEquals(" 测试 账号 ", file.name)
        assertEquals("workbuddy-测试 账号-42-003.json", file.fileName)
        val content = file.content
        assertEquals(s(t.ACCOUNT_FILE_FORMAT), content["format"])
        assertEquals(s("u1"), content["id"])
        assertEquals(s("workbuddy"), content["provider"])
        assertEquals(b(false), content["desktop"])
        assertEquals(s("abcdefgh"), content["accessToken"])
    }

    @Test
    fun `accountFile desktop without stored credentials`() {
        assertError(
            "桌面端实时登录态的凭证未保存在账号库中，无法导出；请在目标机器重新导入桌面端登录态",
        ) {
            t.accountFile(
                o("id" to s("d1"), "provider" to s("raccoon-desktop"), "desktop" to b(true), "name" to s("D")),
                emptyList(),
                1,
                1,
            )
        }
    }

    @Test
    fun `accountFile reserved desktop ids are refused`() {
        assertError(
            "桌面端实时登录态的凭证不随账号文件迁移，请在目标机器重新导入桌面端登录态",
        ) {
            t.accountFile(
                o(
                    "id" to s("desktop-auth"),
                    "provider" to s("workbuddy"),
                    "desktop" to b(true),
                    "accessToken" to s("t"),
                    "name" to s("X"),
                ),
                emptyList(),
                1,
                1,
            )
        }
    }

    @Test
    fun `accountFile refuses records without credentials`() {
        assertError("账号未配置凭证，无法导出") {
            t.accountFile(
                o("id" to s("w1"), "provider" to s("workbuddy"), "name" to s("N")),
                emptyList(),
                1,
                1,
            )
        }
    }

    @Test
    fun `accountFile projects pluginSecret`() {
        val content = t.accountFile(
            o(
                "id" to s("u2"),
                "provider" to s("workbuddy"),
                "name" to s("S"),
                "accessToken" to s("top"),
                "pluginSecret" to o(
                    "token" to s("sec1"),
                    "nickname" to s("nick"),
                    "_x" to s("drop"),
                    "desktop" to b(false),
                    "pluginLedger.a" to s("drop"),
                ),
            ),
            emptyList(),
            1,
            1,
        ).content
        val secret = content["pluginSecret"] as JsonObject
        // Upstream keeps the original secret object in pluginSecret ("摊平后仍保留原始 secret").
        assertEquals(
            o(
                "token" to s("sec1"),
                "nickname" to s("nick"),
                "_x" to s("drop"),
                "desktop" to b(false),
                "pluginLedger.a" to s("drop"),
            ),
            secret,
        )
        assertEquals(s("nick"), content["nickname"])
        // Top-level mirror of CREDENTIAL_KEYS is replaced by the pluginSecret fallback.
        assertEquals(s("sec1"), content["accessToken"])
        assertFalse(content.containsKey("_x"))
        assertFalse(content.containsKey("pluginLedger.a"))
    }

    @Test
    fun `accountFile falls back to pluginSecret accessToken`() {
        val content = t.accountFile(
            o(
                "id" to s("u3"),
                "provider" to s("workbuddy"),
                "name" to s("F"),
                "pluginSecret" to o("token" to s("fromsecret")),
            ),
            emptyList(),
            1,
            1,
        ).content
        assertEquals(s("fromsecret"), content["accessToken"])
    }

    @Test
    fun `accountFile embeds custom provider definition or fails`() {
        val record = o(
            "id" to s("c1"),
            "provider" to s("custom-abc"),
            "apiKey" to s("sk-1"),
            "name" to s("C"),
        )
        assertError("自定义提供商定义不存在，无法导出可迁移的账号") {
            t.accountFile(record, emptyList(), 1, 1)
        }
        val content = t.accountFile(
            record,
            listOf(o("id" to s("custom-abc"), "name" to s("My"))),
            1,
            1,
        ).content
        val defs = content["customProviders"] as JsonArray
        assertEquals(1, defs.size)
        assertEquals(s("custom-abc"), ((defs[0] as JsonObject)["id"]))
    }

    @Test
    fun `exportSelectionFromPayload`() {
        assertEquals(AccountTransfer.ExportSelection.Account("a"), t.exportSelectionFromPayload(o("id" to s(" a "))))
        assertEquals(
            AccountTransfer.ExportSelection.Provider("b"),
            t.exportSelectionFromPayload(o("provider" to s(" b "))),
        )
        assertError("请指定一个账号 id 或一个提供商分组") {
            t.exportSelectionFromPayload(o("id" to s("a"), "provider" to s("b")))
        }
        assertError("请指定一个账号 id 或一个提供商分组") { t.exportSelectionFromPayload(o()) }
    }

    @Test
    fun `exportAccountFiles orders by priority and reports failures`() {
        val records = mapOf(
            "a1" to workbuddyRecord("a1", "u1"),
            "a2" to workbuddyRecord("a2", "u2"),
        )
        val rows = listOf(
            AccountTransfer.QueueRow("a1", "workbuddy", 100, 10),
            AccountTransfer.QueueRow("a2", "workbuddy", 50, 99),
            AccountTransfer.QueueRow("a4", "workbuddy", 50, 5),
        )
        val result = t.exportAccountFiles(
            AccountTransfer.ExportSelection.Provider("workbuddy"),
            rows,
            { id -> records[id] },
            stamp = 42,
        )
        assertEquals(3, result.total)
        assertEquals(2, result.files.size)
        assertEquals(1, result.failed.size)
        assertEquals("a4", result.failed[0].id)
        assertEquals("", result.failed[0].name)
        assertEquals("账号不存在", result.failed[0].error)
        // Order: a4(50,5) → a2(50,99) → a1(100,10); a4 failed so files are -002 and -003.
        assertTrue(result.files[0].fileName.endsWith("-002.json"))
        assertTrue(result.files[1].fileName.endsWith("-003.json"))
        assertEquals(listOf("a2", "a1"), result.files.map { it.id })

        val single = t.exportAccountFiles(
            AccountTransfer.ExportSelection.Account("a1"),
            rows,
            { id -> records[id] },
            stamp = 42,
        )
        assertEquals(1, single.total)
        assertEquals(1, single.files.size)
        assertEquals("a1", single.files[0].id)
    }

    @Test
    fun `exportAccountsPayload shape`() {
        val payload = t.exportAccountsPayload(
            listOf(AccountTransfer.QueueRow("a1", "workbuddy", 100, 1)),
            { id -> workbuddyRecord(id, "u1") },
            listOf(o("id" to s("custom-x"), "name" to s("X"))),
            stamp = 7,
        )
        assertEquals(JsonPrimitive(2), payload["version"])
        assertEquals(JsonPrimitive(7), payload["exportedAt"])
        assertEquals(1, (payload["customProviders"] as JsonArray).size)
        val accounts = payload["accounts"] as JsonArray
        assertEquals(1, accounts.size)
        assertEquals(s("workbuddy"), ((accounts[0] as JsonObject)["provider"]))
    }

    // ── api/accounts_export.rs pure contracts ────────────────────────────────────────────────

    @Test
    fun `isSoftwareAccountRecord`() {
        assertTrue(t.isSoftwareAccountRecord(o("id" to s("a"), "provider" to s("workbuddy"))))
        assertTrue(t.isSoftwareAccountRecord(o("id" to s("a"), "pluginSecret" to o())))
        assertTrue(t.isSoftwareAccountRecord(o("id" to s("a"), "accessToken" to s("t"))))
        assertTrue(t.isSoftwareAccountRecord(o("id" to s("a"), "refreshToken" to s("t"))))
        assertTrue(t.isSoftwareAccountRecord(o("id" to s("a"), "apiKey" to s("k"))))
        assertTrue(t.isSoftwareAccountRecord(o("format" to s(t.ACCOUNT_FILE_FORMAT))))
        assertFalse(t.isSoftwareAccountRecord(o("id" to s("a"))))
        assertFalse(t.isSoftwareAccountRecord(o("id" to s("  "), "provider" to s("workbuddy"))))
        assertFalse(t.isSoftwareAccountRecord(s("x")))
        assertFalse(t.isSoftwareAccountRecord(null))
        assertFalse(t.isSoftwareAccountRecord(o("format" to s("zcode-accounts-bundle"))))
    }

    @Test
    fun `extractExportDocument single and batch shapes`() {
        val single = o("format" to s(t.ACCOUNT_FILE_FORMAT), "id" to s("a"))
        val doc = t.extractExportDocument(single)
        assertTrue(doc is AccountTransfer.ExportDocument.Single)
        assertEquals(single, (doc as AccountTransfer.ExportDocument.Single).account)

        assertNull(t.extractExportDocument(o("format" to s("zcode-accounts-bundle"))))
        assertNull(t.extractExportDocument(o("format" to s("zsw-accounts-bundle"))))

        val rec1 = o("id" to s("a"), "provider" to s("workbuddy"))
        val rec2 = o("id" to s("b"), "provider" to s("workbuddy"))
        val batch = t.extractExportDocument(o("accounts" to arr(listOf(rec1, rec2))))
        assertTrue(batch is AccountTransfer.ExportDocument.Batch)
        assertEquals(2, ((batch as AccountTransfer.ExportDocument.Batch).accounts).size)
        assertNull(batch.customProviders)

        val wrapped = t.extractExportDocument(o("data" to o("accounts" to arr(listOf(rec1)))))
        assertTrue(wrapped is AccountTransfer.ExportDocument.Batch)
        assertEquals(1, ((wrapped as AccountTransfer.ExportDocument.Batch).accounts).size)

        val topLevel = t.extractExportDocument(arr(listOf(rec1, rec2)))
        assertTrue(topLevel is AccountTransfer.ExportDocument.Batch)

        assertNull(t.extractExportDocument(arr(listOf(rec1, s("junk")))))
        assertNull(t.extractExportDocument(o("foo" to s("bar"))))
        assertNull(t.extractExportDocument(s("x")))
    }

    @Test
    fun `belongsToOtherProvider`() {
        assertTrue(t.belongsToOtherProvider(o("provider" to s("trae")), "workbuddy"))
        assertFalse(t.belongsToOtherProvider(o("provider" to s("workbuddy")), "workbuddy"))
        // Unknown provider falls back to raw comparison.
        assertTrue(t.belongsToOtherProvider(o("provider" to s("ghost")), "workbuddy"))
        assertFalse(t.belongsToOtherProvider(o("provider" to s("  ")), "workbuddy"))
        assertFalse(t.belongsToOtherProvider(o("id" to s("x")), "workbuddy"))
    }

    // ── importAccounts façade ────────────────────────────────────────────────────────────────

    @Test
    fun `importAccounts adds fresh accounts`() {
        val records = mutableListOf<JsonObject>()
        val result = t.importAccounts(
            o(
                "accounts" to arr(
                    listOf(
                        o(
                            "id" to s("w1"),
                            "provider" to s("workbuddy"),
                            "uid" to s("u1"),
                            "name" to s("Alice"),
                            "accessToken" to s("tok1234"),
                        ),
                    ),
                ),
            ),
            records,
            now = 1000,
        )
        assertEquals(1, result.total)
        assertEquals(1, result.added)
        assertEquals(0, result.updated)
        assertEquals(listOf("w1"), result.importedIds)
        assertEquals(1, records.size)
        val record = records[0]
        assertEquals(s("w1"), record["id"])
        assertEquals(s("workbuddy"), record["provider"])
        assertEquals(n(100), record["priority"])
        assertEquals(n(1000), record["addedAt"])
        assertEquals(n(1000), record["updatedAt"])
        assertEquals(s("cn"), record["edition"])
        assertEquals(s(""), record["endpoint"])
        assertEquals(b(true), record["enabled"])
        assertEquals(JsonNull, record["proxy"])
    }

    @Test
    fun `importAccounts falls back to generated names`() {
        val records = mutableListOf<JsonObject>()
        t.importAccounts(
            o(
                "accounts" to arr(
                    listOf(
                        o("id" to s("w1"), "provider" to s("workbuddy"), "uid" to s("u1"), "accessToken" to s("t")),
                        o("id" to s("w2"), "provider" to s("workbuddy"), "uid" to s("u2"), "accessToken" to s("t"), "nickname" to s("nick")),
                    ),
                ),
            ),
            records,
            now = 1,
        )
        assertEquals(s("账号 1"), records[0]["name"])
        assertEquals(s("nick"), records[1]["name"])
    }

    @Test
    fun `importAccounts updates matching identity`() {
        val records = mutableListOf(
            o(
                "id" to s("w1"),
                "provider" to s("workbuddy"),
                "uid" to s("u1"),
                "name" to s("Old"),
                "accessToken" to s("old-1234"),
                "priority" to n(7),
                "addedAt" to n(5),
                "rateLimits" to o("x" to s("y")),
                "unknownKeep" to s("yes"),
            ),
        )
        val result = t.importAccounts(
            o(
                "accounts" to arr(
                    listOf(
                        o(
                            "provider" to s("workbuddy"),
                            "id" to s("w1"),
                            "uid" to s("u1"),
                            "name" to s("New"),
                            "enabled" to b(false),
                            "apiKey" to s("k"),
                            "accessToken" to s("  "),
                        ),
                    ),
                ),
            ),
            records,
            now = 2000,
        )
        assertEquals(1, result.updated)
        assertEquals(0, result.added)
        assertEquals(listOf("w1"), result.importedIds)
        val record = records[0]
        assertEquals(s("w1"), record["id"])
        assertEquals(s("New"), record["name"])
        assertEquals(b(false), record["enabled"])
        assertEquals(s("old-1234"), record["accessToken"])
        assertEquals(s("yes"), record["unknownKeep"])
        assertEquals(n(7), record["priority"])
        assertEquals(n(5), record["addedAt"])
        assertEquals(n(2000), record["updatedAt"])
        // Local runtime fields survive the merge (upstream merge keeps existing record fields).
        assertEquals(o("x" to s("y")), record["rateLimits"])
    }

    @Test
    fun `importAccounts allocates ids across providers`() {
        val records = mutableListOf(
            o("id" to s("w1"), "provider" to s("trae"), "uid" to s("555"), "accessToken" to s("t")),
        )
        val result = t.importAccounts(
            o(
                "accounts" to arr(
                    listOf(
                        o("id" to s("w1"), "provider" to s("workbuddy"), "uid" to s("u1"), "accessToken" to s("t")),
                    ),
                ),
            ),
            records,
            now = 1,
        )
        assertEquals(1, result.added)
        assertEquals("w1-2", result.importedIds[0])
        assertEquals(2, records.size)
        assertEquals(s("w1-2"), records[1]["id"])
    }

    @Test
    fun `importAccounts refuses same-provider id collisions`() {
        val records = mutableListOf(workbuddyRecord("w1", "u1"))
        val result = t.importAccounts(
            o(
                "accounts" to arr(
                    listOf(
                        o("id" to s("w1"), "provider" to s("workbuddy"), "uid" to s("u9"), "accessToken" to s("t")),
                    ),
                ),
            ),
            records,
            now = 1,
        )
        assertEquals(1, result.failed)
        assertEquals(
            "导入的账号 ID 在本提供商内已属于另一条业务身份，未覆盖原账号",
            result.errors[0].message,
        )
        assertEquals("w1", result.errors[0].id)
        assertEquals(1, records.size)
    }

    @Test
    fun `importAccounts refuses id pointing at another identity in provider`() {
        val records = mutableListOf(
            workbuddyRecord("w1", "u1"),
            workbuddyRecord("w2", "u2"),
        )
        val result = t.importAccounts(
            o(
                "accounts" to arr(
                    listOf(
                        o("id" to s("w2"), "provider" to s("workbuddy"), "uid" to s("u1"), "accessToken" to s("t")),
                    ),
                ),
            ),
            records,
            now = 1,
        )
        assertEquals(1, result.failed)
        assertEquals(
            "导入的账号 ID 在本提供商内指向另一条业务身份，未覆盖原账号",
            result.errors[0].message,
        )
    }

    @Test
    fun `importAccounts skips desktop items and reserved ids`() {
        val records = mutableListOf<JsonObject>()
        val result = t.importAccounts(
            o(
                "accounts" to arr(
                    listOf(
                        o("id" to s("d1"), "provider" to s("workbuddy"), "desktop" to b(true)),
                        o(
                            "id" to s("autoclaw-desktop"),
                            "provider" to s("workbuddy"),
                            "uid" to s("u1"),
                            "accessToken" to s("t"),
                        ),
                    ),
                ),
            ),
            records,
            now = 1,
        )
        assertEquals(2, result.skipped)
        assertEquals(0, result.failed)
        assertTrue(result.errors.all { it.skipped })
        assertTrue(result.errors[0].message.contains("桌面端实时登录态账号不随导出文件迁移"))
        assertEquals(0, records.size)
        val toJson = AccountTransfer.ImportResult(
            2, 0, 0, 2, 0, result.errors, emptyList(),
        ).toJson()
        assertEquals(JsonPrimitive(2), toJson["skipped"])
        // sanity: skipped entry json
        val entryJson = result.errors[0].toJson()
        assertEquals(b(true), entryJson["skipped"])
        assertEquals(s("d1"), entryJson["id"])
    }

    @Test
    fun `importAccounts error collection and fallback ids`() {
        val records = mutableListOf<JsonObject>()
        val result = t.importAccounts(
            o(
                "accounts" to arr(
                    listOf(
                        o("provider" to s("workbuddy"), "uid" to s("u3"), "accessToken" to s("t")), // missing id
                        o("id" to s("w3"), "provider" to s("workbuddy"), "uid" to s("u3")), // no credentials
                        s("not-an-object"),
                        o("id" to s("w4"), "provider" to s("ghost"), "accessToken" to s("t")),
                    ),
                ),
            ),
            records,
            now = 1,
        )
        assertEquals(4, result.total)
        assertEquals(4, result.failed)
        assertEquals(0, result.skipped)
        assertEquals("缺少 id", result.errors[0].message)
        assertEquals("w3", result.errors[1].id)
        assertEquals(
            "缺少凭证（accessToken / refreshToken / apiKey / modelAppKey 等均为空）",
            result.errors[1].message,
        )
        assertEquals("账号记录必须是 JSON 对象", result.errors[2].message)
        assertEquals(
            "未知的提供商 id「ghost」：注册表不认识，不能当作 WorkBuddy 导入",
            result.errors[3].message,
        )
        assertEquals(0, records.size)
    }

    @Test
    fun `importAccounts token length guard`() {
        val result = t.importAccounts(
            o(
                "accounts" to arr(
                    listOf(
                        o(
                            "id" to s("w4"),
                            "provider" to s("workbuddy"),
                            "uid" to s("u4"),
                            "accessToken" to s("x".repeat(t.MAX_TOKEN_LENGTH + 1)),
                        ),
                    ),
                ),
            ),
            mutableListOf(),
            now = 1,
        )
        assertEquals("token 过长", result.errors[0].message)
    }

    @Test
    fun `importAccounts custom provider existence gate`() {
        val item = o("id" to s("c1"), "provider" to s("custom-zzz"), "apiKey" to s("sk-1"))
        val missing = t.importAccounts(o("accounts" to arr(listOf(item))), mutableListOf(), now = 1)
        assertEquals(
            "自定义提供商「custom-zzz」不存在：导出文件里没有它的定义，本机也没有创建过",
            missing.errors[0].message,
        )
        val ok = t.importAccounts(
            o("accounts" to arr(listOf(item))),
            mutableListOf(),
            customProviderExists = { true },
            now = 1,
        )
        assertEquals(1, ok.added)
    }

    @Test
    fun `importAccounts payload guards`() {
        val records = mutableListOf<JsonObject>()
        assertError("缺少 accounts 数组") { t.importAccounts(o(), records) }
        assertError("accounts 为空，没有可导入的账号") {
            t.importAccounts(o("accounts" to arr(emptyList())), records)
        }
        assertError("customProviders 必须是数组") {
            t.importAccounts(
                o("accounts" to arr(listOf(o("id" to s("a"), "provider" to s("trae"), "uid" to s("1"), "accessToken" to s("t")))), "customProviders" to s("x")),
                records,
            )
        }
    }

    // ── importSingleAccountFile / importBatchAccountFile ─────────────────────────────────────

    @Test
    fun `importSingleAccountFile success`() {
        val records = mutableListOf<JsonObject>()
        val outcome = t.importSingleAccountFile(
            "workbuddy",
            o(
                "id" to s("w1"),
                "provider" to s("workbuddy"),
                "uid" to s("u1"),
                "accessToken" to s("tok1"),
                "name" to s("N"),
            ),
            o("source" to s("direct")),
            null,
            records,
            now = 9,
        )
        assertTrue(outcome.created)
        assertEquals("w1", outcome.importedId)
        val record = records[0]
        assertEquals(o("source" to s("direct")), record["proxy"])
        assertEquals(s("N"), record["name"])
    }

    @Test
    fun `importSingleAccountFile name override sets nameCustom`() {
        val records = mutableListOf<JsonObject>()
        t.importSingleAccountFile(
            "workbuddy",
            o("id" to s("w1"), "provider" to s("workbuddy"), "uid" to s("u1"), "accessToken" to s("t"), "name" to s("N")),
            null,
            "  自定义名  ",
            records,
            now = 9,
        )
        assertEquals(s("自定义名"), records[0]["name"])
        assertEquals(b(true), records[0]["nameCustom"])
    }

    @Test
    fun `importSingleAccountFile guards`() {
        assertError(
            "账号文件的提供商与当前选择不一致，请选择对应的提供商后再导入",
        ) {
            t.importSingleAccountFile(
                "workbuddy",
                o("id" to s("a"), "provider" to s("trae"), "uid" to s("1"), "accessToken" to s("t")),
                null,
                null,
                mutableListOf(),
            )
        }
        assertError("账号导出文件缺少 id") {
            t.importSingleAccountFile(
                "workbuddy",
                o("provider" to s("workbuddy"), "uid" to s("u1"), "accessToken" to s("t")),
                null,
                null,
                mutableListOf(),
            )
        }
        assertError(
            "缺少凭证（accessToken / refreshToken / apiKey / modelAppKey 等均为空）",
        ) {
            t.importSingleAccountFile(
                "workbuddy",
                o("id" to s("w1"), "provider" to s("workbuddy"), "uid" to s("u1")),
                null,
                null,
                mutableListOf(),
            )
        }
    }

    @Test
    fun `importBatchAccountFile skips other providers`() {
        val records = mutableListOf<JsonObject>()
        val outcome = t.importBatchAccountFile(
            "workbuddy",
            arr(
                listOf(
                    o("id" to s("w1"), "provider" to s("workbuddy"), "uid" to s("u1"), "accessToken" to s("t")),
                    o("id" to s("t1"), "provider" to s("trae"), "uid" to s("555"), "accessToken" to s("t")),
                ),
            ),
            null,
            null,
            null,
            records,
            now = 1,
        )
        assertEquals(1, outcome.otherProviderSkipped)
        assertEquals(1, outcome.result.added)
        assertTrue(outcome.created)
        val json = outcome.toJson()
        assertEquals(b(true), json["batch"])
        assertEquals(JsonPrimitive(1), json["otherProviderSkipped"])
        assertEquals(b(true), json["proxySaved"])
        assertEquals(JsonNull, json["account"])
    }

    @Test
    fun `importBatchAccountFile all-other-providers message`() {
        assertError(
            "导出文件中没有属于当前提供商的账号（已忽略 1 个其他提供商账号）；如需导入全部提供商请到「设置 → 账号导入」",
        ) {
            t.importBatchAccountFile(
                "workbuddy",
                arr(listOf(o("id" to s("t1"), "provider" to s("trae"), "uid" to s("555"), "accessToken" to s("t")))),
                null,
                null,
                null,
                mutableListOf(),
            )
        }
    }

    @Test
    fun `importBatchAccountFile single match naming`() {
        val records = mutableListOf<JsonObject>()
        t.importBatchAccountFile(
            "workbuddy",
            arr(
                listOf(
                    o("id" to s("w1"), "provider" to s("workbuddy"), "uid" to s("u1"), "accessToken" to s("t"), "name" to s("Own")),
                    o("id" to s("w2"), "provider" to s("workbuddy"), "uid" to s("u2"), "accessToken" to s("t"), "name" to s("Own2")),
                ),
            ),
            null,
            "批量名",
            null,
            records,
            now = 1,
        )
        // Two matches: the override name is NOT applied.
        assertEquals(s("Own"), records[0]["name"])
        assertEquals(s("Own2"), records[1]["name"])

        val single = mutableListOf<JsonObject>()
        t.importBatchAccountFile(
            "workbuddy",
            arr(
                listOf(
                    o("id" to s("w3"), "provider" to s("workbuddy"), "uid" to s("u3"), "accessToken" to s("t"), "name" to s("Own3")),
                ),
            ),
            null,
            "批量名",
            null,
            single,
            now = 1,
        )
        assertEquals(s("批量名"), single[0]["name"])
        assertEquals(b(true), single[0]["nameCustom"])
    }

    @Test
    fun `importBatchAccountFile empty and mixed records pass through`() {
        assertError("导出文件中没有可导入的账号") {
            t.importBatchAccountFile("workbuddy", arr(emptyList()), null, null, null, mutableListOf())
        }
        // Non-object entries pass through to importAccounts which reports them as failures.
        val outcome = t.importBatchAccountFile(
            "workbuddy",
            arr(listOf(s("junk"), o("id" to s("w1"), "provider" to s("workbuddy"), "uid" to s("u1"), "accessToken" to s("t")))),
            null,
            null,
            null,
            mutableListOf(),
            now = 1,
        )
        assertEquals(1, outcome.result.failed)
        assertEquals(1, outcome.result.added)
    }
}
