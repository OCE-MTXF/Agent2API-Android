package com.agent2api.service.checkin

import com.agent2api.core.ClaimedRecord
import com.agent2api.core.VOUCHER_KV_CLAIMED_MAP
import com.agent2api.core.VoucherCampaign
import com.agent2api.core.encodeVoucherClaimedMap
import com.agent2api.core.mergeClaimVoucher
import com.agent2api.core.parseClaimedRecord
import com.agent2api.core.parseVoucherClaimedMap
import com.agent2api.core.upsertClaimedRecord
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.ZoneOffset

/**
 * 签到批量的「收益」侧纯逻辑（`com.agent2api.service.checkin.runtime.CheckinBatchRuntime` 只负责
 * 调度 / 预算 / 叫停 / 台账，不发券、不算连续天数）：
 *
 * - [nextCheckinStreak]：连续签到天数，按北京时间自然日（与 `checkedInToday` 同口径）：
 *   同日重复不增长，昨天签过 +1，断签（≥2 天前 / 从未签 / 非法日期串）重置为 1；
 * - [checkinCompletedForBenefit]：这一行是否代表「今天确实签上了」——与运行时 `succeeded`
 *   计数同口径（claim `success` / `alreadyCompleted` 或 `outcome` 为 `claimed` / `done`，
 *   且行级与 claim 级 `error` 均为空）。只有这种行才发券 / 记连续天数；中性未领取
 *   （活动未下发）与失败行都不发；
 * - [CheckinVoucherBenefits.grantFor]：把一个「今天签上了」的账号交给 [VoucherIssuer] 去官网
 *   领券，用 `Vouchers.kt` 的纯合并逻辑写回 KV `voucherClaimedMap`：重复领取保留首次
 *   `claimedAt`，被拒 / 已领光 / 已过期（`claimed` 不为 true）不落库，code 为空也不落库；
 *   发券异常 / 被拒绝不影响账号行本身的成败（返回 [VoucherOutcome.Rejected]）。
 *
 * 不碰网络、不碰 Room、不碰 Android API：发券与 KV 都是接口，生产由 service 层装配。
 */

/** 发券结果。 */
sealed interface VoucherOutcome {
    /** 领到了并已写回 KV；[firstClaim] 为 true 表示这张券是首次落库（`claimedAt` 为新时间）。 */
    data class Granted(val record: ClaimedRecord, val firstClaim: Boolean) : VoucherOutcome

    /** 没领到：不落库、不算账号失败；[reason] 是 [VOUCHER_REJECT_*] 之一。 */
    data class Rejected(val campaignId: String, val reason: String) : VoucherOutcome
}

const val VOUCHER_REJECT_EMPTY_CAMPAIGN: String = "empty_campaign"
const val VOUCHER_REJECT_ISSUER_ERROR: String = "issuer_error"
const val VOUCHER_REJECT_NOT_CLAIMED: String = "not_claimed"
const val VOUCHER_REJECT_EMPTY_CODE: String = "empty_code"

/**
 * 合作券发放器：返回官网 `POST /api/vouchers/claim` 的 `data` 对象（含 claimed / code / campaignId /
 * inviteUrl / claimedAt …），null 表示这一轮不发（活动已领光 / 不满足条件 / 已过期到官网直接拒绝）。
 */
fun interface VoucherIssuer {
    suspend fun issue(account: JsonObject, campaign: VoucherCampaign, nowMillis: Long): JsonObject?
}

/** KV 存取：`voucherClaimedMap` / `voucherClientId` / dismissed 等（Android 侧 SQLite KV 或 SharedPreferences）。 */
interface CheckinKvStore {
    suspend fun get(key: String): String?

    suspend fun put(key: String, value: String)
}

/**
 * 批量成功后的合作券发放（一次调用 = 一个账号 × 一个活动）。
 *
 * @param issuer 官网领取调用（官网领取成功才返回 data；其余返回 null 或 claimed=false）
 * @param kv 读写 `voucherClaimedMap` 的持久化边；`put` 失败向上抛（由调用方决定是否吞掉，不能影响签到应答）
 */
class CheckinVoucherBenefits(
    private val issuer: VoucherIssuer,
    private val kv: CheckinKvStore,
) {
    /**
     * 在 [nowMs] 为 [account] 领取 [campaign] 的合作券。
     *
     * - [campaign] id 为空 → Rejected(empty_campaign)；
     * - issuer 抛错 → Rejected(issuer_error)（CancellationException 原样抛出）；
     * - issuer 返回 null → Rejected(not_claimed)；
     * - data.claimed 不为 true → Rejected(not_claimed)（已过期 / 已领光 / 被拒）；
     * - claimed=true 但 code 为空 → Rejected(empty_code)；
     * - 以上都不落库；成功则 `mergeClaimVoucher` 后写回 KV（重复领取保留首次 claimedAt）。
     */
    suspend fun grantFor(account: JsonObject, campaign: VoucherCampaign, nowMs: Long): VoucherOutcome {
        val requestedId = campaign.id.trim()
        if (requestedId.isEmpty()) return VoucherOutcome.Rejected("", VOUCHER_REJECT_EMPTY_CAMPAIGN)

        val data = try {
            issuer.issue(account, campaign, nowMs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return VoucherOutcome.Rejected(requestedId, VOUCHER_REJECT_ISSUER_ERROR)
        } ?: return VoucherOutcome.Rejected(requestedId, VOUCHER_REJECT_NOT_CLAIMED)

        val existingMap = parseVoucherClaimedMap(kv.get(VOUCHER_KV_CLAIMED_MAP))
        val existing: ClaimedRecord? = existingMap[requestedId]?.let { parseClaimedRecord(requestedId, it) }
        val record: ClaimedRecord? = mergeClaimVoucher(
            requestedCampaignId = requestedId,
            data = data,
            existing = existing,
            cachedCampaign = campaign,
            nowMs = nowMs,
        )
        if (record == null) {
            val claimed = (data["claimed"] as? JsonPrimitive)?.takeIf { !it.isString }?.content == "true"
            return VoucherOutcome.Rejected(
                requestedId,
                if (claimed) VOUCHER_REJECT_EMPTY_CODE else VOUCHER_REJECT_NOT_CLAIMED,
            )
        }
        val next = upsertClaimedRecord(existingMap, record.campaignId, record)
        kv.put(VOUCHER_KV_CLAIMED_MAP, encodeVoucherClaimedMap(next))
        val firstClaim = existing == null || existing.claimedAt <= 0L
        return VoucherOutcome.Granted(record = record, firstClaim = firstClaim)
    }
}

/**
 * 这一行是否代表「今天确实签上了」（与运行时 `succeeded` 计数同口径，但这里只看单行）：
 * 行级 `error` 为空，且 claim 的 `error` 为空、`outcome` 为 `claimed` / `done`（有 outcome 时以它为准），
 * 否则 `success == true` 或 `alreadyCompleted == true`。
 */
fun checkinCompletedForBenefit(row: JsonObject): Boolean {
    if (!row.text("error").isNullOrEmpty()) return false
    val claim = row["claim"] as? JsonObject ?: return false
    if (!claim.text("error").isNullOrEmpty()) return false
    val outcome = claim.text("outcome")
    if (outcome != null) return outcome == "claimed" || outcome == "done"
    val success = (claim["success"] as? JsonPrimitive)?.takeIf { !it.isString }?.content == "true"
    val already = (claim["alreadyCompleted"] as? JsonPrimitive)?.takeIf { !it.isString }?.content == "true"
    return success || already
}

private const val DAY_MS: Long = 86_400_000L
private val BEIJING_OFFSET: ZoneOffset = ZoneOffset.ofHours(8)

/**
 * 连续签到天数（北京时间自然日）：
 * - 从未签到（[lastCheckinDateKey] 为 null / 空白）→ 1；
 * - 上次签到就是今天（`yyyy-MM-dd`，北京时间）→ 天数不变（同日重复签到不增长，下限 1）；
 * - 上次签到是昨天 → [streakDays] + 1；
 * - 断签（≥ 2 天前，或日期串非法）→ 重置为 1。
 */
fun nextCheckinStreak(streakDays: Int, lastCheckinDateKey: String?, nowMillis: Long): Int {
    val todayKey = beijingDateKeyOf(nowMillis)
    val last = lastCheckinDateKey?.trim().orEmpty()
    if (last.isEmpty()) return 1
    if (last == todayKey) return streakDays.coerceAtLeast(1)
    if (last == beijingDateKeyOf(nowMillis - DAY_MS)) return streakDays.coerceAtLeast(0) + 1
    return 1
}

/** 北京时间 `yyyy-MM-dd`（固定 UTC+8，不跟随本机时区，与 `checkedInToday` / 历史台账同一口径）。 */
fun beijingDateKeyOf(ms: Long): String =
    Instant.ofEpochMilli(ms).atOffset(BEIJING_OFFSET).toLocalDate().toString()

private fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }