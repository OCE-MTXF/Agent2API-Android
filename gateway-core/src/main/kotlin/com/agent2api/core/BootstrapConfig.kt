package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

// Pure-Kotlin port of upstream Agent2API v3.7.6 bootstrap / client-config rules (parity matrix U7).
//
// Upstream sources (desktop-tauri/src-tauri/server/src/server):
//   api/settings_bootstrap.rs  : GET /api/settings/bootstrap shape, read_json section unwrap, 2 MiB body limit
//   api/config_api.rs          : GET /api/config, POST|PUT /api/config validation order + error text
//   api/debug_api.rs           : bootstrap debug snapshot (normal + degraded shape)
//   config/types.rs            : default model / locale / raw-config keys
//   config/parse.rs            : string_field, env_text, env_api_key_value
//   config/load.rs             : RuntimeConfig defaults derived from raw config + env
//   config/sanitize_config.rs  : sanitizeBlacklistFingerprints default true
//   config/store.rs            : new_accounts_disabled_by_default, codex_default_service_tier, set_locale
//   core/service_tier.rs       : normalize (case-insensitive aliases)
//   core/api_keys.rs           : mask, stored_plaintext, entries_from / active_keys_from, legacy entry shape
//
// This module is deliberately transport-free: no HTTP, no Room/disk, no logging, no crypto.
// Encryption of stored keys is injected as a decrypt lambda; the default lambda is the identity, which
// mirrors upstream decode_key returning the stored value unchanged when it cannot be decrypted.
object BootstrapConfig {

    // ---- bootstrap transport limits ----

    // read_json: http_body_util::Limited<2 * 1024 * 1024> / to_bytes(resp.into_body(), 2 * 1024 * 1024)
    const val BOOTSTRAP_RESPONSE_BODY_LIMIT_BYTES: Int = 2 * 1024 * 1024

    // core/debug_traffic.rs: pub const MAX_ENTRIES: usize = 500
    const val DEBUG_TRAFFIC_MAX_ENTRIES: Int = 500

    // ---- config defaults / limits ----

    const val DEFAULT_MODEL: String = "auto"
    const val DEFAULT_LOCALE: String = "zh-CN"
    const val MIN_API_KEY_LENGTH: Int = 8

    // ---- raw config / wire keys ----

    const val KEY_API_KEY: String = "apiKey"
    const val KEY_API_KEYS: String = "apiKeys"
    const val KEY_KEY: String = "key"
    const val KEY_ID: String = "id"
    const val KEY_ENABLED: String = "enabled"
    const val KEY_API_KEY_SET: String = "apiKeySet"
    const val KEY_LOCALE: String = "locale"
    const val KEY_DEFAULT_MODEL: String = "defaultModel"
    const val KEY_LAST_REQUEST_MODEL: String = "lastRequestModel"
    const val KEY_SANITIZE_FINGERPRINTS: String = "sanitizeBlacklistFingerprints"
    const val KEY_DEVELOPER_ROLE_COMPAT: String = "developerRoleCompat"
    const val KEY_DEBUG_MODE: String = "debugMode"
    const val KEY_NEW_ACCOUNTS_DISABLED_BY_DEFAULT: String = "newAccountsDisabledByDefault"
    const val KEY_CODEX_DEFAULT_SERVICE_TIER: String = "codexDefaultServiceTier"
    const val KEY_COUNT: String = "count"
    const val KEY_LIMIT: String = "limit"

    // ---- service tiers (core/service_tier.rs) ----

    const val TIER_DEFAULT: String = "default"
    const val TIER_PRIORITY: String = "priority"
    const val TIER_ULTRAFAST: String = "ultrafast"
    const val TIER_FLEX: String = "flex"

    // POST /api/config only accepts these three normalized tiers (flex is normalized but rejected).
    val VALID_POST_SERVICE_TIERS: Set<String> = setOf(TIER_DEFAULT, TIER_PRIORITY, TIER_ULTRAFAST)

    // ---- exact upstream error text ----

    const val ERROR_API_KEY_TOO_SHORT: String = "API Key 至少需要 8 个字符"
    const val ERROR_BODY_MUST_BE_OBJECT: String = "请求体必须是 JSON 对象"
    const val ERROR_INVALID_JSON_PREFIX: String = "请求体不是合法 JSON: "
    const val ERROR_NEW_ACCOUNTS_NOT_BOOL: String = "newAccountsDisabledByDefault 必须是 true 或 false"
    const val ERROR_TIER_NOT_STRING: String = "codexDefaultServiceTier 必须是字符串（default / priority / ultrafast）"
    const val ERROR_TIER_INVALID: String = "codexDefaultServiceTier 仅支持 default（标准）、priority（快速）或 ultrafast（超高速）"

    // ---- bootstrap section keys, in upstream json!() order ----

    val BOOTSTRAP_SECTION_KEYS: List<String> = listOf(
        "retention",
        "timeouts",
        "streamKeepalive",
        "queue",
        "imageCompress",
        "debug",
        "sanitize",
        "privacy",
        "developerRoleCompat",
        "reasoningCollapse",
        "cors",
        "quotaApi",
        "storage",
        "panelAccount",
        "modelsMetadata",
        "modelPricing",
        "backupProgress",
        "config",
        "webToolEmulation",
        "captcha",
        "oauthSettings",
        "notifications",
        "cloudSync",
        "clientIdentification",
        "usageSchedule",
        "promptRules",
    )

    // Default Json instance (explicitNulls = true). Must NOT be replaced by GatewayJson:
    // GatewayJson has explicitNulls = false, which drops JsonNull fields and would delete empty sections.
    private val WireJson: Json = Json

    // =====================================================================================
    // Bootstrap section unwrap (api/settings_bootstrap.rs read_json)
    // =====================================================================================

    // Mirror of one downstream response as seen by read_json.
    // statusSuccess = resp.status().is_success(); bodyExceedsLimit = to_bytes(.., 2 MiB) returned Err.
    data class BootstrapSectionResponse(
        val statusSuccess: Boolean,
        val body: String?,
        val bodyExceedsLimit: Boolean = false,
    )

    // read_json: any non-2xx, body read failure, over-limit body, or invalid JSON becomes JSON null.
    // For JSON objects carrying {"success": true (boolean literal), "data": ...} only "data" is kept;
    // every other valid JSON value (including {"success": false, ...}, {"success": "true", "data": ...},
    // {"success": true} without a data key, arrays and scalars) is passed through unchanged.
    fun unwrapApiSection(response: BootstrapSectionResponse): JsonElement =
        unwrapApiSectionBody(response.statusSuccess, response.body, response.bodyExceedsLimit)

    fun unwrapApiSectionBody(
        statusSuccess: Boolean,
        body: String?,
        bodyTooLarge: Boolean = false,
    ): JsonElement {
        if (!statusSuccess) return JsonNull
        if (bodyTooLarge || body == null) return JsonNull
        if (strictJsonFailure(body) != null) return JsonNull
        val parsed: JsonElement = try {
            WireJson.parseToJsonElement(body)
        } catch (error: Exception) {
            return JsonNull
        }
        if (parsed is JsonObject && isJsonTrue(parsed["success"]) && parsed.containsKey("data")) {
            return parsed["data"] ?: JsonNull
        }
        return parsed
    }

    // GET /api/settings/bootstrap data object: all 26 keys always present, missing sections are JSON null.
    fun bootstrapData(sections: Map<String, JsonElement?>): JsonObject = buildJsonObject {
        for (key in BOOTSTRAP_SECTION_KEYS) {
            put(key, sections[key] ?: JsonNull)
        }
    }

    fun bootstrapDataFromResponses(responses: Map<String, BootstrapSectionResponse>): JsonObject {
        val sections: MutableMap<String, JsonElement?> = LinkedHashMap()
        for (key in BOOTSTRAP_SECTION_KEYS) {
            val response = responses[key]
            sections[key] = if (response == null) JsonNull else unwrapApiSection(response)
        }
        return bootstrapData(sections)
    }

    // ok_json: {"success": true, "data": data}
    fun bootstrapEnvelope(sections: Map<String, JsonElement?>): JsonObject = buildJsonObject {
        put("success", JsonPrimitive(true))
        put("data", bootstrapData(sections))
    }

    // Serialized with explicit nulls so sections without a payload stay as "key": null.
    fun bootstrapResponseJson(sections: Map<String, JsonElement?>): String =
        WireJson.encodeToString(JsonObject.serializer(), bootstrapEnvelope(sections))

    // api/debug_api.rs bootstrap_snapshot():
    //   normal:   {"debugMode": bool, "count": n, "limit": 500}
    //   degraded: {"debugMode": bool}  (spawn_blocking join failure -> debug_switch_json)
    // Pass count = null for the degraded shape.
    fun debugBootstrapSnapshot(
        debugMode: Boolean,
        count: Int? = null,
        limit: Int = DEBUG_TRAFFIC_MAX_ENTRIES,
    ): JsonObject = buildJsonObject {
        put(KEY_DEBUG_MODE, JsonPrimitive(debugMode))
        if (count != null) {
            put(KEY_COUNT, JsonPrimitive(count))
            put(KEY_LIMIT, JsonPrimitive(limit))
        }
    }

    // =====================================================================================
    // API key masking / detection (core/api_keys.rs, config/load.rs, config/runtime.rs)
    // =====================================================================================

    // core/service_tier.rs normalize: trim, ASCII-only lowercase, alias table. "flex" stays "flex".
    fun normalizeServiceTier(raw: String): String? {
        val normalized = asciiLowercase(raw.trim())
        return when (normalized) {
            "fast", "priority" -> TIER_PRIORITY
            "ultrafast", "ultra_fast", "ultra-fast" -> TIER_ULTRAFAST
            "standard", "default" -> TIER_DEFAULT
            "flex" -> TIER_FLEX
            else -> null
        }
    }

    // core/api_keys.rs mask: first 6 Unicode code points + "..." + last 4 code points.
    // Overlap is intentional for short keys ("abc" -> "abc...abc"); emoji count as one code point.
    fun maskApiKey(key: String): String {
        val points = codePoints(key)
        val head = points.take(6).joinToString(separator = "") { fromCodePoint(it) }
        val tailStart = (points.size - 4).coerceAtLeast(0)
        val tail = points.drop(tailStart).joinToString(separator = "") { fromCodePoint(it) }
        return "$head...$tail"
    }

    // core/api_keys.rs stored_plaintext + runtime.rs masked_api_key:
    //   stored null/empty -> no masked value (JSON null on GET /api/config)
    //   otherwise decrypt(stored.trim()); decrypt failure returns the stored ciphertext itself.
    fun storedPlaintext(stored: String, decrypt: (String) -> String = { it }): String = decrypt(stored.trim())

    fun maskStoredApiKey(stored: String?, decrypt: (String) -> String = { it }): String? {
        if (stored == null || stored.isEmpty()) return null
        return maskApiKey(storedPlaintext(stored, decrypt))
    }

    // core/api_keys.rs active_keys_from (enabled keys only; env key appended last and never duplicated):
    //   raw.apiKeys is a JSON array -> every enabled valid entry (key: non-empty trimmed string;
    //     id: non-empty string, not trimmed; enabled defaults to true unless literal JSON false)
    //   raw.apiKeys is absent or NOT an array -> legacy entry from raw.apiKey (trimmed, non-empty)
    //   an explicit empty apiKeys array does NOT fall back to the legacy apiKey field.
    // Decryption is irrelevant here: unreadable entries remain enabled records upstream.
    fun activeApiKeysFrom(raw: JsonObject): List<String> {
        val array = raw[KEY_API_KEYS] as? JsonArray
        if (array != null) {
            return array.mapNotNull { element ->
                val entry = element as? JsonObject ?: return@mapNotNull null
                val key = stringField(entry, KEY_KEY) ?: return@mapNotNull null
                val id = jsonString(entry[KEY_ID]) ?: return@mapNotNull null
                if (id.isEmpty()) return@mapNotNull null
                if (isJsonFalse(entry[KEY_ENABLED])) return@mapNotNull null
                key
            }
        }
        return listOfNotNull(stringField(raw, KEY_API_KEY))
    }

    // config/runtime.rs api_key_set(): enabled stored keys plus the env fallback key.
    // envApiKey is the resolved env key (caller applies AGENT2API_PROXY_API_KEY > WORKBUDDY_PROXY_API_KEY
    // ordering and trims; see envApiKeyValue for the pure selection helper).
    fun apiKeySetFromRaw(raw: JsonObject, envApiKey: String? = null): Boolean {
        if (activeApiKeysFrom(raw).isNotEmpty()) return true
        return envText(envApiKey) != null
    }

    // config/parse.rs env_api_key_value: first candidate whose trimmed env value is non-empty.
    // Pass values in priority order: agent2ApiKey (AGENT2API_PROXY_API_KEY), workBuddyApiKey (WORKBUDDY_PROXY_API_KEY).
    fun envApiKeyValue(agent2ApiKey: String?, workBuddyApiKey: String?): String? =
        envText(agent2ApiKey) ?: envText(workBuddyApiKey)

    // =====================================================================================
    // Client config read model (GET /api/config; load.rs build + store.rs helpers)
    // =====================================================================================

    // apiKey holds the stored value (envelope or plaintext), exactly like snapshot.api_key.
    // apiKeySet is derived from active keys (raw apiKeys array / legacy apiKey / env), not from apiKey.
    data class ClientConfigState(
        val apiKey: String? = null,
        val apiKeySet: Boolean = false,
        val locale: String = DEFAULT_LOCALE,
        val defaultModel: String = DEFAULT_MODEL,
        val sanitizeBlacklistFingerprints: Boolean = true,
        val newAccountsDisabledByDefault: Boolean = false,
        val codexDefaultServiceTier: String = TIER_DEFAULT,
    )

    // Derives the fields of GET /api/config from raw config plus the three env values that upstream reads:
    //   envApiKey      <- AGENT2API_PROXY_API_KEY / WORKBUDDY_PROXY_API_KEY (already resolved, trimmed here)
    //   envLocale      <- WORKBUDDY_LOCALE        (env wins over raw "locale")
    //   envDefaultModel<- WORKBUDDY_DEFAULT_MODEL (env wins over built-in "auto"; raw "defaultModel" is NEVER read)
    // sanitizeBlacklistFingerprints: only literal JSON booleans count, default true.
    // newAccountsDisabledByDefault: only literal JSON booleans count, default false.
    // codexDefaultServiceTier: non-string / un-normalizable values fall back to "default"; note that a raw
    //   stored "flex" normalizes to "flex" and is echoed back by upstream GET even though POST rejects it.
    fun configStateFromRaw(
        raw: JsonObject,
        envApiKey: String? = null,
        envLocale: String? = null,
        envDefaultModel: String? = null,
    ): ClientConfigState {
        val apiKey = stringField(raw, KEY_API_KEY) ?: envText(envApiKey)
        val locale = envText(envLocale) ?: stringField(raw, KEY_LOCALE) ?: DEFAULT_LOCALE
        val defaultModel = envText(envDefaultModel) ?: DEFAULT_MODEL
        val sanitize = jsonBool(raw[KEY_SANITIZE_FINGERPRINTS]) ?: true
        val newAccountsDisabled = jsonBool(raw[KEY_NEW_ACCOUNTS_DISABLED_BY_DEFAULT]) ?: false
        val tier = jsonString(raw[KEY_CODEX_DEFAULT_SERVICE_TIER])?.let { normalizeServiceTier(it) } ?: TIER_DEFAULT
        return ClientConfigState(
            apiKey = apiKey,
            apiKeySet = apiKeySetFromRaw(raw, envApiKey),
            locale = locale,
            defaultModel = defaultModel,
            sanitizeBlacklistFingerprints = sanitize,
            newAccountsDisabledByDefault = newAccountsDisabled,
            codexDefaultServiceTier = tier,
        )
    }

    // GET /api/config data: apiKey is masked (or null), plus apiKeySet, locale, defaultModel,
    // sanitizeBlacklistFingerprints, newAccountsDisabledByDefault, codexDefaultServiceTier.
    fun getConfigResponse(state: ClientConfigState, decrypt: (String) -> String = { it }): JsonObject = buildJsonObject {
        val masked = maskStoredApiKey(state.apiKey, decrypt)
        put(KEY_API_KEY, if (masked == null) JsonNull else JsonPrimitive(masked))
        put(KEY_API_KEY_SET, JsonPrimitive(state.apiKeySet))
        put(KEY_LOCALE, JsonPrimitive(state.locale))
        put(KEY_DEFAULT_MODEL, JsonPrimitive(state.defaultModel))
        put(KEY_SANITIZE_FINGERPRINTS, JsonPrimitive(state.sanitizeBlacklistFingerprints))
        put(KEY_NEW_ACCOUNTS_DISABLED_BY_DEFAULT, JsonPrimitive(state.newAccountsDisabledByDefault))
        put(KEY_CODEX_DEFAULT_SERVICE_TIER, JsonPrimitive(state.codexDefaultServiceTier))
    }

    // POST|PUT /api/config success data: apiKeySet, locale, defaultModel, newAccountsDisabledByDefault,
    // codexDefaultServiceTier. Deliberately no masked apiKey and no sanitizeBlacklistFingerprints.
    fun postConfigResponse(state: ClientConfigState): JsonObject = buildJsonObject {
        put(KEY_API_KEY_SET, JsonPrimitive(state.apiKeySet))
        put(KEY_CODEX_DEFAULT_SERVICE_TIER, JsonPrimitive(state.codexDefaultServiceTier))
        put(KEY_DEFAULT_MODEL, JsonPrimitive(state.defaultModel))
        put(KEY_LOCALE, JsonPrimitive(state.locale))
        put(KEY_NEW_ACCOUNTS_DISABLED_BY_DEFAULT, JsonPrimitive(state.newAccountsDisabledByDefault))
    }

    // =====================================================================================
    // POST|PUT /api/config validation (api/config_api.rs)
    // =====================================================================================

    sealed interface ApiKeyUpdate {
        data class Set(val value: String) : ApiKeyUpdate
        data object Clear : ApiKeyUpdate
    }

    // Mutations accepted by POST /api/config, all fields optional.
    //   apiKey: null -> Clear; non-empty JSON string -> Set (verbatim, NOT trimmed; >= 8 code points)
    //   locale: JSON string, non-empty (NOT trimmed; " " is accepted), otherwise ignored
    //   newAccountsDisabledByDefault: JSON boolean only
    //   codexDefaultServiceTier: JSON string only; empty/whitespace -> "default"; normalize() must be
    //     one of default|priority|ultrafast (so "flex" is rejected with ERROR_TIER_INVALID)
    data class ConfigPatch(
        val apiKey: ApiKeyUpdate? = null,
        val locale: String? = null,
        val newAccountsDisabledByDefault: Boolean? = null,
        val codexDefaultServiceTier: String? = null,
    ) {
        val isEmpty: Boolean
            get() = apiKey == null && locale == null && newAccountsDisabledByDefault == null && codexDefaultServiceTier == null
    }

    sealed class ConfigBody {
        data class Parsed(val body: JsonObject) : ConfigBody()
        data class Rejected(val status: Int, val error: String) : ConfigBody()
    }

    // http.rs parse_body: lossy UTF-8, trim, empty body -> empty JSON object; invalid JSON -> 400 with
    // prefix "请求体不是合法 JSON: "; valid non-object JSON -> 400 "请求体必须是 JSON 对象".
    fun parseConfigBody(rawText: String?): ConfigBody {
        val text = (rawText ?: "").trim()
        if (text.isEmpty()) return ConfigBody.Parsed(JsonObject(emptyMap()))
        strictJsonFailure(text)?.let { return ConfigBody.Rejected(400, ERROR_INVALID_JSON_PREFIX + it) }
        return try {
            val element = WireJson.parseToJsonElement(text)
            if (element is JsonObject) ConfigBody.Parsed(element) else ConfigBody.Rejected(400, ERROR_BODY_MUST_BE_OBJECT)
        } catch (error: Exception) {
            ConfigBody.Rejected(400, ERROR_INVALID_JSON_PREFIX + jsonErrorDetail(error))
        }
    }

    // Same as parseConfigBody over raw HTTP bytes (String.from_utf8_lossy).
    fun parseConfigBodyBytes(bytes: ByteArray?): ConfigBody =
        parseConfigBody(bytes?.let { String(it, Charsets.UTF_8) })

    sealed interface ConfigPostEvaluation {
        data class Applied(val patch: ConfigPatch) : ConfigPostEvaluation

        // Upstream applies fields in order apiKey -> locale -> newAccountsDisabledByDefault ->
        // codexDefaultServiceTier and persists each before validating the next one, so a later 400 does
        // NOT roll back earlier mutations. applied carries those mutations exactly as upstream leaves them.
        data class Rejected(val status: Int, val error: String, val applied: ConfigPatch) : ConfigPostEvaluation
    }

    // Top-level equivalent of post_config: parse body text then evaluate.
    fun evaluateConfigPost(rawText: String?): ConfigPostEvaluation = when (val body = parseConfigBody(rawText)) {
        is ConfigBody.Parsed -> evaluateConfigPostObject(body.body)
        is ConfigBody.Rejected -> ConfigPostEvaluation.Rejected(body.status, body.error, ConfigPatch())
    }

    fun evaluateConfigPostBytes(bytes: ByteArray?): ConfigPostEvaluation = when (val body = parseConfigBodyBytes(bytes)) {
        is ConfigBody.Parsed -> evaluateConfigPostObject(body.body)
        is ConfigBody.Rejected -> ConfigPostEvaluation.Rejected(body.status, body.error, ConfigPatch())
    }

    // Evaluation order and error precedence match upstream exactly:
    //   1. apiKey           -> invalid type, or string shorter than 8 code points: 400 ERROR_API_KEY_TOO_SHORT
    //   2. locale           -> ignored unless non-empty JSON string (never fails)
    //   3. newAccounts...   -> present but not literal JSON boolean (incl. null): 400 ERROR_NEW_ACCOUNTS_NOT_BOOL
    //   4. codexDefault...  -> present but not JSON string (incl. null): 400 ERROR_TIER_NOT_STRING;
    //                          not in allowed normalized set: 400 ERROR_TIER_INVALID
    // An apiKey validation failure stops evaluation before locale and later fields are even looked at.
    fun evaluateConfigPostObject(body: JsonObject): ConfigPostEvaluation {
        var patch = ConfigPatch()

        // 1. apiKey
        if (body.containsKey(KEY_API_KEY)) {
            val rawKey = body[KEY_API_KEY]
            when {
                rawKey is JsonNull -> patch = patch.copy(apiKey = ApiKeyUpdate.Clear)
                rawKey is JsonPrimitive && rawKey.isString -> {
                    val text = rawKey.content
                    if (codePointCount(text) < MIN_API_KEY_LENGTH) {
                        return ConfigPostEvaluation.Rejected(400, ERROR_API_KEY_TOO_SHORT, patch)
                    }
                    // Stored verbatim: upstream does not trim apiKey before set_api_key.
                    patch = patch.copy(apiKey = ApiKeyUpdate.Set(text))
                }
                else -> return ConfigPostEvaluation.Rejected(400, ERROR_API_KEY_TOO_SHORT, patch)
            }
        }

        // 2. locale: only a non-empty JSON string is applied; everything else is silently ignored.
        val rawLocale = body[KEY_LOCALE]
        if (rawLocale is JsonPrimitive && rawLocale !is JsonNull && rawLocale.isString && rawLocale.content.isNotEmpty()) {
            patch = patch.copy(locale = rawLocale.content)
        }

        // 3. newAccountsDisabledByDefault: present value must be a literal JSON boolean.
        if (body.containsKey(KEY_NEW_ACCOUNTS_DISABLED_BY_DEFAULT)) {
            val disabled = jsonBool(body[KEY_NEW_ACCOUNTS_DISABLED_BY_DEFAULT])
                ?: return ConfigPostEvaluation.Rejected(400, ERROR_NEW_ACCOUNTS_NOT_BOOL, patch)
            patch = patch.copy(newAccountsDisabledByDefault = disabled)
        }

        // 4. codexDefaultServiceTier: present value must be a JSON string; blank -> "default";
        //    normalized value must be one of default / priority / ultrafast.
        if (body.containsKey(KEY_CODEX_DEFAULT_SERVICE_TIER)) {
            val text = jsonString(body[KEY_CODEX_DEFAULT_SERVICE_TIER])
                ?: return ConfigPostEvaluation.Rejected(400, ERROR_TIER_NOT_STRING, patch)
            val normalized = if (text.trim().isEmpty()) TIER_DEFAULT else normalizeServiceTier(text)
            if (normalized == null || normalized !in VALID_POST_SERVICE_TIERS) {
                return ConfigPostEvaluation.Rejected(400, ERROR_TIER_INVALID, patch)
            }
            patch = patch.copy(codexDefaultServiceTier = normalized)
        }

        return ConfigPostEvaluation.Applied(patch)
    }

    // Applies an accepted patch (or the non-empty applied part of a rejected request) to the read model.
    // apiKey Set stores the value as given and marks apiKeySet = true; Clear drops the top-level key and
    // marks apiKeySet = false. If the raw config may still hold enabled entries in "apiKeys" or an env key
    // exists, callers should recompute apiKeySet = apiKeySetFromRaw(readRawConfig(), envApiKey) instead.
    // Encryption of apiKey (enc1: envelope) is out of scope; the caller seals before storing.
    fun applyConfigPatch(state: ClientConfigState, patch: ConfigPatch): ClientConfigState {
        var next = state
        when (val update = patch.apiKey) {
            null -> Unit
            is ApiKeyUpdate.Set -> next = next.copy(apiKey = update.value, apiKeySet = true)
            ApiKeyUpdate.Clear -> next = next.copy(apiKey = null, apiKeySet = false)
        }
        patch.locale?.let { next = next.copy(locale = it) }
        patch.newAccountsDisabledByDefault?.let { next = next.copy(newAccountsDisabledByDefault = it) }
        patch.codexDefaultServiceTier?.let { next = next.copy(codexDefaultServiceTier = it) }
        return next
    }

    // =====================================================================================
    // Internal helpers
    // =====================================================================================

    // string_field / env_text shared shape: JSON string (or env string) -> trim -> non-empty.
    private fun stringField(raw: JsonObject, key: String): String? {
        val text = jsonString(raw[key]) ?: return null
        val trimmed = text.trim()
        return trimmed.takeIf { it.isNotEmpty() }
    }

    private fun envText(value: String?): String? {
        val trimmed = value?.trim() ?: return null
        return trimmed.takeIf { it.isNotEmpty() }
    }

    private fun jsonString(element: JsonElement?): String? {
        if (element !is JsonPrimitive || element is JsonNull || !element.isString) return null
        return element.content
    }

    // serde Value::as_bool: only literal JSON booleans, never strings or numbers.
    private fun jsonBool(element: JsonElement?): Boolean? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive is JsonNull || primitive.isString) return null
        return when (primitive.content) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }

    private fun isJsonTrue(element: JsonElement?): Boolean {
        val primitive = element as? JsonPrimitive ?: return false
        return primitive !is JsonNull && !primitive.isString && primitive.content == "true"
    }

    private fun isJsonFalse(element: JsonElement?): Boolean {
        val primitive = element as? JsonPrimitive ?: return false
        return primitive !is JsonNull && !primitive.isString && primitive.content == "false"
    }

    private fun asciiLowercase(text: String): String = buildString(text.length) {
        for (ch in text) append(if (ch in 'A'..'Z') ch + 32 else ch)
    }

    private fun codePoints(text: String): List<Int> {
        val points = ArrayList<Int>(text.length)
        var index = 0
        while (index < text.length) {
            val point = Character.codePointAt(text, index)
            points.add(point)
            index += Character.charCount(point)
        }
        return points
    }

    private fun codePointCount(text: String): Int = codePoints(text).size

    private fun fromCodePoint(point: Int): String = String(Character.toChars(point))

    // kotlinx.serialization accepts unquoted literals as strings even with isLenient = false
    // (verified on kotlinx-serialization-json 1.7.3 / Kotlin 2.1.0: Json.parseToJsonElement("not-json")
    // yields the JSON string "not-json"), while serde_json rejects them. To keep upstream
    // parse_body ("invalid JSON" -> 400) and read_json (invalid JSON -> JSON null) semantics, scan the
    // text with a small serde-compatible well-formedness check before handing it to kotlinx.
    private const val MAX_JSON_DEPTH = 128

    private fun strictJsonFailure(text: String): String? = StrictJsonScanner(text).validate()

    private class StrictJsonScanner(private val text: String) {
        private var index = 0

        fun validate(): String? {
            skipWhitespace()
            parseValue(0)?.let { return it }
            skipWhitespace()
            return if (index == text.length) null else "trailing characters at offset $index"
        }

        private fun fail(message: String): String = "$message at offset $index"

        private fun skipWhitespace() {
            while (index < text.length && text[index] in " \t\n\r") index += 1
        }

        private fun parseValue(depth: Int): String? {
            if (depth > MAX_JSON_DEPTH) return fail("recursion limit exceeded")
            if (index >= text.length) return fail("expected a JSON value")
            val ch = text[index]
            return when {
                ch == '{' -> parseObject(depth)
                ch == '[' -> parseArray(depth)
                ch == '"' -> parseString()
                ch == 't' -> parseLiteral("true")
                ch == 'f' -> parseLiteral("false")
                ch == 'n' -> parseLiteral("null")
                ch == '-' || ch in '0'..'9' -> parseNumber()
                else -> fail("expected a JSON value")
            }
        }

        private fun parseLiteral(literal: String): String? {
            if (!text.startsWith(literal, index)) return fail("invalid literal")
            index += literal.length
            return null
        }

        private fun parseNumber(): String? {
            if (text[index] == '-') index += 1
            if (index >= text.length) return fail("invalid number")
            if (text[index] == '0') {
                index += 1
            } else if (text[index] in '1'..'9') {
                while (index < text.length && text[index] in '0'..'9') index += 1
            } else {
                return fail("invalid number")
            }
            if (index < text.length && text[index] == '.') {
                index += 1
                if (index >= text.length || text[index] !in '0'..'9') return fail("invalid number")
                while (index < text.length && text[index] in '0'..'9') index += 1
            }
            if (index < text.length && (text[index] == 'e' || text[index] == 'E')) {
                index += 1
                if (index < text.length && (text[index] == '+' || text[index] == '-')) index += 1
                if (index >= text.length || text[index] !in '0'..'9') return fail("invalid number")
                while (index < text.length && text[index] in '0'..'9') index += 1
            }
            return null
        }

        private fun parseString(): String? {
            index += 1
            while (index < text.length) {
                val ch = text[index]
                when {
                    ch == '"' -> {
                        index += 1
                        return null
                    }
                    ch == '\\' -> {
                        index += 1
                        if (index >= text.length) return fail("unterminated string")
                        when (text[index]) {
                            '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> index += 1
                            'u' -> {
                                if (index + 4 >= text.length) return fail("invalid unicode escape")
                                for (offset in 1..4) {
                                    if (!isHexDigit(text[index + offset])) return fail("invalid unicode escape")
                                }
                                index += 5
                            }
                            else -> return fail("invalid escape")
                        }
                    }
                    ch < ' ' -> return fail("control character in string")
                    else -> index += 1
                }
            }
            return fail("unterminated string")
        }

        private fun parseObject(depth: Int): String? {
            index += 1
            skipWhitespace()
            if (index < text.length && text[index] == '}') {
                index += 1
                return null
            }
            while (true) {
                skipWhitespace()
                if (index >= text.length || text[index] != '"') return fail("expected a string key")
                parseString()?.let { return it }
                skipWhitespace()
                if (index >= text.length || text[index] != ':') return fail("expected ':'")
                index += 1
                skipWhitespace()
                parseValue(depth + 1)?.let { return it }
                skipWhitespace()
                if (index >= text.length) return fail("expected ',' or '}'")
                when {
                    text[index] == ',' -> index += 1
                    text[index] == '}' -> {
                        index += 1
                        return null
                    }
                    else -> return fail("expected ',' or '}'")
                }
            }
        }

        private fun parseArray(depth: Int): String? {
            index += 1
            skipWhitespace()
            if (index < text.length && text[index] == ']') {
                index += 1
                return null
            }
            while (true) {
                skipWhitespace()
                parseValue(depth + 1)?.let { return it }
                skipWhitespace()
                if (index >= text.length) return fail("expected ',' or ']'")
                when {
                    text[index] == ',' -> index += 1
                    text[index] == ']' -> {
                        index += 1
                        return null
                    }
                    else -> return fail("expected ',' or ']'")
                }
            }
        }

        private fun isHexDigit(ch: Char): Boolean = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'
    }

    private fun jsonErrorDetail(error: Exception): String =
        error.message?.lineSequence()?.firstOrNull { it.isNotBlank() } ?: "invalid JSON"
}