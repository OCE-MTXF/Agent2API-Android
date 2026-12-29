package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Images 上游线协议规则 —— 上游 v3.7.6 `core/providers/images.rs` 与
 * `core/providers/custom/forward/images.rs` 的纯 Kotlin 移植。
 *
 * 这里只做无 IO 的规则判定与出站 payload 归一：
 *  - `images` 可生成/编辑，`images_edits` 只编辑；
 *  - 上游 endpoint 会剥掉 baseUrl 末尾已有的 `/images/generations|/images/edits`，再拼目标 path；
 *  - 生成/JSON 编辑统一剥离 `_wb_*`、null、`stream`、`partial_images`，`gpt-image*` 还会剥离
 *    `response_format`；
 *  - JSON 编辑保留/重建 `images[].image_url`；multipart 编辑把 data URL 拆成标准 form 文件；
 *  - `extraBody` 与上游 ProviderQuirks 相同：default 只补缺失/null，override 强制覆盖。
 *
 * 纯 Kotlin + kotlinx.serialization.json；无 Android / HTTP / 数据库依赖。
 * 当前 Android 还没有把 [ImageProtocol.IMAGES_EDITS] 接入 provider/endpoint/UI；
 * 本模块先作为可验证 pure core，之后由共享文件 owner 接线。
 */

/** 客户端侧的图片操作。 */
enum class ImageOperation {
    GENERATE,
    EDIT;

    /** 自定义上游 path（不含 `/v1` 前缀；上游 baseUrl 通常已带版本）。 */
    fun path(): String = if (this == EDIT) "/images/edits" else "/images/generations"

    /** 遥测/日志中的上游协议标签。 */
    fun protocolLabel(): String = if (this == EDIT) "images_edits" else "images_generations"

    /** 协议不支持当前操作时的 Gateway error code。 */
    fun unsupportedCode(): String =
        if (this == EDIT) "image_editing_not_supported" else "image_generation_not_supported"
}

/** Images 相关协议的分类结果；[OPENAI] 是 Android 当前 provider 的缺省图片协议。 */
enum class ImageProtocol {
    OPENAI,
    IMAGES,
    IMAGES_EDITS,
    OTHER;

    /** `images_edits` 明确不能生成；`images` 和 Android 现有 `openai` 都可生成。 */
    fun supportsGeneration(): Boolean = this == OPENAI || this == IMAGES

    /** `images`、`images_edits` 与现有 `openai` 都可编辑。 */
    fun supportsEditing(): Boolean = this != OTHER

    /** 上游 `model_is_edit_only` 的协议口径：只有 `images_edits` 只改图。 */
    fun isEditOnly(): Boolean = this == IMAGES_EDITS

    fun supportsOperation(operation: ImageOperation): Boolean = when (operation) {
        ImageOperation.GENERATE -> supportsGeneration()
        ImageOperation.EDIT -> supportsEditing()
    }

    companion object {
        /** ASCII 不区分大小写解析；未识别值不猜协议，返回 [OTHER]。 */
        fun parse(raw: String?): ImageProtocol {
            val value = raw?.trim()?.asciiLowercase() ?: return OTHER
            return when (value) {
                "openai" -> OPENAI
                "images" -> IMAGES
                "images_edits" -> IMAGES_EDITS
                else -> OTHER
            }
        }
    }
}

/** 上游 `imagesEditStyle` 的两种出站形态。 */
enum class ImageEditStyle {
    MULTIPART,
    JSON;

    companion object {
        /** 读侧容错：只有明确 `json` 才是 JSON；其余（含空值）均为上游默认 multipart。 */
        fun parseTolerant(raw: String?): ImageEditStyle =
            if (raw?.trim()?.equalsAsciiIgnoreCase("json") == true) JSON else MULTIPART
    }
}

/** 编辑请求应使用的上游 wire 形态：`images_edits` 协议强制 JSON。 */
enum class ImageEditWire { JSON, MULTIPART }

/** 纯协议错误；HTTP 层通常应映射成 400 + [code]。 */
class ImageWireProtocolException(
    message: String,
    val code: String,
) : IllegalArgumentException(message)

/** `ProviderQuirks.extraBody` 在本模块需要的最小形态。 */
data class ImageExtraBody(
    val fields: JsonObject = JsonObject(emptyMap()),
    val override: Boolean = false,
) {
    companion object {
        /** 与上游 `ProviderQuirks::from_provider` 相同的防御性提取：trim key、跳过空/受保护 key。 */
        fun fromProvider(provider: JsonObject?): ImageExtraBody {
            val raw = provider ?: return ImageExtraBody()
            val out = LinkedHashMap<String, JsonElement>()
            for ((rawKey, value) in raw) {
                val key = rawKey.trim()
                if (key.isEmpty() || key.isProtectedExtraBodyKey()) continue
                out[key] = value
            }
            val override = raw.str("extraBodyMode")?.trim()
                ?.equals("override", ignoreCase = true) == true
            return ImageExtraBody(JsonObject(out), override)
        }
    }

    /** JSON 顶层注入；protected key 永远跳过。 */
    fun applyTo(body: JsonObject): JsonObject {
        if (fields.isEmpty()) return body
        val out = LinkedHashMap<String, JsonElement>(body)
        for ((key, value) in fields) {
            if (key.isProtectedExtraBodyKey()) continue
            if (override || !out.containsKey(key) || out[key] is JsonNull) out[key] = value
        }
        return JsonObject(out)
    }

    /** multipart 标量字段注入；文件字段和 protected key 跳过，非标量不注入。 */
    fun applyToMultipartFields(fields: LinkedHashMap<String, JsonElement>) {
        for ((key, value) in this.fields) {
            if (key.isProtectedExtraBodyKey() || key == "images" || key == "image" || key == "image[]") {
                continue
            }
            val isScalar = value is JsonPrimitive && value !is JsonNull
            if (!isScalar) continue
            if (override || !fields.containsKey(key) || fields[key] is JsonNull) fields[key] = value
        }
    }
}

/**
 * 上游模型分类口径。`model` 参数直接接收 capability JSON；`providerProtocol` 是
 * Android provider 级 `upstreamProtocol`。模型级 protocol 优先，能力位可进一步判 edit-only。
 */
fun classifyImageProtocol(
    providerProtocol: String?,
    model: JsonObject? = null,
): ImageProtocol {
    val modelProtocol = ImageProtocol.parse(model?.str("protocol"))
    val protocol = if (modelProtocol == ImageProtocol.OTHER) {
        ImageProtocol.parse(providerProtocol)
    } else {
        modelProtocol
    }
    return if (model != null && model.isEditOnlyImageModel()) {
        ImageProtocol.IMAGES_EDITS
    } else {
        protocol
    }
}

/** 上游 `model_is_image`：kind/type、output_modalities、images* 协议或显式能力位。 */
fun JsonObject.isImageModel(): Boolean {
    val kind = str("kind") ?: str("type")
    if (kind?.equals("image", ignoreCase = true) == true) return true
    val modalities = (this["output_modalities"] as? JsonArray)?.mapNotNull {
        (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
    }
    if (modalities?.any { it == "image" } == true) return true
    val protocol = str("protocol")
    if (protocol != null && (protocol.equalsAsciiIgnoreCase("images") ||
            protocol.equalsAsciiIgnoreCase("images_edits"))) {
        return true
    }
    return bool("supports_image_generation") == true || bool("supports_image_editing") == true
}

/** 上游 `model_is_edit_only`：`images_edits` 协议，或显式“不可生成但可编辑”。 */
fun JsonObject.isEditOnlyImageModel(): Boolean {
    if (str("protocol")?.equalsAsciiIgnoreCase("images_edits") == true) return true
    return bool("supports_image_generation") == false && bool("supports_image_editing") == true
}

/** `images_edits` 强制 JSON；否则由配置决定。 */
fun resolveEditWire(protocol: ImageProtocol, editStyle: String?): ImageEditWire {
    if (protocol.isEditOnly()) return ImageEditWire.JSON
    return if (ImageEditStyle.parseTolerant(editStyle) == ImageEditStyle.JSON) {
        ImageEditWire.JSON
    } else {
        ImageEditWire.MULTIPART
    }
}

/** 上游 endpoint 归一：剥掉末尾已有 images path 后追加目标 path 和 URL suffix。 */
fun resolveImageEndpointUrl(baseUrl: String, operation: ImageOperation, urlSuffix: String = ""): String {
    val trimmed = baseUrl.trim().trimEnd('/')
    val lower = trimmed.asciiLowercase()
    val base = when {
        lower.endsWith("/images/generations") ->
            trimmed.substring(0, trimmed.length - "/images/generations".length)
        lower.endsWith("/images/edits") ->
            trimmed.substring(0, trimmed.length - "/images/edits".length)
        else -> trimmed
    }
    return base + operation.path() + urlSuffix
}

/** 上游 `is_gpt_image_model`：最后一段路径 ASCII lower 后以 `gpt-image` 开头。 */
fun isGptImageWireModel(model: String): Boolean {
    val bare = model.trim().substringAfterLast('/').asciiLowercase()
    return bare.startsWith("gpt-image")
}

/**
 * JSON payload 顶层字段复制规则：丢 `_wb_*` / null / `stream` / `partial_images`；
 * `gpt-image*` 丢 `response_format`；wire model 非空时覆盖 `model`。
 */
fun copyImageJsonFields(body: JsonObject, wireModel: String): JsonObject {
    val omitResponseFormat = isGptImageWireModel(wireModel)
    val out = LinkedHashMap<String, JsonElement>()
    for ((key, value) in body) {
        if (key.startsWith("_wb_") || value is JsonNull) continue
        if (key == "stream" || key == "partial_images") continue
        if (omitResponseFormat && key == "response_format") continue
        out[key] = value
    }
    if (wireModel.isNotEmpty()) out["model"] = JsonPrimitive(wireModel)
    return JsonObject(out)
}

/** 生成请求出站 JSON。 */
fun buildImageGeneratePayload(
    body: JsonObject,
    wireModel: String,
    extraBody: ImageExtraBody = ImageExtraBody(),
): JsonObject = extraBody.applyTo(copyImageJsonFields(body, wireModel))

/** JSON 编辑请求出站 JSON；抛 [ImageWireProtocolException] 的场景与上游一致。 */
fun buildImageEditJsonPayload(
    body: JsonObject,
    wireModel: String,
    extraBody: ImageExtraBody = ImageExtraBody(),
): JsonObject {
    val preservedImages = preservedImageUrls(body)
    val outbound = extraBody.applyTo(copyImageJsonFields(body, wireModel))
    return outbound.copyWith("images", JsonArray(preservedImages))
}

/** JSON 编辑请求的日志摘要：data URL 被替换成 `[inline image, N chars]`。 */
fun summarizeImageEditJsonCapture(payload: JsonObject): JsonObject {
    val images = payload["images"] as? JsonArray ?: return payload
    val summarized = images.map { item ->
        val objectItem = item as? JsonObject ?: return@map item
        val link = objectItem.str("image_url") ?: return@map item
        if (link.startsWith("data:")) {
            objectItem.copyWith("image_url", JsonPrimitive("[inline image, ${link.length} chars]"))
        } else {
            item
        }
    }
    return payload.copyWith("images", JsonArray(summarized))
}

/** multipart 编辑出站信封与日志摘要。 */
data class ImageMultipartEditPayload(
    val envelope: JsonObject,
    val summary: JsonObject,
)

fun buildImageEditMultipartPayload(
    body: JsonObject,
    wireModel: String,
    extraBody: ImageExtraBody = ImageExtraBody(),
): ImageMultipartEditPayload {
    val images = body["images"] as? JsonArray
    if (images == null || images.isEmpty()) {
        throw ImageWireProtocolException("图片编辑缺少参考图", "invalid_image_input")
    }
    val omitResponseFormat = isGptImageWireModel(wireModel)
    val fields = LinkedHashMap<String, JsonElement>()
    for ((key, value) in body) {
        if (key.startsWith("_wb_") || value is JsonNull) continue
        if (key == "images" || key == "stream" || key == "partial_images") continue
        if (omitResponseFormat && key == "response_format") continue
        if (value !is JsonPrimitive || value is JsonNull) continue
        fields[key] = value
    }
    if (wireModel.isNotEmpty()) fields["model"] = JsonPrimitive(wireModel)
    extraBody.applyToMultipartFields(fields)

    val fieldName = if (images.size > 1) "image[]" else "image"
    val files = ArrayList<JsonObject>(images.size)
    val fileSummaries = ArrayList<JsonObject>(images.size)
    images.forEachIndexed { index, item ->
        val objectItem = item as? JsonObject
            ?: throw ImageWireProtocolException("参考图缺少有效的 image_url", "invalid_image_input")
        val link = objectItem.str("image_url")?.trim().takeUnless { it.isNullOrEmpty() }
            ?: throw ImageWireProtocolException("参考图缺少有效的 image_url", "invalid_image_input")
        val dataImage = parseDataImageUrl(link)
        val filename = "image-${index + 1}.${dataImage.extension}"
        files.add(buildJsonObject {
            put("field", fieldName)
            put("filename", filename)
            put("content_type", dataImage.mimeType)
            put("base64", dataImage.base64)
        })
        fileSummaries.add(buildJsonObject {
            put("field", fieldName)
            put("filename", filename)
            put("content_type", dataImage.mimeType)
            put("base64_len", dataImage.base64.length)
        })
    }

    val summary = buildJsonObject {
        put("fields", JsonObject(fields))
        put("files", JsonArray(fileSummaries))
    }
    val envelope = buildJsonObject {
        put("multipart", buildJsonObject {
            put("fields", JsonObject(fields))
            put("files", JsonArray(files))
        })
    }
    return ImageMultipartEditPayload(envelope, summary)
}

/** data URL 解析结果。 */
data class ImageDataFile(
    val mimeType: String,
    val extension: String,
    val base64: String,
)

private fun preservedImageUrls(body: JsonObject): List<JsonObject> {
    val images = body["images"] as? JsonArray
    if (images == null || images.isEmpty()) {
        throw ImageWireProtocolException("图片编辑缺少参考图", "invalid_image_input")
    }
    return images.map { item ->
        val objectItem = item as? JsonObject
            ?: throw ImageWireProtocolException("参考图缺少有效的 image_url", "invalid_image_input")
        val link = objectItem.str("image_url")?.trim().takeUnless { it.isNullOrEmpty() }
            ?: throw ImageWireProtocolException("参考图缺少有效的 image_url", "invalid_image_input")
        JsonObject(linkedMapOf<String, JsonElement>("image_url" to JsonPrimitive(link)))
    }
}

private fun parseDataImageUrl(link: String): ImageDataFile {
    val rest = link.removePrefix("data:")
    if (rest == link) {
        throw ImageWireProtocolException(
            "图片编辑参考图必须是 data:image/...;base64 格式",
            "invalid_image_input",
        )
    }
    val comma = rest.indexOf(',')
    if (comma < 0) {
        throw ImageWireProtocolException("图片编辑参考图 data URL 无效", "invalid_image_input")
    }
    val meta = rest.substring(0, comma)
    val encoded = rest.substring(comma + 1)
    val mimeType = meta.removeSuffix(";base64")
    if (mimeType.length == meta.length) {
        throw ImageWireProtocolException("图片编辑参考图必须使用 base64 编码", "invalid_image_input")
    }
    if (!mimeType.startsWith("image/") || encoded.isEmpty()) {
        throw ImageWireProtocolException("图片编辑参考图 MIME 或内容无效", "invalid_image_input")
    }
    val extension = when (mimeType.asciiLowercase()) {
        "image/jpeg", "image/jpg" -> "jpg"
        "image/webp" -> "webp"
        else -> "png"
    }
    return ImageDataFile(mimeType, extension, encoded)
}

private fun String.isProtectedExtraBodyKey(): Boolean =
    this == "model" || this == "stream" || startsWith("_wb_")

/** 精确 ASCII 大小写折叠，对应 Rust `eq_ignore_ascii_case`。 */
fun String.equalsAsciiIgnoreCase(other: String): Boolean {
    if (length != other.length) return false
    for (index in indices) {
        val a = this[index]
        val b = other[index]
        val same = a == b ||
            (a in 'A'..'Z' && b == a.lowercaseChar() && a.lowercaseChar() in 'a'..'z') ||
            (b in 'A'..'Z' && a == b.lowercaseChar() && b.lowercaseChar() in 'a'..'z')
        if (!same) return false
    }
    return true
}

/** 仅 ASCII A–Z 折叠，对应 Rust `to_ascii_lowercase`。 */
fun String.asciiLowercase(): String {
    val out = CharArray(length)
    for (index in indices) {
        val ch = this[index]
        out[index] = if (ch in 'A'..'Z') ch.lowercaseChar() else ch
    }
    return String(out)
}
