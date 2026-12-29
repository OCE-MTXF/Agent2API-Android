package com.agent2api.core

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeVoucherKvStore(initial: Map<String, String> = emptyMap()) : VoucherKvStore {
    private val mutex = Mutex()
    private val data = LinkedHashMap(initial)
    override suspend fun get(key: String): String? = data[key]
    override suspend fun put(key: String, value: String) {
        mutex.withLock { data[key] = value }
    }
    override suspend fun <T> update(key: String, transform: (String?) -> VoucherKvWrite<T>): T = mutex.withLock {
        val write = transform(data[key])
        if (write.value != null) data[key] = write.value
        write.result
    }
}

private class FakeVoucherFetcher : VoucherFetcher {
    var onGet: (String) -> JsonElement = { throw VoucherFetchException("官网福利服务暂不可用") }
    var onPost: (String, JsonObject) -> JsonElement = { _, _ -> throw VoucherFetchException("官网福利服务暂不可用") }
    val getCalls = mutableListOf<String>()
    val postBodies = mutableListOf<JsonObject>()
    override suspend fun get(path: String): JsonElement {
        getCalls.add(path)
        return onGet(path)
    }
    override suspend fun post(path: String, body: JsonObject): JsonElement {
        postBodies.add(body)
        return onPost(path, body)
    }
}

private fun envelope(data: String): JsonElement = Json.parseToJsonElement("""{"data":$data}""")

private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.boolV(key: String): Boolean? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
private fun JsonObject.longV(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull

class VoucherRuntimeTest {

    @Test
    fun offlineActiveReturns200FalseWithEmptyHistory() = runTest {
        val runtime = VoucherRuntime(FakeVoucherKvStore(), FakeVoucherFetcher(), clock = { 1_000L })
        val response = runtime.active()
        assertEquals(200, response.status)
        val body = response.body.jsonObject
        assertEquals(false, body.boolV("active"))
        assertTrue((body["history"] as? JsonArray)?.isEmpty() == true)
    }

    @Test
    fun activeCachesSuccessForFiveMinutes() = runTest {
        val fetcher = FakeVoucherFetcher()
        fetcher.onGet = { envelope("""{"active":true,"campaign":{"id":"c1"}}""") }
        var now = 0L
        val runtime = VoucherRuntime(FakeVoucherKvStore(), fetcher, clock = { now })
        runtime.active()
        runtime.active()
        assertEquals(1, fetcher.getCalls.size)
        now += VOUCHER_ACTIVE_CACHE_TTL_MS
        runtime.active()
        assertEquals(2, fetcher.getCalls.size)
    }

    @Test
    fun activeCachesErrorPlaceholderForSixtySeconds() = runTest {
        val fetcher = FakeVoucherFetcher()
        var now = 0L
        val runtime = VoucherRuntime(FakeVoucherKvStore(), fetcher, clock = { now })
        val first = runtime.active()
        runtime.active()
        assertEquals(200, first.status)
        assertEquals(false, first.body.jsonObject.boolV("active"))
        assertEquals(1, fetcher.getCalls.size)
        now += VOUCHER_ACTIVE_ERROR_TTL_MS
        runtime.active()
        assertEquals(2, fetcher.getCalls.size)
    }

    @Test
    fun activeEnrichesExistingRecordFromCachedCampaign() = runTest {
        val store = FakeVoucherKvStore(
            mapOf(
                VOUCHER_KV_CLAIMED_MAP to
                    """{"c1":{"campaignId":"c1","code":"OLD","inviteUrl":"https://agent2api.dev/i/x","claimedAt":111}}""",
            ),
        )
        val fetcher = FakeVoucherFetcher()
        fetcher.onGet = {
            envelope("""{"active":true,"campaign":{"id":"c1","sponsorName":"主办方","headline":"福利"}}""")
        }
        val runtime = VoucherRuntime(store, fetcher, clock = { 0L })
        val body = runtime.active().body.jsonObject
        val claimed = body["claimed"]?.jsonObject
        assertEquals("OLD", claimed?.str("code"))
        assertEquals("主办方", claimed?.str("sponsorName"))
        assertEquals(111L, claimed?.longV("claimedAt"))
        val persisted = Json.parseToJsonElement(store.get(VOUCHER_KV_CLAIMED_MAP)!!).jsonObject
        assertEquals("主办方", persisted["c1"]?.jsonObject?.str("sponsorName"))
    }

    @Test
    fun claimPersistsCodeAndOverwritesClaimedAt() = runTest {
        var now = 5_000L
        val store = FakeVoucherKvStore(mapOf(VOUCHER_KV_CLIENT_ID to "existing-id-8"))
        val fetcher = FakeVoucherFetcher()
        fetcher.onPost = { _, _ ->
            envelope("""{"claimed":true,"code":"CODE-1","campaignId":"c1","inviteUrl":"https://agent2api.dev/i/abc"}""")
        }
        val runtime = VoucherRuntime(store, fetcher, clock = { now })
        val body = runtime.claim(" c1 ").body.jsonObject
        assertEquals(true, body.boolV("claimed"))
        assertEquals("CODE-1", body.str("code"))
        assertEquals(5_000L, body.longV("claimedAt"))
        assertEquals("existing-id-8", fetcher.postBodies[0].str("clientId"))
        assertEquals("c1", fetcher.postBodies[0].str("campaignId"))
        val persisted = Json.parseToJsonElement(store.get(VOUCHER_KV_CLAIMED_MAP)!!).jsonObject
        assertEquals("CODE-1", persisted["c1"]?.jsonObject?.str("code"))
        assertEquals(5_000L, persisted["c1"]?.jsonObject?.longV("claimedAt"))
    }

    @Test
    fun claimEnrichesFromCachedCampaign() = runTest {
        val store = FakeVoucherKvStore(mapOf(VOUCHER_KV_CLIENT_ID to "existing-id-8"))
        val fetcher = FakeVoucherFetcher()
        fetcher.onGet = {
            envelope("""{"active":true,"campaign":{"id":"c1","sponsorName":"主办方","inviteUrl":"https://agent2api.dev/i/official"}}""")
        }
        fetcher.onPost = { _, _ ->
            envelope("""{"claimed":true,"code":"CODE-1","campaignId":"c1","inviteUrl":"https://agent2api.dev/i/personal"}""")
        }
        val runtime = VoucherRuntime(store, fetcher, clock = { 0L })
        runtime.active() // 预热 TTL 缓存
        val body = runtime.claim("c1").body.jsonObject
        // 上游 claim 只在响应 data 上覆写 claimedAt；campaign 的展示字段补全只写入本地记录。
        assertNull(body.str("sponsorName"))
        assertEquals(0L, body.longV("claimedAt"))
        assertEquals("https://agent2api.dev/i/personal", body.str("inviteUrl"))
        val persisted = Json.parseToJsonElement(store.get(VOUCHER_KV_CLAIMED_MAP)!!).jsonObject
        val record = persisted["c1"]?.jsonObject
        assertEquals("主办方", record?.str("sponsorName"))
        // 个人邀请链接只在记录为空时才被 campaign 覆盖；这里记录已带 inviteUrl，保留原值
        assertEquals("https://agent2api.dev/i/personal", record?.str("inviteUrl"))
        assertEquals(0L, record?.longV("claimedAt"))
    }

    @Test
    fun claimOfflineReturns502AndKeepsCache() = runTest {
        val fetcher = FakeVoucherFetcher()
        fetcher.onGet = { envelope("""{"active":true,"campaign":{"id":"c1"}}""") }
        val runtime = VoucherRuntime(FakeVoucherKvStore(), fetcher, clock = { 0L })
        runtime.active()
        val response = runtime.claim("c1")
        assertEquals(502, response.status)
        val body = response.body.jsonObject
        assertEquals(false, body.boolV("success"))
        assertEquals("官网福利服务暂不可用", body.str("error"))
        // 上游 Err 分支直接返回 502，不执行 invalidate_cached_active；缓存保留到 TTL。
        runtime.active()
        assertEquals(1, fetcher.getCalls.size)
    }

    @Test
    fun claimSuccessInvalidatesCache() = runTest {
        val fetcher = FakeVoucherFetcher()
        fetcher.onGet = { envelope("""{"active":true,"campaign":{"id":"c1"}}""") }
        fetcher.onPost = { _, _ -> envelope("""{"claimed":false,"reason":"sold_out"}""") }
        val runtime = VoucherRuntime(FakeVoucherKvStore(), fetcher, clock = { 0L })
        runtime.active()
        val body = runtime.claim("c1").body.jsonObject
        assertEquals(false, body.boolV("claimed"))
        assertEquals("sold_out", body.str("reason"))
        runtime.active()
        assertEquals(2, fetcher.getCalls.size)
    }

    @Test
    fun missingClientIdIsGeneratedAndPersisted() = runTest {
        val store = FakeVoucherKvStore()
        val runtime = VoucherRuntime(store, FakeVoucherFetcher(), clock = { 0L })
        runtime.claim("c1")
        val stored = store.get(VOUCHER_KV_CLIENT_ID)
        assertTrue(stored != null && Regex("^a2a-[0-9a-f]{32}$").matches(stored))
    }

    @Test
    fun shortExistingClientIdIsReplaced() = runTest {
        val store = FakeVoucherKvStore(mapOf(VOUCHER_KV_CLIENT_ID to "short"))
        val runtime = VoucherRuntime(store, FakeVoucherFetcher(), clock = { 0L })
        runtime.claim("c1")
        val stored = store.get(VOUCHER_KV_CLIENT_ID)!!
        assertNotEquals("short", stored)
        assertTrue(Regex("^a2a-[0-9a-f]{32}$").matches(stored))
    }
}
