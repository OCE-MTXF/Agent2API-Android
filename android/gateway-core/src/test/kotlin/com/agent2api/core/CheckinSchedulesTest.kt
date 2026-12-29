package com.agent2api.core

import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [CheckinSchedules] — pure port of upstream check-in schedule planning.
 * Upstream test ports (target.rs, account_plan.rs rolling) are marked
 * "PORT:" and deterministic-clock/random boundary cases are added on top.
 */
class CheckinSchedulesTest {

    // -----------------------------------------------------------------------
    // helpers
    // -----------------------------------------------------------------------

    private fun beijingMs(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        second: Int = 0,
        milli: Int = 0,
    ): Long = LocalDateTime.of(year, month, day, hour, minute, second, milli * 1_000_000)
        .atOffset(ZoneOffset.ofHours(8))
        .toInstant()
        .toEpochMilli()

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

    private fun fixedRandom(value: Long): CheckinRandomSource = CheckinRandomSource { value }

    private fun seqRandom(vararg values: Long): CheckinRandomSource {
        var index = 0
        return CheckinRandomSource { values[index++ % values.size] }
    }

    private fun planEnv(
        random: CheckinRandomSource = fixedRandom(0L),
        servesProvider: (String) -> Boolean = { true },
        activeForProvider: (String) -> Boolean = { false },
        pluginCheckinTime: (String) -> String? = { null },
        pluginHasTasksV1: (String) -> Boolean = { false },
        masterEnabled: Boolean = true,
    ): CheckinPlanEnv = CheckinPlanEnv(
        servesProvider = servesProvider,
        activeForProvider = activeForProvider,
        pluginCheckinTime = pluginCheckinTime,
        pluginHasTasksV1 = pluginHasTasksV1,
        masterEnabled = masterEnabled,
        random = random,
    )

    private val date = "2026-12-18"

    /** 2026-12-18 00:05:00 Beijing. */
    private fun inWindowNow(): Long = beijingMs(2026, 12, 18, 0, 5, 0)

    private fun windowStart(): Long = beijingMs(2026, 12, 18, 0, 1, 0)

    private fun windowEnd(): Long = beijingMs(2026, 12, 18, 0, 10, 0)

    private fun baseSchedule(): CheckinSchedule = CheckinSchedule(
        enabled = true,
        time = "00:01",
        timeEnd = "00:10",
        providers = listOf("qoder"),
        // qoder has a built-in declared start of 10:01 (times.rs provider_times);
        // pin it back to the schedule time so the [00:01, 00:10] window assumptions hold.
        providerTimes = mapOf("qoder" to "00:01"),
    )

    /** A scheduled qoder entry "a1" freshly prepared at [now] (default random → at == now when now is inside the window). */
    private fun preparedSingle(now: Long = inWindowNow(), random: Long = 0L): CheckinSchedule {
        val env = planEnv(random = fixedRandom(random))
        val base = baseSchedule()
        val plan = prepareAccountPlan(base, listOf("qoder" to obj("""{"id":"a1"}""")), now, env)
        return base.copy(accountPlan = plan)
    }

    private fun preparedThree(now: Long = inWindowNow()): CheckinSchedule {
        val env = planEnv(random = fixedRandom(0L))
        val base = baseSchedule()
        val targets = listOf("a1", "a2", "a3").map { id -> "qoder" to obj("""{"id":"$id"}""") }
        val plan = prepareAccountPlan(base, targets, now, env)
        return base.copy(accountPlan = plan)
    }

    // -----------------------------------------------------------------------
    // target.rs
    // -----------------------------------------------------------------------

    @Test // PORT: target::tests::parses_daily_and_campaign_targets
    fun target_parses_daily_and_campaign_targets() {
        val daily = parseCheckinTarget("qoder")
        assertEquals(CheckinTargetKind.DAILY, daily.kind)
        assertEquals("qoder", daily.provider)

        val campaign = parseCheckinTarget("campaign:qoder")
        assertEquals(CheckinTargetKind.CAMPAIGN, campaign.kind)
        assertEquals("qoder", campaign.provider)

        assertEquals("qoder", checkinTargetProviderId("qoder"))
        assertEquals("qoder", checkinTargetProviderId("campaign:qoder"))
        assertEquals(CheckinTargetKind.DAILY, checkinTargetKind("qoder-intl"))
        assertEquals(CheckinTargetKind.CAMPAIGN, checkinTargetKind("campaign:qoder-intl"))
        assertFalse(isCampaignCheckinTarget("qoder"))
        assertTrue(isCampaignCheckinTarget("campaign:qoder"))
    }

    @Test // PORT: target::tests::separates_plan_keys_for_same_account
    fun target_separates_plan_keys_for_same_account() {
        assertEquals("acc-1", checkinPlanEntryKey("qoder", "acc-1"))
        assertEquals("campaign:acc-1", checkinPlanEntryKey("campaign:qoder", "acc-1"))
        assertEquals(CheckinTargetKind.DAILY, parseCheckinPlanEntryKey("acc-1").kind)
        assertEquals(CheckinTargetKind.CAMPAIGN, parseCheckinPlanEntryKey("campaign:acc-1").kind)
        assertEquals("acc-1", parseCheckinPlanEntryKey("acc-1").provider)
        assertEquals("acc-1", parseCheckinPlanEntryKey("campaign:acc-1").provider)
    }

    @Test
    fun target_campaign_key_and_edge_cases() {
        assertEquals("campaign:qoder", campaignCheckinKey("qoder"))
        // "campaign:" with an empty provider still parses as a campaign target.
        val empty = parseCheckinTarget("campaign:")
        assertEquals(CheckinTargetKind.CAMPAIGN, empty.kind)
        assertEquals("", empty.provider)
        // Only a leading prefix counts; inner "campaign:" text stays part of a daily id.
        assertEquals(CheckinTargetKind.DAILY, checkinTargetKind("x:campaign:qoder"))
        assertEquals("x:campaign:qoder", checkinTargetProviderId("x:campaign:qoder"))
        // campaign entry key with a campaign account id is not double-prefixed twice.
        assertEquals("campaign:acc-1", checkinPlanEntryKey("campaign:kimi", "acc-1"))
    }

    // -----------------------------------------------------------------------
    // time helpers
    // -----------------------------------------------------------------------

    @Test
    fun beijing_date_key_uses_fixed_utc_plus_8() {
        assertEquals("2026-12-18", checkinBeijingDateKey(beijingMs(2026, 12, 18, 0, 0, 0)))
        // 2026-12-17T16:00:00Z is already 2026-12-18 00:00 in Beijing.
        assertEquals("2026-12-18", checkinBeijingDateKey(java.time.Instant.parse("2026-12-17T16:00:00Z").toEpochMilli()))
        // One millisecond before Beijing midnight is still the previous day.
        assertEquals("2026-12-17", checkinBeijingDateKey(java.time.Instant.parse("2026-12-17T15:59:59.999Z").toEpochMilli()))
        assertTrue(checkinIsBeijingDate(beijingMs(2026, 12, 18, 23, 59, 59), "2026-12-18"))
        assertFalse(checkinIsBeijingDate(beijingMs(2026, 12, 19, 0, 0, 0), "2026-12-18"))
    }

    @Test
    fun normalize_time_accepts_compact_forms_and_rejects_invalid() {
        assertEquals("00:01", checkinNormalizeTime(JsonPrimitive("0:01")))
        assertEquals("00:01", checkinNormalizeTime(JsonPrimitive("00:01")))
        assertEquals("09:05", checkinNormalizeTime(JsonPrimitive("9:5")))
        assertEquals("23:59", checkinNormalizeTime(JsonPrimitive("23:59")))
        assertEquals("00:00", checkinNormalizeTime(JsonPrimitive("0:0")))
        // Leading/trailing whitespace is trimmed (JS String(value).trim()).
        assertEquals("08:05", checkinNormalizeTime(JsonPrimitive(" 08:05 ")))
        assertEquals("08:05", checkinNormalizeTime(JsonPrimitive("\t8:5\n")))

        assertNull(checkinNormalizeTime(null))
        assertNull(checkinNormalizeTime(JsonNull))
        assertNull(checkinNormalizeTime(JsonPrimitive("")))
        assertNull(checkinNormalizeTime(JsonPrimitive("   ")))
        assertNull(checkinNormalizeTime(JsonPrimitive("1")))
        assertNull(checkinNormalizeTime(JsonPrimitive("abc")))
        assertNull(checkinNormalizeTime(JsonPrimitive("12:")))
        assertNull(checkinNormalizeTime(JsonPrimitive(":12")))
        assertNull(checkinNormalizeTime(JsonPrimitive("24:00")))
        assertNull(checkinNormalizeTime(JsonPrimitive("23:60")))
        assertNull(checkinNormalizeTime(JsonPrimitive("123:00")))
        assertNull(checkinNormalizeTime(JsonPrimitive("12:345")))
        assertNull(checkinNormalizeTime(JsonPrimitive("12:3:45")))
        assertNull(checkinNormalizeTime(JsonPrimitive("+1:00")))
        assertNull(checkinNormalizeTime(JsonPrimitive("-1:00")))
        assertNull(checkinNormalizeTime(JsonPrimitive("１２:００"))) // full-width digits
        // Non-strings go through JS String(value): numbers/booleans/objects never match HH:MM.
        assertNull(checkinNormalizeTime(JsonPrimitive(12)))
        assertNull(checkinNormalizeTime(JsonPrimitive(true)))
        assertNull(checkinNormalizeTime(JsonObject(emptyMap())))
        assertNull(checkinNormalizeTime(JsonArray(listOf(JsonPrimitive("01"), JsonPrimitive("02")))))
    }

    @Test
    fun minutes_formatting_helpers() {
        assertEquals(1L, checkinTimeOfDayMinutes("00:01"))
        assertEquals(0L, checkinTimeOfDayMinutes("0:0"))
        assertEquals(1439L, checkinTimeOfDayMinutes("23:59"))
        assertNull(checkinTimeOfDayMinutes("24:00"))
        assertNull(checkinTimeOfDayMinutes("bad"))

        assertEquals("00:00", checkinFormatMinutes(0))
        assertEquals("01:29", checkinFormatMinutes(89))
        assertEquals("00:00", checkinFormatMinutes(1440))
        assertEquals("00:01", checkinFormatMinutes(1441))
        assertEquals("23:59", checkinFormatMinutes(-1))
        assertEquals("23:59", checkinFormatMinutes(-1441))
        assertEquals("00:59", checkinFormatMinutes(59))

        assertEquals("00:10", checkinEndWithSpread("00:01", 9))
        assertEquals("00:01", checkinEndWithSpread("00:01", -5))
        assertEquals("23:59", checkinEndWithSpread("23:50", 30))
        assertEquals("23:59", checkinEndWithSpread("23:59", 9))
        assertEquals("00:10", checkinEndWithSpread("bad", 9)) // invalid start falls back to minute 1
        assertEquals("00:10", checkinDefaultTimeEnd("00:01"))
        assertEquals("23:59", checkinDefaultTimeEnd("23:59"))
        assertEquals("00:09", checkinDefaultTimeEnd("00:00"))

        assertTrue(checkinValidRange("00:01", "00:10"))
        assertTrue(checkinValidRange("00:01", "00:01"))
        assertFalse(checkinValidRange("00:10", "00:01"))
        assertFalse(checkinValidRange("bad", "00:10"))
        assertFalse(checkinValidRange("00:01", "24:00"))
    }

    @Test
    fun today_at_uses_beijing_calendar_day_of_now() {
        val now = beijingMs(2026, 12, 18, 0, 0, 30)
        assertEquals(beijingMs(2026, 12, 18, 0, 1, 0), checkinTodayAtMs("00:01", now))
        assertEquals(beijingMs(2026, 12, 18, 23, 59, 0), checkinTodayAtMs("23:59", now))
        assertEquals(beijingMs(2026, 12, 18, 0, 1, 0), checkinTodayAtMs("0:1", now))
        assertNull(checkinTodayAtMs("bad", now))
        assertNull(checkinTodayAtMs("24:00", now))
        // Just after Beijing midnight the "today" of a time-of-day is the new day,
        // not the still-previous UTC day.
        val utcNow = java.time.Instant.parse("2026-12-17T16:00:30Z").toEpochMilli()
        assertEquals(beijingMs(2026, 12, 18, 0, 1, 0), checkinTodayAtMs("00:01", utcNow))
        // Later in the day it's the same date.
        assertEquals(beijingMs(2026, 12, 18, 10, 1, 0), checkinTodayAtMs("10:01", beijingMs(2026, 12, 18, 18, 0, 0)))
    }

    // -----------------------------------------------------------------------
    // times.rs
    // -----------------------------------------------------------------------

    @Test
    fun normalized_retry_time_rules() {
        assertEquals("00:10", normalizeCheckinRetryTime(null))
        assertEquals("00:10", normalizeCheckinRetryTime(JsonNull))
        assertEquals("", normalizeCheckinRetryTime(JsonPrimitive("")))
        assertEquals("", normalizeCheckinRetryTime(JsonPrimitive("   ")))
        assertEquals("01:05", normalizeCheckinRetryTime(JsonPrimitive("1:5")))
        assertEquals("00:10", normalizeCheckinRetryTime(JsonPrimitive("25:00")))
        assertEquals("00:10", normalizeCheckinRetryTime(JsonPrimitive("bad")))
        // Non-string values: only a blank *string* turns retry off; normalize_time on others fails → default.
        assertEquals("00:10", normalizeCheckinRetryTime(JsonPrimitive(5)))
        assertEquals("00:10", normalizeCheckinRetryTime(JsonPrimitive(true)))
    }

    @Test
    fun normalized_provider_time_overrides_rules() {
        val known = listOf("qoder", "kimi", "qoder-intl", "glm", "deepseek")
        val value = obj(
            """{"qoder":"8:30","kimi":"  ","qoder-intl":null,"unknown":"09:00","glm":5,"deepseek":"bad"}""",
        )
        val result = normalizeCheckinProviderTimeOverrides(value, known)
        assertEquals("08:30", result["qoder"])
        assertEquals("", result["kimi"]) // blank string clears the override
        assertEquals("", result["qoder-intl"]) // non-string (null) also clears/keeps ""
        assertEquals("", result["glm"]) // non-string number clears/keeps ""
        assertNull(result["unknown"]) // not whitelisted → dropped
        assertNull(result["deepseek"]) // invalid time → dropped
        assertEquals(4, result.size)

        // Non-object inputs → empty.
        assertEquals(emptyMap<String, String>(), normalizeCheckinProviderTimeOverrides(JsonPrimitive("x"), known))
        assertEquals(emptyMap<String, String>(), normalizeCheckinProviderTimeOverrides(null, known))
        assertEquals(emptyMap<String, String>(), normalizeCheckinProviderTimeOverrides(JsonArray(emptyList()), known))
    }

    @Test
    fun effective_time_and_end_precedence() {
        val base = CheckinSchedule(time = "00:01", timeEnd = "00:10", providers = listOf("qoder", "kimi", "campaign:qoder", "glm"))
        assertEquals("00:01", base.time)
        assertEquals("00:10", base.timeEnd)
        assertEquals(9L, checkinSpreadMinutes(base))
        assertEquals(0L, checkinSpreadMinutes(base.copy(time = "00:50", timeEnd = "00:10")))

        // Built-in declared time for qoder / qoder-intl.
        assertEquals("10:01", checkinProviderTime("qoder"))
        assertEquals("10:01", checkinProviderTime("qoder-intl"))
        assertNull(checkinProviderTime("kimi"))
        assertNull(checkinProviderTime("campaign:qoder"))

        val env = planEnv()
        assertEquals("10:01", checkinEffectiveTime(base, "qoder", env))
        assertEquals("00:01", checkinEffectiveTime(base, "kimi", env))
        // campaign targets never inherit the provider's declared time.
        assertEquals("00:01", checkinEffectiveTime(base, "campaign:qoder", env))

        // Per-schedule override (non-empty) wins.
        val overridden = base.copy(providerTimes = mapOf("qoder" to "07:30", "kimi" to "07:45"))
        assertEquals("07:30", checkinEffectiveTime(overridden, "qoder", env))
        assertEquals("07:45", checkinEffectiveTime(overridden, "kimi", env))
        // Empty override clears and falls back to declared / schedule time.
        val cleared = base.copy(providerTimes = mapOf("qoder" to "", "kimi" to ""))
        assertEquals("10:01", checkinEffectiveTime(cleared, "qoder", env))
        assertEquals("00:01", checkinEffectiveTime(cleared, "kimi", env))
        // A campaign target can carry its own override.
        val campaignOverridden = base.copy(providerTimes = mapOf("campaign:qoder" to "08:00"))
        assertEquals("08:00", checkinEffectiveTime(campaignOverridden, "campaign:qoder", env))
        assertEquals("10:01", checkinEffectiveTime(campaignOverridden, "qoder", env))

        // Plugin checkin time wins over the built-in declared time; blank is ignored.
        val pluginEnv = planEnv(
            pluginCheckinTime = { provider -> when (provider) {
                "qoder" -> "06:00"
                "kimi" -> "05:00"
                "glm" -> "   "
                else -> null
            } },
        )
        assertEquals("06:00", checkinEffectiveTime(base, "qoder", pluginEnv))
        assertEquals("05:00", checkinEffectiveTime(base, "kimi", pluginEnv))
        assertEquals("00:01", checkinEffectiveTime(base, "glm", pluginEnv)) // blank plugin time ignored

        // tasks v1 plugin without checkin_time suppresses the built-in declared time
        // (but an explicit per-schedule override still wins).
        val tasksEnv = planEnv(pluginHasTasksV1 = { it == "qoder" || it == "kimi" })
        assertEquals("00:01", checkinEffectiveTime(base, "qoder", tasksEnv))
        assertNull(checkinDeclaredTime("qoder", tasksEnv))
        assertEquals("07:30", checkinEffectiveTime(overridden, "qoder", tasksEnv))

        // campaign declared_time is always null regardless of plugin data.
        assertNull(checkinDeclaredTime("campaign:qoder", planEnv(pluginCheckinTime = { "04:00" }, pluginHasTasksV1 = { true })))

        // effective end = effective start + schedule spread, capped at 23:59.
        assertEquals("10:10", checkinEffectiveEnd(base, "qoder", env))
        assertEquals("00:10", checkinEffectiveEnd(base, "kimi", env))
        assertEquals("08:00", checkinEffectiveEnd(base.copy(time = "07:51", timeEnd = "08:00"), "kimi", env))
        assertEquals("23:59", checkinEffectiveEnd(base.copy(time = "23:55", timeEnd = "23:59"), "kimi", env))
    }

    @Test
    fun provider_window_uses_effective_time_end_on_beijing_day() {
        val base = CheckinSchedule(time = "00:01", timeEnd = "00:10", providers = listOf("qoder", "kimi", "campaign:qoder"))
        val now = beijingMs(2026, 12, 18, 0, 5, 0)
        val window = checkinProviderWindowMs(base, "qoder", now, planEnv())
        assertEquals(beijingMs(2026, 12, 18, 10, 1, 0) to beijingMs(2026, 12, 18, 10, 10, 0), window)
        val kimiWindow = checkinProviderWindowMs(base, "kimi", now, planEnv())
        assertEquals(beijingMs(2026, 12, 18, 0, 1, 0) to beijingMs(2026, 12, 18, 0, 10, 0), kimiWindow)
        assertEquals(kimiWindow, checkinProviderWindowMs(base, "campaign:qoder", now, planEnv()))
        // Per-provider override changes the start (and the end follows the same spread).
        val overridden = base.copy(providerTimes = mapOf("qoder" to "07:30"))
        assertEquals(
            beijingMs(2026, 12, 18, 7, 30, 0) to beijingMs(2026, 12, 18, 7, 39, 0),
            checkinProviderWindowMs(overridden, "qoder", now, planEnv()),
        )
        // Invalid effective time → no window.
        assertNull(checkinProviderWindowMs(base.copy(time = "bad"), "kimi", now, planEnv()))
    }

    @Test
    fun main_fired_rules() {
        val failed = PlannedAccount(provider = "qoder", at = 1, attemptedAt = 2)
        val pending = PlannedAccount(provider = "qoder", at = 1, attemptedAt = null)
        // Plan dated today is authoritative: pending accounts → not fired; none pending → fired.
        val planPending = baseSchedule().copy(accountPlan = AccountPlan(date = date, accounts = mapOf("a" to pending)))
        assertFalse(checkinMainFired(planPending, "qoder", date))
        val planAllAttempted = baseSchedule().copy(accountPlan = AccountPlan(date = date, accounts = mapOf("a" to failed)))
        assertTrue(checkinMainFired(planAllAttempted, "qoder", date))
        // Campaign provider keys are matched on the entry's provider id.
        val planCampaign = baseSchedule().copy(
            accountPlan = AccountPlan(date = date, accounts = mapOf("campaign:a" to PlannedAccount(provider = "campaign:qoder", at = 1))),
        )
        assertFalse(checkinMainFired(planCampaign, "campaign:qoder", date))
        assertTrue(checkinMainFired(planCampaign, "qoder", date))

        // Plan dated a previous day: non-empty per-provider map is authoritative over lastFiredDate.
        val oldPlan = baseSchedule().copy(accountPlan = AccountPlan(date = "2026-12-17"))
        val mapFired = oldPlan.copy(lastFiredProviders = mapOf("qoder" to date), lastFiredDate = "2026-12-17")
        assertTrue(checkinMainFired(mapFired, "qoder", date))
        assertFalse(checkinMainFired(mapFired.copy(lastFiredProviders = mapOf("qoder" to "2026-12-17"), lastFiredDate = date), "qoder", date))
        assertFalse(checkinMainFired(mapFired.copy(lastFiredProviders = mapOf("kimi" to date), lastFiredDate = date), "qoder", date))
        // Empty per-provider map → legacy lastFiredDate fallback.
        assertTrue(checkinMainFired(oldPlan.copy(lastFiredDate = date), "qoder", date))
        assertFalse(checkinMainFired(oldPlan.copy(lastFiredDate = "2026-12-17"), "qoder", date))
        assertFalse(checkinMainFired(oldPlan.copy(lastFiredDate = null), "qoder", date))
    }

    @Test
    fun due_pending_and_retry_providers_follow_schedule_times() {
        val base = CheckinSchedule(
            enabled = true,
            time = "00:05",
            timeEnd = "00:10",
            providers = listOf("kimi"),
            retryTime = "00:10",
            retryGapMinutes = 10,
        )
        val env = planEnv()
        val before = beijingMs(2026, 12, 18, 0, 0, 0)
        val afterMain = beijingMs(2026, 12, 18, 0, 11, 0)
        val afterRetry = beijingMs(2026, 12, 18, 0, 21, 0)

        // Main due time 00:05; pending until fired.
        assertEquals(listOf("kimi"), checkinPendingProviders(base, date))
        assertEquals(emptyList<String>(), checkinDueProviders(base, before, date, env))
        assertEquals(emptyList<String>(), checkinOverdueProviders(base, before, date, env))
        assertEquals(listOf("kimi"), checkinDueProviders(base, afterMain, date, env))
        assertEquals(listOf("kimi"), checkinOverdueProviders(base, afterMain, date, env))
        assertEquals(emptyList<String>(), checkinPendingProviders(base.copy(lastFiredDate = date), date))

        // Retry time = max(retryTime 00:10, effectiveEnd 00:10 + gap 10) = 00:20.
        assertEquals("00:20", checkinProviderRetryTime(base, "kimi", env))
        val fired = base.copy(lastFiredDate = date)
        assertEquals(emptyList<String>(), checkinRetryDueProviders(fired, afterMain, date, env)) // 00:11 < 00:20
        assertEquals(listOf("kimi"), checkinRetryDueProviders(fired, afterRetry, date, env))
        // Not fired yet → never retry-due; already retried today → no more retries.
        assertEquals(emptyList<String>(), checkinRetryDueProviders(base, afterRetry, date, env))
        assertEquals(emptyList<String>(), checkinRetryDueProviders(fired.copy(lastRetriedProviders = mapOf("kimi" to date)), afterRetry, date, env))
        assertEquals(emptyList<String>(), checkinRetryDueProviders(fired, afterRetry, date, env.copy(servesProvider = { false })))
        // Retry off → no retry time and no retry due.
        val off = fired.copy(retryTime = "")
        assertNull(checkinProviderRetryTime(off, "kimi", env))
        assertEquals(emptyList<String>(), checkinRetryDueProviders(off, afterRetry, date, env))

        // Retry time respects a later base time, the minimum gap of 1 minute, and midnight cutoff.
        assertEquals("23:58", checkinProviderRetryTime(base.copy(time = "23:40", timeEnd = "23:50", retryTime = "23:58", retryGapMinutes = 1), "kimi", env))
        assertEquals("23:51", checkinProviderRetryTime(base.copy(time = "23:40", timeEnd = "23:50", retryGapMinutes = 0), "kimi", env))
        assertNull(checkinProviderRetryTime(base.copy(time = "23:40", timeEnd = "23:50", retryGapMinutes = 10), "kimi", env))
        // Early retry base never wraps around midnight past the main end.
        assertEquals("23:51", checkinProviderRetryTime(base.copy(time = "23:40", timeEnd = "23:50", retryTime = "00:05", retryGapMinutes = 1), "kimi", env))
        // Campaign target retries use the campaign target key in lastRetriedProviders.
        val campaignFired = fired.copy(providers = listOf("campaign:kimi"), lastFiredProviders = mapOf("campaign:kimi" to date))
        assertEquals(listOf("campaign:kimi"), checkinRetryDueProviders(campaignFired, afterRetry, date, env))
    }

    @Test
    fun next_run_selection_plan_window_retry_and_serves() {
        val base = CheckinSchedule(
            enabled = true,
            time = "00:05",
            timeEnd = "00:10",
            providers = listOf("kimi"),
            retryTime = "00:10",
            retryGapMinutes = 10,
        )
        val env = planEnv()
        val midnight = beijingMs(2026, 12, 18, 0, 0, 0)
        val mainAt = beijingMs(2026, 12, 18, 0, 5, 0)
        val retryAt = beijingMs(2026, 12, 18, 0, 20, 0)
        val tomorrowMain = beijingMs(2026, 12, 19, 0, 5, 0)
        val tomorrowRetry = beijingMs(2026, 12, 19, 0, 20, 0)

        // Not fired, no plan today → next is today's main at 00:05 (also earlier than retry 00:20).
        assertEquals(mainAt, checkinNextRunAtMs(base, midnight, date, env))
        assertEquals(retryAt, checkinRetryNextAtMs(base, midnight, date, env))

        // Retry off → no retry candidate at all.
        assertEquals(mainAt, checkinNextRunAtMs(base.copy(retryTime = ""), midnight, date, env))

        // Plan dated today with a pending account decides the next run via next_at (max(now, at)).
        val planAt = beijingMs(2026, 12, 18, 0, 3, 0)
        val planPending = base.copy(
            accountPlan = AccountPlan(date = date, accounts = mapOf("a" to PlannedAccount(provider = "kimi", at = planAt))),
        )
        assertEquals(planAt, checkinNextRunAtMs(planPending, midnight, date, env))
        // next_at in the past is clamped to now.
        assertEquals(beijingMs(2026, 12, 18, 0, 4, 0), checkinNextRunAtMs(planPending, beijingMs(2026, 12, 18, 0, 4, 0), date, env))
        assertEquals(beijingMs(2026, 12, 18, 0, 4, 30), checkinNextRunAtMs(planPending, beijingMs(2026, 12, 18, 0, 4, 30), date, env))

        // Plan dated today with all accounts attempted → main fired; pending retry is next.
        val planDone = base.copy(
            accountPlan = AccountPlan(date = date, accounts = mapOf("a" to PlannedAccount(provider = "kimi", at = planAt, attemptedAt = planAt))),
        )
        assertEquals(retryAt, checkinNextRunAtMs(planDone, midnight, date, env))
        // Retry off → next main is tomorrow's 00:05.
        assertEquals(tomorrowMain, checkinNextRunAtMs(planDone.copy(retryTime = ""), midnight, date, env))

        // Fired via lastFiredDate (plan stale), retry still pending → retry today at 00:20 beats tomorrow's main.
        val fired = base.copy(lastFiredDate = date)
        assertEquals(retryAt, checkinNextRunAtMs(fired, midnight, date, env))
        assertEquals(retryAt, checkinRetryNextAtMs(fired, midnight, date, env))
        // After main and retry time both passed and retry already done → tomorrow's main.
        val retried = fired.copy(lastRetriedProviders = mapOf("kimi" to date))
        val afterRetry = beijingMs(2026, 12, 18, 0, 21, 0)
        assertEquals(tomorrowMain, checkinNextRunAtMs(retried, afterRetry, date, env))
        assertEquals(tomorrowRetry, checkinRetryNextAtMs(retried, afterRetry, date, env))
        // Pending retry whose target already passed while the main run has fired:
        // the next retry is "now" (the scheduler retries immediately).
        assertEquals(afterRetry, checkinNextRunAtMs(fired, afterRetry, date, env))
        assertEquals(afterRetry, checkinRetryNextAtMs(fired, afterRetry, date, env))
        // Retry target still ahead → pending retry next = target.
        assertEquals(retryAt, checkinRetryNextAtMs(fired, midnight, date, env))

        // Unserved provider is skipped everywhere.
        val unserved = planEnv(servesProvider = { false })
        assertNull(checkinNextRunAtMs(base, midnight, date, unserved))
        assertNull(checkinRetryNextAtMs(base, midnight, date, unserved))
        // Plan account for an active provider: next_at ignores it and the main provider
        // is skipped while the plan is pending, so only the pending retry at 00:20 remains.
        val activeEnv = planEnv(activeForProvider = { it == "kimi" })
        assertEquals(retryAt, checkinNextRunAtMs(planPending, midnight, date, activeEnv))
        assertNull(planPending.accountPlan.nextAt(activeEnv))
        // Same plan with the provider served and inactive → its plan account drives the next run.
        assertEquals(planAt, checkinNextRunAtMs(planPending, midnight, date, planEnv()))
    }

    // -----------------------------------------------------------------------
    // account_plan.rs — queries
    // -----------------------------------------------------------------------

    @Test
    fun due_sorts_by_at_then_key_and_applies_filters() {
        val now = inWindowNow()
        val earlier = now - 2_000
        val later = now + 1
        val accounts = linkedMapOf(
            "k1" to PlannedAccount(provider = "qoder", at = now),
            "k2" to PlannedAccount(provider = "qoder", at = earlier),
            "k3" to PlannedAccount(provider = "qoder", at = earlier),
            "done" to PlannedAccount(provider = "qoder", at = earlier, attemptedAt = earlier),
            "future" to PlannedAccount(provider = "qoder", at = later),
            "campaign:ca" to PlannedAccount(provider = "campaign:kimi", at = earlier),
            "active" to PlannedAccount(provider = "glm", at = earlier),
        )
        val plan = AccountPlan(date = date, accounts = accounts)
        val env = planEnv(
            servesProvider = { it != "kimi" },
            activeForProvider = { it == "glm" },
        )
        // campaign:ca excluded because its real provider "kimi" is unserved;
        // active excluded because "glm" is active; done/future excluded by state/time.
        assertEquals(listOf("k2", "k3", "k1"), plan.due(now, env))
        // A plan for another day is never due, even with matching accounts.
        assertEquals(emptyList<String>(), plan.copy(date = "2026-12-17").due(now, env))
        // nextAt ignores attempted, unserved and active accounts.
        assertEquals(earlier, plan.nextAt(env))
        // With everything served and nothing active the earliest pending entry is still `earlier`.
        assertEquals(earlier, plan.nextAt(planEnv()))
        // Bare plan with no accounts → no next run.
        assertNull(AccountPlan(date = date).nextAt(env))
    }

    @Test
    fun pending_for_and_next_at_edge_cases() {
        val pending = PlannedAccount(provider = "qoder", at = 10)
        val done = PlannedAccount(provider = "qoder", at = 5, attemptedAt = 6)
        val plan = AccountPlan(date = date, accounts = mapOf("a" to pending, "b" to done))
        assertTrue(plan.pendingFor("qoder"))
        assertFalse(plan.pendingFor("kimi"))
        assertEquals(10L, plan.nextAt(planEnv()))
        val allDone = AccountPlan(date = date, accounts = mapOf("a" to done))
        assertFalse(allDone.pendingFor("qoder"))
        assertNull(allDone.nextAt(planEnv()))
    }

    // -----------------------------------------------------------------------
    // account_plan.rs — prepare
    // -----------------------------------------------------------------------

    @Test // PORT: upstream account_plan::tests rolling check-in stagger + stability
    fun prepare_rolling_accounts_follow_until_boundary_and_stay_stable() {
        val now = beijingMs(2026, 12, 18, 0, 0, 30)
        val midnight = beijingMs(2026, 12, 18, 0, 0, 0)
        val mid = beijingMs(2026, 12, 18, 0, 4, 0)
        val afternoon = beijingMs(2026, 12, 18, 16, 30, 0)
        val start = windowStart()
        val end = windowEnd()

        val schedule = baseSchedule()
        val targets = ArrayList<Pair<String, JsonObject>>()
        for (i in 0 until 8) {
            targets.add("qoder" to obj("""{"id":"roll-$i","dailyCheckin":{"kind":"rolling","until":$midnight}}"""))
        }
        targets.add("qoder" to obj("""{"id":"acc-mid","dailyCheckin":{"kind":"rolling","until":$mid}}"""))
        targets.add("qoder" to obj("""{"id":"acc-afternoon","dailyCheckin":{"kind":"rolling","until":$afternoon}}"""))

        // Distinct fixed random draws so the stagger is observable and deterministic.
        val env = planEnv(random = seqRandom(0L, 1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 100L))
        val plan = prepareAccountPlan(schedule, targets, now, env)

        assertEquals(date, plan.date)
        assertEquals(listOf(start, end), plan.windows["qoder"])
        assertEquals(10, plan.accounts.size)

        val rollingAts = HashSet<Long>()
        for (i in 0 until 8) {
            val account = plan.accounts.getValue("roll-$i")
            assertEquals("qoder", account.provider)
            assertEquals("rolling until midnight must land inside the window", true, account.at in start..end)
            assertTrue(account.at >= start)
            assertNull(account.attemptedAt)
            assertNull(account.completedAt)
            rollingAts.add(account.at)
        }
        assertTrue("rolling accounts must be staggered: $rollingAts", rollingAts.size >= 2)

        val midAccount = plan.accounts.getValue("acc-mid")
        assertTrue("mid account at=${midAccount.at} must be in [00:04, 00:10]", midAccount.at in mid..end)
        assertEquals(start, start) // (keeps window constants in scope for assertions above)

        val afternoonAccount = plan.accounts.getValue("acc-afternoon")
        assertEquals("until after the window pins the account to its until boundary", afternoon, afternoonAccount.at)
        assertNull(afternoonAccount.attemptedAt)

        // Re-preparing with the stored plan (still the same date/windows) yields
        // exactly the same plan — existing randomized times stick.
        val second = prepareAccountPlan(
            schedule.copy(accountPlan = plan),
            targets,
            beijingMs(2026, 12, 18, 0, 5, 0),
            env,
        )
        assertEquals(plan, second)
    }

    @Test
    fun prepare_marks_accounts_already_checked_in_today_and_anchors_them_to_window_start() {
        val now = inWindowNow()
        val start = windowStart()
        val schedule = baseSchedule().copy(accountPlan = AccountPlan(date = "2026-12-17"))
        val checkedInAt = beijingMs(2026, 12, 18, 0, 2, 0)
        val account = obj("""{"id":"a1","checkinAt":$checkedInAt}""")
        val plan = prepareAccountPlan(schedule, listOf("qoder" to account), now, planEnv(random = fixedRandom(3L)))
        val planned = plan.accounts.getValue("a1")
        assertEquals("qoder", planned.provider)
        assertEquals(start, planned.at)
        assertEquals(now, planned.attemptedAt)
        assertEquals(now, planned.completedAt)

        // Explicit checkedInToday=false overrides a same-day checkinAt timestamp → gets scheduled normally.
        val notYet = obj("""{"id":"a2","checkedInToday":false,"checkinAt":$checkedInAt}""")
        val plan2 = prepareAccountPlan(schedule, listOf("qoder" to notYet), inWindowNow(), planEnv(random = fixedRandom(3L)))
        val planned2 = plan2.accounts.getValue("a2")
        assertEquals(now + 3, planned2.at)
        assertNull(planned2.attemptedAt)
        assertNull(planned2.completedAt)

        // Explicit checkedInToday=true wins even without a timestamp.
        val explicit = obj("""{"id":"a3","checkedInToday":true}""")
        val plan3 = prepareAccountPlan(schedule, listOf("qoder" to explicit), inWindowNow(), planEnv(random = fixedRandom(3L)))
        assertEquals(now, plan3.accounts.getValue("a3").completedAt)
        assertEquals(start, plan3.accounts.getValue("a3").at)

        // A checkinAt on another Beijing day does not count as today.
        val yesterdayAt = beijingMs(2026, 12, 17, 23, 59, 0)
        val stale = obj("""{"id":"a4","checkinAt":$yesterdayAt}""")
        val plan4 = prepareAccountPlan(schedule, listOf("qoder" to stale), inWindowNow(), planEnv(random = fixedRandom(0L)))
        assertNull(plan4.accounts.getValue("a4").attemptedAt)
    }

    @Test
    fun prepare_treats_a_fired_provider_as_completed_on_the_next_plan_date() {
        val now = inWindowNow()
        val start = windowStart()
        // Plan is stale (another date), provider fired today via lastFiredDate.
        val schedule = baseSchedule().copy(lastFiredDate = date)
        val account = obj("""{"id":"a1"}""")
        val plan = prepareAccountPlan(schedule, listOf("qoder" to account), now, planEnv(random = fixedRandom(2L)))
        val planned = plan.accounts.getValue("a1")
        assertEquals(start, planned.at)
        assertEquals(now, planned.attemptedAt)
        assertEquals(now, planned.completedAt)

        // Plan already for today → not treated as completed → normal randomized slot.
        val sameDay = schedule.copy(accountPlan = AccountPlan(date = date))
        val plan2 = prepareAccountPlan(sameDay, listOf("qoder" to account), now, planEnv(random = fixedRandom(2L)))
        assertEquals(now + 2, plan2.accounts.getValue("a1").at)
        assertNull(plan2.accounts.getValue("a1").attemptedAt)
    }

    @Test
    fun prepare_campaign_completion_marks_attempted_only_and_never_completed() {
        val now = inWindowNow()
        val start = windowStart()
        val campaign = "campaign:qoder"
        val schedule = CheckinSchedule(
            enabled = true,
            time = "00:01",
            timeEnd = "00:10",
            providers = listOf(campaign),
            lastFiredDate = date,
        )
        // Same-day checkinAt does NOT mark a campaign target completed — only the provider firing does.
        val account = obj("""{"id":"a1","checkinAt":$now}""")
        val plan = prepareAccountPlan(schedule, listOf(campaign to account), now, planEnv(random = fixedRandom(5L)))
        assertEquals(date, plan.date)
        assertEquals(listOf(start, windowEnd()), plan.windows[campaign])
        val planned = plan.accounts.getValue("campaign:a1")
        assertEquals(campaign, planned.provider)
        assertEquals(start, planned.at)
        assertEquals(now, planned.attemptedAt)
        assertNull(planned.completedAt)

        // Campaign target not fired yet → randomized inside the window, nothing attempted/completed.
        val notFired = schedule.copy(lastFiredDate = null, accountPlan = AccountPlan(date = date))
        val plan2 = prepareAccountPlan(notFired, listOf(campaign to obj("""{"id":"a2","checkinAt":$now}""")), now, planEnv(random = fixedRandom(4L)))
        val planned2 = plan2.accounts.getValue("campaign:a2")
        assertEquals(now + 4, planned2.at)
        assertNull(planned2.attemptedAt)
        assertNull(planned2.completedAt)
    }

    @Test
    fun prepare_keeps_existing_entry_stable_unless_window_changed() {
        val now = inWindowNow()
        val env0 = planEnv(random = fixedRandom(0L))
        val account = obj("""{"id":"a1"}""")
        val plan1 = prepareAccountPlan(baseSchedule(), listOf("qoder" to account), now, env0)
        assertEquals(now, plan1.accounts.getValue("a1").at)

        // Same window, even at an earlier "now" inside the day: existing at stays.
        val env5 = planEnv(random = fixedRandom(5L))
        val keptEarlier = prepareAccountPlan(
            baseSchedule().copy(accountPlan = plan1),
            listOf("qoder" to account),
            beijingMs(2026, 12, 18, 0, 2, 0),
            env5,
        )
        assertEquals(now, keptEarlier.accounts.getValue("a1").at)

        // Window changed (time moved later) → existing at inside the new window is
        // re-randomized from max(newStart, min(now, end)).
        val moved = baseSchedule().copy(time = "00:02", providerTimes = mapOf("qoder" to "00:02"), accountPlan = plan1)
        val newNow = beijingMs(2026, 12, 18, 0, 5, 0)
        val replanned = prepareAccountPlan(moved, listOf("qoder" to account), newNow, env5)
        assertEquals(newNow + 5, replanned.accounts.getValue("a1").at)
        assertEquals(listOf(beijingMs(2026, 12, 18, 0, 2, 0), windowEnd()), replanned.windows["qoder"])

        // Window unchanged but existing at falls outside it → re-randomized.
        val corruptPlan = plan1.copy(accounts = mapOf("a1" to PlannedAccount(provider = "qoder", at = windowEnd() + 1)))
        val fixed = prepareAccountPlan(baseSchedule().copy(accountPlan = corruptPlan), listOf("qoder" to account), now, env5)
        assertEquals(now + 5, fixed.accounts.getValue("a1").at)
    }

    @Test
    fun prepare_clamps_random_slot_to_window_when_now_is_outside() {
        val start = windowStart()
        val end = windowEnd()
        val account = obj("""{"id":"a1"}""")

        // Before the window: lower bound = window start.
        val beforeNow = beijingMs(2026, 12, 18, 0, 0, 10)
        val planBefore = prepareAccountPlan(baseSchedule(), listOf("qoder" to account), beforeNow, planEnv(random = fixedRandom(0L)))
        assertEquals(start, planBefore.accounts.getValue("a1").at)

        // After the window: lower bound = window end, so the slot lands on the end.
        val afterNow = beijingMs(2026, 12, 18, 9, 0, 0)
        val planAfter = prepareAccountPlan(baseSchedule(), listOf("qoder" to account), afterNow, planEnv(random = fixedRandom(0L)))
        assertEquals(end, planAfter.accounts.getValue("a1").at)

        // At exactly the window end: also end.
        val planEnd = prepareAccountPlan(baseSchedule(), listOf("qoder" to account), end, planEnv(random = fixedRandom(0L)))
        assertEquals(end, planEnd.accounts.getValue("a1").at)
    }

    @Test
    fun prepare_retains_attempted_entries_and_drops_untargeted_unattempted_ones() {
        val now = inWindowNow()
        val env0 = planEnv(random = fixedRandom(0L))
        val base = baseSchedule()
        val targets3 = listOf("a1", "a2", "a3").map { id -> "qoder" to obj("""{"id":"$id"}""") }
        val plan1 = prepareAccountPlan(base, targets3, now, env0)
        val marked = base.copy(accountPlan = plan1)
        val afterTake = markCheckinAttempted(marked, listOf("a1"), date, now)
        assertEquals(now, afterTake.accountPlan.accounts.getValue("a1").attemptedAt)

        // a1 no longer targeted → retained (attempted); a2 still targeted → kept; a3 untargeted+unattempted → dropped.
        val plan2 = prepareAccountPlan(afterTake, listOf("qoder" to obj("""{"id":"a2"}""")), now, env0)
        assertEquals(setOf("a1", "a2"), plan2.accounts.keys)
        assertEquals(now, plan2.accounts.getValue("a1").at)
        assertEquals(now, plan2.accounts.getValue("a1").attemptedAt)
        assertEquals(now, plan2.accounts.getValue("a2").at)

        // Attempted entry of a provider that was removed from the schedule entirely is still kept.
        val plan3 = prepareAccountPlan(afterTake.copy(providers = emptyList()), listOf("qoder" to obj("""{"id":"a2"}""")), now, env0)
        assertEquals(setOf("a1"), plan3.accounts.keys)
        assertTrue(plan3.windows.isEmpty())
    }

    @Test
    fun prepare_retains_unserved_provider_entries_but_drops_unserved_untargeted_others() {
        val now = inWindowNow()
        val base = CheckinSchedule(
            enabled = true,
            time = "00:01",
            timeEnd = "00:10",
            providers = listOf("qoder", "kimi"),
        )
        val targets = listOf(
            "qoder" to obj("""{"id":"a1"}"""),
            "kimi" to obj("""{"id":"b1"}"""),
            "kimi" to obj("""{"id":"b2"}"""),
        )
        val plan1 = prepareAccountPlan(base, targets, now, planEnv(random = fixedRandom(0L)))
        assertEquals(setOf("a1", "b1", "b2"), plan1.accounts.keys)

        // kimi plugin temporarily unloaded (unserved): its unattempted entries survive
        // the prepare for the served target.
        val unservedEnv = planEnv(random = fixedRandom(0L), servesProvider = { it != "kimi" })
        val plan2 = prepareAccountPlan(base.copy(accountPlan = plan1), listOf("qoder" to obj("""{"id":"a1"}""")), now, unservedEnv)
        assertEquals(setOf("a1", "b1", "b2"), plan2.accounts.keys)
        assertEquals(setOf("qoder", "kimi"), plan2.windows.keys)

        // A provider that is both unserved and no longer part of the schedule loses its unattempted entries.
        val shrunk = base.copy(providers = listOf("qoder"), accountPlan = plan1)
        val plan3 = prepareAccountPlan(shrunk, listOf("qoder" to obj("""{"id":"a1"}""")), now, unservedEnv)
        assertEquals(setOf("a1"), plan3.accounts.keys)
        assertEquals(setOf("qoder"), plan3.windows.keys)
    }

    @Test
    fun prepare_skips_accounts_without_valid_string_id_and_targets_without_window() {
        val now = inWindowNow()
        val base = baseSchedule()
        val targets = listOf(
            "qoder" to obj("""{"name":"no-id"}"""),
            "qoder" to obj("""{"id":42}"""),
            "qoder" to obj("""{"id":""}"""), // empty string id is still a string in upstream; included
            "unknown-target" to obj("""{"id":"x1"}"""),
            "qoder" to obj("""{"id":"ok"}"""),
        )
        val plan = prepareAccountPlan(base, targets, now, planEnv(random = fixedRandom(0L)))
        assertEquals(setOf("", "ok"), plan.accounts.keys)
        assertNull(plan.accounts["x1"])
        assertEquals(listOf(now, now), plan.accounts.values.map { it.at })
    }

    @Test
    fun prepare_rolling_edge_cases_for_prior_attempts_and_until_after_end() {
        val now = beijingMs(2026, 12, 18, 0, 0, 30)
        val end = windowEnd()
        val start = windowStart()
        val until = beijingMs(2026, 12, 18, 0, 0, 0)
        val account = obj("""{"id":"r1","dailyCheckin":{"kind":"rolling","until":$until}}""")

        // Previous attempt before `until` is discarded; the stale slot (outside the window)
        // is then re-randomized inside [windowStart, end].
        val oldAttempted = PlannedAccount(provider = "qoder", at = start - 1, attemptedAt = until - 1000)
        val planOld = AccountPlan(
            date = date,
            accounts = mapOf("r1" to oldAttempted),
            windows = mapOf("qoder" to listOf(start, end)),
        )
        val plan1 = prepareAccountPlan(baseSchedule().copy(accountPlan = planOld), listOf("qoder" to account), now, planEnv(random = fixedRandom(7L)))
        val acc1 = plan1.accounts.getValue("r1")
        assertNull(acc1.attemptedAt)
        assertEquals(start + 7, acc1.at)

        // Attempt at/after until keeps the existing randomized slot (and attempt/completion).
        val fresh = PlannedAccount(provider = "qoder", at = start + 100, attemptedAt = until + 100, completedAt = until + 200)
        val planFresh = AccountPlan(
            date = date,
            accounts = mapOf("r1" to fresh),
            windows = mapOf("qoder" to listOf(start, end)),
        )
        val plan2 = prepareAccountPlan(baseSchedule().copy(accountPlan = planFresh), listOf("qoder" to account), now, planEnv(random = fixedRandom(7L)))
        assertEquals(fresh, plan2.accounts.getValue("r1"))

        // Existing at outside the window and unattempted → re-randomized within [windowStart, end].
        val stale = PlannedAccount(provider = "qoder", at = start - 1)
        val planStale = AccountPlan(
            date = date,
            accounts = mapOf("r1" to stale),
            windows = mapOf("qoder" to listOf(start, end)),
        )
        val plan3 = prepareAccountPlan(baseSchedule().copy(accountPlan = planStale), listOf("qoder" to account), now, planEnv(random = fixedRandom(7L)))
        assertEquals(start + 7, plan3.accounts.getValue("r1").at)

        // `until` inside the window but earlier than now → random slot starts at now.
        val untilInWindow = beijingMs(2026, 12, 18, 0, 3, 0)
        val nowLater = beijingMs(2026, 12, 18, 0, 5, 0)
        val accountMid = obj("""{"id":"r2","dailyCheckin":{"kind":"rolling","until":$untilInWindow}}""")
        val plan4 = prepareAccountPlan(baseSchedule(), listOf("qoder" to accountMid), nowLater, planEnv(random = fixedRandom(42L)))
        assertEquals(nowLater + 42, plan4.accounts.getValue("r2").at)
    }

    // -----------------------------------------------------------------------
    // account_plan.rs — random_time
    // -----------------------------------------------------------------------

    @Test
    fun random_checkin_time_covers_slots_with_unsigned_arithmetic() {
        val start = 1000L
        assertEquals(1000L, randomCheckinTime(start, start, planEnv(random = fixedRandom(0L))))
        assertEquals(1000L, randomCheckinTime(start, start - 50, planEnv(random = fixedRandom(123456789L))))

        // Slots = end - start + 1 = 10 → offsets 0..9.
        assertEquals(1000L + 0, randomCheckinTime(start, start + 9, planEnv(random = fixedRandom(0L))))
        assertEquals(1000L + 9, randomCheckinTime(start, start + 9, planEnv(random = fixedRandom(9L))))
        // Unsigned interpretation of raw bits matters: -1 as u64 = 2^64-1 → 2^64-1 ≡ 5 (mod 10).
        assertEquals(1000L + 5, randomCheckinTime(start, start + 9, planEnv(random = fixedRandom(-1L))))
        // Long.MIN_VALUE as u64 = 2^63 → 2^63 mod 10 = 8.
        assertEquals(1000L + 8, randomCheckinTime(start, start + 9, planEnv(random = fixedRandom(Long.MIN_VALUE))))
        // 2^63 + 1 → 9.
        assertEquals(1000L + 9, randomCheckinTime(start, start + 9, planEnv(random = fixedRandom(Long.MIN_VALUE + 1L))))
        // Single-slot span always returns start regardless of random bits.
        assertEquals(start, randomCheckinTime(start, start, planEnv(random = fixedRandom(-1L))))

        // Full-range span (end - start == Long.MAX_VALUE → 2^63 slots): offset is the low 63 bits.
        // start must be <= 0 so that start + Long.MAX_VALUE stays representable.
        assertEquals(0L, randomCheckinTime(0L, Long.MAX_VALUE, planEnv(random = fixedRandom(0L))))
        assertEquals(5L, randomCheckinTime(0L, Long.MAX_VALUE, planEnv(random = fixedRandom(5L))))
        // Draw of -1 → u64 max & 0x7FFF... = Long.MAX_VALUE.
        assertEquals(Long.MAX_VALUE, randomCheckinTime(0L, Long.MAX_VALUE, planEnv(random = fixedRandom(-1L))))

        val env = planEnv(random = seqRandom(0L, 1L, 2L))
        assertEquals(2000L, randomCheckinTime(2000L, 2009L, env))
        assertEquals(2001L, randomCheckinTime(2000L, 2009L, env))
        assertEquals(2002L, randomCheckinTime(2000L, 2009L, env))
    }

    // -----------------------------------------------------------------------
    // account_plan.rs — take_due
    // -----------------------------------------------------------------------

    @Test
    fun take_due_marks_entry_attempted_returns_provider_and_does_not_mutate_input() {
        val now = inWindowNow()
        val schedule = preparedSingle(now)
        val outcome = takeCheckinDue(schedule, "a1", date, now, planEnv())
        assertEquals("qoder", outcome.provider)
        assertEquals(now, outcome.schedule.accountPlan.accounts.getValue("a1").attemptedAt)
        // The original schedule is untouched (pure → new instance).
        assertNull(schedule.accountPlan.accounts.getValue("a1").attemptedAt)
        // Already attempted → not returned again.
        assertNull(takeCheckinDue(outcome.schedule, "a1", date, now, planEnv()).provider)
    }

    @Test
    fun take_due_refuses_when_not_yet_due_or_unknown_entry() {
        val now = inWindowNow()
        val schedule = preparedSingle(now)
        // Entry at == now; one ms before it is not due yet.
        assertNull(takeCheckinDue(schedule, "a1", date, now - 1, planEnv()).provider)
        // Unknown entry key.
        assertNull(takeCheckinDue(schedule, "missing", date, now, planEnv()).provider)
    }

    @Test
    fun take_due_enforces_enabled_master_date_provider_and_window_guards() {
        val now = inWindowNow()
        val schedule = preparedSingle(now)
        val env = planEnv()

        // Disabled schedule / master switch off.
        assertNull(takeCheckinDue(schedule.copy(enabled = false), "a1", date, now, env).provider)
        assertNull(takeCheckinDue(schedule, "a1", date, now, env.copy(masterEnabled = false)).provider)

        // Plan date mismatch.
        assertNull(takeCheckinDue(schedule, "a1", "2026-12-17", now, env).provider)
        // Clock day mismatch (plan & requested date are the 18th, the clock is on the 19th).
        assertNull(takeCheckinDue(schedule, "a1", date, beijingMs(2026, 12, 19, 0, 5, 0), env).provider)

        // Provider no longer configured on the schedule.
        assertNull(takeCheckinDue(schedule.copy(providers = emptyList()), "a1", date, now, env).provider)
        // Provider unserved or currently active.
        assertNull(takeCheckinDue(schedule, "a1", date, now, env.copy(servesProvider = { it != "qoder" })).provider)
        assertNull(takeCheckinDue(schedule, "a1", date, now, env.copy(activeForProvider = { it == "qoder" })).provider)

        // Stored window no longer matches the freshly computed one (schedule time edited).
        assertNull(takeCheckinDue(schedule.copy(time = "00:02", providerTimes = mapOf("qoder" to "00:02")), "a1", date, now, env).provider)
        // Stored window missing entirely while a window is computable.
        val noWindows = schedule.copy(accountPlan = schedule.accountPlan.copy(windows = emptyMap()))
        assertNull(takeCheckinDue(noWindows, "a1", date, now, env).provider)
        // Entry whose stored window exists but the provider now has no computable window
        // (invalid per-provider time override) → stored != computed → refused.
        val noWindow = schedule.copy(
            providers = listOf("qoder", "kimi"),
            providerTimes = mapOf("qoder" to "00:01", "kimi" to "bad"),
            accountPlan = schedule.accountPlan.copy(
                accounts = schedule.accountPlan.accounts + ("ghost" to PlannedAccount(provider = "kimi", at = now - 1_000)),
                windows = mapOf("qoder" to listOf(windowStart(), windowEnd()), "kimi" to listOf(1L, 2L)),
            ),
        )
        assertNull(takeCheckinDue(noWindow, "ghost", date, now, env).provider)
        // The valid entry on the same schedule is still takeable.
        assertEquals("qoder", takeCheckinDue(noWindow, "a1", date, now, env).provider)
    }

    @Test
    fun take_due_works_for_campaign_entries_with_campaign_keys() {
        val now = inWindowNow()
        val campaign = "campaign:qoder"
        val base = CheckinSchedule(
            enabled = true,
            time = "00:01",
            timeEnd = "00:10",
            providers = listOf(campaign),
        )
        val target = obj("""{"id":"a1"}""")
        val plan = prepareAccountPlan(base, listOf(campaign to target), now, planEnv(random = fixedRandom(0L)))
        val schedule = base.copy(accountPlan = plan)
        assertEquals(setOf("campaign:a1"), plan.accounts.keys)
        val outcome = takeCheckinDue(schedule, "campaign:a1", date, now, planEnv())
        assertEquals(campaign, outcome.provider)
        assertEquals(now, outcome.schedule.accountPlan.accounts.getValue("campaign:a1").attemptedAt)
        // Daily entry key for the same account id does not exist in this campaign-only plan.
        assertNull(takeCheckinDue(schedule, "a1", date, now, planEnv()).provider)
    }

    // -----------------------------------------------------------------------
    // account_plan.rs — mark_attempted
    // -----------------------------------------------------------------------

    @Test
    fun mark_attempted_sets_timestamp_on_existing_keys_only_and_requires_date_match() {
        val now = inWindowNow()
        val schedule = preparedThree(now - 1_000) // all at == now-1000, not attempted
        val marked = markCheckinAttempted(schedule, listOf("a1", "missing", "a3"), date, now)
        assertEquals(now, marked.accountPlan.accounts.getValue("a1").attemptedAt)
        assertEquals(now, marked.accountPlan.accounts.getValue("a3").attemptedAt)
        assertNull(marked.accountPlan.accounts.getValue("a2").attemptedAt)
        assertNull(schedule.accountPlan.accounts.getValue("a1").attemptedAt)
        assertTrue(marked.accountPlan.accounts.keys.containsAll(setOf("a1", "a2", "a3")))

        // Requested date differs from the plan date → unchanged.
        val otherPlan = schedule.copy(accountPlan = schedule.accountPlan.copy(date = "2026-12-17"))
        assertEquals(otherPlan, markCheckinAttempted(otherPlan, listOf("a1"), date, now))
        // Clock day differs from the requested date → unchanged.
        assertEquals(schedule, markCheckinAttempted(schedule, listOf("a1"), date, beijingMs(2026, 12, 19, 0, 0, 0)))
        // No matching keys → unchanged (and no copy needed).
        assertSame(schedule, markCheckinAttempted(schedule, listOf("missing"), date, now))
    }

    // -----------------------------------------------------------------------
    // billing::checkin completion detectors + rolling_until
    // -----------------------------------------------------------------------

    @Test
    fun claim_completion_detection_rules() {
        assertFalse(checkinSchedCompletedToday(null))
        assertFalse(checkinSchedCompletedToday(JsonPrimitive("claimed")))
        assertTrue(checkinSchedCompletedToday(obj("""{"success":true}""")))
        assertTrue(checkinSchedCompletedToday(obj("""{"alreadyCompleted":true}""")))
        assertTrue(checkinSchedCompletedToday(obj("""{"outcome":"claimed"}""")))
        assertTrue(checkinSchedCompletedToday(obj("""{"outcome":"done"}""")))
        assertFalse(checkinSchedCompletedToday(obj("""{"outcome":"pending"}""")))
        assertFalse(checkinSchedCompletedToday(obj("""{"outcome":"inactive"}""")))
        assertFalse(checkinSchedCompletedToday(obj("""{"outcome":"ineligible"}""")))
        // Structured outcome decides alone, even when success is true.
        assertFalse(checkinSchedCompletedToday(obj("""{"outcome":"pending","success":true}""")))
        assertTrue(checkinSchedCompletedToday(obj("""{"outcome":"claimed","success":false}""")))

        // error present and non-blank → never completed, regardless of success flags.
        assertFalse(checkinSchedCompletedToday(obj("""{"error":"boom","success":true,"outcome":"done"}""")))
        // Blank error is ignored.
        assertTrue(checkinSchedCompletedToday(obj("""{"error":"   ","success":true}""")))

        // Message heuristic only when no outcome / success flags.
        assertTrue(checkinSchedCompletedToday(obj("""{"msg":"今日已签到"}""")))
        assertTrue(checkinSchedCompletedToday(obj("""{"msg":"奖励已领取"}""")))
        assertFalse(checkinSchedCompletedToday(obj("""{"msg":"可能已签到"}""")))
        assertFalse(checkinSchedCompletedToday(obj("""{"msg":"未能领取"}""")))
        assertFalse(checkinSchedCompletedToday(obj("""{"msg":"签到失败"}""")))
        assertFalse(checkinSchedCompletedToday(obj("""{"msg":"未见签到入口"}""")))
        assertFalse(checkinSchedCompletedToday(obj("""{"msg":"ok"}""")))
        assertFalse(checkinSchedCompletedToday(obj("""{}""")))

        // Strict booleans: string "true" does not count.
        assertFalse(checkinSchedCompletedToday(obj("""{"success":"true"}""")))
        assertFalse(checkinSchedCompletedToday(obj("""{"alreadyCompleted":1}""")))
    }

    @Test
    fun day_completed_row_rules() {
        assertTrue(checkinDayCompleted(obj("""{"claim":{"success":true}}""")))
        assertTrue(checkinDayCompleted(obj("""{"claim":{"msg":"已签到"}}""")))
        assertTrue(checkinDayCompleted(obj("""{"activity":{"report":{"succeeded":true}}}""")))
        assertTrue(checkinDayCompleted(obj("""{"activity":{"webConversation":{"succeeded":true}}}""")))
        assertTrue(checkinDayCompleted(obj("""{"activity":{"report":{"succeeded":false},"webConversation":{"succeeded":true}}}""")))

        // Row-level error (non-blank) vetoes everything else.
        assertFalse(checkinDayCompleted(obj("""{"error":"boom","claim":{"success":true},"activity":{"report":{"succeeded":true}}}""")))
        // Blank row error is ignored.
        assertTrue(checkinDayCompleted(obj("""{"error":"  ","claim":{"success":true}}""")))

        assertFalse(checkinDayCompleted(obj("""{"claim":{"success":false}}""")))
        assertFalse(checkinDayCompleted(obj("""{"claim":{"error":"x","success":true}}""")))
        assertFalse(checkinDayCompleted(obj("""{"activity":{"report":{"succeeded":"yes"}}}""")))
        assertFalse(checkinDayCompleted(obj("""{"activity":{"report":{"succeeded":false}}}""")))
        assertFalse(checkinDayCompleted(obj("""{}""")))
        assertFalse(checkinDayCompleted(JsonNull))
        assertFalse(checkinDayCompleted(JsonPrimitive("x")))
        assertFalse(checkinDayCompleted(null))
    }

    @Test
    fun rolling_until_requires_rolling_kind_and_positive_integer_until() {
        assertEquals(1_000L, checkinRollingUntil(obj("""{"kind":"rolling","until":1000}""")))
        assertNull(checkinRollingUntil(obj("""{"kind":"rolling","until":0}""")))
        assertNull(checkinRollingUntil(obj("""{"kind":"rolling","until":-5}""")))
        assertNull(checkinRollingUntil(obj("""{"kind":"rolling","until":"1000"}""")))
        assertNull(checkinRollingUntil(obj("""{"kind":"rolling","until":1.5}""")))
        assertNull(checkinRollingUntil(obj("""{"kind":"rolling"}""")))
        assertNull(checkinRollingUntil(obj("""{"kind":"daily","until":1000}""")))
        assertNull(checkinRollingUntil(obj("""{}""")))
        assertNull(checkinRollingUntil(JsonNull))
        assertNull(checkinRollingUntil(JsonPrimitive("rolling")))
        assertNull(checkinRollingUntil(null))
    }

    // -----------------------------------------------------------------------
    // account_plan.rs — mark_result / completed keys / finish_providers / row_state
    // -----------------------------------------------------------------------

    @Test
    fun mark_result_marks_attempts_and_completions_for_matching_rows() {
        val now = inWindowNow()
        val accountNow = now - 1_000
        val schedule = preparedThree(accountNow)
        val result = obj(
            """{"results":[
                {"entryKey":"a1","claim":{"success":true}},
                {"id":"a2","error":"boom"},
                {"entryKey":"a9","id":"a3","claim":{"outcome":"done"}}
            ]}""",
        )
        val marked = markCheckinResult(schedule, result, date, now)
        val a1 = marked.accountPlan.accounts.getValue("a1")
        val a2 = marked.accountPlan.accounts.getValue("a2")
        val a3 = marked.accountPlan.accounts.getValue("a3")
        assertEquals(now, a1.attemptedAt)
        assertEquals(now, a1.completedAt)
        assertEquals(now, a2.attemptedAt)
        assertNull(a2.completedAt) // row error → not completed
        // entryKey takes precedence over id: a3 is untouched because the row's entryKey is "a9".
        assertNull(a3.attemptedAt)
        assertNull(a3.completedAt)
        // Original untouched.
        assertNull(schedule.accountPlan.accounts.getValue("a1").attemptedAt)
    }

    @Test
    fun mark_result_ignores_unknown_keys_and_requires_results_and_date_match() {
        val now = inWindowNow()
        val schedule = preparedThree(now - 1_000)

        // No / non-array / empty results → identical unchanged schedule.
        assertSame(schedule, markCheckinResult(schedule, JsonNull, date, now))
        assertSame(schedule, markCheckinResult(schedule, obj("""{}"""), date, now))
        assertSame(schedule, markCheckinResult(schedule, obj("""{"results":"x"}"""), date, now))
        assertSame(schedule, markCheckinResult(schedule, obj("""{"results":[]}"""), date, now))
        assertSame(schedule, markCheckinResult(schedule, null, date, now))

        // Requested date differs from the plan date, and clock day differs from the date.
        val otherPlan = schedule.copy(accountPlan = schedule.accountPlan.copy(date = "2026-12-17"))
        val row = obj("""{"results":[{"id":"a1","claim":{"success":true}}]}""")
        assertSame(otherPlan, markCheckinResult(otherPlan, row, date, now))
        assertSame(schedule, markCheckinResult(schedule, row, date, beijingMs(2026, 12, 19, 0, 0, 0)))

        // Rows whose keys match nothing leave the schedule unchanged.
        val unknown = obj("""{"results":[{"id":"nope","claim":{"success":true}}]}""")
        assertSame(schedule, markCheckinResult(schedule, unknown, date, now))
    }

    @Test
    fun completed_entry_keys_depends_on_plan_date() {
        val now = inWindowNow()
        val schedule = preparedThree(now - 1_000)
        val result = obj(
            """{"results":[
                {"id":"a1","claim":{"success":true}},
                {"id":"a2","claim":{"failure":true}},
                {"id":"a3","claim":{"msg":"已领取"}}
            ]}""",
        )
        val marked = markCheckinResult(schedule, result, date, now)
        assertEquals(setOf("a1", "a3"), completedCheckinEntryKeys(marked, date))
        assertEquals(emptySet<String>(), completedCheckinEntryKeys(marked, "2026-12-17"))
    }

    @Test
    fun finish_providers_records_only_providers_without_pending_accounts() {
        val now = inWindowNow()
        val base = baseSchedule()
        val plan = AccountPlan(
            date = date,
            accounts = mapOf(
                "a1" to PlannedAccount(provider = "qoder", at = windowStart(), attemptedAt = now),
                "a2" to PlannedAccount(provider = "qoder", at = now),
                "a3" to PlannedAccount(provider = "campaign:qoder", at = windowStart(), attemptedAt = now),
            ),
        )
        val schedule = base.copy(accountPlan = plan)
        val finished = finishCheckinProviders(schedule, listOf("qoder", "campaign:qoder", "kimi"), date)
        assertEquals(date, finished.lastFiredDate)
        // qoder still has pending a2 → not marked fired; campaign has none pending → marked; kimi has no accounts → marked.
        assertFalse(finished.lastFiredProviders.containsKey("qoder"))
        assertEquals(date, finished.lastFiredProviders["campaign:qoder"])
        assertEquals(date, finished.lastFiredProviders["kimi"])
        assertTrue(schedule.lastFiredProviders.isEmpty())

        // Once qoder's pending account is attempted, finishing marks it too.
        val allAttempted = schedule.copy(
            accountPlan = plan.copy(accounts = plan.accounts + ("a2" to PlannedAccount(provider = "qoder", at = now, attemptedAt = now))),
        )
        val finished2 = finishCheckinProviders(allAttempted, listOf("qoder"), date)
        assertEquals(date, finished2.lastFiredProviders["qoder"])
        assertEquals(date, finished2.lastFiredDate)

        // Plan date mismatch → unchanged.
        assertSame(schedule, finishCheckinProviders(schedule, listOf("kimi"), "2026-12-17"))
    }

    @Test
    fun row_state_summarizes_accounts_for_provider() {
        val now = inWindowNow()
        val schedule = baseSchedule().copy(
            accountPlan = AccountPlan(
                date = date,
                accounts = mapOf(
                    "e1" to PlannedAccount(provider = "qoder", at = now - 2_000, attemptedAt = now - 1_000),
                    "e2" to PlannedAccount(provider = "qoder", at = now - 1_000),
                    "e3" to PlannedAccount(provider = "qoder", at = now + 5_000),
                    "e4" to PlannedAccount(provider = "kimi", at = now),
                ),
            ),
        )
        val state = checkinRowState(schedule, "qoder", now)
        assertEquals(3, state.getValue("accountCount").jsonPrimitive.int)
        assertEquals(1, state.getValue("attemptedCount").jsonPrimitive.int)
        assertEquals(2, state.getValue("pendingCount").jsonPrimitive.int)
        assertTrue(state.getValue("overdue").jsonPrimitive.boolean)
        assertEquals(JsonPrimitive(now - 1_000), state["nextAccountAt"])

        // Before e2.at: nothing overdue, nextAccountAt is the minimum pending at.
        val earlier = checkinRowState(schedule, "qoder", now - 3_000)
        assertFalse(earlier.getValue("overdue").jsonPrimitive.boolean)
        assertEquals(JsonPrimitive(now - 1_000), earlier["nextAccountAt"])
        assertEquals(JsonPrimitive(now - 1_000), earlier["nextAccountAt"])

        // Provider with no accounts.
        val none = checkinRowState(schedule, "glm", now)
        assertEquals(0, none.getValue("accountCount").jsonPrimitive.int)
        assertEquals(0, none.getValue("attemptedCount").jsonPrimitive.int)
        assertEquals(0, none.getValue("pendingCount").jsonPrimitive.int)
        assertFalse(none.getValue("overdue").jsonPrimitive.boolean)
        assertEquals(JsonNull, none["nextAccountAt"])
        assertEquals(
            setOf("accountCount", "attemptedCount", "pendingCount", "overdue", "nextAccountAt"),
            none.keys,
        )

        // All attempted → no pending, no overdue, null nextAccountAt.
        val allDone = schedule.copy(
            accountPlan = AccountPlan(
                date = date,
                accounts = mapOf("e1" to PlannedAccount(provider = "qoder", at = now - 2_000, attemptedAt = now - 1_000)),
            ),
        )
        val doneState = checkinRowState(allDone, "qoder", now)
        assertEquals(0, doneState.getValue("pendingCount").jsonPrimitive.int)
        assertFalse(doneState.getValue("overdue").jsonPrimitive.boolean)
        assertEquals(JsonNull, doneState["nextAccountAt"])
    }

    // -----------------------------------------------------------------------
    // checkin_schedules.rs — normalization
    // -----------------------------------------------------------------------

    @Test
    fun normalize_schedule_defaults_and_clamps() {
        val defaults = normalizeCheckinSchedule(obj("{}"), known = emptyList(), defaultDaily = listOf("kimi", "glm"))
        assertEquals("default", defaults.id)
        assertEquals("", defaults.label)
        assertFalse(defaults.enabled)
        assertEquals("00:01", defaults.time)
        assertEquals("00:10", defaults.timeEnd)
        assertEquals(listOf("kimi", "glm"), defaults.providers)
        assertTrue(defaults.providerTimes.isEmpty())
        assertEquals("00:10", defaults.retryTime)
        assertEquals(10L, defaults.retryGapMinutes)
        assertEquals(3L, defaults.retryLimit)
        assertNull(defaults.lastFiredDate)
        assertTrue(defaults.lastFiredProviders.isEmpty())
        assertTrue(defaults.lastRetriedProviders.isEmpty())
        assertEquals(AccountPlan(), defaults.accountPlan)
        assertNull(defaults.lastResult)

        // null / non-object raw behaves like an empty object.
        assertEquals(defaults.copy(providers = emptyList()), normalizeCheckinSchedule(null, emptyList()))
        assertEquals(defaults.copy(providers = emptyList()), normalizeCheckinSchedule(JsonPrimitive("x"), emptyList()))
        assertEquals(defaults.copy(providers = emptyList()), normalizeCheckinSchedule(JsonArray(emptyList()), emptyList()))

        // Retry numbers clamp: negative → 0 (off), above max → max; non-integer → default.
        val clamped = normalizeCheckinSchedule(
            obj("""{"retryGapMinutes":-5,"retryLimit":999}"""),
            known = emptyList(),
        )
        assertEquals(0L, clamped.retryGapMinutes)
        assertEquals(CHECKIN_MAX_RETRY_LIMIT, clamped.retryLimit)
        val highGap = normalizeCheckinSchedule(obj("""{"retryGapMinutes":999}"""), known = emptyList())
        assertEquals(CHECKIN_MAX_RETRY_GAP_MINUTES, highGap.retryGapMinutes)
        val nonInt = normalizeCheckinSchedule(
            obj("""{"retryGapMinutes":1.5,"retryLimit":"7"}"""),
            known = emptyList(),
        )
        assertEquals(10L, nonInt.retryGapMinutes)
        assertEquals(3L, nonInt.retryLimit)

        // time normalization / fallbacks.
        assertEquals("08:05", normalizeCheckinSchedule(obj("""{"time":"8:5"}"""), emptyList()).time)
        assertEquals("00:01", normalizeCheckinSchedule(obj("""{"time":"25:00"}"""), emptyList()).time)
        assertEquals("00:01", normalizeCheckinSchedule(obj("""{"time":null}"""), emptyList()).time)
        assertEquals("00:01", normalizeCheckinSchedule(obj("""{"time":12}"""), emptyList()).time)
        // timeEnd valid → kept; earlier than time / invalid / null → default (time + 9, capped 23:59).
        assertEquals("09:30", normalizeCheckinSchedule(obj("""{"time":"08:05","timeEnd":"9:30"}"""), emptyList()).timeEnd)
        assertEquals("10:09", normalizeCheckinSchedule(obj("""{"time":"10:00","timeEnd":"09:00"}"""), emptyList()).timeEnd)
        assertEquals("10:09", normalizeCheckinSchedule(obj("""{"time":"10:00","timeEnd":"bad"}"""), emptyList()).timeEnd)
        assertEquals("10:09", normalizeCheckinSchedule(obj("""{"time":"10:00","timeEnd":null}"""), emptyList()).timeEnd)
        assertEquals("23:59", normalizeCheckinSchedule(obj("""{"time":"23:55"}"""), emptyList()).timeEnd)
        assertEquals("00:00", normalizeCheckinSchedule(obj("""{"time":"00:00","timeEnd":"00:00"}"""), emptyList()).timeEnd)

        // id / label / enabled strictness.
        assertEquals("default", normalizeCheckinSchedule(obj("""{"id":""}"""), emptyList()).id)
        assertEquals("default", normalizeCheckinSchedule(obj("""{"id":7}"""), emptyList()).id)
        assertEquals("morning", normalizeCheckinSchedule(obj("""{"id":"morning"}"""), emptyList()).id)
        assertEquals("", normalizeCheckinSchedule(obj("""{"label":5}"""), emptyList()).label)
        assertFalse(normalizeCheckinSchedule(obj("""{"enabled":"true"}"""), emptyList()).enabled)
        assertTrue(normalizeCheckinSchedule(obj("""{"enabled":true}"""), emptyList()).enabled)
    }

    @Test
    fun normalize_schedule_full_entry() {
        val known = listOf("glm", "qoder", "qoder-intl", "kimi")
        val raw = obj(
            """{
              "id":"morning","label":"晨间","enabled":true,"time":"8:5","timeEnd":"9:30",
              "providers":["glm","qoder","kimi-unloaded"],
              "providerTimes":{"glm":"08:10","kimi-unloaded":"8:20","qoder":"","kimi":"bad","other":"09:00"},
              "retryTime":"  ",
              "retryGapMinutes":500,"retryLimit":-3,
              "lastFiredDate":"2026-12-18",
              "lastFiredProviders":{"glm":"2026-12-18","x":""},
              "lastRetriedProviders":{"glm":5,"qoder":"2026-12-18"},
              "accountPlan":{"date":"2026-12-18","accounts":{
                "a":{"provider":"glm","at":100,"attemptedAt":200},
                "bad1":{"provider":"glm"},
                "bad2":{"at":5},
                "bad3":"x"
              },"windows":{"glm":[10,20],"bad":[1],"bad2":["a","b"]}},
              "lastResult":{"ok":true}
            }""",
        )
        val schedule = normalizeCheckinSchedule(
            raw,
            known = known,
            defaultDaily = listOf("glm"),
            isPreservedUnloadedTarget = { it == "kimi-unloaded" },
        )
        assertEquals("morning", schedule.id)
        assertEquals("晨间", schedule.label)
        assertTrue(schedule.enabled)
        assertEquals("08:05", schedule.time)
        assertEquals("09:30", schedule.timeEnd)
        // known order first (glm, qoder), preserved unloaded appended, qoder-intl auto-inserted after qoder.
        assertEquals(listOf("glm", "qoder", "qoder-intl", "kimi-unloaded"), schedule.providers)
        assertEquals(
            mapOf("glm" to "08:10", "qoder" to "", "kimi-unloaded" to "08:20"),
            schedule.providerTimes,
        )
        assertEquals("", schedule.retryTime) // blank string → retry off
        assertEquals(120L, schedule.retryGapMinutes)
        assertEquals(0L, schedule.retryLimit)
        assertEquals("2026-12-18", schedule.lastFiredDate)
        assertEquals(mapOf("glm" to "2026-12-18"), schedule.lastFiredProviders)
        assertEquals(mapOf("qoder" to "2026-12-18"), schedule.lastRetriedProviders)
        assertEquals(
            AccountPlan(
                date = "2026-12-18",
                accounts = mapOf("a" to PlannedAccount(provider = "glm", at = 100, attemptedAt = 200)),
                windows = mapOf("glm" to listOf(10, 20)),
            ),
            schedule.accountPlan,
        )
        assertEquals(obj("""{"ok":true}"""), schedule.lastResult)

        // Non-object lastResult is dropped.
        assertNull(normalizeCheckinSchedule(obj("""{"lastResult":[1,2]}"""), emptyList()).lastResult)
        assertNull(normalizeCheckinSchedule(obj("""{"lastResult":"x"}"""), emptyList()).lastResult)
    }

    @Test
    fun normalize_targets_order_fallback_preservation_and_qoder_intl_rule() {
        val known = listOf("glm", "qoder", "qoder-intl", "kimi")
        val defaultDaily = listOf("glm", "kimi")
        val preserved: (String) -> Boolean = { it == "unloaded-p" }

        // known order wins over submitted order; qoder-intl auto-inserted right after qoder.
        assertEquals(
            listOf("qoder", "qoder-intl", "kimi"),
            normalizeCheckinScheduleTargets(JsonArray(listOf(JsonPrimitive("kimi"), JsonPrimitive("qoder"))), known, defaultDaily, preserved),
        )
        // Explicit qoder-intl → no duplicate insertion.
        assertEquals(
            listOf("qoder", "qoder-intl", "kimi"),
            normalizeCheckinScheduleTargets(
                JsonArray(listOf(JsonPrimitive("qoder"), JsonPrimitive("qoder-intl"), JsonPrimitive("kimi"))),
                known,
                defaultDaily,
                preserved,
            ),
        )
        // Unknown, non-preserved items are dropped; preserved items are appended in list order.
        assertEquals(
            listOf("glm", "unloaded-p"),
            normalizeCheckinScheduleTargets(JsonArray(listOf(JsonPrimitive("unloaded-p"), JsonPrimitive("glm"), JsonPrimitive("nope"))), known, defaultDaily, preserved),
        )
        // Preserved off by default → unknown items dropped.
        assertEquals(
            listOf("glm"),
            normalizeCheckinScheduleTargets(JsonArray(listOf(JsonPrimitive("unloaded-p"), JsonPrimitive("glm"))), known, defaultDaily),
        )
        // Empty array / missing / non-array → defaultDaily.
        assertEquals(defaultDaily, normalizeCheckinScheduleTargets(JsonArray(emptyList()), known, defaultDaily, preserved))
        assertEquals(defaultDaily, normalizeCheckinScheduleTargets(null, known, defaultDaily, preserved))
        assertEquals(defaultDaily, normalizeCheckinScheduleTargets(JsonPrimitive("qoder"), known, defaultDaily, preserved))
        // defaultDaily as-is (no qoder → no qoder-intl insertion even when known has it).
        assertEquals(defaultDaily, normalizeCheckinScheduleTargets(obj("""{"providers":[]}""")["providers"], known, defaultDaily, preserved))
        // Without qoder-intl in known there is no auto insertion.
        assertEquals(
            listOf("qoder", "kimi"),
            normalizeCheckinScheduleTargets(JsonArray(listOf(JsonPrimitive("qoder"), JsonPrimitive("kimi"))), listOf("qoder", "kimi"), emptyList(), preserved),
        )
        // Duplicates in the submitted list collapse; non-string items are ignored.
        assertEquals(
            listOf("glm", "kimi"),
            normalizeCheckinScheduleTargets(
                JsonArray(listOf(JsonPrimitive("kimi"), JsonPrimitive("kimi"), JsonPrimitive("glm"), JsonPrimitive(5), JsonNull)),
                known,
                defaultDaily,
                preserved,
            ),
        )
    }

    @Test
    fun account_plan_json_is_tolerant_and_round_trips() {
        assertEquals(AccountPlan(), accountPlanFromJson(null))
        assertEquals(AccountPlan(), accountPlanFromJson(JsonPrimitive("x")))
        assertEquals(AccountPlan(), accountPlanFromJson(obj("""{}""")))

        val parsed = accountPlanFromJson(
            obj(
                """{
                  "date":"2026-12-18",
                  "accounts":{
                    "a":{"provider":"qoder","at":100},
                    "b":{"provider":"qoder","at":200,"attemptedAt":300,"completedAt":400},
                    "c":{"provider":"qoder","at":"100"},
                    "d":{"provider":5,"at":100},
                    "e":"x"
                  },
                  "windows":{"qoder":[10,20],"pair3":[1,2,3],"short":[1],"str":["a","b"]}
                }""",
            ),
        )
        assertEquals("2026-12-18", parsed.date)
        assertEquals(
            mapOf(
                "a" to PlannedAccount(provider = "qoder", at = 100),
                "b" to PlannedAccount(provider = "qoder", at = 200, attemptedAt = 300, completedAt = 400),
            ),
            parsed.accounts,
        )
        assertEquals(mapOf("qoder" to listOf(10L, 20L), "pair3" to listOf(1L, 2L)), parsed.windows)

        // Non-string date / non-object shape → defaults.
        assertEquals(AccountPlan(), accountPlanFromJson(obj("""{"date":5}""")))

        // Round-trip through kotlinx.serialization gives the same camelCase JSON shape.
        val plan = AccountPlan(
            date = "2026-12-18",
            accounts = mapOf(
                "a" to PlannedAccount(provider = "qoder", at = 100, attemptedAt = 300, completedAt = 400),
                "campaign:b" to PlannedAccount(provider = "campaign:kimi", at = 50),
            ),
            windows = mapOf("qoder" to listOf(10L, 20L)),
        )
        val encoded = accountPlanToJson(plan)
        val encodedObj = encoded as JsonObject
        assertEquals("2026-12-18", encodedObj.getValue("date").jsonPrimitive.content)
        val accountJson = encodedObj.getValue("accounts") as JsonObject
        val first = accountJson.getValue("a") as JsonObject
        assertEquals("qoder", first.getValue("provider").jsonPrimitive.content)
        assertEquals(100L, first.getValue("at").jsonPrimitive.content.toLong())
        assertEquals(300L, first.getValue("attemptedAt").jsonPrimitive.content.toLong())
        assertEquals(400L, first.getValue("completedAt").jsonPrimitive.content.toLong())
        // windows serialize as [start, end] arrays like the upstream tuple.
        assertEquals("""[10,20]""", encodedObj.getValue("windows").let { (it as JsonObject).getValue("qoder") }.toString())
        assertEquals(plan, accountPlanFromJson(encoded))
    }
}