package com.agent2api.http

import com.agent2api.core.GatewayError
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** g8-http-aux：MultipartBody 的 boundary 提取、分隔符边界、缺失结束分隔符与二进制完整性。 */
class G8HttpAuxMultipartTest {

    private class Field(val name: String, val filename: String?, val contentType: String?, val bytes: ByteArray)

    private fun utf8(value: String) = value.toByteArray(Charsets.UTF_8)

    private fun build(boundary: String, fields: List<Field>, closing: Boolean = true): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        fun text(value: String) {
            out.write(value.toByteArray(Charsets.ISO_8859_1))
        }
        fields.forEach { field ->
            text("--$boundary\r\n")
            text("Content-Disposition: form-data; name=\"${field.name}\"")
            if (field.filename != null) text("; filename=\"${field.filename}\"")
            text("\r\n")
            if (field.contentType != null) text("Content-Type: ${field.contentType}\r\n")
            text("\r\n")
            out.write(field.bytes)
            text("\r\n")
        }
        if (closing) text("--$boundary--\r\n")
        return out.toByteArray()
    }

    @Test
    fun boundaryOfHandlesQuotedValuesAndTrailingParameters() {
        assertEquals("abc", MultipartBody.boundaryOf("multipart/form-data; boundary=abc"))
        assertEquals("a b", MultipartBody.boundaryOf("multipart/form-data; boundary=\"a b\""))
        assertEquals("abc", MultipartBody.boundaryOf("multipart/form-data; BOUNDARY=\"abc\"; charset=utf-8"))
        assertEquals("abc", MultipartBody.boundaryOf("multipart/form-data; charset=utf-8; boundary=abc"))
        assertEquals("a;b", MultipartBody.boundaryOf("multipart/form-data; boundary=\"a;b\""))
        assertEquals("abc", MultipartBody.boundaryOf("multipart/form-data; boundary = abc"))
        assertNull(MultipartBody.boundaryOf("multipart/form-data; x-note=\"boundary=fake\""))
        assertNull(MultipartBody.boundaryOf("multipart/form-data; boundary="))
        assertNull(MultipartBody.boundaryOf("multipart/form-data; boundary=\"\""))
        assertNull(MultipartBody.boundaryOf("text/plain"))
        assertNull(MultipartBody.boundaryOf("multipart/form-data; boundary=" + "x".repeat(201)))
    }

    @Test
    fun parsePreservesBinaryBytesAndIgnoresBoundaryLookalikesInContent() {
        val contentType = "multipart/form-data; boundary=\"g8-boundary\"; charset=utf-8"
        val boundary = MultipartBody.boundaryOf(contentType)!!
        val binary = ByteArray(256) { it.toByte() } +
            "\r\n--g8-boundary-not-a-delimiter\r\n".toByteArray(Charsets.ISO_8859_1) +
            "x--g8-boundary\r\n".toByteArray(Charsets.ISO_8859_1) +
            byteArrayOf(0, 13, 10, 0)

        val raw = build(
            boundary,
            listOf(
                Field("model", null, null, utf8("gpt-test")),
                Field("file", "clip.bin", "application/octet-stream", binary),
            ),
        )
        val parts = MultipartBody.parse(raw, boundary).parts
        assertEquals(2, parts.size)
        assertEquals("model", parts[0].name)
        assertNull(parts[0].filename)
        assertNull(parts[0].contentType)
        assertEquals("gpt-test", parts[0].bytes.toString(Charsets.UTF_8))
        assertEquals("file", parts[1].name)
        assertEquals("clip.bin", parts[1].filename)
        assertEquals("application/octet-stream", parts[1].contentType)
        assertArrayEquals(binary, parts[1].bytes)
    }

    @Test
    fun quotedFilenameSemicolonDoesNotShadowNameParameter() {
        val raw = (
            "--b1\r\n" +
                "Content-Disposition: form-data; filename=\"a;name=b.png\"; name=\"image\"\r\n" +
                "\r\n" +
                "PNG" +
                "\r\n--b1--\r\n"
            ).toByteArray(Charsets.ISO_8859_1)

        val part = MultipartBody.parse(raw, "b1").parts.single()
        assertEquals("image", part.name)
        assertEquals("a;name=b.png", part.filename)
        assertEquals("PNG", part.bytes.toString(Charsets.ISO_8859_1))
    }

    @Test
    fun missingClosingBoundaryIsRejectedAsBadRequest() {
        val raw = build("b1", listOf(Field("model", null, null, utf8("gpt-test"))), closing = false)
        val error = runCatching { MultipartBody.parse(raw, "b1") }.exceptionOrNull()
        assertTrue("缺少结束分隔符应报 400 GatewayError，实际：$error", error is GatewayError)
        val failure = error as GatewayError
        assertEquals(400, failure.status)
    }

    @Test
    fun bodyWithoutValidDelimiterYieldsNoParts() {
        // 无分隔符的正文返回空 parts，保留调用方针对具体字段的 400 提示。
        assertTrue(MultipartBody.parse(utf8("not multipart at all"), "b1").parts.isEmpty())
        assertTrue(MultipartBody.parse(utf8("--b1garbage\r\n\r\n"), "b1").parts.isEmpty())
    }
}