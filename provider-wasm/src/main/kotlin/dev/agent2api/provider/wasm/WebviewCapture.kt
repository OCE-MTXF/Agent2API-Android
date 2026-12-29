package dev.agent2api.provider.wasm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI
import java.net.URISyntaxException

/**
 * 桌面端内置浏览器声明式网页抓登录（`login.webview-capture.v1`）的纯声明解析/校验。
 *
 * 1:1 移植上游 v3.7.6 `core/plugin_host/wasm/webview_capture.rs`（435 行）：
 * 插件只声明目标来源、允许导航域名、同站 Cookie 范围与精确 localStorage 键名，不接收任何自定义脚本；
 * 读取与同站边界均由宿主硬性校验。另含 `manifest.rs:284-289` 的能力/声明配对校验。
 *
 * 本文件只做纯解析/校验（wasm.json 的 `webview_capture` 字段，以及
 * `/api/session/login/start` 回包规则的二次强校验），不包含任何浏览器运行期实现：
 * 上游 `allows_start_url` / `is_target_origin` / `allows_navigation`（webview_capture.rs:263-312）
 * 属于桌面端 WebView 运行期导航判定，Android 暂不接入运行时抓取，故未移植。
 *
 * 与 Rust 的差异（均为无 PSL 库 / 无 url crate 所致，详见报告）：
 * - 上游同站判断用 `psl` crate（Public Suffix List）；本文件不内置 PSL，改用“末两段标签”近似注册域。
 *   常规单段 TLD（deepseek.com、example.com）结果一致；多段公共后缀（co.uk、com.cn）与 PSL 私有段
 *   （github.io、s3.amazonaws.com 等）会把公共后缀当成注册域，同站边界比桌面端宽
 *   （例：cookie_domains 声明 `co.uk` 或 `github.io` 在本实现中会被接受，桌面端拒绝）。
 * - URL 解析用 `java.net.URI` 并自行重建 `scheme://host[:port]` 规范来源，与 url crate 的
 *   `origin().ascii_serialization()` 在 ASCII 常规输入上一致；非 ASCII 域名（IDN）不做 punycode，直接拒绝。
 * - 错误文案与上游中文逐字一致；数值字段按 serde 语义解析（负数、小数、指数形式、字符串数字都视为格式无效）。
 */
const val WEBVIEW_CAPTURE_CAPABILITY: String = "login.webview-capture.v1"

/** 声明 `version` 唯一合法值（webview_capture.rs:325）。 */
val WEBVIEW_CAPTURE_VERSION: ULong = 1uL

/** 上游 `MAX_RULES`（webview_capture.rs:12）。 */
const val MAX_WEBVIEW_CAPTURE_RULES: Int = 4

/** 上游 `MAX_TARGET_ORIGINS`（webview_capture.rs:13）。 */
const val MAX_WEBVIEW_CAPTURE_TARGET_ORIGINS: Int = 4

/** 上游 `MAX_ALLOWED_HOSTS`（webview_capture.rs:14）。 */
const val MAX_WEBVIEW_CAPTURE_ALLOWED_HOSTS: Int = 16

/** 上游 `MAX_COOKIE_DOMAINS`（webview_capture.rs:15）。 */
const val MAX_WEBVIEW_CAPTURE_COOKIE_DOMAINS: Int = 8

/** 上游 `MAX_COOKIE_NAMES`（webview_capture.rs:16）。 */
const val MAX_WEBVIEW_CAPTURE_COOKIE_NAMES: Int = 32

/** 上游 `MAX_REQUIRED_COOKIES`（webview_capture.rs:17）。 */
const val MAX_WEBVIEW_CAPTURE_REQUIRED_COOKIES: Int = 8

/** 上游 `MAX_STORAGE_KEYS`（webview_capture.rs:18）。 */
const val MAX_WEBVIEW_CAPTURE_STORAGE_KEYS: Int = 16

/** 上游 `MAX_REQUIRED_STORAGE_KEYS`（webview_capture.rs:19）。 */
const val MAX_WEBVIEW_CAPTURE_REQUIRED_STORAGE_KEYS: Int = 8

/** 上游 `MAX_STABLE_MS`（webview_capture.rs:20）。 */
const val MAX_WEBVIEW_CAPTURE_STABLE_MS: Int = 10_000

/** 上游 `MAX_COOKIE_NAME_LEN`（webview_capture.rs:21）。 */
const val MAX_WEBVIEW_CAPTURE_COOKIE_NAME_LEN: Int = 128

/** 上游 `MAX_STORAGE_KEY_LEN`（webview_capture.rs:22）。 */
const val MAX_WEBVIEW_CAPTURE_STORAGE_KEY_LEN: Int = 128

/**
 * 登录方式索引上限：上游不是固定白名单，而是 JS 安全整数上界 `9_007_199_254_740_991`（2^53-1），
 * 见 webview_capture.rs:173-175。
 */
val MAX_WEBVIEW_CAPTURE_METHOD_INDEX: ULong = 9_007_199_254_740_991uL

private val UINT32_MAX: ULong = 4_294_967_295uL

// 以下错误文案与上游 webview_capture.rs / manifest.rs 逐字一致（注释给出上游行号）。
private const val MSG_RULE_METHOD_INVALID: String = "网页抓登录规则的登录方式索引无效" // :174
private const val MSG_TARGET_ORIGINS_COUNT: String = "网页抓登录 target_origins 数量必须在 1–4 之间" // :177
private const val MSG_TARGET_ORIGINS_UNIQUE_PUBLIC_HTTPS: String = "网页抓登录 target_origins 必须是唯一的公网精确 HTTPS 来源" // :182
private const val MSG_TARGET_ORIGINS_NOT_IN_MANIFEST: String = "网页抓登录 target_origins 必须属于插件已声明的 HTTPS origins" // :186
private const val MSG_ALLOWED_HOSTS_COUNT: String = "网页抓登录 allowed_hosts 数量不能超过 16" // :190
private const val MSG_ALLOWED_HOSTS_INVALID: String = "网页抓登录 allowed_hosts 包含无效或非公网域名" // :194
private const val MSG_COOKIE_DOMAINS_COUNT: String = "网页抓登录 cookie_domains 数量不能超过 8" // :198
private const val MSG_COOKIE_DOMAINS_SAME_SITE: String = "网页抓登录 cookie_domains 必须唯一且与 target_origins 同站（禁止读取第三方 SSO 域 Cookie）" // :206
private const val MSG_COOKIE_NAMES_COUNT: String = "网页抓登录 cookie_names 数量不能超过 32" // :210
private const val MSG_COOKIE_NAMES_INVALID: String = "网页抓登录 cookie_names 存在无效或重复名称" // :215
private const val MSG_REQUIRED_COOKIES_COUNT: String = "网页抓登录 required_cookies 数量不能超过 8" // :219
private const val MSG_REQUIRED_COOKIES_WITHOUT_DOMAINS: String = "网页抓登录声明了 required_cookies 但未声明 cookie_domains" // :222
private const val MSG_REQUIRED_COOKIES_INVALID: String = "网页抓登录 required_cookies 存在无效或重复名称" // :227
private const val MSG_REQUIRED_COOKIES_NOT_IN_NAMES: String = "网页抓登录 required_cookies 必须包含在 cookie_names 中" // :230
private const val MSG_STORAGE_KEYS_COUNT: String = "网页抓登录 local_storage_keys 数量不能超过 16" // :234
private const val MSG_STORAGE_KEYS_INVALID: String = "网页抓登录 local_storage_keys 存在无效或重复键名" // :239
private const val MSG_REQUIRED_STORAGE_COUNT: String = "网页抓登录 required_storage_keys 数量不能超过 8" // :243
private const val MSG_REQUIRED_STORAGE_SUBSET: String = "网页抓登录 required_storage_keys 必须是 local_storage_keys 的子集" // :248
private const val MSG_NEED_COOKIES_OR_STORAGE: String = "网页抓登录必须至少声明 cookie_domains 或 local_storage_keys 之一" // :252
private const val MSG_NEED_REQUIRED: String = "网页抓登录必须至少声明 required_cookies 或 required_storage_keys 作为完成条件" // :255
private const val MSG_STABLE_MS: String = "网页抓登录 stable_ms 不能超过 10000" // :258
private const val MSG_DECLARATION_FORMAT: String = "网页抓登录声明格式无效" // :318
private const val MSG_DECLARATION_VERSION_OR_RULES: String = "网页抓登录声明版本无效或规则数量超出 1–4" // :326
private const val MSG_DUPLICATE_METHOD: String = "网页抓登录规则存在重复的登录方式索引" // :331
private const val MSG_MANIFEST_PAIRING: String = "网页抓登录必须同时声明能力与 webview_capture 规则" // manifest.rs:285
private const val MSG_MANIFEST_FORMAT: String = "Wasm 权限清单格式无效" // manifest.rs:116

/**
 * `wasm.json` 的 `webview_capture` 声明，对应上游 `webview_capture::Declaration`（webview_capture.rs:24-29）。
 *
 * serde 侧带 `deny_unknown_fields`；[parse] 严格复刻该行为：未知字段、缺失必填字段、类型不符都返回 null。
 * `version` 是 u32，`CaptureRule.method` / `stable_ms` 是 u64，故用 [ULong] 承载。
 */
data class WebviewCaptureDeclaration(
    val version: ULong,
    val rules: List<WebviewCaptureRule>,
) {
    /**
     * 对应上游 `Declaration::validate`（webview_capture.rs:324-336）。
     * `manifestOrigins` 是插件 wasm.json 已声明的 `origins`（含精确 HTTPS 来源或受控单级子域来源）。
     * @return null 表示通过，否则为上游错误文案。
     */
    fun validate(manifestOrigins: List<String>): String? {
        if (version != WEBVIEW_CAPTURE_VERSION || rules.isEmpty() || rules.size > MAX_WEBVIEW_CAPTURE_RULES) {
            return MSG_DECLARATION_VERSION_OR_RULES
        }
        val methods = HashSet<ULong>()
        for (rule in rules) {
            if (!methods.add(rule.method)) return MSG_DUPLICATE_METHOD
            rule.validate(manifestOrigins)?.let { return it }
        }
        return null
    }

    /** 对应上游 `Declaration::rule_for_method`（webview_capture.rs:338-340）：按登录方式索引取规则。 */
    fun ruleForMethod(method: ULong): WebviewCaptureRule? = rules.firstOrNull { it.method == method }

    companion object {
        /** 对应上游 serde 反序列化 `Declaration`（webview_capture.rs:24-29）。格式不符返回 null。 */
        fun parse(element: JsonElement): WebviewCaptureDeclaration? {
            val obj = element as? JsonObject ?: return null
            if (!obj.hasOnlyKeys(DECLARATION_KEYS)) return null
            val version = obj.requiredUnsigned("version", UINT32_MAX) ?: return null
            val rules = obj["rules"]?.captureRuleArrayOrNull() ?: return null
            return WebviewCaptureDeclaration(version = version, rules = rules)
        }

        /** 文本入口；空串、非法 JSON 或声明格式无效返回 null。 */
        fun parseOrNull(text: String?): WebviewCaptureDeclaration? {
            if (text.isNullOrBlank()) return null
            val element = runCatching { Json.parseToJsonElement(text) }.getOrNull() ?: return null
            return parse(element)
        }
    }
}

/**
 * 单条抓取规则，对应上游 `webview_capture::CaptureRule`（webview_capture.rs:31-56）。
 * 除 `method` / `targetOrigins` 外，其余字段在 serde 侧都是 `#[serde(default)]`。
 */
data class WebviewCaptureRule(
    val method: ULong,
    val targetOrigins: List<String>,
    val allowedHosts: List<String> = emptyList(),
    val cookieDomains: List<String> = emptyList(),
    val cookieNames: List<String> = emptyList(),
    val cookieAllPaths: Boolean = false,
    val requiredCookies: List<String> = emptyList(),
    val localStorageKeys: List<String> = emptyList(),
    val requiredStorageKeys: List<String> = emptyList(),
    val includeUserAgent: Boolean = false,
    val stableMs: ULong = 0uL,
    val allowHttpsPopups: Boolean = false,
) {
    /**
     * 对应上游 `CaptureRule::validate`（webview_capture.rs:171-261）。
     * @param manifestOrigins 为 null 时等价于上游 `validate(None)`（运行期回包规则二次校验），
     *   非 null 时要求 target_origins 属于插件已声明的 HTTPS origins（含受控单级子域通配）。
     * @return null 表示通过，否则为上游错误文案。
     */
    fun validate(manifestOrigins: List<String>?): String? {
        // 登录方式索引：上游没有固定枚举白名单，只要求落在 JS 安全整数范围内。
        if (method > MAX_WEBVIEW_CAPTURE_METHOD_INDEX) return MSG_RULE_METHOD_INVALID

        if (targetOrigins.isEmpty() || targetOrigins.size > MAX_WEBVIEW_CAPTURE_TARGET_ORIGINS) {
            return MSG_TARGET_ORIGINS_COUNT
        }
        val seenOrigins = HashSet<String>()
        for (origin in targetOrigins) {
            if (!validPublicHttpsOrigin(origin) || !seenOrigins.add(origin)) {
                return MSG_TARGET_ORIGINS_UNIQUE_PUBLIC_HTTPS
            }
            if (manifestOrigins != null && !originAllowedByManifest(manifestOrigins, origin)) {
                return MSG_TARGET_ORIGINS_NOT_IN_MANIFEST
            }
        }

        if (allowedHosts.size > MAX_WEBVIEW_CAPTURE_ALLOWED_HOSTS) return MSG_ALLOWED_HOSTS_COUNT
        for (host in allowedHosts) {
            if (!isValidPublicHost(host)) return MSG_ALLOWED_HOSTS_INVALID
        }

        if (cookieDomains.size > MAX_WEBVIEW_CAPTURE_COOKIE_DOMAINS) return MSG_COOKIE_DOMAINS_COUNT
        val seenDomains = HashSet<String>()
        for (domain in cookieDomains) {
            val clean = domain.trimStart('.')
            if (!seenDomains.add(clean) || !isSameSiteCookieDomain(domain, targetOrigins)) {
                return MSG_COOKIE_DOMAINS_SAME_SITE
            }
        }

        if (cookieNames.size > MAX_WEBVIEW_CAPTURE_COOKIE_NAMES) return MSG_COOKIE_NAMES_COUNT
        val seenCookieNames = HashSet<String>()
        for (name in cookieNames) {
            if (!isValidCookieName(name) || !seenCookieNames.add(name)) return MSG_COOKIE_NAMES_INVALID
        }

        if (requiredCookies.size > MAX_WEBVIEW_CAPTURE_REQUIRED_COOKIES) return MSG_REQUIRED_COOKIES_COUNT
        if (requiredCookies.isNotEmpty() && cookieDomains.isEmpty()) return MSG_REQUIRED_COOKIES_WITHOUT_DOMAINS
        val seenRequiredCookies = HashSet<String>()
        for (name in requiredCookies) {
            if (!isValidCookieName(name) || !seenRequiredCookies.add(name)) return MSG_REQUIRED_COOKIES_INVALID
            // cookie_names 非空时，必需的 Cookie 必须出现在允许读取的名单里。
            if (cookieNames.isNotEmpty() && !seenCookieNames.contains(name)) {
                return MSG_REQUIRED_COOKIES_NOT_IN_NAMES
            }
        }

        if (localStorageKeys.size > MAX_WEBVIEW_CAPTURE_STORAGE_KEYS) return MSG_STORAGE_KEYS_COUNT
        val seenStorageKeys = HashSet<String>()
        for (key in localStorageKeys) {
            if (!isValidStorageKey(key) || !seenStorageKeys.add(key)) return MSG_STORAGE_KEYS_INVALID
        }

        if (requiredStorageKeys.size > MAX_WEBVIEW_CAPTURE_REQUIRED_STORAGE_KEYS) return MSG_REQUIRED_STORAGE_COUNT
        val seenRequiredStorage = HashSet<String>()
        for (key in requiredStorageKeys) {
            if (!seenRequiredStorage.add(key) || !seenStorageKeys.contains(key)) {
                return MSG_REQUIRED_STORAGE_SUBSET
            }
        }

        if (cookieDomains.isEmpty() && localStorageKeys.isEmpty()) return MSG_NEED_COOKIES_OR_STORAGE
        if (requiredCookies.isEmpty() && requiredStorageKeys.isEmpty()) return MSG_NEED_REQUIRED
        if (stableMs > MAX_WEBVIEW_CAPTURE_STABLE_MS.toULong()) return MSG_STABLE_MS
        return null
    }

    companion object {
        /** 对应上游 serde 反序列化 `CaptureRule`（webview_capture.rs:31-56）。格式不符返回 null。 */
        fun parse(element: JsonElement): WebviewCaptureRule? {
            val obj = element as? JsonObject ?: return null
            if (!obj.hasOnlyKeys(RULE_KEYS)) return null
            val method = obj.requiredUnsigned("method", ULong.MAX_VALUE) ?: return null
            val targetOrigins = obj["target_origins"]?.stringListOrNull() ?: return null
            return WebviewCaptureRule(
                method = method,
                targetOrigins = targetOrigins,
                allowedHosts = obj.optionalStringList("allowed_hosts") ?: return null,
                cookieDomains = obj.optionalStringList("cookie_domains") ?: return null,
                cookieNames = obj.optionalStringList("cookie_names") ?: return null,
                cookieAllPaths = obj.optionalBoolean("cookie_all_paths") ?: return null,
                requiredCookies = obj.optionalStringList("required_cookies") ?: return null,
                localStorageKeys = obj.optionalStringList("local_storage_keys") ?: return null,
                requiredStorageKeys = obj.optionalStringList("required_storage_keys") ?: return null,
                includeUserAgent = obj.optionalBoolean("include_user_agent") ?: return null,
                stableMs = obj.optionalUnsigned("stable_ms", ULong.MAX_VALUE) ?: return null,
                allowHttpsPopups = obj.optionalBoolean("allow_https_popups") ?: return null,
            )
        }
    }
}

/**
 * `wasm.json` 清单层的集成点，对应上游 `manifest.rs:284-289`：
 * 1. `requires` 是否声明 `login.webview-capture.v1` 必须与 `webview_capture` 是否存在一致（:284-286）；
 * 2. 存在时用插件声明的 `origins` 校验声明（:287-289）。
 *
 * 说明：上游整个 `wasm.json` 反序列化失败时（含 `webview_capture` 字段格式错误）在读取清单阶段返回
 * “Wasm 权限清单格式无效”（manifest.rs:115-116），本函数保持同样的错误优先级与文案；
 * `webview_capture: null` 与 upstream `Option` 语义一致，视作未声明。
 *
 * @param requires 插件 wasm.json 的 `requires` 列表。
 * @param manifestOrigins 插件 wasm.json 的 `origins` 列表。
 * @param webviewCapture 已解析的 `webview_capture` JSON 字段；缺省/未声明时传 null。
 * @return null 表示通过，否则为错误文案。
 */
fun validateWebviewCaptureManifest(
    requires: Collection<String>,
    manifestOrigins: List<String>,
    webviewCapture: JsonElement?,
): String? {
    val element = webviewCapture?.takeUnless { it is JsonNull }
    val declaration = if (element != null) {
        WebviewCaptureDeclaration.parse(element) ?: return MSG_MANIFEST_FORMAT
    } else {
        null
    }
    if (requires.contains(WEBVIEW_CAPTURE_CAPABILITY) != (declaration != null)) return MSG_MANIFEST_PAIRING
    return declaration?.validate(manifestOrigins)
}

/**
 * 对应上游 `parse_runtime_rule`（webview_capture.rs:315-321）：供宿主解析并二次强校验
 * `/api/session/login/start` 回包里的 `webviewCapture` 规则（不比对 manifest origins）。
 * @return null 表示通过；格式无效或校验失败返回对应上游错误文案。
 */
fun validateWebviewCaptureRuntimeRule(element: JsonElement): String? {
    val rule = WebviewCaptureRule.parse(element) ?: return MSG_DECLARATION_FORMAT
    return rule.validate(null)
}

/** 对应上游 `contract()`（webview_capture.rs:58-78）：宿主能力协商描述。 */
fun webviewCaptureContract(): JsonObject = buildJsonObject {
    put("capability", WEBVIEW_CAPTURE_CAPABILITY)
    put("version", 1)
    put("manifestField", "webview_capture")
    put("startResponseField", "webviewCapture")
    put(
        "limits",
        buildJsonObject {
            put("maxRules", MAX_WEBVIEW_CAPTURE_RULES)
            put("maxTargetOrigins", MAX_WEBVIEW_CAPTURE_TARGET_ORIGINS)
            put("maxAllowedHosts", MAX_WEBVIEW_CAPTURE_ALLOWED_HOSTS)
            put("maxCookieDomains", MAX_WEBVIEW_CAPTURE_COOKIE_DOMAINS)
            put("maxCookieNames", MAX_WEBVIEW_CAPTURE_COOKIE_NAMES)
            put("maxRequiredCookies", MAX_WEBVIEW_CAPTURE_REQUIRED_COOKIES)
            put("maxStorageKeys", MAX_WEBVIEW_CAPTURE_STORAGE_KEYS)
            put("maxRequiredStorageKeys", MAX_WEBVIEW_CAPTURE_REQUIRED_STORAGE_KEYS)
            put("maxStableMs", MAX_WEBVIEW_CAPTURE_STABLE_MS)
        },
    )
    put("customScriptAllowed", false)
    put("cookieSameSiteOnly", true)
}

/**
 * 对应上游 `valid_public_https_origin`（webview_capture.rs:113-129）：
 * 必须是公网域名上的精确 HTTPS 来源——默认 443 端口、路径 `/`、无 query/fragment/userinfo，
 * 且规范化后的 `https://host[:port]` 与输入逐字相同（即禁止大写主机名、显式 `:443`、末尾斜杠等）。
 */
fun validPublicHttpsOrigin(origin: String): Boolean {
    val uri = parseUri(origin) ?: return false
    if (uri.scheme != "https") return false
    val port = if (uri.port == -1) 443 else uri.port
    if (port != 443) return false
    val path = uri.rawPath ?: ""
    if (path != "" && path != "/") return false
    if (uri.rawQuery != null || uri.rawFragment != null) return false
    if (!uri.rawUserInfo.isNullOrEmpty()) return false
    if (canonicalOrigin(uri) != origin) return false
    val host = uri.host ?: return false
    return isValidPublicHost(host)
}

/**
 * 对应上游 `is_same_site_cookie_domain`（webview_capture.rs:147-169）：
 * `cookie_domain` 去掉前导点后必须是合法公网主机，且对任一 target origin 满足：
 * 与目标主机同名（或为其上级域且覆盖目标主机），并落在同一个可注册域内。
 *
 * 注意：上游 `psl::domain_str` 被 [approximateRegistrableDomain]（末两段标签）近似；
 * 多段公共后缀 / PSL 私有段场景比桌面端宽松，详见文件头说明与报告。
 */
fun isSameSiteCookieDomain(cookieDomain: String, targetOrigins: List<String>): Boolean {
    val clean = cookieDomain.trimStart('.')
    if (!isValidPublicHost(clean)) return false
    return targetOrigins.any { origin ->
        val uri = parseUri(origin) ?: return@any false
        val host = uri.host?.let { asciiLowercase(it) } ?: return@any false
        if (clean == host) return@any true
        val registrable = approximateRegistrableDomain(host) ?: return@any false
        clean == registrable ||
            (clean.endsWith(".$registrable") && (host == clean || host.endsWith(".$clean")))
    }
}

private val DECLARATION_KEYS: Set<String> = setOf("version", "rules")

private val RULE_KEYS: Set<String> = setOf(
    "method",
    "target_origins",
    "allowed_hosts",
    "cookie_domains",
    "cookie_names",
    "cookie_all_paths",
    "required_cookies",
    "local_storage_keys",
    "required_storage_keys",
    "include_user_agent",
    "stable_ms",
    "allow_https_popups",
)

// ---------------------------------------------------------------------------
// serde 语义的 JSON 解析辅助
// ---------------------------------------------------------------------------

private fun JsonObject.hasOnlyKeys(allowed: Set<String>): Boolean = keys.all { it in allowed }

private fun JsonPrimitive.unsignedOrNull(max: ULong): ULong? {
    // 只接受 JSON 数字字面量中的非负整数；字符串、布尔、null、小数、指数形式一律拒绝。
    if (isString) return null
    val text = content
    if (text.isEmpty() || text.any { it !in '0'..'9' }) return null
    val value = text.toULongOrNull() ?: return null
    return if (value <= max) value else null
}

private fun JsonObject.requiredUnsigned(key: String, max: ULong): ULong? {
    val element = this[key] ?: return null
    val primitive = element as? JsonPrimitive ?: return null
    return primitive.unsignedOrNull(max)
}

private fun JsonObject.optionalUnsigned(key: String, max: ULong): ULong? {
    if (!containsKey(key)) return 0uL
    return requiredUnsigned(key, max)
}

private fun JsonObject.optionalBoolean(key: String): Boolean? {
    if (!containsKey(key)) return false
    val primitive = this[key] as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    return when (primitive.content) {
        "true" -> true
        "false" -> false
        else -> null
    }
}

private fun JsonObject.optionalStringList(key: String): List<String>? {
    if (!containsKey(key)) return emptyList()
    return this[key]?.stringListOrNull()
}

private fun JsonElement.stringListOrNull(): List<String>? {
    val array = this as? JsonArray ?: return null
    val out = ArrayList<String>(array.size)
    for (item in array) {
        val primitive = item as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        out.add(primitive.content)
    }
    return out
}

private fun JsonElement.captureRuleArrayOrNull(): List<WebviewCaptureRule>? {
    val array = this as? JsonArray ?: return null
    val out = ArrayList<WebviewCaptureRule>(array.size)
    for (item in array) {
        out.add(WebviewCaptureRule.parse(item) ?: return null)
    }
    return out
}

// ---------------------------------------------------------------------------
// 主机 / 名称校验（webview_capture.rs:80-145）
// ---------------------------------------------------------------------------

private fun asciiLowercase(value: String): String {
    val chars = value.toCharArray()
    var changed = false
    for (index in chars.indices) {
        val ch = chars[index]
        if (ch in 'A'..'Z') {
            chars[index] = (ch.code + 32).toChar()
            changed = true
        }
    }
    return if (changed) String(chars) else value
}

/**
 * 近似 `host.parse::<std::net::IpAddr>().is_ok()`（不含 DNS 查询）：
 * 带冒号（IPv6 字面量及方括号形式）或严格点分十进制的四段 0–255 都视为 IP 字面量。
 */
private fun isIpLiteral(host: String): Boolean {
    if (host.contains(':')) return true
    val parts = host.split('.')
    if (parts.size != 4) return false
    return parts.all { part ->
        part.isNotEmpty() && part.length <= 3 && part.all { it in '0'..'9' } &&
            (part == "0" || !part.startsWith('0')) && part.toInt() <= 255
    }
}

/** 对应上游 `is_valid_public_host`（webview_capture.rs:80-111）：小写公网 DNS 名，拒绝 IP 与保留/内网后缀。 */
private fun isValidPublicHost(host: String): Boolean {
    if (host.isEmpty() || host.length > 253 || host.startsWith('.') || host.endsWith('.') ||
        host.contains("..") || isIpLiteral(host) || !host.contains('.')
    ) {
        return false
    }
    val lower = asciiLowercase(host)
    if (lower != host) return false
    if (lower == "localhost" || lower.endsWith(".localhost") || lower.endsWith(".local") ||
        lower.endsWith(".internal") || lower.endsWith(".home.arpa") || lower.endsWith(".localdomain")
    ) {
        return false
    }
    return host.split('.').all { label ->
        label.isNotEmpty() && label.length <= 63 && !label.startsWith('-') && !label.endsWith('-') &&
            label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
    }
}

/** 对应上游 `is_valid_cookie_name`（webview_capture.rs:131-137）：可见 ASCII，排除 `;` `=` `,`。 */
private fun isValidCookieName(name: String): Boolean {
    if (name.isEmpty() || name.length > MAX_WEBVIEW_CAPTURE_COOKIE_NAME_LEN) return false
    return name.all { ch -> ch.code in 0x21..0x7e && ch != ';' && ch != '=' && ch != ',' }
}

/** 对应上游 `is_valid_storage_key`（webview_capture.rs:139-145）：可见 ASCII，排除 `"` `'` `\`。 */
private fun isValidStorageKey(key: String): Boolean {
    if (key.isEmpty() || key.length > MAX_WEBVIEW_CAPTURE_STORAGE_KEY_LEN) return false
    return key.all { ch -> ch.code in 0x21..0x7e && ch != '"' && ch != '\'' && ch != '\\' }
}

/**
 * `psl::domain_str(host)`（可注册域 / eTLD+1）的近似：直接取末两段标签。
 * 未内置 Public Suffix List；多段公共后缀与 PSL 私有段识别不了，见文件头。
 */
private fun approximateRegistrableDomain(host: String): String? {
    val labels = host.split('.')
    if (labels.size < 2) return null
    return labels.subList(labels.size - 2, labels.size).joinToString(".")
}

// ---------------------------------------------------------------------------
// URL / origin 解析辅助（替代 Rust url crate 的最小实现）
// ---------------------------------------------------------------------------

private fun parseUri(raw: String): URI? = try {
    URI(raw)
} catch (_: URISyntaxException) {
    null
}

/**
 * `url.origin().ascii_serialization()` 的等价实现：`scheme://host[:port]`，
 * 主机名按 ASCII 小写，默认端口（https 443 / http 80）省略。
 */
private fun canonicalOrigin(uri: URI): String? {
    val scheme = asciiLowercase(uri.scheme ?: return null)
    val host = asciiLowercase(uri.host ?: return null)
    val defaultPort = when (scheme) {
        "https" -> 443
        "http" -> 80
        else -> -1
    }
    val port = if (uri.port == -1) defaultPort else uri.port
    return if (port == -1 || port == defaultPort) "$scheme://$host" else "$scheme://$host:$port"
}

/**
 * 对应上游 `origin_policy::check_url(manifestOrigins, origin, false)`（origin_policy.rs:266-308）
 * 在 webview_capture 场景下用到的子集：来源为 https、无 userinfo/fragment；精确命中某个 manifest origin，
 * 或在未显式写端口且主机非 IP 时命中某个受控单级子域通配声明 `https://…*.<base>`。
 */
private fun originAllowedByManifest(manifestOrigins: List<String>, value: String): Boolean {
    val uri = parseUri(value) ?: return false
    if (uri.scheme != "https") return false
    if (!uri.rawUserInfo.isNullOrEmpty() || uri.rawFragment != null) return false
    val serialized = canonicalOrigin(uri) ?: return false
    if (manifestOrigins.any { it == serialized }) return true
    if (uri.port == -1) {
        val host = uri.host?.let { asciiLowercase(it) }
        if (host != null && !isIpLiteral(host)) {
            for (origin in manifestOrigins) {
                val base = parseWildcardBase(origin) ?: continue
                if (matchesSingleLabelSubdomain(host, base)) return true
            }
        }
    }
    return false
}

private fun isValidDnsLabel(label: String): Boolean =
    label.isNotEmpty() && label.length <= 63 && !label.startsWith('-') && !label.endsWith('-') &&
        label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }

/**
 * 对应上游 `origin_policy::parse_wildcard_base`（origin_policy.rs:134-170）：
 * 仅当 entry 是合法的受控单级子域通配声明 `https://…*.<base>` 时返回 `<base>`，否则 null。
 */
private fun parseWildcardBase(entry: String): String? {
    val prefix = "https://*."
    if (!entry.startsWith(prefix)) return null
    val base = entry.substring(prefix.length)
    if (base.isEmpty() || base.length > 251 || base.startsWith('.') || base.endsWith('.') ||
        base.contains('*') || isIpLiteral(base)
    ) {
        return null
    }
    val labels = base.split('.')
    if (labels.size < 2 || labels.any { !isValidDnsLabel(it) }) return null
    val tld = labels.last()
    if (tld.length < 2 || tld.any { it !in 'a'..'z' }) return null
    if (tld in RESERVED_TLDS || base.endsWith(".home.arpa")) return null
    if (labels.size == 2) {
        val second = labels[0]
        if ((tld.length == 2 && second in COMMON_PUBLIC_SECOND_LEVELS) || base in EXTRA_PUBLIC_SUFFIXES) {
            return null
        }
    }
    if (isSharedHostingBase(base, labels.size)) return null
    return base
}

private fun matchesSingleLabelSubdomain(host: String, base: String): Boolean {
    if (!host.endsWith(base)) return false
    val prefix = host.substring(0, host.length - base.length)
    if (!prefix.endsWith('.')) return false
    val label = prefix.substring(0, prefix.length - 1)
    return label.isNotEmpty() && !label.contains('.') && isValidDnsLabel(label)
}

private fun isSharedHostingBase(base: String, labelCount: Int): Boolean {
    for (suffix in SHARED_HOSTING_SUFFIXES) {
        if (base == suffix) return true
        // 大型云厂商的区域/服务级子域（如 s3.amazonaws.com / oss-cn-hangzhou.aliyuncs.com /
        // storage.googleapis.com / blob.core.windows.net）同样属于多租户共享命名空间。
        if (suffix in SHARED_HOSTING_CLOUD_SUFFIXES && labelCount <= 4 && base.endsWith(".$suffix")) return true
    }
    return false
}

// 以下四张表照抄 origin_policy.rs:16-115，仅用于 manifest origins 的受控单级子域通配判定。
private val RESERVED_TLDS: Set<String> = setOf(
    "local", "localhost", "internal", "invalid", "test", "example", "onion", "corp", "lan", "arpa",
    "localdomain", "home",
)

private val COMMON_PUBLIC_SECOND_LEVELS: Set<String> = setOf(
    "ac", "ad", "biz", "co", "com", "ed", "edu", "firm", "gen", "go", "gob", "gouv", "gov",
    "gr", "id", "ind", "info", "lg", "mil", "mod", "ne", "net", "nhs", "nic", "nom", "or",
    "org", "police", "priv", "pro", "sch", "web",
)

private val EXTRA_PUBLIC_SUFFIXES: Set<String> = setOf(
    "eu.org", "uk.com", "us.com", "de.com", "cn.com", "jpn.com", "gb.com", "br.com", "ru.com",
    "sa.com", "za.com", "qc.com", "no.com", "se.com", "hu.com", "uy.com", "ar.com", "kr.com",
)

private val SHARED_HOSTING_SUFFIXES: Set<String> = setOf(
    "github.io", "githubusercontent.com", "gitlab.io", "bitbucket.io", "workers.dev", "pages.dev",
    "r2.dev", "trycloudflare.com", "vercel.app", "netlify.app", "herokuapp.com", "onrender.com",
    "fly.dev", "railway.app", "deno.dev", "zeabur.app", "koyeb.app", "hf.space", "huggingface.co",
    "glitch.me", "repl.co", "pythonanywhere.com", "surge.sh", "appspot.com", "web.app",
    "firebaseapp.com", "googleapis.com", "run.app", "cloudfunctions.net", "amazonaws.com",
    "cloudfront.net", "azurewebsites.net", "azureedge.net", "windows.net", "cloudapp.net",
    "aliyuncs.com", "myhuaweicloud.com", "huaweicloud-agentarts.com", "myqcloud.com",
    "tencentcloudapi.com", "ngrok.io", "ngrok-free.app", "localtunnel.me", "nip.io", "sslip.io",
    "xip.io", "b-cdn.net", "fastly.net", "akamaized.net", "edgekey.net", "cloudflare.net",
)

private val SHARED_HOSTING_CLOUD_SUFFIXES: Set<String> = setOf(
    "amazonaws.com", "googleapis.com", "windows.net", "aliyuncs.com", "myhuaweicloud.com", "myqcloud.com",
)
