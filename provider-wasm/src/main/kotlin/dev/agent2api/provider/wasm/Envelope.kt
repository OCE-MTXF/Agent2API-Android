package dev.agent2api.provider.wasm

import com.agent2api.provider.AccountErrorSemantic
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Wasm 插件协议里的结构化错误，与上游 `provider-protocol` 的 `WireError` 字段一一对应。
 *
 * 插件通过 `{"error":{...}}` 返回它，宿主据此决定让网关回什么状态码；`code` 里的
 * `provider_http:` 前缀是插件向宿主转达上游 HTTP 语义的既定通道，必须原样保留。
 */
data class WireError(
    val message: String,
    val code: String? = null,
    val status: Int? = null,
    val upstreamCode: Long? = null,
    val resetAt: Long? = null,
    val credentialScope: String? = null,
    val accountSemantic: AccountErrorSemantic? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("message", message)
        code?.let { put("code", it) }
        status?.let { put("status", it) }
        upstreamCode?.let { put("upstreamCode", it) }
        resetAt?.let { put("resetAt", it) }
        credentialScope?.let { put("credentialScope", it) }
        accountSemantic?.let { put("accountSemantic", it.wireName) }
    }

    companion object {
        private const val PROTOCOL_ERROR_MESSAGE = "Wasm 插件返回了无效的协议消息"

        private fun protocolError(): WireError =
            WireError(PROTOCOL_ERROR_MESSAGE, code = "plugin_protocol_error")

        fun fromJson(element: JsonElement?): WireError {
            val obj = element as? JsonObject ?: return WireError("插件调用失败")
            fun text(key: String): String? = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            fun number(key: String): Long? = (obj[key] as? JsonPrimitive)
                ?.takeIf { !it.isString }?.content?.toLongOrNull()

            // 源 `wasm/errors.rs` 用 snake_case 解析；Android 既有线上字段是 camelCase，
            // 两种拼写都接受，但只接受封闭白名单里的标准名。非法语义即使没有 status 也必须
            // 成为 plugin_protocol_error，不能静默降级成普通上游错误。
            val rawSemantic = listOf("accountSemantic", "account_semantic")
                .mapNotNull { key -> obj[key]?.takeUnless { it is JsonNull } }
                .firstOrNull()
            val accountSemantic = if (rawSemantic == null) null else {
                val raw = (rawSemantic as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: return protocolError()
                AccountErrorSemantic.parse(raw) ?: return protocolError()
            }
            return WireError(
                message = text("message") ?: "插件调用失败",
                code = text("code"),
                status = number("status")?.toInt()?.takeIf { it in 100..599 },
                upstreamCode = number("upstreamCode"),
                resetAt = number("resetAt"),
                credentialScope = text("credentialScope"),
                accountSemantic = accountSemantic,
            )
        }
    }
}

/** 插件返回错误时抛出的异常，携带完整的线上错误语义。 */
class PluginCallException(val error: WireError) : Exception(error.message)

/** 宿主实现的插件回调（插件 → 宿主的请求）。 */
interface PluginHost {
    /**
     * 处理一次插件发起的调用，例如 `http.open`、`store.get`、`settings.set`。
     *
     * 返回 `result` 的内容；需要表达错误时抛 [PluginCallException]。
     */
    fun dispatch(plugin: WasmPlugin, method: String, params: JsonElement): JsonElement
}

/** 解析插件回包 `{"result":...}` / `{"error":{...}}`，返回 result 或抛出 [PluginCallException]。 */
internal fun unwrapReply(reply: JsonElement): JsonElement {
    val obj = reply as? JsonObject ?: throw PluginCallException(WireError("插件回包不是 JSON 对象"))
    obj["error"]?.takeUnless { it is JsonNull }?.let { throw PluginCallException(WireError.fromJson(it)) }
    return obj["result"] ?: obj["ok"] ?: JsonNull
}

internal fun encodeReply(result: JsonElement?): JsonObject = buildJsonObject {
    put("result", result ?: JsonNull)
}

internal fun encodeError(error: WireError): JsonObject = buildJsonObject {
    put("error", error.toJson())
}

internal fun parseParams(element: JsonElement?): JsonObject =
    (element as? JsonObject) ?: JsonObject(emptyMap())

internal fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.int(key: String): Int? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull()

internal fun JsonObject.element(key: String): JsonElement? = this[key]

internal fun JsonElement?.objOrNull(): JsonObject? = this as? JsonObject

@Suppress("unused")
internal fun jsonNumber(value: Long): JsonPrimitive = JsonPrimitive(value)

@Suppress("unused")
internal fun JsonObject.obj(key: String): JsonObject? = this[key]?.jsonObject

@Suppress("unused")
internal fun JsonObject.rawJson(key: String): JsonElement? = this[key]

@Suppress("unused")
internal fun JsonElement.asStringOrNull(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content

@Suppress("unused")
internal fun JsonObject.bool(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toBooleanStrictOrNull()

@Suppress("unused")
internal fun JsonObject.deepPrim(key: String): JsonPrimitive? = this[key]?.jsonPrimitive
