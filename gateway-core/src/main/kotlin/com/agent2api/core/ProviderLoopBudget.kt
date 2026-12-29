package com.agent2api.core

import com.agent2api.provider.UpstreamErrorClass

/**
 * 提供商循环（provider loop）中**纯预算/计费决策**的 Kotlin 移植。
 *
 * 移植自桌面版 `server/core/upstream/provider_loop/budget.rs`（3.7.6），
 * 只取「预算怎么扣、建议给不给、日志怎么写」这些纯判定；编排层（重发循环、
 * 换号顺延 `defer_to_next_account`、429 限额路径、出站轮换）不在本文件范围，
 * 详见 `android/.scratch/team/reports/provider-loop-budget.md` 的 deferred 清单。
 *
 * 安全口径（与上游一致）：
 *  - 原地重发预算（[RetryBudget]）与换号预算（[SwitchBudget]）是**两套独立预算**，
 *    互不抵扣；429 限额路径也不走换号预算。
 *  - `total` 只用于日志「第 n/N 次」，判定看 `remaining` / `limit_for`。
 *  - 预算耗尽仍允许那次**首发**（首发不扣预算）。
 *
 * 纯 Kotlin：无 I/O、无 Android 依赖、无时钟读取；时间一律由调用方以毫秒传入。
 */
object ProviderLoopBudget {
    // ── 常量（budget.rs / config::types）────────────────────────

    /** 瞬时 HTTP 状态码：只收 408 与 5xx（budget.rs:270）。**不含 429**（那是限额，走冷却+换号）。 */
    val TRANSIENT_RETRY_STATUSES: Set<Int> = setOf(408, 500, 502, 503, 504)

    /** 按请求体字节数拒收：重发同一份字节必然同一个失败 ⇒ 不进原地重发（budget.rs:278）。 */
    val PAYLOAD_SIZE_REJECTION_STATUSES: Set<Int> = setOf(413)

    /** 按「路由 / 模型名」拒收（issue #255）：同账号重发必得同一个 404 ⇒ 不进原地重发（budget.rs:292）。 */
    val DETERMINISTIC_NOT_FOUND_STATUSES: Set<Int> = setOf(404)

    /** 同一账号原地重发次数默认值：失败后再试 3 次（config/types.rs `DEFAULT_RETRY_COUNT`）。 */
    const val DEFAULT_RETRY_COUNT: Int = 3

    /** 换账号次数默认值（config/types.rs `DEFAULT_RETRY_SWITCH_COUNT`）。 */
    const val DEFAULT_RETRY_SWITCH_COUNT: Int = 32

    /** 重试间隔默认值：5 秒（config/types.rs `DEFAULT_RETRY_INTERVAL_SECONDS`）。 */
    const val DEFAULT_RETRY_INTERVAL_SECONDS: Long = 5L

    /** 错误策略「累计等待上限」默认值：30 秒（config/error_policy_types.rs `ErrorSettings::default`）。 */
    const val DEFAULT_WAIT_BUDGET_SECONDS: Long = 30L

    /** 「指定错误码直接换号」默认名单只有 402（config/types.rs `DEFAULT_NO_RETRY_CODES`）。 */
    const val DEFAULT_NO_RETRY_STATUS: Int = 402

    /** 规则覆盖重发次数/间隔时，等待预算最多扩到 300 秒（budget.rs:122 的 `needed.min(300_000)`）。 */
    const val WAIT_BUDGET_OVERRIDE_CAP_MS: Long = 300_000L

    /** 轮询出网档 429 时原地换出口的次数上限（budget.rs:300）。 */
    const val MAX_ROTATE_EXIT_RETRIES: Int = 3

    // ── 饱和运算（对应 Rust `u64::saturating_*`；入参按非负处理）──

    /** 非负饱和加法：溢出钳到 [Long.MAX_VALUE]，负数按 0 处理。 */
    fun saturatingAdd(a: Long, b: Long): Long {
        val x = a.coerceAtLeast(0L)
        val y = b.coerceAtLeast(0L)
        return if (x > Long.MAX_VALUE - y) Long.MAX_VALUE else x + y
    }

    /** 非负饱和减法：下溢钳到 0。 */
    fun saturatingSubtract(a: Long, b: Long): Long {
        val x = a.coerceAtLeast(0L)
        val y = b.coerceAtLeast(0L)
        return if (x <= y) 0L else x - y
    }

    /** 非负饱和乘法：溢出钳到 [Long.MAX_VALUE]，任一非正数结果为 0。 */
    fun saturatingMultiply(a: Long, b: Long): Long {
        if (a <= 0L || b <= 0L) return 0L
        if (a > Long.MAX_VALUE / b) return Long.MAX_VALUE
        return a * b
    }

    // ── 换号预算（budget.rs:170 `take_switch`）──────────────────

    /**
     * 换账号前扣一次预算：还能换返回 `allowed=true` 并给出扣减后的余量；
     * 已经换满返回 `allowed=false`（不产生负数）。所有失败顺延都计入同一份上限，
     * 429 也不例外。耗尽时的终端日志由编排层负责，措辞见 [switchExhaustedMessage]。
     */
    fun takeSwitch(switchesLeft: Int, total: Int): SwitchTake {
        val left = switchesLeft.coerceAtLeast(0)
        return if (left == 0) SwitchTake(false, 0) else SwitchTake(true, left - 1)
    }

    /** 换号预算耗尽的唯一终端落点日志（budget.rs:174），供编排层在 `takeSwitch` 拒绝时打出。 */
    fun switchExhaustedMessage(total: Int): String =
        "⚠️ 换账号次数已用尽（最多 $total 个），不再顺延，返回本次错误"

    // ── 「指定错误码直接换号」（budget.rs:314 `direct_switch_status`）──

    /**
     * 这次的失败状态码是否命中「指定错误码直接换号」名单（设置页「通用 → 请求重试」）。
     * `status` 是宽形态（`i64`）：负值 / 越界不可能是 HTTP 状态码，按「不在名单」处理。
     * 传输层失败没有上游状态码，不走本判定。
     */
    fun directSwitchStatus(status: Long, settings: RetrySettings = RetrySettings()): Boolean {
        if (status < 0L || status > 65535L) return false
        return settings.noRetry(status.toInt())
    }

    // ── 退避建议（budget.rs:325/340/380）────────────────────────

    /**
     * 瞬时 HTTP 错误的统一退避建议（设置页「请求重试」的全局兜底）。
     * `remaining` 是原地重发还剩几次；用尽即返回 `null`，由调用方收敛成终态错误。
     */
    fun transientRetryAdvice(
        status: Int,
        remaining: Int,
        settings: RetrySettings = RetrySettings(),
    ): RetryAdvice? {
        if (remaining <= 0 || status !in TRANSIENT_RETRY_STATUSES) return null
        return RetryAdvice(settings.delayMs(), "上游瞬时错误（HTTP $status）")
    }

    /**
     * 传输层失败（DNS / 代理 / 连接）的统一退避建议：与瞬时 HTTP 错误同一套设置。
     * 上游签名收整个 `UpstreamRequestError`；纯移植只取它的 `reason` 字段
     * （简短形态文案），故这里直接收字符串 —— 适配属于纯化，语义逐字一致。
     */
    fun transportRetryAdvice(
        reason: String,
        remaining: Int,
        settings: RetrySettings = RetrySettings(),
    ): RetryAdvice? {
        if (remaining <= 0) return null
        return RetryAdvice(settings.delayMs(), reason)
    }

    /**
     * 兜底退避建议：**非限额**的上游错误，在换账号之前先在同一账号上重发。
     * 排除项（各有更合适的动作）：`QuotaLimited`（冷却+换号）、`TokenExpired`
     * （刷新凭证后同账号重试）、`ContentBlocked`（换中性提示词重发）、
     * `Fatal` + 413（体积拒收）/ + 404（名字类确定性失败）。判据放在「分类之后」
     * 而不是按状态码硬编码；重发只花一个间隔，换号要烧另一个账号的额度。
     */
    fun fallbackRetryAdvice(
        errorClass: UpstreamErrorClass,
        remaining: Int,
        status: Int,
        settings: RetrySettings = RetrySettings(),
    ): RetryAdvice? {
        if (remaining <= 0) return null
        return when (errorClass) {
            is UpstreamErrorClass.QuotaLimited,
            is UpstreamErrorClass.TokenExpired,
            is UpstreamErrorClass.ContentBlocked -> null

            is UpstreamErrorClass.Fatal ->
                if (status in PAYLOAD_SIZE_REJECTION_STATUSES ||
                    status in DETERMINISTIC_NOT_FOUND_STATUSES
                ) {
                    null
                } else {
                    RetryAdvice(settings.delayMs(), "上游错误（HTTP $status），换账号前先原地重发")
                }
        }
    }

    /** 退避重试的运行日志行（budget.rs:414）：`⚠️ {原因}；{n} 秒后重试（第 {i}/{N} 次）`。 */
    fun retryLogLine(reason: String, delayMs: Long, used: Int, total: Int): String =
        "⚠️ $reason；${delayMs.coerceAtLeast(0L) / 1000} 秒后重试（第 $used/$total 次）"
}

/** [ProviderLoopBudget.takeSwitch] 的结果：是否允许换号 + 扣减后的余量。 */
data class SwitchTake(val allowed: Boolean, val switchesLeft: Int)

/**
 * 换账号预算的可变状态壳（对应上游 `attempt_queue` 里的 `switches_left: usize`）。
 * 与 [RetryBudget] 是两套独立预算，互不抵扣。
 */
class SwitchBudget(
    total: Int = ProviderLoopBudget.DEFAULT_RETRY_SWITCH_COUNT,
    switchesLeft: Int = total,
) {
    /** 本次请求允许换号的总次数（只用于日志文案）。 */
    val total: Int = total.coerceAtLeast(0)

    /** 还能换几个账号；扣到 0 为止，不会变负。 */
    var switchesLeft: Int = switchesLeft.coerceAtLeast(0)
        private set

    /** 还能换返回 `true` 并扣 1；换满返回 `false` 且状态不变。 */
    fun take(): Boolean {
        val result = ProviderLoopBudget.takeSwitch(switchesLeft, total)
        switchesLeft = result.switchesLeft
        return result.allowed
    }
}

/** 「请求重试」设置快照（对应 config/types.rs:716 `RetrySettings`，字段语义逐字一致）。 */
data class RetrySettings(
    /** 同一账号内的原地重发次数（0 = 失败立即换号，不重发）。 */
    val count: Int = ProviderLoopBudget.DEFAULT_RETRY_COUNT,
    /** 换账号的次数上限（0 = 不换号，直接收尾）；按账号计，不分家。 */
    val accountSwitchCount: Int = ProviderLoopBudget.DEFAULT_RETRY_SWITCH_COUNT,
    /** 两次重试之间的间隔（秒）。 */
    val intervalSeconds: Long = ProviderLoopBudget.DEFAULT_RETRY_INTERVAL_SECONDS,
    /** 「指定错误码直接换号」名单（JSON 键 `noRetryStatusCodes`）。 */
    val noRetryCodes: Set<Int> = setOf(ProviderLoopBudget.DEFAULT_NO_RETRY_STATUS),
) {
    /** 间隔的毫秒形态（转发层的 sleep 直接用）；负值按 0 处理。 */
    fun delayMs(): Long = ProviderLoopBudget.saturatingMultiply(intervalSeconds, 1000L)

    /** 同一账号的原地重发预算；负值按 0（防御：负数回绕会让重试变死循环）。 */
    fun resendBudget(): Int = count.coerceAtLeast(0)

    /** 换账号的次数上限（换一次扣一次，扣满即收尾）。 */
    fun switchBudget(): Int = accountSwitchCount.coerceAtLeast(0)

    /** 这个上游状态码是否命中「直接换号」名单。 */
    fun noRetry(status: Int): Boolean = status in noRetryCodes

    companion object {
        val DEFAULT: RetrySettings = RetrySettings()
    }
}

/** 一次退避重发的建议（对应 providers/adapter.rs 的 `RetryAdvice`）。 */
data class RetryAdvice(val delayMs: Long, val reason: String)

// 规则模型直接复用同包 ErrorRules.kt 的 [ErrorRule]（config/error_policy_types.rs 的完整移植，
// resends / intervalSeconds 为 Long?）。本文件不再声明第二份，避免同名 redeclaration；
// 预算只读其中 resends / intervalSeconds 两个可选覆盖字段。

/** 错误策略设置中预算用到的字段子集（对应 config/error_policy_types.rs:104 `ErrorSettings`）。 */
data class ErrorSettings(
    /** 全局原地重发次数基线。 */
    val resends: Int = ProviderLoopBudget.DEFAULT_RETRY_COUNT,
    /** 全局换号次数基线。 */
    val switches: Int = ProviderLoopBudget.DEFAULT_RETRY_SWITCH_COUNT,
    /** 全局重发间隔（秒）。 */
    val intervalSeconds: Long = ProviderLoopBudget.DEFAULT_RETRY_INTERVAL_SECONDS,
    /** 累计等待上限（秒）。 */
    val waitBudgetSeconds: Long = ProviderLoopBudget.DEFAULT_WAIT_BUDGET_SECONDS,
) {
    /** 累计等待上限的毫秒形态。 */
    fun waitBudgetMs(): Long = ProviderLoopBudget.saturatingMultiply(waitBudgetSeconds, 1000L)

    /** 决策生效间隔（毫秒）：规则覆盖优先，否则全局基线（对应 `ErrorDecision::interval_ms`）。 */
    fun intervalMsFor(rule: ErrorRule? = null): Long =
        ProviderLoopBudget.saturatingMultiply((rule?.intervalSeconds ?: intervalSeconds), 1000L)

    /** 由规则（null = 不带覆盖的全局默认规则）+ 本设置构造一次预算判定输入。 */
    fun decision(rule: ErrorRule? = null): ErrorDecision =
        ErrorDecision(rule, intervalMsFor(rule))
}

/** 错误策略快照（对应 config/error_policy.rs 的 `ErrorPolicySnapshot`，预算只读 `settings`）。 */
data class ErrorPolicySnapshot(val settings: ErrorSettings = ErrorSettings()) {
    companion object {
        val DEFAULT: ErrorPolicySnapshot = ErrorPolicySnapshot()
    }
}

/**
 * 一次预算判定输入（对应 core/upstream/error_policy.rs:13 `ErrorDecision` 的预算可见面）。
 * 预算逻辑只读 [rule]（可为 null，等价于不带覆盖的全局规则）的 `resends` /
 * `intervalSeconds` 与 [intervalMs]；动作、冷却、模型等字段归编排层（见 deferred 清单）。
 * 不含规则覆盖时 `intervalMs` 不参与等待预算判定，故基线判定可用 `ErrorDecision()`。
 */
data class ErrorDecision(val rule: ErrorRule? = null, val intervalMs: Long = 0L)

/**
 * **原地重发**的退避预算（budget.rs:39 `RetryBudget`）。
 *
 * 整份请求共用一份：从第一个账号开始扣，扣完后面的账号就不再原地重发 ——
 * 这就是「同一账号重试 N 次」的口径。判定看 `remaining` / `limitFor`；
 * `total` 只用于日志「第 n/N 次」。
 */
class RetryBudget private constructor(
    /** 全局基线总共几次（日志与默认上限用）。 */
    val total: Int,
    remaining: Int,
    usedCount: Int,
    /** 累计等待上限（毫秒）。 */
    val waitBudgetMs: Long,
    waitUsedMs: Long,
    waitRemainingMs: Long,
    /** 零重发锁定：任何规则覆盖都压回 0，等待预算也压回 0。 */
    val zeroLocked: Boolean,
    /** 所属错误策略快照。 */
    val policy: ErrorPolicySnapshot,
    /** 所属模型（元信息，不参与判定；上游同名字段为空串起步）。 */
    val model: String,
) {
    /** 全局基线还剩几次（兼容既有断言；规则覆盖请用 [remainingFor]）。 */
    var remaining: Int = remaining
        private set

    /** 已经扣掉的次数（适配器要这个来写文案）。 */
    var usedCount: Int = usedCount
        private set

    /** 累计已等待的毫秒数。 */
    var waitUsedMs: Long = waitUsedMs
        private set

    /** 基线等待预算还剩的毫秒数（**不含**规则扩量，见 [effectiveWaitBudgetFor]）。 */
    var waitRemainingMs: Long = waitRemainingMs
        private set

    /**
     * 这次决策的重发上限（budget.rs:101 `limit_for`）：零重发锁定压回 0；
     * 规则带 `resends` 覆盖时用规则值；否则用全局基线 [total]。
     */
    fun limitFor(decision: ErrorDecision): Int {
        if (zeroLocked) return 0
        // 上游 `resends.map(|v| v as usize)`；Android 规则字段是 Long?（校验范围 0..10），
        // 先钳到非负 Int 可表示范围，防御异常配置造成负数或回绕。
        val override = decision.rule?.resends
        return if (override != null) override.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt() else total
    }

    /** 这次决策的基线外重发余量：`limitFor - usedCount`，钳到 0（budget.rs:112）。 */
    fun remainingFor(decision: ErrorDecision): Int =
        (limitFor(decision) - usedCount).coerceAtLeast(0)

    /**
     * 这次决策的**生效**等待预算（budget.rs:116；上游私有，移植为只读开放以便
     * 编排层记账与测试）：规则覆盖了次数或间隔时，扩到
     * `max(基线, min(次数×间隔, 300 秒))`；否则用基线；零重发锁定压回 0。
     */
    fun effectiveWaitBudgetFor(decision: ErrorDecision): Long {
        if (zeroLocked) return 0L
        val rule = decision.rule
        if (rule != null && (rule.resends != null || rule.intervalSeconds != null)) {
            val needed = ProviderLoopBudget.saturatingMultiply(
                limitFor(decision).toLong(),
                decision.intervalMs,
            )
            return maxOf(waitBudgetMs, minOf(needed, ProviderLoopBudget.WAIT_BUDGET_OVERRIDE_CAP_MS))
        }
        return waitBudgetMs
    }

    /** 还能不能按这次决策等待后重发（budget.rs:127）：次数未满且累计等待不超生效预算。 */
    fun canWaitFor(decision: ErrorDecision, delayMs: Long): Boolean =
        usedCount < limitFor(decision) &&
            ProviderLoopBudget.saturatingAdd(waitUsedMs, delayMs) <= effectiveWaitBudgetFor(decision)

    /** 扣一次这次决策的重发预算（budget.rs:132）：拒绝时状态完全不变。 */
    fun takeRetryFor(decision: ErrorDecision, delayMs: Long): Boolean {
        if (!canWaitFor(decision, delayMs)) return false
        usedCount += 1
        waitUsedMs = ProviderLoopBudget.saturatingAdd(waitUsedMs, delayMs)
        remaining = (total - usedCount).coerceAtLeast(0)
        waitRemainingMs = ProviderLoopBudget.saturatingSubtract(waitBudgetMs, waitUsedMs)
        return true
    }

    /**
     * 旧版扣预算（budget.rs:144，`#[allow(dead_code)]` 兼容面）：按全局基线
     * `remaining` 与 `waitRemainingMs`（不含规则扩量）判定。
     */
    fun takeRetry(delayMs: Long): Boolean {
        if (remaining == 0 || delayMs > waitRemainingMs) return false
        usedCount += 1
        waitUsedMs = ProviderLoopBudget.saturatingAdd(waitUsedMs, delayMs)
        remaining = (total - usedCount).coerceAtLeast(0)
        waitRemainingMs = ProviderLoopBudget.saturatingSubtract(waitBudgetMs, waitUsedMs)
        return true
    }

    /** 已经用掉几次（适配器要这个来写「第几次」文案）。 */
    fun used(): Int = usedCount

    /** 旧版判定（budget.rs:159）：基线还有剩余且这一觉睡得进基线等待余量。 */
    fun canWait(delayMs: Long): Boolean = remaining > 0 && delayMs <= waitRemainingMs

    companion object {
        /**
         * 显式给定全局基线的构造（上游 `#[cfg(test)] new(total)`）：基线与等待
         * 上限都来自 [policy] 的设置，`total` 由调用方给定。
         */
        fun new(
            total: Int = ProviderLoopBudget.DEFAULT_RETRY_COUNT,
            policy: ErrorPolicySnapshot = ErrorPolicySnapshot(),
        ): RetryBudget {
            val waitBudgetMs = policy.settings.waitBudgetMs()
            val base = total.coerceAtLeast(0)
            return RetryBudget(base, base, 0, waitBudgetMs, 0L, waitBudgetMs, false, policy, "")
        }

        /** 按快照基线构造（budget.rs:71 `from_snapshot`）：`total = settings.resends`。 */
        fun fromSnapshot(policy: ErrorPolicySnapshot = ErrorPolicySnapshot()): RetryBudget {
            val total = policy.settings.resends.coerceAtLeast(0)
            val waitBudgetMs = policy.settings.waitBudgetMs()
            return RetryBudget(total, total, 0, waitBudgetMs, 0L, waitBudgetMs, false, policy, "")
        }

        /** 零重发锁定（budget.rs:87 `zero_resends`）：规则覆盖也压回 0。 */
        fun zeroResends(policy: ErrorPolicySnapshot = ErrorPolicySnapshot()): RetryBudget =
            RetryBudget(0, 0, 0, 0L, 0L, 0L, true, policy, "")
    }
}
