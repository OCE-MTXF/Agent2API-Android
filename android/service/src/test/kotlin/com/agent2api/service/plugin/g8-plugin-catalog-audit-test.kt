package com.agent2api.service.plugin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** g8-plugin-catalog 审计新增：插件状态存储与上游 `plugin_host/wasm/state.rs` 的差异回归。 */
class G8PluginCatalogStateStoreTest {

    @Test
    fun schemaMismatchReturnsIncompatibleEntryInsteadOfWipingIt() {
        val state = PluginStateStore()
        state.compareExchange("p:login", "flow", 1, 0, JsonPrimitive("abc"), 60_000)

        val read = state.get("p:login", "flow", 2)
        assertEquals(1L, (read["revision"] as JsonPrimitive).long)
        assertEquals(1L, (read["schema"] as JsonPrimitive).long)
        assertFalse((read["compatible"] as JsonPrimitive).boolean)
        assertEquals("abc", (read["value"] as JsonPrimitive).content)
        assertTrue(read.containsKey("expires_at"))
    }

    @Test
    fun missingSchemaIsRejected() {
        val state = PluginStateStore()
        assertThrows(IllegalStateException::class.java) {
            state.get("p:login", "flow", 0)
        }
        assertThrows(IllegalStateException::class.java) {
            state.compareExchange("p:login", "flow", -1, 0, JsonPrimitive("x"), 60_000)
        }
    }

    @Test
    fun valueLimitCountsUtf8BytesNotCharacters() {
        val state = PluginStateStore()
        // 90_000 个汉字 = 270KB UTF-8，但 Kotlin String.length 只有 90_000 < 256KB。
        val value = JsonObject(mapOf("v" to JsonPrimitive("多".repeat(90_000))))
        assertThrows(IllegalStateException::class.java) {
            state.compareExchange("p:login", "flow", 1, 0, value, 60_000)
        }
    }
}

/** g8-plugin-catalog 审计新增：发布目录的通道过滤与 semver 比较。 */
class G8PluginCatalogReleaseCatalogTest {

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

    @Test
    fun parseSkipsDraftsPrereleasesAndNonHttpsAssets() {
        val json = """
            [
              {
                "tag_name": "v1",
                "draft": true,
                "assets": [
                  { "name": "agent2api-wasm-draft-1.0.0-wasm32-unknown-unknown.zip",
                    "browser_download_url": "https://github.com/Agent2Builder/agent2api-providers-releases/releases/download/v1/a.zip" }
                ]
              },
              {
                "tag_name": "v2",
                "prerelease": true,
                "assets": [
                  { "name": "agent2api-wasm-flagged-1.0.0-wasm32-unknown-unknown.zip",
                    "browser_download_url": "https://github.com/Agent2Builder/agent2api-providers-releases/releases/download/v2/a.zip" }
                ]
              },
              {
                "tag_name": "v3",
                "assets": [
                  { "name": "agent2api-wasm-suffixed-1.0.0-beta.1-wasm32-unknown-unknown.zip",
                    "browser_download_url": "https://github.com/Agent2Builder/agent2api-providers-releases/releases/download/v3/a.zip" },
                  { "name": "agent2api-wasm-plainhttp-1.0.0-wasm32-unknown-unknown.zip",
                    "browser_download_url": "http://example.test/a.zip" },
                  { "name": "agent2api-wasm-badversion-1-wasm32-unknown-unknown.zip",
                    "browser_download_url": "https://github.com/Agent2Builder/agent2api-providers-releases/releases/download/v3/a.zip" },
                  { "name": "agent2api-wasm-stable-1.0.0-wasm32-unknown-unknown.zip",
                    "browser_download_url": "https://github.com/Agent2Builder/agent2api-providers-releases/releases/download/v3/a.zip" }
                ]
              }
            ]
        """.trimIndent()

        val assets = PluginReleaseCatalog.parse(json)
        assertEquals(listOf("stable"), assets.map { it.providerId })
        assertEquals("1.0.0", assets.single().version)
    }

    @Test
    fun comparesPrereleaseVersionsLikeSemver() {
        val catalog = PluginReleaseCatalog
        // 同核心号：正式版 > 预发布版。
        assertTrue(catalog.isNewer("1.0.0-beta.2", "1.0.0"))
        assertFalse(catalog.isNewer("1.0.0", "1.0.0-beta.2"))
        // 数字标识符按数值比较。
        assertTrue(catalog.isNewer("1.0.0-beta.9", "1.0.0-beta.10"))
        // 标识符少的更小：alpha < alpha.1。
        assertTrue(catalog.isNewer("1.0.0-alpha", "1.0.0-alpha.1"))
        assertFalse(catalog.isNewer("1.0.0-alpha.1", "1.0.0-alpha"))
        // 数字标识符小于非数字。
        assertTrue(catalog.isNewer("1.0.0-1", "1.0.0-alpha"))
        assertTrue(catalog.isPrereleaseVersion("2.0.0-rc.1"))
        assertFalse(catalog.isPrereleaseVersion("2.0.0"))
        assertFalse(catalog.isPrereleaseVersion("2.0.0.1"))
    }

    @Test
    fun onlyTrustsOfficialReleaseDownloadUrls() {
        val ok = PluginReleaseCatalog.isTrustedDownloadUrl(
            "https://github.com/Agent2Builder/agent2api-providers-releases/releases/download/v3/stable.zip",
        )
        assertTrue(ok)
        assertFalse(
            PluginReleaseCatalog.isTrustedDownloadUrl(
                "http://github.com/Agent2Builder/agent2api-providers-releases/releases/download/v3/stable.zip",
            ),
        )
        assertFalse(
            PluginReleaseCatalog.isTrustedDownloadUrl(
                "https://evil.example/Agent2Builder/agent2api-providers-releases/releases/download/v3/stable.zip",
            ),
        )
        assertFalse(
            PluginReleaseCatalog.isTrustedDownloadUrl(
                "https://github.com/other/repo/releases/download/v3/stable.zip",
            ),
        )
    }
}

/** g8-plugin-catalog 审计新增：`NormalizedAccount` 落库时的凭据/名称取值。 */
class G8PluginCatalogAccountWriterTest {

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

    @Test
    fun normalizedAccountStoresSecretOnlyAndUsesPublicName() {
        val account = obj(
            """{"secret":{"token":"t","refreshToken":"r"},"public":{"name":"Trae 账号","uid":"u"},"identity":"uid:u"}""",
        )
        assertEquals(obj("""{"token":"t","refreshToken":"r"}"""), PluginAccountWriter.credentials(account))
        assertEquals("Trae 账号", PluginAccountWriter.displayName("trae", account))
    }

    @Test
    fun publicOnlyAccountHasNoCredentialsInsteadOfStoringPublicView() {
        val account = obj("""{"public":{"name":"X","uid":"u"},"identity":"uid:u"}""")
        assertNull(PluginAccountWriter.credentials(account))
        assertEquals("X", PluginAccountWriter.displayName("p", account))
    }

    @Test
    fun legacyFlatAccountStillStoresWholeObject() {
        val account = obj("""{"apiKey":"k","label":"旧版账号"}""")
        assertEquals(account, PluginAccountWriter.credentials(account))
        assertEquals("旧版账号", PluginAccountWriter.displayName("p", account))
    }

    @Test
    fun displayNameFallsBackToProviderAndIsBounded() {
        assertEquals("p", PluginAccountWriter.displayName("p", obj("""{"secret":{}}""")))
        val longName = "名".repeat(200)
        assertEquals(120, PluginAccountWriter.displayName("p", obj("""{"public":{"name":"$longName"}}""")).length)
    }
}
