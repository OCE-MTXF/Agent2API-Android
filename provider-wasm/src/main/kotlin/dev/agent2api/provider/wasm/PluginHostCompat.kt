package dev.agent2api.provider.wasm

/**
 * 上游 v3.7.7「主程序最低版本 / 宿主兼容性」判定内核的纯 Kotlin 移植。
 *
 * 来源（`desktop-tauri/src-tauri/server/src/server/core/`）：
 *  - `update/version.rs:82-180`：`is_prerelease_version` / `split_version` / `compare_prerelease` /
 *    `compare_versions` → [phcIsPrereleaseVersion] / [phcCompareVersions]
 *  - `plugin_host/wasm/manifest.rs:13-36,93-246`：`CAPABILITIES`（59 项）、`RETIRED_CAPABILITIES`、
 *    `MAX_REQUIRES_ENTRIES = 256`、`normalize_min_app_version`、`check_min_app_version_for`、
 *    `format_display_list`、`check_host_compatibility_for_version`、`error_requires_app_upgrade`
 *    → [phcUpstreamProviderCapabilities] / [phcRetiredCapabilities] / [phcNormalizeMinAppVersion] /
 *    [phcCheckMinAppVersionFor] / [phcCheckHostCompatibilityForVersion] / [phcErrorRequiresAppUpgrade]
 *  - `local_direct/manifest.rs:24-43,598-696`：`COLLECTOR_CAPABILITIES`（4 项）、`COLLECTOR_ABI = 1`、
 *    `COLLECTOR_PROTOCOL = 1`、`MAX_COLLECTOR_REQUIRES_ENTRIES = 256`、
 *    `check_collector_host_compatibility_for_version` → [phcCheckCollectorHostCompatibilityForVersion]
 *  - `task_plugins/types.rs:449-470`：`check_task_host_compatibility_for_version`
 *    → [phcCheckTaskHostCompatibilityForVersion]
 *  - `plugin_host/catalog.rs:93-126,142-191,193-301,606-657,832-838`：
 *    `evaluate_compatibility_for_version`（`protocol > 0` 过滤与类别分派）→
 *    [phcEvaluateHostCompatibilityForVersion]；`apply_host_compatibility_for_version`（缓存重算与
 *    旧 error 纠偏）→ [phcApplyHostCompatibilityForVersion]；`select_catalog_release` 的版本选举 →
 *    [phcSelectCatalogRelease]；`updates_with_packs` 的裁决 → [phcUpdateDecision]；
 *    `auto_update_packs` 跳过条件 → [phcAutoUpdateSkipGate]。
 *  - `plugin_host/support.rs`：`LEGACY_REASON` → [PHC_LEGACY_PACK_REASON]
 *  - `protocol/src/limits.rs:21`：`PROTOCOL_VERSION = 1` → [PHC_PROTOCOL_VERSION]
 *
 * 纯 Kotlin：无 I/O、无 Android 依赖、不读时钟、不读 JSON；所有输出只由入参决定。JSON 解析/序列化、
 * 附件解析（`pick_release_assets`）、URL 校验、签名、通道过滤、安装/升级执行不在本文件，由 Android
 * 接线层负责（见各函数 KDoc 的「接线前提」）。
 *
 * ## 落点与包决定（暂存 → 落地）
 *  - 最终包名 `dev.agent2api.provider.wasm`，落地路径
 *    `android/provider-wasm/src/main/kotlin/dev/agent2api/provider/wasm/PluginHostCompat.kt`；
 *    测试落到 `android/provider-wasm/src/test/kotlin/dev/agent2api/provider/wasm/PluginHostCompatTest.kt`。
 *  - 文件自包含（只依赖 kotlin-stdlib 与 JUnit4 测试依赖），不引用 `WasmSpec`/`Manifest`，因此可先于
 *    provider-wasm 接线落地；全部顶层声明带 `phc`/`Phc`/`PHC_` 前缀，避免与既有公共类型重名
 *    （`WasmSpec.UPSTREAM_CAPABILITIES` / `RETIRED_CAPABILITIES` / `HOST_CAPABILITIES` 保持不动）。
 *
 * ## 与 Android 宿主的边界（必须由接线方传入，不能沿用默认）
 *  - [PhcHostSpec.capabilities] 默认值是**上游桌面 v3.7.7 的完整 59 项能力表**，不是 Android 本机
 *    真实支持集。Android 接线调用 provider 评估/选举时**必须**显式传
 *    `PhcHostSpec(capabilities = WasmSpec.HOST_CAPABILITIES.toSet())`（以及本机真实 ABI/协议版本），
 *    否则会把 Android 未实现的能力（如 `desktop.*`、`native.helpers.v1` 等）误判为兼容。
 *    本内核只做「插件声明 vs 宿主支持集」的集合/版本运算，不新造也不广告任何能力。
 *  - `abi`/`protocol` 入参类型是 `Long?`（对应 Rust `Option<u32>`）；从 JSON 读取时按
 *    `as_u64 → u32::try_from` 口径归一（非整数、负数、超过 `4294967295` 或字符串均视为 `null`）。
 */

// ─── 常量与能力表 ────────────────────────────────────────────────────────────────

/** 上游 `wasm::manifest::ABI`。 */
const val PHC_ABI: Long = 1L

/** 上游 `proto::PROTOCOL_VERSION`（`protocol/src/limits.rs:21`）。 */
const val PHC_PROTOCOL_VERSION: Long = 1L

/** 上游 `wasm::manifest::MAX_REQUIRES_ENTRIES`。 */
const val PHC_MAX_REQUIRES_ENTRIES: Int = 256

/** 上游 `local_direct::manifest::COLLECTOR_ABI`。 */
const val PHC_COLLECTOR_ABI: Long = 1L

/** 上游 `local_direct::manifest::COLLECTOR_PROTOCOL`。 */
const val PHC_COLLECTOR_PROTOCOL: Long = 1L

/** 上游 `local_direct::manifest::MAX_COLLECTOR_REQUIRES_ENTRIES`。 */
const val PHC_MAX_COLLECTOR_REQUIRES_ENTRIES: Int = 256

/** 上游 `plugin_host::support::LEGACY_REASON`（原样保留，含结尾句号）。 */
const val PHC_LEGACY_PACK_REASON: String =
    "旧原生提供商插件已停止支持，请安装对应的 WASM 插件；已有账号和配置保留。"

/** 兼容性原因缺失时的兜底文案（`updates_with_packs` / 自动更新维护状态使用）。 */
const val PHC_INCOMPATIBLE_FALLBACK_REASON: String = "当前软件版本过低，请先升级主程序"

/**
 * 上游 `plugin_host/wasm/manifest.rs:13-29` `CAPABILITIES`（59 项，与
 * `WasmSpec.UPSTREAM_CAPABILITIES` 同表、同顺序）。仅作「桌面 v3.7.7 口径」的默认值来源；
 * 插件声明里出现本表之外的普通能力即「当前软件版本过低，不支持该插件所需能力」。
 */
val phcUpstreamProviderCapabilities: List<String> = listOf(
    "http.v1", "http.timeout.v1", "websocket.v1", "accounts.cas.v1", "settings.v1", "sessions.v1",
    "clock.v1", "random.v1", "locks.v1", "catalog.v1", "chat.stream.v1",
    "login.forms.v1", "checkin.rolling.v1", "errors.v1", "accounts.identity.v1",
    "catalog.accounts.v1", "state.v1", "resources.v1", "images.v1", "tasks.v1",
    "login.interaction.v1", "login.callback.v1", "login.captcha.geetest.v1", "login.captcha.alicom4.v1",
    "native.helpers.v1",
    "settings.schema.v1", "login.sms.v1", "login.sms.alicom4.v1", "login.device.v1",
    "resources.fetch-public.v1", "protocol.convert.v1",
    "http.account-origin.v1", "runtime.platform.v1", "verification.account.v1", "verification.claim.v1",
    "runtime.architecture.v1", "runtime.client-fingerprint.v1", "request.context.v1",
    "login.managed.v1", "login.loopback.v1", "login.captcha.aliyun.v1",
    "resources.inbound-images.v1", "login.desktop.chatglm.v1", "http.catpaw-turn.v1",
    "claim.doubao-tasks.v1", "http.managed-task.v1",
    "http.codearts-session.v1", "login.codearts.v1", "desktop.credentials.v1", "http.doubao-turn.v1",
    "crypto.deepseek-pow.v1", "crypto.monkeycode-cap.v1", "crypto.pow.v1",
    "desktop.launch.v1", "resources.cookie-file.v1", "credential.kiro-external-refresh.v1",
    "antigravity.acp.v1", "login.webview-capture.v1", "desktop.credentials.declarative.v1",
)

/** 上游 `plugin_host/wasm/manifest.rs:31-34` `RETIRED_CAPABILITIES`（已下线旧能力名）。 */
val phcRetiredCapabilities: List<String> = listOf(
    "credentials.legacy-import.v1",
    "credential.codearts-refresh.v1",
)

/** 上游 `local_direct/manifest.rs:39-44` `COLLECTOR_CAPABILITIES`（严格断网、仅受控只读）。 */
val phcCollectorCapabilities: List<String> = listOf(
    "collector.fs.v1",
    "collector.sqlite.v1",
    "clock.v1",
    "runtime.platform.v1",
)

/** 采集插件允许声明但当前桌面尚未实现的保留前缀：这类能力只会被判为「主程序过低」而非「不允许申请」。 */
private const val PHC_COLLECTOR_CAPABILITY_PREFIX: String = "collector."

/** 上游缓存纠偏识别的旧版 error 文案前缀（`catalog.rs:177-180`）。 */
private val PHC_LEGACY_APP_UPGRADE_REASON_PREFIXES: List<String> = listOf(
    "插件要求协议 ",
    "采集插件要求协议 ",
    "插件要求沙箱接口 ",
    "采集插件要求沙箱接口 ",
)

// ─── 版本语义化比较（update/version.rs）────────────────────────────────────────────

/** 版本号的三段数字核心 + 可选预发布段。核心用 ULong 保存（对应 Rust `u64`）。 */
private class PhcParsedVersion(val major: ULong, val minor: ULong, val patch: ULong, val prerelease: String?)

/**
 * Rust `str::trim` 口径的空白（Unicode White_Space）；与 Kotlin `String.trim()`（Java
 * `Character.isWhitespace`，不含 NBSP/U+2007/U+202F）略有差异，这里按 Rust 逐字符实现以保证
 * 规范化结果一致。
 */
private fun phcIsRustWhitespace(c: Char): Boolean =
    c == '\u0009' || c == '\u000A' || c == '\u000B' || c == '\u000C' || c == '\u000D' || c == ' ' ||
        c == '\u0085' || c == '\u00A0' || c == '\u1680' || c == '\u2007' ||
        (c in '\u2000'..'\u200A') ||
        c == '\u2028' || c == '\u2029' || c == '\u202F' || c == '\u205F' || c == '\u3000'

private fun phcRustTrim(text: String): String {
    var start = 0
    var end = text.length
    while (start < end && phcIsRustWhitespace(text[start])) start++
    while (end > start && phcIsRustWhitespace(text[end - 1])) end--
    return if (start == 0 && end == text.length) text else text.substring(start, end)
}

/**
 * Rust `str::parse::<u64>()` 口径：可选单个 `+` 前缀 + 至少一位 ASCII 数字，不超过 `u64::MAX`；
 * 其余（空串、前导/内嵌空白、`-`、字母、`_`、溢出）一律失败。
 */
private fun phcParseU64(raw: String): ULong? {
    if (raw.isEmpty()) return null
    var start = 0
    if (raw[0] == '+') start = 1
    if (start >= raw.length) return null
    var value = 0UL
    val ten = 10UL
    for (i in start until raw.length) {
        val c = raw[i]
        if (c < '0' || c > '9') return null
        val digit = (c - '0').toULong()
        if (value > (ULong.MAX_VALUE - digit) / ten) return null
        value = value * ten + digit
    }
    return value
}

/**
 * 上游 `update/version.rs:96-120` `split_version` 的逐行移植。
 *
 * 口径：`trim` → 剥**一个**前导 `v`/`V` → 前缀匹配 `^(\d+)\.(\d+)\.(\d+)` 三个 ASCII 数字段
 * （每段按 `u64` 解析，允许前导零，溢出即失败）→ 余下部分在第一个 `+` 之前截断（构建元数据忽略）
 * → 仅当余下部分以 `-` 开头且去掉 `-` 后非空才视为预发布段。核心三段之后的余缀不是 `-` 开头时
 * 一律按「没有预发布段」忽略（如 `3.1.0.1` 忽略 `.1`、`3.1.0beta` 忽略 `beta`、`3.1.0_beta` 忽略 `_beta`）；
 * `3.1.0-`（`-` 后为空）、`3.1.0-+build`（截断后为空）同样没有预发布段；`vv3.1.0` 剥一个 `v` 后以 `v` 开头，无法解析。
 */
private fun phcSplitVersion(text: String): PhcParsedVersion? {
    val trimmed = phcRustTrim(text)
    val body = if (trimmed.startsWith("v") || trimmed.startsWith("V")) trimmed.substring(1) else trimmed
    val core = ArrayList<ULong>(3)
    var rest = body
    for (index in 0..2) {
        var digitsEnd = 0
        while (digitsEnd < rest.length && rest[digitsEnd] in '0'..'9') digitsEnd++
        if (digitsEnd == 0) return null
        core.add(phcParseU64(rest.substring(0, digitsEnd)) ?: return null)
        rest = rest.substring(digitsEnd)
        if (index < 2) {
            if (!rest.startsWith(".")) return null
            rest = rest.substring(1)
        }
    }
    val head = rest.substringBefore('+')
    val prerelease = if (head.startsWith("-")) {
        head.substring(1).takeIf { it.isNotEmpty() }
    } else {
        null
    }
    return PhcParsedVersion(core[0], core[1], core[2], prerelease)
}

/** Rust `&str::cmp`：按 UTF-8 字节无符号字典序比较（不是 UTF-16 码元序）。 */
private fun phcCompareUtf8Bytes(a: String, b: String): Int {
    val left = a.toByteArray(Charsets.UTF_8)
    val right = b.toByteArray(Charsets.UTF_8)
    val common = minOf(left.size, right.size)
    for (i in 0 until common) {
        val diff = (left[i].toInt() and 0xFF) - (right[i].toInt() and 0xFF)
        if (diff != 0) return if (diff < 0) -1 else 1
    }
    return when {
        left.size < right.size -> -1
        left.size > right.size -> 1
        else -> 0
    }
}

/**
 * 上游 `update/version.rs:129-152` `compare_prerelease`：预发布段按 `.` 拆成标识符逐个比较
 *  - 两侧都是数字 → 按 `u64` 数值比较（`beta.2` < `beta.10`）；
 *  - 数字 < 非数字（`alpha.1` < `alpha.beta`）；
 *  - 两侧都是非数字 → 按 ASCII/UTF-8 字节字典序；
 *  - 前缀全相同 → 标识符少的更小（`alpha` < `alpha.1`）。
 * 「数字」的判断与 Rust `parse::<u64>()` 一致（允许前导零，接受可选 `+` 前缀，溢出视为非数字）。
 */
private fun phcComparePrerelease(left: String, right: String): Int {
    val leftParts = left.split('.')
    val rightParts = right.split('.')
    var index = 0
    while (true) {
        val a = leftParts.getOrNull(index)
        val b = rightParts.getOrNull(index)
        if (a == null && b == null) return 0
        if (a == null) return -1
        if (b == null) return 1
        val x = phcParseU64(a)
        val y = phcParseU64(b)
        val order = when {
            x != null && y != null -> when {
                x < y -> -1
                x > y -> 1
                else -> 0
            }
            x != null -> -1
            y != null -> 1
            else -> phcCompareUtf8Bytes(a, b)
        }
        if (order != 0) return order
        index++
    }
}

/**
 * 语义化版本比较（上游 `update/version.rs:162-180` `compare_versions`）：
 * `a > b` 返回 `1`，相等返回 `0`，`a < b` 返回 `-1`；任一侧无法解析返回 `null`。
 *
 * 核心三段数字相同时：无预发布段的一侧更大（`3.1.0` > `3.1.0-beta.1`）；两侧都有预发布段则按
 * [phcComparePrerelease] 逐标识符比较（`3.1.0-beta.2` > `3.1.0-beta.1`，`3.1.0-beta.10` > `3.1.0-beta.2`）。
 * 无法解析（如 `"abc"`、`"3.1"`、`"1..2"`、`"1.2.x"`、`"v"`、核心数字溢出）一律返回 `null`，调用方
 * 注意 `null` 与 `0` 不同。三段核心之后的非 `-` 余缀被忽略（`"3.1.0.1"` 与 `"3.1.0"` 比较为 `0`）。
 */
fun phcCompareVersions(a: String, b: String): Int? {
    val left = phcSplitVersion(a) ?: return null
    val right = phcSplitVersion(b) ?: return null
    val majorOrder = left.major.compareTo(right.major)
    if (majorOrder != 0) return majorOrder
    val minorOrder = left.minor.compareTo(right.minor)
    if (minorOrder != 0) return minorOrder
    val patchOrder = left.patch.compareTo(right.patch)
    if (patchOrder != 0) return patchOrder
    val leftPre = left.prerelease
    val rightPre = right.prerelease
    return when {
        leftPre == null && rightPre == null -> 0
        leftPre == null -> 1
        rightPre == null -> -1
        else -> phcComparePrerelease(leftPre, rightPre)
    }
}

/**
 * 上游 `update/version.rs:82-86` `is_prerelease_version`：可解析且带非空 `-` 预发布段才为 `true`。
 * 例如 `3.1.0-beta.1` → `true`；`3.1.0`、`3.1.0+build`、`3.1.0-beta` 中最后一个为 `true`；
 * `3.1.0_beta`、`3.1.0.1`、`abc` → `false`。
 */
fun phcIsPrereleaseVersion(text: String): Boolean = phcSplitVersion(text)?.prerelease != null

// ─── 最低主程序版本 ──────────────────────────────────────────────────────────────

/**
 * 上游 `plugin_host/wasm/manifest.rs:93-104` `normalize_min_app_version`：
 * `null`/空白 → `null`；`trim` 后剥一个 `v`/`V` 前缀；结果必须是 [phcCompareVersions] 可解析的
 * 版本号，否则 `null`（视为「未声明最低版本」，不阻止安装）。返回剥掉 `v` 前缀后的干净文本。
 *
 * 注意与上游一致：只剥一层前缀——`"vv3.1.0"` 会归一为 `"v3.1.0"`（`compare_versions` 内部还会再剥一层）。
 */
fun phcNormalizeMinAppVersion(raw: String?): String? {
    if (raw == null) return null
    val trimmed = phcRustTrim(raw)
    if (trimmed.isEmpty()) return null
    val clean = if (trimmed.startsWith("v") || trimmed.startsWith("V")) trimmed.substring(1) else trimmed
    if (phcCompareVersions(clean, clean) == null) return null
    return clean
}

/** [phcCheckMinAppVersionFor] 的结果（对应 Rust `Result<Option<String>, String>`）。 */
sealed class PhcMinAppVersionCheck {
    /** 通过；[normalizedMinAppVersion] 为规范化后的最低版本（未声明/不可识别时为 `null`）。 */
    data class Ok(val normalizedMinAppVersion: String?) : PhcMinAppVersionCheck()

    /** 当前主程序版本低于要求；[reason] 即上游原文案。 */
    data class Err(val reason: String) : PhcMinAppVersionCheck()
}

/**
 * 上游 `plugin_host/wasm/manifest.rs:106-121` `check_min_app_version_for`。
 *
 * - 最低版本声明不可识别或为空 → [PhcMinAppVersionCheck.Ok] 且规范化值为 `null`（不阻止）；
 * - 当前版本同样 `trim` + 剥一层 `v`/`V`；`compare_versions(current, min) == -1` 才失败
 *   （当前版本无法解析、相等、或更高都通过——与上游一致，`null != Some(-1)`）；
 * - 失败文案原文：`当前软件版本（v{clean_cur}）过低，该插件需要主程序 v{clean_min} 及以上版本，请先升级主程序`。
 *   注意 `clean_cur` 是剥掉 `v` 之后的当前版本（原文案又拼了一个 `v`）。
 */
fun phcCheckMinAppVersionFor(currentVersion: String, minAppVersion: String?): PhcMinAppVersionCheck {
    val cleanMin = phcNormalizeMinAppVersion(minAppVersion) ?: return PhcMinAppVersionCheck.Ok(null)
    val trimmedCur = phcRustTrim(currentVersion)
    val cleanCur = if (trimmedCur.startsWith("v") || trimmedCur.startsWith("V")) {
        trimmedCur.substring(1)
    } else {
        trimmedCur
    }
    if (phcCompareVersions(cleanCur, cleanMin) == -1) {
        return PhcMinAppVersionCheck.Err(
            "当前软件版本（v$cleanCur）过低，该插件需要主程序 v$cleanMin 及以上版本，请先升级主程序",
        )
    }
    return PhcMinAppVersionCheck.Ok(cleanMin)
}

// ─── 宿主兼容性裁决 ──────────────────────────────────────────────────────────────

/**
 * 上游 `HostCompatibility`（`plugin_host/wasm/manifest.rs:70-91`）的强类型移植。
 *
 * @property compatible 是否与当前宿主兼容。
 * @property upgradeAppRequired 不兼容时是否属于「主程序需要升级」（`true`）还是「插件过旧/非法/需更新插件」
 *   （`false`）。仅当 [compatible] 为 `false` 时有意义；裁决中 `true` 的四种情形：协议过高、最低主程序
 *   版本不满足、ABI 过高、声明了宿主未支持的能力。
 * @property missingCapabilities 未支持能力名（保序去重）；只有 provider 的「能力缺失」与 collector 的
 *   「collector.* 缺失」会非空，其余失败与成功均为空表。
 * @property minAppVersion 规范化后的最低主程序版本（成功或任一失败路径只要可识别都会带上）。
 * @property reason 失败原因原文案（成功时为 `null`）。
 */
data class PhcHostCompatibility(
    val compatible: Boolean,
    val upgradeAppRequired: Boolean,
    val missingCapabilities: List<String>,
    val minAppVersion: String?,
    val reason: String?,
) {
    companion object {
        /** 兼容：`upgradeAppRequired = false`、`missingCapabilities = []`、`reason = null`。 */
        fun ok(minAppVersion: String?): PhcHostCompatibility =
            PhcHostCompatibility(true, false, emptyList(), minAppVersion, null)

        /** 不兼容：`compatible = false`。 */
        fun fail(
            upgradeAppRequired: Boolean,
            missingCapabilities: List<String>,
            minAppVersion: String?,
            reason: String,
        ): PhcHostCompatibility =
            PhcHostCompatibility(false, upgradeAppRequired, missingCapabilities, minAppVersion, reason)
    }
}

/**
 * 宿主能力/协议规格。默认值是**上游桌面 v3.7.7** 的规格，用于本内核的独立测试与桌面口径回归。
 *
 * **Android 接线必须显式传入本机真实值**：
 * ```
 * val androidHost = PhcHostSpec(capabilities = WasmSpec.HOST_CAPABILITIES.toSet())
 * ```
 * 不要把默认的 59 项桌面表当作 Android 能力集。
 *
 * @property abi 宿主支持的 Wasm/采集 ABI（上游 provider 为 1，collector 为 1）。
 * @property protocolVersion 宿主支持的协议版本（上游 v3.7.7 为 1）。
 * @property capabilities 宿主已实现且允许声明的能力集合。
 * @property retiredCapabilities 已下线能力集合（命中即「插件过旧，请更新插件」）。
 * @property maxRequiresEntries `requires` 条目数防 DoS 上限（> 上限即判不兼容）。
 */
data class PhcHostSpec(
    val abi: Long = PHC_ABI,
    val protocolVersion: Long = PHC_PROTOCOL_VERSION,
    val capabilities: Set<String> = phcUpstreamProviderCapabilities.toSet(),
    val retiredCapabilities: Set<String> = phcRetiredCapabilities.toSet(),
    val maxRequiresEntries: Int = PHC_MAX_REQUIRES_ENTRIES,
) {
    companion object {
        /** 上游桌面 v3.7.7 provider 规格（59 能力、ABI 1、协议 1、retired 2 项、上限 256）。 */
        val UPSTREAM_PROVIDER: PhcHostSpec = PhcHostSpec()

        /** 上游桌面 v3.7.7 本地采集插件规格（4 能力、ABI 1、协议 1、无 retired、上限 256）。 */
        val UPSTREAM_COLLECTOR: PhcHostSpec = PhcHostSpec(
            abi = PHC_COLLECTOR_ABI,
            protocolVersion = PHC_COLLECTOR_PROTOCOL,
            capabilities = phcCollectorCapabilities.toSet(),
            retiredCapabilities = emptySet(),
            maxRequiresEntries = PHC_MAX_COLLECTOR_REQUIRES_ENTRIES,
        )
    }
}

/**
 * 上游 `plugin_host/catalog.rs:93-126` `evaluate_compatibility_for_version` 的分类口径。
 * [fromWire] 对应 `item["category"].as_str()`：`"local_collector"` / `"scheduled_task"` 之外的
 * 一切值（含 `null`、`"provider"`、未知字符串）都走 provider 的 Wasm 清单判定。
 */
enum class PhcCatalogCategory(val wire: String) {
    PROVIDER("provider"),
    SCHEDULED_TASK("scheduled_task"),
    LOCAL_COLLECTOR("local_collector"),
    ;

    companion object {
        fun fromWire(raw: String?): PhcCatalogCategory = when (raw) {
            "local_collector" -> LOCAL_COLLECTOR
            "scheduled_task" -> SCHEDULED_TASK
            else -> PROVIDER
        }
    }
}

/**
 * 上游 `plugin_host/wasm/manifest.rs:123-130` `format_display_list`：取前 8 项、每项过滤控制字符后截
 * 前 80 个字符，用 `、` 连接。用于能力缺失/旧能力下线的 reason 文案。
 */
private fun phcFormatDisplayList(items: List<String>): String =
    items.take(8).joinToString("、") { item ->
        val builder = StringBuilder()
        for (c in item) {
            if (c.isISOControl()) continue
            if (builder.length >= 80) break
            builder.append(c)
        }
        builder.toString()
    }

/**
 * 上游 `plugin_host/wasm/manifest.rs:132-230` `check_host_compatibility_for_version`（provider/WASM 清单）。
 *
 * 判定顺序与优先级（先命中先返回，文案逐字对齐上游）：
 * 1. 规范化 `minAppVersion`（只用于回填，不产生失败）；
 * 2. `protocol != null`：`> host.protocolVersion` → 失败且 `upgradeAppRequired = true`；
 *    `< host.protocolVersion` → 失败且 `false`；等于 → 继续；
 * 3. 最低主程序版本不满足 → 失败且 `true`（原因来自 [phcCheckMinAppVersionFor]）；
 * 4. `abi != null`：`> host.abi` → 失败且 `true`；`< host.abi` → 失败且 `false`；
 * 5. `requires.size > host.maxRequiresEntries` → 失败且 `false`（`Wasm 能力声明过多`）；
 * 6. 遍历 `requires`：命中 `host.capabilities` 跳过；命中 `host.retiredCapabilities` 计入 retired（保序
 *    去重）；其余计入 missing（保序去重）；
 * 7. missing 非空 → 失败且 `true`，`missingCapabilities = missing`，原因列出前 8 个缺失能力；
 * 8. retired 非空 → 失败且 `false`，`missingCapabilities = []`，原因列出前 8 个下线能力；
 * 9. 全部通过 → `ok(normalizedMin)`。
 *
 * 与上游一致：失败分支的 `minAppVersion` 都是步骤 1 的规范化值（即使失败发生在版本判断之前）；
 * capability 条目按 `requires` 原顺序、按原始字符串去重（不做 trim/大小写折叠）。
 *
 * 接线前提：调用方已完成 `requires` 的类型归一（Rust `Vec<String>`，如 JSON 数组中的非字符串会被
 * serde 拒绝而不在此处过滤）；`protocol`/`abi` 的 `u32` 归一亦由调用方完成。
 */
fun phcCheckHostCompatibilityForVersion(
    currentVersion: String,
    protocolVersion: Long?,
    abi: Long?,
    requires: List<String>,
    minAppVersion: String?,
    host: PhcHostSpec = PhcHostSpec.UPSTREAM_PROVIDER,
): PhcHostCompatibility {
    val normalizedMin = phcNormalizeMinAppVersion(minAppVersion)
    if (protocolVersion != null) {
        if (protocolVersion > host.protocolVersion) {
            return PhcHostCompatibility.fail(
                upgradeAppRequired = true,
                missingCapabilities = emptyList(),
                minAppVersion = normalizedMin,
                reason = "当前软件版本过低，该插件要求协议版本 $protocolVersion（当前支持 ${host.protocolVersion}），请先升级主程序",
            )
        }
        if (protocolVersion < host.protocolVersion) {
            return PhcHostCompatibility.fail(
                upgradeAppRequired = false,
                missingCapabilities = emptyList(),
                minAppVersion = normalizedMin,
                reason = "当前插件版本过旧，要求协议版本 $protocolVersion（当前支持 ${host.protocolVersion}），请更新插件到最新版本",
            )
        }
    }
    val minCheck = phcCheckMinAppVersionFor(currentVersion, minAppVersion)
    if (minCheck is PhcMinAppVersionCheck.Err) {
        return PhcHostCompatibility.fail(true, emptyList(), normalizedMin, minCheck.reason)
    }
    if (abi != null) {
        if (abi > host.abi) {
            return PhcHostCompatibility.fail(
                upgradeAppRequired = true,
                missingCapabilities = emptyList(),
                minAppVersion = normalizedMin,
                reason = "当前软件版本过低，该插件需要 Wasm 接口 $abi（当前支持 ${host.abi}），请先升级主程序",
            )
        }
        if (abi < host.abi) {
            return PhcHostCompatibility.fail(
                upgradeAppRequired = false,
                missingCapabilities = emptyList(),
                minAppVersion = normalizedMin,
                reason = "当前插件版本过旧，需要 Wasm 接口 $abi（当前支持 ${host.abi}），请更新插件到最新版本",
            )
        }
    }
    if (requires.size > host.maxRequiresEntries) {
        return PhcHostCompatibility.fail(
            upgradeAppRequired = false,
            missingCapabilities = emptyList(),
            minAppVersion = normalizedMin,
            reason = "Wasm 能力声明过多",
        )
    }
    val missing = LinkedHashSet<String>()
    val retired = LinkedHashSet<String>()
    for (cap in requires) {
        if (cap in host.capabilities) continue
        if (cap in host.retiredCapabilities) {
            retired.add(cap)
        } else {
            missing.add(cap)
        }
    }
    if (missing.isNotEmpty()) {
        val missingList = missing.toList()
        val joined = phcFormatDisplayList(missingList)
        return PhcHostCompatibility.fail(
            upgradeAppRequired = true,
            missingCapabilities = missingList,
            minAppVersion = normalizedMin,
            reason = "当前软件版本过低，不支持该插件所需能力（$joined），请先升级主程序",
        )
    }
    if (retired.isNotEmpty()) {
        val retiredList = retired.toList()
        val joined = phcFormatDisplayList(retiredList)
        return PhcHostCompatibility.fail(
            upgradeAppRequired = false,
            missingCapabilities = emptyList(),
            minAppVersion = normalizedMin,
            reason = "当前插件版本过旧，所依赖的旧能力（$joined）已下线，请更新插件到最新版本",
        )
    }
    return PhcHostCompatibility.ok(normalizedMin)
}

/**
 * 上游 `local_direct/manifest.rs:598-696` `check_collector_host_compatibility_for_version`（本地采集插件）。
 *
 * 判定顺序与文案同上游：
 * 1. 规范化 `minAppVersion`；
 * 2. `protocol` 过高 → `true`（`该采集插件要求协议版本…`），过低 → `false`（`当前采集插件版本过旧…`）；
 * 3. 最低主程序版本不满足 → `true`；
 * 4. `abi` 过高 → `true`（`该采集插件需要 ABI …`），过低 → `false`；
 * 5. `requires.size > host.maxRequiresEntries` → `false`（`采集插件能力声明过多`）；
 * 6. 遍历 `requires`：命中 `host.capabilities` 跳过；否则若 `cap` 是已知采集能力表中的一项
 *    （[phcCollectorCapabilities] 的 `clock.v1`/`runtime.platform.v1` 等，但宿主规格未实现它 → 主程序过低）
 *    或以 `collector.` 开头（未来采集能力 → 主程序过低），计入 missing（保序去重）；**其余任何能力立即失败**
 *    且 `false`，原因 `本机采集插件不允许申请能力「{cap}」（采集插件严格断网、仅支持受控只读能力）`
 *    （例如 `http.v1`、`clock.v2`、`runtime.platform.v2`、任意非 `collector.` 前缀串）；不继续累积、不报告 missing。
 *    使用默认 [PhcHostSpec.UPSTREAM_COLLECTOR]（`host.capabilities` 即完整采集能力表）时与上游
 *    `COLLECTOR_CAPABILITIES.contains(cap)` 的判定完全等价；传入更窄的规格时，表内能力表现为「主程序过低」
 *    并计入 `missingCapabilities`，而不是「不允许申请」；
 * 7. missing 非空 → `true`，`missingCapabilities = missing`，原因
 *    `当前软件版本过低，不支持该采集插件所需能力（{前 8 项}），请先升级主程序`；
 * 8. 通过 → `ok(normalizedMin)`。
 *
 * 与上游一致：没有 retired 能力机制；`clock.v1`/`runtime.platform.v1` 属于 [phcCollectorCapabilities]，
 * 而 `clock.v2` 这类非 `collector.` 前缀的未知能力属于「不允许申请」。
 */
fun phcCheckCollectorHostCompatibilityForVersion(
    currentVersion: String,
    protocolVersion: Long?,
    abi: Long?,
    requires: List<String>,
    minAppVersion: String?,
    host: PhcHostSpec = PhcHostSpec.UPSTREAM_COLLECTOR,
): PhcHostCompatibility {
    val normalizedMin = phcNormalizeMinAppVersion(minAppVersion)
    if (protocolVersion != null) {
        if (protocolVersion > host.protocolVersion) {
            return PhcHostCompatibility.fail(
                upgradeAppRequired = true,
                missingCapabilities = emptyList(),
                minAppVersion = normalizedMin,
                reason = "当前软件版本过低，该采集插件要求协议版本 $protocolVersion（当前支持 ${host.protocolVersion}），请先升级主程序",
            )
        }
        if (protocolVersion < host.protocolVersion) {
            return PhcHostCompatibility.fail(
                upgradeAppRequired = false,
                missingCapabilities = emptyList(),
                minAppVersion = normalizedMin,
                reason = "当前采集插件版本过旧，要求协议版本 $protocolVersion（当前支持 ${host.protocolVersion}），请更新插件到最新版本",
            )
        }
    }
    val minCheck = phcCheckMinAppVersionFor(currentVersion, minAppVersion)
    if (minCheck is PhcMinAppVersionCheck.Err) {
        return PhcHostCompatibility.fail(true, emptyList(), normalizedMin, minCheck.reason)
    }
    if (abi != null) {
        if (abi > host.abi) {
            return PhcHostCompatibility.fail(
                upgradeAppRequired = true,
                missingCapabilities = emptyList(),
                minAppVersion = normalizedMin,
                reason = "当前软件版本过低，该采集插件需要 ABI $abi（当前支持 ${host.abi}），请先升级主程序",
            )
        }
        if (abi < host.abi) {
            return PhcHostCompatibility.fail(
                upgradeAppRequired = false,
                missingCapabilities = emptyList(),
                minAppVersion = normalizedMin,
                reason = "当前采集插件版本过旧，需要 ABI $abi（当前支持 ${host.abi}），请更新插件到最新版本",
            )
        }
    }
    if (requires.size > host.maxRequiresEntries) {
        return PhcHostCompatibility.fail(
            upgradeAppRequired = false,
            missingCapabilities = emptyList(),
            minAppVersion = normalizedMin,
            reason = "采集插件能力声明过多",
        )
    }
    val missing = LinkedHashSet<String>()
    for (cap in requires) {
        if (cap in host.capabilities) continue
        // 已知采集能力但当前宿主规格未实现，或未来的 collector.* 能力 → 视为宿主过旧（计入 missing）；
        // 只有既非宿主支持、又不在已知采集能力表、也不是 collector.* 前缀的能力才属于「不允许申请」。
        if (cap.startsWith(PHC_COLLECTOR_CAPABILITY_PREFIX) || cap in phcCollectorCapabilities) {
            missing.add(cap)
        } else {
            return PhcHostCompatibility.fail(
                upgradeAppRequired = false,
                missingCapabilities = emptyList(),
                minAppVersion = normalizedMin,
                reason = "本机采集插件不允许申请能力「$cap」（采集插件严格断网、仅支持受控只读能力）",
            )
        }
    }
    if (missing.isNotEmpty()) {
        val missingList = missing.toList()
        val joined = phcFormatDisplayList(missingList)
        return PhcHostCompatibility.fail(
            upgradeAppRequired = true,
            missingCapabilities = missingList,
            minAppVersion = normalizedMin,
            reason = "当前软件版本过低，不支持该采集插件所需能力（$joined），请先升级主程序",
        )
    }
    return PhcHostCompatibility.ok(normalizedMin)
}

/**
 * 上游 `task_plugins/types.rs:457-466` `check_task_host_compatibility_for_version`（定时任务插件）：
 * 只看最低主程序版本；协议、ABI、`requires` 一律忽略。失败时 `upgradeAppRequired = true`，
 * `missingCapabilities = []`，`minAppVersion` 为规范化值。
 */
fun phcCheckTaskHostCompatibilityForVersion(
    currentVersion: String,
    minAppVersion: String?,
): PhcHostCompatibility {
    val normalizedMin = phcNormalizeMinAppVersion(minAppVersion)
    val minCheck = phcCheckMinAppVersionFor(currentVersion, minAppVersion)
    if (minCheck is PhcMinAppVersionCheck.Err) {
        return PhcHostCompatibility.fail(true, emptyList(), normalizedMin, minCheck.reason)
    }
    return PhcHostCompatibility.ok(normalizedMin)
}

/**
 * 上游 `plugin_host/catalog.rs:93-126` `evaluate_compatibility_for_version`：
 * - 先做 `protocolVersion > 0` 过滤（`protocol == 0` 或 `null` 视为未声明，不再判「插件过旧」）；
 *   **注意**直接调用 [phcCheckHostCompatibilityForVersion] / [phcCheckCollectorHostCompatibilityForVersion]
 *   不会做这一步过滤（与上游清单层一致：清单里显式写协议 0 会被判过旧）。
 * - [PhcCatalogCategory.LOCAL_COLLECTOR] → [phcCheckCollectorHostCompatibilityForVersion]；
 * - [PhcCatalogCategory.SCHEDULED_TASK] → [phcCheckTaskHostCompatibilityForVersion]（忽略协议/ABI/requires）；
 * - 其余 → [phcCheckHostCompatibilityForVersion]。
 *
 * 接线前提：`abi`/`protocol` 已按 `as_u64 → u32::try_from` 归一（非法即 `null`）。
 */
fun phcEvaluateHostCompatibilityForVersion(
    currentVersion: String,
    category: PhcCatalogCategory,
    protocolVersion: Long?,
    abi: Long?,
    requires: List<String>,
    minAppVersion: String?,
    providerSpec: PhcHostSpec = PhcHostSpec.UPSTREAM_PROVIDER,
    collectorSpec: PhcHostSpec = PhcHostSpec.UPSTREAM_COLLECTOR,
): PhcHostCompatibility {
    val effectiveProtocol = if (protocolVersion != null && protocolVersion > 0L) protocolVersion else null
    return when (category) {
        PhcCatalogCategory.LOCAL_COLLECTOR -> phcCheckCollectorHostCompatibilityForVersion(
            currentVersion, effectiveProtocol, abi, requires, minAppVersion, collectorSpec,
        )
        PhcCatalogCategory.SCHEDULED_TASK -> phcCheckTaskHostCompatibilityForVersion(currentVersion, minAppVersion)
        PhcCatalogCategory.PROVIDER -> phcCheckHostCompatibilityForVersion(
            currentVersion, effectiveProtocol, abi, requires, minAppVersion, providerSpec,
        )
    }
}

/**
 * 上游 `plugin_host/wasm/manifest.rs:241-246` `error_requires_app_upgrade`：错误文案是否属于
 * 「需要升级主程序」类（用于增量判断一轮更新检查是否因主程序版本不足而不应报错/可忽略）。
 */
fun phcErrorRequiresAppUpgrade(msg: String): Boolean =
    msg.contains("请先升级主程序") ||
        msg.contains("升级主程序后再安装") ||
        (msg.contains("当前软件版本") && msg.contains("过低")) ||
        msg.contains("需要主程序 v")

/**
 * 上游 `catalog.rs:174-181` 的旧缓存 error 识别：除了 [phcErrorRequiresAppUpgrade] 的四种外，
 * 还识别旧版本目录里以协议/沙箱接口为主语的错误前缀（新版已改成明确的 `hostCompatible` 字段，
 * 旧缓存里的这类 error 是误报，主程序升级后应纠偏为 `error = false`）。
 */
fun phcErrorReasonLooksLikeAppUpgrade(msg: String): Boolean =
    phcErrorRequiresAppUpgrade(msg) || PHC_LEGACY_APP_UPGRADE_REASON_PREFIXES.any { msg.startsWith(it) }

// ─── 目录缓存字段 / 更新裁决 / 自动更新门禁 ─────────────────────────────────────────

/**
 * 目录条目（或更新项）上的兼容性缓存字段的强类型视图。默认值对应上游 `unwrap_or(true/false)` 口径：
 * - `hostCompatible == null` → 视为 `true`；
 * - `upgradeAppRequired == null` → 视为 `false`；
 * - `incompatible = !hostCompatibleOrDefault || upgradeAppRequiredOrDefault`。
 */
data class PhcCatalogCompatFields(
    val hostCompatible: Boolean? = null,
    val upgradeAppRequired: Boolean? = null,
    val missingCapabilities: List<String> = emptyList(),
    val compatibilityReason: String? = null,
    val minAppVersion: String? = null,
    val latestIncompatibleVersion: String? = null,
    val latestIncompatibleReason: String? = null,
) {
    val hostCompatibleOrDefault: Boolean get() = hostCompatible ?: true
    val upgradeAppRequiredOrDefault: Boolean get() = upgradeAppRequired ?: false

    /** 安装/下载/可更新判断统一使用的不兼容谓词。 */
    val incompatible: Boolean get() = !hostCompatibleOrDefault || upgradeAppRequiredOrDefault

    companion object {
        val EMPTY: PhcCatalogCompatFields = PhcCatalogCompatFields()
    }
}

/**
 * `plugin_host/catalog.rs:606-657` `updates_with_packs` 的裁决输入（每个已装插件一项）。
 * 文件/平台相关字段由接线层从目录条目快照提取：
 *
 * @property packVersion 已装插件版本（`pack.version`）。
 * @property supported 是否 `PackSupportState::Supported`（旧原生插件为 `false`）。
 * @property entryPresent 目录快照里能否按 id 找到条目。
 * @property latestVersion 目录条目选出的可发布版本（`entry["version"] as str`；selected 为空时 `null`）。
 * @property hasTargetPlatform `entry["platforms"]` 中是否存在 `target == "wasm32-unknown-unknown"` 的资产。
 * @property catalogChecked 目录快照 `checked == true`。
 * @property catalogStale 目录快照 `stale == true`（目录整体异常）。
 * @property entryError 条目 `error == true`（条目级错误，例如附件格式无效）。
 * @property entryReason 条目 `reason as str`（条目级失败原因）。
 * @property catalogReason 目录快照 `reason as str`（目录级失败原因）。
 * @property compat 条目的兼容性字段视图。
 */
data class PhcUpdateInput(
    val packVersion: String,
    val supported: Boolean,
    val entryPresent: Boolean = true,
    val latestVersion: String? = null,
    val hasTargetPlatform: Boolean = false,
    val catalogChecked: Boolean = false,
    val catalogStale: Boolean = false,
    val entryError: Boolean = false,
    val entryReason: String? = null,
    val catalogReason: String? = null,
    val compat: PhcCatalogCompatFields = PhcCatalogCompatFields.EMPTY,
)

/**
 * `updates_with_packs` 每个插件的核心裁决结果。
 *
 * @property available 是否可更新：`supported && !incompatible && latestVersion > packVersion && hasTargetPlatform`。
 * @property error 是否呈现错误：不兼容时只反映目录级 `stale`；否则 `entryError || catalogStale`。
 * @property incompatible `!hostCompatible || upgradeAppRequired`。
 * @property reason 展示原因（`available == true` 时为 `null`），优先级见 [phcUpdateDecision]。
 */
data class PhcUpdateDecision(
    val available: Boolean,
    val error: Boolean,
    val incompatible: Boolean,
    val reason: String?,
)

/**
 * 上游 `plugin_host/catalog.rs:606-657` `updates_with_packs` 的裁决核心（逐行对齐）：
 * 1. `available = supported && !incompatible && compare_versions(latest, packVersion) == 1 && hasTargetPlatform`；
 * 2. `error = if (incompatible) catalogStale else entryError || catalogStale`；
 * 3. `reason` 优先级：
 *    a. `!supported` → [PHC_LEGACY_PACK_REASON]；
 *    b. `incompatible` → `compat.compatibilityReason ?: "当前软件版本过低，请先升级主程序"`；
 *    c. `error` → `failure["reason"]`：`catalogStale` 为真时取 `catalogReason`（目录级失败优先）；
 *       否则取 `entryReason`（条目级失败原因，缺失即 `null`，**不会**回退到 `catalogReason`）；
 *    d. `!entryPresent && catalogChecked` → `插件不在官网目录中，暂无可用更新`；
 *    e. `available` → `null`；
 *    f. `!catalogChecked` → `尚未检查更新`；
 *    g. `latestVersion == null || !hasTargetPlatform` → `当前通道暂无可安装的版本`；
 *    h. 否则 → `已经是最新版本`。
 *
 * 与上游一致：不兼容条目**绝不**因不兼容本身被置 `error = true`（除非目录整体 stale），避免污染全局
 * 目录异常横幅；`supported == false` 的旧插件即使目录里没有条目也先报 LEGACY 原因。
 * `catalogChecked`/`entryPresent` 等布尔取值需由接线层用 `== true` 严格比较得到。
 */
fun phcUpdateDecision(input: PhcUpdateInput): PhcUpdateDecision {
    val incompatible = input.compat.incompatible
    val higher = input.latestVersion?.let { phcCompareVersions(it, input.packVersion) == 1 } ?: false
    val available = input.supported && !incompatible && higher && input.hasTargetPlatform
    val catalogError = input.catalogStale
    val error = if (incompatible) catalogError else (input.entryError || catalogError)
    val reason: String? = when {
        !input.supported -> PHC_LEGACY_PACK_REASON
        incompatible -> input.compat.compatibilityReason ?: PHC_INCOMPATIBLE_FALLBACK_REASON
        error -> when {
            catalogError -> input.catalogReason
            else -> input.entryReason
        }
        !input.entryPresent && input.catalogChecked -> "插件不在官网目录中，暂无可用更新"
        available -> null
        !input.catalogChecked -> "尚未检查更新"
        input.latestVersion == null || !input.hasTargetPlatform -> "当前通道暂无可安装的版本"
        else -> "已经是最新版本"
    }
    return PhcUpdateDecision(available = available, error = error, incompatible = incompatible, reason = reason)
}

/**
 * 上游 `catalog.rs:832-838` `auto_update_packs` 的跳过门禁的兼容性部分：条目 `error == true`、
 * `hostCompatible == false`、`upgradeAppRequired == true` 任一命中即跳过该插件的自动更新
 * （缺省值语义：缺失 `hostCompatible` 不算跳过；缺失 `upgradeAppRequired` 不算跳过）。
 * 该处用的是**原始字段**比较而非 [PhcCatalogCompatFields.incompatible]，故单独提供且只读原始可空字段。
 * 其余跳过条件（插件正在操作中、无版本号、启用/签名/来源等）不在此内核范围。
 */
fun phcAutoUpdateSkipGate(entryError: Boolean, compat: PhcCatalogCompatFields): Boolean =
    entryError || compat.hostCompatible == false || compat.upgradeAppRequired == true

// ─── 目录候选版本选举 ────────────────────────────────────────────────────────────

/**
 * 目录条目里单个候选版本（来自 `entry["releases"]` 的某一项，**已完成**上游
 * `select_catalog_release` 的 `pick_release_assets` 解析、`validate_release_urls` 校验、
 * `channels.accepts(prerelease)` 通道过滤，以及由接线层按上游 `enrich` 规则回填的 fallback 字段：
 * 候选缺 `abi` 时用条目 `abi`；候选 `requires` 为空时用条目 `requires`；候选无 `minAppVersion` 时用条目
 * 规范化后的 `minAppVersion`；`protocolVersion` 传入 `(detail.protocol > 0).then -> detail.protocol`）。
 * 注意：解析失败/URL 校验失败的候选在上游会被跳过并记 `parse_error`（全部无效时返回
 * `官网插件版本或附件格式无效`），通道不接受的候选直接跳过——这些过滤不在本函数，由接线层在新版
 * 循环前完成。
 */
data class PhcCatalogReleaseCandidate(
    val version: String,
    val protocolVersion: Long? = null,
    val abi: Long? = null,
    val requires: List<String> = emptyList(),
    val minAppVersion: String? = null,
)

/**
 * 选举结果（对应上游 `select_catalog_release` 的 `Ok(Some((assets, compat, latest_incompat_version,
 * latest_incompat_reason)))`）。
 *
 * @property version 选中发布版本的 `version` 原文。
 * @property hostCompatibility 对该版本的兼容性裁决。
 * @property latestIncompatibleVersion 当选中项是兼容版本、且存在**版本号更高**的目录版本（`bestAny`）
 *   不兼容时，记录该不兼容版本号；否则 `null`。
 * @property latestIncompatibleReason `bestAny` 不兼容时的 `compat.reason`（可能是 `null`）。
 */
data class PhcCatalogSelection(
    val version: String,
    val hostCompatibility: PhcHostCompatibility,
    val latestIncompatibleVersion: String? = null,
    val latestIncompatibleReason: String? = null,
)

/**
 * 上游 `plugin_host/catalog.rs:234-286` `select_catalog_release` 的选举核心（多候选 `releases` 分支）：
 * - 顺序遍历候选：`bestAny` 记录版本号语义最大的候选（不论兼容性）；`bestCompatible` 只在
 *   `compat.compatible == true` 的候选里取版本号语义最大者；
 * - 替换条件严格是 `compare_versions(新, 旧) == Some(1)`：相等保留先出现者，任何一侧无法解析也不替换
 *   （所以不可解析版本号不会挤掉已选中的可解析版本，反之亦然）；
 * - 有 `bestCompatible` 时：若 `bestAny` 不兼容且版本**严格高于**选中兼容版本，则填
 *   `latestIncompatibleVersion` / `latestIncompatibleReason`（供 UI 提示「新版本需升级主程序」）；
 *   否则两者为 `null`。返回兼容版本。特别地：若最高版本本身兼容，不会记录较低版本的不兼容为
 *   latestIncompatible；若最高不兼容版本与兼容版本号相同（不同发布项同号），版本比较为 `0` 也不记录；
 * - 没有兼容候选时：返回 `bestAny`（不兼容候选）并让调用方看到 `compatible = false`，仍不置 error；
 * - 候选为空 → 返回 `null`（对应上游 `Ok(None)`；上游在无有效条目且有 `parse_error` 时返回
 *   `Err("官网插件版本或附件格式无效")` 由接线层处理）。
 *
 * 单候选 `release`（无 `releases` 数组）分支的上游语义等于「该候选直接评估」：接线层可把它作为
 * 单元素 `candidates` 传入（通道不接受时上游返回错误 `官网插件版本不属于当前通道`，需接线层先过滤）。
 */
fun phcSelectCatalogRelease(
    currentVersion: String,
    category: PhcCatalogCategory,
    candidates: List<PhcCatalogReleaseCandidate>,
    providerSpec: PhcHostSpec = PhcHostSpec.UPSTREAM_PROVIDER,
    collectorSpec: PhcHostSpec = PhcHostSpec.UPSTREAM_COLLECTOR,
): PhcCatalogSelection? {
    var bestAny: PhcCatalogSelection? = null
    var bestCompatible: PhcCatalogSelection? = null
    for (candidate in candidates) {
        val compat = phcEvaluateHostCompatibilityForVersion(
            currentVersion = currentVersion,
            category = category,
            protocolVersion = candidate.protocolVersion,
            abi = candidate.abi,
            requires = candidate.requires,
            minAppVersion = candidate.minAppVersion,
            providerSpec = providerSpec,
            collectorSpec = collectorSpec,
        )
        val current = PhcCatalogSelection(candidate.version, compat)
        val anyRef = bestAny
        if (anyRef == null || phcCompareVersions(candidate.version, anyRef.version) == 1) {
            bestAny = current
        }
        val compatibleRef = bestCompatible
        if (compat.compatible && (compatibleRef == null || phcCompareVersions(candidate.version, compatibleRef.version) == 1)) {
            bestCompatible = current
        }
    }
    val compatible = bestCompatible ?: return bestAny
    val any = bestAny
    if (any != null && !any.hostCompatibility.compatible && phcCompareVersions(any.version, compatible.version) == 1) {
        return compatible.copy(
            latestIncompatibleVersion = any.version,
            latestIncompatibleReason = any.hostCompatibility.reason,
        )
    }
    return compatible
}

// ─── 缓存重算与旧 error 纠偏（stale-cache heal）──────────────────────────────────────

/**
 * 目录缓存条目（或快照项）中参与兼容性重算的字段（`catalog.rs:142-165` 读取口径）。
 *
 * @property category `item["category"].as_str()` 解析后的分类（缺失/未知 → [PhcCatalogCategory.PROVIDER]）。
 * @property protocolVersion `item["protocol"]` 经 `as_u64 → u32::try_from` 归一（缺失/非法 → `null`）。
 * @property abi `item["abi"]` 同上。
 * @property requires `item["requires"]` 经 `read_string_list` 口径提取（仅字符串、保序、最多前 256 项；
 *   非数组/缺失 → 空表）。**这里要求接线层已按该口径截断/过滤**，本函数不再截断，否则长度会与上游
 *   「声明过多」判定不一致。
 * @property minAppVersion `item["minAppVersion"]`，缺失时回退 `item["min_app_version"]` 的字符串值
 *   （注意上游语义：`minAppVersion` 键存在但为 `null`/非字符串时**不会**再回退下划线键）。
 * @property error 缓存条目当前 `error == true`。
 * @property reason 缓存条目当前 `reason as str`（缺失/非字符串 → `null`）。
 */
data class PhcCachedCatalogCompat(
    val category: PhcCatalogCategory = PhcCatalogCategory.PROVIDER,
    val protocolVersion: Long? = null,
    val abi: Long? = null,
    val requires: List<String> = emptyList(),
    val minAppVersion: String? = null,
    val error: Boolean = false,
    val reason: String? = null,
)

/**
 * [phcApplyHostCompatibilityForVersion] 的输出：对缓存条目应写入的兼容性字段，外加纠偏后的
 * `error`/`reason`。
 *
 * @property compatibility 用当前主程序版本重算的完整裁决。
 * @property hostCompatible 应写入 `item["hostCompatible"]` 的值。
 * @property upgradeAppRequired 应写入 `item["upgradeAppRequired"]` 的值。
 * @property missingCapabilities 应写入 `item["missingCapabilities"]` 的值。
 * @property compatibilityReason 应写入 `item["compatibilityReason"]` 的值（可空）。
 * @property minAppVersionWriteBack 非空时把规范化后的值写回 `item["minAppVersion"]`；`null` 时**不要**
 *   覆盖（上游 `if let Some(clean_min)` 语义：不可识别的旧声明原样保留，仅不再参与判定）。
 * @property error 应写入 `item["error"]` 的最终值。
 * @property reason 应写入 `item["reason"]` 的最终值（可空）。
 */
data class PhcHealedCatalogCompat(
    val compatibility: PhcHostCompatibility,
    val hostCompatible: Boolean,
    val upgradeAppRequired: Boolean,
    val missingCapabilities: List<String>,
    val compatibilityReason: String?,
    val minAppVersionWriteBack: String?,
    val error: Boolean,
    val reason: String?,
)

/**
 * 上游 `plugin_host/catalog.rs:142-191` `apply_host_compatibility_for_version`：主程序升级后对
 * 旧缓存快照做实时兼容性纠偏（称为 stale-cache heal）。
 *
 * 1. 用 `currentVersion` + [cached] 重新 [phcEvaluateHostCompatibilityForVersion]（与生成目录条目时同一
 *    口径，含 `protocol > 0` 过滤、按类别分派）；写入 `hostCompatible` / `upgradeAppRequired` /
 *    `missingCapabilities` / `compatibilityReason`，并在规范化值非空时把 `minAppVersion` 写成剥 `v`
 *    后的文本；
 * 2. 旧缓存纠偏：仅当 `error == true` 且旧 `reason` 命中 [phcErrorReasonLooksLikeAppUpgrade] 或旧前缀
 *    （`插件要求协议 ` / `采集插件要求协议 ` / `插件要求沙箱接口 ` / `采集插件要求沙箱接口 `）时，
 *    把 `error` 置 `false`，并把 `reason` 改为「兼容则 `null`，不兼容则 `compatibilityReason`」。
 *    即：主程序升级后同一插件若已兼容，错误消失；若仍不兼容（例如声明了更高 ABI/能力），仍不报
 *    error，但展示新的兼容性原因。其他 error（下载/解析/签名类）保持原样；
 * 3. 与上游一致：不清除、不重选 `latestIncompatibleVersion`（注释：主程序升级后由下次刷新重新选举）；
 *    分类、旧 `error`、旧 `reason` 等其它字段由接线层原样保留。
 */
fun phcApplyHostCompatibilityForVersion(
    currentVersion: String,
    cached: PhcCachedCatalogCompat,
    providerSpec: PhcHostSpec = PhcHostSpec.UPSTREAM_PROVIDER,
    collectorSpec: PhcHostSpec = PhcHostSpec.UPSTREAM_COLLECTOR,
): PhcHealedCatalogCompat {
    val compat = phcEvaluateHostCompatibilityForVersion(
        currentVersion = currentVersion,
        category = cached.category,
        protocolVersion = cached.protocolVersion,
        abi = cached.abi,
        requires = cached.requires,
        minAppVersion = cached.minAppVersion,
        providerSpec = providerSpec,
        collectorSpec = collectorSpec,
    )
    var healedError = cached.error
    var healedReason = cached.reason
    if (cached.error) {
        val oldReason = cached.reason ?: ""
        if (phcErrorReasonLooksLikeAppUpgrade(oldReason)) {
            healedError = false
            healedReason = if (compat.compatible) null else compat.reason
        }
    }
    return PhcHealedCatalogCompat(
        compatibility = compat,
        hostCompatible = compat.compatible,
        upgradeAppRequired = compat.upgradeAppRequired,
        missingCapabilities = compat.missingCapabilities,
        compatibilityReason = compat.reason,
        minAppVersionWriteBack = compat.minAppVersion,
        error = healedError,
        reason = healedReason,
    )
}
