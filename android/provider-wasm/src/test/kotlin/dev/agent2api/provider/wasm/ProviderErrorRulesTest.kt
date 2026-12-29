package dev.agent2api.provider.wasm

import com.agent2api.core.AccountErrorSemantics
import com.agent2api.core.CooldownMode
import com.agent2api.core.CooldownScope
import com.agent2api.core.DeclaredErrorPolicy
import com.agent2api.core.ErrorAction
import com.agent2api.core.ErrorKind
import com.agent2api.provider.AccountErrorSemantic
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * provider-wasm 宿主侧 `provider.info` 错误声明查询面的端到端测试：
 * 握手 JSON → `com.agent2api.core.ErrorRules` 解析 → 本模块 `ProviderErrorRules` 查询。
 *
 * 期望值逐条对照上游 `core/plugin_host/error_rules.rs`（v3.7.6）及其单测
 * `parses_and_bounds_error_semantics_strictly`；解析/裁剪规则本身在 gateway-core 的
 * `ErrorRulesTest` 里另有覆盖，这里验证的是 WASM 模块可见性、宿主查询 API 语义与
 * 与 `AccountErrorSemantics` 的回调接线。
 */
class ProviderErrorRulesTest {
    private fun parse(raw: String): ProviderErrorRules = ProviderErrorRules.parse(Json.parseToJsonElement(raw))

    private fun ruleJson(
        id: String,
        name: String = "n",
        kind: String = "unknown",
        action: String = "return_error",
        cooldown: String = "none",
        extra: String = "",
    ): String = """{"id":"$id","name":"$name","kind":"$kind","action":"$action","cooldown":"$cooldown"$extra}"""

    @Test
    fun parsesAndBoundsSemanticsLikeUpstreamVector() {
        // 上游单测同款：40 组、每组声明顺序 take(32)，其中 1 组非法语义被跳过；
        // 首组 80 个码裁剪到 64；第三组 200 个 'a' 裁剪到 128 字符、全空白码丢弃。
        val manyCodes = JsonArray((0 until 80).map { JsonPrimitive("code_$it") })
        val entries: List<JsonElement> = (0 until 40).map { index ->
            when (index) {
                0 -> buildJsonObject {
                    put("semantic", "relogin_required")
                    put("codes", manyCodes)
                }
                1 -> buildJsonObject {
                    put("semantic", "unknown_semantic")
                    put("codes", buildJsonArray { add(JsonPrimitive("ignored_code")) })
                }
                2 -> buildJsonObject {
                    put("semantic", "refresh_unconfirmed")
                    put("codes", buildJsonArray {
                        add(JsonPrimitive("a".repeat(200)))
                        add(JsonPrimitive("   "))
                        add(JsonPrimitive("ok_code"))
                    })
                }
                else -> buildJsonObject {
                    put("semantic", "no_usage_retry")
                    put("codes", buildJsonArray { add(JsonPrimitive("entry_$index")) })
                }
            }
        }
        val reply = buildJsonArray {
            add(buildJsonObject {
                put("id", "demo")
                put("error_semantics", JsonArray(entries))
            })
            add(buildJsonObject {
                put("id", "camel")
                put("errorSemantics", buildJsonArray {
                    add(buildJsonObject {
                        put("semantic", "account_ineligible")
                        put("codes", buildJsonArray { add(JsonPrimitive("camel_code")) })
                    })
                })
            })
        }

        val rules = ProviderErrorRules.parse(reply)

        // BTreeMap / TreeMap：provider id 按 UTF-8 字节序（'c' < 'd'）。
        assertEquals(listOf("camel", "demo"), rules.providers.toList())
        val demo = rules.forProvider("demo")
        assertEquals(31, demo.semantics.size)
        assertEquals(AccountErrorSemantic.RELOGIN_REQUIRED, demo.semantics[0].semantic)
        assertEquals(64, demo.semantics[0].codes.size)
        assertEquals("code_63", demo.semantics[0].codes.last())
        assertEquals(AccountErrorSemantic.REFRESH_UNCONFIRMED, demo.semantics[1].semantic)
        assertEquals(128, demo.semantics[1].codes[0].length)
        assertEquals(128, demo.semantics[1].codes[0].toByteArray(Charsets.UTF_8).size)
        assertEquals("ok_code", demo.semantics[1].codes[1])
        assertEquals(2, demo.semantics[1].codes.size)

        val camel = rules.forProvider("camel")
        assertEquals(1, camel.semantics.size)
        assertEquals(AccountErrorSemantic.ACCOUNT_INELIGIBLE, camel.semantics[0].semantic)
        assertEquals(listOf("camel_code"), camel.semantics[0].codes)
        assertTrue(demo.classifications.isEmpty() && demo.rules.isEmpty())
    }

    @Test
    fun nonArrayRepliesAndInvalidProviderIdsAreIgnored() {
        assertTrue(ProviderErrorRules.parse(null).isEmpty)
        assertTrue(ProviderErrorRules.parseJson(null).isEmpty)
        assertTrue(ProviderErrorRules.parseJson("").isEmpty)
        assertTrue(ProviderErrorRules.parseJson("not json").isEmpty)
        assertTrue(ProviderErrorRules.parseJson("""{"id":"demo","error_semantics":[]}""").isEmpty)
        assertTrue(ProviderErrorRules.parseJson("null").isEmpty)

        val id128 = "x".repeat(128)
        val id129 = "x".repeat(129)
        val id257Bytes = "码".repeat(86) // 258 UTF-8 bytes, 86 chars
        val reply = buildJsonArray {
            add(buildJsonObject {
                put("id", 7)
                put("error_semantics", buildJsonArray { add(buildJsonObject { put("semantic", "relogin_required"); put("codes", buildJsonArray { add(JsonPrimitive("n")) }) }) })
            })
            add(buildJsonObject {
                put("id", "   ")
                put("error_semantics", buildJsonArray { add(buildJsonObject { put("semantic", "relogin_required"); put("codes", buildJsonArray { add(JsonPrimitive("n")) }) }) })
            })
            add(buildJsonObject {
                put("id", id129)
                put("error_semantics", buildJsonArray { add(buildJsonObject { put("semantic", "relogin_required"); put("codes", buildJsonArray { add(JsonPrimitive("n")) }) }) })
            })
            add(buildJsonObject {
                put("id", id257Bytes)
                put("error_semantics", buildJsonArray { add(buildJsonObject { put("semantic", "relogin_required"); put("codes", buildJsonArray { add(JsonPrimitive("n")) }) }) })
            })
            add(JsonPrimitive("not an object"))
            add(buildJsonObject {
                put("id", "  $id128  ")
                put("error_semantics", buildJsonArray { add(buildJsonObject { put("semantic", "no_usage_retry"); put("codes", buildJsonArray { add(JsonPrimitive("ok")) }) }) })
            })
        }

        val rules = ProviderErrorRules.parse(reply)

        // 只有 128 字节的 id 经 trim 后保留；129 字节、86 个汉字（258 字节）、非字符串 id 全部丢弃。
        assertEquals(listOf(id128), rules.providers.toList())
        assertEquals(AccountErrorSemantic.NO_USAGE_RETRY, rules.semanticFor(id128, "ok"))
        assertNull(rules.semanticFor(id129, "n"))
        assertNull(rules.semanticFor(id257Bytes, "n"))
    }

    @Test
    fun invalidSemanticEntriesAreSkippedWithoutFailingOtherEntries() {
        val reply = buildJsonArray {
            add(buildJsonObject {
                put("id", "demo")
                put("error_semantics", buildJsonArray {
                    add(buildJsonObject { put("semantic", 7); put("codes", buildJsonArray { add(JsonPrimitive("a")) }) })
                    add(buildJsonObject { put("semantic", "relogin_required"); put("codes", "x") })
                    add(buildJsonObject {
                        put("semantic", "relogin_required")
                        put("codes", buildJsonArray { add(JsonPrimitive("ok")); add(JsonPrimitive(7)) })
                    })
                    add(buildJsonObject { put("codes", buildJsonArray { add(JsonPrimitive("a")) }) })
                    add(buildJsonObject { put("semantic", "RELOGIN_REQUIRED"); put("codes", buildJsonArray { add(JsonPrimitive("a")) }) })
                    add(buildJsonObject { put("semantic", "relogin_required"); put("codes", buildJsonArray { add(JsonPrimitive("only_ok")) }) })
                })
            })
        }

        val demo = ProviderErrorRules.parse(reply).forProvider("demo")

        assertEquals(1, demo.semantics.size)
        assertEquals(AccountErrorSemantic.RELOGIN_REQUIRED, demo.semantics[0].semantic)
        assertEquals(listOf("only_ok"), demo.semantics[0].codes)
    }

    @Test
    fun semanticCodesAreLimitedByUtf8BytesAfterCharTrim() {
        // 上游 clean_text 先按字符裁到 128，再按 UTF-8 字节数 <= 128 过滤：
        // 42 个汉字 = 126 字节保留；50 个汉字 = 150 字节被丢弃（即使只有 50 个字符）。
        val cjk42 = "码".repeat(42)
        val cjk50 = "码".repeat(50)
        val reply = buildJsonArray {
            add(buildJsonObject {
                put("id", "cjk")
                put("error_semantics", buildJsonArray {
                    add(buildJsonObject {
                        put("semantic", "relogin_required")
                        put("codes", buildJsonArray { add(JsonPrimitive(cjk50)) })
                    })
                    add(buildJsonObject {
                        put("semantic", "quota_exhausted")
                        put("codes", buildJsonArray { add(JsonPrimitive(cjk42)); add(JsonPrimitive("plain")) })
                    })
                })
            })
        }

        val rules = ProviderErrorRules.parse(reply)

        assertEquals(1, rules.forProvider("cjk").semantics.size)
        assertEquals(AccountErrorSemantic.QUOTA_EXHAUSTED, rules.semanticFor("cjk", cjk42))
        assertNull(rules.semanticFor("cjk", cjk50))
        assertNull(rules.semanticForAny(cjk50))
    }

    @Test
    fun duplicateProviderIdsOverwriteOnlyWithNonEmptyDeclarations() {
        val reply = buildJsonArray {
            add(buildJsonObject {
                put("id", "demo")
                put("error_semantics", buildJsonArray { add(buildJsonObject { put("semantic", "quota_exhausted"); put("codes", buildJsonArray { add(JsonPrimitive("first")) }) }) })
            })
            add(buildJsonObject {
                put("id", "demo")
                put("futureField", true)
            })
            add(buildJsonObject {
                put("id", "swap")
                put("error_semantics", buildJsonArray { add(buildJsonObject { put("semantic", "quota_exhausted"); put("codes", buildJsonArray { add(JsonPrimitive("old")) }) }) })
            })
            add(buildJsonObject {
                put("id", "swap")
                put("error_semantics", buildJsonArray { add(buildJsonObject { put("semantic", "service_restricted"); put("codes", buildJsonArray { add(JsonPrimitive("new")) }) }) })
            })
        }

        val rules = ProviderErrorRules.parse(reply)

        assertEquals(AccountErrorSemantic.QUOTA_EXHAUSTED, rules.semanticFor("demo", "first"))
        assertEquals(AccountErrorSemantic.SERVICE_RESTRICTED, rules.semanticFor("swap", "new"))
        assertNull(rules.semanticFor("swap", "old"))
    }

    @Test
    fun semanticLookupsFollowUpstreamMatchRules() {
        val rules = parse(
            """[
              {"id":"b","error_semantics":[{"semantic":"quota_exhausted","codes":["shared","only_b"]}]},
              {"id":"A","error_semantics":[{"semantic":"relogin_required","codes":["shared","only_a"]}]},
              {"id":"dup","error_semantics":[
                {"semantic":"no_usage_retry","codes":["x"]},
                {"semantic":"quota_exhausted","codes":["x"]}
              ]}
            ]""",
        )

        // 同一 provider 内先声明的条目优先。
        assertEquals(AccountErrorSemantic.NO_USAGE_RETRY, rules.semanticFor("dup", "x"))
        // 跨插件查询按 provider id 升序（'A' < 'b'）。
        assertEquals(AccountErrorSemantic.RELOGIN_REQUIRED, rules.semanticForAny("shared"))
        assertEquals(AccountErrorSemantic.RELOGIN_REQUIRED, rules.semanticForAny("only_a"))
        assertEquals(AccountErrorSemantic.QUOTA_EXHAUSTED, rules.semanticForAny("only_b"))
        // 精确匹配、不 trim、大小写敏感；空参数不命中。
        assertEquals(AccountErrorSemantic.QUOTA_EXHAUSTED, rules.semanticFor("b", "only_b"))
        assertNull(rules.semanticFor("B", "only_b"))
        assertNull(rules.semanticFor("b", " only_b"))
        assertNull(rules.semanticFor("", "only_b"))
        assertNull(rules.semanticFor("b", ""))
        assertNull(rules.semanticForAny(""))
        assertNull(rules.semanticForAny("missing"))
        assertNull(rules.semanticFor("unknown-provider", "shared"))

        // 宿主便捷回调：provider 为 null/空 ⇒ 跨插件；否则只查该插件。
        assertEquals(AccountErrorSemantic.RELOGIN_REQUIRED, rules.lookup(null, "only_a"))
        assertEquals(AccountErrorSemantic.RELOGIN_REQUIRED, rules.lookup("", "only_a"))
        assertEquals(AccountErrorSemantic.RELOGIN_REQUIRED, rules.lookup("   ", "only_a"))
        assertEquals(AccountErrorSemantic.QUOTA_EXHAUSTED, rules.lookup(" b ", " only_b "))
        assertNull(rules.lookup("b", "   "))
        assertEquals(AccountErrorSemantic.QUOTA_EXHAUSTED, rules.lookup("b", "only_b"))
        assertNull(rules.lookup("A", "only_b"))
    }

    @Test
    fun ruleDefaultsCanonicalIdActionRemapAndIgnoredFields() {
        val rules = parse(
            """[{"id":"  demo  ","error_rules":[
                 {"id":"  my rule!  ","name":" Limit ","kind":"rate_limit","action":"refresh_then_switch","cooldown":"fixed","resends":9,"extraKinds":["auth"]},
                 {"id":"auth-refresh","name":"Auth","kind":"auth","action":"refresh_then_switch","cooldown":"upstream","enabled":false},
                 {"id":"  ","name":"empty id","kind":"unknown","action":"return_error","cooldown":"none"},
                 {"id":"   ","name":"empty name","kind":"unknown","action":"return_error","cooldown":"none"}
               ]}]""",
        )

        val policy = rules.forProvider("demo")
        // pluginRuleId 保留 clean_text 结果（trim + 去控制字符，内部空格不删）；
        // 只有完整 rule.id 走 canonical_id。
        assertEquals(listOf("my rule!", "auth-refresh"), policy.rules.map { it.pluginRuleId })

        val first = policy.rules[0]
        // 上游 canonical_id：trim → 仅保留 ASCII 字母数字与 - _ . → 取前 64 字符。
        assertEquals("plugin:demo:myrule", first.rule.id)
        // 上游 clean_text(&entry.name, 100) 只 trim / 去控制字符 / 截断，不改大小写。
        assertEquals("Limit", first.rule.name)
        assertEquals("demo", first.rule.provider)
        assertEquals("my rule!", first.pluginRuleId)
        assertEquals(ErrorKind.RATE_LIMIT, first.rule.kind)
        // 非 auth 的 refresh_then_switch 被改写成 switch_account。
        assertEquals(ErrorAction.SWITCH_ACCOUNT, first.rule.action)
        assertEquals(CooldownMode.FIXED, first.rule.cooldown)
        // 缺省值：reason "", statuses [], code "", model "", enabled true, 60 / 1800, exponential false, scope auto。
        assertEquals("", first.reason)
        assertEquals(emptyList<Int>(), first.rule.statuses)
        assertEquals("", first.rule.code)
        assertEquals("", first.rule.model)
        assertTrue(first.rule.enabled)
        assertEquals(60L, first.rule.fallbackSeconds)
        assertEquals(1800L, first.rule.fallbackCapSeconds)
        assertTrue(!first.rule.exponential)
        assertEquals(CooldownScope.AUTO, first.rule.scope)
        // 插件清单不接受单独重发条件：resends / intervalSeconds 忽略，恒为 null；extraKinds 恒为空。
        assertNull(first.rule.resends)
        assertNull(first.rule.intervalSeconds)
        assertTrue(first.rule.extraKinds.isEmpty())

        // auth 保留 refresh_then_switch；enabled=false 透传。
        val auth = policy.rules[1]
        assertEquals(ErrorKind.AUTH, auth.rule.kind)
        assertEquals(ErrorAction.REFRESH_THEN_SWITCH, auth.rule.action)
        assertTrue(!auth.rule.enabled)
    }

    @Test
    fun fallbackSecondsAndCapAreClampedWithCamelAndSnakeAliases() {
        val rules = parse(
            """[{"id":"clamp","error_rules":[
                 {"id":"zero","name":"z","kind":"auth","action":"switch_account","cooldown":"none","fallbackSeconds":0,"fallbackCapSeconds":999999},
                 {"id":"snake","name":"s","kind":"auth","action":"switch_account","cooldown":"none","fallback_seconds":600,"fallback_cap_seconds":3600},
                 {"id":"dup-alias","name":"d","kind":"auth","action":"switch_account","cooldown":"none","fallbackSeconds":10,"fallback_seconds":20},
                 {"id":"float","name":"f","kind":"auth","action":"switch_account","cooldown":"none","fallbackSeconds":60.5},
                 {"id":"string","name":"st","kind":"auth","action":"switch_account","cooldown":"none","fallbackSeconds":"60"},
                 {"id":"negative","name":"neg","kind":"auth","action":"switch_account","cooldown":"none","fallbackSeconds":-1},
                 {"id":"max","name":"m","kind":"auth","action":"switch_account","cooldown":"none","fallbackSeconds":18446744073709551615},
                 {"id":"cap-below","name":"c","kind":"auth","action":"switch_account","cooldown":"none","fallbackSeconds":7000,"fallbackCapSeconds":100}
               ]}]""",
        )

        val byId = rules.forProvider("clamp").rules.associateBy { it.pluginRuleId }
        // 非整数 / 字符串 / 负数 / 别名重复都让整条规则被跳过。
        assertEquals(setOf("zero", "snake", "max", "cap-below"), byId.keys)

        // 0 被抬到 1；cap 被夹到 [fallback, 86400]。
        val zero = byId.getValue("zero")
        assertEquals(1L, zero.rule.fallbackSeconds)
        assertEquals(86_400L, zero.rule.fallbackCapSeconds)
        // snake_case 别名与 camelCase 等价。
        val snake = byId.getValue("snake")
        assertEquals(600L, snake.rule.fallbackSeconds)
        assertEquals(3600L, snake.rule.fallbackCapSeconds)
        // u64 上界合法（serde u64），裁剪后为 86400。
        val max = byId.getValue("max")
        assertEquals(86_400L, max.rule.fallbackSeconds)
        assertEquals(86_400L, max.rule.fallbackCapSeconds)
        // cap 短于 fallback 时被抬到 fallback。
        val capBelow = byId.getValue("cap-below")
        assertEquals(7000L, capBelow.rule.fallbackSeconds)
        assertEquals(7000L, capBelow.rule.fallbackCapSeconds)
    }

    @Test
    fun legacySdkBalanceVectorUpgradesCanonicalBalanceRuleOnly() {
        val balance = """{"id":"balance","name":"Balance","kind":"balance","action":"switch_account","cooldown":"upstream","fallbackSeconds":600,"exponential":false,"fallbackCapSeconds":1800,"scope":"account","statuses":[402]}"""
        val nearMiss = """{"id":"near","name":"Near","kind":"balance","action":"switch_account","cooldown":"upstream","fallbackSeconds":600,"exponential":false,"fallbackCapSeconds":1801,"scope":"account","statuses":[402]}"""
        val rules = parse("""[{"id":"legacy","error_rules":[$balance,$nearMiss]}]""")

        val byId = rules.forProvider("legacy").rules.associateBy { it.pluginRuleId }
        // 旧版 SDK 的 balance 默认规则：升级为指数冷却，cap 21600，清空状态码。
        val upgraded = byId.getValue("balance")
        assertTrue(upgraded.rule.exponential)
        assertEquals(21_600L, upgraded.rule.fallbackCapSeconds)
        assertEquals(emptyList<Int>(), upgraded.rule.statuses)
        assertEquals(600L, upgraded.rule.fallbackSeconds)
        assertEquals(CooldownScope.ACCOUNT, upgraded.rule.scope)
        // cap 不是 1800 的近似形态不升级。
        val plain = byId.getValue("near")
        assertTrue(!plain.rule.exponential)
        assertEquals(1801L, plain.rule.fallbackCapSeconds)
        assertEquals(listOf(402), plain.rule.statuses)
    }

    @Test
    fun classificationsFilterAndCapLikeUpstream() {
        val manyStatuses = (400 until 440).joinToString(",")
        val rules = parse(
            """[{"id":"c","error_classifications":[
                 {"kind":"transient","statuses":[200,408,429,500,600],"codes":["busy","  ",""],"scope":"account","hardStop":true},
                 {"kind":"quota","hard_stop":true,"codes":["q"]},
                 {"kind":"auth","statuses":[401],"codes":["x"],"scope":null},
                 {"kind":"not_a_kind","statuses":[429]},
                 {"kind":"transient","statuses":[429],"codes":["ok",7]},
                 {"kind":"transient","statuses":[],"codes":[]},
                 {"kind":"unknown","statuses":[$manyStatuses]},
                 {"kind":"bad_request","statuses":[429],"codes":["y"],"scope":"nope"}
               ]}]""",
        )

        val list = rules.forProvider("c").classifications
        // 第 4/5/6/8 条分别因非法 kind、非字符串码、状态码与码都为空、非法 scope 被跳过。
        assertEquals(4, list.size)

        val first = list[0]
        assertEquals(ErrorKind.TRANSIENT, first.kind)
        assertEquals(listOf(408, 429, 500), first.statuses)
        assertEquals(listOf("busy"), first.codes)
        assertEquals(CooldownScope.ACCOUNT, first.scope)
        assertTrue(first.hardStop)

        val second = list[1]
        assertEquals(ErrorKind.QUOTA, second.kind)
        assertTrue(second.hardStop)
        assertEquals(listOf("q"), second.codes)

        val third = list[2]
        assertEquals(ErrorKind.AUTH, third.kind)
        assertNull(third.scope)
        assertEquals(listOf("x"), third.codes)

        // 合法状态码最多保留 32 项。
        val capped = list[3]
        assertEquals(ErrorKind.UNKNOWN, capped.kind)
        assertEquals(32, capped.statuses.size)
        assertEquals(400, capped.statuses.first())
        assertEquals(431, capped.statuses.last())
    }

    @Test
    fun rulesAndClassificationsAreCappedAt32And64RawItems() {
        // 35 条合法规则 → 取前 32 条。
        val manyRules = buildJsonArray {
            repeat(35) { index ->
                add(Json.parseToJsonElement(ruleJson("r$index")))
            }
        }
        val rulesReply = buildJsonArray {
            add(buildJsonObject {
                put("id", "p")
                put("error_rules", manyRules)
            })
        }
        val rules = ProviderErrorRules.parse(rulesReply)
        val policy = rules.forProvider("p")
        assertEquals(32, policy.rules.size)
        assertEquals("r0", policy.rules.first().pluginRuleId)
        assertEquals("r31", policy.rules.last().pluginRuleId)

        // 首条非法也要占用 32 条的名额：共 33 条，index 0 非法 → 只剩 31 条。
        val invalidFirst = buildJsonArray {
            add(buildJsonObject { put("id", "bad"); put("name", "bad"); put("kind", "no_such_kind"); put("action", "return_error"); put("cooldown", "none") })
            repeat(32) { index -> add(Json.parseToJsonElement(ruleJson("ok$index"))) }
        }
        val capped = ProviderErrorRules.parse(buildJsonArray {
            add(buildJsonObject { put("id", "p"); put("error_rules", invalidFirst) })
        }).forProvider("p")
        assertEquals(31, capped.rules.size)
        assertEquals("ok0", capped.rules.first().pluginRuleId)
        assertEquals("ok30", capped.rules.last().pluginRuleId)

        // 65 条分类 → 取前 64 条；语义组同样只取前 32 条。
        val manyClassifications = buildJsonArray {
            repeat(65) { index ->
                add(buildJsonObject {
                    put("kind", "transient")
                    put("codes", buildJsonArray { add(JsonPrimitive("c$index")) })
                })
            }
        }
        val manySemantics = buildJsonArray {
            repeat(35) { index ->
                add(buildJsonObject {
                    put("semantic", "no_usage_retry")
                    put("codes", buildJsonArray { add(JsonPrimitive("s$index")) })
                })
            }
        }
        val bounded = ProviderErrorRules.parse(buildJsonArray {
            add(buildJsonObject {
                put("id", "p")
                put("error_classifications", manyClassifications)
                put("error_semantics", manySemantics)
            })
        }).forProvider("p")
        assertEquals(64, bounded.classifications.size)
        assertEquals("c63", bounded.classifications.last().codes.single())
        assertEquals(32, bounded.semantics.size)
        assertNull(ProviderErrorRules.parse(buildJsonArray {
            add(buildJsonObject {
                put("id", "p")
                put("error_semantics", manySemantics)
            })
        }).semanticFor("p", "s32"))
    }

    @Test
    fun providerOrderIsUtf8ByteOrderAndAllProviderRulesConcatInThatOrder() {
        val rules = parse(
            """[
              {"id":"b","error_rules":[${ruleJson("rb")}]},
              {"id":"A","error_rules":[${ruleJson("ra")}]},
              {"id":"a10","error_rules":[${ruleJson("r10")}]},
              {"id":"a2","error_rules":[${ruleJson("r2")}]}
            ]""",
        )

        val expected = listOf("A", "a10", "a2", "b")
        assertEquals(expected, rules.providers.toList())
        assertEquals(expected, rules.allProviderRules().map { it.rule.id.removePrefix("plugin:").substringBefore(":") })
        assertEquals(listOf("ra", "r10", "r2", "rb"), rules.allProviderRules().map { it.pluginRuleId })
    }

    @Test
    fun snakeKeyPresentButInvalidDoesNotFallBackToCamelAlias() {
        val rules = parse(
            """[
              {"id":"ns","error_semantics":null,"errorSemantics":[{"semantic":"relogin_required","codes":["c"]}]},
              {"id":"nr","error_rules":null,"errorRules":[${ruleJson("r")}]},
              {"id":"nc","error_classifications":"nope","errorClassifications":[{"kind":"transient","codes":["c"]}]}
            ]""",
        )

        // 上游 `.get("error_semantics").or_else(|| get("errorSemantics")).and_then(as_array)`：
        // snake 键存在（即便是 null/非数组）就不会回退到 camel 键；三条声明都为空，
        // 因此这三个 provider 都不会入表（上游只保留至少一条非空声明的 provider）。
        assertTrue(rules.isEmpty)
        assertTrue(rules.providers.isEmpty())
        assertTrue(rules.forProvider("ns").semantics.isEmpty())
        assertTrue(rules.forProvider("nr").rules.isEmpty())
        assertTrue(rules.forProvider("nc").classifications.isEmpty())
        assertNull(rules.semanticForAny("c"))
    }

    @Test
    fun emptyRulesAndUnknownProvidersBehaveLikeUpstreamDefaults() {
        val empty = ProviderErrorRules.EMPTY
        assertTrue(empty.isEmpty)
        assertTrue(empty.providers.isEmpty())
        assertEquals(DeclaredErrorPolicy.EMPTY, empty.forProvider("anything"))
        assertTrue(empty.allProviderRules().isEmpty())
        assertNull(empty.semanticFor("anything", "code"))
        assertNull(empty.semanticForAny("code"))
        assertNull(empty.lookup(null, "code"))

        val rules = parse("""[{"id":"only","error_semantics":[{"semantic":"quota_exhausted","codes":["q"]}]}]""")
        assertEquals(DeclaredErrorPolicy.EMPTY, rules.forProvider("other"))
        // 未声明语义的 provider 不会因为常量表而被误报。
        assertNull(rules.semanticFor("other", "q"))
        assertEquals(AccountErrorSemantic.QUOTA_EXHAUSTED, rules.semanticForAny("q"))
    }

    @Test
    fun declaredLookupWiresIntoGatewayCoreAccountErrorSemantics() {
        val rules = ProviderErrorRules.parseJson(
            """[{"id":"demo","error_semantics":[{"semantic":"no_usage_retry","codes":["demo_busy","account_origin_authorization_required"]}]}]""",
        )
        val declared = rules.asDeclaredLookup()

        // 插件声明的自定义错误码命中语义。
        assertEquals(AccountErrorSemantic.NO_USAGE_RETRY, AccountErrorSemantics.semanticForCode("demo", "demo_busy", declared))
        // 仅持有错误码（provider == null）时跨插件查。
        assertEquals(AccountErrorSemantic.NO_USAGE_RETRY, AccountErrorSemantics.semanticForCode(null, "demo_busy", declared))
        // 其他 provider 不共享该声明。
        assertNull(AccountErrorSemantics.semanticForCode("other", "demo_busy", declared))
        // 通用标准码优先于插件声明（`account_origin_authorization_required` 仍是 NO_USAGE_RETRY，
        // 这里用标准码 `relogin_required` 验证即使没有声明也会命中标准表）。
        assertEquals(AccountErrorSemantic.RELOGIN_REQUIRED, AccountErrorSemantics.semanticForCode("demo", "relogin_required", declared))
        // 上游 semantic_for_code 会先 trim code/provider；声明表本身不 trim。
        assertEquals(AccountErrorSemantic.NO_USAGE_RETRY, AccountErrorSemantics.semanticForCode(" demo ", " demo_busy ", declared))
        assertNull(rules.semanticFor("demo", " demo_busy "))
        // 没有声明回调时，非标准码无兜底。
        assertNull(AccountErrorSemantics.semanticForCode("demo", "demo_busy"))
        // facade.lookup 与 callback 对 null/空 provider 的语义一致。
        assertEquals(AccountErrorSemantic.NO_USAGE_RETRY, rules.lookup(null, "demo_busy"))
        assertEquals(AccountErrorSemantic.NO_USAGE_RETRY, rules.lookup("demo", "demo_busy"))
    }
}
