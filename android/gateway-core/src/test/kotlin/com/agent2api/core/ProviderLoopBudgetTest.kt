package com.agent2api.core

import com.agent2api.provider.UpstreamErrorClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ProviderLoopBudget] / [RetryBudget] / 退避建议的单元测试。
 *
 * 移植自上游 `provider_loop/retry_tests.rs`、`provider_loop/tests.rs` 中与预算 /
 * 建议相关的用例（源码行号见各用例注释），并补充规则覆盖、零重发锁定、等待
 * 预算扩量/封顶、饱和运算、U16 边界等纯逻辑边界。
 * 上游的编排级用例（真实上游打点、遥测 attempts_detail、413 只发一次、
 * 凭证刷新 / 提示词降级 / 取消等）依赖 send 循环与 HTTP，不属于本纯模块，
 * 见报告 deferred 清单。
 */
class ProviderLoopBudgetTest {

    /** 构造一条只带预算覆盖字段的完整 [ErrorRule]（其余必填字段用中性值）。 */
    private fun rule(resends: Long? = null, intervalSeconds: Long? = null): ErrorRule = ErrorRule(
        id = "test-rule",
        name = "test-rule",
        kind = ErrorKind.TRANSIENT,
        action = ErrorAction.RETRY_THEN_SWITCH,
        resends = resends,
        intervalSeconds = intervalSeconds,
        cooldown = CooldownMode.NONE,
        fallbackSeconds = 0L,
        fallbackCapSeconds = 0L,
        scope = CooldownScope.AUTO,
    )

    // ── 上游 retry_tests.rs:238-334 ─────────────────────────────

    /** 上游 `successful_response_does_not_spend_retry_budget`：成功响应不扣预算。 */
    @Test
    fun successfulResponseDoesNotSpendRetryBudget() {
        val budget = RetryBudget.new(3)
        // 纯模型没有「发送」动作：没有调用 takeRetryFor 即等价于一次成功。
        assertEquals(3, budget.remaining)
        assertEquals(0, budget.used())
        assertEquals(0, budget.usedCount)
        assertEquals(3, budget.remainingFor(ErrorDecision()))
        assertEquals(3, budget.remaining)
    }

    /** 上游 `a_transient_failure_can_retry_and_then_succeed`：一次重发后剩余 2。 */
    @Test
    fun aTransientFailureCanRetryAndThenSucceed() {
        val policy = ErrorPolicySnapshot(ErrorSettings(intervalSeconds = 0L))
        val budget = RetryBudget.new(3, policy)
        val decision = policy.settings.decision()
        val advice = ProviderLoopBudget.transientRetryAdvice(503, budget.remainingFor(decision), RetrySettings(intervalSeconds = 0L))
        assertNotNull(advice)

        assertTrue(budget.takeRetryFor(decision, 0L))
        assertEquals(2, budget.remaining)
        assertEquals(1, budget.used())
        assertEquals(0L, budget.waitUsedMs)
        // 第一次重发后已经成功：不再扣第二次。
        assertEquals(2, budget.remaining)
    }

    /**
     * 上游 `retry_limit_is_initial_send_plus_budget_and_is_shared_across_calls`：
     * 预算 2 = 首发 1 次 + 原地重发 2 次（共 3 次发送），整份请求共用，重置不会发生。
     */
    @Test
    fun retryLimitIsInitialSendPlusBudgetAndIsSharedAcrossCalls() {
        val budget = RetryBudget.new(2)
        val decision = ErrorDecision()
        assertTrue(budget.takeRetryFor(decision, 5_000L))
        assertTrue(budget.takeRetryFor(decision, 5_000L))
        assertEquals(0, budget.remaining)
        assertEquals(2, budget.used())
        assertEquals(0, budget.remainingFor(decision))

        // 第三次扣减失败：等价于「第二个调用只发了首发（第 4 次 hit），之后不再重发」。
        assertFalse(budget.takeRetryFor(decision, 5_000L))
        assertEquals(0, budget.remaining)
        assertEquals(2, budget.used())
        assertEquals(2, budget.usedCount)
    }

    /** 上游 `zero_retry_budget_still_allows_one_initial_request`：0 预算只挡重发，不挡首发。 */
    @Test
    fun zeroRetryBudgetStillAllowsOneInitialRequest() {
        // 预算对象本身不参与首发判定：new(0) 后首发照发（调用方编排），重发一律拒绝。
        val budget = RetryBudget.new(0)
        assertEquals(0, budget.total)
        assertEquals(0, budget.remaining)
        assertEquals(0, budget.used())
        assertEquals(0, budget.limitFor(ErrorDecision()))
        assertEquals(0, budget.remainingFor(ErrorDecision()))
        assertFalse(budget.canWaitFor(ErrorDecision(), 0L))
        assertFalse(budget.takeRetryFor(ErrorDecision(), 0L))
        // 拒绝时不产生任何状态变化（首发 still allowed）。
        assertEquals(0, budget.remaining)
        assertEquals(0, budget.used())
        assertEquals(0L, budget.waitUsedMs)
    }

    /** 上游 `deterministic_and_account_errors_are_not_resent_in_place`：401/404/413/429 不原地重发。 */
    @Test
    fun deterministicAndAccountErrorsAreNotResentInPlace() {
        val cases: List<Pair<Int, UpstreamErrorClass>> = listOf(
            401 to UpstreamErrorClass.TokenExpired(),
            404 to UpstreamErrorClass.Fatal(404),
            413 to UpstreamErrorClass.Fatal(413),
            429 to UpstreamErrorClass.QuotaLimited(),
        )
        for ((status, errorClass) in cases) {
            assertNull("HTTP $status 不应给瞬时重试建议", ProviderLoopBudget.transientRetryAdvice(status, 3))
            assertNull("HTTP $status 不应给兜底重试建议", ProviderLoopBudget.fallbackRetryAdvice(errorClass, 3, status))
            val budget = RetryBudget.new(3)
            // 没有建议 ⇒ 编排层不会 takeRetryFor，预算保持 3。
            assertEquals(3, budget.remaining)
            assertEquals(0, budget.used())
        }
    }

    /** 上游 `every_retry_advice_stops_when_the_budget_is_exhausted`：remaining=0 时三档建议全 None。 */
    @Test
    fun everyRetryAdviceStopsWhenTheBudgetIsExhausted() {
        for (status in listOf(400, 408, 409, 500, 502, 503, 504)) {
            assertNull("瞬时档 remaining=0：$status", ProviderLoopBudget.transientRetryAdvice(status, 0))
            assertNull(
                "兜底档 remaining=0：$status",
                ProviderLoopBudget.fallbackRetryAdvice(UpstreamErrorClass.Fatal(status), 0, status),
            )
            assertNull("传输档 remaining=0", ProviderLoopBudget.transportRetryAdvice("上游连接失败", 0))
            // 对照：预算还有 1 次时，瞬时状态码仍能拿到建议。
            if (status in ProviderLoopBudget.TRANSIENT_RETRY_STATUSES) {
                assertNotNull(ProviderLoopBudget.transientRetryAdvice(status, 1))
            }
        }
    }

    // ── 上游 provider_loop/tests.rs:251-330 ─────────────────────

    /** 上游 `a_payload_size_rejection_gets_no_in_place_retry`：413 不进原地重发。 */
    @Test
    fun payloadSizeRejectionGetsNoInPlaceRetry() {
        assertTrue(413 in ProviderLoopBudget.PAYLOAD_SIZE_REJECTION_STATUSES)
        assertNull(ProviderLoopBudget.fallbackRetryAdvice(UpstreamErrorClass.Fatal(413), 3, 413))
        assertFalse(413 in ProviderLoopBudget.TRANSIENT_RETRY_STATUSES)
        assertNull(ProviderLoopBudget.transientRetryAdvice(413, 3))
    }

    /** 上游 `other_fatal_statuses_still_get_the_fallback_resend`：400/409 仍走兜底。 */
    @Test
    fun otherFatalStatusesStillGetTheFallbackResend() {
        for (status in listOf(400, 409)) {
            val advice = ProviderLoopBudget.fallbackRetryAdvice(UpstreamErrorClass.Fatal(status), 3, status)
            assertNotNull("HTTP $status 的语义由上游决定，兜底重发不该变", advice)
            assertEquals(5_000L, advice!!.delayMs)
            assertEquals("上游错误（HTTP $status），换账号前先原地重发", advice.reason)
            assertNull(ProviderLoopBudget.transientRetryAdvice(status, 3))
        }
        assertFalse(413 in ProviderLoopBudget.TRANSIENT_RETRY_STATUSES)
    }

    /** 上游 `a_deterministic_404_skips_the_in_place_resend`：404 不原地重发，400 仍可；排除只看显式 status。 */
    @Test
    fun aDeterministic404SkipsTheInPlaceResend() {
        assertTrue(404 in ProviderLoopBudget.DETERMINISTIC_NOT_FOUND_STATUSES)
        val notFound = UpstreamErrorClass.Fatal(404, message = "上游返回 404: {\"code\":null,\"message\":\"Invalid model.\"}")
        assertNull(ProviderLoopBudget.fallbackRetryAdvice(notFound, 3, 404))

        val badRequest = UpstreamErrorClass.Fatal(400, message = "上游返回 400: whatever")
        val advice = ProviderLoopBudget.fallbackRetryAdvice(badRequest, 3, 400)
        assertNotNull(advice)
        assertEquals("上游错误（HTTP 400），换账号前先原地重发", advice!!.reason)

        // 上游按「变体 + 显式 status 参数」判定，不看变体自带的 status 字段：
        assertNotNull(ProviderLoopBudget.fallbackRetryAdvice(UpstreamErrorClass.Fatal(404), 3, 400))
        assertNull(ProviderLoopBudget.fallbackRetryAdvice(UpstreamErrorClass.Fatal(400), 3, 404))
    }

    // ── 补充的纯逻辑边界 ─────────────────────────────────────────

    @Test
    fun transientAdviceOnlyForTransientStatusesWhileBudgetRemains() {
        for (status in listOf(408, 500, 502, 503, 504)) {
            val advice = ProviderLoopBudget.transientRetryAdvice(status, 3)
            assertNotNull("HTTP $status 应给瞬时退避建议", advice)
            assertEquals(5_000L, advice!!.delayMs)
            assertEquals("上游瞬时错误（HTTP $status）", advice.reason)
        }
        for (status in listOf(400, 401, 402, 403, 409, 413, 429)) {
            assertNull("HTTP $status 不属于瞬时档", ProviderLoopBudget.transientRetryAdvice(status, 3))
        }
        assertNull(ProviderLoopBudget.transientRetryAdvice(503, -1))
        val custom = ProviderLoopBudget.transientRetryAdvice(503, 3, RetrySettings(intervalSeconds = 7L))
        assertEquals(7_000L, custom!!.delayMs)
    }

    @Test
    fun fallbackAdviceOnlyForOtherFatalStatuses() {
        assertNull(ProviderLoopBudget.fallbackRetryAdvice(UpstreamErrorClass.QuotaLimited(), 3, 429))
        assertNull(ProviderLoopBudget.fallbackRetryAdvice(UpstreamErrorClass.TokenExpired(), 3, 401))
        assertNull(ProviderLoopBudget.fallbackRetryAdvice(UpstreamErrorClass.ContentBlocked(), 3, 400))
        // 变体相同但显式 status 不同：TokenExpired 永远是 None；Fatal(401) 不是确定性排除码，仍给建议。
        assertNull(ProviderLoopBudget.fallbackRetryAdvice(UpstreamErrorClass.TokenExpired(), 3, 400))
        assertNotNull(ProviderLoopBudget.fallbackRetryAdvice(UpstreamErrorClass.Fatal(401), 3, 401))

        assertNotNull(ProviderLoopBudget.fallbackRetryAdvice(UpstreamErrorClass.Fatal(500), 3, 500))
        assertNull(ProviderLoopBudget.fallbackRetryAdvice(UpstreamErrorClass.Fatal(500), 0, 500))
        assertNull(ProviderLoopBudget.fallbackRetryAdvice(UpstreamErrorClass.Fatal(500), -1, 500))

        val custom = ProviderLoopBudget.fallbackRetryAdvice(
            UpstreamErrorClass.Fatal(502), 3, 502, RetrySettings(intervalSeconds = 9L),
        )
        assertEquals(9_000L, custom!!.delayMs)
        assertEquals(5_000L, ProviderLoopBudget.fallbackRetryAdvice(UpstreamErrorClass.Fatal(502), 3, 502, RetrySettings.DEFAULT)!!.delayMs)
    }

    @Test
    fun transportAdvicePassesErrorReasonThrough() {
        val advice = ProviderLoopBudget.transportRetryAdvice("连接超时（等待响应头 30 秒）", 3)
        assertNotNull(advice)
        assertEquals(5_000L, advice!!.delayMs)
        assertEquals("连接超时（等待响应头 30 秒）", advice.reason)
        assertNull(ProviderLoopBudget.transportRetryAdvice("上游连接失败", 0))
        assertNull(ProviderLoopBudget.transportRetryAdvice("上游连接失败", -1))
        assertEquals(
            11_000L,
            ProviderLoopBudget.transportRetryAdvice("x", 1, RetrySettings(intervalSeconds = 11L))!!.delayMs,
        )
    }

    /** 上游 `direct_switch_status`：只认 U16 范围内的状态码，默认只命中 402。 */
    @Test
    fun directSwitchStatusHonorsNoRetryCodesAndU16Range() {
        assertTrue(ProviderLoopBudget.directSwitchStatus(402L))
        for (code in listOf(401L, 403L, 404L, 408L, 429L, 500L, 503L, 0L, 65535L)) {
            assertFalse("默认名单只有 402，$code 不应命中", ProviderLoopBudget.directSwitchStatus(code))
        }
        for (outOfRange in listOf(-1L, 65536L, 70000L, Long.MIN_VALUE, Long.MAX_VALUE)) {
            assertFalse("越界状态码 $outOfRange 按不在名单处理", ProviderLoopBudget.directSwitchStatus(outOfRange))
        }
        val custom = RetrySettings(noRetryCodes = setOf(402, 403))
        assertTrue(ProviderLoopBudget.directSwitchStatus(403L, custom))
        assertFalse(ProviderLoopBudget.directSwitchStatus(401L, custom))
        assertFalse(ProviderLoopBudget.directSwitchStatus(402L, RetrySettings(noRetryCodes = emptySet())))
    }

    @Test
    fun retrySettingsDefaultsAndDerivations() {
        val defaults = RetrySettings.DEFAULT
        assertEquals(3, defaults.count)
        assertEquals(32, defaults.accountSwitchCount)
        assertEquals(5L, defaults.intervalSeconds)
        assertEquals(5_000L, defaults.delayMs())
        assertEquals(3, defaults.resendBudget())
        assertEquals(32, defaults.switchBudget())
        assertTrue(defaults.noRetry(402))
        assertFalse(defaults.noRetry(429))

        val negative = RetrySettings(count = -1, accountSwitchCount = -5, intervalSeconds = -2)
        assertEquals(0, negative.resendBudget())
        assertEquals(0, negative.switchBudget())
        assertEquals(0L, negative.delayMs())
        assertEquals(3, ProviderLoopBudget.DEFAULT_RETRY_COUNT)
        assertEquals(32, ProviderLoopBudget.DEFAULT_RETRY_SWITCH_COUNT)
        assertEquals(5L, ProviderLoopBudget.DEFAULT_RETRY_INTERVAL_SECONDS)
        assertEquals(30L, ProviderLoopBudget.DEFAULT_WAIT_BUDGET_SECONDS)
        assertEquals(402, ProviderLoopBudget.DEFAULT_NO_RETRY_STATUS)
        assertEquals(3, ProviderLoopBudget.MAX_ROTATE_EXIT_RETRIES)
    }

    /** 上游 `retry_log_line`：`⚠️ {原因}；{n} 秒后重试（第 {i}/{N} 次）`，毫秒整除 1000 截断。 */
    @Test
    fun retryLogLineMatchesUpstreamFormat() {
        assertEquals(
            "⚠️ 上游瞬时错误（HTTP 503）；5 秒后重试（第 1/3 次）",
            ProviderLoopBudget.retryLogLine("上游瞬时错误（HTTP 503）", 5_000L, 1, 3),
        )
        assertEquals(
            "⚠️ 上游错误（HTTP 400），换账号前先原地重发；5 秒后重试（第 2/3 次）",
            ProviderLoopBudget.retryLogLine("上游错误（HTTP 400），换账号前先原地重发", 5_999L, 2, 3),
        )
        assertEquals("⚠️ x；0 秒后重试（第 0/3 次）", ProviderLoopBudget.retryLogLine("x", 0L, 0, 3))
        assertEquals("⚠️ y；2 秒后重试（第 1/3 次）", ProviderLoopBudget.retryLogLine("y", 2_500L, 1, 3))
    }

    @Test
    fun switchBudgetExhaustsAndNeverGoesNegative() {
        val budget = SwitchBudget(2)
        assertEquals(2, budget.total)
        assertEquals(2, budget.switchesLeft)
        assertTrue(budget.take())
        assertEquals(1, budget.switchesLeft)
        assertTrue(budget.take())
        assertEquals(0, budget.switchesLeft)
        assertFalse(budget.take())
        assertEquals(0, budget.switchesLeft)
        assertFalse(budget.take())
        assertEquals(0, budget.switchesLeft)

        val zero = SwitchBudget(0)
        assertFalse(zero.take())
        assertEquals(0, zero.switchesLeft)

        val partial = SwitchBudget(total = 3, switchesLeft = 1)
        assertTrue(partial.take())
        assertFalse(partial.take())
        assertEquals(0, partial.switchesLeft)
        assertEquals(3, partial.total)

        assertEquals(
            "⚠️ 换账号次数已用尽（最多 2 个），不再顺延，返回本次错误",
            ProviderLoopBudget.switchExhaustedMessage(2),
        )
    }

    @Test
    fun takeSwitchPureFunctionBoundaries() {
        val denied = ProviderLoopBudget.takeSwitch(0, 7)
        assertFalse(denied.allowed)
        assertEquals(0, denied.switchesLeft)

        val allowed = ProviderLoopBudget.takeSwitch(5, 7)
        assertTrue(allowed.allowed)
        assertEquals(4, allowed.switchesLeft)

        // u64 语义下负数不存在；防御性按 0 处理（不允许且不变负）。
        val negative = ProviderLoopBudget.takeSwitch(-1, 7)
        assertFalse(negative.allowed)
        assertEquals(0, negative.switchesLeft)
    }

    /** 规则覆盖 `resends` 时上限用规则值；低于/高于全局基线都生效；0 关闭；负值防御归 0。 */
    @Test
    fun ruleResendsOverrideGlobalTotal() {
        val policy = ErrorPolicySnapshot(ErrorSettings())
        val budget = RetryBudget.new(3, policy)

        val big = policy.settings.decision(rule(resends = 5L, intervalSeconds = 10L))
        assertEquals(10_000L, big.intervalMs)
        assertEquals(5, budget.limitFor(big))
        assertEquals(5, budget.remainingFor(big))
        // 规则覆盖任一字段 ⇒ 生效等待预算 max(30_000, min(5×10_000, 300_000)) = 50_000。
        assertEquals(50_000L, budget.effectiveWaitBudgetFor(big))

        repeat(5) { assertTrue(budget.takeRetryFor(big, 10_000L)) }
        assertEquals(5, budget.used())
        assertEquals(0, budget.remainingFor(big))
        assertEquals(0, budget.remaining) // 全局基线 3 - 5 饱和到 0
        assertEquals(50_000L, budget.waitUsedMs)
        assertEquals(0L, budget.waitRemainingMs) // 基线 30_000 - 50_000 饱和到 0
        assertFalse(budget.takeRetryFor(big, 0L))
        assertEquals(5, budget.used())

        val second = RetryBudget.new(3, policy)
        val one = ErrorSettings().decision(rule(resends = 1L))
        assertEquals(1, second.limitFor(one))
        assertTrue(second.takeRetryFor(one, 5_000L))
        assertEquals(0, second.remainingFor(one))
        assertFalse(second.takeRetryFor(one, 5_000L))
        assertEquals(1, second.used())
        assertEquals(2, second.remaining)

        val zero = ErrorSettings().decision(rule(resends = 0L))
        assertEquals(0, second.limitFor(zero))
        assertEquals(0, second.remainingFor(zero))
        // 覆盖了次数 ⇒ 走扩量分支：needed = 0×5_000 = 0 ⇒ max(30_000, 0) = 30_000；但次数 0 仍拒绝。
        assertEquals(30_000L, second.effectiveWaitBudgetFor(zero))
        assertFalse(second.canWaitFor(zero, 0L))

        assertEquals(0, second.limitFor(ErrorSettings().decision(rule(resends = -3L))))
    }

    /** 零重发锁定（`zero_resends`）：规则覆盖与等待预算全部压回 0，状态不可变。 */
    @Test
    fun zeroResendsLocksOutRuleOverridesAndWaitBudget() {
        val policy = ErrorPolicySnapshot(ErrorSettings(waitBudgetSeconds = 30L))
        val budget = RetryBudget.zeroResends(policy)
        val decision = policy.settings.decision(rule(resends = 5L, intervalSeconds = 10L))

        assertTrue(budget.zeroLocked)
        assertEquals(0, budget.total)
        assertEquals(0, budget.remaining)
        assertEquals(0, budget.used())
        assertEquals(0L, budget.waitBudgetMs)
        assertEquals(0L, budget.waitUsedMs)
        assertEquals(0L, budget.waitRemainingMs)
        assertEquals(policy, budget.policy)

        assertEquals(0, budget.limitFor(decision))
        assertEquals(0, budget.remainingFor(decision))
        assertEquals(0L, budget.effectiveWaitBudgetFor(decision))
        assertFalse(budget.canWaitFor(decision, 0L))
        assertFalse(budget.takeRetryFor(decision, 0L))
        assertFalse(budget.takeRetry(0L))
        assertFalse(budget.canWait(0L))
        assertEquals(0, budget.used())
        assertEquals(0L, budget.waitUsedMs)
        assertEquals(0L, budget.waitRemainingMs)
    }

    /** 规则覆盖扩量等待预算：max(基线, min(limit×interval, 300 秒)) 的边界与封顶。 */
    @Test
    fun ruleOverrideExpandsWaitBudgetUpToCap() {
        val policy30 = ErrorPolicySnapshot(ErrorSettings(waitBudgetSeconds = 30L))
        val budget30 = RetryBudget.new(3, policy30)

        // a) 只覆盖次数：needed = 3×5s = 15s < 基线 30s ⇒ 保持 30s。
        val onlyResends = policy30.settings.decision(rule(resends = 3L))
        assertEquals(5_000L, onlyResends.intervalMs)
        assertEquals(30_000L, budget30.effectiveWaitBudgetFor(onlyResends))

        // b) 覆盖 10 次 × 5s = 50s ⇒ 扩到 50s。
        val tenTimes = policy30.settings.decision(rule(resends = 10L, intervalSeconds = 5L))
        assertEquals(50_000L, budget30.effectiveWaitBudgetFor(tenTimes))

        // c) 只覆盖间隔 300s（次数用基线 3）：3×300s = 900s ⇒ 封顶 300s。
        val longInterval = policy30.settings.decision(rule(intervalSeconds = 300L))
        assertEquals(300_000L, longInterval.intervalMs)
        assertEquals(3, budget30.limitFor(longInterval))
        assertEquals(300_000L, budget30.effectiveWaitBudgetFor(longInterval))

        // d) 次数与间隔都覆盖、乘积超上限 ⇒ 封顶 300s。
        val bothMax = policy30.settings.decision(rule(resends = 10L, intervalSeconds = 300L))
        assertEquals(300_000L, budget30.effectiveWaitBudgetFor(bothMax))

        // e) 基线本身 300s：无规则覆盖保持 300s；规则扩量小于基线不缩水。
        val policy300 = ErrorPolicySnapshot(ErrorSettings(waitBudgetSeconds = 300L))
        val budget300 = RetryBudget.new(3, policy300)
        assertEquals(300_000L, budget300.effectiveWaitBudgetFor(policy300.settings.decision()))
        assertEquals(300_000L, budget300.effectiveWaitBudgetFor(policy300.settings.decision(rule(resends = 3L))))

        // f) 基线 0：规则覆盖仍可扩量到 needed（10s）。
        val policy0 = ErrorPolicySnapshot(ErrorSettings(waitBudgetSeconds = 0L))
        val budget0 = RetryBudget.new(3, policy0)
        val rule0 = policy0.settings.decision(rule(resends = 2L, intervalSeconds = 5L))
        assertEquals(10_000L, budget0.effectiveWaitBudgetFor(rule0))

        // g) 乘积饱和（intervalMs = Long.MAX_VALUE）也不溢出：封顶 300s。
        val saturated = ErrorDecision(rule(resends = 3L), intervalMs = Long.MAX_VALUE)
        assertEquals(300_000L, budget30.effectiveWaitBudgetFor(saturated))

        // h) 无规则覆盖（rule = null 或规则两个字段都空）⇒ 用基线 30s。
        assertEquals(30_000L, budget30.effectiveWaitBudgetFor(ErrorDecision()))
        assertEquals(30_000L, budget30.effectiveWaitBudgetFor(policy30.settings.decision(rule())))
    }

    /**
     * `takeRetryFor` 的等待记账：判定用「生效等待预算」（可被规则扩量），
     * `waitRemainingMs` 仍按基线 `waitBudgetMs` 计算。
     */
    @Test
    fun waitAccountingUsesEffectiveBudgetWhileBaseRemainingStays() {
        val policy = ErrorPolicySnapshot(ErrorSettings(waitBudgetSeconds = 6L))
        val budget = RetryBudget.new(3, policy)
        val decision = policy.settings.decision(rule(resends = 2L, intervalSeconds = 5L))
        assertEquals(5_000L, decision.intervalMs)
        // 生效预算 max(6_000, min(2×5_000, 300_000)) = 10_000；基线仍 6_000。
        assertEquals(10_000L, budget.effectiveWaitBudgetFor(decision))
        assertEquals(6_000L, budget.waitBudgetMs)

        assertTrue(budget.takeRetryFor(decision, 5_000L))
        assertEquals(1, budget.used())
        assertEquals(5_000L, budget.waitUsedMs)
        assertEquals(1_000L, budget.waitRemainingMs) // 6_000 - 5_000
        assertEquals(2, budget.remaining) // 全局基线 3 - 1

        // 5_000 + 5_000 = 10_000 <= 生效预算 10_000（等号允许）⇒ 可再扣一次。
        assertTrue(budget.canWaitFor(decision, 5_000L))
        assertTrue(budget.takeRetryFor(decision, 5_000L))
        assertEquals(2, budget.used())
        assertEquals(10_000L, budget.waitUsedMs)
        assertEquals(0L, budget.waitRemainingMs) // 6_000 - 10_000 饱和到 0
        assertEquals(1, budget.remaining)

        // 规则次数 2 已用完：即使 delay=0 也拒绝，且状态不变。
        assertFalse(budget.canWaitFor(decision, 0L))
        assertFalse(budget.takeRetryFor(decision, 0L))
        assertEquals(2, budget.used())
        assertEquals(10_000L, budget.waitUsedMs)
        assertEquals(0L, budget.waitRemainingMs)
    }

    /** 等待预算耗尽后：更长等待被拒且状态不变；恰好用完允许；delay=0 只看次数是否还有。 */
    @Test
    fun waitBudgetExhaustionRejectsLongerDelayButAllowsZeroDelayWhileCountRemains() {
        val policy = ErrorPolicySnapshot(ErrorSettings(waitBudgetSeconds = 30L))
        val budget = RetryBudget.new(3, policy)
        val decision = ErrorDecision()
        assertEquals(30_000L, budget.effectiveWaitBudgetFor(decision))

        assertTrue(budget.takeRetryFor(decision, 20_000L))
        assertEquals(1, budget.used())
        assertEquals(20_000L, budget.waitUsedMs)
        assertEquals(10_000L, budget.waitRemainingMs)
        assertEquals(2, budget.remaining)

        // 20_000 + 20_000 = 40_000 > 30_000 ⇒ 拒绝，状态不变。
        assertFalse(budget.canWaitFor(decision, 20_000L))
        assertFalse(budget.takeRetryFor(decision, 20_000L))
        assertEquals(1, budget.used())
        assertEquals(20_000L, budget.waitUsedMs)
        assertEquals(10_000L, budget.waitRemainingMs)
        assertEquals(2, budget.remaining)

        // 恰好用完基线：30_000 <= 30_000。
        assertTrue(budget.canWaitFor(decision, 10_000L))
        assertTrue(budget.takeRetryFor(decision, 10_000L))
        assertEquals(2, budget.used())
        assertEquals(30_000L, budget.waitUsedMs)
        assertEquals(0L, budget.waitRemainingMs)
        assertEquals(1, budget.remaining)

        assertFalse(budget.canWaitFor(decision, 1L))
        // delay = 0：30_000 + 0 <= 30_000 且次数还剩 1 ⇒ 仍允许（上游行为）。
        assertTrue(budget.canWaitFor(decision, 0L))
        assertTrue(budget.takeRetryFor(decision, 0L))
        assertEquals(3, budget.used())
        assertEquals(0, budget.remaining)
        assertFalse(budget.canWaitFor(decision, 0L))

        // 巨大延时不得溢出放行：saturatingAdd(0, Long.MAX_VALUE) > 30_000。
        val fresh = RetryBudget.new(1, policy)
        assertFalse(fresh.canWaitFor(ErrorDecision(), Long.MAX_VALUE))
        assertFalse(fresh.takeRetryFor(ErrorDecision(), Long.MAX_VALUE))
        assertEquals(0, fresh.used())
    }

    /** 旧版兼容面 `takeRetry` / `canWait`：按全局 `remaining` 与基线 `waitRemainingMs`。 */
    @Test
    fun legacyTakeRetryUsesBaseRemainingAndWaitRemaining() {
        val budget = RetryBudget.new(2)
        assertTrue(budget.canWait(30_000L)) // 等号允许

        assertTrue(budget.takeRetry(20_000L))
        assertEquals(1, budget.remaining)
        assertEquals(1, budget.used())
        assertEquals(20_000L, budget.waitUsedMs)
        assertEquals(10_000L, budget.waitRemainingMs)

        assertFalse(budget.canWait(10_001L))
        assertFalse(budget.takeRetry(10_001L))
        assertEquals(1, budget.remaining)
        assertEquals(1, budget.used())
        assertEquals(10_000L, budget.waitRemainingMs)

        assertTrue(budget.takeRetry(10_000L))
        assertEquals(0, budget.remaining)
        assertEquals(2, budget.used())
        assertEquals(30_000L, budget.waitUsedMs)
        assertEquals(0L, budget.waitRemainingMs)

        assertFalse(budget.canWait(0L)) // remaining == 0
        assertFalse(budget.takeRetry(0L))
        assertEquals(0, budget.remaining)
        assertEquals(2, budget.used())

        assertFalse(RetryBudget.new(1).takeRetry(30_001L))
    }

    @Test
    fun newAndFromSnapshotHonorPolicyTotals() {
        val policy = ErrorPolicySnapshot(
            ErrorSettings(resends = 5, switches = 9, intervalSeconds = 7L, waitBudgetSeconds = 12L),
        )
        val explicit = RetryBudget.new(2, policy)
        assertEquals(2, explicit.total) // 显式 total 不被 policy.settings.resends(5) 覆盖
        assertEquals(2, explicit.remaining)
        assertEquals(12_000L, explicit.waitBudgetMs)
        assertEquals(0L, explicit.waitUsedMs)
        assertEquals(12_000L, explicit.waitRemainingMs)
        assertEquals(0, explicit.used())
        assertFalse(explicit.zeroLocked)
        assertEquals("", explicit.model)
        assertEquals(policy, explicit.policy)
        val decision = policy.settings.decision()
        assertEquals(7_000L, decision.intervalMs)
        assertEquals(2, explicit.limitFor(decision))

        val fromSnapshot = RetryBudget.fromSnapshot(policy)
        assertEquals(5, fromSnapshot.total)
        assertEquals(5, fromSnapshot.remaining)
        assertEquals(12_000L, fromSnapshot.waitBudgetMs)
        assertEquals(5, fromSnapshot.limitFor(decision))
        assertEquals(5, fromSnapshot.remainingFor(decision))

        val zero = RetryBudget.fromSnapshot(ErrorPolicySnapshot(ErrorSettings(resends = 0, waitBudgetSeconds = 0L)))
        assertEquals(0, zero.total)
        assertEquals(0, zero.remaining)
        assertEquals(0L, zero.waitBudgetMs)
        assertEquals(0, zero.limitFor(ErrorDecision()))
        assertFalse(zero.canWaitFor(ErrorDecision(), 0L))

        // 等待基线为 0 但次数还有：delay = 0 仍可扣（0 + 0 <= 0）。
        val zeroWait = RetryBudget.fromSnapshot(ErrorPolicySnapshot(ErrorSettings(resends = 2, waitBudgetSeconds = 0L)))
        assertEquals(2, zeroWait.total)
        assertEquals(0L, zeroWait.waitBudgetMs)
        assertTrue(zeroWait.canWaitFor(ErrorDecision(), 0L))
        assertTrue(zeroWait.takeRetryFor(ErrorDecision(), 0L))
        assertEquals(1, zeroWait.remaining)
        assertFalse(zeroWait.canWaitFor(ErrorDecision(), 1L))
    }

    /** 原地重发预算与换号预算彼此独立；建议函数纯无副作用。 */
    @Test
    fun retryAndSwitchBudgetsAreIndependentAndAdviceIsPure() {
        val switchBudget = SwitchBudget(1)
        val retryBudget = RetryBudget.new(1)
        val decision = ErrorDecision()

        assertTrue(retryBudget.takeRetryFor(decision, 0L))
        assertEquals(1, switchBudget.switchesLeft) // 扣重发不动换号预算
        assertTrue(switchBudget.take())
        assertEquals(0, switchBudget.switchesLeft)
        assertEquals(1, retryBudget.used())
        assertFalse(switchBudget.take())
        assertFalse(retryBudget.takeRetryFor(decision, 0L))
        assertEquals(0, retryBudget.remaining)

        val usedBefore = retryBudget.used()
        val leftBefore = switchBudget.switchesLeft
        repeat(3) {
            ProviderLoopBudget.transientRetryAdvice(503, retryBudget.remainingFor(decision))
            ProviderLoopBudget.fallbackRetryAdvice(UpstreamErrorClass.Fatal(500), 1, 500)
            ProviderLoopBudget.transportRetryAdvice("上游连接失败", 1)
        }
        assertEquals(usedBefore, retryBudget.used())
        assertEquals(leftBefore, switchBudget.switchesLeft)
    }

    @Test
    fun saturatingHelpersClampAtLongMax() {
        assertEquals(3L, ProviderLoopBudget.saturatingAdd(1L, 2L))
        assertEquals(Long.MAX_VALUE, ProviderLoopBudget.saturatingAdd(Long.MAX_VALUE - 1L, 1L))
        assertEquals(Long.MAX_VALUE, ProviderLoopBudget.saturatingAdd(Long.MAX_VALUE, 1L))
        assertEquals(Long.MAX_VALUE, ProviderLoopBudget.saturatingAdd(Long.MAX_VALUE, Long.MAX_VALUE))
        assertEquals(Long.MAX_VALUE, ProviderLoopBudget.saturatingAdd(Long.MAX_VALUE, 0L))
        assertEquals(5L, ProviderLoopBudget.saturatingAdd(-1L, 5L))

        assertEquals(5L, ProviderLoopBudget.saturatingSubtract(10L, 5L))
        assertEquals(0L, ProviderLoopBudget.saturatingSubtract(5L, 10L))
        assertEquals(0L, ProviderLoopBudget.saturatingSubtract(5L, 5L))
        assertEquals(0L, ProviderLoopBudget.saturatingSubtract(0L, 1L))

        assertEquals(15L, ProviderLoopBudget.saturatingMultiply(3L, 5L))
        assertEquals(0L, ProviderLoopBudget.saturatingMultiply(0L, Long.MAX_VALUE))
        assertEquals(0L, ProviderLoopBudget.saturatingMultiply(Long.MAX_VALUE, 0L))
        assertEquals(0L, ProviderLoopBudget.saturatingMultiply(-3L, 5L))
        assertEquals(Long.MAX_VALUE, ProviderLoopBudget.saturatingMultiply(Long.MAX_VALUE, 2L))
        assertEquals(Long.MAX_VALUE, ProviderLoopBudget.saturatingMultiply(3L, Long.MAX_VALUE))
        assertEquals(Long.MAX_VALUE, ProviderLoopBudget.saturatingMultiply(Long.MAX_VALUE / 2L + 1L, 2L))
    }

    /** `ErrorDecision.interval_ms` 的来源：规则覆盖优先，否则全局基线，秒→毫秒可饱和。 */
    @Test
    fun errorDecisionIntervalComesFromRuleOrSettings() {
        val settings = ErrorSettings(intervalSeconds = 7L)
        assertEquals(7_000L, settings.intervalMsFor())
        assertEquals(7_000L, settings.intervalMsFor(rule()))
        assertEquals(10_000L, settings.intervalMsFor(rule(intervalSeconds = 10L)))
        assertEquals(0L, settings.intervalMsFor(rule(intervalSeconds = 0L)))

        val decision = settings.decision(rule(resends = 2L))
        assertEquals(2L, decision.rule?.resends)
        assertEquals(7_000L, decision.intervalMs)

        // 极端输入（正常校验上限 300 秒）：秒→毫秒饱和而不是回绕。
        assertEquals(Long.MAX_VALUE, settings.intervalMsFor(rule(intervalSeconds = Long.MAX_VALUE)))

        val defaults = ErrorSettings()
        assertEquals(3, defaults.resends)
        assertEquals(32, defaults.switches)
        assertEquals(5L, defaults.intervalSeconds)
        assertEquals(30L, defaults.waitBudgetSeconds)
        assertEquals(30_000L, defaults.waitBudgetMs())
        assertEquals(ErrorPolicySnapshot(), ErrorPolicySnapshot.DEFAULT)
        assertEquals(5_000L, defaults.decision().intervalMs)
    }
}