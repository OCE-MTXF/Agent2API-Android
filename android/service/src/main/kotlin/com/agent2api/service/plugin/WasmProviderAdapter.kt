package com.agent2api.service.plugin

import com.agent2api.core.GatewayJson
import com.agent2api.core.UsageFields
import com.agent2api.core.mergeUsage
import com.agent2api.provider.AccountErrorSemantic
import com.agent2api.provider.ChatRequest
import com.agent2api.provider.ChatRequestPlan
import com.agent2api.provider.ModelDescriptor
import com.agent2api.provider.ProviderAdapter
import com.agent2api.provider.ProviderCapabilities
import com.agent2api.provider.ProviderCategory
import com.agent2api.provider.ProviderChunk
import com.agent2api.provider.ProviderConfig
import com.agent2api.provider.ProviderContext
import com.agent2api.provider.ProviderCredentials
import com.agent2api.provider.ProviderId
import com.agent2api.provider.ProviderMetadata
import com.agent2api.provider.ProviderResponse
import com.agent2api.provider.ProviderUsage
import com.agent2api.provider.ToolCall
import com.agent2api.provider.UpstreamErrorClass
import com.agent2api.provider.UpstreamException
import com.agent2api.provider.ValidationResult
import dev.agent2api.provider.wasm.PluginCallException
import dev.agent2api.provider.wasm.ProviderHttpControlError
import dev.agent2api.provider.wasm.WireError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 把 WASM 提供商插件包装成网关的 [ProviderAdapter]。
 *
 * 请求构造、鉴权与上游传输全部由插件完成；宿主只提供 `http.*` / `store.*` 等能力与流式接收端。
 * 插件回传的是**上游原始字节**，本适配器支持 OpenAI Chat SSE（`data: {...}` 帧）与一次性 JSON 两种形态。
 */
class WasmProviderAdapter(
    private val providerId: String,
    private val label: String,
    private val manager: PluginManager,
) : ProviderAdapter {

    override val metadata: ProviderMetadata = ProviderMetadata(
        id = ProviderId(providerId),
        displayName = label,
        category = ProviderCategory.AGENT,
        capabilities = ProviderCapabilities(
            streaming = true,
            tools = true,
            vision = true,
            reasoning = true,
            usage = true,
            webLogin = true,
        ),
    )

    override suspend fun listModels(ctx: ProviderContext): List<ModelDescriptor> =
        parseModels(
            manager.invoke(
                providerId,
                "models.list",
                buildJsonObject {
                    put("provider", providerId)
                    put("account", ctx.accountId.toString())
                },
                ctx.accountId,
            ),
        )

    override suspend fun validateCredentials(credentials: ProviderCredentials, config: ProviderConfig): ValidationResult =
        ValidationResult(true)

    override suspend fun buildChatRequest(req: ChatRequest, ctx: ProviderContext): ChatRequestPlan =
        throw UnsupportedOperationException("WASM 插件的请求由插件自行构造")

    override suspend fun streamChat(req: ChatRequest, ctx: ProviderContext): Flow<ProviderChunk> {
        val opened = open(req, ctx)
        return channelFlow {
            opened.buffered.forEach { send(it) }
            for (chunk in opened.chunks) send(chunk)
        }
    }

    override suspend fun chatCompletion(req: ChatRequest, ctx: ProviderContext): ProviderResponse {
        val opened = open(req, ctx)
        val aggregator = ChatAggregator()
        opened.buffered.forEach(aggregator::accept)
        for (chunk in opened.chunks) aggregator.accept(chunk)
        return aggregator.response()
    }

    override fun classifyError(status: Int, body: String, headers: Map<String, String>): UpstreamErrorClass =
        classifyWasmProviderError(status, body)

    // ── 一次插件调用的启动：等首帧/首字节或错误到达，再返回 ─────────────

    private inner class Opened(
        val buffered: List<ProviderChunk>,
        val chunks: Channel<ProviderChunk>,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val callCounter = AtomicInteger()

    private suspend fun open(req: ChatRequest, ctx: ProviderContext): Opened {
        val queue = Channel<ProviderChunk>(Channel.UNLIMITED)
        val signal = CompletableDeferred<Throwable?>()
        val buffered = ArrayList<ProviderChunk>()
        val bodyText = StringBuilder()
        val status = AtomicInteger(200)
        val sink = object : PluginStreamSink {
            override fun onHead(statusCode: Int, headers: Map<String, String>) {
                status.set(statusCode)
                if (!signal.isCompleted) signal.complete(null)
            }

            override fun onBytes(bytes: ByteArray) {
                if (!signal.isCompleted) signal.complete(null)
                if (status.get() >= 400) {
                    bodyText.append(String(bytes, Charsets.UTF_8))
                    return
                }
                val parsed = ChatSseParser.parse(String(bytes, Charsets.UTF_8))
                for (chunk in parsed.chunks) {
                    if (signal.isCompleted) queue.trySend(chunk) else buffered += chunk
                }
            }
        }

        val params = buildJsonObject {
            put("provider", providerId)
            put("account", "")
            put("body", req.payload)
            putJsonObject("headers") { put("content-type", "application/json") }
            put("stream", true)
            put("wire_model", req.model)
            put("reasoning", "")
        }

        scope.launch {
            try {
                manager.invoke(providerId, "chat", params, ctx.accountId, sink)
                if (!signal.isCompleted) signal.complete(null)
                queue.close()
            } catch (error: Throwable) {
                if (!signal.isCompleted) signal.complete(error)
                queue.close(error)
            }
        }

        val timeout = withTimeoutOrNull(120_000L) { signal.await() }
        if (timeout == null && !signal.isCompleted) {
            throw UpstreamException(504, "插件上游响应超时（120 秒）")
        }
        signal.await()?.let { throw toUpstream(it, ctx.nowMs) }

        val current = status.get()
        if (current >= 400) {
            // 上游错误：先把响应正文收齐再分类（与源 `upstream` 的错误分类路径一致）。
            withTimeoutOrNull(60_000L) {
                for (ignored in queue) {
                    if (bodyText.length > 256 * 1024) break
                }
            }
            throw UpstreamException(current, bodyText.toString())
        }
        return Opened(buffered.toList(), queue)
    }

    private fun toUpstream(error: Throwable, nowMs: Long): UpstreamException {
        if (error is PluginCallException) return pluginCallToUpstream(error.error, nowMs)
        return UpstreamException(502, error.message ?: error.javaClass.simpleName)
    }

    private fun parseModels(result: JsonElement): List<ModelDescriptor> {
        val container = (result as? JsonObject)
            ?.let { it["models"] ?: it["data"] }
        val items: JsonArray = when {
            result is JsonArray -> result
            container is JsonArray -> container
            container is JsonObject -> (container["models"] as? JsonArray ?: JsonArray(emptyList()))
            else -> JsonArray(emptyList())
        }
        return items.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val id = (obj["id"] ?: obj["model"] ?: obj["name"])?.jsonPrimitive?.contentOrNull
                ?: return@mapNotNull null
            ModelDescriptor(
                id = id,
                upstreamId = (obj["wire_model"] as? JsonPrimitive)?.contentOrNull ?: id,
                displayName = (obj["name"] as? JsonPrimitive)?.contentOrNull ?: id,
            )
        }
    }
}

private const val QUOTA_LIMIT_CODE = 6004L

private data class WasmErrorFields(
    val message: String? = null,
    val code: String? = null,
    val upstreamCode: Long? = null,
    val resetAt: Long? = null,
    val retryAfterSeconds: Long? = null,
    val accountSemantic: AccountErrorSemantic? = null,
)

private fun wasmErrorFields(body: String): WasmErrorFields {
    val root = runCatching { GatewayJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
        ?: return WasmErrorFields()
    val error = root["error"] as? JsonObject ?: root
    fun text(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
        (error[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    }
    fun number(vararg keys: String): Long? = keys.firstNotNullOfOrNull { key ->
        (error[key] as? JsonPrimitive)?.longOrNull
    }
    return WasmErrorFields(
        message = text("message"),
        code = text("code"),
        upstreamCode = number("upstreamCode", "upstream_code"),
        resetAt = ProviderHttpControlError.sanitizeResetAt(number("resetAt", "reset_at")),
        retryAfterSeconds = number("retryAfterSecs", "retry_after_secs", "retryAfter")
            ?.takeIf { it in 0L..(Long.MAX_VALUE / 1000L) },
        accountSemantic = text("accountSemantic", "account_semantic")?.let(AccountErrorSemantic::parse),
    )
}

/**
 * 分类 WASM 插件错误：保留 Android 既有 401/403 口径，同时识别结构化
 * `upstream_code=6004` 与 `retry_after_secs`（与上游额度分类/重试响应接线）。
 */
internal fun classifyWasmProviderError(status: Int, body: String): UpstreamErrorClass {
    val fields = wasmErrorFields(body)
    val numericCode = fields.upstreamCode ?: fields.code?.toLongOrNull()
    return when {
        status == 429 || numericCode == QUOTA_LIMIT_CODE -> UpstreamErrorClass.QuotaLimited(
            status = status,
            resetAt = fields.resetAt,
            retryAfterSeconds = fields.retryAfterSeconds,
            message = fields.message,
            upstreamCode = numericCode,
        )
        status == 401 || status == 403 -> UpstreamErrorClass.TokenExpired(status = status, message = fields.message)
        else -> UpstreamErrorClass.Fatal(
            status = status,
            message = fields.message,
            upstreamCode = fields.upstreamCode,
        )
    }
}

/**
 * 把插件 `PluginCallException.error` 转成宿主可调度的上游异常。
 *
 * - `provider_http:` 控制错误：状态/业务码/重置时刻/作用域/语义/重试秒数只来自已解码的控制元数据，
 *   不与 `WireError` 顶层同名字段混用（与上游 `control_error` 的完整替代语义一致）。
 * - 控制负载畸形：按上游 `rpc_error` 的兜底给 502，不把原始 `provider_http:` 串泄露为业务码。
 * - 普通插件错误：保持 Android 旧的 `pluginErrorHttpStatus` 兼容策略。
 */
internal fun pluginCallToUpstream(wire: WireError, nowMs: Long): UpstreamException {
    val decoded = ProviderHttpControlError.decode(wire, nowMs)
    val rawIsControl = wire.code?.startsWith(ProviderHttpControlError.PREFIX) == true
    val status = when {
        decoded != null -> decoded.status
        rawIsControl -> 502
        else -> pluginErrorHttpStatus(wire)
    }
    // 有效控制元数据是完整替代：与上游 control_error 一样，不再混入 WireError 顶层字段。
    val code = when {
        decoded != null -> decoded.code
        rawIsControl -> null
        else -> wire.code
    }
    val upstreamCode = decoded?.upstreamCode
    val resetAt = decoded?.resetAt ?: if (rawIsControl) null else ProviderHttpControlError.sanitizeResetAt(wire.resetAt)
    val credentialScope = decoded?.credentialScope
    val accountSemantic = decoded?.accountSemantic ?: if (rawIsControl) null else wire.accountSemantic
    val retryAfterSeconds = decoded?.retryAfterSeconds
        ?: if (rawIsControl) null else resetAt?.let { ProviderHttpControlError.retryAfterSeconds(it, nowMs) }
    val body = GatewayJson.encodeToString(
        JsonObject.serializer(),
        buildJsonObject {
            putJsonObject("error") {
                put("message", wire.message)
                code?.let { put("code", it) }
                upstreamCode?.let { put("upstream_code", it) }
                resetAt?.let { put("reset_at", it) }
                credentialScope?.let { put("credential_scope", it) }
                accountSemantic?.let { put("account_semantic", it.wireName) }
                retryAfterSeconds?.let { put("retry_after_secs", it) }
            }
        },
    )
    return UpstreamException(
        status = status,
        body = body,
        retryAfterSeconds = retryAfterSeconds,
        accountSemantic = accountSemantic,
        resetAt = resetAt,
        upstreamCode = upstreamCode,
        credentialScope = credentialScope,
        code = code,
    )
}

/**
 * 插件错误转 HTTP：与上游 `plugin_host/rpc.rs::rpc_error` 一致，先按两个宿主固定 code 裁决：
 * `plugin_request_too_large` -> 413（换账号/重试无意义）、`plugin_resource_limit` -> 503。
 * 其余 code 保留插件回传的 status（Android 兼容旧插件显式状态）；没有 status 时，
 * `unsupported` 兜底 501，其余 502。
 */
internal fun pluginErrorHttpStatus(wire: WireError): Int =
    when (wire.code) {
        "plugin_request_too_large" -> 413
        "plugin_resource_limit" -> 503
        else -> wire.status ?: when (wire.code) {
            "unsupported" -> 501
            else -> 502
        }
    }

/** 把上游 Chat SSE 累积成网关的 [ProviderChunk] 序列。 */
internal object ChatSseParser {

    class Result(val chunks: List<ProviderChunk>)

    fun parse(text: String): Result {
        val result = ArrayList<ProviderChunk>()
        for (raw in text.split("\n")) {
            val line = raw.trimEnd('\r').trim()
            if (!line.startsWith("data:")) continue
            val data = line.removePrefix("data:").trim()
            if (data.isEmpty() || data == "[DONE]") continue
            val obj = runCatching { GatewayJson.parseToJsonElement(data) as? JsonObject }.getOrNull() ?: continue
            (obj["usage"] as? JsonObject)?.let { usage ->
                result += ProviderChunk.Usage(
                    promptTokens = (usage["prompt_tokens"] as? JsonPrimitive)?.intOrNull,
                    completionTokens = (usage["completion_tokens"] as? JsonPrimitive)?.intOrNull,
                    totalTokens = (usage["total_tokens"] as? JsonPrimitive)?.intOrNull,
                    cacheReadTokens = UsageFields.cacheRead(usage).takeIf { it > 0 },
                    cacheCreationTokens = UsageFields.cacheCreation(usage).takeIf { it > 0 },
                )
            }
            val choice = (obj["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: continue
            (choice["delta"] as? JsonObject)?.let { delta ->
                ((delta["reasoning_content"] ?: delta["reasoning"]) as? JsonPrimitive)
                    ?.contentOrNull?.takeIf { it.isNotEmpty() }
                    ?.let { result += ProviderChunk.Reasoning(it) }
                (delta["content"] as? JsonPrimitive)
                    ?.contentOrNull?.takeIf { it.isNotEmpty() }
                    ?.let { result += ProviderChunk.Text(it) }
                (delta["tool_calls"] as? JsonArray)?.forEach { call ->
                    val item = call as? JsonObject ?: return@forEach
                    val function = item["function"] as? JsonObject
                    result += ProviderChunk.ToolCallDelta(
                        index = (item["index"] as? JsonPrimitive)?.intOrNull ?: 0,
                        id = (item["id"] as? JsonPrimitive)?.contentOrNull,
                        name = (function?.get("name") as? JsonPrimitive)?.contentOrNull,
                        argumentsDelta = (function?.get("arguments") as? JsonPrimitive)?.contentOrNull,
                    )
                }
            }
            (choice["finish_reason"] as? JsonPrimitive)?.contentOrNull?.let {
                result += ProviderChunk.Finish(it)
            }
        }
        return Result(result)
    }
}

/** 把 chunk 序列聚合成一次非流式响应。 */
internal class ChatAggregator {
    private val content = StringBuilder()
    private val reasoning = StringBuilder()
    private val tools = TreeMap<Int, MutableToolCall>()
    private var finishReason: String? = null
    private var usage: ProviderUsage? = null

    private class MutableToolCall {
        var id: String = ""
        var name: String = ""
        val arguments = StringBuilder()
    }

    fun accept(chunk: ProviderChunk) {
        when (chunk) {
            is ProviderChunk.Text -> content.append(chunk.text)
            is ProviderChunk.Reasoning -> reasoning.append(chunk.text)
            is ProviderChunk.ToolCallDelta -> {
                val call = tools.getOrPut(chunk.index) { MutableToolCall() }
                chunk.id?.let { call.id = it }
                chunk.name?.let { call.name = it }
                chunk.argumentsDelta?.let { call.arguments.append(it) }
            }
            is ProviderChunk.Usage -> usage = mergeUsage(usage, chunk)
            is ProviderChunk.Finish -> finishReason = chunk.reason
        }
    }

    fun response(): ProviderResponse = ProviderResponse(
        content = content.toString().takeIf { it.isNotEmpty() },
        reasoning = reasoning.toString().takeIf { it.isNotEmpty() },
        toolCalls = tools.entries.map { (index, call) ->
            ToolCall(id = call.id, name = call.name, arguments = call.arguments.toString(), index = index)
        },
        finishReason = finishReason,
        usage = usage,
    )
}
