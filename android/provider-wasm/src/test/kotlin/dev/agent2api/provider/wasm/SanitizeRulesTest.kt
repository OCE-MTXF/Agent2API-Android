package dev.agent2api.provider.wasm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `SanitizeRules.kt` 的纯单测：规则 schema、插件/全局上限、归一化、正则在 Java 侧的编译校验、
 * 全局开关与提供商范围语义。对照上游 v3.7.6 `core/sanitize/rules.rs` 与 `config/sanitize_config.rs`。
 */
class SanitizeRulesTest {

    private fun parseJson(text: String): JsonElement = Json.parseToJsonElement(text)

    private fun manifestOf(vararg ruleObjects: String): JsonObject =
        parseJson("""{"sanitize_rules":[${ruleObjects.joinToString(",")}]}""") as JsonObject

    private fun manifestWithFieldValue(fieldValue: String): JsonObject =
        parseJson("""{"sanitize_rules":$fieldValue}""") as JsonObject

    private fun rawJson(text: String): Map<String, JsonElement> = parseJson(text) as JsonObject

    private fun failureOf(result: Result<*>): Throwable =
        result.exceptionOrNull() ?: throw AssertionError("expected failure but got success")

    private fun failureMessage(result: Result<*>): String = failureOf(result).message ?: ""

    private fun rule(
        id: String = "r",
        name: String = "n",
        pattern: String = "p",
        replacement: String = "",
        matchType: SanitizeMatchType = SanitizeMatchType.LITERAL,
        enabled: Boolean = true,
        repeat: Boolean = false,
        roles: List<SanitizeRole> = emptyList(),
    ): SanitizeRule = SanitizeRule(
        id = id,
        name = name,
        enabled = enabled,
        matchType = matchType,
        pattern = pattern,
        replacement = replacement,
        repeat = repeat,
        roles = roles,
    )

    // ------------------------------------------------------------------
    // schema / 默认值
    // ------------------------------------------------------------------

    @Test
    fun parsesAllFieldsAndKeepsRawValuesBeforeCompile() {
        val rules = SanitizeRules.parseDeclared(
            manifestOf(
                """{"id":"demo-1","name":" Demo ","enabled":false,"matchType":"regex","pattern":"a+","replacement":"b","repeat":false,"roles":["tool","system"]}""",
            ),
        ).getOrThrow()
        val rule = rules.single()
        assertEquals("demo-1", rule.id)
        assertEquals(" Demo ", rule.name)
        assertFalse(rule.enabled)
        assertEquals(SanitizeMatchType.REGEX, rule.matchType)
        assertEquals("a+", rule.pattern)
        assertEquals("b", rule.replacement)
        assertFalse(rule.repeat)
        assertEquals(listOf(SanitizeRole.TOOL, SanitizeRole.SYSTEM), rule.roles)
    }

    @Test
    fun missingOptionalFieldsUseUpstreamDefaults() {
        val rule = SanitizeRules.parseDeclared(manifestOf("""{"id":"r","name":"n","pattern":"p"}"""))
            .getOrThrow().single()
        assertTrue(rule.enabled)
        assertEquals(SanitizeMatchType.LITERAL, rule.matchType)
        assertEquals("", rule.replacement)
        assertFalse(rule.repeat)
        assertTrue(rule.roles.isEmpty())
    }

    @Test
    fun absentOrEmptySanitizeRulesMeansNoRules() {
        assertTrue(SanitizeRules.parseDeclared(JsonObject(emptyMap())).getOrThrow().isEmpty())
        assertTrue(SanitizeRules.parseManifest(JsonObject(emptyMap())).getOrThrow().isEmpty)
        assertTrue(SanitizeRules.parseManifest(manifestWithFieldValue("[]")).getOrThrow().isEmpty)
        assertFalse(SanitizeRules.parseManifest(manifestWithFieldValue("[]")).getOrThrow().isActive)
    }

    @Test
    fun unknownRuleFieldsAreRejectedLikeSerdeDenyUnknownFields() {
        val result = SanitizeRules.parseManifest(
            manifestOf("""{"id":"r","name":"n","pattern":"p","priority":1}"""),
        )
        assertEquals("Wasm 权限清单格式无效", failureMessage(result))
        val detail = failureOf(result).cause?.message ?: ""
        assertTrue(detail, detail.contains("未知字段 priority"))
    }

    @Test
    fun missingRequiredFieldsAreRejected() {
        for (fragment in listOf(
            """{"name":"n","pattern":"p"}""",
            """{"id":"r","pattern":"p"}""",
            """{"id":"r","name":"n"}""",
        )) {
            val error = failureOf(SanitizeRules.parseDeclared(manifestOf(fragment)))
            assertTrue("$fragment -> ${error.message}", error.message!!.contains("缺少必填字段"))
        }
    }

    @Test
    fun malformedRuleTypesAndUnknownEnumsAreRejected() {
        val badRules = listOf(
            """{"id":1,"name":"n","pattern":"p"}""",
            """{"id":"r","name":null,"pattern":"p"}""",
            """{"id":"r","name":"n","pattern":"p","enabled":"true"}""",
            """{"id":"r","name":"n","pattern":"p","enabled":1}""",
            """{"id":"r","name":"n","pattern":"p","matchType":"Regex"}""",
            """{"id":"r","name":"n","pattern":"p","matchType":"glob"}""",
            """{"id":"r","name":"n","pattern":"p","matchType":null}""",
            """{"id":"r","name":"n","pattern":"p","replacement":5}""",
            """{"id":"r","name":"n","pattern":"p","replacement":null}""",
            """{"id":"r","name":"n","pattern":"p","repeat":1}""",
            """{"id":"r","name":"n","pattern":"p","repeat":null}""",
            """{"id":"r","name":"n","pattern":"p","roles":"user"}""",
            """{"id":"r","name":"n","pattern":"p","roles":null}""",
            """{"id":"r","name":"n","pattern":"p","roles":["user","admin"]}""",
            """{"id":"r","name":"n","pattern":"p","roles":[1]}""",
            """null""",
            """["not-an-object"]""",
        )
        for (bad in badRules) {
            val result = SanitizeRules.parseDeclared(manifestOf(bad))
            assertTrue("expected schema failure for $bad", result.isFailure)
        }
    }

    @Test
    fun sanitizeRulesMustBeAnArray() {
        assertTrue(SanitizeRules.parseDeclared(manifestWithFieldValue("null")).isFailure)
        assertTrue(SanitizeRules.parseDeclared(manifestWithFieldValue("\"x\"")).isFailure)
        assertTrue(SanitizeRules.parseDeclared(manifestWithFieldValue("{}")).isFailure)
        assertTrue(
            SanitizeRules.parseDeclared(
                manifestWithFieldValue("""{"id":"r","name":"n","pattern":"p"}"""),
            ).isFailure,
        )
    }

    @Test
    fun manifestWrapperReportsUpstreamMessages() {
        val schemaFailure = SanitizeRules.parseManifest(manifestOf("""{"id":"r","name":"n"}"""))
        assertEquals("Wasm 权限清单格式无效", failureMessage(schemaFailure))

        val many = (1..33).joinToString(",") { """{"id":"r$it","name":"n","pattern":"p"}""" }
        val compileFailure = SanitizeRules.parseManifest(manifestWithFieldValue("[$many]"))
        assertEquals(
            "Wasm 关键词替换规则声明无效：替换规则最多 32 条",
            failureMessage(compileFailure),
        )
    }

    // ------------------------------------------------------------------
    // 上限：插件 32 / 1024 / 1024；全局 200 / 4096 / 4096；name 128
    // ------------------------------------------------------------------

    @Test
    fun pluginRuleCountLimitIs32() {
        val rulesJson = (1..32).joinToString(",") { """{"id":"r$it","name":"n","pattern":"p"}""" }
        val accepted = SanitizeRules.parseManifest(manifestWithFieldValue("[$rulesJson]")).getOrThrow()
        assertEquals(32, accepted.entries.size)
        assertEquals(32, accepted.activeRules.size)
        assertEquals(
            listOf("r1", "r32"),
            listOf(accepted.entries.first().id, accepted.entries.last().id),
        )

        val failure = SanitizeRules.parseManifest(
            manifestWithFieldValue("[$rulesJson,{\"id\":\"r33\",\"name\":\"n\",\"pattern\":\"p\"}]"),
        )
        assertEquals("Wasm 关键词替换规则声明无效：替换规则最多 32 条", failureMessage(failure))

        val failure31 = SanitizeRules.parseManifest(
            manifestWithFieldValue(
                "[" + (1..32).joinToString(",") { i ->
                    """{"id":"r$i","name":"n","pattern":"p"}"""
                } + ",{\"id\":\"r33\",\"name\":\"n\",\"pattern\":\"p\"}]",
            ),
        )
        assertEquals("替换规则最多 32 条", failureOf(failure31).cause?.message)
    }

    @Test
    fun globalRuleCountLimitIs200() {
        val entries = (1..200).map { rule(id = "r$it") }
        assertTrue(SanitizeRules.compileGlobalRules(entries).isSuccess)
        val tooMany = entries + rule(id = "r201")
        assertEquals(
            "替换规则最多 200 条",
            failureMessage(SanitizeRules.compileGlobalRules(tooMany)),
        )
    }

    @Test
    fun pluginPatternAndReplacementLimitsAre1024Chars() {
        assertTrue(SanitizeRules.compilePluginRules(listOf(rule(pattern = "a".repeat(1024)))).isSuccess)
        assertEquals(
            "第 1 条替换规则的匹配内容不能为空，且最多 1024 个字符",
            failureMessage(SanitizeRules.compilePluginRules(listOf(rule(pattern = "a".repeat(1025))))),
        )

        assertTrue(
            SanitizeRules.compilePluginRules(
                listOf(rule(pattern = "a", replacement = "b".repeat(1024))),
            ).isSuccess,
        )
        assertEquals(
            "第 2 条替换规则的替换内容最多 1024 个字符",
            failureMessage(
                SanitizeRules.compilePluginRules(
                    listOf(
                        rule(id = "r1", pattern = "p"),
                        rule(id = "r2", pattern = "a", replacement = "b".repeat(1025)),
                    ),
                ),
            ),
        )
    }

    @Test
    fun globalPatternAndReplacementLimitsAre4096Chars() {
        assertTrue(SanitizeRules.compileGlobalRules(listOf(rule(pattern = "a".repeat(4096)))).isSuccess)
        assertTrue(SanitizeRules.compileGlobalRules(listOf(rule(pattern = "a".repeat(4097)))).isFailure)
        assertTrue(
            SanitizeRules.compileGlobalRules(
                listOf(rule(pattern = "a", replacement = "b".repeat(4096))),
            ).isSuccess,
        )
        assertTrue(
            SanitizeRules.compileGlobalRules(
                listOf(rule(pattern = "a", replacement = "b".repeat(4097))),
            ).isFailure,
        )
        // 同一 1025 字符的 pattern 在插件上限下被拒、在全局上限下可接受。
        assertTrue(SanitizeRules.compilePluginRules(listOf(rule(pattern = "a".repeat(1025)))).isFailure)
    }

    @Test
    fun nameLimitCountsUnicodeCodePointsAndTrimsLikeRust() {
        assertTrue(SanitizeRules.compilePluginRules(listOf(rule(name = "n".repeat(128)))).isSuccess)
        assertEquals(
            "第 1 条替换规则的名称必须是 1–128 个字符",
            failureMessage(SanitizeRules.compilePluginRules(listOf(rule(name = "n".repeat(129))))),
        )
        // 128 个 emoji 是 256 个 UTF-16 单元，但按 Unicode 码点（= Rust chars().count()）只有 128。
        val emojiName = "😀".repeat(128)
        assertEquals(256, emojiName.length)
        val accepted = SanitizeRules.compilePluginRules(listOf(rule(name = emojiName))).getOrThrow()
        assertEquals(emojiName, accepted.entries.single().name)
        assertTrue(
            SanitizeRules.compilePluginRules(listOf(rule(name = "😀".repeat(129)))).isFailure,
        )

        // Rust trim 会去掉 NBSP（Kotlin 默认 trim 不会）。
        val trimmed = SanitizeRules.compilePluginRules(listOf(rule(name = "\u00A0 hello \u3000")))
            .getOrThrow().entries.single()
        assertEquals("hello", trimmed.name)
        assertTrue(SanitizeRules.compilePluginRules(listOf(rule(name = " \t\n"))).isFailure)
    }

    @Test
    fun patternAndReplacementKeepRawTextWhenCompiled() {
        val compiled = SanitizeRules.compilePluginRules(
            listOf(rule(name = "  My Rule  ", pattern = "  p  ", replacement = "  x  ")),
        ).getOrThrow().entries.single()
        assertEquals("My Rule", compiled.name)
        assertEquals("  p  ", compiled.pattern)
        assertEquals("  x  ", compiled.replacement)
        assertTrue(SanitizeRules.compilePluginRules(listOf(rule(pattern = " \t\n"))).isFailure)
    }

    // ------------------------------------------------------------------
    // id / 重复 / repeat / 启用状态 / 顺序
    // ------------------------------------------------------------------

    @Test
    fun idMustBe1To64AsciiWordHyphenUnderscoreChars() {
        assertTrue(SanitizeRules.compilePluginRules(listOf(rule(id = "a".repeat(64)))).isSuccess)
        assertTrue(SanitizeRules.compilePluginRules(listOf(rule(id = "Az09-_"))).isSuccess)
        val expected = "第 1 条替换规则的 id 必须是 1–64 位字母、数字、连字符或下划线"
        for (badId in listOf("", "a".repeat(65), "bad id", "a.b", "a/b", "中文", "a+b")) {
            val error = failureMessage(SanitizeRules.compilePluginRules(listOf(rule(id = badId))))
            assertEquals("id=$badId", expected, error)
        }
    }

    @Test
    fun duplicateIdsAreRejected() {
        val result = SanitizeRules.compilePluginRules(
            listOf(rule(id = "dup", pattern = "a"), rule(id = "dup", pattern = "b")),
        )
        assertEquals("替换规则 id 重复：dup", failureMessage(result))
    }

    @Test
    fun repeatIsOnlyAllowedForRegexDeletion() {
        val allowed = SanitizeRules.compilePluginRules(
            listOf(rule(matchType = SanitizeMatchType.REGEX, pattern = "a+", repeat = true)),
        ).getOrThrow()
        assertNotNull(allowed.activeRules.single().regex)
        assertTrue(allowed.entries.single().repeat)

        val notDelete = SanitizeRules.compilePluginRules(
            listOf(
                rule(
                    matchType = SanitizeMatchType.REGEX,
                    pattern = "a+",
                    replacement = "x",
                    repeat = true,
                ),
            ),
        )
        assertEquals("第 1 条替换规则只有正则删除规则可以启用重复清理", failureMessage(notDelete))

        val literal = SanitizeRules.compilePluginRules(
            listOf(rule(matchType = SanitizeMatchType.LITERAL, pattern = "a", repeat = true)),
        )
        assertEquals("第 1 条替换规则只有正则删除规则可以启用重复清理", failureMessage(literal))

        assertTrue(
            SanitizeRules.compilePluginRules(
                listOf(
                    rule(
                        matchType = SanitizeMatchType.REGEX,
                        pattern = "a+",
                        replacement = "x",
                        repeat = false,
                    ),
                ),
            ).isSuccess,
        )
    }

    @Test
    fun disabledRulesStayInEntriesButNotInActiveRules() {
        val set = SanitizeRules.compilePluginRules(
            listOf(
                rule(id = "a", name = "A", pattern = "x"),
                rule(id = "b", name = "B", pattern = "y", enabled = false),
                rule(id = "c", name = "C", pattern = "z"),
            ),
        ).getOrThrow()
        assertEquals(listOf("a", "b", "c"), set.entries.map { it.id })
        assertEquals(listOf("a", "c"), set.activeRules.map { it.rule.id })
        assertEquals(listOf("a", "c"), set.activeEntries.map { it.id })
        assertFalse(set.isEmpty)

        val disabledOnly = SanitizeRules.compilePluginRules(
            listOf(rule(id = "b", name = "B", pattern = "y", enabled = false)),
        ).getOrThrow()
        assertEquals(1, disabledOnly.entries.size)
        assertTrue(disabledOnly.activeRules.isEmpty())
        assertTrue(disabledOnly.isEmpty)
        assertFalse(disabledOnly.isActive)
    }

    @Test
    fun disabledRulesStillValidateRepeatAndRegex() {
        val badRepeat = SanitizeRules.compilePluginRules(
            listOf(rule(enabled = false, matchType = SanitizeMatchType.LITERAL, pattern = "a", repeat = true)),
        )
        assertTrue(badRepeat.isFailure)

        val badRegex = SanitizeRules.compilePluginRules(
            listOf(rule(enabled = false, matchType = SanitizeMatchType.REGEX, pattern = "(")),
        )
        assertTrue(badRegex.isFailure)
    }

    // ------------------------------------------------------------------
    // 正则校验与 Rust/Java 差异边界
    // ------------------------------------------------------------------

    @Test
    fun invalidRegexReportsRuleIndexAndPrefix() {
        val first = SanitizeRules.compilePluginRules(
            listOf(rule(matchType = SanitizeMatchType.REGEX, pattern = "(")),
        )
        assertTrue(
            failureMessage(first),
            failureMessage(first).startsWith("第 1 条替换规则的正则表达式无效："),
        )
        val second = SanitizeRules.compilePluginRules(
            listOf(
                rule(id = "r1", matchType = SanitizeMatchType.REGEX, pattern = "a+"),
                rule(id = "r2", matchType = SanitizeMatchType.REGEX, pattern = "("),
            ),
        )
        assertTrue(
            failureMessage(second),
            failureMessage(second).startsWith("第 2 条替换规则的正则表达式无效："),
        )
    }

    @Test
    fun javaOnlyRegexConstructsAreRejectedForRustParity() {
        val cases = mapOf(
            "a(?=b)" to "前瞻",
            "a(?!b)" to "前瞻",
            "(?<=a)b" to "后顾",
            "(?<!a)b" to "后顾",
            "(?>a)" to "原子组",
            "(?(1)a|b)" to "条件组",
            "(a)\\1" to "反向引用",
        )
        for ((pattern, feature) in cases) {
            val error = failureMessage(
                SanitizeRules.compilePluginRules(
                    listOf(rule(matchType = SanitizeMatchType.REGEX, pattern = pattern)),
                ),
            )
            assertTrue("$pattern -> $error", error.contains(feature))
        }
    }

    @Test
    fun escapedAndCharacterClassConstructsAreNotMistakenForLookaround() {
        val validPatterns = listOf(
            "[?=]+", // 字符类里的 ? 和 =
            "\\(\\?=", // 转义后的字面量 "(?="
            "[a-z&&[^b]]", // 嵌套字符类
            "a*+", "a++", "a?+", "a{1,2}+", // Rust 合法；Java 作为 possessive 编译，语义差异见 KDoc
            "[a[b]++c]", // 嵌套字符类内的 ++ 不是占有量词
            "[a[b](?=c)]", // 嵌套字符类内的 (?= 不是前瞻
            "(?i)(?-u:\\b)cc_[a-z0-9_]+=[^;\\n]*;?[\\t\\n\\f\\r ]*", // 上游默认规则 cc-parameters
            "(?i)x\\u200b?-anthropic-billing-h(?:eader|dr)",
        )
        for (pattern in validPatterns) {
            val result = SanitizeRules.compilePluginRules(
                listOf(rule(matchType = SanitizeMatchType.REGEX, pattern = pattern)),
            )
            assertTrue("$pattern -> ${result.exceptionOrNull()?.message}", result.isSuccess)
        }
    }

    @Test
    fun javaOnlyEscapesAreRejectedForRustParity() {
        val cases = mapOf(
            "\\R" to "不支持的正则转义",
            "\\h" to "不支持的正则转义",
            "\\H" to "不支持的正则转义",
            "\\V" to "不支持的正则转义",
            "\\X" to "不支持的正则转义",
            "\\G" to "不支持的正则转义",
            "\\Z" to "不支持的正则转义",
            "(?<n>a)\\k<n>" to "不支持的正则转义",
            "\\p{javaLowerCase}" to "不支持的 Unicode 属性",
            "\\Qabc\\E" to "不支持的正则转义",
            "\\012" to "反向引用",
        )
        for ((pattern, feature) in cases) {
            val error = failureMessage(
                SanitizeRules.compilePluginRules(
                    listOf(rule(matchType = SanitizeMatchType.REGEX, pattern = pattern)),
                ),
            )
            assertTrue("$pattern -> $error", error.contains(feature))
        }
    }

    @Test
    fun rustOnlySyntaxThatJavaCannotCompileIsReportedAsJavaRegexError() {
        // 上游内置默认规则用 (?mR:$)（R = CRLF 模式），JVM Pattern 不认识 R 标志；仅记录差异。
        val error = failureMessage(
            SanitizeRules.compilePluginRules(
                listOf(rule(matchType = SanitizeMatchType.REGEX, pattern = "(?mR:$)")),
            ),
        )
        assertTrue(error, error.startsWith("第 1 条替换规则的正则表达式无效："))
    }

    // ------------------------------------------------------------------
    // roles / appliesTo
    // ------------------------------------------------------------------

    @Test
    fun rolesAreSortedInUpstreamEnumOrderAndDeduped() {
        val compiled = SanitizeRules.compilePluginRules(
            listOf(
                rule(
                    roles = listOf(
                        SanitizeRole.TOOL,
                        SanitizeRole.SYSTEM,
                        SanitizeRole.TOOL,
                        SanitizeRole.USER,
                        SanitizeRole.FUNCTION,
                        SanitizeRole.DEVELOPER,
                        SanitizeRole.ASSISTANT,
                    ),
                ),
            ),
        ).getOrThrow().entries.single()
        assertEquals(
            listOf(
                SanitizeRole.SYSTEM,
                SanitizeRole.DEVELOPER,
                SanitizeRole.USER,
                SanitizeRole.ASSISTANT,
                SanitizeRole.TOOL,
                SanitizeRole.FUNCTION,
            ),
            compiled.roles,
        )
        assertEquals(SanitizeRole.ALL, compiled.roles)
    }

    @Test
    fun appliesToMatchesUpstreamRoleAndContentSemantics() {
        val allFields = rule(roles = emptyList())
        assertTrue(allFields.appliesTo(null, false))
        assertTrue(allFields.appliesTo(null, true))
        assertTrue(allFields.appliesTo(SanitizeRole.USER, true))
        assertTrue(allFields.appliesTo(SanitizeRole.ASSISTANT, false))

        val userContent = rule(roles = listOf(SanitizeRole.USER))
        assertTrue(userContent.appliesTo(SanitizeRole.USER, true))
        assertFalse(userContent.appliesTo(SanitizeRole.USER, false))
        assertFalse(userContent.appliesTo(SanitizeRole.ASSISTANT, true))
        assertFalse(userContent.appliesTo(null, true))
        assertFalse(userContent.appliesTo(null, false))
    }

    @Test
    fun parseManifestNormalizesRulesAndReportsActiveSet() {
        val set = SanitizeRules.parseManifest(
            manifestOf(
                """{"id":"r1","name":"  My Rule  ","pattern":" secret ","roles":["tool","system","system"]}""",
            ),
        ).getOrThrow()
        val entry = set.entries.single()
        assertEquals("r1", entry.id) // upstream rules.rs:134-144 rejects whitespace in id (no trim)
        assertEquals("My Rule", entry.name)
        assertEquals(" secret ", entry.pattern) // pattern 只用于判空时 trim，不改写原值
        assertEquals(listOf(SanitizeRole.SYSTEM, SanitizeRole.TOOL), entry.roles)
        assertTrue(set.isActive)
    }

    // ------------------------------------------------------------------
    // SanitizePolicy：全局开关、默认/显式提供商范围、严格 API 解析
    // ------------------------------------------------------------------

    @Test
    fun defaultPolicyEnablesOnlyWorkbuddyEditionsCaseInsensitively() {
        assertEquals(listOf("workbuddy", "workbuddy-intl"), SanitizePolicy.DEFAULT_PROVIDERS)
        val policy = SanitizePolicy.fromRaw(emptyMap())
        assertTrue(policy.enabled)
        assertEquals(listOf("workbuddy", "workbuddy-intl"), policy.providers)
        assertTrue(policy.appliesTo("workbuddy"))
        assertTrue(policy.appliesTo("WorkBuddy"))
        assertTrue(policy.appliesTo("workbuddy-intl"))
        assertFalse(policy.appliesTo("antigravity"))
        assertFalse(policy.appliesTo("zcode"))
        assertFalse(policy.appliesTo("custom-x"))
        assertFalse(policy.appliesTo(" workbuddy")) // 不 trim provider id
    }

    @Test
    fun explicitEmptyProviderArrayMeansAllProviders() {
        val policy = SanitizePolicy.fromRaw(rawJson("""{"sanitizeFingerprintProviders":[]}"""))
        assertTrue(policy.providers.isEmpty())
        assertTrue(policy.appliesTo("workbuddy"))
        assertTrue(policy.appliesTo("antigravity"))
        assertTrue(policy.appliesTo("custom-x"))
    }

    @Test
    fun explicitProviderListIsTrimmedLowercasedSortedAndDeduped() {
        val policy = SanitizePolicy.fromRaw(
            rawJson("""{"sanitizeFingerprintProviders":[" ZCode ","antigravity","zcode",""]}"""),
        )
        assertEquals(listOf("antigravity", "zcode"), policy.providers)
        assertTrue(policy.appliesTo("zcode"))
        assertTrue(policy.appliesTo("ZCODE"))
        assertTrue(policy.appliesTo("antigravity"))
        assertFalse(policy.appliesTo("workbuddy"))
    }

    @Test
    fun invalidRawProviderValuesFallBackToDefaults() {
        for (invalid in listOf("null", "\"workbuddy\"", "[123,\"\"]", "{}", "200")) {
            val policy = SanitizePolicy.fromRaw(
                rawJson("""{"sanitizeFingerprintProviders":$invalid}"""),
            )
            assertEquals(invalid, SanitizePolicy.DEFAULT_PROVIDERS, policy.providers)
            assertTrue(invalid, policy.appliesTo("workbuddy"))
            assertFalse(invalid, policy.appliesTo("zcode"))
        }
    }

    @Test
    fun rawToggleIsReadOnlyFromRealBooleansAndDefaultsTrue() {
        assertFalse(
            SanitizePolicy.fromRaw(rawJson("""{"sanitizeBlacklistFingerprints":false}""")).enabled,
        )
        assertTrue(
            SanitizePolicy.fromRaw(rawJson("""{"sanitizeBlacklistFingerprints":true}""")).enabled,
        )
        // 非布尔值在读取配置时被忽略（回退 true），与上游 as_bool().unwrap_or(true) 一致。
        assertTrue(
            SanitizePolicy.fromRaw(rawJson("""{"sanitizeBlacklistFingerprints":"false"}""")).enabled,
        )
        assertTrue(
            SanitizePolicy.fromRaw(rawJson("""{"sanitizeBlacklistFingerprints":0}""")).enabled,
        )
        assertTrue(
            SanitizePolicy.fromRaw(rawJson("""{"sanitizeBlacklistFingerprints":null}""")).enabled,
        )
    }

    @Test
    fun pluginRulesFollowOnlyGlobalToggleNotProviderScope() {
        val pluginRules = SanitizeRules.compilePluginRules(
            listOf(rule(id = "r", pattern = "secret", replacement = "x")),
        ).getOrThrow()
        val policy = SanitizePolicy(enabled = true, providers = listOf("workbuddy"))
        assertSame(pluginRules, policy.pluginRulesFor(pluginRules))
        assertNull(policy.pluginRulesFor(SanitizeRuleSet.EMPTY))

        val disabled = SanitizePolicy(enabled = false, providers = emptyList())
        assertNull(disabled.pluginRulesFor(pluginRules))
        assertNull(disabled.pluginRulesFor(SanitizeRuleSet.EMPTY))
        assertFalse(disabled.appliesTo("workbuddy"))

        val disabledOnlyRules = SanitizeRules.compilePluginRules(
            listOf(rule(id = "r", enabled = false, pattern = "x")),
        ).getOrThrow()
        assertNull(policy.pluginRulesFor(disabledOnlyRules))
    }

    @Test
    fun globalRulesAreScopedToSelectedProvidersAndToggle() {
        val globalRules = SanitizeRules.compileGlobalRules(
            listOf(rule(id = "g", pattern = "hello", replacement = "hi")),
        ).getOrThrow()
        val policy = SanitizePolicy(enabled = true, providers = listOf("workbuddy"))
        assertSame(globalRules, policy.globalRulesFor("WorkBuddy", globalRules))
        assertNull(policy.globalRulesFor("zcode", globalRules))
        assertNull(policy.globalRulesFor("workbuddy", SanitizeRuleSet.EMPTY))

        val allProviders = SanitizePolicy(enabled = true, providers = emptyList())
        assertSame(globalRules, allProviders.globalRulesFor("zcode", globalRules))

        val disabled = SanitizePolicy(enabled = false, providers = emptyList())
        assertNull(disabled.globalRulesFor("zcode", globalRules))
    }

    @Test
    fun strictProviderArrayParsingMatchesPutApi() {
        val parsed = SanitizePolicy.parseProvidersStrict(
            parseJson("""[" ZCode ", "antigravity", "zcode"]"""),
            isKnownProvider = { true },
        ).getOrThrow()
        assertEquals(listOf("antigravity", "zcode"), parsed)
        assertEquals(
            "未知的提供商：zcode",
            failureMessage(SanitizePolicy.parseProvidersStrict(parseJson("""["zcode"]"""))),
        )

        assertEquals(
            "sanitizeFingerprintProviders 必须是字符串数组",
            failureMessage(SanitizePolicy.parseProvidersStrict(JsonPrimitive("workbuddy"))),
        )
        assertEquals(
            "应用提供商的元素必须是字符串",
            failureMessage(SanitizePolicy.parseProvidersStrict(parseJson("[123]"))),
        )
        assertEquals(
            "应用提供商 id 不能为空",
            failureMessage(SanitizePolicy.parseProvidersStrict(parseJson("[\"  \"]"))),
        )
    }

    @Test
    fun blankOnlyProviderScopeFallsBackToDefaultsWhileEmptyMeansAll() {
        val blankOnly = SanitizePolicy(enabled = true, providers = listOf(" ", "\t", ""))
        assertEquals(SanitizePolicy.DEFAULT_PROVIDERS, blankOnly.providers)
        assertTrue(blankOnly.appliesTo("workbuddy"))
        assertFalse(blankOnly.appliesTo("zcode"))
        assertTrue(SanitizePolicy(enabled = true, providers = emptyList()).providers.isEmpty())
    }

    @Test
    fun strictProviderArrayLimitIs200() {
        val max = JsonArray((1..200).map { JsonPrimitive("p$it") })
        assertEquals(200, SanitizePolicy.parseProvidersStrict(max, isKnownProvider = { true }).getOrThrow().size)
        val tooMany = JsonArray((1..201).map { JsonPrimitive("p$it") })
        assertEquals(
            "应用提供商最多 200 个",
            failureMessage(SanitizePolicy.parseProvidersStrict(tooMany, isKnownProvider = { true })),
        )
    }

    @Test
    fun strictProviderKnownCheckCanBeInjectedAndKeepsPreviousSelection() {
        val zcode = parseJson("""["zcode"]""")
        val unknown = SanitizePolicy.parseProvidersStrict(zcode, isKnownProvider = { it == "workbuddy" })
        assertEquals("未知的提供商：zcode", failureMessage(unknown))
        val kept = SanitizePolicy.parseProvidersStrict(
            zcode,
            isKnownProvider = { it == "workbuddy" },
            previousProviders = listOf("zcode"),
        ).getOrThrow()
        assertEquals(listOf("zcode"), kept)
        val known = SanitizePolicy.parseProvidersStrict(zcode, isKnownProvider = { it == "zcode" })
        assertEquals(listOf("zcode"), known.getOrThrow())
    }

    @Test
    fun strictToggleParsingRequiresJsonBoolean() {
        assertTrue(SanitizePolicy.parseToggleStrict(JsonPrimitive(true)).getOrThrow())
        assertFalse(SanitizePolicy.parseToggleStrict(JsonPrimitive(false)).getOrThrow())
        for (bad in listOf(JsonPrimitive("true"), JsonPrimitive(1), JsonPrimitive("false"))) {
            assertEquals(
                "sanitizeBlacklistFingerprints 必须是 true 或 false",
                failureMessage(SanitizePolicy.parseToggleStrict(bad)),
            )
        }
    }
}
