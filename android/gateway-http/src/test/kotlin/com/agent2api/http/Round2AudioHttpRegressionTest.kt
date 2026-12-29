package com.agent2api.http

import com.agent2api.provider.UpstreamException
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第二轮 /v1/audio/speech 的 HTTP 契约回归：只看响应头/响应体/统计记录，
 * 覆盖既有 AudioEndpointsTest 未覆盖的边界（MIME 参数剥离、空音频、校验失败时的
 * 缓存头与统计、404 未知模型、speed 边界、数值/集合类型字段的强校验）。
 */
class Round2AudioHttpRegressionTest {

    private suspend fun io.ktor.client.HttpClient.speech(
        body: String,
        requestId: String? = null,
    ) = post("/v1/audio/speech") {
        contentType(ContentType.Application.Json)
        header("x-api-key", "sk-test")
        if (requestId != null) header("x-request-id", requestId)
        setBody(body)
    }

    @Test
    fun upstreamContentTypeParametersAreStrippedToMediaType() = testApplication {
        val provider = FakeProvider()
        provider.speechAudio = byteArrayOf(1, 2, 3)
        provider.speechContentType = "audio/mpeg; charset=binary"
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.speech("""{"model":"gpt-test","input":"hi"}""")

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("audio/mpeg", response.headers["Content-Type"])
        assertEquals("no-store", response.headers["Cache-Control"])
        assertArrayEquals(byteArrayOf(1, 2, 3), response.bodyAsBytes())
    }

    @Test
    fun upstreamContentTypeWhitespaceAroundSemicolonIsTrimmed() = testApplication {
        val provider = FakeProvider()
        provider.speechContentType = "audio/ogg ; codecs=opus"
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.speech("""{"model":"gpt-test","input":"hi"}""")

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("audio/ogg", response.headers["Content-Type"])
        assertEquals("no-store", response.headers["Cache-Control"])
    }

    @Test
    fun emptyUpstreamAudioStillYieldsOkWithWavDefault() = testApplication {
        val provider = FakeProvider()
        provider.speechAudio = ByteArray(0)
        provider.speechContentType = null
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.speech("""{"model":"gpt-test","input":"hi"}""")

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(0, response.bodyAsBytes().size)
        assertTrue(response.headers["Content-Type"]!!.startsWith("audio/wav"))
        assertEquals("no-store", response.headers["Cache-Control"])
    }

    @Test
    fun validationFailureHasNoCacheControlAndRecordsFailedStat() = testApplication {
        val stats = RecordingStats()
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider, stats = stats), ServerConfig()) }

        val response = client.speech("""{"model":"gpt-test"}""", requestId = "req-audio-r2-400")

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertNull("校验失败响应不应带 no-store 缓存头", response.headers["Cache-Control"])
        assertEquals("req-audio-r2-400", response.headers["x-request-id"])
        assertTrue(response.bodyAsText().contains("input"))
        val stat = stats.stats.single()
        assertEquals("req-audio-r2-400", stat.requestId)
        assertEquals("audio_speech", stat.protocol)
        assertFalse(stat.success)
        assertEquals(400, stat.status)
        assertTrue("校验失败不应请求上游", provider.speechAccounts.isEmpty())
    }

    @Test
    fun successEchoesRequestIdAndRecordsOkStat() = testApplication {
        val stats = RecordingStats()
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider, stats = stats), ServerConfig()) }

        val response = client.speech(
            """{"model":"gpt-test","input":"hi"}""",
            requestId = "req-audio-r2-200",
        )

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("req-audio-r2-200", response.headers["x-request-id"])
        val stat = stats.stats.single()
        assertEquals("req-audio-r2-200", stat.requestId)
        assertEquals("audio_speech", stat.protocol)
        assertTrue(stat.success)
        assertEquals(200, stat.status)
        assertEquals(1L, stat.accountId)
        assertEquals(listOf(1L), provider.speechAccounts)
    }

    @Test
    fun speedAcceptsInclusiveBoundsAndRejectsJustOutside() = testApplication {
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        suspend fun call(speed: String) = client.speech(
            """{"model":"gpt-test","input":"hi","speed":$speed}""",
        )

        val low = call("0.25")
        assertEquals(HttpStatusCode.OK, low.status)
        assertEquals(0.25, provider.lastSpeechPayload!!["speed"]!!.jsonPrimitive.content.toDouble(), 0.0001)

        val high = call("4.0")
        assertEquals(HttpStatusCode.OK, high.status)
        assertEquals(4.0, provider.lastSpeechPayload!!["speed"]!!.jsonPrimitive.content.toDouble(), 0.0001)

        assertEquals(HttpStatusCode.BadRequest, call("0.24").status)
        assertEquals(HttpStatusCode.BadRequest, call("4.01").status)
        assertEquals("越界 speed 不应请求上游", 2, provider.speechAccounts.size)
    }

    @Test
    fun absentVoiceIsNotInjectedIntoForwardedPayload() = testApplication {
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.speech("""{"model":"gpt-test","input":"hi"}""")

        assertEquals(HttpStatusCode.OK, response.status)
        val payload = provider.lastSpeechPayload!!
        assertFalse("未提供 voice 时不应补默认值", payload.containsKey("voice"))
        assertEquals("gpt-test", payload["model"]!!.jsonPrimitive.content)
        assertEquals("hi", payload["input"]!!.jsonPrimitive.content)
    }

    @Test
    fun nonStringModelAndNonStringInputsAreBadRequestWithoutUpstreamCall() = testApplication {
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        assertEquals(HttpStatusCode.BadRequest, client.speech("""{"model":123,"input":"hi"}""").status)
        assertEquals(HttpStatusCode.BadRequest, client.speech("""{"model":"gpt-test","input":null}""").status)
        assertEquals(HttpStatusCode.BadRequest, client.speech("""{"model":"gpt-test","input":["hi"]}""").status)
        assertEquals(
            HttpStatusCode.BadRequest,
            client.speech("""{"model":"gpt-test","input":{"text":"hi"}}""").status,
        )
        assertTrue(provider.speechAccounts.isEmpty())
    }

    @Test
    fun unknownModelIsModelNotFoundAndRecordedAsFailure() = testApplication {
        val stats = RecordingStats()
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider, stats = stats), ServerConfig()) }

        val response = client.speech("""{"model":"not-in-catalog","input":"hi"}""")

        assertEquals(HttpStatusCode.NotFound, response.status)
        assertTrue(response.bodyAsText().contains("model_not_found"))
        val stat = stats.stats.single()
        assertEquals("audio_speech", stat.protocol)
        assertFalse(stat.success)
        assertEquals(404, stat.status)
        assertTrue(provider.speechAccounts.isEmpty())
    }

    @Test
    fun upstreamUnprocessableStatusIsPropagatedWithBody() = testApplication {
        val provider = FakeProvider()
        provider.failures[1L] = UpstreamException(422, """{"error":{"message":"unsupported voice"}}""")
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.speech("""{"model":"gpt-test","input":"hi","voice":"weird"}""")

        assertEquals(HttpStatusCode.UnprocessableEntity, response.status)
        assertTrue(response.bodyAsText().contains("unsupported voice"))
        assertNull("非成功响应不应带 no-store", response.headers["Cache-Control"])
        assertEquals(listOf(1L), provider.speechAccounts)
    }
}
