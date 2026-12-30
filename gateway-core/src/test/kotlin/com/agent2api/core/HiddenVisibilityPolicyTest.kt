package com.agent2api.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HiddenVisibilityPolicyTest {

    @Test
    fun hvpClassifiesHiddenShownVisibleUndeclaredAndSkipsMissingVisibility() {
        val entries = HiddenVisibilityPolicy.classify(
            listOf(
                HvpCatalogModel("raccoon-090dd3", "hidden"),
                HvpCatalogModel("raccoon-19b265", " HIDDEN "),
                HvpCatalogModel("sn-qwen4-max", "shown"),
                HvpCatalogModel("other-visible", "visible"),
                HvpCatalogModel("unknown-vis", "list"),
                HvpCatalogModel("raccoon-image", null),
                HvpCatalogModel("   ", "hidden"),
            ),
        )
        assertEquals(
            listOf(
                HvpVisibilityEntry("raccoon-090dd3", HvpVisibility.HIDDEN),
                HvpVisibilityEntry("raccoon-19b265", HvpVisibility.HIDDEN),
                HvpVisibilityEntry("sn-qwen4-max", HvpVisibility.SHOWN),
                HvpVisibilityEntry("other-visible", HvpVisibility.SHOWN),
                HvpVisibilityEntry("unknown-vis", HvpVisibility.UNDECLARED),
            ),
            entries,
        )
    }

    @Test
    fun hvpClassificationTrimsIdsAndTreatsBlankPresentVisibilityAsUndeclared() {
        val entries = HiddenVisibilityPolicy.classify(
            listOf(
                HvpCatalogModel("  padded-id  ", "  Hidden  "),
                HvpCatalogModel("blank-vis", "   "),
                HvpCatalogModel("null-vis", null),
                HvpCatalogModel(null, "hidden"),
                HvpCatalogModel("   ", "shown"),
            ),
        )
        assertEquals(
            listOf(
                HvpVisibilityEntry("padded-id", HvpVisibility.HIDDEN),
                HvpVisibilityEntry("blank-vis", HvpVisibility.UNDECLARED),
            ),
            entries,
        )
    }

    @Test
    fun hvpVisibilityCaseFoldingIsAsciiOnly() {
        val entries = HiddenVisibilityPolicy.classify(
            listOf(
                HvpCatalogModel("upper", "HIDDEN"),
                HvpCatalogModel("mixed", "Shown"),
                HvpCatalogModel("visible-upper", "VISIBLE"),
                HvpCatalogModel("turkish", "hİdden"),
            ),
        )
        assertEquals(
            listOf(
                HvpVisibility.HIDDEN,
                HvpVisibility.SHOWN,
                HvpVisibility.SHOWN,
                HvpVisibility.UNDECLARED,
            ),
            entries.map { it.visibility },
        )
    }

    @Test
    fun hvpNoHiddenEntriesLeavesStateUntouched() {
        val state = HvpRuleState(
            disabled = listOf(HvpRuleEntry("raccoon", "existing")),
            seeded = listOf("visibility:raccoon:old"),
        )
        val plan = HiddenVisibilityPolicy.plan(
            "raccoon",
            listOf(
                HvpCatalogModel("shown", "shown"),
                HvpCatalogModel("undeclared", "list"),
                HvpCatalogModel("missing", null),
            ),
            state,
        )
        assertFalse(plan.attempted)
        assertFalse(plan.changed)
        assertNull(plan.summary)
        assertTrue(plan.disabledModelIds.isEmpty())
        assertTrue(plan.addedSeededKeys.isEmpty())
        assertSame(state, plan.state)
    }

    @Test
    fun hvpEmptyCatalogLeavesStateUntouched() {
        val state = HvpRuleState()
        val plan = HiddenVisibilityPolicy.plan("raccoon", emptyList(), state)
        assertFalse(plan.attempted)
        assertFalse(plan.changed)
        assertNull(plan.summary)
        assertEquals("raccoon", plan.provider)
        assertSame(state, plan.state)
    }

    @Test
    fun hvpBlankProviderIsNeverSeeded() {
        val state = HvpRuleState()
        val plan = HiddenVisibilityPolicy.plan(
            "   ",
            listOf(HvpCatalogModel("hidden-id", "hidden")),
            state,
        )
        assertFalse(plan.attempted)
        assertFalse(plan.changed)
        assertNull(plan.summary)
        assertEquals("", plan.provider)
        assertSame(state, plan.state)
    }

    @Test
    fun hvpFirstSeedDisablesOnlyHiddenModelsAndRecordsOnlyHiddenMarkers() {
        val models = listOf(
            HvpCatalogModel("raccoon-090dd3", "hidden"),
            HvpCatalogModel("raccoon-19b265", "hidden"),
            HvpCatalogModel("raccoon-image", "hidden"),
            HvpCatalogModel("sn-qwen4-max", "shown"),
            HvpCatalogModel("raccoon-text", null),
        )
        val plan = HiddenVisibilityPolicy.plan("raccoon", models)
        assertTrue(plan.attempted)
        assertTrue(plan.changed)
        assertEquals(
            listOf("raccoon-090dd3", "raccoon-19b265", "raccoon-image"),
            plan.disabledModelIds,
        )
        assertEquals(
            listOf(
                "visibility:raccoon:raccoon-090dd3",
                "visibility:raccoon:raccoon-19b265",
                "visibility:raccoon:raccoon-image",
            ),
            plan.addedSeededKeys,
        )
        assertTrue(plan.state.isDisabled("raccoon", "raccoon-090dd3"))
        assertTrue(plan.state.isDisabled("raccoon", "raccoon-19b265"))
        assertTrue(plan.state.isDisabled("raccoon", "raccoon-image"))
        assertFalse(plan.state.isDisabled("raccoon", "sn-qwen4-max"))
        assertFalse(plan.state.isSeeded("raccoon", "sn-qwen4-max"))
        assertFalse(plan.state.isSeeded("raccoon", "raccoon-text"))
    }

    @Test
    fun hvpSeedSummaryMatchesUpstreamShape() {
        val models = listOf(
            HvpCatalogModel("raccoon-090dd3", "hidden"),
            HvpCatalogModel("raccoon-19b265", "hidden"),
            HvpCatalogModel("sn-qwen4-max", "shown"),
        )
        val labelled = HiddenVisibilityPolicy.plan("raccoon", models, label = "Raccoon")
        assertEquals(
            "🧩 Raccoon可见性规则: 默认关闭 2 个不可见模型 [raccoon-090dd3, raccoon-19b265]",
            labelled.summary,
        )
        val unlabelled = HiddenVisibilityPolicy.plan("raccoon", models)
        assertEquals(
            "🧩 raccoon可见性规则: 默认关闭 2 个不可见模型 [raccoon-090dd3, raccoon-19b265]",
            unlabelled.summary,
        )
        val blankLabel = HiddenVisibilityPolicy.plan("raccoon", models, label = "   ")
        assertEquals(
            "🧩 raccoon可见性规则: 默认关闭 2 个不可见模型 [raccoon-090dd3, raccoon-19b265]",
            blankLabel.summary,
        )
    }

    @Test
    fun hvpSecondSeedIsIdempotent() {
        val models = listOf(
            HvpCatalogModel("raccoon-090dd3", "hidden"),
            HvpCatalogModel("raccoon-19b265", "hidden"),
        )
        val first = HiddenVisibilityPolicy.plan("raccoon", models)
        val second = HiddenVisibilityPolicy.plan("raccoon", models, first.state)
        assertTrue(second.attempted)
        assertFalse(second.changed)
        assertNull(second.summary)
        assertTrue(second.addedSeededKeys.isEmpty())
        assertTrue(second.disabledModelIds.isEmpty())
        assertEquals(first.state, second.state)
    }

    @Test
    fun hvpManualReEnableIsNotUndoneByReseed() {
        val models = listOf(
            HvpCatalogModel("raccoon-090dd3", "hidden"),
            HvpCatalogModel("raccoon-19b265", "hidden"),
        )
        val first = HiddenVisibilityPolicy.plan("raccoon", models)
        val reenabled = first.state.copy(
            disabled = first.state.disabled.filterNot { it.id == "raccoon-090dd3" },
        )
        val second = HiddenVisibilityPolicy.plan("raccoon", models, reenabled)
        assertTrue(second.attempted)
        assertFalse(second.changed)
        assertTrue(second.addedSeededKeys.isEmpty())
        assertTrue(second.disabledModelIds.isEmpty())
        assertNull(second.summary)
        assertFalse(second.state.isDisabled("raccoon", "raccoon-090dd3"))
        assertTrue(second.state.isDisabled("raccoon", "raccoon-19b265"))
    }

    @Test
    fun hvpSeededMarkerComparisonIsAsciiCaseInsensitive() {
        val state = HvpRuleState(seeded = listOf("VISIBILITY:Raccoon:RACCOON-090DD3"))
        val plan = HiddenVisibilityPolicy.plan(
            "raccoon",
            listOf(HvpCatalogModel("raccoon-090dd3", "hidden")),
            state,
        )
        assertTrue(plan.attempted)
        assertFalse(plan.changed)
        assertTrue(plan.addedSeededKeys.isEmpty())
        assertTrue(plan.state.disabled.isEmpty())
    }

    @Test
    fun hvpExistingDisableIsNotDuplicatedButMarkerIsStillRecorded() {
        val state = HvpRuleState(disabled = listOf(HvpRuleEntry("RACCOON", "Model-X")))
        val plan = HiddenVisibilityPolicy.plan(
            "raccoon",
            listOf(HvpCatalogModel("model-x", "hidden")),
            state,
        )
        assertTrue(plan.attempted)
        assertTrue(plan.changed)
        assertEquals(listOf("visibility:raccoon:model-x"), plan.addedSeededKeys)
        assertTrue(plan.disabledModelIds.isEmpty())
        assertNull(plan.summary)
        assertEquals(1, plan.state.disabled.size)
        assertTrue(plan.state.isDisabled("raccoon", "model-x"))
    }

    @Test
    fun hvpLegacyGlobalDisableSuppressesEveryProviderButStillRecordsMarker() {
        val state = HvpRuleState(disabled = listOf(HvpRuleEntry(null, "shared-hidden")))
        val models = listOf(HvpCatalogModel("shared-hidden", "hidden"))
        val raccoon = HiddenVisibilityPolicy.plan("raccoon", models, state)
        val codearts = HiddenVisibilityPolicy.plan("codearts", models, state)
        assertTrue(raccoon.disabledModelIds.isEmpty())
        assertTrue(codearts.disabledModelIds.isEmpty())
        assertEquals(listOf("visibility:raccoon:shared-hidden"), raccoon.addedSeededKeys)
        assertEquals(listOf("visibility:codearts:shared-hidden"), codearts.addedSeededKeys)
        assertTrue(raccoon.state.isDisabled("raccoon", "shared-hidden"))
        assertTrue(codearts.state.isDisabled("codearts", "shared-hidden"))
    }

    @Test
    fun hvpDisableMatchingIsProviderScoped() {
        val state = HvpRuleState(disabled = listOf(HvpRuleEntry("other", "same-id")))
        val plan = HiddenVisibilityPolicy.plan(
            "raccoon",
            listOf(HvpCatalogModel("same-id", "hidden")),
            state,
        )
        assertEquals(listOf("same-id"), plan.disabledModelIds)
        assertEquals(2, plan.state.disabled.size)
        assertTrue(plan.state.isDisabled("raccoon", "same-id"))
    }

    @Test
    fun hvpDuplicateHiddenIdsDisableAndMarkOnlyOnce() {
        val plan = HiddenVisibilityPolicy.plan(
            "raccoon",
            listOf(
                HvpCatalogModel("dup", "hidden"),
                HvpCatalogModel("  dup  ", "HIDDEN"),
            ),
        )
        assertEquals(listOf("dup", "dup"), plan.hiddenModelIds)
        assertEquals(listOf("visibility:raccoon:dup"), plan.addedSeededKeys)
        assertEquals(listOf("dup"), plan.disabledModelIds)
        assertEquals(1, plan.state.disabled.size)
        assertEquals(1, plan.state.seeded.size)
    }

    @Test
    fun hvpPlanEntriesUsesCallerProvidedClassification() {
        val entries = listOf(
            HvpVisibilityEntry("manual-only", HvpVisibility.HIDDEN),
            HvpVisibilityEntry("manual-shown", HvpVisibility.SHOWN),
        )
        val plan = HiddenVisibilityPolicy.planEntries("raccoon", entries, HvpRuleState())
        assertEquals(listOf("manual-only"), plan.disabledModelIds)
        assertEquals(listOf("visibility:raccoon:manual-only"), plan.addedSeededKeys)
    }

    @Test
    fun hvpPlanEntriesTrimsIdsAndSkipsBlankOnes() {
        val entries = listOf(
            HvpVisibilityEntry("  padded  ", HvpVisibility.HIDDEN),
            HvpVisibilityEntry("   ", HvpVisibility.HIDDEN),
            HvpVisibilityEntry(" shown ", HvpVisibility.SHOWN),
        )
        val plan = HiddenVisibilityPolicy.planEntries(" raccoon ", entries, HvpRuleState())
        assertEquals("raccoon", plan.provider)
        assertEquals(listOf("padded"), plan.hiddenModelIds)
        assertEquals(listOf("visibility:raccoon:padded"), plan.addedSeededKeys)
        assertEquals(listOf("padded"), plan.disabledModelIds)
        assertEquals(1, plan.state.disabled.size)
    }

    @Test
    fun hvpPlanAllSeedsOnlyProvidersWithHiddenEntries() {
        val providers = linkedMapOf(
            "raccoon" to listOf(
                HvpCatalogModel("raccoon-hidden", "hidden"),
                HvpCatalogModel("raccoon-shown", "shown"),
            ),
            "codearts" to listOf(HvpCatalogModel("codearts-hidden", "hidden")),
            "generic" to listOf(
                HvpCatalogModel("plain", null),
                HvpCatalogModel("shown", "shown"),
            ),
        )
        val result = HiddenVisibilityPolicy.planAll(providers, HvpRuleState())
        assertEquals(listOf("raccoon", "codearts"), result.plans.map { it.provider })
        assertEquals(2, result.summaries.size)
        assertTrue(result.changed)
        assertTrue(result.state.isDisabled("raccoon", "raccoon-hidden"))
        assertTrue(result.state.isDisabled("codearts", "codearts-hidden"))
        assertFalse(result.state.isSeeded("generic", "plain"))
        assertFalse(result.state.isDisabled("generic", "plain"))
        assertEquals(2, result.state.seeded.size)
        assertEquals(2, result.state.disabled.size)
    }

    @Test
    fun hvpPlanAllSecondRunIsIdempotent() {
        val providers = linkedMapOf(
            "raccoon" to listOf(HvpCatalogModel("a", "hidden")),
            "codearts" to listOf(HvpCatalogModel("b", "hidden")),
        )
        val first = HiddenVisibilityPolicy.planAll(providers, HvpRuleState())
        val second = HiddenVisibilityPolicy.planAll(providers, first.state)
        assertTrue(second.plans.isNotEmpty())
        assertTrue(second.plans.all { !it.changed })
        assertTrue(second.summaries.isEmpty())
        assertEquals(first.state, second.state)
    }

    @Test
    fun hvpPlanAllKeepsSameModelIdIndependentPerProvider() {
        val providers = linkedMapOf(
            "p1" to listOf(HvpCatalogModel("m", "hidden")),
            "p2" to listOf(HvpCatalogModel("m", "hidden")),
        )
        val result = HiddenVisibilityPolicy.planAll(providers, HvpRuleState())
        assertEquals(listOf("visibility:p1:m", "visibility:p2:m"), result.state.seeded)
        assertTrue(result.state.isDisabled("p1", "m"))
        assertTrue(result.state.isDisabled("p2", "m"))
    }

    @Test
    fun hvpSeededKeyTrimsBothParts() {
        assertEquals(
            "visibility:raccoon:model-x",
            HiddenVisibilityPolicy.seededKey("  raccoon  ", "  model-x  "),
        )
        val state = HvpRuleState(seeded = listOf("visibility:raccoon:model-x"))
        assertTrue(state.isSeeded(" RACCOON ", "MODEL-X"))
    }

    @Test
    fun hvpRuleStateMatchesLegacyGlobalAndProviderRulesCaseInsensitively() {
        val state = HvpRuleState(
            disabled = listOf(
                HvpRuleEntry(null, "Global-Model"),
                HvpRuleEntry("Raccoon", "Local"),
            ),
        )
        assertTrue(state.isDisabled("anything", "global-model"))
        assertTrue(state.isDisabled("raccoon", "local"))
        assertFalse(state.isDisabled("other", "local"))
        assertFalse(state.defaultEnabled("raccoon", "local"))
        assertTrue(state.defaultEnabled("raccoon", "unlisted"))
    }

    @Test
    fun hvpSummaryIsNullWhenAllHiddenModelsWereAlreadyDisabled() {
        val state = HvpRuleState(
            disabled = listOf(
                HvpRuleEntry("raccoon", "already-disabled"),
                HvpRuleEntry(null, "legacy-global"),
            ),
        )
        val plan = HiddenVisibilityPolicy.plan(
            "raccoon",
            listOf(
                HvpCatalogModel("already-disabled", "hidden"),
                HvpCatalogModel("legacy-global", "hidden"),
            ),
            state,
        )
        assertTrue(plan.attempted)
        assertTrue(plan.changed)
        assertTrue(plan.disabledModelIds.isEmpty())
        assertNull(plan.summary)
        assertEquals(
            listOf(
                "visibility:raccoon:already-disabled",
                "visibility:raccoon:legacy-global",
            ),
            plan.addedSeededKeys,
        )
    }
}
