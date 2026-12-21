package com.agent2api.http

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Gemini 原生入口 `/v1beta`：模型发现、凭据信封、generateContent 翻译、countTokens 与 501 流式退避。 */
class GeminiEndpointsTest {

    @Test
    fun listsModelsWithoutKey() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.get("/v1beta/models")

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("\"name\":\"models/gpt-test\""))
        assertTrue(body.contains("supportedGenerationMethods"))
    }

    @Test
    fun rejectsInvalidKeyWithGeminiEnvelope() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.get("/v1beta/models?key=sk-wrong")

        assertEquals(HttpStatusCode.Unauthorized, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("\"status\":\"UNAUTHENTICATED\""))
        assertTrue(body.contains("\"code\":401"))
    }

    @Test
    fun getModelReturnsPrefixedName() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.get("/v1beta/models/gpt-test")

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("\"name\":\"models/gpt-test\""))
    }

    @Test
    fun unknownModelUsesGeminiEnvelope() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.get("/v1beta/models/nope")

        assertEquals(HttpStatusCode.NotFound, response.status)
        assertTrue(response.bodyAsText().contains("\"status\":\"NOT_FOUND\""))
    }

    @Test
    fun countTokensReturnsTotalTokens() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.post("/v1beta/models/gpt-test:countTokens?key=sk-test") {
            contentType(ContentType.Application.Json)
            setBody("""{"contents":[{"role":"user","parts":[{"text":"hello world"}]}]}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("totalTokens"))
    }

    @Test
    fun generateContentTranslatesAndReturnsCandidates() = testApplication {
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1beta/models/gpt-test:generateContent?key=sk-test") {
            contentType(ContentType.Application.Json)
            setBody("""{"contents":[{"role":"user","parts":[{"text":"hello"}]}],"generationConfig":{"temperature":0.3}}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("\"role\":\"model\""))
        assertTrue(body.contains("\"text\":\"hello\""))
        assertTrue(body.contains("candidates"))
        assertTrue(body.contains("usageMetadata"))
        val call = provider.calls.single()
        assertEquals("gpt-upstream", call.model)
        assertEquals(false, call.stream)
    }

    @Test
    fun invalidBodyIsRejectedWithInvalidArgument() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.post("/v1beta/models/gpt-test:generateContent?key=sk-test") {
            contentType(ContentType.Application.Json)
            setBody("""{"contents": "not-an-array"}""")
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertTrue(response.bodyAsText().contains("\"status\":\"INVALID_ARGUMENT\""))
    }

    @Test
    fun streamGenerateContentIsNotImplemented() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.post("/v1beta/models/gpt-test:streamGenerateContent") {
            contentType(ContentType.Application.Json)
            setBody("""{"contents":[{"role":"user","parts":[{"text":"hi"}]}]}""")
        }

        assertEquals(HttpStatusCode.NotImplemented, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("streamGenerateContent"))
        assertTrue(body.contains("\"error\""))
    }

    @Test
    fun missingActionSuffixIsEnveloped() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.post("/v1beta/models/gpt-test") {
            contentType(ContentType.Application.Json)
            setBody("{}")
        }

        assertEquals(HttpStatusCode.NotFound, response.status)
        assertTrue(response.bodyAsText().contains("\"status\":\"NOT_FOUND\""))
    }
}
