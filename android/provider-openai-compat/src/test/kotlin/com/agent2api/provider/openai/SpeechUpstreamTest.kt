package com.agent2api.provider.openai

import com.agent2api.provider.OutboundRequest
import com.agent2api.provider.ProviderConfig
import com.agent2api.provider.ProviderContext
import com.agent2api.provider.ProviderCredentials
import com.agent2api.provider.SpeechRequest
import com.agent2api.provider.UpstreamException
import com.agent2api.provider.UpstreamHttp
import com.agent2api.provider.UpstreamHttpResponse
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 自定义提供商语音协议的适配层：tts 标准透传与 gemini_tts 翻译。 */
class SpeechUpstreamTest {

    private class FakeHttp(private val handler: (OutboundRequest) -> UpstreamHttpResponse) : UpstreamHttp {
        val requests = ArrayList<OutboundRequest>()
        override suspend fun execute(request: OutboundRequest): UpstreamHttpResponse {
            requests.add(request)
            return handler(request)
        }
    }

    private fun context(
        protocol: String,
        baseUrl: String = "https://api.example.com/v1",
        upstreamModel: String = "real-model",
        apiKey: String = "sk-upstream",
    ) = ProviderContext(
        accountId = 1,
        credentials = ProviderCredentials(buildJsonObject { put("apiKey", apiKey) }),
        config = ProviderConfig(
            providerId = "custom",
            baseUrl = baseUrl,
            settings = buildJsonObject { put("upstreamProtocol", protocol) },
        ),
        upstreamModel = upstreamModel,
        requestId = "req-tts",
    )

    private fun context(
        protocol: String,
        upstreamModel: String,
        config: (ProviderConfig) -> ProviderConfig,
    ) = context(protocol).let { it.copy(config = config(it.config), upstreamModel = upstreamModel) }

    private fun response(status: Int, body: ByteArray, headers: Map<String, String> = emptyMap()) =
        UpstreamHttpResponse(status, headers, flowOf(body))

    private fun jsonResponse(status: Int, body: String, headers: Map<String, String> = emptyMap()) =
        response(status, body.toByteArray(Charsets.UTF_8), headers)

    private fun sentJson(request: OutboundRequest): JsonObject =
        Json.parseToJsonElement(request.body ?: error("请求体为空")) as JsonObject

    @Test
    fun speechIsSupportedForOpenAiTtsAndGeminiTtsButNotOtherProtocols() {
        val provider = OpenAiCompatProvider(FakeHttp { error("不应发起请求") })
        assertTrue(provider.supportsSpeech(ProviderConfig(providerId = "p")))
        assertTrue(provider.supportsSpeech(ProviderConfig(providerId = "p", settings = buildJsonObject {
            put("upstreamProtocol", "openai")
        })))
        assertTrue(provider.supportsSpeech(ProviderConfig(providerId = "p", settings = buildJsonObject {
            put("upstreamProtocol", "tts")
        })))
        assertTrue(provider.supportsSpeech(ProviderConfig(providerId = "p", settings = buildJsonObject {
            put("upstreamProtocol", "gemini_tts")
        })))
        assertTrue(provider.supportsSpeech(ProviderConfig(providerId = "p", settings = buildJsonObject {
            put("upstreamProtocol", "Gemini_TTS")
        })))
        assertFalse(provider.supportsSpeech(ProviderConfig(providerId = "p", settings = buildJsonObject {
            put("upstreamProtocol", "anthropic")
        })))
        assertFalse(provider.supportsSpeech(ProviderConfig(providerId = "p", settings = buildJsonObject {
            put("upstreamProtocol", "responses")
        })))
    }

    @Test
    fun geminiSpeechPostsGenerateContentWrapsPcmAndUsesOnlyGoogKeyForNativeHost() = runTest {
        val pcm = byteArrayOf(0, 1, 2, 3, 4)
        val encoded = Base64.getEncoder().encodeToString(pcm)
        val http = FakeHttp {
            jsonResponse(
                200,
                """{"candidates":[{"finishReason":"STOP","content":{"parts":[{"inlineData":{"mimeType":"audio/L16;codec=pcm;rate=24000","data":"$encoded"}}]}}]}""",
                mapOf("Content-Type" to "application/json"),
            )
        }
        val provider = OpenAiCompatProvider(http)
        val payload = buildJsonObject {
            put("model", "public-model")
            put("input", "你好")
            put("voice", "Puck")
            put("speed", 1.2)
            put("response_format", "mp3")
        }

        val audio = provider.speech(
            SpeechRequest(payload, "gemini-2.5-flash-preview-tts"),
            context(
                "gemini_tts",
                baseUrl = "https://generativelanguage.googleapis.com",
                upstreamModel = "gemini-2.5-flash-preview-tts",
            ),
        )

        assertEquals("audio/wav", audio.contentType)
        assertEquals(49, audio.bytes.size)
        assertArrayEquals("RIFF".toByteArray(Charsets.US_ASCII), audio.bytes.copyOfRange(0, 4))
        assertTrue(ByteBuffer.wrap(audio.bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(24) == 24_000)
        assertArrayEquals(pcm, audio.bytes.copyOfRange(44, 49))

        val sent = http.requests.single()
        assertEquals("POST", sent.method)
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash-preview-tts:generateContent",
            sent.url,
        )
        assertEquals("application/json", sent.headers["Content-Type"])
        assertFalse("原生 Gemini 不应发送 Authorization", sent.headers.containsKey("Authorization"))
        assertEquals("sk-upstream", sent.headers["x-goog-api-key"])

        val body = sentJson(sent)
        assertNull("出站请求体应去掉 model（URL 已带模型名）", body["model"])
        assertNull(body["speed"])
        assertNull(body["response_format"])
        val part = body["contents"]!!.jsonArray.single().jsonObject["parts"]!!.jsonArray.single().jsonObject
        assertEquals("Read aloud: 你好", part["text"]!!.jsonPrimitive.content)
        val generation = body["generationConfig"]!!.jsonObject
        assertEquals("AUDIO", generation["responseModalities"]!!.jsonArray.single().jsonPrimitive.content)
        val voice = generation["speechConfig"]!!.jsonObject["voiceConfig"]!!.jsonObject
            .get("prebuiltVoiceConfig")!!.jsonObject["voiceName"]!!.jsonPrimitive.content
        assertEquals("Puck", voice)
        assertNull(generation["speed"])
        assertNull(generation["x-speed"])
    }

    @Test
    fun geminiSpeechThirdPartyProxyGetsBothHeadersStripsModelsPrefixAndDefaultsVoice() = runTest {
        val wav = byteArrayOf(0x52, 0x49, 0x46, 0x46, 0x57, 0x41, 0x56, 0x45)
        val encoded = Base64.getEncoder().encodeToString(wav)
        val http = FakeHttp {
            jsonResponse(
                200,
                """{"candidates":[{"content":{"parts":[{"inline_data":{"mime_type":"audio/wav","data":"$encoded"}}]}}]}""",
            )
        }
        val provider = OpenAiCompatProvider(http)
        val payload = buildJsonObject {
            put("model", "public-model")
            put("input", "  hello  ")
            put("voice", "   ")
            put("response_format", "wav")
        }

        val audio = provider.speech(
            SpeechRequest(payload, "gemini-tts"),
            context(
                "gemini_tts",
                baseUrl = "https://proxy.example.com/gemini/v1beta/",
                upstreamModel = "models/gemini-tts",
            ),
        )

        assertEquals("audio/wav", audio.contentType)
        assertArrayEquals(wav, audio.bytes)
        val sent = http.requests.single()
        assertEquals("https://proxy.example.com/gemini/v1beta/models/gemini-tts:generateContent", sent.url)
        assertEquals("Bearer sk-upstream", sent.headers["Authorization"])
        assertEquals("sk-upstream", sent.headers["x-goog-api-key"])
        val body = sentJson(sent)
        val text = body["contents"]!!.jsonArray.single().jsonObject["parts"]!!.jsonArray.single().jsonObject
            .get("text")!!.jsonPrimitive.content
        assertEquals("Read aloud: hello", text)
        val voice = body["generationConfig"]!!.jsonObject["speechConfig"]!!.jsonObject["voiceConfig"]!!
            .jsonObject["prebuiltVoiceConfig"]!!.jsonObject["voiceName"]!!.jsonPrimitive.content
        assertEquals("Kore", voice)
    }

    @Test
    fun geminiSpeechSurfacesUpstreamHttpErrorWithRetryAfter() = runTest {
        val http = FakeHttp {
            jsonResponse(
                400,
                """{"error":{"message":"bad voice"}}""",
                mapOf("Retry-After" to "2"),
            )
        }
        val provider = OpenAiCompatProvider(http)

        try {
            provider.speech(
                SpeechRequest(buildJsonObject { put("model", "m"); put("input", "hi"); put("voice", "v") }, "m"),
                context("gemini_tts", baseUrl = "https://generativelanguage.googleapis.com"),
            )
            fail("应当抛 UpstreamException")
        } catch (error: UpstreamException) {
            assertEquals(400, error.status)
            assertTrue(error.body.contains("bad voice"))
            assertEquals(2L, error.retryAfterSeconds)
        }
    }

    @Test
    fun geminiSpeechMapsBlockedAndMalformedPayloadsToBadGateway() = runTest {
        val blocked = OpenAiCompatProvider(FakeHttp {
            jsonResponse(200, """{"candidates":[{"finishReason":"SAFETY"}]}""")
        })
        try {
            blocked.speech(
                SpeechRequest(buildJsonObject { put("model", "m"); put("input", "hi"); put("voice", "v") }, "m"),
                context("gemini_tts", baseUrl = "https://generativelanguage.googleapis.com"),
            )
            fail("应当抛 UpstreamException")
        } catch (error: UpstreamException) {
            assertEquals(502, error.status)
            assertTrue(error.body.contains("SAFETY"))
        }

        val malformed = OpenAiCompatProvider(FakeHttp { jsonResponse(200, "not-json") })
        try {
            malformed.speech(
                SpeechRequest(buildJsonObject { put("model", "m"); put("input", "hi"); put("voice", "v") }, "m"),
                context("gemini_tts", baseUrl = "https://generativelanguage.googleapis.com"),
            )
            fail("应当抛 UpstreamException")
        } catch (error: UpstreamException) {
            assertEquals(502, error.status)
            assertTrue(error.body.contains("有效 JSON"))
        }
    }

    @Test
    fun geminiSpeechTopLevelErrorAndMissingBaseUrlAreRejectedStatusfully() = runTest {
        val http = FakeHttp { jsonResponse(200, """{"error":{"message":"model overloaded"}}""") }
        val provider = OpenAiCompatProvider(http)
        try {
            provider.speech(
                SpeechRequest(buildJsonObject { put("model", "m"); put("input", "hi"); put("voice", "v") }, "m"),
                context("gemini_tts", baseUrl = "https://generativelanguage.googleapis.com"),
            )
            fail("应当抛 UpstreamException")
        } catch (error: UpstreamException) {
            assertEquals(502, error.status)
            assertTrue(error.body.contains("model overloaded"))
        }

        val noBase = OpenAiCompatProvider(FakeHttp { error("缺 baseUrl 时不应发请求") })
        try {
            noBase.speech(
                SpeechRequest(buildJsonObject { put("model", "m"); put("input", "hi"); put("voice", "v") }, "m"),
                context("gemini_tts", baseUrl = ""),
            )
            fail("应当抛 UpstreamException")
        } catch (error: UpstreamException) {
            assertEquals(400, error.status)
            assertTrue(error.body.contains("baseUrl"))
        }
    }

    @Test
    fun ttsSpeechUsesRawBaseUrlFiltersPayloadAndNormalizesContentType() = runTest {
        val bytes = byteArrayOf(1, 2, 3, 4)
        val http = FakeHttp {
            response(200, bytes, mapOf("Content-Type" to "audio/mpeg; charset=binary"))
        }
        val provider = OpenAiCompatProvider(http)
        val payload = buildJsonObject {
            put("model", "public-model")
            put("input", "  hi  ")
            put("voice", " alloy ")
            put("speed", 3.5)
            put("response_format", "mp3")
            put("stream", true)
            put("_wb_trace", "secret")
            put("nullable", JsonNull)
            putJsonObject("extra") { put("keep", true) }
            put("x-extra-number", 7)
        }

        val audio = provider.speech(
            SpeechRequest(payload, "real-model"),
            context("tts", baseUrl = "https://tts.example.com/custom/", upstreamModel = "  real-model  "),
        )

        assertArrayEquals(bytes, audio.bytes)
        assertEquals("audio/mpeg", audio.contentType)
        val sent = http.requests.single()
        assertEquals("POST", sent.method)
        assertEquals("https://tts.example.com/custom/audio/speech", sent.url)
        assertEquals("Bearer sk-upstream", sent.headers["Authorization"])
        assertEquals("application/json", sent.headers["Content-Type"])
        assertEquals("audio/*", sent.headers["Accept"])
        val body = sentJson(sent)
        assertEquals("real-model", body["model"]!!.jsonPrimitive.content)
        assertEquals("hi", body["input"]!!.jsonPrimitive.content)
        assertEquals(" alloy ", body["voice"]!!.jsonPrimitive.content)
        assertEquals(3.5, body["speed"]!!.jsonPrimitive.content.toDouble(), 0.0001)
        assertEquals("mp3", body["response_format"]!!.jsonPrimitive.content)
        assertEquals("true", body["extra"]!!.jsonObject["keep"]!!.jsonPrimitive.content)
        assertEquals("7", body["x-extra-number"]!!.jsonPrimitive.content)
        assertNull(body["stream"])
        assertNull(body["_wb_trace"])
        assertNull(body["nullable"])
    }

    @Test
    fun ttsSpeechDropsInvalidSpeedBlankVoiceDefaultsWavAndRejectsBlankInput() = runTest {
        val bytes = byteArrayOf(9, 8, 7)
        val http = FakeHttp { response(200, bytes) }
        val provider = OpenAiCompatProvider(http)
        val ctx = context("tts", baseUrl = "https://tts.example.com", upstreamModel = "real-model")

        val audio = provider.speech(
            SpeechRequest(
                buildJsonObject {
                    put("model", "public-model")
                    put("input", " hello ")
                    put("voice", "   ")
                    put("speed", 5.0)
                    put("stream_format", "audio")
                },
                "real-model",
            ),
            ctx,
        )
        assertEquals("audio/wav", audio.contentType)
        assertArrayEquals(bytes, audio.bytes)
        val body = sentJson(http.requests.single())
        assertNull("超范围 speed 不应透传", body["speed"])
        assertNull("纯空白 voice 不应透传", body["voice"])
        assertEquals("hello", body["input"]!!.jsonPrimitive.content)
        assertEquals("audio", body["stream_format"]!!.jsonPrimitive.content)

        try {
            provider.speech(
                SpeechRequest(buildJsonObject { put("model", "m"); put("input", "   "); put("voice", "v") }, "m"),
                ctx.copy(upstreamModel = "m"),
            )
            fail("空白 input 应当被拒绝")
        } catch (error: UpstreamException) {
            assertEquals(400, error.status)
            assertEquals("input 不能为空", error.body)
        }
        assertEquals("空白 input 不应发起上游请求", 1, http.requests.size)
    }

    @Test
    fun ttsSpeechRejectsBlankModelBeforeHttp() = runTest {
        val http = FakeHttp { error("空模型不应发请求") }
        val provider = OpenAiCompatProvider(http)
        try {
            provider.speech(
                SpeechRequest(buildJsonObject { put("input", "hi"); put("voice", "v") }, ""),
                context("tts", baseUrl = "https://tts.example.com", upstreamModel = "   "),
            )
            fail("空白 model 应当被拒绝")
        } catch (error: UpstreamException) {
            assertEquals(400, error.status)
            assertTrue(error.body.contains("model"))
        }
        assertTrue(http.requests.isEmpty())
    }
}
