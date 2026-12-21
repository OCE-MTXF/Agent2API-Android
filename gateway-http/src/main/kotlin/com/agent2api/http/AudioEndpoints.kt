package com.agent2api.http

import com.agent2api.core.GatewayError
import com.agent2api.core.RequestStat
import com.agent2api.core.checkModelScope
import com.agent2api.core.copyWith
import com.agent2api.core.str
import com.agent2api.provider.SpeechRequest
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * OpenAI 语音接口。
 *
 * 已实现 `POST /v1/audio/speech`（文本转语音）：校验 → 解析模型 → [PassthroughForwarder]
 * 选号转发上游 `/audio/speech`，把上游返回的二进制音频原样回给客户端。
 * `transcriptions` / `translations` / `realtime` 仍未实现，网关回 501。
 *
 * 源项目 `api/` 下没有音频模块（桌面版同样回 501），因此这里的参数口径按 OpenAI 公开契约
 * 与移动端实际需要定：`model`、`input`、`voice` 必填，其余字段按允许清单校验。
 */
class AudioEndpoints(private val deps: GatewayDeps, private val config: ServerConfig) {

    private val forwarder = PassthroughForwarder(deps, config, GatewayPipeline(deps, config))

    suspend fun speech(call: ApplicationCall) {
        call.applyCors()
        val startedAt = deps.clock()
        val tracker = AttemptTracker()
        var requestId = ""
        var model = ""
        var auth: AuthContext? = null

        try {
            val authContext = call.authenticate(deps).also { auth = it }
            requestId = call.resolveRequestId(deps)
            call.response.header(ServerConfig.REQUEST_ID_HEADER, requestId)

            val parsed = parseJsonBody(call.receiveBodyText(config.maxBodyBytes))
            if (parsed !is JsonObject) throw GatewayError.badRequest("请求体必须是 JSON 对象")
            val payload = validate(parsed)

            val resolved = deps.catalogProvider.current().resolve(payload.str("model"))
            checkModelScope(resolved.model, authContext.scopeModels)?.let { throw it }
            model = resolved.model

            val audio = forwarder.forward(
                payload = payload,
                resolved = resolved,
                requestId = requestId,
                nowMs = startedAt,
                tracker = tracker,
                label = "语音合成（Audio）",
                supports = { adapter, providerConfig -> adapter.supportsSpeech(providerConfig) },
                send = { adapter, ctx, p -> adapter.speech(SpeechRequest(p, ctx.upstreamModel), ctx) },
            )

            val mime = audio.contentType?.substringBefore(';')?.trim()?.takeIf { it.isNotEmpty() }
                ?: mimeFor(payload.str("response_format"))
            call.response.header(HttpHeaders.ContentType, mime)
            call.respondBytes(audio.bytes, ContentType.parse(mime))
            record(requestId, startedAt, model, tracker, true, 200, null, auth)
        } catch (error: GatewayError) {
            record(requestId, startedAt, model, tracker, false, error.safeStatus, error, auth)
            call.respondGatewayError(error)
        } catch (cancelled: CancellationException) {
            record(requestId, startedAt, model, tracker, false, 499, null, auth)
            throw cancelled
        } catch (unexpected: Exception) {
            val error = GatewayError(500, "网关内部错误：${unexpected.message ?: unexpected.javaClass.simpleName}")
            record(requestId, startedAt, model, tracker, false, 500, error, auth)
            call.respondGatewayError(error)
        }
    }

    // ───────────────────────── 请求校验 ─────────────────────────

    internal fun validate(payload: JsonObject): JsonObject {
        val input = (payload["input"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.isNotEmpty() }
            ?: throw GatewayError.badRequest("input 必须是非空字符串")
        if (input.length > MAX_INPUT_CHARS) throw GatewayError.badRequest("input 最多 $MAX_INPUT_CHARS 个字符")

        val model = (payload["model"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
        if (model.isEmpty()) throw GatewayError.badRequest("model 必须是非空字符串")

        val voice = payload["voice"]?.takeIf { it !is JsonNull }
        if (voice !is JsonPrimitive || !voice.isString || voice.content.isEmpty()) {
            throw GatewayError.badRequest("voice 必须是非空字符串")
        }
        if (voice.content.length > MAX_VOICE_CHARS) throw GatewayError.badRequest("voice 最多 $MAX_VOICE_CHARS 个字符")

        checkEnum(payload, "response_format", FORMATS)
        checkEnum(payload, "stream_format", setOf("audio"))

        val speed = payload["speed"]?.takeIf { it !is JsonNull }
        if (speed != null) {
            val value = (speed as? JsonPrimitive)?.content?.toDoubleOrNull()
            if (value == null || value < 0.25 || value > 4.0) {
                throw GatewayError.badRequest("speed 必须是 0.25 到 4.0 之间的数字")
            }
        }

        val instructions = payload["instructions"]?.takeIf { it !is JsonNull }
        if (instructions != null) {
            val text = (instructions as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw GatewayError.badRequest("instructions 必须是字符串")
            if (text.length > MAX_INSTRUCTIONS_CHARS) {
                throw GatewayError.badRequest("instructions 最多 $MAX_INSTRUCTIONS_CHARS 个字符")
            }
        }

        payload.keys.firstOrNull { it !in SUPPORTED_FIELDS }?.let {
            throw GatewayError.badRequest("当前语音合成不支持参数 $it")
        }

        var result = payload
        result = result.copyWith("model", JsonPrimitive(model))
        if (result["response_format"] == null || result["response_format"] is JsonNull) {
            result = result.copyWith("response_format", JsonPrimitive("mp3"))
        }
        return result
    }

    private fun checkEnum(payload: JsonObject, field: String, allowed: Set<String>) {
        val value = payload[field]?.takeIf { it !is JsonNull } ?: return
        val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (text !in allowed) throw GatewayError.badRequest("$field 必须是 ${allowed.joinToString(" 或 ")}")
    }

    private fun mimeFor(format: String?): String = when (format) {
        "opus" -> "audio/ogg"
        "aac" -> "audio/aac"
        "flac" -> "audio/flac"
        "wav" -> "audio/wav"
        "pcm" -> "audio/pcm"
        else -> "audio/mpeg"
    }

    // ───────────────────────── 记账 ─────────────────────────

    private fun record(
        requestId: String,
        startedAt: Long,
        model: String,
        tracker: AttemptTracker,
        success: Boolean,
        status: Int,
        error: GatewayError?,
        auth: AuthContext?,
    ) {
        runCatching {
            deps.stats.record(
                RequestStat(
                    requestId = requestId,
                    tsMs = startedAt,
                    protocol = "audio_speech",
                    model = model,
                    provider = tracker.provider,
                    accountId = tracker.accountId,
                    stream = false,
                    success = success,
                    status = status,
                    promptTokens = 0,
                    totalTokens = 0,
                    durationMs = (deps.clock() - startedAt).coerceAtLeast(0),
                    errorType = error?.errorType,
                    errorMessage = error?.message,
                    attempts = tracker.attempts.coerceAtLeast(1),
                    apiKeyId = auth?.keyId ?: 0,
                    apiKeyName = auth?.keyName ?: "",
                ).normalized(),
            )
        }
    }

    companion object {
        const val MAX_INPUT_CHARS = 4_096
        const val MAX_VOICE_CHARS = 64
        const val MAX_INSTRUCTIONS_CHARS = 8_192

        private val FORMATS = setOf("mp3", "opus", "aac", "flac", "wav", "pcm")

        private val SUPPORTED_FIELDS = setOf(
            "model", "input", "voice", "response_format", "speed", "instructions", "stream_format", "user",
        )
    }
}
