package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `QuotaSnapshotCache.kt` 单测（对照桌面 v3.7.6 `usage_records.rs` 的 `extract_remaining` / `extract_unit` /
 * `AccountSortBalance` 与 `limiter::sources::parse`）。
 *
 * 分组：extractRemaining 读数优先级 → 百分比/窗口/多来源边界 → extractUnit 回退链 → balance 归一与可比性 →
 * parseSources 严格解析 → record 读时兜底 → 缓存 markAttempt / writeResult（成败各自保留什么）/ balanceFacts / pruneOrphans。
 */
class QuotaSnapshotCacheTest {

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

    private fun assertDouble(expected: Double, actual: Double?) {
        assertNotNull(actual)
        assertEquals(expected, actual!!, 1e-9)
    }

    // ── extractRemaining：键优先级与真值语义 ──

    @Test
    fun totalLeftWinsOverAvailableAndUnit() {
        val reading = QuotaSnapshotExtraction.extractRemaining(
            obj("""{"available":9,"totalLeft":80,"unit":"credits"}"""),
        )
        assertDouble(80.0, reading.remaining)
        assertFalse(reading.unlimited)
    }

    @Test
    fun availableUsedWhenNoTotalLeft() {
        val reading = QuotaSnapshotExtraction.extractRemaining(obj("""{"available":7}"""))
        assertDouble(7.0, reading.remaining)
    }

    @Test
    fun totalLeftPresentButNullIsAuthoritativeWithoutFallbackToAvailable() {
        val reading = QuotaSnapshotExtraction.extractRemaining(obj("""{"totalLeft":null,"available":9}"""))
        assertNull(reading.remaining)
        assertFalse(reading.unlimited)
    }

    @Test
    fun unlimitedTruthyStringShortCircuits() {
        val reading = QuotaSnapshotExtraction.extractRemaining(obj("""{"unlimited":"true","totalLeft":5}"""))
        assertNull(reading.remaining)
        assertTrue(reading.unlimited)
    }

    @Test
    fun unlimitedZeroNumberIsFalsy() {
        val reading = QuotaSnapshotExtraction.extractRemaining(obj("""{"unlimited":0,"totalLeft":5}"""))
        assertDouble(5.0, reading.remaining)
        assertFalse(reading.unlimited)
    }

    @Test
    fun percentTopUnitGivesNoReading() {
        val reading = QuotaSnapshotExtraction.extractRemaining(obj("""{"unit":" Percent "}"""))
        assertNull(reading.remaining)
        assertFalse(reading.unlimited)
    }

    @Test
    fun numericStringsAcceptedNonNumericRejected() {
        assertDouble(12.5, QuotaSnapshotExtraction.extractRemaining(obj("""{"totalLeft":" 12.5 "}""")).remaining)
        assertNull(QuotaSnapshotExtraction.extractRemaining(obj("""{"totalLeft":"abc"}""")).remaining)
    }

    @Test
    fun nonFiniteNumbersAreRejected() {
        assertNull(QuotaSnapshotExtraction.extractRemaining(obj("""{"totalLeft":1e999}""")).remaining)
        assertNull(QuotaSnapshotExtraction.extractRemaining(obj("""{"totalLeft":null}""")).remaining)
    }

    @Test
    fun nullUsageYieldsEmptyReading() {
        val reading = QuotaSnapshotExtraction.extractRemaining(null)
        assertNull(reading.remaining)
        assertFalse(reading.unlimited)
    }

    // ── extractRemaining：quotaSources 分支 ──

    @Test
    fun accountSourceWinsAndUsesItsRemaining() {
        val reading = QuotaSnapshotExtraction.extractRemaining(
            obj("""{"quotaSources":[{"id":"account","remaining":12.5},{"id":"x","remaining":99}]}"""),
        )
        assertDouble(12.5, reading.remaining)
        assertFalse(reading.unlimited)
    }

    @Test
    fun accountSourceUnlimitedFlagsUnlimited() {
        val reading = QuotaSnapshotExtraction.extractRemaining(
            obj("""{"quotaSources":[{"id":"account","unlimited":true,"remaining":1}]}"""),
        )
        assertNull(reading.remaining)
        assertTrue(reading.unlimited)
    }

    @Test
    fun accountSourcePercentUnitGivesNoReading() {
        val reading = QuotaSnapshotExtraction.extractRemaining(
            obj("""{"quotaSources":[{"id":"account","remaining":50,"unit":"%"}]}"""),
        )
        assertNull(reading.remaining)
        assertFalse(reading.unlimited)
    }

    @Test
    fun singleNonAccountSourceScalarIsAccepted() {
        val reading = QuotaSnapshotExtraction.extractRemaining(
            obj("""{"quotaSources":[{"id":"only-source","remaining":42,"unit":"tokens"}]}"""),
        )
        assertDouble(42.0, reading.remaining)
    }

    @Test
    fun singleSourceRollingOrPercentGivesNoReading() {
        assertNull(
            QuotaSnapshotExtraction.extractRemaining(
                obj("""{"quotaSources":[{"id":"x","remaining":42,"unit":"tokens","resetsAt":1700000000000}]}"""),
            ).remaining,
        )
        assertNull(
            QuotaSnapshotExtraction.extractRemaining(
                obj("""{"quotaSources":[{"id":"x","remaining":42,"unit":"%"}]}"""),
            ).remaining,
        )
    }

    @Test
    fun multipleNonAccountSourcesGiveNoReading() {
        val reading = QuotaSnapshotExtraction.extractRemaining(
            obj("""{"quotaSources":[{"id":"a","remaining":1},{"id":"b","remaining":2}]}"""),
        )
        assertNull(reading.remaining)
    }

    @Test
    fun localOnlyAndLocalEstimateSourcesAreIgnored() {
        val reading = QuotaSnapshotExtraction.extractRemaining(
            obj(
                """{"quotaSources":[
                    {"id":"account","remaining":1,"localOnly":true},
                    {"id":"x","remaining":5,"localEstimate":true},
                    {"id":"real","remaining":7}
                ]}""",
            ),
        )
        assertDouble(7.0, reading.remaining)
    }

    // ── extractRemaining：windows 兜底 ──

    @Test
    fun singleScalarWindowRemainingFallback() {
        assertDouble(
            30.0,
            QuotaSnapshotExtraction.extractRemaining(
                obj("""{"unit":"tokens","windows":[{"remaining":30}]}"""),
            ).remaining,
        )
    }

    @Test
    fun singleScalarWindowBalanceFallback() {
        assertDouble(40.0, QuotaSnapshotExtraction.extractRemaining(obj("""{"windows":[{"balance":40}]}""")).remaining)
    }

    @Test
    fun windowWithPercentGroupOrCycleIsNotScalar() {
        assertNull(
            QuotaSnapshotExtraction.extractRemaining(obj("""{"windows":[{"remaining":30,"remainingPercent":50}]}""")).remaining,
        )
        assertNull(
            QuotaSnapshotExtraction.extractRemaining(obj("""{"windows":[{"remaining":30,"group":"daily"}]}""")).remaining,
        )
        assertNull(
            QuotaSnapshotExtraction.extractRemaining(obj("""{"windows":[{"remaining":30,"window":"monthly"}]}""")).remaining,
        )
        assertNull(
            QuotaSnapshotExtraction.extractRemaining(
                obj("""{"windows":[{"remaining":30,"resetsAt":1700000000000}]}"""),
            ).remaining,
        )
        assertNull(
            QuotaSnapshotExtraction.extractRemaining(obj("""{"windows":[{"remaining":30,"unit":"%"}]}""")).remaining,
        )
    }

    @Test
    fun asideWindowsAreExcludedAndNeedExactlyOnePrimary() {
        assertNull(
            QuotaSnapshotExtraction.extractRemaining(obj("""{"windows":[{"remaining":30,"aside":true}]}""")).remaining,
        )
        assertNull(
            QuotaSnapshotExtraction.extractRemaining(
                obj("""{"windows":[{"remaining":30},{"remaining":40}]}"""),
            ).remaining,
        )
        assertDouble(
            40.0,
            QuotaSnapshotExtraction.extractRemaining(
                obj("""{"windows":[{"remaining":30,"aside":true},{"remaining":40}]}"""),
            ).remaining,
        )
    }

    @Test
    fun windowUnlimitedTruthyFlagsUnlimited() {
        val reading = QuotaSnapshotExtraction.extractRemaining(
            obj("""{"windows":[{"unlimited":"yes","remaining":3}]}"""),
        )
        assertNull(reading.remaining)
        assertTrue(reading.unlimited)
    }

    // ── extractUnit 回退链 ──

    @Test
    fun topLevelUnitIsTrimmed() {
        assertEquals("tokens", QuotaSnapshotExtraction.extractUnit(obj("""{"unit":"  tokens  "}""")))
    }

    @Test
    fun accountSourceUnitIsSecondInChain() {
        assertEquals(
            "credits",
            QuotaSnapshotExtraction.extractUnit(obj("""{"quotaSources":[{"id":"account","unit":"credits"}]}""")),
        )
    }

    @Test
    fun totalLeftWithoutUnitMeansCredits() {
        assertEquals("积分", QuotaSnapshotExtraction.extractUnit(obj("""{"totalLeft":5}""")))
        assertEquals("", QuotaSnapshotExtraction.extractUnit(obj("""{"available":5}""")))
    }

    @Test
    fun singleSourceOrSingleWindowUnitFallbacks() {
        assertEquals(
            "tokens",
            QuotaSnapshotExtraction.extractUnit(
                obj("""{"quotaSources":[{"id":"only-source","remaining":42,"unit":"tokens"}]}"""),
            ),
        )
        assertEquals("tokens", QuotaSnapshotExtraction.extractUnit(obj("""{"windows":[{"unit":"tokens"}]}""")))
        assertEquals("", QuotaSnapshotExtraction.extractUnit(obj("""{"quotaSources":[]}""")))
        assertEquals("", QuotaSnapshotExtraction.extractUnit(null))
    }

    @Test
    fun totalLeftSkipsSourceAndWindowFallbacks() {
        assertEquals(
            "积分",
            QuotaSnapshotExtraction.extractUnit(
                obj("""{"totalLeft":5,"quotaSources":[{"id":"only-source","unit":"tokens"}]}"""),
            ),
        )
    }

    // ── balance：单位归一与可比性 ──

    @Test
    fun creditUnitsNormalizeToJifen() {
        val balance = QuotaSnapshotExtraction.balance(obj("""{"totalLeft":80,"unit":"credits"}"""))
        assertEquals(80.0, balance.remaining!!, 1e-9)
        assertEquals("积分", balance.unit)
        assertFalse(balance.unlimited)
        assertEquals(80.0, balance.comparable()!!, 1e-9)
    }

    @Test
    fun percentageUnitIsNotComparable() {
        val balance = QuotaSnapshotExtraction.balance(obj("""{"unit":"%"}"""))
        assertEquals("%", balance.unit)
        assertNull(balance.comparable())
    }

    @Test
    fun unlimitedAndEmptyUnitAreNotComparable() {
        val unlimited = QuotaSnapshotExtraction.balance(obj("""{"unlimited":true}"""))
        assertTrue(unlimited.unlimited)
        assertNull(unlimited.comparable())

        assertNull(QuotaSnapshotBalance(5.0, "", false).comparable())
        assertNull(QuotaSnapshotBalance(null, "积分", false).comparable())
        assertEquals(5.0, QuotaSnapshotBalance(5.0, "积分", false).comparable()!!, 1e-9)
    }

    // ── parseSources：严格 serde 语义 ──

    @Test
    fun fullSourceParsesAllFieldsIncludingCamelCase() {
        val sources = QuotaSnapshotExtraction.parseSources(
            obj(
                """{"quotaSources":[{
                    "id":"account","label":"账号配额","provider":"anthropic","channel":"oauth",
                    "planId":"max-5x","planName":"Max 5x","models":["claude","opus"],"unit":"credits",
                    "remaining":80.0,"total":100.0,"used":20.0,"remainingPercent":80.0,
                    "startsAt":1000,"endsAt":2000,"resetsAt":3000,"expiresAt":4000,"expiresAmount":12.5,
                    "window":{"reset":"rolling","seconds":3600,"startsAt":10,"endsAt":20,"utcOffsetMinutes":480},
                    "unlimited":false,"localEstimate":false,"localOnly":false
                }]}""",
            ),
        )
        assertEquals(1, sources.size)
        val source = sources[0]
        assertEquals("account", source.id)
        assertEquals("账号配额", source.label)
        assertEquals("anthropic", source.provider)
        assertEquals("max-5x", source.planId)
        assertEquals(listOf("claude", "opus"), source.models)
        assertEquals(80.0, source.remaining!!, 1e-9)
        assertEquals(12.5, source.expiresAmount!!, 1e-9)
        assertEquals(3000L, source.resetsAt)
        val window = source.window
        assertNotNull(window)
        assertEquals("rolling", window!!.reset)
        assertEquals(3600L, window.seconds)
        assertEquals(480, window.utcOffsetMinutes ?: 0)
    }

    @Test
    fun defaultsFillOptionalFields() {
        val sources = QuotaSnapshotExtraction.parseSources(obj("""{"quotaSources":[{"id":"x","label":"l"}]}"""))
        assertEquals(1, sources.size)
        val source = sources[0]
        assertEquals("", source.provider)
        assertEquals(emptyList<String>(), source.models)
        assertNull(source.remaining)
        assertEquals(0L, source.startsAt)
        assertNull(source.window)
        val window = QuotaSnapshotExtraction.parseSources(
            obj("""{"quotaSources":[{"id":"x","label":"l","window":{}}]}"""),
        )[0].window
        assertEquals("fixed", window!!.reset)
        assertNull(window.utcOffsetMinutes)
    }

    @Test
    fun missingRequiredFieldsDropRow() {
        assertEquals(0, QuotaSnapshotExtraction.parseSources(obj("""{"quotaSources":[{"id":"x"}]}""")).size)
        assertEquals(0, QuotaSnapshotExtraction.parseSources(obj("""{"quotaSources":[{"label":"l"}]}""")).size)
        assertEquals(1, QuotaSnapshotExtraction.parseSources(obj("""{"quotaSources":[{"id":"x","label":""}]}""")).size)
    }

    @Test
    fun wrongTypedFieldsDropRow() {
        // 非 Option 字符串字段给 null → 整行丢弃
        assertEquals(
            0,
            QuotaSnapshotExtraction.parseSources(
                obj("""{"quotaSources":[{"id":"x","label":"l","provider":null}]}"""),
            ).size,
        )
        // 布尔字段只接受 JSON 布尔
        assertEquals(
            0,
            QuotaSnapshotExtraction.parseSources(
                obj("""{"quotaSources":[{"id":"x","label":"l","unlimited":1}]}"""),
            ).size,
        )
        // Option<f64> 不接受数字字符串
        assertEquals(
            0,
            QuotaSnapshotExtraction.parseSources(
                obj("""{"quotaSources":[{"id":"x","label":"l","remaining":"5"}]}"""),
            ).size,
        )
        // i64 不接受小数
        assertEquals(
            0,
            QuotaSnapshotExtraction.parseSources(
                obj("""{"quotaSources":[{"id":"x","label":"l","resetsAt":1.5}]}"""),
            ).size,
        )
        // models 必须是字符串数组
        assertEquals(
            0,
            QuotaSnapshotExtraction.parseSources(
                obj("""{"quotaSources":[{"id":"x","label":"l","models":["a",1]}]}"""),
            ).size,
        )
        // 未知 window.reset / 非法 utcOffsetMinutes → 整行丢弃
        assertEquals(
            0,
            QuotaSnapshotExtraction.parseSources(
                obj("""{"quotaSources":[{"id":"x","label":"l","window":{"reset":"never"}}]}"""),
            ).size,
        )
        assertEquals(
            0,
            QuotaSnapshotExtraction.parseSources(
                obj("""{"quotaSources":[{"id":"x","label":"l","window":{"utcOffsetMinutes":1.5}}]}"""),
            ).size,
        )
    }

    @Test
    fun explicitNullForOptionFieldsIsAccepted() {
        val sources = QuotaSnapshotExtraction.parseSources(
            obj(
                """{"quotaSources":[{"id":"x","label":"l","remaining":null,"total":null,"window":null}]}""",
            ),
        )
        assertEquals(1, sources.size)
        assertNull(sources[0].remaining)
        assertNull(sources[0].window)
    }

    @Test
    fun idMustBeNonEmptyAndAtMost512Utf8Bytes() {
        assertEquals(0, QuotaSnapshotExtraction.parseSources(obj("""{"quotaSources":[{"id":"","label":"l"}]}""")).size)
        val max = "a".repeat(512)
        assertEquals(
            1,
            QuotaSnapshotExtraction.parseSources(
                obj("""{"quotaSources":[{"id":"$max","label":"l"}]}"""),
            ).size,
        )
        val over = "a".repeat(513)
        assertEquals(
            0,
            QuotaSnapshotExtraction.parseSources(
                obj("""{"quotaSources":[{"id":"$over","label":"l"}]}"""),
            ).size,
        )
        // 字节长度而非字符数：171 个 3 字节汉字 = 513 字节
        val cjk = "配".repeat(171)
        assertEquals(513, cjk.toByteArray(Charsets.UTF_8).size)
        assertEquals(
            0,
            QuotaSnapshotExtraction.parseSources(
                obj("""{"quotaSources":[{"id":"$cjk","label":"l"}]}"""),
            ).size,
        )
    }

    @Test
    fun nonObjectRowsAndNonArrayAreIgnored() {
        assertEquals(
            1,
            QuotaSnapshotExtraction.parseSources(
                obj("""{"quotaSources":[1,"x",{"id":"ok","label":"l"},null]}"""),
            ).size,
        )
        assertEquals(0, QuotaSnapshotExtraction.parseSources(obj("""{"quotaSources":{"id":"x"}}""")).size)
        assertEquals(0, QuotaSnapshotExtraction.parseSources(obj("""{}""")).size)
        assertEquals(0, QuotaSnapshotExtraction.parseSources(null).size)
    }

    // ── record 读时兜底 ──

    @Test
    fun hydrateDerivesMissingReadingFromUsage() {
        val record = QuotaSnapshotRecord(
            usage = obj("""{"totalLeft":42}"""),
            remaining = null,
            unlimited = false,
            lastSuccessAt = 5L,
        )
        val hydrated = QuotaSnapshotRecord.hydrate(record)
        assertEquals(42.0, hydrated.remaining!!, 1e-9)
        assertFalse(hydrated.unlimited)
        // 原始记录不被修改（data class copy 语义）
        assertNull(record.remaining)
    }

    @Test
    fun hydrateSkipsWhenRejectedOrUnlimitedOrNoUsage() {
        val unlimited = QuotaSnapshotRecord(
            usage = obj("""{"unlimited":true}"""),
            remaining = null,
            unlimited = true,
        )
        assertEquals(unlimited, QuotaSnapshotRecord.hydrate(unlimited))

        val empty = QuotaSnapshotRecord(lastSuccessAt = 9L)
        assertEquals(empty, QuotaSnapshotRecord.hydrate(empty))

        val unusable = QuotaSnapshotRecord(usage = obj("""{"unit":"%"}"""), lastSuccessAt = 9L)
        val hydrated = QuotaSnapshotRecord.hydrate(unusable)
        assertNull(hydrated.remaining)
        assertFalse(hydrated.unlimited)
    }

    // ── markAttempt ──

    @Test
    fun markAttemptCreatesTimestampOnlyRecord() {
        val cache = QuotaSnapshotCache()
        cache.markAttempt("acc", 100L)
        val record = cache.record("acc")
        assertEquals(100L, record.lastAttemptAt)
        assertEquals(0L, record.lastSuccessAt)
        assertNull(record.usage)
        assertNull(record.error)
    }

    @Test
    fun markAttemptDoesNotTouchReadingOrSuccessTime() {
        val cache = QuotaSnapshotCache()
        cache.writeResult("acc", QuotaQueryOutcome(usage = obj("""{"totalLeft":10}""")), "cfg", "r1", 100L)
        cache.markAttempt("acc", 200L)
        val record = cache.record("acc")
        assertEquals(10.0, record.remaining!!, 1e-9)
        assertEquals(100L, record.lastSuccessAt)
        assertEquals(200L, record.lastAttemptAt)
        assertEquals("cfg", record.queryConfig)
        assertEquals("r1", record.queryRequestId)
    }

    // ── writeResult：成功 ──

    @Test
    fun successStoresReadingAndClearsFailureFields() {
        val cache = QuotaSnapshotCache()
        cache.writeResult(
            "acc",
            QuotaQueryOutcome(usage = obj("""{"totalLeft":80,"unit":"credits"}""")),
            "cfg-1",
            "req-1",
            1000L,
        )
        val record = cache.record("acc")
        assertNotNull(record.usage)
        assertEquals(80.0, record.remaining!!, 1e-9)
        assertFalse(record.unlimited)
        assertEquals(1000L, record.lastSuccessAt)
        assertEquals(1000L, record.lastAttemptAt)
        assertEquals("cfg-1", record.queryConfig)
        assertEquals("req-1", record.queryRequestId)
        assertNull(record.error)
        assertNull(record.code)
        assertNull(record.diagnostics)
        assertEquals(80.0, cache.balanceFacts()["acc"]!!, 1e-9)
    }

    @Test
    fun successWithUnlimitedClearsBalanceFact() {
        val cache = QuotaSnapshotCache()
        cache.writeResult("acc", QuotaQueryOutcome(usage = obj("""{"totalLeft":10}""")), "cfg", nowMs = 1L)
        assertTrue(cache.balanceFacts().containsKey("acc"))
        cache.writeResult("acc", QuotaQueryOutcome(usage = obj("""{"unlimited":true}""")), "cfg", nowMs = 2L)
        val record = cache.record("acc")
        assertTrue(record.unlimited)
        assertNull(record.remaining)
        assertFalse(cache.balanceFacts().containsKey("acc"))
    }

    @Test
    fun successOverwritesPreviousFailure() {
        val cache = QuotaSnapshotCache()
        cache.writeResult(
            "acc",
            QuotaQueryOutcome(error = "boom", code = "upstream_500", diagnostics = obj("""{"a":1}""")),
            "cfg",
            nowMs = 1L,
        )
        cache.writeResult("acc", QuotaQueryOutcome(usage = obj("""{"totalLeft":3}""")), "cfg", nowMs = 2L)
        val record = cache.record("acc")
        assertNull(record.error)
        assertNull(record.code)
        assertNull(record.diagnostics)
        assertEquals(3.0, record.remaining!!, 1e-9)
    }

    // ── writeResult：失败 ──

    @Test
    fun failureOnFreshAccountUsesDefaultMessage() {
        val cache = QuotaSnapshotCache()
        cache.writeResult(
            "acc",
            QuotaQueryOutcome(error = null, code = "timeout", diagnostics = obj("""{"phase":"fetch"}""")),
            "cfg",
            "req-9",
            50L,
        )
        val record = cache.record("acc")
        assertEquals(QuotaSnapshotDefaults.FAILURE_ERROR, record.error)
        assertEquals("查询失败", record.error)
        assertEquals("timeout", record.code)
        assertNotNull(record.diagnostics)
        assertEquals(50L, record.lastAttemptAt)
        assertEquals(0L, record.lastSuccessAt)
        assertNull(record.usage)
        assertNull(record.remaining)
    }

    @Test
    fun failureKeepsPreviousSuccessReadingAndConfig() {
        val cache = QuotaSnapshotCache()
        cache.writeResult("acc", QuotaQueryOutcome(usage = obj("""{"totalLeft":80}""")), "cfg-old", "req-1", 100L)
        cache.writeResult("acc", QuotaQueryOutcome(error = "network down"), "cfg-new", "req-2", 200L)
        val record = cache.record("acc")
        assertNotNull(record.usage)
        assertEquals(80.0, record.remaining!!, 1e-9)
        assertEquals(100L, record.lastSuccessAt)
        assertEquals(200L, record.lastAttemptAt)
        assertEquals("network down", record.error)
        assertEquals("cfg-old", record.queryConfig)
        assertEquals("req-2", record.queryRequestId)
        // 失败不改最后成功余额事实
        assertEquals(80.0, cache.balanceFacts()["acc"]!!, 1e-9)
    }

    @Test
    fun failureOnUnknownAccountKeepsFactsAbsent() {
        val cache = QuotaSnapshotCache()
        cache.writeResult("acc", QuotaQueryOutcome(error = "x"), "cfg", nowMs = 1L)
        assertTrue(cache.balanceFacts().isEmpty())
        assertEquals(0L, cache.record("acc").lastSuccessAt)
    }

    // ── record / snapshot / prune / clear ──

    @Test
    fun missingRecordIsEmptyDefault() {
        val cache = QuotaSnapshotCache()
        assertEquals(QuotaSnapshotRecord.EMPTY, cache.record("missing"))
    }

    @Test
    fun snapshotIsSortedByAccountIdAndHydrated() {
        val cache = QuotaSnapshotCache()
        cache.writeResult("b", QuotaQueryOutcome(usage = obj("""{"totalLeft":2}""")), "cfg", nowMs = 1L)
        cache.writeResult("a", QuotaQueryOutcome(usage = obj("""{"totalLeft":1}""")), "cfg", nowMs = 1L)
        cache.writeResult("c", QuotaQueryOutcome(error = "e"), "cfg", nowMs = 1L)
        val snapshot = cache.snapshot()
        assertEquals(listOf("a", "b", "c"), snapshot.keys.toList())
        assertEquals(1.0, snapshot["a"]!!.remaining!!, 1e-9)
        assertEquals("e", snapshot["c"]!!.error)
        // 副本：修改返回值不影响缓存
        snapshot.toMutableMap().clear()
        assertEquals(3, cache.snapshot().size)
    }

    @Test
    fun snapshotHydratesRecordsWrittenWithoutReading() {
        val cache = QuotaSnapshotCache()
        // 直接写入一条只有 usage 的记录（模拟旧行），读时补 remaining
        cache.writeResult("acc", QuotaQueryOutcome(usage = obj("""{"totalLeft":7}""")), "cfg", nowMs = 1L)
        val record = cache.record("acc")
        assertEquals(7.0, record.remaining!!, 1e-9)
        assertEquals(7.0, cache.snapshot()["acc"]!!.remaining!!, 1e-9)
    }

    @Test
    fun pruneOrphansRemovesUnknownAccountsAndFacts() {
        val cache = QuotaSnapshotCache()
        cache.writeResult("keep", QuotaQueryOutcome(usage = obj("""{"totalLeft":1}""")), "cfg", nowMs = 1L)
        cache.writeResult("drop", QuotaQueryOutcome(usage = obj("""{"totalLeft":2}""")), "cfg", nowMs = 1L)
        cache.writeResult("drop2", QuotaQueryOutcome(error = "e"), "cfg", nowMs = 1L)
        val removed = cache.pruneOrphans(listOf("keep"))
        assertEquals(2, removed)
        assertEquals(setOf("keep"), cache.snapshot().keys)
        assertEquals(setOf("keep"), cache.balanceFacts().keys)
        assertEquals(0, cache.pruneOrphans(listOf("keep", "other")))
    }

    @Test
    fun clearDropsEverything() {
        val cache = QuotaSnapshotCache()
        cache.writeResult("acc", QuotaQueryOutcome(usage = obj("""{"totalLeft":1}""")), "cfg", nowMs = 1L)
        cache.clear()
        assertTrue(cache.snapshot().isEmpty())
        assertTrue(cache.balanceFacts().isEmpty())
        assertEquals(QuotaSnapshotRecord.EMPTY, cache.record("acc"))
    }

    @Test
    fun concurrentWritesStayConsistent() {
        val cache = QuotaSnapshotCache()
        val threads = (1..8).map { index ->
            Thread {
                repeat(50) { step ->
                    cache.markAttempt("acc-$index", step.toLong())
                    cache.writeResult(
                        "acc-$index",
                        QuotaQueryOutcome(usage = obj("""{"totalLeft":$step}""")),
                        "cfg",
                        nowMs = step.toLong(),
                    )
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(8, cache.snapshot().size)
        assertEquals(8, cache.balanceFacts().size)
        for (index in 1..8) {
            assertEquals(49.0, cache.record("acc-$index").remaining!!, 1e-9)
        }
    }
}