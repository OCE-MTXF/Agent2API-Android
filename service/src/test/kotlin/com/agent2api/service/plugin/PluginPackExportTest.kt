package com.agent2api.service.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.util.Base64
import java.util.zip.ZipInputStream

class PluginPackExportTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun safeZipFilenameSanitizesUnsafeChars() {
        assertEquals(
            "agent2api-intern-inkstone-0.8.3.zip",
            PluginPackExport.safeZipFilename("agent2api-intern-inkstone", "0.8.3"),
        )
        assertEquals(
            "evil-id-1.0.0.zip",
            PluginPackExport.safeZipFilename("../evil/id", "1.0.0"),
        )
        assertEquals(
            "plugin-0.0.0.zip",
            PluginPackExport.safeZipFilename("", ""),
        )
    }

    @Test
    fun zipDirBytesRoundtripsNestedFilesInSortedOrder() {
        val root = tmp.newFolder("roundtrip")
        root.resolve("bin").mkdirs()
        root.resolve("pack.json").writeText("{\"id\":\"demo\"}")
        root.resolve("bin/plugin.wasm").writeBytes(byteArrayOf(0, 0x61, 0x73, 0x6D))

        val bytes = PluginPackExport.zipDirBytes(root, maxBytes = 1024L * 1024L, maxEntries = 32)
        val entries = readZipEntries(bytes)

        assertEquals(2, entries.size)
        assertEquals("bin/plugin.wasm", entries[0].first)
        assertEquals(byteArrayOf(0, 0x61, 0x73, 0x6D).toList(), entries[0].second.toList())
        assertEquals("pack.json", entries[1].first)
        assertEquals("{\"id\":\"demo\"}", String(entries[1].second))
    }

    @Test
    fun exportPackUsesRegisteredDirectoryAndSafeName() {
        val dir = tmp.newFolder("demo-pack")
        dir.resolve("pack.json").writeText("{\"id\":\"demo\"}")
        dir.resolve("plugin.wasm").writeBytes(byteArrayOf(0, 0x61, 0x73, 0x6D))
        val ref = InstalledPluginPackRef("agent2api-demo", "1.2.3", dir)

        val exported = PluginPackExport.exportPackZip("agent2api-demo", listOf(ref))

        assertEquals("agent2api-demo-1.2.3.zip", exported.filename)
        val entries = readZipEntries(exported.bytes)
        assertEquals(listOf("pack.json", "plugin.wasm"), entries.map { it.first })
    }

    @Test
    fun exportPackRejectsMissingPackId() {
        val error = expectError("缺少插件包 id") {
            PluginPackExport.exportPackZip("  ", emptyList())
        }
        assertEquals("缺少插件包 id", error.message)
    }

    @Test
    fun exportPackRejectsUnknownPack() {
        val dir = tmp.newFolder("known")
        val ref = InstalledPluginPackRef("known", "1.0.0", dir)

        expectError("未找到对应的已安装插件包") {
            PluginPackExport.exportPackZip("unknown", listOf(ref))
        }
    }

    @Test
    fun exportPackRejectsUnsafeRegisteredIdentifier() {
        val dir = tmp.newFolder("target")
        val ref = InstalledPluginPackRef("../evil", "1.0.0", dir)

        expectError("插件包标识或版本号包含非法路径字符") {
            PluginPackExport.exportPackZip("../evil", listOf(ref))
        }
    }

    @Test
    fun zipDirBytesRejectsMissingDirectory() {
        expectError("插件安装目录不存在，可能已被移动或删除") {
            PluginPackExport.zipDirBytes(tmp.root.resolve("missing"))
        }
    }

    @Test
    fun zipDirBytesRejectsNonDirectoryRoot() {
        val file = tmp.newFile("not-dir")
        expectError("插件安装路径不是目录") {
            PluginPackExport.zipDirBytes(file)
        }
    }

    @Test
    fun zipDirBytesRejectsEmptyDirectory() {
        val dir = tmp.newFolder("empty")
        expectError("插件安装目录为空，无法导出") {
            PluginPackExport.zipDirBytes(dir)
        }
    }

    @Test
    fun zipDirBytesRejectsEntryLimit() {
        val dir = tmp.newFolder("many")
        dir.resolve("a.txt").writeText("a")
        dir.resolve("b.txt").writeText("b")

        expectError("插件文件数量超出导出上限") {
            PluginPackExport.zipDirBytes(dir, maxBytes = 1024L * 1024L, maxEntries = 1)
        }
    }

    @Test
    fun zipDirBytesRejectsUncompressedLimit() {
        val dir = tmp.newFolder("large")
        dir.resolve("large.bin").writeBytes(ByteArray(5))

        expectError("插件解压体积超出导出上限") {
            PluginPackExport.zipDirBytes(dir, maxBytes = 1L, maxEntries = 32)
        }
    }

    @Test
    fun zipDirBytesRejectsRootSymlink() {
        val outside = tmp.newFolder("outside")
        val link = tmp.root.resolve("pack-link")
        assumeTrue(createSymlink(link.toPath(), outside.toPath()))

        expectError("插件安装目录是符号链接，已拒绝导出") {
            PluginPackExport.zipDirBytes(link)
        }
    }

    @Test
    fun zipDirBytesRejectsFileEntrySymlink() {
        val dir = tmp.newFolder("with-link")
        val outside = tmp.newFile("secret.txt")
        val link = dir.resolve("leak.txt")
        assumeTrue(createSymlink(link.toPath(), outside.toPath()))

        expectError("插件目录包含符号链接，已拒绝导出") {
            PluginPackExport.zipDirBytes(dir)
        }
    }

    @Test
    fun exportZipJsonUsesStandardBase64AndSize() {
        val payload = byteArrayOf(0, 0x61, 0x73, 0x6D)
        val json = PluginPackExport.exportZipJson(
            ExportedPluginPack("demo.zip", payload),
        )

        assertEquals("demo.zip", json["filename"]?.jsonPrimitive?.content)
        assertEquals(
            Base64.getEncoder().encodeToString(payload),
            json["zipBase64"]?.jsonPrimitive?.content,
        )
        assertEquals("4", json["size"]?.jsonPrimitive?.content)
    }

    private fun readZipEntries(bytes: ByteArray): List<Pair<String, ByteArray>> {
        val entries = ArrayList<Pair<String, ByteArray>>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries += entry.name to zip.readBytes()
                zip.closeEntry()
            }
        }
        return entries
    }

    private fun createSymlink(link: java.nio.file.Path, target: java.nio.file.Path): Boolean =
        try {
            Files.createSymbolicLink(link, target)
            true
        } catch (_: Exception) {
            false
        }

    private inline fun expectError(
        expectedText: String,
        block: () -> Unit,
    ): PluginPackExportException = try {
        block()
        fail("Expected PluginPackExportException containing: $expectedText")
        throw AssertionError("unreachable")
    } catch (error: PluginPackExportException) {
        assertTrue(
            "Unexpected message: ${error.message}",
            error.message.orEmpty().contains(expectedText),
        )
        error
    }
}
