package com.agent2api.http

import com.agent2api.core.ModelBinding
import com.agent2api.core.ModelCatalog
import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * g8-models：`/v1/models` 系列对齐源 v3.7.6 `api/chat.rs::list_models` 的口径。
 *
 * - 没带 Key：免鉴权回全量目录（仅启用绑定）；
 * - 带了 Key 但无效：401 错误体（不再回落全量目录，见 `invalidPresentedKeyIsRejectedInsteadOfLeakingCatalog`）；
 * - 带有效 Key：按这把 Key 的模型名单（`scopeModels`）过滤；
 * - Anthropic 视图带 `first_id` / `last_id`（空列表为 null）；
 * - 单模型查询（Android 额外路由）缺 Key 回 401 而不是未捕获异常的 500。
 */
class G8ModelsEndpointsTest {

    private fun catalog() = ModelCatalog(
        listOf(
            ModelBinding(model = "gpt-4o", provider = "openai", upstreamModel = "gpt-4o"),
            ModelBinding(model = "deepseek-v4", provider = "openai", upstreamModel = "deepseek-v4"),
            ModelBinding(model = "off-model", provider = "openai", upstreamModel = "off-model", enabled = false),
        ),
    )

    private fun dataIds(body: String): List<String> =
        ((Json.parseToJsonElement(body) as JsonObject)["data"] as JsonArray).mapNotNull { element ->
            ((element as? JsonObject)?.get("id") as? JsonPrimitive)?.content
        }

    @Test
    fun anonymousListReturnsEnabledModelsOnly() = testApplication {
        application { gatewayModule(testDeps(catalog = catalog()), ServerConfig()) }
        val response = client.get("/v1/models")
        assertEquals(HttpStatusCode.OK, response.status)
        // 停用的 off-model 不出现；顺序按目录绑定顺序。
        assertEquals(listOf("gpt-4o", "deepseek-v4"), dataIds(response.bodyAsText()))
    }

    @Test
    fun invalidPresentedKeyIsRejectedInsteadOfLeakingCatalog() = testApplication {
        application { gatewayModule(testDeps(catalog = catalog()), ServerConfig()) }
        // 带了错 Key 必须 401，不能回落成全量目录。
        val viaApiKey = client.get("/v1/models") { header("x-api-key", "sk-wrong") }
        assertEquals(HttpStatusCode.Unauthorized, viaApiKey.status)
        assertTrue(viaApiKey.bodyAsText().contains("invalid_api_key"))
        val viaBearer = client.get("/v1/models") { header("authorization", "Bearer sk-wrong") }
        assertEquals(HttpStatusCode.Unauthorized, viaBearer.status)
    }

    @Test
    fun validScopedKeyFiltersTheList() = testApplication {
        val keys = listOf(ApiKeyRecord(id = 1, name = "受限", key = "sk-scoped", scopeModels = listOf("deepseek-v4")))
        application { gatewayModule(testDeps(catalog = catalog(), keys = keys), ServerConfig()) }
        val response = client.get("/v1/models") { header("x-api-key", "sk-scoped") }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(listOf("deepseek-v4"), dataIds(response.bodyAsText()))
    }

    @Test
    fun anthropicViewCarriesFirstAndLastId() = testApplication {
        application { gatewayModule(testDeps(catalog = catalog()), ServerConfig()) }
        val response = client.get("/v1/models") { header("anthropic-version", "2023-06-01") }
        assertEquals(HttpStatusCode.OK, response.status)
        val body = Json.parseToJsonElement(response.bodyAsText()) as JsonObject
        assertEquals("gpt-4o", (body["first_id"] as? JsonPrimitive)?.content)
        assertEquals("deepseek-v4", (body["last_id"] as? JsonPrimitive)?.content)
        assertEquals("false", (body["has_more"] as? JsonPrimitive)?.content)
        val first = (body["data"] as JsonArray)[0] as JsonObject
        assertEquals("model", (first["type"] as? JsonPrimitive)?.content)
    }

    @Test
    fun emptyCatalogAnthropicViewHasNullEnds() = testApplication {
        application { gatewayModule(testDeps(catalog = ModelCatalog(emptyList())), ServerConfig()) }
        val body = Json.parseToJsonElement(client.get("/v1/models") { header("anthropic-version", "2023-06-01") }.bodyAsText()) as JsonObject
        assertEquals(JsonNull, body["first_id"])
        assertEquals(JsonNull, body["last_id"])
        assertTrue((body["data"] as JsonArray).isEmpty())
    }

    @Test
    fun claudeDesktopModelsRejectsInvalidKey() = testApplication {
        application { gatewayModule(testDeps(catalog = catalog()), ServerConfig()) }
        val wrong = client.get("/claude-desktop/v1/models") { header("x-api-key", "sk-wrong") }
        assertEquals(HttpStatusCode.Unauthorized, wrong.status)
        val anonymous = client.get("/claude-desktop/v1/models")
        assertEquals(HttpStatusCode.OK, anonymous.status)
    }

    @Test
    fun headModelsRejectsInvalidKey() = testApplication {
        application { gatewayModule(testDeps(catalog = catalog()), ServerConfig()) }
        assertEquals(HttpStatusCode.Unauthorized, client.head("/v1/models") { header("x-api-key", "sk-wrong") }.status)
        assertEquals(HttpStatusCode.OK, client.head("/v1/models").status)
    }

    @Test
    fun getModelWithoutKeyReturns401InsteadOfServerError() = testApplication {
        application { gatewayModule(testDeps(catalog = catalog()), ServerConfig()) }
        // 修复前：未捕获 GatewayError -> Ktor 500。源项目无此路由，这里保持与单模型查询的鉴权要求一致。
        val noKey = client.get("/v1/models/gpt-4o")
        assertEquals(HttpStatusCode.Unauthorized, noKey.status)
        assertTrue(noKey.bodyAsText().contains("model_api_key_required"))
        val wrongKey = client.get("/v1/models/gpt-4o") { header("x-api-key", "sk-wrong") }
        assertEquals(HttpStatusCode.Unauthorized, wrongKey.status)
    }

    @Test
    fun getModelResolvesKnownUnknownAndDisabledModels() = testApplication {
        application { gatewayModule(testDeps(catalog = catalog()), ServerConfig()) }
        val known = client.get("/v1/models/gpt-4o") { header("x-api-key", "sk-test") }
        assertEquals(HttpStatusCode.OK, known.status)
        assertTrue(known.bodyAsText().contains("\"id\":\"gpt-4o\""))

        val unknown = client.get("/v1/models/missing") { header("x-api-key", "sk-test") }
        assertEquals(HttpStatusCode.NotFound, unknown.status)
        assertTrue(unknown.bodyAsText().contains("model_not_found"))

        val disabled = client.get("/v1/models/off-model") { header("x-api-key", "sk-test") }
        assertEquals(HttpStatusCode.NotFound, disabled.status)
        assertTrue(disabled.bodyAsText().contains("model_not_found"))
    }

    @Test
    fun getModelRespectsKeyScope() = testApplication {
        val keys = listOf(ApiKeyRecord(id = 1, name = "受限", key = "sk-scoped", scopeModels = listOf("deepseek-v4")))
        application { gatewayModule(testDeps(catalog = catalog(), keys = keys), ServerConfig()) }
        val blocked = client.get("/v1/models/gpt-4o") { header("x-api-key", "sk-scoped") }
        assertEquals(HttpStatusCode.NotFound, blocked.status)
        assertTrue(blocked.bodyAsText().contains("model_not_found"))
        val allowed = client.get("/v1/models/deepseek-v4") { header("x-api-key", "sk-scoped") }
        assertEquals(HttpStatusCode.OK, allowed.status)
    }
}