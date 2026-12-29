package com.agent2api.provider.openai

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Gemini 语音合成的纯形状转换与音频解码（移植自上游 forward/gemini_tts.rs 的测试）。 */
class GeminiSpeechTest {

    @Test
    fun requestCarriesAudioModalityVoiceAndReadAloudPrefix() {
        val body = GeminiSpeech.buildRequest("gemini-2.5-flash-preview-tts", "你好", "Puck")

        assertEquals("gemini-2.5-flash-preview-tts", body["model"]!!.jsonPrimitive.content)
        val contents = body["contents"]!!.jsonArray
        val part = contents.single().jsonObject["parts"]!!.jsonArray.single().jsonObject
        assertEquals("Read aloud: 你好", part["text"]!!.jsonPrimitive.content)
        val generation = body["generationConfig"]!!.jsonObject
        assertEquals("AUDIO", generation["responseModalities"]!!.jsonArray.single().jsonPrimitive.content)
        val voice = generation["speechConfig"]!!.jsonObject["voiceConfig"]!!.jsonObject
            .get("prebuiltVoiceConfig")!!.jsonObject["voiceName"]!!.jsonPrimitive.content
        assertEquals("Puck", voice)
    }

    @Test
    fun requestNeverEmitsSpeedAndTrimsInput() {
        val generation = GeminiSpeech.buildRequest("m", "  hi  ", null)["generationConfig"]!!.jsonObject

        assertNull(generation["x-speed"])
        assertNull(generation["speed"])
        assertNull(generation["xSpeed"])
        val text = GeminiSpeech.buildRequest("m", "  hi  ", "Kore")["contents"]!!
            .jsonArray.single().jsonObject["parts"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content
        assertEquals("Read aloud: hi", text)
    }

    @Test
    fun requestFallsBackToDefaultVoiceWhenVoiceMissingOrWhitespace() {
        for (voice in listOf(null, "", "   ")) {
            val body = GeminiSpeech.buildRequest("m", "hi", voice)
            val voiceName = body["generationConfig"]!!.jsonObject["speechConfig"]!!.jsonObject
                .get("voiceConfig")!!.jsonObject["prebuiltVoiceConfig"]!!.jsonObject["voiceName"]!!.jsonPrimitive.content
            assertEquals(GeminiSpeech.DEFAULT_VOICE, voiceName)
            assertEquals("Kore", voiceName)
        }
    }

    @Test
    fun endpointAddsVersionPrefixOnceAndStripsModelsPrefix() {
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/m:generateContent",
            GeminiSpeech.endpoint("https://generativelanguage.googleapis.com", "m"),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/m:generateContent",
            GeminiSpeech.endpoint("https://generativelanguage.googleapis.com/v1beta/", "m"),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/m:generateContent",
            GeminiSpeech.endpoint("https://generativelanguage.googleapis.com", " models/m "),
        )
        assertEquals(
            "https://proxy.example.com/gemini/v1/models/m:generateContent",
            GeminiSpeech.endpoint("https://proxy.example.com/gemini/v1/", "m"),
        )
    }

    @Test
    fun extractsInlineDataAudioAndWrapsPcmIntoPlayableWav() {
        val pcm = byteArrayOf(0, 1, 2, 3, 4)
        val data = Base64.getEncoder().encodeToString(pcm)
        val payload = Json.parseToJsonElement(
            """{"candidates":[{"content":{"parts":[{"text":"ignored"},{"inlineData":{"mimeType":"audio/L16;codec=pcm;rate=24000","data":"$data"}}]}}]}""",
        ) as JsonObject

        val (bytes, mime) = GeminiSpeech.extractAudio(payload)
        assertArrayEquals(pcm, bytes)
        assertEquals("audio/L16;codec=pcm;rate=24000", mime)

        val (playable, contentType) = GeminiSpeech.toPlayable(bytes, mime)
        assertEquals("audio/wav", contentType)
        assertEquals(44 + pcm.size, playable.size)
        assertArrayEquals("RIFF".toByteArray(Charsets.US_ASCII), playable.copyOfRange(0, 4))
        assertArrayEquals("WAVE".toByteArray(Charsets.US_ASCII), playable.copyOfRange(8, 12))
        assertArrayEquals("fmt ".toByteArray(Charsets.US_ASCII), playable.copyOfRange(12, 16))
        assertArrayEquals("data".toByteArray(Charsets.US_ASCII), playable.copyOfRange(36, 40))
        val buffer = ByteBuffer.wrap(playable).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + pcm.size, buffer.getInt(4))
        assertEquals(1, buffer.getShort(20).toInt())
        assertEquals(1, buffer.getShort(22).toInt())
        assertEquals(24_000, buffer.getInt(24))
        assertEquals(48_000, buffer.getInt(28))
        assertEquals(2, buffer.getShort(32).toInt())
        assertEquals(16, buffer.getShort(34).toInt())
        assertEquals(pcm.size, buffer.getInt(40))
        assertArrayEquals(pcm, playable.copyOfRange(44, playable.size))
    }

    @Test
    fun extractsSnakeCaseInlineDataAndDefaultsMime() {
        val pcm = byteArrayOf(10, 20, 30)
        val data = Base64.getEncoder().encodeToString(pcm)
        val payload = Json.parseToJsonElement(
            """{"candidates":[{"finishReason":"STOP","content":{"parts":[{"inline_data":{"data":"$data"}}]}}]}""",
        ) as JsonObject

        val (bytes, mime) = GeminiSpeech.extractAudio(payload)

        assertArrayEquals(pcm, bytes)
        assertEquals(GeminiSpeech.DEFAULT_INLINE_MIME, mime)
    }

    @Test
    fun toPlayableKeepsExistingWavAndMp3BytesUntouched() {
        val wav = byteArrayOf(1, 2, 3, 4)
        val (wavBytes, wavType) = GeminiSpeech.toPlayable(wav, "audio/WAV; charset=binary")
        assertEquals("audio/wav", wavType)
        assertArrayEquals(wav, wavBytes)

        val mp3 = byteArrayOf(5, 6, 7, 8)
        val (mp3Bytes, mp3Type) = GeminiSpeech.toPlayable(mp3, "audio/mpeg; codecs=mp3")
        assertEquals("audio/mpeg", mp3Type)
        assertArrayEquals(mp3, mp3Bytes)
    }

    @Test
    fun rejectsEmptyCandidatesSafetyBlockTextOnlyAndMissingInlineData() {
        assertExtractError("""{"candidates":[]}""", "候选")
        assertExtractError("""{"candidates":[{"finishReason":"SAFETY"}]}""", "SAFETY")
        assertExtractError("""{"candidates":[{"content":{"parts":[{"text":"hi"}]}}]}""", "inlineData")
        assertExtractError("""{"candidates":[{"content":{"parts":[{"inlineData":{"mimeType":"audio/wav"}}]}}]}""", "inlineData")
    }

    @Test
    fun rejectsInvalidBase64AndTopLevelError() {
        assertExtractError(
            """{"candidates":[{"content":{"parts":[{"inlineData":{"data":"%%%not-base64%%%"}}]}}]}""",
            "base64",
        )
        assertExtractError("""{"error":{"message":"bad audio request"}}""", "bad audio request")
    }

    @Test
    fun wrapWavAcceptsCustomSampleRate() {
        val wav = GeminiSpeech.wrapWav(byteArrayOf(9, 8), 16_000)

        val buffer = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(16_000, buffer.getInt(24))
        assertEquals(32_000, buffer.getInt(28))
        assertEquals(2, buffer.getInt(40))
        assertTrue(wav.size == 46)
    }

    private fun assertExtractError(json: String, expectedMessagePart: String) {
        val payload = Json.parseToJsonElement(json) as JsonObject
        try {
            GeminiSpeech.extractAudio(payload)
            fail("应当抛 GeminiSpeechException")
        } catch (error: GeminiSpeechException) {
            assertTrue(
                "错误信息应包含 '$expectedMessagePart'，实际为 '${error.message}'",
                error.message.orEmpty().contains(expectedMessagePart),
            )
        }
    }
}
