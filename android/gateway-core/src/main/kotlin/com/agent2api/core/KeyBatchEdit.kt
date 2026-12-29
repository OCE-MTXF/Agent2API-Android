package com.agent2api.core

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale

/**
 * 网关 Key 批量编辑的纯计算核心 —— 上游 Agent2API v3.7.6 的逐语义 Kotlin 移植。
 *
 * 上游对照（`desktop-tauri/ui-islands/src/islands/keys/`）：
 *  - `keys-batch-logic.ts`：批处理草稿（四维黑白名单增/删/覆盖、到期时间覆盖/顺延、
 *    最大并发、用量限额）→ 逐 Key 补丁 [KeyBatchPatch]，以及保存前的整单校验与预览统计；
 *  - `keys-types.ts`：`parseMaxConcurrentDraft` / `parseUsageDraft` / `parseDateTimeLocalInput` /
 *    `formatDateTimeLocalInput` / `normalizeListMode`；
 *  - `api/keys_api.rs::guard_last_active_key`（v3.7.6）：删除/停用最后一把启用 Key 的保护文案。
 *
 * 设计约束：
 *  - 纯函数：无 I/O、无 Android 依赖、不读系统时钟；`nowMs` 与 `ZoneId` 全部显式传入；
 *  - 保留用户输入顺序（名单追加/过滤都是稳定顺序），比较按上游 `Set` 精确匹配（区分大小写、不去空格）；
 *  - 补丁字段采用三态 [KeyBatchPatchValue]：`Unchanged`（不改）/ `Assigned(value)`（写入，值可为 `null` = 清除）；
 *  - 复用 [KeyScopeEntry]、[ListMode]、[KeyListModes]、[KeyUsageLimit]、[UsageLimitMetric]
 *    （`KeyScopePolicy.kt`），不重复定义 Key 模型。
 *
 * 与 JS 的已知边界差异（不影响 `datetime-local` 输入与测试向量）：
 *  - 数字解析只接受十进制/小数点/科学计数法（JS `Number` 还接受 `0x10`/`0b10`/`0o10` 字面量，这里不接受）；
 *  - 到期时间输入按 ISO 本地时间 `yyyy-MM-dd'T'HH:mm[:ss[.SSS]]` 解析并落到传入时区
 *    （JS `new Date(string)` 还接受纯日期、带偏移、自然语言等格式，这里只支持界面实际产出的本地时间）。
 */
object KeyBatchEdit {
    // 常量与预设
    const val MS_PER_HOUR: Long = 3_600_000L
    const val MS_PER_DAY: Long = 86_400_000L
    const val MAX_EXTEND_DAYS: Long = 3_650L
    const val MAX_EXTEND_HOURS: Long = 87_600L
}

/** 顺延快捷预设（上游 `EXTEND_PRESETS`：1 天 / 7 天 / 30 天）。 */
data class KeyBatchExtendPreset(val amount: Long, val unit: KeyBatchExtendUnit)

val KEY_BATCH_EXTEND_PRESETS: List<KeyBatchExtendPreset> = listOf(
    KeyBatchExtendPreset(1L, KeyBatchExtendUnit.Days),
    KeyBatchExtendPreset(7L, KeyBatchExtendUnit.Days),
    KeyBatchExtendPreset(30L, KeyBatchExtendUnit.Days),
)

// ───────────────────────── 枚举 ─────────────────────────

/** 访问范围四维（上游 `ScopeDimension`，顺序与 `SCOPE_DIMS` 一致）。 */
enum class KeyBatchDimension(val wireName: String, val label: String) {
    Providers("providers", "提供商"),
    Accounts("accounts", "账号"),
    RoutingGroups("routingGroups", "路由组"),
    Models("models", "模型"),
}

/** 名单维度的批量操作（上游 `ScopeBatchOp`）。 */
enum class KeyBatchScopeOp { Keep, Overwrite, Add, Remove }

/** 到期时间的批量操作（上游 `ExpiryBatchOp`）。 */
enum class KeyBatchExpiryOp { Keep, Overwrite, Extend }

/** 顺延时间单位（上游 `ExtendUnit`）。 */
enum class KeyBatchExtendUnit(val wireName: String) {
    Days("days"),
    Hours("hours"),
}

/** 用量限额的批量模式（上游 `BatchUsageMode = 'keep' | UsageLimitMode`）。 */
enum class KeyBatchUsageMode { Keep, None, Tokens, Requests }

/** Token 展示单位（上游 `TokenUnit`：`unit` / `wan` 万 / `yi` 亿）。 */
enum class KeyBatchTokenUnit(val wireName: String, val multiplier: Long) {
    Unit("unit", 1L),
    Wan("wan", 10_000L),
    Yi("yi", 100_000_000L),
}

/** 用量限额周期（上游 `LimitPeriodKey`，顺序即校验顺序）。 */
enum class KeyBatchPeriod(val wireName: String, val fullLabel: String) {
    Daily("daily", "每日上限"),
    Weekly("weekly", "每周上限"),
    Monthly("monthly", "每月上限"),
    Total("total", "累计总量上限"),
}

/** 批量编辑涉及的配置项（上游 `BatchFieldKey`，顺序即 [activeKeyBatchFields] 的输出顺序）。 */
enum class KeyBatchField(val wireName: String) {
    Expiry("expiry"),
    Providers("providers"),
    Accounts("accounts"),
    RoutingGroups("routingGroups"),
    Models("models"),
    MaxConcurrent("maxConcurrent"),
    UsageLimit("usageLimit"),
}

// ───────────────────────── 解析结果 ─────────────────────────

/** 解析结果：`Ok.value` 可为 `null`（表示「不限制 / 永久有效 / 清除」）。 */
sealed interface KeyBatchParseResult<out T> {
    data class Ok<T>(val value: T) : KeyBatchParseResult<T>
    data class Invalid(val error: String) : KeyBatchParseResult<Nothing>
}

/** 顺延时长解析结果（上游 `parseExtendDurationMs`）。 */
data class KeyBatchExtendDuration(
    val amount: Long,
    val unit: KeyBatchExtendUnit,
    val ms: Long,
)

// ───────────────────────── 草稿模型 ─────────────────────────

/** 单个名单维度的批量草稿（上游 `ScopeDraft`）。 */
data class KeyBatchScopeDraft(
    val op: KeyBatchScopeOp = KeyBatchScopeOp.Keep,
    /** 仅 `Overwrite` 生效；`Add` / `Remove` 成功后模式固定落为 [ListMode.Allow]。 */
    val listMode: ListMode = ListMode.Allow,
    val values: List<String> = emptyList(),
)

/** 到期时间批量草稿（上游 `ExpiryDraft`）。 */
data class KeyBatchExpiryDraft(
    val op: KeyBatchExpiryOp = KeyBatchExpiryOp.Keep,
    /** `Overwrite`：空串 = 永久有效；否则为 `datetime-local` 本地时间串。 */
    val overwriteInput: String = "",
    val extendAmount: String = "7",
    val extendUnit: KeyBatchExtendUnit = KeyBatchExtendUnit.Days,
)

/** 单个周期上限的输入草稿（上游 `PeriodFieldDraft`）。 */
data class KeyBatchPeriodDraft(
    val amount: String = "",
    val unit: KeyBatchTokenUnit = KeyBatchTokenUnit.Wan,
)

/** 用量限额批量草稿（上游 `UsageLimitDraft`；`Keep` = 不改）。 */
data class KeyBatchUsageDraft(
    val mode: KeyBatchUsageMode = KeyBatchUsageMode.Keep,
    val daily: KeyBatchPeriodDraft = KeyBatchPeriodDraft(),
    val weekly: KeyBatchPeriodDraft = KeyBatchPeriodDraft(),
    val monthly: KeyBatchPeriodDraft = KeyBatchPeriodDraft(),
    val total: KeyBatchPeriodDraft = KeyBatchPeriodDraft(),
) {
    fun field(period: KeyBatchPeriod): KeyBatchPeriodDraft = when (period) {
        KeyBatchPeriod.Daily -> daily
        KeyBatchPeriod.Weekly -> weekly
        KeyBatchPeriod.Monthly -> monthly
        KeyBatchPeriod.Total -> total
    }
}

/** 最大并发批量草稿：只有 `dirty == true` 才参与校验与写入（上游 `BatchDraft.maxConcurrent`）。 */
data class KeyBatchMaxConcurrentDraft(
    val dirty: Boolean = false,
    val input: String = "",
)

/** 批量编辑整单草稿（上游 `BatchDraft`）。 */
data class KeyBatchDraft(
    val expiry: KeyBatchExpiryDraft = KeyBatchExpiryDraft(),
    val providers: KeyBatchScopeDraft = KeyBatchScopeDraft(),
    val accounts: KeyBatchScopeDraft = KeyBatchScopeDraft(),
    val routingGroups: KeyBatchScopeDraft = KeyBatchScopeDraft(),
    val models: KeyBatchScopeDraft = KeyBatchScopeDraft(),
    val maxConcurrent: KeyBatchMaxConcurrentDraft = KeyBatchMaxConcurrentDraft(),
    val usageLimit: KeyBatchUsageDraft = KeyBatchUsageDraft(),
) {
    fun scope(dim: KeyBatchDimension): KeyBatchScopeDraft = when (dim) {
        KeyBatchDimension.Providers -> providers
        KeyBatchDimension.Accounts -> accounts
        KeyBatchDimension.RoutingGroups -> routingGroups
        KeyBatchDimension.Models -> models
    }
}

// ───────────────────────── 补丁模型 ─────────────────────────

/**
 * 补丁字段的三态值（上游 `BatchPatch` 的 `undefined` / 有值 / `null`）：
 *  - [Unchanged]：该字段不修改；
 *  - [Assigned]：写入该值；值本身为 `null` 表示「清除」——到期时间变永久、并发/用量限额变不限制。
 */
sealed interface KeyBatchPatchValue<out T> {
    data object Unchanged : KeyBatchPatchValue<Nothing>
    data class Assigned<T>(val value: T) : KeyBatchPatchValue<T>
}

/**
 * 单把 Key 的批量补丁（上游 `BatchPatch`）。
 * 写入顺序与上游 `assignScopePatch` 一致：每个名单维度同时给出名单与模式。
 */
data class KeyBatchPatch(
    val expiresAt: KeyBatchPatchValue<Long?> = KeyBatchPatchValue.Unchanged,
    val allowedProviders: KeyBatchPatchValue<List<String>> = KeyBatchPatchValue.Unchanged,
    val providerListMode: KeyBatchPatchValue<ListMode> = KeyBatchPatchValue.Unchanged,
    val allowedAccounts: KeyBatchPatchValue<List<String>> = KeyBatchPatchValue.Unchanged,
    val accountListMode: KeyBatchPatchValue<ListMode> = KeyBatchPatchValue.Unchanged,
    val allowedRoutingGroups: KeyBatchPatchValue<List<String>> = KeyBatchPatchValue.Unchanged,
    val routingGroupListMode: KeyBatchPatchValue<ListMode> = KeyBatchPatchValue.Unchanged,
    val allowedModels: KeyBatchPatchValue<List<String>> = KeyBatchPatchValue.Unchanged,
    val modelListMode: KeyBatchPatchValue<ListMode> = KeyBatchPatchValue.Unchanged,
    val maxConcurrent: KeyBatchPatchValue<Int?> = KeyBatchPatchValue.Unchanged,
    val usageLimit: KeyBatchPatchValue<KeyUsageLimit?> = KeyBatchPatchValue.Unchanged,
) {
    val isEmpty: Boolean
        get() = expiresAt.isUnchanged() &&
            allowedProviders.isUnchanged() && providerListMode.isUnchanged() &&
            allowedAccounts.isUnchanged() && accountListMode.isUnchanged() &&
            allowedRoutingGroups.isUnchanged() && routingGroupListMode.isUnchanged() &&
            allowedModels.isUnchanged() && modelListMode.isUnchanged() &&
            maxConcurrent.isUnchanged() && usageLimit.isUnchanged()

    /** 把补丁应用到一把 Key 上（接线层拿到 [buildKeyBatchExecutionPlan] 后即可逐把落库）。 */
    fun applyTo(entry: KeyScopeEntry): KeyScopeEntry = entry.copy(
        expiresAt = expiresAt.orElse(entry.expiresAt),
        allowedProviders = allowedProviders.orElse(entry.allowedProviders),
        allowedAccounts = allowedAccounts.orElse(entry.allowedAccounts),
        allowedRoutingGroups = allowedRoutingGroups.orElse(entry.allowedRoutingGroups),
        allowedModels = allowedModels.orElse(entry.allowedModels),
        listModes = entry.listModes.copy(
            providers = providerListMode.orElse(entry.listModes.providers),
            accounts = accountListMode.orElse(entry.listModes.accounts),
            routingGroups = routingGroupListMode.orElse(entry.listModes.routingGroups),
            models = modelListMode.orElse(entry.listModes.models),
        ),
        maxConcurrent = maxConcurrent.orElse(entry.maxConcurrent),
        usageLimit = usageLimit.orElse(entry.usageLimit),
    )
}

/** 一条待执行操作：目标 Key + 只含实际变化字段的补丁（上游 `KeyBatchOperation`）。 */
data class KeyBatchOperation(
    val entry: KeyScopeEntry,
    val patch: KeyBatchPatch,
)

/** 批量保存计划（上游 `BatchExecutionPlan`）：整单校验失败，或给出逐 Key 操作列表。 */
sealed interface KeyBatchExecutionPlan {
    data class Ready(
        val activeFields: List<KeyBatchField>,
        val operations: List<KeyBatchOperation>,
        /** 没有被任何字段实际改动、因此不会发请求的 Key 数量。 */
        val skippedKeysCount: Int,
    ) : KeyBatchExecutionPlan

    data class Rejected(val error: String) : KeyBatchExecutionPlan

    val isReady: Boolean get() = this is Ready
}

// ───────────────────────── 逐 Key 结果 ─────────────────────────

/** 名单更新的跳过原因（上游 `ScopeSkipReason`）。 */
enum class KeyBatchScopeSkipReason {
    Unlimited,
    Deny,
    WouldEmpty,
    NoChange,
}

/** 单把 Key 的名单维度更新结果（上游 `ScopeKeyOutcome`）。 */
sealed interface KeyBatchScopeOutcome {
    /** `Keep`，或 `Add`/`Remove` 但一个值都没选：不修改。 */
    data object Unchanged : KeyBatchScopeOutcome

    /** 写入 `list` 与 `listMode`。 */
    data class Apply(val list: List<String>, val listMode: ListMode) : KeyBatchScopeOutcome

    /** 安全跳过，原因见 [reason]。 */
    data class Skip(val reason: KeyBatchScopeSkipReason) : KeyBatchScopeOutcome
}

/** 单把 Key 的到期时间更新结果（上游 `ExpiryKeyOutcome`）。 */
sealed interface KeyBatchExpiryOutcome {
    /** 保持不变：`Keep`、覆盖输入非法或顺延输入非法。 */
    data object Unchanged : KeyBatchExpiryOutcome

    /**
     * 写入新的到期时间：`expiresAt == null` 表示永久有效；
     * `extendedFromNow` 为 `true` 表示原 Key 已过期，从当前时刻起算顺延。
     */
    data class Apply(val expiresAt: Long?, val extendedFromNow: Boolean = false) : KeyBatchExpiryOutcome

    /** 顺延遇到永久有效的 Key：跳过。 */
    data object SkipPermanent : KeyBatchExpiryOutcome
}

/** 名单维度预览统计（上游 `ScopePreviewStats`）。 */
data class KeyBatchScopePreview(
    val applicable: Int = 0,
    val skippedUnlimited: Int = 0,
    val skippedDeny: Int = 0,
    val skippedWouldEmpty: Int = 0,
    val skippedNoChange: Int = 0,
)

/** 到期时间预览统计（上游 `ExpiryPreviewStats`）。 */
data class KeyBatchExpiryPreview(
    val applicable: Int = 0,
    val skippedPermanent: Int = 0,
    val expiredFromNow: Int = 0,
)

// ───────────────────────── 基础解析 ─────────────────────────

private val JS_DECIMAL_REGEX = Regex("^[+-]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][+-]?\\d+)?$")

/** 对齐 JS `Number(trimmed)` 的十进制/指数形式（不支持 0x/0b/0o 字面量）。 */
private fun jsNumber(raw: String): Double? =
    if (JS_DECIMAL_REGEX.matches(raw)) raw.toDoubleOrNull() else null

private fun KeyBatchPatchValue<*>.isUnchanged(): Boolean = this === KeyBatchPatchValue.Unchanged

private fun <T> KeyBatchPatchValue<T>.orElse(current: T): T = when (this) {
    KeyBatchPatchValue.Unchanged -> current
    is KeyBatchPatchValue.Assigned -> this.value
}

/** 上游 `formatDateTimeLocalInput`：`yyyy-MM-dd'T'HH:mm`（本地时区）；空/非正/溢出 → `""`。 */
fun formatKeyBatchDateTimeLocal(ms: Long?, zone: ZoneId = ZoneId.systemDefault()): String {
    if (ms == null || ms <= 0L) return ""
    val date = runCatching { Instant.ofEpochMilli(ms).atZone(zone) }.getOrNull() ?: return ""
    return String.format(
        Locale.ROOT,
        "%04d-%02d-%02dT%02d:%02d",
        date.year,
        date.monthValue,
        date.dayOfMonth,
        date.hour,
        date.minute,
    )
}

/**
 * 上游 `parseDateTimeLocalInput`：空白 → `Ok(null)`（永久）；非法/非正 → `Invalid("请输入有效的到期时间")`；
 * 合法 → `Ok(本地时间在该时区的毫秒时间戳)`。
 */
fun parseKeyBatchDateTimeLocal(
    raw: String,
    zone: ZoneId = ZoneId.systemDefault(),
): KeyBatchParseResult<Long?> {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return KeyBatchParseResult.Ok<Long?>(null)
    val local = runCatching { LocalDateTime.parse(trimmed) }.getOrNull()
    val ms = local?.let { runCatching { it.atZone(zone).toInstant().toEpochMilli() }.getOrNull() }
    if (ms == null || ms <= 0L) return KeyBatchParseResult.Invalid("请输入有效的到期时间")
    return KeyBatchParseResult.Ok<Long?>(ms)
}

/**
 * 上游 `parseExtendDurationMs`：正整数；天 ≤ 3650、小时 ≤ 87600。
 * 成功返回毫秒时长（[KeyBatchExtendDuration.ms]）。
 */
fun parseKeyBatchExtendDuration(
    amountRaw: String,
    unit: KeyBatchExtendUnit,
): KeyBatchParseResult<KeyBatchExtendDuration> {
    val trimmed = amountRaw.trim()
    if (trimmed.isEmpty()) return KeyBatchParseResult.Invalid("请输入顺延时间")
    val num = jsNumber(trimmed)
    if (num == null || !num.isFinite() || kotlin.math.floor(num) != num || num <= 0.0) {
        return KeyBatchParseResult.Invalid("顺延时间须为正整数")
    }
    if (unit == KeyBatchExtendUnit.Days && num > KeyBatchEdit.MAX_EXTEND_DAYS.toDouble()) {
        return KeyBatchParseResult.Invalid("顺延天数不能超过 ${KeyBatchEdit.MAX_EXTEND_DAYS} 天")
    }
    if (unit == KeyBatchExtendUnit.Hours && num > KeyBatchEdit.MAX_EXTEND_HOURS.toDouble()) {
        return KeyBatchParseResult.Invalid("顺延小时数不能超过 ${KeyBatchEdit.MAX_EXTEND_HOURS} 小时")
    }
    val amount = num.toLong()
    val ms = amount * if (unit == KeyBatchExtendUnit.Days) KeyBatchEdit.MS_PER_DAY else KeyBatchEdit.MS_PER_HOUR
    return KeyBatchParseResult.Ok(KeyBatchExtendDuration(amount = amount, unit = unit, ms = ms))
}

/**
 * 上游 `parseMaxConcurrentDraft`：空白/`0` → `Ok(null)`（不限制）；非负整数 1..10000 → `Ok(n)`。
 */
fun parseKeyBatchMaxConcurrentDraft(raw: String): KeyBatchParseResult<Int?> {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return KeyBatchParseResult.Ok<Int?>(null)
    val num = jsNumber(trimmed)
    if (num == null || !num.isFinite() || kotlin.math.floor(num) != num || num < 0.0) {
        return KeyBatchParseResult.Invalid("最大并发必须是非负整数（0 或留空表示不限制）")
    }
    if (num == 0.0) return KeyBatchParseResult.Ok<Int?>(null)
    if (num > KeyScopeEntry.MAX_KEY_CONCURRENT.toDouble()) {
        return KeyBatchParseResult.Invalid("最大并发不能超过 10,000")
    }
    return KeyBatchParseResult.Ok<Int?>(num.toInt())
}

/**
 * 上游 `parseUsageDraft`：
 *  - `None` / `Keep` → `Ok(null)`（不限制；计划阶段 `Keep` 根本不会调用本函数）；
 *  - `Tokens`：各周期按单位（1 / 1e4 / 1e8）换算成 token 数并四舍五入，允许小数输入；
 *  - `Requests`：必须是正整数（`"1.5"` → 「…必须是正整数」）；
 *  - 非正/非法数字 → 「{周期上限}必须是大于 0 的数字」；
 *  - 超过 JS `Number.MAX_SAFE_INTEGER`（9,007,199,254,740,991）→ 「{周期上限}超出有效整数范围」；
 *  - 四项全空 → 「请至少填写一项周期或累计上限，或切换为「不限制」」。
 * 周期按 Daily → Weekly → Monthly → Total 顺序校验，首个错误即返回。
 */
fun parseKeyBatchUsageLimitDraft(draft: KeyBatchUsageDraft): KeyBatchParseResult<KeyUsageLimit?> {
    val metric = when (draft.mode) {
        KeyBatchUsageMode.None, KeyBatchUsageMode.Keep -> return KeyBatchParseResult.Ok<KeyUsageLimit?>(null)
        KeyBatchUsageMode.Tokens -> UsageLimitMetric.Tokens
        KeyBatchUsageMode.Requests -> UsageLimitMetric.Requests
    }
    var daily: Long? = null
    var weekly: Long? = null
    var monthly: Long? = null
    var total: Long? = null
    var anySet = false
    for (period in KeyBatchPeriod.entries) {
        val field = draft.field(period)
        val raw = field.amount.trim()
        if (raw.isEmpty()) continue
        val label = period.fullLabel
        val num = jsNumber(raw)
        if (num == null || !num.isFinite() || num <= 0.0) {
            return KeyBatchParseResult.Invalid("${label}必须是大于 0 的数字")
        }
        val mult = if (metric == UsageLimitMetric.Tokens) field.unit.multiplier.toDouble() else 1.0
        val product = num * mult
        // 上游 `Math.round`（ties → +∞，如 0.5 → 1、2.5 → 3）；不能用 kotlin.math.round（ties → 偶数）
        val roundedJava = java.lang.Math.round(product)
        if (metric == UsageLimitMetric.Requests && kotlin.math.floor(num) != num) {
            return KeyBatchParseResult.Invalid("${label}必须是正整数")
        }
        // 上游 `!Number.isSafeInteger(finalValue) || finalValue <= 0`：安全整数上限 2^53-1 = MAX_USAGE_LIMIT
        if (!product.isFinite() || roundedJava <= 0L || roundedJava > KeyUsageLimit.MAX_USAGE_LIMIT) {
            return KeyBatchParseResult.Invalid("${label}超出有效整数范围")
        }
        val value = roundedJava
        when (period) {
            KeyBatchPeriod.Daily -> daily = value
            KeyBatchPeriod.Weekly -> weekly = value
            KeyBatchPeriod.Monthly -> monthly = value
            KeyBatchPeriod.Total -> total = value
        }
        anySet = true
    }
    if (!anySet) {
        return KeyBatchParseResult.Invalid("请至少填写一项周期或累计上限，或切换为「不限制」")
    }
    return KeyBatchParseResult.Ok<KeyUsageLimit?>(
        KeyUsageLimit(metric = metric, daily = daily, weekly = weekly, monthly = monthly, total = total),
    )
}

// ───────────────────────── 名单维度 ─────────────────────────

/** 读取一把 Key 在某个维度上的当前名单（上游 `getEntryScope().list`）。 */
fun keyBatchEntryList(entry: KeyScopeEntry, dim: KeyBatchDimension): List<String> = when (dim) {
    KeyBatchDimension.Providers -> entry.allowedProviders
    KeyBatchDimension.Accounts -> entry.allowedAccounts
    KeyBatchDimension.RoutingGroups -> entry.allowedRoutingGroups
    KeyBatchDimension.Models -> entry.allowedModels
}

/** 读取一把 Key 在某个维度上的当前名单模式（上游 `getEntryScope().mode`）。 */
fun keyBatchEntryListMode(entry: KeyScopeEntry, dim: KeyBatchDimension): ListMode = when (dim) {
    KeyBatchDimension.Providers -> entry.listModes.providers
    KeyBatchDimension.Accounts -> entry.listModes.accounts
    KeyBatchDimension.RoutingGroups -> entry.listModes.routingGroups
    KeyBatchDimension.Models -> entry.listModes.models
}

/**
 * 上游 `computeScopeUpdateForKey`：按草稿计算单把 Key 在某维度上的名单更新结果。
 *
 *  - `Keep` → [KeyBatchScopeOutcome.Unchanged]；
 *  - `Overwrite` → 原样采用草稿名单与模式（名单为空也照写，即清空为不限制/纯黑名单模式）；
 *  - `Add` / `Remove` 需要至少一个值，否则 `Unchanged`；
 *  - 仅对「白名单且非空」的现有名单做增量；现有名单为空 → 跳过 `Unlimited`（增量无锚点），
 *    现有模式为 `Deny` → 跳过 `Deny`（增量只定义在 allow 语义上）；
 *  - `Add`：跳过已存在的值（含草稿内重复），只按草稿顺序追加新值，结果模式固定 `Allow`；
 *    没有新值 → 跳过 `NoChange`；
 *  - `Remove`：精确匹配过滤；没有移除任何值 → 跳过 `NoChange`；
 *    移除后会清空白名单 → 跳过 `WouldEmpty`（否则「空名单 = 不限制」会把限制放大成全放行）；
 *    否则结果模式固定 `Allow`。比较为区分大小写的精确匹配，不做 trim/小写归一。
 */
fun computeKeyBatchScopeUpdate(
    entry: KeyScopeEntry,
    dim: KeyBatchDimension,
    draft: KeyBatchScopeDraft,
): KeyBatchScopeOutcome {
    if (draft.op == KeyBatchScopeOp.Keep) return KeyBatchScopeOutcome.Unchanged
    if (draft.op == KeyBatchScopeOp.Overwrite) {
        return KeyBatchScopeOutcome.Apply(list = draft.values.toList(), listMode = draft.listMode)
    }
    if (draft.values.isEmpty()) return KeyBatchScopeOutcome.Unchanged

    val existing = keyBatchEntryList(entry, dim)
    val existingMode = keyBatchEntryListMode(entry, dim)
    if (existing.isEmpty()) return KeyBatchScopeOutcome.Skip(KeyBatchScopeSkipReason.Unlimited)
    if (existingMode == ListMode.Deny) return KeyBatchScopeOutcome.Skip(KeyBatchScopeSkipReason.Deny)

    if (draft.op == KeyBatchScopeOp.Add) {
        val seen = LinkedHashSet(existing)
        val toAdd = ArrayList<String>()
        for (item in draft.values) {
            if (seen.add(item)) toAdd.add(item)
        }
        if (toAdd.isEmpty()) return KeyBatchScopeOutcome.Skip(KeyBatchScopeSkipReason.NoChange)
        return KeyBatchScopeOutcome.Apply(list = existing + toAdd, listMode = ListMode.Allow)
    }

    // Remove
    val removeSet = draft.values.toSet()
    val nextList = existing.filter { it !in removeSet }
    if (nextList.size == existing.size) return KeyBatchScopeOutcome.Skip(KeyBatchScopeSkipReason.NoChange)
    if (nextList.isEmpty()) return KeyBatchScopeOutcome.Skip(KeyBatchScopeSkipReason.WouldEmpty)
    return KeyBatchScopeOutcome.Apply(list = nextList, listMode = ListMode.Allow)
}

/** 上游 `previewScopeDimension`：对目标 Key 集合试算一次名单操作的分流统计。 */
fun previewKeyBatchScope(
    targets: List<KeyScopeEntry>,
    dim: KeyBatchDimension,
    draft: KeyBatchScopeDraft,
): KeyBatchScopePreview {
    if (draft.op == KeyBatchScopeOp.Keep) return KeyBatchScopePreview()
    var applicable = 0
    var skippedUnlimited = 0
    var skippedDeny = 0
    var skippedWouldEmpty = 0
    var skippedNoChange = 0
    for (entry in targets) {
        when (val outcome = computeKeyBatchScopeUpdate(entry, dim, draft)) {
            is KeyBatchScopeOutcome.Apply -> applicable += 1
            is KeyBatchScopeOutcome.Skip -> when (outcome.reason) {
                KeyBatchScopeSkipReason.Unlimited -> skippedUnlimited += 1
                KeyBatchScopeSkipReason.Deny -> skippedDeny += 1
                KeyBatchScopeSkipReason.WouldEmpty -> skippedWouldEmpty += 1
                KeyBatchScopeSkipReason.NoChange -> skippedNoChange += 1
            }
            KeyBatchScopeOutcome.Unchanged -> Unit
        }
    }
    return KeyBatchScopePreview(
        applicable = applicable,
        skippedUnlimited = skippedUnlimited,
        skippedDeny = skippedDeny,
        skippedWouldEmpty = skippedWouldEmpty,
        skippedNoChange = skippedNoChange,
    )
}

// ───────────────────────── 到期时间 ─────────────────────────

/**
 * 上游 `computeExpiryUpdateForKey`：
 *  - `Keep` → `Unchanged`；
 *  - `Overwrite`：按 [parseKeyBatchDateTimeLocal] 解析；非法 → `Unchanged`；
 *    合法（含空白 = 永久）→ `Apply(expiresAt = 解析值, extendedFromNow = false)`；
 *  - `Extend`：`parsedExtendMs` 为空时现场解析草稿，非法 → `Unchanged`；
 *    Key 永久（`expiresAt == null` 或 `<= 0`）→ `SkipPermanent`；
 *    已过期（`expiresAt <= nowMs`）→ 从 `nowMs` 起算，`extendedFromNow = true`；
 *    未过期 → 在原到期时刻上叠加，`extendedFromNow = false`。
 */
fun computeKeyBatchExpiryUpdate(
    entry: KeyScopeEntry,
    draft: KeyBatchExpiryDraft,
    nowMs: Long,
    parsedExtendMs: Long? = null,
    zone: ZoneId = ZoneId.systemDefault(),
): KeyBatchExpiryOutcome {
    when (draft.op) {
        KeyBatchExpiryOp.Keep -> return KeyBatchExpiryOutcome.Unchanged
        KeyBatchExpiryOp.Overwrite -> {
            val parsed = parseKeyBatchDateTimeLocal(draft.overwriteInput, zone)
            return when (parsed) {
                is KeyBatchParseResult.Invalid -> KeyBatchExpiryOutcome.Unchanged
                is KeyBatchParseResult.Ok -> KeyBatchExpiryOutcome.Apply(expiresAt = parsed.value, extendedFromNow = false)
            }
        }
        KeyBatchExpiryOp.Extend -> {
            val deltaMs = parsedExtendMs ?: when (val parsed = parseKeyBatchExtendDuration(draft.extendAmount, draft.extendUnit)) {
                is KeyBatchParseResult.Invalid -> return KeyBatchExpiryOutcome.Unchanged
                is KeyBatchParseResult.Ok -> parsed.value.ms
            }
            val expiresAt = entry.expiresAt
            if (expiresAt == null || expiresAt <= 0L) return KeyBatchExpiryOutcome.SkipPermanent
            val expired = expiresAt <= nowMs
            val base = if (expired) nowMs else expiresAt
            return KeyBatchExpiryOutcome.Apply(expiresAt = base + deltaMs, extendedFromNow = expired)
        }
    }
}

/** 上游 `previewExpiry`：顺延输入非法时整体统计归零（不抛错）；`Overwrite` 合法时全部计入适用。 */
fun previewKeyBatchExpiry(
    targets: List<KeyScopeEntry>,
    draft: KeyBatchExpiryDraft,
    nowMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): KeyBatchExpiryPreview {
    if (draft.op == KeyBatchExpiryOp.Keep) return KeyBatchExpiryPreview()
    var parsedExtendMs: Long? = null
    if (draft.op == KeyBatchExpiryOp.Extend) {
        when (val parsed = parseKeyBatchExtendDuration(draft.extendAmount, draft.extendUnit)) {
            is KeyBatchParseResult.Invalid -> return KeyBatchExpiryPreview()
            is KeyBatchParseResult.Ok -> parsedExtendMs = parsed.value.ms
        }
    }
    var applicable = 0
    var skippedPermanent = 0
    var expiredFromNow = 0
    for (entry in targets) {
        when (val outcome = computeKeyBatchExpiryUpdate(entry, draft, nowMs, parsedExtendMs, zone)) {
            is KeyBatchExpiryOutcome.Apply -> {
                applicable += 1
                if (outcome.extendedFromNow) expiredFromNow += 1
            }
            KeyBatchExpiryOutcome.SkipPermanent -> skippedPermanent += 1
            KeyBatchExpiryOutcome.Unchanged -> Unit
        }
    }
    return KeyBatchExpiryPreview(
        applicable = applicable,
        skippedPermanent = skippedPermanent,
        expiredFromNow = expiredFromNow,
    )
}

// ───────────────────────── 整单计划 ─────────────────────────

/** 上游 `getActiveFields`：按「到期 → 提供商 → 账号 → 路由组 → 模型 → 并发 → 用量」顺序列出被修改的配置项。 */
fun activeKeyBatchFields(draft: KeyBatchDraft): List<KeyBatchField> {
    val out = ArrayList<KeyBatchField>()
    if (draft.expiry.op != KeyBatchExpiryOp.Keep) out.add(KeyBatchField.Expiry)
    for (dim in KeyBatchDimension.entries) {
        if (draft.scope(dim).op != KeyBatchScopeOp.Keep) out.add(fieldOf(dim))
    }
    if (draft.maxConcurrent.dirty) out.add(KeyBatchField.MaxConcurrent)
    if (draft.usageLimit.mode != KeyBatchUsageMode.Keep) out.add(KeyBatchField.UsageLimit)
    return out
}

private fun fieldOf(dim: KeyBatchDimension): KeyBatchField = when (dim) {
    KeyBatchDimension.Providers -> KeyBatchField.Providers
    KeyBatchDimension.Accounts -> KeyBatchField.Accounts
    KeyBatchDimension.RoutingGroups -> KeyBatchField.RoutingGroups
    KeyBatchDimension.Models -> KeyBatchField.Models
}

/**
 * 上游 `buildBatchExecutionPlan`：整单校验 → 逐 Key 生成补丁；全部校验失败都落在 [KeyBatchExecutionPlan.Rejected]。
 *
 * 校验顺序（与上游一致，首个失败即返回）：
 *  1. 没有任何被修改项 → 「请至少修改一项配置再保存」；
 *  2. 到期时间覆盖输入 / 顺延时长；
 *  3. 四个名单维度：`Add`/`Remove` 但未选值 → 「请先选择要追加/移除的{维度}」；
 *  4. 最大并发（`dirty` 时）；
 *  5. 用量限额（`mode != Keep` 时）。
 *
 * 逐 Key 生成：
 *  - 到期覆盖：所有 Key（含永久 Key）都写；到期顺延：仅 [KeyBatchExpiryOutcome.Apply] 的 Key 写 `expiresAt`；
 *  - 名单维度：仅 `Apply` 的 Key 写对应名单 + 模式；
 *  - 最大并发 / 用量限额：草稿启用时对每把 Key 无条件写入（`null` = 清除限制）；
 *  - 至少写入一个字段才产出 [KeyBatchOperation]，否则计入 `skippedKeysCount`；
 *  - 即使所有 Key 都被跳过，也是 `Ready(operations = [])`（上游 `ok: true`）。
 */
fun buildKeyBatchExecutionPlan(
    targets: List<KeyScopeEntry>,
    draft: KeyBatchDraft,
    nowMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): KeyBatchExecutionPlan {
    val activeFields = activeKeyBatchFields(draft)
    if (activeFields.isEmpty()) return KeyBatchExecutionPlan.Rejected("请至少修改一项配置再保存")

    var parsedExtendMs: Long? = null
    var overwriteExpiryValue: Long? = null
    when (draft.expiry.op) {
        KeyBatchExpiryOp.Keep -> Unit
        KeyBatchExpiryOp.Overwrite -> when (val parsed = parseKeyBatchDateTimeLocal(draft.expiry.overwriteInput, zone)) {
            is KeyBatchParseResult.Invalid -> return KeyBatchExecutionPlan.Rejected(parsed.error)
            is KeyBatchParseResult.Ok -> overwriteExpiryValue = parsed.value
        }
        KeyBatchExpiryOp.Extend -> when (val parsed = parseKeyBatchExtendDuration(draft.expiry.extendAmount, draft.expiry.extendUnit)) {
            is KeyBatchParseResult.Invalid -> return KeyBatchExecutionPlan.Rejected(parsed.error)
            is KeyBatchParseResult.Ok -> parsedExtendMs = parsed.value.ms
        }
    }

    for (dim in KeyBatchDimension.entries) {
        val sd = draft.scope(dim)
        if ((sd.op == KeyBatchScopeOp.Add || sd.op == KeyBatchScopeOp.Remove) && sd.values.isEmpty()) {
            val verb = if (sd.op == KeyBatchScopeOp.Add) "追加" else "移除"
            return KeyBatchExecutionPlan.Rejected("请先选择要${verb}的${dim.label}")
        }
    }

    var parsedMaxConcurrent: Int? = null
    if (draft.maxConcurrent.dirty) {
        when (val parsed = parseKeyBatchMaxConcurrentDraft(draft.maxConcurrent.input)) {
            is KeyBatchParseResult.Invalid -> return KeyBatchExecutionPlan.Rejected(parsed.error)
            is KeyBatchParseResult.Ok -> parsedMaxConcurrent = parsed.value
        }
    }

    var parsedUsage: KeyUsageLimit? = null
    if (draft.usageLimit.mode != KeyBatchUsageMode.Keep) {
        when (val parsed = parseKeyBatchUsageLimitDraft(draft.usageLimit)) {
            is KeyBatchParseResult.Invalid -> return KeyBatchExecutionPlan.Rejected(parsed.error)
            is KeyBatchParseResult.Ok -> parsedUsage = parsed.value
        }
    }

    val operations = ArrayList<KeyBatchOperation>()
    var skippedKeysCount = 0
    for (entry in targets) {
        var patch = KeyBatchPatch()
        var hasAny = false

        when (draft.expiry.op) {
            KeyBatchExpiryOp.Overwrite -> {
                patch = patch.copy(expiresAt = KeyBatchPatchValue.Assigned<Long?>(overwriteExpiryValue))
                hasAny = true
            }
            KeyBatchExpiryOp.Extend -> {
                val outcome = computeKeyBatchExpiryUpdate(entry, draft.expiry, nowMs, parsedExtendMs, zone)
                if (outcome is KeyBatchExpiryOutcome.Apply) {
                    patch = patch.copy(expiresAt = KeyBatchPatchValue.Assigned<Long?>(outcome.expiresAt))
                    hasAny = true
                }
            }
            KeyBatchExpiryOp.Keep -> Unit
        }

        for (dim in KeyBatchDimension.entries) {
            val sd = draft.scope(dim)
            if (sd.op == KeyBatchScopeOp.Keep) continue
            val outcome = computeKeyBatchScopeUpdate(entry, dim, sd)
            if (outcome is KeyBatchScopeOutcome.Apply) {
                val listValue = KeyBatchPatchValue.Assigned(outcome.list)
                val modeValue = KeyBatchPatchValue.Assigned(outcome.listMode)
                patch = when (dim) {
                    KeyBatchDimension.Providers -> patch.copy(allowedProviders = listValue, providerListMode = modeValue)
                    KeyBatchDimension.Accounts -> patch.copy(allowedAccounts = listValue, accountListMode = modeValue)
                    KeyBatchDimension.RoutingGroups -> patch.copy(allowedRoutingGroups = listValue, routingGroupListMode = modeValue)
                    KeyBatchDimension.Models -> patch.copy(allowedModels = listValue, modelListMode = modeValue)
                }
                hasAny = true
            }
        }

        if (draft.maxConcurrent.dirty) {
            patch = patch.copy(maxConcurrent = KeyBatchPatchValue.Assigned<Int?>(parsedMaxConcurrent))
            hasAny = true
        }

        if (draft.usageLimit.mode != KeyBatchUsageMode.Keep) {
            patch = patch.copy(usageLimit = KeyBatchPatchValue.Assigned<KeyUsageLimit?>(parsedUsage))
            hasAny = true
        }

        if (hasAny) operations.add(KeyBatchOperation(entry = entry, patch = patch)) else skippedKeysCount += 1
    }

    return KeyBatchExecutionPlan.Ready(
        activeFields = activeFields,
        operations = operations,
        skippedKeysCount = skippedKeysCount,
    )
}

// ───────────────────────── 删除 / 停用保护 ─────────────────────────

/**
 * 上游 `api/keys_api.rs::guard_last_active_key`（v3.7.6）的纯策略移植：
 * 面板管理员已注册（[panelAuthEnabled]）时，不允许删除或停用最后一把启用的网关 Key。
 *
 * 返回 `null` 表示放行；返回文案表示应拒绝。判定顺序与上游一致：
 * 面板未启用 → 放行；目标不存在 → 放行（由调用方报 404）；目标本来就停用 → 放行；启用 Key 多于一把 → 放行；
 * 否则拒绝，文案为「面板管理员已注册，至少要保留一把启用的网关 Key（桌面端管理界面靠它访问）：请先创建新的 Key，再{action}这一把」。
 *
 * @param action 上游写「停用」或「删除」。
 */
fun keyBatchGuardLastActiveKey(
    entries: List<KeyScopeEntry>,
    targetId: String,
    action: String,
    panelAuthEnabled: Boolean,
): String? {
    if (!panelAuthEnabled) return null
    val target = entries.firstOrNull { it.id == targetId } ?: return null
    if (!target.enabled) return null
    if (entries.count { it.enabled } > 1) return null
    return "面板管理员已注册，至少要保留一把启用的网关 Key（桌面端管理界面靠它访问）：请先创建新的 Key，再${action}这一把"
}
