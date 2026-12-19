package com.agent2api.service

import com.agent2api.core.AccountRecord
import com.agent2api.data.store.GatewayStorage
import com.agent2api.http.OkHttpUpstreamHttp
import com.agent2api.provider.ProviderConfig
import com.agent2api.provider.ProviderCredentials
import com.agent2api.provider.ValidationResult
import com.agent2api.provider.openai.OpenAiCompatProvider
import kotlinx.serialization.json.JsonObject

/** 账号「测试连接」：用上游配置 + 已解密凭证请求一次 `/models`，返回可用性与说明。 */
object AccountProbe {

    suspend fun run(storage: GatewayStorage, account: AccountRecord): ValidationResult {
        val config = storage.get(account.provider)
        return probe(account.credentials, config)
    }

    suspend fun probe(credentials: JsonObject, config: ProviderConfig): ValidationResult {
        val provider = OpenAiCompatProvider(OkHttpUpstreamHttp())
        return provider.validateCredentials(ProviderCredentials(credentials), config)
    }
}
