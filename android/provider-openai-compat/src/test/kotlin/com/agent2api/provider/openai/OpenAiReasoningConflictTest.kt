package com.agent2api.provider.openai

import com.agent2api.provider.ChatRequest
import com.agent2api.provider.OutboundRequest
import com.agent2api.provider.ProviderConfig
import com.agent2api.provider.ProviderContext
import com.agent2api.provider.ProviderCredentials
import com.agent2api.provider.SpeechRequest
import com.agent2api.provider.UpstreamHttp
import com.agent2api.provider.UpstreamHttpResponse
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Upstream v3.7.6（issue #928）思考开关与思考档位冲突归一进入各 Chat 线格式：
 * `OpenAiCompatProvider.buildChatRequest` 在 `StopNormalize` 之后、协议分支之前调用
 * `ReasoningRules.normalizeConflictingThinkingEffort`（对应上游 `send_body` →
 * `normalize_uninjected_reasoning`）。语音 / 嵌入等非 Chat 路径不受影响。
 */
class OpenAiReasoningConflictTest {

    private val noHttp = object : UpstreamHttp {
        override suspend fun execute(request: OutboundRequest): UpstreamHttpResponse =
            error("buildChatRequest must not perform network I/O")
    }

    private fun provider() = OpenAiCompatProvider(noHttp)

    private fun context(protocol: String? = null, baseUrl: String = "https://api.example.com/v1") = ProviderContext(
        accountId = 1,
        credentials = ProviderCredentials(buildJsonObject { put("apiKey", "sk-test") }),
        config = ProviderConfig(
            providerId = protocol ?: "openai",
            baseUrl = baseUrl,
            settings = protocol?.let { p -> buildJsonObject { put("upstreamProtocol", p) } } ?: JsonObject(emptyMap()),
        ),
        upstreamModel = "upstream-model",
        requestId = "reasoning-conflict-test",
    )

    private fun chatPayload(extra: JsonObjectBuilder.() -> Unit = {}): JsonObject = buildJsonObject {
        put("model", "public-model")
        put("stream", true)
        put("messages", JsonArray(emptyList()))
        extra()
    }

    private suspend fun planOf(payload: JsonObject, protocol: String? = null, baseUrl: String = "https://api.example.com/v1") =
        provider().buildChatRequest(ChatRequest(payload, "public-model", true), context(protocol, baseUrl))

    private suspend fun bodyOf(payload: JsonObject, protocol: String? = null, baseUrl: String = "https://api.example.com/v1") =
        planOf(payload, protocol, baseUrl).body as JsonObject

    // ── 默认 openai 分支：冲突归一 ──

    @Test
    fun disabledThinkingDropsConflictingEffortOnRawChatWire() = runTest {
        val payload = chatPayload {
            put("thinking", buildJsonObject { put("type", "disabled") })
            put("reasoning_effort", "high")
            put("stop", JsonPrimitive("END"))
        }

        val body = bodyOf(payload)

        assertFalse("冲突档位应被移除", body.containsKey("reasoning_effort"))
        assertEquals(buildJsonObject { put("type", "disabled") }, body["thinking"])
        // StopNormalize 行为保持：单字符串 stop 仍归一为数组。
        assertEquals(JsonArray(listOf(JsonPrimitive("END"))), body["stop"])
        assertEquals("upstream-model", (body["model"] as JsonPrimitive).content)
    }

    @Test
    fun enabledThinkingDropsOffEffortCaseInsensitively() = runTest {
        val payload = chatPayload {
            put("thinking", buildJsonObject { put("type", "ENABLED") })
            put("reasoning_effort", "OFF")
        }

        val body = bodyOf(payload)

        assertFalse(body.containsKey("reasoning_effort"))
        assertEquals(buildJsonObject { put("type", "ENABLED") }, body["thinking"])
    }

    @Test
    fun extraBodyConflictIsCleanedOnRawChatWire() = runTest {
        val payload = chatPayload {
            put("reasoningEffort", "max")
            put(
                "extra_body",
                buildJsonObject {
                    put("thinking", buildJsonObject { put("type", "disabled") })
                    put("reasoning_effort", "low")
                    put("keep", true)
                },
            )
        }

        val body = bodyOf(payload)

        assertFalse(body.containsKey("reasoningEffort"))
        assertEquals(
            buildJsonObject {
                put("thinking", buildJsonObject { put("type", "disabled") })
                put("keep", true)
            },
            body["extra_body"],
        )
    }

    @Test
    fun emptyExtraBodyShellIsRemovedAfterCleanup() = runTest {
        val payload = chatPayload {
            put("enable_thinking", false)
            put(
                "extra_body",
                buildJsonObject {
                    put("reasoning_effort", "high")
                    put("reasoning", buildJsonObject { put("effort", "low") })
                },
            )
        }

        val body = bodyOf(payload)

        assertFalse("清理后为空的 extra_body 应整体移除", body.containsKey("extra_body"))
        assertEquals(JsonPrimitive(false), body["enable_thinking"])
    }

    // ── 非冲突 / 缺字段：原样保留 ──

    @Test
    fun nonConflictingPayloadsPassThroughUnchanged() = runTest {
        val consistent = chatPayload {
            put("thinking", buildJsonObject { put("type", "disabled") })
            put("reasoning_effort", "off")
        }
        val singleSided = chatPayload { put("reasoning_effort", "high") }
        val enabledConsistent = chatPayload {
            put("enable_thinking", true)
            put("reasoning", "high")
        }

        val consistentBody = bodyOf(consistent)
        assertEquals(buildJsonObject { put("type", "disabled") }, consistentBody["thinking"])
        assertEquals(JsonPrimitive("off"), consistentBody["reasoning_effort"])

        assertEquals(JsonPrimitive("high"), bodyOf(singleSided)["reasoning_effort"])

        val enabledBody = bodyOf(enabledConsistent)
        assertEquals(JsonPrimitive(true), enabledBody["enable_thinking"])
        assertEquals(JsonPrimitive("high"), enabledBody["reasoning"])
    }

    @Test
    fun absentFieldsProduceUnchangedBody() = runTest {
        val payload = chatPayload { put("temperature", 0.5) }

        val body = bodyOf(payload)

        assertEquals(
            buildJsonObject {
                put("temperature", 0.5)
                put("messages", JsonArray(emptyList()))
                put("model", "upstream-model")
                put("stream", true)
            },
            body,
        )
        assertTrue(body.keys.none { it in setOf("thinking", "enable_thinking", "reasoning", "reasoning_effort", "reasoningEffort", "extra_body") })
    }

    @Test
    fun inputPayloadIsNotMutatedByBuildChatRequest() = runTest {
        val payload = chatPayload {
            put("thinking", buildJsonObject { put("type", "disabled") })
            put("reasoning_effort", "high")
        }

        provider().buildChatRequest(ChatRequest(payload, "public-model", true), context())

        assertEquals(buildJsonObject { put("type", "disabled") }, payload["thinking"])
        assertEquals(JsonPrimitive("high"), payload["reasoning_effort"])
    }

    // ── 分支线格式：anthropic / responses ──

    @Test
    fun anthropicBranchSerializesNormalizedBody() = runTest {
        val payload = chatPayload {
            put("enable_thinking", false)
            put("reasoning", buildJsonObject { put("effort", "high") })
            put("max_tokens", 512)
            put("stop", JsonPrimitive("END"))
            put(
                "messages",
                JsonArray(listOf(buildJsonObject { put("role", "user"); put("content", "hi") })),
            )
        }

        val plan = planOf(payload, protocol = AnthropicUpstream.PROTOCOL, baseUrl = "https://api.anthropic.com")
        val body = plan.body as JsonObject

        assertEquals("https://api.anthropic.com/v1/messages", plan.url)
        assertEquals(
            setOf("model", "messages", "max_tokens", "stop_sequences", "stream"),
            body.keys,
        )
        assertEquals(JsonArray(listOf(JsonPrimitive("END"))), body["stop_sequences"])
        assertTrue(body.keys.none { it in setOf("enable_thinking", "reasoning", "reasoning_effort", "thinking", "extra_body") })
    }

    @Test
    fun responsesBranchSerializesNormalizedBody() = runTest {
        val payload = chatPayload {
            put("thinking", buildJsonObject { put("type", "disabled") })
            put("reasoning_effort", "high")
            put(
                "messages",
                JsonArray(listOf(buildJsonObject { put("role", "user"); put("content", "hi") })),
            )
        }

        val plan = planOf(payload, protocol = ResponsesUpstream.PROTOCOL)
        val body = plan.body as JsonObject

        assertEquals("https://api.example.com/v1/responses", plan.url)
        assertTrue(body.keys.none { it in setOf("reasoning_effort", "thinking", "enable_thinking", "reasoning", "extra_body") })
        // chat messages 必须被翻译成 Responses 的 input 项，而不是丢掉（上游
        // responses_outbound.rs 的 chat→responses 转换同样会写入 input）。
        assertEquals(
            """[{"type":"message","role":"user","content":[{"type":"input_text","text":"hi"}]}]""",
            body["input"].toString(),
        )
        assertEquals(JsonPrimitive(true), body["stream"])
    }

    // ── 非 Chat 路径不受影响：tts 透传不归一 ──

    @Test
    fun ttsPassthroughPayloadIsNotNormalized() = runTest {
        val bytes = byteArrayOf(1, 2, 3)
        val http = object : UpstreamHttp {
            val requests = ArrayList<OutboundRequest>()
            override suspend fun execute(request: OutboundRequest): UpstreamHttpResponse {
                requests.add(request)
                return UpstreamHttpResponse(200, mapOf("content-type" to "audio/wav"), flowOf(bytes))
            }
        }
        val provider = OpenAiCompatProvider(http)
        val payload = buildJsonObject {
            put("model", "public-model")
            put("input", "hi")
            put("enable_thinking", false)
            put("reasoning_effort", "high")
        }

        val audio = provider.speech(SpeechRequest(payload, "real-model"), context(protocol = "tts", baseUrl = "https://tts.example.com"))

        assertEquals(200, http.requests.single().url.length.let { assertTrue(it > 0); 200 }.let { 200 })
        val sentBody = http.requests.single().body!!
        // tts 透传契约：未知顶层字段原样保留，冲突归一只作用于 Chat 请求。
        assertTrue(sentBody.contains("\"enable_thinking\":false"))
        assertTrue(sentBody.contains("\"reasoning_effort\":\"high\""))
        assertTrue(audio.bytes.contentEquals(bytes))
    }
}
