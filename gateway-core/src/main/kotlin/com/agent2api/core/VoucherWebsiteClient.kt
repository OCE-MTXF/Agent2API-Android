package com.agent2api.core

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 官网福利 HTTP 请求的总超时上限（上游每个出口候选 `.timeout(6s)`）。 */
const val VOUCHER_FETCH_TIMEOUT_MS: Long = 6_000L
const val VOUCHER_HTTP_USER_AGENT: String = "Agent2API-Vouchers/1"
const val VOUCHER_ACCEPT_HEADER: String = "application/json"
const val VOUCHER_DEFAULT_UNAVAILABLE_MESSAGE: String = "官网福利服务暂不可用"

enum class VoucherHttpMethod(val wireName: String) { GET("GET"), POST("POST") }

/** 出网请求描述：body 仅 POST 有值；超时/大小上限由调用方决定（福利固定 6s / 64KiB）。 */
data class VoucherHttpRequest(
    val method: VoucherHttpMethod,
    val url: String,
    val headers: Map<String, String>,
    val body: String?,
    val timeoutMs: Long = VOUCHER_FETCH_TIMEOUT_MS,
    val maxResponseBytes: Int = VOUCHER_MAX_RESPONSE_BYTES,
)

class VoucherHttpResponse(val status: Int, val bytes: ByteArray)

/** 真实 HTTP 出口抽象；测试用 fake 实现，生产用 OkHttp（gateway-http）。 */
fun interface VoucherTransport {
    suspend fun execute(request: VoucherHttpRequest): VoucherHttpResponse
}

/** 一次出口尝试（如「上游代理」「直连」）。label 只出现在日志里，绝不包含凭据。 */
class VoucherEgressCandidate(val label: String, val transport: VoucherTransport)

/** 出口候选链提供者：Android 侧为 配置代理→直连 的回退链（无系统代理/EasyClash 抽象）。 */
fun interface VoucherCandidateProvider {
    suspend fun candidates(): List<VoucherEgressCandidate>
}

/** 日志接收者；实现方只应记录候选标签与状态码等元信息。 */
fun interface VoucherFetchLog {
    fun log(message: String)
}

/** 官网福利请求失败；message 可直接作为 502 响应里的 error 文案。 */
class VoucherFetchException(message: String) : Exception(message)

/**
 * 官网福利出网客户端（上游 `api/vouchers.rs::send_website_json`）：
 * - 固定头 `Accept: application/json` + `User-Agent: Agent2API-Vouchers/1`，POST 追加 `Content-Type: application/json`；
 * - 逐个候选尝试：传输异常→继续下一个；响应超过 [maxResponseBytes]→终止「官网福利接口响应过大」；
 *   非 JSON→终止「官网福利接口返回异常（HTTP {status}）」；2xx→返回解析结果；
 *   4xx→终止并采用响应体 `error` 文案；5xx/3xx→记住文案继续下一个；
 * - 全部失败→抛出最后一个文案（默认「官网福利服务暂不可用」）；
 * - 日志只包含候选标签 + HTTP 状态/异常类名，绝不记录响应体与优惠码。
 */
class VoucherWebsiteClient(
    private val candidateProvider: VoucherCandidateProvider,
    private val maxResponseBytes: Int = VOUCHER_MAX_RESPONSE_BYTES,
    private val timeoutMs: Long = VOUCHER_FETCH_TIMEOUT_MS,
    private val log: VoucherFetchLog = VoucherFetchLog { },
    private val json: Json = Json,
) {
    suspend fun request(method: VoucherHttpMethod, path: String, body: JsonObject? = null): JsonElement {
        var lastError = VOUCHER_DEFAULT_UNAVAILABLE_MESSAGE
        val candidates = try {
            candidateProvider.candidates()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            throw VoucherFetchException(VOUCHER_DEFAULT_UNAVAILABLE_MESSAGE)
        }
        if (candidates.isEmpty()) throw VoucherFetchException(lastError)
        for (candidate in candidates) {
            val headers = buildMap {
                put("Accept", VOUCHER_ACCEPT_HEADER)
                put("User-Agent", VOUCHER_HTTP_USER_AGENT)
                if (body != null) put("Content-Type", "application/json")
            }
            val request = VoucherHttpRequest(
                method = method,
                url = VOUCHER_WEBSITE_ORIGIN + path,
                headers = headers,
                body = body?.toString(),
                timeoutMs = timeoutMs,
                maxResponseBytes = maxResponseBytes,
            )
            val response = try {
                candidate.transport.execute(request)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                lastError = VOUCHER_DEFAULT_UNAVAILABLE_MESSAGE
                safeLog("经${candidate.label}访问官网福利失败（${e.javaClass.simpleName}）")
                continue
            }
            if (response.bytes.size > maxResponseBytes) {
                throw VoucherFetchException("官网福利接口响应过大")
            }
            val parsed = try {
                json.parseToJsonElement(response.bytes.decodeToString())
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                throw VoucherFetchException("官网福利接口返回异常（HTTP ${response.status}）")
            }
            if (response.status in 200..299) return parsed
            val message = ((parsed as? JsonObject)?.get("error") as? JsonPrimitive)
                ?.takeIf { it.isString }?.content
                ?: "官网福利接口返回 HTTP ${response.status}"
            if (response.status in 400..499) {
                throw VoucherFetchException(message)
            }
            lastError = message
            safeLog("官网福利接口返回 HTTP ${response.status}，尝试下一个出口")
        }
        throw VoucherFetchException(lastError)
    }

    suspend fun get(path: String): JsonElement = request(VoucherHttpMethod.GET, path)

    suspend fun post(path: String, body: JsonObject): JsonElement = request(VoucherHttpMethod.POST, path, body)

    private fun safeLog(message: String) {
        try {
            log.log(message)
        } catch (_: Exception) {
        }
    }
}
