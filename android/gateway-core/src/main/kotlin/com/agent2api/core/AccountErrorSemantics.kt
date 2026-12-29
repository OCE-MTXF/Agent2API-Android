package com.agent2api.core

import com.agent2api.provider.AccountErrorSemantic
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 已安装插件握手清单声明的语义查询；`provider == null` 表示跨插件按错误码匹配。 */
typealias DeclaredSemanticLookup = (provider: String?, code: String) -> AccountErrorSemantic?

/**
 * 账户 / 凭证 / 用量错误语义的统一判定（源 `core/account_error_semantics.rs`，v3.7.6）。
 *
 * 优先级：
 *  1. 错误对象显式声明的 [AccountErrorSemantic]（插件错误对象的 `account_semantic`）；
 *  2. 无提供商前缀的通用标准错误码；
 *  3. 已安装插件在握手清单 `error_semantics` 里声明的语义（由调用方以 [declared] 提供）；
 *  4. 历史旧插件私有码兜底表。
 */
object AccountErrorSemantics {
    /** 严格解析标准 snake_case 语义名，不接受大小写变体、空白或未知值。 */
    fun parse(raw: String): AccountErrorSemantic? = AccountErrorSemantic.parse(raw)

    /** 通用标准错误码（不含任何提供商前缀）的语义映射。 */
    fun standardSemanticForCode(code: String): AccountErrorSemantic? = when (code) {
        "refresh_unconfirmed" -> AccountErrorSemantic.REFRESH_UNCONFIRMED
        "relogin_required", "refresh_token_expired" -> AccountErrorSemantic.RELOGIN_REQUIRED
        "verification_required", "usage_verification_required" -> AccountErrorSemantic.VERIFICATION_REQUIRED
        "service_restricted" -> AccountErrorSemantic.SERVICE_RESTRICTED
        "account_ineligible" -> AccountErrorSemantic.ACCOUNT_INELIGIBLE
        "quota_exhausted" -> AccountErrorSemantic.QUOTA_EXHAUSTED
        "no_usage_retry",
        "usage_not_configured",
        "usage_unavailable",
        "account_origin_authorization_required",
        "account_origin_proxy_unsupported",
        "account_proxy_unavailable",
        "credential_refresh_unavailable",
        "plugin_busy"
        -> AccountErrorSemantic.NO_USAGE_RETRY
        else -> null
    }

    /** 历史旧插件私有错误码兼容兜底表。新插件应通过显式语义或握手清单声明。 */
    fun legacySemanticForCode(code: String): AccountErrorSemantic? = when {
        code in setOf(
            "accio_refresh_unconfirmed",
            "refresh_outcome_uncertain",
            "refresh_result_unconfirmed",
            "qoder_refresh_unconfirmed",
            "raccoon_refresh_unconfirmed",
        ) -> AccountErrorSemantic.REFRESH_UNCONFIRMED

        code in setOf("antigravity_verification_required", "antigravity_account_action") ->
            AccountErrorSemantic.VERIFICATION_REQUIRED

        code == "antigravity_service_restricted" -> AccountErrorSemantic.SERVICE_RESTRICTED
        code == "antigravity_eligibility" -> AccountErrorSemantic.ACCOUNT_INELIGIBLE
        code in setOf(
            "antigravity_credentials",
            "antigravity_scope_relogin",
            "codex_relogin_required",
            "raccoon_relogin",
            "raccoon_iam_relogin",
            "qoder_auth_expired",
            "qwenwork_auth_expired",
            "atomcode_refresh_expired",
            "trae_session_expired",
            "trae_device_rejected",
            "cline_desktop_relogin_required",
            "codearts_refresh_token_missing",
            "quwork_model_expired",
            "kiro_auth",
            "accio_auth",
        ) -> AccountErrorSemantic.RELOGIN_REQUIRED

        code.startsWith("cline_refresh_") -> AccountErrorSemantic.NO_USAGE_RETRY
        else -> null
    }

    /** 按「通用标准码 → 插件握手声明 → 历史兜底表」解析错误码语义。 */
    fun semanticForCode(
        provider: String?,
        code: String?,
        declared: DeclaredSemanticLookup? = null,
    ): AccountErrorSemantic? {
        val trimmed = code?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        standardSemanticForCode(trimmed)?.let { return it }
        val providerId = provider?.trim()?.takeIf { it.isNotEmpty() }
        declared?.invoke(providerId, trimmed)?.let { return it }
        return legacySemanticForCode(trimmed)
    }

    /** 按完整四级优先级解析错误语义（显式语义优先于错误码映射）。 */
    fun semanticForError(
        provider: String?,
        error: GatewayError,
        declared: DeclaredSemanticLookup? = null,
    ): AccountErrorSemantic? =
        error.accountSemantic ?: semanticForCode(provider, error.code, declared)

    fun isRefreshUnconfirmed(
        provider: String?,
        error: GatewayError,
        declared: DeclaredSemanticLookup? = null,
    ): Boolean =
        semanticForError(provider, error, declared) == AccountErrorSemantic.REFRESH_UNCONFIRMED

    fun isRefreshUnconfirmedCode(
        provider: String?,
        code: String?,
        declared: DeclaredSemanticLookup? = null,
    ): Boolean =
        semanticForCode(provider, code, declared) == AccountErrorSemantic.REFRESH_UNCONFIRMED

    fun isReloginRequired(
        provider: String?,
        error: GatewayError,
        declared: DeclaredSemanticLookup? = null,
    ): Boolean =
        semanticForError(provider, error, declared)?.impliesRelogin == true

    fun isVerificationRequired(
        provider: String?,
        code: String?,
        declared: DeclaredSemanticLookup? = null,
    ): Boolean =
        semanticForCode(provider, code, declared) == AccountErrorSemantic.VERIFICATION_REQUIRED

    fun isUsageNotice(
        provider: String?,
        code: String?,
        declared: DeclaredSemanticLookup? = null,
    ): Boolean {
        val trimmed = code?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return semanticForCode(provider, trimmed, declared) == AccountErrorSemantic.ACCOUNT_INELIGIBLE ||
            trimmed in setOf(
                "usage_not_configured",
                "usage_unavailable",
                "account_origin_authorization_required",
                "account_origin_proxy_unsupported",
                // 历史旧插件兼容：保留旧版提示类归类
                "antigravity_scope_relogin",
            )
    }

    fun isNoUsageRetry(
        provider: String?,
        code: String?,
        declared: DeclaredSemanticLookup? = null,
    ): Boolean =
        semanticForCode(provider, code, declared)?.impliesNoUsageRetry == true

    /** HTTP 403 且语义为「待验证」或「无资格」时，错误本身证明登录态仍存活。 */
    fun errorProvesAuthAlive(
        provider: String?,
        error: GatewayError,
        declared: DeclaredSemanticLookup? = null,
    ): Boolean {
        if (error.status != 403) return false
        if (
            semanticForError(provider, error, declared) == AccountErrorSemantic.VERIFICATION_REQUIRED ||
            semanticForError(provider, error, declared) == AccountErrorSemantic.ACCOUNT_INELIGIBLE
        ) {
            return true
        }
        return error.accountSemantic == null && error.code?.trim() == "usage_unavailable"
    }

    /** 预热自动跳过时对用户展示的固定标签；不适用时返回 null。 */
    fun warmupSkipLabel(
        provider: String?,
        code: String?,
        declared: DeclaredSemanticLookup? = null,
    ): String? {
        val trimmed = code?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        when (semanticForCode(provider, trimmed, declared)) {
            AccountErrorSemantic.VERIFICATION_REQUIRED -> return "账号待完成官方验证，自动跳过"
            AccountErrorSemantic.ACCOUNT_INELIGIBLE -> return "账号不符合官方使用资格，自动跳过"
            AccountErrorSemantic.SERVICE_RESTRICTED -> return "账号已被官方限制服务，自动跳过"
            AccountErrorSemantic.REFRESH_UNCONFIRMED,
            AccountErrorSemantic.RELOGIN_REQUIRED
            -> return "账号凭证或授权异常，自动跳过"
            else -> Unit
        }
        return when (trimmed) {
            "credential_refresh_unavailable", "account_origin_authorization_required" ->
                "账号凭证或授权异常，自动跳过"
            else -> null
        }
    }

    /**
     * 从上游错误体里读取显式语义（`{"error":{"accountSemantic":"..."}}` 或 snake_case 别名）。
     *
     * 只读 `error` 对象或根对象；未知/非法值按缺失处理，不把正常 HTTP 错误升级为协议错误。
     */
    fun fromErrorBody(body: String?): AccountErrorSemantic? {
        val raw = body?.takeIf { it.isNotBlank() } ?: return null
        val root = runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject ?: return null
        val error = root["error"] as? JsonObject
        for (container in listOfNotNull(error, root)) {
            val value = container["accountSemantic"] ?: container["account_semantic"] ?: continue
            if (value is kotlinx.serialization.json.JsonNull) continue
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            return parse(text)
        }
        return null
    }
}
