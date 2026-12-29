package com.agent2api.core.routing

import com.agent2api.core.CooldownMode
import com.agent2api.core.CooldownScope
import com.agent2api.core.ErrorAction
import com.agent2api.core.ErrorKind
import com.agent2api.core.RuleSource
import com.agent2api.core.UpstreamRotation
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `ContextFailover` 的纯对照测试：逐条对照上游 v3.7.6
 * `desktop-tauri/src-tauri/server/src/server/core/upstream/` 的 `error_policy_evidence.rs` /
 * `error_policy.rs` / `error_policy_finish.rs` / `error_policy_decision.rs` / `rotate.rs`
 * 以及 `tests/` 里的对应 `*.rs` 断言（见 `reports/context-failover-core.md`）。
 */
class ContextFailoverTest {

    // ---------------------------------------------------------------- helpers

    private fun body(raw: String): JsonObject = ContextFailover.parseBody(raw)!!

    private fun upstream(status: Int, rawBody: String, classMessage: String? = null): ContextFailover.Failure =
        ContextFailover.failureFromRawBody(status = status, rawBody = rawBody, classMessage = classMessage)

    private fun contextFailure(status: Int = 400, declared: Long? = 8192L): ContextFailover.Decision =
        ContextFailover.decide(
            failure = ContextFailover.Failure(
                status = status,
                body = body("""{"error":{"code":"context_length_exceeded","message":"This model's maximum context length is 8192 tokens."}}"""),
            ),
            declaredMaxInputTokens = declared,
        )

    // ---------------------------------------------------------------- candidateCodes

    @Test
    fun candidateCodesPreservesKeyThenContainerOrderAndDedupes() {
        val b = body(
            """{"code":"root_code","upstreamCode":"up_code","error":{"code":"err_code","providerCode":"prov_code","type":"err_type"},"detail":{"code":"detail_code","provider_code":"prov_code2"}}""",
        )
        assertEquals(
            listOf("prov_code", "prov_code2", "root_code", "err_code", "detail_code", "up_code", "err_type"),
            ContextFailover.candidateCodes(b),
        )
    }

    @Test
    fun candidateCodesDeduplicatesEqualStrings() {
        val b = body("""{"code":"same","error":{"code":"same","type":"same"}}""")
        assertEquals(listOf("same"), ContextFailover.candidateCodes(b))
    }

    @Test
    fun candidateCodesRejectsEmptyControlTooLongAndBooleans() {
        val control = "bad" + 1.toChar() + "code"
        val tooLong = "x".repeat(257)
        val ok256 = "y".repeat(256)
        // 控制字符无法作为合法 JSON 字符串字面量解析，这里直接构造对象
        val b = buildJsonObject {
            put("code", "")
            put("type", true)
            put("upstreamCode", control)
            put("providerCode", tooLong)
            put("provider_code", ok256)
        }
        assertEquals(listOf(ok256), ContextFailover.candidateCodes(b))
    }

    @Test
    fun candidateCodesConvertsIntegerCodesToText() {
        val b = body("""{"error":{"code":10008,"type":10008,"providerCode":2.5}}""")
        assertEquals(listOf("10008"), ContextFailover.candidateCodes(b))
    }

    @Test
    fun candidateCodesIgnoresNonObjectContainers() {
        val b = body("""{"error":"plain text","detail":["x"],"code":"top"}""")
        assertEquals(listOf("top"), ContextFailover.candidateCodes(b))
    }

    // ---------------------------------------------------------------- isContextLengthExceeded

    @Test
    fun status413AlwaysCountsAsContextLengthExceeded() {
        assertTrue(ContextFailover.isContextLengthExceeded(413, emptyList(), null, null))
        assertTrue(ContextFailover.isContextLengthExceeded(413, emptyList(), body("""{"error":"Request Entity Too Large"}"""), null))
    }

    @Test
    fun contextErrorCodeCountsRegardlessOfMessageAndCase() {
        assertTrue(ContextFailover.isContextLengthExceeded(400, listOf("context_length_exceeded"), null))
        assertTrue(ContextFailover.isContextLengthExceeded(422, listOf("CONTEXT_WINDOW_EXCEEDED"), null))
        assertTrue(ContextFailover.isContextLengthExceeded(500, listOf("prompt_too_long"), null))
        assertTrue(ContextFailover.isContextLengthExceeded(400, listOf("request_too_large", "other"), null))
    }

    @Test
    fun nestedErrorMessageMatchesPhrase() {
        val b = body("""{"error":{"message":"This model's maximum context length is 128000 tokens."}}""")
        assertTrue(ContextFailover.isContextLengthExceeded(400, emptyList(), b, null))
    }

    @Test
    fun classMessageContributesWhenBodyLacksMessage() {
        assertTrue(
            ContextFailover.isContextLengthExceeded(
                400, emptyList(), null, "prompt is too long: 200000 tokens > 128000 maximum",
            ),
        )
        // 空/纯空白消息不参与
        assertFalse(ContextFailover.isContextLengthExceeded(400, emptyList(), null, "   "))
    }

    @Test
    fun statusOutside400413422DoesNotMatchMessages() {
        val b = body("""{"message":"maximum context length exceeded"}""")
        assertFalse(ContextFailover.isContextLengthExceeded(500, emptyList(), b, null))
        assertFalse(ContextFailover.isContextLengthExceeded(429, emptyList(), b, null))
        assertTrue(ContextFailover.isContextLengthExceeded(422, emptyList(), b, null))
    }

    @Test
    fun genericTokenPhraseIsSuppressedByRateOrQuotaWording() {
        val rate = body("""{"error":{"message":"Too many tokens per minute, please slow down"}}""")
        assertFalse(ContextFailover.isContextLengthExceeded(400, emptyList(), rate, null))
        val daily = body("""{"message":"too many tokens per day"}""")
        assertFalse(ContextFailover.isContextLengthExceeded(400, emptyList(), daily, null))
        val plain = body("""{"message":"too many tokens for this request"}""")
        assertTrue(ContextFailover.isContextLengthExceeded(400, emptyList(), plain, null))
        val genericLimit = body("""{"message":"token limit exceeded"}""")
        assertTrue(ContextFailover.isContextLengthExceeded(400, emptyList(), genericLimit, null))
    }

    @Test
    fun specificPhraseStillMatchesEvenWithRateWording() {
        val b = body("""{"message":"rate limit note: maximum context length exceeded"}""")
        assertTrue(ContextFailover.isContextLengthExceeded(400, emptyList(), b, null))
    }

    @Test
    fun maxTokensExceededCodeNeedsContextWordingInMessage() {
        val ctx = body("""{"message":"context limit reached"}""")
        val out = body("""{"message":"max output tokens reached"}""")
        assertTrue(ContextFailover.isContextLengthExceeded(400, listOf("MAX_TOKENS_EXCEEDED"), ctx, null))
        assertFalse(ContextFailover.isContextLengthExceeded(400, listOf("max_tokens_exceeded"), out, null))
        assertFalse(ContextFailover.isContextLengthExceeded(502, listOf("max_tokens_exceeded"), ctx, null))
    }

    @Test
    fun chineseContextPhrasesMatch() {
        val b = body("""{"message":"输入长度超过最大上下文，请缩短提示词"}""")
        assertTrue(ContextFailover.isContextLengthExceeded(400, emptyList(), b, null))
        val short = body("""{"message":"请求格式错误"}""")
        assertFalse(ContextFailover.isContextLengthExceeded(400, emptyList(), short, null))
    }

    @Test
    fun ordinaryBadRequestIsNotContextLengthExceeded() {
        val b = body("""{"error":{"message":"Invalid schema for function 'foo'","type":"invalid_request_error"}}""")
        assertFalse(ContextFailover.isContextLengthExceeded(400, listOf("invalid_request_error"), b, null))
    }

    @Test
    fun messagePartsAreJoinedAndClassMessageAppendedOnlyOnce() {
        // 仅 classMessage 命中，且 body 的三处 message 各自不命中 → 仍为真
        val b = body("""{"message":"bad","error":{"message":"still bad"},"detail":{"message":"nope"}}""")
        assertTrue(ContextFailover.isContextLengthExceeded(400, emptyList(), b, "context length exceeded"))
    }

    // ---------------------------------------------------------------- hardStop

    @Test
    fun hardStopStatusAndCodes() {
        assertTrue(ContextFailover.isHardStop(499, emptyList()))
        assertTrue(ContextFailover.isHardStop(400, listOf("invalid_prompt")))
        assertTrue(ContextFailover.isHardStop(400, listOf("plugin_busy")))
        assertTrue(ContextFailover.isHardStop(400, listOf("foo_cleanup_unconfirmed")))
        assertTrue(ContextFailover.isHardStop(400, listOf("claude_session_abc")))
        assertFalse(ContextFailover.isHardStop(400, listOf("context_length_exceeded")))
        assertFalse(ContextFailover.isHardStop(413, emptyList()))
    }

    @Test
    fun hardStopCodeIsCheckedAcrossAllCandidateCodes() {
        assertTrue(ContextFailover.isHardStop(400, listOf("context_length_exceeded", "request_replay_blocked")))
    }

    // ---------------------------------------------------------------- decide: 触发改写

    @Test
    fun contextLengthExceededSwitchesProviderWithoutPenalizingOrigin() {
        val decision = contextFailure()
        assertTrue(decision.applicable)
        assertTrue(decision.contextLengthExceeded)
        assertTrue(decision.switches)
        assertTrue(decision.skipsProvider)
        assertEquals(ErrorAction.SWITCH_PROVIDER, decision.action)
        assertEquals(CooldownMode.NONE, decision.cooldown)
        assertEquals(CooldownScope.MODEL, decision.scope)
        assertEquals(ContextFailover.TELEMETRY_REASON, decision.reason)
        assertEquals(false, decision.cooldowns)
        assertEquals(false, decision.deprioritizes)
        assertEquals(8192L, decision.floor)
        assertEquals(ErrorKind.BAD_REQUEST, decision.classification.kind)
    }

    @Test
    fun status413WithoutBodyTriggersFailover() {
        val decision = ContextFailover.decide(ContextFailover.Failure(status = 413), declaredMaxInputTokens = 4096L)
        assertTrue(decision.applicable)
        assertTrue(decision.contextLengthExceeded)
        assertEquals(ErrorAction.SWITCH_PROVIDER, decision.action)
        assertEquals(4096L, decision.floor)
    }

    @Test
    fun status422WithPromptsTooLongTriggersFailover() {
        val f = upstream(422, """{"message":"prompt is too long: 200000 tokens"}""")
        val decision = ContextFailover.decide(f)
        assertTrue(decision.applicable)
        assertEquals(0L, decision.floor)
        assertTrue(decision.classification.codes.isEmpty())
    }

    @Test
    fun declaredBadRequestWithContextMessageTriggersFailover() {
        val f = ContextFailover.Failure(
            status = 400,
            body = body("""{"message":"input length and max_tokens exceed context limit"}"""),
            declaredKind = ErrorKind.BAD_REQUEST,
        )
        val decision = ContextFailover.decide(f, declaredMaxInputTokens = 32768L)
        assertTrue(decision.applicable)
        assertEquals(32768L, decision.floor)
    }

    // ---------------------------------------------------------------- decide: 不触发

    @Test
    fun ordinaryBadRequestDoesNotTrigger() {
        val f = upstream(400, """{"error":{"code":"invalid_request_error","message":"Invalid schema"}}""")
        val decision = ContextFailover.decide(f, declaredMaxInputTokens = 16384L)
        assertFalse(decision.applicable)
        assertFalse(decision.contextLengthExceeded)
        assertNull(decision.action)
        assertNull(decision.cooldown)
        assertNull(decision.scope)
        assertEquals("", decision.reason)
        assertEquals(16384L, decision.floor)
        assertFalse(decision.switches)
        assertNull(decision.cooldowns)
        assertNull(decision.deprioritizes)
    }

    @Test
    fun localErrorNeverTriggersEvenWithContextSignal() {
        val local413 = ContextFailover.Failure(status = 413, local = true)
        val d413 = ContextFailover.decide(local413)
        assertTrue(d413.classification.rawSignal)
        assertFalse(d413.contextLengthExceeded)
        assertFalse(d413.applicable)

        val local400 = ContextFailover.Failure(
            status = 400,
            body = body("""{"error":{"code":"context_length_exceeded","message":"maximum context length"}}"""),
            local = true,
        )
        val d400 = ContextFailover.decide(local400)
        assertFalse(d400.contextLengthExceeded)
        assertFalse(d400.applicable)
        assertNull(d400.action)
    }

    @Test
    fun hardStopCodeBlocksFailoverEvenWhenMessageLooksLikeContextOverflow() {
        // 400/413/422 + 文本短语为真，但 invalid_prompt 在证据硬停清单里 → 不触发
        val f = upstream(400, """{"error":{"code":"invalid_prompt","message":"prompt is too long"}}""")
        val decision = ContextFailover.decide(f)
        assertTrue(decision.classification.rawSignal)
        assertTrue(decision.classification.hardStop)
        assertFalse(decision.contextLengthExceeded)
        assertFalse(decision.applicable)
    }

    @Test
    fun explicitStopBlocksFailover() {
        val f = upstream(400, """{"message":"maximum context length exceeded"}""").copy(explicitStop = true)
        val decision = ContextFailover.decide(f)
        assertFalse(decision.contextLengthExceeded)
        assertFalse(decision.applicable)
    }

    @Test
    fun declaredHardStopBlocksFailoverExceptUnderOverrideRuleSource() {
        val base = upstream(400, """{"message":"maximum context length exceeded"}""")
        val declared = base.copy(declaredHardStop = true)
        assertFalse(ContextFailover.decide(declared, ruleSource = RuleSource.GLOBAL).applicable)
        assertFalse(ContextFailover.decide(declared, ruleSource = RuleSource.PLUGIN).applicable)
        // Override 来源忽略 declaredHardStop，但改写条件本身又排除 Override → 仍不适用
        val overridden = ContextFailover.decide(declared, ruleSource = RuleSource.OVERRIDE)
        assertFalse(overridden.classification.hardStop)
        assertTrue(overridden.contextLengthExceeded)
        assertFalse(overridden.applicable)
    }

    @Test
    fun overrideRuleSourceSuppressesRewriteButKeepsGateFlag() {
        val f = upstream(400, """{"error":{"code":"context_length_exceeded","message":"maximum context length"}}""")
        val decision = ContextFailover.decide(f, declaredMaxInputTokens = 8192L, ruleSource = RuleSource.OVERRIDE)
        assertFalse(decision.applicable)
        assertTrue(decision.contextLengthExceeded)
        assertTrue(decision.classification.contextLengthExceeded)
        assertNull(decision.action)
        assertNull(decision.cooldown)
        assertNull(decision.scope)
        assertEquals("", decision.reason)
        assertFalse(decision.switches)
        assertFalse(decision.skipsProvider)
    }

    @Test
    fun nonBadRequestKindsNeverTrigger() {
        // 429 → RateLimit；消息文本不参与匹配（429 不在 400/413/422 内），只有错误码才是跨状态证据
        val rate = upstream(429, """{"message":"maximum context length exceeded"}""")
        val dRate = ContextFailover.decide(rate)
        assertFalse(dRate.classification.rawSignal)
        assertEquals(ErrorKind.RATE_LIMIT, dRate.classification.kind)
        assertFalse(dRate.applicable)

        // 402 → Balance（即使带上下文错误码）
        val balance = upstream(402, """{"code":"context_length_exceeded"}""")
        val dBalance = ContextFailover.decide(balance)
        assertTrue(dBalance.classification.rawSignal)
        assertEquals(ErrorKind.BALANCE, dBalance.classification.kind)
        assertFalse(dBalance.applicable)

        // 501 → Unsupported
        val unsupported = ContextFailover.classify(upstream(501, """{"message":"maximum context length"}"""))
        assertEquals(ErrorKind.UNSUPPORTED, unsupported.kind)
        assertFalse(unsupported.hardStop)
        assertFalse(unsupported.contextLengthExceeded)

        // 500 → Transient
        val transient = ContextFailover.classify(upstream(500, """{"message":"maximum context length"}"""))
        assertEquals(ErrorKind.TRANSIENT, transient.kind)
        assertFalse(transient.contextLengthExceeded)

        // 401 → Auth
        val auth = ContextFailover.classify(upstream(401, """{"message":"maximum context length"}"""))
        assertEquals(ErrorKind.AUTH, auth.kind)
        assertFalse(auth.contextLengthExceeded)
    }

    @Test
    fun declaredContentKindBlocksFailover() {
        val f = upstream(400, """{"message":"prompt is too long"}""").copy(declaredKind = ErrorKind.CONTENT)
        val decision = ContextFailover.decide(f)
        assertTrue(decision.classification.rawSignal)
        assertEquals(ErrorKind.CONTENT, decision.classification.kind)
        assertFalse(decision.contextLengthExceeded)
        assertFalse(decision.applicable)
    }

    @Test
    fun localHardStopCodesBlockFailover() {
        assertTrue(ContextFailover.classify(ContextFailover.Failure(status = 400, local = true).copy(body = body("""{"code":"bad_params"}"""))).hardStop)
        assertTrue(ContextFailover.classify(ContextFailover.Failure(status = 413, local = true).copy(body = body("""{"code":"plugin_request_too_large"}"""))).hardStop)
        assertTrue(ContextFailover.classify(ContextFailover.Failure(status = 400, local = true).copy(body = body("""{"code":"web_tools_invalid_request"}"""))).hardStop)
        // 本地 501：豁免码不硬停；无码/其他码硬停；账号-模型不可用码不硬停
        assertFalse(ContextFailover.classify(ContextFailover.Failure(status = 501, local = true).copy(body = body("""{"code":"no_method"}"""))).hardStop)
        assertFalse(ContextFailover.classify(ContextFailover.Failure(status = 501, local = true).copy(body = body("""{"code":"subscription_sharing_route_not_supported"}"""))).hardStop)
        assertTrue(ContextFailover.classify(ContextFailover.Failure(status = 501, local = true)).hardStop)
        assertTrue(ContextFailover.classify(ContextFailover.Failure(status = 501, local = true).copy(body = body("""{"code":"upstream_other"}"""))).hardStop)
        assertFalse(ContextFailover.classify(ContextFailover.Failure(status = 501, local = true).copy(body = body("""{"code":"account_model_unavailable"}"""))).hardStop)
        // 非本地 501 不受豁免清单影响
        assertFalse(ContextFailover.classify(ContextFailover.Failure(status = 501, local = false).copy(body = body("""{"code":"no_method"}"""))).contextLengthExceeded)
    }

    // ---------------------------------------------------------------- floor / 累计

    @Test
    fun floorForTreatsUnknownOrNonPositiveAsZero() {
        assertEquals(0L, ContextFailover.floorFor(null))
        assertEquals(0L, ContextFailover.floorFor(0L))
        assertEquals(0L, ContextFailover.floorFor(-1L))
        assertEquals(4096L, ContextFailover.floorFor(4096L))
    }

    @Test
    fun unknownDeclaredWindowGivesFloorZero() {
        val decision = ContextFailover.decide(upstream(413, ""), declaredMaxInputTokens = null)
        assertTrue(decision.applicable)
        assertEquals(0L, decision.floor)
    }

    @Test
    fun noteFloorStartsFromFailedWindowAndNeverDecreases() {
        val first = ContextFailover.decide(
            upstream(400, """{"code":"context_length_exceeded"}"""),
            declaredMaxInputTokens = 8192L,
        )
        var floor = ContextFailover.noteFloor(null, first)
        assertEquals(8192L, floor)

        // 更大的失败窗口 → 抬升
        val larger = ContextFailover.decide(upstream(413, ""), declaredMaxInputTokens = 32768L)
        floor = ContextFailover.noteFloor(floor, larger)
        assertEquals(32768L, floor)

        // 更小的失败窗口 → 保持历史最大值
        val smaller = ContextFailover.decide(
            upstream(400, """{"message":"maximum context length exceeded"}"""),
            declaredMaxInputTokens = 4096L,
        )
        floor = ContextFailover.noteFloor(floor, smaller)
        assertEquals(32768L, floor)
    }

    @Test
    fun noteFloorRecordsZeroForUnknownWindowOnFirstFailure() {
        val unknown = ContextFailover.decide(upstream(422, """{"message":"prompt is too long"}"""), declaredMaxInputTokens = null)
        assertEquals(0L, ContextFailover.noteFloor(null, unknown))
        assertEquals(0L, ContextFailover.noteFloor(0L, unknown))
    }

    @Test
    fun noteFloorKeepsPreviousValueForNonContextFailures() {
        val ordinary = ContextFailover.decide(
            upstream(400, """{"error":{"code":"invalid_request_error","message":"bad schema"}}"""),
            declaredMaxInputTokens = 99999L,
        )
        assertFalse(ordinary.contextLengthExceeded)
        assertEquals(8192L, ContextFailover.noteFloor(8192L, ordinary))
        assertEquals(0L, ContextFailover.noteFloor(null, ordinary))
    }

    @Test
    fun noteFloorStillRaisesUnderOverrideRuleSourceBecauseGateFlagIsTrue() {
        val overridden = ContextFailover.decide(
            upstream(413, ""),
            declaredMaxInputTokens = 16384L,
            ruleSource = RuleSource.OVERRIDE,
        )
        assertFalse(overridden.applicable)
        assertTrue(overridden.contextLengthExceeded)
        assertEquals(16384L, ContextFailover.noteFloor(null, overridden))
    }

    // ---------------------------------------------------------------- excludedAttemptKeys

    @Test
    fun excludedAttemptKeysOnlyExcludesSameProviderAndSameUpstreamModel() {
        val candidates = listOf(
            ContextFailover.Candidate("a1", "openai", "gpt-4o"),
            ContextFailover.Candidate("a2", "openai", "gpt-4o"),
            ContextFailover.Candidate("a3", "openai", "gpt-4o-mini"),
            ContextFailover.Candidate("a4", "openai", "gpt-4o-2024-08-06"),
            ContextFailover.Candidate("b1", "claude", "gpt-4o"),
            ContextFailover.Candidate("a1", "openai", "gpt-4o"),
        )
        val excluded = ContextFailover.excludedAttemptKeys(candidates, failedProvider = "openai", failedUpstreamModel = "gpt-4o")
        assertEquals(listOf("a1", "a2"), excluded)
    }

    @Test
    fun excludedAttemptKeysUsesAsciiCaseInsensitiveModelComparison() {
        val candidates = listOf(
            ContextFailover.Candidate("a1", "openai", "GPT-4O"),
            ContextFailover.Candidate("a2", "Zhipu", "glm-4"),
            ContextFailover.Candidate("a3", "zhipu", "GLM-4"),
        )
        assertEquals(
            listOf("a1"),
            ContextFailover.excludedAttemptKeys(candidates, failedProvider = "openai", failedUpstreamModel = "gpt-4o"),
        )
        // provider 精确比较（大小写敏感），模型 ASCII 忽略大小写
        assertEquals(
            listOf("a3"),
            ContextFailover.excludedAttemptKeys(candidates, failedProvider = "zhipu", failedUpstreamModel = "glm-4"),
        )
        assertEquals(
            emptyList<String>(),
            ContextFailover.excludedAttemptKeys(candidates, failedProvider = "ZHIPU", failedUpstreamModel = "glm-4"),
        )
    }

    @Test
    fun excludedAttemptKeysReturnsEmptyWhenNothingMatches() {
        val candidates = listOf(ContextFailover.Candidate("a1", "openai", "gpt-4o-mini"))
        assertTrue(ContextFailover.excludedAttemptKeys(candidates, "openai", "gpt-4o").isEmpty())
        assertTrue(ContextFailover.excludedAttemptKeys(emptyList(), "openai", "gpt-4o").isEmpty())
    }

    // ---------------------------------------------------------------- 快照 / 重排

    @Test
    fun attachFloorWritesDecisionSnapshotKey() {
        assertNull(ContextFailover.attachFloor(null, 8192L))
        val snapshot = ContextFailover.attachFloor(body("""{"strategy":"priority","picked":"a1"}"""), 8192L)!!
        assertEquals("priority", snapshot["strategy"].toString().trim('"'))
        assertEquals(ContextFailover.FLOOR_DECISION_KEY, "contextFailoverFloor")
        assertEquals("8192", snapshot[ContextFailover.FLOOR_DECISION_KEY]?.toString())
        val zero = ContextFailover.attachFloor(body("""{}"""), 0L)!!
        assertEquals("0", zero[ContextFailover.FLOOR_DECISION_KEY]?.toString())
    }

    @Test
    fun rerankAfterFailoverDelegatesToUpstreamRotation() {
        fun entry(id: String, provider: String, model: String) = UpstreamRotation.PlanEntry(
            id = id, provider = provider, state = "usable", reason = "ok", model = model,
        )
        val ordered = listOf(
            entry("a1", "small", "m-small"),
            entry("a2", "unknown", "m-unknown"),
            entry("a3", "big", "m-big"),
        )
        val keys = UpstreamRotation.CooldownKeys(
            "m-small",
            mapOf("small" to "m-small", "big" to "m-big", "unknown" to "m-unknown"),
        )
        val windows = mapOf(
            "small" to mapOf("m-small" to 8192L),
            "big" to mapOf("m-big" to 200000L),
        )
        val reranked = ContextFailover.rerankAfterFailover(ordered, floor = 8192L, keys = keys) { provider, model ->
            windows[provider]?.get(model)
        }
        assertEquals(listOf("a3", "a2", "a1"), reranked.map { it.id })

        // floor 为 0 时「窗口 > 0」的条目都落在优先档，按窗口降序；未声明窗口的居中
        val atZero = ContextFailover.rerankAfterFailover(ordered, floor = 0L, keys = keys) { provider, model ->
            windows[provider]?.get(model)
        }
        assertEquals(listOf("a3", "a1", "a2"), atZero.map { it.id })

        // 没有任何声明窗口 → 原顺序
        val none = ContextFailover.rerankAfterFailover(ordered, floor = 8192L, keys = keys) { _, _ -> null }
        assertEquals(listOf("a1", "a2", "a3"), none.map { it.id })
    }

    // ---------------------------------------------------------------- 输入解析

    @Test
    fun failureFromRawBodyParsesJsonAndToleratesInvalidOrNonObjectBody() {
        val parsed = ContextFailover.failureFromRawBody(400, """{"error":{"code":"context_length_exceeded","message":"maximum context length"}}""")
        assertEquals(listOf("context_length_exceeded"), parsed.body?.let { ContextFailover.candidateCodes(it) })
        assertTrue(ContextFailover.decide(parsed).applicable)

        assertNull(ContextFailover.parseBody("not json"))
        assertNull(ContextFailover.parseBody("[1,2,3]"))
        assertNull(ContextFailover.parseBody("   "))
        assertNull(ContextFailover.parseBody(null))

        val invalid = ContextFailover.failureFromRawBody(400, "<html>too long</html>", classMessage = "prompt is too long")
        assertNull(invalid.body)
        assertTrue(ContextFailover.decide(invalid).applicable)
    }

    @Test
    fun endToEndFlowSkipFailedTargetThenRaiseFloorForNextPick() {
        // 第一次失败：openai/gpt-4o 声明窗口 8192 → 顺延，排除同家同模型，floor=8192
        val first = ContextFailover.decide(
            upstream(400, """{"error":{"code":"context_length_exceeded","message":"This model's maximum context length is 8192 tokens."}}"""),
            declaredMaxInputTokens = 8192L,
        )
        assertTrue(first.applicable)
        val floor = ContextFailover.noteFloor(null, first)
        val candidates = listOf(
            ContextFailover.Candidate("a1", "openai", "gpt-4o"),
            ContextFailover.Candidate("a2", "openai", "gpt-4o"),
            ContextFailover.Candidate("a3", "openai", "gpt-4o-mini"),
        )
        assertEquals(listOf("a1", "a2"), ContextFailover.excludedAttemptKeys(candidates, "openai", "gpt-4o"))

        // 下一次仍遇上下文超限且目标声明窗口更大（32768）→ 抬升 floor
        val second = ContextFailover.decide(upstream(413, ""), declaredMaxInputTokens = 32768L)
        assertEquals(32768L, ContextFailover.noteFloor(floor, second))
    }
}
