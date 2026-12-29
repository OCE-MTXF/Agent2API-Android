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
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * 全局 IP 白名单（上游 v3.7.7 新增，Issue #1146）的纯 Kotlin 内核。
 *
 * 逐条对齐上游 `desktop-tauri/src-tauri/server/src/server/access/ip_whitelist.rs`（584 行；`pub fn`
 * 锚点：`load`:230、`is_allowed`:279、`log_blocked`:296、`snapshot`:338、`update_settings`:346、
 * `add_entry`:380、`remove_entry`:412、`clear_all`:447；私有纯函数：`allow_with`:177、
 * `check_next_state_safe`:203、`parse_env_entries`:128、`normalize_cidr_token`:150；上游单测`:466-584`），
 * 以及它依赖的 `trusted_proxies.rs:26-109`（`normalize_ip` / `Cidr::parse` / `Cidr::contains`）。
 *
 * 上游是进程级全局 `OnceLock<Mutex<RuntimeState>>` + 直接读写 `kv`（key = `panelIpWhitelist`）
 * + 直接读进程环境变量。Android 侧没有同步的 `kv`，也不应在纯内核里读进程环境，因此这里把
 * 三个外部依赖抽成接缝：
 *  - 构造参数 [clock]：毫秒时钟；默认系统时钟（对应上游 `now_ms()`）。
 *  - 构造参数 [onPersist]：状态每次变更后回调与上游 `PersistedState` 同构的 JSON 文本；默认 no-op。
 *    调用时机与上游 `persist()` 一致（设置更新成功 / 添加 / 删除命中 / 清空 / 服务端刷新），
 *    回调必须快速且不得重入本实例。
 *  - 构造参数 [onLog]：与上游 `logging::log(tag, message)` 对齐（tag 恒为 `"[Security]"`）；默认 no-op。
 *  - [load]：启动或整库恢复时调用，`persistedJson` 是 `panelIpWhitelist` 的值（可为 null），
 *    `envDisableRaw` / `envWhitelistRaw` 是 `AGENT2API_IP_WHITELIST_DISABLE` / `AGENT2API_IP_WHITELIST`
 *    的原始值（可为 null）；由接线层负责从环境读取。
 *
 * 与上游的差异（均为适配 JVM 类型系统，不改变可观察语义）：
 *  - `IpAddr` 参数改为 IP 文本（`String`）。入口收到无法解析的 IP 时：白名单已生效且该路由被本
 *    白名单覆盖时 [isAllowed] 返回 `false`（白名单是默认拒绝，故 fail-closed；上游类型上不会出现
 *    非法 IP）；`requesterIp` 非法时防自锁校验按「未知来源」跳过（同上游 `None`）；[logBlocked]
 *    对非法来源直接返回 `false`；`snapshot.clientIp` 非法时输出 `null`。
 *  - 线程安全用 `synchronized`（Rust `Mutex` 中毒恢复在 JVM 无对应概念）。
 *  - Rust `str::trim` / `char::is_whitespace`（Unicode White_Space）在这里用 [IpWhitelistRules] 内的
 *    等价码点集合实现，而不是 Kotlin 默认的 `trim()`（两者对 NBSP 等字符不一致）。
 *  - 不直接依赖同包 `IpBlacklist.kt`（peer-owned）：严格 IPv4/IPv6 解析、规范化、CIDR 运算都在本文件
 *    内部实现，语义与 `trusted_proxies.rs` 的 `normalize_ip` + Rust `IpAddr::from_str` 一致。
 *
 * 接线（deferred，本文件不执行）：管理面中间件在 `/health` 与「本机桌面壳会话」之外的请求上调用
 * `isAllowed(resolvedClientIp, false)`，不通过则 `logBlocked(..., false)` 并回 403
 * `{ success:false, code:"ip_not_whitelisted", error:"当前 IP（...）不在允许访问的白名单中" }`
 * （管理 API 为 JSON；静态页为 `text/plain; charset=utf-8`）；网关中间件对非 `/health` 请求调用
 * `isAllowed(resolvedClientIp, true)`，不通过回 403 `GatewayError`（code `ip_not_whitelisted`；
 * `/v1beta/` 走 Gemini 错误信封）。详见 `android/.scratch/team/reports/v377-ip-whitelist.md`。
 */
class IpWhitelist(
    /** 毫秒时间戳来源；默认系统时钟。测试注入可控时钟。 */
    private val clock: () -> Long = System::currentTimeMillis,
    /** 持久化接缝：状态每次变更后收到与上游 `PersistedState` 同构的 JSON 文本。 */
    private val onPersist: (String) -> Unit = {},
    /** 日志接缝：`(tag, message)`，与上游 `logging::log` 的两个参数一致。 */
    private val onLog: (tag: String, message: String) -> Unit = { _, _ -> },
) {
    private val lock = Any()
    private var settings: IpWhitelistSettings = IpWhitelistSettings()
    private val entries = ArrayList<CompiledEntry>()
    private var envEntries: List<String> = emptyList()
    private var envCidrs: List<IpWhitelistCidr> = emptyList()
    private var envDisabled: Boolean = false
    private val blockLogLimiter = IpWhitelistBlockLogLimiter()

    /**
     * 启动或整库恢复时从持久化 JSON 与环境变量载入 IP 白名单配置（上游 `ip_whitelist.rs:230-276`）。
     *
     * 语义逐条对齐：
     *  - 持久化 JSON 为 null / 非法 / 字段类型错误 → 整体按默认配置处理（`enabled=false`、
     *    `scope=all`、`exemptLoopback=true`、规则为空）；缺省字段取默认值，未知字段忽略；
     *  - 规则按「编译后的网段」去重（保留先出现的一条，note / createdAt 保留），非法规则静默丢弃，
     *    规则文本重新规范化；规则顺序保持持久化顺序；
     *  - 环境变量列表按 `,`、`;`、Unicode 空白切分；空 token 跳过；每个 token trim 后规范化，
     *    非法 token 忽略并按原顺序回调 [onLog]；重复网段按编译结果去重（保留首个标签）；
     *  - 环境变量列表与持久化规则是两个独立来源：[isAllowed] 取二者并集；
     *  - 每次 [load] 都清空内存规则与拦截日志限频表（上游 `last_logged_at.clear()`）。
     *
     * @param persistedJson `panelIpWhitelist` 的值（上游 `kv_get(KV_IP_WHITELIST_KEY)`）。
     * @param envDisableRaw `AGENT2API_IP_WHITELIST_DISABLE` 原始值；`1` / `true` / `on`（忽略大小写与首尾空白）表示应急旁路。
     * @param envWhitelistRaw `AGENT2API_IP_WHITELIST` 原始值（多条目用逗号 / 分号 / 空白分隔）。
     */
    fun load(
        persistedJson: String?,
        envDisableRaw: String? = null,
        envWhitelistRaw: String? = null,
    ) {
        val saved: IpWhitelistPersistedState? = persistedJson?.let { text ->
            try {
                json.decodeFromString(IpWhitelistPersistedState.serializer(), text)
            } catch (_: Exception) {
                null
            }
        }
        val disabled = IpWhitelistRules.envDisableFlag(envDisableRaw)
        val parsedEnv = IpWhitelistRules.parseEnvEntries(envWhitelistRaw ?: "")
        for (item in parsedEnv.invalid) {
            onLog("[Security]", "⚠️  $ENV_IP_WHITELIST 包含无效 IP/CIDR，已忽略: $item")
        }
        var logDisabled = false
        synchronized(lock) {
            envDisabled = disabled
            envEntries = parsedEnv.labels
            envCidrs = parsedEnv.cidrs
            blockLogLimiter.clear()
            entries.clear()
            if (saved != null) {
                settings = saved.settings
                for (entry in saved.entries) {
                    val normalized = IpWhitelistRules.normalizeCidrToken(entry.cidr) ?: continue
                    if (entries.none { it.cidr == normalized.cidr }) {
                        entries.add(CompiledEntry(entry.copy(cidr = normalized.label), normalized.cidr))
                    }
                }
            } else {
                settings = IpWhitelistSettings()
            }
            logDisabled = envDisabled
        }
        if (logDisabled) {
            onLog("[Security]", "⚠️  已设置 $ENV_IP_WHITELIST_DISABLE，全局 IP 白名单临时旁路（应急解锁生效中）")
        }
    }

    /**
     * 判断来源 IP 是否允许访问当前路由（上游 `ip_whitelist.rs:279-293` 的 `is_allowed`）。
     * `isGatewayRoute = true` 表示网关转发面，`false` 表示管理面板面。
     *
     * 顺序与上游 `allow_with`:177-201 一致：应急旁路或未启用 → 放行；路由不在生效范围 →
     * 放行；来源规范化后是回环且 `exemptLoopback` → 放行；否则命中手工规则或环境变量规则才放行。
     * 来源是 IPv4-mapped IPv6（`::ffff:a.b.c.d`）时先折叠成 IPv4，再按本机回环 / 规则匹配。
     */
    fun isAllowed(source: String, isGatewayRoute: Boolean): Boolean = synchronized(lock) {
        IpWhitelistRules.allowWith(
            settings = settings,
            entryCidrs = entries.mapTo(ArrayList(entries.size)) { it.cidr },
            envCidrs = envCidrs,
            envDisabled = envDisabled,
            sourceRaw = source,
            isGatewayRoute = isGatewayRoute,
        )
    }

    /**
     * 按来源 IP 限频记录白名单拦截日志，避免公网扫描刷爆日志表（上游 `ip_whitelist.rs:296-324`）。
     * 同一规范化 IP 在 60 秒冷却窗口内只记录一次；返回本次是否真的记录了日志。
     * 来源无法解析为 IP 时不记录并返回 `false`（见类注释的 JVM 适配说明）。
     *
     * 日志格式（tag 恒为 `"[Security]"`）：
     *  - 管理面：`🛡️ 已拒绝非白名单 IP 访问管理面：{ip} {path}`
     *  - 网关面：`🛡️ 已拒绝非白名单 IP 访问网关接口：{ip} {path}`
     */
    fun logBlocked(source: String, path: String, isGatewayRoute: Boolean): Boolean {
        val normalized = IpWhitelistRules.normalizeIpText(source) ?: return false
        val now = clock()
        val shouldLog = blockLogLimiter.shouldLog(normalized, now)
        if (shouldLog) {
            val target = if (isGatewayRoute) "网关接口" else "管理面"
            onLog("[Security]", "🛡️ 已拒绝非白名单 IP 访问$target：$normalized $path")
        }
        return shouldLog
    }

    /**
     * 生成供设置页展示的完整快照（上游 `ip_whitelist.rs:326-344` 的 `snapshot_locked` / `snapshot`）。
     * JSON 字段名与上游一致：`{ settings: { enabled, scope, exemptLoopback },
     * entries: [{ cidr, note, createdAt }], envEntries: [...], envDisabled, clientIp }`。
     * `clientIp` 传 null 或非法 IP 文本时输出 JSON `null`；合法时输出规范化 IP。
     */
    fun snapshot(clientIp: String? = null): JsonObject = synchronized(lock) {
        snapshotLocked(clientIp)
    }

    /**
     * 局部更新配置（上游 `ip_whitelist.rs:346-378` 的 `update_settings`）：
     * 只处理出现且类型正确的字段（`enabled` / `exemptLoopback` 只认 JSON 布尔字面量；`scope`
     * 只认 JSON 字符串，trim 后忽略大小写匹配 `all` / `panel` / `gateway`）；非法 scope 返回
     * `Result.failure(IllegalArgumentException("白名单生效范围只能选择 all、panel 或 gateway"))`
     * 且不改任何状态、不持久化。
     *
     * 先做防自锁校验（见 [IpWhitelistRules.checkNextStateSafe]），失败时返回与上游一致的中文
     * 错误消息且不改状态；成功后写入并持久化，返回快照（`clientIp` 为规范化后的 [requesterIp]）。
     * 与上游一致：即使状态没有实际变化，校验通过也会持久化一次。
     */
    fun updateSettings(
        payload: JsonObject,
        requesterIp: String? = null,
        isLocalSession: Boolean = false,
    ): Result<JsonObject> = synchronized(lock) {
        var next = settings
        booleanValue(payload["enabled"])?.let { next = next.copy(enabled = it) }
        stringValue(payload["scope"])?.let { raw ->
            val scope = IpWhitelistScope.parse(raw)
                ?: return Result.failure(IllegalArgumentException("白名单生效范围只能选择 all、panel 或 gateway"))
            next = next.copy(scope = scope)
        }
        booleanValue(payload["exemptLoopback"])?.let { next = next.copy(exemptLoopback = it) }
        val error = IpWhitelistRules.checkNextStateSafe(
            nextSettings = next,
            nextCidrs = entries.mapTo(ArrayList(entries.size)) { it.cidr },
            envCidrs = envCidrs,
            envDisabled = envDisabled,
            requesterRaw = requesterIp,
            isLocalSession = isLocalSession,
        )
        if (error != null) return Result.failure(IllegalArgumentException(error))
        settings = next
        persist()
        Result.success(snapshotLocked(requesterIp))
    }

    /**
     * 添加一条 IP / CIDR 规则（上游 `ip_whitelist.rs:380-410` 的 `add_entry`）。
     * 入参 trim 后必须是合法 IPv4、IPv6、IPv4 CIDR（前缀 0–32）或 IPv6 CIDR（前缀 0–128），否则返回
     * `Result.failure(IllegalArgumentException("请输入有效的 IPv4、IPv6 地址或 CIDR 网段（如 192.168.1.0/24）"))`。
     * 存储的 `cidr` 是规范化标签（IPv4-mapped 折叠为 IPv4、IPv6 小写压缩、前缀去前导零，**保留主机位**，
     * 不做网络地址归零，与上游 `normalize_cidr_token` 一致）；去重按编译后的网段，而不是按标签文本。
     * `note` trim 后为空则存空串，否则只保留前 120 个 Unicode 码点；`createdAt` 取 [clock]。
     * 规则数上限 500（只统计手工 / 持久化规则，不含环境变量规则）；上限检查先于重复检查。
     * 本方法不做防自锁校验（与上游一致）。成功时持久化并返回新条目。
     */
    fun addEntry(cidrRaw: String, note: String? = null): Result<IpWhitelistEntry> {
        val normalized = IpWhitelistRules.normalizeCidrToken(cidrRaw)
            ?: return Result.failure(
                IllegalArgumentException("请输入有效的 IPv4、IPv6 地址或 CIDR 网段（如 192.168.1.0/24）"),
            )
        val cleanNote = note
            ?.let { IpWhitelistRules.trimWhitespace(it) }
            ?.takeIf { it.isNotEmpty() }
            ?.let { takeCodePoints(it, 120) }
            ?: ""
        synchronized(lock) {
            if (entries.size >= IP_WHITELIST_MAX_ENTRIES) {
                return Result.failure(
                    IllegalArgumentException("IP 白名单最多支持 $IP_WHITELIST_MAX_ENTRIES 条规则"),
                )
            }
            if (entries.any { it.cidr == normalized.cidr }) {
                return Result.failure(IllegalArgumentException("该 IP 或 CIDR 网段已在白名单中"))
            }
            val entry = IpWhitelistEntry(cidr = normalized.label, note = cleanNote, createdAt = clock())
            entries.add(CompiledEntry(entry, normalized.cidr))
            persist()
            return Result.success(entry)
        }
    }

    /**
     * 删除一条规则（上游 `ip_whitelist.rs:412-445` 的 `remove_entry`）。
     * 入参无法解析 → `Result.failure(IllegalArgumentException("请输入有效的 IPv4、IPv6 地址或 CIDR 网段"))`；
     * 按编译后的网段查找，未命中 → `Result.success(false)`（不校验、不持久化）；
     * 命中时先以「移除后的规则集合」做防自锁校验（含空列表启用校验），失败则保持原状并返回失败；
     * 成功则移除并持久化，返回 `Result.success(true)`。
     */
    fun removeEntry(
        cidrRaw: String,
        requesterIp: String? = null,
        isLocalSession: Boolean = false,
    ): Result<Boolean> {
        val parsed = IpWhitelistRules.normalizeCidrToken(cidrRaw)
            ?: return Result.failure(IllegalArgumentException("请输入有效的 IPv4、IPv6 地址或 CIDR 网段"))
        val target = parsed.cidr
        synchronized(lock) {
            val position = entries.indexOfFirst { it.cidr == target }
            if (position < 0) return Result.success(false)
            val remaining = ArrayList<IpWhitelistCidr>(entries.size - 1)
            for (index in entries.indices) {
                if (index != position) remaining.add(entries[index].cidr)
            }
            val error = IpWhitelistRules.checkNextStateSafe(
                nextSettings = settings,
                nextCidrs = remaining,
                envCidrs = envCidrs,
                envDisabled = envDisabled,
                requesterRaw = requesterIp,
                isLocalSession = isLocalSession,
            )
            if (error != null) return Result.failure(IllegalArgumentException(error))
            entries.removeAt(position)
            persist()
            return Result.success(true)
        }
    }

    /**
     * 清空全部手工 / 持久化规则（环境变量规则不受影响），返回被清掉的条数
     * （上游 `ip_whitelist.rs:447-464` 的 `clear_all`）。清空前以「规则为空」做防自锁校验：
     * 已启用且没有任何环境变量规则 → 失败（即使列表本来就是空的）；已启用且有环境变量规则但
     * 来源不在白名单且非本机会话 → 失败。禁用状态下直接清空（即使列表为空也会持久化）。
     */
    fun clearAll(requesterIp: String? = null, isLocalSession: Boolean = false): Result<Int> = synchronized(lock) {
        val error = IpWhitelistRules.checkNextStateSafe(
            nextSettings = settings,
            nextCidrs = emptyList(),
            envCidrs = envCidrs,
            envDisabled = envDisabled,
            requesterRaw = requesterIp,
            isLocalSession = isLocalSession,
        )
        if (error != null) return Result.failure(IllegalArgumentException(error))
        val count = entries.size
        entries.clear()
        persist()
        Result.success(count)
    }

    // ------------------------------------------------------------------
    // 内部实现（调用方必须持有 lock，除 persist 回调外不调用外部代码）
    // ------------------------------------------------------------------

    private fun snapshotLocked(clientIp: String?): JsonObject {
        val normalizedClient = clientIp?.let { IpWhitelistRules.normalizeIpText(it) }
        return buildJsonObject {
            put("settings", json.encodeToJsonElement(IpWhitelistSettings.serializer(), settings))
            putJsonArray("entries") {
                for (item in entries) {
                    add(json.encodeToJsonElement(IpWhitelistEntry.serializer(), item.entry))
                }
            }
            putJsonArray("envEntries") {
                for (label in envEntries) add(JsonPrimitive(label))
            }
            put("envDisabled", envDisabled)
            put("clientIp", normalizedClient?.let { JsonPrimitive(it) } ?: JsonNull)
        }
    }

    /** 上游 `ip_whitelist.rs:167-175`：序列化后交给持久化接缝（所有字段都写出，与 serde 默认一致）。 */
    private fun persist() {
        val state = IpWhitelistPersistedState(
            settings = settings,
            entries = entries.map { it.entry },
        )
        onPersist(json.encodeToString(IpWhitelistPersistedState.serializer(), state))
    }

    private data class CompiledEntry(
        val entry: IpWhitelistEntry,
        val cidr: IpWhitelistCidr,
    )

    private companion object {
        val json: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        /** serde `as_bool`：只接受 JSON 布尔字面量，字符串 / 数字 / null 一律忽略。 */
        fun booleanValue(element: JsonElement?): Boolean? {
            val primitive = element as? JsonPrimitive ?: return null
            if (primitive.isString) return null
            return primitive.booleanOrNull
        }

        /** serde `as_str`：只接受 JSON 字符串，其它类型一律忽略。 */
        fun stringValue(element: JsonElement?): String? {
            val primitive = element as? JsonPrimitive ?: return null
            return if (primitive.isString) primitive.content else null
        }

        /** 取前 [max] 个 Unicode 码点（Rust `chars().take(max)`）。 */
        fun takeCodePoints(text: String, max: Int): String {
            val count = text.codePointCount(0, text.length)
            if (count <= max) return text
            return text.substring(0, text.offsetByCodePoints(0, max))
        }
    }
}

// ----------------------------------------------------------------------
// 数据模型（JSON 字段名与上游 serde rename_all = "camelCase" 对齐）
// ----------------------------------------------------------------------

/** 白名单生效范围；默认 `all`（同时覆盖管理面板与网关）。 */
@Serializable
enum class IpWhitelistScope {
    @SerialName("all")
    All,

    @SerialName("panel")
    Panel,

    @SerialName("gateway")
    Gateway;

    /** 是否覆盖管理面板面（`all` / `panel`）。 */
    fun coversPanel(): Boolean = this == All || this == Panel

    /** 是否覆盖网关转发面（`all` / `gateway`）。 */
    fun coversGateway(): Boolean = this == All || this == Gateway

    companion object {
        /**
         * 解析配置里的 scope 文本（上游 `IpWhitelistScope::parse`:46-53）：
         * trim 后按 ASCII 忽略大小写匹配 `all` / `panel` / `gateway`，其它返回 null。
         * 注意：持久化 JSON 里的 scope 走 serde 枚举反序列化，只接受精确小写值（非法值令整份
         * 持久化状态按默认配置处理）；本方法只用于 PUT 设置接口的请求体。
         */
        fun parse(raw: String): IpWhitelistScope? = when (
            IpWhitelistRules.asciiLowercase(IpWhitelistRules.trimWhitespace(raw))
        ) {
            "all" -> All
            "panel" -> Panel
            "gateway" -> Gateway
            else -> null
        }
    }
}

/**
 * 白名单配置（上游 `ip_whitelist.rs:60-79`）。
 * 缺省值：`enabled=false`、`scope=all`、`exemptLoopback=true`（回环豁免）。
 */
@Serializable
data class IpWhitelistSettings(
    val enabled: Boolean = false,
    val scope: IpWhitelistScope = IpWhitelistScope.All,
    val exemptLoopback: Boolean = true,
)

/**
 * 一条白名单规则（上游 `ip_whitelist.rs:81-89`）。
 * [cidr] 是规范化标签（如 `203.0.113.5`、`192.168.10.5/24`、`2001:db8::5/32`）；[note] 默认空串，
 * 最多 120 个 Unicode 码点；[createdAt] 为创建时的毫秒时间戳，缺省 0。
 */
@Serializable
data class IpWhitelistEntry(
    val cidr: String,
    val note: String = "",
    val createdAt: Long = 0L,
)

/** 持久化形态（上游 `PersistedState`:91-98；JSON 即 `panelIpWhitelist` 的值）。 */
@Serializable
internal data class IpWhitelistPersistedState(
    val settings: IpWhitelistSettings = IpWhitelistSettings(),
    val entries: List<IpWhitelistEntry> = emptyList(),
)

/** 编译后的 CIDR 网段（上游 `trusted_proxies.rs:37-108` 的 `Cidr`）。 */
internal sealed class IpWhitelistCidr {
    /** IPv4 网段：`network` / `mask` 为 32 位无符号值的低 32 位。 */
    data class V4(val network: Long, val mask: Long) : IpWhitelistCidr()

    /** IPv6 网段：128 位地址拆成高 / 低两个 64 位字（按位比较，符号位无语义）。 */
    data class V6(
        val networkHi: Long,
        val networkLo: Long,
        val maskHi: Long,
        val maskLo: Long,
    ) : IpWhitelistCidr()
}

/** `normalize_cidr_token` 的结果：规范化标签 + 编译后的网段。 */
internal data class IpWhitelistNormalizedCidr(
    val label: String,
    val cidr: IpWhitelistCidr,
)

/** `parse_env_entries` 的结果：去重后的标签、去重后的网段、按原顺序收集的非法 token。 */
internal data class IpWhitelistEnvEntries(
    val labels: List<String>,
    val cidrs: List<IpWhitelistCidr>,
    val invalid: List<String>,
)

// ----------------------------------------------------------------------
// 常量（与上游 ip_whitelist.rs:15-21 同名，加 `IP_WHITELIST_` 前缀避免与同包其它模块冲突）
// ----------------------------------------------------------------------

/** 持久化 key（上游 `KV_IP_WHITELIST_KEY`），供接线层写入 `panelIpWhitelist`。 */
const val KV_IP_WHITELIST_KEY: String = "panelIpWhitelist"

/** 应急旁路开关：`1` / `true` / `on`（忽略大小写与首尾空白）时全局白名单临时失效。 */
const val ENV_IP_WHITELIST_DISABLE: String = "AGENT2API_IP_WHITELIST_DISABLE"

/** 只读环境变量白名单：逗号 / 分号 / 空白分隔的 IP 或 CIDR 列表。 */
const val ENV_IP_WHITELIST: String = "AGENT2API_IP_WHITELIST"

/** 手工 / 持久化规则上限（上游私有常量 `MAX_ENTRIES`；不含环境变量规则）。 */
const val IP_WHITELIST_MAX_ENTRIES: Int = 500

/** 同一 IP 拦截日志冷却窗口：60 秒（上游 `BLOCK_LOG_COOLDOWN_MS`）。 */
const val IP_WHITELIST_BLOCK_LOG_COOLDOWN_MS: Long = 60_000L

/** 拦截日志限频表大小阈值（上游 `MAX_TRACKED_LOG_IPS`；严格大于该值时触发清理）。 */
const val IP_WHITELIST_MAX_TRACKED_LOG_IPS: Int = 4096

// ----------------------------------------------------------------------
// 纯函数规则（与上游 ip_whitelist.rs:121-227 + trusted_proxies.rs:26-109 对应）
// ----------------------------------------------------------------------

/**
 * 不依赖状态的纯规则集合，供 [IpWhitelist] 与同模块单测直接调用。
 * 所有方法都不读写全局可变状态；[IpWhitelist] 在持有自身锁时调用它们。
 */
internal object IpWhitelistRules {
    /** 上游 `check_next_state_safe`:211-216：启用时列表为空（手工规则与环境变量规则都为空）的错误文案。 */
    const val ENABLE_REQUIRES_ENTRY_MESSAGE: String =
        "启用 IP 白名单前请至少添加一条 IP 或 CIDR 规则（或通过 AGENT2API_IP_WHITELIST 环境变量配置）"

    /**
     * 上游 `env_disable_flag`:121-126：trim + ASCII 小写后仅 `1` / `true` / `on` 为真；
     * null、空串、`0`、`false`、`off`、`yes` 等一律为假。
     */
    fun envDisableFlag(raw: String?): Boolean {
        val value = raw?.let { asciiLowercase(trimWhitespace(it)) }
        return value == "1" || value == "true" || value == "on"
    }

    /**
     * 上游 `parse_env_entries`:128-148：按 `,`、`;`、Unicode 空白切分；空 token 跳过；
     * 每个 token trim 后经 `normalize_cidr_token` 解析，非法 token 原样（trim 后）收集；
     * 合法 token 按编译后的网段去重（保留先出现的标签）。
     */
    fun parseEnvEntries(raw: String): IpWhitelistEnvEntries {
        val labels = ArrayList<String>()
        val cidrs = ArrayList<IpWhitelistCidr>()
        val invalid = ArrayList<String>()
        for (token in splitEnvTokens(raw)) {
            val trimmed = trimWhitespace(token)
            if (trimmed.isEmpty()) continue
            val normalized = normalizeCidrToken(trimmed)
            if (normalized != null) {
                if (cidrs.none { it == normalized.cidr }) {
                    labels.add(normalized.label)
                    cidrs.add(normalized.cidr)
                }
            } else {
                invalid.add(trimmed)
            }
        }
        return IpWhitelistEnvEntries(labels, cidrs, invalid)
    }

    /**
     * 上游 `normalize_cidr_token`:150-165：trim 后为空返回 null；先经 `Cidr::parse` 校验，
     * 再做一遍「IP 规范化 + 前缀十进制解析」得到展示标签：
     *  - 含 `/`：标签 = 规范化 IP 文本 + `/` + 前缀十进制值（去前导零；**主机位与原始前缀都保留**，
     *    例如 `::ffff:192.168.10.5/120` 的标签是 `192.168.10.5/120`，尽管其编译结果是 IPv4 /24）；
     *  - 不含 `/`：标签 = 规范化 IP 文本（IPv4-mapped 折叠为 IPv4，IPv6 小写压缩）。
     */
    fun normalizeCidrToken(raw: String): IpWhitelistNormalizedCidr? {
        val trimmed = trimWhitespace(raw)
        if (trimmed.isEmpty()) return null
        val cidr = parseCidr(trimmed) ?: return null
        val slash = trimmed.indexOf('/')
        if (slash >= 0) {
            val ipPart = trimWhitespace(trimmed.substring(0, slash))
            val prefixPart = trimWhitespace(trimmed.substring(slash + 1))
            val parsedIp = IpAddress.parse(ipPart) ?: return null
            val normalizedIp = IpAddress.normalize(parsedIp)
            val prefix = parsePrefixByte(prefixPart) ?: return null
            return IpWhitelistNormalizedCidr("${IpAddress.format(normalizedIp)}/$prefix", cidr)
        }
        val parsedIp = IpAddress.parse(trimmed) ?: return null
        val normalizedIp = IpAddress.normalize(parsedIp)
        return IpWhitelistNormalizedCidr(IpAddress.format(normalizedIp), cidr)
    }

    /**
     * 把 IP 文本解析并规范化成规范文本；非法返回 null。不做 trim，不做 DNS。
     * 规范化 = `trusted_proxies.rs` 的 `normalize_ip`（IPv4-mapped 折叠为 IPv4）+ Rust `IpAddr::to_string`
     * （IPv4 点分十进制；IPv6 RFC 5952 小写压缩，最长零段压缩且并列取最左）。
     */
    fun normalizeIpText(raw: String): String? {
        val parsed = IpAddress.parse(raw) ?: return null
        return IpAddress.format(IpAddress.normalize(parsed))
    }

    /**
     * 上游 `allow_with`:177-201 的判定顺序：
     * 1. 应急旁路或未启用 → 放行；
     * 2. 路由不在生效范围 → 放行（网关路由看 `coversGateway`，否则看 `coversPanel`）；
     * 3. 来源规范化后是回环且 `exemptLoopback` → 放行（127.0.0.0/8 与 `::1`；IPv4-mapped 回环先折叠成 IPv4）；
     * 4. 命中手工规则或环境变量规则 → 放行；否则拒绝。
     * 来源无法解析时在第 3 步之前返回 `false`（JVM 适配；上游类型上不会出现）。
     */
    fun allowWith(
        settings: IpWhitelistSettings,
        entryCidrs: List<IpWhitelistCidr>,
        envCidrs: List<IpWhitelistCidr>,
        envDisabled: Boolean,
        sourceRaw: String,
        isGatewayRoute: Boolean,
    ): Boolean {
        if (envDisabled || !settings.enabled) return true
        if (isGatewayRoute) {
            if (!settings.scope.coversGateway()) return true
        } else if (!settings.scope.coversPanel()) {
            return true
        }
        val source = IpAddress.parse(sourceRaw)?.let { IpAddress.normalize(it) } ?: return false
        if (settings.exemptLoopback && IpAddress.isLoopback(source)) return true
        return entryCidrs.any { cidrContains(it, source) } || envCidrs.any { cidrContains(it, source) }
    }

    /**
     * 上游 `check_next_state_safe`:203-227：
     * 1. 启用且手工规则与环境变量规则都为空 → [ENABLE_REQUIRES_ENTRY_MESSAGE]（即使应急旁路开启、
     *    即使本机会话，也会报这一条）；
     * 2. 非本机会话、非应急旁路、启用、且 scope 覆盖面板面时：若来源 IP 已知且在新状态下会被拦截
     *    → `当前操作会拦截你正在使用的 IP（{规范化 IP}），请先将该 IP 或所属网段加入白名单，或开启「豁免本机回环」`；
     * 3. 其它情况通过（返回 null）。`scope=gateway` 不做第 2 步；来源未知（null / 非法文本）也不做第 2 步。
     */
    fun checkNextStateSafe(
        nextSettings: IpWhitelistSettings,
        nextCidrs: List<IpWhitelistCidr>,
        envCidrs: List<IpWhitelistCidr>,
        envDisabled: Boolean,
        requesterRaw: String?,
        isLocalSession: Boolean,
    ): String? {
        if (nextSettings.enabled && nextCidrs.isEmpty() && envCidrs.isEmpty()) {
            return ENABLE_REQUIRES_ENTRY_MESSAGE
        }
        if (!isLocalSession && !envDisabled && nextSettings.enabled && nextSettings.scope.coversPanel()) {
            val requester = requesterRaw?.let { raw ->
                IpAddress.parse(raw)?.let { IpAddress.normalize(it) }
            }
            if (requester != null) {
                val requesterText = IpAddress.format(requester)
                if (!allowWith(nextSettings, nextCidrs, envCidrs, envDisabled, requesterText, false)) {
                    return "当前操作会拦截你正在使用的 IP（$requesterText），请先将该 IP 或所属网段加入白名单，或开启「豁免本机回环」"
                }
            }
        }
        return null
    }

    /** Rust `str::trim`（Unicode White_Space 码点集合），与 Kotlin 默认 `trim()` 的空白集合不同。 */
    fun trimWhitespace(text: String): String {
        var start = 0
        var end = text.length
        while (start < end && isRustWhitespaceCodePoint(text[start].code)) start++
        while (end > start && isRustWhitespaceCodePoint(text[end - 1].code)) end--
        return text.substring(start, end)
    }

    /** Rust `to_ascii_lowercase`：只转换 A–Z，不改动其它字符。 */
    fun asciiLowercase(text: String): String {
        val builder = StringBuilder(text.length)
        for (ch in text) {
            builder.append(if (ch in 'A'..'Z') (ch.code + 32).toChar() else ch)
        }
        return builder.toString()
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    /** Rust `char::is_whitespace` 的码点集合（Unicode White_Space；全部位于 BMP）。 */
    private fun isRustWhitespaceCodePoint(codePoint: Int): Boolean = when (codePoint) {
        0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x20, 0x85, 0xA0, 0x1680, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000 -> true
        in 0x2000..0x200A -> true
        else -> false
    }

    private fun splitEnvTokens(raw: String): List<String> {
        val tokens = ArrayList<String>()
        var start = 0
        for (index in raw.indices) {
            val ch = raw[index]
            if (ch == ',' || ch == ';' || isRustWhitespaceCodePoint(ch.code)) {
                tokens.add(raw.substring(start, index))
                start = index + 1
            }
        }
        tokens.add(raw.substring(start))
        return tokens
    }

    /** Rust `u8::from_str` 的十进制解析（允许前导零，不接受符号与空白，>255 溢出）。 */
    private fun parsePrefixByte(text: String): Int? {
        if (text.isEmpty()) return null
        var value = 0
        for (ch in text) {
            if (ch !in '0'..'9') return null
            value = value * 10 + (ch - '0')
            if (value > 255) return null
        }
        return value
    }

    /** 上游 `Cidr::parse`:78-100。 */
    private fun parseCidr(tokenRaw: String): IpWhitelistCidr? {
        val token = trimWhitespace(tokenRaw)
        if (token.isEmpty()) return null
        val slash = token.indexOf('/')
        if (slash >= 0) {
            val ipPart = token.substring(0, slash)
            val prefixPart = trimWhitespace(token.substring(slash + 1))
            if (prefixPart.isEmpty() || prefixPart.any { it !in '0'..'9' }) return null
            val prefix = parsePrefixByte(prefixPart) ?: return null
            val ip = IpAddress.parse(trimWhitespace(ipPart)) ?: return null
            return when (ip) {
                is IpAddress.V4 -> cidrV4(ip.value, prefix)
                is IpAddress.V6 -> cidrV6(ip, prefix)
            }
        }
        val ip = IpAddress.parse(token) ?: return null
        return when (val normalized = IpAddress.normalize(ip)) {
            is IpAddress.V4 -> cidrV4(normalized.value, 32)
            is IpAddress.V6 -> cidrV6(normalized, 128)
        }
    }

    /** 上游 `Cidr::v4`:43-56：前缀 > 32 返回 null；network = addr & mask。 */
    private fun cidrV4(addr: Long, prefix: Int): IpWhitelistCidr.V4? {
        if (prefix > 32) return null
        val mask = if (prefix == 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
        return IpWhitelistCidr.V4(network = addr and mask, mask = mask)
    }

    /**
     * 上游 `Cidr::v6`:58-76：前缀 > 128 返回 null；IPv4-mapped 地址且前缀 ≥ 96 时折叠为
     * IPv4 并令前缀减 96（`::ffff:a.b.c.d/120` 等价于 `a.b.c.d/24`）；否则按 IPv6 网段处理。
     */
    private fun cidrV6(addr: IpAddress.V6, prefix: Int): IpWhitelistCidr? {
        if (prefix > 128) return null
        val mapped = IpAddress.toMappedIpv4(addr)
        if (mapped != null && prefix >= 96) return cidrV4(mapped, prefix - 96)
        val maskHi: Long
        val maskLo: Long
        when {
            prefix == 0 -> {
                maskHi = 0L
                maskLo = 0L
            }
            prefix < 64 -> {
                maskHi = -1L shl (64 - prefix)
                maskLo = 0L
            }
            prefix == 64 -> {
                maskHi = -1L
                maskLo = 0L
            }
            prefix == 128 -> {
                maskHi = -1L
                maskLo = -1L
            }
            else -> {
                maskHi = -1L
                maskLo = -1L shl (128 - prefix)
            }
        }
        return IpWhitelistCidr.V6(
            networkHi = addr.hi and maskHi,
            networkLo = addr.lo and maskLo,
            maskHi = maskHi,
            maskLo = maskLo,
        )
    }

    /** 上游 `Cidr::contains`:102-108：来源先规范化；V4 规则只匹配 IPv4 来源，V6 规则只匹配 IPv6 来源。 */
    private fun cidrContains(cidr: IpWhitelistCidr, normalizedIp: IpAddress): Boolean = when (cidr) {
        is IpWhitelistCidr.V4 ->
            normalizedIp is IpAddress.V4 && (normalizedIp.value and cidr.mask) == cidr.network
        is IpWhitelistCidr.V6 ->
            normalizedIp is IpAddress.V6 &&
                (normalizedIp.hi and cidr.maskHi) == cidr.networkHi &&
                (normalizedIp.lo and cidr.maskLo) == cidr.networkLo
    }
}

// ----------------------------------------------------------------------
// 拦截日志限频（上游 ip_whitelist.rs:105-113、296-324 的 `last_logged_at`）
// ----------------------------------------------------------------------

/**
 * 按规范化 IP 的 60 秒日志冷却表。与上游 `RuntimeState.last_logged_at` 语义一致：
 *  - `shouldLog(ip, now)`：若 `now.saturating_sub(prev) < 60_000` 则抑制（不更新 prev）；否则记录 `prev = now` 并返回 true；
 *  - 触发清理的条件是表大小**严格大于** 4096（查询前判断），清理只保留满足
 *    `now.saturating_sub(ts) < 60_000` 的条目（因此刚写入的当前条目以及冷却中的条目都会保留）。
 * 线程安全由本类自身的锁保证；[IpWhitelist] 调用时额外持有实例锁（同线程可重入，无死锁环）。
 */
internal class IpWhitelistBlockLogLimiter {
    private val lock = Any()
    private val lastLoggedAt = HashMap<String, Long>()

    /** 当前被追踪的 IP 数量（测试观测用）。 */
    val trackedIpCount: Int
        get() = synchronized(lock) { lastLoggedAt.size }

    fun clear() {
        synchronized(lock) { lastLoggedAt.clear() }
    }

    fun shouldLog(normalizedIp: String, now: Long): Boolean = synchronized(lock) {
        if (lastLoggedAt.size > IP_WHITELIST_MAX_TRACKED_LOG_IPS) {
            val iterator = lastLoggedAt.entries.iterator()
            while (iterator.hasNext()) {
                val timestamp = iterator.next().value
                if (saturatingSub(now, timestamp) >= IP_WHITELIST_BLOCK_LOG_COOLDOWN_MS) {
                    iterator.remove()
                }
            }
        }
        val previous = lastLoggedAt[normalizedIp]
        if (previous != null && saturatingSub(now, previous) < IP_WHITELIST_BLOCK_LOG_COOLDOWN_MS) {
            false
        } else {
            lastLoggedAt[normalizedIp] = now
            true
        }
    }

    /** Rust `i64::saturating_sub`。时钟回拨时得到负数，仍 `< 60_000`，表现为冷却中。 */
    private fun saturatingSub(a: Long, b: Long): Long {
        val result = a - b
        return if (((a xor b) and (a xor result)) < 0L) {
            if (a < 0L) Long.MIN_VALUE else Long.MAX_VALUE
        } else {
            result
        }
    }
}

// ----------------------------------------------------------------------
// IP 解析 / 规范化（trusted_proxies.rs:26-34 的 normalize_ip + Rust IpAddr::from_str / Display）
// ----------------------------------------------------------------------

/**
 * 严格 IP 地址值：IPv4 用 32 位打包值；IPv6 用高 / 低两个 64 位字。
 * 解析规则对齐 Rust `IpAddr::from_str`（`ip_whitelist.rs` 的 `Cidr::parse` 与 `normalize_cidr_token` 都依赖它）。
 */
private sealed class IpAddress {
    data class V4(val value: Long) : IpAddress()
    data class V6(val hi: Long, val lo: Long) : IpAddress()

    companion object {
        /** 解析 IPv4 或 IPv6 文本（先试 IPv4，再试 IPv6，与 Rust `IpAddr::from_str` 一致）；不 trim。 */
        fun parse(text: String): IpAddress? {
            val v4 = parseV4(text)
            if (v4 != null) return V4(v4)
            val groups = parseV6Groups(text) ?: return null
            val hi = (groups[0].toLong() shl 48) or
                (groups[1].toLong() shl 32) or
                (groups[2].toLong() shl 16) or
                groups[3].toLong()
            val lo = (groups[4].toLong() shl 48) or
                (groups[5].toLong() shl 32) or
                (groups[6].toLong() shl 16) or
                groups[7].toLong()
            return V6(hi, lo)
        }

        /** `normalize_ip`：IPv4-mapped IPv6（`::ffff:a.b.c.d`）折叠为 IPv4，其余原样保留。 */
        fun normalize(ip: IpAddress): IpAddress = when (ip) {
            is V4 -> ip
            is V6 -> toMappedIpv4(ip)?.let { V4(it) } ?: ip
        }

        /** Rust `IpAddr::is_loopback`（入参须已规范化）：IPv4 为 127.0.0.0/8，IPv6 仅 `::1`。 */
        fun isLoopback(ip: IpAddress): Boolean = when (ip) {
            is V4 -> (ip.value ushr 24) == 127L
            is V6 -> ip.hi == 0L && ip.lo == 1L
        }

        /** Rust `IpAddr::to_string` 的规范形式（入参须已规范化）。 */
        fun format(ip: IpAddress): String = when (ip) {
            is V4 -> formatV4(ip.value)
            is V6 -> formatV6(ip)
        }

        /** IPv4-mapped（`::ffff:0:0/96`）折叠为 32 位 IPv4 值；其余返回 null（`to_ipv4_mapped`）。 */
        fun toMappedIpv4(ip: V6): Long? {
            if (ip.hi != 0L) return null
            if ((ip.lo ushr 32) != 0xFFFFL) return null
            return ip.lo and 0xFFFFFFFFL
        }

        /** 严格 IPv4 解析，返回 32 位打包值；拒绝前导零 / 越界 / 缺段 / 符号 / 空白，非法返回 null。 */
        private fun parseV4(text: String): Long? {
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

        private fun hexDigit(ch: Char): Int? = when (ch) {
            in '0'..'9' -> ch - '0'
            in 'a'..'f' -> ch - 'a' + 10
            in 'A'..'F' -> ch - 'A' + 10
            else -> null
        }

        /** 严格 IPv6 解析为 8 个 16 位分组；支持 `::` 压缩与末尾内嵌 IPv4；非法返回 null。 */
        private fun parseV6Groups(text: String): IntArray? {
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
            val head = parseV6Tokens(headTokens, allowIpv4AtEnd = !compressed) ?: return null
            val tail = if (compressed) {
                parseV6Tokens(tailTokens, allowIpv4AtEnd = true) ?: return null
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

        private fun parseV6Tokens(tokens: List<String>, allowIpv4AtEnd: Boolean): IntArray? {
            val out = ArrayList<Int>(tokens.size + 1)
            for ((index, token) in tokens.withIndex()) {
                if (token.isEmpty()) return null
                if (token.contains('.')) {
                    if (!allowIpv4AtEnd || index != tokens.lastIndex) return null
                    val v4 = parseV4(token) ?: return null
                    out.add(((v4 ushr 16) and 0xFFFFL).toInt())
                    out.add((v4 and 0xFFFFL).toInt())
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

        private fun formatV4(value: Long): String {
            val a = (value ushr 24) and 0xFFL
            val b = (value ushr 16) and 0xFFL
            val c = (value ushr 8) and 0xFFL
            val d = value and 0xFFL
            return "$a.$b.$c.$d"
        }

        /** RFC 5952 文本：小写、去前导零、最长且长度 ≥2 的零段压缩为 `::`（并列取最左）。 */
        private fun formatV6(ip: V6): String {
            val groups = IntArray(8)
            for (i in 0 until 4) {
                groups[i] = ((ip.hi ushr (48 - 16 * i)) and 0xFFFFL).toInt()
                groups[4 + i] = ((ip.lo ushr (48 - 16 * i)) and 0xFFFFL).toInt()
            }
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
    }
}
