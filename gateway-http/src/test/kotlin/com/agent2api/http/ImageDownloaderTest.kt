package com.agent2api.http

import com.agent2api.core.GatewayError
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * 图片下载重试/超时/状态码对齐源 `api/image_output.rs::retry_download` + `download_once`：
 * 3 次尝试、1000/2000ms 退避、可重试集合（DNS、连接/发送、读取中断、408/429/5xx 排除 501/505）、
 * 30s 响应头超时与 25s 分块空闲超时映射 504 `image_download_failed`，其余失败立即返回。
 */
class ImageDownloaderTest {

    private val loopback: (String) -> List<InetAddress> = { listOf(InetAddress.getByName("127.0.0.1")) }
    private val allowAll: (InetAddress) -> Boolean = { true }

    private fun MockWebServer.target(path: String): String =
        url(path).newBuilder().host("images.test").build().toString()

    private suspend fun expectGatewayError(downloader: ImageFetcher, url: String): GatewayError =
        try {
            downloader.fetch(url)
            throw AssertionError("应当失败：$url")
        } catch (error: GatewayError) {
            error
        }

    private fun assertGatewayError(error: GatewayError, status: Int, code: String, message: String) {
        assertEquals(status, error.status)
        assertEquals(code, error.code)
        assertEquals(message, error.message.orEmpty())
    }

    @Test
    fun defaultsMatchUpstreamDownloadPolicy() {
        assertEquals(3, SafeImageDownloader.DOWNLOAD_MAX_ATTEMPTS)
        assertEquals(30_000L, SafeImageDownloader.DOWNLOAD_HEADER_TIMEOUT_MILLIS)
        assertEquals(25_000L, SafeImageDownloader.DOWNLOAD_CHUNK_IDLE_TIMEOUT_MILLIS)
        assertEquals(listOf(1_000L, 2_000L), SafeImageDownloader.DOWNLOAD_RETRY_BACKOFF_MILLIS)
    }

    @Test
    fun retryableStatusPolicyMatchesUpstream() {
        for (code in listOf(408, 429, 500, 502, 503, 504, 599)) {
            assertTrue("应可重试：$code", SafeImageDownloader.isRetryableStatus(code))
        }
        for (code in listOf(400, 401, 403, 404, 409, 501, 505, 300, 302)) {
            assertFalse("不应重试：$code", SafeImageDownloader.isRetryableStatus(code))
        }
    }

    @Test
    fun retriesRetryableStatusWithUpstreamBackoffThenSucceeds() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val payload = byteArrayOf(1, 2, 3, 4)
            server.enqueue(MockResponse().setResponseCode(503).setBody("busy"))
            server.enqueue(MockResponse().setResponseCode(429).setBody("slow down"))
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)))
            val sleeps = mutableListOf<Long>()
            val downloader = SafeImageDownloader(
                resolver = loopback,
                addressAllowed = allowAll,
                retrySleep = { sleeps.add(it) },
            )
            val bytes = downloader.fetch(server.target("/a.png"))
            assertArrayEquals(payload, bytes)
            assertEquals(3, server.requestCount)
            assertEquals(listOf(1_000L, 2_000L), sleeps)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun exhaustsThreeAttemptsAndSurfacesTheLastError() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(503).setBody("busy"))
            server.enqueue(MockResponse().setResponseCode(500).setBody("oops"))
            server.enqueue(MockResponse().setResponseCode(502).setBody("bad gateway"))
            val sleeps = mutableListOf<Long>()
            val downloader = SafeImageDownloader(
                resolver = loopback,
                addressAllowed = allowAll,
                retrySleep = { sleeps.add(it) },
            )
            val error = expectGatewayError(downloader, server.target("/a.png"))
            assertGatewayError(error, 502, "image_generation_error", "下载生成图片失败（HTTP 502）")
            assertEquals(3, server.requestCount)
            assertEquals(listOf(1_000L, 2_000L), sleeps)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun deterministicStatusFailsImmediatelyWithoutRetry() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(404).setBody("missing"))
            val sleeps = mutableListOf<Long>()
            val downloader = SafeImageDownloader(
                resolver = loopback,
                addressAllowed = allowAll,
                retrySleep = { sleeps.add(it) },
            )
            val error = expectGatewayError(downloader, server.target("/a.png"))
            assertGatewayError(error, 502, "image_generation_error", "下载生成图片失败（HTTP 404）")
            assertEquals(1, server.requestCount)
            assertEquals(emptyList<Long>(), sleeps)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun retryRestartsTheWholeRedirectChainFromOriginalUrl() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val payload = byteArrayOf(7, 7, 7)
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/next.png"))
            server.enqueue(MockResponse().setResponseCode(503).setBody("busy"))
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/next.png"))
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)))
            val sleeps = mutableListOf<Long>()
            val downloader = SafeImageDownloader(
                resolver = loopback,
                addressAllowed = allowAll,
                retrySleep = { sleeps.add(it) },
            )
            val bytes = downloader.fetch(server.target("/a.png"))
            assertArrayEquals(payload, bytes)
            assertEquals(listOf(1_000L), sleeps)
            val paths = (0 until 4).map { server.takeRequest(1, TimeUnit.SECONDS)?.path }
            assertEquals(listOf("/a.png", "/next.png", "/a.png", "/next.png"), paths)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun slowHeadersAreARetryable504WithUpstreamMessage() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            repeat(3) {
                server.enqueue(
                    MockResponse().setResponseCode(200).setHeadersDelay(2_000, TimeUnit.MILLISECONDS).setBody("late"),
                )
            }
            // 响应头超时从发起请求时开始计时（30s 预算覆盖建连+发送，与上游 timeout(send()) 一致），
            // 所以尝试次数用解析次数证明，不假设每次尝试都已在服务端被记录（CI 负载下 150ms 建连可能来不及）。
            var attempts = 0
            val sleeps = mutableListOf<Long>()
            val downloader = SafeImageDownloader(
                resolver = { host ->
                    attempts += 1
                    loopback(host)
                },
                addressAllowed = allowAll,
                connectTimeoutMillis = 2_000,
                headerTimeoutMillis = 600,
                retrySleep = { sleeps.add(it) },
            )
            val error = expectGatewayError(downloader, server.target("/a.png"))
            assertGatewayError(error, 504, "image_download_failed", "下载上游生成图片超时（未携带账号凭证）")
            assertEquals(3, attempts)
            assertEquals(listOf(1_000L, 2_000L), sleeps)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun headerTimeoutRecoversOnNextAttempt() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val payload = byteArrayOf(5, 6)
            server.enqueue(
                MockResponse().setResponseCode(200).setHeadersDelay(2_000, TimeUnit.MILLISECONDS).setBody("late"),
            )
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)))
            val sleeps = mutableListOf<Long>()
            val downloader = SafeImageDownloader(
                resolver = loopback,
                addressAllowed = allowAll,
                connectTimeoutMillis = 2_000,
                headerTimeoutMillis = 1_000,
                retrySleep = { sleeps.add(it) },
            )
            val bytes = downloader.fetch(server.target("/a.png"))
            assertArrayEquals(payload, bytes)
            assertEquals(listOf(1_000L), sleeps)
            assertEquals(2, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun idleBodyChunksAreARetryable504WithUpstreamMessage() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            repeat(3) {
                server.enqueue(
                    MockResponse().setResponseCode(200).setBodyDelay(600, TimeUnit.MILLISECONDS).setBody("late body"),
                )
            }
            val sleeps = mutableListOf<Long>()
            val downloader = SafeImageDownloader(
                resolver = loopback,
                addressAllowed = allowAll,
                readTimeoutMillis = 150,
                headerTimeoutMillis = 1_500,
                retrySleep = { sleeps.add(it) },
            )
            val error = expectGatewayError(downloader, server.target("/a.png"))
            assertGatewayError(error, 504, "image_download_failed", "生成图片下载超时（未携带账号凭证）")
            assertEquals(listOf(1_000L, 2_000L), sleeps)
            repeat(3) { assertNotNull(server.takeRequest(1, TimeUnit.SECONDS)) }
            assertEquals(3, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun idleBodyChunkTimeoutRecoversOnNextAttempt() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val payload = byteArrayOf(8, 8, 8)
            server.enqueue(
                MockResponse().setResponseCode(200).setBodyDelay(600, TimeUnit.MILLISECONDS).setBody("late body"),
            )
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)))
            val sleeps = mutableListOf<Long>()
            val downloader = SafeImageDownloader(
                resolver = loopback,
                addressAllowed = allowAll,
                readTimeoutMillis = 150,
                headerTimeoutMillis = 1_500,
                retrySleep = { sleeps.add(it) },
            )
            val bytes = downloader.fetch(server.target("/a.png"))
            assertArrayEquals(payload, bytes)
            assertEquals(listOf(1_000L), sleeps)
            assertEquals(2, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun dnsFailureIsRetriedAndSurfacesLastLookupError() = runBlocking {
        var lookups = 0
        val sleeps = mutableListOf<Long>()
        val downloader = SafeImageDownloader(
            resolver = {
                lookups += 1
                throw UnknownHostException("no such host")
            },
            addressAllowed = allowAll,
            retrySleep = { sleeps.add(it) },
        )
        val error = expectGatewayError(downloader, "http://images.test/a.png")
        assertGatewayError(error, 502, "image_generation_error", "无法解析上游图片下载主机")
        assertEquals(3, lookups)
        assertEquals(listOf(1_000L, 2_000L), sleeps)
    }

    @Test
    fun emptyAddressListIsFatalAndNotRetried() = runBlocking {
        var lookups = 0
        val sleeps = mutableListOf<Long>()
        val downloader = SafeImageDownloader(
            resolver = {
                lookups += 1
                emptyList<InetAddress>()
            },
            addressAllowed = allowAll,
            retrySleep = { sleeps.add(it) },
        )
        val error = expectGatewayError(downloader, "http://images.test/a.png")
        assertGatewayError(error, 502, "image_generation_error", "拒绝从本机或内网地址下载上游图片")
        assertEquals(1, lookups)
        assertEquals(emptyList<Long>(), sleeps)
    }

    @Test
    fun connectionFailureIsRetriedThenSurfacesTransportError() = runBlocking {
        val server = MockWebServer()
        server.start()
        val url = server.target("/a.png")
        server.shutdown()
        val sleeps = mutableListOf<Long>()
        val downloader = SafeImageDownloader(
            resolver = loopback,
            addressAllowed = allowAll,
            connectTimeoutMillis = 1_000,
            retrySleep = { sleeps.add(it) },
        )
        val error = expectGatewayError(downloader, url)
        assertGatewayError(error, 502, "image_generation_error", "下载上游生成图片失败（未携带账号凭证）")
        assertEquals(listOf(1_000L, 2_000L), sleeps)
    }
}
