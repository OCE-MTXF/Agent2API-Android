package com.agent2api.core

import com.agent2api.core.BootstrapConfig.ApiKeyUpdate
import com.agent2api.core.BootstrapConfig.BootstrapSectionResponse
import com.agent2api.core.BootstrapConfig.ClientConfigState
import com.agent2api.core.BootstrapConfig.ConfigBody
import com.agent2api.core.BootstrapConfig.ConfigPatch
import com.agent2api.core.BootstrapConfig.ConfigPostEvaluation
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BootstrapConfigTest {

    // ---------------- helpers ----------------

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

    private fun applyOf(text: String): ConfigPatch = when (val result = BootstrapConfig.evaluateConfigPost(text)) {
        is ConfigPostEvaluation.Applied -> result.patch
        is ConfigPostEvaluation.Rejected ->
            throw AssertionError("expected Applied, got Rejected(status=${result.status}, error=${result.error}, applied=${result.applied})")
    }

    private fun rejectOf(text: String): ConfigPostEvaluation.Rejected {
        val result = BootstrapConfig.evaluateConfigPost(text)
        if (result is ConfigPostEvaluation.Rejected) return result
        throw AssertionError("expected Rejected, got $result")
    }

    private fun bodyOf(text: String?): ConfigBody = BootstrapConfig.parseConfigBody(text)

    // ---------------- service tier normalize (core/service_tier.rs) ----------------

    @Test
    fun normalizePriorityAliases() {
        assertEquals("priority", BootstrapConfig.normalizeServiceTier("fast"))
        assertEquals("priority", BootstrapConfig.normalizeServiceTier("priority"))
        assertEquals("priority", BootstrapConfig.normalizeServiceTier(" FAST "))
    }

    @Test
    fun normalizeUltrafastAliases() {
        assertEquals("ultrafast", BootstrapConfig.normalizeServiceTier("ultrafast"))
        assertEquals("ultrafast", BootstrapConfig.normalizeServiceTier("ultra_fast"))
        assertEquals("ultrafast", BootstrapConfig.normalizeServiceTier("ultra-fast"))
        assertEquals("ultrafast", BootstrapConfig.normalizeServiceTier(" ULTRA_FAST "))
    }

    @Test
    fun normalizeDefaultAliases() {
        assertEquals("default", BootstrapConfig.normalizeServiceTier("standard"))
        assertEquals("default", BootstrapConfig.normalizeServiceTier("default"))
        assertEquals("default", BootstrapConfig.normalizeServiceTier("  DEFAULT  "))
    }

    @Test
    fun normalizeKeepsFlex() {
        assertEquals("flex", BootstrapConfig.normalizeServiceTier("flex"))
        assertEquals("flex", BootstrapConfig.normalizeServiceTier("FLEX"))
    }

    @Test
    fun normalizeUnknownOrBlankIsNull() {
        assertNull(BootstrapConfig.normalizeServiceTier(""))
        assertNull(BootstrapConfig.normalizeServiceTier("   "))
        assertNull(BootstrapConfig.normalizeServiceTier("turbo"))
        assertNull(BootstrapConfig.normalizeServiceTier("defaultx"))
    }

    @Test
    fun normalizeLowercasesAsciiOnly() {
        // Fullwidth letters are not ASCII; upstream uses to_ascii_lowercase and must not match them.
        assertNull(BootstrapConfig.normalizeServiceTier("ＤＥＦＡＵＬＴ"))
        assertNull(BootstrapConfig.normalizeServiceTier("FAST\u0130"))
    }

    // ---------------- api key mask (core/api_keys.rs) ----------------

    @Test
    fun maskUsesHeadSixAndTailFour() {
        assertEquals("sk-123...cdef", BootstrapConfig.maskApiKey("sk-1234567890abcdef"))
    }

    @Test
    fun maskShortKeysOverlap() {
        assertEquals("abc...abc", BootstrapConfig.maskApiKey("abc"))
        assertEquals("wxyz...wxyz", BootstrapConfig.maskApiKey("wxyz"))
    }

    @Test
    fun maskExactlySixCharsOverlapsTail() {
        assertEquals("abcdef...cdef", BootstrapConfig.maskApiKey("abcdef"))
    }

    @Test
    fun maskEmptyIsThreeDots() {
        assertEquals("...", BootstrapConfig.maskApiKey(""))
    }

    @Test
    fun maskWhitespaceIsPreserved() {
        assertEquals("   ...   ", BootstrapConfig.maskApiKey("   "))
    }

    @Test
    fun maskCountsUnicodeCodePoints() {
        val eight = "\uD83D\uDE00".repeat(8)
        assertEquals("\uD83D\uDE00".repeat(6) + "..." + "\uD83D\uDE00".repeat(4), BootstrapConfig.maskApiKey(eight))
        val two = "\uD83D\uDE00".repeat(2)
        assertEquals(two + "..." + two, BootstrapConfig.maskApiKey(two))
    }

    // ---------------- stored key mask (store/runtime helpers) ----------------

    @Test
    fun maskStoredApiKeyNullAndEmpty() {
        assertNull(BootstrapConfig.maskStoredApiKey(null))
        assertNull(BootstrapConfig.maskStoredApiKey(""))
    }

    @Test
    fun maskStoredApiKeyTrimsBeforeMasking() {
        assertEquals("sk-abc...efgh", BootstrapConfig.maskStoredApiKey("  sk-abcdefgh  "))
    }

    @Test
    fun maskStoredWhitespaceOnlyStillMasks() {
        // stored is non-empty so upstream still masks it; trim makes the plaintext empty,
        // and mask("") is "..." (head and tail are both empty).
        assertEquals("...", BootstrapConfig.maskStoredApiKey("   "))
    }

    @Test
    fun maskStoredWithoutDecryptMasksCiphertext() {
        assertEquals("enc1:c...pher", BootstrapConfig.maskStoredApiKey("enc1:cipher"))
    }

    @Test
    fun maskStoredWithDecryptUsesPlaintext() {
        assertEquals(
            "abcdef...ghij",
            BootstrapConfig.maskStoredApiKey("enc1:abcdefghij") { it.removePrefix("enc1:") },
        )
    }

    // ---------------- request body parsing (http.rs parse_body) ----------------

    @Test
    fun parseBlankBodyAsEmptyObject() {
        val cases = listOf(null, "", "   ", "\n\t ")
        for (text in cases) {
            val body = bodyOf(text)
            assertTrue("expected Parsed for $text", body is ConfigBody.Parsed)
            assertEquals(JsonObject(emptyMap()), (body as ConfigBody.Parsed).body)
        }
    }

    @Test
    fun parseTrimsAndKeepsObject() {
        val body = bodyOf("  {\"locale\":\"ja\"}  ")
        assertTrue(body is ConfigBody.Parsed)
        assertEquals(JsonPrimitive("ja"), (body as ConfigBody.Parsed).body["locale"])
    }

    @Test
    fun parseNonObjectJsonIsRejected() {
        for (text in listOf("null", "[1]", "\"text\"", "42", "true")) {
            val body = bodyOf(text)
            assertTrue("expected Rejected for $text", body is ConfigBody.Rejected)
            assertEquals(400, (body as ConfigBody.Rejected).status)
            assertEquals(BootstrapConfig.ERROR_BODY_MUST_BE_OBJECT, body.error)
        }
    }

    @Test
    fun parseInvalidJsonKeepsUpstreamPrefix() {
        // Includes unquoted literals, which kotlinx's JsonElement parser accepts as strings but
        // serde_json rejects; the strict pre-scan must reject them before kotlinx sees the text.
        for (text in listOf("not-json", "{oops}", "{} trailing", "{\"a\":1,}", "{\"a\":foo}", "01", "nul")) {
            val body = bodyOf(text)
            assertTrue("expected Rejected for $text", body is ConfigBody.Rejected)
            val rejected = body as ConfigBody.Rejected
            assertEquals(400, rejected.status)
            assertTrue(rejected.error.startsWith(BootstrapConfig.ERROR_INVALID_JSON_PREFIX))
            assertTrue(rejected.error.length > BootstrapConfig.ERROR_INVALID_JSON_PREFIX.length)
        }
    }

    @Test
    fun parseBytesUsesLossyUtf8() {
        val invalid = byteArrayOf(0x7B, 0xFF.toByte(), 0x7D)
        val body = BootstrapConfig.parseConfigBodyBytes(invalid)
        assertTrue(body is ConfigBody.Rejected)
        assertTrue((body as ConfigBody.Rejected).error.startsWith(BootstrapConfig.ERROR_INVALID_JSON_PREFIX))
    }

    @Test
    fun parseBytesReadsUtf8Payload() {
        val text = "{\"locale\":\"中文\"}"
        val body = BootstrapConfig.parseConfigBodyBytes(text.toByteArray(Charsets.UTF_8))
        assertTrue(body is ConfigBody.Parsed)
        assertEquals(JsonPrimitive("中文"), (body as ConfigBody.Parsed).body["locale"])
    }

    @Test
    fun evaluateBytesWithInvalidJsonRejects() {
        val result = BootstrapConfig.evaluateConfigPostBytes(byteArrayOf(0x7B, 0xFF.toByte(), 0x7D))
        assertTrue(result is ConfigPostEvaluation.Rejected)
        assertEquals(400, (result as ConfigPostEvaluation.Rejected).status)
        assertTrue(result.applied.isEmpty)
    }

    // ---------------- POST /api/config apiKey ----------------

    @Test
    fun apiKeyAbsentIsEmptyPatch() {
        assertTrue(applyOf("{}").isEmpty)
        assertTrue(applyOf("{\"locale\":\"ja\"}").apiKey == null)
    }

    @Test
    fun apiKeyEightCharsAcceptedVerbatim() {
        assertEquals(ApiKeyUpdate.Set("abcdefgh"), applyOf("{\"apiKey\":\"abcdefgh\"}").apiKey)
    }

    @Test
    fun apiKeySevenCharsRejected() {
        val rejected = rejectOf("{\"apiKey\":\"abcdefg\"}")
        assertEquals(400, rejected.status)
        assertEquals(BootstrapConfig.ERROR_API_KEY_TOO_SHORT, rejected.error)
        assertTrue(rejected.applied.isEmpty)
    }

    @Test
    fun apiKeyIsNotTrimmedForLength() {
        assertEquals(ApiKeyUpdate.Set("  abcd  "), applyOf("{\"apiKey\":\"  abcd  \"}").apiKey)
        assertEquals(ApiKeyUpdate.Set("        "), applyOf("{\"apiKey\":\"        \"}").apiKey)
    }

    @Test
    fun apiKeyCountsUnicodeCodePoints() {
        val eightEmoji = "\uD83D\uDE00".repeat(8)
        assertEquals(ApiKeyUpdate.Set(eightEmoji), applyOf("{\"apiKey\":\"$eightEmoji\"}").apiKey)
        val sevenEmoji = "\uD83D\uDE00".repeat(7)
        assertEquals(
            BootstrapConfig.ERROR_API_KEY_TOO_SHORT,
            rejectOf("{\"apiKey\":\"$sevenEmoji\"}").error,
        )
    }

    @Test
    fun apiKeyNullClears() {
        assertEquals(ApiKeyUpdate.Clear, applyOf("{\"apiKey\":null}").apiKey)
    }

    @Test
    fun apiKeyNonStringTypesRejected() {
        for (text in listOf(
            "{\"apiKey\":12345678}",
            "{\"apiKey\":true}",
            "{\"apiKey\":[\"abcdefgh\"]}",
            "{\"apiKey\":{\"value\":\"abcdefgh\"}}",
        )) {
            val rejected = rejectOf(text)
            assertEquals(400, rejected.status)
            assertEquals(BootstrapConfig.ERROR_API_KEY_TOO_SHORT, rejected.error)
        }
    }

    @Test
    fun invalidApiKeyStopsBeforeLocale() {
        val rejected = rejectOf("{\"apiKey\":\"short\",\"locale\":\"ja\"}")
        assertEquals(BootstrapConfig.ERROR_API_KEY_TOO_SHORT, rejected.error)
        assertNull(rejected.applied.locale)
        assertTrue(rejected.applied.isEmpty)
    }

    // ---------------- POST /api/config locale ----------------

    @Test
    fun localeStringAppliedWithoutTrim() {
        assertEquals("ja", applyOf("{\"locale\":\"ja\"}").locale)
        assertEquals(" ", applyOf("{\"locale\":\" \"}").locale)
    }

    @Test
    fun localeEmptyStringIgnored() {
        assertNull(applyOf("{\"locale\":\"\"}").locale)
    }

    @Test
    fun localeNonStringIgnored() {
        assertNull(applyOf("{\"locale\":123}").locale)
        assertNull(applyOf("{\"locale\":null}").locale)
        assertNull(applyOf("{\"locale\":[\"ja\"]}").locale)
    }

    // ---------------- POST /api/config newAccountsDisabledByDefault ----------------

    @Test
    fun newAccountsBooleanApplied() {
        assertEquals(true, applyOf("{\"newAccountsDisabledByDefault\":true}").newAccountsDisabledByDefault)
        assertEquals(false, applyOf("{\"newAccountsDisabledByDefault\":false}").newAccountsDisabledByDefault)
    }

    @Test
    fun newAccountsStringRejectedAfterEarlierFields() {
        val rejected = rejectOf("{\"apiKey\":\"abcdefgh\",\"newAccountsDisabledByDefault\":\"true\"}")
        assertEquals(400, rejected.status)
        assertEquals(BootstrapConfig.ERROR_NEW_ACCOUNTS_NOT_BOOL, rejected.error)
        assertEquals(ApiKeyUpdate.Set("abcdefgh"), rejected.applied.apiKey)
        assertNull(rejected.applied.newAccountsDisabledByDefault)
    }

    @Test
    fun newAccountsNullAndNumbersRejected() {
        for (text in listOf(
            "{\"newAccountsDisabledByDefault\":null}",
            "{\"newAccountsDisabledByDefault\":1}",
            "{\"newAccountsDisabledByDefault\":\"false\"}",
        )) {
            val rejected = rejectOf(text)
            assertEquals(400, rejected.status)
            assertEquals(BootstrapConfig.ERROR_NEW_ACCOUNTS_NOT_BOOL, rejected.error)
        }
    }

    // ---------------- POST /api/config codexDefaultServiceTier ----------------

    @Test
    fun serviceTierNormalizedAliases() {
        assertEquals("priority", applyOf("{\"codexDefaultServiceTier\":\"fast\"}").codexDefaultServiceTier)
        assertEquals("ultrafast", applyOf("{\"codexDefaultServiceTier\":\" ULTRA_FAST \"}").codexDefaultServiceTier)
        assertEquals("default", applyOf("{\"codexDefaultServiceTier\":\"standard\"}").codexDefaultServiceTier)
    }

    @Test
    fun serviceTierBlankBecomesDefault() {
        assertEquals("default", applyOf("{\"codexDefaultServiceTier\":\"\"}").codexDefaultServiceTier)
        assertEquals("default", applyOf("{\"codexDefaultServiceTier\":\"   \"}").codexDefaultServiceTier)
    }

    @Test
    fun serviceTierFlexRejected() {
        val rejected = rejectOf("{\"codexDefaultServiceTier\":\"flex\"}")
        assertEquals(400, rejected.status)
        assertEquals(BootstrapConfig.ERROR_TIER_INVALID, rejected.error)
        assertNull(rejected.applied.codexDefaultServiceTier)
    }

    @Test
    fun serviceTierUnknownRejected() {
        val rejected = rejectOf("{\"codexDefaultServiceTier\":\"turbo\"}")
        assertEquals(400, rejected.status)
        assertEquals(BootstrapConfig.ERROR_TIER_INVALID, rejected.error)
    }

    @Test
    fun serviceTierNonStringRejected() {
        for (text in listOf(
            "{\"codexDefaultServiceTier\":1}",
            "{\"codexDefaultServiceTier\":null}",
            "{\"codexDefaultServiceTier\":true}",
        )) {
            val rejected = rejectOf(text)
            assertEquals(400, rejected.status)
            assertEquals(BootstrapConfig.ERROR_TIER_NOT_STRING, rejected.error)
        }
    }

    @Test
    fun serviceTierRejectionKeepsEarlierMutations() {
        val rejected = rejectOf(
            "{\"apiKey\":\"abcdefgh\",\"locale\":\"ja\",\"newAccountsDisabledByDefault\":false,\"codexDefaultServiceTier\":\"bogus\"}",
        )
        assertEquals(BootstrapConfig.ERROR_TIER_INVALID, rejected.error)
        assertEquals(ApiKeyUpdate.Set("abcdefgh"), rejected.applied.apiKey)
        assertEquals("ja", rejected.applied.locale)
        assertEquals(false, rejected.applied.newAccountsDisabledByDefault)
        assertNull(rejected.applied.codexDefaultServiceTier)
    }

    @Test
    fun fullValidBodyAppliesEverything() {
        val patch = applyOf(
            "{\"apiKey\":\"  newkey123  \",\"locale\":\"en-US\",\"newAccountsDisabledByDefault\":true,\"codexDefaultServiceTier\":\" ultra-fast \"}",
        )
        assertEquals(ApiKeyUpdate.Set("  newkey123  "), patch.apiKey)
        assertEquals("en-US", patch.locale)
        assertEquals(true, patch.newAccountsDisabledByDefault)
        assertEquals("ultrafast", patch.codexDefaultServiceTier)
        assertFalse(patch.isEmpty)
    }

    // ---------------- applying patches ----------------

    @Test
    fun emptyPatchIsIdentity() {
        val state = ClientConfigState(apiKey = "enc1:abc", apiKeySet = true, locale = "ja", defaultModel = "auto")
        assertEquals(state, BootstrapConfig.applyConfigPatch(state, ConfigPatch()))
    }

    @Test
    fun patchSetAndClearApiKey() {
        val base = ClientConfigState()
        val set = BootstrapConfig.applyConfigPatch(base, ConfigPatch(apiKey = ApiKeyUpdate.Set("sk-abcdefgh")))
        assertEquals("sk-abcdefgh", set.apiKey)
        assertTrue(set.apiKeySet)
        val cleared = BootstrapConfig.applyConfigPatch(set, ConfigPatch(apiKey = ApiKeyUpdate.Clear))
        assertNull(cleared.apiKey)
        assertFalse(cleared.apiKeySet)
    }

    @Test
    fun patchAppliesScalarFields() {
        val next = BootstrapConfig.applyConfigPatch(
            ClientConfigState(),
            ConfigPatch(
                locale = "en",
                newAccountsDisabledByDefault = true,
                codexDefaultServiceTier = "priority",
            ),
        )
        assertEquals("en", next.locale)
        assertEquals(true, next.newAccountsDisabledByDefault)
        assertEquals("priority", next.codexDefaultServiceTier)
    }

    // ---------------- GET /api/config shape (config_state) ----------------

    @Test
    fun emptyRawConfigYieldsDefaults() {
        val state = BootstrapConfig.configStateFromRaw(JsonObject(emptyMap()))
        assertEquals(ClientConfigState(), state)
        assertNull(state.apiKey)
        assertFalse(state.apiKeySet)
        assertEquals("zh-CN", state.locale)
        assertEquals("auto", state.defaultModel)
        assertTrue(state.sanitizeBlacklistFingerprints)
        assertFalse(state.newAccountsDisabledByDefault)
        assertEquals("default", state.codexDefaultServiceTier)
    }

    @Test
    fun rawDefaultModelIsNeverRead() {
        val state = BootstrapConfig.configStateFromRaw(obj("{\"locale\":\"en\",\"defaultModel\":\"gpt-4\"}"))
        assertEquals("en", state.locale)
        assertEquals("auto", state.defaultModel)
    }

    @Test
    fun envOverridesLocaleAndModel() {
        val state = BootstrapConfig.configStateFromRaw(
            obj("{\"locale\":\"en\"}"),
            envLocale = "ja",
            envDefaultModel = "claude-3",
        )
        assertEquals("ja", state.locale)
        assertEquals("claude-3", state.defaultModel)
    }

    @Test
    fun blankEnvValuesAreIgnored() {
        val state = BootstrapConfig.configStateFromRaw(
            obj("{\"locale\":\"en\"}"),
            envLocale = "   ",
            envDefaultModel = "  ",
        )
        assertEquals("en", state.locale)
        assertEquals("auto", state.defaultModel)
    }

    @Test
    fun rawApiKeyWinsOverEnv() {
        val state = BootstrapConfig.configStateFromRaw(obj("{\"apiKey\":\"file-key1\"}"), envApiKey = "env-key-2")
        assertEquals("file-key1", state.apiKey)
        assertTrue(state.apiKeySet)
    }

    @Test
    fun envApiKeyFillsEmptyRawConfig() {
        val state = BootstrapConfig.configStateFromRaw(JsonObject(emptyMap()), envApiKey = "  env-key-2  ")
        assertEquals("env-key-2", state.apiKey)
        assertTrue(state.apiKeySet)
        assertEquals("env-ke...ey-2", BootstrapConfig.getConfigResponse(state)["apiKey"]?.let { (it as JsonPrimitive).content })
    }

    @Test
    fun envApiKeyPriorityOrder() {
        assertEquals("agent", BootstrapConfig.envApiKeyValue("agent", "workbuddy"))
        assertEquals("workbuddy", BootstrapConfig.envApiKeyValue("   ", "workbuddy"))
        assertNull(BootstrapConfig.envApiKeyValue(null, null))
        assertNull(BootstrapConfig.envApiKeyValue("", "  "))
    }

    @Test
    fun apiKeysArrayEnablesKeysWithoutTopLevelApiKey() {
        val raw = obj("{\"apiKeys\":[{\"id\":\"a\",\"key\":\"key-one-123\"},{\"id\":\"b\",\"key\":\"key-two-456\",\"enabled\":false}]}")
        val state = BootstrapConfig.configStateFromRaw(raw)
        assertTrue(state.apiKeySet)
        assertNull(state.apiKey)
        assertEquals(listOf("key-one-123"), BootstrapConfig.activeApiKeysFrom(raw))
    }

    @Test
    fun disabledOnlyArrayIsNotSet() {
        val raw = obj("{\"apiKeys\":[{\"id\":\"a\",\"key\":\"key-one-123\",\"enabled\":false}]}")
        assertFalse(BootstrapConfig.configStateFromRaw(raw).apiKeySet)
        assertTrue(BootstrapConfig.activeApiKeysFrom(raw).isEmpty())
    }

    @Test
    fun arrayEntryRequiresKeyAndId() {
        assertFalse(BootstrapConfig.configStateFromRaw(obj("{\"apiKeys\":[{\"key\":\"key-one-123\"}]}")).apiKeySet)
        assertFalse(BootstrapConfig.configStateFromRaw(obj("{\"apiKeys\":[{\"id\":\"a\"}]}")).apiKeySet)
        assertFalse(BootstrapConfig.configStateFromRaw(obj("{\"apiKeys\":[{\"id\":\"a\",\"key\":\"   \"}]}")).apiKeySet)
        assertFalse(BootstrapConfig.configStateFromRaw(obj("{\"apiKeys\":[{\"id\":\"\",\"key\":\"key-one-123\"}]}")).apiKeySet)
    }

    @Test
    fun nonBooleanEnabledStillCountsAsEnabled() {
        val raw = obj("{\"apiKeys\":[{\"id\":\"a\",\"key\":\"key-one-123\",\"enabled\":\"false\"},{\"id\":\"b\",\"key\":\"key-two-456\",\"enabled\":0}]}")
        assertEquals(listOf("key-one-123", "key-two-456"), BootstrapConfig.activeApiKeysFrom(raw))
        assertTrue(BootstrapConfig.configStateFromRaw(raw).apiKeySet)
    }

    @Test
    fun explicitEmptyArrayDoesNotFallBackToLegacyKey() {
        val raw = obj("{\"apiKeys\":[],\"apiKey\":\"legacy-key\"}")
        assertFalse(BootstrapConfig.configStateFromRaw(raw).apiKeySet)
        assertTrue(BootstrapConfig.activeApiKeysFrom(raw).isEmpty())
    }

    @Test
    fun nonArrayApiKeysFallsBackToLegacyKey() {
        val raw = obj("{\"apiKeys\":\"oops\",\"apiKey\":\"legacy-key\"}")
        assertTrue(BootstrapConfig.configStateFromRaw(raw).apiKeySet)
        assertEquals(listOf("legacy-key"), BootstrapConfig.activeApiKeysFrom(raw))
    }

    @Test
    fun sanitizeOnlyLiteralBooleansCount() {
        assertFalse(BootstrapConfig.configStateFromRaw(obj("{\"sanitizeBlacklistFingerprints\":false}")).sanitizeBlacklistFingerprints)
        assertTrue(BootstrapConfig.configStateFromRaw(obj("{\"sanitizeBlacklistFingerprints\":\"false\"}")).sanitizeBlacklistFingerprints)
        assertTrue(BootstrapConfig.configStateFromRaw(obj("{\"sanitizeBlacklistFingerprints\":0}")).sanitizeBlacklistFingerprints)
        assertTrue(BootstrapConfig.configStateFromRaw(JsonObject(emptyMap())).sanitizeBlacklistFingerprints)
    }

    @Test
    fun newAccountsOnlyLiteralBooleansCount() {
        assertTrue(BootstrapConfig.configStateFromRaw(obj("{\"newAccountsDisabledByDefault\":true}")).newAccountsDisabledByDefault)
        assertFalse(BootstrapConfig.configStateFromRaw(obj("{\"newAccountsDisabledByDefault\":\"true\"}")).newAccountsDisabledByDefault)
        assertFalse(BootstrapConfig.configStateFromRaw(obj("{\"newAccountsDisabledByDefault\":1}")).newAccountsDisabledByDefault)
    }

    @Test
    fun storedTierIsNormalizedOnReadIncludingFlexQuirk() {
        assertEquals("priority", BootstrapConfig.configStateFromRaw(obj("{\"codexDefaultServiceTier\":\"fast\"}")).codexDefaultServiceTier)
        assertEquals("ultrafast", BootstrapConfig.configStateFromRaw(obj("{\"codexDefaultServiceTier\":\"ULTRA_FAST\"}")).codexDefaultServiceTier)
        assertEquals("flex", BootstrapConfig.configStateFromRaw(obj("{\"codexDefaultServiceTier\":\"flex\"}")).codexDefaultServiceTier)
        assertEquals("default", BootstrapConfig.configStateFromRaw(obj("{\"codexDefaultServiceTier\":\"bogus\"}")).codexDefaultServiceTier)
        assertEquals("default", BootstrapConfig.configStateFromRaw(obj("{\"codexDefaultServiceTier\":3}")).codexDefaultServiceTier)
        assertEquals("default", BootstrapConfig.configStateFromRaw(obj("{\"codexDefaultServiceTier\":\"\"}")).codexDefaultServiceTier)
    }

    @Test
    fun getConfigResponseShape() {
        val state = BootstrapConfig.configStateFromRaw(obj("{\"apiKey\":\"abcdefgh\"}"))
        val response = BootstrapConfig.getConfigResponse(state)
        assertEquals(setOf("apiKey", "apiKeySet", "locale", "defaultModel", "sanitizeBlacklistFingerprints", "newAccountsDisabledByDefault", "codexDefaultServiceTier"), response.keys)
        assertEquals(JsonPrimitive("abcdef...efgh"), response["apiKey"])
        assertEquals(JsonPrimitive(true), response["apiKeySet"])
        assertEquals(JsonPrimitive("zh-CN"), response["locale"])
        assertEquals(JsonPrimitive("auto"), response["defaultModel"])
        assertEquals(JsonPrimitive(true), response["sanitizeBlacklistFingerprints"])
        assertEquals(JsonPrimitive(false), response["newAccountsDisabledByDefault"])
        assertEquals(JsonPrimitive("default"), response["codexDefaultServiceTier"])
    }

    @Test
    fun getConfigResponseNullsMissingApiKey() {
        val response = BootstrapConfig.getConfigResponse(ClientConfigState())
        assertTrue(response.containsKey("apiKey"))
        assertEquals(JsonNull, response["apiKey"])
    }

    @Test
    fun getConfigResponseMasksEnvelopeThroughDecrypt() {
        val state = ClientConfigState(apiKey = "enc1:abcdefghij", apiKeySet = true)
        val response = BootstrapConfig.getConfigResponse(state) { it.removePrefix("enc1:") }
        assertEquals(JsonPrimitive("abcdef...ghij"), response["apiKey"])
    }

    @Test
    fun postConfigResponseShape() {
        val state = BootstrapConfig.configStateFromRaw(obj("{\"apiKey\":\"abcdefgh\"}"))
        val response = BootstrapConfig.postConfigResponse(state)
        assertEquals(setOf("apiKeySet", "locale", "defaultModel", "newAccountsDisabledByDefault", "codexDefaultServiceTier"), response.keys)
        assertFalse(response.containsKey("apiKey"))
        assertFalse(response.containsKey("sanitizeBlacklistFingerprints"))
    }

    @Test
    fun appliedPatchFlowsIntoPostConfigResponse() {
        val state = BootstrapConfig.configStateFromRaw(obj("{\"apiKey\":\"oldkey12\"}"))
        val patch = applyOf(
            "{\"apiKey\":\"newkey123\",\"locale\":\"en\",\"newAccountsDisabledByDefault\":true,\"codexDefaultServiceTier\":\"ULTRAFAST\"}",
        )
        val next = BootstrapConfig.applyConfigPatch(state, patch)
        val response = BootstrapConfig.postConfigResponse(next)
        assertEquals(JsonPrimitive(true), response["apiKeySet"])
        assertEquals(JsonPrimitive("en"), response["locale"])
        assertEquals(JsonPrimitive(true), response["newAccountsDisabledByDefault"])
        assertEquals(JsonPrimitive("ultrafast"), response["codexDefaultServiceTier"])
        assertEquals(JsonPrimitive("auto"), response["defaultModel"])
        assertEquals(JsonPrimitive("newkey...y123"), BootstrapConfig.getConfigResponse(next)["apiKey"])
    }

    // ---------------- bootstrap data shape ----------------

    @Test
    fun bootstrapDataHasAllSectionsInUpstreamOrder() {
        val data = BootstrapConfig.bootstrapData(emptyMap())
        assertEquals(26, BootstrapConfig.BOOTSTRAP_SECTION_KEYS.size)
        assertEquals(BootstrapConfig.BOOTSTRAP_SECTION_KEYS, data.keys.toList())
        for (key in BootstrapConfig.BOOTSTRAP_SECTION_KEYS) {
            assertEquals(JsonNull, data[key])
        }
        assertEquals("retention", BootstrapConfig.BOOTSTRAP_SECTION_KEYS.first())
        assertEquals("promptRules", BootstrapConfig.BOOTSTRAP_SECTION_KEYS.last())
    }

    @Test
    fun bootstrapDataKeepsProvidedSectionsAndIgnoresUnknownKeys() {
        val debug = JsonArray(listOf(JsonPrimitive(true), JsonPrimitive(12)))
        val data = BootstrapConfig.bootstrapData(
            mapOf(
                "retention" to JsonPrimitive(30),
                "debug" to debug,
                "sanitize" to obj("{\"enabled\":false}"),
                "notASection" to JsonPrimitive(1),
            ),
        )
        assertEquals(26, data.size)
        assertEquals(JsonPrimitive(30), data["retention"])
        assertEquals(debug, data["debug"])
        assertEquals(obj("{\"enabled\":false}"), data["sanitize"])
        assertFalse(data.containsKey("notASection"))
        assertEquals(JsonNull, data["config"])
    }

    @Test
    fun bootstrapDataExplicitNullSectionStaysNull() {
        val data = BootstrapConfig.bootstrapData(mapOf("config" to null, "captcha" to JsonNull))
        assertEquals(JsonNull, data["config"])
        assertEquals(JsonNull, data["captcha"])
    }

    @Test
    fun bootstrapEnvelopeAndJsonKeepNullSections() {
        val sections = mapOf<String, JsonElement?>("retention" to JsonPrimitive(7))
        val envelope = BootstrapConfig.bootstrapEnvelope(sections)
        assertEquals(JsonPrimitive(true), envelope["success"])
        val encoded = BootstrapConfig.bootstrapResponseJson(sections)
        assertTrue(encoded.startsWith("{\"success\":true"))
        assertTrue(encoded.contains("\"retention\":7"))
        assertTrue("null sections must be serialized explicitly", encoded.contains("\"config\":null"))
        assertEquals(envelope, Json.parseToJsonElement(encoded))
    }

    @Test
    fun bootstrapDataFromResponsesUnwrapsAndDefaultsToNull() {
        val data = BootstrapConfig.bootstrapDataFromResponses(
            mapOf(
                "config" to BootstrapSectionResponse(true, "{\"success\":true,\"data\":{\"locale\":\"ja\"}}"),
                "captcha" to BootstrapSectionResponse(false, "{\"success\":true,\"data\":{}}"),
                "sanitize" to BootstrapSectionResponse(true, "not-json"),
                "cors" to BootstrapSectionResponse(true, "{\"enabled\":true}", bodyExceedsLimit = true),
            ),
        )
        assertEquals(obj("{\"locale\":\"ja\"}"), data["config"])
        assertEquals(JsonNull, data["captcha"])
        assertEquals(JsonNull, data["sanitize"])
        assertEquals(JsonNull, data["cors"])
        assertEquals(JsonNull, data["retention"])
    }

    // ---------------- read_json section unwrap ----------------

    @Test
    fun unwrapNonSuccessOrMissingBodyIsNull() {
        assertEquals(JsonNull, BootstrapConfig.unwrapApiSectionBody(false, "{\"success\":true,\"data\":{\"x\":1}}"))
        assertEquals(JsonNull, BootstrapConfig.unwrapApiSectionBody(true, null))
        assertEquals(JsonNull, BootstrapConfig.unwrapApiSectionBody(true, "{\"x\":1}", bodyTooLarge = true))
    }

    @Test
    fun unwrapInvalidJsonIsNull() {
        assertEquals(JsonNull, BootstrapConfig.unwrapApiSectionBody(true, "not-json"))
        assertEquals(JsonNull, BootstrapConfig.unwrapApiSectionBody(true, ""))
        assertEquals(JsonNull, BootstrapConfig.unwrapApiSectionBody(true, "{} trailing"))
        assertEquals(JsonNull, BootstrapConfig.unwrapApiSectionBody(true, "{\"a\":not-json}"))
    }

    @Test
    fun unwrapSuccessTrueExtractsData() {
        assertEquals(
            obj("{\"locale\":\"ja\"}"),
            BootstrapConfig.unwrapApiSectionBody(true, "{\"success\":true,\"data\":{\"locale\":\"ja\"}}"),
        )
        assertEquals(
            JsonArray(listOf(JsonPrimitive(1))),
            BootstrapConfig.unwrapApiSectionBody(true, "{\"success\":true,\"data\":[1]}"),
        )
        assertEquals(
            JsonPrimitive("ok"),
            BootstrapConfig.unwrapApiSectionBody(true, "{\"success\":true,\"data\":\"ok\"}"),
        )
        assertEquals(
            JsonNull,
            BootstrapConfig.unwrapApiSectionBody(true, "{\"success\":true,\"data\":null}"),
        )
    }

    @Test
    fun unwrapSuccessTrueWithoutDataKeepsEnvelope() {
        val body = "{\"success\":true,\"other\":1}"
        assertEquals(obj(body), BootstrapConfig.unwrapApiSectionBody(true, body))
    }

    @Test
    fun unwrapNonBooleanOrFalseSuccessKeepsWholeValue() {
        val failed = "{\"success\":false,\"data\":{\"x\":1}}"
        assertEquals(obj(failed), BootstrapConfig.unwrapApiSectionBody(true, failed))
        val stringTrue = "{\"success\":\"true\",\"data\":{\"x\":1}}"
        assertEquals(obj(stringTrue), BootstrapConfig.unwrapApiSectionBody(true, stringTrue))
        val numberSuccess = "{\"success\":1,\"data\":{\"x\":1}}"
        assertEquals(obj(numberSuccess), BootstrapConfig.unwrapApiSectionBody(true, numberSuccess))
    }

    @Test
    fun unwrapPassesThroughArraysAndScalars() {
        assertEquals(JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(2))), BootstrapConfig.unwrapApiSectionBody(true, "[1,2]"))
        assertEquals(JsonNull, BootstrapConfig.unwrapApiSectionBody(true, "null"))
        assertEquals(JsonPrimitive(5), BootstrapConfig.unwrapApiSectionBody(true, "5"))
    }

    @Test
    fun unwrapSectionResponseWrapperMatchesBodyVariant() {
        val response = BootstrapSectionResponse(true, "{\"success\":true,\"data\":{\"x\":1}}")
        assertEquals(obj("{\"x\":1}"), BootstrapConfig.unwrapApiSection(response))
        assertEquals(JsonNull, BootstrapConfig.unwrapApiSection(BootstrapSectionResponse(false, "{\"x\":1}")))
    }

    // ---------------- debug bootstrap snapshot ----------------

    @Test
    fun debugSnapshotNormalShape() {
        val snapshot = BootstrapConfig.debugBootstrapSnapshot(debugMode = true, count = 12)
        assertEquals(3, snapshot.size)
        assertEquals(JsonPrimitive(true), snapshot["debugMode"])
        assertEquals(JsonPrimitive(12), snapshot["count"])
        assertEquals(JsonPrimitive(500), snapshot["limit"])
    }

    @Test
    fun debugSnapshotDegradedShapeOmitsCountAndLimit() {
        val snapshot = BootstrapConfig.debugBootstrapSnapshot(debugMode = false)
        assertEquals(1, snapshot.size)
        assertEquals(JsonPrimitive(false), snapshot["debugMode"])
        assertFalse(snapshot.containsKey("count"))
        assertFalse(snapshot.containsKey("limit"))
    }

    @Test
    fun debugSnapshotCustomLimit() {
        val snapshot = BootstrapConfig.debugBootstrapSnapshot(debugMode = true, count = 0, limit = 50)
        assertEquals(JsonPrimitive(0), snapshot["count"])
        assertEquals(JsonPrimitive(50), snapshot["limit"])
    }

    // ---------------- constants / upstream literals ----------------

    @Test
    fun constantsMatchUpstreamLiterals() {
        assertEquals(2 * 1024 * 1024, BootstrapConfig.BOOTSTRAP_RESPONSE_BODY_LIMIT_BYTES)
        assertEquals(500, BootstrapConfig.DEBUG_TRAFFIC_MAX_ENTRIES)
        assertEquals("auto", BootstrapConfig.DEFAULT_MODEL)
        assertEquals("zh-CN", BootstrapConfig.DEFAULT_LOCALE)
        assertEquals(8, BootstrapConfig.MIN_API_KEY_LENGTH)
        assertEquals("API Key 至少需要 8 个字符", BootstrapConfig.ERROR_API_KEY_TOO_SHORT)
        assertEquals("请求体必须是 JSON 对象", BootstrapConfig.ERROR_BODY_MUST_BE_OBJECT)
        assertEquals("请求体不是合法 JSON: ", BootstrapConfig.ERROR_INVALID_JSON_PREFIX)
        assertEquals("newAccountsDisabledByDefault 必须是 true 或 false", BootstrapConfig.ERROR_NEW_ACCOUNTS_NOT_BOOL)
        assertEquals(26, BootstrapConfig.BOOTSTRAP_SECTION_KEYS.size)
        assertEquals(26, BootstrapConfig.BOOTSTRAP_SECTION_KEYS.toSet().size)
        assertEquals(setOf("default", "priority", "ultrafast"), BootstrapConfig.VALID_POST_SERVICE_TIERS)
    }
}
