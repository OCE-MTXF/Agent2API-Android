package com.agent2api.core

import com.agent2api.provider.UpstreamErrorClass
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.ceil

/**
 * 上游限流等待时间策略（源 `core/upstream/retry_after.rs`，纯 Kotlin 移植，无 I/O）。
 *
 * 语义与上游逐条对齐：
 *  - [resetAt]：优先 `retry-after-ms`（毫秒，f64，向上取整）；它缺失、非法、非正、非有限或溢出时
 *    回退到 `retry-after`。`retry-after` 若能解析成 f64 秒数则**直接**用 `now + ceil(seconds * 1000)`
 *    （即使结果是 null 也不再尝试 HTTP 日期）；只有数值解析失败才按 RFC 2822 日期解析，
 *    且只接受严格晚于 `now` 的时刻。
 *  - [apply]：只对 `UpstreamErrorClass.QuotaLimited(status == 429)` 生效；把响应头算出的
 *    `resetAt` 与已有 `resetAt` 取**较晚**者（已有更晚则保留已有），其余分类原样返回。
 *  - [withReset]：只对 `GatewayError.status == 429` 生效；`resetAt` 缺失、已过期或等于 `now`
 *    时原样返回；否则把剩余毫秒数向上取整为秒写入 `retryAfterSeconds`（覆盖旧值）。
 *
 * 时间全部由调用方注入（`nowMs` 默认取墙钟毫秒），测试不 sleep、不依赖真实时钟。
 * 头名大小写不敏感（等价 HTTP `HeaderMap::get`），头值按 Rust `str::trim` 语义裁剪首尾空白。
 * 上游 `HeaderMap::get` 只取同名头的第一个值；本移植以 `Map<String, String>` 表示响应头，
 * 若同一大小写不敏感名字出现多个键，取映射迭代顺序中的第一个。
 */
object UpstreamRetryPolicy {

    private const val RETRY_AFTER_MS_HEADER = "retry-after-ms"
    private const val RETRY_AFTER_HEADER = "retry-after"

    /** Rust `f64::from_str` 的十进制/特殊值文法（不接受下划线、十六进制、类型后缀）。 */
    private val RUST_FLOAT_PATTERN = Regex(
        pattern = "^[+-]?(?:inf(?:inity)?|nan|(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?)$",
        option = RegexOption.IGNORE_CASE,
    )

    /**
     * RFC 2822 `date-time`（对齐 chrono `DateTime::parse_from_rfc2822` 的宽松之处）：
     * 可选星期（后跟逗号）、1-2 位日、3 字母月、4 位年、`HH:mm` 且秒可选、
     * 数值时区 `±HHMM` 或废弃时区名 `UT/GMT/EST/EDT/CST/CDT/MST/MDT/PST/PDT`。
     */
    private val RFC2822_PATTERN = Regex(
        pattern = "^(?:(?:Mon|Tue|Wed|Thu|Fri|Sat|Sun)\\s*,\\s*)?" +
            "([0-9]{1,2})\\s+(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)\\s+([0-9]{4})\\s+" +
            "([0-9]{1,2}):([0-9]{2})(?::([0-9]{2}))?\\s+" +
            "([+-][0-9]{4}|UT|GMT|EST|EDT|CST|CDT|MST|MDT|PST|PDT)$",
        option = RegexOption.IGNORE_CASE,
    )

    private val MONTHS: Map<String, Int> = mapOf(
        "jan" to 1, "feb" to 2, "mar" to 3, "apr" to 4, "may" to 5, "jun" to 6,
        "jul" to 7, "aug" to 8, "sep" to 9, "oct" to 10, "nov" to 11, "dec" to 12,
    )

    /** RFC 2822 §4.3 废弃时区缩写（单位：秒，东为正）。 */
    private val OBSOLETE_ZONE_OFFSET_SECONDS: Map<String, Int> = mapOf(
        "UT" to 0, "GMT" to 0,
        "EST" to -5 * 3600, "EDT" to -4 * 3600,
        "CST" to -6 * 3600, "CDT" to -5 * 3600,
        "MST" to -7 * 3600, "MDT" to -6 * 3600,
        "PST" to -8 * 3600, "PDT" to -7 * 3600,
    )

    /**
     * 源 `retry_after::reset_at`：在响应体被消费前从响应头算出限流恢复时刻（epoch millis）。
     *
     * @param headers 响应头（名字大小写不敏感）
     * @param nowMs 当前时刻（epoch millis）
     * @return 恢复时刻（epoch millis）；无法解析、非正时长、非有限值或溢出时为 `null`
     */
    fun resetAt(headers: Map<String, String>, nowMs: Long = System.currentTimeMillis()): Long? {
        val retryAfterMsText = headerValue(headers, RETRY_AFTER_MS_HEADER)
        if (retryAfterMsText != null) {
            val milliseconds = parseRustF64(retryAfterMsText)
            if (milliseconds != null) {
                val reset = after(nowMs, milliseconds)
                if (reset != null) return reset
            }
        }
        val text = headerValue(headers, RETRY_AFTER_HEADER) ?: return null
        val seconds = parseRustF64(text)
        if (seconds != null) {
            // 上游在这里直接 return：数值解析成功但时长不可用时不再回退到 RFC 2822 日期。
            return after(nowMs, seconds * 1000.0)
        }
        val dateReset = parseRfc2822(text) ?: return null
        return dateReset.takeIf { it > nowMs }
    }

    /**
     * 源 `retry_after::apply`：把响应头的恢复时刻合并进错误分类。
     *
     * 仅 `QuotaLimited(status = 429)` 会更新，合并规则为 `max(已有 resetAt, headerReset)`；
     * 其他分类、非 429 的 `QuotaLimited`、或 `headerReset == null` 时原样返回同一实例。
     */
    fun apply(errorClass: UpstreamErrorClass, headerReset: Long?): UpstreamErrorClass {
        if (headerReset == null) return errorClass
        if (errorClass !is UpstreamErrorClass.QuotaLimited || errorClass.status != 429) return errorClass
        val existing = errorClass.resetAt
        val merged = if (existing == null) headerReset else maxOf(existing, headerReset)
        return if (merged == existing) errorClass else errorClass.copy(resetAt = merged)
    }

    /**
     * 源 `retry_after::with_reset`：给 429 网关错误补上按剩余时间向上取整的 `Retry-After` 秒数。
     *
     * - 非 429：原样返回；
     * - `resetAt == null` 或剩余毫秒（饱和相减）`<= 0`：原样返回；
     * - 否则返回 `copy(retryAfterSeconds = ceil(remaining / 1000))`，其余字段保持不变。
     */
    fun withReset(
        error: GatewayError,
        resetAt: Long?,
        nowMs: Long = System.currentTimeMillis(),
    ): GatewayError {
        if (error.status != 429) return error
        val remaining = saturatingSub(resetAt ?: 0L, nowMs)
        if (remaining <= 0L) return error
        val seconds = remaining / 1000L + if (remaining % 1000L != 0L) 1L else 0L
        return error.copy(retryAfterSeconds = seconds)
    }

    /**
     * 源 `retry_after::after`：`now + ceil(milliseconds)`，带 f64 上下界与 i64 溢出保护。
     *
     * 拒绝：非有限、`<= 0`、`>= i64::MAX as f64`（2^63），以及 `checked_add` 溢出。
     */
    internal fun after(nowMs: Long, milliseconds: Double): Long? {
        if (!milliseconds.isFinite()) return null
        if (milliseconds <= 0.0) return null
        if (milliseconds >= MAX_LONG_AS_DOUBLE) return null
        val delta = ceil(milliseconds).toLong()
        return try {
            Math.addExact(nowMs, delta)
        } catch (_: ArithmeticException) {
            null
        }
    }

    /**
     * 按 Rust `f64::from_str` 的文法解析十进制浮点数。
     *
     * 与 Kotlin/Java `toDoubleOrNull` 的差异在此收口：
     *  - 接受 `+5`、`5.`、`.5`、`1e3`、`inf`、`infinity`、`nan`（大小写不敏感）；
     *  - 拒绝下划线（`1_000`）、十六进制（`0x10`）、类型后缀（`1f` / `1d`）、首尾空白。
     *
     * 特殊值返回 ±Infinity / NaN；这类值随后会被 [after] 拒绝。
     */
    internal fun parseRustF64(text: String): Double? {
        if (!RUST_FLOAT_PATTERN.matches(text)) return null
        val lower = text.lowercase(Locale.ROOT)
        return when {
            lower.endsWith("nan") -> Double.NaN
            lower.endsWith("inf") || lower.endsWith("infinity") ->
                if (lower.startsWith("-")) Double.NEGATIVE_INFINITY else Double.POSITIVE_INFINITY
            else -> text.toDoubleOrNull()
        }
    }

    /**
     * 解析 RFC 2822 日期为 epoch millis；失败（格式、日期越界、未知时区）返回 `null`。
     * 日期本身不校验「星期几是否与日期一致」（chrono 同样忽略）。
     */
    internal fun parseRfc2822(text: String): Long? {
        val match = RFC2822_PATTERN.matchEntire(text) ?: return null
        val groups = match.groupValues
        val day = groups[1].toIntOrNull() ?: return null
        val month = MONTHS[groups[2].lowercase(Locale.ROOT)] ?: return null
        val year = groups[3].toIntOrNull() ?: return null
        val hour = groups[4].toIntOrNull() ?: return null
        val minute = groups[5].toIntOrNull() ?: return null
        val second = if (groups[6].isEmpty()) 0 else groups[6].toIntOrNull() ?: return null
        val offsetSeconds = parseZoneOffsetSeconds(groups[7]) ?: return null
        return try {
            // 本地时刻减时区偏移 = UTC；不直接用 ZoneOffset，避免 Java ±18h 上限窄于 RFC 2822 的 ±2359。
            val localEpochSecond = LocalDateTime.of(year, month, day, hour, minute, second)
                .toEpochSecond(ZoneOffset.UTC)
            Math.multiplyExact(localEpochSecond - offsetSeconds, 1000L)
        } catch (_: DateTimeException) {
            null
        } catch (_: ArithmeticException) {
            null
        }
    }

    private fun parseZoneOffsetSeconds(zone: String): Int? {
        OBSOLETE_ZONE_OFFSET_SECONDS[zone.uppercase(Locale.ROOT)]?.let { return it }
        if (zone.length != 5) return null
        val sign = zone[0]
        if (sign != '+' && sign != '-') return null
        val hours = zone.substring(1, 3).toIntOrNull() ?: return null
        val minutes = zone.substring(3, 5).toIntOrNull() ?: return null
        if (hours > 23 || minutes > 59) return null
        val magnitude = hours * 3600 + minutes * 60
        return if (sign == '-') -magnitude else magnitude
    }

    private fun headerValue(headers: Map<String, String>, name: String): String? {
        val entry = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) } ?: return null
        return entry.value.trim()
    }

    /** Rust `i64::saturating_sub`。 */
    private fun saturatingSub(a: Long, b: Long): Long = try {
        Math.subtractExact(a, b)
    } catch (_: ArithmeticException) {
        if (a < 0L) Long.MIN_VALUE else Long.MAX_VALUE
    }

    /** Rust `i64::MAX as f64`（= 2^63，正好也是 Long.MAX_VALUE 转 double 的结果）。 */
    private val MAX_LONG_AS_DOUBLE: Double = Long.MAX_VALUE.toDouble()
}

/**
 * [AccountRateLimiter.tryAcquire] 的结果（源 `Result<(), Instant>`）：
 *  - [Acquired]：已放行；对受限账号已在滑窗内原子写入当前时间戳；
 *  - [Limited]：达到 `maxRpm` 上限，**未写入**任何记录；[Limited.nextAvailableAtMs] 是最早释放
 *    1 个槽位的时刻（队首最老记录 + 窗口长度）。
 */
sealed interface RateAcquireResult {
    data object Acquired : RateAcquireResult
    data class Limited(val nextAvailableAtMs: Long) : RateAcquireResult
}

/**
 * 账号级内存滑动窗口请求速率限制器（源 `core/upstream/rate_limiter.rs`）。
 *
 * 设计要点与上游一致：
 *  - **滑动窗口**：每个账号只保留窗口内已准入发出的请求时间戳（`ArrayDeque<Long>`，单调毫秒）；
 *    记录在 `now - timestamp >= windowMs` 时过期（恰好等于窗口即过期，窗口内保持计数）；
 *  - **发出前原子占位**：准入阶段必须调用 [tryAcquire]，检查与写入在同一个锁内完成，
 *    并发请求不会同时读到未满而超发；
 *  - **拒绝零损耗**：排队/被拒期间不写时间戳，只有真正获准时才占位；
 *  - **自动回收**：快照类方法顺带清理过期记录与空账号键。
 *
 * 时间完全可注入：构造时传 `clockMs`，或每次调用显式传 `nowMs`（优先于时钟）。
 * 上游用单调 `Instant`；本移植用单调毫秒时间（如 `SystemClock.elapsedRealtime()` 或测试假时钟），
 * 若传入墙钟且发生回拨，未过期的记录不会被误删（等价 `saturating_duration_since` 得 0）。
 *
 * @param windowMs 窗口长度（毫秒），小于 1 时钳制为 1（源 `Duration::from_millis(1)` 下限）
 * @param clockMs 未显式传 `nowMs` 时使用的时钟（默认墙钟毫秒；生产建议传单调时钟）
 */
class AccountRateLimiter(
    windowMs: Long = DEFAULT_RPM_WINDOW_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    /** 实际生效的窗口长度（毫秒）。 */
    val windowMs: Long = windowMs.coerceAtLeast(MIN_WINDOW_MS)

    private val lock = Any()
    private val table = HashMap<String, ArrayDeque<Long>>()

    /**
     * 尝试为指定账号占用 1 个 RPM 滑窗配额（源 `AccountRateLimiter::try_acquire`）。
     *
     * - `accountId` 为空、`maxRpm == 0`：视为不限制，立即 [RateAcquireResult.Acquired]，不写记录；
     *   （上游 `max_rpm` 为 `u64`，本移植对负数同样按不限制处理。）
     * - 滑窗内（裁剪过期记录后）计数 `< maxRpm`：记入 `nowMs` 并返回 [RateAcquireResult.Acquired]；
     * - 已达上限：不写入任何记录，返回 [RateAcquireResult.Limited]；
     *   上限为 Long 范围，超过 Int 上限时等价于「永不触顶」（队列计数实际达不到）。
     */
    fun tryAcquire(
        accountId: String,
        maxRpm: Long,
        nowMs: Long = clockMs(),
    ): RateAcquireResult {
        if (accountId.isEmpty() || maxRpm <= 0L) return RateAcquireResult.Acquired
        synchronized(lock) {
            val queue = table.getOrPut(accountId) { ArrayDeque() }
            pruneQueue(queue, nowMs)
            if (queue.size.toLong() < maxRpm) {
                queue.addLast(nowMs)
                return RateAcquireResult.Acquired
            }
            val nextAvailableAtMs = queue.firstOrNull()?.plus(windowMs) ?: nowMs
            return RateAcquireResult.Limited(nextAvailableAtMs)
        }
    }

    /**
     * 当前各活跃账号的滑窗已用计数快照（源 `used_snapshot`）。
     * 顺带清理所有过期条目与空队列，避免长期运行残留空键。
     */
    fun usedSnapshot(nowMs: Long = clockMs()): Map<String, Int> = synchronized(lock) {
        val snapshot = HashMap<String, Int>()
        val iterator = table.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            pruneQueue(entry.value, nowMs)
            if (entry.value.isEmpty()) {
                iterator.remove()
            } else {
                snapshot[entry.key] = entry.value.size
            }
        }
        snapshot
    }

    /**
     * 查询单个账号在 `maxRpm` 限制下最早可释放配额的时刻（源 `next_available_for`）。
     *
     * 未设限（空账号 / `maxRpm <= 0`）、账号不在表中、窗口记录已全部过期、或未满时返回 `null`；
     * 窗口已过期到空时顺带移除该账号键。已满时返回 `队首最老记录 + windowMs`。
     */
    fun nextAvailableFor(
        accountId: String,
        maxRpm: Long,
        nowMs: Long = clockMs(),
    ): Long? {
        if (accountId.isEmpty() || maxRpm <= 0L) return null
        synchronized(lock) {
            val queue = table[accountId] ?: return null
            pruneQueue(queue, nowMs)
            if (queue.isEmpty()) {
                table.remove(accountId)
                return null
            }
            if (queue.size.toLong() < maxRpm) return null
            val oldest = queue.first()
            return oldest + windowMs
        }
    }

    /**
     * 批量快照每个活跃账号的 `(当前窗口已用数, 最早一条记录过期时刻)`（源 `snapshot_with_expiry`）。
     * 空队列/过期账号顺带移除。
     */
    fun snapshotWithExpiry(nowMs: Long = clockMs()): Map<String, WindowSnapshot> = synchronized(lock) {
        val out = HashMap<String, WindowSnapshot>()
        val iterator = table.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val queue = entry.value
            pruneQueue(queue, nowMs)
            val oldest = queue.firstOrNull()
            if (oldest == null) {
                iterator.remove()
            } else {
                out[entry.key] = WindowSnapshot(used = queue.size, expiresAtMs = oldest + windowMs)
            }
        }
        out
    }

    /** 单个账号的滑窗快照：窗口已用数 + 最早一条记录的过期时刻。 */
    data class WindowSnapshot(
        val used: Int,
        val expiresAtMs: Long,
    )

    /**
     * 等价上游 `prune_queue`：从队首弹出 `now.saturating_duration_since(front) >= window`
     * 的过期记录。`nowMs < front` 时视作经过 0 毫秒（不裁剪）。
     */
    private fun pruneQueue(queue: ArrayDeque<Long>, nowMs: Long) {
        while (true) {
            val front = queue.firstOrNull() ?: return
            if (nowMs < front) return
            if (nowMs - front >= windowMs) {
                queue.removeFirst()
            } else {
                return
            }
        }
    }

    companion object {
        /** 默认滑动窗口长度：60 秒（源 `DEFAULT_RPM_WINDOW`）。 */
        const val DEFAULT_RPM_WINDOW_MS: Long = 60_000L

        /** 窗口下限 1 毫秒（源 `Duration::from_millis(1)`）。 */
        const val MIN_WINDOW_MS: Long = 1L

        /** 等价上游 `AccountRateLimiter::with_window`（窗口下限 1ms）。 */
        fun withWindow(
            windowMs: Long,
            clockMs: () -> Long = { System.currentTimeMillis() },
        ): AccountRateLimiter = AccountRateLimiter(windowMs, clockMs)
    }
}
