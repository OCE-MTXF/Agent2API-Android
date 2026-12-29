package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Port of upstream `core/protocol/freeform.rs` (Agent2API v3.7.6):
 * bidirectional downgrade between Responses custom (freeform) tools and Chat `function`
 * tools.
 *
 * - outbound: a `{"type":"custom", ...}` declaration has no JSON parameter table, so
 *   [downgradeCustomTool] turns it into a single-`input`-string-parameter `function`
 *   declaration, folding a freeform hint (plus grammar, if any) into `description`.
 * - inbound: [unwrapFreeformInput] extracts the free text from the upstream `arguments`
 *   string into the Responses bare `input`; [wrapFreeformInput] is the reverse direction
 *   used when replaying `custom_tool_call` history.
 *
 * Deviations from upstream:
 * - observability only: upstream has no logging in this module.
 * - kotlinx.serialization is used for JSON construction/parsing; object key order follows
 *   insertion order (upstream serde_json orders keys).
 * - all helpers are total: no exception/panic escapes, malformed `arguments` are treated
 *   like upstream's parse-failure arm.
 */
object FreeformTools {

    /** Field name carrying the free text after downgrade (upstream `FREEFORM_FIELD`). */
    const val FREEFORM_FIELD: String = "input"

    /** Freeform instruction folded into the downgraded function description. */
    internal const val FREEFORM_HINT: String =
        "\n\n[自由文本工具] 该工具没有 JSON 参数表：唯一参数 `input` 是要原样交给工具执行的完整文本（源码、补丁或命令）。请直接把该文本放进 input 字段，不要转义成字符串字面量、不要加 markdown 代码围栏、不要附加任何解释。"

    /** Description of the single `input` parameter schema. */
    internal const val FIELD_DESCRIPTION: String = "该工具的完整自由文本输入，原样交给工具执行。"

    /** Whether [tool] is a custom (freeform) tool declaration (ASCII case-insensitive `type`). */
    fun isCustomTool(tool: JsonElement?): Boolean =
        asciiEqualsIgnoreCase(stringField(tool, "type"), "custom")

    /**
     * Downgrades a custom tool declaration to a Chat `function` tool.
     * Returns `null` when the name is missing (an unnamed function is unusable upstream).
     */
    fun downgradeCustomTool(tool: JsonElement?): JsonObject? {
        val name = stringField(tool, "name")
        if (name.isEmpty()) return null
        val description = StringBuilder(stringField(tool, "description"))
        description.append(FREEFORM_HINT)
        grammarHint(tool)?.let { description.append(it) }
        return buildJsonObject {
            put("type", "function")
            put("function", buildJsonObject {
                put("name", name)
                put("description", description.toString())
                put("parameters", buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put(FREEFORM_FIELD, buildJsonObject {
                            put("type", "string")
                            put("description", FIELD_DESCRIPTION)
                        })
                    })
                    put("required", buildJsonArray { add(JsonPrimitive(FREEFORM_FIELD)) })
                })
            })
        }
    }

    /**
     * Grammar (`format: {type:"grammar", syntax, definition}`) -> hint paragraph.
     * Returns `null` when there is no `format` or no non-empty `definition`; `syntax`
     * defaults to `lark`. The definition is embedded verbatim, never truncated.
     */
    private fun grammarHint(tool: JsonElement?): String? {
        val format = (tool as? JsonObject)?.get("format") ?: return null
        val definition = stringField(format, "definition")
        if (definition.isEmpty()) return null
        val syntax = stringField(format, "syntax").ifEmpty { "lark" }
        return "\n\n[输入语法] input 必须符合以下 $syntax 文法：\n$definition"
    }

    /**
     * Extracts Responses bare `input` text from upstream `arguments`:
     * - blank -> `""`
     * - JSON object with string `input` -> its content; other non-Null value -> [jsonText]
     * - empty object `{}` -> `""`
     * - object with other fields but no `input` -> the trimmed arguments verbatim
     * - JSON string -> its unescaped content
     * - any other JSON value or non-JSON text -> the trimmed arguments verbatim
     */
    fun unwrapFreeformInput(arguments: String): String {
        val trimmed = rustTrim(arguments)
        if (trimmed.isEmpty()) return ""
        val value: JsonElement = try {
            Json.parseToJsonElement(trimmed)
        } catch (e: Exception) {
            return trimmed
        }
        if (value is JsonObject) {
            val field = value[FREEFORM_FIELD]
            if (field == null) {
                // Empty object means "this call has no content"; do not feed a JSON literal.
                return if (value.isEmpty()) "" else trimmed
            }
            if (field is JsonPrimitive && field.isString) return field.content
            return jsonText(field)
        }
        if (value is JsonPrimitive && value.isString) return value.content
        return trimmed
    }

    /**
     * Responses bare `input` -> Chat `arguments` JSON string `{"input": "..."}` (used when
     * replaying `custom_tool_call` history to upstream).
     */
    fun wrapFreeformInput(input: String): String =
        buildJsonObject { put(FREEFORM_FIELD, input) }.toString()
}