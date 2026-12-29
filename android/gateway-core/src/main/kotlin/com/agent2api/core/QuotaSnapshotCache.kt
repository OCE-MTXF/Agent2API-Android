package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.TreeMap

/**
 * 上游 v3.7.6 `usage_records.rs` + `limiter::sources` / `AccountSortBalance` 的纯 Kotlin 读模型与快照缓存。
 *
 * 这是 `GET /v1/quota`「缓存快照」半边的最底层（不依赖数据库、网络、系统时钟）：
 *  - 单条用量记录 `usage` 的读数提取（`extract_remaining` / `extract_unit` / `comparable`）与配额来源解析；
 *  - `QuotaSnapshotCache`：最后成功快照 + 失败时保留旧读数 + 最后成功余额事实（`BalanceFact`）+ 孤儿清理。
 *
 * 边界：本文件只搬运「读数/快照」语义；key 作用域过滤、provider 聚合、`stale` 判定、`/v1/quota` 路由
 * 与设置开关不在这里（属于其他切片）。快照永不保存账号 ID 以外的敏感内容，也不保存原始错误载荷：
 * 失败记录只留归一化后的错误文案/错误码与（对象形态的）诊断，供聚合层决定是否暴露。
 *
 * 口径均对照桌面端 v3.7.6 源码，未做「更合理」的发挥；差异点见 `reports/quota-snapshot-cache.md`。
 */
object QuotaSnapshotDefaults {
    /** 上游 `usage_records::write_failure` 在 `outcome.error` 缺失时写入的兜底文案。 */
    const val FAILURE_ERROR: String = "查询失败"

    /** 上游 `id.len() <= 512`（UTF-8 字节数）。 */
    const val MAX_SOURCE_ID_BYTES: Int = 512
}

/** 上游 `limiter::types::Window`（简化：只保留解析出的字段，不实现 live_at 计算）。 */
data class QuotaSnapshotWindow(
    val reset: String = "fixed",
    val seconds: Long = 0L,
    val startsAt: Long = 0L,
    val endsAt: Long = 0L,
    val utcOffsetMinutes: Int? = null,
)

/** 上游 `limiter::types::QuotaSource`（serde rename_all = camelCase）。 */
data class QuotaSnapshotSource(
    val id: String,
    val label: String,
    val provider: String = "",
    val channel: String = "",
    val planId: String = "",
    val planName: String = "",
    val models: List<String> = emptyList(),
    val unit: String = "",
    val remaining: Double? = null,
    val total: Double? = null,
    val used: Double? = null,
    val remainingPercent: Double? = null,
    val startsAt: Long = 0L,
    val endsAt: Long = 0L,
    val resetsAt: Long = 0L,
    val expiresAt: Long = 0L,
    val expiresAmount: Double? = null,
    val window: QuotaSnapshotWindow? = null,
    val unlimited: Boolean = false,
    val localEstimate: Boolean = false,
    val localOnly: Boolean = false,
)

/** 一次读数提取的结果（`extract_remaining` 返回的 `(remaining, unlimited)`）。 */
data class QuotaReading(
    val remaining: Double?,
    val unlimited: Boolean,
)

/**
 * 上游 `AccountSortBalance` 的读数半边（不含排序/展示字段）。
 *
 * `unit` 已做「credit/credits → 积分」归一；`comparable()` 返回可跨账号相加的余额：
 * unlimited、空单位、百分比单位、非有限数都不参与比较（None）。
 */
data class QuotaSnapshotBalance(
    val remaining: Double?,
    val unit: String,
    val unlimited: Boolean,
) {
    fun comparable(): Double? {
        if (unlimited || unit.isEmpty() || unit == "%") return null
        val value = remaining ?: return null
        return value.takeIf { it.isFinite() }
    }
}

/**
 * 一条账号快照（对应 `usage_records.rs::UsageRecord`）。
 *
 * 字段默认值 = 上游 `UsageRecord::default()`：未查询过的账号 `lastSuccessAt == 0`、`usage == null`。
 * `remaining` / `unlimited` 是最后一次「成功」写入时派生并落库的缓存值；失败写入不改它们。
 */
data class QuotaSnapshotRecord(
    val usage: JsonObject? = null,
    val error: String? = null,
    val code: String? = null,
    val diagnostics: JsonObject? = null,
    val remaining: Double? = null,
    val unlimited: Boolean = false,
    val lastSuccessAt: Long = 0L,
    val lastAttemptAt: Long = 0L,
    val queryConfig: String = "",
    val queryRequestId: String = "",
) {
    companion object {
        val EMPTY: QuotaSnapshotRecord = QuotaSnapshotRecord()

        /**
         * 上游 `row_to_record` 的读时兜底：`remaining == null && !unlimited` 且存在 `usage` 时，
         * 从 `usage` 重新推导 `(remaining, unlimited)`（用于兼容旧行/外部写入行）。
         */
        fun hydrate(record: QuotaSnapshotRecord): QuotaSnapshotRecord {
            if (record.remaining == null && !record.unlimited) {
                val usage = record.usage
                if (usage != null) {
                    val derived = QuotaSnapshotExtraction.extractRemaining(usage)
                    return record.copy(remaining = derived.remaining, unlimited = derived.unlimited)
                }
            }
            return record
        }
    }
}

/** 上游 `UsageOutcome`：一次查询的结果，成功（`usage != null`）或失败（`usage == null`）二选一。 */
data class QuotaQueryOutcome(
    val usage: JsonObject? = null,
    val error: String? = null,
    val code: String? = null,
    val diagnostics: JsonObject? = null,
)

/**
 * 上游 `usage_records.rs` 的读数提取 + `limiter::sources` 解析（全部纯函数）。
 */
object QuotaSnapshotExtraction {

    private val PERCENT_UNITS = setOf("%", "percent", "percentage")

    private val WINDOW_RESET_MODES = setOf("fixed", "rolling", "daily", "weekly", "monthly", "total")

    // ── JSON 小工具（对应 store_util 的 as_str / finite_number / js_truthy） ──

    /** 严格字符串：只接受 JSON string（数字、布尔、null 都返回 null）。 */
    fun strictString(element: JsonElement?): String? =
        (element as? JsonPrimitive)?.takeIf { it.isString && it !is JsonNull }?.content

    /** `finite_number`：JSON number 或可解析为有限 f64 的字符串；NaN/Inf/布尔/null 返回 null。 */
    fun finiteNumber(element: JsonElement?): Double? {
        val p = element as? JsonPrimitive ?: return null
        if (p is JsonNull) return null
        val raw: Double? = if (p.isString) p.content.trim().toDoubleOrNull() else p.content.toDoubleOrNull()
        return raw?.takeIf { it.isFinite() }
    }

    /** `js_truthy`：null/undefined→false；布尔看值；数字 != 0；字符串非空；数组/对象（含空）→true。 */
    fun jsTruthy(element: JsonElement?): Boolean = when (element) {
        null, is JsonNull -> false
        is JsonPrimitive -> when {
            element.isString -> element.content.isNotEmpty()
            element.content == "true" -> true
            element.content == "false" -> false
            else -> element.content.toDoubleOrNull()?.let { it != 0.0 } ?: false
        }
        is JsonArray, is JsonObject -> true
    }

    /** 只接受字面布尔（数字 1/0、字符串 "true" 都视为「非 true」）。 */
    private fun literalBool(element: JsonElement?): Boolean? {
        val p = element as? JsonPrimitive ?: return null
        if (p is JsonNull || p.isString) return null
        return when (p.content) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }

    /** `is_percent_unit`：trim + lowercase 后属于 `%` / `percent` / `percentage`。 */
    fun isPercentUnit(unit: String): Boolean = unit.trim().lowercase() in PERCENT_UNITS

    /** `non_local_sources`：`quotaSources` 里的对象行，排除 `localOnly == true` 与 `localEstimate == true`。 */
    fun nonLocalSources(fields: JsonObject): List<JsonObject> {
        val rows = fields["quotaSources"] as? JsonArray ?: return emptyList()
        val out = ArrayList<JsonObject>(rows.size)
        for (row in rows) {
            val obj = row as? JsonObject ?: continue
            if (literalBool(obj["localOnly"]) == true) continue
            if (literalBool(obj["localEstimate"]) == true) continue
            out.add(obj)
        }
        return out
    }

    /** `single_scalar_window`：唯一非 aside 窗口、且不是分组/周期/百分比/滚动窗口时返回该窗口。 */
    fun singleScalarWindow(fields: JsonObject, topUnit: String): JsonObject? {
        val rows = fields["windows"] as? JsonArray ?: return null
        val primary = ArrayList<JsonObject>(rows.size)
        for (row in rows) {
            val obj = row as? JsonObject ?: continue
            if (literalBool(obj["aside"]) == true) continue
            primary.add(obj)
        }
        if (primary.size != 1) return null
        val window = primary[0]
        val unit = strictString(window["unit"]) ?: topUnit
        val grouped = strictString(window["group"])?.trim()?.isNotEmpty() == true
        val cycle = strictString(window["window"])?.trim()?.isNotEmpty() == true
        val hasPercent = finiteNumber(window["remainingPercent"]) != null
        val rolling = (finiteNumber(window["resetsAt"]) ?: 0.0) > 0.0
        if (isPercentUnit(unit) || grouped || cycle || hasPercent || rolling) return null
        return window
    }

    /**
     * 上游 `extract_remaining(usage)`：返回 `(remaining, unlimited)`。
     *
     * 判定顺序（任何一步命中即返回，不再往下）：
     * 1. 非对象 → (null, false)；
     * 2. `unlimited` 为真值 → (null, true)；
     * 3. 存在键 `totalLeft`（即使是 null）→ (finite(值), false)；
     * 4. 存在键 `available`（即使是 null）→ (finite(值), false)；
     * 5. 顶层 `unit` 为百分比 → (null, false)；
     * 6. 非本地 `quotaSources` 中存在 `id == "account"`：真值 unlimited → (null, true)；单位百分比 → (null, false)；
     *    否则 (finite(account.remaining), false)；
     * 7. 非本地来源恰有 1 个：真值 unlimited → (null, true)；非百分比且非滚动 → (finite(remaining), false)；否则 (null, false)；
     * 8. 非本地来源多于 1 个（无 account 源）→ (null, false)；
     * 9. 唯一标量窗口：真值 unlimited → (null, true)；否则 (finite(window.remaining) ?: finite(window.balance), false)；
     * 10. 其他 → (null, false)。
     */
    fun extractRemaining(usage: JsonObject?): QuotaReading {
        if (usage == null) return QuotaReading(null, false)
        if (jsTruthy(usage["unlimited"])) return QuotaReading(null, true)
        if (usage.containsKey("totalLeft")) return QuotaReading(finiteNumber(usage["totalLeft"]), false)
        if (usage.containsKey("available")) return QuotaReading(finiteNumber(usage["available"]), false)
        val topUnit = strictString(usage["unit"]) ?: ""
        if (isPercentUnit(topUnit)) return QuotaReading(null, false)
        val sources = nonLocalSources(usage)
        val account = sources.firstOrNull { strictString(it["id"]) == "account" }
        if (account != null) {
            if (jsTruthy(account["unlimited"])) return QuotaReading(null, true)
            val unit = strictString(account["unit"]) ?: topUnit
            if (isPercentUnit(unit)) return QuotaReading(null, false)
            return QuotaReading(finiteNumber(account["remaining"]), false)
        }
        if (sources.size == 1) {
            val source = sources[0]
            if (jsTruthy(source["unlimited"])) return QuotaReading(null, true)
            val unit = strictString(source["unit"]) ?: topUnit
            val rolling = (finiteNumber(source["resetsAt"]) ?: 0.0) > 0.0
            if (!isPercentUnit(unit) && !rolling) return QuotaReading(finiteNumber(source["remaining"]), false)
            return QuotaReading(null, false)
        }
        if (sources.isNotEmpty()) return QuotaReading(null, false)
        val window = singleScalarWindow(usage, topUnit)
        if (window != null) {
            if (jsTruthy(window["unlimited"])) return QuotaReading(null, true)
            val remaining = finiteNumber(window["remaining"]) ?: finiteNumber(window["balance"])
            return QuotaReading(remaining, false)
        }
        return QuotaReading(null, false)
    }

    /**
     * 上游 `extract_unit(usage)`：读数单位的回退链。
     * 顶层 `unit` → account 来源单位 →（无 `totalLeft`/`available` 时）单来源单位 / 唯一标量窗口单位 → 含 `totalLeft` 时「积分」→ ""。
     */
    fun extractUnit(usage: JsonObject?): String {
        if (usage == null) return ""
        strictString(usage["unit"])?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val sources = nonLocalSources(usage)
        val account = sources.firstOrNull { strictString(it["id"]) == "account" }
        if (account != null) {
            strictString(account["unit"])?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        if (!usage.containsKey("totalLeft") && !usage.containsKey("available")) {
            if (sources.size == 1) {
                strictString(sources[0]["unit"])?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            }
            if (sources.isEmpty()) {
                val window = singleScalarWindow(usage, "")
                if (window != null) {
                    strictString(window["unit"])?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
                }
            }
        }
        return if (usage.containsKey("totalLeft")) "积分" else ""
    }

    /**
     * 上游 `AccountSortBalance::from_usage` 的 `(remaining, unit, unlimited)` 半边：
     * `credit` / `credits`（忽略大小写）归一为「积分」。
     */
    fun balance(usage: JsonObject?): QuotaSnapshotBalance {
        val reading = extractRemaining(usage)
        val raw = extractUnit(usage)
        val unit = if (raw.equals("credit", ignoreCase = true) || raw.equals("credits", ignoreCase = true)) {
            "积分"
        } else {
            raw
        }
        return QuotaSnapshotBalance(reading.remaining, unit, reading.unlimited)
    }

    // ── 配额来源解析（对应 limiter::sources::parse，严格 serde 语义：坏行整行丢弃） ──

    private class FieldReader(val obj: JsonObject) {
        var valid: Boolean = true

        fun string(key: String, default: String = "", required: Boolean = false): String {
            val el = obj[key]
            if (el == null) {
                if (required) valid = false
                return default
            }
            val p = el as? JsonPrimitive
            if (p == null || p is JsonNull || !p.isString) {
                valid = false
                return default
            }
            return p.content
        }

        fun optDouble(key: String): Double? {
            val el = obj[key] ?: return null
            if (el is JsonNull) return null
            val p = el as? JsonPrimitive
            if (p == null || p.isString) {
                valid = false
                return null
            }
            val value = p.content.toDoubleOrNull()
            if (value == null) {
                valid = false
                return null
            }
            return value
        }

        fun long(key: String, default: Long = 0L): Long {
            val el = obj[key] ?: return default
            val p = el as? JsonPrimitive
            if (p == null || p is JsonNull || p.isString) {
                valid = false
                return default
            }
            val value = p.content.toLongOrNull()
            if (value == null) {
                valid = false
                return default
            }
            return value
        }

        fun bool(key: String): Boolean {
            val el = obj[key] ?: return false
            val p = el as? JsonPrimitive
            if (p == null || p is JsonNull || p.isString) {
                valid = false
                return false
            }
            return when (p.content) {
                "true" -> true
                "false" -> false
                else -> {
                    valid = false
                    false
                }
            }
        }

        fun stringList(key: String): List<String> {
            val el = obj[key] ?: return emptyList()
            val arr = el as? JsonArray
            if (arr == null) {
                valid = false
                return emptyList()
            }
            val out = ArrayList<String>(arr.size)
            for (item in arr) {
                val p = item as? JsonPrimitive
                if (p == null || p is JsonNull || !p.isString) {
                    valid = false
                    return emptyList()
                }
                out.add(p.content)
            }
            return out
        }

        fun window(key: String): QuotaSnapshotWindow? {
            val el = obj[key] ?: return null
            if (el is JsonNull) return null
            val o = el as? JsonObject
            if (o == null) {
                valid = false
                return null
            }
            val r = FieldReader(o)
            val reset = r.string("reset", "fixed")
            val seconds = r.long("seconds")
            val startsAt = r.long("startsAt")
            val endsAt = r.long("endsAt")
            var offset: Int? = null
            val offEl = o["utcOffsetMinutes"]
            if (offEl != null && offEl !is JsonNull) {
                val p = offEl as? JsonPrimitive
                val v = if (p == null || p is JsonNull || p.isString) null else p.content.toIntOrNull()
                if (v == null) r.valid = false else offset = v
            }
            if (!r.valid || reset !in WINDOW_RESET_MODES) {
                valid = false
                return null
            }
            return QuotaSnapshotWindow(reset, seconds, startsAt, endsAt, offset)
        }
    }

    private fun parseSource(obj: JsonObject): QuotaSnapshotSource? {
        val r = FieldReader(obj)
        val id = r.string("id", required = true)
        val label = r.string("label", required = true)
        val provider = r.string("provider")
        val channel = r.string("channel")
        val planId = r.string("planId")
        val planName = r.string("planName")
        val models = r.stringList("models")
        val unit = r.string("unit")
        val remaining = r.optDouble("remaining")
        val total = r.optDouble("total")
        val used = r.optDouble("used")
        val remainingPercent = r.optDouble("remainingPercent")
        val startsAt = r.long("startsAt")
        val endsAt = r.long("endsAt")
        val resetsAt = r.long("resetsAt")
        val expiresAt = r.long("expiresAt")
        val expiresAmount = r.optDouble("expiresAmount")
        val window = r.window("window")
        val unlimited = r.bool("unlimited")
        val localEstimate = r.bool("localEstimate")
        val localOnly = r.bool("localOnly")
        if (!r.valid) return null
        return QuotaSnapshotSource(
            id = id,
            label = label,
            provider = provider,
            channel = channel,
            planId = planId,
            planName = planName,
            models = models,
            unit = unit,
            remaining = remaining,
            total = total,
            used = used,
            remainingPercent = remainingPercent,
            startsAt = startsAt,
            endsAt = endsAt,
            resetsAt = resetsAt,
            expiresAt = expiresAt,
            expiresAmount = expiresAmount,
            window = window,
            unlimited = unlimited,
            localEstimate = localEstimate,
            localOnly = localOnly,
        )
    }

    /**
     * 上游 `limiter::sources::parse(usage)`：解析 `quotaSources`，字段类型不符/缺 `id`/`label` 的行整行丢弃，
     * 最后过滤 `id` 非空且 UTF-8 字节数 ≤ 512。非数组或缺省返回空列表。
     */
    fun parseSources(usage: JsonObject?): List<QuotaSnapshotSource> {
        val rows = usage?.get("quotaSources") as? JsonArray ?: return emptyList()
        val out = ArrayList<QuotaSnapshotSource>(rows.size)
        for (row in rows) {
            val obj = row as? JsonObject ?: continue
            val source = parseSource(obj) ?: continue
            if (source.id.isEmpty()) continue
            if (source.id.toByteArray(Charsets.UTF_8).size > QuotaSnapshotDefaults.MAX_SOURCE_ID_BYTES) continue
            out.add(source)
        }
        return out
    }
}

/**
 * 上游 `usage_records` 表在内存中的纯 Kotlin 等价物（无 I/O、无系统时钟，全部时间由调用方传入毫秒）。
 *
 * 语义对照：
 *  - `markAttempt` = `mark_attempt(account_id)`：只推进 `lastAttemptAt`，不碰读数/错误/最后成功时间；
 *  - `writeResult` = `write_result(account_id, outcome, query_config, request_id)`：
 *      成功 → 整行覆盖为成功快照（清空 error/code/diagnostics，`lastSuccessAt = lastAttemptAt = now`），
 *             并更新最后成功余额事实 `balanceFacts[account] = remaining`（无有限读数则移除）；
 *      失败 → 只写 `error/code/diagnostics/lastAttemptAt/queryRequestId`，保留旧 `usage/remaining/unlimited/lastSuccessAt/queryConfig`，
 *             余额事实不变；`error` 缺失用「查询失败」；`diagnostics` 仅保留对象；
 *  - `record` = `load(account_id)`：缺失返回全默认记录；读时做 `row_to_record` 的读数兜底；
 *  - `pruneOrphans` = `prune_orphans`：移除已不存在账号的快照与余额事实。
 *
 * 线程安全：所有公开方法在内部锁上执行；返回值均为不可变/快照副本，调用方修改不会回写缓存。
 * 快照不保存账号原始 payload 以外的内容之外——这里只保留调用方传入的 `usage`（成功快照）与归一化错误字段；
 * 账号 ID 只在缓存内部作键，`snapshot()` 的键即账号 ID，由上层按 key 作用域决定是否/如何暴露，路由层不得输出。
 */
class QuotaSnapshotCache {

    private val lock = Any()
    private val records = TreeMap<String, QuotaSnapshotRecord>()
    private val balanceFacts = TreeMap<String, Double>()

    /**
     * 标记一次查询尝试（开始查询前调用）。账号首次出现时插入仅含 `lastAttemptAt` 的空记录；
     * 已有记录只更新 `lastAttemptAt`。
     */
    fun markAttempt(accountId: String, nowMs: Long) {
        synchronized(lock) {
            val existing = records[accountId]
            records[accountId] = if (existing == null) {
                QuotaSnapshotRecord(lastAttemptAt = nowMs)
            } else {
                existing.copy(lastAttemptAt = nowMs)
            }
        }
    }

    /**
     * 写入一次查询结果。返回 true 表示已写入（上游 `write_result` 在 db 正常时恒 true；失败也不会抛）。
     *
     * @param outcome 成功时 `usage != null`；失败时 `usage == null`。
     * @param queryConfig 查询时该账号的 `usageConfigKey`（成功时落库，聚合层据此判断快照是否过期）。
     * @param requestId 发起查询的请求 ID（仅记录，不向客户端暴露）。
     * @param nowMs 当前时间（毫秒），由调用方注入。
     */
    fun writeResult(
        accountId: String,
        outcome: QuotaQueryOutcome,
        queryConfig: String,
        requestId: String = "",
        nowMs: Long,
    ): Boolean {
        synchronized(lock) {
            val usage = outcome.usage
            if (usage != null) {
                val reading = QuotaSnapshotExtraction.extractRemaining(usage)
                records[accountId] = QuotaSnapshotRecord(
                    usage = usage,
                    error = null,
                    code = null,
                    diagnostics = null,
                    remaining = reading.remaining,
                    unlimited = reading.unlimited,
                    lastSuccessAt = nowMs,
                    lastAttemptAt = nowMs,
                    queryConfig = queryConfig,
                    queryRequestId = requestId,
                )
                val remaining = reading.remaining
                if (remaining != null && remaining.isFinite()) {
                    balanceFacts[accountId] = remaining
                } else {
                    balanceFacts.remove(accountId)
                }
            } else {
                val existing = records[accountId] ?: QuotaSnapshotRecord.EMPTY
                records[accountId] = existing.copy(
                    error = outcome.error ?: QuotaSnapshotDefaults.FAILURE_ERROR,
                    code = outcome.code,
                    diagnostics = outcome.diagnostics,
                    lastAttemptAt = nowMs,
                    queryRequestId = requestId,
                )
            }
        }
        return true
    }

    /** 上游 `load(account_id)`：缺失返回默认记录；读时不修改缓存，只对缺口做 `hydrate` 兜底。 */
    fun record(accountId: String): QuotaSnapshotRecord = synchronized(lock) {
        QuotaSnapshotRecord.hydrate(records[accountId] ?: QuotaSnapshotRecord.EMPTY)
    }

    /** 全部快照的有序只读副本（按账号 ID 升序，等价 BTreeMap 遍历顺序）；每条做 `hydrate` 兜底。 */
    fun snapshot(): Map<String, QuotaSnapshotRecord> = synchronized(lock) {
        val copy = LinkedHashMap<String, QuotaSnapshotRecord>(records.size)
        for ((id, rec) in records) copy[id] = QuotaSnapshotRecord.hydrate(rec)
        copy
    }

    /** 最后成功余额事实的只读副本（账号 ID → 有限余额，按 ID 升序）。 */
    fun balanceFacts(): Map<String, Double> = synchronized(lock) {
        val copy = LinkedHashMap<String, Double>(balanceFacts.size)
        for ((id, value) in balanceFacts) copy[id] = value
        copy
    }

    /** 上游 `prune_orphans`：移除 `knownAccountIds` 之外的快照与余额事实；返回被清理的快照条数。 */
    fun pruneOrphans(knownAccountIds: Collection<String>): Int {
        val known = knownAccountIds.toSet()
        return synchronized(lock) {
            val before = records.size
            val recordIt = records.keys.iterator()
            while (recordIt.hasNext()) {
                if (recordIt.next() !in known) recordIt.remove()
            }
            val factIt = balanceFacts.keys.iterator()
            while (factIt.hasNext()) {
                if (factIt.next() !in known) factIt.remove()
            }
            before - records.size
        }
    }

    /** 清空全部快照与余额事实（等价重建空表）。 */
    fun clear() {
        synchronized(lock) {
            records.clear()
            balanceFacts.clear()
        }
    }
}