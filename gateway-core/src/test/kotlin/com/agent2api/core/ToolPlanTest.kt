package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Behavioral tests for [ToolPlan] / [ToolNames] / [ToolName] (upstream
 * `core/protocol/tool_plan.rs` + `tool_plan/names.rs`, Agent2API v3.7.6). Upstream ships
 * no `#[cfg(test)]` in those files, so the tests port the documented behavior and cover
 * the edge cases callers depend on: collisions, invalid names, missing fields,
 * ordering, history allocation, aliases and round-tripping.
 */
class ToolPlanTest {

    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    private fun plan(request: String, logs: MutableList<String>? = null): ToolPlan =
        ToolPlan.planTools(json(request)) { _, message -> logs?.add(message) }

    private fun decl(plan: ToolPlan, index: Int): JsonObject = plan.declarations[index] as JsonObject

    /** Mirrors upstream `declaration_name`: nested function declarations carry the wire name
     *  in `function.name` (a stale top-level `name` on mixed declarations is not rewritten). */
    private fun declName(plan: ToolPlan, index: Int): String {
        val d = decl(plan, index)
        val fn = if (ToolPlan.isNestedFunction(d)) d["function"] as? JsonObject else null
        return ((fn ?: d)["name"] as? JsonPrimitive)?.content ?: ""
    }

    private fun functionOf(tool: JsonObject): JsonObject = tool["function"] as JsonObject

    private fun text(obj: JsonObject, key: String): String = (obj[key] as JsonPrimitive).content

    // ------------------------------------------------------------ plain declarations

    @Test
    fun `plan keeps declaration order and copies tool fields`() {
        val plan = plan(
            """{"tools":[
                 {"type":"function","name":"regular","description":"a"},
                 {"type":"custom","name":"freeform","description":"b"},
                 {"name":"flat","description":"c"}
               ]}""",
        )
        assertEquals(3, plan.declarations.size)
        assertEquals("regular", declName(plan, 0))
        assertEquals("a", text(decl(plan, 0), "description"))
        assertEquals("freeform", declName(plan, 1))
        assertEquals("custom", text(decl(plan, 1), "type"))
        assertEquals("b", text(decl(plan, 1), "description"))
        assertEquals("flat", declName(plan, 2))
    }

    @Test
    fun `plan leaves valid names unchanged`() {
        val plan = plan("""{"tools":[{"name":"A1-_z"},{"name":"ns__child"}]}""")
        assertEquals("A1-_z", declName(plan, 0))
        assertEquals("ns__child", declName(plan, 1))
    }

    @Test
    fun `plan renames invalid names with hashed preferred name`() {
        val plan = plan("""{"tools":[{"type":"function","name":"工具"}]}""")
        assertEquals("____2bc5336c583df7ba", declName(plan, 0))
        assertEquals(ToolName("", "工具").preferred(), declName(plan, 0))
    }

    @Test
    fun `plan renames name longer than 64 bytes`() {
        val longName = "a".repeat(65)
        val plan = plan("""{"tools":[{"type":"function","name":"$longName"}]}""")
        val expected = "a".repeat(46) + "__ed931513e7b126c0"
        assertEquals(expected, declName(plan, 0))
        assertEquals(64, declName(plan, 0).length)
    }

    @Test
    fun `plan renames names with whitespace or punctuation`() {
        val plan = plan("""{"tools":[{"name":"my tool"},{"name":"weird name!"}]}""")
        assertEquals("my_tool__89dc20fac0feddd9", declName(plan, 0))
        assertEquals("weird_name___4a86392568b47ace", declName(plan, 1))
    }

    @Test
    fun `hashed names match upstream vectors`() {
        val cases = listOf(
            Triple("", "a".repeat(65), "a".repeat(46) + "__ed931513e7b126c0"),
            Triple("", "my tool", "my_tool__89dc20fac0feddd9"),
            Triple("mcp", "search docs", "mcp__search_docs__f28a9c0522b7fc50"),
            Triple("a", "b__c", "a__b__c__d402d6fc487f1c5c"),
            Triple("", "weird name!", "weird_name___4a86392568b47ace"),
            Triple("mcp", "x".repeat(65), "mcp__" + "x".repeat(41) + "__0fc10b1c0b69f82c"),
            Triple("", "工具", "____2bc5336c583df7ba"),
            Triple("a__b", "c", "a__b__c__547d0ccac3dffd9a"),
        )
        for ((namespace, name, expected) in cases) {
            assertEquals("$namespace|$name", expected, ToolName(namespace, name).hashed(0))
        }
        assertNotEquals(
            ToolName("mcp", "search docs").hashed(0),
            ToolName("mcp", "search docs").hashed(1),
        )
    }

    @Test
    fun `hashed names are stable and 64 bytes or shorter`() {
        val name = "写 文件"
        val first = ToolName("", name).hashed(0)
        val second = ToolName("", name).hashed(0)
        assertEquals(first, second)
        assertTrue(first.length <= 64)
        assertTrue(first.matches(Regex("^_{6}[0-9a-f]{16}$")))
    }

    @Test
    fun `dedupes same identity keeping later declaration`() {
        val plan = plan(
            """{"tools":[
                 {"type":"function","name":"dup","description":"first"},
                 {"type":"function","name":"dup","function":{"name":"dup","description":"second","parameters":{"type":"object","properties":{}}}}
               ]}""",
        )
        assertEquals(1, plan.declarations.size)
        assertTrue(decl(plan, 0).containsKey("function"))
        assertEquals("second", text(functionOf(decl(plan, 0)), "description"))
    }

    @Test
    fun `dedupes identical unnamed non-callable declarations`() {
        val plan = plan(
            """{"tools":[
                 {"type":"web_search_preview"},
                 {"type":"web_search_preview"},
                 {"type":"other"}
               ]}""",
        )
        assertEquals(2, plan.declarations.size)
    }

    @Test
    fun `empty or malformed tools input produces expected declarations`() {
        assertEquals(0, ToolPlan.planTools(null).declarations.size)
        assertEquals(0, plan("{}").declarations.size)
        assertEquals(0, plan("""{"tools":"nope"}""").declarations.size)
        // Non-object tools have no name; upstream keeps them as unnamed declarations,
        // deduped by exact JSON equality (5, "function", null are all distinct).
        assertEquals(3, plan("""{"tools":[5,"function",null]}""").declarations.size)
        assertEquals(1, plan("""{"tools":[5,5]}""").declarations.size)
    }

    // ------------------------------------------------------------------- namespaces

    @Test
    fun `namespace flattens children with prefixed name and group description`() {
        val plan = plan(
            """{"tools":[{"type":"namespace","name":"mcp","description":"MCP tools","tools":[
                 {"type":"function","name":"search","function":{"name":"search","description":"old","parameters":{"type":"object","properties":{}}}},
                 {"name":"flat","description":"x"}
               ]}]}""",
        )
        assertEquals(2, plan.declarations.size)

        val nested = decl(plan, 0)
        assertFalse(nested.containsKey("namespace"))
        assertEquals("mcp__search", declName(plan, 0))
        val fn = functionOf(nested)
        assertEquals("mcp__search", text(fn, "name"))
        assertEquals("old\n\n[所属分组 `mcp`] MCP tools", text(fn, "description"))

        val flat = decl(plan, 1)
        assertEquals("mcp__flat", declName(plan, 1))
        assertEquals("x\n\n[所属分组 `mcp`] MCP tools", text(flat, "description"))
    }

    @Test
    fun `namespace without description does not append a group note`() {
        val plan = plan(
            """{"tools":[{"type":"namespace","name":"ns","tools":[{"name":"t","description":"d"}]}]}""",
        )
        assertEquals("d", text(decl(plan, 0), "description"))
    }

    @Test
    fun `namespace strips defer_loading from top level and function body`() {
        val plan = plan(
            """{"type":"namespace","name":"ns","tools":[
                 {"type":"function","defer_loading":true,"name":"t",
                  "function":{"name":"t","defer_loading":true,"parameters":{"type":"object","properties":{}}}}
               ]}""".let { "{\"tools\":[$it]}" },
        )
        val tool = decl(plan, 0)
        assertFalse(tool.containsKey("defer_loading"))
        assertFalse(functionOf(tool).containsKey("defer_loading"))
        assertEquals("ns__t", declName(plan, 0))
    }

    @Test
    fun `namespace skips nested namespaces and unnamed children with a log`() {
        val logs = mutableListOf<String>()
        val plan = plan(
            """{"tools":[{"type":"namespace","name":"outer","tools":[
                 {"type":"namespace","name":"inner","tools":[{"name":"x"}]},
                 {"name":""},
                 {"type":"function","name":"ok"}
               ]}]}""",
            logs,
        )
        assertEquals(1, plan.declarations.size)
        assertEquals("outer__ok", declName(plan, 0))
        assertEquals(1, logs.size)
        assertEquals("⚠️ 嵌套 namespace 无法展开，已跳过：inner", logs[0])
    }

    @Test
    fun `namespace without tools is dropped`() {
        val plan = plan("""{"tools":[{"type":"namespace","name":"empty"},{"name":"kept"}]}""")
        assertEquals(1, plan.declarations.size)
        assertEquals("kept", declName(plan, 0))
    }

    @Test
    fun `namespaced tool colliding with reserved flat name gets hashed attempt`() {
        val plan = plan(
            """{"tools":[
                 {"name":"ns__a__b"},
                 {"type":"namespace","name":"ns","tools":[{"name":"a__b"}]}
               ]}""",
        )
        assertEquals("ns__a__b", declName(plan, 0))
        assertTrue(declName(plan, 1).matches(Regex("^ns__a__b__[0-9a-f]{16}$")))
    }

    @Test
    fun `namespaced tool preferred name is namespace double underscore name`() {
        val plan = plan(
            """{"tools":[{"type":"namespace","name":"mcp","tools":[{"name":"search"}]}]}""",
        )
        assertEquals("mcp__search", declName(plan, 0))
    }

    // -------------------------------------------------------------- additional_tools

    @Test
    fun `additional_tools items merge after declared tools and later duplicates replace`() {
        val plan = plan(
            """{"tools":[{"name":"a","description":"first"}],
                "input":[
                  {"type":"additional_tools","tools":[{"name":"b"},{"name":"a","description":"second"}]},
                  {"type":"additional_tools","tools":[{"type":"namespace","name":"ns","tools":[{"name":"c"}]}]},
                  {"type":"message","role":"user","content":"ignore"}
                ]}""",
        )
        assertEquals(listOf("a", "b", "ns__c"), plan.declarations.map { (it as JsonObject)["name"]!!.jsonPrimitive.content })
        assertEquals("second", text(decl(plan, 0), "description"))
    }

    @Test
    fun `additional_tools accepts case insensitive type`() {
        val plan = plan(
            """{"input":[{"type":"Additional_Tools","tools":[{"name":"x"}]}]}""",
        )
        assertEquals("x", declName(plan, 0))
    }

    @Test
    fun `additional_tools with only names logs a warning`() {
        val logs = mutableListOf<String>()
        val plan = plan(
            """{"input":[{"type":"additional_tools","tool_names":["x","y"]}]}""",
            logs,
        )
        assertEquals(0, plan.declarations.size)
        assertEquals(1, logs.size)
        assertEquals("⚠️ additional_tools 只给了工具名、没有定义，无法转发：x, y", logs[0])
    }

    @Test
    fun `additional_tools without tools or names is ignored`() {
        val logs = mutableListOf<String>()
        val plan = plan("""{"input":[{"type":"additional_tools"},{"type":"message","content":"hi"}]}""", logs)
        assertEquals(0, plan.declarations.size)
        assertTrue(logs.isEmpty())
    }

    @Test
    fun `input object is inspected for additional_tools`() {
        val plan = plan(
            """{"input":{"type":"additional_tools","tools":[{"name":"x"}]}}""",
        )
        assertEquals(1, plan.declarations.size)
        assertEquals("x", declName(plan, 0))
    }

    // --------------------------------------------------------------------- history

    @Test
    fun `history allocates wire name for undeclared call identity`() {
        val plan = plan(
            """{"input":[{"type":"custom_tool_call","name":"exec","namespace":"shell","input":"pwd"}]}""",
        )
        val call = json("""{"type":"custom_tool_call","name":"exec","namespace":"shell"}""")
        assertEquals("shell__exec", plan.callName(call).getOrThrow())
    }

    @Test
    fun `bare name resolves through alias to namespaced tool`() {
        val plan = plan(
            """{"tools":[{"type":"namespace","name":"ns1","tools":[{"name":"search"}]}]}""",
        )
        val call = json("""{"type":"function_call","name":"search"}""")
        assertEquals("ns1__search", plan.callName(call).getOrThrow())
    }

    @Test
    fun `ambiguous bare name fails with upstream message`() {
        val plan = plan(
            """{"tools":[
                 {"type":"namespace","name":"ns1","tools":[{"name":"search"}]},
                 {"type":"namespace","name":"ns2","tools":[{"name":"search"}]}
               ]}""",
        )
        val result = plan.callName(json("""{"type":"function_call","name":"search"}"""))
        result.onSuccess { fail("expected ambiguity failure, got $it") }
        val error = result.exceptionOrNull()!!.message!!
        assertEquals("工具名称「search」对应多个声明，请保留原始工具名和 namespace 字段", error)
    }

    @Test
    fun `call name of unnamed item is empty string`() {
        assertEquals("", plan("""{"tools":[{"name":"a"}]}""").callName(json("""{"type":"function_call"}""")).getOrThrow())
    }

    @Test
    fun `call name falls back to nested function name and namespace`() {
        val plan = plan("""{"tools":[{"name":"a"}]}""")
        val call = json("""{"type":"function_call","function":{"name":"ghost"}}""")
        assertEquals("ghost", plan.callName(call).getOrThrow())
    }

    @Test
    fun `call name resolves declared custom tool wire name`() {
        val plan = plan("""{"tools":[{"type":"custom","name":"exec"}]}""")
        assertEquals("exec", plan.callName(json("""{"type":"custom_tool_call","name":"exec"}""")).getOrThrow())
    }

    // --------------------------------------------------------------------- restore

    @Test
    fun `restore rewrites name and adds namespace`() {
        val plan = plan(
            """{"tools":[{"type":"namespace","name":"mcp","tools":[{"name":"search"}]}]}""",
        )
        val item = json("""{"type":"function_call","name":"mcp__search","arguments":"{}"}""")
        val restored = plan.restoreCall(item, "mcp__search") as JsonObject
        assertEquals("search", text(restored, "name"))
        assertEquals("mcp", text(restored, "namespace"))
        assertEquals("{}", text(restored, "arguments"))
    }

    @Test
    fun `restore removes namespace for plain tool`() {
        val plan = plan("""{"tools":[{"name":"plain"}]}""")
        val item = json("""{"type":"function_call","name":"plain","namespace":"leftover"}""")
        val restored = plan.restoreCall(item, "plain") as JsonObject
        assertEquals("plain", text(restored, "name"))
        assertFalse(restored.containsKey("namespace"))
    }

    @Test
    fun `restore unknown wire name leaves item untouched`() {
        val plan = plan("""{"tools":[{"name":"plain"}]}""")
        val item = json("""{"type":"function_call","name":"unknown","arguments":"{}"}""")
        val restored = plan.restoreCall(item, "unknown") as JsonObject
        assertEquals("unknown", text(restored, "name"))
        assertFalse(restored.containsKey("namespace"))
        assertEquals("{}", text(restored, "arguments"))
    }

    @Test
    fun `static restore call delegates to plan`() {
        val plan = plan("""{"tools":[{"name":"plain"}]}""")
        val item = json("""{"name":"plain"}""")
        val restored = ToolPlan.restoreCall(item, "plain", plan) as JsonObject
        assertEquals("plain", text(restored, "name"))
    }

    // ------------------------------------------------------------------ tool_kind_label

    @Test
    fun `tool kind label covers string declaration`() {
        assertEquals("web_search", ToolPlan.toolKindLabel(json("\"  web_search  \"")))
        assertEquals("未命名工具", ToolPlan.toolKindLabel(json("\"   \"")))
    }

    @Test
    fun `tool kind label covers named and unnamed objects`() {
        // Upstream returns `kind:name` for every non-`function` kind (confirmed in tool_plan.rs:280-284).
        assertEquals("namespace:ns", ToolPlan.toolKindLabel(json("""{"type":"namespace","name":"ns"}""")))
        assertEquals("exec", ToolPlan.toolKindLabel(json("""{"name":"exec"}""")))
        assertEquals("f", ToolPlan.toolKindLabel(json("""{"type":"function","name":"f"}""")))
        assertEquals("f", ToolPlan.toolKindLabel(json("""{"type":"FUNCTION","name":"f"}""")))
        assertEquals("custom:exec", ToolPlan.toolKindLabel(json("""{"type":"custom","name":"exec"}""")))
        // Upstream formats the raw kind text (tool_plan.rs:283), so case is preserved.
        assertEquals("CUSTOM:exec", ToolPlan.toolKindLabel(json("""{"type":"CUSTOM","name":"exec"}""")))
        assertEquals("nf", ToolPlan.toolKindLabel(json("""{"function":{"name":"nf"}}""")))
        assertEquals("x", ToolPlan.toolKindLabel(json("""{"type":"x","name":""}""")))
        assertEquals("x", ToolPlan.toolKindLabel(json("""{"type":"x"}""")))
    }

    @Test
    fun `tool kind label falls back to key list ignoring internal keys`() {
        assertEquals("未命名工具", ToolPlan.toolKindLabel(json("{}")))
        assertEquals("a+b", ToolPlan.toolKindLabel(json("""{"a":1,"b":2}""")))
        assertEquals("未命名工具", ToolPlan.toolKindLabel(json("""{"_wb_internal":1}""")))
        assertEquals("real", ToolPlan.toolKindLabel(json("""{"_wb_internal":1,"real":2}""")))
        assertEquals("未命名工具", ToolPlan.toolKindLabel(json("5")))
        assertEquals("未命名工具", ToolPlan.toolKindLabel(null))
    }

    // ------------------------------------------------------------- nested / flat helpers

    @Test
    fun `is nested function requires function type and key`() {
        assertTrue(ToolPlan.isNestedFunction(json("""{"type":"function","function":{}}""")))
        assertTrue(ToolPlan.isNestedFunction(json("""{"type":"FUNCTION","function":null}""")))
        assertFalse(ToolPlan.isNestedFunction(json("""{"type":"function"}""")))
        assertFalse(ToolPlan.isNestedFunction(json("""{"type":"custom","function":{}}""")))
        assertFalse(ToolPlan.isNestedFunction(json("\"function\"")))
        assertFalse(ToolPlan.isNestedFunction(null))
    }

    @Test
    fun `nested from flat builds chat function declaration`() {
        val flat = json(
            """{"type":"function","name":"f","description":"d","strict":true,
                "parameters":{"type":"object","properties":{"x":{"type":"string"}}}}""",
        )
        val nested = ToolPlan.nestedFromFlat(flat)!!.jsonObject
        assertEquals("function", nested["type"]!!.jsonPrimitive.content)
        val fn = nested["function"]!!.jsonObject
        assertEquals("f", text(fn, "name"))
        assertEquals("d", text(fn, "description"))
        assertEquals("true", text(fn, "strict"))
        assertEquals("object", text(fn["parameters"]!!.jsonObject, "type"))
    }

    @Test
    fun `nested from flat defaults parameters and omits falsy description`() {
        val nested = ToolPlan.nestedFromFlat(json("""{"name":"f"}"""))!!.jsonObject
        val fn = nested["function"]!!.jsonObject
        assertEquals("object", text(fn["parameters"]!!.jsonObject, "type"))
        assertFalse(fn.containsKey("description"))
        assertFalse(fn.containsKey("strict"))
    }

    @Test
    fun `nested from flat treats null parameters as absent`() {
        val nested = ToolPlan.nestedFromFlat(json("""{"name":"f","parameters":null}"""))!!.jsonObject
        val parameters = nested["function"]!!.jsonObject["parameters"]!!.jsonObject
        assertEquals("object", text(parameters, "type"))
    }

    @Test
    fun `nested from flat keeps strict when present even if null or false`() {
        for (raw in listOf(
            """{"name":"f","strict":null}""",
            """{"name":"f","strict":false}""",
        )) {
            val fn = ToolPlan.nestedFromFlat(json(raw))!!.jsonObject["function"]!!.jsonObject
            assertTrue(raw, fn.containsKey("strict"))
        }
    }

    @Test
    fun `nested from flat requires a name`() {
        assertNull(ToolPlan.nestedFromFlat(json("""{"type":"function"}""")))
        assertNull(ToolPlan.nestedFromFlat(json("\"f\"")))
        assertNull(ToolPlan.nestedFromFlat(null))
    }
}
