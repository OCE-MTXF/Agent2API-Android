package com.agent2api.http

import com.agent2api.core.GatewayError
import com.agent2api.core.ClaudeDesktopModels
import com.agent2api.core.checkModelScope
import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `/v1/models` 系列（源 `api/model_access.rs` 的 list_models / get_model）。
 *
 * 源项目的 `/v1/models` 是**免鉴权探测**：没带 Key 返回全量目录；但只要带了
 * Key（`x-api-key` / `Authorization`）就必须有效，失败回 401 错误体
 * （源 chat.rs `list_models`：Err(error) => return error.payload_response()）。
 */
class ModelEndpoints(private val deps: GatewayDeps) {

    suspend fun listModels(call: ApplicationCall) {
        call.applyCors()
        val scope = when (val auth = listAuth(call)) {
            Anonymous -> null
            is Scoped -> auth.scopeModels
            Rejected -> return
        }
        val payload = modelListPayload(deps.catalogProvider.current(), scope)
        if (call.wantsAnthropicView()) {
            call.respondJson(200, anthropicView(payload.dataArray()))
        } else {
            call.respondJson(200, payload)
        }
    }

    /** HEAD /v1/models：与 GET 相同的判定与 CORS 头，但只回状态码。 */
    suspend fun headModels(call: ApplicationCall) {
        call.applyCors()
        if (listAuth(call) == Rejected) return
        call.respondHeadersOnly(200)
    }

    suspend fun getModel(call: ApplicationCall, modelId: String) {
        call.applyCors()
        val auth = try {
            call.authenticate(deps)
        } catch (error: GatewayError) {
            return call.respondGatewayError(error)
        }
        checkModelScope(modelId, auth.scopeModels)?.let { return call.respondGatewayError(it) }
        val catalog = deps.catalogProvider.current()
        if (!catalog.hasModel(modelId)) return call.respondGatewayError(GatewayError.modelNotFound(modelId))
        if (modelId !in catalog.openModelIds) return call.respondGatewayError(GatewayError.modelDisabled(modelId))

        val model = buildJsonObject {
            put("id", modelId)
            put("object", "model")
            put("created", 0)
            put("owned_by", "agent2api")
        }
        if (call.wantsAnthropicView()) {
            call.respondJson(200, anthropicModel(modelId))
        } else {
            call.respondJson(200, model)
        }
    }

    /**
     * `GET /claude-desktop/v1/models`：Claude Desktop 3P 的模型发现入口。
     *
     * 与 `/v1/models` 同口径鉴权（带 Key 按名单过滤且必须有效，不带给全量），但输出是 Anthropic
     * 列表形态，且每个 ID 都换成 Claude Desktop 校验器能接受的路由 ID（见 [ClaudeDesktopModels]）。
     */
    suspend fun claudeDesktopModels(call: ApplicationCall) {
        call.applyCors()
        val scope = when (val auth = listAuth(call)) {
            Anonymous -> null
            is Scoped -> auth.scopeModels
            Rejected -> return
        }
        val ids = modelListPayload(deps.catalogProvider.current(), scope).dataArray().mapNotNull { element ->
            (element as? JsonObject)?.get("id")?.let { (it as? JsonPrimitive)?.content }
        }
        call.respondJson(200, ClaudeDesktopModels.desktopModelsView(ids))
    }

    /** 列表探测的鉴权口径（源 chat.rs `list_models`：带 Key 必须有效，没带 Key 免鉴权）。 */
    private sealed interface ListAuth

    /** 没带任何 Key：免鉴权，按「不限模型」回全量目录。 */
    private object Anonymous : ListAuth

    /** 带了有效 Key：按这把 Key 的模型名单过滤（null = 不受限）。 */
    private data class Scoped(val scopeModels: List<String>?) : ListAuth

    /** 带了 Key 但鉴权失败：错误体已写出，调用方直接结束。 */
    private object Rejected : ListAuth

    private suspend fun listAuth(call: ApplicationCall): ListAuth {
        if (extractPresentedKey(call.headerReader()) == null) return Anonymous
        return try {
            Scoped(call.authenticate(deps).scopeModels)
        } catch (error: GatewayError) {
            call.respondGatewayError(error)
            Rejected
        }
    }

    private fun anthropicView(models: JsonArray): JsonObject = buildJsonObject {
        val entries = models.mapNotNull { element ->
            (element as? JsonObject)?.get("id")?.let { (it as? JsonPrimitive)?.content }
                ?.let { anthropicModel(it) }
        }
        put("data", buildJsonArray { entries.forEach { add(it) } })
        put("has_more", false)
        // 源 anthropic_models_view 由列表首尾补 first_id / last_id（空列表为 null）。
        put("first_id", entries.firstOrNull()?.get("id") ?: JsonNull)
        put("last_id", entries.lastOrNull()?.get("id") ?: JsonNull)
    }

    private fun anthropicModel(id: String): JsonObject = buildJsonObject {
        put("id", id)
        put("type", "model")
        put("display_name", id)
        put("created_at", "1970-01-01T00:00:00Z")
    }
}

/** `modelListPayload` 的 data 数组（结构固定，取不到时回退空数组）。 */
private fun JsonObject.dataArray(): JsonArray = (this["data"] as? JsonArray) ?: JsonArray(emptyList())
