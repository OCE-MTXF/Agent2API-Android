package com.agent2api.service.plugin

import com.agent2api.data.store.GatewayStorage
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 把插件式网页登录接到存储：发起 → 打开授权页 → 轮询 → 落库账号。
 *
 * 插件回包里的 `account` 是 `NormalizedAccount`（`secret` 为凭据体），
 * 与内置提供商一样直接存进账号 `credentials`，后续请求由插件自行读取。
 */
class PluginLoginCoordinator(
    private val manager: PluginManager,
    private val storage: GatewayStorage,
) {

    private val flow = PluginLoginFlow(manager)
    private var lastFlow: Pair<String, String>? = null

    val state: StateFlow<PluginLoginFlow.Snapshot> get() = flow.state

    /**
     * 走一遍登录。成功返回新账号 id；失败/取消返回 null（原因在 [state]）。
     *
     * [openUrl] 由界面提供：用系统浏览器/Custom Tab 打开授权地址。
     */
    suspend fun begin(providerId: String, openUrl: (String) -> Unit): Long? {
        val started = flow.start(providerId)
        lastFlow = providerId to started.flow
        if (started.url.isNotBlank()) {
            runCatching { openUrl(started.url) }
        }
        val result = when (val polled = flow.await(providerId, started.flow, started.pollIntervalMs)) {
            is PluginLoginFlow.Poll.Done -> polled
            is PluginLoginFlow.Poll.Failed -> {
                lastFlow = null
                return null
            }
            is PluginLoginFlow.Poll.Pending -> {
                lastFlow = null
                return null
            }
        }
        val account = result.account
        val secret = (account["secret"] as? JsonObject) ?: account
        val name = account.text("label")
            ?: account.text("name")
            ?: account.text("nickname")
            ?: providerId
        lastFlow = null
        return storage.addAccount(
            provider = providerId,
            name = name,
            credentials = secret,
            priority = 0,
            enabled = true,
        )
    }

    /** 用户主动取消。 */
    suspend fun cancel() {
        val (provider, flowId) = lastFlow ?: return
        lastFlow = null
        flow.cancel(provider, flowId)
    }

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
}
