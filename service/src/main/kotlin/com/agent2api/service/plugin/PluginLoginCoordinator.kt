package com.agent2api.service.plugin

import com.agent2api.data.store.GatewayStorage
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 把插件式登录接到存储：发起 → （声明式交互 | 浏览器授权）→ 轮询 → 落库账号。
 *
 * 插件回包里的 `account` 是 `NormalizedAccount`（`secret` 为凭据体），
 * 与内置提供商一样直接存进账号 `credentials`，后续请求由插件自行读取。
 */
class PluginLoginCoordinator(
    private val invoker: PluginInvoker,
    private val storage: GatewayStorage,
) {
    /** 便捷构造：直接接真实的 [PluginManager]。 */
    constructor(manager: PluginManager, storage: GatewayStorage) : this(PluginManagerInvoker(manager), storage)

    private val flow = PluginLoginFlow(invoker)
    private var lastFlow: Pair<String, String>? = null

    val state: StateFlow<PluginLoginFlow.Snapshot> get() = flow.state

    /** 一次登录会话：`description` 为空表示插件只给了授权地址（走浏览器授权）。 */
    data class Interaction(
        val providerId: String,
        val flow: String,
        val description: JsonElement?,
        val started: PluginLoginFlow.Start,
    )

    /** 一次登录会话的进展：完成（账号 id）、还要继续（下一步描述）、失败（文案）。 */
    sealed interface Step {
        data class Done(val accountId: Long) : Step
        data class Continue(val interaction: Interaction) : Step
        data class Failed(val message: String) : Step
        data object Pending : Step
    }

    /**
     * 走一遍纯网页登录（不做交互查询）。成功返回新账号 id；失败/取消返回 null（原因在 [state]）。
     *
     * [openUrl] 由界面提供：用系统浏览器/Custom Tab 打开授权地址。
     */
    suspend fun begin(providerId: String, openUrl: (String) -> Unit): Long? {
        val started = flow.start(providerId)
        lastFlow = providerId to started.flow
        if (started.url.isNotBlank()) {
            runCatching { openUrl(started.url) }
        }
        return when (val polled = flow.await(providerId, started.flow, started.pollIntervalMs)) {
            is PluginLoginFlow.Poll.Done -> {
                lastFlow = null
                store(providerId, polled.account)
            }
            else -> {
                lastFlow = null
                null
            }
        }
    }

    /**
     * 发起一次登录并取回插件的声明式步骤（`login.interaction.v1`）。
     *
     * 插件没有交互步骤时 [Interaction.description] 为 `null`，界面应打开 [Interaction.started] 的授权地址后调用 [await]。
     */
    suspend fun beginInteractive(providerId: String): Interaction {
        val started = flow.start(providerId)
        lastFlow = providerId to started.flow
        return Interaction(providerId, started.flow, flow.describe(providerId, started.flow), started)
    }

    /** 纯浏览器授权：轮询直到完成/失败。 */
    suspend fun await(interaction: Interaction): Step {
        val polled = flow.await(interaction.providerId, interaction.flow, interaction.started.pollIntervalMs)
        return when (polled) {
            is PluginLoginFlow.Poll.Done -> {
                lastFlow = null
                Step.Done(store(interaction.providerId, polled.account))
            }
            is PluginLoginFlow.Poll.Failed -> Step.Failed(polled.message)
            is PluginLoginFlow.Poll.Pending -> Step.Pending
        }
    }

    /** 提交一次交互输入；`Done` 表示登录完成，`Continue` 带下一步描述。 */
    suspend fun submit(interaction: Interaction, inputs: JsonObject): Step {
        return when (val polled = flow.submit(interaction.providerId, interaction.flow, interaction.description, inputs, JsonNull)) {
            is PluginLoginFlow.Poll.Done -> {
                lastFlow = null
                Step.Done(store(interaction.providerId, polled.account))
            }
            is PluginLoginFlow.Poll.Pending -> {
                val next = flow.describe(interaction.providerId, interaction.flow)
                Step.Continue(interaction.copy(description = next))
            }
            is PluginLoginFlow.Poll.Failed -> Step.Failed(polled.message)
        }
    }

    /** 用户主动取消。 */
    suspend fun cancel() {
        val (provider, flowId) = lastFlow ?: return
        lastFlow = null
        flow.cancel(provider, flowId)
    }

    private suspend fun store(providerId: String, account: JsonObject): Long {
        val secret = (account["secret"] as? JsonObject) ?: account
        val name = account.text("label")
            ?: account.text("name")
            ?: account.text("nickname")
            ?: providerId
        return storage.addAccount(
            provider = providerId,
            name = name,
            credentials = secret,
            priority = 0,
            enabled = true,
        )
    }

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
}
