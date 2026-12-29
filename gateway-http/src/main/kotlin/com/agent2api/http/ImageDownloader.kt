package com.agent2api.http

import com.agent2api.core.GatewayError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 参考图外链下载器：把 `images[].image_url` 里的 http(s) 链接下载成字节。 */
fun interface ImageFetcher {
    suspend fun fetch(url: String): ByteArray
}

/**
 * 参考图外链的安全下载器（对齐源 `api/image_output.rs::download`）。
 *
 * 规则：只用无凭证、不走系统代理、不跟随 OkHttp 重定向、不存 Cookie 的专用客户端；每一跳都校验
 * 协议/凭证、自己解析 DNS 并要求全部地址是公网地址后把 DNS 固定在已校验的地址上；最多 4 次跳转，
 * 正文最多 32 MiB。
 *
 * 重试与超时对齐源 `retry_download` / `download_once`：每次 `fetch` 最多尝试 3 次，重试间隔
 * 1000ms、2000ms；只有可重试失败才重试（DNS 解析失败、建立连接/发送失败、响应头等待超过 30s、
 * 分块读取空闲超过 25s、读取中断、HTTP 408/429/5xx 且排除 501/505）。其余失败（URL/凭证/主机、
 * 非公网地址、跳转超限、不可重试状态码、超过 32 MiB）立即失败。重试耗尽后抛出最后一次错误；
 * 响应头/分块空闲超时为 504 `image_download_failed`，其余下载失败为 502 `image_generation_error`。
 * 每次尝试都从原始 URL 重新走完整跳转链。
 */
class SafeImageDownloader(
    private val resolver: (String) -> List<InetAddress> = { host -> InetAddress.getAllByName(host).toList() },
    private val addressAllowed: (InetAddress) -> Boolean = ::isPublicAddress,
    private val maxBytes: Int = MAX_DOWNLOAD_BYTES,
    private val connectTimeoutMillis: Long = 30_000,
    private val readTimeoutMillis: Long = DOWNLOAD_CHUNK_IDLE_TIMEOUT_MILLIS,
    private val headerTimeoutMillis: Long = DOWNLOAD_HEADER_TIMEOUT_MILLIS,
    private val maxAttempts: Int = DOWNLOAD_MAX_ATTEMPTS,
    private val retryBackoffMillis: List<Long> = DOWNLOAD_RETRY_BACKOFF_MILLIS,
    private val retrySleep: suspend (Long) -> Unit = { delay(it) },
) : ImageFetcher {

    override suspend fun fetch(url: String): ByteArray = withContext(Dispatchers.IO) {
        val attempts = maxAttempts.coerceAtLeast(1)
        var lastError: GatewayError? = null
        for (attempt in 0 until attempts) {
            try {
                return@withContext downloadOnce(url)
            } catch (stopped: DownloadFailure) {
                if (!stopped.retryable) throw stopped.error
                lastError = stopped.error
                if (attempt + 1 < attempts && retryBackoffMillis.isNotEmpty()) {
                    retrySleep(retryBackoffMillis[minOf(attempt, retryBackoffMillis.size - 1)])
                }
            }
        }
        throw lastError ?: failure("下载上游生成图片失败（未携带账号凭证）")
    }

    /** 单次尝试：从原始 URL 开始走完整条跳转链（对齐源 `download_once`）。 */
    private suspend fun downloadOnce(url: String): ByteArray {
        var current = url
        for (hop in 0..MAX_REDIRECTS) {
            val target = parseTarget(current)
            val addresses = resolveAddresses(target)
            val client = OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .proxy(Proxy.NO_PROXY)
                .cookieJar(CookieJar.NO_COOKIES)
                .retryOnConnectionFailure(false)
                .connectTimeout(connectTimeoutMillis, TimeUnit.MILLISECONDS)
                // 不用 OkHttp 的 readTimeout：响应头等待用 headerTimeoutMillis，正文用分块空闲 watchdog。
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> = addresses
                })
                .build()
            val request = Request.Builder().url(target.toString()).get().build()
            val call = client.newCall(request)
            val response = try {
                awaitHeaders(call)
            } catch (_: IOException) {
                throw retryable(failure("下载上游生成图片失败（未携带账号凭证）"))
            } ?: throw retryable(timeoutFailure("下载上游生成图片超时（未携带账号凭证）"))
            try {
                if (response.code in 300..399) {
                    val location = response.header("Location")
                        ?: throw fatal(failure("图片下载跳转缺少 Location"))
                    if (hop == MAX_REDIRECTS) throw fatal(failure("生成图片下载跳转次数超限"))
                    current = try {
                        URI(current).resolve(location).toString()
                    } catch (_: Exception) {
                        throw fatal(failure("图片下载跳转地址无效"))
                    }
                } else if (response.code !in 200..299) {
                    val error = failure("下载生成图片失败（HTTP ${response.code}）")
                    if (isRetryableStatus(response.code)) throw retryable(error)
                    throw fatal(error)
                } else {
                    val declared = response.header("Content-Length")?.trim()?.toLongOrNull()
                    if (declared != null && declared > maxBytes) throw fatal(tooLarge())
                    val source = response.body?.byteStream() ?: return ByteArray(0)
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    val idleExpired = AtomicBoolean(false)
                    coroutineScope {
                        while (true) {
                            val watchdog = launch {
                                delay(readTimeoutMillis)
                                idleExpired.set(true)
                                call.cancel()
                            }
                            val read = try {
                                source.read(buffer)
                            } catch (_: IOException) {
                                if (idleExpired.get()) {
                                    throw retryable(timeoutFailure("生成图片下载超时（未携带账号凭证）"))
                                }
                                throw retryable(failure("生成图片下载中断"))
                            } finally {
                                watchdog.cancel()
                            }
                            if (read < 0) break
                            if (out.size().toLong() + read > maxBytes) throw fatal(tooLarge())
                            out.write(buffer, 0, read)
                        }
                    }
                    return out.toByteArray()
                }
            } finally {
                runCatching { response.close() }
            }
        }
        throw fatal(failure("生成图片下载跳转次数超限"))
    }

    /** 等待响应头：整体不超过 headerTimeoutMillis（对齐源 `DOWNLOAD_HEADER_TIMEOUT`）。 */
    private suspend fun awaitHeaders(call: Call): Response? =
        withTimeoutOrNull(headerTimeoutMillis) {
            suspendCancellableCoroutine<Response> { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        if (continuation.isActive) continuation.resume(response) else response.close()
                    }
                })
            }
        }

    private fun parseTarget(link: String): URI {
        val uri = try {
            URI(link)
        } catch (_: Exception) {
            throw fatal(failure("上游返回了无效图片链接"))
        }
        val scheme = uri.scheme?.lowercase()
        if ((scheme != "http" && scheme != "https") || !uri.userInfo.isNullOrEmpty()) {
            throw fatal(failure("上游图片链接的协议或凭证不符合安全要求"))
        }
        if (uri.host.isNullOrBlank()) throw fatal(failure("上游图片链接缺少主机"))
        return uri
    }

    private fun resolveAddresses(uri: URI): List<InetAddress> {
        val host = uri.host ?: throw fatal(failure("上游图片链接缺少主机"))
        val bare = host.removePrefix("[").removeSuffix("]")
        val addresses = try {
            if (isIpLiteral(bare)) listOf(InetAddress.getByName(bare)) else resolver(host)
        } catch (_: IOException) {
            throw retryable(failure("无法解析上游图片下载主机"))
        }
        if (addresses.isEmpty() || addresses.any { !addressAllowed(it) }) {
            throw fatal(failure("拒绝从本机或内网地址下载上游图片"))
        }
        return addresses
    }

    private fun tooLarge(): GatewayError =
        failure("生成图片超过 ${formatLimit(maxBytes)} 下载上限")

    private fun failure(message: String): GatewayError =
        GatewayError(502, message, code = "image_generation_error")

    private fun timeoutFailure(message: String): GatewayError =
        GatewayError(504, message, code = "image_download_failed")

    private fun fatal(error: GatewayError): DownloadFailure =
        DownloadFailure(error, retryable = false)

    private fun retryable(error: GatewayError): DownloadFailure =
        DownloadFailure(error, retryable = true)

    private class DownloadFailure(val error: GatewayError, val retryable: Boolean) : Exception(error.message)

    companion object {
        const val MAX_DOWNLOAD_BYTES = 32 * 1024 * 1024
        private const val MAX_REDIRECTS = 4
        const val DOWNLOAD_HEADER_TIMEOUT_MILLIS = 30_000L
        const val DOWNLOAD_CHUNK_IDLE_TIMEOUT_MILLIS = 25_000L
        const val DOWNLOAD_MAX_ATTEMPTS = 3
        val DOWNLOAD_RETRY_BACKOFF_MILLIS: List<Long> = listOf(1_000L, 2_000L)

        /** 对齐源 `download_retryable_status`：408/429/500-599，但排除 501/505。 */
        internal fun isRetryableStatus(code: Int): Boolean =
            (code == 408 || code == 429 || code in 500..599) && code != 501 && code != 505
    }
}

internal fun formatLimit(bytes: Int): String =
    if (bytes % (1024 * 1024) == 0) "${bytes / (1024 * 1024)} MiB" else "$bytes 字节"

internal fun isIpLiteral(host: String): Boolean =
    host.contains(':') || Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(host)

/** 公网地址判定（源 `image_output.rs::is_public_address`）：非公网一律拒绝。 */
fun isPublicAddress(address: InetAddress): Boolean {
    val bytes = address.address
    if (bytes.size == 4) return isPublicV4(
        bytes[0].toInt() and 0xff, bytes[1].toInt() and 0xff, bytes[2].toInt() and 0xff, bytes[3].toInt() and 0xff,
    )
    if (bytes.size == 16) {
        val mapped = (0..9).all { bytes[it].toInt() == 0 } &&
            (bytes[10].toInt() and 0xff) == 0xff && (bytes[11].toInt() and 0xff) == 0xff
        if (mapped) {
            return isPublicV4(
                bytes[12].toInt() and 0xff, bytes[13].toInt() and 0xff,
                bytes[14].toInt() and 0xff, bytes[15].toInt() and 0xff,
            )
        }
        val first = ((bytes[0].toInt() and 0xff) shl 8) or (bytes[1].toInt() and 0xff)
        if (address.isLoopbackAddress || address.isAnyLocalAddress || address.isMulticastAddress) return false
        if ((first and 0xfe00) == 0xfc00) return false
        if ((first and 0xffc0) == 0xfe80) return false
        if (first == 0x2001 && ((bytes[2].toInt() and 0xff) shl 8 or (bytes[3].toInt() and 0xff)) == 0x0db8) return false
        return (first and 0xe000) == 0x2000
    }
    return false
}

private fun isPublicV4(a: Int, b: Int, c: Int, d: Int): Boolean {
    if (a == 0 || a >= 224) return false
    if (a == 10) return false
    if (a == 127) return false
    if (a == 169 && b == 254) return false
    if (a == 172 && b in 16..31) return false
    if (a == 192 && b == 168) return false
    if (a == 100 && b in 64..127) return false
    if (a == 198 && (b == 18 || b == 19)) return false
    if (a == 192 && b == 0 && c == 2) return false
    if (a == 198 && b == 51 && c == 100) return false
    if (a == 203 && b == 0 && c == 113) return false
    if (a == 255 && b == 255 && c == 255 && d == 255) return false
    return true
}
