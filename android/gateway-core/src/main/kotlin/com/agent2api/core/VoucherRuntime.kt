package com.agent2api.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * KV 原子「读-改-写」结果：value 非空时调用方应把 value 落库；result 返回给运行时。
 * 生产实现（Room 事务）保证同一事务内完成读取与写入，对齐任务要求的原子领取持久化。
 */
data class VoucherKvWrite<T>(val value: String?, val result: T)

/** SQLite KV 语义适配（上游 `voucherClientId` / `voucherClaimedMap`）。 */
interface VoucherKvStore {
    suspend fun get(key: String): String?
    suspend fun put(key: String, value: String)
    suspend fun <T> update(key: String, transform: (String?) -> VoucherKvWrite<T>): T
}

data class VoucherEndpointResponse(val status: Int, val body: JsonElement)

/** 官网福利请求抽象；生产实现委托给 [VoucherWebsiteClient]。 */
interface VoucherFetcher {
    suspend fun get(path: String): JsonElement
    suspend fun post(path: String, body: JsonObject): JsonElement
}

/**
 * 合作福利运行时（上游 `api/vouchers.rs` 的 GET /api/vouchers/active 与 POST /api/vouchers/claim）。
 * 纯 Kotlin：存储走 [VoucherKvStore]，出网走 [VoucherFetcher]，时间走可注入 clock，便于单测。
 * - TTL 缓存：成功数据 300s（存原始 data，上游原样透传 campaign）；失败占位 `{"active":false}` 60s；
 * - 领取：`{clientId, campaignId}`，成功且带 code 时原子写回 claimed map（保留旧 claimedAt、用缓存 campaign 补全展示字段），
 *   响应 data 覆写 `claimedAt`；
 * - 客户端 id：复用 ≥8 UTF-8 字节的旧值，否则生成 `a2a-<32 hex>` 并原子落库（对齐上游 `ensure_client_id`）；
 * - 断网：active 返回 200 `{active:false, history:<本地领取历史>}`，claim 返回 502 `{success:false,error}`；
 * - 任何 KV 写失败都不影响响应（对齐上游「写失败忽略」），读失败按空数据处理。
 */
class VoucherRuntime(
    private val store: VoucherKvStore,
    private val fetcher: VoucherFetcher,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val clientIdGenerator: () -> String = { generateVoucherClientId() },
) {
    private data class CachedVoucherData(val data: JsonElement, val expiresAtMs: Long)

    private val cacheMutex = Mutex()
    private var cache: CachedVoucherData? = null

    suspend fun active(): VoucherEndpointResponse {
        val now = clock()
        val data = cachedData(now) ?: fetchActive(now)
        if (data.boolField("active") != true) {
            return VoucherEndpointResponse(200, buildJsonObject {
                put("active", JsonPrimitive(false))
                put("history", historyJson())
            })
        }
        val campaign = data.objField("campaign")
        val campaignId = campaign?.strField("id")?.trim().orEmpty()
        var claimed: ClaimedRecord? = null
        if (campaignId.isNotEmpty()) {
            val existing = readClaimedMapSafe()[campaignId]?.let { parseClaimedRecord(campaignId, it) }
            claimed = existing
            if (existing != null && campaign != null) {
                val enrichment = enrichRecordFromCampaign(existing, VoucherCampaign.fromJson(campaign))
                if (enrichment.changed) {
                    claimed = enrichment.record
                    writeClaimedRecord(enrichment.record.campaignId.ifEmpty { campaignId }, enrichment.record)
                }
            }
        }
        return VoucherEndpointResponse(200, buildJsonObject {
            put("active", JsonPrimitive(true))
            put("campaign", (data as? JsonObject)?.get("campaign") ?: JsonNull)
            put("claimed", claimed?.let { claimedRecordJson(it) } ?: JsonNull)
            put("history", historyJson())
        })
    }

    suspend fun claim(campaignId: String): VoucherEndpointResponse {
        val now = clock()
        val requestedCampaignId = campaignId.trim()
        val cachedCampaign = cachedData(now)?.objField("campaign")?.let { VoucherCampaign.fromJson(it) }
        val clientId = ensureClientId()
        val data = try {
            fetcher.post(
                "/api/vouchers/claim",
                buildJsonObject {
                    put("clientId", clientId)
                    put("campaignId", requestedCampaignId)
                },
            ).objField("data") ?: JsonNull
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            return VoucherEndpointResponse(502, buildJsonObject {
                put("success", JsonPrimitive(false))
                put("error", JsonPrimitive(e.message ?: VOUCHER_DEFAULT_UNAVAILABLE_MESSAGE))
            })
        }
        invalidateCache()
        val dataObj = data as? JsonObject
        if (dataObj?.boolField("claimed") == true) {
            val merged = mergeClaimVoucher(requestedCampaignId, dataObj, null, cachedCampaign, now)
            if (merged != null) {
                val persisted = writeClaimedRecord(merged.campaignId, merged)
                val enrichedData = JsonObject(
                    dataObj + ("claimedAt" to JsonPrimitive(persisted.claimedAt)),
                )
                return VoucherEndpointResponse(200, enrichedData)
            }
        }
        return VoucherEndpointResponse(200, data)
    }

    // ---- 内部实现 ----

    private suspend fun fetchActive(now: Long): JsonElement {
        val data = try {
            fetcher.get("/api/vouchers/active").objField("data") ?: JsonNull
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            val fallback = buildJsonObject { put("active", JsonPrimitive(false)) }
            cacheData(fallback, now + VOUCHER_ACTIVE_ERROR_TTL_MS)
            return fallback
        }
        cacheData(data, now + VOUCHER_ACTIVE_CACHE_TTL_MS)
        return data
    }

    private suspend fun cachedData(now: Long): JsonElement? = cacheMutex.withLock {
        val entry = cache ?: return@withLock null
        if (now >= entry.expiresAtMs) {
            cache = null
            null
        } else {
            entry.data
        }
    }

    private suspend fun cacheData(data: JsonElement, expiresAtMs: Long) {
        cacheMutex.withLock { cache = CachedVoucherData(data, expiresAtMs) }
    }

    private suspend fun invalidateCache() {
        cacheMutex.withLock { cache = null }
    }

    /** 领取/补全写回：原子更新 `voucherClaimedMap`；写失败忽略（对齐上游）。 */
    private suspend fun writeClaimedRecord(campaignId: String, record: ClaimedRecord): ClaimedRecord {
        val cid = campaignId.trim()
        if (cid.isEmpty()) return record
        return try {
            store.update(VOUCHER_KV_CLAIMED_MAP) { raw ->
                val map = LinkedHashMap(parseVoucherClaimedMap(raw))
                val existing = map[cid]?.let { parseClaimedRecord(cid, it) }
                val merged = if (existing != null && existing.claimedAt > 0) {
                    record.copy(claimedAt = existing.claimedAt)
                } else {
                    record
                }
                map[cid] = claimedRecordJson(merged)
                VoucherKvWrite(encodeVoucherClaimedMap(map), merged)
            }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            record
        }
    }

    /** 复用合法旧 client id，否则生成新 id 并原子落库（读/写失败分别对齐上游的容错路径）。 */
    private suspend fun ensureClientId(): String {
        val candidate = try {
            clientIdGenerator()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            generateVoucherClientId()
        }
        return try {
            store.update(VOUCHER_KV_CLIENT_ID) { raw ->
                val normalized = normalizeVoucherClientId(raw) { candidate }
                VoucherKvWrite(if (normalized == candidate) candidate else null, normalized)
            }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            val existing = try {
                store.get(VOUCHER_KV_CLIENT_ID)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                null
            }
            normalizeVoucherClientId(existing) { candidate }
        }
    }

    private suspend fun readClaimedMapSafe(): JsonObject = try {
        parseVoucherClaimedMap(store.get(VOUCHER_KV_CLAIMED_MAP))
    } catch (c: CancellationException) {
        throw c
    } catch (_: Exception) {
        JsonObject(emptyMap())
    }

    private suspend fun historyJson(): JsonElement {
        val records = readClaimedHistoryFromMap(readClaimedMapSafe())
        return buildJsonArray {
            for (record in records) add(claimedRecordJson(record))
        }
    }
}

/** 字段顺序对齐上游 `ClaimedRecord` 序列化（ui-shared/checkin-voucher.ts）。 */
internal fun claimedRecordJson(record: ClaimedRecord): JsonObject = buildJsonObject {
    put("campaignId", record.campaignId)
    put("code", record.code)
    put("inviteUrl", record.inviteUrl)
    put("claimedAt", record.claimedAt)
    put("sponsorName", record.sponsorName)
    put("headline", record.headline)
    put("description", record.description)
    put("imageUrl", record.imageUrl)
    put("imageDarkUrl", record.imageDarkUrl)
}

private fun JsonElement.objField(key: String): JsonObject? =
    (this as? JsonObject)?.get(key) as? JsonObject

private fun JsonElement.boolField(key: String): Boolean? =
    ((this as? JsonObject)?.get(key) as? JsonPrimitive)
        ?.takeIf { !it.isString && it !is JsonNull }
        ?.booleanOrNull

private fun JsonObject.strField(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
