package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.ZoneOffset

/**
 * 定时计划里的「限时活动（campaigns）」纯规则层。
 *
 * 移植自上游 v3.7.6 `server/core/billing/checkin/campaign.rs` 的纯子集：
 * `effective_status` / `amount_text_of` / `campaign_title_of` / `inspect_preview` /
 * `append_risk_note` / `summarize_no_claimable` / `summarize_claim_outcomes`，以及
 * `run_for_account` 里不碰 I/O 的「结果行 → CampaignOutcome」映射、账号显示名与结果行构造。
 *
 * ── 边界（与相邻纯模块不重叠）────────────────────────────────
 * - 计划目标键（`campaign:<provider>`、`plan_entry_key`、`resolve_schedule_targets`、
 *   `run_schedule_targets` 的调度/记账/通知编排）归 `CheckinSchedules.kt`；本文件不解析目标键。
 * - 批量叫停/预算/进度、`failure_of` / `checked_in_today` 归 `CheckinBatchControl.kt`。
 * - 本文件不发起网络请求、不读写数据库、不依赖 Android / 插件宿主 / 系统时钟；所有「现在」
 *   都由调用方传入 `nowMillis`。
 *
 * ── 上游语义逐条保留 ────────────────────────────────────────
 * - 只有 `claim.status` 里活动窗口内且 `status == "claimable"` 的活动会被领取；`claimed` /
 *   `confirming` 永远原样保留，不被窗口改写；`endsAt <= now` 即失效（`endsAt == now` 已结束），
 *   `startsAt == now` 视为已开始；`startsAt` / `endsAt` 只认正整数毫秒，0、负数、字符串、浮点忽略。
 * - 同一个 `campaignId` 只取第一次出现的 `claimable`（标题与额度也取第一次）。
 * - 「今日稍后开始」的 `retryAt` 只对 `rawStatus` 为 `claimable` / `inactive`、`startsAt > now`
 *   且其**北京自然日**等于 `now` 的北京自然日的活动计算，并取最早的一个，加 60_000 ms（饱和）。
 * - 摘要优先级：失败 > confirming > claimed > already（且无 inactive/ineligible）> ineligible
 *   （且无 inactive）> inactive；存在任一失败时即使另有已领取 / 待确认也判 failed。
 * - 「中性未领取」不落签到时间、不计失败；但本层只产出摘要，重试与否由调用方按 `retryAt` 决定。
 *
 * ── 有意的 Kotlin 适配（行为等价或更安全）─────────────────────
 * - `serde_json::Value` → `JsonElement` / `JsonObject`；只接受严格的 JSON 类型（字符串不冒充数字 /
 *   布尔，浮点不冒充 i64），与 serde_json 的 `as_i64` / `as_str` / `as_bool` 口径一致。
 * - `Result<PreviewInspection, String>` → `Result<PreviewInspection>`，失败为
 *   `IllegalArgumentException(CAMPAIGN_PREVIEW_INVALID_MESSAGE)`。
 * - 上游 `beijing::date_key_of_ms(now_ms).unwrap_or_else(beijing::today_key)` 在非法时间戳时
 *   会偷看系统时钟；这里改为显式 `fallbackNowMillis`（默认等于 `nowMillis`），保持纯函数与
 *   确定性。合法时间戳（chrono 可表示范围）下两者完全一致。
 * - 金额数字的浮点显示：整数值按 Rust `{:.0}` 输出精确整数（含大数），非整数按 Rust `f64`
 *   最短往返十进制（不用科学计数法）输出；对超过 2^53 的浮点 / 极端次正规数，Java 与 Rust
 *   的最短表示在极少数末位可能不同，正常活动额度不会触达。
 * - 摘要仍是不可变数据类，并可通过 [CampaignClaimSummary.toJson] 还原上游 `json!` 的键集合与值。
 */

/** `claim.status` 预览缺少有效的 `campaigns` 数组时的错误文案（上游 `inspect_preview`）。 */
const val CAMPAIGN_PREVIEW_INVALID_MESSAGE: String = "插件未返回有效的限时活动数据"

/** 插件宿主尚未就绪时的通用错误文案（上游 `run_for_account`）。 */
const val CAMPAIGN_ADAPTER_NOT_READY_MESSAGE: String = "提供商插件尚未就绪"

/** 同一账号逐项领取之间上游会等待 300ms（`run_for_account` 的节奏，纯层只给常量）。 */
const val CAMPAIGN_CLAIM_INTERVAL_MS: Long = 300L

/** 「今日稍后开始」的 `retryAt` 偏移：`starts_at.saturating_add(60_000)`。 */
const val CAMPAIGN_RETRY_DELAY_MS: Long = 60_000L

/** 上游 `campaign.status` 的已知取值；未知值会保留在 [campaignEffectiveStatus] 的返回值里。 */
object CampaignStatus {
    const val CLAIMABLE: String = "claimable"
    const val CLAIMED: String = "claimed"
    const val CONFIRMING: String = "confirming"
    const val INELIGIBLE: String = "ineligible"
    const val INACTIVE: String = "inactive"
}

/** 单条领取结果 / 摘要的 `outcome` 取值（插件返回的未知值原样保留，摘要里按失败归类）。 */
object CampaignOutcomeKind {
    const val CLAIMED: String = "claimed"
    const val ALREADY_CLAIMED: String = "already_claimed"
    const val CONFIRMING: String = "confirming"
    const val INACTIVE: String = "inactive"
    const val INELIGIBLE: String = "ineligible"
    const val FAILED: String = "failed"
    const val DONE: String = "done"
}

/** 插件 `claim.status` 预览里一项当前可领取的活动；`amountText` 形如 `+100 Credits`，缺失时为空串。 */
data class ClaimableCampaign(
    val id: String,
    val title: String,
    val amountText: String,
)

/** `inspect_preview` 的计数读数；字段顺序与上游 `PreviewInspection` 一致。 */
data class PreviewInspection(
    val claimable: List<ClaimableCampaign> = emptyList(),
    val claimedCount: Int = 0,
    val confirmingCount: Int = 0,
    val ineligibleCount: Int = 0,
    val inactiveCount: Int = 0,
    val nextStartToday: Long? = null,
    val riskNote: String? = null,
)

/** 一单领取的结果：标签（标题 + 额度）、outcome、可选错误文案。 */
data class CampaignOutcome(
    val label: String,
    val outcome: String,
    val error: String? = null,
)

/**
 * 限时活动摘要，对应上游 `summarize_no_claimable` / `summarize_claim_outcomes` 返回的 JSON：
 * `{success, alreadyCompleted, outcome, msg}`，仅有今日稍后开始的待领活动时多一个 `retryAt`。
 */
data class CampaignClaimSummary(
    val success: Boolean,
    val alreadyCompleted: Boolean,
    val outcome: String,
    val msg: String,
    val retryAt: Long? = null,
) {
    /** 还原上游 `json!` 的形状；`retryAt` 只在非空时出现。 */
    fun toJson(): JsonObject = buildJsonObject {
        put("success", success)
        put("alreadyCompleted", alreadyCompleted)
        put("outcome", outcome)
        put("msg", msg)
        if (retryAt != null) put("retryAt", retryAt)
    }
}

/** 账号在限时活动结果行里显示的三元组：`(id, name, display)`（上游 `account_display`）。 */
data class CampaignAccountDisplay(
    val id: String,
    val name: JsonElement,
    val display: String,
)

// ── 活动字段解析 ──────────────────────────────────────────────

/**
 * 活动在 `nowMillis` 时刻的「有效状态」。
 *
 * - `claimed` / `confirming` 直接返回，不受 `startsAt` / `endsAt` 影响；
 * - 其余状态若 `startsAt > now` 或 `endsAt <= now`（仅看正数毫秒）一律视为 `inactive`；
 * - 否则原样返回 `status`（未知字符串保留；缺失 / 非字符串按 `inactive`）。
 */
fun campaignEffectiveStatus(campaign: JsonElement?, nowMillis: Long): String {
    val raw = campaign.checkinCampaignField("status").checkinCampaignStringOrNull() ?: CampaignStatus.INACTIVE
    if (raw == CampaignStatus.CLAIMED || raw == CampaignStatus.CONFIRMING) return raw
    val startsAt = campaign.checkinCampaignField("startsAt").checkinCampaignLongOrNull()?.takeIf { it > 0L }
    val endsAt = campaign.checkinCampaignField("endsAt").checkinCampaignLongOrNull()?.takeIf { it > 0L }
    if ((startsAt != null && startsAt > nowMillis) || (endsAt != null && endsAt <= nowMillis)) {
        return CampaignStatus.INACTIVE
    }
    return raw
}

/**
 * 活动额度文案：`+{amount} {unit}`。
 *
 * - 整数（i64 / u64 范围内）按十进制输出；浮点整数值输出为整数（`100.0` → `100`），
 *   非整数按最短十进制输出（`1.5` → `1.5`，`1e-7` → `0.0000001`）；非有限值忽略；
 * - `amount` 缺失或不是数字时返回空串（摘要里只用标题）；
 * - `unit` 去首尾空白后非空才用，否则默认 `Credits`。
 */
fun campaignAmountText(campaign: JsonElement?): String {
    val amount = checkinCampaignAmountValueOf(campaign.checkinCampaignField("amount")) ?: return ""
    val unit = checkinCampaignNonEmptyString(campaign.checkinCampaignField("unit")) ?: "Credits"
    return "+$amount $unit"
}

/**
 * 活动标题：`title` → `titleEn` → `id`，三者都取「字符串且去空白后非空」的第一个（取去空白后的值）。
 */
fun campaignTitle(campaign: JsonElement?, id: String): String =
    checkinCampaignNonEmptyString(campaign.checkinCampaignField("title"))
        ?: checkinCampaignNonEmptyString(campaign.checkinCampaignField("titleEn"))
        ?: id

// ── 预览检查 ──────────────────────────────────────────────────

/**
 * 检查 `claim.status` 预览，统计可领 / 已领 / 待确认 / 不符合 / 未开放，并找出今天稍后开始的最早活动。
 *
 * 失败（`campaigns` 缺失或不是数组）返回 [Result.failure]，消息为
 * [CAMPAIGN_PREVIEW_INVALID_MESSAGE]；其余情况（含数组里的非对象元素）都按活动条目逐项计数。
 *
 * `today` 取 `nowMillis` 的北京自然日（固定 UTC+8）；`nowMillis` 超出 chrono 可表示范围时，
 * 用 [fallbackNowMillis] 的自然日兜底（默认即 `nowMillis`，两者都非法则不做「今日稍后」判断）。
 */
fun inspectCampaignPreview(
    preview: JsonElement,
    nowMillis: Long,
    fallbackNowMillis: Long = nowMillis,
): Result<PreviewInspection> {
    val previewObject = preview as? JsonObject
    val campaigns = previewObject?.get("campaigns") as? JsonArray
        ?: return Result.failure(IllegalArgumentException(CAMPAIGN_PREVIEW_INVALID_MESSAGE))

    val today = checkinCampaignBeijingDateKeyOfMs(nowMillis) ?: checkinCampaignBeijingDateKeyOfMs(fallbackNowMillis)
    val claimable = ArrayList<ClaimableCampaign>()
    val seenClaimable = HashSet<String>()
    var claimedCount = 0
    var confirmingCount = 0
    var ineligibleCount = 0
    var inactiveCount = 0
    var nextStartToday: Long? = null

    for (campaign in campaigns) {
        val status = campaignEffectiveStatus(campaign, nowMillis)
        when (status) {
            CampaignStatus.CLAIMABLE -> {
                val id = checkinCampaignNonEmptyString(campaign.checkinCampaignField("campaignId")) ?: continue
                if (seenClaimable.add(id)) {
                    claimable.add(
                        ClaimableCampaign(
                            id = id,
                            title = campaignTitle(campaign, id),
                            amountText = campaignAmountText(campaign),
                        ),
                    )
                }
            }

            CampaignStatus.CLAIMED -> claimedCount += 1
            CampaignStatus.CONFIRMING -> confirmingCount += 1
            CampaignStatus.INELIGIBLE -> ineligibleCount += 1

            else -> {
                inactiveCount += 1
                val rawStatus = campaign.checkinCampaignField("status").checkinCampaignStringOrNull() ?: CampaignStatus.INACTIVE
                if (rawStatus == CampaignStatus.CLAIMABLE || rawStatus == CampaignStatus.INACTIVE) {
                    val startsAt = campaign.checkinCampaignField("startsAt").checkinCampaignLongOrNull()?.takeIf { it > nowMillis }
                    if (startsAt != null && today != null && checkinCampaignBeijingDateKeyOfMs(startsAt) == today) {
                        nextStartToday = nextStartToday?.let { minOf(it, startsAt) } ?: startsAt
                    }
                }
            }
        }
    }

    return Result.success(
        PreviewInspection(
            claimable = claimable,
            claimedCount = claimedCount,
            confirmingCount = confirmingCount,
            ineligibleCount = ineligibleCount,
            inactiveCount = inactiveCount,
            nextStartToday = nextStartToday,
            riskNote = checkinCampaignNonEmptyString(previewObject["riskNote"]),
        ),
    )
}

/** 在文案末尾追加设备校验提示；`riskNote` 为 null 或空串时原样返回（上游 `append_risk_note`）。 */
fun appendCampaignRiskNote(base: String, riskNote: String?): String =
    if (!riskNote.isNullOrEmpty()) "$base（设备校验未就绪：$riskNote）" else base

/**
 * 没有任何可领活动时的摘要（上游 `summarize_no_claimable`）。优先级：
 * 待确认 > 已领取 > 不符合（且无未开放）> 未开放（可带 `retryAt` 与风险提示）。
 */
fun summarizeNoClaimable(inspection: PreviewInspection): CampaignClaimSummary {
    if (inspection.confirmingCount > 0) {
        return CampaignClaimSummary(
            success = false,
            alreadyCompleted = false,
            outcome = CampaignOutcomeKind.INACTIVE,
            msg = "限时活动：存在 ${inspection.confirmingCount} 项领取结果待确认的活动，请稍后查询",
        )
    }
    if (inspection.claimedCount > 0) {
        return CampaignClaimSummary(
            success = false,
            alreadyCompleted = true,
            outcome = CampaignOutcomeKind.DONE,
            msg = "限时活动：当前 ${inspection.claimedCount} 项活动已领取",
        )
    }
    if (inspection.ineligibleCount > 0 && inspection.inactiveCount == 0) {
        return CampaignClaimSummary(
            success = false,
            alreadyCompleted = false,
            outcome = CampaignOutcomeKind.INELIGIBLE,
            msg = appendCampaignRiskNote(
                "限时活动：当前账号暂不符合活动领取条件",
                inspection.riskNote,
            ),
        )
    }
    return CampaignClaimSummary(
        success = false,
        alreadyCompleted = false,
        outcome = CampaignOutcomeKind.INACTIVE,
        msg = appendCampaignRiskNote(
            "限时活动：当前没有可领取的限时活动",
            inspection.riskNote,
        ),
        retryAt = inspection.nextStartToday?.let { checkinCampaignSaturatingAdd(it, CAMPAIGN_RETRY_DELAY_MS) },
    )
}

/**
 * 汇总逐项领取结果（上游 `summarize_claim_outcomes`）。优先级：
 *
 * 1. 存在失败（outcome 不是已知五种即失败）→ `failed`；文案里只列前 3 个失败详情（标签：原因），
 *    有已领取时带上已领取数量；
 * 2. 存在 `confirming` → `inactive`，文案区分是否同时有已领取；
 * 3. 存在 `claimed` → 成功，列前 3 个名称，并汇总未开放 / 暂不可领数量；
 * 4. 只有 `already_claimed`（且无 inactive / ineligible）→ `done` 且 `alreadyCompleted = true`；
 * 5. 只有 `ineligible`（且无 inactive）→ `ineligible`；
 * 6. 其余 → `inactive`。
 *
 * 失败详情里的错误文案先去空白，空白按「没有原因」只列标签；失败标签用全角 `：`，多个失败用 `；`，
 * 已领取名称用 `、` 连接。
 */
fun summarizeClaimOutcomes(outcomes: List<CampaignOutcome>): CampaignClaimSummary {
    val claimedLabels = ArrayList<String>()
    var alreadyCount = 0
    var confirmingCount = 0
    var inactiveCount = 0
    var ineligibleCount = 0
    val failedLabels = ArrayList<String>()

    for (item in outcomes) {
        when (item.outcome) {
            CampaignOutcomeKind.CLAIMED -> claimedLabels.add(item.label)
            CampaignOutcomeKind.ALREADY_CLAIMED -> alreadyCount += 1
            CampaignOutcomeKind.CONFIRMING -> confirmingCount += 1
            CampaignOutcomeKind.INACTIVE -> inactiveCount += 1
            CampaignOutcomeKind.INELIGIBLE -> ineligibleCount += 1
            else -> {
                val reason = item.error?.trim()?.takeIf { it.isNotEmpty() }
                failedLabels.add(if (reason != null) "${item.label}：$reason" else item.label)
            }
        }
    }

    if (failedLabels.isNotEmpty()) {
        val preview = failedLabels.take(3).joinToString("；")
        val msg = if (claimedLabels.isNotEmpty()) {
            "限时活动：已领取 ${claimedLabels.size} 项，${failedLabels.size} 项失败（$preview）"
        } else {
            "限时活动：领取失败（$preview）"
        }
        return CampaignClaimSummary(
            success = false,
            alreadyCompleted = false,
            outcome = CampaignOutcomeKind.FAILED,
            msg = msg,
        )
    }

    if (confirmingCount > 0) {
        val msg = if (claimedLabels.isNotEmpty()) {
            "限时活动：已领取 ${claimedLabels.size} 项，另有 $confirmingCount 项领取结果待确认，请稍后查询"
        } else {
            "限时活动：$confirmingCount 项领取结果待确认，请稍后查询"
        }
        return CampaignClaimSummary(
            success = false,
            alreadyCompleted = false,
            outcome = CampaignOutcomeKind.INACTIVE,
            msg = msg,
        )
    }

    if (claimedLabels.isNotEmpty()) {
        val names = claimedLabels.take(3).joinToString("、")
        val skipped = inactiveCount + ineligibleCount
        val suffix = if (skipped > 0) "，另有 $skipped 项未开放或暂不可领" else ""
        return CampaignClaimSummary(
            success = true,
            alreadyCompleted = false,
            outcome = CampaignOutcomeKind.CLAIMED,
            msg = "限时活动：成功领取 ${claimedLabels.size} 项（$names）$suffix",
        )
    }

    if (alreadyCount > 0 && inactiveCount == 0 && ineligibleCount == 0) {
        return CampaignClaimSummary(
            success = false,
            alreadyCompleted = true,
            outcome = CampaignOutcomeKind.DONE,
            msg = "限时活动：$alreadyCount 项活动已领取，无需重复领取",
        )
    }

    if (ineligibleCount > 0 && inactiveCount == 0) {
        return CampaignClaimSummary(
            success = false,
            alreadyCompleted = false,
            outcome = CampaignOutcomeKind.INELIGIBLE,
            msg = "限时活动：当前账号暂不符合活动领取条件",
        )
    }

    return CampaignClaimSummary(
        success = false,
        alreadyCompleted = false,
        outcome = CampaignOutcomeKind.INACTIVE,
        msg = "限时活动：活动未开放或已结束",
    )
}

// ── 领取结果映射（run_for_account 的纯部分）────────────────────

/** 领取项标签：`"{title} {amountText}"`，额度为空时只用标题（上游 `run_for_account` 内联）。 */
fun campaignClaimLabel(title: String, amountText: String): String =
    if (amountText.isEmpty()) title else "$title $amountText"

/** 一项可领活动的领取标签。 */
fun claimLabelOf(campaign: ClaimableCampaign): String =
    campaignClaimLabel(campaign.title, campaign.amountText)

/**
 * 把插件 `claim` 返回值映射为 [CampaignOutcome]：
 * - `outcome` 非字符串 / 缺失 → `failed`（未知字符串原样保留，摘要按失败处理）；
 * - 错误文案取 `message`，为空或缺失时回退 `error`（两者都去空白且要求非空）；
 * - 标签由 [claimLabelOf] 计算。
 */
fun outcomeFromClaimResult(campaign: ClaimableCampaign, result: JsonElement?): CampaignOutcome {
    val outcome = result.checkinCampaignField("outcome").checkinCampaignStringOrNull() ?: CampaignOutcomeKind.FAILED
    val error = checkinCampaignNonEmptyString(result.checkinCampaignField("message")) ?: checkinCampaignNonEmptyString(result.checkinCampaignField("error"))
    return CampaignOutcome(label = claimLabelOf(campaign), outcome = outcome, error = error)
}

/**
 * 领取请求抛错时的结果映射：只有明确的 4xx（`400..499`）才记 `failed`，其余（含 5xx、超时、
 * 状态码 0 等）一律记 `confirming`，避免请求异常无法证明上游未落账时重复提交。
 * `error` 保存原始 `message`（上游 `run_for_account` 的 `Err` 分支）。
 */
fun outcomeFromClaimError(campaign: ClaimableCampaign, statusCode: Int, message: String): CampaignOutcome {
    val outcome = if (statusCode in 400..499) CampaignOutcomeKind.FAILED else CampaignOutcomeKind.CONFIRMING
    return CampaignOutcome(label = claimLabelOf(campaign), outcome = outcome, error = message)
}

// ── 账号显示名与结果行 ────────────────────────────────────────

/**
 * 取账号的 `(id, name, display)`：
 * - `id` 只认字符串，否则空串；
 * - `name` 优先 `displayName`（必须是**非空字符串**，不裁剪），否则原样克隆 `name`，都缺失时为 `null`；
 * - `display` 是 `name` 为字符串时的值，否则回退 `id`。
 */
fun campaignAccountDisplay(account: JsonElement?): CampaignAccountDisplay {
    val id = account.checkinCampaignField("id").checkinCampaignStringOrNull() ?: ""
    val displayName = account.checkinCampaignField("displayName")
    val name: JsonElement = if (displayName is JsonPrimitive && displayName.isString && displayName.content.isNotEmpty()) {
        displayName
    } else {
        account.checkinCampaignField("name") ?: JsonNull
    }
    val display = (name as? JsonPrimitive)?.takeIf { it.isString }?.content ?: id
    return CampaignAccountDisplay(id = id, name = name, display = display)
}

/** 限时活动失败行：`{id, name, claim: null, error}`（上游 `run_for_account` 的错误分支）。 */
fun campaignErrorRow(account: CampaignAccountDisplay, error: String): JsonObject = buildJsonObject {
    put("id", account.id)
    put("name", account.name)
    put("claim", JsonNull)
    put("error", error)
}

/** 限时活动结果行：`{id, name, claim: {...}, error: null}`（上游 `run_for_account` 的正常分支）。 */
fun campaignClaimRow(account: CampaignAccountDisplay, claim: CampaignClaimSummary): JsonObject = buildJsonObject {
    put("id", account.id)
    put("name", account.name)
    put("claim", claim.toJson())
    put("error", JsonNull)
}

/** 提供商未申报限时活动能力 / 插件未就绪时的行级错误文案（上游 `run_for_account` 首段）。 */
fun campaignUnsupportedMessage(providerLabel: String): String =
    "$providerLabel 未提供限时活动领取能力或插件未就绪"

/** 预览查询失败时的行级错误文案（上游 `run_for_account` 的 `claim_status` 失败分支）。 */
fun campaignQueryFailureMessage(message: String): String = "限时活动查询失败：$message"

// ── 内部工具 ──────────────────────────────────────────────────

private const val CHECKIN_CAMPAIGN_MS_PER_SECOND: Long = 1_000L

/**
 * chrono `DateTime::from_timestamp_millis` 的可表示范围（毫秒）：
 * `MIN_TIMESTAMP = -8_334_601_228_800` 秒、`MAX_TIMESTAMP = 8_210_266_876_799` 秒。
 * 超出范围的时间戳在上游 `beijing::date_key_of_ms` 返回 `None`；这里同样返回 `null`。
 */
private const val CHECKIN_CAMPAIGN_CHRONO_MIN_MS: Long = -8_334_601_228_800L * CHECKIN_CAMPAIGN_MS_PER_SECOND
private const val CHECKIN_CAMPAIGN_CHRONO_MAX_MS: Long = 8_210_266_876_799L * CHECKIN_CAMPAIGN_MS_PER_SECOND + 999L

private val CHECKIN_CAMPAIGN_BEIJING_OFFSET: ZoneOffset = ZoneOffset.ofHours(8)

/** 毫秒时间戳落在北京时间哪一天（`YYYY-MM-DD`）；chrono 不可表示的极端值给 `null`。 */
private fun checkinCampaignBeijingDateKeyOfMs(ms: Long): String? {
    if (ms < CHECKIN_CAMPAIGN_CHRONO_MIN_MS || ms > CHECKIN_CAMPAIGN_CHRONO_MAX_MS) return null
    return Instant.ofEpochMilli(ms).atOffset(CHECKIN_CAMPAIGN_BEIJING_OFFSET).toLocalDate().toString()
}

private fun JsonElement?.checkinCampaignField(key: String): JsonElement? = (this as? JsonObject)?.get(key)

private fun JsonElement?.checkinCampaignStringOrNull(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonElement?.checkinCampaignLongOrNull(): Long? =
    (this as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toLongOrNull()

private fun checkinCampaignNonEmptyString(value: JsonElement?): String? =
    value.checkinCampaignStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }

private fun checkinCampaignSaturatingAdd(value: Long, delta: Long): Long =
    if (delta > 0L && value > Long.MAX_VALUE - delta) Long.MAX_VALUE else value + delta

private val CHECKIN_CAMPAIGN_INTEGER_LITERAL: Regex = Regex("^-?[0-9]+$")

/**
 * 金额数字 → 文本，对应上游的 `as_i64 → as_u64 → as_f64` 链。
 * - 纯整数字面量先按 i64、再按 u64 输出（与 serde_json 的 Number 存储一致）；
 * - 其余（含小数 / 指数写法）按 f64 处理，非有限值返回 null。
 */
private fun checkinCampaignAmountValueOf(value: JsonElement?): String? {
    val primitive = value as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    val raw = primitive.content
    if (CHECKIN_CAMPAIGN_INTEGER_LITERAL.matches(raw)) {
        raw.toLongOrNull()?.let { return it.toString() }
        raw.toULongOrNull()?.let { return it.toString() }
        return null
    }
    val number = raw.toDoubleOrNull() ?: return null
    if (!number.isFinite()) return null
    return checkinCampaignFormatRustFloat(number)
}

/**
 * 近似 Rust 的浮点显示：
 * - 整数值（`fract() == 0.0`）对应 `format!("{n:.0}")`，输出二进制浮点精确整数（`-0.0` → `-0`）；
 * - 非整数对应 `f64::to_string()`：最短往返十进制、不使用科学计数法。
 */
private fun checkinCampaignFormatRustFloat(number: Double): String {
    val negativeZero = number == 0.0 && 1.0 / number < 0.0
    if (number % 1.0 == 0.0) {
        if (negativeZero) return "-0"
        return BigDecimal(number).setScale(0, RoundingMode.HALF_EVEN).toPlainString()
    }
    return BigDecimal.valueOf(number).stripTrailingZeros().toPlainString()
}
