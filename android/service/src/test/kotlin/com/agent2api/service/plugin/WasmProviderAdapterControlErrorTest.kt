package com.agent2api.service.plugin

import com.agent2api.provider.AccountErrorSemantic
import com.agent2api.provider.UpstreamErrorClass
import dev.agent2api.provider.wasm.WireError
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `provider_http:` 控制错误进入 UpstreamException / GatewayError 分类的接线测试。 */
class WasmProviderAdapterControlErrorTest {
    private val now = 1_700_000_000_000L
    private val resetAt = now + 125_000L

    private fun errorObject(body: String): JsonObject =
        Json.parseToJsonElement(body).jsonObject.getValue("error").jsonObject

    @Test
    fun validControlMetadataWinsOverWireFieldsAndSurvivesClassification() {
        val wire = WireError(
            message = "额度耗尽",
            code = """provider_http:{"status":429,"code":"vendor_quota","upstream_code":6004,"reset_at":$resetAt,"credential_scope":"oauth","account_semantic":"quota_exhausted","retry_after_secs":999}""",
            status = 503,
            upstreamCode = 777,
            resetAt = now + 999_000,
            credentialScope = "local",
            accountSemantic = AccountErrorSemantic.REFRESH_UNCONFIRMED,
        )

        val upstream = pluginCallToUpstream(wire, now)

        assertEquals(429, upstream.status)
        assertEquals("vendor_quota", upstream.code)
        assertEquals(6004L, upstream.upstreamCode)
        assertEquals(resetAt, upstream.resetAt)
        assertEquals(125L, upstream.retryAfterSeconds)
        assertEquals("oauth", upstream.credentialScope)
        assertEquals(AccountErrorSemantic.QUOTA_EXHAUSTED, upstream.accountSemantic)

        val error = errorObject(upstream.body)
        assertEquals("额度耗尽", error.getValue("message").jsonPrimitive.content)
        assertEquals("vendor_quota", error.getValue("code").jsonPrimitive.content)
        assertEquals(6004L, error.getValue("upstream_code").jsonPrimitive.long)
        assertEquals(resetAt, error.getValue("reset_at").jsonPrimitive.long)
        assertEquals("oauth", error.getValue("credential_scope").jsonPrimitive.content)
        assertEquals("quota_exhausted", error.getValue("account_semantic").jsonPrimitive.content)
        assertEquals(125L, error.getValue("retry_after_secs").jsonPrimitive.long)
        assertFalse(error.containsKey("accountSemantic"))

        val classified = classifyWasmProviderError(upstream.status, upstream.body) as UpstreamErrorClass.QuotaLimited
        assertEquals(429, classified.status)
        assertEquals(resetAt, classified.resetAt)
        assertEquals(125L, classified.retryAfterSeconds)
        assertEquals(6004L, classified.upstreamCode)
        assertEquals("额度耗尽", classified.message)
    }

    @Test
    fun minimalControlPayloadDoesNotInheritRawWireFields() {
        val wire = WireError(
            message = "limited",
            code = """provider_http:{"status":429}""",
            status = 503,
            upstreamCode = 6004,
            resetAt = now + 5_000,
            credentialScope = "oauth",
            accountSemantic = AccountErrorSemantic.QUOTA_EXHAUSTED,
        )

        val upstream = pluginCallToUpstream(wire, now)

        assertEquals(429, upstream.status)
        assertNull(upstream.code)
        assertNull(upstream.upstreamCode)
        assertNull(upstream.resetAt)
        assertNull(upstream.retryAfterSeconds)
        assertNull(upstream.credentialScope)
        assertNull(upstream.accountSemantic)
        val error = errorObject(upstream.body)
        assertEquals(setOf("message"), error.keys)
        val classified = classifyWasmProviderError(upstream.status, upstream.body) as UpstreamErrorClass.QuotaLimited
        assertNull(classified.resetAt)
        assertNull(classified.retryAfterSeconds)
        assertNull(classified.upstreamCode)
    }

    @Test
    fun invalidControlFieldsAreDroppedInsteadOfFallingBackToRawFields() {
        val wire = WireError(
            message = "limited",
            code = """provider_http:{"status":429,"credential_scope":"not-a-scope","account_semantic":"bogus","reset_at":9007199254740991}""",
            resetAt = now + 5_000,
            credentialScope = "oauth",
            accountSemantic = AccountErrorSemantic.QUOTA_EXHAUSTED,
        )

        val upstream = pluginCallToUpstream(wire, now)

        assertEquals(429, upstream.status)
        assertNull(upstream.resetAt)
        assertNull(upstream.retryAfterSeconds)
        assertNull(upstream.credentialScope)
        assertNull(upstream.accountSemantic)
        assertFalse(errorObject(upstream.body).containsKey("reset_at"))
    }

    @Test
    fun snakeAliasesAndRetrySecondsFeedQuotaClassificationForNon429Status() {
        val wire = WireError(
            message = "region blocked",
            code = """provider_http:{"status":403,"code":"region_blocked","upstream_code":6004,"credential_scope":"provider","account_semantic":"quota_exhausted","retry_after_secs":42}""",
        )

        val upstream = pluginCallToUpstream(wire, now)

        assertEquals(403, upstream.status)
        assertEquals("region_blocked", upstream.code)
        assertEquals(6004L, upstream.upstreamCode)
        assertNull(upstream.resetAt)
        assertEquals(42L, upstream.retryAfterSeconds)
        assertEquals("provider", upstream.credentialScope)
        assertEquals(AccountErrorSemantic.QUOTA_EXHAUSTED, upstream.accountSemantic)
        val classified = classifyWasmProviderError(upstream.status, upstream.body) as UpstreamErrorClass.QuotaLimited
        assertEquals(403, classified.status)
        assertEquals(42L, classified.retryAfterSeconds)
        assertEquals(6004L, classified.upstreamCode)
    }

    @Test
    fun malformedControlFallsBackToGeneric502WithoutLeakingRawFields() {
        val wire = WireError(
            message = "bad control",
            code = "provider_http:{not-json",
            status = 503,
            upstreamCode = 6004,
            resetAt = now + 5_000,
            credentialScope = "oauth",
            accountSemantic = AccountErrorSemantic.SERVICE_RESTRICTED,
        )

        val upstream = pluginCallToUpstream(wire, now)

        assertEquals(502, upstream.status)
        assertNull(upstream.code)
        assertNull(upstream.upstreamCode)
        assertNull(upstream.resetAt)
        assertNull(upstream.retryAfterSeconds)
        assertNull(upstream.credentialScope)
        assertNull(upstream.accountSemantic)
        assertEquals(setOf("message"), errorObject(upstream.body).keys)
        val classified = classifyWasmProviderError(upstream.status, upstream.body) as UpstreamErrorClass.Fatal
        assertEquals(502, classified.status)
        assertEquals("bad control", classified.message)
        assertNull(classified.upstreamCode)
    }

    @Test
    fun legacyWireErrorKeepsCompatibilityAndSanitizesOversizedReset() {
        val wire = WireError(
            message = "legacy",
            code = "unsupported",
            resetAt = Long.MAX_VALUE,
            credentialScope = "oauth",
            accountSemantic = AccountErrorSemantic.VERIFICATION_REQUIRED,
        )

        val upstream = pluginCallToUpstream(wire, now)

        assertEquals(501, upstream.status)
        assertEquals("unsupported", upstream.code)
        assertNull(upstream.upstreamCode)
        assertNull(upstream.resetAt)
        assertNull(upstream.retryAfterSeconds)
        assertNull(upstream.credentialScope)
        assertEquals(AccountErrorSemantic.VERIFICATION_REQUIRED, upstream.accountSemantic)
        val error = errorObject(upstream.body)
        assertFalse(error.containsKey("reset_at"))
        assertFalse(error.containsKey("credential_scope"))
        assertFalse(error.containsKey("upstream_code"))
        assertEquals("verification_required", error.getValue("account_semantic").jsonPrimitive.content)
        val classified = classifyWasmProviderError(upstream.status, upstream.body) as UpstreamErrorClass.Fatal
        assertEquals(501, classified.status)
        assertTrue(classified.message == "legacy")
    }
}
