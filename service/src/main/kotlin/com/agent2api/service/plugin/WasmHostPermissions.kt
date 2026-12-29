package com.agent2api.service.plugin

import dev.agent2api.provider.wasm.WireError
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 宿主方法 → 所需能力的纯权限矩阵（对齐上游 3.7.6 `wasm/`）。
 *
 * 上游并没有一张集中的表：`permission(name)` 只是 `services.rs:11-16` 的检查函数，
 * 真正的门禁散落在 `invoke_inner` 各分支（`services.rs:100,105,119,145,155,164,176,184,186,
 * 194,245,274,289,295,302,336,361-362,379,391,400,542,563`）以及被委托模块的入口
 * （`protocol.rs:121`、`managed.rs:125` 等）。本文件把这些调用汇总为可测试的数据表。
 *
 * 语义严格照搬上游：
 * - 先查权限、后校验参数；缺少任一声明能力即 `WireError("插件未获此能力授权", code = "forbidden")`
 *   （无 status，见 `services.rs:13`）。
 * - 未列出的方法不是 `forbidden`，而是上游 `_ =>` 分支的 `NO_METHOD`（`"no_method"`，
 *   `services.rs:578`、`protocol/src/frame.rs:173`）；本表以
 *   [WasmHostPermissionVerdict.UNKNOWN_METHOD] 表达，接线时保留宿主现有的 unsupported 分支。
 * - 有些方法是 `permission()` 之前的调用来源/上下文门禁（`claim.doubao.tasks`），
 *   或只做资源归属校验（`http.read/close`、`ws.read/send/close`）与释放（`lock.release`）；
 *   上游对它们没有能力要求，表里如实标为“不要求能力”，不要为它们补造门禁。
 *
 * 本文件不 import Android/OkHttp/宿主存储，不改变任何现有行为；接线由后续切片完成：
 * 在 `WasmPluginSession.dispatch` 的 `when (method)` 之前调用一次
 * `val permission = WasmHostPermissions.permissionFor(method, capabilities, p)`：
 * `FORBIDDEN -> throw PluginCallException(WasmHostPermissions.forbiddenError())`；
 * `UNKNOWN_METHOD ->` 交给现有 `else` 分支；`ALLOWED ->` 正常分发。
 * 不要删除 `resource.cookie-file.take` 的既有特判（`WasmPluginHost.kt:246-258`），
 * 顶部门禁会先以 `forbidden` 拦截未声明的情况，与上游一致。
 */
enum class WasmHostMethodSource {
    /** 上游 v3.7.6 `plugin_host/wasm/services.rs` 的 `invoke_inner` 方法。 */
    UPSTREAM,

    /** 仅安卓宿主现有的兼容/扩展方法，上游 v3.7.6 与 v3.6.11 都没有对应分派。 */
    ANDROID_ONLY,
}

/** 依赖参数的条件能力（上游在解析参数时才会触发的 `permission()` 调用）。 */
enum class WasmHostParamCondition {
    /**
     * 上游 `http.rs:121-129`：仅当 `timeout_ms` 出现且是无符号整数时才要求 `http.timeout.v1`；
     * 缺失、`null`、字符串、负数都走 `bad_params`，不会报 `forbidden`。
     */
    HTTP_TIMEOUT_MS {
        override fun matches(params: JsonObject): Boolean {
            val value = params["timeout_ms"] as? JsonPrimitive ?: return false
            if (value.isString) return false
            val millis = value.content.toLongOrNull() ?: return false
            return millis >= 0L
        }
    },

    /**
     * 上游 `http.rs:169-182`：`body_resource` 为非 null 值或出现 `multipart`（非 null）时
     * 要求 `resources.v1`。
     */
    HTTP_BODY_RESOURCE_OR_MULTIPART {
        override fun matches(params: JsonObject): Boolean {
            val resource = params["body_resource"]
            val multipart = params["multipart"]
            return (resource != null && resource != JsonNull) || (multipart != null && multipart != JsonNull)
        }
    },
    ;

    abstract fun matches(params: JsonObject): Boolean
}

/** 某方法上「满足条件才需要」的一项能力。 */
data class WasmHostConditionalCapability(
    val capability: String,
    val condition: WasmHostParamCondition,
)

/** 单个宿主方法的权限规则；`requiredCapabilities` 为空且无附加条件时即“总是允许”。 */
data class WasmHostMethodRule(
    val method: String,
    val requiredCapabilities: Set<String>,
    val conditionalCapabilities: List<WasmHostConditionalCapability> = emptyList(),
    val source: WasmHostMethodSource = WasmHostMethodSource.UPSTREAM,
    val note: String = "",
) {
    val isAlwaysAllowed: Boolean
        get() = requiredCapabilities.isEmpty() && conditionalCapabilities.isEmpty()
}

enum class WasmHostPermissionVerdict {
    /** 已声明全部所需能力（或该方法本就不需要能力）。 */
    ALLOWED,

    /** 已知方法但缺少至少一项能力；宿主应返回 `forbidden`。 */
    FORBIDDEN,

    /** 不在表中的方法；上游返回 `no_method`，不得报 `forbidden`。 */
    UNKNOWN_METHOD,
}

/**
 * 一次权限判定的结果。
 *
 * [requiredCapabilities] 是本次判定实际生效的能力（必选 + 被参数触发的条件能力），
 * [missingCapabilities] 是其中尚未声明的部分，顺序与声明顺序一致。
 */
data class WasmHostPermission(
    val verdict: WasmHostPermissionVerdict,
    val method: String,
    val requiredCapabilities: Set<String> = emptySet(),
    val missingCapabilities: Set<String> = emptySet(),
) {
    val allowed: Boolean get() = verdict == WasmHostPermissionVerdict.ALLOWED
    val forbidden: Boolean get() = verdict == WasmHostPermissionVerdict.FORBIDDEN
    val unknownMethod: Boolean get() = verdict == WasmHostPermissionVerdict.UNKNOWN_METHOD
}

object WasmHostPermissions {
    /** 上游 `services.rs:13` 的错误文案与代码（无 status / upstreamCode）。 */
    const val FORBIDDEN_MESSAGE: String = "插件未获此能力授权"
    const val FORBIDDEN_CODE: String = "forbidden"

    /** 上游 `services.rs:578` 对未支持方法的错误文案与 `NO_METHOD` 代码（`protocol/src/frame.rs:173`）。 */
    const val UNKNOWN_METHOD_MESSAGE: String = "插件请求了未支持的主程序能力"
    const val UNKNOWN_METHOD_CODE: String = "no_method"

    private val HTTP_TIMEOUT = listOf(
        WasmHostConditionalCapability("http.timeout.v1", WasmHostParamCondition.HTTP_TIMEOUT_MS),
    )
    private val HTTP_BODY = listOf(
        WasmHostConditionalCapability("resources.v1", WasmHostParamCondition.HTTP_BODY_RESOURCE_OR_MULTIPART),
    )
    private val HTTP_TIMEOUT_AND_BODY = HTTP_TIMEOUT + HTTP_BODY

    private val RULES: Map<String, WasmHostMethodRule> = run {
        val rules = ruleList()
        val map = LinkedHashMap<String, WasmHostMethodRule>(rules.size)
        for (rule in rules) {
            require(rule.method.isNotBlank()) { "宿主方法名不能为空" }
            require(rule.requiredCapabilities.none { it.isBlank() }) { "能力名不能为空：${rule.method}" }
            require(rule.conditionalCapabilities.none { it.capability.isBlank() }) { "条件能力名不能为空：${rule.method}" }
            require(rule.conditionalCapabilities.none { it.capability in rule.requiredCapabilities }) {
                "条件能力不应与必选能力重复：${rule.method}"
            }
            require(map.put(rule.method, rule) == null) { "重复的宿主方法：${rule.method}" }
        }
        map
    }

    /** 表中全部方法数（上游 + 安卓独有）。 */
    val methodCount: Int get() = RULES.size

    /** 全部方法名（保持表内顺序）。 */
    fun allMethods(): Set<String> = RULES.keys

    /** 方法规则；未知方法返回 `null`。 */
    fun ruleFor(method: String): WasmHostMethodRule? = RULES[method]

    fun isKnownMethod(method: String): Boolean = method in RULES

    /** 方法只靠必选能力即可放行（不含参数触发的条件能力）。未知方法返回 `false`。 */
    fun isAlwaysAllowed(method: String): Boolean = RULES[method]?.isAlwaysAllowed == true

    /**
     * 方法的必选能力（不含条件能力）。未知方法与总是允许的方法都返回空集合；
     * 需要区分两者时用 [ruleFor] 或 [permissionFor]。
     */
    fun requiredCapabilities(method: String): Set<String> = RULES[method]?.requiredCapabilities ?: emptySet()

    /**
     * 给定参数下实际需要的能力：必选 + 被 [WasmHostParamCondition] 触发的条件能力。
     * 未知方法返回空集合（未知方法不因能力被拒绝，而是 `no_method`）。
     */
    fun effectiveCapabilities(method: String, params: JsonObject = JsonObject(emptyMap())): Set<String> {
        val rule = RULES[method] ?: return emptySet()
        return effectiveCapabilities(rule, params)
    }

    /**
     * 判定 [method] 是否允许在已声明 [capabilities] 的插件中调用。
     *
     * @param capabilities 插件清单 `requires` 声明的能力集合（`WasmPluginSession.capabilities`）。
     * @param params 本次调用参数；仅用于判断 `http.open` / `http.open_account` 的
     *   `timeout_ms` 与 `body_resource` / `multipart` 是否触发条件能力。不传按空对象处理。
     */
    fun permissionFor(
        method: String,
        capabilities: Set<String> = emptySet(),
        params: JsonObject = JsonObject(emptyMap()),
    ): WasmHostPermission {
        val rule = RULES[method]
            ?: return WasmHostPermission(WasmHostPermissionVerdict.UNKNOWN_METHOD, method)
        val required = effectiveCapabilities(rule, params)
        val missing = LinkedHashSet<String>()
        for (capability in required) {
            if (capability !in capabilities) missing += capability
        }
        val verdict = if (missing.isEmpty()) WasmHostPermissionVerdict.ALLOWED else WasmHostPermissionVerdict.FORBIDDEN
        return WasmHostPermission(verdict, method, required, missing)
    }

    /** 缺少能力时的错误体，形状与上游 `services.rs:13` 完全一致（无 status）。 */
    fun forbiddenError(): WireError = WireError(FORBIDDEN_MESSAGE, code = FORBIDDEN_CODE)

    /** 未支持方法的错误体，形状与上游 `services.rs:578` 一致；供接线时替换现有 `unsupported` 使用。 */
    fun unknownMethodError(): WireError = WireError(UNKNOWN_METHOD_MESSAGE, code = UNKNOWN_METHOD_CODE)

    private fun effectiveCapabilities(rule: WasmHostMethodRule, params: JsonObject): Set<String> {
        if (rule.conditionalCapabilities.isEmpty()) return rule.requiredCapabilities
        val result = LinkedHashSet<String>(rule.requiredCapabilities.size + rule.conditionalCapabilities.size)
        result += rule.requiredCapabilities
        for (conditional in rule.conditionalCapabilities) {
            if (conditional.condition.matches(params)) result += conditional.capability
        }
        return result
    }

    private fun upstream(
        method: String,
        vararg required: String,
        conditional: List<WasmHostConditionalCapability> = emptyList(),
        note: String = "",
    ): WasmHostMethodRule = WasmHostMethodRule(
        method = method,
        requiredCapabilities = setOf(*required),
        conditionalCapabilities = conditional,
        source = WasmHostMethodSource.UPSTREAM,
        note = note,
    )

    private fun always(method: String, note: String): WasmHostMethodRule = WasmHostMethodRule(
        method = method,
        requiredCapabilities = emptySet(),
        conditionalCapabilities = emptyList(),
        source = WasmHostMethodSource.UPSTREAM,
        note = note,
    )

    private fun androidOnly(method: String, vararg required: String, note: String): WasmHostMethodRule =
        WasmHostMethodRule(
            method = method,
            requiredCapabilities = setOf(*required),
            conditionalCapabilities = emptyList(),
            source = WasmHostMethodSource.ANDROID_ONLY,
            note = note,
        )

    /**
     * 全量规则表。上游行号均指
     * `desktop-tauri/src-tauri/server/src/server/core/plugin_host/wasm/` 下 v3.7.6 文件。
     */
    private fun ruleList(): List<WasmHostMethodRule> = listOf(
        // ---- 桌面/凭据/本机辅助 ----
        upstream("desktop.launch.context", "desktop.launch.v1", note = "services.rs:100"),
        upstream("desktop.launch.read", "desktop.launch.v1", note = "services.rs:105"),
        upstream("desktop.credentials.read", "desktop.credentials.v1", note = "desktop_credentials.rs:321"),
        upstream(
            "credential.kiro.external.refresh",
            "credential.kiro-external-refresh.v1",
            note = "external_refresh.rs:66",
        ),
        upstream("native.call", "native.helpers.v1", note = "native.rs:175"),
        upstream("login.desktop.credentials.take", "login.desktop.chatglm.v1", note = "services.rs:145"),
        upstream(
            "resource.cookie-file.take",
            "resources.cookie-file.v1",
            note = "services.rs:119；安卓既有特判见 WasmPluginHost.kt:246-258，接线后拒绝应为 forbidden",
        ),

        // ---- 密码学 / PoW ----
        upstream("crypto.pow.solve", "crypto.pow.v1", note = "pow.rs:15（CAPABILITY）、pow.rs:241"),
        upstream("crypto.deepseek.pow.solve", "crypto.deepseek-pow.v1", note = "deepseek_pow.rs:112"),
        upstream("crypto.monkeycode.cap.solve", "crypto.monkeycode-cap.v1", note = "monkeycode_cap.rs:21"),

        // ---- 豆包 ----
        upstream(
            "doubao.image.upload",
            "http.doubao-turn.v1",
            "resources.v1",
            note = "doubao_upload.rs:14-15",
        ),
        upstream("doubao.turn.receipt", "http.doubao-turn.v1", note = "doubao_turn.rs:95"),
        upstream("doubao.turn.finish", "http.doubao-turn.v1", note = "doubao_turn.rs:95"),
        always(
            "claim.doubao.tasks",
            "services.rs:86-94：没有 permission() 门禁；仅当本次调用绑定了豆包领奖来源时可达，否则 forbidden",
        ),

        // ---- CodeArts ----
        upstream("codearts.session.open", "http.codearts-session.v1", note = "codearts_session.rs:136"),
        upstream("codearts.session.close", "http.codearts-session.v1", note = "codearts_session.rs:136"),
        upstream("codearts.login.start", "login.codearts.v1", note = "codearts_login.rs:26"),
        upstream("codearts.login.poll", "login.codearts.v1", note = "codearts_login.rs:26"),
        upstream("codearts.login.callback", "login.codearts.v1", note = "codearts_login.rs:26"),
        upstream("codearts.login.cancel", "login.codearts.v1", note = "codearts_login.rs:26"),

        // ---- CatPaw 轮次 ----
        upstream(
            "catpaw.turn.prepare",
            "http.catpaw-turn.v1",
            "http.v1",
            "http.timeout.v1",
            "accounts.cas.v1",
            "chat.stream.v1",
            note = "catpaw_turn/service.rs:11-12（CAPABILITY）、:115-118；五个方法共用同一上下文检查",
        ),
        upstream(
            "catpaw.turn.start",
            "http.catpaw-turn.v1",
            "http.v1",
            "http.timeout.v1",
            "accounts.cas.v1",
            "chat.stream.v1",
            note = "catpaw_turn/service.rs:115-118",
        ),
        upstream(
            "catpaw.turn.read",
            "http.catpaw-turn.v1",
            "http.v1",
            "http.timeout.v1",
            "accounts.cas.v1",
            "chat.stream.v1",
            note = "catpaw_turn/service.rs:115-118",
        ),
        upstream(
            "catpaw.turn.settle",
            "http.catpaw-turn.v1",
            "http.v1",
            "http.timeout.v1",
            "accounts.cas.v1",
            "chat.stream.v1",
            note = "catpaw_turn/service.rs:115-118",
        ),
        upstream(
            "catpaw.turn.close",
            "http.catpaw-turn.v1",
            "http.v1",
            "http.timeout.v1",
            "accounts.cas.v1",
            "chat.stream.v1",
            note = "catpaw_turn/service.rs:115-118",
        ),

        // ---- 受控任务（MonkeyCode） ----
        upstream("managed_task.create", "http.managed-task.v1", note = "managed_task/service.rs:22（CAPABILITY）、:217"),
        upstream("managed_task.observe", "http.managed-task.v1", note = "managed_task/service.rs:217"),
        upstream("managed_task.read", "http.managed-task.v1", note = "managed_task/service.rs:217"),
        upstream("managed_task.status", "http.managed-task.v1", note = "managed_task/service.rs:217"),
        upstream("managed_task.close", "http.managed-task.v1", note = "managed_task/service.rs:217"),

        // ---- Antigravity ACP ----
        upstream("agy.acp.status", "antigravity.acp.v1", note = "antigravity_acp/mod.rs:37（CAPABILITY）、:85"),
        upstream("agy.acp.install", "antigravity.acp.v1", note = "antigravity_acp/mod.rs:85"),
        upstream("agy.acp.models", "antigravity.acp.v1", note = "antigravity_acp/mod.rs:85"),
        upstream("agy.acp.usage", "antigravity.acp.v1", note = "antigravity_acp/mod.rs:85"),
        upstream("agy.acp.refresh", "antigravity.acp.v1", note = "antigravity_acp/mod.rs:85"),
        upstream("agy.acp.verify_import", "antigravity.acp.v1", note = "antigravity_acp/mod.rs:85"),
        upstream("agy.acp.login.start", "antigravity.acp.v1", note = "antigravity_acp/mod.rs:85"),
        upstream("agy.acp.login.callback", "antigravity.acp.v1", note = "antigravity_acp/mod.rs:85"),
        upstream("agy.acp.login.cancel", "antigravity.acp.v1", note = "antigravity_acp/mod.rs:85"),
        upstream("agy.acp.chat", "antigravity.acp.v1", note = "antigravity_acp/mod.rs:85"),

        // ---- 托管登录 ----
        upstream("login.context", "login.managed.v1", note = "managed.rs:125、:128-129"),
        upstream("login.input.take", "login.managed.v1", note = "managed.rs:125、:128-129"),
        upstream("login.step.publish", "login.managed.v1", note = "managed.rs:125、:138"),
        upstream("login.loopback.open", "login.managed.v1", "login.loopback.v1", note = "managed.rs:125、:162-164"),
        upstream("login.loopback.close", "login.managed.v1", "login.loopback.v1", note = "managed.rs:125、:190-192"),
        upstream(
            "login.loopback.kiro.advance",
            "login.managed.v1",
            "login.loopback.v1",
            note = "managed.rs:125、:166-168",
        ),
        upstream("login.kiro.exchange", "login.managed.v1", "login.loopback.v1", note = "managed.rs:125、:144-146"),
        upstream(
            "login.trae.context.prepare",
            "login.managed.v1",
            "login.loopback.v1",
            note = "managed.rs:125、:139-141",
        ),
        upstream("login.trae.exchange", "login.managed.v1", "login.loopback.v1", note = "managed.rs:125、:152-154"),
        upstream(
            "login.autoclaw.authorization",
            "login.managed.v1",
            "login.loopback.v1",
            note = "managed.rs:125、:158-160",
        ),

        // ---- 运行环境 / 时钟 / 随机 ----
        upstream("request.context", "request.context.v1", note = "services.rs:155"),
        upstream("runtime.platform", "runtime.platform.v1", note = "services.rs:164"),
        upstream("runtime.architecture", "runtime.architecture.v1", note = "services.rs:176"),
        upstream("runtime.client_fingerprint", "runtime.client-fingerprint.v1", note = "services.rs:176-177"),
        upstream("clock.now", "clock.v1", note = "services.rs:184"),
        upstream("clock.sleep", "clock.v1", note = "services.rs:391"),
        upstream("random.bytes", "random.v1", note = "services.rs:186"),

        // ---- 账号 / 台账 / 设置 / 目录 / 锁 / 临时会话 ----
        upstream("account.get", "accounts.cas.v1", note = "services.rs:194；验证通道下同一能力见 verification.rs:265"),
        upstream("account.update", "accounts.cas.v1", note = "services.rs:245"),
        upstream("ledger.get", "accounts.cas.v1", note = "services.rs:274"),
        upstream("ledger.put", "accounts.cas.v1", note = "services.rs:274"),
        upstream("settings.get", "settings.v1", note = "services.rs:289"),
        upstream("catalog.get", "catalog.v1", note = "services.rs:295；catalog.accounts.v1 只是可选分支，不是准入条件"),
        upstream("lock.acquire", "locks.v1", note = "services.rs:302"),
        always("lock.release", "services.rs:334：无 permission()，只移除本调用持有的锁"),
        upstream("session.get", "sessions.v1", note = "services.rs:336"),
        upstream("session.put", "sessions.v1", note = "services.rs:336"),
        upstream("session.remove", "sessions.v1", note = "services.rs:336"),

        // ---- 状态 / 验证租约 / 协议转换 / 资源 ----
        upstream("state.get", "state.v1", note = "state.rs:113"),
        upstream("state.compare_exchange", "state.v1", note = "state.rs:113"),
        upstream(
            "verification.lease.open",
            "verification.claim.v1",
            note = "verification/lease.rs:248（CLAIM_CAPABILITY = verification.claim.v1，verification.rs:22）；不要求 verification.account.v1",
        ),
        upstream(
            "verification.lease.check",
            "verification.claim.v1",
            note = "verification/lease.rs:248；同上",
        ),
        upstream(
            "verification.lease.close",
            "verification.claim.v1",
            note = "verification/lease.rs:248；同上",
        ),
        upstream("protocol.request", "protocol.convert.v1", note = "protocol.rs:121"),
        upstream("protocol.open", "protocol.convert.v1", note = "protocol.rs:121"),
        upstream("protocol.push", "protocol.convert.v1", note = "protocol.rs:121"),
        upstream("protocol.close", "protocol.convert.v1", note = "protocol.rs:121"),
        upstream(
            "resource.fetch_public",
            "resources.fetch-public.v1",
            "resources.v1",
            note = "services.rs:361-362：两项都要",
        ),
        upstream("resource.create", "resources.v1", note = "services.rs:379"),
        upstream("resource.append", "resources.v1", note = "services.rs:379"),
        upstream("resource.seal", "resources.v1", note = "services.rs:379"),
        upstream("resource.read", "resources.v1", note = "services.rs:379"),
        upstream("resource.remove", "resources.v1", note = "services.rs:379"),

        // ---- HTTP / WebSocket / 流 ----
        upstream(
            "http.open",
            "http.v1",
            conditional = HTTP_TIMEOUT_AND_BODY,
            note = "services.rs:400；timeout_ms → http.timeout.v1（http.rs:121-129）；body_resource/multipart → resources.v1（http.rs:169-182）",
        ),
        upstream("ws.open", "websocket.v1", note = "services.rs:400"),
        upstream(
            "http.open_account",
            "http.account-origin.v1",
            "http.v1",
            "accounts.cas.v1",
            conditional = HTTP_TIMEOUT,
            note = "account_origin/network.rs:70-72（CAPABILITY = http.account-origin.v1，account_origin.rs:17）；timeout_ms → http.timeout.v1（services.rs:56-57、http.rs:121-129）",
        ),
        always("http.read", "services.rs:511-512：无 permission()，仅 resource(&params, \"http\") 归属校验"),
        always("http.close", "services.rs:528-529：无 permission()，仅归属校验"),
        always("ws.read", "services.rs:533-534：无 permission()，仅 resource(&params, \"ws\") 归属校验"),
        always("ws.send", "services.rs:533-534：无 permission()，仅归属校验"),
        always("ws.close", "services.rs:533-534：无 permission()，仅归属校验"),
        upstream("stream.head", "chat.stream.v1", note = "services.rs:542"),
        upstream("stream.chunk", "chat.stream.v1", note = "services.rs:563"),

        // ---- 仅安卓宿主：兼容 / 扩展方法（上游无分派；策略见报告，不是上游 parity） ----
        androidOnly("log", note = "WasmPluginHost.kt:99-104；上游无此宿主方法，不涉及状态，总是允许"),
        androidOnly("notify", note = "WasmPluginHost.kt:105；上游无此宿主方法，空操作，总是允许"),
        androidOnly(
            "store.get",
            "accounts.cas.v1",
            note = "WasmPluginHost.kt:107-108；安卓遗留按账号存取（上游 3.7.6/3.6.11 均无 store.*）；按账号域映射 accounts.cas.v1",
        ),
        androidOnly("store.list", "accounts.cas.v1", note = "WasmPluginHost.kt:108；安卓遗留，同上"),
        androidOnly("store.update", "accounts.cas.v1", note = "WasmPluginHost.kt:109-112；安卓遗留，同上"),
        androidOnly("store.mark_limited", "accounts.cas.v1", note = "WasmPluginHost.kt:113；安卓遗留（空操作），同上"),
        androidOnly("store.ledger_get", "accounts.cas.v1", note = "WasmPluginHost.kt:114；安卓遗留，同上"),
        androidOnly("store.ledger_put", "accounts.cas.v1", note = "WasmPluginHost.kt:115-118；安卓遗留，同上"),
        androidOnly("settings.set", "settings.v1", note = "WasmPluginHost.kt:137-140；上游只有 settings.get；本地扩展沿用 settings.v1"),
        androidOnly("catalog.set", "catalog.v1", note = "WasmPluginHost.kt:143-146；上游只有 catalog.get；本地扩展沿用 catalog.v1"),
    )
}
