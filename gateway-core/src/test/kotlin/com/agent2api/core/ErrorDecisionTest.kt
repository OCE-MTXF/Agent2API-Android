package com.agent2api.core

import com.agent2api.provider.UpstreamErrorClass
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.OffsetDateTime

/**
 * [ErrorDecisionCore] 的纯 JVM 单测。
 *
 * 用例名与上游 `error_policy_evidence.rs` 的 Rust 测试一一对应（括号内为源函数名）：
 *  - nested402In429IsAccountBalance (`nested_402_in_429_is_account_balance`)
 *  - http400InsufficientBalanceMessage (`http_400_insufficient_balance_message`)
 *  - requestShapeOrLocalErrorsAreNotReclassifiedAsBalance
 *    (`http_400_request_shape_or_local_errors_are_not_reclassified_as_balance`)
 *  - negatedAndRateLimitMessagesAreNotMisclassifiedAsBalance
 *    (`negated_and_rate_limit_messages_are_not_misclassified_as_balance`)
 *  - upstreamScopeProviderStaysWithinAccount / upstreamScopeAccountIsHonored /
 *    ruleProviderScopeIsHonored (`cooldown_cap_*` 三条)
 *  - imageUncertainAndDownloadFailedAreHardStopWithoutCooldown
 *    (`image_uncertain_and_download_failed_are_hard_stop_without_cooldown`)
 *  - invalidPromptIsBadRequestHardStopWithoutRetryOrCooldown
 *    (`invalid_prompt_is_bad_request_hard_stop_without_retry_or_cooldown`)
 *  - accountModelUnavailableSwitchesAccountWithoutRetrying
 *    (`account_model_unavailable_switches_account_without_retrying`)
 *  - contextLengthExceededSwitchesProviderWithoutPenalizingOrigin
 *    (`context_length_exceeded_switches_provider_without_penalizing_origin`)
 *  - contextLengthExceededDoesNotTriggerForOrdinaryBadRequestOrLocalError
 *    (`context_length_exceeded_does_not_trigger_for_ordinary_bad_request_or_local_error`)
 *  - contextLengthFiltersRateLimitPhrasesAndAcceptsNewUpstreamPhrases
 *    (`context_length_exceeded_filters_rate_limit_phrases_and_accepts_new_upstream_phrases`)
 * 另加：默认规则表、Protection 退避改写、retryDelay、reset 解析、硬停 499、数字业务码、声明规则反推、
 * 动作文案与确定性。
 */
class ErrorDecisionTest {

    private companion object {
        /** 固定「现在」：1_700_000_000_000 ms（2023-11-14T22:13:20Z），不读系统时钟。 */
        const val ED_NOW: Long = 1_700_000_000_000L
    }

    // ── 测试辅助（前缀 ed）────────────────────────────────────────

    private fun edJson(text: String): JsonElement = Json.parseToJsonElement(text)

    private fun edDecide(
        status: Int,
        errorClass: UpstreamErrorClass,
        provider: String = "acme",
        model: String = "gpt-5",
        body: String = "{}",
        declared: DeclaredErrorPolicy = DeclaredErrorPolicy.EMPTY,
        settings: ErrorDecisionSettings = ErrorDecisionSettings(),
        local: Boolean = false,
        explicitStop: Boolean = false,
        nowMs: Long = ED_NOW,
    ): ErrorDecisionResult = ErrorDecisionCore.decide(
        status = status,
        errorClass = errorClass,
        provider = provider,
        model = model,
        nowMs = nowMs,
        body = edJson(body),
        declared = declared,
        settings = settings,
        local = local,
        explicitStop = explicitStop,
    )

    private fun edExpectContextExceeded(
        status: Int,
        errorClass: UpstreamErrorClass,
        body: String,
        provider: String = "antigravity",
    ) {
        val result = edDecide(status = status, errorClass = errorClass, provider = provider, body = body)
        val label = "status=$status body=$body"
        assertTrue("contextLengthExceeded: $label", result.contextLengthExceeded)
        assertEquals("kind: $label", ErrorKind.BAD_REQUEST, result.kind)
        assertEquals("action: $label", ErrorAction.SWITCH_PROVIDER, result.action)
        assertEquals("scope: $label", CooldownScope.MODEL, result.scope)
        assertEquals("rule cooldown: $label", CooldownMode.NONE, result.rule.cooldown)
        assertEquals("source: $label", RuleSource.GLOBAL, result.ruleSource)
        assertTrue("switches: $label", result.switches())
        assertTrue("skipsProvider: $label", result.skipsProvider())
        assertFalse("deprioritizes: $label", result.deprioritizes())
        assertFalse("cooldown: $label", result.cooldown())
        assertNull("cooldownRule: $label", result.cooldownRule())
        assertEquals("actionText: $label", ErrorDecisionCore.CONTEXT_FAILOVER_REASON, result.actionText)
    }

    private fun edExpectNotContextExceeded(status: Int, body: String, local: Boolean = false) {
        val result = edDecide(
            status = status,
            errorClass = UpstreamErrorClass.Fatal(status = status, message = "irrelevant"),
            provider = "antigravity",
            body = body,
            local = local,
        )
        assertFalse("contextLengthExceeded: body=$body", result.contextLengthExceeded)
    }

    // ── 上游 Rust 用例镜像 ────────────────────────────────────────

    @Test
    fun nested402In429IsAccountBalance() {
        val message = "上游返回 429: 上游返回 402: 积分余额不足，请获取积分后再试"
        val result = edDecide(
            status = 429,
            errorClass = UpstreamErrorClass.QuotaLimited(status = 429, message = message),
            provider = "loomy",
            body = """{"code":"loomy_quota","message":"$message"}""",
        )
        assertEquals(ErrorKind.BALANCE, result.kind)
        assertEquals(CooldownScope.ACCOUNT, result.scope)
        assertFalse(result.hardStop)
        assertTrue(result.switches())
        assertFalse(result.retries())
        assertFalse(result.refreshes())
        assertTrue(result.cooldown())
        assertEquals(ErrorAction.SWITCH_ACCOUNT, result.action)
        assertEquals("balance", result.rule.id)
        assertEquals(RuleSource.GLOBAL, result.ruleSource)
        assertFalse(result.exception)
        assertTrue(result.rule.exponential)
        assertEquals(21_600L, result.rule.fallbackCapSeconds)
        // 改判为 BALANCE 后 floor 归零：冷却下限只对 RateLimit/Quota 两类生效（error_policy.rs:157）。
        assertEquals(0L, result.floorMs)
        assertEquals(5_000L, result.intervalMs)
        assertEquals("直接换账号", result.actionText)
    }

    @Test
    fun http400InsufficientBalanceMessage() {
        val message = "积分余额不足，请充值后重试（upstream_code 1000007）"
        val result = edDecide(
            status = 400,
            errorClass = UpstreamErrorClass.Fatal(status = 400, message = message, upstreamCode = 1_000_007L),
            provider = "raccoon-plugin",
            body = """{"upstream_code":1000007,"message":"$message"}""",
        )
        assertEquals(ErrorKind.BALANCE, result.kind)
        assertEquals(CooldownScope.ACCOUNT, result.scope)
        assertEquals("balance", result.rule.id)
        assertTrue(result.rule.exponential)
        assertEquals(21_600L, result.rule.fallbackCapSeconds)
        assertFalse(result.hardStop)
        assertTrue(result.cooldown())
        assertEquals(0L, result.floorMs)
    }

    @Test
    fun requestShapeOrLocalErrorsAreNotReclassifiedAsBalance() {
        // invalid_prompt：请求形态错误（命中硬停），不得改判余额。
        val invalidPrompt = edDecide(
            status = 400,
            errorClass = UpstreamErrorClass.Fatal(status = 400, message = "invalid_prompt: 积分余额不足"),
            body = """{"code":"invalid_prompt","message":"积分余额不足"}""",
        )
        assertEquals(ErrorKind.BAD_REQUEST, invalidPrompt.kind)
        assertTrue(invalidPrompt.hardStop)
        assertEquals(ErrorAction.RETURN_ERROR, invalidPrompt.action)
        assertFalse(invalidPrompt.switches())
        assertFalse(invalidPrompt.retries())
        assertFalse(invalidPrompt.cooldown())
        assertEquals("直接返回错误", invalidPrompt.actionText)

        // 文本里带「积分余额不足」，但候选码含上下文超限码 → 仍是 BadRequest，且顺延。
        val contextShape = edDecide(
            status = 400,
            errorClass = UpstreamErrorClass.Fatal(status = 400, message = "context_length_exceeded: 积分余额不足"),
            body = """{"providerCode":"400","error":{"code":"context_length_exceeded"},"message":"context_length_exceeded: 积分余额不足"}""",
        )
        assertEquals(ErrorKind.BAD_REQUEST, contextShape.kind)
        assertTrue(contextShape.contextLengthExceeded)
        assertFalse(contextShape.hardStop)

        // 本地错误不参与余额改判。
        val local = edDecide(
            status = 400,
            errorClass = UpstreamErrorClass.Fatal(status = 400, message = "积分余额不足"),
            body = """{"message":"积分余额不足"}""",
            local = true,
        )
        assertEquals(ErrorKind.BAD_REQUEST, local.kind)
        assertFalse(local.contextLengthExceeded)

        // 显式否定：不是余额不足。
        val negated = edDecide(
            status = 400,
            errorClass = UpstreamErrorClass.Fatal(status = 400, message = "请求参数错误，不是积分余额不足"),
            body = """{"code":"invalid_request_error","message":"请求参数错误，不是积分余额不足"}""",
        )
        assertEquals(ErrorKind.BAD_REQUEST, negated.kind)
        assertFalse(negated.contextLengthExceeded)
    }

    @Test
    fun negatedAndRateLimitMessagesAreNotMisclassifiedAsBalance() {
        val declared = DeclaredErrorPolicy(
            classifications = listOf(
                PluginErrorClassification(
                    kind = ErrorKind.UNSUPPORTED,
                    codes = listOf("1311"),
                    scope = CooldownScope.MODEL,
                    hardStop = false,
                    statuses = emptyList(),
                ),
            ),
        )
        val negated = edDecide(
            status = 403,
            errorClass = UpstreamErrorClass.Fatal(status = 403, message = "当前账号不支持该模型：不是余额不足"),
            provider = "zcode",
            body = """{"code":1311,"message":"当前账号不支持该模型：不是余额不足"}""",
            declared = declared,
        )
        assertEquals(ErrorKind.UNSUPPORTED, negated.kind)
        assertEquals("unsupported", negated.rule.id)
        assertEquals(CooldownScope.PROVIDER, negated.scope)
        assertFalse(negated.cooldown())

        val message = "AStudio 当前积分或额度不足，或请求过于频繁"
        val rateLimited = edDecide(
            status = 429,
            errorClass = UpstreamErrorClass.QuotaLimited(status = 429, message = message),
            provider = "astudio",
            body = """{"message":"$message"}""",
        )
        assertEquals(ErrorKind.RATE_LIMIT, rateLimited.kind)
        assertEquals("rate_limit", rateLimited.rule.id)
        // 上游未声明 scope → 默认落到 MODEL 粒度（Auto 规则跟随 upstream_scope），
        // 只有 Auth/Balance 才会在 Auto 规则下被强制收敛到 ACCOUNT。
        assertEquals(CooldownScope.MODEL, rateLimited.scope)
        assertEquals(30_000L, rateLimited.floorMs)
        assertEquals(ErrorAction.SWITCH_ACCOUNT, rateLimited.action)
    }

    @Test
    fun upstreamScopeProviderStaysWithinAccount() {
        val result = edDecide(
            status = 429,
            errorClass = UpstreamErrorClass.Fatal(status = 429, message = "rate limit"),
            body = """{"code":"rate_limit","scope":"provider"}""",
        )
        assertEquals(ErrorKind.RATE_LIMIT, result.kind)
        assertEquals(CooldownScope.ACCOUNT, result.scope)
        assertFalse(result.skipsProvider())
        assertEquals(ErrorAction.SWITCH_ACCOUNT, result.action)
    }

    @Test
    fun upstreamScopeAccountIsHonored() {
        val result = edDecide(
            status = 429,
            errorClass = UpstreamErrorClass.Fatal(status = 429, message = "rate limit"),
            body = """{"code":"rate_limit","scope":"account"}""",
        )
        assertEquals(ErrorKind.RATE_LIMIT, result.kind)
        assertEquals(CooldownScope.ACCOUNT, result.scope)
    }

    @Test
    fun ruleProviderScopeIsHonored() {
        val override = edRule(
            id = "rate_limit_provider",
            kind = ErrorKind.RATE_LIMIT,
            statuses = listOf(429),
            action = ErrorAction.SWITCH_PROVIDER,
            cooldown = CooldownMode.UPSTREAM,
            scope = CooldownScope.PROVIDER,
        )
        val result = edDecide(
            status = 429,
            errorClass = UpstreamErrorClass.Fatal(status = 429, message = "rate limit"),
            body = """{"code":"rate_limit"}""",
            settings = ErrorDecisionSettings(overrides = listOf(override)),
        )
        assertEquals(ErrorKind.RATE_LIMIT, result.kind)
        assertEquals(CooldownScope.PROVIDER, result.scope)
        assertEquals(RuleSource.OVERRIDE, result.ruleSource)
        assertTrue(result.exception)
        assertEquals(ErrorAction.SWITCH_PROVIDER, result.action)
        assertTrue(result.skipsProvider())
    }

    @Test
    fun imageUncertainAndDownloadFailedAreHardStopWithoutCooldown() {
        for (code in listOf("image_output_uncertain", "image_result_uncertain", "image_download_failed")) {
            val result = edDecide(
                status = 502,
                errorClass = UpstreamErrorClass.Fatal(status = 502, message = "image failed"),
                provider = "workbuddy-intl",
                body = """{"code":"$code","message":"image failed"}""",
            )
            assertTrue("hardStop for $code", result.hardStop)
            assertEquals("action for $code", ErrorAction.RETURN_ERROR, result.action)
            assertFalse("switches for $code", result.switches())
            assertFalse("cooldown for $code", result.cooldown())
            assertNull("cooldownRule for $code", result.cooldownRule())
            assertEquals("actionText for $code", "直接返回错误", result.actionText)
        }
    }

    @Test
    fun invalidPromptIsBadRequestHardStopWithoutRetryOrCooldown() {
        val result = edDecide(
            status = 400,
            errorClass = UpstreamErrorClass.Fatal(status = 400, message = "invalid_prompt"),
            provider = "antigravity",
            body = """{"code":"invalid_prompt","message":"invalid prompt"}""",
        )
        assertEquals(ErrorKind.BAD_REQUEST, result.kind)
        assertTrue(result.hardStop)
        assertEquals(ErrorAction.RETURN_ERROR, result.action)
        assertFalse(result.retries())
        assertFalse(result.switches())
        assertFalse(result.cooldown())
    }

    @Test
    fun accountModelUnavailableSwitchesAccountWithoutRetrying() {
        val result = edDecide(
            status = 400,
            errorClass = UpstreamErrorClass.Fatal(status = 400, message = "account_model_unavailable"),
            provider = "antigravity",
            body = """{"code":"account_model_unavailable","message":"model not available for this account"}""",
        )
        assertEquals(ErrorKind.UNSUPPORTED, result.kind)
        assertEquals("unsupported", result.rule.id)
        assertEquals(CooldownScope.MODEL, result.scope)
        assertEquals(ErrorAction.SWITCH_ACCOUNT, result.action)
        assertFalse(result.retries())
        assertTrue(result.switches())
        assertFalse(result.skipsProvider())
        assertTrue(result.deprioritizes())
        assertFalse(result.hardStop)
    }

    @Test
    fun contextLengthExceededSwitchesProviderWithoutPenalizingOrigin() {
        // ① OpenAI 风格 400 + error.code=context_length_exceeded
        edExpectContextExceeded(
            status = 400,
            errorClass = UpstreamErrorClass.Fatal(status = 400, message = "This model's maximum context length is 272000 tokens."),
            body = """{"error":{"code":"context_length_exceeded","message":"This model's maximum context length is 272000 tokens."}}""",
        )
        // ② 413 Request Entity Too Large（无结构化 code）
        edExpectContextExceeded(
            status = 413,
            errorClass = UpstreamErrorClass.Fatal(status = 413, message = "Request Entity Too Large"),
            body = """{"message":"Request Entity Too Large"}""",
        )
        // ③ 400 + invalid_request_error + prompt is too long
        edExpectContextExceeded(
            status = 400,
            errorClass = UpstreamErrorClass.Fatal(status = 400, message = "prompt is too long: 300000 tokens > 200000 maximum"),
            body = """{"error":{"code":"invalid_request_error","message":"prompt is too long: 300000 tokens > 200000 maximum"}}""",
        )
        // ④ 400 + 中文上限提示（分类消息与正文一致，不得重复拼接出错）
        val message = "请求输入超过最大上下文长度限制"
        edExpectContextExceeded(
            status = 400,
            errorClass = UpstreamErrorClass.Fatal(status = 400, message = message),
            body = """{"message":"$message"}""",
        )
    }

    @Test
    fun contextLengthExceededDoesNotTriggerForOrdinaryBadRequestOrLocalError() {
        edExpectNotContextExceeded(
            status = 400,
            body = """{"code":"invalid_request_error","message":"invalid parameter: temperature must be between 0 and 2"}""",
        )
        val local = edDecide(
            status = 413,
            errorClass = UpstreamErrorClass.Fatal(status = 413, message = "request too large"),
            body = """{"code":"plugin_request_too_large","message":"request too large"}""",
            local = true,
        )
        assertFalse(local.contextLengthExceeded)
        assertTrue(local.hardStop)
        assertEquals(ErrorAction.RETURN_ERROR, local.action)
        assertFalse(local.switches())
    }

    @Test
    fun contextLengthFiltersRateLimitPhrasesAndAcceptsNewUpstreamPhrases() {
        edExpectNotContextExceeded(
            status = 400,
            body = """{"error":{"code":"invalid_request_error","message":"Daily token limit exceeded"}}""",
        )
        edExpectNotContextExceeded(
            status = 400,
            body = """{"error":{"code":"invalid_request_error","message":"Too many tokens per minute (TPM)"}}""",
        )
        edExpectNotContextExceeded(
            status = 400,
            body = """{"error":{"code":"max_tokens_exceeded","message":"max_tokens exceeds model output limit"}}""",
        )
        edExpectContextExceeded(
            status = 400,
            errorClass = UpstreamErrorClass.Fatal(status = 400, message = "The input token count exceeds the maximum number of tokens allowed"),
            body = """{"error":{"code":"invalid_request_error","message":"The input token count exceeds the maximum number of tokens allowed"}}""",
        )
        edExpectContextExceeded(
            status = 400,
            errorClass = UpstreamErrorClass.Fatal(status = 400, message = "输入过长，请缩短内容"),
            body = """{"error":{"code":"invalid_request_error","message":"输入过长，请缩短内容"}}""",
        )
        edExpectContextExceeded(
            status = 400,
            errorClass = UpstreamErrorClass.Fatal(status = 400, message = "Range of input length should be [1, 131072]"),
            body = """{"error":{"code":"invalid_request_error","message":"Range of input length should be [1, 131072]"}}""",
        )
    }

    // ── 默认规则 / 冷却 / 退避 ────────────────────────────────────

    @Test
    fun defaultRulesMatchUpstreamDefaults() {
        val rules = ErrorDecisionCore.defaultRules()
        assertEquals(
            listOf("rate_limit", "quota", "auth", "balance", "transient", "unsupported", "bad_request", "content", "unknown"),
            rules.map { it.id },
        )
        assertEquals(
            listOf(
                ErrorKind.RATE_LIMIT, ErrorKind.QUOTA, ErrorKind.AUTH, ErrorKind.BALANCE, ErrorKind.TRANSIENT,
                ErrorKind.UNSUPPORTED, ErrorKind.BAD_REQUEST, ErrorKind.CONTENT, ErrorKind.UNKNOWN,
            ),
            rules.map { it.kind },
        )
        assertEquals(
            listOf(
                ErrorAction.SWITCH_ACCOUNT, ErrorAction.SWITCH_ACCOUNT, ErrorAction.REFRESH_THEN_SWITCH,
                ErrorAction.SWITCH_ACCOUNT, ErrorAction.RETRY_THEN_SWITCH, ErrorAction.SWITCH_PROVIDER,
                ErrorAction.SWITCH_PROVIDER, ErrorAction.SWITCH_PROVIDER, ErrorAction.SWITCH_ACCOUNT,
            ),
            rules.map { it.action },
        )
        assertEquals(
            listOf(
                CooldownMode.UPSTREAM, CooldownMode.UPSTREAM, CooldownMode.FIXED, CooldownMode.UPSTREAM,
                CooldownMode.PROTECTION, CooldownMode.DEPRIORITIZE, CooldownMode.DEPRIORITIZE,
                CooldownMode.DEPRIORITIZE, CooldownMode.DEPRIORITIZE,
            ),
            rules.map { it.cooldown },
        )
        assertEquals(listOf(60L, 600L, 300L, 600L, 60L, 1800L, 1800L, 1800L, 1800L), rules.map { it.fallbackSeconds })
        assertEquals(listOf(1800L, 1800L, 1800L, 21_600L, 1800L, 1800L, 1800L, 1800L, 1800L), rules.map { it.fallbackCapSeconds })
        assertEquals(listOf(false, true, true, true, false, false, false, false, false), rules.map { it.exponential })
        assertEquals(
            listOf(
                CooldownScope.AUTO, CooldownScope.AUTO, CooldownScope.ACCOUNT, CooldownScope.ACCOUNT, CooldownScope.AUTO,
                CooldownScope.AUTO, CooldownScope.AUTO, CooldownScope.PROVIDER, CooldownScope.AUTO,
            ),
            rules.map { it.scope },
        )
        assertEquals(listOf(listOf(429), listOf(429), listOf(401), listOf(402), listOf(408, 500, 502, 503, 504), listOf(501), listOf(400, 413, 422), emptyList(), emptyList()), rules.map { it.statuses })
        assertEquals(listOf("请求限流", "额度耗尽", "登录失效", "余额不足", "连接或服务异常", "能力不支持", "请求有误", "内容被拒绝", "其他错误"), rules.map { it.name })
        assertTrue(rules.all { it.enabled && it.provider == "*" && it.code.isEmpty() && it.model.isEmpty() })
        assertTrue(rules.all { it.extraKinds.isEmpty() && it.resends == null && it.intervalSeconds == null })

        val defaults = ErrorDecisionSettings()
        assertEquals(rules, defaults.rules)
        assertTrue(defaults.overrides.isEmpty())
        assertEquals(5L, defaults.intervalSeconds)
        assertEquals(30L, defaults.cooldownFloorSeconds)
        assertTrue(defaults.backoff)
        assertEquals(30L, defaults.backoffSeconds)
        assertEquals(300L, defaults.backoffCapSeconds)
    }

    @Test
    fun cooldownRuleRewritesProtectionWithBackoff() {
        val result = edDecide(
            status = 502,
            errorClass = UpstreamErrorClass.Fatal(status = 502, message = "bad gateway"),
            body = """{"message":"bad gateway"}""",
        )
        assertEquals(ErrorKind.TRANSIENT, result.kind)
        assertEquals(ErrorAction.RETRY_THEN_SWITCH, result.action)
        assertTrue(result.retries())
        assertTrue(result.switches())
        assertTrue(result.cooldown())
        assertEquals("先重发，再换账号", result.actionText)

        val rewritten = result.cooldownRule()
        assertNotNull(rewritten)
        rewritten!!
        assertEquals(CooldownMode.PROTECTION, rewritten.cooldown)
        assertEquals(30L, rewritten.fallbackSeconds)
        assertEquals(300L, rewritten.fallbackCapSeconds)
        assertTrue(rewritten.exponential)

        val custom = result.cooldownRule(ErrorDecisionSettings(backoffSeconds = 45L, backoffCapSeconds = 900L))
        assertNotNull(custom)
        assertEquals(45L, custom!!.fallbackSeconds)
        assertEquals(900L, custom.fallbackCapSeconds)
        assertTrue(custom.exponential)

        assertNull(result.cooldownRule(ErrorDecisionSettings(backoff = false)))
        // 改写只发生在返回值上，不污染决策结果里的规则。
        assertEquals(60L, result.rule.fallbackSeconds)
        assertFalse(result.rule.exponential)
    }

    @Test
    fun cooldownRuleKeepsUpstreamCooldownAsIs() {
        val result = edDecide(
            status = 429,
            errorClass = UpstreamErrorClass.Fatal(status = 429, message = "rate limit"),
            body = """{"code":"rate_limit","message":"rate limit"}""",
        )
        assertEquals(ErrorKind.RATE_LIMIT, result.kind)
        val rule = result.cooldownRule(ErrorDecisionSettings(backoff = false))
        assertNotNull(rule)
        assertEquals(CooldownMode.UPSTREAM, rule!!.cooldown)
        assertEquals(60L, rule.fallbackSeconds)
        assertEquals(1800L, rule.fallbackCapSeconds)
        assertFalse(rule.exponential)
    }

    @Test
    fun retryDelayTakesMaxOfIntervalSuggestedAndReset() {
        val result = edDecide(
            status = 429,
            errorClass = UpstreamErrorClass.Fatal(status = 429, message = "rate limit"),
            body = """{"code":"rate_limit","resetAt":${ED_NOW + 8_000L}}""",
            nowMs = ED_NOW,
        )
        assertEquals(ErrorKind.RATE_LIMIT, result.kind)
        assertEquals(ED_NOW + 8_000L, result.resetAt)
        assertEquals(5_000L, result.intervalMs)
        // 剩余 8s 大于 interval(5s) 与 suggested(0) → 8s
        assertEquals(8_000L, result.retryDelay(0L, ED_NOW))
        // suggested(9s) 最大 → 9s
        assertEquals(9_000L, result.retryDelay(9_000L, ED_NOW))
        // 已过 reset 时刻 → 只剩 interval 与 suggested
        assertEquals(5_000L, result.retryDelay(0L, ED_NOW + 20_000L))
        assertEquals(12_000L, result.retryDelay(12_000L, ED_NOW + 20_000L))
        // 10ms 后剩余 7990ms，interval 5000 → 7990
        assertEquals(7_990L, result.retryDelay(0L, ED_NOW + 10L))
    }

    // ── reset 证据解析 ──────────────────────────────────────────────

    @Test
    fun resetParsingHandlesSecondsStringsAndRetryAfter() {
        // 秒级 epoch（1 <= n < 1e11）→ 乘 1000 成毫秒
        val seconds = edDecide(
            status = 429,
            errorClass = UpstreamErrorClass.Fatal(status = 429, message = "rate limit"),
            body = """{"code":"rate_limit","resetAt":1800000000}""",
        )
        assertEquals(1_800_000_000_000L, seconds.resetAt)

        // 毫秒级 epoch（>= 1e11）原样保留
        val millis = edDecide(
            status = 429,
            errorClass = UpstreamErrorClass.Fatal(status = 429, message = "rate limit"),
            body = """{"code":"rate_limit","reset_at":${ED_NOW + 60_000L}}""",
        )
        assertEquals(ED_NOW + 60_000L, millis.resetAt)

        // 字符串形式的数字
        val numericString = edDecide(
            status = 429,
            errorClass = UpstreamErrorClass.Fatal(status = 429, message = "rate limit"),
            body = """{"code":"rate_limit","resetsAt":"1800000000"}""",
        )
        assertEquals(1_800_000_000_000L, numericString.resetAt)

        // RFC3339 字符串
        val rfc = "2033-01-01T00:00:00Z"
        val rfcResult = edDecide(
            status = 429,
            errorClass = UpstreamErrorClass.Fatal(status = 429, message = "rate limit"),
            body = """{"code":"rate_limit","resetAt":"$rfc"}""",
        )
        assertEquals(OffsetDateTime.parse(rfc).toInstant().toEpochMilli(), rfcResult.resetAt)

        // retryAfterSecs → now + sec*1000
        val retryAfter = edDecide(
            status = 429,
            errorClass = UpstreamErrorClass.Fatal(status = 429, message = "rate limit"),
            body = """{"code":"rate_limit","retryAfterSecs":120}""",
        )
        assertEquals(ED_NOW + 120_000L, retryAfter.resetAt)

        // 嵌套在 error 对象里
        val nested = edDecide(
            status = 429,
            errorClass = UpstreamErrorClass.Fatal(status = 429, message = "rate limit"),
            body = """{"code":"rate_limit","error":{"reset_at":1800000000}}""",
        )
        assertEquals(1_800_000_000_000L, nested.resetAt)

        // 多来源取最晚
        val latest = edDecide(
            status = 429,
            errorClass = UpstreamErrorClass.Fatal(status = 429, message = "rate limit"),
            body = """{"code":"rate_limit","resetAt":1800000000,"retryAfterSecs":100000}""",
        )
        // now + 100000s = 1_700_100_000_000 < 1_800_000_000_000
        assertEquals(1_800_000_000_000L, latest.resetAt)

        // 过去时刻被忽略
        val past = edDecide(
            status = 429,
            errorClass = UpstreamErrorClass.Fatal(status = 429, message = "rate limit"),
            body = """{"code":"rate_limit","resetAt":1000000000}""",
        )
        assertNull(past.resetAt)
    }

    @Test
    fun quotaLimitedClassResetAtIsAdoptedWhenNewerAndValid() {
        val classReset = ED_NOW + 90_000L
        val newer = edDecide(
            status = 429,
            errorClass = UpstreamErrorClass.QuotaLimited(status = 429, resetAt = classReset, message = "quota"),
            body = """{"code":"quota_exhausted","resetAt":${ED_NOW + 10_000L}}""",
        )
        assertEquals(ErrorKind.QUOTA, newer.kind)
        assertEquals(classReset, newer.resetAt)

        val older = edDecide(
            status = 429,
            errorClass = UpstreamErrorClass.QuotaLimited(status = 429, resetAt = ED_NOW + 5_000L, message = "quota"),
            body = """{"code":"quota_exhausted","resetAt":${ED_NOW + 10_000L}}""",
        )
        assertEquals(ED_NOW + 10_000L, older.resetAt)

        val stale = edDecide(
            status = 429,
            errorClass = UpstreamErrorClass.QuotaLimited(status = 429, resetAt = ED_NOW - 1_000L, message = "quota"),
            body = """{"code":"quota_exhausted"}""",
        )
        assertNull(stale.resetAt)

        val tooFar = edDecide(
            status = 429,
            errorClass = UpstreamErrorClass.QuotaLimited(status = 429, resetAt = 9_007_199_254_740_992L, message = "quota"),
            body = """{"code":"quota_exhausted"}""",
        )
        assertNull(tooFar.resetAt)
    }

    // ── 硬停 / 业务码 / 声明规则 ───────────────────────────────────

    @Test
    fun hardStopOn499() {
        val result = edDecide(
            status = 499,
            errorClass = UpstreamErrorClass.Fatal(status = 499, message = "client closed request"),
            body = """{"message":"client closed request"}""",
        )
        assertEquals(ErrorKind.UNKNOWN, result.kind)
        assertTrue(result.hardStop)
        assertEquals(ErrorAction.RETURN_ERROR, result.action)
        assertFalse(result.switches())
        assertFalse(result.cooldown())
        assertEquals(0L, result.floorMs)
        assertEquals("直接返回错误", result.actionText)
    }

    @Test
    fun accountQueueFullAndGatewayShuttingDownAreHardStops() {
        // v3.7.8 error_policy_evidence.rs:367-410: 两个码加入 hard_stop 表，
        // 无重试、无切换、无冷却，直接返回错误。
        for ((status, code) in listOf(
            503 to "account_queue_full",
            503 to "gateway_shutting_down",
            429 to "account_queue_full",
        )) {
            val result = edDecide(
                status = status,
                errorClass = UpstreamErrorClass.Fatal(status = status, message = code),
                body = """{"code":"$code","message":"$code"}""",
            )
            assertTrue("hardStop: $status $code", result.hardStop)
            assertEquals("action: $status $code", ErrorAction.RETURN_ERROR, result.action)
            assertFalse("switches: $status $code", result.switches())
            assertFalse("cooldown: $status $code", result.cooldown())
        }
    }

    @Test
    fun explicitStopForcesHardStop() {
        val result = edDecide(
            status = 502,
            errorClass = UpstreamErrorClass.Fatal(status = 502, message = "bad gateway"),
            body = """{"message":"bad gateway"}""",
            explicitStop = true,
        )
        assertEquals(ErrorKind.TRANSIENT, result.kind)
        assertTrue(result.hardStop)
        assertEquals(ErrorAction.RETURN_ERROR, result.action)
        assertFalse(result.switches())
        assertFalse(result.cooldown())
    }

    @Test
    fun local501WithoutExemptCodeIsHardStop() {
        val result = edDecide(
            status = 501,
            errorClass = UpstreamErrorClass.Fatal(status = 501, message = "not implemented"),
            body = """{"code":"weird_local_failure","message":"local 501"}""",
            local = true,
        )
        assertEquals(ErrorKind.UNSUPPORTED, result.kind)
        assertTrue(result.hardStop)
        assertEquals(ErrorAction.RETURN_ERROR, result.action)
    }

    @Test
    fun numericProviderCodesMapToUpstreamKinds() {
        val zcodeBalance = edDecide(
            status = 502,
            errorClass = UpstreamErrorClass.Fatal(status = 502, message = "billing", upstreamCode = 1113L),
            provider = "zcode",
            body = """{"code":1113,"message":"billing"}""",
        )
        assertEquals(ErrorKind.BALANCE, zcodeBalance.kind)
        assertEquals("balance", zcodeBalance.rule.id)
        assertEquals(CooldownScope.ACCOUNT, zcodeBalance.scope)

        val zcodeQuota = edDecide(
            status = 500,
            errorClass = UpstreamErrorClass.Fatal(status = 500, message = "quota", upstreamCode = 1005L),
            provider = "zcode-intl",
            body = """{"code":1005,"message":"quota"}""",
        )
        assertEquals(ErrorKind.QUOTA, zcodeQuota.kind)
        assertEquals("quota", zcodeQuota.rule.id)
        assertEquals(30_000L, zcodeQuota.floorMs)

        val workbuddyRate = edDecide(
            status = 500,
            errorClass = UpstreamErrorClass.Fatal(status = 500, message = "busy", upstreamCode = 6004L),
            provider = "workbuddy",
            body = """{"code":6004,"message":"busy"}""",
        )
        assertEquals(ErrorKind.RATE_LIMIT, workbuddyRate.kind)
        assertEquals("rate_limit", workbuddyRate.rule.id)

        val workbuddyTransient = edDecide(
            status = 500,
            errorClass = UpstreamErrorClass.Fatal(status = 500, message = "try later", upstreamCode = 6001L),
            provider = "workbuddy-intl",
            body = """{"code":6001,"message":"try later"}""",
        )
        assertEquals(ErrorKind.TRANSIENT, workbuddyTransient.kind)
        assertEquals("transient", workbuddyTransient.rule.id)

        // 有声明分类时不走内置数字码映射。
        val declared = DeclaredErrorPolicy(
            classifications = listOf(PluginErrorClassification(kind = ErrorKind.AUTH, codes = listOf("1113"))),
        )
        val declaredWins = edDecide(
            status = 502,
            errorClass = UpstreamErrorClass.Fatal(status = 502, message = "billing", upstreamCode = 1113L),
            provider = "zcode",
            body = """{"code":1113,"message":"billing"}""",
            declared = declared,
        )
        assertEquals(ErrorKind.AUTH, declaredWins.kind)
        // 非 AUTH 类别下的 RefreshThenSwitch 会被收敛为 ReturnError；AUTH 保留续期动作。
        assertEquals(ErrorAction.REFRESH_THEN_SWITCH, declaredWins.action)
        assertTrue(declaredWins.refreshes())
    }

    @Test
    fun refreshActionOnlyKeptForAuth() {
        // AUTH 类别保留 RefreshThenSwitch（默认规则）。
        val auth = edDecide(
            status = 401,
            errorClass = UpstreamErrorClass.TokenExpired(status = 401, message = "expired"),
            body = """{"message":"expired"}""",
        )
        assertEquals(ErrorKind.AUTH, auth.kind)
        assertEquals(ErrorAction.REFRESH_THEN_SWITCH, auth.action)
        assertEquals(CooldownScope.ACCOUNT, auth.scope)
        assertTrue(auth.refreshes())
        assertEquals("续期一次，失败再换号", auth.actionText)

        // 非 AUTH 类别：即使规则动作是 RefreshThenSwitch 也收敛为 ReturnError。
        val balance = edDecide(
            status = 402,
            errorClass = UpstreamErrorClass.Fatal(status = 402, message = "payment required"),
            body = """{"message":"payment required"}""",
        )
        assertEquals(ErrorKind.BALANCE, balance.kind)
        assertEquals(ErrorAction.SWITCH_ACCOUNT, balance.action)
        assertTrue(balance.switches())

        val content = edDecide(
            status = 400,
            errorClass = UpstreamErrorClass.ContentBlocked(status = 400, message = "blocked"),
            body = """{"message":"blocked"}""",
        )
        assertEquals(ErrorKind.CONTENT, content.kind)
        assertEquals("content", content.rule.id)
        assertEquals(CooldownScope.PROVIDER, content.scope)
        assertEquals(ErrorAction.SWITCH_PROVIDER, content.action)
        assertTrue(content.deprioritizes())
        assertTrue(content.skipsProvider())
        assertEquals("跳过提供商", content.actionText)
    }

    @Test
    fun declaredRuleInferenceUpgradesBadRequest() {
        val declaredRule = ErrorRule(
            id = "plugin-x_quota",
            name = "上游额度",
            kind = ErrorKind.QUOTA,
            statuses = emptyList(),
            code = "x_quota",
            provider = "acme",
            model = "",
            action = ErrorAction.SWITCH_ACCOUNT,
            cooldown = CooldownMode.UPSTREAM,
            fallbackSeconds = 600L,
            exponential = true,
            fallbackCapSeconds = 1800L,
            scope = CooldownScope.AUTO,
        )
        val declared = DeclaredErrorPolicy(
            rules = listOf(PluginErrorRule(rule = declaredRule, pluginRuleId = "acme.plugin-x_quota", reason = "额度")),
        )
        val result = edDecide(
            status = 400,
            errorClass = UpstreamErrorClass.Fatal(status = 400, message = "custom quota"),
            provider = "acme",
            body = """{"code":"x_quota","message":"custom quota"}""",
            declared = declared,
        )
        assertEquals(ErrorKind.QUOTA, result.kind)
        assertEquals(RuleSource.PLUGIN, result.ruleSource)
        assertTrue(result.exception)
        assertEquals("plugin-x_quota", result.rule.id)
        assertEquals(ErrorAction.SWITCH_ACCOUNT, result.action)
        assertEquals(30_000L, result.floorMs)
    }

    @Test
    fun sameInputsProduceSameDecision() {
        val body = """{"error":{"code":"invalid_request_error","message":"prompt is too long: 300000 tokens > 200000 maximum"}}"""
        val first = edDecide(
            status = 400,
            errorClass = UpstreamErrorClass.Fatal(status = 400, message = "prompt is too long"),
            body = body,
        )
        val second = edDecide(
            status = 400,
            errorClass = UpstreamErrorClass.Fatal(status = 400, message = "prompt is too long"),
            body = body,
        )
        assertEquals(first, second)
        assertTrue(first.contextLengthExceeded)
        assertFalse(first.hardStop)
    }

    // ── v3.7.7 WorkBuddy 单账号校验失败 ───────────────────────────

    @Test
    fun accountRequestInvalidDeprioritizesAccountAndSwitchesLikeUpstream() {
        // 对应 v3.7.7 error_policy_evidence.rs:868-936 的前半段。
        val declared = DeclaredErrorPolicy(
            classifications = listOf(
                PluginErrorClassification(
                    kind = ErrorKind.BAD_REQUEST,
                    statuses = listOf(400, 413, 422),
                    codes = listOf("11115"),
                    scope = null,
                    hardStop = false,
                ),
            ),
        )
        val result = edDecide(
            status = 400,
            errorClass = UpstreamErrorClass.Fatal(
                status = 400,
                message = "WorkBuddy 国内版请求头不合规或超出上限，请检查自定义请求头及插件版本",
            ),
            provider = "workbuddy",
            model = "deepseek-v4.1-flash",
            body = """{"code":"account_request_invalid","message":"WorkBuddy 国内版请求头不合规或超出上限，请检查自定义请求头及插件版本"}""",
            declared = declared,
            local = true,
        )
        assertEquals(ErrorKind.BAD_REQUEST, result.kind)
        assertFalse("hardStop", result.hardStop)
        assertFalse("retries", result.retries())
        assertTrue("switches", result.switches())
        assertFalse("skipsProvider", result.skipsProvider())
        assertTrue("deprioritizes", result.deprioritizes())
        assertEquals(CooldownScope.ACCOUNT, result.scope)
        assertEquals(ErrorAction.SWITCH_ACCOUNT, result.action)
        assertEquals(CooldownMode.DEPRIORITIZE, result.rule.cooldown)
    }

    @Test
    fun accountRequestInvalidDoesNotHonorDeclaredHardStop() {
        // 同一 code 出现在插件声明分类中时，非 Override 也不得借 classified.hardStop 硬停。
        val declared = DeclaredErrorPolicy(
            classifications = listOf(
                PluginErrorClassification(
                    kind = ErrorKind.BAD_REQUEST,
                    statuses = listOf(400),
                    codes = listOf("account_request_invalid"),
                    scope = null,
                    hardStop = true,
                ),
            ),
        )
        val result = edDecide(
            status = 400,
            errorClass = UpstreamErrorClass.Fatal(status = 400, message = "header invalid"),
            provider = "workbuddy",
            model = "deepseek-v4.1-flash",
            body = """{"error":{"code":"account_request_invalid","message":"header invalid"}}""",
            declared = declared,
            local = true,
        )
        assertFalse("hardStop", result.hardStop)
        assertEquals(ErrorAction.SWITCH_ACCOUNT, result.action)
        assertEquals(CooldownScope.ACCOUNT, result.scope)
        assertTrue(result.deprioritizes())
    }

    @Test
    fun localBadParamsStillHardStopsLikeUpstream() {
        // 对应 v3.7.7 error_policy_evidence.rs:868-936 的后半段。
        val declared = DeclaredErrorPolicy(
            classifications = listOf(
                PluginErrorClassification(
                    kind = ErrorKind.BAD_REQUEST,
                    statuses = listOf(400, 413, 422),
                    codes = listOf("11115"),
                    scope = null,
                    hardStop = false,
                ),
            ),
        )
        val result = edDecide(
            status = 400,
            errorClass = UpstreamErrorClass.Fatal(
                status = 400,
                message = "WorkBuddy 国内版请求缺少对话消息，请检查客户端发送的内容",
            ),
            provider = "workbuddy",
            model = "deepseek-v4.1-flash",
            body = """{"code":"bad_params","message":"WorkBuddy 国内版请求缺少对话消息，请检查客户端发送的内容"}""",
            declared = declared,
            local = true,
        )
        assertTrue("hardStop", result.hardStop)
        assertEquals(ErrorAction.RETURN_ERROR, result.action)
        assertFalse("switches", result.switches())
        assertFalse("deprioritizes", result.deprioritizes())
    }

    // ── 辅助构造 ───────────────────────────────────────────────────

    private fun edRule(
        id: String,
        kind: ErrorKind,
        statuses: List<Int> = emptyList(),
        code: String = "",
        provider: String = "*",
        model: String = "",
        action: ErrorAction,
        cooldown: CooldownMode,
        fallbackSeconds: Long = 60L,
        exponential: Boolean = false,
        fallbackCapSeconds: Long = 1800L,
        scope: CooldownScope = CooldownScope.AUTO,
        intervalSeconds: Long? = null,
    ): ErrorRule = ErrorRule(
        id = id,
        name = id,
        kind = kind,
        statuses = statuses,
        code = code,
        provider = provider,
        model = model,
        action = action,
        intervalSeconds = intervalSeconds,
        cooldown = cooldown,
        fallbackSeconds = fallbackSeconds,
        exponential = exponential,
        fallbackCapSeconds = fallbackCapSeconds,
        scope = scope,
    )
}
