package com.agent2api.core.security

import java.util.Locale

/**
 * 反向代理感知的 scheme / host / origin 解析纯 Kotlin 内核（v3.7.7 P5-12 暂存移植）。
 *
 * 逐条对齐上游 v3.7.7 `desktop-tauri/src-tauri/server/src/server/trusted_proxies.rs`
 * （`normalize_ip` :26-34；`Cidr` :37-109；`TrustedProxies::parse` :119-133；
 * `is_trusted_peer(_with)` :185-192；`resolve_request_scheme(_with)` :199-228；
 * `is_valid_forwarded_host` :230-239；`resolve_request_host(_with)` :246-281；
 * `peer_from_extensions` :284-288；`native_tls_from_extensions` :291-295）、
 * `tls.rs:21-31`（`NativeTlsConnection` 由服务端 TLS 接受路径写入请求扩展，客户端不可伪造）、
 * `api/tool_runtime.rs:35-52`（`base_url`：Host 原样保留、缺省回落 `127.0.0.1:{port}`、绝不注入网关端口）、
 * `api/tool_runtime.rs:431-474`（`base_url_preserves_*` 单测）、
 * `api/panel_oauth.rs:26-71`（`validate_explicit_origin` / `infer_request_origin`）。
 *
 * 纯 Kotlin：无 I/O、无 Android / OkHttp / axum 依赖、不读系统时钟、不读环境变量。
 * 可信代理集合、请求头、直连对端 IP、原生 TLS 标记全部由调用方显式传入，同一入参恒得同一结果。
 * 这是可独立单测、之后直接落到 gateway-core 的暂存文件（gateway-core 当前冻结，尚未接线）。
 *
 * 安全语义（与上游一致）：
 *  - **未配置可信代理（空集合）时绝不采信任何转发头**，scheme 恒 `http`、host 恒取 Host；
 *  - 仅当直连对端命中可信代理 CIDR 时，才采信 `X-Forwarded-Proto` 首段 / `X-Forwarded-Host` 首段；
 *  - 原生 TLS 标记优先于一切请求头，恒 `https` —— 该布尔值必须来自连接层（Android 等价于
 *    `NativeTlsConnection` 的不可伪造标记），**绝不能从请求头推导**；
 *  - `X-Forwarded-Host` 必须通过 authority 语法校验（拒绝空值、空白 / 控制字符、`/`、`@`、
 *    畸形端口等），非法则整体忽略并回落到 Host；
 *  - Host 缺失或全空白时回落 `127.0.0.1:{fallbackPort}`；Host 存在时**原样保留（含端口）**，
 *    绝不因为分端口部署而替换成内部网关端口（#1125）；
 *  - `X-Forwarded-Proto` / `X-Forwarded-Host` 只取第一条请求头的第一个逗号分段（与上游
 *    `headers.get(...).split(',').next()` 一致），其余分段忽略。
 *
 * 移植边界（由接线层负责，本文件不实现）：
 *  - 从 Ktor / 原生连接上下文提取 peer IP 与原生 TLS 标记并调用本文件（上游
 *    `peer_from_extensions` / `native_tls_from_extensions`）；
 *  - `AGENT2API_TRUSTED_PROXIES` 的环境变量读取、进程内缓存与无效条目日志（上游 :149-177）；
 *    Android 集成应复用同一配置键，非法条目不阻断启动、只忽略；
 *  - `resolve_client_ip(_with)` / `extract_from_xff`（上游 :180-182、:297-346）**未移植**：
 *    客户端真实 IP 属于 IP 白名单 / 黑名单的运行面，Android 已有 `IpWhitelist.kt` /
 *    `IpBlacklist.kt` 负责地址解析；若后续需要，可单独按上游从右向左剥离语义补一个纯文件；
 *  - 回调 URL / 面板 OAuth 起始 URL 的组装与下发、`origin` 查询参数读取、错误响应。
 *
 * 与上游的明确差异（均不影响四个上游单测）：
 *  - 上游 `HeaderMap` 的值是字节，`to_str()` 对非可见 ASCII 会失败；JVM `String` 已是文本，
 *    因此本文件对 header 值不做 `to_str()` 等价校验，只按 String 语义处理；
 *  - `axum::http::uri::Authority` 的完整语法未逐字节复刻：本文件接受 ASCII 字母数字、
 *    `-._~` 与常见 sub-delims，拒绝 `%` 编码主机、IPvFuture、zone-id（`%eth0`）与非 ASCII
 *    IDN 原文；对 `X-Forwarded-Host` 的安全过滤比上游更保守；
 *  - `url::Url::parse`（`validate_explicit_origin`）同理未做 IDNA / 百分号编码规范化，
 *    非 ASCII 与 `%` 主机一律拒绝，输出统一小写 scheme / host 并按 scheme 省略默认端口。
 */
object ProxyOriginPolicy {

    /** 上游 `trusted_proxies.rs:23 ENV_TRUSTED_PROXIES`；读取与缓存由接线层负责。 */
    const val ENV_TRUSTED_PROXIES: String = "AGENT2API_TRUSTED_PROXIES"

    /** 上游面板 / 网关默认端口（`panel_oauth.rs:69` 的 `3065`），供接线层作为 fallbackPort。 */
    const val DEFAULT_GATEWAY_PORT: Int = 3065

    const val SCHEME_HTTP: String = "http"
    const val SCHEME_HTTPS: String = "https"

    private const val HEADER_HOST = "host"
    private const val HEADER_FORWARDED_PROTO = "x-forwarded-proto"
    private const val HEADER_FORWARDED_HOST = "x-forwarded-host"

    /** 上游 `normalize_ip` :26-34：IPv4-mapped IPv6（`::ffff:a.b.c.d`）折叠为标准 IPv4。 */
    fun normalize(address: ProxyOriginAddress): ProxyOriginAddress = when (address) {
        is ProxyOriginAddress.V4 -> address
        is ProxyOriginAddress.V6 -> address.mappedV4() ?: address
    }

    /** 严格解析 IPv4 / IPv6 字面量（对应 Rust `IpAddr::from_str`，不 trim、拒绝前导零）。 */
    fun parseAddress(text: String): ProxyOriginAddress? {
        if (text.isEmpty()) return null
        popParseIpv4(text)?.let { return ProxyOriginAddress.V4(it) }
        return popParseIpv6(text)
    }

    /** 上游 `is_trusted_peer_with` :190-192：空白名单恒不信任；对端 IP 先规范化再匹配。 */
    fun isTrustedPeer(peer: ProxyOriginAddress, trusted: ProxyOriginTrustedProxies): Boolean =
        !trusted.isEmpty && trusted.contains(normalize(peer))

    /**
     * 上游 `is_valid_forwarded_host` :230-239：空串、空白 / 控制字符、`/`、`@` 一律拒绝，
     * 其余必须能按 `http::uri::Authority` 的 `host[:port]` 语法解析。
     */
    fun isValidForwardedHost(candidate: String): Boolean {
        if (candidate.isEmpty()) return false
        if (candidate.any { it.isWhitespace() || popIsControl(it) || it == '/' || it == '@' }) return false
        return popParseOriginAuthority(candidate) != null
    }

    /**
     * 上游 `resolve_request_scheme_with` :208-228（纯函数版）。
     *
     * 1. `nativeTls == true` 恒返回 [SCHEME_HTTPS]（不可伪造的连接标记优先）；
     * 2. 否则仅当 [peer] 命中 [trusted] 且 `X-Forwarded-Proto` 首段（trim 后）忽略大小写等于
     *    `https` 时返回 [SCHEME_HTTPS]；
     * 3. 其余（含无 peer、来源不可信、未配置可信代理）一律 [SCHEME_HTTP]。
     *
     * @param nativeTls 必须由连接层给出，绝不可从请求头推导。
     */
    fun resolveRequestScheme(
        peer: ProxyOriginAddress?,
        headers: ProxyOriginHeaders,
        nativeTls: Boolean,
        trusted: ProxyOriginTrustedProxies,
    ): String {
        if (nativeTls) return SCHEME_HTTPS
        if (peer != null && isTrustedPeer(peer, trusted)) {
            val forwardedProto = headers.firstValue(HEADER_FORWARDED_PROTO)
                ?.split(',')?.firstOrNull()?.trim()
            if (forwardedProto != null && forwardedProto.equals(SCHEME_HTTPS, ignoreCase = true)) {
                return SCHEME_HTTPS
            }
        }
        return SCHEME_HTTP
    }

    /**
     * 上游 `resolve_request_host_with` :256-281（纯函数版）。
     *
     * 仅当 [allowForwardedHost] 且 [peer] 命中 [trusted] 时，采信合法 `X-Forwarded-Host` 首段；
     * 否则原样保留 Host（trim、非空），缺失时回落 `127.0.0.1:{fallbackPort}`。
     *
     * @param fallbackPort 必须落在 `0..65535`（对应上游 `u16`）。
     */
    fun resolveRequestHost(
        peer: ProxyOriginAddress?,
        headers: ProxyOriginHeaders,
        fallbackPort: Int,
        allowForwardedHost: Boolean,
        trusted: ProxyOriginTrustedProxies,
    ): String {
        require(fallbackPort in 0..65535) { "fallbackPort must fit u16: $fallbackPort" }
        if (allowForwardedHost && peer != null && isTrustedPeer(peer, trusted)) {
            val forwarded = headers.firstValue(HEADER_FORWARDED_HOST)
                ?.split(',')?.firstOrNull()?.trim()
            if (forwarded != null && isValidForwardedHost(forwarded)) {
                return forwarded
            }
        }
        return popHostHeader(headers, fallbackPort)
    }

    /**
     * 上游 `api/tool_runtime.rs:40-52 base_url`：工具地址只沿用请求 Host，**不读取
     * `X-Forwarded-Host`**（与 [resolveRequestHost] 的差异是上游有意为之：工具端点返回给客户端
     * 的入口就是 Host，反代改写外部 host 的场景由面板 OAuth 的 [inferRequestOrigin] 负责）。
     *
     * - Host 原样保留（包括显式端口；反代省略标准端口时也不会补 `:3065`）；
     * - Host 缺失 / 全空白时回落 `127.0.0.1:{fallbackPort}`；
     * - scheme 走 [resolveRequestScheme]（原生 TLS 恒 https，否则仅可信反代采信 forwarded proto）。
     */
    fun baseUrl(
        peer: ProxyOriginAddress?,
        headers: ProxyOriginHeaders,
        nativeTls: Boolean,
        fallbackPort: Int,
        trusted: ProxyOriginTrustedProxies,
    ): String {
        require(fallbackPort in 0..65535) { "fallbackPort must fit u16: $fallbackPort" }
        val host = popHostHeader(headers, fallbackPort)
        val scheme = resolveRequestScheme(peer, headers, nativeTls, trusted)
        return "$scheme://$host"
    }

    /**
     * 上游 `api/panel_oauth.rs:26-56 validate_explicit_origin`：校验显式 origin 参数。
     *
     * 规则：trim 后非空且无空白 / 控制字符；去掉一个尾随 `/` 后必须是 `http(s)://authority`；
     * authority 之后不得再有 `/`、`?`、`#`、`@`（拒绝路径 / 查询 / 片段 / userinfo）；
     * scheme 只接受 http/https；host 必填；输出小写 scheme / host，按 scheme 省略默认端口
     * （http:80、https:443），显式非默认端口保留。非法返回 `null`。
     */
    fun validateExplicitOrigin(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || popIsControl(it) }) return null
        val normalizedInput = if (trimmed.endsWith('/')) trimmed.dropLast(1) else trimmed
        val schemeEnd = normalizedInput.indexOf("://")
        if (schemeEnd <= 0) return null
        val schemeRaw = normalizedInput.substring(0, schemeEnd)
        if (!schemeRaw.equals(SCHEME_HTTP, ignoreCase = true) &&
            !schemeRaw.equals(SCHEME_HTTPS, ignoreCase = true)
        ) {
            return null
        }
        val scheme = schemeRaw.lowercase(Locale.ROOT)
        val authorityText = normalizedInput.substring(schemeEnd + 3)
        if (authorityText.isEmpty()) return null
        if (authorityText.contains('/') || authorityText.contains('?') ||
            authorityText.contains('#') || authorityText.contains('@')
        ) {
            return null
        }
        val authority = popParseOriginAuthority(authorityText) ?: return null
        val defaultPort = if (scheme == SCHEME_HTTP) 80 else 443
        return if (authority.port == null || authority.port == defaultPort) {
            "$scheme://${authority.host}"
        } else {
            "$scheme://${authority.host}:${authority.port}"
        }
    }

    /**
     * 上游 `api/panel_oauth.rs:58-71 infer_request_origin`：显式 origin 合法则优先，
     * 否则用可信反代感知的 scheme + host 拼出 `scheme://host`。
     *
     * host 解析调用 [resolveRequestHost] 且 `allowForwardedHost = true`（面板 OAuth 需要反代外部 host），
     * 这与 [baseUrl] 只认 Host 的口径不同，二者不可互换。
     */
    fun inferRequestOrigin(
        peer: ProxyOriginAddress?,
        headers: ProxyOriginHeaders,
        nativeTls: Boolean,
        fallbackPort: Int,
        trusted: ProxyOriginTrustedProxies,
        explicitOrigin: String? = null,
    ): String {
        val explicit = explicitOrigin?.let { validateExplicitOrigin(it) }
        if (explicit != null) return explicit
        val scheme = resolveRequestScheme(peer, headers, nativeTls, trusted)
        val host = resolveRequestHost(peer, headers, fallbackPort, allowForwardedHost = true, trusted = trusted)
        return "$scheme://$host"
    }

    /**
     * 按显式 scheme / host / port 组装 origin（任务要求的辅助函数；上游等价逻辑散落在
     * `panel_oauth.rs:52-55` 的格式化分支）。
     *
     * - scheme 只接受 http/https（忽略大小写，输出小写）；host 必填，可为域名 / IPv4 /
     *   方括号 IPv6（`[::1]`），不接受裸 IPv6；
     * - port 为 `null` 或等于 scheme 默认端口（80 / 443）时省略，其余 `0..65535` 显式拼接；
     * - 任一入参非法返回 `null`。
     */
    fun assembleOrigin(scheme: String, host: String, port: Int? = null): String? {
        val normalizedScheme = scheme.lowercase(Locale.ROOT)
        if (normalizedScheme != SCHEME_HTTP && normalizedScheme != SCHEME_HTTPS) return null
        if (port != null && port !in 0..65535) return null
        val hostText = when {
            host.startsWith("[") && host.endsWith("]") -> {
                val inner = host.substring(1, host.length - 1)
                val v6 = popParseIpv6(inner) ?: return null
                "[" + popFormatV6(v6.high, v6.low) + "]"
            }
            host.contains(':') -> return null
            !popIsValidRegName(host) -> return null
            else -> host.lowercase(Locale.ROOT)
        }
        val defaultPort = if (normalizedScheme == SCHEME_HTTP) 80 else 443
        return if (port == null || port == defaultPort) {
            "$normalizedScheme://$hostText"
        } else {
            "$normalizedScheme://$hostText:$port"
        }
    }

    // ------------------------------------------------------------------
    // object 内部 helper（私有，仅本文件可见）
    // ------------------------------------------------------------------

    private fun popHostHeader(headers: ProxyOriginHeaders, fallbackPort: Int): String {
        val host = headers.firstValue(HEADER_HOST)?.trim()
        return if (!host.isNullOrEmpty()) host else "127.0.0.1:$fallbackPort"
    }

    private fun popIsControl(ch: Char): Boolean =
        ch.code in 0x00..0x1F || ch.code in 0x7F..0x9F

    private data class PopOriginAuthority(val host: String, val port: Int?)

    private fun popParseOriginAuthority(raw: String): PopOriginAuthority? {
        if (raw.isEmpty()) return null
        if (raw.startsWith("[")) {
            val close = raw.indexOf(']')
            if (close <= 1) return null
            val inner = raw.substring(1, close)
            val v6 = popParseIpv6(inner) ?: return null
            val after = raw.substring(close + 1)
            val port = when {
                after.isEmpty() -> null
                after.startsWith(":") -> popParsePort(after.substring(1)) ?: return null
                else -> return null
            }
            return PopOriginAuthority("[" + popFormatV6(v6.high, v6.low) + "]", port)
        }
        if (raw.contains('[') || raw.contains(']')) return null
        val colon = raw.indexOf(':')
        if (colon >= 0) {
            if (raw.indexOf(':', colon + 1) >= 0) return null
            val host = raw.substring(0, colon)
            val port = popParsePort(raw.substring(colon + 1)) ?: return null
            if (!popIsValidRegName(host)) return null
            return PopOriginAuthority(host.lowercase(Locale.ROOT), port)
        }
        if (!popIsValidRegName(raw)) return null
        return PopOriginAuthority(raw.lowercase(Locale.ROOT), null)
    }

    private fun popParsePort(raw: String): Int? {
        if (raw.isEmpty()) return null
        if (!raw.all { it in '0'..'9' }) return null
        val value = raw.toIntOrNull() ?: return null
        return if (value in 0..65535) value else null
    }

    /**
     * 近似 `http::uri::Authority` 的 reg-name 主机字符集（比上游保守：不接受 `%` 编码与
     * 非 ASCII / IDN 原文）。允许 ASCII 字母数字、`-._~` 与常见 sub-delims。
     */
    private fun popIsValidRegName(host: String): Boolean {
        if (host.isEmpty()) return false
        return host.all { ch ->
            ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' ||
                ch == '-' || ch == '.' || ch == '_' || ch == '~' ||
                ch == '!' || ch == '$' || ch == '&' || ch == '\'' ||
                ch == '(' || ch == ')' || ch == '*' || ch == '+' ||
                ch == ';' || ch == '='
        }
    }

    /** 严格 IPv4 解析，返回 0..0xFFFFFFFF 的打包值；拒绝前导零 / 越界 / 缺段 / 非 ASCII 数字。 */
    private fun popParseIpv4(text: String): Long? {
        val parts = text.split('.')
        if (parts.size != 4) return null
        var value = 0L
        for (part in parts) {
            if (part.isEmpty() || part.length > 3) return null
            if (part.length > 1 && part[0] == '0') return null
            var octet = 0
            for (ch in part) {
                if (ch !in '0'..'9') return null
                octet = octet * 10 + (ch - '0')
            }
            if (octet > 255) return null
            value = (value shl 8) or octet.toLong()
        }
        return value
    }

    private fun popParseIpv6(text: String): ProxyOriginAddress.V6? {
        if (text.isEmpty() || text.contains('%')) return null
        val groups = ArrayList<Int>(8)
        val compressor = text.indexOf("::")
        if (compressor < 0) {
            val pieces = text.split(':')
            if (pieces.size != 8) return null
            if (!popAppendIpv6Pieces(pieces, allowEmbeddedV4AtEnd = true, out = groups)) return null
            if (groups.size != 8) return null
        } else {
            if (text.indexOf("::", compressor + 2) >= 0) return null
            val headText = text.substring(0, compressor)
            val tailText = text.substring(compressor + 2)
            val headPieces = if (headText.isEmpty()) emptyList() else headText.split(':')
            val tailPieces = if (tailText.isEmpty()) emptyList() else tailText.split(':')
            val headGroups = ArrayList<Int>(8)
            val tailGroups = ArrayList<Int>(8)
            val headAllowsV4 = tailText.isEmpty() && !text.endsWith("::")
            if (!popAppendIpv6Pieces(headPieces, headAllowsV4, headGroups)) return null
            if (!popAppendIpv6Pieces(tailPieces, allowEmbeddedV4AtEnd = true, tailGroups)) return null
            val used = headGroups.size + tailGroups.size
            if (used >= 8) return null
            groups.addAll(headGroups)
            repeat(8 - used) { groups.add(0) }
            groups.addAll(tailGroups)
        }
        var high = 0uL
        for (index in 0..3) high = (high shl 16) or groups[index].toULong()
        var low = 0uL
        for (index in 4..7) low = (low shl 16) or groups[index].toULong()
        return ProxyOriginAddress.V6(high, low)
    }

    private fun popAppendIpv6Pieces(
        pieces: List<String>,
        allowEmbeddedV4AtEnd: Boolean,
        out: MutableList<Int>,
    ): Boolean {
        for ((index, piece) in pieces.withIndex()) {
            if (piece.isEmpty()) return false
            val isLast = index == pieces.lastIndex
            if (allowEmbeddedV4AtEnd && isLast && piece.contains('.')) {
                val v4 = popParseIpv4(piece) ?: return false
                out.add(((v4 ushr 16) and 0xFFFF).toInt())
                out.add((v4 and 0xFFFF).toInt())
            } else {
                if (piece.length > 4) return false
                var value = 0
                for (ch in piece) {
                    val digit = when (ch) {
                        in '0'..'9' -> ch - '0'
                        in 'a'..'f' -> ch - 'a' + 10
                        in 'A'..'F' -> ch - 'A' + 10
                        else -> return false
                    }
                    value = (value shl 4) or digit
                }
                out.add(value)
            }
        }
        return true
    }
}

// ----------------------------------------------------------------------
// 顶层 private helper（以 `pop` 前缀命名；object 与顶层类均可直接调用）
// ----------------------------------------------------------------------

/** RFC 5952 风格的小写压缩形式（仅用于展示 / origin 输出，最长零段且并列取最左）。 */
private fun popFormatV6(high: ULong, low: ULong): String {
    val groups = IntArray(8)
    for (index in 0..3) groups[index] = ((high shr ((3 - index) * 16)) and 0xFFFFuL).toInt()
    for (index in 0..3) groups[4 + index] = ((low shr ((3 - index) * 16)) and 0xFFFFuL).toInt()
    var bestStart = -1
    var bestLength = 0
    var index = 0
    while (index < 8) {
        if (groups[index] != 0) {
            index++
            continue
        }
        val start = index
        while (index < 8 && groups[index] == 0) index++
        val length = index - start
        if (length > bestLength) {
            bestStart = start
            bestLength = length
        }
    }
    if (bestLength < 2) {
        return groups.joinToString(":") { it.toString(16) }
    }
    val left = (0 until bestStart).joinToString(":") { groups[it].toString(16) }
    val right = (bestStart + bestLength until 8).joinToString(":") { groups[it].toString(16) }
    return when {
        left.isEmpty() && right.isEmpty() -> "::"
        left.isEmpty() -> "::$right"
        right.isEmpty() -> "$left::"
        else -> "$left::$right"
    }
}

/** 上游 `TrustedProxies::parse` 的单条 token 解析（`Cidr::parse` :78-100）。 */
private fun popParseCidr(token: String): ProxyOriginCidr? {
    val trimmed = token.trim()
    if (trimmed.isEmpty()) return null
    val slash = trimmed.indexOf('/')
    if (slash >= 0) {
        val ipPart = trimmed.substring(0, slash).trim()
        val prefixPart = trimmed.substring(slash + 1).trim()
        if (prefixPart.isEmpty() || !prefixPart.all { it in '0'..'9' }) return null
        val prefix = prefixPart.toIntOrNull() ?: return null
        if (prefix > 255) return null
        val ip = ProxyOriginPolicy.parseAddress(ipPart) ?: return null
        return when (ip) {
            is ProxyOriginAddress.V4 -> popCidrV4(ip, prefix)
            is ProxyOriginAddress.V6 -> popCidrV6(ip, prefix)
        }
    }
    val normalized = ProxyOriginPolicy.normalize(ProxyOriginPolicy.parseAddress(trimmed) ?: return null)
    return when (normalized) {
        is ProxyOriginAddress.V4 -> popCidrV4(normalized, 32)
        is ProxyOriginAddress.V6 -> popCidrV6(normalized, 128)
    }
}

/** 上游 `Cidr::v4` :43-56。 */
private fun popCidrV4(address: ProxyOriginAddress.V4, prefix: Int): ProxyOriginCidr? {
    if (prefix > 32) return null
    val mask = popV4Mask(prefix)
    return ProxyOriginCidr.V4(network = address.value and mask, mask = mask)
}

/** 上游 `Cidr::v6` :58-76：IPv4-mapped 地址且前缀 >= 96 时折叠为 IPv4 并令前缀减 96。 */
private fun popCidrV6(address: ProxyOriginAddress.V6, prefix: Int): ProxyOriginCidr? {
    if (prefix > 128) return null
    val mapped = address.mappedV4()
    if (mapped != null && prefix >= 96) {
        return popCidrV4(mapped, prefix - 96)
    }
    val (maskHigh, maskLow) = popMask128(prefix)
    return ProxyOriginCidr.V6(
        networkHigh = address.high and maskHigh,
        networkLow = address.low and maskLow,
        maskHigh = maskHigh,
        maskLow = maskLow,
    )
}

private fun popV4Mask(prefix: Int): Long =
    if (prefix <= 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL

private fun popMask128(prefix: Int): Pair<ULong, ULong> = when {
    prefix <= 0 -> 0uL to 0uL
    prefix >= 128 -> ULong.MAX_VALUE to ULong.MAX_VALUE
    prefix < 64 -> (((1uL shl prefix) - 1uL) shl (64 - prefix)) to 0uL
    prefix == 64 -> ULong.MAX_VALUE to 0uL
    else -> ULong.MAX_VALUE to (((1uL shl (prefix - 64)) - 1uL) shl (128 - prefix))
}

/** 大小写不敏感的请求头视图（等价于 axum `HeaderMap` 的读取子集，纯 JVM 实现）。 */
class ProxyOriginHeaders(entries: List<Pair<String, String>> = emptyList()) {

    private val stored: List<Pair<String, String>> =
        entries.map { (name, value) -> name.lowercase(Locale.ROOT) to value }

    val isEmpty: Boolean
        get() = stored.isEmpty()

    /** 上游 `HeaderMap::get`：同名多值时返回第一条；缺失返回 `null`（空值返回 `""`）。 */
    fun firstValue(name: String): String? {
        val key = name.lowercase(Locale.ROOT)
        return stored.firstOrNull { it.first == key }?.second
    }

    /** 同名多值全部返回（顺序保持插入顺序）。 */
    fun allValues(name: String): List<String> {
        val key = name.lowercase(Locale.ROOT)
        return stored.filter { it.first == key }.map { it.second }
    }

    companion object {
        val EMPTY: ProxyOriginHeaders = ProxyOriginHeaders()

        fun of(vararg entries: Pair<String, String>): ProxyOriginHeaders =
            ProxyOriginHeaders(entries.toList())
    }
}

/** IP 地址值（IPv4 打包为 0..0xFFFFFFFF 的 Long；IPv6 用高 / 低两个 64 位字）。 */
sealed class ProxyOriginAddress {

    data class V4(val value: Long) : ProxyOriginAddress() {
        init {
            require(value in 0L..0xFFFFFFFFL) { "IPv4 value out of range: $value" }
        }

        override fun toString(): String =
            "${(value ushr 24) and 0xFF}.${(value ushr 16) and 0xFF}." +
                "${(value ushr 8) and 0xFF}.${value and 0xFF}"
    }

    data class V6(val high: ULong, val low: ULong) : ProxyOriginAddress() {

        /** 上游 `Ipv6Addr::to_ipv4_mapped`：仅 `::ffff:a.b.c.d` 形式折叠。 */
        internal fun mappedV4(): V4? {
            if (high != 0uL) return null
            if ((low shr 32) != 0xFFFFuL) return null
            return V4((low and 0xFFFFFFFFuL).toLong())
        }

        override fun toString(): String = popFormatV6(high, low)
    }
}

/** 编译后的 CIDR 网段（上游 `trusted_proxies.rs:37-109` 的 `Cidr`）。 */
sealed class ProxyOriginCidr {

    data class V4(val network: Long, val mask: Long) : ProxyOriginCidr()

    data class V6(
        val networkHigh: ULong,
        val networkLow: ULong,
        val maskHigh: ULong,
        val maskLow: ULong,
    ) : ProxyOriginCidr()

    internal fun containsNormalized(address: ProxyOriginAddress): Boolean = when (this) {
        is V4 -> address is ProxyOriginAddress.V4 && (address.value and mask) == network
        is V6 -> address is ProxyOriginAddress.V6 &&
            (address.high and maskHigh) == networkHigh &&
            (address.low and maskLow) == networkLow
    }
}

/** [ProxyOriginTrustedProxies.parse] 的返回值（等价上游 `(TrustedProxies, Vec<String>)`）。 */
data class ProxyOriginTrustedProxiesParseResult(
    val trusted: ProxyOriginTrustedProxies,
    val invalid: List<String>,
)

/** 已解析的可信反向代理 CIDR 集合（上游 `TrustedProxies` :112-147）。 */
class ProxyOriginTrustedProxies internal constructor(
    /** 编译后的网段列表（只读快照；构造器仍为 internal，外部只能经 [parse] / [EMPTY] 得到实例）。 */
    val cidrs: List<ProxyOriginCidr>,
) {

    val isEmpty: Boolean
        get() = cidrs.isEmpty()

    val size: Int
        get() = cidrs.size

    /** 上游 `TrustedProxies::contains`：来源先规范化，V4 规则只匹配 IPv4、V6 规则只匹配 IPv6。 */
    fun contains(address: ProxyOriginAddress): Boolean {
        val normalized = ProxyOriginPolicy.normalize(address)
        return cidrs.any { it.containsNormalized(normalized) }
    }

    companion object {
        val EMPTY: ProxyOriginTrustedProxies = ProxyOriginTrustedProxies(emptyList())

        /**
         * 上游 `TrustedProxies::parse` :119-133：按逗号 / 分号 / 任意空白切分，逐条 trim；
         * 合法条目编译进集合，非法条目原样进入 `invalid`（接线层负责告警日志，不阻断启动）。
         */
        fun parse(raw: String): ProxyOriginTrustedProxiesParseResult {
            val cidrs = ArrayList<ProxyOriginCidr>()
            val invalid = ArrayList<String>()
            var index = 0
            while (index < raw.length) {
                while (index < raw.length && popIsSeparator(raw[index])) index++
                val start = index
                while (index < raw.length && !popIsSeparator(raw[index])) index++
                if (index > start) {
                    val token = raw.substring(start, index)
                    val cidr = popParseCidr(token)
                    if (cidr != null) cidrs.add(cidr) else invalid.add(token)
                }
            }
            return ProxyOriginTrustedProxiesParseResult(ProxyOriginTrustedProxies(cidrs.toList()), invalid)
        }

        private fun popIsSeparator(ch: Char): Boolean =
            ch == ',' || ch == ';' || ch.isWhitespace()
    }
}