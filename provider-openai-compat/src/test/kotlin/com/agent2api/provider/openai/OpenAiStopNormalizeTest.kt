package com.agent2api.provider.openai

import com.agent2api.provider.ChatRequest
import com.agent2api.provider.OutboundRequest
import com.agent2api.provider.ProviderConfig
import com.agent2api.provider.ProviderContext
import com.agent2api.provider.ProviderCredentials
import com.agent2api.provider.UpstreamHttp
import com.agent2api.provider.UpstreamHttpResponse
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** Upstream v3.7.6 stop normalization reaching each Chat wire format. */
class OpenAiStopNormalizeTest {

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
        requestId = "stop-test",
    )

    private fun chatPayload(stop: kotlinx.serialization.json.JsonElement) = buildJsonObject {
        put("model", "public-model")
        put("stream", true)
        put("temperature", 0.2)
        put("stop", stop)
        put("messages", JsonArray(emptyList()))
    }

    @Test
    fun stringStopBecomesArrayOnRawChatWire() = runTest {
        val payload = chatPayload(JsonPrimitive("\n\n"))

        val plan = provider().buildChatRequest(ChatRequest(payload, "public-model", true), context())
        val body = plan.body as JsonObject

        assertEquals(JsonArray(listOf(JsonPrimitive("\n\n"))), body["stop"])
        assertEquals("upstream-model", (body["model"] as JsonPrimitive).content)
        assertEquals(JsonPrimitive(true), body["stream"])
        assertEquals(JsonPrimitive(0.2), body["temperature"])
        assertEquals("application/json", plan.headers["Content-Type"])
        assertEquals("https://api.example.com/v1/chat/completions", plan.url)
    }

    @Test
    fun emptyAndAllEmptyStopShapesAreRemovedOnRawChatWire() = runTest {
        listOf(
            JsonPrimitive(""),
            JsonArray(emptyList()),
            JsonArray(listOf(JsonPrimitive(""), JsonPrimitive(""))),
        ).forEachIndexed { index, stop ->
            val payload = chatPayload(stop)
            val body = provider().buildChatRequest(ChatRequest(payload, "public-model", true), context()).body as JsonObject
            assertFalse("stop should be removed for shape #$index", body.containsKey("stop"))
        }
    }

    @Test
    fun mixedArrayFiltersOnlyEmptyStringsOnRawChatWire() = runTest {
        val body = provider().buildChatRequest(
            ChatRequest(
                chatPayload(JsonArray(listOf(JsonPrimitive("END"), JsonPrimitive(""), JsonPrimitive("   "), JsonNull))),
                "public-model",
                true,
            ),
            context(),
        ).body as JsonObject

        assertEquals(
            JsonArray(listOf(JsonPrimitive("END"), JsonPrimitive("   "), JsonNull)),
            body["stop"],
        )
    }

    @Test
    fun validArrayIsPassedThroughUnchanged() = runTest {
        val stop = JsonArray(listOf(JsonPrimitive("\n\n"), JsonPrimitive("END")))

        val body = provider().buildChatRequest(
            ChatRequest(chatPayload(stop), "public-model", true),
            context(),
        ).body as JsonObject

        assertEquals(stop, body["stop"])
    }

    @Test
    fun anthropicReceivesNormalizedArrayAsStopSequences() = runTest {
        val plan = provider().buildChatRequest(
            ChatRequest(chatPayload(JsonPrimitive("END")), "claude-3-5-sonnet", true),
            context(protocol = AnthropicUpstream.PROTOCOL, baseUrl = "https://api.anthropic.com"),
        )
        val body = plan.body as JsonObject

        assertEquals("https://api.anthropic.com/v1/messages", plan.url)
        assertFalse(body.containsKey("stop"))
        assertEquals(JsonArray(listOf(JsonPrimitive("END"))), body["stop_sequences"])
    }

    @Test
    fun anthropicDoesNotReceiveStopSequencesForEmptyStop() = runTest {
        val plan = provider().buildChatRequest(
            ChatRequest(chatPayload(JsonPrimitive("")), "claude-3-5-sonnet", true),
            context(protocol = AnthropicUpstream.PROTOCOL, baseUrl = "https://api.anthropic.com"),
        )
        val body = plan.body as JsonObject

        assertFalse(body.containsKey("stop"))
        assertFalse(body.containsKey("stop_sequences"))
    }

    @Test
    fun requestPayloadIsNotMutatedByBuildChatRequest() = runTest {
        val payload = chatPayload(JsonPrimitive("END"))

        provider().buildChatRequest(ChatRequest(payload, "public-model", true), context())

        assertEquals(JsonPrimitive("END"), payload["stop"])
        assertFalse(payload["stop"] is JsonArray)
    }
}
