package com.agent2api.service.checkin.runtime

import com.agent2api.core.StopReason
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.ZoneOffset

/**
 * 手动批量签到运行时对外契约。
 *
 * 与纯逻辑 [com.agent2api.core.CheckinBatchControl] 的分工：
 * - 纯逻辑决定「什么时候不再开新账号」「走到哪了」「先签谁」；
 * - 本文件只定义运行时需要的边（runner / history / clock）与线格式，不发起网络请求、
 *   不依赖 Android、不写数据库。宿主（service 的 DI 与 gateway-http 的路由）负责注入实现。
 *
 * 线格式对照上游 v3.7.6：
 * - `POST /api/accounts/checkin`（同步批量 / 单账号）：[CheckinBatchSummary.toJson]；
 * - `POST /api/accounts/checkin/start`、`GET /api/accounts/checkin/status`：
 *   [CheckinManualJobStatus.toJson]；
 * - `POST /api/accounts/checkin/cancel`：`{ "cancelled": Boolean }`；
 * - 签到历史台账（`checkinHistory`）：[CheckinHistoryEntry.toJson]，最近 20 条、新条目在前。
 */

/** 「正在执行中」的状态码：上游 `CHECKIN_BUSY_STATUS`（400，不是 409）。 */
const val CHECKIN_BUSY_STATUS: Int = 400

/** 「正在执行中」的文案：上游 `CHECKIN_BUSY_MESSAGE`，三条路由共用同一句。 */
const val CHECKIN_BUSY_MESSAGE: String = "签到正在执行中，请稍候"

/** 同步批量与单账号签到进台账的 `reason`（上游 api/accounts.rs 写死）。 */
const val DEFAULT_MANUAL_CHECKIN_REASON: String = "手动签到"

/** 后台一轮的总时长上限：后台任务不受管理请求超时约束，但也不能永久占着「执行中」标记。 */
const val BACKGROUND_CHECKIN_JOB_CAP_MS: Long = 30L * 60L * 1000L

/** 签到历史保留条数（上游 `checkin_history::MAX_ENTRIES`）。 */
const val MAX_CHECKIN_HISTORY_ENTRIES: Int = 20

/** 失败明细只展示前 N 条（上游 `failed` 取前 5 条，`failedCount` 是总数）。 */
const val CHECKIN_FAILED_PREVIEW_LIMIT: Int = 5

/** 后台任务异常结束（panic / 被执行器丢弃）时的兜底文案，上游 `FinishJob`。 */
const val CHECKIN_JOB_ABNORMAL_END_MESSAGE: String = "签到任务异常结束"

private val BEIJING_OFFSET: ZoneOffset = ZoneOffset.ofHours(8)

/** 一条签到结果的触发来源；`source` 进单账号明细台账，`manual` 决定是否受自动链路限流。 */
enum class CheckinRunSource(val wire: String) {
    SINGLE("single"),
    MANUAL("manual"),
    SCHEDULE("schedule"),
    STARTUP("startup"),

    /** 补签：上游 `"makeup"`（定时器在主执行时间之后补跑当日计划）。 */
    MAKEUP("makeup"),
    ;

    /** 上游 `manual = matches!(source, "single" | "manual")`。 */
    val manual: Boolean
        get() = this == SINGLE || this == MANUAL
}

/** 交给 runner 的上下文：此次是哪种触发、history / 明细台账该写哪个 `reason`。 */
data class CheckinRunContext(
    val source: CheckinRunSource,
    val reason: String,
)

/**
 * 「签一个账号」的宿主实现。
 *
 * 实现负责上游签到链路本身（插件 / 兼容上游）、落 `checkinAt`、写单账号明细台账；
 * 运行时只负责串行调度、时间预算、进度、叫停、整轮汇总与历史台账。
 * 返回结果行必须沿用上游 JSON 形状：`id` / `name` / `error` / `claim` / `activity` /
 * 可选 `deferred: true`（插件安装中暂缓，不算失败）。
 *
 * 抛 [CheckinRuntimeException] 表示整轮失败（对应上游 `CheckinError`）；
 * 其他异常按未预期失败处理：同步路由原样抛出，后台任务落「签到任务异常结束」。
 */
interface CheckinAccountRunner {
    suspend fun run(account: JsonObject, context: CheckinRunContext): JsonObject
}

/** 上游 `CheckinError`（message + status_code；400 / 404）。 */
class CheckinRuntimeException(
    message: String,
    val statusCode: Int = CHECKIN_BUSY_STATUS,
) : Exception(message)

/**
 * 运行时需要的时钟：墙上毫秒（历史日期、`startedAt`）与单调纳秒（45 秒预算）。
 *
 * 生产用 [SystemCheckinBatchClock]；测试注入假时钟即可确定性地跨过预算边界，
 * 不需要真的等待 45 秒。
 */
interface CheckinBatchClock {
    fun nowMillis(): Long
    fun monotonicNanos(): Long
}

object SystemCheckinBatchClock : CheckinBatchClock {
    override fun nowMillis(): Long = System.currentTimeMillis()
    override fun monotonicNanos(): Long = System.nanoTime()
}

/**
 * 一轮批量的策略：范围之外的排序辅助 + 预算 + `reason`。
 *
 * [budgetMillis] 为空时按调用场景取默认值：同步手动批量 45 秒
 * （[com.agent2api.core.MANUAL_BATCH_BUDGET_MS]），后台一轮 30 分钟
 * （[BACKGROUND_CHECKIN_JOB_CAP_MS]）。显式给值可覆盖（测试常用 0 或极小值）。
 *
 * [interactiveProviders] / [deferCaptcha] 由宿主从插件宿主取（上游
 * `claim_verification_providers()` 与账号级 `captcha` 标记）；运行时不在 service
 * 里反向依赖 plugin_host。
 */
data class CheckinBatchPolicy(
    val reason: String = DEFAULT_MANUAL_CHECKIN_REASON,
    val budgetMillis: Long? = null,
    val interactiveProviders: Set<String> = emptySet(),
    val deferCaptcha: (JsonObject) -> Boolean = { false },
)

/** 一轮批量的汇总（同步应答 / 后台 `result` / 历史台账的共同来源）。 */
data class CheckinBatchSummary(
    val results: List<JsonObject>,
    val succeeded: Int,
    val active: Int,
    val total: Int,
    val skipped: Int,
    val failed: List<String>,
    val failedCount: Int,
    val stopped: StopReason? = null,
    val remaining: Int = 0,
) {
    /**
     * 上游应答形状：`results / succeeded / active / total / skipped / failed /
     * failedCount`；没签完时再并上 `stopped` / `remaining`（签完不多出键）。
     */
    fun toJson(): JsonObject = buildJsonObject {
        put("results", JsonArray(results))
        put("succeeded", succeeded)
        put("active", active)
        put("total", total)
        put("skipped", skipped)
        put("failed", JsonArray(failed.map(::JsonPrimitive)))
        put("failedCount", failedCount)
        if (stopped != null) {
            put("stopped", stopped.wire)
            put("remaining", remaining)
        }
    }
}

/**
 * 后台一轮的状态（`GET /api/accounts/checkin/status` 的 `data`）。
 *
 * 没起过一轮时 [idle]：`running=false, startedAt=0, done=0, total=0, failed=0, result=null`。
 * 跑完之后 `result` 一直留着，直到下一轮开始 —— 界面晚一步来取也取得到。
 */
data class CheckinManualJobStatus(
    val running: Boolean,
    val startedAt: Long,
    val done: Int,
    val total: Int,
    val failed: Int,
    val result: JsonObject? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("running", running)
        put("startedAt", startedAt)
        put("done", done)
        put("total", total)
        put("failed", failed)
        put("result", result ?: JsonNull)
    }

    companion object {
        fun idle(): CheckinManualJobStatus =
            CheckinManualJobStatus(
                running = false,
                startedAt = 0L,
                done = 0,
                total = 0,
                failed = 0,
                result = null,
            )
    }
}

/** `POST /api/accounts/checkin` 的结果：抢不到「执行中」标记时是 [Busy]。 */
sealed interface ManualBatchOutcome {
    data class Completed(val summary: CheckinBatchSummary) : ManualBatchOutcome

    data object Busy : ManualBatchOutcome
}

/** `POST /api/accounts/checkin/start` 的结果：立刻返回这一轮的状态，或者忙。 */
sealed interface ManualJobStart {
    data class Started(val status: CheckinManualJobStatus) : ManualJobStart

    data object Busy : ManualJobStart
}

/**
 * 签到历史台账的一行（`checkinHistory`；只记批量轮次，单账号签到不记）。
 *
 * 上游 `checkin_history::record` 只挑这些字段落台账，不落 `results` 明细，也不落
 * `stopped` / `remaining`；这里保持同一形状。`date` 按北京时间（上游 `today_key`）。
 */
data class CheckinHistoryEntry(
    val atMillis: Long,
    val date: String,
    val reason: String,
    val succeeded: Int,
    val active: Int,
    val total: Int,
    val skipped: Int,
    val failed: List<String>,
    val failedCount: Int,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("at", atMillis)
        put("date", date)
        put("reason", reason)
        put("succeeded", succeeded)
        put("active", active)
        put("total", total)
        put("skipped", skipped)
        put("failed", JsonArray(failed.map(::JsonPrimitive)))
        put("failedCount", failedCount)
    }

    companion object {
        fun from(summary: CheckinBatchSummary, reason: String, atMillis: Long): CheckinHistoryEntry =
            CheckinHistoryEntry(
                atMillis = atMillis,
                date = beijingDateKey(atMillis),
                reason = reason,
                succeeded = summary.succeeded,
                active = summary.active,
                total = summary.total,
                skipped = summary.skipped,
                failed = summary.failed.take(CHECKIN_FAILED_PREVIEW_LIMIT),
                failedCount = summary.failedCount,
            )
    }
}

/**
 * 签到历史台账的存储边。
 *
 * **原子性契约（实现必须满足）**：[record] 必须是「读 → 追加 → 裁剪」一次完成
 * （单条 SQLite 事务，或单把互斥锁），否则两轮同时收尾会互相覆盖（上游
 * `config::update_raw_field_with` 的注释说明的正是这一点）。新条目在前，超过
 * [MAX_CHECKIN_HISTORY_ENTRIES] 条裁掉最老的。[list] 返回新条目在前的快照。
 */
interface CheckinHistoryStore {
    suspend fun list(): List<JsonObject>

    suspend fun record(entry: CheckinHistoryEntry)
}

/**
 * 进程内历史台账：给测试与尚未接数据库的宿主用。
 *
 * 用一把 [Mutex] 把「读 → 插入 → 裁剪」夹在一起，实现上面的原子性契约；
 * 进程重启后丢失，正式接线应换成 Room / SQLite 事务实现。
 */
class InMemoryCheckinHistoryStore : CheckinHistoryStore {
    private val mutex = Mutex()
    private val entries = ArrayDeque<JsonObject>()

    override suspend fun list(): List<JsonObject> = mutex.withLock { entries.toList() }

    override suspend fun record(entry: CheckinHistoryEntry) {
        mutex.withLock {
            entries.addFirst(entry.toJson())
            while (entries.size > MAX_CHECKIN_HISTORY_ENTRIES) {
                entries.removeLast()
            }
        }
    }
}

/** 北京时间自然日键 `YYYY-MM-DD`（上游 `beijing::date_key`）。 */
internal fun beijingDateKey(epochMillis: Long): String =
    Instant.ofEpochMilli(epochMillis).atOffset(BEIJING_OFFSET).toLocalDate().toString()

internal fun JsonElement?.asStringOrNull(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonElement?.asTextOrNull(): String? =
    asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }

internal fun JsonElement?.asBoolOrNull(): Boolean? {
    val value = this as? JsonPrimitive ?: return null
    if (value.isString) return null
    return when (value.content) {
        "true" -> true
        "false" -> false
        else -> null
    }
}
