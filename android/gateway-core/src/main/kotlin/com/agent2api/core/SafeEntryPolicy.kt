package com.agent2api.core

import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/**
 * 管理面板「登录安全入口」的纯确定性策略（Issue #1132，v3.7.8）。
 *
 * 上游锚点（逐条对齐，不做顺手修改）：
 * - `desktop-tauri/src-tauri/server/src/server/access/safe_entry.rs`（567 行）：
 *   常量 L25-67、`env_disable_flag` L110-115、`normalize_entry_path` L118-142、
 *   `effective_path_of` L163-174、`derive_token` L176-178、`issue_cookie_for` L180-185、
 *   `clear_cookie` L187-189、`match_entry_request` L263-290、`percent_decode` L292-309、
 *   `query_entry_param` L311-323、`has_valid_pass` L327-367、`snapshot_of` L369-381、
 *   `update` 的请求校验/路径归一/防自锁 L392-440。
 * - `desktop-tauri/src-tauri/server/src/server/access.rs`：
 *   `sha256_hex` L151-156、`constant_time_eq` L454-464、`cookie_values_from_str` L1187-1199。
 * - `desktop-tauri/src-tauri/server/src/server/http.rs`（只取随导航/凭据入口的纯判定）：
 *   `enforce_panel_safe_entry` 的重定向 Location 决策 L2027-2048、`query_entry` 放行范围 L2085。
 *
 * 本文件只包含无 I/O、无全局可变状态、无时钟/随机源的决策函数。所有入口都要求调用方传入
 * 已解析的配置/请求数据，不读取环境变量、数据库、HeaderMap 或 Cookie 罐。
 *
 * ## 明确未接线（运行时职责，留给 Android 宿主）
 * - `load()`：`kv_get(KV_SAFE_ENTRY_KEY)` + JSON 解析 `PersistedState`、读取环境变量、
 *   `OnceLock<Mutex<RuntimeState>>` 全局状态与启动日志；数据库备份恢复后的重载。
 * - `ensure_secret()` / `random_hex(32)`：32 字节随机 secret 的生成、持久化与轮换；
 *   本模块只消费非空白 secret，不生成、不保存、不打印 secret。
 * - `update()` 的持久化、`snapshot()` 的 JSON 序列化，以及 HTTP 路由
 *   `GET/PUT /api/panel/safe-entry`；`persist()` 写 `kv.panelSafeEntry`。
 * - HTTP 中间件装配与响应写出：IP 白名单/黑名单先后顺序、`404 Not Found` 中性响应
 *   （含 `Cache-Control`）、`302` 响应与 `Set-Cookie`/`Location` 头写出、
 *   `is_safe_entry_callback_path` 回调白名单、本机会话/会话 Cookie/refresh 放行、
 *   API Key 管理放行，以及 `headers.get_all(ENTRY_HEADER)` 的原始字节读取。
 * - 本模块**不**提供任何认证/session 校验；接入方仍须先完成上游等价的门禁编排。
 *
 * ## 与上游的 Kotlin 适配（仅限不可表达或更保守的输入）
 * - Rust `Result<String, String>` → [EntryPathResult]；`Option<(EntryNavigation, String)>`
 *   → 可空的 [EntryMatch]；更新结果 → [UpdatePlan]。
 * - 上游运行时只会持有已规范化的有效入口路径与非空 secret；本模块对「调用方传入
 *   非规范路径 / 空白 secret / 无效路径」等不可能状态一律 **fail-closed**
 *   （派生返回 `null`、凭据校验返回 `false`、不签发 Cookie），不会用空 secret 或
 *   保留段派生可用通行凭据。`effectivePath == null` 的「未启用」直通仍与上游
 *   `has_valid_pass` 的 `let Some(expected_path) = ... else { return true }` 一致，
 *   调用方必须先经 [effectivePath] 计算，不得把「无配置」误传成「空字符串」。
 * - 字符串裁剪使用 [isRustWhitespace]（Rust `char::is_whitespace` 的 Unicode
 *   White_Space 集合），而不是 JVM 默认 `trim()`；ASCII 小写也只折叠 A-Z。
 * - 头值按 `http::HeaderValue::to_str` 的等价约束只接受 HTAB 与可见 ASCII；
 *   因此带 obs-text/非 ASCII 的 Cookie 或 `x-panel-entry` 头值被忽略（上游在
 *   `to_str()` 失败时同样跳过）。原始字节到 String 的解码由宿主负责。
 * - `percent_decode` 对 `%XX` 的解析复刻 Rust `u8::from_str_radix(s, 16)`：
 *   `%+a` 解析为 0x0A（前导 `+` 允许），负号不解析；`+` 本身**不**解成空格
 *   （与 `safe_entry.rs` 一致，不同于 http.rs 的表单式 `percent_decode`）。
 *   非法 UTF-8 字节按 JVM UTF-8 替换语义成为 U+FFFD；由于有效入口与 token 均为
 *   ASCII，这不会让凭据比对意外通过。
 */
object SafeEntryPolicy {

    // ── 常量（源 safe_entry.rs L25-67）────────────────────────────────────────────

    /** 持久化 KV 键（供宿主读写；本模块不触碰数据库）。 */
    const val KV_SAFE_ENTRY_KEY: String = "panelSafeEntry"

    /** 部署环境指定安全入口；界面只读展示。 */
    const val ENV_PANEL_ENTRY: String = "AGENT2API_PANEL_ENTRY"

    /** 置 `1`/`true`/`on` 时临时跳过安全入口检查（忘记入口自救）。 */
    const val ENV_PANEL_ENTRY_DISABLE: String = "AGENT2API_PANEL_ENTRY_DISABLE"

    /** 浏览器通道的 HttpOnly 通行 Cookie 名。 */
    const val ENTRY_COOKIE: String = "agent2api-panel-entry"

    /** 客户端通道（桌面远端/手机 App）的请求头名（HTTP 头名大小写不敏感）。 */
    const val ENTRY_HEADER: String = "x-panel-entry"

    /** 通行 Cookie 有效期：30 天（源 L31）。 */
    const val ENTRY_COOKIE_MAX_AGE_SECS: Long = 30L * 24L * 3600L

    const val MIN_PATH_LEN: Int = 6
    const val MAX_PATH_LEN: Int = 64

    /** 上游 `ensure_secret` 调用 `random_hex(32)` 的字节数（运行时生成，本模块不使用）。 */
    const val TOKEN_SECRET_BYTES: Int = 32

    /** 系统保留路径（源 L36-67，共 30 个）；入口路径按 ASCII 小写后整段比较。 */
    val RESERVED_SEGMENTS: List<String> = listOf(
        "api",
        "v1",
        "v1beta",
        "openai",
        "claude-desktop",
        "auth",
        "oauth-callback",
        "health",
        "login",
        "logout",
        "index",
        "m",
        "mobile",
        "plugins",
        "skill",
        "mcp",
        "islands",
        "assets",
        "i18n",
        "css",
        "js",
        "docs",
        "docs-images",
        "favicon",
        "manifest",
        "sw",
        "robots",
        "sitemap",
        "static",
        "well-known",
    )

    // ── 纯值对象 ─────────────────────────────────────────────────────────────────

    /** 持久化的界面配置（源 `SafeEntrySettings`，camelCase JSON：`enabled` / `path`）。 */
    data class SafeEntrySettings(
        val enabled: Boolean = false,
        val path: String = "",
    )

    /** 命中安全入口后目标页面的导航形态（源 `EntryNavigation`）。 */
    enum class EntryNavigation {
        Root,
        Mobile,
        Login,
    }

    /** 路径规范化结果（源 `Result<String, String>`，错误文案保持上游中文原文）。 */
    sealed class EntryPathResult {
        /** 通过校验的规范入口路径（不含前导 `/`，保留用户大小写）。 */
        data class Valid(val path: String) : EntryPathResult()

        /** 校验失败原因（可直接作为 400 响应的用户可读文案）。 */
        data class Invalid(val reason: String) : EntryPathResult()
    }

    /** `match_entry_request` 的命中结果。 */
    data class EntryMatch(
        val navigation: EntryNavigation,
        /** 完整 `Set-Cookie` 头值（含 Path/HttpOnly/SameSite/Max-Age）。 */
        val setCookie: String,
    )

    /** 对外的安全入口快照（源 `snapshot()` 的纯值形态；JSON 编码留给宿主）。 */
    data class EntrySnapshot(
        val settings: SafeEntrySettings,
        val effectiveEnabled: Boolean,
        val effectivePath: String,
        val envOverride: String?,
        val envDisabled: Boolean,
    )

    /** 一次配置更新里 `path` 字段的三种上游语义。 */
    sealed class PathField {
        /** JSON 未提供 `path`：保持当前路径。 */
        data object Unchanged : PathField()

        /** JSON `"path": null`：清空路径。 */
        data object Clear : PathField()

        /** JSON 字符串：裁剪后为空则清空，否则按 [normalizeEntryPath] 校验。 */
        data class Text(val raw: String) : PathField()
    }

    /** 配置更新的纯决策结果（不包含 secret 生成与持久化）。 */
    sealed class UpdatePlan {
        /** 校验通过；[effectivePath] 为 `null` 表示合并环境旁路后仍不生效（应回 `clearCookie`）。 */
        data class Applied(
            val settings: SafeEntrySettings,
            val effectivePath: String?,
        ) : UpdatePlan()

        /** 校验失败（源 `update()` 的 `Err(message)`）。 */
        data class Rejected(val reason: String) : UpdatePlan()
    }

    // ── Rust 兼容的纯文本工具 ─────────────────────────────────────────────────────

    /** Rust `char::is_whitespace` 对应的 Unicode White_Space 集合。 */
    private fun isRustWhitespace(c: Char): Boolean = when (c) {
        '\u0009', '\u000A', '\u000B', '\u000C', '\u000D', '\u0020',
        '\u0085', '\u00A0', '\u1680', '\u2028', '\u2029', '\u202F', '\u205F', '\u3000',
        -> true
        in '\u2000'..'\u200A' -> true
        else -> false
    }

    /** 镜像 `str::trim`（Unicode White_Space，不依赖 JVM Locale）。 */
    private fun rustTrim(value: String): String {
        var start = 0
        var end = value.length
        while (start < end && isRustWhitespace(value[start])) start++
        while (end > start && isRustWhitespace(value[end - 1])) end--
        return value.substring(start, end)
    }

    /** 镜像 `raw.trim().trim_matches('/').trim()`：先裁空白，再裁掉全部首尾 `/`，再裁空白。 */
    private fun trimEntrySlashes(raw: String): String {
        val first = rustTrim(raw)
        var start = 0
        var end = first.length
        while (start < end && first[start] == '/') start++
        while (end > start && first[end - 1] == '/') end--
        return rustTrim(first.substring(start, end))
    }

    /** 只折叠 ASCII `A-Z`；不碰非 ASCII 字符（Rust `to_ascii_lowercase`）。 */
    private fun asciiLowercase(value: String): String {
        val out = StringBuilder(value.length)
        for (c in value) {
            out.append(if (c in 'A'..'Z') (c.code + 32).toChar() else c)
        }
        return out.toString()
    }

    private fun isAsciiAlnum(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9'

    /** `http::HeaderValue::to_str` 等价的可见性判定：HTAB 或 0x20..0x7E。 */
    private fun isHeaderValueText(value: String): Boolean {
        for (c in value) {
            val code = c.code
            if (code != 0x09 && code !in 0x20..0x7E) return false
        }
        return true
    }

    // ── SHA-256 / 常量时间比较（源 access.rs）────────────────────────────────────

    private val HEX_DIGITS = "0123456789abcdef".toCharArray()

    /** 内部/测试用：UTF-8 字节的 SHA-256 摘要。 */
    private fun sha256Bytes(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    /** 源 `access.rs::sha256_hex` L151-156：UTF-8 输入的 64 位小写十六进制 SHA-256。 */
    fun sha256Hex(value: String): String {
        val digest = sha256Bytes(value.toByteArray(Charsets.UTF_8))
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = HEX_DIGITS[v ushr 4]
            out[i * 2 + 1] = HEX_DIGITS[v and 0x0F]
        }
        return String(out)
    }

    /**
     * 源 `access.rs::constant_time_eq` L454-464：先各自 SHA-256，再对定长 32 字节做
     * 无早退异或聚合，不通过长度或首个不同字节提前返回。用于凭据比较，勿改回 `==`。
     */
    fun constantTimeEq(a: ByteArray, b: ByteArray): Boolean {
        val da = sha256Bytes(a)
        val db = sha256Bytes(b)
        var diff = 0
        for (i in da.indices) {
            diff = diff or (da[i].toInt() and 0xFF xor (db[i].toInt() and 0xFF))
        }
        return diff == 0
    }

    /** 按 UTF-8 字节比较（与上游 `a.as_bytes()` / `b.as_bytes()` 对齐）。 */
    fun constantTimeEq(a: String, b: String): Boolean =
        constantTimeEq(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    // ── 环境变量禁用标志 ─────────────────────────────────────────────────────────

    /**
     * 源 `env_disable_flag` L110-115：仅 trim 后 ASCII 小写等于 `1` / `true` / `on`
     * 才视为临时禁用；其余（含 `0`、`false`、`yes`、空、null）一律不解除安全入口。
     */
    fun envDisableFlag(raw: String?): Boolean {
        if (raw == null) return false
        return when (asciiLowercase(rustTrim(raw))) {
            "1", "true", "on" -> true
            else -> false
        }
    }

    // ── 安全入口路径规范化（源 L118-142）─────────────────────────────────────────

    /**
     * 规范化并校验入口单段（不含前导 `/`）：
     * 1. `raw.trim().trim_matches('/').trim()`；
     * 2. 空 → 错误；包含 `/` 或 `\` → 错误；
     * 3. 按 **UTF-8 字节长度** 6..64（Rust `str::len()`，不是 UTF-16 长度）；
     * 4. 仅 ASCII 字母、数字、`-`、`_`；
     * 5. ASCII 小写后不得命中 [RESERVED_SEGMENTS]；
     * 通过时返回裁剪后的原大小写路径。
     */
    fun normalizeEntryPath(raw: String): EntryPathResult {
        val trimmed = trimEntrySlashes(raw)
        if (trimmed.isEmpty()) {
            return EntryPathResult.Invalid("请输入安全入口路径")
        }
        if (trimmed.contains('/') || trimmed.contains('\\')) {
            return EntryPathResult.Invalid("安全入口仅支持单段路径，不能包含斜杠")
        }
        val byteLength = trimmed.toByteArray(Charsets.UTF_8).size
        if (byteLength < MIN_PATH_LEN || byteLength > MAX_PATH_LEN) {
            return EntryPathResult.Invalid("安全入口长度需在 $MIN_PATH_LEN～$MAX_PATH_LEN 个字符之间")
        }
        if (!trimmed.all { isAsciiAlnum(it) || it == '-' || it == '_' }) {
            return EntryPathResult.Invalid("安全入口仅支持英文字母、数字、连字符（-）和下划线（_）")
        }
        if (RESERVED_SEGMENTS.contains(asciiLowercase(trimmed))) {
            return EntryPathResult.Invalid("「$trimmed」为系统保留路径，请换一个自定义安全入口")
        }
        return EntryPathResult.Valid(trimmed)
    }

    /** 已启用路径的规范形态：必须通过校验且与输入逐字符相等；否则 `null`（fail-closed）。 */
    private fun canonicalActivePath(raw: String): String? {
        val result = normalizeEntryPath(raw)
        return if (result is EntryPathResult.Valid && result.path == raw) result.path else null
    }

    /**
     * 源 `load()` L196-208 的环境变量入口解析：首尾空白后为空 → 忽略；校验失败 → 忽略
     * （上游记录警告后置 `None`）；通过 → 返回规范路径（可能保留大小写）。
     */
    fun resolveEnvOverride(raw: String?): String? {
        if (raw == null || rustTrim(raw).isEmpty()) return null
        return when (val result = normalizeEntryPath(raw)) {
            is EntryPathResult.Valid -> result.path
            is EntryPathResult.Invalid -> null
        }
    }

    // ── 生效路径决策（源 effective_path_of L163-174）─────────────────────────────

    /**
     * 计算当前实际生效的安全入口路径；`null` 表示安全入口未启用（门禁直通）。
     *
     * 优先级与上游一致：`envDisabled` 最高（直接 `null`）；其次是已校验的
     * [envOverride]（覆盖界面配置，即使 `settings.enabled == false`）；最后才是
     * `settings.enabled && settings.path` 非空。纯函数对两个来源均重新做规范校验：
     * 环境变量非法/空白时视同未配置（与 `load()` 忽略非法 env 一致）；界面配置经
     * [normalizeEntryPath] 规范化后采用（与 `load()` 采用持久化路径时一致，首尾空白/
     * 斜杠被裁剪）；非法或保留段路径返回 `null`（fail-closed）。
     */
    fun effectivePath(
        settings: SafeEntrySettings,
        envOverride: String? = null,
        envDisabled: Boolean = false,
    ): String? {
        if (envDisabled) return null
        val fromEnv = resolveEnvOverride(envOverride)
        if (fromEnv != null) return fromEnv
        if (!settings.enabled) return null
        if (settings.path.isEmpty()) return null
        return when (val result = normalizeEntryPath(settings.path)) {
            is EntryPathResult.Valid -> result.path
            is EntryPathResult.Invalid -> null
        }
    }

    // ── token 派生与 Cookie 头（源 L176-189）─────────────────────────────────────

    /**
     * 源 `derive_token` L176-178：`sha256_hex("agent2api-panel-entry-v1:{secret}:{path}")`。
     *
     * 纯端口径要求：`secret` 非空白（运行时应由 `ensure_secret` 生成 32 字节随机 hex），
     * [path] 为 [normalizeEntryPath] 已通过的规范路径（逐字符相等，无首尾 `/`）。
     * 任一不满足返回 `null`：绝不为空 secret 或保留段/非规范路径派生「看似可用」的
     * 通行 token。`secret` 原样参与派生（不 trim），与上游持久化字段一致。
     */
    fun deriveToken(secret: String, path: String): String? {
        if (rustTrim(secret).isEmpty()) return null
        val canonical = canonicalActivePath(path) ?: return null
        return sha256Hex("agent2api-panel-entry-v1:$secret:$canonical")
    }

    /**
     * 源 `issue_cookie_for` L180-185：下发 HttpOnly 通行 Cookie。token 为派生摘要，
     * 不含明文入口名；`Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000`。
     * 不可用 secret / 非规范路径返回 `null`（上游运行时不会进入该状态）。
     */
    fun issueCookieFor(secret: String, path: String): String? {
        val token = deriveToken(secret, path) ?: return null
        return "$ENTRY_COOKIE=$token; Path=/; HttpOnly; SameSite=Lax; Max-Age=$ENTRY_COOKIE_MAX_AGE_SECS"
    }

    /** 源 `clear_cookie` L187-189：`Max-Age=0` 的同名过期 Cookie（值必须为空）。 */
    fun clearCookie(): String =
        "$ENTRY_COOKIE=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0"

    /**
     * `update()` L435-438 的 `set_cookie` 决策：生效路径存在则签发新通行 Cookie，
     * 否则回清 Cookie。生效路径存在但 secret 空白/路径非规范时不签发弱 Cookie，
     * 改为返回 [clearCookie]（fail-closed；调用方仍应记录配置错误）。
     */
    fun cookieForResponse(effectivePath: String?, tokenSecret: String): String {
        if (effectivePath == null) return clearCookie()
        return issueCookieFor(tokenSecret, effectivePath) ?: clearCookie()
    }

    // ── Cookie / 查询参数解析（源 access.rs 与 safe_entry.rs）──────────────────────

    /**
     * 源 `access.rs::cookie_values_from_str` L1187-1199：从**单个** `Cookie` 头里取出
     * 指定名字的**全部**非空值（按上行顺序），不会像「只取第一条」那样漏掉同名第二条。
     * 名字必须精确匹配且紧跟 `=`（`xagent2api-panel-entry`、`name = value` 都不命中）；
     * `name==abc` 的值为 `=abc`；空值不进入候选。
     *
     * 等价于 `headers.get(COOKIE)` 的首个值再 `to_str().ok()`：入参为不可见 ASCII
     * （非 HTAB/0x20..0x7E）时上游整条头不可用，本函数返回空列表。
     */
    fun cookieValues(cookieHeader: String?, name: String = ENTRY_COOKIE): List<String> {
        if (cookieHeader == null || !isHeaderValueText(cookieHeader)) return emptyList()
        val values = ArrayList<String>()
        for (rawPart in cookieHeader.split(';')) {
            val part = rustTrim(rawPart)
            if (!part.startsWith(name)) continue
            val afterName = part.substring(name.length)
            if (!afterName.startsWith("=")) continue
            val value = rustTrim(afterName.substring(1))
            if (value.isNotEmpty()) values.add(value)
        }
        return values
    }

    private fun hexDigit(byte: Byte): Int {
        val v = byte.toInt() and 0xFF
        return when (v) {
            in '0'.code..'9'.code -> v - '0'.code
            in 'a'.code..'f'.code -> v - 'a'.code + 10
            in 'A'.code..'F'.code -> v - 'A'.code + 10
            else -> -1
        }
    }

    /**
     * 复刻 `u8::from_str_radix(&bytes[idx+1..idx+3], 16)` 对**恰好两个字节**的切片：
     * 允许前导 `+`（`+a` = 10）；负号对无符号类型非法；其余必须是两位十六进制。
     * 返回 -1 表示非法（调用方保留原始 `%` 字节）。
     */
    private fun rustHexPair(first: Byte, second: Byte): Int {
        val a = first.toInt() and 0xFF
        if (a == '+'.code) {
            val digit = hexDigit(second)
            return if (digit >= 0) digit else -1
        }
        val hi = hexDigit(first)
        val lo = hexDigit(second)
        return if (hi >= 0 && lo >= 0) (hi shl 4) or lo else -1
    }

    /**
     * 源 `safe_entry.rs::percent_decode` L292-309（注意：`+` 不转换为空格；仅在
     * `%` 后**还有两个字节**时尝试解码；非法两位保留原样；结果按 UTF-8 有损解码）。
     */
    private fun percentDecode(raw: String): String {
        val bytes = raw.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream(bytes.size)
        var idx = 0
        while (idx < bytes.size) {
            if (bytes[idx] == '%'.code.toByte() && idx + 2 < bytes.size) {
                val decoded = rustHexPair(bytes[idx + 1], bytes[idx + 2])
                if (decoded >= 0) {
                    out.write(decoded)
                    idx += 3
                    continue
                }
            }
            out.write(bytes[idx].toInt() and 0xFF)
            idx += 1
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    /**
     * 源 `query_entry_param` L311-323：按 `&` 拆对，仅键名精确为 `entry` 且含 `=` 的
     * 对参与；值经 [percentDecode] 后 `trim().trim_matches('/').trim()`；返回**第一个
     * 非空**候选（前面的空 `entry=` 或没有 `=` 的对会被跳过）。键名不做百分号解码。
     */
    fun queryEntryParam(query: String?): String? {
        if (query == null) return null
        for (pair in query.split('&')) {
            val equals = pair.indexOf('=')
            if (equals < 0) continue
            if (pair.substring(0, equals) != "entry") continue
            val decoded = percentDecode(pair.substring(equals + 1))
            val trimmed = trimEntrySlashes(decoded)
            if (trimmed.isNotEmpty()) return trimmed
        }
        return null
    }

    // ── 入口命中与分发（源 match_entry_request L263-290；http.rs L2027-2048）───────

    /**
     * 源 `match_entry_request` L263-290：仅当 `urlPath` 为
     * `/<entry>`、`/<entry>/`、`/<entry>/m`、`/<entry>/m.html`、`/<entry>/login`、
     * `/<entry>/login.html`（首尾的 `/` 会被全部裁掉）且首段常量时间等于
     * [expectedPath] 时返回导航形态与完整 `Set-Cookie`。
     *
     * - [expectedPath] 必须是调用方经 [effectivePath] 得到的已启用规范路径；
     * - 含 `..`、`\`、多余段、大小写不同、首段不同均返回 `null`；
     * - [tokenSecret] 空白或 [expectedPath] 非规范时返回 `null`（不签发 Cookie）。
     * - 入参是 URI **path**（不含 query/fragment），与上游 `request.uri().path()` 一致。
     */
    fun matchEntryRequest(
        urlPath: String,
        expectedPath: String,
        tokenSecret: String,
    ): EntryMatch? {
        val expected = canonicalActivePath(expectedPath) ?: return null
        if (rustTrim(tokenSecret).isEmpty()) return null

        val trimmed = urlPath.trim('/')
        if (trimmed.isEmpty() || trimmed.contains("..") || trimmed.contains('\\')) return null
        val parts = trimmed.split('/')
        if (!constantTimeEq(parts[0], expected)) return null
        if (parts.size > 2) return null
        val navigation = when (parts.getOrNull(1)) {
            null -> EntryNavigation.Root
            "m", "m.html" -> EntryNavigation.Mobile
            "login", "login.html" -> EntryNavigation.Login
            else -> return null
        }
        val setCookie = issueCookieFor(tokenSecret, expected) ?: return null
        return EntryMatch(navigation, setCookie)
    }

    /**
     * 源 `http.rs::enforce_panel_safe_entry` L2031-2048 的 Location 决策（`next`/`view`
     * 已由 HTTP 层用 `query_param` 解析并百分号解码，这里只做纯判定）：
     * ```
     * wantsMobile  = nav == Mobile || next == "/m" || view == "mobile"
     * wantsDesktop = next == "/"  || view == "desktop"
     * wantsMobile  -> 已登录 ? "/m" : "/login?next=%2Fm"
     * nav == Login -> wantsDesktop ? "/login?next=%2F" : "/login"
     * 已登录        -> "/"
     * wantsDesktop -> "/login?next=%2F"
     * 否则          -> "/login"
     * ```
     * 注意 `Login` 形态在已登录时仍留在登录页（与上游一致）；`wantsMobile` 优先于
     * `wantsDesktop` 且优先于登录态判断（命中 Mobile 形态或 `next=/m` 时已登录去 `/m`）。
     */
    fun navigationLocation(
        navigation: EntryNavigation,
        loggedIn: Boolean,
        next: String? = null,
        view: String? = null,
    ): String {
        val wantsMobile = navigation == EntryNavigation.Mobile ||
            next == "/m" || view == "mobile"
        val wantsDesktop = next == "/" || view == "desktop"
        return when {
            wantsMobile -> if (loggedIn) "/m" else "/login?next=%2Fm"
            navigation == EntryNavigation.Login ->
                if (wantsDesktop) "/login?next=%2F" else "/login"
            loggedIn -> "/"
            wantsDesktop -> "/login?next=%2F"
            else -> "/login"
        }
    }

    /**
     * 源 `http.rs` L2085：`?entry=` 查询参数只允许用于 Turnstile iframe
     * （精确 `/api/panel/turnstile`）与插件验证码 frame（`/api/plugin-captcha/frame/` 前缀）。
     * 其他路径即使带正确入口也不得走查询参数通道（仍可用 Cookie / `x-panel-entry`）。
     */
    fun allowsQueryEntryOnPath(path: String): Boolean =
        path == "/api/panel/turnstile" || path.startsWith("/api/plugin-captcha/frame/")

    // ── 通行凭据校验（源 has_valid_pass L327-367）──────────────────────────────────

    /**
     * 源 `has_valid_pass` L327-367 的纯端口径。三通道任一命中即放行：
     * 1. `Cookie`：同名 `agent2api-panel-entry` 的**任一**非空值常量时间等于期望 token；
     * 2. `x-panel-entry`：任一原始值 `trim().trim_matches('/').trim()` 后非空，且常量时间
     *    等于 [effectivePath] 或期望 token（可携带多个同名头值）；
     * 3. `?entry=`：仅 [allowQueryEntry] 为真时，[queryEntryParam] 的第一个非空候选
     *    常量时间等于 [effectivePath] 或期望 token。
     *
     * [effectivePath] 为 `null` 表示安全入口未启用（与上游 `has_valid_pass` 的直通一致，
     * 调用方必须先经 [effectivePath] 计算，勿把空串/无效配置当作未启用）；非 `null`
     * 时必须是已启用规范路径，否则本函数返回 `false`（fail-closed）。secret 空白也
     * 返回 `false`，不会用空 secret 派生的 token 放行。
     *
     * [cookieHeader] 是第一个 `Cookie` 头的值；[entryHeaderValues] 是全部同名
     * `x-panel-entry` 头值（只传 `to_str()` 等价校验通过者，本函数也会再检查可见 ASCII）；
     * [query] 是原始 query 串（不含 `?`），可为 `null`/空。
     */
    fun hasValidPass(
        effectivePath: String?,
        tokenSecret: String,
        cookieHeader: String? = null,
        entryHeaderValues: List<String> = emptyList(),
        query: String? = null,
        allowQueryEntry: Boolean = false,
    ): Boolean {
        // 上游：未启用安全入口时直接放行。
        if (effectivePath == null) return true
        val expectedPath = canonicalActivePath(effectivePath) ?: return false
        val expectedToken = deriveToken(tokenSecret, expectedPath) ?: return false

        for (value in cookieValues(cookieHeader, ENTRY_COOKIE)) {
            if (constantTimeEq(value, expectedToken)) return true
        }

        for (raw in entryHeaderValues) {
            if (!isHeaderValueText(raw)) continue
            val trimmed = trimEntrySlashes(raw)
            if (trimmed.isNotEmpty() &&
                (constantTimeEq(trimmed, expectedPath) || constantTimeEq(trimmed, expectedToken))
            ) {
                return true
            }
        }

        if (allowQueryEntry) {
            val candidate = queryEntryParam(query)
            if (candidate != null &&
                (constantTimeEq(candidate, expectedPath) || constantTimeEq(candidate, expectedToken))
            ) {
                return true
            }
        }
        return false
    }

    // ── 配置更新 / 快照的纯决策（源 update L392-440、snapshot_of L369-381）─────────

    /**
     * 源 `update` 中与 I/O 无关的校验与状态转移（**不**生成 secret、**不**持久化）：
     * - `envOverridePresent` 为真（运行时有环境变量覆盖）→ 直接拒绝界面修改；
     * - [requestedEnabled] 为 `null` 表示 JSON 未给布尔 `enabled`（上游 `as_bool` 失败也
     *   回退当前值），保留 `current.enabled`；
     * - [pathField] 按 [PathField] 三态处理；
     * - 启用但路径为空 → 拒绝（防自锁）；
     * - 返回的新配置及合并 `envDisabled` 后的 [UpdatePlan.Applied.effectivePath]；
     *   调用方照此保存配置，并在需要时用 [cookieForResponse] 生成防自锁 Cookie。
     * 上游 `ensure_secret`（即使关闭也会确保 secret 存在）与 `persist` 由宿主补上。
     */
    fun planSettingsUpdate(
        current: SafeEntrySettings,
        envOverridePresent: Boolean,
        requestedEnabled: Boolean? = null,
        pathField: PathField = PathField.Unchanged,
        envDisabled: Boolean = false,
    ): UpdatePlan {
        if (envOverridePresent) {
            return UpdatePlan.Rejected(
                "当前安全入口由环境变量 $ENV_PANEL_ENTRY 控制，无法从界面修改",
            )
        }
        val nextEnabled = requestedEnabled ?: current.enabled
        val nextPath: String = when (pathField) {
            PathField.Unchanged -> current.path
            PathField.Clear -> ""
            is PathField.Text -> {
                val trimmed = trimEntrySlashes(pathField.raw)
                if (trimmed.isEmpty()) {
                    ""
                } else {
                    when (val result = normalizeEntryPath(trimmed)) {
                        is EntryPathResult.Valid -> result.path
                        is EntryPathResult.Invalid -> return UpdatePlan.Rejected(result.reason)
                    }
                }
            }
        }
        if (nextEnabled && nextPath.isEmpty()) {
            return UpdatePlan.Rejected("启用安全入口前请先填写或随机生成安全入口路径")
        }
        val next = SafeEntrySettings(enabled = nextEnabled, path = nextPath)
        return UpdatePlan.Applied(
            settings = next,
            effectivePath = effectivePath(next, envOverride = null, envDisabled = envDisabled),
        )
    }

    /**
     * 源 `snapshot_of` L369-381 的纯值形态：
     * `settings` 原样回显；`effectiveEnabled = effectivePath 非空`；`effectivePath` 未生效
     * 时为 `""`；`envOverride` 为已接受的规范环境入口（非法/空白被忽略为 `null`）；
     * `envDisabled` 原样回显（即使为真也仍展示 override，与上游一致）。
     */
    fun snapshotOf(
        settings: SafeEntrySettings,
        envOverride: String? = null,
        envDisabled: Boolean = false,
    ): EntrySnapshot {
        val active = effectivePath(settings, envOverride, envDisabled) ?: ""
        return EntrySnapshot(
            settings = settings,
            effectiveEnabled = active.isNotEmpty(),
            effectivePath = active,
            envOverride = resolveEnvOverride(envOverride),
            envDisabled = envDisabled,
        )
    }
}
