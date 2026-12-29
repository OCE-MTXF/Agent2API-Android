package com.agent2api.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale

/**
 * 限制器周期时段判定（1:1 移植上游 v3.7.6 `core/limiter/schedule.rs` 的纯函数层）：
 * 按星期（1=周一…7=周日）+ 若干 `HH:MM–HH:MM` 区间（支持跨零点）计算
 * `nowMs` 时刻是否命中限制位图、下一次状态切换的毫秒时间戳与可读说明。
 *
 * 纯度约束：
 * - 时刻一律由调用方注入（[evaluate] / [nextTransitionMs] 的 `nowMs` 参数），本文件不读系统时钟；
 * - 上游 `utc_offset_minutes: None` 时退回「服务器本地时区」（chrono `Local`）；Android 端没有
 *   服务器本地时区概念，因此该分支改为显式注入 `localZone`（`ZoneId`），调用方传
 *   `ZoneId.systemDefault()` 或用户配置时区即可复现上游行为。默认值 [ZoneOffset.UTC]
 *   只是为了让固定偏移配置的调用方无需关心该参数；凡 `utcOffsetMinutes == null` 的配置
 *   都必须显式传入真实时区，否则按 UTC 计算。
 *
 * 与上游 `types.rs` 的对应（本文件内联了 schedule 所需的最小类型子集，见报告）：
 * `TimeScheduleMode`（snake_case serde）/ `TimeRange` / `TimeSchedule`（camelCase serde）。
 */
@Serializable
enum class TimeScheduleMode {
    /** 上游默认值：选中的星期/区间内「触发限制」。 */
    @SerialName("exclude")
    EXCLUDE,

    /** 反选：选中的星期/区间内「可用」，其余时间触发限制。 */
    @SerialName("allow")
    ALLOW,
}

/** 上游 `types.rs::TimeRange`（serde camelCase）。 */
@Serializable
data class TimeRange(val start: String, val end: String)

/** 上游 `types.rs::TimeSchedule`（serde camelCase；`days` 1=周一…7=周日）。 */
@Serializable
data class TimeSchedule(
    val mode: TimeScheduleMode = TimeScheduleMode.EXCLUDE,
    val days: List<Int> = emptyList(),
    val ranges: List<TimeRange> = emptyList(),
    val utcOffsetMinutes: Int? = null,
)

/** 上游 `schedule.rs::ScheduleEval`：`nowMs` 时刻的时段判定结果。 */
data class ScheduleEval(
    val hit: Boolean,
    val nextTransitionMs: Long,
    val reason: String,
)

/** 上游 `validate_schedule` 的 `Result<(), String>`：规范化后的配置或错误文案。 */
sealed interface ScheduleValidation {
    data class Valid(val schedule: TimeSchedule) : ScheduleValidation
    data class Invalid(val error: String) : ScheduleValidation
}

object LimiterSchedule {

    const val MINUTES_PER_DAY: Int = 24 * 60
    const val MINUTES_PER_WEEK: Int = 7 * MINUTES_PER_DAY
    const val MAX_RANGES: Int = 12

    /**
     * 解析 `HH:MM`（对应上游 `parse_hhmm`）；[allow24] 为真时允许 `24:00` 表示当日末尾（1440）。
     * 与 Rust `u16::from_str` 对齐：仅接受十进制数字与可选前导 `+`，且时分各恰为 2 个字符。
     */
    fun parseHhmm(raw: String?, allow24: Boolean): Int? {
        if (raw == null) return null
        val trimmed = raw.trim()
        val colon = trimmed.indexOf(':')
        if (colon < 0) return null
        val hStr = trimmed.substring(0, colon)
        val mStr = trimmed.substring(colon + 1)
        if (hStr.length != 2 || mStr.length != 2) return null
        val h = parseU16(hStr) ?: return null
        val m = parseU16(mStr) ?: return null
        if (h == 24 && m == 0 && allow24) return MINUTES_PER_DAY
        return if (h < 24 && m < 60) h * 60 + m else null
    }

    /** Rust `u16::from_str_radix(_, 10)` 的两位等价物：可选 `+` 前缀 + 纯数字。 */
    private fun parseU16(part: String): Int? {
        val digits = if (part.length == 2 && part[0] == '+') part.substring(1) else part
        if (digits.isEmpty() || digits.any { it !in '0'..'9' }) return null
        return digits.toInt()
    }

    private fun formatHhmm(minutes: Int): String =
        String.format(Locale.ROOT, "%02d:%02d", minutes / 60, minutes % 60)

    /**
     * 校验并规范化周期时段配置（对应上游 `validate_schedule`；上游就地修改入参，
     * 这里返回规范化副本，入参不可变）。`days` 排序去重，区间起止重写为规范 `HH:MM`。
     */
    fun validateSchedule(schedule: TimeSchedule): ScheduleValidation {
        if (schedule.days.any { it !in 1..7 }) {
            return ScheduleValidation.Invalid("星期选择必须是周一至周日（1~7）")
        }
        val days = schedule.days.sorted().distinct()

        if (schedule.ranges.isEmpty() || schedule.ranges.size > MAX_RANGES) {
            return ScheduleValidation.Invalid("每个时段条件需设置 1~$MAX_RANGES 个时间区间")
        }
        val ranges = ArrayList<TimeRange>(schedule.ranges.size)
        for (range in schedule.ranges) {
            val start = parseHhmm(range.start, false)
                ?: return ScheduleValidation.Invalid("开始时间格式无效，请使用 HH:MM（00:00~23:59）")
            val end = parseHhmm(range.end, true)
                ?: return ScheduleValidation.Invalid("结束时间格式无效，请使用 HH:MM（00:00~24:00）")
            if (start == end) {
                return ScheduleValidation.Invalid("时间区间的开始与结束时刻不能相同")
            }
            ranges += TimeRange(formatHhmm(start), formatHhmm(end))
        }
        if (schedule.utcOffsetMinutes != null && schedule.utcOffsetMinutes !in -720..840) {
            return ScheduleValidation.Invalid("时段时区偏移无效")
        }
        return ScheduleValidation.Valid(
            schedule.copy(days = days, ranges = ranges, utcOffsetMinutes = schedule.utcOffsetMinutes),
        )
    }

    /**
     * 构建一周 10080 分钟的限制位图（上游 `restricted_bitmap`，私有；此处 internal 供测试）：
     * `true` 表示该分钟处于「触发限制」状态。无法构建（无可用区间/无有效星期）返回 `null`。
     */
    internal fun restrictedWeekBitmap(schedule: TimeSchedule): BooleanArray? {
        if (schedule.ranges.isEmpty()) return null
        val selected = BooleanArray(MINUTES_PER_WEEK)
        val days: List<Int> = if (schedule.days.isEmpty()) {
            (0..6).toList()
        } else {
            schedule.days.filter { it in 1..7 }.map { it - 1 }
        }
        if (days.isEmpty()) return null
        var parsedAny = false
        for (range in schedule.ranges) {
            val start = parseHhmm(range.start, false)
            val end = parseHhmm(range.end, true)
            if (start == null || end == null) continue
            if (start == end) continue
            parsedAny = true
            for (day in days) {
                val base = day * MINUTES_PER_DAY
                if (start < end) {
                    for (m in start until end) selected[base + m] = true
                } else {
                    // 跨零点（如 22:00–06:00）：当天 start..1440 与次日 0..end
                    for (m in start until MINUTES_PER_DAY) selected[base + m] = true
                    val nextBase = ((day + 1) % 7) * MINUTES_PER_DAY
                    for (m in 0 until end) selected[nextBase + m] = true
                }
            }
        }
        if (!parsedAny) return null
        return when (schedule.mode) {
            TimeScheduleMode.EXCLUDE -> selected
            TimeScheduleMode.ALLOW -> BooleanArray(MINUTES_PER_WEEK) { !selected[it] }
        }
    }

    /** 「日历视角」标记：取本地墙上时间的天/星期（0=周一）/时/分。 */
    private data class CalendarMark(val epochDay: Long, val dayOfWeek: Int, val hour: Int, val minute: Int)

    /**
     * 固定偏移分支（上游 `FixedOffset`）：纯整数运算，不依赖 java.time 的 ±18h 限制；
     * 超出 chrono `FixedOffset::east_opt` 的 ±24h 边界返回 `null`（对应上游 `None`）。
     */
    private fun fixedMark(nowMs: Long, offsetMinutes: Int): CalendarMark? {
        if (offsetMinutes <= -1440 || offsetMinutes >= 1440) return null
        val localSecs = Math.floorDiv(nowMs + offsetMinutes.toLong() * 60_000L, 1000L)
        val epochDay = Math.floorDiv(localSecs, 86_400L)
        val secOfDay = Math.floorMod(localSecs, 86_400L)
        return CalendarMark(
            epochDay = epochDay,
            // 1970-01-01 是周四：epochDay=0 → dayOfWeek=3（0=周一）
            dayOfWeek = Math.floorMod(epochDay + 3L, 7L).toInt(),
            hour = (secOfDay / 3600L).toInt(),
            minute = (secOfDay % 3600L / 60L).toInt(),
        )
    }

    /** 注入时区分支（上游 `Local`）：按真实 UTC 时刻映射本地墙上时间。 */
    private fun zoneMark(nowMs: Long, zone: ZoneId): CalendarMark? = try {
        val ldt = LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone)
        CalendarMark(ldt.toLocalDate().toEpochDay(), ldt.dayOfWeek.value - 1, ldt.hour, ldt.minute)
    } catch (_: RuntimeException) {
        null
    }

    private fun markAt(nowMs: Long, utcOffsetMinutes: Int?, localZone: ZoneId): CalendarMark? =
        if (utcOffsetMinutes != null) fixedMark(nowMs, utcOffsetMinutes) else zoneMark(nowMs, localZone)

    /** 上游 `week_minute_at`：nowMs 在该时区视角下的「一周第几分钟」（0=周一 00:00）。 */
    private fun weekMinuteAt(nowMs: Long, utcOffsetMinutes: Int?, localZone: ZoneId): Int? {
        val mark = markAt(nowMs, utcOffsetMinutes, localZone) ?: return null
        return mark.dayOfWeek * MINUTES_PER_DAY + mark.hour * 60 + mark.minute
    }

    private fun weekdayCn(daysFromMonday: Int): String = when (daysFromMonday) {
        0 -> "周一"
        1 -> "周二"
        2 -> "周三"
        3 -> "周四"
        4 -> "周五"
        5 -> "周六"
        else -> "周日"
    }

    /** 上游 `format_transition_clock`：下次切换的可读时钟（同日 `HH:MM` / `明天 HH:MM` / `周X HH:MM`）。 */
    fun formatTransitionClock(targetMs: Long, nowMs: Long, utcOffsetMinutes: Int?, localZone: ZoneId = ZoneOffset.UTC): String {
        if (targetMs <= 0) return ""
        val targetMark = markAt(targetMs, utcOffsetMinutes, localZone) ?: return ""
        val nowMark = markAt(nowMs, utcOffsetMinutes, localZone) ?: return ""
        val dayDiff = targetMark.epochDay - nowMark.epochDay
        val clock = String.format(Locale.ROOT, "%02d:%02d", targetMark.hour, targetMark.minute)
        return when (dayDiff) {
            0L -> clock
            1L -> "明天 $clock"
            else -> "${weekdayCn(targetMark.dayOfWeek)} $clock"
        }
    }

    /**
     * 上游 `find_next_transition_ms`：在位图中寻找下一次 `hit` 翻转的时间戳。
     * 固定偏移按位图 delta（1..10080）查找；注入时区按真实 UTC 分钟分组步进
     * （60 分钟一组，最多覆盖 8 天以容忍夏令时回拨）。
     */
    private fun findNextTransitionMs(
        bitmap: BooleanArray,
        nowMs: Long,
        hit: Boolean,
        utcOffsetMinutes: Int?,
        localZone: ZoneId,
    ): Long? {
        val floorMinMs = nowMs - Math.floorMod(nowMs, 60_000L)
        if (utcOffsetMinutes != null) {
            val cur = weekMinuteAt(nowMs, utcOffsetMinutes, localZone) ?: return null
            for (delta in 1..MINUTES_PER_WEEK) {
                if (bitmap[(cur + delta) % MINUTES_PER_WEEK] != hit) {
                    return floorMinMs + delta.toLong() * 60_000L
                }
            }
            return null
        }
        val maxMinutes = MINUTES_PER_WEEK + MINUTES_PER_DAY
        var step = 1L
        while (step <= maxMinutes) {
            val probeEnd = (step + 59).coerceAtMost(maxMinutes.toLong())
            val probeMs = floorMinMs + probeEnd * 60_000L
            val probeIdx = weekMinuteAt(probeMs, null, localZone)
            if (probeIdx != null && bitmap[probeIdx] != hit) {
                for (delta in step..probeEnd) {
                    val ts = floorMinMs + delta * 60_000L
                    val idx = weekMinuteAt(ts, null, localZone)
                    if (idx != null && bitmap[idx] != hit) return ts
                }
            }
            step = probeEnd + 1
        }
        return null
    }

    /** 上游 `next_transition_ms`：仅计算下一次状态切换毫秒时间戳；全周恒定返回 `null`。 */
    fun nextTransitionMs(schedule: TimeSchedule, nowMs: Long, localZone: ZoneId = ZoneOffset.UTC): Long? {
        val bitmap = restrictedWeekBitmap(schedule) ?: return null
        val cur = weekMinuteAt(nowMs, schedule.utcOffsetMinutes, localZone) ?: return null
        return findNextTransitionMs(bitmap, nowMs, bitmap[cur], schedule.utcOffsetMinutes, localZone)
    }

    /**
     * 上游 `evaluate`：评估周期时段在 `nowMs` 时刻是否命中限制，并给出下次切换时间与可读说明。
     * 无法构建位图或时刻映射失败时返回 `null`（与上游 `None` 一致）。
     */
    fun evaluate(schedule: TimeSchedule, nowMs: Long, localZone: ZoneId = ZoneOffset.UTC): ScheduleEval? {
        val bitmap = restrictedWeekBitmap(schedule) ?: return null
        val cur = weekMinuteAt(nowMs, schedule.utcOffsetMinutes, localZone) ?: return null
        val hit = bitmap[cur]
        val nextMs = findNextTransitionMs(bitmap, nowMs, hit, schedule.utcOffsetMinutes, localZone) ?: 0L
        val clock = formatTransitionClock(nextMs, nowMs, schedule.utcOffsetMinutes, localZone)
        val reason = when {
            hit && clock.isNotEmpty() -> "当前处于限制时段（$clock 恢复）"
            hit -> "当前处于全时段限制"
            clock.isNotEmpty() -> "当前处于可用时段（下次切换 $clock）"
            else -> "当前全时段可用"
        }
        return ScheduleEval(hit, nextMs, reason)
    }
}
