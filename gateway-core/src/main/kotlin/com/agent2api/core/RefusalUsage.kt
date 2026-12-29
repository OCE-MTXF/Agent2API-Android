package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

private val USAGE_JSON = Json
private const val LF: Byte = 10
private const val CR: Byte = 13
private val LF_BYTES = byteArrayOf(LF)
private val CRLF_BYTES = byteArrayOf(CR, LF)
private val DATA_PREFIX = "data:".toByteArray(Charsets.US_ASCII)
private val USAGE_MARKER_BYTES = "\"usage\"".toByteArray(Charsets.US_ASCII)

/**
 * Pure port of the upstream answer-classification and usage-normalisation helpers
 * (`server/core/upstream/refusal.rs`, `server/core/upstream/usage_normalize.rs` and the
 * `TokenUsage` chat helpers of `server/core/protocol/usage.rs`).
 *
 * Nothing in this file performs I/O, reads clocks or touches telemetry: every entry point is a
 * deterministic function (or an in-memory state machine) so the wire behaviour can be unit tested
 * off-device and reused by the streaming/response pipelines.
 */
object RefusalGate {
    /** First observed chunk length of a 200 stream that was handed to the refusal gate (upstream test value). */
    const val HOLD_CAP_BYTES: Int = 32 * 1024

    /**
     * `is_refusal` in upstream: does [finish] match one of the declared refusal finish reasons using
     * ASCII case-insensitive comparison (non-ASCII code points must be identical)?
     */
    fun isRefusal(finishes: List<String>, finish: String): Boolean =
        finishes.any { marker -> asciiEqualsIgnoreCase(marker, finish) }

    /**
     * First non-empty declared marker that occurs literally (case-sensitive UTF-8 bytes) in [bytes],
     * in declaration order. Empty markers are ignored, matching upstream `matched_refusal_marker`.
     */
    fun matchedRefusalMarker(bytes: ByteArray, markers: List<String>): String? =
        markers.firstOrNull { marker -> marker.isNotEmpty() && containsBytes(bytes, marker.toByteArray(Charsets.UTF_8)) }

    fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        var start = 0
        while (start <= haystack.size - needle.size) {
            var matched = true
            for (i in needle.indices) {
                if (haystack[start + i] != needle[i]) {
                    matched = false
                    break
                }
            }
            if (matched) return true
            start++
        }
        return false
    }

    /**
     * `frame_payloads`: split SSE text into `data:` payloads, trimming each payload, keeping only
     * non-empty JSON-object-looking payloads other than `[DONE]`.
     */
    fun framePayloads(text: String): List<String> =
        text.split("\n\n")
            .asSequence()
            .flatMap { block -> block.split("\n").asSequence() }
            .map { line -> line.removeSuffix("\r") }
            .filter { line -> line.startsWith("data:") }
            .map { line -> line.substring("data:".length).trim() }
            .filter { data -> data.isNotEmpty() && data != "[DONE]" && data.startsWith('{') }
            .toList()

    /**
     * `scan_finish_reason`: first non-empty string `choices[].finish_reason` across the JSON `data:`
     * frames. `null`, numbers and blank strings are ignored; the original casing is preserved.
     */
    fun scanFinishReason(text: String): String? {
        for (data in framePayloads(text)) {
            val frame = try {
                USAGE_JSON.parseToJsonElement(data) as? JsonObject
            } catch (_: Exception) {
                null
            } ?: continue
            val choices = frame["choices"] as? JsonArray ?: continue
            for (choice in choices) {
                val choiceObject = choice as? JsonObject ?: continue
                val reasonElement = choiceObject["finish_reason"] as? JsonPrimitive ?: continue
                if (!reasonElement.isString) continue
                val reason = reasonElement.content
                if (reason.isNotEmpty()) return reason
            }
        }
        return null
    }

    /**
     * 是否需要在收到响应头后先缓冲前段（上游 deliver 的门槛）：仅当适配器声明了拒答信号、
     * 协议为 chat 且状态码成功（200..299）。其余响应按原字节直接透传，不经过本对象。
     */
    fun shouldHoldHead(
        isChatProtocol: Boolean,
        httpStatus: Int,
        refusalFinishes: List<String>,
        refusalMarkers: List<String>,
    ): Boolean = (refusalFinishes.isNotEmpty() || refusalMarkers.isNotEmpty()) &&
        isChatProtocol && httpStatus in 200..299

    /**
     * Pure shape of `refusal::hold_head`: consumes [events] in order while buffering raw bytes and a
     * lossy UTF-8 view. Order per iteration matches upstream:
     * 1. scan the text accumulated so far, 2. stop at the cap, 3. pull the next event.
     *
     * A finish reason found in a chunk that also pushes the buffer past the cap still wins, and a
     * chunk that reaches exactly the cap stops before the next chunk is pulled. EOF, transport error
     * and cap without a finish reason all terminate with `finishReason == null` (fail-open: caller
     * forwards [HoldOutcome.buffered] and the rest untouched).
     */
    fun hold(events: List<HoldEvent>, capBytes: Int = HOLD_CAP_BYTES): HoldOutcome {
        val buffered = ByteArrayOutputStream()
        val text = StringBuilder()
        var finishReason: String? = null
        var termination: HoldTermination? = null
        var index = 0
        while (true) {
            val reason = scanFinishReason(text.toString())
            if (reason != null) {
                finishReason = reason
                termination = HoldTermination.FINISH_REASON
                break
            }
            if (buffered.size().toLong() >= capBytes.toLong()) {
                termination = HoldTermination.CAP_REACHED
                break
            }
            if (index >= events.size) {
                termination = HoldTermination.END_OF_STREAM
                break
            }
            when (val event = events[index++]) {
                is HoldEvent.Chunk -> {
                    buffered.write(event.bytes)
                    text.append(String(event.bytes, Charsets.UTF_8))
                }
                HoldEvent.EndOfStream -> {
                    termination = HoldTermination.END_OF_STREAM
                    break
                }
                HoldEvent.TransportError -> {
                    termination = HoldTermination.TRANSPORT_ERROR
                    break
                }
            }
        }
        return HoldOutcome(buffered.toByteArray(), finishReason, termination ?: HoldTermination.END_OF_STREAM)
    }

    /**
     * Upstream refusal classification: a declared body marker (quota written into a 200 answer) wins
     * over `finish_reason`; otherwise a declared refusal finish reason means content blocking.
     * Returns null when the held prefix is a normal answer (fail-open).
     */
    fun classifyRefusal(
        buffered: ByteArray,
        finishReason: String?,
        refusalFinishes: List<String>,
        refusalMarkers: List<String>,
    ): RefusalHit? {
        val marker = matchedRefusalMarker(buffered, refusalMarkers)
        if (marker != null) {
            return RefusalHit(
                errorClass = RefusalErrorClass.QUOTA_LIMITED,
                message = "上游以正文拒绝本次答复（命中标记「$marker」）：本次答复不采纳",
                refusalLabel = "命中正文配额标记",
            )
        }
        val finish = finishReason?.takeIf { isRefusal(refusalFinishes, it) } ?: return null
        return RefusalHit(
            errorClass = RefusalErrorClass.CONTENT_BLOCKED,
            message = "上游拒答（finish_reason=$finish，疑似内容策略拦截）：本次答复不采纳",
            refusalLabel = "finish_reason=$finish",
        )
    }

    /**
     * Pure part of the upstream error mapping for a refusal hit:
     * - quota/body-marker refusal: HTTP 429, code `quota_exhausted`, penalise the account (cooldown),
     *   switch provider; [quotaResetAt] is kept only when it is a positive epoch second.
     * - content refusal (`finish_reason`): HTTP 502, code `content_blocked`, do NOT penalise the
     *   account, still switch provider; the quota reset hint is ignored.
     *
     * The caller is still responsible for the "only this provider left" readable-error path, the
     * cooldown/budget decision itself and parsing the reset moment out of the body (deferred, see
     * report).
     */
    fun retryDecision(hit: RefusalHit, quotaResetAt: Long? = null): RefusalRetryDecision {
        val quota = hit.isQuota
        return RefusalRetryDecision(
            errorClass = hit.errorClass,
            message = hit.message,
            refusalLabel = hit.refusalLabel,
            httpStatus = if (quota) 429 else 502,
            errorCode = if (quota) "quota_exhausted" else "content_blocked",
            penalizeAccount = quota,
            switchProvider = true,
            resetAt = if (quota) quotaResetAt?.takeIf { it > 0L } else null,
        )
    }

    private fun asciiEqualsIgnoreCase(left: String, right: String): Boolean {
        if (left.length != right.length) return false
        for (i in left.indices) {
            val a = left[i]
            val b = right[i]
            if (a == b) continue
            if (asciiLower(a) != asciiLower(b)) return false
        }
        return true
    }

    private fun asciiLower(char: Char): Char =
        if (char in 'A'..'Z') (char.code + 32).toChar() else char
}

/** One event delivered by the upstream byte stream as seen by [RefusalGate.hold]. */
sealed interface HoldEvent {
    class Chunk(val bytes: ByteArray) : HoldEvent
    data object EndOfStream : HoldEvent
    data object TransportError : HoldEvent
}

enum class HoldTermination {
    FINISH_REASON,
    CAP_REACHED,
    END_OF_STREAM,
    TRANSPORT_ERROR,
}

class HoldOutcome(
    val buffered: ByteArray,
    val finishReason: String?,
    val termination: HoldTermination,
)

enum class RefusalErrorClass {
    QUOTA_LIMITED,
    CONTENT_BLOCKED,
}

data class RefusalHit(
    val errorClass: RefusalErrorClass,
    val message: String,
    val refusalLabel: String,
) {
    val isQuota: Boolean get() = errorClass == RefusalErrorClass.QUOTA_LIMITED
}

data class RefusalRetryDecision(
    val errorClass: RefusalErrorClass,
    val message: String,
    val refusalLabel: String,
    val httpStatus: Int,
    val errorCode: String,
    val penalizeAccount: Boolean,
    val switchProvider: Boolean,
    val resetAt: Long?,
) {
    /** Upstream client error JSON shape: `{"code": ..., "message": ...}`. */
    fun toErrorBody(): JsonObject = JsonObject(
        linkedMapOf<String, JsonElement>(
            "code" to JsonPrimitive(errorCode),
            "message" to JsonPrimitive(message),
        ),
    )
}

/**
 * Pure port of the upstream chat `TokenUsage` helpers and of
 * `server/core/upstream/usage_normalize.rs` (`normalize_outcome`, `UsageStream`).
 */
object UsageNormalize {
    /** Upstream `UsageStream::MAX_LINE_BYTES`. */
    const val MAX_LINE_BYTES: Int = 8 * 1024 * 1024

    private val PROMPT_KEYS = listOf("prompt_tokens", "input_tokens", "promptTokens", "inputTokens")
    private val COMPLETION_KEYS = listOf("completion_tokens", "output_tokens", "completionTokens", "outputTokens")
    private val TOTAL_KEYS = listOf("total_tokens", "totalTokens")
    private val CACHE_CONTAINERS = listOf("prompt_tokens_details", "input_tokens_details")
    private val CACHE_READ_KEYS = listOf(
        "cached_tokens",
        "cached_input_tokens",
        "cache_read_tokens",
        "cache_read_input_tokens",
        "cacheReadTokens",
        "cacheReadInputTokens",
        "cachedInputTokens",
        "prompt_cache_hit_tokens",
        "prompt_tokens_details.cached_tokens",
    )
    private val CACHE_CREATION_KEYS = listOf(
        "cache_creation_input_tokens",
        "cache_creation_tokens",
        "cache_write_tokens",
        "cached_creation_tokens",
        "cache_write_input_tokens",
        "cacheCreationInputTokens",
        "cacheCreationTokens",
        "cacheWriteTokens",
        "cacheWriteInputTokens",
    )
    private val DECIMAL_PATTERN = Regex("[+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:[eE][+-]?\\d+)?")

    /**
     * Upstream `token_count`: non-negative token counts from JSON numbers or numeric strings.
     * Integers are parsed directly, otherwise finite non-negative doubles are truncated toward zero
     * (values above `Long.MAX_VALUE` saturate, like Rust's saturating float-to-int cast).
     * Booleans, null, arrays and objects yield null. Negative counts are ignored.
     */
    fun tokenCount(value: JsonElement?): Long? {
        val primitive = value as? JsonPrimitive ?: return null
        if (primitive is JsonNull) return null
        val text = primitive.content
        if (primitive.isString) {
            val trimmed = text.trim()
            trimmed.toLongOrNull()?.let { parsed -> if (parsed >= 0L) return parsed }
            return finiteCount(parseRustFloat(trimmed))
        }
        text.toLongOrNull()?.let { parsed -> if (parsed >= 0L) return parsed }
        return finiteCount(text.toDoubleOrNull())
    }

    fun fromChat(usage: JsonObject): ChatTokenUsage {
        val deferred = usage["magpie_deferred"] as? JsonObject
        return ChatTokenUsage(
            prompt = firstCount(usage, PROMPT_KEYS),
            completion = firstCount(usage, COMPLETION_KEYS),
            total = firstCount(usage, TOTAL_KEYS),
            cacheRead = cacheCount(usage, CACHE_READ_KEYS),
            cacheCreation = preferredCount(listOf(cacheCount(usage, CACHE_CREATION_KEYS), creationBreakdown(usage))),
            cacheCreation1h = creation1hCount(usage),
            reasoning = preferredCount(
                listOf(
                    detailCount(usage, "completion_tokens_details", "reasoning_tokens"),
                    detailCount(usage, "output_tokens_details", "reasoning_tokens"),
                    tokenCount(usage["reasoning_tokens"]),
                    tokenCount(usage["reasoningTokens"]),
                    tokenCount(usage["thoughtsTokenCount"]),
                ),
            ),
            deferredPrompt = tokenCount(deferred?.get("prompt_tokens")),
            deferredCompletion = tokenCount(deferred?.get("completion_tokens")),
            deferredCacheRead = tokenCount(deferred?.get("cached_tokens")),
            deferredCacheWrite = tokenCount(deferred?.get("cache_write_tokens")),
            cacheUnknown = isJsonTrue(usage["magpie_cache_unknown"]),
        )
    }

    /**
     * Upstream `normalize_chat`: canonicalise a chat `usage` object in place-ish (returns the new
     * object) and report whether anything changed. Returns null when the object was already canonical.
     */
    fun normalizeChat(usage: JsonObject): JsonObject? {
        val write = fromChat(usage).writeChat(usage)
        return if (write.changed) write.usage else null
    }

    /**
     * Upstream `merge_chat`: carry only canonical token fields forward into [update] and write them
     * there. Old alias values are never allowed to outrank explicit values (including explicit zeros)
     * reported by the new frame.
     */
    fun mergeChat(current: JsonObject?, update: JsonObject): JsonObject {
        val next = fromChat(update)
        val tokens = (current?.let { fromChat(it) } ?: ChatTokenUsage()).absorb(next)
        return tokens.writeChat(update).usage
    }

    /** Does [bytes] contain the literal 7-byte marker `"usage"` (quotes included)? */
    fun containsUsageMarker(bytes: ByteArray): Boolean = RefusalGate.containsBytes(bytes, USAGE_MARKER_BYTES)

    private fun finiteCount(number: Double?): Long? =
        if (number != null && number.isFinite() && number >= 0.0) number.toLong() else null

    private fun parseRustFloat(text: String): Double? =
        if (DECIMAL_PATTERN.matches(text)) text.toDoubleOrNull() else null

    private fun preferredCount(values: List<Long?>): Long? {
        var zero: Long? = null
        for (value in values) {
            if (value == null) continue
            if (value > 0L) return value
            zero = 0L
        }
        return zero
    }

    private fun firstCount(obj: JsonObject, keys: List<String>): Long? =
        preferredCount(keys.map { key -> tokenCount(obj[key]) })

    private fun cacheCount(obj: JsonObject, keys: List<String>): Long? {
        val values = ArrayList<Long?>(CACHE_CONTAINERS.size + 1)
        for (container in CACHE_CONTAINERS) {
            val details = obj[container] as? JsonObject
            values.add(if (details != null) firstCount(details, keys) else null)
        }
        values.add(firstCount(obj, keys))
        return preferredCount(values)
    }

    private fun detailCount(obj: JsonObject, container: String, key: String): Long? =
        (obj[container] as? JsonObject)?.let { details -> tokenCount(details[key]) }

    private fun creationBreakdown(obj: JsonObject): Long? {
        val details = obj["cache_creation"] as? JsonObject ?: return null
        val short = tokenCount(details["ephemeral_5m_input_tokens"])
        val long = tokenCount(details["ephemeral_1h_input_tokens"])
        if (short == null && long == null) return null
        return saturatingAdd(short ?: 0L, long ?: 0L)
    }

    private fun creation1hCount(obj: JsonObject): Long? {
        val direct = tokenCount(obj["cache_creation_1h_tokens"])
            ?: tokenCount(obj["cacheCreation1hTokens"])
        val detail = (obj["cache_creation"] as? JsonObject)?.let { details ->
            tokenCount(details["ephemeral_1h_input_tokens"])
        }
        return preferredCount(listOf(detail, direct))
    }

    private fun saturatingAdd(left: Long, right: Long): Long =
        try {
            Math.addExact(left, right)
        } catch (_: ArithmeticException) {
            if (left > 0L) Long.MAX_VALUE else Long.MIN_VALUE
        }
}

/** Port of upstream protocol `TokenUsage` with the provider normalisation fields. */
data class ChatTokenUsage(
    val prompt: Long? = null,
    val completion: Long? = null,
    val total: Long? = null,
    val cacheRead: Long? = null,
    val cacheCreation: Long? = null,
    val cacheCreation1h: Long? = null,
    val reasoning: Long? = null,
    val deferredPrompt: Long? = null,
    val deferredCompletion: Long? = null,
    val deferredCacheRead: Long? = null,
    val deferredCacheWrite: Long? = null,
    val cacheUnknown: Boolean = false,
) {
    /**
     * Merge a later frame: an explicit value (including zero) replaces the old one, an omitted field
     * keeps the old value. When the new frame reports any main counter, `total` becomes exactly the
     * new frame's total (possibly null) so that [totalTokens] recomputes from prompt + completion.
     */
    fun absorb(next: ChatTokenUsage): ChatTokenUsage = copy(
        total = if (next.prompt != null || next.completion != null || next.total != null) next.total else total,
        prompt = next.prompt ?: prompt,
        completion = next.completion ?: completion,
        cacheRead = next.cacheRead ?: cacheRead,
        cacheCreation = next.cacheCreation ?: cacheCreation,
        cacheCreation1h = next.cacheCreation1h ?: cacheCreation1h,
        reasoning = next.reasoning ?: reasoning,
        deferredPrompt = next.deferredPrompt ?: deferredPrompt,
        deferredCompletion = next.deferredCompletion ?: deferredCompletion,
        deferredCacheRead = next.deferredCacheRead ?: deferredCacheRead,
        deferredCacheWrite = next.deferredCacheWrite ?: deferredCacheWrite,
        cacheUnknown = cacheUnknown || next.cacheUnknown,
    )

    /** `total` if present, otherwise `prompt + completion`, never below `prompt + completion`. */
    fun totalTokens(): Long {
        val composed = try {
            Math.addExact(prompt ?: 0L, completion ?: 0L)
        } catch (_: ArithmeticException) {
            Long.MAX_VALUE
        }
        return maxOf(total ?: 0L, composed)
    }

    /**
     * Upstream `write_chat`: write the canonical fields into a copy of [usage]; returns the new
     * object and whether any value key was added or changed. Other upstream fields stay untouched.
     * `total_tokens` is written whenever any of total/prompt/completion is present and equals
     * [totalTokens]. Cache creation 1h and `magpie_cache_unknown == false` are not written.
     */
    fun writeChat(usage: JsonObject): ChatUsageWrite {
        val target = LinkedHashMap<String, JsonElement>(usage)
        var changed = false
        changed = setCount(target, "prompt_tokens", prompt) or changed
        changed = setCount(target, "completion_tokens", completion) or changed
        if (total != null || prompt != null || completion != null) {
            changed = setCount(target, "total_tokens", totalTokens()) or changed
        }
        changed = setDetail(target, "prompt_tokens_details", "cached_tokens", cacheRead) or changed
        changed = setCount(target, "cache_creation_input_tokens", cacheCreation) or changed
        changed = setDetail(target, "completion_tokens_details", "reasoning_tokens", reasoning) or changed
        changed = setDetail(target, "magpie_deferred", "prompt_tokens", deferredPrompt) or changed
        changed = setDetail(target, "magpie_deferred", "completion_tokens", deferredCompletion) or changed
        changed = setDetail(target, "magpie_deferred", "cached_tokens", deferredCacheRead) or changed
        changed = setDetail(target, "magpie_deferred", "cache_write_tokens", deferredCacheWrite) or changed
        if (cacheUnknown && !isJsonTrue(target["magpie_cache_unknown"])) {
            target["magpie_cache_unknown"] = JsonPrimitive(true)
            changed = true
        }
        return ChatUsageWrite(JsonObject(target), changed)
    }
}

data class ChatUsageWrite(
    val usage: JsonObject,
    val changed: Boolean,
)

/**
 * Pure port of upstream `UsageStream` (SSE line normaliser that fills canonical usage counts into
 * `data:` frames). All I/O is replaced by [push] / [end] / [fail]:
 *
 * - [push] corresponds to `feed(bytes)` plus the fast path: a clean-state chunk ending in `\n` that
 *   does not even contain `"usage"` is returned untouched (the same array instance). Otherwise the
 *   returned array holds the coalesced bytes to forward, or null when nothing is ready yet.
 * - [end] is EOF: the unterminated trailing line is flushed through the rewriter.
 * - [fail] is a transport error: the unterminated trailing line is flushed raw (never rewritten).
 *
 * After [end] or [fail], further calls return null.
 */
class UsageStreamNormalizer(private val maxLineBytes: Int = UsageNormalize.MAX_LINE_BYTES) {
    private val line = ByteArrayOutputStream()
    private var passthroughLine = false
    private var ended = false
    private var tokens = ChatTokenUsage()

    val accumulatedUsage: ChatTokenUsage get() = tokens
    val isEnded: Boolean get() = ended

    fun push(bytes: ByteArray): ByteArray? {
        if (ended) return null
        if (line.size() == 0 && !passthroughLine && bytes.isNotEmpty() &&
            bytes[bytes.size - 1] == LF && !UsageNormalize.containsUsageMarker(bytes)
        ) {
            return bytes
        }
        val out = ByteArrayOutputStream()
        feed(bytes, out)
        return if (out.size() == 0) null else out.toByteArray()
    }

    fun end(): ByteArray? {
        if (ended) return null
        val out = ByteArrayOutputStream()
        flushLine(out)
        ended = true
        return if (out.size() == 0) null else out.toByteArray()
    }

    fun fail(): ByteArray? {
        if (ended) return null
        val out = ByteArrayOutputStream()
        flushRaw(out)
        ended = true
        return if (out.size() == 0) null else out.toByteArray()
    }

    private fun feed(bytes: ByteArray, out: ByteArrayOutputStream) {
        var rest = 0
        while (rest < bytes.size) {
            var newlineIndex = -1
            var i = rest
            while (i < bytes.size) {
                if (bytes[i] == LF) {
                    newlineIndex = i
                    break
                }
                i++
            }
            val end = if (newlineIndex >= 0) newlineIndex + 1 else bytes.size
            val part = bytes.copyOfRange(rest, end)
            val hasNewline = newlineIndex >= 0
            rest = end
            if (passthroughLine) {
                out.write(part)
                passthroughLine = !hasNewline
                continue
            }
            if (line.size().toLong() + part.size.toLong() > maxLineBytes.toLong()) {
                flushRaw(out)
                out.write(part)
                passthroughLine = !hasNewline
                continue
            }
            line.write(part)
            if (hasNewline) flushLine(out)
        }
    }

    private fun flushRaw(out: ByteArrayOutputStream) {
        if (line.size() > 0) {
            out.write(line.toByteArray())
            line.reset()
        }
    }

    private fun flushLine(out: ByteArrayOutputStream) {
        if (line.size() == 0) return
        val raw = line.toByteArray()
        line.reset()
        val rewritten = rewriteLine(raw)
        out.write(rewritten ?: raw)
    }

    private fun rewriteLine(raw: ByteArray): ByteArray? {
        if (raw.size < DATA_PREFIX.size) return null
        for (i in DATA_PREFIX.indices) {
            if (raw[i] != DATA_PREFIX[i]) return null
        }
        val payload = raw.copyOfRange(DATA_PREFIX.size, raw.size)
        if (!UsageNormalize.containsUsageMarker(payload)) return null
        val text = decodeStrictUtf8(payload) ?: return null
        val parsed: JsonObject? = try {
            USAGE_JSON.parseToJsonElement(text.trim()) as? JsonObject
        } catch (_: Exception) {
            null
        }
        val chunk = parsed ?: return null
        val usage = chunk["usage"] as? JsonObject ?: return null
        val next = tokens.absorb(UsageNormalize.fromChat(usage))
        val write = next.writeChat(usage)
        tokens = next
        if (!write.changed) return null
        val rewrittenChunk = LinkedHashMap<String, JsonElement>(chunk).apply { put("usage", write.usage) }
        val serialized = sortObjectKeys(JsonObject(rewrittenChunk)).toString()
        val ending = when {
            endsWith(raw, CRLF_BYTES) -> "\r\n"
            endsWith(raw, LF_BYTES) -> "\n"
            else -> ""
        }
        return ("data: " + serialized + ending).toByteArray(Charsets.UTF_8)
    }
}

private fun isJsonTrue(element: JsonElement?): Boolean {
    val primitive = element as? JsonPrimitive ?: return false
    if (primitive is JsonNull || primitive.isString) return false
    return primitive.content == "true"
}

private fun setCount(target: MutableMap<String, JsonElement>, key: String, count: Long?): Boolean {
    if (count == null) return false
    val value: JsonElement = JsonPrimitive(count)
    if (target[key] == value) return false
    target[key] = value
    return true
}

private fun setDetail(
    target: MutableMap<String, JsonElement>,
    container: String,
    key: String,
    count: Long?,
): Boolean {
    if (count == null) return false
    val existing = target[container]
    val details: MutableMap<String, JsonElement> =
        if (existing is JsonObject) LinkedHashMap(existing) else LinkedHashMap()
    val changed = setCount(details, key, count)
    if (changed) target[container] = JsonObject(details)
    return changed
}

private fun decodeStrictUtf8(bytes: ByteArray): String? {
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    return try {
        decoder.decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        null
    }
}

private fun endsWith(raw: ByteArray, suffix: ByteArray): Boolean {
    if (raw.size < suffix.size) return false
    val offset = raw.size - suffix.size
    for (i in suffix.indices) {
        if (raw[offset + i] != suffix[i]) return false
    }
    return true
}

/**
 * Re-serialise JSON with recursively sorted object keys. `serde_json` without `preserve_order`
 * stores objects in a `BTreeMap` (UTF-8 byte order == Unicode code point order), so rewritten SSE
 * frames need sorted keys to be byte-compatible with the upstream `serde_json::to_string`.
 */
private fun sortObjectKeys(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> {
        val sorted = LinkedHashMap<String, JsonElement>()
        val keys = element.keys.sortedWith(Comparator<String> { a, b -> compareCodePoints(a, b) })
        for (key in keys) {
            sorted[key] = sortObjectKeys(element.getValue(key))
        }
        JsonObject(sorted)
    }
    is JsonArray -> JsonArray(element.map { item -> sortObjectKeys(item) })
    else -> element
}

private fun compareCodePoints(left: String, right: String): Int {
    var i = 0
    var j = 0
    while (i < left.length && j < right.length) {
        val a = left.codePointAt(i)
        val b = right.codePointAt(j)
        if (a != b) return a.compareTo(b)
        i += Character.charCount(a)
        j += Character.charCount(b)
    }
    return when {
        i < left.length -> 1
        j < right.length -> -1
        else -> 0
    }
}
