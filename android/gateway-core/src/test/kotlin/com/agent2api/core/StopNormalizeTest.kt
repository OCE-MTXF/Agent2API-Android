package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Upstream v3.7.6 `stop_normalize.rs` behavior port. */
class StopNormalizeTest {

    @Test
    fun singleNonEmptyStringWrapsIntoArrayAndIsIdempotent() {
        val raw = buildJsonObject {
            put("model", "kimi-k3.2-flash")
            put("stop", "\n\n")
            put("messages", JsonArray(emptyList()))
        }

        val normalized = StopNormalize.normalize(raw)

        assertEquals(JsonArray(listOf(JsonPrimitive("\n\n"))), normalized!!["stop"])
        assertEquals(raw["model"], normalized["model"])
        assertNull(StopNormalize.normalize(normalized))
        assertTrue(StopNormalize.needsNormalize(raw))
        assertFalse(StopNormalize.needsNormalize(normalized))
    }

    @Test
    fun whitespaceOnlyStopStringIsPreservedNotTrimmed() {
        val body = buildJsonObject { put("stop", "   ") }

        val normalized = StopNormalize.normalize(body)!!

        assertEquals(JsonArray(listOf(JsonPrimitive("   "))), normalized["stop"])
    }

    @Test
    fun emptyStringAndEmptyArrayRemoveStopField() {
        val emptyStr = buildJsonObject {
            put("model", "m")
            put("stop", "")
        }
        val emptyArr = buildJsonObject {
            put("model", "m")
            put("stop", JsonArray(emptyList()))
        }
        val onlyEmptyItems = buildJsonObject {
            put("model", "m")
            put("stop", JsonArray(listOf(JsonPrimitive(""), JsonPrimitive(""))))
        }

        listOf(emptyStr, emptyArr, onlyEmptyItems).forEach { raw ->
            val normalized = StopNormalize.normalize(raw)!!
            assertFalse(normalized.containsKey("stop"))
            assertEquals("m", (normalized["model"] as JsonPrimitive).content)
        }
    }

    @Test
    fun arrayWithMixedEmptyStringsFiltersEmptyOnly() {
        val body = buildJsonObject {
            put("stop", JsonArray(listOf(JsonPrimitive("\n\n"), JsonPrimitive(""), JsonPrimitive("END"), JsonPrimitive(""))))
        }

        val normalized = StopNormalize.normalize(body)!!

        assertEquals(JsonArray(listOf(JsonPrimitive("\n\n"), JsonPrimitive("END"))), normalized["stop"])
        assertNull(StopNormalize.normalize(normalized))
    }

    @Test
    fun validArrayNullMissingAndOtherTypesAreUntouched() {
        val cases = listOf(
            buildJsonObject { put("model", "m"); put("stop", JsonArray(listOf(JsonPrimitive("\n\n"), JsonPrimitive("END")))) },
            buildJsonObject { put("model", "m"); put("stop", JsonNull) },
            buildJsonObject { put("model", "m") },
            buildJsonObject { put("model", "m"); put("stop", 123) },
            buildJsonObject { put("model", "m"); put("stop", buildJsonObject { put("x", 1) }) },
        )

        cases.forEach { body ->
            assertFalse(StopNormalize.needsNormalize(body))
            assertNull(StopNormalize.normalize(body))
        }
    }

    @Test
    fun mixedArrayKeepsNonStringItemsWhileFilteringEmptyStrings() {
        val body = buildJsonObject {
            put("stop", JsonArray(listOf(JsonPrimitive(7), JsonNull, JsonPrimitive(""), JsonPrimitive("END"))))
        }

        val normalized = StopNormalize.normalize(body)!!

        assertEquals(JsonArray(listOf(JsonPrimitive(7), JsonNull, JsonPrimitive("END"))), normalized["stop"])
    }

    @Test
    fun normalizeDoesNotMutateInputBody() {
        val originalStop = JsonArray(listOf(JsonPrimitive(""), JsonPrimitive("END")))
        val raw = buildJsonObject {
            put("model", "m")
            put("stop", originalStop)
        }

        val normalized = StopNormalize.normalize(raw)!!

        assertEquals(originalStop, raw["stop"])
        assertEquals(JsonArray(listOf(JsonPrimitive("END"))), normalized["stop"])
    }
}
