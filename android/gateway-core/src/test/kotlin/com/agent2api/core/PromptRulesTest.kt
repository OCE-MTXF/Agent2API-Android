package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

// U11 纯规则测试：不启动 Gradle、不依赖 Android/Room/HTTP。
class PromptRulesTest {

    private val noRead: (String) -> String = { path -> throw AssertionError("unexpected file read: $path") }

    private fun reader(files: Map<String, String>): (String) -> String =
        { path -> files[path] ?: throw IOException("missing: $path") }

    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    @Suppress("UNCHECKED_CAST")
    private fun <T> expectOk(outcome: PromptRules.Outcome<T>): T {
        if (outcome is PromptRules.Outcome.Ok<*>) return outcome.value as T
        throw AssertionError("expected Ok, got $outcome")
    }

    private fun expectErr(outcome: PromptRules.Outcome<*>): PromptRules.Outcome.Err {
        if (outcome is PromptRules.Outcome.Err) return outcome
        throw AssertionError("expected Err, got $outcome")
    }

    private fun condition(
        id: String = "c1",
        field: PromptRules.Field = PromptRules.Field.Model,
        op: PromptRules.Operator = PromptRules.Operator.Is,
        values: List<String> = listOf("deepseek-v4"),
    ): PromptRules.Condition = PromptRules.Condition(id, field, op, values)

    private fun rule(
        id: String = "r1",
        name: String = "rule",
        enabled: Boolean = true,
        logic: PromptRules.Logic = PromptRules.Logic.All,
        conditions: List<PromptRules.Condition> = listOf(condition()),
        mode: PromptRules.PromptMode = PromptRules.PromptMode.Custom,
        file: String = "",
        text: String = "",
    ): PromptRules.Rule = PromptRules.Rule(id, name, enabled, logic, conditions, mode, file, text)

    private fun compile(condition: PromptRules.Condition): PromptRules.Matcher =
        PromptRules.Matcher.compile(condition).getOrThrow()

    private fun compiledRule(rule: PromptRules.Rule): PromptRules.CompiledRule {
        val prompt = PromptRules.ProviderPrompt(
            mode = rule.mode,
            file = rule.file.takeIf { it.isNotBlank() },
            inline = rule.text.takeIf { it.isNotBlank() },
            text = rule.text,
            source = if (rule.text.isNotBlank()) PromptRules.PromptSource.Inline else PromptRules.PromptSource.None,
            fileError = null,
        )
        return PromptRules.CompiledRule(rule, prompt, rule.conditions.map { compile(it) })
    }

    private fun emptySettings(): PromptRules.PromptSettings = PromptRules.promptFrom(emptyMap(), noRead)

    // ------------------------------------------------------------------
    // 枚举 / 行数 / 常量
    // ------------------------------------------------------------------

    @Test
    fun modeParseTrimsAndDefaultsEmpty() {
        assertEquals(PromptRules.PromptMode.Passthrough, PromptRules.PromptMode.parse(null))
        assertEquals(PromptRules.PromptMode.Passthrough, PromptRules.PromptMode.parse("  "))
        assertEquals(PromptRules.PromptMode.Custom, PromptRules.PromptMode.parse(" CUSTOM "))
        assertEquals(PromptRules.PromptMode.Append, PromptRules.PromptMode.parse("Append"))
        assertNull(PromptRules.PromptMode.parse("replace"))
        assertEquals("passthrough", PromptRules.PromptMode.Passthrough.wire)
        assertFalse(PromptRules.PromptMode.Custom.degradable())
        assertTrue(PromptRules.PromptMode.Passthrough.degradable())
        assertTrue(PromptRules.PromptMode.Append.degradable())
        assertEquals("透传客户端 system", PromptRules.PromptMode.Passthrough.label)
    }

    @Test
    fun enumsExposeUpstreamWireValues() {
        assertEquals("upstream_model", PromptRules.Field.UpstreamModel.wire)
        assertTrue(PromptRules.Field.Model.isModel())
        assertTrue(PromptRules.Field.UpstreamModel.isModel())
        assertFalse(PromptRules.Field.Provider.isModel())
        assertEquals("not_contains", PromptRules.Operator.NotContains.wire)
        assertEquals("any", PromptRules.Logic.Any.wire)
        assertEquals(PromptRules.Logic.All, PromptRules.Logic.parse("all"))
        assertNull(PromptRules.Logic.parse("some"))
        assertEquals("inline", PromptRules.PromptSource.Inline.wire)
        assertEquals("界面里编辑的提示词", PromptRules.PromptSource.Inline.label)
    }

    @Test
    fun lineCountMatchesRustLines() {
        assertEquals(0, PromptRules.lineCount(""))
        assertEquals(1, PromptRules.lineCount("a"))
        assertEquals(1, PromptRules.lineCount("a\n"))
        assertEquals(1, PromptRules.lineCount("a\r\n"))
        assertEquals(2, PromptRules.lineCount("a\n\n"))
        assertEquals(2, PromptRules.lineCount("a\nb"))
        assertEquals(3, PromptRules.lineCount("\n\n\n"))
    }

    @Test
    fun builtInAndDegradedPromptsAreExact() {
        assertTrue(PromptRules.DEGRADED_PROMPT.startsWith("You are a helpful AI assistant."))
        assertTrue(PromptRules.BUILT_IN_PROMPT.startsWith("You are a helpful coding assistant working inside"))
        assertTrue(PromptRules.BUILT_IN_PROMPT.contains("never claim to have run something you did not actually run"))
        assertTrue(PromptRules.BUILT_IN_PROMPT.endsWith("without explicit confirmation from the user."))
    }

    // ------------------------------------------------------------------
    // validateContent / validateRules
    // ------------------------------------------------------------------

    @Test
    fun validateContentChecksTextBytesAndFilePath() {
        assertNull(PromptRules.validateContent(PromptRules.Content()))
        assertNull(PromptRules.validateContent(PromptRules.Content(text = "中".repeat(300_000))))
        assertEquals(
            "提示词正文不能超过 1 MiB",
            PromptRules.validateContent(PromptRules.Content(text = "x".repeat(1024 * 1024 + 1))),
        )
        assertEquals(
            "提示词文件路径无效或过长",
            PromptRules.validateContent(PromptRules.Content(file = "x".repeat(4097))),
        )
        assertEquals(
            "提示词文件路径无效或过长",
            PromptRules.validateContent(PromptRules.Content(file = "/tmp/a\nb")),
        )
    }

    @Test
    fun validateRulesAcceptsMinimalRule() {
        assertNull(PromptRules.validateRules(listOf(rule())))
        assertNull(PromptRules.validateRules(emptyList()))
    }

    @Test
    fun validateRulesEnforcesRuleCountAndIds() {
        val many = (0 until 201).map { rule(id = "r$it", name = "n") }
        assertEquals("最多允许 200 条提示词规则", PromptRules.validateRules(many))
        assertEquals("提示词规则标识无效或重复", PromptRules.validateRules(listOf(rule(id = "bad id"))))
        assertEquals("提示词规则标识无效或重复", PromptRules.validateRules(listOf(rule(id = "bad/Id"))))
        assertEquals("提示词规则标识无效或重复", PromptRules.validateRules(listOf(rule(id = "汉"))))
        assertEquals("提示词规则标识无效或重复", PromptRules.validateRules(listOf(rule(id = "r".repeat(129)))))
        assertEquals(
            "提示词规则标识无效或重复",
            PromptRules.validateRules(listOf(rule(id = "r1"), rule(id = "r1"))),
        )
    }

    @Test
    fun validateRulesEnforcesNamesAndConditions() {
        assertEquals(
            "规则名称最长 80 个字符，不能包含换行等控制字符",
            PromptRules.validateRules(listOf(rule(name = "n".repeat(81)))),
        )
        assertEquals(
            "规则名称最长 80 个字符，不能包含换行等控制字符",
            PromptRules.validateRules(listOf(rule(name = "bad\nname"))),
        )
        val conditions = (0 until 33).map { condition(id = "c$it") }
        assertEquals("每条规则最多允许 32 个条件", PromptRules.validateRules(listOf(rule(conditions = conditions))))
        assertEquals(
            "条件标识无效或重复",
            PromptRules.validateRules(listOf(rule(conditions = listOf(condition(), condition())))),
        )
        assertEquals(
            "提供商和客户端条件只能使用「是 / 不是」",
            PromptRules.validateRules(
                listOf(rule(conditions = listOf(condition(field = PromptRules.Field.Provider, op = PromptRules.Operator.Contains)))),
            ),
        )
    }

    @Test
    fun validateRulesEnforcesValues() {
        assertEquals(
            "条件值数量超过上限",
            PromptRules.validateRules(listOf(rule(conditions = listOf(condition(values = listOf("a", "b")))))),
        )
        val providerValues = (0 until 101).map { "p$it" }
        assertEquals(
            "条件值数量超过上限",
            PromptRules.validateRules(
                listOf(rule(conditions = listOf(condition(field = PromptRules.Field.Provider, values = providerValues)))),
            ),
        )
        assertEquals(
            "条件值不能为空、重复或含控制字符，最长 256 个字符",
            PromptRules.validateRules(listOf(rule(conditions = listOf(condition(values = listOf(" a")))))),
        )
        assertEquals(
            "条件值不能为空、重复或含控制字符，最长 256 个字符",
            PromptRules.validateRules(listOf(rule(conditions = listOf(condition(values = listOf("")))))),
        )
        assertEquals(
            "条件值不能为空、重复或含控制字符，最长 256 个字符",
            PromptRules.validateRules(listOf(rule(conditions = listOf(condition(values = listOf("x".repeat(257))))))),
        )
        assertEquals(
            "条件值不能为空、重复或含控制字符，最长 256 个字符",
            PromptRules.validateRules(
                listOf(rule(conditions = listOf(condition(field = PromptRules.Field.Provider, values = listOf("p", "p"))))),
            ),
        )
        assertEquals(
            "提供商或客户端标识无效",
            PromptRules.validateRules(
                listOf(rule(conditions = listOf(condition(field = PromptRules.Field.Client, values = listOf("bad client"))))),
            ),
        )
    }

    @Test
    fun validateRulesRejectsInvalidRegex() {
        val error = PromptRules.validateRules(
            listOf(rule(conditions = listOf(condition(op = PromptRules.Operator.Regex, values = listOf("("))))),
        )
        assertTrue(error != null && error.startsWith("模型匹配表达式无效："))
    }

    // ------------------------------------------------------------------
    // Matcher
    // ------------------------------------------------------------------

    @Test
    fun matcherProviderIsIsNotAndEmptyActual() {
        val isMatcher = compile(condition(field = PromptRules.Field.Provider, values = listOf("ZCode")))
        assertTrue(isMatcher.matches("zcode", "", "", ""))
        assertFalse(isMatcher.matches("other", "", "", ""))
        assertFalse(isMatcher.matches("", "", "", ""))
        val isNot = compile(
            condition(field = PromptRules.Field.Provider, op = PromptRules.Operator.IsNot, values = listOf("zcode")),
        )
        assertFalse(isNot.matches("ZCODE", "", "", ""))
        assertTrue(isNot.matches("other", "", "", ""))
        assertFalse(isNot.matches("", "", "", ""))
    }

    @Test
    fun matcherModelOperators() {
        val actual = "DeepSeek-V4.1-Flash"
        assertTrue(compile(condition(values = listOf("deepseek-v4.1-flash"))).matches("", "", actual, ""))
        assertFalse(
            compile(condition(op = PromptRules.Operator.IsNot, values = listOf("deepseek-v4.1-flash")))
                .matches("", "", actual, ""),
        )
        assertTrue(compile(condition(op = PromptRules.Operator.Contains, values = listOf("V4.1"))).matches("", "", actual, ""))
        assertFalse(
            compile(condition(op = PromptRules.Operator.NotContains, values = listOf("v4.1")))
                .matches("", "", actual, ""),
        )
        assertFalse(compile(condition(values = listOf(""))).matches("", "", actual, ""))
    }

    @Test
    fun matcherModelUsesOnlyFirstValue() {
        val matcher = compile(condition(values = listOf("deepseek-v4", "other")))
        assertTrue(matcher.matches("", "", "DeepSeek-V4", ""))
        assertFalse(matcher.matches("", "", "other", ""))
    }

    @Test
    fun matcherGlobIsAnchoredAndCaseInsensitive() {
        val glob = compile(condition(op = PromptRules.Operator.Glob, values = listOf("deepseek-*-flash*")))
        assertTrue(glob.matches("", "", "DeepSeek-V4-Flash-1214", ""))
        assertFalse(glob.matches("", "", "x-deepseek-v4-flash", ""))
        val question = compile(condition(op = PromptRules.Operator.Glob, values = listOf("a?c")))
        assertTrue(question.matches("", "", "ABC", ""))
        assertFalse(question.matches("", "", "AC", ""))
    }

    @Test
    fun matcherRegexUsesSearchSemantics() {
        val anchored = compile(condition(op = PromptRules.Operator.Regex, values = listOf("""^deepseek-v4\.1""")))
        assertTrue(anchored.matches("", "", "DeepSeek-V4.1-Flash", ""))
        assertFalse(anchored.matches("", "", "x-DeepSeek-V4.1", ""))
        val search = compile(condition(op = PromptRules.Operator.Regex, values = listOf("flash")))
        assertTrue(search.matches("", "", "x-flash-y", ""))
    }

    @Test
    fun matcherNonModelWithOtherOperatorBehavesAsIs() {
        val matcher = compile(
            condition(field = PromptRules.Field.Provider, op = PromptRules.Operator.Contains, values = listOf("p")),
        )
        assertTrue(matcher.matches("P", "", "", ""))
        assertFalse(matcher.matches("q", "", "", ""))
    }

    // ------------------------------------------------------------------
    // CompiledRule / PromptPlan
    // ------------------------------------------------------------------

    @Test
    fun compiledRuleHonoursEnabledConditionsAndLogic() {
        val all = compiledRule(rule(conditions = listOf(condition(id = "c1"), condition(id = "c2", values = listOf("deepseek-v4")))))
        assertTrue(all.matches("p", "c", "deepseek-v4", ""))
        assertFalse(compiledRule(rule(enabled = false)).matches("p", "c", "deepseek-v4", ""))
        assertFalse(compiledRule(rule(conditions = emptyList())).matches("p", "c", "deepseek-v4", ""))
        val any = compiledRule(
            rule(
                logic = PromptRules.Logic.Any,
                conditions = listOf(condition(id = "c1", values = listOf("a")), condition(id = "c2", values = listOf("deepseek-v4"))),
            ),
        )
        assertTrue(any.matches("p", "c", "deepseek-v4", ""))
    }

    @Test
    fun planPrefersRuleThenProviderThenDefault() {
        val providerPrompt = PromptRules.ProviderPrompt(
            PromptRules.PromptMode.Custom, null, "provider", "provider", PromptRules.PromptSource.Inline, null,
        )
        val default = PromptRules.PromptChoice(PromptRules.PromptMode.Passthrough, "", PromptRules.PromptSource.None)
        val matched = compiledRule(rule(id = "r1", text = "rule text"))
        val plan = PromptRules.PromptPlan(
            default = default,
            providers = mapOf("p" to providerPrompt),
            rules = listOf(matched),
            rulesConfigured = true,
            request = PromptRules.Request(client = "c", model = "deepseek-v4"),
        )
        val hit = plan.forProvider("p", "")
        assertEquals("rule text", hit.text)
        assertEquals(PromptRules.PromptSource.Inline, hit.source)
        assertNull(PromptRules.PromptPlan(default, mapOf("p" to providerPrompt), emptyList(), true).matchedRule("p", ""))
        assertEquals(default, PromptRules.PromptPlan(default, mapOf("p" to providerPrompt), emptyList(), true).forProvider("p", ""))
        assertEquals(
            "provider",
            PromptRules.PromptPlan(default, mapOf("p" to providerPrompt), emptyList(), false).forProvider("p", "").text,
        )
        assertEquals(default, PromptRules.PromptPlan(default, emptyMap(), emptyList(), false).forProvider("p", ""))
    }

    @Test
    fun planRequestConditionsFilterMatchedRule() {
        val clientRule = compiledRule(
            rule(conditions = listOf(condition(field = PromptRules.Field.Client, values = listOf("mobile")))),
        )
        val plan = PromptRules.PromptPlan(
            default = PromptRules.PromptChoice(PromptRules.PromptMode.Passthrough, "", PromptRules.PromptSource.None),
            providers = emptyMap(),
            rules = listOf(clientRule),
            rulesConfigured = true,
            request = PromptRules.Request(client = "MOBILE", model = "m"),
        )
        assertEquals("r1", plan.matchedRule("p", "")?.rule?.id)
        val other = PromptRules.PromptPlan(
            default = PromptRules.PromptChoice(PromptRules.PromptMode.Passthrough, "", PromptRules.PromptSource.None),
            providers = emptyMap(),
            rules = listOf(clientRule),
            rulesConfigured = true,
            request = PromptRules.Request(client = "desktop", model = "m"),
        )
        assertNull(other.matchedRule("p", ""))
    }

    // ------------------------------------------------------------------
    // resolveChoice / readPromptFile
    // ------------------------------------------------------------------

    @Test
    fun passthroughKeepsInlineWithoutReadingFile() {
        val resolved = PromptRules.resolveChoice(
            PromptRules.PromptMode.Passthrough,
            "/not/read.txt",
            "client prompt",
            noRead,
        )
        assertEquals("client prompt", resolved.text)
        assertEquals(PromptRules.PromptSource.None, resolved.source)
        assertEquals("/not/read.txt", resolved.file)
        assertEquals("client prompt", resolved.inline)
        assertNull(resolved.fileError)
        assertEquals("", PromptRules.resolveChoice(PromptRules.PromptMode.Passthrough, null, "  ", noRead).text)
    }

    @Test
    fun customPrefersInlineAndSkipsFile() {
        val resolved = PromptRules.resolveChoice(PromptRules.PromptMode.Custom, "/f.txt", "inline", noRead)
        assertEquals("inline", resolved.text)
        assertEquals(PromptRules.PromptSource.Inline, resolved.source)
    }

    @Test
    fun customReadsFileWhenInlineMissing() {
        val resolved = PromptRules.resolveChoice(
            PromptRules.PromptMode.Custom,
            "/f.txt",
            null,
            reader(mapOf("/f.txt" to "file prompt")),
        )
        assertEquals("file prompt", resolved.text)
        assertEquals(PromptRules.PromptSource.File, resolved.source)
        assertNull(resolved.fileError)
    }

    @Test
    fun customFallsBackToBuiltInOnFileErrors() {
        val builtIn = PromptRules.resolveChoice(
            PromptRules.PromptMode.Append,
            "/missing.txt",
            null,
            reader(emptyMap()),
        )
        assertEquals(PromptRules.BUILT_IN_PROMPT, builtIn.text)
        assertEquals(PromptRules.PromptSource.BuiltIn, builtIn.source)
        assertTrue(builtIn.fileError!!.startsWith("读不到提示词文件 /missing.txt:"))
        val noFile = PromptRules.resolveChoice(PromptRules.PromptMode.Custom, null, null, noRead)
        assertEquals(PromptRules.PromptSource.BuiltIn, noFile.source)
        assertNull(noFile.fileError)
    }

    @Test
    fun readPromptFileValidatesBlankAndEmpty() {
        assertTrue(PromptRules.readPromptFile("  ", noRead).exceptionOrNull()!!.message == "提示词文件路径为空")
        val empty = PromptRules.readPromptFile("/empty.txt", reader(mapOf("/empty.txt" to " \n ")))
        assertTrue(empty.exceptionOrNull()!!.message!!.contains("提示词文件是空的：/empty.txt"))
        assertEquals("ok", PromptRules.readPromptFile(" /ok.txt ", reader(mapOf("/ok.txt" to "ok"))).getOrThrow())
    }

    // ------------------------------------------------------------------
    // promptFrom / parseRulesConfig
    // ------------------------------------------------------------------

    @Test
    fun promptFromEmptyRawYieldsDefaults() {
        val settings = emptySettings()
        assertEquals(PromptRules.PromptMode.Passthrough, settings.mode)
        assertNull(settings.file)
        assertNull(settings.inline)
        assertEquals("", settings.text)
        assertEquals(PromptRules.PromptSource.None, settings.source)
        assertFalse(settings.rulesConfigured)
        assertTrue(settings.providers.isEmpty())
        assertTrue(settings.gateway.isEmpty())
        assertTrue(settings.gatewayText.isEmpty())
        assertNull(settings.rulesError)
    }

    @Test
    fun promptFromParsesModeFileAndInvalidModeFallback() {
        val settings = PromptRules.promptFrom(
            mapOf(
                PromptRules.KEY_PROMPT_MODE to JsonPrimitive("CUSTOM"),
                PromptRules.KEY_PROMPT_FILE to JsonPrimitive(" /f.txt "),
            ),
            reader(mapOf("/f.txt" to "from file")),
        )
        assertEquals(PromptRules.PromptMode.Custom, settings.mode)
        assertEquals("/f.txt", settings.file)
        assertEquals("from file", settings.text)
        assertEquals(PromptRules.PromptSource.File, settings.source)

        val invalid = PromptRules.promptFrom(mapOf(PromptRules.KEY_PROMPT_MODE to JsonPrimitive("nope")), noRead)
        assertEquals(PromptRules.PromptMode.Passthrough, invalid.mode)
    }

    @Test
    fun promptFromParsesProvidersSortedAndSkipsInvalid() {
        val raw = mapOf(
            PromptRules.KEY_PROMPT_PROVIDERS to json(
                """{"b":{"promptMode":"custom","promptText":"B"},"a":{"promptMode":"bad","promptText":""}," ":{"promptMode":"custom","promptText":"x"},"c":3}""",
            ),
        )
        val providers = PromptRules.promptFrom(raw, noRead).providers
        assertEquals(listOf("a", "b"), providers.keys.toList())
        assertEquals(PromptRules.PromptMode.Passthrough, providers.getValue("a").mode)
        assertEquals("", providers.getValue("a").text)
        assertEquals("B", providers.getValue("b").text)
    }

    @Test
    fun promptFromParsesGatewayAndGatewayText() {
        val raw = mapOf(
            PromptRules.KEY_PROMPT_GATEWAY to json("""{"p":true,"q":"false","r":1," s ":false,"":true}"""),
            PromptRules.KEY_PROMPT_GATEWAY_TEXT to json(
                """{" p ":{"identity":"I","stable":"  ","dynamic":"D","extra":"x"},"e":{"identity":" "},"bad":3}""",
            ),
        )
        val settings = PromptRules.promptFrom(raw, noRead)
        assertEquals(mapOf("p" to true, "s" to false), settings.gateway)
        assertEquals(listOf("p"), settings.gatewayText.keys.toList())
        assertEquals("I", settings.gatewayText.getValue("p").identity)
        assertEquals("", settings.gatewayText.getValue("p").stable)
        assertEquals("D", settings.gatewayText.getValue("p").dynamic)
    }

    @Test
    fun parseRulesConfigSkipsMissingAndReportsMalformed() {
        assertFalse(PromptRules.parseRulesConfig(emptyMap(), noRead).configured)

        val nullConfig = PromptRules.parseRulesConfig(mapOf(PromptRules.KEY_PROMPT_RULES to JsonNull), noRead)
        assertTrue(nullConfig.configured)
        assertTrue(nullConfig.error!!.startsWith("提示词规则格式不正确："))

        val unknown = PromptRules.parseRulesConfig(
            mapOf(
                PromptRules.KEY_PROMPT_RULES to json(
                    """[{"id":"r1","name":"n","enabled":true,"logic":"all","conditions":[],"mode":"custom","extra":1}]""",
                ),
            ),
            noRead,
        )
        assertTrue(unknown.error!!.contains("未知字段 extra"))
    }

    @Test
    fun parseRulesConfigCompilesValidRule() {
        val config = PromptRules.parseRulesConfig(
            mapOf(
                PromptRules.KEY_PROMPT_RULES to json(
                    """[{"id":"r1","name":"n","enabled":true,"logic":"all","conditions":[{"id":"c1","field":"model","op":"glob","values":["deepseek-*"]}],"mode":"custom","text":"inline text"}]""",
                ),
            ),
            noRead,
        )
        assertNull(config.error)
        assertTrue(config.configured)
        assertEquals(1, config.rules.size)
        assertEquals("r1", config.rules[0].rule.id)
        assertEquals("inline text", config.rules[0].prompt.text)
        assertEquals(PromptRules.PromptSource.Inline, config.rules[0].prompt.source)
        assertTrue(config.rules[0].matches("p", "c", "deepseek-v4", ""))
    }

    @Test
    fun decodeRulesRejectsWrongShapesAndEnums() {
        val missingMode = PromptRules.parseRulesConfig(
            mapOf(
                PromptRules.KEY_PROMPT_RULES to json(
                    """[{"id":"r1","name":"n","enabled":true,"logic":"all","conditions":[]}]""",
                ),
            ),
            noRead,
        )
        assertTrue(missingMode.error!!.contains("缺少字段 mode"))
        val badEnum = PromptRules.parseRulesConfig(
            mapOf(
                PromptRules.KEY_PROMPT_RULES to json(
                    """[{"id":"r1","name":"n","enabled":true,"logic":"all","conditions":[],"mode":"replace"}]""",
                ),
            ),
            noRead,
        )
        assertTrue(badEnum.error!!.contains("mode 只能是 passthrough / custom / append"))
        val badConditions = PromptRules.parseRulesConfig(
            mapOf(
                PromptRules.KEY_PROMPT_RULES to json(
                    """[{"id":"r1","name":"n","enabled":true,"logic":"all","conditions":{},"mode":"custom"}]""",
                ),
            ),
            noRead,
        )
        assertTrue(badConditions.error!!.contains("conditions 必须是数组"))
        val badValues = PromptRules.parseRulesConfig(
            mapOf(
                PromptRules.KEY_PROMPT_RULES to json(
                    """[{"id":"r1","name":"n","enabled":true,"logic":"all","conditions":[{"id":"c1","field":"model","op":"is","values":"x"}],"mode":"custom"}]""",
                ),
            ),
            noRead,
        )
        assertTrue(badValues.error!!.contains("values 必须是字符串数组"))
        val duplicate = PromptRules.parseRulesConfig(
            mapOf(
                PromptRules.KEY_PROMPT_RULES to json(
                    """[{"id":"r1","name":"n","enabled":true,"logic":"all","conditions":[],"mode":"custom"},{"id":"r1","name":"n","enabled":true,"logic":"all","conditions":[],"mode":"custom"}]""",
                ),
            ),
            noRead,
        )
        assertEquals("提示词规则标识无效或重复", duplicate.error)
    }

    // ------------------------------------------------------------------
    // revision / saveRules / view
    // ------------------------------------------------------------------

    @Test
    fun revisionMatchesKnownSha256Vectors() {
        assertEquals(
            "37a06e5154de9ef5fdb08ede626ffb29630db236bda6cc9bd2f7868b61a9c25b",
            PromptRules.revision(emptyMap()),
        )
        val raw = mapOf<String, JsonElement>(
            PromptRules.KEY_PROMPT_RULES to JsonPrimitive("x"),
            PromptRules.KEY_PROMPT_MODE to JsonPrimitive("custom"),
        )
        assertEquals(
            "5f9eb51e4c2d62f2a57feca4830be1d7226d6d33ac74c2ce8a9b419f26be9ef1",
            PromptRules.revision(raw),
        )
    }

    @Test
    fun revisionIgnoresUnrelatedKeysAndTracksTrackedKeys() {
        val base = mapOf(PromptRules.KEY_PROMPT_MODE to JsonPrimitive("custom"))
        assertEquals(PromptRules.revision(base), PromptRules.revision(base + ("other" to JsonPrimitive(1))))
        assertNotEquals(PromptRules.revision(base), PromptRules.revision(base + (PromptRules.KEY_PROMPT_TEXT to JsonPrimitive("x"))))
    }

    @Test
    fun saveRulesRejectsInvalidRulesAndMissingFiles() {
        val raw = mapOf(PromptRules.KEY_PROMPT_MODE to JsonPrimitive("passthrough"))
        val revision = PromptRules.revision(raw)
        assertEquals(
            400,
            expectErr(
                PromptRules.saveRules(
                    listOf(rule(id = "bad id")),
                    PromptRules.Content(),
                    revision,
                    raw,
                    noRead,
                ),
            ).status,
        )
        val missingFallback = expectErr(
            PromptRules.saveRules(
                emptyList(),
                PromptRules.Content(mode = PromptRules.PromptMode.Custom, file = "/missing.txt"),
                revision,
                raw,
                reader(emptyMap()),
            ),
        )
        assertEquals(400, missingFallback.status)
        assertTrue(missingFallback.message.startsWith("读不到提示词文件"))
        val disabledRule = PromptRules.saveRules(
            listOf(rule(enabled = false, mode = PromptRules.PromptMode.Custom, file = "/missing.txt")),
            PromptRules.Content(),
            revision,
            raw,
            noRead,
        )
        expectOk(disabledRule)
    }

    @Test
    fun saveRulesChecksRevisionAndWritesNormalizedFields() {
        val raw = mapOf<String, JsonElement>(
            "other" to JsonPrimitive("keep"),
            PromptRules.KEY_PROMPT_MODE to JsonPrimitive("passthrough"),
        )
        val stale = expectErr(
            PromptRules.saveRules(emptyList(), PromptRules.Content(), "stale", raw, noRead),
        )
        assertEquals(409, stale.status)
        assertEquals(PromptRules.REVISION_CONFLICT, stale.message)

        val next = expectOk(
            PromptRules.saveRules(
                listOf(rule(text = "inline")),
                PromptRules.Content(mode = PromptRules.PromptMode.Custom, file = " ", text = "fallback"),
                PromptRules.revision(raw),
                raw,
                noRead,
            ),
        )
        assertEquals("keep", (next.getValue("other") as JsonPrimitive).content)
        assertEquals("custom", (next.getValue(PromptRules.KEY_PROMPT_MODE) as JsonPrimitive).content)
        assertFalse(next.containsKey(PromptRules.KEY_PROMPT_FILE))
        assertEquals("fallback", (next.getValue(PromptRules.KEY_PROMPT_TEXT) as JsonPrimitive).content)
        assertTrue(next.getValue(PromptRules.KEY_PROMPT_RULES) is JsonArray)
    }

    @Test
    fun viewContentAndRuleExposeEffectiveFields() {
        val prompt = PromptRules.ProviderPrompt(
            PromptRules.PromptMode.Custom,
            "/f",
            "inline\ntext",
            "line1\nline2",
            PromptRules.PromptSource.Inline,
            null,
        )
        val view = PromptRules.viewContent(PromptRules.Content(PromptRules.PromptMode.Custom, "/f", "inline\ntext"), prompt)
        assertEquals("custom", (view.getValue("mode") as JsonPrimitive).content)
        assertEquals("line1\nline2", (view.getValue("effectiveText") as JsonPrimitive).content)
        assertEquals(2, (view.getValue("lines") as JsonPrimitive).content.toInt())
        assertTrue(view.getValue("fileError") is JsonNull)
        val ruleView = PromptRules.viewRule(rule(text = "inline\ntext"), prompt)
        assertEquals("r1", (ruleView.getValue("id") as JsonPrimitive).content)
        assertEquals("all", (ruleView.getValue("logic") as JsonPrimitive).content)
        assertEquals(1, (ruleView.getValue("conditions") as JsonArray).size)
    }

    @Test
    fun legacyRulesProjectProvidersInSortedOrder() {
        val promptA = PromptRules.ProviderPrompt(
            PromptRules.PromptMode.Custom, "/a", "A", "A", PromptRules.PromptSource.Inline, null,
        )
        val promptB = PromptRules.ProviderPrompt(
            PromptRules.PromptMode.Passthrough, null, null, "", PromptRules.PromptSource.None, null,
        )
        val rules = PromptRules.legacyRules(mapOf("b" to promptB, "a" to promptA)) { "label-$it" }
        assertEquals(listOf("legacy-provider-0", "legacy-provider-1"), rules.map { it.id })
        assertEquals(listOf("a", "b"), rules.map { it.conditions[0].values[0] })
        assertEquals("label-a", rules[0].name)
        assertEquals(PromptRules.PromptMode.Custom, rules[0].mode)
        assertEquals("/a", rules[0].file)
        assertEquals("A", rules[0].text)
        assertEquals("legacy-condition-1", rules[1].conditions[0].id)
    }

    // ------------------------------------------------------------------
    // rewrite / append / PromptChoice.apply
    // ------------------------------------------------------------------

    @Test
    fun rewriteReplacesAllSystemAndDeveloperMessages() {
        val body = json(
            """{"model":"m","messages":[{"role":"system","content":"old"},{"role":"user","content":"u"},{"role":"developer","content":"d"},{"role":"assistant","content":"a"}]}""",
        )
        val result = PromptRules.rewrite(body, "gateway") as JsonObject
        val messages = result.getValue("messages") as JsonArray
        assertEquals(3, messages.size)
        assertEquals("gateway", ((messages[0] as JsonObject).getValue("content") as JsonPrimitive).content)
        assertEquals("user", ((messages[1] as JsonObject).getValue("role") as JsonPrimitive).content)
        assertEquals("assistant", ((messages[2] as JsonObject).getValue("role") as JsonPrimitive).content)
        assertEquals("m", (result.getValue("model") as JsonPrimitive).content)
    }

    @Test
    fun rewriteHandlesMissingAndNonArrayMessages() {
        val added = PromptRules.rewrite(json("""{"model":"m"}"""), "g") as JsonObject
        assertEquals(1, (added.getValue("messages") as JsonArray).size)
        val replaced = PromptRules.rewrite(json("""{"messages":"x"}"""), "g") as JsonObject
        val messages = replaced.getValue("messages") as JsonArray
        assertEquals(1, messages.size)
        assertEquals("g", ((messages[0] as JsonObject).getValue("content") as JsonPrimitive).content)
        assertNull(PromptRules.rewrite(json("""[1]"""), "g"))
        assertNull(PromptRules.rewrite(json("""{"messages":[]}"""), ""))
    }

    @Test
    fun appendInsertsAfterLeadingSystemBlockOnly() {
        val body = json(
            """{"messages":[{"role":"system","content":"s"},{"role":"developer","content":"d"},{"role":"user","content":"u"},{"role":"system","content":"late"}]}""",
        )
        val result = PromptRules.append(body, "g") as JsonObject
        val messages = result.getValue("messages") as JsonArray
        assertEquals(5, messages.size)
        assertEquals("g", ((messages[2] as JsonObject).getValue("content") as JsonPrimitive).content)
        assertEquals("u", ((messages[3] as JsonObject).getValue("content") as JsonPrimitive).content)
        assertEquals("late", ((messages[4] as JsonObject).getValue("content") as JsonPrimitive).content)
        val empty = PromptRules.append(json("""{}"""), "g") as JsonObject
        assertEquals(1, (empty.getValue("messages") as JsonArray).size)
    }

    @Test
    fun promptChoiceApplyCoversModesAndDegrade() {
        val original = json("""{"messages":[{"role":"system","content":"client"}]}""")
        val passthrough = PromptRules.PromptChoice(PromptRules.PromptMode.Passthrough, "pt", PromptRules.PromptSource.Inline)
        assertNull(passthrough.apply(original, degraded = false))
        val degradedRewrite = passthrough.apply(original, degraded = true) as JsonObject
        val first = (degradedRewrite.getValue("messages") as JsonArray)[0] as JsonObject
        assertEquals(PromptRules.DEGRADED_PROMPT, (first.getValue("content") as JsonPrimitive).content)

        val custom = PromptRules.PromptChoice(PromptRules.PromptMode.Custom, "custom", PromptRules.PromptSource.Inline)
        val customResult = custom.apply(original, degraded = true) as JsonObject
        assertEquals(
            "custom",
            (((customResult.getValue("messages") as JsonArray)[0] as JsonObject).getValue("content") as JsonPrimitive).content,
        )

        val append = PromptRules.PromptChoice(PromptRules.PromptMode.Append, "append", PromptRules.PromptSource.Inline)
        val appended = append.apply(original, degraded = false) as JsonObject
        val messages = appended.getValue("messages") as JsonArray
        assertEquals(2, messages.size)
        assertEquals("append", ((messages[1] as JsonObject).getValue("content") as JsonPrimitive).content)
        val degradedAppend = append.apply(original, degraded = true) as JsonObject
        assertEquals(1, (degradedAppend.getValue("messages") as JsonArray).size)
    }

    // ------------------------------------------------------------------
    // preview
    // ------------------------------------------------------------------

    @Test
    fun previewValidatesRulesFallbackAndSample() {
        val badRules = expectErr(
            PromptRules.preview(
                listOf(rule(id = "bad id")),
                PromptRules.Content(),
                PromptRules.PreviewSample("p", "c", "m"),
                noRead,
            ),
        )
        assertEquals(400, badRules.status)
        assertEquals(
            "提示词正文不能超过 1 MiB",
            expectErr(
                PromptRules.preview(
                    emptyList(),
                    PromptRules.Content(text = "x".repeat(1024 * 1024 + 1)),
                    PromptRules.PreviewSample("p", "c", "m"),
                    noRead,
                ),
            ).message,
        )
        assertEquals(
            "命中测试的请求条件无效或过长",
            expectErr(
                PromptRules.preview(
                    emptyList(),
                    PromptRules.Content(),
                    PromptRules.PreviewSample("p".repeat(129), "c", "m"),
                    noRead,
                ),
            ).message,
        )
        assertEquals(
            "命中测试的请求条件无效或过长",
            expectErr(
                PromptRules.preview(
                    emptyList(),
                    PromptRules.Content(),
                    PromptRules.PreviewSample("p", "c", "m\n", ""),
                    noRead,
                ),
            ).message,
        )
    }

    @Test
    fun previewReturnsFirstMatchingEnabledRule() {
        val disabled = rule(id = "r0", enabled = false)
        val hitRule = rule(id = "r1", name = "hit", mode = PromptRules.PromptMode.Append, text = "x")
        val outcome = PromptRules.preview(
            listOf(disabled, hitRule),
            PromptRules.Content(mode = PromptRules.PromptMode.Custom),
            PromptRules.PreviewSample("p", "c", "DeepSeek-V4"),
            noRead,
            PromptRules.PreviewEnvironment(effectiveUpstreamModel = { requested, _ -> "up-$requested" }),
        )
        val hit = expectOk(outcome)
        assertEquals("r1", hit.ruleId)
        assertEquals(1, hit.index)
        assertEquals("hit", hit.name)
        assertEquals(PromptRules.PromptMode.Append, hit.mode)
        assertEquals("up-DeepSeek-V4", hit.upstreamModel)
    }

    @Test
    fun previewFallsBackWhenNoRuleMatches() {
        val hit = expectOk(
            PromptRules.preview(
                listOf(rule(conditions = listOf(condition(values = listOf("other"))))),
                PromptRules.Content(mode = PromptRules.PromptMode.Custom),
                PromptRules.PreviewSample("p", "c", "deepseek-v4"),
                noRead,
            ),
        )
        assertNull(hit.ruleId)
        assertNull(hit.index)
        assertNull(hit.name)
        assertEquals(PromptRules.PromptMode.Custom, hit.mode)
        assertEquals("deepseek-v4", hit.upstreamModel)
    }

    @Test
    fun previewUpstreamModelUsesExplicitRoutingAndCatalog() {
        assertEquals("explicit", PromptRules.resolvePreviewUpstreamModel("p", "m", " explicit "))
        assertEquals("", PromptRules.resolvePreviewUpstreamModel("p", " ", ""))
        val env = PromptRules.PreviewEnvironment(
            routingGroups = listOf(
                PromptRules.RoutingGroup(
                    "Alias",
                    listOf(PromptRules.RoutingMember(provider = "P", model = " raw ", included = true)),
                ),
            ),
            catalogModel = { provider, raw -> if (provider == "P" && raw == "raw") "cat-id" else null },
            effectiveUpstreamModel = { requested, _ -> "eff-$requested" },
        )
        assertEquals("cat-id", PromptRules.resolvePreviewUpstreamModel("p", "alias", "", env))
        val noCatalog = env.copy(catalogModel = { _, _ -> null })
        assertEquals("raw", PromptRules.resolvePreviewUpstreamModel("p", "alias", "", noCatalog))
        val excluded = env.copy(
            routingGroups = listOf(
                PromptRules.RoutingGroup(
                    "alias",
                    listOf(PromptRules.RoutingMember("p", "raw", included = false)),
                ),
            ),
        )
        assertEquals("eff-alias", PromptRules.resolvePreviewUpstreamModel("p", "alias", "", excluded))
        val blankMember = env.copy(
            routingGroups = listOf(
                PromptRules.RoutingGroup("alias", listOf(PromptRules.RoutingMember("p", "  ", true))),
            ),
        )
        assertEquals("eff-alias", PromptRules.resolvePreviewUpstreamModel("p", "alias", "", blankMember))
    }

    // ------------------------------------------------------------------
    // applyPromptPatch
    // ------------------------------------------------------------------

    @Test
    fun patchRejectsNonObjectAndRulesConflict() {
        assertEquals(
            "请求体必须是 JSON 对象",
            expectErr(PromptRules.applyPromptPatch(emptySettings(), json("[]"), { true }, noRead)).message,
        )
        val configured = emptySettings().copy(rulesConfigured = true)
        val conflict = expectErr(
            PromptRules.applyPromptPatch(
                configured,
                json("""{"promptMode":"replace","promptProviders":{"p":{"promptMode":"custom"}}}"""),
                { true },
                noRead,
            ),
        )
        assertEquals(409, conflict.status)
        assertEquals("已使用多条件提示词规则，请刷新设置页后编辑规则", conflict.message)
    }

    @Test
    fun patchValidatesGlobalModeFileAndText() {
        val settings = emptySettings().copy(
            mode = PromptRules.PromptMode.Custom,
            file = "/old.txt",
            inline = "old",
            text = "old",
            source = PromptRules.PromptSource.Inline,
        )
        val unchanged = expectOk(
            PromptRules.applyPromptPatch(settings, json("""{"promptMode":null,"promptFile":null,"promptText":null}"""), { true }, noRead),
        )
        assertFalse(unchanged.updateGlobal)
        assertEquals(PromptRules.PromptMode.Custom, unchanged.mode)
        assertEquals("/old.txt", unchanged.file)
        assertEquals("old", unchanged.inline)

        assertEquals(
            "promptMode 只认 passthrough / custom / append（收到: replace）",
            expectErr(PromptRules.applyPromptPatch(settings, json("""{"promptMode":"replace"}"""), { true }, noRead)).message,
        )
        assertEquals(
            "promptMode 必须是字符串（收到: 1）",
            expectErr(PromptRules.applyPromptPatch(settings, json("""{"promptMode":1}"""), { true }, noRead)).message,
        )
        assertEquals(
            "promptFile 必须是字符串或 null（收到: 1）",
            expectErr(PromptRules.applyPromptPatch(settings, json("""{"promptFile":1}"""), { true }, noRead)).message,
        )
        assertEquals(
            "promptText 必须是字符串或 null（收到: 1）",
            expectErr(PromptRules.applyPromptPatch(settings, json("""{"promptText":1}"""), { true }, noRead)).message,
        )
        val cleared = expectOk(
            PromptRules.applyPromptPatch(settings, json("""{"promptFile":"  ","promptText":""}"""), { true }, noRead),
        )
        assertTrue(cleared.updateGlobal)
        assertNull(cleared.file)
        assertNull(cleared.inline)
    }

    @Test
    fun patchValidatesGlobalFileReadForCustomWithoutInline() {
        val settings = emptySettings()
        val error = expectErr(
            PromptRules.applyPromptPatch(
                settings,
                json("""{"promptMode":"custom","promptFile":"/missing.txt"}"""),
                { true },
                reader(emptyMap()),
            ),
        )
        assertEquals(400, error.status)
        assertTrue(error.message.startsWith("读不到提示词文件 /missing.txt:"))
        val ok = expectOk(
            PromptRules.applyPromptPatch(
                settings,
                json("""{"promptMode":"custom","promptFile":"/ok.txt"}"""),
                { true },
                reader(mapOf("/ok.txt" to "text")),
            ),
        )
        assertEquals("/ok.txt", ok.file)
    }

    @Test
    fun patchProviderEntriesInheritAndReset() {
        val settings = emptySettings().copy(
            providers = mapOf(
                "p" to PromptRules.ProviderPrompt(
                    PromptRules.PromptMode.Custom, "/old.txt", "old-inline", "old-inline",
                    PromptRules.PromptSource.Inline, null,
                ),
            ),
        )
        val inherited = expectOk(
            PromptRules.applyPromptPatch(
                settings,
                json("""{"promptProviders":{"p":{"promptMode":"append"}}}"""),
                { true },
                noRead,
            ),
        )
        assertEquals(1, inherited.providerPatches.size)
        val patch = inherited.providerPatches[0].patch!!
        assertEquals(PromptRules.PromptMode.Append, patch.mode)
        assertEquals("/old.txt", patch.file)
        assertEquals("old-inline", patch.inline)
        assertFalse(inherited.updateGlobal)

        val reset = expectOk(
            PromptRules.applyPromptPatch(settings, json("""{"promptProviders":{"p":null}}"""), { true }, noRead),
        )
        assertNull(reset.providerPatches[0].patch)

        assertEquals(
            "未知的提供商 id：zzz（只能配已登记的提供商）",
            expectErr(
                PromptRules.applyPromptPatch(settings, json("""{"promptProviders":{"zzz":{}}}"""), { false }, noRead),
            ).message,
        )
        assertEquals(
            "提供商 id 不能为空串",
            expectErr(PromptRules.applyPromptPatch(settings, json("""{"promptProviders":{"  ":{}}}"""), { true }, noRead)).message,
        )
        assertEquals(
            "promptProviders.p 必须是对象或 null（收到: \"x\"）",
            expectErr(PromptRules.applyPromptPatch(settings, json("""{"promptProviders":{"p":"x"}}"""), { true }, noRead)).message,
        )
    }

    @Test
    fun patchProviderFileReadErrorIsPrefixed() {
        val settings = emptySettings()
        val error = expectErr(
            PromptRules.applyPromptPatch(
                settings,
                json("""{"promptProviders":{"p":{"promptMode":"custom","promptFile":"/missing.txt"}}}"""),
                { true },
                reader(emptyMap()),
            ),
        )
        assertEquals(400, error.status)
        assertTrue(error.message.startsWith("p: 读不到提示词文件 /missing.txt:"))
    }

    @Test
    fun patchGatewayBooleansAndNulls() {
        val settings = emptySettings()
        val ok = expectOk(
            PromptRules.applyPromptPatch(
                settings,
                json("""{"promptGateway":{"p":true,"q":false,"r":null}}"""),
                { true },
                noRead,
            ),
        )
        assertEquals(
            listOf(PromptRules.GatewayPatch("p", true), PromptRules.GatewayPatch("q", false), PromptRules.GatewayPatch("r", null)),
            ok.gatewayPatches,
        )
        assertEquals(
            "promptGateway.p 必须是 true / false / null（收到: \"true\"）",
            expectErr(PromptRules.applyPromptPatch(settings, json("""{"promptGateway":{"p":"true"}}"""), { true }, noRead)).message,
        )
        assertEquals(
            "promptGateway 必须是对象或 null（收到: 1）",
            expectErr(PromptRules.applyPromptPatch(settings, json("""{"promptGateway":1}"""), { true }, noRead)).message,
        )
    }

    @Test
    fun patchGatewayTextMergesAndDropsBlankBlocks() {
        val settings = emptySettings().copy(
            gatewayText = mapOf(
                "p" to PromptRules.GatewayBlocks(identity = "I", stable = "S", dynamic = "D"),
            ),
        )
        val merged = expectOk(
            PromptRules.applyPromptPatch(
                settings,
                json("""{"promptGatewayText":{"p":{"stable":""}}}"""),
                { true },
                noRead,
            ),
        )
        assertEquals(
            PromptRules.GatewayBlocks(identity = "I", stable = "", dynamic = "D"),
            merged.gatewayTextPatches[0].blocks,
        )
        val dropped = expectOk(
            PromptRules.applyPromptPatch(
                settings,
                json("""{"promptGatewayText":{"p":{"identity":"","stable":"","dynamic":""}}}"""),
                { true },
                noRead,
            ),
        )
        assertNull(dropped.gatewayTextPatches[0].blocks)
        assertEquals(
            "promptGatewayText.p.identity 必须是字符串或 null（收到: 1）",
            expectErr(
                PromptRules.applyPromptPatch(
                    settings,
                    json("""{"promptGatewayText":{"p":{"identity":1}}}"""),
                    { true },
                    noRead,
                ),
            ).message,
        )
    }

    @Test
    fun patchReadsClearDegradeOnlyAsBoolean() {
        val settings = emptySettings()
        assertTrue(
            expectOk(
                PromptRules.applyPromptPatch(settings, json("""{"clearDegrade":true}"""), { true }, noRead),
            ).clearDegrade,
        )
        assertFalse(
            expectOk(
                PromptRules.applyPromptPatch(settings, json("""{"clearDegrade":"true"}"""), { true }, noRead),
            ).clearDegrade,
        )
        assertFalse(
            expectOk(
                PromptRules.applyPromptPatch(settings, json("""{}"""), { true }, noRead),
            ).clearDegrade,
        )
    }

    @Test
    fun patchProducesNoSideEffectsOnCurrentSettings() {
        val settings = emptySettings()
        val before = settings.copy()
        PromptRules.applyPromptPatch(settings, json("""{"promptMode":"custom","promptText":"x"}"""), { true }, noRead)
        assertEquals(before, settings)
    }

    @Test
    fun encodeDecodeRoundTripPreservesRule() {
        val original = rule(
            id = "r.1:a_b-c",
            name = "n",
            conditions = listOf(
                condition(id = "c1", field = PromptRules.Field.UpstreamModel, op = PromptRules.Operator.Glob, values = listOf("deepseek-*")),
                condition(id = "c2", field = PromptRules.Field.Client, op = PromptRules.Operator.IsNot, values = listOf("desktop")),
            ),
            mode = PromptRules.PromptMode.Append,
            file = "/f",
            text = "inline",
        )
        val encoded = PromptRules.encodeRules(listOf(original))
        val raw = mapOf<String, JsonElement>(PromptRules.KEY_PROMPT_RULES to encoded)
        val config = PromptRules.parseRulesConfig(raw, reader(mapOf("/f" to "file text")))
        assertNull(config.error)
        assertEquals(original, config.rules[0].rule)
        assertEquals("inline", config.rules[0].prompt.text)
        assertTrue(config.rules[0].matches("p", "mobile", "m", "deepseek-v4"))
        val view = PromptRules.viewRule(config.rules[0].rule, config.rules[0].prompt)
        assertEquals(2, (view.getValue("conditions") as JsonArray).size)
    }
}
