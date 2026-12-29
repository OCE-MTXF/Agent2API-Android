package com.agent2api.provider.openai

import com.agent2api.provider.OutboundRequest
import com.agent2api.provider.ProviderConfig
import com.agent2api.provider.ProviderContext
import com.agent2api.provider.ProviderCredentials
import com.agent2api.provider.SpeechRequest
import com.agent2api.provider.UpstreamException
import com.agent2api.provider.UpstreamHttp
import com.agent2api.provider.UpstreamHttpResponse
import java.util.Base64
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 第二轮语音合成的黑盒回归：只通过 [OpenAiCompatProvider.speech] 观察行为，
 * 覆盖既有 SpeechUpstreamTest 未覆盖的角度（空音频、Retry-After 解析、鉴权头优先级、
 * settings.baseUrl 回退、mime 透传、非 STOP 的完成原因）。
 */
class Round2SpeechRegressionTest {

    private class FakeHttp(private val handler: (OutboundRequest) -> UpstreamHttpResponse) : UpstreamHttp {
        val requests = ArrayList<OutboundRequest>()
        override suspend fun execute(request: OutboundRequest): UpstreamHttpResponse {
            requests.add(request)
            return handler(request)
        }
    }

    private fun context(
        protocol: String,
        baseUrl: String? = null,
        settingsBaseUrl: String? = null,
        upstreamModel: String = "real-model",
        apiKey: String? = "sk-upstream",
        extraHeaders: Map<String, String> = emptyMap(),
    ): ProviderContext {
        val credentials = ProviderCredentials(buildJsonObject { apiKey?.let { put("apiKey", it) } })
        val settings = buildJsonObject {
            put("upstreamProtocol", protocol)
            settingsBaseUrl?.let { put("baseUrl", it) }
            if (extraHeaders.isNotEmpty()) {
                put("extraHeaders", JsonObject(extraHeaders.mapValues { JsonPrimitive(it.value) }))
            }
        }
        return ProviderContext(
            accountId = 7,
            credentials = credentials,
            config = ProviderConfig(providerId = "custom", baseUrl = baseUrl, settings = settings),
            upstreamModel = upstreamModel,
            requestId = "req-round2-speech",
        )
    }

    private fun response(
        status: Int,
        body: ByteArray,
        headers: Map<String, String> = emptyMap(),
    ) = UpstreamHttpResponse(status, headers, flowOf(body))

    private fun jsonResponse(status: Int, body: String, headers: Map<String, String> = emptyMap()) =
        response(status, body.toByteArray(Charsets.UTF_8), headers)

    private fun sentJson(request: OutboundRequest): JsonObject =
        Json.parseToJsonElement(request.body ?: error("请求体为空")) as JsonObject

    private fun payload(input: String = "hello", voice: String = "Puck"): JsonObject = buildJsonObject {
        put("model", "public-model")
        put("input", input)
        put("voice", voice)
    }

    @Test
    fun openAiSpeechReplacesModelAndAppendsV1OnlyWhenBaseHasNoVersion() = runTest {
        val bytes = byteArrayOf(1, 2, 3)
        val http = FakeHttp { response(200, bytes) }
        val provider = OpenAiCompatProvider(http)

        val audio = provider.speech(
            SpeechRequest(payload(), "real-model"),
            context("openai", baseUrl = "https://relay.example.com/custom"),
        )

        assertArrayEquals(bytes, audio.bytes)
        val sent = http.requests.single()
        assertEquals("https://relay.example.com/custom/v1/audio/speech", sent.url)
        assertEquals("Bearer sk-upstream", sent.headers["Authorization"])
        assertEquals("audio/*", sent.headers["Accept"])
        val body = sentJson(sent)
        assertEquals("real-model", body["model"]!!.jsonPrimitive.content)
        assertEquals("hello", body["input"]!!.jsonPrimitive.content)
        assertEquals("Puck", body["voice"]!!.jsonPrimitive.content)
    }

    @Test
    fun openAiSpeechDoesNotDoubleV1AndKeepsRawContentType() = runTest {
        val http = FakeHttp { response(200, byteArrayOf(9), mapOf("Content-Type" to "Audio/MPEG; charset=binary")) }
        val provider = OpenAiCompatProvider(http)

        val audio = provider.speech(
            SpeechRequest(payload(), "real-model"),
            context("openai", baseUrl = "https://api.example.com/v1/"),
        )

        assertEquals("https://api.example.com/v1/audio/speech", http.requests.single().url)
        assertEquals("Audio/MPEG; charset=binary", audio.contentType)
    }

    @Test
    fun openAiSpeechEmptyAudioIsBadGatewayWithoutSecondCall() = runTest {
        val http = FakeHttp { response(200, ByteArray(0)) }
        val provider = OpenAiCompatProvider(http)

        try {
            provider.speech(SpeechRequest(payload(), "m"), context("openai", baseUrl = "https://x.example.com"))
            fail("空音频应当失败")
        } catch (error: UpstreamException) {
            assertEquals(502, error.status)
            assertTrue(error.body.contains("空的音频"))
        }
        assertEquals(1, http.requests.size)
    }

    @Test
    fun openAiSpeechRetryAfterParsingTrimsAndIgnoresGarbage() = runTest {
        val retried = OpenAiCompatProvider(FakeHttp {
            jsonResponse(429, """{"error":{"message":"slow down"}}""", mapOf("Retry-After" to " 4 "))
        })
        try {
            retried.speech(SpeechRequest(payload(), "m"), context("openai", baseUrl = "https://x.example.com"))
            fail("429 应当失败")
        } catch (error: UpstreamException) {
            assertEquals(429, error.status)
            assertEquals(4L, error.retryAfterSeconds)
        }

        val garbage = OpenAiCompatProvider(FakeHttp {
            jsonResponse(500, "boom", mapOf("Retry-After" to "later"))
        })
        try {
            garbage.speech(SpeechRequest(payload(), "m"), context("openai", baseUrl = "https://x.example.com"))
            fail("500 应当失败")
        } catch (error: UpstreamException) {
            assertEquals(500, error.status)
            assertNull("非法 Retry-After 不应被当成数字", error.retryAfterSeconds)
            assertEquals("boom", error.body)
        }
    }

    @Test
    fun geminiNativeAiPlatformHostSendsOnlyGoogKey() = runTest {
        val pcm = byteArrayOf(5, 6, 7, 8)
        val encoded = Base64.getEncoder().encodeToString(pcm)
        val http = FakeHttp {
            jsonResponse(
                200,
                """{"candidates":[{"content":{"parts":[{"inlineData":{"mimeType":"audio/L16;rate=24000","data":"$encoded"}}]}}]}""",
            )
        }
        val provider = OpenAiCompatProvider(http)

        provider.speech(
            SpeechRequest(payload(), "gemini-tts"),
            context(
                "gemini_tts",
                baseUrl = "https://us-central1-aiplatform.googleapis.com",
                upstreamModel = "gemini-tts",
            ),
        )

        val headers = http.requests.single().headers
        assertFalse("aiplatform 属原生 Gemini，不应带 Bearer", headers.containsKey("Authorization"))
        assertEquals("sk-upstream", headers["x-goog-api-key"])
    }

    @Test
    fun geminiExtraHeadersOverrideApiKeyAndBlankCredentialsSendNoKey() = runTest {
        val encoded = Base64.getEncoder().encodeToString(byteArrayOf(1))
        val body = """{"candidates":[{"content":{"parts":[{"inlineData":{"mimeType":"audio/wav","data":"$encoded"}}]}}]}"""
        val withKey = FakeHttp { jsonResponse(200, body) }
        OpenAiCompatProvider(withKey).speech(
            SpeechRequest(payload(), "gemini-tts"),
            context(
                "gemini_tts",
                baseUrl = "https://proxy.example.com",
                upstreamModel = "gemini-tts",
                extraHeaders = mapOf("x-goog-api-key" to "proxy-key", "x-trace" to "t-1"),
            ),
        )
        val headers = withKey.requests.single().headers
        assertEquals("proxy-key", headers["x-goog-api-key"])
        assertEquals("Bearer sk-upstream", headers["Authorization"])
        assertEquals("t-1", headers["x-trace"])

        val noKey = FakeHttp { jsonResponse(200, body) }
        OpenAiCompatProvider(noKey).speech(
            SpeechRequest(payload(), "gemini-tts"),
            context("gemini_tts", baseUrl = "https://proxy.example.com", upstreamModel = "gemini-tts", apiKey = null),
        )
        val emptyHeaders = noKey.requests.single().headers
        assertFalse("没有 apiKey 时不应发送 x-goog-api-key", emptyHeaders.containsKey("x-goog-api-key"))
        assertFalse(emptyHeaders.containsKey("Authorization"))
    }

    @Test
    fun geminiSpeechFallsBackToSettingsBaseUrlAndDefaultsVoice() = runTest {
        val encoded = Base64.getEncoder().encodeToString(byteArrayOf(1, 2))
        val http = FakeHttp {
            jsonResponse(
                200,
                """{"candidates":[{"content":{"parts":[{"inlineData":{"mimeType":"audio/L16;rate=24000","data":"$encoded"}}]}}]}""",
            )
        }
        val provider = OpenAiCompatProvider(http)

        provider.speech(
            SpeechRequest(buildJsonObject { put("model", "p"); put("input", " hi "); put("voice", "  ") }, "gemini-tts"),
            context("gemini_tts", baseUrl = null, settingsBaseUrl = "https://proxy.example.com/gemini/", upstreamModel = "gemini-tts"),
        )

        assertEquals(
            "https://proxy.example.com/gemini/v1beta/models/gemini-tts:generateContent",
            http.requests.single().url,
        )
        val body = sentJson(http.requests.single())
        val voice = body["generationConfig"]!!.jsonObject["speechConfig"]!!.jsonObject["voiceConfig"]!!
            .jsonObject["prebuiltVoiceConfig"]!!.jsonObject["voiceName"]!!.jsonPrimitive.content
        assertEquals("Kore", voice)
    }

    @Test
    fun geminiWavAndMp3MimePassThroughUnchanged() = runTest {
        val wavBytes = byteArrayOf(0x52, 0x49, 0x46, 0x46, 1, 2)
        val mp3Bytes = byteArrayOf(0x49, 0x44, 0x33, 3, 4)
        val wav = Base64.getEncoder().encodeToString(wavBytes)
        val mp3 = Base64.getEncoder().encodeToString(mp3Bytes)

        val wavProvider = OpenAiCompatProvider(FakeHttp {
            jsonResponse(200, """{"candidates":[{"content":{"parts":[{"inline_data":{"mime_type":"audio/x-wav","data":"$wav"}}]}}]}""")
        })
        val wavAudio = wavProvider.speech(
            SpeechRequest(payload(), "gemini-tts"),
            context("gemini_tts", baseUrl = "https://generativelanguage.googleapis.com", upstreamModel = "gemini-tts"),
        )
        assertEquals("audio/wav", wavAudio.contentType)
        assertArrayEquals("wav mime 应当原样返回", wavBytes, wavAudio.bytes)

        val mp3Provider = OpenAiCompatProvider(FakeHttp {
            jsonResponse(200, """{"candidates":[{"content":{"parts":[{"inlineData":{"mimeType":"audio/mpeg","data":"$mp3"}}]}}]}""")
        })
        val mp3Audio = mp3Provider.speech(
            SpeechRequest(payload(), "gemini-tts"),
            context("gemini_tts", baseUrl = "https://generativelanguage.googleapis.com", upstreamModel = "gemini-tts"),
        )
        assertEquals("audio/mpeg", mp3Audio.contentType)
        assertArrayEquals("mp3 mime 应当原样返回", mp3Bytes, mp3Audio.bytes)
    }

    @Test
    fun geminiMaxTokensFinishReasonStillYieldsAudio() = runTest {
        val encoded = Base64.getEncoder().encodeToString(byteArrayOf(0, 1, 2, 3))
        val http = FakeHttp {
            jsonResponse(
                200,
                """{"candidates":[{"finishReason":"MAX_TOKENS","content":{"parts":[{"inlineData":{"mimeType":"audio/L16;rate=24000","data":"$encoded"}}]}}]}""",
            )
        }
        val audio = OpenAiCompatProvider(http).speech(
            SpeechRequest(payload(), "gemini-tts"),
            context("gemini_tts", baseUrl = "https://generativelanguage.googleapis.com", upstreamModel = "gemini-tts"),
        )
        assertEquals("audio/wav", audio.contentType)
        assertEquals(48, audio.bytes.size)
        assertEquals("L16 裸 PCM 应包成 WAV", 'R'.code.toByte(), audio.bytes[0])
    }

    @Test
    fun geminiUnknownFinishReasonMapsTo502WithReasonText() = runTest {
        val provider = OpenAiCompatProvider(FakeHttp {
            jsonResponse(200, """{"candidates":[{"finishReason":"RECITATION","content":{"parts":[]}}]}""")
        })
        try {
            provider.speech(
                SpeechRequest(payload(), "gemini-tts"),
                context("gemini_tts", baseUrl = "https://generativelanguage.googleapis.com", upstreamModel = "gemini-tts"),
            )
            fail("RECITATION 应当失败")
        } catch (error: UpstreamException) {
            assertEquals(502, error.status)
            assertTrue("错误体应说明中止原因", error.body.contains("RECITATION"))
        }
    }

    @Test
    fun geminiPicksInlineDataAfterLeadingTextPart() = runTest {
        val encoded = Base64.getEncoder().encodeToString(byteArrayOf(7, 7))
        val http = FakeHttp {
            jsonResponse(
                200,
                """{"candidates":[{"content":{"parts":[{"text":"Read aloud: hi"},{"inlineData":{"mimeType":"audio/L16;rate=24000","data":"$encoded"}}]}}]}""",
            )
        }
        val audio = OpenAiCompatProvider(http).speech(
            SpeechRequest(payload(), "gemini-tts"),
            context("gemini_tts", baseUrl = "https://generativelanguage.googleapis.com", upstreamModel = "gemini-tts"),
        )
        assertEquals(46, audio.bytes.size)
        assertArrayEquals(byteArrayOf(7, 7), audio.bytes.copyOfRange(44, 46))
    }

    @Test
    fun geminiUpstreamServiceErrorPropagatesStatusAndRetryAfter() = runTest {
        val provider = OpenAiCompatProvider(FakeHttp {
            jsonResponse(
                503,
                """{"error":{"message":"backend overloaded","status":"UNAVAILABLE"}}""",
                mapOf("Retry-After" to "7"),
            )
        })
        try {
            provider.speech(
                SpeechRequest(payload(), "gemini-tts"),
                context("gemini_tts", baseUrl = "https://generativelanguage.googleapis.com", upstreamModel = "gemini-tts"),
            )
            fail("503 应当失败")
        } catch (error: UpstreamException) {
            assertEquals(503, error.status)
            assertEquals(7L, error.retryAfterSeconds)
            assertTrue(error.body.contains("backend overloaded"))
        }
    }
}
