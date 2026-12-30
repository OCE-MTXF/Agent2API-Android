package com.agent2api.core

/**
 * Pure-Kotlin port of upstream v3.7.6 `core/model_rules/seeds.rs`, `workbuddy.rs` and `cline.rs`
 * (provider-specific seeds + one-shot legacy migrations).
 *
 * All functions are idempotent: `seeded` keys record what was already processed, and every
 * function documents whether it persists when nothing changed (startup paths must stay
 * read-only). Persisting is delegated to [ModelRulesStore.mutate]; a failed write returns
 * `null`/`FAILED` without touching the in-memory snapshot.
 */

/** A one-shot split migration outcome (`SplitMigrationOutcome`). */
enum class ModelRuleSplitOutcome {
    /** Nothing to inherit — the caller may record the "done" marker. */
    NOTHING,

    /** Migrated and persisted — the caller may record the "done" marker. */
    DONE,

    /** Content to migrate but the write failed — the caller must NOT record the marker. */
    FAILED;

    /** `allows_marking_done`: whether this result permits writing the one-shot marker. */
    val allowsMarkingDone: Boolean get() = this != FAILED
}

/**
 * Cline billing-channel pools — local mirror of `providers::cline::models::{Pool, pool_of,
 * friendly_alias}` (that module has no gateway-core counterpart; the facts are only needed by
 * this migration/seed code).
 */
internal enum class ModelRuleClinePool(val providerId: String) {
    FREE("cline-free"),
    PASS("cline-pass");

    companion object {
        const val FREE_PREFIX: String = "cline-free/"
        const val PASS_PREFIX: String = "cline-pass/"
        private const val CLOUD_PREFIX: String = "cline-cloud/"

        /** `Pool::from_provider_id`: only the two split ids name a pool. */
        fun fromProviderId(providerId: String): ModelRuleClinePool? =
            entries.firstOrNull { it.providerId == providerId }

        /** `pool_of`: `cline-free/` is the free pool; everything else counts as the pass pool. */
        fun poolOf(modelId: String): ModelRuleClinePool =
            if (modelId.startsWith(FREE_PREFIX)) FREE else PASS

        /** `is_cline_channel`: ids that carry a Cline billing-channel prefix. */
        fun isChannel(modelId: String): Boolean =
            modelId.startsWith(FREE_PREFIX) || modelId.startsWith(PASS_PREFIX)

        /**
         * `friendly_alias`: the short, client-friendly name for [modelId].
         *
         * Channel-prefixed ids drop their prefix in every pool; bare ids in the free pool drop
         * their vendor prefix and a `:free` suffix. Pass-pool bare ids deliberately return
         * `null` (their vendor prefix is model identity there).
         */
        fun friendlyAlias(pool: ModelRuleClinePool, modelId: String): String? {
            val trimmed = modelRuleRustTrim(modelId)
            if (trimmed.isEmpty()) return null
            for (prefix in listOf(FREE_PREFIX, PASS_PREFIX, CLOUD_PREFIX)) {
                if (trimmed.startsWith(prefix)) return trimmed.substring(prefix.length)
            }
            if (pool != FREE) return null
            // Free-pool vendor ids: only ids that actually carry a vendor `/` prefix have one to
            // strip (`split_once('/')?`); bare ids are already friendly and map to None.
            val slash = trimmed.indexOf('/')
            if (slash < 0) return null
            var rest = trimmed.substring(slash + 1)
            if (rest.endsWith(":free")) rest = rest.dropLast(":free".length)
            return rest.ifEmpty { null }
        }
    }
}

object ModelRulesSeeds {

    /** `EXTRA_ALIASES`: hand-picked short names the generic seed cannot claim (`raccoon`, Cline). */
    private val EXTRA_ALIASES: List<Triple<String, String, String>> = listOf(
        Triple("raccoon", "sn-deepseek-v4-1-flash", "deepseek-v4.1-flash"),
        Triple("cline-free", "cline-free/deepseek-v4.1-flash", "deepseek-v4.1-flash"),
        Triple("cline-free", "z-ai/glm-5.3-flash", "glm-5.3-flash"),
    )

    /** `WORKBUDDY_DEFAULT_ENABLED`: legacy whitelist, kept as documentation for migrations. */
    val WORKBUDDY_DEFAULT_ENABLED: List<String> = listOf("hy3", "hy4-preview-f", "deepseek-v4.1-flash")

    /** Provider id split off WorkBuddy (`providers::workbuddy::Region::Intl.provider_id()`). */
    const val WORKBUDDY_INTL_PROVIDER: String = "workbuddy-intl"

    /** Provider id split off Cline (`providers::cline::models::Pool::provider_id()` pair). */
    const val CLINE_LEGACY_PROVIDER: String = "cline"

    private const val WORKBUDDY_LEGACY_PROVIDER: String = "workbuddy"

    // -----------------------------------------------------------------------
    // seeds.rs — extra aliases
    // -----------------------------------------------------------------------

    /**
     * `seed_extra_aliases`: adds the [EXTRA_ALIASES] entry for `(provider, id)` when present.
     *
     * Unlike the generic seed this may create a mapping whose alias is already used by **another**
     * provider (three-way duplicate check). Returns whether anything was recorded.
     */
    fun seedExtraAliases(
        rules: MutableModelRules,
        provider: String,
        id: String,
        ids: List<String>,
        added: MutableList<String>,
    ): Boolean {
        var touched = false
        for ((owner, target, alias) in EXTRA_ALIASES) {
            if (!modelRuleAsciiEquals(owner, provider) || !modelRuleAsciiEquals(target, id)) continue
            val key = "$provider:$id#alias:$alias"
            if (rules.seeded.any { modelRuleAsciiEquals(it, key) }) continue
            rules.seeded.add(key)
            touched = true
            if (ids.any { modelRuleAsciiEquals(it, alias) }) continue
            val exists = rules.mappings.any { mapping ->
                modelRuleAsciiEquals(mapping.alias, alias) &&
                    modelRuleAsciiEquals(mapping.target, target) &&
                    (mapping.provider == null || modelRuleAsciiEquals(mapping.provider, provider))
            }
            if (exists) continue
            val occupied = rules.mappings.any { mapping ->
                modelRuleAsciiEquals(mapping.alias, alias) &&
                    (mapping.provider == null || modelRuleAsciiEquals(mapping.provider, provider))
            }
            rules.mappings.add(
                ModelRuleMapping(
                    alias = alias,
                    target = id,
                    provider = provider,
                    enabled = !occupied,
                ),
            )
            if (!occupied) added.add("$alias → $id")
        }
        return touched
    }

    // -----------------------------------------------------------------------
    // seeds.rs — Qoder / WorkBuddy default-enabled whitelists (retired) + their migration
    // -----------------------------------------------------------------------

    /** `seed_qoder_defaults`: retired — visibility decides what is hidden now. */
    @Suppress("UNUSED_PARAMETER")
    fun seedQoderDefaults(provider: String, label: String, ids: List<String>): String? = null

    /** `migrate_qoder_default_enabled`: reopens models the retired Qoder whitelist had disabled. */
    fun migrateQoderDefaultEnabled(store: ModelRulesStore): String? = migrateWhitelistDisabled(
        store,
        mark = "migration:qoder-visibility-v1",
        providers = listOf("qoder", "qoder-intl"),
        label = "Qoder",
    )

    /** `migrate_workbuddy_default_enabled`: same for WorkBuddy. */
    fun migrateWorkbuddyDefaultEnabled(store: ModelRulesStore): String? = migrateWhitelistDisabled(
        store,
        mark = "migration:workbuddy-visibility-v1",
        providers = listOf("workbuddy", "workbuddy-intl"),
        label = "WorkBuddy",
    )

    /**
     * `migrate_whitelist_disabled`: reopens every disabled entry whose `seeded` marker shows it
     * was closed by the retired whitelist seed. The marker is pushed even when nothing reopened,
     * so this one always persists.
     */
    fun migrateWhitelistDisabled(
        store: ModelRulesStore,
        mark: String,
        providers: List<String>,
        label: String,
    ): String? {
        if (store.snapshot().seeded.any { modelRuleAsciiEquals(it, mark) }) return null
        val reopened = ArrayList<String>()
        try {
            store.mutate { rules, _, _ ->
                val targets = ArrayList<Pair<String, String>>()
                for (entry in rules.disabled) {
                    val owner = entry.provider ?: continue
                    if (providers.none { modelRuleAsciiEquals(it, owner) }) continue
                    targets.add(owner to entry.id)
                }
                for ((provider, id) in targets) {
                    if (rules.seeded.none { modelRuleAsciiEquals(it, "$provider:$id") }) continue
                    ModelRulesBindings.setMembership(rules.disabled, provider, id, false)
                    reopened.add("$provider/$id")
                }
                rules.seeded.add(mark)
            }
        } catch (_: GatewayError) {
            return null
        }
        if (reopened.isEmpty()) return null
        return "🧩 $label 迁移: 重新打开 ${reopened.size} 个被旧白名单误关的模型 [${reopened.joinToString(", ")}]"
    }

    /** `seed_hidden_disabled`: catalog visibility says "hidden" → default-disabled per model. */
    fun seedHiddenDisabled(
        store: ModelRulesStore,
        provider: String,
        label: String,
        entries: List<Pair<String, String>>,
    ): String? {
        val disabled = ArrayList<String>()
        try {
            store.mutate { rules, _, _ ->
                for ((rawId, visibility) in entries) {
                    val id = modelRuleRustTrim(rawId)
                    if (id.isEmpty() || visibility != "hidden") continue
                    val key = "visibility:$provider:$id"
                    if (rules.seeded.any { modelRuleAsciiEquals(it, key) }) continue
                    rules.seeded.add(key)
                    if (rules.defaultEnabled(provider, id) == true) {
                        ModelRulesBindings.setMembership(rules.disabled, provider, id, true)
                        disabled.add(id)
                    }
                }
            }
        } catch (_: GatewayError) {
            return null
        }
        if (disabled.isEmpty()) return null
        return "🧩 ${label}可见性规则: 默认关闭 ${disabled.size} 个不可见模型 [${disabled.joinToString(", ")}]"
    }

    // -----------------------------------------------------------------------
    // seeds.rs — catalog refresh bookkeeping (`seen:`/`seen-init:` keys, auto-enable policy)
    // -----------------------------------------------------------------------

    /**
     * `apply_catalog_auto_enable_migration`: registers `seen-init:<provider>` and every known
     * model id so the "disable newly discovered models" policy only applies from now on.
     * Returns how many model ids were newly marked.
     */
    fun applyCatalogAutoEnableMigration(
        rules: MutableModelRules,
        entries: List<Pair<String, List<String>>>,
    ): Int {
        var marked = 0
        for ((rawProvider, ids) in entries) {
            val provider = modelRuleRustTrim(rawProvider)
            if (provider.isEmpty()) continue
            val initKey = "seen-init:$provider"
            if (rules.seeded.any { modelRuleAsciiEquals(it, initKey) }) continue
            for (rawId in ids) {
                val id = modelRuleRustTrim(rawId)
                if (id.isEmpty()) continue
                val key = "seen:$provider:$id"
                if (rules.seeded.any { modelRuleAsciiEquals(it, key) }) continue
                rules.seeded.add(key)
                marked += 1
            }
            rules.seeded.add(initKey)
        }
        return marked
    }

    /** `migrate_catalog_auto_enable`: one-shot run of [applyCatalogAutoEnableMigration]. */
    fun migrateCatalogAutoEnable(
        store: ModelRulesStore,
        entries: List<Pair<String, List<String>>>,
    ): String? {
        val marked = try {
            store.mutate { rules, _, _ -> applyCatalogAutoEnableMigration(rules, entries) }
        } catch (_: GatewayError) {
            return null
        }
        if (marked == 0) return null
        return "🧩 模型默认策略迁移: 已保留 $marked 个历史已发现模型的当前启停状态"
    }

    /**
     * `apply_new_catalog_models_disabled`: first sighting of a model under the default policy
     * (`autoEnableNewModels == false`) disables it. Returns the ids that were disabled.
     */
    fun applyNewCatalogModelsDisabled(
        rules: MutableModelRules,
        rawProvider: String,
        ids: List<String>,
    ): List<String> {
        val provider = modelRuleRustTrim(rawProvider)
        if (provider.isEmpty() || ids.isEmpty()) return emptyList()
        val disabled = ArrayList<String>()
        for (rawId in ids) {
            val id = modelRuleRustTrim(rawId)
            if (id.isEmpty()) continue
            val key = "seen:$provider:$id"
            if (rules.seeded.any { modelRuleAsciiEquals(it, key) }) continue
            rules.seeded.add(key)
            if (!rules.autoEnableNewModels && rules.isDisabled(provider, id) != true) {
                ModelRulesBindings.setMembership(rules.disabled, provider, id, true)
                disabled.add(id)
            }
        }
        val initKey = "seen-init:$provider"
        if (rules.seeded.none { modelRuleAsciiEquals(it, initKey) }) rules.seeded.add(initKey)
        return disabled
    }

    /** `seed_new_catalog_models_disabled`: catalog-refresh hook around the policy above. */
    fun seedNewCatalogModelsDisabled(
        store: ModelRulesStore,
        provider: String,
        label: String,
        ids: List<String>,
    ): String? {
        val trimmedProvider = modelRuleRustTrim(provider)
        if (trimmedProvider.isEmpty() || ids.isEmpty()) return null
        val disabled = try {
            store.mutate { rules, _, _ -> applyNewCatalogModelsDisabled(rules, trimmedProvider, ids) }
        } catch (_: GatewayError) {
            return null
        }
        if (disabled.isEmpty()) return null
        return "🧩 $label 新发现 ${disabled.size} 个模型，已按默认关闭策略停用（可在模型管理中按需开启）"
    }

    // -----------------------------------------------------------------------
    // cline.rs — default alias seed + split migration
    // -----------------------------------------------------------------------

    /**
     * `seed_cline_defaults`: per pool, gives every channel-prefixed id a short alias
     * (`deepseek-v4.1-flash → cline-free/deepseek-v4.1-flash`). Records `seeded` even when the
     * alias is skipped, and persists that.
     */
    fun seedClineDefaults(store: ModelRulesStore, provider: String, ids: List<String>): String? {
        val added = try {
            store.mutate { rules, _, _ ->
                val collected = ArrayList<String>()
                val pool = ModelRuleClinePool.fromProviderId(provider) ?: ModelRuleClinePool.PASS
                for (rawId in ids) {
                    val id = modelRuleRustTrim(rawId)
                    if (id.isEmpty()) continue
                    seedExtraAliases(rules, provider, id, ids, collected)
                    if (rules.isSeeded(provider, id)) continue
                    rules.seeded.add("$provider:$id")
                    val alias = ModelRuleClinePool.friendlyAlias(pool, id) ?: continue
                    if (!ModelRuleText.aliasValid(alias) || ids.any { modelRuleAsciiEquals(it, alias) }) continue
                    val occupied = rules.mappings.any { mapping ->
                        modelRuleAsciiEquals(mapping.alias, alias) &&
                            (mapping.provider == null || modelRuleAsciiEquals(mapping.provider, provider))
                    }
                    if (occupied) continue
                    rules.mappings.add(
                        ModelRuleMapping(alias = alias, target = id, provider = provider, enabled = true),
                    )
                    collected.add("$alias → $id")
                }
                collected
            }
        } catch (_: GatewayError) {
            return null
        }
        if (added.isEmpty()) return null
        return "🧩 Cline 模型默认映射: [${added.joinToString(", ")}]"
    }

    /**
     * `migrate_cline_split`: rewrites every legacy `cline` rule key to the split pools
     * (`cline-free` / `cline-pass`). Renames in place; idempotent, so it runs on every startup.
     */
    fun migrateClineSplit(store: ModelRulesStore): Pair<ModelRuleSplitOutcome, String?> {
        var summaryRef: List<String> = emptyList()
        try {
            val touched = store.mutate(shouldSave = { it }) { rules, _, _ ->
                var touched = false
                val summary = ArrayList<String>()
                var count = 0
                for (index in rules.disabled.indices) {
                    val entry = rules.disabled[index]
                    if (entry.provider != CLINE_LEGACY_PROVIDER) continue
                    rules.disabled[index] = entry.copy(provider = ModelRuleClinePool.poolOf(entry.id).providerId)
                    count += 1
                }
                if (count > 0) {
                    touched = true
                    summary.add("禁用 $count 条")
                }
                var renamed = 0
                var tagged = 0
                for (index in rules.mappings.indices) {
                    val mapping = rules.mappings[index]
                    val owner = mapping.provider
                    if (owner == CLINE_LEGACY_PROVIDER) {
                        rules.mappings[index] = mapping.copy(provider = ModelRuleClinePool.poolOf(mapping.target).providerId)
                        renamed += 1
                    } else if (owner == null && ModelRuleClinePool.isChannel(mapping.target)) {
                        rules.mappings[index] = mapping.copy(provider = ModelRuleClinePool.poolOf(mapping.target).providerId)
                        tagged += 1
                    }
                }
                if (renamed > 0 || tagged > 0) {
                    touched = true
                    summary.add("映射 $renamed 条改名 / $tagged 条补归属")
                }
                var reseeded = 0
                for (index in rules.seeded.indices) {
                    val raw = rules.seeded[index]
                    if (!raw.startsWith("$CLINE_LEGACY_PROVIDER:")) continue
                    val rest = raw.substring(CLINE_LEGACY_PROVIDER.length + 1)
                    val idPart = rest.substringBefore('#')
                    val pool = ModelRuleClinePool.poolOf(idPart).providerId
                    rules.seeded[index] = "$pool:$rest"
                    reseeded += 1
                }
                if (reseeded > 0) {
                    touched = true
                    summary.add("种子标记 $reseeded 条")
                }
                summaryRef = summary
                touched
            }
            if (!touched) return ModelRuleSplitOutcome.NOTHING to null
            return ModelRuleSplitOutcome.DONE to
                "🔀 Cline 已拆为 Cline Free / Cline Pass 两家，存量规则已迁移（${summaryRef.joinToString("；")}）"
        } catch (_: GatewayError) {
            return ModelRuleSplitOutcome.FAILED to
                "⚠️  Cline 拆池的模型规则迁移未能落盘（${summaryRef.joinToString("；")}）：下次启动会重试"
        }
    }

    // -----------------------------------------------------------------------
    // workbuddy.rs — retired whitelist seed + split migration
    // -----------------------------------------------------------------------

    /** `seed_workbuddy_defaults`: retired — every model stays enabled unless visibility says otherwise. */
    @Suppress("UNUSED_PARAMETER")
    fun seedWorkbuddyDefaults(provider: String, ids: List<String>): String? = null

    /**
     * `migrate_workbuddy_split`: **copies** the domestic rules to the international provider
     * (the domestic id still exists, so renaming would move the user's rules away). Covers
     * disabled state, mappings, custom models, capability overrides and seed markers.
     */
    fun migrateWorkbuddySplit(store: ModelRulesStore): Pair<ModelRuleSplitOutcome, String?> {
        val intl = WORKBUDDY_INTL_PROVIDER
        var summaryRef: List<String> = emptyList()
        try {
            store.mutate(shouldSave = { it.isNotEmpty() }) { rules, _, _ ->
                val summary = ArrayList<String>()
                val legacy = WORKBUDDY_LEGACY_PROVIDER

                // Domestic models with an opinion: seed markers ∪ disabled entries.
                val knownIds = ArrayList<String>()
                for (key in rules.seeded) {
                    if (!key.startsWith("$legacy:")) continue
                    val rest = key.substring(legacy.length + 1)
                    val id = rest.substringBefore('#')
                    if (knownIds.none { modelRuleAsciiEquals(it, id) }) knownIds.add(id)
                }
                for (entry in rules.disabled) {
                    if (entry.provider != legacy) continue
                    if (knownIds.none { modelRuleAsciiEquals(it, entry.id) }) knownIds.add(entry.id)
                }

                var changed = 0
                for (id in knownIds) {
                    val cnDisabled = rules.disabled.any { it.matches(legacy, id) }
                    val intlDisabled = rules.disabled.any { it.matches(intl, id) }
                    if (cnDisabled && !intlDisabled) {
                        rules.disabled.add(ModelRuleEntry(provider = intl, id = id))
                        changed += 1
                    } else if (!cnDisabled && intlDisabled) {
                        modelRuleRetain(rules.disabled) { entry ->
                            !(entry.provider != null && modelRuleAsciiEquals(entry.provider, intl) &&
                                modelRuleAsciiEquals(entry.id, id))
                        }
                        changed += 1
                    }
                }
                if (changed > 0) summary.add("启停同步 $changed 条")

                val mappingCopies = rules.mappings
                    .filter { it.provider == legacy }
                    .filter { mapping ->
                        rules.mappings.none { existing ->
                            modelRuleAsciiEquals(existing.alias, mapping.alias) &&
                                modelRuleAsciiEquals(existing.target, mapping.target) &&
                                existing.provider != null && modelRuleAsciiEquals(existing.provider, intl)
                        }
                    }
                    .map { it.copy(provider = intl) }
                rules.mappings.addAll(mappingCopies)
                if (mappingCopies.isNotEmpty()) summary.add("映射 ${mappingCopies.size} 条")

                val customCopies = rules.custom
                    .filter { modelRuleAsciiEquals(it.provider, legacy) }
                    .filter { item -> rules.custom.none { existing -> existing.matches(intl, item.id) } }
                    .map { it.copy(provider = intl) }
                rules.custom.addAll(customCopies)
                if (customCopies.isNotEmpty()) summary.add("自定义模型 ${customCopies.size} 条")

                val capabilityCopies = rules.capabilities
                    .filter { modelRuleAsciiEquals(it.provider, legacy) }
                    .filter { item -> rules.capabilities.none { existing -> existing.matches(intl, item.id) } }
                    .map { it.copy(provider = intl) }
                rules.capabilities.addAll(capabilityCopies)
                if (capabilityCopies.isNotEmpty()) summary.add("能力位 ${capabilityCopies.size} 条")

                val intlPrefix = "$intl:"
                val seedCopies = rules.seeded
                    .filter { it.startsWith("$legacy:") }
                    .map { intlPrefix + it.substring(legacy.length + 1) }
                    .filter { candidate -> rules.seeded.none { modelRuleAsciiEquals(it, candidate) } }
                rules.seeded.addAll(seedCopies)
                if (seedCopies.isNotEmpty()) summary.add("种子标记 ${seedCopies.size} 条")

                summaryRef = summary
                summary
            }
            if (summaryRef.isEmpty()) return ModelRuleSplitOutcome.NOTHING to null
            return ModelRuleSplitOutcome.DONE to
                "🔀 WorkBuddy 已拆为国内版 / 国际版两家，存量模型规则已同步（${summaryRef.joinToString("；")}）" +
                "—— 两家的启用、别名与能力位保持一致"
        } catch (_: GatewayError) {
            return ModelRuleSplitOutcome.FAILED to
                "⚠️  WorkBuddy 拆家的模型规则同步未能落盘（${summaryRef.joinToString("；")}）：下次启动会重试"
        }
    }
}
