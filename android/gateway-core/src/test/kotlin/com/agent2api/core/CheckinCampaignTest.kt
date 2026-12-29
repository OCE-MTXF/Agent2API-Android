package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * 纯逻辑对账测试：`CheckinCampaign.kt` 对上游 v3.7.6 `billing/checkin/campaign.rs` 的
 * 有效状态 / 活动窗口 / 北京自然日 / 预览检查 / 摘要优先级 / 结果映射逐条断言。
 *
 * 上游 3 条测试（`inspect_preview_filters_expired_and_future_campaigns`、
 * `summarize_outcomes_handles_success_already_and_failure`、
 * `summarize_no_claimable_sets_retry_at_for_future_start`）按原名改写为 JUnit4，
 * 其余为补充的边界与适配测试。全部时间都由参数注入，不读系统时钟。
 */
class CheckinCampaignTest {

    // `1_760_000_000_000` = 2025-10-09T08:53:20Z = 北京时间 2025-10-09 16:53:20。
    private val now: Long = 1_760_000_000_000L

    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    private fun obj(text: String): JsonObject = json(text) as JsonObject

    private fun previewOf(vararg campaigns: String, riskNote: String? = null): JsonElement {
        val risk = if (riskNote != null) ", \"riskNote\": " + JsonPrimitive(riskNote) else ""
        return json("{\"campaigns\": [" + campaigns.joinToString(", ") + "]" + risk + "}")
    }

    private fun ms(iso: String): Long = Instant.parse(iso).toEpochMilli()

    private fun amountText(amountJson: String, unitJson: String? = null): String {
        val unit = if (unitJson != null) ", \"unit\": $unitJson" else ""
        return campaignAmountText(obj("{\"amount\": $amountJson$unit}"))
    }

    // ================= 上游测试 1/3：预览过滤窗口、去重、今日稍后开始 =================

    @Test
    fun inspectPreviewFiltersExpiredAndFutureCampaigns() {
        val now = 1_760_000_000_000L
        val preview = json(
            """
            {"campaigns": [
              {"campaignId": "c1", "title": "活动一", "amount": 100, "unit": "Credits", "status": "claimable", "startsAt": ${now - 10_000}, "endsAt": ${now + 60_000}},
              {"campaignId": "c1", "title": "活动一重复", "status": "claimable"},
              {"campaignId": "c2", "title": "已过期活动", "status": "claimable", "endsAt": ${now - 1_000}},
              {"campaignId": "c3", "title": "未开始活动", "status": "claimable", "startsAt": ${now + 300_000}},
              {"campaignId": "c4", "title": "已领活动", "status": "claimed"}
            ]}
            """.trimIndent(),
        )
        val info = inspectCampaignPreview(preview, now).getOrThrow()

        assertEquals(1, info.claimable.size)
        assertEquals("c1", info.claimable[0].id)
        assertEquals("活动一", info.claimable[0].title)
        assertEquals("+100 Credits", info.claimable[0].amountText)
        assertEquals(1, info.claimedCount)
        assertEquals(0, info.confirmingCount)
        assertEquals(0, info.ineligibleCount)
        assertEquals(2, info.inactiveCount)
        assertNull(info.riskNote)
        // 上游断言以「now 与 now+300_000 同属北京时间同一天」为前提；2025-10-09 16:53:20 +08 确实同天。
        assertEquals(now + 300_000L, info.nextStartToday)
    }

    // ================= 上游测试 2/3：摘要的成功 / 已领 / 失败 =================

    @Test
    fun summarizeOutcomesHandlesSuccessAlreadyAndFailure() {
        val claimed = summarizeClaimOutcomes(
            listOf(CampaignOutcome(label = "国庆活动 +100 Credits", outcome = "claimed")),
        )
        assertEquals("claimed", claimed.outcome)
        assertTrue(claimed.success)
        assertFalse(claimed.alreadyCompleted)
        assertNull(claimed.retryAt)
        assertEquals("限时活动：成功领取 1 项（国庆活动 +100 Credits）", claimed.msg)

        val already = summarizeClaimOutcomes(
            listOf(CampaignOutcome(label = "国庆活动", outcome = "already_claimed")),
        )
        assertEquals("done", already.outcome)
        assertFalse(already.success)
        assertTrue(already.alreadyCompleted)
        assertEquals("限时活动：1 项活动已领取，无需重复领取", already.msg)

        val failed = summarizeClaimOutcomes(
            listOf(
                CampaignOutcome(label = "活动A", outcome = "claimed"),
                CampaignOutcome(label = "活动B", outcome = "failed", error = "风控拦截"),
            ),
        )
        assertEquals("failed", failed.outcome)
        assertFalse(failed.success)
        assertFalse(failed.alreadyCompleted)
        assertTrue(failed.msg.contains("活动B：风控拦截"))
        assertEquals("限时活动：已领取 1 项，1 项失败（活动B：风控拦截）", failed.msg)
    }

    // ================= 上游测试 3/3：无活动时 retryAt = startsAt + 60s =================

    @Test
    fun summarizeNoClaimableSetsRetryAtForFutureStart() {
        val info = PreviewInspection(
            inactiveCount = 1,
            nextStartToday = 1_760_000_000_000L,
        )
        val claim = summarizeNoClaimable(info)

        assertEquals("inactive", claim.outcome)
        assertFalse(claim.success)
        assertFalse(claim.alreadyCompleted)
        assertEquals(1_760_000_060_000L, claim.retryAt)
        assertEquals("限时活动：当前没有可领取的限时活动", claim.msg)
    }

    // ================= 有效状态 / 活动窗口 =================

    @Test
    fun effectiveStatusWindowIsHalfOpenEndsAtIsExclusive() {
        val status = { startsAt: Long?, endsAt: Long? ->
            val parts = ArrayList<String>()
            parts.add("\"status\": \"claimable\"")
            if (startsAt != null) parts.add("\"startsAt\": $startsAt")
            if (endsAt != null) parts.add("\"endsAt\": $endsAt")
            campaignEffectiveStatus(obj("{" + parts.joinToString(", ") + "}"), now)
        }

        assertEquals("claimable", status(null, null))
        assertEquals("claimable", status(now - 1, now + 1))
        // startsAt == now 视为已开始；endsAt == now 视为已结束（> 与 <= 的边界）。
        assertEquals("claimable", status(now, null))
        assertEquals("claimable", status(now, now + 1))
        assertEquals("inactive", status(now + 1, null))
        assertEquals("inactive", status(null, now))
        assertEquals("inactive", status(now - 10, now))
        assertEquals("inactive", status(null, now - 1))
        // 起始与结束同时落在边界：未来 start 优先判 inactive。
        assertEquals("inactive", status(now + 1, now))
    }

    @Test
    fun effectiveStatusKeepsClaimedAndConfirmingOutsideWindow() {
        for (raw in listOf("claimed", "confirming")) {
            assertEquals(raw, campaignEffectiveStatus(obj("{\"status\":\"$raw\",\"startsAt\":${now + 1}}"), now))
            assertEquals(raw, campaignEffectiveStatus(obj("{\"status\":\"$raw\",\"endsAt\":${now - 1}}"), now))
            assertEquals(raw, campaignEffectiveStatus(obj("{\"status\":\"$raw\"}"), now))
        }
        // ineligible 仍受窗口约束；窗口内保留。
        assertEquals("ineligible", campaignEffectiveStatus(obj("{\"status\":\"ineligible\"}"), now))
        assertEquals(
            "inactive",
            campaignEffectiveStatus(obj("{\"status\":\"ineligible\",\"endsAt\":$now}"), now),
        )
    }

    @Test
    fun effectiveStatusTreatsNonPositiveAndNonIntegerTimestampsAsAbsent() {
        // 0 / 负数不参与窗口判断（只有 > 0 的时间戳才生效）。
        assertEquals("claimable", campaignEffectiveStatus(obj("{\"status\":\"claimable\",\"startsAt\":0,\"endsAt\":0}"), now))
        assertEquals("claimable", campaignEffectiveStatus(obj("{\"status\":\"claimable\",\"startsAt\":-5,\"endsAt\":-5}"), now))
        // 字符串、浮点、布尔、null 都不是 i64：忽略后活动仍可领。
        assertEquals("claimable", campaignEffectiveStatus(obj("{\"status\":\"claimable\",\"startsAt\":\"${now + 1}\"}"), now))
        assertEquals("claimable", campaignEffectiveStatus(obj("{\"status\":\"claimable\",\"startsAt\":${now + 1}.0}"), now))
        assertEquals("claimable", campaignEffectiveStatus(obj("{\"status\":\"claimable\",\"endsAt\":true}"), now))
        assertEquals("claimable", campaignEffectiveStatus(obj("{\"status\":\"claimable\",\"endsAt\":null}"), now))
        // 合法正数里只认整数：浮点写法 1760000000000.0 在 serde_json 里是 f64，as_i64 为 None。
        assertEquals(
            "claimable",
            campaignEffectiveStatus(obj("{\"status\":\"claimable\",\"endsAt\":1760000000000.0}"), now),
        )
    }

    @Test
    fun effectiveStatusDefaultsAndUnknownRawStatuses() {
        // status 缺失 / null / 非字符串 → inactive。
        assertEquals("inactive", campaignEffectiveStatus(obj("{}"), now))
        assertEquals("inactive", campaignEffectiveStatus(obj("{\"status\":null}"), now))
        assertEquals("inactive", campaignEffectiveStatus(obj("{\"status\":123}"), now))
        // 未知字符串：窗口内原样返回；窗口外被压成 inactive。
        assertEquals("mystery", campaignEffectiveStatus(obj("{\"status\":\"mystery\"}"), now))
        assertEquals("mystery", campaignEffectiveStatus(obj("{\"status\":\"mystery\",\"startsAt\":${now - 1}}"), now))
        assertEquals("inactive", campaignEffectiveStatus(obj("{\"status\":\"mystery\",\"startsAt\":${now + 1}}"), now))
        // 空字符串状态窗口内保留，窗口外为 inactive。
        assertEquals("", campaignEffectiveStatus(obj("{\"status\":\"\"}"), now))
        // 非对象 / null 活动条目按空对象处理。
        assertEquals("inactive", campaignEffectiveStatus(null, now))
        assertEquals("inactive", campaignEffectiveStatus(JsonPrimitive(7), now))
    }

    // ================= 预览检查边界 =================

    @Test
    fun inspectPreviewCountsConfirmingIneligibleAndSkipsIdlessClaimables() {
        val preview = previewOf(
            """{"campaignId": "c-claimed", "status": "claimed"}""",
            """{"campaignId": "c-confirm", "status": "confirming"}""",
            """{"campaignId": "c-inelig", "status": "ineligible"}""",
            """{"status": "claimable", "title": "无 id"}""",
            """{"campaignId": "   ", "status": "claimable", "title": "空白 id"}""",
            """{"campaignId": 7, "status": "claimable", "title": "非字符串 id"}""",
            """{"campaignId": " c9 ", "title": " 带空格 ", "amount": 5, "status": "claimable"}""",
            """{"campaignId": "c-out", "status": "claimable", "startsAt": ${now + 1_000}}""",
        )
        val info = inspectCampaignPreview(preview, now).getOrThrow()

        assertEquals(1, info.claimable.size)
        assertEquals("c9", info.claimable[0].id)
        assertEquals("带空格", info.claimable[0].title)
        assertEquals("+5 Credits", info.claimable[0].amountText)
        assertEquals(1, info.claimedCount)
        assertEquals(1, info.confirmingCount)
        assertEquals(1, info.ineligibleCount)
        assertEquals(1, info.inactiveCount)
        assertEquals(now + 1_000L, info.nextStartToday)
    }

    @Test
    fun inspectPreviewDedupesByIdFirstOccurrenceWins() {
        val preview = previewOf(
            """{"campaignId": "dup", "title": "第一次", "amount": 10, "unit": "Pts", "status": "claimable"}""",
            """{"campaignId": "dup", "title": "第二次", "amount": 99, "status": "claimable"}""",
            """{"campaignId": " dup ", "title": "第三次", "amount": 77, "status": "claimable"}""",
            """{"campaignId": "other", "title": "另一个", "amount": 3, "status": "claimable"}""",
        )
        val info = inspectCampaignPreview(preview, now).getOrThrow()

        assertEquals(listOf("dup", "other"), info.claimable.map { it.id })
        assertEquals("第一次", info.claimable[0].title)
        assertEquals("+10 Pts", info.claimable[0].amountText)
        assertEquals("+3 Credits", info.claimable[1].amountText)
    }

    @Test
    fun inspectPreviewRejectsMissingOrNonArrayCampaigns() {
        val badPreviews = listOf(
            "{}",
            """{"campaigns": null}""",
            """{"campaigns": {}}""",
            """{"campaigns": "x"}""",
            """{"campaigns": 3}""",
            "null",
            "[]",
        )
        for (text in badPreviews) {
            val result = inspectCampaignPreview(json(text), now)
            assertTrue("should fail for $text", result.isFailure)
            assertEquals(CAMPAIGN_PREVIEW_INVALID_MESSAGE, result.exceptionOrNull()?.message)
        }
        // 空数组是合法预览：没有活动，全部计数为 0。
        val empty = inspectCampaignPreview(obj("""{"campaigns": []}"""), now).getOrThrow()
        assertTrue(empty.claimable.isEmpty())
        assertEquals(0, empty.claimedCount)
        assertEquals(0, empty.inactiveCount)
        assertNull(empty.nextStartToday)
    }

    @Test
    fun inspectPreviewCountsNonObjectEntriesAsInactive() {
        val info = inspectCampaignPreview(json("""{"campaigns": [1, null, "x", true, {}]}"""), now).getOrThrow()

        assertTrue(info.claimable.isEmpty())
        assertEquals(0, info.claimedCount)
        assertEquals(0, info.confirmingCount)
        assertEquals(0, info.ineligibleCount)
        assertEquals(5, info.inactiveCount)
        assertNull(info.nextStartToday)
    }

    @Test
    fun inspectPreviewNextStartTodayOnlyFromClaimableOrInactiveRawStatus() {
        // 2025-10-09 16:53:20 +08，以下 future 均在同一天内（< 17:53）。
        val preview = previewOf(
            // raw inactive + future start → 计入候选。
            """{"campaignId": "a", "status": "inactive", "startsAt": ${now + 30_000}}""",
            // raw claimable 因 endsAt <= now 被压成 inactive；上游仍按 raw claimable + future start 计入候选。
            """{"campaignId": "b", "status": "claimable", "startsAt": ${now + 20_000}, "endsAt": ${now - 1}}""",
            // 未知 raw 状态：窗口内保留未知 → 落 inactive 计数，但不计入「今日稍后」。
            """{"campaignId": "c", "status": "mystery", "startsAt": ${now + 10_000}}""",
            // claimed 不被窗口改写，即使带 future start 也不计入 inactive / 候选。
            """{"campaignId": "d", "status": "claimed", "startsAt": ${now + 5_000}}""",
            // startsAt == now：视为已开始 → claimable，不计入候选。
            """{"campaignId": "e", "status": "claimable", "startsAt": $now}""",
            // startsAt == now 对 inactive 同样不算 future。
            """{"campaignId": "f", "status": "inactive", "startsAt": $now}""",
            // startsAt = 0 被忽略。
            """{"campaignId": "g", "status": "inactive", "startsAt": 0}""",
            // raw claimable 因 endsAt <= now 失效，但 future start 仍是今天 → 候选（now+40_000）。
            """{"campaignId": "h", "status": "claimable", "startsAt": ${now + 40_000}, "endsAt": $now}""",
            // 已开始的 inactive（startsAt 在昨天）：不计入「今日稍后」。
            """{"campaignId": "i", "status": "inactive", "startsAt": ${now - 86_400_000}}""",
        )
        val info = inspectCampaignPreview(preview, now).getOrThrow()

        assertEquals(listOf("e"), info.claimable.map { it.id })
        assertEquals(1, info.claimedCount)
        assertEquals(0, info.confirmingCount)
        assertEquals(0, info.ineligibleCount)
        assertEquals(7, info.inactiveCount) // a, b, c, f, g, h, i
        // 候选 a=+30s, b=+20s, h=+40s → 取最早 b。
        assertEquals(now + 20_000L, info.nextStartToday)
    }

    @Test
    fun inspectPreviewUsesBeijingCalendarDayNotUtcDayForNextStart() {
        // 2026-12-27 23:30 +08 = 15:30Z；23:45 +08 = 15:45Z；次日 00:00 +08 = 16:00Z。
        val beijingLateEvening = ms("2026-12-27T15:30:00Z")
        val sameBeijingDay = ms("2026-12-27T15:45:00Z")
        val nextBeijingDay = ms("2026-12-27T16:00:00Z")

        val withSameDay = inspectCampaignPreview(
            previewOf(
                """{"campaignId": "late", "status": "inactive", "startsAt": $nextBeijingDay}""",
                """{"campaignId": "soon", "status": "inactive", "startsAt": $sameBeijingDay}""",
            ),
            beijingLateEvening,
        ).getOrThrow()
        assertEquals(sameBeijingDay, withSameDay.nextStartToday)

        // 虽然 15:45Z 与 15:30Z 同为 UTC 的 12-27，但北京时间 23:45 仍与 23:30 同天；
        // 而 16:00Z 是北京时间 12-28 00:00，不属于「今天」。
        val onlyNextDay = inspectCampaignPreview(
            previewOf("""{"campaignId": "tomorrow", "status": "inactive", "startsAt": $nextBeijingDay}"""),
            beijingLateEvening,
        ).getOrThrow()
        assertNull(onlyNextDay.nextStartToday)

        // 23:59:59.999 +08 → 00:00:00.000 +08 跨日，不算今天。
        val lastMillisecond = ms("2026-12-27T15:59:59.999Z")
        val midnight = ms("2026-12-27T16:00:00Z")
        assertNull(
            inspectCampaignPreview(
                previewOf("""{"campaignId": "mid", "status": "inactive", "startsAt": $midnight}"""),
                lastMillisecond,
            ).getOrThrow().nextStartToday,
        )

        // 到了北京时间 00:00:00.000，同一天稍后（00:00:05）重新算「今天」。
        val justAfterMidnight = midnight
        val fiveSecondsLater = ms("2026-12-27T16:00:05Z")
        assertEquals(
            fiveSecondsLater,
            inspectCampaignPreview(
                previewOf("""{"campaignId": "later", "status": "inactive", "startsAt": $fiveSecondsLater}"""),
                justAfterMidnight,
            ).getOrThrow().nextStartToday,
        )
    }

    @Test
    fun inspectPreviewNormalizesRiskNote() {
        val base = """{"campaignId": "c", "status": "inactive"}"""
        val trimmed = inspectCampaignPreview(previewOf(base, riskNote = "  设备指纹未就绪  "), now).getOrThrow()
        assertEquals("设备指纹未就绪", trimmed.riskNote)

        val blank = inspectCampaignPreview(previewOf(base, riskNote = "   "), now).getOrThrow()
        assertNull(blank.riskNote)

        val empty = inspectCampaignPreview(previewOf(base, riskNote = ""), now).getOrThrow()
        assertNull(empty.riskNote)

        val nonString = inspectCampaignPreview(json("""{"campaigns": [], "riskNote": 5}"""), now).getOrThrow()
        assertNull(nonString.riskNote)
    }

    @Test
    fun inspectPreviewFallsBackWhenNowOutsideChronoRange() {
        val start = now + 60_000L
        val preview = previewOf("""{"campaignId": "f", "status": "inactive", "startsAt": $start}""")

        // now = Long.MIN_VALUE 超出 chrono 可表示范围：上游会退回系统今天；纯层用显式 fallback。
        val fromFallback = inspectCampaignPreview(preview, Long.MIN_VALUE, fallbackNowMillis = now).getOrThrow()
        assertEquals(start, fromFallback.nextStartToday)

        // 不提供 fallback（默认等于 nowMillis，同样非法）时，不猜测系统日期，宁可不报「今日稍后」。
        val withoutFallback = inspectCampaignPreview(preview, Long.MIN_VALUE).getOrThrow()
        assertNull(withoutFallback.nextStartToday)

        // 合法 now 时 fallback 不影响结果。
        val normal = inspectCampaignPreview(preview, now, fallbackNowMillis = Long.MAX_VALUE).getOrThrow()
        assertEquals(start, normal.nextStartToday)
    }

    // ================= 额度 / 标题文案 =================

    @Test
    fun amountTextFormatsIntegersUnitsAndDefaults() {
        assertEquals("+100 Credits", amountText("100"))
        assertEquals("+100 Points", amountText("100", "\" Points \""))
        assertEquals("+100 Credits", amountText("100", "\"   \""))
        assertEquals("+100 Credits", amountText("100", "5"))
        assertEquals("+100 Credits", amountText("100", "null"))
        assertEquals("+0 Credits", amountText("0"))
        // 上游是 `format!("+{amount} {unit}")`：负数会原样得到 "+-50"。
        assertEquals("+-50 Credits", amountText("-50"))
        // u64 范围（> i64::MAX）按无符号整数输出。
        assertEquals("+18446744073709551615 Credits", amountText("18446744073709551615"))
    }

    @Test
    fun amountTextFormatsFloatsLikeRust() {
        // 浮点整数值对应 {:.0}：去掉小数部分。
        assertEquals("+100 Credits", amountText("100.0"))
        assertEquals("+100 Credits", amountText("1e2"))
        // 1e20 在二进制浮点里精确可表示：精确整数输出（非科学计数法）。
        assertEquals("+100000000000000000000 Credits", amountText("1e20"))
        // 非整数：最短往返十进制，不用科学计数法。
        assertEquals("+1.5 Credits", amountText("1.5"))
        assertEquals("+0.1 Credits", amountText("0.1"))
        assertEquals("+0.0000001 Credits", amountText("1e-7"))
        assertEquals("+123456789.5 Credits", amountText("123456789.5"))
        assertEquals("+-0.5 Credits", amountText("-0.5"))
    }

    @Test
    fun amountTextIgnoresNonNumericAmounts() {
        assertEquals("", campaignAmountText(obj("{}")))
        assertEquals("", campaignAmountText(null))
        assertEquals("", campaignAmountText(obj("""{"amount": "100"}""")))
        assertEquals("", campaignAmountText(obj("""{"amount": null}""")))
        assertEquals("", campaignAmountText(obj("""{"amount": true}""")))
        assertEquals("", campaignAmountText(obj("""{"amount": {}}""")))
        assertEquals("", campaignAmountText(obj("""{"amount": []}""")))
        // 非有限值：serde_json 的 as_f64 对非有限值返回 None。
        assertEquals("", campaignAmountText(JsonObject(mapOf("amount" to JsonPrimitive(Double.NaN)))))
        assertEquals(
            "",
            campaignAmountText(JsonObject(mapOf("amount" to JsonPrimitive(Double.POSITIVE_INFINITY)))),
        )
    }

    @Test
    fun titleFallsBackThroughTitleEnToIdAndTrims() {
        assertEquals("中文标题", campaignTitle(obj("""{"title": " 中文标题 ", "titleEn": "English"}"""), "id"))
        assertEquals("English", campaignTitle(obj("""{"title": "   ", "titleEn": "  English  "}"""), "id"))
        assertEquals("English", campaignTitle(obj("""{"title": 5, "titleEn": "English"}"""), "id"))
        assertEquals("id-x", campaignTitle(obj("""{"title": "", "titleEn": "   "}"""), "id-x"))
        assertEquals("id-x", campaignTitle(obj("""{"title": null, "titleEn": 7}"""), "id-x"))
        assertEquals("id-x", campaignTitle(obj("{}"), "id-x"))
        assertEquals("id-x", campaignTitle(null, "id-x"))
    }

    // ================= 风险提示 / 无活动摘要 =================

    @Test
    fun appendRiskNoteOnlyWhenNonEmpty() {
        assertEquals("基础", appendCampaignRiskNote("基础", null))
        assertEquals("基础", appendCampaignRiskNote("基础", ""))
        // 直接调用时空白不被裁剪：上游只判断 `!note.is_empty()`。
        assertEquals("基础（设备校验未就绪： ）", appendCampaignRiskNote("基础", " "))
        assertEquals("基础（设备校验未就绪：未就绪）", appendCampaignRiskNote("基础", "未就绪"))
    }

    @Test
    fun summarizeNoClaimableConfirmingTakesPrecedenceAndDropsRiskAndRetry() {
        val claim = summarizeNoClaimable(
            PreviewInspection(
                claimedCount = 2,
                confirmingCount = 1,
                ineligibleCount = 1,
                inactiveCount = 1,
                nextStartToday = now + 5_000,
                riskNote = "设备校验未就绪",
            ),
        )
        assertEquals("inactive", claim.outcome)
        assertFalse(claim.success)
        assertFalse(claim.alreadyCompleted)
        assertNull(claim.retryAt)
        assertEquals("限时活动：存在 1 项领取结果待确认的活动，请稍后查询", claim.msg)
        assertEquals(
            obj(
                """{"success": false, "alreadyCompleted": false, "outcome": "inactive", "msg": "限时活动：存在 1 项领取结果待确认的活动，请稍后查询"}""",
            ),
            claim.toJson(),
        )
    }

    @Test
    fun summarizeNoClaimableReportsClaimedAsDoneRegardlessOfOtherCounts() {
        val claim = summarizeNoClaimable(
            PreviewInspection(claimedCount = 2, ineligibleCount = 3, inactiveCount = 1, riskNote = "r"),
        )
        assertEquals("done", claim.outcome)
        assertFalse(claim.success)
        assertTrue(claim.alreadyCompleted)
        assertNull(claim.retryAt)
        assertEquals("限时活动：当前 2 项活动已领取", claim.msg)
    }

    @Test
    fun summarizeNoClaimableIneligibleOnlyAppendsRiskNote() {
        val withRisk = summarizeNoClaimable(
            PreviewInspection(ineligibleCount = 1, riskNote = "设备指纹未就绪"),
        )
        assertEquals("ineligible", withRisk.outcome)
        assertFalse(withRisk.success)
        assertFalse(withRisk.alreadyCompleted)
        assertNull(withRisk.retryAt)
        assertEquals(
            "限时活动：当前账号暂不符合活动领取条件（设备校验未就绪：设备指纹未就绪）",
            withRisk.msg,
        )

        val withoutRisk = summarizeNoClaimable(PreviewInspection(ineligibleCount = 2, riskNote = ""))
        assertEquals("限时活动：当前账号暂不符合活动领取条件", withoutRisk.msg)
    }

    @Test
    fun summarizeNoClaimableIneligibleMixedWithInactiveFallsBackToInactive() {
        val claim = summarizeNoClaimable(
            PreviewInspection(
                claimedCount = 0,
                ineligibleCount = 1,
                inactiveCount = 1,
                nextStartToday = now + 10_000,
                riskNote = "设备指纹未就绪",
            ),
        )
        assertEquals("inactive", claim.outcome)
        assertFalse(claim.alreadyCompleted)
        assertEquals(
            "限时活动：当前没有可领取的限时活动（设备校验未就绪：设备指纹未就绪）",
            claim.msg,
        )
        assertEquals(now + 70_000L, claim.retryAt)
    }

    @Test
    fun summarizeNoClaimableAllZeroIsInactiveWithoutRetry() {
        val claim = summarizeNoClaimable(PreviewInspection())
        assertEquals("inactive", claim.outcome)
        assertNull(claim.retryAt)
        assertEquals("限时活动：当前没有可领取的限时活动", claim.msg)
    }

    @Test
    fun summarizeNoClaimableRetryAtSaturatesAtLongMax() {
        assertEquals(
            Long.MAX_VALUE,
            summarizeNoClaimable(PreviewInspection(inactiveCount = 1, nextStartToday = Long.MAX_VALUE)).retryAt,
        )
        assertEquals(
            Long.MAX_VALUE,
            summarizeNoClaimable(PreviewInspection(inactiveCount = 1, nextStartToday = Long.MAX_VALUE - 59_999L)).retryAt,
        )
        // 恰好不溢出的边界：+60_000 刚好到 MAX。
        assertEquals(
            Long.MAX_VALUE,
            summarizeNoClaimable(PreviewInspection(inactiveCount = 1, nextStartToday = Long.MAX_VALUE - 60_000L)).retryAt,
        )
        assertEquals(
            Long.MAX_VALUE - 1L,
            summarizeNoClaimable(PreviewInspection(inactiveCount = 1, nextStartToday = Long.MAX_VALUE - 60_001L)).retryAt,
        )
    }

    // ================= 逐项结果摘要 =================

    @Test
    fun summarizeClaimOutcomesListsOnlyFirstThreeClaimedNamesButCountsAll() {
        val outcomes = listOf(
            CampaignOutcome("A +1", "claimed"),
            CampaignOutcome("B +2", "claimed"),
            CampaignOutcome("C +3", "claimed"),
            CampaignOutcome("D +4", "claimed"),
            CampaignOutcome("E", "inactive"),
            CampaignOutcome("F", "ineligible"),
            CampaignOutcome("G", "inactive"),
        )
        val claim = summarizeClaimOutcomes(outcomes)
        assertEquals("claimed", claim.outcome)
        assertTrue(claim.success)
        assertFalse(claim.alreadyCompleted)
        assertFalse(claim.toJson().containsKey("retryAt"))
        assertEquals("限时活动：成功领取 4 项（A +1、B +2、C +3），另有 3 项未开放或暂不可领", claim.msg)
    }

    @Test
    fun summarizeClaimOutcomesSuffixOnlyCountsInactiveAndIneligible() {
        val claimedWithAlready = summarizeClaimOutcomes(
            listOf(
                CampaignOutcome("A", "claimed"),
                CampaignOutcome("B", "already_claimed"),
                CampaignOutcome("C", "already_claimed"),
            ),
        )
        assertTrue(claimedWithAlready.success)
        assertEquals("claimed", claimedWithAlready.outcome)
        assertFalse(claimedWithAlready.alreadyCompleted)
        assertEquals("限时活动：成功领取 1 项（A）", claimedWithAlready.msg)

        val claimedWithSkipped = summarizeClaimOutcomes(
            listOf(
                CampaignOutcome("A", "claimed"),
                CampaignOutcome("B", "inactive"),
            ),
        )
        assertEquals("限时活动：成功领取 1 项（A），另有 1 项未开放或暂不可领", claimedWithSkipped.msg)
    }

    @Test
    fun summarizeClaimOutcomesAlreadyClaimedDoneNeedsNoInactiveOrIneligible() {
        val done = summarizeClaimOutcomes(
            listOf(
                CampaignOutcome("A", "already_claimed"),
                CampaignOutcome("B", "already_claimed"),
            ),
        )
        assertEquals("done", done.outcome)
        assertFalse(done.success)
        assertTrue(done.alreadyCompleted)
        assertEquals("限时活动：2 项活动已领取，无需重复领取", done.msg)

        // 混入 inactive → 落到最后的「活动未开放或已结束」，且 alreadyCompleted 为 false。
        val withInactive = summarizeClaimOutcomes(
            listOf(
                CampaignOutcome("A", "already_claimed"),
                CampaignOutcome("B", "inactive"),
            ),
        )
        assertEquals("inactive", withInactive.outcome)
        assertFalse(withInactive.alreadyCompleted)
        assertEquals("限时活动：活动未开放或已结束", withInactive.msg)

        // 混入 ineligible 且无 inactive → ineligible 分支先命中，alreadyCompleted 仍为 false。
        val withIneligible = summarizeClaimOutcomes(
            listOf(
                CampaignOutcome("A", "already_claimed"),
                CampaignOutcome("B", "ineligible"),
            ),
        )
        assertEquals("ineligible", withIneligible.outcome)
        assertFalse(withIneligible.alreadyCompleted)
        assertEquals("限时活动：当前账号暂不符合活动领取条件", withIneligible.msg)

        // 同时有 ineligible 与 inactive → 最后的 inactive 兜底。
        val mixed = summarizeClaimOutcomes(
            listOf(
                CampaignOutcome("A", "already_claimed"),
                CampaignOutcome("B", "ineligible"),
                CampaignOutcome("C", "inactive"),
            ),
        )
        assertEquals("inactive", mixed.outcome)
        assertFalse(mixed.alreadyCompleted)
        assertEquals("限时活动：活动未开放或已结束", mixed.msg)
    }

    @Test
    fun summarizeClaimOutcomesIneligibleOnlyWhenNoInactive() {
        val ineligible = summarizeClaimOutcomes(
            listOf(
                CampaignOutcome("A", "ineligible"),
                CampaignOutcome("B", "ineligible"),
            ),
        )
        assertEquals("ineligible", ineligible.outcome)
        assertFalse(ineligible.success)
        assertFalse(ineligible.alreadyCompleted)
        assertEquals("限时活动：当前账号暂不符合活动领取条件", ineligible.msg)

        val mixed = summarizeClaimOutcomes(
            listOf(
                CampaignOutcome("A", "ineligible"),
                CampaignOutcome("B", "inactive"),
            ),
        )
        assertEquals("inactive", mixed.outcome)
        assertEquals("限时活动：活动未开放或已结束", mixed.msg)
    }

    @Test
    fun summarizeClaimOutcomesConfirmingIsPendingInactive() {
        val onlyConfirming = summarizeClaimOutcomes(
            listOf(
                CampaignOutcome("A", "confirming"),
                CampaignOutcome("B", "confirming"),
            ),
        )
        assertEquals("inactive", onlyConfirming.outcome)
        assertFalse(onlyConfirming.success)
        assertFalse(onlyConfirming.alreadyCompleted)
        assertEquals("限时活动：2 项领取结果待确认，请稍后查询", onlyConfirming.msg)

        val withClaimed = summarizeClaimOutcomes(
            listOf(
                CampaignOutcome("A", "claimed"),
                CampaignOutcome("B", "confirming"),
                CampaignOutcome("C", "confirming"),
            ),
        )
        assertEquals("inactive", withClaimed.outcome)
        assertFalse(withClaimed.success)
        assertFalse(withClaimed.alreadyCompleted)
        assertEquals("限时活动：已领取 1 项，另有 2 项领取结果待确认，请稍后查询", withClaimed.msg)
    }

    @Test
    fun summarizeClaimOutcomesFailureTakesPrecedenceOverEverything() {
        val outcomes = listOf(
            CampaignOutcome("A +1", "claimed"),
            CampaignOutcome("B", "confirming"),
            CampaignOutcome("C", "already_claimed"),
            CampaignOutcome("F1", "failed", "  风控拦截  "),
            CampaignOutcome("F2", "bogus", "未知结果"),
            CampaignOutcome("F3", "failed", "   "),
            CampaignOutcome("F4", "failed", null),
        )
        val claim = summarizeClaimOutcomes(outcomes)
        assertEquals("failed", claim.outcome)
        assertFalse(claim.success)
        assertFalse(claim.alreadyCompleted)
        // 失败只列前 3 个；错误去空白，空白 / 缺失只列标签。
        assertEquals(
            "限时活动：已领取 1 项，4 项失败（F1：风控拦截；F2：未知结果；F3）",
            claim.msg,
        )
    }

    @Test
    fun summarizeClaimOutcomesFailureWithoutClaimedHasNoClaimedCount() {
        val claim = summarizeClaimOutcomes(
            listOf(
                CampaignOutcome("A", "failed", "上游拒绝"),
                CampaignOutcome("B", "failed", "超时"),
                CampaignOutcome("C", "confirming"),
                CampaignOutcome("D", "inactive"),
            ),
        )
        assertEquals("failed", claim.outcome)
        assertEquals("限时活动：领取失败（A：上游拒绝；B：超时）", claim.msg)
    }

    @Test
    fun summarizeClaimOutcomesMissingOutcomeStringIsFailure() {
        val claim = summarizeClaimOutcomes(
            listOf(
                CampaignOutcome("A", "", "空 outcome"),
                CampaignOutcome("B", "FAILED", "大小写敏感"),
            ),
        )
        assertEquals("failed", claim.outcome)
        assertEquals("限时活动：领取失败（A：空 outcome；B：大小写敏感）", claim.msg)
    }

    @Test
    fun summarizeClaimOutcomesEmptyListIsInactive() {
        val claim = summarizeClaimOutcomes(emptyList())
        assertEquals("inactive", claim.outcome)
        assertFalse(claim.success)
        assertFalse(claim.alreadyCompleted)
        assertNull(claim.retryAt)
        assertEquals("限时活动：活动未开放或已结束", claim.msg)
    }

    // ================= 领取结果 / 请求异常映射 =================

    @Test
    fun outcomeFromClaimResultReadsOutcomeAndErrorMessageOrError() {
        val withAmount = ClaimableCampaign("c1", "国庆活动", "+100 Credits")
        val withoutAmount = ClaimableCampaign("c2", "限时福利", "")

        val claimed = outcomeFromClaimResult(withAmount, obj("""{"outcome": "claimed"}"""))
        assertEquals("国庆活动 +100 Credits", claimed.label)
        assertEquals("claimed", claimed.outcome)
        assertNull(claimed.error)

        val failed = outcomeFromClaimResult(
            withAmount,
            obj("""{"outcome": "failed", "message": "  风控拦截  ", "error": "不优先"}"""),
        )
        assertEquals("failed", failed.outcome)
        assertEquals("风控拦截", failed.error)

        // message 为空 / 空白时回退 error。
        val fallbackError = outcomeFromClaimResult(
            withoutAmount,
            obj("""{"outcome": "failed", "message": "   ", "error": " 错误 明细 "}"""),
        )
        assertEquals("限时福利", fallbackError.label)
        assertEquals("错误 明细", fallbackError.error)

        val missingMessage = outcomeFromClaimResult(withAmount, obj("""{"outcome": "inactive", "error": "稍后再试"}"""))
        assertEquals("inactive", missingMessage.outcome)
        assertEquals("稍后再试", missingMessage.error)
    }

    @Test
    fun outcomeFromClaimResultNormalizesMissingOrNonStringOutcomeToFailed() {
        val item = ClaimableCampaign("c1", "活动", "")

        val missing = outcomeFromClaimResult(item, obj("{}"))
        assertEquals("failed", missing.outcome)
        assertNull(missing.error)

        val nonString = outcomeFromClaimResult(item, obj("""{"outcome": 1, "message": "x"}"""))
        assertEquals("failed", nonString.outcome)
        assertEquals("x", nonString.error)

        val unknown = outcomeFromClaimResult(item, obj("""{"outcome": "weird"}"""))
        assertEquals("weird", unknown.outcome)

        val nullResult = outcomeFromClaimResult(item, JsonNull)
        assertEquals("failed", nullResult.outcome)
        assertNull(nullResult.error)

        val nonObjectResult = outcomeFromClaimResult(item, JsonPrimitive("claimed"))
        assertEquals("failed", nonObjectResult.outcome)
        assertNull(nonObjectResult.error)
    }

    @Test
    fun outcomeFromClaimErrorClassifiesOnly4xxAsFailed() {
        val item = ClaimableCampaign("c1", "活动", "+1 Credits")
        fun outcomeOf(code: Int) = outcomeFromClaimError(item, code, "请求失败")

        // Rust `(400..500).contains(&code)`：400..=499 才是客户端错误。
        assertEquals("failed", outcomeOf(400).outcome)
        assertEquals("failed", outcomeOf(404).outcome)
        assertEquals("failed", outcomeOf(499).outcome)

        // 5xx / 0 / 负数 / 399 都按 confirming，避免重复提交。
        assertEquals("confirming", outcomeOf(500).outcome)
        assertEquals("confirming", outcomeOf(502).outcome)
        assertEquals("confirming", outcomeOf(599).outcome)
        assertEquals("confirming", outcomeOf(399).outcome)
        assertEquals("confirming", outcomeOf(0).outcome)
        assertEquals("confirming", outcomeOf(-1).outcome)

        assertEquals("活动 +1 Credits", outcomeOf(500).label)
        // error 保存原始 message（上游 Some(error.message)，不裁剪）。
        assertEquals("请求失败", outcomeOf(404).error)
        assertEquals("  原始  ", outcomeFromClaimError(item, 500, "  原始  ").error)
    }

    // ================= 账号显示名 / 结果行 =================

    @Test
    fun accountDisplayPrefersNonEmptyStringDisplayName() {
        val fromDisplayName = campaignAccountDisplay(
            obj("""{"id": "acc-1", "displayName": "Alice", "name": "alice-raw"}"""),
        )
        assertEquals("acc-1", fromDisplayName.id)
        assertEquals(JsonPrimitive("Alice"), fromDisplayName.name)
        assertEquals("Alice", fromDisplayName.display)

        // 空串 displayName 视为未提供 → 回退 name。
        val emptyDisplayName = campaignAccountDisplay(
            obj("""{"id": "acc-1", "displayName": "", "name": "Bob"}"""),
        )
        assertEquals(JsonPrimitive("Bob"), emptyDisplayName.name)
        assertEquals("Bob", emptyDisplayName.display)

        // 非字符串 displayName 同样回退 name。
        val numericDisplayName = campaignAccountDisplay(
            obj("""{"id": "acc-1", "displayName": 7, "name": "Bob"}"""),
        )
        assertEquals(JsonPrimitive("Bob"), numericDisplayName.name)
        assertEquals("Bob", numericDisplayName.display)

        // 空白字符串 displayName 不算空（上游只看 !text.is_empty()），原样保留不裁剪。
        val whitespaceDisplayName = campaignAccountDisplay(
            obj("""{"id": "acc-1", "displayName": " ", "name": "Bob"}"""),
        )
        assertEquals(JsonPrimitive(" "), whitespaceDisplayName.name)
        assertEquals(" ", whitespaceDisplayName.display)
    }

    @Test
    fun accountDisplayFallsBackToIdWhenNameIsMissingOrNonString() {
        val missingName = campaignAccountDisplay(obj("""{"id": "acc-1"}"""))
        assertEquals("acc-1", missingName.id)
        assertEquals(JsonNull, missingName.name)
        assertEquals("acc-1", missingName.display)

        val numericName = campaignAccountDisplay(obj("""{"id": "acc-1", "name": 42}"""))
        assertEquals(JsonPrimitive(42), numericName.name)
        assertEquals("acc-1", numericName.display)

        val emptyName = campaignAccountDisplay(obj("""{"id": "acc-1", "name": ""}"""))
        assertEquals(JsonPrimitive(""), emptyName.name)
        // name 是字符串（空串也是字符串）→ display 取空串，不回退 id。
        assertEquals("", emptyName.display)

        val missingId = campaignAccountDisplay(obj("""{"name": "NoId"}"""))
        assertEquals("", missingId.id)
        assertEquals("NoId", missingId.display)

        val numericId = campaignAccountDisplay(obj("""{"id": 9, "name": "N"}"""))
        assertEquals("", numericId.id)
        assertEquals("N", numericId.display)

        val emptyAccount = campaignAccountDisplay(null)
        assertEquals("", emptyAccount.id)
        assertEquals(JsonNull, emptyAccount.name)
        assertEquals("", emptyAccount.display)
    }

    @Test
    fun rowsMatchUpstreamShapes() {
        val display = campaignAccountDisplay(obj("""{"id": "acc-1", "displayName": "Alice"}"""))

        val errorRow = campaignErrorRow(display, "限时活动查询失败：超时")
        assertEquals(
            obj("""{"id": "acc-1", "name": "Alice", "claim": null, "error": "限时活动查询失败：超时"}"""),
            errorRow,
        )
        assertEquals(setOf("id", "name", "claim", "error"), errorRow.keys)
        assertEquals(JsonNull, errorRow["claim"])
        assertEquals(JsonPrimitive("限时活动查询失败：超时"), errorRow["error"])
        assertFalse(errorRow.containsKey("extra"))

        val noRetry = CampaignClaimSummary(
            success = false,
            alreadyCompleted = false,
            outcome = "inactive",
            msg = "限时活动：当前没有可领取的限时活动",
        )
        val claimRow = campaignClaimRow(display, noRetry)
        assertEquals(
            obj(
                """{"id": "acc-1", "name": "Alice", "claim": {"success": false, "alreadyCompleted": false, "outcome": "inactive", "msg": "限时活动：当前没有可领取的限时活动"}, "error": null}""",
            ),
            claimRow,
        )
        assertEquals(setOf("id", "name", "claim", "error"), claimRow.keys)
        assertEquals(JsonNull, claimRow["error"])
        val claimObject = claimRow["claim"] as JsonObject
        assertEquals(setOf("success", "alreadyCompleted", "outcome", "msg"), claimObject.keys)
        assertFalse(claimObject.containsKey("retryAt"))

        val withRetry = noRetry.copy(retryAt = 1_760_000_060_000L)
        val retryRow = campaignClaimRow(
            CampaignAccountDisplay("acc-2", JsonNull, "acc-2"),
            withRetry,
        )
        assertEquals(
            obj(
                """{"id": "acc-2", "name": null, "claim": {"success": false, "alreadyCompleted": false, "outcome": "inactive", "msg": "限时活动：当前没有可领取的限时活动", "retryAt": 1760000060000}, "error": null}""",
            ),
            retryRow,
        )
        assertEquals(JsonNull, retryRow["name"])

        // name 为非字符串 JSON 值时原样落进结果行。
        val numericName = campaignAccountDisplay(obj("""{"id": "acc-3", "name": 42}"""))
        val numericRow = campaignErrorRow(numericName, "x")
        assertEquals(obj("""{"id": "acc-3", "name": 42, "claim": null, "error": "x"}"""), numericRow)
    }

    // ================= 常量 / 文案 / 端到端串联 =================

    @Test
    fun constantsAndMessagesMatchUpstream() {
        assertEquals(60_000L, CAMPAIGN_RETRY_DELAY_MS)
        assertEquals(300L, CAMPAIGN_CLAIM_INTERVAL_MS)
        assertEquals("插件未返回有效的限时活动数据", CAMPAIGN_PREVIEW_INVALID_MESSAGE)
        assertEquals("提供商插件尚未就绪", CAMPAIGN_ADAPTER_NOT_READY_MESSAGE)
        assertEquals("WorkBuddy 未提供限时活动领取能力或插件未就绪", campaignUnsupportedMessage("WorkBuddy"))
        assertEquals("限时活动查询失败：upstream 500", campaignQueryFailureMessage("upstream 500"))

        assertEquals("claimable", CampaignStatus.CLAIMABLE)
        assertEquals("claimed", CampaignStatus.CLAIMED)
        assertEquals("confirming", CampaignStatus.CONFIRMING)
        assertEquals("ineligible", CampaignStatus.INELIGIBLE)
        assertEquals("inactive", CampaignStatus.INACTIVE)

        assertEquals("claimed", CampaignOutcomeKind.CLAIMED)
        assertEquals("already_claimed", CampaignOutcomeKind.ALREADY_CLAIMED)
        assertEquals("confirming", CampaignOutcomeKind.CONFIRMING)
        assertEquals("inactive", CampaignOutcomeKind.INACTIVE)
        assertEquals("ineligible", CampaignOutcomeKind.INELIGIBLE)
        assertEquals("failed", CampaignOutcomeKind.FAILED)
        assertEquals("done", CampaignOutcomeKind.DONE)
    }

    @Test
    fun claimLabelJoinsTitleAndAmountOnlyWhenAmountPresent() {
        assertEquals("国庆活动 +100 Credits", campaignClaimLabel("国庆活动", "+100 Credits"))
        assertEquals("国庆活动", campaignClaimLabel("国庆活动", ""))
        // 上游 run_for_account：amount_text 非空时无条件 `format!("{title} {amount_text}")`，
        // 所以空标题会带一个前导空格。经 inspectCampaignPreview 产出的可领活动 title 必非空
        // （campaign_title_of 回退到非空 id），这个输入只可能来自直接构造的 ClaimableCampaign；
        // 这里固定纯函数的上游输出，不擅自改写口径。
        assertEquals(" +100 Credits", claimLabelOf(ClaimableCampaign("c1", "", "+100 Credits")))
        assertEquals("活动", claimLabelOf(ClaimableCampaign("c1", "活动", "")))
    }

    @Test
    fun campaignFlowFromPreviewThroughClaimResultsToSummary() {
        val preview = previewOf(
            """{"campaignId": "c1", "title": "国庆活动", "amount": 100, "unit": "Credits", "status": "claimable", "startsAt": ${now - 10_000}, "endsAt": ${now + 60_000}}""",
            """{"campaignId": "c2", "title": "限时福利", "status": "claimable"}""",
            """{"campaignId": "c3", "title": "已领活动", "status": "claimed"}""",
        )
        val inspection = inspectCampaignPreview(preview, now).getOrThrow()
        assertEquals(listOf("c1", "c2"), inspection.claimable.map { it.id })

        // 两项都返回 claimed → 成功摘要，标题 + 额度成为标签。
        val successes = inspection.claimable.map { outcomeFromClaimResult(it, obj("""{"outcome": "claimed"}""")) }
        val claimed = summarizeClaimOutcomes(successes)
        assertTrue(claimed.success)
        assertEquals("claimed", claimed.outcome)
        assertEquals("限时活动：成功领取 2 项（国庆活动 +100 Credits、限时福利）", claimed.msg)

        // 一项插件回 failed（带原因），另一项请求抛 4xx → 两项失败，原因用全角冒号拼接。
        val failedOutcomes = listOf(
            outcomeFromClaimResult(inspection.claimable[0], obj("""{"outcome": "failed", "message": "风控拦截"}""")),
            outcomeFromClaimError(inspection.claimable[1], 400, "活动已截止"),
        )
        val failed = summarizeClaimOutcomes(failedOutcomes)
        assertEquals("failed", failed.outcome)
        assertEquals(
            "限时活动：领取失败（国庆活动 +100 Credits：风控拦截；限时福利：活动已截止）",
            failed.msg,
        )

        // 一项已领取、一项 5xx → confirming 摘要（outcome=inactive），提示稍后查询。
        val confirmingOutcomes = listOf(
            outcomeFromClaimResult(inspection.claimable[0], obj("""{"outcome": "claimed"}""")),
            outcomeFromClaimError(inspection.claimable[1], 503, "服务暂不可用"),
        )
        val pending = summarizeClaimOutcomes(confirmingOutcomes)
        assertFalse(pending.success)
        assertEquals("inactive", pending.outcome)
        assertEquals("限时活动：已领取 1 项，另有 1 项领取结果待确认，请稍后查询", pending.msg)

        // 预览里只有已领活动时，summarizeNoClaimable 直接给出 done。
        val onlyClaimed = inspectCampaignPreview(
            previewOf("""{"campaignId": "c3", "status": "claimed"}"""),
            now,
        ).getOrThrow()
        assertTrue(onlyClaimed.claimable.isEmpty())
        val done = summarizeNoClaimable(onlyClaimed)
        assertEquals("done", done.outcome)
        assertTrue(done.alreadyCompleted)
        assertEquals("限时活动：当前 1 项活动已领取", done.msg)
        assertNotNull(done.toJson()["msg"])
    }
}
