package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavior port of upstream v3.7.6:
 * - `api/role_compat.rs` (GET/PUT `/api/developer-role-compat`, default state,
 *   PUT validation order and accepted value shape);
 * - `core/upstream/payload.rs` `normalize_developer_role` (lines 528-575);
 * - `config/load.rs` lines 195-203 (only literal JSON false disables).
 *
 * All cases are pure JSON-in/JSON-out; no I/O, no logging, no Android.
 */
class RoleCompatTest {

    // ---------- switch constants / persisted state ----------

    @Test
    fun configKeyDefaultAndStateJsonMatchUpstream() {
        assertEquals("developerRoleCompat", RoleCompat.CONFIG_KEY)
        assertTrue(RoleCompat.DEFAULT_ENABLED)
        assertEquals("developer", RoleCompat.DEVELOPER_ROLE)
        assertEquals("system", RoleCompat.SYSTEM_ROLE)

        assertEquals(
            buildJsonObject { put("developerRoleCompat", true) },
            RoleCompat.stateJson(true),
        )
        assertEquals(
            buildJsonObject { put("developerRoleCompat", false) },
            RoleCompat.stateJson(false),
        )
        assertEquals(listOf("developerRoleCompat"), RoleCompat.stateJson(true).keys.toList())
    }

    @Test
    fun storedConfigOnlyLiteralFalseDisablesAndEverythingElseFallsBackToTrue() {
        assertFalse(RoleCompat.enabledFromStoredConfig(buildJsonObject { put(RoleCompat.CONFIG_KEY, false) }))
        assertTrue(RoleCompat.enabledFromStoredConfig(buildJsonObject { put(RoleCompat.CONFIG_KEY, true) }))

        // Missing key.
        assertTrue(RoleCompat.enabledFromStoredConfig(buildJsonObject { }))

        // Wrong key casing / old snake_case name.
        assertTrue(RoleCompat.enabledFromStoredConfig(buildJsonObject { put("DeveloperRoleCompat", false) }))
        assertTrue(RoleCompat.enabledFromStoredConfig(buildJsonObject { put("developer_role_compat", false) }))

        // A string "false" is not a literal boolean: upstream `Value::as_bool` -> None.
        assertTrue(RoleCompat.enabledFromStoredConfig(buildJsonObject { put(RoleCompat.CONFIG_KEY, "false") }))
        assertTrue(RoleCompat.enabledFromStoredConfig(buildJsonObject { put(RoleCompat.CONFIG_KEY, "true") }))

        // Numbers, null, arrays and objects are non-boolean too.
        assertTrue(RoleCompat.enabledFromStoredConfig(buildJsonObject { put(RoleCompat.CONFIG_KEY, 0) }))
        assertTrue(RoleCompat.enabledFromStoredConfig(buildJsonObject { put(RoleCompat.CONFIG_KEY, 1) }))
        assertTrue(RoleCompat.enabledFromStoredConfig(buildJsonObject { put(RoleCompat.CONFIG_KEY, JsonNull) }))
        assertTrue(RoleCompat.enabledFromStoredConfig(buildJsonObject { put(RoleCompat.CONFIG_KEY, buildJsonArray { }) }))
        assertTrue(RoleCompat.enabledFromStoredConfig(buildJsonObject { put(RoleCompat.CONFIG_KEY, buildJsonObject { }) }))

        // Round trip with the shared GET/PUT response body.
        assertTrue(RoleCompat.enabledFromStoredConfig(RoleCompat.stateJson(true)))
        assertFalse(RoleCompat.enabledFromStoredConfig(RoleCompat.stateJson(false)))
    }

    // ---------- role predicate / mapping ----------

    @Test
    fun isDeveloperRoleIsCaseInsensitiveForAsciiLettersOnly() {
        listOf("developer", "Developer", "DEVELOPER", "dEvElOpEr").forEach { role ->
            assertTrue(role, RoleCompat.isDeveloperRole(role))
        }

        listOf(
            "system",
            "user",
            "assistant",
            "tool",
            "dev",
            "develop",
            "developers",
            "developer ",
            " developer",
            "developer\n",
            "",
        ).forEach { role ->
            assertFalse(role, RoleCompat.isDeveloperRole(role))
        }

        assertFalse(RoleCompat.isDeveloperRole(null))

        // Cyrillic 'o' (U+043E) is not the ASCII letter o; the upstream comparison
        // is ASCII-case-insensitive, so this lookalike must not match.
        assertFalse(RoleCompat.isDeveloperRole("devel\u043eper"))
    }

    @Test
    fun normalizedRoleRewritesOnlyDeveloperAndKeepsOtherCasing() {
        assertEquals("system", RoleCompat.normalizedRole("developer"))
        assertEquals("system", RoleCompat.normalizedRole("Developer"))
        assertEquals("system", RoleCompat.normalizedRole("DEVELOPER"))
        assertEquals("system", RoleCompat.normalizedRole("dEvElOpEr"))

        assertEquals("system", RoleCompat.normalizedRole("system"))
        assertEquals("USER", RoleCompat.normalizedRole("USER"))
        assertEquals("assistant", RoleCompat.normalizedRole("assistant"))
        assertEquals("tool", RoleCompat.normalizedRole("tool"))
        assertEquals("devel\u043eper", RoleCompat.normalizedRole("devel\u043eper"))
    }

    // ---------- count / needsNormalize ----------

    @Test
    fun countDeveloperMessagesIgnoresNonObjectEntriesAndNonStringRoles() {
        val body = bodyWithMessages(
            message("Developer"),
            buildJsonObject { put("role", 1); put("content", "number role") },
            buildJsonObject { put("content", "no role") },
            JsonPrimitive("developer"),
            JsonNull,
            message("user"),
            message("developer"),
        )

        assertEquals(2, RoleCompat.countDeveloperMessages(body))
        assertEquals(0, RoleCompat.countDeveloperMessages(buildJsonObject { }))
        assertEquals(0, RoleCompat.countDeveloperMessages(buildJsonObject { put("messages", JsonPrimitive("developer")) }))
    }

    // ---------- normalization: no-change path ----------

    @Test
    fun normalizeReturnsNullWhenDisabled() {
        val body = bodyWithRoles("developer", "user", "Developer")

        assertEquals(2, RoleCompat.countDeveloperMessages(body))
        assertFalse(RoleCompat.needsNormalize(body, enabled = false))
        assertNull(RoleCompat.normalize(body, enabled = false))
        assertEquals(listOf("developer", "user", "Developer"), rolesOf(body))
    }

    @Test
    fun normalizeReturnsNullWhenThereIsNothingToRewrite() {
        val cases = listOf(
            bodyWithRoles("system", "user", "assistant", "tool"),
            buildJsonObject {
                put("model", "m")
                put("messages", JsonArray(emptyList()))
            },
            buildJsonObject { put("model", "m") },
            buildJsonObject {
                put("model", "m")
                put("messages", buildJsonObject { put("role", "developer") })
            },
            buildJsonObject {
                put("model", "m")
                put("messages", JsonPrimitive("developer"))
            },
            buildJsonObject {
                put("model", "m")
                put("messages", JsonNull)
            },
            bodyWithMessages(
                buildJsonObject { put("role", 7) },
                buildJsonObject { put("content", "no role") },
                buildJsonObject { put("role", JsonNull) },
                JsonPrimitive("developer"),
            ),
        )

        cases.forEach { body ->
            assertFalse(body.toString(), RoleCompat.needsNormalize(body))
            assertNull(body.toString(), RoleCompat.normalize(body))
        }
    }

    @Test
    fun normalizeMatchesOnlyTheExactLowerCaseRoleKey() {
        val body = bodyWithMessages(
            buildJsonObject {
                put("Role", "developer")
                put("role", "user")
            },
        )

        assertNull(RoleCompat.normalize(body))
    }

    // ---------- normalization: rewrites ----------

    @Test
    fun normalizeRewritesDeveloperByDefaultAndIsIdempotent() {
        val body = bodyWithRoles("developer", "user", "Developer")

        assertTrue(RoleCompat.needsNormalize(body))
        val result = RoleCompat.normalize(body)!!
        assertEquals(2, result.changed)
        assertEquals(listOf("system", "user", "system"), rolesOf(result.body))
        assertEquals("m", (result.body["model"] as JsonPrimitive).content)

        assertFalse(RoleCompat.needsNormalize(result.body))
        assertNull(RoleCompat.normalize(result.body))
    }

    @Test
    fun normalizeRewritesEveryCaseVariantAndCountsEachRewrite() {
        val body = bodyWithRoles("developer", "Developer", "DEVELOPER", "dEvElOpEr", "system", "user")

        val result = RoleCompat.normalize(body)!!

        assertEquals(4, result.changed)
        assertEquals(
            listOf("system", "system", "system", "system", "system", "user"),
            rolesOf(result.body),
        )
    }

    @Test
    fun normalizeLeavesMalformedMessagesUntouchedWhileRewritingValidOnes() {
        val numericRole = buildJsonObject { put("role", 7); put("content", "n") }
        val noRole = buildJsonObject { put("content", "n") }
        val nullRole = buildJsonObject { put("role", JsonNull); put("content", "n") }
        val objectRole = buildJsonObject {
            put("role", buildJsonObject { put("x", 1) })
            put("content", "n")
        }
        val body = bodyWithMessages(
            JsonPrimitive("plain"),
            numericRole,
            JsonPrimitive(42),
            noRole,
            JsonNull,
            JsonArray(listOf(JsonPrimitive("developer"))),
            message("developer", "d"),
            nullRole,
            objectRole,
        )

        val result = RoleCompat.normalize(body)!!
        val out = result.body["messages"] as JsonArray

        assertEquals(1, result.changed)
        assertEquals(JsonPrimitive("plain"), out[0])
        assertEquals(numericRole, out[1])
        assertEquals(JsonPrimitive(42), out[2])
        assertEquals(noRole, out[3])
        assertEquals(JsonNull, out[4])
        assertEquals(JsonArray(listOf(JsonPrimitive("developer"))), out[5])
        assertEquals("system", roleOf(out[6]))
        assertEquals("d", (out[6] as JsonObject)["content"]?.let { (it as JsonPrimitive).content })
        assertEquals(nullRole, out[7])
        assertEquals(objectRole, out[8])
    }

    @Test
    fun normalizePreservesMessageFieldsAndKeyOrder() {
        val developerMessage = buildJsonObject {
            put("name", "n")
            put("role", "developer")
            put("content", buildJsonArray {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", "x")
                })
            })
            put("x_extra", true)
        }
        val body = buildJsonObject {
            put("model", "m")
            put("temperature", 0.2)
            put("messages", JsonArray(listOf(developerMessage, message("user"))))
            put("metadata", buildJsonObject { put("trace", "t") })
        }

        val result = RoleCompat.normalize(body)!!
        val rewritten = (result.body["messages"] as JsonArray)[0] as JsonObject

        assertEquals(listOf("name", "role", "content", "x_extra"), rewritten.keys.toList())
        assertEquals("system", (rewritten["role"] as JsonPrimitive).content)
        assertEquals(developerMessage["content"], rewritten["content"])
        assertEquals(developerMessage["name"], rewritten["name"])
        assertEquals(developerMessage["x_extra"], rewritten["x_extra"])

        assertEquals(listOf("model", "temperature", "messages", "metadata"), result.body.keys.toList())
        assertEquals(body["metadata"], result.body["metadata"])
        assertEquals(body["temperature"], result.body["temperature"])
    }

    @Test
    fun normalizeDoesNotMutateTheInputBody() {
        val developerMessage = message("developer")
        val body = bodyWithMessages(developerMessage, message("user"))

        val result = RoleCompat.normalize(body)!!

        assertEquals("developer", roleOf((body["messages"] as JsonArray)[0]))
        assertEquals("developer", roleOf(developerMessage))
        assertEquals("system", roleOf((result.body["messages"] as JsonArray)[0]))
        assertEquals("user", roleOf((result.body["messages"] as JsonArray)[1]))
    }

    @Test
    fun normalizeOnlyTouchesTopLevelMessages() {
        val nestedDeveloper = buildJsonObject {
            put("role", "developer")
            put("content", "nested")
        }
        val body = buildJsonObject {
            put("model", "m")
            put("messages", JsonArray(listOf(message("user"))))
            put("input", JsonArray(listOf(nestedDeveloper)))
            put("metadata", buildJsonObject {
                put("messages", JsonArray(listOf(nestedDeveloper)))
            })
        }

        assertNull(RoleCompat.normalize(body))

        val withTopLevelDeveloper = buildJsonObject {
            put("model", "m")
            put("messages", JsonArray(listOf(message("developer"))))
            put("input", JsonArray(listOf(nestedDeveloper)))
        }
        val result = RoleCompat.normalize(withTopLevelDeveloper)!!

        assertEquals("system", roleOf((result.body["messages"] as JsonArray)[0]))
        assertEquals(nestedDeveloper, (result.body["input"] as JsonArray)[0])
        assertEquals("developer", roleOf((result.body["input"] as JsonArray)[0]))
    }

    @Test
    fun normalizeWorksOnBodyParsedFromWireJson() {
        val body = GatewayJson.parseToJsonElement(
            "{\"model\":\"m\",\"messages\":[{\"role\":\"developer\",\"content\":\"x\"},{\"role\":\"user\",\"content\":\"y\"}]}",
        ) as JsonObject

        val result = RoleCompat.normalize(body)!!

        assertEquals(1, result.changed)
        assertEquals(listOf("system", "user"), rolesOf(result.body))
        assertEquals("x", ((result.body["messages"] as JsonArray)[0] as JsonObject)["content"]?.let { (it as JsonPrimitive).content })
    }

    // ---------- PUT payload validation ----------

    @Test
    fun parsePutRequestAcceptsLiteralBooleansAndIgnoresExtraKeys() {
        assertEquals(
            RoleCompat.PutResult.Accepted(true),
            RoleCompat.parsePutRequest(buildJsonObject { put(RoleCompat.CONFIG_KEY, true) }),
        )
        assertEquals(
            RoleCompat.PutResult.Accepted(false),
            RoleCompat.parsePutRequest(buildJsonObject { put(RoleCompat.CONFIG_KEY, false) }),
        )
        assertEquals(
            RoleCompat.PutResult.Accepted(true),
            RoleCompat.parsePutRequest(buildJsonObject {
                put("other", "ignored")
                put(RoleCompat.CONFIG_KEY, true)
            }),
        )
    }

    @Test
    fun parsePutRequestRejectsNonObjectPayloads() {
        val payloads = listOf<JsonElement?>(
            null,
            JsonNull,
            JsonPrimitive("x"),
            JsonPrimitive(1),
            JsonPrimitive(true),
            JsonArray(emptyList()),
            buildJsonArray { add(JsonPrimitive(RoleCompat.CONFIG_KEY)) },
        )

        payloads.forEach { payload ->
            assertEquals(
                payload.toString(),
                RoleCompat.PutResult.Rejected(RoleCompat.PutError.BODY_NOT_OBJECT),
                RoleCompat.parsePutRequest(payload),
            )
        }
    }

    @Test
    fun parsePutRequestRejectsMissingOrMiscasedKey() {
        listOf(
            buildJsonObject { },
            buildJsonObject { put("other", true) },
            buildJsonObject { put("developer_role_compat", true) },
            buildJsonObject { put("DeveloperRoleCompat", true) },
        ).forEach { body ->
            assertEquals(
                body.toString(),
                RoleCompat.PutResult.Rejected(RoleCompat.PutError.MISSING_KEY),
                RoleCompat.parsePutRequest(body),
            )
        }
    }

    @Test
    fun parsePutRequestRejectsNonBooleanValues() {
        listOf<JsonElement>(
            JsonPrimitive("true"),
            JsonPrimitive("false"),
            JsonPrimitive(""),
            JsonPrimitive(1),
            JsonPrimitive(0),
            JsonNull,
            buildJsonObject { },
            buildJsonArray { },
        ).forEach { value ->
            val body = buildJsonObject { put(RoleCompat.CONFIG_KEY, value) }
            assertEquals(
                body.toString(),
                RoleCompat.PutResult.Rejected(RoleCompat.PutError.NOT_BOOLEAN),
                RoleCompat.parsePutRequest(body),
            )
        }
    }

    // ---------- PUT text parsing (upstream parse_body semantics) ----------

    @Test
    fun parsePutTextAcceptsTrimmedJsonObject() {
        assertEquals(
            RoleCompat.PutResult.Accepted(true),
            RoleCompat.parsePutText("{\"developerRoleCompat\": true}"),
        )
        assertEquals(
            RoleCompat.PutResult.Accepted(false),
            RoleCompat.parsePutText(" \n\t {\"developerRoleCompat\": false}\r\n "),
        )
        assertEquals(
            RoleCompat.PutResult.Accepted(true),
            RoleCompat.parsePutText("{\"developerRoleCompat\": true, \"other\": 1}"),
        )
    }

    @Test
    fun parsePutTextTreatsBlankBodyAsEmptyObject() {
        listOf("", "   ", "\n\t\r").forEach { raw ->
            assertEquals(
                raw,
                RoleCompat.PutResult.Rejected(RoleCompat.PutError.MISSING_KEY),
                RoleCompat.parsePutText(raw),
            )
        }
    }

    @Test
    fun parsePutTextRejectsInvalidJson() {
        listOf(
            "{",
            "not json",
            "{\"developerRoleCompat\": true",
            "{\"developerRoleCompat\": }",
            "{\"developerRoleCompat\": true} trailing",
        ).forEach { raw ->
            assertEquals(
                raw,
                RoleCompat.PutResult.Rejected(RoleCompat.PutError.INVALID_JSON),
                RoleCompat.parsePutText(raw),
            )
        }
    }

    @Test
    fun parsePutTextRejectsValidNonObjectJson() {
        listOf("[]", "true", "false", "null", "\"x\"", "123").forEach { raw ->
            assertEquals(
                raw,
                RoleCompat.PutResult.Rejected(RoleCompat.PutError.BODY_NOT_OBJECT),
                RoleCompat.parsePutText(raw),
            )
        }
    }

    @Test
    fun parsePutTextValidatesKeyPresenceAndBooleanType() {
        assertEquals(
            RoleCompat.PutResult.Rejected(RoleCompat.PutError.MISSING_KEY),
            RoleCompat.parsePutText("{}"),
        )
        assertEquals(
            RoleCompat.PutResult.Rejected(RoleCompat.PutError.NOT_BOOLEAN),
            RoleCompat.parsePutText("{\"developerRoleCompat\": \"true\"}"),
        )
        assertEquals(
            RoleCompat.PutResult.Rejected(RoleCompat.PutError.NOT_BOOLEAN),
            RoleCompat.parsePutText("{\"developerRoleCompat\": null}"),
        )
    }

    // ---------- helpers ----------

    private fun message(role: String?, content: String = "text"): JsonObject = buildJsonObject {
        if (role != null) put("role", role)
        put("content", content)
    }

    private fun bodyWithRoles(vararg roles: String): JsonObject = buildJsonObject {
        put("model", "m")
        put("messages", JsonArray(roles.map { message(it) }))
    }

    private fun bodyWithMessages(vararg elements: JsonElement): JsonObject = buildJsonObject {
        put("model", "m")
        put("messages", JsonArray(elements.toList()))
    }

    private fun roleOf(element: JsonElement): String? =
        ((element as? JsonObject)?.get("role") as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun rolesOf(body: JsonObject): List<String?> =
        (body["messages"] as JsonArray).map { roleOf(it) }
}
