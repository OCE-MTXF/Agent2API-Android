package com.agent2api.service.checkin.runtime

import com.agent2api.core.StopReason
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [CheckinBatchRuntime] 的确定性测试：不访问 Android、不发网络、不真的等 45 秒。
 *
 * - 时间边界用 [FakeClock]：runner 在「执行」时推进假时钟，预算判断点在两个账号之间；
 * - 并发/叫停用 [CompletableDeferred] 闸门 + 注入的 [CoroutineScope]；
 * - 历史台账用 [InMemoryCheckinHistoryStore]，另测「并发追加不丢行」与「只留 20 条」。
 */
class CheckinBatchRuntimeTest {

    // ── 排序 ──────────────────────────────────────────────────

    @Test
    fun manualBatchOrdersUnfinishedThenNonInteractiveThenCaptcha() = runTest {
        val runner = RecordingRunner { account, _ -> successRow(account) }
        val runtime = newRuntime(runner)
        val accounts = listOf(
            account("done", checkedInToday = true),
            account("captcha"),
            account("interactive", provider = "interactive"),
            account("plain"),
        )

        val outcome = runtime.runManualBatch(
            accounts,
            CheckinBatchPolicy(
                interactiveProviders = setOf("interactive"),
                deferCaptcha = { idOf(it) == "captcha" },
            ),
        )

        assertTrue(outcome is ManualBatchOutcome.Completed)
        assertEquals(
            listOf("plain", "captcha", "interactive", "done"),
            runner.order,
        )
    }

    // ── 45 秒预算 ─────────────────────────────────────────────

    @Test
    fun manualBatchStopsOpeningAccountsAfterDefault45Seconds() = runTest {
        val clock = FakeClock()
        val history = InMemoryCheckinHistoryStore()
        // 每个账号「跑」20 秒：第 4 个账号之前已经过了 60 秒 > 45 秒。
        val runner = RecordingRunner { account, _ ->
            clock.advance(20_000L)
            successRow(account)
        }
        val runtime = newRuntime(runner, history = history, clock = clock)

        val outcome = runtime.runManualBatch((1..4).map { account("a$it") })
        val summary = (outcome as ManualBatchOutcome.Completed).summary

        assertEquals(listOf("a1", "a2", "a3"), runner.order)
        assertEquals(3, summary.total)
        assertEquals(StopReason.DEADLINE, summary.stopped)
        assertEquals(1, summary.remaining)
        val json = summary.toJson()
        assertEquals("deadline", (json["stopped"] as JsonPrimitive).content)
        assertEquals("1", (json["remaining"] as JsonPrimitive).content)
        // 历史台账记这一轮的汇总，但（与上游一致）不记 stopped / remaining。
        val entry = history.list().single()
        assertNull(entry["stopped"])
        assertNull(entry["remaining"])
        assertEquals("3", (entry["total"] as JsonPrimitive).content)
    }

    @Test
    fun accountAlreadyRunningCompletesEvenWhenDeadlinePassesMidFlight() = runTest {
        val clock = FakeClock()
        val runner = RecordingRunner { account, _ ->
            clock.advance(60_000L)
            successRow(account)
        }
        val runtime = newRuntime(runner, clock = clock)

        val outcome = runtime.runManualBatch(listOf(account("slow")))
        val summary = (outcome as ManualBatchOutcome.Completed).summary

        // 检查只发生在两个账号之间；唯一一个账号跑完才算完，不算 stopped。
        assertEquals(1, summary.total)
        assertEquals(1, summary.succeeded)
        assertNull(summary.stopped)
        assertEquals(0, summary.remaining)
    }

    @Test
    fun zeroBudgetOpensNoAccountButStillReturnsSummaryAndRecordsHistory() = runTest {
        val history = InMemoryCheckinHistoryStore()
        val runner = RecordingRunner { account, _ -> successRow(account) }
        val runtime = newRuntime(runner, history = history)

        val outcome = runtime.runManualBatch(
            listOf(account("a"), account("b")),
            CheckinBatchPolicy(budgetMillis = 0L),
        )
        val summary = (outcome as ManualBatchOutcome.Completed).summary

        assertTrue(runner.order.isEmpty())
        assertEquals(0, summary.total)
        assertEquals(StopReason.DEADLINE, summary.stopped)
        assertEquals(2, summary.remaining)
        assertEquals(1, history.list().size)
    }

    @Test
    fun backgroundJobUsesThirtyMinuteCapInsteadOfManual45Seconds() = runTest {
        val clock = FakeClock()
        val scope = testScope()
        try {
            val runner = RecordingRunner { account, _ ->
                clock.advance(60_000L)
                successRow(account)
            }
            val runtime = newRuntime(runner, clock = clock, scope = scope)

            runtime.startManualJob(listOf(account("a"), account("b"), account("c")))
            awaitJobFinished(runtime)

            val result = runtime.manualJobStatus().result
            assertNotNull(result)
            val jobResult = result!!
            assertEquals("3", (jobResult["total"] as JsonPrimitive).content)
            assertNull(jobResult["stopped"])
        } finally {
            scope.cancel()
        }
    }

    // ── 叫停 ──────────────────────────────────────────────────

    @Test
    fun cancelBetweenAccountsKeepsPartialSummaryAndRecordsHistory() = runTest {
        val history = InMemoryCheckinHistoryStore()
        lateinit var runtime: CheckinBatchRuntime
        val runner = RecordingRunner { account, _ ->
            if (idOf(account) == "b") {
                assertTrue(runtime.cancelManualBatch())
            }
            successRow(account)
        }
        runtime = newRuntime(runner, history = history)

        val outcome = runtime.runManualBatch(
            listOf(account("a"), account("b"), account("c")),
        )
        val summary = (outcome as ManualBatchOutcome.Completed).summary

        assertEquals(listOf("a", "b"), runner.order)
        assertEquals(2, summary.total)
        assertEquals(StopReason.CANCELLED, summary.stopped)
        assertEquals(1, summary.remaining)
        assertEquals(1, history.list().size)
        assertFalse(runtime.isRunning())
        assertFalse(runtime.cancelManualBatch())
    }

    @Test
    fun cancelWithoutRunningBatchReturnsFalse() = runTest {
        val runtime = newRuntime(RecordingRunner { account, _ -> successRow(account) })
        assertFalse(runtime.cancelManualBatch())
        assertEquals(CheckinManualJobStatus.idle(), runtime.manualJobStatus())
    }

    @Test
    fun backgroundJobCancellationStopsBeforeNextAccount() = runTest {
        val scope = testScope()
        try {
            val starts = Channel<String>(Channel.UNLIMITED)
            val gates = mapOf(
                "a" to CompletableDeferred<Unit>(),
                "b" to CompletableDeferred<Unit>(),
            )
            val runner = RecordingRunner { account, _ ->
                val id = idOf(account)
                starts.send(id)
                gates.getValue(id).await()
                successRow(account)
            }
            val runtime = newRuntime(runner, scope = scope)

            runtime.startManualJob(listOf(account("a"), account("b")))
            assertEquals("a", starts.receive())
            assertTrue(runtime.isRunning())
            assertTrue(runtime.cancelManualBatch())
            gates.getValue("a").complete(Unit)
            awaitJobFinished(runtime)

            val status = runtime.manualJobStatus()
            assertFalse(status.running)
            assertEquals(1, status.done)
            assertEquals(2, status.total)
            val result = status.result
            assertNotNull(result)
            val jobResult = result!!
            assertEquals("cancelled", (jobResult["stopped"] as JsonPrimitive).content)
            assertEquals("1", (jobResult["remaining"] as JsonPrimitive).content)
            assertFalse(runtime.isRunning())
        } finally {
            scope.cancel()
        }
    }

    // ── 互斥 / 单账号 ─────────────────────────────────────────

    @Test
    fun secondManualBatchIsBusyAndClaimIsReleasedAfterFinish() = runTest {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val runner = RecordingRunner { account, _ ->
            started.complete(Unit)
            gate.await()
            successRow(account)
        }
        val runtime = newRuntime(runner)
        val accounts = listOf(account("a"), account("b"))

        val first = async(start = CoroutineStart.UNDISPATCHED) {
            runtime.runManualBatch(accounts)
        }
        started.await()
        assertTrue(runtime.isRunning())
        assertEquals(ManualBatchOutcome.Busy, runtime.runManualBatch(accounts))

        assertTrue(runtime.cancelManualBatch())
        gate.complete(Unit)
        val summary = (first.await() as ManualBatchOutcome.Completed).summary

        assertEquals(StopReason.CANCELLED, summary.stopped)
        assertEquals(1, summary.total)
        assertFalse(runtime.isRunning())
        assertFalse(runtime.cancelManualBatch())
    }

    @Test
    fun singleCheckinRunsWhileBatchIsRunningAndDoesNotRecordHistory() = runTest {
        val clock = FakeClock()
        val history = InMemoryCheckinHistoryStore()
        val batchGate = CompletableDeferred<Unit>()
        val batchStarted = CompletableDeferred<Unit>()
        val runner = RecordingRunner { account, context ->
            if (context.source == CheckinRunSource.MANUAL) {
                batchStarted.complete(Unit)
                batchGate.await()
            } else {
                // 单账号没有预算：跑再久也不该被 deadline 截断。
                clock.advance(10L * 60L * 1000L)
            }
            successRow(account)
        }
        val runtime = newRuntime(runner, history = history, clock = clock)

        val batch = async(start = CoroutineStart.UNDISPATCHED) {
            runtime.runManualBatch(listOf(account("batch-1"), account("batch-2")))
        }
        batchStarted.await()

        val single = runtime.runSingle(account("solo"))
        assertEquals(1, single.total)
        assertEquals(1, single.succeeded)
        assertNull(single.stopped)
        assertTrue(history.list().isEmpty())
        assertTrue(runtime.isRunning())

        batchGate.complete(Unit)
        batch.await()
        assertEquals(1, history.list().size)
    }

    @Test
    fun backgroundJobAndSyncBatchShareTheBusyClaim() = runTest {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val scope = testScope()
        try {
            val runner = RecordingRunner { account, _ ->
                started.complete(Unit)
                gate.await()
                successRow(account)
            }
            val runtime = newRuntime(runner, scope = scope)

            runtime.startManualJob(listOf(account("a")))
            started.await()
            assertEquals(
                ManualBatchOutcome.Busy,
                runtime.runManualBatch(listOf(account("b"))),
            )
            assertTrue(runtime.cancelManualBatch())
            gate.complete(Unit)
            awaitJobFinished(runtime)
            assertFalse(runtime.isRunning())

            // 释放后立刻可以再起一轮同步批量。
            val later = runtime.runManualBatch(listOf(account("c")))
            assertTrue(later is ManualBatchOutcome.Completed)
        } finally {
            scope.cancel()
        }
    }

    // ── 范围 / 汇总 ───────────────────────────────────────────

    @Test
    fun selectedIdsLimitTargetsAndAreReportedAsSkipped() = runTest {
        val history = InMemoryCheckinHistoryStore()
        val runner = RecordingRunner { account, _ -> successRow(account) }
        val runtime = newRuntime(runner, history = history)

        val outcome = runtime.runManualBatch(
            listOf(account("a"), account("b"), account("c")),
            selectedIds = listOf("a", "ghost"),
        )
        val summary = (outcome as ManualBatchOutcome.Completed).summary

        assertEquals(listOf("a"), runner.order)
        assertEquals(1, summary.total)
        assertEquals(1, summary.succeeded)
        assertEquals(1, summary.skipped)
        val entry = history.list().single()
        assertEquals("1", (entry["skipped"] as JsonPrimitive).content)
    }

    @Test
    fun summarySeparatesSucceededActiveAndFailures() = runTest {
        val runner = RecordingRunner { account, _ ->
            when (idOf(account)) {
                "claimed" -> successRow(account)
                "poke" -> activityRow(account, poke = true)
                "report" -> activityRow(account, report = true)
                "broken" -> failureRow(account, "上游 500")
                else -> error("unexpected account ${idOf(account)}")
            }
        }
        val runtime = newRuntime(runner)

        val outcome = runtime.runManualBatch(
            listOf(
                account("claimed"),
                account("poke"),
                account("report"),
                account("broken"),
            ),
        )
        val summary = (outcome as ManualBatchOutcome.Completed).summary

        assertEquals(4, summary.total)
        assertEquals(1, summary.succeeded)
        assertEquals(2, summary.active)
        assertEquals(1, summary.failedCount)
        assertTrue(summary.failed.single().contains("账号broken"))
        assertTrue(summary.failed.single().contains("上游 500"))
    }

    @Test
    fun deferredRowCountsInTotalButNotAsFailure() = runTest {
        val runner = RecordingRunner { account, _ ->
            if (idOf(account) == "deferred") {
                deferredRow(account)
            } else {
                successRow(account)
            }
        }
        val runtime = newRuntime(runner)

        val outcome = runtime.runManualBatch(listOf(account("deferred"), account("ok")))
        val summary = (outcome as ManualBatchOutcome.Completed).summary

        assertEquals(2, summary.total)
        assertEquals(0, summary.failedCount)
        assertEquals(1, summary.succeeded)
        assertEquals(2, summary.results.size)
    }

    // ── 历史台账 ─────────────────────────────────────────────

    @Test
    fun historyIsNewestFirstAndCappedAtTwenty() = runTest {
        val store = InMemoryCheckinHistoryStore()
        (0 until 25).forEach { index ->
            store.record(historyEntry("r$index", atMillis = 1_790_000_000_000L + index))
        }

        val entries = store.list()
        assertEquals(20, entries.size)
        assertEquals("r24", (entries.first()["reason"] as JsonPrimitive).content)
        assertEquals("r5", (entries.last()["reason"] as JsonPrimitive).content)
    }

    @Test
    fun concurrentHistoryAppendsDoNotLoseEntries() = runTest {
        val store = InMemoryCheckinHistoryStore()
        withContext(Dispatchers.Default) {
            coroutineScope {
                (0 until 20).map { index ->
                    async { store.record(historyEntry("r$index")) }
                }.awaitAll()
            }
        }
        assertEquals(20, store.list().size)
    }

    @Test
    fun historyFailureDoesNotFailTheBatch() = runTest {
        val store = object : CheckinHistoryStore {
            override suspend fun list(): List<JsonObject> = emptyList()

            override suspend fun record(entry: CheckinHistoryEntry) {
                error("disk full")
            }
        }
        val runtime = newRuntime(
            RecordingRunner { account, _ -> successRow(account) },
            history = store,
        )

        val outcome = runtime.runManualBatch(listOf(account("a")))

        assertTrue(outcome is ManualBatchOutcome.Completed)
        assertEquals(1, (outcome as ManualBatchOutcome.Completed).summary.succeeded)
    }

    @Test
    fun historyEntryUsesBeijingDateAndUpstreamFields() {
        // 2026-10-30T17:30:00Z = 北京时间 2026-10-31 01:30。
        val at = java.time.Instant.parse("2026-10-30T17:30:00Z").toEpochMilli()
        val summary = CheckinBatchSummary(
            results = emptyList(),
            succeeded = 2,
            active = 1,
            total = 3,
            skipped = 1,
            failed = listOf("账号a（boom）"),
            failedCount = 1,
        )

        val entry = CheckinHistoryEntry.from(summary, "手动签到", at).toJson()

        assertEquals("2026-10-31", (entry["date"] as JsonPrimitive).content)
        assertEquals("手动签到", (entry["reason"] as JsonPrimitive).content)
        assertEquals("2", (entry["succeeded"] as JsonPrimitive).content)
        assertEquals("1", (entry["active"] as JsonPrimitive).content)
        assertEquals("3", (entry["total"] as JsonPrimitive).content)
        assertEquals("1", (entry["skipped"] as JsonPrimitive).content)
        assertEquals("1", (entry["failedCount"] as JsonPrimitive).content)
        assertEquals(9, entry.size)
    }

    // ── 后台错误 / 生命周期 ──────────────────────────────────

    @Test
    fun backgroundJobMapsRunnerErrorToResultAndReleasesClaim() = runTest {
        val scope = testScope()
        try {
            val runner = RecordingRunner { _, _ ->
                throw CheckinRuntimeException("账号不存在", 404)
            }
            val runtime = newRuntime(runner, scope = scope)

            runtime.startManualJob(listOf(account("a")))
            awaitJobFinished(runtime)

            val status = runtime.manualJobStatus()
            assertFalse(status.running)
            val result = status.result
            assertNotNull(result)
            val jobResult = result!!
            assertEquals("账号不存在", (jobResult["error"] as JsonPrimitive).content)
            assertEquals("404", (jobResult["status"] as JsonPrimitive).content)
            assertFalse(runtime.isRunning())
            assertFalse(runtime.cancelManualBatch())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun backgroundJobUnexpectedFailureUsesAbnormalEndMessage() = runTest {
        val scope = testScope()
        try {
            val runner = RecordingRunner { _, _ -> error("boom") }
            val runtime = newRuntime(runner, scope = scope)

            runtime.startManualJob(listOf(account("a")))
            awaitJobFinished(runtime)

            val result = runtime.manualJobStatus().result
            assertNotNull(result)
            val jobResult = result!!
            assertEquals(
                CHECKIN_JOB_ABNORMAL_END_MESSAGE,
                (jobResult["error"] as JsonPrimitive).content,
            )
            assertNull(jobResult["status"])
            assertFalse(runtime.isRunning())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun backgroundJobCanStartAgainAfterCompletion() = runTest {
        val history = InMemoryCheckinHistoryStore()
        val scope = testScope()
        try {
            val runtime = newRuntime(
                RecordingRunner { account, _ -> successRow(account) },
                history = history,
                scope = scope,
            )

            runtime.startManualJob(listOf(account("a")))
            awaitJobFinished(runtime)
            assertFalse(runtime.manualJobStatus().running)

            runtime.startManualJob(listOf(account("b")))
            awaitJobFinished(runtime)
            assertFalse(runtime.manualJobStatus().running)
            assertEquals(2, history.list().size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun busyConstantsMatchUpstream() {
        assertEquals(400, CHECKIN_BUSY_STATUS)
        assertEquals("签到正在执行中，请稍候", CHECKIN_BUSY_MESSAGE)
        assertEquals(20, MAX_CHECKIN_HISTORY_ENTRIES)
        assertEquals(30L * 60L * 1000L, BACKGROUND_CHECKIN_JOB_CAP_MS)
    }

    // ── 夹具 ──────────────────────────────────────────────────

    private fun newRuntime(
        runner: CheckinAccountRunner,
        history: CheckinHistoryStore = InMemoryCheckinHistoryStore(),
        clock: CheckinBatchClock = FakeClock(),
        scope: CoroutineScope = testScope(),
    ): CheckinBatchRuntime = CheckinBatchRuntime(
        runner = runner,
        history = history,
        clock = clock,
        scope = scope,
    )

    private fun testScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private suspend fun awaitJobFinished(runtime: CheckinBatchRuntime) {
        repeat(10_000) {
            if (!runtime.manualJobStatus().running) return
            yield()
        }
        fail("后台签到任务没有在预期内结束")
    }

    private class FakeClock(
        private var currentMillis: Long = 1_790_000_000_000L,
    ) : CheckinBatchClock {
        private var currentNanos: Long = 0L

        override fun nowMillis(): Long = currentMillis

        override fun monotonicNanos(): Long = currentNanos

        fun advance(millis: Long) {
            currentMillis += millis
            currentNanos += millis * 1_000_000L
        }
    }

    private class RecordingRunner(
        private val behavior: suspend (JsonObject, CheckinRunContext) -> JsonObject,
    ) : CheckinAccountRunner {
        val order = mutableListOf<String>()

        override suspend fun run(account: JsonObject, context: CheckinRunContext): JsonObject {
            order += idOf(account)
            return behavior(account, context)
        }
    }

    private fun account(
        id: String,
        provider: String = "workbuddy",
        checkedInToday: Boolean? = null,
    ): JsonObject = buildJsonObject {
        put("id", id)
        put("name", "账号$id")
        put("provider", provider)
        if (checkedInToday != null) put("checkedInToday", checkedInToday)
    }

    private fun successRow(account: JsonObject): JsonObject = buildJsonObject {
        put("id", idOf(account))
        put("name", "账号${idOf(account)}")
        putJsonObject("claim") {
            put("success", true)
            put("outcome", "claimed")
        }
    }

    private fun failureRow(account: JsonObject, message: String): JsonObject = buildJsonObject {
        put("id", idOf(account))
        put("name", "账号${idOf(account)}")
        put("error", message)
    }

    private fun activityRow(
        account: JsonObject,
        poke: Boolean = false,
        report: Boolean = false,
    ): JsonObject = buildJsonObject {
        put("id", idOf(account))
        put("name", "账号${idOf(account)}")
        if (poke) putJsonObject("claim") { put("outcome", "inactive") }
        putJsonObject("activity") {
            if (poke) put("pokeSucceeded", true)
            if (report) {
                putJsonObject("report") {
                    put("succeeded", true)
                }
            }
        }
    }

    private fun deferredRow(account: JsonObject): JsonObject = buildJsonObject {
        put("id", idOf(account))
        put("name", "账号${idOf(account)}")
        put("deferred", true)
        putJsonObject("claim") {
            put("success", false)
            put("outcome", "inactive")
        }
    }

    private fun historyEntry(
        reason: String,
        atMillis: Long = 1_790_000_000_000L,
    ): CheckinHistoryEntry = CheckinHistoryEntry(
        atMillis = atMillis,
        date = "2026-10-30",
        reason = reason,
        succeeded = 1,
        active = 0,
        total = 1,
        skipped = 0,
        failed = emptyList(),
        failedCount = 0,
    )
}

private fun idOf(account: JsonObject): String =
    (account["id"] as JsonPrimitive).content
