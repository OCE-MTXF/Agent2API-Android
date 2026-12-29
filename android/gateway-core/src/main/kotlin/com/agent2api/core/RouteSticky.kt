package com.agent2api.core

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.security.MessageDigest

/**
 * 进程本地会话粘滞 —— 上游 v3.7.6 的纯 Kotlin 移植。
 *
 * 源：
 * - `desktop-tauri/src-tauri/server/src/server/core/upstream/route_sticky.rs`（粘滞表本体，全部语义）
 * - `.../upstream/route_state.rs`（会话键推导：显式标识提取链 + 内容哈希兜底）
 * - `.../core/routing.rs`（粘性置顶在 plan_route 里的三档判定 + 轮换让位的取舍）
 * - `.../config/types.rs`（`StickyMode` / `RoutingPriority` / `ttl_ms`）
 *
 * 纯 Kotlin：不依赖 Android、不做 IO、不落盘（与上游一致：粘滞表是进程内存，
 * 重启清零是正确语义）。所有时间一律由调用方注入 `nowMs` —— 无隐式时钟。
 *
 * 上游语义逐条保留：
 * - 会话键 = 「模型 + 首条用户消息」显式标识优先，都没有才回落内容哈希；
 *   空串 = 不粘（lookup 直接返回 null、bind/forget 直接不写）；
 * - 粘滞表条目 id = SHA-256(`模型.trim().ASCII小写` + `\0` + 会话键) 的 64 位十六进制
 *   （与上游 `entry_id` 逐字对应；管理端点用 64-hex 校验就是它）；
 * - lookup 续命：命中即刷新 `lastSeen` / `ttlMs` 并 +1 hits —— 「auto 档 5 分钟
 *   没往来就放手」的计时靠它维持；
 * - bind 带**世代号**：改绑（rebind）与 clear 都会把世代 +1，旧世代的在途请求
 *   不得把旧绑定写回来（上游头注释的「读取不续期」铁律的另一半）；
 * - forget 只在「绑定的正是这个候选 且 世代未变」时解绑 —— 候选不匹配时不清
 *   （避免覆盖新成功绑定的候选），世代过期时不清；
 * - get/list/rebind 的有效期 = `min(ttlFor(model), 条目记录的 ttlMs)` 且 > 0 ——
 *   TTL 全局调小后，旧条目按两者取小到期；
 * - 表容量 10_000：满了且是新键时驱逐 `lastSeen` 最旧的一条（上游同款；
 *   并列时上游顺序不定，这里按 id 定序，行为确定）；
 * - bind 覆盖时只更新 accountId / apiKey 元数据 / lastSeen / ttlMs；
 *   source / createdAt / hits 保持首次绑定时的值；apiKeyId 非空才覆盖
 *   （连同 apiKeyName 一起覆盖，可能把旧名字清空 —— 上游原样）；
 * - 管理端改绑语义：rebind 成功即世代 +1；条目不存在或该模型 TTL=0 时返回 null
 *   且**不**动世代；
 * - clear（按 id / 模型过滤）无论是否删到东西都把世代 +1（上游原样）。
 *
 * 有意的 Kotlin 适配（行为等价，差异已记录）：
 * - 上游 `Mutex<StickyTable>` 改为 `synchronized` 单锁（单 JVM 进程内等价）；
 * - 世代 `u64` 用 `Long` 位模式等价（只比较相等与 +1 回绕，JVM 两补码回绕一致）；
 * - 内容哈希兜底：上游用 Rust `DefaultHasher`（SipHash-1-3，进程内稳定但跨语言
 *   不可复现），这里改用 SHA-256 前 16 位十六进制 —— 同样 16 hex、进程内/跨进程
 *   都稳定，键值与桌面端不同但内部自洽（键只在本进程粘滞表里当主键用）；
 * - 显式标识长度闸按 **Unicode 码点数**（Rust `chars().count()`）而不是 UTF-16
 *   单元数 —— emoji（代理对）在两种语言里都算 1；
 * - 头值只接受「可见 ASCII」（0x20..0x7E）：上游 `HeaderValue::to_str` 的限制，
 *   非 ASCII（中文 / emoji / 制表符）头值一律当「没有」，回落内容哈希；
 * - `u64` 饱和加减用 [stickySaturatingSub] / 手写饱和加（时间戳均为正数，语义一致）。
 */

// ─── 配置档位（源 config/types.rs 1165-1283）────────────────────

/** 会话粘性档位。`ttlMs() == null` 表示不粘（Off / Turn）。 */
enum class StickyMode(val wire: String) {
    OFF("off"),
    TURN("turn"),
    SESSION("session"),
    AUTO("auto"),
    ;

    /** 粘性记录的存活时长（毫秒）；`null` = 不粘（Off / Turn）。 */
    fun ttlMs(): Long? = when (this) {
        AUTO -> 5L * 60 * 1000
        SESSION -> 6L * 60 * 60 * 1000
        OFF, TURN -> null
    }

    companion object {
        /** 未知值一律回落 AUTO（与上游 `from_id` 一致）。 */
        fun fromId(value: String): StickyMode = when (value) {
            SESSION.wire -> SESSION
            TURN.wire -> TURN
            OFF.wire -> OFF
            else -> AUTO
        }
    }
}

/** 粘性 TTL（毫秒）：0 = 不粘（源 `routing::sticky_ttl_ms`）。 */
fun stickyTtlMs(mode: StickyMode): Long = mode.ttlMs() ?: 0L

/** 生效优先级档位（源 `RoutingPriority`）。 */
enum class StickyPriority(val wire: String) {
    STICKY("sticky"),
    CONSUMPTION("consumption"),
    ;

    /** 会话粘滞是否高于消耗顺序。 */
    val stickyBeatsOrder: Boolean get() = this == STICKY

    companion object {
        /** 未知值一律回落 STICKY（与上游 `from_id` 一致）。 */
        fun fromId(value: String): StickyPriority = when (value) {
            CONSUMPTION.wire -> CONSUMPTION
            else -> STICKY
        }
    }
}

// ─── 条目 id（源 route_sticky.rs entry_id）──────────────────────

/** 管理端点对粘滞条目 id 的形状要求：64 位十六进制。 */
const val STICKY_ENTRY_ID_LENGTH: Int = 64

internal fun stickyIsAsciiHexDigit(c: Char): Boolean =
    c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

/** 管理端「改绑 / 清除」接口对 id 的形状校验（源 routing_workspace.rs）。 */
fun isStickyEntryIdFormat(value: String): Boolean =
    value.length == STICKY_ENTRY_ID_LENGTH && value.all(::stickyIsAsciiHexDigit)

/** 条目 id：SHA-256(ASCII小写(trim(model)) + '\0' + key)，64 位小写十六进制。 */
fun stickyEntryId(key: String, model: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(stickyAsciiLower(model.trim()).toByteArray(Charsets.UTF_8))
    digest.update(0.toByte())
    digest.update(key.toByteArray(Charsets.UTF_8))
    return stickyHexLower(digest.digest())
}

// ─── 条目模型（源 route_sticky.rs StickyEntryInfo）──────────────

/** 粘滞条目的对外只读快照（与上游 `StickyEntryInfo` 字段一一对应）。 */
data class StickyEntryInfo(
    val id: String,
    val accountId: String,
    val model: String,
    val source: String,
    val apiKeyId: String?,
    val apiKeyName: String?,
    val createdAt: Long,
    val lastSeen: Long,
    val ttlMs: Long,
    val hits: Long,
)

/** 条目到期时刻 = lastSeen + 生效 TTL（源 entry_to_json 的 expiresAt）。 */
fun stickyExpiresAt(entry: StickyEntryInfo, effectiveTtlMs: Long): Long =
    entry.lastSeen + effectiveTtlMs

/** 距到期的剩余毫秒，不为负（源 entry_to_json 的 remainingMs）。 */
fun stickyRemainingMs(entry: StickyEntryInfo, nowMs: Long, effectiveTtlMs: Long): Long =
    (stickyExpiresAt(entry, effectiveTtlMs) - nowMs).coerceAtLeast(0L)

/** 生效 TTL = min(按模型的配置 TTL, 条目记录的 TTL)，不为负（源 get/list/rebind 判定）。 */
fun stickyEffectiveTtlMs(entry: StickyEntryInfo, ttlFor: (String) -> Long): Long =
    minOf(ttlFor(entry.model), entry.ttlMs).coerceAtLeast(0L)

// ─── 粘滞表（源 route_sticky.rs StickySessions）─────────────────

/**
 * 进程本地粘滞表。线程安全（单锁）。
 *
 * `ttlFor` 是「模型名 → 该模型生效的粘性 TTL（毫秒；0 = 不粘）」的查询函数，
 * 对应上游从路由配置快照取的 `settings_for(model).sticky.ttl_ms().unwrap_or(0)`；
 * 运行时接线时由路由设置提供（Android 侧可先用常量档位）。
 */
class StickySessions {

    internal class StickyEntry(
        val id: String,
        var accountId: String,
        val model: String,
        val source: String,
        var apiKeyId: String?,
        var apiKeyName: String?,
        val createdAt: Long,
        var lastSeen: Long,
        var ttlMs: Long,
        var hits: Long,
    ) {
        fun toInfo() = StickyEntryInfo(id, accountId, model, source, apiKeyId, apiKeyName, createdAt, lastSeen, ttlMs, hits)
    }

    private val lock = Any()
    private val entries = LinkedHashMap<String, StickyEntry>()
    private var generation: Long = 0

    /** 当前世代（bind/forget 的防串写闸，rebind/clear 后 +1）。 */
    fun generation(): Long = synchronized(lock) { generation }

    /**
     * 会话命中：返回粘住的候选 id；未粘返回 null。
     *
     * 命中即续命（lastSeen=now、ttlMs=当前 TTL、hits+1）。空键 / TTL≤0 直接
     * 不粘。先按条目**记录的** TTL 清理全表，再对命中的条目用**当前** TTL 复查
     * （配置调小后，命中条目按新 TTL 到期）。
     */
    fun lookup(key: String, model: String, nowMs: Long, ttlMs: Long): String? {
        if (key.isEmpty() || ttlMs <= 0) return null
        val id = stickyEntryId(key, model)
        synchronized(lock) {
            pruneByStoredTtl(entries, nowMs)
            val entry = entries[id] ?: return null
            if (stickySaturatingSub(nowMs, entry.lastSeen) > ttlMs) {
                entries.remove(id)
                return null
            }
            entry.lastSeen = nowMs
            entry.ttlMs = ttlMs
            entry.hits = stickySaturatingInc(entry.hits)
            return entry.accountId
        }
    }

    /**
     * 成功转发后写入 / 续写绑定。
     *
     * 世代不匹配时**静默忽略**（旧世代的在途请求不得覆写新绑定）；空键、空候选、
     * TTL≤0 同样不写。apiKeyId 非空时连同 apiKeyName 一起覆盖（上游原样）。
     */
    fun bind(
        key: String,
        model: String,
        accountId: String,
        source: String,
        apiKeyId: String?,
        apiKeyName: String?,
        nowMs: Long,
        ttlMs: Long,
        generation: Long,
    ) {
        if (key.isEmpty() || accountId.isEmpty() || ttlMs <= 0) return
        synchronized(lock) {
            if (this.generation != generation) return
            pruneByStoredTtl(entries, nowMs)
            val id = stickyEntryId(key, model)
            if (entries.size >= MAX_ENTRIES && !entries.containsKey(id)) {
                val comparator = Comparator<MutableMap.MutableEntry<String, StickyEntry>> { a, b ->
                    val bySeen = a.value.lastSeen.compareTo(b.value.lastSeen)
                    if (bySeen != 0) bySeen else a.key.compareTo(b.key)
                }
                val oldest = entries.entries.minWithOrNull(comparator)?.key
                if (oldest != null) entries.remove(oldest)
            }
            val keyId = apiKeyId?.trim()?.takeIf { it.isNotEmpty() }
            val keyName = apiKeyName?.trim()?.takeIf { it.isNotEmpty() }
            var entry = entries[id]
            if (entry == null) {
                entry = StickyEntry(id, accountId, model, source, keyId, keyName, nowMs, nowMs, ttlMs, 0)
                entries[id] = entry
            }
            entry.accountId = accountId
            if (keyId != null) {
                entry.apiKeyId = keyId
                entry.apiKeyName = keyName
            }
            entry.lastSeen = nowMs
            entry.ttlMs = ttlMs
        }
    }

    /** 按 id 读单条（get/list/rebind 同款：生效 TTL = min(ttlFor, 记录 TTL) 且 > 0）。 */
    fun get(id: String, nowMs: Long, ttlFor: (String) -> Long): StickyEntryInfo? {
        if (id.isEmpty()) return null
        synchronized(lock) {
            pruneByEffectiveTtl(entries, nowMs, ttlFor)
            return entries[id]?.toInfo()
        }
    }

    /**
     * 手动强制改绑某条活跃粘滞会话到指定候选，并递增世代防止在途请求覆盖。
     *
     * 条目不存在返回 null；该模型 TTL≤0 时删除条目并返回 null（两种情况都
     * **不**递增世代 —— 与上游一致：只有真的改绑成功才 +1）。
     */
    fun rebind(id: String, candidateId: String, nowMs: Long, ttlFor: (String) -> Long): StickyEntryInfo? {
        if (id.isEmpty() || candidateId.isEmpty()) return null
        synchronized(lock) {
            pruneByEffectiveTtl(entries, nowMs, ttlFor)
            val entry = entries[id] ?: return null
            val ttl = ttlFor(entry.model)
            if (ttl <= 0) {
                entries.remove(id)
                return null
            }
            entry.accountId = candidateId
            entry.lastSeen = nowMs
            entry.ttlMs = ttl
            generation = generation + 1
            return entry.toInfo()
        }
    }

    /** 面板列表：按模型过滤（ASCII 大小写不敏感），lastSeen 新的在前。 */
    fun list(model: String?, nowMs: Long, ttlFor: (String) -> Long): List<StickyEntryInfo> {
        synchronized(lock) {
            pruneByEffectiveTtl(entries, nowMs, ttlFor)
            return entries.values
                .filter { model == null || stickyAsciiEqualsIgnoreCase(it.model, model) }
                .sortedWith(compareByDescending<StickyEntry> { it.lastSeen }.thenBy { it.id })
                .map { it.toInfo() }
        }
    }

    /**
     * 某个候选失败后解除该会话的绑定（仅当绑定的正是这个候选且世代未变）。
     * 空 key / 空候选 / 世代不匹配都不动表。
     */
    fun forget(key: String, model: String, candidate: String, generation: Long) {
        if (key.isEmpty() || candidate.isEmpty()) return
        synchronized(lock) {
            if (this.generation != generation) return
            val id = stickyEntryId(key, model)
            if (entries[id]?.accountId == candidate) {
                entries.remove(id)
            }
        }
    }

    /**
     * 清除（按 id / 模型过滤；两者皆 null = 全清）。返回清除条数。
     * 无论是否删到东西都把世代 +1（上游原样）。不做到期清理：过期但未被
     * lookup/get/list 触碰过的条目也会被数进清除结果。
     */
    fun clear(id: String?, model: String?): Int {
        synchronized(lock) {
            val before = entries.size
            val iterator = entries.entries.iterator()
            while (iterator.hasNext()) {
                val next = iterator.next()
                val idMatch = id == null || id == next.key
                val modelMatch = model == null || stickyAsciiEqualsIgnoreCase(next.value.model, model)
                if (idMatch && modelMatch) iterator.remove()
            }
            generation = generation + 1
            return before - entries.size
        }
    }

    companion object {
        /** 表容量上限（上游 10_000；满了驱逐 lastSeen 最旧的条目）。 */
        const val MAX_ENTRIES: Int = 10_000
    }
}

/** 按条目**记录的** TTL 清理全表（lookup/bind 用；上游 `now.saturating_sub(last_seen) <= ttl_ms`）。 */
private fun pruneByStoredTtl(entries: MutableMap<String, StickySessions.StickyEntry>, nowMs: Long) {
    val iterator = entries.entries.iterator()
    while (iterator.hasNext()) {
        val entry = iterator.next().value
        if (stickySaturatingSub(nowMs, entry.lastSeen) > entry.ttlMs) iterator.remove()
    }
}

/** 按生效 TTL = min(ttlFor(model), 记录 TTL) 且 > 0 清理（get/rebind/list 用；上游 retain 原样）。 */
private fun pruneByEffectiveTtl(
    entries: MutableMap<String, StickySessions.StickyEntry>,
    nowMs: Long,
    ttlFor: (String) -> Long,
) {
    val iterator = entries.entries.iterator()
    while (iterator.hasNext()) {
        val entry = iterator.next().value
        val ttl = minOf(ttlFor(entry.model), entry.ttlMs)
        if (ttl <= 0 || stickySaturatingSub(nowMs, entry.lastSeen) > ttl) iterator.remove()
    }
}

// ─── 会话键推导（源 route_state.rs conversation_key 系列）───────

/** 显式会话标识的长度上限（码点）：超限当「没有显式标识」回落内容哈希。 */
const val EXPLICIT_ID_MAX_CHARS: Int = 256

/** 内容哈希兜底的首条用户消息截断上限（UTF-8 字节数，不截半个字符）。 */
const val CONTENT_HASH_MAX_BYTES: Int = 4096

private const val AH_THREAD_ID = "ah-thread-id"
private val OPENCODE_HEADERS = listOf("x-opencode-session", "x-session-id", "x-session-affinity")
private val CODEX_SESSION_HEADERS = listOf("session_id", "session-id")

/**
 * 会话键：**显式标识优先**（带 `id:` 前缀，与内容哈希分命名空间），都没有才
 * 回落「模型 + 首条用户消息」的内容哈希（16 位十六进制）。两者皆无 = 空串，
 * 调用方按「不粘」处理。
 *
 * 显式标识提取链（顺序即优先级）：
 * 1. 头 `AH-Thread-Id`（⚠️ 不是 `AH-Trace-Id`：Trace 是「单条用户消息」级，
 *    拿它当会话键会让粘性逐轮断裂）；
 * 2. OpenCode 系头：`X-Opencode-Session` → `X-Session-Id` → `X-Session-Affinity`；
 * 3. body 的 `prompt_cache_key`（翻译网关这条路唯一能拿到的会话标识）；
 * 4. Claude Code 的 `metadata.user_id`（v2 JSON 与 legacy 两种形状）；
 * 5. Codex：头 `Session_id` / `Session-Id`，或 `X-Codex-Turn-Metadata` 里的 `session_id`。
 */
fun conversationKey(headers: Map<String, String>, body: JsonObject): String {
    val explicit = explicitConversationId(headers, body)
        ?.takeIf { it.codePointCount(0, it.length) <= EXPLICIT_ID_MAX_CHARS }
    if (explicit != null) return "id:$explicit"
    return contentConversationKey(body)
}

/** 显式会话标识的提取链（顺序即优先级）。不做长度闸（闸在 [conversationKey]）。 */
fun explicitConversationId(headers: Map<String, String>, body: JsonObject): String? {
    headerText(headers, AH_THREAD_ID)?.let { return it }
    for (name in OPENCODE_HEADERS) {
        headerText(headers, name)?.let { return it }
    }
    body.str("prompt_cache_key")?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    (body.obj("metadata")?.str("user_id"))
        ?.let(::parseClaudeCodeUserId)
        ?.let { return it }
    for (name in CODEX_SESSION_HEADERS) {
        headerText(headers, name)?.let { return it }
    }
    headerText(headers, "x-codex-turn-metadata")?.let { metadata ->
        val payload = runCatching { GatewayJson.parseToJsonElement(metadata) }.getOrNull() as? JsonObject
        payload?.str("session_id")?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    }
    return null
}

/** 会话键来源标签（面板展示用；源 route_state::conversation_source）。 */
fun conversationSource(headers: Map<String, String>, body: JsonObject): String {
    val explicit = explicitConversationId(headers, body)
    if (explicit == null || explicit.codePointCount(0, explicit.length) > EXPLICIT_ID_MAX_CHARS) {
        return "content-hash"
    }
    if (headerText(headers, AH_THREAD_ID) != null) return "AH-Thread-Id"
    if (headerText(headers, "x-opencode-session") != null) return "X-Opencode-Session"
    if (headerText(headers, "x-session-id") != null) return "X-Session-Id"
    if (headerText(headers, "x-session-affinity") != null) return "X-Session-Affinity"
    if (body.str("prompt_cache_key")?.trim()?.isNotEmpty() == true) return "prompt_cache_key"
    if (body.obj("metadata")?.str("user_id")?.let(::parseClaudeCodeUserId) != null) return "Claude Code"
    if (explicitConversationId(headers, body) != null) return "Codex"
    return "content-hash"
}

/** 内容哈希兜底（上游原实现，逐字保留语义）：模型 + 首条用户消息（截断 4KB UTF-8）。 */
private fun contentConversationKey(body: JsonObject): String {
    val model = body.str("model") ?: ""
    val messages = body.arr("messages")
    val firstUser = messages?.firstOrNull { message ->
        (message as? JsonObject)?.str("role") == "user"
    } ?: return ""
    val content = (firstUser as? JsonObject)?.get("content") ?: JsonNull
    val material = if (content is JsonPrimitive && content.isString) {
        stickyTruncateUtf8Bytes(content.content, CONTENT_HASH_MAX_BYTES)
    } else {
        content.toString()
    }
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(model.toByteArray(Charsets.UTF_8))
    digest.update(0x1f.toByte())
    digest.update(material.toByteArray(Charsets.UTF_8))
    return stickyHexLower(digest.digest()).substring(0, 16)
}

/** Claude Code `metadata.user_id` → session_id（照抄 AxonHub 的 ParseUserID）。 */
private fun parseClaudeCodeUserId(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    if (trimmed.startsWith("{")) {
        val payload = runCatching { GatewayJson.parseToJsonElement(trimmed) }.getOrNull() as? JsonObject
            ?: return null
        val session = payload.str("session_id")?.trim() ?: return null
        return session.takeIf { it.isNotEmpty() }
    }
    if (!trimmed.startsWith("user_")) return null
    val rest = trimmed.removePrefix("user_")
    val marker = "_account__session_"
    val index = rest.indexOf(marker)
    if (index < 0) return null
    val device = rest.substring(0, index)
    val tail = rest.substring(index + marker.length)
    if (device.length == 64 && device.all(::stickyIsAsciiHexDigit) && isUuidShape(tail)) {
        return tail
    }
    return null
}

/** `8-4-4-4-12` 的十六进制 UUID 形态（不校验版本位 —— 正则原版也没校验）。 */
private fun isUuidShape(text: String): Boolean {
    val lengths = listOf(8, 4, 4, 4, 12)
    val parts = text.split("-")
    if (parts.size != lengths.size) return false
    return parts.zip(lengths).all { (part, len) ->
        part.length == len && part.all(::stickyIsAsciiHexDigit)
    }
}

/** 头值读取：缺失 / 含非可见 ASCII（0x20..0x7E）一律当「没有」，trim 后非空才用。 */
private fun headerText(headers: Map<String, String>, name: String): String? {
    val raw = headers.entries.firstOrNull { stickyAsciiEqualsIgnoreCase(it.key, name) }?.value ?: return null
    if (raw.any { it.code < 0x20 || it.code > 0x7E }) return null
    return raw.trim().takeIf { it.isNotEmpty() }
}

// ─── 候选排序 / 轮换让位（源 routing.rs plan_route 粘性置顶段）───

/** 粘性命中的候选在可用清单里的三档落点（源 plan_route 的 sticky_hit / sticky_demoted）。 */
enum class StickyOrderDecision {
    /** 没有粘性命中，或命中的候选不在可用清单里（冷却 / 禁用 / 已试过 / 范围外）→ 清单不动。 */
    NONE,

    /** 命中的候选本来就在第 1 位。 */
    ALREADY_FIRST,

    /** 命中的候选可用但不在队首，且粘滞优先级高于消耗顺序 → 提到最前。 */
    PINNED,

    /** 命中的候选可用但「消耗顺序优先」→ 不置顶，让位给队首。 */
    DEMOTED,
}

/** 粘性置顶后的可用候选清单与判定结果。 */
data class StickyArrangement(
    /** 置顶调整后的候选顺序（原顺序保持稳定：只移动命中那一项，不整体重排）。 */
    val ordered: List<String>,
    /** 粘性命中的候选是否真的参与了排序（它可用且未被排除）—— 源 `plan.sticky_hit`。 */
    val stickyHit: Boolean,
    val decision: StickyOrderDecision,
    /** 命中的候选在 [ordered] 里的位次（1 起）；未命中为 null。 */
    val hitPosition: Int?,
)

/**
 * 把粘性命中的可用候选排进清单（源 `plan_route` 置顶段；**必须在基础排序之后
 * 调用** —— 上游 2026-10-13 修正：置顶若放在按优先级重排之前会被冲回原位）。
 *
 * `baseOrder` 是按策略排好、且已过滤掉不可用候选（禁用 / 冷却 / 无凭证 /
 * 并发满 / 已试过）的候选 id 列表 —— 与上游一样，粘性只在「命中的候选可用」
 * 时生效；不可用的命中在候选收集阶段就该被排除，这里照常回落 [StickyOrderDecision.NONE]，
 * 调用方按清单第 1 位走正常选路，成功后重绑、失败后按候选匹配解绑。
 */
fun arrangeStickyCandidates(
    baseOrder: List<String>,
    stickyCandidateId: String?,
    stickyBeatsOrder: Boolean,
): StickyArrangement {
    if (stickyCandidateId.isNullOrEmpty()) {
        return StickyArrangement(baseOrder, stickyHit = false, decision = StickyOrderDecision.NONE, hitPosition = null)
    }
    val index = baseOrder.indexOf(stickyCandidateId)
    if (index < 0) {
        return StickyArrangement(baseOrder, stickyHit = false, decision = StickyOrderDecision.NONE, hitPosition = null)
    }
    if (index == 0) {
        return StickyArrangement(baseOrder, stickyHit = true, decision = StickyOrderDecision.ALREADY_FIRST, hitPosition = 1)
    }
    if (stickyBeatsOrder) {
        val ordered = baseOrder.toMutableList().apply { add(0, removeAt(index)) }
        return StickyArrangement(ordered, stickyHit = true, decision = StickyOrderDecision.PINNED, hitPosition = 1)
    }
    return StickyArrangement(
        baseOrder,
        stickyHit = false,
        decision = StickyOrderDecision.DEMOTED,
        hitPosition = index + 1,
    )
}

/** 轮换让位判定（源 rotate.rs「粘性命中不等于这次真的用它」的取舍）。 */
data class StickyRotationDecision(
    /** 排计划**前**是否推进轮换游标（无命中时照常轮转）。 */
    val advanceBeforePlan: Boolean,
    /**
     * 排完计划后是否补推进游标并重排：粘性命中了但命中项没排到第 1 位
     * （不可用 / 被垫底 / 退避 / 熔断推后 / 消耗顺序优先让位）→ 这次请求用不上
     * 它，照常消耗一格环位重排，避免「同一会话的所有请求都从队列第 1 位重来」。
     */
    val advanceAfterPlan: Boolean,
    /** 命中项是否真的排到了队首（源 `sticky_first`）。 */
    val stickyFirst: Boolean,
)

/**
 * 粘性命中与轮换的互动：命中只在**真的排到第 1 位**时才抑制轮换；否则轮换照常
 * 推进、按摊开后的顺序走。`plannedFirstCandidateId` 取排完计划后的 `ordered.first()`
 * （含并发满 / 速率满等队尾条目之前的第一个可用位）。
 */
fun stickyRotationDecision(
    wantsRotation: Boolean,
    stickyLookupHit: String?,
    plannedFirstCandidateId: String?,
): StickyRotationDecision {
    if (!wantsRotation) {
        return StickyRotationDecision(advanceBeforePlan = false, advanceAfterPlan = false, stickyFirst = false)
    }
    if (stickyLookupHit == null) {
        return StickyRotationDecision(advanceBeforePlan = true, advanceAfterPlan = false, stickyFirst = false)
    }
    val stickyFirst = plannedFirstCandidateId == stickyLookupHit
    return StickyRotationDecision(
        advanceBeforePlan = false,
        advanceAfterPlan = !stickyFirst,
        stickyFirst = stickyFirst,
    )
}

// ─── 小工具（ASCII / UTF-8 / 哈希）──────────────────────────────

/** ASCII 大小写不敏感比较（Rust `eq_ignore_ascii_case`：非 ASCII 字符不参与折叠）。 */
internal fun stickyAsciiEqualsIgnoreCase(left: String, right: String): Boolean {
    if (left.length != right.length) return false
    for (index in left.indices) {
        val a = left[index]
        val b = right[index]
        if (a == b) continue
        val la = if (a in 'A'..'Z') a.code + 32 else a.code
        val lb = if (b in 'A'..'Z') b.code + 32 else b.code
        if (la != lb) return false
    }
    return true
}

/** ASCII 小写（Rust `to_ascii_lowercase`：只折叠 A-Z）。 */
internal fun stickyAsciiLower(text: String): String = buildString(text.length) {
    for (c in text) {
        append(if (c in 'A'..'Z') (c.code + 32).toChar() else c)
    }
}

/** 按 UTF-8 字节数截断且不切半个字符（源 content_conversation_key 的 char_indices 截断）。 */
internal fun stickyTruncateUtf8Bytes(text: String, maxBytes: Int): String {
    var bytes = 0
    var index = 0
    while (index < text.length) {
        if (bytes >= maxBytes) break
        val codePoint = text.codePointAt(index)
        bytes += stickyUtf8ByteLength(codePoint)
        index += Character.charCount(codePoint)
    }
    return text.substring(0, index)
}

internal fun stickyUtf8ByteLength(codePoint: Int): Int = when {
    codePoint < 0x80 -> 1
    codePoint < 0x800 -> 2
    codePoint < 0x10000 -> 3
    else -> 4
}

internal fun stickyHexLower(bytes: ByteArray): String = buildString(bytes.size * 2) {
    val digits = "0123456789abcdef"
    for (b in bytes) {
        val value = b.toInt() and 0xFF
        append(digits[value shr 4])
        append(digits[value and 0x0F])
    }
}

/** `i64::saturating_sub`（溢出饱和到边界）。 */
internal fun stickySaturatingSub(a: Long, b: Long): Long {
    val result = a - b
    if (((a xor b) and (a xor result)) < 0) {
        return if (a < 0) Long.MIN_VALUE else Long.MAX_VALUE
    }
    return result
}

/** u64 饱和 +1（hits 计数不回绕）。 */
internal fun stickySaturatingInc(value: Long): Long = if (value == Long.MAX_VALUE) value else value + 1
