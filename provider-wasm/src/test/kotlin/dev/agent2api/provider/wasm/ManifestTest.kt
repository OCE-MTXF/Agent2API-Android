package dev.agent2api.provider.wasm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ManifestTest {
    private val sample = """
        {
          "id": "agent2api-wasm-demo",
          "name": "Demo",
          "description": "示例插件",
          "version": "1.2.3",
          "protocol": 1,
          "providers": [
            {"id": "demo", "label": "Demo", "order": 7, "default_enabled": false},
            {"id": "demo-intl", "label": "Demo Intl", "order": 8, "default_enabled": true}
          ],
          "entry": {"wasm32-unknown-unknown": "demo.wasm"},
          "icons": "assets"
        }
    """.trimIndent()

    @Test
    fun parsesProvidersEntryAndIconDirectory() {
        val manifest = PackManifest.parse(Json.parseToJsonElement(sample) as JsonObject, "fallback")
        assertEquals("agent2api-wasm-demo", manifest.id)
        assertEquals(1, manifest.protocol)
        assertEquals("demo.wasm", manifest.wasmFile)
        assertEquals("assets", manifest.iconDir)
        assertEquals(listOf("demo", "demo-intl"), manifest.providers.map { it.id })
        assertEquals(false, manifest.providers.first().defaultEnabled)
    }

    @Test
    fun desktopOnlyCapabilitiesAreDeclaredAsCompatibilityShims() {
        val shim = WasmSpec(1, listOf("native.helpers.v1", "desktop.credentials.v1", "desktop.launch.v1"), emptyList(), emptyList())
        assertTrue(shim.missingCapabilities().isEmpty())

        val unsupported = WasmSpec(
            1,
            listOf("desktop.credentials.v1", "login.captcha.geetest.v1", "login.managed.v1", "login.loopback.v1"),
            emptyList(),
            emptyList(),
        )
        assertEquals(
            listOf("login.captcha.geetest.v1", "login.managed.v1", "login.loopback.v1"),
            unsupported.missingCapabilities(),
        )

        val managed = WasmSpec(1, listOf("login.managed.v1", "login.loopback.v1"), emptyList(), emptyList())
        assertEquals(listOf("login.managed.v1", "login.loopback.v1"), managed.missingCapabilities())
    }

    @Test
    fun defaultsWasmFileNameFromPackId() {
        val manifest = PackManifest.parse(Json.parseToJsonElement("""{"id":"agent2api-wasm-x"}""") as JsonObject)
        assertEquals("x.wasm", manifest.wasmFile)
        assertNull(manifest.iconDir)
        assertTrue(manifest.providers.isEmpty())
        assertEquals(1, manifest.protocol)
    }

    @Test
    fun readsPackageDirectory() {
        val dir = createTempDir("plugin-read")
        dir.resolve("pack.json").writeText(sample)
        dir.resolve("demo.wasm").writeBytes(byteArrayOf(0, 97, 115, 109))
        val pkg = PluginPackage.readDirectory(dir)
        assertEquals("demo", pkg.manifest.providers.single { it.id == "demo" }.id)
        assertEquals(4, pkg.wasmBytes.size)
    }

    @Test
    fun rejectsZipTraversal() {
        val zip = File.createTempFile("plugin", ".zip")
        ZipOutputStream(zip.outputStream()).use { output ->
            output.putNextEntry(ZipEntry("../escape.txt"))
            output.write("x".toByteArray())
            output.closeEntry()
        }
        val destination = createTempDir("plugin-extract")
        val failure = runCatching { PluginPackage.extractZip(zip, destination) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertTrue(failure!!.message!!.contains("越界路径"))
    }
}
