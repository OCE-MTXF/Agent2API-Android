package com.agent2api.core

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.TreeMap
import java.util.TreeSet
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// ============================================================================
// Shared protocol helpers — ports of upstream `core/protocol/mod.rs` helpers.
// (`string_value`, `string_field`, `json_text`, `is_truthy`; kept internal to
// this file's package so FreeformTools.kt and future Responses ports share them.)
// ============================================================================

/** JS `String(value)` port of upstream `string_value`. */
internal fun jsonStringValue(value: JsonElement?): String {
    if (value == null || value is JsonNull) return ""
    if (value is JsonPrimitive && value.isString) return value.content
    return value.toString()
}

/** Upstream `string_field(value, key)`: missing/non-object member -> `""`. */
internal fun stringField(value: JsonElement?, key: String): String {
    val obj = value as? JsonObject ?: return ""
    val member = obj[key] ?: return ""
    return jsonStringValue(member)
}

/** Upstream `json_text`: String -> content, Null -> `""`, others -> compact JSON text. */
internal fun jsonText(value: JsonElement): String {
    if (value is JsonNull) return ""
    if (value is JsonPrimitive && value.isString) return value.content
    return value.toString()
}

/** Upstream `is_truthy` (JS truthiness). */
internal fun isTruthy(value: JsonElement?): Boolean {
    if (value == null || value is JsonNull) return false
    if (value is JsonPrimitive) {
        if (value.isString) return value.content.isNotEmpty()
        if (value.content == "true") return true
        if (value.content == "false") return false
        return (value.content.toDoubleOrNull() ?: 0.0) != 0.0
    }
    return true
}

internal fun asciiLowercase(text: String): String {
    val out = StringBuilder(text.length)
    for (ch in text) out.append(if (ch in 'A'..'Z') (ch.code + 32).toChar() else ch)
    return out.toString()
}

internal fun asciiEqualsIgnoreCase(a: String, b: String): Boolean {
    if (a.length != b.length) return false
    for (i in a.indices) {
        val x = a[i]
        val y = b[i]
        val lx = if (x in 'A'..'Z') (x.code + 32).toChar() else x
        val ly = if (y in 'A'..'Z') (y.code + 32).toChar() else y
        if (lx != ly) return false
    }
    return true
}

/** Rust `char::is_whitespace()` (Unicode White_Space). */
internal fun rustIsWhitespace(ch: Char): Boolean =
    Character.isWhitespace(ch) || Character.isSpaceChar(ch)

/** Rust `str::trim()`. */
internal fun rustTrim(text: String): String = text.trim(::rustIsWhitespace)

/** Unsigned byte-wise UTF-8 lexicographic compare (Rust `str::cmp`). */
internal fun compareUtf8Bytes(a: String, b: String): Int {
    val x = a.encodeToByteArray()
    val y = b.encodeToByteArray()
    val n = minOf(x.size, y.size)
    for (i in 0 until n) {
        val diff = (x[i].toInt() and 0xFF) - (y[i].toInt() and 0xFF)
        if (diff != 0) return diff
    }
    return x.size - y.size
}

/** Upstream `MAX_NAME_BYTES`. */
internal const val MAX_NAME_BYTES: Int = 64

// ============================================================================
// ToolName — port of upstream `tool_plan/names.rs::ToolName`
// ============================================================================

/**
 * Identity of a tool declaration: its optional namespace plus its declared name.
 * Natural ordering mirrors Rust's derived `Ord` (namespace, then name, UTF-8 bytes).
 */
data class ToolName(val namespace: String, val name: String) : Comparable<ToolName> {
    /** Upstream `ToolName::qualified`: `name` or `namespace__name`. */
    internal fun qualified(): String = if (namespace.isEmpty()) name else "${namespace}__$name"

    /** Upstream `ToolName::preferred`: qualified name when valid, else `hashed(0)`. */
    internal fun preferred(): String {
        val qualified = qualified()
        return if (validWireName(qualified)) qualified else hashed(0)
    }

    /**
     * Upstream `ToolName::hashed`: SHA-256 over big-endian u64 length-prefixed
     * namespace + name + attempt; first 8 digest bytes as lowercase hex, appended to a
     * sanitized 46-character prefix of the qualified name.
     */
    internal fun hashed(attempt: Long): String {
        val ns = namespace.encodeToByteArray()
        val nm = name.encodeToByteArray()
        val buf = ByteArrayOutputStream(ns.size + nm.size + 24)
        fun putU64(value: Long) {
            for (shift in 56 downTo 0 step 8) buf.write(((value ushr shift) and 0xFF).toInt())
        }
        putU64(ns.size.toLong())
        buf.write(ns, 0, ns.size)
        putU64(nm.size.toLong())
        buf.write(nm, 0, nm.size)
        putU64(attempt)
        val digest = MessageDigest.getInstance("SHA-256").digest(buf.toByteArray())
        val hash = StringBuilder(16)
        for (i in 0 until 8) {
            val byte = digest[i].toInt() and 0xFF
            hash.append(HEX[byte ushr 4]).append(HEX[byte and 0x0F])
        }
        val prefix = StringBuilder(MAX_NAME_BYTES - 18)
        for (ch in qualified()) {
            if (prefix.length >= MAX_NAME_BYTES - 18) break
            prefix.append(if (validWireChar(ch)) ch else '_')
        }
        return "${prefix}__$hash"
    }

    override fun compareTo(other: ToolName): Int {
        val byNamespace = compareUtf8Bytes(namespace, other.namespace)
        return if (byNamespace != 0) byNamespace else compareUtf8Bytes(name, other.name)
    }

    override fun toString(): String = qualified()
}

private const val HEX: String = "0123456789abcdef"

private fun validWireChar(ch: Char): Boolean {
    val code = ch.code
    return code in 0x30..0x39 || code in 0x41..0x5A || code in 0x61..0x7A || code == 0x5F || code == 0x2D
}

private fun validWireName(name: String): Boolean =
    name.isNotEmpty() && name.encodeToByteArray().size <= MAX_NAME_BYTES && name.all(::validWireChar)

// ============================================================================
// ToolNames — port of upstream `tool_plan/names.rs::ToolNames`
// ============================================================================

/**
 * Name allocator for one Responses request: maps declared tool identities to unique
 * Chat-compatible wire names (`namespace__name` when valid, otherwise a deterministic
 * hashed name), and resolves inbound calls (declared name, bare name alias, ambiguous
 * bare name) back to identities.
 */
internal class ToolNames private constructor(declared: Set<ToolName>) {
    val declared: Set<ToolName> = TreeSet(declared)
    private val forward = TreeMap<ToolName, String>()
    private val reverse = TreeMap<String, ToolName>()
    private val aliases = TreeMap<ToolName, ToolName?>()
    private val bareAliases = TreeMap<ToolName, ToolName?>()

    companion object {
        /** Upstream `ToolNames::new(declared, request)`. */
        fun create(declared: Set<ToolName>, request: JsonElement?): ToolNames {
            val names = ToolNames(declared)
            names.allocate(names.declared)
            for (identity in names.declared.toList()) names.addAliases(identity)
            val history = TreeSet<ToolName>()
            val input = (request as? JsonObject)?.get("input")
            if (input is JsonArray) {
                for (item in input) names.collectHistory(item, history)
            } else if (input is JsonObject) {
                names.collectHistory(input, history)
            }
            names.allocate(history)
            return names
        }
    }

    /** Upstream `wire_name`: allocated name, falling back to `preferred()`. */
    fun wireName(identity: ToolName): String = forward[identity] ?: identity.preferred()

    /**
     * Upstream `allocate`: two passes (plain identities first, then namespaced/derived),
     * each in identity order; a name that is already reserved or taken gets a hashed
     * attempt suffix (`attempt = 0, 1, 2, ...`).
     */
    fun allocate(identities: Set<ToolName>) {
        val sorted = TreeSet(identities)
        val reserved = TreeSet<String>()
        for (identity in sorted) reserved.add(identity.preferred())
        for (plain in listOf(true, false)) {
            for (identity in sorted) {
                val unchanged = identity.namespace.isEmpty() && validWireName(identity.name)
                if (unchanged != plain || forward.containsKey(identity)) continue
                var wire = identity.preferred()
                var attempt = 0L
                if (reverse.containsKey(wire)) {
                    while (true) {
                        wire = identity.hashed(attempt)
                        if (!reserved.contains(wire) && !reverse.containsKey(wire)) break
                        attempt += 1
                    }
                }
                reverse[wire] = identity
                forward[identity] = wire
            }
        }
    }

    /** Upstream `add_aliases`. */
    fun addAliases(identity: ToolName) {
        val wire = wireName(identity)
        addAlias(ToolName("", wire), identity)
        if (identity.namespace.isEmpty()) {
            addAlias(ToolName("functions", identity.name), identity)
            addAlias(ToolName("", "functions.${identity.name}"), identity)
            return
        }
        // A bare `name` declared by the client can refer to this namespaced tool; if two
        // namespaces share the name it becomes ambiguous (`None`).
        insertAlias(bareAliases, ToolName("", identity.name), identity)
        val qualified = identity.qualified()
        val flattened = "${identity.namespace}${identity.name}"
        val dotted = "${identity.namespace}.${identity.name}"
        for (alias in listOf(wire, qualified, flattened, dotted)) {
            addAlias(ToolName("", alias), identity)
            addAlias(ToolName(identity.namespace, alias), identity)
        }
    }

    private fun addAlias(alias: ToolName, identity: ToolName) {
        insertAlias(aliases, alias, identity)
    }

    private fun insertAlias(map: MutableMap<ToolName, ToolName?>, alias: ToolName, identity: ToolName) {
        if (map.containsKey(alias)) {
            if (map[alias] != identity) map[alias] = null
        } else {
            map[alias] = identity
        }
    }

    /** Upstream `alias`: `null` means "no entry"; an entry holding `null` means ambiguous. */
    private fun aliasTarget(identity: ToolName): ToolName? {
        if (aliases.containsKey(identity)) return aliases[identity]
        if (bareAliases.containsKey(identity)) return bareAliases[identity]
        return null
    }

    private fun hasAmbiguousAlias(identity: ToolName): Boolean {
        if (aliases.containsKey(identity)) return aliases[identity] == null
        if (bareAliases.containsKey(identity)) return bareAliases[identity] == null
        return false
    }

    /** Upstream `declared_identity`. */
    fun declaredIdentity(identity: ToolName): ToolName? {
        if (declared.contains(identity)) return identity
        return aliasTarget(identity)
    }

    private fun collectHistory(item: JsonElement, history: MutableSet<ToolName>) {
        val kind = asciiLowercase(stringField(item, "type"))
        if (kind != "function_call" && kind != "custom_tool_call") return
        val identity = fromCall(item)
        if (identity.name.isNotEmpty() && declaredIdentity(identity) == null) {
            history.add(identity)
        }
    }

    /** Upstream `call_name`: wire name for an inbound tool call item. */
    fun callName(item: JsonElement?): Result<String> {
        val identity = fromCall(item)
        if (identity.name.isEmpty()) return Result.success("")
        val resolved = declaredIdentity(identity)
        if (resolved != null) return Result.success(wireName(resolved))
        if (hasAmbiguousAlias(identity)) {
            return Result.failure(
                IllegalStateException(
                    "工具名称「${identity.name}」对应多个声明，请保留原始工具名和 namespace 字段",
                ),
            )
        }
        return Result.success(wireName(identity))
    }

    /** Upstream `restore`: flat Chat wire name -> original (namespace, name) fields. */
    fun restore(item: JsonElement?, wireName: String): JsonElement? {
        val identity = reverse[wireName] ?: return item
        val itemObj = item as? JsonObject ?: return item
        val fields = LinkedHashMap(itemObj)
        fields["name"] = JsonPrimitive(identity.name)
        if (identity.namespace.isEmpty()) {
            fields.remove("namespace")
        } else {
            fields["namespace"] = JsonPrimitive(identity.namespace)
        }
        return JsonObject(fields)
    }

    /** Upstream `ToolName::from_call`. */
    fun fromCall(item: JsonElement?): ToolName {
        val nested = (item as? JsonObject)?.get("function")
        var name = stringField(item, "name")
        var namespace = stringField(item, "namespace")
        if (name.isEmpty()) name = if (nested != null) stringField(nested, "name") else ""
        if (namespace.isEmpty()) namespace = if (nested != null) stringField(nested, "namespace") else ""
        return ToolName(namespace, name)
    }
}

// ============================================================================
// ToolPlan — port of upstream `core/protocol/tool_plan.rs`
// ============================================================================

/**
 * One request's flattened Chat tool plan (upstream `ToolPlan`):
 * - [declarations]: `tools` after flattening (namespaces, flat and nested declarations).
 * - [names]: name allocator (declared identities + history identities).
 * - custom tool wire names (guarded by [isCustom]).
 */
class ToolPlan internal constructor(
    val declarations: List<JsonElement>,
    internal val names: ToolNames,
    private val customNames: Set<String>,
) {
    /** Upstream `ToolPlan::is_custom`: write-back name of a custom tool. */
    fun isCustom(name: String): Boolean = customNames.contains(name)

    /** Upstream `ToolPlan::call_name`; failure carries the ambiguity message. */
    fun callName(item: JsonElement?): Result<String> = names.callName(item)

    /** Upstream `ToolPlan::restore_call`. */
    fun restoreCall(item: JsonElement?, flatName: String): JsonElement? = names.restore(item, flatName)

    companion object {
        /** Upstream `plan_tools`: build declarations + history-aware names for a request. */
        fun planTools(request: JsonElement?, onLog: ((String, String) -> Unit)? = null): ToolPlan {
            val declarations = ToolDeclarations()
            val req = request as? JsonObject
            val tools = req?.get("tools")
            if (tools is JsonArray) for (tool in tools) pushTool(declarations, tool, onLog)
            val input = req?.get("input")
            if (input is JsonArray) {
                for (item in input) collectAdditionalTools(declarations, item, onLog)
            } else if (input is JsonObject) {
                collectAdditionalTools(declarations, input, onLog)
            }
            return declarations.finish(request)
        }

        /** Upstream `restore_call(item, flat_name, plan)`. */
        fun restoreCall(item: JsonElement?, flatName: String, plan: ToolPlan): JsonElement? =
            plan.names.restore(item, flatName)

        /** Upstream `is_nested_function`: `type == "function"` and a `function` member exists. */
        fun isNestedFunction(tool: JsonElement?): Boolean {
            if (tool !is JsonObject) return false
            return asciiEqualsIgnoreCase(stringField(tool, "type"), "function") && tool.containsKey("function")
        }

        /**
         * Upstream `nested_from_flat`: flat Responses function declaration (`name`,
         * `description`, `parameters`, `strict`, `type=function`) -> Chat nested function
         * declaration. `null` when `name` is missing.
         */
        fun nestedFromFlat(tool: JsonElement?): JsonObject? {
            val obj = tool as? JsonObject ?: return null
            val name = stringField(obj, "name")
            if (name.isEmpty()) return null
            val parameters: JsonElement = obj["parameters"]?.takeIf { isTruthy(it) } ?: buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {})
            }
            val function = LinkedHashMap<String, JsonElement>()
            function["name"] = JsonPrimitive(name)
            val description = obj["description"]
            if (description != null && isTruthy(description)) function["description"] = description
            function["parameters"] = parameters
            val strict = obj["strict"]
            if (strict != null) function["strict"] = strict
            return buildJsonObject {
                put("type", "function")
                put("function", JsonObject(function))
            }
        }

        /**
         * Upstream `tool_kind_label`: log label for a tool declaration. String tools are
         * their trimmed text; named tools are `name` (or `kind:name`); unnamed tools use
         * `kind` or the `+`-joined keys (ignoring internal `_wb_` keys).
         */
        fun toolKindLabel(tool: JsonElement?): String {
            if (tool is JsonPrimitive && tool.isString) {
                val text = rustTrim(tool.content)
                return if (text.isEmpty()) "未命名工具" else text
            }
            val kind = stringField(tool, "type")
            val flat = stringField(tool, "name")
            val name = if (flat.isNotEmpty()) {
                flat
            } else {
                val fn = (tool as? JsonObject)?.get("function")
                if (fn != null) stringField(fn, "name") else ""
            }
            if (name.isEmpty()) {
                if (kind.isNotEmpty()) return kind
                val obj = tool as? JsonObject
                if (obj != null) {
                    val keys = obj.keys.filter { !it.startsWith("_wb_") }
                    return if (keys.isEmpty()) "未命名工具" else keys.joinToString("+")
                }
                return "未命名工具"
            }
            if (kind.isEmpty() || asciiEqualsIgnoreCase(kind, "function")) return name
            return "$kind:$name"
        }
    }
}

// ============================================================================
// Declaration flattening internals
// ============================================================================

private const val ADDITIONAL_TOOLS_ITEM: String = "additional_tools"
private const val NAMESPACE_TOOL: String = "namespace"

private class Declaration(var tool: JsonElement, val identity: ToolName?)

/** Upstream `ToolDeclarations`: ordered declaration list with identity dedup positions. */
private class ToolDeclarations {
    val entries = ArrayList<Declaration>()
    private val positions = TreeMap<ToolName, Int>()

    fun push(tool: JsonElement, namespace: String) {
        val kind = stringField(tool, "type")
        val callable = kind.isEmpty() || asciiEqualsIgnoreCase(kind, "function") || FreeformTools.isCustomTool(tool)
        val name = declarationName(tool)
        val identity = if (callable && name.isNotEmpty()) ToolName(namespace, name) else null
        if (identity != null) {
            val index = positions[identity]
            if (index != null) {
                val existing = entries.getOrNull(index)
                if (existing != null) {
                    existing.tool = tool
                    return
                }
            }
            positions[identity] = entries.size
        } else if (entries.any { it.identity == null && it.tool == tool }) {
            // Unnamed / non-callable declarations dedupe by exact JSON equality.
            return
        }
        entries.add(Declaration(tool, identity))
    }

    fun finish(request: JsonElement?): ToolPlan {
        val identities = TreeSet<ToolName>()
        for (entry in entries) entry.identity?.let { identities.add(it) }
        val names = ToolNames.create(identities, request)
        val declarations = ArrayList<JsonElement>(entries.size)
        val customNames = HashSet<String>()
        for (entry in entries) {
            var tool = entry.tool
            val identity = entry.identity
            if (identity != null) {
                val wire = names.wireName(identity)
                tool = setDeclarationName(tool, wire)
                // `FreeformTools.isCustomTool` only inspects `type`, so renamed tools keep it.
                if (FreeformTools.isCustomTool(tool)) customNames.add(wire)
            }
            declarations.add(tool)
        }
        return ToolPlan(declarations, names, customNames)
    }
}

private fun pushTool(declarations: ToolDeclarations, tool: JsonElement, onLog: ((String, String) -> Unit)?) {
    if (asciiEqualsIgnoreCase(stringField(tool, "type"), NAMESPACE_TOOL)) {
        expandNamespace(declarations, tool, onLog)
    } else {
        declarations.push(tool, "")
    }
}

/**
 * Upstream `expand_namespace`: namespace children are lifted to top level with
 * `namespace` = namespace name. Function descriptions gain a group note
 * (`\n\n[所属分组 \`ns\`] desc`) when the namespace has a description; `defer_loading` is
 * stripped. Nested namespaces and unnamed children are skipped (nested logged).
 */
private fun expandNamespace(declarations: ToolDeclarations, namespace: JsonElement, onLog: ((String, String) -> Unit)?) {
    val nsName = stringField(namespace, "name")
    val nsDesc = stringField(namespace, "description")
    val nsObj = namespace as? JsonObject ?: return
    val children = nsObj["tools"] as? JsonArray ?: return
    for (child in children) {
        if (asciiEqualsIgnoreCase(stringField(child, "type"), NAMESPACE_TOOL)) {
            onLog?.invoke("[Responses]", "⚠️ 嵌套 namespace 无法展开，已跳过：${stringField(child, "name")}")
            continue
        }
        if (declarationName(child).isEmpty()) continue
        var decl: JsonElement = child
        val nested = ToolPlan.isNestedFunction(decl)
        if (decl is JsonObject) {
            if (decl.containsKey("defer_loading")) {
                val top = LinkedHashMap(decl)
                top.remove("defer_loading")
                decl = JsonObject(top)
            }
        }
        if (nested) {
            val top = decl as? JsonObject
            val fn = top?.get("function") as? JsonObject
            if (top != null && fn != null) {
                val fields = LinkedHashMap(fn)
                if (nsDesc.isNotEmpty()) appendDescription(fields, "\n\n[所属分组 `$nsName`] $nsDesc")
                fields.remove("defer_loading")
                val newTop = LinkedHashMap(top)
                newTop["function"] = JsonObject(fields)
                decl = JsonObject(newTop)
            }
        } else if (decl is JsonObject) {
            val fields = LinkedHashMap(decl)
            if (nsDesc.isNotEmpty()) appendDescription(fields, "\n\n[所属分组 `$nsName`] $nsDesc")
            fields.remove("defer_loading")
            decl = JsonObject(fields)
        }
        declarations.push(decl, nsName)
    }
}

private fun declarationName(tool: JsonElement?): String {
    if (ToolPlan.isNestedFunction(tool)) {
        val fn = (tool as? JsonObject)?.get("function")
        return if (fn != null) stringField(fn, "name") else ""
    }
    return stringField(tool, "name")
}

private fun setDeclarationName(tool: JsonElement, name: String): JsonElement {
    if (ToolPlan.isNestedFunction(tool)) {
        val top = tool as? JsonObject ?: return tool
        val fn = top["function"]
        if (fn is JsonObject) {
            val fields = LinkedHashMap(fn)
            fields["name"] = JsonPrimitive(name)
            val newTop = LinkedHashMap(top)
            newTop["function"] = JsonObject(fields)
            return JsonObject(newTop)
        }
        return tool
    }
    if (tool !is JsonObject) return tool
    val fields = LinkedHashMap(tool)
    fields["name"] = JsonPrimitive(name)
    return JsonObject(fields)
}

private fun appendDescription(fields: MutableMap<String, JsonElement>, extra: String) {
    val existing = fields["description"]?.let { jsonStringValue(it) } ?: ""
    fields["description"] = JsonPrimitive(existing + extra)
}

/** Upstream `collect_additional_tools`: items in `input` with `type=additional_tools`. */
private fun collectAdditionalTools(declarations: ToolDeclarations, item: JsonElement, onLog: ((String, String) -> Unit)?) {
    if (!asciiEqualsIgnoreCase(stringField(item, "type"), ADDITIONAL_TOOLS_ITEM)) return
    val obj = item as? JsonObject ?: return
    val tools = obj["tools"]
    if (tools is JsonArray) {
        for (tool in tools) pushTool(declarations, tool, onLog)
    } else {
        val listed = obj["tool_names"]
        if (listed is JsonArray) {
            val names = listed.map { jsonStringValue(it) }
            onLog?.invoke("[Responses]", "⚠️ additional_tools 只给了工具名、没有定义，无法转发：${names.joinToString(", ")}")
        }
    }
}