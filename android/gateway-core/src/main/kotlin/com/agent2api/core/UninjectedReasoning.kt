package com.agent2api.core

import kotlinx.serialization.json.JsonObject

/**
 * Pure Kotlin counterpart of upstream v3.7.6
 * `server/core/upstream/payload.rs::normalize_uninjected_reasoning`.
 *
 * The upstream helper runs while the shared upstream body is assembled, right after
 * `apply_reasoning_outcome` and before the telemetry read of the outbound level. It only
 * cleans conflicting client parameters when the reasoning mapping did NOT inject an
 * override into the body:
 *
 * - `injected == true` (a `ReasoningPatch::Set` wrote a field, even an object-valued one)
 *   is left untouched, so injected values are never mistaken for client conflicts;
 * - `injected == false` covers unbound providers, level `off`/`none`, empty or unsupported
 *   mapping, and adapter `Skip { .. }`; conflicting `thinking.type` / `enable_thinking`
 *   switches and `reasoning_effort` / `reasoningEffort` / `reasoning.effort` values are
 *   dropped.
 *
 * The pure rule itself already lives in [ReasoningRules.normalizeConflictingThinkingEffort];
 * this object only adds the `injected` gate and the upstream log line
 * (`target = "[Upstream]"`, message `"provider=<id> model=<wire> <reason>"`).
 *
 * Contract:
 * - [normalize] returns `null` when injected or when there is no conflict (zero-copy path);
 * - [apply] returns the identical input instance when [normalize] returns `null`;
 * - message content, tool arguments, and encrypted reasoning payloads (for example
 *   `reasoning.encrypted_content`, `reasoning_content`, Anthropic `signature` blocks) are
 *   never rewritten: only conflicting effort keys are removed and cleaned `reasoning` /
 *   `extra_body` shells are dropped.
 */
object UninjectedReasoning {

    /** Upstream verbose log target for payload adjustments. */
    const val LOG_TARGET: String = "[Upstream]"

    /**
     * Result of a conflicted, uninjected normalization.
     *
     * @property value cleaned request body (the input object is not mutated)
     * @property reason upstream reason text from [ReasoningRules]
     * @property logTarget upstream log target, always [LOG_TARGET]
     * @property logMessage upstream log message `"provider=<providerId> model=<wireModel> <reason>"`
     */
    data class Normalized(
        val value: JsonObject,
        val reason: String,
        val logTarget: String,
        val logMessage: String,
    )

    /**
     * Mirrors `normalize_uninjected_reasoning`:
     * skips when `reasoningInjected` is true; otherwise delegates to
     * [ReasoningRules.normalizeConflictingThinkingEffort] and attaches the log line.
     *
     * @param body outbound Chat-shaped body (before protocol translation)
     * @param providerId provider id used in the log line
     * @param wireModel resolved upstream model name used in the log line
     * @param reasoningInjected whether a reasoning mapping wrote an override into [body];
     *   Android has no per-provider reasoning injection yet, so call sites pass `false`
     */
    fun normalize(
        body: JsonObject,
        providerId: String,
        wireModel: String,
        reasoningInjected: Boolean = false,
    ): Normalized? {
        if (reasoningInjected) return null
        val normalized = ReasoningRules.normalizeConflictingThinkingEffort(body) ?: return null
        return Normalized(
            value = normalized.value,
            reason = normalized.reason,
            logTarget = LOG_TARGET,
            logMessage = "provider=$providerId model=$wireModel ${normalized.reason}",
        )
    }

    /**
     * Convenience for call sites: returns the cleaned body, or the same [body] instance when
     * nothing needs normalization.
     */
    fun apply(
        body: JsonObject,
        providerId: String,
        wireModel: String,
        reasoningInjected: Boolean = false,
    ): JsonObject = normalize(body, providerId, wireModel, reasoningInjected)?.value ?: body
}
