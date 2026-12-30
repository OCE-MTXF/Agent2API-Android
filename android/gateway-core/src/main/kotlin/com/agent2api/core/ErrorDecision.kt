package com.agent2api.core

import com.agent2api.provider.UpstreamErrorClass
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.OffsetDateTime

/**
 * 上游错误处理决策内核的纯 Kotlin 移植（源 `core/upstream/error_policy.rs`，v3.7.6）。
 *
 * 对应关系：
 *  - `error_policy.rs:13-26` `ErrorDecision` 结构 → [ErrorDecisionResult]（全字段）
 *  - `error_policy.rs:28-54` 派生谓词与冷却/退避 → [ErrorDecisionResult] 的 `retries()` /
 *    `refreshes()` / `switches()` / `skipsProvider()` / `deprioritizes()` / `cooldown()` /
 *    `cooldownRule()` / `retryDelay()`
 *  - `error_policy.rs:67-162` `decide_with_declared` → [ErrorDecisionCore.decide]
 *  - `error_policy.rs:207-253` 遥测动作文案 → [ErrorDecisionResult.actionText]（payload/落库不在本文件）
 *  - `error_policy_evidence.rs:51-94` `kind` → 内部 `edKind`
 *  - `error_policy_evidence.rs:97-217` `is_context_length_exceeded` → 内部 `edContextLengthExceeded`
 *  - `error_policy_evidence.rs:221-312` `balance_message_signal` → 内部 `edBalanceSignal`
 *  - `error_policy_evidence.rs:316-321` `scope` → 内部 `edScope`
 *  - `error_policy_evidence.rs:323-345` `reset` / `valid_reset` → 内部 `edResetAt`
 *  - `error_policy_evidence.rs:367-410` `hard_stop` → 内部 `edHardStop`
 *  - 声明规则匹配直接复用同包 [ErrorRules]（`selectDeclaredRule` / `inferDeclaredExceptionKind` /
 *    `matchClassification` / `candidateCodes`），与上游 `config/error_policy_types.rs:266-310`
 *    和 `error_policy_evidence.rs:7-49` 的语义一致，不重复一份实现。
 *
 * 纯 Kotlin：无 I/O、无 Android 依赖、不读时钟；「现在」由调用方以 [ErrorDecisionCore.decide] 的
 * `nowMs` 显式传入，所有输出都由输入决定（同一输入恒得同一结果）。
 *
 * 明确的移植边界（接线时由编排层负责）：
 *  - `decide` / `decide_with` 的全局快照读取（`config::snapshot()`）、插件清单查询
 *    （`plugin_host::error_rules::for_provider`）不在此处，配置与声明由调用方作为参数传入；
 *  - `GatewayError` 适配（`error_policy_evidence.rs:347-365` `detail` / `gateway_class`）、
 *    `for_error`、`plugin_stops`、遥测落库（`error_policy.rs:167-253`）、冷却存储
 *    `remember_cooldown`、路由排除 `exclude_provider` / `exclude_context_exceeded_target`
 *    均未移植（上下文顺延排除已由 `routing/ContextFailover.kt` 覆盖）；
 *  - `ErrorSettings` 的校验、持久化、legacy 迁移（`config/error_policy.rs`、`error_policy_types.rs:208-259`）
 *    不在本文件；[ErrorDecisionSettings] 只承载决策真正读取的字段。
 */
object ErrorDecisionCore {

    /** 默认重发间隔（秒；`error_policy_types.rs` `DEFAULT_RETRY_INTERVAL_SECONDS`）。 */
    const val DEFAULT_INTERVAL_SECONDS: Long = 5L

    /** 限流/配额冷却下限（秒；`ErrorSettings::default` 的 `cooldown_floor_seconds`）。 */
    const val DEFAULT_COOLDOWN_FLOOR_SECONDS: Long = 30L

    /** Protection 冷却的退避起点（秒；`ErrorSettings::default` 的 `backoff_seconds`）。 */
    const val DEFAULT_BACKOFF_SECONDS: Long = 30L

    /** Protection 冷却的退避上限（秒；`ErrorSettings::default` 的 `backoff_cap_seconds`）。 */
    const val DEFAULT_BACKOFF_CAP_SECONDS: Long = 300L

    /** 上下文超限顺延的遥测动作文案（`error_policy.rs:208-210`），与 [routing.ContextFailover.TELEMETRY_REASON] 同文）。 */
    const val CONTEXT_FAILOVER_REASON: String = "上游返回上下文超限，已解除粘滞并顺延切换其他提供商（不冷却原渠道）"

    /** `u64` 上界换算前的秒→毫秒边界：小于 1e11 的数值按秒解释（`error_policy_evidence.rs:329`）。 */
    private const val ED_SECONDS_UPPER: Long = 100_000_000_000L

    /** `valid_reset` 的毫秒上界 `(1 << 53) - 1`（`error_policy_evidence.rs:344`）。 */
    private const val ED_MAX_RESET_AT: Long = 9_007_199_254_740_991L

    /** chrono 可表示的毫秒上界（262143-12-31T23:59:59.999，`from_timestamp_millis` 的有效区间）。 */
    private const val ED_CHRONO_MAX_MILLIS: Long = 8_210_266_876_799_999L

    /** chrono 可表示的毫秒下界（-262144-01-01T00:00:00）。 */
    private const val ED_CHRONO_MIN_MILLIS: Long = -8_334_632_851_200_000L

    // ── 默认规则（`error_policy_types.rs:182-201` `default_rules`）────────────────

    /**
     * 全局默认 9 条规则，顺序与上游 `default_rules()` 一致（RateLimit/Quota/Auth/Balance/
     * Transient/Unsupported/BadRequest/Content/Unknown）。字段逐项对齐，不做「顺手优化」。
     */
    fun defaultRules(): List<ErrorRule> = listOf(
        ErrorRule(
            id = "rate_limit",
            name = "请求限流",
            kind = ErrorKind.RATE_LIMIT,
            statuses = listOf(429),
            action = ErrorAction.SWITCH_ACCOUNT,
            cooldown = CooldownMode.UPSTREAM,
            fallbackSeconds = 60L,
            exponential = false,
            fallbackCapSeconds = 1800L,
            scope = CooldownScope.AUTO,
        ),
        ErrorRule(
            id = "quota",
            name = "额度耗尽",
            kind = ErrorKind.QUOTA,
            statuses = listOf(429),
            action = ErrorAction.SWITCH_ACCOUNT,
            cooldown = CooldownMode.UPSTREAM,
            fallbackSeconds = 600L,
            exponential = true,
            fallbackCapSeconds = 1800L,
            scope = CooldownScope.AUTO,
        ),
        ErrorRule(
            id = "auth",
            name = "登录失效",
            kind = ErrorKind.AUTH,
            statuses = listOf(401),
            action = ErrorAction.REFRESH_THEN_SWITCH,
            cooldown = CooldownMode.FIXED,
            fallbackSeconds = 300L,
            exponential = true,
            fallbackCapSeconds = 1800L,
            scope = CooldownScope.ACCOUNT,
        ),
        ErrorRule(
            id = "balance",
            name = "余额不足",
            kind = ErrorKind.BALANCE,
            statuses = listOf(402),
            action = ErrorAction.SWITCH_ACCOUNT,
            cooldown = CooldownMode.UPSTREAM,
            fallbackSeconds = 600L,
            exponential = true,
            fallbackCapSeconds = 21_600L,
            scope = CooldownScope.ACCOUNT,
        ),
        ErrorRule(
            id = "transient",
            name = "连接或服务异常",
            kind = ErrorKind.TRANSIENT,
            statuses = listOf(408, 500, 502, 503, 504),
            action = ErrorAction.RETRY_THEN_SWITCH,
            cooldown = CooldownMode.PROTECTION,
            fallbackSeconds = 60L,
            exponential = false,
            fallbackCapSeconds = 1800L,
            scope = CooldownScope.AUTO,
        ),
        ErrorRule(
            id = "unsupported",
            name = "能力不支持",
            kind = ErrorKind.UNSUPPORTED,
            statuses = listOf(501),
            action = ErrorAction.SWITCH_PROVIDER,
            cooldown = CooldownMode.DEPRIORITIZE,
            fallbackSeconds = 1800L,
            exponential = false,
            fallbackCapSeconds = 1800L,
            scope = CooldownScope.AUTO,
        ),
        ErrorRule(
            id = "bad_request",
            name = "请求有误",
            kind = ErrorKind.BAD_REQUEST,
            statuses = listOf(400, 413, 422),
            action = ErrorAction.SWITCH_PROVIDER,
            cooldown = CooldownMode.DEPRIORITIZE,
            fallbackSeconds = 1800L,
            exponential = false,
            fallbackCapSeconds = 1800L,
            scope = CooldownScope.AUTO,
        ),
        ErrorRule(
            id = "content",
            name = "内容被拒绝",
            kind = ErrorKind.CONTENT,
            action = ErrorAction.SWITCH_PROVIDER,
            cooldown = CooldownMode.DEPRIORITIZE,
            fallbackSeconds = 1800L,
            exponential = false,
            fallbackCapSeconds = 1800L,
            scope = CooldownScope.PROVIDER,
        ),
        ErrorRule(
            id = "unknown",
            name = "其他错误",
            kind = ErrorKind.UNKNOWN,
            action = ErrorAction.SWITCH_ACCOUNT,
            cooldown = CooldownMode.DEPRIORITIZE,
            fallbackSeconds = 1800L,
            exponential = false,
            fallbackCapSeconds = 1800L,
            scope = CooldownScope.AUTO,
        ),
    )

    // ── 决策入口 ────────────────────────────────────────────────────

    /**
     * 一次上游失败的错误策略决策（`decide_with_declared`，`error_policy.rs:67-162`）。
     *
     * @param status 上游 HTTP 状态码（上游为 `u16`，这里用 `Int` 承接，越界值原样参与比较）
     * @param errorClass 适配器分类出的四档错误（`providers/adapter.rs` `UpstreamErrorClass`）
     * @param provider provider id（用于插件类别数字码映射与声明规则匹配）
     * @param model 请求模型名（用于规则 `model` 条件匹配，原样写入结果）
     * @param nowMs 当前时刻（毫秒）；`reset` 解析与 `QuotaLimited.reset_at` 采纳都以此为准
     * @param body 上游原始 JSON（对象、标量或 [JsonNull] 均可；非对象时证据按缺失处理）
     * @param declared 该 provider 在握手清单里声明的错误策略（[DeclaredErrorPolicy.EMPTY] 表示无声明）
     * @param settings 决策读取的设置子集（默认规则 + 覆盖规则 + 间隔/冷却下限/退避）
     * @param local 是否为网关本地产生的错误
     * @param explicitStop 调用方显式要求停止（源 `explicit_stop`）
     */
    fun decide(
        status: Int,
        errorClass: UpstreamErrorClass,
        provider: String,
        model: String,
        nowMs: Long,
        body: JsonElement = JsonNull,
        declared: DeclaredErrorPolicy = DeclaredErrorPolicy.EMPTY,
        settings: ErrorDecisionSettings = ErrorDecisionSettings(),
        local: Boolean = false,
        explicitStop: Boolean = false,
    ): ErrorDecisionResult {
        val root = body as? JsonObject
        val codes = ErrorRules.candidateCodes(body)
        val code = codes.firstOrNull() ?: ""
        val classified = ErrorRules.matchClassification(declared.classifications, status, codes)
        // v3.7.7：本地单账号请求参数/凭据问题只垫底降权并换同提供商账号，不按请求错误硬停。
        val accountRequestInvalid = code == "account_request_invalid" ||
            codes.any { it == "account_request_invalid" }

        var kind = edKind(provider, errorClass, status, code, codes, declared.classifications)

        // 声明规则反推：Unknown，或 400/403/409 的 BadRequest（但本地参数类错误、单账号校验错误不反推）。
        if ((kind == ErrorKind.UNKNOWN || (status == 400 || status == 403 || status == 409) && kind == ErrorKind.BAD_REQUEST) &&
            !(local && (accountRequestInvalid || code in ED_LOCAL_HARD_STOP_CODES))
        ) {
            ErrorRules.inferDeclaredExceptionKind(declared.rules, settings.overrides, status, codes, provider, model)
                ?.let { kind = it }
        }

        val classifiedSpecific = classified != null &&
            classified.codes.isNotEmpty() &&
            classified.kind != ErrorKind.RATE_LIMIT &&
            classified.kind != ErrorKind.QUOTA &&
            classified.kind != ErrorKind.UNKNOWN
        val isRequestShapeCode = codes.any { it in ED_REQUEST_SHAPE_CODES }
        val balanceFallbackCandidate = kind == ErrorKind.RATE_LIMIT || kind == ErrorKind.QUOTA ||
            kind == ErrorKind.UNKNOWN ||
            (kind == ErrorKind.BAD_REQUEST && status == 400 && !isRequestShapeCode)
        if (!local && !classifiedSpecific && balanceFallbackCandidate && edBalanceSignal(root, errorClass)) {
            kind = ErrorKind.BALANCE
        }

        val selected = ErrorRules.selectDeclaredRule(
            declared.rules,
            settings.overrides,
            kind,
            status,
            codes,
            provider,
            model,
        )
        val resolved = selected?.rule ?: edGlobalRule(settings.rules, kind)
        val ruleSource = selected?.source ?: RuleSource.GLOBAL
        var rule = resolved

        val upstreamScope = edScope(root)
        var scope = when {
            (rule.scope == CooldownScope.AUTO || rule.scope == CooldownScope.MODEL) &&
                upstreamScope == CooldownScope.ACCOUNT -> CooldownScope.ACCOUNT

            rule.scope == CooldownScope.AUTO ->
                if (upstreamScope == CooldownScope.MODEL) classified?.scope ?: upstreamScope else upstreamScope

            else -> rule.scope
        }

        val accountModel = code in ED_ACCOUNT_MODEL_CODES
        val hardStop = explicitStop ||
            edHardStop(status, code, codes) ||
            (ruleSource != RuleSource.OVERRIDE && !accountRequestInvalid && classified?.hardStop == true) ||
            (local && code in ED_LOCAL_HARD_STOP_CODES) ||
            (local && status == 501 && !accountModel && code !in ED_LOCAL_501_EXEMPT_CODES)
        val contextLengthExceeded = !local &&
            !hardStop &&
            kind == ErrorKind.BAD_REQUEST &&
            edContextLengthExceeded(status, codes, root, edClassMessage(errorClass))

        var action = if (hardStop) ErrorAction.RETURN_ERROR else rule.action
        if (contextLengthExceeded && ruleSource != RuleSource.OVERRIDE) {
            action = ErrorAction.SWITCH_PROVIDER
            rule = rule.copy(cooldown = CooldownMode.NONE)
            scope = CooldownScope.MODEL
        }
        if (accountModel) {
            scope = CooldownScope.MODEL
            if (action == ErrorAction.SWITCH_PROVIDER) action = ErrorAction.SWITCH_ACCOUNT
        } else if (accountRequestInvalid) {
            // 单账号发前校验失败：只将当前账号垫底降权，并在同提供商内换下一个可用账号。
            scope = CooldownScope.ACCOUNT
            if (!hardStop && ruleSource != RuleSource.OVERRIDE) {
                if (action == ErrorAction.SWITCH_PROVIDER ||
                    action == ErrorAction.RETRY_THEN_SWITCH ||
                    action == ErrorAction.REFRESH_THEN_SWITCH
                ) {
                    action = ErrorAction.SWITCH_ACCOUNT
                }
                if (rule.cooldown == CooldownMode.NONE) {
                    rule = rule.copy(cooldown = CooldownMode.DEPRIORITIZE)
                }
            }
        } else if (kind == ErrorKind.UNSUPPORTED && rule.scope == CooldownScope.AUTO) {
            scope = CooldownScope.PROVIDER
        }
        if ((kind == ErrorKind.AUTH || kind == ErrorKind.BALANCE) &&
            rule.scope == CooldownScope.AUTO &&
            scope != CooldownScope.PROVIDER
        ) {
            scope = CooldownScope.ACCOUNT
        }
        if (kind != ErrorKind.AUTH && action == ErrorAction.REFRESH_THEN_SWITCH) {
            action = ErrorAction.RETURN_ERROR
        }

        var resetAt = edResetAt(root, nowMs)
        if (errorClass is UpstreamErrorClass.QuotaLimited) {
            val at = errorClass.resetAt
            if (at != null && at > nowMs && at <= ED_MAX_RESET_AT && edValidMillis(at)) {
                resetAt = maxOf(resetAt ?: at, at)
            }
        }

        val intervalMs = edSaturatingMul(rule.intervalSeconds ?: settings.intervalSeconds, 1000L)
        val floorMs = if (kind == ErrorKind.RATE_LIMIT || kind == ErrorKind.QUOTA) {
            edSaturatingMul(settings.cooldownFloorSeconds, 1000L)
        } else {
            0L
        }

        return ErrorDecisionResult(
            rule = rule,
            ruleSource = ruleSource,
            kind = kind,
            action = action,
            scope = scope,
            resetAt = resetAt,
            hardStop = hardStop,
            exception = ruleSource != RuleSource.GLOBAL,
            intervalMs = intervalMs,
            floorMs = floorMs,
            model = model,
            contextLengthExceeded = contextLengthExceeded,
        )
    }

    // ── 决策派生（`error_policy.rs:28-54`）───────────────────────────

    /** 声明规则反推 / 全局兜底：优先启用且 kind 相等的规则，其次 Unknown，再其次首条。 */
    private fun edGlobalRule(rules: List<ErrorRule>, kind: ErrorKind): ErrorRule {
        val pool = rules.ifEmpty { defaultRules() }
        pool.firstOrNull { it.enabled && it.kind == kind }?.let { return it }
        pool.firstOrNull { it.kind == ErrorKind.UNKNOWN }?.let { return it }
        return pool.first()
    }

    // ── 类别推导（`error_policy_evidence.rs:51-94`）─────────────────

    private fun edKind(
        provider: String,
        errorClass: UpstreamErrorClass,
        status: Int,
        code: String,
        codes: List<String>,
        classifications: List<PluginErrorClassification>,
    ): ErrorKind {
        ErrorRules.matchClassification(classifications, status, codes)?.let { return it.kind }
        if (errorClass is UpstreamErrorClass.ContentBlocked) return ErrorKind.CONTENT
        if (errorClass is UpstreamErrorClass.TokenExpired) return ErrorKind.AUTH

        val upstream = when (errorClass) {
            is UpstreamErrorClass.QuotaLimited -> errorClass.upstreamCode
            is UpstreamErrorClass.Fatal -> errorClass.upstreamCode
            else -> null
        } ?: codes.firstNotNullOfOrNull { it.toLongOrNull() }

        if (classifications.isEmpty()) {
            if (provider == "workbuddy" || provider == "workbuddy-intl") {
                when (upstream) {
                    14_003L, 6_001L, 6_002L, 6_005L, 6_006L -> return ErrorKind.TRANSIENT
                    14_001L, 14_012L, 14_013L, 14_014L, 14_018L, 14_019L -> return ErrorKind.QUOTA
                    6_003L, 6_004L -> return ErrorKind.RATE_LIMIT
                    else -> Unit
                }
            }
            if (provider == "zcode" || provider == "zcode-intl") {
                when (upstream) {
                    1_005L, 1_308L, 1_310L -> return ErrorKind.QUOTA
                    1_113L -> return ErrorKind.BALANCE
                    else -> Unit
                }
            }
        }

        if (status == 402 || code in ED_BALANCE_CODES) return ErrorKind.BALANCE
        if (code in ED_QUOTA_CODES) return ErrorKind.QUOTA
        if (code in ED_UNSUPPORTED_CODES || status == 501) return ErrorKind.UNSUPPORTED
        if (code in ED_CONTENT_CODES) return ErrorKind.CONTENT
        if (status == 400 || status == 413 || status == 422 || code in ED_BAD_REQUEST_CODES) {
            return ErrorKind.BAD_REQUEST
        }
        if (status == 429 || errorClass is UpstreamErrorClass.QuotaLimited) return ErrorKind.RATE_LIMIT
        if (status == 408 || status == 500 || status == 502 || status == 503 || status == 504) {
            return ErrorKind.TRANSIENT
        }
        if (status == 401) return ErrorKind.AUTH
        return ErrorKind.UNKNOWN
    }

    // ── 上下文超限（`error_policy_evidence.rs:97-217`）──────────────

    private fun edContextLengthExceeded(
        status: Int,
        codes: List<String>,
        root: JsonObject?,
        classMessage: String,
    ): Boolean {
        if (status == 413) return true
        if (codes.any { edAsciiLower(it) in ED_CONTEXT_CODES }) return true
        if (status != 400 && status != 413 && status != 422) return false

        val parts = edMessageParts(root, classMessage)
        if (parts.isEmpty()) return false

        val lower = edTakeChars(parts.joinToString(" "), 4096).lowercase()
        if (ED_SPECIFIC_PHRASES.any { lower.contains(it) }) return true

        val hasRateOrQuotaWord = ED_RATE_OR_QUOTA_WORDS.any { lower.contains(it) }
        if (!hasRateOrQuotaWord && ED_GENERIC_TOKEN_PHRASES.any { lower.contains(it) }) return true

        val hasMaxTokensExceededCode = codes.any { edAsciiEqualsIgnoreCase(it, "max_tokens_exceeded") }
        return hasMaxTokensExceededCode && ED_MAX_TOKENS_CONTEXT_WORDS.any { lower.contains(it) }
    }

    // ── 余额信号（`error_policy_evidence.rs:221-312`）───────────────

    private fun edBalanceSignal(root: JsonObject?, errorClass: UpstreamErrorClass): Boolean {
        val parts = edMessageParts(root, edClassMessage(errorClass))
        if (parts.isEmpty()) return false
        val lower = edTakeChars(parts.joinToString(" "), 4096).lowercase()
        if (ED_BALANCE_NEGATIONS.any { lower.contains(it) }) return false
        if (ED_BALANCE_RATE_WORDS.any { lower.contains(it) }) return false
        return ED_BALANCE_WORDS.any { lower.contains(it) }
    }

    // ── 上游声明作用域 / reset / 硬停 ───────────────────────────────

    private fun edScope(root: JsonObject?): CooldownScope {
        if (root == null) return CooldownScope.MODEL
        val key = ED_SCOPE_KEYS.firstOrNull { root.containsKey(it) } ?: return CooldownScope.MODEL
        val value = (root[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return CooldownScope.MODEL
        return if (value in ED_ACCOUNT_SCOPE_VALUES) CooldownScope.ACCOUNT else CooldownScope.MODEL
    }

    private fun edResetAt(root: JsonObject?, nowMs: Long): Long? {
        if (root == null) return null
        var latest: Long? = null
        val containers = listOfNotNull(root, root["error"] as? JsonObject, root["detail"] as? JsonObject)
        for (value in containers) {
            for (key in ED_RESET_KEYS) {
                val raw = value[key] ?: continue
                val at = edResetCandidate(raw)?.let { number ->
                    if (number in 1 until ED_SECONDS_UPPER) {
                        if (number > Long.MAX_VALUE / 1000L) null else number * 1000L
                    } else {
                        number
                    }
                }
                if (at != null && edValidReset(at, nowMs)) latest = maxOf(latest ?: at, at)
            }
            for (key in ED_RETRY_AFTER_KEYS) {
                val seconds = edJsonU64(value[key]) ?: continue
                if (seconds > Long.MAX_VALUE / 1000L) continue
                val ms = seconds * 1000L
                if (ms > Long.MAX_VALUE - nowMs && nowMs > 0L) continue
                if (ms < Long.MIN_VALUE - nowMs && nowMs < 0L) continue
                val at = nowMs + ms
                if (edValidReset(at, nowMs)) latest = maxOf(latest ?: at, at)
            }
        }
        return latest
    }

    /** `resetAt` 类字段的候选值：i64 / 十进制字符串 / RFC3339（`error_policy_evidence.rs:327-330`）。 */
    private fun edResetCandidate(raw: JsonElement): Long? {
        edJsonI64(raw)?.let { return it }
        val text = (raw as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        text.toLongOrNull()?.let { return it }
        return try {
            OffsetDateTime.parse(text).toInstant().toEpochMilli()
        } catch (_: Exception) {
            null
        }
    }

    /** `valid_reset`：在未来、不超过 `2^53-1`、且 chrono 能表示（`error_policy_evidence.rs:343-345`）。 */
    private fun edValidReset(at: Long, nowMs: Long): Boolean =
        at > nowMs && at <= ED_MAX_RESET_AT && edValidMillis(at)

    private fun edValidMillis(at: Long): Boolean = at in ED_CHRONO_MIN_MILLIS..ED_CHRONO_MAX_MILLIS

    private fun edHardStop(status: Int, code: String, codes: List<String>): Boolean =
        status == 499 ||
            (code.isNotEmpty() && edMatchesStopCode(code)) ||
            codes.any { edMatchesStopCode(it) }

    private fun edMatchesStopCode(item: String): Boolean =
        item.endsWith("cleanup_unconfirmed") ||
            item.startsWith("claude_session_") ||
            item in ED_HARD_STOP_CODES

    // ── 文本工具 ────────────────────────────────────────────────────

    /** 消息来源：根 `message`、`/error/message`、`/detail/message`，再加分类消息（去重）。 */
    private fun edMessageParts(root: JsonObject?, classMessage: String): List<String> {
        val parts = ArrayList<String>(4)
        for (candidate in arrayOf(
            edJsonString(root, "message"),
            edJsonString(root?.get("error") as? JsonObject, "message"),
            edJsonString(root?.get("detail") as? JsonObject, "message"),
        )) {
            val text = candidate?.let { edTrimRust(it) }
            if (!text.isNullOrEmpty()) parts += text
        }
        val classText = edTrimRust(classMessage)
        if (classText.isNotEmpty() && parts.none { it == classText }) parts += classText
        return parts
    }

    /** 分类消息（四个 variant 都有 `message`；Rust 侧恒为 String，Android 侧 null 视作空串）。 */
    private fun edClassMessage(errorClass: UpstreamErrorClass): String = when (errorClass) {
        is UpstreamErrorClass.QuotaLimited -> errorClass.message
        is UpstreamErrorClass.TokenExpired -> errorClass.message
        is UpstreamErrorClass.ContentBlocked -> errorClass.message
        is UpstreamErrorClass.Fatal -> errorClass.message
    } ?: ""

    /** Rust `str::chars().take(n)`：按 Unicode 标量截断。 */
    private fun edTakeChars(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        var count = 0
        var index = 0
        val sb = StringBuilder()
        while (index < text.length && count < maxChars) {
            val cp = text.codePointAt(index)
            index += Character.charCount(cp)
            sb.appendCodePoint(cp)
            count++
        }
        return sb.toString()
    }

    /** 等价于 Rust `str::trim()`（Unicode White_Space）。 */
    private fun edTrimRust(text: String): String {
        var start = 0
        var end = text.length
        while (start < end) {
            val cp = text.codePointAt(start)
            if (!edIsRustWhitespace(cp)) break
            start += Character.charCount(cp)
        }
        while (end > start) {
            val cp = text.codePointBefore(end)
            if (!edIsRustWhitespace(cp)) break
            end -= Character.charCount(cp)
        }
        return text.substring(start, end)
    }

    private fun edIsRustWhitespace(cp: Int): Boolean = when (cp) {
        0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x20, 0x85, 0xA0, 0x1680,
        0x2000, 0x2001, 0x2002, 0x2003, 0x2004, 0x2005, 0x2006, 0x2007, 0x2008, 0x2009, 0x200A,
        0x2028, 0x2029, 0x202F, 0x205F, 0x3000 -> true

        else -> false
    }

    private fun edAsciiLower(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            sb.append(if (ch in 'A'..'Z') (ch.code + 32).toChar() else ch)
        }
        return sb.toString()
    }

    private fun edAsciiEqualsIgnoreCase(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        for (index in a.indices) {
            if (edAsciiLower(a[index].toString()) != edAsciiLower(b[index].toString())) return false
        }
        return true
    }

    private fun edJsonString(obj: JsonObject?, key: String): String? {
        val primitive = obj?.get(key) as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        return primitive.content
    }

    /** serde `as_i64`：只接受 JSON 整数（浮点 / 字符串返回 null）。 */
    private fun edJsonI64(raw: JsonElement?): Long? {
        val primitive = raw as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        if (!ED_INTEGER_CONTENT.matches(primitive.content)) return null
        return primitive.content.toLongOrNull()
    }

    /** serde `as_u64`：只接受非负 JSON 整数。 */
    private fun edJsonU64(raw: JsonElement?): Long? {
        val primitive = raw as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        if (!ED_UNSIGNED_CONTENT.matches(primitive.content)) return null
        val value = primitive.content.toULongOrNull() ?: return null
        return if (value > Long.MAX_VALUE.toULong()) null else value.toLong()
    }

    private fun edSaturatingMul(a: Long, b: Long): Long {
        if (a <= 0L || b <= 0L) return 0L
        if (a > Long.MAX_VALUE / b) return Long.MAX_VALUE
        return a * b
    }

    // ── 证据常量（逐字对齐 `error_policy_evidence.rs`）──────────────

    private val ED_INTEGER_CONTENT = Regex("^-?(0|[1-9][0-9]*)$")
    private val ED_UNSIGNED_CONTENT = Regex("^(0|[1-9][0-9]*)$")

    private val ED_CONTEXT_CODES = setOf(
        "context_length_exceeded",
        "context_window_exceeded",
        "model_context_window_exceeded",
        "payload_too_large",
        "request_too_large",
        "prompt_too_long",
        "input_too_long",
    )

    private val ED_REQUEST_SHAPE_CODES = setOf(
        "context_length_exceeded",
        "payload_too_large",
        "invalid_prompt",
        "context_window_exceeded",
        "model_context_window_exceeded",
    )

    private val ED_BALANCE_CODES = setOf(
        "insufficient_balance",
        "balance_insufficient",
        "billing_hard_limit_reached",
        "payment_required",
        "credit_balance_exhausted",
        "credit_balance_too_low",
    )

    private val ED_QUOTA_CODES = setOf(
        "quota_exhausted",
        "quota_exceeded",
        "insufficient_quota",
        "usage_limit_reached",
        "monthly_request_count",
        "quota_limit_reached",
        "organization_spend_limit_exceeded",
        "project_spend_limit_exceeded",
        "organization_usage_limit_exceeded",
        "subscription_sharing_usage_limit_exceeded",
    )

    private val ED_UNSUPPORTED_CODES = setOf(
        "account_model_unavailable",
        "account_model_permissions_unknown",
        "model_not_available_for_account",
        "model_not_available",
        "model_not_found",
        "unsupported",
        "no_method",
        "not_implemented",
        "route_not_supported",
        "subscription_sharing_route_not_supported",
        "subscription_sharing_unsupported_capability",
    )

    private val ED_CONTENT_CODES = setOf(
        "content_policy_violation",
        "content_filter",
        "content_blocked",
        "content_policy_rejected",
        "workbuddy_content_blocked",
        "prohibited_content",
        "refusal",
        "safety",
        "runtime_sdk_content",
    )

    private val ED_BAD_REQUEST_CODES = setOf(
        "context_length_exceeded",
        "payload_too_large",
        "invalid_request_error",
        "invalid_request",
        "invalid_prompt",
        "context_window_exceeded",
        "model_context_window_exceeded",
        "request_too_large",
        "prompt_too_long",
        "input_too_long",
    )

    private val ED_ACCOUNT_MODEL_CODES = setOf(
        "account_model_unavailable",
        "account_model_permissions_unknown",
        "model_not_available_for_account",
    )

    private val ED_LOCAL_HARD_STOP_CODES = setOf(
        "bad_params",
        "plugin_request_too_large",
        "web_tools_invalid_request",
    )

    private val ED_LOCAL_501_EXEMPT_CODES = setOf(
        "unsupported",
        "no_method",
        "not_implemented",
        "route_not_supported",
        "subscription_sharing_route_not_supported",
        "subscription_sharing_unsupported_capability",
    )

    private val ED_HARD_STOP_CODES = setOf(
        "validation_required",
        "tabbit_submission_unconfirmed",
        "tabbit_account_changed",
        "tabbit_state_conflict",
        "claude_response_started",
        "account_origin_authorization_required",
        "plugin_busy",
        "gateway_busy",
        "account_busy",
        "account_queue_full",
        "gateway_shutting_down",
        "plugin_response_started",
        "plugin_resource_limit",
        "plugin_protocol_error",
        "plugin_trap",
        "native_helper_not_authorized",
        "native_helper_unavailable",
        "request_replay_blocked",
        "web_tools_invalid_request",
        "gateway_capability_missing",
        "aborted",
        "cancelled",
        "upstream_submission_unconfirmed",
        "runtime_invalid_error_metadata",
        "runtime_protocol_error",
        "runtime_stream_interrupted",
        "runtime_classification_unavailable",
        "runtime_transport_unavailable",
        "network_cleanup_unconfirmed",
        "builtin_runtime_error",
        "runtime_sdk_content",
        "image_output_uncertain",
        "image_result_uncertain",
        "image_download_failed",
        "codar_image_uncertain",
        "invalid_prompt",
    )

    private val ED_SPECIFIC_PHRASES = listOf(
        "maximum context length",
        "context length exceeded",
        "context_length_exceeded",
        "context window exceeded",
        "context_window_exceeded",
        "exceeds the model's maximum context",
        "exceeds maximum context",
        "exceed context limit",
        "exceeds context limit",
        "exceeds the context window",
        "exceeds the maximum number of tokens",
        "input token count",
        "payload size exceeds",
        "range of input length",
        "input text may be too long",
        "prompt is too long",
        "input is too long",
        "input length and max_tokens exceed",
        "maximum prompt length",
        "上下文长度超",
        "超出上下文",
        "超过上下文",
        "上下文超限",
        "上下文过长",
        "超过最大上下文",
        "超出最大上下文",
        "超过最大输入",
        "超出最大输入",
        "输入长度超",
        "输入过长",
        "提示词过长",
    )

    private val ED_RATE_OR_QUOTA_WORDS = listOf(
        "rate limit",
        "ratelimit",
        "too many requests",
        "per minute",
        "per day",
        "daily",
        "monthly",
        "tpm",
        "quota",
        "限流",
        "过于频繁",
        "频率",
        "每分钟",
        "每日",
        "每月",
    )

    private val ED_GENERIC_TOKEN_PHRASES = listOf("too many tokens", "token limit exceeded")

    private val ED_MAX_TOKENS_CONTEXT_WORDS = listOf("context", "prompt", "input", "上下文", "输入")

    private val ED_BALANCE_NEGATIONS = listOf(
        "不是余额不足",
        "非余额不足",
        "并非余额不足",
        "不是积分不足",
        "不是积分余额不足",
        "不是账号额度不足",
        "不是额度不足",
        "not insufficient",
        "not a balance",
    )

    private val ED_BALANCE_RATE_WORDS = listOf(
        "rate limit",
        "ratelimit",
        "too many requests",
        "too many",
        "限流",
        "过于频繁",
        "频率",
        "rpm",
        "tpm",
        "qps",
        "并发",
    )

    private val ED_BALANCE_WORDS = listOf(
        "上游返回 402",
        "上游返回 http 402",
        "http 402",
        "status 402",
        "status: 402",
        "\"status\":402",
        "payment required",
        "payment_required",
        "积分余额不足",
        "余额不足",
        "积分不足",
        "积分已用完",
        "积分耗尽",
        "没有可用积分",
        "可用积分为 0",
        "欠费",
        "余额已用完",
        "余额耗尽",
        "insufficient balance",
        "insufficient_balance",
        "insufficient credit",
        "insufficient_credit",
        "credit balance",
        "credits exhausted",
        "credit exhausted",
        "out of credit",
        "no credit",
        "billing hard limit",
    )

    private val ED_SCOPE_KEYS = listOf("credentialScope", "credential_scope", "scope")

    private val ED_ACCOUNT_SCOPE_VALUES = setOf(
        "provider",
        "account",
        "credential",
        "subscription",
        "oauth",
        "token",
    )

    private val ED_RESET_KEYS = listOf("resetAt", "reset_at", "resetsAt", "resets_at")

    private val ED_RETRY_AFTER_KEYS = listOf("retryAfterSecs", "retry_after_secs", "resets_in_seconds", "retryAfter")
}

/**
 * 决策读取的设置子集（对应 `config/error_policy_types.rs:104` `ErrorSettings` 中被
 * `error_policy.rs` 读取的字段）。
 *
 * 与 `ProviderLoopBudget.kt` 里的 [ErrorSettings] 是**互补**关系而非替代：那一份只承载预算
 * （resends / switches / intervalSeconds / waitBudgetSeconds），本文件不改动它（既有文件保持只读）。
 * 接线时由编排层把两边的字段合并成一份配置快照，或让本类型引用同一持久化模型。
 */
data class ErrorDecisionSettings(
    /** 全局规则表；默认 [ErrorDecisionCore.defaultRules]（上游 `rules`）。 */
    val rules: List<ErrorRule> = ErrorDecisionCore.defaultRules(),
    /** 管理员覆盖规则（上游 `overrides`）；优先于插件规则与全局规则。 */
    val overrides: List<ErrorRule> = emptyList(),
    /** 全局重发间隔（秒；上游 `interval_seconds`，默认 5）。 */
    val intervalSeconds: Long = ErrorDecisionCore.DEFAULT_INTERVAL_SECONDS,
    /** 限流/配额冷却下限（秒；上游 `cooldown_floor_seconds`，默认 30）。 */
    val cooldownFloorSeconds: Long = ErrorDecisionCore.DEFAULT_COOLDOWN_FLOOR_SECONDS,
    /** Protection 冷却是否启用退避（上游 `backoff`，默认 true）。 */
    val backoff: Boolean = true,
    /** 退避起点（秒；上游 `backoff_seconds`，默认 30）。 */
    val backoffSeconds: Long = ErrorDecisionCore.DEFAULT_BACKOFF_SECONDS,
    /** 退避上限（秒；上游 `backoff_cap_seconds`，默认 300）。 */
    val backoffCapSeconds: Long = ErrorDecisionCore.DEFAULT_BACKOFF_CAP_SECONDS,
)

/**
 * 一次错误策略决策的结果（源 `core/upstream/error_policy.rs:13-26` `ErrorDecision`）。
 *
 * 与 `ProviderLoopBudget.kt` 的 [ErrorDecision]（只含 `rule` / `intervalMs` 的预算切片）分属两层：
 * 本类型是完整决策面，接线时应由编排层把预算可见字段投影过去，而不是并行维护两份决策。
 */
data class ErrorDecisionResult(
    /** 生效规则（可能是默认规则、插件规则或覆盖规则；动作/冷却/作用域已按上游改写）。 */
    val rule: ErrorRule,
    /** 生效规则来源（`RuleSource.OVERRIDE` / `PLUGIN` / `GLOBAL`）。 */
    val ruleSource: RuleSource,
    /** 错误类别。 */
    val kind: ErrorKind,
    /** 决策动作。 */
    val action: ErrorAction,
    /** 冷却作用域（已按上游正文与规则收敛）。 */
    val scope: CooldownScope,
    /** 上游给出的恢复时刻（毫秒），无则 null。 */
    val resetAt: Long?,
    /** 硬停：不重发、不换号、不冷却，直接返回。 */
    val hardStop: Boolean,
    /** 是否来自插件/覆盖的「例外」规则（非全局规则）。 */
    val exception: Boolean,
    /** 生效的重发间隔（毫秒；规则覆盖优先，否则全局基线）。 */
    val intervalMs: Long,
    /** 限流/配额冷却下限（毫秒；其余类别为 0）。 */
    val floorMs: Long,
    /** 请求模型名（原样透传，供日志/遥测）。 */
    val model: String,
    /** 上游真实返回上下文超限的门闸结果（不受覆盖规则影响）。 */
    val contextLengthExceeded: Boolean,
) {
    /** 源 `retries()`：非硬停且动作为先重发再换号。 */
    fun retries(): Boolean = !hardStop && action == ErrorAction.RETRY_THEN_SWITCH

    /** 源 `refreshes()`：非硬停且动作为续期后换号。 */
    fun refreshes(): Boolean = !hardStop && action == ErrorAction.REFRESH_THEN_SWITCH

    /** 源 `switches()`：非硬停且动作不是直接返回错误。 */
    fun switches(): Boolean = !hardStop && action != ErrorAction.RETURN_ERROR

    /** 源 `skips_provider()`：作用域为 Provider 或动作是跳过提供商。 */
    fun skipsProvider(): Boolean =
        scope == CooldownScope.PROVIDER || action == ErrorAction.SWITCH_PROVIDER

    /** 源 `deprioritizes()`：非硬停且规则冷却模式为降权。 */
    fun deprioritizes(): Boolean = !hardStop && rule.cooldown == CooldownMode.DEPRIORITIZE

    /** 源 `cooldown()`：非硬停且冷却模式不是 None/Deprioritize。 */
    fun cooldown(): Boolean =
        !hardStop && rule.cooldown != CooldownMode.NONE && rule.cooldown != CooldownMode.DEPRIORITIZE

    /**
     * 源 `cooldown_rule(settings)`（`error_policy.rs:35-45`）：不需要冷却返回 null；
     * Protection 冷却在退避开关关闭时返回 null，否则用全局退避参数覆盖并强制指数退避。
     */
    fun cooldownRule(settings: ErrorDecisionSettings = ErrorDecisionSettings()): ErrorRule? {
        if (!cooldown()) return null
        var result = rule
        if (result.cooldown == CooldownMode.PROTECTION) {
            if (!settings.backoff) return null
            result = result.copy(
                fallbackSeconds = settings.backoffSeconds,
                fallbackCapSeconds = settings.backoffCapSeconds,
                exponential = true,
            )
        }
        return result
    }

    /**
     * 源 `retry_delay(suggested)`（`error_policy.rs:46-53`）：`max(interval, suggested, 到 reset 的剩余)`；
     * 规则冷却为 None 时不计 reset 剩余。上游读时钟，这里由调用方传入 `nowMs` 保持纯函数。
     */
    fun retryDelay(suggestedMs: Long, nowMs: Long): Long {
        val required = if (rule.cooldown == CooldownMode.NONE) {
            0L
        } else {
            val at = resetAt ?: return maxOf(intervalMs, suggestedMs.coerceAtLeast(0L))
            when {
                at <= nowMs -> 0L
                at - nowMs < 0L -> Long.MAX_VALUE
                else -> at - nowMs
            }
        }
        return maxOf(intervalMs, suggestedMs.coerceAtLeast(0L), required)
    }

    /** 源 `note(...)` 的动作文案（`error_policy.rs:207-253`；遥测 payload 与落库由调用方负责）。 */
    val actionText: String
        get() = if (contextLengthExceeded && switches()) {
            ErrorDecisionCore.CONTEXT_FAILOVER_REASON
        } else {
            when (action) {
                ErrorAction.SWITCH_ACCOUNT -> "直接换账号"
                ErrorAction.RETRY_THEN_SWITCH -> "先重发，再换账号"
                ErrorAction.REFRESH_THEN_SWITCH -> "续期一次，失败再换号"
                ErrorAction.SWITCH_PROVIDER -> "跳过提供商"
                ErrorAction.RETURN_ERROR -> "直接返回错误"
            }
        }
}
