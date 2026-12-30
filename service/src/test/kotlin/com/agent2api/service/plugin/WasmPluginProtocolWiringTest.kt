package com.agent2api.service.plugin

import dev.agent2api.provider.wasm.PackManifest
import dev.agent2api.provider.wasm.PackProvider
import dev.agent2api.provider.wasm.PluginCallException
import dev.agent2api.provider.wasm.PluginHost
import dev.agent2api.provider.wasm.WasmPlugin
import dev.agent2api.provider.wasm.WireError
import java.io.ByteArrayOutputStream
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * I-PROTO-WIRING 回归：`protocol.request` 必须把插件实际声明的 `messageLimit` 传入转换器，
 * 而不是沿用旧的 4 MiB 缺省上限；插件只回 `code` 不回 `status` 时，宿主也应按 code 补 413。
 */
class WasmPluginProtocolWiringTest {
    private val host = object : PluginHost {
        override fun dispatch(plugin: WasmPlugin, method: String, params: JsonElement): JsonElement =
            error("探针 wasm 不调用宿主：$method")
    }

    @Test
    fun protocolRequestUsesPluginMessageLimitInsteadOfLegacyFourMibDefault() {
        val oneMib = 1024 * 1024
        val plugin = WasmPlugin.load(probeManifest(), probeWasm(messageLimit = oneMib), host)
        assertEquals(oneMib, plugin.messageLimit)

        val small = requestParams("chat", "m", "hi")
        val converted = dispatchProtocolRequest(plugin, small, WasmProtocolConverters()) as JsonObject
        assertEquals("m", converted["model"]!!.jsonPrimitive.content)
        assertEquals(
            "hi",
            (converted["messages"] as JsonArray)[0].let { it as JsonObject }["content"]!!.jsonPrimitive.content,
        )

        // 1 MiB + 4 KiB 超过 1 MiB 插件通道（减去回包信封），但在旧 4 MiB 缺省值以内：
        // 只有把 plugin.messageLimit 真正传进来，这个请求才会得到 413。
        val oversize = requestParams("chat", "m", "x".repeat(oneMib + 4096))
        val error = assertThrows(PluginCallException::class.java) {
            dispatchProtocolRequest(plugin, oversize, WasmProtocolConverters())
        }
        assertEquals("plugin_request_too_large", error.error.code)
        assertEquals(413, error.error.status ?: -1)
        assertTrue(error.error.message.contains("超过协议转换上限 1 MiB"))

        // 同一请求走旧的无 channelLimit 入口仍能成功（<4 MiB），证明上面的失败确实来自通道上限。
        val legacy = WasmProtocolConverters().request(oversize) as JsonObject
        assertEquals("m", legacy["model"]!!.jsonPrimitive.content)
    }

    @Test
    fun pluginRequestTooLargeWithoutWireStatusFallsBackTo413() {
        assertEquals(413, pluginErrorHttpStatus(WireError("请求过大", code = "plugin_request_too_large")))
        assertEquals(503, pluginErrorHttpStatus(WireError("资源超限", code = "plugin_resource_limit")))
        assertEquals(501, pluginErrorHttpStatus(WireError("不支持", code = "unsupported")))
        assertEquals(502, pluginErrorHttpStatus(WireError("未知错误", code = "something_else")))
        assertEquals(502, pluginErrorHttpStatus(WireError("无 code")))
        // 两个宿主固定语义 code 优先于插件回传 status（上游 rpc.rs:603-609）。
        assertEquals(
            413,
            pluginErrorHttpStatus(WireError("限流", code = "plugin_request_too_large", status = 429)),
        )
        assertEquals(
            503,
            pluginErrorHttpStatus(WireError("资源超限", code = "plugin_resource_limit", status = 429)),
        )
        // 其它 code 仍尊重插件显式 status；只有缺失 status 时才走 code 兜底。
        assertEquals(
            429,
            pluginErrorHttpStatus(WireError("限流", code = "plugin_rate_limited", status = 429)),
        )
        assertEquals(
            403,
            pluginErrorHttpStatus(WireError("禁止访问", code = "forbidden", status = 403)),
        )
    }

    private fun requestParams(protocol: String, model: String, text: String): JsonObject = buildJsonObject {
        put("protocol", JsonPrimitive(protocol))
        put(
            "body",
            buildJsonObject {
                put(
                    "messages",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("role", JsonPrimitive("user"))
                                put("content", JsonPrimitive(text))
                            },
                        )
                    },
                )
            },
        )
        put("model", JsonPrimitive(model))
    }

    private fun probeManifest() = PackManifest(
        id = "probe",
        name = "Probe",
        description = "",
        version = "0.0.1",
        protocol = 1,
        providers = listOf(PackProvider("probe", "Probe", 0, true)),
        wasmFile = "probe.wasm",
        icons = emptyMap(),
    )

    /**
     * 生成一个最小、合法的 ABI v1 wasm 探针：导出 memory / a2a_abi_version /
     * a2a_alloc / a2a_call / a2a_message_limit；不实际执行 guest 调用，只用于加载并读取
     * 插件声明的 `messageLimit`。
     */
    private fun probeWasm(messageLimit: Int): ByteArray {
        fun u8(value: Int): ByteArray = byteArrayOf(value.toByte())
        fun str(value: String): ByteArray {
            val bytes = value.toByteArray(Charsets.UTF_8)
            require(bytes.size < 128)
            return concat(u8(bytes.size), bytes)
        }
        fun vec(vararg entries: ByteArray): ByteArray = concat(u8(entries.size), *entries)
        fun sleb(value: Int): ByteArray {
            val out = ByteArrayOutputStream()
            var current = value
            while (true) {
                var byte = current and 0x7f
                current = current shr 7
                val done = (current == 0 && (byte and 0x40) == 0) || (current == -1 && (byte and 0x40) != 0)
                if (!done) byte = byte or 0x80
                out.write(byte)
                if (done) break
            }
            return out.toByteArray()
        }

        val out = ByteArrayOutputStream()
        fun section(id: Int, content: ByteArray) {
            require(content.size < 128)
            out.write(id)
            out.write(content.size)
            out.write(content)
        }

        out.write(byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00))

        // 类型：0 () -> i32；1 (i32) -> i32；2 (i32, i32) -> i32（宿主 call 导入）；
        // 3 (i32, i32) -> i64（guest a2a_call 导出）。
        section(
            1,
            vec(
                byteArrayOf(0x60, 0x00, 0x01, 0x7f),
                byteArrayOf(0x60, 0x01, 0x7f, 0x01, 0x7f),
                byteArrayOf(0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7f),
                byteArrayOf(0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e),
            ),
        )
        // 导入：agent2api.call((i32,i32)->i32) 与 agent2api.read((i32,i32)->i32)
        section(
            2,
            vec(
                concat(str("agent2api"), str("call"), u8(0x00), u8(0x02)),
                concat(str("agent2api"), str("read"), u8(0x00), u8(0x02)),
            ),
        )
        // 定义函数 0..3（全局索引 2..5）：abi=() -> i32，alloc=(i32)->i32，call=(i32,i32)->i64，
        // message_limit=() -> i32。
        section(
            3,
            vec(
                u8(0x00),
                u8(0x01),
                u8(0x03),
                u8(0x00),
            ),
        )
        // 1 页内存。
        section(5, vec(byteArrayOf(0x00, 0x01)))
        section(
            7,
            vec(
                concat(str("memory"), byteArrayOf(0x02, 0x00)),
                concat(str("a2a_abi_version"), byteArrayOf(0x00, 0x02)),
                concat(str("a2a_alloc"), byteArrayOf(0x00, 0x03)),
                concat(str("a2a_call"), byteArrayOf(0x00, 0x04)),
                concat(str("a2a_message_limit"), byteArrayOf(0x00, 0x05)),
            ),
        )

        fun body(code: ByteArray): ByteArray {
            val inner = concat(byteArrayOf(0x00), code, byteArrayOf(0x0b))
            return concat(u8(inner.size), inner)
        }
        section(
            10,
            vec(
                body(byteArrayOf(0x41, 0x01)),
                body(concat(byteArrayOf(0x41), sleb(1024))),
                body(byteArrayOf(0x42, 0x00)),
                body(concat(byteArrayOf(0x41), sleb(messageLimit))),
            ),
        )
        return out.toByteArray()
    }

    private fun concat(vararg arrays: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        arrays.forEach { out.write(it) }
        return out.toByteArray()
    }
}
