package com.agent2api.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JUnit tests for [CostReport] — one test per upstream branch, with the upstream anchors named
 * in the test. Covers status/error success semantics, billable-token detection, normalization,
 * daily folding (cost / unpriced / cache / provider / account / bound), the bounded per-model
 * table (fast path, entry cap, overflow merge, byte budget, UTF-8 tie-break), range residuals,
 * the three row builders, provider inference from local-direct account ids, serde-compatible
 * float formatting and serialized byte sizes.
 */
class CostReportTest {

    // ── helpers ──────────────────────────────────────────────────────────────────────────

    private fun record(
        status: Int = 200,
        error: String? = null,
        isTest: Boolean = false,
        model: String = "gpt-4o",
        upstreamModel: String = "",
        provider: String = "openai",
        accountId: String = "acc-1",
        accountName: String = "main",
        prompt: Long = 100L,
        completion: Long = 20L,
        total: Long = 120L,
        cacheRead: Long = 0L,
        cacheCreation: Long = 0L,
        cost: Double? = 0.01,
    ): RequestUsageRecord = RequestUsageRecord(
        status = status,
        error = error,
        isTest = isTest,
        model = model,
        upstreamModel = upstreamModel,
        provider = provider,
        accountId = accountId,
        accountName = accountName,
        promptTokens = prompt,
        completionTokens = completion,
        totalTokens = total,
        cacheReadTokens = cacheRead,
        cacheCreationTokens = cacheCreation,
        costUsd = cost,
    )

    private fun model(
        model: String,
        requests: Long = 1L,
        tokens: Long = 1L,
        cost: Double = 0.0,
        unpriced: Long = 0L,
    ): ModelUsageAccum = ModelUsageAccum(model, requests, tokens, cost, unpriced)

    private fun day(
        date: String,
        requests: Long = 0L,
        successful: Long = 0L,
        tokens: Long = 0L,
        cost: Double = 0.0,
        unpriced: Long = 0L,
        models: List<ModelUsageAccum> = emptyList(),
        providers: List<ProviderUsageAccum> = emptyList(),
        accounts: List<AccountUsageAccum> = emptyList(),
    ): DailyUsageEntry = DailyUsageEntry(
        date = date,
        requests = requests,
        successful = successful,
        tokens = tokens,
        costUsd = cost,
        unpricedRequests = unpriced,
        modelTokens = models,
        providerStats = providers,
        accountStats = accounts,
    )

    /** Assert that a bounded table preserves every counter sum of its input. */
    private fun assertSumsPreserved(input: List<ModelUsageAccum>, out: List<ModelUsageAccum>) {
        assertEquals(input.sumOf { it.requests }, out.sumOf { it.requests })
        assertEquals(input.sumOf { it.tokens }, out.sumOf { it.tokens })
        assertEquals(input.sumOf { it.unpricedRequests }, out.sumOf { it.unpricedRequests })
        assertEquals(input.sumOf { it.costUsd }, out.sumOf { it.costUsd }, 1e-9)
    }

    // ── request-level semantics (record.rs 461-505) ───────────────────────────────────────

    @Test
    fun isSuccess_requires2xxAndNoError() {
        assertTrue(CostReport.isSuccess(record(status = 200)))
        assertTrue(CostReport.isSuccess(record(status = 204)))
        assertTrue(CostReport.isSuccess(record(status = 299, error = "")))
        assertFalse(CostReport.isSuccess(record(status = 199)))
        assertFalse(CostReport.isSuccess(record(status = 300)))
        // Streaming rows answer 200 before the body fails: status alone is not success.
        assertFalse(CostReport.isSuccess(record(status = 200, error = "stream aborted")))
        assertFalse(CostReport.isSuccess(record(status = 200, error = " ")))
        assertFalse(CostReport.isSuccess(record(status = 0)))
    }

    @Test
    fun hasBillableTokens_countsAnyPositiveTokenField() {
        assertTrue(CostReport.hasBillableTokens(record(prompt = 1, completion = 0, total = 1, cacheRead = 0, cacheCreation = 0)))
        assertTrue(CostReport.hasBillableTokens(record(prompt = 0, completion = 1, total = 1, cacheRead = 0, cacheCreation = 0)))
        assertTrue(CostReport.hasBillableTokens(record(prompt = 0, completion = 0, total = 0, cacheRead = 1, cacheCreation = 0)))
        assertTrue(CostReport.hasBillableTokens(record(prompt = 0, completion = 0, total = 0, cacheRead = 0, cacheCreation = 1)))
        // total_tokens alone is not billable (upstream 500-505).
        assertFalse(CostReport.hasBillableTokens(record(prompt = 0, completion = 0, total = 500, cacheRead = 0, cacheCreation = 0)))
        assertFalse(CostReport.hasBillableTokens(record(prompt = 0, completion = 0, total = 0)))
        assertFalse(CostReport.hasBillableTokens(record(prompt = -5, completion = -1, total = -6)))
    }

    @Test
    fun normalizedForAggregate_zeroesFailureTokensAndCost_butKeepsSuccess() {
        val failed = record(status = 500, prompt = 70, completion = 30, total = 100, cacheRead = 5, cacheCreation = 6, cost = 9.99)
        val normalized = CostReport.normalizedForAggregate(failed)
        assertEquals(0L, normalized.promptTokens)
        assertEquals(0L, normalized.completionTokens)
        assertEquals(0L, normalized.totalTokens)
        assertEquals(0L, normalized.cacheReadTokens)
        assertEquals(0L, normalized.cacheCreationTokens)
        assertNull(normalized.costUsd)
        // Idempotent.
        assertEquals(normalized, CostReport.normalizedForAggregate(normalized))

        val ok = record(status = 200, cost = 0.02)
        assertSame(ok, CostReport.normalizedForAggregate(ok))
        // Status 0 (in progress) is not a success either, but folding skips it entirely.
        assertNull(CostReport.normalizedForAggregate(record(status = 0, cost = 1.0)).costUsd)
    }

    @Test
    fun modelStatKey_prefersUpstreamModelName() {
        assertEquals("claude-sonnet-4", CostReport.modelStatKey("alias-name", "claude-sonnet-4"))
        assertEquals("alias-name", CostReport.modelStatKey("alias-name", ""))
        assertEquals("", CostReport.modelStatKey("", ""))
    }

    @Test
    fun pushModelAccum_mirrorsUpstreamArgumentOrder() {
        // Upstream signature: push_model_accum(acc, model, tokens, requests, cost, unpriced).
        val pushed = CostReport.pushModelAccum(emptyList(), "m", tokens = 120L, requests = 1L, costUsd = 0.5, unpricedRequests = 2L)
        assertEquals(listOf(ModelUsageAccum("m", requests = 1L, tokens = 120L, costUsd = 0.5, unpricedRequests = 2L)), pushed)
        val merged = CostReport.pushModelAccum(pushed, "m", tokens = 10L, requests = 3L, costUsd = 0.25, unpricedRequests = 1L)
        assertEquals(ModelUsageAccum("m", requests = 4L, tokens = 130L, costUsd = 0.75, unpricedRequests = 3L), merged[0])
        // Original is untouched.
        assertEquals(120L, pushed[0].tokens)
    }

    // ── daily folding (aggregate.rs 370-423) ──────────────────────────────────────────────

    @Test
    fun foldIntoDaily_skipsInProgressAndTestRows() {
        val base = CostReport.foldDay("2026-01-01", listOf(record()))
        val afterInProgress = CostReport.foldIntoDaily(base, record(status = 0))
        val afterTest = CostReport.foldIntoDaily(base, record(isTest = true))
        assertEquals(base, afterInProgress)
        assertEquals(base, afterTest)
        assertEquals(1L, base.requests)
        assertEquals(1L, base.successful)
    }

    @Test
    fun foldIntoDaily_successAccumulatesEveryCounter() {
        val next = CostReport.foldIntoDaily(
            DailyUsageEntry.empty("2026-01-01"),
            record(
                status = 200,
                provider = "openai",
                model = "client-name",
                upstreamModel = "gpt-4o-2024-08-06",
                accountId = "acc-1",
                accountName = "main",
                prompt = 100L,
                completion = 20L,
                total = 120L,
                cacheRead = 30L,
                cacheCreation = 10L,
                cost = 0.12,
            ),
        )
        assertEquals("2026-01-01", next.date)
        assertEquals(1L, next.requests)
        assertEquals(1L, next.successful)
        assertEquals(120L, next.tokens)
        assertEquals(30L, next.cacheHitTokens) // += cache_read_tokens
        assertEquals(100L, next.cacheInputTokens) // += prompt_tokens
        assertEquals(0.12, next.costUsd, 0.0)
        assertEquals(0L, next.unpricedRequests)
        // Model key is the upstream name.
        assertEquals(listOf(model("gpt-4o-2024-08-06", requests = 1L, tokens = 120L, cost = 0.12)), next.modelTokens)
        assertEquals(
            listOf(ProviderUsageAccum("openai", requests = 1L, successful = 1L, tokens = 120L, costUsd = 0.12, unpricedRequests = 0L)),
            next.providerStats,
        )
        assertEquals(
            listOf(AccountUsageAccum("acc-1", accountName = "main", provider = "openai", requests = 1L, successful = 1L, tokens = 120L, costUsd = 0.12, unpricedRequests = 0L)),
            next.accountStats,
        )
    }

    @Test
    fun foldIntoDaily_failureCountsRequestButNotSuccess_noCostNoTokens() {
        val next = CostReport.foldDay(
            "2026-01-01",
            listOf(record(status = 500, error = "upstream 500", cost = 9.99, prompt = 0, completion = 0, total = 0)),
        )
        assertEquals(1L, next.requests)
        assertEquals(0L, next.successful)
        // Not normalized: upstream fold adds the stored finite cost for any non-skipped row.
        assertEquals(9.99, next.costUsd, 0.0)
        assertEquals(0L, next.unpricedRequests) // no billable tokens
        assertEquals(0L, next.providerStats[0].successful)
        assertEquals(0L, next.accountStats[0].successful)
    }

    @Test
    fun foldIntoDaily_unpricedOnlyWhenBillableTokensAndCostIsNull() {
        // Billable tokens but no price → unpriced.
        val unpriced = CostReport.foldDay(
            "2026-01-01",
            listOf(record(cost = null, prompt = 100L, completion = 0L, total = 100L, cacheRead = 0L, cacheCreation = 0L)),
        )
        assertEquals(1L, unpriced.unpricedRequests)
        assertEquals(0.0, unpriced.costUsd, 0.0)
        assertEquals(1L, unpriced.modelTokens[0].unpricedRequests)

        // A price of 0.0 is still a price (free tier) → not unpriced.
        val free = CostReport.foldDay("2026-01-01", listOf(record(cost = 0.0)))
        assertEquals(0L, free.unpricedRequests)

        // No billable tokens and no price → not unpriced.
        val noTokens = CostReport.foldDay(
            "2026-01-01",
            listOf(record(cost = null, prompt = 0L, completion = 0L, total = 0L, cacheRead = 0L, cacheCreation = 0L)),
        )
        assertEquals(0L, noTokens.unpricedRequests)
    }

    @Test
    fun foldIntoDaily_treatsNanInfinityAndNegativeCostAsZero() {
        val nan = CostReport.foldDay("2026-01-01", listOf(record(cost = Double.NaN)))
        assertEquals(0.0, nan.costUsd, 0.0)
        assertEquals(0L, nan.unpricedRequests) // costUsd != null → not unpriced

        val infinity = CostReport.foldDay("2026-01-01", listOf(record(cost = Double.POSITIVE_INFINITY)))
        assertEquals(0.0, infinity.costUsd, 0.0)

        val negative = CostReport.foldDay("2026-01-01", listOf(record(cost = -5.0)))
        assertEquals(0.0, negative.costUsd, 0.0)
        assertEquals(0L, negative.unpricedRequests)
    }

    @Test
    fun foldIntoDaily_emptyProviderAndAccountStillCreateGroups() {
        val next = CostReport.foldDay(
            "2026-01-01",
            listOf(record(provider = "", accountId = "", accountName = "", cost = 0.02)),
        )
        assertEquals(listOf(ProviderUsageAccum("", requests = 1L, successful = 1L, tokens = 120L, costUsd = 0.02, unpricedRequests = 0L)), next.providerStats)
        assertEquals(listOf(AccountUsageAccum("", requests = 1L, successful = 1L, tokens = 120L, costUsd = 0.02, unpricedRequests = 0L)), next.accountStats)
    }

    @Test
    fun foldIntoDaily_legacyUnnormalizedFailureIsZeroedByNormalizationBeforeFold() {
        // Upstream 3.7.6 test "summary cost" equivalent: two priced successes + one legacy
        // failure row whose stale cost/tokens must be dropped by normalized_for_aggregate.
        val rows = listOf(
            record(status = 200, cost = 0.12, total = 120L),
            record(status = 200, cost = 0.08, total = 80L),
            record(status = 500, error = "boom", cost = 9.99, prompt = 55L, total = 55L),
        ).map { CostReport.normalizedForAggregate(it) }
        val next = CostReport.foldDay("2026-01-01", rows)
        assertEquals(3L, next.requests)
        assertEquals(2L, next.successful)
        assertEquals(0.20, next.costUsd, 1e-12)
        assertEquals(200L, next.tokens)
        assertEquals(0L, next.unpricedRequests)
    }

    @Test
    fun foldIntoDaily_doesNotMutateInputDay() {
        val before = day(
            "2026-01-01",
            requests = 1L,
            models = listOf(model("gpt-4o", requests = 1L, tokens = 10L, cost = 0.01)),
            providers = listOf(ProviderUsageAccum("openai", 1L, 1L, 10L, 0.01, 0L)),
        )
        val snapshot = before.copy(modelTokens = before.modelTokens.toList(), providerStats = before.providerStats.toList())
        val after = CostReport.foldIntoDaily(before, record(cost = 0.01))
        assertEquals(snapshot, before)
        assertEquals(2L, after.requests)
        assertEquals(1, after.modelTokens.size)
    }

    @Test
    fun foldIntoDaily_boundsModelTableAndDrainsLowestRankedModel() {
        // 200 existing models with 100..299 tokens, then a new model with 10 tokens: the new
        // one is ranked last and must be merged into "其他".
        val models = (0 until 200).map { i -> model("m%03d".format(i), requests = 1L, tokens = 100L + i) }
        val start = day("2026-01-01", models = models)
        val next = CostReport.foldIntoDaily(start, record(model = "cheap", prompt = 10L, completion = 0L, total = 10L, cost = 0.0))
        assertEquals(201, next.modelTokens.size)
        val overflow = next.modelTokens.last()
        assertEquals(CostReport.OVERFLOW_MODEL, overflow.model)
        assertEquals(1L, overflow.requests)
        assertEquals(10L, overflow.tokens)
        assertEquals(0.0, overflow.costUsd, 0.0)
        assertSumsPreserved(models + model("cheap", requests = 1L, tokens = 10L), next.modelTokens)
    }

    // ── bounded per-model table (record.rs 1163-1254) ────────────────────────────────────

    @Test
    fun boundModelAccum_smallListIsReturnedUnchanged() {
        val list = listOf(model("a"), model("b"))
        assertSame(list, CostReport.boundModelAccum(list))
        val empty = emptyList<ModelUsageAccum>()
        assertSame(empty, CostReport.boundModelAccum(empty))
    }

    @Test
    fun boundModelAccum_fastPathWhenOverflowBucketPresentAndFits() {
        val list = (0 until CostReport.MAX_MODEL_ENTRIES).map { model("m%03d".format(it)) } +
            ModelUsageAccum(CostReport.OVERFLOW_MODEL, 5L, 50L, 0.5, 0L)
        assertEquals(201, list.size)
        // Ceiling 200 * (3*6+160) + 6*6+160 + 201 + 1 is far below 64 KiB → untouched.
        assertTrue(CostReport.modelAccumCeiling(list) <= CostReport.MAX_MODEL_TOKENS_BYTES)
        assertSame(list, CostReport.boundModelAccum(list))
    }

    @Test
    fun boundModelAccum_exactBytesFastPathWhenCeilingExceedsBudget() {
        // 14 entries × 768-byte CJK names: the len*6+160 ceiling overshoots 64 KiB, but the real
        // serialized size fits, so upstream's `||` keeps the list untouched.
        val name = "模".repeat(256)
        val list = (0 until 14).map { model(name, requests = 1L, tokens = 100L) }
        assertTrue(CostReport.modelAccumCeiling(list) > CostReport.MAX_MODEL_TOKENS_BYTES)
        assertTrue(CostReport.serializedModelAccumListBytes(list) <= CostReport.MAX_MODEL_TOKENS_BYTES)
        assertSame(list, CostReport.boundModelAccum(list))
    }

    @Test
    fun boundModelAccum_keeps200AndBucketsTheRest() {
        val list = (0 until 201).map { model("m%03d".format(it), requests = 1L, tokens = 1L, cost = 0.01) }
        val out = CostReport.boundModelAccum(list)
        assertEquals(201, out.size)
        assertEquals("m000", out[0].model)
        assertEquals("m199", out[199].model)
        assertEquals(CostReport.OVERFLOW_MODEL, out[200].model)
        assertEquals(1L, out[200].requests)
        assertEquals(1L, out[200].tokens)
        assertEquals(0.01, out[200].costUsd, 1e-12)
        assertSumsPreserved(list, out)
    }

    @Test
    fun boundModelAccum_mergesExistingOverflowBeforeDraining() {
        val list = (0 until 200).map { model("m%03d".format(it)) } +
            model(CostReport.OVERFLOW_MODEL, requests = 5L, tokens = 50L, cost = 0.5, unpriced = 2L) +
            model("m200")
        assertEquals(202, list.size)
        val out = CostReport.boundModelAccum(list)
        assertEquals(201, out.size)
        val overflow = out.last()
        assertEquals(CostReport.OVERFLOW_MODEL, overflow.model)
        assertEquals(6L, overflow.requests)
        assertEquals(51L, overflow.tokens)
        assertEquals(0.5, overflow.costUsd, 1e-12)
        assertEquals(2L, overflow.unpricedRequests)
        assertEquals(1, out.count { it.model == CostReport.OVERFLOW_MODEL })
        assertSumsPreserved(list, out)
    }

    @Test
    fun boundModelAccum_deprioritizesZeroTokenRows() {
        val zero = (0 until 200).map { model("z%03d".format(it), requests = 5L, tokens = 0L, unpriced = 1L) }
        val billed = model("hit", requests = 1L, tokens = 10L, cost = 0.1)
        val out = CostReport.boundModelAccum(zero + billed)
        assertEquals(201, out.size)
        assertEquals("hit", out[0].model)
        assertEquals("z000", out[1].model)
        assertEquals(CostReport.OVERFLOW_MODEL, out.last().model)
        assertEquals(5L, out.last().requests)
        assertEquals(0L, out.last().tokens)
        assertEquals(1L, out.last().unpricedRequests)
        assertSumsPreserved(zero + billed, out)
    }

    @Test
    fun boundModelAccum_tiesBreakByUtf8Bytes() {
        val names = (0 until 199).map { "x%03d".format(it) } + listOf("\uF900", "\uD83D\uDE00")
        val list = names.map { model(it) }
        assertEquals(201, list.size)
        // UTF-16 would order the surrogate pair before U+F900; Rust/UTF-8 orders U+F900 first.
        assertTrue("\uD83D\uDE00".compareTo("\uF900") < 0)
        val out = CostReport.boundModelAccum(list)
        assertEquals(201, out.size)
        assertEquals("\uF900", out[199].model)
        assertEquals(CostReport.OVERFLOW_MODEL, out[200].model)
        assertEquals(1L, out[200].requests)
    }

    @Test
    fun boundModelAccum_byteBudgetDropsTo197KeptEntries() {
        // 200 entries: i=000..099 → name 256 bytes → entry 330; i=100..199 → name 257 bytes
        // → entry 331. Exact list size 66_301 > 65_536. Sorted by tokens desc = i 199..0
        // (331-byte entries first). 331*100 + 330*96 = 64_780; 64_780 + 196 + 256 = 65_232 ≤
        // 65_536; +330 + 1 → 65_563 > 65_536 → keep 196, drain i=3..0 (tokens 1003..1000).
        val list = (0 until 200).map { i ->
            model("x".repeat(254) + "%02d".format(i), requests = 1L, tokens = 1000L + i)
        }
        assertEquals(330, CostReport.serializedModelAccumBytes(list[0]))
        assertEquals(331, CostReport.serializedModelAccumBytes(list[100]))
        assertEquals(66_301, CostReport.serializedModelAccumListBytes(list))
        val out = CostReport.boundModelAccum(list)
        assertEquals(197, out.size)
        assertEquals(1199L, out[0].tokens) // highest token count stays
        assertEquals(1004L, out[195].tokens)
        val overflow = out.last()
        assertEquals(CostReport.OVERFLOW_MODEL, overflow.model)
        assertEquals(4L, overflow.requests)
        assertEquals(4006L, overflow.tokens) // 1003 + 1002 + 1001 + 1000
        assertSumsPreserved(list, out)
    }

    @Test
    fun boundModelAccum_bucketsEverythingWhenASingleRowExceedsBudget() {
        val huge = "y".repeat(65_220)
        val list = (0 until 201).map { model(huge, requests = 1L, tokens = 1L) }
        assertTrue(CostReport.serializedModelAccumBytes(list[0]) + 1 + CostReport.OVERFLOW_BUCKET_BYTES > CostReport.MAX_MODEL_TOKENS_BYTES)
        val out = CostReport.boundModelAccum(list)
        assertEquals(1, out.size)
        assertEquals(CostReport.OVERFLOW_MODEL, out[0].model)
        assertEquals(201L, out[0].requests)
        assertEquals(201L, out[0].tokens)
        assertSumsPreserved(list, out)
    }

    @Test
    fun modelAccumCeiling_matchesUpstreamFormula() {
        // sum(len*6 + 160) + size + 1; "模型" is 6 UTF-8 bytes, "a" is 1.
        val list = listOf(ModelUsageAccum("模型"), ModelUsageAccum("a"))
        assertEquals((6L * 6 + 160) + (1L * 6 + 160) + 2 + 1, CostReport.modelAccumCeiling(list))
        assertEquals(0L + 0 + 1, CostReport.modelAccumCeiling(emptyList()))
    }

    // ── serialized sizes (mirror of serde_json::to_vec) ───────────────────────────────────

    @Test
    fun serializedModelAccumBytes_matchesCompactSerdeStruct() {
        val item = ModelUsageAccum("gpt-4o", requests = 3L, tokens = 100L, costUsd = 0.125, unpricedRequests = 1L)
        val expected = "{\"model\":\"gpt-4o\",\"requests\":3,\"tokens\":100,\"costUsd\":0.125,\"unpricedRequests\":1}"
        assertEquals(81, expected.toByteArray(Charsets.UTF_8).size)
        assertEquals(81, CostReport.serializedModelAccumBytes(item))

        val zeroCost = ModelUsageAccum("m", requests = 1L, tokens = 0L, costUsd = 0.0, unpricedRequests = 1L)
        val expectedZero = "{\"model\":\"m\",\"requests\":1,\"tokens\":0,\"costUsd\":0.0,\"unpricedRequests\":1}"
        assertEquals(expectedZero.toByteArray(Charsets.UTF_8).size, CostReport.serializedModelAccumBytes(zeroCost))
    }

    @Test
    fun serializedModelAccumBytes_escapesStringsLikeSerdeJson() {
        val item = ModelUsageAccum("a\"b\\c\n\t\u0001模型\uD83D\uDE00", requests = 1L, tokens = 2L, costUsd = 0.0, unpricedRequests = 0L)
        val expected = "{\"model\":\"a\\\"b\\\\c\\n\\t\\u0001模型\uD83D\uDE00\",\"requests\":1,\"tokens\":2,\"costUsd\":0.0,\"unpricedRequests\":0}"
        assertEquals(98, expected.toByteArray(Charsets.UTF_8).size)
        assertEquals(98, CostReport.serializedModelAccumBytes(item))

        // \b, \f and \r also use the short escapes.
        val controls = ModelUsageAccum(" \b\u000C\r", requests = 1L, tokens = 2L, costUsd = 0.0, unpricedRequests = 0L)
        assertEquals(78, CostReport.serializedModelAccumBytes(controls))
    }

    @Test
    fun serializedModelAccumListBytes_countsBracketsAndCommas() {
        val a = ModelUsageAccum("gpt-4o", requests = 3L, tokens = 100L, costUsd = 0.125, unpricedRequests = 1L)
        val b = ModelUsageAccum("m", requests = 1L, tokens = 0L, costUsd = 0.0, unpricedRequests = 1L)
        assertEquals(2, CostReport.serializedModelAccumListBytes(emptyList()))
        assertEquals(2 + 81, CostReport.serializedModelAccumListBytes(listOf(a)))
        assertEquals(2 + 81 + 72 + 1, CostReport.serializedModelAccumListBytes(listOf(a, b)))
    }

    @Test
    fun serdeJsonFloat_matchesRyuPrettyFormatting() {
        assertEquals("0.0", CostReport.serdeJsonFloat(0.0))
        assertEquals("-0.0", CostReport.serdeJsonFloat(-0.0))
        assertEquals("0.125", CostReport.serdeJsonFloat(0.125))
        assertEquals("0.5", CostReport.serdeJsonFloat(0.5))
        assertEquals("0.001", CostReport.serdeJsonFloat(0.001))
        assertEquals("0.0001", CostReport.serdeJsonFloat(0.0001))
        assertEquals("0.00001", CostReport.serdeJsonFloat(0.00001))
        assertEquals("123.45", CostReport.serdeJsonFloat(123.45))
        assertEquals("-2.5", CostReport.serdeJsonFloat(-2.5))
        assertEquals("100.0", CostReport.serdeJsonFloat(100.0))
        assertEquals("1000000000000000.0", CostReport.serdeJsonFloat(1e15))
        assertEquals("1500000000000000.0", CostReport.serdeJsonFloat(1.5e15))
        assertEquals("1234567890123456.0", CostReport.serdeJsonFloat(1234567890123456.0))
        // Out of the plain range → scientific, no '+' and no zero padding.
        assertEquals("1e16", CostReport.serdeJsonFloat(1e16))
        assertEquals("1.5e16", CostReport.serdeJsonFloat(1.5e16))
        assertEquals("1e-6", CostReport.serdeJsonFloat(1e-6))
        assertEquals("1.5e-6", CostReport.serdeJsonFloat(1.5e-6))
        assertEquals("2.5e-7", CostReport.serdeJsonFloat(2.5e-7))
        assertEquals("1e100", CostReport.serdeJsonFloat(1e100))
        assertEquals("1.7976931348623157e308", CostReport.serdeJsonFloat(Double.MAX_VALUE))
        // serde_json maps non-finite floats to null.
        assertEquals("null", CostReport.serdeJsonFloat(Double.NaN))
        assertEquals("null", CostReport.serdeJsonFloat(Double.POSITIVE_INFINITY))
        assertEquals("null", CostReport.serdeJsonFloat(Double.NEGATIVE_INFINITY))
    }

    // ── range aggregation (report.rs 155-256) ────────────────────────────────────────────

    @Test
    fun aggregateRange_closedBoundsOnlyInclusiveAndActiveDays() {
        val days = listOf(
            day("2025-12-31", requests = 9L, tokens = 90L),
            day("2026-01-01", requests = 2L, tokens = 20L),
            day("2026-01-02", requests = 0L, tokens = 0L),
            day("2026-01-03", requests = 3L, tokens = 30L),
            day("2026-01-04", requests = 7L, tokens = 70L),
        )
        val totals = CostReport.aggregateRange(days, "2026-01-01", "2026-01-03")
        assertEquals(5L, totals.requests)
        assertEquals(50L, totals.tokens)
        assertEquals(2L, totals.activeDays) // 01-02 has zero requests
        // Same-day range.
        val single = CostReport.aggregateRange(days, "2026-01-04", "2026-01-04")
        assertEquals(7L, single.requests)
    }

    @Test
    fun aggregateRange_emptyRangeHasZeroTotalsAndEmptyResidualGroups() {
        val totals = CostReport.aggregateRange(emptyList(), "2026-01-01", "2026-01-31")
        assertEquals(0L, totals.requests)
        assertEquals(0.0, totals.costUsd, 0.0)
        assertEquals(0L, totals.activeDays)
        assertTrue(totals.modelTotals.isEmpty())
        // Residual groups are always pushed, even when everything is zero (upstream parity).
        assertEquals(listOf(ProviderUsageAccum("")), totals.providerTotals)
        assertEquals(listOf(AccountUsageAccum("")), totals.accountTotals)
    }

    @Test
    fun aggregateRange_sumsScalarsInDateOrderRegardlessOfInputOrder() {
        val days = listOf(
            day("2026-01-03", requests = 1L, cost = 0.1),
            day("2026-01-01", requests = 1L, cost = 0.2),
            day("2026-01-02", requests = 1L, cost = 0.3),
        )
        val totals = CostReport.aggregateRange(days, "2026-01-01", "2026-01-03")
        assertEquals(3L, totals.requests)
        assertEquals(0.2 + 0.3 + 0.1, totals.costUsd, 0.0)
        assertEquals(0.6, totals.costUsd, 1e-12)
    }

    @Test
    fun aggregateRange_mergesModelRowsAndBoundsTheUnion() {
        val dayA = day("2026-01-01", models = (0 until 120).map { model("a%03d".format(it), tokens = 10L) })
        val dayB = day("2026-01-02", models = (0 until 120).map { model("b%03d".format(it), tokens = 10L) })
        val totals = CostReport.aggregateRange(listOf(dayA, dayB), "2026-01-01", "2026-01-02")
        assertEquals(201, totals.modelTotals.size) // 240 merged → 200 + 其他
        assertEquals(CostReport.OVERFLOW_MODEL, totals.modelTotals.last().model)
        assertEquals(40L, totals.modelTotals.last().requests)
        assertEquals(400L, totals.modelTotals.last().tokens)
        assertEquals(240L, totals.modelTotals.sumOf { it.requests })
        assertEquals(2400L, totals.modelTotals.sumOf { it.tokens })
    }

    @Test
    fun aggregateRange_mergesProviderRowsAndSnapshotsLatestAccountName() {
        val dayA = day(
            "2026-01-01",
            providers = listOf(ProviderUsageAccum("openai", 1L, 1L, 10L, 0.01, 0L)),
            accounts = listOf(AccountUsageAccum("acc-1", accountName = "old", provider = "", requests = 1L, successful = 1L, tokens = 10L, costUsd = 0.01, unpricedRequests = 0L)),
        )
        val dayB = day(
            "2026-01-02",
            providers = listOf(ProviderUsageAccum("openai", 2L, 1L, 20L, 0.03, 1L)),
            accounts = listOf(AccountUsageAccum("acc-1", accountName = "new", provider = "openai", requests = 2L, successful = 1L, tokens = 20L, costUsd = 0.03, unpricedRequests = 1L)),
        )
        val totals = CostReport.aggregateRange(listOf(dayB, dayA), "2026-01-01", "2026-01-02")
        val provider = totals.providerTotals.single { it.provider == "openai" }
        assertEquals(3L, provider.requests)
        assertEquals(2L, provider.successful)
        assertEquals(30L, provider.tokens)
        assertEquals(0.04, provider.costUsd, 1e-12)
        assertEquals(1L, provider.unpricedRequests)
        val account = totals.accountTotals.single { it.accountId == "acc-1" }
        assertEquals("new", account.accountName) // non-empty name replaces the snapshot
        assertEquals("openai", account.provider)
        assertEquals(3L, account.requests)
    }

    @Test
    fun aggregateRange_residualRepairsLegacyDayWithoutDimensionTables() {
        val legacy = day("2026-01-01", requests = 5L, successful = 4L, tokens = 50L, cost = 0.5, unpriced = 2L)
        val totals = CostReport.aggregateRange(listOf(legacy), "2026-01-01", "2026-01-01")
        val residual = totals.providerTotals.single()
        assertEquals("", residual.provider)
        assertEquals(5L, residual.requests)
        assertEquals(4L, residual.successful)
        assertEquals(50L, residual.tokens)
        assertEquals(0.5, residual.costUsd, 0.0)
        assertEquals(2L, residual.unpricedRequests)
        assertEquals(5L, totals.accountTotals.single().requests)
        // buildProviders drops the residual group when it is empty; here it is not empty.
        assertEquals(5L, CostReport.buildProviders(totals.providerTotals).single().requests)
    }

    @Test
    fun aggregateRange_residualIsClampedAtZeroWhenTablesOvercover() {
        // A day whose provider table covers more than the scalars (over-counted day).
        val overCovered = day(
            "2026-01-01",
            requests = 1L,
            successful = 1L,
            tokens = 10L,
            cost = 0.2,
            providers = listOf(ProviderUsageAccum("p", 3L, 3L, 30L, 1.0, 0L)),
        )
        val totals = CostReport.aggregateRange(listOf(overCovered), "2026-01-01", "2026-01-01")
        val residual = totals.providerTotals.single { it.provider == "" }
        assertEquals(0L, residual.requests)
        assertEquals(0L, residual.successful)
        assertEquals(0L, residual.tokens)
        assertEquals(0.0, residual.costUsd, 0.0)
        assertEquals(0L, residual.unpricedRequests)
        // Scalar totals stay authoritative.
        assertEquals(1L, totals.requests)
        // An all-zero residual group is filtered out of the API view.
        assertEquals(listOf("p"), CostReport.buildProviders(totals.providerTotals).map { it.id })
    }

    @Test
    fun aggregateRange_addsResidualToExistingUnknownProviderGroup() {
        val legacy = day(
            "2026-01-01",
            requests = 5L,
            tokens = 50L,
            providers = listOf(ProviderUsageAccum("", 2L, 2L, 20L, 0.2, 0L)),
        )
        val totals = CostReport.aggregateRange(listOf(legacy), "2026-01-01", "2026-01-01")
        val unknown = totals.providerTotals.single()
        assertEquals("", unknown.provider)
        assertEquals(5L, unknown.requests)
        assertEquals(50L, unknown.tokens)
        assertEquals(0.2, unknown.costUsd, 0.0)
    }

    // ── row builders (report.rs 330-355, 440-615) ────────────────────────────────────────

    @Test
    fun buildModels_filtersZeroRowsAndSortsByRequestsThenTokens() {
        val totals = listOf(
            model("b", requests = 3L, tokens = 10L),
            model("a", requests = 3L, tokens = 50L),
            model("c", requests = 5L, tokens = 1L),
            model("zero", requests = 0L, tokens = 0L),
            model("", requests = 1L, tokens = 2L),
        )
        val rows = CostReport.buildModels(totals)
        assertEquals(listOf("c", "a", "b", ""), rows.map { it.model })
        assertEquals(CostReport.UNKNOWN_MODEL_LABEL, rows.last().label)
        assertEquals(50L, rows[1].totalTokens)
    }

    @Test
    fun buildModels_ordersByUtf8BytesNotUtf16() {
        val totals = listOf(
            model("\uF900", requests = 1L, tokens = 5L),
            model("\uD83D\uDE00", requests = 1L, tokens = 5L),
        )
        assertEquals(listOf("\uF900", "\uD83D\uDE00"), CostReport.buildModels(totals).map { it.model })
    }

    @Test
    fun modelBreakdown_keepsOnlyTokenBearingRowsSortedByTokens() {
        val rows = CostReport.modelBreakdown(
            listOf(
                model("small", requests = 9L, tokens = 5L),
                model("big", requests = 1L, tokens = 500L),
                model("none", requests = 9L, tokens = 0L),
                model(""),
            ),
        )
        assertEquals(listOf("big", "small", ""), rows.map { it.model })
        assertEquals(CostReport.UNKNOWN_MODEL_LABEL, rows[2].label)
        assertEquals(500L, rows[0].tokens)
    }

    @Test
    fun buildProviders_filtersZeroRowsLabelsUnknownAndClampsFailures() {
        val totals = listOf(
            ProviderUsageAccum("openai", 4L, 3L, 40L, 0.4, 1L),
            ProviderUsageAccum("", 2L, 1L, 20L, 0.2, 0L),
            ProviderUsageAccum("weird", 1L, 3L, 10L, 0.1, 0L), // successful > requests
            ProviderUsageAccum("zero", 0L, 0L, 0L, 0.0, 0L),
        )
        val rows = CostReport.buildProviders(totals) { "label-$it" }
        assertEquals(listOf("openai", "", "weird"), rows.map { it.id })
        assertEquals("label-openai", rows[0].label)
        assertEquals(CostReport.UNKNOWN_PROVIDER_LABEL, rows[1].label)
        assertEquals(1L, rows[0].failures)
        assertEquals(0L, rows[2].failures)
        assertEquals(1L, rows[0].unpricedRequests)
        assertEquals(0L, rows[1].unpricedRequests)
    }

    @Test
    fun inferProviderFromAccountId_handlesLocalDirectIds() {
        assertEquals("antigravity", CostReport.inferProviderFromAccountId("local-direct:antigravity:user@gmail.com"))
        assertEquals("antigravity", CostReport.inferProviderFromAccountId("local-direct: antigravity :user@gmail.com"))
        assertEquals("anthropic", CostReport.inferProviderFromAccountId("local-direct:anthropic"))
        assertEquals("anthropic", CostReport.inferProviderFromAccountId("local-direct:anthropic:"))
        assertNull(CostReport.inferProviderFromAccountId("local-direct:unknown:user@gmail.com"))
        assertNull(CostReport.inferProviderFromAccountId("local-direct:UNKNOWN:user@gmail.com"))
        assertNull(CostReport.inferProviderFromAccountId("local-direct::user@gmail.com"))
        assertNull(CostReport.inferProviderFromAccountId("local-direct:"))
        assertNull(CostReport.inferProviderFromAccountId("local-direct"))
        assertNull(CostReport.inferProviderFromAccountId("acc-1"))
        assertNull(CostReport.inferProviderFromAccountId(""))
    }

    @Test
    fun effectiveAccountProvider_prefersStoredProviderThenInfers() {
        assertEquals("openai", CostReport.effectiveAccountProvider("acc-1", "openai"))
        assertEquals("anthropic", CostReport.effectiveAccountProvider("acc-1", "  anthropic "))
        // Legacy marker → infer from the virtual id.
        assertEquals(
            "antigravity",
            CostReport.effectiveAccountProvider("local-direct:antigravity:user@gmail.com", "local-direct"),
        )
        assertEquals(
            "antigravity",
            CostReport.effectiveAccountProvider("local-direct:antigravity:user@gmail.com", ""),
        )
        assertEquals("", CostReport.effectiveAccountProvider("acc-1", ""))
        assertEquals("", CostReport.effectiveAccountProvider("local-direct:unknown:user@gmail.com", "local-direct"))
        // Any other stored value wins verbatim.
        assertEquals("custom", CostReport.effectiveAccountProvider("acc-1", "custom"))
    }

    @Test
    fun buildAccounts_labelsProvidersAndSorts() {
        val totals = listOf(
            AccountUsageAccum("local-direct:antigravity:user@gmail.com", accountName = "", provider = "", requests = 1L, successful = 1L, tokens = 10L, costUsd = 0.1, unpricedRequests = 0L),
            AccountUsageAccum("acc-2", accountName = "Work", provider = "openai", requests = 3L, successful = 2L, tokens = 30L, costUsd = 0.3, unpricedRequests = 1L),
            AccountUsageAccum("", accountName = "", provider = "", requests = 1L, successful = 0L, tokens = 5L, costUsd = 0.0, unpricedRequests = 1L),
            AccountUsageAccum("zero", accountName = "ignored", provider = "", requests = 0L, successful = 0L, tokens = 0L, costUsd = 0.0, unpricedRequests = 0L),
        )
        val rows = CostReport.buildAccounts(totals) { it.uppercase() }
        assertEquals(listOf("acc-2", "local-direct:antigravity:user@gmail.com", ""), rows.map { it.id })
        assertEquals("Work", rows[0].label)
        assertEquals(1L, rows[0].failures)
        assertEquals("openai", rows[0].provider)
        assertEquals("OPENAI", rows[0].providerLabel)
        assertEquals("antigravity", rows[1].provider)
        assertEquals("ANTIGRAVITY", rows[1].providerLabel)
        assertEquals("local-direct:antigravity:user@gmail.com", rows[1].label) // id fallback
        assertEquals(CostReport.UNKNOWN_ACCOUNT_LABEL, rows[2].label)
        assertNull(rows[2].provider)
        assertNull(rows[2].providerLabel)
    }

    // ── end-to-end report ────────────────────────────────────────────────────────────────

    @Test
    fun buildReport_matchesUpstreamSummaryShape() {
        val daily = listOf(
            CostReport.foldDay(
                "2026-01-01",
                listOf(
                    record(status = 200, model = "gpt-4o", provider = "openai", accountId = "acc-1", accountName = "main", total = 100L, cost = 0.10),
                    record(status = 200, model = "gpt-4o", provider = "openai", accountId = "acc-1", accountName = "main", total = 50L, cost = 0.05),
                    record(status = 500, error = "boom", model = "gpt-4o", provider = "openai", accountId = "acc-1", total = 0L, cost = null, prompt = 0L, completion = 0L),
                ),
            ),
            CostReport.foldDay(
                "2026-01-02",
                listOf(
                    // provider must be absent ("") here, otherwise the stored provider wins
                    // over the local-direct account-id inference.
                    record(status = 200, model = "claude", upstreamModel = "claude-sonnet-4", provider = "", accountId = "local-direct:antigravity:user@gmail.com", accountName = "", total = 200L, cost = 0.20),
                    record(status = 200, model = "claude", upstreamModel = "claude-sonnet-4", provider = "", accountId = "local-direct:antigravity:user@gmail.com", accountName = "", total = 0L, cost = null, prompt = 10L, completion = 0L),
                ),
            ),
            CostReport.foldDay("2025-12-31", listOf(record(total = 999L, cost = 9.0))), // outside range
        )
        val labels = mapOf("openai" to "OpenAI", "anthropic" to "Anthropic", "antigravity" to "Antigravity")
        val report = CostReport.buildReport(daily, "2026-01-01", "2026-01-02") { labels[it] ?: it }

        assertEquals(5L, report.totals.requests)
        assertEquals(4L, report.totals.successful)
        assertEquals(350L, report.totals.tokens)
        assertEquals(0.35, report.totals.costUsd, 1e-12)
        assertEquals(1L, report.totals.unpricedRequests)
        assertEquals(2L, report.totals.activeDays)

        // providers: openai 3 requests, the empty-provider group 2 requests (unknown label).
        assertEquals(listOf("openai", ""), report.providers.map { it.id })
        assertEquals("OpenAI", report.providers[0].label)
        assertEquals(1L, report.providers[0].failures)
        assertEquals(2L, report.providers[1].requests) // unpriced row still counted
        assertEquals(CostReport.UNKNOWN_PROVIDER_LABEL, report.providers[1].label)

        // accounts: local-direct inferred provider.
        val inferred = report.accounts.first { it.id == "local-direct:antigravity:user@gmail.com" }
        assertEquals("antigravity", inferred.provider)
        assertEquals("Antigravity", inferred.providerLabel)
        assertEquals(1L, inferred.unpricedRequests)

        // models keyed by upstream model name; sorted by requests desc (gpt-4o has 3 > 2).
        assertEquals(listOf("gpt-4o", "claude-sonnet-4"), report.models.map { it.model })
        assertEquals(150L, report.models[0].totalTokens)
        assertEquals(200L, report.models[1].totalTokens)
        assertEquals(3L, report.models[0].requests)
        assertEquals(2L, report.models[1].requests)
        assertEquals(0L, report.models[0].unpricedRequests)
        assertEquals(1L, report.models[1].unpricedRequests)
    }

    @Test
    fun buildReport_accountProviderLabelOmittedWhenUnresolvable() {
        val daily = listOf(
            CostReport.foldDay("2026-01-01", listOf(record(provider = "", accountId = "", accountName = ""))),
        )
        val report = CostReport.buildReport(daily, "2026-01-01", "2026-01-01")
        val account = report.accounts.single()
        assertEquals(CostReport.UNKNOWN_ACCOUNT_LABEL, account.label)
        assertNull(account.provider)
        assertNull(account.providerLabel)
        // Provider row for the empty id is labelled "未知".
        assertEquals(CostReport.UNKNOWN_PROVIDER_LABEL, report.providers.single().label)
    }
}
