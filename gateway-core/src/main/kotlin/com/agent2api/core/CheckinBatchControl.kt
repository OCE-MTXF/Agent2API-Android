package com.agent2api.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 批量签到「什么时候不再开新账号」以及「走到哪了」的纯逻辑。
 *
 * 移植自上游 v3.7.6 `desktop-tauri/src-tauri/server/src/server/core/billing/checkin/batch.rs`
 * （辅以同一提交里 `failure_of` / `checked_in_today` / `provider_of` 的判定口径）。
 * 这里不碰「签一个账号」本身，不发起网络请求、不写数据库、不依赖 Android / UI。
 *
 * 上游语义逐条保留：
 * - 手动批量一轮的时间预算是 45 秒（[MANUAL_BATCH_BUDGET_MS]）；
 * - 每开一个账号**之前**才检查 [BatchControl.stopReason]，检查顺序是先叫停、再时间预算；
 *   已经开出去的账号不因预算到点或叫停而中断，正常完成后计入结果；
 * - 叫停发生在最后一个账号执行期间时，因为后面已经没有账号可开，整轮不算 `stopped`；
 * - 进度在开头记下总数，每完成一个账号走一格；失败数由 [failureOf] 判定；
 * - 处理过的账号含暂缓（`deferred: true`）行，[BatchRun.executed] 才排除暂缓行；
 * - 签完时 [BatchRun.stopFields] 是空对象，不往应答 / 台账里多塞键；
 * - [unfinishedFirst] / [prioritizeTargets] 都是稳定排序：今天未签 → 非交互式提供商 →
 *   无历史人机验证标记，同组内保持原顺序。
 *
 * 有意的 Kotlin 适配（行为等价）：
 * - 上游 `Duration` / `Instant` 预算改为毫秒 + 单调时钟；[BatchControl.within] 可注入
 *   时钟（默认 `System::nanoTime`），便于测试到期边界而不必真的等待；
 * - 上游 `Vec<Value>` 用 `List<JsonObject>`，`serde_json::Value` 用 `JsonObject`；
 * - 上游的原地排序改为返回新列表，输入列表不会被修改；
 * - [Progress.snapshot] 返回具名 [ProgressSnapshot]（仍支持 `(total, done, failed)` 解构）；
 * - `CancelFlag` 是 Kotlin 引用类型，同一实例即上游 `Arc::clone` 的同一标志，
 *   [CancelFlag.isSame] 用引用恒等；需要共享叫停时传同一个实例。
 */

/** 手动批量一轮的时间预算：45 秒（上游 `MANUAL_BATCH_BUDGET = Duration::from_secs(45)`）。 */
const val MANUAL_BATCH_BUDGET_MS: Long = 45_000L

private const val NANOS_PER_MILLI: Long = 1_000_000L

/** 上游 `providers::DEFAULT_PROVIDER_ID`：账号缺 `provider` 时的兜底。 */
private const val DEFAULT_PROVIDER_ID: String = "workbuddy"

private val BEIJING_OFFSET: ZoneOffset = ZoneOffset.ofHours(8)

/** 这一轮为什么没签完。序列化值见 [StopReason.wire]。 */
enum class StopReason(val wire: String) {
    /** 时间预算用完。 */
    DEADLINE("deadline"),

    /** 被叫停。 */
    CANCELLED("cancelled"),
}

/**
 * 叫停标志：`POST /api/accounts/checkin/cancel` 置位，执行体在两个账号之间看一眼。
 *
 * 线程安全。一个标志可被多个控制项共享；要「同一个标志」请直接传同一实例，
 * [isSame] 按引用恒等比较（对应上游的 `Arc::ptr_eq`）。
 */
class CancelFlag {
    private val cancelled = AtomicBoolean(false)

    /** 置位叫停；之后不可撤销（与上游一致，每轮用新标志）。 */
    fun cancel() {
        cancelled.set(true)
    }

    /** 是否已被叫停。 */
    fun isCancelled(): Boolean = cancelled.get()

    /** 是否与 [other] 是同一个标志实例（上游 `CancelFlag::is_same` / `Arc::ptr_eq`）。 */
    fun isSame(other: CancelFlag): Boolean = this === other
}

/** 某一刻的进度读数：`(这一轮的账号总数, 已处理的, 其中失败的)`。 */
data class ProgressSnapshot(
    val total: Int,
    val done: Int,
    val failed: Int,
)

/**
 * 一轮批量的进度，给界面看「走到哪了」。
 *
 * 三个计数各自原子更新，与上游一致；[snapshot] 依次读取三个计数，是给展示用的
 * 非阻塞读数，不是跨计数的事务快照。每轮应使用新的 [Progress]。
 */
class Progress {
    private val total = AtomicInteger(0)
    private val done = AtomicInteger(0)
    private val failed = AtomicInteger(0)

    internal fun begin(total: Int) {
        this.total.set(total)
    }

    internal fun advance(row: JsonObject) {
        done.incrementAndGet()
        if (failureOf(row) != null) {
            failed.incrementAndGet()
        }
    }

    /** `(这一轮的账号总数, 已处理的, 其中失败的)`。 */
    fun snapshot(): ProgressSnapshot =
        ProgressSnapshot(total.get(), done.get(), failed.get())
}

/**
 * 一轮批量的「什么时候停」与「走到哪了」。
 *
 * 停的条件与进度都可选；[default] 是既不设预算也不可叫停（一路签到底，定时签到用）。
 * 不可变：`cancellable` / `reporting` 返回副本，不修改原控制项。
 */
class BatchControl private constructor(
    private val startedNanos: Long?,
    private val budgetNanos: Long?,
    private val cancel: CancelFlag?,
    private val progress: Progress?,
    private val clock: () -> Long,
) {
    /** 这一轮有没有带时间预算（上游测试用 `has_deadline`）。 */
    val hasDeadline: Boolean get() = budgetNanos != null

    internal val trackingProgress: Progress? get() = progress

    /** 可被叫停：`flag` 置位之后不再开新账号。 */
    fun cancellable(flag: CancelFlag): BatchControl =
        BatchControl(startedNanos, budgetNanos, flag, progress, clock)

    /** 报进度：`stepThrough` 把总数与每个账号的结果记到 `progress` 上。 */
    fun reporting(progress: Progress): BatchControl =
        BatchControl(startedNanos, budgetNanos, cancel, progress, clock)

    /**
     * 现在该不该停：先看叫停标志，再看时间预算。
     * 叫停和时间预算同时成立时返回 [StopReason.CANCELLED]（与上游优先级一致）。
     */
    fun stopReason(): StopReason? {
        if (cancel?.isCancelled() == true) {
            return StopReason.CANCELLED
        }
        val budget = budgetNanos ?: return null
        val elapsed = clock() - (startedNanos ?: return null)
        return if (elapsed >= budget) StopReason.DEADLINE else null
    }

    companion object {
        /** 不设预算、不可叫停：一路签到底（上游 `BatchControl::default()`）。 */
        fun default(): BatchControl =
            BatchControl(null, null, null, null) { System.nanoTime() }

        /**
         * 到时间就停：从现在起 [budgetMillis] 之后不再开新账号。
         *
         * 预算从调用这一刻起算；[clock] 默认单调时钟 `System.nanoTime`，可注入测试时钟。
         * 零或负预算立即到期（等价上游 `BatchControl::within(Duration::ZERO)`）。
         */
        fun within(
            budgetMillis: Long,
            clock: () -> Long = { System.nanoTime() },
        ): BatchControl {
            val started = clock()
            val budget = when {
                budgetMillis <= 0L -> 0L
                budgetMillis > Long.MAX_VALUE / NANOS_PER_MILLI -> Long.MAX_VALUE
                else -> budgetMillis * NANOS_PER_MILLI
            }
            return BatchControl(started, budget, null, null, clock)
        }
    }
}

/**
 * 一轮批量的结果：处理过的账号与它们的结果行、没轮到的账号、为什么停。
 *
 * [done] 与 [rows] 按原顺序一一对应；暂缓行也在其中，只有 [executed] 排除它们。
 */
data class BatchRun(
    val done: List<JsonObject> = emptyList(),
    val rows: List<JsonObject> = emptyList(),
    val remaining: List<JsonObject> = emptyList(),
    val stopped: StopReason? = null,
) {
    /** 真正打出去的账号：处理过的里面去掉暂缓的行（插件正在安装、自动签到暂缓）。 */
    fun executed(): List<JsonObject> =
        done.zip(rows)
            .filter { (_, row) -> !isDeferred(row) }
            .map { (account, _) -> account }

    /**
     * 没签完时的两个说明字段（`stopped` / `remaining`）；签完了是空对象 ——
     * 应答与签到历史台账都不多出键。
     */
    fun stopFields(): JsonObject {
        val reason = stopped ?: return JsonObject(emptyMap())
        return buildJsonObject {
            put("stopped", reason.wire)
            put("remaining", remaining.size)
        }
    }
}

private fun isDeferred(row: JsonObject): Boolean =
    row["deferred"].asBoolOrNull() == true

/**
 * 逐个处理 [targets]：每开一个之前看一眼 [control]，该停就停，剩下的原样交回。
 *
 * [step] 是「签一个账号」：返回它的结果行。带 `deferred: true` 的行没有真的打出去。
 * 检查只发生在两个账号之间，[step] 一旦开始就不会因为预算或叫停被中断；
 * 它正常返回后才计入 [Progress] 与 [BatchRun]，然后再看下一个账号。
 *
 * [step] 抛出的异常原样向上传播（与上游 panic / 取消时没有半截汇总一致）。
 */
suspend fun stepThrough(
    targets: List<JsonObject>,
    control: BatchControl,
    step: suspend (JsonObject) -> JsonObject,
): BatchRun {
    val done = ArrayList<JsonObject>(targets.size)
    val rows = ArrayList<JsonObject>(targets.size)
    val remaining = ArrayList<JsonObject>()
    val progress = control.trackingProgress

    progress?.begin(targets.size)

    var stopped: StopReason? = null
    var index = 0
    while (index < targets.size) {
        val reason = control.stopReason()
        if (reason != null) {
            stopped = reason
            break
        }
        val account = targets[index]
        val row = step(account)
        progress?.advance(row)
        done.add(account)
        rows.add(row)
        index += 1
    }
    if (index < targets.size) {
        remaining.addAll(targets.subList(index, targets.size))
    }

    return BatchRun(
        done = done,
        rows = rows,
        remaining = remaining,
        stopped = stopped,
    )
}

/**
 * 把「没签完」的说明字段并进 [value]（应答或台账记录）；签完了原样返回。
 *
 * 字段对象里的键覆盖 [value] 中的同名键，其余键保持不动（上游 `with_stop_fields`）。
 */
fun withStopFields(value: JsonObject, fields: JsonObject): JsonObject {
    if (fields.isEmpty()) return value
    val merged = LinkedHashMap<String, JsonElement>(value.size + fields.size)
    merged.putAll(value)
    for ((key, field) in fields) {
        merged[key] = field
    }
    return JsonObject(merged)
}

/**
 * 今天还没签的排前面（组内保持原顺序）：一轮被预算或叫停截断之后再点一次，先轮到
 * 剩下的，不会每次都从头把签过的再走一遍。判据与补签同一份（[checkedInToday]）。
 *
 * 纯函数适配：返回新列表，不修改 [targets]；排序稳定。
 */
fun unfinishedFirst(
    targets: List<JsonObject>,
    nowMillis: Long = System.currentTimeMillis(),
): List<JsonObject> = targets.sortedBy { checkedInToday(it, nowMillis) }

private data class PriorityEntry(
    val account: JsonObject,
    val doneToday: Boolean,
    val interactiveProvider: Boolean,
    val priorCaptcha: Boolean,
)

/**
 * 批量签到排序（组内保持原顺序）：
 *   1. 今天还没签的排前面（`checkedInToday == false`），与 [unfinishedFirst] 同一口径；
 *   2. 同一完成度分组内，无需人工人机验证的提供商排前面，声明了 `claim_verification`
 *      （如小浣熊、ZCode）的提供商集中排在后面；
 *   3. 同一提供商分组内，没有历史 `captcha` 标记的账号排前面，已知需要人工滑块的账号
 *      集中排在后面连续处理。
 *
 * [interactiveProviders] 按 ASCII 大小写不敏感匹配账号的 `provider`（缺失按
 * `workbuddy` 兜底）。[deferCaptcha] 对每个账号调用一次，判断是否已知需要人工验证。
 *
 * 纯函数适配：返回新列表，不修改 [targets]；排序稳定；[deferCaptcha] 只读调用一次。
 */
fun prioritizeTargets(
    targets: List<JsonObject>,
    interactiveProviders: Collection<String>,
    deferCaptcha: (JsonObject) -> Boolean,
    nowMillis: Long = System.currentTimeMillis(),
): List<JsonObject> {
    val entries = targets.map { account ->
        val provider = providerOf(account)
        PriorityEntry(
            account = account,
            doneToday = checkedInToday(account, nowMillis),
            interactiveProvider = interactiveProviders.any { batchAsciiEqualsIgnoreCase(it, provider) },
            priorCaptcha = deferCaptcha(account),
        )
    }
    return entries
        .sortedWith(
            compareBy<PriorityEntry>(
                { it.doneToday },
                { it.interactiveProvider },
                { it.priorCaptcha },
            ),
        )
        .map { it.account }
}

/**
 * 今天是否已经签到（上游 `account_store::checkin_state::checked_in_today`）。
 *
 * - 显式布尔 `checkedInToday` 优先：`false` 会覆盖当天的时间戳；
 * - 否则看 `checkinAt`（毫秒时间戳，仅接受正整数），其**北京时间**自然日等于
 *   [nowMillis] 的北京自然日才算今天；非法 / 非正 / 非整数一律算未签；
 * - 「今天」固定 UTC+8，不跟随本机时区（上游 issue #138 的口径）。
 */
fun checkedInToday(
    account: JsonObject,
    nowMillis: Long = System.currentTimeMillis(),
): Boolean {
    account["checkedInToday"].asBoolOrNull()?.let { return it }
    val at = account["checkinAt"].asLongOrNull()
    if (at == null || at <= 0L) return false
    return beijingDateKey(at) == beijingDateKey(nowMillis)
}

/**
 * 结果行是否失败；失败时返回 `账号名（原因）`，不失败返回 `null`（上游 `failure_of`）。
 *
 * 以下情况不算失败：
 * - 行级 `error` 为空，且 `claim` 表示今天已签到 / 已领取（`success`、`alreadyCompleted`、
 *   结构化 `outcome: claimed|done`、或非失败语义的「已签到 / 已领取」文案）；
 * - 行级 `error` 为空，且国际版活跃链路已成功（`activity.report.succeeded` 或
 *   `activity.webConversation.succeeded`）；
 * - 行级 `error` 为空，且 `claim` 是「中性未领取」：`outcome: inactive|ineligible`，
 *   或文案属于「暂无活动 / 等待重试」的已知集合。
 *
 * 其余情况都算失败：优先用行级 `error`，其次 `claim.error`、`claim.msg`，
 * 都没有时用「签到未完成」；账号名取 `name`，其次 `id`，都没有时「未知账号」。
 */
fun failureOf(row: JsonObject): String? {
    val error = row["error"].textOrNull()
    val claim = row["claim"]
    if (error == null && (dayCompleted(row) || claimPending(claim))) {
        return null
    }
    val claimObject = claim as? JsonObject
    val message = error
        ?: claimObject?.get("error").textOrNull()
        ?: claimObject?.get("msg").textOrNull()
        ?: "签到未完成"
    val name = row["name"].textOrNull()
        ?: row["id"].textOrNull()
        ?: "未知账号"
    return "$name（$message）"
}

private fun beijingDateKey(ms: Long): String =
    Instant.ofEpochMilli(ms).atOffset(BEIJING_OFFSET).toLocalDate().toString()

private fun providerOf(account: JsonObject): String =
    account["provider"].asStringOrNull() ?: DEFAULT_PROVIDER_ID

private fun dayCompleted(row: JsonObject): Boolean {
    if (row["error"].textOrNull() != null) return false
    if (isCheckinClaimCompletedToday(row["claim"])) return true
    return activityReportOk(row) || webConversationOk(row)
}

private fun activityReportOk(row: JsonObject): Boolean {
    val activity = row["activity"] as? JsonObject ?: return false
    val report = activity["report"] as? JsonObject ?: return false
    return report["succeeded"].asBoolOrNull() == true
}

private fun webConversationOk(row: JsonObject): Boolean {
    val activity = row["activity"] as? JsonObject ?: return false
    val web = activity["webConversation"] as? JsonObject ?: return false
    return web["succeeded"].asBoolOrNull() == true
}

/**
 * `claim` 是否表示今天已完成（上游 `checkin_completed_today`）：
 * - `claim.error` 非空即假；
 * - 有字符串 `outcome` 时只认 `claimed` / `done`（覆盖 success 与文案）；
 * - 否则 `success == true` 或 `alreadyCompleted == true` 为真；
 * - 否则看 `msg`：含「可能 / 未能 / 未见 / 失败」时不算完成，含「已签到 / 已领取」才算。
 */
private fun isCheckinClaimCompletedToday(claim: JsonElement?): Boolean {
    val claimObject = claim as? JsonObject ?: return false
    if (claimObject["error"].textOrNull() != null) return false
    val outcome = claimObject["outcome"].asStringOrNull()
    if (outcome != null) {
        return outcome == "claimed" || outcome == "done"
    }
    if (claimObject["success"].asBoolOrNull() == true ||
        claimObject["alreadyCompleted"].asBoolOrNull() == true
    ) {
        return true
    }
    val message = claimObject["msg"].asStringOrNull() ?: ""
    if (NEGATIVE_COMPLETION_MARKERS.any(message::contains)) return false
    return message.contains("已签到") || message.contains("已领取")
}

/**
 * 中性未领取：不是成功、不是已签、也不是失败，而是「此刻没有可领的活动」。
 * 不落签到时间、不计失败；是否重试由调用方结合 `retryAt` 决定。
 */
private fun claimPending(claim: JsonElement?): Boolean {
    if (isCheckinClaimCompletedToday(claim)) return false
    val claimObject = claim as? JsonObject ?: return false
    if (claimObject["error"].textOrNull() != null) return false
    val outcome = claimObject["outcome"].asStringOrNull()
    if (outcome != null) {
        return outcome == "inactive" || outcome == "ineligible"
    }
    val message = claimObject["msg"].asStringOrNull() ?: ""
    return PENDING_MESSAGE_MARKERS.any(message::contains)
}

private val NEGATIVE_COMPLETION_MARKERS = listOf("可能", "未能", "未见", "失败")

private val PENDING_MESSAGE_MARKERS = listOf(
    "没有可领取的签到活动",
    "未下发每日积分活动",
    "暂未给该账号下发每日积分活动",
    "暂无可领取活动",
    "等待重试",
)

private fun JsonElement?.asStringOrNull(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content

/**
 * 上游用 `eq_ignore_ascii_case`：只折叠 A-Z / a-z，不做 Unicode 大小写折叠。
 * Kotlin 的 `equals(ignoreCase = true)` 会把 `ſ` 当 `S`、`K` 当 `K`，口径更宽。
 */
private fun batchAsciiEqualsIgnoreCase(left: String, right: String): Boolean {
    if (left.length != right.length) return false
    for (index in left.indices) {
        val a = left[index]
        val b = right[index]
        if (a == b) continue
        val lowerA = if (a in 'A'..'Z') (a.code + 32).toChar() else a
        val lowerB = if (b in 'A'..'Z') (b.code + 32).toChar() else b
        if (lowerA != lowerB) return false
    }
    return true
}

/**
 * Upstream `summary.rs::text` uses Rust `str::trim()`, i.e. the Unicode
 * `White_Space` property. Kotlin `String.trim()` differs in both directions:
 * it treats U+001C..U+001F as whitespace (Rust does not) and misses U+0085
 * (Rust strips it). Reproduce the Rust set explicitly.
 */
private fun JsonElement?.textOrNull(): String? =
    asStringOrNull()?.let(::trimRustWhitespace)?.takeIf { it.isNotEmpty() }

private fun trimRustWhitespace(value: String): String {
    var start = 0
    var end = value.length
    while (start < end && isRustWhitespace(value[start])) start++
    while (end > start && isRustWhitespace(value[end - 1])) end--
    return value.substring(start, end)
}

private fun isRustWhitespace(ch: Char): Boolean {
    val code = ch.code
    return code in 0x09..0x0D ||
        code == 0x20 ||
        code == 0x85 ||
        code == 0xA0 ||
        code == 0x1680 ||
        code in 0x2000..0x200A ||
        code == 0x2028 ||
        code == 0x2029 ||
        code == 0x202F ||
        code == 0x205F ||
        code == 0x3000
}

private fun JsonElement?.asBoolOrNull(): Boolean? {
    val value = this as? JsonPrimitive ?: return null
    if (value.isString) return null
    return when (value.content) {
        "true" -> true
        "false" -> false
        else -> null
    }
}

private fun JsonElement?.asLongOrNull(): Long? {
    val value = this as? JsonPrimitive ?: return null
    if (value.isString) return null
    return value.content.toLongOrNull()
}
