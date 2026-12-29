package com.agent2api.provider.openai

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Gemini 语音合成报错（转换或解码阶段），由适配器包装成 [com.agent2api.provider.UpstreamException]。 */
internal class GeminiSpeechException(message: String) : RuntimeException(message)

/**
 * Gemini（Google AI Studio）语音合成的请求构造与响应解码。
 *
 * 对外仍是 OpenAI 形状的 `{model, input, voice}`；到上游换成 Gemini `generateContent`：
 * 文本放进 `contents`，用 `generationConfig.responseModalities=["AUDIO"]` 和
 * `speechConfig` 指定音色。音频在 `candidates[0].content.parts[].inlineData.data`
 * （base64 PCM），响应里还有 `inlineData.mimeType` 时据此决定是否包 WAV。
 *
 * 本文件只做纯形状转换，不发请求也不做选路、凭证与记账（对应 Go/Rust 上游
 * `forward/gemini_tts.rs` 的 `build_request` / `endpoint` / `extract_audio` / `to_playable`）。
 */
internal object GeminiSpeech {
    const val DEFAULT_VOICE = "Kore"
    const val PCM_SAMPLE_RATE = 24_000
    const val DEFAULT_INLINE_MIME = "audio/L16;codec=pcm;rate=24000"

    /**
     * 把 OpenAI 形状的请求映射成 Gemini `generateContent` 请求体。
     *
     * `speed` 不下发：Gemini `generateContent` 没有语速字段，严格校验会拒绝未知字段。
     * 上游把纯文本当指令；只给正文时模型可能生成文本并返回 400，所以统一加 "Read aloud:"。
     */
    fun buildRequest(model: String, input: String, voice: String?): JsonObject = buildJsonObject {
        put("model", model)
        putJsonArray("contents") {
            addJsonObject {
                put("role", "user")
                putJsonArray("parts") { addJsonObject { put("text", "Read aloud: ${input.trim()}") } }
            }
        }
        putJsonObject("generationConfig") {
            putJsonArray("responseModalities") { add(JsonPrimitive("AUDIO")) }
            putJsonObject("speechConfig") {
                putJsonObject("voiceConfig") {
                    putJsonObject("prebuiltVoiceConfig") {
                        put("voiceName", voice?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_VOICE)
                    }
                }
            }
        }
    }

    /**
     * `{base}/models/{model}:generateContent`，base 允许带或不带 `/v1beta`（或 `/v1`）。
     * 模型 ID 可能带 `models/` 前缀，拼接前剥掉，避免 `/models/models/xxx`。
     */
    fun endpoint(baseUrl: String, model: String): String {
        val raw = baseUrl.trim().trimEnd('/')
        val base = if (raw.endsWith("/v1beta") || raw.endsWith("/v1")) raw else "$raw/v1beta"
        val id = model.trim().removePrefix("models/")
        return "$base/models/$id:generateContent"
    }

    /**
     * 取出音频字节与 MIME。上游业务错误、候选被安全策略中止、只有文本没有 inlineData
     * 或 base64 损坏都抛 [GeminiSpeechException]。
     */
    fun extractAudio(payload: JsonObject): Pair<ByteArray, String> {
        // 纯转换入口也识别 {"error": ...}，与上游 extract_audio 的首段保持一致。
        payload["error"]?.takeIf { it !is JsonNull }?.let { error ->
            val message = (error as? JsonObject)?.string("message") ?: "上游语音合成失败"
            throw GeminiSpeechException(message)
        }
        val candidates = payload["candidates"] as? JsonArray
        if (candidates.isNullOrEmpty()) {
            throw GeminiSpeechException("上游没有返回候选结果（模型可能不是语音合成模型）")
        }
        val candidate = candidates.first() as? JsonObject
            ?: throw GeminiSpeechException("上游响应里没有 content.parts")
        candidate.string("finishReason")?.let { reason ->
            if (reason !in setOf("STOP", "MAX_TOKENS", "FINISH_REASON_UNSPECIFIED")) {
                throw GeminiSpeechException("上游因 $reason 中止了语音合成")
            }
        }
        val parts = (candidate["content"] as? JsonObject)?.get("parts") as? JsonArray
            ?: throw GeminiSpeechException("上游响应里没有 content.parts")
        for (part in parts) {
            val obj = part as? JsonObject ?: continue
            // inlineData 优先；同时兼容 proto 下划线的 inline_data。
            val inline = (obj["inlineData"] ?: obj["inline_data"]) as? JsonObject ?: continue
            val data = inline.string("data") ?: continue
            val bytes = try {
                Base64.getDecoder().decode(data.trim())
            } catch (_: IllegalArgumentException) {
                throw GeminiSpeechException("上游音频不是有效的 base64")
            }
            val mime = inline.string("mimeType") ?: inline.string("mime_type") ?: DEFAULT_INLINE_MIME
            return bytes to mime
        }
        throw GeminiSpeechException("上游响应里没有音频数据（inlineData 缺失）")
    }

    /** 裸 PCM 包成 24kHz 单声道 16bit WAV；已经是 wav/mp3 的原样返回。 */
    fun toPlayable(bytes: ByteArray, mime: String): Pair<ByteArray, String> {
        val lower = mime.lowercase()
        if (lower.contains("wav")) return bytes to "audio/wav"
        if (lower.contains("mpeg") || lower.contains("mp3")) return bytes to "audio/mpeg"
        return wrapWav(bytes, PCM_SAMPLE_RATE) to "audio/wav"
    }

    /** 16bit 单声道 WAV 头（44 字节）+ PCM 数据。 */
    fun wrapWav(pcm: ByteArray, sampleRate: Int = PCM_SAMPLE_RATE): ByteArray {
        val channels: Short = 1
        val bits: Short = 16
        val blockAlign: Short = (channels * bits / 8).toShort()
        val byteRate = sampleRate * blockAlign.toInt()
        val dataLen = pcm.size
        val out = ByteArray(44 + dataLen)
        val buffer = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray(Charsets.US_ASCII))
        buffer.putInt(36 + dataLen)
        buffer.put("WAVE".toByteArray(Charsets.US_ASCII))
        buffer.put("fmt ".toByteArray(Charsets.US_ASCII))
        buffer.putInt(16)
        buffer.putShort(1)
        buffer.putShort(channels)
        buffer.putInt(sampleRate)
        buffer.putInt(byteRate)
        buffer.putShort(blockAlign)
        buffer.putShort(bits)
        buffer.put("data".toByteArray(Charsets.US_ASCII))
        buffer.putInt(dataLen)
        buffer.put(pcm)
        return out
    }

    private fun JsonObject.string(key: String): String? {
        val element = this[key]
        return (element as? JsonPrimitive)?.takeIf { it.isString }?.content
    }

    private inline fun JsonArrayBuilder.addJsonObject(
        block: JsonObjectBuilder.() -> Unit,
    ) {
        add(buildJsonObject(block))
    }
}
