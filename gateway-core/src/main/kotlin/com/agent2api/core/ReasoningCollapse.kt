package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

/**
 * Pure rules for the "third-party reasoning collapse" feature (upstream v3.7.6).
 *
 * Upstream ships the feature as two pieces, both ported here as pure functions:
 *
 * 1. `api/reasoning_collapse.rs` (73 lines): the `GET/PUT /api/reasoning-collapse`
 *    management endpoint around config key `thirdPartyReasoningCollapse` (default
 *    off; effective on the next request, no restart). The endpoint itself is HTTP
 *    glue; its pure surface -- request-body validation and the state JSON -- is
 *    ported as [parseSwitchUpdate], [switchStateJson] and the `ERROR_*` messages.
 * 2. `core/protocol/responses_phase.rs` (57 lines): the actual judgement used at
 *    the Responses API boundary -- when a rebuilt assistant message earns a
 *    `phase: "final_answer"` / `phase: "commentary"` marker so the Codex desktop
 *    client collapses the reasoning process of that turn. Ported as
 *    [incompleteReason], [messagePhase], [responseIsSuccessful], [contentText]
 *    and [applyPhase].
 *
 * Gate (api/protocol.rs:229-230): markers are only added for requests strictly
 * identified as Codex (`behavior_client == CLIENT_CODEX`) AND with the config
 * switch on; display rules and source declarations never participate. The
 * non-stream collector additionally requires the upstream stream to have been
 * received (api/protocol.rs:409 `reasoning_collapse && received`). Ported as
 * [isEnabled]. Client identification itself is NOT part of this module.
 *
 * Call-site summary (core/protocol/responses.rs):
 * - Stream finish (L1460-1464): `phase = messagePhase(finish, hasTools,
 *   sawDone && phase_eligible)`. `phase_eligible` starts true and is ANDed with
 *   [responseIsSuccessful] for every parsed chunk (L1491, L2415); an
 *   unparseable chunk clears it (L1393, L1412, L2409); the `[DONE]` sentinel
 *   sets `saw_done`.
 * - Reasoning restart / tool call while text is open (L1560, L1607-1608): the
 *   already written text is process commentary and is closed with phase
 *   `"commentary"` when the switch is on (otherwise no marker).
 * - `close_text` (L1904-1905), stream/collector aggregation (L2485-2489) and
 *   `responses_from_chat` (L1116-1120) only call `apply` when the switch is on;
 *   the latter additionally requires `responseIsSuccessful(chat) &&
 *   responseIsSuccessful(message)`.
 *
 * Relationship to [ReasoningRules] (port of `core/model_rules/reasoning.rs`):
 * ReasoningRules normalizes the REQUEST-side thinking switch/effort before
 * forwarding upstream; ReasoningCollapse decorates the RESPONSE-side assistant
 * messages at the API boundary. No overlap in JSON keys, inputs or call sites;
 * neither file references the other.
 *
 * Rust parity details:
 * - trim follows Unicode White_Space (Rust `str::trim`), not Java `String.trim()`;
 * - finish comparisons fold ASCII letters only (Rust `eq_ignore_ascii_case`);
 * - truthiness follows JS `Boolean(x)` (protocol/mod.rs:97-105): a non-empty
 *   string is truthy even when it spells `"false"` or `"0"`, and any JSON
 *   object/array is truthy (so `"error": []` fails the check);
 * - `apply` mutates in place in Rust; `JsonObject` is immutable here, so
 *   [applyPhase] returns a new object (or the same instance when nothing
 *   changes) and never mutates its input.
 *
 * Source encoding note: the three upstream 400 messages are Chinese; they are
 * written as `\uXXXX` escapes so this file stays pure ASCII (UTF-8 source files
 * on this machine have shown encoding issues in tooling).
 */
object ReasoningCollapse {

    /** Config key behind GET/PUT `/api/reasoning-collapse` (config/types.rs:117). */
    const val KEY_THIRD_PARTY_REASONING_COLLAPSE: String = "thirdPartyReasoningCollapse"

    /** Phase marker: process commentary written before tool calls. */
    const val PHASE_COMMENTARY: String = "commentary"

    /** Phase marker: the final answer; the Codex client collapses the turn on this. */
    const val PHASE_FINAL_ANSWER: String = "final_answer"

    /** [incompleteReason] result for the output-budget-exhausted finish family. */
    const val INCOMPLETE_MAX_OUTPUT_TOKENS: String = "max_output_tokens"

    /** [incompleteReason] result for content filtering. */
    const val INCOMPLETE_CONTENT_FILTER: String = "content_filter"

    /** In-band error marker field on chat objects (protocol/mod.rs:368). */
    const val FIELD_IS_ERROR: String = "_wb_is_error"

    /**
     * Upstream `LENGTH_FINISH_ALIASES` (continuation.rs:89-98): every spelling of
     * "output budget exhausted". `max_length` is NOT in the table -- upstream
     * checks it separately in `incomplete_reason` (responses_phase.rs:5-8).
     */
    val LENGTH_FINISH_ALIASES: List<String> = listOf(
        "length",
        "max_tokens",
        "max_output_tokens",
        "max_token",
        "token_limit",
        "model_context_window_exceeded",
        "context_window_exceeded",
        "context_length_exceeded",
    )

    /** PUT body must be a JSON object (api/reasoning_collapse.rs:42, exact message). */
    const val ERROR_BODY_NOT_OBJECT: String =
        "\u8BF7\u6C42\u4F53\u5FC5\u987B\u662F JSON \u5BF9\u8C61"

    /** PUT body missing the switch key (api/reasoning_collapse.rs:46, exact message). */
    const val ERROR_MISSING_KEY: String =
        "\u7F3A\u5C11 thirdPartyReasoningCollapse"

    /** PUT switch value not a JSON boolean (api/reasoning_collapse.rs:49, exact message). */
    const val ERROR_NOT_BOOLEAN: String =
        "thirdPartyReasoningCollapse \u5FC5\u987B\u662F true \u6216 false"

    // ------------------------------------------------------------------
    // Switch endpoint (api/reasoning_collapse.rs)
    // ------------------------------------------------------------------

    /**
     * Result of validating a `PUT /api/reasoning-collapse` body
     * (api/reasoning_collapse.rs:36-50). Malformed JSON itself is rejected by
     * the HTTP body parser upstream and stays at the HTTP layer here; this
     * function receives an already-parsed [JsonElement].
     */
    sealed class SwitchUpdate {
        /** Body accepted: persist [enabled] into the config snapshot. */
        data class Accepted(val enabled: Boolean) : SwitchUpdate()

        /** Body rejected: the HTTP layer answers 400 with [message]. */
        data class Rejected(val message: String) : SwitchUpdate()
    }

    /**
     * Validate a parsed PUT body: it must be a JSON object containing
     * [KEY_THIRD_PARTY_REASONING_COLLAPSE] whose value is a JSON boolean
     * (string `"true"`, numbers and JSON null are rejected, matching Rust
     * `value.as_bool()` which only accepts `Value::Bool`). Extra keys are
     * ignored. Validation order mirrors upstream: object-ness, key presence,
     * boolean type.
     */
    fun parseSwitchUpdate(payload: JsonElement): SwitchUpdate {
        val body = payload as? JsonObject
            ?: return SwitchUpdate.Rejected(ERROR_BODY_NOT_OBJECT)
        val value = body[KEY_THIRD_PARTY_REASONING_COLLAPSE]
            ?: return SwitchUpdate.Rejected(ERROR_MISSING_KEY)
        val enabled = (value as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
            ?: return SwitchUpdate.Rejected(ERROR_NOT_BOOLEAN)
        return SwitchUpdate.Accepted(enabled)
    }

    /**
     * State body returned by both GET and PUT (api/reasoning_collapse.rs:69-73):
     * `{"thirdPartyReasoningCollapse": <enabled>}`.
     */
    fun switchStateJson(enabled: Boolean): JsonObject =
        JsonObject(linkedMapOf(KEY_THIRD_PARTY_REASONING_COLLAPSE to JsonPrimitive(enabled)))

    /**
     * Whether the phase markers may be added at all. Upstream gate
     * (api/protocol.rs:229-230): strict Codex behavior-client identification AND
     * the config switch. [upstreamReceived] models the non-stream collector's
     * extra `&& received` (api/protocol.rs:409); streaming callers keep the
     * default `true` because `[DONE]`/eligibility already flow into
     * [messagePhase]'s `completed` argument.
     */
    fun isEnabled(isCodexClient: Boolean, settingEnabled: Boolean, upstreamReceived: Boolean = true): Boolean =
        isCodexClient && settingEnabled && upstreamReceived

    // ------------------------------------------------------------------
    // Phase judgement (core/protocol/responses_phase.rs)
    // ------------------------------------------------------------------

    /**
     * Whether `finish` belongs to the "output budget exhausted" family
     * (continuation.rs:184-188): case-insensitive ASCII match against
     * [LENGTH_FINISH_ALIASES]. No trimming -- upstream callers trim first.
     */
    fun isLengthFinish(finish: String): Boolean =
        LENGTH_FINISH_ALIASES.any { equalsAsciiIgnoreCase(finish, it) }

    /**
     * `finish_reason` -> Responses `incomplete` reason (responses_phase.rs:3-14).
     * null/blank finish or any unrecognized spelling returns null (= stream
     * counts as completed). Length-family finishes and `max_length` (checked
     * separately upstream) map to [INCOMPLETE_MAX_OUTPUT_TOKENS];
     * `content_filter` maps to [INCOMPLETE_CONTENT_FILTER].
     *
     * Callers pass the string form only (upstream `Value::as_str`); a
     * non-string `finish_reason` is treated as absent by the caller.
     */
    fun incompleteReason(finish: String?): String? {
        val trimmed = finish?.let(::trimRustWhitespace) ?: return null
        if (isLengthFinish(trimmed) || equalsAsciiIgnoreCase(trimmed, "max_length")) {
            return INCOMPLETE_MAX_OUTPUT_TOKENS
        }
        if (equalsAsciiIgnoreCase(trimmed, "content_filter")) {
            return INCOMPLETE_CONTENT_FILTER
        }
        return null
    }

    /**
     * Phase marker for an assistant message (responses_phase.rs:16-34).
     *
     * - `completed == false` (stream ended without `[DONE]`, an upstream error
     *   frame arrived, or a chunk failed the [responseIsSuccessful] check):
     *   never mark -- errors, truncation and missing end-evidence must not be
     *   folded into a final answer.
     * - `finish == "stop"` (ASCII case-insensitive, trimmed): tool-call turns
     *   get [PHASE_COMMENTARY], plain answers get [PHASE_FINAL_ANSWER].
     * - `finish == "tool_calls"` / `"function_call"` with tool calls present:
     *   [PHASE_COMMENTARY].
     * - anything else (truncation finishes, unknown values, blank finish,
     *   missing finish): null (= no marker).
     */
    fun messagePhase(finish: String?, hasToolCalls: Boolean, completed: Boolean): String? {
        if (!completed) return null
        val trimmed = finish?.let(::trimRustWhitespace) ?: return null
        if (equalsAsciiIgnoreCase(trimmed, "stop")) {
            return if (hasToolCalls) PHASE_COMMENTARY else PHASE_FINAL_ANSWER
        }
        if (hasToolCalls &&
            (equalsAsciiIgnoreCase(trimmed, "tool_calls") || equalsAsciiIgnoreCase(trimmed, "function_call"))
        ) {
            return PHASE_COMMENTARY
        }
        return null
    }

    /**
     * Whether a chat object looks successful (responses_phase.rs:36-42): no
     * truthy `error`, no truthy [FIELD_IS_ERROR], and `status` is absent, JSON
     * null, or exactly the string `"completed"` (case-sensitive, no trim).
     *
     * Stream callers start with `eligible = true` and AND this per chunk;
     * `responses_from_chat` ANDs it over the chat object and the message object.
     */
    fun responseIsSuccessful(body: JsonObject): Boolean {
        if (body["error"]?.let(::isTruthy) == true) return false
        if (body[FIELD_IS_ERROR]?.let(::isTruthy) == true) return false
        return when (val status = body["status"]) {
            null, JsonNull -> true
            is JsonPrimitive -> status.isString && status.content == "completed"
            else -> false
        }
    }

    /**
     * Extract plain text from a `content` value (protocol/mod.rs:136-156):
     * strings pass through; arrays concatenate string items plus the `text`
     * field of `text` / `input_text` / `output_text` blocks (type matched
     * case-insensitively); images, tool results and other structured blocks do
     * not participate. Non-string `text` values are stringified like Rust
     * `string_value` (number `123` -> `"123"`, bool -> `"true"`, object ->
     * compact JSON); JSON null yields the empty string. Everything else
     * (numbers, booleans, objects, JSON null, null) yields `""`.
     */
    fun contentText(content: JsonElement?): String = when (content) {
        null, JsonNull -> ""
        is JsonPrimitive -> if (content.isString) content.content else ""
        is JsonArray -> buildString {
            for (part in content) {
                if (part is JsonPrimitive && part.isString) {
                    append(part.content)
                    continue
                }
                val block = part as? JsonObject ?: continue
                val kind = stringValue(block["type"]).lowercase()
                if (kind == "text" || kind == "input_text" || kind == "output_text") {
                    append(stringValue(block["text"]))
                }
            }
        }
        else -> ""
    }

    /**
     * Overload mirroring Rust `responses_phase::apply` for arbitrary output
     * items: only JSON objects can carry a `phase`; anything else is returned
     * unchanged.
     */
    fun applyPhase(item: JsonElement, phase: String?): JsonElement =
        if (item is JsonObject) applyPhase(item, phase) else item

    /**
     * Add the [phase] marker to an assistant message item
     * (responses_phase.rs:44-56). No-ops (returning the same instance) when:
     * - [phase] is null (truncation / disabled switch path);
     * - the item already carries a non-null `phase` (existing markers win;
     *   JSON null counts as absent and gets overwritten);
     * - [phase] is [PHASE_FINAL_ANSWER] but the item's text content
     *   ([contentText], Rust-trimmed) is empty -- an empty message is never a
     *   final answer; `commentary` has no such guard.
     * Otherwise returns a new object with `phase` appended; the input is never
     * mutated.
     */
    fun applyPhase(item: JsonObject, phase: String?): JsonObject {
        if (phase == null) return item
        val existing = item["phase"]
        if (existing != null && existing !is JsonNull) return item
        if (phase == PHASE_FINAL_ANSWER && trimRustWhitespace(contentText(item["content"])).isEmpty()) {
            return item
        }
        val next = LinkedHashMap(item)
        next["phase"] = JsonPrimitive(phase)
        return JsonObject(next)
    }

    // ------------------------------------------------------------------
    // Rust-parity helpers (shared shape with ReasoningRules' private copies)
    // ------------------------------------------------------------------

    private fun stringValue(value: JsonElement?): String = when (value) {
        null, JsonNull -> ""
        is JsonPrimitive -> if (value.isString) value.content else value.toString()
        else -> value.toString()
    }

    /**
     * JS truthiness (protocol/mod.rs:97-105): JSON null is false; booleans are
     * themselves; numbers are nonzero (via `as_f64`); non-empty strings are
     * truthy ("false"/"0" included); any array/object is truthy.
     */
    private fun isTruthy(value: JsonElement): Boolean = when (value) {
        is JsonNull -> false
        is JsonObject, is JsonArray -> true
        is JsonPrimitive -> when {
            value.isString -> value.content.isNotEmpty()
            else -> value.booleanOrNull ?: (value.doubleOrNull?.let { it != 0.0 } ?: false)
        }
        else -> false
    }

    /**
     * Rust `str::eq_ignore_ascii_case`: fold only ASCII letters; Kotlin's
     * `equals(ignoreCase = true)` would also fold Unicode (i-dotless, long s),
     * which upstream does not do.
     */
    private fun equalsAsciiIgnoreCase(value: String, lowercaseAscii: String): Boolean {
        if (value.length != lowercaseAscii.length) return false
        for (i in value.indices) {
            val ch = value[i]
            val folded = if (ch in 'A'..'Z') ch + ('a' - 'A') else ch
            if (folded != lowercaseAscii[i]) return false
        }
        return true
    }

    /** Rust `char::is_whitespace` (Unicode White_Space property), explicit set. */
    private fun isRustWhitespace(ch: Char): Boolean = when (ch) {
        '\u0009', '\u000A', '\u000B', '\u000C', '\u000D', '\u0020', '\u0085', '\u00A0', '\u1680' -> true
        in '\u2000'..'\u200A' -> true
        '\u2028', '\u2029', '\u202F', '\u205F', '\u3000' -> true
        else -> false
    }

    /** Rust `str::trim()`: Java's `String.trim()` disagrees on NBSP, U+2007, U+202F, U+001C-1F. */
    private fun trimRustWhitespace(value: String): String {
        var start = 0
        var end = value.length
        while (start < end && isRustWhitespace(value[start])) start++
        while (end > start && isRustWhitespace(value[end - 1])) end--
        return if (start == 0 && end == value.length) value else value.substring(start, end)
    }
}
