package com.agent2api.core

import java.net.URI

/**
 * 上游图片回源下载的可纯化策略（新文件，无 I/O、无协程、无 OkHttp 依赖）。
 * 源 `api/image_output.rs::download` 同时服务「生成结果回源」与 Android「参考图外链」两条路径。
 *
 * 规则来源（逐条对齐，不做顺手修改）：
 * - 源 `desktop-tauri/src-tauri/server/src/server/api/image_output.rs` v3.7.6
 *   （常量 L20-24、`download_retryable_status` L135-138、`retry_download` L140-160、
 *   `download_once` L170-275、单测 L488-539）。
 * - 上游 3.6.11-beta.1 的同名文件没有重试/分阶段超时，重试策略是 v3.7.6 新增。
 * - Android 现状 `gateway-http/.../http/ImageDownloader.kt::SafeImageDownloader`：单次尝试、
 *   全部失败都是 502 `image_generation_error`、读超时 60s —— 尚未带上游 v3.7.6 的
 *   「3 次尝试 + 1s/2s 退避 + 30s/25s 分阶段超时 + 504 `image_download_failed`」。
 *
 * 本文件只表达决策（URL/凭证校验、可重试状态码、退避schedule、大小上限、每类失败的
 * 状态码/错误码/文案/可重试性），执行层（HTTP、DNS、代理、流读取）留在
 * `SafeImageDownloader` 里；接入时每个分支直接调对应工厂即可。
 *
 * 事实澄清（防止接入时编造）：
 * - 上游下载路径**从不校验响应的 `Content-Type` 头**；内容校验是下载完成后的魔数嗅探
 *   （`image::guess_format`，仅接受 png/jpeg/webp），Android 侧已由
 *   `ImageOutput.sniffFormat`（gateway-http）实现，此处不重复。
 * - 上游没有使用 `Retry-After` 头：重试只看状态码与固定退避 [1s, 2s]。
 */
object ImageFetchPolicy {

    // ── 常量（源 image_output.rs L20-24）──────────────────────────────────────────────
    /** 下载字节上限：32 MiB（Content-Length 预检与流式累加共用；等于上限允许，超出拒绝）。 */
    const val MAX_IMAGE_BYTES: Long = 32L * 1024 * 1024

    /** 单次尝试内最多跟 4 跳重定向（`for _ in 0..=4`，即最多 5 个请求）。 */
    const val MAX_REDIRECTS: Int = 4
    const val MAX_REQUESTS_PER_ATTEMPT: Int = MAX_REDIRECTS + 1

    /** 整条下载链最多尝试 3 次（重定向不算尝试；每次尝试都从原始 URL 重新开始）。 */
    const val MAX_ATTEMPTS: Int = 3

    /** 请求发出 → 响应头的分阶段超时：30s（超时算可重试）。 */
    const val HEADER_TIMEOUT_MS: Long = 30_000L

    /** 响应体相邻数据块之间的空闲超时：25s（超时算可重试）。 */
    const val CHUNK_IDLE_TIMEOUT_MS: Long = 25_000L

    /** 固定退避 schedule（毫秒）：第 1 次失败后等 1s，第 2 次后等 2s；索引取 `min(attempt, size-1)`。 */
    val RETRY_BACKOFF_MS: List<Long> = listOf(1_000L, 2_000L)

    /** 错误码：下载超时统一 504 `image_download_failed`，其余 502 `image_generation_error`。 */
    const val CODE_GENERATION_ERROR: String = "image_generation_error"
    const val CODE_DOWNLOAD_FAILED: String = "image_download_failed"

    // ── 失败描述（不可变值对象；接入层一行映射成 `GatewayError(status, message, code)`）──
    data class FetchFailure(
        val httpStatus: Int,
        val code: String,
        val message: String,
        val retryable: Boolean,
    )

    // ── 可重试状态码（源 L135-138：408 | 429 | 500..=599，排除 501 | 505）──────────────
    fun isRetryableStatus(status: Int): Boolean =
        (status == 408 || status == 429 || status in 500..599) && status != 501 && status != 505

    /** reqwest 语义：2xx 成功、3xx 一律当重定向（304 也会被当重定向处理）。 */
    fun isSuccessStatus(status: Int): Boolean = status in 200..299
    fun isRedirectStatus(status: Int): Boolean = status in 300..399

    // ── 退避 schedule（源 retry_download L146-158）────────────────────────────────────
    /**
     * 第 [attempt]（0 起）次尝试失败后的等待毫秒；返回 `null` 表示不再重试
     * （没有下一次尝试或 schedule 为空）。索引钳制在 schedule 末位。
     */
    fun backoffAfterAttempt(attempt: Int, schedule: List<Long> = RETRY_BACKOFF_MS): Long? {
        if (attempt + 1 >= MAX_ATTEMPTS) return null
        if (schedule.isEmpty()) return null
        return schedule[attempt.coerceAtMost(schedule.size - 1)]
    }

    /** 一次下载尝试的三态结果。 */
    sealed class Attempt<out T> {
        data class Success<T>(val value: T) : Attempt<T>()
        data class Failure(val failure: FetchFailure) : Attempt<Nothing>()
    }

    /**
     * 纯驱动：最多 [MAX_ATTEMPTS] 次，`Success` / `Failure(retryable=false)` 立即返回；
     * 可重试失败按 [backoffAfterAttempt] 睡眠后继续。与源 `retry_download` 语义一致
     * （包括「全部失败时返回最后一次的错误」）。[sleep] 必须由接入层传入真实延时
     * （测试传记录器）；不提供默认值，避免接入时静默变成无退避忙重试。
     */
    inline fun <T> retryDownload(
        schedule: List<Long> = RETRY_BACKOFF_MS,
        noinline sleep: (Long) -> Unit,
        op: () -> Attempt<T>,
    ): Attempt<T> {
        var lastFailure: FetchFailure? = null
        for (attempt in 0 until MAX_ATTEMPTS) {
            when (val result = op()) {
                is Attempt.Success -> return result
                is Attempt.Failure -> {
                    if (!result.failure.retryable) return result
                    lastFailure = result.failure
                    val backoff = backoffAfterAttempt(attempt, schedule)
                    if (backoff != null) sleep(backoff)
                }
            }
        }
        return Attempt.Failure(
            lastFailure
                ?: FetchFailure(502, CODE_GENERATION_ERROR, "下载上游生成图片失败（未携带账号凭证）", retryable = false),
        )
    }

    // ── URL 安全（源 download_once L175-188，逐跳都校验，重定向目标同样过闸）────────────
    sealed class UrlCheck {
        data class Ok(val uri: URI) : UrlCheck()
        data class Bad(val failure: FetchFailure) : UrlCheck()
    }

    /**
     * 解析 + 校验一跳：仅 http/https、不得携带 userinfo、必须有主机。
     *
     * `parseServerAuthority()` 让 `http://host:badport/x` 这类非法端口在解析阶段就失败，
     * 与源 `url::Url::parse` 的 InvalidPort 同为 Fatal 的「无效图片链接」。
     * 注意：`url` crate 走 WHATWG 解析，`http:///a.png` 会被它规范化成主机 `a.png`；
     * Java [URI] 则视为缺少主机。本 helper 与 Android 现有 `SafeImageDownloader.parseTarget`
     * 的 [URI] 语义保持一致（见报告「解析器差异」一节）。
     */
    fun checkHopUrl(raw: String): UrlCheck {
        val parsed = try {
            URI(raw)
        } catch (_: Exception) {
            return UrlCheck.Bad(invalidLink())
        }
        val uri = try {
            parsed.parseServerAuthority()
        } catch (_: Exception) {
            return UrlCheck.Bad(invalidLink())
        }
        val scheme = uri.scheme?.lowercase()
        if ((scheme != "http" && scheme != "https") || !uri.userInfo.isNullOrEmpty()) {
            return UrlCheck.Bad(unsafeLink())
        }
        if (uri.host.isNullOrBlank()) return UrlCheck.Bad(missingHost())
        return UrlCheck.Ok(uri)
    }

    /**
     * 手动跟一跳重定向（源 L226-234）：
     * - `location == null`（响应没有 Location 头）→ Fatal「图片下载跳转缺少 Location」；
     * - 空字符串 / 纯空白 Location 是合法头，`url.join("")` 仍指向当前 URL（自跳，消耗一跳）。
     *   注意 Java `URI.resolve("")` 会去掉最后一段路径，与 Rust `Url::join("")` 不一致，这里显式保持当前 URI；
     * - 无法解析 → Fatal「图片下载跳转地址无效」；目标 URL 仍需 [checkHopUrl]。
     */
    fun resolveRedirect(current: URI, location: String?): UrlCheck {
        if (location == null) return UrlCheck.Bad(redirectMissingLocation())
        if (location.isBlank()) return UrlCheck.Ok(current)
        val resolved = try {
            current.resolve(location.trim())
        } catch (_: Exception) {
            return UrlCheck.Bad(redirectInvalidLocation())
        }
        if (resolved.scheme.isNullOrBlank()) return UrlCheck.Bad(redirectInvalidLocation())
        return UrlCheck.Ok(resolved)
    }

    // ── 大小上限（源 L248-253 预检 / L267-269 累加）──────────────────────────────────
    /** Content-Length 预检：头缺失/非法按「未知」放行；等于上限允许。 */
    fun declaredLengthTooLarge(contentLength: Long?): Boolean =
        contentLength != null && contentLength >= 0 && contentLength > MAX_IMAGE_BYTES

    /** 流式累加：已收 [receivedBytes] 再收 [chunkBytes] 后是否超过 32 MiB（等于上限允许）。 */
    fun accumulationExceeds(receivedBytes: Long, chunkBytes: Int): Boolean =
        receivedBytes + chunkBytes > MAX_IMAGE_BYTES

    // ── 每个上游失败点的精确形状（status / code / 文案 / 可重试性）────────────────────
    // Fatal：换 URL 或参数才能解决，重试无意义。
    fun invalidLink(): FetchFailure =
        FetchFailure(502, CODE_GENERATION_ERROR, "上游返回了无效图片链接", retryable = false)

    fun unsafeLink(): FetchFailure =
        FetchFailure(502, CODE_GENERATION_ERROR, "上游图片链接的协议或凭证不符合安全要求", retryable = false)

    fun missingHost(): FetchFailure =
        FetchFailure(502, CODE_GENERATION_ERROR, "上游图片链接缺少主机", retryable = false)

    fun nonPublicAddress(): FetchFailure =
        FetchFailure(502, CODE_GENERATION_ERROR, "拒绝从本机或内网地址下载上游图片", retryable = false)

    fun redirectMissingLocation(): FetchFailure =
        FetchFailure(502, CODE_GENERATION_ERROR, "图片下载跳转缺少 Location", retryable = false)

    fun redirectInvalidLocation(): FetchFailure =
        FetchFailure(502, CODE_GENERATION_ERROR, "图片下载跳转地址无效", retryable = false)

    fun redirectLimit(): FetchFailure =
        FetchFailure(502, CODE_GENERATION_ERROR, "生成图片下载跳转次数超限", retryable = false)

    fun tooLarge(): FetchFailure =
        FetchFailure(502, CODE_GENERATION_ERROR, "生成图片超过 32 MiB 下载上限", retryable = false)

    // Retryable：瞬时故障或超时。
    fun dnsFailure(): FetchFailure =
        FetchFailure(502, CODE_GENERATION_ERROR, "无法解析上游图片下载主机", retryable = true)

    fun headerTimeout(): FetchFailure =
        FetchFailure(504, CODE_DOWNLOAD_FAILED, "下载上游生成图片超时（未携带账号凭证）", retryable = true)

    fun sendFailure(): FetchFailure =
        FetchFailure(502, CODE_GENERATION_ERROR, "下载上游生成图片失败（未携带账号凭证）", retryable = true)

    fun chunkIdleTimeout(): FetchFailure =
        FetchFailure(504, CODE_DOWNLOAD_FAILED, "生成图片下载超时（未携带账号凭证）", retryable = true)

    fun streamInterrupted(): FetchFailure =
        FetchFailure(502, CODE_GENERATION_ERROR, "生成图片下载中断", retryable = true)

    /** 非 2xx/3xx 响应：文案固定，是否可重试由 [isRetryableStatus] 决定。 */
    fun httpStatusFailure(status: Int): FetchFailure =
        FetchFailure(502, CODE_GENERATION_ERROR, "下载生成图片失败（HTTP $status）", retryable = isRetryableStatus(status))
}
