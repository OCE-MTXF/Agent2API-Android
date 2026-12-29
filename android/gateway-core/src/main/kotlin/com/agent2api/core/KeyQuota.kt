package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Pure port of upstream v3.7.6 `api/quota.rs` + the usage-reading helpers in
 * `core/usage_records.rs` / `core/account_order_balance.rs`.
 *
 * Nothing here touches storage, routing, HTTP or coroutines. The caller supplies
 * the account list and the cached usage records and receives a redacted snapshot.
 * See `android/.scratch/team/reports/subagent-quota-api.md` for file:line mapping.
 */

/** One routable account exposed to the quota snapshot. */
data class QuotaAccount(
    val id: String,
    val provider: String,
    val enabled: Boolean = true,
    val hasCredentials: Boolean = true,
    val isGuest: Boolean = false,
    val usageConfigKey: String? = null,
)

/**
 * The subset of an upstream `UsageRecord` that quota aggregation needs.
 * [usage] is the cached provider usage JSON (`quotaSources` / `windows` / `unit`).
 */
data class QuotaUsageRecord(
    val usage: JsonObject? = null,
    val error: String? = null,
    val lastSuccessAt: Long = 0L,
    val queryConfig: String = "",
)

/**
 * Provider/account scope filter for one request. A `null` filter means "unscoped"
 * (upstream `scope: Option<&KeyScope>`). Compose with the shared key-scope port:
 *
 * ```
 * val filter = scope?.let { s ->
 *     QuotaScopeFilter { provider, accountId -> s.allowsProvider(provider) && s.allowsAccount(accountId) }
 * }
 * ```
 */
fun interface QuotaScopeFilter {
    fun allows(provider: String, accountId: String): Boolean

    companion object {
        /** Mirrors upstream `None` scope: every provider/account allowed. */
        val UNRESTRICTED: QuotaScopeFilter = QuotaScopeFilter { _, _ -> true }
    }
}

/** One provider entry in `GET /v1/quota`. All fields are always serialized (null included). */
data class ProviderQuotaSummary(
    val remaining: Double?,
    val total: Double?,
    val unit: String?,
    val ratio: Double?,
    val updatedAt: Long?,
    val accounts: Int,
    val accountsWithReading: Int,
    val stale: Boolean,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("remaining", remaining?.let { JsonPrimitive(it) } ?: JsonNull)
        put("total", total?.let { JsonPrimitive(it) } ?: JsonNull)
        put("unit", unit?.let { JsonPrimitive(it) } ?: JsonNull)
        put("ratio", ratio?.let { JsonPrimitive(it) } ?: JsonNull)
        put("updatedAt", updatedAt?.let { JsonPrimitive(it) } ?: JsonNull)
        put("accounts", JsonPrimitive(accounts))
        put("accountsWithReading", JsonPrimitive(accountsWithReading))
        put("stale", JsonPrimitive(stale))
    }
}

/** Redacted `GET /v1/quota` body: `{"providers": {<provider-id>: {...}}}`. */
data class QuotaSnapshot(val providers: Map<String, ProviderQuotaSummary>) {
    fun toJson(): JsonObject = buildJsonObject {
        put(
            "providers",
            buildJsonObject {
                providers.toSortedMap().forEach { (provider, summary) ->
                    put(provider, summary.toJson())
                }
            },
        )
    }

    fun toJsonString(): String = toJson().toString()
}

/** Result of parsing the admin `PUT` body for `quotaApiEnabled`. */
sealed interface QuotaSettingParse {
    data class Valid(val enabled: Boolean) : QuotaSettingParse

    data class Invalid(val message: String) : QuotaSettingParse
}

/** Raw reading extraction from a provider usage JSON object. */
object QuotaUsage {

    /** `extract_remaining` result. `remaining == null && !unlimited` means "no scalar reading". */
    data class Remaining(val remaining: Double?, val unlimited: Boolean)

    /** `AccountSortBalance`: comparable scalar reading after unit normalization. */
    data class Balance(val remaining: Double?, val unit: String, val unlimited: Boolean) {
        fun comparable(): Double? {
            if (unlimited || unit.isEmpty() || unit == "%") return null
            val value = remaining ?: return null
            return value.takeIf { it.isFinite() }
        }
    }

    /** Strictly parsed `QuotaSource` row (serde-compatible field validation). */
    data class Source(
        val id: String,
        val unit: String,
        val remaining: Double?,
        val total: Double?,
        val resetsAt: Long,
        val hasWindow: Boolean,
        val unlimited: Boolean,
        val localOnly: Boolean,
        val localEstimate: Boolean,
    )

    private val SOURCE_STRING_FIELDS = listOf("provider", "channel", "planId", "planName", "unit")
    private val SOURCE_NUMBER_FIELDS =
        listOf("remaining", "total", "used", "remainingPercent", "expiresAmount")
    private val SOURCE_INT_FIELDS = listOf("startsAt", "endsAt", "resetsAt", "expiresAt")
    private val SOURCE_BOOL_FIELDS = listOf("unlimited", "localEstimate", "localOnly")

    /**
     * Port of `core/limiter/sources.rs::parse`: every row must deserialize as a
     * `QuotaSource` (required `id`/`label`, typed optional fields), then rows with
     * an empty id or id longer than 512 UTF-8 bytes are dropped. Unknown fields are
     * ignored, matching serde's default.
     */
    fun parseSources(usage: JsonObject): List<Source> {
        val rows = usage["quotaSources"] as? JsonArray ?: return emptyList()
        val sources = ArrayList<Source>(rows.size)
        for (row in rows) {
            val obj = row as? JsonObject ?: continue
            val id = strictString(obj["id"]) ?: continue
            strictString(obj["label"]) ?: continue

            var valid = true
            for (key in SOURCE_STRING_FIELDS) {
                if (obj.containsKey(key) && strictString(obj[key]) == null) {
                    valid = false
                    break
                }
            }
            if (!valid) continue
            for (key in SOURCE_NUMBER_FIELDS) {
                if (obj.containsKey(key)) {
                    val value = obj[key]
                    if (value !is JsonNull && jsonDouble(value) == null) {
                        valid = false
                        break
                    }
                }
            }
            if (!valid) continue
            for (key in SOURCE_INT_FIELDS) {
                if (obj.containsKey(key)) {
                    val value = obj[key]
                    if (value !is JsonNull && jsonLong(value) == null) {
                        valid = false
                        break
                    }
                }
            }
            if (!valid) continue
            for (key in SOURCE_BOOL_FIELDS) {
                if (obj.containsKey(key) && strictBool(obj[key]) == null) {
                    valid = false
                    break
                }
            }
            if (!valid) continue
            val models = obj["models"]
            if (models != null) {
                if (models !is JsonArray || models.any { strictString(it) == null }) continue
            }
            var hasWindow = false
            if (obj.containsKey("window")) {
                when (val window = obj["window"]) {
                    is JsonObject -> hasWindow = true
                    is JsonNull -> Unit
                    else -> valid = false
                }
            }
            if (!valid) continue
            if (id.toByteArray(Charsets.UTF_8).size !in 1..512) continue

            sources += Source(
                id = id,
                unit = strictString(obj["unit"]) ?: "",
                remaining = jsonDouble(obj["remaining"]),
                total = jsonDouble(obj["total"]),
                resetsAt = jsonLong(obj["resetsAt"]) ?: 0L,
                hasWindow = hasWindow,
                unlimited = strictBool(obj["unlimited"]) ?: false,
                localOnly = strictBool(obj["localOnly"]) ?: false,
                localEstimate = strictBool(obj["localEstimate"]) ?: false,
            )
        }
        return sources
    }

    /** Port of `usage_records.rs::extract_remaining` (lines 421-483). */
    fun extractRemaining(usage: JsonObject): Remaining {
        val fields = usage
        if (jsTruthy(fields["unlimited"])) return Remaining(null, true)
        if (fields.containsKey("totalLeft")) return Remaining(finiteNumber(fields["totalLeft"]), false)
        if (fields.containsKey("available")) return Remaining(finiteNumber(fields["available"]), false)

        val topUnit = strictString(fields["unit"]) ?: ""
        if (keyQuotaIsPercentUnit(topUnit)) return Remaining(null, false)

        val sources = nonLocalSources(fields)
        val account = sources.firstOrNull { strictString(it["id"]) == "account" }
        if (account != null) {
            if (jsTruthy(account["unlimited"])) return Remaining(null, true)
            val unit = strictString(account["unit"]) ?: topUnit
            if (keyQuotaIsPercentUnit(unit)) return Remaining(null, false)
            return Remaining(finiteNumber(account["remaining"]), false)
        }

        if (sources.size == 1) {
            val source = sources[0]
            if (jsTruthy(source["unlimited"])) return Remaining(null, true)
            val unit = strictString(source["unit"]) ?: topUnit
            val rolling = (finiteNumber(source["resetsAt"]) ?: 0.0) > 0.0
            if (!keyQuotaIsPercentUnit(unit) && !rolling) {
                return Remaining(finiteNumber(source["remaining"]), false)
            }
            return Remaining(null, false)
        }
        if (sources.isNotEmpty()) return Remaining(null, false)

        val window = singleScalarWindow(fields, topUnit) ?: return Remaining(null, false)
        if (jsTruthy(window["unlimited"])) return Remaining(null, true)
        val remaining = finiteNumber(window["remaining"]) ?: finiteNumber(window["balance"])
        return Remaining(remaining, false)
    }

    /** Port of `usage_records.rs::extract_unit` (lines 485-531). */
    fun extractUnit(usage: JsonObject): String {
        val direct = strictString(usage["unit"])?.trim()
        if (!direct.isNullOrEmpty()) return direct

        val sources = nonLocalSources(usage)
        val account = sources.firstOrNull { strictString(it["id"]) == "account" }
        if (account != null) {
            val unit = strictString(account["unit"])?.trim()
            if (!unit.isNullOrEmpty()) return unit
        }
        if (!usage.containsKey("totalLeft") && !usage.containsKey("available")) {
            if (sources.size == 1) {
                val unit = strictString(sources[0]["unit"])?.trim()
                if (!unit.isNullOrEmpty()) return unit
            }
            if (sources.isEmpty()) {
                val window = singleScalarWindow(usage, "")
                val windowUnit = strictString(window?.get("unit"))?.trim()
                if (!windowUnit.isNullOrEmpty()) return windowUnit
            }
        }
        // Upstream usage_records.rs:479-483: totalLeft without any explicit unit
        // falls back to credits ("积分").
        return if (usage.containsKey("totalLeft")) "积分" else ""
    }

    /** Port of `AccountSortBalance::from_usage` (normalizes credit/credits to 积分). */
    fun balance(usage: JsonObject): Balance {
        val reading = extractRemaining(usage)
        val rawUnit = extractUnit(usage)
        val unit = if (keyQuotaAsciiEquals(rawUnit, "credit") ||
            keyQuotaAsciiEquals(rawUnit, "credits")
        ) {
            "积分"
        } else {
            rawUnit
        }
        return Balance(reading.remaining, unit, reading.unlimited)
    }

    /** Port of `quota.rs::primary_total` (lines 181-208). */
    fun primaryTotal(usage: JsonObject, balance: Balance = balance(usage)): Double? {
        if (usage.containsKey("available") || usage.containsKey("totalLeft")) return null
        val remaining = balance.comparable() ?: return null

        val accountSources = parseSources(usage).filter { it.id == "account" }
        if (accountSources.size != 1) return null
        val source = accountSources[0]
        val sameUnit = source.unit == balance.unit ||
            ((keyQuotaAsciiEquals(source.unit, "credit") ||
                keyQuotaAsciiEquals(source.unit, "credits")) && balance.unit == "积分")
        val sourceRemaining = source.remaining ?: return null
        if (sourceRemaining != remaining || !sameUnit) return null
        if (source.unlimited || source.localOnly || source.localEstimate) return null
        if (source.resetsAt > 0L || source.hasWindow) return null
        val total = source.total ?: return null
        return total.takeIf { it.isFinite() && it > 0.0 }
    }

    /** `non_local_sources`: raw JSON rows, localOnly/localEstimate == true excluded. */
    private fun nonLocalSources(fields: JsonObject): List<JsonObject> {
        val rows = fields["quotaSources"] as? JsonArray ?: return emptyList()
        return rows.mapNotNull { it as? JsonObject }.filter {
            strictBool(it["localOnly"]) != true && strictBool(it["localEstimate"]) != true
        }
    }

    /**
     * `single_scalar_window`: exactly one non-aside row in `windows`, and it must
     * not look like a percent/grouped/cycle/rolling window.
     */
    private fun singleScalarWindow(fields: JsonObject, topUnit: String): JsonObject? {
        val windows = fields["windows"] as? JsonArray ?: return null
        val primary = windows.mapNotNull { it as? JsonObject }
            .filter { strictBool(it["aside"]) != true }
        if (primary.size != 1) return null
        val window = primary[0]
        val unit = strictString(window["unit"]) ?: topUnit
        val grouped = !(strictString(window["group"]) ?: "").isBlank()
        val cycle = !(strictString(window["window"]) ?: "").isBlank()
        val hasPercent = finiteNumber(window["remainingPercent"]) != null
        val rolling = (finiteNumber(window["resetsAt"]) ?: 0.0) > 0.0
        if (keyQuotaIsPercentUnit(unit) || grouped || cycle || hasPercent || rolling) return null
        return window
    }
}

/**
 * Endpoint-level helpers: setting envelope, disabled gate, ordering and the
 * snapshot entry point. Mirrors `api/quota.rs` lines 16-176.
 */
object KeyQuota {
    const val SETTING_KEY = "quotaApiEnabled"
    const val DISABLED_CODE = "quota_api_disabled"
    const val DISABLED_MESSAGE = "额度快照 API 未启用，请先在管理面开启 quotaApiEnabled"
    const val INVALID_SETTING_MESSAGE = "quotaApiEnabled 必须是 true 或 false"

    fun disabledError(): GatewayError =
        GatewayError(403, DISABLED_MESSAGE, code = DISABLED_CODE)

    fun invalidSettingError(): GatewayError = GatewayError(400, INVALID_SETTING_MESSAGE)

    /** Upstream quota.rs:21-28 throws before building anything. */
    fun checkEnabled(enabled: Boolean) {
        if (!enabled) throw disabledError()
    }

    /** Body of `GET /api/quota` settings (caller adds the envelope). */
    fun readSetting(enabled: Boolean): JsonObject = buildJsonObject {
        put(SETTING_KEY, enabled)
    }

    /**
     * Upstream `PUT` accepts only a JSON boolean under `quotaApiEnabled`; strings
     * (`"true"`), numbers and null are rejected with a management 400.
     */
    fun parseSetting(body: JsonObject): QuotaSettingParse {
        val element = body[SETTING_KEY]
        val primitive = element as? JsonPrimitive
        val enabled = if (primitive == null || primitive is JsonNull || primitive.isString) {
            null
        } else {
            when (primitive.content) {
                "true" -> true
                "false" -> false
                else -> null
            }
        }
        return if (enabled != null) {
            QuotaSettingParse.Valid(enabled)
        } else {
            QuotaSettingParse.Invalid(INVALID_SETTING_MESSAGE)
        }
    }

    /**
     * Enforces upstream ordering: authenticate first, then the quota-enabled gate,
     * then produce the body. `authenticate` errors therefore win over the 403 when
     * both conditions fail. Kept pure so route code can supply the real key check.
     */
    fun <A> serve(enabled: Boolean, authenticate: () -> A, respond: (A) -> JsonObject): JsonObject {
        val access = authenticate()
        checkEnabled(enabled)
        return respond(access)
    }

    /**
     * Applies the quota visibility filter (`account_visible`) before aggregation.
     * Callers should pass the upstream rule:
     * `{ provider -> provider.startsWith("custom-") || providers.isExecutableProvider(provider) }`.
     */
    fun buildForRequest(
        accounts: List<QuotaAccount>,
        records: Map<String, QuotaUsageRecord>,
        scope: QuotaScopeFilter? = null,
        isVisibleProvider: (String) -> Boolean,
    ): QuotaSnapshot = build(accounts.filter { isVisibleProvider(it.provider) }, records, scope)

    /** Port of `build_quota` (quota.rs:83-176). */
    fun build(
        accounts: List<QuotaAccount>,
        records: Map<String, QuotaUsageRecord>,
        scope: QuotaScopeFilter? = null,
    ): QuotaSnapshot {
        val totals = LinkedHashMap<String, ProviderTotal>()
        for (account in accounts) {
            if (!account.enabled || !account.hasCredentials || account.isGuest) continue
            if (account.id.isEmpty()) continue
            val provider = account.provider
            val id = account.id
            if (scope != null && !scope.allows(provider, id)) continue

            val total = totals.getOrPut(provider) { ProviderTotal() }
            total.accounts += 1
            if (total.accounts == 1) total.totalComplete = true

            val record = records[id]
            if (record == null) {
                total.stale = true
                continue
            }
            if (record.error != null ||
                (record.queryConfig.isNotEmpty() && account.usageConfigKey != record.queryConfig)
            ) {
                total.stale = true
            }
            val usage = record.usage
            if (usage == null || record.lastSuccessAt <= 0L) {
                total.stale = true
                continue
            }
            val balance = QuotaUsage.balance(usage)
            val remaining = balance.comparable()
            if (remaining == null) {
                total.stale = true
                continue
            }

            total.accountsWithReading += 1
            total.remaining += remaining
            if (record.lastSuccessAt > total.updatedAt) total.updatedAt = record.lastSuccessAt
            val currentUnit = total.unit
            if (currentUnit.isNullOrEmpty()) {
                total.unit = balance.unit
            } else if (currentUnit != balance.unit) {
                total.incompatibleUnits = true
            }
            val primary = QuotaUsage.primaryTotal(usage, balance)
            if (primary != null) {
                total.total += primary
            } else {
                total.totalComplete = false
            }
        }

        val providers = LinkedHashMap<String, ProviderQuotaSummary>()
        for ((provider, value) in totals) {
            val complete = value.accountsWithReading == value.accounts && !value.incompatibleUnits
            val remaining = (if (complete) value.remaining else null)?.takeIf { it.isFinite() }
            val total = (if (value.totalComplete && remaining != null) value.total else null)
                ?.takeIf { it.isFinite() && it > 0.0 }
            val ratio = if (remaining != null && total != null) {
                (remaining / total).coerceIn(0.0, 1.0).takeIf { it.isFinite() }
            } else {
                null
            }
            providers[provider] = ProviderQuotaSummary(
                remaining = remaining,
                total = total,
                unit = value.unit?.takeIf { it.isNotEmpty() },
                ratio = ratio,
                updatedAt = if (value.updatedAt > 0L) value.updatedAt else null,
                accounts = value.accounts,
                accountsWithReading = value.accountsWithReading,
                stale = value.stale,
            )
        }
        return QuotaSnapshot(providers.toSortedMap())
    }

    private class ProviderTotal {
        var accounts: Int = 0
        var accountsWithReading: Int = 0
        var remaining: Double = 0.0
        var total: Double = 0.0
        var unit: String? = null
        var updatedAt: Long = 0L
        var stale: Boolean = false
        var totalComplete: Boolean = false
        var incompatibleUnits: Boolean = false
    }
}

// ---- usage_records.rs helper ports -------------------------------------------------

/** `finite_number`: JSON number, or trimmed string parsed as f64; finite only. */
private fun finiteNumber(element: JsonElement?): Double? {
    val primitive = element as? JsonPrimitive ?: return null
    if (primitive is JsonNull) return null
    val raw = if (primitive.isString) primitive.content.trim() else primitive.content
    return raw.toDoubleOrNull()?.takeIf { it.isFinite() }
}

/** serde `f64` acceptance: JSON number only (strings are rejected). */
private fun jsonDouble(element: JsonElement?): Double? {
    val primitive = element as? JsonPrimitive ?: return null
    if (primitive is JsonNull || primitive.isString) return null
    return primitive.content.toDoubleOrNull()?.takeIf { it.isFinite() }
}

/** serde `i64` acceptance: JSON integer only. */
private fun jsonLong(element: JsonElement?): Long? {
    val primitive = element as? JsonPrimitive ?: return null
    if (primitive is JsonNull || primitive.isString) return null
    return primitive.content.toLongOrNull()
}

/** serde `String` acceptance: JSON string only (null is not a default). */
private fun strictString(element: JsonElement?): String? {
    val primitive = element as? JsonPrimitive ?: return null
    if (primitive is JsonNull || !primitive.isString) return null
    return primitive.content
}

/** serde `bool` acceptance: JSON boolean only. */
private fun strictBool(element: JsonElement?): Boolean? {
    val primitive = element as? JsonPrimitive ?: return null
    if (primitive is JsonNull || primitive.isString) return null
    return when (primitive.content) {
        "true" -> true
        "false" -> false
        else -> null
    }
}

/** `js_truthy` (store_util.rs:32-40). */
private fun jsTruthy(element: JsonElement?): Boolean = when (element) {
    null, is JsonNull -> false
    is JsonPrimitive -> {
        val content = element.content
        when {
            element.isString -> content.isNotEmpty()
            content == "true" -> true
            content == "false" -> false
            else -> content.toDoubleOrNull()?.let { it != 0.0 } ?: false
        }
    }
    is JsonArray, is JsonObject -> true
}

/** `is_percent_unit`: trim + ASCII lowercase in {"%", "percent", "percentage"}. */
private fun keyQuotaIsPercentUnit(unit: String): Boolean = when (keyQuotaAsciiLower(unit.trim())) {
    "%", "percent", "percentage" -> true
    else -> false
}

/** Rust `eq_ignore_ascii_case` (ASCII-only folding, unlike String.equals(ignoreCase)). */
private fun keyQuotaAsciiEquals(left: String, right: String): Boolean {
    if (left.length != right.length) return false
    for (index in left.indices) {
        if (keyQuotaAsciiLowerChar(left[index]) != keyQuotaAsciiLowerChar(right[index])) return false
    }
    return true
}

private fun keyQuotaAsciiLower(value: String): String = buildString(value.length) {
    for (char in value) append(keyQuotaAsciiLowerChar(char))
}

private fun keyQuotaAsciiLowerChar(char: Char): Char =
    if (char in 'A'..'Z') char + ('a' - 'A') else char
