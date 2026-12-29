package com.agent2api.service.checkin.runtime

import com.agent2api.core.BatchControl
import com.agent2api.core.BatchRun
import com.agent2api.core.CancelFlag
import com.agent2api.core.MANUAL_BATCH_BUDGET_MS
import com.agent2api.core.Progress
import com.agent2api.core.failureOf
import com.agent2api.core.prioritizeTargets
import com.agent2api.core.stepThrough
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicReference

/**
 * 手动批量签到的运行时协调层。
 *
 * 上游把「一轮批量」拆成三层：`core/billing/checkin::run_checkin_selected`（执行体）、
 * `auto_checkin`（执行中标记 / 后台任务状态 / 叫停）、`api/accounts`（路由）。纯逻辑
 * [com.agent2api.core.CheckinBatchControl] 只占了中间「什么时候停 / 走到哪 / 先签谁」，
 * 本类把执行体与路由器之间的状态机补齐，使 Android 侧不再各自拼一套：
 *
 * - **同步批量**（`POST /api/accounts/checkin`，无 id）：抢「执行中」标记，默认 45 秒预算，
 *   可被 `POST /api/accounts/checkin/cancel` 叫停，结果直接返回，同时写签到历史台账；
 * - **后台一轮**（`POST /api/accounts/checkin/start`）：同一套互斥与叫停，默认 30 分钟上限，
 *   立刻返回状态，进度/结果由 `GET /status` 轮询；
 * - **单账号**（`POST /api/accounts/checkin`，带 id）：不抢标记、无预算、不写历史台账
 *   —— 只签一个很快，不该被别处的一轮挡回来（上游同一取舍）。
 *
 * 有意不在这里做的事：
 * - 不发起签到请求：由注入的 [CheckinAccountRunner] 实现（插件 / 兼容上游），运行时只
 *   串行调用，避免多账号并发打上游触发风控；
 * - 不持久化历史：由注入的 [CheckinHistoryStore] 实现，接口契约要求原子读改写；
 * - 不做账号解析 / provider 过滤 / 插件安装状态判断：这些属于宿主；需要暂缓的账号由
 *   runner 返回带 `deferred: true` 的结果行（纯逻辑的 [BatchRun.executed] 会排除它）。
 *
 * 与上游 `auto_checkin` 的差异（有意，属适配层）：
 * - Kotlin 里没有 RAII 的 Drop，用 `try/finally` 释放同步批量的标记；后台任务用
 *   `finishJob`（幂等）在正常完成、异常、以及任务被取消三条路径上都释放并落结果；
 * - `manualJob` 状态用 `synchronized` 保护、进度/结果用原子读数，与上游
 *   `Mutex<Option<Value>>` + `Progress` 的可见性等价；
 * - 运行时不反向依赖 `plugin_host`：互动提供商集合与 captcha 判定由 [CheckinBatchPolicy]
 *   注入，宿主从插件宿主取。
 *
 * 使用方（wiring 见 `reports/checkin-batch-runtime.md`）：进程内只应有一个实例，
 * 与定时签到共用「执行中」标记；本类目前只占手动批量的标记，定时签到接入时需复用
 * [tryStartManualBatch] 所在的锁（或由宿主提供共享 claim），否则两者无法互斥。
 */
class CheckinBatchRuntime(
    private val runner: CheckinAccountRunner,
    private val history: CheckinHistoryStore,
    private val clock: CheckinBatchClock = SystemCheckinBatchClock,
    private val scope: CoroutineScope,
) {
    private val lock = Any()
    private var activeLease: ManualBatchLease? = null
    private var manualCancel: CancelFlag? = null
    private var manualJob: ManualJobState? = null

    /**
     * 同步批量（`POST /api/accounts/checkin` 无 id）。
     *
     * 抢不到「执行中」标记时返回 [ManualBatchOutcome.Busy]，调用方按上游回
     * [CHECKIN_BUSY_STATUS] + [CHECKIN_BUSY_MESSAGE]。抢到之后：先按
     * [prioritizeTargets] 排序，再以 `45 秒（或策略覆盖）+ 叫停` 的 [BatchControl]
     * 逐个交给 [runner]；结束（含异常 / 协程取消）一定释放标记。批量轮次写一条
     * 签到历史，写失败不影响本轮回包（与上游一致）。
     *
     * [selectedIds] 对应 `/checkin/start` 的 `ids`：非空时只签这些 id，`skipped`
     * 按「请求里有、候选里找不到」计（上游 `selected.len().saturating_sub(targets.len())`）。
     */
    suspend fun runManualBatch(
        accounts: List<JsonObject>,
        policy: CheckinBatchPolicy = CheckinBatchPolicy(),
        selectedIds: List<String>? = null,
    ): ManualBatchOutcome {
        val lease = tryStartManualBatch() ?: return ManualBatchOutcome.Busy
        try {
            val summary = executeSelected(
                accounts = accounts,
                selectedIds = selectedIds,
                policy = policy,
                source = CheckinRunSource.MANUAL,
                budgetMillis = policy.budgetMillis ?: MANUAL_BATCH_BUDGET_MS,
                lease = lease,
                progress = null,
                recordHistory = true,
            )
            return ManualBatchOutcome.Completed(summary)
        } finally {
            releaseManualBatch(lease)
        }
    }

    /**
     * 单账号签到（`POST /api/accounts/checkin` 带 id）。
     *
     * 不抢标记、不设时间预算、不写历史台账；应答形状与批量相同（`total=1`）。
     * 上游单签也不进历史 —— 否则签到中心时间线会被「今天 09:12 签了浣熊-C」这种
     * 碎行淹没。
     */
    suspend fun runSingle(
        account: JsonObject,
        reason: String = DEFAULT_MANUAL_CHECKIN_REASON,
    ): CheckinBatchSummary = executeSelected(
        accounts = listOf(account),
        selectedIds = null,
        policy = CheckinBatchPolicy(reason = reason),
        source = CheckinRunSource.SINGLE,
        budgetMillis = null,
        lease = null,
        progress = null,
        recordHistory = false,
    )

    /**
     * 起一轮后台手动批量（`POST /api/accounts/checkin/start`）。
     *
     * 返回的 [CheckinManualJobStatus] 是**起跑那一刻**的快照（`running=true`、
     * 进度全 0），与上游「先算状态再 spawn」一致；之后用 [manualJobStatus] 轮询。
     * 与同步批量共用同一个「执行中」标记与叫停标志。
     *
     * 后台默认上限 [BACKGROUND_CHECKIN_JOB_CAP_MS]（30 分钟），可用
     * [CheckinBatchPolicy.budgetMillis] 覆盖（测试用极小值）。
     */
    fun startManualJob(
        accounts: List<JsonObject>,
        policy: CheckinBatchPolicy = CheckinBatchPolicy(),
        selectedIds: List<String>? = null,
    ): ManualJobStart {
        val lease = tryStartManualBatch() ?: return ManualJobStart.Busy
        val progress = Progress()
        val state = ManualJobState(progress, clock.nowMillis())
        synchronized(lock) {
            manualJob = state
        }
        val started = state.status()
        val jobPolicy = policy.copy(
            budgetMillis = policy.budgetMillis ?: BACKGROUND_CHECKIN_JOB_CAP_MS,
        )
        try {
            launchJob(lease, state, accounts, selectedIds, jobPolicy)
        } catch (error: Throwable) {
            // 极端情况下 launch 本身失败（作用域已关闭等）：不能把「执行中」标记漏掉。
            finishJob(lease, state, abnormalJobResult())
            throw error
        }
        return ManualJobStart.Started(started)
    }

    /**
     * 后台一轮的当前状态；没起过返回 [CheckinManualJobStatus.idle]。
     *
     * 跑完的 `result` 一直保留到下一轮开始 —— 界面晚一步来取也取得到（上游同一行为）。
     */
    fun manualJobStatus(): CheckinManualJobStatus = synchronized(lock) {
        manualJob?.status() ?: CheckinManualJobStatus.idle()
    }

    /**
     * 叫停当前手动批量（同步 / 后台都算），对应 `POST /api/accounts/checkin/cancel`。
     *
     * 只置位标志、不等待：执行体在两个账号之间看一眼，停下来后带着已有结果照常应答。
     * 没有手动批量在跑（或定时签到在跑）时返回 `false`。重复叫停只要这一轮还没结束
     * 就仍返回 `true`（标志已置位，与上游 `manual_cancel.is_some()` 同口径）。
     */
    fun cancelManualBatch(): Boolean = synchronized(lock) {
        val flag = manualCancel ?: return@synchronized false
        flag.cancel()
        true
    }

    /** 当前是否有手动批量/后台一轮占着「执行中」标记（定时签到接入时用来共享互斥）。 */
    fun isRunning(): Boolean = synchronized(lock) { activeLease != null }

    // ── 执行体 ────────────────────────────────────────────────

    private suspend fun executeSelected(
        accounts: List<JsonObject>,
        selectedIds: List<String>?,
        policy: CheckinBatchPolicy,
        source: CheckinRunSource,
        budgetMillis: Long?,
        lease: ManualBatchLease?,
        progress: Progress?,
        recordHistory: Boolean,
    ): CheckinBatchSummary {
        val selection = selectTargets(accounts, selectedIds)
        val targets = prioritizeTargets(
            selection.targets,
            policy.interactiveProviders,
            policy.deferCaptcha,
            clock.nowMillis(),
        )
        var control = if (budgetMillis == null) {
            // 单账号：上游 unwrap_or_default()，一路签到底（只有一个账号，也谈不上预算）。
            BatchControl.default()
        } else {
            BatchControl.within(budgetMillis, clock::monotonicNanos)
        }
        lease?.let { control = control.cancellable(it.cancel) }
        progress?.let { control = control.reporting(it) }

        val run = stepThrough(targets, control) { account ->
            runner.run(account, CheckinRunContext(source, policy.reason))
        }
        val summary = summarize(run, selection.skipped)
        if (recordHistory) {
            val entry = CheckinHistoryEntry.from(summary, policy.reason, clock.nowMillis())
            try {
                history.record(entry)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                // 台账缺一条不该让这次签到的响应报错：积分已经在上游领到了。
            }
        }
        return summary
    }

    private fun summarize(run: BatchRun, skipped: Int): CheckinBatchSummary {
        val results = run.rows
        val failures = results.mapNotNull(::failureOf)
        return CheckinBatchSummary(
            results = results,
            // succeeded 只数「真领到」的：day_completed && claim 说今天完成。
            // 活跃链路（report / webConversation）只进 active，不并进 succeeded。
            succeeded = results.count { row ->
                row["error"].asTextOrNull() == null && claimCompletedToday(row["claim"])
            },
            active = results.count(::isActive),
            total = results.size,
            skipped = skipped,
            failed = failures.take(CHECKIN_FAILED_PREVIEW_LIMIT),
            failedCount = failures.size,
            stopped = run.stopped,
            remaining = run.remaining.size,
        )
    }

    private data class TargetSelection(
        val targets: List<JsonObject>,
        val skipped: Int,
    )

    private fun selectTargets(
        accounts: List<JsonObject>,
        selectedIds: List<String>?,
    ): TargetSelection {
        val ids = selectedIds ?: return TargetSelection(accounts, 0)
        val wanted = ids.toSet()
        val targets = accounts.filter { account ->
            accountId(account)?.let(wanted::contains) == true
        }
        // 上游 saturating_sub：请求里的 id 可能重复、也可能已不在候选集里。
        return TargetSelection(targets, (ids.size - targets.size).coerceAtLeast(0))
    }

    private fun accountId(account: JsonObject): String? = account["id"].asStringOrNull()

    // ── 后台任务状态机 ────────────────────────────────────────

    private fun launchJob(
        lease: ManualBatchLease,
        state: ManualJobState,
        accounts: List<JsonObject>,
        selectedIds: List<String>?,
        policy: CheckinBatchPolicy,
    ): Job {
        val job = scope.launch {
            try {
                val summary = executeSelected(
                    accounts = accounts,
                    selectedIds = selectedIds,
                    policy = policy,
                    source = CheckinRunSource.MANUAL,
                    budgetMillis = policy.budgetMillis ?: BACKGROUND_CHECKIN_JOB_CAP_MS,
                    lease = lease,
                    progress = state.progress,
                    recordHistory = true,
                )
                finishJob(lease, state, summary.toJson())
            } catch (error: CancellationException) {
                finishJob(lease, state, abnormalJobResult())
                throw error
            } catch (error: Throwable) {
                finishJob(lease, state, jobFailureResult(error))
            }
        }
        // 与上游 FinishJob 的 Drop guard 对齐：任务在开始前就被取消时，上面 catch 不会执行，
        // 这里兜底释放标记并落「签到任务异常结束」，否则「执行中」会永久泄漏。
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                finishJob(lease, state, abnormalJobResult())
            }
        }
        return job
    }

    /**
     * 收尾：先释放标记（上游 drop(batch) 在前），再落结果。
     *
     * 两步在同一把锁里完成，`manualJobStatus` 不会看到「标记已放、结果还没落」的中间态。
     * 幂等：正常完成与 `invokeOnCompletion` 可能各走一次，`state.finish` 只认第一次。
     */
    private fun finishJob(lease: ManualBatchLease, state: ManualJobState, result: JsonObject) {
        synchronized(lock) {
            releaseManualBatchLocked(lease)
            state.finish(result)
        }
    }

    private fun tryStartManualBatch(): ManualBatchLease? = synchronized(lock) {
        if (activeLease != null) return@synchronized null
        val cancel = CancelFlag()
        val lease = ManualBatchLease(cancel)
        activeLease = lease
        manualCancel = cancel
        lease
    }

    private fun releaseManualBatch(lease: ManualBatchLease) {
        synchronized(lock) {
            releaseManualBatchLocked(lease)
        }
    }

    private fun releaseManualBatchLocked(lease: ManualBatchLease) {
        // 只有还是这一轮的标志才放开：幂等的二次收尾不能把下一轮刚抢到的标记放掉。
        if (activeLease?.cancel?.isSame(lease.cancel) == true) {
            activeLease = null
            manualCancel = null
        }
    }

    private fun jobFailureResult(error: Throwable): JsonObject =
        if (error is CheckinRuntimeException) {
            buildJsonObject {
                put("error", error.message ?: CHECKIN_JOB_ABNORMAL_END_MESSAGE)
                put("status", error.statusCode)
            }
        } else {
            abnormalJobResult()
        }

    private fun abnormalJobResult(): JsonObject = buildJsonObject {
        put("error", CHECKIN_JOB_ABNORMAL_END_MESSAGE)
    }

    private class ManualBatchLease(val cancel: CancelFlag)

    private class ManualJobState(
        val progress: Progress,
        val startedAt: Long,
    ) {
        private val result = AtomicReference<JsonObject?>(null)

        fun status(): CheckinManualJobStatus {
            val snapshot = progress.snapshot()
            val current = result.get()
            return CheckinManualJobStatus(
                running = current == null,
                startedAt = startedAt,
                done = snapshot.done,
                total = snapshot.total,
                failed = snapshot.failed,
                result = current,
            )
        }

        fun finish(value: JsonObject) {
            result.compareAndSet(null, value)
        }
    }
}

// ── 结果判定：与纯逻辑 failureOf 的私有判据同源（上游 day_completed / active） ──

private val NEGATIVE_COMPLETION_MARKERS = listOf("可能", "未能", "未见", "失败")

/** 上游 `checkin_completed_today`：claim 是否表示今天真领到了。 */
private fun claimCompletedToday(claim: JsonElement?): Boolean {
    val claimObject = claim as? JsonObject ?: return false
    if (claimObject["error"].asTextOrNull() != null) return false
    val outcome = claimObject["outcome"].asStringOrNull()
    if (outcome != null) {
        return outcome == "claimed" || outcome == "done"
    }
    if (claimObject["success"].asBoolOrNull() == true ||
        claimObject["alreadyCompleted"].asBoolOrNull() == true
    ) {
        return true
    }
    val message = claimObject["msg"].asStringOrNull() ?: ""
    if (NEGATIVE_COMPLETION_MARKERS.any(message::contains)) return false
    return message.contains("已签到") || message.contains("已领取")
}

/**
 * 上游 `active` 计数：活跃保活 / 活跃上报 / 网页会话任一成功。
 *
 * 注意它**不看行级 error**（上游 filter 也只读 activity 字段），因此不能拿
 * [failureOf] 反推 active —— 两类事故意分开计数。
 */
private fun isActive(row: JsonObject): Boolean {
    val activity = row["activity"] as? JsonObject ?: return false
    if (activity["pokeSucceeded"].asBoolOrNull() == true) return true
    val report = activity["report"] as? JsonObject
    if (report?.get("succeeded").asBoolOrNull() == true) return true
    val web = activity["webConversation"] as? JsonObject
    return web?.get("succeeded").asBoolOrNull() == true
}
