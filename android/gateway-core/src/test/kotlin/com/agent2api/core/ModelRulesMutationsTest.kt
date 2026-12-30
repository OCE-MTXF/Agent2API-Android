package com.agent2api.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for `core/model_rules/mutations.rs` (ModelRulesMutations.kt): user-facing mutations and
 * the ModelRulesStore read-modify-write transaction.
 */
class ModelRulesMutationsTest {

    private fun m(id: String, name: String? = null) = buildJsonObject {
        put("id", id)
        if (name != null) put("name", name)
    }

    private val catalog = StaticModelRulesCatalog(
        listOf(
            "p" to listOf(m("m1"), m("m2"), m("t")),
            "q" to listOf(m("m1"), m("t2")),
            "r" to listOf(m("t")),
        ),
    )

    private fun store(
        initial: ModelRules = ModelRules.DEFAULT,
        cat: ModelRulesCatalog = catalog,
        groups: ModelRuleRoutingGroups = ModelRuleRoutingGroups.NONE,
        persist: (ModelRules) -> Boolean = { true },
    ): ModelRulesStore = ModelRulesStore(initial, cat, groups, persist)

    private fun expectGatewayError(status: Int, message: String, block: () -> Unit): GatewayError {
        val error = assertThrows(GatewayError::class.java) { block() }
        assertEquals(status, error.status)
        assertEquals(message, error.message)
        return error
    }

    private fun mapping(
        alias: String,
        target: String,
        provider: String? = null,
        enabled: Boolean = true,
        reasoning: String? = null,
        ownedBy: String? = null,
    ): ModelRuleMapping = ModelRuleMapping(alias, target, provider, reasoning, ownedBy, enabled)

    private fun saveFailedMessage(): String = "模型配置保存失败，本次修改未生效；请检查数据库与磁盘空间"

    // ---- set_state ---------------------------------------------------------

    @Test
    fun setStateTogglesDefaultBindingAndDisabledEntry() {
        val store = store()
        val disabled = store.setState("p", "m1", false)
        assertEquals(listOf(ModelRuleEntry("p", "m1")), disabled.disabled)
        assertEquals(listOf(mapping("m1", "m1", "p", enabled = false)), disabled.mappings)
        assertFalse(disabled.defaultEnabled("p", "m1"))
        assertEquals(disabled, store.snapshot())

        val enabled = store.setState("p", "M1", true)
        assertEquals(emptyList<ModelRuleEntry>(), enabled.disabled)
        assertEquals(listOf(mapping("m1", "m1", "p", enabled = true)), enabled.mappings)
        assertTrue(enabled.defaultEnabled("p", "m1"))
        assertEquals(enabled, store.snapshot())
    }

    @Test
    fun setStateNullEnabledIsNoOp() {
        val initial = ModelRules(
            disabled = listOf(ModelRuleEntry("p", "m1")),
            mappings = listOf(mapping("m1", "m1", "p", enabled = false)),
        )
        val store = store(initial)
        assertEquals(initial, store.setState("p", "m1", null))
        assertEquals(initial, store.setState(null, "m1", null))
        assertEquals(initial, store.snapshot())
    }

    @Test
    fun setStateRejectsModelsMissingFromTheProvidersManifest() {
        val store = store(ModelRules(disabled = listOf(ModelRuleEntry("p", "m1"))))
        expectGatewayError(404, "该提供商的清单里没有模型「ghost」") { store.setState("p", "ghost", false) }
        expectGatewayError(404, "该提供商的清单里没有模型「m1」") { store.setState("zz", "m1", false) }
        // Model m1 exists, but not in provider "r"; the owners list of m1 does not include r.
        expectGatewayError(404, "该提供商的清单里没有模型「m1」") { store.setState("r", "m1", false) }
        assertEquals(listOf(ModelRuleEntry("p", "m1")), store.snapshot().disabled)
    }

    @Test
    fun setStateWithoutProviderFansOutToEveryOwner() {
        val initial = ModelRules(disabled = listOf(ModelRuleEntry(null, "m1"), ModelRuleEntry("zz", "m1")))
        val store = store(initial)
        val off = store.setState(null, "m1", false)
        // Global + fan-out create one entry per owner; pre-existing entries for non-owners survive.
        assertEquals(
            listOf(
                ModelRuleEntry("zz", "m1"),
                ModelRuleEntry("p", "m1"),
                ModelRuleEntry("q", "m1"),
                ModelRuleEntry(null, "m1"),
            ),
            off.disabled,
        )
        assertEquals(
            listOf(mapping("m1", "m1", "p", enabled = false), mapping("m1", "m1", "q", enabled = false)),
            off.mappings,
        )
        assertFalse(off.defaultEnabled("p", "m1"))
        assertFalse(off.defaultEnabled("q", "m1"))

        val on = store.setState(null, "m1", true)
        // The global toggle path drops every disabled entry carrying the id (any provider).
        assertEquals(emptyList<ModelRuleEntry>(), on.disabled)
        assertEquals(
            listOf(mapping("m1", "m1", "p", enabled = true), mapping("m1", "m1", "q", enabled = true)),
            on.mappings,
        )
        assertTrue(on.defaultEnabled("p", "m1"))
        assertTrue(on.defaultEnabled("q", "m1"))
    }

    @Test
    fun setStateWithoutProviderOnNonOwnerModels() {
        val store = store()
        // "t2" is only carried by provider q.
        val off = store.setState("q", "t2", false)
        assertEquals(listOf(ModelRuleEntry("q", "t2")), off.disabled)
        val on = store.setState(null, "t2", true)
        assertEquals(emptyList<ModelRuleEntry>(), on.disabled)
        assertEquals(listOf(mapping("t2", "t2", "q", enabled = true)), on.mappings)
    }

    @Test
    fun setStateWithoutProviderAndUnknownIdRecordsGlobalDisabledEntry() {
        val store = store()
        // No owner exists, so the ownership check loop never runs; the global switch still records.
        val off = store.setState(null, "ghost", false)
        assertEquals(listOf(ModelRuleEntry(null, "ghost")), off.disabled)
        assertTrue(off.mappings.isEmpty())
        val on = store.setState(null, "ghost", true)
        assertEquals(emptyList<ModelRuleEntry>(), on.disabled)
        assertTrue(on.mappings.isEmpty())
    }

    // ---- set_auto_enable_new_models / set_states_batch --------------------

    @Test
    fun setAutoEnableNewModelsFlipsFlag() {
        val store = store()
        assertFalse(store.snapshot().autoEnableNewModels)
        assertTrue(store.setAutoEnableNewModels(true).autoEnableNewModels)
        assertTrue(store.snapshot().autoEnableNewModels)
        assertFalse(store.setAutoEnableNewModels(false).autoEnableNewModels)
    }

    @Test
    fun setStatesBatchValidatesProviderAndUnknownIdsAtomically() {
        val store = store()
        expectGatewayError(400, "缺少提供商 id") { store.setStatesBatch("  ", listOf("m1" to true)) }
        expectGatewayError(404, "该提供商的清单里没有模型「ghost」") {
            store.setStatesBatch("p", listOf("m1" to false, "ghost" to true))
        }
        assertEquals(ModelRules.DEFAULT, store.snapshot())
        assertEquals(emptyList<ModelRuleMapping>(), store.snapshot().mappings)
    }

    @Test
    fun setStatesBatchTogglesAndRecordsSeenMarkers() {
        val store = store()
        val first = store.setStatesBatch("p", listOf("  " to false, " m1 " to false, "" to true))
        assertEquals(listOf(ModelRuleEntry("p", "m1")), first.disabled)
        assertEquals(listOf(mapping("m1", "m1", "p", enabled = false)), first.mappings)
        assertEquals(listOf("seen:p:m1"), first.seeded)

        val second = store.setStatesBatch("p", listOf("m1" to false, "m1" to true))
        // Already seen: the marker is not duplicated; the last toggle wins.
        assertEquals(listOf("seen:p:m1"), second.seeded)
        assertEquals(emptyList<ModelRuleEntry>(), second.disabled)
        assertEquals(listOf(mapping("m1", "m1", "p", enabled = true)), second.mappings)

        val third = store.setStatesBatch(" q ", listOf("t2" to false))
        assertEquals(listOf("seen:p:m1", "seen:q:t2"), third.seeded)
        assertTrue(third.disabled.contains(ModelRuleEntry("q", "t2")))
        assertTrue(third.mappings.contains(mapping("t2", "t2", "q", enabled = false)))
    }

    @Test
    fun setStatesBatchRejectsProviderWithoutManifest() {
        val store = store()
        expectGatewayError(404, "该提供商的清单里没有模型「m1」") {
            store.setStatesBatch("zz", listOf("m1" to false))
        }
        assertEquals(ModelRules.DEFAULT, store.snapshot())
    }

    // ---- add_mapping -------------------------------------------------------

    @Test
    fun addMappingCreatesEnabledCustomAliasBinding() {
        val store = store()
        val rules = store.addMapping(alias = "fast", target = "t", provider = "p")
        assertEquals(emptyList<ModelRuleEntry>(), rules.disabled)
        assertEquals(listOf(mapping("fast", "t", "p", enabled = true)), rules.mappings)
        assertTrue(rules.defaultEnabled("p", "fast"))
        assertEquals(rules, store.snapshot())
    }

    @Test
    fun addMappingRejectsInvalidAliasNamesForNewBindings() {
        val store = store()
        val invalid = "映射名不能为空、不能含空格或换行，且不超过 128 个字符"
        expectGatewayError(400, invalid) { store.addMapping("bad alias", "t", provider = "p") }
        expectGatewayError(400, invalid) { store.addMapping("", "t", provider = "p") }
        expectGatewayError(400, invalid) { store.addMapping("x".repeat(129), "t", provider = "p") }
        assertEquals(ModelRules.DEFAULT, store.snapshot())

        // With create=false a missing non-default binding is reported as 404 before alias validation.
        expectGatewayError(404, "映射不存在: bad alias → t") {
            store.addMapping("bad alias", "t", provider = "p", create = false)
        }
        // An existing binding can always be updated, even if its alias would not be valid to create.
        val created = store(initial = ModelRules(mappings = listOf(mapping("bad alias", "t", "p", enabled = true))))
        created.addMapping("bad alias", "t", provider = "p", enabled = false)
        assertEquals(listOf(mapping("bad alias", "t", "p", enabled = false)), created.snapshot().mappings)
    }

    @Test
    fun addMappingCreateTrueRefusesDuplicatesAndDefaults() {
        val store = store()
        expectGatewayError(409, "模型 ID「t」已绑定到此上游模型，请直接使用已有绑定") {
            store.addMapping("t", "t", provider = "p", create = true)
        }
        store.addMapping("fast", "t", provider = "p", create = true)
        expectGatewayError(409, "模型 ID「fast」已绑定到此上游模型，请直接使用已有绑定") {
            store.addMapping("fast", "t", provider = "p", create = true)
        }
        expectGatewayError(404, "映射不存在: other → t") {
            store.addMapping("other", "t", provider = "p", create = false)
        }
        expectGatewayError(404, "映射不存在: nope → t") {
            store.addMapping("nope", "t", provider = "p", enabled = false)
        }
        assertEquals(listOf(mapping("fast", "t", "p", enabled = true)), store.snapshot().mappings)
    }

    @Test
    fun addMappingTogglesDefaultBindingThroughCreateFalseAndUpsert() {
        val store = store()
        // create=false accepts the implicit default binding (alias == canonical id).
        val off = store.addMapping("t", "t", provider = "p", create = false, enabled = false)
        assertEquals(listOf(ModelRuleEntry("p", "t")), off.disabled)
        assertEquals(listOf(mapping("t", "t", "p", enabled = false)), off.mappings)
        assertFalse(off.defaultEnabled("p", "t"))

        val on = store.addMapping("t", "t", provider = "p", create = false, enabled = true)
        assertEquals(emptyList<ModelRuleEntry>(), on.disabled)
        assertEquals(listOf(mapping("t", "t", "p", enabled = true)), on.mappings)
        assertTrue(on.defaultEnabled("p", "t"))
    }

    @Test
    fun addMappingCreateTrueResolvesCanonicalTargetsAndRejectsMissingModels() {
        val cat = StaticModelRulesCatalog(listOf("p" to listOf(m("real-a", "Friendly Name"))))
        val store = store(cat = cat)

        val byId = store.addMapping("alias-a", "real-a", provider = "p", create = true)
        assertEquals(listOf(mapping("alias-a", "real-a", "p", enabled = true)), byId.mappings)

        // A friendly *name* is not a canonical target: creating a brand-new binding against it is
        // refused with the resolved (stored) target in the message, exactly like upstream.
        expectGatewayError(404, "该提供商的清单里没有模型「friendly name」") {
            store.addMapping("alias-b", "friendly name", provider = "p", create = true)
        }

        // A target no catalog knows yields an empty owners list when no provider was pinned.
        expectGatewayError(404, "没有提供商承载上游模型「ghost」") {
            store.addMapping("alias-c", "ghost", create = true)
        }
        // With a pinned provider the missing model is reported for that provider.
        expectGatewayError(404, "该提供商的清单里没有模型「t2」") {
            store.addMapping("alias-d", "t2", provider = "p", create = true)
        }
        assertEquals(listOf(mapping("alias-a", "real-a", "p", enabled = true)), store.snapshot().mappings)
    }

    @Test
    fun addMappingResolvesFriendlyTargetRowThroughStoredTargetOnUpdate() {
        val cat = StaticModelRulesCatalog(listOf("p" to listOf(m("real-a", "Friendly Name"))))
        val initial = ModelRules(
            mappings = listOf(mapping("alias-b", "friendly name", "p", enabled = false)),
        )
        val store = store(initial, cat)
        // stored_target() maps the requested canonical id "real-a" back to the stored friendly
        // target "friendly name"; an existing (non-default) row may then be enabled even though
        // catalog.target("friendly name") is null.
        val rules = store.addMapping("alias-b", "real-a", provider = "p", enabled = true, create = false)
        assertEquals(listOf(mapping("alias-b", "friendly name", "p", enabled = true)), rules.mappings)
        val manifest = ModelRulesBindings.manifest(cat, rules, "p")
        // Both spellings canonicalize to the manifest id "real-a", so both are active.
        assertTrue(ModelRulesBindings.bindingEnabled(rules, "p", "alias-b", "friendly name", manifest))
        assertTrue(ModelRulesBindings.bindingEnabled(rules, "p", "alias-b", "real-a", manifest))
    }

    @Test
    fun addMappingCreateRefusesSecondAliasWhileAnotherIsActive() {
        val store = store()
        store.addMapping("alias-x", "m1", provider = "p", create = true)
        expectGatewayError(409, "模型 ID「alias-x」在该提供商已有启用绑定，请先关闭它再添加") {
            store.addMapping("alias-x", "m2", provider = "p", create = true)
        }
        // Alias comparison is ASCII case-insensitive for the conflict check.
        expectGatewayError(409, "模型 ID「ALIAS-X」在该提供商已有启用绑定，请先关闭它再添加") {
            store.addMapping("ALIAS-X", "m2", provider = "p", create = true)
        }
        assertEquals(listOf(mapping("alias-x", "m1", "p", enabled = true)), store.snapshot().mappings)

        // Turning the first alias off frees the name again.
        store.addMapping("alias-x", "m1", provider = "p", enabled = false)
        val second = store.addMapping("alias-x", "m2", provider = "p", create = true)
        // The disabled row for the old target stays; a new row for the new target is enabled.
        assertEquals(
            listOf(
                mapping("alias-x", "m1", "p", enabled = false),
                mapping("alias-x", "m2", "p", enabled = true),
            ),
            second.mappings,
        )
    }

    @Test
    fun addMappingCaseOnlyAliasAutoDisablesNativeDefaultAndStaysIndependent() {
        val store = store()
        val rules = store.addMapping("M1", "m1", provider = "p", create = true)
        assertEquals(listOf(ModelRuleEntry("p", "m1")), rules.disabled)
        // The mapping named exactly like the native id is the default binding and gets switched off;
        // the case-only alias row becomes the active carrier.
        assertEquals(
            listOf(mapping("M1", "m1", "p", enabled = true), mapping("m1", "m1", "p", enabled = false)),
            rules.mappings,
        )
        assertFalse(rules.defaultEnabled("p", "m1"))
        assertFalse(ModelRulesBindings.bindingEnabled(rules, "p", "m1", "m1", ModelRulesBindings.manifest(catalog, rules, "p")))
        assertTrue(ModelRulesBindings.bindingEnabled(rules, "p", "M1", "m1", ModelRulesBindings.manifest(catalog, rules, "p")))

        // Enabling the native model again makes the default binding win and disables the case-only row.
        val nativeOn = store.setState("p", "m1", true)
        assertEquals(emptyList<ModelRuleEntry>(), nativeOn.disabled)
        val manifest = ModelRulesBindings.manifest(catalog, nativeOn, "p")
        assertTrue(ModelRulesBindings.bindingEnabled(nativeOn, "p", "m1", "m1", manifest))
        assertFalse(ModelRulesBindings.bindingEnabled(nativeOn, "p", "M1", "m1", manifest))
        assertEquals(
            listOf(mapping("M1", "m1", "p", enabled = false), mapping("m1", "m1", "p", enabled = true)),
            nativeOn.mappings,
        )
    }

    @Test
    fun addMappingProvidersWithSameModelAreIndependent() {
        val store = store()
        store.addMapping("fast", "m1", provider = "p", create = true)
        val both = store.addMapping("fast", "m1", provider = "q", create = true)
        assertEquals(
            listOf(
                mapping("fast", "m1", "p", enabled = true),
                mapping("fast", "m1", "q", enabled = true),
            ),
            both.mappings,
        )
        // Disabling the p binding leaves q's enabled.
        val pOff = store.addMapping("fast", "m1", provider = "p", create = false, enabled = false)
        assertEquals(
            listOf(
                mapping("fast", "m1", "p", enabled = false),
                mapping("fast", "m1", "q", enabled = true),
            ),
            pOff.mappings,
        )
    }

    @Test
    fun addMappingCreateFalseTogglingKeepsReasoningAndOwnedBy() {
        val store = store()
        store.addMapping(
            "fast",
            "t",
            provider = "p",
            create = true,
            reasoning = ModelRuleFieldPatch.Replace(" high "),
            ownedBy = ModelRuleFieldPatch.Replace(" OpenAI "),
        )
        val off = store.addMapping("fast", "t", provider = "p", create = false, enabled = false)
        assertEquals(listOf(mapping("fast", "t", "p", enabled = false, reasoning = "high", ownedBy = "OpenAI")), off.mappings)

        val on = store.addMapping("fast", "t", provider = "p", create = false, enabled = true)
        assertEquals(listOf(mapping("fast", "t", "p", enabled = true, reasoning = "high", ownedBy = "OpenAI")), on.mappings)

        // Explicit Replace patches still apply on update.
        val patched = store.addMapping(
            "fast",
            "t",
            provider = "p",
            reasoning = ModelRuleFieldPatch.Replace(" low "),
            ownedBy = ModelRuleFieldPatch.Replace(null),
        )
        assertEquals(listOf(mapping("fast", "t", "p", enabled = true, reasoning = "low", ownedBy = null)), patched.mappings)
    }

    @Test
    fun addMappingGlobalFansOutToAllOwners() {
        val store = store()
        val rules = store.addMapping("shared", "m1", provider = null)
        // Owners of m1 are p and q (r does not carry m1).
        assertEquals(
            listOf(
                mapping("shared", "m1", null, enabled = true),
                mapping("shared", "m1", "p", enabled = true),
                mapping("shared", "m1", "q", enabled = true),
            ),
            rules.mappings,
        )
        for (owner in listOf("p", "q")) {
            val manifest = ModelRulesBindings.manifest(catalog, rules, owner)
            assertTrue(ModelRulesBindings.bindingEnabled(rules, owner, "shared", "m1", manifest))
        }
        // The global row stays after the fan-out and still applies to every provider (provider
        // None matches any owner), so `bindingEnabled` reports the alias as active even for r.
        assertTrue(
            ModelRulesBindings.bindingEnabled(
                rules, "r", "shared", "m1", ModelRulesBindings.manifest(catalog, rules, "r"),
            ),
        )
    }

    @Test
    fun addMappingGlobalRequiresAnOwnerUnlessItIsADefaultBinding() {
        val store = store()
        expectGatewayError(404, "没有提供商承载上游模型「ghost」") {
            store.addMapping("shared", "ghost", provider = null)
        }
        assertEquals(ModelRules.DEFAULT, store.snapshot())

        // alias == target (implicit default binding) is exempt from the owner requirement.
        val rules = store.addMapping("ghost", "ghost", provider = null)
        assertEquals(listOf(mapping("ghost", "ghost", null, enabled = true)), rules.mappings)
        assertTrue(rules.defaultEnabled("p", "ghost"))
    }

    @Test
    fun addMappingGlobalUpsertOnlyTouchesTheGlobalRow() {
        val store = store()
        store.addMapping("shared", "m1", provider = null, create = true, reasoning = ModelRuleFieldPatch.Replace(" high "))
        val off = store.addMapping("shared", "m1", provider = null, create = false, enabled = false)
        assertEquals(
            listOf(
                mapping("shared", "m1", null, enabled = false, reasoning = "high"),
                mapping("shared", "m1", "p", enabled = true, reasoning = "high"),
                mapping("shared", "m1", "q", enabled = true, reasoning = "high"),
            ),
            off.mappings,
        )

        val on = store.addMapping("shared", "m1", provider = null, create = false, enabled = true)
        assertEquals(
            listOf(
                mapping("shared", "m1", null, enabled = true, reasoning = "high"),
                mapping("shared", "m1", "p", enabled = true, reasoning = "high"),
                mapping("shared", "m1", "q", enabled = true, reasoning = "high"),
            ),
            on.mappings,
        )
    }

    @Test
    fun addMappingRejectsAliasOccupiedByRoutingGroup() {
        val groups = ModelRuleRoutingGroups { id -> id == "occupied" }
        val store = store(groups = groups)
        expectGatewayError(409, "该对外模型 ID 已被自定义路由组占用") {
            store.addMapping("occupied", "m1", provider = "p")
        }
        assertEquals(ModelRules.DEFAULT, store.snapshot())
    }

    // ---- add_custom / remove_custom ---------------------------------------

    @Test
    fun addCustomRegistersModelAndEnablesIt() {
        val store = store()
        val rules = store.addCustom("p", "custom-1")
        assertEquals(listOf(ModelRuleCustomModel("p", "custom-1")), rules.custom)
        assertEquals(listOf(mapping("custom-1", "custom-1", "p", enabled = true)), rules.mappings)
        assertEquals(emptyList<ModelRuleEntry>(), rules.disabled)
        assertTrue(rules.defaultEnabled("p", "custom-1"))
        assertEquals("custom-1", ModelRulesBindings.target(catalog, rules, "p", "custom-1"))

        expectGatewayError(409, "模型 ID「CUSTOM-1」已存在，请使用已有模型") { store.addCustom("P", "CUSTOM-1") }
        expectGatewayError(409, "模型 ID「m1」已存在，请使用已有模型") { store.addCustom("p", "m1") }
    }

    @Test
    fun addCustomRejectsRoutingGroupAndActiveAliasConflict() {
        val groups = ModelRuleRoutingGroups { id -> id == "grp" }
        val store = store(groups = groups)
        expectGatewayError(409, "该模型 ID 已被自定义路由组占用") { store.addCustom("p", "grp") }
        assertEquals(ModelRules.DEFAULT, store.snapshot())

        val withAlias = store(initial = ModelRules(mappings = listOf(mapping("custom-2", "m1", "p", enabled = true))))
        expectGatewayError(409, "模型 ID「custom-2」在该提供商已有启用绑定，请先关闭它再添加") {
            withAlias.addCustom("p", "custom-2")
        }
        assertTrue(withAlias.snapshot().custom.isEmpty())
    }

    @Test
    fun removeCustomDropsProviderScopedRulesOnly() {
        val initial = ModelRules(
            custom = listOf(
                ModelRuleCustomModel("p", "c1"),
                ModelRuleCustomModel("q", "c1"),
                ModelRuleCustomModel("p", "m1"),
            ),
            disabled = listOf(
                ModelRuleEntry(null, "c1"),
                ModelRuleEntry("p", "c1"),
                ModelRuleEntry("q", "c1"),
                ModelRuleEntry("p", "other"),
            ),
            mappings = listOf(
                mapping("x", "c1", "p", enabled = true),
                mapping("y", "c1", "q", enabled = true),
                mapping("z", "c1", null, enabled = true),
                mapping("w", "m1", "p", enabled = true),
            ),
            capabilities = listOf(
                ModelRuleCapabilityOverride("p", "c1", linkedMapOf("maxInputTokens" to JsonPrimitive(5L))),
                ModelRuleCapabilityOverride("q", "c1", linkedMapOf("maxInputTokens" to JsonPrimitive(6L))),
            ),
            seeded = listOf("p:c1"),
        )
        val store = store(initial)
        val (rules, removed) = store.removeCustom("p", "c1")
        assertTrue(removed)
        assertEquals(listOf(ModelRuleCustomModel("q", "c1"), ModelRuleCustomModel("p", "m1")), rules.custom)
        assertEquals(
            listOf(ModelRuleEntry(null, "c1"), ModelRuleEntry("q", "c1"), ModelRuleEntry("p", "other")),
            rules.disabled,
        )
        assertEquals(
            listOf(
                mapping("y", "c1", "q", enabled = true),
                mapping("z", "c1", null, enabled = true),
                mapping("w", "m1", "p", enabled = true),
            ),
            rules.mappings,
        )
        assertEquals(
            listOf(ModelRuleCapabilityOverride("q", "c1", linkedMapOf("maxInputTokens" to JsonPrimitive(6L)))),
            rules.capabilities,
        )
        // Seed markers are not cleaned up by remove_custom.
        assertEquals(listOf("p:c1"), rules.seeded)
        assertEquals(rules, store.snapshot())

        // Second removal is a no-op and leaves every rule untouched.
        val (again, removedAgain) = store.removeCustom("p", "c1")
        assertFalse(removedAgain)
        assertEquals(rules, again)
    }

    @Test
    fun removeCustomMatchesProviderCaseInsensitivelyAndLeavesNativeModelsAlone() {
        val cat = StaticModelRulesCatalog(listOf("p" to listOf(m("m1"))))
        val initial = ModelRules(
            custom = listOf(
                ModelRuleCustomModel("p", "c2"),
                ModelRuleCustomModel("q", "c2"),
                ModelRuleCustomModel("Q", "C2"),
            ),
            disabled = listOf(ModelRuleEntry("Q", "C2"), ModelRuleEntry("p", "C2")),
            mappings = listOf(
                mapping("y", "C2", "Q", enabled = true),
                mapping("v", "C2", "p", enabled = true),
            ),
            capabilities = listOf(
                ModelRuleCapabilityOverride("Q", "c2", linkedMapOf("maxInputTokens" to JsonPrimitive(7L))),
                ModelRuleCapabilityOverride("p", "c2", linkedMapOf("maxInputTokens" to JsonPrimitive(8L))),
            ),
        )
        val store = store(initial, cat)
        val (rules, removed) = store.removeCustom("q", "c2")
        assertTrue(removed)
        assertEquals(listOf(ModelRuleCustomModel("p", "c2")), rules.custom)
        assertEquals(listOf(ModelRuleEntry("p", "C2")), rules.disabled)
        assertEquals(listOf(mapping("v", "C2", "p", enabled = true)), rules.mappings)
        assertEquals(
            listOf(ModelRuleCapabilityOverride("p", "c2", linkedMapOf("maxInputTokens" to JsonPrimitive(8L)))),
            rules.capabilities,
        )

        // Removing a native id is never reported as a removal and keeps its rules.
        val nativeStore = store(
            ModelRules(
                custom = listOf(ModelRuleCustomModel("p", "c2")),
                disabled = listOf(ModelRuleEntry("p", "m1")),
                mappings = listOf(mapping("m1", "m1", "p", enabled = false)),
            ),
            cat,
        )
        val (nativeRules, nativeRemoved) = nativeStore.removeCustom("p", "m1")
        assertFalse(nativeRemoved)
        assertEquals(listOf(ModelRuleEntry("p", "m1")), nativeRules.disabled)
        assertEquals(listOf(mapping("m1", "m1", "p", enabled = false)), nativeRules.mappings)
        assertEquals(listOf(ModelRuleCustomModel("p", "c2")), nativeRules.custom)
    }

    // ---- remove_mapping ----------------------------------------------------

    @Test
    fun removeMappingProviderScopedRemovesGlobalsAndPromotesThemToOtherOwners() {
        val initial = ModelRules(
            mappings = listOf(
                mapping("shared", "t", null, enabled = true, reasoning = "high"),
                mapping("shared", "t", "p", enabled = false),
                mapping("other", "t", null, enabled = true),
                mapping("shared", "m1", "p", enabled = false),
            ),
        )
        val store = store(initial)
        val (rules, removed) = store.removeMapping("shared", "t", provider = "p")
        assertTrue(removed)
        // Global + provider-p rows are gone; the global row was copied to the remaining owner r
        // (q's manifest only carries m1/t2, so q does not own "t" and gets no promoted row).
        assertEquals(
            listOf(
                mapping("other", "t", null, enabled = true),
                mapping("shared", "m1", "p", enabled = false),
                mapping("shared", "t", "r", enabled = true, reasoning = "high"),
            ),
            rules.mappings,
        )
        assertFalse(ModelRulesBindings.bindingEnabled(rules, "q", "shared", "t", ModelRulesBindings.manifest(catalog, rules, "q")))
        assertTrue(ModelRulesBindings.bindingEnabled(rules, "r", "shared", "t", ModelRulesBindings.manifest(catalog, rules, "r")))
        assertFalse(ModelRulesBindings.bindingEnabled(rules, "p", "shared", "t", ModelRulesBindings.manifest(catalog, rules, "p")))
        assertEquals(rules, store.snapshot())
    }

    @Test
    fun removeMappingWithoutProviderRemovesEveryScopedCopy() {
        val initial = ModelRules(
            mappings = listOf(
                mapping("shared", "t", null, enabled = true, reasoning = "high"),
                mapping("shared", "t", "p", enabled = false),
                mapping("shared", "t", "q", enabled = true),
                mapping("other", "t", null, enabled = true),
            ),
        )
        val store = store(initial)
        val (rules, removed) = store.removeMapping("shared", "t", provider = null)
        assertTrue(removed)
        assertEquals(listOf(mapping("other", "t", null, enabled = true)), rules.mappings)

        val (again, removedAgain) = store.removeMapping("shared", "t", provider = null)
        assertFalse(removedAgain)
        assertEquals(rules, again)
    }

    @Test
    fun removeMappingResolvesStoredTargetThroughFriendlyNameAndCaseFold() {
        val cat = StaticModelRulesCatalog(listOf("p" to listOf(m("real", "Friendly"))))
        val store = store(initial = ModelRules(mappings = listOf(mapping("Alias", "Friendly", "p", enabled = true))), cat = cat)
        val (rules, removed) = store.removeMapping("alias", "Real", provider = "p")
        assertTrue(removed)
        assertEquals(emptyList<ModelRuleMapping>(), rules.mappings)
    }

    @Test
    fun removeMappingCaseFoldedAliasLeavesDefaultBindingIntact() {
        val cat = StaticModelRulesCatalog(listOf("p" to listOf(m("deepseek", "DeepSeek V4"))))
        val initial = ModelRules(
            mappings = listOf(mapping("deepseek", "deepseek", "p", enabled = true, reasoning = "high", ownedBy = "me")),
        )
        val store = store(initial, cat)
        val (rules, removed) = store.removeMapping("DeepSeek", "deepseek", provider = "p")
        // alias == target (case-insensitive) => only the exact alias matches; the stored lower-case
        // default binding is not removed and keeps its reasoning/ownedBy.
        assertFalse(removed)
        assertEquals(initial.mappings, rules.mappings)
    }

    // ---- set_capabilities --------------------------------------------------

    @Test
    fun setCapabilitiesMergesNormalizesAndDeletesKeys() {
        val store = store()
        val merged = store.setCapabilities(
            "p",
            "m1",
            linkedMapOf(
                "maxInputTokens" to JsonPrimitive(1000),
                "supportsToolCall" to JsonPrimitive(true),
                "unknown" to JsonPrimitive(1),
                "maxOutputTokens" to JsonPrimitive(0),
            ),
        )
        assertEquals(1, merged.capabilities.size)
        assertEquals(
            linkedMapOf("maxInputTokens" to JsonPrimitive(1000L), "supportsToolCall" to JsonPrimitive(true)),
            merged.capabilities[0].values,
        )

        val patched = store.setCapabilities(
            "P",
            "M1",
            linkedMapOf(
                "supportsToolCall" to JsonNull,
                "supportsImages" to JsonPrimitive(true),
                "maxInputTokens" to JsonPrimitive(2000),
            ),
        )
        val entry = patched.capabilities.single()
        // Identity keeps its stored casing; existing insertion order is preserved.
        assertEquals("p", entry.provider)
        assertEquals("m1", entry.id)
        assertEquals(listOf("maxInputTokens", "supportsImages"), entry.values.keys.toList())
        assertEquals(JsonPrimitive(2000L), entry.values["maxInputTokens"])
        assertEquals(JsonPrimitive(true), entry.values["supportsImages"])

        val cleared = store.setCapabilities(
            "p",
            "m1",
            linkedMapOf("maxInputTokens" to JsonNull, "supportsImages" to JsonNull),
        )
        assertTrue(cleared.capabilities.isEmpty())

        // A patch that yields no values on an absent row is a no-op.
        val noop = store.setCapabilities("p", "m1", linkedMapOf("unknown" to JsonPrimitive(1)))
        assertTrue(noop.capabilities.isEmpty())
    }

    @Test
    fun setCapabilitiesDeletesExistingRowWhenLastKeyIsClearedAndKeepsPatchKeyNames() {
        val initial = ModelRules(
            capabilities = listOf(
                ModelRuleCapabilityOverride("q", "m2", linkedMapOf("maxInputTokens" to JsonPrimitive(5L))),
            ),
        )
        val store = store(initial)
        val cleared = store.setCapabilities(
            "Q",
            "M2",
            linkedMapOf("maxInputTokens" to JsonNull, "bogus" to JsonPrimitive(1)),
        )
        assertTrue(cleared.capabilities.isEmpty())

        // Upstream inserts under the patch's original key name (snake_case alias stays snake_case
        // in the stored override and is canonicalized when parsed back through the codec).
        val aliased = store()
        val raw = aliased.setCapabilities("p", "m1", linkedMapOf("supports_image_generation" to JsonPrimitive(true)))
        assertEquals(linkedMapOf("supports_image_generation" to JsonPrimitive(true)), raw.capabilities.single().values)
        val encoded = ModelRulesCodec.toRulesValue(raw)["capabilities"]!!
        // `capabilities` is a JSON array of override objects (upstream `to_value` collects them).
        assertEquals(
            """[{"provider":"p","id":"m1","supports_image_generation":true}]""",
            encoded.toString(),
        )
        assertEquals(
            """{"provider":"p","id":"m1","supports_image_generation":true}""",
            encoded.jsonArray.single().toString(),
        )
        val decoded = ModelRulesCodec.fromRulesValue(ModelRulesCodec.toRulesValue(raw))
        assertEquals(
            linkedMapOf("supportsImageGeneration" to JsonPrimitive(true)),
            decoded.capabilities.single().values,
        )
        // Deleting the snake_case key removes only that stored key.
        val rawDelete = store().setCapabilities(
            "p",
            "m1",
            linkedMapOf("supports_image_generation" to JsonPrimitive(true)),
        )
        val deleted = store().setCapabilities(
            "p",
            "m1",
            linkedMapOf("supports_image_generation" to JsonNull),
        )
        assertTrue(rawDelete.capabilities.isNotEmpty() && deleted.capabilities.isEmpty())
    }

    // ---- store transaction -------------------------------------------------

    @Test
    fun storePersistFailureRollsBackAndReportsUpstreamMessage() {
        val persisted = ArrayList<ModelRules>()
        var fail = true
        val initial = ModelRules(disabled = listOf(ModelRuleEntry("p", "m1")))
        val store = store(initial) { next ->
            persisted.add(next)
            !fail
        }
        expectGatewayError(500, saveFailedMessage()) { store.setState("p", "m1", true) }
        assertEquals(initial, store.snapshot())
        assertEquals(1, persisted.size)
        // The callback received the fully mutated working copy.
        assertEquals(listOf(mapping("m1", "m1", "p", enabled = true)), persisted[0].mappings)
        assertEquals(emptyList<ModelRuleEntry>(), persisted[0].disabled)

        fail = false
        val saved = store.setState("p", "m1", true)
        assertEquals(saved, store.snapshot())
        assertEquals(emptyList<ModelRuleEntry>(), saved.disabled)
        assertEquals(2, persisted.size)

        // A failing mutation callback never persists anything.
        expectGatewayError(409, "该对外模型 ID 已被自定义路由组占用") {
            store(ModelRules.DEFAULT, groups = ModelRuleRoutingGroups { true }, persist = { persisted.add(it); true })
                .addMapping("x", "m1", provider = "p")
        }
        assertEquals(2, persisted.size)
    }

    @Test
    fun storeMutateHonoursShouldSaveAndSkipsPersistWhenFalse() {
        val persisted = ArrayList<ModelRules>()
        val store = store { next ->
            persisted.add(next)
            true
        }
        // shouldSave == false: the callback runs and its result is returned, but nothing is
        // persisted and the snapshot stays untouched even though the working copy changed.
        val result = store.mutate(shouldSave = { it.isEmpty() }) { rules, _, _ ->
            rules.seeded.add("marker")
            listOf("a")
        }
        assertEquals(listOf("a"), result)
        assertTrue(persisted.isEmpty())
        assertEquals(ModelRules.DEFAULT, store.snapshot())

        // shouldSave == true: the changed rules are persisted and replace the snapshot.
        val saved = store.mutate(shouldSave = { it.isNotEmpty() }) { rules, _, _ -> rules.seeded.add("marker"); listOf("a") }
        assertEquals(listOf("a"), saved)
        assertEquals(1, persisted.size)
        assertEquals(listOf("marker"), store.snapshot().seeded)
        assertEquals(listOf("marker"), persisted[0].seeded)

        // A no-op mutation (next == before) is never persisted, even when shouldSave accepts it.
        store.mutate(shouldSave = { true }) { _, _, _ -> "unchanged" }
        assertEquals(1, persisted.size)

        // An exception inside the callback leaves the snapshot and persistence untouched.
        val before = store.snapshot()
        assertThrows(IllegalStateException::class.java) {
            store.mutate<String> { _, _, _ -> throw IllegalStateException("boom") }
        }
        assertEquals(before, store.snapshot())
        assertEquals(1, persisted.size)
    }
}
