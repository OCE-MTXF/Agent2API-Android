package com.agent2api.http

import com.agent2api.core.InMemoryCooldownStore
import com.agent2api.core.GatewayError
import com.agent2api.core.RequestStat
import com.agent2api.core.str
import com.agent2api.provider.UpstreamErrorClass
import com.agent2api.provider.UpstreamException
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Rerank 重排：校验规则、透传、账号 failover 与 501 回退。 */
class RerankEndpointsTest {

    @Test
    fun rerankPassThroughUpstreamBody() = testApplication {
        val stats = RecordingStats()
        application { gatewayModule(testDeps(stats = stats), ServerConfig()) }

        val response = client.post("/v1/rerank") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","query":"什么是 Agent2API","documents":["甲","乙"]}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("\"relevance_score\":0.9"))
        assertEquals("rerank", stats.stats.single().protocol)
        assertEquals(5, stats.stats.single().promptTokens)
    }

    @Test
    fun modelIsTrimmedAndRewrittenToUpstreamName() = testApplication {
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/rerank") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"  gpt-test  ","query":"q","documents":["d"]}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val call = provider.calls.single()
        assertEquals("gpt-upstream", call.model)
        assertEquals("gpt-test", call.payloadModel)
    }

    @Test
    fun rejectsInvalidFields() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        suspend fun status(body: String): HttpStatusCode = client.post("/v1/rerank") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody(body)
        }.status

        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"","query":"q","documents":["d"]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","documents":["d"]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"","documents":["d"]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":{},"documents":["d"]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":[],"documents":["d"]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":[]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":[""]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":[[]]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":["d"],"top_n":0}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":["d"],"return_documents":"yes"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":["d"],"instruction":1}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":["d"],"max_chunks_per_doc":0}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":["d"],"overlap_tokens":-1}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":["d"],"rank_fields":[]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":["d"],"rank_fields":[" "]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":["d"],"user":7}"""))
    }

    @Test
    fun acceptsMultimodalQueryAndDocuments() = testApplication {
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/rerank") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody(
                """{"model":"gpt-test","query":[{"text":"图里是什么"}],""" +
                    """"documents":[["文字块",{"image":"https://example.com/a.png"}],{"title":"标题"}],""" +
                    """"top_n":1,"return_documents":true,"instruction":"按相关度排序","max_chunks_per_doc":2,"overlap_tokens":0,"rank_fields":["title"]}""",
            )
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(1, provider.calls.size)
    }

    @Test
    fun scopeLimitedKeyIsRejected() = testApplication {
        val deps = testDeps(
            keys = listOf(ApiKeyRecord(id = 7, name = "限定 Key", key = "sk-scope", scopeModels = listOf("other-model"))),
        )
        application { gatewayModule(deps, ServerConfig()) }

        val response = client.post("/v1/rerank") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-scope")
            setBody("""{"model":"gpt-test","query":"q","documents":["d"]}""")
        }

        assertEquals(HttpStatusCode.NotFound, response.status)
        assertTrue(response.bodyAsText().contains("模型名单限制"))
    }

    @Test
    fun unsupportedProviderReturns501() = testApplication {
        val provider = FakeProvider().apply { rerankSupported = false }
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/rerank") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","query":"q","documents":["d"]}""")
        }

        assertEquals(HttpStatusCode.NotImplemented, response.status)
        assertTrue(response.bodyAsText().contains("不支持重排（Rerank）接口"))
    }

    @Test
    fun quotaLimitedFailsOverToNextAccount() = testApplication {
        val now = 1_700_000_000_000
        val store = FakeAccountStore(listOf(account(1, 0), account(2, 1)))
        val cooldowns = InMemoryCooldownStore()
        val provider = FakeProvider().apply {
            classify = { status, _ -> UpstreamErrorClass.QuotaLimited(status, retryAfterSeconds = 30, message = "额度不足") }
            failures[1] = UpstreamException(429, "quota exceeded", retryAfterSeconds = 30)
        }
        application { gatewayModule(testDeps(accounts = store, provider = provider, cooldowns = cooldowns, nowMs = now), ServerConfig()) }

        val response = client.post("/v1/rerank") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","query":"q","documents":["d"]}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(listOf(1L, 2L), provider.rerankAccounts)
        val active = cooldowns.active(now)
        assertEquals(1, active.size)
        assertEquals(1L, active.single().accountId)
    }

    @Test
    fun rejectsStringEncodedNumbersAndNonBooleanReturnDocuments() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        suspend fun status(body: String): HttpStatusCode = client.post("/v1/rerank") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody(body)
        }.status

        // 源 validate 使用 serde 的 `Value::as_u64` / `is_boolean`：字符串数字与数字布尔必须拒绝。
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":["d"],"top_n":"2"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":["d"],"max_chunks_per_doc":"2"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":["d"],"overlap_tokens":"0"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":["d"],"return_documents":1}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":["d"],"top_n":1.5}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":["d"],"overlap_tokens":-1}"""))
    }

    @Test
    fun modelLengthIsCountedInCodePoints() {
        val endpoint = RerankEndpoints(testDeps(), ServerConfig())

        fun payload(model: String) = buildJsonObject {
            put("model", JsonPrimitive(model))
            put("query", JsonPrimitive("q"))
            put("documents", buildJsonArray { add(JsonPrimitive("d")) })
        }

        // 4 个 ASCII + 252 个 emoji = 256 个 Unicode 标量（源 `model.chars().count()`），
        // 但 UTF-16 length 为 508；旧实现按 length 会误拒。
        val emojiModel = "gpt-" + "😀".repeat(252)
        assertEquals(256, emojiModel.codePointCount(0, emojiModel.length))
        assertTrue(emojiModel.length > 256)
        assertEquals(emojiModel, endpoint.validate(payload(emojiModel)).str("model"))

        val tooLong = "gpt-" + "😀".repeat(253)
        val error = runCatching { endpoint.validate(payload(tooLong)) }.exceptionOrNull()
        assertTrue("超过 256 个标量应报 400，实际：$error", error is GatewayError)
        val failure = error as GatewayError
        assertEquals(400, failure.status)
        assertTrue(failure.message.contains("model 最多 256 个字符"))
    }

    @Test
    fun usageFallsBackToTokensAndMetaShapesLikeUpstream() = testApplication {
        val stats = RecordingStats()
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider, stats = stats), ServerConfig()) }

        suspend fun lastStatFor(responseBody: String): RequestStat {
            provider.rerankResponse = Json.parseToJsonElement(responseBody) as JsonObject
            val response = client.post("/v1/rerank") {
                contentType(ContentType.Application.Json)
                header("x-api-key", "sk-test")
                setBody("""{"model":"gpt-test","query":"q","documents":["d"]}""")
            }
            assertEquals(HttpStatusCode.OK, response.status)
            return stats.stats.last()
        }

        // Jina 风格 tokens
        val tokens = lastStatFor("""{"results":[],"tokens":{"input_tokens":12,"output_tokens":3}}""")
        assertEquals(12, tokens.promptTokens)
        assertEquals(3, tokens.completionTokens)
        assertEquals(15, tokens.totalTokens)

        // Cohere 风格 meta.billed_units
        val billed = lastStatFor("""{"results":[],"meta":{"billed_units":{"input_tokens":7,"output_tokens":2}}}""")
        assertEquals(7, billed.promptTokens)
        assertEquals(2, billed.completionTokens)
        assertEquals(9, billed.totalTokens)

        // OpenAI 风格 usage：total_tokens 显式给出时优先于 prompt+completion
        val usage = lastStatFor("""{"results":[],"usage":{"prompt_tokens":5,"total_tokens":9}}""")
        assertEquals(5, usage.promptTokens)
        assertEquals(0, usage.completionTokens)
        assertEquals(9, usage.totalTokens)

        // 只有 total_tokens：回填 prompt_tokens（源 extract_rerank_usage 同口径）
        val onlyTotal = lastStatFor("""{"results":[],"usage":{"total_tokens":11}}""")
        assertEquals(11, onlyTotal.promptTokens)
        assertEquals(0, onlyTotal.completionTokens)
        assertEquals(11, onlyTotal.totalTokens)

        // usage 里的字符串数字不计数，但同一候选里的数字 total_tokens 仍按源
        // extract_rerank_usage 回填 prompt（rerank.rs:52-57），不会跳到后面的 tokens
        val mixed = lastStatFor("""{"results":[],"usage":{"prompt_tokens":"5","total_tokens":5},"tokens":{"input_tokens":4}}""")
        assertEquals(5, mixed.promptTokens)
        assertEquals(0, mixed.completionTokens)
        assertEquals(5, mixed.totalTokens)

        // usage 里所有数字都是字符串：该候选无可用用量，继续回退到 tokens
        val fallback = lastStatFor("""{"results":[],"usage":{"prompt_tokens":"5","total_tokens":"5"},"tokens":{"input_tokens":4}}""")
        assertEquals(4, fallback.promptTokens)
        assertEquals(0, fallback.completionTokens)
        assertEquals(4, fallback.totalTokens)

        // 完全没有用量字段：全部为 0
        val none = lastStatFor("""{"results":[]}""")
        assertEquals(0, none.promptTokens)
        assertEquals(0, none.completionTokens)
        assertEquals(0, none.totalTokens)
    }
}
