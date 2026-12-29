package com.agent2api.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

/**
 * [ImageFetchPolicy] 穷举测试：对齐源 `api/image_output.rs` v3.7.6（常量 L20-24、
 * `download_retryable_status` L135-138、`retry_download` L140-160、`download_once`
 * L170-275、上游单测 L488-539）。无网络 I/O，全部纯决策。
 */
class ImageFetchPolicyTest {

    // ── 常量 ────────────────────────────────────────────────────────────────────────
    @Test
    fun constantsMatchUpstreamV376() {
        assertEquals(32L * 1024 * 1024, ImageFetchPolicy.MAX_IMAGE_BYTES)
        assertEquals(4, ImageFetchPolicy.MAX_REDIRECTS)
        assertEquals(5, ImageFetchPolicy.MAX_REQUESTS_PER_ATTEMPT)
        assertEquals(3, ImageFetchPolicy.MAX_ATTEMPTS)
        assertEquals(30_000L, ImageFetchPolicy.HEADER_TIMEOUT_MS)
        assertEquals(25_000L, ImageFetchPolicy.CHUNK_IDLE_TIMEOUT_MS)
        assertEquals(listOf(1_000L, 2_000L), ImageFetchPolicy.RETRY_BACKOFF_MS)
        assertEquals("image_generation_error", ImageFetchPolicy.CODE_GENERATION_ERROR)
        assertEquals("image_download_failed", ImageFetchPolicy.CODE_DOWNLOAD_FAILED)
    }

    // ── 可重试状态码（源单测 488-499 + 边界穷举）─────────────────────────────────────
    @Test
    fun retryableStatusMatrix() {
        val retryable = listOf(408, 429, 500, 502, 503, 504, 506, 507, 508, 510, 599)
        for (status in retryable) assertTrue("$status 应可重试", ImageFetchPolicy.isRetryableStatus(status))
        val fatal = listOf(100, 200, 204, 301, 304, 399, 400, 401, 403, 404, 409, 410, 418, 425, 431, 451, 501, 505)
        for (status in fatal) assertFalse("$status 不可重试", ImageFetchPolicy.isRetryableStatus(status))
        assertFalse(ImageFetchPolicy.isRetryableStatus(600))
    }

    @Test
    fun successAndRedirectWindowsFollowReqwestSemantics() {
        val success = listOf(200, 201, 204, 299)
        for (status in success) assertTrue(status.toString(), ImageFetchPolicy.isSuccessStatus(status))
        assertFalse(ImageFetchPolicy.isSuccessStatus(199))
        assertFalse(ImageFetchPolicy.isSuccessStatus(300))
        val redirect = listOf(300, 301, 302, 304, 307, 308, 399)
        for (status in redirect) assertTrue(status.toString(), ImageFetchPolicy.isRedirectStatus(status))
        assertFalse(ImageFetchPolicy.isRedirectStatus(299))
        assertFalse(ImageFetchPolicy.isRedirectStatus(400))
    }

    // ── 退避 schedule（源 retry_download L146-158 的索引钳制与终止条件）───────────────
    @Test
    fun backoffScheduleFollowsUpstreamIndexClamping() {
        assertEquals(1_000L, ImageFetchPolicy.backoffAfterAttempt(0))
        assertEquals(2_000L, ImageFetchPolicy.backoffAfterAttempt(1))
        assertNull("第 3 次失败后不再等待", ImageFetchPolicy.backoffAfterAttempt(2))
        assertNull(ImageFetchPolicy.backoffAfterAttempt(9))
        assertNull("空 schedule 不等待", ImageFetchPolicy.backoffAfterAttempt(0, schedule = emptyList()))
        assertNull(ImageFetchPolicy.backoffAfterAttempt(1, schedule = emptyList()))
        assertEquals(500L, ImageFetchPolicy.backoffAfterAttempt(0, schedule = listOf(500L)))
        assertEquals(500L, ImageFetchPolicy.backoffAfterAttempt(1, schedule = listOf(500L)))
        assertNull(ImageFetchPolicy.backoffAfterAttempt(2, schedule = listOf(500L)))
        assertEquals(100L, ImageFetchPolicy.backoffAfterAttempt(0, schedule = listOf(100L, 200L, 300L, 400L)))
        assertEquals(200L, ImageFetchPolicy.backoffAfterAttempt(1, schedule = listOf(100L, 200L, 300L, 400L)))
    }

    // ── 纯重试驱动（源 retry_download）───────────────────────────────────────────────
    private class Probe<T>(private val results: List<ImageFetchPolicy.Attempt<T>>) {
        var calls = 0
        val sleeps = mutableListOf<Long>()
        fun op(): ImageFetchPolicy.Attempt<T> = results[calls++]
    }

    @Test
    fun retryDriverReturnsImmediatelyOnSuccess() {
        val probe = Probe(listOf(ok(listOf(1, 2, 3))))
        val result = ImageFetchPolicy.retryDownload(sleep = { probe.sleeps.add(it) }, op = { probe.op() })
        assertEquals(ImageFetchPolicy.Attempt.Success(listOf(1, 2, 3)), result)
        assertEquals(1, probe.calls)
        assertTrue(probe.sleeps.isEmpty())
    }

    @Test
    fun retryDriverRecoversAfterRetryableFailure() {
        val probe = Probe(
            listOf(
                ImageFetchPolicy.Attempt.Failure(ImageFetchPolicy.sendFailure()),
                ok(listOf(1, 2, 3)),
            ),
        )
        val result = ImageFetchPolicy.retryDownload(sleep = { probe.sleeps.add(it) }, op = { probe.op() })
        assertEquals(ImageFetchPolicy.Attempt.Success(listOf(1, 2, 3)), result)
        assertEquals(2, probe.calls)
        assertEquals(listOf(1_000L), probe.sleeps)
    }

    @Test
    fun retryDriverExhaustsScheduleThenReturnsLastError() {
        val first = ImageFetchPolicy.headerTimeout()
        val last = ImageFetchPolicy.sendFailure()
        val probe = Probe(
            listOf(
                ImageFetchPolicy.Attempt.Failure(first),
                ImageFetchPolicy.Attempt.Failure(ImageFetchPolicy.streamInterrupted()),
                ImageFetchPolicy.Attempt.Failure(last),
            ),
        )
        val result = ImageFetchPolicy.retryDownload(sleep = { probe.sleeps.add(it) }, op = { probe.op() })
        assertEquals(ImageFetchPolicy.Attempt.Failure(last), result)
        assertEquals(3, probe.calls)
        assertEquals(listOf(1_000L, 2_000L), probe.sleeps)
    }

    @Test
    fun retryDriverStopsOnFatalImmediately() {
        val probe = Probe(listOf(ImageFetchPolicy.Attempt.Failure(ImageFetchPolicy.unsafeLink())))
        val result = ImageFetchPolicy.retryDownload(sleep = { probe.sleeps.add(it) }, op = { probe.op() })
        assertEquals(ImageFetchPolicy.Attempt.Failure(ImageFetchPolicy.unsafeLink()), result)
        assertEquals(1, probe.calls)
        assertTrue(probe.sleeps.isEmpty())
    }

    @Test
    fun retryDriverStopsOnFatalAfterRetryableFailure() {
        val fatal = ImageFetchPolicy.tooLarge()
        val probe = Probe(
            listOf(
                ImageFetchPolicy.Attempt.Failure(ImageFetchPolicy.sendFailure()),
                ImageFetchPolicy.Attempt.Failure(fatal),
                ImageFetchPolicy.Attempt.Failure(ImageFetchPolicy.sendFailure()),
            ),
        )
        val result = ImageFetchPolicy.retryDownload(sleep = { probe.sleeps.add(it) }, op = { probe.op() })
        assertEquals(ImageFetchPolicy.Attempt.Failure(fatal), result)
        assertEquals(2, probe.calls)
        assertEquals(listOf(1_000L), probe.sleeps)
    }

    @Test
    fun retryDriverWithEmptyScheduleStillRunsAllAttempts() {
        var calls = 0
        val failure = ImageFetchPolicy.Attempt.Failure(ImageFetchPolicy.sendFailure())
        val result = ImageFetchPolicy.retryDownload(schedule = emptyList(), sleep = {}, op = {
            calls++
            failure
        })
        assertEquals(failure, result)
        assertEquals(3, calls)
    }

    @Test
    fun retryDriverClampsCustomScheduleToItsLastEntry() {
        val probe = Probe(
            listOf(
                ImageFetchPolicy.Attempt.Failure(ImageFetchPolicy.sendFailure()),
                ImageFetchPolicy.Attempt.Failure(ImageFetchPolicy.sendFailure()),
                ImageFetchPolicy.Attempt.Failure(ImageFetchPolicy.sendFailure()),
            ),
        )
        ImageFetchPolicy.retryDownload(schedule = listOf(500L), sleep = { probe.sleeps.add(it) }, op = { probe.op() })
        assertEquals(listOf(500L, 500L), probe.sleeps)
    }

    // ── URL 安全（源 download_once L175-188）────────────────────────────────────────
    @Test
    fun checkHopUrlAcceptsPlainHttpAndHttps() {
        for (link in listOf(
            "http://a.test/a.png",
            "https://a.test/x?y=1#z",
            "HTTP://A.test/",
            "http://8.8.8.8/x",
            "http://[2001:db8::1]/x",
            "http://@a.test/x",
        )) {
            val check = ImageFetchPolicy.checkHopUrl(link)
            assertTrue(link, check is ImageFetchPolicy.UrlCheck.Ok)
        }
    }

    @Test
    fun checkHopUrlRejectsSchemeOrCredentials() {
        for (link in listOf("ftp://a.test/x", "file:///etc/passwd", "http://user:pass@a.test/", "http://user@a.test/")) {
            val check = ImageFetchPolicy.checkHopUrl(link)
            assertTrue(link, check is ImageFetchPolicy.UrlCheck.Bad)
            assertEquals(ImageFetchPolicy.unsafeLink(), (check as ImageFetchPolicy.UrlCheck.Bad).failure)
        }
    }

    @Test
    fun checkHopUrlRejectsMissingHost() {
        // Java URI 语义：额外斜杠导致空主机；`http://` 本身在解析阶段即失败（见下个用例）。
        for (link in listOf("http:///a.png")) {
            val check = ImageFetchPolicy.checkHopUrl(link)
            assertTrue(link, check is ImageFetchPolicy.UrlCheck.Bad)
            assertEquals(ImageFetchPolicy.missingHost(), (check as ImageFetchPolicy.UrlCheck.Bad).failure)
        }
    }

    @Test
    fun checkHopUrlRejectsUnparseableLinks() {
        for (link in listOf("http://", "http://a b/x", "http://a.test:port/x", "http://[")) {
            val check = ImageFetchPolicy.checkHopUrl(link)
            assertTrue(link, check is ImageFetchPolicy.UrlCheck.Bad)
            assertEquals(ImageFetchPolicy.invalidLink(), (check as ImageFetchPolicy.UrlCheck.Bad).failure)
        }
    }

    // ── 重定向解析（源 L226-234）─────────────────────────────────────────────────────
    @Test
    fun resolveRedirectJoinsRelativeAndAbsoluteLocations() {
        val base = URI("http://a.test/d/1.png")
        assertEquals(
            URI("http://a.test/d/img/2.png"),
            (ImageFetchPolicy.resolveRedirect(base, "img/2.png") as ImageFetchPolicy.UrlCheck.Ok).uri,
        )
        assertEquals(
            URI("http://b.test/x"),
            (ImageFetchPolicy.resolveRedirect(base, "http://b.test/x") as ImageFetchPolicy.UrlCheck.Ok).uri,
        )
        assertEquals(
            URI("http://b.test/x"),
            (ImageFetchPolicy.resolveRedirect(base, "//b.test/x") as ImageFetchPolicy.UrlCheck.Ok).uri,
        )
        assertEquals(
            URI("https://b.test/s"),
            (ImageFetchPolicy.resolveRedirect(base, "https://b.test/s") as ImageFetchPolicy.UrlCheck.Ok).uri,
        )
    }

    @Test
    fun resolveRedirectDistinguishesMissingFromEmptyAndInvalidLocations() {
        val base = URI("http://a.test/d/1.png")
        assertEquals(
            ImageFetchPolicy.redirectMissingLocation(),
            (ImageFetchPolicy.resolveRedirect(base, null) as ImageFetchPolicy.UrlCheck.Bad).failure,
        )
        // 空 Location 头等价于自跳，会消耗一跳，最终由跳转次数上限兜底（源 url.join("") 行为）。
        assertEquals(
            ImageFetchPolicy.UrlCheck.Ok(base),
            ImageFetchPolicy.resolveRedirect(base, ""),
        )
        assertEquals(
            ImageFetchPolicy.UrlCheck.Ok(base),
            ImageFetchPolicy.resolveRedirect(base, "  "),
        )
        assertEquals(
            ImageFetchPolicy.redirectInvalidLocation(),
            (ImageFetchPolicy.resolveRedirect(base, "http://[") as ImageFetchPolicy.UrlCheck.Bad).failure,
        )
    }

    // ── 大小上限（源 L248-253 / L267-269）───────────────────────────────────────────
    @Test
    fun declaredContentLengthBoundaryAllowsExactLimit() {
        assertFalse(ImageFetchPolicy.declaredLengthTooLarge(null))
        assertFalse(ImageFetchPolicy.declaredLengthTooLarge(-1L))
        assertFalse(ImageFetchPolicy.declaredLengthTooLarge(ImageFetchPolicy.MAX_IMAGE_BYTES))
        assertTrue(ImageFetchPolicy.declaredLengthTooLarge(ImageFetchPolicy.MAX_IMAGE_BYTES + 1))
    }

    @Test
    fun streamingAccumulationBoundaryAllowsExactLimit() {
        val max = ImageFetchPolicy.MAX_IMAGE_BYTES
        assertFalse(ImageFetchPolicy.accumulationExceeds(max - 5, 5))
        assertTrue(ImageFetchPolicy.accumulationExceeds(max - 5, 6))
        assertFalse(ImageFetchPolicy.accumulationExceeds(max, 0))
        assertFalse(ImageFetchPolicy.accumulationExceeds(0, 1))
        assertTrue(ImageFetchPolicy.accumulationExceeds(max, 1))
    }

    // ── 每类失败的精确形状（源 download_once 各分支）─────────────────────────────────
    private fun assertFailure(
        failure: ImageFetchPolicy.FetchFailure,
        status: Int,
        code: String,
        message: String,
        retryable: Boolean,
    ) {
        assertEquals(status, failure.httpStatus)
        assertEquals(code, failure.code)
        assertEquals(message, failure.message)
        assertEquals(retryable, failure.retryable)
    }

    @Test
    fun fatalFailureShapesMatchUpstream() {
        assertFailure(ImageFetchPolicy.invalidLink(), 502, "image_generation_error", "上游返回了无效图片链接", false)
        assertFailure(ImageFetchPolicy.unsafeLink(), 502, "image_generation_error", "上游图片链接的协议或凭证不符合安全要求", false)
        assertFailure(ImageFetchPolicy.missingHost(), 502, "image_generation_error", "上游图片链接缺少主机", false)
        assertFailure(ImageFetchPolicy.nonPublicAddress(), 502, "image_generation_error", "拒绝从本机或内网地址下载上游图片", false)
        assertFailure(ImageFetchPolicy.redirectMissingLocation(), 502, "image_generation_error", "图片下载跳转缺少 Location", false)
        assertFailure(ImageFetchPolicy.redirectInvalidLocation(), 502, "image_generation_error", "图片下载跳转地址无效", false)
        assertFailure(ImageFetchPolicy.redirectLimit(), 502, "image_generation_error", "生成图片下载跳转次数超限", false)
        assertFailure(ImageFetchPolicy.tooLarge(), 502, "image_generation_error", "生成图片超过 32 MiB 下载上限", false)
    }

    @Test
    fun retryableFailureShapesMatchUpstream() {
        assertFailure(ImageFetchPolicy.dnsFailure(), 502, "image_generation_error", "无法解析上游图片下载主机", true)
        assertFailure(ImageFetchPolicy.headerTimeout(), 504, "image_download_failed", "下载上游生成图片超时（未携带账号凭证）", true)
        assertFailure(ImageFetchPolicy.sendFailure(), 502, "image_generation_error", "下载上游生成图片失败（未携带账号凭证）", true)
        assertFailure(ImageFetchPolicy.chunkIdleTimeout(), 504, "image_download_failed", "生成图片下载超时（未携带账号凭证）", true)
        assertFailure(ImageFetchPolicy.streamInterrupted(), 502, "image_generation_error", "生成图片下载中断", true)
    }

    @Test
    fun httpStatusFailureClassifiesByStatus() {
        assertFailure(ImageFetchPolicy.httpStatusFailure(403), 502, "image_generation_error", "下载生成图片失败（HTTP 403）", false)
        assertFailure(ImageFetchPolicy.httpStatusFailure(404), 502, "image_generation_error", "下载生成图片失败（HTTP 404）", false)
        assertFailure(ImageFetchPolicy.httpStatusFailure(501), 502, "image_generation_error", "下载生成图片失败（HTTP 501）", false)
        assertFailure(ImageFetchPolicy.httpStatusFailure(505), 502, "image_generation_error", "下载生成图片失败（HTTP 505）", false)
        assertFailure(ImageFetchPolicy.httpStatusFailure(408), 502, "image_generation_error", "下载生成图片失败（HTTP 408）", true)
        assertFailure(ImageFetchPolicy.httpStatusFailure(429), 502, "image_generation_error", "下载生成图片失败（HTTP 429）", true)
        assertFailure(ImageFetchPolicy.httpStatusFailure(503), 502, "image_generation_error", "下载生成图片失败（HTTP 503）", true)
        assertFailure(ImageFetchPolicy.httpStatusFailure(599), 502, "image_generation_error", "下载生成图片失败（HTTP 599）", true)
    }

    // ── 端到端组合：一次「可重试 → 成功」的完整决策链与源单测 501-523 对齐 ─────────────
    @Test
    fun combinedRetryThenSuccessUsesBackoffAndKeepsFailureFields() {
        var attempt = 0
        val sleeps = mutableListOf<Long>()
        val result = ImageFetchPolicy.retryDownload(sleep = { sleeps.add(it) }, op = {
            attempt++
            if (attempt == 1) {
                ImageFetchPolicy.Attempt.Failure(ImageFetchPolicy.headerTimeout())
            } else {
                ImageFetchPolicy.Attempt.Success(ByteArray(0))
            }
        })
        assertTrue(result is ImageFetchPolicy.Attempt.Success)
        assertEquals(2, attempt)
        assertEquals(listOf(1_000L), sleeps) // 第 1 次失败后退避 1s，与超时常量无关
    }

    private fun ok(value: List<Int>): ImageFetchPolicy.Attempt<List<Int>> =
        ImageFetchPolicy.Attempt.Success(value)
}
