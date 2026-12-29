package com.agent2api.service.plugin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 官方 wasm 插件发布目录。
 *
 * 发布仓库 `Agent2Builder/agent2api-providers-releases` 每个 tag 下都带一组
 * `agent2api-wasm-<providerId>-<version>-wasm32-unknown-unknown.zip`；这里只做两件事：
 * 列出可下载的 wasm 包，并把「providerId -> 最新 asset」算出来给界面用。
 *
 * 目录只读、不缓存到磁盘：包体下载仍交给 [PluginManager.installFromUrl]，与手动粘贴 URL 同一条路径。
 */
object PluginReleaseCatalog {

    /** 一个 wasm 插件发布包。 */
    data class WasmAsset(
        val providerId: String,
        val version: String,
        val name: String,
        val url: String,
    )

    private const val API = "https://api.github.com/repos/Agent2Builder/agent2api-providers-releases/releases?per_page=40"

    /** 目录响应上限：GitHub 40 条 release 正常远小于此值。 */
    private const val MAX_CATALOG_BYTES = 8 * 1024 * 1024

    /** 官方发布仓库的「下载路径」前缀：浏览器下载地址必须落在它下面。 */
    private const val REPO_DOWNLOAD_PATH =
        "Agent2Builder/agent2api-providers-releases/releases/download/"

    private val TRUSTED_DOWNLOAD_HOSTS = setOf("github.com", "www.github.com")

    /** 目录请求同样走插件出口（跟随设置页「上游代理」）。 */
    private val client: OkHttpClient get() = PluginEgress.client()

    /** 拉取最近若干次发布；网络失败时抛出异常，由界面转成提示文本。 */
    fun fetch(): List<WasmAsset> {
        val request = Request.Builder()
            .url(API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "agent2api-android")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("插件发布目录请求失败：HTTP ${response.code}")
            val body = response.body?.string().orEmpty()
            // 目录来自外部服务：先限体积再解析，避免异常响应把内存吃满。
            if (body.toByteArray(Charsets.UTF_8).size > MAX_CATALOG_BYTES) {
                error("插件发布目录响应超过大小限制")
            }
            return parse(body).filter { isTrustedDownloadUrl(it.url) }
        }
    }

    /**
     * 解析 GitHub releases 数组，只保留稳定通道里能识别出 providerId 的 wasm 包。
     *
     * 与上游 `pick_listed_release` 对齐：草稿、预发布（`prerelease` 标记或版本号带
     * `-` 预发布段）、版本号不可比较的资产都不进稳定通道。
     */
    fun parse(text: String): List<WasmAsset> {
        val releases = Json.parseToJsonElement(text) as? JsonArray ?: return emptyList()
        val found = ArrayList<WasmAsset>()
        releases.forEach { element ->
            val release = element as? JsonObject ?: return@forEach
            if (release.flag("draft")) return@forEach
            val prerelease = release.flag("prerelease")
            val assets = release["assets"] as? JsonArray ?: return@forEach
            assets.forEach { item ->
                val asset = item as? JsonObject ?: return@forEach
                val name = (asset["name"] as? JsonPrimitive)?.content ?: return@forEach
                val url = (asset["browser_download_url"] as? JsonPrimitive)?.content ?: return@forEach
                val parsed = splitAssetName(name) ?: return@forEach
                val version = parsed.second
                if (splitVersion(version) == null) return@forEach
                if (prerelease || isPrereleaseVersion(version)) return@forEach
                if (!isHttpsUrl(url)) return@forEach
                found += WasmAsset(parsed.first, version, name, url)
            }
        }
        return found
    }

    /** 每个 provider 取版本最高的一个包（按 [isNewer] 的语义化比较）。 */
    fun latestPerProvider(assets: List<WasmAsset>): LinkedHashMap<String, WasmAsset> {
        val result = LinkedHashMap<String, WasmAsset>()
        assets.forEach { asset ->
            val current = result[asset.providerId]
            if (current == null || isNewer(current.version, asset.version)) {
                result[asset.providerId] = asset
            }
        }
        return result
    }

    /**
     * `agent2api-wasm-<providerId>-<version>-wasm32-unknown-unknown.zip` 拆成 (providerId, version)。
     *
     * providerId 允许带连字符（`modelscope-intl`），所以从尾部按「版本号」锚点切分，而不是按第一个 `-`。
     */
    fun splitAssetName(name: String): Pair<String, String>? {
        val match = ASSET.matchEntire(name) ?: return null
        return match.groupValues[1] to match.groupValues[2]
    }

    /**
     * 判断 `candidate` 是否比 `current` 新（semver：核心三段先比，再比预发布段，
     * 同核心号时正式版大于预发布版）。
     */
    fun isNewer(current: String, candidate: String): Boolean {
        if (current == candidate) return false
        val compared = compareVersions(current, candidate)
        if (compared != null) return compared < 0
        // 无法解析的版本退回旧口径：数字段逐段比较，非数字段按字符串比较。
        val left = current.split('.').filter { it.isNotBlank() }
        val right = candidate.split('.').filter { it.isNotBlank() }
        left.zip(right).forEach { (a, b) ->
            val x = a.toIntOrNull()
            val y = b.toIntOrNull()
            val order = if (x != null && y != null) x.compareTo(y) else a.compareTo(b)
            if (order != 0) return order < 0
        }
        return left.size < right.size
    }

    /** 版本号是不是预发布（`1.2.0-rc.1`）：与上游 `is_prerelease_version` 同口径。 */
    fun isPrereleaseVersion(version: String): Boolean = splitVersion(version)?.second != null

    /**
     * 官方发布仓库的下载地址校验：https + `github.com` 主机 + 发布仓库下载路径。
     * 与上游 `validate_release_urls` 同目的——安装包只能从官方受控地址取。
     */
    fun isTrustedDownloadUrl(url: String): Boolean {
        if (!isHttpsUrl(url)) return false
        val rest = url.removePrefix("https://")
        val host = rest.substringBefore('/').substringBefore(':').lowercase()
        val path = rest.substringAfter('/', "")
        return host in TRUSTED_DOWNLOAD_HOSTS && path.startsWith(REPO_DOWNLOAD_PATH)
    }

    private fun isHttpsUrl(url: String): Boolean =
        url.startsWith("https://") && url.length <= 2048

    private fun JsonObject.flag(key: String): Boolean =
        (this[key] as? JsonPrimitive)?.booleanOrNull == true

    /**
     * 拆版本号：`(三段数字, 预发布段)`。只要求 `d+.d+.d+` 前缀（与上游
     * `split_version` 同口径：剥 `v` 前缀、构建元数据 `+` 之后截掉、
     * 只有 `-` 且非空才算预发布段），解析失败返回 null。
     */
    private fun splitVersion(text: String): Pair<List<Long>, String?>? {
        val trimmed = text.trim()
        val body = if (trimmed.startsWith("v") || trimmed.startsWith("V")) trimmed.substring(1) else trimmed
        var rest = body
        val parts = ArrayList<Long>(3)
        repeat(3) { index ->
            val end = rest.indexOfFirst { it !in '0'..'9' }.let { if (it < 0) rest.length else it }
            if (end == 0) return null
            parts += rest.substring(0, end).toLongOrNull() ?: return null
            rest = rest.substring(end)
            if (index < 2) {
                if (!rest.startsWith(".")) return null
                rest = rest.substring(1)
            }
        }
        val head = rest.substringBefore('+')
        val prerelease = if (head.startsWith("-")) head.substring(1).takeIf { it.isNotEmpty() } else null
        return parts to prerelease
    }

    /** 语义化比较：a>b 返回正数，a<b 返回负数，相等 0；解析失败返回 null。 */
    private fun compareVersions(a: String, b: String): Int? {
        val left = splitVersion(a) ?: return null
        val right = splitVersion(b) ?: return null
        for (index in 0..2) {
            val order = left.first[index].compareTo(right.first[index])
            if (order != 0) return order
        }
        return comparePrerelease(left.second, right.second)
    }

    /** semver 第 11 条：数字标识符按数值、数字小于非数字、其余按 ASCII、前缀相同则标识符少的更小。 */
    private fun comparePrerelease(left: String?, right: String?): Int {
        if (left == null && right == null) return 0
        if (left == null) return 1
        if (right == null) return -1
        val a = left.split('.')
        val b = right.split('.')
        for (index in 0 until minOf(a.size, b.size)) {
            val x = a[index].toLongOrNull()
            val y = b[index].toLongOrNull()
            val order = when {
                x != null && y != null -> x.compareTo(y)
                x != null -> -1
                y != null -> 1
                else -> compareAscii(a[index], b[index])
            }
            if (order != 0) return order
        }
        return a.size.compareTo(b.size)
    }

    private fun compareAscii(a: String, b: String): Int {
        for (index in 0 until minOf(a.length, b.length)) {
            val order = a[index].code.compareTo(b[index].code)
            if (order != 0) return order
        }
        return a.length.compareTo(b.length)
    }

    private val ASSET =
        Regex("^agent2api-wasm-(.+)-([0-9][0-9A-Za-z.\\-]*)-wasm32-unknown-unknown\\.zip$")
}
