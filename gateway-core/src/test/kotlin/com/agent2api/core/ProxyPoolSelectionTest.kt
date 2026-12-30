package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

// proxy-pool-pure: 对照上游 v3.7.6 的纯选择/同步/用量/缓存规则。
class ProxyPoolSelectionTest {

    // ---- fixtures ----

    private fun manualItem(
        id: String = "px_manual",
        name: String = "manual",
        protocol: String = "http",
        host: String = "127.0.0.1",
        port: Int? = 8080,
        username: String = "",
        password: String = "",
        nonDirect: Boolean = false,
        enabled: Boolean = true,
        createdAt: Long = 100L,
        updatedAt: Long = 100L,
        lastTest: JsonElement? = null,
    ): JsonObject = buildJsonObject {
        put("id", id)
        put("name", name)
        put("source", "manual")
        put("enabled", enabled)
        put("protocol", protocol)
        put("host", host)
        if (port != null) put("port", port)
        put("username", username)
        put("password", password)
        put("nonDirect", nonDirect)
        put("createdAt", createdAt)
        put("updatedAt", updatedAt)
        if (lastTest != null) put("lastTest", lastTest) else put("lastTest", JsonNull)
    }

    private fun clashItem(
        id: String,
        uid: String,
        name: String = uid,
        port: Int? = 18001,
        enabled: Boolean = true,
        localDisabled: Boolean? = null,
        createdAt: Long = 100L,
        updatedAt: Long = 100L,
        lastTest: JsonElement? = null,
    ): JsonObject = buildJsonObject {
        put("id", id)
        put("name", name)
        put("source", "clash")
        put("listenerUid", uid)
        if (port != null) put("port", port)
        put("enabled", enabled)
        if (localDisabled != null) put("localDisabled", localDisabled)
        put("createdAt", createdAt)
        put("updatedAt", updatedAt)
        if (lastTest != null) put("lastTest", lastTest) else put("lastTest", JsonNull)
    }

    private fun proxy(
        host: String = "203.0.113.9",
        port: Int = 1080,
        protocol: String = "http",
        username: String = "",
        password: String = "",
        nonDirect: Boolean = true,
        label: String = "edge",
    ): ResolvedProxy = ResolvedProxy(
        source = "manual",
        protocol = protocol,
        host = host,
        port = port,
        username = username,
        password = password,
        label = label,
        nonDirect = nonDirect,
    )

    private fun JsonObject.str(key: String): String {
        val value = this[key]
        return if (value is JsonPrimitive && value.isString) value.content else ""
    }

    private fun JsonObject.intOrNull(key: String): Int? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

    private fun JsonObject.boolOrNull(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

    private fun JsonObject.longOrNull(key: String): Long? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

    // ---- resolve_account_proxy: 来源分发 ----

    @Test
    fun accountProxyNullConfigMeansInherit() {
        val items = emptyList<JsonObject>()
        assertNull(ProxyPool.resolveAccountProxy(null, items, ClashSnapshot.UNAVAILABLE))
        assertNull(ProxyPool.resolveAccountProxy(JsonNull, items, ClashSnapshot.UNAVAILABLE))
    }

    @Test
    fun accountProxyDirectAndSystemInherit() {
        val direct = Json.parseToJsonElement("""{"source":"direct"}""").jsonObject
        val system = Json.parseToJsonElement("""{"source":"system"}""").jsonObject
        assertNull(ProxyPool.resolveAccountProxy(direct, emptyList(), ClashSnapshot.UNAVAILABLE))
        assertNull(ProxyPool.resolveAccountProxy(system, emptyList(), ClashSnapshot.UNAVAILABLE))
    }

    @Test
    fun accountProxyRejectsUnknownAndRetiredSources() {
        val retired = Json.parseToJsonElement("""{"source":"subscription"}""").jsonObject
        val retiredResult = ProxyPool.resolveAccountProxy(retired, emptyList(), ClashSnapshot.UNAVAILABLE)
        assertTrue(retiredResult is ProxyResolution.Failed)
        assertEquals(ProxyPool.RETIRED_HINT, (retiredResult as ProxyResolution.Failed).reason)

        val rotate = Json.parseToJsonElement("""{"source":"rotate"}""").jsonObject
        assertEquals("代理轮询档未移植（Android 纯规则层不读取轮换配置）", (ProxyPool.resolveAccountProxy(rotate, emptyList(), ClashSnapshot.UNAVAILABLE) as ProxyResolution.Failed).reason)

        val unknown = Json.parseToJsonElement("""{"source":"quic"}""").jsonObject
        assertEquals("不支持的代理来源: quic", (ProxyPool.resolveAccountProxy(unknown, emptyList(), ClashSnapshot.UNAVAILABLE) as ProxyResolution.Failed).reason)

        val missing = Json.parseToJsonElement("""{}""").jsonObject
        assertEquals("不支持的代理来源: undefined", (ProxyPool.resolveAccountProxy(missing, emptyList(), ClashSnapshot.UNAVAILABLE) as ProxyResolution.Failed).reason)

        val notObject = JsonPrimitive("pool")
        assertEquals("不支持的代理来源: undefined", (ProxyPool.resolveAccountProxy(notObject, emptyList(), ClashSnapshot.UNAVAILABLE) as ProxyResolution.Failed).reason)
    }

    @Test
    fun accountProxyPoolRequiresIdAndResolvesManualEntry() {
        val emptyId = Json.parseToJsonElement("""{"source":"pool"}""").jsonObject
        assertEquals("代理引用缺少条目 id", (ProxyPool.resolveAccountProxy(emptyId, emptyList(), ClashSnapshot.UNAVAILABLE) as ProxyResolution.Failed).reason)

        val ref = Json.parseToJsonElement("""{"source":"pool","proxyId":"px_manual"}""").jsonObject
        val item = manualItem(name = "公司出口", host = "10.0.0.8", port = 3128)
        val resolved = ProxyPool.resolveAccountProxy(ref, listOf(item), ClashSnapshot.UNAVAILABLE)
        assertTrue(resolved is ProxyResolution.Resolved)
        val edge = (resolved as ProxyResolution.Resolved).proxy
        assertEquals("http", edge.protocol)
        assertEquals("10.0.0.8", edge.host)
        assertEquals(3128, edge.port)
        assertEquals("公司出口", edge.label)
        assertFalse(edge.nonDirect)
    }

    @Test
    fun accountProxyCustomDefaultsAndValidation() {
        val custom = Json.parseToJsonElement(
            """{"source":"custom","protocol":"socks5","host":"127.0.0.1","port":"1080","username":"u","password":"p"}"""
        ).jsonObject
        val edge = (ProxyPool.resolveAccountProxy(custom, emptyList(), ClashSnapshot.UNAVAILABLE) as ProxyResolution.Resolved).proxy
        assertEquals("socks5", edge.protocol)
        assertEquals(1080, edge.port)
        assertEquals("socks5://127.0.0.1:1080", edge.label)
        assertFalse(edge.nonDirect)

        val labelled = Json.parseToJsonElement(
            """{"source":"custom","protocol":"http","host":"127.0.0.1","port":1080,"label":"lab","nonDirect":true}"""
        ).jsonObject
        val edge2 = (ProxyPool.resolveAccountProxy(labelled, emptyList(), ClashSnapshot.UNAVAILABLE) as ProxyResolution.Resolved).proxy
        assertEquals("lab", edge2.label)
        assertTrue(edge2.nonDirect)

        val invalidNonDirect = Json.parseToJsonElement(
            """{"source":"custom","protocol":"http","host":"127.0.0.1","port":1080,"nonDirect":"yes"}"""
        ).jsonObject
        assertEquals(
            "非直连代理选项必须是布尔值",
            (ProxyPool.resolveAccountProxy(invalidNonDirect, emptyList(), ClashSnapshot.UNAVAILABLE) as ProxyResolution.Failed).reason,
        )
    }

    @Test
    fun accountProxyClashRequiresAvailableSnapshot() {
        val clash = Json.parseToJsonElement("""{"source":"clash","listenerUid":"台湾01"}""").jsonObject
        val unavailable = ProxyPool.resolveAccountProxy(clash, emptyList(), ClashSnapshot.UNAVAILABLE)
        assertEquals("EasyClash 配置不可用", (unavailable as ProxyResolution.Failed).reason)

        val broken = ClashSnapshot(available = false, error = "boom")
        val withError = ProxyPool.resolveAccountProxy(clash, emptyList(), broken)
        assertEquals("EasyClash 配置不可用（boom）", (withError as ProxyResolution.Failed).reason)
    }

    @Test
    fun accountProxyClashMixedAndListenerMapping() {
        val mixedConfig = Json.parseToJsonElement("""{"source":"clash","listenerUid":"__mixed__"}""").jsonObject
        val noMixed = ProxyPool.resolveAccountProxy(mixedConfig, emptyList(), ClashSnapshot(available = true))
        assertEquals("EasyClash 未启用混合端口", (noMixed as ProxyResolution.Failed).reason)

        val mixed = ClashSnapshot(available = true, mixedPort = 7897)
        val mixedEdge = (ProxyPool.resolveAccountProxy(mixedConfig, emptyList(), mixed) as ProxyResolution.Resolved).proxy
        assertEquals("127.0.0.1", mixedEdge.host)
        assertEquals(7897, mixedEdge.port)
        assertEquals("EasyClash 混合端口 7897", mixedEdge.label)
        assertFalse(mixedEdge.nonDirect)

        val listenerConfig = Json.parseToJsonElement("""{"source":"clash","listenerUid":"台湾05"}""").jsonObject
        val snapshot = ClashSnapshot(
            available = true,
            listeners = listOf(ClashListener(uid = "台湾05", name = "台湾05", port = 18002)),
        )
        val edge = (ProxyPool.resolveAccountProxy(listenerConfig, emptyList(), snapshot) as ProxyResolution.Resolved).proxy
        assertEquals(18002, edge.port)
        assertEquals("台湾05（:18002）", edge.label)

        val disabledSnapshot = snapshot.copy(
            listeners = listOf(ClashListener(uid = "台湾05", name = "台湾05", port = 18002, enabled = false)),
        )
        val disabled = ProxyPool.resolveAccountProxy(listenerConfig, emptyList(), disabledSnapshot)
        assertEquals(
            "EasyClash 端口映射「台湾05」已禁用",
            (disabled as ProxyResolution.Failed).reason,
        )
    }

    // ---- resolve_reference / 池条目解析 ----

    @Test
    fun referenceMissingDisabledAndRetired() {
        val missing = ProxyPool.resolveReference(emptyList(), "px_none", ClashSnapshot.UNAVAILABLE)
        assertEquals("代理「px_none」不存在或已被删除", (missing as ProxyResolution.Failed).reason)

        val disabled = ProxyPool.resolveReference(
            listOf(manualItem(name = "停用出口", enabled = false)),
            "px_manual",
            ClashSnapshot.UNAVAILABLE,
        )
        assertEquals("代理「停用出口」已禁用（在「网络代理」页启用它）", (disabled as ProxyResolution.Failed).reason)

        val retired = buildJsonObject {
            put("id", "px_old")
            put("name", "old")
            put("source", "subscription")
        }
        val retiredResult = ProxyPool.resolveReference(listOf(retired), "px_old", ClashSnapshot.UNAVAILABLE)
        assertEquals(ProxyPool.RETIRED_HINT, (retiredResult as ProxyResolution.Failed).reason)

        val localDisabled = ProxyPool.resolveReference(
            listOf(clashItem(id = "px_c", uid = "台湾05", localDisabled = true)),
            "px_c",
            ClashSnapshot(available = true, listeners = listOf(ClashListener("台湾05", "台湾05", port = 18001))),
        )
        assertEquals("代理「台湾05」已禁用（在「网络代理」页启用它）", (localDisabled as ProxyResolution.Failed).reason)
    }

    @Test
    fun referenceClashResyncsStaleListenerOnce() {
        val stale = crashItemForResync()
        var resyncCalls = 0
        val refreshed = listOf(clashItem(id = "px_tw13", uid = "台湾12", name = "台湾12", port = 18001))
        val snapshot = ClashSnapshot(
            available = true,
            listeners = listOf(ClashListener(uid = "台湾12", name = "台湾12", port = 18001)),
        )
        val resolved = ProxyPool.resolveReference(listOf(stale), "px_tw13", snapshot) {
            resyncCalls += 1
            refreshed
        }
        assertEquals(1, resyncCalls)
        assertTrue(resolved is ProxyResolution.Resolved)
        assertEquals("台湾12", (resolved as ProxyResolution.Resolved).proxy.label)

        var missingCalls = 0
        val failed = ProxyPool.resolveReference(listOf(clashItem(id = "px_gone", uid = "old")), "px_gone", snapshot) {
            missingCalls += 1
            emptyList()
        }
        assertEquals(1, missingCalls)
        assertTrue(failed is ProxyResolution.Failed)
    }

    private fun crashItemForResync(): JsonObject = clashItem(id = "px_tw13", uid = "台湾13", name = "台湾13", port = 18001)

    @Test
    fun referenceWrapFailureCarriesEntryName() {
        val broken = JsonObject(manualItem(name = "坏出口").toMutableMap().also { it["nonDirect"] = JsonPrimitive("yes") })
        val failed = ProxyPool.resolveReference(listOf(broken), "px_manual", ClashSnapshot.UNAVAILABLE)
        assertEquals(
            "代理「坏出口」不可用: 非直连代理选项必须是布尔值",
            (failed as ProxyResolution.Failed).reason,
        )

        val portless = manualItem(name = "无端口", host = "10.0.0.8", port = null)
        val resolved = ProxyPool.resolveReference(listOf(portless), "px_manual", ClashSnapshot.UNAVAILABLE)
        assertTrue(resolved is ProxyResolution.Resolved)
        assertNull((resolved as ProxyResolution.Resolved).proxy.port)
    }

    // ---- reconcile_clash_items ----

    @Test
    fun reconcileMigratesSwappedNodeOnSamePort() {
        val lastTest = Json.parseToJsonElement("""{"success":true,"ip":"143.246.48.28","durationMs":12,"at":90,"error":null}""")
        val items = listOf(
            manualItem(),
            clashItem(id = "px_tw13", uid = "台湾13", name = "台湾13", port = 18001, localDisabled = true, lastTest = lastTest),
            clashItem(id = "px_tw05", uid = "台湾05", name = "台湾05", port = 18002, lastTest = lastTest),
        )
        val snapshot = ClashSnapshot(
            available = true,
            listeners = listOf(
                ClashListener(uid = "台湾12", name = "台湾12", port = 18001),
                ClashListener(uid = "台湾05", name = "台湾05", port = 18002),
            ),
        )
        var newIdCalls = 0
        val result = ProxyPool.reconcileClashItems(items, snapshot, 200L) {
            newIdCalls += 1
            "px_new"
        }
        assertEquals(1, result.changes)
        assertEquals(0, newIdCalls)
        assertEquals(3, result.items.size)
        val migrated = result.items.first { it.str("id") == "px_tw13" }
        assertEquals("台湾12", migrated.str("listenerUid"))
        assertEquals("台湾12", migrated.str("name"))
        assertEquals(18001, migrated.intOrNull("port"))
        assertEquals(100L, migrated.longOrNull("createdAt"))
        assertEquals(200L, migrated.longOrNull("updatedAt"))
        assertEquals(JsonPrimitive(true), migrated["localDisabled"])
        assertEquals(JsonNull, migrated["lastTest"])
        val untouched = result.items.first { it.str("id") == "px_tw05" }
        assertEquals(lastTest, untouched["lastTest"])
    }

    @Test
    fun reconcileKeepsUidWhenNodeChangesPortAndImportsNewNode() {
        val items = listOf(
            clashItem(
                id = "px_tw13",
                uid = "台湾13",
                name = "台湾13",
                port = 18001,
                lastTest = Json.parseToJsonElement("""{"success":true,"ip":"1.2.3.4","durationMs":8,"at":90,"error":null}"""),
            ),
        )
        val snapshot = ClashSnapshot(
            available = true,
            listeners = listOf(
                ClashListener(uid = "台湾13", name = "台湾13", port = 18009),
                ClashListener(uid = "台湾12", name = "台湾12", port = 18001),
            ),
        )
        var newIdCalls = 0
        val result = ProxyPool.reconcileClashItems(items, snapshot, 200L) {
            newIdCalls += 1
            "px_new"
        }
        assertEquals(2, result.changes)
        assertEquals(1, newIdCalls)
        assertEquals(2, result.items.size)
        assertEquals("px_new", result.items[0].str("id"))
        val kept = result.items.first { it.str("id") == "px_tw13" }
        assertEquals("台湾13", kept.str("listenerUid"))
        assertEquals(18009, kept.intOrNull("port"))
        assertNotEquals(JsonNull, kept["lastTest"])
        val imported = result.items[0]
        assertEquals("clash", imported.str("source"))
        assertEquals("台湾12", imported.str("listenerUid"))
        assertEquals(18001, imported.intOrNull("port"))
        assertEquals(200L, imported.longOrNull("createdAt"))
        assertEquals(JsonNull, imported["lastTest"])
    }

    @Test
    fun reconcileNeverMigratesAcrossPortsOrMixedEntry() {
        val items = listOf(
            clashItem(id = "px_mixed", uid = "__mixed__", name = "EasyClash 混合端口", port = 7897),
            clashItem(id = "px_tw13", uid = "台湾13", name = "台湾13", port = 18001),
        )
        val snapshot = ClashSnapshot(
            available = true,
            mixedPort = 7897,
            listeners = listOf(
                ClashListener(uid = "台湾12", name = "台湾12", port = 18009),
                ClashListener(uid = "台湾08", name = "台湾08", port = 7897),
            ),
        )
        var counter = 0
        val result = ProxyPool.reconcileClashItems(items, snapshot, 200L) {
            counter += 1
            "px_new$counter"
        }
        assertEquals(3, result.changes)
        assertEquals(3, result.items.size)
        assertTrue(result.items.none { it.str("id") == "px_tw13" })
        assertEquals("px_new2", result.items[0].str("id"))
        assertEquals("台湾08", result.items[0].str("listenerUid"))
        assertEquals("px_new1", result.items[1].str("id"))
        assertEquals("台湾12", result.items[1].str("listenerUid"))
        val keptMixed = result.items[2]
        assertEquals("px_mixed", keptMixed.str("id"))
        assertEquals("__mixed__", keptMixed.str("listenerUid"))
        assertEquals(7897, keptMixed.intOrNull("port"))
    }

    @Test
    fun reconcileBackfillsLegacyMixedPortIdempotently() {
        val legacy = clashItem(id = "px_legacy", uid = "台湾14", name = "台湾14", port = null)
        val snapshot = ClashSnapshot(
            available = true,
            mixedPort = 7897,
            listeners = listOf(ClashListener(uid = "台湾14", name = "台湾14", port = 18004)),
        )
        var newIdCalls = 0
        val first = ProxyPool.reconcileClashItems(listOf(legacy), snapshot, 200L) {
            newIdCalls += 1
            "px_new"
        }
        assertEquals(2, first.changes)
        assertEquals(1, newIdCalls)
        assertEquals(7897, first.items.first { it.str("id") == "px_new" }.intOrNull("port"))
        assertEquals("__mixed__", first.items.first { it.str("id") == "px_new" }.str("listenerUid"))
        assertEquals("EasyClash 混合端口", first.items.first { it.str("id") == "px_new" }.str("name"))
        assertEquals(18004, first.items.first { it.str("id") == "px_legacy" }.intOrNull("port"))

        var secondCalls = 0
        val second = ProxyPool.reconcileClashItems(first.items, snapshot, 300L) {
            secondCalls += 1
            "px_other"
        }
        assertEquals(0, second.changes)
        assertEquals(0, secondCalls)
        assertEquals(first.items, second.items)
        assertEquals(0, ProxyPool.reconcileClashItems(second.items, snapshot, 400L) { "px_unused" }.changes)

        val moved = ClashSnapshot(
            available = true,
            mixedPort = 7897,
            listeners = listOf(ClashListener(uid = "台湾08", name = "台湾08", port = 18004)),
        )
        var movedCalls = 0
        val third = ProxyPool.reconcileClashItems(second.items, moved, 500L) {
            movedCalls += 1
            "px_unexpected"
        }
        assertEquals(1, third.changes)
        assertEquals(0, movedCalls)
        val migrated = third.items.first { it.str("id") == "px_legacy" }
        assertEquals("台湾08", migrated.str("listenerUid"))
        assertEquals("台湾08", migrated.str("name"))
        assertEquals(500L, migrated.longOrNull("updatedAt"))
        assertEquals(JsonNull, migrated["lastTest"])
    }

    @Test
    fun removableDetachedClashAndBlocksSyncingRemoval() {
        val manual = manualItem()
        val mixed = clashItem(id = "px_mixed", uid = "__mixed__", name = "EasyClash 混合端口", port = 7897)
        val nodeOff = clashItem(id = "px_node_off", uid = "node-off", name = "node-off", port = 18001, enabled = false)
        val nodeGone = clashItem(id = "px_node_gone", uid = "node-gone", name = "node-gone", port = 18002)
        val items = listOf(manual, mixed, nodeOff, nodeGone)

        assertTrue(ProxyPool.isDeletableWith(manual, ClashSnapshot.UNAVAILABLE))
        assertTrue(ProxyPool.isDeletableWith(mixed, ClashSnapshot.UNAVAILABLE))
        assertTrue(ProxyPool.isDeletableWith(nodeOff, ClashSnapshot.UNAVAILABLE))
        assertTrue(ProxyPool.isDeletableWith(nodeGone, ClashSnapshot.UNAVAILABLE))

        val live = ClashSnapshot(
            available = true,
            listeners = listOf(ClashListener(uid = "node-off", name = "node-off", port = 18001, enabled = false)),
        )
        assertFalse(ProxyPool.isDeletableWith(nodeOff, live))
        assertTrue(ProxyPool.isDeletableWith(mixed, live))

        val blocked = ProxyPool.remove(items, "px_node_off", live)
        assertEquals(ProxyPool.CLASH_SYNCING_REMOVE_HINT, blocked.exceptionOrNull()!!.message)

        val removedMixed = ProxyPool.remove(items, "px_mixed", live).getOrThrow()
        assertEquals("EasyClash 混合端口", removedMixed.name)
        assertEquals(3, removedMixed.items.size)
        assertTrue(removedMixed.items.none { it.str("id") == "px_mixed" })

        val removedManual = ProxyPool.remove(items, "px_manual", live).getOrThrow()
        assertEquals("manual", removedManual.name)
        assertEquals(3, removedManual.items.size)

        val unknown = ProxyPool.remove(items, "px_none", live)
        assertEquals("代理「px_none」不存在", unknown.exceptionOrNull()!!.message)

        val retired = buildJsonObject {
            put("id", "px_old")
            put("name", "old")
            put("source", "subscription")
        }
        val retiredResult = ProxyPool.remove(listOf(retired), "px_old", live)
        assertEquals(ProxyPool.RETIRED_HINT, retiredResult.exceptionOrNull()!!.message)
    }

    // ---- 手工条目归一化 / 批量导入 / 启用 / 测速 ----

    @Test
    fun normalizeManualItemAppliesDefaultsAndTrims() {
        val input = Json.parseToJsonElement(
            """{"name":"  my proxy  ","protocol":"SOCKS5","host":"LOCALHOST","port":"1080","username":"u","password":"p"}"""
        ).jsonObject
        var newIdCalls = 0
        val items = ProxyPool.create(emptyList(), input, 500L) {
            newIdCalls += 1
            "px_created"
        }.getOrThrow()
        assertEquals(1, newIdCalls)
        val item = items[0]
        assertEquals("px_created", item.str("id"))
        assertEquals("my proxy", item.str("name"))
        assertEquals("manual", item.str("source"))
        assertEquals("socks5", item.str("protocol"))
        assertEquals("localhost", item.str("host"))
        assertEquals(1080, item.intOrNull("port"))
        assertEquals(500L, item.longOrNull("createdAt"))
        assertEquals(500L, item.longOrNull("updatedAt"))
        assertFalse(item.boolOrNull("nonDirect")!!)
        assertTrue(item.boolOrNull("enabled")!!)
    }

    @Test
    fun normalizeManualItemRejectsInvalidFields() {
        fun create(fragment: String): String = ProxyPool.create(
            emptyList(),
            Json.parseToJsonElement(fragment).jsonObject,
            1L,
        ) { "px_x" }.exceptionOrNull()!!.message!!

        assertEquals("请填写代理名称", create("""{"name":"  "}"""))
        assertEquals("代理协议只支持 http 或 socks5", create("""{"name":"a","protocol":"https"}"""))
        assertEquals("代理端口必须是 1-65535 的整数", create("""{"name":"a","host":"127.0.0.1","port":0}"""))
        assertEquals("代理端口必须是 1-65535 的整数", create("""{"name":"a","host":"127.0.0.1","port":70000}"""))
        assertEquals("非直连代理选项必须是布尔值", create("""{"name":"a","host":"127.0.0.1","port":1,"nonDirect":"true"}"""))
        assertEquals("代理主机只能填写域名或 IP 地址，不能包含协议、端口或路径", create("""{"name":"a","host":"http://x.y.z"}"""))
        assertEquals("代理主机地址无效", create("""{"name":"a","host":"-" }"""))
        assertEquals("代理账号和密码必须是文本", create("""{"name":"a","host":"127.0.0.1","port":1,"username":5}"""))
        assertEquals(ProxyPool.RETIRED_HINT, create("""{"name":"a","source":"subscription","host":"127.0.0.1","port":1}"""))
        assertEquals(
            "EasyClash 出口由「同步 EasyClash」自动导入，不能手工新建",
            create("""{"name":"a","source":"clash","host":"127.0.0.1","port":1}"""),
        )
        assertEquals(
            "代理账号和密码不能超过 200 个字符",
            create("""{"name":"a","host":"127.0.0.1","port":1,"password":""" + "\"" + "p".repeat(201) + "\"}"),
        )
    }

    @Test
    fun batchImportTreatsNonDirectAsPartOfConnection() {
        val direct = manualItem(id = "px_direct", host = "1.1.1.1", port = 8080, nonDirect = false)
        val entry = Json.parseToJsonElement("""{"name":"nd","host":"1.1.1.1","port":8080,"nonDirect":true}""")
        val input = buildJsonObject { put("items", JsonArray(listOf(entry))) }
        val first = ProxyPool.createBatch(listOf(direct), input, 5L) { "px_nd" }.getOrThrow()
        assertEquals(listOf(0), first.added.map { it.index })
        assertTrue(first.duplicates.isEmpty())
        assertEquals(true, first.items[0].boolOrNull("nonDirect"))

        val again = ProxyPool.createBatch(first.items, input, 6L) { "px_nd2" }.getOrThrow()
        assertEquals(listOf(0), again.duplicates)
        assertTrue(again.added.isEmpty())
    }
    @Test
    fun updateKeepsIdentityAndRejectsClash() {
        val existing = manualItem(id = "px_manual", name = "old", createdAt = 100L)
        val input = Json.parseToJsonElement("""{"id":"px_manual","name":"new","host":"10.1.1.1","port":8080}""").jsonObject
        val items = ProxyPool.update(listOf(existing), input, 900L) { "px_other" }.getOrThrow()
        val item = items[0]
        assertEquals("px_manual", item.str("id"))
        assertEquals("new", item.str("name"))
        assertEquals(100L, item.longOrNull("createdAt"))
        assertEquals(900L, item.longOrNull("updatedAt"))

        val missingId = ProxyPool.update(listOf(existing), buildJsonObject { put("name", "x") }, 1L) { "px_x" }
        assertEquals("缺少代理 id", missingId.exceptionOrNull()!!.message)

        val unknown = ProxyPool.update(listOf(existing), Json.parseToJsonElement("""{"id":"px_none"}""").jsonObject, 1L) { "px_x" }
        assertEquals("代理「px_none」不存在", unknown.exceptionOrNull()!!.message)

        val clash = clashItem(id = "px_c", uid = "台湾05")
        val clashResult = ProxyPool.update(listOf(clash), Json.parseToJsonElement("""{"id":"px_c","name":"x"}""").jsonObject, 1L) { "px_x" }
        assertEquals(ProxyPool.CLASH_READONLY_HINT, clashResult.exceptionOrNull()!!.message)
    }

    @Test
    fun batchImportSeparatesAddedDuplicatesAndErrors() {
        val existing = manualItem(id = "px_existing", host = "10.0.0.1", port = 1080)
        val entries = listOf<JsonElement>(
            Json.parseToJsonElement("""{"name":"A","host":"1.1.1.1","port":8080}"""),
            Json.parseToJsonElement("""{"name":"A2","host":"1.1.1.1","port":8080}"""),
            Json.parseToJsonElement("""{"name":"  ","host":"2.2.2.2","port":8080}"""),
            JsonPrimitive("oops"),
            Json.parseToJsonElement("""{"name":"dup existing","host":"10.0.0.1","port":"1080"}"""),
        )
        val input = buildJsonObject { put("items", JsonArray(entries)) }
        var newIdCalls = 0
        val result = ProxyPool.createBatch(listOf(existing), input, 700L) {
            newIdCalls += 1
            "px_batch"
        }.getOrThrow()
        // upstream import.rs create 在重复判定之前就对每条通过校验的条目调用 normalize_item 并生成 id。
        assertEquals(3, newIdCalls)
        assertEquals(listOf(0), result.added.map { it.index })
        assertEquals(listOf(1, 4), result.duplicates)
        assertEquals(listOf(2, 3), result.errors.map { it.index })
        assertEquals("请填写代理名称", result.errors[0].error)
        assertEquals("代理条目必须是对象", result.errors[1].error)
        assertEquals(2, result.items.size)
        assertEquals("px_existing", result.items[1].str("id"))

        val empty = ProxyPool.createBatch(emptyList(), buildJsonObject { put("items", JsonArray(emptyList())) }, 1L) { "x" }
        assertEquals("每次批量添加需要 1-500 条代理", empty.exceptionOrNull()!!.message)
        val notArray = ProxyPool.createBatch(emptyList(), buildJsonObject { put("items", "nope") }, 1L) { "x" }
        assertEquals("批量代理必须是数组", notArray.exceptionOrNull()!!.message)
        val tooMany = JsonArray(List(501) { Json.parseToJsonElement("""{"name":"n$it","host":"1.1.1.1","port":1}""") })
        val over = ProxyPool.createBatch(emptyList(), buildJsonObject { put("items", tooMany) }, 1L) { "x" }
        assertEquals("每次批量添加需要 1-500 条代理", over.exceptionOrNull()!!.message)
    }

    @Test
    fun setEnabledTogglesManualAndRespectsClashSourceSwitch() {
        val manual = manualItem()
        val off = ProxyPool.setEnabled(listOf(manual), "px_manual", false, 300L).getOrThrow()
        assertEquals("manual", off.name)
        assertFalse(off.enabled)
        assertEquals(JsonPrimitive(false), off.items[0]["enabled"])
        assertEquals(300L, off.items[0].longOrNull("updatedAt"))
        assertTrue(ProxyPool.setEnabled(off.items, "px_manual", true, 400L).getOrThrow().items[0].boolOrNull("enabled")!!)

        val clash = clashItem(id = "px_c", uid = "台湾05", enabled = true)
        val disabled = ProxyPool.setEnabled(listOf(clash), "px_c", false, 300L).getOrThrow()
        assertFalse(disabled.enabled)
        assertEquals(JsonPrimitive(true), disabled.items[0]["enabled"])
        assertEquals(JsonPrimitive(true), disabled.items[0]["localDisabled"])
        assertFalse(ProxyPool.isEnabled(disabled.items[0]))

        val enabled = ProxyPool.setEnabled(disabled.items, "px_c", true, 400L).getOrThrow()
        assertTrue(enabled.enabled)
        assertNull(enabled.items[0]["localDisabled"])
        assertTrue(ProxyPool.isEnabled(enabled.items[0]))

        // EasyClash 条目缺少 enabled 字段时不算源停用（upstream 仅拒绝显式 false）。
        val noSourceFlag = buildJsonObject {
            put("id", "px_untagged")
            put("name", "untagged")
            put("source", "clash")
            put("listenerUid", "台湾07")
            put("localDisabled", true)
        }
        assertFalse(ProxyPool.isEnabled(noSourceFlag))
        val restored = ProxyPool.setEnabled(listOf(noSourceFlag), "px_untagged", true, 500L).getOrThrow()
        assertNull(restored.items[0]["localDisabled"])
        assertTrue(ProxyPool.isEnabled(restored.items[0]))

        val sourceOff = clashItem(id = "px_off", uid = "台湾06", enabled = false)
        val refused = ProxyPool.setEnabled(listOf(sourceOff), "px_off", true, 1L)
        assertEquals("这条在 EasyClash 里是停用的，请到 EasyClash 里打开它", refused.exceptionOrNull()!!.message)

        val retired = buildJsonObject {
            put("id", "px_old")
            put("name", "old")
            put("source", "subscription")
        }
        assertEquals(ProxyPool.RETIRED_HINT, ProxyPool.setEnabled(listOf(retired), "px_old", true, 1L).exceptionOrNull()!!.message)
        assertEquals("代理「px_none」不存在", ProxyPool.setEnabled(emptyList(), "px_none", true, 1L).exceptionOrNull()!!.message)
    }

    @Test
    fun recordTestWritesLastTestForSyncedClashEntries() {
        val clash = clashItem(id = "px_c", uid = "台湾05")
        val outcome = ProxyTestOutcome(success = true, ip = "9.9.9.9", durationMs = 42L)
        val items = ProxyPool.recordTest(listOf(clash), "px_c", outcome, 800L).getOrThrow()
        val lastTest = items[0]["lastTest"] as JsonObject
        assertEquals(JsonPrimitive(true), lastTest["success"])
        assertEquals(JsonPrimitive("9.9.9.9"), lastTest["ip"])
        assertEquals(JsonPrimitive(42L), lastTest["durationMs"])
        assertEquals(JsonPrimitive(800L), lastTest["at"])
        assertEquals(JsonNull, lastTest["error"])

        val failedOutcome = ProxyTestOutcome(success = false, ip = "", durationMs = 9L, error = "timeout")
        val failedItems = ProxyPool.recordTest(items, "px_c", failedOutcome, 900L).getOrThrow()
        assertEquals(JsonPrimitive("timeout"), (failedItems[0]["lastTest"] as JsonObject)["error"])

        val unknown = ProxyPool.recordTest(items, "px_none", outcome, 1L)
        assertEquals("代理「px_none」不存在", unknown.exceptionOrNull()!!.message)
    }

    @Test
    fun listFiltersRetiredAndDescribesDeletableEntries() {
        val retired = buildJsonObject {
            put("id", "px_old")
            put("name", "老订阅")
            put("source", "subscription")
        }
        val manual = manualItem(name = "手动出口")
        val snapshot = ClashSnapshot(
            available = true,
            listeners = listOf(ClashListener(uid = "台湾05", name = "台湾05", port = 18001)),
        )
        val described = ProxyPool.list(listOf(retired, manual), snapshot)
        assertEquals(1, described.size)
        val item = described[0]
        assertEquals("manual", item.str("source"))
        assertEquals(JsonPrimitive(true), item["enabled"])
        assertEquals(JsonPrimitive(true), item["deletable"])
        assertTrue(item["resolved"] is JsonObject)

        val clash = clashItem(id = "px_c", uid = "台湾05", name = "台湾05", port = 18001)
        val clashDescribed = ProxyPool.list(listOf(clash), snapshot)[0]
        assertEquals("clash", clashDescribed.str("source"))
        assertEquals(JsonPrimitive(false), clashDescribed["deletable"])
        val staleListeners = snapshot.copy(listeners = emptyList())
        val detached = ProxyPool.list(listOf(clash), staleListeners)[0]
        assertEquals(JsonPrimitive(true), detached["deletable"])
        assertTrue(detached["resolveError"] is JsonPrimitive)
    }

    // ---- usage.rs ----

    @Test
    fun usageExtractsPoolReferencesFromWrappedConfig() {
        val wrapped = Json.parseToJsonElement("""{"config":{"source":"pool","proxyId":"px_manual"}}""")
        assertEquals("px_manual", ProxyPoolUsage.poolReferenceId(wrapped))

        val direct = Json.parseToJsonElement("""{"config":{"source":"direct"}}""")
        assertNull(ProxyPoolUsage.poolReferenceId(direct))

        val flat = Json.parseToJsonElement("""{"source":"pool","proxyId":"px_flat"}""")
        assertEquals("px_flat", ProxyPoolUsage.poolReferenceId(flat))

        val missingId = Json.parseToJsonElement("""{"source":"pool","proxyId":""}""")
        assertNull(ProxyPoolUsage.poolReferenceId(missingId))

        val references = ProxyPoolUsage.serviceReferences(wrapped)
        assertEquals(listOf(ProxyPoolUsage.ServiceReference("update", "px_manual")), references)
        assertEquals(setOf("px_manual"), ProxyPoolUsage.referencedPoolIds(emptySet(), wrapped))
        assertEquals(setOf("px_store", "px_manual"), ProxyPoolUsage.referencedPoolIds(setOf("px_store"), wrapped))
        assertEquals(setOf("px_store"), ProxyPoolUsage.referencedPoolIds(setOf("px_store"), direct))
        assertEquals(emptyList<ProxyPoolUsage.ServiceReference>(), ProxyPoolUsage.serviceReferences(null))
    }

    // ---- proxies/chain.rs ----

    @Test
    fun chainValidateChecksHostPortAndProtocol() {
        assertTrue(ProxyChain.validate(proxy(protocol = "http")).isSuccess)
        assertTrue(ProxyChain.validate(proxy(protocol = "socks5", username = "u", password = "p")).isSuccess)

        assertEquals("代理端口无效", ProxyChain.validate(proxy(port = 0)).exceptionOrNull()!!.message)
        assertEquals("代理端口无效", ProxyChain.validate(proxy().copy(port = null)).exceptionOrNull()!!.message)
        assertEquals("非直连代理只支持 HTTP 或 SOCKS5", ProxyChain.validate(proxy(protocol = "https")).exceptionOrNull()!!.message)
        assertEquals("缺少代理主机地址", ProxyChain.validate(proxy(host = "  ")).exceptionOrNull()!!.message)
        assertEquals("SOCKS5 用户名和密码不能超过 255 字节", ProxyChain.validate(proxy(protocol = "socks5", username = "a".repeat(256))).exceptionOrNull()!!.message)
        assertTrue(ProxyChain.validate(proxy(protocol = "socks5", username = "a".repeat(255), password = "b".repeat(255))).isSuccess)
    }

    @Test
    fun chainCaptureSelectsDirectSingleAndChain() {
        assertEquals(ProxyChain.Direct, ProxyChain.captureSelected(null) { error("upstream must not be read") }.getOrThrow())

        val directEdge = proxy(nonDirect = false, host = "Example.COM", port = 8080)
        val single = ProxyChain.captureSelected(directEdge) { error("upstream must not be read") }.getOrThrow()
        assertTrue(single is ProxyChain.Single)
        assertEquals("example.com", (single as ProxyChain.Single).proxy.host)

        val target = proxy(nonDirect = true, host = "10.0.0.1", port = 1080)
        val same = ProxyChain.captureSelected(target) { Result.success(proxy(host = "10.0.0.1", port = 1080)) }
        assertEquals("非直连代理不能与系统代理使用同一个地址和端口", same.exceptionOrNull()!!.message)

        val chain = ProxyChain.captureSelected(target) { Result.success(proxy(host = "10.0.0.2", port = 1080)) }.getOrThrow()
        assertTrue(chain is ProxyChain.Chain)
        assertEquals("10.0.0.1", (chain as ProxyChain.Chain).target.host)
        assertEquals("10.0.0.2", chain.upstream.host)

        val invalidTarget = ProxyChain.captureSelected(proxy(port = 0)) { Result.success(proxy()) }
        assertEquals("代理端口无效", invalidTarget.exceptionOrNull()!!.message)
    }

    @Test
    fun chainFingerprintIsStableAndCredentialSensitive() {
        val target = proxy(host = "10.0.0.1", port = 1080)
        val upstream = proxy(host = "10.0.0.2", port = 1080)
        val first = ProxyChain.fingerprint(target, upstream)
        assertEquals(64, first.length)
        assertTrue(first.all { it in "0123456789abcdef" })
        assertEquals(first, ProxyChain.fingerprint(proxy(host = "10.0.0.1", port = 1080), proxy(host = "10.0.0.2", port = 1080)))
        assertNotEquals(first, ProxyChain.fingerprint(target.copy(password = "x"), upstream))
        assertNotEquals(first, ProxyChain.fingerprint(target, upstream.copy(password = "x")))
        val sensitive = ProxyChain.fingerprint(target.copy(password = "topsecret"), upstream)
        assertFalse(sensitive.contains("topsecret"))
    }

    @Test
    fun chainWireValueCarriesEndpointFields() {
        val value = ProxyChain.wireValue(proxy(protocol = "socks5", username = "u", password = "p"))
        assertEquals("socks5", value.str("protocol"))
        assertEquals("203.0.113.9", value.str("host"))
        assertEquals(JsonPrimitive(1080), value["port"])
        assertEquals("u", value.str("username"))
        assertEquals("p", value.str("password"))

        val noPort = ProxyChain.wireValue(proxy().copy(port = null))
        assertEquals(JsonNull, noPort["port"])
    }

    // ---- chain/lease.rs bridge registry ----

    private fun bridgeRegistry(
        ports: ArrayDeque<Int> = ArrayDeque(listOf(40001, 40002, 40003, 40004)),
        maxBridges: Int = ProxyChain.MAX_BRIDGES,
        idleTtlMs: Long = ProxyChain.IDLE_TTL_MS,
    ): BridgeRegistry = BridgeRegistry(
        newPort = { ports.removeFirst() },
        newSecret = { ByteArray(16) { 7 } },
        maxBridges = maxBridges,
        idleTtlMs = idleTtlMs,
    )

    @Test
    fun bridgeEndpointReusesFingerprintAndReportsSnapshot() {
        val registry = bridgeRegistry()
        val passthrough = proxy(nonDirect = false)
        assertEquals(passthrough, registry.endpoint(passthrough, proxy(), 0L).getOrThrow())
        assertEquals(0, registry.size)

        val target = proxy(host = "10.0.0.1", port = 1080)
        val upstream = proxy(host = "10.0.0.2", port = 1080)
        val first = registry.endpoint(target, upstream, 0L).getOrThrow()
        assertEquals("127.0.0.1", first.host)
        assertEquals("http", first.protocol)
        assertEquals(40001, first.port)
        assertEquals(ProxyChain.BRIDGE_USERNAME, first.username)
        assertTrue(first.password.isNotEmpty())
        assertFalse(first.nonDirect)
        assertEquals(1, registry.size)

        val second = registry.endpoint(proxy(host = "10.0.0.1", port = 1080), proxy(host = "10.0.0.2", port = 1080), 10L).getOrThrow()
        assertEquals(40001, second.port)
        assertEquals(1, registry.size)

        val key = ProxyChain.fingerprint(target, upstream)
        val snapshot = registry.snapshot(key)!!
        assertEquals(40001, snapshot.port)
        assertEquals(BridgeRegistry.StartupState.STARTING, snapshot.startup)
        assertEquals(0, snapshot.leases)
        assertNull(registry.snapshot("missing"))
    }

    @Test
    fun bridgeLeaseAndFreezeLifecycle() {
        val registry = bridgeRegistry()
        val target = proxy(host = "10.0.0.1", port = 1080)
        val upstream = proxy(host = "10.0.0.2", port = 1080)
        val key = ProxyChain.fingerprint(target, upstream)

        val lease = registry.lease(target, upstream, 0L).getOrThrow()
        assertEquals(40001, lease.endpoint.port)
        assertEquals(1, registry.snapshot(key)!!.leases)
        lease.close()
        assertEquals(0, registry.snapshot(key)!!.leases)
        lease.close()
        assertEquals(0, registry.snapshot(key)!!.leases)

        val frozen = registry.freeze(ProxyChain.Chain(target, upstream), 20L).getOrThrow()
        assertEquals(40001, frozen.proxy!!.port)
        assertFalse(frozen.usesSystemProxy)
        assertEquals(1, registry.snapshot(key)!!.leases)
        assertFalse(frozen.isAvailable())
        assertEquals(ProxyChain.FROZEN_UNAVAILABLE, frozen.check().exceptionOrNull()!!.message)
        assertTrue(registry.markReady(key))
        assertTrue(frozen.isAvailable())
        frozen.close()
        assertEquals(0, registry.snapshot(key)!!.leases)

        assertTrue(registry.markCancelled(key))
        assertFalse(frozen.isAvailable())
        assertEquals(1, registry.size)
        assertEquals(40002, registry.endpoint(target, upstream, 30L).getOrThrow().port)
    }

    @Test
    fun bridgeFreezeNonChainPathsOnlySealState() {
        val registry = bridgeRegistry()
        val direct = registry.freeze(ProxyChain.Direct, 0L).getOrThrow()
        assertNull(direct.proxy)
        assertFalse(direct.usesSystemProxy)
        assertTrue(direct.isAvailable())
        direct.close()

        val system = registry.freeze(ProxyChain.SystemProxy, 0L).getOrThrow()
        assertNull(system.proxy)
        assertTrue(system.usesSystemProxy)
        assertTrue(system.isAvailable())

        val edge = proxy(nonDirect = false)
        val single = registry.freeze(ProxyChain.Single(edge), 0L).getOrThrow()
        assertEquals(edge, single.proxy)
        assertFalse(single.usesSystemProxy)
        assertTrue(single.isAvailable())
        assertEquals(0, registry.size)
    }

    @Test
    fun bridgeWireJsonMatchesSelectedPath() {
        val registry = bridgeRegistry()
        assertEquals(JsonNull, registry.wireJson(ProxyChain.Direct, 0L).getOrThrow())
        assertEquals(JsonNull, registry.wireJson(ProxyChain.SystemProxy, 0L).getOrThrow())

        val edge = proxy(nonDirect = false)
        assertEquals(ProxyChain.wireValue(edge), registry.wireJson(ProxyChain.Single(edge), 0L).getOrThrow())

        val target = proxy(host = "10.0.0.1", port = 1080)
        val upstream = proxy(host = "10.0.0.2", port = 1080)
        val chainWire = registry.wireJson(ProxyChain.Chain(target, upstream), 0L).getOrThrow() as JsonObject
        assertEquals("http", chainWire.str("protocol"))
        assertEquals("127.0.0.1", chainWire.str("host"))
        assertEquals(40001, (chainWire["port"] as JsonPrimitive).intOrNull)
    }

    @Test
    fun bridgePrunesIdleAndEnforcesCapacity() {
        val idle = bridgeRegistry(idleTtlMs = 1000L)
        val target = proxy(host = "10.0.0.1", port = 1080)
        val upstream = proxy(host = "10.0.0.2", port = 1080)
        assertEquals(40001, idle.endpoint(target, upstream, 0L).getOrThrow().port)
        assertEquals(40001, idle.endpoint(target, upstream, 999L).getOrThrow().port)
        assertEquals(1, idle.size)

        val registry = bridgeRegistry(maxBridges = 1)
        assertEquals(40001, registry.endpoint(target, upstream, 0L).getOrThrow().port)
        val lease = registry.lease(target, upstream, 0L).getOrThrow()
        val other = registry.endpoint(proxy(host = "10.0.0.3", port = 1080), upstream, 0L)
        assertEquals(ProxyChain.TOO_MANY_BRIDGES, other.exceptionOrNull()!!.message)
        lease.close()
        assertEquals(40002, registry.endpoint(proxy(host = "10.0.0.3", port = 1080), upstream, 0L).getOrThrow().port)
        assertEquals(1, registry.size)
        assertNull(registry.snapshot(ProxyChain.fingerprint(target, upstream)))
    }

    // ---- egress cache keys ----

    @Test
    fun egressDirectKeyAndProxyKeyHideCredentials() {
        assertEquals(EgressCacheKeys.DIRECT_KEY, EgressCacheKeys.proxyKey(null))
        val first = EgressCacheKeys.proxyKey(proxy(host = "10.0.0.1", port = 8080, username = "user", password = "secret"))
        assertTrue(first.startsWith("http://10.0.0.1:8080|a"))
        assertTrue(first.endsWith("|ntrue"))
        assertFalse(first.contains("secret"))
        assertFalse(first.contains("user"))
        assertEquals(first, EgressCacheKeys.proxyKey(proxy(host = "10.0.0.1", port = 8080, username = "user", password = "secret")))
        assertNotEquals(first, EgressCacheKeys.proxyKey(proxy(host = "10.0.0.1", port = 8080, username = "user", password = "secret2")))
        assertTrue(EgressCacheKeys.proxyKey(proxy().copy(port = null)).contains(":?|"))
    }

    @Test
    fun egressCacheKeyIncludesTimeoutSystemAndAddresses() {
        val budget = EgressCacheKeys.TimeoutBudget(connectMs = 5000, readTimeoutBackstopMs = 30000)
        val addresses = listOf(
            EgressCacheKeys.SocketAddress("127.0.0.1", 8080),
            EgressCacheKeys.SocketAddress("::1", 443),
        )
        val direct = EgressCacheKeys.cacheKey(
            proxy = null,
            budget = budget,
            systemProxy = true,
            systemFingerprint = "sysfp",
            websocket = false,
            host = "example.com",
            addresses = addresses,
        )
        assertEquals(
            "__direct__|c5000|r30000|system=true:sysfp|ws=false|dns=example.com:[127.0.0.1:8080, [::1]:443]",
            direct,
        )

        val proxied = EgressCacheKeys.cacheKey(
            proxy = proxy(host = "10.0.0.1", port = 8080),
            budget = budget,
            systemProxy = true,
            systemFingerprint = "sysfp",
            websocket = true,
            host = "api.example.com",
            addresses = emptyList(),
        )
        assertTrue(proxied.contains("|system=true:|ws=true|dns=api.example.com:[]"))
        assertFalse(proxied.contains("sysfp"))

        assertEquals("[]", EgressCacheKeys.addressesText(emptyList()))
        assertEquals("[127.0.0.1:80]", EgressCacheKeys.addressesText(listOf(EgressCacheKeys.SocketAddress("127.0.0.1", 80))))
    }

    @Test
    fun egressMaxEntriesClampsToBudgetBounds() {
        assertEquals(32, EgressCacheKeys.maxEntries(0L))
        assertEquals(32, EgressCacheKeys.maxEntries(8L * 1024L * 1024L))
        assertEquals(400, EgressCacheKeys.maxEntries(100L * 1024L * 1024L))
        assertEquals(4096, EgressCacheKeys.maxEntries(2_000_000_000L))
    }

    // ---- resolved_cache.rs ----

    @Test
    fun cacheReusesRenewsAndEvictsLeastRecentlyUsed() {
        var now = 1000L
        var created = 0
        val cache = EgressClientCache<String>(2) { now }

        assertEquals("A", cache.get("a") { created += 1; "A" })
        assertEquals(1, created)
        assertEquals(1000L, cache.usedAt("a"))
        assertEquals("A", cache.get("a") { created += 1; "A2" })
        assertEquals(1, created)

        now = 2000L
        assertEquals("B", cache.get("b") { created += 1; "B" })
        now = 3000L
        assertEquals("A", cache.get("a") { created += 1; "A3" })
        assertEquals(3000L, cache.usedAt("a"))

        now = 4000L
        assertEquals("C", cache.get("c") { created += 1; "C" })
        assertEquals(2, cache.size)
        assertTrue(cache.contains("a"))
        assertFalse(cache.contains("b"))
        assertTrue(cache.contains("c"))
        assertEquals(3, created)

        assertThrows(IllegalArgumentException::class.java) { EgressClientCache<String>(0) }
    }

    @Test
    fun cacheDropsEntriesIdleForFiveMinutes() {
        var now = 0L
        val cache = EgressClientCache<String>(4) { now }
        cache.get("a") { "A" }
        now = 299_999L
        assertTrue(cache.contains("a"))
        now = 300_001L
        cache.get("b") { "B" }
        assertFalse(cache.contains("a"))
        assertTrue(cache.contains("b"))
        assertEquals(1, cache.size)
    }
}
