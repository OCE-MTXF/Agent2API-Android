package com.agent2api.core

import com.agent2api.core.AutoCheckinRules.AutoCheckinSchedule
import com.agent2api.core.AutoCheckinRules.RetryConfig
import com.agent2api.core.AutoCheckinRules.RetryRowFacts
import com.agent2api.core.AutoCheckinRules.Round
import java.time.OffsetDateTime
import kotlinx.serialization.json.JsonArray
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

/**
 * AutoCheckinRules 规格测试。
 *
 * 上游 `auto_checkin/{times,state,retry}.rs` 没有 `#[cfg(test)]` 单测；本类从
 * 1) `checkin_schedules/tests.rs::rolling_until_within_or_before_window_is_randomized_and_stable`
 *    （滚动窗口随机/稳定逻辑）与 `target.rs` 的 parse / plan_entry_key 测试移植断言；
 * 2) 逐条按上游实现语义补齐的边界（整点/跨天/上限/关闭/跨日作废/次数裁剪）。
 */
class AutoCheckinRulesTest {

    private val today = "2026-12-27"
    private val at0800 = ms("2026-12-27T08:00:00+08:00")
    private val at1001 = ms("2026-12-27T10:01:00+08:00")
    private val at1020 = ms("2026-12-27T10:20:00+08:00")
    private val tomorrow0001 = ms("2026-12-28T00:01:00+08:00")
    private val tomorrow0020 = ms("2026-12-28T00:20:00+08:00")

    private fun ms(iso: String): Long = OffsetDateTime.parse(iso).toInstant().toEpochMilli()

    private fun obj(vararg pairs: Pair<String, JsonElement>): JsonObject = JsonObject(mapOf(*pairs))

    private fun str(value: String): JsonElement = JsonPrimitive(value)

    private fun num(value: Long): JsonElement = JsonPrimitive(value)

    private fun arr(vararg items: JsonElement): JsonArray = JsonArray(items.toList())

    // ─── 时刻归一化 / 解析 / 格式化 ────────────────────────────────────

    @Test
    fun normalizeTimeTrimsAndPadsLikeUpstream() {
        assertEquals("00:01", AutoCheckinRules.normalizeTime(JsonPrimitive("0:1")))
        assertEquals("09:05", AutoCheckinRules.normalizeTime(JsonPrimitive(" 9:05 ")))
        assertEquals("23:59", AutoCheckinRules.normalizeTime(JsonPrimitive("23:59")))
        assertEquals("00:00", AutoCheckinRules.normalizeTime(JsonPrimitive("0:0")))
        assertEquals("00:00", AutoCheckinRules.normalizeTime(JsonPrimitive("00:00")))
        assertNull(AutoCheckinRules.normalizeTimeError(JsonPrimitive("00:00")))
    }

    @Test
    fun normalizeTimeRejectsBadFormatBeforeRange() {
        val formatCases = listOf("", "  ", "abc", "12", "123:00", "12:5:3", "12:", ":05", "1:234", "-1:00", "12:3 0", "１２:００")
        for (text in formatCases) {
            assertNull("expected null for '$text'", AutoCheckinRules.normalizeTime(JsonPrimitive(text)))
            assertEquals(
                "format error for '$text'",
                AutoCheckinRules.TIME_FORMAT_ERROR,
                AutoCheckinRules.normalizeTimeError(JsonPrimitive(text)),
            )
        }
        // 格式合法但超范围 → 范围错误
        assertEquals(AutoCheckinRules.TIME_RANGE_ERROR, AutoCheckinRules.normalizeTimeError(JsonPrimitive("24:00")))
        assertEquals(AutoCheckinRules.TIME_RANGE_ERROR, AutoCheckinRules.normalizeTimeError(JsonPrimitive("23:60")))
        assertEquals(AutoCheckinRules.TIME_RANGE_ERROR, AutoCheckinRules.normalizeTimeError(JsonPrimitive(" 99:59 ")))
        assertNull(AutoCheckinRules.normalizeTime(JsonPrimitive("24:00")))
        assertNull(AutoCheckinRules.normalizeTime(JsonPrimitive("23:60")))
    }

    @Test
    fun normalizeTimeUsesJsTextCoercionForNonStrings() {
        // 缺省 / JsonNull → "" → 格式错误
        assertEquals(AutoCheckinRules.TIME_FORMAT_ERROR, AutoCheckinRules.normalizeTimeError(null))
        assertEquals(AutoCheckinRules.TIME_FORMAT_ERROR, AutoCheckinRules.normalizeTimeError(JsonNull))
        // number / boolean → 字面量 → 无冒号 → 格式错误
        assertEquals(AutoCheckinRules.TIME_FORMAT_ERROR, AutoCheckinRules.normalizeTimeError(JsonPrimitive(930)))
        assertEquals(AutoCheckinRules.TIME_FORMAT_ERROR, AutoCheckinRules.normalizeTimeError(JsonPrimitive(true)))
        // object → "[object Object]" → 格式错误
        assertEquals(AutoCheckinRules.TIME_FORMAT_ERROR, AutoCheckinRules.normalizeTimeError(JsonObject(emptyMap())))
        // array → 元素按 "," 连接：["12","30"] → "12,30" 不是冒号 → 格式错误
        assertEquals(
            AutoCheckinRules.TIME_FORMAT_ERROR,
            AutoCheckinRules.normalizeTimeError(JsonArray(listOf(JsonPrimitive("12"), JsonPrimitive("30")))),
        )
        assertNull(AutoCheckinRules.normalizeTime(null))
        // 字符串数组含冒号但拼接结果不是 HH:MM
        assertNull(AutoCheckinRules.normalizeTime(JsonArray(listOf(JsonPrimitive("12"), JsonPrimitive("30:00")))))
        assertNull(AutoCheckinRules.normalizeTimeText(null))
        assertEquals("00:01", AutoCheckinRules.normalizeTimeText("0:1"))
    }

    @Test
    fun timeMinutesAndFormatMinutesBoundaries() {
        assertEquals(1, AutoCheckinRules.timeMinutes("00:01"))
        assertEquals(0, AutoCheckinRules.timeMinutes("0:0"))
        assertEquals(1439, AutoCheckinRules.timeMinutes("23:59"))
        assertEquals(601, AutoCheckinRules.timeMinutes("10:01"))
        assertNull(AutoCheckinRules.timeMinutes("24:00"))
        assertNull(AutoCheckinRules.timeMinutes("bad"))

        assertEquals("00:00", AutoCheckinRules.formatMinutes(0))
        assertEquals("00:01", AutoCheckinRules.formatMinutes(1))
        assertEquals("23:59", AutoCheckinRules.formatMinutes(1439))
        assertEquals("00:00", AutoCheckinRules.formatMinutes(1440))
        assertEquals("01:00", AutoCheckinRules.formatMinutes(1500))
        assertEquals("23:59", AutoCheckinRules.formatMinutes(-1))
        assertEquals("22:59", AutoCheckinRules.formatMinutes(-61))
    }

    @Test
    fun validRangeAndEndWithSpread() {
        assertTrue(AutoCheckinRules.validRange("00:01", "00:10"))
        assertTrue(AutoCheckinRules.validRange("00:10", "00:10"))
        assertTrue(AutoCheckinRules.validRange("0:1", "0:10"))
        assertFalse(AutoCheckinRules.validRange("00:10", "00:01"))
        assertFalse(AutoCheckinRules.validRange("24:00", "00:10"))
        assertFalse(AutoCheckinRules.validRange("00:01", "00:10:00"))

        assertEquals("00:10", AutoCheckinRules.endWithSpread("00:01", 9))
        assertEquals("00:01", AutoCheckinRules.endWithSpread("00:01", 0))
        assertEquals("00:01", AutoCheckinRules.endWithSpread("00:01", -5))
        assertEquals("23:59", AutoCheckinRules.endWithSpread("23:55", 9))
        assertEquals("23:59", AutoCheckinRules.endWithSpread("23:59", 60))
        assertEquals("00:06", AutoCheckinRules.endWithSpread("bad", 5))
        assertEquals("10:10", AutoCheckinRules.defaultTimeEnd("10:01"))
    }

    @Test
    fun normalizeRetryTimeRules() {
        // 缺失 → 缺省；空白字符串 → ""（关闭）；其余归一化，非法回落缺省
        assertEquals("00:10", AutoCheckinRules.normalizeRetryTime(null))
        assertEquals("", AutoCheckinRules.normalizeRetryTime(JsonPrimitive("")))
        assertEquals("", AutoCheckinRules.normalizeRetryTime(JsonPrimitive("   ")))
        assertEquals("09:05", AutoCheckinRules.normalizeRetryTime(JsonPrimitive("9:05")))
        assertEquals("00:00", AutoCheckinRules.normalizeRetryTime(JsonPrimitive("00:00")))
        assertEquals("00:10", AutoCheckinRules.normalizeRetryTime(JsonPrimitive("25:00")))
        assertEquals("00:10", AutoCheckinRules.normalizeRetryTime(JsonPrimitive("bad")))
        assertEquals("00:10", AutoCheckinRules.normalizeRetryTime(JsonPrimitive(12)))
        assertEquals("00:10", AutoCheckinRules.normalizeRetryTime(JsonNull))
        assertEquals("00:10", AutoCheckinRules.normalizeRetryTime(JsonObject(emptyMap())))
    }

    @Test
    fun normalizeOverridesKeepsKnownOnlyAndEmptyMeansClear() {
        val known = listOf("qoder", "lobsterai", "num", "nullp", "arr")
        val input = obj(
            "qoder" to str(" 9:05 "),
            "lobsterai" to str(""),
            "unknown" to str("10:00"),
            "bad" to str("xx"),
            "num" to num(12),
            "nullp" to JsonNull,
            "arr" to arr(str("10:00")),
        )
        // 非字符串值按「空串 = 撤掉覆盖」保留（与未知 provider 丢弃不同）
        assertEquals(
            mapOf("lobsterai" to "", "num" to "", "nullp" to "", "arr" to "", "qoder" to "09:05"),
            AutoCheckinRules.normalizeOverrides(input, known),
        )
        // 只保留 known 里的 id
        assertEquals(
            mapOf("qoder" to "09:05"),
            AutoCheckinRules.normalizeOverrides(input, listOf("qoder")),
        )
        // 非对象 / null / 空 known
        assertTrue(AutoCheckinRules.normalizeOverrides(JsonPrimitive("x"), known).isEmpty())
        assertTrue(AutoCheckinRules.normalizeOverrides(null, known).isEmpty())
        assertTrue(AutoCheckinRules.normalizeOverrides(JsonArray(emptyList()), known).isEmpty())
        assertTrue(AutoCheckinRules.normalizeOverrides(input, emptyList()).isEmpty())
        // 合法值取归一化结果（trim + 补零）
        assertEquals(
            mapOf("qoder" to "23:59"),
            AutoCheckinRules.normalizeOverrides(obj("qoder" to str(" 23:59 ")), known),
        )
    }

    @Test
    fun spreadMinutesFallsBackToDefaultEndpoints() {
        assertEquals(9, AutoCheckinRules.spreadMinutes(AutoCheckinSchedule()))
        assertEquals(9, AutoCheckinRules.spreadMinutes(AutoCheckinSchedule(timeEnd = "bad")))
        assertEquals(29, AutoCheckinRules.spreadMinutes(AutoCheckinSchedule(time = "bad", timeEnd = "00:30")))
        assertEquals(0, AutoCheckinRules.spreadMinutes(AutoCheckinSchedule(time = "00:10", timeEnd = "00:01")))
        assertEquals(20, AutoCheckinRules.spreadMinutes(AutoCheckinSchedule(time = "00:01", timeEnd = "00:21")))
    }

    // ─── provider 标识 / 专属时刻 / 生效时刻 ───────────────────────────

    @Test
    fun targetHelpersMatchUpstreamTargetTests() {
        assertTrue(AutoCheckinRules.isCampaign("campaign:qoder"))
        assertFalse(AutoCheckinRules.isCampaign("qoder"))
        assertEquals("qoder", AutoCheckinRules.providerId("campaign:qoder"))
        assertEquals("qoder", AutoCheckinRules.providerId("qoder"))
        assertEquals("campaign:qoder", AutoCheckinRules.campaignKey("qoder"))
        assertEquals("acc-1", AutoCheckinRules.planEntryKey("qoder", "acc-1"))
        assertEquals("campaign:acc-1", AutoCheckinRules.planEntryKey("campaign:qoder", "acc-1"))
        assertEquals(true to "acc-1", AutoCheckinRules.parsePlanEntryKey("campaign:acc-1"))
        assertEquals(false to "acc-1", AutoCheckinRules.parsePlanEntryKey("acc-1"))
    }

    @Test
    fun builtinProviderTimesTable() {
        assertEquals(
            listOf("qoder" to "10:01", "qoder-intl" to "10:01"),
            AutoCheckinRules.PROVIDER_TIMES,
        )
        assertEquals("10:01", AutoCheckinRules.providerTime("qoder"))
        assertEquals("10:01", AutoCheckinRules.providerTime("qoder-intl"))
        assertNull(AutoCheckinRules.providerTime("lobsterai"))
        assertNull(AutoCheckinRules.providerTime("campaign:qoder"))
    }

    @Test
    fun declaredTimeCampaignAndPluginRules() {
        // 限时活动从不套用内置专属时刻
        assertNull(AutoCheckinRules.declaredTime("campaign:qoder"))
        assertNull(AutoCheckinRules.declaredTime("campaign:qoder", pluginDeclaredTime = "08:00"))
        // 无 tasks.v1 能力 → 内置表
        assertEquals("10:01", AutoCheckinRules.declaredTime("qoder"))
        assertEquals("10:01", AutoCheckinRules.declaredTime("qoder-intl", null, false))
        // 有 tasks.v1 能力但插件未声明 → null（跟随条目时刻）
        assertNull(AutoCheckinRules.declaredTime("qoder", null, true))
        assertNull(AutoCheckinRules.declaredTime("plugin-x", null, true))
        // 插件声明优先
        assertEquals("08:30", AutoCheckinRules.declaredTime("plugin-x", "08:30", true))
        assertEquals("08:30", AutoCheckinRules.declaredTime("qoder", "08:30", true))
        assertNull(AutoCheckinRules.declaredTime("campaign:qoder", "08:30", false))
    }

    @Test
    fun effectiveTimeThreeTierOrder() {
        val schedule = AutoCheckinSchedule(
            time = "00:01",
            providerTimes = mapOf("qoder" to "09:00", "lobsterai" to ""),
        )
        // 条目覆盖 > 内置专属 > 条目自身 time
        assertEquals("09:00", AutoCheckinRules.effectiveTime(schedule, "qoder"))
        assertEquals("10:01", AutoCheckinRules.effectiveTime(schedule, "qoder-intl"))
        assertEquals("00:01", AutoCheckinRules.effectiveTime(schedule, "lobsterai"))
        assertEquals("00:01", AutoCheckinRules.effectiveTime(schedule, "campaign:qoder"))
        assertEquals("00:01", AutoCheckinRules.effectiveTime(schedule, "unknown"))
        // 自定义声明时刻（插件层注入）
        assertEquals(
            "08:30",
            AutoCheckinRules.effectiveTime(schedule, "plugin-x") { if (it == "plugin-x") "08:30" else null },
        )
        assertEquals(
            "11:11",
            AutoCheckinRules.effectiveTime(schedule, "qoder-intl") { if (it == "qoder-intl") "11:11" else null },
        )
        // 覆盖为空串时回落到声明时刻；lambda 返回 null 时回落到条目 time
        assertEquals("00:01", AutoCheckinRules.effectiveTime(schedule, "lobsterai") { null })
    }

    @Test
    fun effectiveEndAndProviderWindow() {
        val schedule = AutoCheckinSchedule(providers = listOf("qoder", "lobsterai"))
        assertEquals("10:10", AutoCheckinRules.effectiveEnd(schedule, "qoder"))
        assertEquals("00:10", AutoCheckinRules.effectiveEnd(schedule, "lobsterai"))
        assertEquals(
            ms("2026-12-27T10:01:00+08:00") to ms("2026-12-27T10:10:00+08:00"),
            AutoCheckinRules.providerWindow(schedule, "qoder", at0800),
        )
        // 覆盖时刻 + 条目 spread（00:01–00:10 = 9 分钟）
        val overridden = schedule.copy(providerTimes = mapOf("qoder" to "08:00"))
        assertEquals(
            ms("2026-12-27T08:00:00+08:00") to ms("2026-12-27T08:09:00+08:00"),
            AutoCheckinRules.providerWindow(overridden, "qoder", at0800),
        )
        // 23:55 + spread 9 封顶 23:59；非法时刻整窗为 null
        val late = AutoCheckinSchedule(time = "23:55", timeEnd = "23:59", providerTimes = mapOf("qoder" to "23:55"))
        assertEquals(ms("2026-12-27T23:59:00+08:00"), AutoCheckinRules.providerWindow(late, "qoder", at0800)?.second)
        assertNull(AutoCheckinRules.providerWindow(late.copy(providerTimes = mapOf("qoder" to "bad")), "qoder", at0800))
    }

    // ─── 北京时间 / 本地日期 ───────────────────────────────────────────

    @Test
    fun beijingDateKeyAndDayStartBoundaries() {
        val dayStart = ms("2026-12-27T00:00:00+08:00")
        assertEquals("2026-12-27", AutoCheckinRules.beijingDateKey(dayStart))
        assertEquals("2026-12-26", AutoCheckinRules.beijingDateKey(dayStart - 1))
        assertEquals("2026-12-27", AutoCheckinRules.beijingDateKey(ms("2026-12-27T23:59:59+08:00")))
        assertEquals("2026-12-28", AutoCheckinRules.beijingDateKey(ms("2026-12-28T00:00:00+08:00")))
        // UTC 16:00 已是北京次日 00:00
        assertEquals("2026-12-27", AutoCheckinRules.beijingDateKey(ms("2026-12-26T16:00:00Z")))
        assertEquals("2026-12-28", AutoCheckinRules.beijingDateKey(ms("2026-12-27T16:00:00Z")))
        assertEquals(dayStart, AutoCheckinRules.beijingDayStartMs(ms("2026-12-27T15:00:00+08:00")))
        assertEquals(86_400_000L, AutoCheckinRules.beijingDayStartMs(dayStart + 86_400_000L) - dayStart)
    }

    @Test
    fun todayAtMsAndTimePassedBoundaries() {
        assertEquals(ms("2026-12-27T00:01:00+08:00"), AutoCheckinRules.todayAtMs("00:01", at0800))
        assertEquals(ms("2026-12-27T10:01:00+08:00"), AutoCheckinRules.todayAtMs("10:01", ms("2026-12-27T23:59:59+08:00")))
        assertNull(AutoCheckinRules.todayAtMs("24:00", at0800))
        assertNull(AutoCheckinRules.todayAtMs("bad", at0800))

        // 恰好到点算已到
        assertTrue(AutoCheckinRules.timePassed("08:00", at0800))
        assertFalse(AutoCheckinRules.timePassed("08:01", at0800))
        assertTrue(AutoCheckinRules.timePassed("00:00", ms("2026-12-27T00:00:00+08:00")))
        // 非法时刻按「没到」处理（宁可晚签不早撞）
        assertFalse(AutoCheckinRules.timePassed("bad", at0800))
    }

    // ─── 逐家完成状态 / 到期集合 ──────────────────────────────────────

    @Test
    fun mainFiredPrecedence() {
        // 1) 当天账号计划存在：以计划里是否还有未尝试账号为准
        val withPlan = AutoCheckinSchedule(
            providers = listOf("qoder", "lobsterai"),
            lastFiredDate = today,
            lastFiredProviders = mapOf("qoder" to today, "lobsterai" to today),
            accountPlanDate = today,
            accountPlanPendingProviders = setOf("qoder"),
        )
        assertFalse("qoder still pending in today's plan", AutoCheckinRules.mainFired(withPlan, "qoder", today))
        assertTrue("lobsterai absent from pending set", AutoCheckinRules.mainFired(withPlan, "lobsterai", today))
        // 计划日期不是今天 → 计划分支不参与
        val stalePlan = withPlan.copy(accountPlanDate = "2026-12-26")
        assertTrue(AutoCheckinRules.mainFired(stalePlan, "qoder", today))
        assertTrue(AutoCheckinRules.mainFired(stalePlan, "lobsterai", today))
        // 2) 逐家标记非空 → 只认该家的标记
        val perProvider = AutoCheckinSchedule(
            lastFiredProviders = mapOf("qoder" to today, "lobsterai" to "2026-12-26"),
            lastFiredDate = today,
        )
        assertTrue(AutoCheckinRules.mainFired(perProvider, "qoder", today))
        assertFalse(AutoCheckinRules.mainFired(perProvider, "lobsterai", today))
        assertFalse(AutoCheckinRules.mainFired(perProvider, "new-provider", today))
        // 3) 逐家标记为空 → 旧条目只有 lastFiredDate
        val legacy = AutoCheckinSchedule(lastFiredDate = today)
        assertTrue(AutoCheckinRules.mainFired(legacy, "qoder", today))
        assertFalse(AutoCheckinRules.mainFired(legacy, "qoder", "2026-12-26"))
        assertFalse(AutoCheckinRules.mainFired(AutoCheckinSchedule(lastFiredDate = "2026-12-26"), "qoder", today))
        assertFalse(AutoCheckinRules.mainFired(AutoCheckinSchedule(), "qoder", today))
    }

    @Test
    fun duePendingAndOverdueProviders() {
        val schedule = AutoCheckinSchedule(
            providers = listOf("qoder", "lobsterai", "qoder-intl"),
        )
        // 08:00：00:01 的 lobsterai 到点；10:01 的 Qoder 还在等窗口
        assertEquals(listOf("lobsterai"), AutoCheckinRules.dueProviders(schedule, at0800, today))
        assertEquals(listOf("lobsterai"), AutoCheckinRules.overdueProviders(schedule, at0800, today))
        assertEquals(
            listOf("qoder", "lobsterai", "qoder-intl"),
            AutoCheckinRules.pendingProviders(schedule, today),
        )
        // 10:00:59 仍差一点；10:01 整到点
        assertEquals(
            listOf("lobsterai"),
            AutoCheckinRules.dueProviders(schedule, ms("2026-12-27T10:00:59+08:00"), today),
        )
        assertEquals(
            listOf("qoder", "lobsterai", "qoder-intl"),
            AutoCheckinRules.dueProviders(schedule, at1001, today),
        )
        // 已跑过的家不再到期
        val partlyFired = schedule.copy(lastFiredProviders = mapOf("lobsterai" to today))
        assertEquals(
            listOf("qoder", "qoder-intl"),
            AutoCheckinRules.dueProviders(partlyFired, at1001, today),
        )
        assertEquals(listOf("qoder", "qoder-intl"), AutoCheckinRules.pendingProviders(partlyFired, today))
        // 全部跑完
        val allFired = schedule.copy(
            lastFiredProviders = mapOf("qoder" to today, "lobsterai" to today, "qoder-intl" to today),
        )
        assertTrue(AutoCheckinRules.dueProviders(allFired, at1001, today).isEmpty())
        assertTrue(AutoCheckinRules.pendingProviders(allFired, today).isEmpty())
    }

    @Test
    fun dueProvidersHonoursOverrideAndDeclaredTimeLambda() {
        val schedule = AutoCheckinSchedule(
            providers = listOf("qoder", "lobsterai"),
            providerTimes = mapOf("qoder" to "09:00"),
        )
        assertEquals(
            listOf("qoder", "lobsterai"),
            AutoCheckinRules.dueProviders(schedule, ms("2026-12-27T09:00:00+08:00"), today),
        )
        // 插件声明时刻参与到期判定：lobsterai 08:30 到点即到期；qoder 仍按条目覆盖 09:00（未到点）
        assertEquals(
            listOf("lobsterai"),
            AutoCheckinRules.dueProviders(schedule, ms("2026-12-27T08:30:00+08:00"), today) { if (it == "lobsterai") "08:30" else null },
        )
        // 自定义声明覆写掉内置 10:01
        assertEquals(
            emptyList<String>(),
            AutoCheckinRules.dueProviders(
                AutoCheckinSchedule(providers = listOf("qoder")),
                at0800,
                today,
            ) { if (it == "qoder") "23:00" else null },
        )
    }

    // ─── 补签时刻 / 补签轮 ────────────────────────────────────────────

    @Test
    fun providerRetryTimeComputationAndDisable() {
        val schedule = AutoCheckinSchedule(providers = listOf("qoder", "lobsterai"))
        // 普通平台：max(00:10, 00:10+10)=00:20；Qoder：max(00:10, 10:10+10)=10:20
        assertEquals("00:20", AutoCheckinRules.providerRetryTime(schedule, "lobsterai"))
        assertEquals("10:20", AutoCheckinRules.providerRetryTime(schedule, "qoder"))
        // 间隔为 0（关掉等待重试）时补签仍至少等 1 分钟
        val gapOff = schedule.copy(retryGapMinutes = 0)
        assertEquals("00:11", AutoCheckinRules.providerRetryTime(gapOff, "lobsterai"))
        assertEquals("10:11", AutoCheckinRules.providerRetryTime(gapOff, "qoder"))
        // retryTime 为空 = 关补签
        assertNull(AutoCheckinRules.providerRetryTime(schedule.copy(retryTime = ""), "lobsterai"))
        // retryTime 非法 → None
        assertNull(AutoCheckinRules.providerRetryTime(schedule.copy(retryTime = "xx:yy"), "lobsterai"))
        // 配置的补签时刻晚于「区间结束+间隔」时取配置（Qoder 主轮区间结束 10:10 + 10 = 10:20）
        val lateRetry = schedule.copy(retryTime = "09:00", retryGapMinutes = 10)
        assertEquals("10:20", AutoCheckinRules.providerRetryTime(lateRetry, "qoder"))
        assertEquals("09:00", AutoCheckinRules.providerRetryTime(lateRetry, "lobsterai"))
        // 超过当天 → 取消当天补签
        val lateWindow = schedule.copy(
            time = "23:00",
            timeEnd = "23:59",
            providerTimes = mapOf("qoder" to "23:51"),
            retryGapMinutes = 1,
        )
        assertNull(AutoCheckinRules.providerRetryTime(lateWindow, "qoder"))
        // 自定义声明时刻参与补签点计算
        assertEquals(
            "11:20",
            AutoCheckinRules.providerRetryTime(schedule, "qoder-intl") { if (it == "qoder-intl") "11:01" else null },
        )
    }

    @Test
    fun retryDueProvidersGates() {
        val firedBoth = AutoCheckinSchedule(
            providers = listOf("qoder", "lobsterai"),
            lastFiredProviders = mapOf("qoder" to today, "lobsterai" to today),
        )
        // 00:19:59 未到 00:20
        assertTrue(
            AutoCheckinRules.retryDueProviders(firedBoth, ms("2026-12-27T00:19:59+08:00"), today).isEmpty(),
        )
        // 00:20 恰好到点 → 只补 lobsterai
        assertEquals(
            listOf("lobsterai"),
            AutoCheckinRules.retryDueProviders(firedBoth, ms("2026-12-27T00:20:00+08:00"), today),
        )
        // 10:20 两家都到点
        assertEquals(
            listOf("qoder", "lobsterai"),
            AutoCheckinRules.retryDueProviders(firedBoth, at1020, today),
        )
        // 今天已补过的不再补
        val retriedLobster = firedBoth.copy(lastRetriedProviders = mapOf("lobsterai" to today))
        assertEquals(listOf("qoder"), AutoCheckinRules.retryDueProviders(retriedLobster, at1020, today))
        // 主轮还没跑过的家不补（即使补签时刻已到）
        val onlyLobsterFired = firedBoth.copy(lastFiredProviders = mapOf("lobsterai" to today))
        assertEquals(listOf("lobsterai"), AutoCheckinRules.retryDueProviders(onlyLobsterFired, at1020, today))
        // 补签关闭
        assertTrue(
            AutoCheckinRules.retryDueProviders(firedBoth.copy(retryTime = ""), at1020, today).isEmpty(),
        )
        // 服务不可用过滤 + 活动 id 归一化（campaign:qoder → 查 qoder 服务）
        val campaign = AutoCheckinSchedule(
            providers = listOf("campaign:qoder", "lobsterai"),
            lastFiredProviders = mapOf("campaign:qoder" to today, "lobsterai" to today),
        )
        assertEquals(
            listOf("campaign:qoder"),
            AutoCheckinRules.retryDueProviders(
                campaign,
                ms("2026-12-27T00:20:00+08:00"),
                today,
                servesProvider = { it == "qoder" },
            ),
        )
    }

    // ─── 下次执行时刻 ─────────────────────────────────────────────────

    @Test
    fun nextOccurrenceBoundaries() {
        assertEquals(at1001, AutoCheckinRules.nextOccurrence("10:01", false, at0800))
        // 已跑过 → 明天
        assertEquals(ms("2026-12-28T10:01:00+08:00"), AutoCheckinRules.nextOccurrence("10:01", true, at0800))
        // 恰好到点视为已过 → 明天
        assertEquals(ms("2026-12-28T10:01:00+08:00"), AutoCheckinRules.nextOccurrence("10:01", false, at1001))
        // 已过 → 明天
        assertEquals(
            ms("2026-12-28T00:01:00+08:00"),
            AutoCheckinRules.nextOccurrence("00:01", false, at0800),
        )
        // 非法时刻 → null
        assertNull(AutoCheckinRules.nextOccurrence("25:00", false, at0800))
    }

    @Test
    fun nextRunAtPicksEarliestAcrossMainAndRetry() {
        val schedule = AutoCheckinSchedule(providers = listOf("lobsterai", "qoder"))
        // 08:00：lobsterai 已过点 → 明天；qoder 未到 → 今天 10:01；补签 lobsterai 因主轮未跑跳过
        assertEquals(at1001, AutoCheckinRules.nextRunAt(schedule, at0800, today))
        // 10:05 两家都已跑：补签轮 lobsterai 已到点且今天未补 → 就是现在
        val at1005 = ms("2026-12-27T10:05:00+08:00")
        val firedBoth = schedule.copy(lastFiredProviders = mapOf("lobsterai" to today, "qoder" to today))
        assertEquals(at1005, AutoCheckinRules.nextRunAt(firedBoth, at1005, today))
        // 关闭补签 → 明天 00:01（早于明天 10:01）
        assertEquals(tomorrow0001, AutoCheckinRules.nextRunAt(firedBoth.copy(retryTime = ""), at1005, today))
        // 无 serving 平台 → null
        assertNull(AutoCheckinRules.nextRunAt(firedBoth.copy(retryTime = ""), at1005, today, servesProvider = { false }))
    }

    @Test
    fun nextRunAtHonoursTodayAccountPlan() {
        // 计划里 qoder 还有未尝试账号，planNextAt=09:30：主轮循环跳过 qoder；
        // 关闭补签以隔离计划分支 → 最早 09:30
        val planSchedule = AutoCheckinSchedule(
            providers = listOf("lobsterai", "qoder"),
            retryTime = "",
            lastFiredProviders = mapOf("lobsterai" to today),
            accountPlanDate = today,
            accountPlanPendingProviders = setOf("qoder"),
        )
        val planAt0930 = ms("2026-12-27T09:30:00+08:00")
        assertEquals(planAt0930, AutoCheckinRules.nextRunAt(planSchedule, at0800, today, planNextAt = planAt0930))
        // planNextAt 已过 → 不小于 now
        assertEquals(
            at0800,
            AutoCheckinRules.nextRunAt(
                planSchedule,
                at0800,
                today,
                planNextAt = ms("2026-12-27T07:30:00+08:00"),
            ),
        )
        // 计划里的 pending 为空（全部已跑）→ 计划时刻仍参与
        val pendingDone = planSchedule.copy(accountPlanPendingProviders = emptySet())
        assertEquals(planAt0930, AutoCheckinRules.nextRunAt(pendingDone, at0800, today, planNextAt = planAt0930))
        // 计划日期是昨天 → planNextAt 被忽略，回落到逐家计算（qoder 今天 10:01 未到）
        val stalePlan = planSchedule.copy(accountPlanDate = "2026-12-26")
        assertEquals(at1001, AutoCheckinRules.nextRunAt(stalePlan, at0800, today, planNextAt = planAt0930))
        // 计划日期今天但没有 planNextAt → 不回传计划时刻，仍由逐家决定（lobsterai 已跑→明天；qoder 在计划里→跳过）
        assertEquals(
            tomorrow0001,
            AutoCheckinRules.nextRunAt(planSchedule, at0800, today, planNextAt = null),
        )
    }

    @Test
    fun nextRunAtServesFilterUsesProviderId() {
        val schedule = AutoCheckinSchedule(
            providers = listOf("campaign:foo", "lobsterai"),
            retryTime = "",
        )
        // 只服务 foo：campaign:foo 视作普通 00:01 时刻（活动不走专属/声明时刻），已过 → 明天
        assertEquals(
            tomorrow0001,
            AutoCheckinRules.nextRunAt(schedule, at0800, today, servesProvider = { it == "foo" }),
        )
        // 只服务 lobsterai：campaign:foo 被跳过，lobsterai 明天 00:01，结果相同；换成 23:00 区分
        val late = schedule.copy(providers = listOf("campaign:foo", "lobsterai"), time = "23:00", timeEnd = "23:59")
        val lateSchedule = late.copy(providers = listOf("campaign:foo", "lobsterai"))
        assertEquals(
            ms("2026-12-27T23:00:00+08:00"),
            AutoCheckinRules.nextRunAt(lateSchedule, at0800, today, servesProvider = { it == "foo" }),
        )
        assertEquals(
            ms("2026-12-27T23:00:00+08:00"),
            AutoCheckinRules.nextRunAt(lateSchedule, at0800, today, servesProvider = { it == "lobsterai" }),
        )
    }

    @Test
    fun retryNextAtBranches() {
        val schedule = AutoCheckinSchedule(providers = listOf("lobsterai"))
        val fired = schedule.copy(lastFiredProviders = mapOf("lobsterai" to today))
        // 关闭补签 → null
        assertNull(AutoCheckinRules.retryNextAt(fired.copy(retryTime = ""), at0800, today))
        // 主轮未跑、补签点已过（00:20 <= 08:00）→ 跳过该家 → null
        assertNull(AutoCheckinRules.retryNextAt(schedule, at0800, today))
        // 主轮已跑、补签点已过、今天未补 → 就是现在
        val at0030 = ms("2026-12-27T00:30:00+08:00")
        assertEquals(at0030, AutoCheckinRules.retryNextAt(fired, at0030, today))
        // 今天已补过 → 明天同一时刻
        assertEquals(
            tomorrow0020,
            AutoCheckinRules.retryNextAt(fired.copy(lastRetriedProviders = mapOf("lobsterai" to today)), at0030, today),
        )
        // 主轮未跑但补签点在未来（Qoder 08:00 看 10:20）→ 仍报今天 10:20
        val qoderOnly = AutoCheckinSchedule(providers = listOf("qoder"))
        assertEquals(at1020, AutoCheckinRules.retryNextAt(qoderOnly, at0800, today))
        // 多家中取最早：qoder 已到点未补 → now；lobsterai 已补过 → 明天
        val multi = AutoCheckinSchedule(providers = listOf("lobsterai", "qoder"))
        val at1030 = ms("2026-12-27T10:30:00+08:00")
        assertEquals(
            at1030,
            AutoCheckinRules.retryNextAt(
                multi.copy(
                    lastFiredProviders = mapOf("lobsterai" to today, "qoder" to today),
                    lastRetriedProviders = mapOf("lobsterai" to today),
                ),
                at1030,
                today,
            ),
        )
        // 间隔 0 → 补签仍等 1 分钟：00:10 看 lobsterai 的 00:11
        val gapOff = fired.copy(retryGapMinutes = 0)
        val at0010 = ms("2026-12-27T00:10:00+08:00")
        assertEquals(ms("2026-12-27T00:11:00+08:00"), AutoCheckinRules.retryNextAt(gapOff, at0010, today))
        // 服务不可用 → null
        assertNull(AutoCheckinRules.retryNextAt(fired, at0030, today, servesProvider = { false }))
    }

    // ─── 随机 / 每日计划时刻 ──────────────────────────────────────────

    @Test
    fun randomTimeUsesInjectedRandomModuloSlots() {
        assertEquals(1000L, AutoCheckinRules.randomTime(1000L, 1009L, 0uL))
        assertEquals(1009L, AutoCheckinRules.randomTime(1000L, 1009L, 9uL))
        // 10 个槽位，随机数 10 回绕到起点
        assertEquals(1000L, AutoCheckinRules.randomTime(1000L, 1009L, 10uL))
        // 单槽位
        assertEquals(5L, AutoCheckinRules.randomTime(5L, 5L, 123uL))
        // end < start → 按单槽位取 start
        assertEquals(10L, AutoCheckinRules.randomTime(10L, 5L, 3uL))
        // ULong 最大值 mod 10 = 5
        assertEquals(5L, AutoCheckinRules.randomTime(0L, 9L, ULong.MAX_VALUE))
        // 随机源 lambda 只调用一次
        var calls = 0
        assertEquals(1005L, AutoCheckinRules.randomTime(1000L, 1009L) { calls += 1; 5uL })
        assertEquals(1, calls)
    }

    @Test
    fun planAtDailyWindowRandomAndStability() {
        val ws = ms("2026-12-27T00:01:00+08:00")
        val we = ms("2026-12-27T00:10:00+08:00")
        val now = ms("2026-12-27T00:00:30+08:00")
        val span = (we - ws).toInt() // 540000 ms → 540001 槽位
        // 随机 0 → 下界 = max(start, min(now, end)) = start
        assertEquals(ws, AutoCheckinRules.planAt(ws, we, now, 0uL))
        // 随机 span → end
        assertEquals(we, AutoCheckinRules.planAt(ws, we, now, span.toULong()))
        // 随机 span+1 → 回绕到 start
        assertEquals(ws, AutoCheckinRules.planAt(ws, we, now, (span + 1).toULong()))

        // now 落在窗口中部：下界抬到 now，随机 0 → now
        val midNow = ms("2026-12-27T00:05:00+08:00")
        assertEquals(midNow, AutoCheckinRules.planAt(ws, we, midNow, 0uL))
        val remaining = (we - midNow).toInt()
        assertEquals(we, AutoCheckinRules.planAt(ws, we, midNow, remaining.toULong()))
        // now 已过窗口 → 下界 = end，只会落在 end
        val after = ms("2026-12-27T00:30:00+08:00")
        assertEquals(we, AutoCheckinRules.planAt(ws, we, after, 0uL))
        assertEquals(we, AutoCheckinRules.planAt(ws, we, after, 123uL))

        // completed → 固定窗口起点
        assertEquals(ws, AutoCheckinRules.planAt(ws, we, now, 0uL, completed = true))
        assertEquals(ws, AutoCheckinRules.planAt(ws, we, midNow, 0uL, completed = true))

        // 已存在的计划：窗口未变且在窗口内 → 保持不重抽；窗口变了 → 重抽
        val existing = ms("2026-12-27T00:07:00+08:00")
        assertEquals(existing, AutoCheckinRules.planAt(ws, we, now, 0uL, existingAtMs = existing))
        assertEquals(ws, AutoCheckinRules.planAt(ws, we, now, 0uL, existingAtMs = existing, windowChanged = true))
        // 已尝试（attempted）→ 无条件保持原时刻（即便窗口变化/原时刻在窗口外）
        assertEquals(
            existing,
            AutoCheckinRules.planAt(ws, we, after, 0uL, existingAtMs = existing, existingAttempted = true, windowChanged = true),
        )
        val outside = we + 5_000L
        assertEquals(
            outside,
            AutoCheckinRules.planAt(ws, we, after, 0uL, existingAtMs = outside, existingAttempted = true, windowChanged = true),
        )
        // provider 不匹配 / 原时刻不在窗口内 → 忽略旧计划并重抽
        assertEquals(ws, AutoCheckinRules.planAt(ws, we, now, 0uL, existingAtMs = outside))
        assertEquals(
            ws,
            AutoCheckinRules.planAt(ws, we, now, 0uL, existingAtMs = existing, existingProviderMatches = false),
        )
        // completed 时已有未尝试且未变的计划 → 仍保留既有 at（先判 existing）
        assertEquals(
            existing,
            AutoCheckinRules.planAt(ws, we, now, 0uL, completed = true, existingAtMs = existing),
        )
    }

    @Test
    fun planAtRollingWindowPortsUpstreamRollingTest() {
        val ws = ms("2026-12-27T00:01:00+08:00")
        val we = ms("2026-12-27T00:10:00+08:00")
        val now = ms("2026-12-27T00:00:30+08:00")
        val midnight = ms("2026-12-27T00:00:00+08:00")

        // 上游 rolling_until_within_or_before_window_is_randomized_and_stable：
        // until = 零点（早于窗口）的 8 个账号 → 随机落在 [ws, we] 且彼此不同
        val midnightTimes = (0..7).map { index ->
            AutoCheckinRules.planAt(ws, we, now, index.toULong(), rollingUntilMs = midnight)
        }
        for (planned in midnightTimes) {
            assertTrue("planned $planned outside [$ws, $we]", planned in ws..we)
        }
        assertTrue("expected midnight rolling accounts to be staggered", midnightTimes.toSet().size > 1)
        assertEquals(ws, AutoCheckinRules.planAt(ws, we, now, 0uL, rollingUntilMs = midnight))
        assertEquals(we, AutoCheckinRules.planAt(ws, we, now, (we - ws).toULong(), rollingUntilMs = midnight))

        // until = 00:04（窗口内）→ 落在 [00:04, 00:10]
        val midUntil = ms("2026-12-27T00:04:00+08:00")
        assertEquals(midUntil, AutoCheckinRules.planAt(ws, we, now, 0uL, rollingUntilMs = midUntil))
        assertEquals(we, AutoCheckinRules.planAt(ws, we, now, (we - midUntil).toULong(), rollingUntilMs = midUntil))
        val midPlanned = AutoCheckinRules.planAt(ws, we, now, 123_456uL, rollingUntilMs = midUntil)
        assertTrue(midPlanned in midUntil..we)

        // until = 16:30（晚于窗口结束）→ at = until，不随机
        val afternoonUntil = ms("2026-12-27T16:30:00+08:00")
        assertEquals(
            afternoonUntil,
            AutoCheckinRules.planAt(ws, we, now, 0uL, rollingUntilMs = afternoonUntil),
        )
        assertEquals(
            afternoonUntil,
            AutoCheckinRules.planAt(ws, we, now, 999_999uL, completed = true, rollingUntilMs = afternoonUntil),
        )

        // 重复 prepare 且窗口未变 → 已分配的随机时间保持稳定不重抽
        val existing = ms("2026-12-27T00:07:00+08:00")
        assertEquals(existing, AutoCheckinRules.planAt(ws, we, now, 999_999uL, rollingUntilMs = midnight, existingAtMs = existing))
        // 窗口变化 → 重抽（下界为 ws 或 now 中较大者；now 00:00:30 < ws → ws）
        assertEquals(
            ws,
            AutoCheckinRules.planAt(ws, we, now, 0uL, rollingUntilMs = midnight, existingAtMs = existing, windowChanged = true),
        )
        // 已尝试 → 保持原时刻（即使窗口变化）
        assertEquals(
            existing,
            AutoCheckinRules.planAt(
                ws, we, now, 0uL, rollingUntilMs = midnight, existingAtMs = existing,
                existingAttempted = true, windowChanged = true,
            ),
        )
        // 原时刻早于 until（不在 [ws, end]）→ 重抽到 [until, end]
        val early = ms("2026-12-27T00:03:00+08:00")
        assertEquals(
            midUntil,
            AutoCheckinRules.planAt(ws, we, now, 0uL, rollingUntilMs = midUntil, existingAtMs = early),
        )
        // provider 不匹配 → 忽略旧计划重抽
        assertEquals(
            ws,
            AutoCheckinRules.planAt(
                ws, we, now, 0uL, rollingUntilMs = midnight, existingAtMs = existing,
                existingAttempted = true, existingProviderMatches = false,
            ),
        )
        // 滚动分支不看 completed：未尝试时仍随机（随机 0 → 下界 ws 但这是随机结果而非强制起点）
        assertEquals(we, AutoCheckinRules.planAt(ws, we, now, (we - ws).toULong(), completed = true, rollingUntilMs = midnight))
        // now 在 until 之前（00:00:30 < 00:04）→ 下界 = until
        assertEquals(midUntil, AutoCheckinRules.planAt(ws, we, now, 0uL, rollingUntilMs = midUntil, existingAtMs = null))
    }

    // ─── 重试配置 / 名单 / 次数 ────────────────────────────────────────

    @Test
    fun retryConfigGapLimitAndDefaults() {
        assertEquals(600_000L, AutoCheckinRules.DEFAULT_RETRY_GAP_MS)
        assertEquals(600_000L, AutoCheckinRules.gapMsOf(null))
        assertEquals(3, AutoCheckinRules.limitOf(null))
        assertEquals(600_000L, AutoCheckinRules.gapMsOf(AutoCheckinSchedule()))
        assertEquals(0L, AutoCheckinRules.gapMsOf(AutoCheckinSchedule(retryGapMinutes = 0)))
        assertEquals(0L, AutoCheckinRules.gapMsOf(AutoCheckinSchedule(retryGapMinutes = -5)))
        assertEquals(7_200_000L, AutoCheckinRules.gapMsOf(AutoCheckinSchedule(retryGapMinutes = 120)))
        assertEquals(0, AutoCheckinRules.limitOf(AutoCheckinSchedule(retryLimit = 0)))
        assertEquals(20, AutoCheckinRules.limitOf(AutoCheckinSchedule(retryLimit = 20)))

        assertEquals(
            RetryConfig(600_000L, 3, Round.WINDOW),
            RetryConfig.of(null, Round.WINDOW),
        )
        assertEquals(
            RetryConfig(0L, 3, Round.OTHER),
            RetryConfig.of(AutoCheckinSchedule(retryGapMinutes = 0), Round.OTHER),
        )
        assertEquals(
            RetryConfig(900_000L, 4, Round.WINDOW),
            RetryConfig.of(AutoCheckinSchedule(retryGapMinutes = 15, retryLimit = 4), Round.WINDOW),
        )
        assertTrue(RetryConfig(600_000L, 3, Round.WINDOW).enabled)
        assertFalse(RetryConfig(0L, 3, Round.WINDOW).enabled)
        assertFalse(RetryConfig(600_000L, 0, Round.WINDOW).enabled)
        assertFalse(RetryConfig(-1L, 3, Round.WINDOW).enabled)

        // 输入收敛：缺省 10/3，上限 120/20
        assertEquals(10, AutoCheckinRules.clampedRetryNumber(null, 10, 120))
        assertEquals(10, AutoCheckinRules.clampedRetryNumber(JsonPrimitive("30"), 10, 120))
        assertEquals(10, AutoCheckinRules.clampedRetryNumber(JsonPrimitive(10.5), 10, 120))
        assertEquals(10, AutoCheckinRules.clampedRetryNumber(JsonPrimitive(true), 10, 120))
        assertEquals(10, AutoCheckinRules.clampedRetryNumber(JsonNull, 10, 120))
        assertEquals(0, AutoCheckinRules.clampedRetryNumber(JsonPrimitive(-5), 10, 120))
        assertEquals(0, AutoCheckinRules.clampedRetryNumber(JsonPrimitive(0), 10, 120))
        assertEquals(120, AutoCheckinRules.clampedRetryNumber(JsonPrimitive(500), 10, 120))
        assertEquals(20, AutoCheckinRules.clampedRetryNumber(JsonPrimitive(500), 3, 20))
        assertEquals(15, AutoCheckinRules.clampedRetryNumber(JsonPrimitive(15), 10, 120))
    }

    @Test
    fun attemptsOfSanitizesPersistedCounters() {
        val previous = obj(
            "retryAttempts" to obj(
                "a" to num(2),
                "b" to num(-3),
                "c" to str("5"),
                "d" to JsonPrimitive(1.5),
                "e" to JsonPrimitive(true),
                "f" to JsonNull,
            ),
        )
        val attempts = AutoCheckinRules.attemptsOf(previous)
        assertEquals(sortedMapOf("a" to 2, "b" to 0), attempts)
        assertTrue(AutoCheckinRules.attemptsOf(null).isEmpty())
        assertTrue(AutoCheckinRules.attemptsOf(obj("retryAttempts" to num(7))).isEmpty())
        assertTrue(AutoCheckinRules.attemptsOf(obj("retryAttempts" to obj())).isEmpty())
    }

    @Test
    fun todayOfAndDueAccountsScoped() {
        val now = ms("2026-12-27T10:00:00+08:00")
        val previous = obj(
            "date" to str(today),
            "retryAccounts" to obj(
                "a" to num(100),
                "b" to num(now + 1),
                "c" to num(50),
                "d" to num(1),
                "e" to str("not-a-number"),
            ),
            "retryAttempts" to obj("a" to num(2), "b" to num(0), "c" to num(3), "d" to num(4)),
        )
        assertEquals(previous, AutoCheckinRules.todayOf(previous, today))
        assertNull(AutoCheckinRules.todayOf(previous, "2026-12-28"))
        assertNull(AutoCheckinRules.todayOf(null, today))
        assertNull(AutoCheckinRules.todayOf(obj("date" to num(1)), today))

        // a: 2<3 且已到点；b: 未到点；c: 3>=3；d: 4>=3；e: 非法 at → 仅 a
        assertEquals(listOf("a"), AutoCheckinRules.dueAccountsScoped(previous, now, 600_000L, 3))
        // limit 4 → c 也有额度（3<4）
        assertEquals(listOf("a", "c"), AutoCheckinRules.dueAccountsScoped(previous, now, 600_000L, 4))
        // 重试关闭
        assertNull(AutoCheckinRules.dueAccountsScoped(previous, now, 0L, 3))
        assertNull(AutoCheckinRules.dueAccountsScoped(previous, now, 600_000L, 0))
        // 跨天作废
        val yesterday = JsonObject(previous + ("date" to str("2026-12-26")))
        assertNull(AutoCheckinRules.dueAccountsScoped(yesterday, now, 600_000L, 3))
        // 缺 retryAccounts / 全部未到点
        assertNull(AutoCheckinRules.dueAccountsScoped(obj("date" to str(today)), now, 600_000L, 3))
        assertNull(
            AutoCheckinRules.dueAccountsScoped(
                obj("date" to str(today), "retryAccounts" to obj("a" to num(now + 1))),
                now,
                600_000L,
                3,
            ),
        )
        // 没有任何次数记账 → 全部视为未达上限（旧表兜底），升序
        assertEquals(
            listOf("a", "b"),
            AutoCheckinRules.dueAccountsScoped(
                obj("date" to str(today), "retryAccounts" to obj("b" to num(1), "a" to num(2))),
                now,
                600_000L,
                3,
            ),
        )
        // 负数次数当 0
        assertEquals(
            listOf("a"),
            AutoCheckinRules.dueAccountsScoped(
                obj(
                    "date" to str(today),
                    "retryAccounts" to obj("a" to num(1)),
                    "retryAttempts" to obj("a" to num(-9)),
                ),
                now,
                600_000L,
                3,
            ),
        )
    }

    @Test
    fun nextAtRespectsLimitAndToday() {
        val result = obj(
            "date" to str(today),
            "retryAccounts" to obj("a" to num(300), "b" to num(100), "c" to num(50), "d" to num(10), "e" to str("x")),
            "retryAttempts" to obj("a" to num(3), "b" to num(1), "d" to num(1)),
        )
        // limit 3：a 次数已满被排除；d=10 最小
        assertEquals(10L, AutoCheckinRules.nextAt(result, today, 3))
        // limit 1：b、d 次数已满被排除；c=50 最小
        assertEquals(50L, AutoCheckinRules.nextAt(result, today, 1))
        // 跨天 / 缺失 / 无名单
        assertNull(AutoCheckinRules.nextAt(result, "2026-12-28", 3))
        assertNull(AutoCheckinRules.nextAt(null, today, 3))
        assertNull(AutoCheckinRules.nextAt(obj("date" to str(today)), today, 3))
        // 非整数值被忽略
        assertEquals(10L, AutoCheckinRules.nextAt(obj("date" to str(today), "retryAccounts" to obj("a" to str("1"), "b" to num(10))), today, 3))
    }

    @Test
    fun exhaustedAccountsBoundaries() {
        val previous = obj(
            "date" to str(today),
            "retryAttempts" to obj("a" to num(3), "b" to num(2), "c" to num(0), "d" to num(5), "e" to num(-1)),
        )
        // 判据用 >=：到达上限那一刻即生效；负数按 0
        assertEquals(listOf("a", "d"), AutoCheckinRules.exhaustedAccounts(previous, 3, today))
        assertEquals(listOf("a", "b", "d"), AutoCheckinRules.exhaustedAccounts(previous, 1, today))
        assertTrue(AutoCheckinRules.exhaustedAccounts(previous, 6, today).isEmpty())
        assertTrue(AutoCheckinRules.exhaustedAccounts(previous, 0, today).isEmpty())
        assertTrue(AutoCheckinRules.exhaustedAccounts(previous, 3, "2026-12-28").isEmpty())
        assertTrue(AutoCheckinRules.exhaustedAccounts(null, 3, today).isEmpty())
        assertTrue(AutoCheckinRules.exhaustedAccounts(obj("date" to str(today)), 3, today).isEmpty())
    }

    // ─── retry_at 判定 ───────────────────────────────────────────────

    @Test
    fun retryAtFirstThreeGates() {
        val codearts = RetryRowFacts(id = "a", provider = "codearts", claimPending = true)
        assertEquals(at0800 + 600_000L, AutoCheckinRules.retryAt(codearts, at0800, 600_000L))
        assertEquals(at0800, AutoCheckinRules.retryAt(codearts, at0800, 0L))
        // 有报错 → 否；空白报错不算报错
        assertNull(AutoCheckinRules.retryAt(codearts.copy(error = "network"), at0800, 600_000L))
        assertNotNull(AutoCheckinRules.retryAt(codearts.copy(error = "   "), at0800, 600_000L))
        assertNotNull(AutoCheckinRules.retryAt(codearts.copy(error = ""), at0800, 600_000L))
        // 当日已完成 → 否，优先于 claim / retryAt
        assertNull(
            AutoCheckinRules.retryAt(
                codearts.copy(dayCompleted = true, retryAtPresent = true, retryAtMs = at0800 + 999_999L),
                at0800,
                600_000L,
            ),
        )
        // 非待领取 → 否
        assertNull(AutoCheckinRules.retryAt(codearts.copy(claimPending = false), at0800, 600_000L))
    }

    @Test
    fun retryAtClaimRetryAtOverridesProviderDefaults() {
        // claim 带 retryAt：max(at, now + 30s)
        val base = RetryRowFacts(id = "a", provider = "codearts", claimPending = true, retryAtPresent = true)
        assertEquals(
            at0800 + AutoCheckinRules.RETRY_AT_MIN_DELAY_MS,
            AutoCheckinRules.retryAt(base.copy(retryAtMs = 1000L), at0800, 600_000L),
        )
        assertEquals(
            at0800 + AutoCheckinRules.RETRY_AT_MIN_DELAY_MS,
            AutoCheckinRules.retryAt(base.copy(retryAtMs = at0800 - 100_000L), at0800, 600_000L),
        )
        assertEquals(
            at0800 + 120_000L,
            AutoCheckinRules.retryAt(base.copy(retryAtMs = at0800 + 120_000L), at0800, 600_000L),
        )
        // retryAt 存在但 <= 0 / 非整数 → 否，且绝不回落到平台默认
        assertNull(AutoCheckinRules.retryAt(base.copy(retryAtMs = 0L), at0800, 600_000L))
        assertNull(AutoCheckinRules.retryAt(base.copy(retryAtMs = -5L), at0800, 600_000L))
        assertNull(AutoCheckinRules.retryAt(base.copy(retryAtMs = null), at0800, 600_000L))
        // 活动即使带 codearts 名称也不重试（retryAt 缺省时）
        assertNull(
            AutoCheckinRules.retryAt(
                RetryRowFacts(id = "c", provider = "codearts", claimPending = true, targetIsCampaign = true),
                at0800,
                600_000L,
            ),
        )
        // 缺 provider / 未知平台 → 否
        assertNull(AutoCheckinRules.retryAt(RetryRowFacts(id = "a", claimPending = true), at0800, 600_000L))
        assertNull(AutoCheckinRules.retryAt(RetryRowFacts(id = "a", provider = "other", claimPending = true), at0800, 600_000L))
    }

    @Test
    fun retryAtQoderIntlWindowBoundaries() {
        val qoder = RetryRowFacts(id = "q", provider = "qoder-intl", claimPending = true)
        val window = ms("2026-12-27T10:00:00+08:00")
        // 窗口前：max(10:00, now+gap)
        assertEquals(window, AutoCheckinRules.retryAt(qoder, ms("2026-12-27T09:00:00+08:00"), 600_000L))
        assertEquals(window, AutoCheckinRules.retryAt(qoder, ms("2026-12-27T09:50:00+08:00"), 600_000L))
        // now+gap 越过窗口 → 取 now+gap（09:55 + 10 分钟 = 10:05）
        assertEquals(ms("2026-12-27T10:05:00+08:00"), AutoCheckinRules.retryAt(qoder, ms("2026-12-27T09:55:00+08:00"), 600_000L))
        // 恰好 10:00 不算「在窗口前」→ 否
        assertNull(AutoCheckinRules.retryAt(qoder, window, 600_000L))
        assertNull(AutoCheckinRules.retryAt(qoder, ms("2026-12-27T10:30:00+08:00"), 600_000L))
        // gap 0 → max(window, now)：09:00 → window
        assertEquals(window, AutoCheckinRules.retryAt(qoder, ms("2026-12-27T09:00:00+08:00"), 0L))
        // 非国际版 qoder 不走该兜底
        assertNull(AutoCheckinRules.retryAt(qoder.copy(provider = "qoder"), at0800, 600_000L))
        // 带 retryAt 时优先于窗口兜底
        val withRetryAt = qoder.copy(retryAtPresent = true, retryAtMs = at0800 + 120_000L)
        assertEquals(at0800 + 120_000L, AutoCheckinRules.retryAt(withRetryAt, at0800, 600_000L))
        // Qoder 国际版窗口前但报错 → 否
        assertNull(AutoCheckinRules.retryAt(qoder.copy(error = "boom"), at0800, 600_000L))
    }

    @Test
    fun retryRowKeyPrefersNonEmptyEntryKeyThenId() {
        assertEquals("campaign:acc", AutoCheckinRules.retryRowKey(obj("entryKey" to str("campaign:acc"), "id" to str("acc"))))
        assertEquals("acc", AutoCheckinRules.retryRowKey(obj("entryKey" to str(""), "id" to str("acc"))))
        assertEquals("acc", AutoCheckinRules.retryRowKey(obj("entryKey" to num(1), "id" to str("acc"))))
        assertEquals("entry-only", AutoCheckinRules.retryRowKey(obj("entryKey" to str("entry-only"))))
        assertNull(AutoCheckinRules.retryRowKey(obj("id" to num(1))))
        assertNull(AutoCheckinRules.retryRowKey(obj()))
    }

    // ─── mergeSummary 记账 ───────────────────────────────────────────

    private fun factsMap(entries: Map<String, RetryRowFacts>): (String, JsonObject) -> RetryRowFacts =
        { id, _ -> entries[id] ?: throw AssertionError("unexpected row key: $id") }

    @Test
    fun mergeInheritsBaselineAndSaturatingAddsCounters() {
        val summary = obj(
            "date" to str(today),
            "succeeded" to num(1),
            "active" to num(2),
            "failedCount" to num(1),
            "total" to num(5),
            "skipped" to num(1),
            "failed" to arr(obj("id" to str("x"))),
        )
        val previous = obj(
            "date" to str(today),
            "succeeded" to num(2),
            "active" to num(1),
            "failedCount" to num(3),
            "total" to num(4),
            "skipped" to num(2),
            "failed" to arr(
                obj("id" to str("p1")),
                obj("id" to str("p2")),
                obj("id" to str("p3")),
                obj("id" to str("p4")),
                obj("id" to str("p5")),
            ),
            "retryAccounts" to obj("keep" to num(5000), "gone" to num(9000)),
            "retryAttempts" to obj("keep" to num(1), "gone" to num(2)),
        )
        val result = obj("results" to arr())
        val out = AutoCheckinRules.mergeSummary(
            summary, result, previous, listOf("gone"),
            RetryConfig(600_000L, 3, Round.WINDOW), at0800,
        ) { id, row -> throw AssertionError("unexpected row $id $row") }

        assertEquals(JsonPrimitive(3L), out["succeeded"])
        assertEquals(JsonPrimitive(3L), out["active"])
        assertEquals(JsonPrimitive(4L), out["failedCount"])
        assertEquals(JsonPrimitive(9L), out["total"])
        assertEquals(JsonPrimitive(3L), out["skipped"])
        // failed = 上一轮 5 条 + 本轮 1 条 → 截断保留前 5 条（全部来自上一轮）
        assertEquals(
            arr(
                obj("id" to str("p1")),
                obj("id" to str("p2")),
                obj("id" to str("p3")),
                obj("id" to str("p4")),
                obj("id" to str("p5")),
            ),
            out["failed"],
        )
        assertEquals(str(today), out["date"])
        // gone 从名单摘除；keep 继承；gone 次数 2+1=3 到达上限保留，keep 仍在名单保留
        assertEquals(obj("keep" to num(5000)), out["retryAccounts"])
        assertEquals(obj("keep" to num(1), "gone" to num(3)), out["retryAttempts"])
    }

    @Test
    fun mergeOtherRoundDoesNotCountRetries() {
        val previous = obj(
            "date" to str(today),
            "retryAccounts" to obj("keep" to num(5000), "gone" to num(9000)),
            "retryAttempts" to obj("keep" to num(1), "gone" to num(2)),
        )
        val summary = obj("date" to str(today), "succeeded" to num(0), "active" to num(0), "failedCount" to num(0), "total" to num(0), "skipped" to num(0), "failed" to arr())
        val out = AutoCheckinRules.mergeSummary(
            summary, obj("results" to arr()), previous, listOf("gone"),
            RetryConfig(600_000L, 3, Round.OTHER), at0800,
        ) { id, row -> throw AssertionError("unexpected row $id $row") }
        // OTHER 轮不计次数：gone 仍为 2，既不在名单也不再达上限 → 被裁剪
        assertEquals(obj("keep" to num(5000)), out["retryAccounts"])
        assertEquals(obj("keep" to num(1)), out["retryAttempts"])
        // 计数仍相加（缺省按 0）：全部为 0
        assertEquals(JsonPrimitive(0L), out["succeeded"])
    }

    @Test
    fun mergeCountersOnlyAddedWhenPreviousTodayAndRetriedPresent() {
        val previous = obj(
            "date" to str(today),
            "succeeded" to num(5),
            "failed" to arr(obj("id" to str("old"))),
            "retryAccounts" to obj("keep" to num(100)),
        )
        val summary = obj(
            "date" to str(today),
            "succeeded" to num(1),
            "failed" to arr(obj("id" to str("new"))),
            "retryAttempts" to obj(),
        )
        // retried == null → 不累加计数、不改 failed；但仍继承当天重试名单
        val out = AutoCheckinRules.mergeSummary(
            summary, obj("results" to arr()), previous, null,
            RetryConfig(600_000L, 3, Round.WINDOW), at0800,
        ) { id, row -> throw AssertionError("unexpected row $id $row") }
        assertEquals(JsonPrimitive(1L), out["succeeded"])
        assertEquals(arr(obj("id" to str("new"))), out["failed"])
        assertEquals(obj("keep" to num(100)), out["retryAccounts"])
        assertEquals(obj(), out["retryAttempts"])

        // 上一轮是昨天 → 不累加、不继承
        val yesterday = JsonObject(previous + ("date" to str("2026-12-26")))
        val crossDay = AutoCheckinRules.mergeSummary(
            summary, obj("results" to arr()), yesterday, listOf("a"),
            RetryConfig(600_000L, 3, Round.WINDOW), at0800,
        ) { id, row -> throw AssertionError("unexpected row $id $row") }
        assertEquals(JsonPrimitive(1L), crossDay["succeeded"])
        assertEquals(arr(obj("id" to str("new"))), crossDay["failed"])
        // 跨天旧名单作废；a 计数 1 但不在名单且未达上限 → 裁剪为空
        assertEquals(obj(), crossDay["retryAccounts"])
        assertEquals(obj(), crossDay["retryAttempts"])
    }

    @Test
    fun mergeProcessesRowsAndPrunesAttempts() {
        val now = ms("2026-12-27T10:00:00+08:00")
        val previous = obj(
            "date" to str(today),
            "retryAccounts" to obj("a" to num(100), "b" to num(5000)),
            "retryAttempts" to obj("a" to num(1), "b" to num(1), "z" to num(3)),
        )
        val summary = obj(
            "date" to str(today),
            "succeeded" to num(1),
            "active" to num(0),
            "failedCount" to num(0),
            "total" to num(1),
            "skipped" to num(0),
            "failed" to arr(),
        )
        val rows = arr(
            obj("id" to str("a"), "provider" to str("codearts")),
            obj("id" to str("b"), "provider" to str("b")),
            obj("id" to str("c"), "provider" to str("codearts")),
            obj("id" to str("d"), "provider" to str("codearts")),
            obj("id" to str("e"), "provider" to str("other")),
            obj("id" to str("f"), "entryKey" to str("campaign:acc"), "provider" to str("qoder")),
            obj("provider" to str("codearts")),
            num(7),
        )
        val facts = mapOf(
            "a" to RetryRowFacts(id = "a", provider = "codearts", claimPending = true),
            "b" to RetryRowFacts(id = "b", provider = "b", dayCompleted = true),
            "c" to RetryRowFacts(id = "c", provider = "codearts", error = "boom", claimPending = true),
            "d" to RetryRowFacts(id = "d", provider = "codearts", claimPending = false),
            "e" to RetryRowFacts(id = "e", provider = "other", claimPending = true),
            "campaign:acc" to RetryRowFacts(
                id = "campaign:acc", provider = "qoder", claimPending = true, targetIsCampaign = true,
            ),
        )
        val out = AutoCheckinRules.mergeSummary(
            summary, obj("results" to rows), previous, null,
            RetryConfig(600_000L, 3, Round.WINDOW), now, factsMap(facts),
        )
        // a：codearts 待领取 → 放回，时刻 now+gap；b：已完成 → 摘除且清次数；
        // c 报错 / d 非待领取 / e 未知平台 / campaign 活动 → 不放回；无键行与数字行跳过
        assertEquals(obj("a" to num(now + 600_000L)), out["retryAccounts"])
        // a 仍在名单（保留 1）；b 已清；z 次数 3 已达上限保留
        assertEquals(obj("a" to num(1), "z" to num(3)), out["retryAttempts"])
    }

    @Test
    fun mergeWindowRetriedIncrementsAndRowsCanReAdd() {
        val previous = obj(
            "date" to str(today),
            "retryAccounts" to obj("a" to num(100), "old" to num(200)),
            "retryAttempts" to obj("a" to num(1), "old" to num(1)),
        )
        val summary = obj(
            "date" to str(today),
            "succeeded" to num(0),
            "active" to num(0),
            "failedCount" to num(1),
            "total" to num(1),
            "skipped" to num(0),
            "failed" to arr(obj("id" to str("a"))),
        )
        val result = obj("results" to arr(obj("id" to str("a"), "provider" to str("codearts"))))
        val facts = mapOf("a" to RetryRowFacts(id = "a", provider = "codearts", error = "fail", claimPending = true))
        val out = AutoCheckinRules.mergeSummary(
            summary, result, previous, listOf("a", "never"),
            RetryConfig(600_000L, 3, Round.WINDOW), at0800, factsMap(facts),
        )
        // a 计数 1→2（本轮被重试）、old 保持 1 且仍在名单；never 计到 1 但不在名单且未达上限 → 裁剪
        // a 本轮报错 → 不放回，次数 2 < 3 → 也裁剪
        assertEquals(obj("old" to num(200)), out["retryAccounts"])
        assertEquals(obj("old" to num(1)), out["retryAttempts"])
        // 计数器：上一轮缺省 0 + 本轮
        assertEquals(JsonPrimitive(0L), out["succeeded"])
        assertEquals(JsonPrimitive(1L), out["failedCount"])
        assertEquals(JsonPrimitive(1L), out["total"])
        // failed = 上一轮空 + 本轮 [a]（不重复）
        assertEquals(arr(obj("id" to str("a"))), out["failed"])
    }

    @Test
    fun mergeLimitReachedIsNotReAddedAndCounted() {
        val now = ms("2026-12-27T10:00:00+08:00")
        fun run(attempts: Long): JsonObject {
            val previous = obj(
                "date" to str(today),
                "retryAccounts" to obj("a" to num(100)),
                "retryAttempts" to obj("a" to num(attempts)),
            )
            val summary = obj(
                "date" to str(today), "succeeded" to num(0), "active" to num(0), "failedCount" to num(0),
                "total" to num(0), "skipped" to num(0), "failed" to arr(),
            )
            val facts = mapOf("a" to RetryRowFacts(id = "a", provider = "codearts", claimPending = true))
            return AutoCheckinRules.mergeSummary(
                summary, obj("results" to arr(obj("id" to str("a"), "provider" to str("codearts")))),
                previous, null, RetryConfig(600_000L, 3, Round.WINDOW), now, factsMap(facts),
            )
        }
        // 次数 2 < 3 → 放回并记 now+gap
        val below = run(2L)
        assertEquals(obj("a" to num(now + 600_000L)), below["retryAccounts"])
        assertEquals(obj("a" to num(2)), below["retryAttempts"])
        // 次数 3 已到上限 → 不再放回；次数保留（界面据此报「今日重试已用完」）
        val reached = run(3L)
        assertEquals(obj(), reached["retryAccounts"])
        assertEquals(obj("a" to num(3)), reached["retryAttempts"])
        assertEquals(listOf("a"), AutoCheckinRules.exhaustedAccounts(reached, 3, today))
        // 次数 4 超上限 → 仍不放回
        val beyond = run(4L)
        assertEquals(obj(), beyond["retryAccounts"])
        assertEquals(obj("a" to num(4)), beyond["retryAttempts"])
    }

    @Test
    fun mergeRetriedIncrementReachesLimitAndIsExhausted() {
        val previous = obj(
            "date" to str(today),
            "retryAccounts" to obj("a" to num(100)),
            "retryAttempts" to obj("a" to num(2)),
        )
        val summary = obj(
            "date" to str(today), "succeeded" to num(1), "active" to num(0), "failedCount" to num(0),
            "total" to num(1), "skipped" to num(0), "failed" to arr(),
        )
        val out = AutoCheckinRules.mergeSummary(
            summary, obj("results" to arr()), previous, listOf("a"),
            RetryConfig(600_000L, 3, Round.WINDOW), at0800,
        ) { id, row -> throw AssertionError("unexpected row $id $row") }
        // 2→3 到达上限：摘出名单，但次数保留并可由 exhaustedAccounts 报出
        assertEquals(obj(), out["retryAccounts"])
        assertEquals(obj("a" to num(3)), out["retryAttempts"])
        assertEquals(listOf("a"), AutoCheckinRules.exhaustedAccounts(out, 3, today))
        // 上限 1 时，一轮窗口重试即用尽
        val limitOne = AutoCheckinRules.mergeSummary(
            summary, obj("results" to arr()), previous, listOf("a"),
            RetryConfig(600_000L, 1, Round.WINDOW), at0800,
        ) { id, row -> throw AssertionError("unexpected row $id $row") }
        assertEquals(obj(), limitOne["retryAccounts"])
        assertEquals(obj("a" to num(3)), limitOne["retryAttempts"])
    }

    @Test
    fun mergeDayCompletedClearsAttemptsEvenAfterIncrement() {
        val previous = obj(
            "date" to str(today),
            "retryAccounts" to obj("a" to num(100)),
            "retryAttempts" to obj("a" to num(2)),
        )
        val summary = obj(
            "date" to str(today), "succeeded" to num(1), "active" to num(0), "failedCount" to num(0),
            "total" to num(1), "skipped" to num(0), "failed" to arr(),
        )
        val facts = mapOf("a" to RetryRowFacts(id = "a", provider = "codearts", dayCompleted = true, claimPending = true))
        val out = AutoCheckinRules.mergeSummary(
            summary, obj("results" to arr(obj("id" to str("a"), "provider" to str("codearts")))),
            previous, listOf("a"), RetryConfig(600_000L, 3, Round.WINDOW), at0800, factsMap(facts),
        )
        // 即使 retried 先计到 3，行里 dayCompleted 也会把次数记账一并作废
        assertEquals(obj(), out["retryAccounts"])
        assertEquals(obj(), out["retryAttempts"])
        // 一轮的累加仍是成功的
        assertEquals(JsonPrimitive(1L), out["succeeded"])
    }

    @Test
    fun mergeDisabledRetryClearsListAndStopsRows() {
        val previous = obj(
            "date" to str(today),
            "retryAccounts" to obj("a" to num(100), "b" to num(200)),
            "retryAttempts" to obj("a" to num(1), "b" to num(2)),
        )
        val summary = obj(
            "date" to str(today), "succeeded" to num(0), "active" to num(0), "failedCount" to num(1),
            "total" to num(1), "skipped" to num(0), "failed" to arr(obj("id" to str("a"))),
        )
        val facts = mapOf("a" to RetryRowFacts(id = "a", provider = "codearts", claimPending = true))
        // gap = 0：重试关闭；WINDOW 且 limit>0 时 retried 仍计数（a 1→2），随后因未达上限且不在名单被裁剪
        val gapOff = AutoCheckinRules.mergeSummary(
            summary, obj("results" to arr(obj("id" to str("a"), "provider" to str("codearts")))),
            previous, listOf("a"), RetryConfig(0L, 3, Round.WINDOW), at0800, factsMap(facts),
        )
        assertEquals(obj(), gapOff["retryAccounts"])
        // b 仅 2 次、未达上限且名单已清 → 与 a 一并被裁剪
        assertEquals(obj(), gapOff["retryAttempts"])

        // limit = 0：不计数（a 保持 1）；裁剪条件 count >= 0 恒真 → 原次数全部保留
        val limitOff = AutoCheckinRules.mergeSummary(
            summary, obj("results" to arr(obj("id" to str("a"), "provider" to str("codearts")))),
            previous, listOf("a"), RetryConfig(600_000L, 0, Round.WINDOW), at0800, factsMap(facts),
        )
        assertEquals(obj(), limitOff["retryAccounts"])
        assertEquals(obj("a" to num(1), "b" to num(2)), limitOff["retryAttempts"])
    }

    @Test
    fun mergeHandlesSummaryWithoutCountersAndSaturation() {
        val huge = Long.MAX_VALUE - 1
        val summary = obj(
            "date" to str(today),
            "succeeded" to num(huge),
            "failed" to arr(),
        )
        val previous = obj(
            "date" to str(today),
            "succeeded" to num(10),
            "failed" to arr(),
        )
        val out = AutoCheckinRules.mergeSummary(
            summary, obj("results" to arr()), previous, listOf("x"),
            RetryConfig(600_000L, 3, Round.OTHER), at0800,
        ) { id, row -> throw AssertionError("unexpected row $id $row") }
        // 饱和加法不溢出（u64 语义用 Long 上限近似）
        assertEquals(JsonPrimitive(Long.MAX_VALUE), out["succeeded"])
        // 缺失计数按 0
        assertEquals(JsonPrimitive(0L), out["total"])
        assertEquals(JsonPrimitive(0L), out["skipped"])
    }
}
