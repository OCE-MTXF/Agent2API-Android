package com.agent2api.core

import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parity tests for the staged v3.7.7 multipart policy. The first two tests mirror upstream
 * `multipart.rs` tests; the rest pin validation order, limits, ordering, scalar conversion, and the
 * documented Android seams.
 */
class MultipartFormPolicyTest {

    private val defaultFiles = mfpFileList(mfpFile())

    private fun mfpRequest(
        fields: String = "{}",
        fieldEntries: String? = null,
        files: String = defaultFiles,
        limits: MfpLimits = MfpLimits(),
        accounting: MfpAccounting = MfpAccounting(),
    ): MfpResult = MultipartFormPolicy.requestForm(
        mfpPayload(fields, fieldEntries, files),
        limits,
        accounting,
    )

    @Test
    fun `accepts repeated field entries and file like upstream`() {
        val payload = mfpPayload(
            fields = "{}",
            fieldEntries = """[["model","whisper-1"],["timestamp_granularities[]","word"],["timestamp_granularities[]","segment"],["languages[]","zh"],["languages[]","en"]]""",
            files = mfpFileList(
                mfpFile(
                    field = "file",
                    filename = "speech.wav",
                    contentType = "audio/wav",
                    base64 = "UklGRmRlbW8=",
                )
            ),
        )

        val form = mfpOk(MultipartFormPolicy.requestForm(payload))
        assertEquals(
            listOf(
                "model" to "whisper-1",
                "timestamp_granularities[]" to "word",
                "timestamp_granularities[]" to "segment",
                "languages[]" to "zh",
                "languages[]" to "en",
            ),
            mfpTextParts(form),
        )
        assertEquals(5, form.fieldCount)
        assertEquals(1, form.fileCount)
        assertEquals(32L, form.totalBytes)
        val file = mfpFileParts(form).single()
        assertEquals("file", file.field)
        assertEquals("speech.wav", file.filename)
        assertEquals("audio/wav", file.contentType)
        assertArrayEquals("RIFFdemo".toByteArray(Charsets.UTF_8), file.bytes)
    }

    @Test
    fun `rejects invalid field name from field entries like upstream`() {
        mfpErr(
            MultipartFormPolicy.requestForm(
                mfpPayload(
                    fields = "{}",
                    fieldEntries = """[["bad\r\nname","x"]]""",
                    files = defaultFiles,
                )
            ),
            MfpErrorCode.INVALID_FIELD_NAME,
            "上传表单字段名无效",
        )
    }

    @Test
    fun `rejects empty base64 file like upstream`() {
        mfpErr(
            MultipartFormPolicy.requestForm(
                mfpPayload(
                    fields = """{"model":"whisper-1"}""",
                    files = mfpFileList(mfpFile(base64 = "")),
                )
            ),
            MfpErrorCode.FILE_EMPTY_OR_TOTAL_TOO_LARGE,
            "上传文件为空或总大小超过 28 MiB",
        )
    }

    @Test
    fun `orders fields bytewise then field entries then files`() {
        val form = mfpOk(
            mfpRequest(
                fields = """{"b":"B","a":"A","C":"C"}""",
                fieldEntries = """[["z","1"],["m","2"],["a","3"]]""",
                files = mfpFileList(
                    mfpFile(filename = "b.bin"),
                    mfpFile(filename = "a.bin"),
                ),
            )
        )
        assertEquals(
            listOf(
                "C" to "C",
                "a" to "A",
                "b" to "B",
                "z" to "1",
                "m" to "2",
                "a" to "3",
            ),
            mfpTextParts(form),
        )
        assertEquals(listOf("b.bin", "a.bin"), mfpFileParts(form).map { it.filename })
        assertEquals(6, form.fieldCount)
    }

    @Test
    fun `expands field array values in order and skips nulls`() {
        val form = mfpOk(
            mfpRequest(
                fields = """{"timestamp_granularities[]":["word",null,"segment",true,2]}""",
            )
        )
        assertEquals(
            listOf(
                "timestamp_granularities[]" to "word",
                "timestamp_granularities[]" to "segment",
                "timestamp_granularities[]" to "true",
                "timestamp_granularities[]" to "2",
            ),
            mfpTextParts(form),
        )
        assertEquals(4, form.fieldCount)
    }

    @Test
    fun `scalar text matches upstream for strings numbers booleans and nulls`() {
        val form = mfpOk(
            mfpRequest(
                fields = """{"s":"007","neg":-3,"big":1234567890123456789,"f":1.5,"f2":1.0,"b":false,"n":null,"nested":[null,true,"x"],"f3":0.7,"f4":1.50,"u64":18446744073709551615,"i64min":-9223372036854775808}""",
            )
        )
        assertEquals(
            listOf(
                "b" to "false",
                "big" to "1234567890123456789",
                "f" to "1.5",
                "f2" to "1.0",
                "f3" to "0.7",
                "f4" to "1.5",
                "i64min" to "-9223372036854775808",
                "neg" to "-3",
                "nested" to "true",
                "nested" to "x",
                "s" to "007",
                "u64" to "18446744073709551615",
            ),
            mfpTextParts(form),
        )
        assertEquals(12, form.fieldCount)
    }

    @Test
    fun `rejects non scalar values in fields and field entries`() {
        mfpErr(
            mfpRequest(fields = """{"model":"x","bad":{"a":1}}"""),
            MfpErrorCode.NON_SCALAR_FIELD,
            "上传表单字段必须是标量值",
        )
        mfpErr(
            mfpRequest(fields = """{"x":["ok",{"a":1}]}"""),
            MfpErrorCode.NON_SCALAR_FIELD,
            "上传表单字段必须是标量值",
        )
        mfpErr(
            mfpRequest(fieldEntries = """[["x",["not","scalar"]]]"""),
            MfpErrorCode.NON_SCALAR_FIELD,
            "上传表单字段必须是标量值",
        )
    }

    @Test
    fun `allows exactly 64 expanded fields across arrays and entries`() {
        val form = mfpOk(
            mfpRequest(
                fields = """{"arr":${mfpIntArray(30)}}""",
                fieldEntries = mfpPairs(34),
            )
        )
        assertEquals(64, form.fieldCount)
        assertEquals(64, mfpTextParts(form).size)
    }

    @Test
    fun `rejects 65 expanded fields across arrays and entries`() {
        mfpErr(
            mfpRequest(
                fields = """{"arr":${mfpIntArray(30)}}""",
                fieldEntries = mfpPairs(35),
            ),
            MfpErrorCode.TOO_MANY_FIELDS,
            "上传表单字段数量过多",
        )
    }

    @Test
    fun `fields object with 65 keys is rejected and 64 accepted`() {
        mfpErr(
            mfpRequest(fields = mfpFieldsObject(65)),
            MfpErrorCode.INVALID_FIELDS,
            "上传表单字段无效",
        )
        val form = mfpOk(mfpRequest(fields = mfpFieldsObject(64)))
        assertEquals(64, form.fieldCount)
        assertEquals(64, mfpTextParts(form).size)
    }

    @Test
    fun `field entries envelope must be array or null`() {
        for (invalid in listOf("\"nope\"", "123", "true", "{}")) {
            mfpErr(
                mfpRequest(fieldEntries = invalid),
                MfpErrorCode.INVALID_FIELD_ENTRIES,
                "上传表单字段列表无效",
            )
        }
        mfpOk(mfpRequest(fieldEntries = "null"))
        assertEquals(0, mfpOk(mfpRequest(fieldEntries = "[]")).fieldCount)
    }

    @Test
    fun `field entry must be two element array with valid string name`() {
        for (invalid in listOf(
            """[["a"]]""",
            """[["a","b","c"]]""",
            """["a"]""",
        )) {
            mfpErr(
                mfpRequest(fieldEntries = invalid),
                MfpErrorCode.INVALID_FIELD_ENTRY,
                "上传表单字段项格式无效",
            )
        }
        for (invalid in listOf(
            """[[1,"x"]]""",
            """[[true,"x"]]""",
            """[[null,"x"]]""",
            """[["bad name","x"]]""",
        )) {
            mfpErr(
                mfpRequest(fieldEntries = invalid),
                MfpErrorCode.INVALID_FIELD_NAME,
                "上传表单字段名无效",
            )
        }
        val form = mfpOk(mfpRequest(fieldEntries = """[["ok",null]]"""))
        assertEquals(0, form.fieldCount)
        assertTrue(mfpTextParts(form).isEmpty())
        assertEquals(1, form.fileCount)
    }

    @Test
    fun `rejects malformed json and missing or invalid multipart envelope`() {
        for (invalid in listOf("{not json", "", "{}{}", """{"multipart":{},}""")) {
            mfpErr(
                MultipartFormPolicy.requestForm(invalid),
                MfpErrorCode.INVALID_JSON,
                "上传信封不是合法 JSON",
            )
        }
        for (invalid in listOf(
            "[]",
            "{}",
            """{"multipart":[]}""",
            """{"multipart":null}""",
        )) {
            mfpErr(
                MultipartFormPolicy.requestForm(invalid),
                MfpErrorCode.MISSING_MULTIPART_ENVELOPE,
                "上传计划缺少 multipart 信封",
            )
        }
        for (invalid in listOf(
            """{"multipart":{}}""",
            """{"multipart":{"fields":[]}}""",
            """{"multipart":{"fields":null,"files":[]}}""",
        )) {
            mfpErr(
                MultipartFormPolicy.requestForm(invalid),
                MfpErrorCode.INVALID_FIELDS,
                "上传表单字段无效",
            )
        }
    }

    @Test
    fun `rejects malformed files shapes`() {
        for (payload in listOf(
            """{"multipart":{"fields":{}}}""",
            """{"multipart":{"fields":{},"files":null}}""",
            """{"multipart":{"fields":{},"files":{}}}""",
            """{"multipart":{"fields":{},"files":[null]}}""",
            mfpPayload(
                fields = "{}",
                fieldEntries = null,
                files = """[{"field":"file","filename":"a.bin","content_type":"text/plain"}]""",
            ),
            mfpPayload(
                fields = "{}",
                fieldEntries = null,
                files = """[{"field":1,"filename":"a.bin","content_type":"text/plain","base64":"QQ=="}]""",
            ),
            mfpPayload(
                fields = "{}",
                fieldEntries = null,
                files = """[{"field":"file","filename":"a.bin","content_type":null,"base64":"QQ=="}]""",
            ),
        )) {
            mfpErr(
                MultipartFormPolicy.requestForm(payload),
                MfpErrorCode.INVALID_FILES,
                "上传文件列表无效",
            )
        }
    }

    @Test
    fun `allows 16 files and rejects 0 or 17`() {
        val form = mfpOk(mfpRequest(files = mfpFiles(16)))
        assertEquals(16, form.fileCount)
        assertEquals(16L, form.totalBytes)
        assertEquals((1..16).map { "f$it.bin" }, mfpFileParts(form).map { it.filename })

        mfpErr(
            mfpRequest(files = "[]"),
            MfpErrorCode.INVALID_FILE_COUNT,
            "上传表单需要 1 至 16 个内联文件",
        )
        mfpErr(
            mfpRequest(files = mfpFiles(17)),
            MfpErrorCode.INVALID_FILE_COUNT,
            "上传表单需要 1 至 16 个内联文件",
        )
    }

    @Test
    fun `rejects unsafe file field filename and oversized tokens`() {
        for (files in listOf(
            mfpFileList(mfpFile(field = "bad field")),
            mfpFileList(mfpFile(filename = "bad/name")),
            mfpFileList(mfpFile(field = "")),
            mfpFileList(mfpFile(filename = "")),
            mfpFileList(mfpFile(filename = "a".repeat(257))),
            mfpFileList(mfpFile(field = "f".repeat(257))),
            mfpFileList(mfpFile(filename = "файл.bin")),
        )) {
            mfpErr(
                mfpRequest(files = files),
                MfpErrorCode.INVALID_FILE_NAME_OR_SIZE,
                "上传文件名或大小无效",
            )
        }
        mfpErr(
            mfpRequest(files = mfpFileList(mfpFile(base64 = "A".repeat(39_146_842)))),
            MfpErrorCode.INVALID_FILE_NAME_OR_SIZE,
            "上传文件名或大小无效",
        )
    }

    @Test
    fun `accepts safe tokens at 256 byte boundary`() {
        val form = mfpOk(
            mfpRequest(
                fields = """{"A-z_0.9[]":"v"}""",
                files = mfpFileList(
                    mfpFile(field = "f".repeat(256), filename = "n".repeat(256))
                ),
            )
        )
        assertEquals("A-z_0.9[]", mfpTextParts(form).single().first)
        val file = mfpFileParts(form).single()
        assertEquals(256, file.field.length)
        assertEquals(256, file.filename.length)
    }

    @Test
    fun `base64 uses canonical standard alphabet and counts decoded bytes`() {
        val data = byteArrayOf(0, -1, 127, 65, 66, 67)
        val encoded = Base64.getEncoder().encodeToString(data)
        val form = mfpOk(
            mfpRequest(
                files = mfpFileList(
                    mfpFile(base64 = encoded, contentType = "application/octet-stream")
                ),
            )
        )
        assertEquals(data.size.toLong(), form.totalBytes)
        assertArrayEquals(data, mfpFileParts(form).single().bytes)

        for (invalid in listOf("!!!!", "QQ", "QQ===", "AB==", "QQ== ")) {
            mfpErr(
                mfpRequest(files = mfpFileList(mfpFile(base64 = invalid))),
                MfpErrorCode.INVALID_BASE64,
                "上传文件不是合法 base64",
            )
        }
    }

    @Test
    fun `base64 length guard follows maxBytes formula`() {
        val limits = MfpLimits(maxBytes = 3)
        val accounting = MfpAccounting(fileBytes = { 3L })
        val form = mfpOk(
            mfpRequest(
                files = mfpFileList(
                    mfpFile(base64 = "AAAAAAAA", contentType = "application/octet-stream")
                ),
                limits = limits,
                accounting = accounting,
            )
        )
        assertEquals(3L, form.totalBytes)
        assertEquals(6, mfpFileParts(form).single().bytes.size)

        mfpErr(
            mfpRequest(
                files = mfpFileList(
                    mfpFile(base64 = "AAAAAAAAA", contentType = "application/octet-stream")
                ),
                limits = limits,
                accounting = accounting,
            ),
            MfpErrorCode.INVALID_FILE_NAME_OR_SIZE,
            "上传文件名或大小无效",
        )
    }

    @Test
    fun `text cap exactly accepted and cap plus one rejected via accounting`() {
        val accounting = MfpAccounting(
            textBytes = { MultipartFormPolicy.MAX_BYTES.toLong() },
            fileBytes = { 0L },
        )
        val form = mfpOk(mfpRequest(fields = """{"x":"v"}""", accounting = accounting))
        assertEquals(MultipartFormPolicy.MAX_BYTES.toLong(), form.totalBytes)

        mfpErr(
            mfpRequest(
                fields = """{"x":"v"}""",
                accounting = MfpAccounting(
                    textBytes = { MultipartFormPolicy.MAX_BYTES.toLong() + 1L },
                    fileBytes = { 0L },
                ),
            ),
            MfpErrorCode.TEXT_TOTAL_TOO_LARGE,
            "上传总大小超过 28 MiB",
        )
    }

    @Test
    fun `file cap exactly accepted and cap plus one rejected via accounting`() {
        val form = mfpOk(
            mfpRequest(
                fields = "{}",
                accounting = MfpAccounting(
                    fileBytes = { MultipartFormPolicy.MAX_BYTES.toLong() }
                ),
            )
        )
        assertEquals(MultipartFormPolicy.MAX_BYTES.toLong(), form.totalBytes)

        mfpErr(
            mfpRequest(
                fields = "{}",
                accounting = MfpAccounting(
                    fileBytes = { MultipartFormPolicy.MAX_BYTES.toLong() + 1L }
                ),
            ),
            MfpErrorCode.FILE_EMPTY_OR_TOTAL_TOO_LARGE,
            "上传文件为空或总大小超过 28 MiB",
        )
    }

    @Test
    fun `default text accounting counts utf8 bytes not characters`() {
        val form = mfpOk(
            mfpRequest(
                fields = """{"t":"中"}""",
                files = mfpFileList(mfpFile()),
            )
        )
        assertEquals(4L, form.totalBytes)
        assertEquals(1, form.fieldCount)
        assertEquals(1, form.fileCount)
    }

    @Test
    fun `validates mime types for files`() {
        for (contentType in listOf(
            "audio/wav",
            "application/octet-stream",
            "text/plain; charset=utf-8",
            "audio/wav; codecs=opus",
            "text/plain; charset=utf-8; format=flowed",
        )) {
            mfpOk(
                mfpRequest(
                    files = mfpFileList(
                        mfpFile(contentType = contentType)
                    )
                )
            )
        }
        mfpOk(
            mfpRequest(
                fields = "{}",
                files = """[{"field":"file","filename":"a.bin","content_type":"audio/wav; codecs=\"opus\"","base64":"QQ=="}]""",
            )
        )

        for (contentType in listOf(
            "",
            "audio",
            "audio/",
            "/wav",
            "audio/wav extra",
            "audio/w av",
            "audio/wav; charset",
            "audio/wav; charset=",
            "audio/wav; charset=bad value",
            "audio/wav;",
        )) {
            mfpErr(
                mfpRequest(
                    files = mfpFileList(
                        mfpFile(contentType = contentType)
                    )
                ),
                MfpErrorCode.INVALID_MIME,
                "上传文件类型无效",
            )
        }
        mfpErr(
            mfpRequest(
                fields = "{}",
                files = """[{"field":"file","filename":"a.bin","content_type":"audio/wav; charset=\"unterminated","base64":"QQ=="}]""",
            ),
            MfpErrorCode.INVALID_MIME,
            "上传文件类型无效",
        )

        // Upstream validates base64 and emptiness before parsing the MIME type.
        mfpErr(
            mfpRequest(
                files = mfpFileList(
                    mfpFile(base64 = "!!!!", contentType = "not-a-mime")
                )
            ),
            MfpErrorCode.INVALID_BASE64,
            "上传文件不是合法 base64",
        )
        mfpErr(
            mfpRequest(
                files = mfpFileList(
                    mfpFile(base64 = "", contentType = "not-a-mime")
                )
            ),
            MfpErrorCode.FILE_EMPTY_OR_TOTAL_TOO_LARGE,
            "上传文件为空或总大小超过 28 MiB",
        )
    }

    @Test
    fun `unknown keys are ignored while known order is preserved`() {
        val payload = """{"extra":1,"multipart":{"fields":{"model":"m"},"unknown":true,"field_entries":[["m2","v2"]],"files":[{"field":"file","filename":"a.bin","content_type":"text/plain","base64":"QQ==","future":"x"}]}}"""
        val form = mfpOk(MultipartFormPolicy.requestForm(payload))
        assertEquals(
            listOf("model" to "m", "m2" to "v2"),
            mfpTextParts(form),
        )
        assertEquals(listOf("a.bin"), mfpFileParts(form).map { it.filename })
        assertEquals(2, form.fieldCount)
        assertEquals(1, form.fileCount)
    }
}

private fun mfpPayload(
    fields: String,
    fieldEntries: String? = null,
    files: String,
): String {
    val entries = if (fieldEntries == null) "" else ",\"field_entries\":$fieldEntries"
    return "{\"multipart\":{\"fields\":$fields$entries,\"files\":$files}}"
}

private fun mfpFile(
    field: String = "file",
    filename: String = "a.bin",
    contentType: String = "application/octet-stream",
    base64: String = "QQ==",
): String = "{\"field\":\"$field\",\"filename\":\"$filename\"," +
    "\"content_type\":\"$contentType\",\"base64\":\"$base64\"}"

private fun mfpFileList(vararg files: String): String = files.joinToString(",", "[", "]")

private fun mfpFiles(count: Int): String =
    (1..count).joinToString(",", "[", "]") { mfpFile(filename = "f$it.bin") }

private fun mfpIntArray(count: Int): String = (1..count).joinToString(",", "[", "]")

private fun mfpPairs(count: Int): String =
    (1..count).joinToString(",", "[", "]") { """["e$it","v$it"]""" }

private fun mfpFieldsObject(count: Int): String =
    (1..count).joinToString(",", "{", "}") { "\"k$it\":\"v\"" }

private fun mfpOk(result: MfpResult): MfpForm {
    assertTrue("expected Ok but was $result", result is MfpResult.Ok)
    return (result as MfpResult.Ok).form
}

private fun mfpErr(result: MfpResult, code: MfpErrorCode, message: String) {
    assertTrue("expected Err but was $result", result is MfpResult.Err)
    val error = (result as MfpResult.Err).error
    assertEquals(code, error.code)
    assertEquals(message, error.message)
}

private fun mfpTextParts(form: MfpForm): List<Pair<String, String>> =
    form.parts.filterIsInstance<MfpFormPart.Text>().map { it.name to it.value }

private fun mfpFileParts(form: MfpForm): List<MfpFormPart.File> =
    form.parts.filterIsInstance<MfpFormPart.File>()
