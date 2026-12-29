package com.agent2api.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Upstream v3.7.6 `core/upstream/replay_guard.rs` unit test port
 * (`mod tests`, lines 311-414; all upstream tests are deterministic) plus
 * two Kotlin-adaptation tests (CallActive path, idempotent lease close).
 */
class ReplayGuardTest {

    private fun CallOpenResult.leaseOrFail(message: String): CallLease = when (this) {
        is CallOpenResult.Opened -> lease
        // JUnit4 `fail` is void (Unit), not Nothing; throw so the `when` keeps type CallLease.
        is CallOpenResult.Denied -> throw AssertionError("$message: $error")
    }

    private fun CallOpenResult.deniedOrFail(message: String): ReplayError = when (this) {
        is CallOpenResult.Denied -> error
        is CallOpenResult.Opened -> throw AssertionError("$message: unexpectedly opened")
    }

    /** Upstream `same_active_generation_can_re_freeze_after_permanent_block`（replay_guard.rs:312-326）。 */
    @Test
    fun sameActiveGenerationCanReFreezeAfterPermanentBlock() {
        val guard = ReplayGuard()
        val lease = guard.openCall().leaseOrFail("首次开启调用应成功")
        val prep = lease.preparation()

        assertNull(prep.freeze())
        prep.lockPermanentReplayBlock()
        // 同一活跃代次的后续阶段提交仍须放行
        assertNull(prep.freeze())

        // 租约结束后，旧引用被撤销且不允许再开启新调用
        lease.close()
        assertEquals(ReplayError.Revoked, prep.freeze())
        assertEquals(ReplayError.Blocked, guard.openCall().deniedOrFail("永久锁死后不得再开调用"))
    }

    /** Upstream `unfrozen_active_generation_is_still_rejected_under_permanent_block`（replay_guard.rs:329-337）。 */
    @Test
    fun unfrozenActiveGenerationIsStillRejectedUnderPermanentBlock() {
        val guard = ReplayGuard()
        val lease = guard.openCall().leaseOrFail("首次开启调用应成功")
        val prep = lease.preparation()

        prep.lockPermanentReplayBlock()
        assertEquals(ReplayError.Revoked, prep.freeze())
        lease.close()
    }

    /** Upstream `revoking_unsubmitted_rejection_locks_outer_replay_until_reconfirmed`（replay_guard.rs:340-352）。 */
    @Test
    fun revokingUnsubmittedRejectionLocksOuterReplayUntilReconfirmed() {
        val guard = ReplayGuard()
        val lease = guard.openCall().leaseOrFail("首次开启调用应成功")
        val prep = lease.preparation()

        assertNull(prep.freeze())
        prep.confirmUnsubmittedHttpRejection()
        // 同一次调用准备发起受限重发时先撤回旧确认；若后续中途失败未再确认，外层必须保持锁死
        prep.revokeUnsubmittedHttpRejection()
        lease.close()
        assertTrue(guard.blocked())
        assertEquals(ReplayError.Blocked, guard.openCall().deniedOrFail("撤回确认后必须保持锁死"))
    }

    /** Upstream `unsubmitted_connect_failure_releases_replay_guard_and_records_stage`（replay_guard.rs:355-368）。 */
    @Test
    fun unsubmittedConnectFailureReleasesReplayGuardAndRecordsStage() {
        val guard = ReplayGuard()
        val lease = guard.openCall().leaseOrFail("首次开启调用应成功")
        val prep = lease.preparation()

        assertNull(prep.freeze())
        prep.confirmUnsubmittedHttpRejectionWithStage("connect_failed")
        lease.close()

        assertFalse(guard.blocked())
        assertEquals("connect_failed", guard.lastUnsubmittedStage())
        assertNull(guard.blockDetail())
        assertTrue(guard.openCall() is CallOpenResult.Opened)
    }

    /** Upstream `submitted_response_read_failure_keeps_replay_blocked_with_stage_and_basis`（replay_guard.rs:371-390）。 */
    @Test
    fun submittedResponseReadFailureKeepsReplayBlockedWithStageAndBasis() {
        val guard = ReplayGuard()
        val lease = guard.openCall().leaseOrFail("首次开启调用应成功")
        val prep = lease.preparation()

        assertNull(prep.freeze())
        prep.lockPermanentReplayBlockWithDetail(
            "upstream_response",
            "上游已返回 HTTP 200，无法确认是否已受理或扣费",
        )
        prep.noteResponseReadFailure()
        lease.close()

        assertTrue(guard.blocked())
        assertEquals(ReplayError.Blocked, guard.openCall().deniedOrFail("已提交后必须永久锁死"))
        val detail = guard.blockDetail() ?: error("应记录失败阶段和禁止重放依据")
        assertEquals("response_read", detail.stage)
        assertTrue(detail.basis.contains("读取响应阶段"))
        assertTrue(guard.blockedReason().contains("读取上游响应"))
    }

    /** Upstream `open_call_clears_previous_unsubmitted_stage_and_preserves_first_block_detail`（replay_guard.rs:393-414）。 */
    @Test
    fun openCallClearsPreviousUnsubmittedStageAndPreservesFirstBlockDetail() {
        val guard = ReplayGuard()
        val first = guard.openCall().leaseOrFail("首次开启调用应成功")
        val firstPrep = first.preparation()
        assertNull(firstPrep.freeze())
        firstPrep.confirmUnsubmittedHttpRejectionWithStage("connect_failed")
        first.close()
        assertEquals("connect_failed", guard.lastUnsubmittedStage())

        val second = guard.openCall().leaseOrFail("未提交失败后应允许开启第二轮")
        assertNull("新尝试开启后不得残留上轮阶段", guard.lastUnsubmittedStage())
        val secondPrep = second.preparation()
        assertNull(secondPrep.freeze())
        secondPrep.lockPermanentReplayBlockWithDetail("stream_started", "已输出流")
        secondPrep.noteResponseReadFailure()
        secondPrep.lockPermanentReplayBlockWithDetail("response_read", "不应覆盖首因")
        second.close()

        val detail = guard.blockDetail() ?: error("应保留首个永久锁死依据")
        assertEquals("stream_started", detail.stage)
        assertEquals("已输出流", detail.basis)
    }

    /** Kotlin 适配：上游 `open_call` 的 CallActive 分支（replay_guard.rs:123-125）在上游单测未覆盖，补测。 */
    @Test
    fun secondOpenCallWhileLeaseActiveIsCallActive() {
        val guard = ReplayGuard()
        val first = guard.openCall().leaseOrFail("首次开启调用应成功")
        assertEquals(ReplayError.CallActive, guard.openCall().deniedOrFail("同请求只准一个活动调用"))
        // `snapshotGeneration` is `internal`: visible because the Gradle test compilation
        // is associated with main (as already relied on by UpstreamRetryPolicyTest.parseRustF64
        // and VisionCompatTest.visionRustTrim).
        assertEquals(1L, guard.snapshotGeneration())
        first.close()
        assertTrue(guard.openCall() is CallOpenResult.Opened)
        assertEquals(2L, guard.snapshotGeneration())
    }

    /** Kotlin 适配：`AutoCloseable.close()` 无 Rust `close(self)` 的单次消耗语义，重复 close 必须幂等无害。 */
    @Test
    fun closingLeaseTwiceIsIdempotent() {
        val guard = ReplayGuard()
        val lease = guard.openCall().leaseOrFail("首次开启调用应成功")
        lease.close()
        lease.close()
        assertFalse(guard.blocked())
        assertTrue(guard.openCall() is CallOpenResult.Opened)
    }

    /** Kotlin 适配：`blocked_error`（replay_guard.rs:11-14）与 `stage_label`（replay_guard.rs:33-46）标签映射。 */
    @Test
    fun blockedErrorAndStageLabelsMatchUpstream() {
        val error = replayBlockedError()
        assertEquals(409, error.status)
        assertEquals("本次请求已禁止重放，未开启新的对话调用", error.message)
        assertEquals("request_replay_blocked", error.code)
        assertEquals("invalid_request_error", error.errorType)

        assertEquals("发起请求前", stageLabel("pre_connect"))
        assertEquals("建立上游连接", stageLabel("connect_failed"))
        assertEquals("上游 HTTP 拒收", stageLabel("http_rejected"))
        assertEquals("等待上游响应头超时", stageLabel("headers_timeout"))
        assertEquals("发送请求或等待响应", stageLabel("send_or_response_uncertain"))
        assertEquals("已收到上游响应", stageLabel("upstream_response"))
        assertEquals("读取上游响应", stageLabel("response_read"))
        assertEquals("流式输出已开始", stageLabel("stream_started"))
        assertEquals("重放保护异常", stageLabel("lock_poisoned"))
        assertEquals("提交阶段", stageLabel("anything_else"))
    }
}
