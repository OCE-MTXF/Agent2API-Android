package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * 供应商 ABI 纯规则层（v3.7.6 端口，无 I/O、无状态），补两处 Android 仍缺的网关能力：
 *
 * 1. 模型能力元数据覆盖（上游 `core/capability.rs:79-237`）：
 *    - 允许用户/插件覆盖 9 个键：`maxInputTokens`、`maxOutputTokens`、`supportsToolCall`、
 *      `supportsImages`、`supportsVideo`、`supportsReasoning`、`supportsImageGeneration`、
 *      `supportsImageEditing`、`reasoningLevels`（前两者亦接受 snake_case 别名）；
 *    - 值归一化（token 夹取到 [1, 1e8] 并截断为整数、布尔、推理档位列表上限 16 个 / 每项 ≤32 码点 /
 *      禁止空白与控制字符 / ASCII 大小写不敏感去重）；非法键值丢弃（稀疏）；
 *    - 覆盖写回：`supportsReasoning=false` 强制清空 `reasoningLevels` 与默认/固定档位；
 *      覆盖 `reasoningLevels` 时标记 `reasoningSource="user"` 并保持/移除 `reasoningDefaultLevel`；
 *    - `visionCompatibility` 图片通道决策（`codearts` 在非用户显式置位时隐藏 false 能力）；
 *    - 生效基础能力（6 键，缺省/非法 → null）与已覆盖键列表。
 * 2. 插件重试决定契约（上游 `core/providers/retry.rs` + `core/plugin_host/rpc.rs:1785-1820`）：
 *    - `retry.decision` 返回 `{"action":"default"}` / `{"action":"retry","delay_ms":N,"reason":"…"}` /
 *      `{"action":"stop","reason":"…"}`；无法解析 → Stop（固定文案，对齐 serde 回退）；
 *    - RPC 失败解析：501（旧插件未实现该控制方法）→ 回退旧 `retry_advice`（有则 Retry，无则 Default）；
 *      其他错误 → Stop（“提供商插件无法给出重试决定，停止本次请求：…”）。
 *
 * 未移植：上游 `plugin_host/strict.rs` 对旧 strict 插件的兼容垫片（Android 尚无 strict 插件概念）。
 * 接缝（不在本文件、需共享文件 owner 接线）：`/v1/models` 输出能力字段（ModelEndpoints/Models）、
 * `visionCompatibility` 请求路由消费 capability 覆盖、`WasmPluginHost` 注册并分发 `retry.decision`、
 * 请求循环在 `ProviderLoopBudget` 之后调用插件决定。详见 `reports/sub-provider-abi.md`。
 */
object ProviderAbiRules {

    // ---------------------------------------------------------------- 能力覆盖键（core/capability.rs:28-62）

    const val KEY_MAX_INPUT_TOKENS = "maxInputTokens"
    const val KEY_MAX_OUTPUT_TOKENS = "maxOutputTokens"
    const val KEY_SUPPORTS_TOOL_CALL = "supportsToolCall"
    const val KEY_SUPPORTS_IMAGES = "supportsImages"
    const val KEY_SUPPORTS_VIDEO = "supportsVideo"
    const val KEY_SUPPORTS_REASONING = "supportsReasoning"
    const val KEY_SUPPORTS_IMAGE_GENERATION = "supportsImageGeneration"
    const val KEY_SUPPORTS_IMAGE_EDITING = "supportsImageEditing"
    const val KEY_REASONING_LEVELS = "reasoningLevels"

    const val MAX_TOKEN_VALUE: Double = 100_000_000.0
    const val MAX_REASONING_LEVELS: Int = 16
    const val MAX_REASONING_LEVEL_CHARS: Int = 32

    private const val ALIAS_IMAGE_GENERATION = "supports_image_generation"
    private const val ALIAS_IMAGE_EDITING = "supports_image_editing"

    /** token 上限类整数字段（上游 `is_token_key`）。 */
    val TOKEN_KEYS: List<String> = listOf(KEY_MAX_INPUT_TOKENS, KEY_MAX_OUTPUT_TOKENS)

    /** 布尔能力字段（上游 `is_bool_key` 的规范键集合）。 */
    val BOOL_KEYS: List<String> = listOf(
        KEY_SUPPORTS_TOOL_CALL,
        KEY_SUPPORTS_IMAGES,
        KEY_SUPPORTS_VIDEO,
        KEY_SUPPORTS_REASONING,
        KEY_SUPPORTS_IMAGE_GENERATION,
        KEY_SUPPORTS_IMAGE_EDITING,
    )

    /** 生效基础能力键，顺序对齐上游 `KEYS`（`effective` 的输出顺序）。 */
    val BASE_KEYS: List<String> = listOf(
        KEY_MAX_INPUT_TOKENS,
        KEY_MAX_OUTPUT_TOKENS,
        KEY_SUPPORTS_TOOL_CALL,
        KEY_SUPPORTS_IMAGES,
        KEY_SUPPORTS_VIDEO,
        KEY_SUPPORTS_REASONING,
    )

    /** 允许覆盖的全部键（上游 `OVERRIDE_KEYS`，9 个），顺序即 `overriddenKeys` 的输出顺序。 */
    val OVERRIDE_KEYS: List<String> = BASE_KEYS + listOf(
        KEY_SUPPORTS_IMAGE_GENERATION,
        KEY_SUPPORTS_IMAGE_EDITING,
        KEY_REASONING_LEVELS,
    )

    fun isTokenKey(key: String): Boolean = key in TOKEN_KEYS

    /** 规范覆盖键：snake_case 别名折叠为驼峰；其余必须是 9 个覆盖键之一，否则 null。 */
    fun canonicalOverrideKey(key: String): String? = when (key) {
        ALIAS_IMAGE_GENERATION -> KEY_SUPPORTS_IMAGE_GENERATION
        ALIAS_IMAGE_EDITING -> KEY_SUPPORTS_IMAGE_EDITING
        else -> key.takeIf { it in OVERRIDE_KEYS }
    }

    fun isBoolKey(key: String): Boolean = (canonicalOverrideKey(key) ?: key) in BOOL_KEYS

    fun isReasoningLevelsKey(key: String): Boolean = key == KEY_REASONING_LEVELS

    fun isOverrideKey(key: String): Boolean = canonicalOverrideKey(key) != null

    // ---------------------------------------------------------------- 值归一化

    /**
     * 推理档位列表归一化（上游 `normalize_reasoning_levels`）。
     * 规则：JSON 数组、最多 16 项；每项必须是 JSON 字符串（`JsonPrimitive.isString`，数字/布尔/null 均不接受），
     * trim 后非空、码点数 ≤32、不含空白/控制字符；按 ASCII 大小写不敏感去重并保留原顺序与原大小写。空数组合法。
     */
    fun normalizeReasoningLevels(value: JsonElement?): List<String>? {
        val items = value as? JsonArray ?: return null
        if (items.size > MAX_REASONING_LEVELS) return null
        val out = ArrayList<String>(items.size)
        for (raw in items) {
            val primitive = raw as? JsonPrimitive ?: return null
            if (primitive is JsonNull || !primitive.isString) return null
            val text = primitive.content.trim()
            if (text.isEmpty()) return null
            if (text.codePointCount(0, text.length) > MAX_REASONING_LEVEL_CHARS) return null
            if (text.any { it.isWhitespace() || it.isISOControl() }) return null
            if (out.none { asciiEqualsIgnoreCase(it, text) }) out.add(text)
        }
        return out
    }

    /**
     * 按规范键归一化单个覆盖值（上游 `normalize_value`）；不合法返回 null（调用方丢弃该键）。
     * - token：JSON 数字、有限、1 ≤ v ≤ 1e8，截断为整数（`1.9 → 1`）；
     * - 布尔：仅 JSON 布尔（字符串 "true"/"false" 不接受）；
     * - `reasoningLevels`：见 [normalizeReasoningLevels]；
     * 入参键可带别名（内部先规范化为驼峰）。
     */
    fun normalizeValue(key: String, value: JsonElement?): JsonElement? {
        val canonical = canonicalOverrideKey(key) ?: return null
        // 档位列表是数组，必须先于「标量 primitive」判定处理
        if (isReasoningLevelsKey(canonical)) {
            return normalizeReasoningLevels(value)?.let { levels -> JsonArray(levels.map { JsonPrimitive(it) }) }
        }
        val primitive = value as? JsonPrimitive ?: return null
        if (primitive is JsonNull) return null
        return when {
            isTokenKey(canonical) -> {
                if (primitive.isString) return null
                val number = primitive.content.toDoubleOrNull() ?: return null
                if (!number.isFinite() || number < 1.0 || number > MAX_TOKEN_VALUE) null
                else JsonPrimitive(number.toLong())
            }
            isBoolKey(canonical) -> primitive.takeIf { !it.isString }?.booleanOrNull?.let { JsonPrimitive(it) }
            else -> null
        }
    }

    /**
     * 归一化整个覆盖对象（上游 `normalize_object`）：非对象/null → 空表；未知键、非法值全部静默丢弃；
     * 同一规范键出现多次时后者覆盖前者（迭代顺序为 JSON 文档顺序；上游 serde_json 默认按字典序，
     * 仅同时给出别名与驼峰键时结果可能不同，正常配置不会这样写）。
     */
    fun normalizeObject(value: JsonElement?): Map<String, JsonElement> {
        val obj = value as? JsonObject ?: return emptyMap()
        val out = LinkedHashMap<String, JsonElement>()
        for ((rawKey, rawValue) in obj) {
            val canonical = canonicalOverrideKey(rawKey) ?: continue
            val normalized = normalizeValue(canonical, rawValue) ?: continue
            out[canonical] = normalized
        }
        return out
    }

    // ---------------------------------------------------------------- 覆盖写回与派生视图

    /**
     * 把**已归一化**的覆盖表写回模型条目（上游 `apply_overrides`，`&mut Value` 的不可变版）。
     * 返回新对象，不改入参；overrides 为空或含未知键时原样/忽略未知键（上游假定入参来自 [normalizeObject]，
     * 这里防御性只应用 [OVERRIDE_KEYS] 内的键）。
     *
     * 派生语义：
     * - `supportsReasoning == false` → `reasoningLevels=[]`、`reasoningSource="user"`，
     *   移除 `modelsDevLevelsProvider`、`reasoningDefaultLevel`、`reasoningFixedLevel`；
     * - 否则若 `reasoningLevels` 存在 → `reasoningSource="user"`，移除 `modelsDevLevelsProvider`、
     *   `reasoningFixedLevel`；原 `reasoningDefaultLevel` 若仍在档位列表内（ASCII 不区分大小写）则保留，否则移除。
     */
    fun applyOverrides(item: JsonObject, overrides: Map<String, JsonElement>): JsonObject {
        val applicable = overrides.filterKeys { it in OVERRIDE_KEYS }
        if (applicable.isEmpty()) return item
        val out = LinkedHashMap<String, JsonElement>(item)
        out.putAll(applicable)

        if (applicable[KEY_SUPPORTS_REASONING].boolValue() == false) {
            out[KEY_REASONING_LEVELS] = JsonArray(emptyList())
            out["reasoningSource"] = JsonPrimitive("user")
            out.remove("modelsDevLevelsProvider")
            out.remove("reasoningDefaultLevel")
            out.remove("reasoningFixedLevel")
        } else {
            val levels = applicable[KEY_REASONING_LEVELS] as? JsonArray
            if (levels != null) {
                out["reasoningSource"] = JsonPrimitive("user")
                out.remove("modelsDevLevelsProvider")
                out.remove("reasoningFixedLevel")
                val default = out["reasoningDefaultLevel"].stringValue()
                val keepDefault = default != null && levels.any { level ->
                    val text = level.stringValue()
                    text != null && asciiEqualsIgnoreCase(text, default)
                }
                if (!keepDefault) out.remove("reasoningDefaultLevel")
            }
        }
        return JsonObject(out)
    }

    /** 便捷入口：直接接收插件/配置里的原始覆盖对象（先 [normalizeObject] 再 [applyOverrides]）。 */
    fun applyRawOverrides(item: JsonObject, rawOverrides: JsonElement?): JsonObject =
        applyOverrides(item, normalizeObject(rawOverrides))

    /**
     * 某供应商通道是否保留图片能力（上游 `images_for_channel`）。
     * 用户显式来源 = `capSources.supportsImages == "user"` 或 `capabilities.supportsImages` 为 JSON 布尔；
     * `codearts` 在非用户显式来源时，条目 `supportsImages == false` 视为“不支持该通道”→ null（隐藏）；
     * 其余情况返回条目上的 `supportsImages` 布尔值（缺失/非布尔 → null）。
     */
    fun imagesForChannel(provider: String, item: JsonObject): Boolean? {
        val capSources = item["capSources"] as? JsonObject
        val capabilities = item["capabilities"] as? JsonObject
        val user = capSources?.get("supportsImages").stringValue() == "user" ||
            capabilities?.get("supportsImages").boolValue() != null
        val value = item["supportsImages"].boolValue()
        if (provider == "codearts" && !user && value == false) return null
        return value
    }

    /** 生效基础能力（上游 `effective`）：固定输出 6 键，缺失/非法值 → JSON null。 */
    fun effective(item: JsonObject): JsonObject {
        val out = LinkedHashMap<String, JsonElement>(BASE_KEYS.size)
        for (key in BASE_KEYS) {
            out[key] = normalizeValue(key, item[key]) ?: JsonNull
        }
        return JsonObject(out)
    }

    /** 覆盖表中实际生效的键（上游 `overridden_keys`），按 [OVERRIDE_KEYS] 顺序。 */
    fun overriddenKeys(overrides: Map<String, JsonElement>): List<String> =
        OVERRIDE_KEYS.filter { overrides.containsKey(it) }

    // ---------------------------------------------------------------- 插件重试决定（retry.rs + rpc.rs:1785-1820）

    /** 插件控制方法名（上游 `RETRY_DECISION_METHOD`）。 */
    const val RETRY_DECISION_METHOD = "retry.decision"

    /** 插件返回的决定无法按 `RetryDecision` 反序列化时的固定 Stop 文案（rpc.rs 回退）。 */
    const val RETRY_DECISION_UNPARSEABLE = "提供商插件返回的重试决定无法解析，停止本次请求"

    /** 控制调用以非 501 错误失败时的 Stop 前缀（后接 `：<error.message>`）。 */
    const val RETRY_DECISION_UNAVAILABLE_PREFIX = "提供商插件无法给出重试决定，停止本次请求："

    /** 旧插件未实现 `retry.decision` 时控制调用返回的 HTTP 状态（rpc.rs:1797）。 */
    const val RETRY_DECISION_UNSUPPORTED_STATUS = 501

    /**
     * 插件 `retry.decision` 的返回（上游 `RetryDecision`，`#[serde(tag="action", rename_all="snake_case")]`）：
     * - `{"action":"default"}` → [Default]（未知附加字段忽略，对齐 serde 默认行为）；
     * - `{"action":"retry","delay_ms":u64,"reason":String}` → [Retry]；
     * - `{"action":"stop","reason":String}` → [Stop]；
     * 其他（非对象、未知 action、缺字段、delay_ms 非整数/负数/超过 Long.MAX）→ Stop(固定文案)。
     */
    sealed interface RetryDecision {
        object Default : RetryDecision
        data class Retry(val delayMs: Long, val reason: String) : RetryDecision
        data class Stop(val reason: String) : RetryDecision
    }

    fun parseRetryDecision(value: JsonElement?): RetryDecision {
        val obj = value as? JsonObject ?: return RetryDecision.Stop(RETRY_DECISION_UNPARSEABLE)
        return when (obj["action"].stringValue()) {
            "default" -> RetryDecision.Default
            "retry" -> {
                val delay = obj["delay_ms"].unsignedIntegerValue()
                val reason = obj["reason"].stringValue()
                if (delay != null && reason != null) RetryDecision.Retry(delay, reason)
                else RetryDecision.Stop(RETRY_DECISION_UNPARSEABLE)
            }
            "stop" -> {
                val reason = obj["reason"].stringValue()
                if (reason != null) RetryDecision.Stop(reason)
                else RetryDecision.Stop(RETRY_DECISION_UNPARSEABLE)
            }
            else -> RetryDecision.Stop(RETRY_DECISION_UNPARSEABLE)
        }
    }

    /**
     * 控制调用失败后的回退解析（`retry_decision_async` 的 `Err` 分支）：
     * - status == 501：旧 `retry_advice` 有值 → `Retry(advice.delayMs, advice.reason)`，否则 [RetryDecision.Default]；
     * - 其他 status：`Stop("提供商插件无法给出重试决定，停止本次请求：$message")`。
     */
    fun fallbackRetryDecision(status: Int, message: String, legacyAdvice: RetryAdvice? = null): RetryDecision =
        if (status == RETRY_DECISION_UNSUPPORTED_STATUS) {
            if (legacyAdvice != null) RetryDecision.Retry(legacyAdvice.delayMs, legacyAdvice.reason)
            else RetryDecision.Default
        } else {
            RetryDecision.Stop("$RETRY_DECISION_UNAVAILABLE_PREFIX$message")
        }

    // ---------------------------------------------------------------- 内部工具

    /** 仅 JSON 字符串（对齐 serde `Value::as_str`）；JSON null/数字/布尔 → null。 */
    private fun JsonElement?.stringValue(): String? {
        val primitive = this as? JsonPrimitive ?: return null
        return if (primitive is JsonNull || !primitive.isString) null else primitive.content
    }

    /** 仅 JSON 布尔（对齐 serde `Value::as_bool`）；字符串 "true"/"false" 不接受。 */
    private fun JsonElement?.boolValue(): Boolean? {
        val primitive = this as? JsonPrimitive ?: return null
        return if (primitive is JsonNull || primitive.isString) null else primitive.booleanOrNull
    }

    /** 仅 JSON 非负整数（对齐 serde u64 的接受面：1.5 / 1.0 / 1e2 / 负数 / 字符串均不接受）。 */
    private fun JsonElement?.unsignedIntegerValue(): Long? {
        val primitive = this as? JsonPrimitive ?: return null
        if (primitive is JsonNull || primitive.isString) return null
        val text = primitive.content
        if (text.isEmpty() || text.any { it !in '0'..'9' }) return null
        val value = text.toLongOrNull() ?: return null
        return value.takeIf { it >= 0L }
    }

    private fun asciiEqualsIgnoreCase(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        for (i in a.indices) {
            if (asciiLower(a[i]) != asciiLower(b[i])) return false
        }
        return true
    }

    private fun asciiLower(ch: Char): Char = if (ch in 'A'..'Z') ch + ('a' - 'A') else ch
}