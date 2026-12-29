package com.agent2api.http

import com.agent2api.core.DecisionProtocolException
import com.agent2api.core.InMemoryCooldownStore
import com.agent2api.provider.DecisionRequest
import com.agent2api.provider.ProviderAdapter
import com.agent2api.provider.ProviderContext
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
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 决策模型入口（源 `api/decisions.rs`）：校验、透传、记账、failover 与 501 回退。 */
class DecisionEndpointsTest {

    private val decisionsBody =
        """{"model":"gpt-test","input":{"messages":[{"role":"user","content":"今天天气"}]},""" +
            """"questions":[{"name":"pick_skill","type":"choice","instructions":"选择要执行的技能",""" +
            """"choices":[{"value":"search_web","label":"联网搜索"},{"value":"calc","label":"计算"}]}]}"""

    private val systemOneBody =
        """{"model":"gpt-test","state":{"messages":[{"role":"user","content":"今天天气"}]},""" +
            """"questions":{"pick_skill":{"type":"choice","instructions":"选择技能",""" +
            """"criteria":["search_web","calc"]}}}"""

    @Test
    fun decisionsPassThroughUpstreamBody() = testApplication {
        val stats = RecordingStats()
        application { gatewayModule(testDeps(stats = stats), ServerConfig()) }

        val response = client.post("/v1/decisions") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody(decisionsBody)
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(body, body.contains("\"choice\":\"search_web\""))
        // 回程的 model 由适配器改写回客户端模型名；FakeProvider 直通原始 body，这里只断言透传。
        assertTrue(body, body.contains("\"model\":\"gpt-upstream\""))
        assertEquals("decisions", stats.stats.single().protocol)
        assertEquals(11, stats.stats.single().promptTokens)
        assertEquals(14, stats.stats.single().totalTokens)
    }

    @Test
    fun systemOnePassThroughUpstreamBody() = testApplication {
        val stats = RecordingStats()
        application { gatewayModule(testDeps(stats = stats), ServerConfig()) }

        val response = client.post("/v1/systemone") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody(systemOneBody)
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("systemone", stats.stats.single().protocol)
    }

    @Test
    fun modelIsTrimmedAndUpstreamNameReachesAdapter() = testApplication {
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/decisions") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody(decisionsBody.replace("\"gpt-test\"", "\"  gpt-test  \""))
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val call = provider.calls.single()
        assertEquals("gpt-upstream", call.model)
        assertEquals("gpt-test", call.payloadModel)
    }

    @Test
    fun rejectsInvalidDecisionsPayloads() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        suspend fun status(body: String): HttpStatusCode = client.post("/v1/decisions") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody(body)
        }.status

        assertEquals(
            HttpStatusCode.BadRequest,
            status("""{"input":{},"questions":[{"name":"q","type":"predicate","instructions":"x"}]}"""),
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            status("""{"model":"m","questions":[{"name":"q","type":"predicate","instructions":"x"}]}"""),
        )
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"m","input":{},"questions":[]}"""))
        assertEquals(
            HttpStatusCode.BadRequest,
            status("""{"model":"m","input":{},"questions":[{"type":"predicate","instructions":"x"}]}"""),
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            status(
                """{"model":"m","input":{},"questions":[""" +
                    """{"name":"q","type":"predicate","instructions":"x"},""" +
                    """{"name":"q","type":"predicate","instructions":"x"}]}""",
            ),
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            status("""{"model":"m","input":{},"questions":[{"name":"q","type":"unknown","instructions":"x"}]}"""),
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            status("""{"model":"m","input":{},"questions":[{"name":"q","type":"predicate"}]}"""),
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            status("""{"model":"m","input":{},"questions":[{"name":"q","type":"choice","instructions":"x","choices":[]}]}"""),
        )
    }

    @Test
    fun rejectsInvalidSystemOnePayloads() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        suspend fun status(body: String): HttpStatusCode = client.post("/v1/systemone") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody(body)
        }.status

        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"m","state":{},"questions":[]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"m","questions":{"q":{"type":"predicate","instructions":"x"}}}"""))
        assertEquals(
            HttpStatusCode.BadRequest,
            status("""{"model":"m","state":{},"questions":{"q":{"type":"unknown","instructions":"x"}}}"""),
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            status("""{"model":"m","state":{},"questions":{"q":{"type":"score","instructions":"x","criteria":["a"]}}}"""),
        )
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

        val response = client.post("/v1/decisions") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody(decisionsBody)
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(listOf(1L, 2L), provider.calls.map { it.accountId })
    }

    @Test
    fun unsupportedProviderReturns501() = testApplication {
        val provider = FakeProvider().apply { decisionsSupported = false }
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/decisions") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody(decisionsBody)
        }

        assertEquals(HttpStatusCode.NotImplemented, response.status)
    }

    /** 上游协议翻译失败属于请求方错误（源 `custom/forward/decisions.rs` 按 400 返回），不能落进 500 兜底。 */
    @Test
    fun protocolTranslationFailureReturns400Not500() = testApplication {
        val fake = FakeProvider()
        val provider = object : ProviderAdapter by fake {
            override suspend fun decisions(req: DecisionRequest, ctx: ProviderContext): JsonObject {
                throw DecisionProtocolException("OpenAI Decisions 协议暂不支持 box 题型转换，请改用 System One 协议上游模型")
            }
        }
        val stats = RecordingStats()
        application { gatewayModule(testDeps(provider = provider, stats = stats), ServerConfig()) }

        val response = client.post("/v1/systemone") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody(
                """{"model":"gpt-test","state":{"messages":[{"role":"user","content":"x"}]},""" +
                    """"questions":{"pick":{"type":"box","instructions":"请判断"}}}""",
            )
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        val body = response.bodyAsText()
        assertTrue(body, body.contains("box"))
        val stat = stats.stats.single()
        assertEquals(400, stat.status)
        assertTrue(!stat.success)
    }
}
