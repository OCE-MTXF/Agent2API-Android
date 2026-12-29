package com.agent2api.core.quota

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 纯读模型端口：上游 v3.7.6 `GET /v1/quota` 的聚合逻辑（不含 HTTP / 鉴权 / 存储）。
 *
 * 上游对照（desktop-tauri/src-tauri/server/src/server/…）：
 * - `api/quota.rs::build_quota` / `primary_total` → [QuotaApiReadModel.buildQuota] / [QuotaApiReadModel.primaryTotal]
 * - `core/account_order_balance.rs::AccountSortBalance` → [QuotaApiBalance]
 * - `core/usage_records.rs::extract_remaining` / `extract_unit` / 私有辅助 → [QuotaApiReadModel.extractRemaining] 等
 * - `core/limiter/sources.rs::parse` + `core/limiter/types.rs::QuotaSource`（serde 严格解析）→ [QuotaApiReadModel.parseQuotaSources]
 * - `core/key_scope.rs::allows_provider` / `allows_account`（provider 小写、账号精确、allow/deny 模式）→ [QuotaApiScope]
 *
 * 语义要点（全部沿用上游，不做 Android 侧扩展）：
 * - 只聚合「已配置启用、有凭证、非访客、key 允许」的账号；绝不返回账号 ID/名称/原始 payload。
 * - `remaining` 只有当该 provider 下**每个**纳入账号都有有限可比较读数（单位经
 *   `credit`/`credits`/`积分` 别名归一）时才求和，否则 `null`。
 * - `total` 只认「无歧义的单一 `account` 主额度来源、同单位、非无限、非本地估算、
 *   无滚动窗口（resetsAt<=0 且无 window）、正有限」时求和；缺失永远不是 0。
 * - `ratio` = clamp(remaining/total, 0, 1)，无可靠 remaining+total 时 `null`。
 * - `updatedAt` = 各账号 `last_success_at` 的最大值（毫秒，<=0 则 `null`）。
 * - `stale`：读数缺失/无效、最近一次失败保留旧读数、usage 查询配置指纹变化；**无任何按时间过期**。
 * - provider 键按 BTreeMap 字典序输出（稳定 JSON 形状）。
 */
object QuotaApiReadModel {

    // ─── 输入模型 ────────────────────────────────────────────

    /**
     * 账号使用记录快照（对应 `usage_records::UsageRecord` 里 quota 用到的字段）。
     * `usage` 为最近一次**成功**查询的归一化余额 JSON；失败行 `usage` 可能仍保留
     * 上一次成功值但 `error != null`（读数会参与但 provider 标记 stale）。
     */
    data class UsageRecord(
        val usage: JsonObject? = null,
        val error: String? = null,
        val lastSuccessAt: Long = 0,
        val queryConfig: String = "",
    )

    /** 名单模式：allow = 白名单，deny = 黑名单（对应 `api_keys::ListMode`）。 */
    enum class ListMode { ALLOW, DENY }

    /**
     * Key 的 provider / 账号作用域（对应 `key_scope::KeyScope` 的两个维度；
     * 空集合 = 不限制；provider 归一为小写，账号精确匹配保留大小写）。
     * `null` scope = 环境变量 Key，无任何过滤。
     */
    data class Scope(
        val allowedProviders: Set<String>,
        val allowedAccounts: Set<String>,
        val providerMode: ListMode = ListMode.ALLOW,
        val accountMode: ListMode = ListMode.ALLOW,
    ) {
        fun allowsProvider(provider: String): Boolean {
            if (allowedProviders.isEmpty()) return true
            val matched = allowedProviders.contains(normalizeOne(provider))
            return if (providerMode == ListMode.ALLOW) matched else !matched
        }

        fun allowsAccount(accountId: String): Boolean {
            val id = accountId.trim()
            if (id.isEmpty()) return allowedAccounts.isEmpty() || accountMode == ListMode.DENY
            if (allowedAccounts.isEmpty()) return true
            val matched = allowedAccounts.contains(id)
            return if (accountMode == ListMode.ALLOW) matched else !matched
        }
    }

    /** 由四维白名单构造（只取 provider / 账号两维；空 = 不限制）。 */
    fun scopeOf(
        allowedProviders: List<String>,
        allowedAccounts: List<String>,
        providerMode: ListMode = ListMode.ALLOW,
        accountMode: ListMode = ListMode.ALLOW,
    ): Scope = Scope(
        allowedProviders = allowedProviders.map(::normalizeOne).filter { it.isNotEmpty() }.toSet(),
        allowedAccounts = allowedAccounts.map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
        providerMode = providerMode,
        accountMode = accountMode,
    )

    // ─── 输出模型 ────────────────────────────────────────────

    /** 单个 provider 的聚合读数（对应响应里 `providers.<id>` 一个条目）。 */
    data class ProviderQuota(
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
            put("remaining", jsonNum(remaining))
            put("total", jsonNum(total))
            put("unit", unit?.let { JsonPrimitive(it) } ?: JsonNull)
            put("ratio", jsonNum(ratio))
            put("updatedAt", updatedAt?.let { JsonPrimitive(it) } ?: JsonNull)
            put("accounts", accounts)
            put("accountsWithReading", accountsWithReading)
            put("stale", stale)
        }

        private fun jsonNum(value: Double?): JsonElement = value?.let { JsonPrimitive(it) } ?: JsonNull
    }

    data class QuotaSnapshot(val providers: Map<String, ProviderQuota>) {
        fun toJson(): JsonObject = buildJsonObject {
            put("providers", buildJsonObject {
                providers.forEach { (provider, quota) -> put(provider, quota.toJson()) }
            })
        }
    }

    // ─── 主聚合（api/quota.rs::build_quota 的逐行端口）────────────

    /**
     * @param accounts 公开账号形态（含 id/provider/enabled/hasCredentials/isGuest/usageConfigKey），
     *        已假定上游 `store_view::account_visible(provider)` 的可见性过滤已完成；
     *        Android 接线时先按 provider 可见性过滤再传入（见报告的集成缺口）。
     */
    fun buildQuota(
        accounts: List<JsonObject>,
        records: Map<String, UsageRecord>,
        scope: Scope?,
    ): QuotaSnapshot {
        val totals = sortedMapOf<String, MutableTotal>()
        for (account in accounts) {
            if (boolIsFalse(account["enabled"]) ||
                !boolIsTrue(account["hasCredentials"]) ||
                boolIsTrue(account["isGuest"])
            ) {
                continue
            }
            val provider = providerOf(account)
            val id = accountIdOf(account) ?: continue
            if (scope != null && (!scope.allowsProvider(provider) || !scope.allowsAccount(id))) {
                continue
            }
            val total = totals.getOrPut(provider) { MutableTotal() }
            total.accounts += 1
            if (total.accounts == 1) {
                total.totalComplete = true
            }

            val record = records[id]
            if (record == null) {
                total.stale = true
                continue
            }
            if (record.error != null ||
                (record.queryConfig.isNotEmpty() &&
                    account.usageConfigKey() != record.queryConfig)
            ) {
                total.stale = true
            }
            val usage = record.usage?.takeIf { record.lastSuccessAt > 0 }
            if (usage == null) {
                total.stale = true
                continue
            }
            val balance = QuotaApiBalance.fromUsage(usage)
            val remaining = balance.comparable()
            if (remaining == null) {
                total.stale = true
                continue
            }

            total.withReading += 1
            total.remaining += remaining
            total.updatedAt = maxOf(total.updatedAt, record.lastSuccessAt)
            if (total.unit.isEmpty()) {
                total.unit = balance.unit
            } else if (total.unit != balance.unit) {
                total.incompatibleUnits = true
            }
            val capacity = primaryTotal(usage, balance)
            if (capacity != null) {
                total.total += capacity
            } else {
                total.totalComplete = false
            }
        }

        val providers = LinkedHashMap<String, ProviderQuota>()
        for ((provider, value) in totals) {
            val complete = value.withReading == value.accounts && !value.incompatibleUnits
            val remaining = if (complete) value.remaining.takeIf { it.isFinite() } else null
            val total = if (value.totalComplete && remaining != null) {
                value.total.takeIf { it.isFinite() && it > 0.0 }
            } else {
                null
            }
            val ratio = total?.let { capacity ->
                (value.remaining / capacity).coerceIn(0.0, 1.0).takeIf { it.isFinite() }
            }
            providers[provider] = ProviderQuota(
                remaining = remaining,
                total = total,
                unit = value.unit.takeIf { it.isNotEmpty() },
                ratio = ratio,
                updatedAt = value.updatedAt.takeIf { it > 0 },
                accounts = value.accounts,
                accountsWithReading = value.withReading,
                stale = value.stale,
            )
        }
        return QuotaSnapshot(providers)
    }

    private class MutableTotal {
        var accounts = 0
        var withReading = 0
        var remaining = 0.0
        var total = 0.0
        var totalComplete = false
        var unit = ""
        var incompatibleUnits = false
        var updatedAt = 0L
        var stale = false
    }

    /**
     * `api/quota.rs::primary_total` 的端口：只有显式 `account` 主来源能提供容量。
     * 顶层 `available`/`totalLeft`（credit pack / 快捷形状）、多来源歧义、单位不匹配、
     * 无限 / 本地估算 / 滚动窗口（resetsAt>0 或带 window）一律返回 null。
     */
    fun primaryTotal(usage: JsonObject, balance: QuotaApiBalance): Double? {
        if (usage.containsKey("available") || usage.containsKey("totalLeft")) return null
        val remaining = balance.comparable() ?: return null
        val sources = parseQuotaSources(usage).filter { it.id == "account" }
        val source = sources.firstOrNull() ?: return null
        if (sources.size > 1) return null
        val sameUnit = source.unit == balance.unit ||
            ((source.unit.equals("credit", ignoreCase = true) ||
                source.unit.equals("credits", ignoreCase = true)) && balance.unit == "积分")
        val usable = source.remaining == remaining &&
            sameUnit &&
            !source.unlimited &&
            !source.localOnly &&
            !source.localEstimate &&
            source.resetsAt <= 0 &&
            source.window == null
        return if (usable) source.total?.takeIf { it.isFinite() && it > 0.0 } else null
    }

    // ─── 余额读数（account_order_balance.rs 的端口）──────────────

    data class QuotaApiBalance(val remaining: Double?, val unit: String, val unlimited: Boolean) {
        /** 不可比较 = 无限、无单位或精确的 "%" 单位；否则要求有限数。 */
        fun comparable(): Double? {
            if (unlimited || unit.isEmpty() || unit == "%") return null
            return remaining?.takeIf { it.isFinite() }
        }

        companion object {
            fun fromUsage(usage: JsonObject?): QuotaApiBalance {
                val (remaining, unlimited) = extractRemaining(usage)
                val rawUnit = extractUnit(usage)
                val unit = if (rawUnit.equals("credit", ignoreCase = true) ||
                    rawUnit.equals("credits", ignoreCase = true)
                ) {
                    "积分"
                } else {
                    rawUnit
                }
                return QuotaApiBalance(remaining, unit, unlimited)
            }
        }
    }

    // ─── usage 提取口径（usage_records.rs 的端口）────────────────

    private fun isPercentUnit(unit: String): Boolean =
        unit.trim().lowercase() in setOf("%", "percent", "percentage")

    /** 数值或数值字符串 → 有限 f64（对应 `finite_number`）。 */
    private fun finiteNumber(value: JsonElement?): Double? {
        val primitive = value as? JsonPrimitive ?: return null
        return primitive.content.toDoubleOrNull()?.takeIf { it.isFinite() }
    }

    private fun jsTruthy(value: JsonElement?): Boolean = when (value) {
        null, is JsonNull -> false
        is JsonArray, is JsonObject -> true
        is JsonPrimitive -> when {
            value.isString -> value.content.isNotEmpty()
            else -> value.content.toDoubleOrNull()?.let { it != 0.0 }
                ?: value.content.toLongOrNull()?.let { it != 0L }
                ?: (value.content == "true")
        }
    }

    /** 非 `localOnly`/`localEstimate` 严格布尔 true 的来源（对应上游 `as_bool() != Some(true)`）。 */
    private fun nonLocalSources(fields: JsonObject): List<JsonObject> =
        (fields["quotaSources"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.filter { !boolIsTrue(it["localOnly"]) && !boolIsTrue(it["localEstimate"]) }
            ?: emptyList()

    private fun singleScalarWindow(fields: JsonObject, topUnit: String): JsonObject? {
        val primary = (fields["windows"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.filter { !boolIsTrue(it["aside"]) }
            ?: return null
        if (primary.size != 1) return null
        val window = primary[0]
        val unit = (window["unit"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: topUnit
        val grouped = (window["group"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            ?.isNotEmpty() == true
        val cycle = (window["window"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            ?.isNotEmpty() == true
        val hasPercent = finiteNumber(window["remainingPercent"]) != null
        val rolling = (finiteNumber(window["resetsAt"]) ?: 0.0) > 0.0
        if (isPercentUnit(unit) || grouped || cycle || hasPercent || rolling) return null
        return window
    }

    /** 归一化余额 JSON → `(剩余数字, unlimited)`（`extract_remaining` 的逐分支端口）。 */
    fun extractRemaining(usage: JsonObject?): Pair<Double?, Boolean> {
        val fields = usage ?: return null to false
        if (jsTruthy(fields["unlimited"])) return null to true
        fields["totalLeft"]?.let { return finiteNumber(it) to false }
        fields["available"]?.let { return finiteNumber(it) to false }
        val topUnit = (fields["unit"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
        if (isPercentUnit(topUnit)) return null to false
        val sources = nonLocalSources(fields)
        val account = sources.firstOrNull { stringOf(it["id"]) == "account" }
        if (account != null) {
            if (jsTruthy(account["unlimited"])) return null to true
            val unit = stringOf(account["unit"]) ?: topUnit
            if (isPercentUnit(unit)) return null to false
            return finiteNumber(account["remaining"]) to false
        }
        if (sources.size == 1) {
            val source = sources[0]
            if (jsTruthy(source["unlimited"])) return null to true
            val unit = stringOf(source["unit"]) ?: topUnit
            val rolling = (finiteNumber(source["resetsAt"]) ?: 0.0) > 0.0
            if (!isPercentUnit(unit) && !rolling) {
                return finiteNumber(source["remaining"]) to false
            }
            return null to false
        }
        if (sources.isNotEmpty()) return null to false
        val window = singleScalarWindow(fields, topUnit)
        if (window != null) {
            if (jsTruthy(window["unlimited"])) return null to true
            val remaining = finiteNumber(window["remaining"]) ?: finiteNumber(window["balance"])
            return remaining to false
        }
        return null to false
    }

    /** 主单位：顶层 unit > account 来源 unit > 兜底单来源 > 单主窗口 > `totalLeft` 默认「积分」。 */
    fun extractUnit(usage: JsonObject?): String {
        val fields = usage ?: return ""
        stringOf(fields["unit"])?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val sources = nonLocalSources(fields)
        sources.firstOrNull { stringOf(it["id"]) == "account" }
            ?.let { source -> stringOf(source["unit"])?.trim()?.takeIf { it.isNotEmpty() }?.let { return it } }
        if (!fields.containsKey("totalLeft") && !fields.containsKey("available")) {
            if (sources.size == 1) {
                stringOf(sources[0]["unit"])?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            }
            if (sources.isEmpty()) {
                singleScalarWindow(fields, "")
                    ?.let { window -> stringOf(window["unit"])?.trim()?.takeIf { it.isNotEmpty() }?.let { return it } }
            }
        }
        return if (fields.containsKey("totalLeft")) "积分" else ""
    }

    // ─── quotaSources 严格解析（limiter/types.rs QuotaSource 的 serde 口径）───

    /**
     * 对应 `QuotaSource` 的 serde 严格解析：`id`/`label` 必须是字符串（缺省即整行丢弃），
     * 数值字段只认 JSON 数字（null → None，字符串/错误类型 → 丢行），布尔只认 true/false，
     * `window` 只认对象或 null；未知键忽略；`id` 非空且长度 ≤ 512。
     */
    data class QuotaSourceRow(
        val id: String,
        val label: String,
        val unit: String = "",
        val remaining: Double? = null,
        val total: Double? = null,
        val resetsAt: Long = 0,
        val unlimited: Boolean = false,
        val localOnly: Boolean = false,
        val localEstimate: Boolean = false,
        val window: JsonObject? = null,
    )

    fun parseQuotaSources(usage: JsonObject): List<QuotaSourceRow> =
        (usage["quotaSources"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.mapNotNull(::parseQuotaSourceRow)
            ?.filter { it.id.isNotEmpty() && it.id.encodeToByteArray().size <= 512 }
            ?: emptyList()

    private fun parseQuotaSourceRow(row: JsonObject): QuotaSourceRow? {
        val id = row.stringField("id") ?: return null
        val label = row.stringField("label") ?: return null
        // serde 的 QuotaSource 会在反序列化时校验全部声明字段；任一字段类型不符即整行丢弃，
        // 即使该字段不参与配额聚合。以下校验与 limiter/types.rs:143-184 的字段类型一致。
        if (!row.hasValidQuotaSourceExtraFields()) return null
        val unit = if (row.containsKey("unit")) row.stringField("unit") ?: return null else ""
        val remainingField = row.numberOrNullField("remaining") ?: return null
        val totalField = row.numberOrNullField("total") ?: return null
        val remaining = remainingField.value
        val total = totalField.value
        val resetsAt = row.longField("resetsAt")
        val unlimited = row.boolField("unlimited")
        val localOnly = row.boolField("localOnly")
        val localEstimate = row.boolField("localEstimate")
        if (resetsAt == null || unlimited == null || localOnly == null || localEstimate == null) {
            return null
        }
        val window = when (val element = row["window"]) {
            null, is JsonNull -> null
            is JsonObject -> element.takeIf { it.isValidWindow() } ?: return null
            else -> return null
        }
        return QuotaSourceRow(
            id = id,
            label = label,
            unit = unit,
            remaining = remaining,
            total = total,
            resetsAt = resetsAt,
            unlimited = unlimited,
            localOnly = localOnly,
            localEstimate = localEstimate,
            window = window,
        )
    }

    private fun JsonObject.hasValidQuotaSourceExtraFields(): Boolean {
        for (key in listOf("provider", "channel", "planId", "planName")) {
            if (containsKey(key) && stringField(key) == null) return false
        }
        if (containsKey("models") && !hasStringArray("models")) return false
        for (key in listOf("used", "remainingPercent", "expiresAmount")) {
            if (numberOrNullField(key) == null) return false
        }
        for (key in listOf("startsAt", "endsAt", "expiresAt")) {
            if (longField(key) == null) return false
        }
        return true
    }

    private fun JsonObject.hasStringArray(key: String): Boolean {
        val array = this[key] as? JsonArray ?: return false
        return array.all { element ->
            element is JsonPrimitive && element.isString
        }
    }

    /** serde `Window`：reset 缺省 fixed，i64 字段缺省 0，utcOffsetMinutes 为 Option<i32>。 */
    private fun JsonObject.isValidWindow(): Boolean {
        when (val reset = this["reset"]) {
            null -> Unit
            is JsonPrimitive -> {
                if (!reset.isString || reset.content !in WINDOW_RESETS) return false
            }
            else -> return false
        }
        for (key in listOf("seconds", "startsAt", "endsAt")) {
            if (longField(key) == null) return false
        }
        when (val offset = this["utcOffsetMinutes"]) {
            null, is JsonNull -> Unit
            is JsonPrimitive -> {
                if (offset.isString || offset.content == "-0") return false
                val value = offset.content.toIntOrNull() ?: return false
                if (offset.content.toLongOrNull() != value.toLong()) return false
            }
            else -> return false
        }
        return true
    }

    private fun JsonObject.stringField(key: String): String? {
        return when (val element = this[key]) {
            null -> null
            is JsonPrimitive -> if (element.isString) element.content else null
            else -> null
        }
    }

    private data class NullableNumber(val value: Double?)

    private fun JsonObject.numberOrNullField(key: String): NullableNumber? {
        val element = this[key]
        return when {
            element == null || element is JsonNull -> NullableNumber(null)
            element is JsonPrimitive -> if (element.isString) null else element.content.toDoubleOrNull()?.let(::NullableNumber)
            else -> null
        }
    }

    /** serde `i64`：缺失 → 0，JSON 整数 → 值，其他（小数/字符串/对象）→ null = 整行丢弃。 */
    private fun JsonObject.longField(key: String): Long? = when (val element = this[key]) {
        null -> 0
        is JsonPrimitive -> if (element.isString || element.content == "-0") null else element.content.toLongOrNull()
        else -> null
    }

    /** serde `bool`：缺失 → false，JSON 布尔 → 值，其他 → null = 整行丢弃。 */
    private fun JsonObject.boolField(key: String): Boolean? = when (val element = this[key]) {
        null -> false
        is JsonPrimitive -> if (element.isString) null else element.content.toBooleanStrictOrNull()
        else -> null
    }

    // ─── 小工具 ──────────────────────────────────────────────

    private fun normalizeOne(value: String): String = value.trim().lowercase()

    private fun stringOf(element: JsonElement?): String? =
        (element as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun boolIsTrue(element: JsonElement?): Boolean =
        element is JsonPrimitive && !element.isString && element.content.toBooleanStrictOrNull() == true

    private fun boolIsFalse(element: JsonElement?): Boolean =
        element is JsonPrimitive && !element.isString && element.content.toBooleanStrictOrNull() == false

    private val WINDOW_RESETS = setOf("fixed", "rolling", "daily", "weekly", "monthly", "total")

    /** `routing::provider_of`：缺省落上游默认 provider `"workbuddy"`。 */
    fun providerOf(account: JsonObject): String =
        stringOf(account["provider"]) ?: "workbuddy"

    /** `routing::account_id`：非空字符串 id，否则视为不可纳入。 */
    fun accountIdOf(account: JsonObject): String? =
        stringOf(account["id"])?.takeIf { it.isNotEmpty() }

    private fun JsonObject.usageConfigKey(): String? = stringOf(this["usageConfigKey"])
}
