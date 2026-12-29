package dev.agent2api.provider.wasm

import com.dylibso.chicory.runtime.ExportFunction
import com.dylibso.chicory.runtime.HostFunction
import com.dylibso.chicory.runtime.ImportValues
import com.dylibso.chicory.runtime.Instance
import com.dylibso.chicory.runtime.Memory
import com.dylibso.chicory.runtime.WasmFunctionHandle
import com.dylibso.chicory.wasm.Parser
import com.dylibso.chicory.wasm.types.ValType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 单个提供商插件的 Wasm 实例。
 *
 * 协议与上游宿主一致：
 * - 导入只允许 `agent2api.call` / `agent2api.read` 两个函数；
 * - 导出 `a2a_abi_version` / `a2a_alloc` / `a2a_call`，可选 `a2a_message_limit`；
 * - 入站消息 `{"method","params"}` 写入 guest 内存后由 `a2a_call` 处理，回包是
 *   `{"result":...}` 或 `{"error":{...}}`，指针与长度打包在返回的 i64 里。
 *
 * 实例不是线程安全的，调用方需按实例串行使用。
 */
class WasmPlugin private constructor(
    val manifest: PackManifest,
    private val host: PluginHost,
    wasmBytes: ByteArray,
) {
    private val instance: Instance
    private val memory: Memory
    private val alloc: ExportFunction
    private val call: ExportFunction

    /** 插件通过 `a2a_abi_version` 声明的 ABI 版本，必须与清单 `protocol` 一致。 */
    val abiVersion: Long

    /** 单条消息上限：插件声明值与宿主上限取较小者。 */
    val messageLimit: Int

    /** 一次宿主调用写入的回包字节，等待 guest 通过 `agent2api.read` 取走。 */
    private var pendingReply: ByteArray = ByteArray(0)
    private var pendingOffset: Int = 0

    init {
        val module = Parser.parse(wasmBytes)
        val imports = ImportValues.builder()
            .addFunction(
                HostFunction(
                    "agent2api",
                    "call",
                    listOf(ValType.I32, ValType.I32),
                    listOf(ValType.I32),
                    WasmFunctionHandle { instance, args -> longArrayOf(handleHostCall(instance, args).toLong()) },
                ),
                HostFunction(
                    "agent2api",
                    "read",
                    listOf(ValType.I32, ValType.I32),
                    listOf(ValType.I32),
                    WasmFunctionHandle { _, args -> longArrayOf(handleHostRead(args).toLong()) },
                ),
            )
            .build()
        instance = Instance.builder(module)
            .withImportValues(imports)
            .withStart(false)
            .build()
        memory = instance.memory()
        alloc = instance.export("a2a_alloc")
        call = instance.export("a2a_call")

        val declared = runCatching { instance.export("a2a_abi_version").apply().firstOrNull() }.getOrNull()
            ?: throw IllegalStateException("Wasm 未导出 a2a_abi_version：${manifest.id}")
        require(declared == manifest.protocol.toLong()) {
            "Wasm 导出接口版本不一致：插件 ${manifest.id} 声明 ${manifest.protocol}，实际 $declared"
        }
        abiVersion = declared
        val limit = runCatching { instance.export("a2a_message_limit").apply().firstOrNull() }.getOrNull()
        messageLimit = if (limit != null && limit in 1..MAX_MESSAGE_BYTES) limit.toInt() else MAX_MESSAGE_BYTES
    }

    /** 调用插件方法，返回 `result`；插件报错时抛 [PluginCallException]。 */
    fun invoke(method: String, params: JsonElement? = null): JsonElement {
        val request = buildJsonObject {
            put("method", method)
            put("params", params ?: JsonNull)
        }
        val bytes = request.toString().encodeToByteArray()
        check(bytes.size <= messageLimit) { "插件输入超过单条消息上限" }

        val pointer = alloc.apply(bytes.size.toLong()).firstOrNull()?.toInt() ?: 0
        check(pointer > 0) { "插件分配内存失败" }
        memory.write(pointer, bytes)

        val packed = call.apply(pointer.toLong(), bytes.size.toLong()).firstOrNull() ?: 0L
        val replyPointer = (packed and 0xFFFF_FFFFL).toInt()
        val replyLength = (packed ushr 32).toInt()
        check(replyPointer > 0 && replyLength in 0..messageLimit) { "插件回包长度无效" }

        val reply = if (replyLength == 0) {
            "{\"result\":null}"
        } else {
            memory.readBytes(replyPointer, replyLength).decodeToString()
        }
        return unwrapReply(Json.parseToJsonElement(reply))
    }

    private fun handleHostCall(instance: Instance, args: LongArray): Int {
        val pointer = args.getOrNull(0)?.toInt() ?: 0
        val length = args.getOrNull(1)?.toInt() ?: -1
        if (pointer <= 0 || length < 0 || length > messageLimit) {
            return failReply(WireError("主程序收到的插件请求长度无效"))
        }
        val request = runCatching {
            Json.parseToJsonElement(instance.memory().readBytes(pointer, length).decodeToString())
        }.getOrNull() ?: return failReply(WireError("主程序收到的插件请求不是有效 JSON"))
        val obj = request as? JsonObject
            ?: return failReply(WireError("主程序收到的插件请求不是 JSON 对象"))
        val method = (obj["method"] as? JsonPrimitive)?.content.orEmpty()
        val params = obj["params"] ?: JsonNull

        val reply = try {
            encodeReply(host.dispatch(this, method, params))
        } catch (error: PluginCallException) {
            encodeError(error.error)
        } catch (error: Exception) {
            encodeError(WireError(error.message ?: "主程序处理插件请求失败"))
        }
        val bytes = reply.toString().encodeToByteArray()
        synchronized(this) {
            pendingReply = bytes
            pendingOffset = 0
        }
        return bytes.size
    }

    private fun handleHostRead(args: LongArray): Int {
        val pointer = args.getOrNull(0)?.toInt() ?: 0
        val capacity = args.getOrNull(1)?.toInt() ?: 0
        if (pointer <= 0 || capacity <= 0) return 0
        synchronized(this) {
            val remaining = pendingReply.size - pendingOffset
            if (remaining <= 0) return 0
            val count = minOf(capacity, remaining)
            memory.write(pointer, pendingReply.copyOfRange(pendingOffset, pendingOffset + count))
            pendingOffset += count
            return count
        }
    }

    private fun failReply(error: WireError): Int {
        val bytes = encodeError(error).toString().encodeToByteArray()
        synchronized(this) {
            pendingReply = bytes
            pendingOffset = 0
        }
        return bytes.size
    }

    companion object {
        private const val MAX_MESSAGE_BYTES = 16 * 1024 * 1024

        /** 从 wasm 字节加载插件并完成 ABI 校验。 */
        fun load(manifest: PackManifest, wasmBytes: ByteArray, host: PluginHost): WasmPlugin =
            WasmPlugin(manifest, host, wasmBytes)
    }
}
