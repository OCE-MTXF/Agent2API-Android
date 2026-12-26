package com.agent2api.service.plugin

import com.agent2api.core.GatewayJson
import java.security.SecureRandom
import java.util.Base64
import java.util.Random
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * WASM 宿主 ABI 的纯逻辑辅助，对齐桌面端 `server/core/plugin_host/wasm/services.rs`：
 * `random.bytes`、`ledger.*` 的参数校验与 `account.update` 的 `expect` 兼容形态。
 */
internal object WasmHostAbi {
    /** `random.bytes`：长度 1..256，返回标准 Base64（`random.v1`）。 */
    fun randomBytes(length: Long?, random: Random = SecureRandom()): String {
        require(length != null && length in 1L..256L) { "随机字节长度无效" }
        val bytes = ByteArray(length.toInt())
        random.nextBytes(bytes)
        return Base64.getEncoder().encodeToString(bytes)
    }

    /** `ledger.get` / `ledger.put` 的台账名：非空且不超过 80 字符（UTF-8 字符数按 Kotlin String 长度）。 */
    fun ledgerKind(params: JsonObject): String {
        val kind = (params["kind"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        require(kind.isNotEmpty() && kind.length <= 80) { "台账名称无效" }
        return kind
    }

    /**
     * `account.update` 的期望凭据：新版是对象；旧版允许「JSON 字符串形式的对象」
     * （桌面 `legacy_expect` 只接受长度 ≤ 256 KiB 且可解析为对象的字符串）。
     */
    fun expectedSecret(expect: JsonElement): JsonObject? = when (expect) {
        is JsonObject -> expect
        is JsonPrimitive -> {
            val raw = expect.contentOrNull
            if (raw == null || raw.length > 256 * 1024) {
                null
            } else {
                runCatching { GatewayJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            }
        }
        else -> null
    }
}
