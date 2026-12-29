package com.agent2api.service.plugin

import com.agent2api.data.store.GatewayStorage
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 把插件登录回包里的 `NormalizedAccount` 落成账号。 */
object PluginAccountWriter {

    /**
     * `account` 形如 `{secret:{…}, public:{name:…}, identity:…}`（上游 `NormalizedAccount`）；
     * 旧版扁平账号没有 `secret`/`public` 时整包当作凭据。返回新账号 id。
     */
    suspend fun write(storage: GatewayStorage, providerId: String, account: JsonObject): Long {
        val secret = credentials(account)
            ?: throw IllegalArgumentException("插件返回的账号缺少凭据")
        return storage.addAccount(
            provider = providerId,
            name = displayName(providerId, account),
            credentials = secret,
            // 不指定 0：accounts.priority 有唯一索引，第二个插件登录账号会撞索引失败；
            // 缺省追加到末尾（GatewayStorage.addAccount 的 maxPriority+1）。
            priority = null,
            enabled = true,
        )
    }

    /**
     * 规范化账号的凭据本体：只取 `secret` 对象，绝不把 `public` 视图（昵称/uid/identity）
     * 当凭据落库。只有 `public` 没有 `secret` 的账号无效（上游 `secret` 是必填字段）。
     * 旧版扁平账号（无 `public`）整包作为凭据，保持兼容。
     */
    fun credentials(account: JsonObject): JsonObject? = when {
        account["secret"] is JsonObject -> account["secret"] as JsonObject
        account["public"] is JsonObject -> null
        else -> account
    }

    /** 账号显示名：优先公开视图 `public.name`，其次旧版顶层字段，空则回落 providerId。 */
    fun displayName(providerId: String, account: JsonObject): String {
        val view = account["public"] as? JsonObject
        val name = view?.text("name")
            ?: view?.text("label")
            ?: view?.text("nickname")
            ?: account.text("name")
            ?: account.text("label")
            ?: account.text("nickname")
            ?: providerId
        return name.trim().take(120).ifBlank { providerId }
    }

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
}
