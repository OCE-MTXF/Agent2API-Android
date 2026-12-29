package com.agent2api.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 自动签到的「调度决策」纯逻辑层：移植自上游 v3.7.6
 * `desktop-tauri/src-tauri/server/src/server/core/auto_checkin/scheduler.rs`（tick / schedule 循环）
 * 与 `.../auto_checkin/state.rs`（对外状态里与调度相关的聚合口径）。
 *
 * 本文件只做编排/投影，不重复实现下面这些已被其他纯模块承接的规则（输入全部由调用方预算好）：
 * - `checkin_schedules` / `account_plan` / `target`（条目 CRUD、区间规划、滚动窗口、逐家进度）；
 * - `auto_checkin/times`（生效时刻、区间结束、main_fired、next_occurrence、补签时刻）；
 * - `auto_checkin/retry`（窗口重试的账号集合、次数/上限、exhausted_accounts）；
 * - 主开关持久化、插件 host、账号存储、执行器与通知。
 *
 * 上游语义（逐条保留）：
 * - `tick()`：主开关关闭直接返回；按 `list()` 顺序遍历条目（`planned_schedules` 保序）；
 *   每条先判 `account_plan.due(now)` 非空 → 触发计划内执行；否则判窗口重试
 *   `retry::due_accounts_scoped(...)` 为 Some → 触发窗口重试；否则判
 *   `times::retry_due_providers(...)` 非空 → 触发补签（source 用 `makeup`，不是 `schedule`）。
 *   每个条目一次 tick 只走一个分支（上游 `continue`）。
 * - 执行原因字符串：滚动窗口 `滚动窗口签到（{label}）`；区间随机
 *   `区间随机签到（{label} · {effective_time}–{effective_end}）`；窗口重试
 *   `窗口重试（{label}）`；补签 `补签（{label}）`。label 为空时上游 `display_label`
 *   回退到条目 time，由调用方传入已回退的 [TickScheduleInput.displayLabel]。
 * - 睡眠间隔：主开关开 → 启用的条目里取 `account_plan.next_at()`，`(at - now)` 夹在
 *   `[250, 30000]` 毫秒，取最小；没有候选（或主开关关）→ 30000 毫秒（[TICK_MS]）。
 * - 状态：条目 `lastFiredToday` = `pending_providers(today)` 为空；条目 `nextRunAt` 仅当
 *   `master && enabled` 时 = `min(if retry_gap_minutes > 0 { retry::next_at(...) } else None,
 *   times::next_run_at(...))`，否则 None；顶层 `nextRunAt` 仅当 master 时 = 各条目
 *   `nextRunAt`（非空）的最小值；`retryCount` 仅当 `retry_gap_minutes > 0 && retry_limit > 0`
 *   且 `lastResult.date == today` 时 = `retryAccounts` 对象键数；兼容视图的默认条目取
 *   `id == "default"` → 第一条 → （删光时调用方合成的缺省条目）；逐家行
 *   `firedToday = !pendingProviders.contains(id)`。
 *
 * 上游没有「按星期几」的签到日程：签到日程是「每天 + 北京时间日期键 + HH:MM 区间」，
 * 按周执行属于账号预热（`account_warmup/config.rs`）与限流器时段（`limiter/schedule.rs`），
 * 不在自动签到模型内；本模块不引入上游不存在的星期字段。时区换算（北京时间 UTC+8）
 * 由上层按 `date_key` 预算成 [TickScheduleInput] 的 due/next 字段与 `today`。
 */
const val TICK_MS: Long = 30_000L

/** 上游 `schedule()` 睡眠延时下限：`(at - now).clamp(250, TICK_MS)` 的 250。 */
const val TICK_MIN_DELAY_MS: Long = 250L

/** 上游 `auto_checkin::DEFAULT_TIME`。 */
const val CHECKIN_DEFAULT_TIME: String = "00:01"

/** 上游 `auto_checkin::times::DEFAULT_RETRY_TIME`。 */
const val CHECKIN_DEFAULT_RETRY_TIME: String = "00:10"

/** 上游 `checkin_schedules::DEFAULT_SCHEDULE_ID`。 */
const val CHECKIN_DEFAULT_SCHEDULE_ID: String = "default"

/** 上游补签执行使用的 source（记录页「定时补签」筛选依赖它，不能写成 schedule）。 */
const val CHECKIN_SOURCE_SCHEDULE: String = "schedule"
const val CHECKIN_SOURCE_MAKEUP: String = "makeup"

/** 兼容视图缺省条目的固定基础值（上游 `state.rs` 的 `fallback`）。 */
data class CheckinCompatDefaults(
    val id: String = CHECKIN_DEFAULT_SCHEDULE_ID,
    val label: String = "",
    val enabled: Boolean = false,
    val time: String = CHECKIN_DEFAULT_TIME,
    val timeEnd: String = "00:10",
    val retryTime: String = CHECKIN_DEFAULT_RETRY_TIME,
    val retryGapMinutes: Int = 10,
    val retryLimit: Int = 3,
) {

    companion object {
        @JvmField
        val INSTANCE: CheckinCompatDefaults = CheckinCompatDefaults()
    }
}

/**
 * tick 决策所需的单条目视图。保持上游字段顺序无意义（Kotlin data class 按属性名），
 * 但所有 `*Due*` / `*NextAtMs` / `displayLabel` 都是调用方用同一时刻 `now` 预先算好的：
 *
 * - [plannedDueAccountIds] ← `account_plan::due(now).map { it.id }`（保序）
 * - [planNextAtMs] ← `schedule.account_plan.next_at()`
 * - [windowRetryDue] ← `retry::due_accounts_scoped(last_result, now_ms, retry::gap_ms_of(Some(schedule)), retry::limit_of(Some(schedule))).is_some()`
 * - [retryNextAtMs] ← `retry::next_at(last_result, today, schedule.retry_limit)`（仅 gap > 0 时上游才采用）
 * - [scheduleNextRunAtMs] ← `times::next_run_at(schedule, now, today)`
 * - [retryExhaustedAccountIds] ← `retry::exhausted_accounts(last_result, schedule.retry_limit)`
 * - [pendingProviders] ← `times::pending_providers(schedule, today)`（保序）
 */
data class TickScheduleInput(
    val id: String,
    val enabled: Boolean = true,
    val displayLabel: String = "",
    val retryGapMinutes: Int = 10,
    val retryLimit: Int = 3,
    val plannedDueAccountIds: List<String> = emptyList(),
    val planNextAtMs: Long? = null,
    val windowRetryDue: Boolean = false,
    val retryNextAtMs: Long? = null,
    val scheduleNextRunAtMs: Long? = null,
    val retryExhaustedAccountIds: List<String> = emptyList(),
    val pendingProviders: List<String> = emptyList(),
)

/** 一次 tick 里对某个启用条目命中的分支（上游每个条目 `continue`，故每条目最多一个决策）。 */
sealed interface TickDecision {
    val scheduleId: String
    val source: String
    val reason: String

    /** 计划内执行：`fire_planned(id, "schedule")`；[accountIds] 为 `account_plan.due(now)` 的账号顺序。 */
    data class PlannedFire(
        override val scheduleId: String,
        val accountIds: List<String>,
    ) : TickDecision {
        override val source: String get() = CHECKIN_SOURCE_SCHEDULE
        override val reason: String get() = ""
    }

    /** 窗口重试：`fire_for(reason, Some(id), "schedule")`，重新走该条目对应目标，不限定账号集合。 */
    data class WindowRetry(
        override val scheduleId: String,
        override val reason: String,
    ) : TickDecision {
        override val source: String get() = CHECKIN_SOURCE_SCHEDULE
    }

    /** 定时补签：`fire_scoped(reason, Some(id), "makeup", Some(due), Some("00:10"))`。 */
    data class Makeup(
        override val scheduleId: String,
        val providers: List<String>,
        override val reason: String,
    ) : TickDecision {
        override val source: String get() = CHECKIN_SOURCE_MAKEUP
    }
}

/** 上游 `state.rs` 中单个条目的状态投影（只含本模块负责的字段）。 */
data class ScheduleTickView(
    val scheduleId: String,
    val pendingProviders: List<String>,
    val firedToday: Boolean,
    val nextRunAtMs: Long?,
    val retryCount: Int,
    val retryExhaustedAccounts: List<String>,
)

/**
 * 上游 `AutoCheckin::tick()` 的纯决策版本：主开关关 → 无决策；主开关开 → 按输入顺序遍历，
 * 跳过未启用条目；每个启用条目按「计划内执行 → 窗口重试 → 补签」的优先级命中第一个。
 *
 * `now`、`today` 不在此处求值：调用方必须用同一个时刻预算 [TickScheduleInput] 的各字段。
 * 补签家清单来自 `times::retry_due_providers(schedule, now, today)`，本模块不重算它：
 * 为避免把补签结果混进 [TickScheduleInput.pendingProviders]（那是「今天还没跑」的全集），
 * 补签家按条目 id 放在 [makeupDueProviders] 里单独传入。
 *
 * 上游 tick 循环里每条目都会重取一次 `times::now()`；重启/休眠/改时钟后重新按持久化计划
 * 判断属于运行层职责（每轮 tick 重新调用本函数即可）。
 */
fun decideTick(
    masterEnabled: Boolean,
    schedules: List<TickScheduleInput>,
    makeupDueProviders: Map<String, List<String>> = emptyMap(),
): List<TickDecision> {
    if (!masterEnabled) return emptyList()
    val out = ArrayList<TickDecision>(schedules.size)
    for (schedule in schedules) {
        if (!schedule.enabled) continue
        if (schedule.plannedDueAccountIds.isNotEmpty()) {
            out += TickDecision.PlannedFire(schedule.id, schedule.plannedDueAccountIds.toList())
        } else if (schedule.windowRetryDue) {
            out += TickDecision.WindowRetry(schedule.id, windowRetryReason(schedule.displayLabel))
        } else {
            val due = makeupDueProviders[schedule.id].orEmpty()
            if (due.isNotEmpty()) {
                out += TickDecision.Makeup(schedule.id, due.toList(), makeupReason(schedule.displayLabel))
            }
        }
    }
    return out
}

/** 上游 `format!("窗口重试（{}）", display_label)`。 */
fun windowRetryReason(displayLabel: String): String = "窗口重试（$displayLabel）"

/** 上游 `format!("补签（{}）", display_label)`。 */
fun makeupReason(displayLabel: String): String = "补签（$displayLabel）"

/**
 * 上游 `fire_planned` 里的执行原因选择：
 * `if planned.at > window.End() (unwrap_or(i64::MAX)) { 滚动窗口签到 } else { 区间随机签到 }`。
 * [windowEndMs] 传 `account_plan.windows[provider]` 的右端（调用方已按生效时刻与条目 spread 算好）；
 * 缺失时上游回退 `i64::MAX`，即走区间随机。
 */
fun plannedFireReason(
    displayLabel: String,
    plannedAtMs: Long,
    windowEndMs: Long?,
    effectiveTime: String,
    effectiveEnd: String,
): String {
    return if (plannedAtMs > (windowEndMs ?: Long.MAX_VALUE)) {
        "滚动窗口签到（$displayLabel）"
    } else {
        "区间随机签到（$displayLabel · $effectiveTime–$effectiveEnd）"
    }
}

/**
 * 上游 `auto_checkin::schedule()` 循环每次醒来前的睡眠延时（毫秒）：
 * 主开关开 → 启用条目中 `account_plan.next_at()` 非空者逐个 `(at - now).clamp(250, 30000)` 后取最小；
 * 没有候选或主开关关 → [TICK_MS]（30000）。
 */
fun nextTickDelayMs(masterEnabled: Boolean, nowMs: Long, schedules: List<TickScheduleInput>): Long {
    if (!masterEnabled) return TICK_MS
    var best: Long? = null
    for (schedule in schedules) {
        if (!schedule.enabled) continue
        val at = schedule.planNextAtMs ?: continue
        val delay = (at - nowMs).coerceIn(TICK_MIN_DELAY_MS, TICK_MS)
        if (best == null || delay < best) best = delay
    }
    return best ?: TICK_MS
}

/**
 * 条目级 `nextRunAt`：仅当 `master && schedule.enabled`；否则 None。
 * 启用时 = `min(retry::next_at(...) 仅当 retry_gap_minutes > 0, times::next_run_at(...))`；
 * 两者皆 None → None。`retry_limit <= 0` 不会让条目级 nextRunAt 变成 None（上游只在重试 runner
 * 与实际重试里尊重上限；状态投影只按 `retry_gap_minutes > 0` 决定是否纳入 retry::next_at）。
 */
fun nextRunAtForEntry(
    masterEnabled: Boolean,
    enabled: Boolean,
    retryGapMinutes: Int,
    retryNextAtMs: Long?,
    scheduleNextRunAtMs: Long?,
): Long? {
    if (!(masterEnabled && enabled)) return null
    val retry = if (retryGapMinutes > 0) retryNextAtMs else null
    val candidates = listOfNotNull(retry, scheduleNextRunAtMs)
    return candidates.minOrNull()
}

/** 顶层兼容字段 `nextRunAt`：主开关关 → None；否则各条目 `nextRunAt`（非空）的最小值，皆空 → None。 */
fun aggregateNextRunAt(masterEnabled: Boolean, entryNextRunAtMs: List<Long?>): Long? {
    if (!masterEnabled) return null
    return entryNextRunAtMs.filterNotNull().minOrNull()
}

/**
 * 条目级 `retryCount`：只有 `retry_gap_minutes > 0 && retry_limit > 0` 且
 * `last_result.date == today` 时才数 `last_result.retryAccounts` 对象的键数；否则 0。
 * date 必须为 JSON 字符串（数字/缺失都算不匹配，对齐上游 `Value::as_str`）。
 */
fun retryCountForEntry(
    lastResult: JsonObject?,
    today: String,
    retryGapMinutes: Int,
    retryLimit: Int,
): Int {
    if (retryGapMinutes <= 0 || retryLimit <= 0) return 0
    if (lastResult == null) return 0
    if (jsonString(lastResult, "date") != today) return 0
    val accounts = lastResult["retryAccounts"] as? JsonObject ?: return 0
    return accounts.size
}

/** 上游逐家行 `firedToday = !pendingProviders.contains(id)`。 */
fun providerFiredToday(providerId: String, pendingProviders: List<String>): Boolean =
    !pendingProviders.contains(providerId)

/**
 * 兼容视图「默认条目」的选择：显式 `id == "default"` 优先（即便不在首位）→ 第一条 → None
 * （None 表示列表为空，上游此时投影到合成的 fallback 条目：[CheckinCompatDefaults]）。
 */
fun defaultCompatScheduleId(ids: List<String>): String? =
    if (ids.contains(CHECKIN_DEFAULT_SCHEDULE_ID)) CHECKIN_DEFAULT_SCHEDULE_ID else ids.firstOrNull()

/**
 * 上游 `state.rs` 的单个条目状态投影：`firedToday = pendingProviders.isEmpty()`；
 * `nextRunAt`、`retryCount` 按上面的口径；`retryExhaustedAccounts` 原样透传
 * （`retry::exhausted_accounts(last_result, schedule.retry_limit)` 已由调用方算好）。
 */
fun buildScheduleTickView(
    schedule: TickScheduleInput,
    masterEnabled: Boolean,
    today: String,
    lastResult: JsonObject?,
): ScheduleTickView {
    val pending = schedule.pendingProviders.toList()
    return ScheduleTickView(
        scheduleId = schedule.id,
        pendingProviders = pending,
        firedToday = pending.isEmpty(),
        nextRunAtMs = nextRunAtForEntry(
            masterEnabled = masterEnabled,
            enabled = schedule.enabled,
            retryGapMinutes = schedule.retryGapMinutes,
            retryNextAtMs = schedule.retryNextAtMs,
            scheduleNextRunAtMs = schedule.scheduleNextRunAtMs,
        ),
        retryCount = retryCountForEntry(
            lastResult = lastResult,
            today = today,
            retryGapMinutes = schedule.retryGapMinutes,
            retryLimit = schedule.retryLimit,
        ),
        retryExhaustedAccounts = schedule.retryExhaustedAccountIds.toList(),
    )
}

/** 上游兼容视图的默认条目投影：取 [defaultCompatScheduleId] 对应条目；列表为空 → 合成 fallback 的 id。 */
fun compatDefaultId(ids: List<String>): String = defaultCompatScheduleId(ids) ?: CHECKIN_DEFAULT_SCHEDULE_ID

private fun jsonString(obj: JsonObject, key: String): String? {
    val primitive = obj[key] as? JsonPrimitive ?: return null
    if (!primitive.isString) return null
    return primitive.content
}
