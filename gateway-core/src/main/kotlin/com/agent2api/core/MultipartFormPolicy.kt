package com.agent2api.core

import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Staged, pure port of the outbound multipart form policy in upstream v3.7.7
 * `desktop-tauri/src-tauri/server/src/server/core/upstream/multipart.rs`
 * (`request_form`, `safe_token`, `scalar_text`).
 *
 * This module performs no HTTP work and does not serialize multipart bytes: it turns the validated
 * upstream `request_form` JSON payload into an ordered [MfpForm] plan that a host adapter can hand
 * to its transport layer. Validation order, limits, accepted shapes, and error messages mirror the
 * upstream Rust implementation so parity can be verified with unit tests while the Android release
 * gate freezes shared app source.
 *
 * Ported rules:
 * - `multipart.fields`: JSON object, at most [MAX_FIELDS] top-level keys, iterated in the bytewise
 *   lexicographic order of `serde_json`'s default `BTreeMap` (not JSON insertion order). Array
 *   values are expanded in input order; `null` items are skipped.
 * - `multipart.field_entries`: absent or `null`, or an array of `[name, value]` pairs processed in
 *   input order. Each entry counts as one field; this is how repeated fields such as
 *   `timestamp_granularities[]` survive.
 * - `multipart.files`: 1..[MAX_FILES] inline files. Each file object needs string `field`,
 *   `filename`, `content_type`, and `base64` members; unknown members are ignored.
 * - Scalar text: `null` is skipped, strings are kept verbatim, booleans become `true`/`false`, and
 *   numbers become their canonical text. Arrays/objects inside a scalar position are rejected.
 * - Total limit: [MAX_BYTES] counted over UTF-8 text bytes plus decoded file bytes. The upstream
 *   error messages are preserved verbatim, including their textual "28 MiB" wording.
 * - Base64: standard alphabet with canonical padding, decoded with [MfpAccounting.base64Decoder];
 *   the encoded length guard is `maxBytes * 4 / 3 + 4` bytes, evaluated before decoding.
 * - File names and file field names use `safe_token` (1..[MAX_TOKEN_BYTES] bytes, ASCII
 *   alphanumerics plus `.` `_` `-` `[` `]`). `content_type` must parse as a MIME media type.
 *
 * Android-side additions (not present in upstream, which returns only a message string): stable
 * [MfpErrorCode] values for callers, injectable byte accounting for exact-cap tests, and decoded
 * file bytes in the plan. [MfpLimits] is parameterizable for tests; production callers should use
 * the defaults, and the upstream messages remain unchanged even for custom test limits.
 *
 * Known fidelity deviation: non-integral numbers are rendered with the JDK's `Double.toString`,
 * which matches `serde_json`/ryu for ordinary magnitudes but uses different exponent formatting
 * (for example `1.0E7` instead of `10000000.0`) for extreme values. The MIME check approximates the
 * `mime` crate parser rather than reproducing the full RFC 7231 grammar.
 */
object MultipartFormPolicy {

    /** Upstream `MAX_BYTES`: 28 MiB across text values and decoded files. */
    const val MAX_BYTES: Int = 28 * 1024 * 1024

    /** Upstream `MAX_FIELDS`: expanded text-field entries, including `field_entries`. */
    const val MAX_FIELDS: Int = 64

    /** Upstream inline-file cap (1..16 files). */
    const val MAX_FILES: Int = 16

    /** Upstream `safe_token` byte cap (256 bytes). */
    const val MAX_TOKEN_BYTES: Int = 256

    /**
     * Parses upstream's `request_form` payload and returns an ordered multipart form plan.
     *
     * The first failure in upstream validation order is returned; the form is never partially
     * built across an error.
     */
    fun requestForm(
        payload: String,
        limits: MfpLimits = MfpLimits(),
        accounting: MfpAccounting = MfpAccounting(),
    ): MfpResult {
        val root = try {
            Json.parseToJsonElement(payload)
        } catch (_: Exception) {
            return mfpErr(MfpErrorCode.INVALID_JSON, "上传信封不是合法 JSON")
        }

        val multipart = (root as? JsonObject)?.get("multipart") as? JsonObject
            ?: return mfpErr(MfpErrorCode.MISSING_MULTIPART_ENVELOPE, "上传计划缺少 multipart 信封")

        val fields = multipart["fields"] as? JsonObject
        if (fields == null || fields.size > limits.maxFields) {
            return mfpErr(MfpErrorCode.INVALID_FIELDS, "上传表单字段无效")
        }

        val entriesElement = multipart["field_entries"]
        val entries: JsonArray? = when {
            entriesElement == null || entriesElement is JsonNull -> null
            entriesElement is JsonArray -> entriesElement
            else -> return mfpErr(MfpErrorCode.INVALID_FIELD_ENTRIES, "上传表单字段列表无效")
        }

        val filesElement = multipart["files"] ?: JsonNull
        val filesArray = filesElement as? JsonArray
            ?: return mfpErr(MfpErrorCode.INVALID_FILES, "上传文件列表无效")
        val files = ArrayList<MfpFileInput>(filesArray.size)
        for (element in filesArray) {
            val fileObject = element as? JsonObject
                ?: return mfpErr(MfpErrorCode.INVALID_FILES, "上传文件列表无效")
            files.add(
                MfpFileInput(
                    field = mfpRequiredString(fileObject, "field")
                        ?: return mfpErr(MfpErrorCode.INVALID_FILES, "上传文件列表无效"),
                    filename = mfpRequiredString(fileObject, "filename")
                        ?: return mfpErr(MfpErrorCode.INVALID_FILES, "上传文件列表无效"),
                    contentType = mfpRequiredString(fileObject, "content_type")
                        ?: return mfpErr(MfpErrorCode.INVALID_FILES, "上传文件列表无效"),
                    base64 = mfpRequiredString(fileObject, "base64")
                        ?: return mfpErr(MfpErrorCode.INVALID_FILES, "上传文件列表无效"),
                )
            )
        }
        if (files.isEmpty() || files.size > limits.maxFiles) {
            return mfpErr(MfpErrorCode.INVALID_FILE_COUNT, "上传表单需要 1 至 16 个内联文件")
        }

        val parts = ArrayList<MfpFormPart>()
        var totalBytes = 0L
        var fieldCount = 0

        fun addText(name: String, text: String): MfpError? {
            val nextFieldCount = fieldCount + 1
            if (nextFieldCount > limits.maxFields) {
                return MfpError(MfpErrorCode.TOO_MANY_FIELDS, "上传表单字段数量过多")
            }
            val nextTotalBytes = mfpSaturatingAdd(totalBytes, accounting.textBytes(text))
            if (nextTotalBytes > limits.maxBytes.toLong()) {
                return MfpError(MfpErrorCode.TEXT_TOTAL_TOO_LARGE, "上传总大小超过 28 MiB")
            }
            fieldCount = nextFieldCount
            totalBytes = nextTotalBytes
            parts.add(MfpFormPart.Text(name, text))
            return null
        }

        fun addScalar(name: String, element: JsonElement): MfpError? =
            when (val scalar = mfpScalarText(element)) {
                MfpScalar.Null -> null
                MfpScalar.NonScalar -> MfpError(MfpErrorCode.NON_SCALAR_FIELD, "上传表单字段必须是标量值")
                is MfpScalar.Text -> addText(name, scalar.value)
            }

        // serde_json without `preserve_order` stores objects in a BTreeMap, so upstream visits
        // `fields` in bytewise lexicographic key order. Reproduce that rather than JSON order.
        val orderedFields = fields.entries.sortedWith(
            Comparator { left, right -> mfpCompareUtf8(left.key, right.key) }
        )
        for ((name, value) in orderedFields) {
            if (!mfpSafeToken(name, limits.maxTokenBytes)) {
                return mfpErr(MfpErrorCode.INVALID_FIELD_NAME, "上传表单字段名无效")
            }
            if (value is JsonArray) {
                for (item in value) {
                    addScalar(name, item)?.let { return MfpResult.Err(it) }
                }
            } else {
                addScalar(name, value)?.let { return MfpResult.Err(it) }
            }
        }

        if (entries != null) {
            for (entry in entries) {
                val pair = entry as? JsonArray
                if (pair == null || pair.size != 2) {
                    return mfpErr(MfpErrorCode.INVALID_FIELD_ENTRY, "上传表单字段项格式无效")
                }
                val name = mfpStringElement(pair[0])
                    ?.takeIf { mfpSafeToken(it, limits.maxTokenBytes) }
                    ?: return mfpErr(MfpErrorCode.INVALID_FIELD_NAME, "上传表单字段名无效")
                addScalar(name, pair[1])?.let { return MfpResult.Err(it) }
            }
        }

        val maxBase64Length = limits.maxBytes.toLong() * 4L / 3L + 4L
        for (file in files) {
            if (!mfpSafeToken(file.field, limits.maxTokenBytes) ||
                !mfpSafeToken(file.filename, limits.maxTokenBytes) ||
                file.base64.toByteArray(StandardCharsets.UTF_8).size.toLong() > maxBase64Length
            ) {
                return mfpErr(MfpErrorCode.INVALID_FILE_NAME_OR_SIZE, "上传文件名或大小无效")
            }
            val decoded = accounting.base64Decoder(file.base64)
                ?: return mfpErr(MfpErrorCode.INVALID_BASE64, "上传文件不是合法 base64")
            val nextTotalBytes = mfpSaturatingAdd(totalBytes, accounting.fileBytes(decoded))
            if (decoded.isEmpty() || nextTotalBytes > limits.maxBytes.toLong()) {
                return mfpErr(
                    MfpErrorCode.FILE_EMPTY_OR_TOTAL_TOO_LARGE,
                    "上传文件为空或总大小超过 28 MiB",
                )
            }
            if (!mfpIsValidMime(file.contentType)) {
                return mfpErr(MfpErrorCode.INVALID_MIME, "上传文件类型无效")
            }
            totalBytes = nextTotalBytes
            parts.add(MfpFormPart.File(file.field, file.filename, file.contentType, decoded))
        }

        return MfpResult.Ok(
            MfpForm(
                parts = parts.toList(),
                totalBytes = totalBytes,
                fieldCount = fieldCount,
                fileCount = files.size,
            )
        )
    }
}

/** Test/production thresholds. Defaults are the upstream v3.7.7 constants. */
data class MfpLimits(
    val maxBytes: Int = MultipartFormPolicy.MAX_BYTES,
    val maxFields: Int = MultipartFormPolicy.MAX_FIELDS,
    val maxFiles: Int = MultipartFormPolicy.MAX_FILES,
    val maxTokenBytes: Int = MultipartFormPolicy.MAX_TOKEN_BYTES,
)

/**
 * Injectable accounting seam. Production code uses the defaults; tests can substitute sizes to
 * exercise exact-cap boundaries without allocating 28 MiB payloads. Callbacks must return
 * non-negative byte counts. [base64Decoder] must return decoded bytes or `null` for invalid input.
 */
class MfpAccounting(
    val textBytes: (String) -> Long = { text ->
        text.toByteArray(StandardCharsets.UTF_8).size.toLong()
    },
    val fileBytes: (ByteArray) -> Long = { bytes -> bytes.size.toLong() },
    val base64Decoder: (String) -> ByteArray? = { text -> mfpDecodeCanonicalBase64(text) },
)

/** Stable Android-side classification for upstream's message-only failures. */
enum class MfpErrorCode {
    INVALID_JSON,
    MISSING_MULTIPART_ENVELOPE,
    INVALID_FIELDS,
    INVALID_FIELD_ENTRIES,
    INVALID_FILES,
    INVALID_FILE_COUNT,
    INVALID_FIELD_NAME,
    NON_SCALAR_FIELD,
    TOO_MANY_FIELDS,
    TEXT_TOTAL_TOO_LARGE,
    INVALID_FIELD_ENTRY,
    INVALID_FILE_NAME_OR_SIZE,
    INVALID_BASE64,
    FILE_EMPTY_OR_TOTAL_TOO_LARGE,
    INVALID_MIME,
}

data class MfpError(
    val code: MfpErrorCode,
    val message: String,
)

/** One ordered part of the would-be multipart body. */
sealed interface MfpFormPart {
    data class Text(
        val name: String,
        val value: String,
    ) : MfpFormPart

    data class File(
        val field: String,
        val filename: String,
        val contentType: String,
        val bytes: ByteArray,
    ) : MfpFormPart {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is File) return false
            return field == other.field &&
                filename == other.filename &&
                contentType == other.contentType &&
                bytes.contentEquals(other.bytes)
        }

        override fun hashCode(): Int {
            var result = field.hashCode()
            result = 31 * result + filename.hashCode()
            result = 31 * result + contentType.hashCode()
            result = 31 * result + bytes.contentHashCode()
            return result
        }
    }
}

/** Validated plan; [parts] preserves upstream insertion order (fields, entries, then files). */
data class MfpForm(
    val parts: List<MfpFormPart>,
    val totalBytes: Long,
    val fieldCount: Int,
    val fileCount: Int,
)

sealed interface MfpResult {
    data class Ok(val form: MfpForm) : MfpResult

    data class Err(val error: MfpError) : MfpResult
}

private data class MfpFileInput(
    val field: String,
    val filename: String,
    val contentType: String,
    val base64: String,
)

private sealed interface MfpScalar {
    data object Null : MfpScalar

    data object NonScalar : MfpScalar

    data class Text(val value: String) : MfpScalar
}

private fun mfpErr(code: MfpErrorCode, message: String): MfpResult =
    MfpResult.Err(MfpError(code, message))

private fun mfpStringElement(element: JsonElement?): String? =
    (element as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun mfpRequiredString(obj: JsonObject, key: String): String? =
    mfpStringElement(obj[key])

private fun mfpScalarText(value: JsonElement): MfpScalar {
    if (value is JsonNull) return MfpScalar.Null
    if (value is JsonPrimitive) {
        if (value.isString) return MfpScalar.Text(value.content)
        val raw = value.content
        if (raw == "true" || raw == "false") return MfpScalar.Text(raw)
        return MfpScalar.Text(mfpNumberText(raw))
    }
    return MfpScalar.NonScalar
}

private val mfpIntegerLiteral = Regex("-?(0|[1-9][0-9]*)")

private fun mfpNumberText(raw: String): String {
    if (mfpIntegerLiteral.matches(raw)) {
        raw.toLongOrNull()?.let { return it.toString() }
        raw.toULongOrNull()?.let { return it.toString() }
    }
    // serde_json stores non-integer numbers as f64 and displays them with ryu. JDK formatting is
    // equivalent for ordinary magnitudes; extreme exponents differ (documented on the object).
    return raw.toDoubleOrNull()?.toString() ?: raw
}

private fun mfpSaturatingAdd(left: Long, right: Long): Long {
    if (right > 0L && left > Long.MAX_VALUE - right) return Long.MAX_VALUE
    return left + right
}

private fun mfpCompareUtf8(left: String, right: String): Int {
    val leftBytes = left.toByteArray(StandardCharsets.UTF_8)
    val rightBytes = right.toByteArray(StandardCharsets.UTF_8)
    val shared = minOf(leftBytes.size, rightBytes.size)
    for (index in 0 until shared) {
        val leftByte = leftBytes[index].toInt() and 0xFF
        val rightByte = rightBytes[index].toInt() and 0xFF
        if (leftByte != rightByte) return leftByte - rightByte
    }
    return leftBytes.size - rightBytes.size
}

private fun mfpSafeToken(value: String, maxBytes: Int): Boolean {
    val bytes = value.toByteArray(StandardCharsets.UTF_8)
    if (bytes.isEmpty() || bytes.size > maxBytes) return false
    for (byte in bytes) {
        val code = byte.toInt() and 0xFF
        val alphanumeric = code in 0x30..0x39 || code in 0x41..0x5A || code in 0x61..0x7A
        if (!alphanumeric && code != 0x2E && code != 0x5F && code != 0x2D &&
            code != 0x5B && code != 0x5D
        ) {
            return false
        }
    }
    return true
}

/**
 * Canonical standard base64, matching upstream's `base64::engine::general_purpose::STANDARD`:
 * alphabet `A-Za-z0-9+/`, required canonical padding, and zero trailing bits. Java's basic
 * decoder is more permissive, so the round-trip check rejects non-canonical inputs.
 */
private fun mfpDecodeCanonicalBase64(text: String): ByteArray? =
    try {
        val decoded = Base64.getDecoder().decode(text)
        if (Base64.getEncoder().encodeToString(decoded) == text) decoded else null
    } catch (_: IllegalArgumentException) {
        null
    }

private fun mfpIsMimeTokenChar(char: Char): Boolean {
    val code = char.code
    if (code >= 0x80) return false
    if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9') return true
    return char in "!#\$%&'*+-.^_`|~"
}

private fun mfpIsMimeToken(value: String): Boolean =
    value.isNotEmpty() && value.all { mfpIsMimeTokenChar(it) }

private fun mfpSkipMimeOws(value: String, from: Int): Int {
    var index = from
    while (index < value.length && (value[index] == ' ' || value[index] == '\t')) index++
    return index
}

/**
 * Conservative approximation of `reqwest::multipart::Part::mime_str` (the `mime` crate): a
 * `type/subtype` essence of RFC 7230 tokens plus optional `; attribute=token-or-quoted-string`
 * parameters. Clearly malformed values are rejected; obscure but legal grammar corners may differ.
 */
private fun mfpIsValidMime(value: String): Boolean {
    val semicolon = value.indexOf(';')
    val essence = if (semicolon >= 0) value.substring(0, semicolon) else value
    val slash = essence.indexOf('/')
    if (slash <= 0 || slash != essence.lastIndexOf('/') || slash == essence.length - 1) return false
    if (!mfpIsMimeToken(essence.substring(0, slash))) return false
    if (!mfpIsMimeToken(essence.substring(slash + 1))) return false
    if (semicolon < 0) return true

    var index = semicolon + 1
    while (true) {
        index = mfpSkipMimeOws(value, index)
        val nameStart = index
        while (index < value.length && mfpIsMimeTokenChar(value[index])) index++
        if (index == nameStart) return false
        index = mfpSkipMimeOws(value, index)
        if (index >= value.length || value[index] != '=') return false
        index = mfpSkipMimeOws(value, index + 1)
        if (index >= value.length) return false
        if (value[index] == '"') {
            index++
            var closed = false
            while (index < value.length) {
                val char = value[index]
                if (char == '\\') {
                    if (index + 1 >= value.length) return false
                    index += 2
                } else if (char == '"') {
                    index++
                    closed = true
                    break
                } else {
                    val code = char.code
                    val allowed = char == '\t' || char == ' ' || char == '!' ||
                        code in 0x23..0x5B || code in 0x5D..0x7E || code in 0x80..0xFF
                    if (!allowed) return false
                    index++
                }
            }
            if (!closed) return false
        } else {
            val valueStart = index
            while (index < value.length && mfpIsMimeTokenChar(value[index])) index++
            if (index == valueStart) return false
        }
        index = mfpSkipMimeOws(value, index)
        if (index >= value.length) return true
        if (value[index] != ';') return false
        index++
    }
}
