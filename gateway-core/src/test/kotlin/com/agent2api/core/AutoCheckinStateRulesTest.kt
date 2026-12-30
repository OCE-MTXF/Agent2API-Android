package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [AutoCheckinStateRules] (autoCheckin persisted state codec).
 *
 * Mirrors upstream `core/checkin_schedules.rs` read/write side plus
 * `auto_checkin.rs` master switch / shallow `write_state` semantics.
 */
class AutoCheckinStateRulesTest {

    private val known = listOf("qoder", "qoder-intl", "codearts")
    private val daily = listOf("qoder", "codearts")

    private fun autoCheckin(vararg pairs: Pair<String, JsonElement>): JsonObject =
        JsonObject(mapOf(*pairs))

    // -- master switch -------------------------------------------------------

    @Test
    fun masterSwitchIsStrictJsonTrue() {
        assertFalse(autoCheckinMasterEnabled(JsonObject(emptyMap())))
        assertTrue(autoCheckinMasterEnabled(autoCheckin("enabled" to JsonPrimitive(true))))
        assertFalse(autoCheckinMasterEnabled(autoCheckin("enabled" to JsonPrimitive(false))))
        assertFalse(autoCheckinMasterEnabled(autoCheckin("enabled" to JsonPrimitive("true"))))
        assertFalse(autoCheckinMasterEnabled(autoCheckin("enabled" to JsonPrimitive(1))))
        assertFalse(autoCheckinMasterEnabled(autoCheckin("enabled" to JsonNull)))
        assertFalse(autoCheckinMasterEnabled(autoCheckin("enabled" to JsonObject(emptyMap()))))
    }

    @Test
    fun objectCoercionToleratesMissingAndScalarValues() {
        assertEquals(JsonObject(emptyMap()), autoCheckinObject(null))
        assertEquals(JsonObject(emptyMap()), autoCheckinObject(JsonPrimitive("x")))
        assertEquals(JsonObject(emptyMap()), autoCheckinObject(JsonArray(emptyList())))
        assertFalse(autoCheckinSchedulesFrom(autoCheckinObject(JsonPrimitive(1)), known, daily).isEmpty())
    }

    // -- read side: legacy fallback -----------------------------------------

    @Test
    fun missingSchedulesSynthesizesSingleLegacyDefault() {
        val legacy = autoCheckin(
            "enabled" to JsonPrimitive(true),
            "time" to JsonPrimitive("08:30"),
            "providers" to buildJsonArray { add(JsonPrimitive("codearts")) },
            "providerTimes" to buildJsonObject { put("qoder", "10:01") },
            "retryGapMinutes" to JsonPrimitive(0),
            "retryLimit" to JsonPrimitive(0),
        )

        val schedules = autoCheckinSchedulesFrom(legacy, known, daily)

        assertEquals(1, schedules.size)
        val schedule = schedules.single()
        assertEquals(CHECKIN_SCHEDULES_DEFAULT_SCHEDULE_ID, schedule.id)
        assertEquals("", schedule.label)
        assertTrue(schedule.enabled)
        assertEquals("08:30", schedule.time)
        assertEquals("08:39", schedule.timeEnd)
        assertEquals(listOf("codearts"), schedule.providers)
        assertEquals(mapOf("qoder" to "10:01"), schedule.providerTimes)
        assertEquals(0L, schedule.retryGapMinutes)
        assertEquals(0L, schedule.retryLimit)
        assertEquals(CHECKIN_SCHEDULES_DEFAULT_RETRY_TIME, schedule.retryTime)
        assertNull(schedule.lastFiredDate)
        assertNull(schedule.lastResult)
    }

    @Test
    fun emptyConfigGivesDisabledLegacyDefault() {
        val schedule = autoCheckinSchedulesFrom(JsonObject(emptyMap()), known, daily).single()

        assertEquals(CHECKIN_SCHEDULES_DEFAULT_SCHEDULE_ID, schedule.id)
        assertFalse(schedule.enabled)
        assertEquals(CHECKIN_SCHEDULES_DEFAULT_TIME, schedule.time)
        assertEquals(checkinDefaultTimeEnd(CHECKIN_SCHEDULES_DEFAULT_TIME), schedule.timeEnd)
        // defaultDaily is normalized like upstream: qoder-intl is auto-inserted after qoder.
        assertEquals(listOf("qoder", "qoder-intl", "codearts"), schedule.providers)
        assertEquals(10L, schedule.retryGapMinutes)
        assertEquals(3L, schedule.retryLimit)
        assertEquals(AccountPlan(), schedule.accountPlan)
    }

    // -- read side: schedules key wins --------------------------------------

    @Test
    fun emptySchedulesArrayWinsOverLegacyFields() {
        val raw = autoCheckin(
            "enabled" to JsonPrimitive(true),
            "time" to JsonPrimitive("08:00"),
            "schedules" to JsonArray(emptyList()),
        )

        val state = autoCheckinStateFrom(raw, known, daily)

        assertTrue(state.masterEnabled)
        assertTrue(state.schedules.isEmpty())
    }

    @Test
    fun nonArraySchedulesFallsBackToLegacy() {
        val raw = autoCheckin(
            "time" to JsonPrimitive("07:05"),
            "schedules" to JsonPrimitive("broken"),
        )

        val schedule = autoCheckinStateFrom(raw, known, daily).schedules.single()

        assertEquals(CHECKIN_SCHEDULES_DEFAULT_SCHEDULE_ID, schedule.id)
        assertEquals("07:05", schedule.time)
        assertEquals("07:14", schedule.timeEnd)
    }

    @Test
    fun malformedLegacyFieldsFallBackToDefaults() {
        val raw = autoCheckin(
            "enabled" to JsonPrimitive("yes"),
            "time" to JsonPrimitive("99:99"),
            "timeEnd" to JsonPrimitive("garbage"),
            "providers" to JsonPrimitive("nope"),
            "providerTimes" to buildJsonObject { put("qoder", 10) },
            "retryTime" to JsonPrimitive("bad"),
            "retryGapMinutes" to JsonPrimitive("5"),
            "retryLimit" to JsonPrimitive(-3),
            "lastFiredDate" to JsonPrimitive(5),
            "lastFiredProviders" to JsonArray(emptyList()),
            "lastRetriedProviders" to JsonNull,
            "accountPlan" to JsonPrimitive("oops"),
            "lastResult" to JsonArray(emptyList()),
        )

        val schedule = autoCheckinStateFrom(raw, known, daily).schedules.single()

        assertFalse(schedule.enabled)
        assertEquals("00:01", schedule.time)
        assertEquals("00:10", schedule.timeEnd)
        assertEquals(listOf("qoder", "qoder-intl", "codearts"), schedule.providers)
        // Upstream `normalize_overrides_with`: a non-string value is kept as ""
        // (the same marker as an explicit blank override), not dropped.
        assertEquals(mapOf("qoder" to ""), schedule.providerTimes)
        assertEquals(CHECKIN_SCHEDULES_DEFAULT_RETRY_TIME, schedule.retryTime)
        assertEquals(10L, schedule.retryGapMinutes)
        assertEquals(0L, schedule.retryLimit)
        assertNull(schedule.lastFiredDate)
        assertTrue(schedule.lastFiredProviders.isEmpty())
        assertTrue(schedule.lastRetriedProviders.isEmpty())
        assertEquals(AccountPlan(), schedule.accountPlan)
        assertNull(schedule.lastResult)
    }

    // -- write side: upstream `to_value` shape ------------------------------

    @Test
    fun encodeWritesUpstreamToValueShape() {
        val json = autoCheckinEncodeSchedule(richSchedule())

        assertEquals(
            setOf(
                "id", "label", "enabled", "time", "timeEnd", "accountPlan", "providers",
                "providerTimes", "retryTime", "retryGapMinutes", "retryLimit",
                "lastFiredDate", "lastFiredProviders", "lastRetriedProviders", "lastResult",
            ),
            json.keys,
        )
        assertEquals("morning", primitive(json, "id"))
        assertEquals("早间", primitive(json, "label"))
        assertEquals(true, (json["enabled"] as JsonPrimitive).booleanOrNull)
        assertEquals("09:00", primitive(json, "time"))
        assertEquals("09:20", primitive(json, "timeEnd"))
        assertEquals("10:30", primitive(json, "retryTime"))
        assertEquals(15L, (json["retryGapMinutes"] as JsonPrimitive).content.toLong())
        assertEquals(5L, (json["retryLimit"] as JsonPrimitive).content.toLong())
        assertEquals("2026-12-29", primitive(json, "lastFiredDate"))
        assertEquals(
            buildJsonArray {
                add(JsonPrimitive("qoder"))
                add(JsonPrimitive("qoder-intl"))
                add(JsonPrimitive("codearts"))
            },
            json["providers"],
        )
        assertEquals(buildJsonObject { put("qoder", "10:01") }, json["providerTimes"])
        assertEquals(buildJsonObject { put("qoder", "2026-12-29") }, json["lastFiredProviders"])
        assertEquals(buildJsonObject { put("codearts", "2026-12-28") }, json["lastRetriedProviders"])
        assertTrue(json["accountPlan"] is JsonObject)
        assertTrue(json["lastResult"] is JsonObject)
    }

    @Test
    fun encodeWritesNullOptionalsAsJsonNull() {
        val json = autoCheckinEncodeSchedule(CheckinSchedule())

        assertEquals(JsonNull, json["lastFiredDate"])
        assertEquals(JsonNull, json["lastResult"])
        assertEquals(JsonArray(emptyList()), json["providers"])
        assertEquals(JsonObject(emptyMap()), json["providerTimes"])
    }

    // -- round trip ----------------------------------------------------------

    @Test
    fun encodingRoundTripsThroughReadNormalization() {
        val schedules = listOf(richSchedule(), stableMinimalSchedule())

        val encoded = autoCheckinEncodeSchedules(schedules)
        val decoded = autoCheckinSchedulesFrom(autoCheckin("schedules" to encoded), known, daily)

        assertEquals(schedules, decoded)
        // Dedupe / retry state must survive a restart (upstream entry-level fields).
        assertEquals("2026-12-29", decoded[0].lastFiredDate)
        assertEquals(mapOf("qoder" to "2026-12-29"), decoded[0].lastFiredProviders)
        assertEquals("qoder", decoded[0].accountPlan.accounts.getValue("acc-1").provider)
        assertEquals(1100L, decoded[0].accountPlan.accounts.getValue("acc-1").attemptedAt)
        assertEquals(listOf(1000L, 5000L), decoded[0].accountPlan.windows.getValue("qoder"))
        assertTrue(decoded[0].lastResult != null)
    }

    @Test
    fun emptyScheduleListEncodesAsEmptyArrayAndStaysEmpty() {
        val encoded = autoCheckinEncodeSchedules(emptyList())

        assertTrue(encoded.isEmpty())
        assertTrue(autoCheckinSchedulesFrom(autoCheckin("schedules" to encoded), known, daily).isEmpty())
    }

    // -- shallow updates -----------------------------------------------------

    @Test
    fun patchMergesShallowlyAndPreservesUnknownKeys() {
        val current = buildJsonObject {
            put("enabled", true)
            put("custom", "keep")
            put("lastResult", buildJsonObject { put("succeeded", 1) })
        }
        val patched = autoCheckinPatchState(
            current,
            buildJsonObject {
                put("enabled", false)
                put("lastResult", buildJsonObject { put("succeeded", 2) })
            },
        )

        assertEquals("keep", primitive(patched, "custom"))
        assertEquals(false, (patched["enabled"] as JsonPrimitive).booleanOrNull)
        val result = patched["lastResult"] as JsonObject
        assertEquals(2, (result["succeeded"] as JsonPrimitive).int)
        // Nested object was replaced wholesale, not deep-merged.
        assertEquals(setOf("succeeded"), result.keys)
    }

    @Test
    fun withSchedulesReplacesOnlySchedulesKey() {
        val current = buildJsonObject {
            put("enabled", true)
            put("futureKey", "x")
            put("schedules", JsonArray(emptyList()))
        }

        val replaced = autoCheckinWithSchedules(
            current,
            listOf(CheckinSchedule(id = "s1", providers = listOf("codearts"))),
        )

        assertEquals("x", primitive(replaced, "futureKey"))
        assertEquals(true, (replaced["enabled"] as JsonPrimitive).booleanOrNull)
        val schedules = replaced["schedules"] as JsonArray
        assertEquals(1, schedules.size)
        assertEquals("s1", primitive(schedules[0] as JsonObject, "id"))

        // A subsequent read sees the encoded entry, not the legacy fallback.
        assertEquals("s1", autoCheckinSchedulesFrom(replaced, known, daily).single().id)
    }

    // -- helpers -------------------------------------------------------------

    private fun richSchedule(): CheckinSchedule = CheckinSchedule(
        id = "morning",
        label = "早间",
        enabled = true,
        time = "09:00",
        timeEnd = "09:20",
        providers = listOf("qoder", "qoder-intl", "codearts"),
        providerTimes = mapOf("qoder" to "10:01"),
        retryTime = "10:30",
        retryGapMinutes = 15L,
        retryLimit = 5L,
        lastFiredDate = "2026-12-29",
        lastFiredProviders = mapOf("qoder" to "2026-12-29"),
        lastRetriedProviders = mapOf("codearts" to "2026-12-28"),
        accountPlan = AccountPlan(
            date = "2026-12-29",
            accounts = mapOf(
                "acc-1" to PlannedAccount(
                    provider = "qoder",
                    at = 1000L,
                    attemptedAt = 1100L,
                    completedAt = 1200L,
                ),
                "acc-2" to PlannedAccount(provider = "codearts", at = 2000L),
            ),
            windows = mapOf("qoder" to listOf(1000L, 5000L)),
        ),
        lastResult = buildJsonObject {
            put("date", "2026-12-29")
            put("succeeded", 1)
        },
    )

    private fun stableMinimalSchedule(): CheckinSchedule = CheckinSchedule(
        id = "default",
        providers = listOf("codearts"),
    )

    private fun primitive(obj: JsonObject, key: String): String =
        (obj[key] as JsonPrimitive).content
}
