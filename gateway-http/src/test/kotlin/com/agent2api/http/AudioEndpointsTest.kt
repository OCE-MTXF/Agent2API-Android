package com.agent2api.http

import com.agent2api.provider.UpstreamErrorClass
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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** 语音合成：校验规则、默认值补齐、二进制透传与 501 回退。 */
class AudioEndpointsTest {

    @Test
    fun synthesizesAndReturnsAudioBytes() = testApplication {
        val stats = RecordingStats()
        val provider = FakeProvider()
        provider.speechAudio = byteArrayOf(0x49, 0x44, 0x33, 0x01, 0x02)
        application { gatewayModule(testDeps(provider = provider, stats = stats), ServerConfig()) }

        val response = client.post("/v1/audio/speech") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","input":"你好","voice":"alloy"}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertArrayEquals(byteArrayOf(0x49, 0x44, 0x33, 0x01, 0x02), response.bodyAsBytes())
        assertTrue(response.headers["Content-Type"]!!.startsWith("audio/mpeg"))
        assertEquals("no-store", response.headers["Cache-Control"])
        assertEquals("audio_speech", stats.stats.single().protocol)
        assertEquals(1L, stats.stats.single().accountId)
    }

    @Test
    fun normalizesModelAndDoesNotInjectResponseFormat() = testApplication {
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/audio/speech") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"  gpt-test  ","input":"你好","voice":"alloy"}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val payload = provider.lastSpeechPayload!!
        assertNull(payload["response_format"])
        // 适配器层面会把 model 改写成上游真名，网关层保留客户端原值。
        assertEquals("gpt-test", (payload["model"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("gpt-upstream", provider.calls.single().model)
    }

    @Test
    fun missingUpstreamMimeDefaultsToWavRegardlessOfResponseFormat() = testApplication {
        val provider = FakeProvider()
        provider.speechContentType = null
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/audio/speech") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","input":"你好","voice":"alloy","response_format":"mp3"}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.headers["Content-Type"]!!.startsWith("audio/wav"))
        assertEquals("no-store", response.headers["Cache-Control"])
    }

    @Test
    fun rejectsInvalidFields() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        suspend fun status(body: String): HttpStatusCode = client.post("/v1/audio/speech") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody(body)
        }.status

        assertEquals(HttpStatusCode.BadRequest, status("""{"input":"hi","voice":"alloy"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"   ","input":"hi"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"${"m".repeat(AudioEndpoints.MAX_MODEL_CHARS + 1)}","input":"hi"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","input":1}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","input":""}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","input":"   "}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","input":"你好","voice":5}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","input":"你好","speed":0.1}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","input":"你好","speed":4.5}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","input":"你好","speed":"1"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","input":"你好","speed":true}"""))
    }

    @Test
    fun acceptsOptionalVoiceAndPreservesUpstreamExtensionFields() = testApplication {
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/audio/speech") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody(
                """{"model":"  gpt-test  ","input":"  你好  ","voice":null,"speed":null,""" +
                    """"response_format":"custom-format","stream_format":"sse","instructions":5,"seed":{"n":1}}""",
            )
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val payload = provider.lastSpeechPayload!!
        assertEquals("gpt-test", (payload["model"] as kotlinx.serialization.json.JsonPrimitive).content)
        // 上游只 trim model；input 判空用 trim 但转发保持原文。
        assertEquals("  你好  ", (payload["input"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertTrue(payload["voice"] is kotlinx.serialization.json.JsonNull)
        assertTrue(payload["speed"] is kotlinx.serialization.json.JsonNull)
        assertEquals("custom-format", (payload["response_format"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("sse", (payload["stream_format"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("5", (payload["instructions"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertTrue(payload["seed"] is kotlinx.serialization.json.JsonObject)
    }

    @Test
    fun inputLengthIsCapped() = testApplication {
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        suspend fun status(count: Int): HttpStatusCode = client.post("/v1/audio/speech") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","input":"${"字".repeat(count)}"}""")
        }.status

        assertEquals(HttpStatusCode.OK, status(AudioEndpoints.MAX_INPUT_CHARS))
        assertEquals(HttpStatusCode.BadRequest, status(AudioEndpoints.MAX_INPUT_CHARS + 1))
    }

    @Test
    fun unicodeLimitsCountCodePointsNotUtf16Units() {
        val endpoint = AudioEndpoints(testDeps(), ServerConfig())
        fun body(model: String, input: String = "hi") = kotlinx.serialization.json.JsonObject(
            mapOf(
                "model" to kotlinx.serialization.json.JsonPrimitive(model),
                "input" to kotlinx.serialization.json.JsonPrimitive(input),
            ),
        )

        val model = "😀".repeat(AudioEndpoints.MAX_MODEL_CHARS)
        assertEquals(model, (endpoint.validate(body(model))["model"] as kotlinx.serialization.json.JsonPrimitive).content)
        val modelError = assertThrows(com.agent2api.core.GatewayError::class.java) {
            endpoint.validate(body(model + "😀"))
        }
        assertEquals(400, modelError.status)
        assertEquals("model 最多 ${AudioEndpoints.MAX_MODEL_CHARS} 个字符", modelError.message)

        val input = "😀".repeat(AudioEndpoints.MAX_INPUT_CHARS)
        assertEquals(input, (endpoint.validate(body("m", input))["input"] as kotlinx.serialization.json.JsonPrimitive).content)
        val inputError = assertThrows(com.agent2api.core.GatewayError::class.java) {
            endpoint.validate(body("m", input + "😀"))
        }
        assertEquals(400, inputError.status)
        assertEquals("input 最多 ${AudioEndpoints.MAX_INPUT_CHARS} 个字符", inputError.message)
    }

    @Test
    fun unsupportedProviderReturns501() = testApplication {
        val provider = FakeProvider()
        provider.speechSupported = false
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/audio/speech") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","input":"你好","voice":"alloy"}""")
        }

        assertEquals(HttpStatusCode.NotImplemented, response.status)
        assertTrue(response.bodyAsText().contains("not_implemented"))
    }

    @Test
    fun requiresApiKey() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.post("/v1/audio/speech") {
            contentType(ContentType.Application.Json)
            setBody("""{"model":"gpt-test","input":"你好","voice":"alloy"}""")
        }

        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun failsOverToNextAccountOnQuota() = testApplication {
        val provider = FakeProvider()
        provider.classify = { status, _ -> UpstreamErrorClass.QuotaLimited(status = status, message = "quota") }
        val cooldowns = com.agent2api.core.InMemoryCooldownStore()
        val deps = testDeps(
            accounts = FakeAccountStore(listOf(account(1, 0), account(2, 1))),
            provider = provider,
            cooldowns = cooldowns,
        )
        provider.failures[1L] = UpstreamException(429, "quota")
        application { gatewayModule(deps, ServerConfig()) }

        val response = client.post("/v1/audio/speech") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","input":"你好","voice":"alloy"}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(listOf(1L, 2L), provider.speechAccounts)
        // 首个账号被 429 记账冷却，第二个账号顶上。
        assertTrue(cooldowns.isCooling(1L, "gpt-upstream", 1_700_000_000_000))
    }

    @Test
    fun upstreamErrorBodyIsPassedThrough() = testApplication {
        val provider = FakeProvider()
        provider.failures[1L] = UpstreamException(400, """{"error":{"message":"bad voice"}}""")
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/audio/speech") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","input":"你好","voice":"alloy","stream_format":"sse"}""")
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertTrue(response.bodyAsText().contains("bad voice"))
        assertEquals("sse", (provider.lastSpeechPayload?.get("stream_format") as kotlinx.serialization.json.JsonPrimitive).content)
    }
}
