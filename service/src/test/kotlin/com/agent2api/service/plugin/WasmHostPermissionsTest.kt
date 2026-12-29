package com.agent2api.service.plugin

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [WasmHostPermissions] 的表驱动测试：矩阵、总是允许、未知方法策略、能力集合变体与
 * `http.open` / `http.open_account` 的条件能力。不依赖 Android 框架与宿主状态。
 */
class WasmHostPermissionsTest {
    // ---- 期望矩阵：上游 v3.7.6 的必选能力（不含参数触发的条件能力） ----
    private val upstreamMatrix: Map<String, Set<String>> = mapOf(
        "desktop.launch.context" to setOf("desktop.launch.v1"),
        "desktop.launch.read" to setOf("desktop.launch.v1"),
        "desktop.credentials.read" to setOf("desktop.credentials.v1"),
        "credential.kiro.external.refresh" to setOf("credential.kiro-external-refresh.v1"),
        "native.call" to setOf("native.helpers.v1"),
        "login.desktop.credentials.take" to setOf("login.desktop.chatglm.v1"),
        "resource.cookie-file.take" to setOf("resources.cookie-file.v1"),

        "crypto.pow.solve" to setOf("crypto.pow.v1"),
        "crypto.deepseek.pow.solve" to setOf("crypto.deepseek-pow.v1"),
        "crypto.monkeycode.cap.solve" to setOf("crypto.monkeycode-cap.v1"),

        "doubao.image.upload" to setOf("http.doubao-turn.v1", "resources.v1"),
        "doubao.turn.receipt" to setOf("http.doubao-turn.v1"),
        "doubao.turn.finish" to setOf("http.doubao-turn.v1"),
        "claim.doubao.tasks" to emptySet(),

        "codearts.session.open" to setOf("http.codearts-session.v1"),
        "codearts.session.close" to setOf("http.codearts-session.v1"),
        "codearts.login.start" to setOf("login.codearts.v1"),
        "codearts.login.poll" to setOf("login.codearts.v1"),
        "codearts.login.callback" to setOf("login.codearts.v1"),
        "codearts.login.cancel" to setOf("login.codearts.v1"),

        "catpaw.turn.prepare" to catpawCapabilities(),
        "catpaw.turn.start" to catpawCapabilities(),
        "catpaw.turn.read" to catpawCapabilities(),
        "catpaw.turn.settle" to catpawCapabilities(),
        "catpaw.turn.close" to catpawCapabilities(),

        "managed_task.create" to setOf("http.managed-task.v1"),
        "managed_task.observe" to setOf("http.managed-task.v1"),
        "managed_task.read" to setOf("http.managed-task.v1"),
        "managed_task.status" to setOf("http.managed-task.v1"),
        "managed_task.close" to setOf("http.managed-task.v1"),

        "agy.acp.status" to setOf("antigravity.acp.v1"),
        "agy.acp.install" to setOf("antigravity.acp.v1"),
        "agy.acp.models" to setOf("antigravity.acp.v1"),
        "agy.acp.usage" to setOf("antigravity.acp.v1"),
        "agy.acp.refresh" to setOf("antigravity.acp.v1"),
        "agy.acp.verify_import" to setOf("antigravity.acp.v1"),
        "agy.acp.login.start" to setOf("antigravity.acp.v1"),
        "agy.acp.login.callback" to setOf("antigravity.acp.v1"),
        "agy.acp.login.cancel" to setOf("antigravity.acp.v1"),
        "agy.acp.chat" to setOf("antigravity.acp.v1"),

        "login.context" to setOf("login.managed.v1"),
        "login.input.take" to setOf("login.managed.v1"),
        "login.step.publish" to setOf("login.managed.v1"),
        "login.loopback.open" to loopbackCapabilities(),
        "login.loopback.close" to loopbackCapabilities(),
        "login.loopback.kiro.advance" to loopbackCapabilities(),
        "login.kiro.exchange" to loopbackCapabilities(),
        "login.trae.context.prepare" to loopbackCapabilities(),
        "login.trae.exchange" to loopbackCapabilities(),
        "login.autoclaw.authorization" to loopbackCapabilities(),

        "request.context" to setOf("request.context.v1"),
        "runtime.platform" to setOf("runtime.platform.v1"),
        "runtime.architecture" to setOf("runtime.architecture.v1"),
        "runtime.client_fingerprint" to setOf("runtime.client-fingerprint.v1"),
        "clock.now" to setOf("clock.v1"),
        "clock.sleep" to setOf("clock.v1"),
        "random.bytes" to setOf("random.v1"),

        "account.get" to setOf("accounts.cas.v1"),
        "account.update" to setOf("accounts.cas.v1"),
        "ledger.get" to setOf("accounts.cas.v1"),
        "ledger.put" to setOf("accounts.cas.v1"),
        "settings.get" to setOf("settings.v1"),
        "catalog.get" to setOf("catalog.v1"),
        "lock.acquire" to setOf("locks.v1"),
        "lock.release" to emptySet(),
        "session.get" to setOf("sessions.v1"),
        "session.put" to setOf("sessions.v1"),
        "session.remove" to setOf("sessions.v1"),

        "state.get" to setOf("state.v1"),
        "state.compare_exchange" to setOf("state.v1"),
        "verification.lease.open" to setOf("verification.claim.v1"),
        "verification.lease.check" to setOf("verification.claim.v1"),
        "verification.lease.close" to setOf("verification.claim.v1"),
        "protocol.request" to setOf("protocol.convert.v1"),
        "protocol.open" to setOf("protocol.convert.v1"),
        "protocol.push" to setOf("protocol.convert.v1"),
        "protocol.close" to setOf("protocol.convert.v1"),
        "resource.fetch_public" to setOf("resources.fetch-public.v1", "resources.v1"),
        "resource.create" to setOf("resources.v1"),
        "resource.append" to setOf("resources.v1"),
        "resource.seal" to setOf("resources.v1"),
        "resource.read" to setOf("resources.v1"),
        "resource.remove" to setOf("resources.v1"),

        "http.open" to setOf("http.v1"),
        "ws.open" to setOf("websocket.v1"),
        "http.open_account" to setOf("http.account-origin.v1", "http.v1", "accounts.cas.v1"),
        "http.read" to emptySet(),
        "http.close" to emptySet(),
        "ws.read" to emptySet(),
        "ws.send" to emptySet(),
        "ws.close" to emptySet(),
        "stream.head" to setOf("chat.stream.v1"),
        "stream.chunk" to setOf("chat.stream.v1"),
    )

    private val alwaysAllowedUpstreamMethods: Set<String> = setOf(
        "claim.doubao.tasks",
        "lock.release",
        "http.read",
        "http.close",
        "ws.read",
        "ws.send",
        "ws.close",
    )

    private val androidOnlyMatrix: Map<String, Set<String>> = mapOf(
        "log" to emptySet(),
        "notify" to emptySet(),
        "store.get" to setOf("accounts.cas.v1"),
        "store.list" to setOf("accounts.cas.v1"),
        "store.update" to setOf("accounts.cas.v1"),
        "store.mark_limited" to setOf("accounts.cas.v1"),
        "store.ledger_get" to setOf("accounts.cas.v1"),
        "store.ledger_put" to setOf("accounts.cas.v1"),
        "settings.set" to setOf("settings.v1"),
        "catalog.set" to setOf("catalog.v1"),
    )

    /** 安卓 `WasmPluginSession.dispatch` 全部分支（WasmPluginHost.kt:91-373），必须全部在表中。 */
    private val androidDispatchMethods: List<String> = listOf(
        "clock.now", "clock.sleep", "log", "notify",
        "account.get", "store.get", "store.list", "store.update", "store.mark_limited",
        "store.ledger_get", "store.ledger_put", "ledger.get", "ledger.put", "account.update",
        "random.bytes", "settings.get", "settings.set", "catalog.get", "catalog.set",
        "lock.acquire", "lock.release", "session.get", "session.put", "session.remove",
        "state.get", "state.compare_exchange", "request.context",
        "runtime.platform", "runtime.architecture", "runtime.client_fingerprint",
        "resource.create", "resource.append", "resource.seal", "resource.read", "resource.remove",
        "resource.fetch_public", "resource.cookie-file.take",
        "stream.head", "stream.chunk",
        "http.open", "http.open_account", "http.read", "http.close",
        "native.call", "desktop.credentials.read", "desktop.launch.context", "desktop.launch.read",
        "login.context", "login.input.take", "login.loopback.open", "login.loopback.close",
        "login.loopback.kiro.advance", "login.kiro.exchange", "login.step.publish",
        "credential.kiro.external.refresh",
        "codearts.login.start", "codearts.login.poll", "codearts.login.callback", "codearts.login.cancel",
        "codearts.session.open", "codearts.session.close",
        "protocol.request", "protocol.open", "protocol.push", "protocol.close",
        "verification.lease.open", "verification.lease.check", "verification.lease.close",
        "crypto.monkeycode.cap.solve",
    )

    @Test
    fun coversEveryUpstreamMethodExactly() {
        val upstreamMethods = WasmHostPermissions.allMethods()
            .filter { method -> WasmHostPermissions.ruleFor(method)?.source == WasmHostMethodSource.UPSTREAM }
            .toSet()
        assertEquals("上游方法数", 93, upstreamMethods.size)
        assertEquals("上游方法集合", upstreamMatrix.keys, upstreamMethods)
        assertEquals("规则总数（93 上游 + 10 安卓独有）", 103, WasmHostPermissions.methodCount)
    }

    @Test
    fun mandatoryCapabilitiesMatchUpstreamMatrix() {
        for ((method, expected) in upstreamMatrix) {
            assertTrue("方法未入表：$method", WasmHostPermissions.isKnownMethod(method))
            assertEquals("requiredCapabilities($method)", expected, WasmHostPermissions.requiredCapabilities(method))
            // 无参数时生效能力就是必选能力；仅 http.open / http.open_account 可能有条件能力。
            if (method != "http.open" && method != "http.open_account") {
                assertEquals("effectiveCapabilities($method)", expected, WasmHostPermissions.effectiveCapabilities(method))
            }
        }
    }

    @Test
    fun alwaysAllowedMethodsNeedNoCapabilities() {
        for (method in alwaysAllowedUpstreamMethods) {
            assertTrue("总是允许：$method", WasmHostPermissions.isAlwaysAllowed(method))
            assertEquals("无必选能力：$method", emptySet<String>(), WasmHostPermissions.requiredCapabilities(method))
            val permission = WasmHostPermissions.permissionFor(method)
            assertTrue("无能力声明也应允许：$method", permission.allowed)
            assertEquals(WasmHostPermissionVerdict.ALLOWED, permission.verdict)
            assertTrue("missing 为空：$method", permission.missingCapabilities.isEmpty())
        }
        // 上游没有 permission() 的方法不应被误标为需要能力。
        assertEquals(7, alwaysAllowedUpstreamMethods.size)
    }

    @Test
    fun androidOnlyMethodsAreClassifiedAndGated() {
        for ((method, expected) in androidOnlyMatrix) {
            val rule = WasmHostPermissions.ruleFor(method)
            assertTrue("安卓独有方法未入表：$method", rule != null)
            assertEquals("来源($method)", WasmHostMethodSource.ANDROID_ONLY, rule!!.source)
            assertEquals("必选能力($method)", expected, rule.requiredCapabilities)
        }
        // 上游方法不得混入安卓独有集合。
        assertTrue(androidOnlyMatrix.keys.none { it in upstreamMatrix })
        assertTrue(WasmHostPermissions.permissionFor("log").allowed)
        assertTrue(WasmHostPermissions.permissionFor("notify").allowed)
        assertTrue(WasmHostPermissions.permissionFor("store.get").forbidden)
        assertTrue(WasmHostPermissions.permissionFor("settings.set").forbidden)
    }

    @Test
    fun representativeAllowedCalls() {
        val allowed: List<Pair<String, Set<String>>> = listOf(
            "http.open" to setOf("http.v1"),
            "http.open_account" to setOf("http.account-origin.v1", "http.v1", "accounts.cas.v1"),
            "account.get" to setOf("accounts.cas.v1"),
            "account.update" to setOf("accounts.cas.v1"),
            "verification.lease.open" to setOf("verification.claim.v1"),
            "verification.lease.check" to setOf("verification.claim.v1"),
            "verification.lease.close" to setOf("verification.claim.v1"),
            "crypto.pow.solve" to setOf("crypto.pow.v1"),
            "crypto.deepseek.pow.solve" to setOf("crypto.deepseek-pow.v1"),
            "resource.fetch_public" to setOf("resources.fetch-public.v1", "resources.v1"),
            "catpaw.turn.close" to catpawCapabilities(),
            "login.loopback.open" to loopbackCapabilities(),
            "login.kiro.exchange" to loopbackCapabilities(),
            "protocol.push" to setOf("protocol.convert.v1"),
            "managed_task.status" to setOf("http.managed-task.v1"),
            "agy.acp.chat" to setOf("antigravity.acp.v1"),
            "state.compare_exchange" to setOf("state.v1"),
            "settings.get" to setOf("settings.v1"),
            "session.put" to setOf("sessions.v1"),
            "stream.chunk" to setOf("chat.stream.v1"),
        )
        for ((method, capabilities) in allowed) {
            val permission = WasmHostPermissions.permissionFor(method, capabilities)
            assertEquals("应允许：$method", WasmHostPermissionVerdict.ALLOWED, permission.verdict)
            assertTrue("missing 应为空：$method", permission.missingCapabilities.isEmpty())
        }
    }

    @Test
    fun representativeForbiddenCalls() {
        val forbidden: List<Triple<String, Set<String>, Set<String>>> = listOf(
            Triple("http.open", emptySet(), setOf("http.v1")),
            Triple("ws.open", setOf("http.v1"), setOf("websocket.v1")),
            Triple(
                "http.open_account",
                setOf("http.account-origin.v1", "http.v1"),
                setOf("accounts.cas.v1"),
            ),
            Triple("account.get", emptySet(), setOf("accounts.cas.v1")),
            Triple("account.update", setOf("state.v1", "settings.v1"), setOf("accounts.cas.v1")),
            Triple("ledger.put", emptySet(), setOf("accounts.cas.v1")),
            Triple("verification.lease.open", emptySet(), setOf("verification.claim.v1")),
            Triple(
                "verification.lease.check",
                setOf("verification.account.v1"),
                setOf("verification.claim.v1"),
            ),
            Triple("crypto.pow.solve", setOf("crypto.deepseek-pow.v1"), setOf("crypto.pow.v1")),
            Triple("resource.fetch_public", setOf("resources.v1"), setOf("resources.fetch-public.v1")),
            Triple(
                "resource.fetch_public",
                setOf("resources.fetch-public.v1"),
                setOf("resources.v1"),
            ),
            Triple(
                "catpaw.turn.read",
                catpawCapabilities() - "chat.stream.v1",
                setOf("chat.stream.v1"),
            ),
            Triple("login.context", setOf("login.loopback.v1"), setOf("login.managed.v1")),
            Triple(
                "login.loopback.open",
                setOf("login.managed.v1"),
                setOf("login.loopback.v1"),
            ),
            Triple("protocol.request", emptySet(), setOf("protocol.convert.v1")),
            Triple("stream.head", setOf("http.v1"), setOf("chat.stream.v1")),
        )
        for ((method, capabilities, missing) in forbidden) {
            val permission = WasmHostPermissions.permissionFor(method, capabilities)
            assertEquals("应拒绝：$method", WasmHostPermissionVerdict.FORBIDDEN, permission.verdict)
            assertFalse("不应允许：$method", permission.allowed)
            assertEquals("missing($method)", missing, permission.missingCapabilities)
        }
    }

    @Test
    fun noFalseAllowForSecurityCriticalMethods() {
        val cases: List<Pair<String, List<Set<String>>>> = listOf(
            "http.open" to listOf(
                emptySet(),
                setOf("http.timeout.v1", "websocket.v1"),
                setOf("resources.v1", "resources.fetch-public.v1"),
                setOf("accounts.cas.v1", "clock.v1"),
                setOf("verification.claim.v1", "verification.account.v1"),
            ),
            "http.open_account" to listOf(
                emptySet(),
                setOf("http.v1"),
                setOf("accounts.cas.v1"),
                setOf("http.account-origin.v1"),
                setOf("http.v1", "accounts.cas.v1"),
                setOf("http.account-origin.v1", "http.v1"),
                setOf("http.account-origin.v1", "accounts.cas.v1"),
                setOf("http.timeout.v1", "clock.v1"),
            ),
            "account.get" to listOf(
                emptySet(),
                setOf("state.v1", "settings.v1"),
                setOf("sessions.v1", "locks.v1"),
                setOf("verification.claim.v1"),
            ),
            "account.update" to listOf(
                emptySet(),
                setOf("state.v1", "settings.v1"),
                setOf("sessions.v1", "locks.v1"),
                setOf("verification.claim.v1"),
            ),
            "ledger.get" to listOf(emptySet(), setOf("state.v1", "settings.v1"), setOf("sessions.v1")),
            "ledger.put" to listOf(emptySet(), setOf("state.v1", "settings.v1"), setOf("sessions.v1")),
            "verification.lease.open" to listOf(
                emptySet(),
                setOf("verification.account.v1"),
                setOf("accounts.cas.v1", "state.v1"),
                setOf("clock.v1", "sessions.v1"),
            ),
            "verification.lease.check" to listOf(
                emptySet(),
                setOf("verification.account.v1"),
                setOf("accounts.cas.v1", "state.v1"),
                setOf("clock.v1", "sessions.v1"),
            ),
            "verification.lease.close" to listOf(
                emptySet(),
                setOf("verification.account.v1"),
                setOf("accounts.cas.v1", "state.v1"),
                setOf("clock.v1", "sessions.v1"),
            ),
        )
        for ((method, weakCapabilitySets) in cases) {
            for (capabilities in weakCapabilitySets) {
                val permission = WasmHostPermissions.permissionFor(method, capabilities)
                if (permission.allowed) {
                    error("$method 不应在能力集合 $capabilities 下放行")
                }
                assertTrue("$method 在能力集合 $capabilities 下必须是 FORBIDDEN", permission.forbidden)
                assertTrue("$method 在能力集合 $capabilities 下 missing 不能为空", permission.missingCapabilities.isNotEmpty())
            }
        }
    }

    @Test
    fun singleCapabilityMembershipVariants() {
        val singleCapabilityMethods = upstreamMatrix.filterValues { it.size == 1 && it.isNotEmpty() }.keys
        for (method in singleCapabilityMethods) {
            val capability = upstreamMatrix.getValue(method).single()
            val unrelated = listOf("clock.v1", "random.v1", "state.v1", "sessions.v1")
                .filter { it != capability }
                .take(2)
            assertTrue(
                "$method 空能力应拒绝",
                WasmHostPermissions.permissionFor(method).forbidden,
            )
            assertEquals(
                "$method 缺少能力应报告 $capability",
                setOf(capability),
                WasmHostPermissions.permissionFor(method).missingCapabilities,
            )
            assertTrue(
                "$method 声明 $capability 应允许",
                WasmHostPermissions.permissionFor(method, setOf(capability)).allowed,
            )
            assertTrue(
                "$method 声明 $capability + 无关能力应允许",
                WasmHostPermissions.permissionFor(method, setOf(capability) + unrelated).allowed,
            )
            assertTrue(
                "$method 只声明无关能力应拒绝",
                WasmHostPermissions.permissionFor(method, unrelated.toSet()).forbidden,
            )
        }
    }

    @Test
    fun unknownMethodPolicyMatchesUpstream() {
        for (method in listOf("", "no.such.method", "storage.get", "log", "http.open.", "claim.doubao.tasks.v2")) {
            if (method in WasmHostPermissions.allMethods()) continue
            val permission = WasmHostPermissions.permissionFor(method, WasmHostPermissions.allMethods())
            assertEquals("未知方法不得报 forbidden：$method", WasmHostPermissionVerdict.UNKNOWN_METHOD, permission.verdict)
            assertTrue("unknownMethod($method)", permission.unknownMethod)
            assertFalse("未知方法不应 allowed：$method", permission.allowed)
            assertFalse("未知方法不应 forbidden：$method", permission.forbidden)
            assertTrue("未知方法无必选能力：$method", permission.requiredCapabilities.isEmpty())
            assertTrue("未知方法无 missing：$method", permission.missingCapabilities.isEmpty())
        }
        assertEquals("no_method", WasmHostPermissions.unknownMethodError().code)
        assertEquals("插件请求了未支持的主程序能力", WasmHostPermissions.unknownMethodError().message)
    }

    @Test
    fun forbiddenErrorMatchesUpstreamShape() {
        val error = WasmHostPermissions.forbiddenError()
        assertEquals("插件未获此能力授权", error.message)
        assertEquals("forbidden", error.code)
        assertNull("上游 forbidden 不带 status", error.status)
        assertNull("上游 forbidden 不带 upstreamCode", error.upstreamCode)
    }

    @Test
    fun httpTimeoutCapabilityIsConditionalOnUnsignedTimeout() {
        val httpOnly = setOf("http.v1")
        assertTrue("无 timeout_ms 只需 http.v1", WasmHostPermissions.permissionFor("http.open", httpOnly).allowed)
        assertEquals(
            "无 timeout_ms 时生效能力",
            httpOnly,
            WasmHostPermissions.effectiveCapabilities("http.open"),
        )

        val withTimeout = WasmHostPermissions.permissionFor("http.open", httpOnly, params("timeout_ms" to 1000))
        assertTrue("timeout_ms 触发 http.timeout.v1", withTimeout.forbidden)
        assertEquals(setOf("http.timeout.v1"), withTimeout.missingCapabilities)
        assertEquals(
            "生效能力含条件能力",
            setOf("http.v1", "http.timeout.v1"),
            WasmHostPermissions.effectiveCapabilities("http.open", params("timeout_ms" to 1000)),
        )
        assertTrue(
            "声明两项即允许",
            WasmHostPermissions.permissionFor("http.open", setOf("http.v1", "http.timeout.v1"), params("timeout_ms" to 1000))
                .allowed,
        )

        // 上游对非无符号整数的 timeout_ms 先报 bad_params，不会报 forbidden。
        for (badValue in listOf<Any?>(null, "1000", -1, 1.5, true)) {
            val permission = WasmHostPermissions.permissionFor("http.open", httpOnly, params("timeout_ms" to badValue))
            assertTrue("timeout_ms=$badValue 不应触发条件能力", permission.allowed)
        }
    }

    @Test
    fun httpBodyResourceCapabilityIsConditionalOnNonNullPayload() {
        val httpOnly = setOf("http.v1")
        val bodyResource = WasmHostPermissions.permissionFor("http.open", httpOnly, params("body_resource" to "res_1"))
        assertTrue("body_resource 触发 resources.v1", bodyResource.forbidden)
        assertEquals(setOf("resources.v1"), bodyResource.missingCapabilities)

        assertTrue(
            "body_resource=null 不触发",
            WasmHostPermissions.permissionFor("http.open", httpOnly, params("body_resource" to null)).allowed,
        )

        val multipart = WasmHostPermissions.permissionFor("http.open", httpOnly, params("multipart" to "form"))
        assertTrue("multipart 触发 resources.v1", multipart.forbidden)

        assertTrue(
            "声明 http.v1 + resources.v1 即允许",
            WasmHostPermissions.permissionFor("http.open", setOf("http.v1", "resources.v1"), params("body_resource" to "res_1"))
                .allowed,
        )
        assertTrue(
            "同时带 timeout_ms 与 body_resource 需要三项",
            WasmHostPermissions.permissionFor(
                "http.open",
                setOf("http.v1", "resources.v1"),
                params("body_resource" to "res_1", "timeout_ms" to 500),
            ).forbidden,
        )
    }

    @Test
    fun httpOpenAccountTimeoutIsConditional() {
        val base = setOf("http.account-origin.v1", "http.v1", "accounts.cas.v1")
        assertTrue("无 timeout_ms 时允许", WasmHostPermissions.permissionFor("http.open_account", base).allowed)
        val withTimeout = WasmHostPermissions.permissionFor("http.open_account", base, params("timeout_ms" to 1000))
        assertTrue("timeout_ms 触发 http.timeout.v1", withTimeout.forbidden)
        assertEquals(setOf("http.timeout.v1"), withTimeout.missingCapabilities)
        assertTrue(
            "四项齐全时允许",
            WasmHostPermissions.permissionFor(
                "http.open_account",
                setOf("http.account-origin.v1", "http.v1", "accounts.cas.v1", "http.timeout.v1"),
                params("timeout_ms" to 1000),
            ).allowed,
        )
    }

    @Test
    fun everyAndroidDispatchMethodIsRepresented() {
        assertEquals("安卓分派分支数", 69, androidDispatchMethods.size)
        assertTrue(androidDispatchMethods.toSet().size == androidDispatchMethods.size)
        val missing = androidDispatchMethods.filterNot { WasmHostPermissions.isKnownMethod(it) }
        assertTrue("安卓分派方法未入表：$missing", missing.isEmpty())
    }

    private fun catpawCapabilities(): Set<String> =
        setOf("http.catpaw-turn.v1", "http.v1", "http.timeout.v1", "accounts.cas.v1", "chat.stream.v1")

    private fun loopbackCapabilities(): Set<String> = setOf("login.managed.v1", "login.loopback.v1")

    private fun params(vararg pairs: Pair<String, Any?>): JsonObject =
        JsonObject(pairs.associate { (key, value) -> key to jsonValue(value) })

    private fun jsonValue(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is JsonElement -> value
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is String -> JsonPrimitive(value)
        else -> error("不支持的测试 JSON 值：$value")
    }
}
