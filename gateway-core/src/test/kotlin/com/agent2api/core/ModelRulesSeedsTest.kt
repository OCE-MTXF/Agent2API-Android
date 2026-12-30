package com.agent2api.core

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for `core/model_rules/{seeds,cline,workbuddy}.rs` (ModelRulesSeeds.kt): default alias
 * seeding, visibility / catalog bookkeeping hooks and the Cline / WorkBuddy split migrations.
 */
class ModelRulesSeedsTest {

    private fun m(id: String) = buildJsonObject { put("id", id) }

    private fun store(
        initial: ModelRules = ModelRules.DEFAULT,
        persist: (ModelRules) -> Boolean = { true },
    ): ModelRulesStore = ModelRulesStore(initial, StaticModelRulesCatalog(emptyList()), ModelRuleRoutingGroups.NONE, persist)

    private fun mapping(
        alias: String,
        target: String,
        provider: String? = null,
        enabled: Boolean = true,
        reasoning: String? = null,
    ): ModelRuleMapping = ModelRuleMapping(alias, target, provider, reasoning, null, enabled)

    private fun cap(provider: String, id: String, values: Map<String, kotlinx.serialization.json.JsonElement>) =
        ModelRuleCapabilityOverride(provider, id, values)

    // ---- Cline pool helpers -----------------------------------------------

    @Test
    fun clinePoolFromProviderIdAndPoolOf() {
        assertEquals(ModelRuleClinePool.FREE, ModelRuleClinePool.fromProviderId("cline-free"))
        assertEquals(ModelRuleClinePool.PASS, ModelRuleClinePool.fromProviderId("cline-pass"))
        assertNull(ModelRuleClinePool.fromProviderId("cline"))
        assertNull(ModelRuleClinePool.fromProviderId("CLINE-FREE"))
        assertEquals(ModelRuleClinePool.FREE, ModelRuleClinePool.poolOf("cline-free/model-a"))
        assertEquals(ModelRuleClinePool.PASS, ModelRuleClinePool.poolOf("cline-pass/model-b"))
        assertEquals(ModelRuleClinePool.PASS, ModelRuleClinePool.poolOf("plain-model"))
        assertEquals(ModelRuleClinePool.PASS, ModelRuleClinePool.poolOf("CLINE-FREE/model-a"))
        assertTrue(ModelRuleClinePool.isChannel("cline-free/model-a"))
        assertTrue(ModelRuleClinePool.isChannel("cline-pass/model-b"))
        assertFalse(ModelRuleClinePool.isChannel("cline-cloud/model-c"))
        assertFalse(ModelRuleClinePool.isChannel("z-ai/glm-5.3-flash"))
    }

    @Test
    fun clinePoolFriendlyAliases() {
        val free = ModelRuleClinePool.FREE
        val pass = ModelRuleClinePool.PASS
        // Channel prefixes are stripped in every pool.
        assertEquals("model-a", ModelRuleClinePool.friendlyAlias(free, "cline-free/model-a"))
        assertEquals("model-a", ModelRuleClinePool.friendlyAlias(pass, "cline-free/model-a"))
        assertEquals("model-b", ModelRuleClinePool.friendlyAlias(free, "cline-pass/model-b"))
        assertEquals("model-c", ModelRuleClinePool.friendlyAlias(pass, "cline-cloud/model-c"))
        assertEquals("x", ModelRuleClinePool.friendlyAlias(free, " cline-free/x "))
        // A channel prefix is returned verbatim after the slash, even when nothing follows it
        // (upstream `Some(rest)`); seed_cline_defaults then rejects the empty alias via alias_valid.
        assertEquals("", ModelRuleClinePool.friendlyAlias(free, "cline-free/"))
        assertEquals("", ModelRuleClinePool.friendlyAlias(pass, "cline-pass/"))
        // Bare ids: only the free pool derives an alias, and only from ids that carry a vendor `/`.
        assertEquals("glm-5.3-flash", ModelRuleClinePool.friendlyAlias(free, "z-ai/glm-5.3-flash"))
        assertNull(ModelRuleClinePool.friendlyAlias(free, "deepseek-v4.1-flash:free"))
        assertEquals("llama", ModelRuleClinePool.friendlyAlias(free, "meta/llama:free"))
        assertNull(ModelRuleClinePool.friendlyAlias(free, "plain:free"))
        assertEquals("b/c", ModelRuleClinePool.friendlyAlias(free, "a/b/c"))
        assertNull(ModelRuleClinePool.friendlyAlias(free, "plain"))
        assertNull(ModelRuleClinePool.friendlyAlias(free, ":free"))
        assertNull(ModelRuleClinePool.friendlyAlias(free, "vendor/:free"))
        assertNull(ModelRuleClinePool.friendlyAlias(free, "   "))
        assertNull(ModelRuleClinePool.friendlyAlias(pass, "z-ai/glm-5.3-flash"))
        assertNull(ModelRuleClinePool.friendlyAlias(pass, "plain"))
    }

    // ---- seed_extra_aliases ------------------------------------------------

    @Test
    fun seedExtraAliasesCreatesMappingAndMarker() {
        val rules = MutableModelRules()
        val added = ArrayList<String>()
        val ids = listOf("sn-deepseek-v4-1-flash")
        assertTrue(ModelRulesSeeds.seedExtraAliases(rules, "raccoon", "sn-deepseek-v4-1-flash", ids, added))
        assertEquals(
            listOf("deepseek-v4.1-flash → sn-deepseek-v4-1-flash"),
            added,
        )
        assertEquals(
            listOf(ModelRuleMapping("deepseek-v4.1-flash", "sn-deepseek-v4-1-flash", "raccoon", null, null, true)),
            rules.mappings,
        )
        assertEquals(
            listOf("raccoon:sn-deepseek-v4-1-flash#alias:deepseek-v4.1-flash"),
            rules.seeded,
        )

        // Second call: the marker exists, so nothing changes.
        val snapshot = rules.toModelRules()
        assertFalse(ModelRulesSeeds.seedExtraAliases(rules, "raccoon", "sn-deepseek-v4-1-flash", ids, added))
        assertEquals(snapshot, rules.toModelRules())
        assertEquals(1, added.size)

        // Unrelated provider / id do nothing.
        val untouched = MutableModelRules()
        val added2 = ArrayList<String>()
        assertFalse(ModelRulesSeeds.seedExtraAliases(untouched, "raccoon", "other-model", ids, added2))
        assertFalse(ModelRulesSeeds.seedExtraAliases(untouched, "p", "sn-deepseek-v4-1-flash", ids, added2))
        assertEquals(ModelRules.DEFAULT, untouched.toModelRules())
        assertTrue(added2.isEmpty())
    }

    @Test
    fun seedExtraAliasesHonoursIdsListAndMarkerCasing() {
        // The candidate id list already contains the alias -> marker only, no mapping.
        val rules = MutableModelRules()
        val added = ArrayList<String>()
        val ids = listOf("DeepSeek-V4.1-Flash")
        assertTrue(
            ModelRulesSeeds.seedExtraAliases(rules, "raccoon", "sn-deepseek-v4-1-flash", ids, added),
        )
        assertTrue(rules.mappings.isEmpty())
        assertTrue(added.isEmpty())
        assertEquals(listOf("raccoon:sn-deepseek-v4-1-flash#alias:deepseek-v4.1-flash"), rules.seeded)

        // Owner / target and marker matching are ASCII case-insensitive; the marker uses the
        // caller's casing.
        val cased = MutableModelRules()
        val added2 = ArrayList<String>()
        assertTrue(
            ModelRulesSeeds.seedExtraAliases(
                cased,
                "CLINE-FREE",
                "CLINE-FREE/DEEPSEEK-V4.1-FLASH",
                listOf("other"),
                added2,
            ),
        )
        assertEquals(
            listOf(ModelRuleMapping("deepseek-v4.1-flash", "CLINE-FREE/DEEPSEEK-V4.1-FLASH", "CLINE-FREE")),
            cased.mappings,
        )
        assertEquals(
            listOf("CLINE-FREE:CLINE-FREE/DEEPSEEK-V4.1-FLASH#alias:deepseek-v4.1-flash"),
            cased.seeded,
        )
        assertEquals(listOf("deepseek-v4.1-flash → CLINE-FREE/DEEPSEEK-V4.1-FLASH"), added2)
        // Case-folded repeat is already marked.
        assertFalse(
            ModelRulesSeeds.seedExtraAliases(
                cased,
                "cline-free",
                "cline-free/deepseek-v4.1-flash",
                listOf("other"),
                added2,
            ),
        )
    }

    @Test
    fun seedExtraAliasesDisablesWhenAliasOccupied() {
        // Alias already taken by another mapping of the same provider (or global) -> the extra
        // alias is recorded but added disabled, and not reported as added.
        val sameProvider = MutableModelRules(
            ModelRules(mappings = listOf(mapping("glm-5.3-flash", "old-model", "cline-free", enabled = true))),
        )
        val added = ArrayList<String>()
        assertTrue(
            ModelRulesSeeds.seedExtraAliases(
                sameProvider, "cline-free", "z-ai/glm-5.3-flash", listOf("x"), added,
            ),
        )
        assertTrue(added.isEmpty())
        assertEquals(
            listOf(
                mapping("glm-5.3-flash", "old-model", "cline-free", enabled = true),
                mapping("glm-5.3-flash", "z-ai/glm-5.3-flash", "cline-free", enabled = false),
            ),
            sameProvider.mappings,
        )

        val global = MutableModelRules(
            ModelRules(mappings = listOf(mapping("glm-5.3-flash", "old-model", null, enabled = true))),
        )
        assertTrue(
            ModelRulesSeeds.seedExtraAliases(global, "cline-free", "z-ai/glm-5.3-flash", listOf("x"), added),
        )
        assertEquals(mapping("glm-5.3-flash", "old-model", null, enabled = true), global.mappings[0])
        assertEquals(mapping("glm-5.3-flash", "z-ai/glm-5.3-flash", "cline-free", enabled = false), global.mappings[1])

        // A mapping for another provider does not occupy the alias.
        val otherProvider = MutableModelRules(
            ModelRules(mappings = listOf(mapping("glm-5.3-flash", "old-model", "other", enabled = true))),
        )
        val added3 = ArrayList<String>()
        assertTrue(
            ModelRulesSeeds.seedExtraAliases(
                otherProvider, "cline-free", "z-ai/glm-5.3-flash", listOf("x"), added3,
            ),
        )
        assertEquals(listOf("glm-5.3-flash → z-ai/glm-5.3-flash"), added3)
        assertEquals(mapping("glm-5.3-flash", "z-ai/glm-5.3-flash", "cline-free", enabled = true), otherProvider.mappings[1])

        // An identical existing mapping is not duplicated, but the marker is still recorded.
        val identical = MutableModelRules(
            ModelRules(
                mappings = listOf(
                    mapping("glm-5.3-flash", "Z-AI/GLM-5.3-FLASH", "cline-free", enabled = false),
                ),
            ),
        )
        val added4 = ArrayList<String>()
        assertTrue(
            ModelRulesSeeds.seedExtraAliases(
                identical, "cline-free", "z-ai/glm-5.3-flash", listOf("x"), added4,
            ),
        )
        assertEquals(1, identical.mappings.size)
        assertTrue(added4.isEmpty())
        assertEquals(listOf("cline-free:z-ai/glm-5.3-flash#alias:glm-5.3-flash"), identical.seeded)
    }

    // ---- retired whitelist seeds + whitelist migration --------------------

    @Test
    fun retiredDefaultSeedsReturnNull() {
        assertNull(ModelRulesSeeds.seedQoderDefaults("qoder", "Qoder", listOf("m1")))
        assertNull(ModelRulesSeeds.seedWorkbuddyDefaults("workbuddy", listOf("m1")))
        assertEquals(
            listOf("hy3", "hy4-preview-f", "deepseek-v4.1-flash"),
            ModelRulesSeeds.WORKBUDDY_DEFAULT_ENABLED,
        )
    }

    @Test
    fun migrateQoderDefaultEnabledReopensSeededEntriesOnce() {
        val initial = ModelRules(
            disabled = listOf(
                ModelRuleEntry(null, "m1"),
                ModelRuleEntry("qoder", "m1"),
                ModelRuleEntry("qoder-intl", "m2"),
                ModelRuleEntry("qoder", "m3"),
                ModelRuleEntry("other", "x"),
            ),
            seeded = listOf("qoder:m1", "qoder-intl:m2", "other:x"),
        )
        val persisted = ArrayList<ModelRules>()
        val store = store(initial) { next ->
            persisted.add(next)
            true
        }
        val message = ModelRulesSeeds.migrateQoderDefaultEnabled(store)
        assertEquals(
            "🧩 Qoder 迁移: 重新打开 2 个被旧白名单误关的模型 [qoder/m1, qoder-intl/m2]",
            message,
        )
        val rules = store.snapshot()
        assertEquals(
            listOf(
                ModelRuleEntry(null, "m1"),
                ModelRuleEntry("qoder", "m3"),
                ModelRuleEntry("other", "x"),
            ),
            rules.disabled,
        )
        assertEquals(
            listOf("qoder:m1", "qoder-intl:m2", "other:x", "migration:qoder-visibility-v1"),
            rules.seeded,
        )
        assertEquals(1, persisted.size)

        // Second run: marker present -> None, nothing persisted.
        assertNull(ModelRulesSeeds.migrateQoderDefaultEnabled(store))
        assertEquals(1, persisted.size)
    }

    @Test
    fun migrateWhitelistDisabledMarksEvenWhenNothingReopened() {
        val store = store(ModelRules(disabled = listOf(ModelRuleEntry("qoder", "m3"))))
        assertNull(ModelRulesSeeds.migrateQoderDefaultEnabled(store))
        // The marker is recorded even though the reopened list is empty.
        assertEquals(listOf("migration:qoder-visibility-v1"), store.snapshot().seeded)
        assertEquals(listOf(ModelRuleEntry("qoder", "m3")), store.snapshot().disabled)
        // Marker comparison is ASCII case-insensitive.
        val marked = store(ModelRules(seeded = listOf("MIGRATION:QODER-VISIBILITY-V1")))
        assertNull(ModelRulesSeeds.migrateQoderDefaultEnabled(marked))
        assertTrue(marked.snapshot().seeded.size == 1)
    }

    @Test
    fun migrateWorkbuddyDefaultEnabledUsesIntlProviderAndOwnMarker() {
        val initial = ModelRules(
            disabled = listOf(
                ModelRuleEntry("workbuddy", "m1"),
                ModelRuleEntry("WorkBuddy-Intl", "M2"),
                ModelRuleEntry("qoder", "m1"),
                ModelRuleEntry(null, "m1"),
            ),
            seeded = listOf("workbuddy:m1", "workbuddy-intl:m2", "qoder:m1"),
        )
        val store = store(initial)
        val message = ModelRulesSeeds.migrateWorkbuddyDefaultEnabled(store)
        assertEquals(
            "🧩 WorkBuddy 迁移: 重新打开 2 个被旧白名单误关的模型 [workbuddy/m1, WorkBuddy-Intl/M2]",
            message,
        )
        assertEquals(
            listOf(ModelRuleEntry("qoder", "m1"), ModelRuleEntry(null, "m1")),
            store.snapshot().disabled,
        )
        assertEquals(
            listOf("workbuddy:m1", "workbuddy-intl:m2", "qoder:m1", "migration:workbuddy-visibility-v1"),
            store.snapshot().seeded,
        )
        // WorkBuddy's migration does not set Qoder's marker and vice versa.
        assertNull(ModelRulesSeeds.migrateWorkbuddyDefaultEnabled(store))
    }

    @Test
    fun migrateWhitelistDisabledReturnsNullOnPersistFailure() {
        val initial = ModelRules(
            disabled = listOf(ModelRuleEntry("qoder", "m1")),
            seeded = listOf("qoder:m1"),
        )
        val store = store(initial) { false }
        assertNull(ModelRulesSeeds.migrateQoderDefaultEnabled(store))
        assertEquals(initial, store.snapshot())
    }

    // ---- seed_hidden_disabled ---------------------------------------------

    @Test
    fun seedHiddenDisabledDisablesOnlyHiddenUnseenDefaultEnabledModels() {
        val initial = ModelRules(
            disabled = listOf(ModelRuleEntry("p", "already")),
            mappings = listOf(mapping("bound-visible", "p-bound", "p", enabled = true)),
        )
        val store = store(initial)
        val message = ModelRulesSeeds.seedHiddenDisabled(
            store,
            "p",
            "Demo",
            listOf(
                " h1 " to "hidden",
                "h2" to "visible",
                "" to "hidden",
                "h3" to "hidden",
                "already" to "hidden",
                "H1" to "hidden",
            ),
        )
        assertEquals("🧩 Demo可见性规则: 默认关闭 2 个不可见模型 [h1, h3]", message)
        assertEquals(
            listOf(
                ModelRuleEntry("p", "already"),
                ModelRuleEntry("p", "h1"),
                ModelRuleEntry("p", "h3"),
            ),
            store.snapshot().disabled,
        )
        assertEquals(
            listOf("visibility:p:h1", "visibility:p:h3", "visibility:p:already"),
            store.snapshot().seeded,
        )
        // Second run: every marker is present, so nothing is recorded or disabled.
        assertNull(
            ModelRulesSeeds.seedHiddenDisabled(store, "p", "Demo", listOf("h1" to "hidden")),
        )
        assertEquals(3, store.snapshot().disabled.size)
        assertEquals(
            listOf("visibility:p:h1", "visibility:p:h3", "visibility:p:already"),
            store.snapshot().seeded,
        )
        // A new hidden model is still marked and disabled; a visible one is not marked at all.
        assertEquals(
            "🧩 Demo可见性规则: 默认关闭 1 个不可见模型 [h4]",
            ModelRulesSeeds.seedHiddenDisabled(store, "p", "Demo", listOf("h4" to "hidden", "h5" to "visible")),
        )
        assertEquals(
            listOf("visibility:p:h1", "visibility:p:h3", "visibility:p:already", "visibility:p:h4"),
            store.snapshot().seeded,
        )
        assertEquals(4, store.snapshot().disabled.size)
    }

    @Test
    fun seedHiddenDisabledSkipsModelsAlreadyOffAndKeepsProviderUntrimmed() {
        val initial = ModelRules(
            mappings = listOf(
                mapping("m", "m", "p", enabled = false),
                mapping("bound", "t", "p", enabled = true),
            ),
        )
        val store = store(initial)
        // "m" is default-disabled through its disabled default binding -> marker only, no entry.
        // "bound" has an enabled mapping of another name; it is still default-enabled, so hidden disables it.
        val message = ModelRulesSeeds.seedHiddenDisabled(
            store,
            "p",
            "L",
            listOf("m" to "hidden", "bound" to "hidden"),
        )
        assertEquals("🧩 L可见性规则: 默认关闭 1 个不可见模型 [bound]", message)
        assertEquals(
            listOf("visibility:p:m", "visibility:p:bound"),
            store.snapshot().seeded,
        )
        assertEquals(
            listOf(ModelRuleEntry("p", "bound")),
            store.snapshot().disabled,
        )

        // The provider is used verbatim (not trimmed) for both the marker key and the entries.
        val raw = store()
        val rawMessage = ModelRulesSeeds.seedHiddenDisabled(raw, " p ", "X", listOf("x" to "hidden"))
        assertEquals("🧩 X可见性规则: 默认关闭 1 个不可见模型 [x]", rawMessage)
        assertEquals(listOf("visibility: p :x"), raw.snapshot().seeded)
        assertEquals(listOf(ModelRuleEntry(" p ", "x")), raw.snapshot().disabled)
    }

    @Test
    fun seedHiddenDisabledReturnsNullWhenNothingDisabledOrOnPersistFailure() {
        // Every model already disabled: markers recorded, no message, still persisted.
        val store = store(ModelRules(disabled = listOf(ModelRuleEntry("p", "m"))))
        assertNull(ModelRulesSeeds.seedHiddenDisabled(store, "p", "L", listOf("m" to "hidden")))
        assertEquals(listOf("visibility:p:m"), store.snapshot().seeded)

        // Persist failure: no message, snapshot untouched.
        val failing = store(ModelRules.DEFAULT) { false }
        assertNull(ModelRulesSeeds.seedHiddenDisabled(failing, "p", "L", listOf("m" to "hidden")))
        assertEquals(ModelRules.DEFAULT, failing.snapshot())
    }

    // ---- catalog auto-enable bookkeeping ----------------------------------

    @Test
    fun applyCatalogAutoEnableMigrationMarksSeenIdsAndInitKeys() {
        val rules = MutableModelRules(ModelRules(seeded = listOf("seen:p:m1")))
        val marked = ModelRulesSeeds.applyCatalogAutoEnableMigration(
            rules,
            listOf(
                " p " to listOf(" m1 ", "m2", "", "M1"),
                "   " to listOf("ignored"),
                "q" to listOf("x"),
            ),
        )
        assertEquals(2, marked)
        assertEquals(
            listOf("seen:p:m1", "seen:p:m2", "seen-init:p", "seen:q:x", "seen-init:q"),
            rules.seeded,
        )

        // A provider whose init key is already present is skipped entirely, even for new ids.
        val again = ModelRulesSeeds.applyCatalogAutoEnableMigration(
            rules,
            listOf("p" to listOf("m3"), "q" to listOf("y")),
        )
        assertEquals(0, again)
        assertEquals(
            listOf("seen:p:m1", "seen:p:m2", "seen-init:p", "seen:q:x", "seen-init:q"),
            rules.seeded,
        )
    }

    @Test
    fun migrateCatalogAutoEnablePersistsMarksAndReportsMessage() {
        val persisted = ArrayList<ModelRules>()
        val store = store { next ->
            persisted.add(next)
            true
        }
        val entries = listOf(
            "builtin" to listOf("m1", "m2"),
            "workbuddy" to listOf("old-a", "old-b"),
        )
        val message = ModelRulesSeeds.migrateCatalogAutoEnable(store, entries)
        assertEquals("🧩 模型默认策略迁移: 已保留 4 个历史已发现模型的当前启停状态", message)
        assertEquals(
            listOf(
                "seen:builtin:m1",
                "seen:builtin:m2",
                "seen-init:builtin",
                "seen:workbuddy:old-a",
                "seen:workbuddy:old-b",
                "seen-init:workbuddy",
            ),
            store.snapshot().seeded,
        )
        assertEquals(1, persisted.size)

        // Second run (even with more ids for the marked providers) is a silent no-op.
        assertNull(ModelRulesSeeds.migrateCatalogAutoEnable(store, entries + listOf("builtin" to listOf("m3"))))
        assertEquals(1, persisted.size)
        assertEquals(6, store.snapshot().seeded.size)
    }

    @Test
    fun migrateCatalogAutoEnableZeroNewMarkersIsSilentButStillMarks() {
        // A fresh provider with an empty id list records its init key; marked == 0 -> None.
        val store = store()
        assertNull(ModelRulesSeeds.migrateCatalogAutoEnable(store, listOf("p" to emptyList())))
        assertEquals(listOf("seen-init:p"), store.snapshot().seeded)

        // Persist failure -> None and untouched snapshot.
        val failing = store(ModelRules(seeded = listOf("x"))) { false }
        assertNull(ModelRulesSeeds.migrateCatalogAutoEnable(failing, listOf("p" to listOf("m1"))))
        assertEquals(listOf("x"), failing.snapshot().seeded)
    }

    @Test
    fun applyNewCatalogModelsDisabledDisablesFirstSightings() {
        val rules = MutableModelRules()
        val disabled = ModelRulesSeeds.applyNewCatalogModelsDisabled(
            rules,
            "p",
            listOf("n1", " n2 ", "", "n1"),
        )
        assertEquals(listOf("n1", "n2"), disabled)
        assertEquals(
            listOf("seen:p:n1", "seen:p:n2", "seen-init:p"),
            rules.seeded,
        )
        assertEquals(
            listOf(ModelRuleEntry("p", "n1"), ModelRuleEntry("p", "n2")),
            rules.disabled,
        )

        // Already seen ids are skipped; new ones are disabled.
        val second = ModelRulesSeeds.applyNewCatalogModelsDisabled(rules, "p", listOf("n1", "n3"))
        assertEquals(listOf("n3"), second)
        assertEquals(
            listOf("seen:p:n1", "seen:p:n2", "seen-init:p", "seen:p:n3"),
            rules.seeded,
        )
        assertEquals(3, rules.disabled.size)
    }

    @Test
    fun applyNewCatalogModelsDisabledRespectsAutoEnableAndExistingDisabled() {
        // autoEnableNewModels=true: seen keys are recorded without disabling.
        val auto = MutableModelRules(ModelRules(autoEnableNewModels = true))
        assertTrue(ModelRulesSeeds.applyNewCatalogModelsDisabled(auto, "p", listOf("a", "b")).isEmpty())
        assertEquals(listOf("seen:p:a", "seen:p:b", "seen-init:p"), auto.seeded)
        assertTrue(auto.disabled.isEmpty())

        // A model already disabled (e.g. by a global entry) is not added again / not reported.
        val pre = MutableModelRules(ModelRules(disabled = listOf(ModelRuleEntry(null, "g"))))
        assertTrue(ModelRulesSeeds.applyNewCatalogModelsDisabled(pre, "p", listOf("g")).isEmpty())
        assertEquals(listOf("seen:p:g", "seen-init:p"), pre.seeded)
        assertEquals(listOf(ModelRuleEntry(null, "g")), pre.disabled)

        // Provider is trimmed inside the function; blank provider / empty ids are no-ops.
        val trimmed = MutableModelRules()
        val disabled = ModelRulesSeeds.applyNewCatalogModelsDisabled(trimmed, " p ", listOf("x"))
        assertEquals(listOf("x"), disabled)
        assertEquals(listOf("seen:p:x", "seen-init:p"), trimmed.seeded)

        val blank = MutableModelRules(ModelRules(seeded = listOf("x")))
        assertTrue(ModelRulesSeeds.applyNewCatalogModelsDisabled(blank, "   ", listOf("a")).isEmpty())
        assertTrue(ModelRulesSeeds.applyNewCatalogModelsDisabled(blank, "p", emptyList()).isEmpty())
        assertEquals(listOf("x"), blank.seeded)
    }

    @Test
    fun seedNewCatalogModelsDisabledPersistsAndReports() {
        val persisted = ArrayList<ModelRules>()
        val store = store { next ->
            persisted.add(next)
            true
        }
        val message = ModelRulesSeeds.seedNewCatalogModelsDisabled(store, " p ", "Demo", listOf("n1", " n2 "))
        assertEquals("🧩 Demo 新发现 2 个模型，已按默认关闭策略停用（可在模型管理中按需开启）", message)
        assertEquals(
            listOf(ModelRuleEntry("p", "n1"), ModelRuleEntry("p", "n2")),
            store.snapshot().disabled,
        )
        assertEquals(listOf("seen:p:n1", "seen:p:n2", "seen-init:p"), store.snapshot().seeded)
        assertEquals(1, persisted.size)

        // Second call with already seen ids: nothing disabled, no message, no extra write.
        assertNull(ModelRulesSeeds.seedNewCatalogModelsDisabled(store, "p", "Demo", listOf("n1")))
        assertEquals(1, persisted.size)
    }

    @Test
    fun seedNewCatalogModelsDisabledSilentBranches() {
        // Blank provider or empty ids: no message and no write at all.
        val untouched = store()
        assertNull(ModelRulesSeeds.seedNewCatalogModelsDisabled(untouched, "   ", "Demo", listOf("n1")))
        assertNull(ModelRulesSeeds.seedNewCatalogModelsDisabled(untouched, "p", "Demo", emptyList()))
        assertEquals(ModelRules.DEFAULT, untouched.snapshot())

        // autoEnableNewModels=true: markers are recorded (persisted) but no message is returned.
        val auto = store(ModelRules(autoEnableNewModels = true))
        assertNull(ModelRulesSeeds.seedNewCatalogModelsDisabled(auto, "p", "Demo", listOf("n1")))
        assertEquals(listOf("seen:p:n1", "seen-init:p"), auto.snapshot().seeded)
        assertTrue(auto.snapshot().disabled.isEmpty())

        // Persist failure: None and snapshot untouched.
        val failing = store(ModelRules.DEFAULT) { false }
        assertNull(ModelRulesSeeds.seedNewCatalogModelsDisabled(failing, "p", "Demo", listOf("n1")))
        assertEquals(ModelRules.DEFAULT, failing.snapshot())
    }

    // ---- seed_cline_defaults ----------------------------------------------

    @Test
    fun seedClineDefaultsAddsFriendlyAliasesAndMarkers() {
        val store = store()
        val ids = listOf(
            "cline-free/deepseek-v4.1-flash",
            " z-ai/glm-5.3-flash ",
            "cline-pass/glm-5.3-flash",
            "another-model",
            "cline-free/",
            "deepseek-v4.1-flash",
        )
        val message = ModelRulesSeeds.seedClineDefaults(store, "cline-free", ids)
        assertEquals("🧩 Cline 模型默认映射: [glm-5.3-flash → z-ai/glm-5.3-flash]", message)
        val rules = store.snapshot()
        // Only the extra alias survives: the channel-prefixed ids collide with the hand-picked
        // alias or with another id in the list; the bare deepseek id collides with its own alias.
        assertEquals(
            listOf(mapping("glm-5.3-flash", "z-ai/glm-5.3-flash", "cline-free", enabled = true)),
            rules.mappings,
        )
        assertEquals(
            listOf(
                "cline-free:cline-free/deepseek-v4.1-flash#alias:deepseek-v4.1-flash",
                "cline-free:cline-free/deepseek-v4.1-flash",
                "cline-free:z-ai/glm-5.3-flash#alias:glm-5.3-flash",
                "cline-free:z-ai/glm-5.3-flash",
                "cline-free:cline-pass/glm-5.3-flash",
                "cline-free:another-model",
                "cline-free:cline-free/",
                "cline-free:deepseek-v4.1-flash",
            ),
            rules.seeded,
        )

        // Idempotent: every id is seeded now, so a second run reports nothing.
        assertNull(ModelRulesSeeds.seedClineDefaults(store, "cline-free", ids))
        assertEquals(rules, store.snapshot())
    }

    @Test
    fun seedClineDefaultsPassPoolAndUnknownProviderFallback() {
        val passStore = store()
        val passMessage = ModelRulesSeeds.seedClineDefaults(
            passStore,
            "cline-pass",
            listOf("cline-free/vendor-model", "vendor/model", "plain:free"),
        )
        assertEquals("🧩 Cline 模型默认映射: [vendor-model → cline-free/vendor-model]", passMessage)
        assertEquals(
            listOf(mapping("vendor-model", "cline-free/vendor-model", "cline-pass", enabled = true)),
            passStore.snapshot().mappings,
        )
        assertEquals(
            listOf(
                "cline-pass:cline-free/vendor-model",
                "cline-pass:vendor/model",
                "cline-pass:plain:free",
            ),
            passStore.snapshot().seeded,
        )

        // Unknown provider ids fall back to the Pass pool (no bare-id alias), but still record markers.
        val unknown = store()
        val unknownMessage = ModelRulesSeeds.seedClineDefaults(unknown, "cline", listOf("cline-free/z"))
        // "cline-free/z" carries a channel prefix, which is stripped in every pool.
        assertEquals("🧩 Cline 模型默认映射: [z → cline-free/z]", unknownMessage)
        assertEquals(
            listOf(mapping("z", "cline-free/z", "cline", enabled = true)),
            unknown.snapshot().mappings,
        )
    }

    @Test
    fun seedClineDefaultsSkipsOccupiedAliasesAndSurvivesPersistFailure() {
        val initial = ModelRules(
            mappings = listOf(mapping("glm-5.3-flash", "someone-elses-model", "cline-free", enabled = true)),
        )
        val store = store(initial)
        assertNull(ModelRulesSeeds.seedClineDefaults(store, "cline-free", listOf("z-ai/glm-5.3-flash")))
        // Alias already occupied by the provider: the extra-alias pass appends a second mapping
        // for the new target with enabled=false (upstream push with `enabled: !occupied`), the
        // generic seed pass adds no mapping, and the seed markers are recorded.
        assertEquals(
            listOf(
                mapping("glm-5.3-flash", "someone-elses-model", "cline-free", enabled = true),
                mapping("glm-5.3-flash", "z-ai/glm-5.3-flash", "cline-free", enabled = false),
            ),
            store.snapshot().mappings,
        )
        assertEquals(
            listOf(
                "cline-free:z-ai/glm-5.3-flash#alias:glm-5.3-flash",
                "cline-free:z-ai/glm-5.3-flash",
            ),
            store.snapshot().seeded,
        )

        // Already seeded ids add nothing and return None.
        assertNull(ModelRulesSeeds.seedClineDefaults(store, "cline-free", listOf("z-ai/glm-5.3-flash")))

        // Persist failure: None and untouched snapshot.
        val failing = store(ModelRules.DEFAULT) { false }
        assertNull(ModelRulesSeeds.seedClineDefaults(failing, "cline-free", listOf("z-ai/glm-5.3-flash")))
        assertEquals(ModelRules.DEFAULT, failing.snapshot())
    }

    @Test
    fun seedClineDefaultsAliasInvalidWhenDerivedNameIsNotAliasSafe() {
        val store = store()
        // Derived alias "中文" fails alias_valid; the seed marker is still recorded.
        assertNull(ModelRulesSeeds.seedClineDefaults(store, "cline-free", listOf("vendor/中文")))
        assertTrue(store.snapshot().mappings.isEmpty())
        assertEquals(listOf("cline-free:vendor/中文"), store.snapshot().seeded)
    }

    // ---- migrate_cline_split ----------------------------------------------

    private fun clineSplitInitial(): ModelRules = ModelRules(
        disabled = listOf(
            ModelRuleEntry("cline", "cline-free/model-a"),
            ModelRuleEntry("cline", "cline-pass/model-b"),
            ModelRuleEntry("cline", "plain-model"),
            ModelRuleEntry("other", "cline-free/x"),
        ),
        mappings = listOf(
            mapping("alias1", "cline-free/model-a", "cline", enabled = true),
            mapping("alias2", "z-ai/glm-5.3-flash", "cline", enabled = false, reasoning = "high"),
            mapping("alias3", "cline-pass/model-b", null, enabled = true),
            mapping("alias4", "z-ai/glm-5.3-flash", null, enabled = true),
            mapping("alias5", "cline-free/model-a", "other", enabled = true),
        ),
        seeded = listOf(
            "cline:cline-free/model-a",
            "cline:z-ai/glm-5.3-flash#alias:glm-5.3-flash",
            "other:cline-free/x",
            "cline-pass:cline-free/model-b",
        ),
    )

    @Test
    fun migrateClineSplitRenamesLegacyKeysInPlace() {
        val persisted = ArrayList<ModelRules>()
        val store = store(clineSplitInitial()) { next ->
            persisted.add(next)
            true
        }
        val (outcome, message) = ModelRulesSeeds.migrateClineSplit(store)
        assertEquals(ModelRuleSplitOutcome.DONE, outcome)
        assertTrue(outcome.allowsMarkingDone)
        assertEquals(
            "🔀 Cline 已拆为 Cline Free / Cline Pass 两家，存量规则已迁移（禁用 3 条；映射 2 条改名 / 1 条补归属；种子标记 2 条）",
            message,
        )
        val rules = store.snapshot()
        assertEquals(
            listOf(
                ModelRuleEntry("cline-free", "cline-free/model-a"),
                ModelRuleEntry("cline-pass", "cline-pass/model-b"),
                ModelRuleEntry("cline-pass", "plain-model"),
                ModelRuleEntry("other", "cline-free/x"),
            ),
            rules.disabled,
        )
        assertEquals(
            listOf(
                mapping("alias1", "cline-free/model-a", "cline-free", enabled = true),
                mapping("alias2", "z-ai/glm-5.3-flash", "cline-pass", enabled = false, reasoning = "high"),
                mapping("alias3", "cline-pass/model-b", "cline-pass", enabled = true),
                mapping("alias4", "z-ai/glm-5.3-flash", null, enabled = true),
                mapping("alias5", "cline-free/model-a", "other", enabled = true),
            ),
            rules.mappings,
        )
        assertEquals(
            listOf(
                "cline-free:cline-free/model-a",
                "cline-pass:z-ai/glm-5.3-flash#alias:glm-5.3-flash",
                "other:cline-free/x",
                "cline-pass:cline-free/model-b",
            ),
            rules.seeded,
        )
        assertEquals(1, persisted.size)

        // Idempotent: no legacy keys remain -> NOTHING, message None, no extra persist.
        val (again, againMessage) = ModelRulesSeeds.migrateClineSplit(store)
        assertEquals(ModelRuleSplitOutcome.NOTHING, again)
        assertNull(againMessage)
        assertEquals(1, persisted.size)
        assertEquals(rules, store.snapshot())
    }

    @Test
    fun migrateClineSplitIgnoresLegacyKeysWithDifferentCase() {
        val initial = ModelRules(
            disabled = listOf(ModelRuleEntry("Cline", "cline-free/a")),
            mappings = listOf(mapping("m", "cline-free/a", "CLINE", enabled = true)),
            seeded = listOf("CLINE:cline-free/a"),
        )
        val store = store(initial)
        val (outcome, message) = ModelRulesSeeds.migrateClineSplit(store)
        assertEquals(ModelRuleSplitOutcome.NOTHING, outcome)
        assertNull(message)
        assertEquals(initial, store.snapshot())
    }

    @Test
    fun migrateClineSplitFailureReportsSummaryAndKeepsSnapshot() {
        val initial = clineSplitInitial()
        val store = store(initial) { false }
        val (outcome, message) = ModelRulesSeeds.migrateClineSplit(store)
        assertEquals(ModelRuleSplitOutcome.FAILED, outcome)
        assertFalse(outcome.allowsMarkingDone)
        assertEquals(
            "⚠️  Cline 拆池的模型规则迁移未能落盘（禁用 3 条；映射 2 条改名 / 1 条补归属；种子标记 2 条）：下次启动会重试",
            message,
        )
        assertEquals(initial, store.snapshot())
    }

    @Test
    fun migrateClineSplitOnlyMappingOrSeedSummaryParts() {
        // Only a global mapping carrying a channel prefix: only the "映射 0 条改名 / 1 条补归属" part.
        val store = store(ModelRules(mappings = listOf(mapping("alias", "cline-pass/x", null, enabled = true))))
        val (outcome, message) = ModelRulesSeeds.migrateClineSplit(store)
        assertEquals(ModelRuleSplitOutcome.DONE, outcome)
        assertEquals(
            "🔀 Cline 已拆为 Cline Free / Cline Pass 两家，存量规则已迁移（映射 0 条改名 / 1 条补归属）",
            message,
        )
        assertEquals(
            listOf(mapping("alias", "cline-pass/x", "cline-pass", enabled = true)),
            store.snapshot().mappings,
        )

        // Only seed markers.
        val seedStore = store(ModelRules(seeded = listOf("cline:z-ai/glm-5.3-flash")))
        val (seedOutcome, seedMessage) = ModelRulesSeeds.migrateClineSplit(seedStore)
        assertEquals(ModelRuleSplitOutcome.DONE, seedOutcome)
        assertEquals(
            "🔀 Cline 已拆为 Cline Free / Cline Pass 两家，存量规则已迁移（种子标记 1 条）",
            seedMessage,
        )
        assertEquals(listOf("cline-pass:z-ai/glm-5.3-flash"), seedStore.snapshot().seeded)
    }

    // ---- migrate_workbuddy_split ------------------------------------------

    private fun workbuddySplitInitial(): ModelRules = ModelRules(
        disabled = listOf(
            ModelRuleEntry("workbuddy", "m1"),
            ModelRuleEntry("workbuddy", "m3"),
            ModelRuleEntry("workbuddy-intl", "m2"),
            ModelRuleEntry("other", "m9"),
        ),
        mappings = listOf(
            mapping("alias1", "m1", "workbuddy", enabled = false, reasoning = "high"),
            mapping("alias2", "m2", "WorkBuddy", enabled = true),
            mapping("alias1", "m1", "workbuddy-intl", enabled = true),
            mapping("alias3", "m3", "workbuddy", enabled = false),
        ),
        custom = listOf(
            ModelRuleCustomModel("workbuddy", "c1"),
            ModelRuleCustomModel("workbuddy-intl", "c1"),
            ModelRuleCustomModel("WORKBUDDY", "c2"),
            ModelRuleCustomModel("workbuddy-intl", "c2"),
            ModelRuleCustomModel("workbuddy", "c3"),
        ),
        capabilities = listOf(
            cap("workbuddy", "m1", linkedMapOf("maxInputTokens" to JsonPrimitive(100L))),
            cap("workbuddy-intl", "m1", linkedMapOf("maxInputTokens" to JsonPrimitive(50L))),
            cap("workbuddy", "m4", linkedMapOf("supportsToolCall" to JsonPrimitive(true))),
        ),
        seeded = listOf(
            "workbuddy:m1",
            "workbuddy:m2#alias:short",
            "workbuddy-intl:m-chat",
            "other:z",
            "workbuddy:m-chat",
        ),
    )

    @Test
    fun migrateWorkbuddySplitCopiesDomesticRulesToIntl() {
        val persisted = ArrayList<ModelRules>()
        val store = store(workbuddySplitInitial()) { next ->
            persisted.add(next)
            true
        }
        val (outcome, message) = ModelRulesSeeds.migrateWorkbuddySplit(store)
        assertEquals(ModelRuleSplitOutcome.DONE, outcome)
        assertTrue(outcome.allowsMarkingDone)
        assertEquals(
            "🔀 WorkBuddy 已拆为国内版 / 国际版两家，存量模型规则已同步（启停同步 3 条；映射 1 条；自定义模型 1 条；能力位 1 条；种子标记 2 条）" +
                "—— 两家的启用、别名与能力位保持一致",
            message,
        )
        val rules = store.snapshot()
        assertEquals(
            listOf(
                ModelRuleEntry("workbuddy", "m1"),
                ModelRuleEntry("workbuddy", "m3"),
                ModelRuleEntry("other", "m9"),
                ModelRuleEntry("workbuddy-intl", "m1"),
                ModelRuleEntry("workbuddy-intl", "m3"),
            ),
            rules.disabled,
        )
        // Only rows whose provider is exactly "workbuddy" (or its already-international copy) are
        // copied; the "WorkBuddy" row keeps its own provider and the alias1 duplicate is skipped.
        assertEquals(
            listOf(
                mapping("alias1", "m1", "workbuddy", enabled = false, reasoning = "high"),
                mapping("alias2", "m2", "WorkBuddy", enabled = true),
                mapping("alias1", "m1", "workbuddy-intl", enabled = true),
                mapping("alias3", "m3", "workbuddy", enabled = false),
                mapping("alias3", "m3", "workbuddy-intl", enabled = false),
            ),
            rules.mappings,
        )
        assertEquals(
            listOf(
                ModelRuleCustomModel("workbuddy", "c1"),
                ModelRuleCustomModel("workbuddy-intl", "c1"),
                ModelRuleCustomModel("WORKBUDDY", "c2"),
                ModelRuleCustomModel("workbuddy-intl", "c2"),
                ModelRuleCustomModel("workbuddy", "c3"),
                ModelRuleCustomModel("workbuddy-intl", "c3"),
            ),
            rules.custom,
        )
        assertEquals(
            listOf(
                cap("workbuddy", "m1", linkedMapOf("maxInputTokens" to JsonPrimitive(100L))),
                cap("workbuddy-intl", "m1", linkedMapOf("maxInputTokens" to JsonPrimitive(50L))),
                cap("workbuddy", "m4", linkedMapOf("supportsToolCall" to JsonPrimitive(true))),
                cap("workbuddy-intl", "m4", linkedMapOf("supportsToolCall" to JsonPrimitive(true))),
            ),
            rules.capabilities,
        )
        assertEquals(
            listOf(
                "workbuddy:m1",
                "workbuddy:m2#alias:short",
                "workbuddy-intl:m-chat",
                "other:z",
                "workbuddy:m-chat",
                "workbuddy-intl:m1",
                "workbuddy-intl:m2#alias:short",
            ),
            rules.seeded,
        )
        assertEquals(1, persisted.size)

        // Idempotent: everything domestic already has an international twin -> NOTHING, no write.
        val (again, againMessage) = ModelRulesSeeds.migrateWorkbuddySplit(store)
        assertEquals(ModelRuleSplitOutcome.NOTHING, again)
        assertNull(againMessage)
        assertEquals(1, persisted.size)
        assertEquals(rules, store.snapshot())
    }

    @Test
    fun migrateWorkbuddySplitStateSyncUsesCaseInsensitiveMatches() {
        val initial = ModelRules(
            disabled = listOf(
                ModelRuleEntry(null, "m1"),
                ModelRuleEntry("WORKBUDDY", "m2"),
                ModelRuleEntry("workbuddy-intl", "m3"),
            ),
            seeded = listOf(
                "workbuddy:m1",
                "workbuddy:m2",
                "workbuddy:m3",
                "workbuddy:m4",
            ),
        )
        val store = store(initial)
        val (outcome, message) = ModelRulesSeeds.migrateWorkbuddySplit(store)
        assertEquals(ModelRuleSplitOutcome.DONE, outcome)
        assertEquals(
            "🔀 WorkBuddy 已拆为国内版 / 国际版两家，存量模型规则已同步（启停同步 2 条；种子标记 4 条）" +
                "—— 两家的启用、别名与能力位保持一致",
            message,
        )
        val rules = store.snapshot()
        // m1: global entry matches both providers -> no copy. m2: "WORKBUDDY" matches the domestic
        // provider case-insensitively -> copied to intl. m3: only intl disabled -> intl entry removed.
        assertEquals(
            listOf(
                ModelRuleEntry(null, "m1"),
                ModelRuleEntry("WORKBUDDY", "m2"),
                ModelRuleEntry("workbuddy-intl", "m2"),
            ),
            rules.disabled,
        )
        assertEquals(
            listOf(
                "workbuddy:m1",
                "workbuddy:m2",
                "workbuddy:m3",
                "workbuddy:m4",
                "workbuddy-intl:m1",
                "workbuddy-intl:m2",
                "workbuddy-intl:m3",
                "workbuddy-intl:m4",
            ),
            rules.seeded,
        )
    }

    @Test
    fun migrateWorkbuddySplitFailureReportsSummaryAndKeepsSnapshot() {
        val initial = workbuddySplitInitial()
        val store = store(initial) { false }
        val (outcome, message) = ModelRulesSeeds.migrateWorkbuddySplit(store)
        assertEquals(ModelRuleSplitOutcome.FAILED, outcome)
        assertFalse(outcome.allowsMarkingDone)
        assertEquals(
            "⚠️  WorkBuddy 拆家的模型规则同步未能落盘（启停同步 3 条；映射 1 条；自定义模型 1 条；能力位 1 条；种子标记 2 条）：下次启动会重试",
            message,
        )
        assertEquals(initial, store.snapshot())
    }

    @Test
    fun migrateWorkbuddySplitWithNothingToCopyIsSilent() {
        val initial = ModelRules(
            disabled = listOf(ModelRuleEntry("other", "x")),
            mappings = listOf(mapping("a", "t", "other", enabled = true)),
            seeded = listOf("other:x"),
        )
        val store = store(initial)
        val (outcome, message) = ModelRulesSeeds.migrateWorkbuddySplit(store)
        assertEquals(ModelRuleSplitOutcome.NOTHING, outcome)
        assertNull(message)
        assertEquals(initial, store.snapshot())
    }
}