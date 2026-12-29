package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 网关 Key 访问范围策略 —— 上游 `server/src/server/core/key_scope.rs`（R9）的纯 Kotlin 移植。
 *
 * 覆盖：
 *  - 限制对象 [KeyScope]（已归一：空集合 = 不限制；provider/model 小写、account/routing-group 精确）；
 *  - 四维黑白名单模式 [ListMode] / [KeyListModes]；
 *  - 上游 `ApiKeyEntry` 中与访问范围/解析/展示相关的容错 JSON 读取（[KeyScopeParser]）；
 *  - 全部 allow/deny 判定、模型测试放行、路由组入口、可见性过滤、缓存身份与文案摘要；
 *  - 上游 `api_keys.rs` 的 `string_list` / `exact_string_list` / `ListMode::from_value_tolerant` /
 *    `ListMode::parse_strict` / `parse_max_concurrent_tolerant` / `parse_expires_at_tolerant` 语义，
 *    以及 `key_usage.rs::KeyUsageLimit::from_value` 的 active 判定（供 `restricts_usage`/`is_restricted`）。
 *
 * 纯 Kotlin（JVM）+ kotlinx.serialization.json；无 Android、HTTP、数据库依赖。
 *
 * ── 与上游一致的语义要点 ──────────────────────────────────────────────
 *  - **空列表 = 不限制**（字段缺失 / `null` / 非数组 / 全是空白项也归一成空列表 = 不限制）。
 *    这与 Android 旧 `ApiKeyRecord.scopeModels` 的“null = 不限；空列表 = 什么模型都不许”不同；
 *    旧字段不可直接喂给本策略（迁移口径见 `android/.scratch/team/reports/key-scope-policy.md`）。
 *  - provider / model 归一：`trim()` + Unicode 小写；集合去重。
 *  - account / routing-group ID 归一：仅 `trim()`，**大小写敏感**、精确匹配。
 *  - 模型/提供商**没有通配符语义**：`*`、`?` 等就是字面字符（上游只做集合成员判定，
 *    不做 glob / 正则；`allowsModelEquivalents` 处理的是“模型名双向等价候选”，不是通配）。
 *  - 各维度独立生效；provider + model 同时非空时按交集。
 *  - `scope == null`（环境变量 Key / 未鉴权）只表示“不限制”，**不代表已通过鉴权**；
 *    调用方必须独立完成鉴权，无效/停用/过期/无法解密的 Key 必须拒绝，不能回退为 null scope。
 */

/** 权限列表模式：白名单（仅允许所选）或黑名单（排除所选）。列表为空时任何模式都表示不限制。 */
enum class ListMode {
    Allow,
    Deny;

    /** 落盘/缓存身份里的字符串形态（上游 `ListMode::as_str`）。 */
    fun asString(): String = if (this == Deny) "deny" else "allow"

    fun isDeny(): Boolean = this == Deny

    companion object {
        /**
         * 读侧容错（上游 `ListMode::from_value_tolerant`）：
         * 只有字符串且 `trim()` 后忽略大小写等于 `deny` 才是黑名单，其余一律白名单。
         */
        fun fromValueTolerant(value: JsonElement?): ListMode {
            val raw = (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            return if (raw != null && raw.equals("deny", ignoreCase = true)) Deny else Allow
        }

        /**
         * 写侧严格解析（上游 `ListMode::parse_strict`）：
         * `null` / 空串 / `allow` → Allow；`deny` → Deny；其它类型或取值 → 抛 [IllegalArgumentException]。
         */
        fun parseStrict(value: JsonElement?, field: String): ListMode {
            if (value == null || value is JsonNull) return Allow
            if (value is JsonPrimitive && value.isString) {
                val trimmed = value.content.trim()
                if (trimmed.isEmpty() || trimmed.equals("allow", ignoreCase = true)) return Allow
                if (trimmed.equals("deny", ignoreCase = true)) return Deny
            }
            throw IllegalArgumentException("$field 必须是 allow 或 deny")
        }
    }
}

/** 四个访问范围维度各自的黑白名单模式（默认全部白名单，与旧版完全兼容）。 */
data class KeyListModes(
    val providers: ListMode = ListMode.Allow,
    val accounts: ListMode = ListMode.Allow,
    val routingGroups: ListMode = ListMode.Allow,
    val models: ListMode = ListMode.Allow,
)

/** 用量计量维度：Token 用量或请求次数（上游 `UsageLimitMetric`）。 */
enum class UsageLimitMetric {
    Tokens,
    Requests;

    fun asString(): String = if (this == Tokens) "tokens" else "requests"

    companion object {
        fun parse(raw: String): UsageLimitMetric? = when (raw.trim().lowercase()) {
            "tokens" -> Tokens
            "requests" -> Requests
            else -> null
        }
    }
}

/**
 * 单把 Key 的用量限制配置（上游 `key_usage.rs::KeyUsageLimit` 的读侧模型）。
 *
 * 这里只承载 `KeyScope` 需要的容错解析与 `isActive()` 判定；完整用量账本/严格写校验由用量模块负责。
 * 四项上限全空/非正数 → `isActive() == false`（不限制）。
 */
data class KeyUsageLimit(
    val metric: UsageLimitMetric,
    val daily: Long? = null,
    val weekly: Long? = null,
    val monthly: Long? = null,
    val total: Long? = null,
) {
    fun isActive(): Boolean =
        (daily != null && daily > 0) ||
            (weekly != null && weekly > 0) ||
            (monthly != null && monthly > 0) ||
            (total != null && total > 0)

    companion object {
        /** 与 JS `Number.MAX_SAFE_INTEGER` 对齐的上界。 */
        const val MAX_USAGE_LIMIT: Long = 9_007_199_254_740_991L

        /**
         * 读侧容错解析（上游 `KeyUsageLimit::from_value`）：
         * 非对象 / metric 非法 / 全部上限为空或非正或超界 → `null`（四项全空视为不限制，
         * 遵循“升级绝不作废已有 Key”的硬不变量）；有效时返回对象。
         */
        fun fromValue(value: JsonElement?): KeyUsageLimit? {
            val map = value as? JsonObject ?: return null
            val metric = (map["metric"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(UsageLimitMetric::parse)
                ?: return null
            fun cap(field: String): Long? = tolerantPositiveInt(map[field])?.takeIf { it <= MAX_USAGE_LIMIT }
            val limit = KeyUsageLimit(
                metric = metric,
                daily = cap("daily"),
                weekly = cap("weekly"),
                monthly = cap("monthly"),
                total = cap("total"),
            )
            return limit.takeIf { it.isActive() }
        }
    }
}

/**
 * 上游 `ApiKeyEntry` 中与访问范围、鉴权输入、范围缓存身份相关的纯数据子集。
 *
 * 说明：不携带明文/密文 `key` 的加解密逻辑（密钥域属 data/crypto 层）；`key`/`enabled`/`expiresAt`
 * 仅用于在 [KeyScopeParser.parseEntry] 中复刻上游 `ApiKeyEntry::from_value` 的容错读取门槛。
 * 未来 `ApiKeyRecord` 扩展时可用它作为映射源（见报告接线与迁移方案）。
 */
data class KeyScopeEntry(
    val id: String,
    val name: String = "",
    val key: String = "",
    val enabled: Boolean = true,
    /** 到期时刻（毫秒级 Unix 时间戳）；`null` = 永不过期。 */
    val expiresAt: Long? = null,
    /** provider id 名单；空 = 不限制。 */
    val allowedProviders: List<String> = emptyList(),
    /** 账号 id 名单（精确匹配）；空 = 不限制。 */
    val allowedAccounts: List<String> = emptyList(),
    /** 对话路由组 id 名单（精确匹配）；空 = 不限制。 */
    val allowedRoutingGroups: List<String> = emptyList(),
    /** 对外模型名名单（含映射 alias）；空 = 不限制。 */
    val allowedModels: List<String> = emptyList(),
    val listModes: KeyListModes = KeyListModes(),
    val usageLimit: KeyUsageLimit? = null,
    /** 最大并发请求数；`null` 或 0 = 不限制，有效范围 1..[MAX_KEY_CONCURRENT]。 */
    val maxConcurrent: Int? = null,
) {
    companion object {
        /** 单把 Key 允许配置的最大并发上限（0 或 null = 不限制）。 */
        const val MAX_KEY_CONCURRENT: Int = 10_000
    }
}

/**
 * 本次请求命中的 Key 所带来的限制（已归一：空集合 = 不限制）。
 *
 * 判定发生在每一次选路尝试与每一个模型列表条目上，集合归一后为一次哈希查找。
 * 字段可变性：全部 `val`，实例不可变；`forTestProvider` / `restrictImageTarget` 返回新实例。
 */
data class KeyScope(
    /** 提供商名单（小写），空集合 = 不限制。 */
    val allowedProviders: Set<String> = emptySet(),
    /** 账号名单（精确匹配），空集合 = 不限制。 */
    val allowedAccounts: Set<String> = emptySet(),
    /** 对话路由组名单（精确匹配），空集合 = 不限制。 */
    val allowedRoutingGroups: Set<String> = emptySet(),
    /** 对外模型名名单（小写），空集合 = 不限制。 */
    val allowedModels: Set<String> = emptySet(),
    /** 各维度的黑白名单模式（allow = 白名单，deny = 黑名单）。 */
    val listModes: KeyListModes = KeyListModes(),
    /** 命中的 Key id / 名称（仅用于用量限额核对与提示）。 */
    val keyId: String? = null,
    val keyName: String? = null,
    /** 用量限制配置（`null` = 不限制）。 */
    val usageLimit: KeyUsageLimit? = null,
    /** 最大并发请求数限制（`null` = 不限制）。 */
    val maxConcurrent: Int? = null,
    /** 图片操作等场景钉住的账号 id（`null` = 未钉住）。 */
    val accountId: String? = null,
    /** 是否要求后续选路必须带账号（`restrictImageTarget` 置 true）。 */
    val requireAccount: Boolean = false,
) {
    /**
     * 模型测试派生 scope（上游 `KeyScope::for_test_provider`）：
     * provider 不允许 → `null`；否则钉住该家（名单只留它、providers 模式强制 Allow），
     * 并保留账号 / 路由组 / 模型名单及其模式、keyId/keyName、用量与并发限制；
     * `accountId` / `requireAccount` 不继承（与上游一致保持未钉住）。
     */
    fun forTestProvider(provider: String): KeyScope? {
        if (!allowsProvider(provider)) return null
        val scope = providerOnly(provider)
        return scope.copy(
            allowedAccounts = allowedAccounts,
            allowedRoutingGroups = allowedRoutingGroups,
            allowedModels = allowedModels,
            listModes = listModes.copy(providers = ListMode.Allow),
            keyId = keyId,
            keyName = keyName,
            usageLimit = usageLimit,
            maxConcurrent = maxConcurrent,
        )
    }

    /**
     * 钉住图片测试目标 `(provider, account)`：
     * provider 空/不允许 → `null`；账号非空且不允许 → `null`；已钉住其它账号 → `null`。
     * 成功时：`allowedProviders = {provider}`、`listModes.providers = Allow`、`requireAccount = true`，
     * 非空账号写入 `accountId`；其余维度保持不变。
     */
    fun restrictImageTarget(provider: String, account: String): KeyScope? {
        if (provider.trim().isEmpty() || !allowsProvider(provider)) return null
        if (account.isNotEmpty() && !allowsAccount(account)) return null
        var scope = this.copy(
            allowedProviders = setOf(normalizeOne(provider)),
            listModes = listModes.copy(providers = ListMode.Allow),
            requireAccount = true,
        )
        if (account.isNotEmpty()) {
            val pinned = scope.accountId
            if (pinned != null && pinned != account) return null
            scope = scope.copy(accountId = account)
        }
        return scope
    }

    fun requiresAccount(): Boolean = requireAccount

    fun accountId(): String? = accountId

    /** 是否限制提供商（界面上“有没有勾”的判据，也用于日志措辞）。 */
    fun restrictsProviders(): Boolean = allowedProviders.isNotEmpty()

    /** 是否限制指定账号。 */
    fun restrictsAccounts(): Boolean = allowedAccounts.isNotEmpty() || accountId != null

    /** 是否直接绑定了路由组。 */
    fun restrictsRoutingGroups(): Boolean = allowedRoutingGroups.isNotEmpty()

    /** 是否限制模型。 */
    fun restrictsModels(): Boolean = allowedModels.isNotEmpty()

    /** 是否限制模型入口（模型白名单或绑定路由组任一非空）。 */
    fun restrictsModelEntries(): Boolean = restrictsModels() || restrictsRoutingGroups()

    /** 是否设置了用量限制。 */
    fun restrictsUsage(): Boolean = usageLimit?.isActive() == true

    /** 是否设置了并发上限。 */
    fun restrictsConcurrency(): Boolean = maxConcurrent?.let { it > 0 } == true

    /** 是否为受限 Key（任一维度受限，均不允许用于无管理员会话的管理面访问）。 */
    fun isRestricted(): Boolean =
        restrictsProviders() ||
            restrictsAccounts() ||
            restrictsRoutingGroups() ||
            restrictsModels() ||
            restrictsUsage() ||
            restrictsConcurrency()

    fun keyId(): String? = keyId

    fun keyName(): String? = keyName

    fun usageLimit(): KeyUsageLimit? = usageLimit?.takeIf { it.isActive() }

    fun maxConcurrent(): Int? = maxConcurrent?.takeIf { it > 0 }

    /**
     * 允许请求普通模型 `model`（**对外模型名**，含映射 alias）？
     *
     * - 模型名单为空时：仅当路由组处于白名单模式且非空时拒绝普通模型，其余均放行；
     * - 模型名单非空时：白名单模式仅放行命中项，黑名单模式排除命中项。
     */
    fun allowsModel(model: String): Boolean {
        if (allowedModels.isEmpty()) {
            return allowedRoutingGroups.isEmpty() || listModes.routingGroups.isDeny()
        }
        val matched = allowedModels.contains(normalizeOne(model))
        return when (listModes.models) {
            ListMode.Allow -> matched
            ListMode.Deny -> !matched
        }
    }

    /**
     * 等价模型名集合校验（用于供应商后缀/旧前缀双向兼容）：
     * - 白名单模式：命中任一等价名即放行；
     * - 黑名单模式：命中任一等价名即拦截。
     * 空白候选被忽略（不会因为某个候选为空白而命中/错判）。
     */
    fun allowsModelEquivalents(candidates: List<String>): Boolean {
        if (allowedModels.isEmpty()) {
            return allowedRoutingGroups.isEmpty() || listModes.routingGroups.isDeny()
        }
        val matched = candidates
            .filter { it.trim().isNotEmpty() }
            .any { allowedModels.contains(normalizeOne(it)) }
        return when (listModes.models) {
            ListMode.Allow -> matched
            ListMode.Deny -> !matched
        }
    }

    /**
     * 允许在「模型测试」里测试指定 `(provider, model)`？
     *
     * - 先按普通模型权限判定（[allowsModel] 放行则直接通过）；
     * - 否则，若该 Key 明确放行了某个自定义路由组（路由组白名单命中该组 ID，
     *   或模型白名单命中该组对外模型名且未被路由组黑名单排除），且该 `(provider, model)`
     *   属于该路由组中已纳入（`included == true`）的成员模型，同样放行；
     * - 仅配置了模型黑名单而未配置路由组白名单时，不会借由无关路由组绕过模型黑名单。
     *
     * 上游的 `allows_test_model` 读取全局运行时路由配置；纯模块不持有全局状态，由调用方传入 [profiles]。
     */
    fun allowsTestModel(provider: String, model: String, profiles: KeyScopeRoutingProfiles): Boolean {
        if (allowsModel(model)) return true
        val targetProvider = provider.trim()
        val targetModel = model.trim()
        if (targetProvider.isEmpty() || targetModel.isEmpty()) return false
        return profiles.orderedGroups().any { group ->
            val groupExplicitlyAllowed = if (
                listModes.routingGroups == ListMode.Allow && allowedRoutingGroups.isNotEmpty()
            ) {
                allowedRoutingGroups.contains(group.id.trim()) ||
                    (allowedModels.isNotEmpty() && listModes.models != ListMode.Deny &&
                        allowedModels.contains(normalizeOne(group.model)))
            } else {
                allowedModels.isNotEmpty() && listModes.models != ListMode.Deny &&
                    allowsRoutingGroup(group.id, group.model)
            }
            groupExplicitlyAllowed && group.members.any { member ->
                member.included &&
                    member.provider.trim().equals(targetProvider, ignoreCase = true) &&
                    member.model.trim().equals(targetModel, ignoreCase = true)
            }
        }
    }

    /** 兼容上游命名；无全局运行时配置，必须显式传 [profiles]。 */
    fun allowsTestModelWithProfiles(provider: String, model: String, profiles: KeyScopeRoutingProfiles): Boolean =
        allowsTestModel(provider, model, profiles)

    /**
     * 允许通过路由组入口调用？
     *
     * - 路由组名单与模型名单均为空时放行全部；
     * - 路由组为黑名单模式时，命中路由组黑名单直接拒绝，否则继续检查模型名单；
     * - 路由组为白名单模式且非空时，命中路由组白名单放行，或命中模型白名单（白名单模式）放行；
     * - 路由组名单为空时，按模型名单的黑白名单规则判定其对外模型名。
     */
    fun allowsRoutingGroup(groupId: String, groupModel: String): Boolean {
        if (allowedModels.isEmpty() && allowedRoutingGroups.isEmpty()) return true
        val gid = groupId.trim()
        val gmodel = normalizeOne(groupModel)
        if (allowedRoutingGroups.isNotEmpty()) {
            val groupHit = gid.isNotEmpty() && allowedRoutingGroups.contains(gid)
            when (listModes.routingGroups) {
                ListMode.Deny -> {
                    if (groupHit) return false
                    if (allowedModels.isEmpty()) return true
                    val modelHit = gmodel.isNotEmpty() && allowedModels.contains(gmodel)
                    return when (listModes.models) {
                        ListMode.Allow -> modelHit
                        ListMode.Deny -> !modelHit
                    }
                }
                ListMode.Allow -> {
                    if (groupHit) return true
                    if (allowedModels.isNotEmpty() && listModes.models != ListMode.Deny) {
                        return gmodel.isNotEmpty() && allowedModels.contains(gmodel)
                    }
                    return false
                }
            }
        }
        val modelHit = gmodel.isNotEmpty() && allowedModels.contains(gmodel)
        return when (listModes.models) {
            ListMode.Allow -> modelHit
            ListMode.Deny -> !modelHit
        }
    }

    /** 允许路由到 `provider`（provider id）？ */
    fun allowsProvider(provider: String): Boolean {
        if (allowedProviders.isEmpty()) return true
        val matched = allowedProviders.contains(normalizeOne(provider))
        return when (listModes.providers) {
            ListMode.Allow -> matched
            ListMode.Deny -> !matched
        }
    }

    /** 允许使用指定账号？ */
    fun allowsAccount(accountId: String): Boolean {
        val id = accountId.trim()
        val pinned = this.accountId
        if (id.isEmpty()) {
            if (pinned != null) return false
            return allowedAccounts.isEmpty() || listModes.accounts.isDeny()
        }
        if (pinned != null && pinned != id) return false
        if (allowedAccounts.isEmpty()) return true
        val matched = allowedAccounts.contains(id)
        return when (listModes.accounts) {
            ListMode.Allow -> matched
            ListMode.Deny -> !matched
        }
    }

    /** 允许的指定账号 ID 集合（排序副本；空或黑名单模式 = 空表）。 */
    fun allowedAccountIds(): List<String> =
        if (listModes.accounts.isDeny()) emptyList() else sorted(allowedAccounts)

    /**
     * 白名单里的 provider id（小写、排序；未限制或黑名单模式 = 空表）。
     * 上游唯一消费方是模型测试的直达选路（被测模型可能尚未启用）。
     */
    fun allowedProviderIds(): List<String> =
        if (listModes.providers.isDeny()) emptyList() else sorted(allowedProviders)

    /**
     * 范围缓存身份（上游 `KeyScope::cache_identity`）。
     *
     * 与上游一致：只含四个名单 + 四个模式 + `account` + `requireAccount`；
     * 不含 keyId / keyName / 用量 / 并发。`serde_json::Map` 默认按 key 字典序输出，
     * 这里也按字典序构造紧凑 JSON，列表为排序副本，模式为 `allow`/`deny` 字符串。
     */
    fun cacheIdentity(): String = buildJsonObject {
        put("account", accountId?.let { JsonPrimitive(it) } ?: JsonNull)
        put("accountMode", listModes.accounts.asString())
        put("accounts", JsonArray(sorted(allowedAccounts).map { JsonPrimitive(it) }))
        put("modelMode", listModes.models.asString())
        put("models", JsonArray(sorted(allowedModels).map { JsonPrimitive(it) }))
        put("providerMode", listModes.providers.asString())
        put("providers", JsonArray(sorted(allowedProviders).map { JsonPrimitive(it) }))
        put("requireAccount", requireAccount)
        put("routingGroupMode", listModes.routingGroups.asString())
        put("routingGroups", JsonArray(sorted(allowedRoutingGroups).map { JsonPrimitive(it) }))
    }.toString()

    /** 访问范围的可读摘要（日志与错误文案用；空 = `不限制`）。 */
    fun describe(): String {
        val parts = mutableListOf<String>()
        if (restrictsProviders()) {
            val verb = if (listModes.providers.isDeny()) "排除提供商" else "提供商"
            parts.add("$verb ${sorted(allowedProviders).joinToString("、")}")
        }
        if (allowedAccounts.isNotEmpty()) {
            val verb = if (listModes.accounts.isDeny()) "排除账号" else "指定账号"
            parts.add("$verb ${allowedAccounts.size} 个")
        }
        if (restrictsRoutingGroups()) {
            val verb = if (listModes.routingGroups.isDeny()) "排除路由组" else "路由组"
            parts.add("$verb ${allowedRoutingGroups.size} 个")
        }
        if (restrictsModels()) {
            val verb = if (listModes.models.isDeny()) "排除模型" else "模型"
            parts.add("$verb ${allowedModels.size} 个")
        }
        if (parts.isEmpty()) return "提供商 不限制；模型 不限制"
        return parts.joinToString("；")
    }

    companion object {
        /** 由一条 Key 记录构造（`allowed*` 为空 = 该维度不限制）。 */
        fun fromEntry(entry: KeyScopeEntry): KeyScope = KeyScope(
            allowedProviders = normalize(entry.allowedProviders),
            allowedAccounts = normalizeExact(entry.allowedAccounts),
            allowedRoutingGroups = normalizeExact(entry.allowedRoutingGroups),
            allowedModels = normalize(entry.allowedModels),
            listModes = entry.listModes,
            keyId = entry.id.takeIf { it.isNotEmpty() },
            keyName = entry.name.takeIf { it.isNotEmpty() },
            usageLimit = entry.usageLimit?.takeIf { it.isActive() },
            maxConcurrent = entry.maxConcurrent?.takeIf { it > 0 },
            accountId = null,
            requireAccount = false,
        )

        /** 由远端返回的白名单直接构造（空集合 = 该维度不限制）。 */
        fun fromAllowlists(allowedProviders: List<String>, allowedModels: List<String>): KeyScope =
            KeyScope(
                allowedProviders = normalize(allowedProviders),
                allowedModels = normalize(allowedModels),
            )

        /** 由完整四维白名单直接构造（空集合 = 该维度不限制）。 */
        fun fromAllowlistsFull(
            allowedProviders: List<String>,
            allowedAccounts: List<String>,
            allowedRoutingGroups: List<String>,
            allowedModels: List<String>,
        ): KeyScope = fromListsWithModes(
            allowedProviders,
            allowedAccounts,
            allowedRoutingGroups,
            allowedModels,
            KeyListModes(),
        )

        /** 由完整四维名单及各自黑白名单模式构造（空集合 = 该维度不限制）。 */
        fun fromListsWithModes(
            allowedProviders: List<String>,
            allowedAccounts: List<String>,
            allowedRoutingGroups: List<String>,
            allowedModels: List<String>,
            listModes: KeyListModes,
        ): KeyScope = KeyScope(
            allowedProviders = normalize(allowedProviders),
            allowedAccounts = normalizeExact(allowedAccounts),
            allowedRoutingGroups = normalizeExact(allowedRoutingGroups),
            allowedModels = normalize(allowedModels),
            listModes = listModes,
        )

        /**
         * **只有这一家**（模型测试专用：测试要打在**这一行所属的家**上，而不是“别名碰巧命中的第一家”）。
         * 模型维度不限制：测试目标模型由请求体自己点名，再叠一道模型白名单只会多一处对不上的判定。
         * provider 去空白后为空 → 空集合（= 不限制）。
         */
        fun providerOnly(provider: String): KeyScope {
            val id = normalizeOne(provider)
            return KeyScope(
                allowedProviders = if (id.isEmpty()) emptySet() else setOf(id),
                listModes = KeyListModes(),
            )
        }
    }
}

// ── 路由组 / 路由配置的最小纯数据模型（供模型测试与入口权限使用）──────────
// 只包含 key_scope 判定真正读取的字段；完整路由配置校验/持久化属 config/routing 模块。

/** 路由组模型匹配方式（上游 `routing_groups.rs::ModelMatchMode`）。 */
enum class KeyScopeMatchMode { Exact, Prefix, Suffix, Contains }

/** 路由组模型匹配规则（上游 `ModelMatcher`）。 */
data class KeyScopeModelMatcher(
    val mode: KeyScopeMatchMode,
    val pattern: String,
) {
    /**
     * 上游 `ModelMatcher::score`：命中返回可比分数 `(isExact, pattern 字符数, kind)`，
     * 不命中或空 pattern 返回 `null`；模式比较忽略 ASCII 大小写并 trim。
     */
    fun score(model: String): Long? {
        val pattern = keyScopeAsciiLower(this.pattern)
        if (pattern.isEmpty()) return null
        val m = keyScopeAsciiLower(model.trim())
        val matched = when (mode) {
            KeyScopeMatchMode.Exact -> m == pattern
            KeyScopeMatchMode.Prefix -> m.startsWith(pattern)
            KeyScopeMatchMode.Suffix -> m.endsWith(pattern)
            KeyScopeMatchMode.Contains -> m.contains(pattern)
        }
        if (!matched) return null
        val exactFlag = if (mode == KeyScopeMatchMode.Exact) 1L else 0L
        val len = pattern.codePointCount(0, pattern.length).toLong()
        val kind = when (mode) {
            KeyScopeMatchMode.Exact -> 4L
            KeyScopeMatchMode.Prefix -> 3L
            KeyScopeMatchMode.Suffix -> 2L
            KeyScopeMatchMode.Contains -> 1L
        }
        return (exactFlag shl 40) or (len shl 8) or kind
    }
}

/** 路由组成员（只保留 key_scope 读取的 `included` / `provider` / `model`；其余字段归路由模块）。 */
data class KeyScopeRoutingMember(
    val id: String = "",
    val provider: String,
    val model: String,
    val included: Boolean = true,
)

/** 自定义对话路由组（只保留 key_scope 读取的 id / model / matchers / members）。 */
data class KeyScopeRoutingGroup(
    val id: String,
    val name: String = "",
    val model: String,
    val matchers: List<KeyScopeModelMatcher> = emptyList(),
    val members: List<KeyScopeRoutingMember> = emptyList(),
)

/** 路由组视图（对应上游 `RoutingProfiles.groups`，按组 id 排序 = BTreeMap 顺序）。 */
data class KeyScopeRoutingProfiles(
    val groups: Map<String, KeyScopeRoutingGroup> = emptyMap(),
) {
    /** BTreeMap 顺序（按组 id 升序）；用于同分时稳定取先出现者。 */
    internal fun orderedGroups(): List<KeyScopeRoutingGroup> =
        groups.toSortedMap().values.toList()

    /** 上游 `RoutingProfiles::group_for_id`：对外模型名（忽略大小写、trim）等于任一组的 `group.model`。 */
    fun groupForId(model: String): KeyScopeRoutingGroup? {
        val trimmed = model.trim()
        return orderedGroups().firstOrNull { it.model.equals(trimmed, ignoreCase = true) }
    }

    /** 上游 `RoutingProfiles::group_for_exact_model`：先按对外模型名，再按 Exact 别名。 */
    fun groupForExactModel(model: String): KeyScopeRoutingGroup? {
        val trimmed = model.trim()
        return groupForId(trimmed) ?: orderedGroups().firstOrNull { group ->
            group.matchers.any { it.mode == KeyScopeMatchMode.Exact && it.pattern.equals(trimmed, ignoreCase = true) }
        }
    }

    /**
     * 上游 `RoutingProfiles::group_for_model`：先精确对外名；否则取 matcher 最高分
     * （Exact > 更长 pattern > Prefix > Suffix > Contains；同分按组 id 升序）。
     */
    fun groupForModel(model: String): KeyScopeRoutingGroup? {
        groupForId(model)?.let { return it }
        var best: Pair<KeyScopeRoutingGroup, Long>? = null
        for (group in orderedGroups()) {
            val score = group.matchers.mapNotNull { it.score(model) }.maxOrNull() ?: continue
            val previous = best?.second
            if (previous == null || score > previous) best = group to score
        }
        return best?.first
    }
}

/** 可见性过滤用的 provider + 其启用账号快照（对应上游目录响应的 provider 维度过滤输入）。 */
data class KeyScopeProviderAccounts(
    val provider: String,
    val enabledAccountIds: List<String>,
)

// ── 模块级判定助手（`scope == null` = 不限制；调用方必须独立完成鉴权）──────────

/** 白名单判定；`null` = 不限制。调用方必须独立完成鉴权。 */
fun allowsModel(scope: KeyScope?, model: String): Boolean = scope?.allowsModel(model) ?: true

/** 等价模型名集合校验（用于供应商后缀/旧前缀双向兼容）。 */
fun allowsModelEquivalents(scope: KeyScope?, candidates: List<String>): Boolean =
    scope?.allowsModelEquivalents(candidates) ?: true

/** 同上，提供商维度。 */
fun allowsProvider(scope: KeyScope?, provider: String): Boolean = scope?.allowsProvider(provider) ?: true

/** 同上，指定账号维度。 */
fun allowsAccount(scope: KeyScope?, accountId: String): Boolean = scope?.allowsAccount(accountId) ?: true

/** 同上，路由组维度（支持按组 ID 直接绑定，或按其对外模型名兼容命中）。 */
fun allowsRoutingGroup(scope: KeyScope?, groupId: String, groupModel: String): Boolean =
    scope?.allowsRoutingGroup(groupId, groupModel) ?: true

/**
 * 按请求名判定入口权限：若名字命中对话路由组则走路由组权限，否则走普通模型权限。
 * 上游读取全局运行时路由配置；这里由调用方传入 [profiles]。
 */
fun allowsModelOrGroup(scope: KeyScope?, model: String, profiles: KeyScopeRoutingProfiles): Boolean {
    if (scope == null) return true
    val group = profiles.groupForModel(model)
    return if (group != null) {
        scope.allowsRoutingGroup(group.id, group.model)
    } else {
        scope.allowsModel(model)
    }
}

/**
 * `/v1/models`（等目录响应）可见性：内置模型条目按对外模型名判定
 * （上游 `models_response` 仅做 `allows_model(scope, id)`，不扩展等价名）。
 * 保持候选顺序与原始拼写。
 */
fun filterVisibleModels(scope: KeyScope?, modelIds: List<String>): List<String> =
    if (scope == null) modelIds else modelIds.filter { scope.allowsModel(it) }

/**
 * 可见路由组：上游 `append_public` 的组级门槛（组整体可见还要求存在可用成员，
 * 成员可用性涉及账号/启用状态，由调用方在拿到可见组后再过滤成员）。
 */
fun filterVisibleRoutingGroups(
    scope: KeyScope?,
    profiles: KeyScopeRoutingProfiles,
): List<KeyScopeRoutingGroup> =
    profiles.orderedGroups().filter { group ->
        allowsRoutingGroup(scope, group.id, group.model)
    }

/**
 * 可见 provider（上游目录响应）：先满足 `allows_provider`，再在 `scope.restricts_accounts()`
 * 时要求该 provider 至少有一个 enabled 账号通过 `allows_account`。
 * 保持候选顺序与原始拼写。
 */
fun filterVisibleProviders(
    scope: KeyScope?,
    candidates: List<KeyScopeProviderAccounts>,
): List<String> = candidates.filter { candidate ->
    allowsProvider(scope, candidate.provider) &&
        (scope == null || !scope.restrictsAccounts() ||
            candidate.enabledAccountIds.any { scope.allowsAccount(it) })
}.map { it.provider }

// ── 容错 JSON 解析（对应 api_keys.rs 读侧 + key_usage.rs 读侧）────────────────

/**
 * 上游 Key 记录 JSON 的读侧容错解析。
 *
 * 设计原则（与上游一致）：访问范围字段是**限制**，读不出来时正确的兜底是“不限制”（放行）而不是拒绝整条记录；
 * 写侧严格校验（如 provider 合法性、字段必须为数组）属于管理 API 层，不在本对象内。
 */
object KeyScopeParser {
    /**
     * 读一个“字符串数组”白名单（上游 `string_list`）：
     * 缺失 / `null` / 非数组 / 类型不对 → 空列表；元素非字符串跳过；trim；空串跳过；
     * 忽略大小写去重并保留首次出现的拼写。用于 `allowedProviders` / `allowedModels`。
     */
    fun stringList(value: JsonElement?): List<String> {
        val items = value as? JsonArray ?: return emptyList()
        val out = ArrayList<String>()
        for (item in items) {
            val primitive = item as? JsonPrimitive ?: continue
            if (!primitive.isString) continue
            val text = primitive.content.trim()
            if (text.isEmpty()) continue
            if (out.any { it.equals(text, ignoreCase = true) }) continue
            out.add(text)
        }
        return out
    }

    /**
     * 读一个“精确字符串数组”白名单（上游 `exact_string_list`）：
     * 同样的容错与 trim，但按**精确字符串**去重并保留大小写。用于 `allowedAccounts` / `allowedRoutingGroups`。
     */
    fun exactStringList(value: JsonElement?): List<String> {
        val items = value as? JsonArray ?: return emptyList()
        val out = ArrayList<String>()
        for (item in items) {
            val primitive = item as? JsonPrimitive ?: continue
            if (!primitive.isString) continue
            val text = primitive.content.trim()
            if (text.isEmpty() || out.any { it == text }) continue
            out.add(text)
        }
        return out
    }

    /** 读四个维度的模式（字段缺失/非法一律 Allow），键名与上游落盘一致。 */
    fun parseListModes(json: JsonObject): KeyListModes = KeyListModes(
        providers = ListMode.fromValueTolerant(json["providerListMode"]),
        accounts = ListMode.fromValueTolerant(json["accountListMode"]),
        routingGroups = ListMode.fromValueTolerant(json["routingGroupListMode"]),
        models = ListMode.fromValueTolerant(json["modelListMode"]),
    )

    /**
     * 读侧容错解析 `maxConcurrent`（上游 `parse_max_concurrent_tolerant`）：
     * 缺失 / null / 非正整数 / 超出 1..[KeyScopeEntry.MAX_KEY_CONCURRENT] 均视为不限制（`null`）。
     * JSON 字符串数字不算数（上游 `as_u64` 只认数字）。
     */
    fun parseMaxConcurrent(value: JsonElement?): Int? {
        val primitive = value as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        val n = primitive.content.toLongOrNull() ?: return null
        return if (n in 1L..KeyScopeEntry.MAX_KEY_CONCURRENT.toLong()) n.toInt() else null
    }

    /**
     * 读侧容错解析 `expiresAt`（上游 `parse_expires_at_tolerant`）：
     * 缺失 / null / 非正整数 → 永不过期（`null`）。只认 JSON 整数数字。
     */
    fun parseExpiresAt(value: JsonElement?): Long? {
        val primitive = value as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        val n = primitive.content.toLongOrNull() ?: return null
        return n.takeIf { it > 0 }
    }

    /**
     * 从一条 Key 记录 JSON 解析 [KeyScopeEntry]（复刻上游 `ApiKeyEntry::from_value` 的读侧门槛与容错）：
     *  - `key` 缺失 / 非字符串 / trim 后为空，或 `id` 缺失 / 非字符串 / 为空 → `null`（上游丢弃该记录）；
     *  - `name` 缺失/非字符串 → `""`；`enabled` 只有显式 `false` 才停用（字符串 `"false"` 不算）；
     *  - 名单字段缺失/类型不对 → 空列表（= 不限制，**不因字段缺失作废 Key**）；
     *  - 模式字段容错（非 `deny` 一律 `allow`）；`maxConcurrent` 容错；`usageLimit` 容错。
     *  - 加密信封/明文判定（`decode_key`）不在此层：`key` 只作为非空门槛。
     */
    fun parseEntry(json: JsonObject): KeyScopeEntry? {
        val rawKey = (json["key"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
        if (rawKey.isNullOrEmpty()) return null
        val id = (json["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }
            ?: return null
        val name = (json["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
        val enabled = json["enabled"] != JsonPrimitive(false)
        return KeyScopeEntry(
            id = id,
            name = name,
            key = rawKey,
            enabled = enabled,
            expiresAt = parseExpiresAt(json["expiresAt"]),
            allowedProviders = stringList(json["allowedProviders"]),
            allowedAccounts = exactStringList(json["allowedAccounts"]),
            allowedRoutingGroups = exactStringList(json["allowedRoutingGroups"]),
            allowedModels = stringList(json["allowedModels"]),
            listModes = parseListModes(json),
            usageLimit = KeyUsageLimit.fromValue(json["usageLimit"]),
            maxConcurrent = parseMaxConcurrent(json["maxConcurrent"]),
        )
    }

    /** 直接从 JSON 解析出归一后的 [KeyScope]；记录无效（缺 key/id）→ `null`，
     *  调用方必须按“该 Key 不可用”处理，**不得**把 `null` 当成不受限 scope 放行。 */
    fun parseScope(json: JsonObject): KeyScope? = parseEntry(json)?.let { KeyScope.fromEntry(it) }
}

// ── 归一化与排序（上游 normalize / normalize_exact / normalize_one / sorted）────

/** 单个名字归一：去首尾空白 + Unicode 小写（上游 `trim().to_lowercase()`）。 */
internal fun normalizeOne(value: String): String = value.trim().lowercase()

/** 一组白名单归一成小写集合（去空白、去空项）。 */
internal fun normalize(list: List<String>): Set<String> =
    list.asSequence().map(::normalizeOne).filter { it.isNotEmpty() }.toSet()

/** 一组精确 ID 白名单归一（去首尾空白、去空项，保留大小写）。 */
internal fun normalizeExact(list: List<String>): Set<String> =
    list.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet()

private fun keyScopeAsciiLower(value: String): String {
    var out: StringBuilder? = null
    for (index in value.indices) {
        val ch = value[index]
        if (ch in 'A'..'Z') {
            if (out == null) {
                out = StringBuilder(value.length)
                out.append(value, 0, index)
            }
            out.append((ch.code + 32).toChar())
        } else if (out != null) {
            out.append(ch)
        }
    }
    return out?.toString() ?: value
}

/** 上游 `sorted`：按 Rust `String` 的 UTF-8 字节序稳定排序；集合本身已去重。 */
private val UTF8_BYTE_ORDER: Comparator<String> = Comparator { a, b ->
    val x = a.toByteArray(Charsets.UTF_8)
    val y = b.toByteArray(Charsets.UTF_8)
    val n = minOf(x.size, y.size)
    for (i in 0 until n) {
        val diff = (x[i].toInt() and 0xFF) - (y[i].toInt() and 0xFF)
        if (diff != 0) return@Comparator diff
    }
    x.size - y.size
}

private fun sorted(set: Set<String>): List<String> = set.sortedWith(UTF8_BYTE_ORDER)

/** 上游 `key_usage.rs::parse_positive_int_tolerant` 的只读复刻（仅用于 usageLimit 上限读取）。 */
private fun tolerantPositiveInt(value: JsonElement?): Long? {
    val primitive = value as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    val content = primitive.content
    val asLong = content.toLongOrNull()
    if (asLong != null) return asLong.takeIf { it > 0 }
    val asDouble = content.toDoubleOrNull() ?: return null
    if (asDouble.isFinite() && asDouble % 1.0 == 0.0 && asDouble > 0.0 && asDouble <= KeyUsageLimit.MAX_USAGE_LIMIT.toDouble()) {
        return asDouble.toLong()
    }
    return null
}
