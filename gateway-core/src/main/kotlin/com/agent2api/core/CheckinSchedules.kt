package com.agent2api.core

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Pure Kotlin port of upstream check-in schedule planning:
 * - `server/core/checkin_schedules/target.rs` (target ids / plan entry keys)
 * - `server/core/checkin_schedules/account_plan.rs` (`AccountPlan`, `PlannedAccount`,
 *   `prepare`, `due`, `next_at`, the `take_due` / `mark_*` / `finish_providers`
 *   state transitions and `row_state`)
 * - `server/core/checkin_schedules/times.rs` (schedule timings: effective time /
 *   window, main-fired / retry / next-run selection and schedule overrides)
 * - the read-side normalization of `server/core/checkin_schedules.rs`
 *   (`normalize_schedule_with`, target list / retry numbers / date map)
 *
 * Everything here is pure: no Android imports, no I/O, no wall clock, no global
 * randomness. Clock and randomness are injected explicitly so tests are fully
 * deterministic. Persistence-side helpers (`patch_entry`, `upsert`, `remove`,
 * list/add/save/delete of the schedules config, `legacy_schedule_of`, and the
 * callback-triggering `mark_fired` / `mark_result`) stay in the storage /
 * service layer that consumes this module.
 */

// ---------------------------------------------------------------------------
// target.rs — target ids and plan entry keys
// ---------------------------------------------------------------------------

/** Prefix that turns a provider id into a campaign (activity) check-in target. */
const val CHECKIN_CAMPAIGN_PREFIX: String = "campaign:"

enum class CheckinTargetKind(val wire: String) {
    DAILY("daily"),
    CAMPAIGN("campaign"),
}

/** `(kind, provider)` pair returned by upstream `target::parse`. */
data class CheckinTargetRef(val kind: CheckinTargetKind, val provider: String)

/** Splits `target` into its kind and the real provider id (upstream `target::parse`). */
fun parseCheckinTarget(target: String): CheckinTargetRef =
    if (target.startsWith(CHECKIN_CAMPAIGN_PREFIX)) {
        CheckinTargetRef(CheckinTargetKind.CAMPAIGN, target.removePrefix(CHECKIN_CAMPAIGN_PREFIX))
    } else {
        CheckinTargetRef(CheckinTargetKind.DAILY, target)
    }

/** Real provider id behind a target (`target::provider_id`). */
fun checkinTargetProviderId(target: String): String = parseCheckinTarget(target).provider

/** Target kind (`target::kind_of`). */
fun checkinTargetKind(target: String): CheckinTargetKind = parseCheckinTarget(target).kind

/** Whether the target denotes a campaign check-in (`target::is_campaign`). */
fun isCampaignCheckinTarget(target: String): Boolean =
    checkinTargetKind(target) == CheckinTargetKind.CAMPAIGN

/** Builds the campaign target id for [provider] (`target::campaign_key`). */
fun campaignCheckinKey(provider: String): String = CHECKIN_CAMPAIGN_PREFIX + provider

/**
 * Account-plan entry key (`target::plan_entry_key`):
 * daily targets share one entry per account id; campaign targets get their own
 * key so a daily schedule and a campaign schedule for the same account never
 * overwrite each other.
 */
fun checkinPlanEntryKey(target: String, accountId: String): String =
    if (isCampaignCheckinTarget(target)) CHECKIN_CAMPAIGN_PREFIX + accountId else accountId

/** Parses an entry key back into `(kind, provider)` (`target::parse_plan_entry_key`). */
fun parseCheckinPlanEntryKey(key: String): CheckinTargetRef = parseCheckinTarget(key)

// ---------------------------------------------------------------------------
// Beijing calendar / time-of-day helpers (beijing.rs + auto_checkin times)
// ---------------------------------------------------------------------------

/** Upstream check-in "today" is always UTC+8, independent of the host time zone. */
const val CHECKIN_BEIJING_OFFSET_SECONDS: Long = 8L * 3600L

private const val CHECKIN_DAY_MS: Long = 86_400_000L
private val CHECKIN_BEIJING_OFFSET: ZoneOffset = ZoneOffset.ofHours(8)
private val CHECKIN_DATE_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)

/** UTC millis → Beijing calendar date key `YYYY-MM-DD` (upstream `beijing::date_key`). */
fun checkinBeijingDateKey(ms: Long): String =
    Instant.ofEpochMilli(ms).atOffset(CHECKIN_BEIJING_OFFSET).format(CHECKIN_DATE_FORMAT)

/** Whether [ms] falls on [date] in Beijing time. */
fun checkinIsBeijingDate(ms: Long, date: String): Boolean = checkinBeijingDateKey(ms) == date

/** JS `String(value)` approximation, used only by time normalization. */
private fun checkinJsText(value: JsonElement?): String {
    if (value == null || value is JsonNull) return ""
    return when (value) {
        is JsonPrimitive -> value.content
        is JsonObject -> "[object Object]"
        is JsonArray -> value.joinToString(",") { item ->
            when {
                item is JsonNull -> ""
                item is JsonPrimitive -> item.content
                else -> item.toString()
            }
        }
        else -> value.toString()
    }
}

private fun isCheckinTimeComponent(part: String): Boolean =
    part.isNotEmpty() && part.length <= 2 && part.all { it in '0'..'9' }

/**
 * Normalizes `HH:MM` / `H:MM` / `HH:M` / `H:M` (1-2 ASCII digits per part) to
 * `HH:MM`; anything else, out-of-range values and missing input return `null`
 * (upstream `normalize_time` returns an error message instead; callers map the
 * failure to a default exactly like upstream `.ok()` / `unwrap_or_default()`).
 */
fun checkinNormalizeTime(value: JsonElement?): String? {
    val text = checkinJsText(value).trim()
    val colon = text.indexOf(':')
    if (colon < 0) return null
    val head = text.substring(0, colon)
    val tail = text.substring(colon + 1)
    if (tail.contains(':')) return null
    if (!isCheckinTimeComponent(head) || !isCheckinTimeComponent(tail)) return null
    val hour = head.toIntOrNull() ?: return null
    val minute = tail.toIntOrNull() ?: return null
    if (hour > 23 || minute > 59) return null
    return checkinFormatMinutes(hour * 60L + minute)
}

/** `HH:MM` → minutes since midnight (`today_at_minutes`); invalid → `null`. */
fun checkinTimeOfDayMinutes(timeText: String): Long? {
    val normalized = checkinNormalizeTime(JsonPrimitive(timeText)) ?: return null
    val hour = normalized.substring(0, 2).toLongOrNull() ?: return null
    val minute = normalized.substring(3, 5).toLongOrNull() ?: return null
    return hour * 60L + minute
}

/** Minutes since midnight → `HH:MM`, wrapping across days (`format_minutes`). */
fun checkinFormatMinutes(totalMinutes: Long): String {
    val wrapped = ((totalMinutes % 1440L) + 1440L) % 1440L
    return String.format(Locale.ROOT, "%02d:%02d", wrapped / 60L, wrapped % 60L)
}

/**
 * Beijing instant of `timeText` on the Beijing calendar day of [nowMs]
 * (upstream `today_at`). Invalid times → `null` ("宁可晚签不早撞").
 */
fun checkinTodayAtMs(timeText: String, nowMs: Long): Long? {
    val minutes = checkinTimeOfDayMinutes(timeText) ?: return null
    val date = Instant.ofEpochMilli(nowMs).atOffset(CHECKIN_BEIJING_OFFSET).toLocalDate()
    val at = date.atTime((minutes / 60L).toInt(), (minutes % 60L).toInt()).atOffset(CHECKIN_BEIJING_OFFSET)
    return at.toInstant().toEpochMilli()
}

// ---------------------------------------------------------------------------
// times.rs — schedule timing rules
// ---------------------------------------------------------------------------

// NOTE: prefixed to avoid clashing with the shared top-level constants of the
// same values declared in CheckinTickControl.kt (same package).
const val CHECKIN_SCHEDULES_DEFAULT_TIME: String = "00:01"
const val CHECKIN_SCHEDULES_DEFAULT_RETRY_TIME: String = "00:10"

/** Default spread between start time and end time. */
const val CHECKIN_DEFAULT_SPREAD_MINUTES: Long = 9L

/** Built-in per-provider start times (`provider_times` in times.rs). */
val CHECKIN_PROVIDER_TIMES: List<Pair<String, String>> = listOf(
    "qoder" to "10:01",
    "qoder-intl" to "10:01",
)

/** Built-in declared start time for [provider] (`times::provider_time`). */
fun checkinProviderTime(provider: String): String? =
    CHECKIN_PROVIDER_TIMES.firstOrNull { it.first == provider }?.second

/**
 * Declared start time of a target (`times::declared_time`): campaign targets never
 * declare one; plugin `checkin_time` wins; built-in providers claim their time
 * only while the plugin has no tasks v1 override.
 *
 * [env]'s `pluginCheckinTime` / `pluginHasTasksV1` are injected pure lookups.
 */
fun checkinDeclaredTime(provider: String, env: CheckinPlanEnv): String? {
    if (isCampaignCheckinTarget(provider)) return null
    env.pluginCheckinTime(provider)?.takeIf { it.isNotBlank() }?.let { return it }
    if (!env.pluginHasTasksV1(provider)) return checkinProviderTime(provider)
    return null
}

/** Start time actually used for a provider (`times::effective_time`). */
fun checkinEffectiveTime(schedule: CheckinSchedule, provider: String, env: CheckinPlanEnv): String {
    schedule.providerTimes[provider]?.takeIf { it.isNotEmpty() }?.let { return it }
    checkinDeclaredTime(provider, env)?.let { return it }
    return schedule.time
}

/** `start` shifted by [spread] minutes, capped at 23:59 (`times::end_with_spread`). */
fun checkinEndWithSpread(start: String, spread: Long): String {
    val minutes = checkinTimeOfDayMinutes(start) ?: 1L
    return checkinFormatMinutes(minOf(minutes + spread.coerceAtLeast(0L), 1439L))
}

/** Default end time for [start] = start + default spread (`times::default_time_end`). */
fun checkinDefaultTimeEnd(start: String): String =
    checkinEndWithSpread(start, CHECKIN_DEFAULT_SPREAD_MINUTES)

/** Schedule-wide spread in minutes (`times::spread_minutes`). */
fun checkinSpreadMinutes(schedule: CheckinSchedule): Long {
    val start = checkinTimeOfDayMinutes(schedule.time) ?: 1L
    val end = checkinTimeOfDayMinutes(schedule.timeEnd) ?: 10L
    return (end - start).coerceAtLeast(0L)
}

/** End time actually used for a provider (`times::effective_end`). */
fun checkinEffectiveEnd(schedule: CheckinSchedule, provider: String, env: CheckinPlanEnv): String =
    checkinEndWithSpread(checkinEffectiveTime(schedule, provider, env), checkinSpreadMinutes(schedule))

/** Today's `[start, end]` window in UTC millis for [provider] (`times::provider_window`). */
fun checkinProviderWindowMs(
    schedule: CheckinSchedule,
    provider: String,
    nowMs: Long,
    env: CheckinPlanEnv,
): Pair<Long, Long>? {
    val start = checkinTodayAtMs(checkinEffectiveTime(schedule, provider, env), nowMs) ?: return null
    val end = checkinTodayAtMs(checkinEffectiveEnd(schedule, provider, env), nowMs) ?: return null
    return start to end
}

/** Whether `[start, end]` is a same-day range (`times::valid_range`). */
fun checkinValidRange(start: String, end: String): Boolean {
    val startMinutes = checkinTimeOfDayMinutes(start) ?: return false
    val endMinutes = checkinTimeOfDayMinutes(end) ?: return false
    return endMinutes >= startMinutes
}

private fun checkinFiredOn(map: Map<String, String>, provider: String, date: String): Boolean =
    map[provider] == date

/**
 * Whether today's main run for [provider] has already fired
 * (`times::main_fired`):
 * - account plan dated today → fired unless the provider still has pending accounts;
 * - otherwise, if the per-provider map is non-empty it is authoritative;
 * - legacy fallback: `lastFiredDate == today`.
 */
fun checkinMainFired(schedule: CheckinSchedule, provider: String, today: String): Boolean {
    if (schedule.accountPlan.date == today) return !schedule.accountPlan.pendingFor(provider)
    if (schedule.lastFiredProviders.isNotEmpty()) {
        return schedule.lastFiredProviders[provider] == today
    }
    return schedule.lastFiredDate == today
}

private fun checkinTimePassed(timeText: String, nowMs: Long): Boolean {
    val at = checkinTodayAtMs(timeText, nowMs) ?: return false
    return nowMs >= at
}

/** Providers whose main run is due now (`times::due_providers`). */
fun checkinDueProviders(
    schedule: CheckinSchedule,
    nowMs: Long,
    today: String,
    env: CheckinPlanEnv,
): List<String> = schedule.providers.filter { provider ->
    !checkinMainFired(schedule, provider, today) &&
        checkinTimePassed(checkinEffectiveTime(schedule, provider, env), nowMs)
}

/** Providers that have not fired their main run today (`times::pending_providers`). */
fun checkinPendingProviders(schedule: CheckinSchedule, today: String): List<String> =
    schedule.providers.filter { !checkinMainFired(schedule, it, today) }

/** Overdue providers — upstream `overdue_providers` is `due_providers`. */
fun checkinOverdueProviders(
    schedule: CheckinSchedule,
    nowMs: Long,
    today: String,
    env: CheckinPlanEnv,
): List<String> = checkinDueProviders(schedule, nowMs, today, env)

/**
 * First retry time for [provider] (`times::provider_retry_time`): the later of
 * `retryTime` and `effectiveEnd + max(1, retryGapMinutes)`, or `null` when
 * retry is off (empty `retryTime`) or the result would cross midnight.
 */
fun checkinProviderRetryTime(
    schedule: CheckinSchedule,
    provider: String,
    env: CheckinPlanEnv,
): String? {
    if (schedule.retryTime.isEmpty()) return null
    val base = checkinTimeOfDayMinutes(schedule.retryTime) ?: return null
    val main = checkinTimeOfDayMinutes(checkinEffectiveEnd(schedule, provider, env)) ?: return null
    val gap = schedule.retryGapMinutes.coerceAtLeast(1L)
    val target = maxOf(base, main + gap)
    return if (target < 1440L) checkinFormatMinutes(target) else null
}

/** Providers due for a retry now (`times::retry_due_providers`). */
fun checkinRetryDueProviders(
    schedule: CheckinSchedule,
    nowMs: Long,
    today: String,
    env: CheckinPlanEnv,
): List<String> = schedule.providers.filter { provider ->
    env.servesProvider(checkinTargetProviderId(provider)) &&
        !checkinFiredOn(schedule.lastRetriedProviders, provider, today) &&
        checkinMainFired(schedule, provider, today) &&
        checkinProviderRetryTime(schedule, provider, env)?.let { checkinTimePassed(it, nowMs) } == true
}

private fun checkinNextOccurrenceMs(timeText: String, fired: Boolean, nowMs: Long): Long? {
    val target = checkinTodayAtMs(timeText, nowMs) ?: return null
    return if (fired || target <= nowMs) target + CHECKIN_DAY_MS else target
}

/** Earliest upcoming main run across providers, honoring the current plan (`times::next_run_at`). */
fun checkinNextRunAtMs(
    schedule: CheckinSchedule,
    nowMs: Long,
    today: String,
    env: CheckinPlanEnv,
): Long? {
    var earliest: Long? = if (schedule.accountPlan.date == today) {
        schedule.accountPlan.nextAt(env)?.let { maxOf(it, nowMs) }
    } else {
        null
    }
    for (provider in schedule.providers) {
        if (!env.servesProvider(checkinTargetProviderId(provider))) continue
        val fired = checkinMainFired(schedule, provider, today)
        if (!fired && schedule.accountPlan.date == today) continue
        val at = checkinNextOccurrenceMs(checkinEffectiveTime(schedule, provider, env), fired, nowMs) ?: continue
        earliest = earliest?.let { minOf(it, at) } ?: at
    }
    checkinRetryNextAtMs(schedule, nowMs, today, env)?.let { retry ->
        earliest = earliest?.let { minOf(it, retry) } ?: retry
    }
    return earliest
}

/** Earliest upcoming retry across providers (`times::retry_next_at`). */
fun checkinRetryNextAtMs(
    schedule: CheckinSchedule,
    nowMs: Long,
    today: String,
    env: CheckinPlanEnv,
): Long? {
    if (schedule.retryTime.isEmpty()) return null
    var earliest: Long? = null
    for (provider in schedule.providers) {
        if (!env.servesProvider(checkinTargetProviderId(provider))) continue
        val retryTime = checkinProviderRetryTime(schedule, provider, env) ?: continue
        val target = checkinTodayAtMs(retryTime, nowMs) ?: continue
        val pending = !checkinFiredOn(schedule.lastRetriedProviders, provider, today)
        if (pending && !checkinMainFired(schedule, provider, today) && target <= nowMs) continue
        val next = if (pending) {
            if (target > nowMs) target else nowMs
        } else {
            target + CHECKIN_DAY_MS
        }
        earliest = earliest?.let { minOf(it, next) } ?: next
    }
    return earliest
}

/**
 * Normalizes `providerTimes` against the whitelist (`times::normalize_overrides_with`):
 * unknown providers are dropped; a string blank (or any non-string) value is kept
 * as `""` so "clear the override" survives a round-trip; valid times normalize;
 * invalid strings are dropped.
 */
fun normalizeCheckinProviderTimeOverrides(
    value: JsonElement?,
    known: Collection<String>,
): Map<String, String> {
    val obj = value as? JsonObject ?: return emptyMap()
    val result = LinkedHashMap<String, String>()
    for ((provider, raw) in obj) {
        if (provider !in known) continue
        val text = (raw as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim() ?: ""
        if (text.isEmpty()) {
            result[provider] = ""
            continue
        }
        val normalized = checkinNormalizeTime(raw) ?: continue
        result[provider] = normalized
    }
    return result
}

/**
 * Normalizes `retryTime` (`times::normalize_retry_time`): missing → default `00:10`;
 * a blank string → `""` (retry off); anything else → normalized time or default.
 */
fun normalizeCheckinRetryTime(value: JsonElement?): String {
    if (value == null || value is JsonNull) return CHECKIN_SCHEDULES_DEFAULT_RETRY_TIME
    if (value is JsonPrimitive && value.isString && value.content.trim().isEmpty()) return ""
    return checkinNormalizeTime(value) ?: CHECKIN_SCHEDULES_DEFAULT_RETRY_TIME
}

// ---------------------------------------------------------------------------
// account_plan.rs — models
// ---------------------------------------------------------------------------

/** Persisted account plan for one Beijing date (upstream `AccountPlan`, camelCase JSON). */
@Serializable
data class AccountPlan(
    val date: String = "",
    val accounts: Map<String, PlannedAccount> = emptyMap(),
    /** `provider → [windowStartMs, windowEndMs]`. */
    val windows: Map<String, List<Long>> = emptyMap(),
)

/** One planned entry (upstream `PlannedAccount`, camelCase JSON). */
@Serializable
data class PlannedAccount(
    val provider: String = "",
    val at: Long = 0L,
    val attemptedAt: Long? = null,
    val completedAt: Long? = null,
)

/**
 * Tolerant reader for a persisted `accountPlan` value (`AccountPlan::from_value`):
 * malformed rows / windows are skipped, never fatal.
 */
fun accountPlanFromJson(value: JsonElement?): AccountPlan {
    val obj = value as? JsonObject ?: return AccountPlan()
    val date = obj.jsonStr("date") ?: ""
    val accounts = LinkedHashMap<String, PlannedAccount>()
    (obj["accounts"] as? JsonObject)?.forEach { (key, raw) ->
        val item = raw as? JsonObject ?: return@forEach
        val provider = item.jsonStr("provider") ?: return@forEach
        val at = item.jsonLong("at") ?: return@forEach
        accounts[key] = PlannedAccount(
            provider = provider,
            at = at,
            attemptedAt = item.jsonLong("attemptedAt"),
            completedAt = item.jsonLong("completedAt"),
        )
    }
    val windows = LinkedHashMap<String, List<Long>>()
    (obj["windows"] as? JsonObject)?.forEach { (provider, raw) ->
        val pair = raw as? JsonArray ?: return@forEach
        if (pair.size < 2) return@forEach
        val start = (pair[0] as? JsonPrimitive)?.asCheckinI64() ?: return@forEach
        val end = (pair[1] as? JsonPrimitive)?.asCheckinI64() ?: return@forEach
        windows[provider] = listOf(start, end)
    }
    return AccountPlan(date = date, accounts = accounts, windows = windows)
}

fun accountPlanToJson(plan: AccountPlan): JsonElement = Json.encodeToJsonElement(AccountPlan.serializer(), plan)

// ---------------------------------------------------------------------------
// Environment / dependencies injected into the pure functions
// ---------------------------------------------------------------------------

/** Source of the 64 unsigned random bits used by `random_time`. */
fun interface CheckinRandomSource {
    /** Next raw 64-bit value (interpreted as unsigned). */
    fun nextRandomLong(): Long
}

/**
 * Pure dependency bundle mirroring the upstream host callbacks.
 *
 * Defaults describe a bare host: every provider is served, nothing is active, no
 * plugin timings, master switch on, and a degenerate random source returning 0
 * (always picks the earliest slot). Production callers should pass a real
 * [CheckinRandomSource]; tests pass a deterministic one.
 */
data class CheckinPlanEnv(
    /** `plugin_host::serves_provider` on the real provider id. */
    val servesProvider: (String) -> Boolean = { true },
    /** Whether a check-in run is currently active for the real provider id. */
    val activeForProvider: (String) -> Boolean = { false },
    /** Plugin manifest `checkin_time` for the provider, if any. */
    val pluginCheckinTime: (String) -> String? = { null },
    /** Whether the plugin declares the tasks v1 capability. */
    val pluginHasTasksV1: (String) -> Boolean = { false },
    /** `auto_checkin::master_enabled()`. */
    val masterEnabled: Boolean = true,
    val random: CheckinRandomSource = CheckinRandomSource { 0L },
)

// ---------------------------------------------------------------------------
// account_plan.rs — pure queries
// ---------------------------------------------------------------------------

/** Whether any account of [provider] is still unattempted (`pending_for`). */
fun AccountPlan.pendingFor(provider: String): Boolean =
    accounts.values.any { it.provider == provider && it.attemptedAt == null }

/**
 * Entry keys due at [nowMs] (`due`): plan is for today (Beijing), `at <= nowMs`,
 * not attempted, provider served and not currently active. Sorted by `(at, key)`.
 *
 * Upstream compares the plan date against the real Beijing clock; this port uses
 * [nowMs] as the single clock so callers/tests stay deterministic.
 */
fun AccountPlan.due(nowMs: Long, env: CheckinPlanEnv): List<String> {
    if (date != checkinBeijingDateKey(nowMs)) return emptyList()
    return accounts.entries
        .filter { (_, account) ->
            val real = checkinTargetProviderId(account.provider)
            account.at <= nowMs &&
                account.attemptedAt == null &&
                env.servesProvider(real) &&
                !env.activeForProvider(real)
        }
        .sortedWith(compareBy<Map.Entry<String, PlannedAccount>> { it.value.at }.thenBy { it.key })
        .map { it.key }
}

/** Earliest `at` among pending, served, inactive accounts (`next_at`), or `null`. */
fun AccountPlan.nextAt(env: CheckinPlanEnv): Long? =
    accounts.values
        .filter { account ->
            val real = checkinTargetProviderId(account.provider)
            account.attemptedAt == null && env.servesProvider(real) && !env.activeForProvider(real)
        }
        .minOfOrNull { it.at }

// ---------------------------------------------------------------------------
// account_plan.rs — prepare
// ---------------------------------------------------------------------------

/**
 * Slot-based deterministic-injection stand-in for `random_time`:
 * picks `start + (u64 % ((end - start).max(0) + 1))` with unsigned arithmetic.
 *
 * Upstream subtracts in wrapping `i64` arithmetic (`(end - start).max(0) as u64 + 1`),
 * so a span of `Long.MAX_VALUE` (2^63 slots, e.g. `end = start + Long.MAX_VALUE`)
 * draws from the low 63 bits; a plain `end < start` is clamped to one slot ([start]).
 *
 * Upstream samples 8 random bytes and fails with "无法生成随机签到时间" if the OS
 * RNG errors; the JVM [CheckinRandomSource] cannot report that failure, so this
 * port always succeeds.
 */
fun randomCheckinTime(start: Long, end: Long, env: CheckinPlanEnv): Long {
    // Wrapping subtraction like a release Rust build; negative spans clamp to 0.
    val span = (end - start).coerceAtLeast(0L)
    val raw = env.random.nextRandomLong()
    // slots = span + 1 as u64: for span == Long.MAX_VALUE this wraps to 2^63
    // (Long.MIN_VALUE read as unsigned), whose remainder is the low 63 bits.
    val offset = java.lang.Long.remainderUnsigned(raw, span + 1L)
    return start + offset
}

/**
 * Pure port of `account_plan::prepare`:
 * - resets the plan when the stored date is not today (Beijing date of [nowMs]);
 * - computes today's provider windows from the schedule's effective times;
 * - keeps rolling (`dailyCheckin.kind == "rolling"`) accounts pinned to their
 *   `until` boundary, never scheduling them before it and keeping prior
 *   attempts/completions only when they happened at or after `until`;
 * - marks accounts completed when their daily check-in already counts today
 *   (or when a previous firing of the provider is recorded) and pins them to the
 *   window start;
 * - keeps an existing not-yet-attempted entry (and its `at`) when its window is
 *   unchanged and still valid, otherwise re-randomizes inside the window;
 * - retains only entries that are still targeted, already attempted, or belong
 *   to a provider that is temporarily unserved (so a hot-reload does not lose
 *   state);
 * - campaign entries never record `completedAt`.
 *
 * [targets] is a list of `(targetId, accountJson)` pairs; `accountJson["id"]`
 * must be a JSON string (upstream accepts an empty string as an id and skips
 * missing / non-string ids).
 */
fun prepareAccountPlan(
    schedule: CheckinSchedule,
    targets: List<Pair<String, JsonObject>>,
    nowMs: Long,
    env: CheckinPlanEnv,
): AccountPlan {
    val date = checkinBeijingDateKey(nowMs)
    val previous = if (schedule.accountPlan.date == date) schedule.accountPlan else AccountPlan(date = date)
    val windows = LinkedHashMap<String, Pair<Long, Long>>()
    for (provider in schedule.providers) {
        checkinProviderWindowMs(schedule, provider, nowMs, env)?.let { windows[provider] = it }
    }
    // Providers whose freshly computed window differs from the stored one. Upstream
    // only flags a change when a stored window exists and differs (`is_some_and`),
    // so a plan without stored windows keeps its existing slots.
    val changed = HashSet<String>()
    for ((provider, window) in windows) {
        val existing = previous.windows[provider] ?: continue
        if (existing != listOf(window.first, window.second)) changed.add(provider)
    }

    val entryKeys = HashSet<String>()
    val accounts = LinkedHashMap(previous.accounts)

    for ((targetKey, account) in targets) {
        val accountId = account.jsonStr("id") ?: continue
        val window = windows[targetKey] ?: continue
        val (start, end) = window
        val entryKey = checkinPlanEntryKey(targetKey, accountId)
        entryKeys.add(entryKey)
        val campaign = isCampaignCheckinTarget(targetKey)

        if (!campaign) {
            val until = checkinRollingUntil(account["dailyCheckin"])
            if (until != null) {
                val existing = previous.accounts[entryKey]?.takeIf { it.provider == targetKey }
                val attemptedAt = existing?.attemptedAt?.takeIf { it >= until }
                val completedAt = existing?.completedAt?.takeIf { it >= until }
                val at: Long = if (until <= end) {
                    val windowStart = maxOf(until, start)
                    if (attemptedAt != null) {
                        existing?.at ?: windowStart
                    } else if (existing != null && targetKey !in changed && existing.at in windowStart..end) {
                        existing.at
                    } else {
                        val lower = maxOf(windowStart, minOf(nowMs, end))
                        randomCheckinTime(lower, end, env)
                    }
                } else {
                    until
                }
                accounts[entryKey] = PlannedAccount(
                    provider = targetKey,
                    at = at,
                    attemptedAt = attemptedAt,
                    completedAt = completedAt,
                )
                continue
            }
        }

        val completed = if (campaign) {
            schedule.accountPlan.date != date && checkinMainFired(schedule, targetKey, date)
        } else {
            (schedule.accountPlan.date != date && checkinMainFired(schedule, targetKey, date)) ||
                checkedInToday(account, nowMs)
        }

        val existing = accounts[entryKey]
        if (existing != null && existing.provider == targetKey) {
            var updated = existing
            if (completed && updated.attemptedAt == null) updated = updated.copy(attemptedAt = nowMs)
            if (!campaign && completed && updated.completedAt == null) updated = updated.copy(completedAt = nowMs)
            accounts[entryKey] = updated
            if (updated.attemptedAt != null || (targetKey !in changed && updated.at in start..end)) {
                continue
            }
        }

        // Fresh entry (or a stale / out-of-window one that must be replanned).
        val lower = maxOf(start, minOf(nowMs, end))
        val at = if (completed) start else randomCheckinTime(lower, end, env)
        accounts[entryKey] = PlannedAccount(
            provider = targetKey,
            at = at,
            attemptedAt = if (completed) nowMs else null,
            completedAt = if (!campaign && completed) nowMs else null,
        )
    }

    val retained = accounts.filter { (key, account) ->
        val real = checkinTargetProviderId(account.provider)
        (key in entryKeys && account.provider in windows) ||
            account.attemptedAt != null ||
            (account.provider in windows && !env.servesProvider(real))
    }
    return previous.copy(
        accounts = retained,
        windows = windows.mapValues { listOf(it.value.first, it.value.second) },
    )
}

/**
 * Result of `take_due`: the schedule with the entry marked attempted (when taken)
 * and the provider the run should target (`null` when the entry is not due).
 */
data class CheckinTakeDueOutcome(val schedule: CheckinSchedule, val provider: String?)

/**
 * Pure port of `account_plan::take_due`. Returns a copy of [schedule] whose taken
 * entry has `attemptedAt = nowMs`, plus the entry's provider id, or an unchanged
 * copy and `null` when the entry must not be taken:
 * schedule disabled / master switch off, plan or clock not on [date] (Beijing),
 * entry missing, already attempted, `at > nowMs`, provider not in
 * `schedule.providers`, provider unserved or currently active, or the entry's
 * stored window no longer equals the freshly computed provider window.
 *
 * Upstream reads the real clock; this port takes [nowMs] for date checks and the
 * attempt timestamp.
 */
fun takeCheckinDue(
    schedule: CheckinSchedule,
    entryKey: String,
    date: String,
    nowMs: Long,
    env: CheckinPlanEnv,
): CheckinTakeDueOutcome {
    fun unchanged(): CheckinTakeDueOutcome = CheckinTakeDueOutcome(schedule, null)
    if (!schedule.enabled || !env.masterEnabled) return unchanged()
    if (schedule.accountPlan.date != date) return unchanged()
    if (checkinBeijingDateKey(nowMs) != date) return unchanged()
    val account = schedule.accountPlan.accounts[entryKey] ?: return unchanged()
    val provider = account.provider
    val real = checkinTargetProviderId(provider)
    if (account.attemptedAt != null) return unchanged()
    if (account.at > nowMs) return unchanged()
    if (provider !in schedule.providers) return unchanged()
    if (!env.servesProvider(real)) return unchanged()
    if (env.activeForProvider(real)) return unchanged()
    val storedWindow = schedule.accountPlan.windows[provider]
    val currentWindow = checkinProviderWindowMs(schedule, provider, nowMs, env)
        ?.let { listOf(it.first, it.second) }
    if (storedWindow != currentWindow) return unchanged()
    val updatedAccount = account.copy(attemptedAt = nowMs)
    val updatedAccounts = LinkedHashMap(schedule.accountPlan.accounts).apply { put(entryKey, updatedAccount) }
    val updatedSchedule = schedule.copy(accountPlan = schedule.accountPlan.copy(accounts = updatedAccounts))
    return CheckinTakeDueOutcome(updatedSchedule, provider)
}

/**
 * Pure port of `account_plan::mark_attempted`: when the plan is for [date] and
 * the Beijing clock day of [nowMs] equals [date], sets `attemptedAt = nowMs` on
 * each existing entry in [entryKeys]. Missing keys are ignored.
 */
fun markCheckinAttempted(
    schedule: CheckinSchedule,
    entryKeys: Collection<String>,
    date: String,
    nowMs: Long,
): CheckinSchedule {
    if (schedule.accountPlan.date != date) return schedule
    if (checkinBeijingDateKey(nowMs) != date) return schedule
    val accounts = LinkedHashMap(schedule.accountPlan.accounts)
    var touched = false
    for (key in entryKeys) {
        val account = accounts[key] ?: continue
        accounts[key] = account.copy(attemptedAt = nowMs)
        touched = true
    }
    return if (touched) schedule.copy(accountPlan = schedule.accountPlan.copy(accounts = accounts)) else schedule
}

/**
 * Pure port of `account_plan::mark_result`: when the plan is for [date] and the
 * Beijing clock day of [nowMs] equals [date], every result row that maps to an
 * existing entry (by `entryKey`, else by `id`) is marked attempted; rows where
 * [checkinDayCompleted] is true also get `completedAt = nowMs`.
 *
 * A missing / non-array `results`, an empty array, or a date mismatch leaves the
 * schedule unchanged. Upstream's storage patch and follow-up callbacks stay in
 * the caller.
 */
fun markCheckinResult(
    schedule: CheckinSchedule,
    result: JsonElement?,
    date: String,
    nowMs: Long,
): CheckinSchedule {
    val rows = ((result as? JsonObject)?.get("results") as? JsonArray) ?: return schedule
    if (rows.isEmpty()) return schedule
    if (schedule.accountPlan.date != date) return schedule
    if (checkinBeijingDateKey(nowMs) != date) return schedule
    val accounts = LinkedHashMap(schedule.accountPlan.accounts)
    var touched = false
    for (row in rows) {
        val rowObj = row as? JsonObject ?: continue
        val key = rowObj.jsonStr("entryKey") ?: rowObj.jsonStr("id") ?: continue
        val account = accounts[key] ?: continue
        var updated = account.copy(attemptedAt = nowMs)
        if (checkinDayCompleted(rowObj)) updated = updated.copy(completedAt = nowMs)
        accounts[key] = updated
        touched = true
    }
    return if (touched) schedule.copy(accountPlan = schedule.accountPlan.copy(accounts = accounts)) else schedule
}

/**
 * Entry keys completed today (`completed_entry_keys`): empty when the plan is
 * not for [today], otherwise every entry with `completedAt != null`.
 */
fun completedCheckinEntryKeys(schedule: CheckinSchedule, today: String): Set<String> =
    if (schedule.accountPlan.date != today) {
        emptySet()
    } else {
        schedule.accountPlan.accounts.filterValues { it.completedAt != null }.keys
    }

/**
 * Pure port of `account_plan::finish_providers`: when the plan is for [date],
 * records [date] in `lastFiredProviders` for every provider in [providers] that
 * has no pending accounts, and sets `lastFiredDate = date`.
 */
fun finishCheckinProviders(
    schedule: CheckinSchedule,
    providers: Collection<String>,
    date: String,
): CheckinSchedule {
    if (schedule.accountPlan.date != date) return schedule
    val lastFired = LinkedHashMap(schedule.lastFiredProviders)
    for (provider in providers) {
        if (!schedule.accountPlan.pendingFor(provider)) lastFired[provider] = date
    }
    return schedule.copy(lastFiredProviders = lastFired, lastFiredDate = date)
}

/**
 * Per-provider plan summary (`account_plan::row_state`), used by the schedules
 * list API:
 * `{accountCount, attemptedCount, pendingCount, overdue, nextAccountAt}`.
 */
fun checkinRowState(schedule: CheckinSchedule, provider: String, nowMs: Long): JsonObject {
    val accounts = schedule.accountPlan.accounts.values.filter { it.provider == provider }
    val pending = accounts.filter { it.attemptedAt == null }
    val nextAt: JsonElement = pending.minOfOrNull { it.at }?.let { JsonPrimitive(it) } ?: JsonNull
    return buildJsonObject {
        put("accountCount", accounts.size)
        put("attemptedCount", accounts.size - pending.size)
        put("pendingCount", pending.size)
        put("overdue", pending.any { it.at <= nowMs })
        put("nextAccountAt", nextAt)
    }
}

// ---------------------------------------------------------------------------
// checkin_state.rs helpers + billing::checkin completion detectors
// ---------------------------------------------------------------------------

/**
 * Rolling check-in boundary from an account's `dailyCheckin` config
 * (`checkin_state::rolling_until`): positive `until` millis when
 * `kind == "rolling"`; otherwise `null`.
 */
fun checkinRollingUntil(value: JsonElement?): Long? {
    val obj = value as? JsonObject ?: return null
    if (obj.jsonStr("kind") != "rolling") return null
    val until = obj.jsonLong("until") ?: return null
    if (until <= 0L) return null
    return until
}

/**
 * Whether a `claim` object means today's check-in is already done
 * (upstream `billing::checkin::checkin_completed_today`):
 * - non-blank `claim.error` → false;
 * - structured `claim.outcome` decides alone: only `"claimed"` / `"done"` count;
 * - `claim.success == true` or `claim.alreadyCompleted == true` → true;
 * - otherwise the `claim.msg` heuristic: contains 已签到 / 已领取 and none of
 *   可能 / 未能 / 未见 / 失败.
 */
fun checkinSchedCompletedToday(claim: JsonElement?): Boolean {
    val obj = claim as? JsonObject ?: return false
    val error = obj.jsonStr("error")
    if (!error.isNullOrBlank()) return false
    val outcome = obj.jsonStr("outcome")
    if (outcome != null) return outcome == "claimed" || outcome == "done"
    if (obj.jsonBool("success") == true || obj.jsonBool("alreadyCompleted") == true) return true
    val msg = obj.jsonStr("msg") ?: return false
    if (CHECKIN_CLAIM_FAILURE_HINTS.any { msg.contains(it) }) return false
    return msg.contains("已签到") || msg.contains("已领取")
}

private val CHECKIN_CLAIM_FAILURE_HINTS: List<String> = listOf("可能", "未能", "未见", "失败")

/**
 * Whether a result row means the account's check-in for today is done
 * (upstream `billing::checkin::day_completed`):
 * - row-level non-blank `error` → false (row failed);
 * - `claim` completed today (see [checkinSchedCompletedToday]);
 * - `activity.report.succeeded == true` or `activity.webConversation.succeeded == true`.
 */
fun checkinDayCompleted(row: JsonElement?): Boolean {
    val obj = row as? JsonObject ?: return false
    val error = obj.jsonStr("error")
    if (!error.isNullOrBlank()) return false
    if (checkinSchedCompletedToday(obj["claim"])) return true
    val activity = obj["activity"] as? JsonObject ?: return false
    if ((activity["report"] as? JsonObject)?.jsonBool("succeeded") == true) return true
    return (activity["webConversation"] as? JsonObject)?.jsonBool("succeeded") == true
}

// ---------------------------------------------------------------------------
// checkin_schedules.rs — pure schedule model + normalization
// ---------------------------------------------------------------------------

const val CHECKIN_SCHEDULES_DEFAULT_SCHEDULE_ID: String = "default"
const val CHECKIN_MAX_RETRY_GAP_MINUTES: Long = 120L
const val CHECKIN_MAX_RETRY_LIMIT: Long = 20L

/**
 * Pure in-memory mirror of the upstream `Schedule` struct. JSON persistence of
 * the list itself (schedules config, upsert, patch_entry, legacy migration)
 * belongs to the storage layer.
 */
data class CheckinSchedule(
    val id: String = CHECKIN_SCHEDULES_DEFAULT_SCHEDULE_ID,
    val label: String = "",
    val enabled: Boolean = false,
    val time: String = CHECKIN_SCHEDULES_DEFAULT_TIME,
    val timeEnd: String = checkinDefaultTimeEnd(CHECKIN_SCHEDULES_DEFAULT_TIME),
    val providers: List<String> = emptyList(),
    val providerTimes: Map<String, String> = emptyMap(),
    val retryTime: String = CHECKIN_SCHEDULES_DEFAULT_RETRY_TIME,
    val retryGapMinutes: Long = 10L,
    val retryLimit: Long = 3L,
    val lastFiredDate: String? = null,
    val lastFiredProviders: Map<String, String> = emptyMap(),
    val lastRetriedProviders: Map<String, String> = emptyMap(),
    val accountPlan: AccountPlan = AccountPlan(),
    val lastResult: JsonObject? = null,
)

/**
 * Pure port of `auto_checkin::normalize_schedule_targets_with`:
 * - configured targets present in [known] are picked in [known] order;
 * - additional strings from the submitted list are appended when
 *   [isPreservedUnloadedTarget] says they must be preserved;
 * - an empty result falls back to [defaultDaily];
 * - when `qoder-intl` is a known target and `qoder` was picked without it,
 *   `qoder-intl` is inserted right after `qoder`.
 */
fun normalizeCheckinScheduleTargets(
    value: JsonElement?,
    known: List<String>,
    defaultDaily: List<String> = emptyList(),
    isPreservedUnloadedTarget: (String) -> Boolean = { false },
): List<String> {
    var picked: MutableList<String> = ArrayList()
    val list = value as? JsonArray
    if (list != null) {
        val requested = list.mapNotNull { item ->
            (item as? JsonPrimitive)?.takeIf { it.isString }?.content
        }
        picked = known.filter { id -> requested.contains(id) }.toMutableList()
        for (item in requested) {
            if (!picked.contains(item) && isPreservedUnloadedTarget(item)) picked.add(item)
        }
    }
    if (picked.isEmpty()) picked = defaultDaily.toMutableList()
    if (known.contains("qoder-intl")) {
        val pos = picked.indexOf("qoder")
        if (pos >= 0 && !picked.contains("qoder-intl")) picked.add(pos + 1, "qoder-intl")
    }
    return picked
}

private fun checkinRetryNumber(raw: JsonObject, key: String, default: Long, max: Long): Long =
    (raw.jsonLong(key) ?: default).coerceIn(0L, max)

private fun checkinDateMap(value: JsonElement?): Map<String, String> {
    val obj = value as? JsonObject ?: return emptyMap()
    val result = LinkedHashMap<String, String>()
    for ((key, raw) in obj) {
        val text = (raw as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
        if (text.isNotEmpty()) result[key] = text
    }
    return result
}

/**
 * Pure port of `checkin_schedules::normalize_schedule_with` — read-side
 * normalization of one stored schedule entry:
 * - `id` (non-empty string else `default`), `label` (string else `""`),
 *   `enabled` (strict `true`);
 * - `time`: valid time else `00:01`; `timeEnd`: valid and not earlier than
 *   `time`, else `time + 9min` capped at 23:59;
 * - `providers`: see [normalizeCheckinScheduleTargets];
 * - `providerTimes`: whitelist = [known] + normalized providers;
 * - `retryTime`: see [normalizeCheckinRetryTime];
 * - `retryGapMinutes` ∈ [0,120] default 10, `retryLimit` ∈ [0,20] default 3;
 * - date maps keep only non-empty string values;
 * - `accountPlan`: tolerant parse; `lastResult`: kept only when an object.
 *
 * [isPreservedUnloadedTarget] replaces upstream's plugin-manifest lookup for
 * "valid plugin provider that is momentarily not loaded".
 */
fun normalizeCheckinSchedule(
    raw: JsonElement?,
    known: List<String>,
    defaultDaily: List<String> = emptyList(),
    isPreservedUnloadedTarget: (String) -> Boolean = { false },
): CheckinSchedule {
    val obj = raw as? JsonObject ?: JsonObject(emptyMap())
    val id = obj.jsonStr("id")?.takeIf { it.isNotEmpty() } ?: CHECKIN_SCHEDULES_DEFAULT_SCHEDULE_ID
    val label = obj.jsonStr("label") ?: ""
    val enabled = obj.jsonBool("enabled") == true
    val time = obj["time"]?.takeIf { it !is JsonNull }?.let { checkinNormalizeTime(it) }
        ?: CHECKIN_SCHEDULES_DEFAULT_TIME
    val timeEnd = obj["timeEnd"]?.let { checkinNormalizeTime(it) }
        ?.takeIf { checkinValidRange(time, it) }
        ?: checkinDefaultTimeEnd(time)
    val providers = normalizeCheckinScheduleTargets(obj["providers"], known, defaultDaily, isPreservedUnloadedTarget)
    val whitelist = LinkedHashSet<String>(known).apply { addAll(providers) }
    return CheckinSchedule(
        id = id,
        label = label,
        enabled = enabled,
        time = time,
        timeEnd = timeEnd,
        providers = providers,
        providerTimes = normalizeCheckinProviderTimeOverrides(obj["providerTimes"], whitelist),
        retryTime = normalizeCheckinRetryTime(obj["retryTime"]),
        retryGapMinutes = checkinRetryNumber(obj, "retryGapMinutes", 10L, CHECKIN_MAX_RETRY_GAP_MINUTES),
        retryLimit = checkinRetryNumber(obj, "retryLimit", 3L, CHECKIN_MAX_RETRY_LIMIT),
        lastFiredDate = obj.jsonStr("lastFiredDate"),
        lastFiredProviders = checkinDateMap(obj["lastFiredProviders"]),
        lastRetriedProviders = checkinDateMap(obj["lastRetriedProviders"]),
        accountPlan = accountPlanFromJson(obj["accountPlan"]),
        lastResult = obj["lastResult"] as? JsonObject,
    )
}

// ---------------------------------------------------------------------------
// small JSON readers (strict, mirroring serde_json's as_str / as_i64 / as_bool)
// ---------------------------------------------------------------------------

private fun JsonObject.jsonStr(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.jsonLong(key: String): Long? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

private fun JsonObject.jsonBool(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

private fun JsonPrimitive.asCheckinI64(): Long? = if (isString) null else longOrNull
