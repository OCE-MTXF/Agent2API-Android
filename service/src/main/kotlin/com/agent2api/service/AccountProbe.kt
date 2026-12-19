package com.agent2api.service

import com.agent2api.core.AccountRecord
import com.agent2api.data.store.GatewayStorage
import com.agent2api.http.OkHttpUpstreamHttp
import com.agent2api.provider.ProviderConfig
import com.agent2api.provider.ProviderContext
import com.agent2api.provider.ProviderCredentials
import com.agent2api.provider.ValidationResult
import com.agent2api.provider.openai.OpenAiCompatProvider
import com.agent2api.service.plugin.PluginManager
import kotlinx.serialization.json.JsonObject

/**
 * 账号「测试连接」：
 * - 有上游配置（OpenAI / Anthropic / Responses 兼容）的账号：请求一次该上游的 `/models`；
 * - 插件提供商的账号：让插件跑一次 `models.list`，能返回模型列表即视为可用。
 */
object AccountProbe {

    suspend fun run(
        storage: GatewayStorage,
        account: AccountRecord,
        plugins: PluginManager? = null,
    ): ValidationResult {
        val config = storage.get(account.provider)
        if (config != null) return probe(account.credentials, config)

        val adapter = plugins?.adapter(account.provider)
            ?: return ValidationResult(false, "「${account.provider}」既没有上游配置，也没有加载对应插件")
        val context = ProviderContext(
            accountId = account.id,
            credentials = ProviderCredentials(account.credentials),
            config = ProviderConfig(providerId = account.provider),
            upstreamModel = "",
            requestId = "probe-${System.currentTimeMillis()}",
        )
        return runCatching { adapter.listModels(context) }
            .map { models -> ValidationResult(true, "插件返回 ${models.size} 个模型") }
            .getOrElse { error ->
                ValidationResult(
                    false,
                    error.message?.takeIf { it.isNotBlank() } ?: "插件探测失败（${error::class.simpleName}）",
                )
            }
    }

    suspend fun probe(credentials: JsonObject, config: ProviderConfig): ValidationResult {
        val provider = OpenAiCompatProvider(OkHttpUpstreamHttp())
        return provider.validateCredentials(ProviderCredentials(credentials), config)
    }
}
