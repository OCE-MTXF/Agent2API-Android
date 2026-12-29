package com.agent2api.http

import com.agent2api.core.VOUCHER_FETCH_TIMEOUT_MS
import com.agent2api.core.VoucherCandidateProvider
import com.agent2api.core.VoucherEgressCandidate
import com.agent2api.core.VoucherFetchLog
import com.agent2api.core.VoucherHttpMethod
import com.agent2api.core.VoucherHttpRequest
import com.agent2api.core.VoucherHttpResponse
import com.agent2api.core.VoucherTransport
import com.agent2api.core.VoucherWebsiteClient
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * 官网福利真实出口（OkHttp）：
 * - 每次请求 6s 总超时（connect/read/write/call），流式读取并截断在 maxResponseBytes+1，用于 64KiB 判定；
 * - 默认重定向策略、不用系统代理、不存 Cookie、不带任何本地凭据；配置了上游代理时经由该代理；
 * - 日志只含出口标签与 HTTP 状态/异常类名（在 [VoucherWebsiteClient] 内组装），绝不记录响应体与优惠码。
 */
class OkHttpVoucherTransport(
    private val proxy: UpstreamProxy? = null,
    private val connectTimeoutMs: Long = VOUCHER_FETCH_TIMEOUT_MS,
) : VoucherTransport {
    override suspend fun execute(request: VoucherHttpRequest): VoucherHttpResponse = withContext(Dispatchers.IO) {
        val builder = OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(request.timeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(request.timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(request.timeoutMs, TimeUnit.MILLISECONDS)
        proxy?.applyTo(builder)
        val client = builder.build()
        try {
            val requestBuilder = Request.Builder().url(request.url)
            request.headers.forEach { (name, value) -> requestBuilder.header(name, value) }
            when (request.method) {
                VoucherHttpMethod.GET -> requestBuilder.get()
                VoucherHttpMethod.POST -> requestBuilder.post(
                    (request.body ?: "").toRequestBody("application/json; charset=utf-8".toMediaType()),
                )
            }
            client.newCall(requestBuilder.build()).execute().use { response ->
                val limit = request.maxResponseBytes.coerceAtLeast(0) + 1
                val source = response.body?.byteStream()
                if (source == null) {
                    VoucherHttpResponse(response.code, ByteArray(0))
                } else {
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    var total = 0L
                    while (total < limit) {
                        val read = source.read(buffer, 0, minOf(buffer.size.toLong(), limit - total).toInt())
                        if (read < 0) break
                        total += read
                        out.write(buffer, 0, read)
                    }
                    VoucherHttpResponse(response.code, out.toByteArray())
                }
            }
        } finally {
            runCatching { client.dispatcher.executorService.shutdown() }
            runCatching { client.connectionPool.evictAll() }
        }
    }
}

/**
 * 出口候选链：配置了上游代理时「上游代理→直连」回退（对齐上游 resolve_egress_candidates 的
 * 可达性回退思路）；未配置时仅「直连」。Android 侧没有系统代理/EasyClash 抽象，故无额外候选。
 */
class VoucherEgressChain(
    private val proxyProvider: () -> UpstreamProxy?,
) : VoucherCandidateProvider {
    override suspend fun candidates(): List<VoucherEgressCandidate> {
        val proxy = proxyProvider()
        return if (proxy == null) {
            listOf(VoucherEgressCandidate("直连", OkHttpVoucherTransport(null)))
        } else {
            listOf(
                VoucherEgressCandidate("上游代理", OkHttpVoucherTransport(proxy)),
                VoucherEgressCandidate("直连", OkHttpVoucherTransport(null)),
            )
        }
    }
}

/** 组装生产用的官网福利客户端；log 交给调用方（ GatewayRuntime 可接 SLF4J logger）。 */
fun voucherWebsiteClient(
    proxyProvider: () -> UpstreamProxy?,
    log: (String) -> Unit = {},
): VoucherWebsiteClient = VoucherWebsiteClient(
    candidateProvider = VoucherEgressChain(proxyProvider),
    log = VoucherFetchLog(log),
)
