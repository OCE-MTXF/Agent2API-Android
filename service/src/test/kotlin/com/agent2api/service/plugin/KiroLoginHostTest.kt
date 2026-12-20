package com.agent2api.service.plugin

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Kiro 两阶段登录在宿主侧的上线：租约、授权步骤发布、回调取证、兑换预检。 */
class KiroLoginHostTest {

    @After
    fun cleanup() {
        PluginLoginHost.end("kiro")
    }

    private fun begin() = PluginLoginHost.begin(
        PluginManagedLoginFlow(
            provider = "kiro",
            flow = "kiro-portal",
            methodIndex = 0,
            interaction = "",
            expiresAt = System.currentTimeMillis() + 600_000,
        ),
    )

    private fun get(url: String): Int {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 5_000
        connection.readTimeout = 5_000
        return try {
            connection.responseCode
        } finally {
            connection.disconnect()
        }
    }

    @Test
    fun portalCallbackYieldsCodeProofAndPreparesExchange() {
        val state = "state-kiro-1"
        begin()
        val lease = PluginLoginHost.openLoopback("kiro", "kiro.portal.v1", state)
        assertEquals(KiroLogin.Phase.PORTAL, lease.phase)
        assertTrue(lease.callbacks.contains("http://localhost:${lease.port}/signin/callback"))
        assertTrue(lease.callbacks.contains("http://localhost:${lease.port}/oauth/callback"))

        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        val challenge = KiroLogin.s256(verifier)
        val redirect = "http://localhost:${lease.port}"
        val link = "https://app.kiro.dev/signin?state=$state" +
            "&redirect_uri=${URLEncoder.encode(redirect, "UTF-8")}" +
            "&code_challenge=$challenge&code_challenge_method=S256&redirect_from=KiroIDE"
        PluginLoginHost.publishStep(
            "kiro",
            buildJsonObject {
                putJsonObject("browser") {
                    put("url", link)
                    put("leaseId", lease.leaseId)
                }
            },
        )

        assertEquals(200, get("$redirect/signin/callback?state=$state&login_option=google&code=CODE"))
        val arrived = PluginLoginHost.awaitCallback("kiro", lease.leaseId, 5_000)
        assertTrue(arrived!!.startsWith("$redirect/signin/callback?state=$state"))

        val proof = PluginLoginHost.evidence(PluginLoginHost.arrivedLease("kiro")!!)
        assertEquals(KiroLogin.Outcome.SOCIAL, proof.outcome)
        assertEquals("CODE", proof.code)
        assertEquals(challenge, proof.challenge)

        val prepared = KiroLogin.prepare(
            """{"code":"CODE","code_verifier":"$verifier","redirect_uri":"$redirect"}""",
            proof,
            lease.expiresAt,
        )
        assertEquals("CODE", prepared.code)
        assertEquals(KiroLogin.SOCIAL_TOKEN_ENDPOINT, prepared.endpoint)
    }

    @Test
    fun callbackOnOtherPathIsRejected() {
        val state = "state-kiro-2"
        begin()
        val lease = PluginLoginHost.openLoopback("kiro", "kiro.portal.v1", state)
        assertEquals(400, get("http://localhost:${lease.port}/admin?state=$state&code=CODE"))
        // 还在等：端口过期或租约被关闭前都没有收到回调。
        PluginLoginHost.closeLoopback(lease.leaseId)
        org.junit.Assert.assertNull(PluginLoginHost.arrivedLease("kiro"))
    }

    @Test
    fun awsFlowKeepsBuilderIdChoice() {
        begin()
        val lease = PluginLoginHost.openLoopback("kiro", "kiro.aws.v1", "state-aws", choice = "builderid")
        assertEquals(KiroLogin.Phase.AWS, lease.phase)
        assertEquals("builderid", lease.awsProvider)
        assertTrue(lease.callbacks.contains("http://127.0.0.1:${lease.port}/oauth/callback"))
    }
}
