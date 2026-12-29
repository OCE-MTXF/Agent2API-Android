package dev.agent2api.provider.wasm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 上游 v3.7.6 wasm.json 清单/能力契约对齐测试（新增文件，不改既有 ManifestTest 断言）。
 *
 * 重点：59 项上游能力只作合法集合与诊断，不等安卓实现；HOST_CAPABILITIES 保持 48 项；
 * 严格解析未知字段/ABI/能力依赖/提供商独占/资源上限；sanitize_rules 只解析校验并诚实标记未生效。
 */
class WasmManifestParityTest {
    private fun parse(json: String, providerId: String? = null): WasmSpec =
        WasmSpec.parseOrNull(json, providerId) ?: throw AssertionError("清单解析结果为空")

    private fun manifest(
        requires: String,
        extra: String = "",
        origins: String = "\"https://example.com\"",
    ): String = """{"abi":1,"requires":[$requires],"origins":[$origins]$extra}"""

    private fun failureOf(json: String, providerId: String? = null): String {
        val message = try {
            WasmSpec.parseOrNull(json, providerId)
            null
        } catch (error: IllegalArgumentException) {
            error.message.orEmpty()
        }
        return message ?: throw AssertionError("预期清单解析失败：$json")
    }

    @Test
    fun upstreamCapabilityCatalogIsCompleteAndAndroidAdvertises48() {
        assertEquals(59, UPSTREAM_CAPABILITIES.size)
        assertEquals(59, UPSTREAM_CAPABILITIES.distinct().size)
        assertEquals(48, HOST_CAPABILITIES.size)
        assertTrue(HOST_CAPABILITIES.all { it in UPSTREAM_CAPABILITIES })

        val upstreamOnly = UPSTREAM_CAPABILITIES.filterNot { it in HOST_CAPABILITIES }.toSet()
        assertEquals(
            setOf(
                "websocket.v1",
                "login.device.v1",
                "resources.inbound-images.v1",
                "login.desktop.chatglm.v1",
                "http.catpaw-turn.v1",
                "claim.doubao-tasks.v1",
                "http.doubao-turn.v1",
                "crypto.deepseek-pow.v1",
                "antigravity.acp.v1",
                "login.webview-capture.v1",
                "desktop.credentials.declarative.v1",
            ),
            upstreamOnly,
        )
        assertTrue("crypto.pow.v1" in HOST_CAPABILITIES)
        assertTrue(RETIRED_CAPABILITIES.none { it in UPSTREAM_CAPABILITIES })
    }

    @Test
    fun hostContractNeverAdvertisesNewDesktopOrUnwiredCapabilities() {
        val contract = hostContract()
        val advertised = (contract["capabilities"] as JsonArray)
            .map { it.jsonPrimitive.content }
            .toSet()
        assertEquals(HOST_CAPABILITIES, advertised)
        assertTrue("crypto.pow.v1" in advertised)
        assertTrue("login.webview-capture.v1" !in advertised)
        assertTrue("desktop.credentials.declarative.v1" !in advertised)
        // 安卓实际消息上限仍是 16 MiB；不冒充桌面端 128 MiB。
        assertEquals(
            16 * 1024 * 1024,
            (contract["limits"] as JsonObject)["messageBytes"]?.jsonPrimitive?.content?.toInt(),
        )
    }

    @Test
    fun parsesAccountOriginDeclarationAndFlagsItUnenforced() {
        val json = """
            {
              "abi": 1, "verified": false,
              "requires": ["http.v1", "accounts.cas.v1", "http.account-origin.v1"],
              "origins": ["https://auth.huaweicloud.com"],
              "account_origin": {
                "secret_field": "baseUrl", "base_path": "/v2",
                "host_suffix": ".officeace.cn-southwest-2.huaweicloud-agentarts.com",
                "routes": [{"method": "GET", "path": "/v2/models"}]
              },
              "memory_mib": 128, "concurrency": 8
            }
        """.trimIndent()
        val spec = parse(json, "officeace")
        assertTrue("account_origin" in spec.declarations)
        assertEquals(128, spec.memoryMib)
        assertEquals(8, spec.concurrency)
        assertEquals(false, spec.verified)
        assertTrue(spec.missingCapabilities().isEmpty())
        val note = spec.unsupportedDeclarations().single { it.name == "account_origin" }
        assertTrue(note.note.contains("http.open_account"))
    }

    @Test
    fun parsesManagedLoginLoopbackProfilesAndHelpers() {
        val json = """
            {
              "abi": 1, "verified": false,
              "requires": ["http.v1", "http.timeout.v1", "accounts.cas.v1", "native.helpers.v1",
                "desktop.credentials.v1", "login.forms.v1", "login.managed.v1", "login.loopback.v1",
              "chat.stream.v1", "request.context.v1", "state.v1", "http.catpaw-turn.v1"],
              "helpers": ["desktop.credentials.catpaw.v1"],
              "managed_login": {
                "methods": [0], "loopback_profiles": ["catpaw.passport.v1"],
                "authorization_origins": ["https://catpaw.meituan.com"]
              },
              "origins": ["https://ai.catpaw.meituan.com", "https://catx.nocode.cn"],
              "memory_mib": 128, "concurrency": 4
            }
        """.trimIndent()
        val spec = parse(json, "catpaw")
        assertEquals(listOf("https://catpaw.meituan.com"), spec.managedLoginOrigins)
        assertEquals(listOf("catpaw.passport.v1"), spec.managedLoopbackProfiles)
        assertEquals(listOf("desktop.credentials.catpaw.v1"), spec.helpers)
        assertEquals(4, spec.concurrency)
        assertTrue("managed_login" in spec.declarations)
        assertTrue(spec.unsupportedDeclarations().none { it.name == "managed_login" })
    }

    @Test
    fun parsesDesktopLaunchDeclarationAsUnsupportedByDesign() {
        val json = manifest(
            "\"http.v1\",\"accounts.cas.v1\",\"desktop.launch.v1\"",
            ""","desktop_launch":{"version":1,"clients":[{"id":"zcode","label":"ZCode","platform":"windows","executables":["ZCode.exe"],"locations":[]}]}""",
        )
        val spec = parse(json, "zcode")
        assertTrue("desktop_launch" in spec.declarations)
        assertTrue(spec.unsupportedDeclarations().any { it.name == "desktop_launch" })
        val status = spec.capabilityReport().single { it.name == "desktop.launch.v1" }
        assertEquals(CapabilityState.Placeholder, status.state)
    }

    @Test
    fun rejectsUnknownTopLevelField() {
        val message = failureOf("""{"abi":1,"requires":[],"origins":[],"future_field":true}""")
        assertTrue(message.contains("Wasm 权限清单格式无效"))
        assertTrue(message.contains("未知字段 future_field"))
    }

    @Test
    fun requiresValidAbiAndRequiredTypedFields() {
        assertTrue(
            failureOf("""{"abi":2,"requires":[],"origins":[]}""")
                .contains("插件需要 Wasm 接口 2，当前支持 1"),
        )
        assertTrue(failureOf("""{"abi":1,"requires":[]}""").contains("缺少字段 origins"))
        assertTrue(failureOf("""{"abi":1,"origins":[]}""").contains("缺少字段 requires"))
        assertTrue(
            failureOf("""{"abi":1,"requires":"http.v1","origins":[]}""")
                .contains("requires 必须是字符串数组"),
        )
        assertTrue(
            failureOf("""{"abi":1,"requires":[],"origins":[],"memory_mib":"128"}""")
                .contains("memory_mib 必须是整数"),
        )
        assertTrue(
            failureOf("""{"abi":1,"requires":[],"origins":[],"managed_login":[]}""")
                .contains("managed_login 必须是对象"),
        )
    }

    @Test
    fun rejectsTooManyUnknownAndRetiredCapabilities() {
        val sixty = (1..60).joinToString(",") { "\"http.v1\"" }
        assertTrue(failureOf(manifest(sixty)).contains("Wasm 能力声明过多"))
        assertTrue(
            failureOf(manifest("\"future.capability.v1\""))
                .contains("不支持能力 future.capability.v1"),
        )
        val retired = failureOf(manifest("\"credentials.legacy-import.v1\""))
        assertTrue(retired.contains("当前插件版本过旧"))
        assertTrue(retired.contains("credentials.legacy-import.v1"))
    }

    @Test
    fun enforcesCapabilityDependenciesAndAliyunCompanionRule() {
        assertTrue(
            failureOf(manifest("\"http.timeout.v1\""))
                .contains("Wasm 能力 http.timeout.v1 缺少依赖声明"),
        )
        parse(manifest("\"http.v1\",\"http.timeout.v1\""))
        assertTrue(
            failureOf(manifest("\"login.captcha.aliyun.v1\",\"login.forms.v1\",\"state.v1\""))
                .contains("需要搭配托管登录、交互式登录或短信登录能力声明"),
        )
    }

    @Test
    fun enforcesProviderScopedCapabilitiesOnlyWhenProviderKnown() {
        val monkeycode = manifest(
            "\"http.v1\",\"http.timeout.v1\",\"accounts.cas.v1\",\"clock.v1\",\"crypto.monkeycode-cap.v1\"",
        )
        assertTrue(
            failureOf(monkeycode, "zcode")
                .contains("MonkeyCode 官方计算验证不能跨提供商使用"),
        )
        parse(monkeycode, "monkeycode")
        parse(monkeycode, "monkeycode-intl")
        // providerId 缺失时跳过提供商限定（与上游按 providers[0].id 校验相比是宽松边界，见报告）。
        parse(monkeycode, null)
        assertTrue(
            failureOf(manifest("\"http.v1\",\"accounts.cas.v1\",\"resources.cookie-file.v1\",\"login.forms.v1\""), "zcode")
                .contains("Cookie数据库文件解析只能由库库插件使用"),
        )
        assertTrue(
            failureOf(
                manifest(
                    "\"http.v1\",\"accounts.cas.v1\",\"chat.stream.v1\",\"request.context.v1\",\"http.managed-task.v1\"",
                    ""","managed_task":{"profiles":[]}""",
                ),
                "zcode",
            ).contains("固定任务能力必须声明对应地区的 MonkeyCode 任务配置"),
        )
    }

    @Test
    fun validatesCapabilityDeclarationPairing() {
        assertTrue(
            failureOf(manifest("\"login.managed.v1\",\"login.forms.v1\",\"state.v1\""))
                .contains("托管登录必须同时声明能力和受控登录方式"),
        )
        val missingLoopback = manifest(
            "\"login.managed.v1\",\"login.forms.v1\",\"state.v1\"",
            ""","managed_login":{"methods":[0],"loopback_profiles":["custom.v1"],"authorization_origins":["https://a.example"]}""",
        )
        assertTrue(
            failureOf(missingLoopback).contains("托管回调配置缺少 loopback 能力"),
        )
        val withLoopback = manifest(
            "\"login.managed.v1\",\"login.forms.v1\",\"state.v1\",\"login.loopback.v1\"",
            ""","managed_login":{"methods":[0],"loopback_profiles":["custom.v1"],"authorization_origins":["https://a.example"]}""",
        )
        assertEquals(listOf("custom.v1"), parse(withLoopback).managedLoopbackProfiles)

        assertTrue(
            failureOf(manifest("\"http.v1\",\"accounts.cas.v1\",\"desktop.launch.v1\""))
                .contains("本机启动必须同时声明能力与客户端范围"),
        )
        assertTrue(
            failureOf(manifest("\"http.v1\",\"accounts.cas.v1\",\"http.account-origin.v1\""))
                .contains("账号来源权限必须同时声明能力与受控来源规则"),
        )
        assertTrue(
            failureOf(manifest("\"http.v1\",\"accounts.cas.v1\",\"chat.stream.v1\",\"request.context.v1\",\"http.managed-task.v1\""))
                .contains("固定任务能力必须声明对应地区的 MonkeyCode 任务配置"),
        )
    }

    @Test
    fun validatesMemoryConcurrencyHelpersAndOrigins() {
        val resource = "Wasm 资源声明超出允许范围（内存 8–256 MiB，并发 1–4096）"
        assertTrue(failureOf(manifest("", ""","memory_mib":4""")).contains(resource))
        assertTrue(failureOf(manifest("", ""","concurrency":0""")).contains(resource))
        assertTrue(failureOf(manifest("", ""","concurrency_hard_limit":0""")).contains(resource))
        val ok = parse(manifest("", ""","memory_mib":256,"concurrency":4096,"concurrency_hard_limit":1"""))
        assertEquals(256, ok.memoryMib)
        assertEquals(4096, ok.concurrency)
        assertEquals(1, ok.concurrencyHardLimit)

        val tooManyHelpers = (1..9).joinToString(",") { "\"helper$it\"" }
        assertTrue(
            failureOf(manifest("\"native.helpers.v1\"", ""","helpers":[$tooManyHelpers]"""))
                .contains("Wasm 原生辅助能力声明无效"),
        )
        assertTrue(
            failureOf(manifest("\"native.helpers.v1\"", ""","helpers":["bad helper"]"""))
                .contains("Wasm 原生辅助能力声明无效"),
        )
        assertTrue(
            failureOf(manifest("", ""","helpers":["helper.one"]"""))
                .contains("Wasm 原生辅助能力声明无效"),
        )
        parse(manifest("\"native.helpers.v1\"", ""","helpers":["helper.one","helper-two_v1"]"""))

        val manyOrigins = (1..33).joinToString(",") { "\"https://h$it.example\"" }
        assertTrue(failureOf(manifest("", origins = manyOrigins)).contains("Wasm 网络地址声明过多"))
        assertTrue(
            failureOf(manifest("", origins = "\"http://insecure.example\""))
                .contains("Wasm 网络来源声明无效"),
        )
    }

    @Test
    fun parsesAndValidatesSanitizeRulesWithoutClaimingTheyApply() {
        val json = manifest(
            "\"clock.v1\"",
            ""","sanitize_rules":[
                {"id":"r1","name":" A ","enabled":false,"matchType":"literal","pattern":"foo","replacement":"bar","roles":["user","system","user"]},
                {"id":"r2","name":"B","matchType":"regex","pattern":"a+","replacement":"","repeat":true}
            ]""",
        )
        val spec = parse(json)
        assertEquals(2, spec.sanitizeRules.size)
        val first = spec.sanitizeRules[0]
        assertEquals("A", first.name)
        assertEquals(false, first.enabled)
        assertEquals(SanitizeMatchType.LITERAL, first.matchType)
        assertEquals(listOf(SanitizeRole.SYSTEM, SanitizeRole.USER), first.roles)
        val second = spec.sanitizeRules[1]
        assertEquals(true, second.enabled)
        assertEquals(SanitizeMatchType.REGEX, second.matchType)
        assertEquals(true, second.repeat)
        val note = spec.unsupportedDeclarations().single { it.name == "sanitize_rules" }
        assertTrue(note.note.contains("不会生效"))
        // 不改变能力协商：sanitize 不是能力名，也不增加广告能力。
        assertEquals(48, HOST_CAPABILITIES.size)
        assertTrue(spec.missingCapabilities().isEmpty())
    }

    @Test
    fun rejectsInvalidSanitizeRulesWithUpstreamLimits() {
        val rules = (0 until 33).joinToString(",") { """{"id":"r$it","name":"N","pattern":"p"}""" }
        assertTrue(
            failureOf(manifest("\"clock.v1\"", ""","sanitize_rules":[$rules]"""))
                .contains("Wasm 关键词替换规则声明无效：替换规则最多 32 条"),
        )
        val duplicate = """[{"id":"same","name":"A","pattern":"p"},{"id":"same","name":"B","pattern":"q"}]"""
        assertTrue(
            failureOf(manifest("\"clock.v1\"", ""","sanitize_rules":$duplicate"""))
                .contains("替换规则 id 重复：same"),
        )
        val repeatLiteral = """[{"id":"r","name":"N","pattern":"p","replacement":"x","repeat":true}]"""
        assertTrue(
            failureOf(manifest("\"clock.v1\"", ""","sanitize_rules":$repeatLiteral"""))
                .contains("只有正则删除规则可以启用重复清理"),
        )
        val unknownField = """[{"id":"r","name":"N","pattern":"p","extra":1}]"""
        assertTrue(
            failureOf(manifest("\"clock.v1\"", ""","sanitize_rules":$unknownField"""))
                .contains("未知字段 extra"),
        )
        val badRole = """[{"id":"r","name":"N","pattern":"p","roles":["root"]}]"""
        assertTrue(
            failureOf(manifest("\"clock.v1\"", ""","sanitize_rules":$badRole"""))
                .contains("未知角色：root"),
        )
        val blankPattern = """[{"id":"r","name":"N","pattern":"   "}]"""
        assertTrue(
            failureOf(manifest("\"clock.v1\"", ""","sanitize_rules":$blankPattern"""))
                .contains("匹配内容不能为空"),
        )
        val missingId = """[{"name":"N","pattern":"p"}]"""
        assertTrue(
            failureOf(manifest("\"clock.v1\"", ""","sanitize_rules":$missingId"""))
                .contains("缺少必填字段 id"),
        )
        val badMatch = """[{"id":"r","name":"N","pattern":"p","matchType":"glob"}]"""
        assertTrue(
            failureOf(manifest("\"clock.v1\"", ""","sanitize_rules":$badMatch"""))
                .contains("matchType 必须是 literal 或 regex"),
        )
        val regexDelete = """[{"id":"r","name":"N","matchType":"regex","pattern":"a+","repeat":true}]"""
        assertTrue(parse(manifest("\"clock.v1\"", ""","sanitize_rules":$regexDelete""")).sanitizeRules.single().repeat)
    }

    @Test
    fun parseOrNullHandlesBlankAndNonObject() {
        assertNull(WasmSpec.parseOrNull("   "))
        assertTrue(failureOf("[]").contains("Wasm 权限清单格式无效：清单必须是 JSON 对象"))
    }

    @Test
    fun packageReadUsesStrictProviderAwareManifest() {
        val dir = createTempDir("manifest-strict")
        try {
            dir.resolve("pack.json").writeText(
                """{"id":"p","providers":[{"id":"zcode","label":"ZCode"}],"entry":{"wasm32-unknown-unknown":"demo.wasm"}}""",
            )
            dir.resolve("demo.wasm").writeBytes(byteArrayOf(0, 97, 115, 109))
            dir.resolve("wasm.json").writeText(
                manifest(
                    "\"http.v1\",\"http.timeout.v1\",\"accounts.cas.v1\",\"clock.v1\",\"crypto.monkeycode-cap.v1\"",
                ),
            )
            val failure = runCatching { PluginPackage.readDirectory(dir) }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertTrue(failure!!.message!!.contains("不能跨提供商"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
