package com.agent2api.core

import kotlinx.serialization.json.JsonElement

/**
 * Pure-Kotlin port of upstream v3.7.6 `core/model_rules/mutations.rs` (user-facing mutations +
 * the `mutate`/save transaction). Storage is abstracted by [ModelRulesStore]: the upstream
 * `mutate` reads `config::try_update_raw_field` (the `modelRules` field) and writes it back;
 * here the same read-modify-write happens against an in-memory [MutableModelRules] plus an
 * injected [ModelRulesStore.persist] callback that reports disk success.
 */

/** Raised when persisting the mutated rules fails (upstream `GatewayError::new(...)`). */
const val MODEL_RULES_SAVE_FAILED_MESSAGE: String = "模型配置保存失败，本次修改未生效；请检查数据库与磁盘空间"

/** Routing-profile occupancy check (`config::routing_profiles().group_for_id(id).is_some()`). */
fun interface ModelRuleRoutingGroups {
    fun groupExists(id: String): Boolean

    companion object {
        /** No custom routing groups configured. */
        val NONE: ModelRuleRoutingGroups = ModelRuleRoutingGroups { false }
    }
}

object ModelRulesMutations {

    private fun conflict(message: String): GatewayError = GatewayError(409, message)

    /**
     * `set_state`: toggles one model. `provider == null` fans the change out to every provider
     * whose manifest carries the model; a first-time off switch (`enabled == null`) is a no-op.
     */
    fun setState(
        rules: MutableModelRules,
        catalog: ModelRulesCatalog,
        provider: String?,
        id: String,
        enabled: Boolean?,
    ): ModelRules {
        val owners = if (provider != null) listOf(provider) else ModelRulesBindings.owners(catalog, rules, id)
        for (owner in owners) {
            if (ModelRulesBindings.target(catalog, rules, owner, id) == null) {
                throw GatewayError.notFound("该提供商的清单里没有模型「$id」")
            }
        }
        if (enabled != null) {
            if (provider == null && enabled) {
                modelRuleRetain(rules.disabled) { entry -> !modelRuleAsciiEquals(entry.id, id) }
            }
            for (owner in owners) {
                val target = ModelRulesBindings.target(catalog, rules, owner, id) ?: id
                ModelRulesBindings.normalizeName(rules, catalog, owner, target)
                if (enabled) {
                    ModelRulesBindings.enableExclusive(rules, catalog, owner, target, target)
                } else {
                    ModelRulesBindings.setDefault(rules, catalog, owner, target, false)
                    ModelRulesBindings.normalizeName(rules, catalog, owner, target)
                }
            }
            if (provider == null && !enabled) {
                ModelRulesBindings.setMembership(rules.disabled, null, id, true)
            }
        }
        return rules.toModelRules()
    }

    /** `set_auto_enable_new_models`: flips the "new catalog models default enabled" flag. */
    fun setAutoEnableNewModels(rules: MutableModelRules, enabled: Boolean): ModelRules {
        rules.autoEnableNewModels = enabled
        return rules.toModelRules()
    }

    /** `set_states_batch`: atomically toggles many models of one provider. */
    fun setStatesBatch(
        rules: MutableModelRules,
        catalog: ModelRulesCatalog,
        provider: String,
        items: List<Pair<String, Boolean>>,
    ): ModelRules {
        val owner = modelRuleRustTrim(provider)
        if (owner.isEmpty()) throw GatewayError.badRequest("缺少提供商 id")
        for ((rawId, enabled) in items) {
            val id = modelRuleRustTrim(rawId)
            if (id.isEmpty()) continue
            val target = ModelRulesBindings.target(catalog, rules, owner, id)
                ?: throw GatewayError.notFound("该提供商的清单里没有模型「$id」")
            val seenKey = "seen:$owner:$target"
            if (rules.seeded.none { modelRuleAsciiEquals(it, seenKey) }) rules.seeded.add(seenKey)
            ModelRulesBindings.normalizeName(rules, catalog, owner, target)
            if (enabled) {
                ModelRulesBindings.enableExclusive(rules, catalog, owner, target, target)
            } else {
                ModelRulesBindings.setDefault(rules, catalog, owner, target, false)
                ModelRulesBindings.normalizeName(rules, catalog, owner, target)
            }
        }
        return rules.toModelRules()
    }

    /**
     * `add_mapping`: adds/edits an alias binding.
     *
     * `create == true` refuses anything that already exists; `create == false` requires an
     * existing alias→target mapping; `create == null` upserts (creating when absent).
     */
    fun addMapping(
        rules: MutableModelRules,
        catalog: ModelRulesCatalog,
        routingGroups: ModelRuleRoutingGroups,
        alias: String,
        requestedTarget: String,
        provider: String? = null,
        reasoning: ModelRuleFieldPatch<String?> = ModelRuleFieldPatch.Keep,
        ownedBy: ModelRuleFieldPatch<String?> = ModelRuleFieldPatch.Keep,
        enabled: Boolean? = null,
        create: Boolean? = null,
    ): ModelRules {
        if (routingGroups.groupExists(alias)) {
            throw conflict("该对外模型 ID 已被自定义路由组占用")
        }
        var target = if (provider != null) {
            if (create == true) {
                ModelRulesBindings.target(catalog, rules, provider, requestedTarget)
                    ?: ModelRulesBindings.storedTarget(catalog, rules, provider, alias, requestedTarget)
            } else {
                ModelRulesBindings.storedTarget(catalog, rules, provider, alias, requestedTarget)
            }
        } else {
            requestedTarget
        }
        val canonicalTarget = if (provider != null) {
            ModelRulesBindings.target(catalog, rules, provider, target) ?: target
        } else {
            target
        }
        val isDefaultBinding = alias == canonicalTarget
        val owners = if (provider != null) listOf(provider) else ModelRulesBindings.owners(catalog, rules, target)
        val existing = if (provider != null) {
            rules.binding(provider, alias, target)
        } else {
            rules.mappings.firstOrNull { mapping ->
                mapping.provider == null && mapping.alias == alias && modelRuleAsciiEquals(mapping.target, target)
            }
        }
        if (create == true && (isDefaultBinding || existing != null)) {
            throw conflict("模型 ID「$alias」已绑定到此上游模型，请直接使用已有绑定")
        }
        if (create == false && existing == null && !isDefaultBinding) {
            throw GatewayError.notFound("映射不存在: $alias → $target")
        }
        if (create != true && existing == null && enabled == false && !isDefaultBinding) {
            throw GatewayError.notFound("映射不存在: $alias → $target")
        }
        target = existing?.target ?: target
        val effective = enabled ?: existing?.enabled ?: true
        val creating = !isDefaultBinding && existing == null
        if (creating && !ModelRuleText.aliasNameValid(alias)) {
            throw GatewayError.badRequest("映射名不能为空、不能含空格或换行，且不超过 128 个字符")
        }
        for (owner in owners) {
            val manifest = ModelRulesBindings.manifest(catalog, rules, owner)
            val missing = ModelRulesBindings.target(catalog, rules, owner, target) == null &&
                (creating || ModelRuleShape.entryIdInManifest(manifest, target) == null)
            if ((creating || enabled == true || (existing == null && isDefaultBinding)) && missing) {
                throw GatewayError.notFound("该提供商的清单里没有模型「$target」")
            }
            if (creating && ModelRulesBindings.activeConflict(rules, catalog, owner, alias, target)) {
                throw conflict("模型 ID「$alias」在该提供商已有启用绑定，请先关闭它再添加")
            }
        }
        if (creating && owners.isEmpty()) {
            throw GatewayError.notFound("没有提供商承载上游模型「$target」")
        }
        if (create == true || enabled != null) {
            for (owner in owners) ModelRulesBindings.normalizeName(rules, catalog, owner, alias)
        }
        ModelRulesBindings.putBinding(rules, provider, alias, target, reasoning, ownedBy, enabled)
        for (owner in owners) {
            if (creating || enabled == true) {
                if (effective) ModelRulesBindings.enableExclusive(rules, catalog, owner, alias, target)
            } else if (enabled == false && isDefaultBinding) {
                ModelRulesBindings.setDefault(rules, catalog, owner, canonicalTarget, false)
            }
            ModelRulesBindings.normalizeName(rules, catalog, owner, alias)
        }
        return rules.toModelRules()
    }

    /** `add_custom`: registers a provider model that is not in the upstream manifest. */
    fun addCustom(
        rules: MutableModelRules,
        catalog: ModelRulesCatalog,
        routingGroups: ModelRuleRoutingGroups,
        provider: String,
        id: String,
    ): ModelRules {
        if (routingGroups.groupExists(id)) {
            throw conflict("该模型 ID 已被自定义路由组占用")
        }
        if (ModelRulesBindings.nativeExists(catalog, provider, id) || rules.custom.any { it.matches(provider, id) }) {
            throw conflict("模型 ID「$id」已存在，请使用已有模型")
        }
        if (ModelRulesBindings.activeConflict(rules, catalog, provider, id, id)) {
            throw conflict("模型 ID「$id」在该提供商已有启用绑定，请先关闭它再添加")
        }
        rules.custom.add(ModelRuleCustomModel(provider, id))
        ModelRulesBindings.enableExclusive(rules, catalog, provider, id, id)
        return rules.toModelRules()
    }

    /** `remove_custom`: unregisters a custom model and its provider-scoped rules. */
    fun removeCustom(
        rules: MutableModelRules,
        catalog: ModelRulesCatalog,
        provider: String,
        id: String,
    ): Pair<ModelRules, Boolean> {
        val before = rules.custom.size
        val native = ModelRulesBindings.nativeExists(catalog, provider, id)
        if (!native && rules.custom.any { it.matches(provider, id) }) {
            ModelRulesBindings.normalizeName(rules, catalog, provider, id)
        }
        modelRuleRetain(rules.custom) { model -> !model.matches(provider, id) }
        val removed = rules.custom.size != before
        if (removed && !native) {
            modelRuleRetain(rules.disabled) { entry ->
                !(modelRuleAsciiEquals(entry.id, id) && entry.provider != null && modelRuleAsciiEquals(entry.provider, provider))
            }
            modelRuleRetain(rules.mappings) { mapping ->
                !(modelRuleAsciiEquals(mapping.target, id) && mapping.provider != null && modelRuleAsciiEquals(mapping.provider, provider))
            }
            modelRuleRetain(rules.capabilities) { entry -> !entry.matches(provider, id) }
        }
        return rules.toModelRules() to removed
    }

    /** `remove_mapping`: removes an alias binding, promoting a global mapping per owner if needed. */
    fun removeMapping(
        rules: MutableModelRules,
        catalog: ModelRulesCatalog,
        alias: String,
        requestedTarget: String,
        provider: String? = null,
    ): Pair<ModelRules, Boolean> {
        val target = if (provider != null) {
            ModelRulesBindings.storedTarget(catalog, rules, provider, alias, requestedTarget)
        } else {
            requestedTarget
        }
        val exactMatch: (ModelRuleMapping) -> Boolean = { mapping ->
            mapping.alias == alias && modelRuleAsciiEquals(mapping.target, target) &&
                (provider == null || mapping.provider == null || modelRuleAsciiEquals(mapping.provider, provider))
        }
        val hasExact = rules.mappings.any(exactMatch)
        val matchesTargetMapping: (ModelRuleMapping) -> Boolean = { mapping ->
            if (hasExact || modelRuleAsciiEquals(alias, target)) {
                exactMatch(mapping)
            } else {
                modelRuleAsciiEquals(mapping.alias, alias) && modelRuleAsciiEquals(mapping.target, target) &&
                    (provider == null || mapping.provider == null || modelRuleAsciiEquals(mapping.provider, provider))
            }
        }
        val globals = rules.mappings.filter { mapping -> mapping.provider == null && matchesTargetMapping(mapping) }
        val owners = ModelRulesBindings.owners(catalog, rules, target)
        val removed = rules.mappings.any(matchesTargetMapping)
        val normalizing = if (provider != null) listOf(provider) else owners
        for (owner in normalizing) ModelRulesBindings.normalizeName(rules, catalog, owner, alias)
        modelRuleRetain(rules.mappings) { mapping -> !matchesTargetMapping(mapping) }
        if (provider != null && globals.isNotEmpty()) {
            val global = globals.first()
            for (owner in owners) {
                if (modelRuleAsciiEquals(owner, provider)) continue
                if (rules.binding(owner, alias, target) == null) {
                    rules.mappings.add(global.copy(provider = owner))
                }
            }
        }
        return rules.toModelRules() to removed
    }

    /** `set_capabilities`: merges a capability patch; `JsonNull` values delete a key. */
    fun setCapabilities(
        rules: MutableModelRules,
        provider: String,
        id: String,
        patch: Map<String, JsonElement>,
    ): ModelRules {
        val index = rules.capabilities.indexOfFirst { it.matches(provider, id) }
        val values = if (index >= 0) LinkedHashMap(rules.capabilities[index].values) else LinkedHashMap()
        for ((key, value) in patch) {
            if (value is kotlinx.serialization.json.JsonNull) {
                values.remove(key)
            } else {
                val normalized = ModelRuleCapabilities.normalizeValue(key, value)
                if (normalized != null) values[key] = normalized
            }
        }
        when {
            index >= 0 && values.isEmpty() -> rules.capabilities.removeAt(index)
            index >= 0 -> rules.capabilities[index] = rules.capabilities[index].copy(values = values)
            values.isEmpty() -> Unit
            else -> rules.capabilities.add(ModelRuleCapabilityOverride(provider, id, values))
        }
        return rules.toModelRules()
    }
}

/**
 * Read-modify-write transaction over the `modelRules` config field.
 *
 * Mirrors upstream `mutations::mutate`: mutations run against a **copy**; nothing is applied to
 * the in-memory snapshot unless [persist] reports success, and a failed write surfaces as
 * [GatewayError] with status 500 and [MODEL_RULES_SAVE_FAILED_MESSAGE] (the upstream message).
 */
class ModelRulesStore(
    initial: ModelRules = ModelRules.DEFAULT,
    private val catalog: ModelRulesCatalog = ModelRulesCatalog { emptyList() },
    private val routingGroups: ModelRuleRoutingGroups = ModelRuleRoutingGroups.NONE,
    private val persist: (ModelRules) -> Boolean = { true },
) {
    private val lock = Any()
    private var current: MutableModelRules = MutableModelRules(initial)

    fun snapshot(): ModelRules = synchronized(lock) { current.toModelRules() }

    /**
     * Runs [run] against a working copy and persists the outcome when [shouldSave] accepts it.
     * Returns the callback result. Throws [GatewayError] (500) when persisting fails; the
     * in-memory snapshot is left untouched in that case.
     */
    fun <T> mutate(
        shouldSave: (T) -> Boolean = { true },
        run: (MutableModelRules, ModelRulesCatalog, ModelRuleRoutingGroups) -> T,
    ): T = synchronized(lock) {
        val before = current.toModelRules()
        val working = before.toMutable()
        val result = run(working, catalog, routingGroups)
        if (shouldSave(result)) {
            val next = working.toModelRules()
            // Upstream `try_update_raw_field` only saves when the field actually changed; a
            // no-op mutation returns its result without touching the persist callback.
            if (next != before) {
                if (!persist(next)) throw GatewayError(500, MODEL_RULES_SAVE_FAILED_MESSAGE)
                current.replaceWith(next)
            }
        }
        result
    }

    fun setState(provider: String?, id: String, enabled: Boolean?): ModelRules =
        mutate { rules, cat, _ -> ModelRulesMutations.setState(rules, cat, provider, id, enabled) }

    fun setAutoEnableNewModels(enabled: Boolean): ModelRules =
        mutate { rules, _, _ -> ModelRulesMutations.setAutoEnableNewModels(rules, enabled) }

    fun setStatesBatch(provider: String, items: List<Pair<String, Boolean>>): ModelRules =
        mutate { rules, cat, _ -> ModelRulesMutations.setStatesBatch(rules, cat, provider, items) }

    fun addMapping(
        alias: String,
        target: String,
        provider: String? = null,
        reasoning: ModelRuleFieldPatch<String?> = ModelRuleFieldPatch.Keep,
        ownedBy: ModelRuleFieldPatch<String?> = ModelRuleFieldPatch.Keep,
        enabled: Boolean? = null,
        create: Boolean? = null,
    ): ModelRules = mutate { rules, cat, groups ->
        ModelRulesMutations.addMapping(rules, cat, groups, alias, target, provider, reasoning, ownedBy, enabled, create)
    }

    fun addCustom(provider: String, id: String): ModelRules =
        mutate { rules, cat, groups -> ModelRulesMutations.addCustom(rules, cat, groups, provider, id) }

    fun removeCustom(provider: String, id: String): Pair<ModelRules, Boolean> =
        mutate { rules, cat, _ -> ModelRulesMutations.removeCustom(rules, cat, provider, id) }

    fun removeMapping(alias: String, target: String, provider: String? = null): Pair<ModelRules, Boolean> =
        mutate { rules, cat, _ -> ModelRulesMutations.removeMapping(rules, cat, alias, target, provider) }

    fun setCapabilities(provider: String, id: String, patch: Map<String, JsonElement>): ModelRules =
        mutate { rules, _, _ -> ModelRulesMutations.setCapabilities(rules, provider, id, patch) }
}