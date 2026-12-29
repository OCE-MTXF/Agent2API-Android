package dev.agent2api.provider.wasm

import com.agent2api.provider.AccountErrorSemantic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `provider_http:` 控制面错误的解码矩阵，逐项对齐上游
 * `core/plugin_host/errors.rs::control_error`（v3.7.6）与 serde 的严格类型行为。
 */
class ProviderHttpControlErrorTest {
    private val now = 1_700_000_000_000L
    private val maxSafeReset = (1L shl 53) - 1
    // chrono 0.4.45 DateTime::MAX_UTC（262143-12-31T23:59:59.999Z）的毫秒时间戳。
    private val maxChronoReset = 8_210_298_412_799_999L

    private fun decode(
        metadata: String,
        nowMs: Long = now,
        wire: WireError = WireError("上游失败"),
    ): ProviderHttpControlError? =
        ProviderHttpControlError.decode(wire.copy(code = "provider_http:$metadata"), nowMs)

    private fun metadataFor(status: Int): String = """{"status":$status}"""

    @Test
    fun parsesFullCamelCaseMetadataAndDerivesRetryFromResetAt() {
        val decoded = decode(
            """{"status":429,"code":"vendor_rate_limit","upstreamCode":6004,"resetAt":${now + 5_000},"credentialScope":"provider","accountSemantic":"quota_exhausted","retryAfterSecs":99,"message":"payload message is ignored"}""",
            wire = WireError("插件转述的上游消息"),
        )

        assertEquals(429, decoded?.status)
        assertEquals("插件转述的上游消息", decoded?.message)
        assertEquals("vendor_rate_limit", decoded?.code)
        assertEquals(6004L, decoded?.upstreamCode)
        assertEquals(now + 5_000, decoded?.resetAt)
        assertEquals("provider", decoded?.credentialScope)
        assertEquals(AccountErrorSemantic.QUOTA_EXHAUSTED, decoded?.accountSemantic)
        // 有效 resetAt 必须优先于显式的 retryAfterSecs。
        assertEquals(5L, decoded?.retryAfterSeconds)
        assertTrue(decoded!!.hasPluginMetadata)
    }

    @Test
    fun acceptsSnakeCaseAliasesForEveryAliasedField() {
        val decoded = decode(
            """{"status":401,"code":"vendor_expired","upstream_code":6004,"reset_at":${now + 7_000},"credential_scope":"oauth","account_semantic":"refresh_unconfirmed","retry_after_secs":88}""",
        )

        assertEquals(401, decoded?.status)
        assertEquals("vendor_expired", decoded?.code)
        assertEquals(6004L, decoded?.upstreamCode)
        assertEquals(now + 7_000, decoded?.resetAt)
        assertEquals("oauth", decoded?.credentialScope)
        assertEquals(AccountErrorSemantic.REFRESH_UNCONFIRMED, decoded?.accountSemantic)
        assertEquals(7L, decoded?.retryAfterSeconds)
        assertTrue(decoded!!.hasPluginMetadata)
    }

    @Test
    fun acceptsStatusBoundsAndRejectsValuesOutsideControlErrorRange() {
        assertEquals(400, decode(metadataFor(400))?.status)
        assertEquals(599, decode(metadataFor(599))?.status)
        for (bad in listOf("399", "600", "0", "-1", "null", "\"429\"", "429.0", "429.5", "true", "[]", "{}", "2147483648", "999999999999999999999")) {
            val statusPart = if (bad == "null") "\"status\":null" else "\"status\":$bad"
            assertNull("status=$bad", decode("{$statusPart}"))
        }
        assertNull("missing status", decode("""{"code":"x","retryAfterSecs":1}"""))
    }

    @Test
    fun requiresExactProviderHttpPrefixAndObjectPayload() {
        val good = WireError("m", code = "provider_http:${metadataFor(429)}")
        assertEquals(429, ProviderHttpControlError.decode(good, now)?.status)

        for (bad in listOf(
            WireError("m"),
            WireError("m", code = ""),
            WireError("m", code = "provider_http"),
            WireError("m", code = "provider_http:"),
            WireError("m", code = "PROVIDER_HTTP:${metadataFor(429)}"),
            WireError("m", code = " provider_http:${metadataFor(429)}"),
            WireError("m", code = "xprovider_http:${metadataFor(429)}"),
        )) {
            assertNull(bad.code, ProviderHttpControlError.decode(bad, now))
        }
        for (payload in listOf(
            "null", "[]", "429", "\"text\"", "{", "{}", "not json",
            """{"status":429} trailing""",
            """{"status":429}{"status":401}""",
        )) {
            assertNull(payload, ProviderHttpControlError.decode(WireError("m", code = "provider_http:$payload"), now))
        }
    }

    @Test
    fun whitespaceAroundMetadataIsToleratedAndUnknownFieldsAreIgnored() {
        val decoded = decode(
            """  {"status":429,"futureField":{"nested":true},"retry_after":50}  """,
        )
        assertEquals(429, decoded?.status)
        assertNull("snake retry_after is not an upstream alias", decoded?.retryAfterSeconds)
        assertNull(decoded?.code)
        assertNull(decoded?.resetAt)
        assertFalse(decoded!!.hasPluginMetadata)
    }

    @Test
    fun wireErrorTopLevelSemanticsDoNotOverrideControlErrorPayload() {
        val wire = WireError(
            message = "wire message",
            code = """provider_http:{"status":403,"code":"vendor_denied"}""",
            status = 401,
            upstreamCode = 1,
            resetAt = now + 60_000,
            credentialScope = "api",
            accountSemantic = AccountErrorSemantic.RELOGIN_REQUIRED,
        )
        val decoded = ProviderHttpControlError.decode(wire, now)
        assertEquals(403, decoded?.status)
        assertEquals("wire message", decoded?.message)
        assertEquals("vendor_denied", decoded?.code)
        assertNull(decoded?.upstreamCode)
        assertNull(decoded?.resetAt)
        assertNull(decoded?.credentialScope)
        assertNull(decoded?.accountSemantic)
        assertNull(decoded?.retryAfterSeconds)
        assertFalse(decoded!!.hasPluginMetadata)
    }

    @Test
    fun optionalFieldsAcceptExplicitNullAndMissingAsAbsent() {
        val decoded = decode(
            """{"status":429,"code":null,"upstreamCode":null,"resetAt":null,"credentialScope":null,"accountSemantic":null,"retryAfterSecs":null}""",
        )
        assertEquals(429, decoded?.status)
        assertNull(decoded?.code)
        assertNull(decoded?.upstreamCode)
        assertNull(decoded?.resetAt)
        assertNull(decoded?.credentialScope)
        assertNull(decoded?.accountSemantic)
        assertNull(decoded?.retryAfterSeconds)
        assertFalse(decoded!!.hasPluginMetadata)
    }

    @Test
    fun retryFallbackAliasesAndResetPrecedence() {
        assertEquals(12L, decode("""{"status":429,"retryAfterSecs":12}""")?.retryAfterSeconds)
        assertEquals(9L, decode("""{"status":429,"retryAfter":9}""")?.retryAfterSeconds)
        assertEquals(4L, decode("""{"status":429,"retry_after_secs":4}""")?.retryAfterSeconds)

        // 有效但已过期/恰好在现在的 resetAt 结果是 0，绝不回落到 retryAfter。
        assertEquals(0L, decode("""{"status":429,"resetAt":${now - 1},"retryAfter":30}""")?.retryAfterSeconds)
        assertEquals(0L, decode("""{"status":429,"resetAt":$now,"retryAfter":30}""")?.retryAfterSeconds)

        // 负 resetAt 是合法 i64，但会被过滤，此时才回落到 retryAfter。
        val negative = decode("""{"status":429,"resetAt":-5,"retryAfter":30}""")
        assertNull(negative?.resetAt)
        assertEquals(30L, negative?.retryAfterSeconds)

        // 超出 2^53-1 的 resetAt 同样是合法 i64、被过滤后回落。
        val tooLarge = decode("""{"status":429,"resetAt":${maxSafeReset + 1},"retryAfter":7}""")
        assertNull(tooLarge?.resetAt)
        assertEquals(7L, tooLarge?.retryAfterSeconds)
        assertFalse(tooLarge!!.hasPluginMetadata)

        // 2^53-1 以内的最大值也未必能被 chrono 表示：超界值应被过滤并回落到 retryAfter。
        val beyondChrono = decode("""{"status":429,"resetAt":$maxSafeReset,"retryAfter":7}""")
        assertNull(beyondChrono?.resetAt)
        assertEquals(7L, beyondChrono?.retryAfterSeconds)
        assertFalse(beyondChrono!!.hasPluginMetadata)

        val oneMsBeyondChrono = decode("""{"status":429,"resetAt":${maxChronoReset + 1},"retryAfter":7}""")
        assertNull(oneMsBeyondChrono?.resetAt)
        assertEquals(7L, oneMsBeyondChrono?.retryAfterSeconds)

        // 恰在 chrono 上限的 resetAt 有效，供证边界不是粗略按年份或 2^53 截断。
        val maxReset = decode("""{"status":429,"resetAt":$maxChronoReset,"retryAfter":1}""")
        assertEquals(maxChronoReset, maxReset?.resetAt)
        assertEquals((maxChronoReset - now + 999) / 1000, maxReset?.retryAfterSeconds)
        assertTrue(maxReset!!.hasPluginMetadata)
    }

    @Test
    fun resetAtSecondsRoundUpAndRespectNow() {
        val wire = WireError("m", code = """provider_http:{"status":429,"resetAt":${now + 501}}""")
        assertEquals(1L, ProviderHttpControlError.decode(wire, now)?.retryAfterSeconds)
        assertEquals(1L, ProviderHttpControlError.decode(wire, now + 100)?.retryAfterSeconds)
        assertEquals(1L, ProviderHttpControlError.decode(wire, now + 101)?.retryAfterSeconds)
        assertEquals(0L, ProviderHttpControlError.decode(wire, now + 501)?.retryAfterSeconds)
        assertEquals(0L, ProviderHttpControlError.decode(wire, now + 10_000)?.retryAfterSeconds)
    }

    @Test
    fun retryAfterFallbackMustFitCheckedMathAndRepresentableResetBound() {
        val remaining = maxChronoReset - now
        val exact = remaining / 1000
        assertEquals(exact, decode("""{"status":429,"retryAfterSecs":$exact}""")?.retryAfterSeconds)
        // 恢复时刻越过 chrono 上限（即使仍小于 2^53-1）必须被拒绝。
        assertNull(decode("""{"status":429,"retryAfterSecs":${exact + 1}}""")?.retryAfterSeconds)

        for (bad in listOf(
            "18446744073709551615", // 合法 u64，但 i64::try_from 失败
            "9223372036854775808",
            "18446744073709551616", // 超出 u64，整条错误解码失败
            "-1",
            "\"10\"",
            "10.0",
            "true",
        )) {
            val decoded = decode("""{"status":429,"retryAfterSecs":$bad}""")
            if (bad == "-1" || bad == "10.0" || bad == "true" || bad == "\"10\"" || bad == "18446744073709551616") {
                assertNull("type/range invalid: $bad", decoded)
            } else {
                assertNull("overflowing fallback must be dropped: $bad", decoded?.retryAfterSeconds)
                assertEquals(429, decoded?.status)
            }
        }
    }

    @Test
    fun filtersInvalidOptionalSemanticsWithoutLosingControlError() {
        for (scope in ProviderHttpControlError.CREDENTIAL_SCOPES) {
            val decoded = decode("""{"status":403,"credentialScope":"$scope"}""")
            assertEquals(scope, decoded?.credentialScope)
        }
        for (bad in listOf("Provider", " provider", "provider ", "PROVIDER", "", "unknown_scope", "billing")) {
            val decoded = decode("{\"status\":403,\"credentialScope\":\"" + bad + "\"}")
            assertEquals(403, decoded?.status)
            assertNull("scope=$bad", decoded?.credentialScope)
            assertFalse("scope=$bad", decoded!!.hasPluginMetadata)
        }

        val badSemantic = decode("""{"status":403,"accountSemantic":"bogus"}""")
        assertEquals(403, badSemantic?.status)
        assertNull(badSemantic?.accountSemantic)
        assertFalse(badSemantic!!.hasPluginMetadata)

        for (raw in listOf(
            """{"status":403,"accountSemantic":"RELOGIN_REQUIRED"}""",
            """{"status":403,"account_semantic":" relogin_required"}""",
            """{"status":403,"accountSemantic":""}""",
        )) {
            val decoded = decode(raw)
            assertEquals(403, decoded?.status)
            assertNull(decoded?.accountSemantic)
            assertFalse(decoded!!.hasPluginMetadata)
        }

        // 语义字符串非法只过滤该字段；resetAt 等其它有效字段仍保留。
        val mixed = decode("""{"status":429,"resetAt":${now + 2_000},"credentialScope":"nope","accountSemantic":"nope"}""")
        assertEquals(now + 2_000, mixed?.resetAt)
        assertNull(mixed?.credentialScope)
        assertNull(mixed?.accountSemantic)
        assertEquals(2L, mixed?.retryAfterSeconds)
        assertTrue(mixed!!.hasPluginMetadata)
    }

    @Test
    fun hasPluginMetadataTracksEachSurvivingFieldIndependently() {
        assertFalse(decode(metadataFor(429))!!.hasPluginMetadata)
        assertTrue(decode("""{"status":429,"resetAt":${now + 1}}""")!!.hasPluginMetadata)
        assertTrue(decode("""{"status":429,"credentialScope":"none"}""")!!.hasPluginMetadata)
        assertTrue(decode("""{"status":429,"accountSemantic":"relogin_required"}""")!!.hasPluginMetadata)
    }

    @Test
    fun wrongTypesForKnownMetadataFieldsInvalidateWholeError() {
        val badPayloads = listOf(
            """{"status":429,"code":5}""",
            """{"status":429,"code":true}""",
            """{"status":429,"code":[]}""",
            """{"status":429,"upstreamCode":"6004"}""",
            """{"status":429,"upstream_code":6004.0}""",
            """{"status":429,"upstreamCode":true}""",
            """{"status":429,"upstreamCode":9223372036854775808}""",
            """{"status":429,"resetAt":"${now + 1000}"}""",
            """{"status":429,"resetAt":${now + 1000}.0}""",
            """{"status":429,"reset_at":9223372036854775808}""",
            """{"status":429,"credentialScope":7}""",
            """{"status":429,"credential_scope":false}""",
            """{"status":429,"accountSemantic":7}""",
            """{"status":429,"account_semantic":[]}""",
            """{"status":429,"resetAt":${now + 5_000},"retryAfterSecs":"bad"}""",
            """{"status":429,"resetAt":${now + 5_000},"accountSemantic":7}""",
            """{"status":429,"upstreamCode":null,"upstream_code":5}""",
            """{"status":429,"upstreamCode":5,"upstream_code":null}""",
            """{"status":429,"resetAt":${now + 1},"reset_at":${now + 2}}""",
            """{"status":429,"credentialScope":"api","credential_scope":"api"}""",
            """{"status":429,"accountSemantic":"quota_exhausted","account_semantic":"quota_exhausted"}""",
            """{"status":429,"retryAfterSecs":1,"retry_after_secs":1}""",
            """{"status":429,"retryAfterSecs":1,"retryAfter":1}""",
            """{"status":429,"retry_after_secs":1,"retryAfter":1}""",
        )
        for (payload in badPayloads) {
            assertNull(payload, decode(payload))
        }
    }
}
