package com.agent2api.core

import com.agent2api.provider.AccountErrorSemantic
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

/** 源 `core/plugin_host/error_rules.rs` 的纯 Kotlin 对照测试。 */
class ErrorRulesTest {

    // ---------------------------------------------------------------- helpers

    private fun json(raw: String): JsonElement = Json.parseToJsonElement(raw)

    private fun parse(raw: String): Map<String, DeclaredErrorPolicy> = ErrorRules.parse(json(raw))

    private fun providers(vararg providers: JsonObject): JsonArray = JsonArray(providers.toList())

    private fun provider(id: String, vararg fields: Pair<String, JsonElement>): JsonObject =
        buildJsonObject {
            put("id", id)
            for ((key, value) in fields) put(key, value)
        }

    private fun ruleObject(
        id: String = "r1",
        name: String = "Rule",
        kind: String = "rate_limit",
        action: String = "switch_account",
        cooldown: String = "upstream",
        statuses: List<Int>? = null,
        code: String? = null,
        model: String? = null,
        enabled: Boolean? = null,
        reason: String? = null,
        fallbackSeconds: Long? = null,
        exponential: Boolean? = null,
        fallbackCapSeconds: Long? = null,
        scope: String? = null,
    ): JsonObject = buildJsonObject {
        put("id", id)
        put("name", name)
        put("kind", kind)
        put("action", action)
        put("cooldown", cooldown)
        statuses?.let { put("statuses", JsonArray(it.map { status -> JsonPrimitive(status) })) }
        code?.let { put("code", it) }
        model?.let { put("model", it) }
        enabled?.let { put("enabled", it) }
        reason?.let { put("reason", it) }
        fallbackSeconds?.let { put("fallbackSeconds", it) }
        exponential?.let { put("exponential", it) }
        fallbackCapSeconds?.let { put("fallbackCapSeconds", it) }
        scope?.let { put("scope", it) }
    }

    private fun parseSingleRule(rule: JsonObject): ErrorRule {
        val manifest = providers(provider("demo", "error_rules" to JsonArray(listOf(rule))))
        return ErrorRules.parse(manifest).getValue("demo").rules.single().rule
    }

    private fun errorRule(
        id: String,
        kind: ErrorKind = ErrorKind.RATE_LIMIT,
        extraKinds: List<ErrorKind> = emptyList(),
        code: String = "",
        statuses: List<Int> = emptyList(),
        model: String = "",
        provider: String = "demo",
        enabled: Boolean = true,
        action: ErrorAction = ErrorAction.SWITCH_ACCOUNT,
    ): ErrorRule = ErrorRule(
        id = id,
        name = id,
        kind = kind,
        extraKinds = extraKinds,
        statuses = statuses,
        code = code,
        provider = provider,
        model = model,
        enabled = enabled,
        action = action,
        resends = null,
        intervalSeconds = null,
        cooldown = CooldownMode.UPSTREAM,
        fallbackSeconds = 60,
        exponential = false,
        fallbackCapSeconds = 1800,
        scope = CooldownScope.AUTO,
    )

    private fun pluginRule(id: String, rule: ErrorRule = errorRule(id)): PluginErrorRule =
        PluginErrorRule(rule = rule, pluginRuleId = id.substringAfterLast(':'), reason = "")

    // ---------------------------------------------------------------- parsing: upstream test port

    @Test
    fun parsesAndBoundsErrorSemanticsStrictly() {
        val manyCodes = JsonArray((0 until 80).map { JsonPrimitive("code_$it") })
        val entries = (0 until 40).map { index ->
            buildJsonObject {
                put("semantic", "no_usage_retry")
                put("codes", JsonArray(listOf(JsonPrimitive("entry_$index"))))
            }
        }.toMutableList()
        entries[0] = buildJsonObject {
            put("semantic", "relogin_required")
            put("codes", manyCodes)
        }
        entries[1] = buildJsonObject {
            put("semantic", "unknown_semantic")
            put("codes", JsonArray(listOf(JsonPrimitive("ignored_code"))))
        }
        entries[2] = buildJsonObject {
            put("semantic", "refresh_unconfirmed")
            put("codes", JsonArray(listOf(JsonPrimitive("a".repeat(200)), JsonPrimitive("   "), JsonPrimitive("ok_code"))))
        }

        val declared = ErrorRules.parse(
            providers(
                provider("demo", "error_semantics" to JsonArray(entries)),
                provider(
                    "camel",
                    "errorSemantics" to JsonArray(
                        listOf(
                            buildJsonObject {
                                put("semantic", "account_ineligible")
                                put("codes", JsonArray(listOf(JsonPrimitive("camel_code"))))
                            },
                        ),
                    ),
                ),
            ),
        )

        val demo = declared.getValue("demo")
        assertEquals(31, demo.semantics.size)
        assertEquals(AccountErrorSemantic.RELOGIN_REQUIRED, demo.semantics[0].semantic)
        assertEquals(ErrorRules.MAX_SEMANTIC_CODES_PER_ENTRY, demo.semantics[0].codes.size)
        assertEquals(AccountErrorSemantic.REFRESH_UNCONFIRMED, demo.semantics[1].semantic)
        assertEquals(ErrorRules.MAX_SEMANTIC_CODE_LEN, demo.semantics[1].codes[0].length)
        assertEquals("ok_code", demo.semantics[1].codes[1])

        val camel = declared.getValue("camel")
        assertEquals(1, camel.semantics.size)
        assertEquals(AccountErrorSemantic.ACCOUNT_INELIGIBLE, camel.semantics[0].semantic)
        assertEquals(listOf("camel_code"), camel.semantics[0].codes)
    }

    // ---------------------------------------------------------------- parsing: rules

    @Test
    fun appliesRuleDefaultsAndIgnoresUnsupportedFields() {
        val rule = parseSingleRule(
            json(
                """{"id":"r1","name":" R1 ","kind":"rate_limit","action":"switch_account","cooldown":"upstream","resends":3,"intervalSeconds":9}""",
            ) as JsonObject,
        )

        assertEquals("plugin:demo:r1", rule.id)
        assertEquals("R1", rule.name)
        assertEquals(ErrorKind.RATE_LIMIT, rule.kind)
        assertTrue(rule.extraKinds.isEmpty())
        assertTrue(rule.statuses.isEmpty())
        assertEquals("", rule.code)
        assertEquals("demo", rule.provider)
        assertEquals("", rule.model)
        assertTrue(rule.enabled)
        assertEquals(ErrorAction.SWITCH_ACCOUNT, rule.action)
        assertNull(rule.resends)
        assertNull(rule.intervalSeconds)
        assertEquals(CooldownMode.UPSTREAM, rule.cooldown)
        assertEquals(ErrorRules.DEFAULT_FALLBACK_SECONDS, rule.fallbackSeconds)
        assertFalse(rule.exponential)
        assertEquals(ErrorRules.DEFAULT_FALLBACK_CAP_SECONDS, rule.fallbackCapSeconds)
        assertEquals(CooldownScope.AUTO, rule.scope)

        val item = ErrorRules.parse(
            providers(provider("demo", "error_rules" to JsonArray(listOf(
                json("""{"id":"r1","name":"R1","kind":"rate_limit","action":"switch_account","cooldown":"upstream"}""") as JsonObject,
            )))),
        ).getValue("demo").rules.single()
        assertEquals("r1", item.pluginRuleId)
        assertEquals("", item.reason)
    }

    @Test
    fun acceptsCamelAndSnakeAliasesAndClampsCapToFallback() {
        val parsed = parse(
            """
            [{"id":"demo","error_rules":[
              {"id":"a","name":"A","kind":"transient","action":"retry_then_switch","cooldown":"protection",
               "fallback_seconds":30,"fallback_cap_seconds":5,"statuses":[408,500,200,600]},
              {"id":"b","name":"B","kind":"bad_request","action":"return_error","cooldown":"none",
               "fallbackSeconds":10,"fallbackCapSeconds":20,"enabled":false}
            ]}]
            """.trimIndent(),
        )
        val rules = parsed.getValue("demo").rules.map { it.rule }

        assertEquals(30L, rules[0].fallbackSeconds)
        assertEquals(30L, rules[0].fallbackCapSeconds)
        assertEquals(listOf(408, 500), rules[0].statuses)
        assertEquals(10L, rules[1].fallbackSeconds)
        assertEquals(20L, rules[1].fallbackCapSeconds)
        assertFalse(rules[1].enabled)
    }

    @Test
    fun clampsCooldownBoundsAndFiltersStatuses() {
        val manyStatuses = (400 until 460).toList()
        val rule = parseSingleRule(
            ruleObject(
                id = "r",
                statuses = manyStatuses,
                fallbackSeconds = 0,
                fallbackCapSeconds = 999_999,
            ),
        )
        assertEquals(1L, rule.fallbackSeconds)
        assertEquals(ErrorRules.MAX_COOLDOWN_SECONDS, rule.fallbackCapSeconds)
        assertEquals(ErrorRules.MAX_RULE_STATUSES, rule.statuses.size)
        assertEquals(400, rule.statuses.first())
        assertEquals(449, rule.statuses.last())

        val late = parseSingleRule(ruleObject(id = "late", statuses = manyStatuses, fallbackSeconds = 999_999, fallbackCapSeconds = 1))
        assertEquals(ErrorRules.MAX_COOLDOWN_SECONDS, late.fallbackSeconds)
        assertEquals(ErrorRules.MAX_COOLDOWN_SECONDS, late.fallbackCapSeconds)
    }

    @Test
    fun limitsRulesAfterRawTruncationAndLetsInvalidEntriesConsumeSlots() {
        val rules = ArrayList<JsonElement>()
        rules.add(
            json("""{"id":"bad1","name":"B","kind":"nope","action":"switch_account","cooldown":"upstream"}"""),
        )
        rules.add(
            json("""{"id":"bad2","name":"B","kind":"rate_limit","action":"switch_account","cooldown":"upstream","statuses":["429"]}"""),
        )
        for (index in 0 until 30) {
            rules.add(ruleObject(id = "r$index"))
        }
        rules.add(ruleObject(id = "late"))

        val parsed = ErrorRules.parse(
            providers(provider("demo", "error_rules" to JsonArray(rules))),
        )
        val declared = parsed.getValue("demo").rules
        assertEquals(30, declared.size)
        assertTrue(declared.none { it.pluginRuleId == "late" })
        assertTrue(declared.all { it.pluginRuleId.startsWith("r") })
    }

    @Test
    fun canonicalizesLocalIdsDedupesAndReservesSlotBeforeNameCheck() {
        val parsed = parse(
            """
            [{"id":"  demo  ","error_rules":[
              {"id":"  a b/c@d.e-f_g  ","name":"Mapped","kind":"rate_limit","action":"switch_account","cooldown":"upstream"},
              {"id":"///","name":"Dropped","kind":"rate_limit","action":"switch_account","cooldown":"upstream"},
              {"id":"x","name":"first","kind":"rate_limit","action":"switch_account","cooldown":"upstream"},
              {"id":"x","name":"second","kind":"rate_limit","action":"switch_account","cooldown":"upstream"},
              {"id":"empty","name":"   ","kind":"rate_limit","action":"switch_account","cooldown":"upstream"},
              {"id":"empty","name":"later","kind":"rate_limit","action":"switch_account","cooldown":"upstream"}
            ]}]
            """.trimIndent(),
        )
        val declared = parsed.getValue("demo")
        assertEquals(2, declared.rules.size)
        val mapped = declared.rules[0]
        assertEquals("plugin:demo:abcd.e-f_g", mapped.rule.id)
        // Upstream keeps `plugin_rule_id` as clean_text(id, 64) (trim + strip Cc), while only the
        // full `rule.id` goes through canonical_id's [A-Za-z0-9._-] filter. Preserve that split.
        assertEquals("a b/c@d.e-f_g", mapped.pluginRuleId)
        assertEquals("Mapped", mapped.rule.name)
        assertEquals("first", declared.rules[1].rule.name)

        val longProvider = "p".repeat(110)
        val longManifest = providers(
            provider(longProvider, "error_rules" to JsonArray(listOf(ruleObject(id = "r".repeat(64))))),
        )
        assertFalse(ErrorRules.parse(longManifest).containsKey(longProvider))
    }

    @Test
    fun upgradesLegacySdkBalanceRuleOnlyForExactOldDefaults() {
        fun legacyRule(
            id: String = "balance",
            kind: String = "balance",
            action: String = "switch_account",
            cooldown: String = "upstream",
            fallback: Long = 600,
            exponential: Boolean = false,
            cap: Long = 1800,
            scope: String = "account",
            code: String = "",
            model: String = "",
            statuses: List<Int> = listOf(402),
        ): JsonObject = buildJsonObject {
            put("id", id)
            put("name", "余额不足")
            put("kind", kind)
            put("action", action)
            put("cooldown", cooldown)
            put("fallbackSeconds", fallback)
            put("exponential", exponential)
            put("fallbackCapSeconds", cap)
            put("scope", scope)
            put("code", code)
            put("model", model)
            put("statuses", JsonArray(statuses.map { JsonPrimitive(it) }))
        }

        val base = parseSingleRule(legacyRule())
        assertTrue(base.exponential)
        assertEquals(ErrorRules.LEGACY_SDK_BALANCE_CAP_SECONDS, base.fallbackCapSeconds)
        assertTrue(base.statuses.isEmpty())

        val renamed = parseSingleRule(legacyRule(id = "bal"))
        assertFalse(renamed.exponential)
        assertEquals(1800L, renamed.fallbackCapSeconds)
        assertEquals(listOf(402), renamed.statuses)

        val explicitExponential = parseSingleRule(legacyRule(exponential = true))
        assertTrue(explicitExponential.exponential)
        assertEquals(1800L, explicitExponential.fallbackCapSeconds)

        val scopedAuto = parseSingleRule(legacyRule(scope = "auto"))
        assertFalse(scopedAuto.exponential)

        val extraStatus = parseSingleRule(legacyRule(statuses = listOf(402, 429)))
        assertFalse(extraStatus.exponential)
        assertEquals(listOf(402, 429), extraStatus.statuses)

        val otherFallback = parseSingleRule(legacyRule(fallback = 500))
        assertFalse(otherFallback.exponential)

        val withCode = parseSingleRule(legacyRule(code = "insufficient_balance"))
        assertFalse(withCode.exponential)

        // 动作归一化发生在旧规则识别之前：balance + refresh_then_switch 先降级为 switch_account。
        val refreshAction = parseSingleRule(legacyRule(action = "refresh_then_switch"))
        assertEquals(ErrorAction.SWITCH_ACCOUNT, refreshAction.action)
        assertTrue(refreshAction.exponential)
        assertTrue(refreshAction.statuses.isEmpty())
    }

    @Test
    fun normalizesRefreshThenSwitchForNonAuthKinds() {
        val rate = parseSingleRule(ruleObject(id = "rate", kind = "rate_limit", action = "refresh_then_switch"))
        val quota = parseSingleRule(ruleObject(id = "quota", kind = "quota", action = "refresh_then_switch"))
        val auth = parseSingleRule(ruleObject(id = "auth", kind = "auth", action = "refresh_then_switch"))

        assertEquals(ErrorAction.SWITCH_ACCOUNT, rate.action)
        assertEquals(ErrorAction.SWITCH_ACCOUNT, quota.action)
        assertEquals(ErrorAction.REFRESH_THEN_SWITCH, auth.action)
    }

    // ---------------------------------------------------------------- parsing: malformed entries

    @Test
    fun skipsMalformedRulesWithoutAffectingSiblings() {
        val rules = ArrayList<JsonElement>()
        rules.add(json("""{"id":"missing-kind","name":"N","action":"switch_account","cooldown":"upstream"}"""))
        rules.add(json("""{"id":"bad-action","name":"N","kind":"rate_limit","action":"explode","cooldown":"upstream"}"""))
        rules.add(json("""{"id":"bad-status","name":"N","kind":"rate_limit","action":"switch_account","cooldown":"upstream","statuses":[70000]}"""))
        rules.add(json("""{"id":"bad-enabled","name":"N","kind":"rate_limit","action":"switch_account","cooldown":"upstream","enabled":"true"}"""))
        rules.add(
            json(
                """{"id":"dup-alias","name":"N","kind":"rate_limit","action":"switch_account","cooldown":"upstream","fallbackSeconds":10,"fallback_seconds":20}""",
            ),
        )
        rules.add(json("""{"id":12,"name":"N","kind":"rate_limit","action":"switch_account","cooldown":"upstream"}"""))
        rules.add(json("""{"id":"bad-name","name":5,"kind":"rate_limit","action":"switch_account","cooldown":"upstream"}"""))
        rules.add(json("""{"id":"bad-scope","name":"N","kind":"rate_limit","action":"switch_account","cooldown":"upstream","scope":"global"}"""))
        rules.add(json("""{"id":"bad-cooldown","name":"N","kind":"rate_limit","action":"switch_account","cooldown":"forever"}"""))
        rules.add(json("""{"id":"valid","name":"V","kind":"rate_limit","action":"switch_account","cooldown":"upstream"}"""))

        val declared = ErrorRules.parse(
            providers(provider("demo", "error_rules" to JsonArray(rules))),
        ).getValue("demo")
        assertEquals(1, declared.rules.size)
        assertEquals("plugin:demo:valid", declared.rules.single().rule.id)
    }

    @Test
    fun boundsClassificationsAndSkipsInvalidEntries() {
        val classifications = JsonArray(
            listOf(
                json("""{"kind":"rate_limit","statuses":[]}"""),
                json("""{"kind":"quota","statuses":[429,200,600,599]}"""),
                json("""{"kind":"nope","statuses":[429]}"""),
                json("""{"kind":"auth","statuses":[401],"scope":"account","hard_stop":true}"""),
                json("""{"kind":"auth","statuses":[401],"hardStop":true,"hard_stop":false}"""),
                json("""{"kind":"auth","statuses":"401"}"""),
                json("""{"kind":"transient","codes":["a",2]}"""),
                json("""{"kind":"transient","codes":["   ","x"]}"""),
                json(
                    """{"kind":"bad_request","statuses":${(400 until 440).joinToString(",", "[", "]")},"codes":${(0 until 70).joinToString(",", "[", "]") { "\"c$it\"" }}}""",
                ),
            ),
        )
        val declared = ErrorRules.parse(
            providers(provider("demo", "error_classifications" to classifications)),
        ).getValue("demo")

        assertEquals(4, declared.classifications.size)
        assertEquals(listOf(429, 599), declared.classifications[0].statuses)
        assertEquals(ErrorKind.AUTH, declared.classifications[1].kind)
        assertEquals(CooldownScope.ACCOUNT, declared.classifications[1].scope)
        assertTrue(declared.classifications[1].hardStop)
        assertEquals(listOf("x"), declared.classifications[2].codes)
        assertEquals(ErrorRules.MAX_CLASSIFICATION_STATUSES, declared.classifications[3].statuses.size)
        assertEquals(ErrorRules.MAX_CLASSIFICATION_CODES, declared.classifications[3].codes.size)
    }

    @Test
    fun boundsSemanticsByUtf8BytesAndStrictValues() {
        val longAscii = "a".repeat(200)
        val chinese42 = "中".repeat(42)
        val chinese43 = "中".repeat(43)
        val chinese200 = "中".repeat(200)

        val declared = ErrorRules.parse(
            providers(
                provider(
                    "demo",
                    "error_semantics" to JsonArray(
                        listOf(
                            json("""{"semantic":"unknown_semantic","codes":["x"]}"""),
                            json("""{"semantic":"relogin_required","codes":"x"}"""),
                            json("""{"semantic":"relogin_required","codes":["   "]}"""),
                            json("""{"semantic":"no_usage_retry","codes":["$chinese200"]}"""),
                            json("""{"semantic":"no_usage_retry","codes":["$longAscii"]}"""),
                            json("""{"semantic":"no_usage_retry","codes":["$chinese42","$chinese43"]}"""),
                        ),
                    ),
                ),
            ),
        ).getValue("demo")

        assertEquals(2, declared.semantics.size)
        assertEquals(ErrorRules.MAX_SEMANTIC_CODE_LEN, declared.semantics[0].codes.single().length)
        assertEquals(listOf(chinese42), declared.semantics[1].codes)
    }

    // ---------------------------------------------------------------- provider table

    @Test
    fun honorsProviderKeyPrecedenceAndDuplicateProviderSemantics() {
        assertTrue(ErrorRules.parse(JsonPrimitive("not-an-array")).isEmpty())

        val blocked = ErrorRules.parse(
            providers(
                buildJsonObject {
                    put("id", "p")
                    put("error_rules", kotlinx.serialization.json.JsonNull)
                    put("errorRules", JsonArray(listOf(ruleObject(id = "camel"))))
                },
            ),
        )
        assertTrue(blocked.isEmpty())

        val snakeWins = ErrorRules.parse(
            providers(
                buildJsonObject {
                    put("id", "p")
                    put("error_rules", JsonArray(listOf(ruleObject(id = "snake"))))
                    put("errorRules", JsonArray(listOf(ruleObject(id = "camel"))))
                },
            ),
        )
        assertEquals("plugin:p:snake", snakeWins.getValue("p").rules.single().rule.id)

        val trimmed = ErrorRules.parse(
            providers(provider("  demo  ", "error_rules" to JsonArray(listOf(ruleObject())))),
        )
        assertEquals(setOf("demo"), trimmed.keys)

        val retained = parse(
            """
            [{"id":"demo","error_rules":[{"id":"one","name":"One","kind":"rate_limit","action":"switch_account","cooldown":"upstream"}]},
             {"id":"demo","error_rules":[]}]
            """.trimIndent(),
        )
        assertEquals("plugin:demo:one", retained.getValue("demo").rules.single().rule.id)

        val overwritten = parse(
            """
            [{"id":"demo","error_rules":[{"id":"one","name":"One","kind":"rate_limit","action":"switch_account","cooldown":"upstream"}]},
             {"id":"demo","error_rules":[{"id":"two","name":"Two","kind":"rate_limit","action":"switch_account","cooldown":"upstream"}]}]
            """.trimIndent(),
        )
        assertEquals("plugin:demo:two", overwritten.getValue("demo").rules.single().rule.id)

        val skippedIds = parse(
            """
            [{"id":12,"error_rules":[{"id":"r","name":"R","kind":"rate_limit","action":"switch_account","cooldown":"upstream"}]},
             {"id":"${"i".repeat(129)}","error_rules":[{"id":"r","name":"R","kind":"rate_limit","action":"switch_account","cooldown":"upstream"}]}]
            """.trimIndent(),
        )
        assertTrue(skippedIds.isEmpty())

        val ordered = ErrorRules.parse(
            providers(
                provider("b", "error_semantics" to JsonArray(listOf(json("""{"semantic":"relogin_required","codes":["b"]}""") as JsonObject))),
                provider("a", "error_semantics" to JsonArray(listOf(json("""{"semantic":"relogin_required","codes":["a"]}""") as JsonObject))),
                provider("ä", "error_semantics" to JsonArray(listOf(json("""{"semantic":"relogin_required","codes":["u"]}""") as JsonObject))),
            ),
        )
        assertEquals(listOf("a", "b", "ä"), ordered.keys.toList())
    }

    // ---------------------------------------------------------------- semantics lookup

    @Test
    fun semanticLookupIsProviderScopedExactAndDeterministic() {
        val declared = parse(
            """
            [{"id":"demo","error_semantics":[
                {"semantic":"relogin_required","codes":["x"]},
                {"semantic":"no_usage_retry","codes":["x","y"]},
                {"semantic":"relogin_required","codes":["quota_exhausted"]}
             ]},
             {"id":"alpha","error_semantics":[{"semantic":"no_usage_retry","codes":["x"]}]}]
            """.trimIndent(),
        )

        assertEquals(AccountErrorSemantic.RELOGIN_REQUIRED, ErrorRules.semanticFor(declared, "demo", "x"))
        assertEquals(AccountErrorSemantic.NO_USAGE_RETRY, ErrorRules.semanticFor(declared, "demo", "y"))
        assertNull(ErrorRules.semanticFor(declared, "demo", "X"))
        assertNull(ErrorRules.semanticFor(declared, "demo", " x "))
        assertNull(ErrorRules.semanticFor(declared, "", "x"))
        assertNull(ErrorRules.semanticFor(declared, "unknown", "x"))

        // 排序表按 UTF-8 顺序遍历：alpha 先于 demo。
        assertEquals(AccountErrorSemantic.NO_USAGE_RETRY, ErrorRules.semanticForAny(declared, "x"))
        assertEquals(AccountErrorSemantic.NO_USAGE_RETRY, ErrorRules.semanticForAny(declared, "y"))
        assertNull(ErrorRules.semanticForAny(declared, ""))
        assertNull(ErrorRules.semanticForAny(declared, " X "))

        val lookup = ErrorRules.declaredSemanticLookup(declared)
        assertEquals(AccountErrorSemantic.RELOGIN_REQUIRED, lookup("demo", "x"))
        assertEquals(AccountErrorSemantic.NO_USAGE_RETRY, lookup(null, "y"))
        assertNull(lookup("unknown", "x"))

        // 与既有 AccountErrorSemantics 的四级优先级接线：通用标准码优先于插件声明。
        assertEquals(
            AccountErrorSemantic.QUOTA_EXHAUSTED,
            AccountErrorSemantics.semanticForCode("demo", "quota_exhausted", lookup),
        )
        assertEquals(
            AccountErrorSemantic.RELOGIN_REQUIRED,
            AccountErrorSemantics.semanticForCode("demo", "x", lookup),
        )
        assertEquals(
            AccountErrorSemantic.NO_USAGE_RETRY,
            AccountErrorSemantics.semanticForCode(null, "y", lookup),
        )
    }

    @Test
    fun forProviderAndAllRulesUseParsedTable() {
        val declared = parse(
            """
            [{"id":"b","error_rules":[{"id":"b1","name":"B","kind":"rate_limit","action":"switch_account","cooldown":"upstream"}]},
             {"id":"a","error_rules":[{"id":"a1","name":"A","kind":"rate_limit","action":"switch_account","cooldown":"upstream"}]}]
            """.trimIndent(),
        )

        assertEquals(DeclaredErrorPolicy.EMPTY, ErrorRules.forProvider(declared, "missing"))
        assertEquals("plugin:a:a1", ErrorRules.forProvider(declared, "a").rules.single().rule.id)
        assertEquals(
            listOf("plugin:a:a1", "plugin:b:b1"),
            ErrorRules.allProviderRules(declared).map { it.rule.id },
        )
    }

    // ---------------------------------------------------------------- classification / candidate codes

    @Test
    fun classificationMatcherPrefersSpecificityThenDeclarationOrder() {
        val broad = PluginErrorClassification(ErrorKind.RATE_LIMIT, statuses = listOf(429))
        val codeOnly = PluginErrorClassification(ErrorKind.QUOTA, codes = listOf("x"))
        val both = PluginErrorClassification(ErrorKind.BALANCE, statuses = listOf(429), codes = listOf("x"))
        val tie = PluginErrorClassification(ErrorKind.CONTENT, statuses = listOf(429), codes = listOf("x"))

        assertEquals(both, ErrorRules.matchClassification(listOf(broad, codeOnly, both), 429, listOf("x")))
        assertEquals(both, ErrorRules.matchClassification(listOf(both, tie), 429, listOf("x")))
        assertEquals(codeOnly, ErrorRules.matchClassification(listOf(broad, codeOnly), 429, listOf("x")))
        assertEquals(broad, ErrorRules.matchClassification(listOf(broad), 429, listOf("other")))
        assertNull(ErrorRules.matchClassification(listOf(broad, codeOnly), 500, listOf("y")))
        assertEquals(codeOnly, ErrorRules.matchClassification(listOf(codeOnly), 500, listOf("y", "x")))
    }

    @Test
    fun candidateCodesFollowsUpstreamKeyAndContainerOrder() {
        val body = buildJsonObject {
            put("code", "top_code")
            put("type", "top_type")
            put(
                "error",
                buildJsonObject {
                    put("provider_code", "pc")
                    put("code", "err_code")
                    put("type", "err_type")
                    put("upstreamCode", 6004)
                    put("upstream_code", "-7")
                },
            )
            put("detail", buildJsonObject { put("code", "detail_code") })
        }

        assertEquals(
            listOf("pc", "top_code", "err_code", "detail_code", "6004", "-7", "top_type", "err_type"),
            ErrorRules.candidateCodes(body),
        )
        assertEquals("pc", ErrorRules.machineCode(body))

        val deduped = buildJsonObject {
            put("code", "same")
            put("error", buildJsonObject { put("code", "same") })
        }
        assertEquals(listOf("same"), ErrorRules.candidateCodes(deduped))

        val invalid = buildJsonObject {
            put("code", "")
            put("providerCode", "a".repeat(300))
            put("upstreamCode", 1.5)
            put("type", "bad\u0001code")
            put("error", "not-an-object")
            put("detail", JsonArray(listOf(JsonPrimitive("x"))))
        }
        assertTrue(ErrorRules.candidateCodes(invalid).isEmpty())
        assertEquals("", ErrorRules.machineCode(invalid))
        assertEquals(emptyList<String>(), ErrorRules.candidateCodes(JsonPrimitive("body")))
    }

    // ---------------------------------------------------------------- declared rule matching

    @Test
    fun selectDeclaredRuleHonorsOverridesExclusionsAndSpecificity() {
        val broad = pluginRule("plugin:demo:broad", errorRule("plugin:demo:broad"))
        val specific = pluginRule("plugin:demo:specific", errorRule("plugin:demo:specific", code = "x", statuses = listOf(429)))
        val modelSpecific = pluginRule(
            "plugin:demo:model",
            errorRule("plugin:demo:model", code = "x", statuses = listOf(429), model = "m"),
        )
        val disabled = pluginRule(
            "plugin:demo:disabled",
            errorRule("plugin:demo:disabled", code = "x", statuses = listOf(429), enabled = false),
        )
        val rules = listOf(broad, specific, modelSpecific, disabled)

        assertEquals(
            "plugin:demo:model",
            ErrorRules.selectDeclaredRule(rules, emptyList(), ErrorKind.RATE_LIMIT, 429, listOf("x"), "demo", "m")?.rule?.id,
        )
        assertEquals(
            "plugin:demo:specific",
            ErrorRules.selectDeclaredRule(rules, emptyList(), ErrorKind.RATE_LIMIT, 429, listOf("x"), "demo", "other")?.rule?.id,
        )
        assertEquals(
            "plugin:demo:broad",
            ErrorRules.selectDeclaredRule(rules, emptyList(), ErrorKind.RATE_LIMIT, 500, emptyList(), "demo", "")?.rule?.id,
        )
        assertNull(ErrorRules.selectDeclaredRule(rules, emptyList(), ErrorKind.AUTH, 401, emptyList(), "demo", ""))

        val kindOverride = errorRule("custom", kind = ErrorKind.QUOTA)
        val selectedOverride = ErrorRules.selectDeclaredRule(
            rules,
            listOf(kindOverride),
            ErrorKind.RATE_LIMIT,
            429,
            listOf("x"),
            "demo",
            "m",
        )
        assertEquals("plugin:demo:model", selectedOverride?.rule?.id)

        val excludedById = errorRule("plugin:demo:model", kind = ErrorKind.RATE_LIMIT)
        val byId = ErrorRules.selectDeclaredRule(rules, listOf(excludedById), ErrorKind.RATE_LIMIT, 429, listOf("x"), "demo", "m")
        assertEquals(RuleSource.OVERRIDE, byId?.source)
        assertEquals("plugin:demo:model", byId?.rule?.id)

        val excludedByPluginId = errorRule("model", kind = ErrorKind.QUOTA, provider = "demo")
        val byPluginId = ErrorRules.selectDeclaredRule(
            rules,
            listOf(excludedByPluginId),
            ErrorKind.RATE_LIMIT,
            429,
            listOf("x"),
            "demo",
            "m",
        )
        assertEquals("plugin:demo:specific", byPluginId?.rule?.id)

        val providerOverride = errorRule("custom", kind = ErrorKind.RATE_LIMIT, provider = "*")
        val fromProvider = ErrorRules.selectDeclaredRule(
            rules,
            listOf(providerOverride),
            ErrorKind.RATE_LIMIT,
            429,
            listOf("x"),
            "demo",
            "m",
        )
        assertEquals(RuleSource.OVERRIDE, fromProvider?.source)
        assertEquals("custom", fromProvider?.rule?.id)

        val extraKindRule = pluginRule(
            "plugin:demo:extra",
            errorRule("plugin:demo:extra", kind = ErrorKind.RATE_LIMIT, extraKinds = listOf(ErrorKind.QUOTA)),
        )
        assertEquals(
            "plugin:demo:extra",
            ErrorRules.selectDeclaredRule(listOf(extraKindRule), emptyList(), ErrorKind.QUOTA, 429, emptyList(), "demo", "")?.rule?.id,
        )
    }

    @Test
    fun inferDeclaredExceptionKindUsesProviderExactRulesWithConditions() {
        val broad = pluginRule("plugin:demo:broad", errorRule("plugin:demo:broad"))
        val codeOnly = pluginRule(
            "plugin:demo:code",
            errorRule("plugin:demo:code", kind = ErrorKind.BALANCE, code = "x"),
        )
        val otherProvider = pluginRule(
            "plugin:other:code",
            errorRule("plugin:other:code", kind = ErrorKind.BALANCE, code = "x", provider = "other"),
        )
        val disabled = pluginRule(
            "plugin:demo:disabled",
            errorRule("plugin:demo:disabled", kind = ErrorKind.BALANCE, code = "x", enabled = false),
        )
        val rules = listOf(broad, codeOnly, otherProvider, disabled)

        assertEquals(
            ErrorKind.BALANCE,
            ErrorRules.inferDeclaredExceptionKind(rules, emptyList(), 400, listOf("x"), "demo", ""),
        )
        assertNull(ErrorRules.inferDeclaredExceptionKind(rules, emptyList(), 400, listOf("y"), "demo", ""))
        assertEquals(
            ErrorKind.BALANCE,
            ErrorRules.inferDeclaredExceptionKind(rules, emptyList(), 400, listOf("x"), "other", ""),
        )
        assertNull(ErrorRules.inferDeclaredExceptionKind(rules, emptyList(), 400, listOf("x"), "unknown", ""))
        assertNull(ErrorRules.inferDeclaredExceptionKind(listOf(broad), emptyList(), 400, listOf("x"), "demo", ""))

        val override = errorRule("custom", kind = ErrorKind.QUOTA, statuses = listOf(402), provider = "demo")
        assertEquals(
            ErrorKind.QUOTA,
            ErrorRules.inferDeclaredExceptionKind(rules, listOf(override), 402, emptyList(), "demo", ""),
        )

        val wrongProviderOverride = errorRule("custom", kind = ErrorKind.QUOTA, statuses = listOf(402), provider = "*")
        assertEquals(
            ErrorKind.BALANCE,
            ErrorRules.inferDeclaredExceptionKind(
                listOf(codeOnly),
                listOf(wrongProviderOverride),
                402,
                listOf("x"),
                "demo",
                "",
            ),
        )
    }

    // ---------------------------------------------------------------- text helpers

    @Test
    fun cleanTextTrimsFiltersControlsAndCountsCodePoints() {
        assertEquals("hi there", ErrorRules.cleanText("  hi\u0007 there  ", 100))
        assertEquals("hi", ErrorRules.cleanText("\u0001hi", 100))
        assertEquals("ab", ErrorRules.cleanText("\u0001a\u0002b", 2))
        assertEquals("😀😀", ErrorRules.cleanText("😀😀😀", 2))
        assertEquals("😀", ErrorRules.cleanText(" 😀 ", 10))
        assertEquals(ErrorRules.MAX_RULE_REASON_LEN, ErrorRules.cleanText("x".repeat(300), ErrorRules.MAX_RULE_REASON_LEN).length)
        assertEquals("", ErrorRules.cleanText("   ", 10))
        assertEquals("", ErrorRules.cleanText("abc", 0))
    }

    @Test
    fun canonicalIdFiltersCharactersAndEnforcesByteLimit() {
        assertEquals("plugin:demo:abcd.e-f_g", ErrorRules.canonicalId("demo", "  a b/c@d.e-f_g  "))
        assertEquals("plugin:demo:" + "a".repeat(64), ErrorRules.canonicalId("demo", "a".repeat(70)))
        assertNull(ErrorRules.canonicalId("demo", "///"))
        assertNull(ErrorRules.canonicalId("demo", "   "))
        assertNull(ErrorRules.canonicalId("p".repeat(110), "r".repeat(64)))
        assertNotNull(ErrorRules.canonicalId("p".repeat(50), "r".repeat(64)))
    }

    @Test
    fun parseManifestTreatsInvalidJsonAsNoDeclarations() {
        assertTrue(ErrorRules.parseManifest("{not json").isEmpty())
        assertEquals(
            setOf("demo"),
            ErrorRules.parseManifest(
                """[{"id":"demo","error_semantics":[{"semantic":"relogin_required","codes":["x"]}]}]""",
            ).keys,
        )
    }
}
