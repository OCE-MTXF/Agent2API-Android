package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Base64
import kotlin.math.abs

/**
 * Pure-Kotlin port of upstream v3.7.6 `core/account_transfer/{export,identity,normalize}.rs`
 * plus the `core/account_transfer.rs` facade and the pure contracts of
 * `api/accounts_export.rs` (document extraction, single/batch import payload shaping).
 *
 * Deferred wiring (documented in the report): Room/HTTP transport, plugin script identities
 * (`scriptPluginIdentities`), custom-provider definition merge (`merge_imported`), raccoon
 * record sanitising, catpaw session invalidation, and the HTTP responses (`list`/`account`).
 */
class AccountTransferException(override val message: String) : RuntimeException(message)

object AccountTransfer {

    const val ACCOUNT_FILE_FORMAT: String = "agent2api-account"
    const val EXPORT_VERSION: Int = 2
    const val DEFAULT_PROVIDER_ID: String = "workbuddy"
    const val CUSTOM_PROVIDER_ID_PREFIX: String = "custom-"
    const val DEFAULT_PRIORITY: Long = 100
    const val MIN_PRIORITY: Long = 0
    const val MAX_PRIORITY: Long = 9999
    const val MAX_TOKEN_LENGTH: Int = 8192
    const val MAX_NAME_LENGTH: Int = 100
    const val MAX_USER_AGENT_LENGTH: Int = 1024
    const val MAX_PROXY_IDS: Int = 64
    const val ROTATE_SOURCE: String = "rotate"

    /** `core/proxy_pool.rs:17` RETIRED_HINT — subscription proxy source is retired. */
    const val PROXY_RETIRED_HINT: String =
        "代理订阅与内置代理内核功能已下线，请在「网络代理」页添加 HTTP / SOCKS5 地址或同步 EasyClash，并重新选择代理"

    /** `core/account_transfer/identity.rs:27-38`. Order matters (first match wins in conflict/same). */
    val CREDENTIAL_KEYS: List<String> = listOf(
        "accessToken", "refreshToken", "apiKey", "modelAppKey", "modelAppSecret",
        "secretAccessKey", "securityToken", "jwt", "accessKeyId", "secretKey",
    )

    /** `core/account_transfer/identity.rs:48-55`. */
    val RESERVED_DESKTOP_IDS: List<String> = listOf(
        "raccoon-desktop", "desktop-auth", "autoclaw-desktop", "autoclaw-intl-desktop",
    )

    /** `core/account_transfer/normalize.rs:22-29`. */
    private val LOCAL_OWNED_KEYS: List<String> = listOf(
        "id", "priority", "addedAt", "updatedAt", "rateLimits", "desktop",
    )

    /** `core/providers/availability.rs:70-79`: suspended + retired-to-template identities. */
    val SUSPENDED_PROVIDER_IDS: List<String> = listOf(
        "qwenwork-enterprise", "copilot-subscription", "gemini-subscription", "cline-pass",
    )

    data class ProviderMeta(val id: String, val label: String)

    /** `core/providers/mod.rs:229-267` PROVIDERS (order is contract). */
    val PROVIDERS: List<ProviderMeta> = listOf(
        ProviderMeta("workbuddy", "WorkBuddy 国内版"),
        ProviderMeta("workbuddy-intl", "WorkBuddy 国际版"),
        ProviderMeta("raccoon", "小浣熊"),
        ProviderMeta("catpaw", "CatPaw"),
        ProviderMeta("autoclaw", "AutoClaw 国内版"),
        ProviderMeta("autoclaw-intl", "AutoClaw 国际版"),
        ProviderMeta("qoder", "Qoder 中国版"),
        ProviderMeta("qoder-intl", "Qoder 国际版"),
        ProviderMeta("cline-free", "Cline Free"),
        ProviderMeta("cline-pass", "Cline Pass"),
        ProviderMeta("accio", "Accio"),
        ProviderMeta("accio-cn", "Accio 国内版"),
        ProviderMeta("zcode", "ZCode 国内版"),
        ProviderMeta("zcode-intl", "ZCode 国际版"),
        ProviderMeta("codearts", "CodeArts"),
        ProviderMeta("trae", "Trae"),
        ProviderMeta("loomy", "Loomy"),
        ProviderMeta("kuku", "KukuAI"),
        ProviderMeta("monkeycode", "MonkeyCode"),
        ProviderMeta("monkeycode-intl", "MonkeyCode 国际版"),
        ProviderMeta("commandcode", "Command Code"),
        ProviderMeta("antigravity", "Antigravity"),
        ProviderMeta("officeace", "OfficeAce 果办"),
        ProviderMeta("orcaterm", "OrcaTerm"),
        ProviderMeta("chatglm", "智谱清言"),
        ProviderMeta("modelscope", "ModelScope 国内版"),
        ProviderMeta("modelscope-intl", "ModelScope 国际版"),
        ProviderMeta("atomcode", "AtomCode"),
        ProviderMeta("lobsterai", "LobsterAI"),
        ProviderMeta("claude-subscription", "Claude 订阅"),
        ProviderMeta("chatgpt-subscription", "ChatGPT API 订阅"),
        ProviderMeta("codex-subscription", "Codex 订阅"),
    )

    val PROVIDER_IDS: Set<String> = PROVIDERS.map { it.id }.toSet()

    // ───────────────────────────── provider / edition contracts ─────────────────────────────

    /**
     * `providers::is_known_provider_id` (`core/providers/mod.rs:416-419`): registry, suspended,
     * plus runtime identities. Plugin-host identities are injected through [extraKnownProviderIds].
     */
    fun isKnownProviderId(id: String, extraKnownProviderIds: Set<String> = emptySet()): Boolean =
        id in PROVIDER_IDS || id in SUSPENDED_PROVIDER_IDS || id in extraKnownProviderIds

    /** Maps a provider id to its registered kind id (bijective), or null when unregistered. */
    private fun kindIdOf(provider: String): String? = if (provider in PROVIDER_IDS) provider else null

    fun isWorkbuddyFamily(provider: String): Boolean = provider == "workbuddy" || provider == "workbuddy-intl"

    fun isQoderFamily(provider: String): Boolean = provider == "qoder" || provider == "qoder-intl"

    data class EditionInfo(val id: String, val label: String)

    val EDITION_CN: EditionInfo = EditionInfo("cn", "国内版")
    val EDITION_INTL: EditionInfo = EditionInfo("intl", "国际版")

    /** `core/endpoints.rs:54-75` resolve_edition (alias table is a compatibility contract). */
    fun resolveEdition(value: String?): EditionInfo {
        val id = (value ?: "").trim().lowercase()
        if (id.isEmpty() || id == "cn") return EDITION_CN
        if (id == "intl") return EDITION_INTL
        if (id in EDITION_INTL_ALIASES) return EDITION_INTL
        if (id in EDITION_CN_ALIASES) return EDITION_CN
        return EDITION_CN
    }

    private val EDITION_INTL_ALIASES = setOf("international", "global", "ai", "workbuddy-ai", "workbuddyai", "en")
    private val EDITION_CN_ALIASES = setOf("china", "mainland", "workbuddy", "zh", "cn-intl")

    /** `core/providers/workbuddy/region.rs` — region identity for the two WorkBuddy providers. */
    enum class WorkBuddyRegion(val id: String, val providerId: String, val edition: String) {
        Cn("cn", "workbuddy", "cn"),
        Intl("intl", "workbuddy-intl", "intl");

        companion object {
            fun fromProviderId(providerId: String): WorkBuddyRegion? =
                values().firstOrNull { it.providerId == providerId }

            /** Mirrors Region::from_edition_id: delegates to resolve_edition aliases, default cn. */
            fun fromEditionId(value: String?): WorkBuddyRegion =
                if (AccountTransfer.resolveEdition(value).id == "intl") Intl else Cn
        }
    }

    /** `core/providers/qoder/endpoints.rs:28-110` — Qoder region identity. */
    enum class QoderRegion(val id: String, val providerId: String, val edition: String) {
        Global("global", "qoder-intl", "intl"),
        Cn("cn", "qoder", "cn");

        companion object {
            fun fromProviderId(providerId: String): QoderRegion? =
                values().firstOrNull { it.providerId == providerId }

            /** Region::parse: "" | "global" | "intl" -> Global; "cn" -> Cn; else error. */
            fun parse(value: String): QoderRegion = when (value.trim()) {
                "", "global", "intl" -> Global
                "cn" -> Cn
                else -> throw AccountTransferException("Qoder 地区必须为 global（国际版）或 cn（中国版）")
            }
        }
    }

    // ───────────────────────────── low-level JSON helpers ─────────────────────────────

    private fun strField(obj: JsonObject, key: String): String? {
        val p = obj[key] as? JsonPrimitive ?: return null
        if (p is JsonNull || !p.isString) return null
        return p.content
    }

    /** serde `Value::as_bool`: only real JSON booleans. */
    private fun boolOf(v: JsonElement?): Boolean? {
        val p = v as? JsonPrimitive ?: return null
        if (p is JsonNull || p.isString) return null
        if (p.content == "true") return true
        if (p.content == "false") return false
        return null
    }

    /** serde `Value::as_u64`-style integral compare. */
    private fun integralField(obj: JsonObject, key: String): Long? {
        val p = obj[key] as? JsonPrimitive ?: return null
        if (p is JsonNull || p.isString) return null
        return p.content.toLongOrNull()
    }

    /** Number or trimmed numeric string -> Double (Node Number() like). */
    private fun parseJsonNumber(v: JsonElement?): Double? {
        val p = v as? JsonPrimitive ?: return null
        if (p is JsonNull) return null
        return p.content.trim().toDoubleOrNull()
    }

    /** `StoredAccount::as_text`: only JSON strings, no trim, otherwise "". */
    private fun asText(v: JsonElement?): String {
        val p = v as? JsonPrimitive ?: return ""
        if (p is JsonNull || !p.isString) return ""
        return p.content
    }

    /**
     * `normalize.rs text_of`: String -> trim; Number -> literal; Bool -> "true"/"false"; else "".
     */
    private fun textOf(value: JsonElement?): String = when {
        value == null || value is JsonNull -> ""
        value is JsonPrimitive -> if (value.isString) value.content.trim() else value.content
        else -> ""
    }

    /** `state::json_number`: non-finite -> null; integral within 2^53 -> i64; else f64. */
    private fun jsonNumberOf(value: Double): JsonElement {
        if (!value.isFinite()) return JsonNull
        if (value == Math.rint(value) && abs(value) < 9007199254740992.0) return JsonPrimitive(value.toLong())
        return JsonPrimitive(value)
    }

    /**
     * `normalize.rs positive_number_of`: real JSON numbers are kept verbatim when finite > 0;
     * numeric strings are parsed and re-encoded through json_number.
     */
    private fun positiveNumberOf(value: JsonElement?): JsonElement? {
        val p = value as? JsonPrimitive ?: return null
        if (p is JsonNull) return null
        if (!p.isString) {
            val d = p.content.toDoubleOrNull() ?: return null
            if (!d.isFinite() || d <= 0.0) return null
            return p
        }
        val d = p.content.trim().toDoubleOrNull() ?: return null
        if (!d.isFinite() || d <= 0.0) return null
        return jsonNumberOf(d)
    }

    private fun positiveNumber(fields: JsonObject, key: String): Double? {
        val v = fields[key] ?: return null
        return when (val p = v as? JsonPrimitive) {
            null -> null
            is JsonNull -> null
            else -> if (p.isString) {
                p.content.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
            } else {
                p.content.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
            }
        }
    }

    /** `store_util::token_tail_of`: last 4 chars (whole string when shorter). */
    fun tokenTailOf(token: String): String =
        if (token.length <= 4) token else token.substring(token.length - 4)

    /** `store_util::truncate_text`: first [max] chars. */
    fun truncateText(text: String, max: Int): String =
        if (text.length <= max) text else text.substring(0, max)

    /** Mirrors `StoredAccount::from_map`: pluginSecret / pluginPublic JSON strings are parsed to objects. */
    private fun storedFields(fields: JsonObject): JsonObject {
        var changed = false
        val out = LinkedHashMap<String, JsonElement>(fields)
        for (key in listOf("pluginSecret", "pluginPublic")) {
            val v = out[key]
            if (v is JsonPrimitive && v.isString) {
                val parsed = try {
                    GatewayJson.parseToJsonElement(v.content)
                } catch (e: Exception) {
                    null
                }
                if (parsed is JsonObject) {
                    out[key] = parsed
                    changed = true
                }
            }
        }
        return if (changed) JsonObject(out) else fields
    }

    // ───────────────────────────── StoredAccount field accessors ─────────────────────────────

    private fun saId(fields: JsonObject): String = strField(fields, "id") ?: ""

    /** `state.rs:160-165` provider(): trimmed non-empty string else DEFAULT_PROVIDER_ID. */
    fun storedProvider(fields: JsonObject): String {
        val t = strField(fields, "provider")?.trim()
        return if (!t.isNullOrEmpty()) t else DEFAULT_PROVIDER_ID
    }

    private fun saName(fields: JsonObject): String = asText(fields["name"])

    private fun saIsDesktop(fields: JsonObject): Boolean = boolOf(fields["desktop"]) == true

    private fun saHasPluginSecret(fields: JsonObject): Boolean {
        val v = fields["pluginSecret"]
        return v != null && v !is JsonNull
    }

    private fun saAccessToken(fields: JsonObject): String = asText(fields["accessToken"])

    private fun saRefreshToken(fields: JsonObject): String = asText(fields["refreshToken"])

    private fun saHasApiKey(fields: JsonObject): Boolean {
        val t = strField(fields, "apiKey") ?: return false
        return t.trim().isNotEmpty()
    }

    private fun saHasJwt(fields: JsonObject): Boolean = asText(fields["jwt"]).isNotEmpty()

    private fun saNoAuth(fields: JsonObject): Boolean = boolOf(fields["noAuth"]) == true

    private fun saHasOfficeAceKey(fields: JsonObject): Boolean {
        val k = strField(fields, "modelAppKey")?.trim() ?: return false
        val s = strField(fields, "modelAppSecret")?.trim() ?: return false
        return k.isNotEmpty() && s.isNotEmpty()
    }

    /** `state.rs:550` has_credentials. */
    private fun saHasCredentials(fields: JsonObject): Boolean =
        saAccessToken(fields).isNotEmpty() || saIsDesktop(fields) || saHasApiKey(fields) || saHasJwt(fields) ||
            saNoAuth(fields) || saHasOfficeAceKey(fields) || saHasPluginSecret(fields)

    /** `state.rs:127-146` identity_field: top-level (non-null, non-blank-string) > pluginPublic > pluginSecret. */
    private fun identityFieldOf(fields: JsonObject, key: String): JsonElement? {
        fun usable(v: JsonElement?): Boolean =
            v != null && v !is JsonNull && !(v is JsonPrimitive && v.isString && v.content.trim().isEmpty())
        val top = fields[key]
        if (usable(top)) return top
        for (holder in listOf("pluginPublic", "pluginSecret")) {
            val v = (fields[holder] as? JsonObject)?.get(key)
            if (usable(v)) return v
        }
        return null
    }

    private fun identityTextOf(fields: JsonObject, key: String): String = asText(identityFieldOf(fields, key))

    private fun saNickname(fields: JsonObject): String = identityTextOf(fields, "nickname")

    private fun saAccountType(fields: JsonObject): String = identityTextOf(fields, "type").ifEmpty { "personal" }

    /** `state.rs:222-228` expires_at / refresh_expires_at (positive finite only). */
    private fun saExpiresAt(fields: JsonObject): Double? = positiveNumber(fields, "expiresAt")

    private fun saRefreshExpiresAt(fields: JsonObject): Double? = positiveNumber(fields, "refreshExpiresAt")

    /** `state.rs:249-263` prefix_path: top-level string (blank is valid), else pluginPublic / pluginSecret. */
    private fun saPrefixPath(fields: JsonObject): String? {
        val top = fields["prefixPath"]
        if (top is JsonPrimitive && top.isString) return top.content
        for (holder in listOf("pluginPublic", "pluginSecret")) {
            val s = (fields[holder] as? JsonObject)?.let { strField(it, "prefixPath") }
            if (s != null) return s
        }
        return null
    }

    private fun saEndpoint(fields: JsonObject): String? = identityTextOf(fields, "endpoint").ifEmpty { null }

    private fun saPlatform(fields: JsonObject): String? = identityTextOf(fields, "platform").ifEmpty { null }

    /** `state.rs:277-300` priority(): finite number/string -> rounded & clamped, else DEFAULT_PRIORITY. */
    fun storedPriority(fields: JsonObject): Long = normalizePriority(fields["priority"], DEFAULT_PRIORITY)

    // ───────────────────────────── priority.rs ─────────────────────────────

    fun normalizePriorityValue(value: Long): Long = value.coerceIn(MIN_PRIORITY, MAX_PRIORITY)

    /** `priority.rs normalize_priority`: null / blank string / non-finite -> fallback; round then clamp. */
    fun normalizePriority(value: JsonElement?, fallback: Long): Long {
        if (value == null || value is JsonNull) return fallback
        if (value is JsonPrimitive && value.isString && value.content.trim().isEmpty()) return fallback
        val d = parseJsonNumber(value) ?: return fallback
        if (!d.isFinite()) return fallback
        return normalizePriorityValue(Math.round(d))
    }

    /** `account_transfer/identity.rs:182-200` allocate_priority: next free 0..9999 after the max; null when full. */
    fun allocatePriority(used: List<Long>): Long? {
        val normalized = used.map { normalizePriorityValue(it) }.toSet()
        val max = normalized.maxOrNull() ?: (DEFAULT_PRIORITY - 1)
        var candidate = max + 1
        while (candidate <= MAX_PRIORITY && normalized.contains(candidate)) candidate++
        if (candidate <= MAX_PRIORITY) return candidate
        for (c in MIN_PRIORITY..MAX_PRIORITY) if (!normalized.contains(c)) return c
        return null
    }

    /** `account_transfer/identity.rs:152-173` allocate_unique_id. */
    fun allocateUniqueId(preferred: String, taken: Set<String>, nowMs: Long): String? {
        if (preferred !in taken) return preferred
        for (i in 2..9999) {
            val c = "$preferred-$i"
            if (c !in taken) return c
        }
        val base = "$preferred-$nowMs"
        if (base !in taken) return base
        for (i in 2..9999) {
            val c = "$base-$i"
            if (c !in taken) return c
        }
        return null
    }

    // ───────────────────────────── account_identity (add / re-login / import) ─────────────────────────────

    private val USER_KEYS = listOf("userId", "user_id", "userid", "uid")
    private val ACCESS_KEYS = listOf("accessToken", "access_token", "token", "session", "oauth_access_token")
    private val REFRESH_KEYS = listOf("refreshToken", "refresh_token")
    private val API_KEYS = listOf("apiKey", "api_key", "accessToken", "access_token")
    private val CODEARTS_ACCESS_KEYS = listOf("access_key_id", "accessKeyId", "accessToken")
    private val OFFICEACE_KEY_KEYS = listOf("modelAppKey", "appKey", "model_app_key")
    private val GENERIC_IDENTITY_KEYS = listOf(
        "userId", "user_id", "userid", "uid", "loginName", "login_name", "account", "email", "phone", "username",
    )

    /** `account_identity::field_text`: non-blank trimmed string, or number literal. */
    private fun accountFieldTextValue(value: JsonElement?): String? {
        val p = value as? JsonPrimitive ?: return null
        if (p is JsonNull) return null
        if (p.isString) {
            val t = p.content.trim()
            return t.ifEmpty { null }
        }
        return if (p.content.toDoubleOrNull() != null) p.content else null
    }

    private fun pluginSecretOf(fields: JsonObject): JsonObject? = fields["pluginSecret"] as? JsonObject

    private fun pluginPublicOf(fields: JsonObject): JsonObject? = fields["pluginPublic"] as? JsonObject

    /**
     * `account_identity::text`: when pluginSecret is an object and holds any key of [keys], only
     * the secret is consulted (no top-level fallback); otherwise the top level is consulted.
     */
    private fun accountFieldText(fields: JsonObject, keys: List<String>): String? {
        fun pick(source: JsonObject): String? = keys.firstNotNullOfOrNull { k -> accountFieldTextValue(source[k]) }
        val secret = pluginSecretOf(fields)
        return if (secret != null && keys.any { secret.containsKey(it) }) pick(secret) else pick(fields)
    }

    /** `account_identity::desktop`. */
    private fun accountDesktopFlag(fields: JsonObject): Boolean {
        if (boolOf(fields["desktop"]) == true) return true
        for (key in listOf("pluginSecret", "pluginPublic")) {
            val o = fields[key] as? JsonObject
            if (o != null && boolOf(o["desktop"]) == true) return true
        }
        return false
    }

    /**
     * `account_identity::reference`: pluginIdentityContract==1 -> desktop flag only; otherwise
     * desktop flag except KukuAI / OrcaTerm (their desktop import stores a credential snapshot).
     */
    fun isDesktopReference(provider: String, fields: JsonObject): Boolean {
        if (integralField(fields, "pluginIdentityContract") == 1L) return accountDesktopFlag(fields)
        val kind = kindIdOf(provider)
        if (kind == "kuku" || kind == "orcaterm") return false
        return accountDesktopFlag(fields)
    }

    private fun guestOfRecord(fields: JsonObject): Boolean {
        boolOf(fields["isGuest"])?.let { return it }
        val token = strField(fields, "accessToken")
            ?: (fields["auth"] as? JsonObject)?.let { strField(it, "accessToken") }
            ?: ""
        return guestClaim(token) ?: false
    }

    /** `chatglm_accounts::guest_claim`: read (do not verify) the JWT payload `is_guest` boolean. */
    private fun guestClaim(token: String): Boolean? {
        val payload = token.split('.').getOrNull(1) ?: return null
        val bytes = try {
            Base64.getUrlDecoder().decode(payload)
        } catch (e: Exception) {
            return null
        }
        val value = try {
            GatewayJson.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: return null
        return boolOf(value["is_guest"])
    }

    /** `account_identity::guest` (ChatGLM only). */
    fun isGuestAccount(provider: String, fields: JsonObject): Boolean {
        if (integralField(fields, "pluginIdentityContract") == 1L) return false
        if (kindIdOf(provider) != "chatglm") return false
        val flag = boolOf(pluginSecretOf(fields)?.get("isGuest"))
            ?: boolOf(fields["isGuest"])
            ?: boolOf(pluginPublicOf(fields)?.get("isGuest"))
        return flag ?: guestOfRecord(fields)
    }

    private fun variantOf(fields: JsonObject): String = accountFieldText(fields, listOf("variant")) ?: "solo"

    private fun officeBaseOf(fields: JsonObject): String {
        val base = (accountFieldText(fields, listOf("baseUrl", "base_url", "api_base", "apiBase")) ?: "").trimEnd('/')
        return if (base.isEmpty() || base.endsWith("/v2")) base else "$base/v2"
    }

    /** `account_identity::stable`: the per-provider business identity, or null when unknown. */
    fun stableAccountIdentity(provider: String, fields: JsonObject): String? {
        if (integralField(fields, "pluginIdentityContract") == 1L) {
            return accountFieldTextValue(fields["pluginIdentity"])
        }
        if (isGuestAccount(provider, fields)) return null
        return when (kindIdOf(provider)) {
            "workbuddy", "workbuddy-intl" -> accountFieldText(fields, listOf("uid"))
            "catpaw" -> accountFieldText(fields, listOf("uid", "loginName", "login_name"))
            "kuku" -> accountFieldText(fields, listOf("uid"))
            "codearts" -> {
                val domain = accountFieldText(fields, listOf("domain_id", "domainId")) ?: return null
                val user = accountFieldText(fields, listOf("user_id", "userId")) ?: return null
                "$domain\u0000$user"
            }
            "qoder", "qoder-intl" -> {
                val region = QoderRegion.fromProviderId(provider) ?: return null
                val user = accountFieldText(fields, USER_KEYS) ?: return null
                "${region.id}:$user"
            }
            "trae" -> {
                val uid = accountFieldText(fields, listOf("uid")) ?: return null
                "${variantOf(fields)}:$uid"
            }
            "cline-free", "cline-pass" ->
                accountFieldText(fields, listOf("account", "accountId", "account_id", "userId", "user_id", "uid"))
                    ?: accountFieldText(fields, listOf("pluginIdentity"))
            "officeace" -> {
                val key = accountFieldText(fields, OFFICEACE_KEY_KEYS) ?: return null
                val base = officeBaseOf(fields)
                if (base.isEmpty()) key else "$base\u0000$key"
            }
            "antigravity" -> accountFieldText(fields, listOf("email", "userId", "user_id"))?.lowercase()
            "raccoon", "autoclaw", "autoclaw-intl", "zcode", "zcode-intl", "monkeycode", "monkeycode-intl",
            "chatglm", "lobsterai" -> accountFieldText(fields, USER_KEYS)
            "orcaterm" -> accountFieldText(fields, listOf("uid", "userId", "user_id"))
            "loomy" -> accountFieldText(fields, listOf("userId", "userid", "user_id", "uid", "phone"))
            "commandcode" -> accountFieldText(fields, API_KEYS)
            "modelscope", "modelscope-intl" ->
                accountFieldText(fields, listOf("userId", "user_id", "havanaId", "HavanaId", "uid"))
            "atomcode" -> accountFieldText(fields, listOf("userId", "user_id", "uid", "username", "userName"))
            "accio", "accio-cn" -> accountFieldText(fields, USER_KEYS)
            "claude-subscription", "chatgpt-subscription", "codex-subscription" -> accountFieldText(fields, listOf("uid"))
            else -> accountFieldText(fields, GENERIC_IDENTITY_KEYS)
        }
    }

    private fun credentialKeyGroups(provider: String): List<List<String>> = when (kindIdOf(provider)) {
        "commandcode" -> listOf(API_KEYS)
        "codearts" -> listOf(CODEARTS_ACCESS_KEYS, REFRESH_KEYS)
        "antigravity" -> listOf(REFRESH_KEYS, ACCESS_KEYS)
        "officeace" -> listOf(OFFICEACE_KEY_KEYS)
        else -> listOf(ACCESS_KEYS, REFRESH_KEYS, listOf("apiKey", "api_key"), listOf("jwt"))
    }

    private fun accountCredential(provider: String, fields: JsonObject): String? {
        for (keys in credentialKeyGroups(provider)) {
            accountFieldText(fields, keys)?.let { return it }
        }
        val secret = fields["pluginSecret"]
        return if (secret != null && secret !is JsonNull) secret.toString() else null
    }

    /** `account_identity::conflicts`: identity mismatch (scoped identity or per-provider scope). */
    fun accountIdentityConflicts(provider: String, left: JsonObject, right: JsonObject): Boolean {
        if (integralField(left, "pluginIdentityContract") == 1L || integralField(right, "pluginIdentityContract") == 1L) {
            val a = left["pluginIdentity"]
            val b = right["pluginIdentity"]
            return a != null && b != null && a != b
        }
        fun differs(keys: List<String>): Boolean {
            val a = accountFieldText(left, keys)
            val b = accountFieldText(right, keys)
            return a != null && b != null && a != b
        }
        val scopeConflict = when (kindIdOf(provider)) {
            "codearts" -> differs(listOf("domain_id", "domainId")) || differs(listOf("user_id", "userId"))
            "trae" -> variantOf(left) != variantOf(right)
            "officeace" -> officeBaseOf(left) != officeBaseOf(right)
            else -> false
        }
        if (scopeConflict) return true
        val a = stableAccountIdentity(provider, left)
        val b = stableAccountIdentity(provider, right)
        return a != null && b != null && a != b
    }

    /** `account_identity::same`: shared credential add/re-login/import check. */
    fun accountIdentitySame(provider: String, left: JsonObject, right: JsonObject): Boolean {
        if (isDesktopReference(provider, left) != isDesktopReference(provider, right)) return false
        if (isGuestAccount(provider, left) || isGuestAccount(provider, right)) return false
        if (accountIdentityConflicts(provider, left, right)) return false
        val ls = stableAccountIdentity(provider, left)
        val rs = stableAccountIdentity(provider, right)
        if (ls != null && rs != null && ls == rs) return true
        for (keys in credentialKeyGroups(provider)) {
            val lt = accountFieldText(left, keys)
            val rt = accountFieldText(right, keys)
            if (lt != null && rt != null && lt == rt) return true
        }
        val lps = left["pluginSecret"]
        val rps = right["pluginSecret"]
        return lps != null && rps != null && lps !is JsonNull && lps == rps
    }

    /** `account_identity::for_import`: business identity required for import. */
    fun accountIdentityForImport(provider: String, fields: JsonObject): String {
        if (isGuestAccount(provider, fields)) {
            return accountFieldText(fields, listOf("id")) ?: throw AccountTransferException("访客账号缺少独立 id")
        }
        stableAccountIdentity(provider, fields)?.let { return it }
        val kind = kindIdOf(provider)
        if (kind == "workbuddy" || kind == "workbuddy-intl") {
            throw AccountTransferException("缺少 uid（无法标识 WorkBuddy 账号）")
        }
        return accountCredential(provider, fields)
            ?: accountFieldText(fields, listOf("id"))
            ?: throw AccountTransferException("缺少可用的身份字段（无法标识 $provider 账号）")
    }

    // ───────────────────────────── account_transfer/identity.rs ─────────────────────────────

    /** `identity.rs:47-72` reserved desktop account ids. */
    fun isReservedDesktopId(id: String): Boolean =
        id in RESERVED_DESKTOP_IDS || id == "cline-free-desktop" || id == "cline-pass-desktop"

    /** `identity.rs:75-78` is_desktop_item: `desktop: true` reference (account_identity::reference). */
    fun isDesktopItem(item: JsonObject): Boolean {
        val provider = strField(item, "provider") ?: DEFAULT_PROVIDER_ID
        return isDesktopReference(provider, item)
    }

    /** `identity.rs:98-129` resolve_provider. */
    fun resolveProvider(item: JsonObject, extraKnownProviderIds: Set<String> = emptySet()): String {
        val raw = item["provider"]
        if (raw == null || raw is JsonNull) return DEFAULT_PROVIDER_ID
        val text = (raw as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw AccountTransferException("provider 字段必须是字符串")
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return DEFAULT_PROVIDER_ID
        if (!trimmed.startsWith(CUSTOM_PROVIDER_ID_PREFIX) && !isKnownProviderId(trimmed, extraKnownProviderIds)) {
            throw AccountTransferException("未知的提供商 id「$trimmed」：注册表不认识，不能当作 WorkBuddy 导入")
        }
        val secret = item["pluginSecret"]
        if (trimmed == DEFAULT_PROVIDER_ID && (secret == null || secret is JsonNull)) {
            val edition = strField(item, "edition")
            return WorkBuddyRegion.fromEditionId(edition).providerId
        }
        if (isQoderFamily(trimmed)) {
            qoderMigratedRegion(storedFields(item))?.let { return it.providerId }
        }
        return trimmed
    }

    /** `identity.rs:133-139` identity_of_item. */
    fun identityOfItem(provider: String, item: JsonObject): String {
        if (isDesktopItem(item)) {
            return accountFieldText(item, listOf("id")) ?: throw AccountTransferException("桌面端账号缺少独立 id")
        }
        return accountIdentityForImport(provider, item)
    }

    // ───────────────────────────── Qoder migrated region ─────────────────────────────

    /** `qoder_accounts::explicit_region`: first non-null/non-blank of mode, edition; parse leniently. */
    private fun explicitQoderRegion(fields: JsonObject): QoderRegion? {
        val value = listOf("mode", "edition").mapNotNull { key ->
            val v = fields[key]
            when {
                v == null || v is JsonNull -> null
                v is JsonPrimitive && v.isString && v.content.trim().isEmpty() -> null
                else -> v
            }
        }.firstOrNull() ?: return null
        val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim() ?: return null
        return QoderRegion.fromProviderId(text) ?: try {
            QoderRegion.parse(text)
        } catch (e: AccountTransferException) {
            null
        }
    }

    private fun pluginQoderRegion(fields: JsonObject): QoderRegion? =
        pluginSecretOf(fields)?.let { explicitQoderRegion(it) } ?: pluginPublicOf(fields)?.let { explicitQoderRegion(it) }

    /** `qoder_accounts::migrated_region`: repair misclassified intl records that carry cn evidence. */
    private fun qoderMigratedRegion(fields: JsonObject): QoderRegion? {
        val region = QoderRegion.fromProviderId(storedProvider(fields)) ?: return null
        if (!saHasPluginSecret(fields)) return explicitQoderRegion(fields) ?: region
        return if (region == QoderRegion.Global && pluginQoderRegion(fields) == QoderRegion.Cn) QoderRegion.Cn else region
    }

    // ───────────────────────────── custom_providers::normalize_base_url ─────────────────────────────

    /** Approximation of url::Url::parse validation; error text after "baseUrl 不是合法的 URL: " differs. */
    fun normalizeBaseUrl(raw: String): String {
        val text = raw.trim()
        if (text.isEmpty()) throw AccountTransferException("缺少 baseUrl")
        val uri = try {
            java.net.URI(text)
        } catch (e: Exception) {
            throw AccountTransferException("baseUrl 不是合法的 URL: ${e.message ?: e.javaClass.simpleName}")
        }
        val scheme = uri.scheme
        if (scheme != "http" && scheme != "https") throw AccountTransferException("baseUrl 必须以 http:// 或 https:// 开头")
        if (uri.host.isNullOrEmpty()) throw AccountTransferException("baseUrl 不是合法的 URL: empty host")
        return text.trimEnd('/')
    }

    // ───────────────────────────── proxies::normalize_account_proxy ─────────────────────────────

    private const val MAX_PROXY_HOST_LENGTH = 255
    private const val MAX_PROXY_USER_LENGTH = 200
    private const val MAX_PROXY_LABEL_LENGTH = 100

    private fun cleanProxyString(v: JsonElement?, max: Int): String {
        val p = v as? JsonPrimitive ?: return ""
        if (p is JsonNull || !p.isString) return ""
        return p.content.trim().take(max)
    }

    private fun validProxyPort(v: JsonElement?): Int? {
        val p = v as? JsonPrimitive ?: return null
        if (p is JsonNull) return null
        val d = p.content.trim().toDoubleOrNull() ?: return null
        if (!d.isFinite() || d != Math.rint(d) || d < 1.0 || d > 65535.0) return null
        return d.toInt()
    }

    private fun normalizeProxyNonDirect(v: JsonElement?): Boolean {
        if (v == null || v is JsonNull) return false
        return boolOf(v) ?: throw AccountTransferException("非直连代理选项必须是布尔值")
    }

    private fun normalizeProxyCredential(v: JsonElement?): String {
        if (v == null || v is JsonNull) return ""
        val p = v as? JsonPrimitive
        if (p != null && p.isString) {
            if (p.content.length <= MAX_PROXY_USER_LENGTH) return p.content
            throw AccountTransferException("代理账号和密码不能超过 200 个字符")
        }
        throw AccountTransferException("代理账号和密码必须是文本")
    }

    private fun canonicalIpOrNull(bare: String): String? {
        if (bare.isEmpty()) return null
        if (bare.contains(':')) {
            if (!bare.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' || it == ':' || it == '.' }) return null
            return try {
                val addr = java.net.InetAddress.getByName("[$bare]")
                if (addr is java.net.Inet6Address) addr.hostAddress else null
            } catch (e: Exception) {
                null
            }
        }
        val parts = bare.split('.')
        if (parts.size != 4) return null
        for (p in parts) {
            if (p.isEmpty() || p.length > 3 || !p.all { it.isDigit() }) return null
            if (p.length > 1 && p.startsWith("0")) return null
            val n = p.toInt()
            if (n !in 0..255) return null
        }
        return parts.joinToString(".")
    }

    private fun normalizeProxyHost(rawHost: String): String {
        val host = rawHost.trim()
        if (host.isEmpty()) throw AccountTransferException("缺少代理主机地址")
        val bare = if (host.startsWith("[") && host.endsWith("]")) host.substring(1, host.length - 1) else host
        canonicalIpOrNull(bare)?.let { return it }
        if (host.length > MAX_PROXY_HOST_LENGTH || host.any { it.isWhitespace() || it.isISOControl() || it in ":/@?#\\[]%" }) {
            throw AccountTransferException("代理主机只能填写域名或 IP 地址，不能包含协议、端口或路径")
        }
        val labels = host.split('.')
        val valid = host.length <= 253 && labels.all { label ->
            label.isNotEmpty() && label.length <= 63 &&
                label.all { ch -> ch.isLetterOrDigit() || ch == '-' || ch == '_' } &&
                !label.startsWith("-") && !label.endsWith("-")
        }
        if (!valid) throw AccountTransferException("代理主机地址无效")
        return host.lowercase()
    }

    /**
     * `proxies.rs:142-285` normalize_account_proxy. Returns null for no proxy ("system"/null/blank
     * string). Throws [AccountTransferException] (HTTP 400 contract) on invalid input.
     */
    fun normalizeAccountProxy(input: JsonElement?): JsonObject? {
        if (input == null || input is JsonNull) return null
        if (input is JsonPrimitive && input.isString && input.content.isEmpty()) return null
        if (input !is JsonObject) throw AccountTransferException("代理配置必须是对象或 null")

        val explicitSource = cleanProxyString(input["source"], 20).lowercase()
        if (explicitSource == "system") return null
        if (explicitSource == "direct") return linkedMapOf("source" to JsonPrimitive("direct")).toJsonObject()

        val hasListener = strField(input, "listenerUid")?.trim()?.isNotEmpty() == true
        val hasHost = strField(input, "host")?.trim()?.isNotEmpty() == true
        val source = when {
            explicitSource.isNotEmpty() -> explicitSource
            hasListener -> "clash"
            hasHost -> "custom"
            else -> ""
        }
        if (source.isEmpty()) {
            throw AccountTransferException("代理配置缺少 source（clash / custom / pool / rotate）")
        }

        if (source == ROTATE_SOURCE) {
            val allRaw = input["all"]
            val all = when {
                allRaw == null || allRaw is JsonNull -> true
                boolOf(allRaw) != null -> boolOf(allRaw) == true
                else -> throw AccountTransferException("轮询的 all 必须是布尔值")
            }
            if (all) return linkedMapOf("source" to JsonPrimitive(ROTATE_SOURCE), "all" to JsonPrimitive(true)).toJsonObject()
            val ids = mutableListOf<String>()
            val items = input["proxyIds"]
            if (items != null) {
                if (items !is JsonArray) throw AccountTransferException("轮询的 proxyIds 必须是数组")
                for (item in items) {
                    val id = cleanProxyString(item, MAX_PROXY_LABEL_LENGTH)
                    if (id.isEmpty() || id in ids) continue
                    ids.add(id)
                    if (ids.size >= MAX_PROXY_IDS) break
                }
            }
            if (ids.isEmpty()) throw AccountTransferException("轮询至少要选择一条代理（或改选「全部」）")
            return linkedMapOf(
                "source" to JsonPrimitive(ROTATE_SOURCE),
                "all" to JsonPrimitive(false),
                "proxyIds" to JsonArray(ids.map { JsonPrimitive(it) }),
            ).toJsonObject()
        }
        if (source == "subscription") throw AccountTransferException(PROXY_RETIRED_HINT)
        if (source == "clash") {
            val listenerUid = cleanProxyString(input["listenerUid"], MAX_PROXY_LABEL_LENGTH)
            if (listenerUid.isEmpty()) throw AccountTransferException("缺少 EasyClash 监听器 uid")
            return linkedMapOf("source" to JsonPrimitive("clash"), "listenerUid" to JsonPrimitive(listenerUid)).toJsonObject()
        }
        if (source == "pool") {
            val proxyId = cleanProxyString(input["proxyId"], MAX_PROXY_LABEL_LENGTH)
            if (proxyId.isEmpty()) throw AccountTransferException("缺少代理池条目 id")
            return linkedMapOf("source" to JsonPrimitive("pool"), "proxyId" to JsonPrimitive(proxyId)).toJsonObject()
        }
        if (source != "custom") throw AccountTransferException("不支持的代理来源: $source")

        val cleanedProtocol = cleanProxyString(input["protocol"], 10).lowercase()
        val protocol = cleanedProtocol.ifEmpty { "http" }
        if (protocol != "http" && protocol != "socks5") throw AccountTransferException("代理协议只支持 http 或 socks5")
        val host = normalizeProxyHost(strField(input, "host") ?: "")
        val nonDirect = normalizeProxyNonDirect(input["nonDirect"])
        val port = validProxyPort(input["port"]) ?: throw AccountTransferException("代理端口必须是 1-65535 的整数")
        val label = cleanProxyString(input["label"], MAX_PROXY_LABEL_LENGTH).ifEmpty { "$protocol://$host:$port" }
        val out = LinkedHashMap<String, JsonElement>()
        out["source"] = JsonPrimitive("custom")
        out["protocol"] = JsonPrimitive(protocol)
        out["host"] = JsonPrimitive(host)
        out["port"] = JsonPrimitive(port)
        out["username"] = JsonPrimitive(normalizeProxyCredential(input["username"]))
        out["password"] = JsonPrimitive(normalizeProxyCredential(input["password"]))
        out["label"] = JsonPrimitive(label)
        out["nonDirect"] = JsonPrimitive(nonDirect)
        return JsonObject(out)
    }

    private fun Map<String, JsonElement>.toJsonObject(): JsonObject = JsonObject(LinkedHashMap(this))

    // ───────────────────────────── client::catalog::normalize_user_agent_override ─────────────────────────────

    /**
     * `core/client/catalog.rs:68` normalize_user_agent_override. null / blank -> "".
     * Header-value validity is approximated by visible ASCII + obs-text (0x80..0xFF).
     */
    fun normalizeUserAgentOverride(value: JsonElement?): String {
        if (value == null || value is JsonNull) return ""
        val p = value as? JsonPrimitive
        if (p == null || !p.isString) throw AccountTransferException("自定义 User-Agent 必须是字符串")
        val trimmed = p.content.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.any { it.isISOControl() }) throw AccountTransferException("自定义 User-Agent 不能包含换行等控制字符")
        if (trimmed.toByteArray(Charsets.UTF_8).size > MAX_USER_AGENT_LENGTH) {
            throw AccountTransferException("自定义 User-Agent 不能超过 1024 字节")
        }
        for (ch in trimmed) {
            val c = ch.code
            if (!(c in 0x20..0x7E || c in 0x80..0xFF)) throw AccountTransferException("自定义 User-Agent 含有不能放进请求头的字符")
        }
        return trimmed
    }

    // ───────────────────────────── account_transfer/normalize.rs ─────────────────────────────

    private fun importableKey(key: String): Boolean =
        !key.startsWith("_") && key != "format" && key != "customProviders" && key !in LOCAL_OWNED_KEYS

    private fun stripForeignEndpointKeys(record: MutableMap<String, JsonElement>) {
        for (key in listOf("edition", "prefixPath", "endpoint", "platform")) record.remove(key)
    }

    private fun endpointAliasOf(item: JsonObject): String {
        val raw = listOf("apiBase", "endpoint", "apiHost", "domain")
            .map { key -> textOf(item[key]) }
            .firstOrNull { it.isNotEmpty() }
            ?: return ""
        val trimmed = raw.trimEnd('/')
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed else "https://$trimmed"
    }

    private fun normalizeWorkbuddyKnownFields(
        record: MutableMap<String, JsonElement>,
        item: JsonObject,
        before: JsonObject?,
        provider: String,
    ) {
        val edition = WorkBuddyRegion.fromProviderId(provider)?.edition ?: resolveEdition(null).id
        record["edition"] = JsonPrimitive(edition)
        val explicitPrefix = item["prefixPath"]?.takeIf { it !is JsonNull }
        record["prefixPath"] = JsonPrimitive(explicitPrefix?.let { textOf(it) } ?: before?.let { saPrefixPath(it) } ?: "")
        val incomingEndpoint = endpointAliasOf(item)
        record["endpoint"] = JsonPrimitive(incomingEndpoint.ifEmpty { before?.let { saEndpoint(it) } ?: "" })
        val explicitPlatform = item["platform"]?.takeIf { it !is JsonNull }
        record["platform"] = JsonPrimitive(explicitPlatform?.let { textOf(it) } ?: before?.let { saPlatform(it) } ?: "")

        val fallbackNickname = before?.let { saNickname(it) } ?: ""
        val fallbackEnterpriseId = before?.let { asText(it["enterpriseId"]) } ?: ""
        val fallbackEnterpriseName = before?.let { asText(it["enterpriseName"]) } ?: ""
        val fallbackDomain = before?.let { asText(it["domain"]) } ?: ""
        val textFallbacks = listOf(
            "nickname" to fallbackNickname,
            "enterpriseId" to fallbackEnterpriseId,
            "enterpriseName" to fallbackEnterpriseName,
            "domain" to fallbackDomain,
        )
        for ((key, fallback) in textFallbacks) {
            val incoming = textOf(item[key])
            record[key] = JsonPrimitive(if (incoming.isEmpty()) fallback else incoming)
        }
        val incomingType = textOf(item["type"])
        val accountType = if (incomingType.isEmpty()) {
            val fallback = before?.let { saAccountType(it) } ?: ""
            fallback.ifEmpty { "personal" }
        } else incomingType
        record["type"] = JsonPrimitive(accountType)

        val expiryGetters = listOf<Pair<String, (JsonObject) -> Double?>>(
            "expiresAt" to { b -> saExpiresAt(b) },
            "refreshExpiresAt" to { b -> saRefreshExpiresAt(b) },
        )
        for ((key, getter) in expiryGetters) {
            val fallback: JsonElement = before?.let { b -> getter(b)?.let { jsonNumberOf(it) } } ?: JsonNull
            record[key] = positiveNumberOf(item[key]) ?: fallback
        }
    }

    private fun normalizeCustomKnownFields(
        record: MutableMap<String, JsonElement>,
        item: JsonObject,
        before: JsonObject?,
    ) {
        val noAuth: Boolean = when (val v = item["noAuth"]) {
            is JsonPrimitive -> boolOf(v) ?: (boolOf(record["noAuth"]) == true)
            else -> boolOf(record["noAuth"]) == true
        }
        if (noAuth) record["noAuth"] = JsonPrimitive(true) else record.remove("noAuth")

        val apiKey = if (noAuth) {
            ""
        } else {
            textOf(item["apiKey"]).ifEmpty {
                (before?.get("apiKey") as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
            }
        }
        if (apiKey.length > MAX_TOKEN_LENGTH) throw AccountTransferException("apiKey 过长")
        record["apiKey"] = JsonPrimitive(apiKey)

        val tokenTail = if (noAuth) {
            ""
        } else {
            textOf(item["tokenTail"]).ifEmpty { if (apiKey.isEmpty()) "" else tokenTailOf(apiKey) }
        }
        if (tokenTail.isEmpty()) record.remove("tokenTail") else record["tokenTail"] = JsonPrimitive(tokenTail)

        if (item.containsKey("baseUrl")) {
            val raw = ((item["baseUrl"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "").trim()
            if (raw.isEmpty()) {
                record.remove("baseUrl")
            } else {
                record["baseUrl"] = JsonPrimitive(normalizeBaseUrl(raw))
            }
        }
    }

    /**
     * `normalize.rs:72-212` normalize_imported. [before] is the matched local record when updating.
     * Returned fields exclude id / priority / addedAt / updatedAt / rateLimits (caller fills them).
     */
    fun normalizeImported(item: JsonObject, provider: String, before: JsonObject?): JsonObject {
        val beforeFields = before?.let { storedFields(it) }
        val record = LinkedHashMap<String, JsonElement>()

        if (beforeFields != null) {
            for ((key, value) in beforeFields) {
                if (key.startsWith("_") || key == "rateLimits" || !importableKey(key)) continue
                record[key] = value
            }
        }
        for ((key, value) in item) {
            if (!importableKey(key) || value is JsonNull) continue
            if (value is JsonPrimitive && value.isString && value.content.trim().isEmpty()) continue
            record[key] = value
        }
        record["provider"] = JsonPrimitive(provider)

        val accessToken = textOf(item["accessToken"]).ifEmpty { beforeFields?.let { saAccessToken(it) } ?: "" }
        val refreshToken = textOf(item["refreshToken"]).ifEmpty { beforeFields?.let { saRefreshToken(it) } ?: "" }
        if (accessToken.isNotEmpty()) record["accessToken"] = JsonPrimitive(accessToken)
        if (refreshToken.isNotEmpty()) record["refreshToken"] = JsonPrimitive(refreshToken)

        val tokenTail = textOf(item["tokenTail"]).ifEmpty {
            if (accessToken.isEmpty()) "" else tokenTailOf(accessToken)
        }
        if (tokenTail.isNotEmpty()) record["tokenTail"] = JsonPrimitive(tokenTail)

        val name = truncateText(textOf(item["name"]), MAX_NAME_LENGTH).ifEmpty { beforeFields?.let { saName(it) } ?: "" }
        if (name.isNotEmpty()) record["name"] = JsonPrimitive(name)

        if (item.containsKey("enabled")) {
            record["enabled"] = JsonPrimitive(boolOf(item["enabled"]) != false)
        } else if (beforeFields == null) {
            record["enabled"] = JsonPrimitive(true)
        }

        if (item.containsKey("proxy")) {
            record["proxy"] = normalizeAccountProxy(item["proxy"]) ?: JsonNull
        } else if (beforeFields == null) {
            record["proxy"] = JsonNull
        }

        if (isWorkbuddyFamily(provider)) {
            normalizeWorkbuddyKnownFields(record, item, beforeFields, provider)
        } else {
            stripForeignEndpointKeys(record)
        }
        if (provider.startsWith(CUSTOM_PROVIDER_ID_PREFIX)) {
            normalizeCustomKnownFields(record, item, beforeFields)
        }
        val userAgent = record["userAgent"]
        if (userAgent != null) {
            val normalized = normalizeUserAgentOverride(userAgent)
            if (normalized.isEmpty()) record.remove("userAgent") else record["userAgent"] = JsonPrimitive(normalized)
        }
        return JsonObject(record)
    }

    // ───────────────────────────── raccoon first_non_empty ─────────────────────────────

    /**
     * `raccoon_accounts::first_non_empty`: per key, top-level string first then `auth` object,
     * trimmed, first non-empty.
     */
    private fun firstNonEmpty(map: JsonObject, keys: List<String>): String {
        fun text(source: JsonObject?, key: String): String? {
            val p = source?.get(key) as? JsonPrimitive ?: return null
            if (p is JsonNull || !p.isString) return null
            val t = p.content.trim()
            return t.ifEmpty { null }
        }
        val auth = map["auth"] as? JsonObject
        for (key in keys) {
            text(map, key)?.let { return it }
            text(auth, key)?.let { return it }
        }
        return ""
    }

    private val SECRET_ACCESS_KEYS = listOf("accessToken", "access_token", "token", "access", "session", "oauth_access_token")

    /** `account_transfer.rs:94-113` export_tokens: pluginSecret object wins, else mirrored tokens. */
    fun exportTokens(record: JsonObject): Pair<String, String> {
        val r = storedFields(record)
        val secret = r["pluginSecret"] as? JsonObject
        if (secret != null) {
            val access = firstNonEmpty(secret, SECRET_ACCESS_KEYS)
            val refreshKeys = if (storedProvider(r) == "copilot-subscription") {
                listOf("refreshToken", "refresh_token")
            } else {
                listOf("refreshToken", "refresh_token", "refresh")
            }
            return access to firstNonEmpty(secret, refreshKeys)
        }
        return saAccessToken(r) to saRefreshToken(r)
    }

    /** `account_transfer.rs:117-145` to_export_record. */
    fun toExportRecord(record: JsonObject): JsonObject {
        val r = storedFields(record)
        val provider = storedProvider(r)
        // NOTE: upstream raccoon_accounts::sanitize_record(record) runs here for provider=="raccoon"
        // (strips provider-specific fields). Deferred: see report.
        val (access, refresh) = exportTokens(r)
        val out = LinkedHashMap<String, JsonElement>()
        for ((key, value) in r) {
            if (key.startsWith("_") || key == "rateLimits") continue
            out[key] = value
        }
        out["accessToken"] = JsonPrimitive(access)
        out["refreshToken"] = JsonPrimitive(refresh)
        out["proxy"] = r["proxy"] ?: JsonNull
        out["provider"] = JsonPrimitive(provider)
        return JsonObject(out)
    }

    // ───────────────────────────── account_transfer/export.rs ─────────────────────────────

    sealed class ExportSelection {
        data class Account(val id: String) : ExportSelection()
        data class Provider(val provider: String) : ExportSelection()
    }

    data class QueueRow(val id: String, val provider: String, val priority: Long, val addedAt: Long)

    data class AccountFile(val id: String, val name: String, val fileName: String, val content: JsonObject) {
        fun toJson(): JsonObject {
            val m = LinkedHashMap<String, JsonElement>()
            m["id"] = JsonPrimitive(id)
            m["name"] = JsonPrimitive(name)
            m["fileName"] = JsonPrimitive(fileName)
            m["content"] = content
            return JsonObject(m)
        }
    }

    data class ExportFailure(val id: String, val name: String, val error: String) {
        fun toJson(): JsonObject {
            val m = LinkedHashMap<String, JsonElement>()
            m["id"] = JsonPrimitive(id)
            m["name"] = JsonPrimitive(name)
            m["error"] = JsonPrimitive(error)
            return JsonObject(m)
        }
    }

    data class AccountFiles(val total: Int, val files: List<AccountFile>, val failed: List<ExportFailure>) {
        fun toJson(): JsonObject {
            val m = LinkedHashMap<String, JsonElement>()
            m["total"] = JsonPrimitive(total)
            m["files"] = JsonArray(files.map { it.toJson() })
            m["failed"] = JsonArray(failed.map { it.toJson() })
            return JsonObject(m)
        }
    }

    private val STEM_ILLEGAL = setOf('<', '>', ':', '"', '/', '\\', '|', '?', '*')

    /** `export.rs:220-239` safe_file_stem. */
    fun safeFileStem(value: String): String {
        val out = StringBuilder()
        for (ch in value.take(90)) {
            out.append(if (ch.isISOControl() || ch in STEM_ILLEGAL) '_' else ch)
        }
        val s = out.toString().trim().trimEnd('.', ' ')
        return s.ifEmpty { "account" }
    }

    private val SECRET_PROJECTION_SKIP = setOf(
        "id", "provider", "name", "priority", "enabled", "addedAt", "updatedAt", "rateLimits",
        "pluginSecret", "pluginPublic", "customProviders",
    )

    /** `export.rs:94-218` account_file: builds one account export file content + file name. */
    fun accountFile(record: JsonObject, definitions: List<JsonObject>, stamp: Long, index: Int): AccountFile {
        val fields = storedFields(record)
        val provider = storedProvider(fields)
        val content = LinkedHashMap<String, JsonElement>(toExportRecord(fields))
        for (key in content.keys.toList()) if (key.startsWith("pluginLedger.")) content.remove(key)

        val secretObject = content["pluginSecret"] as? JsonObject
        if (secretObject != null) {
            for (key in CREDENTIAL_KEYS) content.remove(key)
            for ((key, value) in secretObject) {
                if (key.startsWith("_") || key.startsWith("pluginLedger.") || key in SECRET_PROJECTION_SKIP) continue
                content[key] = value
            }
        }
        val desktop = saIsDesktop(fields) || boolOf(content["desktop"]) == true
        if (desktop && isReservedDesktopId(saId(fields))) {
            throw AccountTransferException("桌面端实时登录态的凭证不随账号文件迁移，请在目标机器重新导入桌面端登录态")
        }
        if (desktop) {
            val credentials: JsonObject = (fields["pluginSecret"] as? JsonObject) ?: fields
            val hasToken = CREDENTIAL_KEYS.any { key -> val t = strField(credentials, key); t != null && t.trim().isNotEmpty() }
            if (!hasToken) {
                throw AccountTransferException("桌面端实时登录态的凭证未保存在账号库中，无法导出；请在目标机器重新导入桌面端登录态")
            }
            content.remove("desktop")
            val sec = content["pluginSecret"] as? JsonObject
            if (sec != null) {
                val m = LinkedHashMap(sec)
                m.remove("desktop")
                content["pluginSecret"] = JsonObject(m)
            }
            val pub = content["pluginPublic"] as? JsonObject
            if (pub != null) {
                val m = LinkedHashMap(pub)
                m["desktop"] = JsonPrimitive(false)
                content["pluginPublic"] = JsonObject(m)
            }
        }
        if (!saHasCredentials(fields)) throw AccountTransferException("账号未配置凭证，无法导出")

        val name = saName(fields)
        content["id"] = JsonPrimitive(saId(fields))
        content["provider"] = JsonPrimitive(provider)
        content["name"] = JsonPrimitive(name)
        content["format"] = JsonPrimitive(ACCOUNT_FILE_FORMAT)

        if (secretObject != null) {
            val current = strField(JsonObject(content), "accessToken")
            if (current == null || current.trim().isEmpty()) {
                val token = firstNonEmpty(secretObject, listOf("token", "access_token", "session"))
                if (token.isNotEmpty()) content["accessToken"] = JsonPrimitive(token)
            }
        }
        if (provider.startsWith(CUSTOM_PROVIDER_ID_PREFIX)) {
            val definition = definitions.firstOrNull { strField(it, "id") == provider }
                ?: throw AccountTransferException("自定义提供商定义不存在，无法导出可迁移的账号")
            content["customProviders"] = JsonArray(listOf(definition))
        }
        // NOTE: script-plugin provider identities (export_for_providers) deferred — see report.

        val label = name.trim().ifEmpty { saId(fields) }
        val stem = safeFileStem("$provider-$label")
        val fileName = "$stem-$stamp-${index.toString().padStart(3, '0')}.json"
        return AccountFile(saId(fields), name, fileName, JsonObject(content))
    }

    /**
     * `export.rs:40-91` export_account_files. [rows] are the account queue rows; [loadRecord]
     * returns the stored record fields for an id (null when the account does not exist).
     */
    fun exportAccountFiles(
        selection: ExportSelection,
        rows: List<QueueRow>,
        loadRecord: (String) -> JsonObject?,
        customProviders: List<JsonObject> = emptyList(),
        stamp: Long = System.currentTimeMillis(),
    ): AccountFiles {
        val ids: List<String> = when (selection) {
            is ExportSelection.Account -> listOf(selection.id)
            is ExportSelection.Provider -> rows
                .filter { it.provider == selection.provider }
                .sortedWith(compareBy<QueueRow>({ it.priority }, { it.addedAt }, { it.id }))
                .map { it.id }
        }
        val files = mutableListOf<AccountFile>()
        val failed = mutableListOf<ExportFailure>()
        var index = 0
        for (id in ids) {
            index += 1
            val record = try {
                loadRecord(id)
            } catch (e: AccountTransferException) {
                failed.add(ExportFailure(id, "", e.message))
                continue
            }
            if (record == null) {
                failed.add(ExportFailure(id, "", "账号不存在"))
                continue
            }
            try {
                files.add(accountFile(record, customProviders, stamp, index))
            } catch (e: AccountTransferException) {
                failed.add(ExportFailure(id, saName(storedFields(record)), e.message))
            }
        }
        return AccountFiles(ids.size, files, failed)
    }

    /** `account_transfer.rs:152-178` export_accounts payload. */
    fun exportAccountsPayload(
        rows: List<QueueRow>,
        loadRecord: (String) -> JsonObject?,
        customProviders: List<JsonObject> = emptyList(),
        stamp: Long = System.currentTimeMillis(),
    ): JsonObject {
        val accounts = rows.mapNotNull { row -> loadRecord(row.id)?.let { toExportRecord(it) } }
        val m = LinkedHashMap<String, JsonElement>()
        m["version"] = JsonPrimitive(EXPORT_VERSION)
        m["exportedAt"] = JsonPrimitive(stamp)
        m["customProviders"] = JsonArray(customProviders)
        m["accounts"] = JsonArray(accounts)
        return JsonObject(m)
    }

    // ───────────────────────────── api/accounts_export.rs pure contracts ─────────────────────────────

    private fun textTrimmed(payload: JsonObject, key: String): String =
        (strField(payload, key) ?: "").trim()

    /** `api/accounts_export.rs:27-31` selection parsing. */
    fun exportSelectionFromPayload(payload: JsonObject): ExportSelection {
        val id = textTrimmed(payload, "id")
        val provider = textTrimmed(payload, "provider")
        return when {
            id.isNotEmpty() && provider.isEmpty() -> ExportSelection.Account(id)
            id.isEmpty() && provider.isNotEmpty() -> ExportSelection.Provider(provider)
            else -> throw AccountTransferException("请指定一个账号 id 或一个提供商分组")
        }
    }

    /** `api/accounts_export.rs:56-77` is_software_account_record. */
    fun isSoftwareAccountRecord(value: JsonElement?): Boolean {
        val map = value as? JsonObject ?: return false
        if (strField(map, "format") == ACCOUNT_FILE_FORMAT) return true
        val id = strField(map, "id") ?: return false
        if (id.trim().isEmpty()) return false
        val provider = strField(map, "provider")?.trim()
        return (!provider.isNullOrEmpty())
            || map["pluginSecret"] is JsonObject
            || (map["accessToken"] as? JsonPrimitive)?.isString == true
            || (map["refreshToken"] as? JsonPrimitive)?.isString == true
            || (map["apiKey"] as? JsonPrimitive)?.isString == true
    }

    sealed class ExportDocument {
        data class Single(val account: JsonObject) : ExportDocument()
        data class Batch(val accounts: JsonArray, val customProviders: JsonElement?) : ExportDocument()
    }

    /** `api/accounts_export.rs:79-115` extract_export_document. */
    fun extractExportDocument(doc: JsonElement): ExportDocument? {
        if (doc is JsonObject) {
            val format = strField(doc, "format")
            if (format == "zcode-accounts-bundle" || format == "zsw-accounts-bundle") return null
            if (format == ACCOUNT_FILE_FORMAT) return ExportDocument.Single(doc)
            val root: JsonObject = if (!doc.containsKey("accounts") && !doc.containsKey("provider")) {
                val data = doc["data"] as? JsonObject
                if (data != null && data["accounts"] is JsonArray) data else doc
            } else doc
            val accounts = root["accounts"] as? JsonArray ?: return null
            return ExportDocument.Batch(accounts, root["customProviders"])
        }
        if (doc is JsonArray) {
            if (doc.isNotEmpty() && doc.all { isSoftwareAccountRecord(it) }) {
                return ExportDocument.Batch(doc, null)
            }
        }
        return null
    }

    /** `api/accounts_export.rs:117-126` belongs_to_other_provider. */
    fun belongsToOtherProvider(map: JsonObject, target: String): Boolean {
        return try {
            resolveProvider(map) != target
        } catch (e: AccountTransferException) {
            val provider = strField(map, "provider")?.trim()
            !provider.isNullOrEmpty() && provider != target
        }
    }

    /** `api/accounts_export.rs:196-222` single-file checks + payload shaping. */
    fun buildSingleImportPayload(
        provider: String,
        account: JsonObject,
        selectedProxy: JsonElement?,
        name: String?,
        customProviders: JsonElement? = account["customProviders"],
    ): JsonObject {
        if (strField(account, "provider") != provider) {
            throw AccountTransferException("账号文件的提供商与当前选择不一致，请选择对应的提供商后再导入")
        }
        val id = (strField(account, "id") ?: "").trim()
        if (id.isEmpty()) throw AccountTransferException("账号导出文件缺少 id")
        val m = LinkedHashMap(account)
        if (selectedProxy != null) m["proxy"] = selectedProxy
        if (!name.isNullOrBlank()) {
            m["name"] = JsonPrimitive(name.trim())
            m["nameCustom"] = JsonPrimitive(true)
        }
        val out = LinkedHashMap<String, JsonElement>()
        out["accounts"] = JsonArray(listOf(JsonObject(m)))
        if (account.containsKey("customProviders") || customProviders != null) {
            out["customProviders"] = customProviders ?: JsonNull
        }
        return JsonObject(out)
    }

    data class BatchPreparation(val payload: JsonObject, val otherProviderSkipped: Int)

    /** `api/accounts_export.rs:284-326` batch filtering, proxy override, single-match naming. */
    fun prepareBatchImport(
        provider: String,
        accounts: JsonArray,
        selectedProxy: JsonElement?,
        name: String?,
        customProviders: JsonElement? = null,
    ): BatchPreparation {
        if (accounts.isEmpty()) throw AccountTransferException("导出文件中没有可导入的账号")
        val matched = mutableListOf<JsonElement>()
        var otherProviderSkipped = 0
        for (item in accounts) {
            if (item is JsonObject) {
                if (belongsToOtherProvider(item, provider)) {
                    otherProviderSkipped += 1
                    continue
                }
                val m = LinkedHashMap(item)
                if (selectedProxy != null) m["proxy"] = selectedProxy
                matched.add(JsonObject(m))
            } else {
                matched.add(item)
            }
        }
        if (matched.isEmpty()) {
            if (otherProviderSkipped > 0) {
                throw AccountTransferException(
                    "导出文件中没有属于当前提供商的账号（已忽略 $otherProviderSkipped 个其他提供商账号）；如需导入全部提供商请到「设置 → 账号导入」",
                )
            }
            throw AccountTransferException("导出文件中没有可导入的账号")
        }
        if (matched.size == 1 && otherProviderSkipped == 0 && !name.isNullOrBlank()) {
            val first = matched[0]
            if (first is JsonObject) {
                val m = LinkedHashMap(first)
                m["name"] = JsonPrimitive(name.trim())
                m["nameCustom"] = JsonPrimitive(true)
                matched[0] = JsonObject(m)
            }
        }
        val out = LinkedHashMap<String, JsonElement>()
        out["accounts"] = JsonArray(matched)
        if (customProviders is JsonArray) out["customProviders"] = customProviders
        return BatchPreparation(JsonObject(out), otherProviderSkipped)
    }

    // ───────────────────────────── account_transfer.rs façade: import ─────────────────────────────

    data class ImportErrorEntry(
        val id: String,
        val message: String,
        val skipped: Boolean = false,
        val customProvider: Boolean = false,
    ) {
        fun toJson(): JsonObject {
            val m = LinkedHashMap<String, JsonElement>()
            m["id"] = JsonPrimitive(id)
            m["message"] = JsonPrimitive(message)
            if (skipped) m["skipped"] = JsonPrimitive(true)
            if (customProvider) m["customProvider"] = JsonPrimitive(true)
            return JsonObject(m)
        }
    }

    data class ImportResult(
        val total: Int,
        val added: Int,
        val updated: Int,
        val skipped: Int,
        val failed: Int,
        val errors: List<ImportErrorEntry>,
        val importedIds: List<String>,
        val customProvidersAdded: Int = 0,
        val customProvidersUpdated: Int = 0,
    ) {
        fun toJson(): JsonObject {
            val m = LinkedHashMap<String, JsonElement>()
            m["total"] = JsonPrimitive(total)
            m["added"] = JsonPrimitive(added)
            m["updated"] = JsonPrimitive(updated)
            m["skipped"] = JsonPrimitive(skipped)
            m["failed"] = JsonPrimitive(failed)
            m["errors"] = JsonArray(errors.map { it.toJson() })
            m["importedIds"] = JsonArray(importedIds.map { JsonPrimitive(it) })
            val cp = LinkedHashMap<String, JsonElement>()
            cp["added"] = JsonPrimitive(customProvidersAdded)
            cp["updated"] = JsonPrimitive(customProvidersUpdated)
            m["customProviders"] = JsonObject(cp)
            return JsonObject(m)
        }
    }

    private class ImportSkipSignal(val reason: String) : RuntimeException(null, null, false, false)

    private sealed class Outcome {
        data class Updated(val id: String) : Outcome()
        data class Added(val id: String) : Outcome()
        data class Skipped(val reason: String) : Outcome()
    }

    /** `account_transfer.rs:354-369` error_id_of. */
    fun errorIdOf(item: JsonElement?): String {
        val map = item as? JsonObject
        for (key in listOf("id", "uid", "userId", "loginName")) {
            val t = strField(map ?: JsonObject(emptyMap()), key)?.trim()
            if (!t.isNullOrEmpty()) return t
        }
        return ""
    }

    /**
     * `account_transfer.rs:183-351` + `import_one_item` (`:374-585`).
     *
     * [records] is the local account record list (stored field maps); it is updated in place.
     * Custom-provider definitions inside the payload are NOT merged here: wire the caller to
     * merge them and pass a [customProviderExists] predicate reflecting the merged state.
     * `scriptPluginIdentities` remapping is deferred (see report).
     */
    fun importAccounts(
        payload: JsonObject,
        records: MutableList<JsonObject>,
        extraKnownProviderIds: Set<String> = emptySet(),
        customProviderExists: (String) -> Boolean = { false },
        now: Long = System.currentTimeMillis(),
    ): ImportResult {
        val items = payload["accounts"] as? JsonArray
            ?: throw AccountTransferException("缺少 accounts 数组")
        if (items.isEmpty()) throw AccountTransferException("accounts 为空，没有可导入的账号")
        if (payload.containsKey("customProviders")) {
            val defs = payload["customProviders"]
            if (defs !is JsonArray) throw AccountTransferException("customProviders 必须是数组")
        }

        val failures = mutableListOf<ImportErrorEntry>()
        val skippedItems = mutableListOf<ImportErrorEntry>()
        val importedIds = mutableListOf<String>()
        var added = 0
        var updated = 0
        var skipped = 0

        for (rawItem in items) {
            try {
                when (val outcome = importOneItem(rawItem, records, extraKnownProviderIds, customProviderExists, now)) {
                    is Outcome.Updated -> {
                        updated += 1
                        importedIds.add(outcome.id)
                    }
                    is Outcome.Added -> {
                        added += 1
                        importedIds.add(outcome.id)
                    }
                    is Outcome.Skipped -> {
                        skipped += 1
                        skippedItems.add(ImportErrorEntry(errorIdOf(rawItem), outcome.reason, skipped = true))
                    }
                }
            } catch (e: ImportSkipSignal) {
                skipped += 1
                skippedItems.add(ImportErrorEntry(errorIdOf(rawItem), e.reason, skipped = true))
            } catch (e: AccountTransferException) {
                failures.add(ImportErrorEntry(errorIdOf(rawItem), e.message))
            }
        }
        val errors = failures + skippedItems
        return ImportResult(
            total = items.size,
            added = added,
            updated = updated,
            skipped = skipped,
            failed = failures.size,
            errors = errors,
            importedIds = importedIds,
        )
    }

    private fun importOneItem(
        rawItem: JsonElement,
        records: MutableList<JsonObject>,
        extraKnownProviderIds: Set<String>,
        customProviderExists: (String) -> Boolean,
        now: Long,
    ): Outcome {
        val item = rawItem as? JsonObject ?: throw AccountTransferException("账号记录必须是 JSON 对象")
        val itemId = (strField(item, "id") ?: "").trim()
        if (itemId.isEmpty()) throw AccountTransferException("缺少 id")

        if (isDesktopItem(item) || isReservedDesktopId(itemId)) {
            throw ImportSkipSignal("桌面端实时登录态账号不随导出文件迁移（凭证在本机客户端存储，不落账号文件）；请在目标机器用「导入桌面端登录态」重新读取")
        }
        val provider = resolveProvider(item, extraKnownProviderIds)
        val isCustom = provider.startsWith(CUSTOM_PROVIDER_ID_PREFIX)
        if (isCustom && !customProviderExists(provider)) {
            throw AccountTransferException("自定义提供商「$provider」不存在：导出文件里没有它的定义，本机也没有创建过")
        }
        val accessToken = (strField(item, "accessToken") ?: "").trim()
        val refreshToken = (strField(item, "refreshToken") ?: "").trim()
        val pluginSecret = item["pluginSecret"]
        val hasAnyCredential = (pluginSecret != null && pluginSecret !is JsonNull) ||
            CREDENTIAL_KEYS.any { key -> val t = strField(item, key); t != null && t.trim().isNotEmpty() }
        if (!isCustom && !hasAnyCredential) {
            throw AccountTransferException("缺少凭证（accessToken / refreshToken / apiKey / modelAppKey 等均为空）")
        }
        if (accessToken.length > MAX_TOKEN_LENGTH || refreshToken.length > MAX_TOKEN_LENGTH) {
            throw AccountTransferException("token 过长")
        }
        // Business identity must be determinable; unknown identity fails the item (no guessing).
        identityOfItem(provider, item)

        if (records.any { saId(it) == itemId && isDesktopItem(it) }) {
            throw ImportSkipSignal("账号 id「$itemId」在本机是桌面端实时登录态（凭证在客户端存储），通用导入不改写它；如需刷新请在目标机器用「导入桌面端登录态」")
        }

        var matchIndex = -1
        for ((i, rec) in records.withIndex()) {
            if (isDesktopItem(rec)) continue
            if (storedProvider(rec) != provider) continue
            if (accountIdentitySame(provider, rec, item)) {
                matchIndex = i
                break
            }
        }
        if (matchIndex < 0) {
            for ((i, rec) in records.withIndex()) {
                if (isDesktopItem(rec)) continue
                if (storedProvider(rec) != provider) continue
                if (saId(rec) == itemId && !accountIdentityConflicts(provider, rec, item)) {
                    matchIndex = i
                    break
                }
            }
        }

        if (matchIndex >= 0) {
            val before = records[matchIndex]
            if (saId(before) != itemId) {
                val pointsElsewhere = records.any {
                    saId(it) == itemId && storedProvider(it) == provider && accountIdentityConflicts(provider, it, item)
                }
                if (pointsElsewhere) {
                    throw AccountTransferException("导入的账号 ID 在本提供商内指向另一条业务身份，未覆盖原账号")
                }
            }
            val normalized = normalizeImported(item, provider, before)
            val merged = LinkedHashMap<String, JsonElement>(before)
            for ((key, value) in normalized) merged[key] = value
            if (!isWorkbuddyFamily(provider)) stripForeignEndpointKeys(merged)
            merged["updatedAt"] = JsonPrimitive(now)
            // NOTE: catpaw stale-session invalidation deferred (see report).
            records[matchIndex] = JsonObject(merged)
            return Outcome.Updated(saId(before))
        }

        // Add path.
        if (records.any { saId(it) == itemId && storedProvider(it) == provider }) {
            throw AccountTransferException("导入的账号 ID 在本提供商内已属于另一条业务身份，未覆盖原账号")
        }
        val taken = records.map { saId(it) }.toMutableSet()
        val newId = allocateUniqueId(itemId, taken, now)
            ?: throw AccountTransferException("导入账号 ID 冲突，无法分配独立 ID，未覆盖原账号")
        val normalized = normalizeImported(item, provider, null)
        val record = LinkedHashMap<String, JsonElement>()
        record["id"] = JsonPrimitive(newId)
        for ((key, value) in normalized) record[key] = value
        val priority = allocatePriority(records.map { storedPriority(it) })
            ?: throw AccountTransferException("优先级号段（0-9999）已用满，无法为新账号分配优先级")
        record["priority"] = JsonPrimitive(priority)
        record["addedAt"] = JsonPrimitive(now)
        record["updatedAt"] = JsonPrimitive(now)
        record.remove("desktop")
        val stored = LinkedHashMap(storedFields(JsonObject(record)))
        if (saName(JsonObject(stored)).isEmpty()) {
            val fallback = saNickname(JsonObject(stored)).ifEmpty { "账号 ${records.size + 1}" }
            stored["name"] = JsonPrimitive(fallback)
        }
        records.add(JsonObject(stored))
        taken.add(newId)
        return Outcome.Added(newId)
    }

    // ───────────────────────────── API-level flows (pure, no HTTP) ─────────────────────────────

    data class SingleImportOutcome(val importedId: String, val created: Boolean, val result: ImportResult) {
        fun toJson(): JsonObject {
            val m = LinkedHashMap<String, JsonElement>()
            m["created"] = JsonPrimitive(created)
            m["proxySaved"] = JsonPrimitive(true)
            return JsonObject(m)
        }
    }

    data class BatchImportOutcome(
        val result: ImportResult,
        val importedIds: List<String>,
        val otherProviderSkipped: Int,
        val created: Boolean,
    ) {
        fun toJson(): JsonObject {
            val m = LinkedHashMap<String, JsonElement>()
            m["batch"] = JsonPrimitive(true)
            m["total"] = JsonPrimitive(result.total)
            m["added"] = JsonPrimitive(result.added)
            m["updated"] = JsonPrimitive(result.updated)
            m["skipped"] = JsonPrimitive(result.skipped)
            m["otherProviderSkipped"] = JsonPrimitive(otherProviderSkipped)
            m["failed"] = JsonPrimitive(result.failed)
            m["errors"] = JsonArray(result.errors.map { it.toJson() })
            m["importedIds"] = JsonArray(importedIds.map { JsonPrimitive(it) })
            m["created"] = JsonPrimitive(created)
            m["proxySaved"] = JsonPrimitive(true)
            m["account"] = JsonNull
            return JsonObject(m)
        }
    }

    /**
     * `api/accounts_export.rs:187-272` single-file import core. Throws on the same 400 conditions
     * (provider mismatch, missing id, failed/skipped first error, or "账号文件导入失败").
     */
    fun importSingleAccountFile(
        provider: String,
        account: JsonObject,
        selectedProxy: JsonElement?,
        name: String?,
        records: MutableList<JsonObject>,
        extraKnownProviderIds: Set<String> = emptySet(),
        customProviderExists: (String) -> Boolean = { false },
        now: Long = System.currentTimeMillis(),
    ): SingleImportOutcome {
        val payload = buildSingleImportPayload(provider, account, selectedProxy, name)
        val originalId = ((payload["accounts"] as JsonArray)[0] as JsonObject).let { (strField(it, "id") ?: "").trim() }
        val result = importAccounts(payload, records, extraKnownProviderIds, customProviderExists, now)
        if (result.failed > 0 || result.skipped > 0) {
            throw AccountTransferException(result.errors.firstOrNull()?.message ?: "账号文件导入失败")
        }
        val importedId = result.importedIds.firstOrNull() ?: originalId
        return SingleImportOutcome(importedId, result.added > 0, result)
    }

    /** `api/accounts_export.rs:274-381` batch-file import core (pure part). */
    fun importBatchAccountFile(
        provider: String,
        accounts: JsonArray,
        selectedProxy: JsonElement?,
        name: String?,
        customProviders: JsonElement?,
        records: MutableList<JsonObject>,
        extraKnownProviderIds: Set<String> = emptySet(),
        customProviderExists: (String) -> Boolean = { false },
        now: Long = System.currentTimeMillis(),
    ): BatchImportOutcome {
        val prep = prepareBatchImport(provider, accounts, selectedProxy, name, customProviders)
        val result = importAccounts(prep.payload, records, extraKnownProviderIds, customProviderExists, now)
        return BatchImportOutcome(result, result.importedIds, prep.otherProviderSkipped, result.added > 0)
    }
}
