package com.agent2api.service.plugin

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 已安装插件目录的安全 ZIP 打包导出工具（Android parity）。
 *
 * 安全边界：
 * - 只允许打包注册表中已登记的插件目录，不接受任意磁盘路径。
 * - 拒绝符号链接（含根目录本身），防止借由插件目录内的软链读取宿主文件。
 * - 统一使用 POSIX `/` 路径分隔符，并按字典序写入条目，保证结果跨平台可复现。
 * - 对文件数与总字节数施加显式上限，避免异常大包占满内存。
 */
const val MAX_PACK_EXPORT_ENTRIES = 1024

/** 与上游插件包导入/导出使用的 `MAX_PACK_BYTES`（24 MiB）一致。 */
const val MAX_PACK_EXPORT_BYTES = 24L * 1024L * 1024L

/** 已登记插件包的只读引用；[directory] 必须来自插件宿主的安装根目录。 */
data class InstalledPluginPackRef(
    val id: String,
    val version: String,
    val directory: File,
)

data class ExportedPluginPack(
    val filename: String,
    val bytes: ByteArray,
) {
    val size: Int
        get() = bytes.size
}

/** 上游导出器返回 400 文案；Android 侧用它承载同样的用户可见错误。 */
class PluginPackExportException(message: String) : Exception(message)

object PluginPackExport {
    /** 生成安全的 ZIP 下载文件名：仅保留 ASCII 字母、数字、`-`、`_`、`.`。 */
    fun safeZipFilename(id: String, version: String): String {
        fun clean(raw: String, fallback: String): String {
            val out = StringBuilder(raw.length)
            for (ch in raw) {
                if (ch.isAsciiLetterOrDigit() || ch == '-' || ch == '_' || ch == '.') {
                    out.append(ch)
                } else {
                    out.append('-')
                }
            }
            val trimmed = out.toString().trim('.', '-')
            return if (trimmed.isEmpty()) fallback else trimmed
        }
        val safeId = clean(id, "plugin")
        val safeVersion = clean(version, "0.0.0")
        return "$safeId-$safeVersion.zip"
    }

    private fun Char.isAsciiLetterOrDigit(): Boolean =
        this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

    /**
     * 从注册表中导出已安装插件包。调用方只传入由插件安装根目录登记出来的包，
     * 不允许用任意磁盘路径绕过注册表。
     */
    fun exportPackZip(
        packId: String,
        installedPacks: List<InstalledPluginPackRef>,
        maxBytes: Long = MAX_PACK_EXPORT_BYTES,
        maxEntries: Int = MAX_PACK_EXPORT_ENTRIES,
    ): ExportedPluginPack {
        val id = packId.trim()
        if (id.isEmpty()) throw PluginPackExportException("缺少插件包 id")
        val pack = installedPacks.firstOrNull { it.id == id }
            ?: throw PluginPackExportException("未找到对应的已安装插件包")
        if (!isSafeSegment(pack.id) || !isSafeSegment(pack.version)) {
            throw PluginPackExportException("插件包标识或版本号包含非法路径字符")
        }
        val bytes = zipDirBytes(pack.directory, maxBytes, maxEntries)
        return ExportedPluginPack(safeZipFilename(pack.id, pack.version), bytes)
    }

    /**
     * 导出管理接口通用的 JSON 响应载荷，字段与上游 `export_zip_json` 一致：
     * `{filename, zipBase64, size}`。
     */
    fun exportZipJson(exported: ExportedPluginPack): JsonObject = JsonObject(
        mapOf(
            "filename" to JsonPrimitive(exported.filename),
            "zipBase64" to JsonPrimitive(Base64.getEncoder().encodeToString(exported.bytes)),
            "size" to JsonPrimitive(exported.size),
        ),
    )

    /** 拒绝空段、路径分隔符、`..` 和以点开头的隐藏/相对目录名。 */
    fun isSafeSegment(raw: String): Boolean =
        raw.isNotEmpty() && !raw.contains('/') && !raw.contains('\\') &&
            !raw.contains("..") && !raw.startsWith('.')

    /** 递归将 [dir] 下的常规文件打成 ZIP 字节。 */
    fun zipDirBytes(
        dir: File,
        maxBytes: Long = MAX_PACK_EXPORT_BYTES,
        maxEntries: Int = MAX_PACK_EXPORT_ENTRIES,
    ): ByteArray {
        val rootPath = dir.toPath()
        val rootMeta = readNoFollowAttributes(rootPath, "插件安装目录不存在，可能已被移动或删除")
        if (rootMeta.isSymbolicLink) {
            throw PluginPackExportException("插件安装目录是符号链接，已拒绝导出")
        }
        if (!rootMeta.isDirectory) {
            throw PluginPackExportException("插件安装路径不是目录")
        }

        val files = ArrayList<Pair<String, File>>()
        collectFiles(rootPath, rootPath, maxEntries, files)
        if (files.isEmpty()) {
            throw PluginPackExportException("插件安装目录为空，无法导出")
        }
        files.sortBy { it.first }

        val uncompressedLimit = if (maxBytes > Long.MAX_VALUE / 4) {
            Long.MAX_VALUE
        } else {
            maxBytes * 4
        }
        val out = ByteArrayOutputStream()
        val zip = ZipOutputStream(out)
        try {
            var totalUncompressed = 0L
            for ((relativePath, path) in files) {
                val meta = readNoFollowAttributes(path.toPath(), "插件安装目录不存在，可能已被移动或删除")
                if (meta.isSymbolicLink || !meta.isRegularFile) {
                    throw PluginPackExportException(
                        "插件目录包含不安全的文件项（$relativePath），已拒绝导出",
                    )
                }
                val length = meta.size()
                totalUncompressed = if (totalUncompressed > Long.MAX_VALUE - length) {
                    Long.MAX_VALUE
                } else {
                    totalUncompressed + length
                }
                if (totalUncompressed > uncompressedLimit) {
                    throw PluginPackExportException("插件解压体积超出导出上限")
                }
                val data = try {
                    path.readBytes()
                } catch (error: IOException) {
                    throw PluginPackExportException(
                        "读取插件文件失败（$relativePath）：${describe(error)}",
                    )
                }
                val entry = ZipEntry(relativePath).apply {
                    method = ZipEntry.DEFLATED
                }
                zip.putNextEntry(entry)
                zip.write(data)
                zip.closeEntry()
            }
            zip.finish()
        } finally {
            zip.close()
        }

        val bytes = out.toByteArray()
        if (bytes.isEmpty() || bytes.size > maxBytes) {
            val limitMiB = maxBytes / (1024L * 1024L)
            throw PluginPackExportException("导出 ZIP 体积超出 ${limitMiB} MiB 上限")
        }
        return bytes
    }

    private fun readNoFollowAttributes(
        path: Path,
        missingMessage: String,
    ): BasicFileAttributes = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: IOException) {
        throw PluginPackExportException(missingMessage)
    }

    private fun collectFiles(
        root: Path,
        current: Path,
        maxEntries: Int,
        out: MutableList<Pair<String, File>>,
    ) {
        val entries = try {
            Files.newDirectoryStream(current)
        } catch (error: IOException) {
            throw PluginPackExportException(
                "读取插件目录失败：${describe(error)}",
            )
        }
        entries.use { stream ->
            for (path in stream) {
                val meta = readNoFollowAttributes(path, "插件安装目录不存在，可能已被移动或删除")
                if (meta.isSymbolicLink) {
                    throw PluginPackExportException("插件目录包含符号链接，已拒绝导出")
                }
                when {
                    meta.isDirectory -> collectFiles(root, path, maxEntries, out)
                    meta.isRegularFile -> {
                        if (out.size >= maxEntries) {
                            throw PluginPackExportException("插件文件数量超出导出上限")
                        }
                        val relativePath = root.relativize(path)
                            .joinToString("/") { it.toString() }
                        if (relativePath.isEmpty() || relativePath.contains("..") ||
                            relativePath.startsWith('/')
                        ) {
                            throw PluginPackExportException("插件目录包含非法相对路径")
                        }
                        out += relativePath to path.toFile()
                    }
                    // 上游同样忽略设备/管道等特殊项；只有后续加入 ZIP 的常规文件才会再校验。
                    else -> Unit
                }
            }
        }
    }

    private fun describe(error: IOException): String =
        error.message ?: error.javaClass.simpleName
}
