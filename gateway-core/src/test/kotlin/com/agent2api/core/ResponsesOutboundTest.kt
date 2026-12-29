package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/**
 * `ResponsesOutbound.kt` 的 parity 测试（对照上游 v3.7.6 `core/protocol/responses_outbound.rs`
 * + `responses_outbound/stream.rs` 以及它们引用的 helper 语义）。
 *
 * 请求侧断言解析后的 JSON 结构；流式侧把帧字节解码为 `data: <JSON>` 后逐帧断言。
 */
class ResponsesOutboundTest {

    // ─── 测试 helper ─────────────────────────────────────────────

    private fun json(text: String): JsonElement = GatewayJson.parseToJsonElement(text.trimIndent())

    private fun obj(text: String): JsonObject = json(text) as JsonObject

    private fun compact(text: String): String = json(text).toString()

    private fun gatewayError(block: () -> Unit): GatewayError {
        try {
            block()
        } catch (error: GatewayError) {
            return error
        }
        throw AssertionError("预期抛出 GatewayError")
    }

    private fun toHex(bytes: ByteArray): String =
        bytes.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private fun uuidOf(hashHex: String): String =
        "${hashHex.substring(0, 8)}-${hashHex.substring(8, 12)}-${hashHex.substring(12, 16)}-" +
            "${hashHex.substring(16, 20)}-${hashHex.substring(20, 32)}"

    private fun uuidRegex(): Regex =
        Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    /** SSE 帧字节 → `data:` 载荷列表（`[DONE]` 也作为载荷返回）。 */
    private fun payloads(frames: List<ByteArray>): List<String> {
        val text = frames.joinToString("") { String(it, Charsets.UTF_8) }
        if (text.isEmpty()) return emptyList()
        assertTrue("每个非空帧必须以空行结束: $text", text.endsWith("\n\n"))
        return text.split("\n\n").filter { it.isNotEmpty() }.map { block ->
            assertTrue("chat SSE 帧不得带 event 行: $block", !block.contains("\nevent:"))
            assertTrue("chat SSE 帧必须以 data: 开头: $block", block.startsWith("data: "))
            block.removePrefix("data: ")
        }
    }

    /** 非 `[DONE]` 载荷解析为 JSON 对象。 */
    private fun objects(frames: List<ByteArray>): List<JsonObject> =
        payloads(frames).filter { it != "[DONE]" }.map { GatewayJson.parseToJsonElement(it) as JsonObject }

    private fun choiceOf(frame: JsonObject): JsonObject =
        (frame["choices"] as JsonArray)[0] as JsonObject

    private fun deltaOf(frame: JsonObject): JsonObject = choiceOf(frame)["delta"] as JsonObject

    private fun argCall(frame: JsonObject): JsonObject =
        (deltaOf(frame)["tool_calls"] as JsonArray)[0] as JsonObject

    private fun argDelta(frame: JsonObject): String =
        (argCall(frame)["function"] as JsonObject).str("arguments") ?: ""

    private fun argIndex(frame: JsonObject): Int =
        (argCall(frame)["index"] as JsonPrimitive).content.toInt()

    private fun toolNameOf(declarationFrame: JsonObject): String =
        (argCall(declarationFrame)["function"] as JsonObject).str("name") ?: ""

    private fun toolIdOf(declarationFrame: JsonObject): String =
        argCall(declarationFrame).str("id") ?: ""

    /** 把（可多行的）JSON 文本压成单行后作为若干 `data:` 事件送入上游流。 */
    private fun send(stream: ChatFromResponsesStream, vararg events: String): List<ByteArray> =
        stream.push(events.joinToString("") { "data: ${compact(it)}\n\n" })

    private fun onlyErrorMessage(frames: List<ByteArray>): String {
        val pl = payloads(frames)
        assertEquals("[DONE]", pl.last())
        assertEquals(2, pl.size)
        val obj = GatewayJson.parseToJsonElement(pl[0]) as JsonObject
        return (obj["error"] as JsonObject).str("message") ?: ""
    }

    private fun lastErrorMessage(frames: List<ByteArray>): String {
        val objs = objects(frames)
        val errorFrame = objs.firstOrNull { it["error"] is JsonObject }
        requireNotNull(errorFrame) { "no error frame in $objs" }
        return (errorFrame["error"] as JsonObject).str("message") ?: ""
    }

    // ─── 请求：Chat → Responses ─────────────────────────────────

    @Test
    fun requestRequiresMessagesArray() {
        val missing = gatewayError { responsesRequestFromChat(obj("""{"model":"x"}"""), "m") }
        assertEquals(400, missing.status)
        assertEquals("缺少 messages 数组", missing.message)

        val notArray = gatewayError {
            responsesRequestFromChat(obj("""{"messages":"hi"}"""), "m")
        }
        assertEquals(400, notArray.status)
        assertEquals("缺少 messages 数组", notArray.message)

        val empty = responsesRequestFromChat(obj("""{"messages":[]}"""), "m")
        assertEquals("m", empty.str("model"))
        assertEquals(JsonArray(emptyList()), empty["input"])
        assertEquals(JsonPrimitive(false), empty["stream"])
        assertEquals(JsonPrimitive(false), empty["store"])
        assertFalse(empty.containsKey("instructions"))
        assertFalse(empty.containsKey("prompt_cache_key"))
    }

    @Test
    fun requestCopiesTopLevelParametersAndForcesStoreFalse() {
        val out = responsesRequestFromChat(
            obj(
                """
                {
                  "messages": [{"role":"user","content":"hi"}],
                  "stream": true,
                  "max_completion_tokens": 100,
                  "max_tokens": 50,
                  "temperature": 0.7,
                  "top_p": 0.9,
                  "service_tier": "flex",
                  "parallel_tool_calls": false,
                  "user": "u-123",
                  "metadata": {"tenant": "t1"},
                  "store": true,
                  "n": 2,
                  "logprobs": true,
                  "presence_penalty": 0.5
                }
                """,
            ),
            "gpt-upstream",
        )
        assertEquals("gpt-upstream", out.str("model"))
        assertEquals(JsonPrimitive(true), out["stream"])
        assertEquals(JsonPrimitive(100L), out["max_output_tokens"])
        assertEquals(0.7, (out["temperature"] as JsonPrimitive).content.toDouble(), 0.0)
        assertEquals(0.9, (out["top_p"] as JsonPrimitive).content.toDouble(), 0.0)
        assertEquals(JsonPrimitive("flex"), out["service_tier"])
        assertEquals(JsonPrimitive(false), out["parallel_tool_calls"])
        assertEquals(JsonPrimitive("u-123"), out["user"])
        assertEquals(obj("""{"tenant":"t1"}"""), out["metadata"])
        assertEquals(JsonPrimitive(false), out["store"])
        assertFalse(out.containsKey("n"))
        assertFalse(out.containsKey("logprobs"))
        assertFalse(out.containsKey("presence_penalty"))
        assertEquals(JsonArray(listOf(obj("""{"type":"message","role":"user","content":"hi"}"""))), out["input"])
        // user 身份触发了 prompt_cache_key 派生
        assertEquals(uuidOf(toHex(MessageDigest.getInstance("SHA-256").digest("user:u-123".toByteArray()))), out.str("prompt_cache_key"))
    }

    @Test
    fun requestOmitsNullTopLevelFieldsButKeepsZeroValues() {
        val out = responsesRequestFromChat(
            obj(
                """
                {
                  "messages": [],
                  "temperature": null, "top_p": null, "service_tier": null,
                  "parallel_tool_calls": null, "user": null, "metadata": null,
                  "max_completion_tokens": null, "max_tokens": null,
                  "tool_choice": null, "response_format": null, "reasoning_effort": null
                }
                """,
            ),
            "m",
        )
        for (key in listOf(
            "temperature", "top_p", "service_tier", "parallel_tool_calls", "user", "metadata",
            "max_output_tokens", "tool_choice", "text", "reasoning", "prompt_cache_key",
        )) {
            assertFalse("null $key must be omitted", out.containsKey(key))
        }
        val zeros = responsesRequestFromChat(
            obj(
                """
                {"messages":[], "temperature": 0, "top_p": 0, "service_tier": "",
                 "parallel_tool_calls": false, "user": "", "metadata": {}}
                """,
            ),
            "m",
        )
        assertEquals(JsonPrimitive(0), zeros["temperature"])
        assertEquals(JsonPrimitive(0), zeros["top_p"])
        assertEquals(JsonPrimitive(""), zeros["service_tier"])
        assertEquals(JsonPrimitive(false), zeros["parallel_tool_calls"])
        assertEquals(JsonPrimitive(""), zeros["user"])
        assertEquals(obj("{}"), zeros["metadata"])
    }

    @Test
    fun requestMaxOutputTokensFallsBackAndIgnoresNonPositiveOrNonInteger() {
        fun maxOut(body: String): JsonElement? = responsesRequestFromChat(obj(body), "m")["max_output_tokens"]
        assertEquals(JsonPrimitive(100L), maxOut("""{"messages":[],"max_completion_tokens":100,"max_tokens":50}"""))
        assertEquals(JsonPrimitive(42L), maxOut("""{"messages":[],"max_completion_tokens":0,"max_tokens":42}"""))
        assertEquals(JsonPrimitive(42L), maxOut("""{"messages":[],"max_completion_tokens":-5,"max_tokens":42}"""))
        assertEquals(JsonPrimitive(12L), maxOut("""{"messages":[],"max_completion_tokens":"100","max_tokens":12}"""))
        assertEquals(JsonPrimitive(7L), maxOut("""{"messages":[],"max_completion_tokens":7.5,"max_tokens":7}"""))
        assertEquals(JsonPrimitive(9L), maxOut("""{"messages":[],"max_tokens":9}"""))
        assertNull(maxOut("""{"messages":[],"max_tokens":0}"""))
        assertNull(maxOut("""{"messages":[],"max_completion_tokens":true,"max_tokens":null}"""))
        assertNull(maxOut("""{"messages":[]}"""))
    }

    @Test
    fun requestStreamDefaultsFalseAndOnlyAcceptsJsonBoolean() {
        assertEquals(JsonPrimitive(false), responsesRequestFromChat(obj("""{"messages":[]}"""), "m")["stream"])
        assertEquals(JsonPrimitive(false), responsesRequestFromChat(obj("""{"messages":[],"stream":"true"}"""), "m")["stream"])
        assertEquals(JsonPrimitive(false), responsesRequestFromChat(obj("""{"messages":[],"stream":1}"""), "m")["stream"])
        assertEquals(JsonPrimitive(false), responsesRequestFromChat(obj("""{"messages":[],"stream":null}"""), "m")["stream"])
        assertEquals(JsonPrimitive(true), responsesRequestFromChat(obj("""{"messages":[],"stream":true}"""), "m")["stream"])
    }

    @Test
    fun requestJoinsSystemAndDeveloperInstructionsWithBlankLine() {
        val out = responsesRequestFromChat(
            obj(
                """
                {
                  "messages": [
                    {"role":"system","content":"be brief"},
                    {"role":"developer","content":[
                      {"type":"text","text":"keep it accurate"},
                      {"type":"image_url","image_url":"https://ignored"}
                    ]},
                    {"role":"SYSTEM","content":"   "},
                    {"role":"system","content":""},
                    {"role":"user","content":"hello"}
                  ]
                }
                """,
            ),
            "m",
        )
        assertEquals("be brief\n\nkeep it accurate", out.str("instructions"))
        assertEquals(JsonArray(listOf(obj("""{"type":"message","role":"user","content":"hello"}"""))), out["input"])
    }

    @Test
    fun requestUserContentConvertsTextAndImagesAndDropsUnsupportedParts() {
        val out = responsesRequestFromChat(
            obj(
                """
                {
                  "messages": [
                    {"role":"user","content":"plain"},
                    {"role":"user","content":[
                      "lead",
                      {"type":"text","text":"a"},
                      {"type":"input_text","text":"b"},
                      {"type":"output_text","text":"c"},
                      {"type":"image_url","image_url":"https://x/y.png"},
                      {"type":"image_url","image_url":{"url":"https://x/z.png"}},
                      {"type":"input_image","image_url":"https://x/i.png"},
                      {"type":"input_image","image_url":{"url":""}},
                      {"type":"input_audio","input_audio":{"data":"AA","format":"wav"}},
                      {"type":"file","file":{"file_id":"f1"}},
                      {"type":"encrypted_content","data":"x"},
                      123
                    ]},
                    {"role":"user","content":[{"type":"input_image","image_url":"https://only"}]},
                    {"role":"user","content":[{"type":"input_audio","input_audio":{}}]},
                    {"role":"user","content":""},
                    {"role":"user","content":42}
                  ]
                }
                """,
            ),
            "m",
        )
        val items = out["input"] as JsonArray
        assertEquals(6, items.size)
        assertEquals(JsonPrimitive("plain"), (items[0] as JsonObject)["content"])
        assertEquals(
            JsonArray(
                listOf(
                    obj("""{"type":"input_text","text":"lead"}"""),
                    obj("""{"type":"input_text","text":"a"}"""),
                    obj("""{"type":"input_text","text":"b"}"""),
                    obj("""{"type":"input_text","text":"c"}"""),
                    obj("""{"type":"input_image","image_url":"https://x/y.png"}"""),
                    obj("""{"type":"input_image","image_url":"https://x/z.png"}"""),
                    obj("""{"type":"input_image","image_url":"https://x/i.png"}"""),
                ),
            ),
            (items[1] as JsonObject)["content"],
        )
        assertEquals(
            JsonArray(listOf(obj("""{"type":"input_image","image_url":"https://only"}"""))),
            (items[2] as JsonObject)["content"],
        )
        assertEquals(JsonPrimitive(""), (items[3] as JsonObject)["content"])
        assertEquals(JsonPrimitive(""), (items[4] as JsonObject)["content"])
        assertEquals(JsonPrimitive(""), (items[5] as JsonObject)["content"])
    }

    @Test
    fun requestUnknownAndMissingRolesFallBackToUserAndCaseIsIgnored() {
        val out = responsesRequestFromChat(
            obj(
                """
                {
                  "messages": [
                    {"role":"moderator","content":"m"},
                    {"content":"no-role"},
                    "raw",
                    {"role":"ASSISTANT","content":"upper-assistant"},
                    {"role":"TOOL","tool_call_id":"t1","content":"tool-out"},
                    {"role":"System","content":"upper-system"}
                  ]
                }
                """,
            ),
            "m",
        )
        val items = out["input"] as JsonArray
        assertEquals(5, items.size)
        assertEquals(obj("""{"type":"message","role":"user","content":"m"}"""), items[0])
        assertEquals(obj("""{"type":"message","role":"user","content":"no-role"}"""), items[1])
        assertEquals(obj("""{"type":"message","role":"user","content":""}"""), items[2])
        assertEquals("upper-assistant", (((items[3] as JsonObject)["content"] as JsonArray)[0] as JsonObject).str("text"))
        assertEquals(obj("""{"type":"function_call_output","call_id":"t1","output":"tool-out"}"""), items[4])
        assertEquals("upper-system", out.str("instructions"))
    }

    @Test
    fun requestAssistantItemsOrderReasoningEncryptedAndDefaults() {
        val out = responsesRequestFromChat(
            obj(
                """
                {
                  "messages": [{
                    "role":"assistant",
                    "reasoning_content":"think",
                    "reasoning":"fallback",
                    "content":[{"type":"text","text":"ans"},{"type":"output_text","text":"wer"}],
                    "tool_calls":[
                      {"id":"call_1","type":"function","function":{"name":"get_weather","arguments":{"city":"Paris"}}},
                      {"id":"","type":"function","function":{"name":"no_args"}},
                      {"id":"call_3","type":"function","function":{"arguments":"{\"x\":1}","name":"obj_args"}}
                    ],
                    "_wb_encrypted_content":"ENC-1",
                    "_wb_other":"leak"
                  }]
                }
                """,
            ),
            "m",
        )
        val items = out["input"] as JsonArray
        assertEquals(5, items.size)

        val reasoning = items[0] as JsonObject
        assertEquals("reasoning", reasoning.str("type"))
        assertTrue(Regex("rs_[0-9a-f]{32}").matches(reasoning.str("id") ?: ""))
        assertEquals(JsonArray(listOf(obj("""{"type":"summary_text","text":"think"}"""))), reasoning["summary"])
        assertEquals("ENC-1", reasoning.str("encrypted_content"))

        val message = items[1] as JsonObject
        assertEquals("message", message.str("type"))
        assertEquals("assistant", message.str("role"))
        assertTrue(Regex("msg_[0-9a-f]{32}").matches(message.str("id") ?: ""))
        assertEquals(JsonArray(listOf(obj("""{"type":"output_text","text":"answer"}"""))), message["content"])

        val call1 = items[2] as JsonObject
        assertEquals("function_call", call1.str("type"))
        assertTrue(Regex("fc_[0-9a-f]{32}").matches(call1.str("id") ?: ""))
        assertEquals("call_1", call1.str("call_id"))
        assertEquals("get_weather", call1.str("name"))
        assertEquals("{\"city\":\"Paris\"}", call1.str("arguments"))

        val call2 = items[3] as JsonObject
        assertTrue(Regex("call_[0-9a-f]{32}").matches(call2.str("call_id") ?: ""))
        assertEquals("no_args", call2.str("name"))
        assertEquals("{}", call2.str("arguments"))

        val call3 = items[4] as JsonObject
        assertEquals("call_3", call3.str("call_id"))
        assertEquals("obj_args", call3.str("name"))
        assertEquals("{\"x\":1}", call3.str("arguments"))

        val text = out.toString()
        assertFalse("内部 _wb_ 字段不得外泄", text.contains("_wb_"))
        assertFalse("reasoning 字段被 reasoning_content 覆盖时不得出现 fallback", text.contains("fallback"))
    }

    @Test
    fun requestReasoningFallsBackToReasoningFieldAndEncryptedOnlySummary() {
        val out = responsesRequestFromChat(
            obj(
                """
                {
                  "messages": [
                    {"role":"assistant","reasoning_content":"","reasoning":"from-reasoning","content":""},
                    {"role":"assistant","_wb_encrypted_content":"ONLY-ENC","content":null},
                    {"role":"assistant","reasoning":"summary","_wb_encrypted_content":"BOTH","content":"x"},
                    {"role":"assistant","_wb_encrypted_content":"","reasoning":"   ","content":null}
                  ]
                }
                """,
            ),
            "m",
        )
        val items = out["input"] as JsonArray
        // 第 4 条消息：空白 reasoning 非空 → 仍产出 reasoning 项（上游只看 is_empty）
        assertEquals(5, items.size)

        val r0 = items[0] as JsonObject
        assertEquals("reasoning", r0.str("type"))
        assertEquals(JsonArray(listOf(obj("""{"type":"summary_text","text":"from-reasoning"}"""))), r0["summary"])
        assertFalse(r0.containsKey("encrypted_content"))

        val r1 = items[1] as JsonObject
        assertEquals(JsonArray(emptyList()), r1["summary"])
        assertEquals("ONLY-ENC", r1.str("encrypted_content"))

        val r2 = items[2] as JsonObject
        assertEquals("summary", (((r2["summary"] as JsonArray)[0] as JsonObject).str("text")))
        assertEquals("BOTH", r2.str("encrypted_content"))
        val m = items[3] as JsonObject
        assertEquals("message", m.str("type"))
        assertEquals("output_text", ((m["content"] as JsonArray)[0] as JsonObject).str("type"))
        assertEquals("x", (((m["content"] as JsonArray)[0] as JsonObject).str("text")))
        // 空加密体不算 encrypted；空白 reasoning 仍进 summary
        val r3 = items[4] as JsonObject
        assertFalse(r3.containsKey("encrypted_content"))
        assertEquals("   ", (((r3["summary"] as JsonArray)[0] as JsonObject).str("text")))
    }

    @Test
    fun requestAssistantEmptyContentSkippedAndToolCallsOnly() {
        val out = responsesRequestFromChat(
            obj(
                """
                {
                  "messages": [
                    {"role":"assistant","content":null,"tool_calls":[
                      {"id":"c1","type":"function","function":{"name":"f","arguments":"{\"a\":1}"}}
                    ]},
                    {"role":"assistant","content":"","tool_calls":[]},
                    {"role":"assistant","content":"text"}
                  ]
                }
                """,
            ),
            "m",
        )
        val items = out["input"] as JsonArray
        assertEquals(2, items.size)
        assertEquals("function_call", (items[0] as JsonObject).str("type"))
        assertEquals(obj("""{"type":"output_text","text":"text"}"""), ((items[1] as JsonObject)["content"] as JsonArray)[0])
        assertEquals(Regex("msg_[0-9a-f]{32}").matches((items[1] as JsonObject).str("id") ?: ""), true)
    }

    @Test
    fun requestToolMessageOutputsPreserveTextAndImages() {
        val out = responsesRequestFromChat(
            obj(
                """
                {
                  "messages": [
                    {"role":"tool","tool_call_id":"c1","content":"result"},
                    {"role":"tool","tool_call_id":"c2","content":""},
                    {"role":"tool","tool_call_id":"c3","content":null},
                    {"role":"tool","tool_call_id":"c4"},
                    {"role":"tool","tool_call_id":"c5","content":[
                      {"type":"input_text","text":"chart"},
                      {"type":"text","text":" tail"},
                      {"type":"input_image","image_url":"data:image/png;base64,AAA"},
                      {"type":"image_url","image_url":{"url":"https://img"}},
                      {"type":"input_image","image_url":{"file_id":"f"}}
                    ]},
                    {"role":"tool","tool_call_id":"c6","content":[
                      {"type":"input_image","image_url":"https://only-img"}
                    ]},
                    {"role":"tool","tool_call_id":"c7","content":[
                      {"type":"input_image","image_url":{"file_id":"f"}}
                    ]},
                    {"role":"tool","tool_call_id":"c8","content":[{"type":"input_text","text":"a"},{"type":"text","text":"b"}]},
                    {"role":"tool","tool_call_id":"c9","content":{"k":1}},
                    {"role":"tool","content":"no-id"}
                  ]
                }
                """,
            ),
            "m",
        )
        val items = out["input"] as JsonArray
        assertEquals(10, items.size)
        fun output(i: Int): JsonElement? = (items[i] as JsonObject)["output"]
        fun callId(i: Int): String? = (items[i] as JsonObject).str("call_id")

        assertEquals("c1", callId(0))
        assertEquals(JsonPrimitive("result"), output(0))
        assertEquals(JsonPrimitive("(empty)"), output(1))
        assertEquals(JsonPrimitive("(empty)"), output(2))
        assertEquals(JsonPrimitive("(empty)"), output(3))
        assertEquals("c3", callId(2))
        assertEquals("c4", callId(3))
        assertEquals(
            JsonArray(
                listOf(
                    obj("""{"type":"input_text","text":"chart tail"}"""),
                    obj("""{"type":"input_image","image_url":"data:image/png;base64,AAA"}"""),
                    obj("""{"type":"input_image","image_url":"https://img"}"""),
                ),
            ),
            output(4),
        )
        assertEquals(
            JsonArray(listOf(obj("""{"type":"input_image","image_url":"https://only-img"}"""))),
            output(5),
        )
        // 图片块全都取不到 url → 退回 JSON 拍平文本，不发空数组
        assertEquals(
            JsonPrimitive("""[{"type":"input_image","image_url":{"file_id":"f"}}]"""),
            output(6),
        )
        assertEquals(JsonPrimitive("ab"), output(7))
        assertEquals(JsonPrimitive("""{"k":1}"""), output(8))
        assertEquals("", callId(9))
        assertEquals(JsonPrimitive("no-id"), output(9))
    }

    @Test
    fun requestToolsConvertNestedFunctionsAndRestoreResponsesNativeTools() {
        val out = responsesRequestFromChat(
            obj(
                """
                {
                  "messages": [],
                  "tools": [
                    {"type":"function","function":{"name":"get_weather","description":"Get weather","parameters":{"type":"object","properties":{"city":{"type":"string"}}},"strict":true}},
                    {"type":"function","function":{"name":"no_schema","description":"","strict":null}},
                    {"type":"function","function":{"name":"false_schema","parameters":false,"description":"d","strict":false}},
                    {"type":"function","function":{"name":"","parameters":{"type":"object"}}},
                    {"type":"function","name":"flat_not_nested","parameters":{"type":"object"}},
                    {"type":"web_search"},
                    "web_search",
                    {"type":"web_search","_wb_native_tool":"responses","max_results":3,"_wb_cache_control":{"x":1}},
                    {"type":"web_search_20250305","name":"web_search","_wb_native_tool":"anthropic"},
                    {"type":"computer_use_preview","_wb_native_tool":"responses","display_width":1024,"_wb_nested":{"_wb_keep":1}}
                  ]
                }
                """,
            ),
            "m",
        )
        val tools = out["tools"] as JsonArray
        assertEquals(5, tools.size)

        val first = tools[0] as JsonObject
        assertEquals("function", first.str("type"))
        assertEquals("get_weather", first.str("name"))
        assertEquals("Get weather", first.str("description"))
        assertEquals(obj("""{"type":"object","properties":{"city":{"type":"string"}}}"""), first["parameters"])
        assertEquals(JsonPrimitive(true), first["strict"])
        assertFalse(first.containsKey("function"))

        val second = tools[1] as JsonObject
        assertEquals("no_schema", second.str("name"))
        assertFalse(second.containsKey("description"))
        assertTrue("strict:null 必须保留键", second.containsKey("strict"))
        assertEquals(JsonNull, second["strict"])
        assertEquals(obj("""{"type":"object","properties":{}}"""), second["parameters"])

        val third = tools[2] as JsonObject
        assertEquals("d", third.str("description"))
        assertEquals(JsonPrimitive(false), third["strict"])
        assertEquals(obj("""{"type":"object","properties":{}}"""), third["parameters"])

        val restored = tools[3] as JsonObject
        assertEquals("web_search", restored.str("type"))
        assertEquals(JsonPrimitive(3), restored["max_results"])
        assertFalse(restored.containsKey("_wb_native_tool"))
        assertFalse(restored.containsKey("_wb_cache_control"))

        // restore 只剥顶层 `_wb_` 字段（浅层，上游 strip_on_object 口径）
        val computer = tools[4] as JsonObject
        assertEquals("computer_use_preview", computer.str("type"))
        assertEquals(JsonPrimitive(1024), computer["display_width"])
        assertFalse(computer.containsKey("_wb_nested"))
        assertFalse(computer.containsKey("_wb_native_tool"))
    }

    @Test
    fun requestOmitsToolsWhenEveryDeclarationIsDropped() {
        val out = responsesRequestFromChat(
            obj("""{"messages":[],"tools":[{"type":"web_search"},{"type":"function","name":"flat"}]}"""),
            "m",
        )
        assertFalse(out.containsKey("tools"))
        assertFalse(out.containsKey("tool_choice"))
    }

    @Test
    fun requestConvertsToolChoiceShapes() {
        fun withChoice(choice: String): JsonElement? =
            responsesRequestFromChat(obj("""{"messages":[],"tool_choice":$choice}"""), "m")["tool_choice"]
        assertEquals(JsonPrimitive("auto"), withChoice("\"auto\""))
        assertEquals(JsonPrimitive("none"), withChoice("\"none\""))
        assertEquals(JsonPrimitive("required"), withChoice("\"required\""))
        assertEquals(
            obj("""{"type":"function","name":"get_weather"}"""),
            withChoice("""{"type":"function","function":{"name":"get_weather"}}"""),
        )
        assertEquals(
            obj("""{"type":"function","name":"flat_name"}"""),
            withChoice("""{"type":"function","name":"flat_name"}"""),
        )
        assertEquals(
            obj("""{"type":"function","name":"fallback"}"""),
            withChoice("""{"type":"function","function":{"name":""},"name":"fallback"}"""),
        )
        assertEquals(obj("""{"type":"function"}"""), withChoice("""{"type":"function"}"""))
        assertEquals(obj("""{"foo":"bar"}"""), withChoice("""{"foo":"bar"}"""))
        assertEquals(JsonPrimitive("web_search"), withChoice("\"web_search\""))
        assertNull("对象形态的原生 choice 一律视为冲突撤掉", withChoice("""{"type":"web_search"}"""))
        assertNull(withChoice("null"))
        assertNull(withChoice("false"))
        assertNull(withChoice("\"\""))
        assertNull(withChoice("0"))
    }

    @Test
    fun requestDropsToolChoicePointingAtDroppedNativeToolButKeepsFunctionChoice() {
        val out = responsesRequestFromChat(
            obj(
                """
                {
                  "messages": [],
                  "tools": [
                    {"type":"web_search_20250305","name":"web_search","_wb_native_tool":"anthropic"},
                    {"type":"function","function":{"name":"get_weather"}}
                  ],
                  "tool_choice": {"type":"function","function":{"name":"web_search"}}
                }
                """,
            ),
            "m",
        )
        assertEquals(
            JsonArray(listOf(obj("""{"type":"function","name":"get_weather","parameters":{"type":"object","properties":{}}}"""))),
            out["tools"],
        )
        assertFalse(out.containsKey("tool_choice"))

        val kept = responsesRequestFromChat(
            obj(
                """
                {
                  "messages": [],
                  "tools": [{"type":"function","function":{"name":"get_weather"}}],
                  "tool_choice": {"type":"function","function":{"name":"get_weather"}}
                }
                """,
            ),
            "m",
        )
        assertEquals(obj("""{"type":"function","name":"get_weather"}"""), kept["tool_choice"])
    }

    @Test
    fun requestResponseFormatMapsToTextFormat() {
        fun textFor(format: String): JsonElement? =
            responsesRequestFromChat(obj("""{"messages":[],"response_format":$format}"""), "m")["text"]

        assertEquals(
            obj("""{"format":{"type":"json_schema","name":"out","description":"desc","schema":{"type":"object","properties":{"a":{"type":"string"}}},"strict":true}}"""),
            textFor("""{"type":"json_schema","json_schema":{"name":"out","description":"desc","schema":{"type":"object","properties":{"a":{"type":"string"}}},"strict":true,"extra":1}}"""),
        )
        assertEquals(
            obj("""{"format":{"type":"json_schema","name":"only"}}"""),
            textFor("""{"type":"json_schema","json_schema":{"name":"only","description":null,"schema":null,"strict":null}}"""),
        )
        assertEquals(
            obj("""{"format":{"type":"json_schema"}}"""),
            textFor("""{"type":"json_schema","name":"top-level-not-nested"}"""),
        )
        assertEquals(obj("""{"format":{"type":"json_object"}}"""), textFor("""{"type":"json_object"}"""))
        assertEquals(obj("""{"format":{"type":"text"}}"""), textFor("""{"type":"text"}"""))
        assertEquals(obj("""{"format":"json_object"}"""), textFor("\"json_object\""))
        assertEquals(obj("""{"format":{}}"""), textFor("{}"))
        assertNull(textFor("null"))
        assertNull(textFor("false"))
        assertNull(textFor("\"\""))
        assertNull(textFor("0"))
    }

    @Test
    fun requestReasoningEffortMapsToReasoningObject() {
        fun reasoningFor(value: String): JsonElement? =
            responsesRequestFromChat(obj("""{"messages":[],"reasoning_effort":$value}"""), "m")["reasoning"]
        assertEquals(obj("""{"effort":"high","summary":"auto"}"""), reasoningFor("\"high\""))
        assertEquals(obj("""{"effort":"medium","summary":"auto"}"""), reasoningFor("\"  medium  \""))
        assertNull(reasoningFor("\"\""))
        assertNull(reasoningFor("\"   \""))
        assertNull(reasoningFor("5"))
        assertNull(reasoningFor("null"))
        assertNull(reasoningFor("""{"effort":"high"}"""))
    }

    @Test
    fun requestPromptCacheKeyPreservesExplicitClientValue() {
        val chat = obj(
            """
            {
              "prompt_cache_key": "  client-custom-key  ",
              "metadata": {"user_id": "u-123"},
              "messages": [{"role":"user","content":"hello"}]
            }
            """,
        )
        val out = responsesRequestFromChat(chat, "gpt-5")
        assertEquals("client-custom-key", out.str("prompt_cache_key"))
    }

    @Test
    fun requestPromptCacheKeyDerivesFromMetadataUserIdOrUser() {
        val digest = MessageDigest.getInstance("SHA-256")
        val expectedId = uuidOf(toHex(digest.digest("user:user_abc_session_1".toByteArray(Charsets.UTF_8))))
        val fromMeta = responsesRequestFromChat(
            obj("""{"metadata":{"user_id":"user_abc_session_1"},"messages":[{"role":"user","content":"first"}]}"""),
            "gpt-5",
        )
        assertEquals(expectedId, fromMeta.str("prompt_cache_key"))
        assertEquals(36, expectedId.length)

        val turn2 = responsesRequestFromChat(
            obj("""{"metadata":{"user_id":"user_abc_session_1"},"messages":[{"role":"user","content":"first"},{"role":"assistant","content":"reply"},{"role":"user","content":"second"}]}"""),
            "gpt-5",
        )
        assertEquals(expectedId, turn2.str("prompt_cache_key"))

        val expectedUser = uuidOf(toHex(MessageDigest.getInstance("SHA-256").digest("user:user-9".toByteArray(Charsets.UTF_8))))
        assertEquals(
            expectedUser,
            responsesRequestFromChat(obj("""{"user":"user-9","messages":[{"role":"user","content":"x"}]}"""), "m").str("prompt_cache_key"),
        )
        assertEquals(
            expectedUser,
            responsesRequestFromChat(obj("""{"user":"user-9","metadata":{"user_id":123},"messages":[{"role":"user","content":"x"}]}"""), "m").str("prompt_cache_key"),
        )

        // 显式值优先于身份
        assertEquals(
            "explicit",
            responsesRequestFromChat(
                obj("""{"prompt_cache_key":"explicit","metadata":{"user_id":"u-123"},"messages":[{"role":"user","content":"hello"}]}"""),
                "gpt-5",
            ).str("prompt_cache_key"),
        )
        // 空白 / 非字符串显式值不算，继续派生
        assertEquals(
            expectedId,
            responsesRequestFromChat(
                obj("""{"prompt_cache_key":"   ","metadata":{"user_id":"user_abc_session_1"},"messages":[{"role":"user","content":"x"}]}"""),
                "gpt-5",
            ).str("prompt_cache_key"),
        )
        assertEquals(
            expectedId,
            responsesRequestFromChat(
                obj("""{"prompt_cache_key":123,"metadata":{"user_id":"user_abc_session_1"},"messages":[{"role":"user","content":"x"}]}"""),
                "gpt-5",
            ).str("prompt_cache_key"),
        )
    }

    @Test
    fun requestPromptCacheKeyFallsBackToFirstUserMessageAcrossTurnsWithSortedJson() {
        val turn1 = obj(
            """
            {"messages":[
              {"role":"system","content":"be helpful"},
              {"role":"user","content":"start task"}
            ]}
            """,
        )
        val turn2 = obj(
            """
            {"messages":[
              {"role":"system","content":"be helpful"},
              {"role":"user","content":"start task"},
              {"role":"assistant","content":"working","tool_calls":[{"id":"call_1","function":{"name":"f","arguments":"{}"}}]},
              {"role":"tool","tool_call_id":"call_1","content":"done"},
              {"role":"user","content":"continue"}
            ]}
            """,
        )
        val out1 = responsesRequestFromChat(turn1, "gpt-5")
        val out2 = responsesRequestFromChat(turn2, "gpt-5")
        val k1 = out1.str("prompt_cache_key")
        val k2 = out2.str("prompt_cache_key")
        assertNotNull(k1)
        assertEquals(k1, k2)
        assertEquals(36, k1!!.length)
        assertTrue(uuidRegex().matches(k1))

        // 显式验证 serde_json 默认（按键排序）的哈希口径：
        // 首条 user item = {"type":"message","role":"user","content":"start task"}
        // 排序后 → {"content":"start task","role":"user","type":"message"}
        val canonical = "{\"content\":\"start task\",\"role\":\"user\",\"type\":\"message\"}"
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("be helpful".toByteArray(Charsets.UTF_8))
        digest.update(byteArrayOf(0))
        digest.update(canonical.toByteArray(Charsets.UTF_8))
        assertEquals(uuidOf(toHex(digest.digest())), k1)
    }

    @Test
    fun requestPromptCacheKeyOmittedWhenNoUserMessageOrIdentity() {
        val noUser = responsesRequestFromChat(
            obj("""{"messages":[{"role":"system","content":"s"},{"role":"assistant","content":"a"}]}"""),
            "m",
        )
        assertFalse(noUser.containsKey("prompt_cache_key"))

        // metadata.user_id 是空串：filter 掉但不会再回退到 user（上游链式语义）
        val emptyMeta = responsesRequestFromChat(
            obj("""{"user":"u-1","metadata":{"user_id":""},"messages":[{"role":"user","content":"hi"}]}"""),
            "m",
        )
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(byteArrayOf(0))
        digest.update("{\"content\":\"hi\",\"role\":\"user\",\"type\":\"message\"}".toByteArray(Charsets.UTF_8))
        val expectedInstructionHash = uuidOf(toHex(digest.digest()))
        assertEquals(expectedInstructionHash, emptyMeta.str("prompt_cache_key"))
        val userHash = uuidOf(toHex(MessageDigest.getInstance("SHA-256").digest("user:u-1".toByteArray())))
        assertFalse(emptyMeta.str("prompt_cache_key") == userHash)
    }

    // ─── 响应：Responses SSE → Chat SSE（流式）────────────────────

    @Test
    fun streamCompatHappyPathTextReasoningAndUsage() {
        val s = ChatFromResponsesStream("m", createdSeconds = 1700000000L)
        val created = send(s, """{"type":"response.created","response":{"id":"resp_1"}}""")
        assertEquals(1, created.size)
        val role = objects(created)[0]
        assertEquals("resp_1", role.str("id"))
        assertEquals("chat.completion.chunk", role.str("object"))
        assertEquals(JsonPrimitive(1700000000L), role["created"])
        assertEquals("m", role.str("model"))
        val roleChoice = choiceOf(role)
        assertEquals(JsonPrimitive(0), roleChoice["index"])
        assertEquals(JsonNull, roleChoice["finish_reason"])
        assertEquals(obj("""{"role":"assistant","content":""}"""), roleChoice["delta"])

        val out = send(
            s,
            """{"type":"response.output_text.delta","delta":"Hel"}""",
            """{"type":"response.output_text.delta","delta":"lo"}""",
            """{"type":"response.reasoning_summary_text.delta","delta":"think"}""",
            """{"type":"response.reasoning_text.delta","delta":" more"}""",
            """{"type":"response.refusal.delta","delta":"nope"}""",
        )
        val objs = objects(out)
        assertEquals(5, objs.size)
        assertEquals("Hel", deltaOf(objs[0]).str("content"))
        assertEquals("lo", deltaOf(objs[1]).str("content"))
        assertEquals("think", deltaOf(objs[2]).str("reasoning_content"))
        assertEquals(" more", deltaOf(objs[3]).str("reasoning_content"))
        assertEquals("nope", deltaOf(objs[4]).str("content"))
        for (o in objs) {
            assertEquals("resp_1", o.str("id"))
            assertEquals("m", o.str("model"))
            assertEquals(JsonPrimitive(1700000000L), o["created"])
        }

        // 空增量与非字符串增量不产出帧
        assertTrue(send(s, """{"type":"response.output_text.delta","delta":""}""").isEmpty())
        assertTrue(send(s, """{"type":"response.output_text.delta"}""").isEmpty())
        assertTrue(send(s, """{"type":"response.output_text.delta","delta":123}""").isEmpty())
        assertTrue(send(s, """{"type":"response.output_text.delta","delta":null}""").isEmpty())
        assertFalse(s.isFinished)

        val terminal = send(
            s,
            """{"type":"response.completed","response":{"id":"resp_1","usage":{"input_tokens":10,"output_tokens":5,"total_tokens":15,"input_tokens_details":{"cached_tokens":2},"output_tokens_details":{"reasoning_tokens":3}}}}""",
        )
        val pl = payloads(terminal)
        assertEquals(3, pl.size) // finish frame + usage frame + [DONE]
        assertEquals("[DONE]", pl.last())
        val terminalObjs = objects(terminal)
        assertEquals(2, terminalObjs.size)
        val finish = terminalObjs[0]
        assertEquals("stop", choiceOf(finish).str("finish_reason"))
        assertEquals(obj("{}"), deltaOf(finish))
        val usageFrame = terminalObjs[1]
        assertEquals("resp_1", usageFrame.str("id"))
        assertEquals("chat.completion.chunk", usageFrame.str("object"))
        assertEquals("m", usageFrame.str("model"))
        assertEquals(JsonPrimitive(1700000000L), usageFrame["created"])
        assertEquals(JsonArray(emptyList()), usageFrame["choices"])
        val usage = usageFrame["usage"] as JsonObject
        assertEquals(JsonPrimitive(10), usage["prompt_tokens"])
        assertEquals(JsonPrimitive(5), usage["completion_tokens"])
        assertEquals(JsonPrimitive(15), usage["total_tokens"])
        assertEquals(JsonPrimitive(2), (usage["prompt_tokens_details"] as JsonObject)["cached_tokens"])
        assertEquals(JsonPrimitive(3), (usage["completion_tokens_details"] as JsonObject)["reasoning_tokens"])
        assertTrue(s.isFinished)
        assertTrue(s.push("data: {\"type\":\"response.output_text.delta\",\"delta\":\"late\"}\n\n").isEmpty())
        assertTrue(s.finish().isEmpty())
    }

    @Test
    fun streamCompatEofFinishesWithStopAndDone() {
        val empty = ChatFromResponsesStream("m", createdSeconds = 1L)
        val frames = empty.finish()
        val objs = objects(frames)
        assertEquals(2, objs.size) // role frame + finish frame
        assertEquals("stop", choiceOf(objs[1]).str("finish_reason"))
        assertEquals("[DONE]", payloads(frames).last())
        assertTrue(empty.isFinished)
        assertTrue(empty.finish().isEmpty())
        assertTrue(empty.push("data: {}\n\n").isEmpty())

        val s = ChatFromResponsesStream("m", createdSeconds = 2L)
        val delta = send(s, """{"type":"response.output_text.delta","delta":"hi"}""")
        assertEquals(2, objects(delta).size) // role + content
        val eof = s.finish()
        val eofObjs = objects(eof)
        assertEquals(1, eofObjs.size)
        assertEquals("stop", choiceOf(eofObjs[0]).str("finish_reason"))
        assertEquals("[DONE]", payloads(eof).last())
        assertTrue(s.isFinished)
        assertTrue(s.finish().isEmpty())
    }

    @Test
    fun streamCompatDoneMarkerFinishesWithoutTerminalEvent() {
        val s = ChatFromResponsesStream("m", createdSeconds = 1L)
        send(s, """{"type":"response.output_text.delta","delta":"x"}""")
        val done = s.push("data: [DONE]\n\n")
        val objs = objects(done)
        assertEquals(1, objs.size)
        assertEquals("stop", choiceOf(objs[0]).str("finish_reason"))
        assertEquals("[DONE]", payloads(done).last())
        assertTrue(s.isFinished)
        assertTrue(s.finish().isEmpty())
    }

    @Test
    fun streamStopsConsumingEventsAfterTerminalWithinSameChunk() {
        val s = ChatFromResponsesStream("m")
        val chunk = listOf(
            """{"type":"response.created","response":{"id":"r"}}""",
            """{"type":"response.output_text.delta","delta":"a"}""",
            """{"type":"response.completed"}""",
            """{"type":"response.output_text.delta","delta":"after"}""",
            """{"type":"error","error":{"message":"late"}}""",
        ).joinToString("") { "data: $it\n\n" }
        val frames = s.push(chunk)
        assertEquals("[DONE]", payloads(frames).last())
        val text = frames.joinToString("") { String(it, Charsets.UTF_8) }
        assertTrue(text.contains("\"content\":\"a\""))
        assertFalse(text.contains("after"))
        assertFalse(text.contains("late"))
        assertTrue(s.isFinished)
    }

    @Test
    fun streamStrictEofWithoutTerminalFailsInsteadOfStop() {
        val s = ChatFromResponsesStream("m", strict = true)
        val frames = s.finish()
        assertEquals(2, payloads(frames).size)
        assertEquals("[DONE]", payloads(frames).last())
        val err = objects(frames)[0]["error"] as JsonObject
        assertEquals("上游 Responses 流在完成事件到达前结束，回复可能不完整", err.str("message"))
        assertEquals("upstream_error", err.str("type"))
        assertTrue(s.isFinished)
        assertTrue(s.finish().isEmpty())
        assertTrue(s.push("data: [DONE]\n\n").isEmpty())

        val s2 = ChatFromResponsesStream("m", strict = true)
        val delta = send(s2, """{"type":"response.output_text.delta","delta":"partial"}""")
        assertEquals(2, objects(delta).size) // role + content
        val eof = s2.finish()
        val eofObjs = objects(eof)
        assertEquals(1, eofObjs.size)
        assertEquals("上游 Responses 流在完成事件到达前结束，回复可能不完整", (eofObjs[0]["error"] as JsonObject).str("message"))
        assertFalse(eof.joinToString("") { String(it, Charsets.UTF_8) }.contains("finish_reason"))
    }

    @Test
    fun streamStrictRejectsMalformedAndNonObjectEventsWhileCompatSkipsThem() {
        val strict = ChatFromResponsesStream("m", strict = true)
        assertEquals("上游 Responses 流包含无效 JSON 事件", onlyErrorMessage(strict.push("data: {not-json\n\n")))
        assertTrue(strict.isFinished)
        assertTrue(strict.push("data: {\"type\":\"response.completed\"}\n\n").isEmpty())

        val strict2 = ChatFromResponsesStream("m", strict = true)
        assertEquals("上游 Responses 流包含无效 JSON 事件", onlyErrorMessage(strict2.push("data: [1,2]\n\n")))
        assertTrue(strict2.isFinished)

        val strict3 = ChatFromResponsesStream("m", strict = true)
        assertEquals("上游 Responses 流包含无效 JSON 事件", onlyErrorMessage(strict3.push("data: \"hello\"\n\n")))
        assertTrue(strict3.isFinished)

        val compat = ChatFromResponsesStream("m")
        assertTrue(compat.push("data: {not-json\n\n").isEmpty())
        assertTrue(compat.push("data: [1,2]\n\n").isEmpty())
        assertTrue(compat.push("data: \"hello\"\n\n").isEmpty())
        assertTrue(compat.push("data: 123\n\n").isEmpty())
        assertFalse(compat.isFinished)
        val out = send(
            compat,
            """{"type":"response.output_text.delta","delta":"ok"}""",
            """{"type":"response.completed"}""",
        )
        val objs = objects(out)
        assertEquals(3, objs.size) // role + content + finish
        assertEquals("ok", deltaOf(objs[1]).str("content"))
        assertEquals("stop", choiceOf(objs[2]).str("finish_reason"))
        assertEquals("[DONE]", payloads(out).last())
    }

    @Test
    fun streamStrictRequiresStringEventType() {
        for (event in listOf("""{"foo":1}""", """{"type":""}""", """{"type":123}""", """{"type":null}""")) {
            val s = ChatFromResponsesStream("m", strict = true)
            assertEquals("上游 Responses 事件缺少类型，无法确认响应状态", onlyErrorMessage(send(s, event)))
            assertTrue(s.isFinished)
        }
        val compat = ChatFromResponsesStream("m")
        assertTrue(send(compat, """{"foo":1}""").isEmpty())
        assertFalse(compat.isFinished)
    }

    @Test
    fun streamStrictAcceptsOnlyConfirmedCompletedTerminal() {
        val cases = listOf(
            """{"type":"response.completed","response":{"status":"completed"}}""",
            """{"type":"response.done","response":{"status":"completed"}}""",
            """{"type":"response.completed","response":{}}""",
            """{"type":"response.completed"}""",
        )
        for (event in cases) {
            val s = ChatFromResponsesStream("m", strict = true)
            val frames = send(s, event)
            val objs = objects(frames)
            assertEquals("finish frame expected for $event", "stop", choiceOf(objs.last()).str("finish_reason"))
            assertTrue("no error expected for $event", objs.none { it.containsKey("error") })
            assertEquals("[DONE]", payloads(frames).last())
            assertTrue(s.isFinished)
        }

        val withUsage = ChatFromResponsesStream("m", strict = true)
        val out = send(
            withUsage,
            """{"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":3,"output_tokens":4}}}""",
        )
        val objs = objects(out)
        assertEquals(3, objs.size) // role + finish + usage
        assertEquals("stop", choiceOf(objs[1]).str("finish_reason"))
        assertEquals(JsonPrimitive(3), (objs[2]["usage"] as JsonObject)["prompt_tokens"])
        assertEquals("[DONE]", payloads(out).last())
    }

    @Test
    fun streamStrictTerminalRejectsFailedCancelledAndUnknownStatus() {
        val failedStatus = ChatFromResponsesStream("m", strict = true)
        val out1 = send(
            failedStatus,
            """{"type":"response.completed","response":{"status":"failed","error":{"message":"boom"}}}""",
        )
        assertEquals("boom", onlyErrorMessage(out1))
        assertEquals(2, payloads(out1).size) // error + [DONE]，无 finish 帧
        assertTrue(failedStatus.isFinished)

        val cancelled = ChatFromResponsesStream("m", strict = true)
        assertEquals(
            "上游 Responses 返回失败或取消终态",
            onlyErrorMessage(send(cancelled, """{"type":"response.done","response":{"status":"cancelled"}}""")),
        )
        val canceled = ChatFromResponsesStream("m", strict = true)
        assertEquals(
            "上游 Responses 返回失败或取消终态",
            onlyErrorMessage(send(canceled, """{"type":"response.done","response":{"status":"canceled"}}""")),
        )
        val topError = ChatFromResponsesStream("m", strict = true)
        assertEquals(
            "top boom",
            onlyErrorMessage(send(topError, """{"type":"response.completed","error":{"message":"top boom"},"response":{"status":"completed"}}""")),
        )
        val respError = ChatFromResponsesStream("m", strict = true)
        assertEquals(
            "resp err",
            onlyErrorMessage(send(respError, """{"type":"response.completed","response":{"status":"completed","error":"resp err"}}""")),
        )
        val topMessage = ChatFromResponsesStream("m", strict = true)
        assertEquals(
            "event message",
            onlyErrorMessage(send(topMessage, """{"type":"response.failed","message":"event message"}""")),
        )
        val invalidPayload = ChatFromResponsesStream("m", strict = true)
        assertEquals(
            "上游 Responses 终态载荷无效",
            onlyErrorMessage(send(invalidPayload, """{"type":"response.completed","response":"oops"}""")),
        )
        val nullPayload = ChatFromResponsesStream("m", strict = true)
        assertEquals(
            "上游 Responses 终态载荷无效",
            onlyErrorMessage(send(nullPayload, """{"type":"response.completed","response":null}""")),
        )
        for (event in listOf(
            """{"type":"response.completed","response":{"status":"queued"}}""",
            """{"type":"response.completed","response":{"status":null}}""",
            """{"type":"response.completed","response":{"status":1}}""",
            """{"type":"response.completed","response":{"status":{}}}""",
        )) {
            val s = ChatFromResponsesStream("m", strict = true)
            assertEquals("上游 Responses 终态没有确认回复已完成", onlyErrorMessage(send(s, event)))
            assertTrue(s.isFinished)
        }

        // 兼容模式完全忽略终态里的 failed/error 载荷，按历史行为成功收尾
        val compat = ChatFromResponsesStream("m")
        val out = send(
            compat,
            """{"type":"response.completed","response":{"status":"failed","error":{"message":"x"}}}""",
        )
        val objs = objects(out)
        assertEquals("stop", choiceOf(objs.last()).str("finish_reason"))
        assertEquals("[DONE]", payloads(out).last())
        assertFalse(objs.any { it.containsKey("error") })
    }

    @Test
    fun streamIncompleteMapsReasonsInStrictAndCompatModes() {
        val maxTokens = ChatFromResponsesStream("m", strict = true)
        val out1 = send(
            maxTokens,
            """{"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"}}}""",
        )
        val objs1 = objects(out1)
        assertEquals(2, objs1.size) // role + finish
        assertEquals("length", choiceOf(objs1.last()).str("finish_reason"))
        assertEquals("[DONE]", payloads(out1).last())
        assertTrue(maxTokens.isFinished)

        val filter = ChatFromResponsesStream("m", strict = true)
        val out2 = send(filter, """{"type":"response.incomplete","incomplete_details":{"reason":"content_filter"}}""")
        assertEquals("content_filter", choiceOf(objects(out2).last()).str("finish_reason"))

        // 未完成原因覆盖工具调用的 finish_reason：即使已有工具声明也报 length
        val withTool = ChatFromResponsesStream("m", strict = true)
        send(
            withTool,
            """{"type":"response.output_item.added","item":{"id":"fc_i","type":"function_call","call_id":"call_i","name":"f","arguments":""}}""",
        )
        val outT = send(
            withTool,
            """{"type":"response.incomplete","response":{"incomplete_details":{"reason":"max_output_tokens"}}}""",
        )
        assertEquals("length", choiceOf(objects(outT).last()).str("finish_reason"))
        assertEquals("[DONE]", payloads(outT).last())

        for (event in listOf(
            """{"type":"response.incomplete"}""",
            """{"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":{"reason":""}}}""",
            """{"type":"response.incomplete","response":{"incomplete_details":{"reason":"server_error"}}}""",
            """{"type":"response.completed","response":{"status":"incomplete","incomplete_details":{"reason":"unknown_reason"}}}""",
        )) {
            val s = ChatFromResponsesStream("m", strict = true)
            assertEquals("上游 Responses 未完成，未提供可识别的截断原因", onlyErrorMessage(send(s, event)))
            assertTrue(s.isFinished)
        }

        val compatMissing = ChatFromResponsesStream("m")
        val c1 = send(compatMissing, """{"type":"response.incomplete"}""")
        assertEquals("length", choiceOf(objects(c1).last()).str("finish_reason"))

        val compatCustom = ChatFromResponsesStream("m")
        val c2 = send(
            compatCustom,
            """{"type":"response.incomplete","response":{"incomplete_details":{"reason":"custom_reason"}}}""",
        )
        assertEquals("custom_reason", choiceOf(objects(c2).last()).str("finish_reason"))

        val compatMax = ChatFromResponsesStream("m")
        val c3 = send(compatMax, """{"type":"response.incomplete","incomplete_details":{"reason":"max_output_tokens"}}""")
        assertEquals("length", choiceOf(objects(c3).last()).str("finish_reason"))

        val compatFilter = ChatFromResponsesStream("m")
        val c4 = send(compatFilter, """{"type":"response.incomplete","incomplete_details":{"reason":"content_filter"}}""")
        assertEquals("content_filter", choiceOf(objects(c4).last()).str("finish_reason"))
    }

    @Test
    fun streamFunctionCallAddedDeltasDoneAndFinishReasonToolCalls() {
        val s = ChatFromResponsesStream("m", createdSeconds = 10L)
        val added = send(
            s,
            """{"type":"response.output_item.added","output_index":0,"item":{"id":"fc_1","type":"function_call","call_id":"call_1","name":"get_weather","arguments":""}}""",
        )
        val addedObjs = objects(added)
        assertEquals(2, addedObjs.size) // role + tool declaration
        assertEquals(obj("""{"role":"assistant","content":""}"""), deltaOf(addedObjs[0]))
        val declaredCall = argCall(addedObjs[1])
        assertEquals(JsonPrimitive(0), declaredCall["index"])
        assertEquals("call_1", declaredCall.str("id"))
        assertEquals("function", declaredCall.str("type"))
        assertEquals(obj("""{"name":"get_weather","arguments":""}"""), declaredCall["function"])

        val deltas = send(
            s,
            """{"type":"response.function_call_arguments.delta","item_id":"fc_1","output_index":0,"delta":"{\"city\":"}""",
            """{"type":"response.function_call_arguments.delta","item_id":"fc_1","delta":"\"Paris\"}"}""",
        )
        val deltaObjs = objects(deltas)
        assertEquals(2, deltaObjs.size)
        assertEquals("{\"city\":", argDelta(deltaObjs[0]))
        assertEquals("\"Paris\"}", argDelta(deltaObjs[1]))
        assertEquals(0, argIndex(deltaObjs[0]))
        assertEquals(0, argIndex(deltaObjs[1]))
        // 后续增量帧不得重复宣告 id / name
        val laterCall = argCall(deltaObjs[0])
        assertFalse(laterCall.containsKey("id"))
        assertFalse(laterCall.containsKey("type"))
        assertFalse((laterCall["function"] as JsonObject).containsKey("name"))

        // done 携带完整快照：已流式发过参数时不得重复发
        assertTrue(send(s, """{"type":"response.function_call_arguments.done","item_id":"fc_1","arguments":"{\"city\":\"Paris\"}"}""").isEmpty())
        // done 之后再来的 delta 也被忽略
        assertTrue(send(s, """{"type":"response.function_call_arguments.delta","item_id":"fc_1","delta":"extra"}""").isEmpty())

        val terminal = send(s, """{"type":"response.completed","response":{"status":"completed"}}""")
        val tObjs = objects(terminal)
        assertEquals(1, tObjs.size)
        assertEquals("tool_calls", choiceOf(tObjs[0]).str("finish_reason"))
        assertEquals(obj("{}"), deltaOf(tObjs[0]))
        assertEquals("[DONE]", payloads(terminal).last())
        assertTrue(s.isFinished)
    }

    @Test
    fun streamFunctionCallDoneOnlyEmitsDeclarationAndSnapshotOnce() {
        val s = ChatFromResponsesStream("m")
        val done = send(
            s,
            """{"type":"response.output_item.done","item":{"id":"fc_2","type":"function_call","call_id":"call_2","name":"lookup","arguments":"{\"q\":\"x\"}"}}""",
        )
        val objs = objects(done)
        assertEquals(3, objs.size) // role + declaration + snapshot arguments
        assertEquals("lookup", toolNameOf(objs[1]))
        assertEquals("call_2", toolIdOf(objs[1]))
        assertEquals("{\"q\":\"x\"}", argDelta(objs[2]))

        // 第二次 done / 后续 delta 不再重复
        assertTrue(send(s, """{"type":"response.output_item.done","item":{"id":"fc_2","type":"function_call","call_id":"call_2","name":"lookup","arguments":"{\"q\":\"x\"}"}}""").isEmpty())
        assertTrue(send(s, """{"type":"response.function_call_arguments.delta","item_id":"fc_2","delta":"more"}""").isEmpty())
        val terminal = send(s, """{"type":"response.completed"}""")
        assertEquals("tool_calls", choiceOf(objects(terminal).last()).str("finish_reason"))
    }

    @Test
    fun streamArgumentsDoneWithoutAddedDeclaresToolFromEventFields() {
        val s = ChatFromResponsesStream("m")
        val out = send(
            s,
            """{"type":"response.function_call_arguments.done","item_id":"fc_9","call_id":"call_9","name":"calc","arguments":"{\"a\":1}"}""",
        )
        val objs = objects(out)
        assertEquals(3, objs.size)
        assertEquals("call_9", toolIdOf(objs[1]))
        assertEquals("calc", toolNameOf(objs[1]))
        assertEquals("{\"a\":1}", argDelta(objs[2]))
    }

    @Test
    fun streamPendingArgumentsBufferUntilNameArrives() {
        val s = ChatFromResponsesStream("m")
        val before = send(
            s,
            """{"type":"response.function_call_arguments.delta","item_id":"fc_p","delta":"{\"a\":"}""",
            """{"type":"response.function_call_arguments.delta","item_id":"fc_p","delta":"1}"}""",
        )
        val beforeObjs = objects(before)
        assertEquals(1, beforeObjs.size) // 只有 role；参数暂存待名称
        assertEquals(obj("""{"role":"assistant","content":""}"""), deltaOf(beforeObjs[0]))

        val added = send(
            s,
            """{"type":"response.output_item.added","item":{"id":"fc_p","type":"function_call","call_id":"call_p","name":"pending_tool","arguments":""}}""",
        )
        val addedObjs = objects(added)
        assertEquals(2, addedObjs.size) // declaration（带暂存参数冲刷） + arguments frame
        assertEquals("call_p", toolIdOf(addedObjs[0]))
        assertEquals("pending_tool", toolNameOf(addedObjs[0]))
        assertEquals("", argDelta(addedObjs[0]))
        assertEquals("{\"a\":1}", argDelta(addedObjs[1]))
        val terminal = send(s, """{"type":"response.completed"}""")
        assertEquals("tool_calls", choiceOf(objects(terminal).last()).str("finish_reason"))
    }

    @Test
    fun streamNamelessToolAtEofFallsBackInCompatButFailsInStrict() {
        val compat = ChatFromResponsesStream("m")
        val before = send(compat, """{"type":"response.function_call_arguments.delta","item_id":"fc_nameless","delta":"{\"x\":1}"}""")
        assertEquals(1, objects(before).size) // role only
        val eof = compat.finish()
        val objs = objects(eof)
        assertEquals(3, objs.size) // declaration + arguments + finish frame
        assertEquals("fc_nameless", toolIdOf(objs[0])) // call_id 退到 item_id
        assertEquals("", toolNameOf(objs[0]))
        assertEquals("{\"x\":1}", argDelta(objs[1]))
        assertEquals("tool_calls", choiceOf(objs[2]).str("finish_reason"))
        assertEquals("[DONE]", payloads(eof).last())

        val strict = ChatFromResponsesStream("m", strict = true)
        val strictBefore = send(strict, """{"type":"response.function_call_arguments.delta","item_id":"fc_nameless","delta":"{\"x\":1}"}""")
        assertEquals(1, objects(strictBefore).size)
        // 严格模式的「缺名称」兜底只在明确终态（complete）触发；纯 EOF 走「完成事件到达前结束」。
        val strictEof = send(strict, """{"type":"response.completed"}""")
        assertEquals(
            "上游 Responses 工具调用缺少名称，未将不完整工具调用作为成功结果",
            onlyErrorMessage(strictEof),
        )
        assertTrue(strict.isFinished)
    }

    @Test
    fun streamStrictRejectsEventsWithoutToolIdentifiersWhileCompatBindsAnonymous() {
        val strict = ChatFromResponsesStream("m", strict = true)
        val out = send(strict, """{"type":"response.function_call_arguments.delta","delta":"{}"}""")
        assertEquals("上游工具事件缺少可配对的调用标识", onlyErrorMessage(out))
        assertTrue(strict.isFinished)

        val compat = ChatFromResponsesStream("m")
        val first = send(compat, """{"type":"response.function_call_arguments.delta","delta":"{}"}""")
        assertEquals(1, objects(first).size) // role only
        val second = send(compat, """{"type":"response.function_call_arguments.delta","delta":"tail"}""")
        assertTrue(second.isEmpty()) // 同一匿名槽位，参数继续暂存
        val eof = compat.finish()
        val objs = objects(eof)
        assertEquals(3, objs.size)
        assertTrue(Regex("call_[0-9a-f]{32}").matches(toolIdOf(objs[0])))
        assertEquals("", toolNameOf(objs[0]))
        assertEquals("{}tail", argDelta(objs[1]))
        assertEquals("tool_calls", choiceOf(objs[2]).str("finish_reason"))
    }

    @Test
    fun streamParallelToolCallsRouteByAliases() {
        val s = ChatFromResponsesStream("m")
        val added = send(
            s,
            """{"type":"response.output_item.added","output_index":0,"item":{"id":"fc_a","type":"function_call","call_id":"call_a","name":"alpha"}}""",
            """{"type":"response.output_item.added","output_index":1,"item":{"id":"fc_b","type":"function_call","call_id":"call_b","name":"beta"}}""",
        )
        val addedObjs = objects(added)
        assertEquals(3, addedObjs.size) // role + decl a + decl b
        assertEquals(JsonPrimitive(0), argCall(addedObjs[1])["index"])
        assertEquals(JsonPrimitive(1), argCall(addedObjs[2])["index"])
        assertEquals("call_a", toolIdOf(addedObjs[1]))
        assertEquals("call_b", toolIdOf(addedObjs[2]))
        assertEquals("alpha", toolNameOf(addedObjs[1]))
        assertEquals("beta", toolNameOf(addedObjs[2]))

        val routed = send(
            s,
            """{"type":"response.function_call_arguments.delta","item_id":"fc_a","delta":"a1"}""",
            """{"type":"response.function_call_arguments.delta","call_id":"call_b","delta":"b1"}""",
            """{"type":"response.function_call_arguments.delta","output_index":"0","delta":"a2"}""",
            """{"type":"response.function_call_arguments.delta","output_index":1,"delta":"b2"}""",
        )
        val routedObjs = objects(routed)
        assertEquals(4, routedObjs.size)
        assertEquals(0, argIndex(routedObjs[0]))
        assertEquals("a1", argDelta(routedObjs[0]))
        assertEquals(1, argIndex(routedObjs[1]))
        assertEquals("b1", argDelta(routedObjs[1]))
        assertEquals(0, argIndex(routedObjs[2]))
        assertEquals("a2", argDelta(routedObjs[2]))
        assertEquals(1, argIndex(routedObjs[3]))
        assertEquals("b2", argDelta(routedObjs[3]))

        // done 走 call_id 别名给 slot 1 快照（已有增量 → 不重复）
        assertTrue(send(s, """{"type":"response.function_call_arguments.done","call_id":"call_b","arguments":"{\"done\":1}"}""").isEmpty())
        val terminal = send(s, """{"type":"response.completed"}""")
        assertEquals("tool_calls", choiceOf(objects(terminal).last()).str("finish_reason"))
    }

    @Test
    fun streamConflictingAliasesFailClosed() {
        val s = ChatFromResponsesStream("m")
        send(
            s,
            """{"type":"response.output_item.added","output_index":0,"item":{"id":"id0","type":"function_call","call_id":"call0","name":"f0"}}""",
            """{"type":"response.output_item.added","output_index":1,"item":{"id":"id1","type":"function_call","call_id":"call1","name":"f1"}}""",
        )
        assertFalse(s.isFinished)
        val conflict = send(
            s,
            """{"type":"response.function_call_arguments.delta","item_id":"id0","call_id":"call1","delta":"x"}""",
        )
        assertEquals(
            "上游工具事件的标识相互冲突，已停止输出以免工具参数错配",
            onlyErrorMessage(conflict),
        )
        assertTrue(s.isFinished)
        assertTrue(s.finish().isEmpty())
    }

    @Test
    fun streamCompatSingleToolFallsBackToAnonymousBinding() {
        val s = ChatFromResponsesStream("m")
        send(s, """{"type":"response.output_item.added","item":{"id":"fc_solo","type":"function_call","call_id":"call_solo","name":"solo"}}""")
        val out = send(s, """{"type":"response.function_call_arguments.delta","delta":"{\"a\":1}"}""")
        val objs = objects(out)
        assertEquals(1, objs.size)
        assertEquals(0, argIndex(objs[0]))
        assertEquals("{\"a\":1}", argDelta(objs[0]))
    }

    @Test
    fun streamReasoningEncryptedContentForwardedOnlyFromRealItem() {
        val s = ChatFromResponsesStream("m", createdSeconds = 1700000000L)
        val added = send(s, """{"type":"response.output_item.added","item":{"id":"rs_1","type":"reasoning","summary":[]}}""")
        assertTrue("reasoning 的 added 不产出任何帧（上游忽略）", added.isEmpty())
        assertFalse(s.isFinished)

        val done = send(
            s,
            """{"type":"response.output_item.done","item":{"id":"rs_1","type":"reasoning","summary":[{"type":"summary_text","text":"t"}],"encrypted_content":"REAL-ENC"}}""",
        )
        val objs = objects(done)
        assertEquals(2, objs.size) // role + encrypted delta
        val roleFrame = objs[0]
        assertTrue(Regex("chatcmpl_[0-9a-f]{32}").matches(roleFrame.str("id") ?: ""))
        assertEquals(obj("""{"_wb_encrypted_content":"REAL-ENC"}"""), deltaOf(objs[1]))
        assertEquals(roleFrame.str("id"), objs[1].str("id"))

        // 摘要文本不会自己变成 encrypted_content；没有真实密文就不产帧
        assertTrue(send(s, """{"type":"response.output_item.done","item":{"type":"reasoning","summary":[{"type":"summary_text","text":"only summary"}]}}""").isEmpty())
        assertTrue(send(s, """{"type":"response.output_item.done","item":{"type":"reasoning","encrypted_content":""}}""").isEmpty())
        val terminal = send(s, """{"type":"response.completed"}""")
        assertEquals("stop", choiceOf(objects(terminal).last()).str("finish_reason"))
    }

    @Test
    fun streamCustomToolCallDeltasAndDoneUseWrappedInput() {
        val s = ChatFromResponsesStream("m")
        val added = send(
            s,
            """{"type":"response.output_item.added","item":{"id":"ct_1","type":"custom_tool_call","call_id":"call_ct","name":"exec","input":""}}""",
        )
        val addedObjs = objects(added)
        assertEquals(2, addedObjs.size)
        assertEquals("call_ct", toolIdOf(addedObjs[1]))
        assertEquals("exec", toolNameOf(addedObjs[1]))
        assertEquals(JsonPrimitive(0), argCall(addedObjs[1])["index"])

        val deltas = send(
            s,
            """{"type":"response.custom_tool_call_input.delta","item_id":"ct_1","delta":"ls -la"}""",
            """{"type":"response.custom_tool_call_input.delta","item_id":"ct_1","input":" /tmp"}""",
            """{"type":"response.custom_tool_call_input.delta","item_id":"ct_1","delta":{"k":1}}""",
        )
        val deltaObjs = objects(deltas)
        assertEquals(3, deltaObjs.size)
        assertEquals("ls -la", argDelta(deltaObjs[0]))
        assertEquals(" /tmp", argDelta(deltaObjs[1]))
        assertEquals("{\"k\":1}", argDelta(deltaObjs[2]))

        assertTrue(send(s, """{"type":"response.custom_tool_call_input.delta","item_id":"ct_1","delta":""}""").isEmpty())
        // done 只在从未收到增量时作为快照输出；此槽已流式发过 → 忽略
        assertTrue(send(s, """{"type":"response.custom_tool_call_input.done","item_id":"ct_1","input":"ls -la /tmp"}""").isEmpty())
        val terminal = send(s, """{"type":"response.completed"}""")
        assertEquals("tool_calls", choiceOf(objects(terminal).last()).str("finish_reason"))

        // 没有增量的 output_item.done：完整自由文本包成 {"input":"..."} 快照
        val s2 = ChatFromResponsesStream("m")
        val doneOnly = send(
            s2,
            """{"type":"response.output_item.done","item":{"id":"ct_2","type":"custom_tool_call","call_id":"call_ct2","name":"apply_patch","input":"*** Begin Patch"}}""",
        )
        val doneObjs = objects(doneOnly)
        assertEquals(3, doneObjs.size)
        assertEquals("call_ct2", toolIdOf(doneObjs[1]))
        assertEquals("apply_patch", toolNameOf(doneObjs[1]))
        assertEquals("{\"input\":\"*** Begin Patch\"}", argDelta(doneObjs[2]))

        // 从未 added / 增量，仅 custom_tool_call_input.done（严格模式下也可直接宣告）
        val s3 = ChatFromResponsesStream("m", strict = true)
        val out3 = send(
            s3,
            """{"type":"response.custom_tool_call_input.done","item_id":"ct_3","call_id":"call_ct3","name":"exec","input":"echo hi"}""",
        )
        val objs3 = objects(out3)
        assertEquals(3, objs3.size)
        assertEquals("call_ct3", toolIdOf(objs3[1]))
        assertEquals("exec", toolNameOf(objs3[1]))
        assertEquals("{\"input\":\"echo hi\"}", argDelta(objs3[2]))
    }

    @Test
    fun streamUsageFromResponseObjectAndTopLevelOverride() {
        val s = ChatFromResponsesStream("m", createdSeconds = 42L)
        send(s, """{"type":"response.created","response":{"id":"resp_u"}}""")
        val out = send(
            s,
            """{"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":100,"output_tokens":20,"total_tokens":120,"input_tokens_details":{"cached_tokens":40},"output_tokens_details":{"reasoning_tokens":7}}}}""",
        )
        val objs = objects(out)
        assertEquals(2, objs.size) // finish + usage（role 已发）
        assertEquals("stop", choiceOf(objs[0]).str("finish_reason"))
        val usageFrame = objs[1]
        assertEquals("resp_u", usageFrame.str("id"))
        assertEquals(JsonPrimitive(42L), usageFrame["created"])
        assertEquals("chat.completion.chunk", usageFrame.str("object"))
        assertEquals("m", usageFrame.str("model"))
        assertEquals(JsonArray(emptyList()), usageFrame["choices"])
        val usage = usageFrame["usage"] as JsonObject
        assertEquals(JsonPrimitive(100), usage["prompt_tokens"])
        assertEquals(JsonPrimitive(20), usage["completion_tokens"])
        assertEquals(JsonPrimitive(120), usage["total_tokens"])
        assertEquals(JsonPrimitive(40), (usage["prompt_tokens_details"] as JsonObject)["cached_tokens"])
        assertEquals(JsonPrimitive(7), (usage["completion_tokens_details"] as JsonObject)["reasoning_tokens"])
        // 上游的其他字段保留（input_tokens 等别名仍在）
        assertEquals(JsonPrimitive(100), usage["input_tokens"])
        assertEquals("[DONE]", payloads(out).last())

        // 同事件顶层 usage 优先于 response.usage
        val s2 = ChatFromResponsesStream("m")
        val out2 = send(
            s2,
            """{"type":"response.completed","usage":{"input_tokens":1,"output_tokens":2},"response":{"usage":{"input_tokens":99,"output_tokens":99}}}""",
        )
        val usage2 = objects(out2).last()["usage"] as JsonObject
        assertEquals(JsonPrimitive(1), usage2["prompt_tokens"])
        assertEquals(JsonPrimitive(2), usage2["completion_tokens"])
        assertEquals(JsonPrimitive(3), usage2["total_tokens"])
    }

    @Test
    fun streamUsageCarriesAcrossEventsAndLastObjectWins() {
        val s = ChatFromResponsesStream("m")
        send(s, """{"type":"response.created","response":{"id":"r","usage":{"input_tokens":1}}}""")
        val out = send(s, """{"type":"response.completed"}""")
        val usage = objects(out).last()["usage"] as JsonObject
        assertEquals(JsonPrimitive(1), usage["prompt_tokens"])
        assertFalse(usage.containsKey("completion_tokens"))
        assertEquals(JsonPrimitive(1), usage["total_tokens"])

        val s2 = ChatFromResponsesStream("m")
        send(s2, """{"type":"response.created","response":{"id":"r","usage":{"input_tokens":5,"output_tokens":1}}}""")
        send(s2, """{"type":"response.output_text.delta","delta":"x","usage":{"input_tokens":6,"output_tokens":1}}""")
        val out2 = send(s2, """{"type":"response.completed","usage":{"input_tokens":7,"output_tokens":2,"total_tokens":9}}""")
        val usage2 = objects(out2).last()["usage"] as JsonObject
        assertEquals(JsonPrimitive(7), usage2["prompt_tokens"])
        assertEquals(JsonPrimitive(2), usage2["completion_tokens"])
        assertEquals(JsonPrimitive(9), usage2["total_tokens"])
    }

    @Test
    fun streamUsageNormalizesChatAliasesAndDetails() {
        val s = ChatFromResponsesStream("m")
        val out = send(
            s,
            """
            {"type":"response.completed","usage":{
              "prompt_tokens":10,"completion_tokens":5,"total_tokens":12,
              "prompt_tokens_details":{"cached_tokens":0},
              "cache_read_input_tokens":4800,
              "completion_tokens_details":{"reasoning_tokens":0},
              "reasoning_tokens":3,
              "cache_creation_input_tokens":100,
              "magpie_deferred":{"prompt_tokens":7,"completion_tokens":2,"cached_tokens":1,"cache_write_tokens":4},
              "magpie_cache_unknown":true,
              "custom_field":"keep"
            }}
            """,
        )
        val usage = objects(out).last()["usage"] as JsonObject
        assertEquals(JsonPrimitive(10), usage["prompt_tokens"])
        assertEquals(JsonPrimitive(5), usage["completion_tokens"])
        // max(total=12, prompt+completion=15)
        assertEquals(JsonPrimitive(15), usage["total_tokens"])
        // 正数别名胜过嵌套/顶层的占位 0
        assertEquals(JsonPrimitive(4800), (usage["prompt_tokens_details"] as JsonObject)["cached_tokens"])
        assertEquals(JsonPrimitive(3), (usage["completion_tokens_details"] as JsonObject)["reasoning_tokens"])
        assertEquals(JsonPrimitive(100), usage["cache_creation_input_tokens"])
        assertEquals(JsonPrimitive(7), (usage["magpie_deferred"] as JsonObject)["prompt_tokens"])
        assertEquals(JsonPrimitive(2), (usage["magpie_deferred"] as JsonObject)["completion_tokens"])
        assertEquals(JsonPrimitive(1), (usage["magpie_deferred"] as JsonObject)["cached_tokens"])
        assertEquals(JsonPrimitive(4), (usage["magpie_deferred"] as JsonObject)["cache_write_tokens"])
        assertEquals(JsonPrimitive(true), usage["magpie_cache_unknown"])
        assertEquals(JsonPrimitive("keep"), usage["custom_field"])
    }

    @Test
    fun streamUsageAcceptsNumericStringsAndCacheCreationBreakdown() {
        val s = ChatFromResponsesStream("m")
        val out = send(
            s,
            """
            {"type":"response.completed","usage":{
              "input_tokens":"20","output_tokens":"4.0",
              "cache_creation":{"ephemeral_5m_input_tokens":30,"ephemeral_1h_input_tokens":"50"},
              "output_tokens_details":{"reasoning_tokens":"2"}
            }}
            """,
        )
        val usage = objects(out).last()["usage"] as JsonObject
        assertEquals(JsonPrimitive(20), usage["prompt_tokens"])
        assertEquals(JsonPrimitive(4), usage["completion_tokens"])
        assertEquals(JsonPrimitive(24), usage["total_tokens"])
        assertEquals(JsonPrimitive(80), usage["cache_creation_input_tokens"])
        assertEquals(JsonPrimitive(2), (usage["completion_tokens_details"] as JsonObject)["reasoning_tokens"])
    }

    @Test
    fun streamUsageIgnoresNonObjectUsage() {
        val s = ChatFromResponsesStream("m")
        val out = send(s, """{"type":"response.completed","usage":"not-an-object","response":{"usage":[1,2]}}""")
        val objs = objects(out)
        assertEquals(2, objs.size) // role + finish，无 usage 帧
        assertEquals("[DONE]", payloads(out).last())
        assertTrue(objs.none { it.containsKey("usage") })
    }

    @Test
    fun streamErrorEventsEmitUpstreamErrorAndDone() {
        val compat = ChatFromResponsesStream("m")
        val out1 = send(compat, """{"type":"error","error":{"message":"upstream boom"}}""")
        assertEquals("upstream boom", onlyErrorMessage(out1))
        assertTrue(compat.isFinished)
        assertTrue(compat.finish().isEmpty())
        assertTrue(compat.push("data: {\"type\":\"response.output_text.delta\",\"delta\":\"x\"}\n\n").isEmpty())

        val s2 = ChatFromResponsesStream("m")
        assertEquals("plain", onlyErrorMessage(send(s2, """{"type":"error","error":"plain"}""")))

        val s3 = ChatFromResponsesStream("m")
        assertEquals("{\"message\":\"\"}", onlyErrorMessage(send(s3, """{"type":"error","error":{"message":""}}""")))

        val s4 = ChatFromResponsesStream("m")
        assertEquals("{\"type\":\"error\"}", onlyErrorMessage(send(s4, """{"type":"error"}""")))

        val s5 = ChatFromResponsesStream("m")
        assertEquals("上游流式返回错误", onlyErrorMessage(send(s5, """{"type":"error","error":{"message":"   "}}""")))

        val s6 = ChatFromResponsesStream("m", strict = true)
        assertEquals(
            "strict boom",
            onlyErrorMessage(send(s6, """{"type":"response.failed","response":{"status":"failed","error":{"message":"strict boom"}}}""")),
        )

        val s7 = ChatFromResponsesStream("m", strict = true)
        assertEquals("上游 Responses 返回失败或取消终态", onlyErrorMessage(send(s7, """{"type":"error"}""")))

        val s8 = ChatFromResponsesStream("m", strict = true)
        assertEquals("manual", onlyErrorMessage(send(s8, """{"type":"error","message":"manual"}""")))

        val s9 = ChatFromResponsesStream("m", strict = true)
        assertEquals("上游 Responses 返回失败或取消终态", onlyErrorMessage(send(s9, """{"type":"error","message":123}""")))

        val s10 = ChatFromResponsesStream("m")
        assertEquals("{\"type\":\"response.failed\"}", onlyErrorMessage(send(s10, """{"type":"response.failed"}""")))
    }

    @Test
    fun streamErrorAfterPartialContentKeepsPriorFramesAndClearsUsage() {
        val s = ChatFromResponsesStream("m")
        send(s, """{"type":"response.created","response":{"id":"r1","usage":{"input_tokens":9}}}""")
        send(s, """{"type":"response.output_text.delta","delta":"partial"}""")
        val out = send(s, """{"type":"error","error":{"message":"cut"}}""")
        val objs = objects(out)
        assertEquals(1, objs.size)
        assertEquals(2, payloads(out).size) // error + [DONE]，不得带 usage 帧
        assertEquals("cut", (objs[0]["error"] as JsonObject).str("message"))
        assertEquals("upstream_error", (objs[0]["error"] as JsonObject).str("type"))
        assertEquals("[DONE]", payloads(out).last())
        assertTrue(s.isFinished)
        assertTrue(s.finish().isEmpty())
    }

    @Test
    fun streamCreatedEventIdHandlingAndLateCreated() {
        val s = ChatFromResponsesStream("m", createdSeconds = 5L)
        val first = send(s, """{"type":"response.created","response":{"id":"resp_a"}}""")
        assertEquals("resp_a", objects(first)[0].str("id"))
        val second = send(s, """{"type":"response.created","response":{"id":"resp_b"}}""")
        assertTrue(second.isEmpty())
        val delta = send(s, """{"type":"response.output_text.delta","delta":"x"}""")
        assertEquals("resp_b", objects(delta)[0].str("id"))

        val late = ChatFromResponsesStream("m", createdSeconds = 5L)
        val pre = send(late, """{"type":"response.output_text.delta","delta":"x"}""")
        assertEquals(2, objects(pre).size)
        assertTrue(Regex("chatcmpl_[0-9a-f]{32}").matches(objects(pre)[0].str("id") ?: ""))
        val createdLate = send(late, """{"type":"response.created","response":{"id":""}}""")
        assertTrue(createdLate.isEmpty())
        val next = send(late, """{"type":"response.output_text.delta","delta":"y"}""")
        assertEquals(objects(pre)[1].str("id"), objects(next)[0].str("id"))
    }

    @Test
    fun streamUnknownAndNonToolItemEventsAreIgnored() {
        val s = ChatFromResponsesStream("m")
        assertTrue(send(s, """{"type":"response.output_item.added","item":{"type":"message","role":"assistant"}}""").isEmpty())
        assertTrue(send(s, """{"type":"response.output_item.added","item":{"type":"reasoning"}}""").isEmpty())
        assertTrue(send(s, """{"type":"response.unknown_event","foo":1}""").isEmpty())
        assertTrue(send(s, """{"type":"response.output_text.done","text":"ignored"}""").isEmpty())
        assertTrue(send(s, """{"type":"response.content_part.done","part":{}}""").isEmpty())
        assertFalse(s.isFinished)
        // type 先 lowercase（大小写不敏感）
        val upper = send(s, """{"type":"Response.Output_Text.Delta","delta":"upper"}""")
        val objs = objects(upper)
        assertEquals(2, objs.size) // role + content
        assertEquals("upper", deltaOf(objs[1]).str("content"))
        val terminal = send(s, """{"type":"response.completed"}""")
        assertEquals("stop", choiceOf(objects(terminal).last()).str("finish_reason"))
    }

    @Test
    fun streamIgnoresEventLinesCommentsAndHandlesCrlfAndNoSpaceData() {
        val s = ChatFromResponsesStream("m", createdSeconds = 1L)
        val raw = ": keepalive\r\nevent: response.created\r\ndata: {\"type\":\"response.created\",\"response\":{\"id\":\"r9\"}}\r\n\r\n" +
            "event: response.output_text.delta\r\n" +
            "data:{\"type\":\"response.output_text.delta\",\"delta\":\"crlf\"}\r\n\r\n" +
            "data:   \r\n\r\n" +
            ": another comment\n" +
            "id: 42\n" +
            "data: {\"type\":\"response.output_text.delta\",\"delta\":\"lf\"}\n\n"
        val out = s.push(raw)
        val objs = objects(out)
        assertEquals(3, objs.size) // role, crlf content, lf content
        assertEquals("r9", objs[0].str("id"))
        assertEquals("crlf", deltaOf(objs[1]).str("content"))
        assertEquals("lf", deltaOf(objs[2]).str("content"))
    }

    @Test
    fun streamBuffersSplitUtf8CharactersAcrossChunks() {
        val s = ChatFromResponsesStream("m")
        val prefix = "data: {\"type\":\"response.output_text.delta\",\"delta\":\""
        val bytes = (prefix + "你好" + "\"}\n\n").toByteArray(Charsets.UTF_8)
        val cut = prefix.toByteArray(Charsets.UTF_8).size + 1 // 切在「你」的 3 字节中间
        assertTrue(s.push(bytes.copyOfRange(0, cut)).isEmpty())
        val out = s.push(bytes.copyOfRange(cut, bytes.size))
        val objs = objects(out)
        assertEquals(2, objs.size)
        assertEquals("你好", deltaOf(objs[1]).str("content"))
    }

    @Test
    fun streamFinishFlushesTrailingLineWithoutNewline() {
        val s = ChatFromResponsesStream("m")
        assertTrue(s.push("data: {\"type\":\"response.output_text.delta\",\"delta\":\"tail\"}").isEmpty())
        val out = s.finish()
        val objs = objects(out)
        assertEquals(3, objs.size) // role, content, finish
        assertEquals("tail", deltaOf(objs[1]).str("content"))
        assertEquals("stop", choiceOf(objs[2]).str("finish_reason"))
        assertEquals("[DONE]", payloads(out).last())

        val strict = ChatFromResponsesStream("m", strict = true)
        assertTrue(strict.push("data: {\"type\":\"response.output_text.delta\",\"delta\":\"tail\"}").isEmpty())
        val strictOut = strict.finish()
        val strictObjs = objects(strictOut)
        assertEquals(3, strictObjs.size) // role, content, error
        assertEquals("tail", deltaOf(strictObjs[1]).str("content"))
        assertEquals("上游 Responses 流在完成事件到达前结束，回复可能不完整", (strictObjs[2]["error"] as JsonObject).str("message"))
        assertEquals("[DONE]", payloads(strictOut).last())
    }

    @Test
    fun streamCompatOverflowFailsAfterDeliveringCompleteEarlierFrames() {
        val s = ChatFromResponsesStream("m")
        val completeEvent = "event: response.output_text.delta\ndata: {\"type\":\"response.output_text.delta\",\"delta\":\"before\"}\n\n"
        val oversized = ByteArray(8 * 1024 * 1024 + 1) { 'a'.code.toByte() }
        val chunk = completeEvent.toByteArray(Charsets.UTF_8) + oversized
        val out = s.push(chunk)
        val text = out.joinToString("") { String(it, Charsets.UTF_8) }
        val errorAt = text.indexOf("上游返回的单行数据过大，已中断")
        assertTrue("单行超限：必须折出错误帧", errorAt >= 0)
        val beforeAt = text.indexOf("before")
        assertTrue("超限之前已完整的帧照常产出", beforeAt >= 0 && beforeAt < errorAt)
        assertTrue(text.endsWith("data: [DONE]\n\n"))
        assertTrue(text.contains("\"error\""))
        assertTrue(text.contains("\"type\":\"upstream_error\""))
        assertFalse("已知残缺的流不得再报成功的 finish_reason", text.contains("\"finish_reason\":\"stop\""))
        assertTrue(s.isFinished)
        assertTrue(s.push("event: response.completed\ndata: {\"type\":\"response.completed\"}\n\n").isEmpty())
        assertTrue(s.finish().isEmpty())
    }

    @Test
    fun streamStrictOverflowIsReportedAtEofAsTruncation() {
        val s = ChatFromResponsesStream("m", strict = true)
        val oversized = ByteArray(8 * 1024 * 1024 + 1) { 'a'.code.toByte() }
        assertTrue("严格模式沿用既有行为：留到 EOF 才收尾", s.push(oversized).isEmpty())
        assertFalse(s.isFinished)
        val out = s.finish()
        assertEquals("上游 Responses 流在完成事件到达前结束，回复可能不完整", onlyErrorMessage(out))
        assertTrue(s.isFinished)
    }

    @Test
    fun streamLineBufferAcceptsExactlyTheLimitAndCompleteLinesBeyondChunkLimit() {
        // 单行总长（含 "data: " 前缀）恰好 8 MiB：不算超限；尾随空白由 trim 吃掉后仍是合法 JSON
        val s = ChatFromResponsesStream("m")
        val payload = "{\"type\":\"response.output_text.delta\",\"delta\":\"x\"}"
        val line = "data: " + payload + " ".repeat(8 * 1024 * 1024 - 6 - payload.length)
        assertEquals(8 * 1024 * 1024, line.length)
        assertTrue(s.push(line).isEmpty())
        val out = s.push("\n")
        assertEquals(2, objects(out).size)
        assertEquals("x", deltaOf(objects(out)[1]).str("content"))

        // 一个分片内多条完整行总长可以超过上限（上限只管未换行的滞留半行）
        val s2 = ChatFromResponsesStream("m")
        val events = "data: {\"type\":\"response.output_text.delta\",\"delta\":\"y\"}\n\n".repeat(3)
        val out2 = s2.push(events)
        val objs2 = objects(out2)
        assertEquals(4, objs2.size) // role + 3 contents
        assertEquals("y", deltaOf(objs2[3]).str("content"))
    }
}
