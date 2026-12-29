package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 原生（上游服务端执行）工具声明的保真携带与按家降级。
 *
 * 移植自上游 v3.7.6 `core/protocol/native_tool.rs`（300 行，13,817 B），行为逐条对齐：
 *
 * - **carry**：入站不再丢弃原生声明，而是逐字保留整个声明对象，只在工具对象上多挂一枚
 *   [FIELD_NATIVE_TOOL] 来源标记（值 = 来源协议字面量）。Responses 的字符串简写
 *   （`"web_search"`）先归一成 `{"type":"web_search"}` 再标记；非对象、非字符串原样返回。
 * - **restore**：目标协议与来源一致时，剥掉对象上全部 `_wb_` 前缀的内部暂存字段，其余逐字恢复。
 * - **downgrade**：内置家闸门。剔除**全部**原生声明（[isNative]：带标记、字符串简写、或
 *   `type` 存在且不是 `function`），只保留 `type:"function"` 的函数工具（嵌套与扁平两种写法）；
 *   有原生声明时，连带撤掉指向它们的 `tool_choice`。
 * - **stripCrossProtocol**：自定义家 chat 透传出口。只剔「带标记且来源协议 ≠ 目标协议」
 *   （来源比较是 ASCII 大小写不敏感）的声明；无标记的 chat 方言原生工具一律透传。
 * - **tool_choice**：点名匹配按 [nameOf]（`name` 优先，缺失退回 `type`，字符串简写取自身）；
 *   原生工具表达（非字符串且 `type` 不是 `function`/`auto`/`none`/`required`）本身就要撤掉。
 * - **留痕**：[Downgrade.describe] 生成「丢了什么、为什么」的日志文案；标签走 [toolKindLabel]
 *   （上游在 `tool_plan.rs` 的同名函数，为保证本模块自包含在此内联一份）。
 *
 * 本模块是纯请求侧变换：上游 `native_tool.rs` 不包含响应、SSE、schema 重写逻辑。
 * 不读写网络 / Android API，不修改入参（JSON 树不可变，改写返回新对象）。
 */
object NativeTools {

    /** 来源协议的暂存字段（工具对象上，值 = 来源协议字面量）。 */
    const val FIELD_NATIVE_TOOL: String = "_wb_native_tool"

    /** 来源协议：chat 入口（客户端直接声明的 chat 方言原生工具，不挂标记）。 */
    const val ORIGIN_CHAT: String = "chat"

    /** 来源协议：Responses（`web_search` / `tool_search` / `file_search` 等宿主工具）。 */
    const val ORIGIN_RESPONSES: String = "responses"

    /** 来源协议：Anthropic（`web_search_20250305` 等服务端工具）。 */
    const val ORIGIN_ANTHROPIC: String = "anthropic"

    /** 来源协议：Gemini（`googleSearch` / `urlContext` / `codeExecution` 等服务端工具）。 */
    const val ORIGIN_GEMINI: String = "gemini"

    /** 内部暂存字段前缀：`restore` 按前缀剥离，与上游 `protocol::mod::INTERNAL_FIELD_PREFIX` 一致。 */
    private const val INTERNAL_FIELD_PREFIX: String = "_wb_"

    /** chat 形态 `tool_choice` 的模式词（不是点名）。 */
    private val MODE_WORDS: Set<String> = setOf("auto", "none", "required")

    /** 非原生语义的 `tool_choice.type`（chat 自己的模式词与函数工具表达）。 */
    private val NON_NATIVE_CHOICE_TYPES: Set<String> = setOf("function", "auto", "none", "required")

    /**
     * 一次降级的明细（供调用方留痕，见 [describe]）。
     *
     * @property tools 被剔除的声明（原样，用于取名字与打印标签）
     * @property choice 被一并撤掉的 `tool_choice` 及原因（没有就是 null）
     */
    data class Downgrade(
        val tools: List<JsonElement>,
        val choice: String? = null,
    ) {
        /**
         * 留痕文案。`provider` 传非 null 时补上 `provider=` 尾巴（内置家闸门用；协议翻译器在
         * 纯函数里调用，拿不到 provider id）；`reason` 是这一处剔除的场合说明。
         *
         * 与上游 `Downgrade::describe` 逐字一致：
         * - 工具非空 → `⚠️ 剔除原生（服务端执行）工具声明 N 条：label1, label2`，有 reason 再补
         *   `（reason）`；
         * - choice 非空 → 文本为空时 `⚠️ 撤掉 tool_choice（choice）`，否则 `；连带撤掉 tool_choice（choice）`；
         * - provider 非 null → `；provider=xxx`。
         */
        fun describe(provider: String? = null, reason: String? = null): String {
            val text = StringBuilder()
            if (tools.isNotEmpty()) {
                text.append("⚠️ 剔除原生（服务端执行）工具声明 ")
                    .append(tools.size)
                    .append(" 条：")
                    .append(tools.joinToString(", ") { toolKindLabel(it) })
                if (reason != null) {
                    text.append("（").append(reason).append("）")
                }
            }
            if (choice != null) {
                if (text.isEmpty()) {
                    text.append("⚠️ 撤掉 tool_choice（").append(choice).append("）")
                } else {
                    text.append("；连带撤掉 tool_choice（").append(choice).append("）")
                }
            }
            if (provider != null) {
                text.append("；provider=").append(provider)
            }
            return text.toString()
        }
    }

    /**
     * [downgrade] / [stripCrossProtocol] 的改写结果：改写后的请求体 + 降级明细。
     * 无改动时这两个函数返回 null（调用方可直接复用原对象）。
     */
    data class StripResult(
        val body: JsonElement,
        val downgrade: Downgrade,
    )

    // ───────────────────────── 携带 / 还原 ─────────────────────────

    /**
     * 把一条原生声明收进内部形态：**逐字保留**原声明，只多挂来源标记。
     *
     * Responses 允许字符串简写（`tools: ["web_search"]` 等价于 `{"type":"web_search"}`）：
     * 字符串挂不了字段，先归一成对象形态再标记。已经是对象时原样复制并覆盖标记；其余类型
     * （数字 / 布尔 / null / 数组）原样返回。
     */
    fun carry(tool: JsonElement, origin: String): JsonElement {
        val base: JsonObject = when {
            tool is JsonPrimitive && tool.isString -> {
                val out = LinkedHashMap<String, JsonElement>(2)
                out["type"] = JsonPrimitive(tool.content)
                out[FIELD_NATIVE_TOOL] = JsonPrimitive(origin)
                return JsonObject(out)
            }
            tool is JsonObject -> tool
            else -> return tool
        }
        if (base[FIELD_NATIVE_TOOL] == JsonPrimitive(origin) && origin.isNotEmpty()) {
            // 标记已一致：无需重建（内容不可变，结果等价）
            return base
        }
        val out = LinkedHashMap<String, JsonElement>(base.size + 1)
        out.putAll(base)
        out[FIELD_NATIVE_TOOL] = JsonPrimitive(origin)
        return JsonObject(out)
    }

    /**
     * 来源协议（不是携带过来的声明则 null）。
     *
     * 只认对象上的非空字符串标记；`origin.trim()` 只用于判空，返回值保持原样（与上游一致）。
     */
    fun originOf(tool: JsonElement): String? {
        val obj = tool as? JsonObject ?: return null
        val marker = obj[FIELD_NATIVE_TOOL] as? JsonPrimitive ?: return null
        if (!marker.isString) return null
        val origin = marker.content
        return if (origin.trim().isEmpty()) null else origin
    }

    /**
     * 是否原生声明：**带标记**的，或 `type` 存在且不是 `function` 的。
     *
     * 第二条覆盖没挂标记的来路：chat 入口的请求体原样透传，客户端的 chat 方言原生工具
     * （智谱那套）不会经过 [carry]。字符串简写只可能是宿主工具名（函数工具必须给参数表）。
     */
    fun isNative(tool: JsonElement): Boolean {
        if (originOf(tool) != null) return true
        if (tool is JsonPrimitive && tool.isString) return true
        val kind = stringField(tool, "type")
        return kind.isNotEmpty() && !asciiEqualsIgnoreCase(kind, "function")
    }

    /**
     * Anthropic 口径的原生声明判定：`type:"custom"` 是**客户端自定义函数工具**的显式写法
     * （新 spec），不是服务端工具；服务端工具的 `type` 是 `web_search_20250305` 这类带版本日
     * 的形态（见上游 `protocol::anthropic` 的入口转换）。只看 `type` 字段，**不看**来源标记。
     */
    fun isNativeAnthropic(tool: JsonElement): Boolean {
        val kind = stringField(tool, "type")
        return kind.isNotEmpty() &&
            !asciiEqualsIgnoreCase(kind, "function") &&
            !asciiEqualsIgnoreCase(kind, "custom")
    }

    /**
     * 还原成「发给同协议上游」的形态：去掉工具对象上全部 `_wb_` 前缀的内部暂存字段，
     * 其余逐字保留。只在目标协议与 [originOf] 一致时调用 —— 跨协议没有可靠的翻译口径。
     *
     * 与上游 `restore` → `strip_on_object` 一致：只处理顶层对象，不递归嵌套字段；非对象原样返回。
     */
    fun restore(tool: JsonElement): JsonElement {
        val obj = tool as? JsonObject ?: return tool
        if (obj.keys.none { it.startsWith(INTERNAL_FIELD_PREFIX) }) return tool
        val out = LinkedHashMap<String, JsonElement>(obj.size)
        for ((key, value) in obj) {
            if (!key.startsWith(INTERNAL_FIELD_PREFIX)) out[key] = value
        }
        return JsonObject(out)
    }

    // ───────────────────────── 命名 / tool_choice ─────────────────────────

    /**
     * 声明指代的工具名（`name` 优先，非空即用、不 trim；没有 name 的宿主工具退回 `type`；
     * 字符串简写取自身并 trim）。`tool_choice` 的点名匹配用它。
     */
    fun nameOf(tool: JsonElement): String {
        val name = stringField(tool, "name")
        if (name.isNotEmpty()) return name
        return if (tool is JsonPrimitive && tool.isString) tool.content.trim() else stringField(tool, "type")
    }

    /**
     * 一条 chat 形态 `tool_choice` 指向的工具名（`auto` / `none` / `required` 这类模式词
     * 不算点名）。字符串取 trim 后的结果；对象先看 `function.name`（RFC 6901 指针
     * `/function/name`，非空判定用 trim、返回值不 trim），再看顶层 `name`（不 trim）。
     */
    fun choiceTarget(choice: JsonElement): String? {
        if (choice is JsonPrimitive && choice.isString) {
            val text = choice.content.trim()
            if (text.isEmpty() || lowercaseAscii(text) in MODE_WORDS) return null
            return text
        }
        val function = (choice as? JsonObject)?.get("function") as? JsonObject
        val nested = function?.get("name")?.let { stringValue(it) } ?: ""
        if (nested.trim().isNotEmpty()) return nested
        val flat = stringField(choice, "name")
        return if (flat.isEmpty()) null else flat
    }

    /**
     * `tool_choice` 是否是原生工具的表达（chat 侧没有「强制调用宿主工具」的语义）。
     *
     * 字符串一律不算；其余类型取 `type`（非字符串按 JS `String(value)` 语义转文本）做 ASCII
     * 小写，非空且不是 `function` / `auto` / `none` / `required` 即为原生表达。注意不做 trim：
     * `" function"` 会被当作原生表达（与上游一致）。
     */
    fun isNativeChoice(choice: JsonElement): Boolean {
        if (choice is JsonPrimitive && choice.isString) return false
        val kind = lowercaseAscii(stringField(choice, "type"))
        return kind.isNotEmpty() && kind !in NON_NATIVE_CHOICE_TYPES
    }

    /**
     * `tool_choice` 是否与本次剔除的声明冲突：是则返回一句原因，否则 null。
     *
     * 两种冲突：它本身指向原生工具（`type` 原样入文案）；或它点名的工具正在被剔除
     * （点名与 [nameOf] 精确匹配，不 trim、不忽略大小写）。
     */
    fun choiceConflict(choice: JsonElement, dropped: List<JsonElement>): String? {
        if (isNativeChoice(choice)) {
            val kind = stringField(choice, "type")
            return "它本身指向原生工具（type=$kind）"
        }
        val name = choiceTarget(choice) ?: return null
        return if (dropped.any { nameOf(it) == name }) {
            "它点名的「$name」是本次被剔除的原生工具"
        } else {
            null
        }
    }

    // ───────────────────────── 闸门 / 剥离 ─────────────────────────

    /**
     * 内置家闸门：剔除**全部**原生声明（内置家只承载 `type:"function"` 的函数工具）。
     *
     * 判据是 [isNative] —— 函数工具（嵌套与扁平两种写法）一律保留。没有可剔的（绝大多数
     * 请求）返回 null；有则连带处理指向它们的 `tool_choice`。
     */
    fun downgrade(body: JsonElement): StripResult? = stripWith(body) { isNative(it) }

    /**
     * 自定义家 chat 出口：只剔「来源协议 ≠ 目标协议」的**带标记**声明。
     *
     * 无标记的声明一律不碰 —— 那是 chat 入口原样带上来的 chat 方言原生工具，自定义家的契约
     * 就是透传（上游认不认由用户自己的配置决定）。来源与目标比较是 ASCII 大小写不敏感。
     */
    fun stripCrossProtocol(body: JsonElement, target: String): StripResult? =
        stripWith(body) { tool ->
            val origin = originOf(tool)
            origin != null && !asciiEqualsIgnoreCase(origin, target)
        }

    /** 剔除与 `tool_choice` 撤回的共同实现（两个口径只差 `shouldDrop` 判据）。 */
    private fun stripWith(body: JsonElement, shouldDrop: (JsonElement) -> Boolean): StripResult? {
        var next: JsonElement = body
        val dropped = ArrayList<JsonElement>()

        val tools = (body as? JsonObject)?.get("tools") as? JsonArray
        if (tools != null) {
            val kept = ArrayList<JsonElement>(tools.size)
            for (tool in tools) {
                if (shouldDrop(tool)) dropped.add(tool) else kept.add(tool)
            }
            if (dropped.isNotEmpty()) {
                val obj = next as? JsonObject
                if (obj != null) {
                    val out = LinkedHashMap<String, JsonElement>(obj.size)
                    for ((key, value) in obj) {
                        if (key == "tools") {
                            if (kept.isNotEmpty()) out[key] = JsonArray(kept)
                        } else {
                            out[key] = value
                        }
                    }
                    next = JsonObject(out)
                }
            }
        }

        var choice: String? = null
        val nextObj = next as? JsonObject
        val current = nextObj?.get("tool_choice")
        if (current != null) {
            val reason = choiceConflict(current, dropped)
            if (reason != null) {
                val out = LinkedHashMap<String, JsonElement>(nextObj.size)
                for ((key, value) in nextObj) {
                    if (key != "tool_choice") out[key] = value
                }
                next = JsonObject(out)
                choice = reason
            }
        }

        if (dropped.isEmpty() && choice == null) return null
        return StripResult(next, Downgrade(dropped.toList(), choice))
    }

    // ───────────────────────── 日志标签 ─────────────────────────

    /**
     * 工具声明在日志里的可读标签（`function:bash` / `web_search` / …）。
     *
     * 上游实现在 `core/protocol/tool_plan.rs::tool_kind_label`；本模块的 [Downgrade.describe]
     * 需要它，为保证 `NativeTools.kt` 自包含在此内联一份（逐条对齐）：
     * - 字符串简写：trim 后自身，空串 → `未命名工具`；
     * - 名字取顶层 `name`，空则取 `function.name`；
     * - 名字为空：`type` 非空 → `type`；否则把非 `_wb_` 前缀的对象键按字典序用 `+` 连接
     *   （上游 serde_json 未开 `preserve_order`，Map 是 BTreeMap，键天然有序），没有键 → `未命名工具`；
     * - 名字非空：`type` 为空或等于 `function`（忽略大小写）→ 名字；否则 `{type}:{name}`。
     */
    fun toolKindLabel(tool: JsonElement): String {
        if (tool is JsonPrimitive && tool.isString) {
            val text = tool.content.trim()
            return if (text.isEmpty()) "未命名工具" else text
        }
        val kind = stringField(tool, "type")
        val flat = stringField(tool, "name")
        val name = if (flat.isNotEmpty()) {
            flat
        } else {
            val function = (tool as? JsonObject)?.get("function")
            if (function != null) stringField(function, "name") else ""
        }
        if (name.isNotEmpty()) {
            return if (kind.isEmpty() || asciiEqualsIgnoreCase(kind, "function")) name else "$kind:$name"
        }
        if (kind.isNotEmpty()) return kind
        val obj = tool as? JsonObject ?: return "未命名工具"
        val keys = obj.keys.filter { !it.startsWith(INTERNAL_FIELD_PREFIX) }.sortedWith(CODE_POINT_ORDER)
        return if (keys.isEmpty()) "未命名工具" else keys.joinToString("+")
    }

    // ───────────────────────── 与上游 protocol::mod 对齐的 JSON 取值 ─────────────────────────

    /** 上游 `protocol::string_value`：JS 的 `String(value)`；null → 空串，对象/数组 → 紧凑 JSON。 */
    private fun stringValue(element: JsonElement): String = when {
        element is JsonNull -> ""
        element is JsonPrimitive -> element.content
        else -> element.toString()
    }

    /** 上游 `protocol::string_field`：取对象成员再 [stringValue]（缺失 / 非对象 → 空串）。 */
    private fun stringField(element: JsonElement, key: String): String =
        (element as? JsonObject)?.get(key)?.let { stringValue(it) } ?: ""

    /** Rust `str::to_ascii_lowercase`：仅 A–Z 折叠，非 ASCII 字符原样保留。 */
    private fun lowercaseAscii(text: String): String {
        var changed = false
        val chars = CharArray(text.length)
        for (index in text.indices) {
            val c = text[index]
            val lower = if (c in 'A'..'Z') (c.code + 32).toChar() else c
            if (lower != c) changed = true
            chars[index] = lower
        }
        return if (changed) String(chars) else text
    }

    /** Rust `str::eq_ignore_ascii_case`：只对 ASCII 字母做大小写无关比较。 */
    private fun asciiEqualsIgnoreCase(left: String, right: String): Boolean {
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
     * 按 Unicode 码点排序（等价于 Rust `String` 的 UTF-8 字节序），用于对象键名标签拼接，
     * 对齐上游 serde_json BTreeMap 的迭代顺序。
     */
    private val CODE_POINT_ORDER: Comparator<String> =
        Comparator { left, right -> compareCodePoints(left, right) }

    private fun compareCodePoints(left: String, right: String): Int {
        var i = 0
        var j = 0
        while (i < left.length && j < right.length) {
            val a = left.codePointAt(i)
            val b = right.codePointAt(j)
            if (a != b) return a.compareTo(b)
            i += if (a >= 0x10000) 2 else 1
            j += if (b >= 0x10000) 2 else 1
        }
        return (left.length - i).compareTo(right.length - j)
    }
}
