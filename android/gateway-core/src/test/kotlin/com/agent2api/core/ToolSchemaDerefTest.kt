package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Upstream v3.7.6 `core/protocol/tool_schema.rs` behavior port.
 *
 * Raw JSON fixtures use `@` as a readable placeholder for `$` (avoids Kotlin
 * string interpolation noise); [json] substitutes it before parsing.
 */
class ToolSchemaDerefTest {

    private fun json(raw: String): JsonObject =
        Json.parseToJsonElement(raw.replace('@', '$')) as JsonObject

    private fun JsonElement.at(vararg keys: String): JsonElement? {
        var current: JsonElement = this
        for (key in keys) {
            current = (current as? JsonObject)?.get(key) ?: return null
        }
        return current
    }

    private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun changedBodyResult(body: JsonObject): ToolSchemaDerefResult {
        val result = ToolSchemaDeref.derefToolsInBody(body)
        assertNotNull("expected tool schema dereference", result)
        return result!!
    }

    @Test
    fun fastPathReturnsNullWhenNoRefsOrDefs() {
        val body = json(
            """
            {
              "model": "deepseek-v4.1-flash",
              "tools": [{
                "type": "function",
                "function": {
                  "name": "ping",
                  "parameters": {
                    "type": "object",
                    "properties": { "host": { "type": "string" } },
                    "required": ["host"]
                  }
                }
              }]
            }
            """.trimIndent(),
        )

        assertNull(ToolSchemaDeref.derefToolsInBody(body))
    }

    @Test
    fun inlinesLocalDefsAndDefinitionsAndRemovesContainers() {
        val body = json(
            """
            {
              "model": "deepseek-v4.1-flash",
              "tools": [
                {
                  "type": "function",
                  "function": {
                    "name": "mcp__fastsh__run_batch",
                    "parameters": {
                      "type": "object",
                      "@defs": {
                        "BatchJobArg": {
                          "type": "object",
                          "properties": {
                            "cmd": { "type": "string" },
                            "env": { "@ref": "#/@defs/EnvMap" }
                          },
                          "required": ["cmd"]
                        },
                        "EnvMap": {
                          "type": "object",
                          "additionalProperties": { "type": "string" }
                        }
                      },
                      "properties": {
                        "jobs": {
                          "type": "array",
                          "items": {
                            "@ref": "#/@defs/BatchJobArg",
                            "description": "single job"
                          }
                        }
                      },
                      "required": ["jobs"]
                    }
                  }
                },
                {
                  "type": "function",
                  "function": {
                    "name": "legacy_tool",
                    "parameters": {
                      "type": "object",
                      "definitions": {
                        "Mode": { "type": "string", "enum": ["fast", "safe"] }
                      },
                      "properties": {
                        "mode": { "@ref": "#/definitions/Mode" }
                      }
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )

        val (next, changed) = changedBodyResult(body)

        assertEquals(2, changed)
        val tools = next["tools"] as JsonArray
        val p0 = tools[0].at("function", "parameters")!!
        assertNull(p0.at("\$defs"))
        val item = p0.at("properties", "jobs", "items")!!
        assertEquals("object", item.at("type").text())
        assertEquals("single job", item.at("description").text())
        assertEquals("string", item.at("properties", "cmd", "type").text())
        assertEquals("string", item.at("properties", "env", "additionalProperties", "type").text())
        assertNull(item.at("\$ref"))

        val p1 = tools[1].at("function", "parameters")!!
        assertNull(p1.at("definitions"))
        assertEquals("fast", p1.at("properties", "mode", "enum")?.let { it as JsonArray }?.get(0)?.text())
        assertEquals("safe", p1.at("properties", "mode", "enum")?.let { it as JsonArray }?.get(1)?.text())
    }

    @Test
    fun preservesCircularRefWithoutInfiniteRecursion() {
        val schema = json(
            """
            {
              "type": "object",
              "@defs": {
                "Node": {
                  "type": "object",
                  "properties": {
                    "name": { "type": "string" },
                    "children": {
                      "type": "array",
                      "items": { "@ref": "#/@defs/Node" }
                    }
                  }
                }
              },
              "properties": {
                "root": { "@ref": "#/@defs/Node" }
              }
            }
            """.trimIndent(),
        )

        val out = ToolSchemaDeref.derefJsonSchema(schema)

        assertEquals("object", out.at("properties", "root", "type").text())
        assertEquals(
            "#/\$defs/Node",
            out.at("properties", "root", "properties", "children", "items", "\$ref").text(),
        )
        // 循环引用的定义被保留以维持 schema 合法性
        assertTrue("root defs missing: out=$out", out.at("\$defs", "Node") is JsonObject)
    }

    @Test
    fun respectsMaxDepthLimit() {
        val defs = buildJsonObject {
            for (i in 0..19) {
                put(
                    "L$i",
                    buildJsonObject {
                        put("type", "object")
                        put(
                            "properties",
                            buildJsonObject {
                                put(
                                    "next",
                                    buildJsonObject { put("\$ref", "#/\$defs/L${i + 1}") },
                                )
                            },
                        )
                    },
                )
            }
            put("L20", buildJsonObject { put("type", "string") })
        }
        val schema = buildJsonObject {
            put("type", "object")
            put("\$defs", defs)
            put(
                "properties",
                buildJsonObject {
                    put("start", buildJsonObject { put("\$ref", "#/\$defs/L0") })
                },
            )
        }

        val out = ToolSchemaDeref.derefJsonSchema(schema)

        // 深度上限后停止展开并保留剩余 $ref 及其传递依赖定义
        var node = out.at("properties", "start")!!
        repeat(ToolSchemaDeref.MAX_DEREF_DEPTH) {
            node = node.at("properties", "next")!!
        }
        assertEquals("#/\$defs/L16", node.at("\$ref").text())
        assertTrue("L16 def missing: out=$out", out.at("\$defs", "L16") is JsonObject)
        assertTrue("L17 def missing: out=$out", out.at("\$defs", "L17") is JsonObject)
        assertTrue("L20 def missing: out=$out", out.at("\$defs", "L20") is JsonObject)
        // 已成功展开的 L0..L15 定义不再被保留
        assertNull(out.at("\$defs", "L15"))
    }

    @Test
    fun keepsTransitiveDefsForPreservedCircularRefAndSupportsInputSchema() {
        val body = json(
            """
            {
              "tools": [{
                "name": "tree_tool",
                "input_schema": {
                  "type": "object",
                  "@defs": {
                    "Node": {
                      "type": "object",
                      "properties": {
                        "meta": { "@ref": "#/@defs/Meta" },
                        "children": {
                          "type": "array",
                          "items": { "@ref": "#/@defs/Node" }
                        }
                      }
                    },
                    "Meta": {
                      "type": "object",
                      "properties": { "tag": { "type": "string" } }
                    },
                    "Unused": { "type": "string" }
                  },
                  "properties": {
                    "root": { "@ref": "#/@defs/Node" }
                  }
                }
              }]
            }
            """.trimIndent(),
        )

        val (next, changed) = changedBodyResult(body)

        assertEquals(1, changed)
        val schema = next.at("tools")!!.let { it as JsonArray }[0].at("input_schema")!!
        assertTrue("input_schema Node def missing: schema=$schema", schema.at("\$defs", "Node") is JsonObject)
        assertTrue(
            "保留的循环定义依赖的二级定义必须一起保留",
            schema.at("\$defs", "Meta") is JsonObject,
        )
        assertNull(schema.at("\$defs", "Unused"))
    }

    @Test
    fun resolvesPlainParametersAndSchemaToolShapes() {
        val body = json(
            """
            {
              "tools": [
                {
                  "type": "function",
                  "name": "plain_parameters",
                  "parameters": {
                    "type": "object",
                    "definitions": {
                      "Mode": { "type": "string", "enum": ["a"] }
                    },
                    "properties": { "mode": { "@ref": "#/definitions/Mode" } }
                  }
                },
                {
                  "name": "schema_alias",
                  "schema": {
                    "type": "object",
                    "@defs": {
                      "Count": { "type": "integer" }
                    },
                    "properties": { "count": { "@ref": "#/@defs/Count" } }
                  }
                }
              ]
            }
            """.trimIndent(),
        )

        val (next, changed) = changedBodyResult(body)

        assertEquals(2, changed)
        val tools = next["tools"] as JsonArray
        assertEquals("string", tools[0].at("parameters", "properties", "mode", "type").text())
        assertNull(tools[0].at("parameters", "definitions"))
        assertEquals("integer", tools[1].at("schema", "properties", "count", "type").text())
        assertNull(tools[1].at("schema", "\$defs"))
    }

    @Test
    fun preservesSiblingOverridesAndUnescapesPointerTokens() {
        val schema = json(
            """
            {
              "type": "object",
              "@defs": {
                "A/B": {
                  "type": "string",
                  "enum": ["x"],
                  "description": "base"
                },
                "T~": { "type": "number" }
              },
              "properties": {
                "p": {
                  "@ref": "#/@defs/A~1B",
                  "description": "override",
                  "default": "x"
                },
                "q": { "@ref": "#/@defs/T~0" }
              }
            }
            """.trimIndent(),
        )

        val out = ToolSchemaDeref.derefJsonSchema(schema)

        assertFalse(out == schema)
        assertEquals("string", out.at("properties", "p", "type").text())
        assertEquals("override", out.at("properties", "p", "description").text())
        assertEquals("x", out.at("properties", "p", "default").text())
        assertNull(out.at("properties", "p", "\$ref"))
        assertEquals("number", out.at("properties", "q", "type").text())
        assertNull(out.at("\$defs"))
    }

    @Test
    fun unresolvedLocalRefIsPreservedAndUnchangedBodyReturnsNull() {
        val body = json(
            """
            {
              "tools": [{
                "type": "function",
                "function": {
                  "name": "broken",
                  "parameters": {
                    "type": "object",
                    "properties": { "x": { "@ref": "#/@defs/Missing" } }
                  }
                }
              }]
            }
            """.trimIndent(),
        )

        assertNull(ToolSchemaDeref.derefToolsInBody(body))

        val schema = body.at("tools")!!.let { it as JsonArray }[0]
            .at("function", "parameters")!!
        val out = ToolSchemaDeref.derefJsonSchema(schema)
        assertEquals("#/\$defs/Missing", out.at("properties", "x", "\$ref").text())
        assertEquals(schema, out)
    }

    @Test
    fun removesUnusedDefinitionsEvenWithoutAnyRef() {
        val body = json(
            """
            {
              "tools": [{
                "type": "function",
                "function": {
                  "name": "unused_defs",
                  "parameters": {
                    "type": "object",
                    "@defs": { "Unused": { "type": "string" } },
                    "properties": { "x": { "type": "string" } }
                  }
                }
              }]
            }
            """.trimIndent(),
        )

        val (next, changed) = changedBodyResult(body)

        assertEquals(1, changed)
        val p = next["tools"] as JsonArray
        assertNull(p[0].at("function", "parameters", "\$defs"))
        assertEquals("string", p[0].at("function", "parameters", "properties", "x", "type").text())
    }

    @Test
    fun noToolsOrNonArrayToolsIsFastPath() {
        assertNull(ToolSchemaDeref.derefToolsInBody(json("""{"model": "m"}""")))
        assertNull(ToolSchemaDeref.derefToolsInBody(json("""{"tools": null}""")))
        assertNull(ToolSchemaDeref.derefToolsInBody(json("""{"tools": {"a": 1}}""")))
        assertNull(ToolSchemaDeref.derefToolsInBody(json("""{"tools": [null, "x", 3]}""")))
    }
}
