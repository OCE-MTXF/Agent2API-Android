package com.agent2api.http

import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** 图片编辑：multipart / JSON 两种入口、参考图归一、差异提示与 501 回退。 */
class ImageEditEndpointsTest {

    @Test
    fun multipartUploadNormalizesImageAndPassesThrough() = testApplication {
        val stats = RecordingStats()
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider, stats = stats), ServerConfig()) }

        val response = client.post("/v1/images/edits") {
            header("x-api-key", "sk-test")
            setBody(
                MultiPartFormDataContent(
                    formData {
                        append("model", "gpt-test")
                        append("prompt", "把背景换成蓝色")
                        append(
                            "image",
                            pngBytes(2, 3),
                            Headers.build {
                                append(HttpHeaders.ContentType, "image/png")
                                append(HttpHeaders.ContentDisposition, "filename=\"a.png\"")
                            },
                        )
                    },
                ),
            )
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("\"b64_json\":\"iVBORw0KGgo=\""))
        val payload = provider.lastImageEditPayload!!
        val images = payload["images"] as JsonArray
        assertEquals(1, images.size)
        val url = ((images[0] as JsonObject)["image_url"] as JsonPrimitive).content
        assertTrue(url.startsWith("data:image/png;base64,"))
        assertEquals("images_edits", stats.stats.single().protocol)
    }

    @Test
    fun multipartWithoutPromptIsRejected() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.post("/v1/images/edits") {
            header("x-api-key", "sk-test")
            setBody(
                MultiPartFormDataContent(
                    formData {
                        append("model", "gpt-test")
                        append(
                            "image",
                            pngBytes(1, 1),
                            Headers.build { append(HttpHeaders.ContentType, "image/png") },
                        )
                    },
                ),
            )
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertTrue(response.bodyAsText().contains("prompt 必须是非空字符串"))
    }

    @Test
    fun multipartRejectsMaskUnknownFieldAndNonImage() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        suspend fun status(extra: Pair<String, ByteArray>, mime: String): HttpStatusCode =
            client.post("/v1/images/edits") {
                header("x-api-key", "sk-test")
                setBody(
                    MultiPartFormDataContent(
                        formData {
                            append("model", "gpt-test")
                            append("prompt", "猫")
                            append(extra.first, extra.second, Headers.build { append(HttpHeaders.ContentType, mime) })
                        },
                    ),
                )
            }.status

        assertEquals(HttpStatusCode.BadRequest, status("mask" to pngBytes(1, 1), "image/png"))
        assertEquals(HttpStatusCode.BadRequest, status("seed" to "1".toByteArray(), "text/plain"))
        assertEquals(HttpStatusCode.BadRequest, status("image" to "hello".toByteArray(), "image/png"))
    }

    @Test
    fun jsonAcceptsDataUrlAndRejectsExternalUrl() = testApplication {
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val ok = client.post("/v1/images/edits") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","prompt":"猫","images":[{"image_url":"${dataUrl()}"}]}""")
        }
        assertEquals(HttpStatusCode.OK, ok.status)
        val images = provider.lastImageEditPayload!!["images"] as JsonArray
        assertTrue(((images[0] as JsonObject)["image_url"] as JsonPrimitive).content.startsWith("data:image/png;base64,"))

        val external = client.post("/v1/images/edits") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","prompt":"猫","images":[{"image_url":"https://example.com/a.png"}]}""")
        }
        assertEquals(HttpStatusCode.BadRequest, external.status)
        assertTrue(external.bodyAsText().contains("暂不支持外链参考图"))
    }

    @Test
    fun jsonRejectsMissingImagesOrModel() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        suspend fun status(body: String): HttpStatusCode = client.post("/v1/images/edits") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody(body)
        }.status

        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","prompt":"猫","images":[]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"prompt":"猫","images":[{"image_url":"${dataUrl()}"}]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","prompt":"猫","images":[{"file_id":"x"}]}"""))
    }

    @Test
    fun unsupportedProviderReturns501() = testApplication {
        val provider = FakeProvider().apply { imageEditingSupported = false }
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/images/edits") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","prompt":"猫","images":[{"image_url":"${dataUrl()}"}]}""")
        }

        assertEquals(HttpStatusCode.NotImplemented, response.status)
        assertTrue(response.bodyAsText().contains("不支持图片编辑（Images）接口"))
    }

    @Test
    fun unsupportedContentTypeIsRejected() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.post("/v1/images/edits") {
            contentType(ContentType.Text.Plain)
            header("x-api-key", "sk-test")
            setBody("hello")
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertTrue(response.bodyAsText().contains("图片编辑请使用 multipart/form-data"))
    }

    // ───────────────────────── 帮助方法 ─────────────────────────

    /** 构造一张只含 IHDR 的最小 PNG（本网关只校验魔数与边长，不校验 CRC）。 */
    private fun pngBytes(width: Int, height: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        out.write(byteArrayOf(0, 0, 0, 13))
        out.write("IHDR".toByteArray(Charsets.US_ASCII))
        fun int(value: Int) = byteArrayOf(
            (value ushr 24).toByte(),
            (value ushr 16).toByte(),
            (value ushr 8).toByte(),
            value.toByte(),
        )
        out.write(int(width))
        out.write(int(height))
        out.write(byteArrayOf(8, 2, 0, 0, 0))
        out.write(byteArrayOf(0, 0, 0, 0))
        return out.toByteArray()
    }

    private fun dataUrl(): String = "data:image/png;base64," + Base64.getEncoder().encodeToString(pngBytes(2, 3))
}
