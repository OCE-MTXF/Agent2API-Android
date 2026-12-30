package com.agent2api.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Pure-Kotlin port of upstream v3.7.6 `core/model_rules/bindings.rs` (Catalog + binding
 * maintenance helpers). The upstream `Catalog::current()` reads the provider catalog registry;
 * here the catalog is injected through [ModelRulesCatalog] so there is no provider wiring.
 */
fun interface ModelRulesCatalog {
    /** Upstream manifests `(owner provider id, model entries)` in catalog order. */
    fun upstreams(): List<Pair<String, List<JsonObject>>>
}

class StaticModelRulesCatalog(private val entries: List<Pair<String, List<JsonObject>>>) : ModelRulesCatalog {
    override fun upstreams(): List<Pair<String, List<JsonObject>>> = entries
}

/** Removes every element for which [predicate] is false while preserving order. */
internal fun <T> modelRuleRetain(list: MutableList<T>, keep: (T) -> Boolean) {
    val iterator = list.iterator()
    while (iterator.hasNext()) {
        if (!keep(iterator.next())) iterator.remove()
    }
}

object ModelRulesBindings {

    /** `Pool::from_provider_id(provider).map(target_prefix)` for the two Cline pools. */
    internal fun poolTargetPrefix(provider: String): String? = when (provider) {
        "cline-free" -> "cline-free/"
        "cline-pass" -> "cline-pass/"
        else -> null
    }

    /** `Catalog::native_exists`: the provider has an upstream manifest entry with this model id. */
    fun nativeExists(catalog: ModelRulesCatalog, provider: String, id: String): Boolean {
        val items = catalog.upstreams().firstOrNull { modelRuleAsciiEquals(it.first, provider) }?.second ?: return false
        return items.any { item -> ModelRuleShape.modelId(item)?.let { modelRuleAsciiEquals(it, id) } == true }
    }

    /** `Catalog::manifest`: upstream entries of [provider] plus its custom models not already listed. */
    fun manifest(catalog: ModelRulesCatalog, rules: ModelRulesState, provider: String): List<JsonObject> {
        val items = catalog.upstreams().firstOrNull { modelRuleAsciiEquals(it.first, provider) }?.second.orEmpty().toMutableList()
        for (model in rules.custom) {
            if (!modelRuleAsciiEquals(model.provider, provider)) continue
            val listed = items.any { item ->
                ModelRuleShape.modelId(item)?.let { modelRuleAsciiEquals(it, model.id) } == true
            }
            if (listed) continue
            items.add(buildJsonObject {
                put("id", model.id)
                put("name", model.id)
            })
        }
        return items
    }

    /** `Catalog::owners`: every provider (upstream + custom) whose manifest contains [target]. */
    fun owners(catalog: ModelRulesCatalog, rules: ModelRulesState, target: String): List<String> {
        val owners = ArrayList<String>()
        for ((owner, _) in catalog.upstreams()) owners.add(owner)
        for (model in rules.custom) {
            if (owners.none { modelRuleAsciiEquals(it, model.provider) }) owners.add(model.provider)
        }
        modelRuleRetain(owners) { owner -> ModelRuleShape.entryIdInManifest(manifest(catalog, rules, owner), target) != null }
        return owners
    }

    /**
     * `Catalog::stored_target`: resolves the stored `target` for `(provider, alias, target)`:
     * exact alias candidates first (stored target, then canonical manifest id), then — unless
     * `alias` already equals `target` (ASCII case-insensitive) — case-insensitive alias fallback.
     * Falls back to [target] itself.
     */
    fun storedTarget(
        catalog: ModelRulesCatalog,
        rules: ModelRulesState,
        provider: String,
        alias: String,
        target: String,
    ): String {
        val manifest = manifest(catalog, rules, provider)
        val candidates = rules.mappings.filter { mapping ->
            mapping.alias == alias && (mapping.provider == null || modelRuleAsciiEquals(mapping.provider, provider))
        }
        candidates.firstOrNull { modelRuleAsciiEquals(it.target, target) }
            ?.let { return it.target }
        candidates.firstOrNull { mapping ->
            ModelRuleShape.entryIdInManifest(manifest, mapping.target)?.let { modelRuleAsciiEquals(it, target) } == true
        }?.let { return it.target }
        if (modelRuleAsciiEquals(alias, target)) return target
        val fallback = rules.mappings.filter { mapping ->
            modelRuleAsciiEquals(mapping.alias, alias) && (mapping.provider == null || modelRuleAsciiEquals(mapping.provider, provider))
        }
        fallback.firstOrNull { modelRuleAsciiEquals(it.target, target) }?.let { return it.target }
        fallback.firstOrNull { mapping ->
            ModelRuleShape.entryIdInManifest(manifest, mapping.target)?.let { modelRuleAsciiEquals(it, target) } == true
        }?.let { return it.target }
        return target
    }

    /** `Catalog::target`: canonical manifest model id for [target], or null when the provider lacks it. */
    fun target(catalog: ModelRulesCatalog, rules: ModelRulesState, provider: String, target: String): String? {
        val manifest = manifest(catalog, rules, provider)
        for (item in manifest) {
            val id = ModelRuleShape.modelId(item) ?: continue
            if (modelRuleAsciiEquals(id, target)) return id
        }
        return null
    }

    /**
     * `ModelRules::selected_mapping`: the non-default mapping that currently carries an alias.
     * Null when the alias is a native manifest id that is default-enabled.
     */
    fun selectedMapping(
        rules: ModelRulesState,
        provider: String,
        alias: String,
        manifest: List<JsonObject>,
    ): ModelRuleMapping? {
        for (item in manifest) {
            val native = ModelRuleShape.modelId(item) ?: continue
            if (modelRuleAsciiEquals(native, alias) && rules.defaultEnabled(provider, native)) return null
        }
        val prefix = poolTargetPrefix(provider)
        val candidates = rules.mappings
            .filter { mapping ->
                if (!modelRuleAsciiEquals(mapping.alias, alias) ||
                    !(mapping.provider == null || modelRuleAsciiEquals(mapping.provider, provider))
                ) {
                    return@filter false
                }
                val canonical = ModelRuleShape.entryIdInManifest(manifest, mapping.target) ?: mapping.target
                mapping.alias != canonical && mapping.alias != mapping.target
            }
            .mapNotNull { mapping -> rules.binding(provider, mapping.alias, mapping.target) }
            .filter { mapping -> mapping.enabled }
        if (candidates.isEmpty()) return null
        val order = compareBy<ModelRuleMapping>(
                { mapping -> ModelRuleShape.entryIdInManifest(manifest, mapping.target) == null },
                { mapping -> mapping.alias != alias },
                { mapping -> mapping.provider == null },
                { mapping ->
                    val target = ModelRuleShape.entryIdInManifest(manifest, mapping.target)
                    !(target != null && prefix != null && target.startsWith(prefix))
                },
            )
        return candidates.minWithOrNull(order)
    }

    /** `ModelRules::binding_enabled`: whether `(provider, alias, target)` is the active binding. */
    fun bindingEnabled(
        rules: ModelRulesState,
        provider: String,
        alias: String,
        target: String,
        manifest: List<JsonObject>,
    ): Boolean {
        val canonical = ModelRuleShape.entryIdInManifest(manifest, target) ?: target
        if (alias == canonical) return rules.defaultEnabled(provider, canonical)
        val selected = selectedMapping(rules, provider, alias, manifest) ?: return false
        val selectedTarget = ModelRuleShape.entryIdInManifest(manifest, selected.target) ?: selected.target
        return selected.alias == alias && modelRuleAsciiEquals(selectedTarget, canonical)
    }

    /** `set_membership`: upserts/removes an entry identified ASCII-case-insensitively by `(provider, id)`. */
    fun setMembership(list: MutableList<ModelRuleEntry>, provider: String?, id: String, present: Boolean) {
        modelRuleRetain(list) { entry ->
            val providerMatches = if (entry.provider == null) {
                provider == null
            } else {
                provider != null && modelRuleAsciiEquals(entry.provider, provider)
            }
            !(providerMatches && modelRuleAsciiEquals(entry.id, id))
        }
        if (present) list.add(ModelRuleEntry(provider, id))
    }

    /** `enable_on`: clears disabled entries for `(provider, id)`; a global entry is split per owner. */
    fun enableOn(rules: MutableModelRules, catalog: ModelRulesCatalog, provider: String, id: String) {
        val owners = owners(catalog, rules, id)
        val global = rules.disabled.any { it.provider == null && modelRuleAsciiEquals(it.id, id) }
        modelRuleRetain(rules.disabled) { entry -> !entry.matches(provider, id) }
        if (global) {
            for (owner in owners) {
                if (modelRuleAsciiEquals(owner, provider)) continue
                if (rules.disabled.none { it.matches(owner, id) }) {
                    rules.disabled.add(ModelRuleEntry(owner, id))
                }
            }
        }
    }

    /**
     * `put_binding`: upserts a mapping identified by (alias EXACT, target ASCII-ci, provider).
     * A newly inserted row inherits reasoning/ownedBy/enabled from the provider's current binding.
     */
    fun putBinding(
        rules: MutableModelRules,
        provider: String?,
        alias: String,
        target: String,
        reasoning: ModelRuleFieldPatch<String?> = ModelRuleFieldPatch.Keep,
        ownedBy: ModelRuleFieldPatch<String?> = ModelRuleFieldPatch.Keep,
        enabled: Boolean? = null,
    ) {
        val inherited = provider?.let { owner -> rules.binding(owner, alias, target) }
        val index = rules.mappings.indexOfFirst { mapping ->
            mapping.alias == alias && modelRuleAsciiEquals(mapping.target, target) &&
                (if (mapping.provider == null) provider == null else provider != null && modelRuleAsciiEquals(mapping.provider, provider))
        }
        if (index < 0) {
            rules.mappings.add(
                ModelRuleMapping(
                    alias = alias,
                    target = target,
                    provider = provider,
                    reasoning = inherited?.reasoning,
                    ownedBy = inherited?.ownedBy,
                    enabled = inherited?.enabled ?: true,
                ),
            )
        }
        val position = if (index >= 0) index else rules.mappings.size - 1
        var mapping = rules.mappings[position]
        if (reasoning is ModelRuleFieldPatch.Replace) {
            mapping = mapping.copy(reasoning = reasoning.value?.let { ModelRuleText.normalizeReasoning(it) })
        }
        if (ownedBy is ModelRuleFieldPatch.Replace) {
            mapping = mapping.copy(ownedBy = ownedBy.value?.let { ModelRuleText.normalizeOwnedBy(it) })
        }
        if (enabled != null) mapping = mapping.copy(enabled = enabled)
        rules.mappings[position] = mapping
    }

    /** `set_default`: enable/disable a model's default binding (`alias == target == id`). */
    fun setDefault(rules: MutableModelRules, catalog: ModelRulesCatalog, provider: String, id: String, enabled: Boolean) {
        if (enabled) {
            enableOn(rules, catalog, provider, id)
        } else {
            setMembership(rules.disabled, provider, id, true)
        }
        putBinding(rules, provider, id, id, enabled = enabled)
    }

    /**
     * `enable_exclusive`: makes `(alias, target)` the only enabled carrier of [alias] in
     * [provider]: disables native default binding when the alias is a different native id,
     * disables rival mappings, then enables the chosen binding.
     */
    fun enableExclusive(rules: MutableModelRules, catalog: ModelRulesCatalog, provider: String, alias: String, target: String) {
        val manifest = manifest(catalog, rules, provider)
        val canonicalTarget = ModelRuleShape.entryIdInManifest(manifest, target) ?: target
        var native: String? = null
        for (item in manifest) {
            val id = ModelRuleShape.modelId(item) ?: continue
            if (modelRuleAsciiEquals(id, alias)) {
                native = id
                break
            }
        }
        if (native != null && native != alias) {
            setDefault(rules, catalog, provider, native, false)
        }
        val rivals = rules.mappings.filter { mapping ->
            modelRuleAsciiEquals(mapping.alias, alias) &&
                !(mapping.alias == alias && modelRuleAsciiEquals(mapping.target, target)) &&
                (mapping.provider == null || modelRuleAsciiEquals(mapping.provider, provider))
        }.map { it.alias to it.target }
        for ((rivalAlias, rivalTarget) in rivals) {
            putBinding(rules, provider, rivalAlias, rivalTarget, enabled = false)
        }
        if (alias == canonicalTarget) {
            setDefault(rules, catalog, provider, canonicalTarget, true)
        } else {
            putBinding(rules, provider, alias, target, enabled = true)
        }
    }

    /**
     * `normalize_name`: keeps at most one enabled carrier of [alias] in [provider] (native default
     * binding first, else the selected mapping); other enabled rivals are switched off.
     */
    fun normalizeName(rules: MutableModelRules, catalog: ModelRulesCatalog, provider: String, alias: String) {
        val manifest = manifest(catalog, rules, provider)
        var native: String? = null
        for (item in manifest) {
            val id = ModelRuleShape.modelId(item) ?: continue
            if (modelRuleAsciiEquals(id, alias)) {
                native = id
                break
            }
        }
        val default = native?.takeIf { rules.defaultEnabled(provider, it) }
        val selected: Pair<String, String>? = if (default != null) {
            default to default
        } else {
            selectedMapping(rules, provider, alias, manifest)?.let { it.alias to it.target }
        }
        val rivals = rules.mappings.filter { mapping ->
            modelRuleAsciiEquals(mapping.alias, alias) &&
                mapping.enabled &&
                !(selected != null && mapping.alias == selected.first && modelRuleAsciiEquals(mapping.target, selected.second)) &&
                (mapping.provider == null || modelRuleAsciiEquals(mapping.provider, provider))
        }.map { it.alias to it.target }
        for ((rivalAlias, rivalTarget) in rivals) {
            putBinding(rules, provider, rivalAlias, rivalTarget, enabled = false)
        }
    }

    /** `active_conflict`: whether some other carrier is currently enabled for [alias] in [provider]. */
    fun activeConflict(rules: ModelRulesState, catalog: ModelRulesCatalog, provider: String, alias: String, target: String): Boolean {
        val manifest = manifest(catalog, rules, provider)
        for (item in manifest) {
            val native = ModelRuleShape.modelId(item) ?: continue
            if (modelRuleAsciiEquals(native, alias) && !modelRuleAsciiEquals(native, target) && rules.defaultEnabled(provider, native)) {
                return true
            }
        }
        return selectedMapping(rules, provider, alias, manifest)?.let { !modelRuleAsciiEquals(it.target, target) } == true
    }
}