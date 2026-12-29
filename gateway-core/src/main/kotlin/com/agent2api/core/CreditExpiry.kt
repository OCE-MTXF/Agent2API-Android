package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Credit consumption report: "used vs expired" split — pure logic.
 *
 * Ported from upstream v3.7.6 `desktop-tauri/src-tauri/server/src/server/core/credit_expiry.rs`
 * (559 lines, no inline `#[cfg(test)]`). Balance-only providers (AutoClaw / Zhipu Qingyan /
 * WorkBuddy / Trae / Qoder / ModelScope ...) see their remaining quota drop when time-limited
 * credits expire. This module keeps the pure parts of the three-tier identification strategy,
 * always preserving `total = used + expired`:
 *
 * 1. **Explicit expiry declared by upstream at write time** (per pack / per ledger row):
 *    - explicit expiry ledger rows (`credits[]` with `amount < 0` and a name containing
 *      `过期` / `到期` / `expire` case-insensitively, e.g. `{"name":"积分过期","amount":-200,...}`);
 *    - balance packs carrying an expiry time (`credits[].expireAt|expiresAt`,
 *      `quotaSources[].expiresAt|expireAt`): when they vanish at expiry, or their remaining
 *      amount drops without a matching `used` rise, the unexplained remainder is expiry.
 * 2. **In-memory activity at write time** (zero SQL cost, supports same-day
 *    "expire first, use later"): if the process has been alive across the whole settle window
 *    `[prev_ts - SETTLE_LAG_MS, now_ms]` and the account had no real request in it, any
 *    unexplained balance drop is attributed to expiry.
 * 3. **Daily-report fallback at read / rollup time** (covers historical snapshots and the first
 *    window after restart): `request_daily.account_stats` already excludes `is_test = 1`.
 *    An account with no real request on the day (and no cross-midnight delayed settlement within
 *    30 min of 00:00) has its unlabelled `balance:remaining` drop booked as `credit_expired`,
 *    otherwise as `credit_used`.
 *
 * Deliberately NOT in this file (DB / runtime integration is deferred, see the slice report):
 * - `ensure_schema` / `ensure_column` / `table_exists` (SQLite DDL: `credit_expired` columns on
 *   `account_credit_snapshots` and `account_credit_daily`, `account_credit_expiry_state` table);
 * - `load_state` / `save_state` (SQLite JSON persistence of [ExpiryTrackState]);
 * - `migrate_expiry_split_once` (transaction + `account_credit_meta` marker `expiry_split_v1`) and
 *   `reclassify_pruned_daily_rows`'s SQL reads / `UPDATE` — only the row classification is ported,
 *   as [CreditExpiry.classifyPrunedDailyRows];
 * - `load_day_active_accounts` (SQLite `request_daily` lookup) — its JSON parsing is
 *   [CreditExpiry.activeAccountsFromStats] and its date logic is [DayActiveAccounts];
 * - process-global statics (`TRACKER_READY_SINCE_MS`, `LAST_REAL_REQUEST_MS`) — replaced by an
 *   injectable [CreditActivityTracker] instance whose clock is passed in by the caller;
 * - call sites in `credit_snapshots.rs` (`record`, `write_snapshots_with_usage`, `should_write_from_last`,
 *   `rollup_days`, `read_stats`, `ensure_tables`) and `request_stats/writer.rs`; no Android
 *   counterpart exists yet (checked: `gateway-core` has no credit snapshot/report code).
 *
 * Behaviour-equivalent Kotlin adaptations:
 * - Rust `Option<&Value>` / `serde_json::Value` become nullable `JsonElement`; numbers are only
 *   read from JSON numbers (numeric strings and booleans are never coerced), matching
 *   `Value::as_f64` / `Value::as_i64`.
 * - Rust `{:.4}` / `{:.2}` fixed formatting (round-half-to-even) is reproduced with
 *   `BigDecimal.setScale(digits, RoundingMode.HALF_EVEN)` + `toPlainString()`; `toString()` of
 *   Rust `f64` is never used in any key.
 * - Rust `to_ascii_lowercase` is reproduced by [asciiLower] (only `A-Z` are folded) for the
 *   `expir` name check.
 * - Mutating helpers (`markRuntimeReady`, `noteRealRequest`, `hadNoRecentRequestInMemory`) live
 *   on [CreditActivityTracker] instead of process statics; thread-safety is kept.
 * - `observe_balance_expiry` is split into the pure [CreditExpiry.observeBalanceExpiry], which
 *   takes the loaded state and returns the new state + stamped value + suggested persistence
 *   action; the caller performs the actual SQLite load/save/delete.
 */

/** In-memory runtime activity tracker (upstream `mark_runtime_ready` / `note_real_request` statics). */
class CreditActivityTracker {
    @Volatile
    private var readySinceMs: Long = 0L
    private val lastRealRequestMs = HashMap<String, Long>()

    /**
     * Marks the server as started at [nowMs], enabling in-process activity tracking.
     * Mirrors `mark_runtime_ready`: non-positive values are ignored, later calls overwrite.
     */
    fun markRuntimeReady(nowMs: Long) {
        if (nowMs > 0) {
            synchronized(this) { readySinceMs = nowMs }
        }
    }

    /**
     * Records one real (non-test) request timestamp for [accountId]. Mirrors `note_real_request`:
     * the id is trimmed, blank ids and non-positive timestamps are ignored, and only a newer
     * timestamp replaces the stored one. Kept in memory only.
     */
    fun noteRealRequest(accountId: String, tsMs: Long) {
        val id = accountId.trim()
        if (id.isEmpty() || tsMs <= 0) return
        synchronized(this) {
            val slot = lastRealRequestMs[id] ?: 0L
            if (tsMs > slot) lastRealRequestMs[id] = tsMs
        }
    }

    /** Current `TRACKER_READY_SINCE_MS` value (0 = not ready). */
    val readySince: Long get() = readySinceMs

    /**
     * Mirrors `had_no_recent_request_in_memory`: true iff the process has covered the whole
     * `[prevTs - SETTLE_LAG_MS, nowMs]` window and the account had no real request inside it.
     */
    fun hadNoRecentRequestInMemory(accountId: String, prevTs: Long, nowMs: Long): Boolean {
        val readySince = readySinceMs
        if (readySince <= 0 || nowMs < prevTs || prevTs < readySince + CreditExpiry.SETTLE_LAG_MS) {
            return false
        }
        val lastTs = synchronized(this) { lastRealRequestMs[accountId] }
        return if (lastTs != null) lastTs < prevTs - CreditExpiry.SETTLE_LAG_MS else true
    }
}

/**
 * Upstream `ExpiryTrackState` (persisted as `state_json`), default = all zero/empty.
 * [lastTs] of 0 means "no state yet"; observe then falls back to the last snapshot's timestamp.
 */
data class ExpiryTrackState(
    val lastTs: Long = 0L,
    val pendingExpired: Double = 0.0,
    val seenEvents: List<String> = emptyList(),
    val trackedPacks: List<TrackedPack> = emptyList(),
)

/** Upstream `TrackedPack`: an expiring balance pack observed in `usage`. */
data class TrackedPack(
    val key: String,
    val expireAt: Long,
    val remain: Double,
    val used: Double? = null,
)

/** Upstream `ExpiryLedgerEvent`: one positive expiry amount declared by an upstream ledger row. */
data class ExpiryLedgerEvent(
    val key: String,
    val at: Long,
    val amount: Double,
)

/** Upstream `last_sample: Option<(i64, f64, f64)>` = (timestamp, used, remaining). */
data class WalletSample(
    val ts: Long,
    val used: Double,
    val remaining: Double,
)

/** Upstream `DayActiveAccounts`: accounts with real requests today and on the previous day. */
data class DayActiveAccounts(
    val today: Set<String> = emptySet(),
    val yesterday: Set<String> = emptySet(),
) {
    /**
     * Mirrors `DayActiveAccounts::is_active_at`: active if the account had a real request today,
     * or it is within the first [CreditExpiry.MIDNIGHT_SETTLE_MS] after [dayStartTs] and the
     * account was active yesterday (cross-midnight delayed settlement buffer).
     */
    fun isActiveAt(accountId: String, currTs: Long, dayStartTs: Long): Boolean {
        if (today.contains(accountId)) return true
        return currTs >= dayStartTs &&
            currTs - dayStartTs <= CreditExpiry.MIDNIGHT_SETTLE_MS &&
            yesterday.contains(accountId)
    }

    companion object {
        /** Builds the set pair directly from two `request_daily.account_stats` arrays. */
        fun fromStats(todayStats: List<JsonElement>, yesterdayStats: List<JsonElement>): DayActiveAccounts =
            DayActiveAccounts(
                today = CreditExpiry.activeAccountsFromStats(todayStats),
                yesterday = CreditExpiry.activeAccountsFromStats(yesterdayStats),
            )
    }
}

/** One pruned `account_credit_daily` row considered by the one-time expiry-split migration. */
data class PrunedDailyRow(
    val accountId: String,
    val day: String,
    val creditUsed: Double,
)

/**
 * Result of `reclassify_pruned_daily_rows` for one row: the caller must run
 * `UPDATE account_credit_daily SET credit_expired = ?, credit_used = 0.0 WHERE account_id = ? AND day = ?`
 * with [creditExpired] set to the old `creditUsed`.
 */
data class ExpiryReclassification(
    val accountId: String,
    val day: String,
    val creditExpired: Double,
)

/** What the caller should do with `account_credit_expiry_state` after an observation. */
enum class ExpiryPersistAction {
    /** State unchanged: no SQL. */
    NONE,

    /** `INSERT OR REPLACE` the serialized state. */
    SAVE,

    /** `DELETE FROM account_credit_expiry_state WHERE account_id = ?`. */
    DELETE,
}

/** Result of [CreditExpiry.observeBalanceExpiry]. */
data class ExpiryObservation(
    val state: ExpiryTrackState,
    /** Value to stamp into `credit_expired` of the balance snapshot (0.0 when not writing). */
    val stamped: Double,
    val persistAction: ExpiryPersistAction,
)

/** Pure port of upstream `core/credit_expiry.rs`. Holds no mutable state. */
object CreditExpiry {
    /** Filters floating-point arithmetic noise (upstream `EPSILON`). */
    const val EPSILON: Double = 1e-6

    /** Upstream settlement lag allowance (measured WorkBuddy delay ~16 min; 60 min margin). */
    const val SETTLE_LAG_MS: Long = 60L * 60 * 1000

    /** Cross-midnight settlement buffer: 00:00-00:30 may reuse yesterday's activity. */
    const val MIDNIGHT_SETTLE_MS: Long = 30L * 60 * 1000

    /** Clock-skew tolerance between upstream and local clock (5 minutes). */
    const val CLOCK_SKEW_MS: Long = 5L * 60 * 1000

    /** Only track packs expiring within the next 7 days to bound persisted state size. */
    const val TRACK_HORIZON_MS: Long = 7L * 86_400_000

    /** Maximum retained processed ledger-event keys (oldest are dropped first). */
    const val MAX_SEEN_EVENTS: Int = 32

    /** `account_credit_meta` marker written once by the deferred migration. */
    const val META_MIGRATION_KEY: String = "expiry_split_v1"

    /** Upstream `parse_ts_ms`: positive epoch seconds (< 1e10) become ms, larger values pass through. */
    fun parseTsMs(value: JsonElement?): Long? {
        val raw = jsonLong(value) ?: jsonNumber(value)?.toLong() ?: return null
        if (raw <= 0L) return null
        return if (raw < 10_000_000_000L) raw * 1000L else raw
    }

    /**
     * Upstream `extract_expiry_ledger_events`: `usage.credits[]` rows whose `amount` is finite and
     * `< -EPSILON`, whose `at` parses, and whose trimmed `name` contains `过期` / `到期` /
     * ASCII-case-insensitive `expir`. `amount` is returned positive; the key is
     * `"{at}:{positive:.4}:{trimmedName}"`.
     */
    fun extractExpiryLedgerEvents(usage: JsonElement?): List<ExpiryLedgerEvent> {
        val credits = (usage as? JsonObject)?.get("credits") as? JsonArray ?: return emptyList()
        val out = ArrayList<ExpiryLedgerEvent>()
        for (item in credits) {
            val obj = item as? JsonObject ?: continue
            val amount = jsonNumber(obj["amount"])?.takeIf { it < -EPSILON } ?: continue
            val at = parseTsMs(obj["at"]) ?: continue
            val name = stringOrEmpty(obj["name"]).trim()
            val lower = asciiLower(name)
            val isExpiry = name.contains("过期") || name.contains("到期") || lower.contains("expir")
            if (!isExpiry) continue
            val positive = -amount
            val key = "${at}:${fixed(positive, 4)}:${name}"
            out.add(ExpiryLedgerEvent(key = key, at = at, amount = positive))
        }
        return out
    }

    /**
     * Upstream `extract_expiring_packs`:
     * - `usage.credits[]`: skipped when JS-truthy `record` is set (ledger rows go through
     *   [extractExpiryLedgerEvents]); requires `expireAt` (else `expiresAt`) and finite `remain`;
     *   `used` optional finite; `grantAt` (else `startAt`) defaults to 0; `total` defaults to 0.0;
     *   key = `"c:{expireAt}:{grantAt}:{total:.2}:{trimmedName}"`.
     * - `usage.quotaSources[]`: requires `expiresAt` (else `expireAt`) and finite `expiresAmount`
     *   `> EPSILON`; key = `"q:{trimmedId}:{expireAt}"`, `used = null`.
     */
    fun extractExpiringPacks(usage: JsonElement?): List<TrackedPack> {
        val out = ArrayList<TrackedPack>()
        val root = usage as? JsonObject
        val credits = root?.get("credits") as? JsonArray
        if (credits != null) {
            for (item in credits) {
                val obj = item as? JsonObject ?: continue
                if (obj["record"]?.let(::jsTruthy) == true) continue
                val expireAt = parseTsMs(obj["expireAt"] ?: obj["expiresAt"]) ?: continue
                val remain = jsonNumber(obj["remain"]) ?: continue
                val used = jsonNumber(obj["used"])
                val grantAt = parseTsMs(obj["grantAt"] ?: obj["startAt"]) ?: 0L
                val name = stringOrEmpty(obj["name"]).trim()
                val total = jsonNumber(obj["total"]) ?: 0.0
                val key = "c:${expireAt}:${grantAt}:${fixed(total, 2)}:${name}"
                out.add(TrackedPack(key = key, expireAt = expireAt, remain = remain, used = used))
            }
        }
        val sources = root?.get("quotaSources") as? JsonArray
        if (sources != null) {
            for (source in sources) {
                val obj = source as? JsonObject ?: continue
                val expireAt = parseTsMs(obj["expiresAt"] ?: obj["expireAt"]) ?: continue
                val remain = jsonNumber(obj["expiresAmount"])?.takeIf { it > EPSILON } ?: continue
                val id = stringOrEmpty(obj["id"]).trim()
                val key = "q:${id}:${expireAt}"
                out.add(TrackedPack(key = key, expireAt = expireAt, remain = remain, used = null))
            }
        }
        return out
    }

    /**
     * Upstream `active_accounts_on_day_key` JSON classification: an `account_stats` item counts
     * when its trimmed `accountId` is non-empty, `requests > 0`, and (`successful > 0` or
     * `tokens > 0`). Missing / non-integer counters count as 0; strings are never coerced.
     */
    fun activeAccountsFromStats(items: List<JsonElement>): Set<String> {
        val out = LinkedHashSet<String>()
        for (item in items) {
            val obj = item as? JsonObject ?: continue
            val id = stringOrEmpty(obj["accountId"]).trim()
            if (id.isEmpty()) continue
            val requests = jsonLong(obj["requests"]) ?: 0L
            val successful = jsonLong(obj["successful"]) ?: 0L
            val tokens = jsonLong(obj["tokens"]) ?: 0L
            if (requests > 0L && (successful > 0L || tokens > 0L)) out.add(id)
        }
        return out
    }

    /**
     * Parses a raw `request_daily.account_stats` text column (JSON array) and classifies it.
     * Missing text, malformed JSON or a non-array value yield an empty set, matching upstream
     * `raw.is_none()` / `serde_json::from_str::<Vec<Value>>().is_err()` fallbacks.
     */
    fun activeAccountsFromStatsText(text: String?): Set<String> {
        if (text == null) return emptySet()
        val parsed = try {
            Json.parseToJsonElement(text)
        } catch (_: Exception) {
            return emptySet()
        }
        val array = parsed as? JsonArray ?: return emptySet()
        return activeAccountsFromStats(array)
    }

    /**
     * Upstream `reclassify_pruned_daily_rows` loop body (pure part). For every pruned daily row
     * with `credit_used > 0` and `credit_expired = 0` (pre-filtered by the caller): accounts that
     * own a total-wallet snapshot are never touched; otherwise, if the account is not active on
     * that day (via [DayActiveAccounts.isActiveAt] with the day key), its whole `credit_used`
     * is reclassified as `credit_expired` and `credit_used` becomes 0.0. [activeByDay] is memoized
     * by the caller per day key (upstream `day_cache`), and is only invoked for non-total-wallet
     * rows.
     */
    fun classifyPrunedDailyRows(
        rows: List<PrunedDailyRow>,
        totalWalletAccounts: Set<String>,
        activeByDay: (String) -> Set<String>,
    ): List<ExpiryReclassification> {
        if (rows.isEmpty()) return emptyList()
        val out = ArrayList<ExpiryReclassification>()
        val dayCache = HashMap<String, Set<String>>()
        for (row in rows) {
            if (totalWalletAccounts.contains(row.accountId)) continue
            val active = dayCache.getOrPut(row.day) { activeByDay(row.day) }
            if (!active.contains(row.accountId)) {
                out.add(ExpiryReclassification(row.accountId, row.day, row.creditUsed))
            }
        }
        return out
    }

    /**
     * Upstream persistence decision at the end of `observe_balance_expiry`: when the state
     * changed, save it if it is still worthwhile (seen events, tracked packs, or pending expiry);
     * otherwise delete only if a non-default state was previously stored.
     */
    fun persistAction(original: ExpiryTrackState, current: ExpiryTrackState): ExpiryPersistAction {
        if (current == original) return ExpiryPersistAction.NONE
        return when {
            hasWorthwhileState(current) -> ExpiryPersistAction.SAVE
            original != ExpiryTrackState() -> ExpiryPersistAction.DELETE
            else -> ExpiryPersistAction.NONE
        }
    }

    /** Upstream `has_worthwhile_state`. */
    fun hasWorthwhileState(state: ExpiryTrackState): Boolean =
        state.seenEvents.isNotEmpty() ||
            state.trackedPacks.isNotEmpty() ||
            state.pendingExpired > EPSILON

    /**
     * Pure port of upstream `observe_balance_expiry` (SQLite load/save stripped).
     *
     * @param state previously persisted state for [accountId] (load failures should pass the
     *   default state, like upstream `load_state`).
     * @param usage current `usage` JSON snapshot; `null` means "no usage" (the explicit-expiry
     *   branch is skipped entirely, state is left as-is except for the stamped pending reset).
     * @param nowMs injected current timestamp in milliseconds.
     * @param lastSample previous `balance:remaining` wallet snapshot `(ts, used, remaining)`, or null.
     * @param currRemaining current remaining balance of the balance wallet.
     * @param sameLocalDay whether [lastSample]'s timestamp falls on the same local day as [nowMs].
     * @param willWriteSnapshot whether the caller will actually write a snapshot this time; when
     *   false nothing is stamped and pending expiry is retained for the next real write.
     * @param tracker in-memory activity tracker (only consulted when `sameLocalDay` and a
     *   snapshot is being written).
     * @param accountId account owning the balance wallet.
     * @return new state, stamped `credit_expired` value, and the persistence action to apply.
     */
    fun observeBalanceExpiry(
        state: ExpiryTrackState,
        usage: JsonElement?,
        nowMs: Long,
        lastSample: WalletSample?,
        currRemaining: Double,
        sameLocalDay: Boolean,
        willWriteSnapshot: Boolean,
        tracker: CreditActivityTracker,
        accountId: String,
    ): ExpiryObservation {
        val original = state
        var lastTs = state.lastTs
        var pendingExpired = state.pendingExpired
        var seenEvents = state.seenEvents
        var trackedPacks = state.trackedPacks

        val prevTs: Long? = if (lastTs > 0L) lastTs else lastSample?.ts

        if (usage != null) {
            var deltaExplicit = 0.0

            // 1. Explicit expiry ledger rows.
            for (event in extractExpiryLedgerEvents(usage)) {
                if (seenEvents.any { it == event.key }) continue
                if (prevTs != null) {
                    if (event.at > prevTs && event.at <= nowMs + CLOCK_SKEW_MS) {
                        deltaExplicit += event.amount
                    }
                }
                seenEvents = seenEvents + event.key
            }
            if (seenEvents.size > MAX_SEEN_EVENTS) {
                seenEvents = seenEvents.drop(seenEvents.size - MAX_SEEN_EVENTS)
            }

            // 2. Balance packs carrying an expiry time.
            val currentPacks = extractExpiringPacks(usage)
            val currentByKey: Map<String, TrackedPack> = currentPacks.associateBy { it.key }
            if (prevTs != null) {
                for (prevPack in trackedPacks) {
                    if (prevPack.remain <= EPSILON) continue
                    val crossedExpiry = prevPack.expireAt <= nowMs + CLOCK_SKEW_MS &&
                        prevPack.expireAt >= prevTs - CLOCK_SKEW_MS
                    if (!crossedExpiry) continue
                    val currPack = currentByKey[prevPack.key]
                    if (currPack == null) {
                        deltaExplicit += prevPack.remain
                    } else {
                        val remDrop = prevPack.remain - currPack.remain
                        if (remDrop > EPSILON) {
                            val prevUsed = prevPack.used
                            val currUsed = currPack.used
                            val usedRise = if (prevUsed != null && currUsed != null && currUsed > prevUsed) {
                                currUsed - prevUsed
                            } else {
                                0.0
                            }
                            val unexplained = maxOf(remDrop - usedRise, 0.0)
                            if (unexplained > EPSILON) {
                                deltaExplicit += unexplained
                            }
                        }
                    }
                }
            }
            trackedPacks = currentPacks.filter { pack ->
                pack.remain > EPSILON &&
                    pack.expireAt > nowMs - CLOCK_SKEW_MS &&
                    pack.expireAt <= nowMs + TRACK_HORIZON_MS
            }
            if (deltaExplicit > EPSILON) {
                pendingExpired += deltaExplicit
            }
            lastTs = nowMs
        }

        val stamped: Double
        if (willWriteSnapshot) {
            val drop = lastSample?.let { maxOf(it.remaining - currRemaining, 0.0) } ?: 0.0
            var expired = if (drop > EPSILON) minOf(pendingExpired, drop) else 0.0
            if (sameLocalDay && drop - expired > EPSILON) {
                val prev = lastSample
                if (prev != null) {
                    if (tracker.hadNoRecentRequestInMemory(accountId, prev.ts, nowMs)) {
                        expired = drop
                    }
                }
            }
            pendingExpired = 0.0
            stamped = expired
        } else {
            stamped = 0.0
        }

        val newState = ExpiryTrackState(
            lastTs = lastTs,
            pendingExpired = pendingExpired,
            seenEvents = seenEvents,
            trackedPacks = trackedPacks,
        )
        return ExpiryObservation(
            state = newState,
            stamped = stamped,
            persistAction = persistAction(original, newState),
        )
    }

    // ─── JSON scalar helpers (mirror serde_json Value::as_* / js_truthy) ───

    /** Rust `Value::as_f64` restricted to finite numbers; numeric strings / bools are not coerced. */
    private fun jsonNumber(element: JsonElement?): Double? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive is JsonNull || primitive.isString) return null
        return primitive.content.toDoubleOrNull()?.takeIf { it.isFinite() }
    }

    /** Rust `Value::as_i64`: only JSON integers that fit in Long. */
    private fun jsonLong(element: JsonElement?): Long? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive is JsonNull || primitive.isString) return null
        return primitive.content.toLongOrNull()
    }

    /** JS truthiness mirroring `account_store::store_util::js_truthy`. */
    private fun jsTruthy(element: JsonElement?): Boolean {
        if (element == null || element is JsonNull) return false
        if (element is JsonArray || element is JsonObject) return true
        val primitive = element as JsonPrimitive
        if (primitive.isString) return primitive.content.isNotEmpty()
        primitive.content.toBooleanStrictOrNull()?.let { return it }
        val number = primitive.content.toDoubleOrNull() ?: return false
        return number != 0.0
    }

    /** Rust `str` extraction: only JSON strings count; everything else is "". */
    private fun stringOrEmpty(element: JsonElement?): String {
        val primitive = element as? JsonPrimitive ?: return ""
        if (primitive is JsonNull || !primitive.isString) return ""
        return primitive.content
    }

    /** Rust `to_ascii_lowercase`: only A-Z are folded. */
    private fun asciiLower(text: String): String {
        if (text.none { it in 'A'..'Z' }) return text
        val sb = StringBuilder(text.length)
        for (ch in text) sb.append(if (ch in 'A'..'Z') (ch + 32) else ch)
        return sb.toString()
    }

    /**
     * Rust `format!("{:.*}", digits, value)` for finite values: fixed notation, round-half-to-even
     * (the same tie-breaking Rust's float formatter uses), no locale-dependent decimal separator.
     */
    private fun fixed(value: Double, digits: Int): String =
        BigDecimal.valueOf(value).setScale(digits, RoundingMode.HALF_EVEN).toPlainString()
}
