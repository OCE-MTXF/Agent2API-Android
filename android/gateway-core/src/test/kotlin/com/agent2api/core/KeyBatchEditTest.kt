package com.agent2api.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * KeyBatchEdit 单元测试：逐条镜像上游 `desktop-tauri/ui-islands/src/islands/keys/keys-batch-logic.test.ts`、
 * `keys-config.test.tsx` 的输入/期望，并补齐每个分支与错误文案的覆盖。
 */
class KeyBatchEditTest {
    private val nowMs: Long = 1_700_000_000_000L
    private val day: Long = KeyBatchEdit.MS_PER_DAY
    private val hour: Long = KeyBatchEdit.MS_PER_HOUR
    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")

    // ───────────── helpers ─────────────

    private fun entry(
        id: String = "k1",
        name: String = id,
        enabled: Boolean = true,
        expiresAt: Long? = null,
        allowedProviders: List<String> = emptyList(),
        allowedAccounts: List<String> = emptyList(),
        allowedRoutingGroups: List<String> = emptyList(),
        allowedModels: List<String> = emptyList(),
        providersMode: ListMode = ListMode.Allow,
        accountsMode: ListMode = ListMode.Allow,
        routingGroupsMode: ListMode = ListMode.Allow,
        modelsMode: ListMode = ListMode.Allow,
        maxConcurrent: Int? = null,
        usageLimit: KeyUsageLimit? = null,
    ): KeyScopeEntry = KeyScopeEntry(
        id = id,
        name = name,
        key = "sk-test-key-$id",
        enabled = enabled,
        expiresAt = expiresAt,
        allowedProviders = allowedProviders,
        allowedAccounts = allowedAccounts,
        allowedRoutingGroups = allowedRoutingGroups,
        allowedModels = allowedModels,
        listModes = KeyListModes(
            providers = providersMode,
            accounts = accountsMode,
            routingGroups = routingGroupsMode,
            models = modelsMode,
        ),
        usageLimit = usageLimit,
        maxConcurrent = maxConcurrent,
    )

    private fun extendDraft(
        amount: String = "7",
        unit: KeyBatchExtendUnit = KeyBatchExtendUnit.Days,
    ): KeyBatchExpiryDraft = KeyBatchExpiryDraft(
        op = KeyBatchExpiryOp.Extend,
        overwriteInput = "",
        extendAmount = amount,
        extendUnit = unit,
    )

    @Suppress("UNCHECKED_CAST")
    private fun <T> ok(result: KeyBatchParseResult<T>): T = (result as KeyBatchParseResult.Ok<T>).value

    private fun invalidError(result: KeyBatchParseResult<*>): String =
        (result as? KeyBatchParseResult.Invalid)?.error ?: error("expected Invalid but was $result")

    private fun ready(plan: KeyBatchExecutionPlan): KeyBatchExecutionPlan.Ready =
        plan as? KeyBatchExecutionPlan.Ready ?: error("expected Ready but was $plan")

    private fun rejected(plan: KeyBatchExecutionPlan): String =
        (plan as? KeyBatchExecutionPlan.Rejected)?.error ?: error("expected Rejected but was $plan")

    private fun scopeOp(
        op: KeyBatchScopeOp,
        values: List<String> = emptyList(),
        listMode: ListMode = ListMode.Allow,
    ): KeyBatchScopeDraft = KeyBatchScopeDraft(op = op, listMode = listMode, values = values)

    // ───────────── parseKeyBatchExtendDuration ─────────────

    @Test
    fun extendDuration_validDaysHoursAndTrim() {
        val sevenDays = ok(parseKeyBatchExtendDuration("7", KeyBatchExtendUnit.Days))
        assertEquals(KeyBatchExtendDuration(7L, KeyBatchExtendUnit.Days, 7L * day), sevenDays)
        assertEquals(7L * day, sevenDays.ms)

        val twelveHours = ok(parseKeyBatchExtendDuration("12", KeyBatchExtendUnit.Hours))
        assertEquals(12L * hour, twelveHours.ms)

        val trimmed = ok(parseKeyBatchExtendDuration("  3  ", KeyBatchExtendUnit.Days))
        assertEquals(3L * day, trimmed.ms)

        // JS Number() 同口径：指数形式也是有效数字
        val exponent = ok(parseKeyBatchExtendDuration("1e2", KeyBatchExtendUnit.Days))
        assertEquals(100L * day, exponent.ms)

        // 小时上限 87600 = 3650 天
        assertEquals(87_600L * hour, ok(parseKeyBatchExtendDuration("87600", KeyBatchExtendUnit.Hours)).ms)
    }

    @Test
    fun extendDuration_invalidAmounts() {
        assertEquals("请输入顺延时间", invalidError(parseKeyBatchExtendDuration("", KeyBatchExtendUnit.Days)))
        assertEquals("请输入顺延时间", invalidError(parseKeyBatchExtendDuration("   ", KeyBatchExtendUnit.Hours)))
        for (bad in listOf("0", "-3", "1.5", "abc", "Infinity", "NaN", "0x10")) {
            assertEquals(
                "amount=$bad",
                "顺延时间须为正整数",
                invalidError(parseKeyBatchExtendDuration(bad, KeyBatchExtendUnit.Days)),
            )
        }
    }

    @Test
    fun extendDuration_upperBounds() {
        assertEquals(3_650L * day, ok(parseKeyBatchExtendDuration("3650", KeyBatchExtendUnit.Days)).ms)
        assertEquals(
            "顺延天数不能超过 3650 天",
            invalidError(parseKeyBatchExtendDuration("3651", KeyBatchExtendUnit.Days)),
        )
        assertEquals(87_600L * hour, ok(parseKeyBatchExtendDuration("87600", KeyBatchExtendUnit.Hours)).ms)
        assertEquals(
            "顺延小时数不能超过 87600 小时",
            invalidError(parseKeyBatchExtendDuration("87601", KeyBatchExtendUnit.Hours)),
        )
        // 上限按单位分别判定：3651 小时是合法小时数
        assertEquals(3_651L * hour, ok(parseKeyBatchExtendDuration("3651", KeyBatchExtendUnit.Hours)).ms)
    }

    @Test
    fun extendPresets_matchUpstream() {
        assertEquals(
            listOf(
                KeyBatchExtendPreset(1L, KeyBatchExtendUnit.Days),
                KeyBatchExtendPreset(7L, KeyBatchExtendUnit.Days),
                KeyBatchExtendPreset(30L, KeyBatchExtendUnit.Days),
            ),
            KEY_BATCH_EXTEND_PRESETS,
        )
    }

    // ───────────── parseKeyBatchDateTimeLocal / formatKeyBatchDateTimeLocal ─────────────

    @Test
    fun dateTimeLocal_blankInvalidAndRoundTrip() {
        assertNull(ok(parseKeyBatchDateTimeLocal("   ", shanghai)))
        assertEquals("请输入有效的到期时间", invalidError(parseKeyBatchDateTimeLocal("not-a-date", shanghai)))
        // 1970-01-01T08:00 Asia/Shanghai 恰好是 epoch 0 → ms <= 0 视为非法（与上游一致）
        assertEquals("请输入有效的到期时间", invalidError(parseKeyBatchDateTimeLocal("1970-01-01T08:00", shanghai)))
        assertEquals("请输入有效的到期时间", invalidError(parseKeyBatchDateTimeLocal("1970-01-01T07:59", shanghai)))
        // 非法日历日期必须拒绝
        assertEquals("请输入有效的到期时间", invalidError(parseKeyBatchDateTimeLocal("2026-02-30T10:00", shanghai)))

        val targetMs = LocalDateTime.of(2026, 12, 20, 14, 30).atZone(shanghai).toInstant().toEpochMilli()
        val formatted = formatKeyBatchDateTimeLocal(targetMs, shanghai)
        assertEquals("2026-12-20T14:30", formatted)
        assertEquals(targetMs, ok(parseKeyBatchDateTimeLocal(formatted, shanghai)))
        assertEquals(targetMs, ok(parseKeyBatchDateTimeLocal("  2026-12-20T14:30  ", shanghai)))
    }

    @Test
    fun dateTimeLocal_formatEmptyInputs() {
        assertEquals("", formatKeyBatchDateTimeLocal(null, shanghai))
        assertEquals("", formatKeyBatchDateTimeLocal(0L, shanghai))
        assertEquals("", formatKeyBatchDateTimeLocal(-5L, shanghai))
        assertEquals("1970-01-01T08:00", formatKeyBatchDateTimeLocal(1L, shanghai))
    }

    // ───────────── parseKeyBatchMaxConcurrentDraft ─────────────

    @Test
    fun maxConcurrent_emptyZeroAndValid() {
        assertNull(ok(parseKeyBatchMaxConcurrentDraft("")))
        assertNull(ok(parseKeyBatchMaxConcurrentDraft("   ")))
        assertNull(ok(parseKeyBatchMaxConcurrentDraft("0")))
        assertEquals(5, ok(parseKeyBatchMaxConcurrentDraft("5")))
        assertEquals(7, ok(parseKeyBatchMaxConcurrentDraft(" 7 ")))
        assertEquals(10_000, ok(parseKeyBatchMaxConcurrentDraft("10000")))
        assertEquals(10_000, ok(parseKeyBatchMaxConcurrentDraft("1e4")))
    }

    @Test
    fun maxConcurrent_invalidAndUpperBound() {
        val nonNegative = "最大并发必须是非负整数（0 或留空表示不限制）"
        assertEquals(nonNegative, invalidError(parseKeyBatchMaxConcurrentDraft("-1")))
        assertEquals(nonNegative, invalidError(parseKeyBatchMaxConcurrentDraft("2.5")))
        assertEquals(nonNegative, invalidError(parseKeyBatchMaxConcurrentDraft("abc")))
        assertEquals("最大并发不能超过 10,000", invalidError(parseKeyBatchMaxConcurrentDraft("10001")))
        assertEquals("最大并发不能超过 10,000", invalidError(parseKeyBatchMaxConcurrentDraft("999999999999999999999999")))
    }

    // ───────────── parseKeyBatchUsageLimitDraft ─────────────

    @Test
    fun usageDraft_noneOrKeepIsUnlimited() {
        assertNull(ok(parseKeyBatchUsageLimitDraft(KeyBatchUsageDraft(mode = KeyBatchUsageMode.None))))
        assertNull(ok(parseKeyBatchUsageLimitDraft(KeyBatchUsageDraft(mode = KeyBatchUsageMode.Keep))))
    }

    @Test
    fun usageDraft_tokensMixedUnitsAndRounding() {
        val draft = KeyBatchUsageDraft(
            mode = KeyBatchUsageMode.Tokens,
            daily = KeyBatchPeriodDraft("1", KeyBatchTokenUnit.Wan),
            weekly = KeyBatchPeriodDraft("2", KeyBatchTokenUnit.Yi),
            monthly = KeyBatchPeriodDraft("1.5", KeyBatchTokenUnit.Unit),
            total = KeyBatchPeriodDraft("0.5", KeyBatchTokenUnit.Wan),
        )
        val limit = ok(parseKeyBatchUsageLimitDraft(draft))!!
        assertEquals(UsageLimitMetric.Tokens, limit.metric)
        assertEquals(10_000L, limit.daily)
        assertEquals(200_000_000L, limit.weekly)
        assertEquals(2L, limit.monthly) // Math.round(1.5) = 2
        assertEquals(5_000L, limit.total)
        assertTrue(limit.isActive())
    }

    @Test
    fun usageDraft_tokensTiesRoundHalfUpLikeJsMathRound() {
        // 0.00005 万 = 0.5 token → JS Math.round(0.5) = 1（ties 向 +∞，不是银行家舍入）
        // 0.00025 万 = 2.5 token → JS Math.round(2.5) = 3（银行家舍入会给 2）
        // 0.00015 万在 IEEE754 中乘积为 1.4999999999999998 → 1（与上游 JS 的 Number 运算一致）
        val draft = KeyBatchUsageDraft(
            mode = KeyBatchUsageMode.Tokens,
            daily = KeyBatchPeriodDraft("0.00005", KeyBatchTokenUnit.Wan),
            weekly = KeyBatchPeriodDraft("0.00025", KeyBatchTokenUnit.Wan),
            monthly = KeyBatchPeriodDraft("0.00015", KeyBatchTokenUnit.Wan),
        )
        val limit = ok(parseKeyBatchUsageLimitDraft(draft))!!
        assertEquals(1L, limit.daily)
        assertEquals(3L, limit.weekly)
        assertEquals(1L, limit.monthly)
    }

    @Test
    fun usageDraft_tokensOmittedPeriodsAreNull() {
        val draft = KeyBatchUsageDraft(
            mode = KeyBatchUsageMode.Tokens,
            daily = KeyBatchPeriodDraft("3", KeyBatchTokenUnit.Unit),
        )
        val limit = ok(parseKeyBatchUsageLimitDraft(draft))!!
        assertEquals(UsageLimitMetric.Tokens, limit.metric)
        assertEquals(3L, limit.daily)
        assertNull(limit.weekly)
        assertNull(limit.monthly)
        assertNull(limit.total)
    }

    @Test
    fun usageDraft_requestsValidAndIntegerCheck() {
        val valid = KeyBatchUsageDraft(
            mode = KeyBatchUsageMode.Requests,
            daily = KeyBatchPeriodDraft("5", KeyBatchTokenUnit.Yi), // requests 模式忽略单位
            total = KeyBatchPeriodDraft("1e3", KeyBatchTokenUnit.Unit),
            weekly = KeyBatchPeriodDraft("2.0", KeyBatchTokenUnit.Unit), // 数值上是整数
        )
        val limit = ok(parseKeyBatchUsageLimitDraft(valid))!!
        assertEquals(UsageLimitMetric.Requests, limit.metric)
        assertEquals(5L, limit.daily)
        assertEquals(1_000L, limit.total)
        assertEquals(2L, limit.weekly)
        assertNull(limit.monthly)

        val fractional = KeyBatchUsageDraft(
            mode = KeyBatchUsageMode.Requests,
            weekly = KeyBatchPeriodDraft("1.5", KeyBatchTokenUnit.Unit),
        )
        assertEquals("每周上限必须是正整数", invalidError(parseKeyBatchUsageLimitDraft(fractional)))
    }

    @Test
    fun usageDraft_nonPositiveAndGarbageUsePeriodLabel() {
        fun err(draft: KeyBatchUsageDraft) = invalidError(parseKeyBatchUsageLimitDraft(draft))
        assertEquals(
            "每日上限必须是大于 0 的数字",
            err(KeyBatchUsageDraft(mode = KeyBatchUsageMode.Tokens, daily = KeyBatchPeriodDraft("0"))),
        )
        assertEquals(
            "每周上限必须是大于 0 的数字",
            err(KeyBatchUsageDraft(mode = KeyBatchUsageMode.Tokens, weekly = KeyBatchPeriodDraft("-1"))),
        )
        assertEquals(
            "每月上限必须是大于 0 的数字",
            err(KeyBatchUsageDraft(mode = KeyBatchUsageMode.Requests, monthly = KeyBatchPeriodDraft("abc"))),
        )
        assertEquals(
            "累计总量上限必须是大于 0 的数字",
            err(KeyBatchUsageDraft(mode = KeyBatchUsageMode.Tokens, total = KeyBatchPeriodDraft("Infinity"))),
        )
    }

    @Test
    fun usageDraft_emptyAllPeriods() {
        val draft = KeyBatchUsageDraft(
            mode = KeyBatchUsageMode.Tokens,
            daily = KeyBatchPeriodDraft("  "),
            weekly = KeyBatchPeriodDraft(""),
        )
        assertEquals("请至少填写一项周期或累计上限，或切换为「不限制」", invalidError(parseKeyBatchUsageLimitDraft(draft)))
    }

    @Test
    fun usageDraft_safeIntegerRange() {
        val max = KeyUsageLimit.MAX_USAGE_LIMIT
        assertEquals(
            "9,007,199,254,740,991",
            String.format(java.util.Locale.US, "%,d", max),
        )

        // 请求数恰好等于上界：合法
        val atMax = ok(
            parseKeyBatchUsageLimitDraft(
                KeyBatchUsageDraft(mode = KeyBatchUsageMode.Requests, monthly = KeyBatchPeriodDraft(max.toString())),
            ),
        )!!
        assertEquals(max, atMax.monthly)

        // 超过上界：按周期名报错
        val overRequests = invalidError(
            parseKeyBatchUsageLimitDraft(
                KeyBatchUsageDraft(
                    mode = KeyBatchUsageMode.Requests,
                    monthly = KeyBatchPeriodDraft((max + 1).toString()),
                ),
            ),
        )
        assertEquals("每月上限超出有效整数范围", overRequests)

        // token 单位 1 的边界
        val atMaxTokens = ok(
            parseKeyBatchUsageLimitDraft(
                KeyBatchUsageDraft(mode = KeyBatchUsageMode.Tokens, total = KeyBatchPeriodDraft(max.toString(), KeyBatchTokenUnit.Unit)),
            ),
        )!!
        assertEquals(max, atMaxTokens.total)
        val overTokens = invalidError(
            parseKeyBatchUsageLimitDraft(
                KeyBatchUsageDraft(
                    mode = KeyBatchUsageMode.Tokens,
                    total = KeyBatchPeriodDraft((max + 1).toString(), KeyBatchTokenUnit.Unit),
                ),
            ),
        )
        assertEquals("累计总量上限超出有效整数范围", overTokens)

        // 亿单位放大后越界：90072000 亿 > MAX_SAFE_INTEGER
        val overYi = invalidError(
            parseKeyBatchUsageLimitDraft(
                KeyBatchUsageDraft(mode = KeyBatchUsageMode.Tokens, daily = KeyBatchPeriodDraft("90072000", KeyBatchTokenUnit.Yi)),
            ),
        )
        assertEquals("每日上限超出有效整数范围", overYi)
    }

    @Test
    fun usageDraft_firstInvalidPeriodWins() {
        val draft = KeyBatchUsageDraft(
            mode = KeyBatchUsageMode.Tokens,
            daily = KeyBatchPeriodDraft("abc"),
            weekly = KeyBatchPeriodDraft("0"),
        )
        assertEquals("每日上限必须是大于 0 的数字", invalidError(parseKeyBatchUsageLimitDraft(draft)))
    }

    // ───────────── computeKeyBatchScopeUpdate: Add ─────────────

    @Test
    fun scopeAdd_models_matchesUpstreamVector() {
        val kAllow = entry("kAllow", allowedModels = listOf("gpt-5"))
        val kDup = entry("kDup", allowedModels = listOf("gpt-5", "claude-4"))
        val kUnlimited = entry("kUnlimited")
        val kDeny = entry("kDeny", allowedModels = listOf("o1"), modelsMode = ListMode.Deny)
        val draft = scopeOp(KeyBatchScopeOp.Add, listOf("claude-4", "gpt-5"))

        assertEquals(
            KeyBatchScopeOutcome.Apply(listOf("gpt-5", "claude-4"), ListMode.Allow),
            computeKeyBatchScopeUpdate(kAllow, KeyBatchDimension.Models, draft),
        )
        assertEquals(
            KeyBatchScopeOutcome.Skip(KeyBatchScopeSkipReason.NoChange),
            computeKeyBatchScopeUpdate(kDup, KeyBatchDimension.Models, draft),
        )
        assertEquals(
            KeyBatchScopeOutcome.Skip(KeyBatchScopeSkipReason.Unlimited),
            computeKeyBatchScopeUpdate(kUnlimited, KeyBatchDimension.Models, draft),
        )
        assertEquals(
            KeyBatchScopeOutcome.Skip(KeyBatchScopeSkipReason.Deny),
            computeKeyBatchScopeUpdate(kDeny, KeyBatchDimension.Models, draft),
        )
        assertEquals(
            KeyBatchScopePreview(
                applicable = 1,
                skippedUnlimited = 1,
                skippedDeny = 1,
                skippedWouldEmpty = 0,
                skippedNoChange = 1,
            ),
            previewKeyBatchScope(listOf(kAllow, kDup, kUnlimited, kDeny), KeyBatchDimension.Models, draft),
        )
    }

    @Test
    fun scopeAdd_dedupesWithinDraftAndIsCaseSensitive() {
        val k = entry("k", allowedModels = listOf("gpt-5"))
        val draft = scopeOp(KeyBatchScopeOp.Add, listOf("claude-4", "claude-4", "gpt-5", "GPT-5"))
        // 草稿内重复只追加一次；大小写不同的值视为不同项（上游 Set 精确匹配）
        assertEquals(
            KeyBatchScopeOutcome.Apply(listOf("gpt-5", "claude-4", "GPT-5"), ListMode.Allow),
            computeKeyBatchScopeUpdate(k, KeyBatchDimension.Models, draft),
        )
    }

    @Test
    fun scopeKeepAndEmptyIncrementalAreUnchanged() {
        val k = entry(
            "k",
            allowedModels = listOf("gpt-5"),
            allowedProviders = listOf("openai"),
            allowedAccounts = listOf("a1"),
            allowedRoutingGroups = listOf("g1"),
            modelsMode = ListMode.Deny,
        )
        for (dim in KeyBatchDimension.entries) {
            assertEquals(KeyBatchScopeOutcome.Unchanged, computeKeyBatchScopeUpdate(k, dim, KeyBatchScopeDraft()))
            assertEquals(
                KeyBatchScopeOutcome.Unchanged,
                computeKeyBatchScopeUpdate(k, dim, scopeOp(KeyBatchScopeOp.Add, emptyList())),
            )
            assertEquals(
                KeyBatchScopeOutcome.Unchanged,
                computeKeyBatchScopeUpdate(k, dim, scopeOp(KeyBatchScopeOp.Remove, emptyList())),
            )
        }
        // Keep 草稿不产生任何预览统计（含 Deny 模式 Key 也不会计入 skippedDeny）
        assertEquals(
            KeyBatchScopePreview(),
            previewKeyBatchScope(listOf(k), KeyBatchDimension.Models, KeyBatchScopeDraft()),
        )
        // 增量空选值也不计入任何统计
        assertEquals(
            KeyBatchScopePreview(),
            previewKeyBatchScope(listOf(k), KeyBatchDimension.Models, scopeOp(KeyBatchScopeOp.Add, emptyList())),
        )
    }

    // ───────────── computeKeyBatchScopeUpdate: Remove ─────────────

    @Test
    fun scopeRemove_providers_matchesUpstreamVector() {
        val kTwo = entry("kTwo", allowedProviders = listOf("openai", "anthropic"))
        val kOne = entry("kOne", allowedProviders = listOf("openai"))
        val kMiss = entry("kMiss", allowedProviders = listOf("gemini"))
        val kUnlimited = entry("kUnlimited")
        val kDeny = entry("kDeny", allowedProviders = listOf("openai"), providersMode = ListMode.Deny)
        val draft = scopeOp(KeyBatchScopeOp.Remove, listOf("openai"))

        assertEquals(
            KeyBatchScopeOutcome.Apply(listOf("anthropic"), ListMode.Allow),
            computeKeyBatchScopeUpdate(kTwo, KeyBatchDimension.Providers, draft),
        )
        assertEquals(
            KeyBatchScopeOutcome.Skip(KeyBatchScopeSkipReason.WouldEmpty),
            computeKeyBatchScopeUpdate(kOne, KeyBatchDimension.Providers, draft),
        )
        assertEquals(
            KeyBatchScopeOutcome.Skip(KeyBatchScopeSkipReason.NoChange),
            computeKeyBatchScopeUpdate(kMiss, KeyBatchDimension.Providers, draft),
        )
        assertEquals(
            KeyBatchScopeOutcome.Skip(KeyBatchScopeSkipReason.Unlimited),
            computeKeyBatchScopeUpdate(kUnlimited, KeyBatchDimension.Providers, draft),
        )
        assertEquals(
            KeyBatchScopeOutcome.Skip(KeyBatchScopeSkipReason.Deny),
            computeKeyBatchScopeUpdate(kDeny, KeyBatchDimension.Providers, draft),
        )
        assertEquals(
            KeyBatchScopePreview(
                applicable = 1,
                skippedUnlimited = 1,
                skippedDeny = 1,
                skippedWouldEmpty = 1,
                skippedNoChange = 1,
            ),
            previewKeyBatchScope(listOf(kTwo, kOne, kMiss, kUnlimited, kDeny), KeyBatchDimension.Providers, draft),
        )
    }

    @Test
    fun scopeRemove_preservesOrderAndIsCaseSensitive() {
        val k = entry("k", allowedAccounts = listOf("a1", "A1", "a2", "a3"))
        val draft = scopeOp(KeyBatchScopeOp.Remove, listOf("A1", "a3", "missing"))
        assertEquals(
            KeyBatchScopeOutcome.Apply(listOf("a1", "a2"), ListMode.Allow),
            computeKeyBatchScopeUpdate(k, KeyBatchDimension.Accounts, draft),
        )
    }

    @Test
    fun scopeOverwrite_replacesValuesAndModeEvenWhenEmpty() {
        val k = entry(
            "k",
            allowedModels = listOf("gpt-5"),
            modelsMode = ListMode.Allow,
            allowedAccounts = listOf("a1"),
            allowedProviders = listOf("openai"),
            allowedRoutingGroups = listOf("g1"),
        )
        assertEquals(
            KeyBatchScopeOutcome.Apply(listOf("o1"), ListMode.Deny),
            computeKeyBatchScopeUpdate(k, KeyBatchDimension.Models, scopeOp(KeyBatchScopeOp.Overwrite, listOf("o1"), ListMode.Deny)),
        )
        assertEquals(
            KeyBatchScopeOutcome.Apply(emptyList(), ListMode.Allow),
            computeKeyBatchScopeUpdate(k, KeyBatchDimension.Models, scopeOp(KeyBatchScopeOp.Overwrite, emptyList(), ListMode.Allow)),
        )
        assertEquals(
            KeyBatchScopeOutcome.Apply(emptyList(), ListMode.Deny),
            computeKeyBatchScopeUpdate(k, KeyBatchDimension.Accounts, scopeOp(KeyBatchScopeOp.Overwrite, emptyList(), ListMode.Deny)),
        )
        assertEquals(
            KeyBatchScopeOutcome.Apply(listOf("openai"), ListMode.Allow),
            computeKeyBatchScopeUpdate(k, KeyBatchDimension.Providers, scopeOp(KeyBatchScopeOp.Overwrite, listOf("openai"), ListMode.Allow)),
        )
        assertEquals(
            KeyBatchScopeOutcome.Apply(listOf("g2"), ListMode.Allow),
            computeKeyBatchScopeUpdate(k, KeyBatchDimension.RoutingGroups, scopeOp(KeyBatchScopeOp.Overwrite, listOf("g2"), ListMode.Allow)),
        )

        // 结果名单是草稿列表的拷贝，后续改动源列表不影响结果
        val source = ArrayList(listOf("a1"))
        val copyDraft = scopeOp(KeyBatchScopeOp.Overwrite, source, ListMode.Allow)
        val outcome = computeKeyBatchScopeUpdate(k, KeyBatchDimension.Accounts, copyDraft) as KeyBatchScopeOutcome.Apply
        source.add("a2")
        assertEquals(listOf("a1"), outcome.list)

        // Overwrite 全部计入适用（即使名单为空）
        assertEquals(
            KeyBatchScopePreview(applicable = 1),
            previewKeyBatchScope(listOf(k), KeyBatchDimension.Models, scopeOp(KeyBatchScopeOp.Overwrite, emptyList())),
        )
    }

    @Test
    fun entryScopeAccessors_readAllDimensions() {
        val k = entry(
            "k",
            allowedProviders = listOf("p"),
            allowedAccounts = listOf("a"),
            allowedRoutingGroups = listOf("g"),
            allowedModels = listOf("m"),
            providersMode = ListMode.Deny,
            accountsMode = ListMode.Deny,
            routingGroupsMode = ListMode.Deny,
            modelsMode = ListMode.Deny,
        )
        assertEquals(listOf("p"), keyBatchEntryList(k, KeyBatchDimension.Providers))
        assertEquals(listOf("a"), keyBatchEntryList(k, KeyBatchDimension.Accounts))
        assertEquals(listOf("g"), keyBatchEntryList(k, KeyBatchDimension.RoutingGroups))
        assertEquals(listOf("m"), keyBatchEntryList(k, KeyBatchDimension.Models))
        for (dim in KeyBatchDimension.entries) assertEquals(ListMode.Deny, keyBatchEntryListMode(k, dim))
    }

    // ───────────── computeKeyBatchExpiryUpdate / previewKeyBatchExpiry ─────────────

    @Test
    fun expiryExtend_matchesUpstreamVector() {
        val kPerm = entry("kPerm", expiresAt = null)
        val kFuture = entry("kFuture", expiresAt = nowMs + 3 * day)
        val kExpired = entry("kExpired", expiresAt = nowMs - 2 * day)
        val draft = extendDraft("7", KeyBatchExtendUnit.Days)

        assertEquals(KeyBatchExpiryOutcome.SkipPermanent, computeKeyBatchExpiryUpdate(kPerm, draft, nowMs))
        assertEquals(
            KeyBatchExpiryOutcome.Apply(nowMs + 10 * day, extendedFromNow = false),
            computeKeyBatchExpiryUpdate(kFuture, draft, nowMs),
        )
        assertEquals(
            KeyBatchExpiryOutcome.Apply(nowMs + 7 * day, extendedFromNow = true),
            computeKeyBatchExpiryUpdate(kExpired, draft, nowMs),
        )
        assertEquals(
            KeyBatchExpiryPreview(applicable = 2, skippedPermanent = 1, expiredFromNow = 1),
            previewKeyBatchExpiry(listOf(kPerm, kFuture, kExpired), draft, nowMs),
        )
    }

    @Test
    fun expiryExtend_permanentZeroAndExpiredBoundary() {
        val draft = extendDraft("12", KeyBatchExtendUnit.Hours)
        assertEquals(KeyBatchExpiryOutcome.SkipPermanent, computeKeyBatchExpiryUpdate(entry("zero", expiresAt = 0L), draft, nowMs))
        assertEquals(KeyBatchExpiryOutcome.SkipPermanent, computeKeyBatchExpiryUpdate(entry("neg", expiresAt = -5L), draft, nowMs))
        // 恰好等于 nowMs 视为已过期，从此刻起算
        assertEquals(
            KeyBatchExpiryOutcome.Apply(nowMs + 12 * hour, extendedFromNow = true),
            computeKeyBatchExpiryUpdate(entry("atNow", expiresAt = nowMs), draft, nowMs),
        )
        // 仅剩 1ms 的有效期：在原到期时刻上叠加
        assertEquals(
            KeyBatchExpiryOutcome.Apply(nowMs + 1 + 12 * hour, extendedFromNow = false),
            computeKeyBatchExpiryUpdate(entry("justFuture", expiresAt = nowMs + 1), draft, nowMs),
        )
    }

    @Test
    fun expiryKeepAndInvalidExtendAreUnchanged() {
        val k = entry("k", expiresAt = nowMs + day)
        val targets = listOf(k)

        assertEquals(KeyBatchExpiryOutcome.Unchanged, computeKeyBatchExpiryUpdate(k, KeyBatchExpiryDraft(), nowMs))
        assertEquals(KeyBatchExpiryPreview(), previewKeyBatchExpiry(targets, KeyBatchExpiryDraft(), nowMs))

        val badAmount = extendDraft("0")
        assertEquals(KeyBatchExpiryOutcome.Unchanged, computeKeyBatchExpiryUpdate(k, badAmount, nowMs))
        assertEquals(KeyBatchExpiryPreview(), previewKeyBatchExpiry(targets, badAmount, nowMs))

        val badDays = extendDraft("3651")
        assertEquals(KeyBatchExpiryOutcome.Unchanged, computeKeyBatchExpiryUpdate(k, badDays, nowMs))
        assertEquals(KeyBatchExpiryPreview(), previewKeyBatchExpiry(targets, badDays, nowMs))

        val badHours = extendDraft("87601", KeyBatchExtendUnit.Hours)
        assertEquals(KeyBatchExpiryOutcome.Unchanged, computeKeyBatchExpiryUpdate(k, badHours, nowMs))
        assertEquals(KeyBatchExpiryPreview(), previewKeyBatchExpiry(targets, badHours, nowMs))

        // 计划阶段已解析的时长优先于草稿输入
        assertEquals(
            KeyBatchExpiryOutcome.Apply(nowMs + day + 1_000L, extendedFromNow = false),
            computeKeyBatchExpiryUpdate(k, badAmount, nowMs, parsedExtendMs = 1_000L),
        )
        assertEquals(
            KeyBatchExpiryOutcome.SkipPermanent,
            computeKeyBatchExpiryUpdate(entry("perm", expiresAt = null), badAmount, nowMs, parsedExtendMs = 1_000L),
        )
    }

    @Test
    fun expiryOverwrite_blankPermanentValidDateAndInvalidInput() {
        val kFuture = entry("kFuture", expiresAt = nowMs + day)
        val kPerm = entry("kPerm", expiresAt = null)
        val targets = listOf(kFuture, kPerm)

        val permanent = KeyBatchExpiryDraft(op = KeyBatchExpiryOp.Overwrite, overwriteInput = "   ")
        assertEquals(
            KeyBatchExpiryOutcome.Apply(expiresAt = null, extendedFromNow = false),
            computeKeyBatchExpiryUpdate(kFuture, permanent, nowMs),
        )
        assertEquals(
            KeyBatchExpiryOutcome.Apply(expiresAt = null, extendedFromNow = false),
            computeKeyBatchExpiryUpdate(kPerm, permanent, nowMs),
        )
        assertEquals(
            KeyBatchExpiryPreview(applicable = 2, skippedPermanent = 0, expiredFromNow = 0),
            previewKeyBatchExpiry(targets, permanent, nowMs),
        )

        val dateMs = LocalDateTime.of(2026, 12, 20, 14, 30).atZone(shanghai).toInstant().toEpochMilli()
        val dated = KeyBatchExpiryDraft(op = KeyBatchExpiryOp.Overwrite, overwriteInput = "2026-12-20T14:30")
        assertEquals(
            KeyBatchExpiryOutcome.Apply(expiresAt = dateMs, extendedFromNow = false),
            computeKeyBatchExpiryUpdate(kPerm, dated, nowMs, zone = shanghai),
        )
        assertEquals(
            KeyBatchExpiryPreview(applicable = 2, skippedPermanent = 0, expiredFromNow = 0),
            previewKeyBatchExpiry(targets, dated, nowMs, shanghai),
        )
        // 覆盖已过期 Key 也直接采用输入时间，不走「从当前起算」逻辑
        val expired = entry("expired", expiresAt = nowMs - day)
        assertEquals(
            KeyBatchExpiryOutcome.Apply(expiresAt = dateMs, extendedFromNow = false),
            computeKeyBatchExpiryUpdate(expired, dated, nowMs, zone = shanghai),
        )

        val invalid = KeyBatchExpiryDraft(op = KeyBatchExpiryOp.Overwrite, overwriteInput = "not-a-date")
        assertEquals(KeyBatchExpiryOutcome.Unchanged, computeKeyBatchExpiryUpdate(kFuture, invalid, nowMs, zone = shanghai))
        assertEquals(KeyBatchExpiryPreview(), previewKeyBatchExpiry(targets, invalid, nowMs, shanghai))
    }

    // ───────────── buildKeyBatchExecutionPlan ─────────────

    @Test
    fun plan_emptyDraftAndNonDirtyFieldsAreRejected() {
        val targets = listOf(entry("k1"))
        val plan = buildKeyBatchExecutionPlan(targets, KeyBatchDraft(), nowMs)
        assertFalse(plan.isReady)
        assertEquals("请至少修改一项配置再保存", rejected(plan))
        assertTrue(activeKeyBatchFields(KeyBatchDraft()).isEmpty())

        // dirty=false 的非法并发输入不参与校验，也不构成「修改了一项」
        val notDirty = KeyBatchDraft(maxConcurrent = KeyBatchMaxConcurrentDraft(dirty = false, input = "abc"))
        assertEquals("请至少修改一项配置再保存", rejected(buildKeyBatchExecutionPlan(targets, notDirty, nowMs)))
        assertEquals(emptyList<KeyBatchField>(), activeKeyBatchFields(notDirty))
    }

    @Test
    fun plan_expiryValidationErrors() {
        val targets = listOf(entry("k1"))
        val empty = KeyBatchDraft()

        assertEquals(
            "请输入有效的到期时间",
            rejected(
                buildKeyBatchExecutionPlan(
                    targets,
                    empty.copy(expiry = KeyBatchExpiryDraft(op = KeyBatchExpiryOp.Overwrite, overwriteInput = "not-a-date")),
                    nowMs,
                    shanghai,
                ),
            ),
        )
        assertEquals(
            "顺延时间须为正整数",
            rejected(buildKeyBatchExecutionPlan(targets, empty.copy(expiry = extendDraft("0")), nowMs)),
        )
        assertEquals(
            "请输入顺延时间",
            rejected(buildKeyBatchExecutionPlan(targets, empty.copy(expiry = extendDraft("  ")), nowMs)),
        )
        assertEquals(
            "顺延天数不能超过 3650 天",
            rejected(buildKeyBatchExecutionPlan(targets, empty.copy(expiry = extendDraft("3651")), nowMs)),
        )
        assertEquals(
            "顺延小时数不能超过 87600 小时",
            rejected(buildKeyBatchExecutionPlan(targets, empty.copy(expiry = extendDraft("87601", KeyBatchExtendUnit.Hours)), nowMs)),
        )
    }

    @Test
    fun plan_scopeIncrementalWithNoValuesIsRejectedPerDimension() {
        val targets = listOf(entry("k1"))
        val empty = KeyBatchDraft()

        // 到期错误优先于名单错误
        assertEquals(
            "请输入有效的到期时间",
            rejected(
                buildKeyBatchExecutionPlan(
                    targets,
                    empty.copy(
                        expiry = KeyBatchExpiryDraft(op = KeyBatchExpiryOp.Overwrite, overwriteInput = "bad"),
                        providers = scopeOp(KeyBatchScopeOp.Add, emptyList()),
                    ),
                    nowMs,
                ),
            ),
        )
        // 名单校验顺序：提供商 → 账号 → 路由组 → 模型
        assertEquals(
            "请先选择要追加的提供商",
            rejected(
                buildKeyBatchExecutionPlan(
                    targets,
                    empty.copy(
                        providers = scopeOp(KeyBatchScopeOp.Add, emptyList()),
                        accounts = scopeOp(KeyBatchScopeOp.Remove, emptyList()),
                    ),
                    nowMs,
                ),
            ),
        )
        assertEquals(
            "请先选择要移除的账号",
            rejected(
                buildKeyBatchExecutionPlan(
                    targets,
                    empty.copy(
                        providers = scopeOp(KeyBatchScopeOp.Add, listOf("openai")),
                        accounts = scopeOp(KeyBatchScopeOp.Remove, emptyList()),
                        routingGroups = scopeOp(KeyBatchScopeOp.Add, emptyList()),
                    ),
                    nowMs,
                ),
            ),
        )
        assertEquals(
            "请先选择要追加的路由组",
            rejected(
                buildKeyBatchExecutionPlan(
                    targets,
                    empty.copy(
                        accounts = scopeOp(KeyBatchScopeOp.Add, listOf("a1")),
                        routingGroups = scopeOp(KeyBatchScopeOp.Add, emptyList()),
                        models = scopeOp(KeyBatchScopeOp.Remove, emptyList()),
                    ),
                    nowMs,
                ),
            ),
        )
        assertEquals(
            "请先选择要移除的模型",
            rejected(
                buildKeyBatchExecutionPlan(
                    targets,
                    empty.copy(
                        routingGroups = scopeOp(KeyBatchScopeOp.Remove, listOf("g1")),
                        models = scopeOp(KeyBatchScopeOp.Remove, emptyList()),
                    ),
                    nowMs,
                ),
            ),
        )
        // Overwrite 允许空名单（清空为不限制 / 纯 deny 模式）
        val cleared = ready(
            buildKeyBatchExecutionPlan(
                targets,
                empty.copy(models = scopeOp(KeyBatchScopeOp.Overwrite, emptyList(), ListMode.Allow)),
                nowMs,
            ),
        )
        assertEquals(listOf(KeyBatchField.Models), cleared.activeFields)
        assertEquals(1, cleared.operations.size)
    }

    @Test
    fun plan_maxConcurrentValidationErrorsBeforeUsage() {
        val targets = listOf(entry("k1"))
        val empty = KeyBatchDraft()

        assertEquals(
            "最大并发必须是非负整数（0 或留空表示不限制）",
            rejected(buildKeyBatchExecutionPlan(targets, empty.copy(maxConcurrent = KeyBatchMaxConcurrentDraft(dirty = true, input = "abc")), nowMs)),
        )
        assertEquals(
            "最大并发不能超过 10,000",
            rejected(buildKeyBatchExecutionPlan(targets, empty.copy(maxConcurrent = KeyBatchMaxConcurrentDraft(dirty = true, input = "10001")), nowMs)),
        )
        // 并发校验先于用量限额校验
        val bothInvalid = empty.copy(
            maxConcurrent = KeyBatchMaxConcurrentDraft(dirty = true, input = "10001"),
            usageLimit = KeyBatchUsageDraft(mode = KeyBatchUsageMode.Tokens),
        )
        assertEquals("最大并发不能超过 10,000", rejected(buildKeyBatchExecutionPlan(targets, bothInvalid, nowMs)))
        // 名单校验先于并发校验
        val scopeAndConcurrentInvalid = empty.copy(
            providers = scopeOp(KeyBatchScopeOp.Add, emptyList()),
            maxConcurrent = KeyBatchMaxConcurrentDraft(dirty = true, input = "abc"),
        )
        assertEquals("请先选择要追加的提供商", rejected(buildKeyBatchExecutionPlan(targets, scopeAndConcurrentInvalid, nowMs)))
    }

    @Test
    fun plan_usageValidationErrors() {
        val targets = listOf(entry("k1"))
        val empty = KeyBatchDraft()

        assertEquals(
            "请至少填写一项周期或累计上限，或切换为「不限制」",
            rejected(buildKeyBatchExecutionPlan(targets, empty.copy(usageLimit = KeyBatchUsageDraft(mode = KeyBatchUsageMode.Tokens)), nowMs)),
        )
        assertEquals(
            "每日上限必须是大于 0 的数字",
            rejected(
                buildKeyBatchExecutionPlan(
                    targets,
                    empty.copy(usageLimit = KeyBatchUsageDraft(mode = KeyBatchUsageMode.Tokens, daily = KeyBatchPeriodDraft("abc"))),
                    nowMs,
                ),
            ),
        )
        assertEquals(
            "每周上限必须是正整数",
            rejected(
                buildKeyBatchExecutionPlan(
                    targets,
                    empty.copy(usageLimit = KeyBatchUsageDraft(mode = KeyBatchUsageMode.Requests, weekly = KeyBatchPeriodDraft("1.5"))),
                    nowMs,
                ),
            ),
        )
    }

    @Test
    fun plan_matchesUpstreamVector() {
        val k1 = entry("k1", expiresAt = nowMs + 2 * day, allowedModels = listOf("gpt-5"))
        val k2 = entry("k2", expiresAt = null)
        val k3 = entry("k3", expiresAt = null, allowedModels = listOf("gpt-5"))
        val draft = KeyBatchDraft(
            expiry = extendDraft("5", KeyBatchExtendUnit.Days),
            models = scopeOp(KeyBatchScopeOp.Add, listOf("claude-4")),
        )
        val plan = ready(buildKeyBatchExecutionPlan(listOf(k1, k2, k3), draft, nowMs))
        assertEquals(listOf(KeyBatchField.Expiry, KeyBatchField.Models), plan.activeFields)
        assertEquals(1, plan.skippedKeysCount)
        assertEquals(2, plan.operations.size)

        val op1 = plan.operations[0]
        assertEquals("k1", op1.entry.id)
        assertEquals(KeyBatchPatchValue.Assigned<Long?>(nowMs + 7 * day), op1.patch.expiresAt)
        assertEquals(KeyBatchPatchValue.Assigned(listOf("gpt-5", "claude-4")), op1.patch.allowedModels)
        assertEquals(KeyBatchPatchValue.Assigned(ListMode.Allow), op1.patch.modelListMode)
        assertEquals(KeyBatchPatchValue.Unchanged, op1.patch.allowedProviders)
        assertEquals(KeyBatchPatchValue.Unchanged, op1.patch.providerListMode)
        assertEquals(KeyBatchPatchValue.Unchanged, op1.patch.allowedAccounts)
        assertEquals(KeyBatchPatchValue.Unchanged, op1.patch.accountListMode)
        assertEquals(KeyBatchPatchValue.Unchanged, op1.patch.allowedRoutingGroups)
        assertEquals(KeyBatchPatchValue.Unchanged, op1.patch.routingGroupListMode)
        assertEquals(KeyBatchPatchValue.Unchanged, op1.patch.maxConcurrent)
        assertEquals(KeyBatchPatchValue.Unchanged, op1.patch.usageLimit)
        assertFalse(op1.patch.isEmpty)
        assertEquals(
            k1.copy(expiresAt = nowMs + 7 * day, allowedModels = listOf("gpt-5", "claude-4")),
            op1.patch.applyTo(k1),
        )

        val op3 = plan.operations[1]
        assertEquals("k3", op3.entry.id)
        assertEquals(KeyBatchPatchValue.Unchanged, op3.patch.expiresAt)
        assertEquals(KeyBatchPatchValue.Assigned(listOf("gpt-5", "claude-4")), op3.patch.allowedModels)
        assertEquals(KeyBatchPatchValue.Assigned(ListMode.Allow), op3.patch.modelListMode)
        assertEquals(k3.copy(allowedModels = listOf("gpt-5", "claude-4")), op3.patch.applyTo(k3))
    }

    @Test
    fun plan_allSkippedIsStillReadyWithEmptyOperations() {
        val permanent = entry("kPerm", expiresAt = null)
        val draft = KeyBatchDraft(expiry = extendDraft("7", KeyBatchExtendUnit.Days))
        val plan = ready(buildKeyBatchExecutionPlan(listOf(permanent), draft, nowMs))
        assertEquals(listOf(KeyBatchField.Expiry), plan.activeFields)
        assertTrue(plan.operations.isEmpty())
        assertEquals(1, plan.skippedKeysCount)
        assertTrue(plan.isReady)
    }

    @Test
    fun plan_expiryOverwriteAppliesToEveryKeyIncludingPermanent() {
        val kFuture = entry("kFuture", expiresAt = nowMs + day)
        val kPerm = entry("kPerm", expiresAt = null)
        val targets = listOf(kFuture, kPerm)

        val toPermanent = KeyBatchDraft(expiry = KeyBatchExpiryDraft(op = KeyBatchExpiryOp.Overwrite, overwriteInput = "  "))
        val planA = ready(buildKeyBatchExecutionPlan(targets, toPermanent, nowMs, shanghai))
        assertEquals(listOf(KeyBatchField.Expiry), planA.activeFields)
        assertEquals(2, planA.operations.size)
        assertEquals(0, planA.skippedKeysCount)
        for (op in planA.operations) {
            assertEquals(KeyBatchPatchValue.Assigned<Long?>(null), op.patch.expiresAt)
            assertNull(op.patch.applyTo(op.entry).expiresAt)
            assertTrue(op.patch.allowedModels is KeyBatchPatchValue.Unchanged)
        }

        val dateMs = LocalDateTime.of(2026, 12, 20, 14, 30).atZone(shanghai).toInstant().toEpochMilli()
        val toDated = KeyBatchDraft(
            expiry = KeyBatchExpiryDraft(op = KeyBatchExpiryOp.Overwrite, overwriteInput = "2026-12-20T14:30"),
        )
        val planB = ready(buildKeyBatchExecutionPlan(targets, toDated, nowMs, shanghai))
        assertEquals(2, planB.operations.size)
        for (op in planB.operations) {
            assertEquals(KeyBatchPatchValue.Assigned<Long?>(dateMs), op.patch.expiresAt)
            assertEquals(dateMs, op.patch.applyTo(op.entry).expiresAt)
        }
    }

    @Test
    fun plan_maxConcurrentAndUsageApplyToEveryKey() {
        val k1 = entry("k1")
        val k2 = entry("k2", expiresAt = null)
        val draft = KeyBatchDraft(
            maxConcurrent = KeyBatchMaxConcurrentDraft(dirty = true, input = "5"),
            usageLimit = KeyBatchUsageDraft(
                mode = KeyBatchUsageMode.Tokens,
                daily = KeyBatchPeriodDraft("1", KeyBatchTokenUnit.Wan),
            ),
        )
        val plan = ready(buildKeyBatchExecutionPlan(listOf(k1, k2), draft, nowMs))
        assertEquals(listOf(KeyBatchField.MaxConcurrent, KeyBatchField.UsageLimit), plan.activeFields)
        assertEquals(0, plan.skippedKeysCount)
        assertEquals(2, plan.operations.size)
        val expectedLimit = KeyUsageLimit(
            metric = UsageLimitMetric.Tokens,
            daily = 10_000L,
            weekly = null,
            monthly = null,
            total = null,
        )
        for (op in plan.operations) {
            assertEquals(KeyBatchPatchValue.Assigned<Int?>(5), op.patch.maxConcurrent)
            assertEquals(KeyBatchPatchValue.Assigned<KeyUsageLimit?>(expectedLimit), op.patch.usageLimit)
            assertEquals(KeyBatchPatchValue.Unchanged, op.patch.expiresAt)
            assertEquals(5, op.patch.applyTo(op.entry).maxConcurrent)
            assertEquals(expectedLimit, op.patch.applyTo(op.entry).usageLimit)
        }
        assertEquals(k1.copy(maxConcurrent = 5, usageLimit = expectedLimit), plan.operations[0].patch.applyTo(k1))
        assertEquals(k2.copy(maxConcurrent = 5, usageLimit = expectedLimit), plan.operations[1].patch.applyTo(k2))
    }

    @Test
    fun plan_limitClearAndZeroConcurrentUseNullPatchValues() {
        val k = entry(
            "k1",
            maxConcurrent = 8,
            usageLimit = KeyUsageLimit(UsageLimitMetric.Requests, total = 100L),
        )
        val draft = KeyBatchDraft(
            maxConcurrent = KeyBatchMaxConcurrentDraft(dirty = true, input = ""),
            usageLimit = KeyBatchUsageDraft(mode = KeyBatchUsageMode.None),
        )
        val plan = ready(buildKeyBatchExecutionPlan(listOf(k), draft, nowMs))
        assertEquals(listOf(KeyBatchField.MaxConcurrent, KeyBatchField.UsageLimit), plan.activeFields)
        val op = plan.operations.single()
        assertEquals(KeyBatchPatchValue.Assigned<Int?>(null), op.patch.maxConcurrent)
        assertEquals(KeyBatchPatchValue.Assigned<KeyUsageLimit?>(null), op.patch.usageLimit)
        assertNull(op.patch.applyTo(k).maxConcurrent)
        assertNull(op.patch.applyTo(k).usageLimit)
        assertEquals(0, plan.skippedKeysCount)

        // "0" 与留空同义：清空并发限制；Requests 模式下单位为 1
        val zeroDraft = KeyBatchDraft(
            maxConcurrent = KeyBatchMaxConcurrentDraft(dirty = true, input = "0"),
            usageLimit = KeyBatchUsageDraft(
                mode = KeyBatchUsageMode.Requests,
                total = KeyBatchPeriodDraft("100", KeyBatchTokenUnit.Yi),
            ),
        )
        val zeroOp = ready(buildKeyBatchExecutionPlan(listOf(k), zeroDraft, nowMs)).operations.single()
        assertEquals(KeyBatchPatchValue.Assigned<Int?>(null), zeroOp.patch.maxConcurrent)
        assertEquals(
            KeyBatchPatchValue.Assigned<KeyUsageLimit?>(KeyUsageLimit(metric = UsageLimitMetric.Requests, total = 100L)),
            zeroOp.patch.usageLimit,
        )
    }

    @Test
    fun plan_allFieldsActiveOrderAndPatchContent() {
        val draft = KeyBatchDraft(
            expiry = KeyBatchExpiryDraft(op = KeyBatchExpiryOp.Overwrite, overwriteInput = ""),
            providers = scopeOp(KeyBatchScopeOp.Overwrite, listOf("openai"), ListMode.Deny),
            accounts = scopeOp(KeyBatchScopeOp.Overwrite, emptyList(), ListMode.Allow),
            routingGroups = scopeOp(KeyBatchScopeOp.Remove, listOf("g1")),
            models = scopeOp(KeyBatchScopeOp.Add, listOf("claude-4")),
            maxConcurrent = KeyBatchMaxConcurrentDraft(dirty = true, input = "0"),
            usageLimit = KeyBatchUsageDraft(mode = KeyBatchUsageMode.None),
        )
        assertEquals(
            listOf(
                KeyBatchField.Expiry,
                KeyBatchField.Providers,
                KeyBatchField.Accounts,
                KeyBatchField.RoutingGroups,
                KeyBatchField.Models,
                KeyBatchField.MaxConcurrent,
                KeyBatchField.UsageLimit,
            ),
            activeKeyBatchFields(draft),
        )
        val k = entry(
            "k",
            expiresAt = nowMs + day,
            allowedModels = listOf("gpt-5"),
            allowedRoutingGroups = listOf("g1", "g2"),
            allowedProviders = listOf("anthropic"),
            allowedAccounts = listOf("a1"),
            maxConcurrent = 9,
            usageLimit = KeyUsageLimit(UsageLimitMetric.Tokens, daily = 10L),
        )
        val plan = ready(buildKeyBatchExecutionPlan(listOf(k), draft, nowMs))
        val patch = plan.operations.single().patch
        assertEquals(0, plan.skippedKeysCount)
        assertEquals(KeyBatchPatchValue.Assigned<Long?>(null), patch.expiresAt)
        assertEquals(KeyBatchPatchValue.Assigned(listOf("openai")), patch.allowedProviders)
        assertEquals(KeyBatchPatchValue.Assigned(ListMode.Deny), patch.providerListMode)
        assertEquals(KeyBatchPatchValue.Assigned(emptyList<String>()), patch.allowedAccounts)
        assertEquals(KeyBatchPatchValue.Assigned(ListMode.Allow), patch.accountListMode)
        assertEquals(KeyBatchPatchValue.Assigned(listOf("g2")), patch.allowedRoutingGroups)
        assertEquals(KeyBatchPatchValue.Assigned(ListMode.Allow), patch.routingGroupListMode)
        assertEquals(KeyBatchPatchValue.Assigned(listOf("gpt-5", "claude-4")), patch.allowedModels)
        assertEquals(KeyBatchPatchValue.Assigned(ListMode.Allow), patch.modelListMode)
        assertEquals(KeyBatchPatchValue.Assigned<Int?>(null), patch.maxConcurrent)
        assertEquals(KeyBatchPatchValue.Assigned<KeyUsageLimit?>(null), patch.usageLimit)
        assertFalse(patch.isEmpty)

        val updated = patch.applyTo(k)
        assertNull(updated.expiresAt)
        assertEquals(listOf("openai"), updated.allowedProviders)
        assertEquals(ListMode.Deny, updated.listModes.providers)
        assertTrue(updated.allowedAccounts.isEmpty())
        assertEquals(ListMode.Allow, updated.listModes.accounts)
        assertEquals(listOf("g2"), updated.allowedRoutingGroups)
        assertEquals(ListMode.Allow, updated.listModes.routingGroups)
        assertEquals(listOf("gpt-5", "claude-4"), updated.allowedModels)
        assertEquals(ListMode.Allow, updated.listModes.models)
        assertNull(updated.maxConcurrent)
        assertNull(updated.usageLimit)
    }

    @Test
    fun plan_mixedExpiryAndScopeSkipsCountOnlyKeysWithNoAppliedField() {
        // 三处都跳过：到期永久的 Key 顺延跳过；providers 空（Remove→unlimited）；models 空（Add→unlimited）
        val skippedByAll = entry(
            "skipped",
            expiresAt = null,
            allowedModels = emptyList(),
            allowedProviders = emptyList(),
        )
        val changed = entry(
            "changed",
            expiresAt = nowMs + day,
            allowedModels = listOf("gpt-5"),
        )
        val draft = KeyBatchDraft(
            expiry = extendDraft("2", KeyBatchExtendUnit.Days),
            providers = scopeOp(KeyBatchScopeOp.Remove, listOf("openai")),
            models = scopeOp(KeyBatchScopeOp.Add, listOf("claude-4")),
        )
        val plan = ready(buildKeyBatchExecutionPlan(listOf(skippedByAll, changed), draft, nowMs))
        assertEquals(listOf(KeyBatchField.Expiry, KeyBatchField.Providers, KeyBatchField.Models), plan.activeFields)
        assertEquals(1, plan.skippedKeysCount)
        val op = plan.operations.single()
        assertEquals("changed", op.entry.id)
        assertEquals(KeyBatchPatchValue.Assigned<Long?>(nowMs + 3 * day), op.patch.expiresAt)
        // changed 的 providers 是空名单 → Remove 跳过 unlimited，不写提供商补丁
        assertEquals(KeyBatchPatchValue.Unchanged, op.patch.allowedProviders)
        assertEquals(KeyBatchPatchValue.Unchanged, op.patch.providerListMode)
        assertEquals(KeyBatchPatchValue.Assigned(listOf("gpt-5", "claude-4")), op.patch.allowedModels)
        assertEquals(KeyBatchPatchValue.Assigned(ListMode.Allow), op.patch.modelListMode)
        assertEquals(
            changed.copy(expiresAt = nowMs + 3 * day, allowedModels = listOf("gpt-5", "claude-4")),
            op.patch.applyTo(changed),
        )
    }

    // ───────────── KeyBatchPatch basics ─────────────

    @Test
    fun patch_emptyAndApplyToIdentity() {
        val patch = KeyBatchPatch()
        assertTrue(patch.isEmpty)
        val k = entry(
            "k",
            expiresAt = nowMs + day,
            maxConcurrent = 3,
            usageLimit = KeyUsageLimit(UsageLimitMetric.Tokens, daily = 1L),
            allowedModels = listOf("gpt-5"),
            modelsMode = ListMode.Deny,
        )
        assertEquals(k, patch.applyTo(k))
        assertFalse(KeyBatchPatch(maxConcurrent = KeyBatchPatchValue.Assigned<Int?>(null)).isEmpty)
        assertFalse(KeyBatchPatch(expiresAt = KeyBatchPatchValue.Assigned<Long?>(null)).isEmpty)
        assertFalse(KeyBatchPatch(usageLimit = KeyBatchPatchValue.Assigned<KeyUsageLimit?>(null)).isEmpty)
    }

    // ───────────── keyBatchGuardLastActiveKey ─────────────

    private val guardPrefix: String =
        "面板管理员已注册，至少要保留一把启用的网关 Key（桌面端管理界面靠它访问）：请先创建新的 Key，再"

    @Test
    fun guardLastActiveKey_allowsWhenNotApplicable() {
        val onlyEnabled = listOf(entry("k1", enabled = true))
        // 面板未启用：不保护
        assertNull(keyBatchGuardLastActiveKey(onlyEnabled, "k1", "停用", panelAuthEnabled = false))
        assertNull(keyBatchGuardLastActiveKey(onlyEnabled, "k1", "删除", panelAuthEnabled = false))

        // 目标不存在：交给调用方报 404
        assertNull(keyBatchGuardLastActiveKey(onlyEnabled, "missing", "删除", panelAuthEnabled = true))

        // 目标本来就停用：放行
        assertNull(
            keyBatchGuardLastActiveKey(listOf(entry("k1", enabled = false)), "k1", "删除", panelAuthEnabled = true),
        )

        // 还有别的启用 Key：放行
        val twoEnabled = listOf(entry("k1"), entry("k2"))
        assertNull(keyBatchGuardLastActiveKey(twoEnabled, "k1", "删除", panelAuthEnabled = true))
        assertNull(keyBatchGuardLastActiveKey(twoEnabled, "k2", "停用", panelAuthEnabled = true))
    }

    @Test
    fun guardLastActiveKey_rejectsLastEnabledKeyWithUpstreamMessage() {
        val entries = listOf(entry("k1", enabled = true), entry("k2", enabled = false), entry("k3", enabled = false))
        assertEquals(
            guardPrefix + "停用这一把",
            keyBatchGuardLastActiveKey(entries, "k1", "停用", panelAuthEnabled = true),
        )
        assertEquals(
            guardPrefix + "删除这一把",
            keyBatchGuardLastActiveKey(entries, "k1", "删除", panelAuthEnabled = true),
        )
        // 目标是停用的那把：即便全局只剩一把启用 Key，也不触发（保护只针对要改的启用 Key）
        assertNull(keyBatchGuardLastActiveKey(entries, "k2", "删除", panelAuthEnabled = true))
        assertNull(keyBatchGuardLastActiveKey(entries, "k2", "停用", panelAuthEnabled = true))
    }
}
