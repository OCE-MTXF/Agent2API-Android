package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 调试报文（debug traffic）的纯脱敏策略移植。
 *
 * 上游锚点：Agent2API v3.7.8
 * `desktop-tauri/src-tauri/server/src/server/core/debug_traffic/redact.rs`（474 行）
 * 与 `debug_traffic.rs:90-125 / :281-302`（`MAX_ENTRIES`、`SENSITIVE_HEADERS`、`REDACTED`、
 * `redact_headers`）。本对象只做「给定原始报文 → 返回脱敏后的值」的纯计算：
 * 不读写数据库、不发网络请求、不依赖协程/Android API，也不做采集（`TrafficCapture`）。
 *
 * 语义对齐要点（逐条对应 redact.rs）：
 *  - 字段名归一化：只保留 ASCII 字母数字并转小写后再查敏感名单（`X-API-Key`、`x_api_key`
 *    与 `xapikey` 等价）；请求头另有 `SENSITIVE_HEADERS` 原始小写名补充名单。
 *  - URL：去掉 userinfo、隐藏 fragment、隐藏 `copy/token/apikey/secretkey` 之后的下一段路径、
 *    查询参数按「敏感直接盖、嵌套 URL 递归脱敏、其余保留」处理并重新 form 编码。
 *  - JSON：递归脱敏；敏感键整值替换；`code` 仅在字符串值时替换；`name`/`value` 凭据记录与
 *    Cookie 记录（带 domain/path/httpOnly/secure/expires/expirationDate 任一字段）隐藏 value；
 *    嵌套 URL 键按 URL 规则处理；字符串形式的 JSON（`{`/`[` 开头）先解析再脱敏后压回字符串。
 *  - 文本：HTML/脚本等标记类内容整段替换；可解析 JSON 先脱敏；form-urlencoded 按键脱敏；
 *    声明为 JSON 却解析失败时整段替换；其余按行处理 SSE，`data:` 行内的 JSON 脱敏。
 *  - 响应隐藏：响应头 Content-Type 为标记类（html/xhtml/javascript/ecmascript）或 URL 命中
 *    CodeArts 换证、百度登录、kuku 活动、catx poll-token 端点时，响应体整体替换为占位符。
 *  - 深度上限：URL 嵌套 `> 4`、JSON 值嵌套 `> 64` 时返回占位符。
 *  - 截断：上游 v3.7.8 **不按单条大小截断正文**（`debug_traffic.rs:28`）；`truncated` 只是历史
 *    记录的遗留标记，由 [DebugTrafficEntry.truncated] 原样透传；条数上限 [MAX_ENTRIES] 是存储
 *    淘汰策略，不在本对象内执行。声明为 JSON 的正文若因历史截断而无法解析，会被整段替换。
 *
 * 与 Rust 实现的已知有意差异（均为「宁可多脱」或序列化细节，详见报告）：
 *  - 不引入 `url` crate：自研 URL 解析子集。含空白/控制字符、相对地址、无 host 的畸形地址一律
 *    视为不可信并整段替换（Rust 会先做部分百分号编码或对相对地址报错）；非 `//` 的 opaque URL
 *    （`data:`/`mailto:`）不隐藏 `token/xxx` 形态的路径段，其余查询/fragment 规则相同。
 *  - 查询串与 form 正文的键值对用 `application/x-www-form-urlencoded` 规则重编码（空格→`+`，
 *    非 `[A-Za-z0-9*._-]` 字节→`%XX`），因此占位符在 URL 查询中显示为 `%5Bredacted%5D`，
 *    嵌套 URL 会被再编码一层（与上游 `query_pairs_mut().clear().extend_pairs()` 行为一致）。
 *  - 请求头/响应头作为 [JsonObject] 处理时保留原始键名大小写；[redactHeaders] 按上游
 *    `redact_headers` 把键名转小写（同名后到覆盖）。
 *  - 非 JSON 的 `data:` 行（例如历史截断导致的残缺 JSON 或非 JSON 文本）与上游一致按原文保留；
 *    这是上游现状而非改进，见报告「遗留风险」。
 */
object DebugTrafficRedact {

    /** 脱敏占位符，与上游 `REDACTED`（`debug_traffic.rs:125`）同字面量。 */
    const val REDACTED: String = "[redacted]"

    /** 调试报文表最多保留条数（上游 `MAX_ENTRIES`，`debug_traffic.rs:90`）。纯常量，不做淘汰。 */
    const val MAX_ENTRIES: Int = 500

    /** 单次请求最多保留的真实错误尝试数（上游 `classify.rs:18`）。纯常量，不做去重/截断。 */
    const val MAX_ERROR_ATTEMPTS_PER_REQUEST: Int = 16

    /** URL 嵌套脱敏最大深度；超过（`depth > 4`）返回 [REDACTED]（上游 `redact_url`）。 */
    const val MAX_URL_NESTING_DEPTH: Int = 4

    /** JSON 值递归脱敏最大深度；超过（`depth > 64`）返回 [REDACTED]（上游 `redact_value`）。 */
    const val MAX_VALUE_NESTING_DEPTH: Int = 64

    /**
     * 上游 `SENSITIVE_HEADERS`（`debug_traffic.rs:97-122`），小写连字符原名。
     * 与 [isSensitiveHeader] 的归一化名单互补：`x-ide-token`、`cookie2` 等只能靠这里命中。
     */
    val SENSITIVE_HEADER_NAMES: Set<String> = linkedSetOf(
        "authorization",
        "proxy-authorization",
        "cookie",
        "cookie2",
        "set-cookie",
        "x-api-key",
        "x-goog-api-key",
        "api-key",
        "x-auth-token",
        "x-access-token",
        "x-refresh-token",
        "x-ide-token",
        "x-ide-auth",
        "x-workbuddy-token",
        "x-raccoon-token",
        "x-cline-token",
        "x-qoder-token",
        "x-catpaw-cookie",
        "x-autoclaw-token",
        "sgcookie",
        "x-authorization",
        "x-security-token",
        "x-acs-security-token",
        "dpop",
    )

    /** 通用敏感字段名（归一化后），对应上游 `sensitive()`（`redact.rs:12-124`）。 */
    private val SENSITIVE_FIELDS: Set<String> = hashSetOf(
        // 凭据上下文与 JWK 按容器整体隐藏，不能只盖 d 而留下 x/y 或转义后的私钥。
        "authorization",
        "auth",
        "proxyauthorization",
        "cookie",
        "cookies",
        "cookieheader",
        "sessionid",
        "sessionidss",
        "setcookie",
        "sgcookie",
        "bduss",
        "bdussbfess",
        "stoken",
        "stokenbfess",
        "stokenlist",
        "ptoken",
        "ptokenbfess",
        "bdstoken",
        "uinfo",
        "jstoken",
        "baiduid",
        "baiduidbfess",
        "token",
        "accesstoken",
        "refreshtoken",
        "idtoken",
        "authtoken",
        "oauthtoken",
        "oauthaccesstoken",
        "securitytoken",
        "sessiontoken",
        "sessionkey",
        "uploadauthtoken",
        "devicetoken",
        "sid",
        "personaltoken",
        "personalaccesstoken",
        "pat",
        "apikey",
        "accesskey",
        "accesskeyid",
        "access",
        "secret",
        "secretkey",
        "apisecret",
        "clientsecret",
        "modelappkey",
        "modelappsecret",
        "password",
        "passwd",
        "credential",
        "credentials",
        "codeartsprovidercredential",
        "oauthcontext",
        "pkcepair",
        "dpopkeypair",
        "privatekeyjwk",
        "publickeyjwk",
        "jwk",
        "dpop",
        "proof",
        "ticketid",
        "codechallenge",
        "codeverifier",
        "verifier",
        "authorizationcode",
        "smscode",
        "verificationcode",
        "captchaverifyparam",
        "alicaptchaverifyparam",
        "authcode",
        "authcodeinfo",
        "officialstate",
        "state",
        "geetestvalidate",
        "geetestseccode",
        "lotnumber",
        "captchaoutput",
        "passtoken",
        "captchaticket",
        "randstr",
        "turnstileresponse",
        "cfturnstileresponse",
        "hcaptcharesponse",
        "grecaptcharesponse",
        "jwt",
        "privatekey",
        "deviceprivatekey",
        "devicepublickey",
        "deviceinfo",
        "deviceid",
        "webid",
        "fp",
        "fingerprint",
        "svwebid",
        "teauuid",
        "webtabid",
        "decision",
        "machineid",
        "deviceidentifier",
        "devicemid",
        "signingkey",
        "secretaccesskey",
        "accesskeysecret",
        "xamzcredential",
        "xamzsignature",
        "xamzsecuritytoken",
    )

    /** 仅请求头敏感的归一化名（上游 `header_sensitive` 补充名单，`redact.rs:126-149`）。 */
    private val SENSITIVE_HEADER_ONLY: Set<String> = hashSetOf(
        "xauthorization",
        "xaccesstoken",
        "xrefreshtoken",
        "xsecuritytoken",
        "xacssecuritytoken",
        "xsignature",
        "xauthtoken",
        "xapikey",
        "xgoogapikey",
        "xapisecret",
        "xcloudidetoken",
        "xdeviceid",
        "xmachineid",
        "xdeviceproof",
        "cosymachinetoken",
        "cosymachinecode",
        "cosymachinetype",
        "dpop",
    )

    /** 仅查询参数敏感的归一化名（上游 `query_sensitive` 补充名单，`redact.rs:151-157`）。 */
    private val SENSITIVE_QUERY_ONLY: Set<String> = hashSetOf("code", "key", "signature", "sig", "state")

    /** 值应作为嵌套 URL 继续脱敏的字段（上游 `nested_url`，`redact.rs:159-174`）。 */
    private val NESTED_URL_FIELDS: Set<String> = hashSetOf(
        "url",
        "redirect",
        "redirecturi",
        "redirecturl",
        "returnurl",
        "callbackurl",
        "authcallbackurl",
        "oauthurl",
        "authurl",
        "authorizeurl",
        "navigateuri",
    )

    /** 路径中被隐藏段的「前一段」名单（上游 `redact_url` 中 `copy|token|apikey|secretkey`）。 */
    private val SECRET_PATH_PREFIXES: Set<String> = hashSetOf("copy", "token", "apikey", "secretkey")

    /** Cookie 记录判定字段（上游 `redact_value` 中的六个键）。 */
    private val COOKIE_RECORD_KEYS: List<String> =
        listOf("domain", "path", "httpOnly", "secure", "expires", "expirationDate")

    /** 标记类内容（HTML/脚本）：整段替换或整段隐藏响应体（上游 `markup_type`，`redact.rs:296-302`）。 */
    private val MARKUP_TYPES: Set<String> = hashSetOf(
        "text/html",
        "application/xhtml+xml",
        "text/javascript",
        "application/javascript",
        "text/ecmascript",
        "application/ecmascript",
    )

    /** CodeArts 换证端点（上游 `codearts_credential_response`，`redact.rs:307-312`）。 */
    private val CODEARTS_CREDENTIAL_ENDPOINTS: Set<Pair<String, String>> = hashSetOf(
        "sts.cn-north-4.myhuaweicloud.com" to "/v1/oauth2/tokens",
        "snap-access.cn-north-4.myhuaweicloud.com" to "/snap-manager/v1/login/ticket",
    )

    /** 其它会回显凭据的登录/活动端点（上游 `hide_response_parts`，`redact.rs:320-323`）。 */
    private val HIDDEN_LOGIN_ENDPOINTS: Map<String, Set<String>> = mapOf(
        "kuku.baidu.com" to setOf(
            "/operation/activitys/kukuPcSignAct/main",
            "/operation/activitys/api/getJsToken",
        ),
        "passport.baidu.com" to setOf("/v3/login/api/auth"),
        "catx.nocode.cn" to setOf("/api/gateway/passport/poll-token"),
    )

    private const val HEX = "0123456789ABCDEF"

    /** 默认严格 JSON 解析器（等价于 `serde_json::from_str::<Value>` 的严格口径）。 */
    private val STRICT_JSON: Json = Json.Default

    // ------------------------------------------------------------------
    // 名称判定
    // ------------------------------------------------------------------

    /** 上游 `normalized(name)`：仅保留 ASCII 字母数字并转小写。 */
    fun normalizedName(name: String): String {
        val out = StringBuilder(name.length)
        for (ch in name) {
            if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9') {
                out.append(ch.lowercaseChar())
            }
        }
        return out.toString()
    }

    /** 上游 `sensitive(name)`：通用敏感字段（query/header/body 共用基础名单）。 */
    fun isSensitiveField(name: String): Boolean = SENSITIVE_FIELDS.contains(normalizedName(name))

    /** 上游 `header_sensitive(name)`：通用名单或请求头补充名单。 */
    fun isSensitiveHeader(name: String): Boolean {
        val normalized = normalizedName(name)
        return SENSITIVE_FIELDS.contains(normalized) || SENSITIVE_HEADER_ONLY.contains(normalized)
    }

    /** 上游 `query_sensitive(name)`：通用名单或查询参数补充名单（`code`/`key`/`signature`/`sig`/`state`）。 */
    fun isSensitiveQueryParam(name: String): Boolean {
        val normalized = normalizedName(name)
        return SENSITIVE_FIELDS.contains(normalized) || SENSITIVE_QUERY_ONLY.contains(normalized)
    }

    /** 上游 `nested_url(name)`：该字段的字符串值应按 URL 规则脱敏。 */
    fun isNestedUrlField(name: String): Boolean = NESTED_URL_FIELDS.contains(normalizedName(name))

    // ------------------------------------------------------------------
    // URL 脱敏
    // ------------------------------------------------------------------

    /** 上游 `url(raw)`：脱敏单个 URL；空串仍为空串，无法可靠解析的地址整段替换为 [REDACTED]。 */
    fun redactUrl(raw: String): String = redactUrlAt(raw, 0)

    private fun redactUrlAt(raw: String, depth: Int): String {
        if (raw.isEmpty()) return ""
        if (depth > MAX_URL_NESTING_DEPTH) return REDACTED
        val parsed = parseUrl(raw) ?: return REDACTED

        val path = if (parsed.hasAuthority) redactPathSegments(parsed.path) else parsed.path
        val queryText = parsed.query?.let { rawQuery ->
            val pairs = parseFormPairs(rawQuery).map { (key, value) ->
                val shown = if (isSensitiveQueryParam(key)) {
                    REDACTED
                } else if (isNestedUrlField(key)) {
                    redactUrlAt(value, depth + 1)
                } else {
                    value
                }
                key to shown
            }
            serializeFormPairs(pairs)
        }

        return buildString {
            append(parsed.scheme).append(':')
            if (parsed.hasAuthority) {
                append("//").append(parsed.host)
                if (parsed.port != null) append(':').append(parsed.port)
            }
            append(path)
            if (queryText != null) append('?').append(queryText)
            if (parsed.fragment != null) append('#').append(REDACTED)
        }
    }

    /** 上游路径脱敏：`copy|token|apikey|secretkey` 之后紧邻的非空路径段替换为占位符。 */
    private fun redactPathSegments(path: String): String {
        val segments = path.split('/')
        val output = ArrayList<String>(segments.size)
        var previous = ""
        var changed = false
        for (segment in segments) {
            val hide = SECRET_PATH_PREFIXES.contains(normalizedName(previous))
            previous = segment
            if (hide && segment.isNotEmpty()) {
                changed = true
                output.add(REDACTED)
            } else {
                output.add(segment)
            }
        }
        return if (changed) output.joinToString("/") else path
    }

    /** 解析后的 URL 结构（仅保脱敏需要的部分）。 */
    private class ParsedUrl(
        val scheme: String,
        val host: String,
        val port: Int?,
        val hasAuthority: Boolean,
        val path: String,
        val query: String?,
        val fragment: String?,
    )

    /**
     * URL 解析子集（对齐 WHATWG/url crate 的常用形态）：
     *  - 必须有 `scheme:` 前缀；scheme 仅允许 `[A-Za-z][A-Za-z0-9+.-]*` 并转小写；
     *  - 首尾 C0 控制符/空格按 WHATWG 裁掉；剩余部分出现空白或控制符即视为畸形（整段隐藏）；
     *  - `//authority`：丢弃 userinfo（最后一个 `@` 之前），host 转小写，解析端口并去掉
     *    http/https/ws/wss 的默认端口（80/443），拒绝空 host 与非数字端口；
     *  - 特殊 scheme 的空路径归一化为 `/`；fragment 保留「是否存在」信息。
     * 无法可靠解析时返回 `null`，调用方按上游口径替换为 [REDACTED]。
     */
    private fun parseUrl(raw: String): ParsedUrl? {
        if (raw.isEmpty()) return null
        val text = raw.trim { it <= ' ' }
        if (text.isEmpty()) return null
        val colon = text.indexOf(':')
        if (colon <= 0) return null
        val schemeRaw = text.substring(0, colon)
        if (!isValidScheme(schemeRaw)) return null
        val scheme = schemeRaw.lowercase()
        val rest = text.substring(colon + 1)
        for (ch in rest) {
            if (ch <= ' ' || ch == '\u007f') return null
        }
        if (!rest.startsWith("//")) {
            val hash = rest.indexOf('#')
            val fragment = if (hash >= 0) rest.substring(hash + 1) else null
            val beforeHash = if (hash >= 0) rest.substring(0, hash) else rest
            val q = beforeHash.indexOf('?')
            val path = if (q >= 0) beforeHash.substring(0, q) else beforeHash
            val query = if (q >= 0) beforeHash.substring(q + 1) else null
            return ParsedUrl(scheme, "", null, false, path, query, fragment)
        }

        val afterSlashes = rest.substring(2)
        val authorityEnd = afterSlashes.indexOfFirst { it == '/' || it == '?' || it == '#' }
            .let { if (it < 0) afterSlashes.length else it }
        val authority = afterSlashes.substring(0, authorityEnd)
        val tail = afterSlashes.substring(authorityEnd)
        if (authority.isEmpty() || authority.indexOf('\\') >= 0) return null

        val at = authority.lastIndexOf('@')
        val hostPort = if (at >= 0) authority.substring(at + 1) else authority
        var host: String
        var port: Int? = null
        if (hostPort.startsWith("[")) {
            val close = hostPort.indexOf(']')
            if (close < 0) return null
            host = hostPort.substring(0, close + 1)
            val restPort = hostPort.substring(close + 1)
            if (restPort.startsWith(":")) {
                val digits = restPort.substring(1)
                if (digits.isNotEmpty()) port = parsePort(digits) ?: return null
            } else if (restPort.isNotEmpty()) {
                return null
            }
        } else {
            val c = hostPort.lastIndexOf(':')
            if (c >= 0) {
                host = hostPort.substring(0, c)
                val digits = hostPort.substring(c + 1)
                if (digits.isNotEmpty()) port = parsePort(digits) ?: return null
            } else {
                host = hostPort
            }
        }
        if (host.isEmpty()) return null
        host = host.lowercase()
        if (port != null && port == defaultPortFor(scheme)) port = null

        val hash = tail.indexOf('#')
        val fragment = if (hash >= 0) tail.substring(hash + 1) else null
        val beforeHash = if (hash >= 0) tail.substring(0, hash) else tail
        val q = beforeHash.indexOf('?')
        var path = if (q >= 0) beforeHash.substring(0, q) else beforeHash
        val query = if (q >= 0) beforeHash.substring(q + 1) else null
        if (path.isEmpty() && isSpecialScheme(scheme)) path = "/"
        return ParsedUrl(scheme, host, port, true, path, query, fragment)
    }

    private fun isValidScheme(value: String): Boolean {
        if (value.isEmpty()) return false
        for ((index, ch) in value.withIndex()) {
            val letter = ch in 'a'..'z' || ch in 'A'..'Z'
            val digit = ch in '0'..'9'
            if (index == 0) {
                if (!letter) return false
            } else if (!(letter || digit || ch == '+' || ch == '-' || ch == '.')) {
                return false
            }
        }
        return true
    }

    private fun isSpecialScheme(scheme: String): Boolean =
        scheme == "http" || scheme == "https" || scheme == "ws" || scheme == "wss" || scheme == "ftp" || scheme == "file"

    private fun defaultPortFor(scheme: String): Int? = when (scheme) {
        "http", "ws" -> 80
        "https", "wss" -> 443
        "ftp" -> 21
        else -> null
    }

    private fun parsePort(digits: String): Int? {
        if (digits.isEmpty() || digits.length > 5) return null
        for (ch in digits) if (ch !in '0'..'9') return null
        val value = digits.toIntOrNull() ?: return null
        return if (value in 0..65535) value else null
    }

    // ------------------------------------------------------------------
    // form-urlencoded 编解码（查询串与表单正文共用）
    // ------------------------------------------------------------------

    /** 解析 `a=1&b=2` 形态；空段跳过，无 `=` 时值为空串，`+` 解码为空格，`%XX` 按 UTF-8 解码。 */
    private fun parseFormPairs(raw: String): List<Pair<String, String>> {
        if (raw.isEmpty()) return emptyList()
        val out = ArrayList<Pair<String, String>>()
        for (segment in raw.split('&')) {
            if (segment.isEmpty()) continue
            val eq = segment.indexOf('=')
            if (eq < 0) {
                out.add(formDecode(segment) to "")
            } else {
                out.add(formDecode(segment.substring(0, eq)) to formDecode(segment.substring(eq + 1)))
            }
        }
        return out
    }

    /**
     * `application/x-www-form-urlencoded` 序列化（url crate `form_urlencoded::Serializer` 口径）：
     * 不编码 `A-Z a-z 0-9 * - . _`，空格写 `+`，其余字节写 `%XX`（大写十六进制）。
     */
    private fun serializeFormPairs(pairs: List<Pair<String, String>>): String {
        val out = StringBuilder()
        for ((index, pair) in pairs.withIndex()) {
            if (index > 0) out.append('&')
            out.append(formEncode(pair.first)).append('=').append(formEncode(pair.second))
        }
        return out.toString()
    }

    private fun formEncode(value: String): String {
        val out = StringBuilder(value.length)
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val code = byte.toInt() and 0xFF
            when {
                code == ' '.code -> out.append('+')
                isFormUnreserved(code) -> out.append(code.toChar())
                else -> {
                    out.append('%')
                    out.append(HEX[code ushr 4])
                    out.append(HEX[code and 0x0F])
                }
            }
        }
        return out.toString()
    }

    private fun isFormUnreserved(code: Int): Boolean =
        (code in 'a'.code..'z'.code) || (code in 'A'.code..'Z'.code) || (code in '0'.code..'9'.code) ||
            code == '*'.code || code == '-'.code || code == '.'.code || code == '_'.code

    private fun formDecode(value: String): String {
        val out = java.io.ByteArrayOutputStream(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '+') {
                out.write(' '.code)
                i++
            } else if (ch == '%' && i + 2 < value.length) {
                val high = hexValue(value[i + 1])
                val low = hexValue(value[i + 2])
                if (high >= 0 && low >= 0) {
                    out.write((high shl 4) or low)
                    i += 3
                } else {
                    out.write(ch.code)
                    i++
                }
            } else {
                val codePoint = value.codePointAt(i)
                val chars = Character.charCount(codePoint)
                val bytes = value.substring(i, i + chars).toByteArray(Charsets.UTF_8)
                out.write(bytes, 0, bytes.size)
                i += chars
            }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun hexValue(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> -1
    }

    // ------------------------------------------------------------------
    // 请求头脱敏
    // ------------------------------------------------------------------

    /**
     * 上游 `redact_headers`（`debug_traffic.rs:288-302`）：键名转小写、后到覆盖；
     * 凭据头替换为 [REDACTED]（`header_sensitive` 或 [SENSITIVE_HEADER_NAMES] 命中），
     * `location`/`referer` 按 URL 规则脱敏，其余原样。
     */
    fun redactHeaders(headers: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>(headers.size)
        for ((name, value) in headers) {
            val lower = name.lowercase()
            out[lower] = when {
                isSensitiveHeader(name) || SENSITIVE_HEADER_NAMES.contains(lower) -> REDACTED
                lower == "location" || lower == "referer" -> redactUrl(value)
                else -> value
            }
        }
        return out
    }

    /**
     * 上游私有 `headers(&mut Value)`（`redact.rs:399-413`）：保留键名大小写，
     * 凭据头整值替换（不看值类型），`location`/`referer` 的字符串值按 URL 脱敏。
     */
    fun redactHeaderObject(headers: JsonObject): JsonObject {
        val out = LinkedHashMap<String, JsonElement>(headers.size)
        for ((name, value) in headers) {
            val lower = name.lowercase()
            out[name] = when {
                isSensitiveHeader(name) || SENSITIVE_HEADER_NAMES.contains(lower) -> JsonPrimitive(REDACTED)
                lower == "location" || lower == "referer" ->
                    if (value is JsonPrimitive && value.isString) JsonPrimitive(redactUrl(value.content)) else value
                else -> value
            }
        }
        return JsonObject(out)
    }

    // ------------------------------------------------------------------
    // JSON 脱敏
    // ------------------------------------------------------------------

    /** 上游 `value(&Value)`（`redact.rs:236-288`）：返回脱敏后的新值，不修改入参。 */
    fun redactJson(value: JsonElement): JsonElement = redactJsonAt(value, 0)

    private fun redactJsonAt(value: JsonElement, depth: Int): JsonElement {
        if (depth > MAX_VALUE_NESTING_DEPTH) return JsonPrimitive(REDACTED)
        return when (value) {
            is JsonObject -> redactObject(value, depth)
            is JsonArray -> JsonArray(value.map { redactJsonAt(it, depth + 1) })
            is JsonPrimitive -> {
                if (!value.isString) {
                    value
                } else {
                    val raw = value.content
                    val trimmed = raw.trim()
                    if (trimmed.isNotEmpty() && (trimmed.startsWith('{') || trimmed.startsWith('['))) {
                        val nested = parseJsonOrNull(trimmed)
                        if (nested != null) {
                            JsonPrimitive(redactJsonAt(nested, depth + 1).toString())
                        } else {
                            value
                        }
                    } else {
                        value
                    }
                }
            }
        }
    }

    private fun redactObject(fields: JsonObject, depth: Int): JsonObject {
        // 凭据上下文与 Cookie 记录：name/value 成对出现时整体隐藏 value，避免只盖 d 而漏出其它键。
        val nameElement = fields["name"]
        val valueElement = fields["value"]
        val nameIsString = nameElement is JsonPrimitive && nameElement.isString
        val valueIsString = valueElement is JsonPrimitive && valueElement.isString
        val namedSecret = nameIsString && isSensitiveField((nameElement as JsonPrimitive).content)
        val cookieRecord = nameIsString && valueIsString && COOKIE_RECORD_KEYS.any { fields.containsKey(it) }
        val hideValue = (namedSecret || cookieRecord) && fields.containsKey("value")

        val out = LinkedHashMap<String, JsonElement>(fields.size)
        for ((key, child) in fields) {
            val shown: JsonElement = when {
                isSensitiveField(key) -> JsonPrimitive(REDACTED)
                normalizedName(key) == "code" && child is JsonPrimitive && child.isString -> JsonPrimitive(REDACTED)
                isNestedUrlField(key) -> {
                    if (child is JsonPrimitive && child.isString) JsonPrimitive(redactUrl(child.content))
                    else redactJsonAt(child, depth + 1)
                }
                else -> redactJsonAt(child, depth + 1)
            }
            out[key] = if (hideValue && key == "value") JsonPrimitive(REDACTED) else shown
        }
        return JsonObject(out)
    }

    /** 严格的 JSON number 文法（RFC 8259），用于拒绝 kotlinx 宽松顶层字面量（`01`、`0x10`、`NaN`、`[DONE]` 等）。 */
    private val JSON_NUMBER = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")

    /**
     * 等价 `serde_json::from_str::<Value>` 的严格解析入口。
     *
     * kotlinx `Json.parseToJsonElement` 在顶层接受未加引号的裸字面量（实测 `abc`、`access_token=...`、
     * `[DONE]`、`01`、`0x10`、`NaN`、`truex` 都会解析成 `JsonLiteral`），比 serde 宽松得多；若直接使用，
     * form-urlencoded 正文会被误判为 JSON 而绕过按键脱敏。这里先按首字符与 JSON number 文法把关，
     * 再递归校验解析结果里不存在非字符串、非 `true/false/null`、非合法数字的裸字面量。
     */
    private fun parseJsonOrNull(text: String): JsonElement? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        val first = trimmed[0]
        val element: JsonElement = when {
            first == '{' || first == '[' || first == '"' -> try {
                STRICT_JSON.parseToJsonElement(trimmed)
            } catch (_: Exception) {
                return null
            }
            trimmed == "true" || trimmed == "false" || trimmed == "null" -> try {
                STRICT_JSON.parseToJsonElement(trimmed)
            } catch (_: Exception) {
                return null
            }
            JSON_NUMBER.matches(trimmed) -> try {
                STRICT_JSON.parseToJsonElement(trimmed)
            } catch (_: Exception) {
                return null
            }
            else -> return null
        }
        if (!hasOnlyStrictLiterals(element)) return null
        return element
    }

    private fun hasOnlyStrictLiterals(element: JsonElement): Boolean = when (element) {
        is JsonObject -> element.values.all { hasOnlyStrictLiterals(it) }
        is JsonArray -> element.all { hasOnlyStrictLiterals(it) }
        is JsonPrimitive -> element.isString || element is JsonNull ||
            element.content == "true" || element.content == "false" || JSON_NUMBER.matches(element.content)
    }

    // ------------------------------------------------------------------
    // Content-Type 判定与响应隐藏
    // ------------------------------------------------------------------

    /** 上游 `content_type`（`redact.rs:290-294`）：首个名为 `content-type`（忽略大小写）且值为字符串的头。 */
    fun contentType(headers: JsonObject?): String? {
        if (headers == null) return null
        for ((name, value) in headers) {
            if (name.equals("content-type", ignoreCase = true)) {
                if (value is JsonPrimitive && value.isString) return value.content
            }
        }
        return null
    }

    private fun mimeKind(contentType: String?): String? =
        contentType?.split(';')?.firstOrNull()?.trim()?.lowercase()

    /** 上游 `markup_type`：text/html、application/xhtml+xml、text/javascript、application/javascript、text/ecmascript、application/ecmascript。 */
    private fun isMarkupType(contentType: String?): Boolean = mimeKind(contentType)?.let { MARKUP_TYPES.contains(it) } == true

    private fun isFormContentType(contentType: String?): Boolean =
        mimeKind(contentType) == "application/x-www-form-urlencoded"

    private fun isJsonContentType(contentType: String?): Boolean {
        val kind = mimeKind(contentType) ?: return false
        return kind == "application/json" || kind.endsWith("+json")
    }

    /**
     * 上游 `hide_response_parts`（`redact.rs:314-324`）：响应头为标记类，或 URL 命中
     * CodeArts 换证（https 且默认 443）与 kuku/passport/catx 登录端点时，响应体需整体隐藏。
     * 判定不依赖正文解析或 HTTP 成功码。
     */
    fun hideResponseParts(url: String, responseHeaders: JsonObject?): Boolean {
        if (isMarkupType(contentType(responseHeaders))) return true
        val parsed = parseUrl(url) ?: return false
        val path = parsed.path.trimEnd('/')
        if (parsed.scheme == "https" && effectivePort(parsed) == 443 &&
            CODEARTS_CREDENTIAL_ENDPOINTS.contains(parsed.host to path)
        ) {
            return true
        }
        val hiddenPaths = HIDDEN_LOGIN_ENDPOINTS[parsed.host]
        return hiddenPaths != null && hiddenPaths.contains(path)
    }

    private fun effectivePort(parsed: ParsedUrl): Int? = parsed.port ?: defaultPortFor(parsed.scheme)

    /** 上游 `hide_response(entry)`：按条目当前 URL 与响应头判定。 */
    fun hideResponse(entry: DebugTrafficEntry): Boolean = hideResponseParts(entry.url, entry.responseHeaders)

    // ------------------------------------------------------------------
    // 文本/SSE/JSON 正文脱敏
    // ------------------------------------------------------------------

    /** 上游 `text(raw, content_type)`（`redact.rs:330-397`）。 */
    fun redactText(raw: String, contentType: String?): String {
        // 网页和脚本可能把令牌拆成表达式，不能依靠 JSON 字段扫描保证脱敏。
        val prefix = raw.trimStart { it.isWhitespace() || it == '\uFEFF' }
        if (isMarkupType(contentType) || prefix.startsWith('<')) return REDACTED

        val parsed = parseJsonOrNull(raw)
        if (parsed != null) return redactJson(parsed).toString()

        if (isFormContentType(contentType)) {
            val pairs = parseFormPairs(raw).map { (key, value) ->
                val shown = if (isSensitiveQueryParam(key)) {
                    REDACTED
                } else if (isNestedUrlField(key)) {
                    redactUrl(value)
                } else {
                    value
                }
                key to shown
            }
            return serializeFormPairs(pairs)
        }

        if (isJsonContentType(contentType)) return REDACTED

        return redactPlainOrSseLines(raw)
    }

    /** 正文脱敏的便捷入口：按响应/请求头里的 `Content-Type` 取类型。 */
    fun redactBodyText(raw: String, headers: JsonObject?): String = redactText(raw, contentType(headers))

    /** 上游 `text()` 尾部：按 `\n` 切行（保留行尾 `\r\n`/`\n`），逐行脱敏 `data:` JSON 与裸 JSON。 */
    private fun redactPlainOrSseLines(raw: String): String {
        val output = StringBuilder(raw.length)
        var index = 0
        while (index < raw.length) {
            val newline = raw.indexOf('\n', index)
            val lineEnd = if (newline < 0) raw.length else newline + 1
            val line = raw.substring(index, lineEnd)
            index = lineEnd

            val body: String
            val ending: String
            if (line.endsWith("\r\n")) {
                body = line.substring(0, line.length - 2)
                ending = "\r\n"
            } else if (line.endsWith("\n")) {
                body = line.substring(0, line.length - 1)
                ending = "\n"
            } else {
                body = line
                ending = ""
            }

            if (body.startsWith("data:")) {
                val data = body.substring("data:".length)
                val trimmed = data.trim()
                // 上游：`let leading = &data[..data.len() - data.trim_start().len()]`，只回填前导空白；
                // 不能用 `trim()` 后的长度差，否则尾部空白（如 `data: {...}\r`）会把 JSON 首字符误算进 leading。
                val leading = data.substring(0, data.length - data.trimStart().length)
                val parsed = parseJsonOrNull(trimmed)
                if (parsed != null) {
                    output.append("data:").append(leading).append(redactJson(parsed).toString())
                } else {
                    output.append(body)
                }
            } else {
                val parsed = parseJsonOrNull(body)
                if (parsed != null) {
                    output.append(redactJson(parsed).toString())
                } else {
                    output.append(body)
                }
            }
            output.append(ending)
        }
        return output.toString()
    }

    // ------------------------------------------------------------------
    // 条目级脱敏（上游 `entry` / `error_attempt`）
    // ------------------------------------------------------------------

    /**
     * 上游 `redact::entry(&mut TrafficEntry)`（`redact.rs:435-460`）：
     * 依次处理 URL、请求头、请求体、响应头、响应体，再逐个处理 `errorAttempts`。
     * 处理顺序与上游一致：先脱敏请求头，再用其 `Content-Type` 处理字符串请求体；
     * 先脱敏响应头，再用其 `Content-Type` 与（已脱敏的）URL 决定响应体是否整体隐藏。
     */
    fun redactEntry(entry: DebugTrafficEntry): DebugTrafficEntry {
        val url = redactUrl(entry.url)
        val requestHeaders = redactHeaderObject(entry.requestHeaders)
        val requestBody = redactBodyValue(entry.requestBody, requestHeaders)
        val responseHeaders = entry.responseHeaders?.let { redactHeaderObject(it) }
        val hidden = hideResponseParts(url, responseHeaders)
        val responseBody = entry.responseBody?.let { raw ->
            if (hidden) REDACTED else redactText(raw, contentType(responseHeaders))
        }
        val attempts = entry.errorAttempts.map { redactErrorAttempt(it) }
        return entry.copy(
            url = url,
            requestHeaders = requestHeaders,
            requestBody = requestBody,
            responseHeaders = responseHeaders,
            responseBody = responseBody,
            errorAttempts = attempts,
        )
    }

    /** 上游 `redact::error_attempt`（`redact.rs:415-433`）：单条失败尝试的脱敏。 */
    fun redactErrorAttempt(attempt: DebugTrafficErrorAttempt): DebugTrafficErrorAttempt {
        val url = redactUrl(attempt.url)
        val requestHeaders = redactHeaderObject(attempt.requestHeaders)
        val requestBody = redactBodyValue(attempt.requestBody, requestHeaders)
        val responseHeaders = attempt.responseHeaders?.let { redactHeaderObject(it) }
        val hidden = hideResponseParts(url, responseHeaders)
        val responseBody = attempt.responseBody?.let { raw ->
            if (hidden) REDACTED else redactText(raw, contentType(responseHeaders))
        }
        return attempt.copy(
            url = url,
            requestHeaders = requestHeaders,
            requestBody = requestBody,
            responseHeaders = responseHeaders,
            responseBody = responseBody,
        )
    }

    /** 上游 `entry` 中的分支：字符串按 `text(raw, content_type)` 处理，其余值走 `value(&value)`。 */
    private fun redactBodyValue(body: JsonElement, headers: JsonObject): JsonElement =
        if (body is JsonPrimitive && body.isString) {
            JsonPrimitive(redactText(body.content, contentType(headers)))
        } else {
            redactJson(body)
        }
}

/**
 * 调试报文条目的纯数据投影（对应上游 `TrafficEntry`，`debug_traffic.rs:240-275`）。
 * 仅承载脱敏所需与需原样透传的字段：`id`/`ts`/`provider`/`status`/`truncated`/`captureMode`
 * 不参与脱敏，由 [DebugTrafficRedact.redactEntry] 原样带回。
 *
 * @property truncated 历史记录的截断标记。v3.7.8 采集的正文不截断，本对象也不会据此裁剪正文。
 */
data class DebugTrafficEntry(
    val id: String = "",
    val ts: Long = 0L,
    val url: String = "",
    val provider: String = "",
    val requestHeaders: JsonObject = JsonObject(emptyMap()),
    val requestBody: JsonElement = JsonNull,
    val status: Int? = null,
    val responseHeaders: JsonObject? = null,
    val responseBody: String? = null,
    val truncated: Boolean = false,
    val captureMode: String = "all",
    val errorAttempts: List<DebugTrafficErrorAttempt> = emptyList(),
)

/**
 * 单条失败尝试的脱敏相关字段投影（对应上游 `ErrorAttemptEntry` 中会被 `redact::error_attempt`
 * 触碰的 url / request_headers / request_body / response_headers / response_body）。
 * 上游的 `status`/`category`/`occurrences`/`reason` 等元数据不参与脱敏，本纯模块不建模。
 */
data class DebugTrafficErrorAttempt(
    val url: String = "",
    val requestHeaders: JsonObject = JsonObject(emptyMap()),
    val requestBody: JsonElement = JsonNull,
    val responseHeaders: JsonObject? = null,
    val responseBody: String? = null,
)
