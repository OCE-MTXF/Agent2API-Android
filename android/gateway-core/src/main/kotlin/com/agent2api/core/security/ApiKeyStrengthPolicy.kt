package com.agent2api.core.security

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * 网关自定义 API Key 强度策略、CSPRNG 生成与常量时间比对的纯 Kotlin 内核
 * （上游 v3.7.7 P1-1 暂存件）。
 *
 * 逐条对齐上游
 * `desktop-tauri/src-tauri/server/src/server/core/api_keys.rs`
 * 与 `.../server/src/server/access.rs`：
 *  - `MIN_KEY_LENGTH = 16`（api_keys.rs:89）、`MAX_KEY_LENGTH = 256`（:91）；
 *  - `validate_custom_key`（:717-755）的检查顺序与中文错误文案逐字一致；
 *  - `is_monotonic_ascii`（:757-765）、`is_weak_key_body`（:767-813）；
 *  - `generate()`（:816-821）：`sk-a2a-` + 16 个随机字节的 32 位小写十六进制；
 *  - `entry_for_key_from`（:693-714）：全量遍历 + 常量时间比对，不短路；
 *  - `access.rs constant_time_eq`（:448-458）：两侧 SHA-256 后按定长 32 字节异或；
 *  - 上游单测 `generate_produces_csprng_prefixed_hex_and_unique_values`（:1301-1310）、
 *    `validate_custom_key_enforces_length_and_strength`（:1312-1328）、
 *    `entry_for_key_matches_in_constant_time_and_skips_unusable`（:1330-1347）。
 *
 * 纯 Kotlin / JVM 标准库（`SecureRandom`、`MessageDigest`），无 Android、无 I/O、
 * 无协程依赖，可整体搬进 `gateway-core`。
 *
 * 重要语义：
 *  - 本策略**只用于写入入口**（新增/修改自定义 Key）。存量 Key（包括 8 位旧 Key）
 *    的读取与鉴权绝不经过 [validateCustomKey]；[entryForKey] 也不做任何强度校验。
 *  - [validateCustomKey] 成功时返回**去掉首尾空白后的** Key（上游 `Ok(key.to_string())`）。
 *  - 长度与去重按 Unicode 标量（码点）计数，对应 Rust `chars().count()`。
 *  - 空白/控制字符使用 Rust `char::is_whitespace()` / `is_control()` 的精确范围，
 *    而不是 Java 的 `Character.isWhitespace`（后者不把 NBSP 等算作空白）。
 *  - 前缀 stripping 使用 ASCII-only 小写化，对应 Rust `to_ascii_lowercase()`。
 *
 * 移植边界（接线层负责，本文件不实现）：
 *  - Android 现有运行时生成器 `GatewayStorage.generateKey()`
 *    （`data/src/main/kotlin/com/agent2api/data/store/GatewayStorage.kt:474-478`）
 *    仍用 32 位 base36 字母表；改用 [generate] 会改变新 Key 形态（仍合法），
 *    待冻结解除后统一；
 *  - Android 现有鉴权 `DefaultGatewayAuthenticator.authenticate`
 *    （`gateway-http/src/main/kotlin/com/agent2api/http/GatewayDeps.kt:85`）
 *    仍是 `firstOrNull { it.key == presented }`；接线时改走 [entryForKey]，
 *    并保持停用/过期/环境变量 Key 的 401 行为不变；
 *  - 管理 API 的写入入口（新增/修改 Key 的 handler）尚无统一策略挂载点，
 *    接线时在 handler 调 [validateCustomKey]，失败映射 400 + 原始中文文案。
 */
object ApiKeyStrengthPolicy {

    /** 新增/修改自定义 API Key 的最小长度；存量旧 Key 的读取与鉴权不受影响。 */
    const val MIN_KEY_LENGTH: Int = 16

    /** 自定义 API Key 最大长度。 */
    const val MAX_KEY_LENGTH: Int = 256

    /** 自动生成 Key 的固定前缀（上游 `generate()`）。 */
    const val KEY_PREFIX: String = "sk-a2a-"

    private const val GENERATED_RANDOM_BYTES: Int = 16
    private const val GENERATED_HEX_LENGTH: Int = GENERATED_RANDOM_BYTES * 2
    private const val HEX_DIGITS: String = "0123456789abcdef"

    /** 上游 api_keys.rs:730 的前缀表，顺序即匹配优先级（长前缀在前）。 */
    private val KNOWN_PREFIXES: Array<String> = arrayOf(
        "sk-a2a-",
        "sk-ant-",
        "sk-proj-",
        "sk-",
        "api-",
        "key-",
        "token-",
        "bearer-",
    )

    /** 上游 api_keys.rs:768-791 的弱口令词表，顺序与原表一致。 */
    private val WEAK_WORDS: Array<String> = arrayOf(
        "password",
        "passwd",
        "admin",
        "administrator",
        "secret",
        "apikey",
        "testkey",
        "example",
        "default",
        "changeme",
        "qwerty",
        "qwertyuiop",
        "letmein",
        "welcome",
        "agent2api",
        "workbuddy",
        "123456",
        "12345678",
        "123456789",
        "1234567890",
        "000000",
        "111111",
    )

    /** 上游 api_keys.rs:806 的重复单元表（仅对去分隔符后字节长 <= 24 的 Key 生效）。 */
    private val REPEATED_UNITS: Array<String> = arrayOf(
        "test",
        "demo",
        "key",
        "pass",
        "abc",
        "123",
        "xyz",
        "0123",
        "abcd",
    )

    private const val REPEATED_UNIT_MAX_BYTES: Int = 24

    private val secureRandom: SecureRandom = SecureRandom()

    /**
     * 校验用户自定义的 API Key 强度（仅写入入口；绝不用于存量 Key 的读取与鉴权）。
     *
     * 检查顺序与上游 `validate_custom_key`（api_keys.rs:717-755）完全一致，任一失败
     * 以 [IllegalArgumentException] 携带上游原文案返回：
     *  1. `trim()`（Unicode White_Space 两端）；
     *  2. 码点长度 16..=256；
     *  3. 不得含空白或控制字符；
     *  4. ASCII 小写化后 strip **一个**已知前缀（按 [KNOWN_PREFIXES] 顺序）；
     *  5. 去掉 `-` `_` `.` 后有效字符 >= 4、不同字符 >= 4；
     *  6. 拒绝连续递增/递减的 ASCII 字母数字序列；
     *  7. 拒绝弱口令词（可带纯数字后缀或同一字符重复后缀）；
     *  8. 去分隔符后字节长 <= 24 时，拒绝 `test/demo/key/pass/abc/123/xyz/0123/abcd`
     *     的整数倍重复串。
     *
     * 成功返回 trim 后的 Key（不是原始入参）。
     */
    fun validateCustomKey(raw: String): Result<String> {
        val key = trimUnicodeWhitespace(raw)
        val len = key.codePointCount(0, key.length)
        if (len < MIN_KEY_LENGTH) {
            return Result.failure(
                IllegalArgumentException("API Key 至少需要 $MIN_KEY_LENGTH 个字符"),
            )
        }
        if (len > MAX_KEY_LENGTH) {
            return Result.failure(
                IllegalArgumentException("API Key 长度不能超过 $MAX_KEY_LENGTH 个字符"),
            )
        }
        if (containsWhitespaceOrControl(key)) {
            return Result.failure(
                IllegalArgumentException("API Key 不能包含空白或控制字符"),
            )
        }

        val lower = asciiLowercase(key)
        val body = stripKnownPrefix(lower)
        val compact = removeSeparators(body)

        val compactLen = compact.codePointCount(0, compact.length)
        if (compactLen < 4) {
            return Result.failure(
                IllegalArgumentException("API Key 有效字符过少，请使用更强的随机字符串"),
            )
        }
        if (distinctCodePoints(compact) < 4) {
            return Result.failure(
                IllegalArgumentException("API Key 字符过于单一，请至少包含 4 种不同字符"),
            )
        }
        if (isMonotonicAscii(compact)) {
            return Result.failure(
                IllegalArgumentException("API Key 不能是连续递增或递减序列"),
            )
        }
        if (isWeakKeyBody(compact)) {
            return Result.failure(
                IllegalArgumentException("API Key 过于常见或容易被猜测，请改用更强的随机字符串或留空自动生成"),
            )
        }
        return Result.success(key)
    }

    /**
     * 生成一把随机 Key（上游 `generate()`，api_keys.rs:816-821）：
     * `sk-a2a-` + 16 个 `SecureRandom` 字节的 32 位小写十六进制。
     * 仅依赖操作系统 CSPRNG；[generate] 的产物必然能通过 [validateCustomKey]。
     */
    fun generate(): String {
        val bytes = ByteArray(GENERATED_RANDOM_BYTES)
        secureRandom.nextBytes(bytes)
        val out = StringBuilder(KEY_PREFIX.length + GENERATED_HEX_LENGTH)
        out.append(KEY_PREFIX)
        for (b in bytes) {
            val value = b.toInt() and 0xFF
            out.append(HEX_DIGITS[value ushr 4])
            out.append(HEX_DIGITS[value and 0x0F])
        }
        return out.toString()
    }

    /**
     * 常量时间相等比较（上游 `access.rs constant_time_eq`，:448-458）：
     * 先对两端字节各做 SHA-256，再按定长 32 字节异或累加，长度与内容都不早退。
     * 空串对空串为 true；空串对任何非空串为 false（两个 SHA-256 摘要不同）。
     */
    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
        val digestA = digest.digest(a)
        val digestB = digest.digest(b)
        var diff = 0
        for (i in digestA.indices) {
            diff = diff or (digestA[i].toInt() xor digestB[i].toInt())
        }
        return diff == 0
    }

    /** 字符串版 [constantTimeEquals]；按 UTF-8 字节比较，对应上游 `as_bytes()`。 */
    fun constantTimeEquals(a: String, b: String): Boolean =
        constantTimeEquals(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    /**
     * 在候选集合里查找与 [presented] 常量时间相等的第一项。
     * **每一项都会执行比对、不提前返回**（命中后仍继续遍历完全部候选，只在首个命中时记录）。
     * 通用扫描助手；Key 条目匹配请用 [entryForKey]。
     */
    fun <T> firstConstantTimeMatch(
        candidates: Iterable<T>,
        presented: String,
        keyOf: (T) -> String,
    ): T? {
        var matched: T? = null
        for (candidate in candidates) {
            if (constantTimeEquals(keyOf(candidate), presented) && matched == null) {
                matched = candidate
            }
        }
        return matched
    }

    /**
     * 按明文 Key 查找第一条可用记录（上游 `entry_for_key_from`，api_keys.rs:693-714）。
     *
     *  - [environmentKey] 非 null 且与 [presented] 常量时间相等时，直接返回 null
     *    （上游行为：环境变量 Key 由模型鉴权入口识别，这里不放行为普通条目）。
     *  - 逐条检查 [isUsable]；**不可用条目直接跳过、不做比对**（上游 `if !entry.is_usable() { continue; }`）。
     *  - 对每条可用记录用 [constantTimeEquals] 全量比对，不短路；
     *    只在尚未命中时记录第一项（重复 Key 时先出现者胜出）。
     *  - 本函数不做任何强度校验，存量 8 位旧 Key 只要 [isUsable] 通过就能命中。
     */
    fun <T> entryForKey(
        entries: Iterable<T>,
        presented: String,
        keyOf: (T) -> String,
        isUsable: (T) -> Boolean = { true },
        environmentKey: String? = null,
    ): T? {
        if (environmentKey != null && constantTimeEquals(environmentKey, presented)) {
            return null
        }
        var matched: T? = null
        for (entry in entries) {
            if (!isUsable(entry)) {
                continue
            }
            if (constantTimeEquals(keyOf(entry), presented) && matched == null) {
                matched = entry
            }
        }
        return matched
    }

    // ── 内部规则（逐条对齐上游私有函数）────────────────────────────────

    /** 对应 Rust `str::trim()`：按 Unicode White_Space 集合裁掉两端空白。 */
    private fun trimUnicodeWhitespace(raw: String): String {
        var start = 0
        var end = raw.length
        while (start < end) {
            val cp = raw.codePointAt(start)
            if (!isUnicodeWhitespace(cp)) {
                break
            }
            start += Character.charCount(cp)
        }
        while (end > start) {
            val cp = raw.codePointBefore(end)
            if (!isUnicodeWhitespace(cp)) {
                break
            }
            end -= Character.charCount(cp)
        }
        return raw.substring(start, end)
    }

    /** Unicode White_Space 属性（Rust `char::is_whitespace` 的范围）。 */
    private fun isUnicodeWhitespace(cp: Int): Boolean =
        cp == 0x09 ||
            cp in 0x0A..0x0D ||
            cp == 0x20 ||
            cp == 0x85 ||
            cp == 0xA0 ||
            cp == 0x1680 ||
            cp in 0x2000..0x200A ||
            cp == 0x2028 ||
            cp == 0x2029 ||
            cp == 0x202F ||
            cp == 0x205F ||
            cp == 0x3000

    /** Unicode 控制字符 Cc（Rust `char::is_control` 的范围）。 */
    private fun isUnicodeControl(cp: Int): Boolean =
        cp in 0x00..0x1F || cp in 0x7F..0x9F

    private fun containsWhitespaceOrControl(text: String): Boolean {
        var index = 0
        while (index < text.length) {
            val cp = text.codePointAt(index)
            if (isUnicodeWhitespace(cp) || isUnicodeControl(cp)) {
                return true
            }
            index += Character.charCount(cp)
        }
        return false
    }

    /** 对应 Rust `str::to_ascii_lowercase()`：只把小写 `A-Z` 改写，其余码元原样保留。 */
    private fun asciiLowercase(text: String): String {
        val chars = CharArray(text.length)
        for (i in text.indices) {
            val ch = text[i]
            chars[i] = if (ch in 'A'..'Z') (ch.code + 32).toChar() else ch
        }
        return String(chars)
    }

    /** 只 strip 一个前缀：按上游数组顺序 `find_map`，首个命中即停。 */
    private fun stripKnownPrefix(lower: String): String {
        for (prefix in KNOWN_PREFIXES) {
            if (lower.startsWith(prefix)) {
                return lower.substring(prefix.length)
            }
        }
        return lower
    }

    /** 去掉 `-` `_` `.`（按码点过滤，对应上游 `filter(|ch| !matches!(...))`）。 */
    private fun removeSeparators(text: String): String {
        val out = StringBuilder(text.length)
        var index = 0
        while (index < text.length) {
            val cp = text.codePointAt(index)
            if (cp != '-'.code && cp != '_'.code && cp != '.'.code) {
                out.appendCodePoint(cp)
            }
            index += Character.charCount(cp)
        }
        return out.toString()
    }

    private fun distinctCodePoints(text: String): Int {
        val seen = HashSet<Int>()
        var index = 0
        while (index < text.length) {
            val cp = text.codePointAt(index)
            seen.add(cp)
            index += Character.charCount(cp)
        }
        return seen.size
    }

    /**
     * 对应上游 `is_monotonic_ascii`（api_keys.rs:757-765）：
     * 字节长 >= 4、全是 ASCII 字母数字，且每个后继都恰好是前驱 +1（递增）
     * 或前驱恰好是后继 +1（递减）。`saturating_add` 在字节域内实现。
     */
    private fun isMonotonicAscii(text: String): Boolean {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size < 4) {
            return false
        }
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            val isAsciiAlphanumeric =
                v in 0x30..0x39 || v in 0x41..0x5A || v in 0x61..0x7A
            if (!isAsciiAlphanumeric) {
                return false
            }
        }
        var ascending = true
        var descending = true
        for (i in 1 until bytes.size) {
            val prev = bytes[i - 1].toInt() and 0xFF
            val cur = bytes[i].toInt() and 0xFF
            if (cur != minOf(prev + 1, 0xFF)) {
                ascending = false
            }
            if (prev != minOf(cur + 1, 0xFF)) {
                descending = false
            }
        }
        return ascending || descending
    }

    /**
     * 对应上游 `is_weak_key_body`（api_keys.rs:767-813）：
     *  - 先遍历 [WEAK_WORDS]：完全相同、或后缀为纯 ASCII 数字、或后缀为同一字符重复 → 弱；
     *  - 再对 UTF-8 字节长 <= 24 的 compact 串检查 [REPEATED_UNITS] 整数倍重复（`abcabcabc` 等）。
     * 注意判断顺序在调用方：先"有效字符过少"、再"不同字符不足 4"、再单调、最后才是本函数。
     */
    private fun isWeakKeyBody(compact: String): Boolean {
        for (word in WEAK_WORDS) {
            if (compact == word) {
                return true
            }
            if (compact.startsWith(word)) {
                val rest = compact.substring(word.length)
                if (rest.isEmpty() || allAsciiDigits(rest) || allSameCodePoint(rest)) {
                    return true
                }
            }
        }
        val byteLength = compact.toByteArray(Charsets.UTF_8).size
        if (byteLength <= REPEATED_UNIT_MAX_BYTES) {
            for (unit in REPEATED_UNITS) {
                if (byteLength % unit.length == 0) {
                    if (unit.repeat(byteLength / unit.length) == compact) {
                        return true
                    }
                }
            }
        }
        return false
    }

    private fun allAsciiDigits(text: String): Boolean = text.all { it in '0'..'9' }

    private fun allSameCodePoint(text: String): Boolean {
        if (text.isEmpty()) {
            return true
        }
        val first = text.codePointAt(0)
        var index = 0
        while (index < text.length) {
            if (text.codePointAt(index) != first) {
                return false
            }
            index += Character.charCount(text.codePointAt(index))
        }
        return true
    }
}