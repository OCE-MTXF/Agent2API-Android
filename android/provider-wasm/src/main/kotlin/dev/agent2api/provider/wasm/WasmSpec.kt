package dev.agent2api.provider.wasm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 插件 `wasm.json` 里与宿主能力协商相关的部分。
 *
 * 上游宿主在 `init` 时把同一份 `capabilities` 列表回给插件；插件据此判断自己声明的能力是否被支持，
 * 缺能力时会直接拒绝服务（例如 CatPaw 提示「所需主程序能力暂不可用」）。安卓宿主只能声明自己确实实现的能力。
 *
 * 解析规则对齐上游 v3.7.6 `wasm/manifest.rs`：
 * - 顶层未知字段直接拒绝（上游 `deny_unknown_fields`）；
 * - `abi` / `requires` / `origins` 为必填，`requirements` 只接受上游能力名；
 * - 能力依赖、提供商独占能力、能力与可选声明的配对按上游规则校验；
 * - `sanitize_rules` 按上游插件规则上限做结构校验，但安卓宿主没有关键词替换子系统，
 *   规则只会被记录，不会生效（见 [WasmSpec.unsupportedDeclarations]）。
 */
data class WasmSpec(
    val abi: Int,
    val requires: List<String>,
    val origins: List<String>,
    val helpers: List<String>,
    /** `managed_login.authorization_origins`：托管登录允许的授权来源，宿主在 `login.context` 里回给插件。 */
    val managedLoginOrigins: List<String> = emptyList(),
    /** `memory_mib`：上游默认 128 MiB；安卓解释器不按清单调整实例内存，仅用于诊断与兼容校验。 */
    val memoryMib: Int = DEFAULT_MEMORY_MIB,
    /** `concurrency`：上游默认 8；安卓调度器不按插件清单并行执行。 */
    val concurrency: Int = DEFAULT_CONCURRENCY,
    /** `concurrency_hard_limit`：上游可选上限。 */
    val concurrencyHardLimit: Int? = null,
    /** `verified`：发布侧标记，安卓不据此改变执行策略。 */
    val verified: Boolean = false,
    /** 清单里实际出现的可选声明：`account_origin`、`desktop_launch`、`managed_login` 等。 */
    val declarations: Set<String> = emptySet(),
    /** `managed_login.loopback_profiles`：安卓只把它用于旧的 Kiro 回环流程匹配。 */
    val managedLoopbackProfiles: List<String> = emptyList(),
    /** `managed_login.custom_loopback_profiles` 非空；安卓不支持自定义回环端口。 */
    val customLoopbackProfiles: Boolean = false,
    /** `sanitize_rules`：仅解析与校验，安卓宿主不会应用。 */
    val sanitizeRules: List<SanitizeRule> = emptyList(),
) {
    companion object {
        val EMPTY = WasmSpec(abi = 1, requires = emptyList(), origins = emptyList(), helpers = emptyList())

        /**
         * 严格解析 `wasm.json`。`providerId` 是包内首个提供商 id（对应上游 `providers[0].id`）；
         * 传 `null` 时跳过仅能按提供商判断的规则（测试或缺少 `pack.json` 的场景）。
         */
        fun parse(json: JsonObject, providerId: String? = null): WasmSpec {
            json.keys.firstOrNull { it !in MANIFEST_FIELDS }?.let {
                invalid("未知字段 $it")
            }

            val abi = json.requiredInt("abi")
            if (abi != ABI) throw IllegalArgumentException("插件需要 Wasm 接口 $abi，当前支持 $ABI")

            val requires = json.requiredStringList("requires")
            if (requires.size > UPSTREAM_CAPABILITIES.size) {
                throw IllegalArgumentException("Wasm 能力声明过多")
            }
            val origins = json.requiredStringList("origins")
            val helpers = json.optionalStringList("helpers")

            val memoryMib = json.optionalInt("memory_mib") ?: DEFAULT_MEMORY_MIB
            val concurrency = json.optionalInt("concurrency") ?: DEFAULT_CONCURRENCY
            val concurrencyHardLimit = json.optionalInt("concurrency_hard_limit")
            val verified = json.optionalBoolean("verified") ?: false

            val declarations = DECLARATION_FIELDS.filterTo(linkedSetOf()) { field ->
                val value = json[field]
                when (value) {
                    null, JsonNull -> false
                    is JsonObject -> true
                    else -> invalid("字段 $field 必须是对象")
                }
            }

            val managed = json.optionalObject("managed_login")
            val managedLoginOrigins = managed?.optionalStringList("authorization_origins").orEmpty()
            val managedLoopbackProfiles = managed?.optionalStringList("loopback_profiles").orEmpty()
            val customLoopbackProfiles = managed?.let { declaration ->
                val value = declaration["custom_loopback_profiles"]
                when (value) {
                    null, JsonNull -> false
                    is JsonArray -> value.isNotEmpty()
                    else -> invalid("字段 managed_login.custom_loopback_profiles 必须是数组")
                }
            } ?: false

            val sanitizeRules = json.parseSanitizeRules()

            validateCapabilities(requires, providerId)
            validateDeclarations(requires, declarations, managedLoopbackProfiles, customLoopbackProfiles)
            validateResources(memoryMib, concurrency, concurrencyHardLimit, helpers, requires)
            validateOrigins(origins)

            return WasmSpec(
                abi = abi,
                requires = requires,
                origins = origins,
                helpers = helpers,
                managedLoginOrigins = managedLoginOrigins,
                memoryMib = memoryMib,
                concurrency = concurrency,
                concurrencyHardLimit = concurrencyHardLimit,
                verified = verified,
                declarations = declarations,
                managedLoopbackProfiles = managedLoopbackProfiles,
                customLoopbackProfiles = customLoopbackProfiles,
                sanitizeRules = sanitizeRules,
            )
        }

        fun parseOrNull(text: String?, providerId: String? = null): WasmSpec? {
            if (text.isNullOrBlank()) return null
            val json = Json.parseToJsonElement(text) as? JsonObject
                ?: invalid("清单必须是 JSON 对象")
            return parse(json, providerId)
        }
    }
}

/** 上游 v3.7.6 `wasm/manifest.rs::ABI`。 */
const val ABI: Int = 1

/** 上游 v3.7.6 `wasm/manifest.rs::CAPABILITIES`，顺序保持一致（共 59 项）。 */
val UPSTREAM_CAPABILITIES: List<String> = listOf(
    "http.v1",
    "http.timeout.v1",
    "websocket.v1",
    "accounts.cas.v1",
    "settings.v1",
    "sessions.v1",
    "clock.v1",
    "random.v1",
    "locks.v1",
    "catalog.v1",
    "chat.stream.v1",
    "login.forms.v1",
    "checkin.rolling.v1",
    "errors.v1",
    "accounts.identity.v1",
    "catalog.accounts.v1",
    "state.v1",
    "resources.v1",
    "images.v1",
    "tasks.v1",
    "login.interaction.v1",
    "login.callback.v1",
    "login.captcha.geetest.v1",
    "login.captcha.alicom4.v1",
    "native.helpers.v1",
    "settings.schema.v1",
    "login.sms.v1",
    "login.sms.alicom4.v1",
    "login.device.v1",
    "resources.fetch-public.v1",
    "protocol.convert.v1",
    "http.account-origin.v1",
    "runtime.platform.v1",
    "verification.account.v1",
    "verification.claim.v1",
    "runtime.architecture.v1",
    "runtime.client-fingerprint.v1",
    "request.context.v1",
    "login.managed.v1",
    "login.loopback.v1",
    "login.captcha.aliyun.v1",
    "resources.inbound-images.v1",
    "login.desktop.chatglm.v1",
    "http.catpaw-turn.v1",
    "claim.doubao-tasks.v1",
    "http.managed-task.v1",
    "http.codearts-session.v1",
    "login.codearts.v1",
    "desktop.credentials.v1",
    "http.doubao-turn.v1",
    "crypto.deepseek-pow.v1",
    "crypto.monkeycode-cap.v1",
    "crypto.pow.v1",
    "desktop.launch.v1",
    "resources.cookie-file.v1",
    "credential.kiro-external-refresh.v1",
    "antigravity.acp.v1",
    "login.webview-capture.v1",
    "desktop.credentials.declarative.v1",
)

/** 已从主程序下线的旧能力名：旧版插件若仍声明这些能力，可明确引导用户更新插件。 */
val RETIRED_CAPABILITIES: Set<String> = setOf(
    "credentials.legacy-import.v1",
    "credential.codearts-refresh.v1",
)

/** 上游 `memory_mib` 允许范围。 */
const val MIN_MEMORY_MIB: Int = 8
const val DEFAULT_MEMORY_MIB: Int = 128
const val MAX_MEMORY_MIB: Int = 256

/** 上游 `concurrency` / `concurrency_hard_limit` 允许范围。 */
const val DEFAULT_CONCURRENCY: Int = 8
const val MAX_CONCURRENCY: Int = 4096

/** 上游 `helpers` 上限。 */
const val MAX_HELPERS: Int = 8
const val MAX_HELPER_ID_BYTES: Int = 80

/** 上游 `origins` 缺省上限（Kiro 的固定 AWS 来源另行放宽，安卓侧无该表，统一按 32 处理）。 */
const val MAX_ORIGINS: Int = 32

/** 上游插件关键词替换规则上限（`sanitize/rules.rs`）。 */
const val MAX_PLUGIN_RULES: Int = 32
const val MAX_PLUGIN_RULE_NAME_CHARS: Int = 128
const val MAX_PLUGIN_PATTERN_CHARS: Int = 1024
const val MAX_PLUGIN_REPLACEMENT_CHARS: Int = 1024

/** 上游 `wasm/manifest.rs::Manifest` 的顶层字段集合（`deny_unknown_fields`）。 */
private val MANIFEST_FIELDS: Set<String> = setOf(
    "abi",
    "requires",
    "origins",
    "account_origin",
    "desktop_launch",
    "managed_login",
    "webview_capture",
    "desktop_credentials",
    "managed_task",
    "helpers",
    "memory_mib",
    "concurrency",
    "concurrency_hard_limit",
    "sanitize_rules",
    "verified",
)

/** 需要在 [WasmSpec.declarations] 里记录的可选声明顶层字段。 */
private val DECLARATION_FIELDS: List<String> = listOf(
    "account_origin",
    "desktop_launch",
    "managed_login",
    "webview_capture",
    "desktop_credentials",
    "managed_task",
)

/**
 * 上游 `wasm/manifest.rs` 的能力依赖表（`capability to dependencies`）。
 * 只校验插件自己声明的依赖，不改变安卓实际实现的能力集合。
 */
private val CAPABILITY_DEPENDENCIES: Map<String, List<String>> = mapOf(
    "request.context.v1" to listOf("chat.stream.v1"),
    "http.timeout.v1" to listOf("http.v1"),
    "http.doubao-turn.v1" to listOf(
        "http.v1", "http.timeout.v1", "accounts.cas.v1", "chat.stream.v1", "request.context.v1",
    ),
    "http.codearts-session.v1" to listOf("http.v1", "http.timeout.v1", "accounts.cas.v1", "chat.stream.v1"),
    "login.codearts.v1" to listOf("login.forms.v1", "sessions.v1"),
    "desktop.launch.v1" to listOf("accounts.cas.v1"),
    "antigravity.acp.v1" to listOf("accounts.cas.v1", "chat.stream.v1", "catalog.v1", "login.forms.v1"),
    "desktop.credentials.v1" to listOf("accounts.cas.v1", "login.forms.v1", "native.helpers.v1"),
    "desktop.credentials.declarative.v1" to listOf("accounts.cas.v1", "login.forms.v1"),
    "login.webview-capture.v1" to listOf("login.forms.v1"),
    "http.managed-task.v1" to listOf("http.v1", "accounts.cas.v1", "chat.stream.v1", "request.context.v1"),
    "crypto.deepseek-pow.v1" to listOf(
        "http.v1", "http.timeout.v1", "accounts.cas.v1", "chat.stream.v1", "clock.v1",
    ),
    "crypto.monkeycode-cap.v1" to listOf("http.v1", "http.timeout.v1", "accounts.cas.v1", "clock.v1"),
    "http.catpaw-turn.v1" to listOf(
        "http.v1", "http.timeout.v1", "accounts.cas.v1", "chat.stream.v1", "request.context.v1",
    ),
    "http.account-origin.v1" to listOf("http.v1", "accounts.cas.v1"),
    "settings.schema.v1" to listOf("settings.v1"),
    "resources.fetch-public.v1" to listOf("resources.v1"),
    "credential.kiro-external-refresh.v1" to listOf("accounts.cas.v1", "accounts.identity.v1", "locks.v1"),
    "resources.cookie-file.v1" to listOf("accounts.cas.v1", "login.forms.v1"),
    "resources.inbound-images.v1" to listOf("resources.v1", "chat.stream.v1"),
    "login.desktop.chatglm.v1" to listOf("login.forms.v1", "accounts.cas.v1"),
    "catalog.accounts.v1" to listOf("catalog.v1", "accounts.cas.v1"),
    "accounts.identity.v1" to listOf("accounts.cas.v1"),
    "claim.doubao-tasks.v1" to listOf(
        "accounts.cas.v1", "accounts.identity.v1", "http.v1", "http.timeout.v1",
    ),
    "verification.account.v1" to listOf("accounts.cas.v1", "state.v1"),
    "verification.claim.v1" to listOf("verification.account.v1"),
    "login.interaction.v1" to listOf("login.forms.v1", "state.v1"),
    "login.sms.v1" to listOf("login.forms.v1", "http.v1"),
    "login.sms.alicom4.v1" to listOf("login.sms.v1"),
    "login.device.v1" to listOf("login.sms.v1"),
    "login.captcha.geetest.v1" to listOf("login.interaction.v1"),
    "login.captcha.alicom4.v1" to listOf("login.interaction.v1"),
    "login.managed.v1" to listOf("login.forms.v1", "state.v1"),
    "login.loopback.v1" to listOf("login.managed.v1"),
)

private fun validateCapabilities(requires: List<String>, providerId: String?) {
    for (capability in requires) {
        if (capability !in UPSTREAM_CAPABILITIES) {
            if (capability in RETIRED_CAPABILITIES) {
                throw IllegalArgumentException(
                    "当前插件版本过旧，所依赖的旧能力（$capability）已下线，请更新插件到最新版本",
                )
            }
            throw IllegalArgumentException(
                "插件与当前软件版本不兼容（不支持能力 $capability），请先更新插件或升级软件",
            )
        }
    }

    for ((capability, dependencies) in CAPABILITY_DEPENDENCIES) {
        if (capability in requires && dependencies.any { it !in requires }) {
            throw IllegalArgumentException("Wasm 能力 $capability 缺少依赖声明")
        }
    }

    if ("login.captcha.aliyun.v1" in requires &&
        "login.managed.v1" !in requires &&
        "login.interaction.v1" !in requires &&
        "login.sms.v1" !in requires
    ) {
        throw IllegalArgumentException(
            "Wasm 能力 login.captcha.aliyun.v1 需要搭配托管登录、交互式登录或短信登录能力声明",
        )
    }

    if (providerId == null) return
    if (("http.codearts-session.v1" in requires || "login.codearts.v1" in requires) && providerId != "codearts") {
        throw IllegalArgumentException("CodeArts 会话和登录能力不能跨提供商使用")
    }
    if ("crypto.deepseek-pow.v1" in requires && providerId != "deepseek-web") {
        throw IllegalArgumentException("DeepSeek 网页验证计算能力不能跨提供商使用")
    }
    if ("crypto.monkeycode-cap.v1" in requires && providerId !in setOf("monkeycode", "monkeycode-intl")) {
        throw IllegalArgumentException("MonkeyCode 官方计算验证不能跨提供商使用")
    }
    if ("credential.kiro-external-refresh.v1" in requires && providerId != "kiro") {
        throw IllegalArgumentException("Kiro外部授权续期只能由对应插件使用")
    }
    if ("antigravity.acp.v1" in requires && providerId != "antigravity") {
        throw IllegalArgumentException("Antigravity 官方 ACP 通道能力不能跨提供商使用")
    }
    if ("resources.cookie-file.v1" in requires && providerId != "kuku") {
        throw IllegalArgumentException("Cookie数据库文件解析只能由库库插件使用")
    }
    if ("login.desktop.chatglm.v1" in requires && providerId != "chatglm") {
        throw IllegalArgumentException("本机 ChatGLM 凭据导入能力不能跨提供商使用")
    }
    if ("http.doubao-turn.v1" in requires && providerId != "doubaowork") {
        throw IllegalArgumentException("豆包工作固定对话能力不能跨提供商使用")
    }
    if ("http.catpaw-turn.v1" in requires && providerId != "catpaw") {
        throw IllegalArgumentException("CatPaw固定轮次能力不能跨提供商使用")
    }
    if ("claim.doubao-tasks.v1" in requires && providerId != "doubaowork") {
        throw IllegalArgumentException("豆包任务领奖能力不能跨提供商使用")
    }
    if ("http.managed-task.v1" in requires && providerId !in setOf("monkeycode", "monkeycode-intl")) {
        throw IllegalArgumentException("固定任务能力必须声明对应地区的 MonkeyCode 任务配置")
    }
}

private fun validateDeclarations(
    requires: List<String>,
    declarations: Set<String>,
    loopbackProfiles: List<String>,
    customLoopbackProfiles: Boolean,
) {
    if (("desktop.launch.v1" in requires) != ("desktop_launch" in declarations)) {
        throw IllegalArgumentException("本机启动必须同时声明能力与客户端范围")
    }
    if (("desktop.credentials.declarative.v1" in requires) != ("desktop_credentials" in declarations)) {
        throw IllegalArgumentException("声明式本机凭据必须同时声明能力与 desktop_credentials 配置")
    }
    if (("login.managed.v1" in requires) != ("managed_login" in declarations)) {
        throw IllegalArgumentException("托管登录必须同时声明能力和受控登录方式")
    }
    if ((loopbackProfiles.isNotEmpty() || customLoopbackProfiles) && "login.loopback.v1" !in requires) {
        throw IllegalArgumentException("托管回调配置缺少 loopback 能力")
    }
    if (("http.account-origin.v1" in requires) != ("account_origin" in declarations)) {
        throw IllegalArgumentException("账号来源权限必须同时声明能力与受控来源规则")
    }
    if (("login.webview-capture.v1" in requires) != ("webview_capture" in declarations)) {
        throw IllegalArgumentException("网页抓登录必须同时声明能力与 webview_capture 规则")
    }
    if ("http.managed-task.v1" in requires && "managed_task" !in declarations) {
        throw IllegalArgumentException("固定任务能力必须声明对应地区的 MonkeyCode 任务配置")
    }
}

private fun validateResources(
    memoryMib: Int,
    concurrency: Int,
    concurrencyHardLimit: Int?,
    helpers: List<String>,
    requires: List<String>,
) {
    if (memoryMib !in MIN_MEMORY_MIB..MAX_MEMORY_MIB ||
        concurrency !in 1..MAX_CONCURRENCY ||
        concurrencyHardLimit?.let { it !in 1..MAX_CONCURRENCY } == true
    ) {
        throw IllegalArgumentException(
            "Wasm 资源声明超出允许范围（内存 $MIN_MEMORY_MIB–$MAX_MEMORY_MIB MiB，并发 1–$MAX_CONCURRENCY）",
        )
    }
    val invalidHelper = helpers.size > MAX_HELPERS || helpers.any { helper ->
        helper.isEmpty() ||
            helper.toByteArray(Charsets.UTF_8).size > MAX_HELPER_ID_BYTES ||
            helper.any { it !in 'a'..'z' && it !in 'A'..'Z' && it !in '0'..'9' && it != '-' && it != '_' && it != '.' }
    }
    if (invalidHelper || (helpers.isNotEmpty() && "native.helpers.v1" !in requires)) {
        throw IllegalArgumentException("Wasm 原生辅助能力声明无效")
    }
}

private fun validateOrigins(origins: List<String>) {
    if (origins.size > MAX_ORIGINS) throw IllegalArgumentException("Wasm 网络地址声明过多")
    origins.firstOrNull { !it.startsWith("https://") || it.length <= "https://".length || it.any { ch -> ch.isWhitespace() } }
        ?.let { throw IllegalArgumentException("Wasm 网络来源声明无效：$it") }
}

// ── JSON 严格字段读取（仅接受清单字段的真实类型，不做宽松 toString 转换） ──

private fun invalid(detail: String): Nothing =
    throw IllegalArgumentException("Wasm 权限清单格式无效：$detail")

private fun JsonObject.requiredInt(key: String): Int =
    optionalInt(key) ?: invalid("缺少字段 $key")

private fun JsonObject.optionalInt(key: String): Int? {
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: invalid("字段 $key 必须是整数")
    if (primitive.isString) invalid("字段 $key 必须是整数")
    return primitive.content.toIntOrNull() ?: invalid("字段 $key 必须是整数")
}

private fun JsonObject.optionalBoolean(key: String): Boolean? {
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: invalid("字段 $key 必须是布尔值")
    return primitive.booleanOrNull ?: invalid("字段 $key 必须是布尔值")
}

private fun JsonObject.optionalObject(key: String): JsonObject? {
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    return element as? JsonObject ?: invalid("字段 $key 必须是对象")
}

private fun JsonObject.requiredStringList(key: String): List<String> =
    optionalStringList(key, required = true)

private fun JsonObject.optionalStringList(key: String, required: Boolean = false): List<String> {
    val element = this[key]
    if (element == null || element is JsonNull) {
        if (required) invalid("缺少字段 $key")
        return emptyList()
    }
    val array = element as? JsonArray ?: invalid("字段 $key 必须是字符串数组")
    return array.mapIndexed { index, item ->
        val primitive = item as? JsonPrimitive
        if (primitive == null || primitive is JsonNull || !primitive.isString) {
            invalid("字段 $key 第 ${index + 1} 项必须是字符串")
        }
        primitive.content
    }
}

// ── sanitize_rules：复用 SanitizeRules.kt 的 v3.7.6 解析 + 编译校验 ──
private fun JsonObject.parseSanitizeRules(): List<SanitizeRule> {
    val declared = SanitizeRules.parseDeclared(this).getOrElse { error ->
        throw IllegalArgumentException(error.message ?: "Wasm 权限清单格式无效", error)
    }
    val compiled = SanitizeRules.compilePluginRules(declared).getOrElse { error ->
        throw IllegalArgumentException("Wasm 关键词替换规则声明无效：${error.message ?: ""}", error)
    }
    return compiled.entries
}

/**
 * 清单里声明了、但安卓宿主当前不会照做（或只部分照做）的规则。
 *
 * 该列表供插件中心/诊断使用，不改变能力协商结果；[capabilityReport] 仍按实际实现的能力集合判断。
 */
data class UnsupportedDeclaration(val name: String, val note: String)

private val UNSUPPORTED_DECLARATION_NOTES: Map<String, String> = mapOf(
    "account_origin" to "声明了账号来源规则（host_suffix/routes），安卓宿主尚未按它约束 http.open_account",
    "desktop_launch" to "桌面端拉起本机客户端声明，安卓没有对应子系统",
    "desktop_credentials" to "桌面端本机凭据读取声明，安卓没有对应子系统",
    "webview_capture" to "桌面端内嵌浏览器抓取登录态声明，安卓没有对应子系统",
    "managed_task" to "MonkeyCode 托管任务声明，桌面端与安卓均未开放执行 ABI",
)

fun WasmSpec.unsupportedDeclarations(): List<UnsupportedDeclaration> = buildList {
    declarations.sorted().forEach { name ->
        UNSUPPORTED_DECLARATION_NOTES[name]?.let { add(UnsupportedDeclaration(name, it)) }
    }
    if (customLoopbackProfiles) {
        add(
            UnsupportedDeclaration(
                "managed_login.custom_loopback_profiles",
                "安卓宿主只支持内置回环回调配置，不支持插件自定义回环端口",
            ),
        )
    }
    if (sanitizeRules.isNotEmpty()) {
        add(
            UnsupportedDeclaration(
                "sanitize_rules",
                "已解析 ${sanitizeRules.size} 条关键词替换规则，但安卓宿主没有关键词替换子系统，规则不会生效",
            ),
        )
    }
}

/**
 * 安卓宿主实际实现的能力集合：HTTP 转发、账号 CAS 存取、设置/会话/锁、目录与聊天流、表单登录、二进制资源。
 *
 * 其中 `checkin.rolling.v1`、`tasks.v1`、`images.v1`、`protocol.convert.v1` 是“宿主承担契约”的能力：
 * 安卓端不提供签到/任务/生图入口，协议转换由宿主自己的编码器完成而不下放给插件，
 * 因此插件在这些路径上不会被调用（对纯聊天场景安全，但不等于完整实现）。
 */
val HOST_CAPABILITIES: Set<String> = setOf(
    "http.v1",
    "http.timeout.v1",
    "accounts.cas.v1",
    "accounts.identity.v1",
    "clock.v1",
    "random.v1",
    "catalog.v1",
    "catalog.accounts.v1",
    "errors.v1",
    "state.v1",
    "settings.v1",
    "settings.schema.v1",
    "chat.stream.v1",
    "resources.v1",
    "runtime.architecture.v1",
    "login.forms.v1",
    "login.interaction.v1",
    "login.callback.v1",
    // 托管登录：声明式表单与用户材料一次性交接（见 PluginLoginHost）。
    "login.managed.v1",
    // 本机回环回调：手机浏览器直连 127.0.0.1 收授权码；Kiro 两阶段登录也挂在这条契约上
    // （login.loopback.open / close / kiro.exchange）。
    "login.loopback.v1",
    "request.context.v1",
    "runtime.platform.v1",
    "locks.v1",
    "sessions.v1",
    "runtime.client-fingerprint.v1",
    "resources.fetch-public.v1",
    "http.account-origin.v1",
    "checkin.rolling.v1",
    "tasks.v1",
    "images.v1",
    "protocol.convert.v1",
    // 短信验证码登录：宿主把 login.sms.send/verify 转给插件 admin.action，
    // 手机号校验、冷却与 ticket 由插件自己负责（实验性，见 PluginSmsLogin）。
    "login.sms.v1",
    // 短信链路里的人机验证：插件在 login.sms.send 回包 status=captcha 时下发 challenge，
    // 界面在 WebView 内完成 alicom4/阿里云滑块后把结果随 captcha 字段回传（见 PluginSmsLogin）。
    "login.sms.alicom4.v1",
    // 兼容占位：安卓端没有桌面客户端的本机凭据/原生辅助流程，但声明这些能力可以让插件加载，
    // 只在真正调用「导入本机登录态」这类路径时返回明确的不支持错误（见 WasmPluginHost）。
    "native.helpers.v1",
    "desktop.credentials.v1",
    "desktop.launch.v1",
    // Kiro 外部 IdP 续期：宿主拿账号里保存的端点/clientId/refresh 代跑 refresh_token 交换，
    // 并用一次性 stamp 防止重复消费（见 KiroExternalRefresh）。
    "credential.kiro-external-refresh.v1",
    // 华为云 CodeArts：PKCE+DPoP 授权登录（回环回调 + ticket 兜底）与对话会话心跳
    //（见 CodeArtsLogin / CodeArtsSession）。
    "login.codearts.v1",
    "http.codearts-session.v1",
    // 人机验证（login.captcha.*）：宿主把桌面 iframe 版的验证码页移植成 WebView，
    // 用极验 gt.js / 阿里云 ct4.js / AliyunCaptcha.js 渲染，结果经 JS 桥回给
    // LoginInteractions.check 校验（见 LoginInteractions / LoginCaptcha）。
    "login.captcha.geetest.v1",
    "login.captcha.alicom4.v1",
    "login.captcha.aliyun.v1",
    // 库库（kuku）官方客户端的 Cookie 数据库导入：用户在系统文件选择器里挑 .db，
    // 宿主只读地解析出 BDUSS 等 Cookie 后一次性交给插件（见 CookieDatabase）。
    "resources.cookie-file.v1",
    // MonkeyCode 官方计算验证（签到/领取奖励的 PoW）：纯算法能力，安卓端逐行复刻桌面端
    // `monkeycode_cap.rs`（见 MonkeycodeCap）。
    "crypto.monkeycode-cap.v1",
    // 通用算力挑战（上游 wasm/pow.rs::crypto.pow.solve）：cap_sha256 / sha256_prefix /
    // keccak256_match(+deepseek_hash_v1) 纯求解器（见 PowSolver / PowDispatch）。
    "crypto.pow.v1",
    // 账号领取验证：zcode 插件用 `verification.lease.*` 租约登记（见 WasmVerificationLeases）。
    // `protocol.convert.v1` 的实现见 WasmProtocolConverters（chat→anthropic 请求、anthropic SSE→chat SSE）。
    "verification.account.v1",
    "verification.claim.v1",
    // 兼容占位：MonkeyCode 托管任务服务在桌面端也未向插件开放执行 ABI（`managed_task.rs` 头注释），
    // 安卓端只登记能力名让插件通过加载协商；真正调用 managed_task.* 会得到 unsupported。
    "http.managed-task.v1",
)

/** `crypto.pow.v1` 的自描述契约：与 PowSolver.contract() 一致，由 drift 测试锁定（上游 wasm/mod.rs::contract()["pow"]）。 */
val POW_CONTRACT: JsonObject = buildJsonObject {
    put("capability", "crypto.pow.v1")
    put("method", "crypto.pow.solve")
    put(
        "algorithms",
        JsonArray(
            listOf("cap_sha256", "sha256_prefix", "keccak256_match", "deepseek_hash_v1")
                .map { JsonPrimitive(it) },
        ),
    )
    put(
        "limits",
        buildJsonObject {
            put("maxConcurrent", 4)
            put("maxSeconds", 60L)
            put("maxHashes", 8_000_000L)
            put("maxDifficulty", 2_000_000L)
            put("maxItems", 100)
            put("maxPrefixBytes", 512)
            put("maxHexPrefixNibbles", 8)
            put("maxNoncePerItem", 4_000_000L)
        },
    )
}

/** `init` 回包里的宿主契约（与上游 `wasm/mod.rs::contract()` 同名同构，只保留插件会读的字段）。 */
fun hostContract(): JsonObject = buildJsonObject {
    put("abi", 1)
    put("capabilities", JsonArray(HOST_CAPABILITIES.sorted().map { JsonPrimitive(it) }))
    put(
        "limits",
        buildJsonObject {
            // 与 WasmPlugin.messageLimit / WasmProtocolConverters.MAX_MESSAGE_BYTES 同值：
            // 插件消息通道上限 16 MiB（不是桌面端的 128 MiB）。
            put("messageBytes", 16 * 1024 * 1024)
            put("streamChunkBytes", 64 * 1024)
            put("resourceBytes", 128 * 1024 * 1024)
            put("accountStateBytes", 2 * 1024 * 1024)
            put("conversationTtlMs", 86_400_000L)
            put("publicImageBytes", 16 * 1024 * 1024)
            put("publicDownloadBytes", 128 * 1024 * 1024)
            // 协议转换通道：请求/结果须随 {"result":...} 回包（11 字节信封）共用消息通道；
            // 单次输出 4 MiB、流式合计 64 MiB、分块 64 KiB、最多 8 个并发句柄。
            put("protocolConverters", 8)
            put("protocolChunkBytes", 64 * 1024)
            put("protocolRequestBytes", 16 * 1024 * 1024)
            put("protocolOutputBytes", 4 * 1024 * 1024)
            put("protocolStreamBytes", 64 * 1024 * 1024)
        },
    )
    put(
        "state",
        buildJsonObject {
            put("login", "discard_on_reload")
            put("conversation", "preserve_on_reload_reset_on_restart")
            put("account", "encrypted_persistent_compare_exchange")
            put("schema", "plugin_owned")
        },
    )
    put("pow", POW_CONTRACT)
}

/** 缺少的宿主能力；为空表示该插件可以在安卓宿主上运行。 */
fun WasmSpec.missingCapabilities(): List<String> = requires.filterNot { it in HOST_CAPABILITIES }.distinct()

/**
 * 能力状态：已实现 / 兼容占位 / 缺失。
 *
 * 占位能力是安卓宿主为了满足插件清单的依赖声明而登记的名字（`native.helpers.v1`、
 * `desktop.credentials.v1`、`desktop.launch.v1`），插件可以安装、能通过清单解析，
 * 但宿主不会真的提供对应子系统；一旦插件在运行时调用它，会得到 `unsupported_capability`。
 */
enum class CapabilityState(val label: String) {
    Supported("已实现"),
    Placeholder("兼容占位"),
    Missing("缺失"),
}

/** 占位能力 → 用户能看懂的一句话说明。 */
val PLACEHOLDER_CAPABILITIES: Map<String, String> = mapOf(
    "native.helpers.v1" to "桌面端外部程序/本地工具能力，安卓没有对应子系统",
    "desktop.credentials.v1" to "桌面端凭据库（系统钥匙串、本机浏览器凭据），安卓没有对应子系统",
    "desktop.launch.v1" to "桌面端拉起本机进程（如 agy、code CLI），安卓没有对应子系统",
    "http.managed-task.v1" to "MonkeyCode 托管任务服务在桌面端也未开放执行 ABI，安卓同样只放开能力协商，任务流不可用",
)

data class CapabilityStatus(
    val name: String,
    val state: CapabilityState,
    val note: String? = null,
)

/** 插件声明需要的能力逐项给出状态，供插件中心展示诊断信息。 */
fun WasmSpec.capabilityReport(): List<CapabilityStatus> = capabilityReport(requires)

fun capabilityReport(requires: Collection<String>): List<CapabilityStatus> =
    requires.distinct().map { name ->
        when {
            name in PLACEHOLDER_CAPABILITIES -> CapabilityStatus(
                name,
                CapabilityState.Placeholder,
                PLACEHOLDER_CAPABILITIES.getValue(name),
            )
            name in HOST_CAPABILITIES -> CapabilityStatus(name, CapabilityState.Supported)
            else -> CapabilityStatus(name, CapabilityState.Missing, "安卓宿主未实现")
        }
    }
