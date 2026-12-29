package com.agent2api.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * 思考档位 / 思考开关的纯规则（1:1 移植上游 v3.7.6 `model_rules/reasoning.rs` 的纯函数）。
 *
 * 覆盖范围：
 * - 通用档位表、档位归一（`normalize`）、关闭档判据（`is_thinking_off`）与正向档位序号
 *   （`effort_rank`）；
 * - 请求级思考控制清理（`clear_reasoning_controls`，供适配器确认支持绑定前清理翻译副本）；
 * - 请求日志展示用的下游档位读取（`read_client_level`，不参与转发决策）；
 * - 冲突的思考开关与思考档位归一（`normalize_conflicting_thinking_effort`，上游 PR #983，
 *   fixes issue #928）。
 *
 * 本文件不含「按提供商映射 / 注入档位」的策略：上游那部分由适配器
 * （`ProviderAdapter::reasoning_patch`）决定，Android 目前没有对应注入实现，
 * 因此转发前只需要冲突归一。上游 `core/upstream/payload.rs::normalize_uninjected_reasoning`
 * 只是「映射未注入时才执行冲突归一」的发送侧闸门，本身不含白名单 / 别名等纯规则；
 * 它的全部判定逻辑都在本文件覆盖的 `normalize_conflicting_thinking_effort` 里。
 *
 * 与 Rust 对齐的细节：
 * - 档位长度按 Unicode 码点（Rust `chars().count()`）而非 UTF-16 码元计数；
 * - trim 按 Unicode `White_Space`（含 NBSP 等，见 [trimRustWhitespace]）；
 * - `enable_thinking` 只认 JSON 布尔，不把字符串 `"true"` / 数字当开关；
 * - 档位/开关的忽略大小写只折叠 ASCII 字母（Rust `eq_ignore_ascii_case`），不作 Unicode 折叠；
 * - 不作白名单校验：表外自定义档位在 [normalize] 合法，但在 [effortRank] 返回 null。
 */
object ReasoningRules {

    /** 通用思考档位候选表（由弱到强，含关闭思考两档），与上游 `REASONING_LEVELS` 同序。 */
    val REASONING_LEVELS: List<String> = listOf("off", "none", "minimal", "low", "medium", "high", "xhigh", "max")

    /** 可翻译给上游的正向档位（由弱到强，不含 `off` / `none`）；[effortRank] 的下标基准。 */
    private val EFFORT_LEVELS: List<String> = listOf("minimal", "low", "medium", "high", "xhigh", "max")

    /** 上游 `REASONING_MAX_CHARS = 32`（按码点计数）。 */
    private const val REASONING_MAX_CHARS = 32

    /** 上游冲突归一的 reason 文案（思考开启）。 */
    const val REASON_THINKING_ENABLED_CONFLICT: String = "开启思考与关闭档位冲突，已移除冲突的思考档位"

    /** 上游冲突归一的 reason 文案（思考关闭）。 */
    const val REASON_THINKING_DISABLED_CONFLICT: String = "关闭思考与非关闭档位冲突，已移除冲突的思考档位"

    private val ROOT_REASONING_KEYS: List<String> = listOf(
        "reasoning_effort", "reasoningEffort", "effort", "reasoning", "thinking",
        "enable_thinking", "thinking_budget", "chat_mode",
    )

    private val EXTRA_BODY_REASONING_KEYS: List<String> = listOf(
        "reasoning_effort", "reasoningEffort", "reasoning", "thinking",
        "enable_thinking", "thinking_budget",
    )

    private val CLIENT_LEVEL_KEYS: List<String> = listOf(
        "reasoning_effort", "reasoningEffort", "effort", "reasoning", "thinking",
    )

    /**
     * 冲突归一的返回值，对应上游 `Option<(Value, &'static str)>` 的 `Some`：
     * [value] 是清理后的新请求体（输入对象不被修改），[reason] 是日志/展示用原因文案。
     */
    data class Normalized(val value: JsonObject, val reason: String)

    /**
     * 归一化一个思考档位：按 Unicode `White_Space` 去首尾空白；空串或超过 32 个 Unicode
     * 码点返回 null（= 不覆盖）。不校验白名单，保留自定义档位。
     *
     * 对应 `model_rules/reasoning.rs::normalize`。
     */
    fun normalize(value: String): String? {
        val trimmed = trimRustWhitespace(value)
        if (trimmed.isEmpty() || trimmed.codePointCount(0, trimmed.length) > REASONING_MAX_CHARS) return null
        return trimmed
    }

    /**
     * 是否通用表里的「关闭思考」两档（`off` / `none`），忽略大小写与首尾空白。
     * 对应 `model_rules/reasoning.rs::is_thinking_off`。
     */
    fun isThinkingOff(level: String): Boolean {
        val trimmed = trimRustWhitespace(level)
        return equalsAsciiIgnoreCase(trimmed, "off") || equalsAsciiIgnoreCase(trimmed, "none")
    }

    /**
     * 正向档位 → 序号（0 = `minimal` … 5 = `max`）。`off` / `none` / 表外值 / 空串返回 null
     * （= 该值不该被注入上游）。忽略大小写与首尾空白。
     *
     * 对应 `model_rules/reasoning.rs::effort_rank`。
     */
    fun effortRank(level: String): Int? {
        val trimmed = trimRustWhitespace(level)
        if (trimmed.isEmpty()) return null
        return EFFORT_LEVELS.indexOfFirst { equalsAsciiIgnoreCase(trimmed, it) }.takeIf { it >= 0 }
    }

    /**
     * 仅清理请求级思考控制，返回新对象；输入对象不被修改。消息里的思考内容、工具参数与
     * 输出格式必须保留（只处理请求顶层和 `output_config` / `extra_body` 的指定子键）。
     *
     * 对应 `model_rules/reasoning.rs::clear_reasoning_controls`；与 Rust 的差异仅是
     * Kotlin 的 [JsonObject] 不可变，故返回清理后的副本而不是原地修改。
     */
    fun clearReasoningControls(body: JsonObject): JsonObject {
        val next = LinkedHashMap(body)
        for (key in ROOT_REASONING_KEYS) next.remove(key)

        val outputConfig = next["output_config"] as? JsonObject
        if (outputConfig != null) {
            val cleaned = LinkedHashMap(outputConfig)
            cleaned.remove("effort")
            if (cleaned.isEmpty()) next.remove("output_config") else next["output_config"] = JsonObject(cleaned)
        }

        val extraBody = next["extra_body"] as? JsonObject
        if (extraBody != null) {
            val cleaned = LinkedHashMap(extraBody)
            for (key in EXTRA_BODY_REASONING_KEYS) cleaned.remove(key)
            if (cleaned.isEmpty()) next.remove("extra_body") else next["extra_body"] = JsonObject(cleaned)
        }
        return JsonObject(next)
    }

    /**
     * 从下游请求体读客户端显式指定的思考档位（仅用于请求日志展示，不参与转发决策）。
     *
     * 取值链并集：`reasoning_effort` → `reasoningEffort` → `effort` → `reasoning`
     * （字符串或对象的 `effort` 子键）→ `thinking`。遇到字符串值就立即用 [normalize]
     * 返回结果（即使为空/超长也不再回退到后续键）；遇到非字符串（布尔、null、数字、
     * 其它对象）跳过并继续；`reasoning` 对象里的 `effort` 归一失败时继续后续键。
     *
     * 对应 `model_rules/reasoning.rs::read_client_level`。
     */
    fun readClientLevel(body: JsonObject): String? {
        for (key in CLIENT_LEVEL_KEYS) {
            when (val raw = body[key]) {
                is JsonPrimitive -> if (raw.isString) return normalize(raw.content)
                is JsonObject -> if (key == "reasoning") {
                    val effort = raw["effort"]
                    if (effort is JsonPrimitive && effort.isString) {
                        val level = normalize(effort.content)
                        if (level != null) return level
                    }
                }
                else -> Unit
            }
        }
        return null
    }

    /**
     * 归一化客户端同时传入的冲突「思考开关 (`thinking.type` / `enable_thinking`)」与
     * 「思考档位 (`reasoning_effort` / `reasoningEffort` / `reasoning` / `reasoning.effort`)」。
     *
     * 开关优先级：`extra_body` 对象里的开关优先，其次顶层；同一对象内先 `thinking.type`
     * （仅字符串 `enabled` / `disabled`，忽略大小写与空白）再 `enable_thinking` 布尔。
     * 策略：以显式开关为准，移除顶层与 `extra_body` 中语义冲突的档位；不冲突的档位原样
     * 保留，清理后为空的 `reasoning` / `extra_body` 移除。输入对象不被修改。
     *
     * 返回 null 表示没有可用开关或不存在冲突（零拷贝，调用方直接复用原请求体）；
     * 否则返回清理后的新对象与 reason。
     *
     * 对应 `model_rules/reasoning.rs::normalize_conflicting_thinking_effort`（issue #928）。
     */
    fun normalizeConflictingThinkingEffort(body: JsonObject): Normalized? {
        val thinkingEnabled = readConflictSwitch(body) ?: return null
        val extra = body["extra_body"] as? JsonObject
        val hasConflict = scopeHasConflictingEffort(body, thinkingEnabled) ||
            (extra != null && scopeHasConflictingEffort(extra, thinkingEnabled))
        if (!hasConflict) return null

        val root = LinkedHashMap(body)
        cleanScopeConflictingEffort(root, thinkingEnabled)
        val nextExtra = root["extra_body"] as? JsonObject
        if (nextExtra != null) {
            val cleaned = LinkedHashMap(nextExtra)
            cleanScopeConflictingEffort(cleaned, thinkingEnabled)
            if (cleaned.isEmpty()) root.remove("extra_body") else root["extra_body"] = JsonObject(cleaned)
        }
        val reason = if (thinkingEnabled) {
            REASON_THINKING_ENABLED_CONFLICT
        } else {
            REASON_THINKING_DISABLED_CONFLICT
        }
        return Normalized(JsonObject(root), reason)
    }

    private fun parseThinkingSwitchObject(obj: JsonObject): Boolean? {
        val thinking = obj["thinking"] as? JsonObject
        val kind = (thinking?.get("type") as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (kind != null) {
            val trimmed = trimRustWhitespace(kind)
            if (equalsAsciiIgnoreCase(trimmed, "enabled")) return true
            if (equalsAsciiIgnoreCase(trimmed, "disabled")) return false
        }
        val enableThinking = (obj["enable_thinking"] as? JsonPrimitive)?.takeIf { !it.isString }
        return enableThinking?.booleanOrNull
    }

    private fun readConflictSwitch(root: JsonObject): Boolean? =
        (root["extra_body"] as? JsonObject)?.let(::parseThinkingSwitchObject)
            ?: parseThinkingSwitchObject(root)

    private fun isConflictingEffortStr(raw: JsonElement?, thinkingEnabled: Boolean): Boolean {
        val primitive = raw as? JsonPrimitive ?: return false
        if (!primitive.isString) return false
        val off = isThinkingOff(primitive.content)
        return (!thinkingEnabled && !off) || (thinkingEnabled && off)
    }

    private fun scopeHasConflictingEffort(scope: JsonObject, thinkingEnabled: Boolean): Boolean {
        if (listOf("reasoning_effort", "reasoningEffort").any { key ->
                scope.containsKey(key) && isConflictingEffortStr(scope[key], thinkingEnabled)
            }
        ) return true
        return when (val reasoning = scope["reasoning"]) {
            is JsonPrimitive -> reasoning.isString && isConflictingEffortStr(reasoning, thinkingEnabled)
            is JsonObject -> isConflictingEffortStr(reasoning["effort"], thinkingEnabled)
            else -> false
        }
    }

    private fun cleanScopeConflictingEffort(scope: MutableMap<String, JsonElement>, thinkingEnabled: Boolean) {
        for (key in listOf("reasoning_effort", "reasoningEffort")) {
            if (scope.containsKey(key) && isConflictingEffortStr(scope[key], thinkingEnabled)) scope.remove(key)
        }
        when (val reasoning = scope["reasoning"]) {
            is JsonPrimitive -> if (reasoning.isString && isConflictingEffortStr(reasoning, thinkingEnabled)) {
                scope.remove("reasoning")
            }
            is JsonObject -> {
                val cleaned = LinkedHashMap(reasoning)
                if (isConflictingEffortStr(cleaned["effort"], thinkingEnabled)) cleaned.remove("effort")
                if (cleaned.isEmpty()) scope.remove("reasoning") else scope["reasoning"] = JsonObject(cleaned)
            }
            else -> Unit
        }
    }

    /**
     * 对齐 Rust `str::eq_ignore_ascii_case`：只折叠 A–Z / a–z，非 ASCII 字符按原样比较。
     * Kotlin 的 `equals(ignoreCase = true)` 会做 Unicode 折叠（例如 `ı` 与 `i`、长 s `ſ` 与 `s`
     * 会被视为相同），与上游不等价；这里显式只折叠 ASCII。
     */
    private fun equalsAsciiIgnoreCase(value: String, lowercaseAscii: String): Boolean {
        if (value.length != lowercaseAscii.length) return false
        for (i in value.indices) {
            val ch = value[i]
            val folded = if (ch in 'A'..'Z') ch + ('a' - 'A') else ch
            if (folded != lowercaseAscii[i]) return false
        }
        return true
    }

    /** Rust `char::is_whitespace`（Unicode `White_Space` 属性）的显式集合。 */
    private fun isRustWhitespace(ch: Char): Boolean = when (ch) {
        '\u0009', '\u000A', '\u000B', '\u000C', '\u000D', '\u0020', '\u0085', '\u00A0', '\u1680' -> true
        in '\u2000'..'\u200A' -> true
        '\u2028', '\u2029', '\u202F', '\u205F', '\u3000' -> true
        else -> false
    }

    /**
     * 对齐 Rust `str::trim()`。注意 Kotlin/Java 的 `String.trim()` 不把 NBSP（U+00A0）、
     * U+2007、U+202F 当空白，却会剥掉 U+001C–U+001F；与 Unicode `White_Space` 不一致。
     */
    private fun trimRustWhitespace(value: String): String {
        var start = 0
        var end = value.length
        while (start < end && isRustWhitespace(value[start])) start++
        while (end > start && isRustWhitespace(value[end - 1])) end--
        return if (start == 0 && end == value.length) value else value.substring(start, end)
    }
}
