package dev.agent2api.provider.wasm

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 用真实发布包验证 ABI：从 `A2A_TEST_PLUGIN_DIR` 指向的解包目录加载插件，
 * 依次调用 `init` 与 `ping`。目录不存在时跳过，避免把第三方二进制放进仓库。
 */
class RealPluginAbiTest {
    private val noopHost = object : PluginHost {
        override fun dispatch(plugin: WasmPlugin, method: String, params: JsonElement): JsonElement =
            throw PluginCallException(WireError("测试宿主未实现 $method", code = "unsupported"))
    }

    @Test
    fun loadsPingAndInitFromInstalledPackage() {
        val dir = (System.getProperty("a2a.plugin.dir") ?: System.getenv("A2A_TEST_PLUGIN_DIR"))?.let(::File)
        assumeTrue("未提供插件目录，跳过真实插件测试", dir != null && dir.isDirectory)

        val pkg = PluginPackage.readDirectory(dir!!)
        val plugin = WasmPlugin.load(pkg.manifest, pkg.wasmBytes, noopHost)
        assertEquals(pkg.manifest.protocol.toLong(), plugin.abiVersion)

        assertEquals(JsonNull, plugin.invoke("ping"))
        val metadata = plugin.invoke("init").jsonArray
        assertEquals(pkg.manifest.providers.first().id, metadata.first().let { (it as kotlinx.serialization.json.JsonObject)["id"].toString().trim('"') })
        assertEquals(JsonNull, plugin.invoke("shutdown"))
    }
}
