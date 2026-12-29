package com.agent2api.http

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * 对齐上游 custom-forward/embeddings.rs:200-204 / rerank.rs:243-249：
 * - 嵌入响应写回请求模型（别名），即使上游省略 model；
 * - 重排响应仅在原响应已有 model 时写回，缺失时保持缺失。
 */
class PassthroughModelRewriteTest {

    @Test
    fun embeddingsInsertRequestedAliasWhenUpstreamOmitsModel() = testApplication {
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/embeddings") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"  gpt-test  ","input":"hello"}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("gpt-upstream", provider.calls.single().model)
        val model = Json.parseToJsonElement(response.bodyAsText()).jsonObject["model"]
        assertEquals(JsonPrimitive("gpt-test"), model)
    }

    @Test
    fun embeddingsReplaceWireModelWithRequestedAlias() = testApplication {
        val provider = FakeProvider().apply {
            embeddingsResponse = Json.parseToJsonElement(
                """{"object":"list","data":[{"object":"embedding","index":0,"embedding":[0.1]}],"model":"gpt-upstream"}""",
            ).jsonObject
        }
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/embeddings") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","input":"hello"}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val model = Json.parseToJsonElement(response.bodyAsText()).jsonObject["model"]
        assertEquals(JsonPrimitive("gpt-test"), model)
    }

    @Test
    fun rerankReplaceExistingWireModelWithRequestedAlias() = testApplication {
        val provider = FakeProvider().apply {
            rerankResponse = Json.parseToJsonElement(
                """{"results":[],"model":"gpt-upstream"}""",
            ).jsonObject
        }
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/rerank") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","query":"hello","documents":["a"]}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val model = Json.parseToJsonElement(response.bodyAsText()).jsonObject["model"]
        assertEquals(JsonPrimitive("gpt-test"), model)
    }

    @Test
    fun rerankPreserveMissingModel() = testApplication {
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/rerank") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","query":"hello","documents":["a"]}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertFalse(body.containsKey("model"))
        // 非 model 字段与用量保持透传，不因只改遥测而丢失。
        assertEquals("gpt-upstream", provider.calls.single().model)
    }
}
