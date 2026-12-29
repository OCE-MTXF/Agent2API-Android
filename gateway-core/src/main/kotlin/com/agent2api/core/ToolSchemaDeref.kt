package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 出站工具 JSON Schema 的本地 `$ref` / `$defs` / `definitions` 解引用。
 *
 * MCP / zod / Pydantic 等客户端生成的工具参数 schema 普遍使用本地引用
 * （如 `"$ref": "#/$defs/BatchJobArg"` 与根部 `$defs` / `definitions`）。
 * 部分严格上游不会解析本地引用，只要请求中任意一个工具含 `$ref`/`$defs`
 * 就会整单拒绝（如 WorkBuddy `400 / 11133`）。
 *
 * 移植自上游 v3.7.6 `core/protocol/tool_schema.rs`，规则逐条对齐：
 * - 零拷贝快路径：若 `tools` 中没有任何工具的 `parameters` 含 `$ref` / `$defs` /
 *   `definitions`，直接返回 `null`；
 * - 仅解析指向当前工具 `parameters` 根对象的本地 JSON Pointer
 *   （`#/$defs/...`、`#/definitions/...`）；
 * - 递归内联展开，保留同级覆盖字段（如 `description` / `default`）；
 * - 展开完成后移除不再被引用的 `$defs` / `definitions`；
 * - 检测循环引用时保留该 `$ref`（并保留其定义以维持 schema 合法）；
 * - 深度上限 [MAX_DEREF_DEPTH]（16）与展开节点预算 [MAX_EXPANDED_NODES]，
 *   防止深度嵌套或 DAG 爆炸；
 * - 其余字段原样保留。
 */
object ToolSchemaDeref {

    /** 本地 `$ref` 递归展开的最大深度上限。 */
    const val MAX_DEREF_DEPTH: Int = 16

    /** 单个工具 schema 展开过程中的节点预算上限，防止 DAG 引用指数膨胀。 */
    const val MAX_EXPANDED_NODES: Int = 32_768

    /**
     * 对 Chat 请求体中的 `tools` 做本地 `$ref` / `$defs` / `definitions` 解引用。
     *
     * 没有任何工具需要改写时返回 `null`（零拷贝快路径）。输入对象不会被修改。
     */
    fun derefToolsInBody(body: JsonObject): ToolSchemaDerefResult? {
        val tools = body["tools"] as? JsonArray ?: return null
        if (tools.none(::toolNeedsDeref)) return null

        var changed = 0
        val nextTools = tools.map { tool ->
            val next = derefTool(tool)
            if (next !== tool) changed += 1
            next
        }
        if (changed == 0) return null

        val nextBody = LinkedHashMap<String, JsonElement>(body.size)
        for ((key, value) in body) {
            nextBody[key] = if (key == "tools") JsonArray(nextTools) else value
        }
        return ToolSchemaDerefResult(JsonObject(nextBody), changed)
    }

    /**
     * 解引用单个工具的 `parameters` JSON Schema。
     * 输入不是对象、或未含本地引用/定义、无需改写时，原样返回（或逻辑等值克隆）。
     */
    fun derefJsonSchema(schema: JsonElement): JsonElement {
        val rootObj = schema as? JsonObject ?: return schema
        if (!containsRefOrDefs(schema)) return schema

        val ctx = DerefContext(schema)
        val out = LinkedHashMap<String, JsonElement>(rootObj.size)
        for ((key, value) in rootObj) {
            if (key == "\$defs" || key == "definitions") continue
            out[key] = ctx.resolve(value, 0)
        }

        // 若存在因循环引用或超出深度/预算而保留的本地 $ref，按传递闭包补全其依赖的
        // 定义，否则彻底移除 $defs / definitions。
        val expandedRefs = ctx.preservedRefs.toMutableSet()
        val queue = ArrayDeque<String>(ctx.preservedRefs)
        while (queue.isNotEmpty()) {
            val refPath = queue.removeLast()
            val (containerKey, name) = parseLocalDefKey(refPath) ?: continue
            val defVal = (rootObj[containerKey] as? JsonObject)?.get(name) ?: continue
            val nested = linkedSetOf<String>()
            collectLocalRefs(defVal, nested)
            for (nextRef in nested) {
                if (expandedRefs.add(nextRef)) queue.addLast(nextRef)
            }
        }
        for (containerKey in listOf("\$defs", "definitions")) {
            val neededNames = expandedRefs.mapNotNull { refPath ->
                val parsed = parseLocalDefKey(refPath) ?: return@mapNotNull null
                if (parsed.first == containerKey) parsed.second else null
            }.toSet()
            if (neededNames.isEmpty()) continue
            val defsMap = rootObj[containerKey] as? JsonObject ?: continue
            val kept = LinkedHashMap<String, JsonElement>()
            for ((name, defVal) in defsMap) {
                if (name in neededNames) kept[name] = defVal
            }
            if (kept.isNotEmpty()) out[containerKey] = JsonObject(kept)
        }
        return JsonObject(out)
    }

    private class DerefContext(private val root: JsonElement) {
        private var nodes: Int = 0
        private val visiting = mutableListOf<String>()
        val preservedRefs = linkedSetOf<String>()

        fun resolve(node: JsonElement, depth: Int): JsonElement {
            nodes = if (nodes == Int.MAX_VALUE) nodes else nodes + 1
            if (nodes > MAX_EXPANDED_NODES) {
                collectLocalRefs(node, preservedRefs)
                return node
            }
            return when (node) {
                is JsonArray -> JsonArray(node.map { resolve(it, depth) })
                is JsonObject -> resolveObject(node, depth)
                else -> node
            }
        }

        private fun resolveObject(map: JsonObject, depth: Int): JsonElement {
            val refPath = (map["\$ref"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (refPath != null && isLocalDefsRef(refPath)) {
                val cyclic = visiting.any { it == refPath }
                if (cyclic || depth >= MAX_DEREF_DEPTH || nodes > MAX_EXPANDED_NODES) {
                    preservedRefs.add(refPath)
                    return resolveObjectFields(map, depth)
                }
                val target = pointerGet(root, refPath.substring(1))
                if (target != null) {
                    visiting.add(refPath)
                    val resolved = resolve(target, depth + 1)
                    visiting.removeAt(visiting.size - 1)

                    // 保留同级覆盖字段（如 description / default / title）
                    if (resolved is JsonObject) {
                        val merged = LinkedHashMap<String, JsonElement>(resolved.size + map.size)
                        merged.putAll(resolved)
                        for ((key, value) in map) {
                            if (key == "\$ref" || key == "\$defs" || key == "definitions") continue
                            merged[key] = resolve(value, depth)
                        }
                        return JsonObject(merged)
                    }
                    return resolved
                }
                // 无法解析的本地引用原样保留
                preservedRefs.add(refPath)
            }
            return resolveObjectFields(map, depth)
        }

        private fun resolveObjectFields(map: JsonObject, depth: Int): JsonElement {
            val out = LinkedHashMap<String, JsonElement>(map.size)
            for ((key, value) in map) {
                out[key] = resolve(value, depth)
            }
            return JsonObject(out)
        }
    }

    private fun toolNeedsDeref(tool: JsonElement): Boolean =
        toolParameters(tool)?.let(::containsRefOrDefs) ?: false

    private fun toolParameters(tool: JsonElement): JsonElement? {
        val obj = tool as? JsonObject ?: return null
        val fnParams = (obj["function"] as? JsonObject)?.get("parameters")
        if (fnParams != null) return fnParams
        for (key in listOf("parameters", "input_schema", "schema")) {
            if (obj.containsKey(key)) return obj[key]
        }
        return null
    }

    private fun derefTool(tool: JsonElement): JsonElement {
        val obj = tool as? JsonObject ?: return tool
        val fnObj = obj["function"] as? JsonObject
        val target: JsonElement?
        val functionPath: Boolean
        val topKey: String?
        if (fnObj != null && fnObj.containsKey("parameters")) {
            target = fnObj["parameters"]
            functionPath = true
            topKey = null
        } else {
            val candidate = listOf("parameters", "input_schema", "schema").firstOrNull { obj.containsKey(it) }
            target = candidate?.let { obj[it] }
            functionPath = false
            topKey = candidate
        }
        if (target == null || !containsRefOrDefs(target)) return tool
        val next = derefJsonSchema(target)
        if (next == target) return tool

        return if (functionPath) {
            val nextFn = LinkedHashMap<String, JsonElement>(fnObj!!.size)
            for ((key, value) in fnObj) {
                nextFn[key] = if (key == "parameters") next else value
            }
            val nextTool = LinkedHashMap<String, JsonElement>(obj.size)
            for ((key, value) in obj) {
                nextTool[key] = if (key == "function") JsonObject(nextFn) else value
            }
            JsonObject(nextTool)
        } else {
            val nextTool = LinkedHashMap<String, JsonElement>(obj.size)
            for ((key, value) in obj) {
                nextTool[key] = if (key == topKey) next else value
            }
            JsonObject(nextTool)
        }
    }

    private fun containsRefOrDefs(value: JsonElement): Boolean = when (value) {
        is JsonObject -> {
            if (value.containsKey("\$defs") || value.containsKey("definitions")) {
                true
            } else {
                val refPath = (value["\$ref"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (refPath != null && isLocalDefsRef(refPath)) {
                    true
                } else {
                    value.values.any(::containsRefOrDefs)
                }
            }
        }

        is JsonArray -> value.any(::containsRefOrDefs)
        else -> false
    }

    private fun isLocalDefsRef(refPath: String): Boolean =
        refPath.startsWith("#/\$defs/") || refPath.startsWith("#/definitions/")

    private fun collectLocalRefs(value: JsonElement, out: MutableSet<String>) {
        when (value) {
            is JsonObject -> {
                val refPath = (value["\$ref"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (refPath != null && isLocalDefsRef(refPath)) out.add(refPath)
                for (item in value.values) collectLocalRefs(item, out)
            }

            is JsonArray -> for (item in value) collectLocalRefs(item, out)
            else -> Unit
        }
    }

    private fun parseLocalDefKey(refPath: String): Pair<String, String>? {
        for (containerKey in listOf("\$defs", "definitions")) {
            val prefix = "#/" + containerKey + "/"
            if (refPath.startsWith(prefix)) {
                val rest = refPath.substring(prefix.length)
                val first = rest.split('/').firstOrNull()
                if (!first.isNullOrEmpty()) {
                    return containerKey to unescapePointerToken(first)
                }
            }
        }
        return null
    }

    private fun unescapePointerToken(token: String): String =
        token.replace("~1", "/").replace("~0", "~")

    /** 等价于 serde_json `Value::pointer`（本地 JSON Pointer 查找）。 */
    private fun pointerGet(root: JsonElement, pointer: String): JsonElement? {
        if (pointer.isEmpty()) return root
        if (!pointer.startsWith("/")) return null
        var current: JsonElement = root
        for (rawToken in pointer.substring(1).split('/')) {
            val token = unescapePointerToken(rawToken)
            current = when (current) {
                is JsonObject -> current[token] ?: return null
                is JsonArray -> {
                    val index = token.toIntOrNull() ?: return null
                    if (index < 0 || index >= current.size) return null
                    current[index]
                }

                else -> return null
            }
        }
        return current
    }
}

/** [ToolSchemaDeref.derefToolsInBody] 的改写结果：新请求体与被改写的工具数量。 */
data class ToolSchemaDerefResult(
    val body: JsonObject,
    val changed: Int,
)
