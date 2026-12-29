package com.agent2api.core.routing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 提供商定向模型名规则（上游 v3.7.6 `providers/catalog/routing.rs:19-104,523-575`）。
 *
 * 前三组直接镜像上游单测 `parses_suffix_format_for_label_and_id`、
 * `keeps_backward_compatibility_for_legacy_prefix_format`、
 * `ignores_unknown_provider_tokens_and_invalid_shapes`；其余组覆盖：
 * 开关默认关闭（`providerPrefixedModels=false`）、后缀优先于旧前缀、规范 id 拼写、
 * id 先于 label、label 先于后一项 id、ASCII-only 大小写、Rust `trim` 空白集、
 * Key 白名单等价名与广告清单的候选名。
 */
class ModelSuffixTest {

    private fun providers() = listOf(
        ProviderToken("raccoon", "小浣熊"),
        ProviderToken("zhipu", "智谱"),
    )

    private fun directed(providerId: String, innerModel: String) = DirectedModel(providerId, innerModel)

    // ── 上游 routing.rs:534-549 ──────────────────────────────────────────

    @Test
    fun parsesSuffixFormatForLabelAndId() {
        val providers = providers()
        assertEquals(directed("raccoon", "glm-4.6"), ModelSuffix.split("glm-4.6/小浣熊", providers))
        assertEquals(directed("raccoon", "glm-4.6"), ModelSuffix.split("glm-4.6/raccoon", providers))
        // 模型名自身携带 `/`：按最后一道 `/` 拆，保留 `deepseek-ai/DeepSeek-V3`
        assertEquals(
            directed("raccoon", "deepseek-ai/DeepSeek-V3"),
            ModelSuffix.split("deepseek-ai/DeepSeek-V3/小浣熊", providers),
        )
    }

    // ── 上游 routing.rs:551-562 ──────────────────────────────────────────

    @Test
    fun keepsBackwardCompatibilityForLegacyPrefixFormat() {
        val providers = providers()
        assertEquals(directed("raccoon", "glm-4.6"), ModelSuffix.split("小浣熊/glm-4.6", providers))
        assertEquals(
            directed("raccoon", "deepseek-ai/DeepSeek-V3"),
            ModelSuffix.split("raccoon/deepseek-ai/DeepSeek-V3", providers),
        )
    }

    // ── 上游 routing.rs:564-574 ──────────────────────────────────────────

    @Test
    fun ignoresUnknownProviderTokensAndInvalidShapes() {
        val providers = providers()
        assertNull(ModelSuffix.split("deepseek-ai/DeepSeek-V3", providers))
        assertNull(ModelSuffix.split("glm-4.6", providers))
        assertNull(ModelSuffix.split("/小浣熊", providers))
        assertNull(ModelSuffix.split("glm-4.6/", providers))
    }

    @Test
    fun ignoresBlankInputAndBlankProviders() {
        val providers = providers()
        assertNull(ModelSuffix.split("", providers))
        assertNull(ModelSuffix.split("   ", providers))
        assertNull(ModelSuffix.split("/", providers))
        assertNull(ModelSuffix.split("glm-4.6/   ", providers))
        assertNull(ModelSuffix.split("glm-4.6/raccoon", emptyList()))
        assertNull(ModelSuffix.split("glm-4.6/raccoon", listOf(ProviderToken("   ", "   "))))
    }

    // ── 开关：默认关闭 = 不解析、原样返回 ─────────────────────────────────

    @Test
    fun disabledSwitchNeverParsesAndKeepsInputVerbatim() {
        val providers = providers()
        // 关闭时即使形状完全命中，也必须原样返回（含首尾空白，不改写）
        assertEquals(
            ModelSuffixTarget.Plain(" glm-4.6/raccoon "),
            ModelSuffix.resolve(" glm-4.6/raccoon ", providers, enabled = false),
        )
        assertEquals(
            ModelSuffixTarget.Plain("glm-4.6/小浣熊"),
            ModelSuffix.resolve("glm-4.6/小浣熊", providers, enabled = false),
        )
        assertFalse(ModelSuffix.isDirected("glm-4.6/raccoon", providers, enabled = false))
        // 上游默认值即为 false（config/types.rs:1321）；此处锚定常量
        assertEquals("providerPrefixedModels", ModelSuffix.SETTING_KEY)
    }

    @Test
    fun enabledSwitchReturnsDirectedOnMatchAndPlainFallbackOtherwise() {
        val providers = providers()
        assertEquals(
            ModelSuffixTarget.Directed("raccoon", "glm-4.6"),
            ModelSuffix.resolve("glm-4.6/小浣熊", providers, enabled = true),
        )
        assertTrue(ModelSuffix.isDirected("glm-4.6/小浣熊", providers, enabled = true))
        // 未命中：整串原样（不 trim、不改写），按普通模型名走原有路由
        assertEquals(
            ModelSuffixTarget.Plain("  deepseek-ai/DeepSeek-V3  "),
            ModelSuffix.resolve("  deepseek-ai/DeepSeek-V3  ", providers, enabled = true),
        )
        assertFalse(ModelSuffix.isDirected("deepseek-ai/DeepSeek-V3", providers, enabled = true))
    }

    // ── 后缀优先于旧前缀 ──────────────────────────────────────────────────

    @Test
    fun suffixWinsOverLegacyPrefixWhenBothEndsMatchProviders() {
        val providers = providers()
        // 末段 zhipu 命中后缀 → 模型名是 `raccoon/glm-4.6`（不再递归拆）
        assertEquals(
            directed("zhipu", "raccoon/glm-4.6"),
            ModelSuffix.split("raccoon/glm-4.6/zhipu", providers),
        )
        // 末段未知 → 回退旧前缀，剩余部分整体保留（含内部 `/`）
        assertEquals(
            directed("raccoon", "glm-4.6/unknown"),
            ModelSuffix.split("raccoon/glm-4.6/unknown", providers),
        )
        // 首段与末段都是未知提供商 → 不命中任何格式
        assertNull(ModelSuffix.split("unknown-a/glm-4.6/unknown-b", providers))
    }

    @Test
    fun suffixIsTriedBeforePrefixWithSplitShapes() {
        val providers = providers()
        // 含两道 `/`，末段是 provider → 后缀优先，模型名保留首段（首段恰为 provider 也不影响）
        assertEquals(
            directed("raccoon", "zhipu/glm-4.6"),
            ModelSuffix.split("zhipu/glm-4.6/raccoon", providers),
        )
    }

    // ── token 匹配细节（routing.rs:35-51）────────────────────────────────

    @Test
    fun matchProviderReturnsCanonicalIdFromListNotUserSpelling() {
        val providers = providers()
        assertEquals("raccoon", ModelSuffix.matchProvider("RACCOON", providers))
        assertEquals("raccoon", ModelSuffix.matchProvider("RacCoon", providers))
        assertEquals("zhipu", ModelSuffix.matchProvider("ZHIPU", providers))
        assertEquals(directed("raccoon", "glm-4.6"), ModelSuffix.split("glm-4.6/RACCOON", providers))
        assertEquals(directed("zhipu", "glm-4.6"), ModelSuffix.split("glm-4.6/ZHIPU", providers))
    }

    @Test
    fun providerIdMatchesBeforeLabel() {
        // id 阶段遍历全部提供商；即使前一项的 label 等于后一项的 id，也先命中 id
        val providers = listOf(
            ProviderToken("foo", "bar"),
            ProviderToken("bar", "baz"),
        )
        assertEquals("bar", ModelSuffix.matchProvider("bar", providers))
        assertEquals("foo", ModelSuffix.matchProvider("foo", providers))
        assertEquals("bar", ModelSuffix.matchProvider("BAR", providers))
    }

    @Test
    fun labelMatchesAfterAllIdsAndInProviderOrder() {
        // 两项显示名相同：按提供商列表顺序取第一个
        val providers = listOf(
            ProviderToken("alpha", "shared"),
            ProviderToken("beta", "shared"),
        )
        assertEquals("alpha", ModelSuffix.matchProvider("shared", providers))
        assertEquals(directed("alpha", "m"), ModelSuffix.split("m/shared", providers))
        // 显示名比较会 trim；provider id 本身不做 trim
        val padded = listOf(ProviderToken("padded", "  小浣熊  "), ProviderToken(" spaced-id ", " x "))
        assertEquals("padded", ModelSuffix.matchProvider("小浣熊", padded))
        assertNull(ModelSuffix.matchProvider("spaced-id", padded))
        // 空 label 不参与匹配；空 token 永不命中
        assertNull(ModelSuffix.matchProvider("", providers()))
        assertNull(ModelSuffix.matchProvider("   ", providers()))
        val blankLabel = listOf(ProviderToken("only-id", "   "))
        assertEquals("only-id", ModelSuffix.matchProvider("only-id", blankLabel))
        assertNull(ModelSuffix.matchProvider("  ", blankLabel))
    }

    @Test
    fun asciiOnlyCaseFoldingForNonAsciiCharacters() {
        // 上游用 Rust eq_ignore_ascii_case：非 ASCII 字母不做大小写折叠
        val providers = listOf(ProviderToken("umlaut", "ÖLM"))
        assertNull(ModelSuffix.matchProvider("ölm", providers))
        assertNull(ModelSuffix.split("glm/ölm", providers))
        // ASCII 部分仍折叠
        assertEquals("umlaut", ModelSuffix.matchProvider("Ölm", providers))
        assertEquals("umlaut", ModelSuffix.matchProvider("ÖLM", providers))
    }

    // ── 空白：Rust str::trim 的 White_Space 集 ─────────────────────────────

    @Test
    fun trimsUnicodeWhiteSpaceLikeRust() {
        val providers = providers()
        // NBSP / 窄不换行空格 / 全角空格在 Rust 属于 White_Space（Java/Kotlin 默认 trim 不吃 NBSP 系）
        assertEquals("raccoon", ModelSuffix.matchProvider("\u00A0raccoon\u00A0", providers))
        assertEquals("raccoon", ModelSuffix.matchProvider("\u202Fraccoon\u202F", providers))
        assertEquals(
            directed("raccoon", "glm-4.6"),
            ModelSuffix.split("\u3000glm-4.6\u3000/\u3000raccoon\u3000", providers),
        )
        // Java 额外视为空白的 U+001C..U+001F 不是 Rust White_Space：不 trim、不命中
        assertNull(ModelSuffix.matchProvider("\u001Craccoon", providers))
        // 模型名/显示名两端空白被去掉，内部空白保留
        val padded = listOf(ProviderToken("padded", " 小浣熊 "))
        assertEquals(
            directed("padded", "glm-4.6"),
            ModelSuffix.split("  glm-4.6  /  小浣熊  ", padded),
        )
        // 旧前缀分支：upstream routing.rs:67-69 对 prefix 与 rest 都 trim，所以内层模型名两端空白也被去掉，
        // 仅保留内部空白（" glm 4.6 " → "glm 4.6"）
        assertEquals(
            directed("padded", "glm 4.6"),
            ModelSuffix.split(" padded/ glm 4.6 ", padded),
        )
    }

    // ── Key 白名单等价名（pipeline.rs:411-423）────────────────────────────

    @Test
    fun scopeEquivalentsFollowsUpstreamOrderAndCanonicalLabel() {
        val providers = providers()
        val match = ModelSuffix.split("glm-4.6/RACCOON", providers)!!
        assertEquals(
            listOf(
                "glm-4.6/RACCOON",          // requested_model
                "glm-4.6/小浣熊",            // canonical_suffix（label）
                "小浣熊/glm-4.6",            // legacy_prefix
                "glm-4.6/raccoon",           // id_suffix
                "raccoon/glm-4.6",           // id_prefix
            ),
            ModelSuffix.scopeEquivalents("glm-4.6/RACCOON", match, providerLabel = "小浣熊"),
        )
        // label 先 trim 再拼
        assertEquals(
            listOf(
                "glm-4.6/小浣熊",
                "glm-4.6/小浣熊",
                "小浣熊/glm-4.6",
                "glm-4.6/raccoon",
                "raccoon/glm-4.6",
            ),
            ModelSuffix.scopeEquivalents("glm-4.6/小浣熊", match, providerLabel = " 小浣熊 "),
        )
        // 模型名自带 `/` 时等价名照拼
        val nested = ModelSuffix.split("deepseek-ai/DeepSeek-V3/小浣熊", providers)!!
        assertEquals(
            listOf(
                "deepseek-ai/DeepSeek-V3/小浣熊",
                "deepseek-ai/DeepSeek-V3/小浣熊",
                "小浣熊/deepseek-ai/DeepSeek-V3",
                "deepseek-ai/DeepSeek-V3/raccoon",
                "raccoon/deepseek-ai/DeepSeek-V3",
            ),
            ModelSuffix.scopeEquivalents("deepseek-ai/DeepSeek-V3/小浣熊", nested, providerLabel = "小浣熊"),
        )
    }

    // ── 广告清单（view.rs:139-206,338-352）────────────────────────────────

    @Test
    fun canonicalAdvertisedIdUsesTrimmedLabel() {
        assertEquals("glm-4.6/小浣熊", ModelSuffix.canonicalAdvertisedId("glm-4.6", "小浣熊"))
        assertEquals("glm-4.6/小浣熊", ModelSuffix.canonicalAdvertisedId("glm-4.6", " 小浣熊 "))
        assertEquals(
            "deepseek-ai/DeepSeek-V3/小浣熊",
            ModelSuffix.canonicalAdvertisedId("deepseek-ai/DeepSeek-V3", "小浣熊"),
        )
    }

    @Test
    fun advertisedNamesListsAllFourFormsPlusBareId() {
        assertEquals(
            listOf(
                "glm-4.6/小浣熊",
                "小浣熊/glm-4.6",
                "glm-4.6/raccoon",
                "raccoon/glm-4.6",
                "glm-4.6",
            ),
            ModelSuffix.advertisedNames(
                rawModelId = "glm-4.6",
                providerId = "raccoon",
                providerLabel = " 小浣熊 ",
            ),
        )
        // label 为空或模型 id 为空：上游不生成后缀条目
        assertNull(ModelSuffix.advertisedNames("glm-4.6", "raccoon", "   "))
        assertNull(ModelSuffix.advertisedNames("", "raccoon", "小浣熊"))
    }
}