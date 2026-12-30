package dev.agent2api.provider.wasm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 上游 v3.7.7「主程序最低版本 / 宿主兼容性」语义回归测试（JUnit4，纯 JVM，不依赖 Android）。
 *
 * 覆盖 `PluginHostCompat.kt` 的公开 API，并将每一条上游文案逐字固定为期望值。
 */

// ─── 测试辅助（全部 phc 前缀，避免与生产代码或其它测试文件冲突） ─────────────────────

private fun phcTestMinAppMessage(current: String, min: String): String =
    "当前软件版本（v$current）过低，该插件需要主程序 v$min 及以上版本，请先升级主程序"

private fun phcTestProviderProtocolHigh(required: Long, supported: Long = 1L): String =
    "当前软件版本过低，该插件要求协议版本 $required（当前支持 $supported），请先升级主程序"

private fun phcTestProviderProtocolLow(required: Long, supported: Long = 1L): String =
    "当前插件版本过旧，要求协议版本 $required（当前支持 $supported），请更新插件到最新版本"

private fun phcTestProviderAbiHigh(required: Long, supported: Long = 1L): String =
    "当前软件版本过低，该插件需要 Wasm 接口 $required（当前支持 $supported），请先升级主程序"

private fun phcTestProviderAbiLow(required: Long, supported: Long = 1L): String =
    "当前插件版本过旧，需要 Wasm 接口 $required（当前支持 $supported），请更新插件到最新版本"

private fun phcTestProviderMissing(joined: String): String =
    "当前软件版本过低，不支持该插件所需能力（$joined），请先升级主程序"

private fun phcTestProviderRetired(joined: String): String =
    "当前插件版本过旧，所依赖的旧能力（$joined）已下线，请更新插件到最新版本"

private fun phcTestCollectorProtocolHigh(required: Long, supported: Long = 1L): String =
    "当前软件版本过低，该采集插件要求协议版本 $required（当前支持 $supported），请先升级主程序"

private fun phcTestCollectorProtocolLow(required: Long, supported: Long = 1L): String =
    "当前采集插件版本过旧，要求协议版本 $required（当前支持 $supported），请更新插件到最新版本"

private fun phcTestCollectorAbiHigh(required: Long, supported: Long = 1L): String =
    "当前软件版本过低，该采集插件需要 ABI $required（当前支持 $supported），请先升级主程序"

private fun phcTestCollectorAbiLow(required: Long, supported: Long = 1L): String =
    "当前采集插件版本过旧，需要 ABI $required（当前支持 $supported），请更新插件到最新版本"

private fun phcTestCollectorMissing(joined: String): String =
    "当前软件版本过低，不支持该采集插件所需能力（$joined），请先升级主程序"

private fun phcTestCollectorDisallowed(capability: String): String =
    "本机采集插件不允许申请能力「$capability」（采集插件严格断网、仅支持受控只读能力）"

private fun phcTestUpdateInput(
    packVersion: String = "1.0.0",
    supported: Boolean = true,
    entryPresent: Boolean = true,
    latestVersion: String? = "1.1.0",
    hasTargetPlatform: Boolean = true,
    catalogChecked: Boolean = true,
    catalogStale: Boolean = false,
    entryError: Boolean = false,
    entryReason: String? = null,
    catalogReason: String? = null,
    compat: PhcCatalogCompatFields = PhcCatalogCompatFields.EMPTY,
): PhcUpdateInput = PhcUpdateInput(
    packVersion = packVersion,
    supported = supported,
    entryPresent = entryPresent,
    latestVersion = latestVersion,
    hasTargetPlatform = hasTargetPlatform,
    catalogChecked = catalogChecked,
    catalogStale = catalogStale,
    entryError = entryError,
    entryReason = entryReason,
    catalogReason = catalogReason,
    compat = compat,
)

// ─── 版本比较（update/version.rs） ────────────────────────────────────────────────

class PluginHostCompatTest {

    // ── compare_versions：核心三段 ──

    @Test
    fun compareVersionsCoreOrdering() {
        assertEquals(1, phcCompareVersions("3.1.0", "3.0.9"))
        assertEquals(-1, phcCompareVersions("3.0.9", "3.1.0"))
        assertEquals(1, phcCompareVersions("2.10.0", "2.9.99"))
        assertEquals(1, phcCompareVersions("4.0.0", "3.99.99"))
        assertEquals(-1, phcCompareVersions("0.9.9", "1.0.0"))
        assertEquals(0, phcCompareVersions("3.1.0", "3.1.0"))
        assertEquals(1, phcCompareVersions("3.7.8", "3.7.7"))
        assertEquals(-1, phcCompareVersions("3.7.6", "3.7.7"))
    }

    @Test
    fun compareVersionsAcceptsSingleVPrefixAndWhitespace() {
        assertEquals(0, phcCompareVersions("v3.7.7", "3.7.7"))
        assertEquals(0, phcCompareVersions("3.7.7", "V3.7.7"))
        assertEquals(0, phcCompareVersions(" V3.7.7 ", "v3.7.7"))
        assertEquals(1, phcCompareVersions("v3.8.0", "3.7.9"))
        // 双 v 前缀：只剥一层，剩余部分无法解析 → null（不是 0）
        assertNull(phcCompareVersions("vv3.7.7", "v3.7.7"))
        assertNull(phcCompareVersions("vv3.7.7", "vv3.7.7"))
    }

    @Test
    fun compareVersionsTrimsRustUnicodeWhitespace() {
        assertEquals(0, phcCompareVersions("\u00A03.7.7\u00A0", "3.7.7"))
        assertEquals(0, phcCompareVersions("\u30003.7.7\u3000", "3.7.7"))
        assertEquals(0, phcCompareVersions("\t3.7.7\n", "3.7.7"))
        assertEquals(0, phcCompareVersions("\u20073.7.7\u202F", "3.7.7"))
        // 版本号中间夹空白不是合法版本
        assertNull(phcCompareVersions("3. 7.7", "3.7.7"))
    }

    @Test
    fun compareVersionsLeadingZerosAreNumeric() {
        assertEquals(0, phcCompareVersions("03.07.07", "3.7.7"))
        assertEquals(1, phcCompareVersions("3.7.010", "3.7.9"))
    }

    // ── compare_versions：预发布段（semver 标识符口径） ──

    @Test
    fun compareVersionsPrereleaseIsLowerThanRelease() {
        assertEquals(-1, phcCompareVersions("3.1.0-beta.1", "3.1.0"))
        assertEquals(1, phcCompareVersions("3.1.0", "3.1.0-beta.1"))
        assertEquals(-1, phcCompareVersions("3.7.7-rc.1", "v3.7.7"))
        assertEquals(0, phcCompareVersions("3.1.0-beta.1", "3.1.0-beta.1"))
    }

    @Test
    fun compareVersionsPrereleaseNumericIdentifiersUseNumericOrder() {
        assertEquals(1, phcCompareVersions("3.1.0-beta.2", "3.1.0-beta.1"))
        assertEquals(-1, phcCompareVersions("3.1.0-beta.1", "3.1.0-beta.2"))
        assertEquals(1, phcCompareVersions("3.1.0-beta.10", "3.1.0-beta.2"))
        assertEquals(-1, phcCompareVersions("3.1.0-beta.2", "3.1.0-beta.10"))
        assertEquals(1, phcCompareVersions("3.8.0-beta.10", "3.8.0-beta.2"))
        assertEquals(-1, phcCompareVersions("3.1.0-2", "3.1.0-10"))
    }

    @Test
    fun compareVersionsPrereleaseNumericIsLowerThanNonNumeric() {
        assertEquals(-1, phcCompareVersions("3.1.0-alpha.1", "3.1.0-alpha.beta"))
        assertEquals(1, phcCompareVersions("3.1.0-alpha.beta", "3.1.0-alpha.1"))
        assertEquals(-1, phcCompareVersions("3.1.0-1", "3.1.0-a"))
        assertEquals(1, phcCompareVersions("3.1.0-a", "3.1.0-1"))
    }

    @Test
    fun compareVersionsPrereleaseFewerIdentifiersIsLower() {
        assertEquals(-1, phcCompareVersions("3.1.0-alpha", "3.1.0-alpha.1"))
        assertEquals(1, phcCompareVersions("3.1.0-alpha.1", "3.1.0-alpha"))
        assertEquals(-1, phcCompareVersions("3.1.0-beta", "3.1.0-beta.1"))
        assertEquals(1, phcCompareVersions("3.1.0-beta.1", "3.1.0-beta"))
    }

    @Test
    fun compareVersionsPrereleaseNonNumericUsesAsciiOrder() {
        assertEquals(1, phcCompareVersions("3.1.0-rc.1", "3.1.0-beta.2"))
        assertEquals(-1, phcCompareVersions("3.1.0-alpha.1", "3.1.0-beta.1"))
        assertEquals(-1, phcCompareVersions("3.1.0-beta.x", "3.1.0-beta.y"))
        assertEquals(1, phcCompareVersions("3.1.0-beta.y", "3.1.0-beta.x"))
        // 前缀相同但更长的一侧更大（"beta" > "bet"）
        assertEquals(1, phcCompareVersions("3.1.0-beta", "3.1.0-bet"))
    }

    @Test
    fun compareVersionsPrereleaseLeadingZerosInNumericIdentifierAreEqual() {
        assertEquals(0, phcCompareVersions("3.1.0-beta.01", "3.1.0-beta.1"))
        assertEquals(0, phcCompareVersions("3.1.0-01", "3.1.0-1"))
        // 数值相等但文本不同 → 0（不按字符串再比）
        assertEquals(0, phcCompareVersions("3.1.0-1", "3.1.0-001"))
    }

    @Test
    fun compareVersionsPlusSignTruncatesBeforeDashCheck() {
        // 与上游 split_version 一致：先在首个 '+' 处截断，再判断 '-' 预发布段。
        // 因此 "3.1.0-+5" 的余缀 "-+5" 截成 "-"，剥掉 '-' 后为空 → 没有预发布段（正式版）。
        assertEquals(1, phcCompareVersions("3.1.0-+5", "3.1.0-5"))
        assertEquals(1, phcCompareVersions("3.1.0-+5", "3.1.0-a"))
        assertEquals(1, phcCompareVersions("3.1.0-+5", "3.1.0-999"))
        assertEquals(0, phcCompareVersions("3.1.0-+5", "3.1.0"))
        assertEquals(-1, phcCompareVersions("3.1.0-+5", "3.1.1"))
    }

    @Test
    fun compareVersionsPrereleaseOverflowIdentifierIsNonNumeric() {
        // 溢出 u64 的纯数字标识符按「非数字」处理 → 数字一侧更小
        assertEquals(1, phcCompareVersions("3.1.0-18446744073709551616", "3.1.0-18446744073709551615"))
        assertEquals(-1, phcCompareVersions("3.1.0-18446744073709551616", "3.1.0-zzz"))
        assertEquals(0, phcCompareVersions("3.1.0-18446744073709551616", "3.1.0-18446744073709551616"))
    }

    @Test
    fun compareVersionsPrereleaseUsesUtf8ByteOrderNotUtf16() {
        // U+10000：UTF-8 F0 90 80 80；U+E000：UTF-8 EE 80 80。UTF-8 下 U+10000 更大；
        // 若误用 UTF-16 码元比较（D800 < E000）会得到相反结果。
        val astral = "1.0.0-\uD800\uDC00"
        val bmpPrivate = "1.0.0-\uE000"
        assertEquals(1, phcCompareVersions(astral, bmpPrivate))
        assertEquals(-1, phcCompareVersions(bmpPrivate, astral))
        // UTF-8 字节序与码点序一致："\uFF41" (EF BD 81) > "\uE000" (EE 80 80)
        assertEquals(1, phcCompareVersions("1.0.0-\uFF41", "1.0.0-\uE000"))
    }

    @Test
    fun compareVersionsBuildMetadataIsIgnored() {
        assertEquals(0, phcCompareVersions("3.7.7+build.5", "3.7.7"))
        assertEquals(0, phcCompareVersions("3.7.7+build.5", "3.7.7+other"))
        assertEquals(0, phcCompareVersions("3.7.7-beta.1+build", "3.7.7-beta.1"))
        assertEquals(1, phcCompareVersions("3.7.7-beta.2+build", "3.7.7-beta.1+other"))
        // '+' 在 '-' 之前出现 → 余缀非 '-' 开头，无预发布段
        assertEquals(0, phcCompareVersions("3.7.7+build-x", "3.7.7"))
    }

    @Test
    fun compareVersionsCoreDominatesPrerelease() {
        assertEquals(-1, phcCompareVersions("3.7.6", "3.7.7-beta.1"))
        assertEquals(1, phcCompareVersions("3.7.7-beta.1", "3.7.6"))
        assertEquals(1, phcCompareVersions("3.8.0-alpha.1", "3.7.9"))
        assertEquals(-1, phcCompareVersions("3.7.9", "3.8.0-alpha.1"))
    }

    @Test
    fun compareVersionsSuffixAfterCoreIsIgnoredUnlessDash() {
        assertEquals(0, phcCompareVersions("3.1.0.1", "3.1.0"))
        assertEquals(0, phcCompareVersions("3.1.0beta", "3.1.0"))
        assertEquals(0, phcCompareVersions("3.1.0_beta", "3.1.0"))
        assertEquals(0, phcCompareVersions("3.1.0-", "3.1.0"))
        assertEquals(0, phcCompareVersions("3.1.0-+build", "3.1.0"))
        assertEquals(0, phcCompareVersions("3.1.0-+build", "3.1.0+meta"))
        // 以 '-' 开头的余缀整体作为预发布段，可含多个点
        assertEquals(1, phcCompareVersions("3.1.0-beta.1.2", "3.1.0-beta.1"))
        assertEquals(0, phcCompareVersions("3.1.0-beta.1.2", "3.1.0-beta.1.2"))
        assertEquals(-1, phcCompareVersions("3.1.0-beta.1.2", "3.1.0-beta.2"))
    }

    @Test
    fun compareVersionsMalformedInputsReturnNull() {
        assertNull(phcCompareVersions("", "1.0.0"))
        assertNull(phcCompareVersions("1.0.0", ""))
        assertNull(phcCompareVersions("abc", "1.0.0"))
        assertNull(phcCompareVersions("1.0.0", "abc"))
        assertNull(phcCompareVersions("3.1", "3.1.0"))
        assertNull(phcCompareVersions("3.1.0", "3"))
        assertNull(phcCompareVersions("v", "3.1.0"))
        assertNull(phcCompareVersions("V", "V"))
        assertNull(phcCompareVersions("1..2", "1.0.0"))
        assertNull(phcCompareVersions("1.2.x", "1.2.0"))
        // 尾随 "-" 后被剥空：不构成预发布段，仍可解析
        assertEquals(0, phcCompareVersions("1.2.3-", "1.2.3"))
        // 第 4 段被当作核心之后的多余字符，不是 "-" 开头 → 忽略，仍解析为 3.1.0
        assertEquals(0, phcCompareVersions("3.1.0", "3.1.0.1"))
        assertNull(phcCompareVersions("-1.0.0", "1.0.0"))
        assertNull(phcCompareVersions("3.1.0", "-3.1.0"))
        // "3.1.0 extra" 的多余 " extra" 不以 "-" 开头 → 忽略 → 与 3.1.0 相等
        assertEquals(0, phcCompareVersions("3.1.0", " 3.1.0 extra"))
    }

    @Test
    fun compareVersionsU64Boundaries() {
        assertEquals(0, phcCompareVersions("18446744073709551615.0.0", "18446744073709551615.0.0"))
        assertEquals(1, phcCompareVersions("18446744073709551615.0.0", "18446744073709551614.0.0"))
        assertEquals(-1, phcCompareVersions("0.0.0", "18446744073709551615.0.0"))
        assertNull(phcCompareVersions("18446744073709551616.0.0", "1.0.0"))
        assertNull(phcCompareVersions("1.0.0", "1.0.18446744073709551616"))
    }

    // ── is_prerelease_version ──

    @Test
    fun isPrereleaseVersionTrueCases() {
        assertTrue(phcIsPrereleaseVersion("3.1.0-beta.1"))
        assertTrue(phcIsPrereleaseVersion("3.7.7-rc.1"))
        assertTrue(phcIsPrereleaseVersion("v3.7.7-beta"))
        assertTrue(phcIsPrereleaseVersion("3.7.7-beta+build"))
        assertTrue(phcIsPrereleaseVersion(" 3.7.7-beta.1 "))
        assertTrue(phcIsPrereleaseVersion("3.7.7-_1"))
        // 仅要求 "-" 后非空，不限制字符集
        assertTrue(phcIsPrereleaseVersion("3.1.0-_"))
    }

    @Test
    fun isPrereleaseVersionFalseCases() {
        assertFalse(phcIsPrereleaseVersion("3.1.0"))
        assertFalse(phcIsPrereleaseVersion("v3.1.0"))
        assertFalse(phcIsPrereleaseVersion("3.1.0+build"))
        assertFalse(phcIsPrereleaseVersion("3.1.0-"))
        assertFalse(phcIsPrereleaseVersion("3.1.0-+build"))
        assertFalse(phcIsPrereleaseVersion("3.1.0_beta"))
        assertFalse(phcIsPrereleaseVersion("3.1.0.1"))
        assertFalse(phcIsPrereleaseVersion("abc"))
        assertFalse(phcIsPrereleaseVersion(""))
    }

    // ── normalize_min_app_version ──

    @Test
    fun normalizeMinAppVersionNullAndBlank() {
        assertNull(phcNormalizeMinAppVersion(null))
        assertNull(phcNormalizeMinAppVersion(""))
        assertNull(phcNormalizeMinAppVersion("   "))
        assertNull(phcNormalizeMinAppVersion("\u00A0\t\n"))
    }

    @Test
    fun normalizeMinAppVersionStripsSinglePrefixAndWhitespace() {
        assertEquals("3.1.0", phcNormalizeMinAppVersion("v3.1.0"))
        assertEquals("3.1.0", phcNormalizeMinAppVersion("V3.1.0"))
        assertEquals("3.1.0", phcNormalizeMinAppVersion("  v3.1.0  "))
        assertEquals("3.1.0", phcNormalizeMinAppVersion("\u00A0v3.1.0\u00A0"))
        assertEquals("3.1.0", phcNormalizeMinAppVersion("3.1.0"))
        // vv3.1.0：只剥一层，返回可解析的 "v3.1.0"（compare_versions 内再剥一层）
        assertEquals("v3.1.0", phcNormalizeMinAppVersion("vv3.1.0"))
    }

    @Test
    fun normalizeMinAppVersionRejectsUnparseable() {
        assertNull(phcNormalizeMinAppVersion("abc"))
        assertNull(phcNormalizeMinAppVersion("3.1"))
        assertNull(phcNormalizeMinAppVersion("v"))
        assertNull(phcNormalizeMinAppVersion("1..2"))
        assertNull(phcNormalizeMinAppVersion("1.2.x"))
        assertNull(phcNormalizeMinAppVersion("18446744073709551616.0.0"))
    }

    @Test
    fun normalizeMinAppVersionKeepsPrereleaseBuildAndTrailingSuffix() {
        assertEquals("3.1.0-beta.1", phcNormalizeMinAppVersion("v3.1.0-beta.1"))
        assertEquals("3.1.0+build", phcNormalizeMinAppVersion("3.1.0+build"))
        assertEquals("3.1.0-beta.1+build", phcNormalizeMinAppVersion(" 3.1.0-beta.1+build "))
        // 与上游一致：可解析即返回原文（剥 v 后），不规范化数字格式
        assertEquals("3.1.0.1", phcNormalizeMinAppVersion("3.1.0.1"))
        assertEquals("03.1.0", phcNormalizeMinAppVersion("03.1.0"))
        assertEquals("3.1.0-", phcNormalizeMinAppVersion("3.1.0-"))
    }

    // ── check_min_app_version_for ──

    @Test
    fun minAppCheckOkWhenMinimumMissingOrUnparseable() {
        assertEquals(PhcMinAppVersionCheck.Ok(null), phcCheckMinAppVersionFor("3.7.7", null))
        assertEquals(PhcMinAppVersionCheck.Ok(null), phcCheckMinAppVersionFor("3.7.7", ""))
        assertEquals(PhcMinAppVersionCheck.Ok(null), phcCheckMinAppVersionFor("3.7.7", "   "))
        assertEquals(PhcMinAppVersionCheck.Ok(null), phcCheckMinAppVersionFor("3.7.7", "abc"))
        assertEquals(PhcMinAppVersionCheck.Ok(null), phcCheckMinAppVersionFor("3.7.7", "3.7"))
        // 当前版本极低也不影响：不可识别的最低版本 = 未声明
        assertEquals(PhcMinAppVersionCheck.Ok(null), phcCheckMinAppVersionFor("0.0.1", "not-a-version"))
    }

    @Test
    fun minAppCheckOkWhenCurrentSatisfies() {
        assertEquals(PhcMinAppVersionCheck.Ok("3.7.7"), phcCheckMinAppVersionFor("3.7.7", "3.7.7"))
        assertEquals(PhcMinAppVersionCheck.Ok("3.7.7"), phcCheckMinAppVersionFor("3.7.7", "v3.7.7"))
        assertEquals(PhcMinAppVersionCheck.Ok("3.7.7"), phcCheckMinAppVersionFor("v3.7.7", "3.7.7"))
        assertEquals(PhcMinAppVersionCheck.Ok("3.7.0"), phcCheckMinAppVersionFor("3.7.7", "3.7.0"))
        assertEquals(PhcMinAppVersionCheck.Ok("3.7.0"), phcCheckMinAppVersionFor(" V3.7.7 ", " V3.7.0 "))
        // 预发布：正式版高于同核心的预发布版；beta.10 > beta.2
        assertEquals(PhcMinAppVersionCheck.Ok("3.8.0-beta.1"), phcCheckMinAppVersionFor("3.8.0", "3.8.0-beta.1"))
        assertEquals(PhcMinAppVersionCheck.Ok("3.8.0-beta.2"), phcCheckMinAppVersionFor("3.8.0-beta.10", "3.8.0-beta.2"))
        // 构建元数据被忽略
        assertEquals(PhcMinAppVersionCheck.Ok("3.7.7"), phcCheckMinAppVersionFor("3.7.7+abc", "3.7.7"))
    }

    @Test
    fun minAppCheckErrMessageVerbatim() {
        assertEquals(
            PhcMinAppVersionCheck.Err(
                "当前软件版本（v3.7.7）过低，该插件需要主程序 v3.8.0 及以上版本，请先升级主程序",
            ),
            phcCheckMinAppVersionFor("3.7.7", "3.8.0"),
        )
        assertEquals(
            PhcMinAppVersionCheck.Err(phcTestMinAppMessage("3.7.7", "3.8.0")),
            phcCheckMinAppVersionFor("  V3.7.7 ", "  v3.8.0 "),
        )
        assertEquals(
            PhcMinAppVersionCheck.Err(phcTestMinAppMessage("3.7.7", "4.0.0")),
            phcCheckMinAppVersionFor("3.7.7", "4.0.0"),
        )
        assertEquals(
            PhcMinAppVersionCheck.Err(phcTestMinAppMessage("3.7.7", "3.7.8")),
            phcCheckMinAppVersionFor("3.7.7", "3.7.8"),
        )
    }

    @Test
    fun minAppCheckErrForPrereleaseMinimum() {
        // 当前是正式版 3.7.7，最低要求 3.8.0-beta.1 → 3.7.7 < 3.8.0-beta.1 → 失败
        assertEquals(
            PhcMinAppVersionCheck.Err(phcTestMinAppMessage("3.7.7", "3.8.0-beta.1")),
            phcCheckMinAppVersionFor("3.7.7", "3.8.0-beta.1"),
        )
        // 当前是预发布 beta.1，最低要求正式版 3.8.0 → beta < release → 失败
        assertEquals(
            PhcMinAppVersionCheck.Err(phcTestMinAppMessage("3.8.0-beta.1", "3.8.0")),
            phcCheckMinAppVersionFor("3.8.0-beta.1", "3.8.0"),
        )
        // 当前是预发布 beta.1，最低要求 beta.2 → 失败
        assertEquals(
            PhcMinAppVersionCheck.Err(phcTestMinAppMessage("3.8.0-beta.1", "3.8.0-beta.2")),
            phcCheckMinAppVersionFor("3.8.0-beta.1", "3.8.0-beta.2"),
        )
    }

    @Test
    fun minAppCheckCurrentUnparseablePasses() {
        // 与上游一致：compare_versions 返回 None（!= Some(-1)）→ 通过，并带上规范化最低版本
        assertEquals(PhcMinAppVersionCheck.Ok("3.8.0"), phcCheckMinAppVersionFor("abc", "3.8.0"))
        assertEquals(PhcMinAppVersionCheck.Ok("3.8.0"), phcCheckMinAppVersionFor("", "3.8.0"))
        assertEquals(PhcMinAppVersionCheck.Ok("3.8.0"), phcCheckMinAppVersionFor("3.7", "3.8.0"))
        // 当前版本同样只剥一层 v：cleanCur = "v3.7.7"，compare_versions 内层再剥 → 3.7.7 < 3.8.0 → 失败；
        // 文案里的当前版本是 cleanCur 又拼了一个 "v"（v + v3.7.7 = vv3.7.7）
        assertEquals(
            PhcMinAppVersionCheck.Err(phcTestMinAppMessage("v3.7.7", "3.8.0")),
            phcCheckMinAppVersionFor("vv3.7.7", "3.8.0"),
        )
        assertEquals(PhcMinAppVersionCheck.Ok("3.8.0"), phcCheckMinAppVersionFor("abc", "v3.8.0"))
    }

    @Test
    fun minAppCheckDoublePrefixedMinimumIsKeptAsCleanText() {
        // "vv3.1.0" → clean "v3.1.0"；compare("3.7.7", "v3.1.0") 内层再剥 v → 3.1.0 → 通过
        assertEquals(PhcMinAppVersionCheck.Ok("v3.1.0"), phcCheckMinAppVersionFor("3.7.7", "vv3.1.0"))
        // 但 "vv3.8.0"（clean "v3.8.0"）仍按 3.8.0 判定失败，文案里的最低版本是 clean 文本
        assertEquals(
            PhcMinAppVersionCheck.Err(phcTestMinAppMessage("3.7.7", "v3.8.0")),
            phcCheckMinAppVersionFor("3.7.7", "vv3.8.0"),
        )
    }

    // ── provider：check_host_compatibility_for_version ──

    @Test
    fun providerOkBasic() {
        val result = phcCheckHostCompatibilityForVersion(
            currentVersion = "3.7.7",
            protocolVersion = 1L,
            abi = 1L,
            requires = listOf("http.v1", "accounts.cas.v1", "settings.v1"),
            minAppVersion = "3.7.0",
        )
        assertEquals(PhcHostCompatibility(true, false, emptyList(), "3.7.0", null), result)
        assertTrue(result.compatible)
    }

    @Test
    fun providerOkAcceptsAllUpstreamCapabilities() {
        val result = phcCheckHostCompatibilityForVersion(
            currentVersion = "3.7.7",
            protocolVersion = 1L,
            abi = 1L,
            requires = phcUpstreamProviderCapabilities,
            minAppVersion = "v3.7.7",
        )
        assertTrue(result.compatible)
        assertFalse(result.upgradeAppRequired)
        assertTrue(result.missingCapabilities.isEmpty())
        assertEquals("3.7.7", result.minAppVersion)
        assertNull(result.reason)
    }

    @Test
    fun providerOkWhenProtocolAbiAndMinimumAbsent() {
        assertEquals(
            PhcHostCompatibility(true, false, emptyList(), null, null),
            phcCheckHostCompatibilityForVersion("3.7.7", null, null, emptyList(), null),
        )
        assertEquals(
            PhcHostCompatibility(true, false, emptyList(), null, null),
            phcCheckHostCompatibilityForVersion("3.7.7", null, null, emptyList(), "garbage"),
        )
        // 空能力表 + 最小版本合法
        assertEquals(
            PhcHostCompatibility(true, false, emptyList(), "3.7.0", null),
            phcCheckHostCompatibilityForVersion("3.7.7", 1L, 1L, emptyList(), " 3.7.0 "),
        )
    }

    @Test
    fun providerCapabilityListAtLimitIsAccepted() {
        val requires = List(PHC_MAX_REQUIRES_ENTRIES) { "http.v1" } + listOf("settings.v1")
        // 257 项超限；256 项通过（重复项不占额外去重空间，但条目数按原表长度）
        val tooMany = phcCheckHostCompatibilityForVersion("3.7.7", 1L, 1L, requires, null)
        assertFalse(tooMany.compatible)
        assertFalse(tooMany.upgradeAppRequired)
        assertEquals("Wasm 能力声明过多", tooMany.reason)
        assertTrue(tooMany.missingCapabilities.isEmpty())

        val atLimit = phcCheckHostCompatibilityForVersion(
            "3.7.7", 1L, 1L, List(PHC_MAX_REQUIRES_ENTRIES) { "http.v1" }, null,
        )
        assertTrue(atLimit.compatible)
    }

    @Test
    fun providerProtocolHigherRequiresAppUpgrade() {
        val result = phcCheckHostCompatibilityForVersion("3.7.7", 2L, 1L, listOf("http.v1"), "3.7.0")
        assertEquals(
            PhcHostCompatibility(
                compatible = false,
                upgradeAppRequired = true,
                missingCapabilities = emptyList(),
                minAppVersion = "3.7.0",
                reason = "当前软件版本过低，该插件要求协议版本 2（当前支持 1），请先升级主程序",
            ),
            result,
        )
    }

    @Test
    fun providerProtocolLowerRequiresPluginUpdate() {
        val result = phcCheckHostCompatibilityForVersion("3.7.7", 0L, 1L, listOf("http.v1"), null)
        assertEquals(
            PhcHostCompatibility(
                compatible = false,
                upgradeAppRequired = false,
                missingCapabilities = emptyList(),
                minAppVersion = null,
                reason = "当前插件版本过旧，要求协议版本 0（当前支持 1），请更新插件到最新版本",
            ),
            result,
        )
    }

    @Test
    fun providerMinAppFailureRequiresAppUpgrade() {
        val result = phcCheckHostCompatibilityForVersion(
            currentVersion = "3.7.7",
            protocolVersion = 1L,
            abi = 1L,
            requires = listOf("http.v1"),
            minAppVersion = "3.8.0",
        )
        assertEquals(
            PhcHostCompatibility(
                compatible = false,
                upgradeAppRequired = true,
                missingCapabilities = emptyList(),
                minAppVersion = "3.8.0",
                reason = "当前软件版本（v3.7.7）过低，该插件需要主程序 v3.8.0 及以上版本，请先升级主程序",
            ),
            result,
        )
    }

    @Test
    fun providerMinAppFailureWithVPrefixedMinimum() {
        val result = phcCheckHostCompatibilityForVersion("3.7.7", 1L, 1L, emptyList(), "v3.8.0-beta.1")
        assertFalse(result.compatible)
        assertTrue(result.upgradeAppRequired)
        assertEquals("3.8.0-beta.1", result.minAppVersion)
        assertEquals(
            "当前软件版本（v3.7.7）过低，该插件需要主程序 v3.8.0-beta.1 及以上版本，请先升级主程序",
            result.reason,
        )
        assertTrue(result.missingCapabilities.isEmpty())
    }

    @Test
    fun providerProtocolHigherBeatsMinAppFailure() {
        val result = phcCheckHostCompatibilityForVersion("3.7.7", 2L, 9L, listOf("future.cap.v1"), "9.9.9")
        assertFalse(result.compatible)
        assertTrue(result.upgradeAppRequired)
        assertEquals(phcTestProviderProtocolHigh(2), result.reason)
        // 失败发生在最小版本判断之前，但规范化后的 min 仍随结果带回
        assertEquals("9.9.9", result.minAppVersion)
        assertTrue(result.missingCapabilities.isEmpty())
    }

    @Test
    fun providerMinAppBeatsAbiAndCapabilityChecks() {
        val result = phcCheckHostCompatibilityForVersion("3.7.7", 1L, 9L, listOf("future.cap.v1"), "v3.8.0")
        assertFalse(result.compatible)
        assertTrue(result.upgradeAppRequired)
        assertEquals(phcTestMinAppMessage("3.7.7", "3.8.0"), result.reason)
        assertEquals("3.8.0", result.minAppVersion)
        assertTrue(result.missingCapabilities.isEmpty())
    }

    @Test
    fun providerAbiHigherRequiresAppUpgrade() {
        val result = phcCheckHostCompatibilityForVersion("3.7.7", 1L, 2L, listOf("http.v1"), "3.7.0")
        assertEquals(
            PhcHostCompatibility(
                compatible = false,
                upgradeAppRequired = true,
                missingCapabilities = emptyList(),
                minAppVersion = "3.7.0",
                reason = "当前软件版本过低，该插件需要 Wasm 接口 2（当前支持 1），请先升级主程序",
            ),
            result,
        )
    }

    @Test
    fun providerAbiLowerRequiresPluginUpdate() {
        val result = phcCheckHostCompatibilityForVersion("3.7.7", 1L, 0L, listOf("http.v1"), null)
        assertEquals(
            PhcHostCompatibility(
                compatible = false,
                upgradeAppRequired = false,
                missingCapabilities = emptyList(),
                minAppVersion = null,
                reason = "当前插件版本过旧，需要 Wasm 接口 0（当前支持 1），请更新插件到最新版本",
            ),
            result,
        )
    }

    @Test
    fun providerCapabilityChecksAndAbiOrdering() {
        val result = phcCheckHostCompatibilityForVersion("3.7.7", 1L, 1L, listOf("future.cap.v1", "native.helpers.v2"), "3.7.0")
        assertFalse(result.compatible)
        assertTrue(result.upgradeAppRequired)
        assertEquals(phcTestProviderMissing("future.cap.v1、native.helpers.v2"), result.reason)
        assertEquals(listOf("future.cap.v1", "native.helpers.v2"), result.missingCapabilities)

        val abiResult = phcCheckHostCompatibilityForVersion("3.7.7", 1L, 2L, listOf("future.cap.v1"), "3.7.0")
        assertEquals(phcTestProviderAbiHigh(2), abiResult.reason)
        assertTrue(abiResult.missingCapabilities.isEmpty())
    }

    @Test
    fun providerUnknownCapabilitiesRequireAppUpgrade() {
        val requires = listOf("http.v1", "future.cap.v1", "another.cap.v2", "future.cap.v1", "future.cap.v1")
        val result = phcCheckHostCompatibilityForVersion("3.7.7", 1L, 1L, requires, "3.7.0")
        assertEquals(
            PhcHostCompatibility(
                compatible = false,
                upgradeAppRequired = true,
                missingCapabilities = listOf("future.cap.v1", "another.cap.v2"),
                minAppVersion = "3.7.0",
                reason = "当前软件版本过低，不支持该插件所需能力（future.cap.v1、another.cap.v2），请先升级主程序",
            ),
            result,
        )
    }

    @Test
    fun providerMissingCapabilitiesBeatRetiredCapabilities() {
        val requires = listOf(
            "credentials.legacy-import.v1",
            "future.cap.v1",
            "credential.codearts-refresh.v1",
            "future.cap.v1",
        )
        val result = phcCheckHostCompatibilityForVersion("3.7.7", 1L, 1L, requires, null)
        assertFalse(result.compatible)
        assertTrue(result.upgradeAppRequired)
        // 命中 missing 即返回，retired 不进入 missing 列表，也不出现在文案里
        assertEquals(listOf("future.cap.v1"), result.missingCapabilities)
        assertEquals(phcTestProviderMissing("future.cap.v1"), result.reason)
    }

    @Test
    fun providerRetiredCapabilitiesRequirePluginUpdate() {
        val requires = listOf(
            "http.v1",
            "credentials.legacy-import.v1",
            "credential.codearts-refresh.v1",
            "credentials.legacy-import.v1",
        )
        val result = phcCheckHostCompatibilityForVersion("3.7.7", 1L, 1L, requires, null)
        assertEquals(
            PhcHostCompatibility(
                compatible = false,
                upgradeAppRequired = false,
                missingCapabilities = emptyList(),
                minAppVersion = null,
                reason = "当前插件版本过旧，所依赖的旧能力（credentials.legacy-import.v1、credential.codearts-refresh.v1）已下线，请更新插件到最新版本",
            ),
            result,
        )
    }

    @Test
    fun providerMissingDisplayListLimitedToEightCapabilities() {
        val caps = (1..10).map { "future.cap$it.v1" }
        val result = phcCheckHostCompatibilityForVersion("3.7.7", 1L, 1L, caps, "3.7.0")
        assertFalse(result.compatible)
        assertTrue(result.upgradeAppRequired)
        // 完整缺失列表（10 项、保序去重）仍全部返回；仅文案展示前 8 项
        assertEquals(caps, result.missingCapabilities)
        assertEquals(phcTestProviderMissing(caps.take(8).joinToString("、")), result.reason)
        assertFalse(result.reason!!.contains("future.cap9.v1"))
        assertFalse(result.reason!!.contains("future.cap10.v1"))
    }

    @Test
    fun providerMissingExactlyEightCapabilitiesListedAll() {
        val caps = (1..8).map { "future.cap$it.v1" }
        val result = phcCheckHostCompatibilityForVersion("3.7.7", 1L, 1L, caps, null)
        assertEquals(caps, result.missingCapabilities)
        assertEquals(phcTestProviderMissing(caps.joinToString("、")), result.reason)
        // 恰好 8 项不应出现省略号或截断标记
        assertFalse(result.reason!!.contains("…"))
        assertFalse(result.reason!!.contains("..."))
    }

    @Test
    fun providerDisplayListStripsControlCharactersAndTruncatesTo80Chars() {
        val longCap = "x".repeat(100)
        val requires = listOf(longCap, "bad\u0007cap", "line\nbreak", "tab\there", "nul\u0000byte", "del\u007Fchar")
        val result = phcCheckHostCompatibilityForVersion("3.7.7", 1L, 1L, requires, null)
        assertEquals(requires, result.missingCapabilities)
        val joined = listOf("x".repeat(80), "badcap", "linebreak", "tabhere", "nulbyte", "delchar").joinToString("、")
        assertEquals(phcTestProviderMissing(joined), result.reason)
    }

    @Test
    fun providerCapabilityNamesAreCaseAndWhitespaceSensitive() {
        val requires = listOf("HTTP.V1", " http.v1", "http.v1 ")
        val result = phcCheckHostCompatibilityForVersion("3.7.7", 1L, 1L, requires, null)
        assertFalse(result.compatible)
        assertTrue(result.upgradeAppRequired)
        assertEquals(requires, result.missingCapabilities)
        assertEquals(phcTestProviderMissing("HTTP.V1、 http.v1、http.v1 "), result.reason)
    }

    @Test
    fun providerSupportedCapabilityWinsOverRetiredOverlap() {
        // 若宿主规格里同一能力同时出现在 capabilities 与 retiredCapabilities，先命中 capabilities → 通过
        val host = PhcHostSpec(
            capabilities = setOf("http.v1", "overlap.v1"),
            retiredCapabilities = setOf("overlap.v1"),
        )
        val result = phcCheckHostCompatibilityForVersion("3.7.7", 1L, 1L, listOf("overlap.v1"), null, host)
        assertTrue(result.compatible)
        assertNull(result.reason)
    }

    @Test
    fun providerCustomHostSpecUsesHostProtocolAndAbi() {
        val host = PhcHostSpec.UPSTREAM_PROVIDER.copy(abi = 2L, protocolVersion = 2L)
        val ok = phcCheckHostCompatibilityForVersion("3.7.7", 2L, 2L, listOf("http.v1"), null, host)
        assertTrue(ok.compatible)

        val oldProtocol = phcCheckHostCompatibilityForVersion("3.7.7", 1L, 2L, emptyList(), null, host)
        assertFalse(oldProtocol.compatible)
        assertFalse(oldProtocol.upgradeAppRequired)
        assertEquals(phcTestProviderProtocolLow(1, 2), oldProtocol.reason)

        val oldAbi = phcCheckHostCompatibilityForVersion("3.7.7", 2L, 1L, emptyList(), null, host)
        assertFalse(oldAbi.compatible)
        assertFalse(oldAbi.upgradeAppRequired)
        assertEquals(phcTestProviderAbiLow(1, 2), oldAbi.reason)

        // 协议 3 在宿主协议 2 下仍是「主程序过低」，文案里的当前支持版本来自宿主规格
        val newer = phcCheckHostCompatibilityForVersion("3.7.7", 3L, 2L, emptyList(), null, host)
        assertTrue(newer.upgradeAppRequired)
        assertEquals(phcTestProviderProtocolHigh(3, 2), newer.reason)
    }

    @Test
    fun providerCustomHostSpecCapabilities() {
        // 模拟 Android 本机能力集小于桌面 59 项：同一插件清单在桌面口径兼容、在窄口径缺能力
        val androidSpec = PhcHostSpec.UPSTREAM_PROVIDER.copy(
            capabilities = phcUpstreamProviderCapabilities.toSet() - setOf("native.helpers.v1", "desktop.credentials.v1"),
        )
        val wide = phcCheckHostCompatibilityForVersion("3.7.7", 1L, 1L, phcUpstreamProviderCapabilities, null)
        assertTrue(wide.compatible)

        val narrow = phcCheckHostCompatibilityForVersion(
            "3.7.7", 1L, 1L, phcUpstreamProviderCapabilities, null, androidSpec,
        )
        assertFalse(narrow.compatible)
        assertTrue(narrow.upgradeAppRequired)
        assertEquals(listOf("native.helpers.v1", "desktop.credentials.v1"), narrow.missingCapabilities)
        assertEquals(phcTestProviderMissing("native.helpers.v1、desktop.credentials.v1"), narrow.reason)
    }

    @Test
    fun providerCustomMaxRequiresEntriesIsRespected() {
        val host = PhcHostSpec.UPSTREAM_PROVIDER.copy(maxRequiresEntries = 2)
        val atLimit = phcCheckHostCompatibilityForVersion("3.7.7", 1L, 1L, listOf("http.v1", "http.v1"), null, host)
        assertTrue(atLimit.compatible)
        val over = phcCheckHostCompatibilityForVersion("3.7.7", 1L, 1L, listOf("http.v1", "http.v1", "http.v1"), null, host)
        assertFalse(over.compatible)
        assertEquals("Wasm 能力声明过多", over.reason)
    }

    // ── collector：check_collector_host_compatibility_for_version ──

    @Test
    fun collectorOkBasic() {
        val result = phcCheckCollectorHostCompatibilityForVersion(
            currentVersion = "3.7.7",
            protocolVersion = 1L,
            abi = 1L,
            requires = listOf("collector.fs.v1", "collector.sqlite.v1", "clock.v1", "runtime.platform.v1"),
            minAppVersion = "3.7.0",
        )
        assertEquals(PhcHostCompatibility(true, false, emptyList(), "3.7.0", null), result)

        val emptyRequires = phcCheckCollectorHostCompatibilityForVersion("3.7.7", null, null, emptyList(), "v3.7.0")
        assertEquals(PhcHostCompatibility(true, false, emptyList(), "3.7.0", null), emptyRequires)
    }

    @Test
    fun collectorProtocolHigherRequiresAppUpgrade() {
        val result = phcCheckCollectorHostCompatibilityForVersion("3.7.7", 2L, 1L, listOf("collector.fs.v1"), "3.7.0")
        assertEquals(
            PhcHostCompatibility(
                compatible = false,
                upgradeAppRequired = true,
                missingCapabilities = emptyList(),
                minAppVersion = "3.7.0",
                reason = "当前软件版本过低，该采集插件要求协议版本 2（当前支持 1），请先升级主程序",
            ),
            result,
        )
    }

    @Test
    fun collectorProtocolLowerRequiresPluginUpdate() {
        val result = phcCheckCollectorHostCompatibilityForVersion("3.7.7", 0L, 1L, emptyList(), null)
        assertEquals(
            PhcHostCompatibility(
                compatible = false,
                upgradeAppRequired = false,
                missingCapabilities = emptyList(),
                minAppVersion = null,
                reason = "当前采集插件版本过旧，要求协议版本 0（当前支持 1），请更新插件到最新版本",
            ),
            result,
        )
    }

    @Test
    fun collectorMinAppFailureRequiresAppUpgrade() {
        val result = phcCheckCollectorHostCompatibilityForVersion("3.7.7", 1L, 1L, listOf("collector.fs.v1"), "v3.8.0")
        assertEquals(
            PhcHostCompatibility(
                compatible = false,
                upgradeAppRequired = true,
                missingCapabilities = emptyList(),
                minAppVersion = "3.8.0",
                reason = phcTestMinAppMessage("3.7.7", "3.8.0"),
            ),
            result,
        )
    }

    @Test
    fun collectorProtocolHigherBeatsMinAppFailure() {
        val result = phcCheckCollectorHostCompatibilityForVersion("3.7.7", 2L, 9L, listOf("http.v1"), "9.9.9")
        assertFalse(result.compatible)
        assertTrue(result.upgradeAppRequired)
        assertEquals(phcTestCollectorProtocolHigh(2), result.reason)
        assertEquals("9.9.9", result.minAppVersion)
        assertTrue(result.missingCapabilities.isEmpty())

        val minResult = phcCheckCollectorHostCompatibilityForVersion("3.7.7", 1L, 9L, listOf("http.v1"), "3.8.0")
        assertTrue(minResult.upgradeAppRequired)
        assertEquals(phcTestMinAppMessage("3.7.7", "3.8.0"), minResult.reason)
    }

    @Test
    fun collectorAbiHigherRequiresAppUpgrade() {
        val result = phcCheckCollectorHostCompatibilityForVersion("3.7.7", 1L, 2L, emptyList(), "3.7.0")
        assertEquals(
            PhcHostCompatibility(
                compatible = false,
                upgradeAppRequired = true,
                missingCapabilities = emptyList(),
                minAppVersion = "3.7.0",
                reason = "当前软件版本过低，该采集插件需要 ABI 2（当前支持 1），请先升级主程序",
            ),
            result,
        )
    }

    @Test
    fun collectorAbiLowerRequiresPluginUpdate() {
        val result = phcCheckCollectorHostCompatibilityForVersion("3.7.7", 1L, 0L, emptyList(), null)
        assertEquals(
            PhcHostCompatibility(
                compatible = false,
                upgradeAppRequired = false,
                missingCapabilities = emptyList(),
                minAppVersion = null,
                reason = "当前采集插件版本过旧，需要 ABI 0（当前支持 1），请更新插件到最新版本",
            ),
            result,
        )
    }

    @Test
    fun collectorRequiresTooManyEntries() {
        val over = phcCheckCollectorHostCompatibilityForVersion(
            "3.7.7", 1L, 1L, List(PHC_MAX_COLLECTOR_REQUIRES_ENTRIES + 1) { "collector.fs.v1" }, "3.7.0",
        )
        assertEquals(
            PhcHostCompatibility(
                compatible = false,
                upgradeAppRequired = false,
                missingCapabilities = emptyList(),
                minAppVersion = "3.7.0",
                reason = "采集插件能力声明过多",
            ),
            over,
        )
        val atLimit = phcCheckCollectorHostCompatibilityForVersion(
            "3.7.7", 1L, 1L, List(PHC_MAX_COLLECTOR_REQUIRES_ENTRIES) { "collector.fs.v1" }, null,
        )
        assertTrue(atLimit.compatible)
    }

    @Test
    fun collectorUnknownCollectorCapabilitiesRequireAppUpgrade() {
        val requires = listOf(
            "collector.fs.v1",
            "collector.registry.v1",
            "collector.net.v2",
            "collector.registry.v1",
            "clock.v1",
            "runtime.platform.v1",
        )
        val result = phcCheckCollectorHostCompatibilityForVersion("3.7.7", 1L, 1L, requires, "3.7.0")
        assertEquals(
            PhcHostCompatibility(
                compatible = false,
                upgradeAppRequired = true,
                missingCapabilities = listOf("collector.registry.v1", "collector.net.v2"),
                minAppVersion = "3.7.0",
                reason = "当前软件版本过低，不支持该采集插件所需能力（collector.registry.v1、collector.net.v2），请先升级主程序",
            ),
            result,
        )
    }

    @Test
    fun collectorUnknownCollectorCapabilitiesDisplayListLimitedToEight() {
        val caps = (1..10).map { "collector.new$it.v1" }
        val result = phcCheckCollectorHostCompatibilityForVersion("3.7.7", 1L, 1L, caps, null)
        assertFalse(result.compatible)
        assertTrue(result.upgradeAppRequired)
        assertEquals(caps, result.missingCapabilities)
        assertEquals(phcTestCollectorMissing(caps.take(8).joinToString("、")), result.reason)
        assertFalse(result.reason!!.contains("collector.new9.v1"))
    }

    @Test
    fun collectorDisallowsHttpCapability() {
        val result = phcCheckCollectorHostCompatibilityForVersion(
            "3.7.7", 1L, 1L, listOf("collector.fs.v1", "http.v1", "collector.new.v1"), "3.7.0",
        )
        assertEquals(
            PhcHostCompatibility(
                compatible = false,
                upgradeAppRequired = false,
                missingCapabilities = emptyList(),
                minAppVersion = "3.7.0",
                reason = "本机采集插件不允许申请能力「http.v1」（采集插件严格断网、仅支持受控只读能力）",
            ),
            result,
        )
    }

    @Test
    fun collectorDisallowsNonCollectorPrefixedCapabilities() {
        // clock.v2 / runtime.platform.v2 / clock.v1 的大小写变体都不在能力表，且不以 "collector." 开头 → 不允许申请
        for (cap in listOf("clock.v2", "runtime.platform.v2", "CLOCK.V1", "collector", "collectorx.v1")) {
            val result = phcCheckCollectorHostCompatibilityForVersion("3.7.7", 1L, 1L, listOf(cap), null)
            assertFalse("cap=$cap", result.compatible)
            assertFalse("cap=$cap", result.upgradeAppRequired)
            assertTrue("cap=$cap", result.missingCapabilities.isEmpty())
            assertEquals("cap=$cap", phcTestCollectorDisallowed(cap), result.reason)
        }
    }

    @Test
    fun collectorDisallowedCapabilityBeatsPreviouslyCollectedMissing() {
        // 遇到不允许的能力立即返回，且 missingCapabilities 为空（即使之前已累积 collector.* 缺失）
        val result = phcCheckCollectorHostCompatibilityForVersion(
            "3.7.7", 1L, 1L, listOf("collector.registry.v1", "http.v1", "collector.net.v2"), null,
        )
        assertFalse(result.compatible)
        assertFalse(result.upgradeAppRequired)
        assertTrue(result.missingCapabilities.isEmpty())
        assertEquals(phcTestCollectorDisallowed("http.v1"), result.reason)
    }

    @Test
    fun collectorDisallowedMessageKeepsRawCapabilityName() {
        // 不允许申请的文案直接内插原始能力名（不过滤控制字符、不截断）
        val raw = "bad\u0007cap"
        val result = phcCheckCollectorHostCompatibilityForVersion("3.7.7", 1L, 1L, listOf(raw), null)
        assertEquals("本机采集插件不允许申请能力「bad\u0007cap」（采集插件严格断网、仅支持受控只读能力）", result.reason)
    }

    @Test
    fun collectorDisallowsRetiredProviderCapabilities() {
        val result = phcCheckCollectorHostCompatibilityForVersion(
            "3.7.7", 1L, 1L, listOf("credentials.legacy-import.v1"), null,
        )
        assertFalse(result.compatible)
        assertFalse(result.upgradeAppRequired)
        assertTrue(result.missingCapabilities.isEmpty())
        assertEquals(phcTestCollectorDisallowed("credentials.legacy-import.v1"), result.reason)
    }

    @Test
    fun collectorCustomHostSpec() {
        val host = PhcHostSpec.UPSTREAM_COLLECTOR.copy(abi = 2L, protocolVersion = 2L)
        val ok = phcCheckCollectorHostCompatibilityForVersion("3.7.7", 2L, 2L, listOf("collector.fs.v1"), null, host)
        assertTrue(ok.compatible)
        val oldProtocol = phcCheckCollectorHostCompatibilityForVersion("3.7.7", 1L, 2L, emptyList(), null, host)
        assertFalse(oldProtocol.upgradeAppRequired)
        assertEquals(phcTestCollectorProtocolLow(1, 2), oldProtocol.reason)
        val oldAbi = phcCheckCollectorHostCompatibilityForVersion("3.7.7", 2L, 1L, emptyList(), null, host)
        assertFalse(oldAbi.upgradeAppRequired)
        assertEquals(phcTestCollectorAbiLow(1, 2), oldAbi.reason)
        val newerAbi = phcCheckCollectorHostCompatibilityForVersion("3.7.7", 2L, 3L, emptyList(), null, host)
        assertTrue(newerAbi.upgradeAppRequired)
        assertEquals(phcTestCollectorAbiHigh(3, 2), newerAbi.reason)
    }

    // ── task：check_task_host_compatibility_for_version ──

    @Test
    fun taskOnlyChecksMinAppVersion() {
        assertEquals(
            PhcHostCompatibility(true, false, emptyList(), null, null),
            phcCheckTaskHostCompatibilityForVersion("3.7.7", null),
        )
        assertEquals(
            PhcHostCompatibility(true, false, emptyList(), null, null),
            phcCheckTaskHostCompatibilityForVersion("3.7.7", "garbage"),
        )
        assertEquals(
            PhcHostCompatibility(true, false, emptyList(), "3.7.7", null),
            phcCheckTaskHostCompatibilityForVersion("3.7.7", "v3.7.7"),
        )
        assertEquals(
            PhcHostCompatibility(true, false, emptyList(), "3.7.0", null),
            phcCheckTaskHostCompatibilityForVersion("3.7.7", "3.7.0"),
        )
        // 当前版本无法解析时依然通过（只看 compare == Some(-1)）
        assertEquals(
            PhcHostCompatibility(true, false, emptyList(), "3.8.0", null),
            phcCheckTaskHostCompatibilityForVersion("abc", "3.8.0"),
        )
    }

    @Test
    fun taskMinAppFailure() {
        val result = phcCheckTaskHostCompatibilityForVersion("3.7.7", "3.8.0")
        assertEquals(
            PhcHostCompatibility(
                compatible = false,
                upgradeAppRequired = true,
                missingCapabilities = emptyList(),
                minAppVersion = "3.8.0",
                reason = phcTestMinAppMessage("3.7.7", "3.8.0"),
            ),
            result,
        )
        val prerelease = phcCheckTaskHostCompatibilityForVersion("3.7.7", "v3.8.0-beta.1")
        assertFalse(prerelease.compatible)
        assertTrue(prerelease.upgradeAppRequired)
        assertEquals("3.8.0-beta.1", prerelease.minAppVersion)
        assertEquals(phcTestMinAppMessage("3.7.7", "3.8.0-beta.1"), prerelease.reason)
    }

    // ── 目录评估：evaluate_compatibility_for_version ──

    @Test
    fun categoryFromWireMatchesUpstreamStrings() {
        assertEquals(PhcCatalogCategory.PROVIDER, PhcCatalogCategory.fromWire("provider"))
        assertEquals(PhcCatalogCategory.LOCAL_COLLECTOR, PhcCatalogCategory.fromWire("local_collector"))
        assertEquals(PhcCatalogCategory.SCHEDULED_TASK, PhcCatalogCategory.fromWire("scheduled_task"))
        // 其余（null / 未知 / 空串 / 大小写不同）一律落入默认 provider 分支
        assertEquals(PhcCatalogCategory.PROVIDER, PhcCatalogCategory.fromWire(null))
        assertEquals(PhcCatalogCategory.PROVIDER, PhcCatalogCategory.fromWire(""))
        assertEquals(PhcCatalogCategory.PROVIDER, PhcCatalogCategory.fromWire("wasm"))
        assertEquals(PhcCatalogCategory.PROVIDER, PhcCatalogCategory.fromWire("PROVIDER"))
        assertEquals(PhcCatalogCategory.PROVIDER, PhcCatalogCategory.fromWire("Local_Collector"))
        assertEquals("provider", PhcCatalogCategory.PROVIDER.wire)
        assertEquals("scheduled_task", PhcCatalogCategory.SCHEDULED_TASK.wire)
        assertEquals("local_collector", PhcCatalogCategory.LOCAL_COLLECTOR.wire)
    }

    @Test
    fun evaluateFiltersProtocolZeroForProvider() {
        // 目录评估：protocol == 0 视为「未声明」，不再判「插件过旧」
        val viaEvaluate = phcEvaluateHostCompatibilityForVersion(
            currentVersion = "3.7.7",
            category = PhcCatalogCategory.PROVIDER,
            protocolVersion = 0L,
            abi = 1L,
            requires = listOf("http.v1"),
            minAppVersion = null,
        )
        assertEquals(PhcHostCompatibility(true, false, emptyList(), null, null), viaEvaluate)

        // 直接调清单层：显式 protocol 0 会被判「插件过旧」（与上游清单层一致）
        val direct = phcCheckHostCompatibilityForVersion("3.7.7", 0L, 1L, listOf("http.v1"), null)
        assertFalse(direct.compatible)
        assertFalse(direct.upgradeAppRequired)
        assertEquals(phcTestProviderProtocolLow(0), direct.reason)

        // 负值不是合法 u32 语义，归一为 null 后等同未声明
        val negative = phcEvaluateHostCompatibilityForVersion(
            "3.7.7", PhcCatalogCategory.PROVIDER, -1L, 1L, listOf("http.v1"), null,
        )
        assertTrue(negative.compatible)
    }

    @Test
    fun evaluateFiltersProtocolZeroForCollector() {
        val viaEvaluate = phcEvaluateHostCompatibilityForVersion(
            currentVersion = "3.7.7",
            category = PhcCatalogCategory.LOCAL_COLLECTOR,
            protocolVersion = 0L,
            abi = 1L,
            requires = listOf("collector.fs.v1"),
            minAppVersion = null,
        )
        assertTrue(viaEvaluate.compatible)

        val direct = phcCheckCollectorHostCompatibilityForVersion("3.7.7", 0L, 1L, listOf("collector.fs.v1"), null)
        assertFalse(direct.compatible)
        assertFalse(direct.upgradeAppRequired)
        assertEquals(phcTestCollectorProtocolLow(0), direct.reason)

        val higherViaEvaluate = phcEvaluateHostCompatibilityForVersion(
            "3.7.7", PhcCatalogCategory.LOCAL_COLLECTOR, 2L, 1L, listOf("collector.fs.v1"), null,
        )
        assertFalse(higherViaEvaluate.compatible)
        assertTrue(higherViaEvaluate.upgradeAppRequired)
        assertEquals(phcTestCollectorProtocolHigh(2), higherViaEvaluate.reason)
    }

    @Test
    fun evaluateDispatchesByCategory() {
        // LOCAL_COLLECTOR：用采集规则（http.v1 被拒绝）
        val collector = phcEvaluateHostCompatibilityForVersion(
            "3.7.7", PhcCatalogCategory.LOCAL_COLLECTOR, 1L, 1L, listOf("http.v1"), null,
        )
        assertFalse(collector.compatible)
        assertEquals(phcTestCollectorDisallowed("http.v1"), collector.reason)

        // PROVIDER：同一清单在 provider 口径下 http.v1 合法
        val provider = phcEvaluateHostCompatibilityForVersion(
            "3.7.7", PhcCatalogCategory.PROVIDER, 1L, 1L, listOf("http.v1"), null,
        )
        assertTrue(provider.compatible)

        // SCHEDULED_TASK：忽略协议/ABI/能力，只看最低主程序版本
        val taskOk = phcEvaluateHostCompatibilityForVersion(
            "3.7.7", PhcCatalogCategory.SCHEDULED_TASK, 99L, 99L, listOf("http.v1", "weird.cap"), "3.7.0",
        )
        assertEquals(PhcHostCompatibility(true, false, emptyList(), "3.7.0", null), taskOk)
        val taskFail = phcEvaluateHostCompatibilityForVersion(
            "3.7.7", PhcCatalogCategory.SCHEDULED_TASK, 99L, 99L, listOf("http.v1", "weird.cap"), "3.8.0",
        )
        assertEquals(
            PhcHostCompatibility(
                compatible = false,
                upgradeAppRequired = true,
                missingCapabilities = emptyList(),
                minAppVersion = "3.8.0",
                reason = phcTestMinAppMessage("3.7.7", "3.8.0"),
            ),
            taskFail,
        )
    }

    @Test
    fun evaluatePassesCustomSpecsThrough() {
        val narrowProvider = PhcHostSpec.UPSTREAM_PROVIDER.copy(capabilities = setOf("http.v1"))
        val provider = phcEvaluateHostCompatibilityForVersion(
            "3.7.7", PhcCatalogCategory.PROVIDER, 1L, 1L, listOf("http.v1", "settings.v1"), null,
            providerSpec = narrowProvider,
        )
        assertFalse(provider.compatible)
        assertEquals(listOf("settings.v1"), provider.missingCapabilities)

        val narrowCollector = PhcHostSpec.UPSTREAM_COLLECTOR.copy(capabilities = setOf("collector.fs.v1"))
        val collector = phcEvaluateHostCompatibilityForVersion(
            "3.7.7", PhcCatalogCategory.LOCAL_COLLECTOR, 1L, 1L, listOf("collector.fs.v1", "clock.v1"), null,
            collectorSpec = narrowCollector,
        )
        assertFalse(collector.compatible)
        assertTrue(collector.upgradeAppRequired)
        assertEquals(listOf("clock.v1"), collector.missingCapabilities)
        assertEquals(phcTestCollectorMissing("clock.v1"), collector.reason)
    }

    // ── 错误文案分类：error_requires_app_upgrade ──

    @Test
    fun errorRequiresAppUpgradeMatchesUpstreamPatterns() {
        assertTrue(phcErrorRequiresAppUpgrade("请先升级主程序"))
        assertTrue(phcErrorRequiresAppUpgrade("当前软件版本过低，该插件要求协议版本 2（当前支持 1），请先升级主程序"))
        assertTrue(phcErrorRequiresAppUpgrade("升级主程序后再安装该插件"))
        assertTrue(phcErrorRequiresAppUpgrade("当前软件版本过低"))
        assertTrue(phcErrorRequiresAppUpgrade("当前软件版本（v3.7.7）过低，该插件需要主程序 v3.8.0 及以上版本，请先升级主程序"))
        assertTrue(phcErrorRequiresAppUpgrade("该插件需要主程序 v3.8.0"))
        assertTrue(phcErrorRequiresAppUpgrade("当前软件版本过低，不支持该插件所需能力（future.cap.v1），请先升级主程序"))
        assertTrue(phcErrorRequiresAppUpgrade("当前软件版本过低，该插件需要 Wasm 接口 2（当前支持 1），请先升级主程序"))
    }

    @Test
    fun errorRequiresAppUpgradeFalseForOtherMessages() {
        assertFalse(phcErrorRequiresAppUpgrade("插件加载失败"))
        assertFalse(phcErrorRequiresAppUpgrade("当前软件版本过高"))
        assertFalse(phcErrorRequiresAppUpgrade("当前插件版本过旧，要求协议版本 0（当前支持 1），请更新插件到最新版本"))
        assertFalse(phcErrorRequiresAppUpgrade("当前插件版本过旧，所依赖的旧能力（credentials.legacy-import.v1）已下线，请更新插件到最新版本"))
        assertFalse(phcErrorRequiresAppUpgrade("插件包校验失败"))
        assertFalse(phcErrorRequiresAppUpgrade("Wasm 能力声明过多"))
        assertFalse(phcErrorRequiresAppUpgrade(""))
        // 两个关键词必须同时出现
        assertFalse(phcErrorRequiresAppUpgrade("当前软件版本"))
        assertFalse(phcErrorRequiresAppUpgrade("过低"))
        assertFalse(phcErrorRequiresAppUpgrade("需要主程序"))
    }

    @Test
    fun errorReasonLooksLikeAppUpgradeRecognizesLegacyPrefixes() {
        assertTrue(phcErrorReasonLooksLikeAppUpgrade("插件要求协议 2，当前支持 1"))
        assertTrue(phcErrorReasonLooksLikeAppUpgrade("采集插件要求协议 2，当前支持 1"))
        assertTrue(phcErrorReasonLooksLikeAppUpgrade("插件要求沙箱接口 2，当前支持 1"))
        assertTrue(phcErrorReasonLooksLikeAppUpgrade("采集插件要求沙箱接口 2，当前支持 1"))
        // 前缀必须从字符串开头起算且包含尾随空格
        assertFalse(phcErrorReasonLooksLikeAppUpgrade(" 插件要求协议 2"))
        assertFalse(phcErrorReasonLooksLikeAppUpgrade("说明：插件要求协议 2"))
        assertFalse(phcErrorReasonLooksLikeAppUpgrade("插件要求协议2"))
        assertFalse(phcErrorReasonLooksLikeAppUpgrade("插件要求协议"))
        assertFalse(phcErrorReasonLooksLikeAppUpgrade("插件要求沙箱接口"))
        assertFalse(phcErrorReasonLooksLikeAppUpgrade("下载失败"))
        assertFalse(phcErrorReasonLooksLikeAppUpgrade(""))
    }

    @Test
    fun errorReasonLooksLikeAppUpgradeIncludesNewStyleMessages() {
        assertTrue(phcErrorReasonLooksLikeAppUpgrade("请先升级主程序"))
        assertTrue(phcErrorReasonLooksLikeAppUpgrade("当前软件版本过低"))
        assertTrue(phcErrorReasonLooksLikeAppUpgrade("升级主程序后再安装"))
        assertTrue(phcErrorReasonLooksLikeAppUpgrade("需要主程序 v3.8.0"))
        assertTrue(phcErrorReasonLooksLikeAppUpgrade("插件要求协议 2，当前支持 1"))
        assertFalse(phcErrorReasonLooksLikeAppUpgrade("插件签名校验失败"))
    }

    // ── 缓存字段与更新裁决：updates_with_packs ──

    @Test
    fun compatFieldsDefaultsMatchUnwrapOrSemantics() {
        val empty = PhcCatalogCompatFields.EMPTY
        assertEquals(true, empty.hostCompatibleOrDefault)
        assertEquals(false, empty.upgradeAppRequiredOrDefault)
        assertFalse(empty.incompatible)

        val hostTrueUpgradeNull = PhcCatalogCompatFields(hostCompatible = true)
        assertEquals(false, hostTrueUpgradeNull.incompatible)

        val hostNullUpgradeTrue = PhcCatalogCompatFields(upgradeAppRequired = true)
        assertTrue(hostNullUpgradeTrue.incompatible)

        val hostFalseUpgradeFalse = PhcCatalogCompatFields(hostCompatible = false, upgradeAppRequired = false)
        assertTrue(hostFalseUpgradeFalse.incompatible)

        val hostTrueUpgradeTrue = PhcCatalogCompatFields(hostCompatible = true, upgradeAppRequired = true)
        assertTrue(hostTrueUpgradeTrue.incompatible)

        val hostFalseUpgradeNull = PhcCatalogCompatFields(hostCompatible = false)
        assertTrue(hostFalseUpgradeNull.incompatible)

        val bothTrue = PhcCatalogCompatFields(hostCompatible = true, upgradeAppRequired = false)
        assertEquals(true, bothTrue.hostCompatibleOrDefault)
        assertEquals(false, bothTrue.upgradeAppRequiredOrDefault)
        assertFalse(bothTrue.incompatible)
    }

    @Test
    fun updateAvailableWhenNewerCompatibleVersionExists() {
        val decision = phcUpdateDecision(phcTestUpdateInput())
        assertEquals(PhcUpdateDecision(available = true, error = false, incompatible = false, reason = null), decision)

        val compatibleExplicit = phcUpdateDecision(
            phcTestUpdateInput(
                packVersion = "v1.0.0",
                latestVersion = "1.1.0",
                compat = PhcCatalogCompatFields(hostCompatible = true, upgradeAppRequired = false),
            ),
        )
        assertTrue(compatibleExplicit.available)
        assertNull(compatibleExplicit.reason)
    }

    @Test
    fun updateNotAvailableWhenAlreadyLatestOrLower() {
        for (latest in listOf("1.0.0", "v1.0.0", "0.9.0", "0.9.9-rc.1")) {
            val decision = phcUpdateDecision(phcTestUpdateInput(latestVersion = latest))
            assertFalse("latest=$latest", decision.available)
            assertFalse("latest=$latest", decision.error)
            assertFalse("latest=$latest", decision.incompatible)
            assertEquals("latest=$latest", "已经是最新版本", decision.reason)
        }
        // 预发布考量：已装 1.0.0 正式版，目录最高 1.0.0-beta.1 → 更低
        val prereleaseOnly = phcUpdateDecision(phcTestUpdateInput(latestVersion = "1.0.0-beta.1"))
        assertEquals("已经是最新版本", prereleaseOnly.reason)
        // 已装预发布、目录正式版同核心 → 更高 → 可更新（除非平台缺失）
        val upgradeFromPrerelease = phcUpdateDecision(
            phcTestUpdateInput(packVersion = "1.0.0-beta.1", latestVersion = "1.0.0"),
        )
        assertTrue(upgradeFromPrerelease.available)
        assertNull(upgradeFromPrerelease.reason)
        val prereleaseNumeric = phcUpdateDecision(
            phcTestUpdateInput(packVersion = "1.0.0-beta.2", latestVersion = "1.0.0-beta.10"),
        )
        assertTrue(prereleaseNumeric.available)
        val prereleaseLower = phcUpdateDecision(
            phcTestUpdateInput(packVersion = "1.0.0-beta.10", latestVersion = "1.0.0-beta.2"),
        )
        assertEquals("已经是最新版本", prereleaseLower.reason)
    }

    @Test
    fun updateNotAvailableWhenVersionsUnparseable() {
        // 解析失败 → compare == null → 不算更高 → 不可更新，「已经是最新版本」
        val badLatest = phcUpdateDecision(phcTestUpdateInput(latestVersion = "abc"))
        assertEquals(PhcUpdateDecision(false, false, false, "已经是最新版本"), badLatest)

        val badPack = phcUpdateDecision(phcTestUpdateInput(packVersion = "abc", latestVersion = "1.0.0"))
        assertEquals(PhcUpdateDecision(false, false, false, "已经是最新版本"), badPack)

        val bothBad = phcUpdateDecision(phcTestUpdateInput(packVersion = "abc", latestVersion = "def"))
        assertEquals("已经是最新版本", bothBad.reason)
    }

    @Test
    fun updateNotAvailableWhenNoTargetPlatformAsset() {
        val decision = phcUpdateDecision(phcTestUpdateInput(latestVersion = "1.1.0", hasTargetPlatform = false))
        assertEquals(PhcUpdateDecision(available = false, error = false, incompatible = false, reason = "当前通道暂无可安装的版本"), decision)
    }

    @Test
    fun updateNotAvailableWhenLatestVersionMissing() {
        val noVersion = phcUpdateDecision(phcTestUpdateInput(latestVersion = null, hasTargetPlatform = true))
        assertEquals(PhcUpdateDecision(false, false, false, "当前通道暂无可安装的版本"), noVersion)

        val noVersionNoPlatform = phcUpdateDecision(phcTestUpdateInput(latestVersion = null, hasTargetPlatform = false))
        assertEquals(PhcUpdateDecision(false, false, false, "当前通道暂无可安装的版本"), noVersionNoPlatform)
    }

    @Test
    fun updateNotCheckedYet() {
        val neverChecked = phcUpdateDecision(
            phcTestUpdateInput(latestVersion = null, hasTargetPlatform = false, catalogChecked = false),
        )
        assertEquals(PhcUpdateDecision(false, false, false, "尚未检查更新"), neverChecked)

        // 未检查但快照里仍残留更高版本号与平台：上游 available 不依赖 checked → 仍可更新
        val staleButAvailable = phcUpdateDecision(
            phcTestUpdateInput(latestVersion = "1.1.0", hasTargetPlatform = true, catalogChecked = false),
        )
        assertEquals(PhcUpdateDecision(available = true, error = false, incompatible = false, reason = null), staleButAvailable)

        // 未检查且目录里无条目 → 尚未检查更新（不是「不在官网目录中」）
        val missingUnchecked = phcUpdateDecision(
            phcTestUpdateInput(entryPresent = false, latestVersion = null, hasTargetPlatform = false, catalogChecked = false),
        )
        assertEquals(PhcUpdateDecision(false, false, false, "尚未检查更新"), missingUnchecked)
    }

    @Test
    fun updateIncompatibleUsesCompatibilityReason() {
        val decision = phcUpdateDecision(
            phcTestUpdateInput(
                compat = PhcCatalogCompatFields(
                    hostCompatible = false,
                    upgradeAppRequired = false,
                    compatibilityReason = phcTestMinAppMessage("3.7.7", "3.8.0"),
                    minAppVersion = "3.8.0",
                ),
            ),
        )
        assertEquals(
            PhcUpdateDecision(
                available = false,
                error = false,
                incompatible = true,
                reason = "当前软件版本（v3.7.7）过低，该插件需要主程序 v3.8.0 及以上版本，请先升级主程序",
            ),
            decision,
        )
    }

    @Test
    fun updateIncompatibleFallsBackToGenericReasonWhenCompatibilityReasonMissing() {
        val decision = phcUpdateDecision(
            phcTestUpdateInput(compat = PhcCatalogCompatFields(hostCompatible = false)),
        )
        assertEquals(PhcUpdateDecision(false, false, true, PHC_INCOMPATIBLE_FALLBACK_REASON), decision)
        assertEquals("当前软件版本过低，请先升级主程序", decision.reason)
    }

    @Test
    fun updateIncompatibleWhenUpgradeAppRequiredFlagSet() {
        // hostCompatible 缺省为 true，但 upgradeAppRequired=true 仍判不兼容
        val withReason = phcUpdateDecision(
            phcTestUpdateInput(
                compat = PhcCatalogCompatFields(upgradeAppRequired = true, compatibilityReason = "需要升级主程序"),
                latestVersion = "1.0.0",
            ),
        )
        assertEquals(PhcUpdateDecision(false, false, true, "需要升级主程序"), withReason)

        val withoutReason = phcUpdateDecision(
            phcTestUpdateInput(compat = PhcCatalogCompatFields(upgradeAppRequired = true)),
        )
        assertEquals(PhcUpdateDecision(false, false, true, PHC_INCOMPATIBLE_FALLBACK_REASON), withoutReason)
    }

    @Test
    fun updateIncompatibleBeatsEntryMissingAndEntryError() {
        // 不兼容优先于「不在官网目录中」（条目缺版本/平台，且 checked=true）
        val missingEntry = phcUpdateDecision(
            phcTestUpdateInput(
                entryPresent = false,
                latestVersion = null,
                hasTargetPlatform = false,
                catalogChecked = true,
                compat = PhcCatalogCompatFields(hostCompatible = false, compatibilityReason = "不兼容原因"),
            ),
        )
        assertEquals(PhcUpdateDecision(false, false, true, "不兼容原因"), missingEntry)

        // 不兼容条目即使 entryError=true（且目录未 stale）也不呈现 error，原因仍是兼容性原因
        val entryError = phcUpdateDecision(
            phcTestUpdateInput(
                entryError = true,
                entryReason = "附件格式无效",
                compat = PhcCatalogCompatFields(hostCompatible = false, compatibilityReason = "不兼容原因"),
            ),
        )
        assertEquals(PhcUpdateDecision(false, false, true, "不兼容原因"), entryError)

        // 不兼容 + 目录 stale → error=true，但 reason 仍是兼容性原因
        val inconsistentStale = phcUpdateDecision(
            phcTestUpdateInput(
                catalogStale = true,
                catalogReason = "目录刷新失败",
                compat = PhcCatalogCompatFields(hostCompatible = false, compatibilityReason = "不兼容原因"),
            ),
        )
        assertEquals(PhcUpdateDecision(available = false, error = true, incompatible = true, reason = "不兼容原因"), inconsistentStale)

        val incompatibleStaleNoReason = phcUpdateDecision(
            phcTestUpdateInput(catalogStale = true, catalogReason = "目录刷新失败", compat = PhcCatalogCompatFields(hostCompatible = false)),
        )
        assertEquals(PhcUpdateDecision(false, true, true, PHC_INCOMPATIBLE_FALLBACK_REASON), incompatibleStaleNoReason)
    }

    @Test
    fun updateEmptyCompatibilityReasonIsKeptAsEmptyString() {
        // Rust String::is_empty 检查：Some("") 仍然被采用，不回退兜底文案
        val decision = phcUpdateDecision(
            phcTestUpdateInput(compat = PhcCatalogCompatFields(hostCompatible = false, compatibilityReason = "")),
        )
        assertEquals("", decision.reason)
        assertTrue(decision.incompatible)
        assertFalse(decision.error)
    }

    @Test
    fun updateErrorFromCatalogStale() {
        val decision = phcUpdateDecision(
            phcTestUpdateInput(
                latestVersion = "1.0.0",
                catalogStale = true,
                catalogReason = "目录刷新失败：网络不可达",
            ),
        )
        assertEquals(
            PhcUpdateDecision(available = false, error = true, incompatible = false, reason = "目录刷新失败：网络不可达"),
            decision,
        )
    }

    @Test
    fun updateErrorFromEntryError() {
        val decision = phcUpdateDecision(
            phcTestUpdateInput(
                latestVersion = "1.0.0",
                entryError = true,
                entryReason = "官网插件版本或附件格式无效",
                catalogReason = "目录原因不应被采用",
            ),
        )
        assertEquals(
            PhcUpdateDecision(available = false, error = true, incompatible = false, reason = "官网插件版本或附件格式无效"),
            decision,
        )
    }

    @Test
    fun updateAvailableFormulaIgnoresEntryError() {
        // 原版公式：available 只看 support/兼容/更高版本/平台，不看条目 error；
        // 因此 error=true 时 available 仍可能为 true，reason 取条目原因。
        val decision = phcUpdateDecision(
            phcTestUpdateInput(
                latestVersion = "1.1.0",
                entryError = true,
                entryReason = "官网插件版本或附件格式无效",
                catalogReason = "目录原因不应被采用",
            ),
        )
        assertEquals(
            PhcUpdateDecision(available = true, error = true, incompatible = false, reason = "官网插件版本或附件格式无效"),
            decision,
        )
    }

    @Test
    fun updateErrorCatalogStaleBeatsEntryReason() {
        val decision = phcUpdateDecision(
            phcTestUpdateInput(
                latestVersion = "1.0.0",
                entryError = true,
                entryReason = "附件格式无效",
                catalogStale = true,
                catalogReason = "目录整体不可用",
            ),
        )
        assertEquals(PhcUpdateDecision(false, true, false, "目录整体不可用"), decision)
    }

    @Test
    fun updateEntryErrorWithoutReasonYieldsNullReason() {
        // 上游：failure 取 entry，entry["reason"] 缺失 → None（不回退 catalog.reason）
        val decision = phcUpdateDecision(
            phcTestUpdateInput(
                latestVersion = "1.0.0",
                entryError = true,
                entryReason = null,
                catalogReason = "目录级原因",
            ),
        )
        assertEquals(PhcUpdateDecision(available = false, error = true, incompatible = false, reason = null), decision)
    }

    @Test
    fun updateCatalogStaleWithoutReasonYieldsNullReason() {
        val decision = phcUpdateDecision(
            phcTestUpdateInput(
                latestVersion = "1.0.0",
                catalogStale = true,
                catalogReason = null,
                entryError = true,
                entryReason = "条目原因",
            ),
        )
        assertEquals(PhcUpdateDecision(false, true, false, null), decision)
    }

    @Test
    fun updateLegacyUnsupportedPackReasonBeatsEverything() {
        // supported=false：即使不兼容、目录 stale 且 entry error，也先报 LEGACY 原因
        val decision = phcUpdateDecision(
            phcTestUpdateInput(
                supported = false,
                entryError = true,
                entryReason = "附件格式无效",
                catalogStale = true,
                catalogReason = "目录刷新失败",
                compat = PhcCatalogCompatFields(hostCompatible = false, compatibilityReason = "兼容性原因"),
            ),
        )
        assertEquals(PhcUpdateDecision(available = false, error = true, incompatible = true, reason = PHC_LEGACY_PACK_REASON), decision)
        assertEquals("旧原生提供商插件已停止支持，请安装对应的 WASM 插件；已有账号和配置保留。", decision.reason)

        // supported=false 且不兼容、目录不 stale → error 只由 entryError/catalogStale 决定（此处 false）
        val unsupportedIncompatible = phcUpdateDecision(
            phcTestUpdateInput(
                supported = false,
                latestVersion = "1.0.0",
                compat = PhcCatalogCompatFields(hostCompatible = false, upgradeAppRequired = true, compatibilityReason = "兼容性原因"),
            ),
        )
        assertEquals(PhcUpdateDecision(false, false, true, PHC_LEGACY_PACK_REASON), unsupportedIncompatible)

        // supported=false、不兼容、目录 stale → incompatible 分支下 error = catalogStale = true
        val unsupportedStale = phcUpdateDecision(
            phcTestUpdateInput(
                supported = false,
                catalogStale = true,
                catalogReason = "目录刷新失败",
                compat = PhcCatalogCompatFields(hostCompatible = false),
            ),
        )
        assertEquals(PhcUpdateDecision(false, true, true, PHC_LEGACY_PACK_REASON), unsupportedStale)

        // supported=false、entryError=true、不 stale → error=true
        val unsupportedEntryError = phcUpdateDecision(
            phcTestUpdateInput(supported = false, entryError = true, entryReason = "条目错误"),
        )
        assertEquals(PhcUpdateDecision(false, true, false, PHC_LEGACY_PACK_REASON), unsupportedEntryError)

        // supported=false、无 error → error=false，仍报 LEGACY 原因
        val unsupportedClean = phcUpdateDecision(phcTestUpdateInput(supported = false))
        assertEquals(PhcUpdateDecision(false, false, false, PHC_LEGACY_PACK_REASON), unsupportedClean)
    }

    @Test
    fun updateEntryMissingFromCatalog() {
        val decision = phcUpdateDecision(
            phcTestUpdateInput(entryPresent = false, latestVersion = null, hasTargetPlatform = false, catalogChecked = true),
        )
        assertEquals(
            PhcUpdateDecision(available = false, error = false, incompatible = false, reason = "插件不在官网目录中，暂无可用更新"),
            decision,
        )
        // 不在目录中但目录 stale → error 分支先命中
        val stale = phcUpdateDecision(
            phcTestUpdateInput(
                entryPresent = false,
                latestVersion = null,
                hasTargetPlatform = false,
                catalogChecked = true,
                catalogStale = true,
                catalogReason = "目录刷新失败",
            ),
        )
        assertEquals(PhcUpdateDecision(false, true, false, "目录刷新失败"), stale)
        // 不在目录中且目录未检查 → 尚未检查更新
        val unchecked = phcUpdateDecision(
            phcTestUpdateInput(entryPresent = false, latestVersion = null, hasTargetPlatform = false, catalogChecked = false),
        )
        assertEquals(PhcUpdateDecision(false, false, false, "尚未检查更新"), unchecked)
    }

    @Test
    fun updateIncompatibleBeatsPlatformMissing() {
        val decision = phcUpdateDecision(
            phcTestUpdateInput(
                latestVersion = "1.2.0",
                hasTargetPlatform = false,
                compat = PhcCatalogCompatFields(hostCompatible = false, compatibilityReason = "不兼容原因"),
            ),
        )
        assertEquals(PhcUpdateDecision(false, false, true, "不兼容原因"), decision)

        // 兼容但缺平台 → 「当前通道暂无可安装的版本」（优先于「已经是最新版本」）
        val noPlatform = phcUpdateDecision(phcTestUpdateInput(latestVersion = "1.2.0", hasTargetPlatform = false))
        assertEquals(PhcUpdateDecision(false, false, false, "当前通道暂无可安装的版本"), noPlatform)
    }

    // ── 自动更新跳过门禁 ──

    @Test
    fun autoUpdateSkipGateOnEntryError() {
        assertTrue(phcAutoUpdateSkipGate(entryError = true, compat = PhcCatalogCompatFields.EMPTY))
        assertFalse(phcAutoUpdateSkipGate(entryError = false, compat = PhcCatalogCompatFields.EMPTY))
    }

    @Test
    fun autoUpdateSkipGateOnRawCompatibilityFlags() {
        assertTrue(phcAutoUpdateSkipGate(false, PhcCatalogCompatFields(hostCompatible = false)))
        assertTrue(phcAutoUpdateSkipGate(false, PhcCatalogCompatFields(upgradeAppRequired = true)))
        assertTrue(phcAutoUpdateSkipGate(false, PhcCatalogCompatFields(hostCompatible = null, upgradeAppRequired = true)))
        assertFalse(phcAutoUpdateSkipGate(false, PhcCatalogCompatFields(hostCompatible = true, upgradeAppRequired = false)))
        assertFalse(phcAutoUpdateSkipGate(false, PhcCatalogCompatFields(hostCompatible = true)))
        assertFalse(phcAutoUpdateSkipGate(false, PhcCatalogCompatFields(hostCompatible = null, upgradeAppRequired = null)))
        // 空兼容性原因、缺失能力列表等其它字段不影响门禁
        assertFalse(
            phcAutoUpdateSkipGate(
                false,
                PhcCatalogCompatFields(
                    hostCompatible = true,
                    upgradeAppRequired = false,
                    compatibilityReason = "残留原因",
                    missingCapabilities = listOf("future.cap.v1"),
                ),
            ),
        )
        assertTrue(phcAutoUpdateSkipGate(entryError = true, compat = PhcCatalogCompatFields(hostCompatible = true)))
    }

    // ── 目录候选选举：select_catalog_release ──

    @Test
    fun selectionReturnsNullForEmptyCandidates() {
        assertNull(
            phcSelectCatalogRelease("3.7.7", PhcCatalogCategory.PROVIDER, emptyList()),
        )
        assertNull(
            phcSelectCatalogRelease("3.7.7", PhcCatalogCategory.LOCAL_COLLECTOR, emptyList()),
        )
    }

    @Test
    fun selectionPicksHighestCompatibleAndReportsHigherIncompatible() {
        val candidates = listOf(
            PhcCatalogReleaseCandidate("3.7.8", protocolVersion = 1L, abi = 1L, requires = listOf("http.v1"), minAppVersion = "3.7.0"),
            PhcCatalogReleaseCandidate("3.8.0-beta.1", protocolVersion = 1L, abi = 1L, requires = listOf("http.v1"), minAppVersion = "3.9.0"),
            PhcCatalogReleaseCandidate("3.7.9", protocolVersion = 1L, abi = 1L, requires = listOf("http.v1"), minAppVersion = "3.7.0"),
        )
        val selection = phcSelectCatalogRelease("3.7.7", PhcCatalogCategory.PROVIDER, candidates)!!
        assertEquals("3.7.9", selection.version)
        assertTrue(selection.hostCompatibility.compatible)
        assertFalse(selection.hostCompatibility.upgradeAppRequired)
        assertNull(selection.hostCompatibility.reason)
        assertEquals("3.7.0", selection.hostCompatibility.minAppVersion)
        assertEquals("3.8.0-beta.1", selection.latestIncompatibleVersion)
        assertEquals(
            "当前软件版本（v3.7.7）过低，该插件需要主程序 v3.9.0 及以上版本，请先升级主程序",
            selection.latestIncompatibleReason,
        )
    }

    @Test
    fun selectionHighestCompatibleHasNoIncompatibleHint() {
        val candidates = listOf(
            PhcCatalogReleaseCandidate("3.7.8", protocolVersion = 1L, abi = 1L, requires = listOf("http.v1"), minAppVersion = "3.7.0"),
            PhcCatalogReleaseCandidate("3.8.0", protocolVersion = 1L, abi = 1L, requires = listOf("http.v1"), minAppVersion = "3.7.0"),
        )
        val selection = phcSelectCatalogRelease("3.7.7", PhcCatalogCategory.PROVIDER, candidates)!!
        assertEquals("3.8.0", selection.version)
        assertTrue(selection.hostCompatibility.compatible)
        assertNull(selection.latestIncompatibleVersion)
        assertNull(selection.latestIncompatibleReason)
    }

    @Test
    fun selectionReturnsHighestCandidateWhenNoneCompatible() {
        val candidates = listOf(
            PhcCatalogReleaseCandidate("3.8.0", protocolVersion = 1L, abi = 2L, requires = listOf("http.v1")),
            PhcCatalogReleaseCandidate("3.9.0", protocolVersion = 3L, abi = 1L, requires = listOf("http.v1")),
        )
        val selection = phcSelectCatalogRelease("3.7.7", PhcCatalogCategory.PROVIDER, candidates)!!
        assertEquals("3.9.0", selection.version)
        assertFalse(selection.hostCompatibility.compatible)
        assertTrue(selection.hostCompatibility.upgradeAppRequired)
        assertEquals(phcTestProviderProtocolHigh(3), selection.hostCompatibility.reason)
        // 没有兼容版本可选时，不记录 latestIncompatible*（由调用方看 hostCompatibility.compatible=false）
        assertNull(selection.latestIncompatibleVersion)
        assertNull(selection.latestIncompatibleReason)
    }

    @Test
    fun selectionLowerIncompatibleCandidateIsNotReported() {
        val candidates = listOf(
            PhcCatalogReleaseCandidate("3.7.8", protocolVersion = 1L, abi = 2L, requires = listOf("http.v1")),
            PhcCatalogReleaseCandidate("3.7.9", protocolVersion = 1L, abi = 1L, requires = listOf("http.v1")),
        )
        val selection = phcSelectCatalogRelease("3.7.7", PhcCatalogCategory.PROVIDER, candidates)!!
        assertEquals("3.7.9", selection.version)
        assertTrue(selection.hostCompatibility.compatible)
        assertNull(selection.latestIncompatibleVersion)
        assertNull(selection.latestIncompatibleReason)
    }

    @Test
    fun selectionTieBetweenIncompatibleAndCompatibleKeepsFirstInAnyButSelectsCompatible() {
        // 同版本号的两个发布项：不兼容在前 → bestAny 保留不兼容，但 bestCompatible 选兼容项；
        // 两者版本比较为 0（不严格高于）→ 不记录 latestIncompatible
        val incompatible = PhcCatalogReleaseCandidate("3.7.8", protocolVersion = 1L, abi = 2L, requires = listOf("http.v1"))
        val compatible = PhcCatalogReleaseCandidate("3.7.8", protocolVersion = 1L, abi = 1L, requires = listOf("http.v1"))

        val compatSecond = phcSelectCatalogRelease("3.7.7", PhcCatalogCategory.PROVIDER, listOf(incompatible, compatible))!!
        assertEquals("3.7.8", compatSecond.version)
        assertTrue(compatSecond.hostCompatibility.compatible)
        assertNull(compatSecond.latestIncompatibleVersion)
        assertNull(compatSecond.latestIncompatibleReason)

        // 兼容在前 → bestAny 保留先出现的兼容项
        val compatFirst = phcSelectCatalogRelease("3.7.7", PhcCatalogCategory.PROVIDER, listOf(compatible, incompatible))!!
        assertEquals("3.7.8", compatFirst.version)
        assertTrue(compatFirst.hostCompatibility.compatible)
        assertNull(compatFirst.latestIncompatibleVersion)
        assertNull(compatFirst.latestIncompatibleReason)
    }

    @Test
    fun selectionIgnoresUnparseableVersionsForReplacement() {
        // 先出现不可解析的不兼容候选：bestAny 被它占住，后续可解析兼容版本无法挤掉它；
        // latestIncompatible 需要 compare(bestAny.version, selected.version) == Some(1)，null → 不记录
        val weird = listOf(
            PhcCatalogReleaseCandidate("abc", protocolVersion = 1L, abi = 2L),
            PhcCatalogReleaseCandidate("3.7.8", protocolVersion = 1L, abi = 1L, requires = listOf("http.v1")),
        )
        val selection = phcSelectCatalogRelease("3.7.7", PhcCatalogCategory.PROVIDER, weird)!!
        assertEquals("3.7.8", selection.version)
        assertTrue(selection.hostCompatibility.compatible)
        assertNull(selection.latestIncompatibleVersion)
        assertNull(selection.latestIncompatibleReason)

        // 先出现不可解析的兼容候选：它被选中，后续可解析的兼容版本无法替换（compare == null != Some(1)）
        val unparseableFirst = listOf(
            PhcCatalogReleaseCandidate("abc", protocolVersion = 1L, abi = 1L),
            PhcCatalogReleaseCandidate("3.7.8", protocolVersion = 1L, abi = 1L),
        )
        val selectedAbc = phcSelectCatalogRelease("3.7.7", PhcCatalogCategory.PROVIDER, unparseableFirst)!!
        assertEquals("abc", selectedAbc.version)
        assertTrue(selectedAbc.hostCompatibility.compatible)
        assertNull(selectedAbc.latestIncompatibleVersion)
    }

    @Test
    fun selectionTieAmongCompatibleKeepsFirst() {
        val candidates = listOf(
            PhcCatalogReleaseCandidate("3.7.8", abi = 1L, requires = listOf("http.v1")),
            PhcCatalogReleaseCandidate("v3.7.8", abi = 1L, requires = listOf("http.v1"), minAppVersion = "3.7.0"),
        )
        val selection = phcSelectCatalogRelease("3.7.7", PhcCatalogCategory.PROVIDER, candidates)!!
        assertEquals("3.7.8", selection.version)
        assertTrue(selection.hostCompatibility.compatible)
        assertNull(selection.hostCompatibility.minAppVersion)
    }

    @Test
    fun selectionUsesSemverPrereleaseOrdering() {
        val candidates = listOf(
            PhcCatalogReleaseCandidate("3.8.0-beta.2", abi = 1L, requires = listOf("http.v1")),
            PhcCatalogReleaseCandidate("3.8.0-beta.10", abi = 1L, requires = listOf("http.v1")),
            PhcCatalogReleaseCandidate("3.8.0-beta.9", abi = 1L, requires = listOf("http.v1")),
        )
        val beta = phcSelectCatalogRelease("3.7.7", PhcCatalogCategory.PROVIDER, candidates)!!
        assertEquals("3.8.0-beta.10", beta.version)
        assertTrue(beta.hostCompatibility.compatible)

        val withRelease = candidates + PhcCatalogReleaseCandidate("3.8.0", abi = 1L, requires = listOf("http.v1"))
        val release = phcSelectCatalogRelease("3.7.7", PhcCatalogCategory.PROVIDER, withRelease)!!
        assertEquals("3.8.0", release.version)
    }

    @Test
    fun selectionPassesProviderAndCollectorSpecsThrough() {
        val narrowProvider = PhcHostSpec.UPSTREAM_PROVIDER.copy(capabilities = setOf("http.v1"))
        val candidates = listOf(
            PhcCatalogReleaseCandidate("3.8.0", protocolVersion = 1L, abi = 1L, requires = listOf("http.v1", "desktop.credentials.v1")),
            PhcCatalogReleaseCandidate("3.7.8", protocolVersion = 1L, abi = 1L, requires = listOf("http.v1")),
        )
        // 桌面默认规格：3.8.0 兼容 → 选中 3.8.0
        val desktop = phcSelectCatalogRelease("3.7.7", PhcCatalogCategory.PROVIDER, candidates)!!
        assertEquals("3.8.0", desktop.version)
        assertTrue(desktop.hostCompatibility.compatible)
        assertNull(desktop.latestIncompatibleVersion)

        // 窄 Android 规格：3.8.0 缺能力 → 回落到 3.7.8，并提示更高版本不兼容原因
        val android = phcSelectCatalogRelease(
            "3.7.7", PhcCatalogCategory.PROVIDER, candidates, providerSpec = narrowProvider,
        )!!
        assertEquals("3.7.8", android.version)
        assertTrue(android.hostCompatibility.compatible)
        assertEquals("3.8.0", android.latestIncompatibleVersion)
        assertEquals(phcTestProviderMissing("desktop.credentials.v1"), android.latestIncompatibleReason)

        // 采集插件类别：用 collector 规则评估，错误采集插件拒绝 http.v1 属于「插件过旧（需更新插件）」而非主程序过低
        val collectorCandidates = listOf(
            PhcCatalogReleaseCandidate("2.0.0", protocolVersion = 1L, abi = 1L, requires = listOf("collector.fs.v1", "http.v1")),
            PhcCatalogReleaseCandidate("1.5.0", protocolVersion = 1L, abi = 1L, requires = listOf("collector.fs.v1")),
        )
        val collector = phcSelectCatalogRelease("3.7.7", PhcCatalogCategory.LOCAL_COLLECTOR, collectorCandidates)!!
        assertEquals("1.5.0", collector.version)
        assertEquals("2.0.0", collector.latestIncompatibleVersion)
        assertEquals(phcTestCollectorDisallowed("http.v1"), collector.latestIncompatibleReason)

        // 定时任务类别：忽略协议/ABI/requires，仅按 minAppVersion 判定
        val taskCandidates = listOf(
            PhcCatalogReleaseCandidate("2.0.0", protocolVersion = 99L, abi = 99L, requires = listOf("weird.cap"), minAppVersion = "3.8.0"),
            PhcCatalogReleaseCandidate("1.9.0", protocolVersion = 99L, abi = 99L, requires = listOf("weird.cap"), minAppVersion = "3.7.0"),
        )
        val task = phcSelectCatalogRelease("3.7.7", PhcCatalogCategory.SCHEDULED_TASK, taskCandidates)!!
        assertEquals("1.9.0", task.version)
        assertTrue(task.hostCompatibility.compatible)
        assertEquals("2.0.0", task.latestIncompatibleVersion)
        assertEquals(phcTestMinAppMessage("3.7.7", "3.8.0"), task.latestIncompatibleReason)

        val collectorNarrow = PhcHostSpec.UPSTREAM_COLLECTOR.copy(capabilities = setOf("collector.fs.v1"))
        val narrowCollector = phcSelectCatalogRelease(
            "3.7.7",
            PhcCatalogCategory.LOCAL_COLLECTOR,
            listOf(PhcCatalogReleaseCandidate("1.5.0", protocolVersion = 1L, abi = 1L, requires = listOf("collector.fs.v1", "clock.v1"))),
            collectorSpec = collectorNarrow,
        )!!
        assertFalse(narrowCollector.hostCompatibility.compatible)
        assertTrue(narrowCollector.hostCompatibility.upgradeAppRequired)
        assertEquals(listOf("clock.v1"), narrowCollector.hostCompatibility.missingCapabilities)
        assertEquals(phcTestCollectorMissing("clock.v1"), narrowCollector.hostCompatibility.reason)
    }

    // ── 缓存重算与旧 error 纠偏：apply_host_compatibility_for_version ──

    @Test
    fun healClearsLegacyProtocolErrorWhenHostUpgraded() {
        // 旧宿主（协议 1）时代缓存了「插件要求协议 2」的 error；主程序已升级到协议 2 后重算
        val cached = PhcCachedCatalogCompat(
            category = PhcCatalogCategory.PROVIDER,
            protocolVersion = 2L,
            abi = 1L,
            requires = listOf("http.v1"),
            minAppVersion = "v3.7.0",
            error = true,
            reason = "插件要求协议 2，当前支持 1",
        )
        val healed = phcApplyHostCompatibilityForVersion(
            "3.7.7", cached, providerSpec = PhcHostSpec.UPSTREAM_PROVIDER.copy(protocolVersion = 2L),
        )
        assertTrue(healed.compatibility.compatible)
        assertTrue(healed.hostCompatible)
        assertFalse(healed.upgradeAppRequired)
        assertTrue(healed.missingCapabilities.isEmpty())
        assertNull(healed.compatibilityReason)
        assertEquals("3.7.0", healed.minAppVersionWriteBack)
        assertFalse(healed.error)
        assertNull(healed.reason)
    }

    @Test
    fun healClearsNewStyleMinAppErrorWhenVersionNowSatisfied() {
        val cached = PhcCachedCatalogCompat(
            category = PhcCatalogCategory.PROVIDER,
            protocolVersion = 1L,
            abi = 1L,
            requires = listOf("http.v1"),
            minAppVersion = "v3.8.0",
            error = true,
            reason = "当前软件版本（v3.7.7）过低，该插件需要主程序 v3.8.0 及以上版本，请先升级主程序",
        )
        val healed = phcApplyHostCompatibilityForVersion("3.8.0", cached)
        assertTrue(healed.hostCompatible)
        assertFalse(healed.upgradeAppRequired)
        assertNull(healed.compatibilityReason)
        assertEquals("3.8.0", healed.minAppVersionWriteBack)
        assertFalse(healed.error)
        assertNull(healed.reason)

        // 当前版本仍是 3.7.7 → 仍不兼容；error 仍被纠偏为 false，reason 变成新的兼容性原因
        val stillLow = phcApplyHostCompatibilityForVersion("3.7.7", cached)
        assertFalse(stillLow.hostCompatible)
        assertTrue(stillLow.upgradeAppRequired)
        assertEquals(phcTestMinAppMessage("3.7.7", "3.8.0"), stillLow.compatibilityReason)
        assertFalse(stillLow.error)
        assertEquals(phcTestMinAppMessage("3.7.7", "3.8.0"), stillLow.reason)
    }

    @Test
    fun healKeepsNoErrorButNewReasonWhenStillIncompatible() {
        // 旧 error 是「插件要求沙箱接口 2」；宿主仍只支持 ABI 1 → 仍不兼容（主程序过低），但不保留 error
        val cached = PhcCachedCatalogCompat(
            category = PhcCatalogCategory.PROVIDER,
            protocolVersion = 1L,
            abi = 2L,
            requires = listOf("http.v1"),
            minAppVersion = null,
            error = true,
            reason = "插件要求沙箱接口 2（当前支持 1）",
        )
        val healed = phcApplyHostCompatibilityForVersion("3.7.7", cached)
        assertFalse(healed.compatibility.compatible)
        assertFalse(healed.hostCompatible)
        assertTrue(healed.upgradeAppRequired)
        assertTrue(healed.missingCapabilities.isEmpty())
        assertEquals(phcTestProviderAbiHigh(2), healed.compatibilityReason)
        assertNull(healed.minAppVersionWriteBack)
        assertFalse(healed.error)
        assertEquals(phcTestProviderAbiHigh(2), healed.reason)
    }

    @Test
    fun healStillIncompatibleDueToOlderPlugin() {
        // 旧 error「插件要求沙箱接口 0（当前支持 1）」→ 扫描类别仍是兼容性失败（插件过旧，false）
        val cached = PhcCachedCatalogCompat(
            category = PhcCatalogCategory.PROVIDER,
            protocolVersion = 1L,
            abi = 0L,
            requires = emptyList(),
            minAppVersion = "3.7.0",
            error = true,
            reason = "插件要求沙箱接口 0（当前支持 1）",
        )
        val healed = phcApplyHostCompatibilityForVersion("3.7.7", cached)
        assertFalse(healed.hostCompatible)
        assertFalse(healed.upgradeAppRequired)
        assertEquals(phcTestProviderAbiLow(0), healed.compatibilityReason)
        assertEquals("3.7.0", healed.minAppVersionWriteBack)
        assertFalse(healed.error)
        assertEquals(phcTestProviderAbiLow(0), healed.reason)
    }

    @Test
    fun healPreservesNonUpgradeErrors() {
        for (reason in listOf("插件包校验失败", "下载插件失败：连接超时", "官网插件版本或附件格式无效", "插件签名无效", "")) {
            val cached = PhcCachedCatalogCompat(
                category = PhcCatalogCategory.PROVIDER,
                protocolVersion = 1L,
                abi = 1L,
                requires = listOf("http.v1"),
                minAppVersion = "3.7.0",
                error = true,
                reason = reason,
            )
            val healed = phcApplyHostCompatibilityForVersion("3.7.7", cached)
            assertTrue("reason=$reason", healed.hostCompatible)
            assertTrue("reason=$reason", healed.error)
            assertEquals("reason=$reason", reason, healed.reason)
            assertNull("reason=$reason", healed.compatibilityReason)
            assertEquals("reason=$reason", "3.7.0", healed.minAppVersionWriteBack)
        }
    }

    @Test
    fun healKeepsTrueErrorWithNullReason() {
        val cached = PhcCachedCatalogCompat(
            category = PhcCatalogCategory.PROVIDER,
            protocolVersion = 1L,
            abi = 1L,
            requires = listOf("http.v1"),
            error = true,
            reason = null,
        )
        val healed = phcApplyHostCompatibilityForVersion("3.7.7", cached)
        assertTrue(healed.hostCompatible)
        assertTrue(healed.error)
        assertNull(healed.reason)
    }

    @Test
    fun healPreservesErrorFalseAndOriginalReasonWhenIncompatible() {
        val cached = PhcCachedCatalogCompat(
            category = PhcCatalogCategory.PROVIDER,
            protocolVersion = 1L,
            abi = 2L,
            requires = listOf("http.v1"),
            minAppVersion = null,
            error = false,
            reason = "旧的非错误提示",
        )
        val healed = phcApplyHostCompatibilityForVersion("3.7.7", cached)
        assertFalse(healed.hostCompatible)
        assertTrue(healed.upgradeAppRequired)
        assertEquals(phcTestProviderAbiHigh(2), healed.compatibilityReason)
        assertFalse(healed.error)
        // 纠偏只在 error==true 时触发；error==false 时旧 reason 原样保留
        assertEquals("旧的非错误提示", healed.reason)

        val noReason = phcApplyHostCompatibilityForVersion("3.7.7", cached.copy(reason = null))
        assertFalse(noReason.hostCompatible)
        assertFalse(noReason.error)
        assertNull(noReason.reason)
    }

    @Test
    fun healWritesBackNormalizedMinimumAndReportsIncompatibility() {
        val cached = PhcCachedCatalogCompat(
            category = PhcCatalogCategory.PROVIDER,
            protocolVersion = 1L,
            abi = 1L,
            requires = listOf("http.v1"),
            minAppVersion = "v3.8.0",
            error = false,
            reason = null,
        )
        val healed = phcApplyHostCompatibilityForVersion("3.7.7", cached)
        assertFalse(healed.hostCompatible)
        assertTrue(healed.upgradeAppRequired)
        assertTrue(healed.missingCapabilities.isEmpty())
        assertEquals(phcTestMinAppMessage("3.7.7", "3.8.0"), healed.compatibilityReason)
        assertEquals("3.8.0", healed.minAppVersionWriteBack)
        assertFalse(healed.error)
        assertNull(healed.reason)
        assertEquals("3.8.0", healed.compatibility.minAppVersion)
    }

    @Test
    fun healDoesNotWriteBackUnparseableMinimum() {
        val cached = PhcCachedCatalogCompat(
            category = PhcCatalogCategory.PROVIDER,
            protocolVersion = 1L,
            abi = 1L,
            requires = listOf("http.v1"),
            minAppVersion = "not-a-version",
            error = false,
            reason = null,
        )
        val healed = phcApplyHostCompatibilityForVersion("3.7.7", cached)
        assertTrue(healed.hostCompatible)
        assertNull(healed.minAppVersionWriteBack)
        assertNull(healed.compatibility.minAppVersion)
        assertFalse(healed.error)
        assertNull(healed.reason)
    }

    @Test
    fun healCollectorCategoryUsesCollectorRulesAndLegacyPrefix() {
        val cached = PhcCachedCatalogCompat(
            category = PhcCatalogCategory.LOCAL_COLLECTOR,
            protocolVersion = 2L,
            abi = 1L,
            requires = listOf("collector.fs.v1"),
            minAppVersion = null,
            error = true,
            reason = "采集插件要求协议 2，当前支持 1",
        )
        val healed = phcApplyHostCompatibilityForVersion("3.7.7", cached)
        assertFalse(healed.hostCompatible)
        assertTrue(healed.upgradeAppRequired)
        assertTrue(healed.missingCapabilities.isEmpty())
        assertEquals(phcTestCollectorProtocolHigh(2), healed.compatibilityReason)
        assertFalse(healed.error)
        assertEquals(phcTestCollectorProtocolHigh(2), healed.reason)
        assertNull(healed.minAppVersionWriteBack)

        val protocolZero = cached.copy(protocolVersion = 0L, error = false, reason = null)
        val zeroHealed = phcApplyHostCompatibilityForVersion("3.7.7", protocolZero)
        // 目录评估先过滤 protocol > 0：protocol 0 等同未声明 → 兼容
        assertTrue(zeroHealed.hostCompatible)
        assertNull(zeroHealed.compatibilityReason)
    }

    @Test
    fun healTaskCategoryIgnoresProtocolAbiAndRequires() {
        val cached = PhcCachedCatalogCompat(
            category = PhcCatalogCategory.SCHEDULED_TASK,
            protocolVersion = 99L,
            abi = 99L,
            requires = listOf("http.v1", "weird.cap"),
            minAppVersion = "v3.7.0",
            error = false,
            reason = null,
        )
        val healed = phcApplyHostCompatibilityForVersion("3.7.7", cached)
        assertTrue(healed.hostCompatible)
        assertFalse(healed.upgradeAppRequired)
        assertTrue(healed.missingCapabilities.isEmpty())
        assertNull(healed.compatibilityReason)
        assertEquals("3.7.0", healed.minAppVersionWriteBack)
        assertFalse(healed.error)
        assertNull(healed.reason)
    }

    @Test
    fun healAppliesProtocolFilterForProviderZero() {
        val cached = PhcCachedCatalogCompat(
            category = PhcCatalogCategory.PROVIDER,
            protocolVersion = 0L,
            abi = 1L,
            requires = listOf("http.v1"),
            minAppVersion = null,
            error = false,
            reason = null,
        )
        val healed = phcApplyHostCompatibilityForVersion("3.7.7", cached)
        assertTrue(healed.hostCompatible)
        assertNull(healed.compatibilityReason)
    }

    @Test
    fun healUsesCustomProviderSpec() {
        val narrowProvider = PhcHostSpec.UPSTREAM_PROVIDER.copy(capabilities = setOf("http.v1"))
        val cached = PhcCachedCatalogCompat(
            category = PhcCatalogCategory.PROVIDER,
            protocolVersion = 1L,
            abi = 1L,
            requires = listOf("http.v1", "desktop.credentials.v1"),
            minAppVersion = "3.7.0",
            error = true,
            reason = "当前软件版本过低，不支持该插件所需能力（desktop.credentials.v1），请先升级主程序",
        )
        val healed = phcApplyHostCompatibilityForVersion("3.7.7", cached, providerSpec = narrowProvider)
        assertFalse(healed.hostCompatible)
        assertTrue(healed.upgradeAppRequired)
        assertEquals(listOf("desktop.credentials.v1"), healed.missingCapabilities)
        assertEquals(phcTestProviderMissing("desktop.credentials.v1"), healed.compatibilityReason)
        assertFalse(healed.error)
        assertEquals(phcTestProviderMissing("desktop.credentials.v1"), healed.reason)
    }

    // ── 常量 / 能力表 / 规格默认值 ──

    @Test
    fun upstreamConstantsMatchV377() {
        assertEquals(1L, PHC_ABI)
        assertEquals(1L, PHC_PROTOCOL_VERSION)
        assertEquals(256, PHC_MAX_REQUIRES_ENTRIES)
        assertEquals(1L, PHC_COLLECTOR_ABI)
        assertEquals(1L, PHC_COLLECTOR_PROTOCOL)
        assertEquals(256, PHC_MAX_COLLECTOR_REQUIRES_ENTRIES)
        assertEquals(
            "旧原生提供商插件已停止支持，请安装对应的 WASM 插件；已有账号和配置保留。",
            PHC_LEGACY_PACK_REASON,
        )
        assertEquals("当前软件版本过低，请先升级主程序", PHC_INCOMPATIBLE_FALLBACK_REASON)
    }

    @Test
    fun capabilityTablesMatchUpstreamV377() {
        assertEquals(59, phcUpstreamProviderCapabilities.size)
        assertEquals(59, phcUpstreamProviderCapabilities.toSet().size)
        assertEquals(
            listOf("credentials.legacy-import.v1", "credential.codearts-refresh.v1"),
            phcRetiredCapabilities,
        )
        assertEquals(
            listOf("collector.fs.v1", "collector.sqlite.v1", "clock.v1", "runtime.platform.v1"),
            phcCollectorCapabilities,
        )
        // 与上游一致：provider 的 CAPABILITIES 含 clock.v1 与 runtime.platform.v1（manifest.rs:13-29），
        // 采集能力表与 provider 表恰好重叠这两项；collector.fs.v1 / collector.sqlite.v1 仅属于采集表。
        // retired 表与两表均不相交。
        val providerSet = phcUpstreamProviderCapabilities.toSet()
        val retiredSet = phcRetiredCapabilities.toSet()
        val collectorSet = phcCollectorCapabilities.toSet()
        assertTrue(retiredSet.none { it in providerSet })
        assertTrue(retiredSet.none { it in collectorSet })
        assertEquals(setOf("clock.v1", "runtime.platform.v1"), collectorSet intersect providerSet)
        assertEquals(setOf("collector.fs.v1", "collector.sqlite.v1"), collectorSet - providerSet)
        assertEquals(4, collectorSet.size)
        assertTrue("clock.v1" in providerSet)
        // 抽查关键能力名
        for (name in listOf(
            "http.v1", "websocket.v1", "accounts.cas.v1", "settings.v1", "crypto.pow.v1",
            "native.helpers.v1", "desktop.credentials.v1", "desktop.launch.v1",
            "resources.cookie-file.v1", "credential.kiro-external-refresh.v1", "antigravity.acp.v1",
            "login.webview-capture.v1", "desktop.credentials.declarative.v1", "http.doubao-turn.v1",
            "http.codearts-session.v1", "claim.doubao-tasks.v1", "runtime.platform.v1",
        )) {
            assertTrue("missing $name", name in providerSet)
        }
        assertTrue("clock.v1" in collectorSet)
        assertEquals("http.v1", phcUpstreamProviderCapabilities.first())
        assertEquals("desktop.credentials.declarative.v1", phcUpstreamProviderCapabilities.last())
    }

    @Test
    fun hostSpecDefaultsMatchUpstreamDesktop() {
        assertEquals(PhcHostSpec.UPSTREAM_PROVIDER, PhcHostSpec())
        assertEquals(1L, PhcHostSpec.UPSTREAM_PROVIDER.abi)
        assertEquals(1L, PhcHostSpec.UPSTREAM_PROVIDER.protocolVersion)
        assertEquals(59, PhcHostSpec.UPSTREAM_PROVIDER.capabilities.size)
        assertEquals(phcUpstreamProviderCapabilities.toSet(), PhcHostSpec.UPSTREAM_PROVIDER.capabilities)
        assertEquals(phcRetiredCapabilities.toSet(), PhcHostSpec.UPSTREAM_PROVIDER.retiredCapabilities)
        assertEquals(256, PhcHostSpec.UPSTREAM_PROVIDER.maxRequiresEntries)

        assertEquals(1L, PhcHostSpec.UPSTREAM_COLLECTOR.abi)
        assertEquals(1L, PhcHostSpec.UPSTREAM_COLLECTOR.protocolVersion)
        assertEquals(phcCollectorCapabilities.toSet(), PhcHostSpec.UPSTREAM_COLLECTOR.capabilities)
        assertTrue(PhcHostSpec.UPSTREAM_COLLECTOR.retiredCapabilities.isEmpty())
        assertEquals(256, PhcHostSpec.UPSTREAM_COLLECTOR.maxRequiresEntries)
    }

    @Test
    fun hostCompatibilityFactories() {
        assertEquals(PhcHostCompatibility(true, false, emptyList(), null, null), PhcHostCompatibility.ok(null))
        assertEquals(PhcHostCompatibility(true, false, emptyList(), "3.7.0", null), PhcHostCompatibility.ok("3.7.0"))
        val fail = PhcHostCompatibility.fail(
            upgradeAppRequired = true,
            missingCapabilities = listOf("future.cap.v1"),
            minAppVersion = "3.8.0",
            reason = "原因",
        )
        assertEquals(PhcHostCompatibility(false, true, listOf("future.cap.v1"), "3.8.0", "原因"), fail)
    }

    @Test
    fun healedCompatAndSelectionDataClassesCarryExpectedFields() {
        val selection = PhcCatalogSelection(
            version = "3.8.0",
            hostCompatibility = PhcHostCompatibility.ok("3.7.0"),
            latestIncompatibleVersion = "3.9.0",
            latestIncompatibleReason = "原因",
        )
        assertEquals("3.8.0", selection.version)
        assertEquals("3.9.0", selection.latestIncompatibleVersion)
        assertEquals("原因", selection.latestIncompatibleReason)
        val defaultSelection = PhcCatalogSelection("3.8.0", PhcHostCompatibility.ok(null))
        assertNull(defaultSelection.latestIncompatibleVersion)
        assertNull(defaultSelection.latestIncompatibleReason)

        val candidate = PhcCatalogReleaseCandidate("3.8.0")
        assertNull(candidate.protocolVersion)
        assertNull(candidate.abi)
        assertTrue(candidate.requires.isEmpty())
        assertNull(candidate.minAppVersion)

        val cached = PhcCachedCatalogCompat()
        assertEquals(PhcCatalogCategory.PROVIDER, cached.category)
        assertNull(cached.protocolVersion)
        assertNull(cached.abi)
        assertTrue(cached.requires.isEmpty())
        assertNull(cached.minAppVersion)
        assertFalse(cached.error)
        assertNull(cached.reason)
    }
}