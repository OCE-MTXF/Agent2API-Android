package com.agent2api.core.security

/**
 * 管理面（`/api/…`、`/auth/…`）鉴权判定的纯 Kotlin 内核 —— v3.7.7 P1-3 暂存移植。
 *
 * 逐条对齐上游 `desktop-tauri/src-tauri/server/src/server/http.rs`：
 *  - `is_management_path` :1652-1654（`/api/` 或 `/auth/` 前缀）；
 *  - `is_high_risk_management_path` :1657-1669（7 个精确路径 + ip-whitelist/ip-blacklist 子路径）；
 *  - `ManagementAuthDecision` :1672-1682；
 *  - `check_management_auth` :1684-1762（完整优先级）；
 *  - `require_api_key` 尾部对 decision 的消费 :1879-1916（403 payload / 401 登录 / 401 未授权）；
 *  - 4 个错误 code/文案 :1706、:1712、:1718；401 文案见 `errors.rs` :360-425；
 *  - 配置 `allowApiKeyManagement`（默认 false）：`config/types.rs` :168、
 *    `config/load.rs` :226-227、`config/runtime.rs` :260-261、`config/settings_ops.rs` :118-124；
 *  - 环境变量覆写：`config/parse.rs` :79-95（`AGENT2API_ALLOW_API_KEY_MANAGEMENT`：`1`/`true` -> true，
 *    `0`/`false` -> false，其余或未设置 -> 未覆写）、`config/accessors.rs` :34-53（env 优先于持久化）。
 *
 * 纯 Kotlin：无 I/O、无 Android、无序列化依赖、不读系统时钟与环境变量。所有输入（包括 path、
 * 会话是否有效、Key 是否有效/受限、环境变量原始文本）都由调用方显式传入，同一输入恒得同一结果。
 *
 * ── 输入建模（[ManagementAuthInput]）────────────────────────────────────
 * 上游 `check_management_auth` 从 `HeaderMap` 现算的四个事实在纯层被拆成显式布尔：
 *  - `panelAuthEnabled` ← [access.rs `panel_auth_enabled()`]；
 *  - `panelGate` ← [access.rs `panel_gate()`]（headless 未注册闸门；桌面壳恒 false）；
 *  - `panelSessionPresent` ← `session_valid(headers)`；
 *  - `localSession` ← `local_session_valid(headers)`（本机桌面壳会话）；
 *  - `apiKeyPresent` / `apiKeyValid` ← `model_access::authenticate(headers, "").ok()`：
 *    present 仅表示「带了凭据」，valid 才等价上游 `Some(ModelAccess)`；判定只看 valid，
 *    present 用于接线层诊断（例如把 401 区分成「没带」与「带了但无效」）；
 *  - `restrictedKey` ← `access.scope.is_restricted()`；仅在 `apiKeyValid = true` 时生效；
 *  - `allowApiKeyManagement` ← 生效开关（env 覆写优先，其次持久化，默认 false），
 *    可用 [managementAuthEffectiveAllowApiKeyManagement] 计算；
 *  - `activeKeysEmpty` ← `config.current().active_api_keys().is_empty()`；
 *  - `isModelEndpoint` ← `api::model_access::is_model_endpoint(path)`，默认按 [managementAuthIsModelEndpoint]
 *    从 path 推导，也允许调用方显式覆盖（上游是在函数内按 path 现算的）。
 *
 * ── 判定优先级（与上游 :1696-1761 逐分支一致）─────────────────────────
 * 1. `panelAuthEnabled && isManagementPath`：
 *    a. 有面板会话 -> [ManagementAuthDecision.AllowSession]（不再看 Key / 高危）；
 *    b. 有效 Key：模型端点 -> AllowApiKey（**先于**受限/开关/高危判定，故受限 Key 在模型端点放行）；
 *       受限 Key -> 403 `management_access_denied`；
 *       开关关 -> 403 `api_key_management_disabled`；
 *       高危路径 -> 403 `admin_session_required`；
 *       否则 -> AllowApiKey；
 *    c. 其余（无会话、无有效 Key，包括带了无效 Key） -> 401 `panel_login_required`。
 * 2. `!panelAuthEnabled && panelGate && isManagementPath`（headless 未注册闸门）：
 *    a. 本机会话 -> AllowSession；
 *    b. 有效 Key：非模型端点且受限 -> 403 `management_access_denied`；否则 AllowApiKey
 *       （此分支**不看** `allowApiKeyManagement` 与高危路径，与上游一致）；
 *    c. 其余 -> 401 `panel_login_required`。
 * 3. 其余路径（含非管理路径、panelAuth 关闭且无闸门）：
 *    a. 有面板会话 -> AllowSession；
 *    b. 有效 Key 且受限且非模型端点 -> 403 `management_access_denied`；
 *    c. 活跃 Key 集合为空 -> AllowAnonymous（**即使带了无效 Key**）；
 *    d. 有效 Key -> AllowApiKey；
 *    e. 其余 -> 401 `invalid_api_key`（文案 "Unauthorized: invalid or missing API key"）。
 *
 * ── 移植边界（由接线层负责，本文件不实现）──────────────────────────────
 *  - session cookie / refresh 校验、`has_live_refresh` 与清 cookie 头（`errors.rs` :391-425）；
 *  - Key 的解析、解密、过期/停用校验（`api/model_access.rs::authenticate`）；
 *  - 响应序列化与 401 的 `Set-Cookie`：本文件只给出 status / type / code / message 与有序 body 字段；
 *  - 中间件顺序（IP 黑名单 -> IP 白名单 -> require_api_key）、SSE `panel_events::authorized`
 *    对 decision 的三类 Allow 归一（见报告 §7）。
 */

/** 环境变量名：`AGENT2API_ALLOW_API_KEY_MANAGEMENT`（`config/parse.rs` :83）。 */
const val MANAGEMENT_AUTH_ENV_ALLOW_API_KEY_MANAGEMENT: String = "AGENT2API_ALLOW_API_KEY_MANAGEMENT"

/** `allowApiKeyManagement` 持久化默认值：false（`config/types.rs` :168、`config/load.rs` :226-227）。 */
const val MANAGEMENT_AUTH_DEFAULT_ALLOW_API_KEY_MANAGEMENT: Boolean = false

const val MANAGEMENT_AUTH_STATUS_UNAUTHORIZED: Int = 401
const val MANAGEMENT_AUTH_STATUS_FORBIDDEN: Int = 403

const val MANAGEMENT_AUTH_CODE_MANAGEMENT_ACCESS_DENIED: String = "management_access_denied"
const val MANAGEMENT_AUTH_CODE_API_KEY_MANAGEMENT_DISABLED: String = "api_key_management_disabled"
const val MANAGEMENT_AUTH_CODE_ADMIN_SESSION_REQUIRED: String = "admin_session_required"

/** 403 走 `GatewayError::with_status(403, ...).with_code(...)`，其 `error_type()` 为 `invalid_request_error`。 */
const val MANAGEMENT_AUTH_ERROR_TYPE_INVALID_REQUEST: String = "invalid_request_error"

/** 401 登录缺失手写 body 的 type（`errors.rs` :391-400）。 */
const val MANAGEMENT_AUTH_ERROR_TYPE_PANEL_LOGIN_REQUIRED: String = "panel_login_required"

/** 401 未授权手写 body 的 type（`errors.rs` :360-370；**不是** `authentication_error`）。 */
const val MANAGEMENT_AUTH_ERROR_TYPE_INVALID_API_KEY: String = "invalid_api_key"

const val MANAGEMENT_AUTH_MESSAGE_MANAGEMENT_ACCESS_DENIED: String =
    "受限 API Key 不能访问管理接口，请使用管理员会话登录"

const val MANAGEMENT_AUTH_MESSAGE_API_KEY_MANAGEMENT_DISABLED: String =
    "已启用管理员登录且未允许 API Key 访问管理接口，请使用管理员账号登录，或在「设置 → 安全 → 管理接口访问控制」中开启"

const val MANAGEMENT_AUTH_MESSAGE_ADMIN_SESSION_REQUIRED: String =
    "此安全敏感设置仅允许管理员会话操作，请使用管理员账号登录"

const val MANAGEMENT_AUTH_MESSAGE_PANEL_LOGIN_REQUIRED: String = "请先登录管理面板"

const val MANAGEMENT_AUTH_MESSAGE_UNAUTHORIZED: String = "Unauthorized: invalid or missing API key"

/**
 * 管理面路径判定：覆盖全部 `/api/…` 与 `/auth/…`（上游 `is_management_path`，http.rs :1652-1654）。
 *
 * 只做前缀判断，不做归一：`/api`、`/auth`（无尾斜杠）、`/API/x`、带 query 的字符串都不会被
 * 当作管理路径。调用方必须传 `request.uri().path()`（不含 query），与上游一致。
 */
fun managementAuthIsManagementPath(path: String): Boolean =
    path.startsWith("/api/") || path.startsWith("/auth/")

/**
 * 高危管理路径：即使 `allowApiKeyManagement = true` 也硬性要求管理员会话
 * （上游 `is_high_risk_management_path`，http.rs :1657-1669）。
 *
 * 精确匹配：`/api/panel/change-password`、`/api/panel/change-username`、
 * `/api/panel/api-key-management`、`/api/panel/oauth/settings`、`/api/panel/oauth/bind-url`、
 * `/api/panel/ip-whitelist`、`/api/panel/ip-blacklist`；前缀匹配：
 * `/api/panel/ip-whitelist/`、`/api/panel/ip-blacklist/`。
 * 注意 `matches!` 是精确比较：`/api/panel/change-password/`（尾斜杠）**不**算高危。
 */
fun managementAuthIsHighRiskManagementPath(path: String): Boolean =
    when (path) {
        "/api/panel/change-password",
        "/api/panel/change-username",
        "/api/panel/api-key-management",
        "/api/panel/oauth/settings",
        "/api/panel/oauth/bind-url",
        "/api/panel/ip-whitelist",
        "/api/panel/ip-blacklist",
        -> true
        else -> path.startsWith("/api/panel/ip-whitelist/") || path.startsWith("/api/panel/ip-blacklist/")
    }

/**
 * 上游 `api::model_access::is_model_endpoint`（model_access.rs :17-25）的纯映射。
 *
 * 供 [ManagementAuthInput.isModelEndpoint] 默认值使用；接线层若已有同义函数可直接传显式值。
 * 判定顺序与上游一致：5 个精确端点、assistant session 标题后缀、web-search / skill / mcp 前缀。
 */
fun managementAuthIsModelEndpoint(path: String): Boolean =
    path == "/api/models/test" ||
        path == "/api/model-access/models" ||
        path == "/api/assistant/chat" ||
        path == "/api/assistant/images/generations" ||
        path == "/api/assistant/images/edits" ||
        path.removePrefix("/api/assistant/sessions/").let { tail ->
            path.startsWith("/api/assistant/sessions/") && tail.endsWith("/title")
        } ||
        path.startsWith("/api/web-search") ||
        path.startsWith("/skill/") ||
        path.startsWith("/mcp/")

/**
 * 解析 `AGENT2API_ALLOW_API_KEY_MANAGEMENT` 的原始文本（上游 `bool_override_from_env_text`，
 * `config/parse.rs` :89-95）：
 * `trim()` + ASCII 小写后，`1`/`true` -> `true`，`0`/`false` -> `false`，其余（含空串、`null`、
 * `on`/`yes`/`2`）-> `null`（表示**未覆写**，不是「关」）。
 */
fun managementAuthAllowApiKeyManagementEnvOverride(raw: String?): Boolean? =
    when (raw?.trim()?.lowercase()) {
        "1", "true" -> true
        "0", "false" -> false
        else -> null
    }

/**
 * 生效的 API Key 管理访问开关：环境变量覆写优先，其次持久化值（默认 false）
 * （上游 `config/accessors.rs` :50-53 `allow_api_key_management()`）。
 */
fun managementAuthEffectiveAllowApiKeyManagement(
    envOverride: Boolean?,
    persisted: Boolean = MANAGEMENT_AUTH_DEFAULT_ALLOW_API_KEY_MANAGEMENT,
): Boolean = envOverride ?: persisted

/** 判定结果类别（对应上游 `ManagementAuthDecision` 的 6 个变体，http.rs :1672-1682）。 */
enum class ManagementAuthDecisionKind {
    ALLOW_SESSION,
    ALLOW_API_KEY,
    ALLOW_ANONYMOUS,
    DENY_FORBIDDEN,
    DENY_LOGIN_REQUIRED,
    DENY_UNAUTHORIZED,
}

/**
 * 管理面鉴权判定结果。
 *
 * 每个拒绝结果自带上游的 HTTP 状态码、错误 `type`、可选业务 `code` 与文案；允许结果全部为
 * `statusCode = null`、`errorCode = null`。`responseBody()` 给出可直接序列化的有序 map：
 * 403 -> `{"error":{"message","type":"invalid_request_error","code"}}`；
 * 401 登录 -> `{"error":{"message":"请先登录管理面板","type":"panel_login_required"}}`；
 * 401 未授权 -> `{"error":{"message":"Unauthorized: invalid or missing API key","type":"invalid_api_key"}}`。
 */
sealed interface ManagementAuthDecision {
    val kind: ManagementAuthDecisionKind
    val isAllowed: Boolean

    /** 拒绝时的 HTTP 状态码；允许时为 null。 */
    val statusCode: Int?

    /** 拒绝时的业务 code（仅 403 三类）；401 手写 body 没有 code，故为 null。 */
    val errorCode: String?

    /** 拒绝时的错误 `type`。 */
    val errorType: String?

    /** 拒绝时的文案；允许时为 null。 */
    val message: String?

    /** 上游 `AllowSession`：面板会话（或 headless 本机会话）直接放行，不再看 Key。 */
    data object AllowSession : ManagementAuthDecision {
        override val kind: ManagementAuthDecisionKind = ManagementAuthDecisionKind.ALLOW_SESSION
        override val isAllowed: Boolean = true
        override val statusCode: Int? = null
        override val errorCode: String? = null
        override val errorType: String? = null
        override val message: String? = null
    }

    /** 上游 `AllowApiKey(access)`：有效网关 Key 放行；`restricted` 供接线层挂载 scope。 */
    data class AllowApiKey(val restricted: Boolean = false) : ManagementAuthDecision {
        override val kind: ManagementAuthDecisionKind = ManagementAuthDecisionKind.ALLOW_API_KEY
        override val isAllowed: Boolean = true
        override val statusCode: Int? = null
        override val errorCode: String? = null
        override val errorType: String? = null
        override val message: String? = null
    }

    /** 上游 `AllowAnonymous`：一个活跃 Key 都没有时，非管理路径匿名放行（写入 `source = "none"`）。 */
    data object AllowAnonymous : ManagementAuthDecision {
        override val kind: ManagementAuthDecisionKind = ManagementAuthDecisionKind.ALLOW_ANONYMOUS
        override val isAllowed: Boolean = true
        override val statusCode: Int? = null
        override val errorCode: String? = null
        override val errorType: String? = null
        override val message: String? = null
    }

    /** 上游 `DenyForbidden { code, message }`：403，`type = invalid_request_error`。 */
    data class DenyForbidden(val code: String, val reason: String) : ManagementAuthDecision {
        override val kind: ManagementAuthDecisionKind = ManagementAuthDecisionKind.DENY_FORBIDDEN
        override val isAllowed: Boolean = false
        override val statusCode: Int? = MANAGEMENT_AUTH_STATUS_FORBIDDEN
        override val errorCode: String? get() = code
        override val errorType: String? get() = MANAGEMENT_AUTH_ERROR_TYPE_INVALID_REQUEST
        override val message: String? get() = reason
    }

    /** 上游 `DenyLoginRequired`：401 `panel_login_required`「请先登录管理面板」。 */
    data object DenyLoginRequired : ManagementAuthDecision {
        override val kind: ManagementAuthDecisionKind = ManagementAuthDecisionKind.DENY_LOGIN_REQUIRED
        override val isAllowed: Boolean = false
        override val statusCode: Int? = MANAGEMENT_AUTH_STATUS_UNAUTHORIZED
        override val errorCode: String? = null
        override val errorType: String? = MANAGEMENT_AUTH_ERROR_TYPE_PANEL_LOGIN_REQUIRED
        override val message: String? = MANAGEMENT_AUTH_MESSAGE_PANEL_LOGIN_REQUIRED
    }

    /** 上游 `DenyUnauthorized`：401 `invalid_api_key`「Unauthorized: invalid or missing API key」。 */
    data object DenyUnauthorized : ManagementAuthDecision {
        override val kind: ManagementAuthDecisionKind = ManagementAuthDecisionKind.DENY_UNAUTHORIZED
        override val isAllowed: Boolean = false
        override val statusCode: Int? = MANAGEMENT_AUTH_STATUS_UNAUTHORIZED
        override val errorCode: String? = null
        override val errorType: String? = MANAGEMENT_AUTH_ERROR_TYPE_INVALID_API_KEY
        override val message: String? = MANAGEMENT_AUTH_MESSAGE_UNAUTHORIZED
    }
}

/**
 * 拒绝结果的 `error` 对象（字段顺序与上游 `GatewayError::payload` 一致：message -> type -> code）。
 * 允许时返回 null。
 */
fun managementAuthErrorBody(decision: ManagementAuthDecision): Map<String, String>? {
    if (decision.isAllowed) return null
    val body = LinkedHashMap<String, String>()
    decision.message?.let { body["message"] = it }
    decision.errorType?.let { body["type"] = it }
    decision.errorCode?.let { body["code"] = it }
    return body
}

/** 拒绝结果的完整响应 body（`{"error": {...}}`）；允许时返回 null。 */
fun managementAuthResponseBody(decision: ManagementAuthDecision): Map<String, Map<String, String>>? {
    val error = managementAuthErrorBody(decision) ?: return null
    return mapOf("error" to error)
}

/**
 * 管理面鉴权判定的全部输入。字段语义见文件头；[isModelEndpoint] 默认按 path 推导，
 * 但允许显式覆盖以复现上游在函数内现算的语义。
 */
data class ManagementAuthInput(
    /** 请求路径（`request.uri().path()`，不含 query）。 */
    val path: String,
    /** 管理员登录是否启用（`panel_auth_enabled()`）。 */
    val panelAuthEnabled: Boolean = false,
    /** headless「未注册 /api/… 全拒」闸门（`panel_gate()`）；桌面壳恒 false。 */
    val panelGate: Boolean = false,
    /** 是否带有效管理员面板会话（`session_valid(headers)`）。 */
    val panelSessionPresent: Boolean = false,
    /** 是否带本机桌面壳会话（`local_session_valid(headers)`）。 */
    val localSession: Boolean = false,
    /** 是否呈现了任一 Key 凭据（仅诊断用，不参与判定）。 */
    val apiKeyPresent: Boolean = false,
    /** 呈现的 Key 是否通过鉴权（等价上游 `model_access` 为 `Some`）。 */
    val apiKeyValid: Boolean = false,
    /** 有效 Key 的 scope 是否受限（`KeyScope::is_restricted`）；`apiKeyValid = false` 时忽略。 */
    val restrictedKey: Boolean = false,
    /** 生效的 `allowApiKeyManagement`（env 覆写优先；默认 false）。 */
    val allowApiKeyManagement: Boolean = MANAGEMENT_AUTH_DEFAULT_ALLOW_API_KEY_MANAGEMENT,
    /** 有效 Key 集合是否为空（`active_api_keys().is_empty()`）。 */
    val activeKeysEmpty: Boolean = true,
    /** 是否模型端点；默认按 [managementAuthIsModelEndpoint] 推导。 */
    val isModelEndpoint: Boolean = managementAuthIsModelEndpoint(path),
)

/**
 * 纯判定入口，逐分支复刻上游 `check_management_auth`（http.rs :1684-1762）。
 *
 * 不抛异常、不做 I/O；同一输入恒得同一结果。`restrictedKey` 在 `apiKeyValid = false` 时被忽略，
 * `apiKeyPresent` 不参与任何分支（上游只看 `authenticate` 的成功与否）。
 */
fun managementAuthEvaluate(input: ManagementAuthInput): ManagementAuthDecision {
    val validKey = input.apiKeyValid
    val restricted = validKey && input.restrictedKey
    val managementPath = managementAuthIsManagementPath(input.path)

    if (input.panelAuthEnabled && managementPath) {
        if (input.panelSessionPresent) return ManagementAuthDecision.AllowSession
        if (validKey) {
            // 顺序与上游一致：模型端点先于受限/开关/高危判定，因此受限 Key 在模型端点放行。
            if (input.isModelEndpoint) return ManagementAuthDecision.AllowApiKey(restricted)
            if (restricted) {
                return ManagementAuthDecision.DenyForbidden(
                    MANAGEMENT_AUTH_CODE_MANAGEMENT_ACCESS_DENIED,
                    MANAGEMENT_AUTH_MESSAGE_MANAGEMENT_ACCESS_DENIED,
                )
            }
            if (!input.allowApiKeyManagement) {
                return ManagementAuthDecision.DenyForbidden(
                    MANAGEMENT_AUTH_CODE_API_KEY_MANAGEMENT_DISABLED,
                    MANAGEMENT_AUTH_MESSAGE_API_KEY_MANAGEMENT_DISABLED,
                )
            }
            if (managementAuthIsHighRiskManagementPath(input.path)) {
                return ManagementAuthDecision.DenyForbidden(
                    MANAGEMENT_AUTH_CODE_ADMIN_SESSION_REQUIRED,
                    MANAGEMENT_AUTH_MESSAGE_ADMIN_SESSION_REQUIRED,
                )
            }
            return ManagementAuthDecision.AllowApiKey(restricted)
        }
        // 无会话且无有效 Key —— 包括「带了无效 Key」，上游同样落到登录缺失。
        return ManagementAuthDecision.DenyLoginRequired
    }

    if (!input.panelAuthEnabled && input.panelGate && managementPath) {
        if (input.localSession) return ManagementAuthDecision.AllowSession
        if (validKey) {
            if (!input.isModelEndpoint && restricted) {
                return ManagementAuthDecision.DenyForbidden(
                    MANAGEMENT_AUTH_CODE_MANAGEMENT_ACCESS_DENIED,
                    MANAGEMENT_AUTH_MESSAGE_MANAGEMENT_ACCESS_DENIED,
                )
            }
            // 该分支上游不看 allowApiKeyManagement / 高危路径。
            return ManagementAuthDecision.AllowApiKey(restricted)
        }
        return ManagementAuthDecision.DenyLoginRequired
    }

    if (input.panelSessionPresent) return ManagementAuthDecision.AllowSession
    if (validKey && restricted && !input.isModelEndpoint) {
        return ManagementAuthDecision.DenyForbidden(
            MANAGEMENT_AUTH_CODE_MANAGEMENT_ACCESS_DENIED,
            MANAGEMENT_AUTH_MESSAGE_MANAGEMENT_ACCESS_DENIED,
        )
    }
    if (input.activeKeysEmpty) return ManagementAuthDecision.AllowAnonymous
    if (validKey) return ManagementAuthDecision.AllowApiKey(restricted)
    return ManagementAuthDecision.DenyUnauthorized
}
