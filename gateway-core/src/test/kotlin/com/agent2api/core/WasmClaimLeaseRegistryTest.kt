package com.agent2api.core

import com.agent2api.core.WasmClaimLeaseRegistry.LeaseBinding
import com.agent2api.core.WasmClaimLeaseRegistry.LeaseCaller
import com.agent2api.core.WasmClaimLeaseRegistry.LeaseCheck
import com.agent2api.core.WasmClaimLeaseRegistry.LeaseClaimResult
import com.agent2api.core.WasmClaimLeaseRegistry.LeaseCloseResult
import com.agent2api.core.WasmClaimLeaseRegistry.LeaseError
import com.agent2api.core.WasmClaimLeaseRegistry.LeaseOpen
import com.agent2api.core.WasmClaimLeaseRegistry.LeaseOpenResult
import com.agent2api.core.WasmClaimLeaseRegistry.LeaseOwner
import com.agent2api.core.WasmClaimLeaseRegistry.LeasePhase
import com.agent2api.core.WasmClaimLeaseRegistry.LeasePublishResult
import com.agent2api.core.WasmClaimLeaseRegistry.LeaseSlot
import com.agent2api.core.WasmClaimLeaseRegistry.LeaseSubmitResult
import com.agent2api.core.WasmClaimLeaseRegistry.LeaseTarget
import com.agent2api.core.WasmClaimLeaseRegistry.LeaseTaskConfig
import com.agent2api.core.WasmClaimLeaseRegistry.LeaseTaskRequest
import com.agent2api.core.WasmClaimLeaseRegistry.LeaseTerminalState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * 对齐上游 v3.7.6 `verification/lease.rs` + `verification/lease/transaction.rs` 的表驱动测试。
 *
 * 覆盖：创建参数表、owner 存活、绑定校验、同账号唯一、队列上限、旧绑定替换、发布幂等、
 * 轮询绑定、回传归属、verified 保留 / 其他状态移除、重放、查询归属、凭据变化失效、
 * provider 清理、过期、关闭归属、等待目标与并发唯一性。
 */
class WasmClaimLeaseRegistryTest {

    // ── 创建：TTL 预算 ─────────────────────────────────────────────────────

    @Test
    fun openClampsBudgetToMaxWaitAndOwnerDeadline() {
        val clock = FakeClock(1_000)
        val registry = registry(clock)

        val longOwner = openLease(
            registry,
            owner(1, deadlineMs = 1_000_000),
            open = leaseOpen(ttlMs = 120_000),
        )
        assertEquals(51_000L, longOwner.expiresAt)
        assertEquals(WasmClaimLeaseRegistry.MAX_WAIT_MS, longOwner.remainingMs)

        val shortOwner = openLease(
            registry,
            owner(2, account = "acct-2", deadlineMs = 5_000),
            binding(account = "acct-2"),
            open = leaseOpen(ttlMs = 20_000),
        )
        assertEquals(5_000L, shortOwner.expiresAt)
        assertEquals(4_000L, shortOwner.remainingMs)

        clock.now = 4_999
        assertEquals(2, registry.size())
        clock.now = 5_000
        assertEquals(1, registry.size())
        assertTrue(registry.check(shortOwner.id, LeaseCaller.Owner(2)) is LeaseCheck.Invalid)
        assertTrue(registry.check(longOwner.id, LeaseCaller.Owner(1)) is LeaseCheck.Active)
    }

    @Test
    fun openRejectsInvalidOpenParams() {
        val clock = FakeClock(1_000)
        val registry = registry(clock)
        val cases = listOf(
            leaseOpen(planId = "") to "领取验证租约参数无效",
            leaseOpen(configId = " ") to "领取验证租约参数无效",
            leaseOpen(planId = "p".repeat(257)) to "领取验证租约参数无效",
            leaseOpen(ttlMs = 0) to "领取验证等待时间无效",
            leaseOpen(ttlMs = -1) to "领取验证等待时间无效",
            leaseOpen(schema = 0) to "领取验证状态位置无效",
            leaseOpen(schema = -3) to "领取验证状态位置无效",
            leaseOpen(schema = 0x1_0000_0000L) to "领取验证状态位置无效",
            leaseOpen(conversation = "") to "领取验证状态位置无效",
            leaseOpen(key = "k".repeat(129)) to "领取验证状态位置无效",
            leaseOpen(key = "bad\u0001key") to "领取验证状态位置无效",
        )
        for ((open, message) in cases) {
            val result = registry.open(open, owner(1), binding())
            assertTrue("expected rejected: $open", result is LeaseOpenResult.Rejected)
            val error = (result as LeaseOpenResult.Rejected).error
            assertEquals(error.toString(), 400, error.status)
            assertEquals(error.toString(), "bad_params", error.code)
            assertEquals(message, error.message)
        }
        assertEquals(0, registry.size())
    }

    @Test
    fun openRequiresLiveOwner() {
        val clock = FakeClock(1_000)
        val registry = registry(clock)

        assertOpenRejected(
            403,
            "forbidden",
            registry.open(leaseOpen(), null, binding()),
        )
        assertOpenRejected(
            503,
            "plugin_unavailable",
            registry.open(leaseOpen(), owner(1, active = false), binding()),
        )
        assertOpenRejected(
            503,
            "plugin_unavailable",
            registry.open(leaseOpen(), owner(1, canceled = true), binding()),
        )
        assertOpenRejected(
            503,
            "plugin_unavailable",
            registry.open(leaseOpen(), owner(1, deadlineMs = 1_000), binding()),
        )
        assertEquals(0, registry.size())
    }

    @Test
    fun openRejectsInvalidBinding() {
        val clock = FakeClock(1_000)
        val registry = registry(clock)
        val bindings = listOf(
            binding(account = ""),
            binding(account = "a".repeat(513)),
            binding(account = "bad\u0001account"),
            binding(provider = ""),
            binding(digest = ""),
            binding(digest = "d".repeat(129)),
            binding(identity = "bad\u0001id"),
        )
        for (candidate in bindings) {
            val result = registry.open(leaseOpen(), owner(1), candidate)
            assertOpenRejected(400, "bad_params", result)
            assertEquals(
                "验证码提交缺少有效的账号或配置标识",
                (result as LeaseOpenResult.Rejected).error.message,
            )
        }
        assertEquals(0, registry.size())
    }

    @Test
    fun openRejectsMismatchedBindingContext() {
        val clock = FakeClock(1_000)
        val registry = registry(clock)
        for (candidate in listOf(
            binding(provider = "p2"),
            binding(account = "acct-9"),
            binding(identity = "other"),
        )) {
            val result = registry.open(leaseOpen(), owner(1), candidate)
            assertOpenRejected(409, "verification_account_changed", result)
        }
        assertEquals(0, registry.size())

        // 缺省 identity 按上游用 account 兜底，显式传同一值不算变化。
        val opened = openLease(registry, owner(1), binding(identity = "acct-1"))
        assertTrue(registry.check(opened.id, LeaseCaller.Owner(1)) is LeaseCheck.Active)
    }

    // ── 创建：唯一性 / 上限 / 旧绑定替换 ──────────────────────────────────

    @Test
    fun openAllowsOneLeasePerOwnerAndAccount() {
        val clock = FakeClock(1_000)
        val registry = registry(clock)
        val first = openLease(registry, owner(1))

        assertOpenRejected(
            429,
            "verification_busy",
            registry.open(leaseOpen(), owner(1, account = "acct-2"), binding(account = "acct-2")),
        )
        assertOpenRejected(
            429,
            "verification_busy",
            registry.open(leaseOpen(), owner(2), binding()),
        )

        assertTrue(registry.close(first.id, owner(1)) is LeaseCloseResult.Closed)
        val reopened = openLease(registry, owner(2))
        assertNotEquals(first.id, reopened.id)
        assertEquals(1, registry.size())
    }

    @Test
    fun openEnforcesPendingLimit() {
        val clock = FakeClock(1_000)
        val registry = registry(clock, maxPending = 1)
        openLease(registry, owner(1))
        assertOpenRejected(
            429,
            "verification_busy",
            registry.open(leaseOpen(), owner(2, account = "acct-2"), binding(account = "acct-2")),
        )
        assertEquals(1, registry.size())
    }

    @Test
    fun openReplacesStaleBindingForSameAccount() {
        val clock = FakeClock(1_000)
        val registry = registry(clock)
        val stale = openLease(registry, owner(1), binding(digest = "d1"))
        val fresh = openLease(registry, owner(2), binding(digest = "d2"))

        assertEquals(1, registry.size())
        assertTrue(registry.check(stale.id, LeaseCaller.Owner(1)) is LeaseCheck.Invalid)
        val active = registry.check(fresh.id, LeaseCaller.Owner(2))
        assertTrue(active is LeaseCheck.Active)
        assertNull((active as LeaseCheck.Active).clientId)
    }

    // ── 发布 / 查询 ───────────────────────────────────────────────────────

    @Test
    fun publishAndWaitingQueries() {
        val clock = FakeClock(1_000)
        val registry = registry(clock)
        val opened = openLease(registry, owner(1))

        assertFalse(registry.hasWaitingTasks())
        assertEquals(0, registry.waitingEntries().size)

        val request = task(opened)
        assertTrue(registry.publish(opened.id, owner(1), request) is LeasePublishResult.Published)
        assertTrue(registry.hasWaitingTasks())
        val entries = registry.waitingEntries()
        assertEquals(1, entries.size)
        assertEquals(opened.id, entries[0].requestId)
        assertEquals("plan-1", entries[0].planId)
        assertEquals("cfg-1", entries[0].configId)
        assertEquals("acct-1", entries[0].accountId)
        assertEquals(LeasePhase.WAITING, entries[0].phase)
        assertNull(entries[0].clientId)
        assertEquals(listOf(LeaseTarget("zcode", "acct-1")), registry.waitingTargets())

        assertTrue(registry.publish(opened.id, owner(1), request) is LeasePublishResult.Unchanged)
        assertPublishRejected(registry.publish(opened.id, owner(1), task(opened, planName = "Other")))
        assertPublishRejected(registry.publish(opened.id, owner(2), request))
        assertPublishRejected(registry.publish(opened.id, owner(1), task(opened, requestId = "other")))
        assertPublishRejected(registry.publish("missing", owner(1), request))
        assertEquals(1, registry.size())
    }

    @Test
    fun claimBindsClientOnce() {
        val clock = FakeClock(1_000)
        val registry = registry(clock)
        val opened = openLease(registry, owner(1))
        registry.publish(opened.id, owner(1), task(opened))

        assertTrue(
            registry.claim(opened.id, "client-1", ready = false, caller = binding()) is
                LeaseClaimResult.Unchanged,
        )
        assertCheckActive(registry.check(opened.id, LeaseCaller.Owner(1))).let { active ->
            assertNull(active.clientId)
            assertEquals(LeasePhase.WAITING, active.phase)
        }

        assertTrue(
            registry.claim(opened.id, "client-1", ready = true, caller = binding()) is
                LeaseClaimResult.Assigned,
        )
        val assigned = assertCheckActive(registry.check(opened.id, LeaseCaller.Owner(1)))
        assertEquals("client-1", assigned.clientId)
        assertEquals(LeasePhase.WAITING, assigned.phase)

        assertTrue(
            registry.claim(opened.id, "client-1", ready = true, caller = binding()) is
                LeaseClaimResult.Unchanged,
        )
        val conflict = registry.claim(opened.id, "client-2", ready = true, caller = binding())
        assertTrue(conflict is LeaseClaimResult.Rejected)
        assertEquals(403, (conflict as LeaseClaimResult.Rejected).error.status)

        val blank = registry.claim(opened.id, " ", ready = true, caller = binding())
        assertTrue(blank is LeaseClaimResult.Rejected)
        assertEquals(400, (blank as LeaseClaimResult.Rejected).error.status)
        assertEquals("bad_params", blank.error.code)
    }

    @Test
    fun claimRejectsWrongCallerBinding() {
        val clock = FakeClock(1_000)
        val registry = registry(clock)
        val opened = openLease(registry, owner(1))
        registry.publish(opened.id, owner(1), task(opened))

        val wrongBinding = registry.claim(opened.id, "client-1", true, binding(digest = "d9"))
        assertTrue(wrongBinding is LeaseClaimResult.Rejected)
        assertEquals(403, (wrongBinding as LeaseClaimResult.Rejected).error.status)

        val unknown = registry.claim("missing", "client-1", true, binding())
        assertTrue(unknown is LeaseClaimResult.Rejected)
        assertEquals("forbidden", (unknown as LeaseClaimResult.Rejected).error.code)
        assertEquals(1, registry.size())
    }

    @Test
    fun claimReadyFalseWithDifferentClientIsRejectedAfterBinding() {
        val clock = FakeClock(1_000)
        val registry = registry(clock)
        val opened = openLease(registry, owner(1))
        registry.publish(opened.id, owner(1), task(opened))
        assertTrue(
            registry.claim(opened.id, "client-1", ready = true, caller = binding()) is
                LeaseClaimResult.Assigned,
        )
        val conflict = registry.claim(opened.id, "client-2", ready = false, caller = binding())
        assertTrue(conflict is LeaseClaimResult.Rejected)
        assertEquals(403, (conflict as LeaseClaimResult.Rejected).error.status)
        assertEquals(1, registry.size())
    }

    @Test
    fun publishValidatesMetadataContract() {
        val clock = FakeClock(1_000)
        val registry = registry(clock)
        val opened = openLease(registry, owner(1))

        // transaction.rs:75 只限制长度和控制字符，空 planName 是合法任务名。
        val emptyName = task(opened, planName = "")
        assertTrue(registry.publish(opened.id, owner(1), emptyName) is LeasePublishResult.Published)
        assertTrue(registry.publish(opened.id, owner(1), emptyName) is LeasePublishResult.Unchanged)

        val opened2 = openLease(registry, owner(2, account = "acct-2"))
        val controlledName = task(opened2, account = "acct-2", planName = "bad\u0001name")
        val controlled = registry.publish(opened2.id, owner(2, account = "acct-2"), controlledName)
        assertTrue(controlled is LeasePublishResult.Rejected)
        assertEquals(403, (controlled as LeasePublishResult.Rejected).error.status)

        val opened3 = openLease(registry, owner(3, account = "acct-3"))
        val base = task(opened3, account = "acct-3")
        val blankPrefix = base.copy(config = base.config.copy(prefix = " "))
        val invalidPrefix = registry.publish(opened3.id, owner(3, account = "acct-3"), blankPrefix)
        assertTrue(invalidPrefix is LeasePublishResult.Rejected)
        assertEquals(400, (invalidPrefix as LeasePublishResult.Rejected).error.status)
        assertEquals("bad_params", (invalidPrefix as LeasePublishResult.Rejected).error.code)
    }

    // ── 回传 ─────────────────────────────────────────────────────────────

    @Test
    fun submitRequiresAssignmentAndBinding() {
        val clock = FakeClock(1_000)
        val registry = registry(clock)
        val opened = openLease(registry, owner(1))
        registry.publish(opened.id, owner(1), task(opened))

        assertSubmitRejected(
            registry.submit(opened.id, "client-1", "plan-1", "cfg-1", true, "proof", binding()),
        )
        assertTrue(registry.claim(opened.id, "client-1", true, binding()) is LeaseClaimResult.Assigned)

        assertSubmitRejected(
            registry.submit(opened.id, "client-2", "plan-1", "cfg-1", true, "proof", binding()),
        )
        assertSubmitRejected(
            registry.submit(opened.id, "client-1", "plan-1", "cfg-1", true, "proof", binding(digest = "d9")),
        )
        assertSubmitRejected(
            registry.submit(opened.id, "client-1", "plan-2", "cfg-1", true, "proof", binding()),
        )
        assertSubmitRejected(
            registry.submit(opened.id, "client-1", "plan-1", "cfg-2", true, "proof", binding()),
        )
        assertEquals(LeasePhase.WAITING, assertCheckActive(registry.check(opened.id, LeaseCaller.Owner(1))).phase)
        assertEquals(1, registry.size())
    }

    @Test
    fun submitVerifiedKeepsLeaseAndRejectsReplay() {
        val clock = FakeClock(1_000)
        val registry = registry(clock)
        val opened = openLease(registry, owner(1))
        registry.publish(opened.id, owner(1), task(opened))
        registry.claim(opened.id, "client-1", true, binding())

        val accepted = registry.submit(
            opened.id, "client-1", "plan-1", "cfg-1", verified = true, proof = "proof-1", caller = binding(),
        )
        assertTrue(accepted is LeaseSubmitResult.Accepted)
        assertEquals(LeasePhase.SUBMITTED, (accepted as LeaseSubmitResult.Accepted).phase)
        val submitted = assertCheckActive(registry.check(opened.id, LeaseCaller.Owner(1)))
        assertEquals(LeasePhase.SUBMITTED, submitted.phase)
        assertEquals("client-1", submitted.clientId)
        assertFalse(registry.hasWaitingTasks())
        assertEquals(1, registry.size())

        val again = registry.submit(
            opened.id, "client-1", "plan-1", "cfg-1", verified = true, proof = "proof-2", caller = binding(),
        )
        assertTrue(again is LeaseSubmitResult.AlreadySubmitted)

        assertTrue(registry.close(opened.id, owner(1)) is LeaseCloseResult.Closed)
        assertEquals(0, registry.size())

        val second = openLease(registry, owner(1))
        registry.publish(second.id, owner(1), task(second))
        registry.claim(second.id, "client-1", true, binding())
        val replay = registry.submit(
            second.id, "client-1", "plan-1", "cfg-1", verified = true, proof = "proof-1", caller = binding(),
        )
        assertTrue(replay is LeaseSubmitResult.Rejected)
        assertEquals(428, (replay as LeaseSubmitResult.Rejected).error.status)
        assertEquals("verification_replayed", replay.error.code)
        assertEquals(1, registry.size())
    }

    @Test
    fun submitUnverifiedTerminatesLease() {
        val clock = FakeClock(1_000)
        val registry = registry(clock)
        val opened = openLease(registry, owner(1))
        registry.publish(opened.id, owner(1), task(opened))
        registry.claim(opened.id, "client-1", true, binding())

        val terminated = registry.submit(
            opened.id, "client-1", "plan-1", "cfg-1", verified = false, proof = null, caller = binding(),
        )
        assertTrue(terminated is LeaseSubmitResult.Terminated)
        assertEquals(0, registry.size())
        assertTrue(registry.check(opened.id, LeaseCaller.Owner(1)) is LeaseCheck.Invalid)

        val again = registry.submit(
            opened.id, "client-1", "plan-1", "cfg-1", verified = false, proof = null, caller = binding(),
        )
        assertTrue(again is LeaseSubmitResult.Unknown)
        assertEquals(LeaseTerminalState.INVALID, (again as LeaseSubmitResult.Unknown).terminal)
    }

    @Test
    fun submitValidatesProofFormat() {
        val clock = FakeClock(1_000)
        val registry = registry(clock)
        val opened = openLease(registry, owner(1))
        registry.publish(opened.id, owner(1), task(opened))
        registry.claim(opened.id, "client-1", true, binding())

        for (proof in listOf(null, "", "   ", "a\nb", "a\rb", "a\u0000b", "x".repeat(16_385))) {
            val result = registry.submit(
                opened.id, "client-1", "plan-1", "cfg-1", verified = true, proof = proof, caller = binding(),
            )
            assertTrue("expected bad params for $proof", result is LeaseSubmitResult.Rejected)
            val error = (result as LeaseSubmitResult.Rejected).error
            assertEquals(400, error.status)
            assertEquals("bad_params", error.code)
        }
        assertEquals(LeasePhase.WAITING, assertCheckActive(registry.check(opened.id, LeaseCaller.Owner(1))).phase)
        assertEquals(1, registry.size())
    }

    // ── 查询 / 关闭 / 失效 ────────────────────────────────────────────────

    @Test
    fun checkEnforcesCallerOwnership() {
        val clock = FakeClock(1_000)
        val registry = registry(clock)
        val opened = openLease(registry, owner(1))

        assertCheckRejected(registry.check(opened.id, LeaseCaller.Owner(2)))
        assertCheckRejected(registry.check(opened.id, LeaseCaller.ClaimBinding(binding(digest = "d9"))))
        assertCheckRejected(registry.check(opened.id, null))
        assertTrue(registry.check(opened.id, LeaseCaller.Owner(1)) is LeaseCheck.Active)
        assertTrue(registry.check(opened.id, LeaseCaller.ClaimBinding(binding())) is LeaseCheck.Active)
    }

    @Test
    fun checkRemovesLeasesWhenCredentialChanges() {
        val clock = FakeClock(1_000)
        val registry = registry(clock)
        val opened = openLease(registry, owner(1), binding(digest = "d1"))

        val rejected = registry.check(
            opened.id, LeaseCaller.Owner(1), currentBinding = binding(digest = "d2"),
        )
        assertTrue(rejected is LeaseCheck.Rejected)
        assertEquals(409, (rejected as LeaseCheck.Rejected).error.status)
        assertEquals("verification_account_changed", rejected.error.code)
        assertEquals(0, registry.size())
        assertTrue(registry.check(opened.id, LeaseCaller.Owner(1)) is LeaseCheck.Invalid)

        val fresh = openLease(registry, owner(1), binding(digest = "d2"))
        assertTrue(
            registry.check(fresh.id, LeaseCaller.Owner(1), currentBinding = binding(digest = "d2")) is
                LeaseCheck.Active,
        )
    }

    @Test
    fun invalidateAccountAndProvider() {
        val clock = FakeClock(1_000)
        val registry = registry(clock)
        openLease(registry, owner(1, account = "acct-1"), binding(account = "acct-1", digest = "d1"))
        openLease(registry, owner(2, account = "acct-2"), binding(account = "acct-2", digest = "d1"))

        assertEquals(
            0,
            registry.invalidateAccount("zcode", "acct-1", binding(account = "acct-1", digest = "d1")),
        )
        assertEquals(
            1,
            registry.invalidateAccount("zcode", "acct-1", binding(account = "acct-1", digest = "d2")),
        )
        assertEquals(1, registry.size())
        assertEquals(1, registry.invalidateProvider("zcode"))
        assertEquals(0, registry.size())
        assertEquals(0, registry.invalidateProvider("zcode"))
    }

    @Test
    fun expirePrunesAndCloseReportsTerminal() {
        val clock = FakeClock(1_000)
        val registry = registry(clock)
        val first = openLease(registry, owner(1), open = leaseOpen(ttlMs = 1_000))
        assertEquals(0, registry.expire())

        clock.advance(1_000)
        assertEquals(1, registry.expire())
        assertEquals(0, registry.size())

        val second = openLease(registry, owner(1), open = leaseOpen(ttlMs = 1_000))
        clock.advance(1_000)
        val expired = registry.close(second.id, owner(1))
        assertTrue(expired is LeaseCloseResult.NotClosed)
        assertEquals(LeaseTerminalState.EXPIRED, (expired as LeaseCloseResult.NotClosed).terminal)

        val missing = registry.close("missing", owner(1))
        assertTrue(missing is LeaseCloseResult.NotClosed)
        assertEquals(LeaseTerminalState.INVALID, (missing as LeaseCloseResult.NotClosed).terminal)

        val third = openLease(registry, owner(1))
        val denied = registry.close(third.id, owner(2))
        assertTrue(denied is LeaseCloseResult.Rejected)
        assertEquals(403, (denied as LeaseCloseResult.Rejected).error.status)
        assertTrue(registry.close(third.id, owner(1)) is LeaseCloseResult.Closed)
        assertEquals(0, registry.size())
    }

    @Test
    fun waitingTargetsDedupAndPushOrdering() {
        val clock = FakeClock(1_000)
        val registry = registry(clock)
        val zcodeOne = openLease(registry, owner(1))
        val zcodeTwo = openLease(registry, owner(2, account = "acct-2"), binding(account = "acct-2"))
        val otherProvider = openLease(
            registry,
            owner(3, provider = "p2"),
            binding(provider = "p2"),
        )
        registry.publish(zcodeOne.id, owner(1), task(zcodeOne))
        registry.publish(zcodeTwo.id, owner(2), task(zcodeTwo, account = "acct-2"))

        assertEquals(
            listOf(LeaseTarget("zcode", "acct-1"), LeaseTarget("zcode", "acct-2")),
            registry.waitingTargets(),
        )

        registry.publish(otherProvider.id, owner(3, provider = "p2"), task(otherProvider, provider = "p2"))
        assertEquals(3, registry.waitingTargets().size)

        registry.claim(zcodeOne.id, "client-1", true, binding())
        registry.submit(
            zcodeOne.id, "client-1", "plan-1", "cfg-1", verified = true, proof = "proof-1", caller = binding(),
        )
        assertTrue(registry.hasWaitingTasks())
        assertEquals(
            listOf(LeaseTarget("zcode", "acct-2"), LeaseTarget("p2", "acct-1")),
            registry.waitingTargets(),
        )
    }

    // ── 并发 ─────────────────────────────────────────────────────────────

    @Test
    fun concurrentOpenForSameAccountAllowsExactlyOne() {
        val clock = FakeClock(1_000)
        val registry = registry(clock)
        val start = CountDownLatch(1)
        val done = CountDownLatch(THREADS)
        val opened = AtomicInteger()
        val busy = AtomicInteger()
        val unexpected = AtomicInteger()
        val errors = ConcurrentLinkedQueue<String>()

        val threads = (1..THREADS).map { index ->
            Thread {
                try {
                    start.await()
                    val result = registry.open(leaseOpen(), owner(index.toLong()), binding())
                    when (result) {
                        is LeaseOpenResult.Opened -> opened.incrementAndGet()
                        is LeaseOpenResult.Rejected -> {
                            if (result.error.code == "verification_busy") busy.incrementAndGet()
                            else unexpected.incrementAndGet()
                        }
                    }
                } catch (error: Throwable) {
                    errors.add(error.toString())
                } finally {
                    done.countDown()
                }
            }
        }
        threads.forEach { it.start() }
        start.countDown()
        done.await()

        assertEquals(errors.toString(), 0, errors.size)
        assertEquals(1, opened.get())
        assertEquals(THREADS - 1, busy.get())
        assertEquals(0, unexpected.get())
        assertEquals(1, registry.size())
    }

    // ── 辅助 ─────────────────────────────────────────────────────────────

    private class FakeClock(var now: Long) {
        fun advance(ms: Long) {
            now += ms
        }
    }

    private data class Opened(val id: String, val expiresAt: Long, val remainingMs: Long)

    private fun registry(
        clock: FakeClock,
        maxPending: Int = WasmClaimLeaseRegistry.DEFAULT_MAX_PENDING,
    ): WasmClaimLeaseRegistry {
        var sequence = 0
        return WasmClaimLeaseRegistry(
            now = { clock.now },
            newRequestId = {
                sequence += 1
                "vclaim_" + sequence.toString().padStart(64, '0')
            },
            maxPending = maxPending,
        )
    }

    private fun openLease(
        registry: WasmClaimLeaseRegistry,
        owner: LeaseOwner,
        binding: LeaseBinding = binding(account = owner.account, provider = owner.provider),
        open: LeaseOpen = leaseOpen(),
    ): Opened {
        val result = registry.open(open, owner, binding)
        assertTrue("expected opened: $result", result is LeaseOpenResult.Opened)
        return (result as LeaseOpenResult.Opened).let {
            Opened(id = it.requestId, expiresAt = it.expiresAt, remainingMs = it.remainingMs)
        }
    }

    private fun binding(
        account: String = "acct-1",
        provider: String = "zcode",
        digest: String = "d1",
        identity: String? = null,
    ): LeaseBinding = LeaseBinding(
        provider = provider,
        account = account,
        identity = identity,
        credentialDigest = digest,
    )

    private fun owner(
        id: Long = 1L,
        account: String = "acct-1",
        provider: String = "zcode",
        identity: String? = null,
        deadlineMs: Long = 100_000L,
        active: Boolean = true,
        canceled: Boolean = false,
    ): LeaseOwner = LeaseOwner(
        id = id,
        provider = provider,
        account = account,
        identity = identity,
        deadlineMs = deadlineMs,
        active = active,
        canceled = canceled,
    )

    private fun leaseOpen(
        planId: String = "plan-1",
        configId: String = "cfg-1",
        ttlMs: Long = 20_000L,
        conversation: String = "conv-1",
        key: String = "claim",
        schema: Long = 1L,
    ): LeaseOpen = LeaseOpen(
        planId = planId,
        configId = configId,
        ttlMs = ttlMs,
        slot = LeaseSlot(conversation = conversation, key = key, schema = schema),
    )

    private fun task(
        opened: Opened,
        requestId: String = opened.id,
        provider: String = "zcode",
        account: String = "acct-1",
        planId: String = "plan-1",
        planName: String = "Plan 1",
        configId: String = "cfg-1",
        expiresAt: Long = opened.expiresAt,
        config: LeaseTaskConfig = LeaseTaskConfig(
            prefix = "p",
            sceneId = "s",
            region = "r",
            skipModelRequest = true,
        ),
    ): LeaseTaskRequest = LeaseTaskRequest(
        requestId = requestId,
        provider = provider,
        accountId = account,
        planId = planId,
        planName = planName,
        configId = configId,
        config = config,
        expiresAt = expiresAt,
    )

    private fun assertCheckActive(check: LeaseCheck): LeaseCheck.Active {
        assertTrue("expected active: $check", check is LeaseCheck.Active)
        return check as LeaseCheck.Active
    }

    private fun assertOpenRejected(expectedStatus: Int, expectedCode: String, result: LeaseOpenResult) {
        assertTrue("expected rejected: $result", result is LeaseOpenResult.Rejected)
        val error: LeaseError = (result as LeaseOpenResult.Rejected).error
        assertEquals(error.toString(), expectedStatus, error.status)
        assertEquals(error.toString(), expectedCode, error.code)
    }

    private fun assertPublishRejected(result: LeasePublishResult) {
        assertTrue("expected rejected: $result", result is LeasePublishResult.Rejected)
        val error = (result as LeasePublishResult.Rejected).error
        assertEquals(403, error.status)
        assertEquals("forbidden", error.code)
    }

    private fun assertSubmitRejected(result: LeaseSubmitResult) {
        assertTrue("expected rejected: $result", result is LeaseSubmitResult.Rejected)
        val error = (result as LeaseSubmitResult.Rejected).error
        assertEquals(403, error.status)
        assertEquals("forbidden", error.code)
    }

    private fun assertCheckRejected(result: LeaseCheck) {
        assertTrue("expected rejected: $result", result is LeaseCheck.Rejected)
        val error = (result as LeaseCheck.Rejected).error
        assertEquals(403, error.status)
        assertEquals("forbidden", error.code)
    }

    private companion object {
        const val THREADS = 8
    }
}
