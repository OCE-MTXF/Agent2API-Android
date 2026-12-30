package com.agent2api.core

import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 账号预热（account warm-up）纯策略层：配置规整、排期计算、配额窗口满额判定、
 * 预热步骤生成、执行前跳过判定、验证结论与状态投影。
 *
 * 移植自上游 v3.7.6 `core/account_warmup/config.rs`、`targets.rs`、`runner.rs`（纯逻辑部分）。
 *
 * 本模块**不做任何 IO / 网络 / 线程 / 全局状态**：不读写 KV、不读取账号存储与用量缓存、
 * 不发预热请求、不启动调度循环、不维护 RUNNING 标志。所有输入由调用方预算后传入，
 * 输出为纯数据；持久化与时序由上层负责。
 *
 * 关键语义（与上游逐条对齐）：
 * - 配置默认值、`normalizeConfig` 的字段规整与错误文案、执行时间 `HH:mm` 解析；
 * - `scheduleSummary` 文案；`computeNextRunAt`（hourly / daily / weekly，`on_reset` 由后台巡检驱动返回 null）；
 * - `taskCardJson` 任务卡片投影（interval = everyHours * 60，min 60，max 10080，defaultInterval 300）；
 * - 满额窗口判定：`remainingPercent >= 99.99` 且未进入活跃倒计时才算「满额未开始」；
 *   活跃倒计时 = 显式 `countdownActive: true` 或 `resetsAt - observedAt <= 周期 - 120000ms`；
 * - 默认配额组下忽略「无 group 且 key 含冒号」的辅助窗口（如 Spark 独立额度池），除非它是唯一的；
 * - 轻量模型排序（spark 最后；flash-lite/nano 最先；同分按模型名字节长度）；
 * - 步骤构建（配置驱动 / 手动请求）、执行前判定顺序、冷却键 `"{accountId}:{groupId}"` 与 30 天清理；
 * - 预热完成验证（Activated / NotYetActivated / Unverified）与自动模式收尾状态投影。
 */
object AccountWarmupPolicy {

    // ---- 上游常量 ----

    const val TASK_ID = "accountWarmup"
    const val CONFIG_KV_KEY = "accountWarmup"
    const val STATE_KV_KEY = "accountWarmupState"
    const val DEFAULT_PROMPT = "你好"
    const val MAX_PROMPT_CHARS = 200

    const val DEFAULT_GROUP_ID = "default"
    const val DEFAULT_GROUP_NAME = "默认配额"

    /** 满额（100%）窗口区分「未激活滑动满周期」与「已激活但用量 < 1%」的容差（毫秒）。 */
    const val SLIDING_RESET_TOLERANCE_MS = 120_000L

    /** 冷却记录保留时长：30 天。 */
    const val COOLDOWN_RETENTION_MS = 30L * 86_400_000L

    /** 满额自动（on_reset）模式的巡检间隔：5 分钟。 */
    const val ON_RESET_SCAN_MS = 5L * 60_000L

    /** 调度循环固定节拍：15 秒。 */
    const val TICK_INTERVAL_MS = 15_000L

    /** 单次预热请求超时：45 秒。 */
    const val WARMUP_TIMEOUT_MS = 45_000L

    /** 多账号之间错峰延时：1200 毫秒。 */
    const val STAGGER_DELAY_MS = 1_200L

    /** 预热成功后首次刷新额度前的等待：2 秒。 */
    const val POST_WARMUP_REFRESH_DELAY_MS = 2_000L

    /** 二次锚定对照刷新前的等待：6 秒。 */
    const val POST_WARMUP_ANCHOR_RECHECK_DELAY_MS = 6_000L

    /** 预热后刷新额度查询的超时：20 秒。 */
    const val POST_WARMUP_REFRESH_TIMEOUT_MS = 20_000L

    const val SCOPE_ALL_ENABLED = "all_enabled"
    const val SCOPE_SELECTED = "selected"

    const val STATUS_REFRESHED = "refreshed"
    const val STATUS_SKIPPED = "skipped"
    const val STATUS_FAILED = "failed"

    // ---- JSON ----

    /**
     * 与 serde 对齐：忽略未知字段、序列化时写出默认值、null 也写出。
     * 上游 `serde_json::from_str::<WarmupConfig>` 对未知字段默认宽容，缺失字段按 `#[serde(default)]` 补齐。
     */
    private val warmupJson: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
    }

    // ---- 枚举 ----

    /** 上游 `WarmupScheduleMode`（serde snake_case）；默认 Weekly。 */
    @Serializable
    enum class WarmupScheduleMode {
        @SerialName("weekly") WEEKLY,
        @SerialName("daily") DAILY,
        @SerialName("hourly") HOURLY,
        @SerialName("on_reset") ON_RESET,
    }

    /** 上游 `WarmupWindowTarget`（serde rename: weekly / 5h / either）；默认 Weekly。 */
    @Serializable
    enum class WarmupWindowTarget {
        @SerialName("weekly") WEEKLY,
        @SerialName("5h") FIVE_HOUR,
        @SerialName("either") EITHER;

        /** 上游 `WarmupWindowTarget::label`。 */
        val label: String
            get() = when (this) {
                WEEKLY -> "每周窗口"
                FIVE_HOUR -> "5 小时窗口"
                EITHER -> "每周或 5 小时"
            }
    }

    /** 上游 `targets::WindowFullness`。 */
    enum class WindowFullness {
        /** 目标窗口存在且满额（>= 100% 未开始倒计时），需要预热。 */
        FULL_UNSTARTED,

        /** 目标窗口已在倒计时 / 已消耗，满足跳过条件。 */
        ALREADY_ACTIVE,

        /** 当前还没有查到该窗口的有效余额读数。 */
        UNKNOWN,
    }

    /** 上游 `runner::WarmupVerification`。 */
    enum class WarmupVerification {
        ACTIVATED,
        NOT_YET_ACTIVATED,
        UNVERIFIED,
    }

    // ---- 配置模型 ----

    /** 上游 `config::ProviderWarmupRule`（serde camelCase）。 */
    @Serializable
    data class ProviderWarmupRule(
        val enabled: Boolean = false,
        @SerialName("accountScope") val accountScope: String = SCOPE_ALL_ENABLED,
        @SerialName("accountIds") val accountIds: List<String> = emptyList(),
        /** 配额组 ID -> 预热使用的模型 ID。 */
        val targets: Map<String, String> = emptyMap(),
    )

    /** 上游 `config::WarmupConfig`（serde camelCase）。默认值与 `Default::default()` 一致。 */
    @Serializable
    data class WarmupConfig(
        val enabled: Boolean = false,
        @SerialName("windowTarget") val windowTarget: WarmupWindowTarget = WarmupWindowTarget.WEEKLY,
        @SerialName("scheduleMode") val scheduleMode: WarmupScheduleMode = WarmupScheduleMode.WEEKLY,
        /** 按周：选中的星期（0=周日, 1=周一 ... 6=周六）。 */
        @SerialName("weeklyDays") val weeklyDays: List<Int> = listOf(1),
        /** 按周/按天执行时间（HH:mm）。 */
        @SerialName("runTime") val runTime: String = "08:00",
        /** 按天间隔（1..=30，1=每天）。 */
        @SerialName("everyDays") val everyDays: Int = 1,
        /** 按小时间隔（1..=168，默认 5）。 */
        @SerialName("everyHours") val everyHours: Int = 5,
        /** 满额自动触发的防重复冷却小时数（1..=168，默认 4）。 */
        @SerialName("cooldownHours") val cooldownHours: Int = 4,
        /** 按周期执行时是否仅预热满额（100%）未计时的窗口。 */
        @SerialName("onlyFullWindow") val onlyFullWindow: Boolean = true,
        /** 预热提示词（默认「你好」）。 */
        val prompt: String = DEFAULT_PROMPT,
        /** provider_id -> 规则。 */
        val providers: Map<String, ProviderWarmupRule> = emptyMap(),
    )

    /** 上游 `config::WarmupState`（serde camelCase）。 */
    @Serializable
    data class WarmupState(
        @SerialName("lastRunAt") val lastRunAt: Long = 0L,
        @SerialName("lastAutoRunAt") val lastAutoRunAt: Long = 0L,
        @SerialName("lastScanAt") val lastScanAt: Long = 0L,
        @SerialName("nextRunAt") val nextRunAt: Long = 0L,
        @SerialName("lastResult") val lastResult: String? = null,
        @SerialName("lastError") val lastError: String? = null,
        /** `"{accountId}:{groupId}"` -> 上次成功预热时间戳（毫秒）。 */
        val cooldowns: Map<String, Long> = emptyMap(),
    )

    /** 上游 `runner::ManualWarmupRequest`（serde camelCase）。 */
    @Serializable
    data class ManualWarmupRequest(
        @SerialName("accountIds") val accountIds: List<String> = emptyList(),
        /** provider_id -> (group_id -> model_id)；缺省按自动推荐模型补齐。 */
        val targets: Map<String, Map<String, String>> = emptyMap(),
        /** 通用配额组 ID 过滤（空 = 该账号所属提供商全部已识别配额组）。 */
        @SerialName("groupIds") val groupIds: List<String> = emptyList(),
        @SerialName("onlyFullWindow") val onlyFullWindow: Boolean = true,
        @SerialName("windowTarget") val windowTarget: WarmupWindowTarget? = null,
        val prompt: String? = null,
    )

    /** 解析后的执行时刻 `HH:mm`。 */
    data class Hhmm(val hour: Int, val minute: Int) {
        fun format(): String = hour.toString().padStart(2, '0') + ":" + minute.toString().padStart(2, '0')
    }

    // ---- 配置规整与解析 ----

    /** 上游 `normalize_prompt`：trim → 空则默认提示词 → 截到 200 个字符（按 Unicode 码点，与 Rust `chars().take` 一致）。 */
    fun normalizePrompt(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return DEFAULT_PROMPT
        if (trimmed.codePointCount(0, trimmed.length) <= MAX_PROMPT_CHARS) return trimmed
        return trimmed.substring(0, trimmed.offsetByCodePoints(0, MAX_PROMPT_CHARS))
    }

    /**
     * 上游 `parse_hhmm`：仅接受 `H:M` 两段、十进制无符号整数（与 Rust `u32::from_str` 一致，允许前导 `+`）、
     * 小时 0..=23、分钟 0..=59；多余段、负数、空白字符、越界均返回 null。
     */
    fun parseHhmm(raw: String): Hhmm? {
        val parts = raw.trim().split(':')
        if (parts.size != 2) return null
        val hour = parseU32(parts[0]) ?: return null
        val minute = parseU32(parts[1]) ?: return null
        if (hour > 23 || minute > 59) return null
        return Hhmm(hour, minute)
    }

    /**
     * 上游 `normalize_config`：规整提示词 / 执行时间（规范为 `HH:mm`）/ 星期（过滤 0..=6、排序、去重；
     * 按周且为空时：启用则报错「按周执行时请至少选择一个星期」，未启用则回落 [1]）/
     * 间隔夹取（every_days 1..=30、every_hours 1..=168、cooldown_hours 1..=168）/
     * 规则规整（account_scope 非 "selected" 一律回写 "all_enabled"；account_ids 去空（按 trim 判断，保留原值）、排序、去重；
     * targets 去掉 key 或 value 为空白（trim 判断）的项）。
     */
    fun normalizeConfig(config: WarmupConfig): WarmupConfig {
        val prompt = normalizePrompt(config.prompt)
        val hhmm = parseHhmm(config.runTime)
            ?: throw IllegalArgumentException("执行时间格式须为 HH:mm（例如 08:00）")

        var days = config.weeklyDays.filter { it in 0..6 }.sorted().distinct()
        if (days.isEmpty() && config.scheduleMode == WarmupScheduleMode.WEEKLY) {
            if (config.enabled) throw IllegalArgumentException("按周执行时请至少选择一个星期")
            days = listOf(1)
        }

        val providers = config.providers.mapValues { (_, rule) ->
            val scope = if (rule.accountScope == SCOPE_SELECTED) SCOPE_SELECTED else SCOPE_ALL_ENABLED
            val accountIds = rule.accountIds.filter { it.trim().isNotEmpty() }.sorted().distinct()
            val targets = rule.targets.filterKeys { it.trim().isNotEmpty() }.filterValues { it.trim().isNotEmpty() }
            rule.copy(accountScope = scope, accountIds = accountIds, targets = targets)
        }

        return config.copy(
            prompt = prompt,
            runTime = hhmm.format(),
            weeklyDays = days,
            everyDays = config.everyDays.coerceIn(1, 30),
            everyHours = config.everyHours.coerceIn(1, 168),
            cooldownHours = config.cooldownHours.coerceIn(1, 168),
            providers = providers,
        )
    }

    /**
     * 上游 `load_config` 的纯等价：JSON 解析失败、或规整失败（`normalize_config(...).ok()` 为 None）→ 默认配置。
     * 注意：上游 `load_config` 遇到 enabled=true 且按周无星期的配置也会回落默认，而不是报错。
     */
    fun configFromJson(raw: String?): WarmupConfig {
        val text = raw?.takeIf { it.isNotBlank() } ?: return WarmupConfig()
        val parsed = runCatching { warmupJson.decodeFromString(WarmupConfig.serializer(), text) }.getOrNull()
            ?: return WarmupConfig()
        return runCatching { normalizeConfig(parsed) }.getOrElse { WarmupConfig() }
    }

    /** 上游 `save_config` 的序列化部分：入参应先经 [normalizeConfig]（上游 save 先规整再落库）。 */
    fun configToJson(config: WarmupConfig): String = warmupJson.encodeToString(WarmupConfig.serializer(), config)

    /** 上游 `load_state` 的纯等价：解析失败 → 默认状态（不做规整）。 */
    fun stateFromJson(raw: String?): WarmupState {
        val text = raw?.takeIf { it.isNotBlank() } ?: return WarmupState()
        return runCatching { warmupJson.decodeFromString(WarmupState.serializer(), text) }.getOrNull() ?: WarmupState()
    }

    /** 上游 `update_state` 的序列化部分（写回前应先经 [pruneCooldowns]）。 */
    fun stateToJson(state: WarmupState): String = warmupJson.encodeToString(WarmupState.serializer(), state)

    /** 解析手动预热请求 JSON；格式错误返回 null（HTTP 层负责 400 文案）。 */
    fun manualRequestFromJson(raw: String?): ManualWarmupRequest? {
        val text = raw?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { warmupJson.decodeFromString(ManualWarmupRequest.serializer(), text) }.getOrNull()
    }

    // ---- 排期文案与下一次执行时间 ----

    private fun weekdayLabel(day: Int): String = when (day) {
        1 -> "周一"
        2 -> "周二"
        3 -> "周三"
        4 -> "周四"
        5 -> "周五"
        6 -> "周六"
        0 -> "周日"
        else -> ""
    }

    /** 上游 `schedule_summary`：逐字对齐中文文案。 */
    fun scheduleSummary(config: WarmupConfig): String {
        if (!config.enabled) return "自动预热已关闭"
        val win = config.windowTarget.label
        return when (config.scheduleMode) {
            WarmupScheduleMode.ON_RESET ->
                "满额自动触发（$win · 冷却 ${config.cooldownHours}h）"
            WarmupScheduleMode.WEEKLY -> {
                val days = config.weeklyDays.map { weekdayLabel(it) }.filter { it.isNotEmpty() }.joinToString("、")
                if (days.isEmpty()) "按周 ${config.runTime} · $win"
                else "每$days ${config.runTime} · $win"
            }
            WarmupScheduleMode.DAILY ->
                if (config.everyDays <= 1) "每天 ${config.runTime} · $win"
                else "每 ${config.everyDays} 天 ${config.runTime} · $win"
            WarmupScheduleMode.HOURLY ->
                "每 ${config.everyHours} 小时 · $win"
        }
    }

    /**
     * 上游 `compute_next_run_at`：下一次定时执行时间戳（毫秒）。
     * - 未启用或 `on_reset` → null（`on_reset` 由 5 分钟后台巡检驱动）；
     * - `hourly`：`step = max(1, every_hours) * 3600_000`；有上次自动执行则 `last + step`（若已过 → now），否则 `now + step`；
     * - `daily`：基准日 = 有上次自动执行且 `last 日期 + max(1, every_days)` 晚于今天时取该日，否则今天；
     *   从基准日起最多 33 天内找首个「目标时刻 > now」的时间戳；
     * - `weekly`：星期集合为空 → null；从今天起最多 15 天内找首个「星期命中且目标时刻 > now」的时间戳。
     *
     * 时区：上游用系统本地时区 `Local`，此处显式参数 [zone]（默认系统时区）。
     */
    fun computeNextRunAt(
        config: WarmupConfig,
        lastAutoRunAt: Long,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long? {
        if (!config.enabled) return null
        return when (config.scheduleMode) {
            WarmupScheduleMode.ON_RESET -> null
            WarmupScheduleMode.HOURLY -> {
                val stepMs = maxOf(1, config.everyHours).toLong() * 3_600_000L
                if (lastAutoRunAt > 0) {
                    val candidate = safeAdd(lastAutoRunAt, stepMs)
                    if (candidate > nowMs) candidate else nowMs
                } else {
                    safeAdd(nowMs, stepMs)
                }
            }
            WarmupScheduleMode.DAILY -> {
                val hhmm = parseHhmm(config.runTime) ?: Hhmm(8, 0)
                val nowDate = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
                val stepDays = maxOf(1, config.everyDays).toLong()
                val baseDate = if (lastAutoRunAt > 0) {
                    val lastDate = Instant.ofEpochMilli(lastAutoRunAt).atZone(zone).toLocalDate()
                    val nextDate = lastDate.plusDays(stepDays)
                    if (nextDate > nowDate) nextDate else nowDate
                } else {
                    nowDate
                }
                var date = baseDate
                for (i in 0..32) {
                    val ts = date.atTime(hhmm.hour, hhmm.minute).atZone(zone).toInstant().toEpochMilli()
                    if (ts > nowMs) return ts
                    date = date.plusDays(1)
                }
                null
            }
            WarmupScheduleMode.WEEKLY -> {
                if (config.weeklyDays.isEmpty()) return null
                val hhmm = parseHhmm(config.runTime) ?: Hhmm(8, 0)
                var date = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
                for (i in 0..14) {
                    // chrono: num_days_from_sunday（周日=0）；java.time: DayOfWeek.value（周一=1..周日=7）
                    val dow = date.dayOfWeek.value % 7
                    if (config.weeklyDays.contains(dow)) {
                        val ts = date.atTime(hhmm.hour, hhmm.minute).atZone(zone).toInstant().toEpochMilli()
                        if (ts > nowMs) return ts
                    }
                    date = date.plusDays(1)
                }
                null
            }
        }
    }

    // ---- 状态辅助 ----

    /** 冷却键：上游 `format!("{}:{}", account_id, group_id)`。 */
    fun cooldownKey(accountId: String, groupId: String): String = "$accountId:$groupId"

    /** 上游 runner 冷却判定：`now.saturating_sub(last_ts) < max(1, cooldown_hours) * 3600_000`（严格小于）。 */
    fun inCooldown(state: WarmupState, accountId: String, groupId: String, nowMs: Long, cooldownHours: Int): Boolean {
        val last = state.cooldowns[cooldownKey(accountId, groupId)] ?: return false
        val cooldownMs = maxOf(1, cooldownHours).toLong() * 3_600_000L
        return safeSub(nowMs, last) < cooldownMs
    }

    /** 预热成功后记录冷却时间戳（上游 `state.cooldowns.insert(key, now)`）。 */
    fun withCooldown(state: WarmupState, accountId: String, groupId: String, atMs: Long): WarmupState =
        state.copy(cooldowns = state.cooldowns + (cooldownKey(accountId, groupId) to atMs))

    /** 上游 `update_state` 的清理：保留 `ts >= now - 30 天` 的冷却项（`now.saturating_sub(30*86_400_000)`）。 */
    fun pruneCooldowns(state: WarmupState, nowMs: Long): WarmupState {
        val cutoff = if (nowMs >= COOLDOWN_RETENTION_MS) nowMs - COOLDOWN_RETENTION_MS else Long.MIN_VALUE
        return state.copy(cooldowns = state.cooldowns.filterValues { it >= cutoff })
    }

    /** 上游执行汇总文案：`成功 {refreshed} 项，跳过 {skipped}，失败 {failed}`。 */
    fun runSummaryText(refreshed: Int, skipped: Int, failed: Int): String =
        "成功 $refreshed 项，跳过 $skipped，失败 $failed"

    /**
     * 上游 `execute_steps` 收尾的状态投影（`config::update_state` 闭包）：
     * - `last_run_at = now`、`last_result = 汇总`、`last_error = (failed > 0).then("有 {failed} 项预热失败")`；
     * - 自动模式（source == "automatic"）额外：`last_auto_run_at = now`、
     *   `next_run_at = compute_next_run_at(cfg, now, now).unwrap_or(0)`。
     */
    fun applyRunResult(
        state: WarmupState,
        config: WarmupConfig,
        automatic: Boolean,
        refreshed: Int,
        skipped: Int,
        failed: Int,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): WarmupState {
        val summary = runSummaryText(refreshed, skipped, failed)
        val updated = state.copy(
            lastRunAt = nowMs,
            lastResult = summary,
            lastError = if (failed > 0) "有 $failed 项预热失败" else null,
        )
        if (!automatic) return updated
        return updated.copy(
            lastAutoRunAt = nowMs,
            nextRunAt = computeNextRunAt(config, nowMs, nowMs, zone) ?: 0L,
        )
    }

    // ---- 任务卡片投影 ----

    /**
     * 上游 `task_card_json` 的纯投影：字段与上游一致（含 `warmupConfig` 内嵌）。
     * 上游的 `running` 来自进程级 RUNNING 标志，由调用方传入；`id` 固定为 "accountWarmup"。
     */
    fun taskCardJson(
        config: WarmupConfig,
        state: WarmupState,
        running: Boolean,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): JsonObject {
        val nextRunAt: Long? = if (!config.enabled) null else {
            val stored = state.nextRunAt
            if (stored > nowMs) stored else computeNextRunAt(config, state.lastAutoRunAt, nowMs, zone)
        }
        return buildJsonObject {
            put("id", TASK_ID)
            put("label", "账号预热")
            put("description", "按周期或满额状态发送极简对话，提前启动每周或 5 小时重置倒计时。")
            put("unit", "minutes")
            put("runner", "backend")
            put("enabled", config.enabled)
            put("interval", config.everyHours.toLong() * 60L)
            put("min", 60)
            put("max", 10080)
            put("defaultInterval", 300)
            put("running", running)
            put("lastRunAt", tsOrJsonNull(state.lastRunAt))
            put("lastAttemptAt", tsOrJsonNull(state.lastRunAt))
            put("lastSuccessAt", tsOrJsonNull(state.lastRunAt))
            put("lastResult", state.lastResult?.let { JsonPrimitive(it) } ?: JsonNull)
            put("lastError", state.lastError?.let { JsonPrimitive(it) } ?: JsonNull)
            put("retryAt", JsonNull)
            put("nextRunAt", nextRunAt?.let { JsonPrimitive(it) } ?: JsonNull)
            put("canRun", true)
            put("scheduleSummary", scheduleSummary(config))
            put("warmupConfig", warmupJson.encodeToJsonElement(WarmupConfig.serializer(), config))
        }
    }

    private fun tsOrJsonNull(value: Long): JsonElement = if (value > 0) JsonPrimitive(value) else JsonNull

    // ---- 配额窗口满额判定（targets.rs） ----

    /** 上游 `targets::inferred_window_duration_ms`。 */
    private fun inferredWindowDurationMs(obj: JsonObject, code: String): Long? {
        val secs = numberOf(obj["windowSeconds"])?.takeIf { it > 0.0 }
        if (secs != null) return (secs * 1000.0).toLong()
        return when (code) {
            "5h" -> 5L * 3_600_000L
            "weekly" -> 7L * 86_400_000L
            else -> null
        }
    }

    /**
     * 上游 `window_has_active_countdown`：判断一个满额（100%）窗口是否其实已进入真实倒计时：
     * - 显式 `countdownActive: true`，或
     * - `resetsAt` 相对采集时刻 `observed_at` 的剩余时长已明显短于完整周期
     *   （`remaining <= duration - 120_000ms`，且 `remaining > 0`）。
     */
    fun windowHasActiveCountdown(obj: JsonObject, code: String, observedAt: Long): Boolean {
        if (obj.bool("countdownActive") == true) return true
        val resetsAt = obj["resetsAt"]?.let { jsonLongOrNull(it) } ?: return false
        if (observedAt <= 0 || resetsAt <= observedAt) return false
        val duration = inferredWindowDurationMs(obj, code) ?: return false
        val remaining = resetsAt - observedAt
        return remaining > 0 && remaining <= duration - SLIDING_RESET_TOLERANCE_MS
    }

    /** 上游 `is_auxiliary_unprefixed_row`：没有 group 字段且 `key` 含冒号（如 `GPT-5.3-Codex-Spark:secondary`）。 */
    private fun isAuxiliaryUnprefixedRow(obj: JsonObject): Boolean {
        val rowGroup = (obj.str("group") ?: "").trim()
        if (rowGroup.isNotEmpty()) return false
        val key = obj.str("key") ?: return false
        return key.contains(':')
    }

    private fun isShortWindow(code: String): Boolean = code == "5h" || code == "daily"

    private fun isLongWindow(code: String): Boolean = code == "weekly" || code == "monthly"

    /** 上游 `group_matches`：目标组为空或 "default" 时匹配全部行；否则按 ASCII 忽略大小写相等。 */
    private fun groupMatches(rowGroup: String, targetGroup: String): Boolean {
        if (targetGroup.isEmpty() || targetGroup == DEFAULT_GROUP_ID) return true
        return asciiEqualsIgnoreCase(rowGroup, targetGroup)
    }

    /**
     * 上游 `inspect_group_fullness`：判定单个账号指定配额组在目标窗口（weekly / 5h / either）下的满额状态。
     * - `aside` 或 `unlimited` 行跳过；
     * - 默认配额组（空或 "default"）下若存在「主窗口行」（非 aside、非 unlimited、非辅助无前缀行、且有 remainingPercent），
     *   则辅助无前缀行一律忽略；
     * - 仅统计 `remainingPercent` 可解析（数字或数字字符串）的行；`window` 转为 ASCII 小写；
     * - 满额 = `pct >= 99.99` 且未进入活跃倒计时；
     * - weekly 目标优先用长窗口（weekly/monthly）行，无则回落到全部匹配行；5h 目标优先短窗口（5h/daily）行，无则回落；
     *   either 用全部匹配行；行集合为空 → Unknown；任一行满额 → FullUnstarted；否则 AlreadyActive。
     */
    fun inspectGroupFullness(
        usage: JsonObject?,
        observedAt: Long,
        groupId: String,
        target: WarmupWindowTarget,
    ): WindowFullness {
        val windows = usage?.get("windows") as? JsonArray ?: return WindowFullness.UNKNOWN
        val isDefaultGroup = groupId.isEmpty() || groupId == DEFAULT_GROUP_ID

        val hasPrimaryUnprefixed = isDefaultGroup && windows.any { row ->
            val obj = row as? JsonObject ?: return@any false
            obj.bool("aside") != true &&
                obj.bool("unlimited") != true &&
                !isAuxiliaryUnprefixedRow(obj) &&
                numberOf(obj["remainingPercent"]) != null
        }

        val matchedShort = ArrayList<Boolean>()
        val matchedLong = ArrayList<Boolean>()
        val matchedAny = ArrayList<Boolean>()

        for (row in windows) {
            val obj = row as? JsonObject ?: continue
            if (obj.bool("aside") == true) continue
            if (obj.bool("unlimited") == true) continue
            if (hasPrimaryUnprefixed && isAuxiliaryUnprefixedRow(obj)) continue
            val rowGroup = (obj.str("group") ?: "").trim()
            if (!groupMatches(rowGroup, groupId)) continue
            val pct = numberOf(obj["remainingPercent"]) ?: continue
            val code = asciiLower((obj.str("window") ?: "").trim())
            val isFull = pct >= 99.99 && !windowHasActiveCountdown(obj, code, observedAt)
            matchedAny.add(isFull)
            if (isShortWindow(code)) matchedShort.add(isFull) else if (isLongWindow(code)) matchedLong.add(isFull)
        }

        fun evaluate(flags: List<Boolean>): WindowFullness = when {
            flags.isEmpty() -> WindowFullness.UNKNOWN
            flags.any { it } -> WindowFullness.FULL_UNSTARTED
            else -> WindowFullness.ALREADY_ACTIVE
        }

        return when (target) {
            WarmupWindowTarget.WEEKLY ->
                if (matchedLong.isNotEmpty()) evaluate(matchedLong) else evaluate(matchedAny)
            WarmupWindowTarget.FIVE_HOUR ->
                if (matchedShort.isNotEmpty()) evaluate(matchedShort) else evaluate(matchedAny)
            WarmupWindowTarget.EITHER -> evaluate(matchedAny)
        }
    }

    // ---- 模型排序与分组启发式 ----

    /**
     * 上游 `light_model_rank`：返回 (分数, 模型名长度)。分数越小越轻量：
     * spark=9（独立额度池，主周限额预热排在最后）；flash-lite/nano=0；haiku/flash/mini=1；
     * lite/small/fast=2；sonnet/codex-mini=3；opus/ultra/pro-max=8；其它=5。
     * 长度取 UTF-16 长度（上游为字节长度；模型 ID 均为 ASCII，等价）。
     */
    fun lightModelRank(model: String): Pair<Int, Int> {
        val lower = asciiLower(model)
        val score = when {
            lower.contains("spark") -> 9
            lower.contains("flash-lite") || lower.contains("nano") -> 0
            lower.contains("haiku") || lower.contains("flash") || lower.contains("mini") -> 1
            lower.contains("lite") || lower.contains("small") || lower.contains("fast") -> 2
            lower.contains("sonnet") || lower.contains("codex-mini") -> 3
            lower.contains("opus") || lower.contains("ultra") || lower.contains("pro-max") -> 8
            else -> 5
        }
        return score to model.length
    }

    /** 上游 `pick_lightest_model`：按 (分数, 长度) 取最小者，并列时取先出现者；空列表返回 ""。 */
    fun pickLightestModel(models: List<String>): String {
        var best: String? = null
        var bestScore = Int.MAX_VALUE
        var bestLen = Int.MAX_VALUE
        for (model in models) {
            val (score, len) = lightModelRank(model)
            if (score < bestScore || (score == bestScore && len < bestLen)) {
                best = model
                bestScore = score
                bestLen = len
            }
        }
        return best ?: ""
    }

    /** 上游分组内排序：先按 (分数, 长度)，并列按模型名升序。 */
    fun sortChatModels(models: List<String>): List<String> = models.sortedWith(lightComparator())

    /**
     * 上游 `is_chat_model`：非空；既非调用方声明的非对话模型（图片/向量/重排/决策等注册表判定），
     * 模型名（ASCII 小写）也不含 "image"。
     */
    fun isChatModel(
        provider: String,
        model: String,
        isNonChatModel: (String, String) -> Boolean = { _, _ -> false },
    ): Boolean {
        if (model.trim().isEmpty()) return false
        if (isNonChatModel(provider, model)) return false
        return !asciiLower(model).contains("image")
    }

    /**
     * 上游 `group_matches_model_heuristic`：分组名（ASCII 小写）等于 "default" 或 "默认配额" → 匹配全部；
     * 否则按非 ASCII 字母数字切分，任一长度 >= 3 的 token 被模型名（ASCII 小写）包含即匹配。
     */
    fun groupMatchesModelHeuristic(groupName: String, model: String): Boolean {
        val g = asciiLower(groupName)
        val m = asciiLower(model)
        if (g == DEFAULT_GROUP_ID || g == DEFAULT_GROUP_NAME) return true
        for (token in GROUP_TOKEN_SPLIT.split(g)) {
            if (token.length >= 3 && m.contains(token)) return true
        }
        return false
    }

    /** 上游 `account_display_name`：nameCustom=true 且 name 非空白优先；否则按 nickname / name / email / id 取首个非空白字符串。 */
    fun accountDisplayName(account: JsonObject): String {
        if (account.bool("nameCustom") == true) {
            val name = account.str("name")?.takeIf { it.trim().isNotEmpty() }
            if (name != null) return name
        }
        for (key in listOf("nickname", "name", "email", "id")) {
            val value = account.str(key)?.takeIf { it.trim().isNotEmpty() }
            if (value != null) return value
        }
        return ""
    }

    // ---- 选项/步骤模型 ----

    /** 上游 `targets::WarmupGroupOption`。 */
    data class WarmupGroupOption(
        val id: String,
        val name: String,
        val defaultModel: String,
        val models: List<String>,
    )

    /** 上游 `targets::WarmupAccountOption`。 */
    data class WarmupAccountOption(
        val id: String,
        val name: String,
        val enabled: Boolean,
        val hasUnstartedWeekly: Boolean,
        val hasUnstarted5h: Boolean,
    )

    /** 上游 `targets::WarmupProviderOption`。 */
    data class WarmupProviderOption(
        val id: String,
        val label: String,
        val accounts: List<WarmupAccountOption>,
        val groups: List<WarmupGroupOption>,
    )

    /** 单账号用量视图：`usage` 为 `usage_records::UsageRecord.usage`，`observedAt` 为 `last_success_at`。 */
    data class WarmupUsageView(
        val usage: JsonObject? = null,
        val observedAt: Long = 0L,
    )

    /** 预热判定需要的用量记录子集（对应 `usage_records::UsageRecord` 的 usage / error / code / last_success_at）。 */
    data class WarmupUsageRecord(
        val usage: JsonObject? = null,
        val error: String? = null,
        val code: String? = null,
        val lastSuccessAt: Long = 0L,
    )

    /** 上游 `runner::WarmupStep`。 */
    data class WarmupStep(
        val provider: String,
        val accountId: String,
        val groupId: String,
        val groupName: String,
        val model: String,
        val prompt: String,
        val onlyFullWindow: Boolean,
        val windowTarget: WarmupWindowTarget,
        /** 仅满额自动模式且 enforce_cooldown=true 时为 Some(cooldown_hours)。 */
        val checkCooldownHours: Int?,
        /** 定时任务与全量「立即预热」时跳过已知需验证/无资格/需重登的账号；单账号手测或点「重试」仍实时探测。 */
        val skipKnownUnusable: Boolean,
    )

    // ---- 提供商选项聚合（list_provider_options 的纯部分） ----

    /**
     * 上游 `list_provider_options` 中对单个提供商的聚合（纯逻辑）：
     * 输入该提供商的账号列表（上游按 `routing::provider_of` 分组）、按账号 ID 取用量视图的回调、
     * 账号 ID 提取回调、以及该家可用于预热的对话模型清单（上游 `provider_chat_models`，需要模型目录，由调用方提供）。
     *
     * 语义：
     * - 分组顺序：先遍历账号用量 `windows` 中非 aside 行、group 非空（trim）的分组（ASCII 忽略大小写去重）；
     *   再遍历 `models` 中对话模型行的 `group`（缺省 "default"；非 "default" 且未出现则追加）；
     * - 无任何分组 → 单个默认分组：模型 = 用量中 group=="default" 的模型 + 目录对话模型（忽略大小写去重），按轻量排序；
     * - 有分组 → 每组模型 = 用量中该组模型 + 目录中按启发式匹配该组的模型（忽略大小写去重）；
     *   若结果非空按轻量排序，若为空则直接取目录对话模型（保持目录顺序）；`defaultModel` = [pickLightestModel]；
     * - 分组 `name`：分组来自用量时等于分组 ID；默认分组为「默认配额」；
     * - 账号选项：`hasUnstartedWeekly` / `hasUnstarted5h` = 任一分组在该目标窗口下为 [WindowFullness.FULL_UNSTARTED]。
     */
    fun buildProviderOption(
        providerId: String,
        label: String = providerId,
        accounts: List<JsonObject>,
        usageOf: (String) -> WarmupUsageView?,
        accountIdOf: (JsonObject) -> String?,
        chatModels: List<String> = emptyList(),
        isNonChatModel: (String, String) -> Boolean = { _, _ -> false },
    ): WarmupProviderOption {
        val groupOrder = ArrayList<String>()
        val groupModelsFromUsage = LinkedHashMap<String, MutableList<String>>()

        fun hasGroup(group: String): Boolean = groupOrder.any { asciiEqualsIgnoreCase(it, group) }

        for (account in accounts) {
            val accId = accountIdOf(account) ?: continue
            val view = usageOf(accId) ?: continue
            val usage = view.usage ?: continue
            val windows = usage["windows"] as? JsonArray
            if (windows != null) {
                for (win in windows) {
                    val obj = win as? JsonObject ?: continue
                    if (obj.bool("aside") == true) continue
                    val group = obj.str("group")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                    if (!hasGroup(group)) groupOrder.add(group)
                }
            }
            val models = usage["models"] as? JsonArray
            if (models != null) {
                for (m in models) {
                    val mobj = m as? JsonObject ?: continue
                    val rawId = (mobj["id"] ?: mobj["modelId"]) as? JsonPrimitive ?: continue
                    if (!rawId.isString) continue
                    val mid = rawId.content.trim().takeIf { it.isNotEmpty() } ?: continue
                    if (!isChatModel(providerId, mid, isNonChatModel)) continue
                    val group = mobj.str("group")?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_GROUP_ID
                    if (group != DEFAULT_GROUP_ID && !hasGroup(group)) groupOrder.add(group)
                    val entry = groupModelsFromUsage.getOrPut(group) { ArrayList() }
                    if (entry.none { asciiEqualsIgnoreCase(it, mid) }) entry.add(mid)
                }
            }
        }

        val groups: List<WarmupGroupOption> = if (groupOrder.isEmpty()) {
            val models = ArrayList(groupModelsFromUsage.remove(DEFAULT_GROUP_ID) ?: emptyList())
            for (m in chatModels) {
                if (models.none { asciiEqualsIgnoreCase(it, m) }) models.add(m)
            }
            val sorted = sortChatModels(models)
            listOf(
                WarmupGroupOption(
                    id = DEFAULT_GROUP_ID,
                    name = DEFAULT_GROUP_NAME,
                    defaultModel = pickLightestModel(sorted),
                    models = sorted,
                ),
            )
        } else {
            groupOrder.map { group ->
                val models = ArrayList(
                    groupModelsFromUsage.entries.firstOrNull { asciiEqualsIgnoreCase(it.key, group) }?.value ?: emptyList(),
                )
                for (m in chatModels) {
                    if (groupMatchesModelHeuristic(group, m) && models.none { asciiEqualsIgnoreCase(it, m) }) {
                        models.add(m)
                    }
                }
                val finalModels: List<String> = if (models.isEmpty()) chatModels.toList() else sortChatModels(models)
                WarmupGroupOption(
                    id = group,
                    name = group,
                    defaultModel = pickLightestModel(finalModels),
                    models = finalModels,
                )
            }
        }

        val accountOptions = accounts.mapNotNull { account ->
            val id = accountIdOf(account) ?: return@mapNotNull null
            val enabled = account.bool("enabled") ?: true
            val view = usageOf(id)
            val usage = view?.usage
            val observedAt = view?.observedAt ?: 0L
            val hasUnstartedWeekly = groups.any {
                inspectGroupFullness(usage, observedAt, it.id, WarmupWindowTarget.WEEKLY) == WindowFullness.FULL_UNSTARTED
            }
            val hasUnstarted5h = groups.any {
                inspectGroupFullness(usage, observedAt, it.id, WarmupWindowTarget.FIVE_HOUR) == WindowFullness.FULL_UNSTARTED
            }
            WarmupAccountOption(
                id = id,
                name = accountDisplayName(account),
                enabled = enabled,
                hasUnstartedWeekly = hasUnstartedWeekly,
                hasUnstarted5h = hasUnstarted5h,
            )
        }

        return WarmupProviderOption(id = providerId, label = label, accounts = accountOptions, groups = groups)
    }

    // ---- 步骤构建（runner.rs） ----

    /**
     * 上游 `build_steps_from_config`：
     * - 跳过规则未启用 / targets 为空的提供商标；跳过不在当前可见选项里的提供商；
     * - 账号过滤：`enabled` 且（`accountScope != "selected"` 或账号 ID 被选中）；
     * - 每个 (group_id, model) 一步；`group_name` 取选项里 ASCII 忽略大小写匹配的分组名，
     *   否则 `default` → 「默认配额」，其余回退为分组 ID；
     * - `only_full_window`：`on_reset` 模式强制 true，否则取配置值；
     * - `check_cooldown_hours`：仅当 `enforceCooldown` 且模式为 `on_reset` 时为 `cooldownHours`，否则 null；
     * - `skip_known_unusable` 恒为 true。
     *
     * 顺序：上游遍历 HashMap（无序）；此处保持 [WarmupConfig.providers] 与 `rule.targets` 的迭代顺序，结果集合等价。
     */
    fun buildStepsFromConfig(
        config: WarmupConfig,
        options: List<WarmupProviderOption>,
        enforceCooldown: Boolean,
    ): List<WarmupStep> {
        val optionMap = options.associateBy { it.id }
        val prompt = normalizePrompt(config.prompt)
        val onlyFull = if (config.scheduleMode == WarmupScheduleMode.ON_RESET) true else config.onlyFullWindow
        val cooldown = if (enforceCooldown && config.scheduleMode == WarmupScheduleMode.ON_RESET) config.cooldownHours else null
        val steps = ArrayList<WarmupStep>()
        for ((provider, rule) in config.providers) {
            if (!rule.enabled || rule.targets.isEmpty()) continue
            val option = optionMap[provider] ?: continue
            val selected = rule.accountIds.toSet()
            for (account in option.accounts) {
                if (!account.enabled) continue
                if (rule.accountScope == SCOPE_SELECTED && account.id !in selected) continue
                for ((groupId, model) in rule.targets) {
                    val groupName = option.groups.firstOrNull { asciiEqualsIgnoreCase(it.id, groupId) }?.name
                        ?: if (groupId == DEFAULT_GROUP_ID) DEFAULT_GROUP_NAME else groupId
                    steps.add(
                        WarmupStep(
                            provider = provider,
                            accountId = account.id,
                            groupId = groupId,
                            groupName = groupName,
                            model = model,
                            prompt = prompt,
                            onlyFullWindow = onlyFull,
                            windowTarget = config.windowTarget,
                            checkCooldownHours = cooldown,
                            skipKnownUnusable = true,
                        ),
                    )
                }
            }
        }
        return steps
    }

    /**
     * 上游 `build_steps_for_manual`：
     * - `accountIds` 为空 → 报错「请至少选择一个要预热的账号」；
     * - 账号 ID 逐个 trim、跳过空串、按 trim 后去重；账号不存在 / 提供商标不存在 → 跳过；
     * - 提示词：请求 prompt ?: 已保存配置 prompt，再 [normalizePrompt]；窗口目标同；
     * - 分组选择：请求给了该提供商的显式 targets（即使为空 map）→ 只取与 targets 键 ASCII 忽略大小写匹配的选项分组；
     *   否则请求 groupIds 非空 → 取匹配的选项分组；否则取该提供商全部选项分组；
     * - 模型：显式 target（匹配时忽略大小写，trim 后非空）→ 已保存配置该提供商目标的匹配值 → 选项分组的 defaultModel；
     * - `only_full_window = req.only_full_window`，`check_cooldown_hours = null`，`skip_known_unusable = false`；
     * - 结果为空 → 报错「所选账号没有可预热的配额分组或可用模型」。
     */
    fun buildStepsForManual(
        request: ManualWarmupRequest,
        savedConfig: WarmupConfig,
        options: List<WarmupProviderOption>,
        accountById: (String) -> JsonObject?,
        providerOfAccount: (JsonObject) -> String,
    ): List<WarmupStep> {
        if (request.accountIds.isEmpty()) throw IllegalArgumentException("请至少选择一个要预热的账号")
        val prompt = normalizePrompt(request.prompt ?: savedConfig.prompt)
        val windowTarget = request.windowTarget ?: savedConfig.windowTarget
        val optionMap = options.associateBy { it.id }
        val seenIds = HashSet<String>()
        val steps = ArrayList<WarmupStep>()

        for (rawId in request.accountIds) {
            val id = rawId.trim()
            if (id.isEmpty() || !seenIds.add(id)) continue
            val account = accountById(id) ?: continue
            val provider = providerOfAccount(account)
            val option = optionMap[provider] ?: continue
            val explicitTargets = request.targets[provider]
            val chosenGroups: List<WarmupGroupOption> = when {
                explicitTargets != null -> option.groups.filter { group ->
                    explicitTargets.keys.any { asciiEqualsIgnoreCase(it, group.id) }
                }
                request.groupIds.isNotEmpty() -> option.groups.filter { group ->
                    request.groupIds.any { asciiEqualsIgnoreCase(it, group.id) }
                }
                else -> option.groups
            }
            for (group in chosenGroups) {
                val explicitModel = explicitTargets
                    ?.entries
                    ?.firstOrNull { asciiEqualsIgnoreCase(it.key, group.id) }
                    ?.value
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                val savedModel = savedConfig.providers[provider]
                    ?.targets
                    ?.entries
                    ?.firstOrNull { asciiEqualsIgnoreCase(it.key, group.id) }
                    ?.value
                val model = explicitModel ?: savedModel ?: group.defaultModel
                steps.add(
                    WarmupStep(
                        provider = provider,
                        accountId = id,
                        groupId = group.id,
                        groupName = group.name,
                        model = model,
                        prompt = prompt,
                        onlyFullWindow = request.onlyFullWindow,
                        windowTarget = windowTarget,
                        checkCooldownHours = null,
                        skipKnownUnusable = false,
                    ),
                )
            }
        }

        if (steps.isEmpty()) throw IllegalArgumentException("所选账号没有可预热的配额分组或可用模型")
        return steps
    }

    // ---- 执行前判定与跳过原因（runner.rs） ----

    /** 执行前判定结果。 */
    sealed interface WarmupGate {
        /** 可以继续发送预热请求。 */
        data object Proceed : WarmupGate

        /** 不执行预热：[status] 为 "skipped"（已跳过）或 "failed"（预热失败）。 */
        data class Skip(val status: String, val changeLabel: String, val message: String) : WarmupGate
    }

    /**
     * 上游 `account_missing_group_reason`：账号用量快照里没有任何与目标分组匹配的命名分组时跳过。
     * 不判定（返回 null）的情形：记录带错误、分组为空或默认分组、无用量/无 windows、任一行无 group（旧快照）、
     * 无任何命名行；`modelQuotas` 中存在匹配分组也算命中。
     */
    fun accountMissingGroupReason(record: WarmupUsageRecord, groupId: String, groupName: String): String? {
        if (record.error != null || groupId.trim().isEmpty() || groupId == DEFAULT_GROUP_ID) return null
        val usage = record.usage ?: return null
        val windows = usage["windows"] as? JsonArray ?: return null
        var namedGroups = 0
        var matched = false
        for (row in windows) {
            val obj = row as? JsonObject ?: continue
            if (obj.bool("aside") == true) continue
            val group = (obj.str("group") ?: "").trim()
            if (group.isEmpty()) return null
            namedGroups++
            if (asciiEqualsIgnoreCase(group, groupId)) matched = true
        }
        if (namedGroups == 0) return null
        if (!matched) {
            val quotas = usage["modelQuotas"] as? JsonArray
            if (quotas != null) {
                matched = quotas.any { row ->
                    val g = ((row as? JsonObject)?.str("group") ?: "").trim()
                    g.isNotEmpty() && asciiEqualsIgnoreCase(g, groupId)
                }
            }
        }
        return if (!matched) "该账号当前套餐不含「$groupName」配额分组，自动跳过" else null
    }

    /**
     * 上游 `account_unusable_reason`：
     * - `needsRelogin == true` → 「账号需要重新登录（{reason}），自动跳过」；reason 缺失/空白时用「凭证已失效或需重新授权」；
     * - 否则用量记录 error 非空白 → 用 [warmupSkipLabel] 映射标签（不适用返回 null → 该账号仍视为可用）；
     *   命中时消息为「{label}：{safe_message(error)}」。
     *
     * [warmupSkipLabel] 接上游 `account_error_semantics::warmup_skip_label`：接线方传
     * `AccountErrorSemantics::warmupSkipLabel`（Android 已有同名纯模块）。
     * [safeMessage] 接上游 `maintenance::types::safe_message`（凭证脱敏）；默认恒等，由接线方注入。
     */
    fun accountUnusableReason(
        account: JsonObject,
        record: WarmupUsageRecord,
        warmupSkipLabel: (provider: String?, code: String?) -> String?,
        safeMessage: (String) -> String = { it },
    ): String? {
        if (account.bool("needsRelogin") == true) {
            val reason = account.str("needsReloginReason")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: "凭证已失效或需重新授权"
            return "账号需要重新登录（$reason），自动跳过"
        }
        val errorText = record.error?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val provider = account.str("provider")?.trim()?.takeIf { it.isNotEmpty() }
        val label = warmupSkipLabel(provider, record.code) ?: return null
        return "$label：${safeMessage(errorText)}"
    }

    /**
     * 上游 `execute_steps` 中单个步骤的判定（顺序即上游顺序）：
     * 1. 账号不存在 → skipped「账号已不存在，未执行预热」；
     * 2. 账号 `enabled == false` → skipped「账号已禁用，自动跳过」；
     * 3. 模型名为空白 → failed「{providerLabel} 没有可用的对话模型，请先刷新模型目录或在预热配置中指定模型」；
     * 4. [accountMissingGroupReason] 命中 → skipped；
     * 5. `skipKnownUnusable` 且 [accountUnusableReason] 命中 → skipped；
     * 6. `checkCooldownHours != null` 且在冷却期（「冷却中」）→ skipped「{groupName} 仍在 {h} 小时冷却期内，自动跳过」；
     * 7. `onlyFullWindow` 且目标窗口为 `ALREADY_ACTIVE` → skipped「{groupName} 的{窗口标签}已在倒计时中，自动跳过」；
     * 8. 否则 proceed（`UNKNOWN` 不跳过）。
     */
    fun gateStep(
        step: WarmupStep,
        account: JsonObject?,
        providerLabel: String,
        record: WarmupUsageRecord,
        state: WarmupState,
        nowMs: Long,
        warmupSkipLabel: (provider: String?, code: String?) -> String?,
        safeMessage: (String) -> String = { it },
    ): WarmupGate {
        if (account == null) {
            return WarmupGate.Skip(STATUS_SKIPPED, "已跳过", "账号已不存在，未执行预热")
        }
        if (account.bool("enabled") == false) {
            return WarmupGate.Skip(STATUS_SKIPPED, "已跳过", "账号已禁用，自动跳过")
        }
        if (step.model.trim().isEmpty()) {
            return WarmupGate.Skip(
                STATUS_FAILED,
                "预热失败",
                "$providerLabel 没有可用的对话模型，请先刷新模型目录或在预热配置中指定模型",
            )
        }
        accountMissingGroupReason(record, step.groupId, step.groupName)?.let { reason ->
            return WarmupGate.Skip(STATUS_SKIPPED, "已跳过", reason)
        }
        if (step.skipKnownUnusable) {
            accountUnusableReason(account, record, warmupSkipLabel, safeMessage)?.let { reason ->
                return WarmupGate.Skip(STATUS_SKIPPED, "已跳过", reason)
            }
        }
        val cooldownHours = step.checkCooldownHours
        if (cooldownHours != null) {
            if (inCooldown(state, step.accountId, step.groupId, nowMs, cooldownHours)) {
                return WarmupGate.Skip(
                    STATUS_SKIPPED,
                    "冷却中",
                    "${step.groupName} 仍在 $cooldownHours 小时冷却期内，自动跳过",
                )
            }
        }
        if (step.onlyFullWindow) {
            val fullness = inspectGroupFullness(record.usage, record.lastSuccessAt, step.groupId, step.windowTarget)
            if (fullness == WindowFullness.ALREADY_ACTIVE) {
                return WarmupGate.Skip(
                    STATUS_SKIPPED,
                    "已跳过",
                    "${step.groupName} 的${step.windowTarget.label}已在倒计时中，自动跳过",
                )
            }
        }
        return WarmupGate.Proceed
    }

    // ---- 预热后验证（runner.rs） ----

    /** 上游 `refresh_reply_succeeded`：刷新回包为对象且 `queryStatus == "success"`。 */
    fun refreshReplySucceeded(reply: JsonElement?): Boolean {
        val obj = reply as? JsonObject ?: return false
        return obj.str("queryStatus") == "success"
    }

    /**
     * 上游 `verify_warmup_activation`：
     * - 刷新未成功、刷新后记录带错误、或 `after.last_success_at <= 0` → Unverified；
     * - `before.last_success_at > 0` 且 `after.last_success_at <= before.last_success_at`（未推进/被并发顶替）→ Unverified；
     * - 依 `after` 的满额判定：AlreadyActive → Activated；FullUnstarted → NotYetActivated；Unknown → Unverified。
     */
    fun verifyWarmupActivation(
        refreshedOk: Boolean,
        before: WarmupUsageRecord,
        after: WarmupUsageRecord,
        groupId: String,
        target: WarmupWindowTarget,
    ): WarmupVerification {
        if (!refreshedOk || after.error != null || after.lastSuccessAt <= 0) return WarmupVerification.UNVERIFIED
        if (before.lastSuccessAt > 0 && after.lastSuccessAt <= before.lastSuccessAt) return WarmupVerification.UNVERIFIED
        return when (inspectGroupFullness(after.usage, after.lastSuccessAt, groupId, target)) {
            WindowFullness.ALREADY_ACTIVE -> WarmupVerification.ACTIVATED
            WindowFullness.FULL_UNSTARTED -> WarmupVerification.NOT_YET_ACTIVATED
            WindowFullness.UNKNOWN -> WarmupVerification.UNVERIFIED
        }
    }

    // ---- 调度决策（runner.rs spawn 循环的纯骨架） ----

    /** 一次调度节拍的决策。 */
    sealed interface WarmupTickAction {
        /** 无动作。 */
        data object Idle : WarmupTickAction

        /** `on_reset` 模式：到达 5 分钟巡检间隔，调用方应更新 `last_scan_at = now` 后执行 [anyReadyOnReset]。 */
        data object ScanOnReset : WarmupTickAction

        /** 到达定时执行时刻：调用方应发起一次自动预热（`launch_scheduled_or_full(..., manual=false)`）。 */
        data class Launch(val dueAt: Long) : WarmupTickAction
    }

    /**
     * 节拍结果：[action] 为本次决策；[nextRunAtToPersist] 非空表示调用方应先写回 `state.nextRunAt`
     * （对应上游在 `next_run_at == 0` 时计算并 `update_state`）。
     */
    data class WarmupTick(val action: WarmupTickAction, val nextRunAtToPersist: Long? = null)

    /**
     * 上游 `spawn` 循环中每个 15 秒节拍的判定（RUNNING 互斥与启用判断由调用方先做；此处仅判 `enabled`）：
     * - 未启用 → Idle（上游整段跳过）；
     * - `on_reset`：`now - last_scan_at >= 5 分钟` → ScanOnReset，否则 Idle；
     * - `weekly` / `daily` / `hourly`：
     *   - `state.nextRunAt > 0`：`now >= nextRunAt` → Launch(nextRunAt)，否则 Idle；
     *   - `state.nextRunAt == 0`：用 [computeNextRunAt] 计算；结果 > 0 时作为 [WarmupTick.nextRunAtToPersist] 返回；
     *     `now >= 计算结果` → Launch(计算结果)，否则 Idle。计算为 null（如按周无星期）→ Idle，不写回。
     */
    fun schedulerTick(
        config: WarmupConfig,
        state: WarmupState,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): WarmupTick {
        if (!config.enabled) return WarmupTick(WarmupTickAction.Idle)
        return when (config.scheduleMode) {
            WarmupScheduleMode.ON_RESET -> {
                if (safeSub(nowMs, state.lastScanAt) >= ON_RESET_SCAN_MS) {
                    WarmupTick(WarmupTickAction.ScanOnReset)
                } else {
                    WarmupTick(WarmupTickAction.Idle)
                }
            }
            WarmupScheduleMode.WEEKLY,
            WarmupScheduleMode.DAILY,
            WarmupScheduleMode.HOURLY,
            -> {
                if (state.nextRunAt > 0) {
                    if (nowMs >= state.nextRunAt) WarmupTick(WarmupTickAction.Launch(state.nextRunAt))
                    else WarmupTick(WarmupTickAction.Idle)
                } else {
                    val computed = computeNextRunAt(config, state.lastAutoRunAt, nowMs, zone) ?: 0L
                    val persist = if (computed > 0) computed else null
                    if (computed > 0 && nowMs >= computed) {
                        WarmupTick(WarmupTickAction.Launch(computed), persist)
                    } else {
                        WarmupTick(WarmupTickAction.Idle, persist)
                    }
                }
            }
        }
    }

    /**
     * 上游 `has_any_ready_on_reset` 的纯骨架：按顺序遍历步骤，跳过仍在 `cooldownHours` 冷却期内的
     * `(accountId, groupId)`（上游用配置的 `cooldown_hours`，而非步骤上的 `checkCooldownHours`），
     * 对剩余步骤调用 [isReady]（调用方负责组合：不含目标分组 → 跳过；账号不可用 → 跳过；
     * 目标窗口满额未开始 → true），首个就绪即返回 true。[isReady] 会收到未被冷却排除的步骤，
     * 且按步骤顺序；本函数不负责账号存在性/禁用检查（上游此路径同样不检查 `enabled`）。
     */
    fun anyReadyOnReset(
        steps: List<WarmupStep>,
        state: WarmupState,
        cooldownHours: Int,
        nowMs: Long,
        isReady: (WarmupStep) -> Boolean,
    ): Boolean {
        for (step in steps) {
            if (inCooldown(state, step.accountId, step.groupId, nowMs, cooldownHours)) continue
            if (isReady(step)) return true
        }
        return false
    }

    // ---- 私有工具 ----

    /** JSON 取值：仅接受 JSON 字符串（非数字/布尔/Null），对齐 Rust `Value::as_str`。 */
    private fun JsonObject.str(key: String): String? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive is JsonNull || !primitive.isString) return null
        return primitive.content
    }

    /** JSON 取值：仅接受 JSON 布尔，对齐 Rust `Value::as_bool`。 */
    private fun JsonObject.bool(key: String): Boolean? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive is JsonNull || primitive.isString) return null
        return when (primitive.content) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }

    /** 上游 `number_of`：数字，或可 trim 后解析为有限 f64 的字符串；其余返回 null。 */
    private fun numberOf(element: JsonElement?): Double? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive is JsonNull) return null
        val value = if (primitive.isString) {
            primitive.content.trim().toDoubleOrNull()
        } else {
            primitive.content.toDoubleOrNull()
        }
        return value?.takeIf { it.isFinite() }
    }

    /** 上游 `Value::as_i64`：仅接受整数形态（不含小数点/指数/字符串）。 */
    private fun jsonLongOrNull(element: JsonElement): Long? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive is JsonNull || primitive.isString) return null
        return primitive.content.toLongOrNull()
    }

    /** Rust `u32::from_str`：空串/非十进制/负数拒绝；允许前导 `+`；超过 u32 上界返回 null。 */
    private fun parseU32(text: String): Int? {
        if (text.isEmpty()) return null
        val body = if (text[0] == '+') text.substring(1) else text
        if (body.isEmpty()) return null
        var value = 0L
        for (ch in body) {
            if (ch !in '0'..'9') return null
            value = value * 10 + (ch - '0')
            if (value > 4_294_967_295L) return null
        }
        return if (value <= Int.MAX_VALUE) value.toInt() else Int.MAX_VALUE
    }

    /** 仅折叠 ASCII 'A'..'Z'（对齐 Rust `to_ascii_lowercase`）。 */
    private fun asciiLower(text: String): String {
        val chars = CharArray(text.length)
        for (i in text.indices) {
            val ch = text[i]
            chars[i] = if (ch in 'A'..'Z') (ch + 32) else ch
        }
        return String(chars)
    }

    /** 仅按 ASCII 忽略大小写比较（对齐 Rust `eq_ignore_ascii_case`）。 */
    private fun asciiEqualsIgnoreCase(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        for (i in a.indices) {
            val x = a[i]
            val y = b[i]
            val lx = if (x in 'A'..'Z') x + 32 else x
            val ly = if (y in 'A'..'Z') y + 32 else y
            if (lx != ly) return false
        }
        return true
    }

    private val GROUP_TOKEN_SPLIT = Regex("[^a-z0-9]+")

    private val LIGHT_COMPARATOR: Comparator<String> = Comparator { a, b ->
        val (scoreA, lenA) = lightModelRank(a)
        val (scoreB, lenB) = lightModelRank(b)
        val byScore = scoreA.compareTo(scoreB)
        if (byScore != 0) byScore else {
            val byLen = lenA.compareTo(lenB)
            if (byLen != 0) byLen else a.compareTo(b)
        }
    }

    private fun lightComparator(): Comparator<String> = LIGHT_COMPARATOR

    /** i64 饱和加法。 */
    private fun safeAdd(a: Long, b: Long): Long {
        val result = a + b
        return if (((a xor result) and (b xor result)) < 0) {
            if (a < 0) Long.MIN_VALUE else Long.MAX_VALUE
        } else {
            result
        }
    }

    /** i64 饱和减法（对齐 Rust `saturating_sub`）。 */
    private fun safeSub(a: Long, b: Long): Long {
        val result = a - b
        return if (((a xor b) and (a xor result)) < 0) {
            if (a < 0) Long.MIN_VALUE else Long.MAX_VALUE
        } else {
            result
        }
    }
}
