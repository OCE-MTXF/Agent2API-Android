package com.agent2api.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 上游 3.7.8 `core/upstream/account_admission.rs` 的纯策略移植（对齐 Android v3.7.8 同步）。
 *
 * 只包含不依赖 Tokio / 连接池 / 数据库 / 限流器实时对象的纯决策逻辑：
 * - 候选选择结果上的排除顺序、并发/ RPM 满载分流、固定（pinned）目标不排除而等待；
 * - 共享候选的 FIFO 排队判定（[hasEarlierWaiterFor]）；
 * - 忙碌汇总 [inspectBusy]（冷却 / 熔断 / 插件路由不允许 / 已尝试排除 / 禁用 / 无凭据 / 需重登 的账号不算可用余量，
 *   以及并发/RPM 同时满载时的聚合：最早 RPM 释放时刻、最大 RPM 等待预算）；
 * - 等待与超时推导：截止时刻 / 生效等待秒数 / 唤醒目标 / Retry-After；
 * - 结果错误与日志行：`account_busy` / `account_rate_limited` / `account_queue_full` / `gateway_shutting_down`；
 * - 决策快照上的排队注解（`localQueueWaitMs` / `localQueueReason` / `localQueueOutcome`）。
 *
 * 与上游一致的约束：
 * - 所有状态是不可变值 + 纯函数，输入时间都是调用方给出的 epoch 毫秒；
 * - `AccountQueueSettings` 对应上游 `config::QueueSettings` 里与本地账号排队相关的两项
 *   （`accountWaitSeconds` / `accountMaxRequests`）及范围钳制；
 * - 账号数据用本模块自己的不可变输入模型 [AdmissionAccount]，不依赖路由模块的 `RotationAccount`，
 *   也不读取 `sc-account-queue-v378` 的队列实现。
 *
 * 明确**未接线**（需要集成层在真实运行时完成）：
 * - `rotate::select_target_account`（选路本身）、`ConnectionGuard::try_rebind` / `rebind`、
 *   `rate_limiter().try_acquire`（实时 RPM 槽位）、`AccountQueue::enqueue` / `QueueTicket` 生命周期
 *   （FIFO 队列线程安全实现、`update` / `finish_claimed` / `waited_ms` / `drop`）、遥测、取消令牌、
 *   `shutdown` 令牌、`tokio::select!` 唤醒循环、`GatewayError::with_route_snapshot` 包装、
 *   WASM 插件路由许可 `route_allowed`（以 [inspectBusy] 的 `routeAllowed` 回调注入）、
 *   `routing_groups::attempt_key` 的候选 ID 规则（由 [attemptKeyOf] 表达）。
 * 集成层把本模块的 [AdmissionError] 映射为 `GatewayError`（status / message / code / reason /
 * retryAfterSeconds / snapshot）。
 */
object UpstreamAccountAdmission {

    // ── 上游常量 ─────────────────────────────────────────────────────────────

    /** `core/upstream/mod.rs`：一次选路最多排除的额外候选数（相对 `tried` 的增量）。 */
    const val MAX_ROUTE_ATTEMPTS: Int = 100

    /** `core/account_store/store_crud.rs`：账号未配置 RPM 等待秒数时的默认值。 */
    const val DEFAULT_RPM_WAIT_SECONDS: Long = 60L

    /** `config/types.rs`：本地账号并发排队默认等待上限（秒）。 */
    const val DEFAULT_ACCOUNT_QUEUE_WAIT_SECONDS: Long = 60L

    /** `config/types.rs`：本地账号并发排队等待上限合法范围上界（秒）。 */
    const val ACCOUNT_QUEUE_MAX_WAIT_SECONDS: Long = 3600L

    /** `config/types.rs`：本地账号并发排队默认最大排队请求数。 */
    const val DEFAULT_ACCOUNT_QUEUE_MAX_REQUESTS: Long = 64L

    /** `config/types.rs`：本地账号并发排队最大请求数合法范围上界。 */
    const val ACCOUNT_QUEUE_MAX_MAX_REQUESTS: Long = 2048L

    /** 排队等待时的兜底唤醒间隔（毫秒）：兼顾新启用账号、调大并发/RPM 上限或冷却/熔断到期。 */
    const val FALLBACK_WAKE_MS: Long = 1_000L

    /** 已知 RPM 释放时刻时提前唤醒的毫秒数。 */
    const val RPM_WAKE_LEAD_MS: Long = 5L

    // ── 结果 / 注解字面量 ───────────────────────────────────────────────────

    const val OUTCOME_ADMITTED: String = "admitted"
    const val OUTCOME_TIMEOUT: String = "timeout"
    const val OUTCOME_QUEUE_DISABLED: String = "queue_disabled"
    const val OUTCOME_QUEUE_FULL: String = "queue_full"

    const val CODE_ACCOUNT_BUSY: String = "account_busy"
    const val CODE_ACCOUNT_RATE_LIMITED: String = "account_rate_limited"
    const val CODE_ACCOUNT_QUEUE_FULL: String = "account_queue_full"
    const val CODE_GATEWAY_SHUTTING_DOWN: String = "gateway_shutting_down"

    const val SNAPSHOT_WAIT_MS: String = "localQueueWaitMs"
    const val SNAPSHOT_REASON: String = "localQueueReason"
    const val SNAPSHOT_OUTCOME: String = "localQueueOutcome"

    private const val LOG_SCOPE: String = "[Upstream]"

    // ── 不可变输入模型 ──────────────────────────────────────────────────────

    /**
     * 准入策略看到的账号视图。字段取自上游 `account` JSON 对象的纯投影：
     *
     * - `id` ← 非空字符串 `id`（空 id 的账号在 [inspectBusy] 中被跳过）；
     * - `candidateId` ← `routingCandidateId`（决定尝试键 / 排除键，见 [attemptKeyOf]）；
     * - `enabled` ← `enabled !== false`；
     * - `hasCredentials` ← `hasCredentials !== false`；
     * - `needsRelogin` ← `needsRelogin === true`；
     * - `routingCooldownResetAt` ← `routingCooldowns["@account"].resetAt`；
     * - `providerCooldownResetAt` ← `providerCooldown.resetAt`；
     * - `rateLimitsResetAt` ← `rateLimits[真名].resetAt` 的 `模型 → 时刻` 投影；
     * - `maxConcurrent` / `maxRpm` ← 同名字段（缺省 0 = 不限）；
     * - `rpmWaitSeconds` ← `rpmWaitSeconds`（缺省或负值按 [DEFAULT_RPM_WAIT_SECONDS] 处理）。
     */
    data class AdmissionAccount(
        val id: String,
        val provider: String = "",
        val name: String? = null,
        val candidateId: String? = null,
        val enabled: Boolean = true,
        val hasCredentials: Boolean = true,
        val needsRelogin: Boolean = false,
        val routingCooldownResetAt: Long? = null,
        val providerCooldownResetAt: Long? = null,
        val rateLimitsResetAt: Map<String, Long> = emptyMap(),
        val maxConcurrent: Int = 0,
        val maxRpm: Int = 0,
        val rpmWaitSeconds: Long? = null,
    )

    /** 账号当前 RPM 窗口的占用：`used` 为已用请求数，`releaseAtMs` 为最早释放时刻。 */
    data class RpmUsage(val used: Int, val releaseAtMs: Long)

    /**
     * 全部存活候选都因并发上限或本地 RPM 上限暂时满载时的汇总事实。
     * 对齐上游 `BusySummary`：`allBusy` 是「所有仍可用的候选都满」的结论（空清单时 vacuously true），
     * 其余字段只有 `allBusy == true` 时才有意义。
     */
    data class BusySummary(
        val allBusy: Boolean = false,
        val anyConcurrencyBusy: Boolean = false,
        val anyRpmBusy: Boolean = false,
        val maxRpmWaitSeconds: Long = 0L,
        val earliestRpmReleaseMs: Long? = null,
        val busyAccountIds: Set<String> = emptySet(),
    )

    /** 队列中等待者的快照（只用于 FIFO 禁止插队判定）。`candidates` 为空表示未绑定候选账号。 */
    data class QueueWaiter(val seq: Long, val candidates: Set<String> = emptySet())

    /**
     * 上游 `config::QueueSettings` 中与本地账号排队相关的两项（见 `config/types.rs:998-1043`）。
     * 其余字段（`maxWaits` / `waitSeconds`）属于走排队制的上游（Qoder），不在本模块范围内。
     */
    data class AccountQueueSettings(
        val accountWaitSeconds: Long = DEFAULT_ACCOUNT_QUEUE_WAIT_SECONDS,
        val accountMaxRequests: Long = DEFAULT_ACCOUNT_QUEUE_MAX_REQUESTS,
    ) {
        /** 等待上限（秒）；`null` = 持续排队 / 不超时（上游 `account_wait_budget`）。 */
        fun waitBudgetSeconds(): Long? {
            val seconds = accountWaitSeconds.coerceIn(0L, ACCOUNT_QUEUE_MAX_WAIT_SECONDS)
            return if (seconds > 0) seconds else null
        }

        /** 最大排队请求数（0 = 不排队）；上游 `account_max_queue`。 */
        fun maxQueue(): Int = accountMaxRequests.coerceIn(0L, ACCOUNT_QUEUE_MAX_MAX_REQUESTS).toInt()

        /**
         * 实际入队时使用的队列容量：并发排队关闭（`maxQueue == 0`）但需要纯 RPM 等待时，
         * 保留基础排队名额 [DEFAULT_ACCOUNT_QUEUE_MAX_REQUESTS]，避免 RPM 等待被误拒。
         */
        fun effectiveMaxQueue(roundConcurrencyBusy: Boolean): Int =
            if (roundConcurrencyBusy) maxQueue() else maxOf(maxQueue(), DEFAULT_ACCOUNT_QUEUE_MAX_REQUESTS.toInt())

        companion object {
            val DEFAULT: AccountQueueSettings = AccountQueueSettings()
        }
    }

    /**
     * 准入失败结果（对应上游返回的 `GatewayError` 子集）。集成层映射到 `GatewayError`：
     * `status` / `message` / `code` / `reason` / `retryAfterSeconds` / `snapshot`。
     *
     * @property logLine 上游 `log_with_level("[Upstream]", …, "warn")` 的完整文本（含 `[Upstream] ⚠️ …`）
     */
    data class AdmissionError(
        val status: Int,
        val message: String,
        val code: String,
        val reason: String,
        val retryAfterSeconds: Long,
        val snapshot: JsonObject? = null,
        val logLine: String? = null,
    ) {
        /**
         * 是否属于「可 Retry-After 重试」的瞬时准入失败。本模块产出的四种错误都带 Retry-After，
         * 均为可重试的瞬时错误（非登录/额度语义）。
         */
        val retryable: Boolean
            get() = code == CODE_ACCOUNT_BUSY ||
                code == CODE_ACCOUNT_RATE_LIMITED ||
                code == CODE_ACCOUNT_QUEUE_FULL ||
                code == CODE_GATEWAY_SHUTTING_DOWN
    }

    /**
     * 一次 `select_and_admit` 循环中的可变状态（不可变值表达）。
     *
     * - `tried`：本次请求已被选路逻辑排除的尝试键（`tried.len()` 用于日志与排除预算）；
     * - `excluded`：交给 `select_target_account` 的排除清单，恒以 `tried` 为前缀，额外项随本轮发现追加；
     * - `waitedConcurrency` / `waitedRpm`：粘性标志，一旦本请求排过该类队就保持为 true（决定 reason）；
     * - `roundConcurrencyBusy` / `roundRpmBusy` / `roundRpmWaitBudgetSeconds` / `nextRpmWakeMs` /
     *   `roundBusyAccounts`：**本轮**（一次选路 + 随后的统一等待）观察到的事实，等待/重探后清空；
     * - `snapshot`：最近一次选路或选路错误携带的路由决策快照（基础快照，不含排队注解）。
     */
    data class RoundState(
        val tried: List<String> = emptyList(),
        val excluded: List<String> = emptyList(),
        val waitedConcurrency: Boolean = false,
        val waitedRpm: Boolean = false,
        val roundConcurrencyBusy: Boolean = false,
        val roundRpmBusy: Boolean = false,
        val roundRpmWaitBudgetSeconds: Long? = null,
        val nextRpmWakeMs: Long? = null,
        val roundBusyAccounts: Set<String> = emptySet(),
        val snapshot: JsonObject? = null,
    ) {
        /** 相对 `tried` 的额外排除数（上游 `excluded.len().saturating_sub(tried.len())`）。 */
        val excludedBeyondTried: Int
            get() = (excluded.size - tried.size).coerceAtLeast(0)
    }

    /** 一步状态转移的结果：`retryImmediately` = 回到选路继续（`continue`），否则进入等待推导（`break`）。 */
    data class RoundStep(val state: RoundState, val retryImmediately: Boolean)

    /** 本轮等待推导出的截止时刻与生效等待秒数（上游 `(deadline, effective_wait_seconds)`）。 */
    data class WaitBudget(val deadlineMs: Long?, val effectiveWaitSeconds: Long)

    /** 一次统一等待的完整纯计划：何时超时、何时醒、按什么原因记账。 */
    data class WaitPlan(
        val deadlineMs: Long?,
        val effectiveWaitSeconds: Long,
        val sleepTargetMs: Long,
        val reason: String,
    )

    // ── 账号字段读取器（对齐 routing.rs 同名 helper）───────────────────────

    /** `routing::max_concurrent_of`：缺省 0（不限）。 */
    fun maxConcurrentOf(account: AdmissionAccount): Int = account.maxConcurrent

    /** `routing::max_rpm_of`：缺省 0（不限）。 */
    fun maxRpmOf(account: AdmissionAccount): Int = account.maxRpm

    /**
     * `routing::rpm_wait_seconds_of`：RPM 满载时该账号的等待秒数。
     * 缺省字段或负值（Rust `as_u64` 失败）退回 [DEFAULT_RPM_WAIT_SECONDS]；0 表示不等待。
     */
    fun rpmWaitSecondsOf(account: AdmissionAccount): Long {
        val raw = account.rpmWaitSeconds ?: return DEFAULT_RPM_WAIT_SECONDS
        return if (raw >= 0) raw else DEFAULT_RPM_WAIT_SECONDS
    }

    /**
     * `routing::rate_limit_reset_at`：账号三个冷却来源中**尚未到期**的最晚恢复时刻（epoch ms），无则 0。
     * 只要返回值 > 0 即表示该账号当前被冷却 / 熔断 / 模型限流挡住，不能算作可用余量。
     *
     * 对应上游 `routing::rate_limit_reset_at(account, keys, now)`；`rateLimitsResetAt` 需由调用方按
     * 真名解析后的 `rateLimits[真名].resetAt` 投影好。
     */
    fun rateLimitResetAt(account: AdmissionAccount, nowMs: Long): Long {
        var latest = 0L
        fun consider(at: Long?) {
            if (at != null && at > nowMs && at > latest) latest = at
        }
        consider(account.routingCooldownResetAt)
        consider(account.providerCooldownResetAt)
        for (at in account.rateLimitsResetAt.values) consider(at)
        return latest
    }

    /** 尝试键 / 排除键：优先候选 ID，缺失或空串时退回账号 ID；两者都空返回 null（上游 `target.attempt_key()`）。 */
    fun attemptKeyOf(account: AdmissionAccount): String? =
        account.candidateId?.takeIf { it.isNotEmpty() } ?: account.id.takeIf { it.isNotEmpty() }

    /** 日志里的账号展示名（上游 `name.filter(|n| !n.is_empty()).unwrap_or(id)`）。 */
    fun displayNameOf(account: AdmissionAccount): String =
        account.name?.takeIf { it.isNotEmpty() } ?: account.id

    // ── inspect_busy（忙碌汇总）──────────────────────────────────────────────

    /**
     * 对候选清单做「是否全忙」盘点（上游 `inspect_busy`，`:575-641`）。
     *
     * 逐条规则与上游一致：
     * 1. 空 id 账号跳过；
     * 2. `enabled === false`、`hasCredentials === false`、`needsRelogin === true`、尝试键已在 `tried` 中 → 跳过；
     * 3. 冷却/熔断/模型限流未到期（[rateLimitResetAt] > 0）→ 跳过（不是可用余量）；
     * 4. 熔断器打开（`openBreakers` 含 id）→ 跳过；
     * 5. 插件路由许可返回 `false`（`routeAllowed(account) == false`）→ 跳过；
     * 6. 并发满 `maxConcurrent > 0 && counts[id] >= maxConcurrent`；RPM 满 `maxRpm > 0 && used >= maxRpm`；
     * 7. 任一存活候选两类都不满 → 立即返回默认汇总（`allBusy = false`，其余为零值）；
     * 8. 否则累计：`anyConcurrencyBusy` / `anyRpmBusy`、`maxRpmWaitSeconds` 取 RPM 满载账号的最大等待预算、
     *    `earliestRpmReleaseMs` 取 RPM 满载账号中最小的释放时刻（最早，不是最晚）、`busyAccountIds` 收集满账号。
     *
     * 空清单时没有「空闲候选」来推翻结论，故 `allBusy = true`（上游 `found` 初值 false → `allBusy = found`）。
     *
     * @param counts 账号当前进行中的连接数（缺失按 0）
     * @param rpmSnapshot 账号当前 RPM 占用（缺失视为未满）
     * @param tried 已尝试过的尝试键
     * @param openBreakers 当前熔断打开的账号 id
     * @param routeAllowed 插件 / 路由组许可判定；`Some(false)` 视为不可路由，缺省一律允许
     */
    fun inspectBusy(
        accounts: List<AdmissionAccount>,
        counts: Map<String, Int>,
        rpmSnapshot: Map<String, RpmUsage>,
        tried: Collection<String>,
        nowMs: Long,
        openBreakers: Set<String> = emptySet(),
        routeAllowed: (AdmissionAccount) -> Boolean = { true },
    ): BusySummary {
        var found = false
        var allConcurrencyBusy = false
        var allRpmBusy = false
        var maxRpmWaitSeconds = 0L
        var earliestRpmReleaseMs: Long? = null
        val busyAccountIds = LinkedHashSet<String>()
        for (account in accounts) {
            val id = account.id
            if (id.isEmpty()) continue
            if (!account.enabled || !account.hasCredentials || account.needsRelogin) continue
            val key = attemptKeyOf(account)
            if (key != null && tried.contains(key)) continue
            if (rateLimitResetAt(account, nowMs) > 0L) continue
            if (openBreakers.contains(id)) continue
            if (!routeAllowed(account)) continue

            val concLimit = maxConcurrentOf(account)
            val concBusy = concLimit > 0 && (counts[id] ?: 0) >= concLimit
            val rpmLimit = maxRpmOf(account)
            val rpmEntry = rpmSnapshot[id]
            val rpmBusy = rpmLimit > 0 && rpmEntry != null && rpmEntry.used >= rpmLimit
            if (!concBusy && !rpmBusy) return BusySummary()

            found = true
            busyAccountIds.add(id)
            if (concBusy) allConcurrencyBusy = true
            if (rpmBusy) {
                allRpmBusy = true
                maxRpmWaitSeconds = maxOf(maxRpmWaitSeconds, rpmWaitSecondsOf(account))
                val releaseAtMs = rpmEntry?.releaseAtMs
                if (releaseAtMs != null) {
                    earliestRpmReleaseMs = minOfNullable(earliestRpmReleaseMs, releaseAtMs)
                }
            }
        }
        return BusySummary(
            allBusy = found,
            anyConcurrencyBusy = allConcurrencyBusy,
            anyRpmBusy = allRpmBusy,
            maxRpmWaitSeconds = if (allRpmBusy) maxRpmWaitSeconds else 0L,
            earliestRpmReleaseMs = if (allRpmBusy) earliestRpmReleaseMs else null,
            busyAccountIds = busyAccountIds,
        )
    }

    // ── 共享候选 FIFO 判定 ───────────────────────────────────────────────────

    /**
     * `account_queue.rs::has_earlier_waiter_for` 的纯判定：队列里是否存在一个
     * 「排在我前面、且也瞄准了该账号（或未绑定任何账号）」的等待者。
     *
     * @param accountId 目标账号（空 id 直接 false）
     * @param mySeq 当前请求已持有的队列序号；`null` 表示尚无票据，任何等待者都排在它前面
     */
    fun hasEarlierWaiterFor(waiters: List<QueueWaiter>, accountId: String, mySeq: Long?): Boolean {
        if (accountId.isEmpty()) return false
        return waiters.any { waiter ->
            (mySeq == null || waiter.seq < mySeq) &&
                (waiter.candidates.isEmpty() || waiter.candidates.contains(accountId))
        }
    }

    // ── 选路结果 → 轮次状态转移 ──────────────────────────────────────────────

    /** 循环起点：排除清单初始化为 `tried`（上游 `let mut excluded = tried.to_vec()`）。 */
    fun startRound(tried: List<String>): RoundState =
        RoundState(tried = tried.toList(), excluded = tried.toList())

    /** 记录最近一次选路 / 选路错误携带的基础决策快照；`null` 时保留已有快照。 */
    fun withSnapshot(state: RoundState, snapshot: JsonObject?): RoundState =
        if (snapshot == null) state else state.copy(snapshot = snapshot)

    /**
     * 上游 `target.account_id.is_none() && excluded.len() > tried.len()` 守卫：
     * 没有账号目标的合成目标只在「本轮额外排除过一个候选」时跳过，否则允许无账号目标直接通行。
     */
    fun shouldSkipSyntheticTarget(state: RoundState, targetAccountId: String?): Boolean =
        targetAccountId == null && state.excludedBeyondTried > 0

    /**
     * 选中目标但连接 `try_rebind` 失败（并发已满），或目标被更早的等待者挡住（禁止插队）。
     * 上游 `:108-121` 与 `:179-193` 两处代码完全相同，合并为这一个转移。
     *
     * 行为：置 `roundConcurrencyBusy` / `waitedConcurrency`，记录忙碌账号 id；
     * 非 pinned 时把尝试键追加进排除清单，并在额外排除数 < [MAX_ROUTE_ATTEMPTS] 时立即重选；
     * pinned 目标不排除、不回选，直接进入统一等待（该请求只认这个账号）。
     */
    fun onConcurrencyBusy(
        state: RoundState,
        attemptKey: String?,
        accountId: String?,
        pinned: Boolean,
    ): RoundStep {
        var next = state.copy(
            roundConcurrencyBusy = true,
            waitedConcurrency = true,
        )
        if (!accountId.isNullOrEmpty()) {
            next = next.copy(roundBusyAccounts = next.roundBusyAccounts + accountId)
        }
        if (pinned) return RoundStep(next, retryImmediately = false)
        if (attemptKey != null) {
            next = next.copy(excluded = next.excluded + attemptKey)
        }
        return RoundStep(next, retryImmediately = next.excludedBeyondTried < MAX_ROUTE_ATTEMPTS)
    }

    /**
     * 选中目标且并发槽位申请成功，但本地 RPM 槽位申请失败（`try_acquire` 返回 `Err(releaseAtMs)`）。
     * 上游 `:154-178`。
     *
     * 行为：置 `roundRpmBusy` / `waitedRpm`，记录忙碌账号 id；等待预算取
     * `max(已有预算或 0, 该账号 rpm_wait_seconds 或默认 60)`；最近唤醒取
     * `min(已有唤醒, releaseAtMs)`；非 pinned 时追加排除并在预算内立即重选。
     */
    fun onRpmLimited(
        state: RoundState,
        attemptKey: String?,
        accountId: String?,
        pinned: Boolean,
        releaseAtMs: Long,
        waitSeconds: Long,
    ): RoundStep {
        var next = state.copy(
            roundRpmBusy = true,
            waitedRpm = true,
            roundRpmWaitBudgetSeconds = maxOf(state.roundRpmWaitBudgetSeconds ?: 0L, waitSeconds),
            nextRpmWakeMs = minOfNullable(state.nextRpmWakeMs, releaseAtMs),
        )
        if (!accountId.isNullOrEmpty()) {
            next = next.copy(roundBusyAccounts = next.roundBusyAccounts + accountId)
        }
        if (pinned) return RoundStep(next, retryImmediately = false)
        if (attemptKey != null) {
            next = next.copy(excluded = next.excluded + attemptKey)
        }
        return RoundStep(next, retryImmediately = next.excludedBeyondTried < MAX_ROUTE_ATTEMPTS)
    }

    /**
     * 选路器直接返回 `SelectOutcome::Busy { summary, snapshot }`（没有单一目标）。
     * 上游 `:195-214`：总是覆盖 `snapshot`；合并忙碌账号集合与两类粘性标志；
     * 有 RPM 满载时预算取 `max(已有或 0, summary.maxRpmWaitSeconds)`，唤醒取
     * `min(已有, summary.earliestRpmReleaseMs)`（释放时刻缺失则不改唤醒）。
     */
    fun onBusySummary(
        state: RoundState,
        summary: BusySummary,
        snapshot: JsonObject,
    ): RoundState {
        var next = state.copy(
            snapshot = snapshot,
            roundBusyAccounts = state.roundBusyAccounts + summary.busyAccountIds,
        )
        if (summary.anyConcurrencyBusy) {
            next = next.copy(roundConcurrencyBusy = true, waitedConcurrency = true)
        }
        if (summary.anyRpmBusy) {
            next = next.copy(
                roundRpmBusy = true,
                waitedRpm = true,
                roundRpmWaitBudgetSeconds = maxOf(
                    next.roundRpmWaitBudgetSeconds ?: 0L,
                    summary.maxRpmWaitSeconds,
                ),
                nextRpmWakeMs = summary.earliestRpmReleaseMs?.let {
                    minOfNullable(next.nextRpmWakeMs, it)
                } ?: next.nextRpmWakeMs,
            )
        }
        return next
    }

    /**
     * 选路返回业务错误。上游 `:215-228`：先记下错误携带的路由快照（若有）；
     * 若本请求还没有额外排除任何候选（`excluded.len() <= tried.len()`），原样向上返回错误；
     * 否则把错误吞掉回到循环顶部（`rebind(None)` 后按等待/超时逻辑继续，以便还有别的候选可试）。
     */
    fun onSelectError(state: RoundState, errorSnapshot: JsonObject?): RoundStep {
        val next = withSnapshot(state, errorSnapshot)
        return RoundStep(next, retryImmediately = next.excludedBeyondTried > 0)
    }

    /**
     * 重新进入选路前的轮次清理（上游入队成功后 `:314-321` 与睡眠醒来后 `:416-422` 相同）：
     * 排除清单恢复为 `tried`，清空本轮忙碌事实与 RPM 预算/唤醒；**保留**粘性等待标志与最近快照。
     */
    fun resetRoundForReprobe(state: RoundState): RoundState =
        state.copy(
            excluded = state.tried.toList(),
            roundConcurrencyBusy = false,
            roundRpmBusy = false,
            roundRpmWaitBudgetSeconds = null,
            nextRpmWakeMs = null,
            roundBusyAccounts = emptySet(),
        )

    // ── 等待 / 超时推导 ──────────────────────────────────────────────────────

    /**
     * 本轮等待的截止时刻与生效等待秒数（上游 `:235-252`）。三个分支互斥：
     *
     * 1. 并发忙：账号排队等待上限为 `None`（不超时）→ `(null, 0)`；否则
     *    `secs = max(并发等待上限, RPM 预算或 0)`，`deadline = waitStartedMs + secs`；
     * 2. 仅 RPM 忙：`secs = RPM 预算或默认 60`（不看并发等待上限，纯 RPM 等待按账号自己的预算），
     *    `deadline = waitStartedMs + secs`；
     * 3. 两类都不忙（例如选路错误后耗尽排除预算）：沿用账号排队等待上限（`None` → 不超时）。
     */
    fun deriveWaitBudget(
        state: RoundState,
        waitStartedMs: Long,
        queue: AccountQueueSettings,
    ): WaitBudget {
        val accountWaitBudget = queue.waitBudgetSeconds()
        return when {
            state.roundConcurrencyBusy -> {
                if (accountWaitBudget == null) {
                    WaitBudget(deadlineMs = null, effectiveWaitSeconds = 0L)
                } else {
                    val secs = maxOf(accountWaitBudget, state.roundRpmWaitBudgetSeconds ?: 0L)
                    WaitBudget(deadlineMs = waitStartedMs + secs * 1000L, effectiveWaitSeconds = secs)
                }
            }
            state.roundRpmBusy -> {
                val secs = state.roundRpmWaitBudgetSeconds ?: DEFAULT_RPM_WAIT_SECONDS
                WaitBudget(deadlineMs = waitStartedMs + secs * 1000L, effectiveWaitSeconds = secs)
            }
            else -> {
                if (accountWaitBudget == null) {
                    WaitBudget(deadlineMs = null, effectiveWaitSeconds = 0L)
                } else {
                    WaitBudget(
                        deadlineMs = waitStartedMs + accountWaitBudget * 1000L,
                        effectiveWaitSeconds = accountWaitBudget,
                    )
                }
            }
        }
    }

    /** 上游 `deadline.is_some_and(|d| Instant::now() >= d)`：到达截止时刻（含恰好等于）即超时。 */
    fun isDeadlineReached(deadlineMs: Long?, nowMs: Long): Boolean =
        deadlineMs != null && nowMs >= deadlineMs

    /**
     * 本轮统一等待的唤醒时刻（上游 `:351-364`）：
     * - 已知 RPM 释放时刻 → `nextRpmWakeMs + 5ms`，与「now + 1s 兜底」及截止时刻（若有）取最小；
     * - 无 RPM 时刻 → 「now + 1s 兜底」与截止时刻（若有）取最小。
     */
    fun sleepTargetMs(state: RoundState, nowMs: Long, deadlineMs: Long?): Long {
        val fallbackWake = nowMs + FALLBACK_WAKE_MS
        val rpmTarget = state.nextRpmWakeMs?.let { it + RPM_WAKE_LEAD_MS }
        return when {
            rpmTarget != null && deadlineMs != null -> minOf(rpmTarget, fallbackWake, deadlineMs)
            rpmTarget != null -> minOf(rpmTarget, fallbackWake)
            deadlineMs != null -> minOf(fallbackWake, deadlineMs)
            else -> fallbackWake
        }
    }

    /**
     * 合并预算、唤醒目标与原因，得到一次等待的完整计划。
     * `reason` 由粘性的 `waitedConcurrency` / `waitedRpm` 决定（见 [queueWaitReason]）。
     */
    fun planWait(
        state: RoundState,
        waitStartedMs: Long,
        nowMs: Long,
        queue: AccountQueueSettings,
    ): WaitPlan {
        val budget = deriveWaitBudget(state, waitStartedMs, queue)
        return WaitPlan(
            deadlineMs = budget.deadlineMs,
            effectiveWaitSeconds = budget.effectiveWaitSeconds,
            sleepTargetMs = sleepTargetMs(state, nowMs, budget.deadlineMs),
            reason = queueWaitReason(state.waitedConcurrency, state.waitedRpm),
        )
    }

    /**
     * RPM 精确唤醒对应的 Retry-After（秒，上游 `:257-262`）：剩余时间向上取整，至少 1 秒；
     * 没有已知唤醒时刻时为 1。`nextWakeMs` 早于 `nowMs`（saturating）同样落到 1。
     */
    fun retryAfterSecondsForWake(nextWakeMs: Long?, nowMs: Long): Long {
        if (nextWakeMs == null) return 1L
        val remaining = (nextWakeMs - nowMs).coerceAtLeast(0L)
        val secs = remaining / 1000L + if (remaining % 1000L > 0L) 1L else 0L
        return secs.coerceAtLeast(1L)
    }

    /**
     * 排队等待超时或「未开启等待直接拒绝」时返回的错误（上游 `build_timeout`，`:255-282`）。
     *
     * - 仅 RPM 忙（`roundRpmBusy && !roundConcurrencyBusy`）→ 429 `account_rate_limited`，
     *   文案按 `effectiveWaitSeconds == 0` 区分「未开启等待直接拒绝」与「排队等待超时」，
     *   `retryAfterSeconds = max(1, ceil((nextRpmWakeMs - nowMs)/1000))`（无唤醒时刻为 1）；
     * - 其余（含并发也忙）→ 503 `account_busy` 超时文案，Retry-After 1；
     * - 若已有基础快照，则附加 `localQueueWaitMs`（> 0 才写）/ `localQueueReason` / `localQueueOutcome = "timeout"`。
     *
     * @param waitedMs 本次请求在队列中的等待毫秒数（有票据取票据的 waited_ms，否则取 wait_started.elapsed）
     * @param effectiveWaitSeconds [deriveWaitBudget] 给出的生效等待上限（仅用于文案 / 日志）
     */
    fun timeoutError(
        state: RoundState,
        providerLabels: List<String>,
        waitedMs: Long,
        effectiveWaitSeconds: Long,
        nowMs: Long,
    ): AdmissionError {
        val base = if (state.roundRpmBusy && !state.roundConcurrencyBusy) {
            val retryAfter = retryAfterSecondsForWake(state.nextRpmWakeMs, nowMs)
            rpmTimeoutError(
                providerLabels = providerLabels,
                triedCount = state.tried.size,
                waitedMs = waitedMs,
                waitSeconds = effectiveWaitSeconds,
                retryAfterSeconds = retryAfter,
            )
        } else {
            busyTimeoutError(
                providerLabels = providerLabels,
                triedCount = state.tried.size,
                waitedMs = waitedMs,
                waitSeconds = effectiveWaitSeconds,
            )
        }
        val attached = attachQueueSnapshot(
            base = state.snapshot,
            waitedMs = waitedMs,
            reason = queueWaitReason(state.waitedConcurrency, state.waitedRpm),
            outcome = OUTCOME_TIMEOUT,
        )
        return if (attached == null) base else base.copy(snapshot = attached)
    }

    /**
     * 入队被拒时的错误（上游 `:323-341`）：`effectiveMaxQueue == 0` → 503 `account_busy`
     * （「已关闭并发排队」，outcome `queue_disabled`，Retry-After 1）；否则 → 503 `account_queue_full`
     * （`当前账号并发排队人数已达上限（N）`，outcome `queue_full`，Retry-After 2）。
     * 有基础快照时附加 `localQueueReason` 与 `localQueueOutcome`（等待 0 → 不写 `localQueueWaitMs`）。
     */
    fun queueRejectedErrorFor(
        state: RoundState,
        providerLabels: List<String>,
        queuedCount: Int,
        effectiveMaxQueue: Int,
    ): AdmissionError {
        val base = queueRejectedError(
            providerLabels = providerLabels,
            triedCount = state.tried.size,
            queuedCount = queuedCount,
            maxQueue = effectiveMaxQueue,
        )
        val attached = attachQueueSnapshot(
            base = state.snapshot,
            waitedMs = 0L,
            reason = queueWaitReason(state.waitedConcurrency, state.waitedRpm),
            outcome = queueRejectOutcome(effectiveMaxQueue),
        )
        return if (attached == null) base else base.copy(snapshot = attached)
    }

    /**
     * 入队被拒的结果字面量：容量为 0 表示排队被功能开关关闭（`queue_disabled`），
     * 否则是人数已满（`queue_full`）。
     */
    fun queueRejectOutcome(effectiveMaxQueue: Int): String =
        if (effectiveMaxQueue == 0) OUTCOME_QUEUE_DISABLED else OUTCOME_QUEUE_FULL

    /** 实际入队容量（上游 `:299-303`）：并发忙用配置值；仅 RPM 等待时至少保留默认基础名额 64。 */
    fun effectiveMaxQueue(state: RoundState, queue: AccountQueueSettings): Int =
        queue.effectiveMaxQueue(state.roundConcurrencyBusy)

    // ── 原因与标签 ───────────────────────────────────────────────────────────

    /**
     * 本地排队原因文案（上游 `queue_wait_reason`，`:502-508`）。
     * `(false, false)` 也落到「本地并发排队」（例如只有 `roundConcurrencyBusy` 来自选路错误的等待）。
     */
    fun queueWaitReason(waitedConcurrency: Boolean, waitedRpm: Boolean): String = when {
        waitedConcurrency && waitedRpm -> "本地并发与请求速率（RPM）排队"
        !waitedConcurrency && waitedRpm -> "本地请求速率（RPM）排队"
        else -> "本地并发排队"
    }

    /**
     * 提供商展示标签拼接（上游 `format_provider_labels`，`:510-516`）：逐个经 `labelOf`
     * （上游 `providers::label_of`）映射后以 `", "` 连接。
     */
    fun formatProviderLabels(providers: List<String>, labelOf: (String) -> String = { it }): String =
        providers.map { labelOf(it) }.joinToString(", ")

    // ── 决策快照注解 ─────────────────────────────────────────────────────────

    /**
     * 在基础路由决策快照上附加排队信息（上游 `attach_queue_snapshot`，`:426-445`）：
     * 仅当 `base` 非 null 时返回新对象；`waitedMs == 0` 不写 `localQueueWaitMs`；
     * `reason` / `outcome` 为空串时不写对应键；其余键原样保留。
     */
    fun attachQueueSnapshot(
        base: JsonObject?,
        waitedMs: Long,
        reason: String,
        outcome: String,
    ): JsonObject? {
        if (base == null) return null
        val patch = LinkedHashMap<String, JsonElement>()
        if (waitedMs > 0L) patch[SNAPSHOT_WAIT_MS] = JsonPrimitive(waitedMs)
        if (reason.isNotEmpty()) patch[SNAPSHOT_REASON] = JsonPrimitive(reason)
        if (outcome.isNotEmpty()) patch[SNAPSHOT_OUTCOME] = JsonPrimitive(outcome)
        if (patch.isEmpty()) return base
        return JsonObject(base + patch)
    }

    /**
     * 排队请求被放行时对目标决策快照的注解（上游 `:140-146`）：与 [attachQueueSnapshot] 不同，
     * 这里**无条件**写入 `localQueueWaitMs`（即使是 0）、`localQueueReason` 与
     * `localQueueOutcome = "admitted"`；`base` 为 null 时不注解（返回 null）。
     */
    fun admittedDecisionSnapshot(
        base: JsonObject?,
        waitedMs: Long,
        waitedConcurrency: Boolean,
        waitedRpm: Boolean,
    ): JsonObject? {
        if (base == null) return null
        val patch = LinkedHashMap<String, JsonElement>()
        patch[SNAPSHOT_WAIT_MS] = JsonPrimitive(waitedMs)
        patch[SNAPSHOT_REASON] = JsonPrimitive(queueWaitReason(waitedConcurrency, waitedRpm))
        patch[SNAPSHOT_OUTCOME] = JsonPrimitive(OUTCOME_ADMITTED)
        return JsonObject(base + patch)
    }

    /** 放行时的控制台行（上游 `:147-150`：`[Upstream] ⏳ {reason}放行（等待 {waited_ms}ms）`）。 */
    fun admittedLogLine(waitedMs: Long, waitedConcurrency: Boolean, waitedRpm: Boolean): String =
        "$LOG_SCOPE ⏳ ${queueWaitReason(waitedConcurrency, waitedRpm)}放行（等待 ${waitedMs}ms）"

    // ── 错误构造器（对齐上游 GatewayError 文案）──────────────────────────────

    /** 上游 `busy()`（`:538-543`）：503 `account_busy`，Retry-After 1。 */
    fun busyError(): AdmissionError = AdmissionError(
        status = 503,
        message = "当前路由内的账号均忙，排队等待超时，请稍后重试",
        code = CODE_ACCOUNT_BUSY,
        reason = CODE_ACCOUNT_BUSY,
        retryAfterSeconds = 1L,
    )

    /** 上游 `busy_timeout()`（`:518-536`）：记录 warn 日志后返回 [busyError]。 */
    fun busyTimeoutError(
        providerLabels: List<String>,
        triedCount: Int,
        waitedMs: Long,
        waitSeconds: Long,
    ): AdmissionError {
        val log = "$LOG_SCOPE ⚠️ 路由内可用账号均忙，排队超时 (503 account_busy): " +
            "提供商=[${providerLabels.joinToString(", ")}] 已尝试排除=$triedCount " +
            "等待=${waitedMs}ms 上限=${waitSeconds}s"
        return busyError().copy(logLine = log)
    }

    /**
     * 上游 `rpm_timeout()`（`:545-573`）：429 `account_rate_limited`。
     * `waitSeconds == 0` 时文案为「未开启等待直接拒绝」分支（消息不带「排队等待超时」）；
     * `retryAfterSeconds` 至少 1。
     */
    fun rpmTimeoutError(
        providerLabels: List<String>,
        triedCount: Int,
        waitedMs: Long,
        waitSeconds: Long,
        retryAfterSeconds: Long,
    ): AdmissionError {
        val zeroWait = waitSeconds == 0L
        val modeText = if (zeroWait) "未开启等待直接拒绝" else "排队等待超时"
        val log = "$LOG_SCOPE ⚠️ 路由内可用账号均已达本地请求速率上限（RPM），$modeText (429 account_rate_limited): " +
            "提供商=[${providerLabels.joinToString(", ")}] 已尝试排除=$triedCount " +
            "等待=${waitedMs}ms 上限=${waitSeconds}s"
        val message = if (zeroWait) {
            "当前路由内的账号已达本地请求速率上限（RPM），请稍后重试"
        } else {
            "当前路由内的账号已达本地请求速率上限（RPM），排队等待超时，请稍后重试"
        }
        return AdmissionError(
            status = 429,
            message = message,
            code = CODE_ACCOUNT_RATE_LIMITED,
            reason = CODE_ACCOUNT_RATE_LIMITED,
            retryAfterSeconds = retryAfterSeconds.coerceAtLeast(1L),
            logLine = log,
        )
    }

    /**
     * 上游 `queue_rejected_error()`（`:447-489`）：
     * - `maxQueue == 0` → 503 `account_busy`「当前路由内的账号并发已满且已关闭并发排队，请稍后重试」，Retry-After 1；
     * - 否则 → 503 `account_queue_full`「当前账号并发排队人数已达上限（N），请稍后重试」，Retry-After 2。
     */
    fun queueRejectedError(
        providerLabels: List<String>,
        triedCount: Int,
        queuedCount: Int,
        maxQueue: Int,
    ): AdmissionError {
        val labels = providerLabels.joinToString(", ")
        if (maxQueue == 0) {
            val log = "$LOG_SCOPE ⚠️ 路由内可用账号均忙且已关闭并发排队 (503 account_busy): " +
                "提供商=[$labels] 已尝试排除=$triedCount"
            return AdmissionError(
                status = 503,
                message = "当前路由内的账号并发已满且已关闭并发排队，请稍后重试",
                code = CODE_ACCOUNT_BUSY,
                reason = CODE_ACCOUNT_BUSY,
                retryAfterSeconds = 1L,
                logLine = log,
            )
        }
        val log = "$LOG_SCOPE ⚠️ 账号并发排队人数已达上限 (503 account_queue_full): " +
            "提供商=[$labels] 当前排队=$queuedCount/$maxQueue 已尝试排除=$triedCount"
        return AdmissionError(
            status = 503,
            message = "当前账号并发排队人数已达上限（$maxQueue），请稍后重试",
            code = CODE_ACCOUNT_QUEUE_FULL,
            reason = CODE_ACCOUNT_QUEUE_FULL,
            retryAfterSeconds = 2L,
            logLine = log,
        )
    }

    /**
     * 上游 `shutting_down_error()`（`:491-500`）：503 `gateway_shutting_down`，Retry-After 3，
     * 原样携带最近一次基础快照（不做排队注解）。
     */
    fun shuttingDownError(snapshot: JsonObject?): AdmissionError = AdmissionError(
        status = 503,
        message = "网关正在重启或停机，排队请求已中止",
        code = CODE_GATEWAY_SHUTTING_DOWN,
        reason = CODE_GATEWAY_SHUTTING_DOWN,
        retryAfterSeconds = 3L,
        snapshot = snapshot,
    )

    // ── 内部工具 ─────────────────────────────────────────────────────────────

    private fun minOfNullable(a: Long?, b: Long): Long = if (a == null) b else minOf(a, b)
}