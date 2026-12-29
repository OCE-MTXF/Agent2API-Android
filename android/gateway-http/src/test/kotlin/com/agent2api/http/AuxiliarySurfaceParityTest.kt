package com.agent2api.http

import io.ktor.client.request.header
import io.ktor.client.request.head
import io.ktor.client.request.options
import io.ktor.client.request.post
import io.ktor.client.request.get
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 独立回归：覆盖既有 surface 测试没有触达的「路由 / 鉴权 / 错误信封 / 路径归一」契约。
 *
 * 断言口径对齐上游 `desktop-tauri/src-tauri/server/src/server/{http,errors}.rs`：
 *  - 未登记路径：404 `{"error":{"message":"Not found: <METHOD> <path>"}}`（上游无 type；
 *    这里只断言 message，不把 Android 额外补的 `type:"not_found"` 钉死）；
 *  - 已登记路径 + 错误方法：上游走 `method_not_allowed_fallback` → 仍是 404（不是 405）；
 *  - 坏 JSON：400，OpenAI 入口 `{"error":{"message","type":"invalid_request_error"}}`，
 *    Anthropic 入口 `{"type":"error","error":{...}}`，Gemini 入口 `{"error":{code,message,status}}`。
 *
 * 只使用现有 test fixture（testDeps / FakeProvider / catalog），不额外起服务、不触网。
 */
class AuxiliarySurfaceParityTest {

    // ─────────────────────────── /health 与 CORS ───────────────────────────

    @Test
    fun healthGetReturnsOkBodyWithCorsHeaders() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.get("/health")

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("""{"status":"ok"}""", response.bodyAsText())
        assertEquals("*", response.headers["access-control-allow-origin"])
        assertTrue(response.headers["access-control-allow-methods"]?.contains("GET") == true)
        assertTrue(response.headers["access-control-allow-headers"]?.contains("x-api-key") == true)
    }

    @Test
    fun healthAnswersHeadAndPreflightWithoutApiKey() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        // HEAD 只回头与 CORS 头，无响应体、不要求鉴权。
        val head = client.head("/health")
        assertEquals(HttpStatusCode.OK, head.status)
        assertEquals("", head.bodyAsText())
        assertEquals("*", head.headers["access-control-allow-origin"])

        // 未登记 OPTIONS 走兜底：200 + CORS（源项目对未知路径也放行预检）。
        val preflight = client.options("/health")
        assertEquals(HttpStatusCode.OK, preflight.status)
        assertEquals("*", preflight.headers["access-control-allow-origin"])
        assertTrue(preflight.headers["access-control-allow-methods"]?.contains("POST") == true)
    }

    // ─────────────────────── 404 / 方法不匹配兜底 ───────────────────────

    @Test
    fun unknownRoutesReturnSourceShaped404WithCors() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val get = client.get("/v1/regression/no-such-route")
        assertEquals(HttpStatusCode.NotFound, get.status)
        assertEquals(
            "Not found: GET /v1/regression/no-such-route",
            jsonOf(get.bodyAsText()).errorField("message"),
        )
        assertEquals("*", get.headers["access-control-allow-origin"])
        assertTrue(get.headers[HttpHeaders.ContentType]?.startsWith("application/json") == true)

        val post = client.post("/v1/regression/no-such-route") {
            contentType(ContentType.Application.Json)
            setBody("{}")
        }
        assertEquals(HttpStatusCode.NotFound, post.status)
        assertEquals(
            "Not found: POST /v1/regression/no-such-route",
            jsonOf(post.bodyAsText()).errorField("message"),
        )
    }

    @Test
    fun wrongMethodOnRegisteredRouteFallsBackTo404LikeUpstream() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        // 上游 `method_not_allowed` 也是 not_found：404 + "Not found: <METHOD> <path>"，而不是 405。
        suspend fun wrongMethod(method: HttpMethod, path: String) {
            val response = client.request(path) { this.method = method }
            assertEquals("$method $path", HttpStatusCode.NotFound, response.status)
            assertEquals(
                "$method $path",
                "Not found: ${method.value} $path",
                jsonOf(response.bodyAsText()).errorField("message"),
            )
            assertEquals("$method $path", "*", response.headers["access-control-allow-origin"])
        }

        wrongMethod(HttpMethod.Get, "/v1/rerank")
        wrongMethod(HttpMethod.Delete, "/v1/chat/completions")
        wrongMethod(HttpMethod.Put, "/v1/models")
        wrongMethod(HttpMethod.Patch, "/v1/messages")
        wrongMethod(HttpMethod.Get, "/v1/embeddings")
    }

    // ─────────────────────── 坏 JSON / 校验错误信封 ───────────────────────

    @Test
    fun malformedJsonOnOpenAiStyleRoutesReturns400OpenAiEnvelope() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        suspend fun check(path: String) {
            val response = client.post(path) {
                contentType(ContentType.Application.Json)
                header("x-api-key", "sk-test")
                setBody("""{"model":"gpt-test","messages":[""")
            }
            assertEquals(path, HttpStatusCode.BadRequest, response.status)
            val error = jsonOf(response.bodyAsText()).errorObject()
            assertEquals(path, "请求体必须是合法 JSON", error.text("message"))
            assertEquals(path, "invalid_request_error", error.text("type"))
            assertEquals(path, "*", response.headers["access-control-allow-origin"])
            // 请求 ID 在解析请求体之前就已确定：解析失败也要回。
            assertEquals(path, "a2a_test-request", response.headers["x-request-id"])
        }

        check("/v1/chat/completions")
        check("/v1/responses")
        check("/v1/rerank")
    }

    @Test
    fun anthropicRoutesUseAnthropicErrorEnvelopeForBadBodies() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        suspend fun check(path: String, body: String, expectedMessage: String) {
            val response = client.post(path) {
                contentType(ContentType.Application.Json)
                header("x-api-key", "sk-test")
                setBody(body)
            }
            assertEquals(path, HttpStatusCode.BadRequest, response.status)
            val root = jsonOf(response.bodyAsText())
            assertEquals(path, "error", root.text("type"))
            val error = root.errorObject()
            assertEquals(path, "invalid_request_error", error.text("type"))
            assertEquals(path, expectedMessage, error.text("message"))
        }

        check("/v1/messages", """{"model":"gpt-test","messages":[""", "请求体必须是合法 JSON")
        check("/v1/messages", "[]", "请求体必须是 JSON 对象")
        check("/v1/messages", """{"model":"gpt-test"}""", "缺少 messages 数组")
        check("/v1/messages/count_tokens", """{"model":"gpt-test","messages":[""", "请求体必须是合法 JSON")
        check("/v1/messages/count-tokens", """{"model":"gpt-test"}""", "缺少 messages 数组")
    }

    @Test
    fun chatAndResponsesValidationErrorsUseOpenAiEnvelope() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        suspend fun check(path: String, body: String, expectedMessage: String) {
            val response = client.post(path) {
                contentType(ContentType.Application.Json)
                header("Authorization", "Bearer sk-test")
                setBody(body)
            }
            assertEquals(path, HttpStatusCode.BadRequest, response.status)
            val error = jsonOf(response.bodyAsText()).errorObject()
            assertEquals(path, expectedMessage, error.text("message"))
            assertEquals(path, "invalid_request_error", error.text("type"))
        }

        check("/v1/chat/completions", "[]", "请求体必须是 JSON 对象")
        check("/v1/chat/completions", """{"model":"gpt-test"}""", "缺少 messages 数组")
        check("/v1/chat/completions", """{"model":"gpt-test","messages":{}}""", "缺少 messages 数组")
        check("/v1/responses", "[]", "请求体必须是 JSON 对象")
        check("/v1/responses", """{"model":"gpt-test"}""", "input 必须能转换成对话消息")
        check("/v1/chat/completions/count_tokens", """{"model":"gpt-test"}""", "缺少 messages 数组")
        check("/v1/responses/count_tokens", """{"model":"gpt-test"}""", "input 必须能转换成对话消息")
    }

    // ─────────────────────────── 鉴权失败口径 ───────────────────────────

    @Test
    fun missingApiKeyOnProtectedRoutesReturnsProtocolSpecific401() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        suspend fun openAi401(path: String, body: String) {
            val response = client.post(path) {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
            assertEquals(path, HttpStatusCode.Unauthorized, response.status)
            val error = jsonOf(response.bodyAsText()).errorObject()
            assertEquals(path, "authentication_error", error.text("type"))
            assertEquals(path, "model_api_key_required", error.text("code"))
            assertTrue(path, error.text("message").contains("API Key"))
        }

        openAi401("/v1/chat/completions", """{"model":"gpt-test","messages":[]}""")
        openAi401("/openai/v1/chat/completions", """{"model":"gpt-test","messages":[]}""")
        openAi401("/v1/responses", """{"model":"gpt-test","input":"hi"}""")
        openAi401("/v1/rerank", """{"model":"gpt-test","query":"q","documents":["d"]}""")
        openAi401("/v1/chat/completions/count_tokens", """{"model":"gpt-test","messages":[]}""")

        // Anthropic 入口（含 count_tokens 的两个别名）用 Anthropic 错误信封。
        for (path in listOf("/v1/messages", "/v1/messages/count_tokens", "/v1/messages/count-tokens")) {
            val response = client.post(path) {
                contentType(ContentType.Application.Json)
                setBody("""{"model":"gpt-test","messages":[{"role":"user","content":"hi"}]}""")
            }
            assertEquals(path, HttpStatusCode.Unauthorized, response.status)
            val root = jsonOf(response.bodyAsText())
            assertEquals(path, "error", root.text("type"))
            val error = root.errorObject()
            assertEquals(path, "authentication_error", error.text("type"))
            assertTrue(path, error.text("message").contains("API Key"))
        }

        // GET /v1/models/{model} 是强制鉴权（与列表的匿名可读不同）。
        val single = client.get("/v1/models/gpt-test")
        assertEquals(HttpStatusCode.Unauthorized, single.status)
        val singleError = jsonOf(single.bodyAsText()).errorObject()
        assertEquals("model_api_key_required", singleError.text("code"))
        assertEquals("authentication_error", singleError.text("type"))
    }

    @Test
    fun invalidDisabledAndExpiredKeysAreRejectedWithDistinctCodes() = testApplication {
        val keys = listOf(
            ApiKeyRecord(id = 1, name = "有效的 Key", key = "sk-test"),
            ApiKeyRecord(id = 2, name = "停用的 Key", key = "sk-disabled", enabled = false),
            ApiKeyRecord(id = 3, name = "过期的 Key", key = "sk-expired", expiresAt = 1L),
        )
        application { gatewayModule(testDeps(keys = keys), ServerConfig()) }

        suspend fun chat(key: String): HttpResponse = client.post("/v1/chat/completions") {
            contentType(ContentType.Application.Json)
            header("Authorization", "Bearer $key")
            setBody("""{"model":"gpt-test","messages":[{"role":"user","content":"hi"}]}""")
        }

        val invalid = chat("sk-not-registered")
        assertEquals(HttpStatusCode.Unauthorized, invalid.status)
        val invalidError = jsonOf(invalid.bodyAsText()).errorObject()
        assertEquals("invalid_api_key", invalidError.text("code"))
        assertEquals("authentication_error", invalidError.text("type"))
        assertTrue(invalidError.text("message").contains("API Key"))

        val disabled = chat("sk-disabled")
        assertEquals(HttpStatusCode.Unauthorized, disabled.status)
        assertEquals("invalid_api_key", jsonOf(disabled.bodyAsText()).errorObject().text("code"))

        val expired = chat("sk-expired")
        assertEquals(HttpStatusCode.Unauthorized, expired.status)
        val expiredError = jsonOf(expired.bodyAsText()).errorObject()
        assertEquals("api_key_expired", expiredError.text("code"))
        assertEquals("authentication_error", expiredError.text("type"))
        assertTrue(expiredError.text("message").contains("API Key"))

        // 同样的失效 Key 在 Anthropic 入口也要落到 Anthropic 信封。
        val anthropic = client.post("/v1/messages") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-not-registered")
            setBody("""{"model":"gpt-test","messages":[{"role":"user","content":"hi"}]}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, anthropic.status)
        val anthropicRoot = jsonOf(anthropic.bodyAsText())
        assertEquals("error", anthropicRoot.text("type"))
        assertEquals("authentication_error", anthropicRoot.errorObject().text("type"))
    }

    // ─────────────────────────── /v1/models 形状 ───────────────────────────

    @Test
    fun openAiModelsListHasSourceShape() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.get("/v1/models")
        assertEquals(HttpStatusCode.OK, response.status)
        val root = jsonOf(response.bodyAsText())
        assertEquals("list", root.text("object"))
        val data = root["data"]?.jsonArray ?: kotlinx.serialization.json.JsonArray(emptyList())
        assertEquals(1, data.size)
        val item = data[0].jsonObject
        assertEquals("gpt-test", item.text("id"))
        assertEquals("model", item.text("object"))
        assertEquals("0", item.text("created"))
        assertEquals("agent2api", item.text("owned_by"))
        assertEquals("*", response.headers["access-control-allow-origin"])
    }

    @Test
    fun anthropicVersionHeaderSwitchesModelsToListView() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.get("/v1/models") { header("anthropic-version", "2023-06-01") }
        assertEquals(HttpStatusCode.OK, response.status)
        val root = jsonOf(response.bodyAsText())
        assertEquals("false", root.text("has_more"))

        val data = root["data"]?.jsonArray ?: kotlinx.serialization.json.JsonArray(emptyList())
        assertEquals(1, data.size)
        val item = data[0].jsonObject
        assertEquals("gpt-test", item.text("id"))
        assertEquals("model", item.text("type"))
        assertEquals("gpt-test", item.text("display_name"))
        assertEquals("1970-01-01T00:00:00Z", item.text("created_at"))
    }

    @Test
    fun scopedKeyFiltersOpenAiModelsList() = testApplication {
        val keys = listOf(
            ApiKeyRecord(id = 5, name = "限定 Key", key = "sk-scoped", scopeModels = listOf("another-model")),
        )
        application { gatewayModule(testDeps(keys = keys), ServerConfig()) }

        val response = client.get("/v1/models") { header("Authorization", "Bearer sk-scoped") }
        assertEquals(HttpStatusCode.OK, response.status)
        val root = jsonOf(response.bodyAsText())
        assertEquals("list", root.text("object"))
        assertTrue(root["data"]?.jsonArray?.isEmpty() == true)
    }

    @Test
    fun singleModelLookupReturnsOpenAiOrAnthropicViewAndRejectsUnknownModel() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val openai = client.get("/v1/models/gpt-test") { header("Authorization", "Bearer sk-test") }
        assertEquals(HttpStatusCode.OK, openai.status)
        val model = jsonOf(openai.bodyAsText())
        assertEquals("gpt-test", model.text("id"))
        assertEquals("model", model.text("object"))
        assertEquals("0", model.text("created"))
        assertEquals("agent2api", model.text("owned_by"))

        val anthropic = client.get("/v1/models/gpt-test") { header("x-api-key", "sk-test") }
        assertEquals(HttpStatusCode.OK, anthropic.status)
        val view = jsonOf(anthropic.bodyAsText())
        assertEquals("gpt-test", view.text("id"))
        assertEquals("model", view.text("type"))
        assertEquals("gpt-test", view.text("display_name"))

        val unknown = client.get("/v1/models/not-a-model") { header("Authorization", "Bearer sk-test") }
        assertEquals(HttpStatusCode.NotFound, unknown.status)
        val unknownError = jsonOf(unknown.bodyAsText()).errorObject()
        assertEquals("model_not_found", unknownError.text("code"))
        assertEquals("invalid_request_error", unknownError.text("type"))
        assertEquals("模型不存在: not-a-model。完整列表见 GET /v1/models", unknownError.text("message"))
    }

    @Test
    fun scopedKeyCannotReadModelOutsideAllowList() = testApplication {
        val keys = listOf(
            ApiKeyRecord(id = 6, name = "限定 Key", key = "sk-scoped", scopeModels = listOf("another-model")),
        )
        application { gatewayModule(testDeps(keys = keys), ServerConfig()) }

        val response = client.get("/v1/models/gpt-test") { header("Authorization", "Bearer sk-scoped") }
        assertEquals(HttpStatusCode.NotFound, response.status)
        val error = jsonOf(response.bodyAsText()).errorObject()
        assertEquals("model_not_found", error.text("code"))
        assertEquals("invalid_request_error", error.text("type"))
        assertTrue(error.text("message").contains("模型名单限制"))
    }

    // ─────────────────────────── Gemini /v1beta ───────────────────────────

    @Test
    fun geminiModelPathStripsModelsPrefixAndRejectsUnknownOrMissingAction() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        // `models/models/<id>` 双前缀要归一成 models/<id>（stripModelsPrefix 只剥一层）。
        val prefixed = client.get("/v1beta/models/models/gpt-test") { header("x-goog-api-key", "sk-test") }
        assertEquals("prefixed body: ${prefixed.bodyAsText()}", HttpStatusCode.OK, prefixed.status)
        val model = jsonOf(prefixed.bodyAsText())
        assertEquals("models/gpt-test", model.text("name"))
        assertEquals("gpt-test", model.text("baseModelId"))

        val list = client.get("/v1beta/models") { header("x-goog-api-key", "sk-test") }
        assertEquals(HttpStatusCode.OK, list.status)
        val listed = jsonOf(list.bodyAsText())["models"]?.jsonArray
        assertEquals(1, listed?.size)
        assertEquals("models/gpt-test", listed?.get(0)?.jsonObject?.text("name"))

        val unknownAction = client.post("/v1beta/models/gpt-test:unknownAction") {
            contentType(ContentType.Application.Json)
            header("x-goog-api-key", "sk-test")
            setBody("{}")
        }
        assertEquals(HttpStatusCode.NotFound, unknownAction.status)
        val unknownError = jsonOf(unknownAction.bodyAsText()).errorObject()
        assertEquals("404", unknownError.text("code"))
        assertEquals("NOT_FOUND", unknownError.text("status"))
        assertEquals("不支持的 Gemini 动作 :unknownAction", unknownError.text("message"))

        // 动作后缀前没有模型名：按无效端点路径回 404 信封，而不是当成空模型。
        val emptyModel = client.post("/v1beta/models/:generateContent") {
            contentType(ContentType.Application.Json)
            header("x-goog-api-key", "sk-test")
            setBody("{}")
        }
        assertEquals(HttpStatusCode.NotFound, emptyModel.status)
        assertEquals(
            "无效的 Gemini 端点路径，缺少动作后缀（如 :generateContent）",
            jsonOf(emptyModel.bodyAsText()).errorObject().text("message"),
        )
    }

    @Test
    fun geminiAuthAndBadBodyUseGeminiEnvelope() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val invalidKey = client.get("/v1beta/models") { header("x-goog-api-key", "sk-wrong") }
        assertEquals(HttpStatusCode.Unauthorized, invalidKey.status)
        val invalidError = jsonOf(invalidKey.bodyAsText()).errorObject()
        assertEquals("401", invalidError.text("code"))
        assertEquals("UNAUTHENTICATED", invalidError.text("status"))
        assertTrue(invalidError.text("message").contains("API Key"))

        // 生成入口强制鉴权：没带 key 也是 Gemini 401 信封。
        val noKey = client.post("/v1beta/models/gpt-test:generateContent") {
            contentType(ContentType.Application.Json)
            setBody("""{"contents":[{"role":"user","parts":[{"text":"hi"}]}]}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, noKey.status)
        val noKeyError = jsonOf(noKey.bodyAsText()).errorObject()
        assertEquals("401", noKeyError.text("code"))
        assertEquals("UNAUTHENTICATED", noKeyError.text("status"))

        val badBody = client.post("/v1beta/models/gpt-test:generateContent") {
            contentType(ContentType.Application.Json)
            header("x-goog-api-key", "sk-test")
            setBody("{")
        }
        assertEquals(HttpStatusCode.BadRequest, badBody.status)
        val badBodyError = jsonOf(badBody.bodyAsText()).errorObject()
        assertEquals("400", badBodyError.text("code"))
        assertEquals("INVALID_ARGUMENT", badBodyError.text("status"))
        assertEquals("请求体必须是合法 JSON", badBodyError.text("message"))
    }

    // ─────────────────────────── Rerank 补充契约 ───────────────────────────

    @Test
    fun rerankRejectsMalformedAndNonObjectBodyWithOpenAiEnvelope() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        suspend fun post(body: String): HttpResponse = client.post("/v1/rerank") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody(body)
        }

        val malformed = post("""{"model":"gpt-test","query":"q","documents":["d"]""")
        assertEquals(HttpStatusCode.BadRequest, malformed.status)
        val malformedError = jsonOf(malformed.bodyAsText()).errorObject()
        assertEquals("invalid_request_error", malformedError.text("type"))
        assertEquals("请求体必须是合法 JSON", malformedError.text("message"))

        val arrayBody = post("""[{"model":"gpt-test","query":"q","documents":["d"]}]""")
        assertEquals(HttpStatusCode.BadRequest, arrayBody.status)
        val arrayError = jsonOf(arrayBody.bodyAsText()).errorObject()
        assertEquals("invalid_request_error", arrayError.text("type"))
        assertEquals("请求体必须是 JSON 对象", arrayError.text("message"))
        assertEquals("*", arrayBody.headers["access-control-allow-origin"])
    }

    @Test
    fun rerankEchoesInboundRequestIdAndKeepsGeneratedIdOtherwise() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val body = """{"model":"gpt-test","query":"q","documents":["d"]}"""

        val echoed = client.post("/v1/rerank") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            header("x-request-id", "req-g8-regression-1")
            setBody(body)
        }
        assertEquals(HttpStatusCode.OK, echoed.status)
        assertEquals("req-g8-regression-1", echoed.headers["x-request-id"])

        val generated = client.post("/v1/rerank") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody(body)
        }
        assertEquals(HttpStatusCode.OK, generated.status)
        assertEquals("a2a_test-request", generated.headers["x-request-id"])
    }

    // ─────────────────── 别名入口 / count_tokens 协议族 ───────────────────

    @Test
    fun openAiAliasAndCountTokenAliasesShareGatewayPipeline() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val alias = client.post("/openai/v1/chat/completions") {
            contentType(ContentType.Application.Json)
            header("Authorization", "Bearer sk-test")
            setBody("""{"model":"gpt-test","messages":[{"role":"user","content":"hi"}]}""")
        }
        assertEquals(HttpStatusCode.OK, alias.status)
        val aliasText = alias.bodyAsText()
        assertTrue(aliasText.contains("chat.completion"))
        assertTrue(aliasText.contains("hello"))
        assertEquals("a2a_test-request", alias.headers["x-request-id"])

        suspend fun inputTokens(path: String, body: String): Int {
            val response = client.post(path) {
                contentType(ContentType.Application.Json)
                header("x-api-key", "sk-test")
                setBody(body)
            }
            assertEquals(path, HttpStatusCode.OK, response.status)
            val root = jsonOf(response.bodyAsText())
            assertEquals(path, "true", root.text("estimated"))
            return root["input_tokens"]?.jsonPrimitive?.int ?: -1
        }

        val anthropicBody = """{"model":"gpt-test","messages":[{"role":"user","content":"hello world"}]}"""
        val underscore = inputTokens("/v1/messages/count_tokens", anthropicBody)
        val hyphen = inputTokens("/v1/messages/count-tokens", anthropicBody)
        assertTrue(underscore > 0)
        assertEquals(underscore, hyphen)
        assertTrue(inputTokens("/v1/chat/completions/count_tokens", anthropicBody) > 0)
        assertTrue(inputTokens("/v1/responses/count_tokens", """{"model":"gpt-test","input":"hello world"}""") > 0)
    }
}

// ─────────────────────────── 本文件私有 JSON 小工具 ───────────────────────────

private fun jsonOf(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

private fun JsonObject.text(name: String): String =
    (get(name) as? JsonPrimitive)?.content ?: throw AssertionError("缺少 JSON 字段 '$name'：$this")

private fun JsonObject.errorObject(): JsonObject =
    (get("error") as? JsonObject) ?: throw AssertionError("缺少 error 对象：$this")

private fun JsonObject.errorField(name: String): String = errorObject().text(name)
