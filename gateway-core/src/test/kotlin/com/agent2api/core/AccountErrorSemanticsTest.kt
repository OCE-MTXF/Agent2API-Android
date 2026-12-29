package com.agent2api.core

import com.agent2api.provider.AccountErrorSemantic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 源 `core/account_error_semantics.rs` 的纯 Kotlin 对照测试。 */
class AccountErrorSemanticsTest {

    @Test
    fun parsesStrictClosedWhitelistOnly() {
        for (raw in listOf(
            "relogin_required",
            "refresh_unconfirmed",
            "verification_required",
            "service_restricted",
            "account_ineligible",
            "quota_exhausted",
            "no_usage_retry",
        )) {
            val parsed = AccountErrorSemantics.parse(raw)
            assertEquals(raw, parsed?.wireName)
            assertEquals(raw, AccountErrorSemantic.parse(raw)?.wireName)
        }
        assertEquals(7, AccountErrorSemantic.values().size)
        for (invalid in listOf(
            "",
            "RELOGIN_REQUIRED",
            " relogin_required",
            "relogin_required ",
            "unknown_semantic",
            "refresh_token_expired",
        )) {
            assertNull("不应接受: $invalid", AccountErrorSemantics.parse(invalid))
        }
    }

    @Test
    fun enumImplicationPropertiesMatchUpstream() {
        val relogin = AccountErrorSemantic.values().filter { it.impliesRelogin }.map { it.wireName }.toSet()
        assertEquals(setOf("relogin_required", "refresh_unconfirmed"), relogin)
        val noUsageRetry = AccountErrorSemantic.values().filter { it.impliesNoUsageRetry }.map { it.wireName }.toSet()
        assertEquals(
            setOf(
                "relogin_required",
                "refresh_unconfirmed",
                "verification_required",
                "service_restricted",
                "account_ineligible",
                "no_usage_retry",
            ),
            noUsageRetry,
        )
    }

    @Test
    fun explicitErrorSemanticOverridesCodeMapping() {
        val err = GatewayError(
            status = 409,
            message = "custom",
            code = "accio_quota",
            accountSemantic = AccountErrorSemantic.REFRESH_UNCONFIRMED,
        )
        assertTrue(AccountErrorSemantics.isRefreshUnconfirmed("accio", err))
        assertTrue(AccountErrorSemantics.isReloginRequired("accio", err))

        val overrideLegacy = GatewayError(
            status = 403,
            message = "custom",
            code = "antigravity_verification_required",
            accountSemantic = AccountErrorSemantic.SERVICE_RESTRICTED,
        )
        assertEquals(
            AccountErrorSemantic.SERVICE_RESTRICTED,
            AccountErrorSemantics.semanticForError("antigravity", overrideLegacy),
        )
        assertFalse(AccountErrorSemantics.errorProvesAuthAlive("antigravity", overrideLegacy))
    }

    @Test
    fun standardAndLegacySemanticsPreserveContract() {
        assertEquals(
            AccountErrorSemantic.REFRESH_UNCONFIRMED,
            AccountErrorSemantics.semanticForCode(null, "refresh_unconfirmed"),
        )
        assertTrue(AccountErrorSemantics.isRefreshUnconfirmedCode(null, "refresh_unconfirmed"))
        assertTrue(AccountErrorSemantics.isNoUsageRetry(null, "refresh_unconfirmed"))
        assertTrue(AccountErrorSemantics.isNoUsageRetry(null, "relogin_required"))
        assertTrue(AccountErrorSemantics.isNoUsageRetry(null, "refresh_token_expired"))
        assertTrue(AccountErrorSemantics.isNoUsageRetry("workbuddy", "refresh_token_expired"))
        assertTrue(AccountErrorSemantics.isNoUsageRetry(null, "qoder_auth_expired"))
        assertTrue(AccountErrorSemantics.isNoUsageRetry(null, "trae_session_expired"))
        assertTrue(AccountErrorSemantics.isNoUsageRetry(null, "cline_refresh_locked"))
        assertTrue(AccountErrorSemantics.isNoUsageRetry(null, "accio_auth"))
        assertTrue(AccountErrorSemantics.isNoUsageRetry(null, "plugin_busy"))
        assertFalse(AccountErrorSemantics.isNoUsageRetry(null, "quota_exhausted"))
        assertFalse(AccountErrorSemantics.isNoUsageRetry(null, "accio_quota"))
        assertFalse(AccountErrorSemantics.isNoUsageRetry("workbuddy", "workbuddy_upstream"))

        assertTrue(AccountErrorSemantics.isUsageNotice(null, "account_ineligible"))
        assertTrue(AccountErrorSemantics.isUsageNotice(null, "antigravity_eligibility"))
        assertTrue(AccountErrorSemantics.isUsageNotice(null, "antigravity_scope_relogin"))
        assertTrue(AccountErrorSemantics.isUsageNotice(null, "usage_unavailable"))
        assertFalse(AccountErrorSemantics.isUsageNotice(null, "quota_exhausted"))
        assertFalse(AccountErrorSemantics.isUsageNotice(null, "   "))

        val verify403 = GatewayError(403, "verify", code = "verification_required")
        val verify401 = GatewayError(401, "verify", code = "verification_required")
        val restricted403 = GatewayError(403, "restricted", code = "service_restricted")
        val quota429 = GatewayError(429, "quota", code = "quota_exhausted")
        assertTrue(AccountErrorSemantics.errorProvesAuthAlive(null, verify403))
        assertFalse(AccountErrorSemantics.errorProvesAuthAlive(null, verify401))
        assertFalse(AccountErrorSemantics.errorProvesAuthAlive(null, restricted403))
        assertFalse(AccountErrorSemantics.isReloginRequired(null, quota429))

        val usageUnavailable403 = GatewayError(403, "usage", code = "usage_unavailable")
        assertTrue(AccountErrorSemantics.errorProvesAuthAlive(null, usageUnavailable403))
        val explicitOn403 = GatewayError(
            403,
            "usage",
            code = "usage_unavailable",
            accountSemantic = AccountErrorSemantic.SERVICE_RESTRICTED,
        )
        assertFalse(AccountErrorSemantics.errorProvesAuthAlive(null, explicitOn403))
    }

    @Test
    fun declaredLookupSitsBetweenStandardAndLegacy() {
        val declared: DeclaredSemanticLookup = { provider, code ->
            if (provider == "custom" && code == "vendor_x") AccountErrorSemantic.REFRESH_UNCONFIRMED else null
        }
        assertEquals(
            AccountErrorSemantic.REFRESH_UNCONFIRMED,
            AccountErrorSemantics.semanticForCode(" custom ", " vendor_x ", declared),
        )
        assertNull(AccountErrorSemantics.semanticForCode(null, "vendor_x", declared))
        assertNull(AccountErrorSemantics.semanticForCode("custom", "vendor_x"))

        // Standard code wins over a plugin declaration.
        val conflicting: DeclaredSemanticLookup = { _, _ -> AccountErrorSemantic.QUOTA_EXHAUSTED }
        assertEquals(
            AccountErrorSemantic.REFRESH_UNCONFIRMED,
            AccountErrorSemantics.semanticForCode("custom", "refresh_unconfirmed", conflicting),
        )
        // Declaration returning null falls through to the legacy table.
        val nullDeclared: DeclaredSemanticLookup = { _, _ -> null }
        assertEquals(
            AccountErrorSemantic.RELOGIN_REQUIRED,
            AccountErrorSemantics.semanticForCode("custom", "qoder_auth_expired", nullDeclared),
        )
    }

    @Test
    fun codeLookupTrimsButEmptyAndUnknownStayNone() {
        assertNull(AccountErrorSemantics.semanticForCode(null, null))
        assertNull(AccountErrorSemantics.semanticForCode(null, ""))
        assertNull(AccountErrorSemantics.semanticForCode("  ", "  "))
        assertNull(AccountErrorSemantics.semanticForCode(null, "not_a_known_code"))
        assertEquals(
            AccountErrorSemantic.RELOGIN_REQUIRED,
            AccountErrorSemantics.semanticForCode(null, "  refresh_token_expired  "),
        )
        assertNull(AccountErrorSemantics.legacySemanticForCode("not_a_known_code"))
    }

    @Test
    fun warmupSkipLabelsMatchUpstream() {
        assertEquals(
            "账号待完成官方验证，自动跳过",
            AccountErrorSemantics.warmupSkipLabel(null, "antigravity_verification_required"),
        )
        assertEquals(
            "账号不符合官方使用资格，自动跳过",
            AccountErrorSemantics.warmupSkipLabel(null, "antigravity_eligibility"),
        )
        assertEquals(
            "账号已被官方限制服务，自动跳过",
            AccountErrorSemantics.warmupSkipLabel(null, "antigravity_service_restricted"),
        )
        assertEquals(
            "账号凭证或授权异常，自动跳过",
            AccountErrorSemantics.warmupSkipLabel(null, "qoder_refresh_unconfirmed"),
        )
        assertEquals(
            "账号凭证或授权异常，自动跳过",
            AccountErrorSemantics.warmupSkipLabel("workbuddy", "refresh_token_expired"),
        )
        assertEquals(
            "账号凭证或授权异常，自动跳过",
            AccountErrorSemantics.warmupSkipLabel(null, "relogin_required"),
        )
        assertEquals(
            "账号凭证或授权异常，自动跳过",
            AccountErrorSemantics.warmupSkipLabel(null, "credential_refresh_unavailable"),
        )
        assertEquals(
            "账号凭证或授权异常，自动跳过",
            AccountErrorSemantics.warmupSkipLabel(null, "account_origin_authorization_required"),
        )
        assertNull(AccountErrorSemantics.warmupSkipLabel(null, "quota_exhausted"))
        assertNull(AccountErrorSemantics.warmupSkipLabel(null, "usage_unavailable"))
        assertNull(AccountErrorSemantics.warmupSkipLabel(null, null))
        assertNull(AccountErrorSemantics.warmupSkipLabel(null, "   "))
    }

    @Test
    fun fromErrorBodyReadsExplicitCamelAndSnakeAliasesOnly() {
        assertEquals(
            AccountErrorSemantic.REFRESH_UNCONFIRMED,
            AccountErrorSemantics.fromErrorBody("""{"error":{"accountSemantic":"refresh_unconfirmed"}}"""),
        )
        assertEquals(
            AccountErrorSemantic.SERVICE_RESTRICTED,
            AccountErrorSemantics.fromErrorBody("""{"error":{"account_semantic":"service_restricted"}}"""),
        )
        assertEquals(
            AccountErrorSemantic.VERIFICATION_REQUIRED,
            AccountErrorSemantics.fromErrorBody("""{"account_semantic":"verification_required"}"""),
        )
        assertEquals(
            AccountErrorSemantic.ACCOUNT_INELIGIBLE,
            AccountErrorSemantics.fromErrorBody("""{"error":{"code":"x"},"accountSemantic":"account_ineligible"}"""),
        )
        assertNull(AccountErrorSemantics.fromErrorBody(null))
        assertNull(AccountErrorSemantics.fromErrorBody(""))
        assertNull(AccountErrorSemantics.fromErrorBody("not json"))
        assertNull(AccountErrorSemantics.fromErrorBody("[]"))
        assertNull(AccountErrorSemantics.fromErrorBody("""{"error":{"accountSemantic":"bogus"}}"""))
        assertNull(AccountErrorSemantics.fromErrorBody("""{"error":{"accountSemantic":"REFRESH_UNCONFIRMED"}}"""))
        assertNull(AccountErrorSemantics.fromErrorBody("""{"error":{"account_semantic":7}}"""))
        assertNull(AccountErrorSemantics.fromErrorBody("""{"error":{"accountSemantic":null}}"""))
        assertNull(AccountErrorSemantics.fromErrorBody("""{"error":{"accountSemantic":"refresh_token_expired"}}"""))
    }

    @Test
    fun gatewayErrorKeepsSemanticInternalAndOutOfClientPayload() {
        val err = GatewayError(
            status = 403,
            message = "restricted",
            code = "service_restricted",
            accountSemantic = AccountErrorSemantic.SERVICE_RESTRICTED,
        )
        val payload = err.payload(1_700_000_000_000)
        assertEquals(AccountErrorSemantic.SERVICE_RESTRICTED, err.accountSemantic)
        assertFalse(payload.toString().contains("accountSemantic"))
        assertFalse(payload.toString().contains("account_semantic"))
        assertEquals(
            AccountErrorSemantic.SERVICE_RESTRICTED,
            AccountErrorSemantics.semanticForError(null, err),
        )
        assertFalse(AccountErrorSemantics.isUsageNotice("openai", "service_restricted"))
        assertFalse(AccountErrorSemantics.isUsageNotice("openai", "service_restricted") { _, _ -> null })
    }
}
