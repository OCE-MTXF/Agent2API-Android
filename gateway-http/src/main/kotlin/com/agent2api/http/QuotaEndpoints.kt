package com.agent2api.http

import com.agent2api.core.GatewayError
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement

/**
 * `GET /v1/quota` 的数据来源（DI 接缝）。
 *
 * 返回**完整响应体** `{"providers":{...}}`，由 gateway-core 的响应构建器 +
 * service 侧 read model 在装配处组合（见 `reports/quota-api-wire.md` 的 DI 交接）。
 * 端点本身不聚合、不做过滤，也不改写 body：
 *  - 过滤（启用/有凭据/非访客/Key 的 provider+account 权限）与聚合口径归 builder；
 *  - 端点只负责上游 `api/quota.rs::quota` 的 HTTP 外壳：读只读鉴权 → `quotaApiEnabled`
 *    开关（关闭 403 `quota_api_disabled`）→ 200 JSON（含 CORS）。
 *
 * [AuthContext] 是这次请求的只读鉴权结果（keyId/keyName/scopeModels）；未受 scope
 * 限制的 Key（含环境变量 Key）其 `scopeModels` 为 null。
 */
fun interface QuotaSnapshotSource {
    fun snapshot(auth: AuthContext): JsonElement
}

/**
 * `GET /v1/quota`（源 `api/quota.rs::quota` + `http.rs::gateway_router` 的
 * `.route("/v1/quota", get(api::quota::quota))`）。
 *
 * 行为逐条对齐源项目：
 *  1. 先做只读鉴权（源 `model_access::authenticate`，**不**占用量限额/并发票）：
 *     未带 Key → 401 `model_api_key_required`；Key 过期 → 401 `api_key_expired`；
 *     Key 不存在/停用 → 401 `invalid_api_key`。错误体是 OpenAI 信封
 *     `{"error":{"message","type","code"}}` 并带 CORS 头。
 *  2. 鉴权通过后才检查 `quotaApiEnabled`（源默认关闭）：关闭时 403，
 *     code `quota_api_disabled`，message 沿用源文案。
 *  3. 启用且已装配 [QuotaSnapshotSource]：200，body 为 source 返回的
 *     `{"providers":{...}}`（源 `http::raw_json`）。
 *
 * Android 没有管理面 HTTP 服务，`quotaApiEnabled` 由调用方以 `() -> Boolean`
 * 注入（读本地设置，默认 `{ false }`）。**未装配 read model（[source] == null）
 * 同样按「功能不可用」回 403 `quota_api_disabled`**，绝不伪造空 200：
 *  - 这样即便路由已登记而 service 尚未注入 read model，行为也保持上游默认关闭口径；
 *  - 现有网关测试不受影响（默认不调用 [quotaRoutes] 时 `/v1/quota` 仍走 404 兜底）。
 *
 * 路由登记由 [Route.quotaRoutes] 完成（`GatewayModule.kt` 归协调者的 gateway-wire
 * 所有，本文件不改它）。
 */
class QuotaEndpoints(
    private val deps: GatewayDeps,
    private val quotaApiEnabled: () -> Boolean = { false },
    private val source: QuotaSnapshotSource? = null,
) {

    suspend fun quota(call: ApplicationCall) {
        call.applyCors()

        // 1) 只读鉴权：失败直接回 401，先于开关检查（源同序）。
        val auth = try {
            call.authenticate(deps)
        } catch (error: GatewayError) {
            return call.respondGatewayError(error)
        }

        // 2) 开关关闭 / read model 未装配：403 quota_api_disabled；不触达 source。
        if (!quotaApiEnabled() || source == null) {
            return call.respondGatewayError(disabledError())
        }

        // 3) 组装响应体；读快照失败按 500 处理，不把内部异常文本（可能含路径/凭据线索）回给客户端。
        val body = try {
            source.snapshot(auth)
        } catch (error: GatewayError) {
            return call.respondGatewayError(error)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return call.respondGatewayError(GatewayError(500, SNAPSHOT_FAILED_MESSAGE))
        }
        call.respondJson(200, body)
    }

    companion object {
        /** 源 `api/quota.rs::quota` 的错误码。 */
        const val DISABLED_CODE: String = "quota_api_disabled"

        /** 源 `api/quota.rs::quota` 的 403 文案，逐字照抄。 */
        const val DISABLED_MESSAGE: String = "额度快照 API 未启用，请先在管理面开启 quotaApiEnabled"

        /** 读快照抛未知异常时的 500 文案（上游 build_quota 无失败分支，此为 Android 侧兜底）。 */
        const val SNAPSHOT_FAILED_MESSAGE: String = "额度快照读取失败，请稍后重试"

        /** 上游 403 错误对象；`respondGatewayError` 会编码为 `invalid_request_error` + `code`。 */
        fun disabledError(): GatewayError = GatewayError(403, DISABLED_MESSAGE, code = DISABLED_CODE)
    }
}

/**
 * 在 [Route] 上登记 `GET /v1/quota`（仅 GET，源项目无 HEAD/POST 登记）。
 *
 * 由 `GatewayModule.gatewayModule` 的 `routing { ... }` 调用一次：
 * ```
 * // 最小登记（功能默认关闭；有效 Key → 403 quota_api_disabled，无 Key → 401）：
 * quotaRoutes(deps)
 * // 全量装配（gateway-core builder + service read model 就绪后）：
 * quotaRoutes(deps, quotaApiEnabled = { deps.quotaApiEnabled }, source = deps.quotaSnapshotSource)
 * ```
 */
fun Route.quotaRoutes(
    deps: GatewayDeps,
    quotaApiEnabled: () -> Boolean = { false },
    source: QuotaSnapshotSource? = null,
) {
    quotaRoutes(QuotaEndpoints(deps, quotaApiEnabled = quotaApiEnabled, source = source))
}

/** 已构造 [QuotaEndpoints] 时的登记入口（测试与自定义装配用）。 */
fun Route.quotaRoutes(endpoints: QuotaEndpoints) {
    get("/v1/quota") { endpoints.quota(call) }
}
