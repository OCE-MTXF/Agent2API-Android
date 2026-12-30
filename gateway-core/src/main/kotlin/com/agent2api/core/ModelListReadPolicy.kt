package com.agent2api.core

/**
 * 上游模型清单的**有界读取**纯策略（v3.7.7 #1150 的 Kotlin 化）。
 *
 * 对应上游 `desktop-tauri/src-tauri/server/src/server/core/custom_providers.rs`：
 * - `MAX_MODEL_LIST_RESPONSE_BYTES = 8 * 1024 * 1024`（v3.7.7 :352）：2xx 模型清单读取上限；
 * - `MAX_MODEL_UPSTREAM_RESPONSE_BYTES = 16 * 1024`（:350）：失败诊断读取/预览上限；
 * - `fetch_upstream_models_with_limits`（:1717）按状态码二选一：`is_ok` 用清单上限，否则用诊断上限；
 * - `read_bounded_model_response`（:1901）最多读 `cap + 1` 字节：读到第 `cap + 1` 字节即判超限并回退到
 *   `cap`（`truncated = true`），读到 EOF 正常结束，读取出错则 `complete = false`；
 * - `fetch_upstream_models_with_limits` 的判定顺序（:1790-1852）：**非 2xx → 诊断**；2xx 且
 *   `!complete` → 「读取上游响应中断」；2xx 且 `truncated` → 「上游模型列表响应过大」；否则接受；
 * - `with_model_upstream_response`（:1944）对 API Key / 敏感请求头做脱敏，再把证据正文压到 16 KiB，
 *   附 `[AGENT2API_MODEL_UPSTREAM_RESPONSE_V1]` 标记与 `{status,contentType,body,bodyBytes,truncated,complete}`；
 * - `format_model_list_limit`（:1889）：整 MiB 输出 `"8 MB"`，否则输出 `"24576 字节"`。
 *
 * 本文件只做**纯决策**，不碰 IO：调用方把响应状态、Content-Length、逐块读到的字节数与 EOF/
 * 异常喂给状态机，`decide` 给出接受 / 超限拒绝 / 中断拒绝 / 诊断四类结论。
 * 状态机只累计字节数、不保存正文，`bytesRead` 永远不会超过 cap —— 「绝不读到上限之外」是结构性保证，
 * 不依赖调用方自觉。
 *
 * 与上游的刻意差异（只在接线层可见）：
 * 1. 上游把「请求地址」拼进错误文案；纯策略没有 URL，[MlrpOutcome.RejectTooLarge.message] /
 *    [INCOMPLETE_MESSAGE] 只保留上游文案主体，接线时再拼 `（请求地址：{url}）`。
 * 2. 上游用 hyper 在响应体提前断开时直接报 read error；本状态机在 EOF 时用
 *    Content-Length 做补充判定（`bytesRead < contentLength` 视为中断），两种信号都能落到
 *    `complete = false`。
 * 3. `Content-Length` 只是辅助信号（`exceededDeclaredLength` 前瞻标记 + EOF 完整性判定），
 *    是否超限仍以实际读到的字节数为准，与上游一致。
 */
object ModelListReadPolicy {

    /** 2xx 模型清单读取上限（上游 `MAX_MODEL_LIST_RESPONSE_BYTES`）。 */
    const val MAX_MODEL_LIST_RESPONSE_BYTES: Long = 8L * 1024L * 1024L

    /** 失败诊断读取/证据正文上限（上游 `MAX_MODEL_UPSTREAM_RESPONSE_BYTES`）。 */
    const val MAX_MODEL_UPSTREAM_RESPONSE_BYTES: Long = 16L * 1024L

    /** 脱敏替换文本（与上游 `[已脱敏]` 一致）。 */
    const val REDACTION_MARK: String = "[已脱敏]"

    /** 诊断证据在人类可读消息之后的标记（与上游 `MODEL_UPSTREAM_RESPONSE_MARKER` 一致）。 */
    const val DIAGNOSTIC_MARKER: String = "\n\n[AGENT2API_MODEL_UPSTREAM_RESPONSE_V1]:"

    /** 2xx 读到一半断流时的固定文案（上游 `读取上游响应中断`）。 */
    const val INCOMPLETE_MESSAGE: String = "读取上游响应中断"

    /**
     * HTTP 状态分类。上游只区分「2xx 与否」（`response_ok`），这里显式化以便调用方记录与断言；
     * 决策仍严格按 [MlrpStatusClass.SUCCESS] 二分。
     */
    enum class MlrpStatusClass {
        INFORMATIONAL,
        SUCCESS,
        REDIRECT,
        CLIENT_ERROR,
        SERVER_ERROR,
        INVALID,
    }

    /** 读状态：只记计数与标志，不持有正文。 */
    data class MlrpReadState(
        val status: Int,
        val statusClass: MlrpStatusClass,
        val contentType: String,
        /** 响应头里的 Content-Length；缺失或非法（负数）时为 null。 */
        val contentLength: Long?,
        /** 本次读取生效的上限（2xx = 清单上限，非 2xx = 诊断上限）。 */
        val capBytes: Long,
        /** 状态机的硬读上限 = `capBytes + 1`（读到这一字节即可判定超限）。 */
        val readLimitBytes: Long,
        val bytesRead: Long = 0L,
        val stopped: Boolean = false,
        /** 因读到第 `cap + 1` 字节而停止（上游 `body_truncated` 的产生条件）。 */
        val capped: Boolean = false,
        /** 正文按 cap 截断（与 [capped] 同一次事件；证据层另有 16 KiB 诊断截断）。 */
        val truncated: Boolean = false,
        /** Content-Length 声明就超过 cap（前瞻标记，不改变读取按字节判定的口径）。 */
        val exceededDeclaredLength: Boolean = false,
        /** 读取是否完整结束（IO 异常或 EOF 时 Content-Length 未读满 → false）。 */
        val complete: Boolean = true,
        val reachedEof: Boolean = false,
        /** 最近一次喂入的原始块长度（在 cap 边界上实际采纳的字节数可能更少）。 */
        val lastChunkBytes: Int = 0,
        /** 中断原因（上游 `complete = false` 的补充信息，可为 null）。 */
        val error: String? = null,
    )

    /** 读取结论（与上游判定顺序一一对应）。 */
    sealed interface MlrpOutcome {
        /** 2xx 且完整、未超限：正文可以交给 JSON 解析。 */
        data class AcceptCatalog(val bytesRead: Long, val reachedEof: Boolean) : MlrpOutcome

        /** 2xx 超过清单上限：上游文案「上游模型列表响应过大（超过 {limit} 上限）」。 */
        data class RejectTooLarge(val capBytes: Long, val bytesRead: Long, val message: String) : MlrpOutcome

        /** 2xx 读取中断（IO 异常或未读满 Content-Length）：文案「读取上游响应中断」。 */
        data class RejectIncomplete(val bytesRead: Long, val detail: String) : MlrpOutcome

        /** 非 2xx：按诊断处理（正文按 16 KiB 截断 + 脱敏，见 [evidence]）。 */
        data class Diagnostic(
            val status: Int,
            val statusClass: MlrpStatusClass,
            val bytesRead: Long,
            val capped: Boolean,
            val complete: Boolean,
        ) : MlrpOutcome
    }

    /** 诊断证据：对应上游 `with_model_upstream_response` 里的 evidence JSON。 */
    data class MlrpDiagnosticEvidence(
        val status: Int,
        val contentType: String,
        val body: String,
        val bodyBytes: Long,
        val truncated: Boolean,
        val complete: Boolean,
    )

    /** 状态分类（100..599 之外一律 [MlrpStatusClass.INVALID]）。 */
    fun classifyStatus(status: Int): MlrpStatusClass = when (status) {
        in 100..199 -> MlrpStatusClass.INFORMATIONAL
        in 200..299 -> MlrpStatusClass.SUCCESS
        in 300..399 -> MlrpStatusClass.REDIRECT
        in 400..499 -> MlrpStatusClass.CLIENT_ERROR
        in 500..599 -> MlrpStatusClass.SERVER_ERROR
        else -> MlrpStatusClass.INVALID
    }

    /** 上游 `response_ok`：2xx 即成功（个别网关会回 200 以外的成功码）。 */
    fun isSuccess(status: Int): Boolean = classifyStatus(status) == MlrpStatusClass.SUCCESS

    /**
     * 开一次读取。
     *
     * @param status 响应状态码。
     * @param contentLength 响应头 Content-Length；缺失传 null。
     * @param contentType 响应头 Content-Type（只进诊断证据，不参与决策）。
     * @param listCapBytes 2xx 清单上限；默认 8 MiB（上游测试用 24 KiB 注入更小的上限）。
     */
    fun begin(
        status: Int,
        contentLength: Long? = null,
        contentType: String = "",
        listCapBytes: Long = MAX_MODEL_LIST_RESPONSE_BYTES,
    ): MlrpReadState {
        require(listCapBytes > 0L) { "listCapBytes 必须为正数：$listCapBytes" }
        val statusClass = classifyStatus(status)
        val cap = if (statusClass == MlrpStatusClass.SUCCESS) listCapBytes else MAX_MODEL_UPSTREAM_RESPONSE_BYTES
        val declared = contentLength?.takeIf { it >= 0L }
        return MlrpReadState(
            status = status,
            statusClass = statusClass,
            contentType = contentType,
            contentLength = declared,
            capBytes = cap,
            readLimitBytes = cap + 1L,
            exceededDeclaredLength = declared != null && declared > cap,
        )
    }

    /**
     * 喂一个已读到的块（字节数）。
     *
     * 与上游 `read_bounded_model_response` 的循环等价：只采纳 `readLimit - bytesRead` 字节；
     * 一旦越过 cap 就回退到 cap 并置 [MlrpReadState.capped]/[MlrpReadState.truncated]，
     * 之后所有块都被忽略（[MlrpReadState.stopped]）。
     */
    fun onChunk(state: MlrpReadState, chunkLength: Int): MlrpReadState {
        require(chunkLength >= 0) { "chunkLength 不能为负数：$chunkLength" }
        if (state.stopped || chunkLength == 0) return state
        val remaining = state.readLimitBytes - state.bytesRead
        if (remaining <= 0L) {
            return state.copy(bytesRead = state.capBytes, stopped = true, capped = true, truncated = true)
        }
        val take = minOf(chunkLength.toLong(), remaining)
        val next = state.bytesRead + take
        if (next > state.capBytes) {
            return state.copy(
                bytesRead = state.capBytes,
                stopped = true,
                capped = true,
                truncated = true,
                lastChunkBytes = chunkLength,
            )
        }
        return state.copy(bytesRead = next, lastChunkBytes = chunkLength)
    }

    /**
     * 读流正常结束（上游 `response.chunk()` 返回 `Ok(None)`）。
     *
     * 若声明了 Content-Length 且实际字节数更少，判为中断（上游在 hyper 层已经报错，
     * 这里补上等价的纯判定）。已经因超限停止的读取保持 `complete = true` —— 上游截断后
     * `complete` 不变，仍是 true。
     */
    fun onEof(state: MlrpReadState): MlrpReadState {
        if (state.reachedEof) return state
        // 已经停止的读取（cap 截断或已读异常）不再改变完整性与文案：
        // 上游在 truncated break 之后不会再读 EOF，`complete` 保持 true。
        if (state.stopped) return state.copy(reachedEof = true)
        val short = state.contentLength != null && state.bytesRead < state.contentLength
        return state.copy(
            stopped = true,
            reachedEof = true,
            complete = state.complete && !short,
            error = if (short) state.error ?: INCOMPLETE_MESSAGE else state.error,
        )
    }

    /** 读流异常结束（上游 `Err(_)` 分支：`complete = false` 后跳出）。 */
    fun onError(state: MlrpReadState, detail: String? = null): MlrpReadState {
        val reason = detail?.trim()?.takeIf { it.isNotEmpty() } ?: INCOMPLETE_MESSAGE
        return state.copy(stopped = true, complete = false, error = reason)
    }

    /**
     * 结论。判定顺序严格对齐上游：非 2xx 先走诊断，然后才是 2xx 的中断 / 超限 / 接受。
     * 注意：超限（`truncated`）不是中断，上游截断后 `complete` 仍为 true。
     */
    fun decide(state: MlrpReadState): MlrpOutcome {
        if (state.statusClass != MlrpStatusClass.SUCCESS) {
            return MlrpOutcome.Diagnostic(
                status = state.status,
                statusClass = state.statusClass,
                bytesRead = state.bytesRead,
                capped = state.capped,
                complete = state.complete,
            )
        }
        if (!state.complete) {
            return MlrpOutcome.RejectIncomplete(state.bytesRead, state.error ?: INCOMPLETE_MESSAGE)
        }
        if (state.capped || state.truncated) {
            return MlrpOutcome.RejectTooLarge(state.capBytes, state.bytesRead, tooLargeMessage(state.capBytes))
        }
        return MlrpOutcome.AcceptCatalog(state.bytesRead, state.reachedEof)
    }

    /** 上游「上游模型列表响应过大（超过 {limit} 上限）」，不含「请求地址」。 */
    fun tooLargeMessage(maxBytes: Long): String =
        "上游模型列表响应过大（超过 ${formatModelListLimit(maxBytes)} 上限）"

    /** 上游 `format_model_list_limit`：整 MiB → `"8 MB"`，否则 `"24576 字节"`。 */
    fun formatModelListLimit(maxBytes: Long): String {
        val mib = 1024L * 1024L
        return if (maxBytes >= mib && maxBytes % mib == 0L) {
            "${maxBytes / mib} MB"
        } else {
            "$maxBytes 字节"
        }
    }

    // ---------------------------------------------------------------------
    // 诊断证据：脱敏 + 16 KiB 截断 + JSON 渲染（上游 with_model_upstream_response）
    // ---------------------------------------------------------------------

    /** 上游判定敏感请求头的关键字（`name` 小写后 contains 任一）。 */
    fun isSensitiveHeaderName(name: String): Boolean {
        val lower = name.lowercase()
        return listOf("auth", "token", "key", "secret", "pass", "cookie", "credential").any { lower.contains(it) }
    }

    /**
     * 需要脱敏的字符串：API Key（trim 后非空）在前，然后是敏感请求头的值。
     * 顺序与上游一致（`once(api_key).chain(extra_headers...)`）。
     */
    fun secretsOf(apiKey: String?, extraHeaders: Map<String, String>): List<String> {
        val secrets = ArrayList<String>()
        val key = apiKey?.trim().orEmpty()
        if (key.isNotEmpty()) secrets += key
        extraHeaders.forEach { (name, value) ->
            if (isSensitiveHeaderName(name)) {
                val text = value.trim()
                if (text.isNotEmpty()) secrets += text
            }
        }
        return secrets
    }

    /** 把每个非空 secret 的全部出现替换为 [REDACTION_MARK]；空 secret 被忽略。 */
    fun redact(text: String, secrets: List<String>): String {
        var safe = text
        for (secret in secrets) {
            val needle = secret.trim()
            if (needle.isNotEmpty()) safe = safe.replace(needle, REDACTION_MARK)
        }
        return safe
    }

    /** UTF-8 字节数（正文里有多字节字符，不能用 `String.length`）。 */
    fun utf8Length(text: String): Long = text.toByteArray(Charsets.UTF_8).size.toLong()

    /**
     * 按 UTF-8 字节在**字符边界**截断（上游 `is_char_boundary` 循环等价）。
     * 结果不超过 `maxBytes`，且不会切出半个多字节字符。
     */
    fun truncateUtf8(text: String, maxBytes: Long): String {
        if (maxBytes <= 0L) return ""
        if (utf8Length(text) <= maxBytes) return text
        var used = 0L
        val out = StringBuilder()
        var index = 0
        while (index < text.length) {
            val codePoint = Character.codePointAt(text, index)
            val piece = String(Character.toChars(codePoint))
            val width = utf8Length(piece)
            if (used + width > maxBytes) break
            out.append(piece)
            used += width
            index += Character.charCount(codePoint)
        }
        return out.toString()
    }

    /**
     * 构造诊断证据：先脱敏，再按 16 KiB 截断正文。
     *
     * `bodyBytes` 是**原始**正文的 UTF-8 字节数（上游 `body.len()`）；`truncated` 在读取截断
     * 或脱敏后正文超过 16 KiB 时为 true（上游 `response_truncated || safe_body.len() > cap`）。
     */
    fun evidence(
        state: MlrpReadState,
        text: String,
        apiKey: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): MlrpDiagnosticEvidence {
        val safe = redact(text, secretsOf(apiKey, extraHeaders))
        val safeBytes = utf8Length(safe)
        val overCap = safeBytes > MAX_MODEL_UPSTREAM_RESPONSE_BYTES
        val body = if (overCap) truncateUtf8(safe, MAX_MODEL_UPSTREAM_RESPONSE_BYTES) else safe
        return MlrpDiagnosticEvidence(
            status = state.status,
            contentType = state.contentType,
            body = body,
            bodyBytes = utf8Length(text),
            truncated = state.capped || state.truncated || overCap,
            complete = state.complete,
        )
    }

    /**
     * 人类可读消息 + 标记 + 证据 JSON，消息同样脱敏（上游对 `safe_message` 做同一替换）。
     */
    fun renderDiagnostic(
        message: String,
        evidence: MlrpDiagnosticEvidence,
        apiKey: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): String {
        val safeMessage = redact(message, secretsOf(apiKey, extraHeaders))
        return safeMessage + DIAGNOSTIC_MARKER + renderEvidenceJson(evidence)
    }

    /** 证据 JSON：键顺序与上游 serde_json 输出保持一致（status, contentType, body, bodyBytes, truncated, complete）。 */
    fun renderEvidenceJson(evidence: MlrpDiagnosticEvidence): String = buildString {
        append("{\"status\":").append(evidence.status)
        append(",\"contentType\":").append(mlrpJsonString(evidence.contentType))
        append(",\"body\":").append(mlrpJsonString(evidence.body))
        append(",\"bodyBytes\":").append(evidence.bodyBytes)
        append(",\"truncated\":").append(evidence.truncated)
        append(",\"complete\":").append(evidence.complete)
        append('}')
    }

    /** serde_json 风格的字符串转义（控制字符转义、非 ASCII 原样保留）。 */
    private fun mlrpJsonString(value: String): String {
        val out = StringBuilder(value.length + 2)
        out.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> if (ch < ' ') {
                    out.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    out.append(ch)
                }
            }
        }
        out.append('"')
        return out.toString()
    }
}
