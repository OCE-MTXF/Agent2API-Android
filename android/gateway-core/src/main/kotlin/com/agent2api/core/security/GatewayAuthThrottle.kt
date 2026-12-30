package com.agent2api.core.security

import kotlin.collections.ArrayDeque

/**
 * 网关 API Key 认证失败防爆破（滑动窗口 + 自动封禁）的纯 Kotlin 内核。
 *
 * 逐条对齐上游 v3.7.7 `desktop-tauri/src-tauri/server/src/server/access/ip_blacklist.rs` 的
 * 网关认证封禁部分（`pub const` :34-46；配置字段 :75-96 与默认值 :122-137；`normalized` :139-153；
 * `FailureOutcome` :218-222；`prune_expired` :249-271；`update_settings` 网关字段 :378-409；
 * `check_blocked` :412-439；`record_gateway_auth_failure` :535-604；`clear_gateway_auth_failures` :607-614；
 * `ban_ip`/`unban_ip`/`clear_all` 对 `gateway_failures` 的清理 :665、:683、:700；
 * 上游单测 `gateway_auth_failure_blocks_gateway_even_with_panel_scope_and_resets_on_success` :880-922）。
 *
 * 纯 Kotlin：无 I/O、无 Android 依赖、不读系统时钟；「现在」一律由调用方以 `nowMs` 显式传入，
 * 同一调用序列恒得同一结果。所有状态由本实例持有（线程安全用 `synchronized`，对应上游
 * `Mutex<RuntimeState>`），因此这是可以独立单测、之后直接落到 gateway-core 的暂存文件
 * （gateway-core/src/main 目前冻结，所以尚未接线，见文末「移植边界」）。
 *
 * 与上游共享状态的关系：上游把网关封禁条目写进与面板登录封禁同一张 `entries` 表
 * （`IpBanSource::Auto`、`strikes = 1`、`block_gateway = true`），而网关失败窗口是独立的内存表
 * `gateway_failures`。本文件把「网关失败窗口 + 网关封禁条目」自包含地放在一个类里，不依赖
 * 现有 `IpBlacklist`（其 `IpBlacklistEntry` 还没有 `blockGateway` 字段）；接线映射见报告
 * `android/.scratch/team/reports/nextwave-3f70-gateway-auth-throttle.md`。
 *
 * 行为要点（均与上游一致，除非另行注明）：
 *  - 默认 20 次 401 / 300 秒滑动窗口 / 封禁 15 分钟；阈值 3–500、窗口 60–3600 秒、封禁 1–10080 分钟；
 *  - 只应记录「未认证」的 401（`model_api_key_required` / `invalid_api_key` / `api_key_expired`），
 *    绝不记录 403/429/500；认证成功一次即清空该 IP 的窗口（[recordAuthSuccess]）；
 *  - 回环地址（127.0.0.0/8、`::1`、折叠后的 IPv4-mapped 回环）默认豁免，不计数也不封禁；
 *  - 网关认证触发的封禁携带 `blockGateway = true`，即使全局 `scope == panel` 也拦截网关面；
 *  - 401 失败窗口在内存中最多跟踪 [MAX_TRACKED_GATEWAY_IPS]（4096）个来源 IP（超限驱逐策略见该常量）；
 *  - 已到期的封禁在 `expiresAt <= now` 时失效（[GatewayAuthBlock.expiresAt]）；封禁到期前再次触发会
 *    以新的 `now + banMinutes` 覆盖条目（上游 `entries.insert` 覆盖语义，不累加、不递增 strikes）。
 *
 * 移植边界（由接线层负责，本文件不实现）：
 *  - 配置持久化（上游写入 `panelIpBlacklist` KV 的 `settings.gateway*` 字段）与进程重启后的恢复；
 *  - 把 [GatewayAuthBlock] 合并进共享黑名单快照（`entries[].blockGateway`）并让 `IpBlacklist.checkBlocked`
 *    在 `isGatewayRoute && scope == Panel` 时放行 `blockGateway == false` 的条目 —— 判定本身已作为纯函数
 *    [gatewayBanBlocksRoute] 提供；
 *  - 客户端 IP 解析（上游 `trusted_proxies::resolve_client_ip`）：Android `gateway-http` 目前没有
 *    `record_gateway_auth_outcome`/`require_api_key` 式的全局中间件，鉴权在各端点 `ApplicationCall.authenticate`；
 *  - JSON 字段（camelCase `gatewayAuthEnabled` / `gatewayMaxFailures` / `gatewayWindowSeconds` /
 *    `gatewayBanMinutes`）到 [GatewayAuthThrottlePatch] 的映射与 `as_u64` / `as_bool` 类型过滤；
 *  - `snapshot()` 的 `blockGateway` 展示字段、日志与 429 `ip_blacklisted` 响应改写。
 */
class GatewayAuthThrottle(
    /** 初始配置按上游 `load()` 的 `normalized()` 语义钳制；之后用 [updateSettings] 严格校验更新。 */
    initialSettings: GatewayAuthThrottleSettings = GatewayAuthThrottleSettings(),
) {
    private val lock = Any()
    private var settings: GatewayAuthThrottleSettings = initialSettings.normalized()

    /** 网关 401 滑动窗口：规范 IP → 窗口内失败时间戳（毫秒，升序）。对应上游 `gateway_failures`。 */
    private val windows = LinkedHashMap<String, ArrayDeque<Long>>()

    /** 网关认证触发的活动封禁：规范 IP → 条目（`blockGateway = true`）。对应上游 `entries` 里 `block_gateway` 的子集。 */
    private val bans = LinkedHashMap<String, GatewayAuthBlock>()

    /** 当前配置的只读视图（上游 `get_settings`，ip_blacklist.rs:332-338）。 */
    fun getSettings(): GatewayAuthThrottleSettings = synchronized(lock) { settings }

    /**
     * 局部更新网关防爆破配置（上游 `update_settings` 的 `gateway*` 字段，ip_blacklist.rs:378-409）。
     * 只处理 [patch] 中非 null 的字段；出现越界值按上游顺序（阈值 → 窗口 → 封禁时长）返回
     * `Result.failure(IllegalArgumentException(上游中文错误文案))`，且**不改任何状态**；
     * 成功后保存 `normalized()` 结果（字段本身已逐个校验，normalized 只作双保险）。
     */
    fun updateSettings(patch: GatewayAuthThrottlePatch): Result<GatewayAuthThrottleSettings> = synchronized(lock) {
        val nextMaxFailures = patch.maxFailures ?: settings.maxFailures
        if (patch.maxFailures != null && patch.maxFailures !in MIN_GATEWAY_MAX_FAILURES..MAX_GATEWAY_MAX_FAILURES) {
            return@synchronized Result.failure(IllegalArgumentException(gatMaxFailuresError()))
        }
        val nextWindowSeconds = patch.windowSeconds ?: settings.windowSeconds
        if (patch.windowSeconds != null &&
            patch.windowSeconds !in MIN_GATEWAY_WINDOW_SECONDS..MAX_GATEWAY_WINDOW_SECONDS
        ) {
            return@synchronized Result.failure(IllegalArgumentException(gatWindowSecondsError()))
        }
        val nextBanMinutes = patch.banMinutes ?: settings.banMinutes
        if (patch.banMinutes != null && patch.banMinutes !in MIN_GATEWAY_BAN_MINUTES..MAX_GATEWAY_BAN_MINUTES) {
            return@synchronized Result.failure(IllegalArgumentException(gatBanMinutesError()))
        }
        val updated = GatewayAuthThrottleSettings(
            enabled = patch.enabled ?: settings.enabled,
            maxFailures = nextMaxFailures,
            windowSeconds = nextWindowSeconds,
            banMinutes = nextBanMinutes,
            exemptLoopback = patch.exemptLoopback ?: settings.exemptLoopback,
        ).normalized()
        settings = updated
        Result.success(updated)
    }

    /**
     * 记录一次网关 API Key 认证 401 失败；滑动窗口内达到阈值时自动封禁该 IP 的网关访问
     * （上游 `record_gateway_auth_failure`，ip_blacklist.rs:535-604）。
     *
     *  - 配置停用 → [GatewayAuthOutcome.Disabled]（不计数；已有封禁不受影响）；
     *  - 回环地址且 `exemptLoopback` → [GatewayAuthOutcome.ExemptLoopback]；
     *  - `ipText` 不是合法 IP → [GatewayAuthOutcome.InvalidAddress]（上游参数类型保证合法，JVM 侧失败开放）；
     *  - 未达阈值 → [GatewayAuthOutcome.Recorded]，`remaining` 为距封禁还差的次数；
     *  - 达到阈值 → 清空该 IP 的失败窗口，写入一条 `blockGateway = true` 的封禁并返回
     *    [GatewayAuthOutcome.Banned]（时长 = `banMinutes`，`strikes` 恒为 1）。
     *
     * 窗口保留规则：时间戳 `ts` 满足 `now - ts > windowMs` 才丢弃（`now == ts + windowMs` 仍计入），
     * 时钟回拨按 `saturating_sub` 视为 0（保留），与上游一致。绝不用于 403/429 等已认证响应。
     */
    fun recordAuthFailure(ipText: String, nowMs: Long): GatewayAuthOutcome {
        val ip = gatNormalizeIp(ipText.trim()) ?: return GatewayAuthOutcome.InvalidAddress
        val now = nowMs
        synchronized(lock) {
            pruneExpired(now)

            if (!settings.enabled) return GatewayAuthOutcome.Disabled
            if (settings.exemptLoopback && gatIsLoopback(ip)) return GatewayAuthOutcome.ExemptLoopback

            val threshold = settings.maxFailures.coerceIn(MIN_GATEWAY_MAX_FAILURES, MAX_GATEWAY_MAX_FAILURES)
            val windowSeconds = settings.windowSeconds.coerceIn(MIN_GATEWAY_WINDOW_SECONDS, MAX_GATEWAY_WINDOW_SECONDS)
            val windowMs = gatSaturatingMultiply(windowSeconds, 1_000L)
            val banMinutes = settings.banMinutes.coerceIn(MIN_GATEWAY_BAN_MINUTES, MAX_GATEWAY_BAN_MINUTES)

            val queue = windows.getOrPut(ip) { ArrayDeque() }
            while (queue.isNotEmpty() && gatSaturatingSub(now, queue.first()) > windowMs) queue.removeFirst()
            queue.addLast(now)
            val failures = queue.size

            if (failures >= threshold) {
                windows.remove(ip)
                enforceTrackedCap(now, windowMs)
                val expiresAt = gatSaturatingAdd(now, gatSaturatingMultiply(banMinutes, 60_000L))
                val reason = gatGatewayBanReason(windowSeconds, threshold)
                bans[ip] = GatewayAuthBlock(
                    ip = ip,
                    reason = reason,
                    bannedAt = now,
                    expiresAt = expiresAt,
                    strikes = 1,
                    blockGateway = true,
                )
                return GatewayAuthOutcome.Banned(
                    durationMinutes = banMinutes,
                    strikes = 1,
                    expiresAt = expiresAt,
                    reason = reason,
                )
            }
            enforceTrackedCap(now, windowMs)
            return GatewayAuthOutcome.Recorded(
                failures = failures,
                remaining = (threshold - failures).coerceAtLeast(0),
            )
        }
    }

    /**
     * 网关认证成功：清零该来源的 401 滑动窗口（上游 `clear_gateway_auth_failures`，ip_blacklist.rs:607-614）。
     * 与上游一致，**不解除**已经生效的封禁条目（封禁到期或由 [clear]/[clearAll] 处理）。
     */
    fun recordAuthSuccess(ipText: String) {
        val ip = gatNormalizeIp(ipText.trim()) ?: return
        synchronized(lock) {
            windows.remove(ip)
        }
    }

    /**
     * 查询该 IP 当前是否有活动的网关认证封禁（对应上游 `check_blocked(ip, true)` 对
     * `gateway_auth` 条目的结果）：先清理到期封禁（`expiresAt <= nowMs` 即失效），再返回条目；
     * 无封禁或 IP 非法返回 null。返回条目的 [GatewayAuthBlock.blockGateway] 恒为 `true`，
     * 因此按 [gatewayBanBlocksRoute] 该类封禁在 `scope == panel` 时仍拦截网关路由。
     * 回环地址只有在该 IP 确实存在封禁（例如 `exemptLoopback = false` 时触发）才会返回条目。
     */
    fun checkBlocked(ipText: String, nowMs: Long): GatewayAuthBlock? {
        val ip = gatNormalizeIp(ipText.trim()) ?: return null
        val now = nowMs
        synchronized(lock) {
            pruneExpired(now)
            return bans[ip]
        }
    }

    /**
     * 清除某 IP 的网关封禁与 401 失败窗口，返回是否真的移除了封禁条目。
     * 对应上游 `unban_ip` / `ban_ip` / `clear_all` 对 `gateway_failures` 的清理（ip_blacklist.rs:665、:683、:700）
     * 与 `clear_gateway_auth_failures` 的并集：只有失败窗口时返回 `false` 但仍会清空窗口。
     * 接线时管理端的解封 / 手动封禁 / 清空操作都必须调用本方法（或 [clearAll]）以保持两侧状态一致。
     */
    fun clear(ipText: String): Boolean {
        val ip = gatNormalizeIp(ipText.trim()) ?: return false
        synchronized(lock) {
            windows.remove(ip)
            return bans.remove(ip) != null
        }
    }

    /**
     * 清空全部网关认证封禁与失败窗口，返回被清除的封禁条目数（上游 `clear_all` 对网关部分的语义，
     * ip_blacklist.rs:692-704；上游返回的是全部 entries 数，这里只统计本模块持有的网关封禁条目）。
     */
    fun clearAll(): Int = synchronized(lock) {
        val count = bans.size
        bans.clear()
        windows.clear()
        count
    }

    /** 诊断用：当前跟踪的网关 401 失败来源 IP 数（断言 4096 上限用；上游无对应公开接口）。 */
    fun trackedIpCount(): Int = synchronized(lock) { windows.size }

    /**
     * 诊断用：当前保存的网关认证封禁条目数（原始计数）。到期条目在 [checkBlocked] / [recordAuthFailure]
     * 时清理；若需要严格「未到期」计数，先触发一次这两个调用再读取。
     */
    fun activeBanCount(): Int = synchronized(lock) { bans.size }

    // ------------------------------------------------------------------
    // 内部状态维护（调用方必须持有 lock）
    // ------------------------------------------------------------------

    /**
     * 清理到期封禁；窗口的过期时间戳在记录该 IP 的下一次失败时按需剔除（上游 ip_blacklist.rs:249-271
     * 只在 `gateway_failures.len() > MAX_TRACKED_GATEWAY_IPS` 时批量清理过期队列）。
     */
    private fun pruneExpired(now: Long) {
        val banIt = bans.entries.iterator()
        while (banIt.hasNext()) {
            if (banIt.next().value.expiresAt <= now) banIt.remove()
        }
    }

    /**
     * 记录一次失败后保证「失败窗口 ≤ 4096 个 IP」。先按上游语义清理全部过期时间戳/空队列
     * （ip_blacklist.rs:258-269 的 retain），若仍超出则驱逐最近一次失败时间最早的 IP
     * （同时间按 IP 文本次序升序，确定性）。上游对仍有窗口内失败的条目不做驱逐，因此
     * 该驱逐是本移植为保证文档上限新增的硬化点，详见 [MAX_TRACKED_GATEWAY_IPS]。
     */
    private fun enforceTrackedCap(now: Long, windowMs: Long) {
        if (windows.size <= MAX_TRACKED_GATEWAY_IPS) return
        val it = windows.entries.iterator()
        while (it.hasNext()) {
            val queue = it.next().value
            while (queue.isNotEmpty() && gatSaturatingSub(now, queue.first()) > windowMs) queue.removeFirst()
            if (queue.isEmpty()) it.remove()
        }
        while (windows.size > MAX_TRACKED_GATEWAY_IPS) {
            var victim: String? = null
            var victimLast = 0L
            for ((candidate, queue) in windows) {
                val last = queue.last()
                val current = victim
                if (current == null || last < victimLast || (last == victimLast && candidate < current)) {
                    victim = candidate
                    victimLast = last
                }
            }
            val chosen = victim ?: break
            windows.remove(chosen)
        }
    }
}

// ----------------------------------------------------------------------
// 数据模型
// ----------------------------------------------------------------------

/**
 * 网关防爆破配置（上游 `IpBlacklistSettings` 的网关字段，ip_blacklist.rs:75-96 / :122-137）。
 * 字段与上游持久化 JSON 的对应：`enabled` ↔ `gatewayAuthEnabled`、`maxFailures` ↔ `gatewayMaxFailures`、
 * `windowSeconds` ↔ `gatewayWindowSeconds`、`banMinutes` ↔ `gatewayBanMinutes`、
 * `exemptLoopback` ↔ 共享的面板设置 `exemptLoopback`（上游网关记录失败时读取同一个开关，ip_blacklist.rs:547）。
 */
data class GatewayAuthThrottleSettings(
    /** 是否记录网关 401 失败（上游 `gatewayAuthEnabled`，默认 true）。 */
    val enabled: Boolean = true,
    /** 滑动窗口内允许的失败次数，达到即封禁（3–500，默认 20）。 */
    val maxFailures: Int = DEFAULT_GATEWAY_MAX_FAILURES,
    /** 滑动窗口长度，单位秒（60–3600，默认 300）。 */
    val windowSeconds: Long = DEFAULT_GATEWAY_WINDOW_SECONDS,
    /** 封禁时长，单位分钟（1–10080，默认 15）。 */
    val banMinutes: Long = DEFAULT_GATEWAY_BAN_MINUTES,
    /** 回环地址豁免（默认 true；上游面板与网关共用 `exemptLoopback`）。 */
    val exemptLoopback: Boolean = true,
) {
    /**
     * 钳制到合法范围，不报错（上游 `IpBlacklistSettings::normalized`，ip_blacklist.rs:140-153），
     * 用于载入旧持久化数据 / 构造时校正。
     */
    fun normalized(): GatewayAuthThrottleSettings = copy(
        maxFailures = maxFailures.coerceIn(MIN_GATEWAY_MAX_FAILURES, MAX_GATEWAY_MAX_FAILURES),
        windowSeconds = windowSeconds.coerceIn(MIN_GATEWAY_WINDOW_SECONDS, MAX_GATEWAY_WINDOW_SECONDS),
        banMinutes = banMinutes.coerceIn(MIN_GATEWAY_BAN_MINUTES, MAX_GATEWAY_BAN_MINUTES),
    )

    /**
     * 严格校验（上游 `update_settings` 的范围检查与中文错误文案，ip_blacklist.rs:381-406）；
     * 任一字段越界返回 `Result.failure(IllegalArgumentException)`，不改任何状态。
     */
    fun validated(): Result<GatewayAuthThrottleSettings> {
        if (maxFailures !in MIN_GATEWAY_MAX_FAILURES..MAX_GATEWAY_MAX_FAILURES) {
            return Result.failure(IllegalArgumentException(gatMaxFailuresError()))
        }
        if (windowSeconds !in MIN_GATEWAY_WINDOW_SECONDS..MAX_GATEWAY_WINDOW_SECONDS) {
            return Result.failure(IllegalArgumentException(gatWindowSecondsError()))
        }
        if (banMinutes !in MIN_GATEWAY_BAN_MINUTES..MAX_GATEWAY_BAN_MINUTES) {
            return Result.failure(IllegalArgumentException(gatBanMinutesError()))
        }
        return Result.success(this)
    }
}

/**
 * 局部配置补丁：`null` 表示该字段未出现在更新请求里（保持原值）；非 null 即参与校验与更新。
 *
 * 上游从 JSON 取字段时用 `as_u64` / `as_bool`：字符串、负数、小数、`null` 都被忽略（等价于补丁里留 null），
 * 只有类型正确且**越界**的整数才报错。接线层把 JSON 映射成补丁时请复刻这一点
 * （`IpBlacklist.kt` 内部已有同构的 `unsignedLongValue` / `booleanValue` 可参考）；
 * 本文件不依赖 kotlinx.serialization，因此不直接接收 `JsonObject`。
 */
data class GatewayAuthThrottlePatch(
    val enabled: Boolean? = null,
    val maxFailures: Int? = null,
    val windowSeconds: Long? = null,
    val banMinutes: Long? = null,
    val exemptLoopback: Boolean? = null,
)

/** 一条网关认证触发的自动封禁（上游 `IpBlacklistEntry` 中 `block_gateway = true` 的自动条目）。 */
data class GatewayAuthBlock(
    /** 规范化后的来源 IP 文本（IPv4 点分十进制 / IPv6 小写压缩 / IPv4-mapped 折叠为 IPv4）。 */
    val ip: String,
    /** 封禁原因（上游格式 `"{window_secs} 秒内网关认证失败 {threshold} 次"`）。 */
    val reason: String,
    /** 触发封禁的时间戳（毫秒）。 */
    val bannedAt: Long,
    /** 到期时间戳（毫秒，`bannedAt + banMinutes * 60_000`，饱和加法）；`expiresAt <= now` 即失效。 */
    val expiresAt: Long,
    /** 递增封禁次数；网关认证封禁固定为 1（不走面板登录的递增逻辑）。 */
    val strikes: Int = 1,
    /**
     * 是否在 `scope == panel` 时也拦截网关路由。网关认证封禁恒为 `true`
     * （上游 ip_blacklist.rs:590 `block_gateway: true`；判定见 `check_blocked` :425 与 [gatewayBanBlocksRoute]）。
     */
    val blockGateway: Boolean = true,
) {
    /**
     * 剩余封禁秒数（上游 `blocked.remaining_seconds`，ip_blacklist.rs:428-430）：
     * `((expiresAt - now).max(1) + 999) / 1000`，向上取整且至少 1 秒。
     */
    fun remainingSeconds(nowMs: Long): Long = gatRemainingSeconds(expiresAt, nowMs)
}

/** [`recordAuthFailure`] 的结果（对应上游 `FailureOutcome`，ip_blacklist.rs:218-222）。 */
sealed interface GatewayAuthOutcome {
    /** 网关防爆破已停用，本次 401 未计数（已有封禁不受影响）。 */
    data object Disabled : GatewayAuthOutcome

    /** 回环地址且开启豁免，本次 401 未计数。 */
    data object ExemptLoopback : GatewayAuthOutcome

    /** 入参不是合法 IP 文本，未计数（上游参数为 `IpAddr`，不会出现；为本移植的 JVM 适配项）。 */
    data object InvalidAddress : GatewayAuthOutcome

    /** 已计数但未达阈值；`remaining` 为距自动封禁还差的失败次数。 */
    data class Recorded(val failures: Int, val remaining: Int) : GatewayAuthOutcome

    /**
     * 本次 401 触发封禁：`durationMinutes` 为封禁分钟数（`strikes` 恒为 1），`expiresAt` 为到期时间戳，
     * `reason` 与写入 [GatewayAuthBlock.reason] 的文案一致。
     */
    data class Banned(
        val durationMinutes: Long,
        val strikes: Int,
        val expiresAt: Long,
        val reason: String,
    ) : GatewayAuthOutcome
}

// ----------------------------------------------------------------------
// 纯函数
// ----------------------------------------------------------------------

/**
 * 上游 `check_blocked`（ip_blacklist.rs:412-439，判定在 :425）对封禁条目与路由/scope 的纯判定：
 *  - `block == null`（无封禁）→ `false`（放行）；
 *  - 网关路由且全局 `scope == panel`（`scopeIsPanelOnly = true`）时，只有 `blockGateway == true`
 *    的条目才拦截（上游 :425 `&& !entry.block_gateway` 则放行）；
 *  - 面板路由（`isGatewayRoute = false`）永远被条目拦截；`scope == all` 时网关路由也永远被拦截。
 *
 * 网关认证封禁的 [GatewayAuthBlock.blockGateway] 恒为 `true`，因此 `scope == panel` 时网关照拦。
 * 接线层可用本函数替换 `IpBlacklist.checkBlocked` 里 `isGatewayRoute && scope == Panel` 的早退分支。
 */
fun gatewayBanBlocksRoute(block: GatewayAuthBlock?, isGatewayRoute: Boolean, scopeIsPanelOnly: Boolean): Boolean {
    if (block == null) return false
    if (isGatewayRoute && scopeIsPanelOnly && !block.blockGateway) return false
    return true
}

/** 封禁原因文案（上游 ip_blacklist.rs:580：`format!("{window_secs} 秒内网关认证失败 {threshold} 次")`）。 */
fun gatGatewayBanReason(windowSeconds: Long, threshold: Int): String =
    "${windowSeconds} 秒内网关认证失败 ${threshold} 次"

// ----------------------------------------------------------------------
// 内部常量与纯工具（`gat` 前缀用于避免与同包其它文件 / 测试辅助函数命名冲突）
// ----------------------------------------------------------------------

/**
 * 网关认证失败阈值默认值（上游 `DEFAULT_GATEWAY_MAX_FAILURES`，ip_blacklist.rs:34）。
 */
const val DEFAULT_GATEWAY_MAX_FAILURES: Int = 20
const val MIN_GATEWAY_MAX_FAILURES: Int = 3
const val MAX_GATEWAY_MAX_FAILURES: Int = 500

/** 网关统计窗口默认值，单位秒（上游 `DEFAULT_GATEWAY_WINDOW_SECONDS`，ip_blacklist.rs:38-40）。 */
const val DEFAULT_GATEWAY_WINDOW_SECONDS: Long = 300L
const val MIN_GATEWAY_WINDOW_SECONDS: Long = 60L
const val MAX_GATEWAY_WINDOW_SECONDS: Long = 3_600L

/** 网关封禁时长默认值，单位分钟（上游 `DEFAULT_GATEWAY_BAN_MINUTES`，ip_blacklist.rs:42-44）。 */
const val DEFAULT_GATEWAY_BAN_MINUTES: Long = 15L
const val MIN_GATEWAY_BAN_MINUTES: Long = 1L
const val MAX_GATEWAY_BAN_MINUTES: Long = 10_080L

/**
 * 跟踪的网关失败来源 IP 上限（上游 `MAX_TRACKED_GATEWAY_IPS`，ip_blacklist.rs:46，私有常量）。
 *
 * 上游只在 `gateway_failures.len() > 4096` 时清理过期队列与空队列，对仍有窗口内失败的条目并不驱逐，
 * 因此大量互异来源同时失败时上游表可超过 4096。本移植保留 4096 的文档上限，并在超限时按
 * 「最近一次失败时间最早优先，同时间按 IP 文本次序」确定性驱逐，保证每次调用返回后 ≤ 4096。
 * 被驱逐 IP 的失败计数会从零开始（内存有界优先于个别 IP 的计数完整性）。
 */
const val MAX_TRACKED_GATEWAY_IPS: Int = 4096

private fun gatMaxFailuresError(): String =
    "网关认证失败阈值必须在 $MIN_GATEWAY_MAX_FAILURES–$MAX_GATEWAY_MAX_FAILURES 之间"

private fun gatWindowSecondsError(): String =
    "网关统计窗口必须在 $MIN_GATEWAY_WINDOW_SECONDS–$MAX_GATEWAY_WINDOW_SECONDS 秒之间"

private fun gatBanMinutesError(): String =
    "网关封禁时长必须在 $MIN_GATEWAY_BAN_MINUTES–$MAX_GATEWAY_BAN_MINUTES 分钟之间"

/** 与上游 `((until - now).max(1) as u64).div_ceil(1000)` 一致（ip_blacklist.rs:428-430）。 */
private fun gatRemainingSeconds(expiresAt: Long, now: Long): Long {
    val millis = (expiresAt - now).coerceAtLeast(1L)
    return (millis + 999L) / 1_000L
}

/** `i64::saturating_sub`（上游 :263/:569/:322 的 `now.saturating_sub(ts)`；时钟回拨得到 0）。 */
private fun gatSaturatingSub(a: Long, b: Long): Long {
    val diff = a - b
    if (((a xor b) and (a xor diff)) < 0L) {
        return if (a >= 0L) Long.MAX_VALUE else Long.MIN_VALUE
    }
    return diff
}

private fun gatSaturatingAdd(a: Long, b: Long): Long {
    val sum = a + b
    // 上溢（a、b 同号且结果异号）时按符号饱和，对应 i64::saturating_add。
    return if (((a xor sum) and (b xor sum)) < 0L) {
        if (a > 0) Long.MAX_VALUE else Long.MIN_VALUE
    } else {
        sum
    }
}

private fun gatSaturatingMultiply(a: Long, b: Long): Long {
    if (a == 0L || b == 0L) return 0L
    val product = a * b
    return if (product / b != a) {
        if ((a > 0) == (b > 0)) Long.MAX_VALUE else Long.MIN_VALUE
    } else {
        product
    }
}

// ----------------------------------------------------------------------
// IP 规范化（自包含端口：等价于 `IpBlacklist.kt` 的 `normalizeIp` 与上游 `trusted_proxies::normalize_ip`
// + Rust `IpAddr` 的严格解析/规范输出；接线合并后可直接换成共享的 `normalizeIp`）
// ----------------------------------------------------------------------

/**
 * 把 IP 文本解析为规范形式；非法输入返回 null（不 trim，调用方自行 trim）。
 *  - IPv4：严格点分十进制（拒绝前导零 / 越界 / 缺段），输出 `a.b.c.d`；
 *  - IPv6：RFC 4291 文本（支持 `::` 压缩与内嵌 IPv4 尾部），输出 RFC 5952 小写压缩形式；
 *  - IPv4-mapped IPv6（`::ffff:a.b.c.d`）折叠为 IPv4 —— 对应 `normalize_ip` 的 `to_ipv4_mapped()`。
 */
private fun gatNormalizeIp(text: String): String? {
    val v4 = gatParseIpv4(text)
    if (v4 != null) return gatFormatIpv4(v4)
    val v6 = gatParseIpv6(text) ?: return null
    val mapped = gatMappedIpv4(v6)
    if (mapped != null) return gatFormatIpv4(mapped)
    return gatFormatIpv6(v6)
}

private fun gatHexDigit(ch: Char): Int? = when (ch) {
    in '0'..'9' -> ch - '0'
    in 'a'..'f' -> ch - 'a' + 10
    in 'A'..'F' -> ch - 'A' + 10
    else -> null
}

/** 严格 IPv4 解析，返回 32 位打包值；非法返回 null。 */
private fun gatParseIpv4(text: String): Long? {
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

private fun gatFormatIpv4(value: Long): String {
    val a = (value ushr 24) and 0xffL
    val b = (value ushr 16) and 0xffL
    val c = (value ushr 8) and 0xffL
    val d = value and 0xffL
    return "$a.$b.$c.$d"
}

/** 严格 IPv6 解析为 8 个 16 位分组；非法返回 null。 */
private fun gatParseIpv6(text: String): IntArray? {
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
    val head = gatParseIpv6Tokens(headTokens, allowIpv4AtEnd = !compressed) ?: return null
    val tail = if (compressed) {
        gatParseIpv6Tokens(tailTokens, allowIpv4AtEnd = true) ?: return null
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

private fun gatParseIpv6Tokens(tokens: List<String>, allowIpv4AtEnd: Boolean): IntArray? {
    val out = ArrayList<Int>(tokens.size + 1)
    for ((index, token) in tokens.withIndex()) {
        if (token.isEmpty()) return null
        if (token.contains('.')) {
            if (!allowIpv4AtEnd || index != tokens.lastIndex) return null
            val v4 = gatParseIpv4(token) ?: return null
            out.add(((v4 ushr 16) and 0xffffL).toInt())
            out.add((v4 and 0xffffL).toInt())
        } else {
            if (token.length > 4) return null
            var value = 0
            for (ch in token) {
                val digit = gatHexDigit(ch) ?: return null
                value = (value shl 4) or digit
            }
            out.add(value)
        }
    }
    return out.toIntArray()
}

/** IPv4-mapped IPv6（`::ffff:a.b.c.d`）折叠为 IPv4 打包值；其它返回 null。 */
private fun gatMappedIpv4(groups: IntArray): Long? {
    for (i in 0 until 5) if (groups[i] != 0) return null
    if (groups[5] != 0xffff) return null
    return (groups[6].toLong() shl 16) or groups[7].toLong()
}

/** RFC 5952 规范文本：小写、去前导零、最长 ≥2 的零段（并列取最左）压缩为 `::`。 */
private fun gatFormatIpv6(groups: IntArray): String {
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
private fun gatIsLoopback(ip: String): Boolean {
    if (ip.contains(':')) return ip == "::1"
    val v4 = gatParseIpv4(ip) ?: return false
    return (v4 ushr 24) == 127L
}
