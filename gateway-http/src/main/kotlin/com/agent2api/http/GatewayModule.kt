package com.agent2api.http

import com.agent2api.core.ClientProtocol
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.options
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 网关路由表 —— 1:1 对齐源项目 `http.rs::gateway_router`。
 *
 * 本期实现：health、models 系列、chat/messages/responses 三种对话入口与各自的
 * count_tokens。其余源路由全部登记为 **501 `not_implemented`**，而不是 404：
 * 客户端能据此区分「路径拼错」与「Android 版暂未支持」。未登记的路径落到兜底 404，
 * 文案沿用源项目 `Not found: {method} {path}`。
 */
fun Application.gatewayModule(deps: GatewayDeps, config: ServerConfig) {
    install(WebSockets)

    val models = ModelEndpoints(deps)
    val ollama = OllamaEndpoints(deps, config)
    val chats = ChatEndpoints(deps, config)
    val embeddings = EmbeddingEndpoints(deps, config)
    val rerank = RerankEndpoints(deps, config)
    val imageGeneration = ImageGenerationEndpoints(deps, config)
    val imageEdit = ImageEditEndpoints(deps, config)
    val audio = AudioEndpoints(deps, config)
    val gemini = GeminiEndpoints(deps, chats)
    val decisions = DecisionEndpoints(deps, config)

    routing {
        get("/health") {
            call.applyCors()
            call.respondJson(200, buildJsonObject { put("status", "ok") })
        }
        head("/health") { call.respondHeadersOnly(200) }

        get("/v1/models") { models.listModels(call) }
        head("/v1/models") { models.headModels(call) }
        get("/v1/models/{model}") { models.getModel(call, call.parameters["model"].orEmpty()) }

        // Claude Desktop 3P：模型发现用编码路由 ID，对话入口复用 Anthropic 口径并还原模型名。
        get("/claude-desktop/v1/models") { models.claudeDesktopModels(call) }
        post("/claude-desktop/v1/messages") { chats.chat(call, ClientProtocol.ANTHROPIC, claudeDesktop = true) }

        // Google Gemini 原生入站（源 api/gemini.rs）：模型发现 + generateContent/countTokens。
        get("/v1beta/models") { gemini.listModels(call) }
        get("/v1beta/models/{tail...}") { gemini.getModel(call, call.parameters["tail"].orEmpty()) }
        post("/v1beta/models/{tail...}") { gemini.dispatch(call, call.parameters["tail"].orEmpty()) }

        // Ollama 兼容探针（源 api/ollama.rs 的只读端点）：非强制鉴权，带 Key 按名单过滤。
        get("/api/version") { ollama.version(call) }
        get("/api/tags") { ollama.tags(call) }
        get("/api/ps") { ollama.ps(call) }
        post("/api/show") { ollama.show(call) }
        // Ollama 原生对话：请求转 OpenAI 口径复用主链路，响应回 Ollama 形状（stream 缺省为 true）。
        post("/api/chat") { ollama.chat(call) }

        post("/v1/chat/completions") { chats.chat(call, ClientProtocol.CHAT) }
        post("/openai/v1/chat/completions") { chats.chat(call, ClientProtocol.CHAT) }
        post("/v1/messages") { chats.chat(call, ClientProtocol.ANTHROPIC) }
        post("/v1/responses") { chats.chat(call, ClientProtocol.RESPONSES) }
        // Responses WebSocket 传输：GET 带 Upgrade 走 WS，普通 GET 回 426。
        responsesWebSocket(deps, chats)

        post("/v1/messages/count_tokens") { chats.countTokens(call, ClientProtocol.ANTHROPIC) }
        post("/v1/messages/count-tokens") { chats.countTokens(call, ClientProtocol.ANTHROPIC) }
        post("/v1/chat/completions/count_tokens") { chats.countTokens(call, ClientProtocol.CHAT) }
        post("/v1/responses/count_tokens") { chats.countTokens(call, ClientProtocol.RESPONSES) }

        // OpenAI Embeddings：校验沿用源规则，账号调度复用同一套优先级 + 冷却，响应体原样透传。
        post("/v1/embeddings") { embeddings.create(call) }
        post("/v1/rerank") { rerank.create(call) }
        post("/v1/images/generations") { imageGeneration.create(call) }
        post("/v1/images/edits") { imageEdit.edit(call) }
        // 内联生成图片的短期下载链接：能力令牌免鉴权（源 `api/image_assets.rs`）。
        get("/v1/images/files/{id}") { call.respondStoredImage(call.parameters["id"].orEmpty()) }
        post("/v1/audio/speech") { audio.speech(call) }
        post("/v1/audio/transcriptions") { audio.transcriptions(call) }
        post("/v1/audio/translations") { audio.translations(call) }

        // 决策模型入口（源 api/decisions.rs）：客户端协议由路由决定。
        post("/v1/decisions") { decisions.createDecisions(call) }
        post("/v1/systemone") { decisions.createSystemOne(call) }

        // ── 源项目已存在、Android 版尚未实现的路由：501 ──
        notImplemented("POST", "/v1/audio/realtime")
        notImplemented("GET", "/v1/audio/realtime/ws")
        notImplemented("POST", "/v1/realtime")
        notImplemented("GET", "/v1/realtime/ws")
        notImplemented("GET", "/v1/gateway/cooldowns")
        notImplemented("GET", "/v1/gateway/requests")
        notImplemented("GET", "/v1/gateway/health-history")
        notImplemented("GET", "/v1/gateway/queue")
        notImplemented("GET", "/v1/gateway/stats")
        notImplemented("GET", "/v1/metrics")
        notImplemented("POST", "/v1/antigravity/models/refresh")
        notImplemented("POST", "/v1/session/compact")
        notImplemented("POST", "/v1/session/context")
        notImplemented("POST", "/v1/internal/codex-intent")
        notImplemented("POST", "/v1/internal/requests")
        notImplemented("POST", "/v1/internal/usage")
        notImplemented("POST", "/v1/internal/usage/history")
        notImplemented("GET", "/v1/responses/{response_id}")

        // 兜底：未登记路径回 404（源 `Not found: {method} {path}`），
        // 预检请求回 200 + CORS 头（源项目对未知路径也放行 OPTIONS）。
        route("{...}") {
            get { call.respondNotFound() }
            post { call.respondNotFound() }
            put { call.respondNotFound() }
            patch { call.respondNotFound() }
            delete { call.respondNotFound() }
            head { call.respondNotFound() }
            options { call.respondOptions() }
        }
    }
}

/** 注册一个固定方法 + 固定路径的 501 路由。 */
private fun io.ktor.server.routing.Routing.notImplemented(method: String, path: String) {
    when (method.uppercase()) {
        "GET" -> get(path) { call.respondNotImplemented("$method $path") }
        "HEAD" -> head(path) { call.respondNotImplemented("$method $path") }
        "POST" -> post(path) { call.respondNotImplemented("$method $path") }
        else -> error("未支持的方法: $method")
    }
}
