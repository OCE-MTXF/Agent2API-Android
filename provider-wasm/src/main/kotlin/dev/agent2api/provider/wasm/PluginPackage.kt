package dev.agent2api.provider.wasm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * 磁盘上的一个插件包：`pack.json` 清单 + 对应的 `.wasm` 二进制。
 *
 * 包来源有三类：应用内置资源、用户下载的 zip、用户从 URL 安装的目录。
 * 加载时只校验清单与 wasm 是否配对，不做签名验证（签名由上游发布流程负责）。
 */
class PluginPackage(
    val manifest: PackManifest,
    val wasmBytes: ByteArray,
    val root: File,
    val spec: WasmSpec = WasmSpec.EMPTY,
) {
    companion object {
        private const val MAX_WASM_BYTES = 64 * 1024 * 1024

        /** 读取一个已经解包好的目录（垃圾回收：缺少 pack.json / wasm 时给出明确错误）。 */
        fun readDirectory(dir: File): PluginPackage {
            val manifestFile = File(dir, "pack.json")
            require(manifestFile.isFile) { "插件目录缺少 pack.json：${dir.path}" }
            val json = Json.parseToJsonElement(manifestFile.readText()) as? JsonObject
                ?: throw IllegalArgumentException("pack.json 不是 JSON 对象：${dir.path}")
            val manifest = PackManifest.parse(json, dir.name)
            val wasmFile = File(dir, manifest.wasmFile)
            require(wasmFile.isFile) { "插件目录缺少 wasm 文件 ${manifest.wasmFile}：${dir.path}" }
            require(wasmFile.length() in 1..MAX_WASM_BYTES.toLong()) { "插件 wasm 大小超出限制：${wasmFile.path}" }
            // 严格解析清单，并把包内首个提供商传给仅按提供商生效的校验（上游 providers[0].id）。
            val spec = WasmSpec.parseOrNull(
                File(dir, "wasm.json").takeIf { it.isFile }?.readText(),
                manifest.primaryProvider?.id,
            ) ?: WasmSpec.EMPTY
            return PluginPackage(manifest, wasmFile.readBytes(), dir, spec)
        }

        /**
         * 解压 zip 到一个新的目录并读取。
         *
         * 解压前校验每个条目落在目标目录内，避免 `../` 越界写入。
         */
        fun extractZip(zip: File, destination: File): PluginPackage {
            val target = destination.canonicalFile
            require(!target.exists() || target.listFiles().isNullOrEmpty()) { "插件解压目标目录非空：${target.path}" }
            target.mkdirs()
            ZipInputStream(zip.inputStream().buffered()).use { input ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val file = File(target, entry.name).canonicalFile
                    require(file.path.startsWith(target.path + File.separator)) { "插件包包含越界路径：${entry.name}" }
                    file.parentFile?.mkdirs()
                    file.writeBytes(input.readAllBytesBounded(MAX_WASM_BYTES))
                }
            }
            return readDirectory(target)
        }

        private fun InputStream.readAllBytesBounded(limit: Int): ByteArray {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = read(buffer)
                if (read < 0) break
                require(output.size() + read <= limit) { "插件包条目过大" }
                output.write(buffer, 0, read)
            }
            return output.toByteArray()
        }
    }
}
