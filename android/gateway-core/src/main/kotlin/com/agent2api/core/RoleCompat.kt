package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Developer-role compatibility: the pure rules behind the `developerRoleCompat`
 * switch, ported from upstream v3.7.6.
 *
 * Upstream sources:
 * - `api/role_compat.rs`: `GET/PUT /api/developer-role-compat`;
 *   state body is `{developerRoleCompat: bool}`, default enabled, PUT accepts
 *   only a JSON object carrying a literal boolean under that key and returns
 *   the new state.
 * - `core/upstream/payload.rs` `normalize_developer_role` (lines 528-575):
 *   before each outbound send, when the switch is enabled, rewrite every
 *   message in the top-level `messages` array whose `role` is `"developer"`
 *   (case-insensitive) to `role: "system"`. OpenAI's newer API uses
 *   `developer` for instruction messages, while some OpenAI-compatible
 *   upstreams (most notably pass-through custom providers) reject that role
 *   with HTTP 400. The rewrite is semantically lossless.
 * - `config/load.rs` (lines 195-203): only a literal JSON `false` disables the
 *   switch; a missing value or a non-boolean value falls back to enabled.
 * - `config/types.rs` `KEY_DEVELOPER_ROLE_COMPAT` = `"developerRoleCompat"`.
 *
 * Everything here is pure: no I/O, no Android dependencies, no logging. The
 * HTTP layer / settings store / forwarding layer should call these helpers
 * instead of re-implementing the rules. This file is not wired yet.
 */
object RoleCompat {

    /** Persisted config key / PUT body key and GET response key. */
    const val CONFIG_KEY: String = "developerRoleCompat"

    /** Switch defaults to enabled (upstream `unwrap_or(true)`). */
    const val DEFAULT_ENABLED: Boolean = true

    /** Role rewritten by the layer. */
    const val DEVELOPER_ROLE: String = "developer"

    /** Replacement role (equivalent to developer in OpenAI semantics). */
    const val SYSTEM_ROLE: String = "system"

    /**
     * Result of a successful role normalization: the rewritten full body plus
     * the number of rewritten messages (upstream returns `(Value, usize)` and
     * logs `changed` as the count of `developer -> system` rewrites).
     */
    data class NormalizeResult(val body: JsonObject, val changed: Int)

    /**
     * Why a PUT payload was rejected. Upstream answers HTTP 400 for all of
     * these; the HTTP layer maps each code to its own 400 message:
     * - [INVALID_JSON]: body is not valid JSON (`parse_body` failure);
     * - [BODY_NOT_OBJECT]: parsed body is not a JSON object;
     * - [MISSING_KEY]: object has no `developerRoleCompat` member;
     * - [NOT_BOOLEAN]: `developerRoleCompat` is not a literal boolean.
     */
    enum class PutError { INVALID_JSON, BODY_NOT_OBJECT, MISSING_KEY, NOT_BOOLEAN }

    /** Parsed PUT payload: either the new switch value or a validation error. */
    sealed class PutResult {
        data class Accepted(val enabled: Boolean) : PutResult()
        data class Rejected(val error: PutError) : PutResult()
    }

    /**
     * True when [role] is the `developer` role, compared ASCII
     * case-insensitively (upstream `role.eq_ignore_ascii_case("developer")`).
     * `null` (missing or non-string role) is not a developer role.
     */
    fun isDeveloperRole(role: String?): Boolean =
        role != null && role.equals(DEVELOPER_ROLE, ignoreCase = true)

    /**
     * Maps a developer role (any ASCII casing) to `system`; every other role
     * is returned unchanged, including its casing. Only use this for values
     * that are already known to be roles: unlike [normalize] it does not check
     * message shape or the switch state.
     */
    fun normalizedRole(role: String): String =
        if (isDeveloperRole(role)) SYSTEM_ROLE else role

    /**
     * Number of top-level `messages` entries whose `role` is a JSON string
     * equal to `developer` ignoring ASCII case. Missing/non-array `messages`,
     * non-object entries, and missing/non-string roles count as zero.
     * Independent of the switch state.
     */
    fun countDeveloperMessages(body: JsonObject): Int {
        val messages = body["messages"] as? JsonArray ?: return 0
        return messages.count { item ->
            val message = item as? JsonObject ?: return@count false
            isDeveloperRole(message.str("role"))
        }
    }

    /** True when [normalize] would rewrite at least one message. */
    fun needsNormalize(body: JsonObject, enabled: Boolean = DEFAULT_ENABLED): Boolean =
        enabled && countDeveloperMessages(body) > 0

    /**
     * Role normalization layer (equivalent of upstream `normalize_developer_role`).
     *
     * Returns `null` when nothing is rewritten, so callers can keep the
     * original body on the zero-copy/no-change path:
     * - the switch is disabled ([enabled] false);
     * - the body has no top-level `messages` array;
     * - no message has a string `role` equal to `developer` ignoring ASCII case
     *   (non-object messages and non-string roles are ignored).
     *
     * Otherwise returns the complete rewritten body and the rewrite count.
     * Only the `role` field of matching message objects is replaced with
     * `"system"` (in place, preserving key order); every other field, every
     * other message, and every top-level key keep their values and order.
     * Nested `messages`-like data (for example Responses `input` items) is not
     * touched. The input body is never mutated. The operation is idempotent:
     * normalizing [NormalizeResult.body] again returns `null`.
     */
    fun normalize(body: JsonObject, enabled: Boolean = DEFAULT_ENABLED): NormalizeResult? {
        if (!enabled) return null
        val messages = body["messages"] as? JsonArray ?: return null
        var changed = 0
        val rewritten = ArrayList<JsonElement>(messages.size)
        for (item in messages) {
            val message = item as? JsonObject
            if (message != null && isDeveloperRole(message.str("role"))) {
                // Rebuild only the matching message; keep its key order.
                val copy = LinkedHashMap<String, JsonElement>(message)
                copy["role"] = JsonPrimitive(SYSTEM_ROLE)
                rewritten.add(JsonObject(copy))
                changed += 1
            } else {
                rewritten.add(item)
            }
        }
        if (changed == 0) return null
        val next = LinkedHashMap<String, JsonElement>(body)
        next["messages"] = JsonArray(rewritten)
        return NormalizeResult(JsonObject(next), changed)
    }

    /**
     * Reads the switch from a stored config object with upstream
     * `load.rs` semantics: only a literal JSON boolean counts; a missing key,
     * a JSON null, a string such as `"false"`, a number, or any other type
     * falls back to [DEFAULT_ENABLED] (true). A literal `false` disables it.
     */
    fun enabledFromStoredConfig(raw: JsonObject): Boolean {
        val value = raw[CONFIG_KEY] as? JsonPrimitive ?: return DEFAULT_ENABLED
        if (value is JsonNull || value.isString) return DEFAULT_ENABLED
        return value.booleanOrNull ?: DEFAULT_ENABLED
    }

    /**
     * Response body shared by `GET` and `PUT /api/developer-role-compat`
     * (upstream `role_compat_json`): `{"developerRoleCompat": enabled}`.
     * The same value is exposed in the settings bootstrap and system info
     * payloads upstream.
     */
    fun stateJson(enabled: Boolean): JsonObject = buildJsonObject {
        put(CONFIG_KEY, enabled)
    }

    /**
     * Validates a parsed PUT body for `PUT /api/developer-role-compat`.
     *
     * Upstream order of checks:
     * 1. body must be a JSON object -> otherwise [PutError.BODY_NOT_OBJECT];
     * 2. `developerRoleCompat` must be present -> otherwise
     *    [PutError.MISSING_KEY];
     * 3. its value must be literal `true` or `false` -> otherwise
     *    [PutError.NOT_BOOLEAN]. Strings (`"true"`), numbers, null, arrays and
     *    objects are all rejected.
     *
     * Extra keys in the object are ignored. On acceptance the caller persists
     * [PutResult.Accepted.enabled] and responds with
     * `stateJson(enabled)`; upstream does not validate that the payload has
     * only this one key.
     */
    fun parsePutRequest(payload: JsonElement?): PutResult {
        val objectBody = payload as? JsonObject
            ?: return PutResult.Rejected(PutError.BODY_NOT_OBJECT)
        val value = objectBody[CONFIG_KEY]
            ?: return PutResult.Rejected(PutError.MISSING_KEY)
        val primitive = value as? JsonPrimitive
            ?: return PutResult.Rejected(PutError.NOT_BOOLEAN)
        if (primitive is JsonNull || primitive.isString) {
            return PutResult.Rejected(PutError.NOT_BOOLEAN)
        }
        val enabled = primitive.booleanOrNull
            ?: return PutResult.Rejected(PutError.NOT_BOOLEAN)
        return PutResult.Accepted(enabled)
    }

    /**
     * Text-level variant of [parsePutRequest] matching upstream `parse_body`:
     * the raw request body is trimmed; an empty/blank body is treated as an
     * empty JSON object (so it fails with [PutError.MISSING_KEY]); unparseable
     * text fails with [PutError.INVALID_JSON]; otherwise the parsed value is
     * validated exactly like [parsePutRequest].
     */
    fun parsePutText(raw: String): PutResult {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return PutResult.Rejected(PutError.MISSING_KEY)
        }
        val payload = runCatching { GatewayJson.parseToJsonElement(trimmed) }.getOrNull()
            ?: return PutResult.Rejected(PutError.INVALID_JSON)
        return parsePutRequest(payload)
    }
}
