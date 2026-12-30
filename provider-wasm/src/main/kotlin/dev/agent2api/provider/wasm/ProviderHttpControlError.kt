package dev.agent2api.provider.wasm

import com.agent2api.provider.AccountErrorSemantic
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigInteger

/**
 * 解码后的插件控制面 HTTP 错误，对应上游 `core/plugin_host/errors.rs::control_error`。
 *
 * 插件可以通过 `WireError.code = "provider_http:{...}"` 向宿主声明完整的上游 HTTP 语义；
 * 该通道优先级高于 `WireError` 上同名字段（但 [message] 始终取 `WireError.message`）。
 */
data class ProviderHttpControlError(
    val status: Int,
    val message: String,
    val code: String? = null,
    val upstreamCode: Long? = null,
    val resetAt: Long? = null,
    val credentialScope: String? = null,
    val accountSemantic: AccountErrorSemantic? = null,
    val retryAfterSeconds: Long? = null,
) {
    /**
     * 上游只在 reset_at / credential_scope / account_semantic 至少存在一项时构造
     * `plugin_metadata`；适配器据此决定是否下发结构化元数据。
     */
    val hasPluginMetadata: Boolean
        get() = resetAt != null || credentialScope != null || accountSemantic != null

    companion object {
        const val PREFIX = "provider_http:"

        /**
         * chrono 0.4.45 `DateTime::from_timestamp_millis` 可表示的最大毫秒时间戳
         * （262143-12-31T23:59:59.999Z），即上游 `reset_at` 额外要求的
         * `from_timestamp_millis(...).is_some()` 边界。它比 JS 安全整数上限
         * `(1L shl 53) - 1 = 9007199254740991` 更小，因此两者合并后取本值。
         */
        private const val MAX_CHRONO_RESET_MS = 8_210_298_412_799_999L

        private val MIN_I32 = BigInteger.valueOf(Int.MIN_VALUE.toLong())
        private val MAX_I32 = BigInteger.valueOf(Int.MAX_VALUE.toLong())
        private val MIN_I64 = BigInteger.valueOf(Long.MIN_VALUE)
        private val MAX_I64 = BigInteger.valueOf(Long.MAX_VALUE)
        private val MAX_U64 = BigInteger("18446744073709551615")
        private val INTEGER = Regex("^-?(0|[1-9][0-9]*)$")

        /** 上游 `credential_scope_allowed` 的封闭白名单，刻意区分大小写。 */
        val CREDENTIAL_SCOPES: Set<String> = setOf(
            "account", "provider", "local", "source", "session", "subscription", "oauth",
            "api", "credential", "refresh", "token", "model", "request", "usage", "none", "unknown",
        )

        /** 宿主的 `reset_at` 范围过滤；非法的原始值必须静默丢弃，不能参与时间运算。 */
        fun sanitizeResetAt(value: Long?): Long? = value?.takeIf { it in 0L..MAX_CHRONO_RESET_MS }

        /** 宿主的 `credential_scope` 白名单过滤（大小写敏感）。 */
        fun sanitizeCredentialScope(value: String?): String? = value?.takeIf { it in CREDENTIAL_SCOPES }

        /** 与上游一致的秒级向上取整；已过期的有效 `reset_at` 返回 0。 */
        fun retryAfterSeconds(resetAt: Long, nowMs: Long): Long = secondsUntil(resetAt, nowMs)

        private class InvalidMetadata : Exception()

        private fun invalid(): Nothing = throw InvalidMetadata()

        /**
         * 解析 [WireError.code] 中的 `provider_http:` 负载。
         *
         * 与上游一致：前缀、负载语法或**任一已知字段**的类型/范围不合法时整条解码失败（返回 null）；
         * `status` 是必填 i32，且必须落在 `400..599`；未知字段忽略。对于 resetAt、credentialScope、
         * accountSemantic 这类可选语义，值本身不在允许范围时只过滤该字段，不丢弃整条错误。
         *
         * [nowMs] 用于复现上游 `resetAt -> retry_after_secs` 的秒级向上取整；仅在 resetAt 无效时
         * 才回落到 `retryAfterSecs` / `retry_after_secs` / `retryAfter`，有效但已过期的 resetAt
         * 会得到 0，不会被回退值覆盖。
         */
        fun decode(wire: WireError, nowMs: Long = System.currentTimeMillis()): ProviderHttpControlError? {
            val raw = wire.code ?: return null
            if (!raw.startsWith(PREFIX)) return null
            val root = try {
                Json.decodeFromString(JsonElement.serializer(), raw.substring(PREFIX.length)) as? JsonObject
            } catch (_: Exception) {
                null
            } ?: return null
            return try {
                fromObject(wire, root, nowMs)
            } catch (_: InvalidMetadata) {
                null
            }
        }

        private fun fromObject(wire: WireError, obj: JsonObject, nowMs: Long): ProviderHttpControlError? {
            // 先完成所有字段的类型/范围校验，避免“resetAt 有效就跳过 retryAfter 校验”的偏差：
            // serde 会反序列化整个 ErrorMetadata，任何一个已知字段类型错误都会让整条错误失败。
            val statusRaw = requiredInteger(obj, "status", MIN_I32, MAX_I32) ?: return null
            val metadataCode = optionalString(obj, listOf("code"))
            val upstreamCode = optionalI64(obj, listOf("upstreamCode", "upstream_code"))
            val resetAtRaw = optionalI64(obj, listOf("resetAt", "reset_at"))
            val credentialScopeRaw = optionalString(obj, listOf("credentialScope", "credential_scope"))
            val accountSemanticRaw = optionalString(obj, listOf("accountSemantic", "account_semantic"))
            val retryAfterRaw = optionalU64(obj, listOf("retryAfterSecs", "retry_after_secs", "retryAfter"))

            val status = statusRaw
            if (status !in 400..599) return null

            val resetAt = sanitizeResetAt(resetAtRaw)
            val credentialScope = sanitizeCredentialScope(credentialScopeRaw)
            val accountSemantic = accountSemanticRaw?.let(AccountErrorSemantic::parse)
            val retryAfterSeconds = resetAt?.let { secondsUntil(it, nowMs) }
                ?: retryAfterRaw?.let { retryFromSeconds(it, nowMs) }

            return ProviderHttpControlError(
                status = status,
                message = wire.message,
                code = metadataCode,
                upstreamCode = upstreamCode,
                resetAt = resetAt,
                credentialScope = credentialScope,
                accountSemantic = accountSemantic,
                retryAfterSeconds = retryAfterSeconds,
            )
        }

        /**
         * 取一个必填的 JSON 整数。`serde` 的 `i32`/`i64`/`u64` 不接受字符串、浮点、布尔或 null；
         * 超范围整数会让整个负载反序列化失败，而不是被截断。
         */
        private fun integer(element: JsonElement?): BigInteger {
            val primitive = element as? JsonPrimitive ?: invalid()
            if (primitive.isString) invalid()
            val content = primitive.content
            if (!INTEGER.matches(content)) invalid()
            return content.toBigIntegerOrNull() ?: invalid()
        }

        private fun requiredInteger(
            obj: JsonObject,
            key: String,
            min: BigInteger,
            max: BigInteger,
        ): Int? {
            if (!obj.containsKey(key)) invalid()
            val element = obj[key]
            if (element is JsonNull || element == null) invalid()
            val value = integer(element)
            if (value < min || value > max) invalid()
            return value.toInt()
        }

        /**
         * `#[serde(default, alias = ...)]` 的字段组：最多只能出现一个别名；同名重复键由 JSON
         * 解析器按“最后值”折叠，但跨 camelCase/snake_case 同时出现会被 serde 判为重复字段。
         * 缺失与显式 null 都返回 null。
         */
        private fun aliased(obj: JsonObject, keys: List<String>): JsonElement? {
            val present = keys.filter(obj::containsKey)
            if (present.size > 1) invalid()
            if (present.isEmpty()) return null
            return obj[present[0]]
        }

        private fun optionalString(obj: JsonObject, keys: List<String>): String? {
            val element = aliased(obj, keys) ?: return null
            if (element is JsonNull) return null
            val primitive = element as? JsonPrimitive ?: invalid()
            if (!primitive.isString) invalid()
            return primitive.content
        }

        private fun optionalI64(obj: JsonObject, keys: List<String>): Long? {
            val element = aliased(obj, keys) ?: return null
            if (element is JsonNull) return null
            val value = integer(element)
            if (value < MIN_I64 || value > MAX_I64) invalid()
            return value.toLong()
        }

        private fun optionalU64(obj: JsonObject, keys: List<String>): BigInteger? {
            val element = aliased(obj, keys) ?: return null
            if (element is JsonNull) return null
            val value = integer(element)
            if (value < BigInteger.ZERO || value > MAX_U64) invalid()
            return value
        }

        private fun secondsUntil(resetAt: Long, nowMs: Long): Long {
            val delta = if (resetAt <= nowMs) 0L else resetAt - nowMs
            return delta / 1000L + if (delta % 1000L == 0L) 0L else 1L
        }

        /**
         * 上游先把 u64 秒数转成 i64，再 checked_mul(1000)/checked_add(now)，最后要求得到的
         * 恢复时刻不超过 2^53-1 且是合法 chrono 毫秒时间戳；任一条件失败只是不采用该回退值。
         */
        private fun retryFromSeconds(seconds: BigInteger, nowMs: Long): Long? {
            if (seconds > MAX_I64) return null
            val sec = seconds.toLong()
            if (sec < 0) return null
            val millis = try {
                Math.multiplyExact(sec, 1000L)
            } catch (_: ArithmeticException) {
                return null
            }
            val reset = try {
                Math.addExact(nowMs, millis)
            } catch (_: ArithmeticException) {
                return null
            }
            if (reset > MAX_CHRONO_RESET_MS) return null
            // 0..=262143-12-31T23:59:59.999Z 的毫秒时间戳 chrono 均有对应 UTC 时刻；
            // 再往上的值虽 <= 2^53-1，仍会被上游的 from_timestamp_millis 过滤。
            return sec
        }
    }
}
