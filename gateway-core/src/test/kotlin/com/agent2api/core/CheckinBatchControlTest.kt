package com.agent2api.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * 纯逻辑对照测试：每条断言对应上游 v3.7.6 batch.rs 的一个语义或一条 failure_of /
 * checked_in_today / prioritize_targets 口径。时钟用 FakeClock 注入，不真的睡 45 秒。
 */
class CheckinBatchControlTest {

    // ---------- 时间预算 / 叫停 / 步进 ----------

    @Test
    fun manualBatchBudgetIs45Seconds() {
        assertEquals(45_000L, MANUAL_BATCH_BUDGET_MS)
        assertEquals(45_000_000_000L, MANUAL_BATCH_BUDGET_MS * 1_000_000L)
    }

    @Test
    fun defaultControlNeverStopsAndSignsEveryTarget() = runTest {
        val control = BatchControl.default()

        assertFalse(control.hasDeadline)
        assertNull(control.stopReason())

        var calls = 0
        val run = stepThrough(targets(3), control) { account ->
            calls += 1
            successRow(account)
        }

        assertEquals(3, calls)
        assertNull(run.stopped)
        assertEquals(listOf("a0", "a1", "a2"), ids(run.rows))
        assertEquals(listOf("a0", "a1", "a2"), ids(run.done))
        assertTrue(run.remaining.isEmpty())
        assertEquals(listOf("a0", "a1", "a2"), ids(run.executed()))
        assertEquals(JsonObject(emptyMap()), run.stopFields())
    }

    @Test
    fun zeroBudgetStopsBeforeAnyAccount() = runTest {
        var calls = 0
        val run = stepThrough(targets(3), BatchControl.within(0)) { account ->
            calls += 1
            successRow(account)
        }

        assertEquals(0, calls)
        assertEquals(StopReason.DEADLINE, run.stopped)
        assertTrue(run.rows.isEmpty())
        assertTrue(run.done.isEmpty())
        assertEquals(listOf("a0", "a1", "a2"), ids(run.remaining))
        assertEquals(
            json("""{"stopped":"deadline","remaining":3}"""),
            run.stopFields(),
        )
    }

    @Test
    fun deadlineBoundaryIsMeasuredFromControlCreation() = runTest {
        val clock = MutableClock()
        val control = BatchControl.within(1_000, clock::now)

        assertTrue(control.hasDeadline)
        assertNull(control.stopReason())
        clock.advanceMillis(999)
        assertNull(control.stopReason())
        clock.advanceMillis(1)
        assertEquals(StopReason.DEADLINE, control.stopReason())

        // 重新起一轮（同一个 clock 已走到边界之后），预算从新控制项创建时起算。
        val fresh = BatchControl.within(60_000, clock::now)
        assertNull(fresh.stopReason())
        val run = stepThrough(targets(2), fresh) { successRow(it) }
        assertNull(run.stopped)
        assertEquals(2, run.rows.size)
    }

    @Test
    fun cancelStopsBeforeNextAccountAndKeepsInFlightRow() = runTest {
        val flag = CancelFlag()
        val control = BatchControl.within(60_000).cancellable(flag)
        var calls = 0

        // a0 执行期间叫停：a0 正常算完成，a1/a2 不再开。
        val run = stepThrough(targets(3), control) { account ->
            calls += 1
            if (account["id"].stringOrNull() == "a0") {
                flag.cancel()
            }
            successRow(account)
        }

        assertEquals(1, calls)
        assertEquals(StopReason.CANCELLED, run.stopped)
        assertEquals(listOf("a0"), ids(run.done))
        assertEquals(listOf("a0"), ids(run.rows))
        assertEquals(listOf("a1", "a2"), ids(run.remaining))
        assertEquals(listOf("a0"), ids(run.executed()))
        assertEquals(
            json("""{"stopped":"cancelled","remaining":2}"""),
            run.stopFields(),
        )
    }

    @Test
    fun cancelTakesPrecedenceOverExpiredDeadline() = runTest {
        val clock = MutableClock()
        val flag = CancelFlag()
        flag.cancel()
        val cancelled = BatchControl.within(0, clock::now).cancellable(flag)

        // 两者同时成立时先报 cancelled（与上游 stop_reason 的检查顺序一致）。
        assertEquals(StopReason.CANCELLED, cancelled.stopReason())
        assertEquals(StopReason.DEADLINE, BatchControl.within(0, clock::now).stopReason())

        var calls = 0
        val run = stepThrough(targets(2), cancelled) {
            calls += 1
            successRow(it)
        }
        assertEquals(0, calls)
        assertEquals(StopReason.CANCELLED, run.stopped)
        assertEquals(listOf("a0", "a1"), ids(run.remaining))
        assertEquals(
            json("""{"stopped":"cancelled","remaining":2}"""),
            run.stopFields(),
        )
    }

    @Test
    fun deadlineIsNeverCheckedInsideInFlightAccount() = runTest {
        val clock = MutableClock()
        val control = BatchControl.within(20, clock::now)
        var calls = 0

        // 预算在 a0 执行到一半时到点：不打断 a0，也不影响它计入结果；a1 之前才停。
        val run = stepThrough(targets(3), control) { account ->
            calls += 1
            delay(1)
            clock.advanceMillis(100)
            yield()
            successRow(account)
        }

        assertEquals(1, calls)
        assertEquals(StopReason.DEADLINE, run.stopped)
        assertEquals(listOf("a0"), ids(run.done))
        assertEquals(listOf("a0"), ids(run.rows))
        assertEquals(listOf("a1", "a2"), ids(run.remaining))
        assertEquals(
            json("""{"stopped":"deadline","remaining":2}"""),
            run.stopFields(),
        )
    }

    @Test
    fun cancelDuringLastAccountLeavesRunUnstopped() = runTest {
        val flag = CancelFlag()
        val control = BatchControl.within(60_000).cancellable(flag)

        // 上游只在「每开一个账号之前」看标志：最后一个执行期间叫停时已无可开的账号，
        // 所以整轮不算 stopped，也不带 stopped/remaining 字段。
        val run = stepThrough(targets(2), control) { account ->
            if (account["id"].stringOrNull() == "a1") {
                flag.cancel()
            }
            successRow(account)
        }

        assertTrue(flag.isCancelled())
        assertNull(run.stopped)
        assertEquals(listOf("a0", "a1"), ids(run.done))
        assertTrue(run.remaining.isEmpty())
        assertTrue(run.stopFields().isEmpty())
    }

    @Test
    fun emptyTargetBatchNeverStopsEvenWhenExpired() = runTest {
        // 上游在循环里才检查 stop_reason；空列表连一次检查都没有 -> stopped 为 None。
        val run = stepThrough(emptyList(), BatchControl.within(0)) { successRow(it) }

        assertNull(run.stopped)
        assertTrue(run.rows.isEmpty())
        assertTrue(run.done.isEmpty())
        assertTrue(run.remaining.isEmpty())
        assertTrue(run.stopFields().isEmpty())
    }

    @Test
    fun deferredRowsAreProcessedButExcludedFromExecuted() = runTest {
        val run = stepThrough(targets(3), BatchControl.default()) { account ->
            if (account["id"].stringOrNull() == "a1") {
                json("""{"id":"a1","deferred":true}""")
            } else {
                buildJsonObject { put("id", account.getValue("id")) }
            }
        }

        assertNull(run.stopped)
        assertTrue(run.remaining.isEmpty())
        assertEquals(listOf("a0", "a1", "a2"), ids(run.done))
        assertEquals(listOf("a0", "a1", "a2"), ids(run.rows))
        assertEquals(listOf("a0", "a2"), ids(run.executed()))
    }

    @Test
    fun withStopFieldsMergesOnlyWhenStopped() {
        val fields = BatchRun(
            stopped = StopReason.DEADLINE,
            remaining = targets(4),
        ).stopFields()
        assertEquals(
            json("""{"stopped":"deadline","remaining":4}"""),
            fields,
        )

        val base = json(
            """{"total":5,"results":[{"id":"a0"}],"stopped":"old","remaining":99}""",
        )
        val merged = withStopFields(base, fields)
        assertEquals(
            json(
                """{"total":5,"results":[{"id":"a0"}],"stopped":"deadline","remaining":4}""",
            ),
            merged,
        )

        val finishedFields = BatchRun(rows = listOf(successRow(targets(1).first()))).stopFields()
        assertTrue(finishedFields.isEmpty())
        val untouched = withStopFields(base, finishedFields)
        assertSame(base, untouched)
    }

    // ---------- 今天是否已签 / 批量排序 ----------

    @Test
    fun unfinishedFirstKeepsOrderAndLeavesInputUntouched() {
        val day = 86_400_000L
        val now = 1_800_000_000_000L
        val yesterday = now - day
        // 与上游 batch.rs「unfinished_accounts_go_first_and_keep_their_order」同一组数据。
        val targets = listOf(
            buildJsonObject {
                put("id", "done-today")
                put("checkinAt", now)
            },
            buildJsonObject { put("id", "never") },
            buildJsonObject {
                put("id", "done-yesterday")
                put("checkinAt", yesterday)
            },
            buildJsonObject {
                put("id", "done-today-2")
                put("checkedInToday", true)
            },
            buildJsonObject { put("id", "never-2") },
        )
        val before = ids(targets)

        val sorted = unfinishedFirst(targets, now)

        assertEquals(
            listOf(
                "never",
                "done-yesterday",
                "never-2",
                "done-today",
                "done-today-2",
            ),
            ids(sorted),
        )
        assertEquals(before, ids(targets))
        // 显式布尔优先于昨天的时间戳；false 会覆盖当天的时间戳。
        assertEquals(
            listOf("explicit-false", "explicit-true"),
            ids(
                unfinishedFirst(
                    listOf(
                        json(
                            """{"id":"explicit-true","checkedInToday":true,"checkinAt":$yesterday}""",
                        ),
                        json(
                            """{"id":"explicit-false","checkedInToday":false,"checkinAt":$now}""",
                        ),
                    ),
                    now,
                ),
            ),
        )
    }

    @Test
    fun checkedInTodayHonorsExplicitFlagAndTimestamp() {
        val now = 1_800_000_000_000L
        val yesterday = now - 86_400_000L
        val cases: List<Triple<String, JsonObject, Boolean>> = listOf(
            Triple("explicit true", json("""{"checkedInToday":true}"""), true),
            Triple(
                "explicit true wins over old timestamp",
                json("""{"checkedInToday":true,"checkinAt":$yesterday}"""),
                true,
            ),
            Triple(
                "explicit false wins over fresh timestamp",
                json("""{"checkedInToday":false,"checkinAt":$now}"""),
                false,
            ),
            Triple("fresh checkinAt", json("""{"checkinAt":$now}"""), true),
            Triple("old checkinAt", json("""{"checkinAt":$yesterday}"""), false),
            Triple("epoch zero", json("""{"checkinAt":0}"""), false),
            Triple("negative timestamp", json("""{"checkinAt":-5}"""), false),
            Triple("string timestamp", json("""{"checkinAt":"$now"}"""), false),
            Triple("fractional timestamp", json("""{"checkinAt":1.5}"""), false),
            Triple("non-bool flag falls back", json("""{"checkedInToday":"true"}"""), false),
            Triple(
                "non-bool flag with fresh timestamp",
                json("""{"checkedInToday":"true","checkinAt":$now}"""),
                true,
            ),
            Triple(
                "null flag falls back",
                json("""{"checkedInToday":null,"checkinAt":$now}"""),
                true,
            ),
            Triple("numeric flag falls back", json("""{"checkedInToday":1}"""), false),
            Triple("nothing recorded", json("""{}"""), false),
        )

        cases.forEach { (label, account, expected) ->
            assertEquals(label, expected, checkedInToday(account, now))
        }
    }

    @Test
    fun checkedInTodayUsesBeijingNaturalDay() {
        val beijingMidnight = Instant.parse("2026-12-26T16:00:00Z").toEpochMilli()
        val justAfterMidnight = beijingMidnight + 30 * 60 * 1000

        assertTrue(
            checkedInToday(
                json("""{"checkinAt":$beijingMidnight}"""),
                justAfterMidnight,
            ),
        )
        assertTrue(
            checkedInToday(
                json("""{"checkinAt":${beijingMidnight + 1}}"""),
                justAfterMidnight,
            ),
        )
        assertFalse(
            checkedInToday(
                json("""{"checkinAt":${beijingMidnight - 1}}"""),
                justAfterMidnight,
            ),
        )
        // 对前一天的「现在」来说，北京零点那一刻已不算今天。
        assertFalse(
            checkedInToday(
                json("""{"checkinAt":$beijingMidnight}"""),
                nowMillis = beijingMidnight - 1,
            ),
        )
    }

    @Test
    fun prioritizeTargetsOrdersUnfinishedThenAutomatedThenNoCaptcha() {
        val now = 1_800_000_000_000L
        val targets = listOf(
            json("""{"id":"rc-done","provider":"raccoon","checkinAt":$now}"""),
            json("""{"id":"rc-captcha-1","provider":"raccoon"}"""),
            json("""{"id":"wb-1","provider":"workbuddy"}"""),
            json("""{"id":"rc-normal-1","provider":"raccoon"}"""),
            json("""{"id":"wb-done","provider":"workbuddy","checkedInToday":true}"""),
            json("""{"id":"ca-1","provider":"codearts"}"""),
            json("""{"id":"rc-captcha-2","provider":"raccoon"}"""),
            json("""{"id":"rc-normal-2","provider":"raccoon"}"""),
        )
        val before = ids(targets)

        val sorted = prioritizeTargets(
            targets,
            interactiveProviders = listOf("raccoon", "zcode"),
            deferCaptcha = { account ->
                account["id"].stringOrNull()?.startsWith("rc-captcha-") == true
            },
            nowMillis = now,
        )

        // 1) 今天未签：wb-1 / ca-1 / rc-normal-1 / rc-normal-2 / rc-captcha-1 / rc-captcha-2；
        //    今天已签的 wb-done / rc-done 沉底。
        // 2) 未签组内先自动化（wb-1、ca-1），再交互式（raccoon）。
        // 3) raccoon 组内先无历史人机验证（normal），再已知要滑块（captcha），组内稳定。
        assertEquals(
            listOf(
                "wb-1",
                "ca-1",
                "rc-normal-1",
                "rc-normal-2",
                "rc-captcha-1",
                "rc-captcha-2",
                "wb-done",
                "rc-done",
            ),
            ids(sorted),
        )
        assertEquals(before, ids(targets))
    }

    @Test
    fun prioritizeTargetsMatchesProviderCaseInsensitivelyAndDefaultsToWorkbuddy() {
        val targets = listOf(
            json("""{"id":"work-default"}"""),
            json("""{"id":"rc-upper","provider":"raccoon"}"""),
            json("""{"id":"other","provider":"zcode"}"""),
            json("""{"id":"wb-upper","provider":"WorkBuddy"}"""),
            json("""{"id":"num-provider","provider":7}"""),
            json("""{"id":"rc-done","provider":"raccoon","checkedInToday":true}"""),
        )

        val sorted = prioritizeTargets(
            targets,
            interactiveProviders = listOf("RACCOON", "WorkBuddy"),
            deferCaptcha = { false },
        )

        // zcode 不在交互式名单里（本测试只列了 RACCOON / WorkBuddy）-> 排最前。
        // 缺省 provider、非字符串 provider 都按 workbuddy 兜底，视为交互式。
        assertEquals(
            listOf(
                "other",
                "work-default",
                "rc-upper",
                "wb-upper",
                "num-provider",
                "rc-done",
            ),
            ids(sorted),
        )
    }

    @Test
    fun prioritizeTargetsProviderMatchFoldsAsciiCaseOnly() {
        // 上游 bg/account 的 provider 比较是 eq_ignore_ascii_case：
        // 长 s（ſ）与 Kelvin 符号（K）不能被当成 ASCII 的 s / k。
        // 这里把这两个非 ASCII 字符放在目标账号的 provider 里：
        // Kotlin 的 equalsIgnoreCase 会把它们折叠成 s/k（从而误判为交互式），
        // 上游的 ASCII 折叠则必须把它们当作普通的不同字符。
        val targets = listOf(
            json("""{"id":"wb-kelvin","provider":"wor\u212Abuddy"}"""),
            json("""{"id":"ws-long-s","provider":"work\u017Fpace"}"""),
            json("""{"id":"other","provider":"zcode"}"""),
            json("""{"id":"wb-upper","provider":"WorkBuddy"}"""),
        )

        val sorted = prioritizeTargets(
            targets,
            interactiveProviders = listOf("workbuddy", "workspace"),
            deferCaptcha = { false },
        )

        // 交互式（需要人工验证的）提供商排在自动化提供商之后；
        // 只有 ASCII 大小写不同的 wb-upper 命中，带 ſ / K 的两个账号不命中。
        assertEquals(listOf("wb-kelvin", "ws-long-s", "other", "wb-upper"), ids(sorted))
    }

    // ---------- 进度 ----------

    @Test
    fun progressIsBegunBeforeFirstAccountAndAdvancesAfterEachRow() = runTest {
        val fresh = Progress()
        assertEquals(ProgressSnapshot(0, 0, 0), fresh.snapshot())

        val progress = Progress()
        val control = BatchControl.default().reporting(progress)
        val seen = ArrayList<ProgressSnapshot>()
        val run = stepThrough(targets(3), control) { account ->
            // step 执行时总数已记下，但当前账号还没计入 done。
            seen += progress.snapshot()
            successRow(account)
        }

        assertEquals(
            listOf(
                ProgressSnapshot(3, 0, 0),
                ProgressSnapshot(3, 1, 0),
                ProgressSnapshot(3, 2, 0),
            ),
            seen,
        )
        assertEquals(ProgressSnapshot(3, 3, 0), progress.snapshot())
        assertNull(run.stopped)
    }

    @Test
    fun progressCountsFailedRowsByFailureRules() = runTest {
        val progress = Progress()
        val control = BatchControl.default().reporting(progress)
        val run = stepThrough(targets(6), control) { account ->
            when (account["id"].stringOrNull()) {
                "a0" -> successRow(account)
                "a1" -> json("""{"id":"a1","error":"boom"}""")
                "a2" -> json(
                    """{"id":"a2","deferred":true,"claim":{"success":false,"outcome":"inactive","msg":"插件正在安装或更新，本次自动签到暂缓，等待重试"}}""",
                )
                "a3" -> json(
                    """{"id":"a3","claim":{"success":false,"msg":"没有可领取的签到活动"}}""",
                )
                "a4" -> json(
                    """{"id":"a4","claim":{"success":false,"msg":"未能领取今日奖励"}}""",
                )
                else -> json(
                    """{"id":"a5","error":"  ","claim":{"msg":"今日已签到"}}""",
                )
            }
        }

        assertEquals(ProgressSnapshot(6, 6, 2), progress.snapshot())
        assertEquals(
            listOf("a0", "a1", "a2", "a3", "a4", "a5"),
            ids(run.rows),
        )
        // 暂缓（a2）算「处理过」，但不算真的打出去；失败只有 a1、a4。
        assertEquals(
            listOf("a0", "a1", "a3", "a4", "a5"),
            ids(run.executed()),
        )
    }

    // ---------- failure_of ----------

    @Test
    fun failureOfReturnsNullForCompletedActivityAndPendingRows() {
        val nonFailures: List<Pair<String, String>> = listOf(
            "claim success" to """{"id":"a","claim":{"success":true}}""",
            "claim alreadyCompleted" to
                """{"id":"a","claim":{"alreadyCompleted":true}}""",
            "claim outcome claimed" to
                """{"id":"a","claim":{"outcome":"claimed"}}""",
            "claim outcome done" to
                """{"id":"a","claim":{"outcome":"done"}}""",
            "claim msg already checked in" to
                """{"id":"a","claim":{"msg":"今日已签到"}}""",
            "claim msg already collected" to
                """{"id":"a","claim":{"msg":"今日已领取"}}""",
            "activity report succeeded" to
                """{"id":"a","activity":{"report":{"succeeded":true}}}""",
            "activity webConversation succeeded" to
                """{"id":"a","claim":{"success":false},"activity":{"webConversation":{"succeeded":true}}}""",
            "pending outcome inactive" to
                """{"id":"a","claim":{"success":false,"outcome":"inactive","msg":"没有可领取的签到活动"}}""",
            "pending outcome ineligible" to
                """{"id":"a","claim":{"success":false,"outcome":"ineligible","msg":"暂无"}}""",
            "pending message" to
                """{"id":"a","claim":{"success":false,"msg":"暂未给该账号下发每日积分活动"}}""",
            "outcome inactive overrides success" to
                """{"id":"a","claim":{"success":true,"outcome":"inactive","msg":"等待重试"}}""",
            "blank claim error with claimed outcome" to
                """{"id":"a","claim":{"error":" ","outcome":"claimed"}}""",
            "blank row error with successful claim" to
                """{"id":"a","error":"  ","claim":{"success":true}}""",
            "blank claim error with positive message" to
                """{"id":"a","claim":{"error":"","msg":"今日已签到"}}""",
            "both activity flags succeeded" to
                """{"id":"a","activity":{"report":{"succeeded":true},"webConversation":{"succeeded":true}}}""",
        )

        nonFailures.forEach { (label, raw) ->
            assertNull(label, failureOf(json(raw)))
        }
    }

    @Test
    fun failureOfTreatsPendingMessagesAsNonFailures() {
        val pendingMessages = listOf(
            "没有可领取的签到活动",
            "未下发每日积分活动",
            "暂未给该账号下发每日积分活动",
            "暂无可领取活动",
            "等待重试",
        )

        pendingMessages.forEach { message ->
            assertNull(
                message,
                failureOf(
                    json(
                        """{"id":"a","claim":{"success":false,"outcome":null,"msg":"$message"}}""",
                    ),
                ),
            )
        }
    }

    @Test
    fun failureOfBuildsNameAndMessage() {
        val cases: List<Pair<String, String>> = listOf(
            """{"id":"a1","name":"alice","error":"  network down  "}""" to
                "alice（network down）",
            """{"id":"a1","name":"  ","error":"boom"}""" to "a1（boom）",
            """{"id":"a1","claim":{"error":" token expired "}}""" to
                "a1（token expired）",
            """{"id":"a1","claim":{"msg":" 未完成 "}}""" to "a1（未完成）",
            """{"id":"  ","name":" "}""" to "未知账号（签到未完成）",
            """{"claim":null}""" to "未知账号（签到未完成）",
            """{"id":"a1","claim":{"msg":"已领取失败"}}""" to
                "a1（已领取失败）",
            """{"id":"a1","claim":{"msg":"可能已签到"}}""" to
                "a1（可能已签到）",
            """{"id":"a1","error":"boom","activity":{"report":{"succeeded":true}}}""" to
                "a1（boom）",
            """{"id":"a1","name":"alice","error":"  ","claim":{"msg":"未完成"}}""" to
                "alice（未完成）",
        )

        cases.forEach { (raw, expected) ->
            assertEquals(expected, failureOf(json(raw)))
        }
    }

    @Test
    fun failureOfHonorsOutcomePrecedence() {
        assertNull(
            failureOf(
                json(
                    """{"id":"a","claim":{"success":true,"msg":"今日已签到","outcome":"claimed"}}""",
                ),
            ),
        )
        // success=true 也压不过结构化的 failed outcome；失败原因仍取 claim.msg 原文。
        assertEquals(
            "a（今日已签到）",
            failureOf(
                json(
                    """{"id":"a","claim":{"success":true,"msg":"今日已签到","outcome":"failed"}}""",
                ),
            ),
        )
        // outcome=failed 时，即使文案是等待重试也不算中性未领取，而是失败。
        assertEquals(
            "a（等待重试）",
            failureOf(
                json(
                    """{"id":"a","claim":{"success":false,"outcome":"failed","msg":"等待重试"}}""",
                ),
            ),
        )
        assertEquals(
            "a（今日已签到）",
            failureOf(
                json(
                    """{"id":"a","claim":{"success":false,"outcome":"failed","msg":"今日已签到"}}""",
                ),
            ),
        )
    }

    // ---------- 标志与控制项 ----------

    @Test
    fun cancelFlagIdentityAndIndependence() {
        val first = CancelFlag()
        val second = CancelFlag()
        val shared = first

        assertFalse(first.isCancelled())
        assertFalse(second.isCancelled())
        assertTrue(first.isSame(shared))
        assertFalse(first.isSame(second))

        first.cancel()
        assertTrue(first.isCancelled())
        assertTrue(shared.isCancelled())
        assertFalse(second.isCancelled())
    }

    @Test
    fun controlCopiesKeepDeadlineCancellationAndProgress() = runTest {
        val clock = MutableClock()
        val flag = CancelFlag()
        val progress = Progress()
        val base = BatchControl.within(1_000, clock::now)

        assertTrue(base.hasDeadline)
        val cancellable = base.cancellable(flag).reporting(progress)
        assertTrue(cancellable.hasDeadline)
        assertNull(cancellable.stopReason())

        flag.cancel()
        assertEquals(StopReason.CANCELLED, cancellable.stopReason())
        // 副本不共享标志：原控制项不受影响。
        assertNull(base.stopReason())

        val reportingOnly = base.reporting(Progress())
        assertTrue(reportingOnly.hasDeadline)
        assertNull(reportingOnly.stopReason())
        clock.advanceMillis(1_000)
        assertEquals(StopReason.DEADLINE, base.stopReason())
        assertEquals(StopReason.DEADLINE, reportingOnly.stopReason())
        // 预算和叫停都成立时仍是 cancelled 优先。
        assertEquals(StopReason.CANCELLED, cancellable.stopReason())

        val run = stepThrough(targets(2), cancellable) { successRow(it) }
        assertTrue(run.rows.isEmpty())
        // 与上游一样 begin(total) 在第一次检查之前，所以总数已经记下、done/failed 为 0。
        assertEquals(ProgressSnapshot(2, 0, 0), progress.snapshot())
    }

    // ---------- helpers ----------

    private class MutableClock(var nowNanos: Long = 1_000_000_000L) {
        fun now(): Long = nowNanos

        fun advanceMillis(millis: Long) {
            nowNanos += millis * 1_000_000L
        }
    }

    private fun json(raw: String): JsonObject =
        Json.parseToJsonElement(raw.trimIndent()) as JsonObject

    private fun JsonElement?.stringOrNull(): String? =
        (this as? kotlinx.serialization.json.JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content

    private fun ids(accounts: List<JsonObject>): List<String?> =
        accounts.map { it["id"].stringOrNull() }

    private fun targets(count: Int): List<JsonObject> =
        (0 until count).map { index ->
            buildJsonObject { put("id", "a$index") }
        }

    private fun successRow(account: JsonObject): JsonObject =
        buildJsonObject {
            put("id", account.getValue("id"))
            putJsonObject("claim") { put("success", true) }
        }
}
