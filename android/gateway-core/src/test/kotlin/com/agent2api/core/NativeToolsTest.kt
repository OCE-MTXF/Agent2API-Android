package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Upstream v3.7.6 `core/protocol/native_tool.rs` behavior port.
 *
 * 上游该模块没有独立 `#[cfg(test)]` 测试；这里的行为向量来自模块逐行语义，
 * 并移植了 `protocol/gemini/tests.rs:174,223-224,259-261` 中直接引用
 * `native_tool::{carry, origin_of}` 与跨协议剔除的断言（见
 * [upstreamGeminiCarryOriginAndCrossProtocolStripVector]）。
 */
class NativeToolsTest {

    private fun json(raw: String): JsonElement = Json.parseToJsonElement(raw.trimIndent())

    private fun obj(raw: String): JsonObject = json(raw) as JsonObject

    private fun text(element: JsonElement?): String = (element as? JsonPrimitive)?.content ?: ""

    // ───────────────────────── carry / originOf ─────────────────────────

    @Test
    fun carryKeepsDeclarationVerbatimAndAddsOriginMarker() {
        val original = obj(
            """{"type":"web_search_20250305","name":"web_search","max_uses":5,"allowed_domains":["example.com"]}"""
        )

        val carried = NativeTools.carry(original, NativeTools.ORIGIN_ANTHROPIC) as JsonObject

        assertEquals("web_search_20250305", text(carried["type"]))
        assertEquals("web_search", text(carried["name"]))
        assertEquals("5", text(carried["max_uses"]))
        assertEquals(obj("""{"type":"web_search_20250305","name":"web_search","max_uses":5,"allowed_domains":["example.com"],"_wb_native_tool":"anthropic"}"""), carried)
        assertFalse(original.containsKey(NativeTools.FIELD_NATIVE_TOOL))
        assertEquals(original.size + 1, carried.size)
        assertEquals(NativeTools.ORIGIN_ANTHROPIC, NativeTools.originOf(carried))
        assertEquals(original, NativeTools.restore(carried))
    }

    @Test
    fun carryNormalizesResponsesStringShorthandIntoMarkedObject() {
        listOf("web_search", "tool_search", "file_search").forEach { name ->
            val carried = NativeTools.carry(JsonPrimitive(name), NativeTools.ORIGIN_RESPONSES)

            assertEquals(obj("""{"type":"$name","_wb_native_tool":"responses"}"""), carried)
            assertEquals(NativeTools.ORIGIN_RESPONSES, NativeTools.originOf(carried))
        }
    }

    @Test
    fun carryOverwritesExistingOriginMarker() {
        val chatTool = obj("""{"type":"web_search","web_search":{"enable":true}}""")

        val carried = NativeTools.carry(chatTool, NativeTools.ORIGIN_RESPONSES) as JsonObject
        assertEquals("responses", text(carried["_wb_native_tool"]))
        assertEquals(chatTool, NativeTools.restore(carried))

        val reCarried = NativeTools.carry(carried, NativeTools.ORIGIN_ANTHROPIC) as JsonObject
        assertEquals("anthropic", text(reCarried["_wb_native_tool"]))
        assertEquals(chatTool.size + 1, reCarried.size)
        assertEquals(chatTool, NativeTools.restore(reCarried))
    }

    @Test
    fun carryLeavesNonObjectNonStringValuesUntouched() {
        val values = listOf<JsonElement>(
            JsonPrimitive(5),
            JsonPrimitive(true),
            JsonNull,
            JsonArray(listOf(JsonPrimitive("web_search"))),
        )
        values.forEach { value ->
            assertEquals(value, NativeTools.carry(value, NativeTools.ORIGIN_RESPONSES))
            assertNull(NativeTools.originOf(value))
        }
    }

    @Test
    fun originOfAcceptsOnlyNonBlankStringMarkersOnObjects() {
        assertEquals("responses", NativeTools.originOf(obj("""{"type":"web_search","_wb_native_tool":"responses"}""")))
        // 判空用 trim，返回值保持原样（与上游 filter 语义一致）
        assertEquals(" responses ", NativeTools.originOf(obj("""{"_wb_native_tool":" responses "}""")))

        listOf(
            """{"type":"web_search"}""",
            """{"_wb_native_tool":""}""",
            """{"_wb_native_tool":"   "}""",
            """{"_wb_native_tool":5}""",
            """{"_wb_native_tool":true}""",
            """{"_wb_native_tool":null}""",
            """{"_wb_native_tool":["responses"]}""",
            """{"_wb_native_tool":{"origin":"responses"}}""",
        ).forEach { raw -> assertNull(raw, NativeTools.originOf(obj(raw))) }

        assertNull(NativeTools.originOf(JsonPrimitive("responses")))
        assertNull(NativeTools.originOf(JsonArray(listOf(JsonPrimitive("responses")))))
    }

    // ───────────────────────── isNative / isNativeAnthropic ─────────────────────────

    @Test
    fun isNativeCoversMarkersStringShorthandAndNonFunctionTypes() {
        listOf(
            // 带标记：哪怕 type 是 function 或没有 type 也算原生
            """{"type":"function","function":{"name":"bash"},"_wb_native_tool":"responses"}""",
            """{"_wb_native_tool":"chat"}""",
            """{"googleSearch":{},"_wb_native_tool":"gemini"}""",
            // 无标记但 type 存在且不是 function：Responses / Anthropic / chat 方言
            """{"type":"web_search"}""",
            """{"type":"tool_search"}""",
            """{"type":"file_search"}""",
            """{"type":"web_search_20250305","name":"web_search"}""",
            """{"type":"web_search_20260209","name":"web_search"}""",
            """{"type":"WEB_SEARCH"}""",
            """{"type":"custom","name":"my_tool"}""",
            """{"type":"web_search","web_search":{"enable":true}}""",
            """{"type":123}""",
        ).forEach { raw -> assertTrue(raw, NativeTools.isNative(obj(raw))) }

        // 字符串简写一律原生（function 工具必须给参数表，写不成字符串），空串也算
        listOf("web_search", "tool_search", "file_search", "bash", "").forEach { name ->
            assertTrue(name, NativeTools.isNative(JsonPrimitive(name)))
        }

        listOf(
            """{"type":"function","function":{"name":"bash","parameters":{"type":"object"}}}""",
            """{"type":"FUNCTION","name":"bash","parameters":{"type":"object"}}""",
            """{"type":"Function","parameters":{"type":"object"}}""",
            """{"type":"function"}""",
            """{"name":"bash","parameters":{"type":"object"}}""",
            // 无标记的 Gemini 对象没有 type，不算 is_native（入口 carry 后才有标记）
            """{"googleSearch":{}}""",
            """{"type":""}""",
            """{"type":null}""",
        ).forEach { raw -> assertFalse(raw, NativeTools.isNative(obj(raw))) }

        listOf<JsonElement>(JsonPrimitive(5), JsonPrimitive(true), JsonNull, JsonArray(listOf(JsonPrimitive("web_search"))))
            .forEach { value -> assertFalse(value.toString(), NativeTools.isNative(value)) }
    }

    @Test
    fun isNativeAnthropicTreatsCustomAndFunctionAsClientTools() {
        listOf(
            """{"type":"web_search_20250305","name":"web_search"}""",
            """{"type":"web_search_20260209","name":"web_search"}""",
            """{"type":"bash_20250124","name":"bash"}""",
            """{"type":"text_editor_20250728","name":"str_replace_based_edit_tool"}""",
            """{"type":"tool_search"}""",
            """{"type":"custom_tool"}""",
            """{"type":123}""",
        ).forEach { raw -> assertTrue(raw, NativeTools.isNativeAnthropic(obj(raw))) }

        listOf(
            """{"type":"custom","name":"my_tool","input_schema":{"type":"object"}}""",
            """{"type":"custom"}""",
            """{"type":"CUSTOM","name":"my_tool"}""",
            """{"type":"custom","_wb_native_tool":"anthropic"}""",
            """{"type":"function","name":"bash"}""",
            """{"type":"FUNCTION","name":"bash"}""",
            """{"name":"bash","input_schema":{"type":"object"}}""",
            """{"type":""}""",
            """{"type":null}""",
        ).forEach { raw -> assertFalse(raw, NativeTools.isNativeAnthropic(obj(raw))) }

        // 只看 type：字符串简写与非对象没有 type → 不是 Anthropic 口径的原生声明
        assertFalse(NativeTools.isNativeAnthropic(JsonPrimitive("web_search")))
        assertFalse(NativeTools.isNativeAnthropic(JsonPrimitive("web_search_20250305")))
        assertFalse(NativeTools.isNativeAnthropic(JsonNull))
    }

    // ───────────────────────── restore ─────────────────────────

    @Test
    fun restoreStripsTopLevelUnderscoreWbFieldsOnly() {
        val carried = obj(
            """{"type":"web_search_20250305","name":"web_search","_wb_native_tool":"anthropic","_wb_cache_control":{"type":"ephemeral"},"wb_plain":"keep","__wb_nested":"keep","nested":{"_wb_keep":1}}"""
        )

        val restored = NativeTools.restore(carried) as JsonObject

        assertEquals(
            obj("""{"type":"web_search_20250305","name":"web_search","wb_plain":"keep","__wb_nested":"keep","nested":{"_wb_keep":1}}"""),
            restored,
        )
        assertFalse(restored.keys.any { it.startsWith("_wb_") })
        // 输入不可变
        assertEquals(7, carried.size)
        assertEquals("anthropic", NativeTools.originOf(carried))

        val plain = obj("""{"type":"function","function":{"name":"bash"}}""")
        assertSame(plain, NativeTools.restore(plain))
        val shorthand = JsonPrimitive("web_search")
        assertSame(shorthand, NativeTools.restore(shorthand))
    }

    // ───────────────────────── nameOf / choiceTarget / isNativeChoice ─────────────────────────

    @Test
    fun nameOfPrefersNameThenTypeAndTrimsStringShorthand() {
        assertEquals("web_search", NativeTools.nameOf(obj("""{"type":"web_search_20250305","name":"web_search"}""")))
        assertEquals("web_search", NativeTools.nameOf(obj("""{"type":"web_search"}""")))
        assertEquals("tool_search", NativeTools.nameOf(obj("""{"type":"tool_search","name":"tool_search"}""")))
        assertEquals("web_search", NativeTools.nameOf(JsonPrimitive(" web_search ")))
        assertEquals("Foo", NativeTools.nameOf(obj("""{"name":"Foo","type":"function"}""")))
        // 空 name 退回 type；name 不 trim
        assertEquals("custom", NativeTools.nameOf(obj("""{"name":"","type":"custom"}""")))
        assertEquals("   ", NativeTools.nameOf(obj("""{"name":"   ","type":"x"}""")))
        // 非字符串 name 按 JS String(value) 转文本
        assertEquals("123", NativeTools.nameOf(obj("""{"name":123,"type":"x"}""")))
        // 嵌套 function.name 不参与 name_of
        assertEquals("function", NativeTools.nameOf(obj("""{"type":"function","function":{"name":"bash"}}""")))
        assertTrue(NativeTools.nameOf(obj("""{}""")).isEmpty())
        assertTrue(NativeTools.nameOf(JsonPrimitive(5)).isEmpty())
        assertTrue(NativeTools.nameOf(JsonNull).isEmpty())
        assertTrue(NativeTools.nameOf(JsonArray(emptyList())).isEmpty())
    }

    @Test
    fun choiceTargetHandlesModeWordsStringsAndNestedOrFlatNames() {
        listOf("auto", " AUTO ", "None", "\trequired\n", "", "   ").forEach { raw ->
            assertNull(raw, NativeTools.choiceTarget(JsonPrimitive(raw)))
        }
        assertEquals("bash", NativeTools.choiceTarget(JsonPrimitive(" bash ")))
        assertEquals("bash", NativeTools.choiceTarget(obj("""{"type":"function","function":{"name":"bash"}}""")))
        // 嵌套名只判空 trim，返回不 trim
        assertEquals(" bash ", NativeTools.choiceTarget(obj("""{"type":"function","function":{"name":" bash "}}""")))
        assertEquals("bash", NativeTools.choiceTarget(obj("""{"type":"custom","function":{"name":"bash"}}""")))
        assertEquals("flat", NativeTools.choiceTarget(obj("""{"type":"function","name":"flat"}""")))
        assertEquals(" flat ", NativeTools.choiceTarget(obj("""{"type":"function","name":" flat "}""")))
        // 嵌套名缺失 / 空 / 空白 / null 时退回扁平 name
        assertEquals("flat", NativeTools.choiceTarget(obj("""{"type":"function","name":"flat"}""")))
        assertEquals("flat", NativeTools.choiceTarget(obj("""{"type":"function","function":{"name":""},"name":"flat"}""")))
        assertEquals("flat", NativeTools.choiceTarget(obj("""{"type":"function","function":{"name":"   "},"name":"flat"}""")))
        assertEquals("flat", NativeTools.choiceTarget(obj("""{"type":"function","function":{"name":null},"name":"flat"}""")))
        // 非字符串 name 按 JS String(value) 转文本
        assertEquals("5", NativeTools.choiceTarget(obj("""{"function":{"name":5}}""")))
        assertNull(NativeTools.choiceTarget(obj("""{"type":"web_search"}""")))
        assertEquals("named", NativeTools.choiceTarget(obj("""{"type":"web_search","name":"named"}""")))
        assertNull(NativeTools.choiceTarget(JsonPrimitive(5)))
        assertNull(NativeTools.choiceTarget(JsonPrimitive(true)))
        assertNull(NativeTools.choiceTarget(JsonNull))
        assertNull(NativeTools.choiceTarget(JsonArray(listOf(JsonPrimitive("bash")))))
    }

    @Test
    fun isNativeChoiceOnlyNonStringNonModeTypes() {
        listOf(
            """{"type":"web_search"}""",
            """{"type":"WEB_SEARCH"}""",
            """{"type":"tool_search"}""",
            """{"type":"custom"}""",
            """{"type":" function"}""",
            """{"type":"   "}""",
            """{"type":123}""",
            """{"type":true}""",
            """{"type":["function"]}""",
            """{"type":"other"}""",
        ).forEach { raw -> assertTrue(raw, NativeTools.isNativeChoice(obj(raw))) }

        listOf(
            JsonPrimitive("web_search"),
            JsonPrimitive("auto"),
            JsonPrimitive("function"),
            JsonPrimitive(""),
            JsonPrimitive(5),
            JsonPrimitive(true),
            JsonNull,
            JsonArray(emptyList()),
        ).forEach { value -> assertFalse(value.toString(), NativeTools.isNativeChoice(value)) }

        listOf(
            """{"type":"function"}""",
            """{"type":"FUNCTION"}""",
            """{"type":"Function","function":{"name":"bash"}}""",
            """{"type":"auto"}""",
            """{"type":"NONE"}""",
            """{"type":"Required"}""",
            """{"name":"bash"}""",
            """{"type":null}""",
            """{"type":""}""",
        ).forEach { raw -> assertFalse(raw, NativeTools.isNativeChoice(obj(raw))) }
    }

    // ───────────────────────── choiceConflict ─────────────────────────

    @Test
    fun choiceConflictReportsNativeChoiceTypeVerbatim() {
        assertEquals(
            "它本身指向原生工具（type=WEB_SEARCH）",
            NativeTools.choiceConflict(obj("""{"type":"WEB_SEARCH"}"""), emptyList()),
        )
        assertEquals(
            "它本身指向原生工具（type=123）",
            NativeTools.choiceConflict(obj("""{"type":123}"""), listOf(obj("""{"type":"web_search"}"""))),
        )
        assertEquals(
            "它本身指向原生工具（type= web_search）",
            NativeTools.choiceConflict(obj("""{"type":" web_search"}"""), emptyList()),
        )
        // 字符串 choice 不算原生表达；函数工具 choice 与 dropped 无关
        assertNull(NativeTools.choiceConflict(JsonPrimitive("web_search"), emptyList()))
        assertNull(
            NativeTools.choiceConflict(
                obj("""{"type":"function","function":{"name":"bash"}}"""),
                listOf(obj("""{"type":"web_search"}""")),
            )
        )
    }

    @Test
    fun choiceConflictMatchesDroppedToolByResolvedName() {
        val dropped = listOf<JsonElement>(
            obj("""{"type":"web_search"}"""),
            obj("""{"type":"web_search_20250305","name":"web_search"}"""),
            JsonPrimitive("tool_search"),
        )

        assertEquals(
            "它点名的「web_search」是本次被剔除的原生工具",
            NativeTools.choiceConflict(JsonPrimitive("web_search"), dropped),
        )
        assertEquals(
            "它点名的「web_search」是本次被剔除的原生工具",
            NativeTools.choiceConflict(obj("""{"type":"function","function":{"name":"web_search"}}"""), dropped),
        )
        assertEquals(
            "它点名的「web_search」是本次被剔除的原生工具",
            NativeTools.choiceConflict(obj("""{"type":"function","name":"web_search"}"""), dropped),
        )
        assertEquals(
            "它点名的「tool_search」是本次被剔除的原生工具",
            NativeTools.choiceConflict(JsonPrimitive("tool_search"), dropped),
        )
        // nameOf 优先 name：Anthropic 声明的名字是 web_search，不是带版本日的 type
        assertNull(NativeTools.choiceConflict(obj("""{"type":"function","function":{"name":"web_search_20250305"}}"""), dropped))
        assertNull(NativeTools.choiceConflict(JsonPrimitive("web_search_20250305"), dropped))
        // 点名精确匹配：不 trim、不忽略大小写；auto 类模式词不是点名
        assertNull(NativeTools.choiceConflict(JsonPrimitive(" bash "), dropped))
        assertNull(NativeTools.choiceConflict(JsonPrimitive(" AUTO"), dropped))
    }

    // ───────────────────────── downgrade（内置家闸门） ─────────────────────────

    @Test
    fun downgradeReturnsNullWhenNothingToRemove() {
        listOf(
            """{"model":"m","messages":[{"role":"user","content":"hi"}]}""",
            """{"model":"m","tools":[]}""",
            """{"tools":[{"type":"function","function":{"name":"bash","parameters":{"type":"object"}}},{"type":"FUNCTION","name":"flat","parameters":{"type":"object"}}]}""",
            """{"tools":"web_search"}""",
            """{"tools":{"type":"web_search"}}""",
            """{"tool_choice":"auto","model":"m"}""",
            """{}""",
        ).forEach { raw -> assertNull(raw, NativeTools.downgrade(obj(raw))) }

        assertNull(NativeTools.downgrade(JsonPrimitive("web_search")))
        assertNull(NativeTools.downgrade(JsonNull))
        assertNull(NativeTools.downgrade(JsonArray(listOf(JsonPrimitive("web_search")))))
    }

    @Test
    fun downgradeRemovesEveryNativeFormAndKeepsFunctionToolsInOrder() {
        val body = obj(
            """
            {
              "model": "m",
              "messages": [{"role":"user","content":"hi"}],
              "tools": [
                {"type":"function","function":{"name":"nested_fn","parameters":{"type":"object"}}},
                {"type":"web_search_20250305","name":"web_search","max_uses":5,"_wb_native_tool":"anthropic"},
                "web_search",
                {"type":"tool_search"},
                {"type":"function","name":"flat_fn","parameters":{"type":"object"}},
                {"type":"file_search","vector_store_ids":["vs_1"]},
                {"type":"web_search","web_search":{"enable":true}},
                {"type":"googleSearch","_wb_native_tool":"gemini"},
                {"type":"function","function":{"name":"z_fn","parameters":{"type":"object"}}}
              ]
            }
            """
        )

        val result = NativeTools.downgrade(body)!!
        val next = result.body as JsonObject
        val kept = next["tools"] as JsonArray

        assertEquals(3, kept.size)
        assertEquals("nested_fn", text(((kept[0] as JsonObject)["function"] as JsonObject)["name"]))
        assertEquals("flat_fn", text((kept[1] as JsonObject)["name"]))
        assertEquals("z_fn", text(((kept[2] as JsonObject)["function"] as JsonObject)["name"]))
        kept.forEach { tool ->
            assertEquals("function", text((tool as JsonObject)["type"]))
            assertFalse(tool.containsKey("_wb_native_tool"))
        }

        val dropped = result.downgrade.tools
        assertEquals(6, dropped.size)
        assertEquals("web_search_20250305", text((dropped[0] as JsonObject)["type"]))
        assertEquals("anthropic", NativeTools.originOf(dropped[0]))
        assertEquals("web_search", (dropped[1] as JsonPrimitive).content)
        assertEquals("tool_search", text((dropped[2] as JsonObject)["type"]))
        assertEquals("file_search", text((dropped[3] as JsonObject)["type"]))
        assertEquals("web_search", text((dropped[4] as JsonObject)["type"]))
        assertEquals("gemini", NativeTools.originOf(dropped[5]))
        assertEquals("googleSearch", text((dropped[5] as JsonObject)["type"]))
        assertNull(result.downgrade.choice)

        // 其余字段逐字保留
        assertEquals(body["model"], next["model"])
        assertEquals(body["messages"], next["messages"])
        assertEquals(setOf("model", "messages", "tools"), next.keys)
    }

    @Test
    fun downgradeRemovesToolsKeyWhenNoFunctionToolsRemain() {
        val body = obj("""{"model":"m","messages":[],"tools":["web_search",{"type":"tool_search"}],"temperature":0.2}""")

        val result = NativeTools.downgrade(body)!!
        val next = result.body as JsonObject

        assertFalse(next.containsKey("tools"))
        assertEquals(obj("""{"model":"m","messages":[],"temperature":0.2}"""), next)
        assertEquals(2, result.downgrade.tools.size)
        assertNull(result.downgrade.choice)
        // 原对象不被修改
        assertTrue(body.containsKey("tools"))
        assertEquals(2, (body["tools"] as JsonArray).size)
    }

    @Test
    fun downgradeRemovesChoiceNamingADroppedTool() {
        listOf<JsonElement>(
            JsonPrimitive("web_search"),
            obj("""{"type":"function","function":{"name":"web_search"}}"""),
            obj("""{"type":"function","name":"web_search"}"""),
        ).forEach { choice ->
            val body = buildJsonObject {
                put("model", "m")
                put("tools", json("""[{"type":"function","function":{"name":"bash","parameters":{"type":"object"}}},{"type":"web_search"}]"""))
                put("tool_choice", choice)
            }

            val result = NativeTools.downgrade(body)!!
            val next = result.body as JsonObject

            assertFalse(choice.toString(), next.containsKey("tool_choice"))
            assertEquals("它点名的「web_search」是本次被剔除的原生工具", result.downgrade.choice)
            assertEquals(1, result.downgrade.tools.size)
            assertEquals(1, (next["tools"] as JsonArray).size)
            assertEquals("bash", text((((next["tools"] as JsonArray)[0] as JsonObject)["function"] as JsonObject)["name"]))
        }
    }

    @Test
    fun downgradeRemovesNativeChoiceEvenWhenNoToolIsDropped() {
        val functionTool = obj("""{"type":"function","function":{"name":"bash","parameters":{"type":"object"}}}""")
        val body = buildJsonObject {
            put("model", "m")
            put("tools", JsonArray(listOf(functionTool)))
            put("tool_choice", obj("""{"type":"web_search"}"""))
        }

        val result = NativeTools.downgrade(body)!!
        val next = result.body as JsonObject

        assertFalse(next.containsKey("tool_choice"))
        assertEquals(JsonArray(listOf(functionTool)), next["tools"])
        assertTrue(result.downgrade.tools.isEmpty())
        assertEquals("它本身指向原生工具（type=web_search）", result.downgrade.choice)
        assertEquals(
            "⚠️ 撤掉 tool_choice（它本身指向原生工具（type=web_search））",
            result.downgrade.describe(),
        )
    }

    @Test
    fun downgradeKeepsFunctionAndModeToolChoices() {
        val choices = listOf<JsonElement>(
            JsonPrimitive("auto"),
            JsonPrimitive("none"),
            JsonPrimitive("required"),
            JsonPrimitive("bash"),
            obj("""{"type":"function","function":{"name":"bash"}}"""),
            obj("""{"type":"function","name":"bash"}"""),
            obj("""{"type":"AUTO"}"""),
            JsonNull,
        )
        choices.forEach { choice ->
            val body = buildJsonObject {
                put("model", "m")
                put("tools", json("""[{"type":"function","function":{"name":"bash","parameters":{"type":"object"}}},{"type":"web_search"}]"""))
                put("tool_choice", choice)
            }

            val result = NativeTools.downgrade(body)!!
            val next = result.body as JsonObject

            assertNull(choice.toString(), result.downgrade.choice)
            assertEquals(choice, next["tool_choice"])
            assertEquals(1, result.downgrade.tools.size)
            assertEquals(1, (next["tools"] as JsonArray).size)
        }

        // 没有原生工具被剔时，字符串 choice 指名的 web_search 不冲突（保持 null 快路径）
        val noNativeBody = buildJsonObject {
            put("tools", json("""[{"type":"function","function":{"name":"bash"}}]"""))
            put("tool_choice", JsonPrimitive("web_search"))
        }
        assertNull(NativeTools.downgrade(noNativeBody))
    }

    @Test
    fun downgradeWithdrawsStringChoiceNamingDroppedShorthandOrHostTool() {
        val body = buildJsonObject {
            put("tools", json("""[{"type":"function","function":{"name":"bash"}},"tool_search",{"type":"web_search"}]"""))
            put("tool_choice", JsonPrimitive("tool_search"))
        }

        val result = NativeTools.downgrade(body)!!
        val next = result.body as JsonObject

        assertEquals("它点名的「tool_search」是本次被剔除的原生工具", result.downgrade.choice)
        assertEquals(2, result.downgrade.tools.size)
        assertFalse(next.containsKey("tool_choice"))
        assertEquals(1, (next["tools"] as JsonArray).size)
        assertEquals("bash", text((((next["tools"] as JsonArray)[0] as JsonObject)["function"] as JsonObject)["name"]))
    }

    // ───────────────────────── stripCrossProtocol（自定义家 chat 出口） ─────────────────────────

    @Test
    fun stripCrossProtocolDropsOnlyMarkedToolsFromOtherOrigins() {
        val body = obj(
            """
            {
              "model": "m",
              "tools": [
                {"type":"function","function":{"name":"bash","parameters":{"type":"object"}}},
                {"type":"web_search","web_search":{"enable":true}},
                {"type":"web_search","_wb_native_tool":"responses"},
                {"type":"web_search_20250305","name":"web_search","_wb_native_tool":"anthropic"},
                {"googleSearch":{},"_wb_native_tool":"gemini"},
                {"type":"tool_search","_wb_native_tool":"chat"},
                {"type":"file_search","_wb_native_tool":"CHAT"},
                {"type":"web_search","_wb_native_tool":"Chat"},
                "web_search",
                {"type":"tool_search"}
              ]
            }
            """
        )

        val result = NativeTools.stripCrossProtocol(body, NativeTools.ORIGIN_CHAT)!!
        val kept = (result.body as JsonObject)["tools"] as JsonArray

        // 无标记声明（含 chat 方言原生工具、Responses 宿主工具、字符串简写、函数工具）全部保留
        assertEquals(7, kept.size)
        assertTrue(kept.contains(obj("""{"type":"function","function":{"name":"bash","parameters":{"type":"object"}}}""")))
        assertTrue(kept.contains(obj("""{"type":"web_search","web_search":{"enable":true}}""")))
        assertTrue(kept.contains(JsonPrimitive("web_search")))
        assertTrue(kept.contains(obj("""{"type":"tool_search"}""")))
        // 来源为 chat（大小写不敏感）的带标记声明保留，标记原样留给后续 strip_internal_fields
        assertTrue(kept.contains(obj("""{"type":"tool_search","_wb_native_tool":"chat"}""")))
        assertTrue(kept.contains(obj("""{"type":"file_search","_wb_native_tool":"CHAT"}""")))
        assertTrue(kept.contains(obj("""{"type":"web_search","_wb_native_tool":"Chat"}""")))

        // 被剔除的只有三个其他来源的带标记声明，原样保留在明细里（标记仍在）
        assertEquals(3, result.downgrade.tools.size)
        assertEquals("responses", NativeTools.originOf(result.downgrade.tools[0]))
        assertEquals("anthropic", NativeTools.originOf(result.downgrade.tools[1]))
        assertEquals("gemini", NativeTools.originOf(result.downgrade.tools[2]))
        assertNull(result.downgrade.choice)
        // 输入对象不被修改
        assertEquals(10, (body["tools"] as JsonArray).size)
    }

    @Test
    fun stripCrossProtocolTreatsWhitespaceOriginAsMismatch() {
        val body = obj("""{"tools":[{"type":"web_search","_wb_native_tool":" chat "},{"type":"web_search","_wb_native_tool":"chat"}]}""")

        val result = NativeTools.stripCrossProtocol(body, NativeTools.ORIGIN_CHAT)!!
        val kept = (result.body as JsonObject)["tools"] as JsonArray

        assertEquals(1, kept.size)
        assertEquals("chat", NativeTools.originOf(kept[0]))
        assertEquals(1, result.downgrade.tools.size)
        assertEquals(" chat ", NativeTools.originOf(result.downgrade.tools[0]))
    }

    @Test
    fun stripCrossProtocolComparesTargetCaseInsensitivelyPerOrigin() {
        val tools = json(
            """
            [
              {"type":"web_search_20250305","name":"web_search","_wb_native_tool":"anthropic"},
              {"type":"web_search","_wb_native_tool":"responses"},
              {"googleSearch":{},"_wb_native_tool":"gemini"}
            ]
            """
        )

        val toAnthropic = NativeTools.stripCrossProtocol(buildJsonObject { put("tools", tools) }, "ANTHROPIC")!!
        val keptAnthropic = (toAnthropic.body as JsonObject)["tools"] as JsonArray
        assertEquals(1, keptAnthropic.size)
        assertEquals("anthropic", NativeTools.originOf(keptAnthropic[0]))
        assertEquals(2, toAnthropic.downgrade.tools.size)

        val toResponses = NativeTools.stripCrossProtocol(buildJsonObject { put("tools", tools) }, "responses")!!
        val keptResponses = (toResponses.body as JsonObject)["tools"] as JsonArray
        assertEquals(1, keptResponses.size)
        assertEquals("responses", NativeTools.originOf(keptResponses[0]))
        assertEquals(2, toResponses.downgrade.tools.size)

        val toGemini = NativeTools.stripCrossProtocol(buildJsonObject { put("tools", tools) }, "GEMINI")!!
        val keptGemini = (toGemini.body as JsonObject)["tools"] as JsonArray
        assertEquals(1, keptGemini.size)
        assertEquals("gemini", NativeTools.originOf(keptGemini[0]))
        assertEquals(2, toGemini.downgrade.tools.size)

        // 目标协议与所有来源都不同：三条全剔，tools 键整体移除
        val toChat = NativeTools.stripCrossProtocol(buildJsonObject { put("tools", tools) }, NativeTools.ORIGIN_CHAT)!!
        assertFalse((toChat.body as JsonObject).containsKey("tools"))
        assertEquals(3, toChat.downgrade.tools.size)
    }

    @Test
    fun stripCrossProtocolWithdrawsChoiceNamingDroppedMarkedTool() {
        val body = buildJsonObject {
            put("model", "m")
            put("tools", json("""[{"type":"web_search","_wb_native_tool":"responses"},{"type":"function","function":{"name":"bash"}}]"""))
            put("tool_choice", obj("""{"type":"function","function":{"name":"web_search"}}"""))
        }

        val result = NativeTools.stripCrossProtocol(body, NativeTools.ORIGIN_CHAT)!!
        val next = result.body as JsonObject

        assertFalse(next.containsKey("tool_choice"))
        assertEquals("它点名的「web_search」是本次被剔除的原生工具", result.downgrade.choice)
        assertEquals(1, result.downgrade.tools.size)
        assertEquals(1, (next["tools"] as JsonArray).size)

        // 无声明被剔、但 choice 本身是原生表达：仍撤掉 choice 并返回结果
        val nativeChoiceBody = buildJsonObject {
            put("tools", json("""[{"type":"function","function":{"name":"bash"}}]"""))
            put("tool_choice", obj("""{"type":"web_search"}"""))
        }
        val nativeChoiceResult = NativeTools.stripCrossProtocol(nativeChoiceBody, NativeTools.ORIGIN_CHAT)!!
        assertTrue(nativeChoiceResult.downgrade.tools.isEmpty())
        assertEquals("它本身指向原生工具（type=web_search）", nativeChoiceResult.downgrade.choice)
        assertFalse((nativeChoiceResult.body as JsonObject).containsKey("tool_choice"))
    }

    // ───────────────────────── 往返 / 上游向量 ─────────────────────────

    @Test
    fun carryThenSameProtocolStripThenRestoreIsLossless() {
        val declarations = listOf<JsonObject>(
            obj("""{"type":"web_search_20250305","name":"web_search","max_uses":5,"allowed_domains":["example.com"],"user_location":{"type":"approximate","city":"Shanghai"}}"""),
            obj("""{"type":"tool_search"}"""),
            obj("""{"type":"file_search","vector_store_ids":["vs_1","vs_2"],"max_num_results":3}"""),
            obj("""{"googleSearch":{},"_wb_cache_control":{"type":"ephemeral"}}"""),
            obj("""{"type":"web_search_20260209","name":"web_search","_wb_is_error":true}"""),
        )
        val origins = listOf(
            NativeTools.ORIGIN_ANTHROPIC,
            NativeTools.ORIGIN_RESPONSES,
            NativeTools.ORIGIN_RESPONSES,
            NativeTools.ORIGIN_GEMINI,
            NativeTools.ORIGIN_ANTHROPIC,
        )

        declarations.zip(origins).forEachIndexed { index, (declaration, origin) ->
            val carried = NativeTools.carry(declaration, origin) as JsonObject
            assertEquals(origin, NativeTools.originOf(carried))

            val body = buildJsonObject {
                put("model", "m")
                put("tools", JsonArray(listOf(carried)))
                put("tool_choice", JsonPrimitive("auto"))
            }

            // 目标协议与来源一致（含 ASCII 大小写不同）：不剔除、不改写，返回 null 快路径
            assertNull(NativeTools.stripCrossProtocol(body, origin))
            assertNull(NativeTools.stripCrossProtocol(body, origin.uppercase()))

            // 同协议出站还原：剥掉全部 _wb_ 暂存字段（含工具对象上原有的其它 _wb_ 字段）
            val restored = NativeTools.restore(carried)
            assertFalse((restored as JsonObject).keys.any { it.startsWith("_wb_") })
            val expected = JsonObject(declaration.filterKeys { !it.startsWith("_wb_") })
            assertEquals(expected, restored)
            if (index < 3) {
                // 原声明本就不带 _wb_ 字段：逐字回到原声明
                assertEquals(declaration, restored)
            }
        }
    }

    @Test
    fun upstreamGeminiCarryOriginAndCrossProtocolStripVector() {
        // gemini/tests.rs:174, 223-224, 259-261
        val declared = listOf(
            obj("""{"type":"function","function":{"name":"f1","parameters":{"type":"object","properties":{}}}}"""),
            NativeTools.carry(obj("""{"googleSearch":{}}"""), NativeTools.ORIGIN_GEMINI),
            NativeTools.carry(obj("""{"type":"web_search_20250305","name":"web_search"}"""), NativeTools.ORIGIN_ANTHROPIC),
        )

        assertEquals(NativeTools.ORIGIN_GEMINI, NativeTools.originOf(declared[1]))
        assertEquals(NativeTools.ORIGIN_ANTHROPIC, NativeTools.originOf(declared[2]))

        val body = buildJsonObject {
            put("model", "gemini-3-pro")
            put("tools", JsonArray(declared))
        }

        // 仅保留 Gemini 原生工具（与函数工具），剔除 Anthropic 跨协议原生工具
        val result = NativeTools.stripCrossProtocol(body, NativeTools.ORIGIN_GEMINI)!!
        val tools = (result.body as JsonObject)["tools"] as JsonArray
        assertEquals(2, tools.size)
        assertEquals(declared[0], tools[0])
        assertEquals(declared[1], tools[1])
        assertTrue((tools[1] as JsonObject).containsKey("googleSearch"))
        assertEquals(1, result.downgrade.tools.size)
        assertEquals(NativeTools.ORIGIN_ANTHROPIC, NativeTools.originOf(result.downgrade.tools[0]))

        // 保留的 Gemini 声明仍带标记（还原由同协议出站 restore 负责）
        assertEquals(obj("""{"googleSearch":{}}"""), NativeTools.restore(tools[1]))
    }

    // ───────────────────────── 日志标签 / describe ─────────────────────────

    @Test
    fun toolKindLabelMatchesUpstreamToolPlanFormatting() {
        assertEquals("bash", NativeTools.toolKindLabel(obj("""{"type":"function","function":{"name":"bash","parameters":{"type":"object"}}}""")))
        assertEquals("bash", NativeTools.toolKindLabel(obj("""{"type":"function","name":"bash","parameters":{"type":"object"}}""")))
        assertEquals("bash", NativeTools.toolKindLabel(obj("""{"name":"bash","parameters":{"type":"object"}}""")))
        assertEquals("inner", NativeTools.toolKindLabel(obj("""{"type":"function","name":"","function":{"name":"inner"}}""")))
        assertEquals("nested", NativeTools.toolKindLabel(obj("""{"function":{"name":"nested"}}""")))
        assertEquals("web_search", NativeTools.toolKindLabel(obj("""{"type":"web_search"}""")))
        assertEquals("web_search_20250305:web_search", NativeTools.toolKindLabel(obj("""{"type":"web_search_20250305","name":"web_search"}""")))
        assertEquals("custom:x", NativeTools.toolKindLabel(obj("""{"type":"custom","name":"x"}""")))
        assertEquals("function", NativeTools.toolKindLabel(obj("""{"type":"function"}""")))
        assertEquals("function", NativeTools.toolKindLabel(obj("""{"type":"function","function":{}}""")))
        // 非字符串值按 JS String(value) 语义
        assertEquals("123", NativeTools.toolKindLabel(obj("""{"type":123}""")))
        assertEquals("42", NativeTools.toolKindLabel(obj("""{"type":"function","name":42}""")))
        // 字符串简写 trim 后自身
        assertEquals("web_search", NativeTools.toolKindLabel(JsonPrimitive(" web_search ")))
        assertEquals("未命名工具", NativeTools.toolKindLabel(JsonPrimitive("")))
        assertEquals("未命名工具", NativeTools.toolKindLabel(JsonPrimitive("   ")))
        // 没有 type / name：非 _wb_ 对象键按字典序（serde_json BTreeMap）用 + 连接
        assertEquals("未命名工具", NativeTools.toolKindLabel(obj("""{"_wb_native_tool":"responses"}""")))
        assertEquals("未命名工具", NativeTools.toolKindLabel(obj("""{}""")))
        assertEquals("alpha+zeta", NativeTools.toolKindLabel(obj("""{"zeta":1,"alpha":2}""")))
        assertEquals("a+b", NativeTools.toolKindLabel(obj("""{"_wb_native_tool":"gemini","b":1,"a":2,"_wb_is_error":true}""")))
        // 非对象 / 非字符串的其它类型
        assertEquals("未命名工具", NativeTools.toolKindLabel(JsonPrimitive(5)))
        assertEquals("未命名工具", NativeTools.toolKindLabel(JsonPrimitive(true)))
        assertEquals("未命名工具", NativeTools.toolKindLabel(JsonNull))
        assertEquals("未命名工具", NativeTools.toolKindLabel(JsonArray(listOf(JsonPrimitive("x")))))
    }

    @Test
    fun describeFormatsDroppedToolsReasonProviderAndChoice() {
        val dropped = listOf<JsonElement>(
            obj("""{"type":"web_search"}"""),
            obj("""{"type":"web_search_20250305","name":"web_search"}"""),
        )
        val toolsOnly = NativeTools.Downgrade(dropped, null)

        assertEquals(
            "⚠️ 剔除原生（服务端执行）工具声明 2 条：web_search, web_search_20250305:web_search",
            toolsOnly.describe(),
        )
        assertEquals(
            """⚠️ 剔除原生（服务端执行）工具声明 2 条：web_search, web_search_20250305:web_search（本上游只承载 type:"function" 的函数工具）；provider=catpaw""",
            toolsOnly.describe(provider = "catpaw", reason = """本上游只承载 type:"function" 的函数工具"""),
        )

        val choiceOnly = NativeTools.Downgrade(emptyList(), "它本身指向原生工具（type=web_search）")
        assertEquals(
            "⚠️ 撤掉 tool_choice（它本身指向原生工具（type=web_search））",
            choiceOnly.describe(),
        )
        // tools 为空时 reason 不出现（上游只在 tools 非空分支拼 reason）
        assertEquals(
            "⚠️ 撤掉 tool_choice（它本身指向原生工具（type=web_search））；provider=p1",
            choiceOnly.describe(provider = "p1", reason = "tools 为空时 reason 不出现"),
        )

        val both = NativeTools.Downgrade(
            listOf(obj("""{"type":"tool_search"}""")),
            "它点名的「tool_search」是本次被剔除的原生工具",
        )
        assertEquals(
            """⚠️ 剔除原生（服务端执行）工具声明 1 条：tool_search（本上游只承载 type:"function" 的函数工具）；连带撤掉 tool_choice（它点名的「tool_search」是本次被剔除的原生工具）；provider=openai""",
            both.describe(provider = "openai", reason = """本上游只承载 type:"function" 的函数工具"""),
        )

        assertEquals("", NativeTools.Downgrade(emptyList(), null).describe())
        assertEquals("；provider=only-provider", NativeTools.Downgrade(emptyList(), null).describe(provider = "only-provider"))
    }

    // ───────────────────────── 不可变性与空/非对象输入 ─────────────────────────

    @Test
    fun transformsNeverMutateTheInputBody() {
        val tools = json(
            """[{"type":"function","function":{"name":"bash"}},{"type":"web_search","_wb_native_tool":"responses"}]"""
        )
        val body = buildJsonObject {
            put("model", "m")
            put("tools", tools)
            put("tool_choice", JsonPrimitive("web_search"))
        }
        val before = body.toString()

        val result = NativeTools.stripCrossProtocol(body, NativeTools.ORIGIN_CHAT)!!
        assertEquals(before, body.toString())
        assertEquals(2, (body["tools"] as JsonArray).size)
        assertEquals(JsonPrimitive("web_search"), body["tool_choice"])
        val next = result.body as JsonObject
        assertEquals(1, (next["tools"] as JsonArray).size)
        assertFalse(next.containsKey("tool_choice"))
        assertEquals("它点名的「web_search」是本次被剔除的原生工具", result.downgrade.choice)

        // downgrade 同样不改输入（它把带标记的声明也当作原生）
        val downgraded = NativeTools.downgrade(body)!!
        assertEquals(before, body.toString())
        // 第一条是 type:"function" 的嵌套函数工具，downgrade 只剔原生声明，因此只剩一条被剔除。
        assertEquals(1, downgraded.downgrade.tools.size)
        assertEquals("web_search", text((downgraded.downgrade.tools[0] as JsonObject)["type"]))
        assertEquals(1, ((downgraded.body as JsonObject)["tools"] as JsonArray).size)
        assertFalse((downgraded.body as JsonObject).containsKey("tool_choice"))
    }

    @Test
    fun nonObjectBodiesAndEmptyToolArraysAreHandled() {
        assertNull(NativeTools.stripCrossProtocol(JsonPrimitive("web_search"), NativeTools.ORIGIN_CHAT))
        assertNull(
            NativeTools.stripCrossProtocol(
                JsonArray(listOf(obj("""{"type":"web_search","_wb_native_tool":"responses"}"""))),
                NativeTools.ORIGIN_CHAT,
            )
        )
        assertNull(NativeTools.stripCrossProtocol(obj("""{"model":"m","tools":[]}"""), NativeTools.ORIGIN_CHAT))
        assertNull(NativeTools.downgrade(obj("""{"model":"m","tools":[]}""")))

        // tools 为空数组、但 tool_choice 本身是原生表达 → 仅撤 choice，空 tools 保留
        val result = NativeTools.stripCrossProtocol(
            buildJsonObject {
                put("tools", JsonArray(emptyList()))
                put("tool_choice", obj("""{"type":"web_search"}"""))
            },
            NativeTools.ORIGIN_CHAT,
        )!!
        assertTrue(result.downgrade.tools.isEmpty())
        assertEquals("它本身指向原生工具（type=web_search）", result.downgrade.choice)
        val next = result.body as JsonObject
        assertEquals(JsonArray(emptyList()), next["tools"])
        assertFalse(next.containsKey("tool_choice"))

        // tool_choice 显式为 null：不冲突、原样保留
        val nullChoice = NativeTools.stripCrossProtocol(
            obj("""{"tools":[{"type":"web_search","_wb_native_tool":"responses"}],"tool_choice":null}"""),
            NativeTools.ORIGIN_CHAT,
        )!!
        assertNull(nullChoice.downgrade.choice)
        assertEquals(1, nullChoice.downgrade.tools.size)
        assertTrue((nullChoice.body as JsonObject).containsKey("tool_choice"))
        assertEquals(JsonNull, (nullChoice.body as JsonObject)["tool_choice"])
    }
}
