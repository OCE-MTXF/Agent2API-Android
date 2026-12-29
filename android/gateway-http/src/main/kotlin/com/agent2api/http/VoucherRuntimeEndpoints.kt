package com.agent2api.http

import com.agent2api.core.GatewayError
import com.agent2api.core.VoucherRuntime
import io.ktor.http.HttpHeaders
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 请求体上限：与上游 protected 路由的默认 body limit 对齐（比福利请求体大数个量级）。 */
const val VOUCHER_MAX_BODY_BYTES: Long = 1L * 1024 * 1024

/**
 * 合作福利运行时路由（上游 `protected_router` 的 GET /api/vouchers/active、POST /api/vouchers/claim）。
 * 独立新文件，避免与 5ec40e0c voucher-api 的 `VoucherEndpoints.kt` 冲突；接入 `GatewayModule.kt`
 * 只需在 `routing { ... }` 的兜底 `route("{...}")` 之前加一行 `voucherRuntimeRoutes(deps, voucherRuntime)`。
 * 鉴权沿用网关 authenticator（x-api-key / Bearer），所有响应带 `Cache-Control: no-store`。
 */
fun Application.voucherRuntimeModule(deps: GatewayDeps, runtime: VoucherRuntime, maxBodyBytes: Long = VOUCHER_MAX_BODY_BYTES) {
    routing {
        voucherRuntimeRoutes(deps, runtime, maxBodyBytes)
    }
}

fun Route.voucherRuntimeRoutes(deps: GatewayDeps, runtime: VoucherRuntime, maxBodyBytes: Long = VOUCHER_MAX_BODY_BYTES) {
    val endpoints = VoucherRuntimeEndpoints(deps, runtime, maxBodyBytes)
    get("/api/vouchers/active") {
        endpoints.active(call)
    }
    post("/api/vouchers/claim") {
        endpoints.claim(call)
    }
}

class VoucherRuntimeEndpoints(
    private val deps: GatewayDeps,
    private val runtime: VoucherRuntime,
    private val maxBodyBytes: Long = VOUCHER_MAX_BODY_BYTES,
) {
    suspend fun active(call: ApplicationCall) {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        try {
            call.authenticate(deps)
        } catch (error: GatewayError) {
            call.respondGatewayError(error)
            return
        }
        val result = try {
            runtime.active()
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            call.respondGatewayError(voucherFetchError(e))
            return
        }
        call.respondJson(result.status, result.body)
    }

    suspend fun claim(call: ApplicationCall) {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        try {
            call.authenticate(deps)
            val campaignId = readClaimCampaignId(call)
            val result = try {
                runtime.claim(campaignId)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                call.respondGatewayError(voucherFetchError(e))
                return
            }
            call.respondJson(result.status, result.body)
        } catch (error: GatewayError) {
            call.respondGatewayError(error)
        }
    }

    /**
     * 请求体语义对齐上游 `Option<Json<ClaimRequestBody>>`：
     * 空/缺 body → campaignId=""；非法 JSON / 非对象 / campaignId 非字符串 → 400。
     */
    private suspend fun readClaimCampaignId(call: ApplicationCall): String {
        val raw = call.receiveBodyText(maxBodyBytes)
        if (raw.isBlank()) return ""
        val element = try {
            Json.parseToJsonElement(raw)
        } catch (_: Exception) {
            throw GatewayError.badRequest("请求体必须是合法 JSON")
        }
        val obj = element as? JsonObject ?: throw GatewayError.badRequest("请求体必须是 JSON 对象")
        if (!obj.containsKey("campaignId")) return ""
        val primitive = obj["campaignId"] as? JsonPrimitive
        if (primitive == null || !primitive.isString) {
            throw GatewayError.badRequest("campaignId 必须是字符串")
        }
        return primitive.content.trim()
    }

    private fun voucherFetchError(e: Exception): GatewayError =
        GatewayError(502, e.message ?: "官网福利服务暂不可用", code = "voucher_fetch_error")
}
