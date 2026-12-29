package dev.agent2api.provider.wasm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 临时探针：打印真实插件对若干协议的原始回包，用于确认线上字段形状。
 * 通过 `-Pa2aPluginDir=<目录> -Dprobe.out=<文件>` 运行；缺省跳过。
 */
class ProbePluginTest {

    private val host = object : PluginHost {
        override fun dispatch(plugin: WasmPlugin, method: String, params: JsonElement): JsonElement = when (method) {
            "clock.now" -> JsonPrimitive(1_760_000_000_000L)
            "log", "notify", "lock.release" -> JsonNull
            "lock.acquire", "session.get" -> JsonNull
            "store.get", "settings.get", "store.ledger_get", "account.get" -> JsonNull
            "store.list" -> JsonArray(emptyList())
            else -> throw PluginCallException(WireError("probe 宿主未实现 $method", code = "unsupported"))
        }
    }

    @Test
    fun probe() {
        val dir = (System.getProperty("a2a.plugin.dir") ?: System.getenv("A2A_TEST_PLUGIN_DIR"))?.let(::File)
        assumeTrue("未提供插件目录，跳过", dir != null && dir.isDirectory)
        val out = (System.getProperty("probe.out") ?: System.getenv("PROBE_OUT"))?.let(::File)
        val log = StringBuilder()
        val pkg = PluginPackage.readDirectory(dir!!)
        val plugin = WasmPlugin.load(pkg.manifest, pkg.wasmBytes, host)

        fun call(method: String, params: JsonObject = JsonObject(emptyMap())) {
            val result = runCatching { plugin.invoke(method, params) }
            log.append("=== $method\n")
            log.append(result.fold({ it.toString().take(4000) }, { "${it::class.simpleName}: ${it.message}" }))
            log.append("\n\n")
        }

        call("init", hostContract())
        call("ping")
        call("provider.info")
        call("login.start", buildJsonObject { put("provider", pkg.manifest.primaryProvider?.id ?: "") })
        call("models.list", buildJsonObject {
            put("provider", pkg.manifest.primaryProvider?.id ?: "")
            put("account", "1")
        })
        call("usage.query", buildJsonObject {
            put("provider", pkg.manifest.primaryProvider?.id ?: "")
            put("account", "1")
        })
        call("images.capabilities")
        println(log)
        out?.writeText(log.toString())
    }
}
