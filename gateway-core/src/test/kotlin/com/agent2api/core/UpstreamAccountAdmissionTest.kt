package com.agent2api.core

import com.agent2api.core.UpstreamAccountAdmission.ACCOUNT_QUEUE_MAX_MAX_REQUESTS
import com.agent2api.core.UpstreamAccountAdmission.ACCOUNT_QUEUE_MAX_WAIT_SECONDS
import com.agent2api.core.UpstreamAccountAdmission.DEFAULT_ACCOUNT_QUEUE_MAX_REQUESTS
import com.agent2api.core.UpstreamAccountAdmission.DEFAULT_ACCOUNT_QUEUE_WAIT_SECONDS
import com.agent2api.core.UpstreamAccountAdmission.DEFAULT_RPM_WAIT_SECONDS
import com.agent2api.core.UpstreamAccountAdmission.FALLBACK_WAKE_MS
import com.agent2api.core.UpstreamAccountAdmission.MAX_ROUTE_ATTEMPTS
import com.agent2api.core.UpstreamAccountAdmission.OUTCOME_ADMITTED
import com.agent2api.core.UpstreamAccountAdmission.OUTCOME_QUEUE_DISABLED
import com.agent2api.core.UpstreamAccountAdmission.OUTCOME_QUEUE_FULL
import com.agent2api.core.UpstreamAccountAdmission.OUTCOME_TIMEOUT
import com.agent2api.core.UpstreamAccountAdmission.RPM_WAKE_LEAD_MS
import com.agent2api.core.UpstreamAccountAdmission.SNAPSHOT_OUTCOME
import com.agent2api.core.UpstreamAccountAdmission.SNAPSHOT_REASON
import com.agent2api.core.UpstreamAccountAdmission.SNAPSHOT_WAIT_MS
import com.agent2api.core.UpstreamAccountAdmission.AccountQueueSettings
import com.agent2api.core.UpstreamAccountAdmission.AdmissionAccount
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `UpstreamAccountAdmission` 的独立 JUnit4 测试（不依赖 Gradle / Android）。
 *
 * 断言分三类：
 * 1. 上游 `account_admission_tests.rs` 移植：`inspect_busy_ignores_unroutable_accounts`、
 *    `has_earlier_waiter_targets_account_or_is_unbound`、`rpm_wake_target_prefers_known_release`、
 *    `queue_wait_reason_keeps_direction`、`excluded_attempt_budget_is_capped`；
 * 2. 主循环每条分支的纯决策（`account_admission.rs` 行号见各测试 KDoc）与上游文案 / 日志逐字对齐；
 * 3. 上游配置默认值、钳制与边界。
 */
class UpstreamAccountAdmissionTest {

    // ── 常量与配置 ───────────────────────────────────────────────────────────

    @Test
    fun constantsMatchUpstreamDefaults() {
        assertEquals(100, MAX_ROUTE_ATTEMPTS) // core/upstream/mod.rs
        assertEquals(60L, DEFAULT_RPM_WAIT_SECONDS) // core/account_store/store_crud.rs
        assertEquals(60L, DEFAULT_ACCOUNT_QUEUE_WAIT_SECONDS) // config/types.rs
        assertEquals(64L, DEFAULT_ACCOUNT_QUEUE_MAX_REQUESTS) // config/types.rs
        assertEquals(3600L, ACCOUNT_QUEUE_MAX_WAIT_SECONDS) // config/types.rs
        assertEquals(2048L, ACCOUNT_QUEUE_MAX_MAX_REQUESTS) // config/types.rs
        assertEquals(1_000L, FALLBACK_WAKE_MS) // account_admission.rs:351
        assertEquals(5L, RPM_WAKE_LEAD_MS) // account_admission.rs:353
    }

    @Test
    fun waitBudgetClampsAndTreatsZeroAsUnbounded() {
        // config/types.rs QueueSettings::account_wait_budget
        assertEquals(60L, AccountQueueSettings().waitBudgetSeconds())
        assertNull(AccountQueueSettings(accountWaitSeconds = 0).waitBudgetSeconds())
        assertNull(AccountQueueSettings(accountWaitSeconds = -1).waitBudgetSeconds())
        assertEquals(1L, AccountQueueSettings(accountWaitSeconds = 1).waitBudgetSeconds())
        assertEquals(3600L, AccountQueueSettings(accountWaitSeconds = 3600).waitBudgetSeconds())
        assertEquals(3600L, AccountQueueSettings(accountWaitSeconds = 9_999).waitBudgetSeconds())
    }

    @Test
    fun maxQueueClampsAndEffectiveQueueKeepsRpmFloor() {
        // config/types.rs QueueSettings::account_max_queue + account_admission.rs:298-303
        assertEquals(64, AccountQueueSettings().maxQueue())
        assertEquals(0, AccountQueueSettings(accountMaxRequests = 0).maxQueue())
        assertEquals(0, AccountQueueSettings(accountMaxRequests = -5).maxQueue())
        assertEquals(2048, AccountQueueSettings(accountMaxRequests = 9_999).maxQueue())
        assertEquals(2, AccountQueueSettings(accountMaxRequests = 2).maxQueue())

        val disabled = AccountQueueSettings(accountMaxRequests = 0)
        assertEquals(0, disabled.effectiveMaxQueue(roundConcurrencyBusy = true))
        assertEquals(64, disabled.effectiveMaxQueue(roundConcurrencyBusy = false))

        val raised = AccountQueueSettings(accountMaxRequests = 100)
        assertEquals(100, raised.effectiveMaxQueue(roundConcurrencyBusy = true))
        assertEquals(100, raised.effectiveMaxQueue(roundConcurrencyBusy = false))

        val capped = AccountQueueSettings(accountMaxRequests = 9_999)
        assertEquals(2048, capped.effectiveMaxQueue(roundConcurrencyBusy = true))
    }

    // ── 账号字段读取器 ───────────────────────────────────────────────────────

    @Test
    fun rpmWaitSecondsFallsBackToDefaultForMissingOrNegative() {
        // routing::rpm_wait_seconds_of
        assertEquals(DEFAULT_RPM_WAIT_SECONDS, UpstreamAccountAdmission.rpmWaitSecondsOf(accountBase()))
        assertEquals(DEFAULT_RPM_WAIT_SECONDS, UpstreamAccountAdmission.rpmWaitSecondsOf(accountBase().copy(rpmWaitSeconds = -1)))
        assertEquals(0L, UpstreamAccountAdmission.rpmWaitSecondsOf(accountBase().copy(rpmWaitSeconds = 0)))
        assertEquals(5L, UpstreamAccountAdmission.rpmWaitSecondsOf(accountBase().copy(rpmWaitSeconds = 5)))
    }

    @Test
    fun rateLimitProjectionPicksLatestFutureReset() {
        // routing::rate_limit_reset_at：路由冷却 / 提供商熔断 / 模型限流三者取「尚未到期的最晚者」
        val a = accountBase().copy(
            routingCooldownResetAt = 5_000,
            providerCooldownResetAt = 9_000,
            rateLimitsResetAt = mapOf("m" to 7_000, "n" to 3_000),
        )
        assertEquals(9_000L, UpstreamAccountAdmission.rateLimitResetAt(a, 1_000))
        assertEquals(9_000L, UpstreamAccountAdmission.rateLimitResetAt(a, 5_000))
        assertEquals(9_000L, UpstreamAccountAdmission.rateLimitResetAt(a, 8_000))
        assertEquals(0L, UpstreamAccountAdmission.rateLimitResetAt(a, 9_000))

        val b = accountBase().copy(
            routingCooldownResetAt = 3_000,
            rateLimitsResetAt = mapOf("m" to 2_500, "n" to 1_000),
        )
        assertEquals(3_000L, UpstreamAccountAdmission.rateLimitResetAt(b, 2_000))
        assertEquals(3_000L, UpstreamAccountAdmission.rateLimitResetAt(b, 2_600))
        assertEquals(0L, UpstreamAccountAdmission.rateLimitResetAt(b, 3_000))
        assertEquals(0L, UpstreamAccountAdmission.rateLimitResetAt(accountBase(), 100))
    }

    @Test
    fun attemptKeyPrefersCandidateIdAndFallsBack() {
        // target.attempt_key()：routingCandidateId → id → null
        val withCandidate = accountBase().copy(candidateId = "g-1")
        assertEquals("g-1", UpstreamAccountAdmission.attemptKeyOf(withCandidate))
        assertEquals("a1", UpstreamAccountAdmission.attemptKeyOf(accountBase().copy(candidateId = "")))
        assertEquals("a1", UpstreamAccountAdmission.attemptKeyOf(accountBase().copy(candidateId = null)))
        assertNull(UpstreamAccountAdmission.attemptKeyOf(accountBase().copy(candidateId = null, id = "")))
        assertNull(UpstreamAccountAdmission.attemptKeyOf(accountBase().copy(candidateId = "", id = "")))
    }

    @Test
    fun displayNameFallsBackToId() {
        assertEquals("Acc", UpstreamAccountAdmission.displayNameOf(accountBase().copy(name = "Acc")))
        assertEquals("a1", UpstreamAccountAdmission.displayNameOf(accountBase().copy(name = "")))
        assertEquals("a1", UpstreamAccountAdmission.displayNameOf(accountBase().copy(name = null)))
    }

    // ── inspect_busy（忙碌汇总）──────────────────────────────────────────────

    @Test
    fun inspectBusyIgnoresUnroutableAccounts() {
        // 移植 account_admission_tests.rs::inspect_busy_ignores_unroutable_accounts（行 2-21）
        val now = 10_000L
        val busy = accountBase().copy(maxConcurrent = 1)
        val counts = mapOf("c" to 1)
        val tried = listOf("tried-account")
        val open = setOf("open-account")

        val unroutable = listOf(
            busy.copy(id = "disabled", enabled = false),
            busy.copy(id = "uncredentialed", hasCredentials = false),
            busy.copy(id = "relogin", needsRelogin = true),
            busy.copy(id = "cooling", routingCooldownResetAt = now + 1_000),
            busy.copy(id = "tried-account"),
            busy.copy(id = "open-account"),
            busy.copy(id = "plugin-blocked"),
        )
        assertEquals(
            UpstreamAccountAdmission.BusySummary(),
            UpstreamAccountAdmission.inspectBusy(
                unroutable, counts, emptyMap(), tried, now, open,
                routeAllowed = { it.id != "plugin-blocked" },
            ),
        )

        // 空清单 / 只有空 id 账号：没有空闲候选可以推翻结论，allBusy 维持 false（found 初值）
        assertEquals(
            UpstreamAccountAdmission.BusySummary(),
            UpstreamAccountAdmission.inspectBusy(emptyList(), emptyMap(), emptyMap(), emptyList(), now),
        )
        assertEquals(
            UpstreamAccountAdmission.BusySummary(),
            UpstreamAccountAdmission.inspectBusy(
                listOf(busy.copy(id = ""), busy.copy(id = "")),
                counts, emptyMap(), emptyList(), now,
            ),
        )
    }

    @Test
    fun freeSpareAccountMakesRoundNotBusy() {
        val accounts = listOf(accountBase().copy(id = "a", maxConcurrent = 1), accountBase().copy(id = "b", maxConcurrent = 1))
        assertEquals(
            UpstreamAccountAdmission.BusySummary(),
            UpstreamAccountAdmission.inspectBusy(accounts, mapOf("a" to 1, "b" to 0), emptyMap(), emptyList(), 0L),
        )
        // b 已经到上限时全部忙
        val summary = UpstreamAccountAdmission.inspectBusy(accounts, mapOf("a" to 1, "b" to 1), emptyMap(), emptyList(), 0L)
        assertTrue(summary.allBusy)
        assertTrue(summary.anyConcurrencyBusy)
        assertFalse(summary.anyRpmBusy)
        assertEquals(setOf("a", "b"), summary.busyAccountIds)
    }

    @Test
    fun busySummaryAggregatesRpmFacts() {
        val now = 10_000L
        val accounts = listOf(
            accountBase().copy(id = "a", maxConcurrent = 1, maxRpm = 2, rpmWaitSeconds = 30),
            accountBase().copy(id = "b", maxConcurrent = 2, maxRpm = 3, rpmWaitSeconds = 5),
        )
        val summary = UpstreamAccountAdmission.inspectBusy(
            accounts,
            counts = mapOf("a" to 1, "b" to 0),
            rpmSnapshot = mapOf("a" to UpstreamAccountAdmission.RpmUsage(used = 2, releaseAtMs = 5_000), "b" to UpstreamAccountAdmission.RpmUsage(used = 3, releaseAtMs = 3_000)),
            tried = emptyList(),
            nowMs = now,
        )
        assertTrue(summary.allBusy)
        assertTrue(summary.anyConcurrencyBusy) // 来自 a
        assertTrue(summary.anyRpmBusy)
        assertEquals(30L, summary.maxRpmWaitSeconds) // RPM 满的 a(30) 与 b(5) 取最大
        assertEquals(3_000L, summary.earliestRpmReleaseMs) // 取最早释放时刻
        assertEquals(setOf("a", "b"), summary.busyAccountIds)
    }

    @Test
    fun inspectBusyRpmOnlyRoundTakesDefaultWaitAndEarliestRelease() {
        val accounts = listOf(
            accountBase().copy(id = "a", maxRpm = 2),
            accountBase().copy(id = "b", maxRpm = 1, rpmWaitSeconds = -5),
        )
        val summary = UpstreamAccountAdmission.inspectBusy(
            accounts,
            counts = emptyMap(),
            rpmSnapshot = mapOf("a" to UpstreamAccountAdmission.RpmUsage(used = 2, releaseAtMs = 4_000), "b" to UpstreamAccountAdmission.RpmUsage(used = 1, releaseAtMs = 2_000)),
            tried = emptyList(),
            nowMs = 0L,
        )
        assertTrue(summary.allBusy)
        assertFalse(summary.anyConcurrencyBusy)
        assertTrue(summary.anyRpmBusy)
        assertEquals(DEFAULT_RPM_WAIT_SECONDS, summary.maxRpmWaitSeconds) // 两账号都是默认 60
        assertEquals(2_000L, summary.earliestRpmReleaseMs)
        assertEquals(setOf("a", "b"), summary.busyAccountIds)

        // rpmWaitSeconds = 0 显式保留为 0（不等待的账号）
        val zero = UpstreamAccountAdmission.inspectBusy(
            listOf(accountBase().copy(id = "a", maxRpm = 1, rpmWaitSeconds = 0)),
            counts = emptyMap(),
            rpmSnapshot = mapOf("a" to UpstreamAccountAdmission.RpmUsage(used = 1, releaseAtMs = 4_000)),
            tried = emptyList(),
            nowMs = 0L,
        )
        assertTrue(zero.allBusy)
        assertEquals(0L, zero.maxRpmWaitSeconds)
    }

    @Test
    fun inspectBusyTreatsExpiredBlocksAndNonLimitingEntriesAsFree() {
        val now = 10_000L
        val busyRpm = UpstreamAccountAdmission.RpmUsage(used = 2, releaseAtMs = 1_000)
        fun inspect(account: AdmissionAccount, counts: Map<String, Int> = emptyMap(), rpm: Map<String, UpstreamAccountAdmission.RpmUsage> = emptyMap()) =
            UpstreamAccountAdmission.inspectBusy(listOf(account), counts, rpm, emptyList(), now)

        // 冷却已到期 → rate_limit_reset_at 返回 0 → 账号可路由并参与判定；其 RPM 已满（used 2 >= maxRpm 2）故仍算忙
        val expiredCooling = inspect(accountBase().copy(id = "a", maxRpm = 2, routingCooldownResetAt = now - 1), rpm = mapOf("a" to busyRpm))
        assertTrue(expiredCooling.allBusy)
        assertFalse(expiredCooling.anyConcurrencyBusy)
        assertTrue(expiredCooling.anyRpmBusy)
        assertEquals(DEFAULT_RPM_WAIT_SECONDS, expiredCooling.maxRpmWaitSeconds)
        assertEquals(1_000L, expiredCooling.earliestRpmReleaseMs)
        assertEquals(setOf("a"), expiredCooling.busyAccountIds)
        // 冷却未到期 → 跳过 → 无可用候选 → allBusy false
        assertEquals(UpstreamAccountAdmission.BusySummary(), inspect(accountBase().copy(id = "a", maxRpm = 2, routingCooldownResetAt = now + 50), rpm = mapOf("a" to busyRpm)))
        // 熔断打开 → 跳过
        assertEquals(
            UpstreamAccountAdmission.BusySummary(),
            UpstreamAccountAdmission.inspectBusy(
                listOf(accountBase().copy(id = "a", maxRpm = 2)),
                emptyMap(), mapOf("a" to busyRpm), emptyList(), now, openBreakers = setOf("a"),
            ),
        )
        // maxRpm == 0 表示不限 → 不算忙
        assertEquals(UpstreamAccountAdmission.BusySummary(), inspect(accountBase().copy(id = "a", maxRpm = 0), rpm = mapOf("a" to busyRpm)))
        // 没有 RPM 占用快照 / 未到上限 → 不算忙
        assertEquals(UpstreamAccountAdmission.BusySummary(), inspect(accountBase().copy(id = "a", maxRpm = 2)))
        assertEquals(UpstreamAccountAdmission.BusySummary(), inspect(accountBase().copy(id = "a", maxRpm = 2), rpm = mapOf("a" to UpstreamAccountAdmission.RpmUsage(1, 1_000))))
        // 并发上限为 0 表示不限；未到上限不算忙
        assertFalse(inspect(accountBase().copy(id = "a", maxConcurrent = 0), counts = mapOf("a" to 9)).allBusy)
        assertFalse(inspect(accountBase().copy(id = "a", maxConcurrent = 2), counts = mapOf("a" to 1)).allBusy)
        // 并发达到（含超过）上限算忙
        val over = inspect(accountBase().copy(id = "a", maxConcurrent = 2), counts = mapOf("a" to 3))
        assertTrue(over.allBusy)
        assertTrue(over.anyConcurrencyBusy)
    }

    @Test
    fun inspectBusySkipsTriedByAttemptKeyNotById() {
        // tried 对比的是尝试键（候选 ID），账号 id 本身不参与
        val account = accountBase().copy(id = "a", candidateId = "g", maxConcurrent = 1)
        val counts = mapOf("a" to 1)
        val byId = UpstreamAccountAdmission.inspectBusy(listOf(account), counts, emptyMap(), listOf("a"), 0L)
        assertTrue(byId.allBusy)
        assertEquals(setOf("a"), byId.busyAccountIds)
        val byKey = UpstreamAccountAdmission.inspectBusy(listOf(account), counts, emptyMap(), listOf("g"), 0L)
        assertFalse(byKey.allBusy)
        assertEquals(emptySet<String>(), byKey.busyAccountIds)
    }

    // ── 共享候选 FIFO（禁止插队）────────────────────────────────────────────

    @Test
    fun hasEarlierWaiterTargetsAccountOrIsUnbound() {
        // 移植 account_admission_tests.rs::has_earlier_waiter_targets_account_or_is_unbound（行 23-38）
        val waiters = listOf(
            UpstreamAccountAdmission.QueueWaiter(seq = 1, candidates = setOf("a")),
            UpstreamAccountAdmission.QueueWaiter(seq = 2, candidates = emptySet()),
            UpstreamAccountAdmission.QueueWaiter(seq = 3, candidates = setOf("b")),
        )
        assertFalse(UpstreamAccountAdmission.hasEarlierWaiterFor(waiters, "a", 1))
        assertTrue(UpstreamAccountAdmission.hasEarlierWaiterFor(waiters, "a", 2))
        assertTrue(UpstreamAccountAdmission.hasEarlierWaiterFor(waiters, "b", 3))
        assertTrue(UpstreamAccountAdmission.hasEarlierWaiterFor(waiters, "b", 4))
        assertTrue(UpstreamAccountAdmission.hasEarlierWaiterFor(waiters, "c", 4)) // 未绑定等待者也算
        assertFalse(UpstreamAccountAdmission.hasEarlierWaiterFor(waiters, "c", 2))
        assertTrue(UpstreamAccountAdmission.hasEarlierWaiterFor(waiters, "b", null)) // 无票据：所有等待者都更早
        assertFalse(UpstreamAccountAdmission.hasEarlierWaiterFor(waiters, "", 5))
        assertFalse(UpstreamAccountAdmission.hasEarlierWaiterFor(emptyList(), "a", null))
    }

    // ── 轮次状态转移 ─────────────────────────────────────────────────────────

    @Test
    fun startRoundSeedsExcludedFromTried() {
        val state = UpstreamAccountAdmission.startRound(listOf("x", "y"))
        assertEquals(listOf("x", "y"), state.tried)
        assertEquals(listOf("x", "y"), state.excluded)
        assertFalse(state.waitedConcurrency)
        assertFalse(state.waitedRpm)
        assertFalse(state.roundConcurrencyBusy)
        assertFalse(state.roundRpmBusy)
        assertNull(state.roundRpmWaitBudgetSeconds)
        assertNull(state.nextRpmWakeMs)
        assertEquals(emptySet<String>(), state.roundBusyAccounts)
        assertNull(state.snapshot)
        assertEquals(0, state.excludedBeyondTried)
        // 上游 startRound 对 tried 做副本，改原清单不影响 state
        val tried = mutableListOf("x")
        val st = UpstreamAccountAdmission.startRound(tried)
        tried.add("z")
        assertEquals(listOf("x"), st.excluded)
    }

    @Test
    fun excludedBeyondTriedClampsAtZero() {
        assertEquals(0, UpstreamAccountAdmission.RoundState(tried = listOf("a", "b"), excluded = emptyList()).excludedBeyondTried)
        assertEquals(0, UpstreamAccountAdmission.RoundState(tried = listOf("a"), excluded = listOf("a")).excludedBeyondTried)
        assertEquals(2, UpstreamAccountAdmission.RoundState(tried = listOf("a"), excluded = listOf("a", "b", "c")).excludedBeyondTried)
        assertEquals(0, UpstreamAccountAdmission.RoundState().excludedBeyondTried)
    }

    @Test
    fun syntheticTargetGuardOnlySkipsWhenExtraExclusionExists() {
        // account_admission.rs:86-88：target.account_id.is_none() && excluded.len() > tried.len()
        val fresh = UpstreamAccountAdmission.startRound(listOf("x"))
        assertFalse(UpstreamAccountAdmission.shouldSkipSyntheticTarget(fresh, null))
        assertFalse(UpstreamAccountAdmission.shouldSkipSyntheticTarget(fresh, "acc"))
        val afterExclude = fresh.copy(excluded = fresh.excluded + "y")
        assertTrue(UpstreamAccountAdmission.shouldSkipSyntheticTarget(afterExclude, null))
        assertFalse(UpstreamAccountAdmission.shouldSkipSyntheticTarget(afterExclude, "acc"))
        assertFalse(UpstreamAccountAdmission.shouldSkipSyntheticTarget(UpstreamAccountAdmission.RoundState(), null))
    }

    @Test
    fun nonPinnedConcurrencyBusyExcludesAttemptAndRetries() {
        // account_admission.rs:108-121 / 179-193（被更早等待者挡住与 try_rebind 失败同一动作）
        val state = UpstreamAccountAdmission.startRound(listOf("k0"))
        val step = UpstreamAccountAdmission.onConcurrencyBusy(state, attemptKey = "g-1", accountId = "acc-1", pinned = false)
        assertTrue(step.retryImmediately)
        val next = step.state
        assertEquals(listOf("k0"), next.tried)
        assertEquals(listOf("k0", "g-1"), next.excluded)
        assertEquals(1, next.excludedBeyondTried)
        assertTrue(next.roundConcurrencyBusy)
        assertTrue(next.waitedConcurrency)
        assertFalse(next.roundRpmBusy)
        assertFalse(next.waitedRpm)
        assertEquals(setOf("acc-1"), next.roundBusyAccounts)
        // 原 state 不可变
        assertEquals(listOf("k0"), state.excluded)
        assertFalse(state.roundConcurrencyBusy)
    }

    @Test
    fun pinnedConcurrencyBusyDoesNotExcludeAndWaits() {
        // pinned 目标只认该账号：不排除、不回选，直接进入统一等待
        val state = UpstreamAccountAdmission.startRound(listOf("k0"))
        val step = UpstreamAccountAdmission.onConcurrencyBusy(state, attemptKey = "g-1", accountId = "acc-1", pinned = true)
        assertFalse(step.retryImmediately)
        assertEquals(listOf("k0"), step.state.excluded)
        assertEquals(listOf("k0"), step.state.tried)
        assertTrue(step.state.roundConcurrencyBusy)
        assertTrue(step.state.waitedConcurrency)
        assertEquals(setOf("acc-1"), step.state.roundBusyAccounts)
    }

    @Test
    fun concurrencyBusyWithoutAccountIdDoesNotAddBusyAccount() {
        val state = UpstreamAccountAdmission.startRound(emptyList())
        val step = UpstreamAccountAdmission.onConcurrencyBusy(state, attemptKey = null, accountId = null, pinned = false)
        assertTrue(step.retryImmediately) // 0 + 0 < 100
        assertEquals(emptyList<String>(), step.state.excluded)
        assertEquals(emptySet<String>(), step.state.roundBusyAccounts)
        assertTrue(step.state.roundConcurrencyBusy)
        val stepEmptyId = UpstreamAccountAdmission.onConcurrencyBusy(state, "g", "", pinned = false)
        assertEquals(emptySet<String>(), stepEmptyId.state.roundBusyAccounts)
        assertEquals(listOf("g"), stepEmptyId.state.excluded)
    }

    @Test
    fun excludedAttemptBudgetIsCapped() {
        // 移植 account_admission_tests.rs::excluded_attempt_budget_is_capped（行 40-52）
        val extras98 = (0 until 98).map { "e$it" }
        val at98 = UpstreamAccountAdmission.RoundState(tried = listOf("k"), excluded = listOf("k") + extras98)
        val stepAt99 = UpstreamAccountAdmission.onConcurrencyBusy(at98, "new", "a", pinned = false)
        assertTrue(stepAt99.retryImmediately) // 99 < 100
        assertEquals(99, stepAt99.state.excludedBeyondTried)

        val extras99 = extras98 + "extra"
        val at99 = UpstreamAccountAdmission.RoundState(tried = listOf("k"), excluded = listOf("k") + extras99)
        val stepAt100 = UpstreamAccountAdmission.onConcurrencyBusy(at99, "new", "a", pinned = false)
        assertFalse(stepAt100.retryImmediately) // 100 < 100 不成立
        assertEquals(100, stepAt100.state.excludedBeyondTried)
        assertEquals(101, stepAt100.state.excluded.size)
        assertEquals(listOf("k"), stepAt100.state.tried)
    }

    @Test
    fun rpmLimitedAccumulatesBudgetAndEarliestWake() {
        // account_admission.rs:154-178
        val s0 = UpstreamAccountAdmission.startRound(emptyList())
        val step1 = UpstreamAccountAdmission.onRpmLimited(s0, "g-1", "acc-1", pinned = false, releaseAtMs = 9_000, waitSeconds = 30)
        assertTrue(step1.retryImmediately)
        assertEquals(30L, step1.state.roundRpmWaitBudgetSeconds)
        assertEquals(9_000L, step1.state.nextRpmWakeMs)
        assertTrue(step1.state.roundRpmBusy)
        assertTrue(step1.state.waitedRpm)
        assertFalse(step1.state.roundConcurrencyBusy)
        assertFalse(step1.state.waitedConcurrency)
        assertEquals(listOf("g-1"), step1.state.excluded)
        assertEquals(setOf("acc-1"), step1.state.roundBusyAccounts)

        // 第二个账号预算更低 → 预算取 max，唤醒取 min
        val step2 = UpstreamAccountAdmission.onRpmLimited(step1.state, "g-2", "acc-2", pinned = false, releaseAtMs = 7_000, waitSeconds = 10)
        assertTrue(step2.retryImmediately)
        assertEquals(30L, step2.state.roundRpmWaitBudgetSeconds)
        assertEquals(7_000L, step2.state.nextRpmWakeMs)
        assertEquals(listOf("g-1", "g-2"), step2.state.excluded)
        assertEquals(setOf("acc-1", "acc-2"), step2.state.roundBusyAccounts)

        // 第三个账号预算更高、释放更晚 → 预算 45，唤醒仍为 7_000
        val step3 = UpstreamAccountAdmission.onRpmLimited(step2.state, "g-3", "acc-3", pinned = false, releaseAtMs = 12_000, waitSeconds = 45)
        assertTrue(step3.retryImmediately)
        assertEquals(45L, step3.state.roundRpmWaitBudgetSeconds)
        assertEquals(7_000L, step3.state.nextRpmWakeMs)
        assertEquals(listOf("g-1", "g-2", "g-3"), step3.state.excluded)

        // pinned：不排除、不回选，但事实照记
        val pinnedStep = UpstreamAccountAdmission.onRpmLimited(step2.state, "g-3", "acc-3", pinned = true, releaseAtMs = 12_000, waitSeconds = 45)
        assertFalse(pinnedStep.retryImmediately)
        assertEquals(listOf("g-1", "g-2"), pinnedStep.state.excluded)
        assertEquals(45L, pinnedStep.state.roundRpmWaitBudgetSeconds)
        assertEquals(7_000L, pinnedStep.state.nextRpmWakeMs)
        assertEquals(setOf("acc-1", "acc-2", "acc-3"), pinnedStep.state.roundBusyAccounts)
        assertTrue(pinnedStep.state.roundRpmBusy && pinnedStep.state.waitedRpm)
    }

    @Test
    fun rpmLimitedBudgetStartsAtZeroAndDoesNotAddNullAccount() {
        val s0 = UpstreamAccountAdmission.startRound(emptyList())
        val step = UpstreamAccountAdmission.onRpmLimited(s0, null, null, pinned = false, releaseAtMs = 4_000, waitSeconds = 0)
        assertTrue(step.state.roundRpmBusy)
        assertTrue(step.state.waitedRpm)
        assertEquals(0L, step.state.roundRpmWaitBudgetSeconds)
        assertEquals(4_000L, step.state.nextRpmWakeMs)
        assertEquals(emptySet<String>(), step.state.roundBusyAccounts)
        assertEquals(emptyList<String>(), step.state.excluded)
        assertTrue(step.retryImmediately)
    }

    @Test
    fun busySummaryMergesFactsIntoRound() {
        // account_admission.rs:195-214，叠加 :314-321 的 reset 语义
        val snapA = snapshot("A")
        val s0 = UpstreamAccountAdmission.startRound(listOf("k"))
        val s1 = UpstreamAccountAdmission.onBusySummary(
            s0,
            UpstreamAccountAdmission.BusySummary(
                allBusy = true,
                anyConcurrencyBusy = true,
                anyRpmBusy = true,
                maxRpmWaitSeconds = 20,
                earliestRpmReleaseMs = 8_000,
                busyAccountIds = setOf("a", "b"),
            ),
            snapA,
        )
        assertEquals(snapA, s1.snapshot)
        assertTrue(s1.waitedConcurrency && s1.waitedRpm)
        assertTrue(s1.roundConcurrencyBusy && s1.roundRpmBusy)
        assertEquals(20L, s1.roundRpmWaitBudgetSeconds)
        assertEquals(8_000L, s1.nextRpmWakeMs)
        assertEquals(setOf("a", "b"), s1.roundBusyAccounts)
        assertEquals(listOf("k"), s1.excluded)

        // 第二轮汇总：只有 RPM 忙、预算更大、释放更早 → 预算取 max，唤醒取 min；并发事实保留至重置
        val s2 = UpstreamAccountAdmission.onBusySummary(
            s1,
            UpstreamAccountAdmission.BusySummary(
                allBusy = true,
                anyConcurrencyBusy = false,
                anyRpmBusy = true,
                maxRpmWaitSeconds = 45,
                earliestRpmReleaseMs = 6_000,
                busyAccountIds = setOf("c"),
            ),
            snapshot("B"),
        )
        assertEquals(snapshot("B"), s2.snapshot)
        assertTrue(s2.roundConcurrencyBusy)
        assertEquals(45L, s2.roundRpmWaitBudgetSeconds)
        assertEquals(6_000L, s2.nextRpmWakeMs)
        assertEquals(setOf("a", "b", "c"), s2.roundBusyAccounts)

        // 汇总无 RPM 事实 → 预算 / 唤醒不更新，即使 summary 带着字段值
        val s3 = UpstreamAccountAdmission.onBusySummary(
            s2,
            UpstreamAccountAdmission.BusySummary(
                allBusy = true,
                anyConcurrencyBusy = false,
                anyRpmBusy = false,
                maxRpmWaitSeconds = 99,
                earliestRpmReleaseMs = 1_000,
                busyAccountIds = setOf("d"),
            ),
            snapshot("C"),
        )
        assertEquals(snapshot("C"), s3.snapshot)
        assertEquals(45L, s3.roundRpmWaitBudgetSeconds)
        assertEquals(6_000L, s3.nextRpmWakeMs)
        assertEquals(setOf("a", "b", "c", "d"), s3.roundBusyAccounts)
        assertTrue(s3.waitedConcurrency && s3.waitedRpm)

        // RPM 忙但释放时刻缺失（earliest_rpm_release = None）→ 唤醒保持不变，预算取 max
        val s4 = UpstreamAccountAdmission.onBusySummary(
            s3,
            UpstreamAccountAdmission.BusySummary(
                allBusy = true,
                anyConcurrencyBusy = false,
                anyRpmBusy = true,
                maxRpmWaitSeconds = 5,
                earliestRpmReleaseMs = null,
                busyAccountIds = emptySet(),
            ),
            snapshot("D"),
        )
        assertEquals(45L, s4.roundRpmWaitBudgetSeconds)
        assertEquals(6_000L, s4.nextRpmWakeMs)
        assertEquals(snapshot("D"), s4.snapshot)
    }

    @Test
    fun resetRoundForReprobeRestoresExclusionAndClearsRoundFacts() {
        // account_admission.rs:314-321 / 416-422：粘性 waited 标志与最近快照保留
        val snap = snapshot("last")
        val state = UpstreamAccountAdmission.startRound(listOf("k")).copy(
            excluded = listOf("k", "a", "b"),
            waitedConcurrency = true,
            waitedRpm = false,
            roundConcurrencyBusy = true,
            roundRpmBusy = true,
            roundRpmWaitBudgetSeconds = 9,
            nextRpmWakeMs = 1_000,
            roundBusyAccounts = setOf("a"),
            snapshot = snap,
        )
        val reset = UpstreamAccountAdmission.resetRoundForReprobe(state)
        assertEquals(listOf("k"), reset.excluded)
        assertEquals(listOf("k"), reset.tried)
        assertEquals(0, reset.excludedBeyondTried)
        assertFalse(reset.roundConcurrencyBusy)
        assertFalse(reset.roundRpmBusy)
        assertNull(reset.roundRpmWaitBudgetSeconds)
        assertNull(reset.nextRpmWakeMs)
        assertEquals(emptySet<String>(), reset.roundBusyAccounts)
        assertTrue(reset.waitedConcurrency)
        assertFalse(reset.waitedRpm)
        assertEquals(snap, reset.snapshot)
        // 原状态不受影响
        assertEquals(3, state.excluded.size)
        assertTrue(state.roundConcurrencyBusy)
    }

    @Test
    fun selectErrorPassesThroughWithoutExtraExclusion() {
        // account_admission.rs:215-228
        val s = UpstreamAccountAdmission.startRound(listOf("k"))
        val pass = UpstreamAccountAdmission.onSelectError(s, snapshot("err"))
        assertFalse(pass.retryImmediately)
        assertEquals(snapshot("err"), pass.state.snapshot)
        assertFalse(pass.state.roundConcurrencyBusy || pass.state.roundRpmBusy)
        val passNoSnap = UpstreamAccountAdmission.onSelectError(s, null)
        assertFalse(passNoSnap.retryImmediately)
        assertNull(passNoSnap.state.snapshot)
    }

    @Test
    fun selectErrorRetriesWhenExcludedGrewAndKeepsPriorSnapshotIfErrorHasNone() {
        val prior = snapshot("prior")
        val s = UpstreamAccountAdmission.startRound(listOf("k")).copy(excluded = listOf("k", "z"), snapshot = prior)
        val retry = UpstreamAccountAdmission.onSelectError(s, snapshot("err2"))
        assertTrue(retry.retryImmediately) // excluded.len() > tried.len()
        assertEquals(snapshot("err2"), retry.state.snapshot)
        assertEquals(listOf("k", "z"), retry.state.excluded)
        assertEquals(listOf("k"), retry.state.tried)
        val retryNoSnap = UpstreamAccountAdmission.onSelectError(s, null)
        assertTrue(retryNoSnap.retryImmediately)
        assertEquals(prior, retryNoSnap.state.snapshot)
    }

    @Test
    fun withSnapshotKeepsPriorWhenNull() {
        val prior = snapshot("prior")
        val s = UpstreamAccountAdmission.startRound(emptyList()).copy(snapshot = prior)
        assertSame(s, UpstreamAccountAdmission.withSnapshot(s, null))
        val replaced = UpstreamAccountAdmission.withSnapshot(s, snapshot("new"))
        assertEquals(snapshot("new"), replaced.snapshot)
    }

    // ── 等待预算 / 截止 / 唤醒 ────────────────────────────────────────────────

    @Test
    fun concurrencyBusyBudgetIsMaxOfConcurrencyLimitAndRpmBudget() {
        // account_admission.rs:235-241
        val queue = AccountQueueSettings()
        val conc = UpstreamAccountAdmission.startRound(emptyList()).copy(
            roundConcurrencyBusy = true,
            roundRpmBusy = true,
            roundRpmWaitBudgetSeconds = 90,
        )
        assertEquals(UpstreamAccountAdmission.WaitBudget(deadlineMs = 91_000, effectiveWaitSeconds = 90), UpstreamAccountAdmission.deriveWaitBudget(conc, 1_000, queue))

        val concNoRpm = conc.copy(roundRpmWaitBudgetSeconds = null)
        assertEquals(UpstreamAccountAdmission.WaitBudget(61_000, 60), UpstreamAccountAdmission.deriveWaitBudget(concNoRpm, 1_000, queue))
        assertEquals(UpstreamAccountAdmission.WaitBudget(61_000, 60), UpstreamAccountAdmission.deriveWaitBudget(conc.copy(roundRpmWaitBudgetSeconds = 0), 1_000, queue))
        assertEquals(UpstreamAccountAdmission.WaitBudget(61_000, 60), UpstreamAccountAdmission.deriveWaitBudget(conc.copy(roundRpmWaitBudgetSeconds = 30), 1_000, queue))

        val concRpm20 = conc.copy(roundRpmWaitBudgetSeconds = 20)
        assertEquals(UpstreamAccountAdmission.WaitBudget(121_000, 120), UpstreamAccountAdmission.deriveWaitBudget(concRpm20, 1_000, AccountQueueSettings(accountWaitSeconds = 120)))
        // 并发等待上限为 0（None）→ 不超时，即使有 RPM 预算
        assertEquals(UpstreamAccountAdmission.WaitBudget(deadlineMs = null, effectiveWaitSeconds = 0), UpstreamAccountAdmission.deriveWaitBudget(conc, 1_000, AccountQueueSettings(accountWaitSeconds = 0)))
    }

    @Test
    fun rpmOnlyBudgetIgnoresConcurrencyWaitSetting() {
        // account_admission.rs:241-244：secs = round_rpm_wait_budget.unwrap_or(60)，不看 account_wait_seconds
        val rpmOnly = UpstreamAccountAdmission.startRound(emptyList()).copy(roundRpmBusy = true, roundRpmWaitBudgetSeconds = 90)
        assertEquals(UpstreamAccountAdmission.WaitBudget(91_000, 90), UpstreamAccountAdmission.deriveWaitBudget(rpmOnly, 1_000, AccountQueueSettings(accountWaitSeconds = 10)))
        // 没预算用默认 60，纯 RPM 等待不受并发排队开关影响
        val rpmNoBudget = UpstreamAccountAdmission.startRound(emptyList()).copy(roundRpmBusy = true)
        assertEquals(UpstreamAccountAdmission.WaitBudget(61_000, 60), UpstreamAccountAdmission.deriveWaitBudget(rpmNoBudget, 1_000, AccountQueueSettings(accountWaitSeconds = 0)))
        assertEquals(DEFAULT_RPM_WAIT_SECONDS, UpstreamAccountAdmission.deriveWaitBudget(rpmNoBudget, 1_000, AccountQueueSettings(accountWaitSeconds = 3600)).effectiveWaitSeconds)

        // 预算 0（账号配置 rpmWaitSeconds = 0）→ 立即超时，配合 effectiveWaitSeconds == 0 的「未开启等待」文案
        val zeroBudget = UpstreamAccountAdmission.onRpmLimited(UpstreamAccountAdmission.startRound(emptyList()), "g", "a", pinned = false, releaseAtMs = 9_000, waitSeconds = 0)
        assertEquals(UpstreamAccountAdmission.WaitBudget(deadlineMs = 5_000, effectiveWaitSeconds = 0), UpstreamAccountAdmission.deriveWaitBudget(zeroBudget.state, 5_000, AccountQueueSettings()))
    }

    @Test
    fun neitherBusyUsesAccountWaitBudgetOrUnbounded() {
        // account_admission.rs:244-249（选路错误后无备选、或全部业务错误）
        val idle = UpstreamAccountAdmission.startRound(listOf("k"))
        assertEquals(UpstreamAccountAdmission.WaitBudget(61_000, 60), UpstreamAccountAdmission.deriveWaitBudget(idle, 1_000, AccountQueueSettings()))
        assertEquals(UpstreamAccountAdmission.WaitBudget(deadlineMs = null, effectiveWaitSeconds = 0), UpstreamAccountAdmission.deriveWaitBudget(idle, 1_000, AccountQueueSettings(accountWaitSeconds = 0)))
        assertEquals(UpstreamAccountAdmission.WaitBudget(16_000, 15), UpstreamAccountAdmission.deriveWaitBudget(idle, 1_000, AccountQueueSettings(accountWaitSeconds = 15)))
    }

    @Test
    fun deadlineReachedAtOrAfter() {
        assertFalse(UpstreamAccountAdmission.isDeadlineReached(null, 1_000))
        assertFalse(UpstreamAccountAdmission.isDeadlineReached(1_000, 999))
        assertTrue(UpstreamAccountAdmission.isDeadlineReached(1_000, 1_000))
        assertTrue(UpstreamAccountAdmission.isDeadlineReached(1_000, 1_001))
    }

    @Test
    fun rpmWakeTargetPrefersKnownRelease() {
        // 移植 account_admission_tests.rs::rpm_wake_target_prefers_known_release（行 54-76）
        // 上游 `sleep_target(now, deadline, next_rpm_wake)` 用 std::time::Instant 比较；这里换成 epoch ms，
        // 断言同一关系：已知释放时刻 + 5ms 优先，兜底为 now + 1s，deadline 参与取 min。
        val now = 10_000L
        fun target(deadline: Long?, nextWake: Long?) =
            UpstreamAccountAdmission.sleepTargetMs(UpstreamAccountAdmission.RoundState(nextRpmWakeMs = nextWake), now, deadline)

        assertEquals(11_000L, target(deadline = null, nextWake = null))
        assertEquals(10_500L, target(deadline = 10_500, nextWake = null))
        assertEquals(11_000L, target(deadline = 12_000, nextWake = null))
        assertEquals(10_000L, target(deadline = 10_000, nextWake = null)) // 截止已到：立刻醒（不早于 now）

        assertEquals(7_005L, target(deadline = null, nextWake = 7_000)) // 已知释放较早 → 精确唤醒
        // 释放晚于兜底：仍走 1s 兜底（20_005 vs 11_000 取 min）
        assertEquals(11_000L, target(deadline = null, nextWake = 20_000))
        assertEquals(10_005L, target(deadline = null, nextWake = 10_000))
        assertEquals(9_005L, target(deadline = null, nextWake = 9_000)) // 释放时刻已过：立即醒（min 不截断到 now）
        assertEquals(11_000L, target(deadline = 10_000_000, nextWake = 20_000))

        // 与 deadline 取 min：deadline 更早则受 deadline 约束
        assertEquals(9_003L, target(deadline = 9_003, nextWake = 9_000))
        assertEquals(9_005L, target(deadline = 11_500, nextWake = 9_000))
        assertEquals(10_500L, target(deadline = 10_500, nextWake = 20_000))
        // 恰好等于兜底时刻 → 仍是该值
        assertEquals(11_000L, target(deadline = 11_000, nextWake = null))
        assertEquals(11_000L, target(deadline = 11_000, nextWake = 20_000))
    }

    @Test
    fun planWaitMergesBudgetWakeAndDirectionalReason() {
        val now = 10_000L
        val started = 9_000L
        val queue = AccountQueueSettings()
        val both = UpstreamAccountAdmission.startRound(listOf("k")).copy(
            waitedConcurrency = true,
            waitedRpm = true,
            roundConcurrencyBusy = true,
            roundRpmBusy = true,
            roundRpmWaitBudgetSeconds = 30,
            nextRpmWakeMs = 12_000,
        )
        val planBoth = UpstreamAccountAdmission.planWait(both, started, now, queue)
        // 并发忙 + RPM 预算 30：secs = max(并发等待上限 60, RPM 预算 30) = 60 → deadline = 9_000 + 60_000 = 69_000
        assertEquals(UpstreamAccountAdmission.WaitPlan(deadlineMs = 69_000, effectiveWaitSeconds = 60, sleepTargetMs = 11_000, reason = "本地并发与请求速率（RPM）排队"), planBoth)

        val rpmOnly = UpstreamAccountAdmission.startRound(emptyList()).copy(
            waitedRpm = true,
            roundRpmBusy = true,
        )
        // 预算缺省 60；queue 的 accountWaitSeconds=0 不影响 RPM 等待上限
        val planRpm = UpstreamAccountAdmission.planWait(rpmOnly, started, now, AccountQueueSettings(accountWaitSeconds = 0))
        assertEquals(UpstreamAccountAdmission.WaitPlan(deadlineMs = 69_000, effectiveWaitSeconds = 60, sleepTargetMs = 11_000, reason = "本地请求速率（RPM）排队"), planRpm)

        val concOnly = UpstreamAccountAdmission.startRound(emptyList()).copy(
            waitedConcurrency = true,
            roundConcurrencyBusy = true,
        )
        val planConc = UpstreamAccountAdmission.planWait(concOnly, started, now, queue)
        assertEquals(UpstreamAccountAdmission.WaitPlan(deadlineMs = 69_000, effectiveWaitSeconds = 60, sleepTargetMs = 11_000, reason = "本地并发排队"), planConc)

        // 关闭排队（accountWaitSeconds = 0）+ 并发忙：无截止、立刻按「未开启等待」超时
        val planDisabled = UpstreamAccountAdmission.planWait(concOnly, started, now, AccountQueueSettings(accountWaitSeconds = 0))
        assertEquals(UpstreamAccountAdmission.WaitPlan(deadlineMs = null, effectiveWaitSeconds = 0, sleepTargetMs = 11_000, reason = "本地并发排队"), planDisabled)
    }

    @Test
    fun retryAfterRoundsUpAndFloorsAtOne() {
        // account_admission.rs:356-362：rem.as_secs() + (subsec>0) 后 max(1)
        val now = 10_000L
        assertEquals(1L, UpstreamAccountAdmission.retryAfterSecondsForWake(null, now))
        assertEquals(1L, UpstreamAccountAdmission.retryAfterSecondsForWake(now, now))
        assertEquals(1L, UpstreamAccountAdmission.retryAfterSecondsForWake(now + 1, now))
        assertEquals(1L, UpstreamAccountAdmission.retryAfterSecondsForWake(now + 999, now))
        assertEquals(1L, UpstreamAccountAdmission.retryAfterSecondsForWake(now + 1_000, now))
        assertEquals(2L, UpstreamAccountAdmission.retryAfterSecondsForWake(now + 1_001, now))
        assertEquals(2L, UpstreamAccountAdmission.retryAfterSecondsForWake(now + 1_500, now))
        assertEquals(2L, UpstreamAccountAdmission.retryAfterSecondsForWake(now + 2_000, now))
        assertEquals(3L, UpstreamAccountAdmission.retryAfterSecondsForWake(now + 2_001, now))
        assertEquals(1L, UpstreamAccountAdmission.retryAfterSecondsForWake(now - 5_000, now)) // saturating → 0 → 1
    }

    @Test
    fun queueWaitReasonKeepsDirection() {
        // 移植 account_admission_tests.rs::queue_wait_reason_keeps_direction（行 78-98）
        assertEquals("本地并发与请求速率（RPM）排队", UpstreamAccountAdmission.queueWaitReason(waitedConcurrency = true, waitedRpm = true))
        assertEquals("本地请求速率（RPM）排队", UpstreamAccountAdmission.queueWaitReason(waitedConcurrency = false, waitedRpm = true))
        assertEquals("本地并发排队", UpstreamAccountAdmission.queueWaitReason(waitedConcurrency = true, waitedRpm = false))
        assertEquals("本地并发排队", UpstreamAccountAdmission.queueWaitReason(waitedConcurrency = false, waitedRpm = false))
    }

    @Test
    fun formatProviderLabelsMapsThenJoins() {
        // format_provider_labels：label_of 映射后 ", " 连接
        assertEquals("", UpstreamAccountAdmission.formatProviderLabels(emptyList()))
        assertEquals("anthropic, openai, google", UpstreamAccountAdmission.formatProviderLabels(listOf("anthropic", "openai", "google")))
        assertEquals("single", UpstreamAccountAdmission.formatProviderLabels(listOf("single")))
        assertEquals(
            "Anthropic, openai",
            UpstreamAccountAdmission.formatProviderLabels(listOf("anthropic", "openai")) { if (it == "anthropic") "Anthropic" else it },
        )
    }

    // ── 错误构造器（逐字对齐上游文案 / 日志）────────────────────────────────

    @Test
    fun busyErrorShape() {
        val e = UpstreamAccountAdmission.busyError()
        assertEquals(503, e.status)
        assertEquals("当前路由内的账号均忙，排队等待超时，请稍后重试", e.message)
        assertEquals("account_busy", e.code)
        assertEquals("account_busy", e.reason)
        assertEquals(1L, e.retryAfterSeconds)
        assertNull(e.snapshot)
        assertNull(e.logLine)
        assertTrue(e.retryable)
    }

    @Test
    fun busyTimeoutErrorShapeAndLog() {
        val e = UpstreamAccountAdmission.busyTimeoutError(
            providerLabels = listOf("Anthropic", "A"),
            triedCount = 2,
            waitedMs = 60_000,
            waitSeconds = 60,
        )
        assertEquals(503, e.status)
        assertEquals("当前路由内的账号均忙，排队等待超时，请稍后重试", e.message)
        assertEquals("account_busy", e.code)
        assertEquals("account_busy", e.reason)
        assertEquals(1L, e.retryAfterSeconds)
        assertNull(e.snapshot)
        assertEquals(
            "[Upstream] ⚠️ 路由内可用账号均忙，排队超时 (503 account_busy): 提供商=[Anthropic, A] 已尝试排除=2 等待=60000ms 上限=60s",
            e.logLine,
        )
        assertTrue(e.retryable)
    }

    @Test
    fun rpmTimeoutWithoutWaitUsesDirectRejectWording() {
        val e = UpstreamAccountAdmission.rpmTimeoutError(
            providerLabels = listOf("P"),
            triedCount = 0,
            waitedMs = 0,
            waitSeconds = 0,
            retryAfterSeconds = 1,
        )
        assertEquals(429, e.status)
        assertEquals("当前路由内的账号已达本地请求速率上限（RPM），请稍后重试", e.message)
        assertEquals("account_rate_limited", e.code)
        assertEquals("account_rate_limited", e.reason)
        assertEquals(1L, e.retryAfterSeconds)
        assertEquals(
            "[Upstream] ⚠️ 路由内可用账号均已达本地请求速率上限（RPM），未开启等待直接拒绝 (429 account_rate_limited): 提供商=[P] 已尝试排除=0 等待=0ms 上限=0s",
            e.logLine,
        )
        assertTrue(e.retryable)
    }

    @Test
    fun rpmTimeoutWithWaitUsesQueuedTimeoutWordingAndFloorsRetryAfter() {
        val e = UpstreamAccountAdmission.rpmTimeoutError(
            providerLabels = emptyList(),
            triedCount = 1,
            waitedMs = 500,
            waitSeconds = 30,
            retryAfterSeconds = 0,
        )
        assertEquals(429, e.status)
        assertEquals("当前路由内的账号已达本地请求速率上限（RPM），排队等待超时，请稍后重试", e.message)
        assertEquals(1L, e.retryAfterSeconds) // 至少 1
        assertEquals(
            "[Upstream] ⚠️ 路由内可用账号均已达本地请求速率上限（RPM），排队等待超时 (429 account_rate_limited): 提供商=[] 已尝试排除=1 等待=500ms 上限=30s",
            e.logLine,
        )
        val seven = UpstreamAccountAdmission.rpmTimeoutError(listOf("P"), 3, 1_234, 60, 7)
        assertEquals(7L, seven.retryAfterSeconds)
        assertEquals("account_rate_limited", seven.code)
    }

    @Test
    fun queueRejectedDisabledAndFullShapes() {
        // 关闭并发排队（max_queue == 0）
        val disabled = UpstreamAccountAdmission.queueRejectedError(
            providerLabels = listOf("Anthropic"),
            triedCount = 3,
            queuedCount = 0,
            maxQueue = 0,
        )
        assertEquals(503, disabled.status)
        assertEquals("当前路由内的账号并发已满且已关闭并发排队，请稍后重试", disabled.message)
        assertEquals("account_busy", disabled.code)
        assertEquals("account_busy", disabled.reason)
        assertEquals(1L, disabled.retryAfterSeconds)
        assertEquals(
            "[Upstream] ⚠️ 路由内可用账号均忙且已关闭并发排队 (503 account_busy): 提供商=[Anthropic] 已尝试排除=3",
            disabled.logLine,
        )
        assertNull(disabled.snapshot)
        assertTrue(disabled.retryable)

        // 排队人数已满（max_queue > 0）
        val full = UpstreamAccountAdmission.queueRejectedError(
            providerLabels = listOf("Anthropic", "OpenAI"),
            triedCount = 2,
            queuedCount = 65,
            maxQueue = 64,
        )
        assertEquals(503, full.status)
        assertEquals("当前账号并发排队人数已达上限（64），请稍后重试", full.message) // 用上限而不是当前人数
        assertEquals("account_queue_full", full.code)
        assertEquals("account_queue_full", full.reason)
        assertEquals(2L, full.retryAfterSeconds)
        assertEquals(
            "[Upstream] ⚠️ 账号并发排队人数已达上限 (503 account_queue_full): 提供商=[Anthropic, OpenAI] 当前排队=65/64 已尝试排除=2",
            full.logLine,
        )
        assertTrue(full.retryable)
    }

    @Test
    fun shuttingDownErrorCarriesSnapshotVerbatim() {
        val base = snapshot("base")
        val e = UpstreamAccountAdmission.shuttingDownError(base)
        assertEquals(503, e.status)
        assertEquals("网关正在重启或停机，排队请求已中止", e.message)
        assertEquals("gateway_shutting_down", e.code)
        assertEquals("gateway_shutting_down", e.reason)
        assertEquals(3L, e.retryAfterSeconds)
        assertSame(base, e.snapshot) // 原样携带，不做排队注解
        assertNull(e.logLine)
        assertTrue(e.retryable)
        assertNull(UpstreamAccountAdmission.shuttingDownError(null).snapshot)
    }

    // ── 超时错误（按轮次状态组装）───────────────────────────────────────────

    @Test
    fun timeoutErrorForRpmOnlyUsesRateLimitAndAttachesQueueInfo() {
        val base = snapshot("base")
        val state = UpstreamAccountAdmission.startRound(listOf("k")).copy(
            waitedConcurrency = false,
            waitedRpm = true,
            roundConcurrencyBusy = false,
            roundRpmBusy = true,
            roundRpmWaitBudgetSeconds = 30,
            nextRpmWakeMs = 10_005,
            snapshot = base,
        )
        val e = UpstreamAccountAdmission.timeoutError(
            state,
            providerLabels = listOf("Anthropic"),
            waitedMs = 30_000,
            effectiveWaitSeconds = 30,
            nowMs = 10_000,
        )
        assertEquals(429, e.status)
        assertEquals("当前路由内的账号已达本地请求速率上限（RPM），排队等待超时，请稍后重试", e.message)
        assertEquals("account_rate_limited", e.code)
        assertEquals("account_rate_limited", e.reason)
        assertEquals(1L, e.retryAfterSeconds) // (10_005 - 10_000) = 5ms → 向上取整 1s
        assertEquals(
            "[Upstream] ⚠️ 路由内可用账号均已达本地请求速率上限（RPM），排队等待超时 (429 account_rate_limited): 提供商=[Anthropic] 已尝试排除=1 等待=30000ms 上限=30s",
            e.logLine,
        )
        val snap = e.snapshot!!
        assertEquals(JsonPrimitive("base"), snap["route"])
        assertEquals(JsonPrimitive(30_000L), snap[SNAPSHOT_WAIT_MS])
        assertEquals(JsonPrimitive("本地请求速率（RPM）排队"), snap[SNAPSHOT_REASON])
        assertEquals(JsonPrimitive(OUTCOME_TIMEOUT), snap[SNAPSHOT_OUTCOME])

        // 唤醒时刻更远：now = 8_000 → 2_005ms → ceil 3s（Retry-After 用 RPM 释放时刻而非等待预算）
        val far = UpstreamAccountAdmission.timeoutError(state, listOf("Anthropic"), waitedMs = 12_000, effectiveWaitSeconds = 30, nowMs = 8_000)
        assertEquals(3L, far.retryAfterSeconds)
        // 没有唤醒时刻 → 1
        val noWake = UpstreamAccountAdmission.timeoutError(state.copy(nextRpmWakeMs = null), listOf("Anthropic"), 12_000, 30, 8_000)
        assertEquals(1L, noWake.retryAfterSeconds)
        // RPM 等待预算为 0 → 文案切换到「未开启等待直接拒绝」
        val zeroWait = UpstreamAccountAdmission.timeoutError(state.copy(roundRpmWaitBudgetSeconds = 0), listOf("Anthropic"), 0, 0, 10_000)
        assertEquals("当前路由内的账号已达本地请求速率上限（RPM），请稍后重试", zeroWait.message)
        assertEquals(429, zeroWait.status)
        assertEquals(
            "[Upstream] ⚠️ 路由内可用账号均已达本地请求速率上限（RPM），未开启等待直接拒绝 (429 account_rate_limited): 提供商=[Anthropic] 已尝试排除=1 等待=0ms 上限=0s",
            zeroWait.logLine,
        )
        // waitedMs == 0 时不写 localQueueWaitMs，但仍写原因与 outcome
        val zeroSnap = zeroWait.snapshot!!
        assertNull(zeroSnap[SNAPSHOT_WAIT_MS])
        assertEquals(JsonPrimitive("本地请求速率（RPM）排队"), zeroSnap[SNAPSHOT_REASON])
        assertEquals(JsonPrimitive(OUTCOME_TIMEOUT), zeroSnap[SNAPSHOT_OUTCOME])
    }

    @Test
    fun timeoutErrorForConcurrencyOrBothUsesBusy() {
        val base = snapshot("base")
        // 并发 + RPM 都忙 → 仍按并发忙的 503 account_busy，原因写「并发与 RPM」
        val both = UpstreamAccountAdmission.startRound(listOf("k1", "k2")).copy(
            waitedConcurrency = true,
            waitedRpm = true,
            roundConcurrencyBusy = true,
            roundRpmBusy = true,
            roundRpmWaitBudgetSeconds = 30,
            nextRpmWakeMs = 12_000,
            snapshot = base,
        )
        val e = UpstreamAccountAdmission.timeoutError(both, listOf("Anthropic"), waitedMs = 5_000, effectiveWaitSeconds = 60, nowMs = 20_000)
        assertEquals(503, e.status)
        assertEquals("当前路由内的账号均忙，排队等待超时，请稍后重试", e.message)
        assertEquals("account_busy", e.code)
        assertEquals(1L, e.retryAfterSeconds) // 并发超时固定 1，不按 RPM 唤醒计算
        assertEquals(
            "[Upstream] ⚠️ 路由内可用账号均忙，排队超时 (503 account_busy): 提供商=[Anthropic] 已尝试排除=2 等待=5000ms 上限=60s",
            e.logLine,
        )
        assertEquals(JsonPrimitive(5_000L), e.snapshot!![SNAPSHOT_WAIT_MS])
        assertEquals(JsonPrimitive("本地并发与请求速率（RPM）排队"), e.snapshot!![SNAPSHOT_REASON])
        assertEquals(JsonPrimitive(OUTCOME_TIMEOUT), e.snapshot!![SNAPSHOT_OUTCOME])

        // 仅并发忙
        val conc = both.copy(roundRpmBusy = false, waitedRpm = false, roundRpmWaitBudgetSeconds = null, nextRpmWakeMs = null)
        val eConc = UpstreamAccountAdmission.timeoutError(conc, listOf("Anthropic"), waitedMs = 0, effectiveWaitSeconds = 0, nowMs = 20_000)
        assertEquals(503, eConc.status)
        assertEquals("account_busy", eConc.code)
        assertEquals("当前路由内的账号均忙，排队等待超时，请稍后重试", eConc.message) // 并发超时即使未开启等待也是超时文案
        assertEquals(
            "[Upstream] ⚠️ 路由内可用账号均忙，排队超时 (503 account_busy): 提供商=[Anthropic] 已尝试排除=2 等待=0ms 上限=0s",
            eConc.logLine,
        )
        assertEquals(JsonPrimitive("本地并发排队"), eConc.snapshot!![SNAPSHOT_REASON])
        assertNull(eConc.snapshot!![SNAPSHOT_WAIT_MS])
        assertEquals(JsonPrimitive(OUTCOME_TIMEOUT), eConc.snapshot!![SNAPSHOT_OUTCOME])

        // 两类都不忙（选路错误后穷尽排除、仅剩等待预算）：仍落入 busy 超时分支
        val justWaiting = UpstreamAccountAdmission.startRound(listOf("k")).copy(snapshot = base)
        val eWait = UpstreamAccountAdmission.timeoutError(justWaiting, emptyList(), waitedMs = 1_000, effectiveWaitSeconds = 60, nowMs = 0)
        assertEquals(503, eWait.status)
        assertEquals("account_busy", eWait.code)
        assertEquals(JsonPrimitive("本地并发排队"), eWait.snapshot!![SNAPSHOT_REASON]) // (false,false) 归一为并发排队
        assertEquals(JsonPrimitive(1_000L), eWait.snapshot!![SNAPSHOT_WAIT_MS])
    }

    @Test
    fun timeoutErrorWithoutBaseSnapshotLeavesSnapshotNull() {
        val state = UpstreamAccountAdmission.startRound(emptyList()).copy(
            waitedRpm = true,
            roundRpmBusy = true,
            roundRpmWaitBudgetSeconds = 30,
            nextRpmWakeMs = 1_000,
        )
        val e = UpstreamAccountAdmission.timeoutError(state, listOf("P"), 30_000, 30, 2_000)
        assertEquals(429, e.status)
        assertNull(e.snapshot)
        // 唤醒时刻已过 → saturating → Retry-After 1
        assertEquals(1L, e.retryAfterSeconds)
    }

    // ── 入队被拒（按轮次状态组装）───────────────────────────────────────────

    @Test
    fun effectiveMaxQueueKeepsRpmFloorOnlyWhenNotConcurrencyBusy() {
        val queueDisabled = AccountQueueSettings(accountMaxRequests = 0)
        val rpmOnly = UpstreamAccountAdmission.startRound(emptyList()).copy(roundRpmBusy = true, waitedRpm = true)
        assertEquals(64, UpstreamAccountAdmission.effectiveMaxQueue(rpmOnly, queueDisabled)) // 纯 RPM 等待保留基础 64 个名额
        assertTrue(UpstreamAccountAdmission.effectiveMaxQueue(rpmOnly.copy(roundConcurrencyBusy = true), queueDisabled) == 0)

        val queue100 = AccountQueueSettings(accountMaxRequests = 100)
        assertEquals(100, UpstreamAccountAdmission.effectiveMaxQueue(rpmOnly, queue100))
        assertEquals(100, UpstreamAccountAdmission.effectiveMaxQueue(rpmOnly.copy(roundConcurrencyBusy = true), queue100))
        val queueCapped = AccountQueueSettings(accountMaxRequests = 9_999)
        assertEquals(2048, UpstreamAccountAdmission.effectiveMaxQueue(rpmOnly, queueCapped))
        assertEquals(2048, UpstreamAccountAdmission.effectiveMaxQueue(rpmOnly.copy(roundConcurrencyBusy = true), queueCapped))
    }

    @Test
    fun queueRejectOutcomeMapping() {
        assertEquals(OUTCOME_QUEUE_DISABLED, UpstreamAccountAdmission.queueRejectOutcome(0))
        assertEquals(OUTCOME_QUEUE_FULL, UpstreamAccountAdmission.queueRejectOutcome(1))
        assertEquals(OUTCOME_QUEUE_FULL, UpstreamAccountAdmission.queueRejectOutcome(64))
        assertFalse(OUTCOME_QUEUE_DISABLED == OUTCOME_QUEUE_FULL)
        assertFalse(OUTCOME_QUEUE_FULL == OUTCOME_TIMEOUT)
        assertFalse(OUTCOME_QUEUE_FULL == OUTCOME_ADMITTED)
    }

    @Test
    fun queueRejectedErrorForDisabledAttachesQueueDisabledOutcome() {
        val base = snapshot("base")
        val state = UpstreamAccountAdmission.startRound(listOf("k")).copy(
            waitedConcurrency = true,
            roundConcurrencyBusy = true,
            snapshot = base,
        )
        val effective = UpstreamAccountAdmission.effectiveMaxQueue(state, AccountQueueSettings(accountMaxRequests = 0))
        assertEquals(0, effective)
        val e = UpstreamAccountAdmission.queueRejectedErrorFor(state, listOf("Anthropic"), queuedCount = 0, effectiveMaxQueue = effective)
        assertEquals(503, e.status)
        assertEquals("当前路由内的账号并发已满且已关闭并发排队，请稍后重试", e.message)
        assertEquals("account_busy", e.code)
        assertEquals(1L, e.retryAfterSeconds)
        assertEquals(
            "[Upstream] ⚠️ 路由内可用账号均忙且已关闭并发排队 (503 account_busy): 提供商=[Anthropic] 已尝试排除=1",
            e.logLine,
        )
        val snap = e.snapshot!!
        assertEquals(JsonPrimitive("base"), snap["route"])
        assertNull(snap[SNAPSHOT_WAIT_MS]) // 等待 0 → 不写 localQueueWaitMs
        assertEquals(JsonPrimitive("本地并发排队"), snap[SNAPSHOT_REASON])
        assertEquals(JsonPrimitive(OUTCOME_QUEUE_DISABLED), snap[SNAPSHOT_OUTCOME])
        // 原基础快照不被修改
        assertNull(base[SNAPSHOT_OUTCOME])
        assertNull(base[SNAPSHOT_REASON])
    }

    @Test
    fun queueRejectedErrorForFullAttachesQueueFullOutcome() {
        val base = snapshot("base")
        val state = UpstreamAccountAdmission.startRound(listOf("k1", "k2")).copy(
            waitedConcurrency = true,
            waitedRpm = true,
            roundConcurrencyBusy = true,
            roundRpmBusy = true,
            roundRpmWaitBudgetSeconds = 60,
            nextRpmWakeMs = 5_000,
            snapshot = base,
        )
        val effective = UpstreamAccountAdmission.effectiveMaxQueue(state, AccountQueueSettings())
        assertEquals(64, effective)
        val e = UpstreamAccountAdmission.queueRejectedErrorFor(state, listOf("Anthropic"), queuedCount = 65, effectiveMaxQueue = effective)
        assertEquals(503, e.status)
        assertEquals("当前账号并发排队人数已达上限（64），请稍后重试", e.message)
        assertEquals("account_queue_full", e.code)
        assertEquals(2L, e.retryAfterSeconds)
        assertEquals(
            "[Upstream] ⚠️ 账号并发排队人数已达上限 (503 account_queue_full): 提供商=[Anthropic] 当前排队=65/64 已尝试排除=2",
            e.logLine,
        )
        val snap = e.snapshot!!
        assertNull(snap[SNAPSHOT_WAIT_MS])
        assertEquals(JsonPrimitive("本地并发与请求速率（RPM）排队"), snap[SNAPSHOT_REASON])
        assertEquals(JsonPrimitive(OUTCOME_QUEUE_FULL), snap[SNAPSHOT_OUTCOME])
        assertTrue(e.retryable)

        // 无基础快照 → snapshot 为 null（attach_queue_snapshot(None, …) = None）
        val noSnap = UpstreamAccountAdmission.queueRejectedErrorFor(state.copy(snapshot = null), listOf("P"), 65, effective)
        assertNull(noSnap.snapshot)
        assertTrue(noSnap.retryable)
    }

    // ── 决策快照注解 / 放行日志 ─────────────────────────────────────────────

    @Test
    fun attachQueueSnapshotReturnsNullForNullBase() {
        assertNull(UpstreamAccountAdmission.attachQueueSnapshot(null, 500, "reason", OUTCOME_TIMEOUT))
        assertNull(UpstreamAccountAdmission.attachQueueSnapshot(null, 0, "", ""))
    }

    @Test
    fun attachQueueSnapshotWritesOnlyNonEmptyFields() {
        val base = JsonObject(mapOf("route" to JsonPrimitive("primary"), "n" to JsonPrimitive(7)))
        // 三个字段都空 / 为零 → 原样返回 base（不复制）
        assertSame(base, UpstreamAccountAdmission.attachQueueSnapshot(base, 0, "", ""))
        // 等待 0 不写 localQueueWaitMs；reason / outcome 照写；其余键保留
        val partial = UpstreamAccountAdmission.attachQueueSnapshot(base, 0, "本地并发排队", OUTCOME_TIMEOUT)!!
        assertNull(partial[SNAPSHOT_WAIT_MS])
        assertEquals(JsonPrimitive("本地并发排队"), partial[SNAPSHOT_REASON])
        assertEquals(JsonPrimitive(OUTCOME_TIMEOUT), partial[SNAPSHOT_OUTCOME])
        assertEquals(JsonPrimitive("primary"), partial["route"])
        assertEquals(JsonPrimitive(7), partial["n"])
        assertEquals(setOf("route", "n", SNAPSHOT_REASON, SNAPSHOT_OUTCOME), partial.keys)
        // 等待 > 0 写 localQueueWaitMs；原 base 不被修改
        val full = UpstreamAccountAdmission.attachQueueSnapshot(base, 12, "本地并发排队", OUTCOME_TIMEOUT)!!
        assertEquals(JsonPrimitive(12L), full[SNAPSHOT_WAIT_MS])
        assertEquals(2, base.size)
        assertNull(base[SNAPSHOT_WAIT_MS])
        // 注解可以覆盖已有的同名键（例如上一次的 outcome）
        val prior = UpstreamAccountAdmission.attachQueueSnapshot(base, 5, "本地并发排队", OUTCOME_ADMITTED)!!
        val overridden = UpstreamAccountAdmission.attachQueueSnapshot(prior, 9, "本地请求速率（RPM）排队", OUTCOME_TIMEOUT)!!
        assertEquals(JsonPrimitive(9L), overridden[SNAPSHOT_WAIT_MS])
        assertEquals(JsonPrimitive("本地请求速率（RPM）排队"), overridden[SNAPSHOT_REASON])
        assertEquals(JsonPrimitive(OUTCOME_TIMEOUT), overridden[SNAPSHOT_OUTCOME])
        assertEquals(JsonPrimitive("primary"), overridden["route"])
    }

    @Test
    fun admittedDecisionSnapshotAlwaysWritesWaitEvenZero() {
        // account_admission.rs:129-150：放行路径无条件写 localQueueWaitMs（含 0）
        val base = JsonObject(mapOf("route" to JsonPrimitive("primary")))
        val conc = UpstreamAccountAdmission.admittedDecisionSnapshot(base, 0, waitedConcurrency = true, waitedRpm = false)!!
        assertEquals(JsonPrimitive(0L), conc[SNAPSHOT_WAIT_MS])
        assertEquals(JsonPrimitive("本地并发排队"), conc[SNAPSHOT_REASON])
        assertEquals(JsonPrimitive(OUTCOME_ADMITTED), conc[SNAPSHOT_OUTCOME])
        assertEquals(JsonPrimitive("primary"), conc["route"])

        val rpm = UpstreamAccountAdmission.admittedDecisionSnapshot(base, 250, waitedConcurrency = false, waitedRpm = true)!!
        assertEquals(JsonPrimitive(250L), rpm[SNAPSHOT_WAIT_MS])
        assertEquals(JsonPrimitive("本地请求速率（RPM）排队"), rpm[SNAPSHOT_REASON])
        assertEquals(JsonPrimitive(OUTCOME_ADMITTED), rpm[SNAPSHOT_OUTCOME])

        val both = UpstreamAccountAdmission.admittedDecisionSnapshot(base, 1_500, waitedConcurrency = true, waitedRpm = true)!!
        assertEquals(JsonPrimitive(1_500L), both[SNAPSHOT_WAIT_MS])
        assertEquals(JsonPrimitive("本地并发与请求速率（RPM）排队"), both[SNAPSHOT_REASON])
        assertEquals(JsonPrimitive(OUTCOME_ADMITTED), both[SNAPSHOT_OUTCOME])

        val none = UpstreamAccountAdmission.admittedDecisionSnapshot(base, 1_500, waitedConcurrency = false, waitedRpm = false)!!
        assertEquals(JsonPrimitive("本地并发排队"), none[SNAPSHOT_REASON])
        assertNull(UpstreamAccountAdmission.admittedDecisionSnapshot(null, 1_500, true, true))
        assertNull(base[SNAPSHOT_OUTCOME])
    }

    @Test
    fun admittedLogLineFormat() {
        assertEquals("[Upstream] ⏳ 本地并发排队放行（等待 0ms）", UpstreamAccountAdmission.admittedLogLine(0, waitedConcurrency = true, waitedRpm = false))
        assertEquals("[Upstream] ⏳ 本地请求速率（RPM）排队放行（等待 250ms）", UpstreamAccountAdmission.admittedLogLine(250, waitedConcurrency = false, waitedRpm = true))
        assertEquals("[Upstream] ⏳ 本地并发与请求速率（RPM）排队放行（等待 1500ms）", UpstreamAccountAdmission.admittedLogLine(1_500, waitedConcurrency = true, waitedRpm = true))
        assertEquals("[Upstream] ⏳ 本地并发排队放行（等待 42ms）", UpstreamAccountAdmission.admittedLogLine(42, waitedConcurrency = false, waitedRpm = false))
    }

    @Test
    fun admissionErrorsAreRetryableAndOtherCodesAreNot() {
        assertTrue(UpstreamAccountAdmission.busyError().retryable)
        assertTrue(UpstreamAccountAdmission.busyTimeoutError(listOf("P"), 0, 0, 0).retryable)
        assertTrue(UpstreamAccountAdmission.rpmTimeoutError(listOf("P"), 0, 0, 0, 1).retryable)
        assertTrue(UpstreamAccountAdmission.queueRejectedError(listOf("P"), 0, 0, 0).retryable)
        assertTrue(UpstreamAccountAdmission.queueRejectedError(listOf("P"), 0, 1, 1).retryable)
        assertTrue(UpstreamAccountAdmission.shuttingDownError(null).retryable)
        // 非准入类错误码不在此列的「瞬时准入失败」集合里
        assertFalse(
            UpstreamAccountAdmission.AdmissionError(
                status = 401,
                message = "unauthorized",
                code = "authentication_error",
                reason = "authentication_error",
                retryAfterSeconds = 0,
            ).retryable,
        )
    }

    // ── fixtures ────────────────────────────────────────────────────────────

    private fun accountBase() = UpstreamAccountAdmission.AdmissionAccount(
        id = "a1",
        provider = "anthropic",
        name = "Acc",
    )

    private fun snapshot(route: String): JsonObject =
        JsonObject(mapOf("route" to JsonPrimitive(route)))
}
