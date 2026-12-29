package com.agent2api.core.quota

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 纯逻辑对照测试：每条断言对应上游 v3.7.6 `api/quota.rs` build_quota / primary_total 的
 * 一个语义，或 `usage_records.rs` extract_remaining/extract_unit 的一条口径。
 */
class QuotaApiReadModelTest {

    // ---------- 上游测试同款夹具 ----------

    private fun account(id: String, provider: String): JsonObject = buildJsonObject {
        put("id", id)
        put("provider", provider)
        put("enabled", true)
        put("hasCredentials", true)
        put("usageConfigKey", "v1")
    }

    private fun record(usage: JsonObject, at: Long, error: String? = null): QuotaApiReadModel.UsageRecord =
        QuotaApiReadModel.UsageRecord(usage = usage, error = error, lastSuccessAt = at, queryConfig = "v1")

    private fun reading(value: Double, total: Double?, unit: String): JsonObject = buildJsonObject {
        put("quotaSources", buildJsonArray {
            add(buildJsonObject {
                put("id", "account")
                put("label", "Account")
                put("remaining", value)
                total?.let { put("total", it) }
                put("unit", unit)
            })
        })
    }

    private fun quotaOf(body: JsonObject, provider: String): JsonObject =
        ((body["providers"] as? JsonObject)?.get(provider) as? JsonObject)
            ?: JsonObject(emptyMap())

    private fun field(quota: JsonObject, key: String): JsonPrimitive? = quota[key] as? JsonPrimitive

    private fun number(quota: JsonObject, key: String): Double? = field(quota, key)?.content?.toDoubleOrNull()

    // ---------- 聚合主路径 ----------

    @Test
    fun sumsOnlyCompatibleCompleteReadingsAndScopesAccounts() {
        val accounts = listOf(
            account("a", "demo"),
            account("b", "demo"),
            account("other", "other"),
            account("disabled", "demo").let { JsonObject(it + ("enabled" to JsonPrimitive(false))) },
        )
        val records = mapOf(
            "a" to record(reading(80.0, 100.0, "credits"), 10),
            "b" to record(reading(70.0, 100.0, "credit"), 20),
            "other" to record(
                buildJsonObject {
                    put("available", 999)
                    put("unit", "credits")
                    put("name", "__account_name__")
                    put("subscriptionId", "__subscription_id__")
                    put("token", "__api_token__")
                },
                30,
            ),
            "disabled" to record(reading(1000.0, 1000.0, "credits"), 40),
        )
        val scope = QuotaApiReadModel.scopeOf(listOf("demo"), listOf("a", "b"))
        val body = QuotaApiReadModel.buildQuota(accounts, records, scope).toJson()

        val demo = quotaOf(body, "demo")
        assertEquals(150.0, number(demo, "remaining")!!, 0.0)
        assertEquals(200.0, number(demo, "total")!!, 0.0)
        assertEquals(0.75, field(demo, "ratio")!!.content.toDouble(), 0.0)
        assertEquals("积分", field(demo, "unit")!!.content)
        assertEquals(20L, field(demo, "updatedAt")!!.content.toLong())
        assertEquals(2, field(demo, "accounts")!!.content.toInt())
        assertEquals(2, field(demo, "accountsWithReading")!!.content.toInt())
        assertEquals(false, field(demo, "stale")!!.content.toBoolean())
        assertNull((body["providers"] as JsonObject)["other"])
        val text = body.toString()
        for (marker in listOf("a", "other", "disabled", "__account_name__", "__subscription_id__", "__api_token__")) {
            assertFalse("leaked $marker", text.contains("\"$marker\""))
        }
    }

    @Test
    fun incompleteOrMixedUnitsDoNotBecomePartialTotals() {
        val accounts = listOf(
            account("a", "demo"),
            account("b", "demo"),
            account("c", "demo"),
        )
        val records = mapOf(
            "a" to record(reading(1.0, 2.0, "credits"), 10, error = "upstream private diagnostic"),
            "b" to record(reading(2.0, 4.0, "tokens"), 20),
            "c" to record(buildJsonObject { put("available", JsonNull); put("unit", "credits") }, 30),
        )
        val body = QuotaApiReadModel.buildQuota(accounts, records, null).toJson()
        val demo = quotaOf(body, "demo")
        assertTrue(demo["remaining"] is JsonNull)
        assertTrue(demo["total"] is JsonNull)
        assertTrue(demo["ratio"] is JsonNull)
        assertEquals(3, field(demo, "accounts")!!.content.toInt())
        assertEquals(2, field(demo, "accountsWithReading")!!.content.toInt())
        assertEquals(true, field(demo, "stale")!!.content.toBoolean())
        assertFalse(body.toString().contains("upstream private diagnostic"))
    }

    @Test
    fun totalRequiresTheSameUnambiguousNonRollingSource() {
        val packShape = buildJsonObject {
            put("available", 7)
            put("unit", "credits")
            put("quotaSources", buildJsonArray {
                add(buildJsonObject {
                    put("id", "account"); put("label", "Account")
                    put("remaining", 7); put("total", 10); put("unit", "credits")
                })
            })
        }
        assertNull(QuotaApiReadModel.primaryTotal(packShape, QuotaApiReadModel.QuotaApiBalance.fromUsage(packShape)))

        val zeroCapacity = reading(1.0, 0.0, "credits")
        assertNull(QuotaApiReadModel.primaryTotal(zeroCapacity, QuotaApiReadModel.QuotaApiBalance.fromUsage(zeroCapacity)))

        val rolling = buildJsonObject {
            put("quotaSources", buildJsonArray {
                add(buildJsonObject {
                    put("id", "account"); put("label", "Account")
                    put("remaining", 1); put("total", 2); put("unit", "credits"); put("resetsAt", 100)
                })
            })
        }
        assertNull(QuotaApiReadModel.primaryTotal(rolling, QuotaApiReadModel.QuotaApiBalance.fromUsage(rolling)))

        val ambiguous = buildJsonObject {
            put("quotaSources", buildJsonArray {
                add(buildJsonObject {
                    put("id", "account"); put("label", "Account")
                    put("remaining", 1); put("total", 2); put("unit", "credits")
                })
                add(buildJsonObject {
                    put("id", "account"); put("label", "Account")
                    put("remaining", 1); put("total", 3); put("unit", "credits")
                })
            })
        }
        assertNull(QuotaApiReadModel.primaryTotal(ambiguous, QuotaApiReadModel.QuotaApiBalance.fromUsage(ambiguous)))

        val plain = reading(7.0, 10.0, "credits")
        assertEquals(10.0, QuotaApiReadModel.primaryTotal(plain, QuotaApiReadModel.QuotaApiBalance.fromUsage(plain))!!, 0.0)
    }

    @Test
    fun remainingCanExistWithoutAnInventedCapacity() {
        val accounts = listOf(account("a", "demo"))
        val usage = buildJsonObject {
            put("quotaSources", buildJsonArray {
                add(buildJsonObject {
                    put("id", "only-source"); put("remaining", 42); put("unit", "tokens")
                })
            })
        }
        val body = QuotaApiReadModel.buildQuota(accounts, mapOf("a" to record(usage, 10)), null).toJson()
        val demo = quotaOf(body, "demo")
        assertEquals(42.0, number(demo, "remaining")!!, 0.0)
        assertTrue(demo["total"] is JsonNull)
        assertTrue(demo["ratio"] is JsonNull)
    }

    @Test
    fun excludesGuestAccountsFromPublicSnapshot() {
        val guest = JsonObject(account("guest-acc", "demo") + ("isGuest" to JsonPrimitive(true)))
        val regular = account("regular-acc", "demo")
        val records = mapOf(
            "guest-acc" to record(reading(500.0, 500.0, "credits"), 10),
            "regular-acc" to record(reading(40.0, 100.0, "credits"), 20),
        )
        val body = QuotaApiReadModel.buildQuota(listOf(regular, guest), records, null).toJson()
        val demo = quotaOf(body, "demo")
        assertEquals(1, field(demo, "accounts")!!.content.toInt())
        assertEquals(1, field(demo, "accountsWithReading")!!.content.toInt())
        assertEquals(40.0, number(demo, "remaining")!!, 0.0)
        assertEquals(100.0, number(demo, "total")!!, 0.0)
        assertEquals(0.4, field(demo, "ratio")!!.content.toDouble(), 0.0)
    }

    @Test
    fun missingRecordStalesWithoutReadings() {
        val body = QuotaApiReadModel.buildQuota(listOf(account("a", "demo")), emptyMap(), null).toJson()
        val demo = quotaOf(body, "demo")
        assertEquals(1, field(demo, "accounts")!!.content.toInt())
        assertEquals(0, field(demo, "accountsWithReading")!!.content.toInt())
        assertEquals(true, field(demo, "stale")!!.content.toBoolean())
        assertTrue(demo["remaining"] is JsonNull)
        assertTrue(demo["updatedAt"] is JsonNull)
        assertTrue(demo["unit"] is JsonNull)
    }

    @Test
    fun usageQueryConfigFingerprintChangeStales() {
        val staleRecord = record(reading(50.0, 100.0, "credits"), 10).copy(queryConfig = "v0")
        val staleBody = QuotaApiReadModel.buildQuota(listOf(account("a", "demo")), mapOf("a" to staleRecord), null).toJson()
        val staleQuota = quotaOf(staleBody, "demo")
        assertEquals(true, field(staleQuota, "stale")!!.content.toBoolean())
        // 读数本身仍有效：照常计入 sum 与 updatedAt，只是标记 stale。
        assertEquals(50.0, number(staleQuota, "remaining")!!, 0.0)
        assertEquals(1, field(staleQuota, "accountsWithReading")!!.content.toInt())

        val freshBody = QuotaApiReadModel.buildQuota(listOf(account("a", "demo")), mapOf("a" to record(reading(50.0, 100.0, "credits"), 10)), null).toJson()
        assertEquals(false, field(quotaOf(freshBody, "demo"), "stale")!!.content.toBoolean())
    }

    @Test
    fun mixedUnitsKeepFirstUnitButBlockRemainingSum() {
        val accounts = listOf(account("a", "demo"), account("b", "demo"))
        val records = mapOf(
            "a" to record(reading(1.0, 2.0, "tokens"), 10),
            "b" to record(reading(3.0, 4.0, "credits"), 20),
        )
        val body = QuotaApiReadModel.buildQuota(accounts, records, null).toJson()
        val demo = quotaOf(body, "demo")
        assertTrue(demo["remaining"] is JsonNull)
        assertEquals("tokens", field(demo, "unit")!!.content)
        assertEquals(2, field(demo, "accountsWithReading")!!.content.toInt())
        assertEquals(false, field(demo, "stale")!!.content.toBoolean())
    }

    @Test
    fun ratioClampsIntoZeroOne() {
        val records = mapOf("a" to record(reading(150.0, 100.0, "credits"), 10))
        val body = QuotaApiReadModel.buildQuota(listOf(account("a", "demo")), records, null).toJson()
        assertEquals(1.0, field(quotaOf(body, "demo"), "ratio")!!.content.toDouble(), 0.0)
    }

    @Test
    fun literalPercentUnitsAndUnlimitedBalancesAreNotComparable() {
        val percent = buildJsonObject { put("available", 50); put("unit", "%") }
        val percentBody = QuotaApiReadModel.buildQuota(listOf(account("a", "demo")), mapOf("a" to record(percent, 10)), null).toJson()
        val percentQuota = quotaOf(percentBody, "demo")
        assertEquals(1, field(percentQuota, "accounts")!!.content.toInt())
        assertEquals(0, field(percentQuota, "accountsWithReading")!!.content.toInt())
        assertEquals(true, field(percentQuota, "stale")!!.content.toBoolean())

        val unlimited = buildJsonObject { put("unlimited", true); put("available", 999); put("unit", "credits") }
        val unlimitedBody = QuotaApiReadModel.buildQuota(listOf(account("a", "demo")), mapOf("a" to record(unlimited, 10)), null).toJson()
        assertEquals(0, field(quotaOf(unlimitedBody, "demo"), "accountsWithReading")!!.content.toInt())
    }

    @Test
    fun lastSuccessAtZeroIsStaleEvenWithUsage() {
        val body = QuotaApiReadModel.buildQuota(
            listOf(account("a", "demo")),
            mapOf("a" to record(reading(50.0, 100.0, "credits"), 0)),
            null,
        ).toJson()
        val demo = quotaOf(body, "demo")
        assertEquals(0, field(demo, "accountsWithReading")!!.content.toInt())
        assertEquals(true, field(demo, "stale")!!.content.toBoolean())
    }

    @Test
    fun updatedAtIsMaxLastSuccess() {
        val accounts = listOf(account("a", "demo"), account("b", "demo"))
        val records = mapOf(
            "a" to record(reading(1.0, 2.0, "credits"), 300),
            "b" to record(reading(1.0, 2.0, "credits"), 700),
        )
        val body = QuotaApiReadModel.buildQuota(accounts, records, null).toJson()
        assertEquals(700L, field(quotaOf(body, "demo"), "updatedAt")!!.content.toLong())
    }

    @Test
    fun providersAreSortedByProviderId() {
        val accounts = listOf(account("z", "zeta"), account("w", "workbuddy"))
        val records = mapOf(
            "z" to record(reading(1.0, 2.0, "credits"), 10),
            "w" to record(reading(1.0, 2.0, "credits"), 10),
        )
        val body = QuotaApiReadModel.buildQuota(accounts, records, null).toJson()
        assertEquals(listOf("workbuddy", "zeta"), (body["providers"] as JsonObject).keys.toList())
    }

    @Test
    fun missingProviderFallsBackToUpstreamDefault() {
        val noProvider = JsonObject(account("a", "x").toMap() - "provider")
        val body = QuotaApiReadModel.buildQuota(
            listOf(noProvider),
            mapOf("a" to record(reading(1.0, 2.0, "credits"), 10)),
            null,
        ).toJson()
        assertTrue((body["providers"] as JsonObject).containsKey("workbuddy"))
    }

    // ---------- scope 语义 ----------

    @Test
    fun denyListScopeExcludesListedEntries() {
        val accounts = listOf(account("a", "demo"), account("b", "demo"))
        val records = mapOf(
            "a" to record(reading(1.0, 2.0, "credits"), 10),
            "b" to record(reading(1.0, 2.0, "credits"), 10),
        )
        val scope = QuotaApiReadModel.scopeOf(emptyList(), listOf("b"), accountMode = QuotaApiReadModel.ListMode.DENY)
        val body = QuotaApiReadModel.buildQuota(accounts, records, scope).toJson()
        assertEquals(1, field(quotaOf(body, "demo"), "accounts")!!.content.toInt())
        assertEquals(2.0, number(quotaOf(body, "demo"), "total")!!, 0.0)
    }

    @Test
    fun providerScopeIsCaseInsensitiveButAccountsAreExact() {
        val scope = QuotaApiReadModel.scopeOf(listOf(" DEMO "), listOf("A"))
        assertTrue(scope.allowsProvider("Demo"))
        assertFalse(scope.allowsProvider("other"))
        assertTrue(scope.allowsAccount("A"))
        assertFalse(scope.allowsAccount("a"))
    }

    // ---------- 余额提取口径（extract_remaining / extract_unit） ----------

    @Test
    fun totalLeftShapeDefaultsUnitToJiFen() {
        val usage = buildJsonObject { put("totalLeft", 12.5) }
        val balance = QuotaApiReadModel.QuotaApiBalance.fromUsage(usage)
        assertEquals(12.5, balance.remaining!!, 0.0)
        assertEquals("积分", balance.unit)
        assertFalse(balance.unlimited)
    }

    @Test
    fun creditAliasesNormalizeToJiFen() {
        for (raw in listOf("credit", "credits", "CREDIT", "Credits")) {
            val usage = buildJsonObject { put("available", 5.0); put("unit", raw) }
            assertEquals("积分", QuotaApiReadModel.QuotaApiBalance.fromUsage(usage).unit)
        }
        val other = buildJsonObject { put("available", 5.0); put("unit", "tokens") }
        assertEquals("tokens", QuotaApiReadModel.QuotaApiBalance.fromUsage(other).unit)
    }

    @Test
    fun explicitNullAvailableIsRespectedNotBypassed() {
        val usage = buildJsonObject { put("available", JsonNull); put("unit", "credits") }
        assertNull(QuotaApiReadModel.QuotaApiBalance.fromUsage(usage).comparable())
    }

    @Test
    fun numericStringReadingsAreAccepted() {
        val usage = buildJsonObject { put("available", "7.5"); put("unit", "credits") }
        assertEquals(7.5, QuotaApiReadModel.QuotaApiBalance.fromUsage(usage).remaining!!, 0.0)
    }

    @Test
    fun accountSourceUnitUsedWhenTopLevelMissing() {
        val usage = buildJsonObject {
            put("quotaSources", buildJsonArray {
                add(buildJsonObject { put("id", "account"); put("unit", "USD"); put("remaining", 3.0) })
            })
        }
        assertEquals("USD", QuotaApiReadModel.extractUnit(usage))
    }

    @Test
    fun onlyLiteralPercentUnitIsExcludedFromComparableBalance() {
        val percent = buildJsonObject { put("available", 50); put("unit", "%") }
        assertNull(QuotaApiReadModel.QuotaApiBalance.fromUsage(percent).comparable())
        val word = buildJsonObject { put("available", 50); put("unit", "percent") }
        assertEquals(50.0, QuotaApiReadModel.QuotaApiBalance.fromUsage(word).comparable()!!, 0.0)
    }

    @Test
    fun percentUnitUsageHasNoComparableReading() {
        val usage = buildJsonObject { put("remainingPercent", 42.0); put("unit", "percent") }
        val balance = QuotaApiReadModel.QuotaApiBalance.fromUsage(usage)
        assertNull(balance.comparable())
    }

    // ---------- quotaSources 严格解析（serde 口径） ----------

    @Test
    fun quotaSourceRowsWithoutRequiredStringFieldsAreDropped() {
        val usage = buildJsonObject {
            put("quotaSources", buildJsonArray {
                add(buildJsonObject { put("id", "account"); put("remaining", 1) }) // 缺 label → 整行丢弃
                add(buildJsonObject { put("label", "L"); put("remaining", 1) }) // 缺 id → 整行丢弃
                add(buildJsonObject { put("id", "ok"); put("label", "L") }) // 合法（无读数）
            })
        }
        val rows = QuotaApiReadModel.parseQuotaSources(usage)
        assertEquals(listOf("ok"), rows.map { it.id })
    }

    @Test
    fun quotaSourceNumericFieldsRejectStringsAndFractionsForI64() {
        val withString = buildJsonObject {
            put("quotaSources", buildJsonArray {
                add(buildJsonObject { put("id", "account"); put("label", "L"); put("total", "10") })
            })
        }
        assertTrue(QuotaApiReadModel.parseQuotaSources(withString).isEmpty())

        val withFraction = buildJsonObject {
            put("quotaSources", buildJsonArray {
                add(buildJsonObject { put("id", "account"); put("label", "L"); put("resetsAt", 1.5) })
            })
        }
        assertTrue(QuotaApiReadModel.parseQuotaSources(withFraction).isEmpty())

        val withWindow = buildJsonObject {
            put("quotaSources", buildJsonArray {
                add(buildJsonObject {
                    put("id", "account"); put("label", "L")
                    put("remaining", 1); put("total", 2)
                    put("window", buildJsonObject { put("seconds", 60) })
                })
            })
        }
        val rows = QuotaApiReadModel.parseQuotaSources(withWindow)
        assertEquals(1, rows.size)
        assertTrue(rows[0].window != null)
    }

    @Test
    fun numericAsideDoesNotRemoveWindowFromPrimary() {
        // 上游 usage_records.rs:398 只按严格 JSON bool true 排除 aside 窗口；数字 1 / 字符串 "true" 均保留。
        val onlyNumeric = buildJsonObject {
            put("unit", "credits")
            put("windows", buildJsonArray {
                add(buildJsonObject { put("aside", 1); put("remaining", 9.0) })
            })
        }
        assertEquals(9.0, QuotaApiReadModel.extractRemaining(onlyNumeric).first!!, 0.0)

        val primaryAndNumeric = buildJsonObject {
            put("unit", "credits")
            put("windows", buildJsonArray {
                add(buildJsonObject { put("remaining", 3.0) })
                add(buildJsonObject { put("aside", "true"); put("remaining", 9.0) })
            })
        }
        assertNull(QuotaApiReadModel.extractRemaining(primaryAndNumeric).first)
    }

    @Test
    fun quotaSourceValidatesAllSerdeDeclaredFields() {
        fun parse(vararg extras: Pair<String, kotlinx.serialization.json.JsonElement>) =
            QuotaApiReadModel.parseQuotaSources(buildJsonObject {
                put("quotaSources", buildJsonArray {
                    add(buildJsonObject {
                        put("id", "account"); put("label", "L")
                        for ((key, value) in extras) put(key, value)
                    })
                })
            })

        val invalid = listOf(
            "used" to JsonPrimitive("oops"),
            "provider" to JsonPrimitive(5),
            "channel" to JsonPrimitive(true),
            "planId" to JsonNull,
            "planName" to JsonPrimitive(1),
            "models" to JsonPrimitive("x"),
            "models" to buildJsonArray { add(JsonPrimitive("a")); add(JsonPrimitive(1)) },
            "remainingPercent" to JsonPrimitive("50"),
            "startsAt" to JsonPrimitive(1.5),
            "endsAt" to JsonNull,
            "expiresAt" to JsonNull,
            "expiresAmount" to JsonPrimitive(true),
            "window" to buildJsonObject { put("seconds", "60") },
            "window" to buildJsonObject { put("reset", "bogus") },
            "window" to buildJsonObject { put("reset", JsonNull) },
            "window" to buildJsonObject { put("utcOffsetMinutes", 1.5) },
            "window" to buildJsonObject { put("utcOffsetMinutes", 2147483648L) },
        )
        for ((key, value) in invalid) {
            assertTrue("expected drop for $key=$value", parse(key to value).isEmpty())
        }

        val valid = parse(
            "provider" to JsonPrimitive("demo"),
            "channel" to JsonPrimitive("oauth"),
            "planId" to JsonPrimitive("p1"),
            "planName" to JsonPrimitive("Plan"),
            "models" to buildJsonArray { add(JsonPrimitive("m1")); add(JsonPrimitive("m2")) },
            "used" to JsonNull,
            "remainingPercent" to JsonNull,
            "startsAt" to JsonPrimitive(10),
            "endsAt" to JsonPrimitive(20),
            "expiresAt" to JsonPrimitive(30),
            "expiresAmount" to JsonNull,
            "window" to buildJsonObject {
                put("reset", "rolling"); put("seconds", 60); put("startsAt", 10)
                put("endsAt", 20); put("utcOffsetMinutes", -480)
            },
        )
        assertEquals(1, valid.size)
        assertTrue(valid[0].window != null)
    }

    @Test
    fun quotaSourceIdLengthIsUtf8ByteBound() {
        fun ids(id: String) = QuotaApiReadModel.parseQuotaSources(buildJsonObject {
            put("quotaSources", buildJsonArray {
                add(buildJsonObject { put("id", id); put("label", "L") })
            })
        }).map { it.id }

        assertEquals(listOf("a".repeat(512)), ids("a".repeat(512)))
        assertTrue(ids("a".repeat(513)).isEmpty())
        assertEquals(listOf("界".repeat(170)), ids("界".repeat(170)))
        assertTrue(ids("界".repeat(171)).isEmpty())
    }

    @Test
    fun rollingSourceBlocksCapacityViaResetsAt() {
        // primary_total 要求 resetsAt <= 0 且无 window；resetsAt>0 的来源不能充当容量。
        val usage = buildJsonObject {
            put("quotaSources", buildJsonArray {
                add(buildJsonObject {
                    put("id", "account"); put("label", "Account")
                    put("remaining", 1); put("total", 2); put("unit", "credits"); put("resetsAt", 5)
                })
            })
        }
        assertNull(QuotaApiReadModel.primaryTotal(usage, QuotaApiReadModel.QuotaApiBalance.fromUsage(usage)))
    }
}
