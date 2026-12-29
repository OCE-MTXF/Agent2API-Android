package com.agent2api.core

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Upstream v3.7.6 `api/tts.rs` speech request validation contract port tests
 * (validate + entry JSON parse messages + exact 400 error envelope).
 */
class SpeechRequestValidationTest {

    // ───────────────────────── helpers ─────────────────────────

    private fun json(text: String) = GatewayJson.parseToJsonElement(text)

    private fun validated(text: String) = SpeechRequestValidation.validate(json(text))

    private fun stringField(request: ValidatedSpeechRequest, key: String): String? =
        (request.payload[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun badRequest(block: () -> Unit): GatewayError =
        assertThrows(GatewayError::class.java) { block() }

    /** upstream `GatewayError::bad_request` → 400 / invalid_request_error / 无 code。 */
    private fun assertBadRequest(text: String, message: String) {
        val error = badRequest { validated(text) }
        assertBadRequestEnvelope(error, message)
    }

    private fun assertBadRequestElement(element: kotlinx.serialization.json.JsonElement, message: String) {
        val error = badRequest { SpeechRequestValidation.validate(element) }
        assertBadRequestEnvelope(error, message)
    }

    private fun assertBadRequestEnvelope(error: GatewayError, message: String) {
        assertEquals(400, error.status)
        assertEquals("invalid_request_error", error.errorType)
        assertNull(error.code)
        assertEquals(message, error.message)
        val payload = error.payload(nowMs = 0L)
        val errorBody = payload["error"] as JsonObject
        assertEquals(setOf("message", "type"), errorBody.keys)
        assertEquals(message, (errorBody["message"] as JsonPrimitive).content)
        assertEquals("invalid_request_error", (errorBody["type"] as JsonPrimitive).content)
    }

    // ───────────────────────── happy path ─────────────────────────

    @Test
    fun acceptsOpenAiShapeTrimsModelAndReturnsNormalizedPayload() {
        val request = validated(
            """{"model":"  gemini-2.5-flash-preview-tts  ","input":"你好","voice":"Kore","speed":1.2}""",
        )
        assertEquals("gemini-2.5-flash-preview-tts", request.model)
        assertEquals("你好", request.input)
        assertEquals("Kore", request.voice)
        assertEquals(1.2, request.speed!!, 0.0)
        assertEquals("gemini-2.5-flash-preview-tts", stringField(request, "model"))
        assertEquals("你好", stringField(request, "input"))
        assertEquals("Kore", stringField(request, "voice"))
        assertEquals("1.2", (request.payload["speed"] as JsonPrimitive).content)
    }

    @Test
    fun trimsOnlyRustUnicodeWhitespaceFromModel() {
        // U+3000 / U+00A0 / U+2003 / U+0085 都是 Rust White_Space；Kotlin trim 不会去掉 U+0085。
        val payload = buildJsonObject {
            put("model", "\u3000\u00A0gemini\u2003\u0085")
            put("input", "hi")
        }
        val request = SpeechRequestValidation.validate(payload)
        assertEquals("gemini", request.model)
        assertEquals("gemini", stringField(request, "model"))
    }

    @Test
    fun keepsInputAndVoiceUntrimmedInNormalizedPayload() {
        val request = validated("""{"model":"m","input":"  hello  ","voice":"  Kore  "}""")
        assertEquals("  hello  ", request.input)
        assertEquals("  hello  ", stringField(request, "input"))
        assertEquals("  Kore  ", request.voice)
        assertEquals("  Kore  ", stringField(request, "voice"))
    }

    @Test
    fun countsModelLengthInCodePointsNotUtf16Units() {
        val emoji = "\uD83D\uDE00" // 😀 = 1 code point, 2 UTF-16 units
        assertEquals(256, SpeechRequestValidation.MAX_MODEL_CHARS)
        val ok = validated("""{"model":"${emoji.repeat(256)}","input":"hi"}""")
        assertEquals(emoji.repeat(256), ok.model)
        val bad = emoji.repeat(257)
        assertBadRequest("""{"model":"$bad","input":"hi"}""", "model 最多 256 个字符")
    }

    @Test
    fun countsInputLengthInCodePointsNotUtf16Units() {
        val emoji = "\uD83D\uDE00"
        assertEquals(20_000, SpeechRequestValidation.MAX_INPUT_CHARS)
        val ok = validated("""{"model":"m","input":"${emoji.repeat(20_000)}"}""")
        assertEquals(emoji.repeat(20_000), ok.input)
        val bad = emoji.repeat(20_001)
        assertBadRequest("""{"model":"m","input":"$bad"}""", "input 最多 20000 个字符")
    }

    @Test
    fun acceptsInputThatKotlinConsidersWhitespaceButRustDoesNot() {
        // U+001C（Java 视为空白，Rust White_Space 不含）→ upstream trim 后非空，放行。
        val payload = buildJsonObject { put("model", "m"); put("input", "\u001C") }
        val request = SpeechRequestValidation.validate(payload)
        assertEquals("\u001C", request.input)
    }

    @Test
    fun preservesUnknownExtensionFieldsAndNeverInjectsResponseFormat() {
        val text = """
            {"model":"m","input":"hi","response_format":"opus","stream_format":"sse",
             "instructions":"x","seed":7,"flag":false,"none":null,
             "_wb_route_group_id":"g","nested":{"a":[1,null,true]}}
        """.trimIndent()
        val request = validated(text)
        assertEquals("opus", stringField(request, "response_format"))
        assertEquals("sse", stringField(request, "stream_format"))
        assertEquals("x", stringField(request, "instructions"))
        assertEquals("7", (request.payload["seed"] as JsonPrimitive).content)
        assertEquals("false", (request.payload["flag"] as JsonPrimitive).content)
        assertEquals(JsonNull, request.payload["none"])
        assertEquals("g", stringField(request, "_wb_route_group_id"))
        assertEquals((json(text) as JsonObject)["nested"], request.payload["nested"])
        assertFalse(request.payload.containsKey("format")) // 不注入任何默认字段
        // 只有 model 被 trim 替换，其余键值与顺序原样保留。
        val original = json(text) as JsonObject
        assertEquals(original.keys, request.payload.keys)
        assertEquals(original.size, request.payload.size)
    }

    @Test
    fun preservesFieldInsertionOrderAndDoesNotMutateOriginalPayload() {
        val payload = buildJsonObject {
            put("model", "  m  ")
            put("input", "hi")
            put("voice", "Kore")
            put("speed", 1.5)
            put("response_format", "wav")
        }
        val request = SpeechRequestValidation.validate(payload)
        assertEquals(listOf("model", "input", "voice", "speed", "response_format"), request.payload.keys.toList())
        // 原 payload 不被改动：model 仍是未 trim 的原文。
        assertEquals("  m  ", (payload["model"] as JsonPrimitive).content)
        assertTrue(payload !== request.payload)
    }

    // ───────────────────────── model errors ─────────────────────────

    @Test
    fun rejectsMissingBlankNullOrNonStringModel() {
        val message = "model 必须是非空字符串"
        assertBadRequest("""{"input":"hi"}""", message)
        assertBadRequest("""{"model":"   ","input":"hi"}""", message)
        assertBadRequest("""{"model":"\u3000","input":"hi"}""", message)
        assertBadRequest("""{"model":"\u0085","input":"hi"}""", message)
        assertBadRequest("""{"model":null,"input":"hi"}""", message)
        assertBadRequest("""{"model":123,"input":"hi"}""", message)
        assertBadRequest("""{"model":true,"input":"hi"}""", message)
        assertBadRequest("""{"model":[],"input":"hi"}""", message)
        assertBadRequest("""{"model":{},"input":"hi"}""", message)
    }

    @Test
    fun rejectsModelLongerThan256CodePoints() {
        assertBadRequest("""{"model":"${"m".repeat(257)}","input":"hi"}""", "model 最多 256 个字符")
    }

    // ───────────────────────── input errors ─────────────────────────

    @Test
    fun distinguishesMissingInputFromNonStringInput() {
        assertBadRequest("""{"model":"m"}""", "input 是必填字段")
        // 显式 null / 数字 / 布尔 / 容器 → 「必须是字符串」。
        assertBadRequest("""{"model":"m","input":null}""", "input 必须是字符串")
        assertBadRequest("""{"model":"m","input":1}""", "input 必须是字符串")
        assertBadRequest("""{"model":"m","input":true}""", "input 必须是字符串")
        assertBadRequest("""{"model":"m","input":[]}""", "input 必须是字符串")
        assertBadRequest("""{"model":"m","input":{}}""", "input 必须是字符串")
    }

    @Test
    fun rejectsBlankInputIncludingRustOnlyWhitespace() {
        val message = "input 不能为空字符串"
        assertBadRequest("""{"model":"m","input":""}""", message)
        assertBadRequest("""{"model":"m","input":"   "}""", message)
        assertBadRequest("""{"model":"m","input":"\t\n"}""", message)
        assertBadRequest("""{"model":"m","input":"\u3000\u00A0"}""", message)
        assertBadRequest("""{"model":"m","input":"\u0085"}""", message)
    }

    @Test
    fun acceptsInputAtExactlyTwentyThousandCodePoints() {
        val ok = validated("""{"model":"m","input":"${"a".repeat(20_000)}"}""")
        assertEquals("a".repeat(20_000), ok.input)
    }

    @Test
    fun rejectsInputLongerThanTwentyThousandCodePoints() {
        assertBadRequest("""{"model":"m","input":"${"a".repeat(20_001)}"}""", "input 最多 20000 个字符")
    }

    // ───────────────────────── voice ─────────────────────────

    @Test
    fun voiceIsOptionalAndMayBeNullEmptyOrWhitespace() {
        val missing = validated("""{"model":"m","input":"hi"}""")
        assertNull(missing.voice)
        assertFalse(missing.payload.containsKey("voice"))

        val explicitNull = validated("""{"model":"m","input":"hi","voice":null}""")
        assertNull(explicitNull.voice)
        assertEquals(JsonNull, explicitNull.payload["voice"])

        val empty = validated("""{"model":"m","input":"hi","voice":""}""")
        assertEquals("", empty.voice)
        assertEquals("", stringField(empty, "voice"))

        val whitespace = validated("""{"model":"m","input":"hi","voice":"   "}""")
        assertEquals("   ", whitespace.voice)
    }

    @Test
    fun rejectsNonStringVoice() {
        val message = "voice 必须是字符串"
        assertBadRequest("""{"model":"m","input":"hi","voice":1}""", message)
        assertBadRequest("""{"model":"m","input":"hi","voice":true}""", message)
        assertBadRequest("""{"model":"m","input":"hi","voice":[]}""", message)
        assertBadRequest("""{"model":"m","input":"hi","voice":{}}""", message)
    }

    // ───────────────────────── speed ─────────────────────────

    @Test
    fun speedIsOptionalOrNullAndAcceptsNumbersWithinBounds() {
        val missing = validated("""{"model":"m","input":"hi"}""")
        assertNull(missing.speed)
        assertFalse(missing.payload.containsKey("speed"))

        val explicitNull = validated("""{"model":"m","input":"hi","speed":null}""")
        assertNull(explicitNull.speed)
        assertEquals(JsonNull, explicitNull.payload["speed"])

        listOf(0.25, 4.0, 4, 1, 0.5, 2.5, 1.2, 0.2500001, 3.9999999).forEach { speed ->
            val request = validated("""{"model":"m","input":"hi","speed":$speed}""")
            assertEquals(speed.toDouble(), request.speed!!, 0.0)
        }
    }

    @Test
    fun rejectsSpeedOutsideRangeOrNonNumber() {
        val message = "speed 必须是 0.25 ~ 4.0 之间的数字"
        listOf(0.2499, 4.0001, 0, -1, 9, 1000).forEach { speed ->
            assertBadRequest("""{"model":"m","input":"hi","speed":$speed}""", message)
        }
        // 数字字符串 / 布尔 / 容器都不算 JSON number。
        assertBadRequest("""{"model":"m","input":"hi","speed":"1.0"}""", message)
        assertBadRequest("""{"model":"m","input":"hi","speed":true}""", message)
        assertBadRequest("""{"model":"m","input":"hi","speed":false}""", message)
        assertBadRequest("""{"model":"m","input":"hi","speed":[]}""", message)
        assertBadRequest("""{"model":"m","input":"hi","speed":{}}""", message)
    }

    @Test
    fun rejectsNonFiniteProgrammaticSpeed() {
        // JSON 文本无法产生 NaN/Infinity；程序构造的 JsonPrimitive 可能带非有限值，
        // Rust serde_json::Number 也装不下，因此必须拒绝（不能让两个比较都为 false 溜过去）。
        val message = "speed 必须是 0.25 ~ 4.0 之间的数字"
        listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY).forEach { speed ->
            val payload = buildJsonObject {
                put("model", "m")
                put("input", "hi")
                put("speed", speed)
            }
            assertBadRequestElement(payload, message)
        }
    }

    // ───────────────────────── non-object payloads ─────────────────────────

    @Test
    fun rejectsNonObjectPayloads() {
        val message = "请求体必须是 JSON 对象"
        assertBadRequestElement(json("[1,2]"), message)
        assertBadRequestElement(json("\"hello\""), message)
        assertBadRequestElement(json("123"), message)
        assertBadRequestElement(json("null"), message)
        assertBadRequestElement(json("true"), message)
    }

    // ───────────────────────── entry JSON parse contract ─────────────────────────

    @Test
    fun parseAndValidateRejectsMalformedJsonWithSpeechSpecificMessage() {
        val message = "请求体必须是有效 JSON 对象"
        listOf("", "{", "{\"model\":}", "not json", "{\"a\":1} trailing").forEach { text ->
            val error = badRequest { SpeechRequestValidation.parseAndValidate(text) }
            assertBadRequestEnvelope(error, message)
        }
    }

    @Test
    fun parseAndValidateRejectsNonObjectJsonWithObjectMessage() {
        val error = badRequest { SpeechRequestValidation.parseAndValidate("[1]") }
        assertBadRequestEnvelope(error, "请求体必须是 JSON 对象")
    }

    @Test
    fun parseAndValidateRejectsInvalidUtf8Bytes() {
        val message = "请求体必须是有效 JSON 对象"
        listOf(
            byteArrayOf(0x7B, 0xC3.toByte(), 0x28, 0x7D), // {"�(}
            byteArrayOf(0x7B, 0x80.toByte(), 0x7D),        // lone continuation byte
            byteArrayOf(0x7B, 0xED.toByte(), 0xA0.toByte(), 0x80.toByte(), 0x7D), // surrogate CESU-8
        ).forEach { bytes ->
            val error = badRequest { SpeechRequestValidation.parseAndValidate(bytes) }
            assertBadRequestEnvelope(error, message)
        }
    }

    @Test
    fun parseAndValidateAcceptsValidUtf8JsonBytes() {
        val bytes = """{"model":" m ","input":"你好","voice":"Kore"}""".toByteArray(Charsets.UTF_8)
        val request = SpeechRequestValidation.parseAndValidate(bytes)
        assertEquals("m", request.model)
        assertEquals("你好", request.input)
        assertEquals("Kore", request.voice)
    }

    // ───────────────────────── validation order ─────────────────────────

    @Test
    fun validationOrderIsModelThenInputThenVoiceThenSpeed() {
        assertBadRequest("""{"model":"","input":"","voice":1,"speed":9}""", "model 必须是非空字符串")
        assertBadRequest("""{"model":"m","input":1,"voice":1,"speed":9}""", "input 必须是字符串")
        assertBadRequest("""{"model":"m","input":"","voice":1,"speed":9}""", "input 不能为空字符串")
        assertBadRequest("""{"model":"m","input":"hi","voice":1,"speed":9}""", "voice 必须是字符串")
        assertBadRequest("""{"model":"m","input":"hi","speed":9}""", "speed 必须是 0.25 ~ 4.0 之间的数字")
    }
}
