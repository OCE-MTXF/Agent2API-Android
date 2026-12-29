package com.agent2api.core

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

private class FakeTransport(private val handler: (VoucherHttpRequest) -> VoucherHttpResponse) : VoucherTransport {
    val calls = mutableListOf<VoucherHttpRequest>()
    override suspend fun execute(request: VoucherHttpRequest): VoucherHttpResponse {
        calls.add(request)
        return handler(request)
    }
}

private class ThrowingTransport(private val error: Exception = IOException("boom")) : VoucherTransport {
    override suspend fun execute(request: VoucherHttpRequest): VoucherHttpResponse = throw error
}

private fun ok(json: String, status: Int = 200) = VoucherHttpResponse(status, json.encodeToByteArray())

class VoucherWebsiteClientTest {

    private fun client(
        vararg transports: VoucherTransport,
        logLines: MutableList<String> = mutableListOf(),
    ): VoucherWebsiteClient = VoucherWebsiteClient(
        candidateProvider = VoucherCandidateProvider {
            transports.mapIndexed { index, transport -> VoucherEgressCandidate("候选$index", transport) }
        },
        log = VoucherFetchLog { logLines.add(it) },
    )

    @Test
    fun fallsBackToNextCandidateAfterTransportFailure() = runTest {
        val good = FakeTransport { ok("""{"data":{"active":true}}""") }
        val client = client(ThrowingTransport(), good)
        val parsed = client.get("/api/vouchers/active")
        assertEquals(true, parsed.toString().contains("active"))
        assertEquals(1, good.calls.size)
    }

    @Test
    fun oversizedResponseIsTerminal() = runTest {
        val second = FakeTransport { ok("""{"data":{"active":true}}""") }
        val oversized = FakeTransport { VoucherHttpResponse(200, ByteArray(VOUCHER_MAX_RESPONSE_BYTES + 1)) }
        val client = client(oversized, second)
        val error = try {
            client.get("/api/vouchers/active")
            null
        } catch (e: VoucherFetchException) {
            e
        }
        assertEquals("官网福利接口响应过大", error?.message)
        assertTrue(second.calls.isEmpty())
    }

    @Test
    fun invalidJsonIsTerminalWithStatus() = runTest {
        val client = client(FakeTransport { ok("not json") })
        val error = try {
            client.get("/api/vouchers/active")
            null
        } catch (e: VoucherFetchException) {
            e
        }
        assertEquals("官网福利接口返回异常（HTTP 200）", error?.message)
    }

    @Test
    fun clientErrorSurfacesBodyErrorMessage() = runTest {
        val client = client(FakeTransport { ok("""{"error":"请先登录官网"}""", 403) })
        val error = try {
            client.get("/api/vouchers/active")
            null
        } catch (e: VoucherFetchException) {
            e
        }
        assertEquals("请先登录官网", error?.message)
    }

    @Test
    fun serverErrorFallsBackToNextCandidate() = runTest {
        val good = FakeTransport { ok("""{"data":{"active":true}}""") }
        val bad = FakeTransport { ok("""{"error":"官网福利接口内部错误"}""", 500) }
        val logLines = mutableListOf<String>()
        val client = client(bad, good, logLines = logLines)
        val parsed = client.get("/api/vouchers/active")
        assertTrue(parsed.toString().contains("active"))
        assertTrue(logLines.joinToString("\n").contains("HTTP 500"))
        assertFalse(logLines.joinToString("\n").contains("内部错误"))
    }

    @Test
    fun logsNeverContainResponseBodyOrSecrets() = runTest {
        val leaking = FakeTransport { ok("""{"error":"SECRET-CODE-123"}""", 502) }
        val failing = ThrowingTransport(IOException("boom"))
        val logLines = mutableListOf<String>()
        val client = client(leaking, failing, logLines = logLines)
        try {
            client.get("/api/vouchers/active")
        } catch (_: VoucherFetchException) {
        }
        val joined = logLines.joinToString("\n")
        assertTrue(joined.contains("HTTP 502"))
        assertTrue(joined.contains("IOException"))
        assertFalse(joined.contains("SECRET-CODE-123"))
        assertFalse(joined.contains("boom"))
    }

    @Test
    fun sendsUpstreamHeadersAndJsonBody() = runTest {
        val transport = FakeTransport { ok("""{"data":{}}""") }
        val client = client(transport)
        client.get("/api/vouchers/active")
        val getRequest = transport.calls[0]
        assertEquals("https://agent2api.dev/api/vouchers/active", getRequest.url)
        assertEquals("application/json", getRequest.headers["Accept"])
        assertEquals("Agent2API-Vouchers/1", getRequest.headers["User-Agent"])
        assertFalse(getRequest.headers.containsKey("Content-Type"))
        assertEquals(VOUCHER_FETCH_TIMEOUT_MS, getRequest.timeoutMs)

        client.post(
            "/api/vouchers/claim",
            buildJsonObject {
                put("clientId", "a2a-test")
                put("campaignId", "c1")
            },
        )
        val postRequest = transport.calls[1]
        assertEquals("application/json", postRequest.headers["Content-Type"])
        assertEquals("""{"clientId":"a2a-test","campaignId":"c1"}""", postRequest.body)
    }

    @Test
    fun exhaustedCandidatesUseLastServerMessage() = runTest {
        val first = FakeTransport { ok("""{"error":"第一个出口错误"}""", 500) }
        val second = FakeTransport { ok("""{"error":"第二个出口错误"}""", 500) }
        val client = client(first, second)
        val error = try {
            client.get("/api/vouchers/active")
            null
        } catch (e: VoucherFetchException) {
            e
        }
        assertEquals("第二个出口错误", error?.message)
    }

    @Test
    fun emptyCandidateListUsesDefaultMessage() = runTest {
        val client = VoucherWebsiteClient(VoucherCandidateProvider { emptyList() })
        val error = try {
            client.get("/api/vouchers/active")
            null
        } catch (e: VoucherFetchException) {
            e
        }
        assertEquals("官网福利服务暂不可用", error?.message)
    }

    @Test
    fun candidateProviderFailureUsesDefaultMessage() = runTest {
        val client = VoucherWebsiteClient(VoucherCandidateProvider { throw IllegalStateException("no candidates") })
        val error = try {
            client.get("/api/vouchers/active")
            null
        } catch (e: VoucherFetchException) {
            e
        }
        assertEquals("官网福利服务暂不可用", error?.message)
    }
}
