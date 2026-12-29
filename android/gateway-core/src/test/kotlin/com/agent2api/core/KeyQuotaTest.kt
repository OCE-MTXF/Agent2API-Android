package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Behavior tests for the pure quota port (`api/quota.rs` v3.7.6). */
class KeyQuotaTest {

    // ---- aggregation -------------------------------------------------------

    @Test
    fun sumsCompatibleReadingsAndAppliesScope() {
        val accounts = listOf(
            account("a"),
            account("b"),
            account("c", enabled = false),
            account("x", provider = "other"),
        )
        val records = mapOf(
            "a" to record(reading(80.0, 100.0, "credits"), lastSuccessAt = 10),
            "b" to record(reading(70.0, 100.0, "credit"), lastSuccessAt = 20),
            "x" to record(reading(5.0, 10.0, "credits"), lastSuccessAt = 30),
        )

        val all = KeyQuota.build(accounts, records)
        assertEquals(listOf("demo", "other"), all.providers.keys.toList())
        val demo = all.providers.getValue("demo")
        assertEquals(150.0, demo.remaining!!, 1e-9)
        assertEquals(200.0, demo.total!!, 1e-9)
        assertEquals("积分", demo.unit)
        assertEquals(0.75, demo.ratio!!, 1e-9)
        assertEquals(20L, demo.updatedAt)
        assertEquals(2, demo.accounts)
        assertEquals(2, demo.accountsWithReading)
        assertFalse(demo.stale)
        assertEquals(5.0, all.providers.getValue("other").remaining!!, 1e-9)

        val scoped = KeyQuota.build(accounts, records) { provider, id ->
            provider == "demo" && id in setOf("a", "b")
        }
        assertEquals(setOf("demo"), scoped.providers.keys)
        assertEquals(2, scoped.providers.getValue("demo").accounts)
        assertEquals(150.0, scoped.providers.getValue("demo").remaining!!, 1e-9)
    }

    @Test
    fun incompleteAndMixedUnitReadingsHideSumsButRemainStale() {
        val accounts = listOf(account("a"), account("b"), account("c"))
        val records = mapOf(
            "a" to record(reading(1.0, 2.0, "credits"), error = "upstream exploded token=secret", lastSuccessAt = 10),
            "b" to record(reading(2.0, 4.0, "tokens"), lastSuccessAt = 20),
            "c" to record(jsonObject("available" to JsonNull, "unit" to JsonPrimitive("credits")), lastSuccessAt = 30),
        )

        val summary = KeyQuota.build(accounts, records).providers.getValue("demo")
        assertNull(summary.remaining)
        assertNull(summary.total)
        assertNull(summary.ratio)
        assertEquals("积分", summary.unit)
        assertEquals(20L, summary.updatedAt)
        assertEquals(3, summary.accounts)
        assertEquals(2, summary.accountsWithReading)
        assertTrue(summary.stale)
        assertFalse(KeyQuota.build(accounts, records).toJsonString().contains("token=secret"))
    }

    @Test
    fun totalRequiresSameUnambiguousNonRollingSource() {
        val withAvailable = jsonObject(
            "available" to JsonPrimitive(7.0),
            "quotaSources" to JsonArray(listOf(source(listOf("remaining" to JsonPrimitive(7.0), "total" to JsonPrimitive(10.0), "unit" to JsonPrimitive("credits"))))),
        )
        assertNull(QuotaUsage.primaryTotal(withAvailable))

        assertEquals(10.0, QuotaUsage.primaryTotal(reading(7.0, 10.0, "credits"))!!, 1e-9)
        assertNull(QuotaUsage.primaryTotal(reading(1.0, 0.0, "credits")))
        assertNull(QuotaUsage.primaryTotal(reading(1.0, 10.0, "credits", resetsAt = 100)))
        // An exact unit match (e.g. tokens/tokens) is comparable; a top-level unit
        // that disagrees with the account source is not.
        assertEquals(10.0, QuotaUsage.primaryTotal(reading(1.0, 10.0, "tokens"))!!, 1e-9)
        val mismatchedUnit = jsonObject(
            "unit" to JsonPrimitive("credits"),
            "quotaSources" to JsonArray(
                listOf(
                    source(
                        listOf(
                            "remaining" to JsonPrimitive(1.0),
                            "total" to JsonPrimitive(10.0),
                            "unit" to JsonPrimitive("tokens"),
                        ),
                    ),
                ),
            ),
        )
        assertNull(QuotaUsage.primaryTotal(mismatchedUnit))
        assertNull(
            QuotaUsage.primaryTotal(
                reading(2.0, 10.0, "credits"),
                QuotaUsage.Balance(3.0, "积分", false),
            ),
        )
        assertNull(QuotaUsage.primaryTotal(reading(7.0, 10.0, "credits", localOnly = true)))
        assertNull(QuotaUsage.primaryTotal(reading(7.0, 10.0, "credits", window = true)))

        val twoAccountSources = jsonObject(
            "unit" to JsonPrimitive("credits"),
            "quotaSources" to JsonArray(
                listOf(
                    source(listOf("remaining" to JsonPrimitive(7.0), "total" to JsonPrimitive(10.0))),
                    source(listOf("remaining" to JsonPrimitive(7.0), "total" to JsonPrimitive(10.0))),
                ),
            ),
        )
        assertNull(QuotaUsage.primaryTotal(twoAccountSources))

        val missingLabel = jsonObject(
            "unit" to JsonPrimitive("credits"),
            "quotaSources" to JsonArray(listOf(jsonObject("id" to JsonPrimitive("account"), "remaining" to JsonPrimitive(7.0), "total" to JsonPrimitive(10.0)))),
        )
        assertNull(QuotaUsage.primaryTotal(missingLabel))
    }

    @Test
    fun remainingCanExistWithoutInventedCapacity() {
        val usage = jsonObject(
            "quotaSources" to JsonArray(
                listOf(source(listOf("id" to JsonPrimitive("only-source"), "remaining" to JsonPrimitive(42.0), "unit" to JsonPrimitive("tokens")))),
            ),
        )
        val summary = KeyQuota.build(listOf(account("a")), mapOf("a" to record(usage, lastSuccessAt = 5)))
            .providers.getValue("demo")
        assertEquals(42.0, summary.remaining!!, 1e-9)
        assertNull(summary.total)
        assertNull(summary.ratio)
        assertEquals("tokens", summary.unit)
        assertEquals(1, summary.accounts)
        assertEquals(1, summary.accountsWithReading)
        assertFalse(summary.stale)
    }

    @Test
    fun excludesGuestsAndAccountsWithoutCredentialsOrEnabledFlag() {
        val accounts = listOf(
            account("a"),
            account("guest", isGuest = true),
            account("disabled", enabled = false),
            account("no-creds", hasCredentials = false),
        )
        val records = mapOf(
            "a" to record(reading(40.0, 100.0, "credits"), lastSuccessAt = 10),
            "guest" to record(reading(500.0, 1000.0, "credits"), lastSuccessAt = 10),
        )
        val summary = KeyQuota.build(accounts, records).providers.getValue("demo")
        assertEquals(1, summary.accounts)
        assertEquals(1, summary.accountsWithReading)
        assertEquals(40.0, summary.remaining!!, 1e-9)
        assertEquals(100.0, summary.total!!, 1e-9)
        assertEquals(0.4, summary.ratio!!, 1e-9)
        assertEquals(10L, summary.updatedAt)
        assertFalse(summary.stale)
    }

    @Test
    fun visibilityFilterRunsBeforeAggregation() {
        val accounts = listOf(account("a"), account("hidden", provider = "custom-hidden"))
        val records = mapOf(
            "a" to record(reading(1.0, 2.0, "credits"), lastSuccessAt = 1),
            "hidden" to record(reading(9.0, 10.0, "credits"), lastSuccessAt = 2),
        )
        val visible = KeyQuota.buildForRequest(accounts, records, isVisibleProvider = { it == "demo" })
        assertEquals(setOf("demo"), visible.providers.keys)
        assertEquals(1, visible.providers.getValue("demo").accounts)
        assertEquals(1.0, visible.providers.getValue("demo").remaining!!, 1e-9)
    }

    @Test
    fun staleCoversMissingRecordZeroTimestampConfigMismatchAndRetainedErrors() {
        val accounts = listOf(account("missing"), account("zero"), account("mismatch"), account("error"))
        val records = mapOf(
            "zero" to record(reading(1.0, 2.0, "credits"), lastSuccessAt = 0),
            "mismatch" to record(reading(3.0, 4.0, "credits"), lastSuccessAt = 10, queryConfig = "v2"),
            "error" to record(reading(5.0, 6.0, "credits"), error = "boom", lastSuccessAt = 20),
        )
        val summary = KeyQuota.build(accounts, records).providers.getValue("demo")
        assertEquals(4, summary.accounts)
        assertEquals(2, summary.accountsWithReading)
        assertNull(summary.remaining)
        assertTrue(summary.stale)

        val single = KeyQuota.build(listOf(account("mismatch")), records).providers.getValue("demo")
        assertTrue(single.stale)
        assertEquals(3.0, single.remaining!!, 1e-9)
        assertEquals(4.0, single.total!!, 1e-9)

        val errorOnly = KeyQuota.build(listOf(account("error")), records).providers.getValue("demo")
        assertTrue(errorOnly.stale)
        assertEquals(5.0, errorOnly.remaining!!, 1e-9)
    }

    @Test
    fun emptyQueryConfigNeverMismatches() {
        val account = account("a", usageConfigKey = null)
        val usage = reading(1.0, 2.0, "credits")
        val record = record(usage, lastSuccessAt = 1, queryConfig = "")
        val summary = KeyQuota.build(listOf(account), mapOf("a" to record)).providers.getValue("demo")
        assertFalse(summary.stale)
        assertEquals(1.0, summary.remaining!!, 1e-9)
    }

    @Test
    fun ratiosAreClampedAndUnknownUnitsDoNotCompare() {
        val usage = reading(150.0, 100.0, "credits")
        val clamped = KeyQuota.build(listOf(account("a")), mapOf("a" to record(usage, lastSuccessAt = 1)))
            .providers.getValue("demo")
        assertEquals(1.0, clamped.ratio!!, 1e-9)

        val unknown = reading(3.0, 4.0, "credits")
        val balance = QuotaUsage.Balance(3.0, "", false)
        assertNull(QuotaUsage.primaryTotal(unknown, balance))
    }

    @Test
    fun emptyAccountListProducesEmptyProvidersObject() {
        val json = KeyQuota.build(emptyList(), emptyMap()).toJson()
        assertEquals("{\"providers\":{}}", json.toString())
        assertEquals(emptyMap<String, JsonElement>(), json["providers"] as JsonObject)
    }

    @Test
    fun jsonAlwaysCarriesExplicitNullsAndNoPrivateFields() {
        val accounts = listOf(account("secret-account-a", provider = "demo"))
        val records = mapOf(
            "secret-account-a" to record(
                reading(1.0, 2.0, "credits"),
                error = "token=super-secret-token subscription=sub_secret",
                lastSuccessAt = 1,
            ),
        )
        val snapshot = KeyQuota.build(accounts, records)
        val summary = snapshot.providers.getValue("demo")
        val json = summary.toJson()
        assertEquals(
            setOf("remaining", "total", "unit", "ratio", "updatedAt", "accounts", "accountsWithReading", "stale"),
            json.keys,
        )
        val body = snapshot.toJsonString()
        listOf("secret-account-a", "super-secret-token", "sub_secret", "__account_name__").forEach {
            assertFalse("leaked $it in $body", body.contains(it))
        }

        val empty = KeyQuota.build(listOf(account("a")), emptyMap()).providers.getValue("demo")
        val emptyJson = empty.toJson()
        for (field in listOf("remaining", "total", "unit", "ratio", "updatedAt")) {
            assertEquals(JsonNull, emptyJson[field])
        }
    }

    @Test
    fun providerKeysAreSorted() {
        val accounts = listOf(
            account("z", provider = "zeta"),
            account("a", provider = "alpha"),
        )
        val records = mapOf(
            "z" to record(reading(1.0, 2.0, "credits"), lastSuccessAt = 1),
            "a" to record(reading(1.0, 2.0, "credits"), lastSuccessAt = 1),
        )
        assertEquals(listOf("alpha", "zeta"), KeyQuota.build(accounts, records).providers.keys.toList())
        assertEquals(listOf("alpha", "zeta"), KeyQuota.build(accounts, records).toJson()
            .getValue("providers").let { (it as JsonObject).keys.toList() })
    }

    // ---- extract_remaining -------------------------------------------------

    @Test
    fun explicitScalarFieldsWinAndExplicitNullDoesNotFallBack() {
        val totalLeft = jsonObject(
            "totalLeft" to JsonPrimitive(5.0),
            "available" to JsonPrimitive(9.0),
            "quotaSources" to JsonArray(listOf(source(listOf("remaining" to JsonPrimitive(1.0))))),
        )
        assertEquals(QuotaUsage.Remaining(5.0, false), QuotaUsage.extractRemaining(totalLeft))
        // No explicit unit anywhere: totalLeft defaults to credits ("积分").
        assertEquals("积分", QuotaUsage.extractUnit(totalLeft))

        val nullTotalLeft = jsonObject("totalLeft" to JsonNull, "available" to JsonPrimitive(9.0))
        assertEquals(QuotaUsage.Remaining(null, false), QuotaUsage.extractRemaining(nullTotalLeft))

        val available = jsonObject("available" to JsonPrimitive(9.0))
        assertEquals(QuotaUsage.Remaining(9.0, false), QuotaUsage.extractRemaining(available))
    }

    @Test
    fun unlimitedFlagsCoverTopLevelSourcesAndWindows() {
        assertEquals(QuotaUsage.Remaining(null, true), QuotaUsage.extractRemaining(jsonObject("unlimited" to JsonPrimitive(true))))
        assertEquals(
            QuotaUsage.Remaining(null, true),
            QuotaUsage.extractRemaining(reading(1.0, 2.0, unlimited = true)),
        )
        val singleSource = jsonObject(
            "quotaSources" to JsonArray(listOf(source(listOf("id" to JsonPrimitive("only"), "remaining" to JsonPrimitive(1.0), "unlimited" to JsonPrimitive(true))))),
        )
        assertEquals(QuotaUsage.Remaining(null, true), QuotaUsage.extractRemaining(singleSource))
        val window = jsonObject(
            "windows" to JsonArray(listOf(jsonObject("remaining" to JsonPrimitive(1.0), "unlimited" to JsonPrimitive(true)))),
        )
        assertEquals(QuotaUsage.Remaining(null, true), QuotaUsage.extractRemaining(window))

        // js_truthy: non-empty string "false" is truthy; numeric 0 is falsy.
        val stringFlag = jsonObject(
            "quotaSources" to JsonArray(listOf(source(listOf("unlimited" to JsonPrimitive("false"), "remaining" to JsonPrimitive(1.0))))),
        )
        assertEquals(QuotaUsage.Remaining(null, true), QuotaUsage.extractRemaining(stringFlag))
        val zeroFlag = jsonObject("unlimited" to JsonPrimitive(0), "totalLeft" to JsonPrimitive(5.0))
        assertEquals(QuotaUsage.Remaining(5.0, false), QuotaUsage.extractRemaining(zeroFlag))
    }

    @Test
    fun percentUnitsSuppressScalarReadings() {
        // Upstream order: explicit totalLeft/available return before the top-level
        // percent-unit gate, so a percent unit does not erase them.
        assertEquals(QuotaUsage.Remaining(5.0, false), QuotaUsage.extractRemaining(jsonObject("unit" to JsonPrimitive(" Percentage "), "totalLeft" to JsonPrimitive(5.0))))
        assertEquals(QuotaUsage.Remaining(5.0, false), QuotaUsage.extractRemaining(jsonObject("unit" to JsonPrimitive("%"), "available" to JsonPrimitive(5.0))))
        // The gate does apply once readings come from sources.
        val topPercent = jsonObject(
            "unit" to JsonPrimitive(" Percentage "),
            "quotaSources" to JsonArray(listOf(source(listOf("remaining" to JsonPrimitive(5.0))))),
        )
        assertEquals(QuotaUsage.Remaining(null, false), QuotaUsage.extractRemaining(topPercent))
        val accountPercent = jsonObject(
            "quotaSources" to JsonArray(listOf(source(listOf("unit" to JsonPrimitive("percent"), "remaining" to JsonPrimitive(50.0))))),
        )
        assertEquals(QuotaUsage.Remaining(null, false), QuotaUsage.extractRemaining(accountPercent))
    }

    @Test
    fun accountSourceIgnoresRollingButSingleSourceDoesNot() {
        assertEquals(
            QuotaUsage.Remaining(7.0, false),
            QuotaUsage.extractRemaining(reading(7.0, 10.0, "credits", resetsAt = 100)),
        )
        val rollingSingle = jsonObject(
            "quotaSources" to JsonArray(listOf(source(listOf("id" to JsonPrimitive("only"), "remaining" to JsonPrimitive(7.0), "resetsAt" to JsonPrimitive(100))))),
        )
        assertEquals(QuotaUsage.Remaining(null, false), QuotaUsage.extractRemaining(rollingSingle))
        val nonRollingSingle = jsonObject(
            "quotaSources" to JsonArray(listOf(source(listOf("id" to JsonPrimitive("only"), "remaining" to JsonPrimitive(7.0), "resetsAt" to JsonPrimitive(0))))),
        )
        assertEquals(QuotaUsage.Remaining(7.0, false), QuotaUsage.extractRemaining(nonRollingSingle))
    }

    @Test
    fun localOnlyAndLocalEstimateSourcesAreIgnoredForScalarReadings() {
        val local = jsonObject(
            "quotaSources" to JsonArray(
                listOf(
                    source(listOf("remaining" to JsonPrimitive(9.0), "localOnly" to JsonPrimitive(true))),
                    source(listOf("id" to JsonPrimitive("estimate"), "remaining" to JsonPrimitive(8.0), "localEstimate" to JsonPrimitive(true))),
                ),
            ),
        )
        assertEquals(QuotaUsage.Remaining(null, false), QuotaUsage.extractRemaining(local))
        // A string "true" is not a JSON boolean, so it is not filtered.
        val stringFlag = jsonObject(
            "quotaSources" to JsonArray(listOf(source(listOf("localOnly" to JsonPrimitive("true"), "remaining" to JsonPrimitive(9.0))))),
        )
        assertEquals(9.0, QuotaUsage.extractRemaining(stringFlag).remaining)
    }

    @Test
    fun stringNumbersAreAcceptedButNonFiniteOnesAreNot() {
        val stringNumber = jsonObject(
            "quotaSources" to JsonArray(listOf(source(listOf("remaining" to JsonPrimitive(" 12.5 "), "unit" to JsonPrimitive("credits"))))),
        )
        assertEquals(12.5, QuotaUsage.extractRemaining(stringNumber).remaining!!, 1e-9)
        for (raw in listOf("Infinity", "NaN", "-Infinity", "not-a-number")) {
            val usage = jsonObject(
                "quotaSources" to JsonArray(listOf(source(listOf("remaining" to JsonPrimitive(raw), "unit" to JsonPrimitive("credits"))))),
            )
            assertNull("raw=$raw", QuotaUsage.extractRemaining(usage).remaining)
        }
        val booleanRemaining = jsonObject("quotaSources" to JsonArray(listOf(source(listOf("remaining" to JsonPrimitive(true))))))
        assertNull(QuotaUsage.extractRemaining(booleanRemaining).remaining)
    }

    @Test
    fun windowFallbackHandlesSingleScalarWindowsOnly() {
        val single = jsonObject(
            "windows" to JsonArray(
                listOf(
                    jsonObject("remaining" to JsonPrimitive(30.0), "unit" to JsonPrimitive("requests")),
                    jsonObject("aside" to JsonPrimitive(true), "remaining" to JsonPrimitive(99.0)),
                ),
            ),
        )
        assertEquals(QuotaUsage.Remaining(30.0, false), QuotaUsage.extractRemaining(single))
        assertEquals("requests", QuotaUsage.extractUnit(single))

        val balanceFallback = jsonObject("windows" to JsonArray(listOf(jsonObject("balance" to JsonPrimitive(25.0)))))
        assertEquals(QuotaUsage.Remaining(25.0, false), QuotaUsage.extractRemaining(balanceFallback))

        for (window in listOf(
            jsonObject("remaining" to JsonPrimitive(30.0), "group" to JsonPrimitive("g")),
            jsonObject("remaining" to JsonPrimitive(30.0), "window" to JsonPrimitive("monthly")),
            jsonObject("remaining" to JsonPrimitive(30.0), "remainingPercent" to JsonPrimitive(40.0)),
            jsonObject("remaining" to JsonPrimitive(30.0), "resetsAt" to JsonPrimitive(100)),
        )) {
            val usage = jsonObject("windows" to JsonArray(listOf(window)))
            assertNull(QuotaUsage.extractRemaining(usage).remaining)
        }

        val twoPrimary = jsonObject(
            "windows" to JsonArray(listOf(jsonObject("remaining" to JsonPrimitive(1.0)), jsonObject("remaining" to JsonPrimitive(2.0)))),
        )
        assertNull(QuotaUsage.extractRemaining(twoPrimary).remaining)
    }

    @Test
    fun extractUnitPrecedenceMatchesUpstream() {
        assertEquals("CREDITS", QuotaUsage.extractUnit(jsonObject("unit" to JsonPrimitive(" CREDITS "))))
        assertEquals("tokens", QuotaUsage.extractUnit(reading(1.0, 2.0, "tokens")))
        val single = jsonObject(
            "quotaSources" to JsonArray(listOf(source(listOf("id" to JsonPrimitive("only"), "unit" to JsonPrimitive("requests"), "remaining" to JsonPrimitive(1.0))))),
        )
        assertEquals("requests", QuotaUsage.extractUnit(single))
        val window = jsonObject(
            "windows" to JsonArray(listOf(jsonObject("remaining" to JsonPrimitive(1.0), "unit" to JsonPrimitive("usd")))),
        )
        assertEquals("usd", QuotaUsage.extractUnit(window))
        assertEquals("积分", QuotaUsage.extractUnit(jsonObject("totalLeft" to JsonPrimitive(1.0))))

        // Window unit is only consulted when there are no usable sources at all.
        val multiSourceWithWindow = jsonObject(
            "quotaSources" to JsonArray(
                listOf(
                    source(listOf("remaining" to JsonPrimitive(1.0)), id = "a"),
                    source(listOf("remaining" to JsonPrimitive(2.0)), id = "b"),
                ),
            ),
            "windows" to JsonArray(listOf(jsonObject("remaining" to JsonPrimitive(1.0), "unit" to JsonPrimitive("usd")))),
        )
        assertEquals("", QuotaUsage.extractUnit(multiSourceWithWindow))
    }

    @Test
    fun balanceNormalizesCreditsAndRejectsPercentOrEmptyUnits() {
        assertEquals("积分", QuotaUsage.balance(reading(1.0, 2.0, "credit")).unit)
        assertEquals("积分", QuotaUsage.balance(reading(1.0, 2.0, "CREDITS")).unit)
        assertEquals(1.0, QuotaUsage.balance(reading(1.0, 2.0, "credits")).comparable()!!, 1e-9)
        assertNull(QuotaUsage.Balance(1.0, "", false).comparable())
        assertNull(QuotaUsage.Balance(1.0, "%", false).comparable())
        assertNull(QuotaUsage.Balance(null, "credits", false).comparable())
        assertNull(QuotaUsage.Balance(1.0, "credits", true).comparable())
        assertNull(QuotaUsage.Balance(Double.NaN, "credits", false).comparable())
        // AccountSortBalance::comparable only special-cases the literal "%".
        assertEquals(1.0, QuotaUsage.Balance(1.0, "percent", false).comparable()!!, 1e-9)
    }

    // ---- strict QuotaSource parsing ---------------------------------------

    @Test
    fun parseSourcesRequiresIdAndLabelAndTypedFields() {
        assertEquals(0, QuotaUsage.parseSources(jsonObject("quotaSources" to JsonPrimitive("nope"))).size)

        val missingLabel = jsonObject(
            "quotaSources" to JsonArray(listOf(jsonObject("id" to JsonPrimitive("a"), "remaining" to JsonPrimitive(1.0)))),
        )
        assertEquals(0, QuotaUsage.parseSources(missingLabel).size)

        val emptyLabel = jsonObject(
            "quotaSources" to JsonArray(listOf(jsonObject("id" to JsonPrimitive("a"), "label" to JsonPrimitive("")))),
        )
        assertEquals(1, QuotaUsage.parseSources(emptyLabel).size)

        val wrongUsedType = jsonObject(
            "quotaSources" to JsonArray(listOf(jsonObject("id" to JsonPrimitive("a"), "label" to JsonPrimitive("A"), "used" to JsonPrimitive("3")))),
        )
        assertEquals(0, QuotaUsage.parseSources(wrongUsedType).size)

        val wrongModels = jsonObject(
            "quotaSources" to JsonArray(listOf(jsonObject("id" to JsonPrimitive("a"), "label" to JsonPrimitive("A"), "models" to JsonArray(listOf(JsonPrimitive(1)))))),
        )
        assertEquals(0, QuotaUsage.parseSources(wrongModels).size)

        val badWindow = jsonObject(
            "quotaSources" to JsonArray(listOf(jsonObject("id" to JsonPrimitive("a"), "label" to JsonPrimitive("A"), "window" to JsonPrimitive(1)))),
        )
        assertEquals(0, QuotaUsage.parseSources(badWindow).size)

        val nullLabels = jsonObject("quotaSources" to JsonArray(listOf(jsonObject("id" to JsonPrimitive("a"), "label" to JsonNull))))
        assertEquals(0, QuotaUsage.parseSources(nullLabels).size)
    }

    @Test
    fun parseSourcesAcceptsUnknownFieldsAndNullOptions() {
        val usage = jsonObject(
            "quotaSources" to JsonArray(
                listOf(
                    jsonObject(
                        "id" to JsonPrimitive("account"),
                        "label" to JsonPrimitive("Account"),
                        "remaining" to JsonNull,
                        "total" to JsonPrimitive(10),
                        "resetsAt" to JsonPrimitive(7),
                        "window" to JsonObject(emptyMap()),
                        "futureField" to JsonPrimitive("ignored"),
                    ),
                ),
            ),
        )
        val source = QuotaUsage.parseSources(usage).single()
        assertEquals("account", source.id)
        assertNull(source.remaining)
        assertEquals(10.0, source.total!!, 1e-9)
        assertEquals(7L, source.resetsAt)
        assertTrue(source.hasWindow)
    }

    @Test
    fun parseSourcesEnforcesIdByteLength() {
        val ok = "a".repeat(512)
        val tooLong = "a".repeat(513)
        val usage = jsonObject(
            "quotaSources" to JsonArray(
                listOf(
                    jsonObject("id" to JsonPrimitive(ok), "label" to JsonPrimitive("A")),
                    jsonObject("id" to JsonPrimitive(tooLong), "label" to JsonPrimitive("B")),
                ),
            ),
        )
        assertEquals(listOf(ok), QuotaUsage.parseSources(usage).map { it.id })
    }

    @Test
    fun primaryTotalRejectsWindowedAndLocalAccountSources() {
        val windowed = jsonObject(
            "unit" to JsonPrimitive("credits"),
            "quotaSources" to JsonArray(listOf(source(listOf("remaining" to JsonPrimitive(7.0), "total" to JsonPrimitive(10.0), "window" to JsonObject(emptyMap()))))),
        )
        assertNull(QuotaUsage.primaryTotal(windowed))

        val local = jsonObject(
            "unit" to JsonPrimitive("credits"),
            "quotaSources" to JsonArray(listOf(source(listOf("remaining" to JsonPrimitive(7.0), "total" to JsonPrimitive(10.0), "localEstimate" to JsonPrimitive(true))))),
        )
        assertNull(QuotaUsage.primaryTotal(local))

        val creditAlias = jsonObject(
            "unit" to JsonPrimitive("credits"),
            "quotaSources" to JsonArray(listOf(source(listOf("remaining" to JsonPrimitive(7.0), "total" to JsonPrimitive(10.0), "unit" to JsonPrimitive("CREDIT"))))),
        )
        assertEquals(10.0, QuotaUsage.primaryTotal(creditAlias)!!, 1e-9)
    }

    // ---- endpoint setting / gate / ordering --------------------------------

    @Test
    fun parsesOnlyStrictJsonBooleans() {
        assertEquals(QuotaSettingParse.Valid(true), KeyQuota.parseSetting(jsonObject("quotaApiEnabled" to JsonPrimitive(true))))
        assertEquals(QuotaSettingParse.Valid(false), KeyQuota.parseSetting(jsonObject("quotaApiEnabled" to JsonPrimitive(false))))

        for (body in listOf(
            jsonObject(),
            jsonObject("quotaApiEnabled" to JsonNull),
            jsonObject("quotaApiEnabled" to JsonPrimitive("true")),
            jsonObject("quotaApiEnabled" to JsonPrimitive(1)),
            jsonObject("quotaApiEnabled" to JsonObject(emptyMap())),
        )) {
            assertEquals(
                QuotaSettingParse.Invalid(KeyQuota.INVALID_SETTING_MESSAGE),
                KeyQuota.parseSetting(body),
            )
        }
    }

    @Test
    fun settingEnvelopeAndErrorsMatchUpstream() {
        assertEquals(
            jsonObject("quotaApiEnabled" to JsonPrimitive(true)),
            KeyQuota.readSetting(true),
        )
        val disabled = KeyQuota.disabledError()
        assertEquals(403, disabled.status)
        assertEquals(KeyQuota.DISABLED_CODE, disabled.code)
        assertEquals(KeyQuota.DISABLED_MESSAGE, disabled.message)
        assertEquals(400, KeyQuota.invalidSettingError().status)

        KeyQuota.checkEnabled(true)
        val thrown = expectThrows<GatewayError> { KeyQuota.checkEnabled(false) }
        assertEquals(403, thrown.status)
        assertEquals(KeyQuota.DISABLED_CODE, thrown.code)
    }

    @Test
    fun serveAuthenticatesBeforeCheckingTheGate() {
        var authCalls = 0
        var respondCalls = 0
        val authFailure = GatewayError(401, "missing key")
        val thrown = expectThrows<GatewayError> {
            KeyQuota.serve(
                enabled = false,
                authenticate = {
                    authCalls += 1
                    throw authFailure
                },
                respond = {
                    respondCalls += 1
                    JsonObject(emptyMap())
                },
            )
        }
        assertEquals(401, thrown.status)
        assertEquals(1, authCalls)
        assertEquals(0, respondCalls)

        val disabled = expectThrows<GatewayError> {
            KeyQuota.serve(enabled = false, authenticate = { "access" }, respond = {
                respondCalls += 1
                JsonObject(emptyMap())
            })
        }
        assertEquals(KeyQuota.DISABLED_CODE, disabled.code)
        assertEquals(0, respondCalls)

        val body = KeyQuota.serve(enabled = true, authenticate = { "access" }, respond = { access ->
            assertEquals("access", access)
            jsonObject("ok" to JsonPrimitive(true))
        })
        assertEquals(jsonObject("ok" to JsonPrimitive(true)), body)
    }

    // ---- fixtures ----------------------------------------------------------

    private fun account(
        id: String,
        provider: String = "demo",
        enabled: Boolean = true,
        hasCredentials: Boolean = true,
        isGuest: Boolean = false,
        usageConfigKey: String? = "v1",
    ) = QuotaAccount(id, provider, enabled, hasCredentials, isGuest, usageConfigKey)

    private fun record(
        usage: JsonObject? = null,
        error: String? = null,
        lastSuccessAt: Long = 10L,
        queryConfig: String = "v1",
    ) = QuotaUsageRecord(usage, error, lastSuccessAt, queryConfig)

    private fun jsonObject(vararg pairs: Pair<String, JsonElement>): JsonObject = JsonObject(pairs.toMap())

    private fun source(fields: List<Pair<String, JsonElement>>, id: String = "account"): JsonObject {
        val base = listOf("id" to JsonPrimitive(id), "label" to JsonPrimitive("Account"))
        return JsonObject((base + fields).toMap())
    }

    private fun reading(
        remaining: Double?,
        total: Double?,
        unit: String = "credits",
        resetsAt: Long? = null,
        unlimited: Boolean? = null,
        localOnly: Boolean? = null,
        window: Boolean = false,
    ): JsonObject = jsonObject(
        "quotaSources" to JsonArray(
            listOf(
                source(
                    buildList {
                        add("remaining" to (remaining?.let { JsonPrimitive(it) } ?: JsonNull))
                        add("total" to (total?.let { JsonPrimitive(it) } ?: JsonNull))
                        add("unit" to JsonPrimitive(unit))
                        if (resetsAt != null) add("resetsAt" to JsonPrimitive(resetsAt))
                        if (unlimited != null) add("unlimited" to JsonPrimitive(unlimited))
                        if (localOnly != null) add("localOnly" to JsonPrimitive(localOnly))
                        if (window) add("window" to JsonObject(emptyMap()))
                    },
                ),
            ),
        ),
    )

    private inline fun <reified T : Throwable> expectThrows(block: () -> Unit): T {
        try {
            block()
        } catch (thrown: Throwable) {
            if (thrown is T) return thrown
            throw thrown
        }
        fail("expected ${T::class.java.simpleName}")
        throw IllegalStateException("unreachable")
    }
}
