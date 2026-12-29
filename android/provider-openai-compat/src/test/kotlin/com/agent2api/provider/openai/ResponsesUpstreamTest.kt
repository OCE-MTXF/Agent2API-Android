package com.agent2api.provider.openai

import com.agent2api.core.GatewayJson
import com.agent2api.provider.ProviderChunk
import com.agent2api.provider.UpstreamException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ResponsesUpstreamTest {

    private fun json(text: String): JsonObject = GatewayJson.parseToJsonElement(text).jsonObject

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun errors(block: () -> List<ProviderChunk>): UpstreamException {
        try {
            block()
        } catch (e: UpstreamException) {
            return e
        }
        throw AssertionError("expected UpstreamException")
    }

    private val uuidLike = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    // ── endpoint ──────────────────────────────────────────────────────────────

    @Test
    fun `endpoint appends responses and keeps version suffix`() {
        assertEquals("https://api.openai.com/v1/responses", ResponsesUpstream.endpoint("https://api.openai.com/v1"))
        assertEquals("https://api.openai.com/v1/responses", ResponsesUpstream.endpoint("https://api.openai.com/v1/"))
        assertEquals("https://gateway.example/responses", ResponsesUpstream.endpoint("https://gateway.example/responses"))
        assertEquals("https://api.openai.com/v1/responses", ResponsesUpstream.endpoint(null))
    }

    // ── requestBody ───────────────────────────────────────────────────────────

    @Test
    fun `requestBody translates messages instructions and parameters`() {
        val body = ResponsesUpstream.requestBody(
            json(
                """
                {"model":"gpt-5","stream":true,"max_tokens":1024,"temperature":0.3,
                 "messages":[
                   {"role":"system","content":"你是助手"},
                   {"role":"user","content":[{"type":"text","text":"你好"}]}
                 ]}
                """.trimIndent(),
            ),
        )
        assertEquals("gpt-5", body["model"]?.toString()?.trim('"'))
        assertEquals("你是助手", body["instructions"]?.toString()?.trim('"'))
        assertEquals(true, body["stream"]?.toString()?.toBoolean())
        assertEquals(1024, body["max_output_tokens"]?.toString()?.toInt())
        val input = body["input"]!!.jsonArray
        assertEquals(1, input.size)
        val message = input[0].jsonObject
        assertEquals("user", message["role"]?.toString()?.trim('"'))
        val part = message["content"]!!.jsonArray[0].jsonObject
        assertEquals("input_text", part["type"]?.toString()?.trim('"'))
        assertEquals("你好", part["text"]?.toString()?.trim('"'))
        assertNull(body["max_tokens"])
        assertEquals(false, body["store"]?.jsonPrimitive?.boolean)
    }

    @Test
    fun `requestBody flattens chat tools and tool history`() {
        val body = ResponsesUpstream.requestBody(
            json(
                """
                {"model":"gpt-5","messages":[
                   {"role":"user","content":"查天气"},
                   {"role":"assistant","content":null,"tool_calls":[{"id":"call_1","type":"function",
                      "function":{"name":"weather","arguments":"{\"city\":\"上海\"}"}}]},
                   {"role":"tool","tool_call_id":"call_1","content":"晴 26 度"}
                 ],
                 "tools":[{"type":"function","function":{"name":"weather","description":"查天气",
                   "parameters":{"type":"object","properties":{}}}}]}
                """.trimIndent(),
            ),
        )
        val tools = body["tools"]!!.jsonArray
        assertEquals(1, tools.size)
        val tool = tools[0].jsonObject
        assertEquals("function", tool["type"]?.toString()?.trim('"'))
        assertEquals("weather", tool["name"]?.toString()?.trim('"'))
        assertTrue(tool.containsKey("parameters"))
        val input = body["input"]!!.jsonArray
        assertEquals(3, input.size)
        assertEquals("function_call", input[1].jsonObject["type"]?.toString()?.trim('"'))
        assertEquals("call_1", input[1].jsonObject["call_id"]?.toString()?.trim('"'))
        assertEquals("function_call_output", input[2].jsonObject["type"]?.toString()?.trim('"'))
        assertEquals("晴 26 度", input[2].jsonObject["output"]?.toString()?.trim('"'))
    }

    @Test
    fun `requestBody maps response_format reasoning_effort and passthrough fields`() {
        val body = ResponsesUpstream.requestBody(
            json(
                """
                {"model":"gpt-5.1","stream":true,"max_completion_tokens":2048,"max_tokens":999,
                 "temperature":0.2,"top_p":0.9,"service_tier":"flex","parallel_tool_calls":false,
                 "user":"u-1","metadata":{"trace":"abc"},"reasoning_effort":" high ",
                 "response_format":{"type":"json_schema","json_schema":{
                   "name":"weather","description":"天气","schema":{"type":"object"},"strict":true}},
                 "tool_choice":{"type":"function","function":{"name":"weather"}},
                 "tools":[{"type":"function","function":{"name":"weather"}}],
                 "messages":[{"role":"user","content":"你好"}]}
                """.trimIndent(),
            ),
        )
        // max_completion_tokens 优先于 max_tokens，且只映射到 max_output_tokens
        assertEquals(2048, body["max_output_tokens"]?.jsonPrimitive?.int)
        assertNull(body["max_tokens"])
        assertNull(body["max_completion_tokens"])
        // 生成参数与身份字段原样透传
        assertEquals("0.2", body["temperature"]?.jsonPrimitive?.content)
        assertEquals("0.9", body["top_p"]?.jsonPrimitive?.content)
        assertEquals("flex", body.str("service_tier"))
        assertEquals(false, body["parallel_tool_calls"]?.jsonPrimitive?.boolean)
        assertEquals("u-1", body.str("user"))
        assertEquals("""{"trace":"abc"}""", body["metadata"].toString())
        // reasoning_effort → reasoning:{effort,summary:"auto"}
        assertEquals("""{"effort":"high","summary":"auto"}""", body["reasoning"].toString())
        assertNull(body["reasoning_effort"])
        // response_format → text.format（json_schema 嵌套层拍平）
        assertEquals(
            """{"type":"json_schema","name":"weather","description":"天气","schema":{"type":"object"},"strict":true}""",
            body["text"]!!.jsonObject["format"].toString(),
        )
        // tool_choice 的嵌套 function 拍平
        assertEquals("""{"type":"function","name":"weather"}""", body["tool_choice"].toString())
        // 缺省 parameters 给空 object schema
        assertEquals("""{"type":"object","properties":{}}""", body["tools"]!!.jsonArray[0].jsonObject["parameters"].toString())
        assertEquals(false, body["store"]?.jsonPrimitive?.boolean)
    }

    @Test
    fun `requestBody maps json_object response_format and string tool_choice`() {
        val body = ResponsesUpstream.requestBody(
            json(
                """
                {"model":"m","messages":[{"role":"user","content":"hi"}],
                 "response_format":{"type":"json_object"},"tool_choice":"required",
                 "tools":[{"type":"function","function":{"name":"f","strict":true,"parameters":null}},
                          {"type":"web_search"}]}
                """.trimIndent(),
            ),
        )
        assertEquals("""{"type":"json_object"}""", body["text"]!!.jsonObject["format"].toString())
        assertEquals("required", body["tool_choice"]?.jsonPrimitive?.content)
        val tools = body["tools"]!!.jsonArray
        assertEquals(2, tools.size)
        assertEquals(
            """{"type":"function","name":"f","parameters":{"type":"object","properties":{}},"strict":true}""",
            tools[0].toString(),
        )
        assertEquals("""{"type":"web_search"}""", tools[1].toString())
        // 未传 stream 时显式发出 false
        assertEquals(false, body["stream"]?.jsonPrimitive?.boolean)
        assertNull(body["reasoning"])
        assertNull(body["instructions"])
    }

    @Test
    fun `requestBody merges developer and system instructions and maps unknown roles to user`() {
        val body = ResponsesUpstream.requestBody(
            json(
                """
                {"model":"m","messages":[
                  {"role":"system","content":"A"},
                  {"role":"developer","content":[{"type":"text","text":"B"}]},
                  {"role":"user","content":"hi"},
                  {"role":"weird","content":"x"}
                ]}
                """.trimIndent(),
            ),
        )
        assertEquals("A\n\nB", body.str("instructions"))
        val input = body["input"]!!.jsonArray
        assertEquals(2, input.size)
        assertEquals("user", input[0].jsonObject.str("role"))
        assertEquals("""[{"type":"input_text","text":"hi"}]""", input[0].jsonObject["content"].toString())
        assertEquals("user", input[1].jsonObject.str("role"))
        assertEquals("""[{"type":"input_text","text":"x"}]""", input[1].jsonObject["content"].toString())
    }

    @Test
    fun `requestBody maps assistant reasoning encrypted content and stable fallback tool ids`() {
        val body = ResponsesUpstream.requestBody(
            json(
                """
                {"model":"m","messages":[
                  {"role":"user","content":"q"},
                  {"role":"assistant","content":"答案","reasoning_content":"思考","_wb_encrypted_content":"enc1",
                   "tool_calls":[
                     {"id":"call_1","type":"function","function":{"name":"a","arguments":"{}"}},
                     {"type":"function","function":{"name":"b"}}
                   ]}
                ]}
                """.trimIndent(),
            ),
        )
        val input = body["input"]!!.jsonArray
        assertEquals(5, input.size)
        // reasoning 项在前：摘要 + 加密体
        val reasoning = input[1].jsonObject
        assertEquals("reasoning", reasoning.str("type"))
        assertEquals("""[{"type":"summary_text","text":"思考"}]""", reasoning["summary"].toString())
        assertEquals("enc1", reasoning.str("encrypted_content"))
        // 助手正文用 output_text
        val assistant = input[2].jsonObject
        assertEquals("message", assistant.str("type"))
        assertEquals("assistant", assistant.str("role"))
        assertEquals("""[{"type":"output_text","text":"答案"}]""", assistant["content"].toString())
        // 工具调用：有 id 用 id，缺 id 用位置兜底（messages 下标 1、调用下标 1）
        val first = input[3].jsonObject
        assertEquals("function_call", first.str("type"))
        assertEquals("call_1", first.str("call_id"))
        assertEquals("a", first.str("name"))
        assertEquals("{}", first.str("arguments"))
        assertEquals("function_call", input[4].jsonObject.str("type"))
        assertEquals("call_m1_c1", input[4].jsonObject.str("call_id"))
        assertEquals("b", input[4].jsonObject.str("name"))
        assertEquals("{}", input[4].jsonObject.str("arguments"))
    }

    @Test
    fun `requestBody maps reasoning field blocks for assistant history`() {
        val body = ResponsesUpstream.requestBody(
            json(
                """
                {"model":"m","messages":[
                  {"role":"assistant","content":"","reasoning":[{"text":"块1"},{"text":"块2"}]}
                ]}
                """.trimIndent(),
            ),
        )
        val input = body["input"]!!.jsonArray
        // 空正文不产出空 message 项，只剩 reasoning 项
        assertEquals(1, input.size)
        val reasoning = input[0].jsonObject
        assertEquals("reasoning", reasoning.str("type"))
        assertEquals("""[{"type":"summary_text","text":"块1\n块2"}]""", reasoning["summary"].toString())
        assertNull(reasoning["encrypted_content"])
    }

    @Test
    fun `requestBody keeps multimodal tool output parts and tool images`() {
        val body = ResponsesUpstream.requestBody(
            json(
                """
                {"model":"m","messages":[
                  {"role":"tool","tool_call_id":"call_1","content":[
                     {"type":"text","text":"截图如下"},
                     {"type":"image_url","image_url":{"url":"https://img/x.png"}}]},
                  {"role":"tool","tool_call_id":"call_2","content":""},
                  {"role":"tool","tool_call_id":"call_3","content":[{"type":"text","text":"只有文字"}]},
                  {"role":"tool","tool_call_id":"call_4","content":[
                     {"type":"image_url","image_url":"data:image/png;base64,AAA"}]}
                ]}
                """.trimIndent(),
            ),
        )
        val input = body["input"]!!.jsonArray
        assertEquals(4, input.size)
        // 图文工具输出保留为 input_text + input_image 数组
        assertEquals(
            """[{"type":"input_text","text":"截图如下"},{"type":"input_image","image_url":"https://img/x.png"}]""",
            input[0].jsonObject["output"].toString(),
        )
        // 空输出与纯文本输出保持字符串形态
        assertEquals("(empty)", input[1].jsonObject.str("output"))
        assertEquals("只有文字", input[2].jsonObject.str("output"))
        // 纯图片输出不带空文本块
        assertEquals(
            """[{"type":"input_image","image_url":"data:image/png;base64,AAA"}]""",
            input[3].jsonObject["output"].toString(),
        )
        assertEquals("call_4", input[3].jsonObject.str("call_id"))
    }

    @Test
    fun `requestBody maps user content text and image parts to input parts`() {
        val body = ResponsesUpstream.requestBody(
            json(
                """
                {"model":"m","messages":[{"role":"user","content":[
                  {"type":"text","text":"看图"},
                  {"type":"image_url","image_url":{"url":"https://img/a.png"}},
                  {"type":"image_url","image_url":"data:image/png;base64,B"}
                ]}]}
                """.trimIndent(),
            ),
        )
        val message = body["input"]!!.jsonArray[0].jsonObject
        assertEquals("user", message.str("role"))
        assertEquals(
            """[{"type":"input_text","text":"看图"},{"type":"input_image","image_url":"https://img/a.png"},{"type":"input_image","image_url":"data:image/png;base64,B"}]""",
            message["content"].toString(),
        )
    }

    @Test
    fun `requestBody omits non-positive max tokens and empty optional fields`() {
        val body = ResponsesUpstream.requestBody(
            json(
                """
                {"model":"m","messages":[],"max_tokens":0,"max_completion_tokens":-5,
                 "temperature":null,"metadata":null,"tools":[],"tool_choice":"",
                 "response_format":null,"reasoning_effort":"   "}
                """.trimIndent(),
            ),
        )
        assertEquals(setOf("model", "input", "stream", "store"), body.keys)
        assertEquals(false, body["stream"]?.jsonPrimitive?.boolean)
        assertEquals(false, body["store"]?.jsonPrimitive?.boolean)
        assertEquals("""[]""", body["input"].toString())
        assertNull(body["instructions"])
        assertNull(body["max_output_tokens"])
        assertNull(body["prompt_cache_key"])
    }

    @Test
    fun `requestBody resolves prompt_cache_key explicit identity and stable prefix`() {
        // 显式给出（含首尾空白）时原样 trim 后保留
        val explicit = ResponsesUpstream.requestBody(
            json("""{"prompt_cache_key":" pk-1 ","user":"u","messages":[{"role":"user","content":"hi"}]}"""),
        )
        assertEquals("pk-1", explicit.str("prompt_cache_key"))

        // metadata.user_id 优先于 user，派生值与请求体其余部分无关且形如 UUID
        val byMetadata = ResponsesUpstream.requestBody(
            json("""{"metadata":{"user_id":"user-42"},"messages":[{"role":"user","content":"hi"}]}"""),
        )
        val sameMetadata = ResponsesUpstream.requestBody(
            json("""{"user":"ignored","metadata":{"user_id":"user-42"},"messages":[{"role":"system","content":"s"}]}"""),
        )
        val otherMetadata = ResponsesUpstream.requestBody(
            json("""{"metadata":{"user_id":"user-43"},"messages":[{"role":"user","content":"hi"}]}"""),
        )
        val key = byMetadata.str("prompt_cache_key")
        assertNotNull(key)
        assertTrue(uuidLike.matches(key!!))
        assertEquals(key, sameMetadata.str("prompt_cache_key"))
        assertNotEquals(key, otherMetadata.str("prompt_cache_key"))

        // 退到 user
        val byUser = ResponsesUpstream.requestBody(
            json("""{"user":"u-9","messages":[{"role":"user","content":"hi"}]}"""),
        )
        val otherUser = ResponsesUpstream.requestBody(
            json("""{"user":"u-10","messages":[{"role":"user","content":"hi"}]}"""),
        )
        val userKey = byUser.str("prompt_cache_key")
        assertNotNull(userKey)
        assertTrue(uuidLike.matches(userKey!!))
        assertNotEquals(userKey, otherUser.str("prompt_cache_key"))

        // 无身份字段时按 instructions + 到第一条 user 项为止的前缀派生：追加历史不改 key
        val first = ResponsesUpstream.requestBody(
            json("""{"messages":[{"role":"system","content":"sys"},{"role":"user","content":"hello"}]}"""),
        )
        val second = ResponsesUpstream.requestBody(
            json(
                """{"messages":[{"role":"system","content":"sys"},{"role":"user","content":"hello"},
                   {"role":"assistant","content":"reply"},{"role":"user","content":"next"}]}""",
            ),
        )
        val different = ResponsesUpstream.requestBody(
            json("""{"messages":[{"role":"system","content":"sys2"},{"role":"user","content":"hello"}]}"""),
        )
        assertNotNull(first.str("prompt_cache_key"))
        assertEquals(first.str("prompt_cache_key"), second.str("prompt_cache_key"))
        assertNotEquals(first.str("prompt_cache_key"), different.str("prompt_cache_key"))
    }

    // ── parseResponse ─────────────────────────────────────────────────────────

    @Test
    fun `parseResponse collects text reasoning tools and usage`() {
        val parsed = ResponsesUpstream.parseResponse(
            """
            {"id":"resp_1","status":"completed",
             "output":[
               {"type":"reasoning","summary":[{"type":"summary_text","text":"先想一下"}]},
               {"type":"message","role":"assistant","content":[{"type":"output_text","text":"你好"}]},
               {"type":"function_call","call_id":"call_9","name":"weather","arguments":"{\"city\":\"北京\"}"}
             ],
             "usage":{"input_tokens":12,"output_tokens":34,"total_tokens":46}}
            """.trimIndent(),
        )
        assertEquals("你好", parsed.content)
        assertEquals("先想一下", parsed.reasoning)
        assertEquals(1, parsed.toolCalls.size)
        assertEquals("call_9", parsed.toolCalls[0].id)
        assertEquals("weather", parsed.toolCalls[0].name)
        assertEquals("{\"city\":\"北京\"}", parsed.toolCalls[0].arguments)
        assertEquals(2, parsed.toolCalls[0].index)
        assertEquals("tool_calls", parsed.finishReason)
        assertEquals(12, parsed.usage!!.promptTokens)
        assertEquals(46, parsed.usage!!.totalTokens)
    }

    @Test
    fun `parseResponse maps incomplete to length`() {
        val parsed = ResponsesUpstream.parseResponse(
            """{"status":"incomplete","output":[{"type":"message","content":[{"type":"output_text","text":"半句"}]}]}""",
        )
        assertEquals("length", parsed.finishReason)
        assertEquals("半句", parsed.content)
        assertNull(parsed.usage)
    }

    @Test
    fun `parseResponse maps content_filter and unknown incomplete reasons`() {
        val filtered = ResponsesUpstream.parseResponse(
            """{"status":"incomplete","incomplete_details":{"reason":"content_filter"},
                "output":[{"type":"message","content":[{"type":"output_text","text":"被截断"}]}]}""",
        )
        assertEquals("content_filter", filtered.finishReason)
        assertEquals("被截断", filtered.content)

        val explicitMax = ResponsesUpstream.parseResponse(
            """{"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},"output":[]}""",
        )
        assertEquals("length", explicitMax.finishReason)

        val unknown = ResponsesUpstream.parseResponse(
            """{"status":"incomplete","incomplete_details":{"reason":"server_error"},"output":[]}""",
        )
        assertEquals("server_error", unknown.finishReason)

        // incomplete 优先于 tool_calls：工具调用还没跑完就被截断，不能当正常 tool_calls 收尾
        val toolAndIncomplete = ResponsesUpstream.parseResponse(
            """{"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},
                "output":[{"type":"function_call","call_id":"call_1","name":"f","arguments":"{}"}]}""",
        )
        assertEquals("length", toolAndIncomplete.finishReason)
        assertEquals(1, toolAndIncomplete.toolCalls.size)
    }

    @Test
    fun `parseResponse appends refusal and reasoning content fallback`() {
        val parsed = ResponsesUpstream.parseResponse(
            """
            {"status":"completed","output":[
              {"type":"message","role":"assistant","content":[
                {"type":"output_text","text":"前半"},
                {"type":"refusal","refusal":"我不能"},
                {"type":"output_text","text":" 后半"}
              ]},
              {"type":"reasoning","summary":[{"type":"summary_text","text":"摘要1"},{"type":"summary_text","text":"摘要2"}]},
              {"type":"reasoning","summary":[],"content":[{"type":"reasoning_text","text":"内部"}]}
            ]}
            """.trimIndent(),
        )
        assertEquals("前半我不能 后半", parsed.content)
        assertEquals("摘要1\n摘要2\n内部", parsed.reasoning)
        assertEquals("stop", parsed.finishReason)
        assertTrue(parsed.toolCalls.isEmpty())
    }

    @Test
    fun `parseResponse maps custom tool calls and function call id fallback`() {
        val parsed = ResponsesUpstream.parseResponse(
            """
            {"status":"completed","output":[
              {"type":"message","content":[{"type":"output_text","text":"好"}]},
              {"type":"function_call","id":"fc_only","name":"weather","arguments":""},
              {"type":"custom_tool_call","call_id":"call_c","name":"sql","input":"SELECT 1"},
              {"type":"custom_tool_call","call_id":"call_j","name":"cfg","input":"{\"a\":1}"}
            ]}
            """.trimIndent(),
        )
        assertEquals("好", parsed.content)
        assertEquals(3, parsed.toolCalls.size)
        assertEquals("fc_only", parsed.toolCalls[0].id)
        assertEquals("weather", parsed.toolCalls[0].name)
        assertEquals("{}", parsed.toolCalls[0].arguments)
        assertEquals(1, parsed.toolCalls[0].index)
        assertEquals("call_c", parsed.toolCalls[1].id)
        assertEquals("sql", parsed.toolCalls[1].name)
        assertEquals("""{"input":"SELECT 1"}""", parsed.toolCalls[1].arguments)
        assertEquals(2, parsed.toolCalls[1].index)
        // 自由文本本身是 JSON 对象时照原样作为参数
        assertEquals("call_j", parsed.toolCalls[2].id)
        assertEquals("""{"a":1}""", parsed.toolCalls[2].arguments)
        assertEquals("tool_calls", parsed.finishReason)
    }

    @Test
    fun `parseResponse throws on failed status and error body`() {
        val failed = try {
            ResponsesUpstream.parseResponse("""{"status":"failed","error":{"message":"内容被拒"}}""")
            throw AssertionError("expected UpstreamException")
        } catch (e: UpstreamException) {
            e
        }
        assertEquals(502, failed.status)
        assertEquals("内容被拒", failed.body)

        val cancelled = try {
            ResponsesUpstream.parseResponse("""{"status":"cancelled","output":[]}""")
            throw AssertionError("expected UpstreamException")
        } catch (e: UpstreamException) {
            e
        }
        assertEquals(502, cancelled.status)

        val rootError = try {
            ResponsesUpstream.parseResponse("""{"error":{"message":"invalid key","type":"invalid_request_error"}}""")
            throw AssertionError("expected UpstreamException")
        } catch (e: UpstreamException) {
            e
        }
        assertEquals(400, rootError.status)
        assertEquals("invalid key", rootError.body)

        val garbage = try {
            ResponsesUpstream.parseResponse("not json")
            throw AssertionError("expected UpstreamException")
        } catch (e: UpstreamException) {
            e
        }
        assertEquals(502, garbage.status)
        assertEquals("not json", garbage.body)
    }

    @Test
    fun `parseResponse unwraps response object and reads usage aliases and cache details`() {
        val wrapped = ResponsesUpstream.parseResponse(
            """
            {"type":"response.completed","response":{"id":"r","status":"completed",
              "output":[{"type":"message","content":[{"type":"output_text","text":"hi"}]}],
              "usage":{"input_tokens":100,"input_tokens_details":{"cached_tokens":40},
                       "output_tokens":20,"output_tokens_details":{"reasoning_tokens":7},"total_tokens":120}}}
            """.trimIndent(),
        )
        assertEquals("hi", wrapped.content)
        assertEquals("stop", wrapped.finishReason)
        assertEquals(100, wrapped.usage!!.promptTokens)
        assertEquals(20, wrapped.usage!!.completionTokens)
        assertEquals(120, wrapped.usage!!.totalTokens)
        assertEquals(40, wrapped.usage!!.cacheReadTokens)
        assertEquals(0, wrapped.usage!!.cacheCreationTokens)

        // 兼容 chat 形态的 usage 别名，total 缺失时用 prompt + completion 兜底
        val chatShaped = ResponsesUpstream.parseResponse(
            """{"status":"completed","output":[],"usage":{"prompt_tokens":3,"completion_tokens":4}}""",
        )
        assertNull(chatShaped.content)
        assertNull(chatShaped.reasoning)
        assertEquals("stop", chatShaped.finishReason)
        assertEquals(3, chatShaped.usage!!.promptTokens)
        assertEquals(4, chatShaped.usage!!.completionTokens)
        assertEquals(7, chatShaped.usage!!.totalTokens)

        // 全 0 的 usage 视为没上报
        val zeroUsage = ResponsesUpstream.parseResponse(
            """{"status":"completed","output":[],"usage":{"input_tokens":0,"output_tokens":0}}""",
        )
        assertNull(zeroUsage.usage)
    }

    // ── StreamDecoder ─────────────────────────────────────────────────────────

    @Test
    fun `stream decoder emits text tool deltas and finish`() {
        val decoder = ResponsesUpstream.StreamDecoder()
        val chunks = mutableListOf<ProviderChunk>()
        chunks += decoder.decode("response.output_text.delta", """{"type":"response.output_text.delta","delta":"你"}""")
        chunks += decoder.decode("response.output_text.delta", """{"type":"response.output_text.delta","delta":"好"}""")
        chunks += decoder.decode(
            "response.output_item.added",
            """{"type":"response.output_item.added","output_index":1,"item":{"type":"function_call","call_id":"call_2","name":"weather"}}""",
        )
        chunks += decoder.decode(
            "response.function_call_arguments.delta",
            """{"type":"response.function_call_arguments.delta","output_index":1,"delta":"{\"city\":"}""",
        )
        chunks += decoder.decode(
            "response.completed",
            """{"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":5,"output_tokens":7,"total_tokens":12}}}""",
        )
        val texts = chunks.filterIsInstance<ProviderChunk.Text>().map { it.text }
        assertEquals(listOf("你", "好"), texts)
        val tool = chunks.filterIsInstance<ProviderChunk.ToolCallDelta>()
        assertEquals("call_2", tool[0].id)
        assertEquals("weather", tool[0].name)
        assertEquals(0, tool[0].index)
        assertEquals("{\"city\":", tool[1].argumentsDelta)
        assertEquals(0, tool[1].index)
        val usage = chunks.filterIsInstance<ProviderChunk.Usage>().single()
        assertEquals(12, usage.totalTokens)
        // 本轮宣告过工具调用，finish 口径是 tool_calls
        assertEquals("tool_calls", chunks.filterIsInstance<ProviderChunk.Finish>().single().reason)
        assertTrue(decoder.closing().isEmpty())
    }

    @Test
    fun `stream decoder reads event type from payload when event line missing`() {
        val decoder = ResponsesUpstream.StreamDecoder()
        val chunks = decoder.decode(null, """{"type":"response.reasoning_text.delta","delta":"想"}""")
        assertEquals("想", chunks.filterIsInstance<ProviderChunk.Reasoning>().single().text)
        assertTrue(decoder.decode(null, "").isEmpty())
    }

    @Test
    fun `stream decoder emits refusal and reasoning summary deltas`() {
        val decoder = ResponsesUpstream.StreamDecoder()
        assertTrue(decoder.decode("response.created", """{"type":"response.created","response":{"id":"r"}}""").isEmpty())
        val chunks = mutableListOf<ProviderChunk>()
        chunks += decoder.decode(
            "response.reasoning_summary_text.delta",
            """{"type":"response.reasoning_summary_text.delta","delta":"想"}""",
        )
        chunks += decoder.decode(null, """{"type":"response.reasoning_summary_text.delta","delta":"法"}""")
        chunks += decoder.decode("response.refusal.delta", """{"type":"response.refusal.delta","delta":"不行"}""")
        chunks += decoder.decode("response.output_text.delta", """{"type":"response.output_text.delta","delta":""}""")
        chunks += decoder.decode("response.output_text.delta", """{"type":"response.output_text.delta","delta":"好"}""")
        assertEquals(listOf("想", "法"), chunks.filterIsInstance<ProviderChunk.Reasoning>().map { it.text })
        assertEquals(listOf("不行", "好"), chunks.filterIsInstance<ProviderChunk.Text>().map { it.text })
        assertTrue(chunks.filterIsInstance<ProviderChunk.Finish>().isEmpty())
    }

    @Test
    fun `stream decoder reports usage details on completed response`() {
        val decoder = ResponsesUpstream.StreamDecoder()
        val chunks = decoder.decode(
            "response.completed",
            """{"type":"response.completed","response":{"status":"completed",
                "usage":{"input_tokens":100,"input_tokens_details":{"cached_tokens":40},
                         "output_tokens":20,"output_tokens_details":{"reasoning_tokens":9},
                         "total_tokens":150}}}""",
        )
        val usage = chunks.filterIsInstance<ProviderChunk.Usage>().single()
        assertEquals(100, usage.promptTokens)
        assertEquals(20, usage.completionTokens)
        assertEquals(150, usage.totalTokens)
        assertEquals(40, usage.cacheReadTokens)
        assertNull(usage.cacheCreationTokens)
        assertEquals("stop", chunks.filterIsInstance<ProviderChunk.Finish>().single().reason)
        // 终态之后的任何事件都被吞掉
        assertTrue(decoder.decode("response.output_text.delta", """{"delta":"after"}""").isEmpty())
        assertTrue(decoder.decode("response.completed", """{"type":"response.completed"}""").isEmpty())
    }

    @Test
    fun `stream decoder keeps usage from event root and response done alias`() {
        val decoder = ResponsesUpstream.StreamDecoder()
        val chunks = decoder.decode(
            "response.completed",
            """{"type":"response.completed","usage":{"input_tokens":2,"output_tokens":3,"total_tokens":5}}""",
        )
        val usage = chunks.filterIsInstance<ProviderChunk.Usage>().single()
        assertEquals(2, usage.promptTokens)
        assertEquals(3, usage.completionTokens)
        assertEquals(5, usage.totalTokens)
        assertNull(usage.cacheReadTokens)
        assertEquals("stop", chunks.filterIsInstance<ProviderChunk.Finish>().single().reason)

        val doneDecoder = ResponsesUpstream.StreamDecoder()
        val doneChunks = doneDecoder.decode(
            "response.done",
            """{"type":"response.done","response":{"status":"completed","usage":{"input_tokens":1,"output_tokens":1,"total_tokens":2}}}""",
        )
        assertEquals(2, doneChunks.filterIsInstance<ProviderChunk.Usage>().single().totalTokens)
        assertEquals("stop", doneChunks.filterIsInstance<ProviderChunk.Finish>().single().reason)
    }

    @Test
    fun `stream decoder maps incomplete events to length or content filter`() {
        val maxTokens = ResponsesUpstream.StreamDecoder()
        maxTokens.decode("response.output_text.delta", """{"type":"response.output_text.delta","delta":"半句"}""")
        val first = maxTokens.decode(
            "response.incomplete",
            """{"type":"response.incomplete","response":{"status":"incomplete",
                "incomplete_details":{"reason":"max_output_tokens"},
                "usage":{"input_tokens":4,"output_tokens":2,"total_tokens":6}}}""",
        )
        assertEquals(6, first.filterIsInstance<ProviderChunk.Usage>().single().totalTokens)
        assertEquals("length", first.filterIsInstance<ProviderChunk.Finish>().single().reason)
        assertTrue(maxTokens.decode("response.completed", """{"type":"response.completed","response":{"status":"completed"}}""").isEmpty())

        val filtered = ResponsesUpstream.StreamDecoder()
        val second = filtered.decode(
            "response.incomplete",
            """{"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":{"reason":"content_filter"}}}""",
        )
        assertEquals("content_filter", second.filterIsInstance<ProviderChunk.Finish>().single().reason)

        // completed 帧里 status=incomplete 同样按 incomplete_details 收尾
        val missing = ResponsesUpstream.StreamDecoder()
        val third = missing.decode(
            "response.completed",
            """{"type":"response.completed","response":{"status":"incomplete"}}""",
        )
        assertEquals("length", third.filterIsInstance<ProviderChunk.Finish>().single().reason)

        // 认不出的原因原样带出
        val unknown = ResponsesUpstream.StreamDecoder()
        val fourth = unknown.decode(
            "response.incomplete",
            """{"type":"response.incomplete","incomplete_details":{"reason":"custom_reason"}}""",
        )
        assertEquals("custom_reason", fourth.filterIsInstance<ProviderChunk.Finish>().single().reason)
    }

    @Test
    fun `stream decoder fails on response failed error events`() {
        val failed = ResponsesUpstream.StreamDecoder()
        val first = errors {
            failed.decode(
                "response.failed",
                """{"type":"response.failed","response":{"status":"failed","error":{"code":"server_error","message":"boom"}}}""",
            )
        }
        assertEquals(502, first.status)
        assertEquals("boom", first.body)
        assertTrue(failed.decode(null, """{"type":"response.output_text.delta","delta":"x"}""").isEmpty())

        val failedOnCompleted = ResponsesUpstream.StreamDecoder()
        val second = errors {
            failedOnCompleted.decode(
                "response.completed",
                """{"type":"response.completed","response":{"status":"failed","error":{"message":"bad"}}}""",
            )
        }
        assertEquals(502, second.status)
        assertEquals("bad", second.body)

        val cancelled = ResponsesUpstream.StreamDecoder()
        val third = errors {
            cancelled.decode("response.completed", """{"type":"response.completed","response":{"status":"cancelled"}}""")
        }
        assertEquals(502, third.status)

        val errorEvent = ResponsesUpstream.StreamDecoder()
        val fourth = errors {
            errorEvent.decode("error", """{"type":"error","error":{"message":"rate limited"}}""")
        }
        assertEquals(400, fourth.status)
        assertEquals("rate limited", fourth.body)

        val bareError = ResponsesUpstream.StreamDecoder()
        val fifth = errors {
            bareError.decode("error", """{"type":"error","message":"oops"}""")
        }
        assertEquals(400, fifth.status)
        assertEquals("oops", fifth.body)

        val silentError = ResponsesUpstream.StreamDecoder()
        val sixth = errors {
            silentError.decode("error", """{"type":"error"}""")
        }
        assertEquals(400, sixth.status)
        assertNotNull(sixth.body)
    }

    @Test
    fun `stream decoder wraps custom tool call input deltas`() {
        val decoder = ResponsesUpstream.StreamDecoder()
        val chunks = mutableListOf<ProviderChunk>()
        chunks += decoder.decode(
            "response.output_item.added",
            """{"type":"response.output_item.added","output_index":0,"item":{"id":"ctc_1","type":"custom_tool_call","call_id":"call_c","name":"sql"}}""",
        )
        chunks += decoder.decode(
            "response.custom_tool_call_input.delta",
            """{"type":"response.custom_tool_call_input.delta","item_id":"ctc_1","output_index":0,"delta":"SELECT "}""",
        )
        chunks += decoder.decode(
            "response.custom_tool_call_input.delta",
            """{"type":"response.custom_tool_call_input.delta","output_index":0,"delta":"1"}""",
        )
        // 已流式收到输入，done 快照不再重复发送
        chunks += decoder.decode(
            "response.custom_tool_call_input.done",
            """{"type":"response.custom_tool_call_input.done","item_id":"ctc_1","output_index":0,"input":"SELECT 1"}""",
        )
        chunks += decoder.decode("response.completed", """{"type":"response.completed","response":{"status":"completed"}}""")
        val delta = chunks.filterIsInstance<ProviderChunk.ToolCallDelta>()
        assertEquals(3, delta.size)
        assertEquals(0, delta[0].index)
        assertEquals("call_c", delta[0].id)
        assertEquals("sql", delta[0].name)
        assertEquals("", delta[0].argumentsDelta)
        assertEquals("SELECT ", delta[1].argumentsDelta)
        assertNull(delta[1].name)
        assertEquals("1", delta[2].argumentsDelta)
        assertEquals(0, delta[2].index)
        assertEquals("tool_calls", chunks.filterIsInstance<ProviderChunk.Finish>().single().reason)
    }

    @Test
    fun `stream decoder emits full arguments from output item done without deltas`() {
        val decoder = ResponsesUpstream.StreamDecoder()
        val chunks = mutableListOf<ProviderChunk>()
        chunks += decoder.decode(
            "response.output_item.added",
            """{"type":"response.output_item.added","output_index":1,"item":{"type":"function_call","call_id":"call_d","name":"weather"}}""",
        )
        chunks += decoder.decode(
            "response.output_item.done",
            """{"type":"response.output_item.done","output_index":1,"item":{"type":"function_call","call_id":"call_d","name":"weather","arguments":"{\"city\":\"北京\"}"}}""",
        )
        assertTrue(chunks.filterIsInstance<ProviderChunk.Finish>().isEmpty())
        chunks += decoder.decode("response.completed", """{"type":"response.completed","response":{"status":"completed"}}""")
        val delta = chunks.filterIsInstance<ProviderChunk.ToolCallDelta>()
        assertEquals(2, delta.size)
        assertEquals("call_d", delta[0].id)
        assertEquals("weather", delta[0].name)
        assertEquals("", delta[0].argumentsDelta)
        assertNull(delta[1].id)
        assertNull(delta[1].name)
        assertEquals("{\"city\":\"北京\"}", delta[1].argumentsDelta)
        assertEquals(0, delta[1].index)
        assertEquals("tool_calls", chunks.filterIsInstance<ProviderChunk.Finish>().single().reason)
    }

    @Test
    fun `stream decoder buffers arguments until name arrives`() {
        val decoder = ResponsesUpstream.StreamDecoder()
        val chunks = mutableListOf<ProviderChunk>()
        // 参数增量先到、名称后到：先缓冲，不宣告空名称工具
        assertTrue(
            decoder.decode(
                "response.function_call_arguments.delta",
                """{"type":"response.function_call_arguments.delta","item_id":"fc_1","output_index":0,"delta":"{\"a\":"}""",
            ).isEmpty(),
        )
        chunks += decoder.decode(
            "response.output_item.added",
            """{"type":"response.output_item.added","output_index":0,"item":{"id":"fc_1","type":"function_call","call_id":"call_9","name":"lookup"}}""",
        )
        chunks += decoder.decode(
            "response.function_call_arguments.delta",
            """{"type":"response.function_call_arguments.delta","item_id":"fc_1","delta":"1}"}""",
        )
        chunks += decoder.decode("response.completed", """{"type":"response.completed","response":{"status":"completed"}}""")
        val delta = chunks.filterIsInstance<ProviderChunk.ToolCallDelta>()
        assertEquals(3, delta.size)
        // 名称到达时一次性宣告 id/name 并冲刷缓冲的参数
        assertEquals("call_9", delta[0].id)
        assertEquals("lookup", delta[0].name)
        assertEquals("", delta[0].argumentsDelta)
        assertEquals("{\"a\":", delta[1].argumentsDelta)
        assertEquals(0, delta[1].index)
        assertEquals("1}", delta[2].argumentsDelta)
        assertEquals(0, delta[2].index)
        assertEquals("tool_calls", chunks.filterIsInstance<ProviderChunk.Finish>().single().reason)
    }

    @Test
    fun `stream decoder binds parallel tool deltas by item identifier and rejects conflicts`() {
        val decoder = ResponsesUpstream.StreamDecoder()
        val chunks = mutableListOf<ProviderChunk>()
        chunks += decoder.decode(
            "response.output_item.added",
            """{"type":"response.output_item.added","output_index":1,"item":{"id":"fc_a","type":"function_call","call_id":"call_a","name":"alpha"}}""",
        )
        chunks += decoder.decode(
            "response.output_item.added",
            """{"type":"response.output_item.added","output_index":2,"item":{"id":"fc_b","type":"function_call","call_id":"call_b","name":"beta"}}""",
        )
        // 乱序到达的参数增量按 item_id 归位，不按「最近的工具」猜
        chunks += decoder.decode(
            "response.function_call_arguments.delta",
            """{"type":"response.function_call_arguments.delta","item_id":"fc_b","output_index":2,"delta":"{\"b\":1}"}""",
        )
        chunks += decoder.decode(
            "response.function_call_arguments.delta",
            """{"type":"response.function_call_arguments.delta","item_id":"fc_a","output_index":1,"delta":"{\"a\":1}"}""",
        )
        chunks += decoder.decode("response.completed", """{"type":"response.completed","response":{"status":"completed"}}""")
        val delta = chunks.filterIsInstance<ProviderChunk.ToolCallDelta>()
        assertEquals(4, delta.size)
        assertEquals(0, delta[0].index)
        assertEquals("call_a", delta[0].id)
        assertEquals("alpha", delta[0].name)
        assertEquals(1, delta[1].index)
        assertEquals("call_b", delta[1].id)
        assertEquals("beta", delta[1].name)
        assertEquals(1, delta[2].index)
        assertNull(delta[2].name)
        assertEquals("{\"b\":1}", delta[2].argumentsDelta)
        assertEquals(0, delta[3].index)
        assertNull(delta[3].name)
        assertEquals("{\"a\":1}", delta[3].argumentsDelta)
        assertEquals("tool_calls", chunks.filterIsInstance<ProviderChunk.Finish>().single().reason)

        // 同一事件里的 item_id 与 output_index 指向不同调用：宁可失败也不拼错参数
        val conflicting = ResponsesUpstream.StreamDecoder()
        conflicting.decode(
            "response.output_item.added",
            """{"type":"response.output_item.added","output_index":1,"item":{"id":"fc_a","type":"function_call","call_id":"call_a","name":"alpha"}}""",
        )
        conflicting.decode(
            "response.output_item.added",
            """{"type":"response.output_item.added","output_index":2,"item":{"id":"fc_b","type":"function_call","call_id":"call_b","name":"beta"}}""",
        )
        val conflict = errors {
            conflicting.decode(
                "response.function_call_arguments.delta",
                """{"type":"response.function_call_arguments.delta","item_id":"fc_b","output_index":1,"delta":"x"}""",
            )
        }
        assertEquals(502, conflict.status)
        assertTrue(conflicting.decode(null, """{"type":"response.output_text.delta","delta":"x"}""").isEmpty())
    }
}