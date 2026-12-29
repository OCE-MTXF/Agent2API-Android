package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.MessageDigest

/**
 * 标题 / 压缩路由纯 Kotlin 移植的单元测试。
 * 上游对齐：core/title_routing/mod.rs、core/compact_routing/{mod,parameters}.rs、
 * config/{title_routes,compact_routes}.rs、api/{title_routes,compact_routes}.rs 的纯规则部分。
 */
class TitleCompactRoutingTest {

    // ─────────────────── 测试助手 ───────────────────

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text.trimIndent()) as JsonObject

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun titleRule(
        clients: List<String>,
        model: String = "gpt-4o",
        enabled: Boolean = true,
        fallback: TitleFallback = TitleFallback.ORIGINAL,
    ): TitleRule = TitleRule(enabled = enabled, clients = clients, model = model, fallback = fallback)

    private fun activeTitle(vararg rules: TitleRule): TitleRoutes? =
        TitleRoutesConfig.active(
            RoutesSnapshot(Result.success(TitleRoutes(enabled = true, rules = rules.toList())), "test"),
        )

    private fun headers(vararg pairs: Pair<String, String>): Map<String, String> = mapOf(*pairs)

    // ─────────────────── 标题配置解析 ───────────────────

    @Test
    fun titleParseMissingKeyUsesEnabledDefault() {
        val settings = TitleRoutesConfig.parse(null)
        assertTrue(settings.enabled)
        assertTrue(settings.rules.isEmpty())
        // serde_json::Value::Null 同样走缺省（上游 from_value 的 Null 分支）。
        assertEquals(settings, TitleRoutesConfig.parse(JsonNull))
    }

    @Test
    fun titleParseEmptyObjectDisablesRouting() {
        val settings = TitleRoutesConfig.parse(json("{}"))
        assertFalse(settings.enabled)
        assertTrue(settings.rules.isEmpty())
    }

    @Test
    fun titleParseNewShape() {
        val settings = TitleRoutesConfig.parse(
            json(
                """
            {
              "enabled": true,
              "rules": [
                {"enabled": true, "clients": ["zcode", "codex"], "model": " title-model ", "fallback": "error"}
              ]
            }
                """,
            ),
        )
        assertTrue(settings.enabled)
        assertEquals(1, settings.rules.size)
        val rule = settings.rules[0]
        assertTrue(rule.enabled)
        assertEquals(listOf("zcode", "codex"), rule.clients)
        assertEquals(" title-model ", rule.model)
        assertEquals(TitleFallback.ERROR, rule.fallback)
    }

    @Test
    fun titleParseLegacyShapeFoldsIntoOneEnabledRule() {
        val settings = TitleRoutesConfig.parse(json("""{"clients": ["ZCode"], "model": "m1", "fallback": "error"}"""))
        assertEquals(1, settings.rules.size)
        val rule = settings.rules[0]
        assertTrue(rule.enabled)
        assertEquals(listOf("ZCode"), rule.clients)
        assertEquals("m1", rule.model)
        assertEquals(TitleFallback.ERROR, rule.fallback)
    }

    @Test
    fun titleParseLegacyNullOptionsTreatedAsMissing() {
        // serde Option 字段的 null 与缺省同为 None：旧形状的判据是 is_some()，
        // 显式 null 填不出旧形状，因此落回「空规则」而不是一条空规则。
        val settings = TitleRoutesConfig.parse(json("""{"enabled": true, "clients": null, "model": null}"""))
        assertTrue(settings.enabled)
        assertTrue(settings.rules.isEmpty())
        // 只给 clients（哪怕空数组）就算旧形状。
        assertEquals(
            listOf(TitleRule(enabled = true, clients = listOf("zcode"), model = "")),
            TitleRoutesConfig.parse(json("""{"clients": ["zcode"]}""")).rules,
        )
    }

    @Test
    fun titleParseRulesNullTreatedAsMissing() {
        val settings = TitleRoutesConfig.parse(json("""{"enabled": false, "rules": null}"""))
        assertFalse(settings.enabled)
        assertTrue(settings.rules.isEmpty())
    }

    @Test
    fun titleParseEnabledNullIsTypeError() {
        try {
            TitleRoutesConfig.parse(json("""{"enabled": null}"""))
            fail("expected IllegalArgumentException")
        } catch (error: IllegalArgumentException) {
            assertTrue(error.message!!.contains("enabled」必须是布尔值"))
        }
    }

    @Test
    fun titleParseDeniesUnknownFields() {
        assertParseError("""{"unknown": 1}""", "未知字段「unknown」")
        assertParseError("""{"rules": [{"clients": ["zcode"], "model": "m", "extra": true}]}""", "未知字段「extra」")
    }

    @Test
    fun titleParseRuleRequiresClientsAndModel() {
        assertParseError("""{"rules": [{}]}""", "缺少字段「clients」")
        assertParseError("""{"rules": [{"clients": ["zcode"]}]}""", "缺少字段「model」")
    }

    @Test
    fun titleParseInvalidFallback() {
        assertParseError("""{"rules": [{"clients": [], "model": "", "fallback": "bogus"}]}""", "取值无效「bogus」")
    }

    private fun assertParseError(raw: String, expectedFragment: String) {
        try {
            TitleRoutesConfig.parse(json(raw))
            fail("expected IllegalArgumentException for: $raw")
        } catch (error: IllegalArgumentException) {
            assertTrue(
                "message=${error.message}",
                error.message!!.startsWith("标题生成路由配置格式不正确"),
            )
            assertTrue("message=${error.message}", error.message!!.contains(expectedFragment))
        }
    }

    // ─────────────────── 标题配置校验 ───────────────────

    @Test
    fun titleValidateAcceptsDisabledHalfRule() {
        assertNull(
            TitleRoutesConfig.validate(
                TitleRoutes(enabled = true, rules = listOf(titleRule(clients = emptyList(), model = "", enabled = false))),
            ),
        )
    }

    @Test
    fun titleValidateTooManyRules() {
        val settings = TitleRoutes(enabled = true, rules = (1..33).map { titleRule(clients = listOf("zcode")) })
        assertEquals("标题生成路由最多支持 32 条规则", TitleRoutesConfig.validate(settings))
    }

    @Test
    fun titleValidateTooManyClients() {
        val settings = TitleRoutes(
            enabled = true,
            rules = listOf(titleRule(clients = (1..33).map { "zcode" })),
        )
        assertEquals("标题生成路由第 1 条规则最多支持 32 个客户端", TitleRoutesConfig.validate(settings))
    }

    @Test
    fun titleValidateUnknownClient() {
        val settings = TitleRoutes(enabled = true, rules = listOf(titleRule(clients = listOf("foo"))))
        assertEquals("标题生成路由不支持客户端「foo」", TitleRoutesConfig.validate(settings))
    }

    @Test
    fun titleValidateDuplicateClientUsesLabel() {
        // 重复判据按配置 id 精确比较；「ZCode」这种展示名会先被未知客户端拦掉。
        val settings = TitleRoutes(enabled = true, rules = listOf(titleRule(clients = listOf("zcode", "zcode"))))
        assertEquals("第 1 条规则里「ZCode」重复出现", TitleRoutesConfig.validate(settings))
    }

    @Test
    fun titleValidateLiveRuleRequiresClientsAndModel() {
        assertEquals(
            "启用标题生成路由第 2 条规则前请先选择客户端",
            TitleRoutesConfig.validate(
                TitleRoutes(
                    enabled = true,
                    rules = listOf(titleRule(clients = listOf("zcode")), titleRule(clients = emptyList(), model = "")),
                ),
            ),
        )
        assertEquals(
            "启用标题生成路由第 1 条规则前请先选择标题模型",
            TitleRoutesConfig.validate(TitleRoutes(enabled = true, rules = listOf(titleRule(clients = listOf("zcode"), model = " ")))),
        )
        // 总开关关闭时同样的半截配置不再报错。
        assertNull(
            TitleRoutesConfig.validate(
                TitleRoutes(enabled = false, rules = listOf(titleRule(clients = emptyList(), model = ""))),
            ),
        )
    }

    @Test
    fun titleValidateModelShape() {
        val untrimmed = TitleRoutes(enabled = true, rules = listOf(titleRule(clients = listOf("zcode"), model = " m ")))
        assertEquals(
            "第 1 条规则的标题模型 ID 不能超过 256 个字符、不能含控制字符或首尾空格",
            TitleRoutesConfig.validate(untrimmed),
        )
        val control = TitleRoutes(enabled = true, rules = listOf(titleRule(clients = listOf("zcode"), model = "m\u0000x")))
        assertEquals(
            "第 1 条规则的标题模型 ID 不能超过 256 个字符、不能含控制字符或首尾空格",
            TitleRoutesConfig.validate(control),
        )
        // 上游按 Unicode 标量计数：257 个「字」超限，257 个 UTF-16 单元的场景不适用。
        val longName = TitleRoutes(enabled = true, rules = listOf(titleRule(clients = listOf("zcode"), model = "字".repeat(257))))
        assertEquals(
            "第 1 条规则的标题模型 ID 不能超过 256 个字符、不能含控制字符或首尾空格",
            TitleRoutesConfig.validate(longName),
        )
        assertNull(TitleRoutesConfig.validate(TitleRoutes(enabled = true, rules = listOf(titleRule(clients = listOf("zcode"), model = "字".repeat(256))))))
    }

    // ─────────────────── 客户端归一与规则匹配 ───────────────────

    @Test
    fun canonicalClientFoldsCaseAndSeparators() {
        assertEquals("claude-code", TitleRoutesConfig.canonicalClient("Claude Code"))
        assertEquals("claude-code", TitleRoutesConfig.canonicalClient("claude_code"))
        assertEquals("zcode", TitleRoutesConfig.canonicalClient(" ZCode "))
        assertEquals("codex", TitleRoutesConfig.canonicalClient("CODEX"))
    }

    @Test
    fun matchRuleSkipsIneffectiveAndKeepsOrder() {
        val settings = TitleRoutes(
            enabled = true,
            rules = listOf(
                titleRule(clients = listOf("zcode"), model = " ", enabled = true), // model 无效 → 不生效
                titleRule(clients = listOf("claude-code", "zcode"), model = "m2", enabled = false),
                titleRule(clients = listOf("ZCode"), model = "m3", enabled = true),
            ),
        )
        assertEquals("m3", TitleRoutesConfig.matchRule(settings, "ZCode")?.model)
        assertNull(TitleRoutesConfig.matchRule(settings, "codex"))
        // 行为归类名与配置 id 是两套词汇：Claude Code 折叠后命中 claude-code。
        assertEquals("m2", TitleRoutesConfig.matchRule(
            TitleRoutes(enabled = true, rules = listOf(titleRule(clients = listOf("claude-code"), model = "m2"))),
            "Claude Code",
        )?.model)
    }

    @Test
    fun activeRequiresEnabledSwitchAndEffectiveRule() {
        assertNull(TitleRoutesConfig.active(RoutesSnapshot(Result.failure(IllegalArgumentException("bad")), "rev")))
        assertNull(activeTitle(titleRule(clients = listOf("zcode"), enabled = false)))
        assertNull(
            TitleRoutesConfig.active(
                RoutesSnapshot(Result.success(TitleRoutes(enabled = false, rules = listOf(titleRule(clients = listOf("zcode"))))), "rev"),
            ),
        )
        assertTrue(activeTitle(titleRule(clients = listOf("zcode"))) != null)
    }

    // ─────────────────── 快照 / 序列化 / 存储语义 ───────────────────

    @Test
    fun snapshotFailureKeepsRevision() {
        val bad = TitleRoutesConfig.snapshot(json("""{"rules": [{}]}"""))
        assertTrue(bad.settings.isFailure)
        assertEquals(sha256Hex("""{"rules":[{}]}"""), bad.revision)
        // 缺键按 JSON null 计算修订号。
        assertEquals(sha256Hex("null"), TitleRoutesConfig.snapshot(null).revision)
    }

    @Test
    fun routesToJsonRoundTrips() {
        val settings = TitleRoutes(
            enabled = true,
            rules = listOf(
                TitleRule(enabled = false, clients = listOf("codex"), model = "m1", fallback = TitleFallback.ERROR),
                TitleRule(enabled = true, clients = listOf("zcode"), model = "m2"),
            ),
        )
        val parsed = TitleRoutesConfig.parse(TitleRoutesConfig.routesToJson(settings))
        assertEquals(settings, parsed)
    }

    @Test
    fun clientsViewJsonListsThreeClients() {
        val view = TitleRoutesConfig.clientsViewJson()
        assertEquals(3, view.size)
        val ids = view.map { (it as JsonObject)["id"]!!.toString().trim('"') }
        assertEquals(listOf("zcode", "claude-code", "codex"), ids)
        view.forEach { entry ->
            val obj = entry as JsonObject
            assertEquals("true", obj["supported"].toString())
        }
    }

    @Test
    fun titleStoreValidatesThenCasThenPublishes() {
        val store = TitleRoutesConfig.inMemoryStore()
        val first = store.current()
        assertTrue(first.settings.isSuccess)
        assertEquals(sha256Hex("null"), first.revision)

        val next = TitleRoutes(enabled = true, rules = listOf(titleRule(clients = listOf("zcode"), model = "gpt-4o")))
        val saved = store.save(next, first.revision)
        assertTrue(saved.settings.isSuccess)
        assertNotEquals(first.revision, saved.revision)
        // 保存后的快照立即可见（上游 save 后立即 publish）。
        assertEquals(next, store.current().settings.getOrNull())

        // 校验失败（400 语义）且不动修订号。
        try {
            store.save(TitleRoutes(enabled = true, rules = listOf(titleRule(clients = listOf("foo")))), saved.revision)
            fail("expected IllegalArgumentException")
        } catch (error: IllegalArgumentException) {
            assertEquals("标题生成路由不支持客户端「foo」", error.message)
        }
        // 修订号不符（409 语义）。
        try {
            store.save(next, first.revision)
            fail("expected RoutesConflictException")
        } catch (error: RoutesConflictException) {
            assertEquals("标题生成路由已在其他位置修改，请重新读取后再保存；当前草稿未丢失", error.message)
        }
    }

    @Test
    fun titleValidateModelsAgainstCatalog() {
        val settings = TitleRoutes(enabled = true, rules = listOf(titleRule(clients = listOf("zcode"), model = " gone ")))
        assertEquals(
            "第 1 条规则的标题模型「gone」当前不可用，请刷新模型列表后重试",
            TitleRoutesConfig.validateModelsAgainstCatalog(settings, listOf("gpt-4o"), emptyList()),
        )
        // 上次保存过同一个模型时允许原样保留。
        assertNull(TitleRoutesConfig.validateModelsAgainstCatalog(settings, listOf("gpt-4o"), listOf("GONE")))
        // 空模型跳过；可用模型按 model_key 折叠匹配。
        assertNull(
            TitleRoutesConfig.validateModelsAgainstCatalog(
                TitleRoutes(enabled = true, rules = listOf(titleRule(clients = listOf("zcode"), model = " "))),
                emptyList(),
                emptyList(),
            ),
        )
    }

    // ─────────────────── 压缩配置解析 / 校验 ───────────────────

    private fun compactRoute(
        source: String = "a",
        target: String = "b",
        enabled: Boolean = true,
        client: String = "zcode",
    ): CompactRoute = CompactRoute(client = client, source = source, target = target, enabled = enabled)

    @Test
    fun compactParseMissingKeyDefaultsToEnabled() {
        assertEquals(CompactRoutes(), CompactRoutesConfig.parse(null))
        assertEquals(CompactRoutes(), CompactRoutesConfig.parse(JsonNull))
    }

    @Test
    fun compactParseRequiresEnabledAndRules() {
        assertCompactParseError("""{"rules": []}""", "缺少字段「enabled」")
        assertCompactParseError("""{"enabled": true}""", "缺少字段「rules」")
        assertCompactParseError("""{"enabled": true, "rules": {}}""", "字段「rules」必须是规则数组")
    }

    @Test
    fun compactParseRouteRequiresAllFields() {
        assertCompactParseError("""{"enabled": true, "rules": [{}]}""", "缺少字段「client」")
        assertCompactParseError("""{"enabled": true, "rules": [{"client": "zcode"}]}""", "缺少字段「source」")
        assertCompactParseError("""{"enabled": true, "rules": [{"client": "zcode", "source": "a"}]}""", "缺少字段「target」")
        assertCompactParseError("""{"enabled": true, "rules": [{"client": "zcode", "source": "a", "target": "b"}]}""", "缺少字段「enabled」")
        assertCompactParseError("""{"enabled": true, "rules": [{"client": "zcode", "source": "a", "target": "b", "enabled": true, "x": 1}]}""", "未知字段「x」")
    }

    private fun assertCompactParseError(raw: String, expectedFragment: String) {
        try {
            CompactRoutesConfig.parse(json(raw))
            fail("expected IllegalArgumentException for: $raw")
        } catch (error: IllegalArgumentException) {
            assertTrue("message=${error.message}", error.message!!.startsWith("压缩路由配置格式不正确"))
            assertTrue("message=${error.message}", error.message!!.contains(expectedFragment))
        }
    }

    @Test
    fun compactValidateErrorsMatchUpstream() {
        assertEquals(
            "压缩路由目前只支持 ZCode 客户端",
            CompactRoutesConfig.validate(CompactRoutes(enabled = true, rules = listOf(compactRoute(client = "codex")))),
        )
        assertEquals(
            "来源模型和压缩模型必须完整填写，模型 ID 不能超过 256 个字符或含控制字符",
            CompactRoutesConfig.validate(CompactRoutes(enabled = true, rules = listOf(compactRoute(source = " ")))),
        )
        assertEquals(
            "来源模型和压缩模型不能相同",
            CompactRoutesConfig.validate(CompactRoutes(enabled = true, rules = listOf(compactRoute(source = "A", target = "a")))),
        )
        assertEquals(
            "同一客户端的来源模型不能重复：a",
            CompactRoutesConfig.validate(
                // 重复判据用 modelKey（trim+小写）；报错文案带的是第二条规则未规整的 source。
                CompactRoutes(enabled = true, rules = listOf(compactRoute(source = "A"), compactRoute(source = "a", target = "c"))),
            ),
        )
        assertEquals(
            "压缩路由最多允许 200 条规则",
            CompactRoutesConfig.validate(
                CompactRoutes(enabled = true, rules = (1..201).map { index -> compactRoute(source = "s$index", target = "t$index") }),
            ),
        )
        assertNull(CompactRoutesConfig.validate(CompactRoutes(enabled = true, rules = listOf(compactRoute()))))
    }

    @Test
    fun compactRoutesToJsonRoundTrips() {
        val settings = CompactRoutes(enabled = false, rules = listOf(compactRoute(source = "a", target = "b", enabled = false)))
        assertEquals(settings, CompactRoutesConfig.parse(CompactRoutesConfig.routesToJson(settings)))
    }

    @Test
    fun compactClientsViewListsZCodeOnly() {
        val view = CompactRoutesConfig.clientsViewJson()
        assertEquals(1, view.size)
        val entry = view[0] as JsonObject
        assertEquals("\"zcode\"", entry["id"].toString())
        assertEquals("\"ZCode\"", entry["label"].toString())
    }

    @Test
    fun compactValidateModelsAgainstCatalogPreservesUnavailableRules() {
        val previous = CompactRoutes(enabled = true, rules = listOf(compactRoute(source = "old", target = "gone", enabled = true)))
        // 来源不可用且没保存过 → 报错。
        assertEquals(
            "来源模型「new」当前不可用，请刷新模型列表后重试",
            CompactRoutesConfig.validateModelsAgainstCatalog(
                CompactRoutes(enabled = true, rules = listOf(compactRoute(source = "new", target = "t"))),
                listOf("a"),
                previous,
            ),
        )
        // 同 client + 同 source 的旧规则存在 → 来源允许失效保留。
        // 目标换成新的不可用模型 → 不允许（不能把失效目标当作新选择）。
        assertEquals(
            "压缩模型「gone2」当前不可用，请重新选择或关闭该规则",
            CompactRoutesConfig.validateModelsAgainstCatalog(
                CompactRoutes(enabled = true, rules = listOf(compactRoute(source = "old", target = "gone2"))),
                emptyList(),
                previous,
            ),
        )
        // 目标保持不变 → 允许保留。
        assertNull(
            CompactRoutesConfig.validateModelsAgainstCatalog(
                CompactRoutes(enabled = true, rules = listOf(compactRoute(source = "old", target = "gone"))),
                emptyList(),
                previous,
            ),
        )
        // 关闭该规则后目标保持不变也允许。
        assertNull(
            CompactRoutesConfig.validateModelsAgainstCatalog(
                CompactRoutes(enabled = true, rules = listOf(compactRoute(source = "old", target = "gone", enabled = false))),
                emptyList(),
                previous,
            ),
        )
    }

    @Test
    fun compactStoreConflictMessageMatchesUpstream() {
        val store = CompactRoutesConfig.inMemoryStore()
        val first = store.current()
        try {
            store.save(CompactRoutes(enabled = true, rules = listOf(compactRoute())), "stale-revision")
            fail("expected RoutesConflictException")
        } catch (error: RoutesConflictException) {
            assertEquals("压缩路由已在其他位置修改，请重新读取后再保存；当前草稿未丢失", error.message)
        }
        val saved = store.save(CompactRoutes(enabled = true, rules = listOf(compactRoute())), first.revision)
        assertEquals(sha256Hex(CompactRoutesConfig.routesToJson(saved.settings.getOrThrow()).toString()), saved.revision)
    }

    // ─────────────────── 标题请求识别 ───────────────────

    private fun titleBody(vararg messages: JsonObject): JsonObject = buildJsonObject {
        put("messages", buildJsonArray { messages.forEach { add(it) } })
    }

    private fun message(role: String, content: JsonElement): JsonObject = buildJsonObject {
        put("role", JsonPrimitive(role))
        put("content", content)
    }

    private fun text(text: String): JsonElement = JsonPrimitive(text)

    @Test
    fun codexTitleViaSubagentHeader() {
        val settings = activeTitle(titleRule(clients = listOf("codex"), model = "title-model"))
        val hit = TitleCompactRouting.titleClientForRequest(
            "Codex",
            headers("X-Openai-Subagent" to "thread_title"),
            titleBody(),
            responses = false,
            activeSettings = settings,
        )
        assertEquals("codex", hit)
        // 非标题 kind：立即返回 null，不落回后续判据。
        val miss = TitleCompactRouting.titleClientForRequest(
            "Codex",
            headers("x-openai-subagent" to "review"),
            buildJsonObject {
                put("client_metadata", buildJsonObject {
                    put("x-codex-turn-metadata", JsonPrimitive("""{"thread_source":"thread_title"}"""))
                })
            },
            responses = false,
            activeSettings = settings,
        )
        assertNull(miss)
    }

    @Test
    fun codexTitleViaBodyMetadataObjectOrString() {
        val settings = activeTitle(titleRule(clients = listOf("codex")))
        val asObject = TitleCompactRouting.titleClientForRequest(
            "Codex",
            emptyMap(),
            buildJsonObject {
                put("client_metadata", buildJsonObject {
                    put("x-codex-turn-metadata", buildJsonObject { put("thread_source", JsonPrimitive("title_generation")) })
                })
            },
            responses = false,
            activeSettings = settings,
        )
        assertEquals("codex", asObject)
        val asHeader = TitleCompactRouting.titleClientForRequest(
            "Codex",
            headers("X-Codex-Turn-Metadata" to """{"thread_source": " thread_title_reconsideration "}"""),
            titleBody(),
            responses = false,
            activeSettings = settings,
        )
        assertEquals("codex", asHeader)
    }

    @Test
    fun codexTitleFlatThreadSourceAndExclusions() {
        val settings = activeTitle(titleRule(clients = listOf("codex")))
        val legacy = TitleCompactRouting.titleClientForRequest(
            "Codex",
            emptyMap(),
            buildJsonObject { put("client_metadata", buildJsonObject { put("thread_source", JsonPrimitive("thread_title")) }) },
            responses = false,
            activeSettings = settings,
        )
        assertEquals("codex", legacy)
        // user / subagent / 空白不算标题；"user" 会继续落回平铺判据。
        val excluded = TitleCompactRouting.titleClientForRequest(
            "Codex",
            headers("x-codex-turn-metadata" to """{"thread_source":"user"}"""),
            titleBody(),
            responses = false,
            activeSettings = settings,
        )
        assertNull(excluded)
    }

    @Test
    fun titleDetectionRequiresActiveSettingsAndMatchRule() {
        val headersOnly = headers("x-openai-subagent" to "thread_title")
        val body = titleBody()
        // 没有生效配置 → null。
        assertNull(TitleCompactRouting.titleClientForRequest("Codex", headersOnly, body, false, null))
        // 生效但该客户端没有规则 → null。
        val otherClient = activeTitle(titleRule(clients = listOf("zcode")))
        assertNull(TitleCompactRouting.titleClientForRequest("Codex", headersOnly, body, false, otherClient))
    }

    @Test
    fun zcodeTitleDetection() {
        val settings = activeTitle(titleRule(clients = listOf("zcode")))
        val preamble = "Generate a concise title for this coding session."
        val hit = TitleCompactRouting.titleClientForRequest(
            "ZCode",
            emptyMap(),
            titleBody(
                message("system", text("$preamble\nBe terse.")),
                message("user", text("Fix the login bug")),
            ),
            responses = false,
            activeSettings = settings,
        )
        assertEquals("zcode", hit)
        // 超过两条消息是正常对话。
        assertNull(
            TitleCompactRouting.titleClientForRequest(
                "ZCode",
                emptyMap(),
                titleBody(
                    message("system", text(preamble)),
                    message("user", text("hi")),
                    message("assistant", text("hello")),
                ),
                responses = false,
                activeSettings = settings,
            ),
        )
        // 没有 system 前缀或没有 user 素材。
        assertNull(
            TitleCompactRouting.titleClientForRequest(
                "ZCode",
                emptyMap(),
                titleBody(message("system", text("other")), message("user", text("x"))),
                responses = false,
                activeSettings = settings,
            ),
        )
        assertNull(
            TitleCompactRouting.titleClientForRequest(
                "ZCode",
                emptyMap(),
                titleBody(message("system", text(preamble))),
                responses = false,
                activeSettings = settings,
            ),
        )
    }

    @Test
    fun titleDetectionRejectsToolTraffic() {
        val settings = activeTitle(titleRule(clients = listOf("zcode")))
        val preamble = "Generate a concise title for this coding session."
        val base = listOf(message("system", text(preamble)), message("user", text("x")))
        fun bodyWith(vararg extra: JsonObject): JsonObject = titleBody(*(base + extra).toTypedArray())
        // tools 数组非空。
        assertNull(
            TitleCompactRouting.titleClientForRequest(
                "ZCode",
                emptyMap(),
                buildJsonObject {
                    put("messages", buildJsonArray { base.forEach { add(it) } })
                    put("tools", buildJsonArray { add(buildJsonObject { put("name", JsonPrimitive("read")) }) })
                },
                responses = false,
                activeSettings = settings,
            ),
        )
        // tool_choice 只要存在就拒绝。
        assertNull(
            TitleCompactRouting.titleClientForRequest(
                "ZCode",
                emptyMap(),
                buildJsonObject {
                    put("messages", buildJsonArray { base.forEach { add(it) } })
                    put("tool_choice", JsonNull)
                },
                responses = false,
                activeSettings = settings,
            ),
        )
        // tool / function 角色或 tool_calls 非空。
        assertNull(
            TitleCompactRouting.titleClientForRequest(
                "ZCode",
                emptyMap(),
                bodyWith(message("tool", text("{}"))),
                responses = false,
                activeSettings = settings,
            ),
        )
        assertNull(
            TitleCompactRouting.titleClientForRequest(
                "ZCode",
                emptyMap(),
                bodyWith(message("function", text("{}"))),
                responses = false,
                activeSettings = settings,
            ),
        )
        assertNull(
            TitleCompactRouting.titleClientForRequest(
                "ZCode",
                emptyMap(),
                bodyWith(buildJsonObject {
                    put("role", JsonPrimitive("assistant"))
                    put("content", JsonNull)
                    put("tool_calls", buildJsonArray { add(buildJsonObject { put("id", JsonPrimitive("1")) }) })
                }),
                responses = false,
                activeSettings = settings,
            ),
        )
    }

    @Test
    fun claudeTitleDetectionBothDashes() {
        val settings = activeTitle(titleRule(clients = listOf("claude-code")))
        listOf(
            "Please write a 5-10 word title for this conversation: fix bug",
            "Please write a 5–10 word title for this conversation: fix bug",
        ).forEach { prompt ->
            assertEquals(
                "claude-code",
                TitleCompactRouting.titleClientForRequest(
                    "Claude Code",
                    emptyMap(),
                    titleBody(message("user", text(prompt))),
                    responses = false,
                    activeSettings = settings,
                ),
            )
        }
        assertNull(
            TitleCompactRouting.titleClientForRequest(
                "Claude Code",
                emptyMap(),
                titleBody(message("user", text("Please summarize this"))),
                responses = false,
                activeSettings = settings,
            ),
        )
    }

    @Test
    fun responsesModeReadsInputAndRejectsFunctionItems() {
        val settings = activeTitle(titleRule(clients = listOf("claude-code")))
        val prompt = "Please write a 5-10 word title: sum it up"
        val hit = TitleCompactRouting.titleClientForRequest(
            "Claude Code",
            emptyMap(),
            buildJsonObject {
                put("input", buildJsonArray { add(message("user", text(prompt))) })
            },
            responses = true,
            activeSettings = settings,
        )
        assertEquals("claude-code", hit)
        // input 里出现 function_call / function_call_output / custom_tool_call → 拒绝。
        listOf("function_call", "function_call_output", "custom_tool_call").forEach { type ->
            assertNull(
                TitleCompactRouting.titleClientForRequest(
                    "Claude Code",
                    emptyMap(),
                    buildJsonObject {
                        put("input", buildJsonArray {
                            add(message("user", text(prompt)))
                            add(buildJsonObject { put("type", JsonPrimitive(type)) })
                        })
                    },
                    responses = true,
                    activeSettings = settings,
                ),
            )
        }
    }

    @Test
    fun titleDetectionMultiPartContentJoinsText() {
        val settings = activeTitle(titleRule(clients = listOf("claude-code")))
        // 内容块数组：各块文本按换行拼接后做前缀匹配。
        val hit = TitleCompactRouting.titleClientForRequest(
            "Claude Code",
            emptyMap(),
            titleBody(message("user", buildJsonArray {
                add(buildJsonObject { put("type", JsonPrimitive("text")); put("text", JsonPrimitive("Please write a 5-10 word title")) })
                add(buildJsonObject { put("type", JsonPrimitive("text")); put("text", JsonPrimitive(": rest")) })
            })),
            responses = false,
            activeSettings = settings,
        )
        assertEquals("claude-code", hit)
    }

    // ─────────────────── 压缩请求识别 ───────────────────

    // 与实现里一致的 ZCode 压缩模板常量（来源 core/compact/prompt.ts）。
    private val testPreamble: String =
        "CRITICAL: Respond with TEXT ONLY. Do NOT call any tools.\n\n" +
            "- Do NOT use Read, Bash, Grep, Glob, Edit, Write, or ANY other tool.\n" +
            "- You already have all the context you need in the conversation above.\n" +
            "- Tool calls will be REJECTED and will waste your only turn — you will fail the task.\n" +
            "- Your entire response must be plain text: an <analysis> block followed by a <summary> block.\n\n"

    private val testTask: String =
        "Your task is to create a detailed summary of the conversation so far, " +
            "paying close attention to the user's explicit requests and your previous actions."

    private val testTrailer: String =
        "\n\nREMINDER: Do NOT call any tools. Respond with plain text only — an <analysis> block " +
            "followed by a <summary> block. Tool calls will be rejected and you will fail the task."

    private val testStructure: List<String> = listOf(
        "This summary should be thorough in capturing technical details, code patterns, and architectural decisions",
        "Before providing your final summary, wrap your analysis in <analysis> tags",
        "Your summary should include the following sections:",
        "1. Primary Request and Intent:",
        "6. All user messages:",
        "9. Optional Next Step:",
        "Here's an example of how your output should be structured:",
        "</summary>\n</example>",
        "Please provide your summary based on the conversation so far, following this structure",
    )

    private fun compactTemplate(): String =
        testPreamble + testTask + "\n\n" + testStructure.joinToString("\n\n") { it } + testTrailer

    private fun compactSnapshot(settings: CompactRoutes?): RoutesSnapshot<CompactRoutes> =
        if (settings == null) {
            // 形状非法（缺 rules）→ 快照进入失败分支，识别逻辑与上游一致：不拦、继续判。
            CompactRoutesConfig.snapshot(json("""{"enabled": true}"""))
        } else {
            RoutesSnapshot(Result.success(settings), "rev")
        }

    @Test
    fun compactTemplateMatchesFullTemplate() {
        assertTrue(TitleCompactRouting.compactTemplateMatches(compactTemplate()))
        // CRLF 归一化 + 首尾空白。
        assertTrue(TitleCompactRouting.compactTemplateMatches("  " + compactTemplate().replace("\n", "\r\n") + "\n"))
        // 缺 trailer。
        assertFalse(TitleCompactRouting.compactTemplateMatches(testPreamble + testTask + testStructure.joinToString("\n\n")))
        // 缺 preamble。
        assertFalse(TitleCompactRouting.compactTemplateMatches(testTask + testStructure.joinToString("\n\n") + testTrailer))
        // 标记乱序（结构段顺序敏感）。
        val shuffled = listOf(testStructure[1], testStructure[0]) + testStructure.drop(2)
        assertFalse(TitleCompactRouting.compactTemplateMatches(testPreamble + testTask + "\n\n" + shuffled.joinToString("\n\n") + testTrailer))
        // 缺一个标记。
        assertFalse(TitleCompactRouting.compactTemplateMatches(testPreamble + testTask + "\n\n" + testStructure.dropLast(1).joinToString("\n\n") + testTrailer))
        // 完全无关的文本。
        assertFalse(TitleCompactRouting.compactTemplateMatches("hello world"))
    }

    @Test
    fun compactClientForRequestChatStringContent() {
        val snapshot = compactSnapshot(CompactRoutes(enabled = true, rules = listOf(compactRoute())))
        val body = titleBody(
            message("assistant", text("earlier answer")),
            message("user", text(compactTemplate())),
        )
        assertEquals("zcode", TitleCompactRouting.compactClientForRequest("ZCode", body, CompactRequestFormat.CHAT, snapshot))
        // 孤立粘贴模板（没有助手前文）不算。
        assertNull(
            TitleCompactRouting.compactClientForRequest(
                "ZCode",
                titleBody(message("user", text(compactTemplate()))),
                CompactRequestFormat.CHAT,
                snapshot,
            ),
        )
        // 最后一条不是 user。
        assertNull(
            TitleCompactRouting.compactClientForRequest(
                "ZCode",
                titleBody(message("assistant", text(compactTemplate()))),
                CompactRequestFormat.CHAT,
                snapshot,
            ),
        )
        // 客户端不是 ZCode（大小写敏感）。
        assertNull(
            TitleCompactRouting.compactClientForRequest(
                "zcode",
                body,
                CompactRequestFormat.CHAT,
                snapshot,
            ),
        )
    }

    @Test
    fun compactClientForRequestArrayContentAndFormats() {
        val snapshot = compactSnapshot(CompactRoutes(enabled = true, rules = listOf(compactRoute())))
        val anthropicBody = titleBody(
            message("assistant", text("a")),
            message("user", buildJsonArray {
                add(buildJsonObject { put("type", JsonPrimitive("text")); put("text", JsonPrimitive(compactTemplate())) })
            }),
        )
        assertEquals("zcode", TitleCompactRouting.compactClientForRequest("ZCode", anthropicBody, CompactRequestFormat.ANTHROPIC, snapshot))
        // Anthropic 形态的 text 块在 RESPONSES 语义下不认（要求 input_text）。
        assertNull(TitleCompactRouting.compactClientForRequest("ZCode", anthropicBody, CompactRequestFormat.RESPONSES, snapshot))
        val responsesBody = buildJsonObject {
            put("input", buildJsonArray {
                add(buildJsonObject { put("type", JsonPrimitive("function_call")) })
                add(buildJsonObject {
                    put("role", JsonPrimitive("user"))
                    put("content", buildJsonArray {
                        add(buildJsonObject { put("type", JsonPrimitive("input_text")); put("text", JsonPrimitive(compactTemplate())) })
                    })
                })
            })
        }
        assertEquals("zcode", TitleCompactRouting.compactClientForRequest("ZCode", responsesBody, CompactRequestFormat.RESPONSES, snapshot))
    }

    @Test
    fun compactClientForRequestHonoursConfigGate() {
        val body = titleBody(message("assistant", text("a")), message("user", text(compactTemplate())))
        // 总开关关闭。
        assertNull(
            TitleCompactRouting.compactClientForRequest(
                "ZCode", body, CompactRequestFormat.CHAT,
                compactSnapshot(CompactRoutes(enabled = false, rules = listOf(compactRoute()))),
            ),
        )
        // 规则为空。
        assertNull(
            TitleCompactRouting.compactClientForRequest(
                "ZCode", body, CompactRequestFormat.CHAT,
                compactSnapshot(CompactRoutes(enabled = true, rules = emptyList())),
            ),
        )
        // 快照解析失败 → 与上游一致继续判。
        assertEquals(
            "zcode",
            TitleCompactRouting.compactClientForRequest("ZCode", body, CompactRequestFormat.CHAT, compactSnapshot(null)),
        )
    }

    // ─────────────────── 改写痕迹 ───────────────────

    @Test
    fun markAndTakeRouteRoundTrip() {
        val body = json("""{"model": "m", "messages": []}""")
        val marked = TitleCompactRouting.markRouted(body, TitleCompactRouting.TITLE_ROUTE_FIELD, "source-model", "target-model", "zcode")
        val route = marked[TitleCompactRouting.TITLE_ROUTE_FIELD] as JsonObject
        assertEquals("\"source-model\"", route["source"].toString())
        assertEquals("\"target-model\"", route["target"].toString())
        assertEquals("\"zcode\"", route["client"].toString())
        val (rest, value) = TitleCompactRouting.takeRoute(marked, TitleCompactRouting.TITLE_ROUTE_FIELD)!!
        assertEquals(body, rest)
        assertEquals(route, value)
        assertNull(TitleCompactRouting.takeRoute(body, TitleCompactRouting.TITLE_ROUTE_FIELD))
    }

    // ─────────────────── 参数清理 ───────────────────

    @Test
    fun clearSourceReasoningRemovesAllKeys() {
        val body = json(
            """
            {
              "model": "m",
              "reasoning_effort": "high",
              "reasoningEffort": "high",
              "effort": "low",
              "reasoning": {"max": 1},
              "thinking": true,
              "enable_thinking": true,
              "thinking_budget": 1024,
              "output_config": {"effort": "high", "keep": 1},
              "generationConfig": {"thinkingConfig": {"x": 1}, "temperature": 0.5},
              "generation_config": {"thinking_config": {}}
            }
            """.trimIndent(),
        )
        val cleaned = CompactRoutingParameters.clearSourceReasoning(body)
        listOf("reasoning_effort", "reasoningEffort", "effort", "reasoning", "thinking", "enable_thinking", "thinking_budget")
            .forEach { key -> assertFalse(cleaned.containsKey(key)) }
        assertEquals(1, (cleaned["output_config"] as JsonObject).size)
        assertEquals(1, (cleaned["generationConfig"] as JsonObject).size)
        // thinking_config 清空后整个 generation_config 被移除。
        assertFalse(cleaned.containsKey("generation_config"))
    }

    @Test
    fun clearSourceReasoningDropsEmptiedParents() {
        val body = json(
            """
            {
              "output_config": {"effort": "high"},
              "generationConfig": {"thinkingConfig": {"x": 1}}
            }
            """.trimIndent(),
        )
        val cleaned = CompactRoutingParameters.clearSourceReasoning(body)
        assertFalse(cleaned.containsKey("output_config"))
        assertFalse(cleaned.containsKey("generationConfig"))
    }

    @Test
    fun capOutputOnlyCapsUnsignedNumbersAboveLimit() {
        val body = json(
            """
            {
              "max_tokens": 99999,
              "max_completion_tokens": 4,
              "max_tokens_str": "99999",
              "max_tokens_float": 99999.5,
              "other": 1
            }
            """.trimIndent(),
        )
        // 无上限（null）或非法上限不收口。
        assertEquals(body, CompactRoutingParameters.capOutput(body, null))
        assertEquals(body, CompactRoutingParameters.capOutput(body, 0L))
        val capped = CompactRoutingParameters.capOutput(body, 8192L)
        assertEquals("8192", capped["max_tokens"].toString())
        assertEquals("4", capped["max_completion_tokens"].toString())
        assertEquals("\"99999\"", capped["max_tokens_str"].toString())
        assertEquals("99999.5", capped["max_tokens_float"].toString())
    }
}
