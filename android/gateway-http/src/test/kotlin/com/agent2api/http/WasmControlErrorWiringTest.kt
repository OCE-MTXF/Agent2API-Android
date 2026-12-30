package com.agent2api.http

import com.agent2api.core.GatewayError
import com.agent2api.core.InMemoryCooldownStore
import com.agent2api.core.ResolvedModel
import com.agent2api.core.RouteTarget
import com.agent2api.provider.AccountErrorSemantic
import com.agent2api.provider.ChatRequest
import com.agent2api.provider.ProviderAdapter
import com.agent2api.provider.ProviderContext
import com.agent2api.provider.UpstreamErrorClass
import com.agent2api.provider.UpstreamException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** WASM 控制错误的元数据 / 重试字段进入 GatewayPipeline 与 PassthroughForwarder 的接线测试。 */
class WasmControlErrorWiringTest {
    private val now = 1_700_000_000_000L
    private val firstReset = now + 150_500L
    private val lastReset = now + 90_001L

    private fun request() = ChatRequest(
        payload = buildJsonObject {
            put("model", "gpt-test")
            put("stream", false)
            putJsonArray("messages") {}
        },
        model = "gpt-test",
        stream = false,
    )

    private fun resolved() = ResolvedModel("gpt-test", listOf(RouteTarget("openai", "gpt-upstream")))

    @Test
    fun allAccountsQuotaExhaustedReturnsLastUpstreamErrorWithControlMetadata() = runTest {
        val store = FakeAccountStore(listOf(account(1, 0), account(2, 1)))
        val provider = FakeProvider().apply {
            classify = { status, body ->
                if (status != 429) {
                    UpstreamErrorClass.Fatal(status, message = "unexpected")
                } else if (body.contains("first")) {
                    UpstreamErrorClass.QuotaLimited(
                        status = status,
                        resetAt = firstReset,
                        retryAfterSeconds = 151,
                        message = "first quota",
                        upstreamCode = 6004,
                    )
                } else {
                    UpstreamErrorClass.QuotaLimited(
                        status = status,
                        resetAt = lastReset,
                        retryAfterSeconds = 91,
                        message = "second quota",
                        upstreamCode = 6004,
                    )
                }
            }
            failures[1] = UpstreamException(
                status = 429,
                body = """{"error":{"message":"first"}}""",
                retryAfterSeconds = 151,
                accountSemantic = AccountErrorSemantic.QUOTA_EXHAUSTED,
                resetAt = firstReset,
                upstreamCode = 6004,
                credentialScope = "provider",
                code = "first_vendor_code",
            )
            failures[2] = UpstreamException(
                status = 429,
                body = """{"error":{"message":"second"}}""",
                retryAfterSeconds = 91,
                accountSemantic = AccountErrorSemantic.REFRESH_UNCONFIRMED,
                resetAt = lastReset,
                upstreamCode = 6004,
                credentialScope = "session",
                code = "last_vendor_code",
            )
        }
        val cooldowns = InMemoryCooldownStore()
        val deps = testDeps(accounts = store, provider = provider, cooldowns = cooldowns, nowMs = now)
        val tracker = AttemptTracker()

        try {
            GatewayPipeline(deps, ServerConfig()).forward(request(), resolved(), "a2a_test", now, tracker)
            fail("应当抛出最后一个上游额度错误")
        } catch (error: GatewayError) {
            assertEquals(429, error.status)
            assertEquals("second quota", error.message)
            assertEquals("last_vendor_code", error.code)
            assertEquals(6004L, error.upstreamCode)
            assertEquals(lastReset, error.resetAt)
            assertEquals(91L, error.retryAfterSeconds)
            assertEquals("session", error.credentialScope)
            assertEquals(AccountErrorSemantic.REFRESH_UNCONFIRMED, error.accountSemantic)
            assertEquals("91", error.retryAfterHeader())

            val payload = error.payload(now).getValue("error").jsonObject
            assertEquals("rate_limit_exceeded", payload.getValue("type").jsonPrimitive.content)
            assertEquals("last_vendor_code", payload.getValue("code").jsonPrimitive.content)
            assertEquals(6004L, payload.getValue("upstream_code").jsonPrimitive.long)
            assertEquals("session", payload.getValue("credential_scope").jsonPrimitive.content)
            assertEquals(lastReset, payload.getValue("reset_at").jsonPrimitive.long)
            assertEquals(
                GatewayError.formatResetAtText(lastReset),
                payload.getValue("reset_at_text").jsonPrimitive.content,
            )
        }
        assertEquals(2, tracker.attempts)
        assertEquals(listOf(1L, 2L), provider.calls.map { it.accountId })
        // 两个账号分别按各自元数据记冷却；第二个不沿用第一个账号的恢复时刻。
        assertTrue(cooldowns.isCooling(1, "gpt-upstream", now + 150_000L))
        assertTrue(cooldowns.isCooling(2, "gpt-upstream", now + 90_000L))
    }

    @Test
    fun passthroughQuotaExhaustionKeepsLastControlError() = runTest {
        val deps = testDeps(nowMs = now)
        val config = ServerConfig()
        val forwarder = PassthroughForwarder(deps, config, GatewayPipeline(deps, config))
        try {
            forwarder.forward<JsonObject>(
                payload = buildJsonObject { put("input", "x") },
                resolved = resolved(),
                requestId = "a2a_test",
                nowMs = now,
                tracker = AttemptTracker(),
                label = "嵌入",
                supports = { _, _ -> true },
                send = { _: ProviderAdapter, _: ProviderContext, _: JsonObject ->
                    throw UpstreamException(
                        status = 429,
                        body = """{"error":{"message":"quota"}}""",
                        retryAfterSeconds = 91,
                        accountSemantic = AccountErrorSemantic.QUOTA_EXHAUSTED,
                        resetAt = lastReset,
                        upstreamCode = 6004,
                        credentialScope = "account",
                        code = "quota_p",
                    )
                },
            )
            fail("应当抛出最后一个上游额度错误")
        } catch (error: GatewayError) {
            assertEquals(429, error.status)
            assertEquals("quota", error.message)
            assertEquals("quota_p", error.code)
            assertEquals(6004L, error.upstreamCode)
            assertEquals(lastReset, error.resetAt)
            assertEquals(91L, error.retryAfterSeconds)
            assertEquals("account", error.credentialScope)
            assertEquals(AccountErrorSemantic.QUOTA_EXHAUSTED, error.accountSemantic)
            val payload = error.payload(now).getValue("error").jsonObject
            assertEquals("account", payload.getValue("credential_scope").jsonPrimitive.content)
            assertNotNull(payload["reset_at_text"])
        }
    }
}
