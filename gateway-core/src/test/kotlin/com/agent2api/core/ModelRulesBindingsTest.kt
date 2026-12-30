package com.agent2api.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for `core/model_rules/bindings.rs` (ModelRulesBindings.kt): Catalog manifest helpers and
 * the binding maintenance primitives used by mutations and seeds.
 */
class ModelRulesBindingsTest {

    private fun m(id: String, name: String? = null): JsonObject = buildJsonObject {
        put("id", id)
        if (name != null) put("name", name)
    }

    private fun catalogOf(vararg entries: Pair<String, List<JsonObject>>): ModelRulesCatalog =
        StaticModelRulesCatalog(entries.toList())

    private fun binding(
        alias: String,
        target: String,
        provider: String? = null,
        enabled: Boolean = true,
        reasoning: String? = null,
        ownedBy: String? = null,
    ): ModelRuleMapping = ModelRuleMapping(alias, target, provider, reasoning, ownedBy, enabled)

    private fun ids(entries: List<JsonObject>): List<String> = entries.map { ModelRuleShape.modelId(it)!! }

    // ---- Catalog helpers ---------------------------------------------------

    @Test
    fun nativeExistsMatchesUpstreamManifestOnly() {
        val catalog = catalogOf("P" to listOf(m("m1"), m("m2")))
        val rules = ModelRules(custom = listOf(ModelRuleCustomModel("p", "custom-1")))
        assertTrue(ModelRulesBindings.nativeExists(catalog, "p", "M1"))
        assertTrue(ModelRulesBindings.nativeExists(catalog, "P", "m2"))
        assertFalse(ModelRulesBindings.nativeExists(catalog, "p", "custom-1"))
        assertFalse(ModelRulesBindings.nativeExists(catalog, "q", "m1"))
    }

    @Test
    fun manifestAppendsCustomModelsSkippingListedIds() {
        val catalog = catalogOf("p" to listOf(m("m1"), m("m2")))
        val rules = ModelRules(
            custom = listOf(
                ModelRuleCustomModel("P", "M1"), // already listed (case-insensitive)
                ModelRuleCustomModel("p", "c1"),
                ModelRuleCustomModel("q", "c2"),
                ModelRuleCustomModel("Q", "C1"),
            ),
        )
        assertEquals(listOf("m1", "m2", "c1"), ids(ModelRulesBindings.manifest(catalog, rules, "p")))
        assertEquals(listOf("c2", "C1"), ids(ModelRulesBindings.manifest(catalog, rules, "q")))
        assertEquals(emptyList<String>(), ids(ModelRulesBindings.manifest(catalog, rules, "unknown")))
        // Appended custom entries carry id + name only.
        val appended = ModelRulesBindings.manifest(catalog, rules, "q")[0]
        assertEquals(setOf("id", "name"), appended.keys)
    }

    @Test
    fun ownerListsUpstreamAndCustomProvidersInOrderAndFiltersByTarget() {
        val catalog = catalogOf(
            "p" to listOf(m("shared"), m("only-p")),
            "q" to listOf(m("shared", "Shared Friendly")),
            "r" to listOf(m("other")),
        )
        val rules = ModelRules(
            custom = listOf(
                ModelRuleCustomModel("p", "shared"), // duplicate provider (case-insensitive)
                ModelRuleCustomModel("c1", "shared"),
                ModelRuleCustomModel("c2", "private"),
            ),
        )
        assertEquals(
            listOf("p", "q", "c1"),
            ModelRulesBindings.owners(catalog, rules, "shared"),
        )
        // Only q's manifest entry carries the friendly name "Shared Friendly"; p/c1 expose just
        // id == "shared", so a friendly-name target resolves to q alone.
        assertEquals(listOf("q"), ModelRulesBindings.owners(catalog, rules, "SHARED FRIENDLY"))
        assertEquals(listOf("p"), ModelRulesBindings.owners(catalog, rules, "only-p"))
        assertEquals(listOf("c2"), ModelRulesBindings.owners(catalog, rules, "private"))
        assertTrue(ModelRulesBindings.owners(catalog, rules, "nobody").isEmpty())
    }

    @Test
    fun targetResolvesCanonicalManifestId() {
        val catalog = catalogOf("p" to listOf(m("Model-A", "Friendly")), "q" to listOf(m("QQ")))
        val rules = ModelRules(custom = listOf(ModelRuleCustomModel("p", "custom")))
        assertEquals("Model-A", ModelRulesBindings.target(catalog, rules, "p", "model-a"))
        assertEquals("Model-A", ModelRulesBindings.target(catalog, rules, "p", "MODEL-A"))
        assertNull(ModelRulesBindings.target(catalog, rules, "p", "friendly")) // id match only
        assertNull(ModelRulesBindings.target(catalog, rules, "p", "QQ"))
        assertEquals("custom", ModelRulesBindings.target(catalog, rules, "p", "CUSTOM"))
        assertNull(ModelRulesBindings.target(catalog, rules, "p", "missing"))
    }

    @Test
    fun poolTargetPrefixOnlyForClinePools() {
        assertEquals("cline-free/", ModelRulesBindings.poolTargetPrefix("cline-free"))
        assertEquals("cline-pass/", ModelRulesBindings.poolTargetPrefix("cline-pass"))
        assertNull(ModelRulesBindings.poolTargetPrefix("cline"))
        assertNull(ModelRulesBindings.poolTargetPrefix("CLINE-FREE"))
    }

    @Test
    fun storedTargetResolutionOrder() {
        val catalog = catalogOf("p" to listOf(m("real", "Friendly"), m("CASE-ID")))
        fun stored(rulesJson: String, alias: String, target: String): String {
            val rules = ModelRulesCodec.fromRulesValue(
                kotlinx.serialization.json.Json.parseToJsonElement(rulesJson),
            )
            return ModelRulesBindings.storedTarget(
                catalogOf("p" to listOf(m("real", "Friendly"), m("CASE-ID"))), rules, "p", alias, target,
            )
        }

        // 1. exact-alias candidate whose stored target matches (ASCII-ci)
        assertEquals(
            "real",
            stored(
                """{"mappings":[{"alias":"A","target":"real","provider":"p"}]}""",
                "A", "REAL",
            ),
        )
        // 2. exact-alias candidate whose target is a friendly name resolving to the canonical id
        assertEquals(
            "Friendly",
            stored(
                """{"mappings":[{"alias":"A","target":"Friendly","provider":"p"}]}""",
                "A", "REAL",
            ),
        )
        // 3. case-insensitive alias fallback (alias != target)
        assertEquals(
            "real",
            stored(
                """{"mappings":[{"alias":"Alias","target":"real","provider":"p"}]}""",
                "alias", "REAL",
            ),
        )
        // 4. alias == target (ASCII-ci) stops before the case-insensitive alias fallback
        assertEquals(
            "case-id",
            stored(
                """{"mappings":[{"alias":"CASE-ID","target":"case-id","provider":"p"}]}""",
                "case-id", "case-id",
            ),
        )
        // 5. provider-specific candidate preferred over global candidate
        assertEquals(
            "real",
            stored(
                """{"mappings":[{"alias":"A","target":"zzz","provider":null},{"alias":"A","target":"real","provider":"P"}]}""",
                "A", "real",
            ),
        )
        // 6. no candidate at all -> the requested target is echoed back
        assertEquals("REAL", stored("""{}""", "A", "REAL"))
        // 7. candidates for other providers are ignored
        assertEquals(
            "REAL",
            stored(
                """{"mappings":[{"alias":"A","target":"real","provider":"q"}]}""",
                "A", "REAL",
            ),
        )
        // 8. provider-specific candidate whose canonical id matches (second branch)
        assertEquals(
            "Friendly",
            stored(
                """{"mappings":[{"alias":"A","target":"Friendly","provider":"P"},{"alias":"A","target":"x","provider":null}]}""",
                "A", "REAL",
            ),
        )
    }

    // ---- selected_mapping / binding_enabled / active_conflict -------------

    @Test
    fun selectedMappingReturnsNullForEnabledNativeAlias() {
        val catalog = catalogOf("p" to listOf(m("m"), m("other")))
        val manifest = ModelRulesBindings.manifest(catalog, ModelRules.DEFAULT, "p")
        val mappings = listOf(binding("m", "other", "p"))
        val rules = ModelRules(mappings = mappings)
        assertNull(ModelRulesBindings.selectedMapping(rules, "p", "m", manifest))

        val disabledLocal = ModelRules(disabled = listOf(ModelRuleEntry("p", "m")), mappings = mappings)
        assertEquals(binding("m", "other", "p"), ModelRulesBindings.selectedMapping(disabledLocal, "p", "m", manifest))

        val disabledGlobal = ModelRules(disabled = listOf(ModelRuleEntry(null, "m")), mappings = mappings)
        assertEquals(binding("m", "other", "p"), ModelRulesBindings.selectedMapping(disabledGlobal, "p", "m", manifest))

        val disabledMapping = ModelRules(
            disabled = listOf(ModelRuleEntry(null, "m")),
            mappings = listOf(binding("m", "other", "p", enabled = false)),
        )
        assertNull(ModelRulesBindings.selectedMapping(disabledMapping, "p", "m", manifest))
    }

    @Test
    fun selectedMappingSkipsIdentityAndDefaultBindings() {
        val catalog = catalogOf("p" to listOf(m("Real", "Friendly")))
        val manifest = ModelRulesBindings.manifest(catalog, ModelRules.DEFAULT, "p")
        val skipped = ModelRules(
            mappings = listOf(
                binding("Real", "Real", "p"),
                binding("Real", "real", "p"),
                binding("Friendly", "Friendly", "p"),
                binding("real", "Real", "p"),
            ),
        )
        assertNull(ModelRulesBindings.selectedMapping(skipped, "p", "Real", manifest))
        assertNull(ModelRulesBindings.selectedMapping(skipped, "p", "Friendly", manifest))
        assertNull(ModelRulesBindings.selectedMapping(skipped, "p", "real", manifest))

        val kept = ModelRules(mappings = listOf(binding("friendly", "Real", "p")))
        assertEquals(binding("friendly", "Real", "p"), ModelRulesBindings.selectedMapping(kept, "p", "Friendly", manifest))

        // A mapping of another provider is invisible; a global mapping is visible.
        val foreign = ModelRules(mappings = listOf(binding("x", "Real", "q")))
        assertNull(ModelRulesBindings.selectedMapping(foreign, "p", "x", manifest))
        val global = ModelRules(mappings = listOf(binding("x", "Real", null)))
        assertEquals(binding("x", "Real", null), ModelRulesBindings.selectedMapping(global, "p", "x", manifest))
    }

    @Test
    fun selectedMappingPreferenceOrder() {
        val catalog = catalogOf("p" to listOf(m("m"), m("b"), m("other"), m("c")))
        val manifest = ModelRulesBindings.manifest(catalog, ModelRules.DEFAULT, "p")

        // 1. a target known to the manifest beats an unknown target
        val r1 = ModelRules(
            mappings = listOf(
                binding("alias-x", "ghost", null),
                binding("alias-x", "other", "p"),
            ),
        )
        assertEquals(binding("alias-x", "other", "p"), ModelRulesBindings.selectedMapping(r1, "p", "alias-x", manifest))

        // 2. provider-specific beats global when both are manifest targets
        val r2 = ModelRules(
            mappings = listOf(
                binding("alias-x", "c", null),
                binding("alias-x", "other", "p"),
            ),
        )
        assertEquals(binding("alias-x", "other", "p"), ModelRulesBindings.selectedMapping(r2, "p", "alias-x", manifest))

        // 3. an exact-case alias beats a case-folded alias
        val r3 = ModelRules(
            mappings = listOf(
                binding("ALIAS-X", "b", "p"),
                binding("alias-x", "other", "p"),
            ),
        )
        assertEquals(binding("alias-x", "other", "p"), ModelRulesBindings.selectedMapping(r3, "p", "alias-x", manifest))

        // 4. ties keep the first candidate
        val r4 = ModelRules(
            mappings = listOf(
                binding("alias-x", "other", "p"),
                binding("alias-x", "b", "p"),
            ),
        )
        assertEquals(binding("alias-x", "other", "p"), ModelRulesBindings.selectedMapping(r4, "p", "alias-x", manifest))

        // 5. for Cline pools a target under the provider's own prefix wins
        val clineCatalog = catalogOf("cline-free" to listOf(m("cline-free/a"), m("cline-pass/b")))
        val clineManifest = ModelRulesBindings.manifest(clineCatalog, ModelRules.DEFAULT, "cline-free")
        val r5 = ModelRules(
            mappings = listOf(
                binding("x", "cline-pass/b", "cline-free"),
                binding("x", "cline-free/a", "cline-free"),
            ),
        )
        val selected = ModelRulesBindings.selectedMapping(r5, "cline-free", "x", clineManifest)
        assertNotNull(selected)
        assertEquals("cline-free/a", selected!!.target)
    }

    @Test
    fun bindingEnabledCoversDefaultAndSelectedBindings() {
        val catalog = catalogOf("p" to listOf(m("p/a"), m("b")))
        val rules = ModelRules(
            disabled = listOf(ModelRuleEntry("p", "b")),
            mappings = listOf(
                binding("b", "p/a", "p", enabled = true),
                binding("x", "b", "p", enabled = true),
            ),
        )
        val manifest = ModelRulesBindings.manifest(catalog, rules, "p")
        assertTrue(ModelRulesBindings.bindingEnabled(rules, "p", "b", "p/a", manifest))
        assertTrue(ModelRulesBindings.bindingEnabled(rules, "p", "b", "P/A", manifest))
        assertTrue(ModelRulesBindings.bindingEnabled(rules, "p", "x", "b", manifest))
        assertFalse(ModelRulesBindings.bindingEnabled(rules, "p", "x", "p/a", manifest))
        assertFalse(ModelRulesBindings.bindingEnabled(rules, "p", "b", "b", manifest))

        val enabledNative = ModelRules(
            mappings = listOf(
                binding("b", "b", "p", enabled = true),
                binding("b", "p/a", "p", enabled = true),
                binding("a", "p/a", "p", enabled = true),
            ),
        )
        val manifest2 = ModelRulesBindings.manifest(catalog, enabledNative, "p")
        assertTrue(ModelRulesBindings.bindingEnabled(enabledNative, "p", "b", "b", manifest2))
        assertFalse(ModelRulesBindings.bindingEnabled(enabledNative, "p", "b", "p/a", manifest2))
        // "p/a" is not a native alias in provider p, so the selected mapping carries it.
        assertTrue(ModelRulesBindings.bindingEnabled(enabledNative, "p", "a", "p/a", manifest2))
    }

    @Test
    fun activeConflictDetectsEnabledNativeDefaultAndSelectedMapping() {
        val catalog = catalogOf("p" to listOf(m("m1"), m("m2"), m("t"), m("other")))
        val mapping = binding("m1", "m2", "p")

        // Native model m1 is enabled and differs from the requested target.
        val plain = ModelRules(mappings = listOf(mapping))
        assertTrue(ModelRulesBindings.activeConflict(plain, catalog, "p", "m1", "m2"))
        assertTrue(ModelRulesBindings.activeConflict(plain, catalog, "p", "M1", "t"))

        // Disabling the native default leaves the enabled mapping m1 -> m2 as the carrier.
        val localDisabled = ModelRules(disabled = listOf(ModelRuleEntry("p", "m1")), mappings = listOf(mapping))
        assertFalse(ModelRulesBindings.activeConflict(localDisabled, catalog, "p", "m1", "m2"))
        assertTrue(ModelRulesBindings.activeConflict(localDisabled, catalog, "p", "m1", "t"))

        // A global disabled entry also disables the native default for every provider.
        val globalDisabled = ModelRules(disabled = listOf(ModelRuleEntry(null, "m1")), mappings = listOf(mapping))
        assertFalse(ModelRulesBindings.activeConflict(globalDisabled, catalog, "p", "m1", "m2"))
        assertTrue(ModelRulesBindings.activeConflict(globalDisabled, catalog, "p", "m1", "t"))

        // Non-native alias: only an enabled selected mapping conflicts.
        val aliasRules = ModelRules(mappings = listOf(binding("x", "t", "p", enabled = true)))
        assertFalse(ModelRulesBindings.activeConflict(aliasRules, catalog, "p", "x", "t"))
        assertTrue(ModelRulesBindings.activeConflict(aliasRules, catalog, "p", "x", "other"))
        val aliasDisabled = ModelRules(mappings = listOf(binding("x", "t", "p", enabled = false)))
        assertFalse(ModelRulesBindings.activeConflict(aliasDisabled, catalog, "p", "x", "t"))

        // Native id matching the alias only case-insensitively still conflicts.
        val mixedCase = catalogOf("p" to listOf(m("M1"), m("m2")))
        assertTrue(ModelRulesBindings.activeConflict(plain, mixedCase, "p", "m1", "m2"))
    }

    // ---- maintenance primitives -------------------------------------------

    @Test
    fun setMembershipUpsertsCaseInsensitivelyPerScope() {
        val list = mutableListOf(
            ModelRuleEntry(null, "x"),
            ModelRuleEntry("p", "X"),
            ModelRuleEntry("q", "x"),
        )
        ModelRulesBindings.setMembership(list, "P", "x", true)
        assertEquals(
            listOf(ModelRuleEntry(null, "x"), ModelRuleEntry("q", "x"), ModelRuleEntry("P", "x")),
            list,
        )

        ModelRulesBindings.setMembership(list, "p", "x", false)
        assertEquals(listOf(ModelRuleEntry(null, "x"), ModelRuleEntry("q", "x")), list)

        ModelRulesBindings.setMembership(list, null, "X", false)
        assertEquals(listOf(ModelRuleEntry("q", "x")), list)

        ModelRulesBindings.setMembership(list, null, "x", true)
        assertEquals(listOf(ModelRuleEntry("q", "x"), ModelRuleEntry(null, "x")), list)

        // Present insert of a new provider entry keeps the caller's casing.
        ModelRulesBindings.setMembership(list, "NewP", "NewId", true)
        assertEquals(ModelRuleEntry("NewP", "NewId"), list.last())
    }

    @Test
    fun enableOnSplitsGlobalEntryToOtherOwners() {
        val catalog = catalogOf("p" to listOf(m("m1")), "q" to listOf(m("m1")), "r" to listOf(m("other")))
        val rules = MutableModelRules(
            ModelRules(
                disabled = listOf(
                    ModelRuleEntry(null, "m1"),
                    ModelRuleEntry("p", "m1"),
                    ModelRuleEntry("q", "M1"),
                    ModelRuleEntry("s", "m1"),
                    ModelRuleEntry("r", "other"),
                ),
            ),
        )
        ModelRulesBindings.enableOn(rules, catalog, "p", "m1")
        // p and the global entry are cleared; q was already disabled; s is kept untouched
        // because it is not an owner in the catalog; no new q entry is duplicated.
        assertEquals(listOf(ModelRuleEntry("q", "M1"), ModelRuleEntry("s", "m1"), ModelRuleEntry("r", "other")), rules.disabled)

        // Without a global entry, only local entries are cleared.
        val localOnly = MutableModelRules(
            ModelRules(disabled = listOf(ModelRuleEntry("p", "m1"), ModelRuleEntry("s", "m1"))),
        )
        ModelRulesBindings.enableOn(localOnly, catalog, "p", "m1")
        assertEquals(listOf(ModelRuleEntry("s", "m1")), localOnly.disabled)

        // Global entry: each other owner gets its own disabled entry.
        val split = MutableModelRules(ModelRules(disabled = listOf(ModelRuleEntry(null, "m1"))))
        ModelRulesBindings.enableOn(split, catalog, "p", "m1")
        assertEquals(listOf(ModelRuleEntry("q", "m1")), split.disabled)
    }

    @Test
    fun putBindingInheritsFromCurrentProviderBindingOnInsert() {
        val rules = MutableModelRules(
            ModelRules(
                mappings = listOf(
                    binding("deepseek", "deepseek", "p", enabled = false, reasoning = "high", ownedBy = "me"),
                ),
            ),
        )
        // `rules.binding(p, "DeepSeek", "deepseek")` has no exact-alias match and no default-binding
        // fallback (alias != target exactly), so the new case-variant row starts with clean fields.
        ModelRulesBindings.putBinding(rules, "p", "DeepSeek", "deepseek", enabled = true)
        assertEquals(2, rules.mappings.size)
        assertEquals(
            binding("deepseek", "deepseek", "p", enabled = false, reasoning = "high", ownedBy = "me"),
            rules.mappings[0],
        )
        assertEquals(
            binding("DeepSeek", "deepseek", "p", enabled = true),
            rules.mappings[1],
        )

        // Default-binding query (alias == target exactly): `rules.binding` falls back to the legacy
        // lowercase self-map, so the inserted row inherits reasoning/ownedBy/enabled (enabled=false).
        ModelRulesBindings.putBinding(rules, "p", "DEEPSEEK", "DEEPSEEK")
        assertEquals(3, rules.mappings.size)
        val inserted = rules.mappings[2]
        assertEquals("DEEPSEEK", inserted.alias)
        assertEquals("DEEPSEEK", inserted.target)
        assertEquals("p", inserted.provider)
        assertFalse(inserted.enabled)
        assertEquals("high", inserted.reasoning)
        assertEquals("me", inserted.ownedBy)
    }

    @Test
    fun putBindingUpdatesInPlaceAndAppliesFieldPatches() {
        val rules = MutableModelRules(
            ModelRules(mappings = listOf(binding("a", "t", "p", enabled = true, reasoning = "high", ownedBy = "me"))),
        )
        ModelRulesBindings.putBinding(
            rules,
            "P",
            "a",
            "T",
            reasoning = ModelRuleFieldPatch.Replace(" low "),
            ownedBy = ModelRuleFieldPatch.Replace(null),
            enabled = false,
        )
        assertEquals(listOf(binding("a", "t", "p", enabled = false, reasoning = "low", ownedBy = null)), rules.mappings)

        // Keep leaves fields untouched; Replace(null) clears; Replace("  ") normalizes to null.
        ModelRulesBindings.putBinding(rules, "p", "a", "t")
        assertEquals(listOf(binding("a", "t", "p", enabled = false, reasoning = "low", ownedBy = null)), rules.mappings)

        ModelRulesBindings.putBinding(
            rules,
            "p",
            "a",
            "t",
            reasoning = ModelRuleFieldPatch.Replace("   "),
            ownedBy = ModelRuleFieldPatch.Replace("  New Owner "),
        )
        assertEquals(listOf(binding("a", "t", "p", enabled = false, reasoning = null, ownedBy = "New Owner")), rules.mappings)

        ModelRulesBindings.putBinding(rules, "p", "a", "t", reasoning = ModelRuleFieldPatch.Replace(null))
        assertNull(rules.mappings[0].reasoning)
        assertEquals("New Owner", rules.mappings[0].ownedBy)
    }

    @Test
    fun putBindingSeparatesProviderScopeAndMatchesProviderCaseInsensitively() {
        val rules = MutableModelRules(
            ModelRules(mappings = listOf(binding("a", "t", "p", enabled = true, reasoning = "high"))),
        )
        ModelRulesBindings.putBinding(rules, null, "a", "t", enabled = false)
        assertEquals(2, rules.mappings.size)
        assertEquals(binding("a", "t", "p", enabled = true, reasoning = "high"), rules.mappings[0])
        assertEquals(binding("a", "t", null, enabled = false), rules.mappings[1])

        ModelRulesBindings.putBinding(rules, "P", "a", "T", reasoning = ModelRuleFieldPatch.Replace("medium"))
        assertEquals(2, rules.mappings.size)
        assertEquals(binding("a", "t", "p", enabled = true, reasoning = "medium"), rules.mappings[0])
        assertEquals(binding("a", "t", null, enabled = false), rules.mappings[1])
    }

    @Test
    fun setDefaultEnablesClearsDisabledAndDisablesRecordsEntries() {
        val catalog = catalogOf("p" to listOf(m("m")), "q" to listOf(m("m")))
        val rules = MutableModelRules(
            ModelRules(
                disabled = listOf(
                    ModelRuleEntry(null, "m"),
                    ModelRuleEntry("q", "m"),
                    ModelRuleEntry("r", "x"),
                ),
            ),
        )
        ModelRulesBindings.setDefault(rules, catalog, "p", "m", true)
        assertEquals(listOf(ModelRuleEntry("q", "m"), ModelRuleEntry("r", "x")), rules.disabled)
        assertEquals(listOf(binding("m", "m", "p", enabled = true)), rules.mappings)
        assertTrue(rules.defaultEnabled("p", "m"))

        ModelRulesBindings.setDefault(rules, catalog, "p", "m", false)
        assertEquals(
            listOf(ModelRuleEntry("q", "m"), ModelRuleEntry("r", "x"), ModelRuleEntry("p", "m")),
            rules.disabled,
        )
        assertEquals(listOf(binding("m", "m", "p", enabled = false)), rules.mappings)
        assertFalse(rules.defaultEnabled("p", "m"))
        assertFalse(rules.defaultEnabled("q", "m"))
    }

    @Test
    fun enableExclusiveDisablesRivalsAndEnablesChosenBinding() {
        val catalog = catalogOf("p" to listOf(m("m"), m("other")))
        val rules = MutableModelRules(
            ModelRules(
                mappings = listOf(
                    binding("m", "m", "p"),
                    binding("m", "other", "p"),
                    binding("M", "other", "p"),
                ),
            ),
        )
        ModelRulesBindings.enableExclusive(rules, catalog, "p", "m", "other")
        // Rivals are switched off in place (same alias casing) keeping their original row order:
        // ("m","m") at index 0 and ("M","other") at index 2; the chosen ("m","other") at index 1
        // stays enabled.
        assertEquals(
            listOf(
                binding("m", "m", "p", enabled = false),
                binding("m", "other", "p", enabled = true),
                binding("M", "other", "p", enabled = false),
            ),
            rules.mappings,
        )
        // Native default was not touched: alias equals the native id exactly.
        assertTrue(rules.disabled.isEmpty())
        assertFalse(rules.defaultEnabled("p", "m"))
    }

    @Test
    fun enableExclusiveSwitchesOffNativeDefaultWhenAliasIsForeignNativeId() {
        val catalog = catalogOf("p" to listOf(m("Model"), m("other")))
        val rules = MutableModelRules(ModelRules())
        ModelRulesBindings.enableExclusive(rules, catalog, "p", "model", "other")
        assertEquals(listOf(ModelRuleEntry("p", "Model")), rules.disabled)
        assertEquals(
            listOf(
                binding("Model", "Model", "p", enabled = false),
                binding("model", "other", "p", enabled = true),
            ),
            rules.mappings,
        )
        assertFalse(rules.defaultEnabled("p", "Model"))
    }

    @Test
    fun enableExclusiveOnDefaultBindingReopensGlobalDisabledEntry() {
        val catalog = catalogOf("p" to listOf(m("m"), m("other")), "q" to listOf(m("m")))
        val rules = MutableModelRules(
            ModelRules(
                disabled = listOf(
                    ModelRuleEntry(null, "m"),
                    ModelRuleEntry("q", "m"),
                    ModelRuleEntry("r", "z"),
                ),
                mappings = listOf(binding("m", "other", "p")),
            ),
        )
        ModelRulesBindings.enableExclusive(rules, catalog, "p", "m", "m")
        assertEquals(listOf(ModelRuleEntry("q", "m"), ModelRuleEntry("r", "z")), rules.disabled)
        assertEquals(
            listOf(
                binding("m", "other", "p", enabled = false),
                binding("m", "m", "p", enabled = true),
            ),
            rules.mappings,
        )
        assertTrue(rules.defaultEnabled("p", "m"))
        assertFalse(rules.defaultEnabled("q", "m"))
    }

    @Test
    fun normalizeNameKeepsNativeDefaultCarrierAndSwitchesOffRivals() {
        val catalog = catalogOf("p" to listOf(m("m"), m("other")))
        val rules = MutableModelRules(
            ModelRules(
                mappings = listOf(
                    binding("m", "m", "p"),
                    binding("m", "other", "p"),
                    binding("M", "other", "p"),
                ),
            ),
        )
        ModelRulesBindings.normalizeName(rules, catalog, "p", "m")
        assertEquals(
            listOf(
                binding("m", "m", "p", enabled = true),
                binding("m", "other", "p", enabled = false),
                binding("M", "other", "p", enabled = false),
            ),
            rules.mappings,
        )
    }

    @Test
    fun normalizeNameKeepsSelectedMappingWhenNativeDefaultIsOff() {
        val catalog = catalogOf("p" to listOf(m("m"), m("other")))
        val rules = MutableModelRules(
            ModelRules(
                disabled = listOf(ModelRuleEntry("p", "m")),
                mappings = listOf(
                    binding("m", "m", "p", enabled = true),
                    binding("m", "m", null, enabled = true),
                    binding("m", "other", "p", enabled = true),
                ),
            ),
        )
        ModelRulesBindings.normalizeName(rules, catalog, "p", "m")
        assertEquals(
            listOf(
                binding("m", "m", "p", enabled = false),
                binding("m", "m", null, enabled = true),
                binding("m", "other", "p", enabled = true),
            ),
            rules.mappings,
        )
        assertFalse(rules.defaultEnabled("p", "m"))
    }

    @Test
    fun normalizeNameDisablesRivalsWhenNothingIsSelected() {
        val catalog = catalogOf("p" to listOf(m("m")))
        val rules = MutableModelRules(
            ModelRules(
                mappings = listOf(
                    binding("ghost", "t", "p"),
                    binding("ghost", "x", "p", enabled = false),
                    binding("t", "m", "p"),
                    binding("z", "z", "p"),
                ),
            ),
        )
        // ghost -> t is the selected candidate (t is not a manifest target, but the mapping is
        // enabled and is carried by provider p), so it stays enabled and no rival remains.
        ModelRulesBindings.normalizeName(rules, catalog, "p", "ghost")
        assertEquals(
            listOf(
                binding("ghost", "t", "p"),
                binding("ghost", "x", "p", enabled = false),
                binding("t", "m", "p"),
                binding("z", "z", "p"),
            ),
            rules.mappings,
        )
        // "t" -> "m" is the selected mapping for alias "t".
        ModelRulesBindings.normalizeName(rules, catalog, "p", "t")
        assertEquals(binding("t", "m", "p"), rules.mappings[2])
        // "z" -> "z" is an alias==target mapping, not a selected mapping: it is switched off.
        ModelRulesBindings.normalizeName(rules, catalog, "p", "z")
        assertEquals(binding("z", "z", "p", enabled = false), rules.mappings[3])
    }
}
