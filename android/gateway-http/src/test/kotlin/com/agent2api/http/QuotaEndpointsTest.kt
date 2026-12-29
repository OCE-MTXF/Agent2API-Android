package com.agent2api.http

import com.agent2api.core.GatewayError
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.Application
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `GET /v1/quota` 路由级测试（源 `api/quota.rs::quota` 的 HTTP 外壳）。
 *
 * 数据源用假 [QuotaSnapshotSource]（上游形状的 `{"providers":{...}}`）：
 * 聚合口径（remaining/total/ratio/stale 等字段数学）归 gateway-core 的响应构建器，
 * 这里只钉住 HTTP 行为：鉴权顺序、403 开关、200 信封、CORS 与错误出口。
 */
class QuotaEndpointsTest {

    /** 源测试「完整/部分可读」双 provider 的响应体（字段与 docs/quota-api.md 的示例一致）。 */
    private val sampleBody: JsonElement = buildJsonObject {
        putJsonObject("providers") {
            putJsonObject("provider-a") {
                put("remaining", 150)
                put("total", 200)
                put("unit", "积分")
                put("ratio", 0.75)
                put("updatedAt", 1_797_100_000_000L)
                put("accounts", 2)
                put("accountsWithReading", 2)
                put("stale", false)
            }
            putJsonObject("provider-b") {
                put("remaining", JsonNull)
                put("total", JsonNull)
                put("unit", JsonNull)
                put("ratio", JsonNull)
                put("updatedAt", JsonNull)
                put("accounts", 1)
                put("accountsWithReading", 0)
                put("stale", true)
            }
        }
    }

    /** 与 GatewayModule 相同的挂载方式：在独立 routing 块里登记（不动 GatewayModule.kt）。 */
    private fun Application.installQuota(
        deps: GatewayDeps,
        enabled: Boolean = true,
        source: QuotaSnapshotSource? = null,
    ) {
        routing { quotaRoutes(deps, quotaApiEnabled = { enabled }, source = source) }
    }

    private suspend fun errorOf(response: HttpResponse): JsonObject {
        val parsed = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        return parsed["error"]!!.jsonObject
    }

    private suspend fun code(response: HttpResponse): String = errorOf(response)["code"]!!.jsonPrimitive.content

    private suspend fun type(response: HttpResponse): String = errorOf(response)["type"]!!.jsonPrimitive.content

    // ---------------------------------------------------------------- 200 成功

    @Test
    fun successReturnsUpstreamShapeCorsAndAuthContext() {
        val captured = mutableListOf<AuthContext>()
        val deps = testDeps(
            keys = listOf(
                ApiKeyRecord(id = 7, name = "quota-key", key = "sk-quota", scopeModels = listOf("gpt-test", "claude-test")),
            ),
        )
        val source = QuotaSnapshotSource { auth ->
            captured += auth
            sampleBody
        }
        testApplication {
            application { installQuota(deps, enabled = true, source = source) }

            val response = client.get("/v1/quota") { header("x-api-key", "sk-quota") }

            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(response.contentType()?.match(ContentType.Application.Json) == true)
            assertEquals("*", response.headers["access-control-allow-origin"])
            val parsed = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals(setOf("providers"), parsed.keys)
            assertEquals(sampleBody, parsed)
            // 鉴权上下文原样交给 read model：Key 记录与模型名单（上游 scope 的对应物）。
            assertEquals(1, captured.size)
            assertEquals(7L, captured.single().keyId)
            assertEquals("quota-key", captured.single().keyName)
            assertEquals(listOf("gpt-test", "claude-test"), captured.single().scopeModels)
        }
    }

    @Test
    fun successAcceptsBearerTokenAsWell() {
        val deps = testDeps()
        val source = QuotaSnapshotSource { sampleBody }
        testApplication {
            application { installQuota(deps, enabled = true, source = source) }

            val response = client.get("/v1/quota") {
                header(HttpHeaders.Authorization, "Bearer sk-test")
            }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(sampleBody, Json.parseToJsonElement(response.bodyAsText()))
        }
    }

    @Test
    fun emptyProvidersStillReturns200Object() {
        val deps = testDeps()
        val source = QuotaSnapshotSource { buildJsonObject { putJsonObject("providers") {} } }
        testApplication {
            application { installQuota(deps, enabled = true, source = source) }

            val response = client.get("/v1/quota") { header("x-api-key", "sk-test") }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("""{"providers":{}}""", response.bodyAsText())
        }
    }

    // ---------------------------------------------------------------- 401 鉴权（先于开关检查）

    @Test
    fun missingKeyIsUnauthorizedBeforeEnabledCheck() {
        var invoked = false
        val deps = testDeps()
        val source = QuotaSnapshotSource {
            invoked = true
            sampleBody
        }
        testApplication {
            application { installQuota(deps, enabled = true, source = source) }

            val response = client.get("/v1/quota")

            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertEquals("*", response.headers["access-control-allow-origin"])
            assertEquals("model_api_key_required", code(response))
            assertEquals("authentication_error", type(response))
            assertFalse(invoked)
        }
    }

    @Test
    fun invalidExpiredAndDisabledKeysAreUnauthorized() {
        val deps = testDeps(
            nowMs = 1_700_000_000_000,
            keys = listOf(
                ApiKeyRecord(id = 1, name = "正常", key = "sk-test"),
                ApiKeyRecord(id = 2, name = "过期", key = "sk-expired", expiresAt = 1_600_000_000_000),
                ApiKeyRecord(id = 3, name = "停用", key = "sk-off", enabled = false),
            ),
        )
        testApplication {
            application { installQuota(deps, enabled = true, source = QuotaSnapshotSource { sampleBody }) }

            val invalid = client.get("/v1/quota") { header("x-api-key", "sk-wrong") }
            assertEquals(HttpStatusCode.Unauthorized, invalid.status)
            assertEquals("invalid_api_key", code(invalid))

            val expired = client.get("/v1/quota") { header("x-api-key", "sk-expired") }
            assertEquals(HttpStatusCode.Unauthorized, expired.status)
            assertEquals("api_key_expired", code(expired))

            val disabled = client.get("/v1/quota") { header("x-api-key", "sk-off") }
            assertEquals(HttpStatusCode.Unauthorized, disabled.status)
            assertEquals("invalid_api_key", code(disabled))
        }
    }

    // ---------------------------------------------------------------- 403 开关（鉴权之后）

    @Test
    fun disabledFeatureReturns403WithUpstreamMessageAndDoesNotTouchSource() {
        var invoked = false
        val deps = testDeps()
        val source = QuotaSnapshotSource {
            invoked = true
            sampleBody
        }
        testApplication {
            application { installQuota(deps, enabled = false, source = source) }

            val response = client.get("/v1/quota") { header("x-api-key", "sk-test") }

            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertEquals("*", response.headers["access-control-allow-origin"])
            assertEquals(QuotaEndpoints.DISABLED_CODE, code(response))
            assertEquals("invalid_request_error", type(response))
            val message = errorOf(response)["message"]!!.jsonPrimitive.content
            assertEquals(QuotaEndpoints.DISABLED_MESSAGE, message)
            assertFalse(invoked)
        }
    }

    /** 记录在案的装配决策：read model 未注入 = 功能不可用，与关闭同响应（见 QuotaEndpoints KDoc）。 */
    @Test
    fun enabledWithoutSourceReturns403Disabled() {
        val deps = testDeps()
        testApplication {
            application { installQuota(deps, enabled = true, source = null) }

            val response = client.get("/v1/quota") { header("x-api-key", "sk-test") }

            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertEquals(QuotaEndpoints.DISABLED_CODE, code(response))
        }
    }

    /** gateway-wire 的最小登记（`quotaRoutes(deps)`，默认全关）：无 Key 401、有效 Key 403。 */
    @Test
    fun defaultInstallerRegistersRouteWithFeatureOff() {
        val deps = testDeps()
        testApplication {
            application { routing { quotaRoutes(deps) } }

            val anonymous = client.get("/v1/quota")
            assertEquals(HttpStatusCode.Unauthorized, anonymous.status)
            assertEquals("model_api_key_required", code(anonymous))

            val withKey = client.get("/v1/quota") { header("x-api-key", "sk-test") }
            assertEquals(HttpStatusCode.Forbidden, withKey.status)
            assertEquals(QuotaEndpoints.DISABLED_CODE, code(withKey))
        }
    }

    @Test
    fun prebuiltEndpointsOverloadRegistersRoute() {
        val deps = testDeps()
        val endpoints = QuotaEndpoints(deps, quotaApiEnabled = { true }, source = QuotaSnapshotSource { sampleBody })
        testApplication {
            application { routing { quotaRoutes(endpoints) } }

            val response = client.get("/v1/quota") { header("x-api-key", "sk-test") }
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(sampleBody, Json.parseToJsonElement(response.bodyAsText()))
        }
    }

    // ---------------------------------------------------------------- 错误出口

    @Test
    fun sourceGatewayErrorIsPropagated() {
        val deps = testDeps()
        val source = QuotaSnapshotSource { _ ->
            throw GatewayError(503, "额度快照暂不可用", code = "quota_snapshot_unavailable")
        }
        testApplication {
            application { installQuota(deps, enabled = true, source = source) }

            val response = client.get("/v1/quota") { header("x-api-key", "sk-test") }

            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
            assertEquals("quota_snapshot_unavailable", code(response))
            assertEquals("额度快照暂不可用", errorOf(response)["message"]!!.jsonPrimitive.content)
            assertEquals("*", response.headers["access-control-allow-origin"])
        }
    }

    /** 读快照的未知异常 → 500，不回内部异常文本（可能含路径/凭据线索）。 */
    @Test
    fun sourceUnexpectedFailureReturns500WithoutLeakingInternals() {
        val deps = testDeps()
        val source = QuotaSnapshotSource { _ ->
            throw IllegalStateException("db open failed: /data/secret.db key=abc123")
        }
        testApplication {
            application { installQuota(deps, enabled = true, source = source) }

            val response = client.get("/v1/quota") { header("x-api-key", "sk-test") }

            assertEquals(HttpStatusCode.InternalServerError, response.status)
            val body = response.bodyAsText()
            assertEquals("proxy_error", type(response))
            assertEquals(QuotaEndpoints.SNAPSHOT_FAILED_MESSAGE, errorOf(response)["message"]!!.jsonPrimitive.content)
            assertFalse(body.contains("secret"))
            assertFalse(body.contains("db open"))
            assertFalse(body.contains("abc123"))
        }
    }
}
