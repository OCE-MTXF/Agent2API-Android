package dev.agent2api.provider.wasm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Pure Kotlin port of upstream v3.7.6 `managed_login` policy
 * (`core/plugin_host/wasm/managed_policy.rs`) with the v3.7.5 changes:
 * up to 16 ports and 48 authorization origins per custom loopback profile,
 * and exact-match blocking of the 6 legacy built-in profile IDs
 * (the old vendor-prefix bans are gone).
 *
 * No I/O, no Android dependencies; callers feed the parsed `managed_login`
 * JSON object and get either a validated declaration or explicit errors.
 */

enum class CallbackMethod(val wire: String) {
    GET("get"),
    POST_FORM("post_form");

    companion object {
        fun fromWire(value: String): CallbackMethod? = values().firstOrNull { it.wire == value }
    }
}

/** Effective callback rule; mirrors upstream `GenericCallbackRule`. */
data class GenericCallbackRule(
    val callbackMethod: CallbackMethod = CallbackMethod.GET,
    val requireState: Boolean = true,
    val stateParam: String = "state",
    val codeParam: String = "code",
    val redirectInQuery: Boolean = true,
    val redirectParam: String = "redirect_uri",
    val allowPollCompletion: Boolean = false,
)

/** One `managed_login.custom_loopback_profiles[]` entry (serde `deny_unknown_fields`). */
data class CustomLoopbackProfile(
    val id: String,
    val method: Long,
    val host: String,
    val path: String,
    val ports: List<Int>,
    val authorizationOrigins: List<String>,
    val callbackMethod: CallbackMethod = CallbackMethod.GET,
    val requireState: Boolean = true,
    val stateParam: String? = null,
    val codeParam: String? = null,
    val redirectInQuery: Boolean = true,
    val redirectParam: String? = null,
    val allowPollCompletion: Boolean = false,
) {
    fun rule(): GenericCallbackRule = GenericCallbackRule(
        callbackMethod = callbackMethod,
        requireState = requireState,
        stateParam = stateParam ?: "state",
        codeParam = codeParam ?: "code",
        redirectInQuery = redirectInQuery,
        redirectParam = redirectParam ?: "redirect_uri",
        allowPollCompletion = allowPollCompletion,
    )
}

/** Parsed `managed_login` declaration; mirrors upstream `Declaration`. */
data class ManagedLoginDeclaration(
    val methods: List<Long>,
    val loopbackProfiles: List<String> = emptyList(),
    val customLoopbackProfiles: List<CustomLoopbackProfile> = emptyList(),
    val authorizationOrigins: List<String> = emptyList(),
)

enum class ManagedCallbackKind {
    GOOGLE_CODE,
    AUTOCLAW_CODE,
    CATPAW_PASSPORT,
    KIRO_PORTAL,
    KIRO_AWS,
    TRAE_CODE,
    GENERIC_OAUTH_CODE,
}

/** Resolved profile returned by [ManagedLoginPolicy.profile]; mirrors upstream `Profile`. */
data class ManagedLoopbackProfile(
    val id: String,
    val host: String,
    val path: String,
    val ports: List<Int>,
    val origins: List<String>,
    val callbackKind: ManagedCallbackKind,
    val generic: GenericCallbackRule? = null,
)

sealed interface ManagedLoginParseResult {
    data class Success(val declaration: ManagedLoginDeclaration) : ManagedLoginParseResult
    data class Failure(val errors: List<String>) : ManagedLoginParseResult
}

data class ManagedLoginValidation(
    val declaration: ManagedLoginDeclaration?,
    val errors: List<String>,
) {
    val isValid: Boolean get() = errors.isEmpty()
}

object ManagedLoginPolicy {
    const val MAX_METHODS = 16
    const val MAX_LOOPBACK_PROFILES = 8
    const val MAX_CUSTOM_LOOPBACK_PROFILES = 8
    const val MAX_CUSTOM_PORTS = 16
    const val MAX_AUTHORIZATION_ORIGINS = 48
    const val MAX_METHOD_INDEX = 9_007_199_254_740_991L // 2^53 - 1, upstream JS-safe bound
    const val MAX_CUSTOM_ID_LENGTH = 64
    const val MAX_CUSTOM_PATH_LENGTH = 256
    const val MAX_PARAM_NAME_LENGTH = 64

    /** Exact-match block list; deliberately NOT a prefix ban (v3.7.5+). */
    val LEGACY_BUILTIN_PROFILE_IDS: List<String> = listOf(
        "autoclaw-intl.zai.v1",
        "autoclaw-intl.google.v1",
        "catpaw.passport.v1",
        "kiro.portal.v1",
        "kiro.aws.v1",
        "trae.pkce.v1",
    )

    val KIRO_PORTS: List<Int> = listOf(3128, 4649, 6588, 8008, 9091, 49153, 50153, 51153, 52153, 53153)

    /** Upstream `aws_oidc::ORIGINS` (34 commercial-region OIDC origins). */
    val KIRO_AWS_ORIGINS: List<String> = listOf(
        "https://oidc.us-east-1.amazonaws.com",
        "https://oidc.eu-central-1.amazonaws.com",
        "https://oidc.af-south-1.amazonaws.com",
        "https://oidc.ap-east-1.amazonaws.com",
        "https://oidc.ap-east-2.amazonaws.com",
        "https://oidc.ap-northeast-1.amazonaws.com",
        "https://oidc.ap-northeast-2.amazonaws.com",
        "https://oidc.ap-northeast-3.amazonaws.com",
        "https://oidc.ap-south-1.amazonaws.com",
        "https://oidc.ap-south-2.amazonaws.com",
        "https://oidc.ap-southeast-1.amazonaws.com",
        "https://oidc.ap-southeast-2.amazonaws.com",
        "https://oidc.ap-southeast-3.amazonaws.com",
        "https://oidc.ap-southeast-4.amazonaws.com",
        "https://oidc.ap-southeast-5.amazonaws.com",
        "https://oidc.ap-southeast-6.amazonaws.com",
        "https://oidc.ap-southeast-7.amazonaws.com",
        "https://oidc.ca-central-1.amazonaws.com",
        "https://oidc.ca-west-1.amazonaws.com",
        "https://oidc.eu-central-2.amazonaws.com",
        "https://oidc.eu-north-1.amazonaws.com",
        "https://oidc.eu-south-1.amazonaws.com",
        "https://oidc.eu-south-2.amazonaws.com",
        "https://oidc.eu-west-1.amazonaws.com",
        "https://oidc.eu-west-2.amazonaws.com",
        "https://oidc.eu-west-3.amazonaws.com",
        "https://oidc.il-central-1.amazonaws.com",
        "https://oidc.me-central-1.amazonaws.com",
        "https://oidc.me-south-1.amazonaws.com",
        "https://oidc.mx-central-1.amazonaws.com",
        "https://oidc.sa-east-1.amazonaws.com",
        "https://oidc.us-east-2.amazonaws.com",
        "https://oidc.us-west-1.amazonaws.com",
        "https://oidc.us-west-2.amazonaws.com",
    )

    private val DECLARATION_FIELDS = setOf(
        "methods", "loopback_profiles", "custom_loopback_profiles", "authorization_origins",
    )
    private val CUSTOM_FIELDS = setOf(
        "id", "method", "host", "path", "ports", "authorization_origins",
        "callback_method", "require_state", "state_param", "code_param",
        "redirect_in_query", "redirect_param", "allow_poll_completion",
    )
    private val INTEGER_PATTERN = Regex("^[0-9]+$")
    private val SCHEME_PATTERN = Regex("^[A-Za-z][A-Za-z0-9+.-]*$")
    private val IPV6_CHARS = Regex("^[0-9A-Fa-f:.]+$")
    private val CAPABILITY_DEPENDENCIES: Map<String, List<String>> = mapOf(
        "login.managed.v1" to listOf("login.forms.v1", "state.v1"),
        "login.loopback.v1" to listOf("login.managed.v1"),
    )

    private data class BuiltinEntry(
        val provider: String,
        val method: Long,
        val profile: ManagedLoopbackProfile,
    )

    private val BUILTIN_ENTRIES: List<BuiltinEntry> = listOf(
        BuiltinEntry(
            "autoclaw-intl", 0L,
            ManagedLoopbackProfile(
                id = "autoclaw-intl.zai.v1", host = "localhost", path = "/auth/callback-zai",
                ports = listOf(18432, 19654, 19723, 53699), origins = emptyList(),
                callbackKind = ManagedCallbackKind.AUTOCLAW_CODE,
            ),
        ),
        BuiltinEntry(
            "autoclaw-intl", 1L,
            ManagedLoopbackProfile(
                id = "autoclaw-intl.google.v1", host = "localhost", path = "/auth/callback-google",
                ports = listOf(18432, 19654, 19723, 53699), origins = listOf("https://accounts.google.com"),
                callbackKind = ManagedCallbackKind.GOOGLE_CODE,
            ),
        ),
        BuiltinEntry(
            "catpaw", 0L,
            ManagedLoopbackProfile(
                id = "catpaw.passport.v1", host = "127.0.0.1", path = "/catpaw/callback",
                ports = listOf(0), origins = listOf("https://catpaw.meituan.com"),
                callbackKind = ManagedCallbackKind.CATPAW_PASSPORT,
            ),
        ),
        BuiltinEntry(
            "kiro", 0L,
            ManagedLoopbackProfile(
                id = "kiro.portal.v1", host = "localhost", path = "/signin/callback",
                ports = KIRO_PORTS, origins = listOf("https://app.kiro.dev"),
                callbackKind = ManagedCallbackKind.KIRO_PORTAL,
            ),
        ),
        BuiltinEntry(
            "kiro", 0L,
            ManagedLoopbackProfile(
                id = "kiro.aws.v1", host = "127.0.0.1", path = "/oauth/callback",
                ports = KIRO_PORTS, origins = KIRO_AWS_ORIGINS,
                callbackKind = ManagedCallbackKind.KIRO_AWS,
            ),
        ),
        BuiltinEntry(
            "trae", 0L,
            ManagedLoopbackProfile(
                id = "trae.pkce.v1", host = "127.0.0.1", path = "/authorize",
                ports = listOf(0), origins = listOf("https://www.trae.cn"),
                callbackKind = ManagedCallbackKind.TRAE_CODE,
            ),
        ),
    )

    private fun approvedBuiltin(provider: String, method: Long, id: String): ManagedLoopbackProfile? =
        BUILTIN_ENTRIES.firstOrNull { it.provider == provider && it.method == method && it.profile.id == id }?.profile

    // ------------------------------------------------------------------ parsing

    fun parse(json: JsonObject): ManagedLoginParseResult {
        val errors = mutableListOf<String>()
        for (key in json.keys) {
            if (key !in DECLARATION_FIELDS) errors += "managed_login: unknown field '$key'"
        }
        val methods: List<Long> = when (val el = json["methods"]) {
            null -> {
                errors += "managed_login.methods: missing required field"
                emptyList()
            }
            else -> parseUIntArray(el, "managed_login.methods", 0L, Long.MAX_VALUE, errors)
        }
        val loopback = when (val el = json["loopback_profiles"]) {
            null -> emptyList()
            else -> parseStringArray(el, "managed_login.loopback_profiles", errors)
        }
        val authOrigins = when (val el = json["authorization_origins"]) {
            null -> emptyList()
            else -> parseStringArray(el, "managed_login.authorization_origins", errors)
        }
        val customs = when (val el = json["custom_loopback_profiles"]) {
            null -> emptyList()
            else -> {
                val array = el as? JsonArray
                if (array == null) {
                    errors += "managed_login.custom_loopback_profiles: expected array"
                    emptyList()
                } else {
                    array.mapIndexedNotNull { index, item -> parseCustom(item, index, errors) }
                }
            }
        }
        if (errors.isNotEmpty()) return ManagedLoginParseResult.Failure(errors.toList())
        return ManagedLoginParseResult.Success(
            ManagedLoginDeclaration(
                methods = methods,
                loopbackProfiles = loopback,
                customLoopbackProfiles = customs,
                authorizationOrigins = authOrigins,
            ),
        )
    }

    /** Parses but does NOT validate; returns null for absent or malformed input. */
    fun parseOrNull(json: JsonObject?): ManagedLoginDeclaration? =
        json?.let { (parse(it) as? ManagedLoginParseResult.Success)?.declaration }

    private fun parseCustom(el: JsonElement, index: Int, errors: MutableList<String>): CustomLoopbackProfile? {
        val path = "managed_login.custom_loopback_profiles[$index]"
        val obj = el as? JsonObject
        if (obj == null) {
            errors += "$path: expected object"
            return null
        }
        for (key in obj.keys) {
            if (key !in CUSTOM_FIELDS) errors += "$path: unknown field '$key'"
        }
        val before = errors.size
        val id = parseRequiredString(obj, "id", "$path.id", errors)
        val method = parseRequiredUInt(obj, "method", "$path.method", 0L, Long.MAX_VALUE, errors)
        val host = parseRequiredString(obj, "host", "$path.host", errors)
        val customPath = parseRequiredString(obj, "path", "$path.path", errors)
        val ports: List<Int> = when (val el = obj["ports"]) {
            null -> {
                errors += "$path.ports: missing required field"
                emptyList()
            }
            else -> parseUIntArray(el, "$path.ports", 0L, 65535L, errors).map { it.toInt() }
        }
        val origins: List<String> = when (val el = obj["authorization_origins"]) {
            null -> {
                errors += "$path.authorization_origins: missing required field"
                emptyList()
            }
            else -> parseStringArray(el, "$path.authorization_origins", errors)
        }
        val callbackMethod = when (val el = obj["callback_method"]) {
            null -> CallbackMethod.GET
            else -> {
                val raw = parseRequiredString(el, "callback_method", "$path.callback_method", errors)
                if (raw == null) CallbackMethod.GET
                else CallbackMethod.fromWire(raw) ?: run {
                    errors += "$path.callback_method: expected \"get\" or \"post_form\""
                    CallbackMethod.GET
                }
            }
        }
        val requireState = parseOptionalBool(obj, "require_state", true, "$path.require_state", errors)
        val stateParam = parseOptionalString(obj, "state_param", "$path.state_param", errors)
        val codeParam = parseOptionalString(obj, "code_param", "$path.code_param", errors)
        val redirectInQuery = parseOptionalBool(obj, "redirect_in_query", true, "$path.redirect_in_query", errors)
        val redirectParam = parseOptionalString(obj, "redirect_param", "$path.redirect_param", errors)
        val allowPoll = parseOptionalBool(obj, "allow_poll_completion", false, "$path.allow_poll_completion", errors)
        if (errors.size != before || id == null || method == null || host == null || customPath == null) return null
        return CustomLoopbackProfile(
            id = id,
            method = method,
            host = host,
            path = customPath,
            ports = ports,
            authorizationOrigins = origins,
            callbackMethod = callbackMethod,
            requireState = requireState,
            stateParam = stateParam,
            codeParam = codeParam,
            redirectInQuery = redirectInQuery,
            redirectParam = redirectParam,
            allowPollCompletion = allowPoll,
        )
    }

    private fun parseUIntArray(
        el: JsonElement,
        path: String,
        min: Long,
        max: Long,
        errors: MutableList<String>,
    ): List<Long> {
        val array = el as? JsonArray
        if (array == null) {
            errors += "$path: expected array of integers"
            return emptyList()
        }
        val out = mutableListOf<Long>()
        for ((i, item) in array.withIndex()) {
            val value = parseUInt(item, "$path[$i]", min, max, errors)
            if (value != null) out += value
        }
        return out
    }

    private fun parseRequiredUInt(
        obj: JsonObject,
        key: String,
        path: String,
        min: Long,
        max: Long,
        errors: MutableList<String>,
    ): Long? {
        val el = obj[key]
        if (el == null) {
            errors += "$path: missing required field"
            return null
        }
        return parseUInt(el, path, min, max, errors)
    }

    private fun parseUInt(el: JsonElement, path: String, min: Long, max: Long, errors: MutableList<String>): Long? {
        if (el is JsonNull || el !is JsonPrimitive || el.isString) {
            errors += "$path: expected integer"
            return null
        }
        val text = el.content
        if (!INTEGER_PATTERN.matches(text)) {
            errors += "$path: expected integer"
            return null
        }
        val value = text.toLongOrNull()
        if (value == null || value < min || value > max) {
            errors += "$path: integer out of range"
            return null
        }
        return value
    }

    private fun parseStringArray(el: JsonElement, path: String, errors: MutableList<String>): List<String> {
        val array = el as? JsonArray
        if (array == null) {
            errors += "$path: expected array of strings"
            return emptyList()
        }
        val out = mutableListOf<String>()
        for ((i, item) in array.withIndex()) {
            val value = parseRequiredString(item, "[$i]", "$path[$i]", errors)
            if (value != null) out += value
        }
        return out
    }

    private fun parseRequiredString(
        el: JsonElement,
        key: String,
        path: String,
        errors: MutableList<String>,
    ): String? {
        if (el is JsonNull || el !is JsonPrimitive || !el.isString) {
            errors += "$path: expected string"
            return null
        }
        return el.content
    }

    private fun parseRequiredString(obj: JsonObject, key: String, path: String, errors: MutableList<String>): String? {
        val el = obj[key]
        if (el == null) {
            errors += "$path: missing required field"
            return null
        }
        return parseRequiredString(el, key, path, errors)
    }

    private fun parseOptionalString(obj: JsonObject, key: String, path: String, errors: MutableList<String>): String? {
        if (!obj.containsKey(key)) return null
        val el = obj[key]
        if (el == null || el is JsonNull) return null
        return parseRequiredString(el, key, path, errors)
    }

    private fun parseOptionalBool(
        obj: JsonObject,
        key: String,
        default: Boolean,
        path: String,
        errors: MutableList<String>,
    ): Boolean {
        if (!obj.containsKey(key)) return default
        val el = obj[key]
        if (el is JsonNull || el !is JsonPrimitive || el.isString) {
            errors += "$path: expected boolean"
            return default
        }
        return when (el.content) {
            "true" -> true
            "false" -> false
            else -> {
                errors += "$path: expected boolean"
                default
            }
        }
    }

    // ---------------------------------------------------------------- validation

    /** Profile-constraint validation; messages match upstream `Declaration::validate`. */
    fun validate(declaration: ManagedLoginDeclaration, provider: String): List<String> {
        val errors = mutableListOf<String>()
        val methods = declaration.methods
        if (methods.isEmpty() || methods.size > MAX_METHODS
            || methods.any { it < 0 || it > MAX_METHOD_INDEX }
            || methods.toSet().size != methods.size
            || declaration.loopbackProfiles.size > MAX_LOOPBACK_PROFILES
            || declaration.customLoopbackProfiles.size > MAX_CUSTOM_LOOPBACK_PROFILES
            || declaration.authorizationOrigins.size > MAX_AUTHORIZATION_ORIGINS
        ) return listOf("托管登录权限声明无效")

        val approvedOrigins = mutableSetOf<String>()
        val seenProfiles = mutableSetOf<String>()
        for (id in declaration.loopbackProfiles) {
            if (!seenProfiles.add(id)) {
                errors += "托管登录回调配置重复"
                continue
            }
            val builtin = methods.firstNotNullOfOrNull { method -> approvedBuiltin(provider, method, id) }
            if (builtin == null) {
                errors += "托管登录回调配置尚未获主程序批准"
            } else {
                approvedOrigins += builtin.origins
            }
        }
        for (custom in declaration.customLoopbackProfiles) {
            if (!isValidCustomProfileId(custom.id) || !seenProfiles.add(custom.id)) {
                errors += "自定义本地回调配置标识无效或重复"
                continue
            }
            if (custom.method !in methods) {
                errors += "自定义本地回调配置必须绑定已声明的登录方式索引"
            }
            if ((custom.host != "127.0.0.1" && custom.host != "localhost") || !isValidCustomPath(custom.path)) {
                errors += "自定义本地回调仅允许 127.0.0.1 或 localhost 及规范路径"
            }
            if (custom.ports.isEmpty() || custom.ports.size > MAX_CUSTOM_PORTS) {
                errors += "自定义本地回调端口列表数量无效（1–$MAX_CUSTOM_PORTS 个）"
            } else {
                val seenPorts = mutableSetOf<Int>()
                for (port in custom.ports) {
                    if ((port != 0 && (port < 1024 || port > 65535)) || !seenPorts.add(port)) {
                        errors += "自定义本地回调端口仅允许 0（随机高位端口）或 1024–65535 且不可重复"
                        break
                    }
                }
            }
            if (custom.authorizationOrigins.isEmpty() || custom.authorizationOrigins.size > MAX_AUTHORIZATION_ORIGINS) {
                errors += "自定义本地回调必须声明 1–$MAX_AUTHORIZATION_ORIGINS 个精确 HTTPS 授权来源"
            }
            for (origin in custom.authorizationOrigins) {
                if (!isValidPublicHttpsOrigin(origin)) {
                    errors += "自定义本地回调的授权来源必须是公网精确 HTTPS 来源"
                } else {
                    approvedOrigins += origin
                }
            }
            if (!custom.requireState) {
                if (custom.stateParam != null) {
                    errors += "自定义本地回调关闭 state 校验时不能同时声明 state_param"
                }
                if (custom.ports != listOf(0)) {
                    errors += "自定义本地回调关闭 state 校验时必须仅使用随机本机端口（ports: [0]）"
                }
            }
            val stateParam = custom.stateParam ?: "state"
            if (custom.requireState && (!isValidParamName(stateParam) || stateParam == "error")) {
                errors += "自定义本地回调的 state_param 无效"
            }
            val codeParam = custom.codeParam ?: "code"
            if (!isValidParamName(codeParam) || codeParam == "error") {
                errors += "自定义本地回调的 code_param 无效"
            }
            if (custom.requireState && codeParam == stateParam) {
                errors += "自定义本地回调的 code_param 与 state_param 不能同名"
            }
            if (!custom.redirectInQuery && custom.redirectParam != null) {
                errors += "自定义本地回调关闭查询串回调地址校验时不能同时声明 redirect_param"
            }
            if (custom.redirectInQuery) {
                val redirectParam = custom.redirectParam ?: "redirect_uri"
                if (!isValidParamName(redirectParam)) {
                    errors += "自定义本地回调的 redirect_param 无效"
                }
                if (custom.requireState && redirectParam == stateParam) {
                    errors += "自定义本地回调的 redirect_param 与 state_param 不能同名"
                }
            }
        }
        val seenOrigins = mutableSetOf<String>()
        for (origin in declaration.authorizationOrigins) {
            val parsed = parseOriginUrl(origin)
            if (parsed == null) {
                errors += "托管授权页来源格式无效"
                continue
            }
            val exact = parsed.scheme == "https" && !parsed.hasUserinfo && !parsed.hasQuery && !parsed.hasFragment
                && (parsed.explicitPort == null || parsed.explicitPort == 443)
                && (parsed.path.isEmpty() || parsed.path == "/")
                && parsed.canonicalOrigin == origin
            if (!exact || origin !in approvedOrigins || !seenOrigins.add(origin)) {
                errors += "托管授权页必须使用主程序批准的精确 HTTPS 来源"
            }
        }
        return errors
    }

    /** Parse + validate; convenience for callers that hold the raw `managed_login` object. */
    fun validate(json: JsonObject, provider: String): ManagedLoginValidation = when (val parsed = parse(json)) {
        is ManagedLoginParseResult.Failure -> ManagedLoginValidation(null, parsed.errors)
        is ManagedLoginParseResult.Success -> ManagedLoginValidation(parsed.declaration, validate(parsed.declaration, provider))
    }

    /**
     * Manifest-level checks from upstream `manifest.rs:246-256`:
     * `login.managed.v1` must be declared iff `managed_login` exists, and any
     * loopback profile (built-in or custom) requires `login.loopback.v1`.
     * Upstream manifest capability dependencies are enforced as well:
     * `login.managed.v1` requires `login.forms.v1` and `state.v1`, while
     * `login.loopback.v1` requires `login.managed.v1`.
     */
    fun validateManifest(
        json: JsonObject?,
        provider: String,
        requires: Collection<String>,
    ): ManagedLoginValidation {
        val errors = mutableListOf<String>()
        var declaration: ManagedLoginDeclaration? = null
        if (json != null) {
            when (val parsed = parse(json)) {
                is ManagedLoginParseResult.Failure -> errors += parsed.errors
                is ManagedLoginParseResult.Success -> {
                    declaration = parsed.declaration
                    errors += validate(parsed.declaration, provider)
                }
            }
        }
        val requiresManaged = "login.managed.v1" in requires
        if (requiresManaged != (json != null)) {
            errors += "托管登录必须同时声明能力和受控登录方式"
        }
        val decl = declaration
        if (decl != null && (decl.loopbackProfiles.isNotEmpty() || decl.customLoopbackProfiles.isNotEmpty())
            && "login.loopback.v1" !in requires
        ) {
            errors += "托管回调配置缺少 loopback 能力"
        }
        for ((capability, dependencies) in CAPABILITY_DEPENDENCIES) {
            if (capability in requires && dependencies.any { it !in requires }) {
                errors += "Wasm 能力 $capability 缺少依赖声明"
            }
        }
        return ManagedLoginValidation(declaration, errors)
    }

    // ------------------------------------------------------------ profile binding

    /**
     * Resolves `(provider, method, id)` to an effective profile; mirrors upstream
     * `Declaration::profile`. Built-ins need every required origin approved at top level
     * (Kiro AWS only needs the first two AWS origins there); custom profiles require all
     * of their origins approved when the top-level list is non-empty.
     */
    fun profile(
        declaration: ManagedLoginDeclaration,
        provider: String,
        method: Long,
        id: String,
    ): ManagedLoopbackProfile? {
        if (method !in declaration.methods) return null
        val top = declaration.authorizationOrigins
        if (declaration.loopbackProfiles.any { it == id }) {
            val builtin = approvedBuiltin(provider, method, id) ?: return null
            val requiredOk = if (builtin.callbackKind == ManagedCallbackKind.KIRO_AWS) {
                KIRO_AWS_ORIGINS.take(2).all { origin -> top.any { it == origin } }
            } else {
                builtin.origins.all { origin -> top.any { it == origin } }
            }
            if (!requiredOk) return null
            return builtin.copy(ports = builtin.ports.toList(), origins = builtin.origins.toList())
        }
        val custom = declaration.customLoopbackProfiles.firstOrNull { it.id == id && it.method == method } ?: return null
        val requiredOk = top.isEmpty() || custom.authorizationOrigins.all { origin -> top.any { it == origin } }
        if (!requiredOk) return null
        return ManagedLoopbackProfile(
            id = custom.id,
            host = custom.host,
            path = custom.path,
            ports = custom.ports.toList(),
            origins = custom.authorizationOrigins.toList(),
            callbackKind = ManagedCallbackKind.GENERIC_OAUTH_CODE,
            generic = custom.rule(),
        )
    }

    /** Effective authorization origins for one login method, in declaration order, deduped. */
    fun origins(declaration: ManagedLoginDeclaration, provider: String, method: Long): List<String> {
        val result = mutableListOf<String>()
        for (id in declaration.loopbackProfiles) {
            val profile = profile(declaration, provider, method, id) ?: continue
            for (origin in profile.origins) {
                if (declaration.authorizationOrigins.any { it == origin } && result.none { it == origin }) result += origin
            }
        }
        for (custom in declaration.customLoopbackProfiles) {
            if (custom.method != method) continue
            val profile = profile(declaration, provider, method, custom.id) ?: continue
            for (origin in profile.origins) {
                if ((declaration.authorizationOrigins.isEmpty() || declaration.authorizationOrigins.any { it == origin })
                    && result.none { it == origin }
                ) result += origin
            }
        }
        return result
    }

    /**
     * Mirrors `wasm::uses_legacy_loopback_profile`. An absent declaration returns
     * true, matching upstream's null-host fallback. A caller that knows the host
     * is present can pass a non-null declaration.
     */
    fun usesLegacyLoopbackProfile(
        declaration: ManagedLoginDeclaration?,
        legacyProfileIds: Collection<String> = LEGACY_BUILTIN_PROFILE_IDS,
    ): Boolean = declaration == null || declaration.loopbackProfiles.any { it in legacyProfileIds }

    // -------------------------------------------------------------- origin / id rules

    /** Exact-match block on 6 legacy built-in IDs; other `vendor.*` IDs are allowed. */
    fun isValidCustomProfileId(id: String): Boolean {
        if (id.isEmpty() || id.length > MAX_CUSTOM_ID_LENGTH) return false
        if (id[0] !in 'a'..'z') return false
        if (!id.all { it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '_' || it == '-' }) return false
        return id !in LEGACY_BUILTIN_PROFILE_IDS
    }

    fun isValidCustomPath(path: String): Boolean {
        if (!path.startsWith('/')) return false
        if (path.length > MAX_CUSTOM_PATH_LENGTH) return false
        if (path.contains("//")) return false
        if (!path.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "/-._~" }) return false
        if (path == "/") return true
        return path.substring(1).split('/').all { it.isNotEmpty() && it != "." && it != ".." }
    }

    fun isValidParamName(name: String): Boolean {
        if (name.isEmpty() || name.length > MAX_PARAM_NAME_LENGTH) return false
        if (!name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' || it == '.' }) return false
        return name != "__proto__" && name != "prototype" && name != "constructor"
    }

    /**
     * Normalizes an HTTPS URL to its canonical origin (`https://<lowercase-host>`):
     * scheme case, host case, default `:443` and any path/query are dropped.
     * Returns null for non-HTTPS, non-443, userinfo or malformed input.
     */
    fun normalizeHttpsOrigin(raw: String): String? {
        val parsed = parseOriginUrl(raw) ?: return null
        if (parsed.scheme != "https" || parsed.hasUserinfo) return null
        if (parsed.explicitPort != null && parsed.explicitPort != 443) return null
        return "https://${parsed.host}"
    }

    /** Exact canonical HTTPS origin (no trailing slash, no explicit :443, lowercase host). */
    fun isExactHttpsOrigin(origin: String): Boolean {
        val parsed = parseOriginUrl(origin) ?: return false
        return isExactParsed(parsed, origin)
    }

    /** Upstream `valid_public_https_origin`: exact canonical HTTPS + public-looking host. */
    fun isValidPublicHttpsOrigin(origin: String): Boolean {
        val parsed = parseOriginUrl(origin) ?: return false
        if (!isExactParsed(parsed, origin)) return false
        return isPublicHost(parsed.host, parsed.isIpLiteral)
    }

    private fun isExactParsed(parsed: ParsedOriginUrl, raw: String): Boolean {
        if (parsed.scheme != "https") return false
        if (parsed.explicitPort != null && parsed.explicitPort != 443) return false
        if (parsed.hasUserinfo || parsed.hasQuery || parsed.hasFragment) return false
        if (parsed.path.isNotEmpty() && parsed.path != "/") return false
        return parsed.canonicalOrigin == raw
    }

    private fun isPublicHost(host: String, isIpLiteral: Boolean): Boolean {
        if (isIpLiteral) return false
        val h = host.lowercase()
        if (h == "localhost") return false
        if (h.endsWith(".localhost") || h.endsWith(".local") || h.endsWith(".internal") || h.endsWith(".home.arpa")) return false
        if (!h.contains('.')) return false
        return true
    }

    // ------------------------------------------------------------- origin parser

    private data class ParsedOriginUrl(
        val scheme: String,
        val host: String,
        val isIpLiteral: Boolean,
        val explicitPort: Int?,
        val path: String,
        val hasQuery: Boolean,
        val hasFragment: Boolean,
        val hasUserinfo: Boolean,
        val canonicalOrigin: String?,
    )

    private fun parseOriginUrl(raw: String): ParsedOriginUrl? {
        if (raw.isEmpty()) return null
        if (raw.any { it.code !in 0x21..0x7E }) return null // ASCII printable, no whitespace/unicode
        val schemeEnd = raw.indexOf("://")
        if (schemeEnd <= 0) return null
        val schemeRaw = raw.substring(0, schemeEnd)
        if (!SCHEME_PATTERN.matches(schemeRaw)) return null
        val scheme = schemeRaw.lowercase()
        var rest = raw.substring(schemeEnd + 3)
        val authEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, authEnd)
        rest = rest.substring(authEnd)
        if (authority.isEmpty()) return null

        var path = ""
        var hasQuery = false
        var hasFragment = false
        if (rest.startsWith("/")) {
            val q = rest.indexOf('?')
            val h = rest.indexOf('#')
            val pathEnd = listOf(q, h).filter { it >= 0 }.minOrNull() ?: rest.length
            path = rest.substring(0, pathEnd)
            rest = rest.substring(pathEnd)
        }
        if (rest.startsWith("?")) {
            hasQuery = true
            val afterQuery = rest.substring(1)
            hasFragment = afterQuery.contains('#') || rest.indexOf('#') >= 0
            rest = ""
        } else if (rest.startsWith("#")) {
            hasFragment = true
            rest = ""
        }
        if (rest.isNotEmpty()) return null
        if (path.any { it == '?' || it == '#' }) return null

        var hasUserinfo = false
        var hostport = authority
        val at = authority.lastIndexOf('@')
        if (at >= 0) {
            hasUserinfo = true
            hostport = authority.substring(at + 1)
            if (hostport.isEmpty()) return null
        }

        var host: String
        var explicitPort: Int? = null
        var isIpv6 = false
        if (hostport.startsWith("[")) {
            val close = hostport.indexOf(']')
            if (close < 0) return null
            val inner = hostport.substring(1, close)
            if (inner.isEmpty() || !inner.contains(':') || !IPV6_CHARS.matches(inner)) return null
            host = "[" + inner.lowercase() + "]"
            isIpv6 = true
            val tail = hostport.substring(close + 1)
            if (tail.isNotEmpty()) {
                if (!tail.startsWith(":")) return null
                val portString = tail.substring(1)
                explicitPort = if (portString.isEmpty()) 443 else parsePort(portString) ?: return null
            }
        } else {
            val colonCount = hostport.count { it == ':' }
            if (colonCount > 1) return null
            val h: String
            if (colonCount == 1) {
                val idx = hostport.indexOf(':')
                h = hostport.substring(0, idx)
                val portString = hostport.substring(idx + 1)
                explicitPort = if (portString.isEmpty()) 443 else parsePort(portString) ?: return null
            } else {
                h = hostport
            }
            if (h.isEmpty()) return null
            host = h.lowercase()
            if (!host.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' || it == '.' }) return null
            // url 2.5.8 rejects a numeric final label unless the whole host parses as IPv4.
            if (endsInNumber(host) && !isValidIpv4Literal(host)) return null
            // Intentional hardening vs url 2.5.8: reject trailing dots, edge hyphens and >63-byte labels.
            if (host.startsWith(".") || host.endsWith(".") || host.contains("..")) return null
            for (label in host.split('.')) {
                if (label.isEmpty() || label.length > 63) return null
                if (label.startsWith("-") || label.endsWith("-")) return null
            }
        }
        val isIpLiteral = isIpv6 || (!isIpv6 && isValidIpv4Literal(host))
        val canonicalPort = if (explicitPort == null || explicitPort == 443) "" else ":$explicitPort"
        val canonical = if (scheme == "https") "https://$host$canonicalPort" else null
        return ParsedOriginUrl(
            scheme = scheme,
            host = host,
            isIpLiteral = isIpLiteral,
            explicitPort = explicitPort,
            path = path,
            hasQuery = hasQuery,
            hasFragment = hasFragment,
            hasUserinfo = hasUserinfo,
            canonicalOrigin = canonical,
        )
    }

    private fun parsePort(text: String): Int? {
        if (text.isEmpty() || !INTEGER_PATTERN.matches(text)) return null
        val value = text.toIntOrNull() ?: return null
        if (value !in 0..65535) return null
        return value
    }

    /** True when the final label is decimal or 0x-hex, i.e. url's `ends_in_a_number`. */
    private fun endsInNumber(host: String): Boolean {
        val last = host.substringAfterLast('.')
        if (last.isEmpty()) return false
        if (last.all { it in '0'..'9' }) return true
        return last.startsWith("0x") && last.length > 2 &&
            last.substring(2).all { it in '0'..'9' || it in 'a'..'f' }
    }

    /**
     * Strict IPv4 parser matching url's `parse_ipv4addr` acceptance for the
     * shorthand/hex forms we accept (the host was already lowercased).
     */
    private fun isValidIpv4Literal(host: String): Boolean {
        val parts = host.split('.')
        if (parts.isEmpty() || parts.size > 4) return false
        val values = LongArray(parts.size)
        for ((index, part) in parts.withIndex()) {
            values[index] = parseIpv4Number(part) ?: return false
        }
        if (values.size == 4) return values.all { it <= 255 }
        for (index in 0 until values.lastIndex) {
            if (values[index] > 255) return false
        }
        val maxLast = when (values.size) {
            1 -> 0xFFFF_FFFFL
            2 -> 0x00FF_FFFFL
            3 -> 0x0000_FFFFL
            else -> 0L
        }
        return values.last() <= maxLast
    }

    /** Rust/url syntax: 0x hex, leading-0 octal, otherwise decimal. */
    private fun parseIpv4Number(part: String): Long? {
        if (part.isEmpty()) return null
        return try {
            when {
                part.startsWith("0x") && part.length > 2 ->
                    part.substring(2).toLongOrNull(16)
                part.length > 1 && part.startsWith("0") ->
                    part.substring(1).toLongOrNull(8)
                else -> part.toLongOrNull(10)
            }
        } catch (_: NumberFormatException) {
            null
        }
    }
}
