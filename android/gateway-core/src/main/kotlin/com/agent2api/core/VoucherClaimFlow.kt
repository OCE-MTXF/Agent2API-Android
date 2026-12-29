package com.agent2api.core

import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 官网福利（邀请码）的纯编排层，对齐上游 `api/vouchers.rs` 的 `active` / `claim` 两个处理器。
 *
 * 本类只做流程、缓存、TTL、错误映射与本地记录合并；网络、KV 持久化、时钟、出口候选全部由调用方注入：
 * - [fetch]：执行一次 HTTP 请求。适配器必须把响应体读取上限压到
 *   [VOUCHER_MAX_RESPONSE_BYTES] + 1 字节（多余部分截断并置 [VoucherFlowResponse.truncated]），
 *   传输失败（连接、TLS、超时等）以异常抛出，异常 message / cause 链会按上游
 *   `describe_error_detail` 的 ` → ` 规则拼成错误文案。
 * - [kv]：读写本地键值表（Android 使用 `kv` 表的 `voucherClientId` / `voucherClaimedMap`）。
 * - [candidates]：返回本次可尝试的出口，按顺序 failover；无法解析出口时抛异常，异常文案直接作为错误返回。
 * - [clock]：毫秒时钟，测试注入假时钟即可精确验证 300s / 60s TTL。
 *
 * 返回值 [VoucherFlowResult] 直接对应 HTTP 应答：成功为 200 + `{success:true,data}`，
 * 领取失败为 502 + `{success:false,error}`；两个接口都必须带 `Cache-Control: no-store`。
 */
class VoucherClaimFlow(
    private val fetch: suspend (request: VoucherFlowRequest, target: VoucherEgressTarget) -> VoucherFlowResponse,
    private val kv: VoucherFlowKvStore,
    private val candidates: suspend () -> List<VoucherEgressTarget> = { listOf(VoucherDirectEgress) },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val generateClientId: () -> String = { generateVoucherClientId(nowMs = clock) },
) {
    private val cacheLock = Any()
    private var cachedActive: JsonElement? = null
    private var cachedExpiresAtMs: Long? = null

    /** `GET /api/vouchers/active`：官网不可达 / 停投时仍返回 200，只带本机历史。 */
    suspend fun active(): VoucherFlowResult {
        val data = loadActiveData()
        if (!isActive(data)) {
            val history = readClaimedHistory()
            return successResult(
                buildJsonObject {
                    put("active", false)
                    put("history", historyToJson(history))
                },
            )
        }

        val campaign = (data as JsonObject)["campaign"] ?: JsonNull
        val campaignId = (campaign as? JsonObject)?.str("id")?.trim().orEmpty()
        var claimed: ClaimedRecord? = null
        if (campaignId.isNotEmpty()) {
            val map = readClaimedMap()
            val rawRecord = map[campaignId]
            if (rawRecord != null) {
                val record = parseClaimedRecord(campaignId, rawRecord)
                if (record != null) {
                    val campaignObject = campaign as? JsonObject
                    claimed = if (campaignObject == null) {
                        record
                    } else {
                        // 官网详情字段变化时回写本机记录（上游 enrich_record_from_campaign + save_claimed_record）。
                        val enrichment = enrichRecordFromCampaign(record, VoucherCampaign.fromJson(campaignObject))
                        if (enrichment.changed) saveClaimedRecord(campaignId, enrichment.record)
                        enrichment.record
                    }
                }
            }
        }

        // 历史上游在补全后重新读一次 KV：回写失败时仍展示旧记录。
        val history = readClaimedHistory()
        return successResult(
            buildJsonObject {
                put("active", true)
                put("campaign", campaign)
                put("claimed", claimed?.toJson() ?: JsonNull)
                put("history", historyToJson(history))
            },
        )
    }

    /**
     * `POST /api/vouchers/claim`：[body] 是已解析的请求体对象（缺省 / 非对象等价于空 campaignId）。
     *
     * 上游行为：官网请求失败返回 502；官网成功即失效 active 缓存（即便这次没领到码）；
     * 领取成功时合并本机旧记录，重复领取保留第一次的 claimedAt，并把该时间戳写回响应 data。
     */
    suspend fun claim(body: JsonObject?): VoucherFlowResult {
        val campaignId = body?.str("campaignId")?.trim().orEmpty()
        // 先取缓存活动快照，再发请求（上游在 ensure_client_id 之前读取）。
        val cachedCampaign = readCachedCampaign()
        val clientId = ensureClientId()
        val payload = buildJsonObject {
            put("clientId", clientId)
            put("campaignId", campaignId)
        }

        val envelope = when (val outcome = sendWebsiteJson(VoucherFlowHttpMethod.POST, VOUCHER_CLAIM_PATH, payload)) {
            is SendOutcome.Ok -> outcome.value
            is SendOutcome.Err -> return VoucherFlowResult(
                status = 502,
                body = buildJsonObject {
                    put("success", false)
                    put("error", outcome.error)
                },
            )
        }
        invalidateCachedActive()

        var data: JsonElement = (envelope as? JsonObject)?.get("data") ?: JsonNull
        val claimedData = data as? JsonObject
        if (claimedData != null && claimedData.bool("claimed") == true) {
            val cid = (claimedData.str("campaignId") ?: campaignId).trim()
            val code = claimedData.str("code")?.trim().orEmpty()
            if (code.isNotEmpty() && cid.isNotEmpty()) {
                val map = readClaimedMap()
                val existing = map[cid]?.let { parseClaimedRecord(cid, it) }
                val record = mergeClaimVoucher(
                    requestedCampaignId = campaignId,
                    data = claimedData,
                    existing = existing,
                    cachedCampaign = cachedCampaign,
                    nowMs = clock(),
                )
                if (record != null) {
                    // 上游按 cid 保存；cid 与 data.campaignId 不同时也以 cid 为准。
                    saveClaimedRecord(cid, record)
                    data = claimedData.copyWith("claimedAt", JsonPrimitive(record.claimedAt))
                }
            }
        }
        return successResult(data)
    }

    // ───────────────────────────── active 数据 / 缓存 ─────────────────────────────

    private suspend fun loadActiveData(): JsonElement {
        readCachedActive()?.let { return it }
        return when (val outcome = sendWebsiteJson(VoucherFlowHttpMethod.GET, VOUCHER_ACTIVE_PATH, null)) {
            is SendOutcome.Ok -> {
                val data = (outcome.value as? JsonObject)?.get("data") ?: JsonNull
                storeCachedActive(data, VOUCHER_ACTIVE_CACHE_TTL_MS)
                data
            }
            is SendOutcome.Err -> {
                // 官网失败只缓存 inactive 60s，避免每次切页都卡在超时上。
                storeCachedActive(
                    buildJsonObject { put("active", false) },
                    VOUCHER_ACTIVE_ERROR_TTL_MS,
                )
                JsonObject(mapOf("active" to JsonPrimitive(false)))
            }
        }
    }

    private fun isActive(data: JsonElement): Boolean = (data as? JsonObject)?.bool("active") == true

    private fun readCachedActive(): JsonElement? = synchronized(cacheLock) {
        val value = cachedActive ?: return@synchronized null
        val expiresAt = cachedExpiresAtMs ?: return@synchronized null
        if (clock() >= expiresAt) {
            cachedActive = null
            cachedExpiresAtMs = null
            return@synchronized null
        }
        value
    }

    private fun readCachedCampaign(): VoucherCampaign? {
        val cached = readCachedActive() as? JsonObject ?: return null
        val campaign = cached["campaign"] as? JsonObject ?: return null
        return VoucherCampaign.fromJson(campaign)
    }

    private fun storeCachedActive(data: JsonElement, ttlMs: Long) {
        synchronized(cacheLock) {
            cachedActive = data
            cachedExpiresAtMs = clock() + ttlMs
        }
    }

    private fun invalidateCachedActive() {
        synchronized(cacheLock) {
            cachedActive = null
            cachedExpiresAtMs = null
        }
    }

    // ───────────────────────────── 官网请求 / 错误映射 ─────────────────────────────

    private suspend fun sendWebsiteJson(
        method: VoucherFlowHttpMethod,
        path: String,
        body: JsonObject?,
    ): SendOutcome {
        val targets = try {
            candidates()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return SendOutcome.Err(e.message?.takeIf { it.isNotBlank() } ?: voucherErrorDetail(e))
        }

        var lastError = "官网福利服务暂不可用"
        for (target in targets) {
            val request = VoucherFlowRequest(
                method = method,
                url = VOUCHER_WEBSITE_ORIGIN + path,
                headers = buildMap {
                    put("Accept", VOUCHER_HTTP_ACCEPT)
                    put("User-Agent", VOUCHER_FLOW_USER_AGENT)
                    if (body != null) put("Content-Type", "application/json")
                },
                body = body?.toString(),
                timeoutMs = VOUCHER_HTTP_TIMEOUT_MS,
            )
            val response = try {
                fetch(request, target)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = voucherErrorDetail(e)
                continue
            }

            // 上游先看大小再解析：超过 64KiB 是终止性错误，不再尝试下一个出口。
            if (response.truncated || response.body.size > VOUCHER_MAX_RESPONSE_BYTES) {
                return SendOutcome.Err("官网福利接口响应过大")
            }
            val parsed = try {
                GatewayJson.decodeFromString(JsonElement.serializer(), response.body.toString(Charsets.UTF_8))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return SendOutcome.Err("官网福利接口返回异常（HTTP ${response.status}）")
            }
            // kotlinx 的 JsonElement 解析会接收未加引号的裸字面量（如 not-json、01、NaN）；
            // 官网 serde_json 要求严格 JSON，这里补一层字面量校验，对齐报错行为。
            if (!hasStrictJsonLiterals(parsed)) {
                return SendOutcome.Err("官网福利接口返回异常（HTTP ${response.status}）")
            }

            if (response.status in 200..299) return SendOutcome.Ok(parsed)
            val message = (parsed as? JsonObject)?.str("error")
                ?: "官网福利接口返回 HTTP ${response.status}"
            if (response.status in 400..499) return SendOutcome.Err(message)
            lastError = message
        }
        return SendOutcome.Err(lastError)
    }

    // ───────────────────────────── 本地记录 / 客户端 id ─────────────────────────────

    private suspend fun readClaimedMap(): JsonObject =
        parseVoucherClaimedMap(readKv(VOUCHER_KV_CLAIMED_MAP))

    private suspend fun readClaimedHistory(): List<ClaimedRecord> =
        readClaimedHistoryFromKv(readKv(VOUCHER_KV_CLAIMED_MAP))

    private suspend fun saveClaimedRecord(campaignId: String, record: ClaimedRecord) {
        val map = readClaimedMap()
        val updated = upsertClaimedRecord(map, campaignId, record)
        writeKv(VOUCHER_KV_CLAIMED_MAP, encodeVoucherClaimedMap(updated))
    }

    private suspend fun ensureClientId(): String {
        val existing = readKv(VOUCHER_KV_CLIENT_ID)
        val normalized = normalizeVoucherClientId(existing) { generateClientId() }
        // 与上游一致：已有合法 id（trim 后）不写回；生成新 id 时尽力持久化。
        if (normalized != existing?.trim()) writeKv(VOUCHER_KV_CLIENT_ID, normalized)
        return normalized
    }

    private suspend fun readKv(key: String): String? = try {
        kv.get(key)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // KV 读失败按缺失处理（上游 read_claimed_map / ensure_client_id）。
        null
    }

    private suspend fun writeKv(key: String, value: String) {
        try {
            kv.put(key, value)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 上游忽略 KV 写失败：本地记录下次可再补。
        }
    }

    private fun successResult(data: JsonElement): VoucherFlowResult = VoucherFlowResult(
        status = 200,
        body = buildJsonObject {
            put("success", true)
            put("data", data)
        },
    )

    private fun historyToJson(history: List<ClaimedRecord>) = buildJsonArray {
        history.forEach { add(it.toJson()) }
    }

    private sealed interface SendOutcome {
        data class Ok(val value: JsonElement) : SendOutcome
        data class Err(val error: String) : SendOutcome
    }
}

/** 供路由直接写回的应答：body 已是完整 envelope，`cacheControl` 固定 `no-store`。 */
data class VoucherFlowResult(
    val status: Int,
    val body: JsonObject,
    val cacheControl: String = VOUCHER_CACHE_CONTROL,
)

/** 一次官网请求。适配器负责实际超时（[timeoutMs]）、请求头与 JSON body。 */
data class VoucherFlowRequest(
    val method: VoucherFlowHttpMethod,
    val url: String,
    val headers: Map<String, String>,
    val body: String?,
    val timeoutMs: Long,
)

enum class VoucherFlowHttpMethod { GET, POST }

/**
 * 适配器返回的响应。响应体最多读取 [VOUCHER_MAX_RESPONSE_BYTES] + 1 字节；
 * 若实际内容更长，置 [truncated] 为 true（编排层会直接判为“响应过大”且不再尝试其他出口）。
 */
data class VoucherFlowResponse(
    val status: Int,
    val body: ByteArray,
    val truncated: Boolean = false,
)

/** 一次出口候选；label 仅用于日志 / 诊断，实际代理配置由适配器自己持有。 */
interface VoucherEgressTarget {
    val label: String
}

/** 兜底出口：直连（Android 暂无上游的 SystemProxy / EasyClash 候选链时使用）。 */
object VoucherDirectEgress : VoucherEgressTarget {
    override val label: String = "直连"
}

/** 本地 KV 抽象；Android 侧可直接包装 `SettingDao` 的 `get` / `put`。 */
interface VoucherFlowKvStore {
    suspend fun get(key: String): String?
    suspend fun put(key: String, value: String)
}

/**
 * 对齐上游 `egress::describe_error_detail`：顶层 message + cause 链去重后用 ` → ` 拼接；
 * 完全没有可读 message 时返回“未知错误”。
 */
private val VOUCHER_JSON_NUMBER = Regex("""-?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][+-]?[0-9]+)?""")

/** 严格 JSON 字面量校验：拒绝 kotlinx 宽松接收的裸字面量（not-json / 01 / +1 / NaN 等）。 */
private fun hasStrictJsonLiterals(element: JsonElement): Boolean = when (element) {
    is JsonObject -> element.values.all(::hasStrictJsonLiterals)
    is JsonArray -> element.all(::hasStrictJsonLiterals)
    is JsonPrimitive -> element.isString ||
        element.content == "true" ||
        element.content == "false" ||
        element.content == "null" ||
        VOUCHER_JSON_NUMBER.matches(element.content)
    else -> false
}

fun voucherErrorDetail(error: Throwable): String {
    val parts = mutableListOf<String>()
    var current: Throwable? = error
    val seen = mutableSetOf<Throwable>()
    while (current != null && seen.add(current)) {
        val text = current.message.orEmpty()
        if (text.isNotEmpty() && parts.none { it == text }) parts += text
        current = current.cause
    }
    return if (parts.isEmpty()) "未知错误" else parts.joinToString(" → ")
}

const val VOUCHER_ACTIVE_PATH: String = "/api/vouchers/active"
const val VOUCHER_CLAIM_PATH: String = "/api/vouchers/claim"

/** 上游每跳超时 6s。 */
const val VOUCHER_HTTP_TIMEOUT_MS: Long = 6_000L

const val VOUCHER_FLOW_USER_AGENT: String = "Agent2API-Vouchers/1"
const val VOUCHER_HTTP_ACCEPT: String = "application/json"

/** 两个路由都必须写 `Cache-Control: no-store`。 */
const val VOUCHER_CACHE_CONTROL: String = "no-store"
