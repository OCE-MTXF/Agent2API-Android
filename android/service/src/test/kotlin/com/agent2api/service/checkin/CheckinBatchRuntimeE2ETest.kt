package com.agent2api.service.checkin

import com.agent2api.core.StopReason
import com.agent2api.core.VOUCHER_KV_CLAIMED_MAP
import com.agent2api.core.VoucherCampaign
import com.agent2api.core.checkedInToday
import com.agent2api.core.failureOf
import com.agent2api.core.parseClaimedRecord
import com.agent2api.core.parseVoucherClaimedMap
import com.agent2api.service.checkin.runtime.CheckinAccountRunner
import com.agent2api.service.checkin.runtime.CheckinBatchClock
import com.agent2api.service.checkin.runtime.CheckinBatchPolicy
import com.agent2api.service.checkin.runtime.CheckinBatchRuntime
import com.agent2api.service.checkin.runtime.CheckinBatchSummary
import com.agent2api.service.checkin.runtime.CheckinHistoryEntry
import com.agent2api.service.checkin.runtime.CheckinHistoryStore
import com.agent2api.service.checkin.runtime.CheckinManualJobStatus
import com.agent2api.service.checkin.runtime.CheckinRunContext
import com.agent2api.service.checkin.runtime.DEFAULT_MANUAL_CHECKIN_REASON
import com.agent2api.service.checkin.runtime.ManualBatchOutcome
import com.agent2api.service.checkin.runtime.ManualJobStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * 端到端（fake 依赖：无网络 / 无 Room / 无 Android framework）覆盖：
 *
 * - 现有 `com.agent2api.service.checkin.runtime.CheckinBatchRuntime`：批量子集成功/失败混合、
 *   并发只允许一轮（Busy）、幂等（今天已签的不再打上游）、取消后不再执行（含飞行中最后一个账号、
 *   45s 预算边界）、后台 job 状态、异常释放互斥、签到历史台账；
 * - 本任务新增的收益侧纯逻辑 `CheckinRunBenefits.kt`（同包）：连续签到天数边界（北京自然日）、
 *   发券落库 / 重复领取保留首次 claimedAt、券发放被拒/过期/空 code 不落库且不影响签到结果。
 */
class CheckinBatchRuntimeE2ETest {

    // ───────────────────── fixtures ─────────────────────

    private val testCampaign = VoucherCampaign(
        id = "camp-1",
        sponsorName = "合作赞助方",
        headline = "专属兑换码",
        description = "签到专享福利",
        inviteUrl = "https://agent2api.dev/invite/abc",
        imageUrl = "https://agent2api.dev/ad-assets/camp1.png",
        imageDarkUrl = "",
        revision = 1L,
    )

    private val t0: Long = beijingMillis(2026, 12, 27, 10, 0)

    private fun account(
        id: String,
        name: String = "账号$id",
        provider: String = "workbuddy",
        checkedInToday: Boolean? = null,
        checkinAt: Long? = null,
    ): JsonObject = buildJsonObject {
        put("id", id)
        put("name", name)
        put("provider", provider)
        if (checkedInToday != null) put("checkedInToday", checkedInToday)
        if (checkinAt != null) put("checkinAt", checkinAt)
    }

    private fun claimedRow(account: JsonObject, msg: String = "已领取每日积分"): JsonObject = buildJsonObject {
        put("id", account.text("id")!!)
        put("name", account.text("name")!!)
        putJsonObject("claim") {
            put("success", true)
            put("alreadyCompleted", false)
            put("outcome", "claimed")
            put("msg", msg)
        }
    }

    private fun doneRow(account: JsonObject): JsonObject = buildJsonObject {
        put("id", account.text("id")!!)
        put("name", account.text("name")!!)
        putJsonObject("claim") {
            put("success", true)
            put("alreadyCompleted", true)
            put("outcome", "done")
            put("msg", "今日已签到")
        }
    }

    private fun errorRow(account: JsonObject, message: String): JsonObject = buildJsonObject {
        put("id", account.text("id")!!)
        put("name", account.text("name")!!)
        put("error", message)
    }

    private fun pendingRow(account: JsonObject): JsonObject = buildJsonObject {
        put("id", account.text("id")!!)
        put("name", account.text("name")!!)
        putJsonObject("claim") {
            put("success", false)
            put("outcome", "inactive")
            put("msg", "没有可领取的签到活动")
        }
    }

    private fun grantData(code: String, campaignId: String = "camp-1"): JsonObject = buildJsonObject {
        put("claimed", true)
        put("code", code)
        put("campaignId", campaignId)
        put("inviteUrl", "https://agent2api.dev/invite/abc")
    }

    private fun ManualBatchOutcome.summaryOrFail(): CheckinBatchSummary = when (this) {
        is ManualBatchOutcome.Completed -> summary
        ManualBatchOutcome.Busy -> throw AssertionError("expected Completed, got Busy")
    }

    // ───────────────────── 1. 混合结果 ─────────────────────

    @Test
    fun mixed_batch_reports_succeeded_failed_pending_and_writes_one_history_round() = runTest {
        val accounts = listOf(account("a1"), account("a2"), account("a3"), account("a4"))
        val runner = FakeRunner { account, _ ->
            when (account.text("id")) {
                "a1" -> claimedRow(account)
                "a2" -> errorRow(account, "网络超时")
                "a3" -> pendingRow(account) // 中性未领取：不算失败，也不算 succeeded
                else -> errorRow(account, "HTTP 502 上游异常")
            }
        }
        val history = RecordingHistory()
        val clock = FakeClock(nowMillis = t0)
        val runtime = CheckinBatchRuntime(runner = runner, history = history, clock = clock, scope = this)

        val summary = runtime.runManualBatch(accounts).summaryOrFail()

        assertEquals(4, summary.total)
        assertEquals(4, summary.results.size)
        assertEquals(1, summary.succeeded) // 只有 a1 真领到
        assertEquals(0, summary.active)
        assertEquals(2, summary.failedCount)
        assertEquals(
            listOf("账号a2（网络超时）", "账号a4（HTTP 502 上游异常）"),
            summary.failed,
        )
        assertNull(summary.stopped)
        assertEquals(0, summary.remaining)
        assertEquals(listOf("a1", "a2", "a3", "a4"), summary.results.map { it.text("id") })
        assertEquals("账号a2（网络超时）", failureOf(summary.results[1]))
        assertEquals("账号a4（HTTP 502 上游异常）", failureOf(summary.results[3]))
        assertNull(failureOf(summary.results[0]))
        assertNull(failureOf(summary.results[2]))
        assertEquals(listOf("a1", "a2", "a3", "a4"), runner.calls)
        assertFalse(runtime.isRunning())

        // 一轮批量只写一条历史；单账号明细由 runner 负责（此处不写）
        assertEquals(1, history.entries.size)
        val entry = history.entries.single()
        assertEquals(DEFAULT_MANUAL_CHECKIN_REASON, entry.reason)
        assertEquals("2026-12-27", entry.date)
        assertEquals(t0, entry.atMillis)
        assertEquals(1, entry.succeeded)
        assertEquals(4, entry.total)
        assertEquals(0, entry.skipped)
        assertEquals(2, entry.failedCount)
        assertEquals(listOf("账号a2（网络超时）", "账号a4（HTTP 502 上游异常）"), entry.failed)
    }

    // ───────────────────── 2. 批量子集 ─────────────────────

    @Test
    fun selected_ids_narrow_targets_in_candidate_order_and_unknown_ids_count_skipped() = runTest {
        val accounts = listOf(account("a1"), account("a2"), account("a3"), account("a4"))
        val runner = FakeRunner { account, _ -> claimedRow(account) }
        val runtime = CheckinBatchRuntime(
            runner = runner,
            history = RecordingHistory(),
            clock = FakeClock(nowMillis = t0),
            scope = this,
        )

        // 请求 [a4, a1, ghost]：候选顺序 a1..a4 决定结果顺序；ghost 不在候选里 → skipped=1
        val summary = runtime.runManualBatch(accounts, selectedIds = listOf("a4", "a1", "ghost")).summaryOrFail()
        assertEquals(listOf("a1", "a4"), runner.calls)
        assertEquals(listOf("a1", "a4"), summary.results.map { it.text("id") })
        assertEquals(2, summary.total)
        assertEquals(1, summary.skipped)
        assertEquals(2, summary.succeeded)
        assertEquals(0, summary.failedCount)

        // 子集为空：什么都不执行，也不产出结果行
        runner.calls.clear()
        val empty = runtime.runManualBatch(accounts, selectedIds = emptyList()).summaryOrFail()
        assertTrue(runner.calls.isEmpty())
        assertEquals(0, empty.total)
        assertEquals(0, empty.skipped)
    }

    // ───────────────────── 3. 幂等：今天已签跳过 ─────────────────────

    @Test
    fun account_already_checked_in_today_returns_done_row_without_hitting_upstream() = runTest {
        val accounts = listOf(account("a1", checkedInToday = true), account("a2", checkedInToday = false))
        val executed = ArrayList<String>()
        val runner = FakeRunner { account, _ ->
            // 宿主 runner 的幂等闸：今天已签的账号直接产出「已完成」行，不发起签到请求
            if (checkedInToday(account, t0)) {
                doneRow(account)
            } else {
                executed.add(account.text("id")!!)
                claimedRow(account)
            }
        }
        val runtime = CheckinBatchRuntime(
            runner = runner,
            history = RecordingHistory(),
            clock = FakeClock(nowMillis = t0),
            scope = this,
        )

        val summary = runtime.runManualBatch(accounts).summaryOrFail()

        // 运行时总是先按 prioritizeTargets 排序：今天未签的 a2 排在已签的 a1 前面，runner 调用顺序同此
        assertEquals(listOf("a2", "a1"), runner.calls) // 两个账号都产出了结果行
        assertEquals(listOf("a2"), executed) // 只有 a2 真的打了上游
        assertEquals(2, summary.total)
        assertEquals(2, summary.succeeded) // 已完成行（outcome=done）与真领到行都计入 succeeded
        assertEquals(0, summary.failedCount)
        // 运行时总是先按 prioritizeTargets 排序：今天未签的 a2 排在已签的 a1 前面
        assertEquals(listOf("a2", "a1"), summary.results.map { it.text("id") })
        val skipRow = summary.results[1]
        assertEquals("done", (skipRow["claim"] as JsonObject).text("outcome"))
        assertFalse(skipRow.containsKey("error"))
        assertEquals("claimed", (summary.results[0]["claim"] as JsonObject).text("outcome"))
    }

    @Test
    fun checkinAt_today_in_beijing_is_skipped_but_yesterday_late_is_executed() = runTest {
        val now = t0 // 2026-12-27 10:00 +08:00
        val todayMorning = beijingMillis(2026, 12, 27, 8, 0)
        val yesterdayLate = beijingMillis(2026, 12, 26, 23, 59)
        val todayMidnight = beijingMillis(2026, 12, 27, 0, 0)
        val beijingTodayViaUtc = beijingMillis(2026, 12, 27, 0, 30) // UTC 仍是 12-26 16:30
        val accounts = listOf(
            account("a1", checkinAt = todayMorning),
            account("a2", checkinAt = yesterdayLate),
            account("a3", checkinAt = todayMidnight),
            account("a4", checkinAt = beijingTodayViaUtc),
        )
        val executed = ArrayList<String>()
        val runner = FakeRunner { account, _ ->
            if (checkedInToday(account, now)) {
                doneRow(account)
            } else {
                executed.add(account.text("id")!!)
                claimedRow(account)
            }
        }
        val runtime = CheckinBatchRuntime(
            runner = runner,
            history = RecordingHistory(),
            clock = FakeClock(nowMillis = now),
            scope = this,
        )

        val summary = runtime.runManualBatch(accounts).summaryOrFail()

        assertEquals(listOf("a2"), executed) // 只有昨天 23:59（北京时间）的 a2 还要签
        assertEquals(4, summary.total)
        assertEquals(4, summary.succeeded)
        // 未签的 a2 排序在前，其余保持原顺序
        assertEquals(listOf("a2", "a1", "a3", "a4"), summary.results.map { it.text("id") })
        assertEquals(
            listOf("claimed", "done", "done", "done"),
            summary.results.map { (it["claim"] as JsonObject).text("outcome") },
        )
    }

    // ───────────────────── 4. 并发：只允许一轮 ─────────────────────

    @Test
    fun concurrent_batch_is_rejected_busy_then_next_round_runs_after_completion() = runTest {
        val accounts = listOf(account("a1"), account("a2"))
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val runner = FakeRunner { account, _ ->
            started.complete(Unit)
            release.await()
            claimedRow(account)
        }
        val runtime = CheckinBatchRuntime(
            runner = runner,
            history = RecordingHistory(),
            clock = FakeClock(nowMillis = t0),
            scope = this,
        )

        val first = async { runtime.runManualBatch(accounts) }
        started.await()
        assertTrue(runtime.isRunning())

        // 第二轮并发进入：拿不到「执行中」标记 → Busy（路由层映射为 400 签到正在执行中，请稍候）
        val second = runtime.runManualBatch(accounts)
        assertEquals(ManualBatchOutcome.Busy, second)
        assertTrue(runtime.isRunning())

        release.complete(Unit)
        val firstOutcome = first.await()
        assertTrue(firstOutcome is ManualBatchOutcome.Completed)
        val summary = (firstOutcome as ManualBatchOutcome.Completed).summary
        assertEquals(2, summary.total)
        assertEquals(2, summary.succeeded)
        assertEquals(0, summary.failedCount)
        assertFalse(runtime.isRunning())

        // 第一轮收尾后互斥已释放：下一轮能正常跑，且结果按候选顺序
        val third = runtime.runManualBatch(listOf(account("a1"))).summaryOrFail()
        assertEquals(1, third.total)
        assertEquals(1, third.succeeded)
        assertEquals("a1", third.results.single().text("id"))
    }

    // ───────────────────── 5. 取消 ─────────────────────

    @Test
    fun cancel_during_first_account_stops_remaining_and_cancel_is_false_when_idle() = runTest {
        val accounts = listOf(account("a1"), account("a2"), account("a3"))
        val runtimeRef = arrayOfNulls<CheckinBatchRuntime>(1)
        val executorCalls = ArrayList<String>()
        val history = RecordingHistory()
        val runner = FakeRunner { account, _ ->
            val id = account.text("id")!!
            executorCalls.add(id)
            if (id == "a1") assertTrue(runtimeRef[0]!!.cancelManualBatch()) // 在飞行的 a1 里叫停
            claimedRow(account)
        }
        val runtime = CheckinBatchRuntime(
            runner = runner,
            history = history,
            clock = FakeClock(nowMillis = t0),
            scope = this,
        )
        runtimeRef[0] = runtime

        assertFalse(runtime.cancelManualBatch()) // 空闲时没有可取消的一轮

        val summary = runtime.runManualBatch(accounts).summaryOrFail()

        assertEquals(listOf("a1"), executorCalls) // 后两个账号一个都没开出去
        assertEquals(listOf("a1"), summary.results.map { it.text("id") })
        assertEquals(1, summary.total)
        assertEquals(1, summary.succeeded)
        assertEquals(0, summary.failedCount)
        assertEquals(StopReason.CANCELLED, summary.stopped)
        assertEquals(2, summary.remaining)
        // 跑完后互斥已释放，再次取消无效
        assertFalse(runtime.isRunning())
        assertFalse(runtime.cancelManualBatch())
        // 被取消的一轮同样写一条历史台账
        assertEquals(1, history.entries.size)
    }

    @Test
    fun cancel_during_the_last_account_does_not_mark_batch_stopped() = runTest {
        val accounts = listOf(account("a1"), account("a2"))
        val runtimeRef = arrayOfNulls<CheckinBatchRuntime>(1)
        val executorCalls = ArrayList<String>()
        val runner = FakeRunner { account, _ ->
            val id = account.text("id")!!
            executorCalls.add(id)
            if (id == "a2") {
                // 最后一个账号执行期间叫停：后面已经没有账号可开，整轮不算 stopped
                assertTrue(runtimeRef[0]!!.cancelManualBatch())
            }
            claimedRow(account)
        }
        val history = RecordingHistory()
        val runtime = CheckinBatchRuntime(
            runner = runner,
            history = history,
            clock = FakeClock(nowMillis = t0),
            scope = this,
        )
        runtimeRef[0] = runtime

        val summary = runtime.runManualBatch(accounts).summaryOrFail()

        assertEquals(listOf("a1", "a2"), executorCalls)
        assertEquals(2, summary.total)
        assertEquals(2, summary.succeeded)
        assertNull(summary.stopped)
        assertEquals(0, summary.remaining)
        assertEquals(2, summary.results.size)
        assertEquals(1, history.entries.size)
    }

    @Test
    fun deadline_stops_before_next_account_but_inflight_account_completes() = runTest {
        val accounts = listOf(account("a1"), account("a2"), account("a3"), account("a4"))
        val clock = FakeClock(nowMillis = t0)
        val executorCalls = ArrayList<String>()
        val runner = FakeRunner { account, _ ->
            executorCalls.add(account.text("id")!!)
            clock.monotonicNanos += 20_000_000_000L // 每个账号耗时 20s
            claimedRow(account)
        }
        val runtime = CheckinBatchRuntime(
            runner = runner,
            history = RecordingHistory(),
            clock = clock,
            scope = this,
        )

        val summary = runtime.runManualBatch(accounts, CheckinBatchPolicy(budgetMillis = 45_000L)).summaryOrFail()

        // 开始前: 0<45s → a1；20s<45s → a2；40s<45s → a3（跑完已 60s）；开 a4 前 60s>=45s → DEADLINE
        assertEquals(listOf("a1", "a2", "a3"), executorCalls)
        assertEquals(listOf("a1", "a2", "a3"), summary.results.map { it.text("id") })
        assertEquals(3, summary.total)
        assertEquals(3, summary.succeeded)
        assertEquals(0, summary.failedCount)
        assertEquals(StopReason.DEADLINE, summary.stopped)
        assertEquals(1, summary.remaining)
        assertFalse(runtime.isRunning())
    }

    // ───────────────────── 6. 异常 / 后台 job ─────────────────────

    @Test
    fun runner_exception_propagates_releases_lease_and_next_round_still_runs() = runTest {
        val accounts = listOf(account("a1"))
        var shouldThrow = true
        val runner = FakeRunner { account, _ ->
            if (shouldThrow) throw IllegalStateException("上游连接中断")
            claimedRow(account)
        }
        val history = RecordingHistory()
        val runtime = CheckinBatchRuntime(
            runner = runner,
            history = history,
            clock = FakeClock(nowMillis = t0),
            scope = this,
        )

        val failure = runCatching { runtime.runManualBatch(accounts) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals("上游连接中断", failure!!.message)
        // 异常路径也必须释放「执行中」标记，否则之后永远 Busy
        assertFalse(runtime.isRunning())
        assertFalse(runtime.cancelManualBatch())
        assertTrue(history.entries.isEmpty()) // 异常中断的一轮不写台账

        shouldThrow = false
        val summary = runtime.runManualBatch(accounts).summaryOrFail()
        assertEquals(1, summary.succeeded)
        assertEquals(1, history.entries.size)
    }

    @Test
    fun manual_job_reports_progress_keeps_result_and_clears_it_on_next_round() = runTest {
        val accounts = listOf(account("a1"), account("a2"))
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val runner = FakeRunner { account, _ ->
            started.complete(Unit)
            release.await()
            claimedRow(account)
        }
        val history = RecordingHistory()
        val clock = FakeClock(nowMillis = t0)
        val runtime = CheckinBatchRuntime(runner = runner, history = history, clock = clock, scope = this)

        val start = runtime.startManualJob(accounts)
        assertTrue(start is ManualJobStart.Started)
        val initial = (start as ManualJobStart.Started).status
        assertTrue(initial.running)
        assertEquals(0, initial.done)
        assertEquals(0, initial.total)
        assertNull(initial.result)

        runCurrent() // 让后台 job 跑到第一个账号的 await
        started.await()
        assertTrue(runtime.manualJobStatus().running)
        assertTrue(runtime.isRunning())
        // 后台一轮占着标记时，同步批量被挡
        assertEquals(ManualBatchOutcome.Busy, runtime.runManualBatch(accounts))

        release.complete(Unit)
        advanceUntilIdle()
        val finished = runtime.manualJobStatus()
        assertFalse(finished.running)
        assertEquals(2, finished.done)
        assertEquals(2, finished.total)
        assertEquals(0, finished.failed)
        val result = finished.result
        assertNotNull(result)
        assertEquals(2, result!!.int("succeeded"))
        assertEquals(2, result.int("total"))
        assertEquals(0, result.int("failedCount"))
        assertEquals(1, history.entries.size) // 后台一轮同样写历史
        assertFalse(runtime.isRunning())

        // 起下一轮：旧结果立刻清空（running=true, done=0, result=null）
        val second = runtime.startManualJob(accounts)
        assertTrue(second is ManualJobStart.Started)
        val next = (second as ManualJobStart.Started).status
        assertTrue(next.running)
        assertEquals(0, next.done)
        assertNull(next.result)
        advanceUntilIdle()
        assertFalse(runtime.manualJobStatus().running)
    }

    // ───────────────────── 7. 连续签到天数边界 ─────────────────────

    @Test
    fun streak_increments_on_consecutive_day_stays_on_same_day_and_resets_after_gap() = runTest {
        val now = beijingMillis(2026, 12, 27, 10, 0)
        assertEquals(4, nextCheckinStreak(3, "2026-12-26", now)) // 昨天签过 → +1
        assertEquals(2, nextCheckinStreak(1, "2026-12-26", now))
        assertEquals(3, nextCheckinStreak(3, "2026-12-27", now)) // 同日重复签到不增长
        assertEquals(1, nextCheckinStreak(3, "2026-12-25", now)) // 断签（前天 / 更早）→ 重置 1
        assertEquals(1, nextCheckinStreak(7, "2026-12-24", now))
        assertEquals(1, nextCheckinStreak(0, null, now)) // 从未签到 → 1
        assertEquals(1, nextCheckinStreak(5, "", now))
        assertEquals(1, nextCheckinStreak(7, "not-a-date", now)) // 非法日期串 → 重置 1
        assertEquals(1, nextCheckinStreak(0, "2026-12-26", now)) // 历史天数缺失但昨天签过 → 至少 1
        assertEquals(1, nextCheckinStreak(1, "2026-12-27", now)) // 同日 + 只有 1 天 → 保持 1
    }

    @Test
    fun streak_boundaries_follow_beijing_calendar_day_not_utc_or_elapsed_hours() = runTest {
        // 北京时间 2026-12-27 00:05（UTC 仍是 12-26 16:05）：上次 12-26 视为「昨天」→ +1
        val earlyMorning = beijingMillis(2026, 12, 27, 0, 5)
        assertEquals(5, nextCheckinStreak(4, "2026-12-26", earlyMorning))
        assertEquals(1, nextCheckinStreak(4, "2026-12-25", earlyMorning)) // 12-25 → 前天 → 重置

        // 23:59 仍是 12-27：上次 12-27 同日不变；上次 12-26 → +1
        val lateNight = beijingMillis(2026, 12, 27, 23, 59)
        assertEquals(4, nextCheckinStreak(4, "2026-12-27", lateNight))
        assertEquals(5, nextCheckinStreak(4, "2026-12-26", lateNight))

        // 23:59 → 次日 00:00 跨天 +1（只隔一分钟也不是重置）
        val nextMidnight = beijingMillis(2026, 12, 28, 0, 0)
        assertEquals(5, nextCheckinStreak(4, "2026-12-27", nextMidnight))

        // 隔一天 00:00 再看 12-27：断签 → 重置 1
        val twoDaysLater = beijingMillis(2026, 12, 29, 0, 0)
        assertEquals(1, nextCheckinStreak(4, "2026-12-27", twoDaysLater))

        // 北京时间日期键的边界本身：12-27 00:05 的前一分钟仍是 12-27 00:04（UTC 12-26 16:04），日期键不变
        assertEquals("2026-12-27", beijingDateKeyOf(earlyMorning))
        assertEquals("2026-12-27", beijingDateKeyOf(earlyMorning - 60_000))
    }

    // ───────────────────── 8. 合作券 ─────────────────────

    @Test
    fun voucher_grant_on_success_is_persisted_and_repeat_claim_keeps_first_claimedAt() = runTest {
        val kv = MemoryKv()
        val clock = FakeClock(nowMillis = t0)
        val firstOutcomes = ArrayList<VoucherOutcome>()
        val benefits = CheckinVoucherBenefits(
            issuer = VoucherIssuer { _, _, _ -> grantData("A2A-TEST-CODE") },
            kv = kv,
        )
        // 批量 runner 的收益挂点：签上了 → 发券
        val runner = FakeRunner { account, _ ->
            val row = claimedRow(account)
            if (checkinCompletedForBenefit(row)) {
                firstOutcomes.add(benefits.grantFor(account, testCampaign, clock.nowMillis()))
            }
            row
        }
        val runtime = CheckinBatchRuntime(
            runner = runner,
            history = RecordingHistory(),
            clock = clock,
            scope = this,
        )

        val summary = runtime.runManualBatch(listOf(account("a1"))).summaryOrFail()
        assertEquals(1, summary.succeeded)

        val first = firstOutcomes.single() as VoucherOutcome.Granted
        assertTrue(first.firstClaim)
        assertEquals("A2A-TEST-CODE", first.record.code)
        assertEquals("camp-1", first.record.campaignId)
        assertEquals("合作赞助方", first.record.sponsorName) // 由缓存活动补全
        assertEquals(t0, first.record.claimedAt)
        val stored1 = parseStoredRecord(kv)
        assertNotNull(stored1)
        assertEquals("A2A-TEST-CODE", stored1!!.text("code"))
        assertEquals("camp-1", stored1.text("campaignId"))
        assertEquals("合作赞助方", stored1.text("sponsorName"))
        assertEquals(t0, stored1.long("claimedAt") ?: -1L)
        assertEquals(1, kv.puts)

        // 十分钟后再领一次同一活动：code 更新，claimedAt 保留首次时间
        clock.nowMillis = t0 + 600_000L
        val secondOutcomes = ArrayList<VoucherOutcome>()
        val benefits2 = CheckinVoucherBenefits(
            issuer = VoucherIssuer { _, _, _ -> grantData("A2A-TEST-CODE-2") },
            kv = kv,
        )
        val runner2 = FakeRunner { account, _ ->
            val row = claimedRow(account)
            if (checkinCompletedForBenefit(row)) {
                secondOutcomes.add(benefits2.grantFor(account, testCampaign, clock.nowMillis()))
            }
            row
        }
        val runtime2 = CheckinBatchRuntime(
            runner = runner2,
            history = RecordingHistory(),
            clock = clock,
            scope = this,
        )
        runtime2.runManualBatch(listOf(account("a1"))).summaryOrFail()

        val second = secondOutcomes.single() as VoucherOutcome.Granted
        assertFalse(second.firstClaim)
        assertEquals("A2A-TEST-CODE-2", second.record.code)
        assertEquals(t0, second.record.claimedAt) // 首次领取时间不变
        val stored2 = parseStoredRecord(kv)
        assertNotNull(stored2)
        assertEquals("A2A-TEST-CODE-2", stored2!!.text("code"))
        assertEquals(t0, stored2.long("claimedAt") ?: -1L)
        assertEquals(2, kv.puts)
    }

    @Test
    fun voucher_rejected_expired_empty_code_or_failed_account_is_not_persisted_and_does_not_fail_checkin() = runTest {
        val accounts = listOf(account("a1"), account("a2"), account("a3"), account("a4"), account("a5"))
        val issuerCalls = ArrayList<String>()
        val issuer = VoucherIssuer { account, _, _ ->
            val id = account.text("id")!!
            issuerCalls.add(id)
            when (id) {
                "a1" -> buildJsonObject { // 活动已过期：官网 claimed=false
                    put("claimed", false)
                    put("message", "活动已过期")
                }
                "a2" -> buildJsonObject { // 官网 claimed=true 但 code 为空
                    put("claimed", true)
                    put("code", "   ")
                    put("campaignId", "camp-1")
                }
                "a3" -> null // 已领光 / 本轮不发
                else -> grantData("A2A-ONLY-A5")
            }
        }
        val kv = MemoryKv()
        val clock = FakeClock(nowMillis = t0)
        val benefits = CheckinVoucherBenefits(issuer = issuer, kv = kv)
        val outcomes = LinkedHashMap<String, VoucherOutcome>()
        val runner = FakeRunner { account, _ ->
            val id = account.text("id")!!
            if (id == "a4") {
                errorRow(account, "HTTP 502 上游异常")
            } else {
                val row = claimedRow(account)
                if (checkinCompletedForBenefit(row)) {
                    outcomes[id] = benefits.grantFor(account, testCampaign, clock.nowMillis())
                }
                row
            }
        }
        val runtime = CheckinBatchRuntime(
            runner = runner,
            history = RecordingHistory(),
            clock = clock,
            scope = this,
        )

        val summary = runtime.runManualBatch(accounts).summaryOrFail()

        // 发券被拒 / 过期 / 空 code 不影响签到结果：4 个签上，1 个失败
        assertEquals(5, summary.total)
        assertEquals(4, summary.succeeded)
        assertEquals(1, summary.failedCount)
        assertEquals(listOf("账号a4（HTTP 502 上游异常）"), summary.failed)
        // 失败账号根本不进发券流程；其余四个都尝试过
        assertEquals(listOf("a1", "a2", "a3", "a5"), issuerCalls)
        assertEquals(VoucherOutcome.Rejected("camp-1", VOUCHER_REJECT_NOT_CLAIMED), outcomes["a1"])
        assertEquals(VoucherOutcome.Rejected("camp-1", VOUCHER_REJECT_EMPTY_CODE), outcomes["a2"])
        assertEquals(VoucherOutcome.Rejected("camp-1", VOUCHER_REJECT_NOT_CLAIMED), outcomes["a3"])
        assertFalse(outcomes.containsKey("a4"))
        val granted = outcomes["a5"] as VoucherOutcome.Granted
        assertTrue(granted.firstClaim)
        assertEquals("A2A-ONLY-A5", granted.record.code)
        // 只有 a5 的券落库（a1/a2/a3 被拒的都不写）
        assertEquals(1, kv.puts)
        val stored = parseStoredRecord(kv)
        assertNotNull(stored)
        assertEquals("A2A-ONLY-A5", stored!!.text("code"))
    }

    // ───────────────────── helpers / fakes ─────────────────────

    private class FakeRunner(
        private val handler: suspend (JsonObject, CheckinRunContext) -> JsonObject,
    ) : CheckinAccountRunner {
        val calls = ArrayList<String>()

        override suspend fun run(account: JsonObject, context: CheckinRunContext): JsonObject {
            calls.add(account["id"]?.jsonPrimitive?.contentOrNull.orEmpty())
            return handler(account, context)
        }
    }

    private class FakeClock(
        var nowMillis: Long = 0L,
        var monotonicNanos: Long = 0L,
    ) : CheckinBatchClock {
        override fun nowMillis(): Long = nowMillis

        override fun monotonicNanos(): Long = monotonicNanos
    }

    private class RecordingHistory : CheckinHistoryStore {
        val entries = ArrayList<CheckinHistoryEntry>()

        override suspend fun list(): List<JsonObject> = entries.map { it.toJson() }

        override suspend fun record(entry: CheckinHistoryEntry) {
            entries.add(entry)
        }
    }

    private class MemoryKv : CheckinKvStore {
        val values = HashMap<String, String>()
        var puts = 0

        override suspend fun get(key: String): String? = values[key]

        override suspend fun put(key: String, value: String) {
            puts += 1
            values[key] = value
        }
    }

    private fun parseStoredRecord(kv: MemoryKv): JsonObject? {
        val raw = kv.values[VOUCHER_KV_CLAIMED_MAP] ?: return null
        val map = parseVoucherClaimedMap(raw)
        val record = map["camp-1"]?.let { parseClaimedRecord("camp-1", it) } ?: return null
        return record.toJson()
    }

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull()

    private fun JsonObject.long(key: String): Long? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toLongOrNull()

    private fun beijingMillis(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        OffsetDateTime.of(year, month, day, hour, minute, 0, 0, ZoneOffset.ofHours(8)).toInstant().toEpochMilli()
}
