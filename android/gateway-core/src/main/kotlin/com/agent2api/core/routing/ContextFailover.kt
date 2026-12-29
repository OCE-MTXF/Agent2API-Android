package com.agent2api.core.routing

import com.agent2api.core.CooldownMode
import com.agent2api.core.CooldownScope
import com.agent2api.core.ErrorAction
import com.agent2api.core.ErrorKind
import com.agent2api.core.GatewayJson
import com.agent2api.core.RuleSource
import com.agent2api.core.UpstreamRotation
import com.agent2api.core.copyWith
import com.agent2api.core.jsonNumber
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 上游**上下文长度超限顺延**（context-length failover）的纯判定内核。
 *
 * 对应上游 Agent2API v3.7.6（`desktop-tauri/src-tauri/server/src/server/core/upstream/`）：
 *   - `error_policy_evidence.rs:7-27`  `candidate_codes`            → [candidateCodes]
 *   - `error_policy_evidence.rs:33-49` `match_classification`       → 由调用方解析后以 [Failure.declaredKind] 传入（不重复实现）
 *   - `error_policy_evidence.rs:51-94` `kind`（与上下文判定相关的子集） → [classify] 里的 softKind
 *   - `error_policy_evidence.rs:97-217` `is_context_length_exceeded` → [isContextLengthExceeded]
 *   - `error_policy_evidence.rs:367-410` `hard_stop`                → [isHardStop]
 *   - `error_policy.rs:119-136`        `context_length_exceeded` 门闸与「SwitchProvider / 不冷却 / Model 作用域」改写 → [decide]
 *   - `error_policy.rs:208-210`        遥测动作文案                 → [TELEMETRY_REASON]
 *   - `error_policy.rs:283-309`        `exclude_context_exceeded_target`（同家同模型排除）→ [excludedAttemptKeys]
 *   - `error_policy_finish.rs:127-136` 用失败目标声明窗口作 preview floor → [floorFor] / [noteFloor]
 *   - `provider_loop/queue.rs:607-618` `note_context_failover`（floor 取历史最大值，未知记 0）→ [noteFloor]
 *   - `rotate.rs:184-233`              `rerank_for_context_failover*` → 已在 `UpstreamRotation` 实现，这里只做委托 [rerankAfterFailover]
 *   - `rotate.rs:431-437`              决策快照写 `contextFailoverFloor` → [attachFloor]
 *
 * 语义一句话：**上游真的返回上下文超限（400/413/422 + 文本/错误码证据）时，不惩罚原渠道、
 * 不冷却原账号，而是跳过当前目标顺延试下一个（更大窗口）目标；失败目标的声明窗口作为
 * floor，用于把声明窗口更大的候选排到前面，且本请求内只增不减。**
 *
 * 本对象只做纯函数：不读目录、不写冷却、不碰 HTTP。目录查询、重试循环、排除名单落库
 * 都由接入层负责；输入统一投影成 [Failure] / [Candidate]。
 *
 * 明确的移植边界（见 `reports/context-failover-core.md`）：
 *   - 不移植插件清单声明的分类/规则解析（`ErrorRules.kt` 已覆盖解析部分；本对象只接收已解析结果：
 *     [Failure.declaredKind] / [Failure.declaredHardStop] 与 [RuleSource]）。
 *   - 不移植 provider 专属数字码映射（workbuddy / zcode），由上游适配层在 [Failure.declaredKind] 里给出。
 *   - `UpstreamErrorClass::QuotaLimited / ContentBlocked / TokenExpired` 的类别兜底由调用方通过
 *     [Failure.declaredKind] 表达（如 ContentBlocked → [ErrorKind.CONTENT]，TokenExpired → [ErrorKind.AUTH]）。
 */
object ContextFailover {

    /**
     * 上下文超限顺延的遥测动作文案（`error_policy.rs:208-210`）：
     * `context_length_exceeded && switches()` 时的固定提示。
     */
    const val TELEMETRY_REASON = "上游返回上下文超限，已解除粘滞并顺延切换其他提供商（不冷却原渠道）"

    /** 选路决策快照里写入声明窗口 floor 的键（`rotate.rs:436` `decision["contextFailoverFloor"]`）。 */
    const val FLOOR_DECISION_KEY = "contextFailoverFloor"

    /** 候选错误码的来源键，顺序即优先级（`error_policy_evidence.rs:9`）。 */
    private val CANDIDATE_CODE_KEYS = listOf(
        "providerCode", "provider_code", "code", "upstreamCode", "upstream_code", "type",
    )

    /** 文本形态错误码的最大字节数（Rust `text.len() <= 256`，按 UTF-8 字节计）。 */
    private const val CODE_MAX_UTF8_BYTES = 256

    /** 合并后消息参与匹配的最大字符数（Rust `.chars().take(4096)`）。 */
    private const val MESSAGE_MAX_CHARS = 4096

    /** 直接判定的上下文窗口错误码（小写比较；`error_policy_evidence.rs:106-119`）。 */
    private val CONTEXT_CODES = setOf(
        "context_length_exceeded",
        "context_window_exceeded",
        "model_context_window_exceeded",
        "payload_too_large",
        "request_too_large",
        "prompt_too_long",
        "input_too_long",
    )

    /** `evidence::kind` 归为 BadRequest 的错误码（`error_policy_evidence.rs:87-89`）。 */
    private val BAD_REQUEST_CODES = setOf(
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

    /** `evidence::kind` 的早些分支：余额 / 配额 / 不可用 / 内容（顺序与原函数一致）。 */
    private val BALANCE_CODES = setOf(
        "insufficient_balance",
        "balance_insufficient",
        "billing_hard_limit_reached",
        "payment_required",
        "credit_balance_exhausted",
        "credit_balance_too_low",
    )

    private val QUOTA_CODES = setOf(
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

    private val UNSUPPORTED_CODES = setOf(
        "unsupported",
        "no_method",
        "not_implemented",
        "route_not_supported",
        "subscription_sharing_route_not_supported",
        "subscription_sharing_unsupported_capability",
    )

    private val CONTENT_CODES = setOf(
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

    /** 账号-模型不可用类错误码：本地 501 不硬停、并改写作用域（`error_policy.rs:119,124`）。 */
    private val ACCOUNT_MODEL_CODES = setOf(
        "account_model_unavailable",
        "account_model_permissions_unknown",
        "model_not_available_for_account",
    )

    /** 本地 413/501 硬停豁免用的错误码（`error_policy.rs:124-125`）。 */
    private val LOCAL_501_EXEMPT_CODES = setOf(
        "unsupported",
        "no_method",
        "not_implemented",
        "route_not_supported",
        "subscription_sharing_route_not_supported",
        "subscription_sharing_unsupported_capability",
    )

    /** 本地错误硬停的错误码（`error_policy.rs:123`）。 */
    private val LOCAL_HARD_STOP_CODES = setOf(
        "bad_params",
        "plugin_request_too_large",
        "web_tools_invalid_request",
    )

    /** `evidence::hard_stop` 的精确清单（`error_policy_evidence.rs:371-407`）。 */
    private val HARD_STOP_CODES = setOf(
        "validation_required",
        "tabbit_submission_unconfirmed",
        "tabbit_account_changed",
        "tabbit_state_conflict",
        "claude_response_started",
        "account_origin_authorization_required",
        "plugin_busy",
        "gateway_busy",
        "account_busy",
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

    /** 上下文超限专用短语（小写比较；`error_policy_evidence.rs:146-178`，顺序原样保留）。 */
    private val SPECIFIC_PHRASES = listOf(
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

    /** 限流 / 配额措辞：出现时通用 token 短语不算上下文超限（`error_policy_evidence.rs:184-200`）。 */
    private val RATE_OR_QUOTA_WORDS = listOf(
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

    /** 无限流措辞时才生效的通用 token 短语（`error_policy_evidence.rs:204`）。 */
    private val GENERIC_TOKEN_PHRASES = listOf("too many tokens", "token limit exceeded")

    /** `max_tokens_exceeded` 错误码需要消息里同时出现其中任一词（`error_policy_evidence.rs:214`）。 */
    private val MAX_TOKENS_CONTEXT_WORDS = listOf("context", "prompt", "input", "上下文", "输入")

    private val INTEGER_LITERAL = Regex("^-?\\d+$")

    // ── 决策输入 ────────────────────────────────────────────────────

    /**
     * 一次上游失败的判定输入（投影自 `GatewayError` / `UpstreamException` / 适配器分类结果）。
     *
     * @param status HTTP 状态码（上游原始状态）
     * @param body 上游原始 JSON 对象（`UpstreamException.body` 是文本，可先用 [parseBody] 解析；解析失败传 null）
     * @param classMessage 适配器分类出的消息（`UpstreamErrorClass.*.message`；Android 即 `adapter.classifyError(...)` 的 `message`）
     * @param local 是否为网关本地产生的错误（本地 413/501 不触发上下文顺延）
     * @param explicitStop 调用方显式要求停止（规则 `hard_stop`，源 `explicit_stop`）
     * @param declaredHardStop 已解析的插件分类是否声明硬停（源 `classified.is_some_and(|c| c.hard_stop)`；`Override` 来源时忽略）
     * @param declaredKind 已解析的插件分类声明的错误类别（源 `match_classification` 的 kind；Android 无此层时传 null）
     */
    data class Failure(
        val status: Int,
        val body: JsonObject? = null,
        val classMessage: String? = null,
        val local: Boolean = false,
        val explicitStop: Boolean = false,
        val declaredHardStop: Boolean = false,
        val declaredKind: ErrorKind? = null,
    )

    /**
     * 分类结果（判定证据，不含动作）。
     *
     * - [codes]：按 [CANDIDATE_CODE_KEYS] × 根/`error`/`detail` 顺序收集的候选错误码；
     * - [code]：机器码 = [codes] 第一个（源 `machine_code`），无则空串；
     * - [kind]：错误类别（`evidence::kind` 的上下文相关子集，见 [classify] 说明）；
     * - [hardStop]：硬停（本地参数错误 / 证据清单 / 499 / 显式停止 / 插件分类硬停）；
     * - [rawSignal]：`is_context_length_exceeded` 的原始谓词结果（不看 local / hardStop / kind）；
     * - [contextLengthExceeded]：源 `ErrorDecision.context_length_exceeded` 门闸：
     *   `!local && !hardStop && kind == BadRequest && rawSignal`。
     */
    data class Classification(
        val status: Int,
        val codes: List<String>,
        val code: String,
        val kind: ErrorKind,
        val local: Boolean,
        val hardStop: Boolean,
        val rawSignal: Boolean,
        val contextLengthExceeded: Boolean,
    )

    /**
     * 顺延决策（`ErrorDecision` 中与上下文超限相关的切片）。
     *
     * 只有 [applicable] 为真时才改写动作；否则普通规则/现有分类照常处理。
     * 对应源 `error_policy.rs:126-136`：
     * ```
     * let context_length_exceeded = !local && !hard_stop && kind == BadRequest && is_context_length_exceeded(...);
     * if context_length_exceeded && rule_source != RuleSource::Override {
     *     action = ErrorAction::SwitchProvider;
     *     rule.cooldown = CooldownMode::None;
     *     scope = CooldownScope::Model;
     * }
     * ```
     *
     * @param applicable 是否触发上下文超限改写（= 门闸为真且规则来源不是 [RuleSource.OVERRIDE]）
     * @param action 改写后的动作（仅 applicable 时非空：恒为 [ErrorAction.SWITCH_PROVIDER]）
     * @param cooldown 改写后的冷却模式（仅 applicable 时非空：恒为 [CooldownMode.NONE]）
     * @param scope 改写后的冷却作用域（仅 applicable 时非空：恒为 [CooldownScope.MODEL]）
     * @param reason 遥测动作文案（仅 applicable 时非空：[TELEMETRY_REASON]）
     * @param floor 失败目标的声明上下文窗口（源 `declared_max_input_tokens_for_target(...).unwrap_or(0)`；未知为 0）
     * @param classification 分类证据
     */
    data class Decision(
        val applicable: Boolean,
        val action: ErrorAction?,
        val cooldown: CooldownMode?,
        val scope: CooldownScope?,
        val reason: String,
        val floor: Long,
        val classification: Classification,
    ) {
        /** 源 `ErrorDecision.context_length_exceeded`（门闸结果，不受 Override 影响）。 */
        val contextLengthExceeded: Boolean get() = classification.contextLengthExceeded

        /** 源 `switches()`：本切片里仅 applicable 时为真。 */
        val switches: Boolean get() = applicable

        /** 源 `skips_provider()`：Action==SwitchProvider 或 Scope==Provider；本切片里恒等于 applicable。 */
        val skipsProvider: Boolean get() = applicable

        /** 源 `deprioritizes()`：改写后 cooldown=None，恒为假；仅 applicable 时有定义。 */
        val deprioritizes: Boolean? get() = if (applicable) false else null

        /** 源 `cooldown()`：改写后 cooldown=None，恒为假；仅 applicable 时有定义。 */
        val cooldowns: Boolean? get() = if (applicable) false else null
    }

    /** 排他规则的一条候选目标（投影自路由组里的账号/target：`(provider, 上游真名)`）。 */
    data class Candidate(
        val attemptKey: String,
        val provider: String,
        val upstreamModel: String,
    )

    // ── 输入解析 ────────────────────────────────────────────────────

    /** 把 `UpstreamException.body` 这类原始文本解析成 JSON 对象；非对象或解析失败返回 null。 */
    fun parseBody(raw: String?): JsonObject? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        return try {
            GatewayJson.parseToJsonElement(text) as? JsonObject
        } catch (_: Exception) {
            null
        }
    }

    /** 便捷构造：直接从原始响应文本构造 [Failure]（`body` 文本 → JSON 对象）。 */
    fun failureFromRawBody(
        status: Int,
        rawBody: String?,
        classMessage: String? = null,
        local: Boolean = false,
        explicitStop: Boolean = false,
        declaredHardStop: Boolean = false,
        declaredKind: ErrorKind? = null,
    ): Failure = Failure(
        status = status,
        body = parseBody(rawBody),
        classMessage = classMessage,
        local = local,
        explicitStop = explicitStop,
        declaredHardStop = declaredHardStop,
        declaredKind = declaredKind,
    )

    // ── 错误码收集 ──────────────────────────────────────────────────

    /**
     * 候选错误码收集（`candidate_codes`，`error_policy_evidence.rs:7-27`）。
     *
     * 顺序：外层按键 `providerCode, provider_code, code, upstreamCode, upstream_code, type`，
     * 内层按容器 `根对象, /error, /detail`。字符串须非空、UTF-8 字节数 ≤ 256、无控制字符；
     * 整数（JSON number）转十进制文本参与去重。结果保序去重（按字符串精确比较）。
     */
    fun candidateCodes(body: JsonObject?): List<String> {
        if (body == null) return emptyList()
        val codes = ArrayList<String>()
        val containers: List<JsonObject> = listOfNotNull(
            body,
            body["error"] as? JsonObject,
            body["detail"] as? JsonObject,
        )
        for (key in CANDIDATE_CODE_KEYS) {
            for (container in containers) {
                val raw = container[key] ?: continue
                if (raw !is JsonPrimitive) continue
                if (raw.isString) {
                    val text = raw.content
                    if (text.isEmpty()) continue
                    if (text.toByteArray(Charsets.UTF_8).size > CODE_MAX_UTF8_BYTES) continue
                    if (text.any { isControlChar(it) }) continue
                    appendUnique(codes, text)
                } else {
                    val text = raw.content
                    if (!INTEGER_LITERAL.matches(text)) continue
                    val number = text.toLongOrNull() ?: continue
                    appendUnique(codes, number.toString())
                }
            }
        }
        return codes
    }

    // ── 分类谓词 ────────────────────────────────────────────────────

    /**
     * 上游是否真的返回了上下文/输入长度超限（`is_context_length_exceeded`，`error_policy_evidence.rs:97-217`）。
     *
     * 判定顺序（与源逐行一致）：
     *  1. HTTP 413 → 恒真（"Request Entity Too Large"，通常无正文）；
     *  2. 任一错误码（小写后）∈ [CONTEXT_CODES] → 真；
     *  3. 状态不是 400/413/422 → 假（消息不再参与匹配）；
     *  4. 收集消息：根 `message`、`/error/message`、`/detail/message`（trim 后非空），
     *     再把 [classMessage]（trim 后非空且尚未出现）追加；全空 → 假；
     *  5. 拼接（空格）、截断 4096 字符、转小写；
     *  6. 命中任一 [SPECIFIC_PHRASES] → 真；
     *  7. 无限流/配额措辞（[RATE_OR_QUOTA_WORDS]）且命中 [GENERIC_TOKEN_PHRASES] → 真；
     *  8. 有 `max_tokens_exceeded` 错误码（ASCII 忽略大小写）且消息含 [MAX_TOKENS_CONTEXT_WORDS] 任一词 → 真；
     *  9. 否则假。
     */
    fun isContextLengthExceeded(
        status: Int,
        codes: List<String>,
        body: JsonObject?,
        classMessage: String? = null,
    ): Boolean {
        if (status == 413) return true
        if (codes.any { it.lowercase() in CONTEXT_CODES }) return true
        if (status != 400 && status != 413 && status != 422) return false

        val parts = ArrayList<String>()
        for (candidate in arrayOf(
            stringField(body, "message"),
            stringField(body?.get("error") as? JsonObject, "message"),
            stringField(body?.get("detail") as? JsonObject, "message"),
        )) {
            val text = candidate?.trim()
            if (!text.isNullOrEmpty()) parts += text
        }
        val classText = classMessage?.trim()
        if (!classText.isNullOrEmpty() && parts.none { it == classText }) parts += classText
        if (parts.isEmpty()) return false

        val lower = parts.joinToString(" ").take(MESSAGE_MAX_CHARS).lowercase()
        if (SPECIFIC_PHRASES.any { lower.contains(it) }) return true

        val hasRateOrQuotaWord = RATE_OR_QUOTA_WORDS.any { lower.contains(it) }
        if (!hasRateOrQuotaWord && GENERIC_TOKEN_PHRASES.any { lower.contains(it) }) return true

        val hasMaxTokensExceededCode = codes.any { asciiEqualsIgnoreCase(it, "max_tokens_exceeded") }
        return hasMaxTokensExceededCode && MAX_TOKENS_CONTEXT_WORDS.any { lower.contains(it) }
    }

    /**
     * 证据层硬停（`hard_stop(status, code, codes)`，`error_policy_evidence.rs:367-410`）：
     * 状态 499，或任一错误码命中硬停清单 / 以 `cleanup_unconfirmed` 结尾 / 以 `claude_session_` 开头。
     * 注意 `invalid_prompt` 在硬停清单里，因此即使消息含 "too long" 也不会触发上下文顺延。
     */
    fun isHardStop(status: Int, codes: List<String>): Boolean =
        status == 499 || codes.any { matchesStopCode(it) }

    /**
     * 完整分类（`decide_with_declared` 前半段 + 上下文门闸，`error_policy.rs:71-129` 的相关子集）。
     *
     * 类别 [Classification.kind] 的推导顺序（[Failure.declaredKind] 为空时）：
     *   402 或余额码 → Balance；配额码 → Quota；不可用码或 501 → Unsupported；内容码 → Content；
     *   (状态 400/413/422 或 BadRequest 码) → BadRequest；429 → RateLimit；408/500/502/503/504 → Transient；
     *   401 → Auth；其余 Unknown。
     *
     * 硬停 [Classification.hardStop] 的组成（`error_policy.rs:120-125`）：
     *   [Failure.explicitStop] || [isHardStop] || ([Failure.declaredHardStop] 且 ruleSource != Override)
     *   || (local 且机器码 ∈ bad_params / plugin_request_too_large / web_tools_invalid_request)
     *   || (local 且 501 且机器码不是账号-模型不可用码、也不在 501 豁免清单里)。
     *
     * @param ruleSource 生效规则来源（供 `declaredHardStop` 与硬停判定；默认 [RuleSource.GLOBAL]）
     */
    fun classify(failure: Failure, ruleSource: RuleSource = RuleSource.GLOBAL): Classification {
        val codes = candidateCodes(failure.body)
        val code = codes.firstOrNull() ?: ""
        val kind = kindFor(failure, code)
        val hardStop = failure.explicitStop ||
            isHardStop(failure.status, codes) ||
            (ruleSource != RuleSource.OVERRIDE && failure.declaredHardStop) ||
            (failure.local && code in LOCAL_HARD_STOP_CODES) ||
            (failure.local && failure.status == 501 && code !in ACCOUNT_MODEL_CODES && code !in LOCAL_501_EXEMPT_CODES)
        val rawSignal = isContextLengthExceeded(failure.status, codes, failure.body, failure.classMessage)
        val flag = !failure.local && !hardStop && kind == ErrorKind.BAD_REQUEST && rawSignal
        return Classification(
            status = failure.status,
            codes = codes,
            code = code,
            kind = kind,
            local = failure.local,
            hardStop = hardStop,
            rawSignal = rawSignal,
            contextLengthExceeded = flag,
        )
    }

    // ── 顺延决策 ────────────────────────────────────────────────────

    /**
     * 上下文超限顺延决策（`error_policy.rs:126-136`）。
     *
     * 触发条件（全部满足）：非本地错误、非硬停、类别为 BadRequest、证据谓词为真、
     * 且生效规则来源不是 [RuleSource.OVERRIDE]（上游把「覆盖规则」视为显式意图，不改写）。
     *
     * 触发后的改写：`action = SWITCH_PROVIDER`（跳过当前提供商/目标）、
     * `cooldown = NONE`（不冷却、不降权原渠道，小上下文请求仍可正常用它）、
     * `scope = MODEL`；遥测提示 [TELEMETRY_REASON]。
     *
     * 不触发时返回 `applicable = false`，动作/冷却/作用域字段为 null（保持现有规则行为），
     * [Decision.floor] 仍按失败目标的声明窗口给出（0 表示未知）。
     *
     * @param failure 失败输入
     * @param declaredMaxInputTokens 失败目标（provider + 上游真名，回落请求名）的声明窗口；
     *        接入层用 `UpstreamRotation.declaredMaxInputTokensForTarget(...)` 取值，未知传 null
     * @param ruleSource 生效规则来源；仅 [RuleSource.OVERRIDE] 会抑制改写
     */
    fun decide(
        failure: Failure,
        declaredMaxInputTokens: Long? = null,
        ruleSource: RuleSource = RuleSource.GLOBAL,
    ): Decision {
        val classification = classify(failure, ruleSource)
        val applicable = classification.contextLengthExceeded && ruleSource != RuleSource.OVERRIDE
        return Decision(
            applicable = applicable,
            action = if (applicable) ErrorAction.SWITCH_PROVIDER else null,
            cooldown = if (applicable) CooldownMode.NONE else null,
            scope = if (applicable) CooldownScope.MODEL else null,
            reason = if (applicable) TELEMETRY_REASON else "",
            floor = floorFor(declaredMaxInputTokens),
            classification = classification,
        )
    }

    /** 失败目标的声明窗口（u64 口径）：未知或非正值记 0（源 `unwrap_or(0)`）。 */
    fun floorFor(declaredMaxInputTokens: Long?): Long =
        if (declaredMaxInputTokens != null && declaredMaxInputTokens > 0L) declaredMaxInputTokens else 0L

    // ── floor 累计（queue.rs:607-618） ──────────────────────────────

    /**
     * 失败后的 floor 累计（`note_context_failover`）：
     * 只有 [Decision.contextLengthExceeded] 为真才提 floor；新 floor = max(旧 floor, 失败目标声明窗口)；
     * 旧 floor 为 null 时直接取失败窗口（含 0 = 未知）。非上下文错误原样返回 [previousFloor]。
     *
     * 这是纯函数版：接入层在每次失败后 `floor = ContextFailover.noteFloor(floor, decision)`。
     */
    fun noteFloor(previousFloor: Long?, decision: Decision): Long {
        if (!decision.contextLengthExceeded) return previousFloor ?: 0L
        val failedCap = decision.floor
        return if (previousFloor == null) failedCap else maxOf(previousFloor, failedCap)
    }

    // ── 排他规则（error_policy.rs:283-309） ─────────────────────────

    /**
     * 上下文超限顺延专用排除：只排除与失败目标**同提供商且同上游模型**（ASCII 忽略大小写）的候选，
     * 避免在路由组里同家提供商同时挂了小窗口与大窗口模型时把大窗口成员一并误杀
     * （`exclude_context_exceeded_target`）。
     *
     * @param candidates 当前路由范围内的候选（账号投影：尝试键 / provider / 上游真名）
     * @param failedProvider 失败目标的 provider id（精确比较）
     * @param failedUpstreamModel 失败目标的上游真名（账号 `routingModel` 优先，否则 provider 解析名；
     *        可由 `UpstreamRotation.CooldownKeys.forAccount(provider, accountModel)` 取得）
     * @return 应追加进尝试名单（tried）的尝试键，保序去重
     */
    fun excludedAttemptKeys(
        candidates: List<Candidate>,
        failedProvider: String,
        failedUpstreamModel: String,
    ): List<String> {
        val out = ArrayList<String>()
        for (candidate in candidates) {
            if (candidate.provider != failedProvider) continue
            if (!asciiEqualsIgnoreCase(candidate.upstreamModel, failedUpstreamModel)) continue
            if (out.none { it == candidate.attemptKey }) out += candidate.attemptKey
        }
        return out
    }

    // ── 选路快照 / 重排（委托 UpstreamRotation） ────────────────────

    /**
     * 把 floor 写进选路决策快照（`rotate.rs:435-437`）。传入 null 原样返回 null。
     */
    fun attachFloor(decision: JsonObject?, floor: Long): JsonObject? =
        decision?.copyWith(FLOOR_DECISION_KEY, jsonNumber(floor))

    /**
     * 上下文超限后的重排（`rerank_for_context_failover`，`rotate.rs:184-233`）：
     * 声明窗口严格大于 floor 的候选排最前（窗口从大到小）、未声明的保持原顺序居中、
     * 窗口 ≤ floor 的垫底；并发/限速队尾保持队尾。
     *
     * 该算法已由 `com.agent2api.core.UpstreamRotation.rerankForContextFailover` 实现（同一语义），
     * 这里只做委托，不重复一份实现；传入的 floor 即本对象累计出的 floor。
     */
    fun rerankAfterFailover(
        ordered: List<UpstreamRotation.PlanEntry>,
        floor: Long,
        keys: UpstreamRotation.CooldownKeys,
        maxInputTokensOf: (provider: String, model: String) -> Long?,
    ): List<UpstreamRotation.PlanEntry> =
        UpstreamRotation.rerankForContextFailover(ordered, floor, keys, maxInputTokensOf)

    // ── 内部工具 ────────────────────────────────────────────────────

    /** 类别推导（`evidence::kind`，`error_policy_evidence.rs:51-94` 的相关子集，顺序与源一致）。 */
    private fun kindFor(failure: Failure, code: String): ErrorKind {
        failure.declaredKind?.let { return it }
        val status = failure.status
        if (status == 402 || code in BALANCE_CODES) return ErrorKind.BALANCE
        if (code in QUOTA_CODES) return ErrorKind.QUOTA
        if (code in UNSUPPORTED_CODES || status == 501) return ErrorKind.UNSUPPORTED
        if (code in CONTENT_CODES) return ErrorKind.CONTENT
        if (status == 400 || status == 413 || status == 422 || code in BAD_REQUEST_CODES) return ErrorKind.BAD_REQUEST
        if (status == 429) return ErrorKind.RATE_LIMIT
        if (status == 408 || status == 500 || status == 502 || status == 503 || status == 504) return ErrorKind.TRANSIENT
        if (status == 401) return ErrorKind.AUTH
        return ErrorKind.UNKNOWN
    }

    private fun matchesStopCode(item: String): Boolean =
        item.endsWith("cleanup_unconfirmed") ||
            item.startsWith("claude_session_") ||
            item in HARD_STOP_CODES

    private fun stringField(obj: JsonObject?, key: String): String? {
        val primitive = obj?.get(key) as? JsonPrimitive ?: return null
        return if (primitive.isString) primitive.content else null
    }

    private fun appendUnique(codes: MutableList<String>, text: String) {
        if (codes.none { it == text }) codes += text
    }

    /** Unicode 控制字符（C0 / DEL / C1），对齐 Rust `char::is_control`。 */
    private fun isControlChar(c: Char): Boolean {
        val code = c.code
        return code in 0x00..0x1F || code in 0x7F..0x9F
    }

    /** ASCII 忽略大小写比较（对齐 Rust `eq_ignore_ascii_case`，不折叠非 ASCII）。 */
    private fun asciiEqualsIgnoreCase(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        for (i in a.indices) {
            if (asciiLower(a[i]) != asciiLower(b[i])) return false
        }
        return true
    }

    private fun asciiLower(c: Char): Char = if (c in 'A'..'Z') (c.code + 32).toChar() else c
}
