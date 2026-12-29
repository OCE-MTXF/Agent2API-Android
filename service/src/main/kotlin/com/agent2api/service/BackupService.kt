package com.agent2api.service

import com.agent2api.core.GatewaySettingKeys
import com.agent2api.core.ModelBinding
import com.agent2api.data.store.GatewayStorage
import com.agent2api.provider.ProviderConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject

/**
 * 配置备份 / 恢复：账号（含凭据）、网关 Key（含明文令牌）、Provider 配置、模型映射与关键设置。
 *
 * 备份文件是明文 JSON，含令牌与凭据，只应保存到用户可信位置。
 */
object BackupService {

    const val FORMAT = "agent2api.backup"
    const val VERSION = 1

    /**
     * 备份 JSON 的字符上限（8 MiB，UTF-16 计）：与上游 `MAX_BACKUP_BYTES`（2 GiB 整库 SQL）
     * 同一意图——拒收超大文件，避免把任意大小文本交给 `Json.parseToJsonElement`。Android 备份
     * 只含账号/Key/Provider/绑定/少量设置，正常备份远小于此值。
     */
    const val MAX_BACKUP_CHARS = 8 * 1024 * 1024

    /** 会被备份的设置项（端口 / 局域网开关等本机相关项不跨设备复制）。 */
    private val BACKUP_SETTINGS = listOf(
        GatewaySettingKeys.LOG_RETENTION_DAYS,
        GatewaySettingKeys.CLOUD_REPORT_ENABLED,
        GatewaySettingKeys.CLOUD_REPORT_URL,
        GatewaySettingKeys.CLOUD_REPORT_TOKEN,
        GatewaySettingKeys.CLOUD_REPORT_INTERVAL_MINUTES,
        GatewaySettingKeys.DEFAULT_MODEL,
        GatewaySettingKeys.UPSTREAM_PROXY_URL,
    )

    data class BackupAccount(
        val provider: String,
        val name: String,
        val priority: Int,
        val enabled: Boolean,
        val credentials: JsonObject,
    )

    data class BackupKey(
        val name: String,
        val key: String,
        val scopeModels: List<String>?,
        val enabled: Boolean,
        val expiresAt: Long?,
    )

    data class Backup(
        val accounts: List<BackupAccount>,
        val keys: List<BackupKey>,
        val providerConfigs: List<ProviderConfig>,
        val bindings: List<ModelBinding>,
        val settings: Map<String, String>,
    )

    data class RestoreReport(
        val accounts: Int,
        val keys: Int,
        val providerConfigs: Int,
        val bindings: Int,
        val settings: Int,
        val skipped: Int,
    )

    suspend fun exportBackup(storage: GatewayStorage, nowMs: Long = System.currentTimeMillis()): String {
        storage.refresh()
        val accounts = storage.listAccounts()
        val keys = storage.listApiKeys()
        val configs = storage.all()
        val bindings = storage.listModelBindings()
        val settings = BACKUP_SETTINGS.associateWith { key -> storage.setting(key, "") }

        val payload = buildJsonObject {
            put("format", JsonPrimitive(FORMAT))
            put("version", JsonPrimitive(VERSION))
            put("exportedAt", JsonPrimitive(nowMs))
            put("accounts", buildJsonArray {
                for (account in accounts) {
                    add(buildJsonObject {
                        put("provider", JsonPrimitive(account.provider))
                        put("name", JsonPrimitive(account.name))
                        put("priority", JsonPrimitive(account.priority))
                        put("enabled", JsonPrimitive(account.enabled))
                        put("credentials", account.credentials)
                    })
                }
            })
            put("apiKeys", buildJsonArray {
                for (key in keys) {
                    add(buildJsonObject {
                        put("name", JsonPrimitive(key.name))
                        put("key", JsonPrimitive(key.key))
                        put("enabled", JsonPrimitive(key.enabled))
                        put("expiresAt", key.expiresAt?.let { JsonPrimitive(it) } ?: JsonPrimitive(""))
                        put("scopeModels", key.scopeModels?.let { models ->
                            buildJsonArray { models.forEach { model -> add(JsonPrimitive(model)) } }
                        } ?: JsonArray(emptyList()))
                    })
                }
            })
            put("providerConfigs", buildJsonArray {
                for (config in configs) {
                    add(buildJsonObject {
                        put("providerId", JsonPrimitive(config.providerId))
                        put("displayName", JsonPrimitive(config.displayName))
                        put("enabled", JsonPrimitive(config.enabled))
                        put("baseUrl", config.baseUrl?.let { JsonPrimitive(it) } ?: JsonPrimitive(""))
                        put("settings", config.settings)
                    })
                }
            })
            put("modelBindings", buildJsonArray {
                for (binding in bindings) {
                    add(buildJsonObject {
                        put("model", JsonPrimitive(binding.model))
                        put("provider", JsonPrimitive(binding.provider))
                        put("upstreamModel", JsonPrimitive(binding.upstreamModel))
                        put("enabled", JsonPrimitive(binding.enabled))
                        put("priority", JsonPrimitive(binding.priority))
                    })
                }
            })
            put("settings", buildJsonObject {
                for ((key, value) in settings) {
                    put(key, JsonPrimitive(value))
                }
            })
        }
        return payload.toString()
    }

    fun parse(text: String): Backup {
        if (text.length > MAX_BACKUP_CHARS) {
            throw IllegalArgumentException("备份文件过大（超过 8 MiB 上限）")
        }
        val root = runCatching { Json.parseToJsonElement(text).jsonObject }
            .getOrElse { throw IllegalArgumentException("备份文件不是有效 JSON") }
        if (root.str("format") != FORMAT) throw IllegalArgumentException("不是 Agent2API 配置备份")
        // 上游恢复端拒绝 schema 高于当前应用的备份（"备份来自更新版本的应用…请先升级本应用"）；
        // 旧备份缺 version 字段时按 v1 处理（早期导出/测试夹具兼容）。
        val rawVersion = root["version"]
        val version = if (rawVersion == null) {
            VERSION
        } else {
            (rawVersion as? JsonPrimitive)?.content?.toIntOrNull() ?: throw IllegalArgumentException("备份版本号不合法")
        }
        if (version < 1) throw IllegalArgumentException("备份版本号不合法")
        if (version > VERSION) {
            throw IllegalArgumentException("备份来自更新版本的 Agent2API（版本 $version > 当前 $VERSION），请先升级本应用")
        }

        val accounts = root["accounts"].rows().map { row ->
            BackupAccount(
                provider = row.str("provider") ?: throw IllegalArgumentException("账号缺少 provider"),
                name = row.str("name").orEmpty(),
                priority = row.str("priority")?.toIntOrNull() ?: 0,
                enabled = row.str("enabled")?.toBooleanStrictOrNull() ?: true,
                credentials = row["credentials"] as? JsonObject ?: JsonObject(emptyMap()),
            )
        }
        val keys = root["apiKeys"].rows().mapNotNull { row ->
            val key = row.str("key")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            BackupKey(
                name = row.str("name").orEmpty(),
                key = key,
                scopeModels = (row["scopeModels"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.content }
                    ?.takeIf { it.isNotEmpty() },
                enabled = row.str("enabled")?.toBooleanStrictOrNull() ?: true,
                expiresAt = row.str("expiresAt")?.toLongOrNull(),
            )
        }
        val providerConfigs = root["providerConfigs"].rows().mapNotNull { row ->
            val id = row.str("providerId")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            ProviderConfig(
                providerId = id,
                displayName = row.str("displayName") ?: id,
                enabled = row.str("enabled")?.toBooleanStrictOrNull() ?: true,
                baseUrl = row.str("baseUrl")?.takeIf { it.isNotBlank() },
                settings = row["settings"] as? JsonObject ?: JsonObject(emptyMap()),
            )
        }
        val bindings = root["modelBindings"].rows().mapNotNull { row ->
            val model = row.str("model")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val provider = row.str("provider")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            ModelBinding(
                model = model,
                provider = provider,
                upstreamModel = row.str("upstreamModel") ?: model,
                enabled = row.str("enabled")?.toBooleanStrictOrNull() ?: true,
                priority = row.str("priority")?.toIntOrNull() ?: 0,
            )
        }
        val settings = (root["settings"] as? JsonObject)
            ?.mapNotNull { (key, value) -> (value as? JsonPrimitive)?.content?.let { key to it } }
            ?.toMap()
            ?: emptyMap()
        return Backup(accounts, keys, providerConfigs, bindings, settings)
    }

    suspend fun applyBackup(storage: GatewayStorage, backup: Backup): RestoreReport {
        storage.refresh()
        val existingAccounts = storage.listAccounts().map { "${it.provider}\u0000${it.name}" to it.priority }
        val accountPlan = planAccountImport(backup.accounts, existingAccounts)
        var skipped = accountPlan.skipped
        for (entry in accountPlan.toAdd) {
            storage.addAccount(
                provider = entry.account.provider,
                name = entry.name,
                credentials = entry.account.credentials,
                priority = entry.priority,
                enabled = entry.account.enabled,
            )
        }
        val accounts = accountPlan.toAdd.size

        val existingKeys = storage.listApiKeys().map { it.key }.toSet()
        var keys = 0
        for (key in backup.keys) {
            if (key.key in existingKeys) {
                skipped++
            } else {
                storage.importApiKey(key.name, key.key, key.scopeModels, key.enabled, key.expiresAt)
                keys++
            }
        }

        for (config in backup.providerConfigs) {
            storage.upsertProviderConfig(config)
        }
        if (backup.bindings.isNotEmpty()) {
            storage.replaceModelBindings(backup.bindings)
        }

        var settings = 0
        for ((key, value) in backup.settings) {
            if (key in BACKUP_SETTINGS && value.isNotBlank()) {
                storage.putSetting(key, value)
                settings++
            }
        }
        return RestoreReport(
            accounts = accounts,
            keys = keys,
            providerConfigs = backup.providerConfigs.size,
            bindings = backup.bindings.size,
            settings = settings,
            skipped = skipped,
        )
    }

    private fun JsonObject.str(name: String): String? = (this[name] as? JsonPrimitive)?.content

    private fun JsonElement?.rows(): List<JsonObject> =
        (this as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
}

/** 一条待写入的账号：`name` 已按「空名用 provider」归一，`priority` 已避开唯一索引冲突。 */
internal data class AccountPlan(
    val account: BackupService.BackupAccount,
    val name: String,
    val priority: Int,
)

internal data class AccountImportPlan(
    val toAdd: List<AccountPlan>,
    val skipped: Int,
)

/**
 * 规划账号合并导入（纯函数，便于单测）：
 * - 按「provider + 规范化后名称」跳过已存在/同批次重复的账号（计入 skipped）；
 * - 目标优先级已被占用（`accounts.priority` 有唯一索引且插入策略为 ABORT）时，改用当前最大优先级之后的
 *   第一个空位，而不是让 SQLiteConstraintException 在恢复中途抛出、留下半截导入；
 * - 未冲突的账号保留备份里的优先级，维持用户原有排序。
 *
 * @param existing 现有账号的 `"provider\u0000name" to priority` 列表。
 */
internal fun planAccountImport(
    accounts: List<BackupService.BackupAccount>,
    existing: List<Pair<String, Int>>,
): AccountImportPlan {
    val knownKeys = HashSet<String>(existing.size)
    val usedPriorities = HashSet<Int>(existing.size)
    for ((key, priority) in existing) {
        knownKeys += key
        usedPriorities += priority
    }
    val plans = ArrayList<AccountPlan>(accounts.size)
    var skipped = 0
    var nextPriority = usedPriorities.maxOrNull() ?: 0
    for (account in accounts) {
        val name = account.name.ifBlank { account.provider }
        val key = "${account.provider}\u0000$name"
        if (!knownKeys.add(key)) {
            skipped++
            continue
        }
        val priority = if (account.priority in usedPriorities) {
            do {
                nextPriority = if (nextPriority == Int.MAX_VALUE) Int.MIN_VALUE else nextPriority + 1
            } while (nextPriority in usedPriorities)
            nextPriority
        } else {
            account.priority
        }
        usedPriorities += priority
        plans += AccountPlan(account = account, name = name, priority = priority)
    }
    return AccountImportPlan(toAdd = plans, skipped = skipped)
}
