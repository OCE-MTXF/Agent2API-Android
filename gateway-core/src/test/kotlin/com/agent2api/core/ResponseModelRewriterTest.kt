package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Upstream v3.7.6 `core/protocol/native.rs::rewrite_response_model` parity tests.
 * Upstream test anchor: `core/upstream/native/tests.rs`
 * `plain_json_keeps_native_fields_and_rewrites_only_model`.
 */
class ResponseModelRewriterTest {

    private fun json(text: String): JsonObject =
        Json.parseToJsonElement(text.trimIndent()) as JsonObject

    @Test
    fun anthropicRewritesTopLevelAndMessageModelOnly() {
        val input = json(
            """
            {
              "id": "msg_1", "type": "message", "model": "wire",
              "content": [{"type": "thinking", "thinking": "", "signature": "signed"}],
              "usage": {"input_tokens": 10, "cache_read_input_tokens": 20, "output_tokens": 5},
              "future": true,
              "message": {"id": "m2", "model": "wire", "content": "kept"}
            }
            """,
        )
        val result = ResponseModelRewriter.rewrite(
            NativeResponseProtocol.ANTHROPIC, input, "alias",
        )
        assertTrue(result.changed)
        assertEquals("alias", result.body["model"]?.let { (it as kotlinx.serialization.json.JsonPrimitive).content })
        val message = result.body["message"] as JsonObject
        assertEquals("alias", (message["model"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals(input["content"], result.body["content"])
        assertEquals(input["usage"], result.body["usage"])
        assertEquals(input["future"], result.body["future"])
        assertEquals(message["content"], result.body["message"]?.let { (it as JsonObject)["content"] })
        // Input is immutable and left untouched.
        assertEquals("wire", (input["model"] as kotlinx.serialization.json.JsonPrimitive).content)
    }

    @Test
    fun anthropicRewritesOnlyNestedMessageWhenTopLevelHasNoModel() {
        val input = json("""{"type":"message","message":{"model":"wire","id":"m"},"future":1}""")
        val result = ResponseModelRewriter.rewrite(NativeResponseProtocol.ANTHROPIC, input, "alias")
        assertTrue(result.changed)
        assertFalse(result.body.containsKey("model"))
        assertEquals("alias", ((result.body["message"] as JsonObject)["model"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals(1, (result.body["future"] as kotlinx.serialization.json.JsonPrimitive).content.toInt())
    }

    @Test
    fun alreadyMatchingModelAndNestedReturnsUnchangedSameInstance() {
        val input = json("""{"model":"alias","message":{"model":"alias"},"response":{"model":"alias"}}""")
        val anthropic = ResponseModelRewriter.rewrite(NativeResponseProtocol.ANTHROPIC, input, "alias")
        val responses = ResponseModelRewriter.rewrite(NativeResponseProtocol.RESPONSES, input, "alias")
        assertFalse(anthropic.changed)
        assertFalse(responses.changed)
        assertSame(input, anthropic.body)
        assertSame(input, responses.body)
    }

    @Test
    fun chatOnlyRewritesTopLevelAndNeverNested() {
        val input = json("""{"model":"wire","message":{"model":"wire"},"response":{"model":"wire"}}""")
        val result = ResponseModelRewriter.rewrite(NativeResponseProtocol.CHAT, input, "alias")
        assertTrue(result.changed)
        assertEquals("alias", (result.body["model"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals(input["message"], result.body["message"])
        assertEquals(input["response"], result.body["response"])
    }

    @Test
    fun responsesRewritesTopLevelAndNestedResponse() {
        val input = json("""{"id":"r","model":"wire","response":{"id":"r2","model":"wire","output":[],"encrypted":true}}""")
        val result = ResponseModelRewriter.rewrite(NativeResponseProtocol.RESPONSES, input, "alias")
        assertTrue(result.changed)
        assertEquals("alias", (result.body["model"] as kotlinx.serialization.json.JsonPrimitive).content)
        val response = result.body["response"] as JsonObject
        assertEquals("alias", (response["model"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertTrue((response["encrypted"] as kotlinx.serialization.json.JsonPrimitive).content.toBoolean())
    }

    @Test
    fun responsesWithoutNestedResponseOnlyRewritesTopLevel() {
        val input = json("""{"model":"wire","output":[]}""")
        val result = ResponseModelRewriter.rewrite(NativeResponseProtocol.RESPONSES, input, "alias")
        assertTrue(result.changed)
        assertEquals("alias", (result.body["model"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertFalse(result.body.containsKey("response"))
    }

    @Test
    fun nonObjectNestedMessageOrResponseIsIgnored() {
        for (protocol in listOf(NativeResponseProtocol.ANTHROPIC, NativeResponseProtocol.RESPONSES)) {
            val input = json("""{"model":"wire","message":"text","response":42}""")
            val result = ResponseModelRewriter.rewrite(protocol, input, "alias")
            assertTrue(result.changed)
            assertEquals(input["message"], result.body["message"])
            assertEquals(input["response"], result.body["response"])
        }
    }

    @Test
    fun missingModelStaysMissingExceptForModelContents() {
        val input = json("""{"id":"x","content":[]}""")
        for (protocol in NativeResponseProtocol.entries) {
            val result = ResponseModelRewriter.rewrite(protocol, input, "alias")
            assertFalse("$protocol", result.changed)
            assertSame("$protocol", input, result.body)
            assertFalse("$protocol", result.body.containsKey("model"))
        }
    }

    @Test
    fun emptyRequestedModelIsAlwaysNoopEvenForGemini() {
        val input = json("""{"model":"wire","modelVersion":"models/wire","message":{"model":"wire"}}""")
        for (protocol in NativeResponseProtocol.entries) {
            val result = ResponseModelRewriter.rewrite(protocol, input, "")
            assertFalse("$protocol", result.changed)
            assertSame("$protocol", input, result.body)
        }
    }

    @Test
    fun geminiRewritesTopLevelModelAndModelVersionIncludingNonStringAndNullValues() {
        for (raw in listOf("\"models/wire\"", "7", "null", "true", "{}", "[]")) {
            val input = json("""{"modelVersion":$raw,"model":"wire","candidates":[]}""")
            val result = ResponseModelRewriter.rewrite(NativeResponseProtocol.GEMINI, input, "alias")
            assertTrue("raw=$raw", result.changed)
            val version = result.body["modelVersion"] as kotlinx.serialization.json.JsonPrimitive
            assertEquals("alias", version.content)
            assertTrue(version.isString)
            // Upstream replace_model runs for every protocol, Gemini included.
            assertEquals("alias", (result.body["model"] as kotlinx.serialization.json.JsonPrimitive).content)
            assertEquals(input["candidates"], result.body["candidates"])
        }
    }

    @Test
    fun geminiModelVersionAloneIsRewrittenOrLeftAloneWithoutTopLevelModel() {
        val onlyVersion = json("""{"modelVersion":"models/wire"}""")
        val versionResult = ResponseModelRewriter.rewrite(NativeResponseProtocol.GEMINI, onlyVersion, "alias")
        assertTrue(versionResult.changed)
        assertEquals("alias", (versionResult.body["modelVersion"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertFalse(versionResult.body.containsKey("model"))

        val same = json("""{"modelVersion":"alias"}""")
        val unchanged = ResponseModelRewriter.rewrite(NativeResponseProtocol.GEMINI, same, "alias")
        assertFalse(unchanged.changed)
        assertSame(same, unchanged.body)

        val absent = json("""{"model":"wire"}""")
        val absentResult = ResponseModelRewriter.rewrite(NativeResponseProtocol.GEMINI, absent, "alias")
        assertTrue(absentResult.changed)
        assertFalse(absentResult.body.containsKey("modelVersion"))
    }

    @Test
    fun nonStringOrDifferentTopLevelModelIsReplacedWithString() {
        for (raw in listOf("42", "null", "true", "{}", "[]", "\"wire\"")) {
            val input = json("""{"model":$raw}""")
            val result = ResponseModelRewriter.rewrite(NativeResponseProtocol.CHAT, input, "alias")
            assertTrue("raw=$raw", result.changed)
            val replaced = result.body["model"] as kotlinx.serialization.json.JsonPrimitive
            assertEquals("alias", replaced.content)
            assertTrue(replaced.isString)
        }
    }

    @Test
    fun exactStringComparisonDoesNotTrimOrFoldCase() {
        val input = json("""{"model":"Alias"}""")
        val result = ResponseModelRewriter.rewrite(NativeResponseProtocol.CHAT, input, "alias")
        assertTrue(result.changed)
        assertEquals("alias", (result.body["model"] as kotlinx.serialization.json.JsonPrimitive).content)
        // Whitespace in the requested model is not normalized upstream either.
        val spaced = ResponseModelRewriter.rewrite(NativeResponseProtocol.CHAT, input, " alias ")
        assertTrue(spaced.changed)
        assertEquals(" alias ", (spaced.body["model"] as kotlinx.serialization.json.JsonPrimitive).content)
    }
}
