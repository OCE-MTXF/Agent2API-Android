package com.agent2api.core

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * 插件宿主流式守卫策略（纯 Kotlin 策略移植，v3.7.8 下一波）。
 *
 * 上游 oracle：
 * - `desktop-tauri/src-tauri/server/src/server/core/plugin_host/stream.rs`（`RpcStream` 计时器 /
 *   `[DONE]` 宽限 / 空闲超时收尾 / 宽限期排空 / WorkBuddy 尾部预算 / 首帧预检）
 * - `desktop-tauri/src-tauri/server/src/server/core/plugin_host/stream/guard_tests.rs`（13 条守卫 oracle）
 * - `desktop-tauri/src-tauri/server/src/server/core/upstream/stall.rs`（`SseActivityScanner` 行状态机）
 * - `desktop-tauri/src-tauri/protocol/src/limits.rs`（`FRAME_OVERHEAD_BYTES = 2048`）
 *
 * 本文件只包含**确定性状态机**：
 * - 时间全部由调用方注入（`nowMs: Long`），不读系统时钟、不 sleep、不起协程；
 * - 不做任何 RPC / HTTP / 通道 I/O，不持有插件句柄；
 * - 输出为「本步要下发的帧 + 归还的额度 + 终止信号」，由适配层写回真实流。
 *
 * 尚未接线（见报告 `sub-3f70-plugin-stream-guard-v378.md`）：
 * - 没有接入任何生产 `RpcStream` / `ForwardStream` / `GatewayGateway` 调用点；
 * - `strict::fatal` / `strict::stream_failure` 的 provider 专属分类与私有失败槽、WorkBuddy 结算与
 *   `workbuddy_stream::merge/control/frame` 的字段级细节由 [PluginStreamGuardClassifier] 注入，
 *   默认实现只是占位；
 * - 真实调度器（tokio select 的 biased 顺序、credit 通道、取消令牌、遥测槽）不在本文件；
 * - `SseGuardSniffer` 只关心 `[DONE]` / 事件边界 / 错误体，不解析 usage、不产遥测。
 *
 * 语义关键点（与上游逐条对应）：
 * 1. `data: [DONE]\n`（单行结束、**没有**尾部空行）已算观察到 `[DONE]`，进入 AFTER_DONE 并武装
 *    done grace；`data: [DONE]`（无换行）只有到 EOF / `finish()` 才成立。
 * 2. done grace 只武装一次（`doneDeadline == null` 时才设），观察到 `[DONE]` 的瞬间计时，后续
 *    心跳/空块/再次 `[DONE]` 都不续期。
 * 3. 心跳（`: keepalive` 注释）、空分片、纯空白行、跨分片注释都不算有效活动，不续期 idle；
 *    有效内容行（含跨分片切开的 `data:` 行）才重置 idle 截止。
 * 4. 心跳到达时 idle 已过期：立刻判空闲超时（该分片被丢弃，不先下发），避免高频心跳饿死超时。
 * 5. 空闲超时收尾：若当前不在事件边界（半截帧）先补 `\n\n`；普通/workbuddy 始终补
 *    `{"error":{"message":...,"type":"proxy_error"}}` + `data: [DONE]\n\n`（即使失败槽已有值）；
 *    strict 只补 strict 错误帧（不补 `[DONE]`）；done 已观察时不再追加任何尾巴。
 * 6. `Done(Ok)` 立即收口，不等待 grace；`[DONE]` 已观察但插件未写 `[DONE]` 时补
 *    `"\n\ndata: [DONE]\n\n"`；若失败槽已有值则改走 502「辅助程序流缺少真实 [DONE]，未补成功终态」。
 * 7. done grace 到期先有界排空最多 [PluginStreamGuardConfig.maxDoneGraceDrain] 条已排队事件，
 *    避免背压下已入队的 `Done(Err)` 被 200 正常收口吞掉；排空时有效分片照常下发、心跳丢弃。
 * 8. `Done(Err)` / `Failed` / 通道关闭在 `[DONE]` 已观察后不再追加第二个终止信号（不重复 `[DONE]`）。
 * 9. 首帧预检（peek）：连续心跳不会阻止超时；`data: {"error":...}` 在 responseStarted 之前拒绝；
 *    首个正常事件 / 独立 `data: [DONE]\n` / 预检上限命中立刻放行；独立 `[DONE]` 放行时同步撤销
 *    idle 并武装 done grace。
 */
object PluginStreamGuardDefaults {
    const val DONE_GRACE_MS: Long = 2_000L
    const val MAX_DONE_GRACE_DRAIN: Int = 16
    const val FRAME_OVERHEAD_BYTES: Int = 2048
    const val MAX_PEEK_BYTES: Int = 64 * 1024
    const val MAX_PEEK_CHUNKS: Int = 16
    const val MAX_PEEK_INACTIVE_CHUNKS: Int = 256
    const val MAX_EVENT_BYTES: Int = 1024 * 1024
    const val WORKBUDDY_TAIL_BUDGET_MS: Long = 1_000L
    const val WORKBUDDY_TAIL_MAX_EVENTS: Int = 16
    const val WORKBUDDY_TAIL_MAX_BYTES: Int = 256 * 1024
    const val WORKBUDDY_TAIL_CHUNK_RESERVE_BYTES: Int = 64 * 1024
    const val IDLE_TIMEOUT_PREFIX: String = "流式响应空闲超时"
    const val STREAM_INTERRUPTED_MESSAGE: String = "插件流在收尾信号之前中断"
    const val MISSING_DONE_MESSAGE: String = "辅助程序流缺少真实 [DONE]，未补成功终态"
    const val WORKBUDDY_TAIL_INTERRUPTED_MESSAGE: String = "WorkBuddy流在错误终态确认前中断"
    const val DEFAULT_FRAME_ERROR_MESSAGE: String = "上游流式返回错误"
    const val DONE_FRAME: String = "data: [DONE]\n\n"
    const val SYNTHESIZED_DONE_FRAME: String = "\n\ndata: [DONE]\n\n"
    const val EVENT_BOUNDARY_PAD: String = "\n\n"
    fun idleTimeoutMessage(timeoutMs: Long): String = "$IDLE_TIMEOUT_PREFIX(${timeoutMs / 1000}秒)"
}

/** 上游 provider 形态：普通 WASM/脚本、strict 专属错误帧 provider（如 qwenwork）、WorkBuddy。 */
enum class PluginStreamGuardProfile { PLAIN, STRICT, WORKBUDDY }

/** 守卫可调参数；默认值与上游 `DEFAULT_DONE_GRACE` / `MAX_DONE_GRACE_DRAIN` / peek 常量逐字一致。 */
data class PluginStreamGuardConfig(
    val doneGraceMs: Long = PluginStreamGuardDefaults.DONE_GRACE_MS,
    val maxDoneGraceDrain: Int = PluginStreamGuardDefaults.MAX_DONE_GRACE_DRAIN,
    val frameOverheadBytes: Int = PluginStreamGuardDefaults.FRAME_OVERHEAD_BYTES,
    val maxEventBytes: Int = PluginStreamGuardDefaults.MAX_EVENT_BYTES,
    val peekMaxBufferedBytes: Int = PluginStreamGuardDefaults.MAX_PEEK_BYTES,
    val peekMaxActiveChunks: Int = PluginStreamGuardDefaults.MAX_PEEK_CHUNKS,
    val peekMaxInactiveChunks: Int = PluginStreamGuardDefaults.MAX_PEEK_INACTIVE_CHUNKS,
    val workbuddyTailBudgetMs: Long = PluginStreamGuardDefaults.WORKBUDDY_TAIL_BUDGET_MS,
    val workbuddyTailMaxEvents: Int = PluginStreamGuardDefaults.WORKBUDDY_TAIL_MAX_EVENTS,
    val workbuddyTailMaxBytes: Int = PluginStreamGuardDefaults.WORKBUDDY_TAIL_MAX_BYTES,
    val workbuddyTailChunkReserveBytes: Int = PluginStreamGuardDefaults.WORKBUDDY_TAIL_CHUNK_RESERVE_BYTES,
)

/** 失败槽里的结构化失败（对应上游 `GatewayError` 中被守卫关心的字段）。 */
data class PluginStreamGuardFailure(
    val statusCode: Int,
    val code: String?,
    val message: String,
    val frameType: String = "proxy_error",
)

/** 插件控制层 `Done(Err)` 的线错误（对应上游 `proto::WireError`）。 */
data class PluginStreamGuardWireError(
    val code: String? = null,
    val message: String,
)

/**
 * 从 `data:` 行 / 原始 JSON 的 `error` 字段归一出来的错误体（对应上游 `frame_failure(&error)` 的输入）。
 * `message` 为 null 表示 error 对象里没有字符串 message（且不是裸字符串）；[bareString] 表示 `error`
 * 字段本身是字符串（`"error":"..."`）。
 */
data class PluginStreamGuardInbandError(
    val message: String? = null,
    val rawCode: String? = null,
    val status: Int? = null,
    val providerCode: String? = null,
    val type: String? = null,
    val upstreamCode: Long? = null,
    val bareString: Boolean = false,
)

/**
 * 分类 / 渲染可替换缝（对应上游 `strict::*`、`workbuddy_stream::*`、`rpc::rpc_error`、`frame_failure`、
 * `GatewayError::payload`）。默认实现逐字复刻 `frame_failure`（stream.rs:1173-1244）与
 * `GatewayError::payload`（errors.rs:228-278）中与守卫相关的字段顺序；provider 专属细节由适配层覆盖。
 */
open class PluginStreamGuardClassifier {
    /** 普通插件的 `error` 帧 → 失败槽（上游 `frame_failure`；不含 `provider_http:` 控制码解析，见 deferred）。 */
    open fun frameFailure(error: PluginStreamGuardInbandError): PluginStreamGuardFailure {
        val status = error.status?.takeIf { it in 400..599 } ?: 502
        val message = error.message ?: PluginStreamGuardDefaults.DEFAULT_FRAME_ERROR_MESSAGE
        val code = error.providerCode?.takeIf { it.isNotEmpty() } ?: error.rawCode ?: error.type
        return PluginStreamGuardFailure(status, code, message, errorTypeFor(status))
    }

    /** WorkBuddy 的 `error` 帧 → 失败槽（上游 `workbuddy_stream::frame`，默认按 `upstream_error` 标记）。 */
    open fun workbuddyFrameFailure(error: PluginStreamGuardInbandError): PluginStreamGuardFailure =
        frameFailure(error).copy(frameType = "upstream_error")

    /**
     * 空闲超时分类（上游 `finish_idle_timeout` 内联分支）：
     * - PLAIN → 504 `upstream_timeout`；
     * - WORKBUDDY → 504 `timeout`（命中 `stopped`，跳过分类 RPC 与账号冷却）；
     * - STRICT → 委托 [strictFatal] (504 `upstream_timeout`)。
     */
    open fun timeoutFailure(profile: PluginStreamGuardProfile, timeoutMs: Long, atMs: Long): PluginStreamGuardFailure =
        when (profile) {
            PluginStreamGuardProfile.STRICT -> strictFatal(504, "upstream_timeout")
            PluginStreamGuardProfile.WORKBUDDY ->
                PluginStreamGuardFailure(504, "timeout", PluginStreamGuardDefaults.idleTimeoutMessage(timeoutMs), "proxy_error")
            PluginStreamGuardProfile.PLAIN ->
                PluginStreamGuardFailure(504, "upstream_timeout", PluginStreamGuardDefaults.idleTimeoutMessage(timeoutMs), "proxy_error")
        }

    /** 控制层 `Done(Err)` → 失败槽（上游 `rpc_error("", error, CONVERSATION)`；默认 502 + 原 code）。 */
    open fun controlError(profile: PluginStreamGuardProfile, error: PluginStreamGuardWireError): PluginStreamGuardFailure {
        val code = error.code?.takeIf { it.isNotEmpty() } ?: "runtime_stream_interrupted"
        return PluginStreamGuardFailure(502, code, error.message, errorTypeFor(502))
    }

    /** 通用 5xx/4xx 失败构造（上游 `GatewayError::with_status(...).with_code(...)`）。 */
    open fun error(statusCode: Int, code: String, message: String): PluginStreamGuardFailure =
        PluginStreamGuardFailure(statusCode, code, message, errorTypeFor(statusCode))

    /**
     * strict 致命错误（上游 `strict::fatal(provider, status, code)`）。默认文案只是占位，
     * 生产接线必须由 provider 专属分类覆盖（不得把占位文案下发给客户端）。
     */
    open fun strictFatal(statusCode: Int, code: String): PluginStreamGuardFailure {
        val message = when (code) {
            "upstream_timeout" -> "上游流式响应超时"
            else -> "上游流式响应中断"
        }
        return PluginStreamGuardFailure(statusCode, code, message, errorTypeFor(statusCode))
    }

    /** strict 下「终态」失败（上游 `strict::stopped`）：499/504/408 视为停止类；默认近似。 */
    open fun isStopped(failure: PluginStreamGuardFailure): Boolean =
        failure.statusCode == 499 || failure.statusCode == 504 || failure.statusCode == 408

    /** strict 错误帧（上游 `sse_frame(&failure.payload())`，字段顺序 message → type → code）。 */
    open fun renderStrictFrame(failure: PluginStreamGuardFailure): ByteArray =
        sseDataFrame(errorPayloadJson(failure.message, failure.frameType, failure.code)).toByteArray(Charsets.UTF_8)

    /** WorkBuddy 合成错误流帧（上游 `workbuddy_stream::stream_frame(error)`；默认只带 message/type/status）。 */
    open fun renderWorkbuddyStreamFrame(failure: PluginStreamGuardFailure): ByteArray =
        sseDataFrame(
            "{\"error\":{\"message\":${guardJsonString(failure.message)},\"type\":${guardJsonString(failure.frameType)},\"status\":${failure.statusCode}}}"
        ).toByteArray(Charsets.UTF_8)

    companion object {
        /** 上游 `GatewayError::error_type()`（`is_quota_limit` 分支未移植，见 deferred）。 */
        fun errorTypeFor(statusCode: Int): String = when {
            statusCode == 401 -> "authentication_error"
            statusCode < 500 -> "invalid_request_error"
            else -> "proxy_error"
        }
    }
}

/** 可观测钩子（遥测 / 结算 / 调度器的接线点）；所有方法默认空实现。 */
interface PluginStreamGuardHooks {
    /**
     * 空闲超时分类完成时回调。`skipClassification = true`（WorkBuddy）表示上游会跳过分类 RPC 与账号冷却。
     * 真实接线可在 [PluginStreamGuardPolicy.onTick] 之前注入 provider 分类，但不得在此回调里再次写状态机。
     */
    fun onIdleTimeout(failure: PluginStreamGuardFailure, profile: PluginStreamGuardProfile, skipClassification: Boolean, atMs: Long) {}

    /** done grace 首次武装（只回调一次）。 */
    fun onDoneGraceArmed(deadlineMs: Long, atMs: Long) {}

    /** done grace 到期，策略进入排空等待（`onTick` 返回 `drain = AWAITING_QUEUE`）。 */
    fun onDoneGraceExpired(atMs: Long) {}

    /** 分片被抑制（post-DONE 心跳/空块、心跳洪泛下的空闲超时、排空中被丢弃的心跳、尾部预算耗尽等）。 */
    fun onFrameSuppressed(bytes: Int, reason: String, atMs: Long) {}

    /** WorkBuddy 尾部预算武装。 */
    fun onWorkbuddyTailArmed(deadlineMs: Long, atMs: Long) {}

    /** 终止信号发出（每条流恰好一次）。 */
    fun onTerminal(terminal: PluginStreamGuardTerminal, atMs: Long) {}

    companion object {
        val None: PluginStreamGuardHooks = object : PluginStreamGuardHooks {}
    }
}

enum class PluginStreamGuardPhase { BEFORE_DONE, AFTER_DONE, TERMINATED }

enum class PluginStreamGuardTerminalKind { COMPLETED, FAILED }

enum class PluginStreamGuardTerminalReason {
    DONE_OK,
    DONE_GRACE_EXPIRED,
    WORKBUDDY_TAIL_DONE,
    WORKBUDDY_TAIL_DONE_ERR,
    WORKBUDDY_TAIL_EXPIRED,
    WORKBUDDY_TAIL_INTERRUPTED,
    IDLE_TIMEOUT,
    DONE_ERR,
    FAILED_EVENT,
    STREAM_CLOSED,
    PROTOCOL_MISSING_DONE,
    RAW_DONE_OK,
    RAW_DONE_ERR,
    RAW_FAILED,
    RAW_CLOSED,
    PEEK_INBAND_ERROR,
    PEEK_DONE_ERR,
    PEEK_FAILED,
    PEEK_STREAM_CLOSED,
    PEEK_MISSING_DONE,
    PEEK_DONE_ERROR_FRAME,
}

/** 终止信号。`COMPLETED` 表示正常收口（`Done(Ok)` / grace 排空后正常结束）；`FAILED` 携带失败槽。 */
data class PluginStreamGuardTerminal(
    val kind: PluginStreamGuardTerminalKind,
    val failure: PluginStreamGuardFailure?,
    val reason: PluginStreamGuardTerminalReason,
)

/** done grace 排空的调用契约状态。 */
enum class PluginStreamGuardDrainStatus { NOT_DRAINING, AWAITING_QUEUE, FINISHED }

enum class PluginStreamGuardPeekReleaseReason { DONE_SEEN, NON_ERROR_EVENT_SEEN, PEEK_LIMIT, PLUGIN_DONE_OK }

enum class PluginStreamGuardPeekRejectReason {
    INBAND_ERROR,
    IDLE_TIMEOUT,
    DONE_ERR,
    FAILED,
    STREAM_CLOSED,
    PLUGIN_DONE_WITHOUT_DONE,
    PLUGIN_DONE_ERROR_FRAME,
}

sealed interface PluginStreamGuardPeekOutcome {
    /** 继续缓冲等待（不下发任何帧）。 */
    data object Waiting : PluginStreamGuardPeekOutcome

    /** 预检放行：`deliver` 为全部已缓冲帧（含可能的合成 `[DONE]`），此后 `responseCommitted = true`。 */
    data class Released(val reason: PluginStreamGuardPeekReleaseReason) : PluginStreamGuardPeekOutcome

    /** 预检拒绝：不得建立 200 流（`responseCommitted` 仍为 false），交给统一错误策略。 */
    data class Rejected(val failure: PluginStreamGuardFailure, val reason: PluginStreamGuardPeekRejectReason) : PluginStreamGuardPeekOutcome
}

/** 策略快照（每一步都随 [PluginStreamGuardStep.snapshot] 返回）。 */
data class PluginStreamGuardSnapshot(
    val phase: PluginStreamGuardPhase,
    val peeking: Boolean,
    val responseCommitted: Boolean,
    val doneObserved: Boolean,
    val draining: Boolean,
    val idleTimeoutMs: Long?,
    val idleDeadlineMs: Long?,
    val doneGraceMs: Long,
    val doneDeadlineMs: Long?,
    val workbuddyTailDeadlineMs: Long?,
    val workbuddyTailEvents: Int,
    val workbuddyTailBytes: Int,
    val peekBufferedBytes: Long,
    val peekChunksRead: Int,
    val peekInactiveChunks: Int,
    val pendingSyntheticFrames: Int,
    val failure: PluginStreamGuardFailure?,
    val terminal: PluginStreamGuardTerminal?,
    val deliveredBytes: Long,
    val suppressedChunks: Int,
    val creditBytesReturned: Long,
)

/**
 * 一步的输出：
 * - [deliver]：按顺序要下发给客户端的帧（普通分片 / 合成尾帧 / 预检放行的缓冲帧）；
 * - [creditBytes]：本步应归还给插件流控窗口的字节数（`bytes.len() + FRAME_OVERHEAD_BYTES`；
 *   被抑制的分片在抑制前已经记账，与上游一致）；
 * - [suppressedChunks]：本步被抑制的分片数（0/1）；
 * - [peek]：仅 `beginPeek` 后非空；
 * - [drain]：done grace 排空状态；`AWAITING_QUEUE` 时调用方必须继续 [PluginStreamGuardPolicy.drainQueued]
 *   或在队列空时调用 [PluginStreamGuardPolicy.finishDrain]；
 * - [terminal]：本步发出的终止信号（每条流恰好一次）；
 * - [nextDeadlineMs]：下一步最近的调度截止（null 表示无需定时器）。
 */
data class PluginStreamGuardStep(
    val phase: PluginStreamGuardPhase,
    val deliver: List<ByteArray>,
    val creditBytes: Int,
    val suppressedChunks: Int,
    val peek: PluginStreamGuardPeekOutcome?,
    val drain: PluginStreamGuardDrainStatus,
    val terminal: PluginStreamGuardTerminal?,
    val nextDeadlineMs: Long?,
    val snapshot: PluginStreamGuardSnapshot,
)

/** 宽限期排空时从已排队通道里取出的事件（对应上游 `StreamEvent` + 通道关闭）。 */
sealed interface PluginStreamGuardQueuedEvent {
    /** 重复的 `Head` 控制帧：忽略但占用一次排空配额。 */
    data object Head : PluginStreamGuardQueuedEvent

    data class Chunk(val bytes: ByteArray) : PluginStreamGuardQueuedEvent

    data object DoneOk : PluginStreamGuardQueuedEvent

    data class DoneErr(val error: PluginStreamGuardWireError) : PluginStreamGuardQueuedEvent

    data class Failed(val message: String) : PluginStreamGuardQueuedEvent

    /** 通道在收尾信号前关闭（`try_recv` → Disconnected / `recv` → None）。 */
    data object Closed : PluginStreamGuardQueuedEvent
}

/**
 * SSE 有效载荷扫描状态机（逐字移植自 upstream/stall.rs:31-97）。
 *
 * 行首 → 前导空格/制表符 → 注释（`:` 开头直到行尾）→ 内容；只有内容行里的字节算有效活动。
 * 跨分片保留行状态：`data: {...hel` 之后即使到来的是 `   ` / `: keepalive` 仍属内容行 → 活动。
 */
class SseActivityScanner {
    private enum class LineState { LINE_START, LEADING_SPACE, COMMENT, CONTENT }

    private var state = LineState.LINE_START

    fun feed(bytes: ByteArray): Boolean {
        var active = false
        for (raw in bytes) {
            val b = raw.toInt() and 0xFF
            when (state) {
                LineState.LINE_START -> when (b) {
                    CR, LF -> {}
                    SPACE, TAB -> state = LineState.LEADING_SPACE
                    COLON -> state = LineState.COMMENT
                    else -> {
                        state = LineState.CONTENT
                        active = true
                    }
                }

                LineState.LEADING_SPACE -> when (b) {
                    CR, LF -> state = LineState.LINE_START
                    SPACE, TAB -> {}
                    else -> {
                        // 注意：上游 LeadingSpace 下的 `:` 也归 Content（不是注释行）。
                        state = LineState.CONTENT
                        active = true
                    }
                }

                LineState.COMMENT -> if (b == CR || b == LF) state = LineState.LINE_START

                LineState.CONTENT -> if (b == CR || b == LF) state = LineState.LINE_START else active = true
            }
        }
        return active
    }

    private companion object {
        const val CR = 0x0D
        const val LF = 0x0A
        const val SPACE = 0x20
        const val TAB = 0x09
        const val COLON = 0x3A
    }
}

/**
 * 守卫专用的 `UsageSniffer` 子集（移植自 stream.rs:58-220）：只跟踪
 * `[DONE]` 观察、事件边界、`non_error_event_seen`、首个 `error` 体；不解析 usage、不写遥测。
 *
 * 与上游一致的细节：
 * - 行内即判 `[DONE]`：`data: [DONE]\n`（无尾空行）也立刻置 done；
 * - 只有 `complete = true`（空行/EOF）时 `consume_data` 里的 `[DONE]` 才置 done；
 * - 超 1MiB 的事件进入 `skipping_event`，直到下一个空行才恢复（余段不会被误认成新事件）；
 * - 首行剥 UTF-8 BOM；`data:` 前缀剥离后只去一个前导空格；`data`（无冒号）视作空前缀；
 * - WorkBuddy 模式逐 `data:` 行尝试识别错误体（不等空行）；plain 模式只在完整事件（空行）识别；
 * - strict 模式的 `strict::stream_failure` 分类未移植（deferred，`inbandError` 恒为 null）。
 */
class PluginStreamGuardSniffer(
    private val profile: PluginStreamGuardProfile,
    private val maxEventBytes: Long = PluginStreamGuardDefaults.MAX_EVENT_BYTES.toLong(),
) {
    private val line = ByteArrayOutputStream()
    private val data = ByteArrayOutputStream()
    private var lineBytes = 0
    private var eventBytes = 0L
    private var skippingEvent = false
    private var skipLf = false
    private var firstLineSeen = false

    var done: Boolean = false
        private set

    var nonErrorEventSeen: Boolean = false
        private set

    /** 首个被识别的 `error` 体（对应上游 plain 的 `usage.failure` / workbuddy 的 `workbuddy_failure`）。 */
    var inbandError: PluginStreamGuardInbandError? = null
        private set

    fun feed(bytes: ByteArray) {
        for (raw in bytes) {
            val b = raw.toInt() and 0xFF
            if (skipLf) {
                skipLf = false
                if (b == 0x0A) continue
            }
            if (b == 0x0D || b == 0x0A) {
                consumeLine()
                skipLf = b == 0x0D
            } else {
                lineBytes++
                eventBytes++
                if (eventBytes > maxEventBytes) {
                    line.reset()
                    data.reset()
                    // 超大事件只在下一个空行恢复，余段不能被误认成新事件。
                    skippingEvent = true
                }
                if (!skippingEvent) line.write(b)
            }
        }
    }

    /** 上游 `ends_with_event_boundary()`：行缓冲、事件数据缓冲均为空且未在跳过超大事件。 */
    fun endsWithEventBoundary(): Boolean = lineBytes == 0 && data.size() == 0 && !skippingEvent

    /** 上游 `finish()`：EOF 时把末尾未闭合的行/事件当作完整边界。 */
    fun finish() {
        if (lineBytes > 0) consumeLine()
        if (!skippingEvent) consumeData(complete = true)
        line.reset()
        data.reset()
        lineBytes = 0
        eventBytes = 0
        skippingEvent = false
        skipLf = false
    }

    private fun consumeLine() {
        if (lineBytes > 0) {
            eventBytes++
            if (eventBytes > maxEventBytes) {
                line.reset()
                data.reset()
                skippingEvent = true
            }
        }
        if (lineBytes == 0) {
            if (!skippingEvent) consumeData(complete = true)
            data.reset()
            eventBytes = 0
            skippingEvent = false
        } else if (!skippingEvent) {
            val rawLine = line.toByteArray()
            val text = if (!firstLineSeen) stripBom(rawLine) else rawLine
            val payload: ByteArray? = when {
                text.size >= 5 && text[0] == 'd'.code.toByte() && text[1] == 'a'.code.toByte() &&
                    text[2] == 't'.code.toByte() && text[3] == 'a'.code.toByte() && text[4] == ':'.code.toByte() ->
                    text.copyOfRange(5, text.size)

                text.size == 4 && text[0] == 'd'.code.toByte() && text[1] == 'a'.code.toByte() &&
                    text[2] == 't'.code.toByte() && text[3] == 'a'.code.toByte() -> ByteArray(0)

                else -> null
            }
            if (payload != null) {
                val p = if (payload.isNotEmpty() && payload[0] == ' '.code.toByte()) payload.copyOfRange(1, payload.size) else payload
                data.write(p)
                data.write(0x0A)
                if (trimAscii(data.toByteArray()).contentEquals("[DONE]".toByteArray(Charsets.US_ASCII))) {
                    // 行内即判：`data: [DONE]\n` 不需要尾空行。
                    done = true
                }
                // 聚合器逐行识别错误；WorkBuddy 完整 JSON 行到达即可记住，不能等空行而漏过聚合早退。
                if (profile == PluginStreamGuardProfile.WORKBUDDY) consumeData(complete = false)
            }
        }
        firstLineSeen = true
        line.reset()
        lineBytes = 0
    }

    private fun consumeData(complete: Boolean) {
        val bytes = data.toByteArray()
        val text = decodeUtf8Strict(bytes) ?: return
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        if (trimmed == "[DONE]") {
            done = done || complete
            return
        }
        if (!containsSubstring(bytes, "usage") && !containsSubstring(bytes, "error")) {
            if (complete) nonErrorEventSeen = true
            return
        }
        val parsed = GuardJson.parse(text)
        if (parsed !is GuardJsonValue.Obj) {
            if (complete) nonErrorEventSeen = true
            return
        }
        when (profile) {
            PluginStreamGuardProfile.STRICT -> return
            PluginStreamGuardProfile.WORKBUDDY -> {
                val err = parsed.fields["error"]
                if (err != null && isGuardTruthy(err) && inbandError == null) inbandError = extractInbandError(err)
                return
            }

            PluginStreamGuardProfile.PLAIN -> {
                val err = parsed.fields["error"]
                if (err != null && isGuardTruthy(err)) {
                    if (inbandError == null) inbandError = extractInbandError(err)
                } else if (complete) {
                    nonErrorEventSeen = true
                }
            }
        }
    }

    private fun stripBom(bytes: ByteArray): ByteArray {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return bytes.copyOfRange(3, bytes.size)
        }
        return bytes
    }
}

/**
 * 流式守卫策略状态机。
 *
 * 调用契约（与上游 `RpcStream::poll_next` 一一对应）：
 * - 事件驱动：`onChunk` / `onDoneOk` / `onDoneErr` / `onFailed` / `onClosed` 对应通道里的 `StreamEvent`；
 * - 无事件可读（上游 `Poll::Pending`）时调用 `onTick(now)` 评估到期定时器；
 * - 首帧预检：`beginPeek()` 之后用同一组 `onXxx` 喂事件，直到 `step.peek` 为 `Released` / `Rejected`；
 * - done grace 到期：`onTick` 返回 `drain = AWAITING_QUEUE`，随后把已排队事件逐条交给 `drainQueued`，
 *   队列空时调用 `finishDrain`；排空期间禁止调用 `onChunk` 等普通入口（`IllegalStateException`）。
 *
 * 所有时间参数 `nowMs` 由调用方注入，单位毫秒，单调递增（不强制，但截止比较按数值进行）。
 */
class PluginStreamGuardPolicy(
    val config: PluginStreamGuardConfig = PluginStreamGuardConfig(),
    val profile: PluginStreamGuardProfile = PluginStreamGuardProfile.PLAIN,
    /** 上游 `raw()`：裸转发流（Mock / 测试 provider），不进 idle/done grace，分片原样下发。 */
    val raw: Boolean = false,
    val classifier: PluginStreamGuardClassifier = PluginStreamGuardClassifier(),
    val hooks: PluginStreamGuardHooks = PluginStreamGuardHooks.None,
) {
    private val activity = SseActivityScanner()
    private val sniffer = PluginStreamGuardSniffer(profile, config.maxEventBytes.toLong())

    private var idleTimeoutMs: Long? = null
    private var idleDeadlineMs: Long? = null
    private var doneDeadlineMs: Long? = null
    private var ended = false
    private var terminal: PluginStreamGuardTerminal? = null
    private var failure: PluginStreamGuardFailure? = null

    private var workbuddyTailDeadlineMs: Long? = null
    private var workbuddyTailEvents = 0
    private var workbuddyTailBytes = 0

    private var peeking = false
    private var responseCommitted = false
    private var peekBufferedBytes = 0L
    private var peekChunksRead = 0
    private var peekInactiveChunks = 0
    private val peekBuffer = ArrayList<ByteArray>()

    private val pending = ArrayDeque<ByteArray>()

    private var draining = false
    private var drainConsumed = 0

    private var deliveredBytes = 0L
    private var suppressedChunks = 0
    private var creditReturned = 0L

    private val doneFrame: ByteArray
        get() = PluginStreamGuardDefaults.DONE_FRAME.toByteArray(Charsets.UTF_8)
    private val synthesizedDoneFrame: ByteArray
        get() = PluginStreamGuardDefaults.SYNTHESIZED_DONE_FRAME.toByteArray(Charsets.UTF_8)
    private val boundaryPad: ByteArray
        get() = PluginStreamGuardDefaults.EVENT_BOUNDARY_PAD.toByteArray(Charsets.UTF_8)

    /**
     * 上游 `with_idle_timeout(timeout)`：仅流式请求调用。尚未 done/ended 且非 raw 时武装 idle 截止；
     * 否则走 `syncDoneGrace`（已观察 `[DONE]` 时撤销 idle 并一次性武装 grace）。
     */
    fun withIdleTimeout(timeoutMs: Long, nowMs: Long): PluginStreamGuardPolicy {
        idleTimeoutMs = timeoutMs
        if (!sniffer.done && !ended && !raw) {
            idleDeadlineMs = nowMs + timeoutMs
        } else {
            syncDoneGrace(nowMs)
        }
        return this
    }

    /** 只读快照。 */
    fun snapshot(): PluginStreamGuardSnapshot = PluginStreamGuardSnapshot(
        phase = currentPhase(),
        peeking = peeking,
        responseCommitted = responseCommitted,
        doneObserved = sniffer.done,
        draining = draining,
        idleTimeoutMs = idleTimeoutMs,
        idleDeadlineMs = idleDeadlineMs,
        doneGraceMs = config.doneGraceMs,
        doneDeadlineMs = doneDeadlineMs,
        workbuddyTailDeadlineMs = workbuddyTailDeadlineMs,
        workbuddyTailEvents = workbuddyTailEvents,
        workbuddyTailBytes = workbuddyTailBytes,
        peekBufferedBytes = peekBufferedBytes,
        peekChunksRead = peekChunksRead,
        peekInactiveChunks = peekInactiveChunks,
        pendingSyntheticFrames = pending.size,
        failure = failure,
        terminal = terminal,
        deliveredBytes = deliveredBytes,
        suppressedChunks = suppressedChunks,
        creditBytesReturned = creditReturned,
    )

    // ------------------------------------------------------------------------------------------
    // 首帧预检（上游 peek_initial_inband_error，stream.rs:533-736）
    // ------------------------------------------------------------------------------------------

    /**
     * 开始 2xx 建流前的首帧错误预检。只能从 BEFORE_DONE 且未终止的状态开始。
     * 预检期间不产生任何 `deliver`，缓冲帧在放行时一次性交付；拒绝时 `responseCommitted` 保持 false。
     */
    fun beginPeek(): PluginStreamGuardStep {
        check(!ended) { "peek cannot start after terminal" }
        check(!peeking) { "peek already active" }
        check(!draining) { "peek cannot start while draining" }
        check(!sniffer.done) { "peek cannot start after [DONE]" }
        peeking = true
        peekBufferedBytes = 0
        peekChunksRead = 0
        peekInactiveChunks = 0
        peekBuffer.clear()
        return step(peek = PluginStreamGuardPeekOutcome.Waiting)
    }

    private fun peekChunk(bytes: ByteArray, nowMs: Long): PluginStreamGuardStep {
        val credit = bytes.size + config.frameOverheadBytes
        creditReturned += credit
        val active = activity.feed(bytes)
        sniffer.feed(bytes)
        peekBufferedBytes += bytes.size
        if (active) {
            peekChunksRead++
            resetIdleTimer(nowMs)
        } else {
            peekInactiveChunks++
        }
        peekBuffer.add(bytes)
        // 循环顶部的检查顺序：error → done → non_error_event → 上限。
        val err = sniffer.inbandError
        if (err != null) {
            return rejectPeek(classifier.frameFailure(err), PluginStreamGuardPeekRejectReason.INBAND_ERROR, PluginStreamGuardTerminalReason.PEEK_INBAND_ERROR, nowMs, credit)
        }
        if (sniffer.done) {
            peeking = false
            responseCommitted = true
            syncDoneGrace(nowMs)
            val frames = peekBuffer.toList()
            peekBuffer.clear()
            return step(deliver = frames, credit = credit, peek = PluginStreamGuardPeekOutcome.Released(PluginStreamGuardPeekReleaseReason.DONE_SEEN))
        }
        if (sniffer.nonErrorEventSeen) {
            return releasePeek(PluginStreamGuardPeekReleaseReason.NON_ERROR_EVENT_SEEN, credit)
        }
        if (peekBufferedBytes >= config.peekMaxBufferedBytes ||
            peekChunksRead >= config.peekMaxActiveChunks ||
            peekInactiveChunks >= config.peekMaxInactiveChunks
        ) {
            return releasePeek(PluginStreamGuardPeekReleaseReason.PEEK_LIMIT, credit)
        }
        // 上游在 wait 分支里由 idle_sleep 先胜出（biased select）；到达时没有更高优先级的放行条件，直接判超时。
        val idleDeadline = idleDeadlineMs
        if (idleDeadline != null && nowMs >= idleDeadline) {
            return rejectPeek(peekTimeoutFailure(), PluginStreamGuardPeekRejectReason.IDLE_TIMEOUT, PluginStreamGuardTerminalReason.IDLE_TIMEOUT, nowMs, credit)
        }
        return step(credit = credit, peek = PluginStreamGuardPeekOutcome.Waiting)
    }

    private fun peekTimeoutFailure(): PluginStreamGuardFailure {
        val timeoutMs = idleTimeoutMs ?: 0L
        return PluginStreamGuardFailure(504, "upstream_timeout", PluginStreamGuardDefaults.idleTimeoutMessage(timeoutMs), "proxy_error")
    }

    private fun releasePeek(reason: PluginStreamGuardPeekReleaseReason, credit: Int): PluginStreamGuardStep {
        peeking = false
        responseCommitted = true
        val frames = peekBuffer.toList()
        peekBuffer.clear()
        return step(deliver = frames, credit = credit, peek = PluginStreamGuardPeekOutcome.Released(reason))
    }

    private fun rejectPeek(
        failure: PluginStreamGuardFailure,
        reason: PluginStreamGuardPeekRejectReason,
        terminalReason: PluginStreamGuardTerminalReason,
        nowMs: Long,
        credit: Int,
    ): PluginStreamGuardStep {
        peeking = false
        clearTimers()
        peekBuffer.clear()
        ended = true
        val t = PluginStreamGuardTerminal(PluginStreamGuardTerminalKind.FAILED, failure, terminalReason)
        terminal = t
        hooks.onTerminal(t, nowMs)
        return step(credit = credit, peek = PluginStreamGuardPeekOutcome.Rejected(failure, reason), terminal = t)
    }

    // ------------------------------------------------------------------------------------------
    // 事件入口
    // ------------------------------------------------------------------------------------------

    /** 通道里的 `StreamEvent::Chunk(bytes)`（上游 poll_next 的 chunk 分支，stream.rs:1074-1105）。 */
    fun onChunk(bytes: ByteArray, nowMs: Long): PluginStreamGuardStep {
        check(!draining) { "done-grace drain in progress: feed queued events through drainQueued/finishDrain" }
        if (ended) {
            suppressedChunks++
            hooks.onFrameSuppressed(bytes.size, "after_terminal", nowMs)
            return step(suppressed = 1)
        }
        if (peeking) return peekChunk(bytes, nowMs)
        if (raw) {
            val credit = bytes.size + config.frameOverheadBytes
            creditReturned += credit
            deliveredBytes += bytes.size
            return step(deliver = listOf(bytes), credit = credit)
        }
        val credit = bytes.size + config.frameOverheadBytes
        creditReturned += credit
        if (workbuddyTailDeadlineMs != null) return workbuddyTailChunk(bytes, nowMs, credit)

        val wasDone = sniffer.done
        val wasBoundary = sniffer.endsWithEventBoundary()
        val active = activity.feed(bytes)
        sniffer.feed(bytes)
        captureFrameFailure()
        if (profile == PluginStreamGuardProfile.WORKBUDDY && failure != null) armWorkbuddyTail(nowMs)

        if (sniffer.done) {
            syncDoneGrace(nowMs)
            if (wasDone && wasBoundary && !active) {
                suppressedChunks++
                hooks.onFrameSuppressed(bytes.size, "post_done_keepalive", nowMs)
                return step(credit = credit, suppressed = 1)
            }
            deliveredBytes += bytes.size
            return step(deliver = listOf(bytes), credit = credit)
        }
        if (active) {
            resetIdleTimer(nowMs)
            deliveredBytes += bytes.size
            return step(deliver = listOf(bytes), credit = credit)
        }
        val idleDeadline = idleDeadlineMs
        if (idleDeadline != null && nowMs >= idleDeadline) {
            // 心跳/空块到达时 idle 已过期：立刻收尾，该分片被丢弃（不先下发）。
            suppressedChunks++
            hooks.onFrameSuppressed(bytes.size, "idle_timeout_race", nowMs)
            val t = finishIdleTimeout(nowMs)
            return step(deliver = drainPending(), credit = credit, suppressed = 1, terminal = t)
        }
        deliveredBytes += bytes.size
        return step(deliver = listOf(bytes), credit = credit)
    }

    /** 通道里的 `StreamEvent::Done(Ok(_))`：插件控制层正常收尾。 */
    fun onDoneOk(nowMs: Long): PluginStreamGuardStep {
        check(!draining) { "done-grace drain in progress: feed queued events through drainQueued/finishDrain" }
        if (ended) return step()
        if (peeking) return peekDoneOk(nowMs)
        if (raw) {
            ended = true
            val t = PluginStreamGuardTerminal(PluginStreamGuardTerminalKind.COMPLETED, null, PluginStreamGuardTerminalReason.RAW_DONE_OK)
            terminal = t
            hooks.onTerminal(t, nowMs)
            return step(terminal = t)
        }
        if (workbuddyTailDeadlineMs != null) {
            val t = finishWorkbuddyTail(PluginStreamGuardTerminalReason.WORKBUDDY_TAIL_DONE, nowMs)
            return step(deliver = drainPending(), terminal = t)
        }
        clearTimers()
        sniffer.finish()
        captureFrameFailure()
        if (!sniffer.done && failure != null) {
            // 失败槽已有值却没有真实 [DONE]：不补成功终态，改走 502 错误收尾。
            val t = finishWithError(PluginStreamGuardDefaults.MISSING_DONE_MESSAGE, PluginStreamGuardTerminalReason.PROTOCOL_MISSING_DONE, nowMs)
            return step(deliver = drainPending(), terminal = t)
        }
        if (!sniffer.done) pending.addLast(synthesizedDoneFrame)
        ended = true
        val t = PluginStreamGuardTerminal(PluginStreamGuardTerminalKind.COMPLETED, failure, PluginStreamGuardTerminalReason.DONE_OK)
        terminal = t
        hooks.onTerminal(t, nowMs)
        return step(deliver = drainPending(), terminal = t)
    }

    /** 通道里的 `StreamEvent::Done(Err(error))`：插件控制层报告失败。 */
    fun onDoneErr(error: PluginStreamGuardWireError, nowMs: Long): PluginStreamGuardStep {
        check(!draining) { "done-grace drain in progress: feed queued events through drainQueued/finishDrain" }
        if (ended) return step()
        if (peeking) return peekDoneErr(error, nowMs)
        if (raw) {
            ended = true
            val t = PluginStreamGuardTerminal(
                PluginStreamGuardTerminalKind.FAILED,
                classifier.error(502, error.code ?: "runtime_stream_interrupted", error.message),
                PluginStreamGuardTerminalReason.RAW_DONE_ERR,
            )
            terminal = t
            hooks.onTerminal(t, nowMs)
            return step(terminal = t)
        }
        if (workbuddyTailDeadlineMs != null) {
            captureFailure(classifier.controlError(profile, error))
            val t = finishWorkbuddyTail(PluginStreamGuardTerminalReason.WORKBUDDY_TAIL_DONE_ERR, nowMs)
            return step(deliver = drainPending(), terminal = t)
        }
        val t = handleDoneErr(error, nowMs)
        return step(deliver = drainPending(), terminal = t)
    }

    /** 通道里的 `StreamEvent::Failed(message)`。 */
    fun onFailed(message: String, nowMs: Long): PluginStreamGuardStep {
        check(!draining) { "done-grace drain in progress: feed queued events through drainQueued/finishDrain" }
        if (ended) return step()
        if (peeking) return peekFailed(message, nowMs)
        if (raw) {
            ended = true
            val t = PluginStreamGuardTerminal(
                PluginStreamGuardTerminalKind.FAILED,
                classifier.error(502, "runtime_stream_interrupted", message),
                PluginStreamGuardTerminalReason.RAW_FAILED,
            )
            terminal = t
            hooks.onTerminal(t, nowMs)
            return step(terminal = t)
        }
        if (workbuddyTailDeadlineMs != null) {
            captureFailure(classifier.error(502, "runtime_stream_interrupted", PluginStreamGuardDefaults.WORKBUDDY_TAIL_INTERRUPTED_MESSAGE))
            val t = finishWorkbuddyTail(PluginStreamGuardTerminalReason.WORKBUDDY_TAIL_INTERRUPTED, nowMs)
            return step(deliver = drainPending(), terminal = t)
        }
        val t = handleFailed(message, nowMs)
        return step(deliver = drainPending(), terminal = t)
    }

    /** 通道在收尾信号前关闭（`recv` → None / `try_recv` → Disconnected）。 */
    fun onClosed(nowMs: Long): PluginStreamGuardStep {
        check(!draining) { "done-grace drain in progress: feed queued events through drainQueued/finishDrain" }
        if (ended) return step()
        if (peeking) return peekClosed(nowMs)
        if (raw) {
            ended = true
            val t = PluginStreamGuardTerminal(
                PluginStreamGuardTerminalKind.FAILED,
                classifier.error(502, "runtime_stream_interrupted", PluginStreamGuardDefaults.STREAM_INTERRUPTED_MESSAGE),
                PluginStreamGuardTerminalReason.RAW_CLOSED,
            )
            terminal = t
            hooks.onTerminal(t, nowMs)
            return step(terminal = t)
        }
        if (workbuddyTailDeadlineMs != null) {
            captureFailure(classifier.error(502, "runtime_stream_interrupted", PluginStreamGuardDefaults.WORKBUDDY_TAIL_INTERRUPTED_MESSAGE))
            val t = finishWorkbuddyTail(PluginStreamGuardTerminalReason.WORKBUDDY_TAIL_INTERRUPTED, nowMs)
            return step(deliver = drainPending(), terminal = t)
        }
        val t = finishWithError(PluginStreamGuardDefaults.STREAM_INTERRUPTED_MESSAGE, PluginStreamGuardTerminalReason.STREAM_CLOSED, nowMs)
        return step(deliver = drainPending(), terminal = t)
    }

    /**
     * 上游 `Poll::Pending` 时的定时器评估：done grace 到期 → 请求排空（`drain = AWAITING_QUEUE`）；
     * idle 到期 → 空闲超时收尾；WorkBuddy 尾部预算到期 → 尾部收口。
     */
    fun onTick(nowMs: Long): PluginStreamGuardStep {
        if (ended) return step()
        if (peeking) {
            val idleDeadline = idleDeadlineMs
            if (idleDeadline != null && nowMs >= idleDeadline) {
                return rejectPeek(peekTimeoutFailure(), PluginStreamGuardPeekRejectReason.IDLE_TIMEOUT, PluginStreamGuardTerminalReason.IDLE_TIMEOUT, nowMs, 0)
            }
            return step(peek = PluginStreamGuardPeekOutcome.Waiting)
        }
        if (raw) return step()
        if (draining) return step(drain = PluginStreamGuardDrainStatus.AWAITING_QUEUE)
        if (workbuddyTailDeadlineMs != null) {
            if (tailExhausted(nowMs)) {
                val t = finishWorkbuddyTail(PluginStreamGuardTerminalReason.WORKBUDDY_TAIL_EXPIRED, nowMs)
                return step(deliver = drainPending(), terminal = t)
            }
            return step()
        }
        syncDoneGrace(nowMs)
        val doneDeadline = doneDeadlineMs
        if (doneDeadline != null && nowMs >= doneDeadline) {
            // 上游 finish_done_grace 同步排空；这里把「有界排空」交给调用方驱动（调用方持有真实通道）。
            clearTimers()
            draining = true
            drainConsumed = 0
            hooks.onDoneGraceExpired(nowMs)
            return step(drain = PluginStreamGuardDrainStatus.AWAITING_QUEUE)
        }
        val idleDeadline = idleDeadlineMs
        if (idleDeadline != null && nowMs >= idleDeadline) {
            val t = finishIdleTimeout(nowMs)
            return step(deliver = drainPending(), terminal = t)
        }
        return step()
    }

    // ------------------------------------------------------------------------------------------
    // done grace 有界排空（上游 finish_done_grace，stream.rs:876-930）
    // ------------------------------------------------------------------------------------------

    /**
     * 排空一条已排队事件。返回 `drain = AWAITING_QUEUE` 表示继续喂；`FINISHED` 表示排空结束：
     * 要么本步给出了 `terminal`，要么 WorkBuddy 尾部被武装（`terminal == null`，后续事件走普通入口）。
     */
    fun drainQueued(event: PluginStreamGuardQueuedEvent, nowMs: Long): PluginStreamGuardStep {
        check(draining) { "not draining: call onTick after done grace deadline first" }
        drainConsumed++
        return when (event) {
            PluginStreamGuardQueuedEvent.Head -> {
                if (drainConsumed >= config.maxDoneGraceDrain) {
                    val t = finishDrainNormal(nowMs)
                    step(deliver = drainPending(), drain = PluginStreamGuardDrainStatus.FINISHED, terminal = t)
                } else {
                    step(drain = PluginStreamGuardDrainStatus.AWAITING_QUEUE)
                }
            }

            is PluginStreamGuardQueuedEvent.Chunk -> {
                val bytes = event.bytes
                val credit = bytes.size + config.frameOverheadBytes
                creditReturned += credit
                val active = activity.feed(bytes)
                sniffer.feed(bytes)
                captureFrameFailure()
                if (profile == PluginStreamGuardProfile.WORKBUDDY && failure != null) armWorkbuddyTail(nowMs)
                if (workbuddyTailDeadlineMs != null) {
                    // 上游：pending.push_back(bytes); return; —— 错误正文先暂停，转 WorkBuddy 尾部补齐终态。
                    draining = false
                    deliveredBytes += bytes.size
                    return step(deliver = listOf(bytes), credit = credit, drain = PluginStreamGuardDrainStatus.FINISHED)
                }
                if (active) {
                    deliveredBytes += bytes.size
                    if (drainConsumed >= config.maxDoneGraceDrain) {
                        val t = finishDrainNormal(nowMs)
                        return step(deliver = listOf(bytes), credit = credit, drain = PluginStreamGuardDrainStatus.FINISHED, terminal = t)
                    }
                    return step(deliver = listOf(bytes), credit = credit, drain = PluginStreamGuardDrainStatus.AWAITING_QUEUE)
                }
                suppressedChunks++
                hooks.onFrameSuppressed(bytes.size, "done_grace_drain_inactive", nowMs)
                if (drainConsumed >= config.maxDoneGraceDrain) {
                    val t = finishDrainNormal(nowMs)
                    return step(credit = credit, suppressed = 1, drain = PluginStreamGuardDrainStatus.FINISHED, terminal = t)
                }
                return step(credit = credit, suppressed = 1, drain = PluginStreamGuardDrainStatus.AWAITING_QUEUE)
            }

            PluginStreamGuardQueuedEvent.DoneOk -> {
                draining = false
                sniffer.finish()
                captureFrameFailure()
                ended = true
                val t = PluginStreamGuardTerminal(PluginStreamGuardTerminalKind.COMPLETED, failure, PluginStreamGuardTerminalReason.DONE_OK)
                terminal = t
                hooks.onTerminal(t, nowMs)
                step(deliver = drainPending(), drain = PluginStreamGuardDrainStatus.FINISHED, terminal = t)
            }

            is PluginStreamGuardQueuedEvent.DoneErr -> {
                draining = false
                val t = handleDoneErr(event.error, nowMs)
                step(deliver = drainPending(), drain = PluginStreamGuardDrainStatus.FINISHED, terminal = t)
            }

            is PluginStreamGuardQueuedEvent.Failed -> {
                draining = false
                val t = handleFailed(event.message, nowMs)
                step(deliver = drainPending(), drain = PluginStreamGuardDrainStatus.FINISHED, terminal = t)
            }

            PluginStreamGuardQueuedEvent.Closed -> {
                draining = false
                val t = finishWithError(PluginStreamGuardDefaults.STREAM_INTERRUPTED_MESSAGE, PluginStreamGuardTerminalReason.STREAM_CLOSED, nowMs)
                step(deliver = drainPending(), drain = PluginStreamGuardDrainStatus.FINISHED, terminal = t)
            }
        }
    }

    /**
     * 已排队通道为空（上游 `try_recv` → Empty）或 16 条配额用尽：正常收口。
     * 只允许在 `onTick` 返回 `AWAITING_QUEUE` 后调用。
     */
    fun finishDrain(nowMs: Long): PluginStreamGuardStep {
        check(draining) { "not draining: call onTick after done grace deadline first" }
        val t = finishDrainNormal(nowMs)
        return step(deliver = drainPending(), drain = PluginStreamGuardDrainStatus.FINISHED, terminal = t)
    }

    private fun finishDrainNormal(nowMs: Long): PluginStreamGuardTerminal {
        draining = false
        sniffer.finish()
        captureFrameFailure()
        ended = true
        val t = PluginStreamGuardTerminal(PluginStreamGuardTerminalKind.COMPLETED, failure, PluginStreamGuardTerminalReason.DONE_GRACE_EXPIRED)
        terminal = t
        hooks.onTerminal(t, nowMs)
        return t
    }

    // ------------------------------------------------------------------------------------------
    // 计时器（上游 stream.rs:363-412）
    // ------------------------------------------------------------------------------------------

    private fun clearTimers() {
        idleDeadlineMs = null
        doneDeadlineMs = null
    }

    private fun resetIdleTimer(nowMs: Long) {
        if (raw || ended || sniffer.done) return
        val timeout = idleTimeoutMs ?: return
        idleDeadlineMs = nowMs + timeout
    }

    /**
     * 上游 `sync_done_grace`：已观察 `[DONE]` 且不存在未决 WorkBuddy 错误/尾部时撤销 idle，
     * 并只在 `doneDeadlineMs == null` 时一次性武装 grace（之后绝不重设）。
     * 注意上游条件 `workbuddy_error().is_some()` 读的是失败槽本身，普通 provider 的失败槽有值同样阻止武装。
     */
    private fun syncDoneGrace(nowMs: Long) {
        if (raw || ended || !sniffer.done) return
        if (workbuddyTailDeadlineMs != null || failure != null) return
        idleDeadlineMs = null
        if (doneDeadlineMs == null) {
            doneDeadlineMs = nowMs + config.doneGraceMs
            hooks.onDoneGraceArmed(doneDeadlineMs!!, nowMs)
        }
    }

    // ------------------------------------------------------------------------------------------
    // 失败槽（上游 capture_failure / capture_frame_failure，stream.rs:738-773）
    // ------------------------------------------------------------------------------------------

    private fun captureFrameFailure() {
        val err = sniffer.inbandError ?: return
        when (profile) {
            // strict::stream_failure 的 provider 专属分类 / 私有失败槽未移植（deferred）。
            PluginStreamGuardProfile.STRICT -> return
            PluginStreamGuardProfile.WORKBUDDY -> captureFailure(classifier.workbuddyFrameFailure(err))
            PluginStreamGuardProfile.PLAIN -> captureFailure(classifier.frameFailure(err))
        }
    }

    /**
     * 写失败槽：
     * - 空槽直接写入；
     * - PLAIN / WORKBUDDY 首写优先（WorkBuddy 的 `merge(previous, error)` 字段合并 deferred，保留首个）；
     * - STRICT：`stopped(error)` 且槽内不是已确认的 499/504 时覆盖。
     */
    private fun captureFailure(error: PluginStreamGuardFailure) {
        val current = failure
        if (current == null) {
            failure = error
            return
        }
        if (profile == PluginStreamGuardProfile.STRICT &&
            classifier.isStopped(error) &&
            current.statusCode != 499 && current.statusCode != 504
        ) {
            failure = error
        }
    }

    private fun captureFailureOrNull(error: PluginStreamGuardFailure?) {
        if (error != null) captureFailure(error)
    }

    // ------------------------------------------------------------------------------------------
    // 收尾分支
    // ------------------------------------------------------------------------------------------

    private fun handleDoneErr(error: PluginStreamGuardWireError, nowMs: Long): PluginStreamGuardTerminal {
        clearTimers()
        if (profile == PluginStreamGuardProfile.WORKBUDDY || profile == PluginStreamGuardProfile.STRICT) {
            sniffer.finish()
            captureFrameFailure()
        }
        return when (profile) {
            PluginStreamGuardProfile.STRICT -> {
                val declared = classifier.controlError(profile, error)
                finishStrictError(declared, needsBoundary = false, nowMs = nowMs, reason = PluginStreamGuardTerminalReason.DONE_ERR)
            }

            PluginStreamGuardProfile.WORKBUDDY -> {
                captureFailure(classifier.controlError(profile, error))
                finishWithError(error.message, PluginStreamGuardTerminalReason.DONE_ERR, nowMs)
            }

            PluginStreamGuardProfile.PLAIN -> {
                captureFailure(classifier.controlError(profile, error))
                finishWithError(error.message, PluginStreamGuardTerminalReason.DONE_ERR, nowMs)
            }
        }
    }

    private fun handleFailed(message: String, nowMs: Long): PluginStreamGuardTerminal {
        clearTimers()
        if (profile == PluginStreamGuardProfile.STRICT) {
            sniffer.finish()
            captureFrameFailure()
            val fatal = classifier.strictFatal(502, "runtime_stream_interrupted")
            return finishStrictError(fatal, needsBoundary = false, nowMs = nowMs, reason = PluginStreamGuardTerminalReason.FAILED_EVENT)
        }
        return finishWithError(message, PluginStreamGuardTerminalReason.FAILED_EVENT, nowMs)
    }

    /** 上游 `finish_with_error`（stream.rs:776-812）。 */
    private fun finishWithError(message: String, reason: PluginStreamGuardTerminalReason, nowMs: Long): PluginStreamGuardTerminal {
        clearTimers()
        sniffer.finish()
        captureFrameFailure()
        if (profile == PluginStreamGuardProfile.STRICT) {
            val fatal = classifier.strictFatal(502, "runtime_stream_interrupted")
            return finishStrictError(fatal, needsBoundary = false, nowMs = nowMs, reason = reason)
        }
        if (profile == PluginStreamGuardProfile.WORKBUDDY) {
            if (failure == null) captureFailure(classifier.error(502, "runtime_stream_interrupted", message))
            ended = true
            val synthetic = !sniffer.done && !raw
            val t = PluginStreamGuardTerminal(PluginStreamGuardTerminalKind.FAILED, failure, reason)
            terminal = t
            hooks.onTerminal(t, nowMs)
            if (synthetic) {
                // 上游 workbuddy_synthetic：下一轮 poll 顶部把工作流错误体补成 SSE 帧再收尾。
                val f = failure
                if (f != null) pending.addLast(classifier.renderWorkbuddyStreamFrame(f))
            }
            return t
        }
        captureFailure(classifier.error(502, "runtime_stream_interrupted", message))
        ended = true
        val t = PluginStreamGuardTerminal(PluginStreamGuardTerminalKind.FAILED, failure, reason)
        terminal = t
        hooks.onTerminal(t, nowMs)
        if (sniffer.done) {
            // 插件自己已经收尾过了：再写一条会让客户端收到两个终止信号。
            return t
        }
        pending.addLast(proxyErrorFrame(message))
        if (failure == null) pending.addLast(synthesizedDoneFrame)
        return t
    }

    /** 上游 `finish_strict_error_with_boundary`（stream.rs:972-994）。 */
    private fun finishStrictError(
        declared: PluginStreamGuardFailure,
        needsBoundary: Boolean,
        nowMs: Long,
        reason: PluginStreamGuardTerminalReason,
    ): PluginStreamGuardTerminal {
        clearTimers()
        val prior = failure?.takeIf { it.statusCode == 499 || it.statusCode == 504 }
        val chosen = prior ?: declared
        captureFailure(chosen)
        ended = true
        val t = PluginStreamGuardTerminal(PluginStreamGuardTerminalKind.FAILED, failure, reason)
        terminal = t
        hooks.onTerminal(t, nowMs)
        if (!sniffer.done) {
            if (needsBoundary) pending.addLast(boundaryPad)
            pending.addLast(classifier.renderStrictFrame(chosen))
        }
        return t
    }

    /** 上游 `finish_idle_timeout`（stream.rs:819-873）。 */
    private fun finishIdleTimeout(nowMs: Long): PluginStreamGuardTerminal {
        val timeoutMs = idleTimeoutMs ?: 0L
        val needsBoundary = !sniffer.endsWithEventBoundary()
        clearTimers()
        sniffer.finish()
        captureFrameFailure()
        val message = PluginStreamGuardDefaults.idleTimeoutMessage(timeoutMs)
        val t: PluginStreamGuardTerminal
        when (profile) {
            PluginStreamGuardProfile.STRICT -> {
                val declared = classifier.timeoutFailure(profile, timeoutMs, nowMs)
                val prior = failure?.takeIf { it.statusCode == 499 || it.statusCode == 504 }
                val chosen = prior ?: declared
                captureFailure(chosen)
                ended = true
                if (!sniffer.done) {
                    if (needsBoundary) pending.addLast(boundaryPad)
                    pending.addLast(classifier.renderStrictFrame(chosen))
                }
                t = PluginStreamGuardTerminal(PluginStreamGuardTerminalKind.FAILED, failure, PluginStreamGuardTerminalReason.IDLE_TIMEOUT)
                terminal = t
                hooks.onIdleTimeout(t.failure ?: chosen, profile, false, nowMs)
                hooks.onTerminal(t, nowMs)
                return t
            }

            PluginStreamGuardProfile.WORKBUDDY -> {
                val declared = classifier.timeoutFailure(profile, timeoutMs, nowMs)
                captureFailure(declared)
                ended = true
                if (!sniffer.done) {
                    if (needsBoundary) pending.addLast(boundaryPad)
                    pending.addLast(proxyErrorFrame(message))
                    pending.addLast(doneFrame)
                }
                t = PluginStreamGuardTerminal(PluginStreamGuardTerminalKind.FAILED, failure, PluginStreamGuardTerminalReason.IDLE_TIMEOUT)
                terminal = t
                hooks.onIdleTimeout(t.failure ?: declared, profile, true, nowMs)
                hooks.onTerminal(t, nowMs)
                return t
            }

            PluginStreamGuardProfile.PLAIN -> {
                val declared = classifier.timeoutFailure(profile, timeoutMs, nowMs)
                captureFailure(declared)
                ended = true
                if (!sniffer.done) {
                    if (needsBoundary) pending.addLast(boundaryPad)
                    pending.addLast(proxyErrorFrame(message))
                    // `idle_timeout` 仅对流式请求开启；即使失败槽已有值也必须补 `[DONE]`。
                    pending.addLast(doneFrame)
                }
                t = PluginStreamGuardTerminal(PluginStreamGuardTerminalKind.FAILED, failure, PluginStreamGuardTerminalReason.IDLE_TIMEOUT)
                terminal = t
                hooks.onIdleTimeout(t.failure ?: declared, profile, false, nowMs)
                hooks.onTerminal(t, nowMs)
                return t
            }
        }
    }

    // ------------------------------------------------------------------------------------------
    // WorkBuddy 尾部预算（上游 WorkbuddyTail / wait_workbuddy_tail / poll_workbuddy_tail）
    // ------------------------------------------------------------------------------------------

    private fun armWorkbuddyTail(nowMs: Long) {
        if (profile != PluginStreamGuardProfile.WORKBUDDY) return
        if (workbuddyTailDeadlineMs != null || ended || failure == null) return
        clearTimers()
        workbuddyTailDeadlineMs = nowMs + config.workbuddyTailBudgetMs
        workbuddyTailEvents = 0
        workbuddyTailBytes = 0
        hooks.onWorkbuddyTailArmed(workbuddyTailDeadlineMs!!, nowMs)
    }

    private fun tailExhausted(nowMs: Long): Boolean {
        val deadline = workbuddyTailDeadlineMs ?: return false
        return nowMs >= deadline ||
            workbuddyTailEvents >= config.workbuddyTailMaxEvents ||
            workbuddyTailBytes + config.workbuddyTailChunkReserveBytes > config.workbuddyTailMaxBytes
    }

    private fun finishWorkbuddyTail(reason: PluginStreamGuardTerminalReason, nowMs: Long): PluginStreamGuardTerminal {
        clearTimers()
        workbuddyTailDeadlineMs = null
        workbuddyTailEvents = 0
        workbuddyTailBytes = 0
        sniffer.finish()
        captureFrameFailure()
        ended = true
        val t = PluginStreamGuardTerminal(PluginStreamGuardTerminalKind.FAILED, failure, reason)
        terminal = t
        hooks.onTerminal(t, nowMs)
        return t
    }

    private fun workbuddyTailChunk(bytes: ByteArray, nowMs: Long, credit: Int): PluginStreamGuardStep {
        if (tailExhausted(nowMs)) {
            // 上游在 poll_workbuddy_tail 顶部、recv 之前就收口：该分片不会被消费。
            suppressedChunks++
            hooks.onFrameSuppressed(bytes.size, "workbuddy_tail_exhausted", nowMs)
            val t = finishWorkbuddyTail(PluginStreamGuardTerminalReason.WORKBUDDY_TAIL_EXPIRED, nowMs)
            return step(deliver = drainPending(), credit = credit, suppressed = 1, terminal = t)
        }
        workbuddyTailEvents++
        workbuddyTailBytes += bytes.size
        sniffer.feed(bytes)
        captureFrameFailure()
        deliveredBytes += bytes.size
        var t: PluginStreamGuardTerminal? = null
        if (tailExhausted(nowMs)) {
            // 上游 poll_workbuddy_tail 的 loop 顶部在交付本分片后立刻复检上限并收口。
            t = finishWorkbuddyTail(PluginStreamGuardTerminalReason.WORKBUDDY_TAIL_EXPIRED, nowMs)
        }
        return step(deliver = listOf(bytes), credit = credit, terminal = t)
    }

    // ------------------------------------------------------------------------------------------
    // 预检的控制层事件（上游 peek 的 Done/Failed/Disconnected 分支，stream.rs:645-736）
    // ------------------------------------------------------------------------------------------

    private fun peekDoneOk(nowMs: Long): PluginStreamGuardStep {
        clearTimers()
        sniffer.finish()
        captureFrameFailure()
        val err = sniffer.inbandError
        if (err != null) {
            return rejectPeek(classifier.frameFailure(err), PluginStreamGuardPeekRejectReason.PLUGIN_DONE_ERROR_FRAME, PluginStreamGuardTerminalReason.PEEK_DONE_ERROR_FRAME, nowMs, 0)
        }
        if (!sniffer.done && failure != null) {
            return rejectPeek(
                classifier.error(502, "runtime_stream_interrupted", PluginStreamGuardDefaults.MISSING_DONE_MESSAGE),
                PluginStreamGuardPeekRejectReason.PLUGIN_DONE_WITHOUT_DONE,
                PluginStreamGuardTerminalReason.PEEK_MISSING_DONE,
                nowMs,
                0,
            )
        }
        if (!sniffer.done) peekBuffer.add(synthesizedDoneFrame)
        peeking = false
        responseCommitted = true
        ended = true
        val t = PluginStreamGuardTerminal(PluginStreamGuardTerminalKind.COMPLETED, failure, PluginStreamGuardTerminalReason.DONE_OK)
        terminal = t
        hooks.onTerminal(t, nowMs)
        val frames = peekBuffer.toList()
        peekBuffer.clear()
        return step(deliver = frames, peek = PluginStreamGuardPeekOutcome.Released(PluginStreamGuardPeekReleaseReason.PLUGIN_DONE_OK), terminal = t)
    }

    private fun peekDoneErr(error: PluginStreamGuardWireError, nowMs: Long): PluginStreamGuardStep {
        clearTimers()
        sniffer.finish()
        captureFrameFailure()
        val err = sniffer.inbandError
        if (err != null) {
            return rejectPeek(classifier.frameFailure(err), PluginStreamGuardPeekRejectReason.PLUGIN_DONE_ERROR_FRAME, PluginStreamGuardTerminalReason.PEEK_DONE_ERROR_FRAME, nowMs, 0)
        }
        return rejectPeek(
            classifier.controlError(profile, error),
            PluginStreamGuardPeekRejectReason.DONE_ERR,
            PluginStreamGuardTerminalReason.PEEK_DONE_ERR,
            nowMs,
            0,
        )
    }

    private fun peekFailed(message: String, nowMs: Long): PluginStreamGuardStep {
        clearTimers()
        sniffer.finish()
        captureFrameFailure()
        val err = sniffer.inbandError
        if (err != null) {
            return rejectPeek(classifier.frameFailure(err), PluginStreamGuardPeekRejectReason.INBAND_ERROR, PluginStreamGuardTerminalReason.PEEK_FAILED, nowMs, 0)
        }
        return rejectPeek(
            classifier.error(502, "runtime_stream_interrupted", message),
            PluginStreamGuardPeekRejectReason.FAILED,
            PluginStreamGuardTerminalReason.PEEK_FAILED,
            nowMs,
            0,
        )
    }

    private fun peekClosed(nowMs: Long): PluginStreamGuardStep {
        clearTimers()
        sniffer.finish()
        captureFrameFailure()
        val err = sniffer.inbandError
        if (err != null) {
            return rejectPeek(classifier.frameFailure(err), PluginStreamGuardPeekRejectReason.INBAND_ERROR, PluginStreamGuardTerminalReason.PEEK_STREAM_CLOSED, nowMs, 0)
        }
        return rejectPeek(
            classifier.error(502, "runtime_stream_interrupted", PluginStreamGuardDefaults.STREAM_INTERRUPTED_MESSAGE),
            PluginStreamGuardPeekRejectReason.STREAM_CLOSED,
            PluginStreamGuardTerminalReason.PEEK_STREAM_CLOSED,
            nowMs,
            0,
        )
    }

    // ------------------------------------------------------------------------------------------
    // 输出构造
    // ------------------------------------------------------------------------------------------

    private fun currentPhase(): PluginStreamGuardPhase = when {
        ended -> PluginStreamGuardPhase.TERMINATED
        sniffer.done -> PluginStreamGuardPhase.AFTER_DONE
        else -> PluginStreamGuardPhase.BEFORE_DONE
    }

    private fun nextDeadlineMs(): Long? {
        if (ended || draining) return null
        val tail = workbuddyTailDeadlineMs
        if (tail != null) return tail
        val deadlines = listOfNotNull(idleDeadlineMs, doneDeadlineMs)
        return deadlines.minOrNull()
    }

    private fun drainPending(): List<ByteArray> {
        if (pending.isEmpty()) return emptyList()
        val out = ArrayList<ByteArray>(pending.size)
        while (pending.isNotEmpty()) out.add(pending.removeFirst())
        return out
    }

    private fun step(
        deliver: List<ByteArray> = emptyList(),
        credit: Int = 0,
        suppressed: Int = 0,
        peek: PluginStreamGuardPeekOutcome? = null,
        drain: PluginStreamGuardDrainStatus = PluginStreamGuardDrainStatus.NOT_DRAINING,
        terminal: PluginStreamGuardTerminal? = null,
    ): PluginStreamGuardStep = PluginStreamGuardStep(
        phase = currentPhase(),
        deliver = deliver,
        creditBytes = credit,
        suppressedChunks = suppressed,
        peek = peek,
        drain = drain,
        terminal = terminal,
        nextDeadlineMs = nextDeadlineMs(),
        snapshot = snapshot(),
    )
}

// ----------------------------------------------------------------------------------------------
// 帧渲染 / 解析辅助
// ----------------------------------------------------------------------------------------------

private fun sseDataFrame(payloadJson: String): String = "data: $payloadJson\n\n"

/** 上游 `sse_frame(&json!({"error":{"message": message, "type": "proxy_error"}}))` 的字段顺序与紧凑格式。 */
private fun proxyErrorFrame(message: String): ByteArray =
    sseDataFrame("{\"error\":{\"message\":${guardJsonString(message)},\"type\":\"proxy_error\"}}").toByteArray(Charsets.UTF_8)

/** 上游 `GatewayError::payload()` 的字段顺序：message → type → code。 */
private fun errorPayloadJson(message: String, type: String, code: String?): String {
    val sb = StringBuilder("{\"error\":{\"message\":")
    sb.append(guardJsonString(message))
    sb.append(",\"type\":").append(guardJsonString(type))
    if (code != null) sb.append(",\"code\":").append(guardJsonString(code))
    sb.append("}}")
    return sb.toString()
}

private fun guardJsonString(value: String): String {
    val sb = StringBuilder(value.length + 2)
    sb.append('"')
    for (ch in value) {
        when (ch) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            '\b' -> sb.append("\\b")
            '\u000C' -> sb.append("\\f")
            else -> if (ch < ' ') sb.append("\\u").append(String.format("%04x", ch.code)) else sb.append(ch)
        }
    }
    sb.append('"')
    return sb.toString()
}

private fun trimAscii(bytes: ByteArray): ByteArray {
    var start = 0
    var end = bytes.size
    while (start < end && isAsciiWhitespace(bytes[start])) start++
    while (end > start && isAsciiWhitespace(bytes[end - 1])) end--
    return if (start == 0 && end == bytes.size) bytes else bytes.copyOfRange(start, end)
}

private fun isAsciiWhitespace(byte: Byte): Boolean {
    val v = byte.toInt() and 0xFF
    return v == 0x20 || v == 0x09 || v == 0x0A || v == 0x0D || v == 0x0B || v == 0x0C
}

private fun decodeUtf8Strict(bytes: ByteArray): String? = try {
    val decoder = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    decoder.decode(ByteBuffer.wrap(bytes)).toString()
} catch (_: CharacterCodingException) {
    null
}

private fun containsSubstring(haystack: ByteArray, needle: String): Boolean {
    val n = needle.toByteArray(Charsets.US_ASCII)
    if (n.isEmpty()) return true
    if (n.size > haystack.size) return false
    outer@ for (i in 0..haystack.size - n.size) {
        for (j in n.indices) {
            if (haystack[i + j] != n[j]) continue@outer
        }
        return true
    }
    return false
}

private fun isGuardTruthy(value: GuardJsonValue): Boolean = when (value) {
    is GuardJsonValue.Null -> false
    is GuardJsonValue.Bool -> value.value
    is GuardJsonValue.Num -> value.double != 0.0
    is GuardJsonValue.Str -> value.value.isNotEmpty()
    is GuardJsonValue.Arr, is GuardJsonValue.Obj -> true
}

private fun extractInbandError(value: GuardJsonValue): PluginStreamGuardInbandError {
    if (value is GuardJsonValue.Str) {
        return PluginStreamGuardInbandError(message = value.value, bareString = true)
    }
    if (value !is GuardJsonValue.Obj) return PluginStreamGuardInbandError(bareString = false)
    val fields = value.fields
    val message = (fields["message"] as? GuardJsonValue.Str)?.value
    val rawCode = when (val code = fields["code"]) {
        is GuardJsonValue.Str -> code.value
        is GuardJsonValue.Num -> code.integer?.toString() ?: code.raw
        else -> null
    }
    val status = ((fields["status"] ?: fields["statusCode"]) as? GuardJsonValue.Num)?.integer?.toInt()
    val providerCode = ((fields["providerCode"] ?: fields["provider_code"]) as? GuardJsonValue.Str)?.value
    val type = (fields["type"] as? GuardJsonValue.Str)?.value
    val upstreamCode = ((fields["upstreamCode"] ?: fields["upstream_code"]) as? GuardJsonValue.Num)?.integer
        ?: (fields["code"] as? GuardJsonValue.Num)?.integer
    return PluginStreamGuardInbandError(
        message = message,
        rawCode = rawCode,
        status = status,
        providerCode = providerCode,
        type = type,
        upstreamCode = upstreamCode,
        bareString = false,
    )
}

// ----------------------------------------------------------------------------------------------
// 极简 JSON 读取（只服务于守卫的错误体识别；完整协议解析仍由既有 SseFrameCoalescer / Json 路径负责）
// ----------------------------------------------------------------------------------------------

internal sealed interface GuardJsonValue {
    data class Obj(val fields: Map<String, GuardJsonValue>) : GuardJsonValue
    data class Arr(val items: List<GuardJsonValue>) : GuardJsonValue
    data class Str(val value: String) : GuardJsonValue
    data class Num(val double: Double, val integer: Long?, val raw: String) : GuardJsonValue
    data class Bool(val value: Boolean) : GuardJsonValue
    data object Null : GuardJsonValue
}

/** 总函数：任何畸形输入返回 null，绝不抛异常。 */
internal object GuardJson {
    private const val MAX_DEPTH = 64

    fun parse(text: String): GuardJsonValue? = Parser(text).run()

    private class Parser(private val src: String) {
        private var pos = 0

        fun run(): GuardJsonValue? = try {
            skipWs()
            val v = parseValue(0)
            skipWs()
            if (pos == src.length) v else null
        } catch (_: RuntimeException) {
            null
        }

        private fun skipWs() {
            while (pos < src.length) {
                val c = src[pos]
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++ else break
            }
        }

        private fun parseValue(depth: Int): GuardJsonValue {
            if (depth > MAX_DEPTH) throw IllegalArgumentException("json depth")
            skipWs()
            if (pos >= src.length) throw IllegalArgumentException("json eof")
            return when (val c = src[pos]) {
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                '"' -> GuardJsonValue.Str(parseString())
                't' -> {
                    expect("true")
                    GuardJsonValue.Bool(true)
                }

                'f' -> {
                    expect("false")
                    GuardJsonValue.Bool(false)
                }

                'n' -> {
                    expect("null")
                    GuardJsonValue.Null
                }

                else -> if (c == '-' || c in '0'..'9') parseNumber() else throw IllegalArgumentException("json token")
            }
        }

        private fun parseObject(depth: Int): GuardJsonValue.Obj {
            pos++ // '{'
            val fields = LinkedHashMap<String, GuardJsonValue>()
            skipWs()
            if (pos < src.length && src[pos] == '}') {
                pos++
                return GuardJsonValue.Obj(fields)
            }
            while (true) {
                skipWs()
                if (pos >= src.length || src[pos] != '"') throw IllegalArgumentException("json key")
                val key = parseString()
                skipWs()
                if (pos >= src.length || src[pos] != ':') throw IllegalArgumentException("json colon")
                pos++
                fields[key] = parseValue(depth + 1)
                skipWs()
                if (pos >= src.length) throw IllegalArgumentException("json eof")
                when (src[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return GuardJsonValue.Obj(fields)
                    }

                    else -> throw IllegalArgumentException("json object")
                }
            }
        }

        private fun parseArray(depth: Int): GuardJsonValue.Arr {
            pos++ // '['
            val items = ArrayList<GuardJsonValue>()
            skipWs()
            if (pos < src.length && src[pos] == ']') {
                pos++
                return GuardJsonValue.Arr(items)
            }
            while (true) {
                items.add(parseValue(depth + 1))
                skipWs()
                if (pos >= src.length) throw IllegalArgumentException("json eof")
                when (src[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return GuardJsonValue.Arr(items)
                    }

                    else -> throw IllegalArgumentException("json array")
                }
            }
        }

        private fun parseString(): String {
            pos++ // opening quote
            val sb = StringBuilder()
            while (pos < src.length) {
                val c = src[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= src.length) throw IllegalArgumentException("json escape")
                        when (val e = src[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) throw IllegalArgumentException("json unicode")
                                val hex = src.substring(pos, pos + 4)
                                pos += 4
                                sb.append(hex.toInt(16).toChar())
                            }

                            else -> throw IllegalArgumentException("json escape char")
                        }
                    }

                    else -> sb.append(c)
                }
            }
            throw IllegalArgumentException("json string")
        }

        private fun parseNumber(): GuardJsonValue.Num {
            val start = pos
            pos++
            while (pos < src.length) {
                val c = src[pos]
                if (c in '0'..'9' || c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') pos++ else break
            }
            val raw = src.substring(start, pos)
            val double = raw.toDoubleOrNull() ?: throw IllegalArgumentException("json number")
            val integer = if (raw.none { it == '.' || it == 'e' || it == 'E' }) raw.toLongOrNull() else null
            return GuardJsonValue.Num(double, integer, raw)
        }

        private fun expect(word: String) {
            if (!src.startsWith(word, pos)) throw IllegalArgumentException("json literal")
            pos += word.length
        }
    }
}
