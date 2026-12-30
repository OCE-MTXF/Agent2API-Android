package com.agent2api.core

import java.time.OffsetDateTime
import java.time.ZoneId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// JUnit4 port of upstream Agent2API v3.7.6 limiter tests:
// - core/limiter/counter_tests.rs (mutated only where upstream asserts via SQLite; pure equivalents keep the same numbers)
// - core/limiter/evaluate_tests.rs (all vectors kept verbatim; the AccountSortBalance half of the dumate test is outside this draft)
// Extra tests cover Sources.parse/rowsFor/accountModels, legacy group bridge and normalization shape errors.

private fun limiterJson(text: String): JsonElement = Json.parseToJsonElement(text)

private fun obj(text: String): JsonObject = limiterJson(text) as JsonObject

private fun ms(text: String): Long = OffsetDateTime.parse(text).toInstant().toEpochMilli()

private fun source(id: String, remaining: Double, models: List<String> = emptyList()): LimiterRules.QuotaSource =
    LimiterRules.QuotaSource(id = id, label = id, remaining = remaining, total = 100.0, used = 100.0 - remaining, models = models)

private fun balancePlain(id: String, models: List<String> = emptyList()): LimiterRules.Condition =
    LimiterRules.Condition(
        join = LimiterRules.Join.OR,
        sourceId = id,
        source = null,
        models = models,
        metric = LimiterRules.Metric.REMAINING,
        comparison = LimiterRules.Comparison.LTE,
        threshold = 10.0,
        window = null,
        schedule = null,
    )

private fun factsOf(vararg sources: LimiterRules.QuotaSource): Map<String, LimiterRules.SourceFacts> =
    mapOf("account" to LimiterRules.SourceFacts(sources = sources.toList()))

private fun groupOf(vararg conditions: LimiterRules.Condition): LimiterRules.Group =
    LimiterRules.Group(
        enabled = true,
        action = LimiterRules.Action.SKIP,
        target = LimiterRules.Target.MODELS,
        conditions = conditions.toList(),
    )

private fun accountWithGroups(groups: List<LimiterRules.Group>): JsonObject = JsonObject(
    linkedMapOf<String, JsonElement>(
        "id" to JsonPrimitive("account"),
        "provider" to JsonPrimitive("raccoon"),
        "limiterGroups" to LimiterRules.Groups.groupsToJson(groups),
    )
)

private fun localCondition(
    metric: LimiterRules.Metric,
    threshold: Double,
    models: List<String> = emptyList(),
    join: LimiterRules.Join = LimiterRules.Join.OR,
    window: LimiterRules.Window = LimiterRules.Window(reset = LimiterRules.Reset.FIXED, seconds = 60),
): LimiterRules.Condition = LimiterRules.Condition(
    join = join,
    sourceId = "local",
    source = null,
    models = models,
    metric = metric,
    comparison = LimiterRules.Comparison.GTE,
    threshold = threshold,
    window = window,
    schedule = null,
)

private fun balanceCondition(
    sourceId: String,
    models: List<String> = emptyList(),
    join: LimiterRules.Join = LimiterRules.Join.OR,
): LimiterRules.Condition = LimiterRules.Condition(
    join = join,
    sourceId = sourceId,
    source = null,
    models = models,
    metric = LimiterRules.Metric.REMAINING,
    comparison = LimiterRules.Comparison.LTE,
    threshold = 0.0,
    window = null,
    schedule = null,
)

private fun accountFacts(
    remaining: Double,
    unit: String,
    sources: List<LimiterRules.QuotaSource> = emptyList(),
): Map<String, LimiterRules.SourceFacts> = mapOf(
    "account" to LimiterRules.SourceFacts(sources = sources, remaining = remaining, unit = unit)
)

private fun unitSource(
    id: String,
    unit: String,
    remaining: Double,
    models: List<String> = emptyList(),
): LimiterRules.QuotaSource = source(id, remaining, models).copy(label = id, unit = unit)

private fun tokenCountFor(
    accountId: String,
    condition: LimiterRules.Condition,
    tokens: Long,
    requests: Long,
    byModel: Map<String, LimiterRules.ModelCount> = emptyMap(),
): Pair<Pair<String, String>, LimiterRules.Count> {
    val count = LimiterRules.Count(start = 0L, tokens = tokens, requests = requests)
    for ((model, values) in byModel) count.byModel[model.lowercase()] = values
    return (accountId to LimiterRules.Counter.key(condition)) to count
}

private fun LimiterRules.SourceFacts.withSources(vararg sources: LimiterRules.QuotaSource): LimiterRules.SourceFacts =
    copy(sources = sources.toList())

// ---------------------------------------------------------------------------
// Counter (counter_tests.rs + counter.rs pure helpers)
// ---------------------------------------------------------------------------

class LimiterRulesTest {

@Test
fun fixed_windows_change_at_the_exact_boundary() {
    val window = LimiterRules.Window(reset = LimiterRules.Reset.FIXED, seconds = 60, startsAt = 10_000)
    assertEquals(10_000L to 70_000L, LimiterRules.Counter.windowBounds(window, 69_999))
    assertEquals(70_000L to 130_000L, LimiterRules.Counter.windowBounds(window, 70_000))
}

@Test
fun daily_weekly_and_monthly_windows_use_the_configured_offset() {
    val now = ms("2024-03-01T00:00:00+08:00")
    val zone = ZoneId.of("Asia/Shanghai")
    assertEquals(now to now + 86_400_000L, LimiterRules.Counter.windowBounds(LimiterRules.Window(reset = LimiterRules.Reset.DAILY, utcOffsetMinutes = 480), now, zone))
    assertEquals(
        ms("2024-02-26T00:00:00+08:00") to ms("2024-03-04T00:00:00+08:00"),
        LimiterRules.Counter.windowBounds(LimiterRules.Window(reset = LimiterRules.Reset.WEEKLY, utcOffsetMinutes = 480), now, zone),
    )
    assertEquals(
        ms("2024-03-01T00:00:00+08:00") to ms("2024-04-01T00:00:00+08:00"),
        LimiterRules.Counter.windowBounds(LimiterRules.Window(reset = LimiterRules.Reset.MONTHLY, utcOffsetMinutes = 480), now, zone),
    )
    assertEquals(
        ms("2024-02-01T00:00:00+08:00") to now,
        LimiterRules.Counter.windowBounds(LimiterRules.Window(reset = LimiterRules.Reset.MONTHLY, utcOffsetMinutes = 480), now - 1, zone),
    )
    assertEquals(1_000L to 5_000L, LimiterRules.Counter.windowBounds(LimiterRules.Window(reset = LimiterRules.Reset.TOTAL, startsAt = 1_000, endsAt = 5_000), 2_000))
}

@Test
fun local_zone_dst_midnight_falls_back_to_naive_midnight_minus_current_offset() {
    // America/Sao_Paulo 2018-11-04: DST starts at midnight, so local midnight does not exist.
    val zone = ZoneId.of("America/Sao_Paulo")
    val now = ms("2018-11-04T12:00:00-02:00")
    val bounds = LimiterRules.Counter.windowBounds(LimiterRules.Window(reset = LimiterRules.Reset.DAILY), now, zone)
    assertEquals(ms("2018-11-04T02:00:00Z"), bounds.first)
    assertEquals(ms("2018-11-05T02:00:00Z"), bounds.second)
}

@Test
fun rolling_window_expires_out_of_order_events_without_losing_boundary_events() {
    val condition = localCondition(LimiterRules.Metric.TOKENS, 7.0, window = LimiterRules.Window(reset = LimiterRules.Reset.ROLLING, seconds = 60))
    val (_, count) = LimiterRules.Counter.countFromEvents(
        condition,
        listOf(
            LimiterRules.Event(50_000, "model-a", 5, 1),
            LimiterRules.Event(10_000, "model-a", 1, 1),
            LimiterRules.Event(40_000, "model-a", 4, 1),
        ),
        100_000,
    )!!
    count.advance(100_000)
    assertEquals(9L, count.tokens)
    assertEquals(2L, count.requests)
    assertEquals(9L, count.byModel["model-a"]?.tokens)
    assertEquals(2L, count.byModel["model-a"]?.requests)
    count.advance(100_001)
    assertEquals(5L, count.tokens)
    assertEquals(1L, count.requests)
    count.advance(110_001)
    assertEquals(0L, count.tokens)
    assertEquals(0L, count.requests)
    assertTrue(count.events.isEmpty())
}

@Test
fun rolling_window_accepts_ascending_events() {
    val condition = localCondition(LimiterRules.Metric.TOKENS, 100_001.0, window = LimiterRules.Window(reset = LimiterRules.Reset.ROLLING, seconds = 60))
    val events = (0 until 200_000).map { LimiterRules.Event(1_000L + it, "model-a", 1, 1) }
    val (_, count) = LimiterRules.Counter.countFromEvents(condition, events, 1_000)!!
    count.advance(1_000)
    assertEquals(200_000L, count.tokens)
    assertEquals(200_000, count.events.size)
}

@Test
fun fixed_window_reset_clears_model_totals() {
    val window = LimiterRules.Window(reset = LimiterRules.Reset.FIXED, seconds = 60, startsAt = 0)
    val count = LimiterRules.Count(start = 0L, window = window)
    count.add(LimiterRules.Event(10, "model-a", 100, 1))
    count.advance(0)
    assertEquals(100L, count.tokens)
    assertEquals(100L, count.byModel["model-a"]?.tokens)
    count.advance(60_000)
    assertEquals(0L, count.tokens)
    assertEquals(0L, count.requests)
    assertEquals(60_000L, count.start)
    assertEquals(120_000L, count.end)
    assertTrue(count.byModel.isEmpty())
}

@Test
fun event_ids_fall_back_to_account_time_model_and_tokens_are_clamped() {
    assertEquals("request-one", LimiterRules.Counter.eventId("account", "request-one", "model-a", 100))
    assertEquals("account:100:model-a", LimiterRules.Counter.eventId("account", "", "model-a", 100))

    val window = LimiterRules.Window(reset = LimiterRules.Reset.FIXED, seconds = 60, startsAt = 0)
    val key = "account" to "k"
    val count = LimiterRules.Count(start = 0L, end = 60_000L, watermark = 0L, window = window)
    val facts = mutableMapOf(key to count)
    LimiterRules.Counter.updateFacts(facts, "account", "model-a", "", -1, 10, 1, 100)
    assertEquals(0L, count.tokens)
    assertEquals(0L, count.byModel["model-a"]?.tokens)
    assertEquals(1L, count.requests)
    assertEquals(1L, count.byModel["model-a"]?.requests)
    // A row at or below the watermark is already counted.
    LimiterRules.Counter.updateFacts(facts, "account", "model-a", "", 500, 10, 0, 100)
    assertEquals(0L, count.tokens)
    assertEquals(1L, count.requests)
}

@Test
fun key_depends_on_source_channel_models_and_window_but_not_threshold_or_metric() {
    val sourceA = LimiterRules.QuotaSource(id = "wallet", label = "钱包", channel = "plus", models = listOf("m1"), window = LimiterRules.Window(seconds = 3600))
    val c1 = LimiterRules.Condition(sourceId = "wallet", source = sourceA, metric = LimiterRules.Metric.REMAINING, threshold = 1.0)
    val same = c1.copy(metric = LimiterRules.Metric.USED, threshold = 99.0, comparison = LimiterRules.Comparison.LT)
    assertEquals(LimiterRules.Counter.key(c1), LimiterRules.Counter.key(same))
    val c2 = c1.copy(source = sourceA.copy(channel = "free"))
    assertNotEquals(LimiterRules.Counter.key(c1), LimiterRules.Counter.key(c2))
    val c3 = c1.copy(source = sourceA.copy(models = listOf("m2")))
    assertNotEquals(LimiterRules.Counter.key(c1), LimiterRules.Counter.key(c3))
    val c4 = c1.copy(source = sourceA.copy(window = LimiterRules.Window(seconds = 60)))
    assertNotEquals(LimiterRules.Counter.key(c1), LimiterRules.Counter.key(c4))

    assertEquals(listOf("m1"), LimiterRules.Counter.modelsFor(c1))
    assertEquals(listOf("m2"), LimiterRules.Counter.modelsFor(c1.copy(models = listOf("m2"))))
    assertEquals(3600L, LimiterRules.Counter.windowFor(c1)?.seconds)
    assertEquals(60L, LimiterRules.Counter.windowFor(c1.copy(window = LimiterRules.Window(seconds = 60)))?.seconds)
}

@Test
fun channel_of_prefers_quota_channel_then_zcode_plan() {
    assertEquals("plus", LimiterRules.Counter.channelOf(obj("""{"quotaChannel":"plus","zcodePlan":"x"}""")))
    assertEquals("x", LimiterRules.Counter.channelOf(obj("""{"zcodePlan":"x"}""")))
    assertEquals("", LimiterRules.Counter.channelOf(obj("""{"quotaChannel":null,"zcodePlan":"x"}""")))
    assertEquals("", LimiterRules.Counter.channelOf(obj("""{}""")))
}

@Test
fun next_change_picks_the_soonest_expiry() {
    val rolling = LimiterRules.Count(end = 0L, window = LimiterRules.Window(reset = LimiterRules.Reset.ROLLING, seconds = 60))
    rolling.add(LimiterRules.Event(50_000, "a", 1, 1))
    val fixed = LimiterRules.Count(start = 0L, end = 70_000L, window = LimiterRules.Window(reset = LimiterRules.Reset.FIXED, seconds = 60))
    val facts = mapOf(("a" to "k1") to rolling, ("b" to "k2") to fixed)
    assertEquals(70_000L, LimiterRules.Counter.nextChange(facts, 60_000))
    assertEquals(110_001L, LimiterRules.Counter.nextChange(facts, 70_000))
    assertNull(LimiterRules.Counter.nextChange(facts, 110_001))
}

@Test
fun snapshot_advances_without_exposing_rolling_events() {
    val condition = localCondition(LimiterRules.Metric.TOKENS, 10.0, window = LimiterRules.Window(reset = LimiterRules.Reset.ROLLING, seconds = 60))
    val (_, count) = LimiterRules.Counter.countFromEvents(condition, listOf(LimiterRules.Event(50_000, "Model-A", 3, 1)), 50_000)!!
    assertEquals(1, count.events.size)
    val facts = mapOf(("account" to LimiterRules.Counter.key(condition)) to count)
    val snapshot = LimiterRules.Counter.snapshot(facts, 100_000)
    val copied = snapshot.values.first()
    assertTrue(copied !== count)
    assertTrue(copied.events.isEmpty())
    assertEquals(3L, copied.tokens)
    assertEquals(3L, copied.byModel["model-a"]?.tokens)
    assertEquals(1, count.events.size)
}

@Test
fun update_facts_applies_channel_model_window_and_account_scopes() {
    val window = LimiterRules.Window(reset = LimiterRules.Reset.FIXED, seconds = 60, startsAt = 0)
    val count = LimiterRules.Count(start = 0L, end = 60_000L, window = window, models = listOf("m1", "m2"), channel = "plus")
    val facts = mutableMapOf(("account" to "k") to count)
    LimiterRules.Counter.updateFacts(facts, "account", "m1", "free", 5, 10, 1, 100)
    LimiterRules.Counter.updateFacts(facts, "account", "m3", "plus", 5, 10, 1, 100)
    LimiterRules.Counter.updateFacts(facts, "account", "m1", "plus", 5, 60_000, 1, 100)
    LimiterRules.Counter.updateFacts(facts, "account", "m1", "plus", 5, -1, 1, 100)
    LimiterRules.Counter.updateFacts(facts, "other", "m1", "plus", 5, 10, 1, 100)
    assertEquals(0L, count.tokens)
    assertEquals(0L, count.requests)
    LimiterRules.Counter.updateFacts(facts, "account", "M2", "plus", 5, 10, 1, 100)
    assertEquals(5L, count.tokens)
    assertEquals(1L, count.requests)
    assertEquals(5L, count.byModel["m2"]?.tokens)
}

@Test
fun count_from_events_filters_by_model_scope_and_requires_a_window() {
    val condition = localCondition(LimiterRules.Metric.TOKENS, 2.0, models = listOf("model-a"), window = LimiterRules.Window(reset = LimiterRules.Reset.FIXED, seconds = 60))
    val (_, count) = LimiterRules.Counter.countFromEvents(
        condition,
        listOf(
            LimiterRules.Event(20, "model-b", 9, 1),
            LimiterRules.Event(30, "model-a", 2, 1),
            LimiterRules.Event(10, "MODEL-A", 1, 1),
        ),
        100,
    )!!
    assertEquals(3L, count.tokens)
    assertEquals(2L, count.requests)
    assertNull(LimiterRules.Counter.countFromEvents(LimiterRules.Condition(metric = LimiterRules.Metric.REMAINING), emptyList(), 100))
}

// ---------------------------------------------------------------------------
// Evaluate (evaluate_tests.rs)
// ---------------------------------------------------------------------------

@Test
fun comparisons_respect_exact_threshold_boundaries() {
    val base = balancePlain("daily")
    for ((comparison, expected) in listOf(
        LimiterRules.Comparison.LT to false,
        LimiterRules.Comparison.LTE to true,
        LimiterRules.Comparison.GTE to true,
    )) {
        assertEquals(expected, LimiterRules.compare(10.0, base.copy(comparison = comparison)))
    }
}

@Test
fun missing_nonfinite_expired_and_other_channel_quotas_do_not_block() {
    val account = obj("""{"id":"account","quotaChannel":"paid"}""")
    val c = balancePlain("daily")
    assertFalse(LimiterRules.read(account, c, emptyMap(), emptyMap(), 1000).hit)
    val quotas = listOf(
        source("daily", 0.0).copy(remaining = Double.NaN),
        source("daily", 0.0).copy(endsAt = 1000),
        source("daily", 0.0).copy(channel = "free"),
        source("daily", 0.0).copy(startsAt = 1001),
    )
    for ((index, quota) in quotas.withIndex()) {
        val value = LimiterRules.read(account, c, factsOf(quota), emptyMap(), 1000)
        assertFalse("case=$index", value.hit)
    }
}

@Test
fun only_matching_and_branches_contribute_blocked_models() {
    val account = obj("""{"id":"account"}""")
    val facts = factsOf(source("a", 0.0), source("b", 90.0), source("c", 0.0))
    val second = balancePlain("b", listOf("model-b")).copy(join = LimiterRules.Join.AND)
    val g = groupOf(balancePlain("a", listOf("model-a")), second, balancePlain("c", listOf("model-c")))
    val result = LimiterRules.state(account, g, facts, emptyMap(), 1000)
    assertTrue(result.hit)
    assertFalse(result.account)
    assertEquals(listOf("model-c"), result.models)
}

@Test
fun disabled_groups_do_not_block_and_account_targets_block_all_models() {
    val account = obj("""{"id":"account"}""")
    val facts = factsOf(source("daily", 0.0))
    val active = groupOf(balancePlain("daily", listOf("model-a")))
    val disabled = active.copy(enabled = false)
    assertFalse(LimiterRules.state(account, disabled, facts, emptyMap(), 1000).hit)
    val wholeAccount = active.copy(enabled = true, target = LimiterRules.Target.ACCOUNT)
    assertTrue(LimiterRules.state(account, wholeAccount, facts, emptyMap(), 1000).account)
}

@Test
fun local_counts_from_the_previous_window_do_not_block_the_new_window() {
    val account = obj("""{"id":"account"}""")
    val c = localCondition(LimiterRules.Metric.TOKENS, 100.0)
    val count = LimiterRules.Count(tokens = 100L, start = 0L)
    val counts: Map<Pair<String, String>, LimiterRules.Count> = mapOf(("account" to LimiterRules.Counter.key(c)) to count)
    assertTrue(LimiterRules.read(account, c, emptyMap(), counts, 59_999).hit)
    assertFalse(LimiterRules.read(account, c, emptyMap(), counts, 60_000).hit)
}

@Test
fun local_model_scoped_reading_uses_per_model_counts() {
    val account = obj("""{"id":"account"}""")
    val c = localCondition(LimiterRules.Metric.TOKENS, 100.0, models = listOf("a", "b"))
    val count = LimiterRules.Count(tokens = 200L, requests = 2L, start = 0L)
    count.byModel["a"] = LimiterRules.ModelCount(tokens = 50L, requests = 1L)
    count.byModel["b"] = LimiterRules.ModelCount(tokens = 150L, requests = 1L)
    val counts: Map<Pair<String, String>, LimiterRules.Count> = mapOf(("account" to LimiterRules.Counter.key(c)) to count)
    val reading = LimiterRules.read(account, c, emptyMap(), counts, 1_000)
    assertTrue(reading.known)
    assertEquals(150.0, reading.value!!, 0.0)
    assertTrue(reading.hit)
    assertEquals(listOf("b"), reading.models)
    assertEquals(mapOf("a" to 50.0, "b" to 150.0), reading.modelValues)
    val filtered = LimiterRules.read(account, localCondition(LimiterRules.Metric.TOKENS, 300.0, models = listOf("a", "b")), emptyMap(), counts, 1_000)
    assertFalse(filtered.hit)
    assertTrue(filtered.known)
}

@Test
fun invalid_limits_and_out_of_scope_models_are_rejected() {
    fun localTokens(threshold: String, extra: String = ""): JsonElement = limiterJson(
        """[{"conditions":[{"sourceId":"local","metric":"tokens","comparison":"gte","threshold":$threshold$extra,"window":{"reset":"fixed","seconds":60}}]}]"""
    )
    assertTrue(LimiterRules.Groups.normalizeGroups(localTokens("10")).isSuccess)
    for (threshold in listOf("0", "-1", "0.5", "9007199254740992")) {
        assertTrue("threshold=$threshold", LimiterRules.Groups.normalizeGroups(localTokens(threshold)).isFailure)
    }
    assertTrue(
        LimiterRules.Groups.normalizeGroups(
            limiterJson("""[{"conditions":[{"sourceId":"local","metric":"tokens","comparison":"gte","threshold":10,"window":{"reset":"fixed","seconds":59}}]}]""")
        ).isFailure
    )
    assertTrue(
        LimiterRules.Groups.normalizeGroups(
            limiterJson("""[{"conditions":[{"sourceId":"local","metric":"tokens","comparison":"gte","threshold":10,"models":["outside"],"source":{"id":"local","label":"local","models":["allowed"]},"window":{"reset":"fixed","seconds":60}}]}]""")
        ).isFailure
    )
}

@Test
fun free_model_exempts_pure_credit_balance_but_keeps_local_and_and_branch_blocks() {
    val balance = balanceCondition("")
    val token = localCondition(LimiterRules.Metric.TOKENS, 100.0, join = LimiterRules.Join.AND)
    val facts = accountFacts(0.0, "积分")
    val isFree: (String, String) -> Boolean = { _, model -> model.equals("free-a", ignoreCase = true) }

    val balanceOnly = accountWithGroups(listOf(groupOf(balance)))
    assertFalse(LimiterRules.blockedWithLookup(balanceOnly, "free-a", facts, emptyMap(), 1000, lookupFree = isFree))
    assertTrue(LimiterRules.blockedWithLookup(balanceOnly, "paid-b", facts, emptyMap(), 1000, lookupFree = isFree))
    assertTrue(LimiterRules.blockedWithLookup(balanceOnly, "", facts, emptyMap(), 1000, lookupFree = isFree))

    val andGroup = accountWithGroups(listOf(groupOf(balance, token)))
    val andCounts = mapOf(tokenCountFor("account", token, 120, 1))
    assertTrue(LimiterRules.blockedWithLookup(andGroup, "free-a", facts, andCounts, 1000, lookupFree = isFree))

    val tokenOnlyCondition = localCondition(LimiterRules.Metric.TOKENS, 100.0)
    val tokenOnly = accountWithGroups(listOf(groupOf(tokenOnlyCondition)))
    val tokenCounts = mapOf(tokenCountFor("account", tokenOnlyCondition, 120, 1))
    assertTrue(LimiterRules.blockedWithLookup(tokenOnly, "free-a", facts, tokenCounts, 1000, lookupFree = isFree))
}

@Test
fun unmatched_branch_token_hit_does_not_prevent_free_model_exemption() {
    val balance = balanceCondition("")
    val tokens = localCondition(LimiterRules.Metric.TOKENS, 100.0)
    val requests = localCondition(LimiterRules.Metric.REQUESTS, 100.0, join = LimiterRules.Join.AND)
    val account = accountWithGroups(listOf(groupOf(balance, tokens, requests)))
    val facts = accountFacts(0.0, "积分")
    val counts = mapOf(
        tokenCountFor("account", tokens, 120, 5),
        tokenCountFor("account", requests, 120, 5),
    )
    val isFree: (String, String) -> Boolean = { _, model -> model.equals("free-a", ignoreCase = true) }
    assertFalse(LimiterRules.blockedWithLookup(account, "free-a", facts, counts, 1000, lookupFree = isFree))
    assertTrue(LimiterRules.blockedWithLookup(account, "paid-b", facts, counts, 1000, lookupFree = isFree))
}

@Test
fun other_model_token_branch_does_not_block_free_model_in_models_target() {
    val balance = balanceCondition("")
    val paidTokens = localCondition(LimiterRules.Metric.TOKENS, 100.0, models = listOf("paid-b"))
    val facts = accountFacts(0.0, "积分")
    val counts = mapOf(tokenCountFor("account", paidTokens, 120, 1, mapOf("paid-b" to LimiterRules.ModelCount(120, 1))))
    val isFree: (String, String) -> Boolean = { _, model -> model.equals("free-a", ignoreCase = true) }

    val modelsTarget = accountWithGroups(listOf(groupOf(balance, paidTokens)))
    assertFalse(LimiterRules.blockedWithLookup(modelsTarget, "free-a", facts, counts, 1000, lookupFree = isFree))
    assertTrue(LimiterRules.blockedWithLookup(modelsTarget, "paid-b", facts, counts, 1000, lookupFree = isFree))
    assertTrue(LimiterRules.blockedWithLookup(modelsTarget, "paid-c", facts, counts, 1000, lookupFree = isFree))

    val wholeAccount = groupOf(balance, paidTokens).copy(target = LimiterRules.Target.ACCOUNT)
    val accountTarget = accountWithGroups(listOf(wholeAccount))
    assertTrue(LimiterRules.blockedWithLookup(accountTarget, "free-a", facts, counts, 1000, lookupFree = isFree))
    assertTrue(LimiterRules.blockedWithLookup(accountTarget, "paid-b", facts, counts, 1000, lookupFree = isFree))
}

@Test
fun non_credit_and_model_scoped_quotas_are_not_exempted() {
    val isFree: (String, String) -> Boolean = { _, model -> model.equals("free-a", ignoreCase = true) }
    for ((unit, sourceId) in listOf("%" to "window", "次" to "daily_calls", "tokens" to "daily_tokens", "" to "coding:5h")) {
        val cond = balanceCondition(sourceId)
        val account = accountWithGroups(listOf(groupOf(cond)))
        val facts = accountFacts(0.0, unit, listOf(unitSource(sourceId, unit, 0.0)))
        assertTrue("unit=$unit source=$sourceId", LimiterRules.blockedWithLookup(account, "free-a", facts, emptyMap(), 1000, lookupFree = isFree))
    }
    for ((unit, expectedBlocked) in listOf("%" to true, "次" to true, "积分" to false, "credits" to false, "" to false)) {
        val cond = balanceCondition("")
        val account = accountWithGroups(listOf(groupOf(cond)))
        val facts = accountFacts(0.0, unit)
        assertEquals("primary unit=$unit", expectedBlocked, LimiterRules.blockedWithLookup(account, "free-a", facts, emptyMap(), 1000, lookupFree = isFree))
    }
    val walletCond = balanceCondition("wallet:daily")
    val walletAccount = accountWithGroups(listOf(groupOf(walletCond)))
    val walletFacts = accountFacts(0.0, "积分", listOf(unitSource("wallet:daily", "积分", 0.0)))
    assertFalse(LimiterRules.blockedWithLookup(walletAccount, "free-a", walletFacts, emptyMap(), 1000, lookupFree = isFree))

    val scopedCond = balanceCondition("wallet:daily", listOf("free-a"))
    val scopedAccount = accountWithGroups(listOf(groupOf(scopedCond)))
    assertTrue(LimiterRules.blockedWithLookup(scopedAccount, "free-a", walletFacts, emptyMap(), 1000, lookupFree = isFree))
}

private fun assertMultiplier(expected: Double?, json: String) {
    val actual = LimiterRules.multiplierOf(obj(json))
    if (expected == null) {
        assertNull("expected null for $json but was $actual", actual)
    } else {
        assertNotNull("expected $expected for $json but was null", actual)
        assertEquals("for $json", expected, actual!!, 0.0)
    }
}

@Test
fun parses_numeric_multipliers_before_credit_strings() {
    assertMultiplier(0.0, """{"billingEffectiveMultiplier":0,"billingMultiplier":0.5,"pointsMultiplier":0.5,"credits":"x0 credits"}""")
    assertMultiplier(1.0, """{"billingMultiplier":1,"credits":"x1 credits"}""")
    assertMultiplier(0.0, """{"billingEffectiveMultiplier":null,"billingMultiplier":0}""")
    assertMultiplier(null, """{"billingEffectiveMultiplier":-1,"credits":"x0 credits"}""")
}

@Test
fun parses_credit_display_strings() {
    assertMultiplier(0.0, """{"credits":"x0.00 credits"}""")
    assertMultiplier(0.0, """{"credits":"x0.0"}""")
    assertMultiplier(0.0, """{"credits":"×0 credits"}""")
    assertMultiplier(0.5, """{"credits":"x0.5 credits"}""")
    assertMultiplier(1.33, """{"credits":"x1.33 credits"}""")
    assertMultiplier(null, """{"credits":"低"}""")
    assertMultiplier(null, """{"credits":""}""")
    assertMultiplier(null, """{}""")
}

@Test
fun negative_non_finite_and_generic_fields_are_rejected() {
    assertMultiplier(null, """{"billingMultiplier":"x"}""")
    assertMultiplier(null, """{"credits":"xNaN credits"}""")
    assertMultiplier(null, """{"billingEffectiveMultiplier":-1}""")
    assertMultiplier(null, """{"billingMultiplier":-0.5}""")
    assertMultiplier(null, """{"credits":-1}""")
    assertMultiplier(null, """{"credits":"x-1 credits"}""")
    assertMultiplier(null, """{"credits":"-0"}""")
    assertFalse(LimiterRules.isZeroMultiplier(-0.0))
    assertTrue(LimiterRules.isZeroMultiplier(0.0))
    assertMultiplier(null, """{"rate":0}""")
    assertMultiplier(null, """{"multiplier":0}""")
}

@Test
fun parses_alternate_credit_fields_and_free_labels() {
    assertMultiplier(0.0, """{"credits":"免费"}""")
    assertMultiplier(0.0, """{"credits":"Free"}""")
    assertMultiplier(0.7, """{"credits":"0.7x"}""")
    assertMultiplier(0.0, """{"credits":"0x"}""")
    assertMultiplier(0.0, """{"creditMultiplier":"x0"}""")
    assertMultiplier(1.0, """{"creditMultiplier":"x1"}""")
    assertMultiplier(0.0, """{"credits":0}""")
}

@Test
fun find_model_entry_prefers_id_over_name() {
    val manifest = listOf(
        obj("""{"id":"glm-free","name":"glm-5","billingEffectiveMultiplier":0}"""),
        obj("""{"id":"glm-5","name":"GLM 5 Paid","billingEffectiveMultiplier":1}"""),
    )
    val matched = LimiterRules.findModelEntry(manifest, "glm-5")!!
    assertEquals("glm-5", (matched["id"] as JsonPrimitive).content)
    assertEquals(1.0, LimiterRules.multiplierOf(matched)!!, 0.0)
    val byName = LimiterRules.findModelEntry(manifest, "GLM 5 Paid")!!
    assertEquals("glm-5", (byName["id"] as JsonPrimitive).content)
    assertNull(LimiterRules.findModelEntry(manifest, ""))
}

@Test
fun free_model_cache_reuses_lookup_across_accounts() {
    val cache = LimiterRules.FreeModelCache()
    var lookups = 0
    val balance = balanceCondition("")
    val account = accountWithGroups(listOf(groupOf(balance)))
    val facts = accountFacts(0.0, "积分")
    for (model in listOf("free-a", "FREE-A", " free-a ", "Free-A")) {
        assertFalse(
            LimiterRules.blockedWithLookup(account, model, facts, emptyMap(), 1000, lookupFree = { _, name ->
                cache.isFreeWith("raccoon", name) { _, target ->
                    lookups += 1
                    target.equals("free-a", ignoreCase = true)
                }
            })
        )
    }
    assertEquals(1, lookups)
}

@Test
fun fallback_remaining_covers_dumate_legacy_shape_without_affecting_explicit_null_or_multi_windows() {
    val legacyDumate = obj(
        """{"provider":"dumate","unit":"积分","quotaSources":[{"id":"points","label":"搭子积分","provider":"dumate","remaining":5310.0,"total":5310.0,"used":0.0,"unit":"积分","unlimited":false}],"windows":[{"label":"搭子积分","name":"搭子积分","balance":5310.0,"remaining":5310.0,"total":5310.0,"used":0.0,"unit":"积分","aside":false}]}"""
    )
    val parsed = LimiterRules.Sources.parse(legacyDumate)
    assertEquals(5310.0, parsed.remaining!!, 0.0)
    assertEquals(1, parsed.sources.size)
    assertEquals("积分", parsed.unit)
    val factsMap = mapOf("dumate-1" to parsed)
    val account = obj("""{"id":"dumate-1","provider":"dumate"}""")
    val defaultCond = LimiterRules.Condition(
        join = LimiterRules.Join.OR,
        sourceId = "account",
        metric = LimiterRules.Metric.REMAINING,
        comparison = LimiterRules.Comparison.LT,
        threshold = 6000.0,
    )
    val reading = LimiterRules.read(account, defaultCond, factsMap, emptyMap(), 1000)
    assertTrue(reading.known)
    assertEquals(5310.0, reading.value!!, 0.0)
    assertTrue(reading.hit)

    val explicitNull = obj("""{"available":null,"unit":"积分","quotaSources":[{"id":"meter:a","remaining":100.0,"unit":"积分"}]}""")
    assertNull(LimiterRules.Sources.parse(explicitNull).remaining)
    val rollingWindow = obj("""{"unit":"credits","windows":[{"label":"Credits","remaining":45.0,"limit":50.0,"remainingPercent":90.0,"resetsAt":1800000000000,"unit":"credits"}]}""")
    assertNull(LimiterRules.Sources.parse(rollingWindow).remaining)
}

@Test
fun time_window_skip_and_deprioritize_work_and_are_not_exempt_on_free_models() {
    val mon1000 = ms("2026-06-08T10:00:00+08:00")
    val mon1200 = ms("2026-06-08T12:00:00+08:00")
    val mon1500 = ms("2026-06-08T15:00:00+08:00")
    val cond = LimiterRules.Condition(
        join = LimiterRules.Join.OR,
        sourceId = "schedule",
        models = emptyList(),
        metric = LimiterRules.Metric.TIME_WINDOW,
        comparison = LimiterRules.Comparison.GTE,
        threshold = 0.0,
        schedule = TimeSchedule(
            mode = TimeScheduleMode.EXCLUDE,
            days = listOf(1, 2, 3, 4, 5),
            ranges = listOf(TimeRange("09:00", "12:00")),
            utcOffsetMinutes = 480,
        ),
    )
    val skipAccount = accountWithGroups(listOf(groupOf(cond)))
    val isFree: (String, String) -> Boolean = { _, model -> model.equals("free-a", ignoreCase = true) }

    val info = LimiterRules.actionInfoWithLookup(skipAccount, "free-a", LimiterRules.Action.SKIP, emptyMap(), emptyMap(), mon1000, lookupFree = isFree)
    assertNotNull(info)
    val (reason, resetAt) = info!!
    assertTrue("reason=$reason", reason.contains("限制时段"))
    assertEquals(mon1200, resetAt)

    assertNull(LimiterRules.actionInfoWithLookup(skipAccount, "paid-b", LimiterRules.Action.SKIP, emptyMap(), emptyMap(), mon1500, lookupFree = isFree))

    val depAccount = accountWithGroups(listOf(groupOf(cond).copy(action = LimiterRules.Action.DEPRIORITIZE)))
    assertNull(LimiterRules.actionInfoWithLookup(depAccount, "paid-b", LimiterRules.Action.SKIP, emptyMap(), emptyMap(), mon1000, lookupFree = isFree))
    val depInfo = LimiterRules.actionInfoWithLookup(depAccount, "paid-b", LimiterRules.Action.DEPRIORITIZE, emptyMap(), emptyMap(), mon1000, lookupFree = isFree)
    assertNotNull(depInfo)
    assertEquals(mon1200, depInfo!!.second)
}

@Test
fun time_window_group_normalization_validates_schedule() {
    val valid = """[{"enabled":true,"action":"deprioritize","target":"models","conditions":[{"sourceId":"schedule","metric":"time_window","schedule":{"mode":"exclude","days":[1,2,3,4,5],"ranges":[{"start":"09:00","end":"18:00"}],"utcOffsetMinutes":480}}]}]"""
    val normalized = LimiterRules.Groups.normalizeGroups(limiterJson(valid)).getOrThrow()
    assertEquals(1, normalized.size)
    assertEquals(LimiterRules.Action.DEPRIORITIZE, normalized[0].action)
    assertEquals(LimiterRules.Metric.TIME_WINDOW, normalized[0].conditions[0].metric)
    assertEquals("schedule", normalized[0].conditions[0].sourceId)

    val badRanges = valid.replace("""[{"start":"09:00","end":"18:00"}]""", "[]")
    assertTrue(LimiterRules.Groups.normalizeGroups(limiterJson(badRanges)).isFailure)
    val equalRange = valid.replace("""[{"start":"09:00","end":"18:00"}]""", """[{"start":"09:00","end":"09:00"}]""")
    assertTrue(LimiterRules.Groups.normalizeGroups(limiterJson(equalRange)).isFailure)
}

@Test
fun legacy_script_window_source_id_falls_back_by_unique_label() {
    val saved = unitSource("window:script-0", "积分", 147.0).copy(label = "Credits", provider = "raccoon")
    val cond = balanceCondition("window:script-0").copy(threshold = 200.0, source = saved)

    val dailyPool = unitSource("window:script:Daily pool", "积分", 500.0).copy(label = "Daily pool")
    val credits = unitSource("window:script:Credits", "积分", 147.0).copy(label = "Credits")

    val account = accountWithGroups(listOf(groupOf(cond)))
    val factsWithDaily = accountFacts(147.0, "积分", listOf(dailyPool, credits))
    val factsWithoutDaily = accountFacts(147.0, "积分", listOf(credits))
    for (facts in listOf(factsWithDaily, factsWithoutDaily)) {
        val reading = LimiterRules.read(account, cond, facts, emptyMap(), 1_000)
        assertTrue("legacy script-0 should resolve to window:script:Credits", reading.known)
        assertEquals(147.0, reading.value!!, 0.0)
        assertTrue(reading.hit)
        assertTrue(LimiterRules.exemptableBalanceCondition(account, cond, facts, reading))
    }
}

@Test
fun legacy_script_window_fallback_rejects_missing_or_ambiguous_labels_and_non_legacy_ids() {
    val creditsA = unitSource("window:script:Credits", "积分", 100.0).copy(label = "Credits")
    val creditsB = unitSource("window:script:Credits-2", "积分", 200.0).copy(label = "Credits")

    val noLabel = balanceCondition("window:script-0")
    val account = accountWithGroups(listOf(groupOf(noLabel)))
    val singleFacts = accountFacts(100.0, "积分", listOf(creditsA))
    assertFalse(LimiterRules.read(account, noLabel, singleFacts, emptyMap(), 1_000).known)

    val ambiguousSaved = unitSource("window:script-0", "积分", 100.0).copy(label = "Credits")
    val ambiguous = balanceCondition("window:script-0").copy(source = ambiguousSaved)
    val dupFacts = accountFacts(100.0, "积分", listOf(creditsA, creditsB))
    assertFalse(LimiterRules.read(account, ambiguous, dupFacts, emptyMap(), 1_000).known)

    val nonLegacySaved = unitSource("window:other:Credits", "积分", 100.0).copy(label = "Credits")
    val nonLegacy = balanceCondition("window:other:Credits").copy(source = nonLegacySaved)
    assertFalse(LimiterRules.read(account, nonLegacy, singleFacts, emptyMap(), 1_000).known)
}

@Test
fun merge_or_time_reason_picks_latest_recovery_and_permanent_dominates() {
    var reason = LimiterRules.mergeOrTimeReason(null, "a" to 100L)
    reason = LimiterRules.mergeOrTimeReason(reason, "b" to 300L)
    reason = LimiterRules.mergeOrTimeReason(reason, "c" to 200L)
    assertEquals("b" to 300L, reason)
    var permanent = LimiterRules.mergeOrTimeReason("p" to 0L, "late" to 500L)
    permanent = LimiterRules.mergeOrTimeReason(permanent, "later" to 900L)
    assertEquals("p" to 0L, permanent)
    assertEquals("x" to 900L, LimiterRules.mergeOrTimeReason("y" to 100L, "x" to 900L))
}

// ---------------------------------------------------------------------------
// Extra coverage: model catalog free lookup, legacy bridge, disable, sources rows
// ---------------------------------------------------------------------------

@Test
fun model_free_lookup_uses_manifest_multiplier_by_id_or_name() {
    val manifest = listOf(
        obj("""{"id":"glm-free","name":"glm-5","billingEffectiveMultiplier":0}"""),
        obj("""{"id":"paid","name":"Paid","billingEffectiveMultiplier":1}"""),
    )
    val lookup: (String) -> List<JsonObject> = { manifest }
    assertTrue(LimiterRules.isFreeModel("raccoon", "GLM-FREE", lookup))
    assertTrue(LimiterRules.isFreeModel("raccoon", "GLM-5", lookup))
    assertFalse(LimiterRules.isFreeModel("raccoon", "paid", lookup))
    assertFalse(LimiterRules.isFreeModel("raccoon", "unknown", lookup))
    assertFalse(LimiterRules.isFreeModel("", "glm-free", lookup))
}

@Test
fun effective_groups_fall_back_to_legacy_rules_only_without_limiter_groups() {
    val legacy = listOf(
        LimiterRules.LegacyRule(kind = LimiterRules.LegacyKind.BALANCE, threshold = 100.0, enabled = true),
        LimiterRules.LegacyRule(kind = LimiterRules.LegacyKind.TOKEN, action = LimiterRules.LegacyAction.DISABLE, threshold = 1000.0, period = 3600L, reset = LimiterRules.LegacyReset.FIXED),
    )
    val account = obj("""{"id":"account"}""")
    val groups = LimiterRules.Groups.effectiveGroups(account) { legacy }
    assertEquals(2, groups.size)
    assertEquals(LimiterRules.Target.ACCOUNT, groups[0].target)
    assertEquals(LimiterRules.Action.SKIP, groups[0].action)
    assertEquals(LimiterRules.Metric.REMAINING, groups[0].conditions[0].metric)
    assertEquals(LimiterRules.Comparison.LT, groups[0].conditions[0].comparison)
    assertEquals(100.0, groups[0].conditions[0].threshold, 0.0)
    assertNull(groups[0].conditions[0].window)
    assertEquals(LimiterRules.Action.DISABLE, groups[1].action)
    assertEquals(LimiterRules.Metric.TOKENS, groups[1].conditions[0].metric)
    assertEquals(LimiterRules.Comparison.GTE, groups[1].conditions[0].comparison)
    assertEquals(3600L, groups[1].conditions[0].window?.seconds)
    assertEquals(LimiterRules.Reset.FIXED, groups[1].conditions[0].window?.reset)

    // legacy_rules round trip keeps only convertible shapes.
    val back = LimiterRules.Groups.legacyRules(groups)
    assertEquals(legacy, back)

    // An explicit limiterGroups key wins and invalid values yield no groups (no legacy fallback).
    val explicit = obj("""{"id":"account","limiterGroups":[]}""")
    assertTrue(LimiterRules.Groups.effectiveGroups(explicit) { legacy }.isEmpty())
    val invalid = obj("""{"id":"account","limiterGroups":{}}""")
    assertTrue(LimiterRules.Groups.effectiveGroups(invalid) { legacy }.isEmpty())
}

@Test
fun legacy_groups_bridge_filters_non_convertible_shapes() {
    fun group(
        metric: LimiterRules.Metric,
        comparison: LimiterRules.Comparison,
        threshold: Double,
        target: LimiterRules.Target = LimiterRules.Target.ACCOUNT,
        action: LimiterRules.Action = LimiterRules.Action.SKIP,
        sourceId: String = "",
        models: List<String> = emptyList(),
        window: LimiterRules.Window? = null,
        enabled: Boolean = true,
    ) = LimiterRules.Group(
        enabled = enabled,
        action = action,
        target = target,
        conditions = listOf(
            LimiterRules.Condition(
                sourceId = sourceId,
                models = models,
                metric = metric,
                comparison = comparison,
                threshold = threshold,
                window = window,
            )
        ),
    )
    val groups = listOf(
        group(LimiterRules.Metric.TOKENS, LimiterRules.Comparison.GTE, 500.0, window = LimiterRules.Window(reset = LimiterRules.Reset.DAILY)),
        group(LimiterRules.Metric.TOKENS, LimiterRules.Comparison.GTE, 500.0, window = LimiterRules.Window(reset = LimiterRules.Reset.DAILY, utcOffsetMinutes = 480)),
        group(LimiterRules.Metric.TOKENS, LimiterRules.Comparison.GTE, 500.0, window = LimiterRules.Window(reset = LimiterRules.Reset.FIXED, seconds = 1_000)),
        group(LimiterRules.Metric.TOKENS, LimiterRules.Comparison.GTE, 500.0, window = LimiterRules.Window(reset = LimiterRules.Reset.FIXED, seconds = 3_600)),
        group(LimiterRules.Metric.TOKENS, LimiterRules.Comparison.GTE, 500.0, target = LimiterRules.Target.MODELS, window = LimiterRules.Window(seconds = 3_600)),
        group(LimiterRules.Metric.TOKENS, LimiterRules.Comparison.GTE, 500.0, sourceId = "wallet", window = LimiterRules.Window(seconds = 3_600)),
        group(LimiterRules.Metric.REMAINING, LimiterRules.Comparison.LTE, 0.0),
        group(LimiterRules.Metric.REMAINING, LimiterRules.Comparison.LT, 100.0, action = LimiterRules.Action.DEPRIORITIZE),
        group(LimiterRules.Metric.REMAINING, LimiterRules.Comparison.LT, 100.0, action = LimiterRules.Action.DISABLE, enabled = false),
    )
    val rules = LimiterRules.Groups.legacyRules(groups)
    assertEquals(3, rules.size)
    assertEquals(LimiterRules.LegacyKind.TOKEN, rules[0].kind)
    assertEquals(LimiterRules.LegacyReset.DAILY, rules[0].reset)
    assertEquals(0L, rules[0].period)
    assertEquals(500.0, rules[0].threshold, 0.0)
    assertEquals(LimiterRules.LegacyKind.TOKEN, rules[1].kind)
    assertEquals(LimiterRules.LegacyReset.FIXED, rules[1].reset)
    assertEquals(3_600L, rules[1].period)
    // A disabled DISABLE group with an explicit positive balance threshold is still representable.
    assertEquals(LimiterRules.LegacyKind.BALANCE, rules[2].kind)
    assertEquals(LimiterRules.LegacyReset.FIXED, rules[2].reset)
    assertEquals(0L, rules[2].period)
    assertEquals(100.0, rules[2].threshold, 0.0)
    assertEquals(LimiterRules.LegacyAction.DISABLE, rules[2].action)
    assertFalse(rules[2].enabled)
}

@Test
fun describe_groups_summarizes_enabled_and_conditions() {
    assertEquals("限制器 → 无条件组（不限制）", LimiterRules.Groups.describeGroups(emptyList()))
    val groups = listOf(
        groupOf(balanceCondition(""), balanceCondition("wallet")),
        groupOf(balanceCondition("")).copy(enabled = false),
    )
    assertEquals("限制器 → 2 个条件组（1 个启用），3 条条件", LimiterRules.Groups.describeGroups(groups))
}

@Test
fun disable_hit_requires_a_hit_disable_group() {
    // Legacy rules read the account-level remaining balance (record.remaining), not a named source.
    val facts = mapOf("account" to LimiterRules.SourceFacts(sources = listOf(source("daily", 0.0)), remaining = 0.0))
    val account = obj("""{"id":"account"}""")
    val disabledGroup = groupOf(balancePlain("daily").copy(sourceId = "", comparison = LimiterRules.Comparison.LT))
        .copy(action = LimiterRules.Action.DISABLE, target = LimiterRules.Target.ACCOUNT)
    assertTrue(LimiterRules.disableHit(account, facts, emptyMap(), 1000) { listOf(LimiterRules.LegacyRule(kind = LimiterRules.LegacyKind.BALANCE, threshold = 10.0, enabled = true, action = LimiterRules.LegacyAction.DISABLE)) })
    assertTrue(LimiterRules.Groups.legacyRules(listOf(disabledGroup)).single().action == LimiterRules.LegacyAction.DISABLE)
    assertFalse(
        LimiterRules.disableHit(accountWithGroups(listOf(groupOf(balancePlain("daily")).copy(action = LimiterRules.Action.SKIP))), facts, emptyMap(), 1000)
    )
    val disableNoHit = accountWithGroups(listOf(groupOf(balancePlain("daily")).copy(action = LimiterRules.Action.DISABLE)))
    assertFalse(LimiterRules.disableHit(disableNoHit, factsOf(source("daily", 100.0)), emptyMap(), 1000))
}

@Test
fun normalize_groups_rejects_malformed_shapes_and_bad_windows() {
    val malformed = listOf(
        """{}""",
        """[not-a-group]""",
        """[{"conditions":[]}]""",
        """[{"conditions":[{"metric":"time_window"}]}]""",
        """[{"conditions":[{"sourceId":"account","metric":"remaining_percent","comparison":"lte","threshold":101}]}]""",
        """[{"conditions":[{"sourceId":"account","metric":"remaining","comparison":"lte","threshold":-1}]}]""",
        """[{"conditions":[{"sourceId":"account","metric":"remaining","comparison":"lt","threshold":"10"}]}]""",
        """[{"conditions":[{"sourceId":"account","metric":"tokens","comparison":"gte","threshold":10}]}]""",
        """[{"conditions":[{"sourceId":"account","metric":"tokens","comparison":"gte","threshold":10,"window":{"reset":"fixed","seconds":60,"utcOffsetMinutes":900}}]}]""",
        """[{"conditions":[{"sourceId":"account","metric":"tokens","comparison":"gte","threshold":10,"window":{"reset":"bogus","seconds":60}}]}]""",
        """[{"conditions":[{"sourceId":"wallet","metric":"remaining","comparison":"lt","threshold":1,"source":{"id":"other","label":"x"}}]}]""",
        """[{"conditions":[{"sourceId":"account","metric":"remaining","comparison":"lt","threshold":1,"source":{"id":"account","label":"x","startsAt":-1}}]}]""",
        """[{"conditions":[{"sourceId":"account","metric":"remaining","comparison":"lt","threshold":1,"source":{"id":"account","label":"x","models":["m1"],"window":{"reset":"fixed","seconds":59}}}]}]""",
    )
    for (text in malformed) {
        assertTrue("should fail: $text", LimiterRules.Groups.normalizeGroups(limiterJson(text)).isFailure)
    }
    // Models are trimmed, de-duplicated and sorted; a normalized group is parseable again.
    val normalized = LimiterRules.Groups.normalizeGroups(
        limiterJson("""[{"conditions":[{"sourceId":" wallet ","metric":"remaining","comparison":"lt","threshold":5,"models":["b"," a ","a",""]}]}]""")
    ).getOrThrow()
    assertEquals("wallet", normalized[0].conditions[0].sourceId)
    assertEquals(listOf("a", "b"), normalized[0].conditions[0].models)
    val roundTrip = LimiterRules.Groups.normalizeGroups(LimiterRules.Groups.groupsToJson(normalized)).getOrThrow()
    assertEquals(normalized, roundTrip)
}

@Test
fun rows_for_shapes_account_and_local_rows_like_sources_rs() {
    val account = obj("""{"id":"acct-1"}""")
    val facts = mapOf("acct-1" to LimiterRules.SourceFacts(remaining = 10.0, unit = "积分"))

    val creditRows = LimiterRules.Sources.rowsFor(account, facts, "raccoon", { true })
    assertEquals(2, creditRows.size)
    val primary = creditRows[0] as JsonObject
    assertEquals("account", (primary["id"] as JsonPrimitive).content)
    assertEquals("总积分", (primary["label"] as JsonPrimitive).content)
    assertEquals("积分", (primary["unit"] as JsonPrimitive).content)
    assertEquals(10.0, (primary["remaining"] as JsonPrimitive).content.toDouble(), 0.0)
    val local = creditRows[1] as JsonObject
    assertEquals("local", (local["id"] as JsonPrimitive).content)
    assertEquals("本地用量保护", (local["label"] as JsonPrimitive).content)
    assertEquals("true", (local["localOnly"] as JsonPrimitive).content)
    assertEquals("true", (local["localEstimate"] as JsonPrimitive).content)

    val nonCreditRows = LimiterRules.Sources.rowsFor(account, facts, "raccoon", { true }, { false }).let { rows ->
        LimiterRules.Sources.rowsFor(account, mapOf("acct-1" to LimiterRules.SourceFacts(remaining = 10.0, unit = "次")), "raccoon", { true })
    }
    assertEquals("账号主额度", ((nonCreditRows[0] as JsonObject)["label"] as JsonPrimitive).content)

    val codeArtsRows = LimiterRules.Sources.rowsFor(account, facts, "codearts", { true }, { true })
    assertEquals(1, codeArtsRows.size)
    assertEquals("account", ((codeArtsRows[0] as JsonObject)["id"] as JsonPrimitive).content)

    val noBalanceRows = LimiterRules.Sources.rowsFor(account, facts, "raccoon", { false })
    assertEquals(1, noBalanceRows.size)
    assertEquals("local", ((noBalanceRows[0] as JsonObject)["id"] as JsonPrimitive).content)
}

@Test
fun sources_current_for_and_account_models() {
    val account = obj("""{"id":"acct-1","usageConfigKey":"cfg-a"}""")
    val base = LimiterRules.SourceFacts(queryConfig = "")
    assertTrue(LimiterRules.Sources.currentFor(account, base))
    assertTrue(LimiterRules.Sources.currentFor(account, base.copy(queryConfig = "cfg-a")))
    assertFalse(LimiterRules.Sources.currentFor(account, base.copy(queryConfig = "cfg-b")))
    assertTrue(LimiterRules.Sources.currentFor(obj("""{"id":"acct-1"}"""), base.copy(queryConfig = "cfg-b")))
    assertTrue(LimiterRules.Sources.currentFor(obj("""{"id":"acct-1","usageConfigKey":7}"""), base.copy(queryConfig = "cfg-b")))

    val manifest = listOf(obj("""{"id":"glm-5","name":"GLM 5"}"""), obj("""{"id":"no-name"}"""), obj("""{"name":"missing-id"}"""))
    val models = LimiterRules.Sources.accountModels(manifest)
    assertEquals(2, models.size)
    assertEquals("GLM 5", ((models[0] as JsonObject)["name"] as JsonPrimitive).content)
    assertEquals("no-name", ((models[1] as JsonObject)["name"] as JsonPrimitive).content)
    assertEquals("no-name", ((models[1] as JsonObject)["id"] as JsonPrimitive).content)
}

@Test
fun sources_rows_for_marks_legacy_dumate_primary_row_and_keeps_custom_sources() {
    val legacyDumate = obj(
        """{"provider":"dumate","unit":"积分","quotaSources":[{"id":"points","label":"搭子积分","provider":"dumate","remaining":5310.0,"total":5310.0,"used":0.0,"unit":"积分","unlimited":false}]}"""
    )
    val facts = mapOf("dumate-1" to LimiterRules.Sources.parse(legacyDumate))
    val rows = LimiterRules.Sources.rowsFor(obj("""{"id":"dumate-1"}"""), facts, "dumate", { true })
    // dumate is usage-capable but not CodeArts: the primary row is inserted first,
    // the custom source stays, and the trailing local-usage row is appended.
    assertEquals(3, rows.size)
    val primary = rows[0] as JsonObject
    assertEquals("account", (primary["id"] as JsonPrimitive).content)
    assertEquals("总积分", (primary["label"] as JsonPrimitive).content)
    assertEquals(5310.0, (primary["remaining"] as JsonPrimitive).content.toDouble(), 0.0)
    assertEquals("points", ((rows[1] as JsonObject)["id"] as JsonPrimitive).content)
    assertEquals("local", ((rows[2] as JsonObject)["id"] as JsonPrimitive).content)
}

}
