package com.agent2api.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/**
 * `POST /v1/audio/speech` 校验后的归一化请求（upstream `api/tts.rs::validate` 产物）。
 *
 * [payload] 是可直接交给转发层的请求体：`model` 已 trim（其余字段原样，包括
 * `input` / `voice` / `speed` 与全部未知扩展字段），键的插入顺序与客户端一致。
 * [model] 是 trim 后的模型名；[input] 是**未 trim** 的原文（trim 由转发层按
 * 协议决定，upstream `custom/forward/tts.rs:113` 在 `tts` 协议侧做）；[voice] /
 * [speed] 缺省或 JSON `null` 时为 `null`。
 */
data class ValidatedSpeechRequest(
    val payload: JsonObject,
    val model: String,
    val input: String,
    val voice: String?,
    val speed: Double?,
)

/**
 * 纯 Kotlin 移植 upstream v3.7.6 `server/src/server/api/tts.rs` 的
 * `POST /v1/audio/speech` 请求校验/归一化契约（含入口 JSON 解析文案）。
 *
 * 只依赖 `kotlinx.serialization.json` 与 [GatewayError]；不做模型解析、选号、
 * 网络或任何有副作用的工作，可在 JVM 单测中直接覆盖。
 *
 * 与 upstream 逐条对齐：
 *  - `model`：字符串 trim 后非空，最多 [MAX_MODEL_CHARS] 个 Unicode 码点；
 *    归一化时把 trim 后的 model 写回 payload。
 *  - `input`：必填字符串；`trim` 后非空；最多 [MAX_INPUT_CHARS] 个码点；
 *    归一化 payload 保留原文不 trim。
 *  - `voice`：可缺省 / `null` / 空串，只要出现且非 `null` 就必须是字符串。
 *  - `speed`：可缺省 / `null`；否则必须是 JSON 数字（数字字符串、布尔、容器都拒绝）
 *    且在 [MIN_SPEED]..[MAX_SPEED]（含端点）内；非有限值（NaN/±Infinity，
 *    只可能来自程序构造的 `JsonPrimitive`）一并拒绝。
 *  - 其余顶层字段（`response_format` / `stream_format` / `instructions` / `seed` /
 *    `_wb_*` 等）原样保留，不注入 `response_format` 默认值。
 *  - 非 JSON 对象 → 400 `"请求体必须是 JSON 对象"`；JSON 解析失败 / 非法
 *    UTF-8 → 400 `"请求体必须是有效 JSON 对象"`（upstream `tts.rs:99`，
 *    与共享的 `parseJsonBody` 文案 `"请求体必须是合法 JSON"` 不同）。
 *  - 所有错误经 [GatewayError.badRequest]：HTTP 400、`type=invalid_request_error`、
 *    无 `code`，与 upstream `GatewayError::bad_request` 的 payload 一致。
 *
 * 字符口径：upstream `str::trim()` / `char::is_whitespace` 是 Unicode
 * `White_Space` 属性，与 Kotlin `String.trim()` / `isBlank()`（Java 口径）在
 * U+0085 与 U+001C..U+001F 上相反，因此这里显式使用 Rust 白空格集合；
 * 长度按码点（`codePointCount`）计数，对齐 Rust `chars().count()`。
 */
object SpeechRequestValidation {
    const val MAX_MODEL_CHARS = 256
    const val MAX_INPUT_CHARS = 20_000
    const val MIN_SPEED = 0.25
    const val MAX_SPEED = 4.0

    /** upstream `tts.rs:99`（JSON 解析失败，含非法 UTF-8）。 */
    const val INVALID_JSON_MESSAGE = "请求体必须是有效 JSON 对象"

    /** upstream `tts.rs:38`（JSON 合法但不是对象）。 */
    const val NOT_OBJECT_MESSAGE = "请求体必须是 JSON 对象"
    const val MODEL_REQUIRED_MESSAGE = "model 必须是非空字符串"
    const val MODEL_TOO_LONG_MESSAGE = "model 最多 $MAX_MODEL_CHARS 个字符"
    const val INPUT_REQUIRED_MESSAGE = "input 是必填字段"
    const val INPUT_NOT_STRING_MESSAGE = "input 必须是字符串"
    const val INPUT_BLANK_MESSAGE = "input 不能为空字符串"
    const val INPUT_TOO_LONG_MESSAGE = "input 最多 $MAX_INPUT_CHARS 个字符"
    const val VOICE_NOT_STRING_MESSAGE = "voice 必须是字符串"
    const val SPEED_INVALID_MESSAGE = "speed 必须是 0.25 ~ 4.0 之间的数字"

    /**
     * 解析并校验原始请求体文本（严格 JSON）。解析失败统一 400 [INVALID_JSON_MESSAGE]，
     * 与 upstream `serde_json::from_slice` 的失败分支一致。
     */
    fun parseAndValidate(bodyText: String): ValidatedSpeechRequest = validate(parse(bodyText))

    /**
     * 解析并校验原始请求体字节：先用严格 UTF-8 解码（非法字节即 400
     * [INVALID_JSON_MESSAGE]，对齐 upstream `serde_json::from_slice` 的输入校验），
     * 再走 [parseAndValidate]。
     */
    fun parseAndValidate(body: ByteArray): ValidatedSpeechRequest =
        parseAndValidate(decodeUtf8Strict(body))

    /** 严格 JSON 解析；失败 → 400 [INVALID_JSON_MESSAGE]。 */
    fun parse(bodyText: String): JsonElement = try {
        GatewayJson.parseToJsonElement(bodyText)
    } catch (_: Exception) {
        throw GatewayError.badRequest(INVALID_JSON_MESSAGE)
    }

    /**
     * 校验并归一化语音合成请求体。失败抛 [GatewayError]（400），顺序与 upstream
     * 一致：model → input → voice → speed。
     */
    fun validate(payload: JsonElement): ValidatedSpeechRequest {
        val objectPayload = payload as? JsonObject
            ?: throw GatewayError.badRequest(NOT_OBJECT_MESSAGE)

        // model：缺失/非字符串/null → 空串 → 必填错误；trim 后写回 payload。
        val model = (objectPayload["model"] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?.rustTrim()
            .orEmpty()
        if (model.isEmpty()) throw GatewayError.badRequest(MODEL_REQUIRED_MESSAGE)
        if (model.codePointLength() > MAX_MODEL_CHARS) {
            throw GatewayError.badRequest(MODEL_TOO_LONG_MESSAGE)
        }

        // input：缺失与「显式 null」是不同错误（必填 vs 必须是字符串）。
        val inputElement = objectPayload["input"]
            ?: throw GatewayError.badRequest(INPUT_REQUIRED_MESSAGE)
        val inputPrimitive = inputElement as? JsonPrimitive
            ?: throw GatewayError.badRequest(INPUT_NOT_STRING_MESSAGE)
        if (!inputPrimitive.isString) throw GatewayError.badRequest(INPUT_NOT_STRING_MESSAGE)
        val input = inputPrimitive.content
        if (input.isRustBlank()) throw GatewayError.badRequest(INPUT_BLANK_MESSAGE)
        if (input.codePointLength() > MAX_INPUT_CHARS) {
            throw GatewayError.badRequest(INPUT_TOO_LONG_MESSAGE)
        }

        // voice：只校验类型；缺失 / null / 空串 / 纯空白都放行，原文不 trim。
        val voiceElement = objectPayload["voice"]
        if (voiceElement != null && voiceElement !is JsonNull) {
            val voicePrimitive = voiceElement as? JsonPrimitive
            if (voicePrimitive == null || !voicePrimitive.isString) {
                throw GatewayError.badRequest(VOICE_NOT_STRING_MESSAGE)
            }
        }
        val voice = (voiceElement as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content

        // speed：null 视为缺省；只认 JSON 数字（布尔/字符串/容器一律拒绝）。
        val speedElement = objectPayload["speed"]
        val speed = if (speedElement == null || speedElement is JsonNull) {
            null
        } else {
            val primitive = speedElement as? JsonPrimitive
            val number = primitive?.takeIf { !it.isString }?.content?.toDoubleOrNull()
            if (number == null || !number.isFinite() ||
                number < MIN_SPEED || number > MAX_SPEED
            ) {
                throw GatewayError.badRequest(SPEED_INVALID_MESSAGE)
            }
            number
        }

        val normalized = objectPayload.copyWith("model", JsonPrimitive(model))
        return ValidatedSpeechRequest(
            payload = normalized,
            model = model,
            input = input,
            voice = voice,
            speed = speed,
        )
    }

    /**
     * upstream `char::is_whitespace` = Unicode `White_Space` 属性（与 Java/Kotlin
     * 口径的差异点：U+0085 属于 Rust 白空格而 Kotlin 不算；U+001C..U+001F 反之）。
     */
    private val RUST_WHITESPACE_CODES: Set<Int> = buildSet {
        addAll(0x09..0x0D)
        add(0x20)
        add(0x85)
        add(0xA0)
        add(0x1680)
        addAll(0x2000..0x200A)
        add(0x2028)
        add(0x2029)
        add(0x202F)
        add(0x205F)
        add(0x3000)
    }

    private fun isRustWhitespace(char: Char): Boolean = char.code in RUST_WHITESPACE_CODES

    private fun String.rustTrim(): String = trim { isRustWhitespace(it) }

    private fun String.isRustBlank(): Boolean = all { isRustWhitespace(it) }

    /** Rust `chars().count()` 按 Unicode 码点计数，不是 UTF-16 码元。 */
    private fun String.codePointLength(): Int = codePointCount(0, length)

    private fun decodeUtf8Strict(body: ByteArray): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(body))
            .toString()
    } catch (_: Exception) {
        throw GatewayError.badRequest(INVALID_JSON_MESSAGE)
    }
}
