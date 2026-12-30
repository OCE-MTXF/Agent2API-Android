package com.agent2api.data.store

import com.agent2api.core.KeyBatchPatchValue
import com.agent2api.core.KeyListModes
import com.agent2api.core.KeyScopeEntry
import com.agent2api.core.KeyUsageLimit
import com.agent2api.core.ListMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Key 管理扩展列与 [KeyScopeEntry] 之间的纯 JSON 映射。
 *
 * 复用 `KeyScopePolicy` / `KeyBatchEdit` 的解析和校验，避免 UI 与存储层各写一套规则。
 * 所有旧列（`scopeModelsJson`）继续兼容：白名单模式与旧语义完全一致；黑名单模式读取时
 * 旧 `ApiKeyRecord.scopeModels` 返回 null，避免未接入四维鉴权的调用方把黑名单误当白名单。
 */
internal object KeyManagementMapping {
    private val json = Json { ignoreUnknownKeys = true }

    fun parseList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            (json.parseToJsonElement(raw) as? JsonArray)
                ?.mapNotNull { element -> (element as? JsonPrimitive)?.takeIf { it.isString }?.content }
                .orEmpty()
        }.getOrDefault(emptyList())
    }

    fun encodeList(values: List<String>): String? {
        val cleaned = normalizeNames(values)
        if (cleaned.isEmpty()) return "[]"
        return json.encodeToString(JsonArray.serializer(), JsonArray(cleaned.map(::JsonPrimitive)))
    }

    fun normalizeNames(values: Iterable<String>): List<String> =
        values.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    fun parseMode(raw: String?): ListMode =
        if (raw?.trim()?.equals("deny", ignoreCase = true) == true) ListMode.Deny else ListMode.Allow

    fun encodeMode(mode: ListMode): String = if (mode == ListMode.Deny) "deny" else "allow"

    fun parseUsageLimit(raw: String?): KeyUsageLimit? {
        if (raw.isNullOrBlank()) return null
        return runCatching { KeyUsageLimit.fromValue(json.parseToJsonElement(raw)) }.getOrNull()
    }

    fun encodeUsageLimit(limit: KeyUsageLimit?): String? {
        if (limit == null || !limit.isActive()) return null
        return buildJsonObject {
            put("metric", limit.metric.asString())
            limit.daily?.let { put("daily", it) }
            limit.weekly?.let { put("weekly", it) }
            limit.monthly?.let { put("monthly", it) }
            limit.total?.let { put("total", it) }
        }.toString()
    }

    fun entryOf(row: GatewayApiKeyEntity): KeyScopeEntry = KeyScopeEntry(
        id = row.id.toString(),
        name = row.name,
        enabled = row.enabled,
        expiresAt = row.expiresAt,
        allowedProviders = parseList(row.scopeProvidersJson),
        allowedAccounts = parseList(row.scopeAccountsJson),
        allowedRoutingGroups = parseList(row.scopeRoutingGroupsJson),
        allowedModels = parseList(row.scopeModelsJson),
        listModes = KeyListModes(
            providers = parseMode(row.providersMode),
            accounts = parseMode(row.accountsMode),
            routingGroups = parseMode(row.routingGroupsMode),
            models = parseMode(row.modelsMode),
        ),
        usageLimit = parseUsageLimit(row.usageLimitJson),
        maxConcurrent = row.maxConcurrent,
    )

    /**
     * 把 [KeyBatchPatch] 已应用后的 entry 写回实体。只触碰批量字段；名称、密文和预览保持不变。
     */
    fun applyEntry(row: GatewayApiKeyEntity, entry: KeyScopeEntry): GatewayApiKeyEntity {
        val modelsAllowAll = entry.listModes.models == ListMode.Allow && entry.allowedModels.isEmpty()
        return row.copy(
            scopeModelsJson = if (modelsAllowAll) null else encodeList(entry.allowedModels),
            modelsMode = encodeMode(entry.listModes.models),
            scopeProvidersJson = encodeOptionalList(entry.allowedProviders, entry.listModes.providers),
            providersMode = encodeMode(entry.listModes.providers),
            scopeAccountsJson = encodeOptionalList(entry.allowedAccounts, entry.listModes.accounts),
            accountsMode = encodeMode(entry.listModes.accounts),
            scopeRoutingGroupsJson = encodeOptionalList(entry.allowedRoutingGroups, entry.listModes.routingGroups),
            routingGroupsMode = encodeMode(entry.listModes.routingGroups),
            maxConcurrent = entry.maxConcurrent,
            usageLimitJson = encodeUsageLimit(entry.usageLimit),
        )
    }

    private fun encodeOptionalList(values: List<String>, mode: ListMode): String? =
        if (mode == ListMode.Allow && normalizeNames(values).isEmpty()) null else encodeList(values)

    /**
     * 写入批量计划中单个字段的补丁值时复用；旧调用方暂时只写 JSON 列时保持模式不变。
     */
    fun assignedOrCurrent(value: KeyBatchPatchValue<List<String>>, current: List<String>): List<String> =
        when (value) {
            is KeyBatchPatchValue.Unchanged -> current
            is KeyBatchPatchValue.Assigned -> value.value
        }
}
