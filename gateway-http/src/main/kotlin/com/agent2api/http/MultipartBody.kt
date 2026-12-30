package com.agent2api.http

import com.agent2api.core.GatewayError

/**
 * 极简 multipart/form-data 解析（仅在 gateway-http 内部使用）。
 *
 * 解析口径对齐源项目 `api/image_input.rs` 使用的 axum/multer：
 *  - boundary 按 RFC 2046 从 Content-Type 参数中提取：参数名大小写不敏感，支持引号包裹，
 *    忽略后续参数（如 `; charset=utf-8`），不会把其它参数值中的 `boundary=` 误当边界；
 *  - 分隔符只在行首（正文开头或 CRLF 之后）匹配，且后随 CRLF 或 `--`，正文里出现
 *    `\r\n--<boundary>` 变体时不会被误切分；
 *  - 缺少结束分隔符（`--<boundary>--`）或分隔符后不是 CRLF/`--` 视为畸形表单，抛 400。
 *
 * 正文以 ISO-8859-1 字符串承载：字节 0x00-0xFF 一一对应，二进制文件内容往返无损。
 */
internal class MultipartBody(val parts: List<Part>) {

    class Part(
        val name: String,
        val filename: String?,
        val contentType: String?,
        val bytes: ByteArray,
    ) {
        val isFile: Boolean get() = filename != null || contentType != null
    }

    companion object {
        private const val MAX_BOUNDARY_CHARS = 200
        private const val MALFORMED_MESSAGE = "无法解析 multipart/form-data，请检查 boundary"
        private const val INCOMPLETE_MESSAGE = "上传表单不完整"

        /**
         * 从 Content-Type 中提取 `boundary` 参数。支持 `boundary=abc`、
         * `boundary="a b"`、参数名大写、以及 `; charset=utf-8` 等后续参数。
         * 缺失、为空或超长（>200 字符）返回 null。
         */
        fun boundaryOf(contentType: String): String? {
            val value = headerParam(contentType, "boundary") ?: return null
            return value.takeIf { it.isNotEmpty() && it.length <= MAX_BOUNDARY_CHARS }
        }

        fun parse(body: ByteArray, boundary: String): MultipartBody {
            if (boundary.isEmpty()) throw GatewayError.badRequest(MALFORMED_MESSAGE)
            val text = String(body, Charsets.ISO_8859_1)
            val delimiter = "--$boundary"
            val parts = ArrayList<Part>()

            var cursor = findDelimiter(text, delimiter, 0)
            if (cursor < 0) return MultipartBody(parts)

            while (cursor >= 0) {
                var start = cursor + delimiter.length
                if (text.startsWith("--", start)) {
                    // 结束分隔符 `--<boundary>--`；其后的 epilogue 忽略。
                    return MultipartBody(parts)
                }
                if (!text.startsWith("\r\n", start)) throw GatewayError.badRequest(MALFORMED_MESSAGE)
                start += 2
                val next = findDelimiter(text, delimiter, start)
                if (next < 0) throw GatewayError.badRequest(INCOMPLETE_MESSAGE)
                // next 指向 `--<boundary>`，其前两字节是本段内容的结束 CRLF。
                val end = next - 2
                if (end > start) {
                    val chunk = text.substring(start, end)
                    val split = chunk.indexOf("\r\n\r\n")
                    if (split < 0) throw GatewayError.badRequest(MALFORMED_MESSAGE)
                    val headers = chunk.substring(0, split)
                    val content = chunk.substring(split + 4)
                    parts += Part(
                        name = headerParam(headers, "name") ?: "",
                        filename = headerParam(headers, "filename"),
                        contentType = headerLine(headers, "content-type"),
                        bytes = content.toByteArray(Charsets.ISO_8859_1),
                    )
                }
                cursor = next
            }
            throw GatewayError.badRequest(INCOMPLETE_MESSAGE)
        }

        /**
         * 查找合法分隔符的起始下标：必须位于正文开头或 CRLF 之后，且后随 CRLF（分隔下一段）
         * 或 `--`（结束）。返回 `--boundary` 的起始下标；未找到返回 -1。
         */
        private fun findDelimiter(text: String, delimiter: String, from: Int): Int {
            var index = text.indexOf(delimiter, from)
            while (index >= 0) {
                val atLineStart = index == 0 ||
                    (index >= 2 && text[index - 2] == '\r' && text[index - 1] == '\n')
                val after = index + delimiter.length
                val followed = text.startsWith("\r\n", after) || text.startsWith("--", after)
                if (atLineStart && followed) return index
                index = text.indexOf(delimiter, index + 1)
            }
            return -1
        }

        /** 取头部行（大小写不敏感的 `key:`），返回冒号后的裁剪值。头部块按 CRLF/LF 分行。 */
        private fun headerLine(headers: String, key: String): String? =
            headers.lineSequence()
                .firstOrNull { it.startsWith("$key:", ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()

        /**
         * 在分号分隔的参数中读取指定参数（大小写不敏感）。带引号的值支持反斜杠转义，
         * 未加引号的值读到下一个分号；扫描时跳过引号内部，因此 `filename="a;name=b"`
         * 不会污染 `name` 的取值。用于 Content-Type 的 boundary 与 Content-Disposition 的
         * name / filename。
         */
        private fun headerParam(headerValue: String, param: String): String? {
            // 参数只在所属的头部行内扫描：Ktor 的 multipart 分段会写多行头部
            // （Content-Disposition / Content-Type / Content-Length），未加引号的
            // 参数值（如 `name=model`）必须在行尾结束，否则会吞掉下一行头部。
            var lineStart = 0
            while (lineStart <= headerValue.length) {
                val breakAt = headerValue.indexOfAny(charArrayOf('\r', '\n'), lineStart)
                val lineEnd = if (breakAt < 0) headerValue.length else breakAt
                paramInLine(headerValue.substring(lineStart, lineEnd), param)?.let { return it }
                if (lineEnd >= headerValue.length) return null
                lineStart = lineEnd + 1
                if (lineStart < headerValue.length && headerValue[lineStart - 1] == '\r' &&
                    headerValue[lineStart] == '\n'
                ) {
                    lineStart++
                }
            }
            return null
        }

        /** 在单行头部内读取分号分隔的参数；引号内的分号不参与切分。 */
        private fun paramInLine(line: String, param: String): String? {
            var index = line.indexOf(';')
            while (index >= 0) {
                var i = index + 1
                while (i < line.length && line[i].isWhitespace()) i++
                val eq = line.indexOf('=', i)
                if (eq < 0) return null
                val key = line.substring(i, eq).trim()
                var j = eq + 1
                while (j < line.length && line[j].isWhitespace()) j++

                val value: String
                val nextSemicolon: Int
                if (j < line.length && line[j] == '"') {
                    val sb = StringBuilder()
                    var k = j + 1
                    while (k < line.length && line[k] != '"') {
                        if (line[k] == '\\' && k + 1 < line.length) {
                            sb.append(line[k + 1])
                            k += 2
                        } else {
                            sb.append(line[k])
                            k++
                        }
                    }
                    value = sb.toString()
                    nextSemicolon = if (k < line.length) line.indexOf(';', k + 1) else -1
                } else {
                    val next = line.indexOf(';', j)
                    val end = if (next < 0) line.length else next
                    value = line.substring(j, end).trim()
                    nextSemicolon = next
                }
                if (key.equals(param, ignoreCase = true)) return value.takeIf { it.isNotEmpty() }
                index = nextSemicolon
            }
            return null
        }
    }
}
