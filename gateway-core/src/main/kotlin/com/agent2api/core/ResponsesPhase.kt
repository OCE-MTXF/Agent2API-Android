package com.agent2api.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Pure port of the two upstream v3.7.6 modules that sit at the Responses boundary:
 *
 * 1. `core/protocol/responses_phase.rs` (57 lines) -- phase / incomplete / success
 *    decision helpers. Those rules are already ported faithfully (with Rust-parity
 *    trimming, ASCII-only case folding and JS truthiness) in [ReasoningCollapse]
 *    (`a6095-reasoning`). To keep a single source of truth this object does NOT
 *    duplicate them: every phase helper here is a thin, upstream-named delegate.
 *    Callers that want the async/HTTP switch endpoint or the Codex gate keep using
 *    [ReasoningCollapse] directly.
 *
 * 2. `core/upstream/responses_translate.rs` (92 lines) -- `ResponsesToChatStream`,
 *    the adapter that reuses the Responses->Chat protocol converter (`machine`)
 *    for an upstream Responses stream while guaranteeing "disconnect before the
 *    terminal state is never folded into a successful completion". Rust
 *    implements it as a `Stream` holding `pending: VecDeque<Bytes>`, `ended: bool`
 *    and the `ChatFromResponsesStream` machine; only the *decision* part is pure
 *    (the byte/source side is I/O). It is ported here as [ResponsesMachine] +
 *    [ResponsesToChatPolicy] + [TranslatePoll], mirroring `poll_next` line by
 *    line:
 *      - pending frames are always delivered before the source is touched again;
 *      - `end` flushes `machine.finish()` frames into pending, then the stream ends;
 *      - a source error ends the stream immediately and NEVER calls `machine.finish()`
 *        (that is the whole point: a truncated stream must not look complete);
 *      - once the machine reports finished (terminal frame emitted), remaining
 *        pending frames drain, then the stream ends without pulling the source;
 *      - capture of raw bytes (`TrafficCapture.push`) is I/O and stays outside.
 *
 * Integration anchors for the real Kotlin wiring (other owners):
 * - `ChatFromResponsesStream` (port of `responses_outbound/stream.rs`): wrap it in
 *   a [ResponsesMachine] adapter (`new_strict(model)`; `push(&[u8]) -> List<ByteArray>`,
 *   `is_finished() -> Boolean`, `finish() -> List<ByteArray>`), then drive the
 *   translated source through [ResponsesToChatPolicy] exactly as `poll_next` does.
 * - Phase helpers are called from the Chat->Responses paths: non-stream
 *   `responses_from_chat` ([incompleteReason], [messagePhase], [responseIsSuccessful],
 *   [apply]), streaming finish / collector aggregation, and `apply` at every
 *   `close_text` / output-item build when the reasoning-collapse switch is on.
 */
object ResponsesPhase {

    // ------------------------------------------------------------------
    // Phase decision facade (delegates to ReasoningCollapse; single source of truth)
    // ------------------------------------------------------------------

    /** In-band error marker field on chat objects (`protocol/mod.rs:368`). */
    val FIELD_IS_ERROR: String get() = ReasoningCollapse.FIELD_IS_ERROR

    /** Output-budget-exhausted finish spellings (`continuation.rs:89-98`). */
    val LENGTH_FINISH_ALIASES: List<String> get() = ReasoningCollapse.LENGTH_FINISH_ALIASES

    /** `phase` marker: process commentary written before tool calls. */
    val PHASE_COMMENTARY: String get() = ReasoningCollapse.PHASE_COMMENTARY

    /** `phase` marker: final answer; the Codex client collapses the turn on this. */
    val PHASE_FINAL_ANSWER: String get() = ReasoningCollapse.PHASE_FINAL_ANSWER

    /** `incomplete_details.reason` for the output-budget-exhausted family. */
    val INCOMPLETE_MAX_OUTPUT_TOKENS: String get() = ReasoningCollapse.INCOMPLETE_MAX_OUTPUT_TOKENS

    /** `incomplete_details.reason` for content filtering. */
    val INCOMPLETE_CONTENT_FILTER: String get() = ReasoningCollapse.INCOMPLETE_CONTENT_FILTER

    /**
     * Whether `finish` is a "length" finish (`continuation.rs:184-188`):
     * ASCII case-insensitive, untrimmed.
     */
    fun isLengthFinish(finish: String): Boolean = ReasoningCollapse.isLengthFinish(finish)

    /**
     * `responses_phase.rs:3-14`: `finish_reason` -> `incomplete_details.reason`.
     * Trims first; length aliases plus `max_length` -> `max_output_tokens`;
     * `content_filter` -> `content_filter`; everything else (incl. null/blank) -> null.
     */
    fun incompleteReason(finish: String?): String? = ReasoningCollapse.incompleteReason(finish)

    /**
     * `responses_phase.rs:16-34`: phase marker for a completed assistant message.
     * `!completed` or null finish -> null; `stop` -> `commentary` with tool calls
     * else `final_answer`; `tool_calls` / `function_call` with tool calls ->
     * `commentary`; anything else -> null.
     */
    fun messagePhase(finish: String?, hasToolCalls: Boolean, completed: Boolean): String? =
        ReasoningCollapse.messagePhase(finish, hasToolCalls, completed)

    /**
     * `responses_phase.rs:36-42`: no truthy `error`, no truthy [FIELD_IS_ERROR],
     * and `status` absent, JSON null, or exactly the string `"completed"`.
     */
    fun responseIsSuccessful(body: JsonObject): Boolean = ReasoningCollapse.responseIsSuccessful(body)

    /**
     * Rust `&Value` form of [responseIsSuccessful]. For a non-object JSON value
     * both `body.get("error")` and `body.get("status")` are absent upstream, so
     * the value counts as successful. Null (missing chunk) also counts as
     * successful, matching `Value::Null.get(..) == None`.
     */
    fun responseIsSuccessful(body: JsonElement?): Boolean = when (body) {
        null -> true
        is JsonObject -> ReasoningCollapse.responseIsSuccessful(body)
        else -> true
    }

    /** Plain text of a `content` value (`protocol/mod.rs:136-156`); see [ReasoningCollapse.contentText]. */
    fun contentText(content: JsonElement?): String = ReasoningCollapse.contentText(content)

    /**
     * `responses_phase.rs:44-56`: pure, non-mutating `apply`. Returns the same
     * instance when nothing changes. See [ReasoningCollapse.applyPhase].
     */
    fun apply(item: JsonObject, phase: String?): JsonObject = ReasoningCollapse.applyPhase(item, phase)

    /** Rust `&mut Value` form of [apply]: non-object items are returned unchanged. */
    fun apply(item: JsonElement, phase: String?): JsonElement = ReasoningCollapse.applyPhase(item, phase)

    // ------------------------------------------------------------------
    // responses_translate.rs pure decision port
    // ------------------------------------------------------------------

    /**
     * The `ChatFromResponsesStream` surface the translate wrapper actually uses
     * (`responses_outbound/stream.rs`: `push`, `is_finished`, `finish`). Pure:
     * no byte-stream or capture dependency. [F] is the translated frame type
     * (`List<ByteArray>` in production, `String` in tests).
     */
    interface ResponsesMachine<F> {
        /** Feed one upstream byte chunk; returns the chat frames it produced. */
        fun push(chunk: String): List<F>

        /** Whether the terminal frame has been emitted (`machine.is_finished()`). */
        fun isFinished(): Boolean

        /** Flush machine state at upstream end (only on a clean end, never on error). */
        fun finish(): List<F>
    }

    /**
     * Decision returned by [ResponsesToChatPolicy.poll], mirroring the branches of
     * `poll_next`:
     * - [Frame]  -- `pending.pop_front()` yielded a frame (return it downstream);
     * - [PullSource] -- pending empty and not ended: poll the upstream source next
     *   and report the outcome through `onSourceBytes` / `onSourceError` / `onSourceEnd`;
     * - [Errored] -- a source error surfaced (the stream item is the error itself);
     * - [Done] -- pending empty and ended: `Poll::Ready(None)`.
     */
    sealed interface TranslatePoll<out F> {
        data class Frame<T>(val frame: T) : TranslatePoll<T>
        data object PullSource : TranslatePoll<Nothing>
        data class Errored(val error: Any?) : TranslatePoll<Nothing>
        data object Done : TranslatePoll<Nothing>
    }

    /**
     * Pure state machine of `ResponsesToChatStream::poll_next` (responses_translate.rs:62-91).
     *
     * State: `pending` (VecDeque) and `ended` (bool), plus the [machine]. The
     * driver loop is:
     *
     * ```
     * loop {
     *     when (val poll = policy.poll()) {
     *         is Frame -> emit(poll.frame)
     *         is Errored -> emitError(poll.error); // then Done
     *         Done -> break
     *         PullSource -> when (source.next()) {   // I/O stays with the caller
     *             Bytes -> policy.onSourceBytes(bytes)
     *             Error -> policy.onSourceError(error)
     *             End -> policy.onSourceEnd()
     *         }
     *     }
     * }
     * ```
     *
     * Terminal frames from one push are queued before `ended` takes effect, so
     * they are still delivered; only afterwards does [TranslatePoll.Done] appear.
     */
    class ResponsesToChatPolicy<F>(private val machine: ResponsesMachine<F>) {
        private val pending = ArrayDeque<F>()
        private var ended = false
        private var pendingError: Any? = null
        private var errorQueued = false

        /** Whether the source is closed (clean end, error, or machine finished). */
        val isEnded: Boolean get() = ended

        /**
         * Next decision. Mirrors `poll_next`'s loop: pending first, then `ended`
         * (which yields the queued error once, then [TranslatePoll.Done]).
         */
        fun poll(): TranslatePoll<F> {
            val frame = pending.removeFirstOrNull()
            if (frame != null) return TranslatePoll.Frame(frame)
            if (errorQueued) {
                errorQueued = false
                return TranslatePoll.Errored(pendingError)
            }
            if (ended) return TranslatePoll.Done
            return TranslatePoll.PullSource
        }

        /**
         * Source yielded bytes (`Poll::Ready(Some(Ok(bytes)))`): `machine.push`
         * frames are queued and `ended` becomes `machine.is_finished()`.
         * Ignored once ended (upstream never polls the source after end).
         */
        fun onSourceBytes(bytes: String) {
            if (ended) return
            pending.addAll(machine.push(bytes))
            ended = machine.isFinished()
        }

        /**
         * Source failed (`Poll::Ready(Some(Err(error)))`): ends the stream and
         * surfaces [error] downstream. `machine.finish()` is deliberately NOT
         * called, so buffered partial output is dropped and a pre-terminal
         * disconnect can never be folded into a successful completion.
         * Ignored once ended.
         */
        fun onSourceError(error: Any?) {
            if (ended) return
            ended = true
            pendingError = error
            errorQueued = true
        }

        /**
         * Source ended cleanly (`Poll::Ready(None)`): ends the stream and queues
         * `machine.finish()` frames, which drain before [TranslatePoll.Done].
         * Ignored once ended.
         */
        fun onSourceEnd() {
            if (ended) return
            ended = true
            pending.addAll(machine.finish())
        }
    }
}
