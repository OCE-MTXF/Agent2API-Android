package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.net.IDN
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean

// 纯 Kotlin 移植: upstream desktop-tauri server/src/server/core 下的代理选择/出口规则。
// 覆盖面与出处(逐条映射见 android/.scratch/team/reports/proxy-pool-pure.md):
//   - proxy_pool.rs            -> ProxyPool (增删改查/启停/测试记录/EasyClash reconcile/解析引用)
//   - proxy_pool/import.rs     -> ProxyPool.createBatch (批量导入去重)
//   - proxy_pool/usage.rs      -> ProxyPoolUsage (引用扫描)
//   - proxies.rs 解析助手      -> normalizeHost/validPort/cleanString/jsTruthy/jsInterpolation/resolveAccountProxy
//   - proxies/chain.rs         -> ProxyChain (选中路径校验/指纹/wire_value)
//   - proxies/chain/lease.rs   -> BridgeRegistry.FrozenEndpoint (冻结出口租约规则)
//   - egress.rs + resolved_cache.rs -> EgressCacheKeys + EgressClientCache (缓存键/LRU 容量)
// 有意省略(需要宿主能力的部分,见报告): rotate 轮询档、真实 EasyClash/系统代理探测、
// 本地 bridge 的 HTTP 隧道服务器、进程/异步运行时部分。所有文案与分支逐字保持一致。

private fun failure(message: String): Result<Nothing> = Result.failure(IllegalArgumentException(message))

private fun Result<*>.errorMessage(): String = exceptionOrNull()?.message ?: "未知错误"

private fun JsonObject.textValue(key: String): String {
    val value = this[key]
    return if (value is JsonPrimitive && value.isString) value.content else ""
}

private fun JsonObject.longValue(key: String): Long? {
    val value = this[key]
    return (value as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
}

private fun boolFlag(value: JsonElement?, expected: Boolean): Boolean {
    val primitive = value as? JsonPrimitive ?: return false
    if (primitive.isString) return false
    return primitive.booleanOrNull == expected
}

// proxies.rs clean_string: 只认字符串, trim 后按 Unicode 码点截断到 max。
private fun cleanString(value: JsonElement?, max: Int): String {
    if (value !is JsonPrimitive || !value.isString) return ""
    val text = value.content.trim()
    if (text.isEmpty() || max <= 0) return ""
    var count = 0
    var index = 0
    while (index < text.length && count < max) {
        val codePoint = text.codePointAt(index)
        index += Character.charCount(codePoint)
        count += 1
    }
    return text.substring(0, index)
}

// proxies.rs valid_port: 数字或数字文本, 必须是 1..=65535 的整数, 否则 None。
private fun validPort(value: JsonElement?): Int? {
    val primitive = value as? JsonPrimitive ?: return null
    val text = primitive.content
    val number = text.toDoubleOrNull() ?: return null
    if (!number.isFinite() || number % 1.0 != 0.0 || number < 1.0 || number > 65535.0) return null
    return number.toInt()
}

private fun normalizeNonDirect(value: JsonElement?): Result<Boolean> {
    if (value == null || value is JsonNull) return Result.success(false)
    if (value is JsonPrimitive && !value.isString) {
        value.booleanOrNull?.let { return Result.success(it) }
    }
    return failure("非直连代理选项必须是布尔值")
}

private fun normalizeCredential(value: JsonElement?): Result<String> {
    if (value == null || value is JsonNull) return Result.success("")
    if (value is JsonPrimitive && value.isString) {
        val text = value.content
        if (text.codePointCount(0, text.length) > 200) {
            return failure("代理账号和密码不能超过 200 个字符")
        }
        return Result.success(text)
    }
    return failure("代理账号和密码必须是文本")
}

// proxies.rs js_truthy: 与 JS truthy 对齐。
private fun jsTruthy(value: JsonElement?): Boolean {
    if (value == null || value is JsonNull) return false
    if (value is JsonPrimitive) {
        if (value.isString) return value.content.isNotEmpty()
        val boolean = value.booleanOrNull
        if (boolean != null) return boolean
        return value.content.toDoubleOrNull()?.let { it != 0.0 } ?: false
    }
    return true
}

// proxies.rs js_interpolation: 复刻 JS 模板串里的隐式字符串化。
private fun jsInterpolation(value: JsonElement?): String = when (value) {
    null -> "undefined"
    is JsonNull -> "null"
    is JsonPrimitive -> value.content
    is JsonObject -> "[object Object]"
    is JsonArray -> value.joinToString(",") { item ->
        when (item) {
            is JsonNull -> ""
            is JsonPrimitive -> item.content
            else -> item.toString()
        }
    }
}

internal fun normalizeHost(host: String): Result<String> {
    val trimmed = host.trim()
    if (trimmed.isEmpty()) return failure("缺少代理主机地址")
    val bare = if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
        trimmed.substring(1, trimmed.length - 1)
    } else {
        trimmed
    }
    parseIpLiteral(bare)?.let { return Result.success(it) }
    if (trimmed.toByteArray(StandardCharsets.UTF_8).size > 255 ||
        trimmed.any { it.isWhitespace() || it.isISOControl() || it in HOST_FORBIDDEN_CHARS }
    ) {
        return failure("代理主机只能填写域名或 IP 地址，不能包含协议、端口或路径")
    }
    val ascii = try {
        IDN.toASCII(trimmed)
    } catch (error: Exception) {
        return failure("代理主机地址无效")
    }
    if (!isValidAsciiDomain(ascii)) return failure("代理主机地址无效")
    return Result.success(ascii.lowercase(Locale.ROOT))
}

private val HOST_FORBIDDEN_CHARS = charArrayOf(':', '/', '@', '?', '#', '\\', '[', ']', '%')

private fun isValidAsciiDomain(host: String): Boolean {
    if (host.isEmpty() || host.length > 253) return false
    val body = if (host.endsWith(".")) host.dropLast(1) else host
    if (body.isEmpty()) return false
    return body.split('.').all { label ->
        label.length in 1..63 &&
            label.all { it.isLetterOrDigit() || it == '-' || it == '_' } &&
            !label.startsWith("-") && !label.endsWith("-")
    }
}

private fun parseIpLiteral(raw: String): String? = parseIpv4(raw) ?: parseIpv6(raw)

private fun parseIpv4(raw: String): String? {
    val parts = raw.split('.')
    if (parts.size != 4) return null
    val bytes = IntArray(4)
    for ((index, part) in parts.withIndex()) {
        if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
        if (part.length > 1 && part[0] == '0') return null
        val value = part.toInt()
        if (value > 255) return null
        bytes[index] = value
    }
    return bytes.joinToString(".")
}

private fun parseIpv6(raw: String): String? {
    if (!raw.contains(':')) return null
    var text = raw
    if (text.contains('.')) {
        val index = text.lastIndexOf(':')
        if (index < 0) return null
        val v4 = parseIpv4(text.substring(index + 1)) ?: return null
        val octets = v4.split('.').map { it.toInt() }
        val high = (octets[0] shl 8) or octets[1]
        val low = (octets[2] shl 8) or octets[3]
        text = text.substring(0, index + 1) + Integer.toHexString(high) + ":" + Integer.toHexString(low)
    }
    val groups: List<String>
    val doubleColon = text.indexOf("::")
    if (doubleColon >= 0) {
        if (text.indexOf("::", doubleColon + 2) >= 0) return null
        val leftText = text.substring(0, doubleColon)
        val rightText = text.substring(doubleColon + 2)
        val left = if (leftText.isEmpty()) emptyList() else leftText.split(':')
        val right = if (rightText.isEmpty()) emptyList() else rightText.split(':')
        if (left.any { it.isEmpty() } || right.any { it.isEmpty() }) return null
        val missing = 8 - left.size - right.size
        if (missing < 1) return null
        groups = left + List(missing) { "0" } + right
    } else {
        groups = text.split(':')
        if (groups.size != 8) return null
    }
    if (groups.size != 8) return null
    val values = IntArray(8)
    for ((index, group) in groups.withIndex()) {
        if (group.isEmpty() || group.length > 4) return null
        if (group.any { !(it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F') }) return null
        values[index] = group.toInt(16)
    }
    // Rust Ipv6Addr 的 Display 对 IPv4-mapped 地址输出为 ::ffff:a.b.c.d。
    if (values[0] == 0 && values[1] == 0 && values[2] == 0 && values[3] == 0 && values[4] == 0 && values[5] == 0xffff) {
        val high = values[6]
        val low = values[7]
        return "::ffff:${high shr 8}.${high and 0xff}.${low shr 8}.${low and 0xff}"
    }
    val hex = values.map { Integer.toHexString(it) }
    var bestStart = -1
    var bestLength = 0
    var index = 0
    while (index < 8) {
        if (values[index] == 0) {
            var end = index
            while (end < 8 && values[end] == 0) end += 1
            if (end - index > bestLength) {
                bestLength = end - index
                bestStart = index
            }
            index = end
        } else {
            index += 1
        }
    }
    if (bestLength < 2) return hex.joinToString(":")
    val head = hex.subList(0, bestStart).joinToString(":")
    val tail = hex.subList(bestStart + bestLength, 8).joinToString(":")
    return when {
        head.isEmpty() && tail.isEmpty() -> "::"
        head.isEmpty() -> "::$tail"
        tail.isEmpty() -> "$head::"
        else -> "$head::$tail"
    }
}

data class ResolvedProxy(
    val source: String,
    val protocol: String,
    val host: String,
    val port: Int?,
    val username: String,
    val password: String,
    val label: String,
    val nonDirect: Boolean,
) {
    // proxies.rs ResolvedProxy::port_json: 缺失端口输出 null。
    fun portJson(): JsonElement = port?.let { JsonPrimitive(it) } ?: JsonNull

    fun toJson(): JsonObject = buildJsonObject {
        put("source", source)
        put("protocol", protocol)
        put("host", host)
        put("port", portJson())
        put("username", username)
        put("password", password)
        put("label", label)
        put("nonDirect", nonDirect)
    }
}

sealed interface ProxyResolution {
    data class Resolved(val proxy: ResolvedProxy) : ProxyResolution
    data class Failed(val reason: String) : ProxyResolution
}

data class ProxyTestOutcome(
    val success: Boolean,
    val ip: String,
    val durationMs: Long,
    val error: String? = null,
)

data class ClashListener(
    val uid: String,
    val name: String,
    val proxy: String = "",
    val port: Int,
    val profileUid: String? = null,
    val enabled: Boolean = true,
)

data class ClashSnapshot(
    val available: Boolean = false,
    val dir: String? = null,
    val mixedPort: Int? = null,
    val socksPort: Int? = null,
    val httpPort: Int? = null,
    val listeners: List<ClashListener> = emptyList(),
    val currentProfileUid: String? = null,
    val error: String? = null,
) {
    // clash.rs ClashSnapshot::contains_listener: 不可用快照一律 false。
    fun containsListener(uid: String): Boolean {
        if (!available) return false
        if (uid == ProxyPool.CLASH_MIXED_UID) return mixedPort != null && mixedPort > 0
        return listeners.any { it.uid == uid }
    }

    companion object {
        val UNAVAILABLE: ClashSnapshot = ClashSnapshot()
    }
}

object ProxyPool {
    const val CLASH_MIXED_UID = "__mixed__"
    const val CLASH_MIXED_NAME = "EasyClash 混合端口"
    const val CLASH_UNAVAILABLE = "未找到 EasyClash 配置"
    const val RETIRED_HINT = "代理订阅与内置代理内核功能已下线，请在「网络代理」页添加 HTTP / SOCKS5 地址或同步 EasyClash，并重新选择代理"
    const val CLASH_READONLY_HINT = "该代理来自 EasyClash 同步，请到 EasyClash 中修改名称或端口；本页可启停和测试"
    const val CLASH_SYNCING_REMOVE_HINT = "该代理正在与 EasyClash 同步，不能删除（请到 EasyClash 里删；也可在本页关闭启用）"
    const val MAX_NAME_LENGTH = 60
    const val MAX_LABEL_LENGTH = 100
    const val MAX_PROTOCOL_LENGTH = 10
    const val MAX_BATCH = 500

    fun isClash(item: JsonObject): Boolean = item.textValue("source") == "clash"

    fun isManual(item: JsonObject): Boolean = item.textValue("source") in setOf("", "manual", "custom")

    fun isSupported(item: JsonObject): Boolean = isManual(item) || isClash(item)

    fun isEnabled(item: JsonObject): Boolean =
        isSupported(item) && !boolFlag(item["enabled"], false) && !boolFlag(item["localDisabled"], true)

    fun listenerUid(item: JsonObject): String = item.textValue("listenerUid")

    fun displayName(item: JsonObject, id: String): String {
        val name = item.textValue("name")
        return if (name.isEmpty()) id else name
    }

    private fun rawItems(items: List<JsonObject>): List<JsonObject> = items.filter { isSupported(it) }

    // proxy_pool.rs supported_index: 只允许改动受支持的条目（EasyClash 同步条目也可改启用/删除/记录测速）。
    private fun supportedIndex(items: List<JsonObject>, id: String): Result<Int> {
        val index = items.indexOfFirst { it.textValue("id") == id }
        if (index < 0) return failure("代理「$id」不存在")
        if (!isSupported(items[index])) return failure(RETIRED_HINT)
        return Result.success(index)
    }

    // proxy_pool.rs writable_index: 在受支持的基础上，EasyClash 同步条目只读。
    private fun writableIndex(items: List<JsonObject>, id: String): Result<Int> {
        val index = supportedIndex(items, id).getOrElse { return Result.failure(it) }
        if (isClash(items[index])) return failure(CLASH_READONLY_HINT)
        return Result.success(index)
    }

    private fun findRawIndex(items: List<JsonObject>, id: String): Int =
        items.indexOfFirst { it.textValue("id") == id }

    // proxy_pool.rs normalize_item。
    fun normalizeItem(
        input: JsonObject,
        existing: JsonObject?,
        nowMs: Long,
        newId: (Long) -> String,
    ): Result<JsonObject> {
        if (isClash(input)) return failure("EasyClash 出口由「同步 EasyClash」自动导入，不能手工新建")
        if (!isManual(input)) return failure(RETIRED_HINT)
        val name = cleanString(input["name"], MAX_NAME_LENGTH)
        if (name.isEmpty()) return failure("请填写代理名称")
        var protocol = cleanString(input["protocol"], MAX_PROTOCOL_LENGTH).lowercase(Locale.ROOT)
        if (protocol.isEmpty()) protocol = "http"
        if (protocol != "http" && protocol != "socks5") {
            return failure("代理协议只支持 http 或 socks5")
        }
        val host = normalizeHost(input.textValue("host")).getOrElse { return Result.failure(it) }
        val nonDirect = normalizeNonDirect(input["nonDirect"] ?: existing?.get("nonDirect"))
            .getOrElse { return Result.failure(it) }
        val port = validPort(input["port"]) ?: return failure("代理端口必须是 1-65535 的整数")
        val username = normalizeCredential(input["username"]).getOrElse { return Result.failure(it) }
        val password = normalizeCredential(input["password"]).getOrElse { return Result.failure(it) }
        val existingId = existing?.textValue("id").orEmpty()
        val id = if (existingId.isNotEmpty()) existingId else newId(nowMs)
        val createdAt = existing?.let { it.longValue("createdAt") } ?: nowMs
        val enabled = !boolFlag(input["enabled"], false)
        return Result.success(buildJsonObject {
            put("id", id)
            put("name", name)
            put("source", "manual")
            put("enabled", enabled)
            put("protocol", protocol)
            put("host", host)
            put("port", port)
            put("username", username)
            put("password", password)
            put("nonDirect", nonDirect)
            put("createdAt", createdAt)
            put("updatedAt", nowMs)
            put("lastTest", existing?.get("lastTest") ?: JsonNull)
        })
    }

    fun create(items: List<JsonObject>, input: JsonObject, nowMs: Long, newId: (Long) -> String): Result<List<JsonObject>> {
        val item = normalizeItem(input, null, nowMs, newId).getOrElse { return Result.failure(it) }
        return Result.success(listOf(item) + items)
    }

    fun update(items: List<JsonObject>, input: JsonObject, nowMs: Long, newId: (Long) -> String): Result<List<JsonObject>> {
        val id = cleanString(input["id"], MAX_LABEL_LENGTH)
        if (id.isEmpty()) return failure("缺少代理 id")
        val index = writableIndex(items, id).getOrElse { return Result.failure(it) }
        val item = normalizeItem(input, items[index], nowMs, newId).getOrElse { return Result.failure(it) }
        val next = items.toMutableList()
        next[index] = item
        return Result.success(next)
    }

    data class EnabledChange(val name: String, val enabled: Boolean, val items: List<JsonObject>)

    fun setEnabled(items: List<JsonObject>, id: String, enabled: Boolean, nowMs: Long): Result<EnabledChange> {
        val index = supportedIndex(items, id).getOrElse { return Result.failure(it) }
        val item = items[index]
        val name = displayName(item, id)
        // set_enabled: 只有显式 enabled=false 才算 EasyClash 源停用；缺失 enabled 允许本地启用。
        if (isClash(item) && enabled && boolFlag(item["enabled"], false)) {
            return failure("这条在 EasyClash 里是停用的，请到 EasyClash 里打开它")
        }
        val updated = buildJsonObject {
            if (isClash(item)) {
                item.forEach { (key, value) -> if (key != "localDisabled") put(key, value) }
                if (!enabled) put("localDisabled", true)
            } else {
                item.forEach { (key, value) -> put(key, value) }
                put("enabled", enabled)
            }
            put("updatedAt", nowMs)
        }
        val next = items.toMutableList()
        next[index] = updated
        return Result.success(EnabledChange(name, enabled, next))
    }

    data class RemovedProxy(val name: String, val items: List<JsonObject>)

    fun isDeletableWith(item: JsonObject, snapshot: ClashSnapshot): Boolean =
        !isClash(item) || !snapshot.containsListener(listenerUid(item))

    fun remove(items: List<JsonObject>, id: String, snapshot: ClashSnapshot): Result<RemovedProxy> {
        val index = supportedIndex(items, id).getOrElse { return Result.failure(it) }
        val item = items[index]
        if (isClash(item) && !isDeletableWith(item, snapshot)) {
            return failure(CLASH_SYNCING_REMOVE_HINT)
        }
        val name = displayName(item, id)
        val next = items.toMutableList()
        next.removeAt(index)
        return Result.success(RemovedProxy(name, next))
    }

    fun describeItem(item: JsonObject, snapshot: ClashSnapshot): JsonObject {
        val id = item.textValue("id")
        val resolution = resolveItem(item, emptyList(), snapshot)
        val proxy = (resolution as? ProxyResolution.Resolved)?.proxy
        val resolved = proxy?.let {
            buildJsonObject {
                put("protocol", it.protocol)
                put("host", it.host)
                put("port", it.portJson())
                put("label", it.label)
            }
        } ?: JsonNull
        val resolveError = when (resolution) {
            is ProxyResolution.Failed -> resolution.reason
            is ProxyResolution.Resolved -> null
            null -> "配置不完整"
        }
        return buildJsonObject {
            put("id", id)
            put("name", item.textValue("name"))
            put("source", if (isClash(item)) "clash" else "manual")
            put("enabled", isEnabled(item))
            put("sourceEnabled", !boolFlag(item["enabled"], false))
            put("localDisabled", boolFlag(item["localDisabled"], true))
            put("deletable", isDeletableWith(item, snapshot))
            put("listenerUid", listenerUid(item))
            put("protocol", item.textValue("protocol"))
            put("host", item.textValue("host"))
            put("port", item["port"] ?: JsonNull)
            put("username", item.textValue("username"))
            put("password", item.textValue("password"))
            put("nonDirect", boolFlag(item["nonDirect"], true))
            put("createdAt", item["createdAt"] ?: JsonPrimitive(0))
            put("updatedAt", item["updatedAt"] ?: JsonPrimitive(0))
            put("lastTest", item["lastTest"] ?: JsonNull)
            put("resolved", resolved)
            put("resolveError", resolveError?.let { JsonPrimitive(it) } ?: JsonNull)
        }
    }

    fun list(items: List<JsonObject>, snapshot: ClashSnapshot): List<JsonObject> =
        rawItems(items).map { describeItem(it, snapshot) }

    fun recordTest(items: List<JsonObject>, id: String, outcome: ProxyTestOutcome, nowMs: Long): Result<List<JsonObject>> {
        val index = supportedIndex(items, id).getOrElse { return Result.failure(it) }
        val lastTest = buildJsonObject {
            put("success", outcome.success)
            put("ip", outcome.ip)
            put("durationMs", outcome.durationMs)
            put("at", nowMs)
            put("error", outcome.error?.let { JsonPrimitive(it) } ?: JsonNull)
        }
        val updated = buildJsonObject {
            items[index].forEach { (key, value) -> put(key, value) }
            put("lastTest", lastTest)
        }
        val next = items.toMutableList()
        next[index] = updated
        return Result.success(next)
    }

    // proxy_pool.rs resolve_reference: 不存在/已下线/已禁用的原因逐字保留。
    fun resolveReference(
        items: List<JsonObject>,
        proxyId: String,
        snapshot: ClashSnapshot,
        resync: (() -> List<JsonObject>)? = null,
    ): ProxyResolution {
        val index = findRawIndex(items, proxyId)
        if (index < 0) return ProxyResolution.Failed("代理「$proxyId」不存在或已被删除")
        val item = items[index]
        if (!isSupported(item)) return ProxyResolution.Failed(RETIRED_HINT)
        if (!isEnabled(item)) {
            return ProxyResolution.Failed("代理「${displayName(item, proxyId)}」已禁用（在「网络代理」页启用它）")
        }
        val first = resolveEntry(item, proxyId, items, snapshot, null)
        if (first is ProxyResolution.Failed && isClash(item) && resync != null) {
            val refreshedItems = resync()
            if (refreshedItems == items) return first
            val refreshedIndex = findRawIndex(refreshedItems, proxyId)
            if (refreshedIndex >= 0) {
                val refreshed = refreshedItems[refreshedIndex]
                if (!isEnabled(refreshed)) {
                    return ProxyResolution.Failed("代理「${displayName(refreshed, proxyId)}」已禁用（在「网络代理」页启用它）")
                }
                return resolveEntry(refreshed, proxyId, refreshedItems, snapshot, null)
            }
        }
        return first
    }

    private fun resolveEntry(
        item: JsonObject,
        id: String,
        items: List<JsonObject>,
        snapshot: ClashSnapshot,
        resync: (() -> List<JsonObject>)?,
    ): ProxyResolution {
        val name = displayName(item, id)
        return when (val resolution = resolveItem(item, items, snapshot)) {
            is ProxyResolution.Resolved -> ProxyResolution.Resolved(resolution.proxy.copy(label = name))
            is ProxyResolution.Failed -> ProxyResolution.Failed("代理「$name」不可用: ${resolution.reason}")
            null -> ProxyResolution.Failed("代理「$name」配置不完整")
        }
    }

    private fun resolveItem(item: JsonObject, items: List<JsonObject>, snapshot: ClashSnapshot): ProxyResolution? {
        if (isClash(item)) {
            val config = buildJsonObject {
                put("source", "clash")
                put("listenerUid", listenerUid(item))
            }
            return resolveAccountProxy(config, items, snapshot, null)
        }
        if (!isManual(item)) return ProxyResolution.Failed(RETIRED_HINT)
        val config = buildJsonObject {
            put("source", "custom")
            put("protocol", item["protocol"] ?: JsonNull)
            put("host", item["host"] ?: JsonNull)
            put("port", item["port"] ?: JsonNull)
            put("username", item["username"] ?: JsonNull)
            put("password", item["password"] ?: JsonNull)
            put("nonDirect", item["nonDirect"] ?: JsonPrimitive(false))
        }
        return resolveAccountProxy(config, items, snapshot, null)
    }

    data class ImportedRef(val index: Int, val id: String)
    data class ImportError(val index: Int, val error: String)

    data class BatchImportResult(
        val added: List<ImportedRef>,
        val duplicates: List<Int>,
        val errors: List<ImportError>,
        val items: List<JsonObject>,
    )

    private fun JsonObject.nonDirectFlag(): Boolean =
        (this["nonDirect"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: false

    private fun sameConnection(left: JsonObject, right: JsonObject): Boolean {
        for (key in listOf("protocol", "port", "username", "password")) {
            if (left[key] != right[key]) return false
        }
        val leftHost = normalizeHost(left.textValue("host")).getOrNull()
        val rightHost = normalizeHost(right.textValue("host")).getOrNull()
        // import.rs same_connection: 直连/非直连是连接身份的一部分, 不能互相去重。
        return leftHost == rightHost && left.nonDirectFlag() == right.nonDirectFlag()
    }

    // proxy_pool/import.rs create: 逐条 normalize, 命中重复连接与失败项都不入库。
    fun createBatch(items: List<JsonObject>, input: JsonObject, nowMs: Long, newId: (Long) -> String): Result<BatchImportResult> {
        val entries = input["items"] as? JsonArray
        if (entries == null) return failure("批量代理必须是数组")
        if (entries.isEmpty() || entries.size > MAX_BATCH) {
            return failure("每次批量添加需要 1-500 条代理")
        }
        val added = mutableListOf<ImportedRef>()
        val duplicates = mutableListOf<Int>()
        val errors = mutableListOf<ImportError>()
        val pending = mutableListOf<JsonObject>()
        for ((index, element) in entries.withIndex()) {
            val entry = element as? JsonObject
            val normalized = entry?.let { normalizeItem(it, null, nowMs, newId) }
            val item = normalized?.getOrNull()
            if (item == null) {
                errors.add(
                    ImportError(
                        index,
                        if (entry == null) "代理条目必须是对象" else normalized!!.errorMessage(),
                    )
                )
                continue
            }
            val isDuplicate = items.asSequence().plus(pending)
                .any { existing -> isManual(existing) && sameConnection(existing, item) }
            if (isDuplicate) {
                duplicates.add(index)
                continue
            }
            added.add(ImportedRef(index, item.textValue("id")))
            pending.add(item)
        }
        val next = pending + items
        return Result.success(BatchImportResult(added, duplicates, errors, next))
    }

    data class ReconcileResult(val changes: Int, val items: List<JsonObject>)

    private data class ClashSyncTarget(
        val uid: String,
        val name: String,
        val port: Int?,
        val enabled: Boolean,
        val isMixed: Boolean,
    )

    private fun syncTargets(snapshot: ClashSnapshot): List<ClashSyncTarget> {
        val targets = mutableListOf<ClashSyncTarget>()
        snapshot.mixedPort?.takeIf { it > 0 }?.let { port ->
            targets.add(ClashSyncTarget(CLASH_MIXED_UID, CLASH_MIXED_NAME, port, true, true))
        }
        snapshot.listeners.forEach { listener ->
            targets.add(ClashSyncTarget(listener.uid, listener.name, listener.port, listener.enabled, false))
        }
        return targets
    }

    // proxy_pool.rs reconcile_clash_items: 纯函数, 同 uid 改名/改口原地更新,
    // 端口换主则迁移旧条目并保留 uid, 混合端口不参与迁移。
    fun reconcileClashItems(items: List<JsonObject>, snapshot: ClashSnapshot, nowMs: Long, newId: (Long) -> String): ReconcileResult {
        val targets = syncTargets(snapshot)
        val matchedItems = mutableSetOf<Int>()
        val matchedTargets = mutableSetOf<Int>()
        var changes = 0
        val next = items.toMutableList()
        for ((targetIndex, target) in targets.withIndex()) {
            val itemIndex = next.indices.firstOrNull { index ->
                index !in matchedItems && isClash(next[index]) && listenerUid(next[index]) == target.uid
            }
            if (itemIndex == null) continue
            matchedItems.add(itemIndex)
            matchedTargets.add(targetIndex)
            val item = next[itemIndex]
            val currentEnabled = !boolFlag(item["enabled"], false)
            val currentPort = validPort(item["port"])
            if (item.textValue("name") != target.name || currentEnabled != target.enabled || currentPort != target.port) {
                val updated = buildJsonObject {
                    item.forEach { (key, value) -> if (!(key == "port" && target.port == null)) put(key, value) }
                    put("name", target.name)
                    put("enabled", target.enabled)
                    target.port?.let { put("port", it) }
                    put("updatedAt", nowMs)
                }
                next[itemIndex] = updated
                changes += 1
            }
        }
        for ((targetIndex, target) in targets.withIndex()) {
            if (targetIndex in matchedTargets) continue
            if (target.isMixed || target.port == null) continue
            val itemIndex = next.indices.firstOrNull { index ->
                index !in matchedItems && isClash(next[index]) &&
                    listenerUid(next[index]) != CLASH_MIXED_UID && validPort(next[index]["port"]) == target.port
            }
            if (itemIndex == null) continue
            matchedItems.add(itemIndex)
            matchedTargets.add(targetIndex)
            val item = next[itemIndex]
            val migrated = buildJsonObject {
                item.forEach { (key, value) -> put(key, value) }
                put("listenerUid", target.uid)
                put("name", target.name)
                put("port", target.port)
                put("enabled", target.enabled)
                put("updatedAt", nowMs)
                put("lastTest", JsonNull)
            }
            next[itemIndex] = migrated
            changes += 1
        }
        val kept = next.filterIndexed { index, item -> !isClash(item) || index in matchedItems }.toMutableList()
        changes += next.size - kept.size
        for (target in targets.withIndex()) {
            if (target.index in matchedTargets) continue
            val entry = buildJsonObject {
                put("id", newId(nowMs))
                put("name", target.value.name)
                put("source", "clash")
                put("listenerUid", target.value.uid)
                put("enabled", target.value.enabled)
                put("createdAt", nowMs)
                put("updatedAt", nowMs)
                put("lastTest", JsonNull)
                target.value.port?.let { put("port", it) }
            }
            kept.add(0, entry)
            changes += 1
        }
        return ReconcileResult(changes, kept)
    }

    // proxies.rs resolve_account_proxy(config): config 缺失/null -> null, 非对象 -> 失败文案。
    fun resolveAccountProxy(
        config: JsonElement?,
        items: List<JsonObject>,
        snapshot: ClashSnapshot,
        resync: (() -> List<JsonObject>)? = null,
    ): ProxyResolution? {
        if (config == null || config is JsonNull) return null
        val objectConfig = config as? JsonObject
            ?: return ProxyResolution.Failed("不支持的代理来源: undefined")
        val source = objectConfig["source"]?.let { jsInterpolation(it) } ?: "undefined"
        return when (source) {
            "direct", "system" -> null
            "rotate" -> ProxyResolution.Failed("代理轮询档未移植（Android 纯规则层不读取轮换配置）")
            "pool" -> {
                val proxyId = objectConfig.textValue("proxyId")
                if (proxyId.isEmpty()) {
                    ProxyResolution.Failed("代理引用缺少条目 id")
                } else {
                    resolveReference(items, proxyId, snapshot, resync)
                }
            }
            "custom" -> resolveCustom(objectConfig)
            "clash" -> resolveClash(objectConfig, snapshot)
            "subscription" -> ProxyResolution.Failed(RETIRED_HINT)
            else -> ProxyResolution.Failed("不支持的代理来源: $source")
        }
    }

    private fun resolveCustom(config: JsonObject): ProxyResolution {
        val protocol = if (config.textValue("protocol") == "socks5") "socks5" else "http"
        val host = config.textValue("host")
        val port = validPort(config["port"])
        val label = if (jsTruthy(config["label"])) {
            jsInterpolation(config["label"])
        } else {
            "${jsInterpolation(config["protocol"])}://${jsInterpolation(config["host"])}:${jsInterpolation(config["port"])}"
        }
        val nonDirect = normalizeNonDirect(config["nonDirect"])
        if (nonDirect.isFailure) return ProxyResolution.Failed(nonDirect.errorMessage())
        return ProxyResolution.Resolved(
            ResolvedProxy(
                source = "custom",
                protocol = protocol,
                host = host,
                port = port,
                username = config.textValue("username"),
                password = config.textValue("password"),
                label = label,
                nonDirect = nonDirect.getOrThrow(),
            )
        )
    }

    private fun resolveClash(config: JsonObject, snapshot: ClashSnapshot): ProxyResolution {
        if (!snapshot.available) {
            val detail = snapshot.error?.let { "（$it）" } ?: ""
            return ProxyResolution.Failed("EasyClash 配置不可用$detail")
        }
        val listenerUid = config.textValue("listenerUid")
        if (listenerUid == CLASH_MIXED_UID) {
            val port = snapshot.mixedPort
                ?: return ProxyResolution.Failed("EasyClash 未启用混合端口")
            return ProxyResolution.Resolved(clashProxy(port, "EasyClash 混合端口 $port"))
        }
        val listener = snapshot.listeners.firstOrNull { it.uid == listenerUid }
            ?: return ProxyResolution.Failed("EasyClash 中找不到端口映射「$listenerUid」（可能已在 EasyClash 中删除）")
        if (!listener.enabled) {
            return ProxyResolution.Failed("EasyClash 端口映射「${listener.name}」已禁用")
        }
        return ProxyResolution.Resolved(clashProxy(listener.port, "${listener.name}（:${listener.port}）"))
    }

    private fun clashProxy(port: Int, label: String): ResolvedProxy = ResolvedProxy(
        source = "clash",
        protocol = "http",
        host = "127.0.0.1",
        port = port,
        username = "",
        password = "",
        label = label,
        nonDirect = false,
    )
}

object ProxyPoolUsage {
    data class ServiceReference(val service: String, val proxyId: String)

    // proxy_pool/usage.rs pool_reference_id: config 包一层时拆开, source 必须是 pool。
    fun poolReferenceId(proxy: JsonElement?): String? {
        val obj = proxy as? JsonObject ?: return null
        val config = (obj["config"] as? JsonObject) ?: obj
        if (config.textValue("source") != "pool") return null
        return config.textValue("proxyId").takeIf { it.isNotEmpty() }
    }

    fun serviceReferences(updateProxy: JsonElement?): List<ServiceReference> =
        listOfNotNull(updateProxy?.let { outer -> poolReferenceId(outer)?.let { ServiceReference("update", it) } })

    fun referencedPoolIds(storeReferences: Set<String>, updateProxy: JsonElement?): Set<String> =
        storeReferences + serviceReferences(updateProxy).map { it.proxyId }.toSet()
}

object ProxyChain {
    sealed interface SelectedPath
    data object Direct : SelectedPath
    data object SystemProxy : SelectedPath
    data class Single(val proxy: ResolvedProxy) : SelectedPath
    data class Chain(val target: ResolvedProxy, val upstream: ResolvedProxy) : SelectedPath

    const val MAX_BRIDGES = 128
    const val IDLE_TTL_MS = 30L * 60L * 1000L
    const val MAX_SOCKS5_CREDENTIAL_BYTES = 255
    const val BRIDGE_USERNAME = "agent2api"
    const val FROZEN_UNAVAILABLE = "冻结代理出口不可用，未切换代理或回退直连"
    const val TOO_MANY_BRIDGES = "非直连代理连接过多，请稍后重试"

    fun captureSystemProxy(): SelectedPath = SystemProxy

    // proxies/chain.rs validate: host/端口/协议逐项校验。
    fun validate(proxy: ResolvedProxy): Result<Unit> {
        normalizeHost(proxy.host).getOrElse { return Result.failure(it) }
        if (proxy.port == null || proxy.port == 0) {
            return failure("代理端口无效")
        }
        if (proxy.protocol != "http" && proxy.protocol != "socks5") {
            return failure("非直连代理只支持 HTTP 或 SOCKS5")
        }
        if (proxy.protocol == "socks5") {
            val usernameBytes = proxy.username.toByteArray(StandardCharsets.UTF_8).size
            val passwordBytes = proxy.password.toByteArray(StandardCharsets.UTF_8).size
            if (usernameBytes > MAX_SOCKS5_CREDENTIAL_BYTES || passwordBytes > MAX_SOCKS5_CREDENTIAL_BYTES) {
                return failure("SOCKS5 用户名和密码不能超过 255 字节")
            }
        }
        return Result.success(Unit)
    }

    // proxies/chain.rs capture_selected: 校验目标; 非直连时校验系统代理并拒绝同址。
    fun captureSelected(selected: ResolvedProxy?, upstream: () -> Result<ResolvedProxy>): Result<SelectedPath> {
        if (selected == null) return Result.success(Direct)
        validate(selected).getOrElse { return Result.failure(it) }
        val targetHost = normalizeHost(selected.host).getOrNull()
            ?: return failure("代理主机地址无效")
        val target = selected.copy(host = targetHost)
        if (!target.nonDirect) return Result.success(Single(target))
        val rawUpstream = upstream().getOrElse { return Result.failure(it) }
        validate(rawUpstream).getOrElse { return Result.failure(it) }
        val upstreamHost = normalizeHost(rawUpstream.host).getOrNull()
            ?: return failure("代理主机地址无效")
        val up = rawUpstream.copy(host = upstreamHost)
        if (targetHost == upstreamHost && target.port == up.port) {
            return failure("非直连代理不能与系统代理使用同一个地址和端口")
        }
        return Result.success(Chain(target, up))
    }

    // proxies/chain.rs wire_value。
    fun wireValue(proxy: ResolvedProxy): JsonObject = buildJsonObject {
        put("protocol", proxy.protocol)
        put("host", proxy.host)
        put("port", proxy.portJson())
        put("username", proxy.username)
        put("password", proxy.password)
    }

    private fun updateLengthPrefixed(digest: MessageDigest, text: String) {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        digest.update(ByteBuffer.allocate(8).putLong(bytes.size.toLong()).array())
        digest.update(bytes)
    }

    private fun updateLengthPrefixed(digest: MessageDigest, port: Int?) {
        digest.update(ByteBuffer.allocate(2).putShort((port ?: 0).toShort()).array())
    }

    // proxies/chain.rs fingerprint: 定长哈希, 凭证字段敏感。
    fun fingerprint(target: ResolvedProxy, upstream: ResolvedProxy): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (proxy in listOf(target, upstream)) {
            updateLengthPrefixed(digest, proxy.protocol)
            updateLengthPrefixed(digest, proxy.host)
            updateLengthPrefixed(digest, proxy.username)
            updateLengthPrefixed(digest, proxy.password)
            updateLengthPrefixed(digest, proxy.port)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

class BridgeRegistry(
    private val newPort: () -> Int,
    private val newSecret: () -> ByteArray = { ByteArray(32).also { SecureRandom().nextBytes(it) } },
    private val maxBridges: Int = ProxyChain.MAX_BRIDGES,
    private val idleTtlMs: Long = ProxyChain.IDLE_TTL_MS,
) {
    enum class StartupState { STARTING, READY, FAILED }

    internal class Bridge(
        val port: Int,
        val username: String,
        val password: String,
        var touchedMs: Long,
        val active: AtomicInteger = AtomicInteger(0),
        val leases: AtomicInteger = AtomicInteger(0),
        @Volatile var startup: StartupState = StartupState.STARTING,
        @Volatile var cancelled: Boolean = false,
    )

    class BridgeLease internal constructor(private val onRelease: () -> Unit) : AutoCloseable {
        private val released = AtomicBoolean(false)
        override fun close() {
            if (released.compareAndSet(false, true)) onRelease()
        }
    }

    data class BridgeSnapshot(
        val key: String,
        val port: Int,
        val username: String,
        val password: String,
        val startup: StartupState,
        val cancelled: Boolean,
        val leases: Int,
        val active: Int,
        val touchedMs: Long,
    )

    class LeasedEndpoint internal constructor(
        val key: String,
        val endpoint: ResolvedProxy,
        private val lease: BridgeLease,
    ) : AutoCloseable {
        override fun close() = lease.close()
    }

    class FrozenEndpoint internal constructor(
        val proxy: ResolvedProxy?,
        val usesSystemProxy: Boolean,
        private val bridge: Bridge?,
        private val lease: BridgeLease?,
    ) : AutoCloseable {
        // lease.rs FrozenEndpoint::check: 取消或未就绪都视为不可用。
        fun check(): Result<Unit> {
            if (bridge != null && (bridge.cancelled || bridge.startup != StartupState.READY)) {
                return failure(ProxyChain.FROZEN_UNAVAILABLE)
            }
            return Result.success(Unit)
        }

        fun isAvailable(): Boolean = check().isSuccess

        override fun close() {
            lease?.close()
        }
    }

    private val lock = Any()
    private val bridges = LinkedHashMap<String, Bridge>()

    val size: Int
        get() = synchronized(lock) { bridges.size }

    private fun acquireLocked(target: ResolvedProxy, upstream: ResolvedProxy, nowMs: Long, holdLease: Boolean): Result<Bridge> {
        val iterator = bridges.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val bridge = entry.value
            if (bridge.cancelled ||
                (bridge.leases.get() == 0 && bridge.active.get() == 0 && nowMs - bridge.touchedMs >= idleTtlMs)
            ) {
                iterator.remove()
            }
        }
        val key = ProxyChain.fingerprint(target, upstream)
        bridges[key]?.let { existing ->
            existing.touchedMs = nowMs
            if (holdLease) {
                if (existing.leases.get() == Int.MAX_VALUE) return failure("冻结代理租约数量已达上限")
                existing.leases.incrementAndGet()
            }
            return Result.success(existing)
        }
        if (bridges.size >= maxBridges) {
            var oldestKey: String? = null
            var oldestTouched = Long.MAX_VALUE
            for ((candidateKey, candidate) in bridges) {
                if (candidate.leases.get() != 0 || candidate.active.get() != 0) continue
                val currentOldest = oldestKey
                val isOlder = when {
                    candidate.touchedMs < oldestTouched -> true
                    candidate.touchedMs == oldestTouched && currentOldest != null && candidateKey < currentOldest -> true
                    else -> false
                }
                if (isOlder) {
                    oldestTouched = candidate.touchedMs
                    oldestKey = candidateKey
                }
            }
            if (oldestKey == null) return failure(ProxyChain.TOO_MANY_BRIDGES)
            bridges.remove(oldestKey)
        }
        val port = newPort()
        if (port !in 1..65535) return failure("无法读取非直连代理转发端口")
        val secret = newSecret()
        if (secret.isEmpty()) return failure("无法生成非直连代理连接凭证")
        val bridge = Bridge(
            port = port,
            username = ProxyChain.BRIDGE_USERNAME,
            password = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(secret),
            touchedMs = nowMs,
        )
        if (holdLease) bridge.leases.incrementAndGet()
        bridges[key] = bridge
        return Result.success(bridge)
    }

    private fun endpointFor(target: ResolvedProxy, bridge: Bridge): ResolvedProxy = ResolvedProxy(
        source = target.source,
        protocol = "http",
        host = "127.0.0.1",
        port = bridge.port,
        username = bridge.username,
        password = bridge.password,
        label = target.label,
        nonDirect = false,
    )

    fun endpoint(target: ResolvedProxy, upstream: ResolvedProxy, nowMs: Long): Result<ResolvedProxy> {
        if (!target.nonDirect) return Result.success(target)
        val bridge = synchronized(lock) { acquireLocked(target, upstream, nowMs, holdLease = false) }
        return bridge.map { endpointFor(target, it) }
    }

    fun lease(target: ResolvedProxy, upstream: ResolvedProxy, nowMs: Long): Result<LeasedEndpoint> {
        val bridge = synchronized(lock) { acquireLocked(target, upstream, nowMs, holdLease = true) }
            .getOrElse { return Result.failure(it) }
        val key = ProxyChain.fingerprint(target, upstream)
        val released = BridgeLease { synchronized(lock) { bridge.leases.decrementAndGet() } }
        return Result.success(LeasedEndpoint(key, endpointFor(target, bridge), released))
    }

    fun wireJson(path: ProxyChain.SelectedPath, nowMs: Long): Result<JsonElement> = when (path) {
        is ProxyChain.Direct, is ProxyChain.SystemProxy -> Result.success(JsonNull)
        is ProxyChain.Single -> Result.success(ProxyChain.wireValue(path.proxy))
        is ProxyChain.Chain -> endpoint(path.target, path.upstream, nowMs).map { ProxyChain.wireValue(it) }
    }

    // lease.rs freeze_path: Chain 档建桥并持有一个租约, 其余档只封存状态。
    fun freeze(path: ProxyChain.SelectedPath, nowMs: Long): Result<FrozenEndpoint> {
        return when (path) {
            is ProxyChain.Direct -> Result.success(FrozenEndpoint(null, false, null, null))
            is ProxyChain.SystemProxy -> Result.success(FrozenEndpoint(null, true, null, null))
            is ProxyChain.Single -> Result.success(FrozenEndpoint(path.proxy, false, null, null))
            is ProxyChain.Chain -> {
                val bridge = synchronized(lock) { acquireLocked(path.target, path.upstream, nowMs, holdLease = true) }
                    .getOrElse { return failure(ProxyChain.FROZEN_UNAVAILABLE) }
                if (bridge.cancelled) {
                    bridge.leases.decrementAndGet()
                    return failure(ProxyChain.FROZEN_UNAVAILABLE)
                }
                val release = BridgeLease { synchronized(lock) { bridge.leases.decrementAndGet() } }
                Result.success(FrozenEndpoint(endpointFor(path.target, bridge), false, bridge, release))
            }
        }
    }

    fun snapshot(key: String): BridgeSnapshot? = synchronized(lock) {
        bridges[key]?.let { bridge ->
            BridgeSnapshot(
                key = key,
                port = bridge.port,
                username = bridge.username,
                password = bridge.password,
                startup = bridge.startup,
                cancelled = bridge.cancelled,
                leases = bridge.leases.get(),
                active = bridge.active.get(),
                touchedMs = bridge.touchedMs,
            )
        }
    }

    fun markReady(key: String): Boolean = synchronized(lock) {
        bridges[key]?.also { it.startup = StartupState.READY } != null
    }

    fun markCancelled(key: String): Boolean = synchronized(lock) {
        bridges[key]?.also { it.cancelled = true } != null
    }

    fun setActive(key: String, value: Int): Boolean = synchronized(lock) {
        bridges[key]?.also { it.active.set(value) } != null
    }
}

object EgressCacheKeys {
    const val DIRECT_KEY = "__direct__"
    const val MIN_ENTRIES = 32
    const val MAX_ENTRIES = 4096
    const val CACHE_TTL_MS = 5L * 60L * 1000L
    const val ENTRY_BUDGET_BYTES = 256L * 1024L

    data class TimeoutBudget(val connectMs: Long, val readTimeoutBackstopMs: Long)

    data class SocketAddress(val host: String, val port: Int) {
        override fun toString(): String = if (host.contains(':')) "[$host]:$port" else "$host:$port"
    }

    private fun digestHex(digest: MessageDigest): String =
        digest.digest().joinToString("") { "%02x".format(it) }

    private fun updateLengthPrefixed(digest: MessageDigest, text: String) {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        digest.update(ByteBuffer.allocate(8).putLong(bytes.size.toLong()).array())
        digest.update(bytes)
    }

    // egress.rs cache_key 的前半段: 凭证进哈希, 端口缺失写 '?'。
    fun proxyKey(proxy: ResolvedProxy?): String {
        val resolved = proxy ?: return DIRECT_KEY
        val digest = MessageDigest.getInstance("SHA-256")
        // egress.rs cache_key: 用户名带 u64 大端长度前缀, 密码直接追加（与上游字节级一致）。
        val usernameBytes = resolved.username.toByteArray(StandardCharsets.UTF_8)
        digest.update(ByteBuffer.allocate(8).putLong(usernameBytes.size.toLong()).array())
        digest.update(usernameBytes)
        digest.update(resolved.password.toByteArray(StandardCharsets.UTF_8))
        return "${resolved.protocol}://${resolved.host}:${resolved.port ?: "?"}|a${digestHex(digest)}|n${resolved.nonDirect}"
    }

    fun addressesText(addresses: List<SocketAddress>): String =
        addresses.joinToString(prefix = "[", postfix = "]", separator = ", ")

    // egress.rs cache_key 全串: 直连/系统代理指纹/websocket/DNS 地址都进键。
    fun cacheKey(
        proxy: ResolvedProxy?,
        budget: TimeoutBudget,
        systemProxy: Boolean,
        systemFingerprint: String,
        websocket: Boolean,
        host: String,
        addresses: List<SocketAddress>,
    ): String {
        val transport = proxyKey(proxy)
        val fingerprint = if (proxy == null && systemProxy) systemFingerprint else ""
        return "$transport|c${budget.connectMs}|r${budget.readTimeoutBackstopMs}" +
            "|system=$systemProxy:$fingerprint|ws=$websocket|dns=$host:${addressesText(addresses)}"
    }

    // resolved_cache.rs 容量推导: 每条按 256KB 预算, 夹在 32..=4096。
    fun maxEntries(memoryBytes: Long): Int {
        val computed = memoryBytes / ENTRY_BUDGET_BYTES
        return computed.coerceIn(MIN_ENTRIES.toLong(), MAX_ENTRIES.toLong()).toInt()
    }
}

class EgressClientCache<T>(
    private val maxEntries: Int,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private class Entry<T>(val client: T, var usedMs: Long)

    private val lock = Any()
    private val entries = HashMap<String, Entry<T>>()

    init {
        require(maxEntries > 0) { "maxEntries 必须大于 0" }
    }

    val size: Int
        get() = synchronized(lock) { entries.size }

    fun contains(key: String): Boolean = synchronized(lock) { entries.containsKey(key) }

    fun usedAt(key: String): Long? = synchronized(lock) { entries[key]?.usedMs }

    private fun evictExpiredLocked(nowMs: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            if (nowMs - iterator.next().value.usedMs >= EgressCacheKeys.CACHE_TTL_MS) iterator.remove()
        }
    }

    private fun evictOldestLocked() {
        var oldestKey: String? = null
        var oldestUsed = Long.MAX_VALUE
        for ((key, entry) in entries) {
            val currentOldest = oldestKey
            val isOlder = when {
                entry.usedMs < oldestUsed -> true
                entry.usedMs == oldestUsed && currentOldest != null && key < currentOldest -> true
                else -> false
            }
            if (isOlder) {
                oldestUsed = entry.usedMs
                oldestKey = key
            }
        }
        oldestKey?.let { entries.remove(it) }
    }

    // resolved_cache.rs client: 命中续期; 未命中先构建再入库, 5 分钟（300 秒）闲置与容量双淘汰。
    fun get(key: String, create: () -> T): T {
        synchronized(lock) {
            entries[key]?.let { existing ->
                existing.usedMs = clock()
                return existing.client
            }
        }
        val client = create()
        synchronized(lock) {
            entries[key]?.let { existing ->
                existing.usedMs = clock()
                return existing.client
            }
            val nowMs = clock()
            evictExpiredLocked(nowMs)
            while (entries.size >= maxEntries) {
                evictOldestLocked()
            }
            entries[key] = Entry(client, nowMs)
            return client
        }
    }
}
