package com.agent2api.core

import com.agent2api.provider.AccountErrorSemantic
import com.agent2api.provider.UpstreamErrorClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 对照源 `core/upstream/retry_after.rs` 与 `core/upstream/rate_limiter.rs` 的纯单测。
 *
 * 全部使用注入的 `nowMs` / 假时钟，不 sleep、不依赖真实时间与网络。
 * 上游 `retry_after.rs` 本身没有 `#[cfg(test)]`；这里按函数逐行语义补齐边界用例。
 * `rate_limiter.rs` 原有 3 个单测（zero_limit_always_allows_without_recording、
 * sliding_window_blocks_at_limit_and_releases_after_expiry、accounts_are_isolated_from_each_other）
 * 已去 sleep 化移植，并补充精确过期边界与快照方法用例。
 */
class UpstreamRetryPolicyTest {

    /** 2015-10-21T07:20:00Z；下列 HTTP 日期用例的公共基准。 */
    private val baseNow = 1_445_412_000_000L

    /** 2015-10-21T07:28:00Z（`Wed, 21 Oct 2015 07:28:00 GMT` 的 epoch millis）。 */
    private val dateReset = 1_445_412_480_000L

    // ─────────────────────────── retry_after::reset_at ───────────────────────────

    @Test
    fun missingOrUnrelatedHeadersYieldNoReset() {
        assertNull(UpstreamRetryPolicy.resetAt(emptyMap(), baseNow))
        assertNull(UpstreamRetryPolicy.resetAt(mapOf("x" to "1"), baseNow))
        assertNull(UpstreamRetryPolicy.resetAt(mapOf("retry-after-ms" to "", "retry-after" to ""), baseNow))
    }

    @Test
    fun retryAfterMsIsPreferredOverRetryAfterSeconds() {
        val reset = UpstreamRetryPolicy.resetAt(
            mapOf("retry-after-ms" to "1500", "retry-after" to "9"),
            baseNow,
        )
        assertEquals(baseNow + 1_500L, reset)
    }

    @Test
    fun retryAfterMsIsRoundedUpToNextMillisecond() {
        assertEquals(baseNow + 1L, UpstreamRetryPolicy.resetAt(mapOf("retry-after-ms" to "0.1"), baseNow))
        assertEquals(baseNow + 2L, UpstreamRetryPolicy.resetAt(mapOf("retry-after-ms" to "1.0001"), baseNow))
        assertEquals(baseNow + 1L, UpstreamRetryPolicy.resetAt(mapOf("retry-after-ms" to "1"), baseNow))
        assertEquals(baseNow + 250L, UpstreamRetryPolicy.resetAt(mapOf("retry-after-ms" to "250.0"), baseNow))
    }

    @Test
    fun retryAfterMsIsTrimmedAndMatchedCaseInsensitively() {
        assertEquals(baseNow + 250L, UpstreamRetryPolicy.resetAt(mapOf("Retry-After-Ms" to " 250 "), baseNow))
        assertEquals(baseNow + 3_000L, UpstreamRetryPolicy.resetAt(mapOf("RETRY-AFTER" to " 3 "), baseNow))
    }

    @Test
    fun retryAfterSecondsAreConvertedToMilliseconds() {
        assertEquals(baseNow + 2_000L, UpstreamRetryPolicy.resetAt(mapOf("retry-after" to "2"), baseNow))
        assertEquals(baseNow + 1_500L, UpstreamRetryPolicy.resetAt(mapOf("retry-after" to "1.5"), baseNow))
        assertEquals(baseNow + 1L, UpstreamRetryPolicy.resetAt(mapOf("retry-after" to "0.0001"), baseNow))
        assertEquals(baseNow + 1L, UpstreamRetryPolicy.resetAt(mapOf("retry-after" to "0.001"), baseNow))
        assertEquals(baseNow + 2L, UpstreamRetryPolicy.resetAt(mapOf("retry-after" to "0.0011"), baseNow))
        assertEquals(baseNow + 1L, UpstreamRetryPolicy.resetAt(mapOf("retry-after" to ".5e-3"), baseNow))
    }

    @Test
    fun invalidRetryAfterMsSyntaxFallsThroughToRetryAfter() {
        // Rust f64 文法拒绝下划线、十六进制、类型后缀；解析失败时回退到 retry-after。
        val invalid = listOf("abc", "1_500", "0x10", "1f", "1d", "1,500", "1 000", "ms", "1500ms", ".")
        for (value in invalid) {
            val reset = UpstreamRetryPolicy.resetAt(
                mapOf("retry-after-ms" to value, "retry-after" to "4"),
                baseNow,
            )
            assertEquals("retry-after-ms=$value should fall through", baseNow + 4_000L, reset)
            assertNull("retry-after-ms=$value alone should be ignored", UpstreamRetryPolicy.resetAt(mapOf("retry-after-ms" to value), baseNow))
        }
    }

    @Test
    fun unusableRetryAfterMsFallsThroughToRetryAfter() {
        // 解析成功但 after() 拒绝：非正、非有限、以及 >= i64::MAX as f64。
        val unusable = listOf("0", "0.0", "-5", "NaN", "nan", "inf", "Infinity", "-inf", "1e400", "9223372036854775807")
        for (value in unusable) {
            val reset = UpstreamRetryPolicy.resetAt(
                mapOf("retry-after-ms" to value, "retry-after" to "4"),
                baseNow,
            )
            assertEquals("retry-after-ms=$value should fall through", baseNow + 4_000L, reset)
            assertNull("retry-after-ms=$value alone should be ignored", UpstreamRetryPolicy.resetAt(mapOf("retry-after-ms" to value), baseNow))
        }
    }

    @Test
    fun retryAfterMsCheckedAddBoundaries() {
        assertEquals(Long.MAX_VALUE, UpstreamRetryPolicy.resetAt(mapOf("retry-after-ms" to "1000"), Long.MAX_VALUE - 1_000L))
        // now + 1000 溢出 -> retry-after-ms 不可用 -> 回退 retry-after=1s（同样溢出）-> null
        assertNull(UpstreamRetryPolicy.resetAt(mapOf("retry-after-ms" to "1000", "retry-after" to "1"), Long.MAX_VALUE - 100L))
        // 回退后 retry-after=1s 合法：now + 1000 = Long.MAX_VALUE
        assertEquals(Long.MAX_VALUE, UpstreamRetryPolicy.resetAt(mapOf("retry-after-ms" to "1000", "retry-after" to "1"), Long.MAX_VALUE - 1_000L))
    }

    @Test
    fun numericRetryAfterOutOfRangeReturnsNullWithoutDateFormatFallback() {
        // 上游：retry-after 只要 f64 解析成功就直接 return after(...)，结果为 None 也不再尝试 RFC 2822。
        val unusable = listOf("0", "-1", "-0.5", "NaN", "inf", "Infinity", "-inf", "1e400", "9223372036854776")
        for (value in unusable) {
            assertNull("retry-after=$value", UpstreamRetryPolicy.resetAt(mapOf("retry-after" to value), baseNow))
        }
        // 数值合法但 now + delta 溢出 -> null（不会回退日期）
        assertNull(UpstreamRetryPolicy.resetAt(mapOf("retry-after" to "1"), Long.MAX_VALUE - 100L))
        assertEquals(Long.MAX_VALUE, UpstreamRetryPolicy.resetAt(mapOf("retry-after" to "1"), Long.MAX_VALUE - 1_000L))
    }

    @Test
    fun retryAfterHttpDateInFutureIsConvertedToEpochMillis() {
        val headers = mapOf("retry-after" to "Wed, 21 Oct 2015 07:28:00 GMT")
        assertEquals(dateReset, UpstreamRetryPolicy.resetAt(headers, baseNow))
        // 默认参数取当前时间；这个 2015 年的日期对真实时钟而言已过期。
        assertNull(UpstreamRetryPolicy.resetAt(headers))
    }

    @Test
    fun retryAfterHttpDateHonorsNumericOffsets() {
        val expected = dateReset
        assertEquals(expected, UpstreamRetryPolicy.resetAt(mapOf("retry-after" to "Wed, 21 Oct 2015 12:58:00 +0530"), baseNow))
        assertEquals(expected, UpstreamRetryPolicy.resetAt(mapOf("retry-after" to "Wed, 21 Oct 2015 05:58:00 -0130"), baseNow))
        assertEquals(expected, UpstreamRetryPolicy.resetAt(mapOf("retry-after" to "Wed, 21 Oct 2015 07:28:00 +0000"), baseNow))
        assertEquals(expected, UpstreamRetryPolicy.resetAt(mapOf("retry-after" to "Wed, 21 Oct 2015 07:28:00 -0000"), baseNow))
    }

    @Test
    fun retryAfterHttpDateSupportsObsoleteRfc2822Zones() {
        val expected = dateReset
        assertEquals(expected, UpstreamRetryPolicy.resetAt(mapOf("retry-after" to "Wed, 21 Oct 2015 03:28:00 EDT"), baseNow))
        assertEquals(expected, UpstreamRetryPolicy.resetAt(mapOf("retry-after" to "Wed, 21 Oct 2015 02:28:00 CDT"), baseNow))
        assertEquals(expected, UpstreamRetryPolicy.resetAt(mapOf("retry-after" to "Wed, 21 Oct 2015 00:28:00 PDT"), baseNow))
        assertEquals(expected, UpstreamRetryPolicy.resetAt(mapOf("retry-after" to "Wed, 21 Oct 2015 07:28:00 UT"), baseNow))
        assertEquals(expected, UpstreamRetryPolicy.resetAt(mapOf("retry-after" to "Wed, 21 Oct 2015 07:28:00 GMT"), baseNow))
    }

    @Test
    fun retryAfterHttpDateAcceptsOptionalWeekdayAndSecondsAndLowercase() {
        val expected = dateReset
        assertEquals(expected, UpstreamRetryPolicy.resetAt(mapOf("retry-after" to "21 Oct 2015 07:28:00 GMT"), baseNow))
        assertEquals(expected, UpstreamRetryPolicy.resetAt(mapOf("retry-after" to "Wed, 21 Oct 2015 07:28 GMT"), baseNow))
        assertEquals(expected, UpstreamRetryPolicy.resetAt(mapOf("retry-after" to "wed, 21 oct 2015 07:28:00 gmt"), baseNow))
        assertEquals(expected, UpstreamRetryPolicy.resetAt(mapOf("retry-after" to "Wed,  21  Oct  2015  07:28:00  GMT"), baseNow))
    }

    @Test
    fun retryAfterHttpDateMustBeStrictlyAfterNow() {
        val headers = mapOf("retry-after" to "Wed, 21 Oct 2015 07:28:00 GMT")
        assertNull(UpstreamRetryPolicy.resetAt(headers, dateReset))
        assertNull(UpstreamRetryPolicy.resetAt(headers, dateReset + 1L))
        assertNull(UpstreamRetryPolicy.resetAt(headers, dateReset + 86_400_000L))
        assertEquals(dateReset, UpstreamRetryPolicy.resetAt(headers, dateReset - 1L))
    }

    @Test
    fun invalidHttpDateYieldsNull() {
        val invalid = listOf(
            "not a date",
            "Wed, 32 Oct 2015 07:28:00 GMT",
            "Wed, 0 Oct 2015 07:28:00 GMT",
            "Wed, 21 Foo 2015 07:28:00 GMT",
            "Wed, 21 Oct 2015 25:00:00 GMT",
            "Wed, 21 Oct 2015 07:60:00 GMT",
            "Wed, 21 Oct 2015 07:28:60 GMT",
            "Wed, 21 Oct 2015 07:28:00 +2500",
            "Wed, 21 Oct 2015 07:28:00 +0560",
            "Wed, 21 Oct 2015 07:28:00",
            "Wed, 21 Oct 2015 07:28:00 XYZ",
            "Wed, 21 Oct 15 07:28:00 GMT",
            "2015-10-21T07:28:00Z",
            "Wed, 21 Oct 2015 07:28:00 GMT trailing",
        )
        for (value in invalid) {
            assertNull("retry-after=$value", UpstreamRetryPolicy.resetAt(mapOf("retry-after" to value), baseNow))
        }
    }

    @Test
    fun retryAfterMsWinsOverHttpDate() {
        val headers = mapOf(
            "retry-after-ms" to "500",
            "retry-after" to "Wed, 21 Oct 2015 07:28:00 GMT",
        )
        assertEquals(baseNow + 500L, UpstreamRetryPolicy.resetAt(headers, baseNow))
    }

    // ─────────────────────────── retry_after::after / f64 ───────────────────────────

    @Test
    fun afterRoundsUpAndRejectsNonFiniteNonPositiveAndTooLargeValues() {
        assertEquals(baseNow + 1L, UpstreamRetryPolicy.after(baseNow, 0.5))
        assertEquals(baseNow + 1L, UpstreamRetryPolicy.after(baseNow, 1.0))
        assertEquals(baseNow + 2L, UpstreamRetryPolicy.after(baseNow, 1.0001))
        assertEquals(baseNow + 2L, UpstreamRetryPolicy.after(baseNow, 1.5))

        assertNull(UpstreamRetryPolicy.after(baseNow, 0.0))
        assertNull(UpstreamRetryPolicy.after(baseNow, -0.0))
        assertNull(UpstreamRetryPolicy.after(baseNow, -0.5))
        assertNull(UpstreamRetryPolicy.after(baseNow, -1.0))
        assertNull(UpstreamRetryPolicy.after(baseNow, Double.NaN))
        assertNull(UpstreamRetryPolicy.after(baseNow, Double.POSITIVE_INFINITY))
        assertNull(UpstreamRetryPolicy.after(baseNow, Double.NEGATIVE_INFINITY))
        assertNull(UpstreamRetryPolicy.after(baseNow, Long.MAX_VALUE.toDouble()))
        assertNull(UpstreamRetryPolicy.after(baseNow, 1e300))
    }

    @Test
    fun afterCheckedAddBoundaries() {
        assertEquals(Long.MAX_VALUE, UpstreamRetryPolicy.after(Long.MAX_VALUE - 10L, 10.0))
        assertNull(UpstreamRetryPolicy.after(Long.MAX_VALUE - 10L, 11.0))
        assertNull(UpstreamRetryPolicy.after(Long.MAX_VALUE, 1.0))
        // 负数 now 也能正常相加（checked_add 而非硬编码上限）
        assertEquals(baseNow, UpstreamRetryPolicy.after(baseNow - 5L, 5.0))
    }

    @Test
    fun rustFloatParserMatchesUpstreamGrammar() {
        assertEquals(1000.0, UpstreamRetryPolicy.parseRustF64("1e3")!!, 0.0)
        assertEquals(1000.0, UpstreamRetryPolicy.parseRustF64("1E+3")!!, 0.0)
        assertEquals(5.0, UpstreamRetryPolicy.parseRustF64("+5")!!, 0.0)
        assertEquals(5.0, UpstreamRetryPolicy.parseRustF64("5.")!!, 0.0)
        assertEquals(0.5, UpstreamRetryPolicy.parseRustF64(".5")!!, 0.0)
        assertEquals(-0.25, UpstreamRetryPolicy.parseRustF64("-0.25")!!, 0.0)
        assertEquals(0.01, UpstreamRetryPolicy.parseRustF64("1e-2")!!, 0.0)
        assertEquals(0.0, UpstreamRetryPolicy.parseRustF64("0")!!, 0.0)

        assertTrue(UpstreamRetryPolicy.parseRustF64("NaN")!!.isNaN())
        assertTrue(UpstreamRetryPolicy.parseRustF64("nan")!!.isNaN())
        assertTrue(UpstreamRetryPolicy.parseRustF64("-NaN")!!.isNaN())
        assertTrue(UpstreamRetryPolicy.parseRustF64("inf")!!.isInfinite() && UpstreamRetryPolicy.parseRustF64("inf")!! > 0)
        assertTrue(UpstreamRetryPolicy.parseRustF64("INFINITY")!!.isInfinite() && UpstreamRetryPolicy.parseRustF64("INFINITY")!! > 0)
        assertTrue(UpstreamRetryPolicy.parseRustF64("-Infinity")!!.isInfinite() && UpstreamRetryPolicy.parseRustF64("-Infinity")!! < 0)
        assertTrue(UpstreamRetryPolicy.parseRustF64("1e400")!!.isInfinite())

        val invalid = listOf("", " ", " 5", "5 ", "1_000", "0x10", "0x1p3", "1f", "1d", "1.2.3", ".", "+", "-", "e3", "1e", "1e+", "infinityx", "nanx", "1,5")
        for (value in invalid) {
            assertNull("f64('$value') should fail like Rust f64::from_str", UpstreamRetryPolicy.parseRustF64(value))
        }
    }

    // ─────────────────────────── retry_after::apply ───────────────────────────

    @Test
    fun applySetsHeaderResetOn429QuotaLimited() {
        val original = UpstreamErrorClass.QuotaLimited(status = 429, message = "limited")
        val updated = UpstreamRetryPolicy.apply(original, dateReset) as UpstreamErrorClass.QuotaLimited
        assertEquals(dateReset, updated.resetAt)
        assertEquals("limited", updated.message)
        assertEquals(original, updated.copy(resetAt = null))
    }

    @Test
    fun applyKeepsLaterExistingResetAt() {
        val existing = UpstreamErrorClass.QuotaLimited(status = 429, resetAt = dateReset + 10_000L)
        val updated = UpstreamRetryPolicy.apply(existing, dateReset + 5_000L)
        assertSame(existing, updated)
    }

    @Test
    fun applyAdoptsLaterHeaderResetAt() {
        val existing = UpstreamErrorClass.QuotaLimited(status = 429, resetAt = dateReset + 5_000L)
        val updated = UpstreamRetryPolicy.apply(existing, dateReset + 10_000L) as UpstreamErrorClass.QuotaLimited
        assertEquals(dateReset + 10_000L, updated.resetAt)
        val existingWithNull = UpstreamErrorClass.QuotaLimited(status = 429, resetAt = null)
        val adopted = UpstreamRetryPolicy.apply(existingWithNull, dateReset) as UpstreamErrorClass.QuotaLimited
        assertEquals(dateReset, adopted.resetAt)
    }

    @Test
    fun applyIgnoresNullHeaderReset() {
        val existing = UpstreamErrorClass.QuotaLimited(status = 429, resetAt = null)
        assertSame(existing, UpstreamRetryPolicy.apply(existing, null))
        val withReset = UpstreamErrorClass.QuotaLimited(status = 429, resetAt = dateReset)
        assertSame(withReset, UpstreamRetryPolicy.apply(withReset, null))
    }

    @Test
    fun applyIgnoresNon429QuotaLimited() {
        val otherStatus = UpstreamErrorClass.QuotaLimited(status = 503, resetAt = null, message = "busy")
        assertSame(otherStatus, UpstreamRetryPolicy.apply(otherStatus, dateReset))
        val existing = UpstreamErrorClass.QuotaLimited(status = 400, resetAt = dateReset - 10_000L)
        assertSame(existing, UpstreamRetryPolicy.apply(existing, dateReset))
    }

    @Test
    fun applyIgnoresOtherErrorClasses() {
        val classes = listOf(
            UpstreamErrorClass.TokenExpired(status = 401, message = "expired"),
            UpstreamErrorClass.ContentBlocked(status = 400, message = "blocked"),
            UpstreamErrorClass.Fatal(status = 500, message = "boom"),
        )
        for (errorClass in classes) {
            assertSame(errorClass, UpstreamRetryPolicy.apply(errorClass, dateReset))
        }
    }

    // ─────────────────────────── retry_after::with_reset ───────────────────────────

    @Test
    fun withResetIgnoresNon429Errors() {
        val serviceUnavailable = GatewayError(status = 503, message = "busy")
        assertSame(serviceUnavailable, UpstreamRetryPolicy.withReset(serviceUnavailable, dateReset + 10_000L, dateReset))
        val badRequest = GatewayError(status = 400, message = "bad", retryAfterSeconds = 5L)
        assertSame(badRequest, UpstreamRetryPolicy.withReset(badRequest, dateReset + 10_000L, dateReset))
    }

    @Test
    fun withResetIgnoresMissingOrNonFutureReset() {
        val error = GatewayError(status = 429, message = "limited")
        assertSame(error, UpstreamRetryPolicy.withReset(error, null, dateReset))
        assertSame(error, UpstreamRetryPolicy.withReset(error, dateReset, dateReset))
        assertSame(error, UpstreamRetryPolicy.withReset(error, dateReset - 1L, dateReset))
        assertSame(error, UpstreamRetryPolicy.withReset(error, Long.MIN_VALUE, dateReset))
    }

    @Test
    fun withResetRoundsRemainingUpToWholeSeconds() {
        val cases = listOf(
            1L to 1L,
            998L to 1L,
            999L to 1L,
            1_000L to 1L,
            1_001L to 2L,
            1_500L to 2L,
            1_501L to 2L,
            2_000L to 2L,
            2_001L to 3L,
            86_400_000L to 86_400L,
        )
        val error = GatewayError(status = 429, message = "limited")
        for ((remainingMs, expectedSeconds) in cases) {
            val out = UpstreamRetryPolicy.withReset(error, baseNow + remainingMs, baseNow)
            assertEquals("remaining=$remainingMs", expectedSeconds, out.retryAfterSeconds)
        }
    }

    @Test
    fun withResetUsesInjectedNowNotWallClock() {
        // dateReset 是 2015 年；若实现偷用真实墙钟，会被判成已过期而返回原错误。
        val error = GatewayError(status = 429, message = "limited")
        val out = UpstreamRetryPolicy.withReset(error, dateReset, dateReset - 1_500L)
        assertEquals(2L, out.retryAfterSeconds)
        assertEquals("2", out.retryAfterHeader())
    }

    @Test
    fun withResetPreservesAllOtherGatewayErrorFieldsAndOverwritesRetryAfter() {
        val error = GatewayError(
            status = 429,
            message = "m",
            code = "rate_limit_exceeded",
            reason = "rpm",
            retryAfterSeconds = 99L,
            upstreamCode = 6004L,
            resetAt = baseNow + 99_999L,
            accountSemantic = AccountErrorSemantic.QUOTA_EXHAUSTED,
        )
        val out = UpstreamRetryPolicy.withReset(error, baseNow + 2_500L, baseNow)
        assertEquals(3L, out.retryAfterSeconds)
        assertEquals(error.copy(retryAfterSeconds = 3L), out)
        assertEquals("3", out.retryAfterHeader())
    }

    @Test
    fun withResetHandlesExtremeResetValuesWithoutOverflow() {
        val error = GatewayError(status = 429, message = "limited")
        // resetAt=Long.MAX_VALUE, now=-1 -> 饱和相减得 Long.MAX_VALUE -> ceil(MAX/1000)
        val out = UpstreamRetryPolicy.withReset(error, Long.MAX_VALUE, -1L)
        assertEquals(9_223_372_036_854_776L, out.retryAfterSeconds)
        // now=Long.MIN_VALUE -> 剩余量 > Long.MAX_VALUE 被饱和，仍不溢出
        val out2 = UpstreamRetryPolicy.withReset(error, Long.MAX_VALUE, Long.MIN_VALUE)
        assertEquals(9_223_372_036_854_776L, out2.retryAfterSeconds)
    }

    // ─────────────────────────── rate_limiter: 构造与窗口 ───────────────────────────

    @Test
    fun defaultLimiterUsesSixtySecondWindow() {
        assertEquals(60_000L, AccountRateLimiter.DEFAULT_RPM_WINDOW_MS)
        assertEquals(60_000L, AccountRateLimiter().windowMs)
    }

    @Test
    fun windowIsClampedToOneMillisecondMinimum() {
        assertEquals(1L, AccountRateLimiter.MIN_WINDOW_MS)
        assertEquals(1L, AccountRateLimiter(windowMs = 0L).windowMs)
        assertEquals(1L, AccountRateLimiter(windowMs = -1L).windowMs)
        assertEquals(1L, AccountRateLimiter.withWindow(0L).windowMs)
        assertEquals(1L, AccountRateLimiter.withWindow(-5L).windowMs)
        assertEquals(250L, AccountRateLimiter.withWindow(250L).windowMs)
    }

    // ─────────────────────────── rate_limiter: 上游 3 个原始单测移植 ───────────────────────────

    @Test
    fun zeroLimitAlwaysAllowsWithoutRecording() {
        val limiter = AccountRateLimiter.withWindow(50L) { 1_000L }
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc-1", 0L, 1_000L))
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc-1", 0L, 1_000L))
        assertTrue(limiter.usedSnapshot(1_000L).isEmpty())
        assertTrue(limiter.snapshotWithExpiry(1_000L).isEmpty())
        assertNull(limiter.nextAvailableFor("acc-1", 0L, 1_000L))
    }

    @Test
    fun slidingWindowBlocksAtLimitAndReleasesAfterExpiry() {
        val limiter = AccountRateLimiter.withWindow(80L) { 1_000L }
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc-1", 2L, 1_000L))
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc-1", 2L, 1_000L))
        val third = limiter.tryAcquire("acc-1", 2L, 1_000L)
        val limited = third as RateAcquireResult.Limited
        assertTrue(limited.nextAvailableAtMs > 1_000L)
        assertEquals(1_080L, limited.nextAvailableAtMs)
        assertEquals(2, limiter.usedSnapshot(1_000L)["acc-1"])
        assertEquals(1_080L, limiter.nextAvailableFor("acc-1", 2L, 1_000L))

        // 窗口尚未走完的最后 1 毫秒：仍被限，答复不变。
        val stillLimited = limiter.tryAcquire("acc-1", 2L, 1_079L) as RateAcquireResult.Limited
        assertEquals(1_080L, stillLimited.nextAvailableAtMs)
        assertEquals(2, limiter.usedSnapshot(1_079L)["acc-1"])
        assertEquals(1_080L, limiter.nextAvailableFor("acc-1", 2L, 1_079L))

        // 恰好到 80ms：过期条件为 elapsed >= window -> 两条同时过期，账号键被回收。
        assertNull(limiter.nextAvailableFor("acc-1", 2L, 1_080L))
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc-1", 2L, 1_080L))
        assertEquals(1, limiter.usedSnapshot(1_080L)["acc-1"])
    }

    @Test
    fun accountsAreIsolatedFromEachOther() {
        val limiter = AccountRateLimiter(windowMs = 10_000L, clockMs = { 1_000L })
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc-a", 1L, 1_000L))
        val limited = limiter.tryAcquire("acc-a", 1L, 1_000L) as RateAcquireResult.Limited
        assertEquals(11_000L, limited.nextAvailableAtMs)
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc-b", 1L, 1_000L))
        assertEquals(mapOf("acc-a" to 1, "acc-b" to 1), limiter.usedSnapshot(1_000L))
    }

    // ─────────────────────────── rate_limiter: 边界与快照 ───────────────────────────

    @Test
    fun emptyAccountIdIsUnlimitedAndNotRecorded() {
        val limiter = AccountRateLimiter(windowMs = 100L) { 1_000L }
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("", 1L, 1_000L))
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("", 1L, 1_000L))
        assertTrue(limiter.usedSnapshot(1_000L).isEmpty())
        assertTrue(limiter.snapshotWithExpiry(1_000L).isEmpty())
        assertNull(limiter.nextAvailableFor("", 1L, 1_000L))
    }

    @Test
    fun negativeLimitIsTreatedAsUnlimitedDefensively() {
        // 上游 max_rpm 是 u64，不存在负数；Kotlin Long 入口把 <= 0 统一视为不限制。
        val limiter = AccountRateLimiter(windowMs = 100L) { 1_000L }
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc", -1L, 1_000L))
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc", Long.MIN_VALUE, 1_000L))
        assertTrue(limiter.usedSnapshot(1_000L).isEmpty())
        assertNull(limiter.nextAvailableFor("acc", -1L, 1_000L))
    }

    @Test
    fun limitAboveIntRangeStillAcquires() {
        val limiter = AccountRateLimiter(windowMs = 100L) { 1_000L }
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc", Long.MAX_VALUE, 1_000L))
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc", Long.MAX_VALUE, 1_000L))
        assertEquals(2, limiter.usedSnapshot(1_000L)["acc"])
        assertNull(limiter.nextAvailableFor("acc", Long.MAX_VALUE, 1_000L))
    }

    @Test
    fun nextAvailableIsDerivedFromOldestEntryOnly() {
        val limiter = AccountRateLimiter(windowMs = 100L) { 1_000L }
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc", 3L, 1_000L))
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc", 3L, 1_040L))
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc", 3L, 1_070L))
        val limited = limiter.tryAcquire("acc", 3L, 1_080L) as RateAcquireResult.Limited
        assertEquals(1_100L, limited.nextAvailableAtMs)
        assertEquals(1_100L, limiter.nextAvailableFor("acc", 3L, 1_080L))

        // 1_100：1000 过期（elapsed=100），新占位入队；队首变成 1_040 -> next = 1_140。
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc", 3L, 1_100L))
        val limitedAgain = limiter.tryAcquire("acc", 3L, 1_100L) as RateAcquireResult.Limited
        assertEquals(1_140L, limitedAgain.nextAvailableAtMs)
        val snap = limiter.snapshotWithExpiry(1_100L)["acc"]!!
        assertEquals(3, snap.used)
        assertEquals(1_140L, snap.expiresAtMs)
    }

    @Test
    fun rejectedAcquireDoesNotConsumeAQuotaSlot() {
        val limiter = AccountRateLimiter(windowMs = 100L) { 1_000L }
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc", 1L, 1_000L))
        assertEquals(RateAcquireResult.Limited(1_100L), limiter.tryAcquire("acc", 1L, 1_050L))
        assertEquals(RateAcquireResult.Limited(1_100L), limiter.tryAcquire("acc", 1L, 1_099L))
        // 若 1_050 那次被拒时误写入时间戳，此处到 1_100 仍会被拒；正确实现应已释放。
        assertNull(limiter.nextAvailableFor("acc", 1L, 1_100L))
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc", 1L, 1_100L))
        val snap = limiter.snapshotWithExpiry(1_100L)["acc"]!!
        assertEquals(1, snap.used)
        assertEquals(1_200L, snap.expiresAtMs)
    }

    @Test
    fun pruneUsesGreaterOrEqualWindowBoundary() {
        val limiter = AccountRateLimiter(windowMs = 100L) { 1_000L }
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc", 5L, 1_000L))
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc", 5L, 1_050L))
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc", 5L, 1_080L))
        // 1_099：1_000 记录 elapsed=99 < 100，仍在窗口内 -> 3 条
        assertEquals(3, limiter.usedSnapshot(1_099L)["acc"])
        // 1_100：1_000 elapsed=100 -> 弹出；1_050/1_080 保留 -> 2 条
        assertEquals(2, limiter.usedSnapshot(1_100L)["acc"])
        // 1_149：1_050 elapsed=99 -> 保留
        assertEquals(2, limiter.usedSnapshot(1_149L)["acc"])
        // 1_150：1_050 elapsed=100 -> 弹出 -> 仅剩 1_080 -> 1 条
        assertEquals(1, limiter.usedSnapshot(1_150L)["acc"])
        // 1_179：1_080 elapsed=99 -> 保留
        assertEquals(1, limiter.usedSnapshot(1_179L)["acc"])
        // 1_180：1_080 elapsed=100 -> 空 -> 账号键被回收
        assertTrue(limiter.usedSnapshot(1_180L).isEmpty())
    }

    @Test
    fun usedSnapshotPrunesExpiredQueuesAndDropsEmptyKeys() {
        val limiter = AccountRateLimiter(windowMs = 100L) { 1_000L }
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc-a", 5L, 1_000L))
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc-a", 5L, 1_050L))
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc-b", 5L, 1_100L))

        assertEquals(mapOf("acc-a" to 2, "acc-b" to 1), limiter.usedSnapshot(1_060L))
        assertEquals(mapOf("acc-a" to 1, "acc-b" to 1), limiter.usedSnapshot(1_100L))
        assertEquals(mapOf("acc-b" to 1), limiter.usedSnapshot(1_150L))
        assertTrue(limiter.usedSnapshot(1_200L).isEmpty())
        // 快照已回收 acc-a 的空键；过期账号的 next_available_for 也是 None。
        assertNull(limiter.nextAvailableFor("acc-a", 5L, 1_200L))
        assertNull(limiter.nextAvailableFor("acc-b", 5L, 1_200L))
        // 回收后重新计数为 1。
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc-a", 5L, 1_200L))
        assertEquals(mapOf("acc-a" to 1), limiter.usedSnapshot(1_200L))
    }

    @Test
    fun snapshotWithExpiryReportsCountAndOldestExpiry() {
        val limiter = AccountRateLimiter(windowMs = 100L) { 1_000L }
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc-a", 5L, 1_000L))
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc-a", 5L, 1_050L))
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc-b", 5L, 1_020L))

        assertEquals(
            mapOf(
                "acc-a" to AccountRateLimiter.WindowSnapshot(used = 2, expiresAtMs = 1_100L),
                "acc-b" to AccountRateLimiter.WindowSnapshot(used = 1, expiresAtMs = 1_120L),
            ),
            limiter.snapshotWithExpiry(1_060L),
        )
        assertEquals(
            mapOf(
                "acc-a" to AccountRateLimiter.WindowSnapshot(used = 1, expiresAtMs = 1_150L),
                "acc-b" to AccountRateLimiter.WindowSnapshot(used = 1, expiresAtMs = 1_120L),
            ),
            limiter.snapshotWithExpiry(1_100L),
        )
        assertEquals(
            mapOf("acc-a" to AccountRateLimiter.WindowSnapshot(used = 1, expiresAtMs = 1_150L)),
            limiter.snapshotWithExpiry(1_120L),
        )
        assertTrue(limiter.snapshotWithExpiry(1_150L).isEmpty())
    }

    @Test
    fun nextAvailableForReturnsNullWhenUnderLimitOrMissing() {
        val limiter = AccountRateLimiter(windowMs = 100L) { 1_000L }
        assertNull(limiter.nextAvailableFor("missing", 1L, 1_000L))
        assertNull(limiter.nextAvailableFor("", 1L, 1_000L))
        assertNull(limiter.nextAvailableFor("acc", 0L, 1_000L))

        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc", 2L, 1_000L))
        // 1 < 2：未满 -> None，且不删除记录。
        assertNull(limiter.nextAvailableFor("acc", 2L, 1_000L))
        assertEquals(1, limiter.usedSnapshot(1_000L)["acc"])

        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc", 2L, 1_020L))
        // 已满：最早释放时刻 = 队首 1_000 + 100。
        assertEquals(1_100L, limiter.nextAvailableFor("acc", 2L, 1_030L))
        // 放宽上限后未满 -> None。
        assertNull(limiter.nextAvailableFor("acc", 3L, 1_030L))
        // 收窄上限后仍按队首算。
        assertEquals(1_100L, limiter.nextAvailableFor("acc", 1L, 1_030L))
    }

    @Test
    fun changingLimitUsesExistingHistoryWithoutMutatingIt() {
        val limiter = AccountRateLimiter(windowMs = 100L) { 1_000L }
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc", 1L, 1_000L))
        assertEquals(RateAcquireResult.Limited(1_100L), limiter.tryAcquire("acc", 1L, 1_010L))
        // 上限放宽到 2：被拒的那次没有占位，所以此刻还可再占 1 个。
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc", 2L, 1_010L))
        assertEquals(2, limiter.usedSnapshot(1_010L)["acc"])
        assertEquals(1_100L, limiter.nextAvailableFor("acc", 2L, 1_020L))
        assertNull(limiter.nextAvailableFor("acc", 3L, 1_020L))
        assertEquals(RateAcquireResult.Limited(1_100L), limiter.tryAcquire("acc", 2L, 1_020L))
    }

    @Test
    fun clockIsUsedWhenNowIsOmitted() {
        var fakeNow = 5_000L
        val limiter = AccountRateLimiter(windowMs = 100L, clockMs = { fakeNow })
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc", 2L))
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc", 2L))
        fakeNow = 5_099L
        val limited = limiter.tryAcquire("acc", 2L) as RateAcquireResult.Limited
        assertEquals(5_100L, limited.nextAvailableAtMs)
        assertEquals(5_100L, limiter.nextAvailableFor("acc", 2L))
        assertEquals(mapOf("acc" to 2), limiter.usedSnapshot())

        fakeNow = 5_100L
        assertNull(limiter.nextAvailableFor("acc", 2L))
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc", 2L))
        assertEquals(mapOf("acc" to 1), limiter.usedSnapshot())
        assertEquals(mapOf("acc" to AccountRateLimiter.WindowSnapshot(1, 5_200L)), limiter.snapshotWithExpiry())
    }

    @Test
    fun timeBeforeFrontDoesNotPruneLikeSaturatingDuration() {
        // 上游 prune 用 now.saturating_duration_since(front)：now < front 时视为经过 0，不裁剪。
        val limiter = AccountRateLimiter(windowMs = 100L) { 1_000L }
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc", 1L, 1_000L))
        assertEquals(1, limiter.usedSnapshot(500L)["acc"])
        assertEquals(1_100L, limiter.nextAvailableFor("acc", 1L, 500L))
        assertEquals(RateAcquireResult.Limited(1_100L), limiter.tryAcquire("acc", 1L, 500L))
    }

    @Test
    fun minimumWindowOfOneMillisecondExpiresAtNextMillisecond() {
        val limiter = AccountRateLimiter(windowMs = 0L) { 1_000L }
        assertEquals(1L, limiter.windowMs)
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc", 1L, 1_000L))
        assertEquals(RateAcquireResult.Limited(1_001L), limiter.tryAcquire("acc", 1L, 1_000L))
        assertEquals(1, limiter.usedSnapshot(1_000L)["acc"])
        assertNull(limiter.nextAvailableFor("acc", 1L, 1_001L))
        assertEquals(RateAcquireResult.Acquired, limiter.tryAcquire("acc", 1L, 1_001L))
    }

    @Test
    fun concurrentAcquireReservesExactlyMaxRpmSlots() {
        val limiter = AccountRateLimiter() // 默认 60s 窗口 + 墙钟，测试应在 60s 内完成
        val threads = 8
        val attemptsPerThread = 50
        val maxRpm = 10L
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val acquired = AtomicInteger()
        val limited = AtomicInteger()
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(threads) {
                pool.execute {
                    try {
                        start.await()
                        repeat(attemptsPerThread) {
                            when (limiter.tryAcquire("acc", maxRpm)) {
                                RateAcquireResult.Acquired -> acquired.incrementAndGet()
                                is RateAcquireResult.Limited -> limited.incrementAndGet()
                            }
                        }
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue("worker threads did not finish in time", done.await(10, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
        assertEquals("atomic check-and-record must admit exactly maxRpm", 10, acquired.get())
        assertEquals(threads * attemptsPerThread - 10, limited.get())
        assertEquals(10, limiter.usedSnapshot()["acc"])
    }
}
