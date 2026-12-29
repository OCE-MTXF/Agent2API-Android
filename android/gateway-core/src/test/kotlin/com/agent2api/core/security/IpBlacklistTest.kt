package com.agent2api.core.security

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 上游 v3.7.6 `desktop-tauri/src-tauri/server/src/server/access/ip_blacklist.rs`
 * （单测 566-694 行）的 JUnit4 移植 + 纯 Kotlin 适配（时钟注入、IP 规范化、持久化接缝、边界）测试。
 * 不使用 Android 框架类。
 */
class IpBlacklistTest {

    private class Fixture(start: Long = 1_700_000_000_000L) {
        var now: Long = start
        val persisted = mutableListOf<String>()
        val blacklist = IpBlacklist(clock = { now }, onPersist = { persisted.add(it) })
    }

    // ------------------------------------------------------------------
    // 上游单测移植（ip_blacklist.rs:578-694）
    // ------------------------------------------------------------------

    @Test
    fun progressiveDurationScalesAndCapsAt24h() {
        assertEquals(5L, computeBanMinutes(5, true, 1))
        assertEquals(15L, computeBanMinutes(5, true, 2))
        assertEquals(45L, computeBanMinutes(5, true, 3))
        assertEquals(135L, computeBanMinutes(5, true, 4))
        assertEquals(405L, computeBanMinutes(5, true, 5))
        assertEquals(1215L, computeBanMinutes(5, true, 6))
        assertEquals(1440L, computeBanMinutes(5, true, 7))
        assertEquals(5L, computeBanMinutes(5, false, 3))
        // 指数封顶 12（3^12 = 531441），仍被 24h / 基础时长上限截断。
        assertEquals(1440L, computeBanMinutes(1, true, 13))
        assertEquals(1440L, computeBanMinutes(1, true, 20))
        // 基础时长钳制 1..43200。
        assertEquals(1L, computeBanMinutes(0, true, 1))
        assertEquals(1L, computeBanMinutes(-10, true, 1))
        assertEquals(43_200L, computeBanMinutes(50_000, true, 1))
        // 上限取 max(base, 1440)：60 分钟基础 → 180 / 540 / 1440（第 4 次触顶）。
        assertEquals(60L, computeBanMinutes(60, true, 1))
        assertEquals(180L, computeBanMinutes(60, true, 2))
        assertEquals(540L, computeBanMinutes(60, true, 3))
        assertEquals(1440L, computeBanMinutes(60, true, 4))
        // 基础时长高于 24h 时上限就是基础时长本身。
        assertEquals(2000L, computeBanMinutes(2000, true, 2))
    }

    @Test
    fun loopbackIsExemptByDefaultAndCanBeToggled() {
        val f = Fixture()
        val lo = "127.0.0.1"
        repeat(10) {
            assertEquals(FailureOutcome.ExemptLoopback, f.blacklist.recordLoginFailure(lo))
        }
        assertNull(f.blacklist.checkBlocked(lo, false))
        assertTrue(f.persisted.isEmpty())
        // 其它回环形式同样豁免：127.0.0.0/8、::1、IPv4-mapped 回环。
        assertEquals(FailureOutcome.ExemptLoopback, f.blacklist.recordLoginFailure("127.255.0.1"))
        assertEquals(FailureOutcome.ExemptLoopback, f.blacklist.recordLoginFailure("0:0:0:0:0:0:0:1"))
        assertEquals(FailureOutcome.ExemptLoopback, f.blacklist.recordLoginFailure("::ffff:127.0.0.1"))
        assertEquals(FailureOutcome.ExemptLoopback, f.blacklist.recordLoginFailure("::1"))

        val updated = f.blacklist
            .updateSettings(buildJsonObject { put("exemptLoopback", false); put("maxFailures", 2) })
            .getOrThrow()
        assertFalse(updated.exemptLoopback)
        assertEquals(2, updated.maxFailures)

        assertEquals(FailureOutcome.Recorded(1, 1), f.blacklist.recordLoginFailure(lo))
        assertEquals(FailureOutcome.Banned(5, 1), f.blacklist.recordLoginFailure(lo))
        assertNotNull(f.blacklist.checkBlocked(lo, false))
    }

    @Test
    fun autoBanProgressiveStrikesAndScopeBehavior() {
        val f = Fixture()
        f.blacklist.updateSettings(
            buildJsonObject {
                put("maxFailures", 2)
                put("banMinutes", 5)
                put("progressive", true)
            },
        ).getOrThrow()
        val ip = "203.0.113.10"
        assertEquals(FailureOutcome.Recorded(1, 1), f.blacklist.recordLoginFailure(ip))
        assertEquals(FailureOutcome.Banned(5, 1), f.blacklist.recordLoginFailure(ip))

        val blocked = f.blacklist.checkBlocked(ip, false)!!
        assertEquals(ip, blocked.ip)
        assertEquals(IpBanSource.Auto, blocked.source)
        assertEquals("连续登录失败 2 次", blocked.reason)
        assertEquals(1, blocked.strikes)
        assertEquals(f.now, blocked.expiresAt!! - 5 * 60_000L)
        assertEquals(300L, blocked.remainingSeconds)
        // 默认 scope = panel：只拦管理面板路由，不拦模型转发路由。
        assertNull(f.blacklist.checkBlocked(ip, true))

        // scope 改为 all 后网关路由也拦。
        f.blacklist.updateSettings(buildJsonObject { put("scope", "all") }).getOrThrow()
        assertNotNull(f.blacklist.checkBlocked(ip, true))

        // 模拟到期：时间推进越过第一次 5 分钟封禁，递增计数仍在 24h 窗口内。
        f.now += 5 * 60_000L + 1
        assertEquals(FailureOutcome.Recorded(1, 1), f.blacklist.recordLoginFailure(ip))
        assertEquals(FailureOutcome.Banned(15, 2), f.blacklist.recordLoginFailure(ip))
        val escalated = f.blacklist.checkBlocked(ip, false)!!
        assertEquals("连续登录失败 2 次（第 2 次递增封禁）", escalated.reason)
        assertEquals(2, escalated.strikes)
        assertEquals(900L, escalated.remainingSeconds)

        // 手动解封清空条目、失败与递增计数 → 下一次自动封禁回到第 1 次（5 分钟）。
        assertTrue(f.blacklist.unbanIp("203.0.113.10").getOrThrow())
        assertNull(f.blacklist.checkBlocked(ip, false))
        assertEquals(FailureOutcome.Recorded(1, 1), f.blacklist.recordLoginFailure(ip))
        assertEquals(FailureOutcome.Banned(5, 1), f.blacklist.recordLoginFailure(ip))
    }

    @Test
    fun manualBanPreventsSelfLockoutAndSupportsPermanent() {
        val f = Fixture()
        val me = "198.51.100.2"
        val selfBan = f.blacklist.banIp("198.51.100.2", null, null, me)
        assertTrue(selfBan.isFailure)
        assertEquals("不能封禁当前正在使用的 IP 地址", selfBan.exceptionOrNull()!!.message)

        val entry = f.blacklist.banIp("::ffff:198.51.100.9", null, "扫描器", me).getOrThrow()
        assertEquals("198.51.100.9", entry.ip)
        assertEquals(IpBanSource.Manual, entry.source)
        assertEquals("扫描器", entry.reason)
        assertEquals(0, entry.strikes)
        assertNull(entry.expiresAt)

        // 以 IPv4-mapped 形式查询归一化后的 IPv4 封禁条目。
        val blocked = f.blacklist.checkBlocked("::ffff:198.51.100.9", false)!!
        assertEquals("198.51.100.9", blocked.ip)
        assertEquals(IpBanSource.Manual, blocked.source)
        assertNull(blocked.remainingSeconds)
        assertNull(blocked.expiresAt)
        assertEquals("当前 IP 已被管理员永久封禁", formatBlockedMessage(blocked))

        assertEquals(1, f.blacklist.clearAll())
        assertNull(f.blacklist.checkBlocked("198.51.100.9", false))
    }

    // ------------------------------------------------------------------
    // 手动封禁 / 解封 / 清空细节
    // ------------------------------------------------------------------

    @Test
    fun banDurationValidationAndReasonSanitization() {
        val f = Fixture()
        val tooLong = f.blacklist.banIp("203.0.113.7", 43_201L)
        assertEquals("封禁时长不能超过 43200 分钟", tooLong.exceptionOrNull()!!.message)
        assertNull(f.blacklist.checkBlocked("203.0.113.7", false))
        assertEquals(0, f.blacklist.snapshot()["entries"]!!.jsonArray.size)

        // 0 / 负数 / null 都是永久封禁（对应上游 Option<u64> 的 None | Some(0)）。
        assertNull(f.blacklist.banIp("203.0.113.8", 0L).getOrThrow().expiresAt)
        assertNull(f.blacklist.banIp("203.0.113.9", -5L).getOrThrow().expiresAt)

        // 空白原因回落到默认文案。
        val blankReason = f.blacklist.banIp("203.0.113.10", 10L, "   ").getOrThrow()
        assertEquals("管理员手动封禁", blankReason.reason)
        assertEquals(f.now + 600_000L, blankReason.expiresAt)

        // 原因去首尾空白。
        assertEquals("测试", f.blacklist.banIp("203.0.113.11", 10L, "  测试  ").getOrThrow().reason)

        // 原因截断到 120 个 Unicode 码点（Rust chars().take(120)）。
        assertEquals(120, f.blacklist.banIp("203.0.113.12", null, "a".repeat(200)).getOrThrow().reason.length)
        val emojiCut = f.blacklist.banIp("203.0.113.13", null, "😀".repeat(130)).getOrThrow().reason
        assertEquals(120, emojiCut.codePointCount(0, emojiCut.length))
        assertEquals(240, emojiCut.length)
        assertEquals("😀".repeat(120), emojiCut)

        // 43200 分钟是允许的上界。
        val max = f.blacklist.banIp("203.0.113.14", 43_200L).getOrThrow()
        assertEquals(f.now + 43_200L * 60_000L, max.expiresAt)

        // ip 文本首尾空白会被 trim。
        assertEquals("203.0.113.15", f.blacklist.banIp("  203.0.113.15  ", 5L).getOrThrow().ip)
    }

    @Test
    fun manualBanRequesterComparisonUsesNormalizedIp() {
        val f = Fixture()
        // mapped 形式的本机地址与 IPv4 形式比较时视为同一个 IP。
        val r = f.blacklist.banIp("198.51.100.9", 10L, null, "::ffff:198.51.100.9")
        assertEquals("不能封禁当前正在使用的 IP 地址", r.exceptionOrNull()!!.message)
        // 不同 IP 不受影响。
        assertTrue(f.blacklist.banIp("198.51.100.10", 10L, null, "198.51.100.9").isSuccess)
    }

    @Test
    fun manualBanOverridesEntryKeepsStrikesAndClearsFailures() {
        val f = Fixture()
        f.blacklist.updateSettings(buildJsonObject { put("maxFailures", 1); put("banMinutes", 5) }).getOrThrow()
        val ip = "203.0.113.70"
        assertEquals(FailureOutcome.Banned(5, 1), f.blacklist.recordLoginFailure(ip))

        val manual = f.blacklist.banIp(ip, 10L, "人工复核").getOrThrow()
        assertEquals(IpBanSource.Manual, manual.source)
        assertEquals(0, manual.strikes)
        assertEquals(f.now + 600_000L, manual.expiresAt)
        val blocked = f.blacklist.checkBlocked(ip, false)!!
        assertEquals(IpBanSource.Manual, blocked.source)
        assertEquals("人工复核", blocked.reason)
        assertEquals(600L, blocked.remainingSeconds)

        // 手动封禁不改递增记录：10 分钟到期后再次触发自动封禁，strikes 由 1 → 2（5 → 15 分钟）。
        f.now += 600_000L + 1
        assertEquals(FailureOutcome.Banned(15, 2), f.blacklist.recordLoginFailure(ip))

        // 手动封禁清空失败计数：2 次失败（阈值 3）后手动封禁，到期后计数从 1 重新开始。
        val g = Fixture()
        g.blacklist.updateSettings(buildJsonObject { put("maxFailures", 3); put("banMinutes", 5) }).getOrThrow()
        val ip2 = "203.0.113.71"
        assertEquals(FailureOutcome.Recorded(1, 2), g.blacklist.recordLoginFailure(ip2))
        assertEquals(FailureOutcome.Recorded(2, 1), g.blacklist.recordLoginFailure(ip2))
        g.blacklist.banIp(ip2, 10L).getOrThrow()
        g.now += 600_000L + 1
        assertNull(g.blacklist.checkBlocked(ip2, false))
        assertEquals(FailureOutcome.Recorded(1, 2), g.blacklist.recordLoginFailure(ip2))
    }

    @Test
    fun unbanBehavior() {
        val f = Fixture()
        // 不存在的 IP：返回 false 且不持久化。
        assertFalse(f.blacklist.unbanIp("203.0.113.80").getOrThrow())
        assertTrue(f.persisted.isEmpty())

        f.blacklist.updateSettings(buildJsonObject { put("maxFailures", 1) }).getOrThrow()
        val ip = "203.0.113.80"
        f.blacklist.recordLoginFailure(ip)
        val before = f.persisted.size
        assertTrue(f.blacklist.unbanIp(ip).getOrThrow())
        assertNull(f.blacklist.checkBlocked(ip, false))
        assertEquals(before + 1, f.persisted.size)

        // mapped 查询形式能解掉 IPv4 条目。
        f.blacklist.recordLoginFailure(ip)
        assertTrue(f.blacklist.unbanIp("::ffff:203.0.113.80").getOrThrow())
        assertNull(f.blacklist.checkBlocked(ip, false))

        // 封禁到期被清理后仅剩递增记录：返回 false，但会清掉递增记录并持久化。
        f.blacklist.recordLoginFailure(ip) // 新一轮 Banned(5, 1)
        f.now += 5 * 60_000L + 1
        assertNull(f.blacklist.checkBlocked(ip, false)) // 清掉到期条目，递增记录仍在
        val beforeStrikeOnly = f.persisted.size
        assertFalse(f.blacklist.unbanIp(ip).getOrThrow())
        assertEquals(beforeStrikeOnly + 1, f.persisted.size)
        // 递增记录已清：下一次自动封禁回到第 1 次。
        assertEquals(FailureOutcome.Banned(5, 1), f.blacklist.recordLoginFailure(ip))
    }

    @Test
    fun clearAllClearsEntriesFailuresAndStrikesAndPersists() {
        val f = Fixture()
        assertEquals(0, f.blacklist.clearAll())
        assertEquals(1, f.persisted.size) // 上游 clear_all 无条件 persist
        val clearedEmpty = Json.parseToJsonElement(f.persisted.last()).jsonObject
        assertTrue(clearedEmpty["entries"]!!.jsonArray.isEmpty())
        assertTrue(clearedEmpty["strikes"]!!.jsonObject.isEmpty())

        f.blacklist.updateSettings(buildJsonObject { put("maxFailures", 2) }).getOrThrow()
        val ip = "203.0.113.81"
        f.blacklist.recordLoginFailure(ip) // 1 次失败（内存）
        f.blacklist.banIp("203.0.113.82", null).getOrThrow()
        val before = f.persisted.size
        assertEquals(1, f.blacklist.clearAll())
        assertEquals(before + 1, f.persisted.size)
        assertNull(f.blacklist.checkBlocked("203.0.113.82", false))
        // 失败计数被清：下一次失败从 1 开始。
        assertEquals(FailureOutcome.Recorded(1, 1), f.blacklist.recordLoginFailure(ip))
    }

    // ------------------------------------------------------------------
    // 设置更新
    // ------------------------------------------------------------------

    @Test
    fun updateSettingsAppliesValidFieldsAndRejectsOutOfRange() {
        val f = Fixture()
        val ok = f.blacklist.updateSettings(
            buildJsonObject {
                put("maxFailures", 3)
                put("banMinutes", 10)
                put("progressive", false)
                put("scope", " ALL ")
                put("exemptLoopback", false)
                put("enabled", false)
            },
        ).getOrThrow()
        assertEquals(
            IpBlacklistSettings(
                enabled = false,
                maxFailures = 3,
                banMinutes = 10L,
                progressive = false,
                scope = IpBanScope.All,
                exemptLoopback = false,
            ),
            ok,
        )
        assertEquals(ok, f.blacklist.getSettings())
        assertEquals(1, f.persisted.size)

        assertEquals(
            "连续失败次数必须在 1–100 之间",
            f.blacklist.updateSettings(buildJsonObject { put("maxFailures", 0) }).exceptionOrNull()!!.message,
        )
        assertEquals(
            "连续失败次数必须在 1–100 之间",
            f.blacklist.updateSettings(buildJsonObject { put("maxFailures", 101) }).exceptionOrNull()!!.message,
        )
        assertEquals(
            "基础封禁时长必须在 1–43200 分钟之间",
            f.blacklist.updateSettings(buildJsonObject { put("banMinutes", 0) }).exceptionOrNull()!!.message,
        )
        assertEquals(
            "基础封禁时长必须在 1–43200 分钟之间",
            f.blacklist.updateSettings(buildJsonObject { put("banMinutes", 43_201) }).exceptionOrNull()!!.message,
        )
        assertEquals(
            "封禁范围只能选择 panel 或 all",
            f.blacklist.updateSettings(buildJsonObject { put("scope", "gateway") }).exceptionOrNull()!!.message,
        )
        assertEquals(ok, f.blacklist.getSettings())
        assertEquals(1, f.persisted.size) // 失败的更新不改状态、不持久化

        // 同一 payload 里先出现合法字段、后出现非法字段：整体失败且合法字段也不生效。
        // 注意 banMinutes 的合法区间是 1..=43200（上游 MAX_BAN_MINUTES），999 是合法值，不能当非法样本；
        // 这里用 43_201（= MAX_BAN_MINUTES + 1）。
        val overLimit = f.blacklist.updateSettings(
            buildJsonObject { put("maxFailures", 9); put("banMinutes", 43_201) },
        )
        assertTrue(overLimit.isFailure)
        assertEquals(
            "基础封禁时长必须在 1–43200 分钟之间",
            overLimit.exceptionOrNull()!!.message,
        )
        assertEquals(ok, f.blacklist.getSettings())
        assertEquals(1, f.persisted.size)

        // 对照：999 分钟在合法区间内，整包生效（maxFailures=9, banMinutes=999）——上游无 999 上限。
        val withNineNineNine = f.blacklist.updateSettings(
            buildJsonObject { put("maxFailures", 9); put("banMinutes", 999) },
        ).getOrThrow()
        assertEquals(9, withNineNineNine.maxFailures)
        assertEquals(999L, withNineNineNine.banMinutes)
        assertEquals(2, f.persisted.size)
        // 恢复为 ok，供后续边界断言对照。
        f.blacklist.updateSettings(buildJsonObject { put("maxFailures", 3); put("banMinutes", 10) }).getOrThrow()
        assertEquals(ok, f.blacklist.getSettings())
        assertEquals(3, f.persisted.size)

        // 边界值本身合法。
        val bounds = f.blacklist.updateSettings(buildJsonObject { put("maxFailures", 100); put("banMinutes", 43_200) }).getOrThrow()
        assertEquals(100, bounds.maxFailures)
        assertEquals(43_200L, bounds.banMinutes)
        assertEquals(4, f.persisted.size)
    }

    @Test
    fun updateSettingsIgnoresWrongTypedFieldsLikeSerdeAccessors() {
        val f = Fixture()
        val initial = f.blacklist.getSettings()
        val ignored = f.blacklist.updateSettings(
            buildJsonObject {
                put("maxFailures", "7") // 字符串 → as_u64 为 None
                put("banMinutes", 2.5) // 小数 → as_u64 为 None
                put("enabled", "true") // 字符串 → as_bool 为 None
                put("scope", 1) // 非字符串 → as_str 为 None
                put("progressive", JsonNull)
                put("exemptLoopback", 0)
                put("unknownField", "x")
            },
        ).getOrThrow()
        assertEquals(initial, ignored)
        assertEquals(initial, f.blacklist.getSettings())
        // 上游 update_settings 即使字段全部被忽略也会赋值并 persist 一次。
        assertEquals(1, f.persisted.size)

        // 字段名区分大小写，snake_case 键不生效。
        val ignoredSnake = f.blacklist.updateSettings(
            buildJsonObject {
                put("max_failures", 9)
                put("ban_minutes", 99)
                put("exempt_loopback", false)
            },
        ).getOrThrow()
        assertEquals(initial, ignoredSnake)
    }

    // ------------------------------------------------------------------
    // 到期 / 窗口 / 禁用
    // ------------------------------------------------------------------

    @Test
    fun disabledStopsNewBansButKeepsExistingBan() {
        val f = Fixture()
        f.blacklist.updateSettings(buildJsonObject { put("maxFailures", 1); put("banMinutes", 5) }).getOrThrow()
        assertEquals(FailureOutcome.Banned(5, 1), f.blacklist.recordLoginFailure("203.0.113.20"))

        f.blacklist.updateSettings(buildJsonObject { put("enabled", false) }).getOrThrow()
        // 关闭防爆破不会解除已有封禁（上游 check_blocked 不读 enabled）。
        assertNotNull(f.blacklist.checkBlocked("203.0.113.20", false))
        // 新失败不再计数、不触发封禁。
        assertEquals(FailureOutcome.Disabled, f.blacklist.recordLoginFailure("203.0.113.21"))
        assertEquals(FailureOutcome.Disabled, f.blacklist.recordLoginFailure("203.0.113.21"))
        assertNull(f.blacklist.checkBlocked("203.0.113.21", false))
    }

    @Test
    fun expiryBoundariesAndPrunePersistence() {
        val f = Fixture()
        val ip = "203.0.113.30"
        f.blacklist.banIp(ip, 1L).getOrThrow() // 到期时间 = now + 60_000
        val persistedAfterBan = f.persisted.size

        f.now += 59_999L
        val alive = f.blacklist.checkBlocked(ip, false)!!
        assertEquals(1L, alive.remainingSeconds)
        assertEquals("当前 IP 已被封禁，请 1 秒后再试", formatBlockedMessage(alive))
        assertEquals(persistedAfterBan, f.persisted.size) // 未清理 → 不持久化

        f.now += 1L // 恰好到 expiresAt：expires_at <= now 即过期
        assertNull(f.blacklist.checkBlocked(ip, false))
        assertEquals(persistedAfterBan + 1, f.persisted.size) // check_blocked 在清理后持久化
        val last = Json.parseToJsonElement(f.persisted.last()).jsonObject
        assertTrue(last["entries"]!!.jsonArray.isEmpty())

        // snapshot 也会清理并持久化。
        f.blacklist.banIp(ip, 1L).getOrThrow()
        f.now += 60_000L
        val beforeSnapshot = f.persisted.size
        val snap = f.blacklist.snapshot()
        assertTrue(snap["entries"]!!.jsonArray.isEmpty())
        assertEquals(beforeSnapshot + 1, f.persisted.size)
    }

    @Test
    fun remainingSecondsRoundsUpToWholeSecondsAndMinutes() {
        val f = Fixture()
        val t0 = f.now
        val ip = "203.0.113.31"
        f.blacklist.banIp(ip, 5L).getOrThrow() // expiresAt = t0 + 300_000

        f.now = t0
        assertEquals(300L, f.blacklist.checkBlocked(ip, false)!!.remainingSeconds)
        f.now = t0 + 1 // 299_999 ms 剩余 → 向上取整 300 秒
        assertEquals(300L, f.blacklist.checkBlocked(ip, false)!!.remainingSeconds)
        f.now = t0 + 60_001 // 239_999 ms 剩余 → 240 秒
        val fourMinutes = f.blacklist.checkBlocked(ip, false)!!
        assertEquals(240L, fourMinutes.remainingSeconds)
        assertEquals("当前 IP 已被封禁，请 4 分钟后再试", formatBlockedMessage(fourMinutes))
        f.now = t0 + 240_001 // 59_999 ms 剩余 → 60 秒 → 1 分钟
        val oneMinute = f.blacklist.checkBlocked(ip, false)!!
        assertEquals(60L, oneMinute.remainingSeconds)
        assertEquals("当前 IP 已被封禁，请 1 分钟后再试", formatBlockedMessage(oneMinute))
        f.now = t0 + 240_000 // 恰好 60_000 ms 剩余 → 60 秒 → 1 分钟（60 分钟边界）
        assertEquals(60L, f.blacklist.checkBlocked(ip, false)!!.remainingSeconds)
        f.now = t0 + 239_001 // 60_999 ms 剩余 → 61 秒 → 2 分钟
        val twoMinutes = f.blacklist.checkBlocked(ip, false)!!
        assertEquals(61L, twoMinutes.remainingSeconds)
        assertEquals("当前 IP 已被封禁，请 2 分钟后再试", formatBlockedMessage(twoMinutes))
        f.now = t0 + 299_999 // 1 ms 剩余 → 1 秒
        val oneSecond = f.blacklist.checkBlocked(ip, false)!!
        assertEquals(1L, oneSecond.remainingSeconds)
        assertEquals("当前 IP 已被封禁，请 1 秒后再试", formatBlockedMessage(oneSecond))
    }

    @Test
    fun formatBlockedMessageBoundaries() {
        fun info(seconds: Long?) = BlockedInfo(
            ip = "203.0.113.10",
            source = IpBanSource.Auto,
            reason = "x",
            expiresAt = null,
            remainingSeconds = seconds,
            strikes = 1,
        )
        assertEquals("当前 IP 已被管理员永久封禁", formatBlockedMessage(info(null)))
        assertEquals("当前 IP 已被封禁，请 1 秒后再试", formatBlockedMessage(info(0)))
        assertEquals("当前 IP 已被封禁，请 1 秒后再试", formatBlockedMessage(info(1)))
        assertEquals("当前 IP 已被封禁，请 59 秒后再试", formatBlockedMessage(info(59)))
        assertEquals("当前 IP 已被封禁，请 1 分钟后再试", formatBlockedMessage(info(60)))
        assertEquals("当前 IP 已被封禁，请 2 分钟后再试", formatBlockedMessage(info(61)))
        assertEquals("当前 IP 已被封禁，请 5 分钟后再试", formatBlockedMessage(info(300)))
    }

    @Test
    fun strikeWindowBoundaryAt24Hours() {
        // 恰好 24h（elapsed == WINDOW）仍计入递增。
        val f = Fixture()
        f.blacklist.updateSettings(buildJsonObject { put("maxFailures", 1); put("banMinutes", 5) }).getOrThrow()
        val ip = "203.0.113.40"
        assertEquals(FailureOutcome.Banned(5, 1), f.blacklist.recordLoginFailure(ip))
        f.now += 24L * 3600L * 1000L
        assertNull(f.blacklist.checkBlocked(ip, false)) // 封禁早已过期；递增记录在窗口边界保留
        assertEquals(FailureOutcome.Banned(15, 2), f.blacklist.recordLoginFailure(ip))

        // 超过 24h 1ms：递增记录被丢弃，重新从第 1 次开始。
        val g = Fixture()
        g.blacklist.updateSettings(buildJsonObject { put("maxFailures", 1); put("banMinutes", 5) }).getOrThrow()
        val ip2 = "203.0.113.41"
        assertEquals(FailureOutcome.Banned(5, 1), g.blacklist.recordLoginFailure(ip2))
        g.now += 24L * 3600L * 1000L + 1
        assertNull(g.blacklist.checkBlocked(ip2, false))
        assertEquals(FailureOutcome.Banned(5, 1), g.blacklist.recordLoginFailure(ip2))
    }

    @Test
    fun nonProgressiveDoesNotEscalateButStillWritesStrikeRecord() {
        val f = Fixture()
        f.blacklist.updateSettings(buildJsonObject { put("maxFailures", 1); put("progressive", false) }).getOrThrow()
        val ip = "203.0.113.50"
        assertEquals(FailureOutcome.Banned(5, 1), f.blacklist.recordLoginFailure(ip))
        val blocked = f.blacklist.checkBlocked(ip, false)!!
        assertEquals("连续登录失败 1 次", blocked.reason)
        assertEquals(1, blocked.strikes)
        assertTrue(f.blacklist.unbanIp(ip).getOrThrow())
        assertEquals(FailureOutcome.Banned(5, 1), f.blacklist.recordLoginFailure(ip))

        // 非递增模式的封禁同样写入 strikes=1 记录；窗口内切回递增模式后下一次按 15 分钟递增。
        val g = Fixture()
        g.blacklist.updateSettings(buildJsonObject { put("maxFailures", 1); put("progressive", false) }).getOrThrow()
        val ip2 = "203.0.113.51"
        assertEquals(FailureOutcome.Banned(5, 1), g.blacklist.recordLoginFailure(ip2))
        g.now += 5 * 60_000L // 封禁恰好到期，24h 窗口内的递增记录仍在
        g.blacklist.updateSettings(buildJsonObject { put("progressive", true) }).getOrThrow()
        assertEquals(FailureOutcome.Banned(15, 2), g.blacklist.recordLoginFailure(ip2))
    }

    @Test
    fun clearLoginFailuresResetsCountersButKeepsActiveBan() {
        val f = Fixture()
        f.blacklist.updateSettings(buildJsonObject { put("maxFailures", 3); put("banMinutes", 5) }).getOrThrow()
        val ip = "203.0.113.60"
        assertEquals(FailureOutcome.Recorded(1, 2), f.blacklist.recordLoginFailure(ip))
        assertEquals(FailureOutcome.Recorded(2, 1), f.blacklist.recordLoginFailure(ip))
        val beforeClear = f.persisted.size
        f.blacklist.clearLoginFailures(ip) // 尚无递增记录 → 不持久化
        assertEquals(beforeClear, f.persisted.size)
        assertEquals(FailureOutcome.Recorded(1, 2), f.blacklist.recordLoginFailure(ip))
        assertEquals(FailureOutcome.Recorded(2, 1), f.blacklist.recordLoginFailure(ip))
        assertEquals(FailureOutcome.Banned(5, 1), f.blacklist.recordLoginFailure(ip))

        val afterBan = f.persisted.size
        f.blacklist.clearLoginFailures(ip) // 移除递增记录 → 持久化；封禁条目保留
        assertEquals(afterBan + 1, f.persisted.size)
        assertNotNull(f.blacklist.checkBlocked(ip, false))

        // 封禁到期后，递增记录已被清 → 下一轮仍是 5 分钟 / strikes 1。
        f.now += 5 * 60_000L
        assertEquals(FailureOutcome.Recorded(1, 2), f.blacklist.recordLoginFailure(ip))
        assertEquals(FailureOutcome.Recorded(2, 1), f.blacklist.recordLoginFailure(ip))
        assertEquals(FailureOutcome.Banned(5, 1), f.blacklist.recordLoginFailure(ip))
    }

    // ------------------------------------------------------------------
    // IP 解析 / 规范化
    // ------------------------------------------------------------------

    @Test
    fun normalizeIpCanonicalizesIpv4Ipv6AndMappedAddresses() {
        assertEquals("203.0.113.10", normalizeIp("203.0.113.10"))
        assertEquals("0.0.0.0", normalizeIp("0.0.0.0"))
        assertEquals("255.255.255.255", normalizeIp("255.255.255.255"))
        assertEquals("198.51.100.9", normalizeIp("::ffff:198.51.100.9"))
        assertEquals("198.51.100.9", normalizeIp("::FFFF:198.51.100.9"))
        assertEquals("0.0.0.0", normalizeIp("::ffff:0.0.0.0"))
        assertEquals("2001:db8::1", normalizeIp("2001:0DB8:0000:0000:0000:0000:0000:0001"))
        assertEquals("2001:db8::1", normalizeIp("2001:db8:0:0:0:0:0:1"))
        assertEquals("::1", normalizeIp("0:0:0:0:0:0:0:1"))
        assertEquals("::", normalizeIp("::"))
        assertEquals("2001:db8::", normalizeIp("2001:db8::"))
        assertEquals("::1", normalizeIp("::1"))
        assertEquals("1::", normalizeIp("1::"))
        // 并列最长零段取最左。
        assertEquals("fe80::1:0:0:1", normalizeIp("fe80:0:0:0:1:0:0:1"))
        assertEquals("1:2:3:4:5:6:7:8", normalizeIp("1:2:3:4:5:6:7:8"))
        assertEquals("1:2:3:4:5:6:7:8", normalizeIp("0001:0002:0003:0004:0005:0006:0007:0008"))
        // 单段零不压缩。
        assertEquals("2001:db8:0:1:1:1:1:1", normalizeIp("2001:db8:0:1:1:1:1:1"))
    }

    @Test
    fun invalidIpTextsAreRejected() {
        val bad = listOf(
            "",
            "not-an-ip",
            "256.1.1.1",
            "1.2.3",
            "01.2.3.4",
            "1.2.3.4.5",
            "1.2.3.4 ",
            " 1.2.3.4",
            "192.168.001.1",
            ":::",
            "1::2::3",
            "1:2:3:4:5:6:7:8::",
            "1::2:3:4:5:6:7:8",
            "12345::1",
            "gggg::1",
            "fe80::1%eth0",
            "1:2:3:4:5:6:7",
            "1.2.3.4::",
        )
        for (text in bad) {
            assertNull("expected invalid: [$text]", normalizeIp(text))
        }
    }

    @Test
    fun invalidIpInputsToCoreMethodsAreSafeNoOps() {
        val f = Fixture()
        assertNull(f.blacklist.checkBlocked("not-an-ip", false))
        assertEquals(FailureOutcome.Disabled, f.blacklist.recordLoginFailure("not-an-ip"))
        f.blacklist.clearLoginFailures("not-an-ip")
        assertTrue(f.persisted.isEmpty())

        assertEquals(
            "请输入有效的 IPv4 或 IPv6 地址",
            f.blacklist.banIp("not-an-ip").exceptionOrNull()!!.message,
        )
        assertEquals(
            "请输入有效的 IPv4 或 IPv6 地址",
            f.blacklist.unbanIp("").exceptionOrNull()!!.message,
        )
        // 错误文案优先于时长 / 自锁检查前的解析错误。
        assertEquals(
            "请输入有效的 IPv4 或 IPv6 地址",
            f.blacklist.banIp("not-an-ip", 999_999L, null, "not-an-ip").exceptionOrNull()!!.message,
        )
        assertTrue(f.persisted.isEmpty())
    }

    // ------------------------------------------------------------------
    // 持久化接缝
    // ------------------------------------------------------------------

    @Test
    fun persistedJsonMatchesUpstreamShapeAndRestoresEquivalentState() {
        val f = Fixture()
        f.blacklist.updateSettings(
            buildJsonObject {
                put("maxFailures", 2)
                put("banMinutes", 5)
                put("scope", "all")
                put("exemptLoopback", false)
            },
        ).getOrThrow()
        val ip = "203.0.113.10"
        assertEquals(FailureOutcome.Recorded(1, 1), f.blacklist.recordLoginFailure(ip))
        assertEquals(FailureOutcome.Banned(5, 1), f.blacklist.recordLoginFailure(ip))

        val saved = Json.parseToJsonElement(f.persisted.last()).jsonObject
        assertEquals(setOf("settings", "entries", "strikes"), saved.keys)

        val settingsJson = saved["settings"]!!.jsonObject
        assertEquals(
            setOf("enabled", "maxFailures", "banMinutes", "progressive", "scope", "exemptLoopback"),
            settingsJson.keys,
        )
        assertEquals("all", settingsJson["scope"]!!.jsonPrimitive.content)
        assertEquals(false, settingsJson["exemptLoopback"]!!.jsonPrimitive.booleanOrNull)
        assertEquals(2L, settingsJson["maxFailures"]!!.jsonPrimitive.longOrNull)

        val savedEntry = saved["entries"]!!.jsonArray.single().jsonObject
        assertEquals(setOf("ip", "source", "reason", "bannedAt", "expiresAt", "strikes"), savedEntry.keys)
        assertEquals(ip, savedEntry["ip"]!!.jsonPrimitive.content)
        assertEquals("auto", savedEntry["source"]!!.jsonPrimitive.content)
        assertEquals("连续登录失败 2 次", savedEntry["reason"]!!.jsonPrimitive.content)
        assertEquals(f.now, savedEntry["bannedAt"]!!.jsonPrimitive.longOrNull)
        assertEquals(f.now + 300_000L, savedEntry["expiresAt"]!!.jsonPrimitive.longOrNull)
        assertEquals(1L, savedEntry["strikes"]!!.jsonPrimitive.longOrNull)

        val savedStrike = saved["strikes"]!!.jsonObject[ip]!!.jsonObject
        assertEquals(setOf("strikes", "lastBannedAt"), savedStrike.keys)
        assertEquals(1L, savedStrike["strikes"]!!.jsonPrimitive.longOrNull)
        assertEquals(f.now, savedStrike["lastBannedAt"]!!.jsonPrimitive.longOrNull)

        // 新实例载入同一份文本：设置、封禁信息、递增计数完全等价。
        val g = Fixture(start = f.now)
        g.blacklist.load(f.persisted.last())
        assertTrue(g.persisted.isEmpty()) // 上游 load 本身不 persist
        assertEquals(f.blacklist.getSettings(), g.blacklist.getSettings())
        assertEquals(f.blacklist.checkBlocked(ip, false), g.blacklist.checkBlocked(ip, false))
        assertNotNull(g.blacklist.checkBlocked(ip, true)) // scope=all 已恢复

        // 递增计数已恢复：封禁到期后再次自动封禁升级为 15 分钟 / strikes 2。
        g.now += 5 * 60_000L
        assertNull(g.blacklist.checkBlocked(ip, false))
        assertEquals(FailureOutcome.Recorded(1, 1), g.blacklist.recordLoginFailure(ip))
        assertEquals(FailureOutcome.Banned(15, 2), g.blacklist.recordLoginFailure(ip))
    }

    @Test
    fun persistSortsEntriesByBannedAtDescThenIpAsc() {
        val f = Fixture()
        val base = f.now
        f.blacklist.banIp("203.0.113.30", null).getOrThrow()
        f.now = base + 1000
        f.blacklist.banIp("203.0.113.20", null).getOrThrow()
        f.now = base + 1000
        f.blacklist.banIp("203.0.113.10", null).getOrThrow()

        val entries = Json.parseToJsonElement(f.persisted.last()).jsonObject["entries"]!!.jsonArray
        assertEquals(
            listOf("203.0.113.10", "203.0.113.20", "203.0.113.30"),
            entries.map { it.jsonObject["ip"]!!.jsonPrimitive.content },
        )
    }

    @Test
    fun loadDropsExpiredEntriesDropsStaleStrikesAndNormalizesKeys() {
        val f = Fixture()
        val raw = """
            {"settings":{"enabled":true,"maxFailures":200,"banMinutes":0,"progressive":true,"scope":"panel","exemptLoopback":true},
             "entries":[
               {"ip":"::ffff:203.0.113.10","source":"auto","reason":"mapped","bannedAt":${f.now - 1000},"expiresAt":${f.now + 60_000},"strikes":1},
               {"ip":"203.0.113.11","source":"manual","reason":"expired","bannedAt":${f.now - 10_000},"expiresAt":${f.now - 1},"strikes":0},
               {"ip":"203.0.113.12","source":"manual","reason":"permanent","bannedAt":${f.now - 10_000},"expiresAt":null},
               {"ip":"not-an-ip","source":"manual","reason":"bad","bannedAt":0,"expiresAt":null,"strikes":0}
             ],
             "strikes":{
               "::ffff:203.0.113.10":{"strikes":2,"lastBannedAt":${f.now - 1000}},
               "bogus":{"strikes":1,"lastBannedAt":${f.now}}
             }}
        """.trimIndent()
        f.blacklist.load(raw)

        val settings = f.blacklist.getSettings()
        assertEquals(100, settings.maxFailures) // normalized 钳制 200 → 100
        assertEquals(1L, settings.banMinutes) // normalized 钳制 0 → 1

        // mapped key 被规范化并重写 entry.ip。
        val mapped = f.blacklist.checkBlocked("::ffff:203.0.113.10", false)!!
        assertEquals("203.0.113.10", mapped.ip)
        assertEquals("mapped", mapped.reason)
        assertNotNull(f.blacklist.checkBlocked("203.0.113.10", false))
        // 已过期条目被丢弃；永久条目保留；坏 IP 跳过；缺失 strikes 默认 0。
        assertNull(f.blacklist.checkBlocked("203.0.113.11", false))
        val permanent = f.blacklist.checkBlocked("203.0.113.12", false)!!
        assertNull(permanent.remainingSeconds)
        assertEquals(0, permanent.strikes)
        val snapIps = f.blacklist.snapshot()["entries"]!!.jsonArray.map { it.jsonObject["ip"]!!.jsonPrimitive.content }
        assertFalse(snapIps.contains("203.0.113.11"))
        assertEquals(2, snapIps.size)

        // 载入后的持久化文本：mapped 条目的 ip 字段已重写为规范 IPv4。
        f.blacklist.updateSettings(buildJsonObject { put("enabled", true) }).getOrThrow()
        val entries = Json.parseToJsonElement(f.persisted.last()).jsonObject["entries"]!!.jsonArray
        assertTrue(entries.none { it.jsonObject["ip"]!!.jsonPrimitive.content.startsWith("::ffff:") })
        assertTrue(entries.none { it.jsonObject["ip"]!!.jsonPrimitive.content == "not-an-ip" })
    }

    @Test
    fun loadStrikeWindowFilteringAtBoundary() {
        val f = Fixture()
        val inside = "203.0.113.14"
        val outside = "203.0.113.15"
        val raw = """
            {"settings":{"maxFailures":1,"banMinutes":5,"progressive":true},
             "entries":[],
             "strikes":{
               "$inside":{"strikes":1,"lastBannedAt":${f.now - 86_400_000}},
               "$outside":{"strikes":1,"lastBannedAt":${f.now - 86_400_001}}
             }}
        """.trimIndent()
        f.blacklist.load(raw)
        // 恰好 24h 的记录保留 → 递增到 strikes 2 / 15 分钟。
        assertEquals(FailureOutcome.Banned(15, 2), f.blacklist.recordLoginFailure(inside))
        // 超过 24h 1ms 的记录丢弃 → 从 strikes 1 / 5 分钟开始。
        assertEquals(FailureOutcome.Banned(5, 1), f.blacklist.recordLoginFailure(outside))
    }

    @Test
    fun loadMalformedOrMissingDataFallsBackToDefaultsAndClearsMemory() {
        val f = Fixture()
        f.blacklist.updateSettings(buildJsonObject { put("maxFailures", 2); put("banMinutes", 10) }).getOrThrow()
        f.blacklist.banIp("203.0.113.90", 5L).getOrThrow()
        assertEquals(FailureOutcome.Recorded(1, 1), f.blacklist.recordLoginFailure("203.0.113.91"))

        f.blacklist.load("{not json")
        assertEquals(IpBlacklistSettings(), f.blacklist.getSettings())
        assertNull(f.blacklist.checkBlocked("203.0.113.90", false))
        // 内存中的失败计数被清：下一次失败从 1 开始（默认阈值 5）。
        assertEquals(FailureOutcome.Recorded(1, 4), f.blacklist.recordLoginFailure("203.0.113.91"))

        // 非法枚举值导致整份解析失败 → 默认值。
        val h = Fixture()
        h.blacklist.updateSettings(buildJsonObject { put("maxFailures", 9) }).getOrThrow()
        h.blacklist.load("""{"settings":{"scope":"bogus"}}""")
        assertEquals(IpBlacklistSettings(), h.blacklist.getSettings())

        // 缺失的持久化数据（None）→ 默认值并清空。
        val k = Fixture()
        k.blacklist.updateSettings(buildJsonObject { put("maxFailures", 7) }).getOrThrow()
        k.blacklist.load(null)
        assertEquals(IpBlacklistSettings(), k.blacklist.getSettings())
        assertEquals(0, k.blacklist.snapshot()["entries"]!!.jsonArray.size)

        // 未知字段忽略（serde 默认忽略未知字段）；缺失 settings 的子字段取默认值。
        val m = Fixture()
        m.blacklist.load("""{"settings":{"maxFailures":7,"futureField":true},"entries":[],"strikes":{},"extra":1}""")
        val loaded = m.blacklist.getSettings()
        assertEquals(7, loaded.maxFailures)
        assertEquals(IpBlacklistSettings().copy(maxFailures = 7), loaded)

        // 空对象 → 默认值。
        val n = Fixture()
        n.blacklist.load("{}")
        assertEquals(IpBlacklistSettings(), n.blacklist.getSettings())
    }

    // ------------------------------------------------------------------
    // snapshot 形态
    // ------------------------------------------------------------------

    @Test
    fun snapshotMatchesUpstreamShape() {
        val f = Fixture()
        f.blacklist.updateSettings(buildJsonObject { put("maxFailures", 2); put("banMinutes", 5) }).getOrThrow()
        val first = "203.0.113.100"
        val second = "203.0.113.101"
        assertEquals(FailureOutcome.Recorded(1, 1), f.blacklist.recordLoginFailure(first))
        f.now += 1000
        assertEquals(FailureOutcome.Banned(5, 1), f.blacklist.recordLoginFailure(first)) // bannedAt = now - 1000
        f.now += 1000
        f.blacklist.banIp(second, null, "永久").getOrThrow() // bannedAt = now

        val snap = f.blacklist.snapshot("::ffff:198.51.100.7")
        assertEquals(setOf("settings", "entries", "clientIp", "progressiveCapMinutes"), snap.keys)
        assertEquals("198.51.100.7", snap["clientIp"]!!.jsonPrimitive.content)
        assertEquals(PROGRESSIVE_CAP_MINUTES, snap["progressiveCapMinutes"]!!.jsonPrimitive.longOrNull)

        val entries = snap["entries"]!!.jsonArray
        assertEquals(2, entries.size)
        val newest = entries[0].jsonObject
        assertEquals(second, newest["ip"]!!.jsonPrimitive.content)
        assertEquals("manual", newest["source"]!!.jsonPrimitive.content)
        assertEquals("永久", newest["reason"]!!.jsonPrimitive.content)
        assertEquals(f.now, newest["bannedAt"]!!.jsonPrimitive.longOrNull)
        assertEquals(JsonNull, newest["expiresAt"])
        assertEquals(JsonNull, newest["remainingSeconds"])
        assertEquals(0L, newest["strikes"]!!.jsonPrimitive.longOrNull)
        assertEquals(setOf("ip", "source", "reason", "bannedAt", "expiresAt", "remainingSeconds", "strikes"), newest.keys)

        val older = entries[1].jsonObject
        assertEquals(first, older["ip"]!!.jsonPrimitive.content)
        assertEquals("auto", older["source"]!!.jsonPrimitive.content)
        assertEquals("连续登录失败 2 次", older["reason"]!!.jsonPrimitive.content)
        assertEquals(1L, older["strikes"]!!.jsonPrimitive.longOrNull)
        assertEquals(f.now - 1000 + 300_000L, older["expiresAt"]!!.jsonPrimitive.longOrNull)
        assertEquals(299L, older["remainingSeconds"]!!.jsonPrimitive.longOrNull)

        val settingsJson = snap["settings"]!!.jsonObject
        assertEquals(
            setOf("enabled", "maxFailures", "banMinutes", "progressive", "scope", "exemptLoopback"),
            settingsJson.keys,
        )
        assertEquals(2L, settingsJson["maxFailures"]!!.jsonPrimitive.longOrNull)
        assertEquals(5L, settingsJson["banMinutes"]!!.jsonPrimitive.longOrNull)
        assertEquals("panel", settingsJson["scope"]!!.jsonPrimitive.content)
        assertEquals(true, settingsJson["enabled"]!!.jsonPrimitive.booleanOrNull)

        // clientIp 缺省为 null；非法 clientIp 也序列化为 null；IPv6 回环输出规范形式。
        assertTrue(f.blacklist.snapshot()["clientIp"] is JsonNull)
        assertTrue(f.blacklist.snapshot("not-an-ip")["clientIp"] is JsonNull)
        assertEquals("::1", f.blacklist.snapshot("0:0:0:0:0:0:0:1")["clientIp"]!!.jsonPrimitive.content)
    }

    // ------------------------------------------------------------------
    // Kotlin 适配：线程安全
    // ------------------------------------------------------------------

    @Test
    fun concurrentFailuresAreSerializedByLock() {
        val f = Fixture()
        f.blacklist.updateSettings(buildJsonObject { put("maxFailures", 5) }).getOrThrow()
        val pool = Executors.newFixedThreadPool(4)
        try {
            val tasks = (1..12).map { Callable { f.blacklist.recordLoginFailure("203.0.113.200") } }
            val outcomes = pool.invokeAll(tasks).map { it.get(5, TimeUnit.SECONDS) }
            // 12 次连续失败、阈值 5：第 5、10 次触发封禁 → 2 次 Banned，其余 10 次 Recorded。
            assertEquals(2, outcomes.count { it is FailureOutcome.Banned })
            assertEquals(10, outcomes.count { it is FailureOutcome.Recorded })
            // 两次封禁都发生在 24h 窗口内 → 第二次是 strikes 2 / 15 分钟封禁。
            val blocked = f.blacklist.checkBlocked("203.0.113.200", false)!!
            assertEquals(2, blocked.strikes)
            assertEquals("连续登录失败 5 次（第 2 次递增封禁）", blocked.reason)
            assertEquals(900L, blocked.remainingSeconds)
        } finally {
            pool.shutdownNow()
        }
    }
}
