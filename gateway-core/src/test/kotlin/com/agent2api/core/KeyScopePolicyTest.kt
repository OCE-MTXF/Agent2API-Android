package com.agent2api.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [KeyScopePolicy] 的门禁测试：
 *  - 上游 `key_scope.rs` 的 5 个测试逐条移植；
 *  - 空/缺失 = 不限制、黑白名单矩阵、账号钉住、provider 钉住、通配符按字面量、可见性过滤、
 *    容错 JSON 解析、范围缓存身份与文案摘要等边界用例。
 */
class KeyScopePolicyTest {

    // ── 上游测试移植 ─────────────────────────────────────────────────────

    private fun sampleProfiles(): KeyScopeRoutingProfiles = KeyScopeRoutingProfiles(
        groups = mapOf(
            "deepseek-v4.1-flash" to KeyScopeRoutingGroup(
                id = "deepseek-v4.1-flash",
                name = "DeepSeek Flash",
                model = "ds-v4.1-flash",
                members = listOf(
                    KeyScopeRoutingMember(
                        id = "m1",
                        provider = "marvis",
                        model = "deepseek-v4.1-flash-official",
                    ),
                    KeyScopeRoutingMember(
                        id = "m2",
                        provider = "raccoon",
                        model = "sn-deepseek-v4-1-flash-1214",
                    ),
                    KeyScopeRoutingMember(
                        id = "m3",
                        provider = "raccoon",
                        model = "disabled-member-model",
                        included = false,
                    ),
                ),
            ),
        ),
    )

    @Test
    fun allowsTestModelPermitsIncludedMemberOfWhitelistedRoutingGroup() {
        val scope = KeyScope.fromAllowlistsFull(
            emptyList(),
            emptyList(),
            listOf("deepseek-v4.1-flash"),
            emptyList(),
        )
        val profiles = sampleProfiles()

        assertFalse(scope.allowsModel("sn-deepseek-v4-1-flash-1214"))
        assertTrue(scope.allowsTestModel("raccoon", "sn-deepseek-v4-1-flash-1214", profiles))
        assertTrue(scope.allowsTestModel("RACCOON", "SN-DEEPSEEK-V4-1-FLASH-1214", profiles))
        assertTrue(scope.allowsTestModel("marvis", "deepseek-v4.1-flash-official", profiles))
        assertFalse(scope.allowsTestModel("raccoon", "disabled-member-model", profiles))
        assertFalse(scope.allowsTestModel("marvis", "sn-deepseek-v4-1-flash-1214", profiles))
        assertFalse(scope.allowsTestModel("raccoon", "unrelated-model", profiles))
    }

    @Test
    fun allowsTestModelPermitsMemberWhenGroupPublicModelIsWhitelisted() {
        val scope = KeyScope.fromAllowlistsFull(
            emptyList(),
            emptyList(),
            emptyList(),
            listOf("ds-v4.1-flash"),
        )
        val profiles = sampleProfiles()

        assertTrue(scope.allowsModel("ds-v4.1-flash"))
        assertTrue(scope.allowsTestModel("raccoon", "sn-deepseek-v4-1-flash-1214", profiles))
        assertFalse(scope.allowsTestModel("raccoon", "unrelated-model", profiles))
    }

    @Test
    fun allowsTestModelDoesNotBypassModelDenylistWithoutGroupWhitelist() {
        val scope = KeyScope.fromListsWithModes(
            emptyList(),
            emptyList(),
            emptyList(),
            listOf("sn-deepseek-v4-1-flash-1214"),
            KeyListModes(models = ListMode.Deny),
        )

        assertFalse(scope.allowsModel("sn-deepseek-v4-1-flash-1214"))
        assertFalse(scope.allowsTestModel("raccoon", "sn-deepseek-v4-1-flash-1214", sampleProfiles()))
        assertTrue(scope.allowsTestModel("marvis", "deepseek-v4.1-flash-official", sampleProfiles()))
    }

    @Test
    fun allowsTestModelRespectsRoutingGroupDenylistWithModelWhitelist() {
        val scope = KeyScope.fromListsWithModes(
            emptyList(),
            emptyList(),
            listOf("deepseek-v4.1-flash"),
            listOf("ds-v4.1-flash"),
            KeyListModes(routingGroups = ListMode.Deny, models = ListMode.Allow),
        )

        assertFalse(scope.allowsTestModel("raccoon", "sn-deepseek-v4-1-flash-1214", sampleProfiles()))
    }

    @Test
    fun allowsModelEquivalentsSupportsBidirectionalAllowAndDeny() {
        val allow = KeyScope.fromAllowlists(emptyList(), listOf("gpt-4"))
        assertTrue(allow.allowsModelEquivalents(listOf("gpt-4")))
        assertTrue(allow.allowsModelEquivalents(listOf("  ", " GPT-4 ")))
        assertFalse(allow.allowsModelEquivalents(listOf("gpt-5")))
        assertFalse(allow.allowsModelEquivalents(listOf("  ", "")))
        assertFalse(allow.allowsModelEquivalents(emptyList()))

        val deny = KeyScope.fromListsWithModes(
            emptyList(),
            emptyList(),
            emptyList(),
            listOf("gpt-4"),
            KeyListModes(models = ListMode.Deny),
        )
        assertFalse(deny.allowsModelEquivalents(listOf("gpt-4")))
        assertTrue(deny.allowsModelEquivalents(listOf("gpt-5")))
        assertTrue(deny.allowsModelEquivalents(listOf("  ")))
        assertTrue(deny.allowsModelEquivalents(emptyList()))
    }

    // ── 空/缺失语义 ─────────────────────────────────────────────────────

    @Test
    fun emptyListsMeanUnrestricted() {
        val scope = KeyScope()

        assertFalse(scope.restrictsProviders())
        assertFalse(scope.restrictsAccounts())
        assertFalse(scope.restrictsRoutingGroups())
        assertFalse(scope.restrictsModels())
        assertFalse(scope.restrictsModelEntries())
        assertFalse(scope.restrictsUsage())
        assertFalse(scope.restrictsConcurrency())
        assertFalse(scope.isRestricted())
        assertTrue(scope.allowsModel("any-model"))
        assertTrue(scope.allowsProvider("any-provider"))
        assertTrue(scope.allowsAccount("any-account"))
        assertTrue(scope.allowsAccount(""))
        assertTrue(scope.allowsRoutingGroup("any-group", "any-model"))
        assertEquals(emptyList<String>(), scope.allowedAccountIds())
        assertEquals(emptyList<String>(), scope.allowedProviderIds())
        assertNull(scope.keyId())
        assertNull(scope.keyName())
        assertNull(scope.usageLimit())
        assertNull(scope.maxConcurrent())
        assertEquals("提供商 不限制；模型 不限制", scope.describe())
    }

    // ── 归一化 ──────────────────────────────────────────────────────────

    @Test
    fun normalizesProvidersAndModelsButKeepsAccountAndGroupIdsExact() {
        val entry = KeyScopeEntry(
            id = "k1",
            name = "Primary",
            key = "sk-test",
            allowedProviders = listOf(" OpenAI ", "openai", "", "   "),
            allowedAccounts = listOf(" Acc-A ", "acc-a", ""),
            allowedRoutingGroups = listOf("Group-1", " group-1 ", ""),
            allowedModels = listOf(" GPT-4 ", "gpt-4", "  "),
        )
        val scope = KeyScope.fromEntry(entry)

        assertEquals(setOf("openai"), scope.allowedProviders)
        assertEquals(setOf("Acc-A", "acc-a"), scope.allowedAccounts)
        assertEquals(setOf("Group-1", "group-1"), scope.allowedRoutingGroups)
        assertEquals(setOf("gpt-4"), scope.allowedModels)
        assertEquals("k1", scope.keyId())
        assertEquals("Primary", scope.keyName())

        assertTrue(scope.allowsProvider("OpenAI"))
        assertFalse(scope.allowsProvider("anthropic"))
        assertTrue(scope.allowsModel("GPT-4"))
        assertFalse(scope.allowsModel("gpt-5"))
        assertTrue(scope.allowsAccount("Acc-A"))
        assertTrue(scope.allowsAccount("acc-a"))
        assertFalse(scope.allowsAccount("ACC-A"))
        assertTrue(scope.allowsRoutingGroup("Group-1", "whatever"))
        assertTrue(scope.allowsRoutingGroup("group-1", "whatever"))
        assertFalse(scope.allowsRoutingGroup("GROUP-1", "whatever"))
    }

    @Test
    fun whitespaceOnlyNamesNormalizeToEmpty() {
        val scope = KeyScope.fromAllowlists(listOf("  ", "\t"), listOf("  "))
        assertEquals(emptySet<String>(), scope.allowedProviders)
        assertEquals(emptySet<String>(), scope.allowedModels)
        assertFalse(scope.restrictsProviders())
        assertFalse(scope.restrictsModels())
        assertTrue(scope.allowsProvider("anything"))
        assertTrue(scope.allowsModel("anything"))
    }

    // ── provider 黑白名单 ───────────────────────────────────────────────

    @Test
    fun providerAllowAndDenyModes() {
        val allow = KeyScope.fromAllowlists(listOf(" OpenAI "), emptyList())
        assertTrue(allow.allowsProvider(" openai "))
        assertTrue(allow.allowsProvider("OPENAI"))
        assertFalse(allow.allowsProvider("anthropic"))
        assertFalse(allow.allowsProvider("  "))

        val deny = KeyScope.fromListsWithModes(
            listOf("anthropic"),
            emptyList(),
            emptyList(),
            emptyList(),
            KeyListModes(providers = ListMode.Deny),
        )
        assertFalse(deny.allowsProvider("Anthropic"))
        assertTrue(deny.allowsProvider("openai"))
        assertTrue(deny.allowsProvider(""))

        val denyEmpty = KeyScope.fromListsWithModes(
            emptyList(),
            emptyList(),
            emptyList(),
            emptyList(),
            KeyListModes(providers = ListMode.Deny),
        )
        assertTrue(denyEmpty.allowsProvider("anything"))
    }

    // ── 模型 / 路由组 ───────────────────────────────────────────────────

    @Test
    fun modelAllowDenyAndRoutingGroupInteraction() {
        val allow = KeyScope.fromAllowlists(emptyList(), listOf("gpt-4"))
        assertTrue(allow.allowsModel(" GPT-4 "))
        assertFalse(allow.allowsModel("gpt-5"))
        assertFalse(allow.allowsModel("  "))

        val deny = KeyScope.fromListsWithModes(
            emptyList(),
            emptyList(),
            emptyList(),
            listOf("gpt-4"),
            KeyListModes(models = ListMode.Deny),
        )
        assertFalse(deny.allowsModel("GPT-4"))
        assertTrue(deny.allowsModel("gpt-5"))
        assertTrue(deny.allowsModel(""))

        val groupsAllowNoModels = KeyScope.fromAllowlistsFull(
            emptyList(),
            emptyList(),
            listOf("group-a"),
            emptyList(),
        )
        assertFalse(groupsAllowNoModels.allowsModel("gpt-4"))
        assertFalse(groupsAllowNoModels.allowsModel(""))

        val groupsDenyNoModels = KeyScope.fromListsWithModes(
            emptyList(),
            emptyList(),
            listOf("group-a"),
            emptyList(),
            KeyListModes(routingGroups = ListMode.Deny),
        )
        assertTrue(groupsDenyNoModels.allowsModel("gpt-4"))

        val denyModelsWithGroupAllow = KeyScope.fromListsWithModes(
            emptyList(),
            emptyList(),
            listOf("group-a"),
            listOf("gpt-4"),
            KeyListModes(routingGroups = ListMode.Allow, models = ListMode.Deny),
        )
        assertTrue(denyModelsWithGroupAllow.allowsModel("gpt-5"))
        assertFalse(denyModelsWithGroupAllow.allowsModel("gpt-4"))
    }

    private fun groupScope(
        groups: List<String>,
        models: List<String>,
        groupMode: ListMode = ListMode.Allow,
        modelMode: ListMode = ListMode.Allow,
    ): KeyScope = KeyScope.fromListsWithModes(
        emptyList(),
        emptyList(),
        groups,
        models,
        KeyListModes(routingGroups = groupMode, models = modelMode),
    )

    @Test
    fun allowsRoutingGroupMatrix() {
        val unrestricted = KeyScope()
        assertTrue(unrestricted.allowsRoutingGroup("g1", "m1"))
        assertTrue(unrestricted.allowsRoutingGroup("", ""))

        val allowGroupsOnly = groupScope(listOf("g1"), emptyList())
        assertTrue(allowGroupsOnly.allowsRoutingGroup("g1", "x"))
        assertTrue(allowGroupsOnly.allowsRoutingGroup(" g1 ", "x"))
        assertFalse(allowGroupsOnly.allowsRoutingGroup("g2", "x"))
        assertFalse(allowGroupsOnly.allowsRoutingGroup("", "x"))

        val allowGroupsPlusModels = groupScope(listOf("g1"), listOf("m2"))
        assertTrue(allowGroupsPlusModels.allowsRoutingGroup("g1", "whatever"))
        assertTrue(allowGroupsPlusModels.allowsRoutingGroup("g2", "m2"))
        assertTrue(allowGroupsPlusModels.allowsRoutingGroup("g2", " M2 "))
        assertFalse(allowGroupsPlusModels.allowsRoutingGroup("g2", "m3"))
        assertTrue(allowGroupsPlusModels.allowsRoutingGroup("", "m2"))
        assertFalse(allowGroupsPlusModels.allowsRoutingGroup("", "m3"))

        val allowGroupsDenyModels = groupScope(listOf("g1"), listOf("m2"), modelMode = ListMode.Deny)
        assertTrue(allowGroupsDenyModels.allowsRoutingGroup("g1", "m2"))
        assertFalse(allowGroupsDenyModels.allowsRoutingGroup("g2", "m2"))
        assertFalse(allowGroupsDenyModels.allowsRoutingGroup("g2", "m3"))

        val denyGroupsOnly = groupScope(listOf("g1"), emptyList(), groupMode = ListMode.Deny)
        assertFalse(denyGroupsOnly.allowsRoutingGroup("g1", "x"))
        assertTrue(denyGroupsOnly.allowsRoutingGroup("g2", "x"))
        assertTrue(denyGroupsOnly.allowsRoutingGroup("", "x"))

        val denyGroupsAllowModels = groupScope(listOf("g1"), listOf("m2"), groupMode = ListMode.Deny)
        assertFalse(denyGroupsAllowModels.allowsRoutingGroup("g1", "m2"))
        assertTrue(denyGroupsAllowModels.allowsRoutingGroup("g2", "m2"))
        assertFalse(denyGroupsAllowModels.allowsRoutingGroup("g2", "m3"))

        val denyGroupsDenyModels = groupScope(
            listOf("g1"),
            listOf("m2"),
            groupMode = ListMode.Deny,
            modelMode = ListMode.Deny,
        )
        assertFalse(denyGroupsDenyModels.allowsRoutingGroup("g1", "m2"))
        assertFalse(denyGroupsDenyModels.allowsRoutingGroup("g2", "m2"))
        assertTrue(denyGroupsDenyModels.allowsRoutingGroup("g2", "m3"))

        val modelsOnlyAllow = groupScope(emptyList(), listOf("m2"))
        assertTrue(modelsOnlyAllow.allowsRoutingGroup("g1", "m2"))
        assertFalse(modelsOnlyAllow.allowsRoutingGroup("g1", "m3"))
        assertFalse(modelsOnlyAllow.allowsRoutingGroup("g1", ""))

        val modelsOnlyDeny = groupScope(emptyList(), listOf("m2"), modelMode = ListMode.Deny)
        assertFalse(modelsOnlyDeny.allowsRoutingGroup("g1", "m2"))
        assertTrue(modelsOnlyDeny.allowsRoutingGroup("g1", "m3"))
        assertTrue(modelsOnlyDeny.allowsRoutingGroup("g1", ""))
    }

    // ── 账号与图片目标钉住 ──────────────────────────────────────────────

    @Test
    fun accountAllowAndDenyModesWithPinnedSemantics() {
        val allow = KeyScope.fromListsWithModes(
            emptyList(),
            listOf("acc-1"),
            emptyList(),
            emptyList(),
            KeyListModes(),
        )
        assertTrue(allow.allowsAccount("acc-1"))
        assertTrue(allow.allowsAccount(" acc-1 "))
        assertFalse(allow.allowsAccount("acc-2"))
        assertFalse(allow.allowsAccount(""))
        assertFalse(allow.allowsAccount("   "))

        val deny = KeyScope.fromListsWithModes(
            emptyList(),
            listOf("acc-1"),
            emptyList(),
            emptyList(),
            KeyListModes(accounts = ListMode.Deny),
        )
        assertFalse(deny.allowsAccount("acc-1"))
        assertTrue(deny.allowsAccount("acc-2"))
        assertTrue(deny.allowsAccount(""))

        val base = KeyScope.fromAllowlists(listOf("openai"), emptyList())
        val pinned = base.restrictImageTarget(" OpenAI ", "acc-9")!!
        assertEquals("acc-9", pinned.accountId())
        assertTrue(pinned.requiresAccount())
        assertTrue(pinned.allowsAccount("acc-9"))
        assertFalse(pinned.allowsAccount("acc-8"))
        assertFalse(pinned.allowsAccount(""))
        assertTrue(pinned.allowsProvider("openai"))
        assertFalse(pinned.allowsProvider("anthropic"))
        assertEquals(setOf("openai"), pinned.allowedProviders)

        assertNull(pinned.restrictImageTarget("openai", "acc-8"))
        assertNotNull(pinned.restrictImageTarget("openai", "acc-9"))
        assertNull(base.restrictImageTarget("  ", "acc-1"))
        assertNull(base.restrictImageTarget("anthropic", "acc-1"))

        val blankAccount = base.restrictImageTarget("openai", "")!!
        assertNull(blankAccount.accountId())
        assertTrue(blankAccount.requiresAccount())
        assertTrue(blankAccount.allowsAccount("anything"))
        assertTrue(blankAccount.allowsAccount(""))

        val accountAllowOnly = KeyScope.fromAllowlistsFull(
            listOf("openai"),
            listOf("acc-1"),
            emptyList(),
            emptyList(),
        )
        assertNull(accountAllowOnly.restrictImageTarget("openai", "acc-2"))
        assertNotNull(accountAllowOnly.restrictImageTarget("openai", "acc-1"))
    }

    @Test
    fun forTestProviderPinsProviderAndPreservesOtherDimensions() {
        val entry = KeyScopeEntry(
            id = "k1",
            name = "K",
            key = "sk-test",
            allowedProviders = listOf("google"),
            allowedAccounts = listOf("acc-1"),
            allowedRoutingGroups = listOf("g1"),
            allowedModels = listOf("m1"),
            listModes = KeyListModes(providers = ListMode.Deny, models = ListMode.Deny),
            usageLimit = KeyUsageLimit(UsageLimitMetric.Tokens, daily = 10),
            maxConcurrent = 5,
        )
        val scope = KeyScope.fromEntry(entry)
        val testScope = scope.forTestProvider(" OpenAI ")!!

        assertEquals(setOf("openai"), testScope.allowedProviders)
        assertEquals(ListMode.Allow, testScope.listModes.providers)
        assertEquals(setOf("acc-1"), testScope.allowedAccounts)
        assertEquals(setOf("g1"), testScope.allowedRoutingGroups)
        assertEquals(setOf("m1"), testScope.allowedModels)
        assertEquals(ListMode.Deny, testScope.listModes.models)
        assertEquals("k1", testScope.keyId())
        assertEquals("K", testScope.keyName())
        assertEquals(5, testScope.maxConcurrent()!!)
        assertNotNull(testScope.usageLimit())
        assertNull(testScope.accountId())
        assertFalse(testScope.requiresAccount())

        assertNull(scope.forTestProvider("google"))
        val providerOnly = KeyScope.providerOnly(" OpenAI ")
        assertEquals(setOf("openai"), providerOnly.allowedProviders)
        assertTrue(providerOnly.allowsModel("any-model"))
        assertTrue(providerOnly.allowsProvider("openai"))
        assertFalse(providerOnly.allowsProvider("anthropic"))
        assertTrue(KeyScope.providerOnly("   ").allowedProviders.isEmpty())
    }

    // ── 通配符按字面量 ──────────────────────────────────────────────────

    @Test
    fun wildcardCharactersAreLiteralNotGlobs() {
        val models = KeyScope.fromAllowlists(emptyList(), listOf("gpt-*", "*"))
        assertTrue(models.allowsModel("gpt-*"))
        assertTrue(models.allowsModel("*"))
        assertFalse(models.allowsModel("gpt-4"))
        assertFalse(models.allowsModel("gpt-5"))
        assertTrue(models.allowsModelEquivalents(listOf("gpt-*")))
        assertFalse(models.allowsModelEquivalents(listOf("gpt-4")))

        val providers = KeyScope.fromAllowlists(listOf("open*"), emptyList())
        assertTrue(providers.allowsProvider("open*"))
        assertFalse(providers.allowsProvider("openai"))
    }

    // ── 路由组匹配与可见性 ─────────────────────────────────────────────

    @Test
    fun routingGroupMatcherScoringMatchesUpstream() {
        fun matcher(mode: KeyScopeMatchMode, pattern: String) = KeyScopeModelMatcher(mode, pattern)
        val profiles = KeyScopeRoutingProfiles(
            groups = mapOf(
                "g-exact" to KeyScopeRoutingGroup(
                    "g-exact", "", "exact-model",
                    matchers = listOf(
                        matcher(KeyScopeMatchMode.Contains, "alpha"),
                        matcher(KeyScopeMatchMode.Exact, "alpha"),
                        matcher(KeyScopeMatchMode.Prefix, "alpha"),
                    ),
                ),
                "g-prefix" to KeyScopeRoutingGroup(
                    "g-prefix", "", "p",
                    matchers = listOf(matcher(KeyScopeMatchMode.Prefix, "beta")),
                ),
                "g-suffix" to KeyScopeRoutingGroup(
                    "g-suffix", "", "s",
                    matchers = listOf(matcher(KeyScopeMatchMode.Suffix, "beta")),
                ),
                "g-contains" to KeyScopeRoutingGroup(
                    "g-contains", "", "c",
                    matchers = listOf(matcher(KeyScopeMatchMode.Contains, "beta")),
                ),
                "g-short" to KeyScopeRoutingGroup(
                    "g-short", "", "short",
                    matchers = listOf(matcher(KeyScopeMatchMode.Contains, "x")),
                ),
                "g-long" to KeyScopeRoutingGroup(
                    "g-long", "", "long",
                    matchers = listOf(matcher(KeyScopeMatchMode.Contains, "xx")),
                ),
                "g-a" to KeyScopeRoutingGroup(
                    "g-a", "", "a",
                    matchers = listOf(matcher(KeyScopeMatchMode.Prefix, "pre")),
                ),
                "g-b" to KeyScopeRoutingGroup(
                    "g-b", "", "b",
                    matchers = listOf(matcher(KeyScopeMatchMode.Prefix, "pre")),
                ),
                "g-alias" to KeyScopeRoutingGroup(
                    "g-alias", "", "real-model",
                    matchers = listOf(matcher(KeyScopeMatchMode.Exact, "alias-a")),
                ),
            ),
        )

        assertEquals("g-exact", profiles.groupForModel("alpha")?.id)
        assertEquals("g-exact", profiles.groupForModel(" ALPHA ")?.id)
        assertEquals("g-prefix", profiles.groupForModel("betay")?.id)
        assertEquals("g-suffix", profiles.groupForModel("xbeta")?.id)
        assertEquals("g-contains", profiles.groupForModel("xxbetayy")?.id)
        assertEquals("g-long", profiles.groupForModel("xxx")?.id)
        assertEquals("g-a", profiles.groupForModel("prefix")?.id)
        assertEquals("g-alias", profiles.groupForExactModel("alias-a")?.id)
        assertEquals("g-exact", profiles.groupForId(" EXACT-MODEL ")?.id)
        assertNull(profiles.groupForModel("zzz"))
    }

    @Test
    fun allowsModelOrGroupRoutesGroupEntriesToGroupPolicy() {
        val profiles = sampleProfiles()
        val groupScope = KeyScope.fromAllowlistsFull(
            emptyList(),
            emptyList(),
            listOf("deepseek-v4.1-flash"),
            emptyList(),
        )
        assertTrue(allowsModelOrGroup(groupScope, "ds-v4.1-flash", profiles))
        assertTrue(allowsModelOrGroup(groupScope, " DS-V4.1-FLASH ", profiles))
        assertFalse(allowsModelOrGroup(groupScope, "sn-deepseek-v4-1-flash-1214", profiles))

        val modelScope = KeyScope.fromAllowlistsFull(
            emptyList(),
            emptyList(),
            emptyList(),
            listOf("gpt-4"),
        )
        assertTrue(allowsModelOrGroup(modelScope, "gpt-4", profiles))
        assertFalse(allowsModelOrGroup(modelScope, "ds-v4.1-flash", profiles))
        assertTrue(allowsModelOrGroup(null, "anything", profiles))
    }

    @Test
    fun filterVisibleModelsProvidersAndRoutingGroups() {
        val scope = KeyScope.fromAllowlistsFull(
            listOf("openai", "anthropic"),
            listOf("acc-1"),
            listOf("deepseek-v4.1-flash"),
            listOf("gpt-4", "gpt-4o"),
        )
        assertEquals(
            listOf("gpt-4", "GPT-4O"),
            filterVisibleModels(scope, listOf("gpt-4", "gpt-5", "GPT-4O")),
        )
        assertEquals(listOf("a", "b"), filterVisibleModels(null, listOf("a", "b")))

        val providers = listOf(
            KeyScopeProviderAccounts("openai", listOf("acc-1", "acc-2")),
            KeyScopeProviderAccounts("anthropic", listOf("acc-2")),
            KeyScopeProviderAccounts("google", listOf("acc-1")),
            KeyScopeProviderAccounts("openai", emptyList()),
        )
        assertEquals(listOf("openai"), filterVisibleProviders(scope, providers))
        assertEquals(
            providers.map { it.provider },
            filterVisibleProviders(null, providers),
        )

        assertEquals(
            listOf("deepseek-v4.1-flash"),
            filterVisibleRoutingGroups(scope, sampleProfiles()).map { it.id },
        )
    }

    // ── 限制谓词 / ID 列表 / 摘要 / 缓存身份 ───────────────────────────

    @Test
    fun restrictionPredicatesTrackEachDimension() {
        val restricted = KeyScope.fromAllowlists(listOf("openai"), listOf("gpt-4"))
        assertTrue(restricted.restrictsProviders())
        assertTrue(restricted.restrictsModels())
        assertTrue(restricted.restrictsModelEntries())
        assertFalse(restricted.restrictsAccounts())
        assertFalse(restricted.restrictsRoutingGroups())
        assertFalse(restricted.restrictsUsage())
        assertFalse(restricted.restrictsConcurrency())
        assertTrue(restricted.isRestricted())

        val withGroups = KeyScope.fromAllowlistsFull(
            emptyList(),
            emptyList(),
            listOf("g1"),
            emptyList(),
        )
        assertTrue(withGroups.restrictsRoutingGroups())
        assertTrue(withGroups.restrictsModelEntries())
        assertTrue(withGroups.isRestricted())

        val accountsOnly = KeyScope.fromAllowlistsFull(
            emptyList(),
            listOf("acc"),
            emptyList(),
            emptyList(),
        )
        assertTrue(accountsOnly.restrictsAccounts())
        assertFalse(accountsOnly.restrictsModelEntries())
        assertTrue(accountsOnly.isRestricted())

        val usage = KeyScope(usageLimit = KeyUsageLimit(UsageLimitMetric.Requests, total = 1))
        assertTrue(usage.restrictsUsage())
        assertTrue(usage.isRestricted())
        assertNotNull(usage.usageLimit())

        val inactiveUsage = KeyScope(usageLimit = KeyUsageLimit(UsageLimitMetric.Tokens, daily = 0))
        assertFalse(inactiveUsage.restrictsUsage())
        assertFalse(inactiveUsage.isRestricted())
        assertNull(inactiveUsage.usageLimit())

        val concurrent = KeyScope(maxConcurrent = 5)
        assertTrue(concurrent.restrictsConcurrency())
        assertEquals(5, concurrent.maxConcurrent()!!)
        val zeroConcurrent = KeyScope(maxConcurrent = 0)
        assertFalse(zeroConcurrent.restrictsConcurrency())
        assertNull(zeroConcurrent.maxConcurrent())
    }

    @Test
    fun allowedIdListsAreSortedAndModeAware() {
        val scope = KeyScope.fromListsWithModes(
            listOf("OpenAI", "anthropic", ""),
            listOf("b", "A", "a"),
            emptyList(),
            emptyList(),
            KeyListModes(),
        )
        assertEquals(listOf("anthropic", "openai"), scope.allowedProviderIds())
        assertEquals(listOf("A", "a", "b"), scope.allowedAccountIds())

        val deny = KeyScope.fromListsWithModes(
            listOf("OpenAI"),
            listOf("b"),
            emptyList(),
            emptyList(),
            KeyListModes(providers = ListMode.Deny, accounts = ListMode.Deny),
        )
        assertEquals(emptyList<String>(), deny.allowedProviderIds())
        assertEquals(emptyList<String>(), deny.allowedAccountIds())
    }

    @Test
    fun cacheIdentityMatchesSortedJsonAndIgnoresKeyMetadata() {
        val scope = KeyScope.fromListsWithModes(
            listOf("OpenAI", "anthropic"),
            listOf("Acc-B", "Acc-A"),
            listOf("g2", "g1"),
            listOf("M2", "M1"),
            KeyListModes(
                providers = ListMode.Deny,
                accounts = ListMode.Allow,
                routingGroups = ListMode.Deny,
                models = ListMode.Allow,
            ),
        ).copy(keyId = "k1", keyName = "K", maxConcurrent = 9)
        val expected = "{\"account\":null,\"accountMode\":\"allow\",\"accounts\":[\"Acc-A\",\"Acc-B\"]," +
            "\"modelMode\":\"allow\",\"models\":[\"m1\",\"m2\"],\"providerMode\":\"deny\"," +
            "\"providers\":[\"anthropic\",\"openai\"],\"requireAccount\":false," +
            "\"routingGroupMode\":\"deny\",\"routingGroups\":[\"g1\",\"g2\"]}"
        assertEquals(expected, scope.cacheIdentity())
        assertEquals(scope.copy(keyId = "other", keyName = null).cacheIdentity(), scope.cacheIdentity())

        val pinned = KeyScope.fromAllowlists(listOf("openai"), emptyList())
            .restrictImageTarget("openai", "acc-9")!!
        val pinnedExpected = "{\"account\":\"acc-9\",\"accountMode\":\"allow\",\"accounts\":[]," +
            "\"modelMode\":\"allow\",\"models\":[],\"providerMode\":\"allow\",\"providers\":[\"openai\"]," +
            "\"requireAccount\":true,\"routingGroupMode\":\"allow\",\"routingGroups\":[]}"
        assertEquals(pinnedExpected, pinned.cacheIdentity())
    }

    @Test
    fun describeSummariesListEachRestrictedDimension() {
        assertEquals("提供商 不限制；模型 不限制", KeyScope().describe())
        assertEquals(
            "提供商 anthropic、openai",
            KeyScope.fromAllowlists(listOf("openai", "anthropic"), emptyList()).describe(),
        )
        assertEquals(
            "排除提供商 anthropic",
            KeyScope.fromListsWithModes(
                listOf("anthropic"),
                emptyList(),
                emptyList(),
                emptyList(),
                KeyListModes(providers = ListMode.Deny),
            ).describe(),
        )
        assertEquals(
            "指定账号 2 个；排除模型 1 个",
            KeyScope.fromListsWithModes(
                emptyList(),
                listOf("a", "b"),
                emptyList(),
                listOf("m1"),
                KeyListModes(accounts = ListMode.Allow, models = ListMode.Deny),
            ).describe(),
        )
        assertEquals(
            "排除路由组 2 个",
            KeyScope.fromListsWithModes(
                emptyList(),
                emptyList(),
                listOf("g1", "g2"),
                emptyList(),
                KeyListModes(routingGroups = ListMode.Deny),
            ).describe(),
        )
        assertEquals(
            "提供商 openai；指定账号 1 个；路由组 2 个；模型 1 个",
            KeyScope.fromListsWithModes(
                listOf("openai"),
                listOf("acc"),
                listOf("g1", "g2"),
                listOf("m1"),
                KeyListModes(),
            ).describe(),
        )
    }

    // ── 容错 JSON 解析 ─────────────────────────────────────────────────

    private fun json(text: String): JsonObject =
        kotlinx.serialization.json.Json.parseToJsonElement(text).jsonObject

    @Test
    fun jsonParserMirrorsUpstreamTolerantListParsing() {
        val entry = KeyScopeParser.parseEntry(
            json(
                """
                {
                  "id": "k1", "name": "Primary", "key": "sk-test-12345678",
                  "enabled": false, "createdAt": 5, "expiresAt": 123,
                  "allowedProviders": [" OpenAI ", "openai", "", 5, null],
                  "allowedAccounts": ["Acc", "Acc", " acc ", ""],
                  "allowedRoutingGroups": ["Group-1", " group-1 "],
                  "allowedModels": ["  GPT-4 ", "gpt-4", 5, "", "  "],
                  "providerListMode": " DENY ", "accountListMode": "bogus",
                  "routingGroupListMode": 123, "modelListMode": null,
                  "maxConcurrent": 5,
                  "usageLimit": {"metric": "tokens", "daily": 100}
                }
                """.trimIndent(),
            ),
        )!!
        assertEquals("k1", entry.id)
        assertEquals("Primary", entry.name)
        assertFalse(entry.enabled)
        assertEquals(123L, entry.expiresAt)
        assertEquals(listOf("OpenAI"), entry.allowedProviders)
        assertEquals(listOf("Acc", "acc"), entry.allowedAccounts)
        assertEquals(listOf("Group-1", "group-1"), entry.allowedRoutingGroups)
        assertEquals(listOf("GPT-4"), entry.allowedModels)
        assertEquals(ListMode.Deny, entry.listModes.providers)
        assertEquals(ListMode.Allow, entry.listModes.accounts)
        assertEquals(ListMode.Allow, entry.listModes.routingGroups)
        assertEquals(ListMode.Allow, entry.listModes.models)
        assertEquals(5, entry.maxConcurrent)
        assertNotNull(entry.usageLimit)

        val scope = KeyScope.fromEntry(entry)
        assertEquals(setOf("openai"), scope.allowedProviders)
        assertEquals(setOf("Acc", "acc"), scope.allowedAccounts)
        assertEquals(setOf("Group-1", "group-1"), scope.allowedRoutingGroups)
        assertEquals(setOf("gpt-4"), scope.allowedModels)
        assertEquals("k1", scope.keyId())
        assertEquals("Primary", scope.keyName())
        assertTrue(scope.restrictsUsage())
        assertEquals(5, scope.maxConcurrent()!!)
        assertTrue(scope.allowsModel("gpt-4"))
        assertFalse(scope.allowsModel("gpt-5"))
        assertTrue(scope.allowsAccount("Acc"))
        assertTrue(scope.allowsAccount("acc"))
        assertFalse(scope.allowsAccount("ACC"))
    }

    @Test
    fun missingScopeFieldsDefaultToUnrestricted() {
        val entry = KeyScopeParser.parseEntry(json("""{"id":"k2","key":"abc12345"}"""))!!
        assertEquals("", entry.name)
        assertTrue(entry.enabled)
        assertNull(entry.expiresAt)
        assertTrue(entry.allowedProviders.isEmpty())
        assertTrue(entry.allowedAccounts.isEmpty())
        assertTrue(entry.allowedRoutingGroups.isEmpty())
        assertTrue(entry.allowedModels.isEmpty())
        assertEquals(KeyListModes(), entry.listModes)
        assertNull(entry.usageLimit)
        assertNull(entry.maxConcurrent)
        assertFalse(KeyScope.fromEntry(entry).isRestricted())
    }

    @Test
    fun parseEntryGatesInvalidRecords() {
        assertNull(KeyScopeParser.parseEntry(json("""{"id":"k2","key":"   "}""")))
        assertNull(KeyScopeParser.parseEntry(json("""{"key":"abc12345"}""")))
        assertNull(KeyScopeParser.parseEntry(json("""{"id":"","key":"abc12345"}""")))
        assertNull(KeyScopeParser.parseEntry(json("""{"id":123,"key":"abc12345"}""")))
        assertNull(KeyScopeParser.parseEntry(json("""{"id":"k2","key":123}""")))
        assertNull(KeyScopeParser.parseScope(json("""{"id":"k2","key":"  "}""")))
    }

    @Test
    fun parseEntryKeepsOnlyExplicitBooleanFalseAsDisabled() {
        val stringFalse = KeyScopeParser.parseEntry(
            json("""{"id":"k3","key":"abc12345","enabled":"false"}"""),
        )!!
        assertTrue(stringFalse.enabled)
        val explicitFalse = KeyScopeParser.parseEntry(
            json("""{"id":"k4","key":"abc12345","enabled":false}"""),
        )!!
        assertFalse(explicitFalse.enabled)
    }

    @Test
    fun tolerantListItemTypesAreIgnored() {
        assertTrue(KeyScopeParser.stringList(json("""{"v":"x"}""")["v"]).isEmpty())
        assertTrue(KeyScopeParser.stringList(json("""{"v":null}""")["v"]).isEmpty())
        assertTrue(KeyScopeParser.stringList(json("""{"v":[1,true,{}]}""")["v"]).isEmpty())
        assertTrue(KeyScopeParser.exactStringList(json("""{"v":[1,true,{}]}""")["v"]).isEmpty())
        assertEquals(listOf("a"), KeyScopeParser.exactStringList(json("""{"v":["a"," a "]}""")["v"]))
    }

    @Test
    fun parseMaxConcurrentBounds() {
        fun mc(raw: String): Int? = KeyScopeParser.parseMaxConcurrent(json(raw)["v"])
        assertNull(mc("""{"v":0}"""))
        assertNull(mc("""{"v":-1}"""))
        assertNull(mc("""{"v":10001}"""))
        assertEquals(10000, mc("""{"v":10000}""")!!)
        assertNull(mc("""{"v":"5"}"""))
        assertNull(mc("""{"v":5.5}"""))
        assertNull(mc("""{"v":null}"""))
        assertNull(mc("""{}"""))
    }

    @Test
    fun parseExpiresAtBounds() {
        fun expires(raw: String): Long? = KeyScopeParser.parseExpiresAt(json(raw)["v"])
        assertNull(expires("""{"v":0}"""))
        assertNull(expires("""{"v":-5}"""))
        assertEquals(123L, expires("""{"v":123}"""))
        assertNull(expires("""{"v":"123"}"""))
        assertNull(expires("""{"v":null}"""))
        assertNull(expires("""{}"""))
    }

    @Test
    fun listModeParsingIsTolerantOnReadAndStrictOnWrite() {
        assertEquals(ListMode.Deny, ListMode.fromValueTolerant(json("""{"v":" DENY "}""")["v"]))
        assertEquals(ListMode.Allow, ListMode.fromValueTolerant(json("""{"v":"allow"}""")["v"]))
        assertEquals(ListMode.Allow, ListMode.fromValueTolerant(json("""{"v":123}""")["v"]))
        assertEquals(ListMode.Allow, ListMode.fromValueTolerant(json("""{"v":null}""")["v"]))

        assertEquals(ListMode.Allow, ListMode.parseStrict(json("""{"v":null}""")["v"], "x"))
        assertEquals(ListMode.Allow, ListMode.parseStrict(json("""{"v":""}""")["v"], "x"))
        assertEquals(ListMode.Deny, ListMode.parseStrict(json("""{"v":"DENY"}""")["v"], "x"))

        var threw = false
        try {
            ListMode.parseStrict(json("""{"v":"maybe"}""")["v"], "providerListMode")
        } catch (error: IllegalArgumentException) {
            threw = true
            assertEquals("providerListMode 必须是 allow 或 deny", error.message)
        }
        assertTrue(threw)

        threw = false
        try {
            ListMode.parseStrict(json("""{"v":1}""")["v"], "accountListMode")
        } catch (error: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun usageLimitParsingMatchesUpstreamActivityRules() {
        val active = KeyUsageLimit.fromValue(
            json("""{"usageLimit":{"metric":" TOKENS ","daily":100}}""")["usageLimit"],
        )!!
        assertEquals(UsageLimitMetric.Tokens, active.metric)
        assertEquals(100L, active.daily)
        assertTrue(active.isActive())

        val requests = KeyUsageLimit.fromValue(
            json("""{"usageLimit":{"metric":"requests","total":5}}""")["usageLimit"],
        )!!
        assertEquals(UsageLimitMetric.Requests, requests.metric)
        assertEquals(5L, requests.total)

        assertNull(KeyUsageLimit.fromValue(json("""{"usageLimit":{"metric":"tokens","daily":0}}""")["usageLimit"]))
        assertNull(KeyUsageLimit.fromValue(json("""{"usageLimit":{"metric":"bogus","daily":5}}""")["usageLimit"]))
        assertNull(KeyUsageLimit.fromValue(json("""{"usageLimit":{"metric":"requests"}}""")["usageLimit"]))
        assertNull(KeyUsageLimit.fromValue(json("""{"usageLimit":[]}""")["usageLimit"]))
        assertNull(
            KeyUsageLimit.fromValue(
                json("""{"usageLimit":{"metric":"tokens","daily":9007199254740992}}""")["usageLimit"],
            ),
        )
    }

    @Test
    fun parseScopeIntegratesEntriesWithModes() {
        val scope = KeyScopeParser.parseScope(
            json(
                """
                {
                  "id": "k1", "name": "Primary", "key": "sk-test-123",
                  "allowedProviders": ["OpenAI"],
                  "allowedModels": ["GPT-4"],
                  "providerListMode": "deny",
                  "usageLimit": {"metric": "tokens", "daily": 5},
                  "maxConcurrent": 3
                }
                """.trimIndent(),
            ),
        )!!
        assertFalse(scope.allowsProvider("openai"))
        assertTrue(scope.allowsProvider("anthropic"))
        assertTrue(scope.allowsModel("gpt-4"))
        assertTrue(scope.restrictsUsage())
        assertEquals(3, scope.maxConcurrent()!!)
    }

    @Test
    fun topLevelHelpersTreatNullScopeAsUnrestricted() {
        assertTrue(allowsModel(null, "x"))
        assertTrue(allowsModelEquivalents(null, listOf("x")))
        assertTrue(allowsProvider(null, "p"))
        assertTrue(allowsAccount(null, "a"))
        assertTrue(allowsRoutingGroup(null, "g", "m"))
        assertTrue(allowsModelOrGroup(null, "m", sampleProfiles()))
        assertEquals(listOf("x"), filterVisibleModels(null, listOf("x")))
    }
}
