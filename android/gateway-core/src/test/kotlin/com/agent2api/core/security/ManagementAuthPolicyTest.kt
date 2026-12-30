package com.agent2api.core.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ManagementAuthPolicy] 的穷举优先级测试（JUnit 4，无 Gradle）。
 *
 * 覆盖四组关注点：
 *  1. 路径分类器（管理路径 / 高危路径精确匹配 / 模型端点）与 env 解析；
 *  2. `panelAuthEnabled` + 管理路径分支：会话 > 模型端点 > 受限 Key > 开关 > 高危 > 放行；
 *  3. headless `panelGate` 分支与非管理路径回退分支；
 *  4. 拒绝结果的状态码、错误 `type`、`code`、文案与 body 字段顺序。
 */
class ManagementAuthPolicyTest {

    private fun mapManagementAuthInput(
        path: String,
        panelAuthEnabled: Boolean = false,
        panelGate: Boolean = false,
        panelSessionPresent: Boolean = false,
        localSession: Boolean = false,
        apiKeyPresent: Boolean = false,
        apiKeyValid: Boolean = false,
        restrictedKey: Boolean = false,
        allowApiKeyManagement: Boolean = false,
        activeKeysEmpty: Boolean = true,
        isModelEndpoint: Boolean = managementAuthIsModelEndpoint(path),
    ): ManagementAuthInput = ManagementAuthInput(
        path = path,
        panelAuthEnabled = panelAuthEnabled,
        panelGate = panelGate,
        panelSessionPresent = panelSessionPresent,
        localSession = localSession,
        apiKeyPresent = apiKeyPresent,
        apiKeyValid = apiKeyValid,
        restrictedKey = restrictedKey,
        allowApiKeyManagement = allowApiKeyManagement,
        activeKeysEmpty = activeKeysEmpty,
        isModelEndpoint = isModelEndpoint,
    )

    private fun assertForbidden(
        decision: ManagementAuthDecision,
        expectedCode: String,
        expectedMessage: String,
    ) {
        assertEquals(ManagementAuthDecisionKind.DENY_FORBIDDEN, decision.kind)
        assertFalse(decision.isAllowed)
        val deny = decision as ManagementAuthDecision.DenyForbidden
        assertEquals(MANAGEMENT_AUTH_STATUS_FORBIDDEN, deny.statusCode)
        assertEquals(MANAGEMENT_AUTH_ERROR_TYPE_INVALID_REQUEST, deny.errorType)
        assertEquals(expectedCode, deny.errorCode)
        assertEquals(expectedMessage, deny.message)
        val body = managementAuthResponseBody(decision)
        assertEquals(
            mapOf(
                "error" to linkedMapOf(
                    "message" to expectedMessage,
                    "type" to MANAGEMENT_AUTH_ERROR_TYPE_INVALID_REQUEST,
                    "code" to expectedCode,
                ),
            ),
            body,
        )
        // 上游 GatewayError::payload 的字段顺序：message -> type -> code。
        assertEquals(listOf("message", "type", "code"), body!!.getValue("error").keys.toList())
    }

    // ── 1. 路径分类器 ────────────────────────────────────────────────────

    @Test
    fun managementAuthClassifiesAnyApiOrAuthPrefix() {
        listOf(
            "/api/panel/status",
            "/api/models",
            "/api/",
            "/auth/login",
            "/auth/",
        ).forEach { assertTrue("expected management path: $it", managementAuthIsManagementPath(it)) }

        listOf(
            "/api",
            "/auth",
            "/health",
            "/v1/chat/completions",
            "/skills/x",
            "",
            "/apix/panel/status",
            "/API/panel/status",
        ).forEach { assertFalse("expected non-management path: $it", managementAuthIsManagementPath(it)) }
    }

    @Test
    fun managementAuthHighRiskMatchesSevenExactPaths() {
        listOf(
            "/api/panel/change-password",
            "/api/panel/change-username",
            "/api/panel/api-key-management",
            "/api/panel/oauth/settings",
            "/api/panel/oauth/bind-url",
            "/api/panel/ip-whitelist",
            "/api/panel/ip-blacklist",
        ).forEach { assertTrue("expected high risk: $it", managementAuthIsHighRiskManagementPath(it)) }
    }

    @Test
    fun managementAuthHighRiskMatchesWhitelistBlacklistSubpaths() {
        listOf(
            "/api/panel/ip-whitelist/1.2.3.4",
            "/api/panel/ip-blacklist/10.0.0.0/8",
            "/api/panel/ip-whitelist/",
        ).forEach { assertTrue("expected high risk subpath: $it", managementAuthIsHighRiskManagementPath(it)) }
    }

    @Test
    fun managementAuthHighRiskRejectsNearMisses() {
        listOf(
            // matches! 是精确比较：尾斜杠不算高危（与上游一致，虽易误读）。
            "/api/panel/change-password/",
            "/api/panel/change-password-x",
            "/api/panel/ip-whitelistx",
            "/api/panel/oauth/settings/extra",
            "/api/panel/change-username/",
            "/api/panel/api-key-management/",
            "/API/PANEL/change-password",
        ).forEach { assertFalse("expected NOT high risk: $it", managementAuthIsHighRiskManagementPath(it)) }
    }

    @Test
    fun managementAuthModelEndpointMatchesExactEndpoints() {
        listOf(
            "/api/models/test",
            "/api/model-access/models",
            "/api/assistant/chat",
            "/api/assistant/images/generations",
            "/api/assistant/images/edits",
        ).forEach { assertTrue("expected model endpoint: $it", managementAuthIsModelEndpoint(it)) }
    }

    @Test
    fun managementAuthModelEndpointMatchesSessionTitleSuffix() {
        assertTrue(managementAuthIsModelEndpoint("/api/assistant/sessions/abc123/title"))
        // 仅当 sessions/ 前缀成立且 tail 以 "/title" 结尾。
        assertFalse(managementAuthIsModelEndpoint("/api/assistant/sessions/title"))
        assertFalse(managementAuthIsModelEndpoint("/api/assistant/sessions/abc123/titles"))
        assertFalse(managementAuthIsModelEndpoint("/api/assistant/sessions/abc123/title/x"))
    }

    @Test
    fun managementAuthModelEndpointMatchesPrefixes() {
        listOf(
            "/api/web-search",
            "/api/web-search?q=x",
            "/api/web-searchfoo",
            "/skill/browser",
            "/mcp/server",
        ).forEach { assertTrue("expected model endpoint prefix: $it", managementAuthIsModelEndpoint(it)) }

        listOf(
            "/api/chat",
            "/skills/browser",
            "/mcp",
            "/api/models/test/extra",
            "/api/model-access",
        ).forEach { assertFalse("expected NOT model endpoint: $it", managementAuthIsModelEndpoint(it)) }
    }

    // ── 2. env 解析与生效开关 ───────────────────────────────────────────

    @Test
    fun managementAuthEnvOverrideRecognizesTruthyText() {
        listOf("1", "true", " TRUE ", "True", "\ttrue\n").forEach {
            assertEquals("raw=$it", true, managementAuthAllowApiKeyManagementEnvOverride(it))
        }
    }

    @Test
    fun managementAuthEnvOverrideRecognizesFalsyText() {
        listOf("0", "false", " FALSE ", "False", "\tfalse\n").forEach {
            assertEquals("raw=$it", false, managementAuthAllowApiKeyManagementEnvOverride(it))
        }
    }

    @Test
    fun managementAuthEnvOverrideReturnsNullForOtherValues() {
        // 未设置 / 空串 / 非白名单文本 = 未覆写，而不是「关」。
        listOf(null, "", "   ", "yes", "on", "2", "tru", "true1").forEach {
            assertNull("raw=$it", managementAuthAllowApiKeyManagementEnvOverride(it))
        }
    }

    @Test
    fun managementAuthEffectiveSwitchPrefersEnvOverride() {
        assertEquals(true, managementAuthEffectiveAllowApiKeyManagement(true, persisted = false))
        assertEquals(false, managementAuthEffectiveAllowApiKeyManagement(false, persisted = true))
    }

    @Test
    fun managementAuthEffectiveSwitchFallsBackToPersistedDefaultFalse() {
        assertEquals(true, managementAuthEffectiveAllowApiKeyManagement(null, persisted = true))
        assertEquals(false, managementAuthEffectiveAllowApiKeyManagement(null, persisted = false))
        assertEquals(
            MANAGEMENT_AUTH_DEFAULT_ALLOW_API_KEY_MANAGEMENT,
            managementAuthEffectiveAllowApiKeyManagement(null),
        )
        assertEquals(false, MANAGEMENT_AUTH_DEFAULT_ALLOW_API_KEY_MANAGEMENT)
    }

    // ── 3. panelAuthEnabled + 管理路径分支 ─────────────────────────────

    @Test
    fun managementAuthPanelSessionWinsOverRestrictedKeyAndHighRisk() {
        val decision = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/api/panel/ip-whitelist",
                panelAuthEnabled = true,
                panelSessionPresent = true,
                apiKeyPresent = true,
                apiKeyValid = true,
                restrictedKey = true,
                allowApiKeyManagement = false,
            ),
        )
        assertSame(ManagementAuthDecision.AllowSession, decision)
    }

    @Test
    fun managementAuthRestrictedKeyAllowedOnModelEndpointFirst() {
        // 模型端点判定先于受限/开关：受限 Key 在模型端点照常放行。
        val decision = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/api/assistant/chat",
                panelAuthEnabled = true,
                apiKeyPresent = true,
                apiKeyValid = true,
                restrictedKey = true,
                allowApiKeyManagement = false,
            ),
        )
        assertEquals(ManagementAuthDecision.AllowApiKey(restricted = true), decision)
    }

    @Test
    fun managementAuthRestrictedKeyDeniedOnNonModelManagementPath() {
        // 开关为 true 也不放行受限 Key：受限判定先于开关。
        val decision = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/api/panel/status",
                panelAuthEnabled = true,
                apiKeyPresent = true,
                apiKeyValid = true,
                restrictedKey = true,
                allowApiKeyManagement = true,
            ),
        )
        assertForbidden(
            decision,
            MANAGEMENT_AUTH_CODE_MANAGEMENT_ACCESS_DENIED,
            MANAGEMENT_AUTH_MESSAGE_MANAGEMENT_ACCESS_DENIED,
        )
    }

    @Test
    fun managementAuthRestrictedDenialPrecedesDisabledDenial() {
        val decision = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/api/panel/status",
                panelAuthEnabled = true,
                apiKeyPresent = true,
                apiKeyValid = true,
                restrictedKey = true,
                allowApiKeyManagement = false,
            ),
        )
        assertEquals(MANAGEMENT_AUTH_CODE_MANAGEMENT_ACCESS_DENIED, decision.errorCode)
    }

    @Test
    fun managementAuthUnrestrictedKeyDeniedWhenSwitchOff() {
        val decision = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/api/panel/status",
                panelAuthEnabled = true,
                apiKeyPresent = true,
                apiKeyValid = true,
                allowApiKeyManagement = false,
            ),
        )
        assertForbidden(
            decision,
            MANAGEMENT_AUTH_CODE_API_KEY_MANAGEMENT_DISABLED,
            MANAGEMENT_AUTH_MESSAGE_API_KEY_MANAGEMENT_DISABLED,
        )
    }

    @Test
    fun managementAuthUnrestrictedKeyDeniedOnHighRiskWhenSwitchOn() {
        val decision = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/api/panel/change-password",
                panelAuthEnabled = true,
                apiKeyPresent = true,
                apiKeyValid = true,
                allowApiKeyManagement = true,
            ),
        )
        assertForbidden(
            decision,
            MANAGEMENT_AUTH_CODE_ADMIN_SESSION_REQUIRED,
            MANAGEMENT_AUTH_MESSAGE_ADMIN_SESSION_REQUIRED,
        )
    }

    @Test
    fun managementAuthUnrestrictedKeyAllowedOnOrdinaryPanelPathWhenSwitchOn() {
        val decision = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/api/panel/status",
                panelAuthEnabled = true,
                apiKeyPresent = true,
                apiKeyValid = true,
                allowApiKeyManagement = true,
            ),
        )
        assertEquals(ManagementAuthDecision.AllowApiKey(restricted = false), decision)
    }

    @Test
    fun managementAuthHighRiskIsExactMatchSoTrailingSlashIsOrdinary() {
        // 上游 matches! 精确匹配：尾斜杠版本不触发 admin_session_required。
        val decision = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/api/panel/change-password/",
                panelAuthEnabled = true,
                apiKeyPresent = true,
                apiKeyValid = true,
                allowApiKeyManagement = true,
            ),
        )
        assertEquals(ManagementAuthDecision.AllowApiKey(restricted = false), decision)
    }

    @Test
    fun managementAuthLoginRequiredWhenNoSessionAndNoKey() {
        val decision = managementAuthEvaluate(
            mapManagementAuthInput(path = "/api/panel/status", panelAuthEnabled = true),
        )
        assertSame(ManagementAuthDecision.DenyLoginRequired, decision)
    }

    @Test
    fun managementAuthInvalidKeyStillGetsLoginRequired() {
        // 管理路径 + 管理员登录：无效 Key 不落到 unauthorized，而是先要求登录。
        val decision = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/api/panel/status",
                panelAuthEnabled = true,
                apiKeyPresent = true,
                apiKeyValid = false,
            ),
        )
        assertSame(ManagementAuthDecision.DenyLoginRequired, decision)
    }

    @Test
    fun managementAuthDisabledDenialPrecedesHighRiskForUnrestrictedKey() {
        // 开关关 + 高危路径：开关拒绝优先于高危拒绝。
        val decision = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/api/panel/ip-whitelist",
                panelAuthEnabled = true,
                apiKeyPresent = true,
                apiKeyValid = true,
                allowApiKeyManagement = false,
            ),
        )
        assertEquals(MANAGEMENT_AUTH_CODE_API_KEY_MANAGEMENT_DISABLED, decision.errorCode)
    }

    @Test
    fun managementAuthPanelAuthEnabledDoesNotGateNonManagementPaths() {
        val allowed = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/v1/chat/completions",
                panelAuthEnabled = true,
                apiKeyPresent = true,
                apiKeyValid = true,
                activeKeysEmpty = false,
            ),
        )
        assertEquals(ManagementAuthDecision.AllowApiKey(restricted = false), allowed)

        val anonymous = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/v1/chat/completions",
                panelAuthEnabled = true,
                activeKeysEmpty = true,
            ),
        )
        assertSame(ManagementAuthDecision.AllowAnonymous, anonymous)
    }

    @Test
    fun managementAuthExplicitModelEndpointOverrideIsHonored() {
        // 上游在函数内现算，纯层允许接线层显式覆盖。
        val decision = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/api/panel/status",
                panelAuthEnabled = true,
                apiKeyPresent = true,
                apiKeyValid = true,
                restrictedKey = true,
                allowApiKeyManagement = false,
                isModelEndpoint = true,
            ),
        )
        assertEquals(ManagementAuthDecision.AllowApiKey(restricted = true), decision)
    }

    // ── 4. headless panelGate 分支（未注册全拒闸门）──────────────────────

    @Test
    fun managementAuthGateLocalSessionAllowed() {
        val decision = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/api/panel/status",
                panelGate = true,
                localSession = true,
                apiKeyPresent = true,
                apiKeyValid = true,
                restrictedKey = true,
            ),
        )
        assertSame(ManagementAuthDecision.AllowSession, decision)
    }

    @Test
    fun managementAuthGateRestrictedKeyDeniedOnNonModelPath() {
        val decision = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/api/panel/status",
                panelGate = true,
                apiKeyPresent = true,
                apiKeyValid = true,
                restrictedKey = true,
                allowApiKeyManagement = true,
            ),
        )
        assertForbidden(
            decision,
            MANAGEMENT_AUTH_CODE_MANAGEMENT_ACCESS_DENIED,
            MANAGEMENT_AUTH_MESSAGE_MANAGEMENT_ACCESS_DENIED,
        )
    }

    @Test
    fun managementAuthGateUnrestrictedKeyIgnoresSwitchAndHighRisk() {
        // 上游此分支不看 allowApiKeyManagement / 高危路径：开关关 + 高危也放行。
        val decision = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/api/panel/change-password",
                panelGate = true,
                apiKeyPresent = true,
                apiKeyValid = true,
                allowApiKeyManagement = false,
            ),
        )
        assertEquals(ManagementAuthDecision.AllowApiKey(restricted = false), decision)
    }

    @Test
    fun managementAuthGateRestrictedKeyAllowedOnModelEndpoint() {
        val decision = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/api/assistant/chat",
                panelGate = true,
                apiKeyPresent = true,
                apiKeyValid = true,
                restrictedKey = true,
            ),
        )
        assertEquals(ManagementAuthDecision.AllowApiKey(restricted = true), decision)
    }

    @Test
    fun managementAuthGateRequiresLoginWhenNoCredentials() {
        val decision = managementAuthEvaluate(
            mapManagementAuthInput(path = "/api/panel/status", panelGate = true),
        )
        assertSame(ManagementAuthDecision.DenyLoginRequired, decision)
    }

    @Test
    fun managementAuthGateInvalidKeyRequiresLogin() {
        val decision = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/api/panel/status",
                panelGate = true,
                apiKeyPresent = true,
                apiKeyValid = false,
            ),
        )
        assertSame(ManagementAuthDecision.DenyLoginRequired, decision)
    }

    @Test
    fun managementAuthGateOnlyAppliesToManagementPaths() {
        val unauthorized = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/v1/chat/completions",
                panelGate = true,
                activeKeysEmpty = false,
            ),
        )
        assertSame(ManagementAuthDecision.DenyUnauthorized, unauthorized)

        val anonymous = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/v1/chat/completions",
                panelGate = true,
                activeKeysEmpty = true,
            ),
        )
        assertSame(ManagementAuthDecision.AllowAnonymous, anonymous)
    }

    // ── 5. 非管理路径回退分支 ──────────────────────────────────────────

    @Test
    fun managementAuthPanelSessionAllowedOnNonManagementPath() {
        val decision = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/v1/models",
                panelAuthEnabled = true,
                panelSessionPresent = true,
            ),
        )
        assertSame(ManagementAuthDecision.AllowSession, decision)
    }

    @Test
    fun managementAuthRestrictedKeyDeniedOnNonManagementNonModelPath() {
        val decision = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/v1/chat/completions",
                panelAuthEnabled = true,
                apiKeyPresent = true,
                apiKeyValid = true,
                restrictedKey = true,
                activeKeysEmpty = false,
            ),
        )
        assertForbidden(
            decision,
            MANAGEMENT_AUTH_CODE_MANAGEMENT_ACCESS_DENIED,
            MANAGEMENT_AUTH_MESSAGE_MANAGEMENT_ACCESS_DENIED,
        )
    }

    @Test
    fun managementAuthRestrictedKeyAllowedOnModelEndpointWithoutPanelAuth() {
        val decision = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/skill/browser",
                apiKeyPresent = true,
                apiKeyValid = true,
                restrictedKey = true,
                activeKeysEmpty = false,
            ),
        )
        assertEquals(ManagementAuthDecision.AllowApiKey(restricted = true), decision)
    }

    @Test
    fun managementAuthAnonymousAllowedEvenWithInvalidKeyWhenNoActiveKeys() {
        // 上游先判 active_keys 为空再判 key 是否有效：空账户下无效 Key 也匿名放行。
        val decision = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/v1/chat/completions",
                apiKeyPresent = true,
                apiKeyValid = false,
                activeKeysEmpty = true,
            ),
        )
        assertSame(ManagementAuthDecision.AllowAnonymous, decision)
    }

    @Test
    fun managementAuthUnauthorizedBodyMatchesUpstream() {
        val decision = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/v1/chat/completions",
                apiKeyPresent = true,
                apiKeyValid = false,
                activeKeysEmpty = false,
            ),
        )
        assertSame(ManagementAuthDecision.DenyUnauthorized, decision)
        assertEquals(MANAGEMENT_AUTH_STATUS_UNAUTHORIZED, decision.statusCode)
        assertEquals(MANAGEMENT_AUTH_ERROR_TYPE_INVALID_API_KEY, decision.errorType)
        assertEquals(MANAGEMENT_AUTH_MESSAGE_UNAUTHORIZED, decision.message)
        assertNull(decision.errorCode)
        assertEquals(
            mapOf(
                "error" to linkedMapOf(
                    "message" to "Unauthorized: invalid or missing API key",
                    "type" to "invalid_api_key",
                ),
            ),
            managementAuthResponseBody(decision),
        )
    }

    @Test
    fun managementAuthLoginRequiredBodyMatchesUpstream() {
        val decision = managementAuthEvaluate(
            mapManagementAuthInput(path = "/api/panel/status", panelAuthEnabled = true),
        )
        assertSame(ManagementAuthDecision.DenyLoginRequired, decision)
        assertEquals(MANAGEMENT_AUTH_STATUS_UNAUTHORIZED, decision.statusCode)
        assertEquals(MANAGEMENT_AUTH_ERROR_TYPE_PANEL_LOGIN_REQUIRED, decision.errorType)
        assertEquals(MANAGEMENT_AUTH_MESSAGE_PANEL_LOGIN_REQUIRED, decision.message)
        assertNull(decision.errorCode)
        assertEquals(
            mapOf(
                "error" to linkedMapOf(
                    "message" to "请先登录管理面板",
                    "type" to "panel_login_required",
                ),
            ),
            managementAuthResponseBody(decision),
        )
    }

    @Test
    fun managementAuthUnrestrictedValidKeyAllowed() {
        val decision = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/v1/models",
                apiKeyPresent = true,
                apiKeyValid = true,
                activeKeysEmpty = false,
            ),
        )
        assertEquals(ManagementAuthDecision.AllowApiKey(restricted = false), decision)
    }

    @Test
    fun managementAuthRestrictedFlagIgnoredForInvalidKey() {
        val unauthorized = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/v1/chat/completions",
                apiKeyValid = false,
                restrictedKey = true,
                activeKeysEmpty = false,
            ),
        )
        assertSame(ManagementAuthDecision.DenyUnauthorized, unauthorized)

        val anonymous = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/v1/chat/completions",
                apiKeyValid = false,
                restrictedKey = true,
                activeKeysEmpty = true,
            ),
        )
        assertSame(ManagementAuthDecision.AllowAnonymous, anonymous)
    }

    @Test
    fun managementAuthApiKeyPresentFlagDoesNotChangeDecision() {
        val absent = managementAuthEvaluate(
            mapManagementAuthInput(path = "/api/panel/status", panelAuthEnabled = true),
        )
        val presentButInvalid = managementAuthEvaluate(
            mapManagementAuthInput(
                path = "/api/panel/status",
                panelAuthEnabled = true,
                apiKeyPresent = true,
                apiKeyValid = false,
            ),
        )
        assertEquals(absent, presentButInvalid)
        assertSame(ManagementAuthDecision.DenyLoginRequired, absent)
    }

    @Test
    fun managementAuthAllowedDecisionsHaveNoStatusOrBody() {
        listOf(
            ManagementAuthDecision.AllowSession,
            ManagementAuthDecision.AllowApiKey(restricted = true),
            ManagementAuthDecision.AllowAnonymous,
        ).forEach { allowed ->
            assertTrue(allowed.isAllowed)
            assertNull(allowed.statusCode)
            assertNull(allowed.errorCode)
            assertNull(allowed.errorType)
            assertNull(allowed.message)
            assertNull(managementAuthErrorBody(allowed))
            assertNull(managementAuthResponseBody(allowed))
        }
    }

    @Test
    fun managementAuthEvaluationIsIdempotent() {
        val input = mapManagementAuthInput(
            path = "/api/panel/oauth/settings",
            panelAuthEnabled = true,
            apiKeyPresent = true,
            apiKeyValid = true,
            allowApiKeyManagement = true,
        )
        assertEquals(managementAuthEvaluate(input), managementAuthEvaluate(input))
        assertEquals(
            ManagementAuthDecision.DenyForbidden(
                MANAGEMENT_AUTH_CODE_ADMIN_SESSION_REQUIRED,
                MANAGEMENT_AUTH_MESSAGE_ADMIN_SESSION_REQUIRED,
            ),
            managementAuthEvaluate(input),
        )
    }

    @Test
    fun managementAuthDefaultAllowApiKeyManagementIsFalse() {
        val input = ManagementAuthInput(path = "/api/panel/status", panelAuthEnabled = true, apiKeyValid = true)
        assertFalse(input.allowApiKeyManagement)
        assertEquals(MANAGEMENT_AUTH_CODE_API_KEY_MANAGEMENT_DISABLED, managementAuthEvaluate(input).errorCode)
    }
}
