package com.agent2api.core

import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 周期时段调度测试：移植上游 v3.7.6 `core/limiter/schedule.rs` 的
 * `mod tests`（周内高峰期、跨零点允许模式、校验）并补充边界与夏令时（DST）用例。
 *
 * 时间一律用固定时刻构造（+08:00 或 UTC），并通过 `evaluate`/`nextTransitionMs`
 * 注入 `nowMs`，不依赖系统时钟。
 */
class LimiterScheduleTest {

    private fun atMs(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        LocalDateTime.of(year, month, day, hour, minute)
            .toInstant(ZoneOffset.ofHours(8))
            .toEpochMilli()

    private fun utcMs(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        LocalDateTime.of(year, month, day, hour, minute)
            .toInstant(ZoneOffset.UTC)
            .toEpochMilli()

    /** 上游测试 1：工作日上午/下午两段排除，命中窗口与边界处的下次切换。 */
    @Test
    fun weekdayPeakExcludeHitsAtExactBoundaryAndRecovers() {
        val schedule = TimeSchedule(
            mode = TimeScheduleMode.EXCLUDE,
            days = listOf(1, 2, 3, 4, 5),
            ranges = listOf(TimeRange("09:00", "12:00"), TimeRange("14:00", "18:00")),
            utcOffsetMinutes = 480,
        )

        val mondayMorning = evaluateOrFail(schedule, atMs(2026, 12, 14, 10, 30))
        assertTrue(mondayMorning.hit)
        assertEquals(atMs(2026, 12, 14, 12, 0), mondayMorning.nextTransitionMs)
        assertTrue(mondayMorning.reason.contains("12:00 恢复"))

        val mondayNoon = evaluateOrFail(schedule, atMs(2026, 12, 14, 12, 0))
        assertFalse(mondayNoon.hit)
        assertEquals(atMs(2026, 12, 14, 14, 0), mondayNoon.nextTransitionMs)

        val saturday = evaluateOrFail(schedule, atMs(2026, 12, 19, 10, 30))
        assertFalse(saturday.hit)
        assertEquals(atMs(2026, 12, 21, 9, 0), saturday.nextTransitionMs)
        assertTrue(saturday.reason.contains("周一 09:00"))

        // 周一 09:00 边界：命中；下一处切换是 12:00。
        val mondayOpen = evaluateOrFail(schedule, atMs(2026, 12, 14, 9, 0))
        assertTrue(mondayOpen.hit)
        assertEquals(atMs(2026, 12, 14, 12, 0), mondayOpen.nextTransitionMs)
    }

    /** 上游测试 2：跨零点 22:00–06:00 的允许模式（区间外触发限制）。 */
    @Test
    fun crossMidnightAllowModeWrapsAcrossMidnight() {
        val schedule = TimeSchedule(
            mode = TimeScheduleMode.ALLOW,
            days = emptyList(),
            ranges = listOf(TimeRange("22:00", "06:00")),
            utcOffsetMinutes = 480,
        )

        val lateNight = evaluateOrFail(schedule, atMs(2026, 12, 14, 23, 30))
        assertFalse(lateNight.hit)
        assertEquals(atMs(2026, 12, 15, 6, 0), lateNight.nextTransitionMs)

        val earlyMorning = evaluateOrFail(schedule, atMs(2026, 12, 15, 3, 15))
        assertFalse(earlyMorning.hit)
        assertEquals(atMs(2026, 12, 15, 6, 0), earlyMorning.nextTransitionMs)

        val afternoon = evaluateOrFail(schedule, atMs(2026, 12, 15, 15, 0))
        assertTrue(afternoon.hit)
        assertEquals(atMs(2026, 12, 15, 22, 0), afternoon.nextTransitionMs)
    }

    /** 上游测试 3：校验规则 + 规范化副本（排序去重星期、重写时间格式）。 */
    @Test
    fun validationNormalizesDaysRangesAndRejectsInvalidInput() {
        val schedule = TimeSchedule(
            mode = TimeScheduleMode.EXCLUDE,
            days = listOf(5, 1, 5, 3),
            ranges = listOf(TimeRange("09:00", "12:00")),
            utcOffsetMinutes = null,
        )
        val valid = LimiterSchedule.validateSchedule(schedule) as ScheduleValidation.Valid
        assertEquals(listOf(1, 3, 5), valid.schedule.days)

        val sameBoundary = LimiterSchedule.validateSchedule(
            schedule.copy(ranges = listOf(TimeRange("09:00", "09:00"))),
        ) as ScheduleValidation.Invalid
        assertEquals("时间区间的开始与结束时刻不能相同", sameBoundary.error)

        val badDay = LimiterSchedule.validateSchedule(schedule.copy(days = listOf(8))) as ScheduleValidation.Invalid
        assertEquals("星期选择必须是周一至周日（1~7）", badDay.error)

        val noRanges = LimiterSchedule.validateSchedule(schedule.copy(ranges = emptyList())) as ScheduleValidation.Invalid
        assertEquals("每个时段条件需设置 1~12 个时间区间", noRanges.error)

        val tooMany = schedule.copy(
            ranges = List(LimiterSchedule.MAX_RANGES + 1) { TimeRange("09:00", "10:00") },
        )
        val tooManyResult = LimiterSchedule.validateSchedule(tooMany) as ScheduleValidation.Invalid
        assertEquals("每个时段条件需设置 1~12 个时间区间", tooManyResult.error)

        val startAt24 = LimiterSchedule.validateSchedule(
            schedule.copy(ranges = listOf(TimeRange("24:00", "09:00"))),
        ) as ScheduleValidation.Invalid
        assertEquals("开始时间格式无效，请使用 HH:MM（00:00~23:59）", startAt24.error)

        val endPast24 = LimiterSchedule.validateSchedule(
            schedule.copy(ranges = listOf(TimeRange("09:00", "24:01"))),
        ) as ScheduleValidation.Invalid
        assertEquals("结束时间格式无效，请使用 HH:MM（00:00~24:00）", endPast24.error)

        val offsetTooLarge = LimiterSchedule.validateSchedule(
            schedule.copy(utcOffsetMinutes = 841),
        ) as ScheduleValidation.Invalid
        assertEquals("时段时区偏移无效", offsetTooLarge.error)

        // 规范化：允许 "+9:30" 这种 Rust u16 可解析写法，输出统一为 "09:30"；24:00 保留。
        val rewritten = LimiterSchedule.validateSchedule(
            schedule.copy(days = listOf(7), ranges = listOf(TimeRange("+9:30", "24:00"))),
        ) as ScheduleValidation.Valid
        assertEquals(listOf(TimeRange("09:30", "24:00")), rewritten.schedule.ranges)
        assertEquals(listOf(7), rewritten.schedule.days)

        // 边界：-720 与 840 合法。
        assertTrue(
            LimiterSchedule.validateSchedule(schedule.copy(utcOffsetMinutes = -720)) is ScheduleValidation.Valid,
        )
        assertTrue(
            LimiterSchedule.validateSchedule(schedule.copy(utcOffsetMinutes = 840)) is ScheduleValidation.Valid,
        )
    }

    @Test
    fun parseHhmmAcceptsUpstreamBounds() {
        assertEquals(0, LimiterSchedule.parseHhmm("00:00", false)!!.toInt())
        assertEquals(1439, LimiterSchedule.parseHhmm("23:59", true)!!.toInt())
        assertEquals(1440, LimiterSchedule.parseHhmm("24:00", true)!!.toInt())
        assertNull(LimiterSchedule.parseHhmm("24:00", false))
        assertNull(LimiterSchedule.parseHhmm("24:01", true))
        assertEquals(570, LimiterSchedule.parseHhmm("+9:30", false)!!.toInt())
        assertEquals(570, LimiterSchedule.parseHhmm(" 09:30 ", true)!!.toInt())
        assertEquals(0, LimiterSchedule.parseHhmm("+0:00", false)!!.toInt())

        assertNull(LimiterSchedule.parseHhmm("9:30", false))
        assertNull(LimiterSchedule.parseHhmm("09:3", false))
        assertNull(LimiterSchedule.parseHhmm("09:60", false))
        assertNull(LimiterSchedule.parseHhmm("09:00:00", false))
        assertNull(LimiterSchedule.parseHhmm("", false))
        assertNull(LimiterSchedule.parseHhmm(":", false))
        assertNull(LimiterSchedule.parseHhmm("ab:cd", false))
        assertNull(LimiterSchedule.parseHhmm(null, false))
    }

    /** 全周恒定：位图全真/全假时无下一次切换，reason 退化为「全时段」文案。 */
    @Test
    fun constantWeekHasNoNextTransition() {
        val fullDay = TimeRange("00:00", "24:00")
        val excludeAll = TimeSchedule(
            mode = TimeScheduleMode.EXCLUDE,
            days = (1..7).toList(),
            ranges = listOf(fullDay),
            utcOffsetMinutes = 0,
        )
        val now = atMs(2026, 12, 14, 10, 30)
        val blocked = evaluateOrFail(excludeAll, now)
        assertTrue(blocked.hit)
        assertEquals(0L, blocked.nextTransitionMs)
        assertEquals("当前处于全时段限制", blocked.reason)
        assertNull(LimiterSchedule.nextTransitionMs(excludeAll, now))

        val allowAll = excludeAll.copy(mode = TimeScheduleMode.ALLOW)
        val free = evaluateOrFail(allowAll, now)
        assertFalse(free.hit)
        assertEquals(0L, free.nextTransitionMs)
        assertEquals("当前全时段可用", free.reason)
        assertNull(LimiterSchedule.nextTransitionMs(allowAll, now))
    }

    /** 无法生成位图/无法映射时刻时返回 null（对齐上游 None）。 */
    @Test
    fun unsatisfiableConfigurationYieldsNull() {
        val now = atMs(2026, 12, 14, 10, 30)
        val emptyRanges = TimeSchedule(
            mode = TimeScheduleMode.EXCLUDE,
            days = listOf(1),
            ranges = emptyList(),
            utcOffsetMinutes = 480,
        )
        assertNull(LimiterSchedule.evaluate(emptyRanges, now))
        assertNull(LimiterSchedule.nextTransitionMs(emptyRanges, now))

        val allInvalidRanges = TimeSchedule(
            mode = TimeScheduleMode.EXCLUDE,
            days = listOf(1),
            ranges = listOf(TimeRange("9:00", "10:00"), TimeRange("aa:bb", "cc:dd")),
            utcOffsetMinutes = 480,
        )
        assertNull(LimiterSchedule.evaluate(allInvalidRanges, now))

        val onlyBadDays = TimeSchedule(
            mode = TimeScheduleMode.EXCLUDE,
            days = listOf(0, 8),
            ranges = listOf(TimeRange("09:00", "12:00")),
            utcOffsetMinutes = 480,
        )
        assertNull(LimiterSchedule.evaluate(onlyBadDays, now))
        assertNull(LimiterSchedule.nextTransitionMs(onlyBadDays, now))

        // chrono FixedOffset 仅支持 ±24h 以内；±1440 分钟视为无效映射。
        for (offset in listOf(1440, -1440, 2000)) {
            val outOfRange = TimeSchedule(
                mode = TimeScheduleMode.EXCLUDE,
                days = listOf(1),
                ranges = listOf(TimeRange("09:00", "12:00")),
                utcOffsetMinutes = offset,
            )
            assertNull(LimiterSchedule.evaluate(outOfRange, now))
        }
    }

    /** 上游位图对非法区间是宽容的：跳过坏区间，其余有效区间照常生效。 */
    @Test
    fun invalidRangeIsSkippedButValidRangeStillApplies() {
        val schedule = TimeSchedule(
            mode = TimeScheduleMode.EXCLUDE,
            days = listOf(1),
            ranges = listOf(
                TimeRange("09:00", "09:00"),
                TimeRange("bad", "10:00"),
                TimeRange("10:00", "11:00"),
            ),
            utcOffsetMinutes = 480,
        )
        val monday0930 = evaluateOrFail(schedule, atMs(2026, 12, 14, 9, 30))
        assertFalse(monday0930.hit)
        assertEquals(atMs(2026, 12, 14, 10, 0), monday0930.nextTransitionMs)

        assertTrue(evaluateOrFail(schedule, atMs(2026, 12, 14, 10, 30)).hit)
    }

    @Test
    fun emptyDaysMeansEveryDay() {
        val schedule = TimeSchedule(
            mode = TimeScheduleMode.EXCLUDE,
            days = emptyList(),
            ranges = listOf(TimeRange("09:00", "12:00")),
            utcOffsetMinutes = 480,
        )
        assertTrue(evaluateOrFail(schedule, atMs(2026, 12, 20, 10, 30)).hit) // 周日
        assertTrue(evaluateOrFail(schedule, atMs(2026, 12, 19, 10, 30)).hit) // 周六
        assertEquals(
            atMs(2026, 12, 20, 12, 0),
            evaluateOrFail(schedule, atMs(2026, 12, 20, 10, 30)).nextTransitionMs,
        )
    }

    /** 越界星期被过滤（上游 filter(1..=7)）；全部越界则整周无位图。 */
    @Test
    fun outOfRangeDaysAreFilteredToValidWeekdays() {
        val schedule = TimeSchedule(
            mode = TimeScheduleMode.EXCLUDE,
            days = listOf(9, 1),
            ranges = listOf(TimeRange("09:00", "12:00")),
            utcOffsetMinutes = 480,
        )
        val sunday = evaluateOrFail(schedule, atMs(2026, 12, 20, 10, 30))
        assertFalse(sunday.hit)
        assertEquals(atMs(2026, 12, 21, 9, 0), sunday.nextTransitionMs)
        assertTrue(evaluateOrFail(schedule, atMs(2026, 12, 21, 10, 30)).hit)
    }

    /** 跨零点区间在排除模式下正确溢到次日（周日夜 23:00–01:00 → 周一 00:00–01:00）。 */
    @Test
    fun crossMidnightExcludeSpillsIntoNextDay() {
        val schedule = TimeSchedule(
            mode = TimeScheduleMode.EXCLUDE,
            days = listOf(7),
            ranges = listOf(TimeRange("23:00", "01:00")),
            utcOffsetMinutes = 480,
        )
        val sundayLate = evaluateOrFail(schedule, atMs(2026, 12, 20, 23, 30))
        assertTrue(sundayLate.hit)
        assertEquals(atMs(2026, 12, 21, 1, 0), sundayLate.nextTransitionMs)

        val mondaySpill = evaluateOrFail(schedule, atMs(2026, 12, 21, 0, 30))
        assertTrue(mondaySpill.hit)
        assertEquals(atMs(2026, 12, 21, 1, 0), mondaySpill.nextTransitionMs)

        val mondayClosed = evaluateOrFail(schedule, atMs(2026, 12, 21, 1, 0))
        assertFalse(mondayClosed.hit)
        assertEquals(atMs(2026, 12, 27, 23, 0), mondayClosed.nextTransitionMs)

        val tuesdayClosed = evaluateOrFail(schedule, atMs(2026, 12, 22, 0, 30))
        assertFalse(tuesdayClosed.hit)
        assertEquals(atMs(2026, 12, 27, 23, 0), tuesdayClosed.nextTransitionMs)
    }

    /** 固定偏移（chrono FixedOffset）与显式时区（chrono Local 分支）结果必须一致。 */
    @Test
    fun fixedOffsetAndExplicitZoneAgree() {
        val withOffset = TimeSchedule(
            mode = TimeScheduleMode.EXCLUDE,
            days = listOf(1),
            ranges = listOf(TimeRange("09:00", "12:00")),
            utcOffsetMinutes = 480,
        )
        val withZone = withOffset.copy(utcOffsetMinutes = null)
        val zone = ZoneOffset.ofHours(8)
        for (now in listOf(
            atMs(2026, 12, 14, 10, 30),
            atMs(2026, 12, 14, 12, 0),
            atMs(2026, 12, 14, 13, 0),
            atMs(2026, 12, 19, 10, 30),
            atMs(2026, 12, 20, 23, 30),
        )) {
            val byOffset = evaluateOrFail(withOffset, now)
            val byZone = evaluateOrFail(withZone, now, zone)
            assertEquals(byOffset, byZone)
            assertEquals(
                LimiterSchedule.nextTransitionMs(withOffset, now),
                LimiterSchedule.nextTransitionMs(withZone, now, zone),
            )
        }
    }

    /**
     * 美国 2026-11-01 夏令时回拨（EDT→EST）：01:00–02:00 出现两次。
     * 下一次切换必须发生在真实 UTC 分钟上（上游用真实时间逐分钟步进）。
     */
    @Test
    fun dstFallBackTransitionsOnRealUtcMinute() {
        val newYork = ZoneId.of("America/New_York")
        val schedule = TimeSchedule(
            mode = TimeScheduleMode.EXCLUDE,
            days = listOf(7),
            ranges = listOf(TimeRange("01:30", "02:30")),
            utcOffsetMinutes = null,
        )

        val firstPass = utcMs(2026, 11, 1, 5, 30) // 01:30 EDT，区间内
        val between = utcMs(2026, 11, 1, 6, 0) // 01:00 EST，区间外
        val secondPass = utcMs(2026, 11, 1, 6, 30) // 01:30 EST，再次区间内
        val atEnd = utcMs(2026, 11, 1, 7, 30) // 02:30 EST，区间结束

        // 上游 find_next_transition_ms 的本地时区分支按 60 分钟一组、只探测组尾（schedule.rs:216-233）：
        // 05:30Z（01:30 EDT）之后 60 分钟是 06:30Z（再次 01:30 EST），组尾与当前同为命中态，
        // 于是 06:00Z（01:00 EST，区间外）这个真实边界被组探测跳过，直接返回区间结束 07:30Z。
        // 这是上游启发式算法的既有行为（1:1 移植予以保留，不在此处「修正」），以测试钉住。
        val beforeReplay = evaluateOrFail(schedule, firstPass, newYork)
        assertTrue(beforeReplay.hit)
        assertEquals(atEnd, beforeReplay.nextTransitionMs)

        val replayFree = evaluateOrFail(schedule, between, newYork)
        assertFalse(replayFree.hit)
        assertEquals(secondPass, replayFree.nextTransitionMs)
        assertTrue(replayFree.reason.contains("01:30"))

        val afterReplay = evaluateOrFail(schedule, secondPass, newYork)
        assertTrue(afterReplay.hit)
        assertEquals(atEnd, afterReplay.nextTransitionMs)
    }

    /**
     * 美国 2026-03-08 春季前拨：本地 02:00–03:00 不存在，位图里的该段永远映射不到真实时刻，
     * 下一次切换应落到下一个周日的 02:00 EDT（上游同语义）。
     */
    @Test
    fun dstSpringForwardFallsBackToNextSunday() {
        val newYork = ZoneId.of("America/New_York")
        val schedule = TimeSchedule(
            mode = TimeScheduleMode.EXCLUDE,
            days = listOf(7),
            ranges = listOf(TimeRange("02:00", "03:00")),
            utcOffsetMinutes = null,
        )

        val beforeGap = utcMs(2026, 3, 8, 6, 30) // 01:30 EST
        val result = evaluateOrFail(schedule, beforeGap, newYork)
        assertFalse(result.hit)
        assertEquals(utcMs(2026, 3, 15, 6, 0), result.nextTransitionMs) // 周日 02:00 EDT
        assertTrue(result.reason.contains("周日 02:00"))

        // 缺口之后的 03:30 EDT 已离开区间。
        assertFalse(evaluateOrFail(schedule, utcMs(2026, 3, 8, 7, 30), newYork).hit)
    }

    @Test
    fun formatTransitionClockBranches() {
        val mondayMorning = atMs(2026, 12, 14, 10, 30)
        assertEquals(
            "12:00",
            LimiterSchedule.formatTransitionClock(atMs(2026, 12, 14, 12, 0), mondayMorning, 480),
        )
        assertEquals(
            "明天 06:00",
            LimiterSchedule.formatTransitionClock(atMs(2026, 12, 15, 6, 0), mondayMorning, 480),
        )
        assertEquals(
            "周一 09:00",
            LimiterSchedule.formatTransitionClock(atMs(2026, 12, 21, 9, 0), mondayMorning, 480),
        )
        assertEquals("", LimiterSchedule.formatTransitionClock(0L, mondayMorning, 480))
        assertEquals("", LimiterSchedule.formatTransitionClock(-1L, mondayMorning, 480))

        // 无偏移时用显式时区渲染。
        assertEquals(
            "12:00",
            LimiterSchedule.formatTransitionClock(
                atMs(2026, 12, 14, 12, 0),
                mondayMorning,
                null,
                ZoneOffset.ofHours(8),
            ),
        )
        assertEquals(
            "周日 02:00",
            LimiterSchedule.formatTransitionClock(
                utcMs(2026, 3, 15, 6, 0),
                utcMs(2026, 3, 8, 6, 30),
                null,
                ZoneId.of("America/New_York"),
            ),
        )
    }

    /** 校验后的规范化副本不得改变评估语义（排序/去重/重写格式是纯规范化）。 */
    @Test
    fun normalizedScheduleKeepsEvaluationSemantics() {
        val raw = TimeSchedule(
            mode = TimeScheduleMode.EXCLUDE,
            days = listOf(5, 1, 5, 3),
            ranges = listOf(TimeRange("+9:30", "12:00"), TimeRange("14:00", "18:00")),
            utcOffsetMinutes = 480,
        )
        val normalized = (LimiterSchedule.validateSchedule(raw) as ScheduleValidation.Valid).schedule
        for (now in listOf(
            atMs(2026, 12, 14, 10, 0),
            atMs(2026, 12, 14, 12, 0),
            atMs(2026, 12, 16, 15, 0),
            atMs(2026, 12, 18, 10, 0),
            atMs(2026, 12, 19, 10, 0),
        )) {
            assertEquals(evaluateOrFail(raw, now), evaluateOrFail(normalized, now))
        }
    }

    /** 与上游 JSON 形态兼容：camelCase 字段 + snake_case 枚举值 + 缺省字段。 */
    @Test
    fun serdeDecodesUpstreamJsonShapes() {
        val decoded = Json.decodeFromString(
            TimeSchedule.serializer(),
            """{"mode":"allow","days":[1,3,5],"ranges":[{"start":"22:00","end":"06:00"}],"utcOffsetMinutes":480}""",
        )
        assertEquals(TimeScheduleMode.ALLOW, decoded.mode)
        assertEquals(listOf(1, 3, 5), decoded.days)
        assertEquals(listOf(TimeRange("22:00", "06:00")), decoded.ranges)
        assertEquals(480, decoded.utcOffsetMinutes!!.toInt())

        val minimal = Json.decodeFromString(
            TimeSchedule.serializer(),
            """{"ranges":[{"start":"09:00","end":"12:00"}]}""",
        )
        assertEquals(TimeScheduleMode.EXCLUDE, minimal.mode)
        assertTrue(minimal.days.isEmpty())
        assertNull(minimal.utcOffsetMinutes)

        val defaults = Json.decodeFromString(TimeSchedule.serializer(), "{}")
        assertTrue(defaults.ranges.isEmpty())

        val encoded = Json.encodeToString(TimeSchedule.serializer(), decoded)
        assertTrue(encoded.contains("\"mode\":\"allow\""))
        assertTrue(encoded.contains("\"utcOffsetMinutes\":480"))

        val roundTrip = Json.decodeFromString(TimeSchedule.serializer(), encoded)
        assertEquals(decoded, roundTrip)
        assertNotNull(roundTrip.ranges)
    }

    private fun evaluateOrFail(
        schedule: TimeSchedule,
        nowMs: Long,
        zone: ZoneId = ZoneOffset.UTC,
    ): ScheduleEval = LimiterSchedule.evaluate(schedule, nowMs, zone)
        ?: throw AssertionError("evaluate 返回 null：schedule=$schedule nowMs=$nowMs zone=$zone")
}
