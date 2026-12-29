package com.agent2api.http

import com.agent2api.core.AccountErrorSemantics
import com.agent2api.core.GatewayError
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
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 显式 `accountSemantic` 从 UpstreamException/错误体进入 GatewayError 的接线测试。 */
class AccountSemanticPropagationTest {
    private val now = 1_700_000_000_000L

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
    fun explicitSemanticOnUpstreamExceptionReachesGatewayError() = runTest {
        val provider = FakeProvider().apply {
            classify = { status, _ -> UpstreamErrorClass.Fatal(status, message = "relogin needed") }
            failures[1] = UpstreamException(
                status = 401,
                body = """{"error":{"message":"relogin needed"}}""",
                accountSemantic = AccountErrorSemantic.REFRESH_UNCONFIRMED,
            )
        }
        val deps = testDeps(provider = provider, nowMs = now)
        try {
            GatewayPipeline(deps, ServerConfig()).forward(request(), resolved(), "a2a_test", now, AttemptTracker())
            fail("应当抛出 GatewayError")
        } catch (error: GatewayError) {
            assertEquals(401, error.status)
            assertEquals(AccountErrorSemantic.REFRESH_UNCONFIRMED, error.accountSemantic)
            assertTrue(AccountErrorSemantics.isRefreshUnconfirmed("openai", error))
            assertTrue(AccountErrorSemantics.isReloginRequired("openai", error))
            assertEquals(AccountErrorSemantic.REFRESH_UNCONFIRMED, AccountErrorSemantics.semanticForError("openai", error))
        }
    }

    @Test
    fun semanticInErrorBodyReachesGatewayError() = runTest {
        val provider = FakeProvider().apply {
            classify = { status, _ -> UpstreamErrorClass.Fatal(status, message = "restricted") }
            failures[1] = UpstreamException(
                status = 403,
                body = """{"error":{"message":"restricted","code":"vendor_403","account_semantic":"service_restricted"}}""",
            )
        }
        val deps = testDeps(provider = provider, nowMs = now)
        try {
            GatewayPipeline(deps, ServerConfig()).forward(request(), resolved(), "a2a_test", now, AttemptTracker())
            fail("应当抛出 GatewayError")
        } catch (error: GatewayError) {
            assertEquals(403, error.status)
            assertEquals(AccountErrorSemantic.SERVICE_RESTRICTED, error.accountSemantic)
            assertFalse(AccountErrorSemantics.isUsageNotice("openai", error.code))
            assertFalse(AccountErrorSemantics.errorProvesAuthAlive("openai", error))
        }
    }

    @Test
    fun explicitSemanticWinsOverErrorBody() = runTest {
        val provider = FakeProvider().apply {
            classify = { status, _ -> UpstreamErrorClass.Fatal(status, message = "custom") }
            failures[1] = UpstreamException(
                status = 403,
                body = """{"error":{"accountSemantic":"service_restricted"}}""",
                accountSemantic = AccountErrorSemantic.VERIFICATION_REQUIRED,
            )
        }
        val deps = testDeps(provider = provider, nowMs = now)
        try {
            GatewayPipeline(deps, ServerConfig()).forward(request(), resolved(), "a2a_test", now, AttemptTracker())
            fail("应当抛出 GatewayError")
        } catch (error: GatewayError) {
            assertEquals(AccountErrorSemantic.VERIFICATION_REQUIRED, error.accountSemantic)
            assertTrue(AccountErrorSemantics.errorProvesAuthAlive("openai", error))
        }
    }

    @Test
    fun ordinaryFatalErrorLeavesSemanticNullAndClassifiedPathUnchanged() = runTest {
        val store = FakeAccountStore(listOf(account(1, 0), account(2, 1)))
        val provider = FakeProvider().apply {
            classify = { status, _ -> UpstreamErrorClass.Fatal(status, message = "上游 500") }
            failures[1] = UpstreamException(500, """{"error":{"message":"boom"}}""")
        }
        val deps = testDeps(accounts = store, provider = provider, nowMs = now)
        try {
            GatewayPipeline(deps, ServerConfig()).forward(request(), resolved(), "a2a_test", now, AttemptTracker())
            fail("应当抛出 GatewayError")
        } catch (error: GatewayError) {
            assertEquals(500, error.status)
            assertNull(error.accountSemantic)
            assertEquals(listOf(1L), provider.calls.map { it.accountId })
        }
    }

    @Test
    fun passthroughForwarderAlsoCarriesExplicitSemantic() = runTest {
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
                        status = 403,
                        body = """{"error":{"message":"restricted"}}""",
                        accountSemantic = AccountErrorSemantic.SERVICE_RESTRICTED,
                    )
                },
            )
            fail("应当抛出 GatewayError")
        } catch (error: GatewayError) {
            assertEquals(403, error.status)
            assertEquals(AccountErrorSemantic.SERVICE_RESTRICTED, error.accountSemantic)
            assertFalse(AccountErrorSemantics.isUsageNotice("openai", "service_restricted"))
            assertFalse(AccountErrorSemantics.isRefreshUnconfirmed("openai", error))
        }
    }
}
