package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Agent2API v3.7.8 「仅错误」调试流量分类器的纯 Kotlin 移植。
 *
 * 来源（oracle）：
 * - `core/debug_traffic/classify.rs`（724 行）：错误分类、2xx 流巡检、去重键
 * - `core/debug_traffic/tests.rs`：行为断言
 * - `core/debug_traffic.rs:533-600, 666-720`：`record_attempt_error` / `take_pending_2xx_error`
 *   的条目构造与 `merge_error_attempt_into`（同键去重累加 + 每请求最多 16 条上限）
 *
 * 纯函数、无网络、无数据库、无系统时钟：时间戳由调用方传入。HTTP 捕获与落库由 wiring 层负责。
 * JSON 使用 gateway-core 既有的 `kotlinx.serialization.json`（与 `Json.kt` 口径一致）。
 */
object DebugTrafficClassify {

    /** 单条请求最多保留的不同真实错误尝试数（去重后），对齐 `MAX_ERROR_ATTEMPTS_PER_REQUEST`。 */
    const val MAX_ERROR_ATTEMPTS_PER_REQUEST: Int = 16

    /** 对齐 `core/upstream/cancellation.rs::MANUAL_TERMINATED`。 */
    const val MANUAL_TERMINATED: String = "请求已被手动终止"

    /** 对齐 `core/upstream/stall.rs::IDLE_TIMEOUT_PREFIX`。 */
    const val IDLE_TIMEOUT_PREFIX: String = "流式响应空闲超时"

    /** 对齐 `core/protocol/mod.rs::LINE_TOO_LONG_MESSAGE`。 */
    const val LINE_TOO_LONG_MESSAGE: String = "上游返回的单行数据过大，已中断"

    /** 真实错误尝试分类（前后端契约值，`ErrorCaptureCategory::as_str`）。 */
    enum class ErrorCaptureCategory(val wireValue: String) {
        NON_RETRYABLE_ERROR("non_retryable_error"),
        UPSTREAM_4XX("upstream_4xx"),
        STREAM_ERROR("stream_error"),
        EMPTY_STREAM("empty_stream"),
        SSE_PARSE_ERROR("sse_parse_error"),
        BUSINESS_ERROR("business_error"),
        UNCLASSIFIED_AFTER_RETRIES("unclassified_after_retries"),
        ;

        /** 等价于 Rust `as_str`。 */
        fun asStr(): String = wireValue

        companion object {
            /** 由 wire 值（`as_str`）反查；未知值返回 null。 */
            fun fromWire(value: String): ErrorCaptureCategory? = entries.firstOrNull { it.wireValue == value }
        }
    }

    /**
     * 尝试失败时传入错误判定器的上下文（`classify.rs::AttemptErrorInput`）。
     *
     * 默认值与 Rust `#[derive(Default)]` 一致：全空 / false / 0 / reason 为空串。
     */
    data class AttemptErrorInput(
        val gatewayStatus: Int? = null,
        val errorKind: ErrorKind? = null,
        val retryable: Boolean = false,
        val cancelled: Boolean = false,
        val retriesUsed: Int = 0,
        val exhaustedRetries: Boolean = false,
        val errorCode: String? = null,
        val reason: String = "",
        val account: String? = null,
    )

    /**
     * 单条请求内捕获并去重后的一条真实错误尝试记录（`classify.rs::ErrorAttemptEntry`）。
     *
     * 属性名即上游 serde camelCase 序列化名：attempt, ts, lastTs, occurrences, category, reason,
     * provider, account, url, requestHeaders, requestBody, status, responseHeaders, responseBody,
     * dedupKey（上游 `#[serde(skip)]`，不落库字段，仅用于请求内去重）。
     */
    data class ErrorAttemptEntry(
        /** 首次命中时的尝试序号（从 1 起）。 */
        val attempt: Int,
        /** 首次命中时间戳（毫秒）。 */
        val ts: Long,
        /** 最近一次命中时间戳（毫秒）。 */
        val lastTs: Long,
        /** 同一请求内同类错误去重后的累计出现次数。 */
        val occurrences: Int,
        /** 错误分类标识（`ErrorCaptureCategory.asStr()`）。 */
        val category: String,
        /** 错误摘要原因。 */
        val reason: String,
        val provider: String = "",
        val account: String = "",
        val url: String = "",
        val requestHeaders: JsonElement = JsonNull,
        val requestBody: JsonElement = JsonNull,
        val status: Int? = null,
        val responseHeaders: JsonElement? = null,
        val responseBody: String? = null,
        /** 请求内去重键；上游为 `#[serde(skip)]`，此处保留为普通属性。 */
        val dedupKey: String = "",
    )

    /** `inspect_2xx_response_error` 的返回值（Rust 的 `(ErrorCaptureCategory, String)` 元组）。 */
    data class Inspect2xxError(val category: ErrorCaptureCategory, val reason: String)

    /** `merge_error_attempt_into` 的结果。 */
    enum class MergeOutcome {
        /** 命中同一 dedupKey：occurrences 累加、lastTs 取较大值，其余字段保持首次命中值。 */
        UPDATED,

        /** 新键且列表未满：追加。 */
        APPENDED,

        /** 新键但列表已达 [MAX_ERROR_ATTEMPTS_PER_REQUEST]：丢弃。 */
        DROPPED,
    }

    // ------------------------------------------------------------------ 错误排除判定

    /**
     * 判断文本/错误码是否属于「499 / 用户主动取消」（`is_cancel_error`）。
     */
    fun isCancelError(
        responseStatus: Int?,
        gatewayStatus: Int?,
        reason: String,
        errorCode: String?,
    ): Boolean {
        if (responseStatus == 499 || gatewayStatus == 499) return true
        if (errorCode != null) {
            val code = asciiLowercase(rustTrim(errorCode))
            if (code == "cancelled" || code == "canceled" || code == "manual_terminated" ||
                code == "client_closed" || code == "request_cancelled"
            ) {
                return true
            }
        }
        val trimmed = rustTrim(reason)
        return trimmed == MANUAL_TERMINATED ||
            trimmed.contains("手动终止") ||
            trimmed.contains("用户取消") ||
            trimmed.contains("客户端断开") ||
            asciiLowercase(trimmed).contains("client closed")
    }

    /**
     * 判断文本/错误码是否属于「408 / 超时 / 连接重置 / 网络断开」（`is_timeout_or_network_error`）。
     */
    fun isTimeoutOrNetworkError(
        responseStatus: Int?,
        gatewayStatus: Int?,
        reason: String,
        errorCode: String?,
    ): Boolean {
        if (responseStatus == 408 || gatewayStatus == 408) return true
        val trimmed = rustTrim(reason)
        if (trimmed.startsWith(IDLE_TIMEOUT_PREFIX)) return true
        if (errorCode != null) {
            val code = asciiLowercase(rustTrim(errorCode))
            if (code == "timeout" || code == "upstream_timeout" || code == "stream_idle_timeout" ||
                code == "connect_timeout" || code == "network_error"
            ) {
                return true
            }
        }
        val lower = asciiLowercase(trimmed)
        // 明确属于解析/协议/超长行错误时，不当成网络断开排除。
        if (trimmed == LINE_TOO_LONG_MESSAGE ||
            lower.contains("parse") ||
            trimmed.contains("解析") ||
            trimmed.contains("单行超过")
        ) {
            return false
        }
        return lower.contains("timeout") ||
            lower.contains("timed out") ||
            trimmed.contains("超时") ||
            lower.contains("connection reset") ||
            trimmed.contains("连接重置") ||
            lower.contains("broken pipe") ||
            lower.contains("connection refused") ||
            trimmed.contains("连接被拒绝") ||
            lower.contains("connection aborted") ||
            lower.contains("connection closed") ||
            lower.contains("unexpected eof") ||
            lower.contains("dns error") ||
            lower.contains("failed to lookup address") ||
            lower.contains("error sending request") ||
            lower.contains("proxy connect") ||
            trimmed.contains("网络断开") ||
            trimmed.contains("连接断开") ||
            trimmed.contains("连接中断") ||
            trimmed.contains("上游流式传输中断")
    }

    // ------------------------------------------------------------------ 失败尝试分类

    /**
     * 判断一次失败尝试是否属于应记录的「真实错误」，并返回对应分类
     * （`classify_attempt_error`，去除 429 / 超时 / 499 / 临时 5xx 噪声）。
     */
    fun classifyAttemptError(
        responseStatus: Int?,
        responseHeaders: JsonElement?,
        responseBody: String?,
        input: AttemptErrorInput,
    ): ErrorCaptureCategory? {
        if (input.cancelled ||
            isCancelError(responseStatus, input.gatewayStatus, input.reason, input.errorCode)
        ) {
            return null
        }
        if (responseStatus == 429 ||
            input.errorKind == ErrorKind.RATE_LIMIT ||
            (input.gatewayStatus == 429 && (responseStatus == null || responseStatus == 429))
        ) {
            return null
        }
        if (isTimeoutOrNetworkError(responseStatus, input.gatewayStatus, input.reason, input.errorCode)) {
            return null
        }

        // 无 HTTP 响应状态码且无响应体：传输层连接/网络失败，不记录。
        if (responseStatus == null && (responseBody == null || rustTrim(responseBody).isEmpty())) {
            return null
        }

        // HTTP 2xx 却以错误结束：流内错误帧 / 空流 / SSE 解析失败 / 业务错误。
        if (responseStatus != null && responseStatus in 200..299) {
            val inspected = inspect2xxResponseError(
                responseStatus, responseHeaders, responseBody, input.reason,
            )
            if (inspected != null) return inspected.category
            return classify2xxReason(input.reason)
        }

        // 4xx（已排除 408 / 429 / 499）：参数、协议、schema、模型与业务类错误。
        if (responseStatus != null && responseStatus in 400..499) {
            if (responseStatus == 400 || responseStatus == 404 || responseStatus == 405 ||
                responseStatus == 406 || responseStatus == 413 || responseStatus == 414 ||
                responseStatus == 415 || responseStatus == 422 ||
                input.errorKind == ErrorKind.BAD_REQUEST || input.errorKind == ErrorKind.UNSUPPORTED
            ) {
                return ErrorCaptureCategory.UPSTREAM_4XX
            }
            if (input.errorKind == ErrorKind.CONTENT || input.errorKind == ErrorKind.AUTH ||
                input.errorKind == ErrorKind.BALANCE || input.errorKind == ErrorKind.QUOTA
            ) {
                return ErrorCaptureCategory.BUSINESS_ERROR
            }
            return if (input.retryable) {
                ErrorCaptureCategory.BUSINESS_ERROR
            } else {
                ErrorCaptureCategory.NON_RETRYABLE_ERROR
            }
        }

        // 5xx：排除可重试临时抖动；保留明确业务/非重试错误及多次重试后仍无法归类的错误。
        if (responseStatus != null && responseStatus in 500..599) {
            if (input.errorKind == ErrorKind.TRANSIENT) return null
            if (input.errorKind == ErrorKind.BAD_REQUEST || input.errorKind == ErrorKind.CONTENT ||
                input.errorKind == ErrorKind.UNSUPPORTED || input.errorKind == ErrorKind.AUTH ||
                input.errorKind == ErrorKind.BALANCE || input.errorKind == ErrorKind.QUOTA
            ) {
                return ErrorCaptureCategory.BUSINESS_ERROR
            }
            if (input.retryable && !input.exhaustedRetries) return null
            if (input.errorKind == null || input.errorKind == ErrorKind.UNKNOWN) {
                if (input.exhaustedRetries && input.retriesUsed > 0) {
                    return ErrorCaptureCategory.UNCLASSIFIED_AFTER_RETRIES
                }
                if (!input.retryable && hasStructuredBusinessError(responseBody)) {
                    return ErrorCaptureCategory.BUSINESS_ERROR
                }
                return null
            }
            // 上游 `classify.rs:270` 在此处 `(!retryable).then_some(NonRetryableError)`；
            // RATE_LIMIT 已被前面的 429 分支排除，ErrorKind 其余取值全部落入上面的
            // Transient / 六类业务 / None|Unknown 分支，故该行实际不可达，这里不保留死代码。
            return null
        }

        // 其余已带响应体但缺少状态码的情况（如 ACP/流式协议错误）。
        if (input.exhaustedRetries && input.retriesUsed > 0 &&
            (input.errorKind == null || input.errorKind == ErrorKind.UNKNOWN)
        ) {
            return ErrorCaptureCategory.UNCLASSIFIED_AFTER_RETRIES
        }
        if (!input.retryable &&
            (input.errorKind == ErrorKind.BAD_REQUEST || input.errorKind == ErrorKind.CONTENT ||
                input.errorKind == ErrorKind.UNSUPPORTED || input.errorKind == ErrorKind.AUTH ||
                input.errorKind == ErrorKind.BALANCE || input.errorKind == ErrorKind.QUOTA)
        ) {
            return ErrorCaptureCategory.NON_RETRYABLE_ERROR
        }
        return null
    }

    /**
     * 按 2xx 结束原因归类（`classify_2xx_reason`；上游为私有函数，此处公开以便测试与 wiring 复用）。
     * 注意：与上游一致，本函数不对 `reason` 做 trim。
     */
    fun classify2xxReason(reason: String): ErrorCaptureCategory {
        val lower = asciiLowercase(reason)
        if (reason == LINE_TOO_LONG_MESSAGE ||
            lower.contains("parse") ||
            lower.contains("invalid json") ||
            lower.contains("malformed") ||
            reason.contains("解析") ||
            reason.contains("格式") ||
            reason.contains("非 SSE") ||
            reason.contains("html")
        ) {
            return ErrorCaptureCategory.SSE_PARSE_ERROR
        }
        if (lower.contains("empty") ||
            reason.contains("空流") ||
            reason.contains("空响应") ||
            reason.contains("无有效输出") ||
            reason.contains("没有返回")
        ) {
            return ErrorCaptureCategory.EMPTY_STREAM
        }
        if (lower.contains("stream") ||
            lower.contains("event") ||
            reason.contains("流内") ||
            reason.contains("流式") ||
            reason.contains("拒答")
        ) {
            return ErrorCaptureCategory.STREAM_ERROR
        }
        return ErrorCaptureCategory.BUSINESS_ERROR
    }

    // ------------------------------------------------------------------ 2xx 响应巡检

    /**
     * 巡检 HTTP 2xx 响应体与流错误信息（`inspect_2xx_response_error`），识别：
     * - HTTP 200 流内 error 帧
     * - 空流 / 无有效输出
     * - SSE / JSON 解析失败
     * - HTTP 200 JSON 业务错误
     *
     * 正常完成的 2xx 响应返回 null；204 一律返回 null。
     *
     * @param responseHeaders JSON 对象（如 `{"content-type":"text/event-stream"}`），可为 null。
     * @param responseBody 原始响应体文本，可为 null。
     * @param streamError 捕获到的流错误信息（`current_stream_error`），可为 null。
     */
    fun inspect2xxResponseError(
        responseStatus: Int?,
        responseHeaders: JsonElement?,
        responseBody: String?,
        streamError: String?,
    ): Inspect2xxError? {
        val status = responseStatus ?: return null
        if (status !in 200..299 || status == 204) return null
        if (streamError != null) {
            if (isCancelError(status, null, streamError, null) ||
                isTimeoutOrNetworkError(status, null, streamError, null)
            ) {
                return null
            }
        }
        val ct = headerContentType(responseHeaders)
        if (isBinaryContentType(ct)) {
            return streamError?.let { Inspect2xxError(classify2xxReason(it), it) }
        }

        val raw = responseBody ?: ""
        val trimmed = rustTrim(raw)
        if (trimmed.isEmpty()) {
            return Inspect2xxError(
                ErrorCaptureCategory.EMPTY_STREAM,
                streamErrorOr(streamError, "HTTP 200 返回空流或无有效输出"),
            )
        }

        val looksSse = (ct != null && ct.contains("text/event-stream")) ||
            rustLines(trimmed).take(12).any { line ->
                val l = rustTrimStart(line)
                l.startsWith("data:") || l.startsWith("event:")
            }

        if (looksSse) {
            var sawValidOutput = false
            var sawErrorEvent = false
            var parseFailures = 0
            var sawDataPayload = false

            for (rawLine in rustLines(raw)) {
                val line = rustTrim(rawLine)
                if (line.isEmpty() || line.startsWith(":")) continue
                if (line.startsWith("event:")) {
                    val evName = asciiLowercase(rustTrim(line.removePrefix("event:")))
                    if (evName == "error" || evName == "response.failed" || evName == "failed") {
                        sawErrorEvent = true
                    }
                    continue
                }
                if (!line.startsWith("data:")) continue
                val payload = rustTrim(line.removePrefix("data:"))
                if (payload.isEmpty() || payload == "[DONE]") continue
                sawDataPayload = true
                val parsed = parseJson(payload)
                if (parsed != null) {
                    val msg = extractJsonErrorMessage(parsed)
                    if (msg != null) {
                        return Inspect2xxError(ErrorCaptureCategory.STREAM_ERROR, msg)
                    }
                    if (sseEventHasValidOutput(parsed)) sawValidOutput = true
                } else {
                    parseFailures++
                }
            }
            if (sawErrorEvent) {
                return Inspect2xxError(
                    ErrorCaptureCategory.STREAM_ERROR,
                    streamErrorOr(streamError, "HTTP 200 流内返回 error 事件"),
                )
            }
            if (parseFailures > 0 && !sawValidOutput) {
                return Inspect2xxError(
                    ErrorCaptureCategory.SSE_PARSE_ERROR,
                    streamErrorOr(streamError, "SSE 响应帧 JSON 解析失败"),
                )
            }
            if (!sawValidOutput) {
                val reason = if (!sawDataPayload) {
                    "HTTP 200 SSE 空流（无有效数据帧）"
                } else {
                    "HTTP 200 SSE 流无有效输出"
                }
                return Inspect2xxError(
                    ErrorCaptureCategory.EMPTY_STREAM,
                    streamErrorOr(streamError, reason),
                )
            }
            streamError?.let {
                if (rustTrim(it).isNotEmpty()) {
                    return Inspect2xxError(classify2xxReason(it), it)
                }
            }
            return null
        }

        // NDJSON 流（如 Command Code / ACP 调试记录）
        val looksNdjson = (ct != null && ct.contains("ndjson")) ||
            (trimmed.contains('\n') && trimmed.startsWith("{") && parseJson(trimmed) == null)
        if (looksNdjson) {
            var sawValid = false
            var parseFailures = 0
            for (rawLine in rustLines(raw)) {
                val line = rustTrim(rawLine)
                if (line.isEmpty()) continue
                val parsed = parseJson(line)
                if (parsed != null) {
                    val msg = extractJsonErrorMessage(parsed)
                    if (msg != null) {
                        return Inspect2xxError(ErrorCaptureCategory.STREAM_ERROR, msg)
                    }
                    if (sseEventHasValidOutput(parsed) || parsed is JsonObject) sawValid = true
                } else {
                    parseFailures++
                }
            }
            if (parseFailures > 0 && !sawValid) {
                return Inspect2xxError(
                    ErrorCaptureCategory.SSE_PARSE_ERROR,
                    streamErrorOr(streamError, "流式响应解析失败"),
                )
            }
            if (!sawValid) {
                return Inspect2xxError(
                    ErrorCaptureCategory.EMPTY_STREAM,
                    streamErrorOr(streamError, "HTTP 200 返回空流"),
                )
            }
            streamError?.let {
                if (rustTrim(it).isNotEmpty()) {
                    return Inspect2xxError(classify2xxReason(it), it)
                }
            }
            return null
        }

        // HTML / 标记页冒充 200 响应
        if (trimmed.startsWith("<") ||
            (ct != null && (ct.contains("text/html") || ct.contains("javascript")))
        ) {
            return Inspect2xxError(
                ErrorCaptureCategory.SSE_PARSE_ERROR,
                streamErrorOr(streamError, "HTTP 200 返回非预期 HTML/脚本响应"),
            )
        }

        // 非流式 JSON 响应
        val parsed = parseJson(trimmed)
        if (parsed != null) {
            val msg = extractJsonErrorMessage(parsed)
            if (msg != null) {
                return Inspect2xxError(ErrorCaptureCategory.BUSINESS_ERROR, msg)
            }
            streamError?.let {
                if (rustTrim(it).isNotEmpty()) {
                    return Inspect2xxError(classify2xxReason(it), it)
                }
            }
            return null
        }
        if ((ct != null && ct.contains("json")) || streamError != null) {
            return Inspect2xxError(
                ErrorCaptureCategory.SSE_PARSE_ERROR,
                streamErrorOr(streamError, "HTTP 200 JSON 响应解析失败"),
            )
        }
        return null
    }

    /**
     * 生成同一请求内的错误去重键（`dedup_key`）：相同 `(分类, 提供商, 状态码, 归一化错误摘要)`
     * 归并计数。原因按空白折叠为单空格并截断到 180 个 Unicode 字符（码点）。
     */
    fun dedupKey(
        category: ErrorCaptureCategory,
        provider: String,
        status: Int?,
        reason: String,
    ): String {
        val normReason = takeCodePoints(splitWhitespace(reason).joinToString(" "), 180)
        return "${category.wireValue}|${asciiLowercase(rustTrim(provider))}|${status?.toString() ?: ""}|$normReason"
    }

    // ------------------------------------------------------------------ JSON 错误结构判定

    /**
     * 从已解析 JSON 中提取「结构化业务错误」消息（`extract_json_error_message`）。
     * 无错误结构返回 null；有错误结构但消息为空时返回上游固定兜底文案。
     */
    fun extractJsonErrorMessage(value: JsonElement): String? {
        val error = field(value, "error")
        if (error != null && error !is JsonNull) {
            val msg = firstString(
                asStr(error),
                asStr(field(error, "message")),
                asStr(field(error, "msg")),
                asStr(field(error, "detail")),
                asStr(field(error, "type")),
            )
            if (msg != null) {
                val trimmed = rustTrim(msg)
                if (trimmed.isNotEmpty()) return trimmed
            }
            return "上游返回错误对象"
        }
        val kind = asStr(field(value, "type"))
        if (kind == "error" || kind == "response.failed" || kind == "failed") {
            val chosen = jsonPointer(value, "/response/error/message")
                ?: jsonPointer(value, "/error/message")
                ?: field(value, "message")
            val msg = asStr(chosen)?.let { rustTrim(it) }?.takeIf { it.isNotEmpty() }
                ?: "上游流内返回错误事件"
            return msg
        }
        val responseError = jsonPointer(value, "/response/error")
        if (responseError != null && responseError !is JsonNull) {
            val msg = firstString(asStr(field(responseError, "message")), asStr(responseError))
                ?.let { rustTrim(it) }?.takeIf { it.isNotEmpty() }
                ?: "上游响应包内返回错误"
            return msg
        }
        return null
    }

    /**
     * 响应体是否为结构化业务错误（`has_structured_business_error`）：
     * JSON 解析失败或空白返回 false；有错误结构返回 true；否则要求
     * `code` 存在且不为成功值（数字 0 / "" / "0" / "ok" / "OK"），且 `message`（优先）或 `msg`
     * 为非空字符串。
     */
    fun hasStructuredBusinessError(body: String?): Boolean {
        val trimmed = body?.let { rustTrim(it) } ?: return false
        if (trimmed.isEmpty()) return false
        val parsed = parseJson(trimmed) ?: return false
        if (extractJsonErrorMessage(parsed) != null) return true
        val code = field(parsed, "code") ?: return false
        val codeOk = asI64(code) != 0L && asStr(code) !in setOf("", "0", "ok", "OK")
        if (!codeOk) return false
        val messageEl = field(parsed, "message") ?: field(parsed, "msg")
        val msg = asStr(messageEl) ?: return false
        return rustTrim(msg).isNotEmpty()
    }

    /**
     * 单个 SSE/JSON 事件是否携带有效输出（`sse_event_has_valid_output`）。
     * 只认 JSON 对象；识别 OpenAI choices/delta、Responses/Gemini/Claude/ACP 风格字段与
     * 常见事件 `type`。
     */
    fun sseEventHasValidOutput(value: JsonElement): Boolean {
        val obj = value as? JsonObject ?: return false
        val choices = obj["choices"] as? JsonArray
        if (choices != null) {
            for (choice in choices) {
                val delta = field(choice, "delta")
                if (delta != null) {
                    val hasText = nonEmptyStr(field(delta, "content")) ||
                        nonEmptyStr(field(delta, "reasoning_content")) ||
                        nonEmptyStr(field(delta, "reasoning"))
                    val hasTool = ((field(delta, "tool_calls") as? JsonArray)?.isNotEmpty() == true) ||
                        field(delta, "function_call")?.let { fc ->
                            nonEmptyStr(field(fc, "name")) || nonEmptyStr(field(fc, "arguments"))
                        } == true
                    if (hasText || hasTool) return true
                }
                if (hasField(choice, "message")) return true
                if (nonEmptyStr(field(choice, "finish_reason"))) return true
            }
        }
        if ((obj["candidates"] as? JsonArray)?.isNotEmpty() == true) return true
        if ((field(obj["response"], "candidates") as? JsonArray)?.isNotEmpty() == true) return true
        if ((obj["output"] as? JsonArray)?.isNotEmpty() == true) return true
        if (obj["delta"].let { it != null && it !is JsonNull }) return true
        if (obj["content"].let { it != null && it !is JsonNull }) return true
        if (obj["content_block"].let { it != null && it !is JsonNull }) return true
        if (nonEmptyStr(obj["text"])) return true
        if (nonEmptyStr(obj["thought"])) return true
        if (obj.containsKey("toolCall")) return true
        if ((obj["tool_calls"] as? JsonArray)?.isNotEmpty() == true) return true
        val kind = asStr(obj["type"])
        if (kind != null) {
            when (kind) {
                "response.completed", "response.output_text.delta", "response.output_item.added",
                "response.output_item.done", "response.reasoning_summary_text.delta",
                "content_block_delta", "content_block_start", "message_stop",
                "text", "thought", "tool_call", "done" -> return true
            }
        }
        return false
    }

    /**
     * 读取响应头 JSON 对象里的 `content-type`（ASCII 大小写不敏感），返回 ASCII 小写值。
     * 首个匹配键的值不是字符串时继续查找后续键（对齐 Rust `find_map` + flatten 行为）。
     */
    fun headerContentType(headers: JsonElement?): String? {
        val obj = headers as? JsonObject ?: return null
        for ((name, value) in obj) {
            if (asciiEqualsIgnoreCase(name, "content-type")) {
                val s = asStr(value) ?: continue
                return asciiLowercase(s)
            }
        }
        return null
    }

    /** `is_binary_content_type`：audio/、image/、video/、application/octet-stream 视为二进制。 */
    fun isBinaryContentType(ct: String?): Boolean {
        if (ct == null) return false
        val mime = rustTrim(ct.substringBefore(';'))
        return mime.startsWith("audio/") ||
            mime.startsWith("image/") ||
            mime.startsWith("video/") ||
            mime == "application/octet-stream"
    }

    // ------------------------------------------------------------------ 条目构造 / 去重 / 上限

    /**
     * 由一次已分类的真实错误构造条目（`debug_traffic.rs:553-583` 的纯数据部分）。
     *
     * 不含 `TrafficCapture` 的捕获状态门控（sent / currentAttemptRecorded / cancelled / 父分支转发），
     * 这些由 wiring 层负责。规则：
     * - account：`inputAccount` 非空白时取 trim 后值，否则取当前账号；
     * - reason：`inputReason` trim 后为空则回退 `"HTTP ${status ?: 0}"`；
     * - attempt：`max(attemptSeq, 1)`；occurrences 初始 1；ts/lastTs 均取 `nowMs`。
     */
    fun buildAttemptEntry(
        category: ErrorCaptureCategory,
        status: Int?,
        provider: String,
        currentAccount: String,
        url: String,
        requestHeaders: JsonElement,
        requestBody: JsonElement,
        responseHeaders: JsonElement?,
        responseBody: String?,
        inputReason: String,
        inputAccount: String?,
        attemptSeq: Int,
        nowMs: Long,
    ): ErrorAttemptEntry {
        val account = inputAccount
            ?.let { rustTrim(it) }
            ?.takeIf { it.isNotEmpty() }
            ?: currentAccount
        val trimmedReason = rustTrim(inputReason)
        val reason = if (trimmedReason.isEmpty()) "HTTP ${status ?: 0}" else trimmedReason
        val dedup = dedupKey(category, provider, status, reason)
        return ErrorAttemptEntry(
            attempt = maxOf(attemptSeq, 1),
            ts = nowMs,
            lastTs = nowMs,
            occurrences = 1,
            category = category.asStr(),
            reason = reason,
            provider = provider,
            account = account,
            url = url,
            requestHeaders = requestHeaders,
            requestBody = requestBody,
            status = status,
            responseHeaders = responseHeaders,
            responseBody = responseBody,
            dedupKey = dedup,
        )
    }

    /**
     * 合并一条错误尝试到请求内列表（`merge_error_attempt_into`）：
     * 同 dedupKey 命中则 `occurrences` 饱和累加 `max(item.occurrences, 1)`、`lastTs` 取较大值，
     * 其余字段保留首次命中值；新键仅在列表长度 < [MAX_ERROR_ATTEMPTS_PER_REQUEST] 时追加。
     */
    fun mergeErrorAttemptInto(
        list: MutableList<ErrorAttemptEntry>,
        item: ErrorAttemptEntry,
    ): MergeOutcome {
        val existing = list.firstOrNull { it.dedupKey == item.dedupKey }
        if (existing != null) {
            val add = maxOf(item.occurrences, 1)
            val merged = if (existing.occurrences > Int.MAX_VALUE - add) Int.MAX_VALUE else existing.occurrences + add
            val idx = list.indexOfFirst { it.dedupKey == item.dedupKey }
            list[idx] = existing.copy(
                occurrences = merged,
                lastTs = maxOf(existing.lastTs, item.lastTs),
            )
            return MergeOutcome.UPDATED
        }
        if (list.size < MAX_ERROR_ATTEMPTS_PER_REQUEST) {
            list.add(item)
            return MergeOutcome.APPENDED
        }
        return MergeOutcome.DROPPED
    }

    /**
     * 单请求错误尝试收集器：`merge_error_attempt_into(&mut guard.error_attempts, item)` 的可变封装。
     * 只做纯内存去重与上限控制，不涉及锁、脏标记或落库。
     */
    class ErrorAttemptCollector {
        private val items = mutableListOf<ErrorAttemptEntry>()

        val entries: List<ErrorAttemptEntry> get() = items

        val size: Int get() = items.size

        val last: ErrorAttemptEntry? get() = items.lastOrNull()

        fun merge(item: ErrorAttemptEntry): MergeOutcome = mergeErrorAttemptInto(items, item)

        fun mergeAll(others: Iterable<ErrorAttemptEntry>) {
            for (item in others) merge(item)
        }

        fun clear() {
            items.clear()
        }
    }

    // ------------------------------------------------------------------ 内部工具

    private val STRICT_JSON: Json = Json

    private fun parseJson(raw: String): JsonElement? =
        try {
            STRICT_JSON.parseToJsonElement(raw)
        } catch (_: Exception) {
            null
        }

    /** serde `Value::get(key)`：仅对象取键；非对象、缺失均返回 null（值为 JSON null 时返回 JsonNull）。 */
    private fun field(value: JsonElement?, key: String): JsonElement? =
        (value as? JsonObject)?.get(key)

    /** serde `Value::get(key).is_some()`。 */
    private fun hasField(value: JsonElement?, key: String): Boolean =
        (value as? JsonObject)?.containsKey(key) == true

    /** serde `Value::as_str()`：仅 JSON 字符串。 */
    private fun asStr(value: JsonElement?): String? {
        val primitive = value as? JsonPrimitive ?: return null
        return if (primitive.isString) primitive.content else null
    }

    /** serde `Value::as_i64()`：仅整数值 JSON 数字且落在 i64 范围。 */
    private fun asI64(value: JsonElement?): Long? {
        val primitive = value as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        val content = primitive.content
        if (content == "null" || content == "true" || content == "false") return null
        return content.toLongOrNull()
    }

    private fun nonEmptyStr(value: JsonElement?): Boolean {
        val s = asStr(value) ?: return false
        return s.isNotEmpty()
    }

    private fun firstString(vararg candidates: String?): String? =
        candidates.firstOrNull { it != null }

    /** RFC 6901 JSON Pointer（对象键 + 数组下标）；未命中返回 null。 */
    private fun jsonPointer(root: JsonElement?, pointer: String): JsonElement? {
        if (pointer.isEmpty()) return root
        if (!pointer.startsWith("/")) return null
        var current: JsonElement? = root
        for (rawToken in pointer.substring(1).split('/')) {
            val token = rawToken.replace("~1", "/").replace("~0", "~")
            val container = current
            current = when (container) {
                is JsonObject -> container[token]
                is JsonArray -> {
                    if (token.isEmpty() || token == "-" || (token.length > 1 && token.startsWith("0"))) {
                        null
                    } else {
                        token.toIntOrNull()?.let { idx -> if (idx in container.indices) container[idx] else null }
                    }
                }
                else -> null
            }
            if (current == null) return null
        }
        return current
    }

    private fun streamErrorOr(streamError: String?, fallback: String): String =
        streamError?.takeIf { rustTrim(it).isNotEmpty() } ?: fallback

    /** Rust `char::is_whitespace`（Unicode White_Space）：用于 trim / split_whitespace 精确对齐。 */
    private fun isRustWhitespace(c: Char): Boolean = when (c) {
        '\u0009', '\u000A', '\u000B', '\u000C', '\u000D', '\u0020', '\u0085', '\u00A0',
        '\u1680', '\u2028', '\u2029', '\u202F', '\u205F', '\u3000',
        -> true
        in '\u2000'..'\u200A' -> true
        else -> false
    }

    private fun rustTrim(s: String): String = s.trim { isRustWhitespace(it) }

    private fun rustTrimStart(s: String): String = s.trimStart { isRustWhitespace(it) }

    private fun splitWhitespace(s: String): List<String> {
        val out = ArrayList<String>()
        val token = StringBuilder()
        for (c in s) {
            if (isRustWhitespace(c)) {
                if (token.isNotEmpty()) {
                    out.add(token.toString())
                    token.setLength(0)
                }
            } else {
                token.append(c)
            }
        }
        if (token.isNotEmpty()) out.add(token.toString())
        return out
    }

    /** Rust `str::lines()`：仅按 `\n` 分行并剥掉行尾 `\r`；末尾换行不产生额外空行。 */
    private fun rustLines(s: String): List<String> {
        if (s.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        var start = 0
        var i = 0
        while (i < s.length) {
            if (s[i] == '\n') {
                var end = i
                if (end > start && s[end - 1] == '\r') end--
                out.add(s.substring(start, end))
                start = i + 1
            }
            i++
        }
        if (start < s.length) out.add(s.substring(start))
        return out
    }

    /** Rust `str::chars().take(n)`：按 Unicode 标量（码点）截断，不拆代理对。 */
    private fun takeCodePoints(s: String, max: Int): String {
        if (s.length <= max) return s
        val sb = StringBuilder()
        var i = 0
        var count = 0
        while (i < s.length && count < max) {
            val cp = s.codePointAt(i)
            sb.appendCodePoint(cp)
            i += Character.charCount(cp)
            count++
        }
        return sb.toString()
    }

    /** Rust `str::to_ascii_lowercase`：只折叠 ASCII A-Z，不受 Locale 影响。 */
    private fun asciiLowercase(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) {
            sb.append(if (c in 'A'..'Z') (c.code + 32).toChar() else c)
        }
        return sb.toString()
    }

    /** Rust `eq_ignore_ascii_case` 的等价比较。 */
    private fun asciiEqualsIgnoreCase(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        for (i in a.indices) {
            var x = a[i]
            var y = b[i]
            if (x in 'A'..'Z') x = (x.code + 32).toChar()
            if (y in 'A'..'Z') y = (y.code + 32).toChar()
            if (x != y) return false
        }
        return true
    }
}
