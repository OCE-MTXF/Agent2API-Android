package com.agent2api.core.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * [GatewayAuthThrottle] 纯 JVM 单测（JDK17 + Kotlin 2.1.0 + JUnit4；无 Android / Gradle 依赖）。
 *
 * 用例逐条对应上游 v3.7.7 `access/ip_blacklist.rs` 的网关认证防爆破语义（行号见
 * `GatewayAuthThrottle.kt` 的类注释），并覆盖本移植新增的确定性细节：
 *  - 要求 1–5：20/300/15 默认值、窗口边界（> 才过期）、回环豁免、认证成功清零、面板 scope 仍拦网关；
 *  - 要求 6–7：阈值 3–500 / 窗口 60–3600 / 封禁 1–10080 的校验文案、边界接受、4096 跟踪上限；
 *  - 本移植硬化点：超 4096 时「先清过期、再按最近失败最早（并列按 IP 文本升序）驱逐」；
 *  - 非法 IP 文本返回 InvalidAddress（上游参数是 IpAddr，不会出现）。
 * 测试辅助函数统一 `gat` 前缀，避免与同包其它测试文件的产物/顶层声明冲突。
 */
class GatewayAuthThrottleTest {

    // ------------------------------------------------------------------
    // 默认配置与默认阈值行为
    // ------------------------------------------------------------------

    @Test
    fun gatDefaultsMatchUpstreamConstants() {
        val settings = GatewayAuthThrottle().getSettings()
        assertEquals(true, settings.enabled)
        assertEquals(20, settings.maxFailures)
        assertEquals(300L, settings.windowSeconds)
        assertEquals(15L, settings.banMinutes)
        assertEquals(true, settings.exemptLoopback)

        assertEquals(20, DEFAULT_GATEWAY_MAX_FAILURES)
        assertEquals(3, MIN_GATEWAY_MAX_FAILURES)
        assertEquals(500, MAX_GATEWAY_MAX_FAILURES)
        assertEquals(300L, DEFAULT_GATEWAY_WINDOW_SECONDS)
        assertEquals(60L, MIN_GATEWAY_WINDOW_SECONDS)
        assertEquals(3_600L, MAX_GATEWAY_WINDOW_SECONDS)
        assertEquals(15L, DEFAULT_GATEWAY_BAN_MINUTES)
        assertEquals(1L, MIN_GATEWAY_BAN_MINUTES)
        assertEquals(10_080L, MAX_GATEWAY_BAN_MINUTES)
        assertEquals(4096, MAX_TRACKED_GATEWAY_IPS)

        val patchAll = GatewayAuthThrottlePatch(
            enabled = false,
            maxFailures = 50,
            windowSeconds = 600L,
            banMinutes = 30L,
            exemptLoopback = false,
        )
        val updated = GatewayAuthThrottle().updateSettings(patchAll).getOrThrow()
        assertEquals(GatewayAuthThrottleSettings(false, 50, 600L, 30L, false), updated)
    }

    @Test
    fun gatDefaultThresholdBansOnTwentiethFailureWithDefaults() {
        val throttle = GatewayAuthThrottle()
        val ip = "203.0.113.9"
        val t0 = 1_000_000L
        for (i in 1..19) {
            val outcome = throttle.recordAuthFailure(ip, t0 + i)
            assertEquals(GatewayAuthOutcome.Recorded(i, 20 - i), outcome)
        }
        assertEquals(1, throttle.trackedIpCount())
        assertNull(throttle.checkBlocked(ip, t0 + 19))
        assertEquals(0, throttle.activeBanCount())

        val banned = gatBanned(throttle.recordAuthFailure(ip, t0 + 20))
        assertEquals(15L, banned.durationMinutes)
        assertEquals(1, banned.strikes)
        assertEquals(t0 + 20 + 15 * 60_000L, banned.expiresAt)
        assertEquals("300 秒内网关认证失败 20 次", banned.reason)
        assertEquals("300 秒内网关认证失败 20 次", gatGatewayBanReason(300L, 20))

        // 达到阈值后该 IP 的失败窗口被移除，封禁条目写入且 blockGateway = true。
        assertEquals(0, throttle.trackedIpCount())
        assertEquals(1, throttle.activeBanCount())
        val block = throttle.checkBlocked(ip, t0 + 20)!!
        assertEquals(GatewayAuthBlock(ip, banned.reason, t0 + 20, banned.expiresAt, 1, true), block)
        assertTrue(block.blockGateway)
        assertEquals(15L * 60L, block.remainingSeconds(t0 + 20))
    }

    // ------------------------------------------------------------------
    // 滑动窗口语义（严格 > 才过期、时钟回拨保留）
    // ------------------------------------------------------------------

    @Test
    fun gatFailureAtExactWindowAgeIsStillCounted() {
        val throttle = gatThrottle(maxFailures = 3, windowSeconds = 60L, banMinutes = 1L)
        val ip = "198.51.100.20"
        assertEquals(GatewayAuthOutcome.Recorded(1, 2), throttle.recordAuthFailure(ip, 0L))
        assertEquals(GatewayAuthOutcome.Recorded(2, 1), throttle.recordAuthFailure(ip, 30_000L))
        // 0 号失败距 now 恰好 60_000 ms，不满足 `now - ts > windowMs`，仍计入窗口 → 第 3 次触发封禁。
        val banned = gatBanned(throttle.recordAuthFailure(ip, 60_000L))
        assertEquals(1L, banned.durationMinutes)
        assertEquals(60_000L + 60_000L, banned.expiresAt)
        assertEquals("60 秒内网关认证失败 3 次", banned.reason)
    }

    @Test
    fun gatFailureOlderThanWindowIsDroppedBeforeCounting() {
        val throttle = gatThrottle(maxFailures = 3, windowSeconds = 60L, banMinutes = 1L)
        val ip = "198.51.100.21"
        assertEquals(GatewayAuthOutcome.Recorded(1, 2), throttle.recordAuthFailure(ip, 0L))
        assertEquals(GatewayAuthOutcome.Recorded(2, 1), throttle.recordAuthFailure(ip, 30_000L))
        // 60_001 ms 时 0 号失败过期被弹出，窗口内剩 [30_000, 60_001] 两次。
        assertEquals(GatewayAuthOutcome.Recorded(2, 1), throttle.recordAuthFailure(ip, 60_001L))
        assertNull(throttle.checkBlocked(ip, 60_001L))
        assertEquals(0, throttle.activeBanCount())
    }

    @Test
    fun gatClockRollbackIsTreatedAsZeroElapsedAndKeepsFailures() {
        val throttle = gatThrottle(maxFailures = 3, windowSeconds = 60L, banMinutes = 1L)
        val ip = "198.51.100.22"
        assertEquals(GatewayAuthOutcome.Recorded(1, 2), throttle.recordAuthFailure(ip, 100_000L))
        assertEquals(GatewayAuthOutcome.Recorded(2, 1), throttle.recordAuthFailure(ip, 110_000L))
        // now 回拨到 105_000：对 110_000 的记录 saturating_sub 视为 0（保留），对 100_000 为 5_000 ms（保留），
        // 再记一次即达到 3 次阈值触发封禁。
        val banned = gatBanned(throttle.recordAuthFailure(ip, 105_000L))
        assertEquals(105_000L + 60_000L, banned.expiresAt)
        assertEquals(0, throttle.trackedIpCount())
        assertNotNull(throttle.checkBlocked(ip, 105_000L))
    }

    // ------------------------------------------------------------------
    // 停用开关与回环豁免
    // ------------------------------------------------------------------

    @Test
    fun gatDisabledSettingsDoNotCountOrBanButKeepExistingBans() {
        val throttle = gatThrottle(maxFailures = 3, windowSeconds = 60L, banMinutes = 1L)
        val bannedIp = "198.51.100.30"
        repeat(3) { throttle.recordAuthFailure(bannedIp, 1_000L + it) }
        assertNotNull(throttle.checkBlocked(bannedIp, 2_000L))

        val disabled = throttle.updateSettings(GatewayAuthThrottlePatch(enabled = false)).getOrThrow()
        assertFalse(disabled.enabled)
        assertEquals(1, throttle.activeBanCount())

        // 停用后 401 不计入（公共地址与回环地址都返回 Disabled；上游在豁免判断之前就返回）。
        repeat(25) { i ->
            assertEquals(GatewayAuthOutcome.Disabled, throttle.recordAuthFailure("198.51.100.31", 3_000L + i))
            assertEquals(GatewayAuthOutcome.Disabled, throttle.recordAuthFailure("127.0.0.1", 3_000L + i))
        }
        assertEquals(0, throttle.trackedIpCount())
        // 已有封禁继续生效。
        assertNotNull(throttle.checkBlocked(bannedIp, 3_000L))

        // 重新启用后从头计数。
        throttle.updateSettings(GatewayAuthThrottlePatch(enabled = true)).getOrThrow()
        assertEquals(GatewayAuthOutcome.Recorded(1, 2), throttle.recordAuthFailure("198.51.100.31", 4_000L))
    }

    @Test
    fun gatLoopbackAddressesAreExemptByDefault() {
        val throttle = gatThrottle(maxFailures = 3, windowSeconds = 60L, banMinutes = 1L)
        val loopbacks = listOf(
            "127.0.0.1",
            "127.0.0.2",
            "127.255.255.254",
            "::1",
            "0:0:0:0:0:0:0:1",
            "::ffff:127.0.0.1",
            "::ffff:7f00:1",
        )
        val now = 5_000_000L
        repeat(10) { round ->
            for (address in loopbacks) {
                assertEquals(
                    GatewayAuthOutcome.ExemptLoopback,
                    throttle.recordAuthFailure(address, now + round),
                )
            }
        }
        assertEquals(0, throttle.trackedIpCount())
        assertEquals(0, throttle.activeBanCount())
        for (address in loopbacks) {
            assertNull(throttle.checkBlocked(address, now + 9))
        }
        // 非回环地址不受豁免影响。
        assertEquals(
            GatewayAuthOutcome.Recorded(1, 2),
            throttle.recordAuthFailure("126.255.255.255", now),
        )
        assertEquals(
            GatewayAuthOutcome.Recorded(1, 2),
            throttle.recordAuthFailure("::2", now),
        )
    }

    @Test
    fun gatExemptLoopbackCanBeDisabledAndThenLoopbackSharesMappedBucket() {
        val throttle = gatThrottle(
            maxFailures = 3,
            windowSeconds = 60L,
            banMinutes = 1L,
            exemptLoopback = false,
        )
        assertEquals(GatewayAuthOutcome.Recorded(1, 2), throttle.recordAuthFailure("127.0.0.1", 10L))
        assertEquals(GatewayAuthOutcome.Recorded(2, 1), throttle.recordAuthFailure("::ffff:127.0.0.1", 11L))
        val banned = gatBanned(throttle.recordAuthFailure("127.0.0.1", 12L))
        assertEquals(1L, banned.durationMinutes)
        val block = throttle.checkBlocked("::ffff:7f00:1", 20L)!!
        assertEquals("127.0.0.1", block.ip)
        assertTrue(block.blockGateway)

        val v6 = "::1"
        assertEquals(GatewayAuthOutcome.Recorded(1, 2), throttle.recordAuthFailure(v6, 30L))
        assertEquals(GatewayAuthOutcome.Recorded(2, 1), throttle.recordAuthFailure("0:0:0:0:0:0:0:1", 31L))
        gatBanned(throttle.recordAuthFailure("::1", 32L))
        assertEquals("::1", throttle.checkBlocked("0:0:0:0:0:0:0:1", 40L)!!.ip)
        assertEquals(2, throttle.activeBanCount())
    }

    // ------------------------------------------------------------------
    // 非法 IP 与规范化
    // ------------------------------------------------------------------

    @Test
    fun gatInvalidAddressesAreIgnoredFailOpen() {
        val throttle = gatThrottle(maxFailures = 3, windowSeconds = 60L, banMinutes = 1L)
        val invalid = listOf(
            "",
            "   ",
            "not-an-ip",
            "256.1.1.1",
            "1.2.3.256",
            "01.2.3.4",
            "1.2.3",
            "1.2.3.4.5",
            "1.2.3.4:80",
            "127.0.0.1:8080",
            "fe80::1%eth0",
            ":::",
            "1:::2",
            "1::2::3",
            "2001:db8:::1",
            "2001:db8::1::2",
            "12345::1",
            "gggg::1",
            "::ffff:1.2.3",
            "1.2.3.4::",
            ":1.2.3.4",
        )
        for (text in invalid) {
            assertEquals("unexpected outcome for '$text'", GatewayAuthOutcome.InvalidAddress, throttle.recordAuthFailure(text, 1_000L))
            assertNull("unexpected block for '$text'", throttle.checkBlocked(text, 1_000L))
            assertFalse("unexpected clear for '$text'", throttle.clear(text))
            throttle.recordAuthSuccess(text)
        }
        assertNull(throttle.checkBlocked("not-an-ip", 1_000L))
        assertEquals(0, throttle.trackedIpCount())
        assertEquals(0, throttle.activeBanCount())
    }

    @Test
    fun gatEquivalentIpTextsShareOneBucketAndNormalizeOutput() {
        val throttle = gatThrottle(maxFailures = 3, windowSeconds = 300L, banMinutes = 1L)
        // 同一 IPv6 地址的多种写法共享计数。
        assertEquals(GatewayAuthOutcome.Recorded(1, 2), throttle.recordAuthFailure("2001:0db8:0000:0000:0000:0000:0000:0001", 10L))
        assertEquals(GatewayAuthOutcome.Recorded(2, 1), throttle.recordAuthFailure("2001:DB8::0:1", 20L))
        gatBanned(throttle.recordAuthFailure("  2001:db8::1  ", 30L))
        val v6Block = throttle.checkBlocked("2001:0db8::0001", 40L)!!
        assertEquals("2001:db8::1", v6Block.ip)
        assertTrue(throttle.clear("2001:DB8:0:0:0:0:0:1"))
        assertNull(throttle.checkBlocked("2001:db8::1", 41L))

        // IPv4-mapped（点分写法与十六进制写法）折叠为 IPv4，并与纯 IPv4 共享计数。
        assertEquals(GatewayAuthOutcome.Recorded(1, 2), throttle.recordAuthFailure("::ffff:203.0.113.7", 50L))
        assertEquals(GatewayAuthOutcome.Recorded(2, 1), throttle.recordAuthFailure("::ffff:cb00:7107", 60L))
        val banned = gatBanned(throttle.recordAuthFailure("203.0.113.7", 70L))
        assertEquals("203.0.113.7", throttle.checkBlocked("::FFFF:203.0.113.7", 80L)!!.ip)
        assertEquals(70L + 60_000L, banned.expiresAt)

        // RFC 5952：取最长（并列取最左）零段压缩，小写十六进制、去前导零。
        val other = gatThrottle(maxFailures = 3, windowSeconds = 300L, banMinutes = 1L)
        repeat(3) { other.recordAuthFailure("2001:db8:0:1:0:0:0:1", 100L + it) }
        assertEquals("2001:db8:0:1::1", other.checkBlocked("2001:0DB8:0000:0001:0000:0000:0000:0001", 200L)!!.ip)
    }

    // ------------------------------------------------------------------
    // 认证成功清零与封禁的交互
    // ------------------------------------------------------------------

    @Test
    fun gatAuthSuccessClearsWindowButNeverLiftsExistingBan() {
        val throttle = gatThrottle(maxFailures = 3, windowSeconds = 60L, banMinutes = 5L)
        val ip = "198.51.100.40"
        assertEquals(GatewayAuthOutcome.Recorded(1, 2), throttle.recordAuthFailure(ip, 0L))
        assertEquals(GatewayAuthOutcome.Recorded(2, 1), throttle.recordAuthFailure(ip, 1_000L))
        throttle.recordAuthSuccess(ip)
        assertEquals(0, throttle.trackedIpCount())
        // 成功一次后重新从 1 计数。
        assertEquals(GatewayAuthOutcome.Recorded(1, 2), throttle.recordAuthFailure(ip, 2_000L))
        assertEquals(GatewayAuthOutcome.Recorded(2, 1), throttle.recordAuthFailure(ip, 3_000L))
        val banned = gatBanned(throttle.recordAuthFailure(ip, 4_000L))
        assertEquals(5L, banned.durationMinutes)
        assertEquals(4_000L + 5 * 60_000L, banned.expiresAt)

        // 封禁期间认证成功（例如该 IP 走了免鉴权端点后成功）不清除封禁条目。
        throttle.recordAuthSuccess(ip)
        assertNotNull(throttle.checkBlocked(ip, 5_000L))
        assertEquals(1, throttle.activeBanCount())

        // 对未知 / 回环 / 非法来源的成功回调是安全的空操作。
        throttle.recordAuthSuccess("198.51.100.99")
        throttle.recordAuthSuccess("127.0.0.1")
        throttle.recordAuthSuccess("not-an-ip")
        assertEquals(1, throttle.activeBanCount())
        assertEquals(0, throttle.trackedIpCount())
    }

    // ------------------------------------------------------------------
    // 上游 e2e 场景（ip_blacklist.rs:880-922）+ 路由/scope 判定矩阵
    // ------------------------------------------------------------------

    @Test
    fun gatUpstreamScenarioPanelScopeStillBlocksGatewayAndResetsOnSuccess() {
        val throttle = gatThrottle(maxFailures = 3, windowSeconds = 120L, banMinutes = 10L)
        val ip = "203.0.113.50"
        val t0 = 1_000_000L
        // 回环地址先被豁免，不污染窗口。
        assertEquals(GatewayAuthOutcome.ExemptLoopback, throttle.recordAuthFailure("127.0.0.1", t0))

        assertEquals(GatewayAuthOutcome.Recorded(1, 2), throttle.recordAuthFailure(ip, t0 + 100L))
        assertEquals(GatewayAuthOutcome.Recorded(2, 1), throttle.recordAuthFailure(ip, t0 + 200L))
        throttle.recordAuthSuccess(ip)
        assertEquals(GatewayAuthOutcome.Recorded(1, 2), throttle.recordAuthFailure(ip, t0 + 300L))
        assertEquals(GatewayAuthOutcome.Recorded(2, 1), throttle.recordAuthFailure(ip, t0 + 400L))
        assertNull(throttle.checkBlocked(ip, t0 + 400L))
        val banned = gatBanned(throttle.recordAuthFailure(ip, t0 + 500L))
        assertEquals(10L, banned.durationMinutes)
        assertEquals(1, banned.strikes)
        assertEquals(t0 + 500L + 10 * 60_000L, banned.expiresAt)
        assertEquals("120 秒内网关认证失败 3 次", banned.reason)

        // 全局 scope=panel 时，上游 check_blocked 对「网关认证触发的 blockGateway=true 条目」仍返回 Some。
        val block = throttle.checkBlocked(ip, t0 + 600L)
        assertNotNull(block)
        assertTrue(block!!.blockGateway)
        assertTrue(gatewayBanBlocksRoute(block, isGatewayRoute = true, scopeIsPanelOnly = true))
        assertTrue(gatewayBanBlocksRoute(block, isGatewayRoute = false, scopeIsPanelOnly = true))
        assertTrue(gatewayBanBlocksRoute(block, isGatewayRoute = true, scopeIsPanelOnly = false))
        assertTrue(gatewayBanBlocksRoute(block, isGatewayRoute = false, scopeIsPanelOnly = false))
        assertFalse(gatewayBanBlocksRoute(null, isGatewayRoute = true, scopeIsPanelOnly = false))
        assertFalse(gatewayBanBlocksRoute(null, isGatewayRoute = false, scopeIsPanelOnly = true))

        // 没有 blockGateway 的普通条目在 scope=panel 时只拦面板路由，网关路由放行（上游 :425）。
        val panelOnlyBlock = block.copy(blockGateway = false)
        assertFalse(gatewayBanBlocksRoute(panelOnlyBlock, isGatewayRoute = true, scopeIsPanelOnly = true))
        assertTrue(gatewayBanBlocksRoute(panelOnlyBlock, isGatewayRoute = false, scopeIsPanelOnly = true))
        assertTrue(gatewayBanBlocksRoute(panelOnlyBlock, isGatewayRoute = true, scopeIsPanelOnly = false))
    }

    @Test
    fun gatNonDefaultSettingsDriveReasonDurationAndStrikes() {
        val throttle = gatThrottle(maxFailures = 4, windowSeconds = 120L, banMinutes = 2L)
        val ip = "198.51.100.60"
        repeat(3) { i ->
            assertEquals(GatewayAuthOutcome.Recorded(i + 1, 4 - (i + 1)), throttle.recordAuthFailure(ip, 10_000L + i))
        }
        val banned = gatBanned(throttle.recordAuthFailure(ip, 20_000L))
        assertEquals(2L, banned.durationMinutes)
        assertEquals(1, banned.strikes)
        assertEquals("120 秒内网关认证失败 4 次", banned.reason)
        assertEquals(20_000L + 2 * 60_000L, banned.expiresAt)
    }

    // ------------------------------------------------------------------
    // 封禁到期与 remainingSeconds
    // ------------------------------------------------------------------

    @Test
    fun gatBanIsActiveUntilExpiresAtAndThenExpiresCleanly() {
        val throttle = gatThrottle(maxFailures = 3, windowSeconds = 60L, banMinutes = 1L)
        val ip = "198.51.100.70"
        val t0 = 500_000L
        repeat(3) { throttle.recordAuthFailure(ip, t0 + it) }
        val expiresAt = t0 + 2 + 60_000L
        assertEquals(1, throttle.activeBanCount())
        // now = expiresAt - 1 → 仍有 1 秒。
        val nearExpiry = throttle.checkBlocked(ip, expiresAt - 1)!!
        assertEquals(1L, nearExpiry.remainingSeconds(expiresAt - 1))
        assertEquals(1L, nearExpiry.remainingSeconds(expiresAt))
        // now == expiresAt → 已失效（until > now 不成立）。
        assertNull(throttle.checkBlocked(ip, expiresAt))
        assertEquals(0, throttle.activeBanCount())
        assertNull(throttle.checkBlocked(ip, expiresAt + 1))
        // 到期后该 IP 从头计数，可以再次触发封禁。
        assertEquals(GatewayAuthOutcome.Recorded(1, 2), throttle.recordAuthFailure(ip, expiresAt + 10))
        assertEquals(GatewayAuthOutcome.Recorded(2, 1), throttle.recordAuthFailure(ip, expiresAt + 11))
        val bannedAgain = gatBanned(throttle.recordAuthFailure(ip, expiresAt + 12))
        assertEquals(expiresAt + 12 + 60_000L, bannedAgain.expiresAt)
    }

    @Test
    fun gatRemainingSecondsCeilsAndFloorsAtOne() {
        val block = GatewayAuthBlock(ip = "203.0.113.1", reason = "r", bannedAt = 0L, expiresAt = 60_000L)
        assertEquals(60L, block.remainingSeconds(0L))
        assertEquals(60L, block.remainingSeconds(999L)) // 59_001 ms → 向上取整 60
        assertEquals(59L, block.remainingSeconds(1_000L))
        assertEquals(59L, block.remainingSeconds(1_001L))
        assertEquals(2L, block.remainingSeconds(58_001L))
        assertEquals(1L, block.remainingSeconds(59_000L))
        assertEquals(1L, block.remainingSeconds(59_001L)) // 999 ms → 1
        assertEquals(1L, block.remainingSeconds(59_999L)) // 1 ms → 1
        assertEquals(1L, block.remainingSeconds(60_000L)) // 0 → max(1)
        assertEquals(1L, block.remainingSeconds(61_000L)) // 负值 → max(1)
        assertEquals(1L, block.remainingSeconds(Long.MAX_VALUE))
    }

    @Test
    fun gatRepeatedThresholdDuringActiveBanReplacesEntryWithNewExpiry() {
        val throttle = gatThrottle(maxFailures = 3, windowSeconds = 60L, banMinutes = 2L)
        val ip = "198.51.100.80"
        val t0 = 700_000L
        repeat(3) { throttle.recordAuthFailure(ip, t0 + it) }
        val first = throttle.checkBlocked(ip, t0 + 2)!!
        assertEquals(t0 + 2 + 120_000L, first.expiresAt)
        assertEquals(t0 + 2, first.bannedAt)

        // 封禁期间（未经黑名单中间件，只直接调用本模块）再次达到阈值：覆盖条目而非累加。
        val retrigger = t0 + 1_000L
        assertEquals(GatewayAuthOutcome.Recorded(1, 2), throttle.recordAuthFailure(ip, retrigger))
        assertEquals(GatewayAuthOutcome.Recorded(2, 1), throttle.recordAuthFailure(ip, retrigger + 1))
        val second = gatBanned(throttle.recordAuthFailure(ip, retrigger + 2))
        assertEquals(2L, second.durationMinutes)
        assertEquals(1, second.strikes)
        val block = throttle.checkBlocked(ip, retrigger + 3)!!
        assertEquals(retrigger + 2 + 120_000L, block.expiresAt)
        assertEquals(retrigger + 2, block.bannedAt)
        assertEquals(1, block.strikes)
        assertEquals(1, throttle.activeBanCount())
        // 旧的到期时间点不再解除（已被新条目覆盖）。
        assertNotNull(throttle.checkBlocked(ip, first.expiresAt + 1))
        assertNull(throttle.checkBlocked(ip, block.expiresAt))
    }

    // ------------------------------------------------------------------
    // 清除 / 解封 / 清空
    // ------------------------------------------------------------------

    @Test
    fun gatClearRemovesBanAndFailureWindowAndReportsWhetherBanned() {
        val throttle = gatThrottle(maxFailures = 3, windowSeconds = 60L, banMinutes = 5L)
        val windowOnly = "198.51.100.90"
        val bannedIp = "198.51.100.91"
        assertEquals(GatewayAuthOutcome.Recorded(1, 2), throttle.recordAuthFailure(windowOnly, 10L))
        assertEquals(GatewayAuthOutcome.Recorded(2, 1), throttle.recordAuthFailure(windowOnly, 20L))
        repeat(3) { throttle.recordAuthFailure(bannedIp, 30L + it) }
        assertEquals(1, throttle.activeBanCount())
        assertEquals(1, throttle.trackedIpCount())

        // 只有失败窗口的 IP：返回 false，但窗口被清空（下一次重新从 1 计数）。
        assertFalse(throttle.clear(windowOnly))
        assertEquals(0, throttle.trackedIpCount())
        assertEquals(GatewayAuthOutcome.Recorded(1, 2), throttle.recordAuthFailure(windowOnly, 100L))
        assertFalse(throttle.clear("203.0.113.250"))

        // 有封禁的 IP：返回 true，封禁与窗口一并移除；再次调用返回 false。
        assertTrue(throttle.clear(" $bannedIp "))
        assertNull(throttle.checkBlocked(bannedIp, 200L))
        assertEquals(0, throttle.activeBanCount())
        // 只剩 windowOnly 的 1 次失败窗口；被清 IP 的窗口已不在。
        assertEquals(1, throttle.trackedIpCount())
        assertFalse(throttle.clear(bannedIp))
        // 解封后可重新从 1 计数并再次封禁。
        assertEquals(GatewayAuthOutcome.Recorded(1, 2), throttle.recordAuthFailure(bannedIp, 300L))
        assertEquals(GatewayAuthOutcome.Recorded(2, 1), throttle.recordAuthFailure(bannedIp, 301L))
        gatBanned(throttle.recordAuthFailure(bannedIp, 302L))
        // 非法 IP 永远返回 false。
        assertFalse(throttle.clear("bogus"))
        assertEquals(1, throttle.activeBanCount())
    }

    @Test
    fun gatClearAllRemovesEveryBanAndWindowAndReturnsBanCount() {
        val throttle = gatThrottle(maxFailures = 3, windowSeconds = 60L, banMinutes = 5L)
        repeat(3) {
            throttle.recordAuthFailure("198.51.100.100", 10L + it)
            throttle.recordAuthFailure("198.51.100.101", 20L + it)
            throttle.recordAuthFailure("[2001:db8::5]".removeSurrounding("[", "]"), 30L + it)
        }
        assertEquals(GatewayAuthOutcome.Recorded(1, 2), throttle.recordAuthFailure("198.51.100.102", 40L))
        assertEquals(GatewayAuthOutcome.Recorded(2, 1), throttle.recordAuthFailure("198.51.100.102", 41L))
        assertEquals(3, throttle.activeBanCount())
        assertEquals(1, throttle.trackedIpCount())

        assertEquals(3, throttle.clearAll())
        assertEquals(0, throttle.activeBanCount())
        assertEquals(0, throttle.trackedIpCount())
        assertNull(throttle.checkBlocked("198.51.100.100", 50L))
        assertNull(throttle.checkBlocked("2001:db8::5", 50L))
        assertEquals(0, throttle.clearAll())
        assertEquals(GatewayAuthOutcome.Recorded(1, 2), throttle.recordAuthFailure("198.51.100.102", 60L))
    }

    // ------------------------------------------------------------------
    // 配置校验（上游 update_settings 文案与边界）与钳制
    // ------------------------------------------------------------------

    @Test
    fun gatUpdateSettingsRejectsOutOfRangeThresholdWithUpstreamMessage() {
        val baseline = GatewayAuthThrottleSettings(maxFailures = 50, windowSeconds = 600L, banMinutes = 30L, exemptLoopback = false)
        val throttle = GatewayAuthThrottle()
        throttle.updateSettings(GatewayAuthThrottlePatch(maxFailures = 50, windowSeconds = 600L, banMinutes = 30L, exemptLoopback = false)).getOrThrow()

        for (bad in intArrayOf(2, 0, -1, -1_000, 501, 1_000, Int.MIN_VALUE, Int.MAX_VALUE)) {
            val result = throttle.updateSettings(GatewayAuthThrottlePatch(maxFailures = bad))
            assertTrue("expected failure for maxFailures=$bad", result.isFailure)
            assertEquals(
                "网关认证失败阈值必须在 3–500 之间",
                (result.exceptionOrNull() as IllegalArgumentException).message,
            )
            assertEquals("state must be unchanged for maxFailures=$bad", baseline, throttle.getSettings())
        }
        // validated() 走同一套文案与范围。
        val settingsFailure = GatewayAuthThrottleSettings(maxFailures = 2).validated()
        assertEquals(
            "网关认证失败阈值必须在 3–500 之间",
            (settingsFailure.exceptionOrNull() as IllegalArgumentException).message,
        )
    }

    @Test
    fun gatUpdateSettingsRejectsOutOfRangeWindowWithUpstreamMessage() {
        val throttle = GatewayAuthThrottle()
        val baseline = throttle.getSettings()
        for (bad in longArrayOf(59L, 0L, -1L, -60L, 3_601L, 10_000L, Long.MIN_VALUE, Long.MAX_VALUE)) {
            val result = throttle.updateSettings(GatewayAuthThrottlePatch(windowSeconds = bad))
            assertTrue("expected failure for windowSeconds=$bad", result.isFailure)
            assertEquals(
                "网关统计窗口必须在 60–3600 秒之间",
                (result.exceptionOrNull() as IllegalArgumentException).message,
            )
            assertEquals(baseline, throttle.getSettings())
        }
        val settingsFailure = GatewayAuthThrottleSettings(windowSeconds = 3_601L).validated()
        assertEquals(
            "网关统计窗口必须在 60–3600 秒之间",
            (settingsFailure.exceptionOrNull() as IllegalArgumentException).message,
        )
    }

    @Test
    fun gatUpdateSettingsRejectsOutOfRangeBanWithUpstreamMessage() {
        val throttle = GatewayAuthThrottle()
        val baseline = throttle.getSettings()
        for (bad in longArrayOf(0L, -1L, -15L, 10_081L, 100_000L, Long.MIN_VALUE, Long.MAX_VALUE)) {
            val result = throttle.updateSettings(GatewayAuthThrottlePatch(banMinutes = bad))
            assertTrue("expected failure for banMinutes=$bad", result.isFailure)
            assertEquals(
                "网关封禁时长必须在 1–10080 分钟之间",
                (result.exceptionOrNull() as IllegalArgumentException).message,
            )
            assertEquals(baseline, throttle.getSettings())
        }
        val settingsFailure = GatewayAuthThrottleSettings(banMinutes = 0L).validated()
        assertEquals(
            "网关封禁时长必须在 1–10080 分钟之间",
            (settingsFailure.exceptionOrNull() as IllegalArgumentException).message,
        )
    }

    @Test
    fun gatUpdateSettingsReportsErrorsInUpstreamOrderThresholdThenWindowThenBan() {
        val throttle = GatewayAuthThrottle()
        val baseline = throttle.getSettings()
        val allBad = GatewayAuthThrottlePatch(maxFailures = 2, windowSeconds = 1L, banMinutes = 0L)
        assertEquals(
            "网关认证失败阈值必须在 3–500 之间",
            (throttle.updateSettings(allBad).exceptionOrNull() as IllegalArgumentException).message,
        )
        val windowAndBanBad = GatewayAuthThrottlePatch(maxFailures = 10, windowSeconds = 1L, banMinutes = 0L)
        assertEquals(
            "网关统计窗口必须在 60–3600 秒之间",
            (throttle.updateSettings(windowAndBanBad).exceptionOrNull() as IllegalArgumentException).message,
        )
        val banBad = GatewayAuthThrottlePatch(enabled = false, maxFailures = 10, windowSeconds = 60L, banMinutes = 0L, exemptLoopback = false)
        assertEquals(
            "网关封禁时长必须在 1–10080 分钟之间",
            (throttle.updateSettings(banBad).exceptionOrNull() as IllegalArgumentException).message,
        )
        // 失败时连同一补丁里合法的 enabled/exemptLoopback 也不生效。
        assertEquals(baseline, throttle.getSettings())
    }

    @Test
    fun gatUpdateSettingsAcceptsBoundariesAndPartialPatches() {
        val throttle = GatewayAuthThrottle()
        // 下边界。
        val min = throttle.updateSettings(
            GatewayAuthThrottlePatch(maxFailures = 3, windowSeconds = 60L, banMinutes = 1L),
        ).getOrThrow()
        assertEquals(GatewayAuthThrottleSettings(enabled = true, maxFailures = 3, windowSeconds = 60L, banMinutes = 1L, exemptLoopback = true), min)
        // 上边界。
        val max = throttle.updateSettings(
            GatewayAuthThrottlePatch(maxFailures = 500, windowSeconds = 3_600L, banMinutes = 10_080L),
        ).getOrThrow()
        assertEquals(GatewayAuthThrottleSettings(maxFailures = 500, windowSeconds = 3_600L, banMinutes = 10_080L), max)
        // 局部补丁：只改出现的字段，其余保持。
        val partial1 = throttle.updateSettings(GatewayAuthThrottlePatch(enabled = false)).getOrThrow()
        assertEquals(GatewayAuthThrottleSettings(enabled = false, maxFailures = 500, windowSeconds = 3_600L, banMinutes = 10_080L), partial1)
        val partial2 = throttle.updateSettings(GatewayAuthThrottlePatch(exemptLoopback = false, banMinutes = 15L)).getOrThrow()
        assertEquals(GatewayAuthThrottleSettings(enabled = false, maxFailures = 500, windowSeconds = 3_600L, banMinutes = 15L, exemptLoopback = false), partial2)
        val partial3 = throttle.updateSettings(GatewayAuthThrottlePatch(windowSeconds = 300L)).getOrThrow()
        assertEquals(GatewayAuthThrottleSettings(enabled = false, maxFailures = 500, windowSeconds = 300L, banMinutes = 15L, exemptLoopback = false), partial3)
        val empty = throttle.updateSettings(GatewayAuthThrottlePatch()).getOrThrow()
        assertEquals(partial3, empty)
        assertEquals(partial3, throttle.getSettings())

        // validated() 对边界与默认值通过。
        assertTrue(GatewayAuthThrottleSettings().validated().isSuccess)
        assertTrue(GatewayAuthThrottleSettings(maxFailures = 3, windowSeconds = 60L, banMinutes = 1L).validated().isSuccess)
        assertTrue(GatewayAuthThrottleSettings(maxFailures = 500, windowSeconds = 3_600L, banMinutes = 10_080L).validated().isSuccess)
        assertEquals(
            GatewayAuthThrottleSettings(maxFailures = 500, windowSeconds = 3_600L, banMinutes = 10_080L),
            GatewayAuthThrottleSettings(maxFailures = 500, windowSeconds = 3_600L, banMinutes = 10_080L).validated().getOrThrow(),
        )
    }

    @Test
    fun gatFailedUpdateLeavesSettingsAndPendingFailuresIntact() {
        val throttle = gatThrottle(maxFailures = 3, windowSeconds = 60L, banMinutes = 2L)
        val before = throttle.getSettings()
        assertEquals(GatewayAuthOutcome.Recorded(1, 2), throttle.recordAuthFailure("198.51.100.120", 1_000L))
        val failed = throttle.updateSettings(GatewayAuthThrottlePatch(enabled = false, windowSeconds = 1L, banMinutes = 99L))
        assertTrue(failed.isFailure)
        assertEquals(before, throttle.getSettings())
        // 失败窗口仍按旧的 3 次阈值累计，2 次后封禁；封禁时长仍是旧的 2 分钟。
        assertEquals(GatewayAuthOutcome.Recorded(2, 1), throttle.recordAuthFailure("198.51.100.120", 1_100L))
        val banned = gatBanned(throttle.recordAuthFailure("198.51.100.120", 1_200L))
        assertEquals(2L, banned.durationMinutes)
        assertEquals(1_200L + 2 * 60_000L, banned.expiresAt)
    }

    @Test
    fun gatLoadedSettingsAreClampedNotRejected() {
        val raw = GatewayAuthThrottleSettings(
            enabled = false,
            maxFailures = 1,
            windowSeconds = 10L,
            banMinutes = 99_999L,
            exemptLoopback = false,
        )
        assertEquals(GatewayAuthThrottleSettings(false, 3, 60L, 10_080L, false), raw.normalized())
        assertEquals(
            GatewayAuthThrottleSettings(true, 3, 60L, 1L, true),
            GatewayAuthThrottleSettings(maxFailures = -5, windowSeconds = 0L, banMinutes = -3L).normalized(),
        )
        // 构造时按 normalized() 钳制（对应上游 load() 的守门），不抛异常。
        val throttle = GatewayAuthThrottle(GatewayAuthThrottleSettings(maxFailures = 1, windowSeconds = 1L, banMinutes = 0L))
        assertEquals(GatewayAuthThrottleSettings(maxFailures = 3, windowSeconds = 60L, banMinutes = 1L), throttle.getSettings())
        val banned = gatBanned(throttle.recordAuthFailure("198.51.100.130", 1_000L).let {
            throttle.recordAuthFailure("198.51.100.130", 1_001L)
            throttle.recordAuthFailure("198.51.100.130", 1_002L)
        })
        assertEquals(1L, banned.durationMinutes)
        assertEquals("60 秒内网关认证失败 3 次", banned.reason)
    }

    // ------------------------------------------------------------------
    // 配置变更对已有窗口即时生效
    // ------------------------------------------------------------------

    @Test
    fun gatChangedThresholdAppliesToExistingWindow() {
        val throttle = gatThrottle(maxFailures = 3, windowSeconds = 60L, banMinutes = 2L)
        val ip = "198.51.100.140"
        assertEquals(GatewayAuthOutcome.Recorded(1, 2), throttle.recordAuthFailure(ip, 10_000L))
        assertEquals(GatewayAuthOutcome.Recorded(2, 1), throttle.recordAuthFailure(ip, 20_000L))
        throttle.updateSettings(GatewayAuthThrottlePatch(maxFailures = 5)).getOrThrow()
        // 已有 2 次失败沿用，新阈值 5：下一次是第 3 次，剩余 2 次。
        assertEquals(GatewayAuthOutcome.Recorded(3, 2), throttle.recordAuthFailure(ip, 30_000L))
        assertEquals(GatewayAuthOutcome.Recorded(4, 1), throttle.recordAuthFailure(ip, 40_000L))
        gatBanned(throttle.recordAuthFailure(ip, 50_000L))
    }

    @Test
    fun gatShrunkWindowDropsStaleTimestampsOnNextFailure() {
        val throttle = GatewayAuthThrottle() // 默认阈值 20、窗口 300 秒
        val ip = "198.51.100.150"
        assertEquals(GatewayAuthOutcome.Recorded(1, 19), throttle.recordAuthFailure(ip, 0L))
        assertEquals(GatewayAuthOutcome.Recorded(2, 18), throttle.recordAuthFailure(ip, 100_000L))
        // 窗口从 300 秒缩短到 60 秒：再失败时 0 ms 的旧记录按新窗口过期，只剩 [100_000, 100_001]。
        val updated = throttle.updateSettings(GatewayAuthThrottlePatch(windowSeconds = 60L)).getOrThrow()
        assertEquals(60L, updated.windowSeconds)
        assertEquals(GatewayAuthOutcome.Recorded(2, 18), throttle.recordAuthFailure(ip, 100_001L))
        assertEquals(GatewayAuthOutcome.Recorded(1, 19), throttle.recordAuthFailure("198.51.100.151", 0L))
        assertEquals(GatewayAuthOutcome.Recorded(1, 19), throttle.recordAuthFailure("198.51.100.151", 60_001L))
    }

    @Test
    fun gatMinimumAndMaximumSettingsBehaveAtBoundaries() {
        val min = gatThrottle(maxFailures = 3, windowSeconds = 60L, banMinutes = 1L)
        assertEquals(GatewayAuthOutcome.Recorded(1, 2), min.recordAuthFailure("203.0.113.60", 0L))
        assertEquals(GatewayAuthOutcome.Recorded(2, 1), min.recordAuthFailure("203.0.113.60", 59_999L))
        val minBan = gatBanned(min.recordAuthFailure("203.0.113.60", 60_000L))
        assertEquals(1L, minBan.durationMinutes)
        assertEquals(60_000L + 60_000L, minBan.expiresAt)
        assertEquals("60 秒内网关认证失败 3 次", minBan.reason)

        val max = gatThrottle(maxFailures = 500, windowSeconds = 3_600L, banMinutes = 10_080L)
        val ip = "203.0.113.61"
        val base = 1_000_000L
        for (i in 1..499) {
            assertEquals(GatewayAuthOutcome.Recorded(i, 500 - i), max.recordAuthFailure(ip, base + i))
        }
        val maxBan = gatBanned(max.recordAuthFailure(ip, base + 500))
        assertEquals(10_080L, maxBan.durationMinutes)
        assertEquals(1, maxBan.strikes)
        // 10_080 分钟 = 7 天 = 604_800 秒 = 604_800_000 ms
        assertEquals(base + 500 + 604_800_000L, maxBan.expiresAt)
        assertEquals("3600 秒内网关认证失败 500 次", maxBan.reason)
        assertEquals(604_800L, max.checkBlocked(ip, base + 500)!!.remainingSeconds(base + 500))
    }

    // ------------------------------------------------------------------
    // 4096 跟踪上限与本移植的确定性驱逐
    // ------------------------------------------------------------------

    @Test
    fun gatTrackedFailuresCapEvictsOldestLastFailureAndDropsOnlyThatIp() {
        val throttle = gatThrottle(maxFailures = 500, windowSeconds = 3_600L, banMinutes = 1L)
        val base = 10_000_000L
        for (i in 1..4096) {
            assertEquals(GatewayAuthOutcome.Recorded(1, 499), throttle.recordAuthFailure(gatIp(i), base + i))
        }
        assertEquals(4096, throttle.trackedIpCount())
        assertEquals(0, throttle.activeBanCount())

        // 第 4097 个来源：先清过期（窗口 1 小时，无过期），再驱逐最近失败最早的 10.0.0.1（ts = base + 1）。
        assertEquals(GatewayAuthOutcome.Recorded(1, 499), throttle.recordAuthFailure(gatIp(4097), base + 4097))
        assertEquals(4096, throttle.trackedIpCount())

        // 未在旧端的已跟踪来源保持原计数（不触发驱逐）。
        assertEquals(GatewayAuthOutcome.Recorded(2, 498), throttle.recordAuthFailure(gatIp(2000), base + 5_000))
        assertEquals(GatewayAuthOutcome.Recorded(2, 498), throttle.recordAuthFailure(gatIp(4097), base + 5_001))
        // 被驱逐的 10.0.0.1 从头计数（若未被驱逐这里会是 Recorded(2, 498)）；它重新入库时挤掉当前最旧的 10.0.0.2。
        assertEquals(GatewayAuthOutcome.Recorded(1, 499), throttle.recordAuthFailure(gatIp(1), base + 5_002))
        // 于是 10.0.0.2 也从头计数（其重新入库会挤掉 10.0.0.3）。
        assertEquals(GatewayAuthOutcome.Recorded(1, 499), throttle.recordAuthFailure(gatIp(2), base + 5_003))
        assertEquals(4096, throttle.trackedIpCount())
    }

    @Test
    fun gatCapEvictionTieBreaksByIpTextAscending() {
        val throttle = gatThrottle(maxFailures = 500, windowSeconds = 3_600L, banMinutes = 1L)
        val base = 20_000_000L
        // 所有来源最近一次失败时间相同 → 并列时驱逐 IP 文本次序最小者（"10.0.0.1"）。
        for (i in 1..4096) {
            assertEquals(GatewayAuthOutcome.Recorded(1, 499), throttle.recordAuthFailure(gatIp(i), base))
        }
        assertEquals(GatewayAuthOutcome.Recorded(1, 499), throttle.recordAuthFailure(gatIp(4097), base))
        assertEquals(4096, throttle.trackedIpCount())
        assertEquals(GatewayAuthOutcome.Recorded(1, 499), throttle.recordAuthFailure(gatIp(1), base + 1))
        assertEquals(GatewayAuthOutcome.Recorded(2, 498), throttle.recordAuthFailure(gatIp(2), base + 1))
        assertEquals(GatewayAuthOutcome.Recorded(2, 498), throttle.recordAuthFailure(gatIp(4096), base + 1))
        assertEquals(4096, throttle.trackedIpCount())
    }

    @Test
    fun gatOverflowPrunesExpiredQueuesBeforeEvictingLiveEntries() {
        val throttle = gatThrottle(maxFailures = 500, windowSeconds = 60L, banMinutes = 1L)
        val base = 30_000_000L
        for (i in 1..4096) {
            throttle.recordAuthFailure(gatIp(i), base)
        }
        assertEquals(4096, throttle.trackedIpCount())
        // 61_000 ms 后全部旧时间戳都过期（61_000 > 60_000）：加入新 IP 时只做清理，不做驱逐。
        val now = base + 61_000L
        assertEquals(GatewayAuthOutcome.Recorded(1, 499), throttle.recordAuthFailure("203.0.113.200", now))
        assertEquals(1, throttle.trackedIpCount())
        // 旧 IP 回来时从头计数。
        assertEquals(GatewayAuthOutcome.Recorded(1, 499), throttle.recordAuthFailure(gatIp(1), now + 1))
        assertEquals(GatewayAuthOutcome.Recorded(1, 499), throttle.recordAuthFailure(gatIp(2), now + 2))
        assertEquals(3, throttle.trackedIpCount())
    }

    @Test
    fun gatWindowCapNeverRemovesBans() {
        val throttle = gatThrottle(maxFailures = 3, windowSeconds = 3_600L, banMinutes = 60L)
        val bannedIp = "198.51.100.9"
        val base = 40_000_000L
        repeat(3) { throttle.recordAuthFailure(bannedIp, base + it) }
        assertEquals(1, throttle.activeBanCount())
        assertEquals(0, throttle.trackedIpCount())

        for (i in 1..4096) {
            assertEquals(GatewayAuthOutcome.Recorded(1, 2), throttle.recordAuthFailure(gatIp(i), base + 100L + i))
        }
        assertEquals(4096, throttle.trackedIpCount())
        // 再挤入一个来源触发驱逐，封禁条目仍独立保留。
        assertEquals(GatewayAuthOutcome.Recorded(1, 2), throttle.recordAuthFailure(gatIp(4097), base + 100_000L))
        assertEquals(4096, throttle.trackedIpCount())
        val block = throttle.checkBlocked(bannedIp, base + 100_001L)
        assertNotNull(block)
        assertEquals(1, throttle.activeBanCount())
        // 封禁到期后才从计数中消失，与窗口容量无关。
        assertNull(throttle.checkBlocked(bannedIp, base + 60 * 60_000L + 2))
        assertEquals(0, throttle.activeBanCount())
    }

    // ------------------------------------------------------------------
    // 并发（对应上游 Mutex<RuntimeState> 的串行化）
    // ------------------------------------------------------------------

    @Test
    fun gatConcurrentFailuresOnDistinctIpsAreAllCounted() {
        val throttle = gatThrottle(maxFailures = 500, windowSeconds = 3_600L, banMinutes = 1L)
        val base = 50_000_000L
        val threads = 8
        val ipsPerThread = 32
        val failures = 50
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val start = CountDownLatch(1)
            val futures = (0 until threads).map { t ->
                pool.submit<List<GatewayAuthOutcome>> {
                    start.await(5, TimeUnit.SECONDS)
                    val outcomes = ArrayList<GatewayAuthOutcome>(ipsPerThread)
                    for (n in 1..ipsPerThread) {
                        val ip = "10.20.$t.$n"
                        var last: GatewayAuthOutcome? = null
                        for (k in 1..failures) {
                            last = throttle.recordAuthFailure(ip, base + k)
                        }
                        outcomes.add(last!!)
                    }
                    outcomes
                }
            }
            start.countDown()
            for (future in futures) {
                val outcomes = future.get(30, TimeUnit.SECONDS)
                assertEquals(ipsPerThread, outcomes.size)
                for (outcome in outcomes) {
                    assertEquals(GatewayAuthOutcome.Recorded(failures, 500 - failures), outcome)
                }
            }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(threads * ipsPerThread, throttle.trackedIpCount())
        assertEquals(0, throttle.activeBanCount())
        // 并发结束后计数完整：每个 IP 再失败一次得到 51 次。
        for (t in 0 until threads) {
            for (n in 1..ipsPerThread) {
                assertEquals(
                    GatewayAuthOutcome.Recorded(failures + 1, 500 - failures - 1),
                    throttle.recordAuthFailure("10.20.$t.$n", base + 10_000L),
                )
            }
        }
        assertEquals(256, throttle.trackedIpCount())
    }

    @Test
    fun gatConcurrentFailuresOnSameIpReachThresholdOnceWithoutLostIncrements() {
        val throttle = gatThrottle(maxFailures = 500, windowSeconds = 3_600L, banMinutes = 3L)
        val ip = "203.0.113.250"
        val base = 60_000_000L
        val threads = 8
        val perThread = 40 // 合计 320 次，低于阈值 500，全部应为 Recorded
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val start = CountDownLatch(1)
            val futures = (0 until threads).map { t ->
                pool.submit<GatewayAuthOutcome> {
                    start.await(5, TimeUnit.SECONDS)
                    var last: GatewayAuthOutcome? = null
                    for (k in 1..perThread) {
                        last = throttle.recordAuthFailure(ip, base + t * 1_000L + k)
                    }
                    last!!
                }
            }
            start.countDown()
            for (future in futures) {
                assertTrue(future.get(30, TimeUnit.SECONDS) is GatewayAuthOutcome.Recorded)
            }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, throttle.trackedIpCount())
        assertEquals(0, throttle.activeBanCount())
        val now = base + 20_000L
        // 累计已记 320 次：再失败 179 次到 499，第 180 次刚好触发封禁（只触发一次）。
        for (k in 1..179) {
            assertEquals(GatewayAuthOutcome.Recorded(320 + k, 500 - (320 + k)), throttle.recordAuthFailure(ip, now + k))
        }
        val banned = gatBanned(throttle.recordAuthFailure(ip, now + 1_000L))
        assertEquals(3L, banned.durationMinutes)
        assertEquals(1, banned.strikes)
        assertEquals(now + 1_000L + 3 * 60_000L, banned.expiresAt)
        assertEquals(1, throttle.activeBanCount())
    }
}

// ----------------------------------------------------------------------
// 测试辅助（`gat` 前缀）
// ----------------------------------------------------------------------
/** 10.x.y.z 形式的测试来源 IP（1..4097 互不相同）。 */
private fun gatIp(index: Int): String =
    "10.${(index ushr 16) and 0xff}.${(index ushr 8) and 0xff}.${index and 0xff}"

/** 用给定字段构造并配置一个 [GatewayAuthThrottle]（要求配置合法）。 */
private fun gatThrottle(
    maxFailures: Int = DEFAULT_GATEWAY_MAX_FAILURES,
    windowSeconds: Long = DEFAULT_GATEWAY_WINDOW_SECONDS,
    banMinutes: Long = DEFAULT_GATEWAY_BAN_MINUTES,
    enabled: Boolean = true,
    exemptLoopback: Boolean = true,
): GatewayAuthThrottle = GatewayAuthThrottle().also { throttle ->
    val settings = throttle.updateSettings(
        GatewayAuthThrottlePatch(
            enabled = enabled,
            maxFailures = maxFailures,
            windowSeconds = windowSeconds,
            banMinutes = banMinutes,
            exemptLoopback = exemptLoopback,
        ),
    ).getOrNull() ?: throw AssertionError("invalid test settings")
    check(settings.maxFailures == maxFailures && settings.windowSeconds == windowSeconds && settings.banMinutes == banMinutes)
}

private fun gatBanned(outcome: GatewayAuthOutcome): GatewayAuthOutcome.Banned {
    if (outcome is GatewayAuthOutcome.Banned) return outcome
    throw AssertionError("expected GatewayAuthOutcome.Banned but was $outcome")
}
