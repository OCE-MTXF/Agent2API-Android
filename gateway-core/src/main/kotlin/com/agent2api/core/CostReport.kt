package com.agent2api.core

import java.math.BigDecimal

/**
 * P0-5 "cost / usage reporting" — pure aggregation core for Agent2API v3.7.6.
 *
 * Ports the report-side data flow of the upstream desktop server:
 * - `request_stats/record.rs`: `is_success` (461-463), `normalized_for_aggregate` (480-498),
 *   `has_billable_tokens` (500-505), `bound_model_accum` (1194-1254) and its constants (1163-1175);
 * - `request_stats/aggregate.rs`: `fold_into_daily` (370-423);
 * - `request_stats/report.rs`: `range_totals` (155-256), `push_model_accum` (260-283),
 *   `model_stat_key` (312-318), `model_breakdown_json` (330-355), `push_provider_accum` (357-383),
 *   `push_account_accum` (385-425), `build_providers` (454-488), `build_models` (513-541),
 *   `infer_provider_from_account_id` (555-562), `effective_account_provider` (564-570),
 *   `build_accounts` (572-615).
 *
 * Scope: per-model / per-provider / per-account cost + usage aggregation. Cost is an input
 * ([RequestUsageRecord.costUsd]); computing it is [ModelPricing]'s job (upstream
 * `record.rs::normalize` 700-727 calls `calc_request_cost_detail_with_tier`). No I/O, no
 * Android dependencies; the only JVM import is [BigDecimal] for serde_json-compatible float
 * formatting inside the serialized-byte budget mirror.
 *
 * All functions are pure (immutable inputs, new values out). Cost sums are plain `Double`
 * addition in list order, exactly like the upstream `f64` sums (order can matter in the last
 * bit; tests use tolerances).
 */

/** One terminal request-log row (subset of upstream `RequestEntry`, record.rs 57-309). */
data class RequestUsageRecord(
    /** HTTP status; `0` = still in progress. */
    val status: Int,
    /** Failure summary; `null` or empty = none (upstream normalizes empty to null). */
    val error: String? = null,
    /** Model-test traffic; never folded into the daily aggregate. */
    val isTest: Boolean = false,
    /** Downstream requested model (client name). */
    val model: String = "",
    /** Upstream model actually called; when present it is the stats key. */
    val upstreamModel: String = "",
    /** Provider id actually carrying the request; empty = unknown. */
    val provider: String = "",
    /** Account id; empty = unknown/not routed through an account. */
    val accountId: String = "",
    /** Account display-name snapshot at request time. */
    val accountName: String = "",
    val promptTokens: Long = 0L,
    val completionTokens: Long = 0L,
    val totalTokens: Long = 0L,
    val cacheReadTokens: Long = 0L,
    val cacheCreationTokens: Long = 0L,
    /** Pre-computed USD cost; `null` = no price for this request (not the same as 0.0). */
    val costUsd: Double? = null,
)

/** Per-model accumulation for one day (upstream `ModelAccum`, record.rs 1257-1268). */
data class ModelUsageAccum(
    val model: String,
    val requests: Long = 0L,
    val tokens: Long = 0L,
    val costUsd: Double = 0.0,
    val unpricedRequests: Long = 0L,
)

/** Per-provider accumulation (upstream `ProviderAccum`, record.rs 1278-1292). Failures are derived. */
data class ProviderUsageAccum(
    val provider: String,
    val requests: Long = 0L,
    val successful: Long = 0L,
    val tokens: Long = 0L,
    val costUsd: Double = 0.0,
    val unpricedRequests: Long = 0L,
)

/** Per-account accumulation (upstream `AccountAccum`, record.rs 1308-1326). */
data class AccountUsageAccum(
    val accountId: String,
    val accountName: String = "",
    /** Stored provider hint; legacy `"local-direct"` is treated as absent (report.rs 385-425). */
    val provider: String = "",
    val requests: Long = 0L,
    val successful: Long = 0L,
    val tokens: Long = 0L,
    val costUsd: Double = 0.0,
    val unpricedRequests: Long = 0L,
)

/** One day of aggregate counters (subset of upstream `DailyEntry`, record.rs 1040-1139). */
data class DailyUsageEntry(
    /** `yyyy-MM-dd`; fixed-width so lexicographic order equals time order. */
    val date: String,
    val requests: Long = 0L,
    val successful: Long = 0L,
    val tokens: Long = 0L,
    val cacheHitTokens: Long = 0L,
    val cacheInputTokens: Long = 0L,
    val costUsd: Double = 0.0,
    val unpricedRequests: Long = 0L,
    val modelTokens: List<ModelUsageAccum> = emptyList(),
    val providerStats: List<ProviderUsageAccum> = emptyList(),
    val accountStats: List<AccountUsageAccum> = emptyList(),
) {
    companion object {
        /** Fresh zeroed day (upstream `DailyEntry::new`, record.rs 1103). */
        fun empty(date: String): DailyUsageEntry = DailyUsageEntry(date = date)
    }
}

/** Range-level totals (upstream `RangeTotals`, report.rs 141-151). */
data class RangeUsageTotals(
    val requests: Long = 0L,
    val successful: Long = 0L,
    val tokens: Long = 0L,
    val costUsd: Double = 0.0,
    val unpricedRequests: Long = 0L,
    /** Days inside the range that have `requests > 0`. */
    val activeDays: Long = 0L,
    val modelTotals: List<ModelUsageAccum> = emptyList(),
    val providerTotals: List<ProviderUsageAccum> = emptyList(),
    val accountTotals: List<AccountUsageAccum> = emptyList(),
)

/** Row of `/api/stats/summary` `providers` (report.rs 454-488). */
data class UsageProviderRow(
    val id: String,
    val label: String,
    val requests: Long,
    val success: Long,
    val failures: Long,
    val totalTokens: Long,
    val costUsd: Double,
    val unpricedRequests: Long,
)

/** Row of `/api/stats/summary` `accounts` (report.rs 572-615). */
data class UsageAccountRow(
    val id: String,
    val label: String,
    val requests: Long,
    val success: Long,
    val failures: Long,
    val totalTokens: Long,
    val costUsd: Double,
    val unpricedRequests: Long,
    /** Effective provider id, only when resolvable. */
    val provider: String? = null,
    /** Resolved display label, only when [provider] is present. */
    val providerLabel: String? = null,
)

/** Row of `/api/stats/summary` `models` (report.rs 513-541). */
data class UsageModelRow(
    val model: String,
    val label: String,
    val requests: Long,
    val totalTokens: Long,
    val costUsd: Double,
    val unpricedRequests: Long,
)

/** Row of the model-usage breakdown (report.rs 330-355). */
data class UsageModelBreakdownRow(
    val model: String,
    val label: String,
    val tokens: Long,
    val requests: Long,
    val costUsd: Double,
    val unpricedRequests: Long,
)

/** Summary block for one range: totals + the three per-dimension tables. */
data class UsageReport(
    val totals: RangeUsageTotals,
    val providers: List<UsageProviderRow>,
    val accounts: List<UsageAccountRow>,
    val models: List<UsageModelRow>,
)

/**
 * Pure cost/usage aggregation, one function per upstream helper so each branch can be tested
 * and wired independently.
 */
object CostReport {

    // ── labels and bounds (report.rs 28/35/495, record.rs 1163-1175) ────────────────────────

    const val UNKNOWN_PROVIDER_LABEL: String = "未知"
    const val UNKNOWN_ACCOUNT_LABEL: String = "未知账号"
    const val UNKNOWN_MODEL_LABEL: String = "未知模型"
    const val OVERFLOW_MODEL: String = "其他"

    /** Entry ceiling for a per-model table (`MAX_MODEL_ENTRIES`). */
    const val MAX_MODEL_ENTRIES: Int = 200

    /** Serialized-byte budget for a per-model table (`MAX_MODEL_TOKENS_BYTES` = 64 KiB). */
    const val MAX_MODEL_TOKENS_BYTES: Int = 64 * 1024

    /** Byte allowance for the overflow bucket plus array punctuation (`OVERFLOW_BUCKET_BYTES`). */
    const val OVERFLOW_BUCKET_BYTES: Int = 256

    /** Origin marker for requests that never traversed a stored account (record.rs 312). */
    const val ORIGIN_LOCAL_DIRECT: String = "local_direct"

    /** Virtual account-id prefix used by local direct requests (report.rs 555-562). */
    const val LOCAL_DIRECT_ACCOUNT_PREFIX: String = "local-direct:"

    // ── request-level semantics (record.rs) ─────────────────────────────────────────────────

    /**
     * Upstream `RequestEntry::is_success` (record.rs 461-463): 2xx **and** no error summary.
     * Streaming requests answer HTTP 200 before the body fails, so status alone is not enough.
     */
    fun isSuccess(record: RequestUsageRecord): Boolean =
        record.status in 200..299 && record.error.isNullOrEmpty()

    /**
     * Upstream `RequestEntry::has_billable_tokens` (record.rs 500-505): any positive prompt,
     * completion, cache-read or cache-creation count. `totalTokens` alone does not qualify, and
     * failed requests that were already zeroed never qualify.
     */
    fun hasBillableTokens(record: RequestUsageRecord): Boolean =
        record.promptTokens > 0L ||
            record.completionTokens > 0L ||
            record.cacheReadTokens > 0L ||
            record.cacheCreationTokens > 0L

    /**
     * Upstream `RequestEntry::normalized_for_aggregate` (record.rs 480-498): a non-success
     * record is copied with every token count zeroed and `costUsd = null`; success is returned
     * unchanged. Idempotent. Upstream calls this only on the legacy-import path; new rows are
     * already normalized at write time (record.rs 663-887).
     */
    fun normalizedForAggregate(record: RequestUsageRecord): RequestUsageRecord {
        if (isSuccess(record)) return record
        return record.copy(
            promptTokens = 0L,
            completionTokens = 0L,
            totalTokens = 0L,
            cacheReadTokens = 0L,
            cacheCreationTokens = 0L,
            costUsd = null,
        )
    }

    /**
     * Upstream `report::model_stat_key` (report.rs 312-318): the upstream model name when it
     * was recorded, otherwise the downstream model name (empty included).
     */
    fun modelStatKey(model: String, upstreamModel: String): String =
        if (upstreamModel.isEmpty()) model else upstreamModel

    // ── daily folding (aggregate.rs `fold_into_daily`, 370-423) ────────────────────────────

    /**
     * Folds one request row into one day and returns the new day value.
     *
     * Parity points:
     * - rows with `status == 0` (in progress) or `isTest` are ignored entirely;
     * - `requests += 1` for every other row, including failures;
     * - `successful += 1` only when [isSuccess];
     * - `tokens += totalTokens`, `cacheHitTokens += cacheReadTokens`, `cacheInputTokens += promptTokens`;
     * - `costUsd`: finite and `>= 0` contributes its value, anything else (null / NaN / infinity /
     *   negative) contributes `0.0`;
     * - `unpricedRequests += 1` only when the row has billable tokens **and** `costUsd == null`
     *   (a negative or NaN cost is not counted as unpriced);
     * - the row then lands in `modelTokens` (keyed by [modelStatKey]) and `providerStats`
     *   (keyed by provider, empty included), and its two counters land in `accountStats`
     *   (keyed by account id, empty included); record counts come from those pushes, not from
     *   the day scalars, so the two stay consistent after [aggregateRange] residuals;
     * - finally [boundModelAccum] enforces the per-model table budget.
     */
    fun foldIntoDaily(day: DailyUsageEntry, record: RequestUsageRecord): DailyUsageEntry {
        if (record.status == 0 || record.isTest) return day

        val success = isSuccess(record)
        val successFlag = if (success) 1L else 0L
        val itemCost = if (record.costUsd != null && record.costUsd.isFinite() && record.costUsd >= 0.0) {
            record.costUsd
        } else {
            0.0
        }
        val itemUnpriced = if (hasBillableTokens(record) && record.costUsd == null) 1L else 0L

        val tokens = record.totalTokens
        val nextModels = boundModelAccum(
            pushModelAccum(
                day.modelTokens,
                modelStatKey(record.model, record.upstreamModel),
                tokens,
                1L,
                itemCost,
                itemUnpriced,
            ),
        )
        val nextProviders = pushProviderAccum(
            day.providerStats,
            record.provider,
            1L,
            successFlag,
            tokens,
            itemCost,
            itemUnpriced,
        )
        val nextAccounts = pushAccountAccum(
            day.accountStats,
            record.accountId,
            record.accountName,
            record.provider,
            1L,
            successFlag,
            tokens,
            itemCost,
            itemUnpriced,
        )
        return day.copy(
            requests = day.requests + 1L,
            successful = day.successful + successFlag,
            tokens = day.tokens + tokens,
            cacheHitTokens = day.cacheHitTokens + record.cacheReadTokens,
            cacheInputTokens = day.cacheInputTokens + record.promptTokens,
            costUsd = day.costUsd + itemCost,
            unpricedRequests = day.unpricedRequests + itemUnpriced,
            modelTokens = nextModels,
            providerStats = nextProviders,
            accountStats = nextAccounts,
        )
    }

    /**
     * Convenience: fold a whole list of rows for one date, starting from [DailyUsageEntry.empty].
     * Rows are processed in list order, exactly like upstream's row-order fold.
     */
    fun foldDay(date: String, records: Iterable<RequestUsageRecord>): DailyUsageEntry {
        var day = DailyUsageEntry.empty(date)
        for (record in records) {
            day = foldIntoDaily(day, record)
        }
        return day
    }

    // ── accum push helpers (report.rs 260-283, 357-383, 385-425) ───────────────────────────

    /**
     * Upstream `report::push_model_accum` (report.rs 260-283): add to the entry whose `model`
     * matches, else append. Argument order mirrors upstream: `tokens` before `requests`.
     */
    fun pushModelAccum(
        list: List<ModelUsageAccum>,
        model: String,
        tokens: Long,
        requests: Long,
        costUsd: Double,
        unpricedRequests: Long,
    ): List<ModelUsageAccum> {
        val index = list.indexOfFirst { it.model == model }
        if (index >= 0) {
            val existing = list[index]
            return list.toMutableList().also {
                it[index] = existing.copy(
                    requests = existing.requests + requests,
                    tokens = existing.tokens + tokens,
                    costUsd = existing.costUsd + costUsd,
                    unpricedRequests = existing.unpricedRequests + unpricedRequests,
                )
            }
        }
        return list + ModelUsageAccum(model, requests, tokens, costUsd, unpricedRequests)
    }

    /** Upstream `report::push_provider_accum` (report.rs 357-383). Empty provider id is kept. */
    fun pushProviderAccum(
        list: List<ProviderUsageAccum>,
        provider: String,
        requests: Long,
        successful: Long,
        tokens: Long,
        costUsd: Double,
        unpricedRequests: Long,
    ): List<ProviderUsageAccum> {
        val index = list.indexOfFirst { it.provider == provider }
        if (index >= 0) {
            val existing = list[index]
            return list.toMutableList().also {
                it[index] = existing.copy(
                    requests = existing.requests + requests,
                    successful = existing.successful + successful,
                    tokens = existing.tokens + tokens,
                    costUsd = existing.costUsd + costUsd,
                    unpricedRequests = existing.unpricedRequests + unpricedRequests,
                )
            }
        }
        return list + ProviderUsageAccum(provider, requests, successful, tokens, costUsd, unpricedRequests)
    }

    /**
     * Upstream `report::push_account_accum` (report.rs 385-425). Matching is by account id only.
     * On match: non-empty `accountName` replaces the stored snapshot; non-empty `provider` other
     * than the legacy `"local-direct"` marker replaces the stored provider. On append a
     * `"local-direct"` provider is stored as empty.
     */
    fun pushAccountAccum(
        list: List<AccountUsageAccum>,
        accountId: String,
        accountName: String,
        provider: String,
        requests: Long,
        successful: Long,
        tokens: Long,
        costUsd: Double,
        unpricedRequests: Long,
    ): List<AccountUsageAccum> {
        val index = list.indexOfFirst { it.accountId == accountId }
        if (index >= 0) {
            val existing = list[index]
            return list.toMutableList().also {
                it[index] = existing.copy(
                    accountName = if (accountName.isNotEmpty()) accountName else existing.accountName,
                    provider = if (provider.isNotEmpty() && provider != "local-direct") provider else existing.provider,
                    requests = existing.requests + requests,
                    successful = existing.successful + successful,
                    tokens = existing.tokens + tokens,
                    costUsd = existing.costUsd + costUsd,
                    unpricedRequests = existing.unpricedRequests + unpricedRequests,
                )
            }
        }
        return list + AccountUsageAccum(
            accountId = accountId,
            accountName = accountName,
            provider = if (provider == "local-direct") "" else provider,
            requests = requests,
            successful = successful,
            tokens = tokens,
            costUsd = costUsd,
            unpricedRequests = unpricedRequests,
        )
    }

    // ── bounded per-model tables (record.rs 1163-1254) ──────────────────────────────────────

    /**
     * Upstream `record::bound_model_accum` (record.rs 1194-1254): keeps a per-model table
     * bounded and returns the bounded list.
     *
     * - Fast path: no-op when `size <= 200 (+1 if an "其他" bucket already exists)` and either
     *   the size ceiling [modelAccumCeiling] fits the 64 KiB budget or the exact serialized JSON
     *   size fits it.
     * - Slow path: pull existing "其他" entries out; sort real models by
     *   `tokens > 0` first, then `requests` desc, `tokens` desc, model name asc (UTF-8 bytes);
     *   keep the first `min(200, size)` candidates that still fit
     *   `used + keep + 256 <= 65536`; everything else (plus the pulled bucket) is summed into a
     *   single trailing "其他" entry, emitted only when it carries at least one source entry.
     *   The sums of all four counters are preserved.
     *
     * The serialized size mirrors `serde_json::to_vec(ModelAccum)` byte for byte for the compact
     * struct shape `{"model":…,"requests":…,"tokens":…,"costUsd":…,"unpricedRequests":…}`.
     */
    fun boundModelAccum(list: List<ModelUsageAccum>): List<ModelUsageAccum> {
        val hasOverflow = list.any { it.model == OVERFLOW_MODEL }
        val maxEntries = MAX_MODEL_ENTRIES + if (hasOverflow) 1 else 0
        val ceiling = modelAccumCeiling(list)
        if (list.size <= maxEntries &&
            (ceiling <= MAX_MODEL_TOKENS_BYTES || serializedModelAccumListBytes(list) <= MAX_MODEL_TOKENS_BYTES)
        ) {
            return list
        }

        var overflowRequests = 0L
        var overflowTokens = 0L
        var overflowCostUsd = 0.0
        var overflowUnpriced = 0L
        var hasBucketData = false
        val realModels = ArrayList<ModelUsageAccum>(list.size)
        for (item in list) {
            if (item.model == OVERFLOW_MODEL) {
                overflowRequests += item.requests
                overflowTokens += item.tokens
                overflowCostUsd += item.costUsd
                overflowUnpriced += item.unpricedRequests
                hasBucketData = true
            } else {
                realModels.add(item)
            }
        }
        realModels.sortWith(BOUND_ORDER)

        val candidateCount = minOf(MAX_MODEL_ENTRIES, realModels.size)
        val candidateSizes = IntArray(candidateCount) { serializedModelAccumBytes(realModels[it]) }
        var keep = candidateCount
        var used = 0
        for (i in 0 until keep) used += candidateSizes[i]
        while (keep > 0 && used + keep + OVERFLOW_BUCKET_BYTES > MAX_MODEL_TOKENS_BYTES) {
            keep -= 1
            used -= candidateSizes[keep]
        }
        for (i in keep until realModels.size) {
            val item = realModels[i]
            overflowRequests += item.requests
            overflowTokens += item.tokens
            overflowCostUsd += item.costUsd
            overflowUnpriced += item.unpricedRequests
            hasBucketData = true
        }
        val out = ArrayList<ModelUsageAccum>(keep + 1)
        for (i in 0 until keep) out.add(realModels[i])
        if (hasBucketData) {
            out.add(ModelUsageAccum(OVERFLOW_MODEL, overflowRequests, overflowTokens, overflowCostUsd, overflowUnpriced))
        }
        return out
    }

    /**
     * Upstream `record::model_accum_ceiling` (record.rs 1182-1184):
     * `sum(model_utf8_bytes * 6 + 160) + size + 1`.
     */
    fun modelAccumCeiling(list: List<ModelUsageAccum>): Long {
        var sum = 0L
        for (item in list) sum += item.model.toByteArray(Charsets.UTF_8).size * 6L + 160L
        return sum + list.size + 1L
    }

    // ── range aggregation (report.rs 155-256) ───────────────────────────────────────────────

    /**
     * Upstream `report::range_totals` (report.rs 155-256).
     *
     * Sums daily rows whose `date` falls in the closed range `[startDate, endDate]`
     * (lexicographic, like `BTreeMap::range`), in ascending date order. For every included
     * day: scalars are summed, `activeDays` counts days with `requests > 0`, model rows are
     * merged (then bounded once at the end via [boundModelAccum]), provider and account rows
     * are merged through [pushProviderAccum] / [pushAccountAccum].
     *
     * Residual coverage (report.rs 210-254): after the merge, the difference between the
     * scalar totals and the sums of the per-dimension tables is clamped at `0` and pushed as an
     * extra group with empty id (`""` providers, `""` account) — this repairs legacy daily rows
     * written before a dimension existed. Clamping matters when an old daily row was itself
     * bounded to its own "其他" bucket and the range re-bounds a different set; the range totals
     * keep the scalar totals authoritative.
     */
    fun aggregateRange(
        daily: Collection<DailyUsageEntry>,
        startDate: String,
        endDate: String,
    ): RangeUsageTotals {
        val days = daily.filter { it.date in startDate..endDate }.sortedWith(compareBy(UTF8_STRING_ORDER) { it.date })

        var requests = 0L
        var successful = 0L
        var tokens = 0L
        var costUsd = 0.0
        var unpricedRequests = 0L
        var activeDays = 0L
        var models: List<ModelUsageAccum> = emptyList()
        var providers: List<ProviderUsageAccum> = emptyList()
        var accounts: List<AccountUsageAccum> = emptyList()

        for (day in days) {
            requests += day.requests
            successful += day.successful
            tokens += day.tokens
            costUsd += day.costUsd
            unpricedRequests += day.unpricedRequests
            if (day.requests > 0L) activeDays += 1L
            for (acc in day.modelTokens) {
                models = pushModelAccum(models, acc.model, acc.tokens, acc.requests, acc.costUsd, acc.unpricedRequests)
            }
            for (acc in day.providerStats) {
                providers = pushProviderAccum(
                    providers,
                    acc.provider,
                    acc.requests,
                    acc.successful,
                    acc.tokens,
                    acc.costUsd,
                    acc.unpricedRequests,
                )
            }
            for (acc in day.accountStats) {
                accounts = pushAccountAccum(
                    accounts,
                    acc.accountId,
                    acc.accountName,
                    acc.provider,
                    acc.requests,
                    acc.successful,
                    acc.tokens,
                    acc.costUsd,
                    acc.unpricedRequests,
                )
            }
        }
        models = boundModelAccum(models)

        var coveredRequests = 0L
        var coveredSuccessful = 0L
        var coveredTokens = 0L
        var coveredCost = 0.0
        var coveredUnpriced = 0L
        for (item in providers) {
            coveredRequests += item.requests
            coveredSuccessful += item.successful
            coveredTokens += item.tokens
            coveredCost += item.costUsd
            coveredUnpriced += item.unpricedRequests
        }
        providers = pushProviderAccum(
            providers,
            "",
            maxOf(0L, requests - coveredRequests),
            maxOf(0L, successful - coveredSuccessful),
            maxOf(0L, tokens - coveredTokens),
            maxOf(0.0, costUsd - coveredCost),
            maxOf(0L, unpricedRequests - coveredUnpriced),
        )

        coveredRequests = 0L
        coveredSuccessful = 0L
        coveredTokens = 0L
        coveredCost = 0.0
        coveredUnpriced = 0L
        for (item in accounts) {
            coveredRequests += item.requests
            coveredSuccessful += item.successful
            coveredTokens += item.tokens
            coveredCost += item.costUsd
            coveredUnpriced += item.unpricedRequests
        }
        accounts = pushAccountAccum(
            accounts,
            "",
            "",
            "",
            maxOf(0L, requests - coveredRequests),
            maxOf(0L, successful - coveredSuccessful),
            maxOf(0L, tokens - coveredTokens),
            maxOf(0.0, costUsd - coveredCost),
            maxOf(0L, unpricedRequests - coveredUnpriced),
        )

        return RangeUsageTotals(
            requests = requests,
            successful = successful,
            tokens = tokens,
            costUsd = costUsd,
            unpricedRequests = unpricedRequests,
            activeDays = activeDays,
            modelTotals = models,
            providerTotals = providers,
            accountTotals = accounts,
        )
    }

    // ── row builders (report.rs 330-355, 440-615) ───────────────────────────────────────────

    /**
     * Upstream `report::model_breakdown_json` (report.rs 330-355): rows with `tokens > 0`
     * only, sorted by `tokens` desc, `requests` desc, model asc; empty model id renders as
     * "未知模型".
     */
    fun modelBreakdown(list: List<ModelUsageAccum>): List<UsageModelBreakdownRow> =
        list.filter { it.tokens > 0L }
            .sortedWith(
                Comparator { left, right ->
                    val byTokens = right.tokens.compareTo(left.tokens)
                    if (byTokens != 0) return@Comparator byTokens
                    val byRequests = right.requests.compareTo(left.requests)
                    if (byRequests != 0) return@Comparator byRequests
                    UTF8_STRING_ORDER.compare(left.model, right.model)
                },
            )
            .map { item ->
                UsageModelBreakdownRow(
                    model = item.model,
                    label = if (item.model.isEmpty()) UNKNOWN_MODEL_LABEL else item.model,
                    tokens = item.tokens,
                    requests = item.requests,
                    costUsd = item.costUsd,
                    unpricedRequests = item.unpricedRequests,
                )
            }

    /**
     * Upstream `report::build_models` (report.rs 513-541): all-zero groups are dropped; rows
     * sort by `requests` desc, `tokens` desc, model asc (UTF-8). An empty model id is kept
     * and labelled "未知模型" (unlike the top-model champion pick, which excludes it upstream).
     */
    fun buildModels(totals: List<ModelUsageAccum>): List<UsageModelRow> =
        totals.filter { it.requests > 0L || it.tokens > 0L }
            .sortedWith(
                Comparator { left, right ->
                    val byRequests = right.requests.compareTo(left.requests)
                    if (byRequests != 0) return@Comparator byRequests
                    val byTokens = right.tokens.compareTo(left.tokens)
                    if (byTokens != 0) return@Comparator byTokens
                    UTF8_STRING_ORDER.compare(left.model, right.model)
                },
            )
            .map { item ->
                UsageModelRow(
                    model = item.model,
                    label = if (item.model.isEmpty()) UNKNOWN_MODEL_LABEL else item.model,
                    requests = item.requests,
                    totalTokens = item.tokens,
                    costUsd = item.costUsd,
                    unpricedRequests = item.unpricedRequests,
                )
            }

    /**
     * Upstream `report::build_providers` (report.rs 454-488): drop all-zero groups; sort by
     * `requests` desc, `tokens` desc, provider asc (UTF-8); `failures = max(0, requests -
     * successful)`. Empty provider id renders as "未知"; any other id is mapped through
     * [providerLabel] (upstream `providers::label_of`; identity by default here).
     */
    fun buildProviders(
        totals: List<ProviderUsageAccum>,
        providerLabel: (String) -> String = { it },
    ): List<UsageProviderRow> =
        totals.filter { it.requests > 0L || it.tokens > 0L }
            .sortedWith(
                Comparator { left, right ->
                    val byRequests = right.requests.compareTo(left.requests)
                    if (byRequests != 0) return@Comparator byRequests
                    val byTokens = right.tokens.compareTo(left.tokens)
                    if (byTokens != 0) return@Comparator byTokens
                    UTF8_STRING_ORDER.compare(left.provider, right.provider)
                },
            )
            .map { item ->
                UsageProviderRow(
                    id = item.provider,
                    label = if (item.provider.isEmpty()) UNKNOWN_PROVIDER_LABEL else providerLabel(item.provider),
                    requests = item.requests,
                    success = item.successful,
                    failures = maxOf(0L, item.requests - item.successful),
                    totalTokens = item.tokens,
                    costUsd = item.costUsd,
                    unpricedRequests = item.unpricedRequests,
                )
            }

    /**
     * Upstream `report::infer_provider_from_account_id` (report.rs 555-562): for a local-direct
     * virtual account id `local-direct:<provider>:<identity>` return `<provider>` (trimmed)
     * unless it is empty or ASCII-case-insensitively `"unknown"`; any other id returns `null`.
     */
    fun inferProviderFromAccountId(accountId: String): String? {
        if (!accountId.startsWith(LOCAL_DIRECT_ACCOUNT_PREFIX)) return null
        val rest = accountId.substring(LOCAL_DIRECT_ACCOUNT_PREFIX.length)
        val provider = rest.substringBefore(':').trim()
        if (provider.isEmpty() || equalsAsciiIgnoreCase(provider, "unknown")) return null
        return provider
    }

    /**
     * Upstream `report::effective_account_provider` (report.rs 564-570): the stored provider
     * (trimmed) wins unless empty or the legacy `"local-direct"` marker; otherwise infer from
     * the virtual account id, else empty.
     */
    fun effectiveAccountProvider(accountId: String, stored: String): String {
        val trimmed = stored.trim()
        if (trimmed.isNotEmpty() && trimmed != "local-direct") return trimmed
        return inferProviderFromAccountId(accountId) ?: ""
    }

    /**
     * Upstream `report::build_accounts` (report.rs 572-615): drop all-zero groups; sort by
     * `requests` desc, `tokens` desc, account id asc (UTF-8). Label priority is snapshot name →
     * account id → "未知账号". Provider/providerLabel are only set when a provider resolves.
     */
    fun buildAccounts(
        totals: List<AccountUsageAccum>,
        providerLabel: (String) -> String = { it },
    ): List<UsageAccountRow> =
        totals.filter { it.requests > 0L || it.tokens > 0L }
            .sortedWith(
                Comparator { left, right ->
                    val byRequests = right.requests.compareTo(left.requests)
                    if (byRequests != 0) return@Comparator byRequests
                    val byTokens = right.tokens.compareTo(left.tokens)
                    if (byTokens != 0) return@Comparator byTokens
                    UTF8_STRING_ORDER.compare(left.accountId, right.accountId)
                },
            )
            .map { item ->
                val label = when {
                    item.accountName.isNotEmpty() -> item.accountName
                    item.accountId.isNotEmpty() -> item.accountId
                    else -> UNKNOWN_ACCOUNT_LABEL
                }
                val provider = effectiveAccountProvider(item.accountId, item.provider)
                UsageAccountRow(
                    id = item.accountId,
                    label = label,
                    requests = item.requests,
                    success = item.successful,
                    failures = maxOf(0L, item.requests - item.successful),
                    totalTokens = item.tokens,
                    costUsd = item.costUsd,
                    unpricedRequests = item.unpricedRequests,
                    provider = provider.ifEmpty { null },
                    providerLabel = if (provider.isEmpty()) null else providerLabel(provider),
                )
            }

    /**
     * One-stop summary for a range: [aggregateRange] plus the three tables built from it.
     * Mirrors the shape of upstream `/api/stats/summary`: `overview` carries `costUsd` /
     * `unpricedRequests` (from [RangeUsageTotals]), then `providers`, `accounts`, `models`.
     */
    fun buildReport(
        daily: Collection<DailyUsageEntry>,
        startDate: String,
        endDate: String,
        providerLabelOf: (String) -> String = { it },
    ): UsageReport {
        val totals = aggregateRange(daily, startDate, endDate)
        return UsageReport(
            totals = totals,
            providers = buildProviders(totals.providerTotals, providerLabelOf),
            accounts = buildAccounts(totals.accountTotals, providerLabelOf),
            models = buildModels(totals.modelTotals),
        )
    }

    // ── internals: ordering and serde_json-compatible byte sizes ────────────────────────────

    /**
     * Rust `str` ordering (byte-wise UTF-8, unsigned), unlike Kotlin's UTF-16 `String.compareTo`.
     * For ASCII ids (model/provider/account/date) both agree; for CJK and astral names they can
     * differ, and upstream sorting uses the Rust order.
     */
    private val UTF8_STRING_ORDER: Comparator<String> = Comparator { left, right -> compareUtf8(left, right) }

    /** Upstream `bound_model_accum` sort order (record.rs 1227-1233). */
    private val BOUND_ORDER: Comparator<ModelUsageAccum> = Comparator { left, right ->
        val leftPositive = if (left.tokens > 0L) 1 else 0
        val rightPositive = if (right.tokens > 0L) 1 else 0
        if (leftPositive != rightPositive) return@Comparator rightPositive.compareTo(leftPositive)
        val byRequests = right.requests.compareTo(left.requests)
        if (byRequests != 0) return@Comparator byRequests
        val byTokens = right.tokens.compareTo(left.tokens)
        if (byTokens != 0) return@Comparator byTokens
        UTF8_STRING_ORDER.compare(left.model, right.model)
    }

    private fun compareUtf8(left: String, right: String): Int {
        val a = left.toByteArray(Charsets.UTF_8)
        val b = right.toByteArray(Charsets.UTF_8)
        val n = minOf(a.size, b.size)
        for (i in 0 until n) {
            val x = a[i].toInt() and 0xFF
            val y = b[i].toInt() and 0xFF
            if (x != y) return x - y
        }
        return a.size - b.size
    }

    private fun equalsAsciiIgnoreCase(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        for (i in a.indices) {
            val x = a[i]
            val y = b[i]
            if (x != y && asciiLower(x) != asciiLower(y)) return false
        }
        return true
    }

    private fun asciiLower(c: Char): Char = if (c in 'A'..'Z') (c.code + 32).toChar() else c

    // Fixed fragments of `serde_json::to_vec(ModelAccum)`; all ASCII, so length == UTF-8 bytes.
    // JSON_PREFIX is `{"model":` — the opening quote of the model string is part of the
    // literal added by `jsonStringLiteralBytes`.
    private const val JSON_PREFIX = "{\"model\":"
    private const val JSON_AFTER_MODEL = ",\"requests\":"
    private const val JSON_AFTER_REQUESTS = ",\"tokens\":"
    private const val JSON_AFTER_TOKENS = ",\"costUsd\":"
    private const val JSON_AFTER_COST = ",\"unpricedRequests\":"
    private const val JSON_SUFFIX = "}"

    /**
     * Exact serialized JSON byte length of one [ModelUsageAccum] as `serde_json::to_vec` emits
     * it: compact struct field order (`model`, `requests`, `tokens`, `costUsd`,
     * `unpricedRequests`), escaped model string, shortest round-trip float formatting.
     */
    internal fun serializedModelAccumBytes(item: ModelUsageAccum): Int {
        var bytes = JSON_PREFIX.length
        bytes += jsonStringLiteralBytes(item.model)
        bytes += JSON_AFTER_MODEL.length + item.requests.toString().length
        bytes += JSON_AFTER_REQUESTS.length + item.tokens.toString().length
        bytes += JSON_AFTER_TOKENS.length + serdeJsonFloat(item.costUsd).length
        bytes += JSON_AFTER_COST.length + item.unpricedRequests.toString().length
        bytes += JSON_SUFFIX.length
        return bytes
    }

    /** Exact serialized JSON byte length of a `Vec<ModelAccum>`: `[` entry `,` entry `]`. */
    internal fun serializedModelAccumListBytes(list: List<ModelUsageAccum>): Int {
        if (list.isEmpty()) return 2 // "[]"
        var bytes = 2
        for (item in list) bytes += serializedModelAccumBytes(item)
        bytes += list.size - 1
        return bytes
    }

    /** Bytes of a quoted JSON string literal (escaped content plus two quotes). */
    private fun jsonStringLiteralBytes(value: String): Int {
        val escaped = StringBuilder(value.length + 16)
        for (c in value) {
            when (c) {
                '"' -> escaped.append("\\\"")
                '\\' -> escaped.append("\\\\")
                '\b' -> escaped.append("\\b")
                '\u000C' -> escaped.append("\\f")
                '\n' -> escaped.append("\\n")
                '\r' -> escaped.append("\\r")
                '\t' -> escaped.append("\\t")
                else -> {
                    if (c < ' ') {
                        escaped.append("\\u00").append(HEX_DIGITS[(c.code shr 4) and 0xF]).append(HEX_DIGITS[c.code and 0xF])
                    } else {
                        escaped.append(c)
                    }
                }
            }
        }
        return 2 + escaped.toString().toByteArray(Charsets.UTF_8).size
    }

    private const val HEX_DIGITS = "0123456789abcdef"

    /**
     * Shortest round-trip formatting of an `f64`, matching `serde_json` (ryu pretty): plain
     * decimal when `-5 < kk <= 16` where `kk = digits.length - scale` of the shortest decimal
     * (`100.0` → "100.0", `0.00001` → "0.00001"), otherwise scientific (`1.0E-6` → "1e-6",
     * `1e16` → "1e16"). Non-finite values serialize as `null` in serde_json.
     */
    internal fun serdeJsonFloat(value: Double): String {
        if (!value.isFinite()) return "null"
        if (value == 0.0) {
            return if (1.0 / value < 0.0) "-0.0" else "0.0"
        }
        val negative = value < 0.0
        val decimal = BigDecimal(java.lang.Double.toString(kotlin.math.abs(value))).stripTrailingZeros()
        val digits = decimal.unscaledValue().abs().toString()
        val n = digits.length
        val kk = n - decimal.scale()
        val body = when {
            kk in 1..16 -> {
                if (kk >= n) {
                    digits + "0".repeat(kk - n) + ".0"
                } else {
                    digits.substring(0, kk) + "." + digits.substring(kk)
                }
            }
            // -5 < kk <= 0: 0.00…digits (kk == 0 → "0." + digits)
            kk in -4..0 -> "0." + "0".repeat(-kk) + digits
            n == 1 -> digits + "e" + (kk - 1).toString()
            else -> digits.substring(0, 1) + "." + digits.substring(1) + "e" + (kk - 1).toString()
        }
        return if (negative) "-$body" else body
    }
}
