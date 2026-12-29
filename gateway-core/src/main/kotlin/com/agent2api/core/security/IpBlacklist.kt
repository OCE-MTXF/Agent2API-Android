package com.agent2api.core.security

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * 面板登录防爆破 / IP 黑名单（fail2ban 风格，支持递增封禁与持久化）的纯 Kotlin 内核。
 *
 * 逐条对齐上游 v3.7.6 `desktop-tauri/src-tauri/server/src/server/access/ip_blacklist.rs`
 * （695 行；`pub fn` 锚点：compute_ban_minutes:175、format_blocked_message:186、
 * prune_expired:197、persist:209、load:228、get_settings:267、update_settings:275、
 * check_blocked:320、record_login_failure:348、clear_login_failures:426、ban_ip:439、
 * unban_ip:491、clear_all:511、snapshot:525；上游单测:566-694）。
 *
 * 上游是进程级全局 `OnceLock<Mutex<RuntimeState>>` + 直接读写 `kv`（key = `panelIpBlacklist`）。
 * Android 侧 `kv` 是挂起（Room/settings）访问，不能放进同步内核，因此这里把持久化抽成两个接缝：
 *  - 构造参数 [onPersist]：每次状态变更后回调上游同构的 JSON 文本（调用时机与上游 `persist()` 一致，
 *    都在持锁状态下触发，回调必须快速且不得重入本实例）；默认 no-op；
 *  - [load]：启动/整库恢复时把上次持久化的 JSON 文本喂回（语义同上游 `load()`）。
 * 调用方（网关 HTTP 层 / 服务层）负责把文本写入 `panelIpBlacklist` 并在启动时读回。详见
 * `android/.scratch/team/reports/ip-blacklist-core.md` 的接线计划。
 *
 * 与上游的差异（均为适配 JVM 类型系统，不改变可观察语义）：
 *  - `IpAddr` → 规范化 IP 文本（[normalizeIp]，与 `trusted_proxies.rs:26-34` 的 `normalize_ip` +
 *    Rust `IpAddr::to_string()` 的规范形式一致：IPv4 点分十进制、IPv6 小写压缩、IPv4-mapped 折叠为 IPv4）；
 *  - 线程安全用 `synchronized`（Rust `Mutex` 中毒恢复在 JVM 无对应概念）；
 *  - `strikes` / `failures` 用 `Int` 饱和加法（上游 `u32::saturating_add`；阈值与递增指数上限 12 不受影响）；
 *  - 入口若收到无法解析的 IP 文本：`checkBlocked` 返回 null（不拦截）、`recordLoginFailure` 返回
 *    [FailureOutcome.Disabled]（不记失败）、`clearLoginFailures` no-op —— 上游 `IpAddr` 参数在类型上已保证合法，
 *    正常调用方（Ktor `call.request.origin.remoteAddress` 或已解析的 XFF 值）不会走到该分支；
 *  - `banIp` 的 `durationMinutes` 负值按上游 JSON `as_u64()` 语义视为 `None`（永久封禁），0 同样永久。
 */
class IpBlacklist(
    /** 毫秒时间戳来源；默认系统时钟。测试注入可控时钟。 */
    private val clock: () -> Long = System::currentTimeMillis,
    /** 持久化接缝：状态每次变更后收到与上游 `PersistedState` 同构的 JSON 文本。 */
    private val onPersist: (String) -> Unit = {},
) {
    private val lock = Any()
    private var settings: IpBlacklistSettings = IpBlacklistSettings()
    private val entries = LinkedHashMap<String, IpBlacklistEntry>()
    private val strikes = HashMap<String, StrikeRecord>()
    /** 连续失败计数（纯内存，登录成功 / 触发封禁 / 手动解封 / load 后清零）。 */
    private val failures = HashMap<String, Int>()

    /**
     * 启动或整库恢复时从持久化 JSON 载入配置与封禁记录（上游 ip_blacklist.rs:228-265）。
     * `null` 或非法 JSON → 回到默认配置并清空记录；过期封禁 / 超出 24h 窗口的递增记录被丢弃；
     * 条目与递增记录里的 IP 均重新规范化（Linux/macOS 的持久化数据跨端读入时也成立）。
     */
    fun load(persistedJson: String?) {
        val now = clock()
        val saved: PersistedState? = persistedJson?.let { text ->
            try {
                json.decodeFromString(PersistedState.serializer(), text)
            } catch (_: Exception) {
                null
            }
        }
        synchronized(lock) {
            failures.clear()
            entries.clear()
            strikes.clear()
            if (saved != null) {
                settings = saved.settings.normalized()
                for (entry in saved.entries) {
                    val ip = normalizeIp(entry.ip) ?: continue
                    val expiresAt = entry.expiresAt
                    if (expiresAt == null || expiresAt > now) {
                        entries[ip] = entry.copy(ip = ip)
                    }
                }
                for ((ipText, record) in saved.strikes) {
                    val ip = normalizeIp(ipText) ?: continue
                    if (elapsedSince(now, record.lastBannedAt) <= STRIKE_WINDOW_MS) {
                        strikes[ip] = record
                    }
                }
            } else {
                settings = IpBlacklistSettings()
            }
        }
    }

    fun getSettings(): IpBlacklistSettings = synchronized(lock) { settings }

    /**
     * 局部更新配置（上游 ip_blacklist.rs:275-316）：只处理出现且类型正确的字段；
     * 数值越界 / 非法 scope 返回 `Result.failure(IllegalArgumentException(上游中文错误文案))` 且不改任何状态；
     * 成功后 `normalized()` 并持久化。
     */
    fun updateSettings(payload: JsonObject): Result<IpBlacklistSettings> = synchronized(lock) {
        var enabled = settings.enabled
        var maxFailures = settings.maxFailures
        var banMinutes = settings.banMinutes
        var progressive = settings.progressive
        var scope = settings.scope
        var exemptLoopback = settings.exemptLoopback

        booleanValue(payload["enabled"])?.let { enabled = it }
        unsignedLongValue(payload["maxFailures"])?.let { value ->
            if (value < MIN_MAX_FAILURES || value > MAX_MAX_FAILURES) {
                return@synchronized Result.failure(
                    IllegalArgumentException("连续失败次数必须在 $MIN_MAX_FAILURES–$MAX_MAX_FAILURES 之间"),
                )
            }
            maxFailures = value.toInt()
        }
        unsignedLongValue(payload["banMinutes"])?.let { value ->
            if (value < MIN_BAN_MINUTES || value > MAX_BAN_MINUTES) {
                return@synchronized Result.failure(
                    IllegalArgumentException("基础封禁时长必须在 $MIN_BAN_MINUTES–$MAX_BAN_MINUTES 分钟之间"),
                )
            }
            banMinutes = value
        }
        booleanValue(payload["progressive"])?.let { progressive = it }
        stringValue(payload["scope"])?.let { raw ->
            scope = when (raw.trim().lowercase()) {
                "panel" -> IpBanScope.Panel
                "all" -> IpBanScope.All
                else -> return@synchronized Result.failure(
                    IllegalArgumentException("封禁范围只能选择 panel 或 all"),
                )
            }
        }
        booleanValue(payload["exemptLoopback"])?.let { exemptLoopback = it }

        val updated = IpBlacklistSettings(
            enabled = enabled,
            maxFailures = maxFailures,
            banMinutes = banMinutes,
            progressive = progressive,
            scope = scope,
            exemptLoopback = exemptLoopback,
        ).normalized()
        settings = updated
        persist()
        Result.success(updated)
    }

    /**
     * 检查来源 IP 是否应被当前路由拦截（上游 ip_blacklist.rs:320-345）。
     * `isGatewayRoute = true` 表示 `/v1/…` 等模型转发路由；`false` 表示管理面板路由。
     * 先清理过期条目（有清理则持久化）；`scope == Panel` 时只拦面板路由。
     * 注意：`enabled == false` 只停止记录新的失败，**不会**解除已有封禁（与上游一致）。
     */
    fun checkBlocked(source: String, isGatewayRoute: Boolean): BlockedInfo? {
        val ip = normalizeIp(source) ?: return null
        val now = clock()
        synchronized(lock) {
            if (pruneExpired(now)) persist()
            val entry = entries[ip] ?: return null
            if (isGatewayRoute && settings.scope == IpBanScope.Panel) return null
            return BlockedInfo(
                ip = ip,
                source = entry.source,
                reason = entry.reason,
                expiresAt = entry.expiresAt,
                remainingSeconds = remainingSeconds(entry.expiresAt, now),
                strikes = entry.strikes,
            )
        }
    }

    /**
     * 记录一次面板登录失败；达到阈值时自动封禁（上游 ip_blacklist.rs:348-423）。
     * 禁用 → Disabled；回环且豁免 → ExemptLoopback；未达阈值 → Recorded（含剩余次数）；
     * 触发封禁 → Banned（时长按 `computeBanMinutes` 递增，封禁记录与递增记录一起持久化）。
     */
    fun recordLoginFailure(source: String): FailureOutcome {
        val ip = normalizeIp(source) ?: return FailureOutcome.Disabled
        val now = clock()
        synchronized(lock) {
            pruneExpired(now)

            if (!settings.enabled) return FailureOutcome.Disabled
            if (settings.exemptLoopback && isLoopback(ip)) return FailureOutcome.ExemptLoopback

            val threshold = settings.maxFailures.coerceAtLeast(MIN_MAX_FAILURES)
            val count = saturatingIncrement(failures[ip] ?: 0)
            failures[ip] = count

            if (count >= threshold) {
                failures.remove(ip)
                val nextStrikes = if (settings.progressive) {
                    val record = strikes[ip]
                    if (record != null && elapsedSince(now, record.lastBannedAt) <= STRIKE_WINDOW_MS) {
                        saturatingIncrement(record.strikes)
                    } else {
                        1
                    }
                } else {
                    1
                }
                val durationMinutes = computeBanMinutes(settings.banMinutes, settings.progressive, nextStrikes)
                val expiresAt = saturatingAdd(now, saturatingMultiply(durationMinutes, 60_000L))
                val reason = if (settings.progressive && nextStrikes > 1) {
                    "连续登录失败 $threshold 次（第 $nextStrikes 次递增封禁）"
                } else {
                    "连续登录失败 $threshold 次"
                }
                // 上游无条件写递增记录（即使 progressive=false 也写 strikes=1），保证窗口内切回递增模式时计数连续。
                strikes[ip] = StrikeRecord(strikes = nextStrikes, lastBannedAt = now)
                entries[ip] = IpBlacklistEntry(
                    ip = ip,
                    source = IpBanSource.Auto,
                    reason = reason,
                    bannedAt = now,
                    expiresAt = expiresAt,
                    strikes = nextStrikes,
                )
                persist()
                return FailureOutcome.Banned(durationMinutes = durationMinutes, strikes = nextStrikes)
            }
            return FailureOutcome.Recorded(
                failures = count,
                remaining = (threshold - count).coerceAtLeast(0),
            )
        }
    }

    /**
     * 登录成功：清空该来源的失败计数与递增封禁记录（上游 ip_blacklist.rs:426-436）。
     * 不解除已经生效的封禁条目；仅当确实移除了递增记录时才持久化。
     */
    fun clearLoginFailures(source: String) {
        val ip = normalizeIp(source) ?: return
        synchronized(lock) {
            failures.remove(ip)
            if (strikes.remove(ip) != null) persist()
        }
    }

    /**
     * 手动封禁（上游 ip_blacklist.rs:439-488）。`durationMinutes == null`、0 或负数 → 永久封禁；
     * 超过 [MAX_BAN_MINUTES]（43200）报错；不允许封禁 [requesterIp] 自己；原因去空白、取前 120 个字符，
     * 空则用「管理员手动封禁」。覆盖同一 IP 的已有条目、清空其失败计数，但**不改**递增记录。
     */
    fun banIp(
        ipText: String,
        durationMinutes: Long? = null,
        reason: String? = null,
        requesterIp: String? = null,
    ): Result<IpBlacklistEntry> {
        val ip = normalizeIp(ipText.trim())
            ?: return Result.failure(IllegalArgumentException("请输入有效的 IPv4 或 IPv6 地址"))
        val requester = requesterIp?.let { normalizeIp(it) }
        if (requester != null && requester == ip) {
            return Result.failure(IllegalArgumentException("不能封禁当前正在使用的 IP 地址"))
        }
        val now = clock()
        val expiresAt: Long? = when {
            durationMinutes == null || durationMinutes <= 0L -> null
            durationMinutes > MAX_BAN_MINUTES ->
                return Result.failure(IllegalArgumentException("封禁时长不能超过 $MAX_BAN_MINUTES 分钟"))
            else -> saturatingAdd(now, saturatingMultiply(durationMinutes, 60_000L))
        }
        val cleanReason = reason
            ?.trim { it.isWhitespace() }
            ?.takeIf { it.isNotEmpty() }
            ?.let { takeCodePoints(it, 120) }
            ?: "管理员手动封禁"
        val entry = IpBlacklistEntry(
            ip = ip,
            source = IpBanSource.Manual,
            reason = cleanReason,
            bannedAt = now,
            expiresAt = expiresAt,
            strikes = 0,
        )
        synchronized(lock) {
            entries[ip] = entry
            failures.remove(ip)
            persist()
        }
        return Result.success(entry)
    }

    /**
     * 解除指定 IP 的封禁，并清空其失败与递增计数（上游 ip_blacklist.rs:491-508）。
     * 返回是否真的移除了封禁条目（仅清掉递增/失败记录时返回 false，但仍会持久化）。
     */
    fun unbanIp(ipText: String): Result<Boolean> {
        val ip = normalizeIp(ipText.trim())
            ?: return Result.failure(IllegalArgumentException("请输入有效的 IPv4 或 IPv6 地址"))
        synchronized(lock) {
            val removed = entries.remove(ip) != null
            failures.remove(ip)
            val strikeRemoved = strikes.remove(ip) != null
            if (removed || strikeRemoved) persist()
            return Result.success(removed)
        }
    }

    /** 清空全部封禁记录、失败计数与递增计数，返回被清掉的封禁条目数（上游 ip_blacklist.rs:511-522）。 */
    fun clearAll(): Int = synchronized(lock) {
        val count = entries.size
        entries.clear()
        failures.clear()
        strikes.clear()
        persist()
        count
    }

    /**
     * 生成供设置页展示的完整快照（上游 ip_blacklist.rs:525-563），JSON 字段名与上游一致：
     * `{ settings, entries: [{ ip, source, reason, bannedAt, expiresAt, remainingSeconds, strikes }],
     *    clientIp, progressiveCapMinutes }`；`entries` 按 `bannedAt` 降序（上游无并列次序，Kotlin 稳定排序保留插入顺序）。
     */
    fun snapshot(clientIp: String? = null): JsonObject {
        val now = clock()
        synchronized(lock) {
            if (pruneExpired(now)) persist()
            val normalizedClient = clientIp?.let { normalizeIp(it) }
            val visible = entries.values.sortedWith(compareByDescending<IpBlacklistEntry> { it.bannedAt })
            return buildJsonObject {
                put("settings", json.encodeToJsonElement(IpBlacklistSettings.serializer(), settings))
                putJsonArray("entries") {
                    for (entry in visible) {
                        add(
                            buildJsonObject {
                                put("ip", entry.ip)
                                put("source", json.encodeToJsonElement(IpBanSource.serializer(), entry.source))
                                put("reason", entry.reason)
                                put("bannedAt", entry.bannedAt)
                                put("expiresAt", entry.expiresAt?.let { JsonPrimitive(it) } ?: JsonNull)
                                put(
                                    "remainingSeconds",
                                    remainingSeconds(entry.expiresAt, now)?.let { JsonPrimitive(it) } ?: JsonNull,
                                )
                                put("strikes", entry.strikes)
                            },
                        )
                    }
                }
                put("clientIp", normalizedClient?.let { JsonPrimitive(it) } ?: JsonNull)
                put("progressiveCapMinutes", PROGRESSIVE_CAP_MINUTES)
            }
        }
    }

    // ------------------------------------------------------------------
    // 内部状态维护（调用方必须持有 lock）
    // ------------------------------------------------------------------

    /** 上游 ip_blacklist.rs:197-207：清理到期封禁与窗口外的递增记录；返回是否有变更。 */
    private fun pruneExpired(now: Long): Boolean {
        var changed = false
        val entryIt = entries.entries.iterator()
        while (entryIt.hasNext()) {
            val expiresAt = entryIt.next().value.expiresAt
            if (expiresAt != null && expiresAt <= now) {
                entryIt.remove()
                changed = true
            }
        }
        val strikeIt = strikes.entries.iterator()
        while (strikeIt.hasNext()) {
            val record = strikeIt.next().value
            if (elapsedSince(now, record.lastBannedAt) > STRIKE_WINDOW_MS) {
                strikeIt.remove()
                changed = true
            }
        }
        return changed
    }

    /** 上游 ip_blacklist.rs:209-225：序列化（entries 按 bannedAt 降序、ip 升序）后交给持久化接缝。 */
    private fun persist() {
        val sortedEntries = entries.values.sortedWith(
            compareByDescending<IpBlacklistEntry> { it.bannedAt }.thenBy { it.ip },
        )
        val state = PersistedState(
            settings = settings,
            entries = sortedEntries,
            strikes = strikes.entries.associate { it.key to it.value },
        )
        onPersist(json.encodeToString(PersistedState.serializer(), state))
    }

    private companion object {
        /** 递增记录有效期：24 小时（上游私有常量 `STRIKE_WINDOW_MS`）。 */
        const val STRIKE_WINDOW_MS = 24L * 3600L * 1000L

        val json: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        /** 与上游 `((until - now).max(1) as u64).div_ceil(1000)` 一致。 */
        fun remainingSeconds(expiresAt: Long?, now: Long): Long? = expiresAt?.let { until ->
            val millis = (until - now).coerceAtLeast(1L)
            (millis + 999L) / 1000L
        }

        fun saturatingIncrement(value: Int): Int = if (value == Int.MAX_VALUE) Int.MAX_VALUE else value + 1

        fun saturatingAdd(a: Long, b: Long): Long {
            val sum = a + b
            // 上溢（a、b 同号且结果异号）时按符号饱和，对应 i64::saturating_add / saturating_mul。
            return if (((a xor sum) and (b xor sum)) < 0L) {
                if (a > 0) Long.MAX_VALUE else Long.MIN_VALUE
            } else {
                sum
            }
        }

        fun saturatingMultiply(a: Long, b: Long): Long {
            if (a == 0L || b == 0L) return 0L
            val product = a * b
            return if (product / b != a) {
                if ((a > 0) == (b > 0)) Long.MAX_VALUE else Long.MIN_VALUE
            } else {
                product
            }
        }

        /**
         * `now.saturating_sub(last)`（i64 语义）：时钟回拨得到负数，仍 ≤ 窗口，与上游一致保留记录
         * （只有相差超过 i64 范围时才会与饱和语义不同，现实时间戳不涉及）。
         */
        fun elapsedSince(now: Long, last: Long): Long = now - last

        /** 取前 [max] 个 Unicode 码点（Rust `chars().take(max)`）。 */
        fun takeCodePoints(text: String, max: Int): String {
            val count = text.codePointCount(0, text.length)
            if (count <= max) return text
            return text.substring(0, text.offsetByCodePoints(0, max))
        }

        /** serde `as_bool`：只接受 JSON 布尔字面量，字符串 / 数字 / null 一律忽略。 */
        fun booleanValue(element: JsonElement?): Boolean? {
            val primitive = element as? JsonPrimitive ?: return null
            if (primitive.isString) return null
            return primitive.booleanOrNull
        }

        /** serde `as_u64`：只接受非负整数字面量；字符串、负数、小数、null 一律忽略。 */
        fun unsignedLongValue(element: JsonElement?): Long? {
            val primitive = element as? JsonPrimitive ?: return null
            if (primitive.isString) return null
            val value = primitive.longOrNull ?: return null
            return if (value >= 0L) value else null
        }

        /** serde `as_str`：只接受 JSON 字符串。 */
        fun stringValue(element: JsonElement?): String? {
            val primitive = element as? JsonPrimitive ?: return null
            return if (primitive.isString) primitive.content else null
        }
    }
}

// ----------------------------------------------------------------------
// 数据模型（JSON 字段名与上游 serde rename_all = "camelCase" 对齐）
// ----------------------------------------------------------------------

/** 封禁作用范围；默认只拦管理面板（`panel`），可选同时拦模型转发（`all`）。 */
@Serializable
enum class IpBanScope {
    @SerialName("panel")
    Panel,

    @SerialName("all")
    All,
}

/** 封禁来源：自动触发 / 管理员手动。 */
@Serializable
enum class IpBanSource {
    @SerialName("auto")
    Auto,

    @SerialName("manual")
    Manual,
}

/** 配置（上游 ip_blacklist.rs:59-99）。缺省字段反序列化时取默认值，与上游 `#[serde(default = ...)]` 一致。 */
@Serializable
data class IpBlacklistSettings(
    val enabled: Boolean = true,
    val maxFailures: Int = DEFAULT_MAX_FAILURES,
    val banMinutes: Long = DEFAULT_BAN_MINUTES,
    val progressive: Boolean = true,
    val scope: IpBanScope = IpBanScope.Panel,
    val exemptLoopback: Boolean = true,
) {
    /** 上游 ip_blacklist.rs:102-106：只做钳制（载入旧数据 / 持久化时校正），不报错。 */
    fun normalized(): IpBlacklistSettings = copy(
        maxFailures = maxFailures.coerceIn(MIN_MAX_FAILURES, MAX_MAX_FAILURES),
        banMinutes = banMinutes.coerceIn(MIN_BAN_MINUTES, MAX_BAN_MINUTES),
    )
}

/** 一条封禁记录（上游 ip_blacklist.rs:109-120）。`expiresAt == null` 表示永久；否则为到期时间戳（毫秒）。 */
@Serializable
data class IpBlacklistEntry(
    val ip: String,
    val source: IpBanSource,
    val reason: String,
    val bannedAt: Long,
    val expiresAt: Long?,
    val strikes: Int = 0,
)

/** 递增封禁计数（上游 ip_blacklist.rs:122-127，模块私有）。 */
@Serializable
internal data class StrikeRecord(
    val strikes: Int,
    val lastBannedAt: Long,
)

/** 持久化形态（上游 ip_blacklist.rs:129-138，JSON 即 `panelIpBlacklist` 的值）。 */
@Serializable
internal data class PersistedState(
    val settings: IpBlacklistSettings = IpBlacklistSettings(),
    val entries: List<IpBlacklistEntry> = emptyList(),
    val strikes: Map<String, StrikeRecord> = emptyMap(),
)

/** 拦截结果（上游 ip_blacklist.rs:155-163）。 */
data class BlockedInfo(
    val ip: String,
    val source: IpBanSource,
    val reason: String,
    val expiresAt: Long?,
    val remainingSeconds: Long?,
    val strikes: Int,
)

/** 记录一次登录失败的结果（上游 ip_blacklist.rs:165-171）。 */
sealed interface FailureOutcome {
    /** 防爆破已停用，本次失败未计数。 */
    data object Disabled : FailureOutcome

    /** 回环地址且开启豁免，本次失败未计数。 */
    data object ExemptLoopback : FailureOutcome

    /** 已计数但未达阈值；`remaining` 为距自动封禁还差的次数。 */
    data class Recorded(val failures: Int, val remaining: Int) : FailureOutcome

    /** 本次失败触发（或追加）自动封禁。 */
    data class Banned(val durationMinutes: Long, val strikes: Int) : FailureOutcome
}

// ----------------------------------------------------------------------
// 常量（与上游 ip_blacklist.rs:24-37 同名）
// ----------------------------------------------------------------------

/** 持久化 key（上游 `KV_IP_BLACKLIST_KEY`），供接线层写入 `GatewayStorage.setting/putSetting`。 */
const val KV_IP_BLACKLIST_KEY: String = "panelIpBlacklist"
const val DEFAULT_MAX_FAILURES: Int = 5
const val MIN_MAX_FAILURES: Int = 1
const val MAX_MAX_FAILURES: Int = 100
const val DEFAULT_BAN_MINUTES: Long = 5L
const val MIN_BAN_MINUTES: Long = 1L
const val MAX_BAN_MINUTES: Long = 43_200L
const val PROGRESSIVE_CAP_MINUTES: Long = 24L * 60L

// ----------------------------------------------------------------------
// 纯函数（与上游 ip_blacklist.rs:175-195 对应）
// ----------------------------------------------------------------------

/**
 * 按基础时长与触发次数计算本次封禁时长（分钟）（上游 ip_blacklist.rs:173-184）。
 * 递增模式按 3^(strikes-1) 倍增长（指数封顶 12），时长上限 24 小时（或用户设定的更高基础时长）。
 */
fun computeBanMinutes(baseMinutes: Long, progressive: Boolean, strikes: Int): Long {
    val base = baseMinutes.coerceIn(MIN_BAN_MINUTES, MAX_BAN_MINUTES)
    if (!progressive || strikes <= 1) return base
    val exponent = (strikes - 1).coerceAtMost(12)
    var factor = 1L
    repeat(exponent) { factor *= 3L }
    val cap = maxOf(base, PROGRESSIVE_CAP_MINUTES)
    return minOf(base * factor, cap)
}

/** 拦截提示文案（上游 ip_blacklist.rs:186-195）。 */
fun formatBlockedMessage(info: BlockedInfo): String {
    val remaining = info.remainingSeconds ?: return "当前 IP 已被管理员永久封禁"
    if (remaining < 60L) {
        return "当前 IP 已被封禁，请 ${remaining.coerceAtLeast(1L)} 秒后再试"
    }
    val minutes = (remaining + 59L) / 60L
    return "当前 IP 已被封禁，请 $minutes 分钟后再试"
}

// ----------------------------------------------------------------------
// IP 规范化（上游 trusted_proxies.rs:26-34 的 normalize_ip + Rust IpAddr 的严格解析/规范输出）
// ----------------------------------------------------------------------

/**
 * 把 IP 文本解析为规范形式；非法输入返回 null。不做 DNS、不 trim（调用方自行 trim）。
 *  - IPv4：严格点分十进制（拒绝前导零 / 越界 / 缺段），输出 `a.b.c.d`；
 *  - IPv6：RFC 4291 文本（支持 `::` 压缩与内嵌 IPv4 尾部），输出 RFC 5952 小写压缩形式；
 *  - IPv4-mapped IPv6（`::ffff:a.b.c.d`）折叠为 IPv4 —— 对应 `normalize_ip` 的 `to_ipv4_mapped()`。
 */
fun normalizeIp(text: String): String? {
    val v4 = parseIpv4(text)
    if (v4 != null) return formatIpv4(v4)
    val v6 = parseIpv6(text) ?: return null
    val mapped = mappedIpv4(v6)
    if (mapped != null) return formatIpv4(mapped)
    return formatIpv6(v6)
}

private fun hexDigit(ch: Char): Int? = when (ch) {
    in '0'..'9' -> ch - '0'
    in 'a'..'f' -> ch - 'a' + 10
    in 'A'..'F' -> ch - 'A' + 10
    else -> null
}

/** 严格 IPv4 解析，返回 32 位打包值；非法返回 null。 */
private fun parseIpv4(text: String): Long? {
    val parts = text.split(".")
    if (parts.size != 4) return null
    var value = 0L
    for (part in parts) {
        if (part.isEmpty() || part.length > 3) return null
        if (part.length > 1 && part[0] == '0') return null
        var octet = 0
        for (ch in part) {
            if (ch !in '0'..'9') return null
            octet = octet * 10 + (ch - '0')
        }
        if (octet > 255) return null
        value = (value shl 8) or octet.toLong()
    }
    return value
}

private fun formatIpv4(value: Long): String {
    val a = (value ushr 24) and 0xffL
    val b = (value ushr 16) and 0xffL
    val c = (value ushr 8) and 0xffL
    val d = value and 0xffL
    return "$a.$b.$c.$d"
}

/** 严格 IPv6 解析为 8 个 16 位分组；非法返回 null。 */
private fun parseIpv6(text: String): IntArray? {
    if (text.isEmpty()) return null
    for (ch in text) {
        val allowed = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F' || ch == ':' || ch == '.'
        if (!allowed) return null
    }
    val doubleColon = text.indexOf("::")
    val compressed = doubleColon >= 0
    val headText: String
    val tailText: String
    if (compressed) {
        if (text.indexOf("::", doubleColon + 2) >= 0) return null
        headText = text.substring(0, doubleColon)
        tailText = text.substring(doubleColon + 2)
    } else {
        headText = text
        tailText = ""
    }
    val headTokens = if (headText.isEmpty()) emptyList() else headText.split(":")
    val tailTokens = if (tailText.isEmpty()) emptyList() else tailText.split(":")
    // 内嵌 IPv4 只能出现在整个地址的最后（无压缩时是 head 末尾；有压缩时只能在有内容的 tail 末尾）。
    val head = parseIpv6Tokens(headTokens, allowIpv4AtEnd = !compressed) ?: return null
    val tail = if (compressed) {
        parseIpv6Tokens(tailTokens, allowIpv4AtEnd = true) ?: return null
    } else {
        IntArray(0)
    }
    if (!compressed) {
        if (head.size != 8 || tail.isNotEmpty()) return null
        return head
    }
    if (head.size + tail.size > 7) return null
    val groups = IntArray(8)
    head.copyInto(groups, 0)
    tail.copyInto(groups, 8 - tail.size)
    return groups
}

private fun parseIpv6Tokens(tokens: List<String>, allowIpv4AtEnd: Boolean): IntArray? {
    val out = ArrayList<Int>(tokens.size + 1)
    for ((index, token) in tokens.withIndex()) {
        if (token.isEmpty()) return null
        if (token.contains('.')) {
            if (!allowIpv4AtEnd || index != tokens.lastIndex) return null
            val v4 = parseIpv4(token) ?: return null
            out.add(((v4 ushr 16) and 0xffffL).toInt())
            out.add((v4 and 0xffffL).toInt())
        } else {
            if (token.length > 4) return null
            var value = 0
            for (ch in token) {
                val digit = hexDigit(ch) ?: return null
                value = (value shl 4) or digit
            }
            out.add(value)
        }
    }
    return out.toIntArray()
}

/** IPv4-mapped IPv6（`::ffff:a.b.c.d`）折叠为 IPv4 打包值；其它返回 null。 */
private fun mappedIpv4(groups: IntArray): Long? {
    for (i in 0 until 5) if (groups[i] != 0) return null
    if (groups[5] != 0xffff) return null
    return (groups[6].toLong() shl 16) or groups[7].toLong()
}

/** RFC 5952 规范文本：小写、去前导零、最长 ≥2 的零段（并列取最左）压缩为 `::`。 */
private fun formatIpv6(groups: IntArray): String {
    var bestStart = -1
    var bestLength = 0
    var i = 0
    while (i < 8) {
        if (groups[i] == 0) {
            var j = i
            while (j < 8 && groups[j] == 0) j++
            val length = j - i
            if (length > bestLength && length >= 2) {
                bestLength = length
                bestStart = i
            }
            i = j
        } else {
            i++
        }
    }
    if (bestLength < 2) return groups.joinToString(":") { it.toString(16) }
    val before = (0 until bestStart).joinToString(":") { groups[it].toString(16) }
    val after = (bestStart + bestLength until 8).joinToString(":") { groups[it].toString(16) }
    return "$before::$after"
}

/** 与 `IpAddr::is_loopback` 一致：127.0.0.0/8 或 `::1`（入参须已规范化）。 */
private fun isLoopback(ip: String): Boolean {
    if (ip.contains(':')) return ip == "::1"
    val v4 = parseIpv4(ip) ?: return false
    return (v4 ushr 24) == 127L
}
