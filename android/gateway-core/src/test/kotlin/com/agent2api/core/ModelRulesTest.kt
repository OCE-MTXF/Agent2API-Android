package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the value shapes, JSON codec, capability normalization and query helpers of
 * `core/model_rules/mod.rs` (ModelRules.kt + core/capability.rs port).
 */
class ModelRulesTest {

    private fun rules(json: String): ModelRules = ModelRulesCodec.fromRulesValue(Json.parseToJsonElement(json))

    private fun fullRules(): ModelRules = rules(
        """
        {
          "disabled": ["g1", {"provider": "p", "id": "d1"}, {"id": "legacy"}],
          "mappings": [
            {"alias": "a1", "target": "t1", "provider": "p", "reasoning": "high", "ownedBy": "me", "enabled": false},
            {"alias": "g", "target": "g", "provider": null, "reasoning": null}
          ],
          "custom": [{"provider": "p", "id": "c1"}],
          "capabilities": [
            {"provider": "p", "id": "m", "maxInputTokens": 1000, "supportsReasoning": true,
             "reasoningLevels": ["low", "high"], "supportsImageGeneration": false}
          ],
          "seeded": ["p:m"],
          "autoEnableNewModels": true
        }
        """.trimIndent(),
    )

    // ---- helpers -----------------------------------------------------------

    @Test
    fun asciiEqualsHandlesOnlyAsciiCase() {
        assertTrue(modelRuleAsciiEquals("DeepSeek-V4", "deepseek-v4"))
        assertFalse(modelRuleAsciiEquals("İ", "i"))
        assertFalse(modelRuleAsciiEquals("é", "É"))
        assertFalse(modelRuleAsciiEquals("a", "ab"))
        assertTrue(modelRuleAsciiEquals("", ""))
    }

    @Test
    fun rustTrimUsesUnicodeWhiteSpace() {
        assertEquals("x", modelRuleRustTrim("\u00A0\u3000 x \u2028\t"))
        assertEquals("\u200Bx", modelRuleRustTrim("\u200Bx"))
        assertEquals("x\u200By", modelRuleRustTrim("x\u200By"))
        assertEquals("", modelRuleRustTrim(" \t\r\n "))
    }

    // ---- codec: parsing ----------------------------------------------------

    @Test
    fun nonObjectRulesValueYieldsDefaults() {
        assertEquals(ModelRules.DEFAULT, ModelRulesCodec.fromRulesValue(null))
        assertEquals(ModelRules.DEFAULT, ModelRulesCodec.fromRulesValue(JsonNull))
        assertEquals(ModelRules.DEFAULT, ModelRulesCodec.fromRulesValue(JsonArray(emptyList())))
        assertEquals(ModelRules.DEFAULT, ModelRulesCodec.fromRulesValue(JsonPrimitive("x")))
        assertEquals(ModelRules.DEFAULT, ModelRulesCodec.fromRulesValue(JsonPrimitive(5)))
        assertEquals(ModelRules.DEFAULT, ModelRulesCodec.fromRaw(buildJsonObject { }))
        assertEquals(ModelRules.DEFAULT, ModelRulesCodec.fromRawJsonText("{\"other\":1}"))
        assertEquals(ModelRules.DEFAULT, ModelRulesCodec.fromRawJsonText("[]"))
    }

    @Test
    fun disabledParsing() {
        val r = rules(
            """{"disabled":[" m1 ", "", "  ", 7, {"id":"m2","provider":" p "},
                {"id":"m3","provider":"  "}, {"provider":"p"}, {"id":"m4","provider":5}, null, [1]]}""",
        )
        assertEquals(
            listOf(
                ModelRuleEntry(null, "m1"),
                ModelRuleEntry("p", "m2"),
                ModelRuleEntry(null, "m3"),
                ModelRuleEntry(null, "m4"),
            ),
            r.disabled,
        )
    }

    @Test
    fun mappingsParsing() {
        val r = rules(
            """
            {"mappings":[
              "junk",
              {"target":"t","provider":"p"},
              {"alias":"a","provider":"p"},
              {"alias":"  ","target":"t"},
              {"alias":" a1 ","target":" t1 ","provider":" P ","reasoning":" high ","ownedBy":" OpenAI ","enabled":false},
              {"alias":"a2","target":"t2","provider":"  ","reasoning":"   ","ownedBy":"bad\nname","enabled":"false"},
              {"alias":"a3","target":"t3","reasoning":${'"' + "x".repeat(33) + '"'},"ownedBy":"${"o".repeat(65)}","enabled":0},
              {"alias":"a4","target":"t4","reasoning":5,"ownedBy":5,"enabled":1}
            ]}
            """.trimIndent(),
        )
        assertEquals(
            listOf(
                ModelRuleMapping("a1", "t1", "P", "high", "OpenAI", false),
                ModelRuleMapping("a2", "t2", null, null, null, true),
                ModelRuleMapping("a3", "t3", null, null, null, true),
                ModelRuleMapping("a4", "t4", null, null, null, true),
            ),
            r.mappings,
        )
    }

    @Test
    fun customParsingRequiresProviderAndId() {
        val r = rules(
            """
            {"custom":[{"provider":" p ","id":" c1 "},{"provider":"p"},{"id":"c2"},{"provider":" ","id":"c3"},
                       {"provider":"q","id":5},"str",null,{"provider":"Q","id":"C4"}]}
            """.trimIndent(),
        )
        assertEquals(
            listOf(ModelRuleCustomModel("p", "c1"), ModelRuleCustomModel("Q", "C4")),
            r.custom,
        )
    }

    @Test
    fun capabilitiesParsingNormalizesAndDropsEmpty() {
        val r = rules(
            """
            {"capabilities":[
              {"provider":" P ","id":" m ","maxInputTokens":3.9,"maxOutputTokens":"5","supportsToolCall":"true",
               "supportsImages":true,"supportsVideo":null,"supportsReasoning":0,"hidden":true,
               "reasoningLevels":["Low"," low ","HIGH"],"supports_image_generation":true,
               "supports_image_editing":false,"unknown":1},
              {"provider":"p","id":"m2","unknown":1},
              {"provider":"p","id":"m3","maxOutputTokens":1e8},
              {"provider":"p","id":"m4","maxInputTokens":100000000.1},
              {"id":"m5","maxInputTokens":5},
              {"provider":"p","maxInputTokens":5}
            ]}
            """.trimIndent(),
        )
        assertEquals(2, r.capabilities.size)
        val first = r.capabilities[0]
        assertEquals("P", first.provider)
        assertEquals("m", first.id)
        assertEquals(
            listOf(
                "maxInputTokens",
                "supportsImages",
                "reasoningLevels",
                "supportsImageGeneration",
                "supportsImageEditing",
            ),
            first.values.keys.toList(),
        )
        assertEquals(JsonPrimitive(3L), first.values["maxInputTokens"])
        assertEquals(JsonPrimitive(true), first.values["supportsImages"])
        assertEquals(
            Json.parseToJsonElement("""["Low","HIGH"]"""),
            first.values["reasoningLevels"],
        )
        assertEquals(JsonPrimitive(true), first.values["supportsImageGeneration"])
        assertEquals(JsonPrimitive(false), first.values["supportsImageEditing"])
        val second = r.capabilities[1]
        assertEquals("m3", second.id)
        assertEquals(JsonPrimitive(100_000_000L), second.values["maxOutputTokens"])
    }

    @Test
    fun seededParsing() {
        val r = rules("""{"seeded":[" p:m ","", "  ", 5, null, {"x":1}, "q:n"]}""")
        assertEquals(listOf("p:m", "q:n"), r.seeded)
    }

    @Test
    fun autoEnableNewModelsParsing() {
        assertTrue(rules("""{"autoEnableNewModels":true}""").autoEnableNewModels)
        assertFalse(rules("""{"autoEnableNewModels":false}""").autoEnableNewModels)
        assertFalse(rules("""{"autoEnableNewModels":"true"}""").autoEnableNewModels)
        assertFalse(rules("""{"autoEnableNewModels":1}""").autoEnableNewModels)
        assertFalse(rules("""{}""").autoEnableNewModels)
    }

    @Test
    fun hiddenLegacyFieldIsIgnored() {
        val r = rules("""{"hidden":true,"seeded":["p:m"]}""")
        assertFalse(r.autoEnableNewModels)
        assertEquals(listOf("p:m"), r.seeded)
        val value = ModelRulesCodec.toRulesValue(r)
        assertFalse(value.containsKey("hidden"))
    }

    @Test
    fun ruleEntryMatchesSemantics() {
        assertTrue(ModelRuleEntry(null, "X").matches("p", "x"))
        assertTrue(ModelRuleEntry(null, "X").matches(null, "x"))
        assertTrue(ModelRuleEntry("p", "x").matches("P", "X"))
        assertFalse(ModelRuleEntry("p", "x").matches("q", "x"))
        assertFalse(ModelRuleEntry("p", "x").matches(null, "x"))
        assertFalse(ModelRuleEntry("p", "x").matches("p", "y"))
    }

    // ---- codec: emitting ---------------------------------------------------

    @Test
    fun toRulesValueEmitsExpectedShape() {
        val value = ModelRulesCodec.toRulesValue(fullRules())
        assertEquals(
            listOf("disabled", "mappings", "custom", "capabilities", "seeded", "autoEnableNewModels"),
            value.keys.toList(),
        )
        val disabled = value["disabled"]!! as JsonArray
        assertEquals(JsonPrimitive("g1"), disabled[0])
        assertEquals(
            mapOf("provider" to JsonPrimitive("p"), "id" to JsonPrimitive("d1")),
            (disabled[1] as JsonObject).toMap(),
        )
        // A provider-less (legacy global) entry is emitted as a bare id string
        // (upstream `RuleEntry::to_value`: `None => Value::String(id)`).
        assertEquals(JsonPrimitive("legacy"), disabled[2])

        val mappings = value["mappings"]!! as JsonArray
        val a1 = mappings[0] as JsonObject
        assertEquals(
            listOf("alias", "target", "provider", "reasoning", "ownedBy", "enabled"),
            a1.keys.toList(),
        )
        assertEquals(JsonPrimitive("a1"), a1["alias"])
        assertEquals(JsonPrimitive("t1"), a1["target"])
        assertEquals(JsonPrimitive("p"), a1["provider"])
        assertEquals(JsonPrimitive("high"), a1["reasoning"])
        assertEquals(JsonPrimitive("me"), a1["ownedBy"])
        assertEquals(JsonPrimitive(false), a1["enabled"])

        val g = mappings[1] as JsonObject
        assertEquals(listOf("alias", "target", "provider", "reasoning"), g.keys.toList())
        assertEquals(JsonNull, g["provider"])
        assertEquals(JsonNull, g["reasoning"])

        val cap = value["capabilities"]!! as JsonArray
        val capObj = cap[0] as JsonObject
        assertEquals(
            listOf(
                "provider",
                "id",
                "maxInputTokens",
                "supportsReasoning",
                "reasoningLevels",
                "supportsImageGeneration",
            ),
            capObj.keys.toList(),
        )

        assertEquals(JsonPrimitive("p:m"), (value["seeded"]!! as JsonArray)[0])
        assertEquals(JsonPrimitive(true), value["autoEnableNewModels"])
    }

    @Test
    fun emptyRulesEmitAllKeysWithEmptyContainers() {
        val value = ModelRulesCodec.toRulesValue(ModelRules.DEFAULT)
        assertEquals(6, value.size)
        for (key in listOf("disabled", "mappings", "custom", "capabilities", "seeded")) {
            assertEquals(JsonArray(emptyList()), value[key])
        }
        assertEquals(JsonPrimitive(false), value["autoEnableNewModels"])
    }

    @Test
    fun rulesRoundTripThroughJsonText() {
        val original = fullRules()
        val encoded = ModelRulesCodec.toRulesJsonText(original)
        assertEquals(original, ModelRulesCodec.fromRulesJsonText(encoded))
        val raw = ModelRulesCodec.toRaw(original)
        assertEquals(listOf("modelRules"), raw.keys.toList())
        assertEquals(ModelRulesCodec.toRulesValue(original), raw["modelRules"])
        assertEquals(original, ModelRulesCodec.fromRawJsonText(raw.toString()))
    }

    // ---- capability normalization -----------------------------------------

    @Test
    fun capabilityCanonicalKeysAndAliases() {
        assertEquals("supportsImageGeneration", ModelRuleCapabilities.canonicalKey("supports_image_generation"))
        assertEquals("supportsImageEditing", ModelRuleCapabilities.canonicalKey("supports_image_editing"))
        assertEquals("maxInputTokens", ModelRuleCapabilities.canonicalKey("maxInputTokens"))
        assertEquals("reasoningLevels", ModelRuleCapabilities.canonicalKey("reasoningLevels"))
        assertNull(ModelRuleCapabilities.canonicalKey("hidden"))
        assertNull(ModelRuleCapabilities.canonicalKey("supportsToolCall".uppercase()))
        assertEquals(9, ModelRuleCapabilities.OVERRIDE_KEYS.size)
        assertEquals(6, ModelRuleCapabilities.KEYS.size)
        assertTrue(ModelRuleCapabilities.isTokenKey("maxOutputTokens"))
        assertFalse(ModelRuleCapabilities.isTokenKey("supportsImages"))
        assertTrue(ModelRuleCapabilities.isBoolKey("supportsVideo"))
        assertFalse(ModelRuleCapabilities.isBoolKey("maxInputTokens"))
        assertTrue(ModelRuleCapabilities.isReasoningLevelsKey("reasoningLevels"))
    }

    @Test
    fun tokenValueBoundaries() {
        fun norm(v: String): JsonElement? =
            ModelRuleCapabilities.normalizeValue("maxInputTokens", Json.parseToJsonElement(v))

        assertEquals(JsonPrimitive(1L), norm("1"))
        assertEquals(JsonPrimitive(1L), norm("1.0"))
        assertEquals(JsonPrimitive(100000000L), norm("100000000"))
        assertEquals(JsonPrimitive(100000000L), norm("1e8"))
        assertEquals(JsonPrimitive(3L), norm("3.9"))
        assertNull(norm("0"))
        assertNull(norm("0.999"))
        assertNull(norm("100000001"))
        assertNull(norm("-5"))
        assertNull(norm("\"10\""))
        assertNull(norm("true"))
        assertNull(norm("null"))
        assertNull(norm("[1]"))
        assertNull(norm("{}"))
    }

    @Test
    fun boolValuesAcceptOnlyJsonBooleans() {
        for (key in listOf(
            "supportsToolCall",
            "supportsImages",
            "supportsVideo",
            "supportsReasoning",
            "supportsImageGeneration",
            "supportsImageEditing",
        )) {
            assertEquals(JsonPrimitive(true), ModelRuleCapabilities.normalizeValue(key, JsonPrimitive(true)))
            assertEquals(JsonPrimitive(false), ModelRuleCapabilities.normalizeValue(key, JsonPrimitive(false)))
            assertNull(ModelRuleCapabilities.normalizeValue(key, JsonPrimitive("true")))
            assertNull(ModelRuleCapabilities.normalizeValue(key, JsonPrimitive(1)))
            assertNull(ModelRuleCapabilities.normalizeValue(key, JsonNull))
        }
        assertNull(ModelRuleCapabilities.normalizeValue("hidden", JsonPrimitive(true)))
        assertNull(ModelRuleCapabilities.normalizeValue("maxInputTokens", JsonNull))
    }

    @Test
    fun reasoningLevelsValidation() {
        fun levels(vararg items: String): JsonElement? =
            ModelRuleCapabilities.normalizeReasoningLevels(buildJsonArray { items.forEach { add(JsonPrimitive(it)) } })

        assertEquals(JsonArray(emptyList()), levels())
        assertEquals(Json.parseToJsonElement("""["Low","HIGH"]"""), levels(" Low ", "low", "HIGH", "high"))
        assertNull(levels("low", "high", "x", "y", "z", "a", "b", "c", "d", "e", "f", "g", "h", "i", "j", "k", "l"))
        assertNull(levels("low", ""))
        assertNull(levels("low", "  "))
        assertNull(levels("low", "very high"))
        assertNull(levels("low", "x".repeat(33)))
        assertEquals(Json.parseToJsonElement("""["${"x".repeat(32)}"]"""), levels("x".repeat(32)))
        assertNull(ModelRuleCapabilities.normalizeReasoningLevels(JsonPrimitive("low")))
        assertNull(ModelRuleCapabilities.normalizeReasoningLevels(null))
        assertNull(ModelRuleCapabilities.normalizeReasoningLevels(buildJsonArray { add(JsonPrimitive(1)) }))
        assertNull(
            ModelRuleCapabilities.normalizeReasoningLevels(
                buildJsonArray { add(JsonPrimitive("low")); add(JsonNull) },
            ),
        )
        // 16 levels is the inclusive maximum.
        val sixteen = buildJsonArray { for (i in 0 until 16) add(JsonPrimitive("l$i")) }
        assertNotNull(ModelRuleCapabilities.normalizeReasoningLevels(sixteen))
    }

    // ---- query helpers -----------------------------------------------------

    @Test
    fun bindingPrefersProviderSpecificOverGlobal() {
        val r = rules(
            """
            {"mappings":[
              {"alias":"x","target":"t","provider":null,"enabled":true},
              {"alias":"x","target":"t","provider":"p","enabled":false}
            ]}
            """.trimIndent(),
        )
        val specific = r.binding("p", "x", "t")
        assertNotNull(specific)
        assertFalse(specific!!.enabled)
        val globalForOther = r.binding("q", "x", "t")
        assertNotNull(globalForOther)
        assertTrue(globalForOther!!.enabled)
        assertTrue(globalForOther.provider == null)
        assertNull(r.binding("p", "x", "other"))
        assertNull(r.binding("p", "other", "t"))
    }

    @Test
    fun bindingDefaultFallbackIsCaseInsensitiveOnlyForDefaultBindings() {
        val r = rules(
            """
            {"mappings":[
              {"alias":"deepseek","target":"deepseek","provider":null,"enabled":true},
              {"alias":"X","target":"t","provider":"p","enabled":true},
              {"alias":"y","target":"Y","provider":"p","enabled":true}
            ]}
            """.trimIndent(),
        )
        // Default-binding query (alias == target exactly) falls back to the legacy lowercase self-map.
        val found = r.binding("p", "DEEPSEEK", "DEEPSEEK")
        assertNotNull(found)
        assertEquals("deepseek", found!!.alias)
        // Non-default queries (alias != target exactly) have no case-insensitive alias fallback.
        assertNull(r.binding("p", "DeepSeek", "deepseek"))
        assertNull(r.binding("p", "DeepSeek", "DEEPSEEK"))
        // Exact alias + case-insensitive target still finds the stored mapping.
        assertEquals("deepseek", r.binding("p", "deepseek", "DEEPSEEK")!!.alias)
        // Case variants differ for non-default bindings.
        assertNull(r.binding("p", "x", "T"))
        assertEquals("X", r.binding("p", "X", "T")!!.alias)
        // A mapping whose alias and target only differ by case is NOT a self-mapping, so the
        // default-binding fallback does not apply to it.
        assertNull(r.binding("p", "Y", "Y"))
        assertEquals("y", r.binding("p", "y", "Y")!!.alias)
    }

    @Test
    fun bindingDefaultFallbackPrefersProviderSpecific() {
        val r = rules(
            """
            {"mappings":[
              {"alias":"m","target":"m","provider":null,"enabled":true},
              {"alias":"m","target":"m","provider":"p","enabled":false}
            ]}
            """.trimIndent(),
        )
        // Same alias + target seen by provider p: the provider-specific row shadows the global one.
        val found = r.binding("p", "m", "m")
        assertNotNull(found)
        assertFalse(found!!.enabled)
        // Other providers (or no provider-specific row) fall back to the global row.
        assertTrue(r.binding("q", "m", "m")!!.enabled)
    }

    @Test
    fun defaultEnabledSemantics() {
        val globalDisabled = rules("""{"disabled":["m"]}""")
        assertFalse(globalDisabled.defaultEnabled("p", "m"))
        assertFalse(globalDisabled.defaultEnabled("p", "M"))

        val providerDisabled = rules("""{"disabled":[{"provider":"p","id":"m"}]}""")
        assertFalse(providerDisabled.defaultEnabled("p", "m"))
        assertTrue(providerDisabled.defaultEnabled("q", "m"))

        val mappingDisabled = rules("""{"mappings":[{"alias":"m","target":"m","provider":"p","enabled":false}]}""")
        assertFalse(mappingDisabled.defaultEnabled("p", "m"))
        assertTrue(mappingDisabled.defaultEnabled("q", "m"))

        val freed = rules("""{"mappings":[{"alias":"a","target":"b","provider":"p","enabled":false}]}""")
        assertTrue(freed.defaultEnabled("p", "a"))
    }

    @Test
    fun mappingsOfAndHasAlias() {
        val r = rules(
            """
            {"mappings":[
              {"alias":"ab","target":"t1","enabled":true},
              {"alias":"AB","target":"t2","enabled":false},
              {"alias":"Ab","target":"t3","enabled":true}
            ]}
            """.trimIndent(),
        )
        assertEquals(listOf("t1", "t3"), r.mappingsOf("ab").map { it.target })
        assertTrue(r.hasAlias("Ab"))
        assertTrue(r.hasAlias("aB"))
        assertFalse(r.hasAlias("abc"))
    }

    @Test
    fun aliasesOfIncludesDisabledAndGlobalMappings() {
        val r = rules(
            """
            {"mappings":[
              {"alias":"A","target":"t/p","enabled":false},
              {"alias":"a","target":"t/p","provider":"p","enabled":true},
              {"alias":"b","target":"t/p","provider":"q","enabled":true},
              {"alias":"c","target":"t/p","provider":"P","enabled":true},
              {"alias":"d","target":"other","provider":"p","enabled":true}
            ]}
            """.trimIndent(),
        )
        assertEquals(listOf("A", "a", "c"), r.aliasesOf("p", "T/P"))
        assertEquals(listOf("A"), r.aliasesOf("x", "t/p"))
    }

    @Test
    fun aliasesOfAnyDedupesCaseInsensitivelyAndSkipsDisabled() {
        val r = rules(
            """
            {"mappings":[
              {"alias":"a1","target":"t","enabled":true},
              {"alias":"a1","target":"t","provider":"p","enabled":true},
              {"alias":"A1","target":"t","enabled":true},
              {"alias":"a2","target":"t","enabled":true},
              {"alias":"a1","target":"t","enabled":false},
              {"alias":"a3","target":"other","enabled":true}
            ]}
            """.trimIndent(),
        )
        assertEquals(listOf("a1", "a2"), r.aliasesOfAny("T"))
    }

    @Test
    fun customEntriesForShape() {
        val r = rules(
            """{"custom":[{"provider":"P","id":"m1"},{"provider":"p","id":"m2"},{"provider":"q","id":"m3"}]}""",
        )
        val entries = r.customEntriesFor("p")
        assertEquals(2, entries.size)
        assertEquals(
            Json.parseToJsonElement("""{"id":"m1","name":"m1","isDefault":false,"kind":"chat"}"""),
            entries[0],
        )
        assertEquals("m2", entries[1]["id"]!!.jsonPrimitive.content)
        assertTrue(r.customEntriesFor("zzz").isEmpty())
    }

    @Test
    fun isSeededRules() {
        val r = rules("""{"seeded":["p:m","p:m#alias:foo","LegacyQ"]}""")
        assertTrue(r.isSeeded("p", "M"))
        assertTrue(r.isSeeded("P", "m"))
        // The full seeded key is compared ASCII-case-insensitively: `other:m#alias:foo` is not seeded.
        assertFalse(r.isSeeded("other", "m#alias:foo"))
        assertTrue(r.isSeeded("p", "m#alias:FOO"))
        // Legacy bare-id markers only match the exact workbuddy / raccoon provider ids.
        assertTrue(r.isSeeded("workbuddy", "legacyq"))
        assertFalse(r.isSeeded("WorkBuddy", "legacyq"))
        assertFalse(r.isSeeded("p", "LegacyQ"))

        val wb = rules("""{"seeded":["workbuddy:wx","raccoon:r1"]}""")
        assertTrue(wb.isSeeded("workbuddy", "wx"))
        assertTrue(wb.isSeeded("WORKBUDDY", "wx"))
        assertFalse(wb.isSeeded("other", "wx"))
        assertFalse(wb.isSeeded("workbuddy", "r1"))
        assertTrue(wb.isSeeded("raccoon", "R1"))
    }

    // ---- text / shape helpers ---------------------------------------------

    @Test
    fun normalizeOwnedByRules() {
        assertEquals("OpenAI", ModelRuleText.normalizeOwnedBy("  OpenAI \u00A0"))
        assertNull(ModelRuleText.normalizeOwnedBy(""))
        assertNull(ModelRuleText.normalizeOwnedBy("   "))
        assertEquals("a".repeat(64), ModelRuleText.normalizeOwnedBy("a".repeat(64)))
        assertNull(ModelRuleText.normalizeOwnedBy("a".repeat(65)))
        assertNull(ModelRuleText.normalizeOwnedBy("a\u0001b"))
        assertNull(ModelRuleText.normalizeOwnedBy("a\tb"))
        assertNull(ModelRuleText.normalizeOwnedBy("a\nb"))
        assertEquals("😀".repeat(64), ModelRuleText.normalizeOwnedBy("😀".repeat(64)))
        assertNull(ModelRuleText.normalizeOwnedBy("😀".repeat(65)))
        assertNull(ModelRuleText.normalizeOwnedBy(JsonPrimitive(5)))
        assertNull(ModelRuleText.normalizeOwnedBy(JsonNull))
        assertEquals("X", ModelRuleText.normalizeOwnedBy(JsonPrimitive(" X ")))
    }

    @Test
    fun aliasValidRules() {
        assertTrue(ModelRuleText.aliasValid("abc-_.:/Z9"))
        assertTrue(ModelRuleText.aliasValid("a".repeat(128)))
        assertFalse(ModelRuleText.aliasValid("a".repeat(129)))
        assertFalse(ModelRuleText.aliasValid(""))
        assertFalse(ModelRuleText.aliasValid("with space"))
        assertFalse(ModelRuleText.aliasValid("中文名"))
        assertFalse(ModelRuleText.aliasValid("é"))
        assertFalse(ModelRuleText.aliasValid("abc@x"))
        assertFalse(ModelRuleText.aliasValid(" a"))
    }

    @Test
    fun aliasNameValidRules() {
        assertTrue(ModelRuleText.aliasNameValid("合法名称-1.0"))
        assertTrue(ModelRuleText.aliasNameValid("x".repeat(128)))
        assertFalse(ModelRuleText.aliasNameValid("x".repeat(129)))
        assertTrue(ModelRuleText.aliasNameValid("😀".repeat(128)))
        assertFalse(ModelRuleText.aliasNameValid("😀".repeat(129)))
        assertFalse(ModelRuleText.aliasNameValid(""))
        assertFalse(ModelRuleText.aliasNameValid("DeepSeek V4"))
        assertFalse(ModelRuleText.aliasNameValid("  "))
        assertFalse(ModelRuleText.aliasNameValid("a\tb"))
        assertFalse(ModelRuleText.aliasNameValid("a\nb"))
        assertFalse(ModelRuleText.aliasNameValid("a\u0007b"))
    }

    @Test
    fun normalizeReasoningDelegatesToReasoningRules() {
        assertEquals("high", ModelRuleText.normalizeReasoning(" high "))
        assertNull(ModelRuleText.normalizeReasoning(""))
        assertNull(ModelRuleText.normalizeReasoning("   "))
        assertNull(ModelRuleText.normalizeReasoning("x".repeat(33)))
        assertEquals("x".repeat(32), ModelRuleText.normalizeReasoning("x".repeat(32)))
    }

    @Test
    fun shapeValueTextAndModelId() {
        assertEquals("", ModelRuleShape.valueText(null))
        assertEquals("", ModelRuleShape.valueText(JsonNull))
        assertEquals("s", ModelRuleShape.valueText(JsonPrimitive("s")))
        assertEquals("42", ModelRuleShape.valueText(JsonPrimitive(42)))
        assertEquals("true", ModelRuleShape.valueText(JsonPrimitive(true)))
        assertEquals("""{"a":1}""", ModelRuleShape.valueText(Json.parseToJsonElement("""{"a":1}""")))
        assertEquals("[1,2]", ModelRuleShape.valueText(Json.parseToJsonElement("[1,2]")))
        assertEquals("7", ModelRuleShape.modelId(Json.parseToJsonElement("""{"id":7}""") as JsonObject))
        assertNull(ModelRuleShape.modelId(Json.parseToJsonElement("{}") as JsonObject))
        assertEquals("", ModelRuleShape.modelId(Json.parseToJsonElement("""{"id":null}""") as JsonObject))
    }

    @Test
    fun entryIdInManifestMatchesIdThenStringName() {
        val manifest = listOf(
            Json.parseToJsonElement("""{"id":"Model-A","name":"Friendly Name"}""") as JsonObject,
            Json.parseToJsonElement("""{"id":"plain"}""") as JsonObject,
            Json.parseToJsonElement("""{"id":"named","name":"Other"}""") as JsonObject,
            Json.parseToJsonElement("""{"id":"num-name","name":5}""") as JsonObject,
        )
        assertEquals("Model-A", ModelRuleShape.entryIdInManifest(manifest, " model-a "))
        assertEquals("Model-A", ModelRuleShape.entryIdInManifest(manifest, "friendly name"))
        assertEquals("plain", ModelRuleShape.entryIdInManifest(manifest, "PLAIN"))
        assertEquals("named", ModelRuleShape.entryIdInManifest(manifest, "other"))
        assertNull(ModelRuleShape.entryIdInManifest(manifest, "5"))
        assertNull(ModelRuleShape.entryIdInManifest(manifest, ""))
        assertNull(ModelRuleShape.entryIdInManifest(manifest, "  "))
        assertNull(ModelRuleShape.entryIdInManifest(manifest, "missing"))
        // id wins over an earlier name match.
        val shadow = listOf(
            Json.parseToJsonElement("""{"id":"a","name":"target"}""") as JsonObject,
            Json.parseToJsonElement("""{"id":"target","name":"z"}""") as JsonObject,
        )
        assertEquals("target", ModelRuleShape.entryIdInManifest(shadow, "TARGET"))
    }
}
