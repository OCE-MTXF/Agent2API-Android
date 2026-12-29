package com.agent2api.core

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 自动签到的**纯规则**移植（上游 `server/core/auto_checkin/{times,state,retry}.rs` +
 * `checkin_schedules::account_plan` 的随机/滚动排期核心）。
 *
 * 设计约束：
 * - 零 I/O、零 Android 依赖；时钟（epoch 毫秒）、随机数（`ULong`）、
 *   插件声明时刻、服务可用性、账号计划事实全部由调用方注入。
 * - 与上游同名逻辑同口径：`HH:MM` 归一化、三档生效时刻、逐家 `main_fired`、
 *   补签时刻 `max(retryTime, 主轮区间结束 + gap)`、重试名单/次数记账、
 *   每日/滚动账号的随机计划时刻。
 * - 全部 API 收在 `object AutoCheckinRules` 内，避免与同包其它文件顶层符号冲突。
 *
 * 上游 `times.rs` 的 `hour.parse::<i64>()` 边界在移植时收紧为 `Int`（分钟数 < 1440，
 * 无实际差异）；`u64` 计数器用 `Long` 饱和加法表示（上限远超业务值）。
 */
object AutoCheckinRules {

    // ─── 常量（上游 auto_checkin.rs / times.rs / retry.rs） ─────────────

    const val DEFAULT_TIME: String = "00:01"
    const val DEFAULT_RETRY_TIME: String = "00:10"
    const val DEFAULT_SPREAD_MINUTES: Int = 9
    const val DEFAULT_RETRY_GAP_MINUTES: Int = 10
    const val DEFAULT_RETRY_LIMIT: Int = 3
    const val MAX_RETRY_GAP_MINUTES: Int = 120
    const val MAX_RETRY_LIMIT: Int = 20
    const val DEFAULT_RETRY_GAP_MS: Long = 10 * 60 * 1000L
    const val RETRY_AT_MIN_DELAY_MS: Long = 30_000L
    const val TICK_MS: Long = 30_000L
    const val CAMPAIGN_PREFIX: String = "campaign:"
    const val QODER_INTL: String = "qoder-intl"
    const val QODER_WINDOW_OPEN: String = "10:00"
    const val CODEARTS: String = "codearts"

    const val TIME_FORMAT_ERROR: String = "时间格式应为 HH:MM（例如 00:01）"
    const val TIME_RANGE_ERROR: String = "时间超出范围（00:00 - 23:59）"

    val BEIJING_OFFSET: ZoneOffset = ZoneOffset.ofHours(8)

    /** 有实测依据的「专属时刻」（北京时间，窗口开启后 1 分钟）。顺序即界面展示顺序。 */
    val PROVIDER_TIMES: List<Pair<String, String>> = listOf(
        "qoder" to "10:01",
        "qoder-intl" to "10:01",
    )

    private const val DAY_MS: Long = 86_400_000L
    private const val MINUTES_PER_DAY: Int = 1440
    private val COUNTER_KEYS: List<String> = listOf("succeeded", "active", "failedCount", "total", "skipped")

    // ─── 模型 ──────────────────────────────────────────────────────────

    /**
     * 条目里与调度规则有关的字段（`checkin_schedules::Schedule` 的纯子集）。
     *
     * `accountPlanDate` / `accountPlanPendingProviders` 表示当天账号计划：
     * 日期等于今天时，`accountPlanPendingProviders` 是计划中仍有未尝试账号的
     * provider 集合（`account_plan.pending_for`）；日期不等于今天或未建计划时
     * 该字段不参与判定（与上游 `account_plan.date == today` 分支一致）。
     */
    data class AutoCheckinSchedule(
        val time: String = AutoCheckinRules.DEFAULT_TIME,
        val timeEnd: String = AutoCheckinRules.defaultTimeEnd(AutoCheckinRules.DEFAULT_TIME),
        val providers: List<String> = emptyList(),
        val providerTimes: Map<String, String> = emptyMap(),
        val retryTime: String = AutoCheckinRules.DEFAULT_RETRY_TIME,
        val retryGapMinutes: Int = AutoCheckinRules.DEFAULT_RETRY_GAP_MINUTES,
        val retryLimit: Int = AutoCheckinRules.DEFAULT_RETRY_LIMIT,
        val lastFiredDate: String? = null,
        val lastFiredProviders: Map<String, String> = emptyMap(),
        val lastRetriedProviders: Map<String, String> = emptyMap(),
        val accountPlanDate: String = "",
        val accountPlanPendingProviders: Set<String> = emptySet(),
    )

    /** 一轮签到的身份：只有「窗口重试轮」计重试次数。 */
    enum class Round { WINDOW, OTHER }

    /** 一轮重试的三个标量（上游 `RetryConfig`）。gapMs <= 0 或 limit <= 0 即关闭重试。 */
    data class RetryConfig(
        val gapMs: Long,
        val limit: Int,
        val round: Round,
    ) {
        val enabled: Boolean get() = gapMs > 0 && limit > 0

        companion object {
            fun of(schedule: AutoCheckinSchedule?, round: Round): RetryConfig =
                RetryConfig(AutoCheckinRules.gapMsOf(schedule), AutoCheckinRules.limitOf(schedule), round)
        }
    }

    /**
     * 调用方从结果行（或已存结果行）解析出的重试判定事实。
     * `error` 非空白、`dayCompleted`、`claimPending` 对应 `retry_at` 的前三道闸；
     * `retryAtPresent/retryAtMs` 对应 claim 中 `retryAt` 字段是否存在及其整数值。
     */
    data class RetryRowFacts(
        val id: String,
        val provider: String? = null,
        val error: String? = null,
        val dayCompleted: Boolean = false,
        val claimPending: Boolean = false,
        val retryAtPresent: Boolean = false,
        val retryAtMs: Long? = null,
        val targetIsCampaign: Boolean = false,
    )

    // ─── 输入归一化（上游 normalize_time / normalize_retry_time / normalize_overrides） ──

    /**
     * JS 语义的文本化：null/缺失 → ""，字符串取原值，数字/布尔取字面量，
     * 对象 → "[object Object]"，数组元素按 "," 连接。
     */
    private fun jsText(value: JsonElement?): String = when (value) {
        null, JsonNull -> ""
        is JsonPrimitive -> value.content
        is JsonObject -> "[object Object]"
        is JsonArray -> value.joinToString(",") { jsText(it) }
        else -> ""
    }

    private fun isOneOrTwoAsciiDigits(text: String): Boolean =
        text.length in 1..2 && text.all { it in '0'..'9' }

    /** 返回 (hour, minute) 或错误消息；格式先于范围校验（与上游 regex 优先一致）。 */
    private fun classifyTime(value: JsonElement?): Pair<Pair<Int, Int>?, String?> {
        val text = jsText(value).trim()
        val colon = text.indexOf(':')
        if (colon < 0) return null to TIME_FORMAT_ERROR
        val hourText = text.substring(0, colon)
        val minuteText = text.substring(colon + 1)
        if (!isOneOrTwoAsciiDigits(hourText) || !isOneOrTwoAsciiDigits(minuteText)) {
            return null to TIME_FORMAT_ERROR
        }
        val hour = hourText.toInt()
        val minute = minuteText.toInt()
        if (hour > 23 || minute > 59) return null to TIME_RANGE_ERROR
        return (hour to minute) to null
    }

    /** 归一化为 `HH:MM`（非法返回 null）。对应上游 `normalize_time(...)` 的 Ok 值。 */
    fun normalizeTime(value: JsonElement?): String? =
        classifyTime(value).first?.let { (hour, minute) -> formatMinutes(hour * 60 + minute) }

    /** 非法时的错误文案（合法返回 null）。 */
    fun normalizeTimeError(value: JsonElement?): String? = classifyTime(value).second

    /** 字符串便捷口（null 视为非法/缺失）。 */
    fun normalizeTimeText(text: String?): String? =
        normalizeTime(text?.let { JsonPrimitive(it) })

    /** `HH:MM` → 当天零点起的分钟数（非法返回 null）。对应上游 `today_at_minutes`。 */
    fun timeMinutes(timeText: String): Int? =
        classifyTime(JsonPrimitive(timeText)).first?.let { (hour, minute) -> hour * 60 + minute }

    /** 分钟数 → `HH:MM`（跨天按 24 小时取模）。对应上游 `format_minutes`。 */
    fun formatMinutes(total: Int): String {
        val wrapped: Int = Math.floorMod(total, MINUTES_PER_DAY)
        val hour = (wrapped / 60).toString().padStart(2, '0')
        val minute = (wrapped % 60).toString().padStart(2, '0')
        return "$hour:$minute"
    }

    /** 两个时刻都合法且 `end >= start`。 */
    fun validRange(start: String, end: String): Boolean {
        val startMin = timeMinutes(start) ?: return false
        val endMin = timeMinutes(end) ?: return false
        return endMin >= startMin
    }

    /** 从 `start` 起加 `spread` 分钟，封顶 23:59；非法 start 按 00:01 处理。 */
    fun endWithSpread(start: String, spread: Int): String {
        val startMin = timeMinutes(start) ?: 1
        val total = startMin.toLong() + maxOf(spread, 0).toLong()
        val clamped = minOf(total, 1439L).toInt()
        return formatMinutes(clamped)
    }

    /** 默认区间结束时刻：`start + 9` 分钟。 */
    fun defaultTimeEnd(start: String): String = endWithSpread(start, DEFAULT_SPREAD_MINUTES)

    /** 条目区间宽度（分钟）；两个端点非法时按上游缺省 00:01–00:10 处理。 */
    fun spreadMinutes(schedule: AutoCheckinSchedule): Int {
        val end = timeMinutes(schedule.timeEnd) ?: 10
        val start = timeMinutes(schedule.time) ?: 1
        return maxOf(end - start, 0)
    }

    /**
     * 归一化 `retryTime`：缺失（null）→ 缺省 00:10；空白字符串 → ""（关闭重试）；
     * 其余 → 归一化结果，非法回落到缺省。对应上游 `normalize_retry_time`。
     */
    fun normalizeRetryTime(value: JsonElement?): String {
        if (value == null) return DEFAULT_RETRY_TIME
        if (value is JsonPrimitive && value.isString && value.content.trim().isEmpty()) return ""
        return normalizeTime(value) ?: DEFAULT_RETRY_TIME
    }

    /**
     * 归一化 `providerTimes`：只认已知 provider； строк空串表示「撤掉覆盖，回落」
     * 所以保留；非空白且非法的条目丢弃；非字符串值按空串（撤掉覆盖）处理。
     */
    fun normalizeOverrides(value: JsonElement?, known: Collection<String>): Map<String, String> {
        val obj = value as? JsonObject ?: return emptyMap()
        val out = sortedMapOf<String, String>()
        for ((provider, raw) in obj) {
            if (provider !in known) continue
            val text = (raw as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim() ?: ""
            if (text.isEmpty()) {
                out[provider] = ""
                continue
            }
            normalizeTime(raw)?.let { out[provider] = it }
        }
        return out
    }

    /** 重试数值配置收敛：非整数值 → 缺省；负数 → 0；超过上限 → 上限。 */
    fun clampedRetryNumber(value: JsonElement?, default: Int, max: Int): Int {
        val number = (value as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toLongOrNull() ?: return default
        return number.coerceIn(0L, max.toLong()).toInt()
    }

    // ─── 目标标识（上游 checkin_schedules::target 的纯子集） ─────────────

    fun isCampaign(target: String): Boolean = target.startsWith(CAMPAIGN_PREFIX)

    fun providerId(target: String): String =
        if (isCampaign(target)) target.removePrefix(CAMPAIGN_PREFIX) else target

    fun campaignKey(provider: String): String = CAMPAIGN_PREFIX + provider

    /** 计划表/重试表的条目键：限时活动加前缀，普通平台就是账号 id。 */
    fun planEntryKey(target: String, accountId: String): String =
        if (isCampaign(target)) CAMPAIGN_PREFIX + accountId else accountId

    /** `campaign:acc-1` → (Campaign, "acc-1")；普通 id → (Daily, id)。 */
    fun parsePlanEntryKey(entryKey: String): Pair<Boolean, String> =
        if (isCampaign(entryKey)) true to entryKey.removePrefix(CAMPAIGN_PREFIX) else false to entryKey

    // ─── 专属时刻 / 生效时刻 ───────────────────────────────────────────

    /** 内置专属时刻（没有则 null = 跟随条目时刻）。 */
    fun providerTime(provider: String): String? =
        PROVIDER_TIMES.firstOrNull { it.first == provider }?.second

    /**
     * 一家平台的「声明时刻」：限时活动不套用每日签到的平台专属窗口；
     * 插件声明时刻优先；无 `tasks.v1` 能力的插件家回落内置表。对应上游 `declared_time`。
     */
    fun declaredTime(
        provider: String,
        pluginDeclaredTime: String? = null,
        hasTasksCapability: Boolean = false,
    ): String? {
        if (isCampaign(provider)) return null
        return pluginDeclaredTime ?: if (!hasTasksCapability) providerTime(provider) else null
    }

    /**
     * 生效时刻：条目 `providerTimes[provider]`（非空）> 声明时刻 > 条目自身 `time`。
     * 默认的声明时刻解析只用内置表；插件层调用方传入 `declaredTimeOf` 注入
     * 插件 `checkin_time` 与 `tasks.v1` 能力判断。
     */
    fun effectiveTime(
        schedule: AutoCheckinSchedule,
        provider: String,
        declaredTimeOf: (String) -> String? = { declaredTime(it) },
    ): String {
        val override = schedule.providerTimes[provider]
        if (!override.isNullOrEmpty()) return override
        return declaredTimeOf(provider) ?: schedule.time
    }

    /** 生效区间结束时刻：`effective_time + spread_minutes(schedule)`。 */
    fun effectiveEnd(
        schedule: AutoCheckinSchedule,
        provider: String,
        declaredTimeOf: (String) -> String? = { declaredTime(it) },
    ): String = endWithSpread(effectiveTime(schedule, provider, declaredTimeOf), spreadMinutes(schedule))

    /** 北京时间当天该家的 `(开始, 结束)` 毫秒时间戳；任一端非法给 null。 */
    fun providerWindow(
        schedule: AutoCheckinSchedule,
        provider: String,
        nowMs: Long,
        declaredTimeOf: (String) -> String? = { declaredTime(it) },
    ): Pair<Long, Long>? {
        val start = todayAtMs(effectiveTime(schedule, provider, declaredTimeOf), nowMs) ?: return null
        val end = todayAtMs(effectiveEnd(schedule, provider, declaredTimeOf), nowMs) ?: return null
        return start to end
    }

    // ─── 北京时间 / 本地日期 ───────────────────────────────────────────

    fun beijingOffsetDateTime(nowMs: Long): OffsetDateTime =
        Instant.ofEpochMilli(nowMs).atOffset(BEIJING_OFFSET)

    /** 北京时间的本地日期键 `YYYY-MM-DD`。 */
    fun beijingDateKey(nowMs: Long): String = beijingOffsetDateTime(nowMs).toLocalDate().toString()

    /** 北京时间当天 00:00 的毫秒时间戳。 */
    fun beijingDayStartMs(nowMs: Long): Long =
        beijingOffsetDateTime(nowMs).toLocalDate().atStartOfDay().toInstant(BEIJING_OFFSET).toEpochMilli()

    /** 今天（北京日期）的 `HH:MM` → 毫秒时间戳；非法时刻给 null。 */
    fun todayAtMs(timeText: String, nowMs: Long): Long? {
        val minutes = timeMinutes(timeText) ?: return null
        val date = beijingOffsetDateTime(nowMs).toLocalDate()
        return date.atStartOfDay().plusMinutes(minutes.toLong()).toInstant(BEIJING_OFFSET).toEpochMilli()
    }

    /** 今天的 `HH:MM` 是否已到（非法时刻按「没到」处理）。 */
    fun timePassed(timeText: String, nowMs: Long): Boolean {
        val target = todayAtMs(timeText, nowMs) ?: return false
        return nowMs >= target
    }

    // ─── 逐家状态（上游 times::main_fired / due / pending / retry_due） ─

    private fun firedOn(map: Map<String, String>, provider: String, date: String): Boolean =
        map[provider] == date

    /**
     * 某家今天是否已跑过主轮（含存量兼容）：
     * 1. 当天账号计划存在 → 计划里该家已无未尝试账号；
     * 2. 否则逐家标记非空 → `lastFiredProviders[provider] == today`；
     * 3. 否则旧条目只有一个 `lastFiredDate`。
     */
    fun mainFired(schedule: AutoCheckinSchedule, provider: String, today: String): Boolean {
        if (schedule.accountPlanDate == today) return provider !in schedule.accountPlanPendingProviders
        if (schedule.lastFiredProviders.isNotEmpty()) {
            return firedOn(schedule.lastFiredProviders, provider, today)
        }
        return schedule.lastFiredDate == today
    }

    /** 今天的主轮该跑哪些家：时刻已到且今天还没跑过（按 `schedule.providers` 顺序）。 */
    fun dueProviders(
        schedule: AutoCheckinSchedule,
        nowMs: Long,
        today: String,
        declaredTimeOf: (String) -> String? = { declaredTime(it) },
    ): List<String> = schedule.providers
        .filter { !mainFired(schedule, it, today) }
        .filter { timePassed(effectiveTime(schedule, it, declaredTimeOf), nowMs) }

    /** 今天还没跑过的家（含未到点）——「今天跑完了吗」用。 */
    fun pendingProviders(schedule: AutoCheckinSchedule, today: String): List<String> =
        schedule.providers.filter { !mainFired(schedule, it, today) }

    /** 今天该跑但还没跑的家（时刻已过、标记仍空）——「待执行」用。 */
    fun overdueProviders(
        schedule: AutoCheckinSchedule,
        nowMs: Long,
        today: String,
        declaredTimeOf: (String) -> String? = { declaredTime(it) },
    ): List<String> = dueProviders(schedule, nowMs, today, declaredTimeOf)

    /**
     * 某家的补签时刻：`max(retryTime, 主轮区间结束 + max(retryGapMinutes, 1))`，
     * 结果 >= 24:00 或 `retryTime` 为空/非法给 null。`retryGapMinutes == 0` 时
     * 等待间隔仍取 1 分钟（关掉等窗口重试不应顺手关掉补签）。
     */
    fun providerRetryTime(
        schedule: AutoCheckinSchedule,
        provider: String,
        declaredTimeOf: (String) -> String? = { declaredTime(it) },
    ): String? {
        if (schedule.retryTime.isEmpty()) return null
        val base = timeMinutes(schedule.retryTime) ?: return null
        val main = timeMinutes(effectiveEnd(schedule, provider, declaredTimeOf)) ?: return null
        val gap = maxOf(schedule.retryGapMinutes, 1)
        val target = maxOf(base, main + gap)
        return if (target < MINUTES_PER_DAY) formatMinutes(target) else null
    }

    /** 今天的补签轮该补哪些家：服务可用、今天未补过、主轮已跑过、补签时刻已到。 */
    fun retryDueProviders(
        schedule: AutoCheckinSchedule,
        nowMs: Long,
        today: String,
        servesProvider: (String) -> Boolean = { true },
        declaredTimeOf: (String) -> String? = { declaredTime(it) },
    ): List<String> = schedule.providers
        .filter { servesProvider(providerId(it)) }
        .filter { !firedOn(schedule.lastRetriedProviders, it, today) }
        .filter { mainFired(schedule, it, today) }
        .filter { provider ->
            val time = providerRetryTime(schedule, provider, declaredTimeOf)
            time != null && timePassed(time, nowMs)
        }

    // ─── 下次执行时刻（上游 times::next_run_at / retry_next_at） ─────────

    /** 某个时刻的下一次出现：今天已跑过或时刻已过 → 明天；非法时刻给 null。 */
    fun nextOccurrence(timeText: String, fired: Boolean, nowMs: Long): Long? {
        val target = todayAtMs(timeText, nowMs) ?: return null
        return if (fired || target <= nowMs) target + DAY_MS else target
    }

    /**
     * 条目下一次还会发生的时刻（毫秒）——「下次执行」用。
     * `planNextAt` 是当天账号计划里剩余未尝试账号的最早 `at`（调用方从计划注入；
     * 只有 `accountPlanDate == today` 时才被采用，结果不小于 now）。
     */
    fun nextRunAt(
        schedule: AutoCheckinSchedule,
        nowMs: Long,
        today: String,
        planNextAt: Long? = null,
        servesProvider: (String) -> Boolean = { true },
        declaredTimeOf: (String) -> String? = { declaredTime(it) },
    ): Long? {
        var earliest: Long? = if (schedule.accountPlanDate == today) {
            planNextAt?.let { maxOf(it, nowMs) }
        } else {
            null
        }
        for (provider in schedule.providers) {
            if (!servesProvider(providerId(provider))) continue
            val fired = mainFired(schedule, provider, today)
            if (!fired && schedule.accountPlanDate == today) continue
            val at = nextOccurrence(effectiveTime(schedule, provider, declaredTimeOf), fired, nowMs) ?: continue
            earliest = earliest?.let { minOf(it, at) } ?: at
        }
        val retry = retryNextAt(schedule, nowMs, today, servesProvider, declaredTimeOf)
        if (retry != null) earliest = earliest?.let { minOf(it, retry) } ?: retry
        return earliest
    }

    /**
     * 补签轮的下一次时刻；`retryTime` 为空（关闭补签）给 null。
     * 某家今天没补过：窗口未到给窗口时刻，否则就是现在（等下一个 tick）；
     * 已补过：顺延到明天同一时刻；`main_fired` 为假且目标时刻已到 → 跳过该家。
     */
    fun retryNextAt(
        schedule: AutoCheckinSchedule,
        nowMs: Long,
        today: String,
        servesProvider: (String) -> Boolean = { true },
        declaredTimeOf: (String) -> String? = { declaredTime(it) },
    ): Long? {
        if (schedule.retryTime.isEmpty()) return null
        var earliest: Long? = null
        for (provider in schedule.providers) {
            if (!servesProvider(providerId(provider))) continue
            val time = providerRetryTime(schedule, provider, declaredTimeOf) ?: continue
            val target = todayAtMs(time, nowMs) ?: continue
            val pending = !firedOn(schedule.lastRetriedProviders, provider, today)
            if (pending && !mainFired(schedule, provider, today) && target <= nowMs) continue
            val next = if (pending) maxOf(target, nowMs) else target + DAY_MS
            earliest = earliest?.let { minOf(it, next) } ?: next
        }
        return earliest
    }

    // ─── 随机 / 每日计划时刻选择（上游 account_plan::random_time / prepare 核心） ──

    /**
     * 在 `[startMs, endMs]` 闭区间内等概率取一个毫秒时刻（`randomU64 % slots`）。
     * `end < start` 时 slots 按 1 处理（返回 start）。随机源由调用方注入。
     */
    fun randomTime(startMs: Long, endMs: Long, randomU64: ULong): Long {
        val span = if (endMs >= startMs) endMs - startMs else 0L
        val slots = span.toULong() + 1uL
        return startMs + (randomU64 % slots).toLong()
    }

    fun randomTime(startMs: Long, endMs: Long, randomSource: () -> ULong): Long =
        randomTime(startMs, endMs, randomSource())

    /**
     * 单个账号在当天窗口内的计划时刻（上游 `account_plan::prepare` 的 `at` 选择）。
     *
     * 每日窗口：
     * - 已有且未改窗口且仍在 `[windowStart, windowEnd]` 内 → 保持原时刻（不重抽）；
     * - 已尝试（attemptedAt 非空）→ 保持原时刻；
     * - `completed` → `windowStart`；
     * - 否则在 `[max(start, min(now, end)), end]` 随机。
     *
     * 滚动窗口（`rollingUntilMs` 非空，仅普通平台）：
     * - `until > end` → `at = until`（今天窗口已过，等下次滚动）；
     * - 否则窗口起点 `ws = max(until, start)`：已尝试 → 原时刻（缺省 `ws`）；
     *   未改窗口且原时刻在 `[ws, end]` → 保持；否则在 `[max(ws, min(now, end)), end]` 随机。
     *
     * `windowChanged` 表示本轮该家窗口相对已有计划发生了变化（上游 `changed` 集合）。
     */
    fun planAt(
        windowStartMs: Long,
        windowEndMs: Long,
        nowMs: Long,
        randomU64: ULong,
        completed: Boolean = false,
        rollingUntilMs: Long? = null,
        existingAtMs: Long? = null,
        existingAttempted: Boolean = false,
        existingProviderMatches: Boolean = true,
        windowChanged: Boolean = false,
    ): Long {
        val end = windowEndMs
        if (rollingUntilMs != null) {
            if (rollingUntilMs > end) return rollingUntilMs
            val windowStart = maxOf(rollingUntilMs, windowStartMs)
            val existingAt = if (existingProviderMatches) existingAtMs else null
            if (existingAttempted && existingProviderMatches) return existingAt ?: windowStart
            if (existingAt != null && !windowChanged && existingAt in windowStart..end) return existingAt
            val lower = maxOf(windowStart, minOf(nowMs, end))
            return randomTime(lower, end, randomU64)
        }
        val existingAt = if (existingProviderMatches) existingAtMs else null
        if (existingAttempted && existingAt != null) return existingAt
        if (existingAt != null && !windowChanged && existingAt in windowStartMs..windowEndMs) return existingAt
        if (completed) return windowStartMs
        val lower = maxOf(windowStartMs, minOf(nowMs, windowEndMs))
        return randomTime(lower, windowEndMs, randomU64)
    }

    // ─── 重试配置 / 名单 / 次数记账（上游 retry.rs） ─────────────────────

    /** 重试间隔毫秒：条目缺失→10 分钟；`retryGapMinutes <= 0`→0（关闭）；否则分钟×60000（饱和）。 */
    fun gapMsOf(schedule: AutoCheckinSchedule?): Long {
        if (schedule == null) return DEFAULT_RETRY_GAP_MS
        if (schedule.retryGapMinutes <= 0) return 0L
        val minutes = schedule.retryGapMinutes.toLong()
        return if (minutes > Long.MAX_VALUE / 60_000L) Long.MAX_VALUE else minutes * 60_000L
    }

    /** 每账号每天最多重试次数；缺省 3。 */
    fun limitOf(schedule: AutoCheckinSchedule?): Int = schedule?.retryLimit ?: DEFAULT_RETRY_LIMIT

    /** 取当天的 `lastResult`；日期不是 `today` 或缺失给 null。 */
    fun todayOf(previous: JsonObject?, today: String): JsonObject? {
        val date = stringField(previous, "date") ?: return null
        return if (date == today) previous else null
    }

    /** 当天的「已重试几次」记账：`retryAttempts` 对象，负数与非法值一律当 0，非法条目丢弃。 */
    fun attemptsOf(previous: JsonObject?): Map<String, Int> {
        val obj = previous?.get("retryAttempts") as? JsonObject ?: return emptyMap()
        val out = sortedMapOf<String, Int>()
        for ((id, raw) in obj) {
            val count = longFieldValue(raw) ?: continue
            out[id] = count.coerceAtLeast(0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
        return out
    }

    /**
     * 今天该重试的账号（升序）；没有可重试的或重试关闭给 null。
     * 只认当天的记账；`attempts[id] < limit`（没有记账视为未达上限）且 `at <= now`。
     */
    fun dueAccountsScoped(previous: JsonObject?, nowMs: Long, gapMs: Long, limit: Int): List<String>? {
        if (gapMs <= 0 || limit <= 0) return null
        val prev = todayOf(previous, beijingDateKey(nowMs)) ?: return null
        val attempts = attemptsOf(prev)
        val retry = prev["retryAccounts"] as? JsonObject ?: return null
        val due = retry.entries
            .filter { (id, _) -> attempts[id]?.let { it < limit } ?: true }
            .filter { (_, raw) -> longFieldValue(raw)?.let { it <= nowMs } ?: false }
            .map { it.key }
            .sorted()
        return due.ifEmpty { null }
    }

    /** 今天重试名单里仍在等的最早时刻；次数已用完的账号不参与（无则 null）。 */
    fun nextAt(result: JsonObject?, today: String, limit: Int): Long? {
        val current = todayOf(result, today) ?: return null
        val attempts = attemptsOf(current)
        val retry = current["retryAccounts"] as? JsonObject ?: return null
        return retry.entries
            .filter { (id, _) -> attempts[id]?.let { it < limit } ?: true }
            .mapNotNull { (_, raw) -> longFieldValue(raw) }
            .minOrNull()
    }

    /** 今天次数已用尽（`count >= limit`）的账号（升序）；limit <= 0 或跨天给空。 */
    fun exhaustedAccounts(previous: JsonObject?, limit: Int, today: String): List<String> {
        if (limit <= 0) return emptyList()
        val prev = todayOf(previous, today) ?: return emptyList()
        return attemptsOf(prev).filterValues { it >= limit }.keys.sorted()
    }

    /**
     * 一行结果之后：是否放回「等窗口重试」名单以及何时重试（毫秒）。
     * 顺序与上游 `retry_at` 一致：有报错/当日已完成 → 否；非待领取 → 否；
     * claim 带 `retryAt` → 取 `max(at, now + 30s)`（<=0 则否，绝不再回落到
     * 间隔/平台默认）；限时活动 → 否；Qoder 国际版窗口（北京时间 10:00）前 →
     * `max(window, now + gap)`，之后 → 否；CodeArts → `now + gap`；其余 → 否。
     */
    fun retryAt(facts: RetryRowFacts, nowMs: Long, gapMs: Long): Long? {
        if (!facts.error.isNullOrBlank() || facts.dayCompleted) return null
        if (!facts.claimPending) return null
        if (facts.retryAtPresent) {
            val at = facts.retryAtMs
            return if (at != null && at > 0) maxOf(at, nowMs + RETRY_AT_MIN_DELAY_MS) else null
        }
        if (facts.targetIsCampaign) return null
        val provider = facts.provider ?: return null
        if (provider == QODER_INTL) {
            val window = todayAtMs(QODER_WINDOW_OPEN, nowMs) ?: return null
            return if (nowMs < window) maxOf(window, nowMs + gapMs) else null
        }
        if (provider == CODEARTS) return nowMs + gapMs
        return null
    }

    /** 结果行的稳定键：优先非空字符串 `entryKey`（活动行），否则字符串 `id`。 */
    fun retryRowKey(row: JsonObject): String? {
        val entryKey = (row["entryKey"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (!entryKey.isNullOrEmpty()) return entryKey
        return (row["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    }

    /**
     * 一轮执行结果并入条目 `lastResult`（上游 `retry::merge` 的纯移植，`nowMs` 决定当天）。
     *
     * 1. 基线永远是「当天上一轮」的 `retryAccounts` 与 `retryAttempts`；跨天作废。
     * 2. 重试关闭（gap<=0 或 limit<=0）→ 名单清空。
     * 3. `retried != null`：这些 id 先摘出名单；仅 `Round.WINDOW && limit > 0` 时次数 +1。
     * 4. `previousToday != null && retried != null`：`succeeded/active/failedCount/total/skipped`
     *    与上一轮饱和相加；`failed` = 上一轮 + 本轮，截断到 5 条。
     * 5. 遍历 `result.results`：`retryRowKey(row)` 为空则跳过；先摘名单；
     *    `facts.dayCompleted` → 次数记账一并删除并跳过；重试关闭或次数 `>= limit` → 不放回；
     *    `retryAt(facts, nowMs, gapMs)` 非空 → 放回并记下时刻。
     * 6. 次数裁剪：只留「仍在名单里」或「次数 >= limit」的账号。
     *
     * `facts` 由调用方解析结果行（error / claim 状态 / provider / dayCompleted），
     * 从而本函数不做账号存储或 JSON 结构推断。
     */
    fun mergeSummary(
        summary: JsonObject,
        result: JsonObject,
        previous: JsonObject?,
        retried: List<String>?,
        config: RetryConfig,
        nowMs: Long,
        facts: (id: String, row: JsonObject) -> RetryRowFacts,
    ): JsonObject {
        val today = beijingDateKey(nowMs)
        val previousToday = todayOf(previous, today)
        val retry = sortedMapOf<String, Long>()
        (previousToday?.get("retryAccounts") as? JsonObject)?.forEach { (id, raw) ->
            longFieldValue(raw)?.let { retry[id] = it }
        }
        val attempts = sortedMapOf<String, Int>()
        if (previousToday != null) attempts.putAll(attemptsOf(previousToday))
        val retryEnabled = config.gapMs > 0 && config.limit > 0
        if (!retryEnabled) retry.clear()
        if (retried != null) {
            for (id in retried) {
                retry.remove(id)
                if (config.round == Round.WINDOW && config.limit > 0) {
                    val count = attempts[id] ?: 0
                    attempts[id] = if (count == Int.MAX_VALUE) count else count + 1
                }
            }
        }
        val fields = LinkedHashMap<String, JsonElement>(summary)
        if (previousToday != null && retried != null) {
            for (key in COUNTER_KEYS) {
                val before = unsignedLongField(previousToday, key)
                val current = unsignedLongField(summary, key)
                fields[key] = JsonPrimitive(saturatingAdd(before, current))
            }
            val failures = ArrayList<JsonElement>()
            (previousToday["failed"] as? JsonArray)?.let { failures.addAll(it) }
            (summary["failed"] as? JsonArray)?.let { failures.addAll(it) }
            fields["failed"] = JsonArray(failures.take(5))
        }
        val rows = result["results"] as? JsonArray
        if (rows != null) {
            for (element in rows) {
                val row = element as? JsonObject ?: continue
                val id = retryRowKey(row) ?: continue
                retry.remove(id)
                val rowFacts = facts(id, row)
                if (rowFacts.dayCompleted) {
                    attempts.remove(id)
                    continue
                }
                if (!retryEnabled) continue
                val count = attempts[id]
                if (count != null && count >= config.limit) continue
                val at = retryAt(rowFacts, nowMs, config.gapMs)
                if (at != null) retry[id] = at
            }
        }
        val keptAttempts = sortedMapOf<String, Int>()
        for ((id, count) in attempts) {
            if (retry.containsKey(id) || count >= config.limit) keptAttempts[id] = count
        }
        fields["retryAccounts"] = JsonObject(retry.mapValues { (_, at) -> JsonPrimitive(at) as JsonElement })
        fields["retryAttempts"] = JsonObject(keptAttempts.mapValues { (_, count) -> JsonPrimitive(count) as JsonElement })
        return JsonObject(fields)
    }

    // ─── JSON 小工具（仅本模块内部） ─────────────────────────────────────

    private fun asPrimitiveValue(element: JsonElement?): JsonPrimitive? =
        (element as? JsonPrimitive)?.takeIf { !it.isString }

    private fun stringField(obj: JsonObject?, key: String): String? =
        (obj?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun longFieldValue(element: JsonElement?): Long? =
        asPrimitiveValue(element)?.content?.toLongOrNull()

    private fun unsignedLongField(obj: JsonObject, key: String): Long =
        longFieldValue(obj[key])?.takeIf { it >= 0 } ?: 0L

    private fun saturatingAdd(a: Long, b: Long): Long =
        if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
}
