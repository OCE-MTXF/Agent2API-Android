package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 流式响应内容首字与生成速度采样（跨协议统一口径）。
 *
 * 移植自上游 v3.7.6 `server/core/upstream/stream_timing.rs`，只保留纯策略层：
 * 不读网络、不读系统时钟，所有时刻由调用方以毫秒时间戳显式传入，便于确定性单测。
 *
 * 上游把「收到首个 HTTP 字节」和「总耗时」直接当速度会引入四类偏差，本模块逐项处理：
 * 1. 协议空壳与心跳（`message_start`、`response.created`、空 role 帧、`: keepalive`）
 *    不算首字；
 * 2. 上游缓冲突发（长等待后瞬间吐完）判为不可测或降级估算；
 * 3. 隐藏/加密思考（`redacted_thinking` / `encrypted_content`）与未按节奏流出的思考
 *    不计入正文测速；
 * 4. 尾部收尾延迟（最后内容分片后长时间不关连接）不计入生成窗口。
 *
 * 典型接入：在透传/聚合/翻译流上逐块调用 [StreamTimingTracker.feed]，流结束时调用
 * [StreamTimingTracker.finish] 得到 [StreamTimingSummary]，再交给
 * [computeDecodeMetrics] 与请求日志/遥测合并。
 */
object StreamTimingPolicy {
    /** 最多扫描的流式字节数（16 MiB），超限后停止解析，避免极端大响应占用过多 CPU。 */
    const val MAX_SCAN_BYTES: Int = 16 * 1024 * 1024

    /** 单个未完结 SSE 事件缓冲上限（1 MiB），防止异常无换行流造成内存膨胀。 */
    const val MAX_EVENT_BYTES: Int = 1024 * 1024

    /** 最多记录的流速采样点（按不同毫秒聚合），覆盖常规长流且内存严格有界。 */
    const val MAX_FLOW_MARKS: Int = 65_536

    /** 有效测速门槛：至少 20 个有效输出 token。 */
    const val MIN_DECODE_TOKENS: Long = 20

    /** 有效测速门槛：至少 200ms 有效吐字窗口。 */
    const val MIN_DECODE_MS: Long = 200

    /** 有效测速门槛：最高不超过 10,000 tok/s（放行超快硬件，拦截异常突发）。 */
    const val MAX_DECODE_TPS: Long = 10_000

    /** 可见思考至少持续 200ms 才视为按真实生成节奏逐帧流出的思考。 */
    const val MIN_VISIBLE_REASONING_MS: Long = 200

    /** 上游流空闲超时错误文案前缀（与上游 `stall::IDLE_TIMEOUT_PREFIX` 一致）。 */
    const val IDLE_TIMEOUT_PREFIX: String = "流式响应空闲超时"

    /**
     * 空闲超时错误文案：`流式响应空闲超时(N秒)`。
     *
     * 秒数按上游 `Duration::as_secs()` 口径向下取整（1500ms -> 1 秒），供流式转发层
     * 判断该错误属于保护性判定而非上游不正常中断。
     */
    fun idleTimeoutMessage(idleMillis: Long): String {
        require(idleMillis > 0) { "空闲超时必须为正: $idleMillis" }
        return "$IDLE_TIMEOUT_PREFIX(${idleMillis / 1000}秒)"
    }

    /**
     * 语义首字延迟（毫秒）：首个真实内容事件相对请求开始时刻的差值。
     *
     * 这是「首字」的准确口径；传输层 TTFB 只应作为兜底，不能拿协议空壳/心跳
     * 到达时刻替代。流尚未出现内容时返回 `null`。
     */
    fun firstByteDelayMs(startedAtMs: Long, firstContentAt: Long?): Long? =
        firstContentAt?.let { (it - startedAtMs).coerceAtLeast(0) }
}

/** 测速判定结果状态（前后端统一口径，字符串与上游 `DecodeStatus::as_str` 一致）。 */
enum class DecodeStatus(val wireValue: String) {
    EXACT("exact"),
    ESTIMATED("estimated"),
    NON_STREAM("non_stream"),
    TOO_SHORT("too_short"),
    UPSTREAM_BURST("upstream_burst"),
    HIDDEN_REASONING("hidden_reasoning"),
    NO_DATA("no_data"),
}

/** 测速计算输出：有效分子分母与明确状态；不可测时分子分母为 `null`。 */
data class DecodeMetricsOutcome(
    val status: DecodeStatus,
    val decodeTokens: Long?,
    val decodeMs: Long?,
) {
    companion object {
        fun empty(status: DecodeStatus): DecodeMetricsOutcome =
            DecodeMetricsOutcome(status, null, null)

        fun exact(tokens: Long, ms: Long): DecodeMetricsOutcome =
            DecodeMetricsOutcome(DecodeStatus.EXACT, tokens, ms)

        fun estimated(tokens: Long, ms: Long): DecodeMetricsOutcome =
            DecodeMetricsOutcome(DecodeStatus.ESTIMATED, tokens, ms)
    }
}

/** 单条流结束后的紧凑计时摘要（不含采样数组，低开销挂入遥测快照）。 */
data class StreamTimingSummary(
    /** 确认观测到 SSE 文本流（纯 JSON 响应为 false）。 */
    val isStream: Boolean = false,
    /** 首个真实内容事件（正文 / 思考 / 工具调用）的绝对时刻（毫秒）。 */
    val firstContentAt: Long? = null,
    /** 首个可见非思考输出（正文或工具调用）事件的绝对时刻（毫秒）。 */
    val firstOutputAt: Long? = null,
    /** 首个可见思考事件的绝对时刻（毫秒）。 */
    val firstReasoningAt: Long? = null,
    /** 最后一个可见思考事件的绝对时刻（毫秒）。 */
    val lastReasoningAt: Long? = null,
    /** 最后一个真实内容事件的绝对时刻（毫秒）。 */
    val lastContentAt: Long? = null,
    /** 流中是否出现隐藏/加密思考（如 `redacted_thinking` / `encrypted_content`）。 */
    val reasoningHidden: Boolean = false,
    /** 从 [firstContentAt] 起算的中间 80% 内容流出跨度（放大回 100%；0 表示未采样或已截断）。 */
    val flowFromContentMs: Long = 0,
    /** 从 [firstOutputAt] 起算的中间 80% 内容流出跨度（0 表示未采样或已截断）。 */
    val flowFromOutputMs: Long = 0,
    /** 是否因超限而提前停止采样（此时 [lastContentAt] 不再完整，回落到请求结束时刻）。 */
    val truncated: Boolean = false,
) {
    companion object {
        val EMPTY: StreamTimingSummary = StreamTimingSummary()
    }
}

private data class FlowMark(val at: Long, val sum: Long)

private data class EventKind(
    var content: Boolean = false,
    var output: Boolean = false,
    var reasoning: Boolean = false,
    var hidden: Boolean = false,
)

/**
 * 逐 chunk 旁路观察 SSE 字节流，记录真实内容首字、尾字与内容流出节奏。
 *
 * 实例不是线程安全的：按流式读取的单消费者顺序调用 [feed] / [finish]。
 */
class StreamTimingTracker {
    private var off: Boolean = false
    private var began: Boolean = false
    private var stream: Boolean = false
    private var truncated: Boolean = false
    private var readBytes: Int = 0
    private var finished: Boolean = false
    private val pending = ByteQueue()

    private var firstContentAt: Long? = null
    private var firstOutputAt: Long? = null
    private var firstReasoningAt: Long? = null
    private var lastReasoningAt: Long? = null
    private var lastContentAt: Long? = null
    private var reasoningHidden: Boolean = false
    private val flow = ArrayList<FlowMark>()
    private var flowSum: Long = 0

    /**
     * 喂入一段流式字节；若本次**首次**观测到真实内容，返回其时刻（毫秒）。
     *
     * [nowMs] 是调用方注入的单调时刻，必须与实际收到该 chunk 的时间对应。
     */
    fun feed(chunk: ByteArray, nowMs: Long): Long? {
        if (finished || off || chunk.isEmpty()) return null
        if (!began) {
            val trimmed = trimLeadingWs(chunk)
            if (trimmed.isEmpty()) return null
            if (trimmed[0] == '{'.code.toByte() || trimmed[0] == '['.code.toByte()) {
                // 非流式 JSON 响应，直接关闭采样。
                off = true
                return null
            }
            began = true
            stream = true
        }
        readBytes += chunk.size
        if (readBytes > StreamTimingPolicy.MAX_SCAN_BYTES) {
            off = true
            truncated = true
            pending.clear()
            flow.clear()
            return null
        }
        pending.append(chunk)
        if (pending.size > StreamTimingPolicy.MAX_EVENT_BYTES) {
            off = true
            truncated = true
            pending.clear()
            flow.clear()
            return null
        }

        var newlyRecordedFirst: Long? = null
        while (true) {
            val end = pending.findEventEnd() ?: break
            val event = pending.take(end)
            val first = consumeEvent(event, nowMs)
            if (first != null && newlyRecordedFirst == null) {
                newlyRecordedFirst = first
            }
        }
        return newlyRecordedFirst
    }

    /**
     * 流结束时收口：处理末尾可能缺少空行的残余事件并产出摘要。
     *
     * 可重复调用；首次调用之后 [feed] 不再接受数据。
     */
    fun finish(nowMs: Long): StreamTimingSummary {
        if (!finished) {
            finished = true
            if (!off && pending.size > 0) {
                consumeEvent(pending.takeAll(), nowMs)
            }
        }
        val fromContent = firstContentAt?.let(::flowMs) ?: 0
        val fromOutput = firstOutputAt?.let(::flowMs) ?: 0
        return StreamTimingSummary(
            isStream = stream,
            firstContentAt = firstContentAt,
            firstOutputAt = firstOutputAt,
            firstReasoningAt = firstReasoningAt,
            lastReasoningAt = lastReasoningAt,
            lastContentAt = lastContentAt,
            reasoningHidden = reasoningHidden,
            flowFromContentMs = fromContent,
            flowFromOutputMs = fromOutput,
            truncated = truncated,
        )
    }

    private fun consumeEvent(event: ByteArray, nowMs: Long): Long? {
        val kind = classifyEvent(event)
        if (kind.hidden) {
            reasoningHidden = true
        }
        if (kind.reasoning) {
            if (firstReasoningAt == null) firstReasoningAt = nowMs
            lastReasoningAt = nowMs
        }
        if (!kind.content && !kind.output) return null

        var newlyFirst: Long? = null
        if (firstContentAt == null) {
            firstContentAt = nowMs
            newlyFirst = nowMs
        }
        if (kind.output && firstOutputAt == null) {
            firstOutputAt = nowMs
        }
        lastContentAt = nowMs
        markFlow(nowMs, event.size.toLong())
        return newlyFirst
    }

    private fun markFlow(at: Long, bytes: Long) {
        if (truncated) return
        flowSum += bytes
        val last = flow.lastOrNull()
        if (last != null && last.at == at) {
            flow[flow.size - 1] = FlowMark(at, flowSum)
            return
        }
        if (flow.size >= StreamTimingPolicy.MAX_FLOW_MARKS) {
            truncated = true
            flow.clear()
            return
        }
        flow.add(FlowMark(at, flowSum))
    }

    /**
     * 计算从 [fromAt] 起算的内容流出跨度：取 10%~90% 内容字节到达的时间差，按 10/8 还原。
     *
     * 返回 0 表示未采样或已截断。放大系数用于把中间 80% 的分位跨度外推为完整吐字窗口，
     * 与上游采样口径保持一致。
     */
    private fun flowMs(fromAt: Long): Long {
        if (truncated || flow.isEmpty()) return 0
        var base = 0L
        for (mark in flow) {
            if (mark.at >= fromAt) break
            base = mark.sum
        }
        val total = flowSum - base
        if (total == 0L) return 0

        fun atShare(share: Long): Long {
            val target = total * share
            for (mark in flow) {
                if (mark.at >= fromAt && (mark.sum - base) * 100 >= target) {
                    return mark.at
                }
            }
            return flow.last().at
        }

        val span = (atShare(90) - atShare(10)).coerceAtLeast(0)
        return ((span * 10) / 8).coerceAtLeast(1)
    }
}

/**
 * 根据流式采样摘要与用量计算测速结果与明确状态。
 *
 * @param completionTokens 上游报告的完成 token 总数（含思考）。
 * @param reasoningTokens 上游单独报告的思考 token 数；未知或未单报时传 0。
 * @param startedAt 请求开始时刻（毫秒）。
 * @param attemptStartedAt 当前上游尝试开始时刻；用于故障转移后不把上一轮耗时算成首包等待。
 * @param finishedAt 请求结束时刻（毫秒）。
 * @param protocol 上游协议名：`responses` 的思考只有摘要/密文，不能按思考时长合并测速。
 */
fun computeDecodeMetrics(
    completionTokens: Long,
    reasoningTokens: Long,
    startedAt: Long,
    attemptStartedAt: Long?,
    finishedAt: Long,
    protocol: String,
    summary: StreamTimingSummary,
): DecodeMetricsOutcome {
    if (!summary.isStream) {
        return DecodeMetricsOutcome.empty(DecodeStatus.NON_STREAM)
    }
    if (completionTokens <= 0) {
        return DecodeMetricsOutcome.empty(DecodeStatus.NO_DATA)
    }
    val firstContentAt = summary.firstContentAt
        ?: return DecodeMetricsOutcome.empty(
            if (summary.reasoningHidden) DecodeStatus.HIDDEN_REASONING else DecodeStatus.TOO_SHORT,
        )
    val endAt = if (summary.truncated) {
        finishedAt
    } else {
        minOf(summary.lastContentAt ?: finishedAt, finishedAt)
    }
    val reasoning = reasoningTokens.coerceAtLeast(0)

    // Responses 协议仅返回思考摘要或加密思考，不能按思考时长合并测速；
    // 其余协议（含 Gemini 开启 includeThoughts 时的逐片思考）只要真实持续流出，纳入整体测速。
    val visibleReasoningProtocol = protocol != "responses"
    val pacedVisibleReasoning = visibleReasoningProtocol &&
        !summary.reasoningHidden &&
        summary.firstReasoningAt == firstContentAt &&
        summary.firstReasoningAt != null &&
        summary.lastReasoningAt != null &&
        (summary.lastReasoningAt!! - summary.firstReasoningAt!!) >= StreamTimingPolicy.MIN_VISIBLE_REASONING_MS

    var tokens: Long
    var startAt: Long
    var flowMs: Long
    var excludedReasoning: Boolean

    if (summary.reasoningHidden) {
        if (reasoning > 0) {
            val firstOutputAt = summary.firstOutputAt
                ?: return DecodeMetricsOutcome.empty(DecodeStatus.HIDDEN_REASONING)
            tokens = completionTokens - reasoning
            startAt = firstOutputAt
            flowMs = summary.flowFromOutputMs
            excludedReasoning = true
        } else {
            // 存在加密/隐藏思考但上游未单报思考 token（例如 Claude redacted_thinking），
            // 输出总量混入了首字前生成的思考内容，不能用于测速。
            return DecodeMetricsOutcome.empty(DecodeStatus.HIDDEN_REASONING)
        }
    } else if (reasoning > 0) {
        if (pacedVisibleReasoning) {
            tokens = completionTokens
            startAt = firstContentAt
            flowMs = summary.flowFromContentMs
            excludedReasoning = false
        } else {
            val firstOutputAt = summary.firstOutputAt
                ?: return DecodeMetricsOutcome.empty(DecodeStatus.TOO_SHORT)
            tokens = completionTokens - reasoning
            startAt = firstOutputAt
            flowMs = summary.flowFromOutputMs
            excludedReasoning = true
        }
    } else {
        tokens = completionTokens
        startAt = firstContentAt
        flowMs = summary.flowFromContentMs
        excludedReasoning = false
    }

    if (tokens < StreamTimingPolicy.MIN_DECODE_TOKENS) {
        // 剔除思考后非思考部分较短，但全过程确有持续可见思考输出（如短暂思考 + 一句简短确认）：
        // 若整体时长与输出量达标且未触发突发，回落为整体估算，避免误落为空。
        if (excludedReasoning &&
            !summary.reasoningHidden &&
            summary.firstReasoningAt != null &&
            completionTokens >= StreamTimingPolicy.MIN_DECODE_TOKENS
        ) {
            return evaluateWindow(
                tokens = completionTokens,
                startAt = firstContentAt,
                endAt = endAt,
                startedAt = startedAt,
                attemptStartedAt = attemptStartedAt,
                flowMs = summary.flowFromContentMs,
                excludedReasoning = false,
                reasoning = 0,
                forceEstimated = true,
                firstContentAt = firstContentAt,
            )
        }
        return DecodeMetricsOutcome.empty(DecodeStatus.TOO_SHORT)
    }

    val outcome = evaluateWindow(
        tokens = tokens,
        startAt = startAt,
        endAt = endAt,
        startedAt = startedAt,
        attemptStartedAt = attemptStartedAt,
        flowMs = flowMs,
        excludedReasoning = excludedReasoning,
        reasoning = reasoning,
        forceEstimated = summary.truncated,
        firstContentAt = firstContentAt,
    )
    // 若剔除思考后仅剩单帧工具调用或极短正文导致不可测，但整体存在可见思考过程，回落按整体估算。
    if ((outcome.status == DecodeStatus.TOO_SHORT || outcome.status == DecodeStatus.UPSTREAM_BURST) &&
        excludedReasoning &&
        visibleReasoningProtocol &&
        !summary.reasoningHidden &&
        summary.firstReasoningAt != null &&
        completionTokens >= StreamTimingPolicy.MIN_DECODE_TOKENS
    ) {
        return evaluateWindow(
            tokens = completionTokens,
            startAt = firstContentAt,
            endAt = endAt,
            startedAt = startedAt,
            attemptStartedAt = attemptStartedAt,
            flowMs = summary.flowFromContentMs,
            excludedReasoning = false,
            reasoning = 0,
            forceEstimated = true,
            firstContentAt = firstContentAt,
        )
    }
    return outcome
}

private fun evaluateWindow(
    tokens: Long,
    startAt: Long,
    endAt: Long,
    startedAt: Long,
    attemptStartedAt: Long?,
    flowMs: Long,
    excludedReasoning: Boolean,
    reasoning: Long,
    forceEstimated: Boolean,
    firstContentAt: Long,
): DecodeMetricsOutcome {
    val decodeMs = endAt - startAt
    val waitOrigin = attemptStartedAt
        ?.takeIf { it >= startedAt && it <= startAt }
        ?: startedAt
    val waitMs = (startAt - waitOrigin).coerceAtLeast(0)

    if (decodeMs < StreamTimingPolicy.MIN_DECODE_MS) {
        if (tokens >= 40 && waitMs > decodeMs * HELD_SHARE) {
            return DecodeMetricsOutcome.empty(DecodeStatus.UPSTREAM_BURST)
        }
        return DecodeMetricsOutcome.empty(DecodeStatus.TOO_SHORT)
    }
    if (tokens * 1000 > StreamTimingPolicy.MAX_DECODE_TPS * decodeMs) {
        return DecodeMetricsOutcome.empty(DecodeStatus.UPSTREAM_BURST)
    }
    val longWaitShortDecode = decodeMs < HELD_WINDOW_MS && waitMs > decodeMs * HELD_SHARE
    // 缓冲突发拦截 1：前置等待超过窗口 4 倍且窗口不足 1 秒，仅当速率也异常偏高（> 1,500 tok/s）时拦截，
    // 避免误杀大上下文 + 快模型的正常短回复。
    if (longWaitShortDecode && tokens * 1000 > HELD_BURST_MAX_TPS * decodeMs) {
        return DecodeMetricsOutcome.empty(DecodeStatus.UPSTREAM_BURST)
    }
    // 缓冲突发拦截 2：内容实际流出跨度严重集中（不足 1/8 窗口，或长窗口下流出跨度不足 200ms）。
    if (flowMs > 0 &&
        ((flowMs < StreamTimingPolicy.MIN_DECODE_MS && decodeMs >= HELD_WINDOW_MS) ||
            flowMs * SEVERE_HELD_SHARE < decodeMs)
    ) {
        return DecodeMetricsOutcome.empty(DecodeStatus.UPSTREAM_BURST)
    }

    var estimated = forceEstimated ||
        (longWaitShortDecode && decodeMs < SHORT_WINDOW_ESTIMATE_MS)
    // 温和停顿（流出跨度在 1/8 ~ 1/4 之间）：存在真实流式间隔，保留为估算速度而非丢弃。
    if (flowMs > 0 && flowMs * HELD_SHARE < decodeMs) {
        estimated = true
    }
    // 思考后速率校验：短窗口视为突发拦截，长窗口保留为参考估算。
    if (excludedReasoning && reasoning > 0) {
        val thinkMs = (startAt - firstContentAt).coerceAtLeast(0)
        if (thinkMs > 0 && tokens * thinkMs > THINK_PACE * reasoning * decodeMs) {
            if (decodeMs < HELD_WINDOW_MS) {
                return DecodeMetricsOutcome.empty(DecodeStatus.UPSTREAM_BURST)
            }
            estimated = true
        }
    }

    return if (estimated) {
        DecodeMetricsOutcome.estimated(tokens, decodeMs)
    } else {
        DecodeMetricsOutcome.exact(tokens, decodeMs)
    }
}

/**
 * 上游流空闲保护策略（纯计时模型，对应上游 `stall.rs` 的 `idle_guard`）。
 *
 * 语义：相邻两块数据之间超过 [idleMillis] 没有新数据即判定连接僵死；**收到新数据即重置
 * 计时器**，且计时器在流启动时就已武装 —— 「上游接受了请求但迟迟不吐第一个字节」同样
 * 被覆盖。传输层 read timeout 只是后备，不替代这里逐分片的判定。
 *
 * 与真实流一样，先看数据再看过期：到 [poll] 时刻即使已经超时，只要调用方拿到的是一块
 * 新数据，也应先 [onData] 再继续，不算超时。
 */
class StreamIdleGuard(
    val idleMillis: Long,
    startedAtMs: Long,
) {
    init {
        require(idleMillis > 0) { "流式空闲超时必须为正: $idleMillis" }
    }

    /** 当前块数据的到期时刻；每次 [onData] 后顺延。 */
    var deadlineAtMs: Long = startedAtMs + idleMillis
        private set

    /** 是否已收尾（超时或上游正常结束）；一旦为 true，[poll] 恒返回 [IdleGuardPoll.Finished]。 */
    var isFinished: Boolean = false
        private set

    /** 收到一块数据：重置计时器。返回新的到期时刻。 */
    fun onData(nowMs: Long): Long {
        if (!isFinished) {
            deadlineAtMs = nowMs + idleMillis
        }
        return deadlineAtMs
    }

    /** 上游正常结束：此后不再判超时。 */
    fun finish() {
        isFinished = true
    }

    /**
     * 推进一次判定：`nowMs` 达到或超过 [deadlineAtMs] 时只触发一次
     * [IdleGuardPoll.TimedOut]，随后进入 [IdleGuardPoll.Finished]。
     */
    fun poll(nowMs: Long): IdleGuardPoll {
        if (isFinished) return IdleGuardPoll.Finished
        if (nowMs >= deadlineAtMs) {
            isFinished = true
            return IdleGuardPoll.TimedOut(StreamTimingPolicy.idleTimeoutMessage(idleMillis))
        }
        return IdleGuardPoll.Pending
    }
}

/** [StreamIdleGuard.poll] 的判定结果。 */
sealed interface IdleGuardPoll {
    /** 尚未超时，继续等待上游数据。 */
    data object Pending : IdleGuardPoll

    /** 已超时并收尾，携带可直接回给客户端/日志的文案。 */
    data class TimedOut(val message: String) : IdleGuardPoll

    /** 已收尾（超时后再次 poll，或上游正常结束）。 */
    data object Finished : IdleGuardPoll
}

/**
 * SSE 心跳窗口（纯计时模型，对应源项目 `stream_keepalive` / Android `SseWriter`）。
 *
 * 心跳只在「上游长时间没有新帧」时发出；每收到一帧重新计时，每发出一次心跳也从
 * 发出时刻重新计时。`intervalMillis <= 0` 表示关闭心跳。
 */
class StreamKeepaliveWindow(
    val intervalMillis: Long,
    startedAtMs: Long,
) {
    init {
        require(intervalMillis >= 0) { "心跳间隔不能为负: $intervalMillis" }
    }

    var dueAtMs: Long? = if (intervalMillis > 0) startedAtMs + intervalMillis else null
        private set

    val enabled: Boolean get() = intervalMillis > 0

    /** 收到一帧上游数据：从该时刻重新计时。 */
    fun onFrame(nowMs: Long) {
        if (enabled) {
            dueAtMs = nowMs + intervalMillis
        }
    }

    /**
     * 到点则返回 true 并顺延一个间隔（模拟写出心跳后重新等待）；未开启或未到点返回 false。
     */
    fun poll(nowMs: Long): Boolean {
        val due = dueAtMs ?: return false
        if (nowMs < due) return false
        dueAtMs = nowMs + intervalMillis
        return true
    }
}

private const val SEVERE_HELD_SHARE: Long = 8
private const val HELD_SHARE: Long = 4
private const val HELD_WINDOW_MS: Long = 1_000
private const val HELD_BURST_MAX_TPS: Long = 1_500
private const val SHORT_WINDOW_ESTIMATE_MS: Long = 400
private const val THINK_PACE: Long = 20

private fun trimLeadingWs(bytes: ByteArray): ByteArray {
    var offset = 0
    while (offset < bytes.size) {
        val byte = bytes[offset]
        if (byte != ' '.code.toByte() &&
            byte != '\t'.code.toByte() &&
            byte != '\r'.code.toByte() &&
            byte != '\n'.code.toByte()
        ) {
            break
        }
        offset++
    }
    return if (offset == 0) bytes else bytes.copyOfRange(offset, bytes.size)
}

/** 有界字节队列：避免每次 feed 都复制整个未完结事件缓冲。 */
private class ByteQueue {
    private var buffer = ByteArray(1024)
    private var start = 0
    private var end = 0

    val size: Int get() = end - start

    fun append(chunk: ByteArray) {
        val needed = size + chunk.size
        if (needed > buffer.size) {
            var capacity = buffer.size
            while (capacity < needed) {
                capacity = if (capacity < (1 shl 20)) capacity shl 1 else capacity + (capacity shr 1)
            }
            val next = ByteArray(capacity)
            System.arraycopy(buffer, start, next, 0, size)
            buffer = next
            end = size
            start = 0
        }
        System.arraycopy(chunk, 0, buffer, end, chunk.size)
        end += chunk.size
    }

    /** 返回下一个完整事件相对当前起点的结束偏移（含空行），没有则返回 null。 */
    fun findEventEnd(): Int? {
        var index = start
        while (index < end) {
            if (buffer[index] == '\n'.code.toByte()) {
                if (index + 1 < end && buffer[index + 1] == '\n'.code.toByte()) {
                    return index + 2 - start
                }
                if (index + 2 < end &&
                    buffer[index + 1] == '\r'.code.toByte() &&
                    buffer[index + 2] == '\n'.code.toByte()
                ) {
                    return index + 3 - start
                }
            }
            index++
        }
        return null
    }

    fun take(relativeEnd: Int): ByteArray {
        val event = buffer.copyOfRange(start, start + relativeEnd)
        start += relativeEnd
        if (start == end) {
            start = 0
            end = 0
            if (buffer.size > 16 * 1024) buffer = ByteArray(1024)
        }
        return event
    }

    fun takeAll(): ByteArray = take(size)

    fun clear() {
        start = 0
        end = 0
    }
}

private fun startsWith(bytes: ByteArray, from: Int, to: Int, prefix: String): Boolean {
    if (to - from < prefix.length) return false
    for (index in prefix.indices) {
        if (bytes[from + index] != prefix[index].code.toByte()) return false
    }
    return true
}

private fun classifyEvent(event: ByteArray): EventKind {
    var eventName = ""
    var hasData = false
    val data = StringBuilder()
    var lineStart = 0
    while (lineStart <= event.size) {
        var lineEnd = lineStart
        while (lineEnd < event.size && event[lineEnd] != '\n'.code.toByte()) {
            lineEnd++
        }
        var contentEnd = lineEnd
        if (contentEnd > lineStart && event[contentEnd - 1] == '\r'.code.toByte()) {
            contentEnd--
        }
        if (contentEnd > lineStart) {
            val first = event[lineStart]
            if (first != ':'.code.toByte()) {
                if (startsWith(event, lineStart, contentEnd, "event:")) {
                    eventName = String(event, lineStart + 6, contentEnd - lineStart - 6, Charsets.UTF_8).trim()
                } else if (startsWith(event, lineStart, contentEnd, "data:")) {
                    var valueStart = lineStart + 5
                    if (valueStart < contentEnd && event[valueStart] == ' '.code.toByte()) {
                        valueStart++
                    }
                    if (hasData) data.append('\n')
                    hasData = true
                    data.append(String(event, valueStart, contentEnd - valueStart, Charsets.UTF_8))
                }
            }
        }
        if (lineEnd >= event.size) break
        lineStart = lineEnd + 1
    }
    if (!hasData) return EventKind()

    val raw = data.toString().trimStart(' ', '\t', '\r', '\n')
    if (raw.isEmpty() || raw == "[DONE]" || !mayCarryContentOrHidden(raw)) {
        return EventKind()
    }
    val value = runCatching { GatewayJson.parseToJsonElement(raw) }.getOrNull() ?: return EventKind()
    val root = value as? JsonObject ?: return EventKind()
    val kind = EventKind()

    val item = root["item"] as? JsonObject
    if (item?.get("encrypted_content").nonEmptyString() == true) {
        kind.hidden = true
    }
    val contentBlock = root["content_block"] as? JsonObject
    if (contentBlock?.get("type").asStringOrNull() == "redacted_thinking") {
        kind.hidden = true
    }

    val type = root["type"].asStringOrNull()?.takeIf { it.isNotEmpty() } ?: eventName
    when (type) {
        // Anthropic Messages
        "content_block_delta" -> {
            val delta = root["delta"] as? JsonObject ?: return kind
            if (delta["type"].asStringOrNull() == "signature_delta") {
                return kind
            }
            if (delta["text"].nonEmptyString()) {
                kind.content = true
                kind.output = true
            } else if (delta["thinking"].nonEmptyString()) {
                kind.content = true
                kind.reasoning = true
            } else if (delta["partial_json"].nonEmptyString()) {
                kind.content = true
                kind.output = true
            }
            return kind
        }

        "content_block_start" -> {
            val blockType = contentBlock?.get("type").asStringOrNull()
            if (blockType == "tool_use" || blockType == "server_tool_use") {
                kind.content = true
                kind.output = true
            }
            return kind
        }

        // OpenAI Responses
        "response.output_text.delta", "response.refusal.delta" -> {
            if (root["delta"].nonEmptyJson()) {
                kind.content = true
                kind.output = true
            }
            return kind
        }

        "response.reasoning_text.delta", "response.reasoning_summary_text.delta" -> {
            if (root["delta"].nonEmptyJson()) {
                kind.content = true
                kind.reasoning = true
            }
            return kind
        }

        "response.function_call_arguments.delta", "response.custom_tool_call_input.delta" -> {
            if (root["delta"].nonEmptyJson()) {
                kind.content = true
                kind.output = true
            }
            return kind
        }

        "response.output_item.added" -> {
            val itemType = item?.get("type").asStringOrNull()
            if (itemType == "function_call" || itemType == "custom_tool_call") {
                kind.content = true
                kind.output = true
            }
            return kind
        }

        "response.created",
        "response.in_progress",
        "response.completed",
        "response.failed",
        "response.incomplete",
        "response.output_item.done",
        "message_start",
        "message_delta",
        "message_stop",
        "content_block_stop",
        "ping",
        "keepalive",
        -> return kind
    }

    // OpenAI Chat Completions
    val choices = root["choices"] as? JsonArray
    if (choices != null) {
        for (choice in choices) {
            val delta = (choice as? JsonObject)?.get("delta") as? JsonObject ?: continue
            if (delta["reasoning_content"].nonEmptyJson() || delta["reasoning"].nonEmptyJson()) {
                kind.content = true
                kind.reasoning = true
            }
            if (delta["content"].nonEmptyNonNewlineJson() || delta["refusal"].nonEmptyJson()) {
                kind.content = true
                kind.output = true
            }
            if (delta["tool_calls"].nonEmptyJson() || delta["function_call"].nonEmptyJson()) {
                kind.content = true
                kind.output = true
            }
        }
        return kind
    }

    // Gemini（兼容标准 `candidates` 与 Vertex/Code Assist 外包 `response.candidates`）
    val response = root["response"] as? JsonObject
    val candidates = (root["candidates"] as? JsonArray)
        ?: (response?.get("candidates") as? JsonArray)
    if (candidates != null) {
        for (candidate in candidates) {
            val parts = ((candidate as? JsonObject)?.get("content") as? JsonObject)
                ?.get("parts") as? JsonArray
            if (parts == null) continue
            for (part in parts) {
                val obj = part as? JsonObject ?: continue
                val isThought = obj["thought"].asBooleanOrNull() == true
                if (obj["text"].nonEmptyString()) {
                    kind.content = true
                    if (isThought) {
                        kind.reasoning = true
                    } else {
                        kind.output = true
                    }
                } else if (obj["functionCall"].nonEmptyJson()) {
                    kind.content = true
                    kind.output = true
                }
            }
        }
    }

    return kind
}

private fun mayCarryContentOrHidden(data: String): Boolean =
    data.contains("delta") ||
        data.contains("\"parts\"") ||
        data.contains("content_block_start") ||
        data.contains("output_item.added") ||
        data.contains("output_item.done") ||
        data.contains("encrypted_content") ||
        data.contains("redacted_thinking")

private fun JsonElement?.asStringOrNull(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonElement?.nonEmptyString(): Boolean =
    asStringOrNull()?.isNotEmpty() == true

private fun JsonElement?.nonEmptyJson(): Boolean = when (this) {
    null, JsonNull -> false
    is JsonArray -> isNotEmpty()
    is JsonObject -> isNotEmpty()
    is JsonPrimitive -> if (isString) content.isNotEmpty() else true
    else -> true
}

private fun JsonElement?.nonEmptyNonNewlineJson(): Boolean = when (this) {
    null, JsonNull -> false
    is JsonArray -> isNotEmpty()
    is JsonObject -> isNotEmpty()
    is JsonPrimitive -> if (isString) {
        content.isNotEmpty() && content.any { it != '\n' && it != '\r' }
    } else {
        true
    }

    else -> true
}

private fun JsonElement?.asBooleanOrNull(): Boolean? =
    (this as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toBooleanStrictOrNull()
