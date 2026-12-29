package com.agent2api.core

import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoucherClaimFlowTest {

    private data class Target(override val label: String) : VoucherEgressTarget

    private class FakeKv(initial: Map<String, String> = emptyMap()) : VoucherFlowKvStore {
        val values = linkedMapOf<String, String>().apply { putAll(initial) }
        val puts = mutableListOf<Pair<String, String>>()
        var readFailure: RuntimeException? = null
        var writeFailure: RuntimeException? = null

        override suspend fun get(key: String): String? {
            readFailure?.let { throw it }
            return values[key]
        }

        override suspend fun put(key: String, value: String) {
            puts += key to value
            writeFailure?.let { throw it }
            values[key] = value
        }
    }

    private class Harness(initialKv: Map<String, String> = emptyMap()) {
        val kv = FakeKv(initialKv)
        var nowMs = 1_000L
        var targets: suspend () -> List<VoucherEgressTarget> = { listOf(Target("直连")) }
        var handler: suspend (VoucherFlowRequest) -> VoucherFlowResponse = { error("handler not set") }
        val requests = mutableListOf<VoucherFlowRequest>()
        val targetLabels = mutableListOf<String>()
        val flow = VoucherClaimFlow(
            fetch = { request, target ->
                requests += request
                targetLabels += target.label
                handler(request)
            },
            kv = kv,
            candidates = { targets() },
            clock = { nowMs },
            generateClientId = { "a2a-0123456789abcdef0123456789abcdef" },
        )
    }

    private fun response(status: Int, body: String, truncated: Boolean = false): VoucherFlowResponse =
        VoucherFlowResponse(status, body.toByteArray(Charsets.UTF_8), truncated)

    private fun envelope(data: String): String = """{"success":true,"data":$data}"""

    private fun dataOf(result: VoucherFlowResult): JsonObject = result.body["data"]!!.jsonObject

    private fun claimPayload(harness: Harness): JsonObject {
        val request = harness.requests.last { it.method == VoucherFlowHttpMethod.POST }
        return GatewayJson.parseToJsonElement(request.body!!) as JsonObject
    }

    private fun storedRecord(harness: Harness, campaignId: String): ClaimedRecord {
        val map = parseVoucherClaimedMap(harness.kv.values[VOUCHER_KV_CLAIMED_MAP])
        return parseClaimedRecord(campaignId, map[campaignId]!!)!!
    }

    @Test
    fun activeFetchesEnrichesClaimedRecordAndPreservesRawCampaign() = runBlocking {
        val harness = Harness(
            mapOf(
                VOUCHER_KV_CLAIMED_MAP to
                    """{"c1":{"campaignId":"c1","code":"OLD","inviteUrl":"https://invite","claimedAt":50}}""",
            ),
        )
        harness.handler = {
            response(
                200,
                envelope(
                    """{"active":true,"campaign":{"id":"c1","headline":"H","imageUrl":"https://img","unknown":{"x":1}},"claimed":null,"history":[]}""",
                ),
            )
        }

        val result = harness.flow.active()

        assertEquals(200, result.status)
        assertEquals(VOUCHER_CACHE_CONTROL, result.cacheControl)
        val data = dataOf(result)
        assertEquals(true, data.bool("active"))
        val campaign = data["campaign"]!!.jsonObject
        assertEquals(JsonPrimitive(1), campaign["unknown"]!!.jsonObject["x"])
        val claimed = data["claimed"]!!.jsonObject
        assertEquals("OLD", claimed.str("code"))
        assertEquals("H", claimed.str("headline"))
        assertEquals("https://img", claimed.str("imageUrl"))
        assertEquals(50L, claimed.long("claimedAt"))
        val history = data["history"]!!.jsonArray.map { it.jsonObject }
        assertEquals(1, history.size)
        assertEquals("H", history[0].str("headline"))

        // 补全后的记录回写 KV。
        val stored = storedRecord(harness, "c1")
        assertEquals("H", stored.headline)
        assertEquals("https://img", stored.imageUrl)
        assertEquals(50L, stored.claimedAt)

        val request = harness.requests.single()
        assertEquals(VoucherFlowHttpMethod.GET, request.method)
        assertEquals("https://agent2api.dev/api/vouchers/active", request.url)
        assertEquals("application/json", request.headers["Accept"])
        assertEquals("Agent2API-Vouchers/1", request.headers["User-Agent"])
        assertNull(request.body)
        assertEquals(6_000L, request.timeoutMs)
        assertEquals(listOf("直连"), harness.targetLabels)
    }

    @Test
    fun inactiveResponseCarriesOfflineHistorySortedByClaimedAt() = runBlocking {
        val harness = Harness(
            mapOf(
                VOUCHER_KV_CLAIMED_MAP to
                    """{"old":{"campaignId":"old","code":"A","inviteUrl":"","claimedAt":100},"new":{"campaignId":"new","code":"B","inviteUrl":"","claimedAt":200}}""",
            ),
        )
        harness.handler = { response(200, envelope("""{"active":false,"history":[]}""")) }

        val data = dataOf(harness.flow.active())
        assertEquals(false, data.bool("active"))
        assertEquals(listOf("new", "old"), data["history"]!!.jsonArray.map { it.jsonObject.str("campaignId") })
        assertFalse(data.containsKey("campaign"))
        assertFalse(data.containsKey("claimed"))
    }

    @Test
    fun activeErrorResponseIs200InactiveAndCachedFor60s() = runBlocking {
        val harness = Harness()
        var calls = 0
        harness.handler = {
            calls++
            if (calls == 1) throw IOException("connect timeout") else
                response(200, envelope("""{"active":false}"""))
        }

        val first = harness.flow.active()
        assertEquals(200, first.status)
        assertFalse(dataOf(first).bool("active")!!)
        assertEquals(1, harness.requests.size)

        harness.nowMs = 1_000L + VOUCHER_ACTIVE_ERROR_TTL_MS - 1
        harness.flow.active()
        assertEquals("错误缓存 60s 内不再请求", 1, harness.requests.size)

        harness.nowMs = 1_000L + VOUCHER_ACTIVE_ERROR_TTL_MS
        harness.flow.active()
        assertEquals("到 60s 边界重新请求", 2, harness.requests.size)
    }

    @Test
    fun activeSuccessCachedFor300s() = runBlocking {
        val harness = Harness()
        var calls = 0
        harness.handler = {
            calls++
            if (calls == 1) {
                response(200, envelope("""{"active":true,"campaign":{"id":"c1"}}"""))
            } else {
                response(200, envelope("""{"active":false}"""))
            }
        }

        val first = dataOf(harness.flow.active())
        assertEquals(true, first.bool("active"))

        harness.nowMs = 1_000L + VOUCHER_ACTIVE_CACHE_TTL_MS - 1
        assertEquals(true, dataOf(harness.flow.active()).bool("active"))
        assertEquals(1, harness.requests.size)

        harness.nowMs = 1_000L + VOUCHER_ACTIVE_CACHE_TTL_MS
        assertEquals(false, dataOf(harness.flow.active()).bool("active"))
        assertEquals(2, harness.requests.size)
    }

    @Test
    fun activeFailsOverOnTransportErrorAnd5xx() = runBlocking {
        val harness = Harness()
        harness.targets = { listOf(Target("A"), Target("B"), Target("C")) }
        var index = 0
        harness.handler = {
            when (index++) {
                0 -> throw IOException("tls handshake failed")
                1 -> response(503, """{"error":"upstream busy"}""")
                else -> response(200, envelope("""{"active":true,"campaign":{"id":"c1"}}"""))
            }
        }

        val data = dataOf(harness.flow.active())
        assertEquals(true, data.bool("active"))
        assertEquals(listOf("A", "B", "C"), harness.targetLabels)
        assertEquals(3, harness.requests.size)
    }

    @Test
    fun activeHttp4xxIsFatalAndDoesNotTryNextEgress() = runBlocking {
        val harness = Harness()
        harness.targets = { listOf(Target("A"), Target("B")) }
        harness.handler = { response(404, """{"error":"活动不存在"}""") }

        val data = dataOf(harness.flow.active())
        assertEquals(false, data.bool("active"))
        assertEquals(1, harness.requests.size)
        assertEquals(listOf("A"), harness.targetLabels)
    }

    @Test
    fun activeOversizedResponseIsFatal() = runBlocking {
        val harness = Harness()
        harness.targets = { listOf(Target("A"), Target("B")) }
        harness.handler = {
            response(200, "x".repeat(VOUCHER_MAX_RESPONSE_BYTES + 1))
        }

        val data = dataOf(harness.flow.active())
        assertEquals(false, data.bool("active"))
        assertEquals(1, harness.requests.size)
    }

    @Test
    fun activeTruncatedFlagIsTreatedAsOversized() = runBlocking {
        val harness = Harness()
        harness.targets = { listOf(Target("A"), Target("B")) }
        harness.handler = { response(200, """{"active":true}""", truncated = true) }

        val data = dataOf(harness.flow.active())
        assertEquals(false, data.bool("active"))
        assertEquals(1, harness.requests.size)
    }

    @Test
    fun activeMalformedJsonIsCachedAsError() = runBlocking {
        val harness = Harness()
        var calls = 0
        harness.handler = {
            calls++
            if (calls == 1) response(200, "not-json") else
                response(200, envelope("""{"active":true,"campaign":{"id":"c1"}}"""))
        }

        val first = dataOf(harness.flow.active())
        assertEquals(false, first.bool("active"))
        harness.nowMs += 1_000L
        val second = dataOf(harness.flow.active())
        assertEquals(false, second.bool("active"))
        assertEquals(1, harness.requests.size)
    }

    @Test
    fun claimErrorSurfacesWebsiteMessageAndIsNotRetriedOn4xx() = runBlocking {
        val harness = Harness()
        harness.targets = { listOf(Target("A"), Target("B")) }
        harness.handler = {
            response(404, """{"error":"活动已结束"}""")
        }

        val result = harness.flow.claim(buildJsonObject { put("campaignId", "c1") })

        assertEquals(502, result.status)
        assertEquals(false, result.body.bool("success"))
        assertEquals("活动已结束", result.body.str("error"))
        assertEquals(1, harness.requests.size)
    }

    @Test
    fun claimCandidateResolutionFailureReturns502WithoutFetch() = runBlocking {
        val harness = Harness()
        harness.targets = { throw IllegalStateException("指定的更新出口不可用（bad proxy）") }

        val result = harness.flow.claim(null)

        assertEquals(502, result.status)
        assertEquals("指定的更新出口不可用（bad proxy）", result.body.str("error"))
        assertTrue(harness.requests.isEmpty())
    }

    @Test
    fun claimSuccessMergesRecordUsesClientIdAndInvalidatesCache() = runBlocking {
        val harness = Harness()
        var activeCalls = 0
        harness.handler = { request ->
            when {
                request.method == VoucherFlowHttpMethod.GET -> {
                    activeCalls++
                    response(200, envelope("""{"active":true,"campaign":{"id":"c1","headline":"H","sponsorName":"S"}}"""))
                }
                else -> response(
                    200,
                    envelope("""{"claimed":true,"code":"  CODE  ","campaignId":"c1","inviteUrl":" https://invite ","claimedAt":999,"extra":"kept"}"""),
                )
            }
        }

        harness.flow.active()
        harness.nowMs = 5_000L
        val result = harness.flow.claim(buildJsonObject { put("campaignId", "c1") })

        assertEquals(200, result.status)
        assertEquals(true, result.body.bool("success"))
        val data = dataOf(result)
        assertEquals("  CODE  ", data.str("code"))
        assertEquals("kept", data.str("extra"))
        assertEquals(5_000L, data.long("claimedAt"))

        val payload = claimPayload(harness)
        assertEquals("a2a-0123456789abcdef0123456789abcdef", payload.str("clientId"))
        assertEquals("c1", payload.str("campaignId"))
        assertEquals(
            "a2a-0123456789abcdef0123456789abcdef",
            harness.kv.values[VOUCHER_KV_CLIENT_ID],
        )

        val stored = storedRecord(harness, "c1")
        assertEquals("CODE", stored.code)
        assertEquals("https://invite", stored.inviteUrl)
        assertEquals(5_000L, stored.claimedAt)
        assertEquals("H", stored.headline)
        assertEquals("S", stored.sponsorName)

        // 领取成功即失效 active 缓存，下一次 active 必须重新联网。
        harness.flow.active()
        assertEquals(2, activeCalls)
    }

    @Test
    fun claimPreservesFirstClaimedAtAndExistingDisplayFields() = runBlocking {
        val harness = Harness(
            mapOf(
                VOUCHER_KV_CLAIMED_MAP to
                    """{"c1":{"campaignId":"c1","code":"OLD","inviteUrl":"","claimedAt":111,"sponsorName":"Old Sponsor","headline":"Old Headline"}}""",
            ),
        )
        harness.nowMs = 9_000L
        harness.handler = {
            response(200, envelope("""{"claimed":true,"campaignId":"c1","code":"NEW","inviteUrl":"https://i"}"""))
        }

        val result = harness.flow.claim(buildJsonObject { put("campaignId", "c1") })

        assertEquals(111L, dataOf(result).long("claimedAt"))
        val stored = storedRecord(harness, "c1")
        assertEquals("NEW", stored.code)
        assertEquals(111L, stored.claimedAt)
        assertEquals("Old Sponsor", stored.sponsorName)
        assertEquals("Old Headline", stored.headline)
    }

    @Test
    fun claimReusesStoredClientIdWithoutRewritingIt() = runBlocking {
        val validId = "existing-client-id"
        val harness = Harness(mapOf(VOUCHER_KV_CLIENT_ID to validId))
        harness.handler = {
            response(200, envelope("""{"claimed":false}"""))
        }

        harness.flow.claim(null)
        harness.flow.claim(null)

        assertEquals(validId, claimPayload(harness).str("clientId"))
        assertEquals(0, harness.kv.puts.count { it.first == VOUCHER_KV_CLIENT_ID })
        assertEquals("", claimPayload(harness).str("campaignId"))
    }

    @Test
    fun claimGeneratesClientIdWhenStoredValueIsTooShort() = runBlocking {
        val harness = Harness(mapOf(VOUCHER_KV_CLIENT_ID to "short"))
        harness.handler = {
            response(200, envelope("""{"claimed":false}"""))
        }

        harness.flow.claim(buildJsonObject { put("campaignId", "c9") })

        val generated = "a2a-0123456789abcdef0123456789abcdef"
        assertEquals(generated, harness.kv.values[VOUCHER_KV_CLIENT_ID])
        assertEquals(generated, claimPayload(harness).str("clientId"))
        assertEquals("c9", claimPayload(harness).str("campaignId"))
    }

    @Test
    fun claimWebsiteFailureKeepsCacheAndDoesNotPersist() = runBlocking {
        val harness = Harness()
        var activeCalls = 0
        var claimCalls = 0
        harness.handler = { request ->
            if (request.method == VoucherFlowHttpMethod.GET) {
                activeCalls++
                response(200, envelope("""{"active":true,"campaign":{"id":"c1"}}"""))
            } else {
                claimCalls++
                response(502, """{"error":"官网维护中"}""")
            }
        }

        harness.flow.active()
        val result = harness.flow.claim(buildJsonObject { put("campaignId", "c1") })

        assertEquals(502, result.status)
        assertEquals("官网维护中", result.body.str("error"))
        assertNull(harness.kv.values[VOUCHER_KV_CLAIMED_MAP])
        assertTrue(claimCalls >= 1)

        // 失败不清缓存：TTL 内 active 不再联网。
        harness.nowMs += 1_000L
        harness.flow.active()
        assertEquals(1, activeCalls)
    }

    @Test
    fun claimNonClaimedDataIsPassedThroughAndCacheIsInvalidated() = runBlocking {
        val harness = Harness()
        var activeCalls = 0
        harness.handler = { request ->
            if (request.method == VoucherFlowHttpMethod.GET) {
                activeCalls++
                response(200, envelope("""{"active":true,"campaign":{"id":"c1"}}"""))
            } else {
                response(200, envelope("""{"claimed":false,"message":"暂无新码"}"""))
            }
        }

        harness.flow.active()
        val result = harness.flow.claim(buildJsonObject { put("campaignId", "c1") })

        assertEquals(200, result.status)
        assertEquals(false, dataOf(result).bool("claimed"))
        assertEquals("暂无新码", dataOf(result).str("message"))
        assertNull(harness.kv.values[VOUCHER_KV_CLAIMED_MAP])

        harness.flow.active()
        assertEquals(2, activeCalls)
    }

    @Test
    fun claimMalformedWebsiteJsonReturns502() = runBlocking {
        val harness = Harness()
        harness.handler = { response(200, "not-json") }

        val result = harness.flow.claim(null)

        assertEquals(502, result.status)
        assertEquals("官网福利接口返回异常（HTTP 200）", result.body.str("error"))
    }

    @Test
    fun claimRejectsLooseNestedJsonLiteral() = runBlocking {
        val harness = Harness()
        harness.handler = {
            response(200, """{"success":true,"data":{"claimed":false,"campaignId":not-json}}""")
        }

        val result = harness.flow.claim(null)

        assertEquals(502, result.status)
        assertEquals("官网福利接口返回异常（HTTP 200）", result.body.str("error"))
    }

    @Test
    fun kvReadFailureFallsBackToEmptyHistory() = runBlocking {
        val harness = Harness()
        harness.kv.readFailure = IllegalStateException("db locked")
        harness.handler = { response(200, envelope("""{"active":true,"campaign":{"id":"c1","headline":"H"}}""")) }

        val data = dataOf(harness.flow.active())

        assertEquals(true, data.bool("active"))
        assertEquals(0, data["history"]!!.jsonArray.size)
        assertTrue(harness.kv.puts.isEmpty())
    }

    @Test
    fun kvWriteFailureDoesNotBreakClaimResponse() = runBlocking {
        val harness = Harness()
        harness.kv.writeFailure = IllegalStateException("disk full")
        harness.handler = { response(200, envelope("""{"claimed":true,"campaignId":"c1","code":"C"}""")) }

        val result = harness.flow.claim(buildJsonObject { put("campaignId", "c1") })

        assertEquals(200, result.status)
        assertEquals("C", dataOf(result).str("code"))
    }

    @Test
    fun errorDetailJoinsCauseChainAndDeduplicates() {
        val root = IllegalStateException("connection refused")
        val error = IOException("connect failed", root)
        assertEquals("connect failed → connection refused", voucherErrorDetail(error))
        assertEquals("未知错误", voucherErrorDetail(RuntimeException()))
    }
}
