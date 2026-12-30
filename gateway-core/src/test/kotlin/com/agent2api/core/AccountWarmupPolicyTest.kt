package com.agent2api.core

import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import com.agent2api.core.AccountWarmupPolicy as Aw
import com.agent2api.core.AccountWarmupPolicy.Hhmm
import com.agent2api.core.AccountWarmupPolicy.ManualWarmupRequest
import com.agent2api.core.AccountWarmupPolicy.ProviderWarmupRule
import com.agent2api.core.AccountWarmupPolicy.WarmupAccountOption
import com.agent2api.core.AccountWarmupPolicy.WarmupConfig
import com.agent2api.core.AccountWarmupPolicy.WarmupGate
import com.agent2api.core.AccountWarmupPolicy.WarmupGroupOption
import com.agent2api.core.AccountWarmupPolicy.WarmupProviderOption
import com.agent2api.core.AccountWarmupPolicy.WarmupScheduleMode
import com.agent2api.core.AccountWarmupPolicy.WarmupState
import com.agent2api.core.AccountWarmupPolicy.WarmupStep
import com.agent2api.core.AccountWarmupPolicy.WarmupTick
import com.agent2api.core.AccountWarmupPolicy.WarmupTickAction
import com.agent2api.core.AccountWarmupPolicy.WarmupUsageRecord
import com.agent2api.core.AccountWarmupPolicy.WarmupUsageView
import com.agent2api.core.AccountWarmupPolicy.WarmupVerification
import com.agent2api.core.AccountWarmupPolicy.WarmupWindowTarget
import com.agent2api.core.AccountWarmupPolicy.WindowFullness

/**
 * 纯 JUnit4 测试（无 Android/Robolectric/Gradle 依赖）：覆盖 AccountWarmupPolicy 的配置、排期、满额判定、
 * 选项聚合、步骤构建、执行前判定、验证与调度投影。上游同名测试用例逐条复刻。
 */
class AccountWarmupPolicyTest {

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val now: Long = 1_800_000_000_000L

    // ---- 工具 ----

    private fun ms(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        LocalDateTime.of(year, month, day, hour, minute).atZone(zone).toInstant().toEpochMilli()

    private fun win(vararg pairs: Pair<String, JsonElement>): JsonObject = JsonObject(linkedMapOf(*pairs))

    private fun usage(vararg windows: JsonObject): JsonObject = buildJsonObject {
        put("windows", JsonArray(windows.toList()))
    }

    private fun obj(vararg pairs: Pair<String, JsonElement>): JsonObject = JsonObject(linkedMapOf(*pairs))

    private fun str(value: String): JsonElement = JsonPrimitive(value)

    private fun dbl(value: Double): JsonElement = JsonPrimitive(value)

    private fun int(value: Int): JsonElement = JsonPrimitive(value)

    private fun bool(value: Boolean): JsonElement = JsonPrimitive(value)

    // ---- JSON 取值（对齐 Rust Value::as_str / as_bool / as_i64） ----

    private fun JsonObject.str(key: String): String? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive is JsonNull || !primitive.isString) return null
        return primitive.content
    }

    private fun JsonObject.bool(key: String): Boolean? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive is JsonNull || primitive.isString) return null
        return when (primitive.content) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }

    private fun JsonObject.int(key: String): Int? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive is JsonNull || primitive.isString) return null
        return primitive.content.toIntOrNull()
    }

    private fun JsonObject.long(key: String): Long? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive is JsonNull || primitive.isString) return null
        return primitive.content.toLongOrNull()
    }

    private val anyLabel: (String?, String?) -> String? = { _, _ -> null }

    private fun slidingRow(resetsAt: Long): JsonObject = win(
        "window" to str("weekly"),
        "remainingPercent" to dbl(100.0),
        "resetsAt" to JsonPrimitive(resetsAt),
        "windowSeconds" to dbl(604_800.0),
    )

    private fun activeRow(): JsonObject = win(
        "window" to str("weekly"),
        "remainingPercent" to dbl(100.0),
        "countdownActive" to bool(true),
    )

    private fun baseOption(): WarmupProviderOption = WarmupProviderOption(
        id = "p",
        label = "Provider P",
        accounts = listOf(
            WarmupAccountOption("a1", "A1", enabled = true, hasUnstartedWeekly = true, hasUnstarted5h = false),
            WarmupAccountOption("a2", "A2", enabled = false, hasUnstartedWeekly = true, hasUnstarted5h = false),
            WarmupAccountOption("a3", "A3", enabled = true, hasUnstartedWeekly = false, hasUnstarted5h = true),
        ),
        groups = listOf(
            WarmupGroupOption("default", "默认配额", "m0", listOf("m0")),
            WarmupGroupOption("g1", "Group One", "m1", listOf("m1")),
        ),
    )

    private fun baseStep(): WarmupStep = WarmupStep(
        provider = "p",
        accountId = "a1",
        groupId = "default",
        groupName = "默认配额",
        model = "m1",
        prompt = "你好",
        onlyFullWindow = false,
        windowTarget = WarmupWindowTarget.WEEKLY,
        checkCooldownHours = null,
        skipKnownUnusable = true,
    )

    private val accountP: JsonObject = obj(
        "id" to str("a1"),
        "provider" to str("p"),
        "enabled" to bool(true),
    )

    // ---- 配置默认值与常量 ----

    @Test
    fun defaultConfigMatchesUpstreamDefaults() {
        val cfg = WarmupConfig()
        assertFalse(cfg.enabled)
        assertEquals(WarmupWindowTarget.WEEKLY, cfg.windowTarget)
        assertEquals(WarmupScheduleMode.WEEKLY, cfg.scheduleMode)
        assertEquals(listOf(1), cfg.weeklyDays)
        assertEquals("08:00", cfg.runTime)
        assertEquals(1, cfg.everyDays)
        assertEquals(5, cfg.everyHours)
        assertEquals(4, cfg.cooldownHours)
        assertTrue(cfg.onlyFullWindow)
        assertEquals("你好", cfg.prompt)
        assertTrue(cfg.providers.isEmpty())

        val rule = ProviderWarmupRule()
        assertFalse(rule.enabled)
        assertEquals("all_enabled", rule.accountScope)
        assertTrue(rule.accountIds.isEmpty())
        assertTrue(rule.targets.isEmpty())

        assertEquals(0L, WarmupState().nextRunAt)
        assertNull(WarmupState().lastResult)
        assertTrue(WarmupState().cooldowns.isEmpty())

        assertEquals("accountWarmup", Aw.CONFIG_KV_KEY)
        assertEquals("accountWarmupState", Aw.STATE_KV_KEY)
        assertEquals(200, Aw.MAX_PROMPT_CHARS)
        assertEquals(120_000L, Aw.SLIDING_RESET_TOLERANCE_MS)
        assertEquals(30L * 86_400_000L, Aw.COOLDOWN_RETENTION_MS)
        assertEquals(5L * 60_000L, Aw.ON_RESET_SCAN_MS)
        assertEquals(15_000L, Aw.TICK_INTERVAL_MS)
        assertEquals(45_000L, Aw.WARMUP_TIMEOUT_MS)
        assertEquals(1_200L, Aw.STAGGER_DELAY_MS)
        assertEquals(2_000L, Aw.POST_WARMUP_REFRESH_DELAY_MS)
        assertEquals(6_000L, Aw.POST_WARMUP_ANCHOR_RECHECK_DELAY_MS)
        assertEquals(20_000L, Aw.POST_WARMUP_REFRESH_TIMEOUT_MS)
    }

    @Test
    fun normalizePromptDefaultsTrimsAndTruncatesByCodePoints() {
        assertEquals("你好", Aw.normalizePrompt(""))
        assertEquals("你好", Aw.normalizePrompt("   "))
        assertEquals("hello", Aw.normalizePrompt("  hello  "))
        assertEquals("a".repeat(200), Aw.normalizePrompt("a".repeat(205)))
        assertEquals("a".repeat(200), Aw.normalizePrompt("a".repeat(200)))
        // 码点而非 UTF-16 单元：201 个 emoji 截到 200 个（400 个 char）
        assertEquals("😀".repeat(200), Aw.normalizePrompt("😀".repeat(201)))
    }

    @Test
    fun parseHhmmAcceptsUpstreamFormsAndRejectsInvalid() {
        assertEquals(Hhmm(8, 0), Aw.parseHhmm("08:00"))
        assertEquals(Hhmm(8, 5), Aw.parseHhmm(" 8:5 "))
        assertEquals(Hhmm(0, 0), Aw.parseHhmm("0:00"))
        assertEquals(Hhmm(23, 59), Aw.parseHhmm("23:59"))
        assertEquals(Hhmm(8, 0), Aw.parseHhmm("+8:00"))
        assertNull(Aw.parseHhmm("24:00"))
        assertNull(Aw.parseHhmm("08:60"))
        assertNull(Aw.parseHhmm("08:00:00"))
        assertNull(Aw.parseHhmm("abc"))
        assertNull(Aw.parseHhmm(""))
        assertNull(Aw.parseHhmm("-1:00"))
        assertNull(Aw.parseHhmm("8:"))
        assertNull(Aw.parseHhmm(":8"))
        assertEquals("08:05", Hhmm(8, 5).format())
    }

    @Test
    fun normalizeConfigCanonicalizesTimeAndDays() {
        val out = Aw.normalizeConfig(WarmupConfig(runTime = "8:5", weeklyDays = listOf(7, -1, 3, 3, 1)))
        assertEquals("08:05", out.runTime)
        assertEquals(listOf(1, 3), out.weeklyDays)
    }

    @Test
    fun normalizeConfigRejectsWeeklyWithoutDaysWhenEnabled() {
        val ex = assertThrows(IllegalArgumentException::class.java) {
            Aw.normalizeConfig(
                WarmupConfig(enabled = true, scheduleMode = WarmupScheduleMode.WEEKLY, weeklyDays = emptyList()),
            )
        }
        assertEquals("按周执行时请至少选择一个星期", ex.message)
    }

    @Test
    fun normalizeConfigEmptyWeeklyDaysFallsBackOnlyWhenDisabled() {
        val disabled = Aw.normalizeConfig(WarmupConfig(enabled = false, weeklyDays = emptyList()))
        assertEquals(listOf(1), disabled.weeklyDays)
        val daily = Aw.normalizeConfig(WarmupConfig(scheduleMode = WarmupScheduleMode.DAILY, weeklyDays = emptyList()))
        assertTrue(daily.weeklyDays.isEmpty())
    }

    @Test
    fun normalizeConfigClampsIntervalsAndNormalizesRules() {
        val cfg = WarmupConfig(
            everyDays = 0,
            everyHours = 999,
            cooldownHours = 0,
            prompt = "  hi  ",
            providers = mapOf(
                "p" to ProviderWarmupRule(
                    enabled = true,
                    accountScope = "Selected",
                    accountIds = listOf(" b ", "a", "a", "", "  "),
                    targets = mapOf("" to "m", "g" to " ", "g2" to "m2"),
                ),
            ),
        )
        val out = Aw.normalizeConfig(cfg)
        assertEquals(1, out.everyDays)
        assertEquals(168, out.everyHours)
        assertEquals(1, out.cooldownHours)
        assertEquals("hi", out.prompt)
        val rule = out.providers.getValue("p")
        assertEquals("all_enabled", rule.accountScope)
        assertEquals(listOf(" b ", "a"), rule.accountIds)
        assertEquals(mapOf("g2" to "m2"), rule.targets)

        assertEquals(30, Aw.normalizeConfig(WarmupConfig(everyDays = 99)).everyDays)
        assertEquals(1, Aw.normalizeConfig(WarmupConfig(everyHours = 0)).everyHours)
        assertEquals(168, Aw.normalizeConfig(WarmupConfig(cooldownHours = 999)).cooldownHours)
        assertEquals(
            "selected",
            Aw.normalizeConfig(
                WarmupConfig(providers = mapOf("p" to ProviderWarmupRule(accountScope = "selected", accountIds = listOf("a")))),
            ).providers.getValue("p").accountScope,
        )
    }

    // ---- 排期文案 ----

    @Test
    fun scheduleSummaryCoversAllModes() {
        assertEquals("自动预热已关闭", Aw.scheduleSummary(WarmupConfig()))
        assertEquals(
            "满额自动触发（每周窗口 · 冷却 6h）",
            Aw.scheduleSummary(WarmupConfig(enabled = true, scheduleMode = WarmupScheduleMode.ON_RESET, cooldownHours = 6)),
        )
        assertEquals(
            "每周一、周三 08:00 · 每周窗口",
            Aw.scheduleSummary(WarmupConfig(enabled = true, weeklyDays = listOf(1, 3))),
        )
        assertEquals(
            "每周日 09:30 · 5 小时窗口",
            Aw.scheduleSummary(
                WarmupConfig(
                    enabled = true,
                    windowTarget = WarmupWindowTarget.FIVE_HOUR,
                    runTime = "09:30",
                    weeklyDays = listOf(0),
                ),
            ),
        )
        assertEquals(
            "按周 08:00 · 每周窗口",
            Aw.scheduleSummary(WarmupConfig(enabled = true, weeklyDays = emptyList())),
        )
        assertEquals(
            "每天 08:00 · 每周窗口",
            Aw.scheduleSummary(WarmupConfig(enabled = true, scheduleMode = WarmupScheduleMode.DAILY, everyDays = 1)),
        )
        assertEquals(
            "每 3 天 08:00 · 每周窗口",
            Aw.scheduleSummary(WarmupConfig(enabled = true, scheduleMode = WarmupScheduleMode.DAILY, everyDays = 3)),
        )
        assertEquals(
            "每 5 小时 · 每周或 5 小时",
            Aw.scheduleSummary(
                WarmupConfig(
                    enabled = true,
                    scheduleMode = WarmupScheduleMode.HOURLY,
                    windowTarget = WarmupWindowTarget.EITHER,
                    everyHours = 5,
                ),
            ),
        )
    }

    // ---- 下一次执行时间 ----

    @Test
    fun computeNextRunAtDisabledAndOnResetReturnNull() {
        assertNull(Aw.computeNextRunAt(WarmupConfig(enabled = false), 0L, now, zone))
        assertNull(
            Aw.computeNextRunAt(
                WarmupConfig(enabled = true, scheduleMode = WarmupScheduleMode.ON_RESET),
                0L,
                now,
                zone,
            ),
        )
    }

    @Test
    fun computeNextRunAtHourlyFromLastAndNowFallback() {
        val cfg = WarmupConfig(enabled = true, scheduleMode = WarmupScheduleMode.HOURLY, everyHours = 5)
        val last = now - 3_600_000L
        assertEquals(last + 5L * 3_600_000L, Aw.computeNextRunAt(cfg, last, now, zone))
        assertEquals(now, Aw.computeNextRunAt(cfg, now - 10L * 3_600_000L, now, zone))
    }

    @Test
    fun computeNextRunAtHourlyFirstRunAddsStep() {
        val cfg = WarmupConfig(enabled = true, scheduleMode = WarmupScheduleMode.HOURLY, everyHours = 5)
        assertEquals(now + 5L * 3_600_000L, Aw.computeNextRunAt(cfg, 0L, now, zone))
    }

    @Test
    fun computeNextRunAtDailyTodayOrTomorrow() {
        val cfg = WarmupConfig(enabled = true, scheduleMode = WarmupScheduleMode.DAILY, runTime = "08:00")
        // 2026-12-29 10:00 本地：今日 08:00 已过 → 明日 08:00
        assertEquals(ms(2026, 12, 30, 8, 0), Aw.computeNextRunAt(cfg, 0L, ms(2026, 12, 29, 10, 0), zone))
        // 07:00：今日 08:00 尚未到
        assertEquals(ms(2026, 12, 29, 8, 0), Aw.computeNextRunAt(cfg, 0L, ms(2026, 12, 29, 7, 0), zone))
    }

    @Test
    fun computeNextRunAtDailyEveryDaysUsesLastDate() {
        val cfg = WarmupConfig(
            enabled = true,
            scheduleMode = WarmupScheduleMode.DAILY,
            runTime = "08:00",
            everyDays = 3,
        )
        assertEquals(
            ms(2026, 12, 31, 8, 0),
            Aw.computeNextRunAt(cfg, ms(2026, 12, 28, 8, 0), ms(2026, 12, 29, 10, 0), zone),
        )
    }

    @Test
    fun computeNextRunAtDailyStaleLastClampsBaseToToday() {
        val cfg = WarmupConfig(
            enabled = true,
            scheduleMode = WarmupScheduleMode.DAILY,
            runTime = "08:00",
            everyDays = 3,
        )
        // 上次 12-20 + 3 天 = 12-23 早于今天 → 基准回到今天；今日 08:00 已过 → 明天 08:00
        assertEquals(
            ms(2026, 12, 30, 8, 0),
            Aw.computeNextRunAt(cfg, ms(2026, 12, 20, 8, 0), ms(2026, 12, 29, 10, 0), zone),
        )
    }

    @Test
    fun computeNextRunAtWeeklyNextMatchingDay() {
        // 2026-12-29 是周二
        val monday = WarmupConfig(enabled = true, scheduleMode = WarmupScheduleMode.WEEKLY, weeklyDays = listOf(1), runTime = "08:00")
        assertEquals(ms(2027, 1, 4, 8, 0), Aw.computeNextRunAt(monday, 0L, ms(2026, 12, 29, 10, 0), zone))
        // 当天是周二：选了周二且到点前 → 今天 08:00
        val tuesday = WarmupConfig(enabled = true, scheduleMode = WarmupScheduleMode.WEEKLY, weeklyDays = listOf(2), runTime = "08:00")
        assertEquals(ms(2026, 12, 29, 8, 0), Aw.computeNextRunAt(tuesday, 0L, ms(2026, 12, 29, 7, 0), zone))
        // 周一规则在周二 07:00 尚未命中 → 下周一 08:00
        assertEquals(ms(2027, 1, 4, 8, 0), Aw.computeNextRunAt(monday, 0L, ms(2026, 12, 29, 7, 0), zone))
        val sunday = WarmupConfig(enabled = true, scheduleMode = WarmupScheduleMode.WEEKLY, weeklyDays = listOf(0), runTime = "08:00")
        assertEquals(ms(2027, 1, 3, 8, 0), Aw.computeNextRunAt(sunday, 0L, ms(2026, 12, 29, 10, 0), zone))
    }

    @Test
    fun computeNextRunAtWeeklyEmptyDaysIsNull() {
        val cfg = WarmupConfig(enabled = true, scheduleMode = WarmupScheduleMode.WEEKLY, weeklyDays = emptyList())
        assertNull(Aw.computeNextRunAt(cfg, 0L, now, zone))
    }

    // ---- 任务卡片 ----

    @Test
    fun taskCardJsonProjectsConfigAndState() {
        val cfg = WarmupConfig(enabled = true, scheduleMode = WarmupScheduleMode.HOURLY, everyHours = 6)
        val state = WarmupState(
            lastRunAt = now - 1000,
            lastAutoRunAt = now - 3_600_000L,
            nextRunAt = now + 60_000L,
            lastResult = "成功 1 项，跳过 0，失败 0",
            lastError = null,
        )
        val card = Aw.taskCardJson(cfg, state, running = false, nowMs = now, zone = zone)
        assertEquals("accountWarmup", card.str("id"))
        assertEquals("账号预热", card.str("label"))
        assertEquals("按周期或满额状态发送极简对话，提前启动每周或 5 小时重置倒计时。", card.str("description"))
        assertEquals("minutes", card.str("unit"))
        assertEquals("backend", card.str("runner"))
        assertTrue(card.bool("enabled")!!)
        assertEquals(360L, card.long("interval"))
        assertEquals(60, card.int("min"))
        assertEquals(10080, card.int("max"))
        assertEquals(300, card.int("defaultInterval"))
        assertFalse(card.bool("running")!!)
        assertTrue(card.bool("canRun")!!)
        assertEquals(now + 60_000L, card.long("nextRunAt"))
        assertEquals(now - 1000L, card.long("lastRunAt"))
        assertEquals(now - 1000L, card.long("lastAttemptAt"))
        assertEquals(now - 1000L, card.long("lastSuccessAt"))
        assertEquals("成功 1 项，跳过 0，失败 0", card.str("lastResult"))
        assertEquals(JsonNull, card["lastError"])
        assertEquals(JsonNull, card["retryAt"])
        assertEquals("每 6 小时 · 每周窗口", card.str("scheduleSummary"))
        val embedded = card["warmupConfig"] as JsonObject
        assertEquals("hourly", embedded.str("scheduleMode"))
        assertEquals(6, embedded.int("everyHours"))

        // 存储的 next_run_at 已过期 → 用 last_auto_run_at 重新计算：now-1h + 6h
        val stale = Aw.taskCardJson(
            cfg,
            state.copy(nextRunAt = now - 5),
            running = true,
            nowMs = now,
            zone = zone,
        )
        assertEquals(now + 5L * 3_600_000L, stale.long("nextRunAt"))
        assertTrue(stale.bool("running")!!)

        // 未启用：无 nextRunAt、无 lastRunAt
        val off = Aw.taskCardJson(WarmupConfig(), WarmupState(), running = false, nowMs = now, zone = zone)
        assertFalse(off.bool("enabled")!!)
        assertEquals(JsonNull, off["nextRunAt"])
        assertEquals(JsonNull, off["lastRunAt"])
        assertEquals(JsonNull, off["lastResult"])
        assertEquals(JsonNull, off["lastError"])
        assertEquals("自动预热已关闭", off.str("scheduleSummary"))
        assertEquals(300L, off.long("interval"))
    }

    // ---- 配置 JSON ----

    @Test
    fun configJsonRoundTripAndUnknownKeysIgnored() {
        val cfg = WarmupConfig(
            enabled = true,
            scheduleMode = WarmupScheduleMode.DAILY,
            weeklyDays = listOf(1, 3),
            runTime = "09:30",
            everyDays = 2,
            everyHours = 7,
            cooldownHours = 3,
            onlyFullWindow = false,
            prompt = "hi",
            providers = mapOf(
                "p" to ProviderWarmupRule(
                    enabled = true,
                    accountScope = "selected",
                    accountIds = listOf("a1"),
                    targets = mapOf("default" to "m1"),
                ),
            ),
        )
        val text = Aw.configToJson(cfg)
        assertEquals(cfg, Aw.configFromJson(text))
        val withExtra = text.dropLast(1) + ",\"legacyExtra\":123}"
        assertEquals(cfg, Aw.configFromJson(withExtra))
        // 空 JSON 对象 → 默认配置（serde default）
        assertEquals(WarmupConfig(), Aw.configFromJson("{}"))
    }

    @Test
    fun configJsonInvalidOrUnnormalizableFallsBackToDefault() {
        assertEquals(WarmupConfig(), Aw.configFromJson("{not json"))
        assertEquals(WarmupConfig(), Aw.configFromJson(null))
        assertEquals(WarmupConfig(), Aw.configFromJson("   "))
        assertEquals(WarmupConfig(), Aw.configFromJson("""{"enabled":true,"scheduleMode":"yearly"}"""))
        // 启用 + 按周无星期：normalize 失败 → 回落默认（上游 load_config 行为）
        assertEquals(
            WarmupConfig(),
            Aw.configFromJson("""{"enabled":true,"scheduleMode":"weekly","weeklyDays":[]}"""),
        )
        // 未启用 + 按周无星期：normalize 回落 [1]
        assertEquals(
            listOf(1),
            Aw.configFromJson("""{"scheduleMode":"weekly","weeklyDays":[]}""").weeklyDays,
        )
        // 未知字段按默认补齐；run_time 规范为 HH:mm
        val partial = Aw.configFromJson("""{"enabled":true,"runTime":"7:5","everyHours":999}""")
        assertEquals("07:05", partial.runTime)
        assertEquals(168, partial.everyHours)
        assertTrue(partial.onlyFullWindow)
    }

    @Test
    fun stateJsonRoundTripAndInvalidFallback() {
        val st = WarmupState(
            lastRunAt = 100,
            lastAutoRunAt = 200,
            lastScanAt = 300,
            nextRunAt = 400,
            lastResult = "ok",
            lastError = "bad",
            cooldowns = mapOf("a:default" to 500L),
        )
        assertEquals(st, Aw.stateFromJson(Aw.stateToJson(st)))
        assertEquals(WarmupState(), Aw.stateFromJson("not json"))
        assertEquals(WarmupState(), Aw.stateFromJson(null))
        assertEquals(WarmupState(), Aw.stateFromJson("{}"))
    }

    @Test
    fun manualRequestJsonDefaultsAndFields() {
        val def = checkNotNull(Aw.manualRequestFromJson("""{"accountIds":["a1"]}"""))
        assertEquals(ManualWarmupRequest(accountIds = listOf("a1")), def)
        assertTrue(def.onlyFullWindow)
        assertNull(def.windowTarget)
        assertNull(def.prompt)
        assertTrue(def.targets.isEmpty())
        assertTrue(def.groupIds.isEmpty())

        val full = checkNotNull(Aw.manualRequestFromJson(
            """{"accountIds":["a1","a2"],"onlyFullWindow":false,"windowTarget":"5h","prompt":" hi ","groupIds":["default"],"targets":{"p":{"default":"m1"}}}""",
        ))
        assertEquals(false, full.onlyFullWindow)
        assertEquals(WarmupWindowTarget.FIVE_HOUR, full.windowTarget)
        assertEquals(" hi ", full.prompt)
        assertEquals(listOf("a1", "a2"), full.accountIds)
        assertEquals(listOf("default"), full.groupIds)
        assertEquals(mapOf("p" to mapOf("default" to "m1")), full.targets)

        assertNull(Aw.manualRequestFromJson("nope"))
        assertNull(Aw.manualRequestFromJson(null))
    }

    // ---- 满额窗口判定（上游 targets.rs 测试复刻） ----

    @Test
    fun inspectGroupFullnessSlidingTickingAndFlagged() {
        // 上游 inspect_group_fullness_treats_sliding_full_window_as_full_then_unstarted_then_ticking
        val sliding = WarmupUsageRecord(
            usage = usage(slidingRow(now + 604_790_000L)),
            lastSuccessAt = now,
        )
        assertEquals(
            WindowFullness.FULL_UNSTARTED,
            Aw.inspectGroupFullness(sliding.usage, sliding.lastSuccessAt, "default", WarmupWindowTarget.WEEKLY),
        )
        val ticking = WarmupUsageRecord(
            usage = usage(slidingRow(now + 600_000_000L)),
            lastSuccessAt = now,
        )
        assertEquals(
            WindowFullness.ALREADY_ACTIVE,
            Aw.inspectGroupFullness(ticking.usage, ticking.lastSuccessAt, "default", WarmupWindowTarget.WEEKLY),
        )
        val flagged = WarmupUsageRecord(
            usage = usage(activeRow()),
            lastSuccessAt = now,
        )
        assertEquals(
            WindowFullness.ALREADY_ACTIVE,
            Aw.inspectGroupFullness(flagged.usage, flagged.lastSuccessAt, "default", WarmupWindowTarget.WEEKLY),
        )
    }

    @Test
    fun inspectGroupFullnessIgnoresAuxiliarySparkRowWhenMainWindowPresent() {
        // 上游 inspect_group_fullness_ignores_auxiliary_spark_window
        val spark = win(
            "key" to str("GPT-5.3-Codex-Spark:secondary"),
            "window" to str("weekly"),
            "remainingPercent" to dbl(100.0),
        )
        val main = win(
            "window" to str("weekly"),
            "remainingPercent" to dbl(80.0),
            "resetsAt" to JsonPrimitive(now + 500_000_000L),
        )
        val fullness = Aw.inspectGroupFullness(usage(spark, main), now, "default", WarmupWindowTarget.WEEKLY)
        assertEquals(WindowFullness.ALREADY_ACTIVE, fullness)
        // 若辅助行是唯一窗口行，则照常参与判定（满额未开始）
        assertEquals(WindowFullness.FULL_UNSTARTED, Aw.inspectGroupFullness(usage(spark), now, "default", WarmupWindowTarget.WEEKLY))
    }

    @Test
    fun inspectGroupFullnessSkipsAsideAndUnlimitedRows() {
        val rows = arrayOf(
            win("window" to str("weekly"), "remainingPercent" to dbl(100.0), "aside" to bool(true)),
            win("window" to str("weekly"), "remainingPercent" to dbl(100.0), "unlimited" to bool(true)),
        )
        assertEquals(WindowFullness.UNKNOWN, Aw.inspectGroupFullness(usage(*rows), now, "default", WarmupWindowTarget.WEEKLY))
        // 混合：aside/unlimited 行跳过，正常行决定结果
        val mixed = usage(
            win("window" to str("weekly"), "remainingPercent" to dbl(100.0), "aside" to bool(true)),
            win("window" to str("weekly"), "remainingPercent" to dbl(30.0)),
        )
        assertEquals(WindowFullness.ALREADY_ACTIVE, Aw.inspectGroupFullness(mixed, now, "default", WarmupWindowTarget.WEEKLY))
    }

    @Test
    fun inspectGroupFullnessTargetGroupFilterAndFallback() {
        val u = usage(
            win("group" to str("Claude/GPT"), "window" to str("weekly"), "remainingPercent" to dbl(40.0)),
            win("group" to str("Gemini"), "window" to str("weekly"), "remainingPercent" to dbl(100.0)),
            win("group" to str("gemini"), "window" to str("weekly"), "remainingPercent" to dbl(100.0)),
        )
        // 指定分组：仅匹配行参与（ASCII 忽略大小写）
        assertEquals(WindowFullness.FULL_UNSTARTED, Aw.inspectGroupFullness(u, now, "Gemini", WarmupWindowTarget.WEEKLY))
        assertEquals(WindowFullness.ALREADY_ACTIVE, Aw.inspectGroupFullness(u, now, "Claude/GPT", WarmupWindowTarget.WEEKLY))
        assertEquals(WindowFullness.ALREADY_ACTIVE, Aw.inspectGroupFullness(u, now, "claude/gpt", WarmupWindowTarget.WEEKLY))
        assertEquals(WindowFullness.UNKNOWN, Aw.inspectGroupFullness(u, now, "UnknownGroup", WarmupWindowTarget.WEEKLY))
        // default / 空：匹配全部行，任一满额即 FULL_UNSTARTED
        assertEquals(WindowFullness.FULL_UNSTARTED, Aw.inspectGroupFullness(u, now, "default", WarmupWindowTarget.WEEKLY))
        assertEquals(WindowFullness.FULL_UNSTARTED, Aw.inspectGroupFullness(u, now, "", WarmupWindowTarget.WEEKLY))

        // 目标窗口回退：weekly 目标只有短窗口行 → 用全部匹配行；5h 目标只有长窗口行 → 用全部匹配行
        val shortOnly = usage(win("window" to str("5h"), "remainingPercent" to dbl(100.0)))
        assertEquals(WindowFullness.FULL_UNSTARTED, Aw.inspectGroupFullness(shortOnly, now, "default", WarmupWindowTarget.WEEKLY))
        val longOnly = usage(win("window" to str("weekly"), "remainingPercent" to dbl(100.0)))
        assertEquals(WindowFullness.FULL_UNSTARTED, Aw.inspectGroupFullness(longOnly, now, "default", WarmupWindowTarget.FIVE_HOUR))
        // monthly 视为长窗口；daily 视为短窗口
        val monthly = usage(win("window" to str("monthly"), "remainingPercent" to dbl(50.0)))
        assertEquals(WindowFullness.ALREADY_ACTIVE, Aw.inspectGroupFullness(monthly, now, "default", WarmupWindowTarget.WEEKLY))
        val daily = usage(win("window" to str("daily"), "remainingPercent" to dbl(50.0)))
        assertEquals(WindowFullness.ALREADY_ACTIVE, Aw.inspectGroupFullness(daily, now, "default", WarmupWindowTarget.FIVE_HOUR))
        // either：用全部匹配行，任一满额即 FULL_UNSTARTED
        val either = usage(
            win("window" to str("weekly"), "remainingPercent" to dbl(20.0)),
            win("window" to str("5h"), "remainingPercent" to dbl(100.0)),
        )
        assertEquals(WindowFullness.FULL_UNSTARTED, Aw.inspectGroupFullness(either, now, "default", WarmupWindowTarget.EITHER))
    }

    @Test
    fun inspectGroupFullnessMissingUsageIsUnknown() {
        assertEquals(WindowFullness.UNKNOWN, Aw.inspectGroupFullness(null, now, "default", WarmupWindowTarget.WEEKLY))
        assertEquals(WindowFullness.UNKNOWN, Aw.inspectGroupFullness(JsonObject(emptyMap()), now, "default", WarmupWindowTarget.WEEKLY))
        assertEquals(
            WindowFullness.UNKNOWN,
            Aw.inspectGroupFullness(buildJsonObject { put("windows", str("nope")) }, now, "default", WarmupWindowTarget.WEEKLY),
        )
        // 行缺失 remainingPercent → 跳过
        assertEquals(
            WindowFullness.UNKNOWN,
            Aw.inspectGroupFullness(usage(win("window" to str("weekly"))), now, "default", WarmupWindowTarget.WEEKLY),
        )
    }

    @Test
    fun inspectGroupFullnessAcceptsStringPercent() {
        val numericString = usage(win("window" to str("weekly"), "remainingPercent" to str("100")))
        assertEquals(WindowFullness.FULL_UNSTARTED, Aw.inspectGroupFullness(numericString, now, "default", WarmupWindowTarget.WEEKLY))
        val unparsable = usage(win("window" to str("weekly"), "remainingPercent" to str("100%")))
        assertEquals(WindowFullness.UNKNOWN, Aw.inspectGroupFullness(unparsable, now, "default", WarmupWindowTarget.WEEKLY))
    }

    @Test
    fun windowHasActiveCountdownToleranceAndBoundaries() {
        val base = win(
            "window" to str("weekly"),
            "resetsAt" to JsonPrimitive(now + 604_680_000L),
            "windowSeconds" to dbl(604_800.0),
        )
        // remaining == duration - 120_000 → 活跃倒计时
        assertTrue(Aw.windowHasActiveCountdown(base, "weekly", now))
        // remaining 多 1ms → 仍视为滑动的满额未开始
        val sliding = win("window" to str("weekly"), "resetsAt" to JsonPrimitive(now + 604_680_001L), "windowSeconds" to dbl(604_800.0))
        assertFalse(Aw.windowHasActiveCountdown(sliding, "weekly", now))
        // 无 windowSeconds 时用推断周期：5h → 5h
        val five = win("window" to str("5h"), "resetsAt" to JsonPrimitive(now + 5L * 3_600_000L - 120_000L))
        assertTrue(Aw.windowHasActiveCountdown(five, "5h", now))
        val fiveSliding = win("window" to str("5h"), "resetsAt" to JsonPrimitive(now + 5L * 3_600_000L))
        assertFalse(Aw.windowHasActiveCountdown(fiveSliding, "5h", now))
        // observedAt 无效 / resetsAt 已过 / 未知窗口 → false
        assertFalse(Aw.windowHasActiveCountdown(base, "weekly", 0L))
        assertFalse(Aw.windowHasActiveCountdown(win("window" to str("weekly"), "resetsAt" to JsonPrimitive(now)), "weekly", now))
        assertFalse(Aw.windowHasActiveCountdown(win("window" to str("other"), "resetsAt" to JsonPrimitive(now + 1000L)), "other", now))
        // resetsAt 非整数（字符串 / 浮点）不接受
        assertFalse(Aw.windowHasActiveCountdown(win("window" to str("weekly"), "resetsAt" to str("12345"), "windowSeconds" to dbl(604800.0)), "weekly", now))
        assertFalse(Aw.windowHasActiveCountdown(win("window" to str("weekly"), "resetsAt" to dbl(1.5), "windowSeconds" to dbl(604800.0)), "weekly", now))
    }

    // ---- 模型轻重排序（上游 targets.rs 测试复刻） ----

    @Test
    fun pickLightestModelDeprioritizesSpark() {
        // 上游 pick_lightest_model_deprioritizes_spark
        assertEquals(
            "gpt-5.4-mini",
            Aw.pickLightestModel(listOf("gpt-5.3-codex-spark", "gpt-5.4", "gpt-5.4-mini")),
        )
        assertEquals(
            "gpt-5.4",
            Aw.pickLightestModel(listOf("gpt-5.3-codex-spark", "gpt-5.4")),
        )
    }

    @Test
    fun pickLightestModelRankingAndTies() {
        assertEquals("", Aw.pickLightestModel(emptyList()))
        assertEquals("claude-haiku-4", Aw.pickLightestModel(listOf("claude-opus-4", "claude-haiku-4")))
        // nano（0 分）优先于 mini（1 分）
        assertEquals("gpt-5.4-nano", Aw.pickLightestModel(listOf("gpt-5.4-mini", "gpt-5.4-nano")))
        // 同级同长 → 先出现者胜出（上游 pick_lightest_model 严格小于才替换）
        assertEquals("b-mini", Aw.pickLightestModel(listOf("b-mini", "a-mini")))
        assertEquals("flash-x", Aw.pickLightestModel(listOf("opus-max", "flash-x")))
        assertEquals("aa-lite", Aw.pickLightestModel(listOf("longmodelname-fast", "aa-lite")))
        assertEquals("x-sonnet", Aw.pickLightestModel(listOf("zzz-unknown-model", "x-sonnet")))
        assertEquals("x-lite", Aw.pickLightestModel(listOf("opus-pro-max", "x-lite")))
        assertEquals(0 to 10, Aw.lightModelRank("flash-lite"))
        assertEquals(9 to 19, Aw.lightModelRank("gpt-5.3-codex-spark"))
        assertEquals(1 to 14, Aw.lightModelRank("codex-mini-100"))
        assertEquals(listOf("m-nano", "m-mini", "m-sonnet"), Aw.sortChatModels(listOf("m-sonnet", "m-mini", "m-nano")))
        assertEquals(listOf("a-mini", "b-mini"), Aw.sortChatModels(listOf("b-mini", "a-mini")))
    }

    // ---- 启发式与账号名 ----

    @Test
    fun groupMatchesModelHeuristicFollowsUpstreamRules() {
        assertTrue(Aw.groupMatchesModelHeuristic("default", "anything"))
        assertTrue(Aw.groupMatchesModelHeuristic("默认配额", "anything"))
        assertTrue(Aw.groupMatchesModelHeuristic("Claude/GPT", "claude-sonnet-4"))
        assertTrue(Aw.groupMatchesModelHeuristic("Claude/GPT", "gpt-5.4"))
        assertFalse(Aw.groupMatchesModelHeuristic("Claude/GPT", "gemini-2.5-pro"))
        assertTrue(Aw.groupMatchesModelHeuristic("GPT-4 Group", "gpt-5"))
        assertFalse(Aw.groupMatchesModelHeuristic("ab/cd", "abcd"))
        assertTrue(Aw.groupMatchesModelHeuristic("Mystery", "mystery-model"))
    }

    @Test
    fun accountDisplayNamePriorityOrder() {
        assertEquals(
            "My Name",
            Aw.accountDisplayName(obj("nameCustom" to bool(true), "name" to str("My Name"), "nickname" to str("Nick"))),
        )
        // nameCustom 但 name 为空白 → 走回退链（nickname 优先于 name）
        assertEquals(
            "Nick",
            Aw.accountDisplayName(obj("nameCustom" to bool(true), "name" to str("  "), "nickname" to str("Nick"))),
        )
        assertEquals(
            "Nick",
            Aw.accountDisplayName(obj("nameCustom" to bool(false), "name" to str("Name"), "nickname" to str("Nick"))),
        )
        assertEquals(
            "Email",
            Aw.accountDisplayName(obj("name" to str(" "), "email" to str("Email"), "id" to str("acc-1"))),
        )
        assertEquals("acc-1", Aw.accountDisplayName(obj("id" to str("acc-1"))))
        assertEquals("", Aw.accountDisplayName(JsonObject(emptyMap())))
    }

    @Test
    fun isChatModelFiltersNonChatAndImage() {
        assertTrue(Aw.isChatModel("p", "gpt-5.4"))
        assertFalse(Aw.isChatModel("p", "  "))
        assertFalse(Aw.isChatModel("p", "gpt-image-1"))
        assertFalse(Aw.isChatModel("p", "text-embedding-3-large") { _, m -> m.contains("embedding") })
        assertFalse(Aw.isChatModel("p", "whatever") { _, _ -> true })
    }

    // ---- 提供商选项聚合 ----

    @Test
    fun buildProviderOptionDefaultGroupWhenNoUsageGroups() {
        val accounts = listOf(
            obj("id" to str("a1"), "enabled" to bool(true), "name" to str("Acc1")),
            obj("id" to str("a2"), "name" to str("Acc2")),
        )
        val usageMap = mapOf(
            "a1" to WarmupUsageView(usage = usage(win("window" to str("weekly"), "remainingPercent" to dbl(100.0))), observedAt = 0L),
        )
        val opt = Aw.buildProviderOption(
            providerId = "p",
            label = "Provider P",
            accounts = accounts,
            usageOf = { usageMap[it] },
            accountIdOf = { it.str("id") },
            chatModels = listOf("gpt-5.4", "gpt-5.4-mini"),
        )
        assertEquals("p", opt.id)
        assertEquals("Provider P", opt.label)
        assertEquals(1, opt.groups.size)
        val g = opt.groups[0]
        assertEquals("default", g.id)
        assertEquals("默认配额", g.name)
        assertEquals(listOf("gpt-5.4-mini", "gpt-5.4"), g.models)
        assertEquals("gpt-5.4-mini", g.defaultModel)

        assertEquals(2, opt.accounts.size)
        val a1 = opt.accounts[0]
        assertEquals("a1", a1.id)
        assertEquals("Acc1", a1.name)
        assertTrue(a1.enabled)
        assertTrue(a1.hasUnstartedWeekly)
        assertTrue(a1.hasUnstarted5h)
        val a2 = opt.accounts[1]
        assertEquals("Acc2", a2.name)
        assertTrue(a2.enabled)
        assertFalse(a2.hasUnstartedWeekly)
        assertFalse(a2.hasUnstarted5h)
    }

    @Test
    fun buildProviderOptionGroupsFromUsageAndHeuristic() {
        val accounts = listOf(obj("id" to str("a1"), "enabled" to bool(true), "name" to str("Acc 1")))
        val usageWithModels = buildJsonObject {
            put("windows", JsonArray(listOf(win("group" to str("Claude/GPT"), "window" to str("weekly"), "remainingPercent" to dbl(100.0)))))
            put("models", JsonArray(listOf(win("id" to str("claude-sonnet-4"), "group" to str("Claude/GPT")))))
        }
        val opt = Aw.buildProviderOption(
            providerId = "p",
            accounts = accounts,
            usageOf = { WarmupUsageView(usage = usageWithModels, observedAt = 0L) },
            accountIdOf = { it.str("id") },
            chatModels = listOf("claude-sonnet-4", "gpt-5-mini", "nano-x"),
        )
        assertEquals(1, opt.groups.size)
        val g = opt.groups[0]
        assertEquals("Claude/GPT", g.id)
        assertEquals("Claude/GPT", g.name)
        // 用量模型 + 启发式命中目录模型（"gpt" 命中 gpt-5-mini；nano-x 不命中），按轻重排序
        assertEquals(listOf("gpt-5-mini", "claude-sonnet-4"), g.models)
        assertEquals("gpt-5-mini", g.defaultModel)
        assertTrue(opt.accounts[0].hasUnstartedWeekly)
    }

    @Test
    fun buildProviderOptionUnknownGroupFallsBackToCatalogOrder() {
        val usageMystery = usage(win("group" to str("Mystery"), "window" to str("weekly"), "remainingPercent" to dbl(100.0)))
        val opt = Aw.buildProviderOption(
            providerId = "p",
            accounts = listOf(obj("id" to str("a1"))),
            usageOf = { WarmupUsageView(usage = usageMystery, observedAt = 0L) },
            accountIdOf = { it.str("id") },
            chatModels = listOf("z-model", "a-model"),
        )
        val g = opt.groups[0]
        assertEquals("Mystery", g.id)
        // 启发式无命中 → 目录对话模型原样（保持目录顺序），defaultModel 取轻量排序首项
        assertEquals(listOf("z-model", "a-model"), g.models)
        assertEquals("z-model", g.defaultModel)
    }

    // ---- 步骤构建 ----

    @Test
    fun buildStepsFromConfigFiltersAndFlags() {
        val option = baseOption()
        val cfg = WarmupConfig(
            windowTarget = WarmupWindowTarget.FIVE_HOUR,
            prompt = "  hi  ",
            providers = mapOf(
                "p" to ProviderWarmupRule(
                    enabled = true,
                    accountScope = "selected",
                    accountIds = listOf("a1", "a2"),
                    targets = mapOf("g1" to "m1", "default" to "m0"),
                ),
                "disabled" to ProviderWarmupRule(enabled = false, targets = mapOf("default" to "m0")),
                "empty" to ProviderWarmupRule(enabled = true),
                "unknown" to ProviderWarmupRule(enabled = true, targets = mapOf("default" to "m0")),
            ),
        )
        val steps = Aw.buildStepsFromConfig(cfg, listOf(option), enforceCooldown = false)
        assertEquals(2, steps.size)
        assertEquals(
            WarmupStep("p", "a1", "g1", "Group One", "m1", "hi", true, WarmupWindowTarget.FIVE_HOUR, null, true),
            steps[0],
        )
        assertEquals(
            WarmupStep("p", "a1", "default", "默认配额", "m0", "hi", true, WarmupWindowTarget.FIVE_HOUR, null, true),
            steps[1],
        )
    }

    @Test
    fun buildStepsFromConfigAllEnabledAndUnknownGroupNameFallback() {
        val option = baseOption()
        val cfg = WarmupConfig(
            providers = mapOf(
                "p" to ProviderWarmupRule(
                    enabled = true,
                    accountScope = "all_enabled",
                    targets = mapOf("g-unknown" to "m9", "default" to "m0"),
                ),
            ),
        )
        val steps = Aw.buildStepsFromConfig(cfg, listOf(option), enforceCooldown = false)
        // 账号：a1、a3（a2 禁用） × 分组：g-unknown、default
        assertEquals(4, steps.size)
        assertEquals("a1", steps[0].accountId)
        assertEquals("g-unknown", steps[0].groupId)
        assertEquals("g-unknown", steps[0].groupName)
        assertEquals("default", steps[1].groupId)
        assertEquals("默认配额", steps[1].groupName)
        assertEquals("a3", steps[2].accountId)
        assertEquals("g-unknown", steps[2].groupName)
        assertEquals("默认配额", steps[3].groupName)
    }

    @Test
    fun buildStepsFromConfigOnResetForcesOnlyFullAndCooldown() {
        val option = baseOption()
        val resetCfg = WarmupConfig(
            enabled = true,
            scheduleMode = WarmupScheduleMode.ON_RESET,
            onlyFullWindow = false,
            cooldownHours = 6,
            providers = mapOf("p" to ProviderWarmupRule(enabled = true, targets = mapOf("default" to "m0"))),
        )
        val withCooldown = Aw.buildStepsFromConfig(resetCfg, listOf(option), enforceCooldown = true)
        assertEquals(2, withCooldown.size)
        assertTrue(withCooldown.all { it.onlyFullWindow })
        assertTrue(withCooldown.all { it.checkCooldownHours == 6 })
        assertTrue(withCooldown.all { it.skipKnownUnusable })

        val noCooldown = Aw.buildStepsFromConfig(resetCfg, listOf(option), enforceCooldown = false)
        assertTrue(noCooldown.all { it.onlyFullWindow })
        assertTrue(noCooldown.all { it.checkCooldownHours == null })

        // 非 on_reset 模式：enforceCooldown 不生效，onlyFullWindow 取配置值
        val weeklyCfg = WarmupConfig(
            enabled = true,
            onlyFullWindow = false,
            cooldownHours = 6,
            providers = mapOf("p" to ProviderWarmupRule(enabled = true, targets = mapOf("default" to "m0"))),
        )
        val weekly = Aw.buildStepsFromConfig(weeklyCfg, listOf(option), enforceCooldown = true)
        assertTrue(weekly.all { !it.onlyFullWindow })
        assertTrue(weekly.all { it.checkCooldownHours == null })
    }

    @Test
    fun buildStepsForManualDedupesAndUsesExplicitTargets() {
        val option = baseOption()
        val accounts = mapOf(
            "a1" to obj("id" to str("a1"), "provider" to str("p")),
            "a2" to obj("id" to str("a2"), "provider" to str("p")),
        )
        val saved = WarmupConfig(prompt = "saved", windowTarget = WarmupWindowTarget.WEEKLY)
        val request = ManualWarmupRequest(
            accountIds = listOf(" a1 ", "a1", "", "missing", "a2"),
            targets = mapOf("p" to mapOf("G1" to "explicit-model", "default" to "   ")),
            groupIds = emptyList(),
            onlyFullWindow = false,
            windowTarget = WarmupWindowTarget.FIVE_HOUR,
            prompt = "  manual prompt ",
        )
        val steps = Aw.buildStepsForManual(
            request = request,
            savedConfig = saved,
            options = listOf(option),
            accountById = { accounts[it] },
            providerOfAccount = { it.str("provider") ?: "" },
        )
        assertEquals(4, steps.size)
        // default 分组的显式模型为空白 → 回落分组默认模型；G1 大小写不敏感命中 g1
        assertEquals(
            WarmupStep("p", "a1", "default", "默认配额", "m0", "manual prompt", false, WarmupWindowTarget.FIVE_HOUR, null, false),
            steps[0],
        )
        assertEquals(
            WarmupStep("p", "a1", "g1", "Group One", "explicit-model", "manual prompt", false, WarmupWindowTarget.FIVE_HOUR, null, false),
            steps[1],
        )
        assertEquals("a2", steps[2].accountId)
        assertEquals("m0", steps[2].model)
        assertEquals("a2", steps[3].accountId)
        assertEquals("explicit-model", steps[3].model)
    }

    @Test
    fun buildStepsForManualGroupIdsAndSavedConfigFallback() {
        val option = baseOption()
        val accounts = mapOf("a1" to obj("id" to str("a1"), "provider" to str("p")))
        val saved = WarmupConfig(
            prompt = "saved",
            providers = mapOf("p" to ProviderWarmupRule(targets = mapOf("g1" to "saved-model"))),
        )
        val byGroupIds = Aw.buildStepsForManual(
            request = ManualWarmupRequest(accountIds = listOf("a1"), groupIds = listOf("DEFAULT")),
            savedConfig = saved,
            options = listOf(option),
            accountById = { accounts[it] },
            providerOfAccount = { it.str("provider") ?: "" },
        )
        assertEquals(1, byGroupIds.size)
        assertEquals("default", byGroupIds[0].groupId)
        assertEquals("m0", byGroupIds[0].model)
        assertEquals("saved", byGroupIds[0].prompt)
        assertEquals(WarmupWindowTarget.WEEKLY, byGroupIds[0].windowTarget)
        assertTrue(byGroupIds[0].onlyFullWindow)

        val savedModel = Aw.buildStepsForManual(
            request = ManualWarmupRequest(accountIds = listOf("a1"), groupIds = listOf("g1")),
            savedConfig = saved,
            options = listOf(option),
            accountById = { accounts[it] },
            providerOfAccount = { it.str("provider") ?: "" },
        )
        assertEquals("saved-model", savedModel[0].model)
        assertEquals("Group One", savedModel[0].groupName)

        // 请求无 groupIds 且无显式 targets → 该提供商全部选项分组
        val allGroups = Aw.buildStepsForManual(
            request = ManualWarmupRequest(accountIds = listOf("a1"), prompt = "  "),
            savedConfig = saved,
            options = listOf(option),
            accountById = { accounts[it] },
            providerOfAccount = { it.str("provider") ?: "" },
        )
        assertEquals(listOf("default", "g1"), allGroups.map { it.groupId })
        assertEquals("你好", allGroups[0].prompt)
        assertEquals("m0", allGroups[0].model)
        assertEquals("saved-model", allGroups[1].model)
    }

    @Test
    fun buildStepsForManualErrors() {
        val option = baseOption()
        val accounts = mapOf("a1" to obj("id" to str("a1"), "provider" to str("p")))
        val saved = WarmupConfig()
        val byId: (String) -> JsonObject? = { accounts[it] }
        val providerOf: (JsonObject) -> String = { it.str("provider") ?: "" }

        val empty = assertThrows(IllegalArgumentException::class.java) {
            Aw.buildStepsForManual(ManualWarmupRequest(accountIds = emptyList()), saved, listOf(option), byId, providerOf)
        }
        assertEquals("请至少选择一个要预热的账号", empty.message)

        val unknown = assertThrows(IllegalArgumentException::class.java) {
            Aw.buildStepsForManual(ManualWarmupRequest(accountIds = listOf("missing", " ")), saved, listOf(option), byId, providerOf)
        }
        assertEquals("所选账号没有可预热的配额分组或可用模型", unknown.message)

        val noGroupMatch = assertThrows(IllegalArgumentException::class.java) {
            Aw.buildStepsForManual(
                ManualWarmupRequest(accountIds = listOf("a1"), targets = mapOf("p" to mapOf("nope" to "x"))),
                saved,
                listOf(option),
                byId,
                providerOf,
            )
        }
        assertEquals("所选账号没有可预热的配额分组或可用模型", noGroupMatch.message)
    }

    // ---- 执行前判定 ----

    @Test
    fun gateSkipsMissingDisabledAndBlankModel() {
        val step = baseStep().copy(onlyFullWindow = false)
        val missing = Aw.gateStep(step, null, "Provider P", WarmupUsageRecord(), WarmupState(), now, anyLabel)
        assertEquals(WarmupGate.Skip("skipped", "已跳过", "账号已不存在，未执行预热"), missing)

        val disabled = obj("id" to str("a1"), "enabled" to bool(false))
        val gDisabled = Aw.gateStep(step, disabled, "Provider P", WarmupUsageRecord(), WarmupState(), now, anyLabel)
        assertEquals(WarmupGate.Skip("skipped", "已跳过", "账号已禁用，自动跳过"), gDisabled)

        val blank = step.copy(model = "  ")
        val gBlank = Aw.gateStep(blank, accountP, "Provider P", WarmupUsageRecord(), WarmupState(), now, anyLabel)
        assertEquals(
            WarmupGate.Skip("failed", "预热失败", "Provider P 没有可用的对话模型，请先刷新模型目录或在预热配置中指定模型"),
            gBlank,
        )
    }

    @Test
    fun gateSkipsMissingGroupAndKnownUnusable() {
        val namedRec = WarmupUsageRecord(
            usage = usage(win("group" to str("Gemini"), "window" to str("weekly"), "remainingPercent" to dbl(100.0))),
        )
        val groupStep = baseStep().copy(groupId = "Claude/GPT", groupName = "Claude/GPT")
        val gGroup = Aw.gateStep(groupStep, accountP, "Provider P", namedRec, WarmupState(), now, anyLabel)
        assertEquals(
            WarmupGate.Skip("skipped", "已跳过", "该账号当前套餐不含「Claude/GPT」配额分组，自动跳过"),
            gGroup,
        )

        val relogin = obj(
            "id" to str("a1"),
            "enabled" to bool(true),
            "needsRelogin" to bool(true),
            "needsReloginReason" to str("授权已撤销"),
        )
        val gRelogin = Aw.gateStep(baseStep(), relogin, "Provider P", WarmupUsageRecord(), WarmupState(), now, anyLabel)
        assertEquals(WarmupGate.Skip("skipped", "已跳过", "账号需要重新登录（授权已撤销），自动跳过"), gRelogin)

        // skipKnownUnusable=false（单账号手测 / 重试）→ 实时探测，不按已知不可用跳过
        val probeStep = baseStep().copy(skipKnownUnusable = false)
        assertEquals(WarmupGate.Proceed, Aw.gateStep(probeStep, relogin, "Provider P", WarmupUsageRecord(), WarmupState(), now, anyLabel))
        // skipKnownUnusable=false 但缺分组仍跳过
        val gProbeGroup = Aw.gateStep(probeStep.copy(groupId = "Claude/GPT", groupName = "Claude/GPT"), accountP, "Provider P", namedRec, WarmupState(), now, anyLabel)
        assertTrue(gProbeGroup is WarmupGate.Skip)

        // 错误码 → 标签映射 + 消息拼接
        val eligRec = WarmupUsageRecord(error = "官方报告该账号不符合 Antigravity 使用资格", code = "antigravity_eligibility")
        val label: (String?, String?) -> String? = { _, code ->
            if (code == "antigravity_eligibility") "账号不符合官方使用资格，自动跳过" else null
        }
        val gElig = Aw.gateStep(baseStep(), accountP, "Provider P", eligRec, WarmupState(), now, label)
        assertEquals(
            WarmupGate.Skip("skipped", "已跳过", "账号不符合官方使用资格，自动跳过：官方报告该账号不符合 Antigravity 使用资格"),
            gElig,
        )
    }

    @Test
    fun gateSkipsCooldownBeforeFullnessAndActiveWindow() {
        val fullStep = baseStep().copy(onlyFullWindow = true)
        val activeRec = WarmupUsageRecord(
            usage = usage(win("window" to str("weekly"), "remainingPercent" to dbl(80.0))),
            lastSuccessAt = now,
        )
        val gActive = Aw.gateStep(fullStep, accountP, "Provider P", activeRec, WarmupState(), now, anyLabel)
        assertEquals(WarmupGate.Skip("skipped", "已跳过", "默认配额 的每周窗口已在倒计时中，自动跳过"), gActive)

        // 冷却判定先于满额判定：同时命中时报告「冷却中」
        val coolStep = fullStep.copy(checkCooldownHours = 4)
        val state = WarmupState(cooldowns = mapOf("a1:default" to now - 3L * 3_600_000L))
        val gCool = Aw.gateStep(coolStep, accountP, "Provider P", activeRec, state, now, anyLabel)
        assertEquals(WarmupGate.Skip("skipped", "冷却中", "默认配额 仍在 4 小时冷却期内，自动跳过"), gCool)

        // onlyFullWindow=false 时不看满额状态
        assertEquals(WarmupGate.Proceed, Aw.gateStep(baseStep(), accountP, "Provider P", activeRec, WarmupState(), now, anyLabel))

        // 5h 目标文案
        val fiveStep = fullStep.copy(windowTarget = WarmupWindowTarget.FIVE_HOUR)
        val fiveActive = WarmupUsageRecord(
            usage = usage(win("key" to str("k"), "window" to str("5h"), "remainingPercent" to dbl(70.0), "resetsAt" to JsonPrimitive(now + 3_600_000L))),
            lastSuccessAt = now,
        )
        val gFive = Aw.gateStep(fiveStep, accountP, "Provider P", fiveActive, WarmupState(), now, anyLabel)
        assertEquals(WarmupGate.Skip("skipped", "已跳过", "默认配额 的5 小时窗口已在倒计时中，自动跳过"), gFive)
    }

    @Test
    fun gateProceedsWhenFullOrUnknown() {
        val fullStep = baseStep().copy(onlyFullWindow = true)
        val sliding = WarmupUsageRecord(
            usage = usage(slidingRow(now + 604_795_000L)),
            lastSuccessAt = now,
        )
        assertEquals(WarmupGate.Proceed, Aw.gateStep(fullStep, accountP, "Provider P", sliding, WarmupState(), now, anyLabel))
        // 未知额度不跳过
        assertEquals(WarmupGate.Proceed, Aw.gateStep(fullStep, accountP, "Provider P", WarmupUsageRecord(), WarmupState(), now, anyLabel))
        // 冷却边界：恰好等于冷却时长 → 不在冷却期（严格小于）
        val coolStep = baseStep().copy(checkCooldownHours = 4)
        val atBoundary = WarmupState(cooldowns = mapOf("a1:default" to now - 4L * 3_600_000L))
        assertEquals(WarmupGate.Proceed, Aw.gateStep(coolStep, accountP, "Provider P", WarmupUsageRecord(), atBoundary, now, anyLabel))
    }

    // ---- 跳过原因 ----

    @Test
    fun accountMissingGroupReasonScenarios() {
        val freeRec = WarmupUsageRecord(
            usage = usage(win("group" to str("Gemini"), "window" to str("weekly"), "remainingPercent" to dbl(100.0))),
        )
        assertEquals(
            "该账号当前套餐不含「Claude/GPT」配额分组，自动跳过",
            Aw.accountMissingGroupReason(freeRec, "Claude/GPT", "Claude/GPT"),
        )
        assertNull(Aw.accountMissingGroupReason(freeRec, "Gemini", "Gemini"))
        assertNull(Aw.accountMissingGroupReason(freeRec, "gemini", "Gemini"))
        assertNull(Aw.accountMissingGroupReason(freeRec, "default", "默认配额"))
        assertNull(Aw.accountMissingGroupReason(freeRec, "", ""))
        // 记录带错误 → 不判定
        assertNull(Aw.accountMissingGroupReason(freeRec.copy(error = "临时网络错误"), "Claude/GPT", "Claude/GPT"))
        // modelQuotas 中存在该分组 → 视为命中
        val quotaRec = WarmupUsageRecord(
            usage = buildJsonObject {
                put("windows", JsonArray(listOf(win("group" to str("Gemini"), "window" to str("weekly"), "remainingPercent" to dbl(100.0)))))
                put("modelQuotas", JsonArray(listOf(win("group" to str("Claude/GPT")))))
            },
        )
        assertNull(Aw.accountMissingGroupReason(quotaRec, "Claude/GPT", "Claude/GPT"))
        // 旧快照存在无 group 行 → 不判定
        val unnamed = WarmupUsageRecord(
            usage = usage(win("window" to str("weekly"), "remainingPercent" to dbl(100.0))),
        )
        assertNull(Aw.accountMissingGroupReason(unnamed, "Claude/GPT", "Claude/GPT"))
        // 无用量 / 无 windows → 不判定
        assertNull(Aw.accountMissingGroupReason(WarmupUsageRecord(), "Claude/GPT", "Claude/GPT"))
        assertNull(Aw.accountMissingGroupReason(WarmupUsageRecord(usage = JsonObject(emptyMap())), "Claude/GPT", "Claude/GPT"))
        // 仅 aside 行 → namedGroups 为 0 → 不判定
        val asideOnly = WarmupUsageRecord(
            usage = usage(win("group" to str("Gemini"), "window" to str("weekly"), "remainingPercent" to dbl(100.0), "aside" to bool(true))),
        )
        assertNull(Aw.accountMissingGroupReason(asideOnly, "Claude/GPT", "Claude/GPT"))
    }

    @Test
    fun accountUnusableReasonScenarios() {
        val normal = obj("id" to str("acc-1"), "enabled" to bool(true))
        val label: (String?, String?) -> String? = { _, code ->
            when (code) {
                "usage_verification_required" -> "账号待完成官方验证，自动跳过"
                "antigravity_eligibility" -> "账号不符合官方使用资格，自动跳过"
                else -> null
            }
        }
        val verifyRec = WarmupUsageRecord(
            error = "Antigravity 要求完成官方账号验证，请在官方页面处理后重试",
            code = "usage_verification_required",
        )
        val why = Aw.accountUnusableReason(normal, verifyRec, label)
        assertNotNull(why)
        assertTrue(why!!.contains("官方验证"))
        assertEquals(
            "账号待完成官方验证，自动跳过：Antigravity 要求完成官方账号验证，请在官方页面处理后重试",
            why,
        )
        val eligRec = WarmupUsageRecord(error = "官方报告该账号不符合 Antigravity 使用资格", code = "antigravity_eligibility")
        assertEquals(
            "账号不符合官方使用资格，自动跳过：官方报告该账号不符合 Antigravity 使用资格",
            Aw.accountUnusableReason(normal, eligRec, label),
        )
        // 未识别错误码 → 视为可用
        assertNull(Aw.accountUnusableReason(normal, WarmupUsageRecord(error = "boom", code = "other"), label))
        assertNull(Aw.accountUnusableReason(normal, WarmupUsageRecord(), label))
        assertNull(Aw.accountUnusableReason(normal, WarmupUsageRecord(error = "   ", code = "usage_verification_required"), label))

        // 需重新登录：原因缺失时用默认文案
        val relogin = obj("id" to str("acc-2"), "needsRelogin" to bool(true), "needsReloginReason" to str("授权已撤销"))
        assertEquals("账号需要重新登录（授权已撤销），自动跳过", Aw.accountUnusableReason(relogin, WarmupUsageRecord(), label))
        val reloginNoReason = obj("id" to str("acc-2"), "needsRelogin" to bool(true))
        assertEquals(
            "账号需要重新登录（凭证已失效或需重新授权），自动跳过",
            Aw.accountUnusableReason(reloginNoReason, WarmupUsageRecord(), label),
        )
        val reloginBlank = obj("id" to str("acc-2"), "needsRelogin" to bool(true), "needsReloginReason" to str("  "))
        assertEquals(
            "账号需要重新登录（凭证已失效或需重新授权），自动跳过",
            Aw.accountUnusableReason(reloginBlank, WarmupUsageRecord(), label),
        )

        // provider 传给标签回调（trim 后非空）
        var seenProvider: String? = null
        val provAcc = obj("id" to str("acc-3"), "provider" to str(" gemini "))
        Aw.accountUnusableReason(
            provAcc,
            verifyRec,
            warmupSkipLabel = { provider, code ->
                seenProvider = provider
                label(provider, code)
            },
        )
        assertEquals("gemini", seenProvider)
        // 无 provider 字段 → null
        var seenProviderNull: String? = "unset"
        Aw.accountUnusableReason(
            obj("id" to str("acc-4")),
            verifyRec,
            warmupSkipLabel = { provider, code ->
                seenProviderNull = provider
                label(provider, code)
            },
        )
        assertNull(seenProviderNull)

        // safeMessage 注入（凭证脱敏）
        assertEquals(
            "账号待完成官方验证，自动跳过：[已隐藏凭证]",
            Aw.accountUnusableReason(normal, WarmupUsageRecord(error = "token=sk-secret-123456789012", code = "usage_verification_required"), label) { "[已隐藏凭证]" },
        )
    }

    // ---- 预热后验证 ----

    @Test
    fun verifyWarmupActivationScenarios() {
        // 上游 verify_warmup_activation 测试复刻
        val before = WarmupUsageRecord()
        val stillSliding = WarmupUsageRecord(
            usage = usage(slidingRow(now + 604_795_000L)),
            lastSuccessAt = now,
        )
        assertEquals(
            WarmupVerification.NOT_YET_ACTIVATED,
            Aw.verifyWarmupActivation(true, before, stillSliding, "default", WarmupWindowTarget.WEEKLY),
        )
        val activeAtFull = WarmupUsageRecord(
            usage = usage(activeRow()),
            lastSuccessAt = now,
        )
        assertEquals(
            WarmupVerification.ACTIVATED,
            Aw.verifyWarmupActivation(true, before, activeAtFull, "default", WarmupWindowTarget.WEEKLY),
        )
        // 刷新失败 → Unverified（即使 after 看起来已激活）
        assertEquals(
            WarmupVerification.UNVERIFIED,
            Aw.verifyWarmupActivation(false, before, activeAtFull, "default", WarmupWindowTarget.WEEKLY),
        )
        // 刷新未推进（last_success_at 未变）→ Unverified
        assertEquals(
            WarmupVerification.UNVERIFIED,
            Aw.verifyWarmupActivation(true, activeAtFull, activeAtFull, "default", WarmupWindowTarget.WEEKLY),
        )
        // 刷新后记录带错误 → Unverified
        assertEquals(
            WarmupVerification.UNVERIFIED,
            Aw.verifyWarmupActivation(true, before, activeAtFull.copy(error = "refresh failed"), "default", WarmupWindowTarget.WEEKLY),
        )
        // 刷新后无成功时间 → Unverified
        assertEquals(
            WarmupVerification.UNVERIFIED,
            Aw.verifyWarmupActivation(true, before, activeAtFull.copy(lastSuccessAt = 0L), "default", WarmupWindowTarget.WEEKLY),
        )
        // 刷新后仍无读数 → Unverified
        assertEquals(
            WarmupVerification.UNVERIFIED,
            Aw.verifyWarmupActivation(true, before, WarmupUsageRecord(lastSuccessAt = now), "default", WarmupWindowTarget.WEEKLY),
        )
        // before 无成功时间不触发「未推进」判定
        assertEquals(
            WarmupVerification.ACTIVATED,
            Aw.verifyWarmupActivation(true, WarmupUsageRecord(lastSuccessAt = 0L), activeAtFull, "default", WarmupWindowTarget.WEEKLY),
        )
    }

    @Test
    fun refreshReplySucceededChecksQueryStatus() {
        assertTrue(Aw.refreshReplySucceeded(obj("queryStatus" to str("success"))))
        assertFalse(Aw.refreshReplySucceeded(obj("queryStatus" to str("superseded"))))
        assertFalse(Aw.refreshReplySucceeded(JsonObject(emptyMap())))
        assertFalse(Aw.refreshReplySucceeded(JsonNull))
        assertFalse(Aw.refreshReplySucceeded(null))
        assertFalse(Aw.refreshReplySucceeded(str("success")))
    }

    // ---- 调度决策 ----

    @Test
    fun schedulerTickCoversAllModes() {
        val now = ms(2026, 12, 29, 10, 0)
        assertEquals(WarmupTick(WarmupTickAction.Idle), Aw.schedulerTick(WarmupConfig(enabled = false), WarmupState(), now, zone))

        // on_reset：5 分钟巡检间隔
        val resetCfg = WarmupConfig(enabled = true, scheduleMode = WarmupScheduleMode.ON_RESET)
        assertEquals(
            WarmupTick(WarmupTickAction.ScanOnReset),
            Aw.schedulerTick(resetCfg, WarmupState(lastScanAt = now - 5L * 60_000L), now, zone),
        )
        assertEquals(
            WarmupTick(WarmupTickAction.Idle),
            Aw.schedulerTick(resetCfg, WarmupState(lastScanAt = now - 5L * 60_000L + 1), now, zone),
        )
        assertEquals(
            WarmupTick(WarmupTickAction.Idle),
            Aw.schedulerTick(resetCfg, WarmupState(lastScanAt = now - 1000), now, zone),
        )

        // hourly：已持久化的 next_run_at 到期 → Launch(nextRunAt)
        val hourly = WarmupConfig(enabled = true, scheduleMode = WarmupScheduleMode.HOURLY, everyHours = 5)
        val due = Aw.schedulerTick(hourly, WarmupState(lastAutoRunAt = now - 5L * 3_600_000L, nextRunAt = now - 1), now, zone)
        assertEquals(WarmupTick(WarmupTickAction.Launch(now - 1)), due)
        assertEquals(WarmupTick(WarmupTickAction.Idle), Aw.schedulerTick(hourly, WarmupState(nextRunAt = now + 1000), now, zone))

        // next_run_at 缺失 → 计算并回写；计算值已过 → 立即 Launch 并带持久化值
        val zeroState = WarmupState(lastAutoRunAt = now - 10L * 3_600_000L, nextRunAt = 0)
        val tick = Aw.schedulerTick(hourly, zeroState, now, zone)
        assertEquals(WarmupTick(WarmupTickAction.Launch(now), now), tick)

        // 首次运行且无历史 → 计算结果 now+5h，持久化，Idle
        val fresh = Aw.schedulerTick(hourly, WarmupState(), now, zone)
        assertEquals(WarmupTick(WarmupTickAction.Idle, now + 5L * 3_600_000L), fresh)
    }

    @Test
    fun applyRunResultManualAndAutomatic() {
        val now = ms(2026, 12, 29, 10, 0)
        val cfg = WarmupConfig(enabled = true, scheduleMode = WarmupScheduleMode.HOURLY, everyHours = 5)
        val manual = Aw.applyRunResult(
            state = WarmupState(lastAutoRunAt = 123L, nextRunAt = 456L),
            config = cfg,
            automatic = false,
            refreshed = 2,
            skipped = 1,
            failed = 0,
            nowMs = now,
            zone = zone,
        )
        assertEquals(now, manual.lastRunAt)
        assertEquals(123L, manual.lastAutoRunAt)
        assertEquals(456L, manual.nextRunAt)
        assertEquals("成功 2 项，跳过 1，失败 0", manual.lastResult)
        assertNull(manual.lastError)

        val auto = Aw.applyRunResult(
            state = WarmupState(),
            config = cfg,
            automatic = true,
            refreshed = 0,
            skipped = 0,
            failed = 2,
            nowMs = now,
            zone = zone,
        )
        assertEquals(now, auto.lastRunAt)
        assertEquals(now, auto.lastAutoRunAt)
        assertEquals("成功 0 项，跳过 0，失败 2", auto.lastResult)
        assertEquals("有 2 项预热失败", auto.lastError)
        // 自动模式 next_run_at = compute_next_run_at(cfg, now, now)：last=now → now + 5h
        assertEquals(now + 5L * 3_600_000L, auto.nextRunAt)

        // 自动模式但未启用 → compute 返回 null → next_run_at = 0
        val autoOff = Aw.applyRunResult(WarmupState(), WarmupConfig(enabled = false), true, 0, 0, 0, now, zone)
        assertEquals(0L, autoOff.nextRunAt)
        assertNull(autoOff.lastError)
    }

    @Test
    fun cooldownStateRecordAndPrune() {
        val st = WarmupState(cooldowns = mapOf("a:g" to now))
        assertEquals("a:g", Aw.cooldownKey("a", "g"))
        assertTrue(Aw.inCooldown(st, "a", "g", now + 3L * 3_600_000L, 4))
        assertFalse(Aw.inCooldown(st, "a", "g", now + 4L * 3_600_000L, 4))
        assertFalse(Aw.inCooldown(st, "a", "other", now + 1000, 4))
        assertFalse(Aw.inCooldown(WarmupState(), "a", "g", now, 4))
        // cooldown_hours <= 0 时按 1 小时
        assertTrue(Aw.inCooldown(st, "a", "g", now + 3_599_999L, 0))
        assertFalse(Aw.inCooldown(st, "a", "g", now + 3_600_000L, 0))

        val added = Aw.withCooldown(WarmupState(), "a", "g", now)
        assertEquals(now, added.cooldowns["a:g"])
        val replaced = Aw.withCooldown(added, "a", "g", now + 10)
        assertEquals(now + 10, replaced.cooldowns["a:g"])

        val oldMs = now - 31L * 86_400_000L
        val freshMs = now - 29L * 86_400_000L
        val edgeMs = now - 30L * 86_400_000L
        val pruned = Aw.pruneCooldowns(
            WarmupState(cooldowns = mapOf("old:g" to oldMs, "fresh:g" to freshMs, "edge:g" to edgeMs)),
            now,
        )
        assertEquals(setOf("fresh:g", "edge:g"), pruned.cooldowns.keys)
        // 其它字段不变
        val full = WarmupState(lastRunAt = 1, lastAutoRunAt = 2, lastScanAt = 3, nextRunAt = 4, lastResult = "r", lastError = "e")
        assertEquals(full, Aw.pruneCooldowns(full, now))
    }

    @Test
    fun anyReadyOnResetSkipsCooldownAndReturnsOnFirstReady() {
        val steps = listOf(baseStep(), baseStep().copy(accountId = "a2"), baseStep().copy(accountId = "a3"))
        val state = WarmupState(cooldowns = mapOf("a1:default" to now - 1000))
        val probed = ArrayList<String>()
        val ready = Aw.anyReadyOnReset(steps, state, cooldownHours = 4, nowMs = now) { step ->
            probed.add(step.accountId)
            step.accountId == "a2"
        }
        assertTrue(ready)
        assertEquals(listOf("a2"), probed)

        val notReady = Aw.anyReadyOnReset(steps, WarmupState(), cooldownHours = 4, nowMs = now) { false }
        assertFalse(notReady)

        // 冷却期外的步骤全部探测
        val allProbed = ArrayList<String>()
        Aw.anyReadyOnReset(steps, state, cooldownHours = 4, nowMs = now + 4L * 3_600_000L) { step ->
            allProbed.add(step.accountId)
            false
        }
        assertEquals(listOf("a1", "a2", "a3"), allProbed)
    }
}
