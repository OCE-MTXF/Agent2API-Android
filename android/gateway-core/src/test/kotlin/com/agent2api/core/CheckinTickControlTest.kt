package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 纯逻辑对照测试：每条断言对应上游 v3.7.6 `auto_checkin/scheduler.rs` / `auto_checkin/state.rs`
 * 的一条语义。输入全部预计算，不触网、不读库、不依赖 T2 `CheckinSchedules.kt` / T3 `AutoCheckinRules.kt`。
 */
class CheckinTickControlTest {

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    // ---------- 常量 ----------

    @Test
    fun tickConstantsMatchUpstream() {
        assertEquals(30_000L, TICK_MS) // auto_checkin::TICK_MS
        assertEquals(250L, TICK_MIN_DELAY_MS) // schedule(): clamp(250, TICK_MS)
        assertEquals("00:01", CHECKIN_DEFAULT_TIME)
        assertEquals("00:10", CHECKIN_DEFAULT_RETRY_TIME)
        assertEquals("default", CHECKIN_DEFAULT_SCHEDULE_ID)
        assertEquals("schedule", CHECKIN_SOURCE_SCHEDULE)
        assertEquals("makeup", CHECKIN_SOURCE_MAKEUP)
    }

    @Test
    fun compatDefaultsMatchUpstreamFallback() {
        val d = CheckinCompatDefaults.INSTANCE
        assertEquals("default", d.id)
        assertEquals("", d.label)
        assertFalse(d.enabled)
        assertEquals("00:01", d.time)
        assertEquals("00:10", d.timeEnd)
        assertEquals("00:10", d.retryTime)
        assertEquals(10, d.retryGapMinutes)
        assertEquals(3, d.retryLimit)
        assertEquals(d, CheckinCompatDefaults())
    }

    // ---------- decideTick：总开关 / 启用状态 / 优先级 / 顺序 ----------

    @Test
    fun masterOffProducesNoDecisionEvenWhenEverythingDue() {
        val input = TickScheduleInput(
            id = "default",
            enabled = true,
            displayLabel = "早间",
            plannedDueAccountIds = listOf("acc-1"),
            windowRetryDue = true,
        )
        assertTrue(decideTick(false, listOf(input), mapOf("default" to listOf("qoder"))).isEmpty())
    }

    @Test
    fun masterOnWithNoSchedulesProducesNoDecision() {
        assertTrue(decideTick(true, emptyList()).isEmpty())
    }

    @Test
    fun disabledScheduleIsSkipped() {
        val input = TickScheduleInput(
            id = "off",
            enabled = false,
            plannedDueAccountIds = listOf("acc-1"),
            windowRetryDue = true,
        )
        assertTrue(decideTick(true, listOf(input), mapOf("off" to listOf("qoder"))).isEmpty())
    }

    @Test
    fun plannedDueBeatsWindowRetryAndMakeup() {
        val input = TickScheduleInput(
            id = "s1",
            displayLabel = "早间",
            plannedDueAccountIds = listOf("acc-2", "acc-1"),
            windowRetryDue = true,
        )
        val decision = decideTick(true, listOf(input), mapOf("s1" to listOf("qoder"))).single()
        assertTrue(decision is TickDecision.PlannedFire)
        decision as TickDecision.PlannedFire
        assertEquals("s1", decision.scheduleId)
        assertEquals(listOf("acc-2", "acc-1"), decision.accountIds) // account_plan.due 顺序保留
        assertEquals("schedule", decision.source)
        assertEquals("", decision.reason)
    }

    @Test
    fun windowRetryBeatsMakeupWhenNoPlannedAccountDue() {
        val input = TickScheduleInput(
            id = "s1",
            displayLabel = "早间",
            plannedDueAccountIds = emptyList(),
            windowRetryDue = true,
        )
        val decision = decideTick(true, listOf(input), mapOf("s1" to listOf("qoder"))).single()
        assertEquals(TickDecision.WindowRetry("s1", "窗口重试（早间）"), decision)
        assertEquals("schedule", decision.source)
    }

    @Test
    fun makeupRunsOnlyWhenPlannedAndWindowRetryAreQuiet() {
        val input = TickScheduleInput(id = "s1", displayLabel = "早间")
        val decision = decideTick(true, listOf(input), mapOf("s1" to listOf("qoder", "codearts"))).single()
        assertEquals(TickDecision.Makeup("s1", listOf("qoder", "codearts"), "补签（早间）"), decision)
        assertEquals("makeup", decision.source) // 记录页「定时补签」筛选依赖 source=makeup
    }

    @Test
    fun idleScheduleProducesNoDecision() {
        val input = TickScheduleInput(id = "s1", displayLabel = "早间")
        assertTrue(decideTick(true, listOf(input), mapOf("s1" to emptyList())).isEmpty())
    }

    @Test
    fun tickPreservesInputOrderAndEachScheduleTakesOneBranch() {
        val a = TickScheduleInput(id = "a", displayLabel = "A")
        val b = TickScheduleInput(id = "b", displayLabel = "B", plannedDueAccountIds = listOf("acc-9"))
        val c = TickScheduleInput(id = "c", displayLabel = "C", windowRetryDue = true)
        val d = TickScheduleInput(id = "d", displayLabel = "D", enabled = false)
        val e = TickScheduleInput(id = "e", displayLabel = "E")
        val decisions = decideTick(
            masterEnabled = true,
            schedules = listOf(a, b, c, d, e),
            makeupDueProviders = mapOf("a" to listOf("qoder"), "d" to listOf("qoder"), "e" to listOf("qoder")),
        )
        assertEquals(
            listOf(
                TickDecision.Makeup("a", listOf("qoder"), "补签（A）"),
                TickDecision.PlannedFire("b", listOf("acc-9")),
                TickDecision.WindowRetry("c", "窗口重试（C）"),
                TickDecision.Makeup("e", listOf("qoder"), "补签（E）"),
            ),
            decisions,
        )
    }

    @Test
    fun makeupIsPerScheduleKeyNotGlobal() {
        val s1 = TickScheduleInput(id = "s1", displayLabel = "一")
        val s2 = TickScheduleInput(id = "s2", displayLabel = "二")
        val decisions = decideTick(true, listOf(s1, s2), mapOf("s1" to listOf("qoder")))
        assertEquals(listOf(TickDecision.Makeup("s1", listOf("qoder"), "补签（一）")), decisions)
    }

    @Test
    fun reasonStringsMatchUpstreamFormat() {
        assertEquals("窗口重试（早间）", windowRetryReason("早间"))
        assertEquals("补签（00:01）", makeupReason("00:01")) // display_label 已在调用方回退到 time
        assertEquals("窗口重试（）", windowRetryReason(""))
    }

    // ---------- plannedFireReason：滚动窗口 vs 区间随机 ----------

    @Test
    fun plannedFireReasonIsRollingWhenPlannedAtExceedsWindowEnd() {
        val reason = plannedFireReason(
            displayLabel = "早间",
            plannedAtMs = 1_000L,
            windowEndMs = 500L,
            effectiveTime = "00:01",
            effectiveEnd = "00:10",
        )
        assertEquals("滚动窗口签到（早间）", reason)
    }

    @Test
    fun plannedFireReasonIsRandomWindowWhenAtOrBeforeWindowEnd() {
        val atEdge = plannedFireReason("早间", 500L, 500L, "00:01", "00:10")
        assertEquals("区间随机签到（早间 · 00:01–00:10）", atEdge)
        val inside = plannedFireReason("早间", 100L, 500L, "00:01", "00:10")
        assertEquals("区间随机签到（早间 · 00:01–00:10）", inside)
    }

    @Test
    fun plannedFireReasonMissingWindowEndFallsBackToRandom() {
        val reason = plannedFireReason("早间", Long.MAX_VALUE - 1, null, "00:01", "00:10")
        assertEquals("区间随机签到（早间 · 00:01–00:10）", reason)
    }

    @Test
    fun plannedFireReasonUsesPerProviderEffectiveTimes() {
        val reason = plannedFireReason("早间", 200L, 900L, "10:01", "10:10")
        assertEquals("区间随机签到（早间 · 10:01–10:10）", reason)
    }

    // ---------- nextTickDelayMs：睡眠延时 ----------

    @Test
    fun nextTickDelayUsesEarliestPlanNextAt() {
        val schedules = listOf(
            TickScheduleInput(id = "a", planNextAtMs = 13_000L),
            TickScheduleInput(id = "b", planNextAtMs = 4_500L),
            TickScheduleInput(id = "c", planNextAtMs = 9_000L),
        )
        // 最早到点是 b 的 4_500，而睡眠延时是 (at - now).clamp(250, 30_000)：4_500 - 1_000 = 3_500。
        assertEquals(3_500L, nextTickDelayMs(true, 1_000L, schedules))
    }

    @Test
    fun nextTickDelayClampsTo250ForNowOrPast() {
        assertEquals(250L, nextTickDelayMs(true, 1_000L, listOf(TickScheduleInput("a", planNextAtMs = 1_000L))))
        assertEquals(250L, nextTickDelayMs(true, 1_000L, listOf(TickScheduleInput("a", planNextAtMs = 1L))))
        assertEquals(250L, nextTickDelayMs(true, 1_000L, listOf(TickScheduleInput("a", planNextAtMs = -5_000L))))
    }

    @Test
    fun nextTickDelayClampsTo30SecondsForFarFuture() {
        assertEquals(30_000L, nextTickDelayMs(true, 1_000L, listOf(TickScheduleInput("a", planNextAtMs = 100_000L))))
    }

    @Test
    fun nextTickDelayBoundaries() {
        assertEquals(250L, nextTickDelayMs(true, 1_000L, listOf(TickScheduleInput("a", planNextAtMs = 1_249L))))
        assertEquals(250L, nextTickDelayMs(true, 1_000L, listOf(TickScheduleInput("a", planNextAtMs = 1_250L))))
        assertEquals(30_000L, nextTickDelayMs(true, 1_000L, listOf(TickScheduleInput("a", planNextAtMs = 31_000L))))
        assertEquals(30_000L, nextTickDelayMs(true, 1_000L, listOf(TickScheduleInput("a", planNextAtMs = 31_001L))))
    }

    @Test
    fun nextTickDelayIgnoresDisabledAndEntriesWithoutPlanNextAt() {
        val schedules = listOf(
            TickScheduleInput(id = "off", enabled = false, planNextAtMs = 2_000L),
            TickScheduleInput(id = "none", planNextAtMs = null),
        )
        assertEquals(30_000L, nextTickDelayMs(true, 1_000L, schedules))
    }

    @Test
    fun nextTickDelayWithoutCandidatesIs30Seconds() {
        assertEquals(30_000L, nextTickDelayMs(true, 1_000L, emptyList()))
    }

    @Test
    fun nextTickDelayMasterOffIs30SecondsEvenWithPlans() {
        val schedules = listOf(TickScheduleInput("a", planNextAtMs = 1_500L))
        assertEquals(30_000L, nextTickDelayMs(false, 1_000L, schedules))
    }

    @Test
    fun scheduleLoopDelayOnlyUsesAccountPlanNextAtNotRetryOrWindowNextRun() {
        // schedule(): filter_map(|s| s.account_plan.next_at())，不看 retry::next_at / times::next_run_at。
        val schedules = listOf(
            TickScheduleInput(
                id = "a",
                planNextAtMs = null,
                retryNextAtMs = 2_000L,
                scheduleNextRunAtMs = 3_000L,
            ),
        )
        assertEquals(30_000L, nextTickDelayMs(true, 1_000L, schedules))
    }

    // ---------- nextRunAtForEntry / aggregateNextRunAt ----------

    @Test
    fun entryNextRunAtRequiresMasterAndEnabled() {
        assertNull(nextRunAtForEntry(false, true, 10, 100L, 500L))
        assertNull(nextRunAtForEntry(true, false, 10, 100L, 500L))
        assertNull(nextRunAtForEntry(false, false, 10, 100L, 500L))
        assertEquals(100L, nextRunAtForEntry(true, true, 10, 100L, 500L))
    }

    @Test
    fun entryNextRunAtPicksEarlierOfRetryAndSchedule() {
        assertEquals(100L, nextRunAtForEntry(true, true, 10, 100L, 500L))
        assertEquals(500L, nextRunAtForEntry(true, true, 10, 900L, 500L))
        assertEquals(400L, nextRunAtForEntry(true, true, 10, 400L, 400L))
    }

    @Test
    fun entryNextRunAtIgnoresRetryWhenGapNotPositive() {
        assertEquals(500L, nextRunAtForEntry(true, true, 0, 100L, 500L))
        assertEquals(500L, nextRunAtForEntry(true, true, -1, 100L, 500L))
    }

    @Test
    fun entryNextRunAtUsesWhicheverCandidateExists() {
        assertEquals(500L, nextRunAtForEntry(true, true, 10, null, 500L))
        assertEquals(100L, nextRunAtForEntry(true, true, 10, 100L, null))
        assertNull(nextRunAtForEntry(true, true, 10, null, null))
    }

    @Test
    fun entryNextRunAtDoesNotGateOnRetryLimit() {
        // state.rs: `if schedule.retry_gap_minutes > 0 { retry::next_at(schedule.last_result.as_ref(), &today, schedule.retry_limit) }`
        // 只有 gap 门槛在状态投影里；retry_limit 为 0 时 retry::next_at 自身返回 None，而这里预算是非空 100。
        val schedule = TickScheduleInput(
            id = "s1",
            retryGapMinutes = 10,
            retryLimit = 0,
            retryNextAtMs = 100L,
            scheduleNextRunAtMs = 500L,
        )
        assertEquals(100L, nextRunAtForEntry(true, true, schedule.retryGapMinutes, schedule.retryNextAtMs, schedule.scheduleNextRunAtMs))
    }

    @Test
    fun aggregateNextRunAtIsMinOfNonNullEntriesOnlyWhenMasterOn() {
        assertEquals(50L, aggregateNextRunAt(true, listOf(null, 100L, 50L)))
        assertEquals(300L, aggregateNextRunAt(true, listOf(null, 300L)))
        assertNull(aggregateNextRunAt(true, listOf(null, null)))
        assertNull(aggregateNextRunAt(true, emptyList()))
        assertNull(aggregateNextRunAt(false, listOf(100L, 50L)))
    }

    // ---------- retryCountForEntry ----------

    @Test
    fun retryCountCountsRetryAccountsOnlyWhenDateIsToday() {
        val last = json("""{"date":"2026-12-27","retryAccounts":{"acc-1":1798330000000,"acc-2":1798330600000}}""")
        assertEquals(2, retryCountForEntry(last, "2026-12-27", 10, 3))
        assertEquals(0, retryCountForEntry(last, "2026-12-28", 10, 3))
    }

    @Test
    fun retryCountZeroWhenGapOrLimitNotPositive() {
        val last = json("""{"date":"2026-12-27","retryAccounts":{"acc-1":1,"acc-2":2}}""")
        assertEquals(0, retryCountForEntry(last, "2026-12-27", 0, 3))
        assertEquals(0, retryCountForEntry(last, "2026-12-27", -1, 3))
        assertEquals(0, retryCountForEntry(last, "2026-12-27", 10, 0))
        assertEquals(0, retryCountForEntry(last, "2026-12-27", 10, -1))
    }

    @Test
    fun retryCountZeroWhenLastResultMissingOrMalformed() {
        assertEquals(0, retryCountForEntry(null, "2026-12-27", 10, 3))
        assertEquals(0, retryCountForEntry(json("""{}"""), "2026-12-27", 10, 3))
        assertEquals(0, retryCountForEntry(json("""{"date":"2026-12-27"}"""), "2026-12-27", 10, 3))
        assertEquals(0, retryCountForEntry(json("""{"date":"2026-12-27","retryAccounts":[1,2]}"""), "2026-12-27", 10, 3))
        assertEquals(0, retryCountForEntry(json("""{"date":20261227,"retryAccounts":{"a":1}}"""), "20261227", 10, 3))
        assertEquals(0, retryCountForEntry(json("""{"date":"2026-12-27","retryAccounts":{}}"""), "2026-12-27", 10, 3))
        assertEquals(1, retryCountForEntry(json("""{"date":"2026-12-27","retryAccounts":{"a":1}}"""), "2026-12-27", 1, 1))
    }

    // ---------- 状态投影 ----------

    @Test
    fun entryViewFiredTodayIsPendingEmpty() {
        val pending = TickScheduleInput(
            id = "s1",
            enabled = true,
            pendingProviders = listOf("qoder", "codearts"),
            retryGapMinutes = 10,
            retryLimit = 3,
            retryNextAtMs = 100L,
            scheduleNextRunAtMs = 500L,
            retryExhaustedAccountIds = listOf("acc-3"),
        )
        val last = json("""{"date":"2026-12-27","retryAccounts":{"acc-1":1}}""")
        val view = buildScheduleTickView(pending, masterEnabled = true, today = "2026-12-27", lastResult = last)
        assertEquals(ScheduleTickView("s1", listOf("qoder", "codearts"), false, 100L, 1, listOf("acc-3")), view)

        val done = buildScheduleTickView(
            pending.copy(pendingProviders = emptyList()),
            masterEnabled = true,
            today = "2026-12-27",
            lastResult = last,
        )
        assertTrue(done.firedToday)
        assertTrue(done.pendingProviders.isEmpty())
    }

    @Test
    fun entryViewNextRunAtIsNullWhenMasterOffEvenIfFiredToday() {
        val input = TickScheduleInput(id = "s1", enabled = true, retryNextAtMs = 100L, scheduleNextRunAtMs = 500L)
        val view = buildScheduleTickView(input, masterEnabled = false, today = "2026-12-27", lastResult = null)
        assertNull(view.nextRunAtMs)
        assertTrue(view.firedToday) // pending 为空即今天「跑过了」（包括本来就没有待跑家）
        assertEquals(0, view.retryCount)
    }

    @Test
    fun providerFiredTodayChecksMembership() {
        assertFalse(providerFiredToday("qoder", listOf("qoder", "codearts")))
        assertTrue(providerFiredToday("qoder", listOf("codearts")))
        assertTrue(providerFiredToday("qoder", emptyList()))
    }

    @Test
    fun compatDefaultIdPrefersExplicitDefaultEvenIfNotFirst() {
        assertEquals("default", defaultCompatScheduleId(listOf("night", "default", "morning")))
        assertEquals("default", compatDefaultId(listOf("night", "default", "morning")))
        assertEquals("morning", defaultCompatScheduleId(listOf("morning", "night")))
    }

    @Test
    fun compatDefaultIdFallsBackToFirstOrSynthesizedDefault() {
        assertNull(defaultCompatScheduleId(emptyList()))
        assertEquals("default", compatDefaultId(emptyList())) // 删光时投影到 fallback 条目
    }

    // ---------- 场景：08:00 看一条 00:01 的条目，Qoder（10:01）是在等窗口而不是卡住 ----------

    @Test
    fun morningEightOclockQoderAtTenOhOneIsPendingWaitingWindowNotRetry() {
        // 08:00 时：qoder 内置专属时刻 10:01 未到；codearts 00:01 已过且已签完。
        // planned_schedules 预算结果：没有到点账号、没有窗口重试、没有补签；pending 仍含 qoder。
        val schedule = TickScheduleInput(
            id = "default",
            enabled = true,
            displayLabel = "早间",
            retryGapMinutes = 10,
            retryLimit = 3,
            plannedDueAccountIds = emptyList(),
            windowRetryDue = false,
            retryNextAtMs = null,
            scheduleNextRunAtMs = 10_010L + 1_793_000_000_000L,
            retryExhaustedAccountIds = emptyList(),
            pendingProviders = listOf("qoder"),
        )
        val decisions = decideTick(true, listOf(schedule), emptyMap())
        assertTrue(decisions.isEmpty())
        val view = buildScheduleTickView(schedule, true, "2026-12-28", json("""{"date":"2026-12-28"}"""))
        assertFalse(view.firedToday)
        assertEquals(listOf("qoder"), view.pendingProviders)
        assertEquals(schedule.scheduleNextRunAtMs, view.nextRunAtMs)
        assertEquals(0, view.retryCount)
    }
}
