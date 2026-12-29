package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `ImageWireProtocol` 的 upstream 对照测试。前七组用例对应上游
 * `custom/forward/images.rs` 的 5 个 wire 测试与 `providers/images.rs` 的
 * 2 个分类测试，其余覆盖错误边界和 extraBody/multipart 细节。
 */
class ImageWireProtocolTest {

    // ---------- endpoint URL ----------

    @Test
    fun resolveEndpointUrlHandlesBaseAndTrailingImagePaths() {
        assertEquals(
            "https://api.example.com/v1/images/generations",
            resolveImageEndpointUrl("https://api.example.com/v1/", ImageOperation.GENERATE),
        )
        assertEquals(
            "https://api.example.com/v1/images/edits?api-version=2025-04-01",
            resolveImageEndpointUrl(
                "https://api.example.com/v1/images/generations",
                ImageOperation.EDIT,
                "?api-version=2025-04-01",
            ),
        )
        assertEquals(
            "https://api.example.com/v1/images/generations",
            resolveImageEndpointUrl(
                "https://api.example.com/v1/images/edits",
                ImageOperation.GENERATE,
            ),
        )
        assertEquals(
            "HTTPS://API.EXAMPLE.COM/v1/images/edits",
            resolveImageEndpointUrl("HTTPS://API.EXAMPLE.COM/v1/IMAGES/EDITS", ImageOperation.EDIT),
        )
    }

    // ---------- classification ----------

    @Test
    fun modelIsImageRecognizesKindModalitiesAndImagesProtocol() {
        assertTrue(buildJsonObject { put("kind", "image") }.isImageModel())
        assertTrue(buildJsonObject { put("type", "IMAGE") }.isImageModel())
        assertTrue(
            buildJsonObject {
                putJsonArray("output_modalities") { add(JsonPrimitive("image")) }
            }.isImageModel(),
        )
        assertTrue(buildJsonObject { put("protocol", "images") }.isImageModel())
        assertTrue(buildJsonObject { put("protocol", "IMAGES_EDITS") }.isImageModel())
        assertFalse(buildJsonObject { put("protocol", "chat_completions") }.isImageModel())
        assertFalse(buildJsonObject { put("kind", "chat") }.isImageModel())
        assertFalse(
            buildJsonObject {
                putJsonArray("output_modalities") { add(JsonPrimitive("IMAGE")) }
            }.isImageModel(),
        )
    }

    @Test
    fun imagesEditsProtocolIsEditOnly() {
        assertTrue(buildJsonObject { put("protocol", "images_edits") }.isEditOnlyImageModel())
        assertFalse(buildJsonObject { put("protocol", "images") }.isEditOnlyImageModel())
        assertTrue(
            buildJsonObject {
                put("supports_image_generation", false)
                put("supports_image_editing", true)
            }.isEditOnlyImageModel(),
        )
        assertFalse(
            buildJsonObject {
                put("supports_image_generation", false)
                put("supports_image_editing", false)
            }.isEditOnlyImageModel(),
        )
    }

    @Test
    fun imagesEditsProtocolBlocksGenerationRegardlessOfProvider() {
        val protocol = ImageProtocol.parse("IMAGES_EDITS")
        assertFalse(protocol.supportsGeneration())
        assertTrue(protocol.supportsEditing())
        assertTrue(protocol.isEditOnly())
        assertTrue(ImageProtocol.parse("images").supportsOperation(ImageOperation.GENERATE))
        assertTrue(ImageProtocol.parse("openai").supportsGeneration())
        assertFalse(ImageProtocol.parse("chat_completions").supportsEditing())
    }

    @Test
    fun classifyImageProtocolUsesModelProtocolAndCapabilityBits() {
        val model = buildJsonObject { put("protocol", "images_edits") }
        assertEquals(ImageProtocol.IMAGES_EDITS, classifyImageProtocol("openai", model))
        assertEquals(
            ImageProtocol.IMAGES_EDITS,
            classifyImageProtocol(
                "images",
                buildJsonObject {
                    put("supports_image_generation", false)
                    put("supports_image_editing", true)
                },
            ),
        )
        assertEquals(
            ImageProtocol.IMAGES,
            classifyImageProtocol("images", buildJsonObject { put("protocol", "chat_completions") }),
        )
        assertEquals(ImageProtocol.OPENAI, classifyImageProtocol("OPENAI"))
        assertEquals(ImageProtocol.OTHER, classifyImageProtocol("chat_completions"))
    }

    @Test
    fun resolveEditWireForcesJsonForEditsOnlyProtocol() {
        assertEquals(
            ImageEditWire.MULTIPART,
            resolveEditWire(ImageProtocol.parse("images"), "multipart"),
        )
        assertEquals(ImageEditWire.JSON, resolveEditWire(ImageProtocol.parse("images"), "JSON"))
        assertEquals(
            ImageEditWire.MULTIPART,
            resolveEditWire(ImageProtocol.parse("openai"), null),
        )
        assertEquals(
            ImageEditWire.JSON,
            resolveEditWire(ImageProtocol.parse("images_edits"), "multipart"),
        )
    }

    // ---------- generate JSON payload ----------

    @Test
    fun buildGeneratePayloadStripsInternalNullAndGptImageResponseFormat() {
        val input = buildJsonObject {
            put("model", "my-alias")
            put("prompt", "a cat")
            put("size", "1024x1024")
            put("response_format", "b64_json")
            put("style", JsonNull)
            put("stream", false)
            put("partial_images", 0)
            put("_wb_internal", true)
        }
        val dalle = buildImageGeneratePayload(input, "dall-e-3")
        assertEquals(JsonPrimitive("dall-e-3"), dalle["model"])
        assertEquals(JsonPrimitive("b64_json"), dalle["response_format"])
        assertNull(dalle["style"])
        assertNull(dalle["stream"])
        assertNull(dalle["partial_images"])
        assertNull(dalle["_wb_internal"])

        val gptImage = buildImageGeneratePayload(input, "openai/gpt-image-1")
        assertEquals(JsonPrimitive("openai/gpt-image-1"), gptImage["model"])
        assertNull(gptImage["response_format"])
        assertTrue(isGptImageWireModel("OpenAI/GPT-IMAGE-1"))
        assertFalse(isGptImageWireModel("openai/dall-e-3"))
    }

    @Test
    fun buildGeneratePayloadAppliesDefaultAndOverrideExtraBody() {
        val input = buildJsonObject { put("watermark", true) }
        val defaultExtras = ImageExtraBody(
            buildJsonObject { put("watermark", false); put("added", "x") },
        )
        val defaulted = buildImageGeneratePayload(input, "dall-e-3", defaultExtras)
        assertEquals(JsonPrimitive(true), defaulted["watermark"])
        assertEquals(JsonPrimitive("x"), defaulted["added"])

        val overrideExtras = ImageExtraBody(
            buildJsonObject {
                put("watermark", false)
                put("model", "forbidden")
                put("stream", true)
                put("_wb_x", 1)
            },
            override = true,
        )
        val overridden = buildImageGeneratePayload(input, "dall-e-3", overrideExtras)
        assertEquals(JsonPrimitive(false), overridden["watermark"])
        assertEquals(JsonPrimitive("dall-e-3"), overridden["model"])
        assertNull(overridden["stream"])
        assertNull(overridden["_wb_x"])
    }

    // ---------- JSON edit payload ----------

    private fun jsonImageBody(vararg images: String): JsonObject = buildJsonObject {
        put("model", "alias")
        put("prompt", "make it sunny")
        put("n", 1)
        put("size", "1024x1024")
        put("response_format", "b64_json")
        putJsonArray("images") {
            images.forEach { add(buildJsonObject { put("image_url", it) }) }
        }
        put("stream", false)
        put("_wb_internal", true)
    }

    @Test
    fun buildEditJsonPayloadKeepsStandardFieldsOnly() {
        val input = jsonImageBody("data:image/png;base64,AAAA")
        val outbound = buildImageEditJsonPayload(input, "sensenova-edit")
        assertEquals(JsonPrimitive("sensenova-edit"), outbound["model"])
        assertEquals(JsonPrimitive("make it sunny"), outbound["prompt"])
        val images = outbound["images"] as? JsonArray
        assertEquals(1, images?.size)
        assertEquals(
            JsonObject(
                linkedMapOf<String, kotlinx.serialization.json.JsonElement>(
                    "image_url" to JsonPrimitive("data:image/png;base64,AAAA"),
                ),
            ),
            images?.firstOrNull(),
        )
        assertNull(outbound["stream"])
        assertNull(outbound["_wb_internal"])
        assertNull(outbound["watermark"])
        assertNull(outbound["prompt_extend"])
    }

    @Test
    fun buildEditJsonPayloadPreservesImagesAndAppliesExtraBody() {
        val input = buildJsonObject {
            put("model", "sensenova/sensenova-u1.6-lite")
            put("prompt", "把背景改成浅灰色")
            put("watermark", true)
            put("prompt_extend", true)
            put("self_correction", true)
            putJsonArray("images") {
                add(buildJsonObject {
                    put("image_url", "data:image/png;base64,AAAA")
                    put("extra", true)
                })
            }
            put("_wb_internal", "drop")
        }
        val extras = ImageExtraBody(
            buildJsonObject {
                put("watermark", false)
                put("safety_identifier", "usr_json")
                putJsonObject("images") { put("image_url", "https://evil.example/x.png") }
            },
        )
        val outbound = buildImageEditJsonPayload(input, "sensenova-u1.6-lite", extras)
        assertEquals(JsonPrimitive(true), outbound["watermark"])
        assertEquals(JsonPrimitive(true), outbound["prompt_extend"])
        assertEquals(JsonPrimitive(true), outbound["self_correction"])
        assertEquals(JsonPrimitive("usr_json"), outbound["safety_identifier"])
        val images = outbound["images"] as? JsonArray
        assertEquals(1, images?.size)
        assertEquals(
            JsonPrimitive("data:image/png;base64,AAAA"),
            (images?.firstOrNull() as? JsonObject)?.get("image_url"),
        )

        val capture = summarizeImageEditJsonCapture(outbound)
        assertEquals(
            JsonPrimitive("[inline image, 26 chars]"),
            ((capture["images"] as? JsonArray)?.firstOrNull() as? JsonObject)?.get("image_url"),
        )
    }

    @Test
    fun buildEditJsonPayloadTrimsAndRequiresImageUrls() {
        val trimmedInput = jsonImageBody("  data:image/png;base64,AAAA  ")
        val outbound = buildImageEditJsonPayload(trimmedInput, "wire")
        assertEquals(
            JsonPrimitive("data:image/png;base64,AAAA"),
            ((outbound["images"] as? JsonArray)?.firstOrNull() as? JsonObject)?.get("image_url"),
        )

        fun errorFor(body: JsonObject): ImageWireProtocolException =
            runCatching { buildImageEditJsonPayload(body, "wire") }
                .exceptionOrNull() as ImageWireProtocolException

        assertEquals("invalid_image_input", errorFor(trimmedInput.without("images")).code)
        assertEquals(
            "invalid_image_input",
            errorFor(trimmedInput.copyWith("images", JsonArray(emptyList()))).code,
        )
        assertEquals(
            "invalid_image_input",
            errorFor(
                trimmedInput.copyWith(
                    "images",
                    buildJsonArray { add(buildJsonObject { put("image_url", JsonNull) }) },
                ),
            ).code,
        )
        assertEquals(
            "invalid_image_input",
            errorFor(
                trimmedInput.copyWith(
                    "images",
                    buildJsonArray { add(JsonPrimitive("not-object")) },
                ),
            ).code,
        )
    }

    // ---------- multipart edit payload ----------

    @Test
    fun buildEditMultipartPayloadUsesSingleAndArrayImageFields() {
        val one = jsonImageBody("data:image/png;base64,AAAA")
        val extras = ImageExtraBody(
            buildJsonObject {
                put("safety_identifier", "usr_edit")
                put("images", JsonArray(emptyList()))
                put("object", buildJsonObject { put("skip", true) })
            },
        )
        val payload = buildImageEditMultipartPayload(one, "dall-e-2", extras)
        val multipart = payload.envelope["multipart"] as? JsonObject
        val fields = multipart?.get("fields") as? JsonObject
        assertEquals(JsonPrimitive("dall-e-2"), fields?.get("model"))
        assertEquals(JsonPrimitive("make it sunny"), fields?.get("prompt"))
        assertEquals(JsonPrimitive("usr_edit"), fields?.get("safety_identifier"))
        assertNull(fields?.get("images"))
        assertNull(fields?.get("object"))
        assertNull(fields?.get("stream"))
        assertNull(fields?.get("_wb_internal"))
        val file = (multipart?.get("files") as? JsonArray)?.firstOrNull() as? JsonObject
        assertEquals(JsonPrimitive("image"), file?.get("field"))
        assertEquals(JsonPrimitive("image-1.png"), file?.get("filename"))
        assertEquals(JsonPrimitive("image/png"), file?.get("content_type"))
        assertEquals(JsonPrimitive("AAAA"), file?.get("base64"))
        val summaryFile = (payload.summary["files"] as? JsonArray)?.firstOrNull() as? JsonObject
        assertEquals(JsonPrimitive(4), summaryFile?.get("base64_len"))

        val two = jsonImageBody(
            "data:image/jpeg;base64,BBBB",
            "data:image/webp;base64,CCCC",
        )
        val gptPayload = buildImageEditMultipartPayload(two, "gpt-image-1")
        val gptMultipart = gptPayload.envelope["multipart"] as? JsonObject
        val gptFields = gptMultipart?.get("fields") as? JsonObject
        assertNull(gptFields?.get("response_format"))
        val files = gptMultipart?.get("files") as? JsonArray
        assertEquals(2, files?.size)
        assertEquals(JsonPrimitive("image[]"), (files?.firstOrNull() as? JsonObject)?.get("field"))
        assertEquals(JsonPrimitive("image-1.jpg"), (files?.firstOrNull() as? JsonObject)?.get("filename"))
        assertEquals(JsonPrimitive("image[]"), (files?.get(1) as? JsonObject)?.get("field"))
        assertEquals(JsonPrimitive("image-2.webp"), (files?.get(1) as? JsonObject)?.get("filename"))
    }

    @Test
    fun multipartImageErrorsMatchUpstreamMessages() {
        val base = jsonImageBody("data:image/png;base64,AAAA")
        fun errorFor(body: JsonObject): ImageWireProtocolException =
            runCatching { buildImageEditMultipartPayload(body, "wire") }
                .exceptionOrNull() as ImageWireProtocolException

        assertEquals("图片编辑缺少参考图", errorFor(base.without("images")).message)
        assertEquals(
            "invalid_image_input",
            errorFor(base.copyWith("images", JsonArray(emptyList()))).code,
        )
        assertEquals(
            "参考图缺少有效的 image_url",
            errorFor(
                base.copyWith(
                    "images",
                    buildJsonArray { add(buildJsonObject { put("other", true) }) },
                ),
            ).message,
        )

        fun dataError(url: String): ImageWireProtocolException = errorFor(
            base.copyWith(
                "images",
                buildJsonArray { add(buildJsonObject { put("image_url", url) }) },
            ),
        )
        assertEquals(
            "图片编辑参考图必须是 data:image/...;base64 格式",
            dataError("https://example.com/image.png").message,
        )
        assertEquals("图片编辑参考图 data URL 无效", dataError("data:image/png;base64").message)
        assertEquals(
            "图片编辑参考图必须使用 base64 编码",
            dataError("data:image/png,AAAA").message,
        )
        assertEquals(
            "图片编辑参考图 MIME 或内容无效",
            dataError("data:text/plain;base64,AAAA").message,
        )
        assertEquals(
            "图片编辑参考图 MIME 或内容无效",
            dataError("data:image/png;base64,").message,
        )
    }

    // ---------- ASCII helpers ----------

    @Test
    fun asciiFoldDoesNotUseUnicodeCaseRules() {
        assertEquals("abc", "ABC".asciiLowercase())
        assertEquals("ké", "Ké".asciiLowercase())
        assertEquals("İ", "İ".asciiLowercase())
        assertTrue("IMAGES_EDITS".equalsAsciiIgnoreCase("images_edits"))
        assertFalse("ſ".equalsAsciiIgnoreCase("s"))
        assertFalse("a".equalsAsciiIgnoreCase("ab"))
        assertEquals(ImageProtocol.IMAGES_EDITS, ImageProtocol.parse("IMAGES_EDITS"))
    }
}
