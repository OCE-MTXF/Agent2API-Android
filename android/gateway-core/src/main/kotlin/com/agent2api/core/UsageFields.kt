package com.agent2api.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * usage 对象里的 token 读数提取与规范化（对齐桌面 `core/protocol/usage.rs` v3.7.6）。
 *
 * 覆盖：
 * - Chat 别名表：prompt / completion / total（`prompt_tokens` / `input_tokens` / camelCase）；
 * - 缓存：嵌套 `prompt_tokens_details` / `input_tokens_details` + 顶层 `cache_*` 别名，
 *   含 Anthropic `cache_creation_input_tokens`、`cache_creation.ephemeral_*` 细分与 1h TTL；
 * - reasoning：`completion_tokens_details.reasoning_tokens` / `output_tokens_details…` /
 *   顶层 `reasoning_tokens` / `reasoningTokens` / Gemini `thoughtsTokenCount`；
 * - 插件延期读数 `magpie_deferred` 与 `magpie_cache_unknown` 标记；
 * - Gemini `usageMetadata` 双向换算（[fromGemini] / [TokenUsage.gemini]）；
 * - 跨帧合并（[TokenUsage.absorb]）与规范字段回写（[TokenUsage.writeChat] / [normalizeChat] / [mergeChat]），
 *   以及 Anthropic / Responses 的 usage 序列化形态。
 *
 * 口径（与上游一致）：
 * - 别名按「第一个正数」挑：上游可能同时给出嵌套与顶层两份，嵌套那份可能是恒 0 的占位
 *   （`{"prompt_tokens_details":{"cached_tokens":0},"cache_read_input_tokens":4800}`）；
 * - 数字字符串也认（实测 `cached_tokens: "7"`），浮点截断为整数，负数按「没报」处理；
 * - 跨帧合并：显式上报的 0 覆盖旧值，本帧没带的字段沿用旧值（[TokenUsage.absorb]）；
 * - 写入缓存不计入命中率，只作单独一列存储。
 *
 * 依赖约束：本文件只依赖 kotlinx.serialization.json，不依赖 provider-api / coroutines，
 * 以便 gateway-core 内任意编码器与 provider 模块直接复用。
 */
object UsageFields {

    // ── 别名表（逐字对齐 usage.rs 的常量；新增别名只追加在末尾，不改变既有优先级） ──

    private val PROMPT_KEYS = listOf("prompt_tokens", "input_tokens", "promptTokens", "inputTokens")
    private val COMPLETION_KEYS = listOf("completion_tokens", "output_tokens", "completionTokens", "outputTokens")
    private val TOTAL_KEYS = listOf("total_tokens", "totalTokens")

    private val CACHE_CONTAINERS = listOf("prompt_tokens_details", "input_tokens_details")

    private val CACHE_READ_KEYS = listOf(
        "cached_tokens",
        "cached_input_tokens",
        "cache_read_tokens",
        "cache_read_input_tokens",
        "cacheReadTokens",
        "cacheReadInputTokens",
        "cachedInputTokens",
        "prompt_cache_hit_tokens",
        "prompt_tokens_details.cached_tokens",
    )

    private val CACHE_CREATION_KEYS = listOf(
        "cache_creation_input_tokens",
        "cache_creation_tokens",
        "cache_write_tokens",
        "cached_creation_tokens",
        "cache_write_input_tokens",
        "cacheCreationInputTokens",
        "cacheCreationTokens",
        "cacheWriteTokens",
        "cacheWriteInputTokens",
    )

    private val REASONING_DETAIL_CONTAINERS = listOf("completion_tokens_details", "output_tokens_details")

    private const val DEFERRED_CONTAINER = "magpie_deferred"
    private const val CACHE_UNKNOWN_KEY = "magpie_cache_unknown"

    // ── 既有轻量 API（签名与语义保持不变，供现有调用点继续使用） ──

    /**
     * 缓存读取（命中）tokens；没有读数返回 0。
     * 嵌套 `prompt_tokens_details` / `input_tokens_details` 优先，再顶层别名，取第一个正数。
     * 详见 [fromChat] 的 `cacheRead`。
     */
    fun cacheRead(usage: JsonObject): Int = countToInt(cacheCount(usage, CACHE_READ_KEYS))

    /**
     * 缓存写入 tokens；没有读数返回 0。
     * 除顶层别名外，还兜底 Anthropic 风格的 `cache_creation.ephemeral_*` 细分（上游 `cache_creation` 口径）。
     */
    fun cacheCreation(usage: JsonObject): Int =
        countToInt(preferredCount(listOf(cacheCount(usage, CACHE_CREATION_KEYS), creationBreakdown(usage))))

    // ── 新增轻量读取（Int 便利版；需要完整读数请用 [fromChat]） ──

    /** 缓存写入中 1h TTL 部分的 tokens；没有读数返回 0（对齐 `creation_1h_count`）。 */
    fun cacheCreation1h(usage: JsonObject): Int = countToInt(creation1hCount(usage))

    /** reasoning tokens；没有读数返回 0（五路兜底见 [fromChat] 的 `reasoning`）。 */
    fun reasoningTokens(usage: JsonObject): Int = countToInt(fromChat(usage)?.reasoning)

    // ── 读数解析 ──

    /**
     * 单个 token 读数解析（对齐 `token_count`）：
     * 整数 / 浮点（截断）/ 数字字符串（trim 后）→ 非负 Long；负数、非数值、null → null。
     *
     * 注意：Java 的 `toDoubleOrNull` 认 `1d` / `0x1p3` 这类后缀，这里先按 Rust f64 语法白名单过滤，
     * 保证口径与上游一致。
     */
    fun tokenCount(value: JsonElement?): Long? {
        val primitive = value as? JsonPrimitive ?: return null
        if (primitive is JsonNull) return null
        return parseCount(primitive.content)
    }

    // ── 协议 ↔ TokenUsage ──

    /**
     * Chat usage → TokenUsage；usage 不是对象返回 null（对齐 `TokenUsage::from_chat`）。
     * 空对象返回全 null 的读数，不算失败。
     */
    fun fromChat(usage: JsonElement?): TokenUsage? {
        val obj = usage as? JsonObject ?: return null
        return TokenUsage(
            prompt = firstCount(obj, PROMPT_KEYS),
            completion = firstCount(obj, COMPLETION_KEYS),
            total = firstCount(obj, TOTAL_KEYS),
            cacheRead = cacheCount(obj, CACHE_READ_KEYS),
            cacheCreation = preferredCount(listOf(cacheCount(obj, CACHE_CREATION_KEYS), creationBreakdown(obj))),
            cacheCreation1h = creation1hCount(obj),
            reasoning = preferredCount(
                REASONING_DETAIL_CONTAINERS.map { container ->
                    (obj[container] as? JsonObject)?.let { tokenCount(it["reasoning_tokens"]) }
                } + listOf(
                    tokenCount(obj["reasoning_tokens"]),
                    tokenCount(obj["reasoningTokens"]),
                    tokenCount(obj["thoughtsTokenCount"]),
                )
            ),
            deferredPrompt = deferredCount(obj, "prompt_tokens"),
            deferredCompletion = deferredCount(obj, "completion_tokens"),
            deferredCacheRead = deferredCount(obj, "cached_tokens"),
            deferredCacheWrite = deferredCount(obj, "cache_write_tokens"),
            cacheUnknown = isTrueFlag(obj[CACHE_UNKNOWN_KEY]),
        )
    }

    /**
     * Gemini `usageMetadata` → TokenUsage（对齐 `TokenUsage::from_gemini`）。
     * `candidatesTokenCount` 缺失（或为 0）且 `totalTokenCount` 为正时，用 total − prompt − thoughts 反推
     * candidates，再与 thoughts 相加得到 completion。
     */
    fun fromGemini(usage: JsonElement?): TokenUsage? {
        val obj = usage as? JsonObject ?: return null
        val prompt = firstCount(obj, listOf("promptTokenCount", "prompt_token_count"))
        val rawCandidates = firstCount(obj, listOf("candidatesTokenCount", "candidates_token_count"))
        val thoughts = firstCount(obj, listOf("thoughtsTokenCount", "thoughts_token_count"))
        val total = firstCount(obj, listOf("totalTokenCount", "total_token_count"))
        val cacheRead = firstCount(obj, listOf("cachedContentTokenCount", "cached_content_token_count"))
        val candidates = when {
            rawCandidates != null && rawCandidates > 0 -> rawCandidates
            total != null && total > 0 -> {
                val derived = satSub(satSub(total, prompt ?: 0L), thoughts ?: 0L).coerceAtLeast(0L)
                if (derived > 0) derived else rawCandidates
            }
            else -> rawCandidates
        }
        val completion = when {
            candidates != null && thoughts != null -> satAdd(candidates, thoughts)
            candidates != null -> candidates
            else -> thoughts
        }
        return TokenUsage(
            prompt = prompt,
            completion = completion,
            total = total,
            cacheRead = cacheRead,
            reasoning = thoughts,
        )
    }

    // ── 规范化 / 跨帧合并 ──

    /**
     * Chat usage 规范化：只补齐已知读数、保留其它字段；返回更新后的 usage 与是否改动。
     * usage 不是对象时返回 null（对齐 `normalize_chat` 的 `bool` + `Option` 语义）。
     */
    fun normalizeChat(usage: JsonObject): WriteResult? = fromChat(usage)?.writeChat(usage)

    /**
     * 跨帧 usage 合并（对齐 `merge_chat`）：以上游本帧为底、吸收累计读数后写回规范字段；
     * update 不是对象时原样返回 current。显式上报的 0 覆盖旧值，旧别名正数只在规范字段缺失时才继承。
     */
    fun mergeChat(current: JsonObject?, update: JsonElement?): JsonObject? {
        val updateObj = update as? JsonObject ?: return current
        val next = fromChat(updateObj) ?: return current
        val tokens = (current?.let { fromChat(it) } ?: TokenUsage()).absorb(next)
        return tokens.writeChat(updateObj).usage
    }

    /**
     * 把累计读数写成规范 chat usage 对象（对齐 `native.rs` 的 `write_chat(&mut json!({}))`）：
     * 上游聚合完 Gemini/Chat 读数后，用规范 JSON 回写遥测。
     */
    fun toChatUsage(tokens: TokenUsage): JsonObject = tokens.writeChat(JsonObject(emptyMap())).usage

    /** [TokenUsage.writeChat] 的返回值：更新后的 usage 对象 + 是否真的有改动。 */
    data class WriteResult(val usage: JsonObject, val changed: Boolean)

    /**
     * 各协议共用的 token 读数（对齐 `usage.rs` 的 `TokenUsage`；上游 `Option<i64>` → Kotlin `Long?`）。
     *
     * null = 本帧/本对象没报；0 是合法上报值（例如缓存未命中就是 0）。
     * 该类型不依赖 provider-api（`ProviderChunk.Usage` 仍是 Int 五字段），供 gateway-core 内部及后续
     * 适配层逐步迁移使用。
     */
    data class TokenUsage(
        val prompt: Long? = null,
        val completion: Long? = null,
        val total: Long? = null,
        val cacheRead: Long? = null,
        val cacheCreation: Long? = null,
        val cacheCreation1h: Long? = null,
        val reasoning: Long? = null,
        val deferredPrompt: Long? = null,
        val deferredCompletion: Long? = null,
        val deferredCacheRead: Long? = null,
        val deferredCacheWrite: Long? = null,
        val cacheUnknown: Boolean = false,
    ) {

        /**
         * 跨帧吸收（对齐 `absorb`）：
         * - 任一字段：下一帧已上报（含显式 0）就覆盖旧值，没报则沿用旧值；
         * - total 是整组字段：下一帧只要出现 prompt / completion / total 任一，total 就换成下一帧的
         *   （可能为 null，由 [totalTokens] 兜底计算）；
         * - cacheUnknown 取或。
         */
        fun absorb(next: TokenUsage): TokenUsage = TokenUsage(
            prompt = next.prompt ?: prompt,
            completion = next.completion ?: completion,
            total = if (next.prompt != null || next.completion != null || next.total != null) next.total else total,
            cacheRead = next.cacheRead ?: cacheRead,
            cacheCreation = next.cacheCreation ?: cacheCreation,
            cacheCreation1h = next.cacheCreation1h ?: cacheCreation1h,
            reasoning = next.reasoning ?: reasoning,
            deferredPrompt = next.deferredPrompt ?: deferredPrompt,
            deferredCompletion = next.deferredCompletion ?: deferredCompletion,
            deferredCacheRead = next.deferredCacheRead ?: deferredCacheRead,
            deferredCacheWrite = next.deferredCacheWrite ?: deferredCacheWrite,
            cacheUnknown = cacheUnknown || next.cacheUnknown,
        )

        /** total 与 prompt + completion 取大，并防溢出（对齐 `total_tokens`）。 */
        fun totalTokens(): Long = (total ?: 0L).coerceAtLeast(satAdd(prompt ?: 0L, completion ?: 0L))

        /**
         * 只补齐已知读数，保留上游的其他字段；不把未上报的缓存伪造成命中（对齐 `write_chat`）。
         * 值已相同视为未改动；`magpie_cache_unknown` 只写 true、绝不写 false。
         */
        fun writeChat(usage: JsonObject): WriteResult {
            var changed = false
            var obj = usage
            withCount(obj, "prompt_tokens", prompt)?.let { obj = it; changed = true }
            withCount(obj, "completion_tokens", completion)?.let { obj = it; changed = true }
            if (total != null || prompt != null || completion != null) {
                withCount(obj, "total_tokens", totalTokens())?.let { obj = it; changed = true }
            }
            withDetail(obj, "prompt_tokens_details", "cached_tokens", cacheRead)?.let { obj = it; changed = true }
            withCount(obj, "cache_creation_input_tokens", cacheCreation)?.let { obj = it; changed = true }
            withDetail(obj, "completion_tokens_details", "reasoning_tokens", reasoning)?.let { obj = it; changed = true }
            withDetail(obj, DEFERRED_CONTAINER, "prompt_tokens", deferredPrompt)?.let { obj = it; changed = true }
            withDetail(obj, DEFERRED_CONTAINER, "completion_tokens", deferredCompletion)?.let { obj = it; changed = true }
            withDetail(obj, DEFERRED_CONTAINER, "cached_tokens", deferredCacheRead)?.let { obj = it; changed = true }
            withDetail(obj, DEFERRED_CONTAINER, "cache_write_tokens", deferredCacheWrite)?.let { obj = it; changed = true }
            if (cacheUnknown && !isTrueFlag(obj[CACHE_UNKNOWN_KEY])) {
                obj = JsonObject(LinkedHashMap(obj).apply { put(CACHE_UNKNOWN_KEY, JsonPrimitive(true)) })
                changed = true
            }
            return WriteResult(obj, changed)
        }

        /**
         * Anthropic `usage` 形态：`input_tokens` 不含缓存读写（对齐 `anthropic`）。
         * prompt 是含缓存的总输入，需减去 cache_read 与 cache_creation，结果下限 0。
         */
        fun anthropic(): JsonObject = buildJsonObject {
            val cacheReadValue = cacheRead ?: 0L
            val cacheCreationValue = cacheCreation ?: 0L
            put("input_tokens", satSub(satSub(prompt ?: 0L, cacheReadValue), cacheCreationValue).coerceAtLeast(0L))
            put("output_tokens", completion ?: 0L)
            put("cache_read_input_tokens", cacheReadValue)
            put("cache_creation_input_tokens", cacheCreationValue)
        }

        /**
         * Gemini `usageMetadata` 形态（对齐 `gemini`）：
         * candidates 会把 reasoning 从 completion 中拆出（仅当 reasoning>0 且 completion≥reasoning）；
         * 0 缓存 / 0 思考不输出对应字段。
         */
        fun gemini(): JsonObject = buildJsonObject {
            val reasoningValue = reasoning
            val completionValue = completion ?: 0L
            val candidates = if (reasoningValue != null && reasoningValue > 0 && completionValue >= reasoningValue) {
                completionValue - reasoningValue
            } else {
                completionValue
            }
            put("promptTokenCount", prompt ?: 0L)
            put("candidatesTokenCount", candidates)
            put("totalTokenCount", totalTokens())
            cacheRead?.takeIf { it > 0 }?.let { put("cachedContentTokenCount", it) }
            reasoningValue?.takeIf { it > 0 }?.let { put("thoughtsTokenCount", it) }
        }

        /** Responses `usage` 形态（对齐 `responses`）：input/output_details 仅在读数存在时输出。 */
        fun responses(): JsonObject {
            var usage = buildJsonObject {
                put("input_tokens", prompt ?: 0L)
                put("output_tokens", completion ?: 0L)
                put("total_tokens", totalTokens())
            }
            withDetail(usage, "input_tokens_details", "cached_tokens", cacheRead)?.let { usage = it }
            withDetail(usage, "output_tokens_details", "reasoning_tokens", reasoning)?.let { usage = it }
            withCount(usage, "cache_creation_input_tokens", cacheCreation)?.let { usage = it }
            return usage
        }
    }

    // ── 内部工具 ──

    /** Long → Int：超界饱和到 Int.MAX_VALUE（上游是 i64，不丢正数）。 */
    private fun countToInt(count: Long?): Int = (count ?: 0L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

    /**
     * 上游 `preferred_count`：第一个正数胜出；没有正数时只要出现过 0 就返回 0，否则 null
     * （区分「报了 0」与「没报」）。
     */
    private fun preferredCount(values: List<Long?>): Long? {
        var zero = false
        for (value in values) {
            if (value == null) continue
            if (value > 0) return value
            zero = true
        }
        return if (zero) 0L else null
    }

    private fun firstCount(obj: JsonObject, keys: List<String>): Long? =
        preferredCount(keys.map { tokenCount(obj[it]) })

    /** 嵌套容器优先、顶层别名兜底（对齐 `cache_count`）。 */
    private fun cacheCount(obj: JsonObject, keys: List<String>): Long? =
        preferredCount(
            CACHE_CONTAINERS.map { container -> (obj[container] as? JsonObject)?.let { firstCount(it, keys) } }
                + firstCount(obj, keys)
        )

    /**
     * Anthropic `cache_creation = {ephemeral_5m_input_tokens, ephemeral_1h_input_tokens}` 细分求和；
     * 两者都没报返回 null（对齐 `creation_breakdown`）。
     */
    private fun creationBreakdown(obj: JsonObject): Long? {
        val details = obj["cache_creation"] as? JsonObject ?: return null
        val shortTtl = tokenCount(details["ephemeral_5m_input_tokens"])
        val longTtl = tokenCount(details["ephemeral_1h_input_tokens"])
        if (shortTtl == null && longTtl == null) return null
        return satAdd(shortTtl ?: 0L, longTtl ?: 0L)
    }

    /**
     * 1h TTL 缓存写入：细分 `ephemeral_1h_input_tokens` 优先，其次顶层 `cache_creation_1h_tokens`，
     * 再 `cacheCreation1hTokens`（后两者是 or_else 链：前者报了 0 就不会看后者，对齐 `creation_1h_count`）。
     */
    private fun creation1hCount(obj: JsonObject): Long? {
        val direct = tokenCount(obj["cache_creation_1h_tokens"])
            ?: tokenCount(obj["cacheCreation1hTokens"])
        val detail = (obj["cache_creation"] as? JsonObject)?.let { tokenCount(it["ephemeral_1h_input_tokens"]) }
        return preferredCount(listOf(detail, direct))
    }

    /** 读取 `magpie_deferred.<key>`（上游 `usage.pointer("/magpie_deferred/<key>")`）。 */
    private fun deferredCount(obj: JsonObject, key: String): Long? {
        val deferred = obj[DEFERRED_CONTAINER] as? JsonObject ?: return null
        return tokenCount(deferred[key])
    }
}

// ── 文件内私有工具（嵌套 TokenUsage 也要用，故放文件级 private） ──

/** 饱和加法（对齐 Rust `saturating_add`）。 */
private fun satAdd(a: Long, b: Long): Long = when {
    b > 0 && a > Long.MAX_VALUE - b -> Long.MAX_VALUE
    b < 0 && a < Long.MIN_VALUE - b -> Long.MIN_VALUE
    else -> a + b
}

/** 饱和减法（对齐 Rust `saturating_sub`）。 */
private fun satSub(a: Long, b: Long): Long = when {
    b < 0 && a > Long.MAX_VALUE + b -> Long.MAX_VALUE
    b > 0 && a < Long.MIN_VALUE + b -> Long.MIN_VALUE
    else -> a - b
}

/** Rust f64 十进制语法白名单（Full match for `Regex.matches`；排除 Java 的 `1d` / `0x1p3` / `NaN`）。 */
private val COUNT_NUMBER = Regex("""[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?""")

/**
 * token 读数解析（对齐 `token_count`）：
 * 先按 i64 解析（不接受小数/指数/前后空白之外的杂质），再按 f64 解析并截断；
 * 负数、非有限值、非数值一律 null。超大数为饱和（与 Rust `as i64` 一致）。
 */
private fun parseCount(raw: String): Long? {
    val text = raw.trim()
    text.toLongOrNull()?.let { return it.takeIf { value -> value >= 0 } }
    if (!COUNT_NUMBER.matches(text)) return null
    val value = text.toDoubleOrNull() ?: return null
    return if (value.isFinite() && value >= 0.0) value.toLong() else null
}

/** 不可变 JSON 对象上替换/新增一个数字字段；值已相同返回 null（对齐 `set_count`）。 */
private fun withCount(usage: JsonObject, key: String, count: Long?): JsonObject? {
    if (count == null) return null
    val value = JsonPrimitive(count)
    if (usage[key] == value) return null
    return JsonObject(LinkedHashMap(usage).apply { put(key, value) })
}

/** 不可变 JSON 对象上的 `container.key` 数字字段；容器缺失/非对象先补 `{}`（对齐 `set_detail`）。 */
private fun withDetail(usage: JsonObject, container: String, key: String, count: Long?): JsonObject? {
    if (count == null) return null
    val details = usage[container] as? JsonObject ?: JsonObject(emptyMap())
    val updatedDetails = withCount(details, key, count) ?: return null
    return JsonObject(LinkedHashMap(usage).apply { put(container, updatedDetails) })
}

/** 读取 JSON 布尔 true：字符串 `"true"` 不算（对齐 `Value::as_bool == Some(true)`）。 */
private fun isTrueFlag(element: JsonElement?): Boolean {
    val primitive = element as? JsonPrimitive ?: return false
    return !primitive.isString && primitive.content == "true"
}
