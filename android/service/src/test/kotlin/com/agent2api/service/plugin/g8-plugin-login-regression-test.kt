package com.agent2api.service.plugin

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * g8-plugin-login 回归测试：只覆盖本轮修复的宿主侧登录/会话缺陷，全部走公开入口，
 * 不依赖真实 WASM 插件或网络。
 */
class G8PluginLoginRegressionTest {

    private class FixedInvoker(private val reply: JsonElement) : PluginInvoker {
        override suspend fun invoke(providerId: String, method: String, params: JsonElement, accountId: Long): JsonElement = reply
    }

    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    @After
    fun cleanup() {
        PluginLoginHost.end("kiro")
        PluginLoginHost.end("g8p")
    }

    private fun begin(provider: String, flow: String) {
        PluginLoginHost.begin(
            PluginManagedLoginFlow(
                provider = provider,
                flow = flow,
                methodIndex = 0,
                interaction = "",
                expiresAt = System.currentTimeMillis() + 600_000,
            ),
        )
    }

    private fun status(url: String): Int {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            connection.requestMethod = "GET"
            return connection.responseCode
        } finally {
            connection.disconnect()
        }
    }

    private fun statusOrNull(url: String): Int? = try {
        status(url)
    } catch (error: IOException) {
        null
    }

    @Test
    fun `poll treats json null error hint and message as absent`() = runBlocking {
        val pending = PluginLoginFlow(FixedInvoker(json("""{"status":"pending","error":null,"hint":null}""")))
            .poll("g8p", "login-1")
        assertEquals(PluginLoginFlow.Poll.Pending(null), pending)

        val failed = PluginLoginFlow(FixedInvoker(json("""{"status":"failed","message":null}""")))
            .poll("g8p", "login-1")
        assertEquals(PluginLoginFlow.Poll.Failed("登录失败"), failed)

        val nullStatus = PluginLoginFlow(FixedInvoker(json("""{"status":null,"hint":"等待中"}""")))
            .poll("g8p", "login-1")
        assertEquals(PluginLoginFlow.Poll.Pending("等待中"), nullStatus)
    }

    @Test
    fun `start treats json null url flow and interval as absent`() = runBlocking {
        val started = PluginLoginFlow(
            FixedInvoker(json("""{"flow":null,"url":null,"instructions":null,"poll_interval_ms":null}""")),
        ).start("g8p")
        assertTrue(started.flow.startsWith("login-"))
        assertEquals("", started.url)
        assertEquals("", started.instructions)
        assertEquals(2_000L, started.pollIntervalMs)
    }

    @Test
    fun `sms login treats json null error and message as absent`() = runBlocking {
        val target = PluginSmsLogin.Target("g8p")
        val failed = PluginSmsLogin(FixedInvoker(json("""{"status":"failed","message":null}""")))
            .send(target, "13800138000", "86")
        assertEquals(PluginSmsLogin.Result.Failed("短信登录失败"), failed)

        val pending = PluginSmsLogin(FixedInvoker(json("""{"status":"pending","error":null}""")))
            .send(target, "13800138000", "86")
        assertTrue(pending is PluginSmsLogin.Result.Sent)

        val verify = PluginSmsLogin(FixedInvoker(json("""{"status":"pending","error":null}""")))
            .verify(target, "13800138000", "86", "123456")
        assertEquals(PluginSmsLogin.Result.Failed("插件没有返回登录结果"), verify)
    }

    @Test
    fun `external refresh rejects overflowing expires_in instead of wrapping`() {
        // 9223372036854776 * 1000 overflows Long; the old `now + it * 1000` produced a bogus
        // (negative / past) expiry that parse still accepted.
        val parsed = KiroExternalRefresh.parse(
            """{"access_token":"AT","expires_in":9223372036854776}""".toByteArray(),
            "old",
        )
        assertNotNull(parsed)
        assertNull(parsed!!.expiresAt)
    }

    @Test
    fun `malformed callback percent encoding does not kill the kiro listener`() {
        begin("kiro", "g8-flow-1")
        val lease = PluginLoginHost.openLoopback("kiro", KiroLogin.PORTAL_PROFILE, "g8-fence-1")
        val redirect = "http://localhost:${lease.port}"

        assertEquals(400, status("$redirect/signin/callback?state=%ZZ&login_option=google&code=CODE"))
        assertNull("malformed state must not be recorded", PluginLoginHost.arrivedLease("kiro"))

        // Listener must still be alive for the real callback after the malformed request.
        assertEquals(200, status("$redirect/signin/callback?state=${lease.oauthState}&login_option=google&code=CODE"))
        val arrived = PluginLoginHost.arrivedLease("kiro")
        assertNotNull(arrived)
        assertEquals(lease.leaseId, arrived!!.leaseId)
    }

    @Test
    fun `begin closes the previous loopback lease and drops its arrival`() {
        begin("kiro", "g8-flow-a")
        val stale = PluginLoginHost.openLoopback("kiro", KiroLogin.PORTAL_PROFILE, "g8-fence-a")
        val staleUrl = stale.callbackUrl

        begin("kiro", "g8-flow-b")
        assertNull("stale arrival must be cleared", PluginLoginHost.arrivedLease("kiro"))
        assertNull("stale loopback server must be closed", statusOrNull(staleUrl))
    }

    @Test
    fun `codearts callback listener survives more than five seconds of idle`() {
        val started = CodeArtsLogin.start(
            buildJsonObject {
                put("method", "browser")
                put("payload", buildJsonObject { })
            },
        )
        val flowId = (started["flow"] as kotlinx.serialization.json.JsonPrimitive).content
        val url = (started["url"] as kotlinx.serialization.json.JsonPrimitive).content
        val port = Regex("[?&]port=(\\d+)").find(url)?.groupValues?.get(1)?.toIntOrNull()
        assertNotNull("authorize url must carry the loopback port", port)
        try {
            // The listener used to set accept soTimeout=5000 and break on SocketTimeoutException,
            // closing the loopback socket after 5s of silence.
            Thread.sleep(6_500)
            val code = status("http://127.0.0.1:$port/oauth/callback?code=G8CODE")
            assertEquals(200, code)
        } finally {
            CodeArtsLogin.cancel(buildJsonObject { put("flow", flowId) })
        }
    }
}
