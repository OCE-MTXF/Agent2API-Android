package com.agent2api.http

import com.agent2api.core.VoucherFetchException
import com.agent2api.core.VoucherFetcher
import com.agent2api.core.VoucherKvStore
import com.agent2api.core.VoucherKvWrite
import com.agent2api.core.VoucherRuntime
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private class InMemoryVoucherKvStore(initial: Map<String, String> = emptyMap()) : VoucherKvStore {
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

private class OfflineVoucherFetcher : VoucherFetcher {
    override suspend fun get(path: String): JsonElement = throw VoucherFetchException("官网福利服务暂不可用")
    override suspend fun post(path: String, body: JsonObject): JsonElement = throw VoucherFetchException("官网福利服务暂不可用")
}

class VoucherRuntimeEndpointsTest {

    private fun runtime(): VoucherRuntime = VoucherRuntime(InMemoryVoucherKvStore(), OfflineVoucherFetcher(), clock = { 1L })

    @Test
    fun activeRequiresApiKey() = testApplication {
        application { voucherRuntimeModule(testDeps(), runtime()) }
        val response = client.get("/api/vouchers/active")
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun activeOfflineReturns200NoStoreWithHistory() = testApplication {
        application { voucherRuntimeModule(testDeps(), runtime()) }
        val response = client.get("/api/vouchers/active") { header("x-api-key", "sk-test") }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("no-store", response.headers["Cache-Control"])
        val body = response.bodyAsText()
        assertTrue(body.contains("\"active\""))
        assertTrue(body.contains("\"history\""))
    }

    @Test
    fun claimRequiresApiKeyAndValidJsonBody() = testApplication {
        application { voucherRuntimeModule(testDeps(), runtime()) }
        assertEquals(HttpStatusCode.Unauthorized, client.post("/api/vouchers/claim").status)
        val invalid = client.post("/api/vouchers/claim") {
            header("x-api-key", "sk-test")
            contentType(ContentType.Application.Json)
            setBody("{not-json")
        }
        assertEquals(HttpStatusCode.BadRequest, invalid.status)
        assertEquals("no-store", invalid.headers["Cache-Control"])
    }

    @Test
    fun claimRejectsNonStringCampaignId() = testApplication {
        application { voucherRuntimeModule(testDeps(), runtime()) }
        val response = client.post("/api/vouchers/claim") {
            header("x-api-key", "sk-test")
            contentType(ContentType.Application.Json)
            setBody("""{"campaignId":123}""")
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun claimMissingBodyStillRequestsDefaultCampaignId() = testApplication {
        application { voucherRuntimeModule(testDeps(), runtime()) }
        val response = client.post("/api/vouchers/claim") {
            header("x-api-key", "sk-test")
        }
        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertTrue(response.bodyAsText().contains("\"success\":false"))
    }

    @Test
    fun claimOfflineReturns502NoStore() = testApplication {
        application { voucherRuntimeModule(testDeps(), runtime()) }
        val response = client.post("/api/vouchers/claim") {
            header("x-api-key", "sk-test")
            contentType(ContentType.Application.Json)
            setBody("""{"campaignId":"c1"}""")
        }
        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertEquals("no-store", response.headers["Cache-Control"])
        assertTrue(response.bodyAsText().contains("官网福利服务暂不可用"))
    }
}
