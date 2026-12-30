package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Pure codec for the persisted `autoCheckin` state object.
 *
 * Upstream sources:
 * - `server/core/auto_checkin.rs:325` — `CONFIG_KEY = "autoCheckin"`;
 *   `:459-499` — `raw_object` / `master_enabled` / `write_state` (shallow merge);
 * - `server/core/checkin_schedules.rs:95-123` — read side: the `schedules` key
 *   existing (even as `[]`) wins over the legacy top-level fields;
 * - `server/core/checkin_schedules.rs:214-235` — `legacy_schedule_of_with`, which
 *   synthesizes the single `default` entry from the legacy fields when
 *   `schedules` is missing;
 * - `server/core/checkin_schedules.rs:269-288` — `to_value`, the exact shape
 *   written back per schedule (entry-level `lastFiredDate` / `lastResult` must
 *   survive a restart so dedupe and retry state are not lost).
 *
 * Everything here is pure: no I/O, no clock, no Android imports. The service
 * layer owns the `GatewayStorage` transaction and the mutex that serializes
 * read-modify-write across scheduler, UI and manual runs.
 */

/** Key of the `autoCheckin` object inside the settings KV (upstream `CONFIG_KEY`). */
const val AUTO_CHECKIN_STATE_KEY: String = "autoCheckin"

/** Decoded view of the persisted `autoCheckin` object. */
data class AutoCheckinStoredState(
    /** Upstream `auto_checkin::master_enabled`: strict JSON `true`, anything else is off. */
    val masterEnabled: Boolean,
    /** Upstream `checkin_schedules::list`: never empty for a missing/legacy config. */
    val schedules: List<CheckinSchedule>,
)

/**
 * Coerces a raw settings value into the `autoCheckin` object: non-object / missing
 * becomes `{}` (upstream `raw_object`).
 */
fun autoCheckinObject(raw: JsonElement?): JsonObject = raw as? JsonObject ?: JsonObject(emptyMap())

/**
 * Upstream `auto_checkin::master_enabled`: `autoCheckin.enabled === true`.
 * A JSON string `"true"` or a number is not a boolean and therefore off.
 */
fun autoCheckinMasterEnabled(autoCheckin: JsonObject): Boolean {
    val primitive = autoCheckin["enabled"] as? JsonPrimitive ?: return false
    if (primitive.isString) return false
    return primitive.booleanOrNull == true
}

/**
 * Upstream `checkin_schedules::list`:
 * - `schedules` is a JSON array (including `[]`): the stored entries win;
 *   each entry is read with [normalizeCheckinSchedule];
 * - `schedules` is missing or not an array: synthesize exactly one `default`
 *   entry from the legacy top-level fields ([legacyAutoCheckinSchedule]).
 *
 * A truly missing config therefore yields one disabled `default` schedule, not
 * an empty list — matching upstream's legacy fallback.
 */
fun autoCheckinSchedulesFrom(
    autoCheckin: JsonObject,
    known: List<String>,
    defaultDaily: List<String> = emptyList(),
    isPreservedUnloadedTarget: (String) -> Boolean = { false },
): List<CheckinSchedule> {
    val stored = autoCheckin["schedules"]
    if (stored is JsonArray) {
        if (stored.isEmpty()) return emptyList()
        return stored.map { raw ->
            normalizeCheckinSchedule(raw, known, defaultDaily, isPreservedUnloadedTarget)
        }
    }
    return listOf(legacyAutoCheckinSchedule(autoCheckin, known, defaultDaily, isPreservedUnloadedTarget))
}

/** Convenience wrapper for the two values the runtime reads from the object. */
fun autoCheckinStateFrom(
    raw: JsonElement?,
    known: List<String>,
    defaultDaily: List<String> = emptyList(),
    isPreservedUnloadedTarget: (String) -> Boolean = { false },
): AutoCheckinStoredState {
    val autoCheckin = autoCheckinObject(raw)
    return AutoCheckinStoredState(
        masterEnabled = autoCheckinMasterEnabled(autoCheckin),
        schedules = autoCheckinSchedulesFrom(autoCheckin, known, defaultDaily, isPreservedUnloadedTarget),
    )
}

/**
 * Upstream `checkin_schedules::legacy_schedule_of_with`: copies only the legacy
 * field whitelist into a synthetic `default` entry (`label` is not copied;
 * unknown top-level keys are ignored). `id` is forced to `default`.
 */
private fun legacyAutoCheckinSchedule(
    raw: JsonObject,
    known: List<String>,
    defaultDaily: List<String>,
    isPreservedUnloadedTarget: (String) -> Boolean,
): CheckinSchedule {
    val legacy = buildJsonObject {
        put("id", CHECKIN_SCHEDULES_DEFAULT_SCHEDULE_ID)
        put("enabled", raw["enabled"] ?: JsonNull)
        put("time", raw["time"] ?: JsonNull)
        put("timeEnd", raw["timeEnd"] ?: JsonNull)
        put("accountPlan", raw["accountPlan"] ?: JsonNull)
        put("providers", raw["providers"] ?: JsonNull)
        put("providerTimes", raw["providerTimes"] ?: JsonNull)
        put("retryTime", raw["retryTime"] ?: JsonNull)
        put("retryGapMinutes", raw["retryGapMinutes"] ?: JsonNull)
        put("retryLimit", raw["retryLimit"] ?: JsonNull)
        put("lastFiredDate", raw["lastFiredDate"] ?: JsonNull)
        put("lastFiredProviders", raw["lastFiredProviders"] ?: JsonNull)
        put("lastRetriedProviders", raw["lastRetriedProviders"] ?: JsonNull)
        put("lastResult", raw["lastResult"] ?: JsonNull)
    }
    return normalizeCheckinSchedule(legacy, known, defaultDaily, isPreservedUnloadedTarget)
}

/**
 * Upstream `checkin_schedules::to_value`: the exact persisted shape of one
 * schedule, including the entry-level dedupe state and `lastResult`.
 * Missing optionals are written as JSON `null` (serde `Option`).
 */
fun autoCheckinEncodeSchedule(schedule: CheckinSchedule): JsonObject = buildJsonObject {
    put("id", schedule.id)
    put("label", schedule.label)
    put("enabled", schedule.enabled)
    put("time", schedule.time)
    put("timeEnd", schedule.timeEnd)
    put("accountPlan", accountPlanToJson(schedule.accountPlan))
    put("providers", buildJsonArray { schedule.providers.forEach { add(JsonPrimitive(it)) } })
    put("providerTimes", encodeStringMap(schedule.providerTimes))
    put("retryTime", schedule.retryTime)
    put("retryGapMinutes", schedule.retryGapMinutes)
    put("retryLimit", schedule.retryLimit)
    put("lastFiredDate", schedule.lastFiredDate?.let { JsonPrimitive(it) } ?: JsonNull)
    put("lastFiredProviders", encodeStringMap(schedule.lastFiredProviders))
    put("lastRetriedProviders", encodeStringMap(schedule.lastRetriedProviders))
    put("lastResult", schedule.lastResult ?: JsonNull)
}

/** Encodes the full `schedules` array (empty list stays an empty array, never `null`). */
fun autoCheckinEncodeSchedules(schedules: List<CheckinSchedule>): JsonArray =
    JsonArray(schedules.map(::autoCheckinEncodeSchedule))

/**
 * Upstream `auto_checkin::write_state`: shallow merge of `patch` into the
 * current object (`{...current, ...patch}`), preserving unrelated keys.
 * Nested objects are replaced wholesale, not deep-merged.
 */
fun autoCheckinPatchState(current: JsonObject, patch: JsonObject): JsonObject =
    JsonObject(current + patch)

/** Replaces only `schedules`, preserving `enabled`, `lastResult` and unknown keys. */
fun autoCheckinWithSchedules(current: JsonObject, schedules: List<CheckinSchedule>): JsonObject =
    autoCheckinPatchState(
        current,
        buildJsonObject { put("schedules", autoCheckinEncodeSchedules(schedules)) },
    )

private fun encodeStringMap(map: Map<String, String>): JsonObject = buildJsonObject {
    for ((key, value) in map) put(key, value)
}
