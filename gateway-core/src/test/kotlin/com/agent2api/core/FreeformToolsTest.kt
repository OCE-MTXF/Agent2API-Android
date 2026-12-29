package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavioral tests for [FreeformTools] (upstream `core/protocol/freeform.rs`, v3.7.6).
 * Upstream ships no `#[cfg(test)]` in freeform.rs, so these port its documented contract
 * plus the edge cases the protocol relies on (invalid names, missing fields, parse failures,
 * round-tripping).
 */
class FreeformToolsTest {

    private fun json(text: String) = Json.parseToJsonElement(text)

    // ---------------------------------------------------------------- is_custom_tool

    @Test
    fun `custom type is ascii case insensitive`() {
        for (value in listOf("custom", "CUSTOM", "Custom", "cUsToM")) {
            assertTrue(value, FreeformTools.isCustomTool(json("""{"type":"$value","name":"x"}""")))
        }
        for (value in listOf("function", "namespace", "tool", "customized", "custom ", "")) {
            assertFalse(value, FreeformTools.isCustomTool(json("""{"type":"$value","name":"x"}""")))
        }
        assertFalse(FreeformTools.isCustomTool(json("""{"name":"x"}""")))
        assertFalse(FreeformTools.isCustomTool(JsonPrimitive("custom")))
        assertFalse(FreeformTools.isCustomTool(null))
    }

    // ----------------------------------------------------------- downgrade_custom_tool

    @Test
    fun `downgrade yields chat function with single input string parameter`() {
        val tool = json("""{"type":"custom","name":"exec","description":"run code"}""").jsonObject
        val downgraded = FreeformTools.downgradeCustomTool(tool)!!
        assertEquals("function", downgraded["type"]!!.jsonPrimitive.content)
        val function = downgraded["function"]!!.jsonObject
        assertEquals("exec", function["name"]!!.jsonPrimitive.content)
        assertEquals("run code${FreeformTools.FREEFORM_HINT}", function["description"]!!.jsonPrimitive.content)
        val parameters = function["parameters"]!!.jsonObject
        assertEquals("object", parameters["type"]!!.jsonPrimitive.content)
        val input = parameters["properties"]!!.jsonObject["input"]!!.jsonObject
        assertEquals("string", input["type"]!!.jsonPrimitive.content)
        assertEquals(FreeformTools.FIELD_DESCRIPTION, input["description"]!!.jsonPrimitive.content)
        val required = parameters["required"]!!.jsonArray
        assertEquals(1, required.size)
        assertEquals("input", required[0].jsonPrimitive.content)
    }

    @Test
    fun `downgrade advertises only the input field`() {
        val downgraded = FreeformTools.downgradeCustomTool(json("""{"type":"custom","name":"t"}"""))!!
        val properties = downgraded["function"]!!.jsonObject["parameters"]!!.jsonObject["properties"]!!.jsonObject
        assertEquals(setOf("input"), properties.keys)
    }

    @Test
    fun `downgrade without name returns null`() {
        assertNull(FreeformTools.downgradeCustomTool(json("""{"type":"custom"}""")))
        assertNull(FreeformTools.downgradeCustomTool(json("""{"type":"custom","name":""}""")))
        assertNull(FreeformTools.downgradeCustomTool(json("""{"type":"custom","name":null}""")))
    }

    @Test
    fun `downgrade without description still carries the freeform hint`() {
        val downgraded = FreeformTools.downgradeCustomTool(json("""{"type":"custom","name":"t"}"""))!!
        val description = downgraded["function"]!!.jsonObject["description"]!!.jsonPrimitive.content
        assertEquals(FreeformTools.FREEFORM_HINT, description)
        assertTrue(description.contains("自由文本工具"))
        assertTrue(description.contains("input"))
    }

    @Test
    fun `downgrade keeps declared name verbatim even when it is not a wire-safe name`() {
        // Downgrade does not sanitize: the plan-level rename happens before this step.
        val downgraded = FreeformTools.downgradeCustomTool(json("""{"type":"custom","name":"bad name"}"""))!!
        assertEquals("bad name", downgraded["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
    }

    @Test
    fun `downgrade stringifies non-string description values`() {
        val downgraded = FreeformTools.downgradeCustomTool(json("""{"type":"custom","name":"t","description":42}"""))!!
        assertEquals("42${FreeformTools.FREEFORM_HINT}", downgraded["function"]!!.jsonObject["description"]!!.jsonPrimitive.content)
    }

    @Test
    fun `downgrade embeds grammar syntax and definition verbatim`() {
        val tool = json(
            """{"type":"custom","name":"mysql","description":"db", "format":{"type":"grammar","syntax":"mysql","definition":"SELECT ?"}}""",
        ).jsonObject
        val description = FreeformTools.downgradeCustomTool(tool)!!["function"]!!.jsonObject["description"]!!.jsonPrimitive.content
        assertEquals(
            "db${FreeformTools.FREEFORM_HINT}\n\n[输入语法] input 必须符合以下 mysql 文法：\nSELECT ?",
            description,
        )
    }

    @Test
    fun `downgrade grammar defaults syntax to lark`() {
        val tool = json("""{"type":"custom","name":"g","format":{"type":"grammar","definition":"x"}}""").jsonObject
        val description = FreeformTools.downgradeCustomTool(tool)!!["function"]!!.jsonObject["description"]!!.jsonPrimitive.content
        assertTrue(description.contains("lark"))
    }

    @Test
    fun `downgrade ignores format without definition and non-object format`() {
        for (tool in listOf(
            """{"type":"custom","name":"a","format":{"type":"grammar"}}""",
            """{"type":"custom","name":"a","format":{"definition":""}}""",
            """{"type":"custom","name":"a","format":"grammar"}""",
        )) {
            val description = FreeformTools.downgradeCustomTool(json(tool))!!["function"]!!.jsonObject["description"]!!.jsonPrimitive.content
            assertFalse(tool, description.contains("[输入语法]"))
        }
    }

    @Test
    fun `downgrade accepts uppercase type`() {
        val downgraded = FreeformTools.downgradeCustomTool(json("""{"type":"CUSTOM","name":"x"}"""))!!
        assertEquals("function", downgraded["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun `downgrade of unnamed-like non-object tool is null`() {
        assertNull(FreeformTools.downgradeCustomTool(json("\"custom\"")))
        assertNull(FreeformTools.downgradeCustomTool(null))
    }

    // -------------------------------------------------------------- unwrap_freeform_input

    @Test
    fun `unwrap blank arguments to empty input`() {
        assertEquals("", FreeformTools.unwrapFreeformInput(""))
        assertEquals("", FreeformTools.unwrapFreeformInput("   "))
        assertEquals("", FreeformTools.unwrapFreeformInput("\n\t "))
    }

    @Test
    fun `unwrap object input string field`() {
        assertEquals("hello", FreeformTools.unwrapFreeformInput("""{"input":"hello"}"""))
        assertEquals("hello", FreeformTools.unwrapFreeformInput("""  {"input": "hello"}  """))
    }

    @Test
    fun `unwrap empty object is empty input`() {
        assertEquals("", FreeformTools.unwrapFreeformInput("{}"))
        assertEquals("", FreeformTools.unwrapFreeformInput("  {} "))
    }

    @Test
    fun `unwrap object without input keeps trimmed arguments`() {
        val arguments = """{"other":"x"}"""
        assertEquals(arguments, FreeformTools.unwrapFreeformInput("  $arguments  "))
    }

    @Test
    fun `unwrap non-string input is rendered as json text`() {
        assertEquals("42", FreeformTools.unwrapFreeformInput("""{"input":42}"""))
        assertEquals("true", FreeformTools.unwrapFreeformInput("""{"input":true}"""))
        assertEquals("", FreeformTools.unwrapFreeformInput("""{"input":null}"""))
        assertEquals("""{"a":1}""", FreeformTools.unwrapFreeformInput("""{"input":{"a":1}}"""))
        assertEquals("""[1,2]""", FreeformTools.unwrapFreeformInput("""{"input":[1,2]}"""))
    }

    @Test
    fun `unwrap json string unescapes content`() {
        assertEquals("line1\nline2", FreeformTools.unwrapFreeformInput(""""line1\nline2""""))
        // Previous raw literal encoded doubled backslashes (malformed JSON). Use a plain
        // string so the arguments are a valid JSON string literal: "say \"hi\"".
        assertEquals("say \"hi\"", FreeformTools.unwrapFreeformInput("\"say \\\"hi\\\"\""))
    }

    @Test
    fun `unwrap non-json text passes through trimmed`() {
        assertEquals("plain text", FreeformTools.unwrapFreeformInput("  plain text  "))
        assertEquals("@@@", FreeformTools.unwrapFreeformInput("@@@"))
    }

    @Test
    fun `unwrap other json values keep trimmed arguments`() {
        assertEquals("42", FreeformTools.unwrapFreeformInput("42"))
        assertEquals("null", FreeformTools.unwrapFreeformInput(" null "))
        assertEquals("[1]", FreeformTools.unwrapFreeformInput(" [1] "))
    }

    // ---------------------------------------------------------------- wrap_freeform_input

    @Test
    fun `wrap produces json object with input field`() {
        val wrapped = json(FreeformTools.wrapFreeformInput("hello there"))
        assertEquals("""{"input":"hello there"}""", wrapped.toString())
        assertEquals("hello there", wrapped.jsonObject["input"]!!.jsonPrimitive.content)
    }

    @Test
    fun `wrap escapes free text`() {
        val text = "a\"b\\c\nd\t"
        val wrapped = json(FreeformTools.wrapFreeformInput(text))
        assertEquals(text, wrapped.jsonObject["input"]!!.jsonPrimitive.content)
    }

    @Test
    fun `wrap round trips through unwrap`() {
        val samples = listOf(
            "",
            "plain",
            "line1\nline2",
            "quote \" and backslash \\ and tab \t",
            "中文与 emoji 😀",
            "{\"not\":\"a wire object\"}",
            "SELECT * FROM t WHERE x = 'y';",
        )
        for (sample in samples) {
            assertEquals(sample, FreeformTools.unwrapFreeformInput(FreeformTools.wrapFreeformInput(sample)))
        }
    }

    @Test
    fun `unwrap then wrap is stable for wrapped arguments`() {
        val wrapped = FreeformTools.wrapFreeformInput("x \"y\"")
        assertEquals(wrapped, FreeformTools.wrapFreeformInput(FreeformTools.unwrapFreeformInput(wrapped)))
    }

    @Test
    fun `freeform field constant matches upstream`() {
        assertEquals("input", FreeformTools.FREEFORM_FIELD)
    }

    @Test
    fun `downgraded function name then rewrapped arguments round trips`() {
        val tool = json("""{"type":"custom","name":"shell","description":"run"}""").jsonObject
        val downgraded = FreeformTools.downgradeCustomTool(tool)!!
        assertNotNull(downgraded["function"]!!.jsonObject["name"])
        val args = FreeformTools.wrapFreeformInput("echo \"hi\"")
        assertEquals("echo \"hi\"", FreeformTools.unwrapFreeformInput(args))
    }
}
