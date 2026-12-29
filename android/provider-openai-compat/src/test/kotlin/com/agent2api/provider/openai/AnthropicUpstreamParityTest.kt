package com.agent2api.provider.openai

import com.agent2api.core.GatewayJson
import com.agent2api.provider.ProviderChunk
import com.agent2api.provider.ToolCall
import com.agent2api.provider.UpstreamException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1 上游 parity 回归：对齐 upstream v3.7.6 `anthropic_outbound.rs` / `anthropic_thinking.rs`
 * 与 `anthropic.rs` 的出站语义（消息内容/角色、tools/tool_choice、thinking、SSE 生命周期与错误）。
 */
class AnthropicUpstreamParityTest {

    private fun obj(text: String): JsonObject = GatewayJson.parseToJsonElement(text).jsonObject

    private fun body(chatJson: String): JsonObject = AnthropicUpstream.requestBody(obj(chatJson))

    private fun expectUpstream(block: () -> Unit): UpstreamException {
        try {
            block()
        } catch (error: UpstreamException) {
            return error
        }
        throw AssertionError("expected UpstreamException")
    }

    // ── 请求体：消息内容与角色 ──────────────────────────────────────────────

    @Test
    fun toolHistoryIsConvertedToToolUseAndToolResultBlocks() {
        val out = body(
            """
            {"model":"claude-sonnet-4-5","messages":[
              {"role":"user","content":"查一下"},
              {"role":"assistant","content":null,"tool_calls":[
                {"id":"call_1","type":"function","function":{"name":"lookup","arguments":"{\"q\":\"中\"}"}}
              ]},
              {"role":"tool","tool_call_id":"call_1","content":"结果"},
              {"role":"user","content":"继续"}
            ]}
            """.trimIndent(),
        )
        val messages = out["messages"]!!.jsonArray
        assertEquals("tool 消息应并入 user 轮次而不是被丢弃", 3, messages.size)

        val assistant = messages[1].jsonObject
        assertEquals("assistant", assistant["role"]!!.jsonPrimitive.content)
        val use = assistant["content"]!!.jsonArray.single().jsonObject
        assertEquals("tool_use", use["type"]!!.jsonPrimitive.content)
        assertEquals("call_1", use["id"]!!.jsonPrimitive.content)
        assertEquals("lookup", use["name"]!!.jsonPrimitive.content)
        assertEquals("中", use["input"]!!.jsonObject["q"]!!.jsonPrimitive.content)

        val toolTurn = messages[2].jsonObject
        assertEquals("user", toolTurn["role"]!!.jsonPrimitive.content)
        val blocks = toolTurn["content"]!!.jsonArray
        assertEquals("user 文本应合并进同一个 tool_result 轮次", 2, blocks.size)
        val result = blocks[0].jsonObject
        assertEquals("tool_result", result["type"]!!.jsonPrimitive.content)
        assertEquals("call_1", result["tool_use_id"]!!.jsonPrimitive.content)
        assertEquals("结果", result["content"]!!.jsonPrimitive.content)
        assertEquals("text", blocks[1].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("继续", blocks[1].jsonObject["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun toolResultWithImageBecomesContentBlockArray() {
        val out = body(
            """
            {"model":"claude-sonnet-4-5","messages":[
              {"role":"user","content":"看图"},
              {"role":"tool","tool_call_id":"call_9","content":[
                {"type":"text","text":"截图"},
                {"type":"image_url","image_url":{"url":"data:image/png;base64,QUJD"}}
              ]}
            ]}
            """.trimIndent(),
        )
        val blocks = out["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonArray
        val result = blocks.last().jsonObject
        assertEquals("tool_result", result["type"]!!.jsonPrimitive.content)
        assertEquals("call_9", result["tool_use_id"]!!.jsonPrimitive.content)
        val content = result["content"]!!.jsonArray
        assertEquals(2, content.size)
        assertEquals("截图", content[0].jsonObject["text"]!!.jsonPrimitive.content)
        val image = content[1].jsonObject
        assertEquals("image", image["type"]!!.jsonPrimitive.content)
        val source = image["source"]!!.jsonObject
        assertEquals("base64", source["type"]!!.jsonPrimitive.content)
        assertEquals("image/png", source["media_type"]!!.jsonPrimitive.content)
        assertEquals("QUJD", source["data"]!!.jsonPrimitive.content)
    }

    @Test
    fun userImageDataUriAndUrlBecomeAnthropicImageBlocks() {
        val out = body(
            """
            {"model":"claude-sonnet-4-5","messages":[{"role":"user","content":[
              {"type":"text","text":"看图"},
              {"type":"image_url","image_url":{"url":"data:image/jpeg;base64,QQ=="}},
              {"type":"image_url","image_url":{"url":"https://example.com/a.png"}}
            ]}]}
            """.trimIndent(),
        )
        val blocks = out["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonArray
        assertEquals(3, blocks.size)
        assertEquals("text", blocks[0].jsonObject["type"]!!.jsonPrimitive.content)

        val inline = blocks[1].jsonObject["source"]!!.jsonObject
        assertEquals("image", blocks[1].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("base64", inline["type"]!!.jsonPrimitive.content)
        assertEquals("image/jpeg", inline["media_type"]!!.jsonPrimitive.content)
        assertEquals("QQ==", inline["data"]!!.jsonPrimitive.content)

        val remote = blocks[2].jsonObject["source"]!!.jsonObject
        assertEquals("url", remote["type"]!!.jsonPrimitive.content)
        assertEquals("https://example.com/a.png", remote["url"]!!.jsonPrimitive.content)
    }

    @Test
    fun developerRoleBecomesSystemAndEmptyMessagesAreDropped() {
        val out = body(
            """
            {"model":"claude-sonnet-4-5","messages":[
              {"role":"developer","content":"规则一"},
              {"role":"developer","content":"规则二"},
              {"role":"system","content":"规则三"},
              {"role":"assistant","content":""},
              {"role":"user","content":"你好"}
            ]}
            """.trimIndent(),
        )
        assertEquals("规则一\n\n规则二\n\n规则三", out["system"]!!.jsonPrimitive.content)
        val messages = out["messages"]!!.jsonArray
        assertEquals(1, messages.size)
        assertEquals("user", messages[0].jsonObject["role"]!!.jsonPrimitive.content)
        val blocks = messages[0].jsonObject["content"]!!.jsonArray
        assertEquals("你好", blocks.single().jsonObject["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun consecutiveAssistantMessagesMergeIntoSingleTurn() {
        val out = body(
            """
            {"model":"claude-sonnet-4-5","messages":[
              {"role":"user","content":"先"},
              {"role":"assistant","content":"一"},
              {"role":"assistant","content":"二"}
            ]}
            """.trimIndent(),
        )
        val messages = out["messages"]!!.jsonArray
        assertEquals(2, messages.size)
        val assistant = messages[1].jsonObject
        assertEquals("assistant", assistant["role"]!!.jsonPrimitive.content)
        val blocks = assistant["content"]!!.jsonArray
        assertEquals(listOf("一", "二"), blocks.map { it.jsonObject["text"]!!.jsonPrimitive.content })
    }

    // ── 请求体：tools / tool_choice ───────────────────────────────────────

    @Test
    fun functionToolsAndNamedToolChoiceAreConverted() {
        val out = body(
            """
            {"model":"claude-sonnet-4-5","messages":[{"role":"user","content":"hi"}],
             "tools":[
               {"type":"function","function":{"name":"lookup","description":"查","parameters":{"type":"object","properties":{"q":{"type":"string"}}}}},
               {"type":"function","function":{"name":"noparam"}}
             ],
             "tool_choice":{"type":"function","function":{"name":"lookup"}}}
            """.trimIndent(),
        )
        val tools = out["tools"]!!.jsonArray
        assertEquals(2, tools.size)
        val lookup = tools[0].jsonObject
        assertEquals("lookup", lookup["name"]!!.jsonPrimitive.content)
        assertEquals("查", lookup["description"]!!.jsonPrimitive.content)
        val schema = lookup["input_schema"]!!.jsonObject
        assertEquals("object", schema["type"]!!.jsonPrimitive.content)
        assertTrue(schema["properties"]!!.jsonObject.containsKey("q"))

        val noparam = tools[1].jsonObject
        assertEquals("noparam", noparam["name"]!!.jsonPrimitive.content)
        assertFalse(noparam.containsKey("description"))
        val emptySchema = noparam["input_schema"]!!.jsonObject
        assertEquals("object", emptySchema["type"]!!.jsonPrimitive.content)
        assertTrue(emptySchema["properties"]!!.jsonObject.isEmpty())

        val choice = out["tool_choice"]!!.jsonObject
        assertEquals("tool", choice["type"]!!.jsonPrimitive.content)
        assertEquals("lookup", choice["name"]!!.jsonPrimitive.content)
    }

    @Test
    fun stringToolChoiceMapsToAnthropicModes() {
        fun choiceOf(value: String): JsonObject =
            body("""{"model":"claude-sonnet-4-5","messages":[{"role":"user","content":"hi"}],"tool_choice":"$value"}""")["tool_choice"]!!.jsonObject

        assertEquals("auto", choiceOf("auto")["type"]!!.jsonPrimitive.content)
        assertEquals("any", choiceOf("required")["type"]!!.jsonPrimitive.content)
        assertEquals("none", choiceOf("none")["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun nativeAnthropicToolIsRestoredAndOtherNativeToolsAreDropped() {
        val out = body(
            """
            {"model":"claude-sonnet-4-5","messages":[{"role":"user","content":"hi"}],
             "tools":[
               {"name":"bash_tool","_wb_native_tool":"anthropic"},
               {"type":"web_search_20250305","name":"web_search","_wb_native_tool":"responses"},
               {"type":"function","function":{"name":"lookup","parameters":{"type":"object"}}}
             ]}
            """.trimIndent(),
        )
        val tools = out["tools"]!!.jsonArray
        assertEquals("仅 Anthropic 原生工具原样还原，其他来源的原生工具应丢弃", 2, tools.size)
        val restored = tools[0].jsonObject
        assertEquals("bash_tool", restored["name"]!!.jsonPrimitive.content)
        assertFalse(restored.containsKey("_wb_native_tool"))
        assertEquals("lookup", tools[1].jsonObject["name"]!!.jsonPrimitive.content)
    }

    // ── 请求体：thinking / reasoning_effort ───────────────────────────────

    @Test
    fun manualThinkingBudgetRaisesMaxTokensFloor() {
        val out = body(
            """{"model":"claude-sonnet-4-5","messages":[{"role":"user","content":"hi"}],"reasoning_effort":"high"}""",
        )
        val thinking = out["thinking"]!!.jsonObject
        assertEquals("enabled", thinking["type"]!!.jsonPrimitive.content)
        assertEquals(10240, thinking["budget_tokens"]!!.jsonPrimitive.int)
        assertEquals(11264, out["max_tokens"]!!.jsonPrimitive.int)
        assertFalse(out.containsKey("temperature"))

        val explicit = body(
            """{"model":"claude-sonnet-4-5","messages":[{"role":"user","content":"hi"}],"reasoning_effort":"high","max_tokens":50000}""",
        )
        assertEquals("显式 max_tokens 高于预算时不应被抬高", 50000, explicit["max_tokens"]!!.jsonPrimitive.int)
    }

    @Test
    fun lowBudgetDoesNotShrinkDefaultMaxTokens() {
        val out = body(
            """{"model":"gpt-4o","messages":[{"role":"user","content":"hi"}],"reasoning_effort":"low"}""",
        )
        assertEquals(1024, out["thinking"]!!.jsonObject["budget_tokens"]!!.jsonPrimitive.int)
        assertEquals(8192, out["max_tokens"]!!.jsonPrimitive.int)
    }

    @Test
    fun adaptiveThinkingForClaude46UsesEffortWithoutBudget() {
        val out = body(
            """{"model":"claude-sonnet-4-6","messages":[{"role":"user","content":"hi"}],"reasoning_effort":"HIGH","temperature":0.5,"top_p":0.9}""",
        )
        val thinking = out["thinking"]!!.jsonObject
        assertEquals("adaptive", thinking["type"]!!.jsonPrimitive.content)
        assertFalse(thinking.containsKey("budget_tokens"))
        assertEquals("high", out["output_config"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertEquals(8192, out["max_tokens"]!!.jsonPrimitive.int)
        assertFalse(out.containsKey("temperature"))
        assertFalse(out.containsKey("top_p"))
    }

    @Test
    fun claude46ClampsXhighEffortToMax() {
        val out = body(
            """{"model":"claude-sonnet-4-6","messages":[{"role":"user","content":"hi"}],"reasoning_effort":"xhigh"}""",
        )
        assertEquals("max", out["output_config"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
    }

    @Test
    fun adaptiveMinimalEffortMapsToLow() {
        val out = body(
            """{"model":"claude-sonnet-4-6","messages":[{"role":"user","content":"hi"}],"reasoning_effort":"minimal"}""",
        )
        assertEquals("low", out["output_config"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
    }

    @Test
    fun claude47KeepsXhighEffortAndDropsSamplingParameters() {
        val out = body(
            """{"model":"claude-opus-4-7","messages":[{"role":"user","content":"hi"}],"reasoning_effort":"xhigh","temperature":0.5,"top_p":0.9}""",
        )
        assertEquals("xhigh", out["output_config"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertFalse(out.containsKey("temperature"))
        assertFalse(out.containsKey("top_p"))
    }

    @Test
    fun thinkingOffEffortOmitsThinkingAndKeepsSampling() {
        val out = body(
            """{"model":"claude-sonnet-4-5","messages":[{"role":"user","content":"hi"}],"reasoning_effort":"NONE","temperature":0.2}""",
        )
        assertFalse(out.containsKey("thinking"))
        assertFalse(out.containsKey("output_config"))
        assertEquals(0.2, out["temperature"]!!.jsonPrimitive.content.toDouble(), 0.0001)
    }

    @Test
    fun samplingParametersAreKeptWithoutReasoningEffort() {
        val out = body(
            """{"model":"claude-sonnet-4-5","messages":[{"role":"user","content":"hi"}],"temperature":0.3,"top_p":0.8}""",
        )
        assertFalse(out.containsKey("thinking"))
        assertEquals(0.3, out["temperature"]!!.jsonPrimitive.content.toDouble(), 0.0001)
        assertEquals(0.8, out["top_p"]!!.jsonPrimitive.content.toDouble(), 0.0001)
        assertEquals(8192, out["max_tokens"]!!.jsonPrimitive.int)
    }

    @Test
    fun stopSequenceTruthinessMatchesUpstream() {
        fun withStop(stopJson: String): JsonObject =
            body("""{"model":"claude-sonnet-4-5","messages":[{"role":"user","content":"hi"}],"stop":$stopJson}""")

        assertFalse("空串 stop 视为未设置", withStop("\"\"").containsKey("stop_sequences"))
        assertFalse("空数组 stop 视为未设置", withStop("[]").containsKey("stop_sequences"))
        assertEquals(
            listOf("END"),
            withStop("\"END\"")["stop_sequences"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(
            listOf("A", "B"),
            withStop("[\"A\",\"B\"]")["stop_sequences"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
    }

    // ── 非流式响应 ──────────────────────────────────────────────────────────

    @Test
    fun nonStreamResponseCarriesThinkingToolCallsAndUsage() {
        val parsed = AnthropicUpstream.parseResponse(
            """
            {"id":"msg_1","type":"message","role":"assistant","content":[
              {"type":"thinking","thinking":"先想"},
              {"type":"text","text":"答案"},
              {"type":"tool_use","id":"toolu_1","name":"lookup","input":{"q":1}}
            ],"stop_reason":"tool_use","usage":{"input_tokens":10,"output_tokens":4,
              "cache_read_input_tokens":6,"cache_creation_input_tokens":2}}
            """.trimIndent(),
        )
        assertEquals("答案", parsed.content)
        assertEquals("先想", parsed.reasoning)
        assertEquals(listOf(ToolCall("toolu_1", "lookup", """{"q":1}""", 0)), parsed.toolCalls)
        assertEquals("tool_calls", parsed.finishReason)
        assertEquals(18, parsed.usage!!.promptTokens)
        assertEquals(4, parsed.usage!!.completionTokens)
        assertEquals(22, parsed.usage!!.totalTokens)
        assertEquals(6, parsed.usage!!.cacheReadTokens)
        assertEquals(2, parsed.usage!!.cacheCreationTokens)
    }

    @Test
    fun nonStreamErrorTypeMapsToUpstreamStatus() {
        val invalid = expectUpstream {
            AnthropicUpstream.parseResponse("""{"type":"error","error":{"type":"invalid_request_error","message":"bad param"}}""")
        }
        assertEquals(400, invalid.status)
        assertEquals("bad param", invalid.message)

        val unknown = expectUpstream {
            AnthropicUpstream.parseResponse("""{"type":"error","error":{"message":"upstream unavailable"}}""")
        }
        assertEquals(502, unknown.status)
        assertEquals("upstream unavailable", unknown.message)
    }

    // ── SSE 生命周期：空流 / 截断 ──────────────────────────────────────────

    @Test
    fun emptyStreamFailsOnClosingInsteadOfFakeSuccess() {
        val decoder = AnthropicUpstream.StreamDecoder()
        val error = expectUpstream { decoder.closing() }
        assertEquals(502, error.status)
        assertEquals(AnthropicUpstream.INCOMPLETE_STREAM_MESSAGE, error.message)
        assertTrue(decoder.closing().isEmpty())
    }

    @Test
    fun noiseFramesAndEmptyTextBlocksDoNotCountAsContent() {
        val decoder = AnthropicUpstream.StreamDecoder()
        decoder.decode(null, "not-json")
        decoder.decode("ping", """{"type":"ping"}""")
        decoder.decode("unknown", """{"type":"unknown_event"}""")
        decoder.decode(null, "[DONE]")
        decoder.decode(null, """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""")
        decoder.decode(null, """{"type":"content_block_stop","index":0}""")
        assertEquals(502, expectUpstream { decoder.closing() }.status)
    }

    @Test
    fun messageStopWithoutMessageStartFails() {
        val decoder = AnthropicUpstream.StreamDecoder()
        val error = expectUpstream { decoder.decode("message_stop", """{"type":"message_stop"}""") }
        assertEquals(502, error.status)
        assertEquals(AnthropicUpstream.INCOMPLETE_STREAM_MESSAGE, error.message)
        assertTrue("出错后不得再次走成功收尾", decoder.closing().isEmpty())
    }

    @Test
    fun contentWithoutMessageStartSurvivesTruncatedStream() {
        val decoder = AnthropicUpstream.StreamDecoder()
        val chunks = decoder.decode(
            null,
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"半截"}}""",
        )
        assertEquals(listOf(ProviderChunk.Text("半截")), chunks)
        val tail = decoder.closing()
        assertEquals(
            listOf(ProviderChunk.Usage(0, 0, 0), ProviderChunk.Finish("stop")),
            tail,
        )
        assertTrue(decoder.closing().isEmpty())
    }

    @Test
    fun truncatedToolStreamEndsWithToolCalls() {
        val decoder = AnthropicUpstream.StreamDecoder()
        val announce = decoder.decode(
            null,
            """{"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_1","name":"lookup","input":{}}}""",
        )
        assertEquals(
            "空 input 对象不应在宣告帧里下发参数",
            listOf(ProviderChunk.ToolCallDelta(index = 1, id = "toolu_1", name = "lookup", argumentsDelta = "")),
            announce,
        )
        val args = decoder.decode(
            null,
            """{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\"key\":1}"}}""",
        )
        assertEquals(
            listOf(ProviderChunk.ToolCallDelta(index = 1, id = null, name = null, argumentsDelta = "{\"key\":1}")),
            args,
        )
        val tail = decoder.closing()
        assertEquals(ProviderChunk.Usage(0, 0, 0), tail[0])
        assertEquals(ProviderChunk.Finish("tool_calls"), tail[1])
    }

    @Test
    fun zeroArgumentToolGetsEmptyObjectAtBlockStop() {
        val decoder = AnthropicUpstream.StreamDecoder()
        val announce = decoder.decode(
            null,
            """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"toolu_9","name":"list_files"}}""",
        )
        assertEquals(
            listOf(ProviderChunk.ToolCallDelta(index = 0, id = "toolu_9", name = "list_files", argumentsDelta = "")),
            announce,
        )
        val atStop = decoder.decode(null, """{"type":"content_block_stop","index":0}""")
        assertEquals(
            listOf(ProviderChunk.ToolCallDelta(index = 0, id = null, name = null, argumentsDelta = "{}")),
            atStop,
        )
        assertTrue(decoder.decode(null, """{"type":"content_block_stop","index":0}""").isEmpty())
    }

    @Test
    fun inlineObjectInputIsEmittedAtBlockStartAndNotRepeatedAtStop() {
        val decoder = AnthropicUpstream.StreamDecoder()
        val chunks = decoder.decode(
            null,
            """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"toolu_2","name":"lookup","input":{"q":"中"}}}""",
        )
        assertEquals(2, chunks.size)
        assertEquals(
            ProviderChunk.ToolCallDelta(index = 0, id = null, name = null, argumentsDelta = """{"q":"中"}"""),
            chunks[1],
        )
        assertTrue(decoder.decode(null, """{"type":"content_block_stop","index":0}""").isEmpty())
    }

    // ── SSE：usage 逐字段吸收 + finish 映射 ────────────────────────────────

    @Test
    fun streamUsageAbsorbsCacheTokensAndMapsMaxTokensToLength() {
        val decoder = AnthropicUpstream.StreamDecoder()
        decoder.decode(
            "message_start",
            """{"type":"message_start","message":{"id":"msg_1","usage":{"input_tokens":3,"cache_read_input_tokens":10,"cache_creation_input_tokens":2,"output_tokens":0}}}""",
        )
        decoder.decode(
            "content_block_delta",
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"hi"}}""",
        )
        decoder.decode(
            "message_delta",
            """{"type":"message_delta","delta":{"stop_reason":"max_tokens"},"usage":{"output_tokens":5}}""",
        )
        val tail = decoder.decode("message_stop", """{"type":"message_stop"}""")
        assertEquals(
            listOf(
                ProviderChunk.Usage(
                    promptTokens = 15,
                    completionTokens = 5,
                    totalTokens = 20,
                    cacheReadTokens = 10,
                    cacheCreationTokens = 2,
                ),
                ProviderChunk.Finish("length"),
            ),
            tail,
        )
    }

    @Test
    fun streamUsageKeepsEarlierFieldsWhenLaterFrameOmitsThem() {
        val decoder = AnthropicUpstream.StreamDecoder()
        decoder.decode(
            "message_start",
            """{"type":"message_start","message":{"usage":{"input_tokens":13,"output_tokens":0,"cache_read_input_tokens":4}}}""",
        )
        decoder.decode(
            "content_block_delta",
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"x"}}""",
        )
        decoder.decode(
            "message_delta",
            """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":64}}""",
        )
        val tail = decoder.closing()
        assertEquals(
            ProviderChunk.Usage(
                promptTokens = 17,
                completionTokens = 64,
                totalTokens = 81,
                cacheReadTokens = 4,
                cacheCreationTokens = null,
            ),
            tail[0],
        )
        assertEquals(ProviderChunk.Finish("stop"), tail[1])
    }

    @Test
    fun thinkingDeltaBecomesReasoningChunk() {
        val decoder = AnthropicUpstream.StreamDecoder()
        val chunks = decoder.decode(
            "content_block_delta",
            """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"想了想"}}""",
        )
        assertEquals(listOf(ProviderChunk.Reasoning("想了想")), chunks)
        val signature = decoder.decode(
            "content_block_delta",
            """{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"sig"}}""",
        )
        assertTrue("signature_delta 在 Chat 侧无处安放，应丢弃", signature.isEmpty())
    }

    // ── SSE：错误事件保真且只终止一次 ──────────────────────────────────────

    @Test
    fun streamErrorEventThrowsMappedUpstreamExceptionAndTerminatesOnce() {
        val overloadedData =
            """{"type":"error","error":{"type":"overloaded_error","message":"overloaded now"}}"""
        val decoder = AnthropicUpstream.StreamDecoder()
        val error = expectUpstream { decoder.decode("error", overloadedData) }
        assertEquals(529, error.status)
        assertEquals("overloaded now", error.message)
        assertEquals(overloadedData, error.body)
        assertTrue(
            decoder.decode(
                "content_block_delta",
                """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"x"}}""",
            ).isEmpty(),
        )
        assertTrue(decoder.decode("message_stop", """{"type":"message_stop"}""").isEmpty())
        assertTrue("错误之后不得再走成功收尾", decoder.closing().isEmpty())
    }

    @Test
    fun streamErrorWithoutTypeFallsBackTo502AndKeepsMessage() {
        val decoder = AnthropicUpstream.StreamDecoder()
        val error = expectUpstream {
            decoder.decode("error", """{"type":"error","error":{"message":"upstream unavailable"}}""")
        }
        assertEquals(502, error.status)
        assertEquals("upstream unavailable", error.message)
    }

    @Test
    fun streamErrorRateLimitMapsTo429() {
        val decoder = AnthropicUpstream.StreamDecoder()
        val error = expectUpstream {
            decoder.decode("error", """{"type":"error","error":{"type":"rate_limit_error","message":"slow down"}}""")
        }
        assertEquals(429, error.status)
        assertEquals("slow down", error.message)
    }
}
