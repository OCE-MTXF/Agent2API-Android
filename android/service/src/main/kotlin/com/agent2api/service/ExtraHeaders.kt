package com.agent2api.service

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * Provider 设置里的 `extraHeaders`：用户在界面上按「Name: value」逐行填写，
 * 由适配器原样附加到上游请求头，用来适配非 `Authorization: Bearer` 的第三方端点。
 *
 * 校验口径对齐上游 `core/custom_providers.rs::validate_headers`（Android 端改为逐行尽力解析：
 * 不合法的行直接丢弃，不让坏头名在 OkHttp `Request.Builder.header` 里抛 `IllegalArgumentException`）：
 * 头名必须是 RFC 7230 token、最多 [MAX_NAME_CHARS] 字符；值非空、无控制字符、最多 [MAX_VALUE_CHARS] 字符；
 * 禁止覆盖传输层/逐跳头（Host / Content-Length / Transfer-Encoding / Connection）；最多 [MAX_ENTRIES] 条。
 */
object ExtraHeaders {

    const val MAX_ENTRIES = 16
    const val MAX_NAME_CHARS = 64
    const val MAX_VALUE_CHARS = 512

    /** 与上游 `FORBIDDEN_HEADER_NAMES` 一致：避免伪造目标主机或破坏 HTTP 帧边界。 */
    private val FORBIDDEN_NAMES = setOf("host", "content-length", "transfer-encoding", "connection")

    /** 把多行文本解析成 JSON 对象；空行与 `#` 开头的注释行忽略，同名头（不区分大小写）以最后一行为准。 */
    fun parse(text: String): JsonObject {
        // 以 lower-case 头名为键：同名但大小写不同的行合并为一条，保留最后一次出现的拼写。
        val headers = LinkedHashMap<String, Pair<String, String>>()
        text.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEach
            val separator = line.indexOfFirst { it == ':' || it == '=' }
            if (separator <= 0) return@forEach
            val name = line.substring(0, separator).trim()
            val value = line.substring(separator + 1).trim()
            if (!isValidHeader(name, value)) return@forEach
            val key = name.lowercase()
            if (key !in headers && headers.size >= MAX_ENTRIES) return@forEach
            headers[key] = name to value
        }
        return buildJsonObject { headers.values.forEach { (name, value) -> put(name, JsonPrimitive(value)) } }
    }

    /** 反向渲染，供编辑对话框回填；空对象返回空串。非法/不可发送的条目不再回填（与 [parse] 对称）。 */
    fun format(headers: JsonObject?): String {
        if (headers == null || headers.isEmpty()) return ""
        val seen = HashSet<String>()
        return headers.entries
            .mapNotNull { (name, value) ->
                val text = (value as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content ?: return@mapNotNull null
                // 值里的换行会让「Name: value」一行变多行，回填后会被 [parse] 误拆成多个头；替换为空格。
                val oneLine = text.replace('\r', ' ').replace('\n', ' ').trim()
                if (!isValidHeader(name, oneLine)) return@mapNotNull null
                if (!seen.add(name.lowercase()) || seen.size > MAX_ENTRIES) return@mapNotNull null
                "$name: $oneLine"
            }
            .joinToString("\n")
    }

    /** 头名必须是 RFC 7230 token，值不能为空/含控制字符，且不能是受保护的传输头。 */
    internal fun isValidHeader(name: String, value: String): Boolean {
        if (name.isEmpty() || name.length > MAX_NAME_CHARS || value.isEmpty() || value.length > MAX_VALUE_CHARS) return false
        if (name.lowercase() in FORBIDDEN_NAMES) return false
        if (name.any { !isTokenChar(it) }) return false
        return value.none { it == '\u007f' || (it < ' ' && it != '\t') }
    }

    private fun isTokenChar(ch: Char): Boolean = when (ch) {
        in 'a'..'z', in 'A'..'Z', in '0'..'9' -> true
        '!', '#', '$', '%', '&', '\'', '*', '+', '-', '.', '^', '_', '`', '|', '~' -> true
        else -> false
    }
}