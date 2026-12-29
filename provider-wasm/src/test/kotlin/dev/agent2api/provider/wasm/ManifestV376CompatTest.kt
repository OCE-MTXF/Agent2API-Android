package dev.agent2api.provider.wasm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v3.7.6 插件清单（pack.json / wasm.json）兼容性纯解析测试。
 *
 * 上游 v3.7.6 `core/plugin_host/wasm/manifest.rs` 的 `Manifest` 带 `deny_unknown_fields`，
 * 且 `abi != 1` 时直接拒绝。Android 侧两个解析器的契约不同：
 * - `PackManifest.parse`（pack.json）是宽容子集解析器：未知字段被忽略、缺失字段按上游约定
 *   补默认值、类型不符兜底默认值、非法 JSON 由调用方（Json.parseToJsonElement）显式抛错；
 * - `WasmSpec.parse`（wasm.json）已对齐 v3.7.6 严格语义：未知字段/未知 abi 直接抛
 *   IllegalArgumentException，`sanitize_rules` 按 v3.7.6 规则模型解析校验。
 * 本测试锁定这两套契约，保证 v3.7.6 清单出现时行为符合预期且不回归。
 */
class ManifestV376CompatTest {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun illegalArgument(block: () -> Unit): String {
        try {
            block()
        } catch (expected: IllegalArgumentException) {
            return expected.message ?: ""
        }
        throw AssertionError("预期抛出 IllegalArgumentException，但调用成功返回")
    }

    private val base = """
        {
          "id": "agent2api-wasm-demo",
          "name": "Demo",
          "version": "1.2.3",
          "protocol": 1,
          "providers": [{"id": "demo", "label": "Demo"}],
          "entry": {"wasm32-unknown-unknown": "demo.wasm"}
        }
    """.trimIndent()

    // ---- pack.json：未知字段容错（宽容解析器，不能因为新字段把包判废）----

    @Test
    fun toleratesUnknownV376TopLevelFields() {
        // 模拟 v3.7.6 时代的 pack.json 可能出现的扩展字段
        val withNewFields = obj(base.replace(
            "\"entry\": {\"wasm32-unknown-unknown\": \"demo.wasm\"}",
            "\"entry\": {\"wasm32-unknown-unknown\": \"demo.wasm\"}, " +
                "\"dynamic_callback\": \"auth/callback\", \"ui\": [\"panel\"], \"source\": \"official\"",
        ))
        val manifest = PackManifest.parse(withNewFields, "fallback")
        assertEquals("agent2api-wasm-demo", manifest.id)
        assertEquals("demo.wasm", manifest.wasmFile)
        assertEquals(listOf("demo"), manifest.providers.map { it.id })
    }

    @Test
    fun toleratesUnknownFieldsInsideProviderEntries() {
        val withNewProviderFields = obj(base.replace(
            "{\"id\": \"demo\", \"label\": \"Demo\"}",
            "{\"id\": \"demo\", \"label\": \"Demo\", \"error_semantics\": [], \"order\": 3, \"default_enabled\": true}",
        ))
        val manifest = PackManifest.parse(withNewProviderFields, "fallback")
        assertEquals("demo", manifest.providers.single().id)
        assertEquals(3, manifest.providers.single().order)
        assertEquals(true, manifest.providers.single().defaultEnabled)
    }

    // ---- wasm.json：v3.7.6 严格解析（对齐上游 deny_unknown_fields / abi 协商）----

    @Test
    fun wasmSpecParsesV376DeclarationsAndSanitizeRules() {
        // v3.7.6 新增的 sanitize_rules / managed_login 字段 + 资源上限字段在严格解析器上必须可读
        val spec = WasmSpec.parse(obj("""
            {
              "abi": 1,
              "requires": ["http.v1", "login.forms.v1", "state.v1", "login.managed.v1"],
              "origins": ["https://api.example.com"],
              "sanitize_rules": [
                {"id": "r1", "name": "密码", "pattern": "pw", "replacement": "***"}
              ],
              "managed_login": {"methods": [1], "authorization_origins": ["https://login.example.com"], "custom_loopback_profiles": []},
              "memory_mib": 128,
              "concurrency": 8,
              "verified": true
            }
        """))
        assertEquals(1, spec.abi)
        // 上游 v3.7.6 manifest.rs:161 / v3.7.7 manifest.rs:455：
        // `login.managed.v1` 依赖 `login.forms.v1` + `state.v1`，缺一即报「缺少依赖声明」。
        assertEquals(listOf("http.v1", "login.forms.v1", "state.v1", "login.managed.v1"), spec.requires)
        assertEquals(listOf("https://api.example.com"), spec.origins)
        assertEquals(listOf("https://login.example.com"), spec.managedLoginOrigins)
        val rule = spec.sanitizeRules.single()
        assertEquals("r1", rule.id)
        assertEquals("pw", rule.pattern)
        assertEquals("***", rule.replacement)
        assertTrue(spec.missingCapabilities().isEmpty())
    }

    @Test
    fun wasmSpecRejectsManagedLoginWithoutUpstreamDependencies() {
        // 反向锁定同一条上游规则：托管登录只声明能力、不带 login.forms.v1 / state.v1 时必须拒绝，
        // 防止上面的兼容夹具被误改成「放宽依赖」来绕过校验。
        val message = illegalArgument {
            WasmSpec.parse(obj("""
                {
                  "abi": 1,
                  "requires": ["http.v1", "login.managed.v1"],
                  "origins": ["https://api.example.com"],
                  "managed_login": {"methods": [1], "authorization_origins": ["https://login.example.com"], "custom_loopback_profiles": []}
                }
            """))
        }
        assertTrue("应报缺少依赖声明，实际：$message", message.contains("login.managed.v1") && message.contains("缺少依赖声明"))
    }

    @Test
    fun wasmSpecRejectsUnknownTopLevelField() {
        // 上游 Manifest 是 deny_unknown_fields：v3.7.6 之后的未知字段必须拒绝而不是静默忽略
        val message = illegalArgument {
            WasmSpec.parse(obj("""{"abi": 1, "requires": [], "totally_new_field": {"nested": [1]}, "origins": []}"""))
        }
        assertTrue("错误信息应包含未知字段名，实际：$message", message.contains("totally_new_field"))
    }

    // ---- 缺失可选字段按上游约定补默认值 ----

    @Test
    fun missingOptionalPackFieldsUseUpstreamDefaults() {
        val minimal = obj("""{"id": "agent2api-wasm-min", "entry": {"wasm32-unknown-unknown": "min.wasm"}}""")
        val manifest = PackManifest.parse(minimal, "fallback")
        assertEquals("agent2api-wasm-min", manifest.name) // 缺 name 时回退到 id
        assertEquals("", manifest.description)
        assertEquals("0.0.0", manifest.version)
        assertEquals(1, manifest.protocol) // 上游 pack.json protocol 缺省 1
        assertEquals(0, manifest.providers.size)
        assertNull(manifest.primaryProvider)
        assertNull(manifest.iconDir)
        assertTrue(manifest.icons.isEmpty())
        assertEquals("min.wasm", manifest.wasmFile) // 入口名兜底：去前缀 + .wasm
    }

    @Test
    fun missingWasmEntryFallsBackToDerivedFileName() {
        val noEntry = obj("""{"id": "agent2api-wasm-foo", "providers": [{"id": "foo"}]}""")
        val manifest = PackManifest.parse(noEntry, "fallback")
        assertEquals("foo.wasm", manifest.wasmFile)
    }

    @Test
    fun missingIdUsesFallbackId() {
        val noId = obj("""{"name": "NoId"}""")
        val manifest = PackManifest.parse(noId, "fallback-id")
        assertEquals("fallback-id", manifest.id)
        assertEquals("NoId", manifest.name)
        // 缺 entry 时 wasmFile 由 id（此处为 fallbackId）派生：removePrefix("agent2api-wasm-") + ".wasm"
        assertEquals("fallback-id.wasm", manifest.wasmFile)
    }

    @Test
    fun malformedProviderEntriesAreSkippedNotFatal() {
        val mixed = obj(base.replace(
            "{\"id\": \"demo\", \"label\": \"Demo\"}",
            "\"not-an-object\", {}, {\"label\": \"no-id\"}, {\"id\": \"demo\", \"label\": \"Demo\"}",
        ))
        val manifest = PackManifest.parse(mixed, "fallback")
        assertEquals(listOf("demo"), manifest.providers.map { it.id })
    }

    @Test
    fun iconsAcceptObjectArrayAndPrimitiveForms() {
        val objForm = PackManifest.parse(obj(base.replace(
            "\"entry\": {\"wasm32-unknown-unknown\": \"demo.wasm\"}",
            "\"entry\": {\"wasm32-unknown-unknown\": \"demo.wasm\"}, \"icons\": {\"light\": [\"a.svg\"], \"dark\": \"b.svg\"}",
        )), "fallback")
        assertEquals(listOf("a.svg"), objForm.icons["light"])
        assertEquals(listOf("b.svg"), objForm.icons["dark"])

        val arrayForm = PackManifest.parse(obj(base.replace(
            "\"entry\": {\"wasm32-unknown-unknown\": \"demo.wasm\"}",
            "\"entry\": {\"wasm32-unknown-unknown\": \"demo.wasm\"}, \"icons\": [\"c.svg\"]",
        )), "fallback")
        // 数组形态 icons：当前解析器只认对象/标量两种形态，数组被整体忽略（锁容错行为）
        assertTrue(arrayForm.icons.isEmpty())
        assertNull(arrayForm.iconDir)
    }

    // ---- 非法 JSON 必须显式报错而不是静默吞掉 ----

    @Test
    fun invalidJsonSurfacesAsSerializationException() {
        var thrown = false
        try {
            Json.parseToJsonElement("{\"id\": \"broken\",}") // 尾逗号：非法 JSON
        } catch (expected: kotlinx.serialization.SerializationException) {
            thrown = true
        }
        assertTrue("非法 JSON 必须抛 SerializationException", thrown)
    }

    @Test
    fun nonObjectManifestIsRejectedByCallerContract() {
        // PackManifest.parse 只接受 JsonObject：数组/标量清单应被调用方判为无效而不是 NPE。
        val array = Json.parseToJsonElement("[1, 2]")
        val scalar = Json.parseToJsonElement("\"pack\"")
        assertNull(array as? JsonObject)
        assertNull(scalar as? JsonObject)
    }

    @Test
    fun wrongTypeFieldsFallBackToDefaults() {
        // 上游 serde 会拒绝类型不符；Android 兜底取默认值（宽容差异，锁行为防回归）。
        val wrongTypes = obj("""
            {
              "id": "agent2api-wasm-demo",
              "version": 123,
              "protocol": "not-a-number",
              "providers": "not-an-array",
              "entry": "not-an-object",
              "icons": 42
            }
        """)
        val manifest = PackManifest.parse(wrongTypes, "fallback")
        assertEquals(1, manifest.protocol)
        assertEquals(0, manifest.providers.size)
        // id 存在时入口兜底仍按 id 派生（entry 类型不符 → 置空 → removePrefix + .wasm）
        assertEquals("demo.wasm", manifest.wasmFile)
        assertEquals(0, manifest.icons.size)
        // 标量 icons 被当作 iconDir 原样透传（宽容差异，锁行为防回归）
        assertEquals("42", manifest.iconDir)
    }

    // ---- abi / protocol 版本协商 ----

    @Test
    fun packProtocolIsPassedThroughForHostNegotiation() {
        // 上游 `pack.json protocol: 1` 固定；若插件声明更高协议，宿主据此协商。
        // Android 解析层只透传数值，不在此处拒绝。
        val v1 = PackManifest.parse(obj(base), "fallback")
        assertEquals(1, v1.protocol)
        val v2 = PackManifest.parse(obj(base.replace("\"protocol\": 1", "\"protocol\": 2")), "fallback")
        assertEquals(2, v2.protocol)
    }

    @Test
    fun wasmSpecAbiNegotiationRejectsMissingOrUnsupportedAbi() {
        // 上游 manifest.rs:117：abi != 1 直接拒绝；Android WasmSpec.parse 已对齐：
        // 缺失 abi（requiredInt）与 abi=2 都抛 IllegalArgumentException。
        val missing = illegalArgument { WasmSpec.parse(obj("""{"requires": [], "origins": []}""")) }
        assertTrue("缺 abi 应报字段缺失，实际：$missing", missing.isNotEmpty())

        val abi2 = illegalArgument { WasmSpec.parse(obj("""{"abi": 2, "requires": [], "origins": []}""")) }
        assertTrue("abi=2 应报不支持，实际：$abi2", abi2.contains("2"))

        val abi1 = WasmSpec.parse(obj("""{"abi": 1, "requires": [], "origins": []}"""))
        assertEquals(1, abi1.abi)
    }
}
