package com.agent2api.core

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * `ModelPricing.kt` 纯函数单元测试。移植上游 `core/model_pricing/calc.rs`、`catalog.rs`、
 * `types.rs`、`peak.rs` 的确定性用例；官方目录价经 [FakeCatalog] 注入，
 * 全套件不触网、不读 DB、不读系统时钟（时间戳 / 时区 / 汇率均显式传入）。
 */
class ModelPricingTest {

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    private val utc: ZoneId = ZoneOffset.UTC

    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")

    private fun ts(iso: String): Long = Instant.parse(iso).toEpochMilli()

    private fun assertUsd(expected: Double, actual: Double, eps: Double = 1e-9) {
        assertEquals(expected, actual, eps)
    }

    private fun assertFail(result: Result<*>) {
        assertTrue("expected failure, got success: $result", result.isFailure)
    }

    private fun assertFail(expectedMessage: String, result: Result<*>) {
        assertTrue("expected failure, got success: $result", result.isFailure)
        assertEquals(expectedMessage, result.exceptionOrNull()?.message)
    }

    private fun priced(outcome: RequestCostOutcome): RequestCostDetail {
        assertTrue("expected Priced but was $outcome", outcome is RequestCostOutcome.Priced)
        return (outcome as RequestCostOutcome.Priced).detail
    }

    private fun tariff(
        settings: ModelPricingSettings,
        providerId: String,
        modelId: String,
        catalog: PricingCatalog = PricingCatalog.NONE,
        lookup: (String) -> CustomProviderInfo? = { null },
    ): ResolvedTariff {
        val resolved = ModelPricing.resolveTariff(settings, providerId, modelId, catalog, lookup)
        assertNotNull("expected tariff for $providerId/$modelId", resolved)
        return resolved!!
    }

    private class FakeCatalog(
        private val providerPrices: Map<String, ModelPrice> = emptyMap(),
        private val makerFor: (providerId: String?, modelId: String, peakHint: String?) -> ModelPrice? =
            { _, _, _ -> null },
    ) : PricingCatalog {
        var lastMakerProvider: String? = null
        var lastMakerHint: String? = null

        override fun providerListPrice(providerId: String, modelId: String): ModelPrice? =
            providerPrices["$providerId/$modelId"]

        override fun makerListPriceForProvider(
            providerId: String?,
            modelId: String,
            peakProviderHint: String?,
        ): ModelPrice? {
            lastMakerProvider = providerId
            lastMakerHint = peakProviderHint
            return makerFor(providerId, modelId, peakProviderHint)
        }
    }

    /** 对齐上游 wps-lingxi（CNY）与 workbuddy-intl（USD）的 glm 制造方基准价。 */
    private val glmMaker: (String?, String, String?) -> ModelPrice? = { providerId, modelId, _ ->
        when (modelId.lowercase()) {
            "glm-5.3" ->
                if (providerId == "wps-lingxi") ModelPrice(input = 8.0, output = 28.0, currency = "cny")
                else ModelPrice(input = 1.1, output = 3.9)
            "claude-sonnet-4-5" -> ModelPrice(input = 3.0, output = 15.0)
            else -> null
        }
    }

    // ------------------------------------------------------------------
    // 上游 calc.rs 用例移植
    // ------------------------------------------------------------------

    @Test
    fun domesticProviderUsesNativeCnyAndKeepsIntlModelsUsd() {
        val catalog = FakeCatalog(
            providerPrices = mapOf(
                "wps-lingxi/glm-5.3" to ModelPrice(input = 8.0, output = 28.0, currency = "cny"),
                "wps-lingxi/GLM-5.3-Flash" to ModelPrice(input = 0.8, output = 2.8, currency = "cny"),
                "wps-lingxi/qwen3.8_flash" to ModelPrice(input = 0.8, output = 2.7, currency = "cny"),
                "wps-lingxi/minimax_m3" to ModelPrice(input = 2.1, output = 8.4, currency = "cny"),
                "wps-lingxi/doubao_seed_2_1_pro_260401" to ModelPrice(input = 6.0, output = 30.0, currency = "cny"),
                "wps-lingxi/deepseek-v4.1-flash" to ModelPrice(input = 1.0, output = 4.0, currency = "cny"),
            ),
            makerFor = glmMaker,
        )
        val settings = ModelPricingSettings()

        val glm = tariff(settings, "wps-lingxi", "GLM-5.3", catalog)
        assertEquals("cny", glm.price.currencyCode())
        assertEquals(8.0, glm.price.input, 1e-6)
        assertEquals(28.0, glm.price.output, 1e-6)

        val flash = tariff(settings, "wps-lingxi", "GLM-5.3-Flash", catalog)
        assertEquals("cny", flash.price.currencyCode())
        assertEquals(0.8, flash.price.input, 1e-6)
        assertEquals(2.8, flash.price.output, 1e-6)

        val qwen = tariff(settings, "wps-lingxi", "qwen3.8_flash", catalog)
        assertEquals("cny", qwen.price.currencyCode())
        assertEquals(0.8, qwen.price.input, 1e-6)
        assertEquals(2.7, qwen.price.output, 1e-6)

        val minimax = tariff(settings, "wps-lingxi", "minimax_m3", catalog)
        assertEquals("cny", minimax.price.currencyCode())
        assertEquals(2.1, minimax.price.input, 1e-6)
        assertEquals(8.4, minimax.price.output, 1e-6)

        val doubao = tariff(settings, "wps-lingxi", "doubao_seed_2_1_pro_260401", catalog)
        assertEquals("cny", doubao.price.currencyCode())
        assertEquals(6.0, doubao.price.input, 1e-6)
        assertEquals(30.0, doubao.price.output, 1e-6)

        val deepseek = tariff(settings, "wps-lingxi", "deepseek-v4.1-flash", catalog)
        assertEquals("cny", deepseek.price.currencyCode())
        assertEquals(1.0, deepseek.price.input, 1e-6)
        assertEquals(4.0, deepseek.price.output, 1e-6)

        val claude = tariff(settings, "wps-lingxi", "claude-sonnet-4-5", catalog)
        assertEquals("usd", claude.price.currencyCode())

        val intlGlm = tariff(settings, "workbuddy-intl", "glm-5.3", catalog)
        assertEquals("usd", intlGlm.price.currencyCode())
    }

    @Test
    fun customCnyPriceConvertsCostToUsdAndPreservesSameAsRegion() {
        val settings = ModelPricingSettings(
            modelPrices = mapOf("custom/local-model" to ModelPrice(input = 10.0, output = 20.0, currency = "cny")),
            modelSameAs = mapOf("*/alias-glm" to "glm-5.3"),
        ).normalized().getOrThrow()

        val cnyPrice = settings.modelPrices.getValue("custom/local-model")
        // 0.5M * 10 + 0.25M * 20 = 10 CNY => 10 / 7 USD
        assertUsd(10.0, cnyPrice.costSplit(500_000, 250_000, 0, 0, 0))
        assertUsd(10.0 / 7.0, cnyPrice.costUsd(500_000, 250_000, 0, 0, 0, 7.0))
        // 汇率非法时按原币种返回
        assertUsd(10.0, cnyPrice.costUsd(500_000, 250_000, 0, 0, 0, 0.0))
        assertUsd(10.0, cnyPrice.costUsd(500_000, 250_000, 0, 0, 0, Double.NaN))

        val detail = priced(
            ModelPricing.calcRequestCostDetail(
                settings, "custom", "local-model", "", 0,
                1_000_000, 0, 0, 0, 0,
            ),
        )
        assertUsd(10.0 / ModelPricing.FX_FALLBACK, detail.costUsd)
        assertEquals("custom", detail.source)
        assertNull(detail.sameAs)

        val catalog = FakeCatalog(makerFor = glmMaker)
        val sameCn = tariff(settings, "wps-lingxi", "alias-glm", catalog)
        assertEquals("same_as", sameCn.source)
        assertEquals("cny", sameCn.price.currencyCode())
        assertEquals(8.0, sameCn.price.input, 1e-6)
        assertEquals("glm-5.3", sameCn.sameAs)

        val sameIntl = tariff(settings, "workbuddy-intl", "alias-glm", FakeCatalog(makerFor = glmMaker))
        assertEquals("usd", sameIntl.price.currencyCode())
    }

    @Test
    fun customCreditRateAndCostModeFollowThreeTierPriority() {
        val settings = ModelPricingSettings(
            modelCreditRates = mapOf(
                "*/claude-sonnet-4-5" to 1.5,
                "cursor/*" to 2.0,
                "cursor/claude-sonnet-4-5" to 0.0,
            ),
            modelCostModes = mapOf(
                "*/claude-sonnet-4-5" to "price",
                "cursor/*" to "credit",
                "cursor/gpt-5" to "price",
            ),
        ).normalized().getOrThrow()

        // 精确 provider/model 胜出 provider/* 与 */model，且 0.0（免费）被保留
        val exact = ModelPricing.resolveCreditRate(settings, "cursor", "claude-sonnet-4-5")
        assertNotNull(exact)
        assertEquals(0.0, exact!!.rate, 0.0)
        assertEquals("custom", exact.source)

        // provider/* 胜出 */model
        val provWild = ModelPricing.resolveCreditRate(settings, "cursor", "gpt-5")
        assertNotNull(provWild)
        assertEquals(2.0, provWild!!.rate, 0.0)
        assertEquals("provider_wildcard", provWild.source)

        // */model 覆盖其他提供商
        val modelWild = ModelPricing.resolveCreditRate(settings, "windsurf", "claude-sonnet-4-5")
        assertNotNull(modelWild)
        assertEquals(1.5, modelWild!!.rate, 0.0)
        assertEquals("model_wildcard", modelWild.source)

        // 未命中返回 null
        assertNull(ModelPricing.resolveCreditRate(settings, "windsurf", "gpt-5"))

        // 成本模式优先级
        assertEquals("price", ModelPricing.resolveCostMode(settings, "cursor", "gpt-5"))
        assertEquals("credit", ModelPricing.resolveCostMode(settings, "cursor", "claude-sonnet-4-5"))
        assertEquals("price", ModelPricing.resolveCostMode(settings, "windsurf", "claude-sonnet-4-5"))
        assertEquals("auto", ModelPricing.resolveCostMode(settings, "windsurf", "gpt-5"))
    }

    @Test
    fun creditRateAndCostModeValidationRejectsInvalidValues() {
        assertFail(
            ModelPricingSettings(modelCreditRates = mapOf("cursor/gpt-5" to -1.0)).normalized(),
        )
        assertFail(
            ModelPricingSettings(modelCreditRates = mapOf("cursor/gpt-5" to 1.2345)).normalized(),
        )
        assertFail(
            "自定义积分倍率键格式无效: no-slash",
            ModelPricingSettings(modelCreditRates = mapOf("no-slash" to 1.0)).normalized(),
        )
        assertFail(
            ModelPricingSettings(modelCostModes = mapOf("cursor/gpt-5" to "tokens")).normalized(),
        )
        val autoMode = ModelPricingSettings(modelCostModes = mapOf("cursor/gpt-5" to "auto"))
            .normalized().getOrThrow()
        assertTrue(autoMode.modelCostModes.isEmpty())
    }

    // ------------------------------------------------------------------
    // 费用算术（types.rs）
    // ------------------------------------------------------------------

    @Test
    fun atPromptPicksTierByStrictlyGreaterTotalInput() {
        val p = ModelPrice(
            input = 1.0, output = 2.0,
            tiers = listOf(
                PriceTier(above = 100_000, input = 3.0, output = 4.0),
                PriceTier(above = 200_000, input = 5.0, output = 6.0),
            ),
        )
        assertEquals(1.0, p.atPrompt(50_000).input, 0.0)
        assertEquals(1.0, p.atPrompt(100_000).input, 0.0)
        assertEquals(3.0, p.atPrompt(100_001).input, 0.0)
        assertEquals(5.0, p.atPrompt(300_000).input, 0.0)
        assertEquals(6.0, p.atPrompt(300_000).output, 0.0)
    }

    @Test
    fun costSplitUsesTierOverrideForTotalInputTokens() {
        val p = ModelPrice(input = 1.0, tiers = listOf(PriceTier(above = 100_000, input = 3.0)))
        // total = 150_000 > 100_000 → 阶梯价 3
        assertUsd(0.45, p.costSplit(150_000, 0, 0, 0, 0))
        // total = 100_000 不触发
        assertUsd(0.1, p.costSplit(100_000, 0, 0, 0, 0))
    }

    @Test
    fun costSplitSplitsAndClampsOneHourCacheWrite() {
        val p = ModelPrice(input = 1.0, output = 2.0, cacheRead = 3.0, cacheWrite = 4.0, cacheWrite1h = 8.0)
        // c1h=400k×8 + c5m=600k×4
        assertUsd(5.6, p.costSplit(0, 0, 0, 1_000_000, 400_000))
        // 1h 超出总量时夹到 cacheWrite
        assertUsd(8.0, p.costSplit(0, 0, 0, 1_000_000, 2_000_000))
        // 负 token 全部按 0
        assertUsd(0.0, p.costSplit(-5, -5, -5, -5, -5))
    }

    @Test
    fun flatPriceOneHourFallsBackToCacheWrite() {
        assertEquals(8.0, FlatPrice(1.0, 2.0, 3.0, 4.0, 8.0).oneHour(), 0.0)
        assertEquals(4.0, FlatPrice(1.0, 2.0, 3.0, 4.0, 0.0).oneHour(), 0.0)
    }

    @Test
    fun applyOneHourForOnlyFillsMissingClaudeOneHourPrice() {
        val base = ModelPrice(
            input = 5.0, cacheWrite = 25.0,
            tiers = listOf(PriceTier(above = 100_000, input = 6.0, cacheWrite = 30.0)),
        )
        val claude = base.applyOneHourFor("claude-sonnet-4-5")
        assertEquals(10.0, claude.cacheWrite1h, 0.0)
        assertEquals(12.0, claude.tiers.single().cacheWrite1h, 0.0)
        // 非 Claude 模型不变
        assertEquals(base, base.applyOneHourFor("gpt-5"))
        // 已有 1h 价不变
        val with1h = ModelPrice(input = 5.0, cacheWrite = 25.0, cacheWrite1h = 9.0)
        assertEquals(with1h, with1h.applyOneHourFor("claude-sonnet-4-5"))
    }

    @Test
    fun timesMultipliesAllPricesAndKeepsTiers() {
        val p = ModelPrice(
            input = 1.0, output = 2.0, cacheRead = 3.0, cacheWrite = 4.0, cacheWrite1h = 5.0,
            tiers = listOf(PriceTier(above = 10, input = 1.0, cacheWrite1h = 2.0)),
            peak = "deepseek", currency = "cny",
        )
        val out = p.times(2.0)
        assertEquals(2.0, out.input, 0.0)
        assertEquals(10.0, out.cacheWrite1h, 0.0)
        assertEquals(2.0, out.tiers.single().input, 0.0)
        assertEquals(4.0, out.tiers.single().cacheWrite1h, 0.0)
        assertEquals(10, out.tiers.single().above)
        assertEquals("deepseek", out.peak)
        assertEquals("cny", out.currency)
    }

    @Test
    fun isZeroAndCurrencyCode() {
        assertTrue(ModelPrice().isZero())
        assertFalse(ModelPrice(input = 0.0, tiers = listOf(PriceTier(above = 1))).isZero())
        assertEquals("cny", ModelPrice(currency = " CNY ").currencyCode())
        assertEquals("usd", ModelPrice(currency = "USD").currencyCode())
        assertEquals("usd", ModelPrice().currencyCode())
    }

    // ------------------------------------------------------------------
    // 校验与规范化（types.rs）
    // ------------------------------------------------------------------

    @Test
    fun modelPriceNormalizedSortsTiersAndTrimsFields() {
        val p = ModelPrice(
            input = 1.0, peak = " deepseek ", currency = "CNY",
            tiers = listOf(
                PriceTier(above = 200_000, input = 1.0),
                PriceTier(above = 100_000, input = 2.0),
            ),
        ).normalized().getOrThrow()
        assertEquals(listOf(100_000L, 200_000L), p.tiers.map { it.above })
        assertEquals("deepseek", p.peak)
        assertEquals("cny", p.currency)
    }

    @Test
    fun modelPriceNormalizedErrorMessages() {
        assertFail("阶梯阈值 token 数必须大于 0", ModelPrice(tiers = listOf(PriceTier(above = 0))).normalized())
        assertFail("阶梯输出 单价不能为负数", ModelPrice(tiers = listOf(PriceTier(above = 1, output = -1.0))).normalized())
        assertFail("输入 单价不能为负数", ModelPrice(input = -1.0).normalized())
        assertFail("输入 单价不能为负数", ModelPrice(input = Double.NaN).normalized())
        assertFail("1h 缓存写入 单价不能为负数", ModelPrice(cacheWrite1h = -0.5).normalized())
    }

    @Test
    fun settingsNormalizedTrimsDropsAndKeeps() {
        val settings = ModelPricingSettings(
            currency = " CNY ",
            modelPrices = mapOf(" p/m " to ModelPrice(input = 1.0)),
            modelSameAs = mapOf("p/a" to " x ", "p/empty" to "  "),
            providerPricing = mapOf("p" to ProviderPricingRule(), "q" to ProviderPricingRule(priceRate = 1.5)),
            modelCostModes = mapOf("p/auto" to "AUTO", "p/price" to " PRICE "),
        ).normalized().getOrThrow()
        assertEquals("cny", settings.currency)
        assertEquals(setOf("p/m"), settings.modelPrices.keys)
        assertEquals(mapOf("p/a" to "x"), settings.modelSameAs)
        assertEquals(setOf("q"), settings.providerPricing.keys)
        assertEquals(mapOf("p/price" to "price"), settings.modelCostModes)
    }

    @Test
    fun settingsNormalizedErrorMessagesAndDeterministicFirstKey() {
        assertFail(
            "自定义单价键格式无效: no-slash",
            ModelPricingSettings(modelPrices = mapOf("no-slash" to ModelPrice())).normalized(),
        )
        assertFail(
            "自定义单价键格式无效: a-no-slash",
            ModelPricingSettings(
                modelPrices = mapOf(
                    "b/ok" to ModelPrice(input = 1.0),
                    "a-no-slash" to ModelPrice(),
                ),
            ).normalized(),
        )
        assertFail(
            "输入 单价不能为负数",
            ModelPricingSettings(modelPrices = mapOf("p/m" to ModelPrice(input = -1.0))).normalized(),
        )
        assertFail(
            "成本模式键格式无效: no-slash",
            ModelPricingSettings(modelCostModes = mapOf("no-slash" to "price")).normalized(),
        )
    }

    @Test
    fun validateRateValueBoundsAndPrecision() {
        assertFail("倍率必须在 0 到 1000 之间", ModelPricing.validateRateValue(-1.0, true))
        assertFail("倍率必须在 0 到 1000 之间", ModelPricing.validateRateValue(0.0, false))
        assertFail("倍率必须在 0 到 1000 之间", ModelPricing.validateRateValue(1001.0, true))
        assertFail("倍率必须在 0 到 1000 之间", ModelPricing.validateRateValue(Double.NaN, true))
        assertFail("倍率最多支持三位小数", ModelPricing.validateRateValue(1.2345, true))
        assertEquals(1.234, ModelPricing.validateRateValue(1.234, true).getOrThrow(), 0.0)
        assertEquals(2.0, ModelPricing.validateRateValue(2.0, false).getOrThrow(), 0.0)
    }

    @Test
    fun normalizeCostModeAndCurrency() {
        assertNull(ModelPricing.normalizeCostMode("").getOrNull())
        assertNull(ModelPricing.normalizeCostMode("AUTO").getOrNull())
        assertEquals("price", ModelPricing.normalizeCostMode(" Price ").getOrNull())
        assertEquals("credit", ModelPricing.normalizeCostMode("credit").getOrNull())
        assertFail("无效的成本模式: tokens", ModelPricing.normalizeCostMode("tokens"))
        assertEquals("cny", ModelPricing.normalizePriceCurrency(" CNY "))
        assertEquals("cny", ModelPricing.normalizePriceCurrency("cny"))
        assertEquals("", ModelPricing.normalizePriceCurrency("USD"))
        assertEquals("", ModelPricing.normalizePriceCurrency(""))
    }

    @Test
    fun parseClockMinutesAndNormalizeClockStr() {
        assertEquals(1440, ModelPricing.parseClockMinutes("24:00"))
        assertEquals(30, ModelPricing.parseClockMinutes("0:30"))
        assertEquals(600, ModelPricing.parseClockMinutes("  10:00  "))
        assertNull(ModelPricing.parseClockMinutes("9:5"))
        assertNull(ModelPricing.parseClockMinutes("24:01"))
        assertNull(ModelPricing.parseClockMinutes("09:05:00"))
        assertNull(ModelPricing.parseClockMinutes("ab:cd"))
        assertNull(ModelPricing.parseClockMinutes("1:60"))
        assertEquals("09:30" to 570, ModelPricing.normalizeClockStr("9:30"))
        assertEquals("24:00" to 1440, ModelPricing.normalizeClockStr("24:00"))
        assertEquals("08:05" to 485, ModelPricing.normalizeClockStr("8:05"))
        assertNull(ModelPricing.normalizeClockStr("9:5"))
    }

    @Test
    fun normalizeProviderRuleAcceptsAndNormalizes() {
        val rule = ProviderPricingRule(
            priceRate = 1.5,
            rateWindows = listOf(RateWindow(days = listOf(6, 0, 3), start = "9:30", end = "18:00", rate = 1.234)),
        )
        assertEquals(
            ProviderPricingRule(
                priceRate = 1.5,
                rateWindows = listOf(RateWindow(days = listOf(0, 3, 6), start = "09:30", end = "18:00", rate = 1.234)),
            ),
            ModelPricing.normalizeProviderRule(rule).getOrThrow(),
        )
    }

    @Test
    fun normalizeProviderRuleErrorMessages() {
        val nine = (1..9).map { RateWindow(start = "00:00", end = "23:00", rate = 1.0) }
        assertFail(
            "单个提供商最多配置 8 个分时倍率时段",
            ModelPricing.normalizeProviderRule(ProviderPricingRule(rateWindows = nine)),
        )
        assertFail(
            "第 1 个时段的开始时间格式应为 HH:MM",
            ModelPricing.normalizeProviderRule(ProviderPricingRule(rateWindows = listOf(RateWindow(start = "9:5", end = "18:00", rate = 1.0)))),
        )
        assertFail(
            "第 1 个时段的结束时间格式应为 HH:MM（可填 24:00）",
            ModelPricing.normalizeProviderRule(ProviderPricingRule(rateWindows = listOf(RateWindow(start = "08:00", end = "25:00", rate = 1.0)))),
        )
        assertFail(
            "第 1 个时段的开始时间不能是 24:00",
            ModelPricing.normalizeProviderRule(ProviderPricingRule(rateWindows = listOf(RateWindow(start = "24:00", end = "23:00", rate = 1.0)))),
        )
        assertFail(
            "第 1 个时段的开始和结束时间不能相同",
            ModelPricing.normalizeProviderRule(ProviderPricingRule(rateWindows = listOf(RateWindow(start = "08:00", end = "8:00", rate = 1.0)))),
        )
        assertFail(
            "第 1 个时段的星期取值范围应为 0（周日）到 6（周六）",
            ModelPricing.normalizeProviderRule(ProviderPricingRule(rateWindows = listOf(RateWindow(days = listOf(7), start = "08:00", end = "09:00", rate = 1.0)))),
        )
        assertFail(
            "倍率必须在 0 到 1000 之间",
            ModelPricing.normalizeProviderRule(ProviderPricingRule(rateWindows = listOf(RateWindow(start = "08:00", end = "09:00", rate = 0.0)))),
        )
        assertFail(
            "倍率必须在 0 到 1000 之间",
            ModelPricing.normalizeProviderRule(ProviderPricingRule(priceRate = 0.0)),
        )
    }

    // ------------------------------------------------------------------
    // 峰谷与分时窗口（peak.rs）
    // ------------------------------------------------------------------

    @Test
    fun isPeakAtWeekdayWindowsAndWeekends() {
        val monday0230 = ts("2026-01-05T02:30:00Z")
        val monday1300 = ts("2026-01-05T13:00:00Z")
        val saturday0230 = ts("2026-01-03T02:30:00Z")
        assertTrue(ModelPricing.isPeakAt("weekdays", monday0230))
        assertFalse(ModelPricing.isPeakAt("ollama", monday0230))
        assertTrue(ModelPricing.isPeakAt("ollama", monday1300))
        assertFalse(ModelPricing.isPeakAt("weekdays", ts("2026-01-05T04:30:00Z")))
        assertFalse(ModelPricing.isPeakAt("weekdays", saturday0230))
        assertFalse(ModelPricing.isPeakAt("weekdays", ts("2026-01-04T02:30:00Z")))
        assertFalse(ModelPricing.isPeakAt("", monday0230))
        assertFalse(ModelPricing.isPeakAt("bogus", monday0230))
        assertFalse(ModelPricing.isPeakAt("weekdays", 0))
        assertFalse(ModelPricing.isPeakAt("weekdays", -1))
    }

    @Test
    fun isPeakAtDeepseekExcludesCnHolidays2026() {
        // 2026-10-01（国庆）北京时间 10:30 → 高峰被节假日排除
        assertFalse(ModelPricing.isPeakAt("deepseek", ts("2026-10-01T02:30:00Z")))
        // 2026-10-08（周四）北京时间 10:30 → 高峰生效
        assertTrue(ModelPricing.isPeakAt("deepseek", ts("2026-10-08T02:30:00Z")))
        // 非 2026 年不适用节假日表
        assertTrue(ModelPricing.isPeakAt("deepseek", ts("2027-01-01T02:30:00Z")))
    }

    @Test
    fun rateWindowAtNormalAndCrossMidnightWindows() {
        val weekday = listOf(RateWindow(days = listOf(1), start = "09:00", end = "18:00", rate = 1.5))
        assertEquals(1.5, ModelPricing.rateWindowAt(weekday, ts("2026-01-05T10:00:00Z"), utc)!!, 0.0)
        assertNull(ModelPricing.rateWindowAt(weekday, ts("2026-01-05T18:30:00Z"), utc))
        assertNull(ModelPricing.rateWindowAt(weekday, ts("2026-01-04T10:00:00Z"), utc))

        val cross = listOf(RateWindow(days = listOf(0), start = "22:00", end = "02:00", rate = 1.2))
        // 周日 23:30（开始日当天）
        assertEquals(1.2, ModelPricing.rateWindowAt(cross, ts("2026-01-04T23:30:00Z"), utc)!!, 0.0)
        // 周一 01:00：凌晨段归属开始日（周日）
        assertEquals(1.2, ModelPricing.rateWindowAt(cross, ts("2026-01-05T01:00:00Z"), utc)!!, 0.0)
        assertNull(ModelPricing.rateWindowAt(cross, ts("2026-01-05T03:00:00Z"), utc))

        // rate=0 的窗口被跳过，继续匹配后续窗口
        val skipZero = listOf(
            RateWindow(start = "00:00", end = "23:00", rate = 0.0),
            RateWindow(start = "10:00", end = "12:00", rate = 2.0),
        )
        assertEquals(2.0, ModelPricing.rateWindowAt(skipZero, ts("2026-01-05T11:00:00Z"), utc)!!, 0.0)

        assertNull(ModelPricing.rateWindowAt(emptyList(), ts("2026-01-05T10:00:00Z"), utc))
        assertNull(ModelPricing.rateWindowAt(weekday, 0, utc))
    }

    @Test
    fun rateWindowAtUsesProvidedZone() {
        val weekday = listOf(RateWindow(days = listOf(1), start = "09:00", end = "18:00", rate = 1.5))
        // UTC 01:30 = 北京时间周一 09:30
        assertEquals(1.5, ModelPricing.rateWindowAt(weekday, ts("2026-01-05T01:30:00Z"), shanghai)!!, 0.0)
        assertNull(ModelPricing.rateWindowAt(weekday, ts("2026-01-05T01:30:00Z"), utc))
    }

    @Test
    fun effectiveAtAppliesPeakThenRateWindow() {
        val rule = ProviderPricingRule(rateWindows = listOf(RateWindow(start = "00:00", end = "23:00", rate = 1.5)))
        val resolved = ResolvedTariff(
            price = ModelPrice(input = 1.0, peak = "weekdays"),
            source = "official",
            sameAs = null,
            priceRate = null,
            providerRule = rule,
        )
        // 周一 02:30 UTC：峰谷 ×2，窗口 ×1.5
        val peak = resolved.effectiveAt(ts("2026-01-05T02:30:00Z"), utc)
        assertEquals(3.0, peak.input, 1e-12)
        assertEquals("", peak.peak)
        // 周六：无峰谷，仅窗口
        val weekend = resolved.effectiveAt(ts("2026-01-03T02:30:00Z"), utc)
        assertEquals(1.5, weekend.input, 1e-12)
        // 原 price 不被修改
        assertEquals("weekdays", resolved.price.peak)
    }

    @Test
    fun peakKindForStaticAndCustomProviders() {
        assertEquals("deepseek", ModelPricing.peakKindFor("DeepSeek"))
        assertEquals("deepseek", ModelPricing.peakKindFor(" deepseek "))
        assertEquals("ollama", ModelPricing.peakKindFor("ollama"))
        assertEquals("ollama", ModelPricing.peakKindFor(" Ollama-Cloud "))
        assertEquals("", ModelPricing.peakKindFor("openai"))
        assertEquals("", ModelPricing.peakKindFor("custom-abc"))
        val lookup: (String) -> CustomProviderInfo? = { id ->
            when (id) {
                "custom-a" -> CustomProviderInfo(presetKey = "DeepSeek")
                "custom-b" -> CustomProviderInfo(baseUrl = "https://api.deepseek.com/v1")
                "custom-c" -> CustomProviderInfo(presetKey = "glm", baseUrl = "https://api.other.com")
                else -> null
            }
        }
        assertEquals("deepseek", ModelPricing.peakKindFor("custom-a", lookup))
        assertEquals("deepseek", ModelPricing.peakKindFor("custom-b", lookup))
        assertEquals("", ModelPricing.peakKindFor("custom-c", lookup))
        // 非 custom- 前缀不做自定义查找
        assertEquals("", ModelPricing.peakKindFor("a", lookup))
    }

    // ------------------------------------------------------------------
    // 国内渠道判定（cn_prices.rs）
    // ------------------------------------------------------------------

    @Test
    fun isDomesticCnProviderStaticListAndCustomMatches() {
        assertTrue(ModelPricing.isDomesticCnProvider("wps-lingxi"))
        assertTrue(ModelPricing.isDomesticCnProvider("WPS-LINGXI"))
        assertTrue(ModelPricing.isDomesticCnProvider("volcengine"))
        assertTrue(ModelPricing.isDomesticCnProvider("deepseek-web"))
        assertFalse(ModelPricing.isDomesticCnProvider("openai"))
        assertFalse(ModelPricing.isDomesticCnProvider("  "))
        val lookup: (String) -> CustomProviderInfo? = { id ->
            when (id) {
                "custom-a" -> CustomProviderInfo(presetKey = "GLM-CN")
                "custom-b" -> CustomProviderInfo(baseUrl = "https://api.moonshot.cn/v1")
                "custom-c" -> CustomProviderInfo(baseUrl = "https://api.openai.com/v1")
                else -> null
            }
        }
        assertTrue(ModelPricing.isDomesticCnProvider("custom-a", lookup))
        assertTrue(ModelPricing.isDomesticCnProvider("custom-b", lookup))
        assertFalse(ModelPricing.isDomesticCnProvider("custom-c", lookup))
        // 非 custom- 前缀不做自定义查找
        assertFalse(ModelPricing.isDomesticCnProvider("unknown", lookup))
    }

    // ------------------------------------------------------------------
    // 目录键（catalog.rs / snapshot.rs）
    // ------------------------------------------------------------------

    @Test
    fun bareIdAndSnapshotKeyOf() {
        assertEquals("gpt-5.1", ModelPricing.bareId("openai/gpt-5.1"))
        assertEquals("gpt-5", ModelPricing.bareId("GPT-5"))
        assertEquals("claude", ModelPricing.bareId("claude"))
        assertEquals("", ModelPricing.bareId("vendor/"))
        assertEquals("gpt51free", ModelPricing.snapshotKeyOf("openai/GPT-5.1:free"))
        assertEquals("abcd", ModelPricing.snapshotKeyOf("a-b_c d"))
        assertEquals("", ModelPricing.snapshotKeyOf("--"))
    }

    @Test
    fun sameModelKeyCollapsesAndStripsSnapshotSuffix() {
        assertEquals("claude-sonnet-4-5", ModelPricing.sameModelKey("Claude_Sonnet_4_5"))
        assertEquals("gpt-5-1", ModelPricing.sameModelKey("GPT 5.1"))
        assertEquals("v4-1", ModelPricing.sameModelKey("v4p1"))
        assertEquals("model", ModelPricing.sameModelKey("model@20251201"))
        assertEquals("model", ModelPricing.sameModelKey("model-251231"))
        assertEquals("model-221231", ModelPricing.sameModelKey("model-221231"))
        assertEquals("gpt", ModelPricing.sameModelKey("-gpt-"))
        assertEquals("gpt-5-1", ModelPricing.sameModelKey("gpt-5.1"))
    }

    @Test
    fun candidateKeysOrderAndDedup() {
        val keys = ModelPricing.candidateKeys("openai/GPT-5.1:free")
        assertEquals("openai/gpt-5.1:free", keys.first())
        assertTrue(keys.contains("gpt-5.1:free"))
        assertTrue(keys.contains("gpt-5.1"))
        assertTrue(keys.contains("gpt-5-1"))
        assertTrue(keys.contains("gpt-5-1:free"))
        assertTrue(keys.contains("gpt51free"))
        assertEquals(keys.size, keys.distinct().size)

        val bracketed = ModelPricing.candidateKeys("claude-4.5[preview]")
        assertTrue(bracketed.contains("claude-4.5"))
        assertTrue(bracketed.contains("claude-4-5"))

        assertTrue(ModelPricing.candidateKeys("   ").isEmpty())
    }

    // ------------------------------------------------------------------
    // 价目解析优先级（calc.rs::resolve_tariff）
    // ------------------------------------------------------------------

    @Test
    fun resolveTariffCustomOverrideBeatsOfficialAndSkipsPriceRate() {
        val rule = ProviderPricingRule(priceRate = 2.0)
        val settings = ModelPricingSettings(
            modelPrices = mapOf("p/m" to ModelPrice(input = 1.0, output = 2.0)),
            providerPricing = mapOf("p" to rule),
        )
        val catalog = FakeCatalog(
            providerPrices = mapOf("p/m" to ModelPrice(input = 1.0, output = 2.0)),
            makerFor = { _, _, _ -> ModelPrice(input = 9.0, output = 9.0) },
        )
        val custom = tariff(settings, "p", "m", catalog)
        assertEquals("custom", custom.source)
        assertEquals(1.0, custom.price.input, 0.0)
        assertNull(custom.priceRate)
        assertEquals(rule, custom.providerRule)
    }

    @Test
    fun resolveTariffProviderListPriceBeatsMakerAndAppliesPriceRate() {
        val rule = ProviderPricingRule(priceRate = 2.0)
        val settings = ModelPricingSettings(providerPricing = mapOf("p" to rule, "other" to rule))
        val catalog = FakeCatalog(
            providerPrices = mapOf("p/m" to ModelPrice(input = 1.0, output = 2.0)),
            makerFor = { _, _, _ -> ModelPrice(input = 9.0, output = 9.0) },
        )
        val official = tariff(settings, "p", "m", catalog)
        assertEquals("official", official.source)
        assertEquals(2.0, official.price.input, 1e-12)
        assertEquals(4.0, official.price.output, 1e-12)
        assertEquals(2.0, official.priceRate!!, 0.0)

        // 无提供商专属价时回落制造方价（同样乘 priceRate），并携带峰谷提示
        val makerOnly = tariff(settings, "other", "m", catalog)
        assertEquals("official", makerOnly.source)
        assertEquals(18.0, makerOnly.price.input, 1e-12)
        assertEquals(2.0, makerOnly.priceRate!!, 0.0)
        assertEquals("other", catalog.lastMakerProvider)
        assertEquals("other", catalog.lastMakerHint)
    }

    @Test
    fun resolveTariffCustomKeysAreAsciiCaseInsensitive() {
        val settings = ModelPricingSettings(modelPrices = mapOf("Cursor/CLAUDE" to ModelPrice(input = 3.0)))
        assertEquals("custom", tariff(settings, "cursor", "claude").source)
    }

    @Test
    fun resolveCreditRateBareModelFallbackForPathedModelIds() {
        val settings = ModelPricingSettings(
            modelCreditRates = mapOf(
                "cursor/gpt" to 3.0,
                "Cursor/CLAUDE" to 2.0,
            ),
        ).normalized().getOrThrow()
        val bare = ModelPricing.resolveCreditRate(settings, "cursor", "cursor/gpt")
        assertNotNull(bare)
        assertEquals(3.0, bare!!.rate, 0.0)
        assertEquals("custom", bare.source)
        val insensitive = ModelPricing.resolveCreditRate(settings, "cursor", "claude")
        assertNotNull(insensitive)
        assertEquals(2.0, insensitive!!.rate, 0.0)
    }

    @Test
    fun resolveTariffReturnsNullWithoutAnySource() {
        assertNull(ModelPricing.resolveTariff(ModelPricingSettings(), "openai", "gpt-5"))
        assertNull(ModelPricing.resolveTariff(ModelPricingSettings(), "openai", "   "))
        val catalog = FakeCatalog(makerFor = { _, _, _ -> null })
        assertNull(ModelPricing.resolveTariff(ModelPricingSettings(), "openai", "gpt-5", catalog))
    }

    // ------------------------------------------------------------------
    // 单次请求费用（calc.rs::calc_request_cost_detail）
    // ------------------------------------------------------------------

    @Test
    fun calcRequestCostDetailReturnsNoTokensForAllZeroOrNegative() {
        val settings = ModelPricingSettings()
        assertEquals(
            RequestCostOutcome.NoTokens,
            ModelPricing.calcRequestCostDetail(settings, "p", "m", "", 0, 0, 0, 0, 0, 0),
        )
        assertEquals(
            RequestCostOutcome.NoTokens,
            ModelPricing.calcRequestCostDetail(settings, "p", "m", "", 0, -5, -5, -5, -5, -5),
        )
    }

    @Test
    fun calcRequestCostDetailReturnsNoTariffWhenUnpriced() {
        assertEquals(
            RequestCostOutcome.NoTariff,
            ModelPricing.calcRequestCostDetail(
                ModelPricingSettings(), "openai", "gpt-5", "", 0,
                1_000, 100, 0, 0, 0,
            ),
        )
    }

    @Test
    fun calcRequestCostDetailFallsBackToRequestModel() {
        val settings = ModelPricingSettings(modelPrices = mapOf("p/fallback-m" to ModelPrice(input = 1.0)))
        val detail = priced(
            ModelPricing.calcRequestCostDetail(
                settings, "p", "fallback-m", "unknown-x", 0,
                1_000_000, 0, 0, 0, 0,
            ),
        )
        assertEquals("custom", detail.source)
        assertUsd(1.0, detail.costUsd)
    }

    @Test
    fun calcRequestCostDetailComputesUncachedAndCacheCosts() {
        val settings = ModelPricingSettings(
            modelPrices = mapOf(
                "p/m" to ModelPrice(input = 1.0, cacheRead = 0.5, cacheWrite = 4.0, cacheWrite1h = 8.0),
            ),
        ).normalized().getOrThrow()
        // prompt 1.2M = 未命中 1M + 缓存读 0.2M
        val read = priced(
            ModelPricing.calcRequestCostDetail(
                settings, "p", "m", "", 0,
                1_200_000, 0, 200_000, 0, 0,
            ),
        )
        assertUsd(1.0 + 0.1, read.costUsd)
        // 缓存写入 1M，其中 1h 400k
        val write = priced(
            ModelPricing.calcRequestCostDetail(
                settings, "p", "m", "", 0,
                0, 0, 0, 1_000_000, 400_000,
            ),
        )
        assertUsd(5.6, write.costUsd)
        // 1h 超量夹到 cacheWrite
        val clamped = priced(
            ModelPricing.calcRequestCostDetail(
                settings, "p", "m", "", 0,
                0, 0, 0, 1_000_000, 2_000_000,
            ),
        )
        assertUsd(8.0, clamped.costUsd)
    }

    @Test
    fun calcRequestCostDetailAppliesServiceTierMultiplier() {
        val settings = ModelPricingSettings(modelPrices = mapOf("p/m" to ModelPrice(input = 1.0)))
        val args: (String?) -> RequestCostOutcome = { tier ->
            ModelPricing.calcRequestCostDetail(
                settings, "p", "m", "", 0,
                1_000_000, 0, 0, 0, 0,
                serviceTier = tier,
            )
        }
        assertUsd(1.0, priced(args(null)).costUsd)
        assertUsd(1.0, priced(args("standard")).costUsd)
        assertUsd(2.0, priced(args("FAST")).costUsd)
        assertUsd(6.0, priced(args("ultrafast")).costUsd)
    }

    @Test
    fun calcRequestCostDetailAppliesPeakForDeepseekProvider() {
        val settings = ModelPricingSettings(modelPrices = mapOf("deepseek/m" to ModelPrice(input = 1.0)))
            .normalized().getOrThrow()
        // 周一 02:30 UTC：非节假日高峰 ×2
        val peak = priced(
            ModelPricing.calcRequestCostDetail(
                settings, "deepseek", "m", "", ts("2026-01-05T02:30:00Z"),
                1_000_000, 0, 0, 0, 0, zone = utc,
            ),
        )
        assertUsd(2.0, peak.costUsd)
        // 2026-10-01 国庆：无高峰
        val holiday = priced(
            ModelPricing.calcRequestCostDetail(
                settings, "deepseek", "m", "", ts("2026-10-01T02:30:00Z"),
                1_000_000, 0, 0, 0, 0, zone = utc,
            ),
        )
        assertUsd(1.0, holiday.costUsd)
    }

    // ------------------------------------------------------------------
    // 推理速度档位（core/service_tier.rs）
    // ------------------------------------------------------------------

    @Test
    fun serviceTierMultiplierValues() {
        assertEquals(2.0, ModelPricing.serviceTierMultiplier("FAST"), 0.0)
        assertEquals(2.0, ModelPricing.serviceTierMultiplier(" Priority "), 0.0)
        assertEquals(6.0, ModelPricing.serviceTierMultiplier("ultrafast"), 0.0)
        assertEquals(6.0, ModelPricing.serviceTierMultiplier("ultra_fast"), 0.0)
        assertEquals(6.0, ModelPricing.serviceTierMultiplier("ULTRA-FAST"), 0.0)
        assertEquals(3.0, ModelPricing.serviceTierMultiplier("ultrafast", ultrafastPromo = true), 0.0)
        assertEquals(1.0, ModelPricing.serviceTierMultiplier("flex"), 0.0)
        assertEquals(1.0, ModelPricing.serviceTierMultiplier(""), 0.0)
        assertEquals(1.0, ModelPricing.serviceTierMultiplier("standard"), 0.0)
    }

    // ------------------------------------------------------------------
    // USD 取整与公开 pricing 元数据（mod.rs）
    // ------------------------------------------------------------------

    @Test
    fun roundUsdPriceRules() {
        assertEquals(0.0, ModelPricing.roundUsdPrice(-1.0), 0.0)
        assertEquals(0.0, ModelPricing.roundUsdPrice(0.0), 0.0)
        assertEquals(0.0, ModelPricing.roundUsdPrice(Double.NaN), 0.0)
        assertEquals(0.0, ModelPricing.roundUsdPrice(Double.POSITIVE_INFINITY), 0.0)
        assertEquals(1.5, ModelPricing.roundUsdPrice(1.5), 0.0)
        assertEquals(2.25, ModelPricing.roundUsdPrice(2.25), 0.0)
        assertEquals(0.123457, ModelPricing.roundUsdPrice(0.1234567), 1e-12)
    }

    @Test
    fun publicModelPricingConvertsAndOrdersKeys() {
        val settings = ModelPricingSettings(
            modelPrices = mapOf(
                "p/usd" to ModelPrice(
                    input = 1.5, output = 3.0, cacheRead = 0.25, cacheWrite = 0.5, cacheWrite1h = 1.0,
                ),
                "p/cny" to ModelPrice(input = 8.0, output = 16.0, cacheRead = 0.8, cacheWrite = 1.6, currency = "cny"),
            ),
        ).normalized().getOrThrow()
        val usd = ModelPricing.publicModelPricing(settings, "p", "usd", 0, 8.0, zone = utc)!!
        assertEquals(listOf("input", "output", "cache_read", "cache_write", "cache_write_1h"), usd.keys.toList())
        assertEquals(1.5, usd.getValue("input"), 0.0)
        assertEquals(3.0, usd.getValue("output"), 0.0)
        assertEquals(0.25, usd.getValue("cache_read"), 0.0)
        assertEquals(0.5, usd.getValue("cache_write"), 0.0)
        assertEquals(1.0, usd.getValue("cache_write_1h"), 0.0)

        val cny = ModelPricing.publicModelPricing(settings, "p", "cny", 0, 8.0, zone = utc)!!
        assertEquals(listOf("input", "output", "cache_read", "cache_write"), cny.keys.toList())
        assertEquals(1.0, cny.getValue("input"), 1e-12)
        assertEquals(2.0, cny.getValue("output"), 1e-12)
        assertEquals(0.1, cny.getValue("cache_read"), 1e-12)
        assertEquals(0.2, cny.getValue("cache_write"), 1e-12)

        // 汇率非法时不折算
        val rawCny = ModelPricing.publicModelPricing(settings, "p", "cny", 0, 0.0, zone = utc)!!
        assertEquals(8.0, rawCny.getValue("input"), 1e-12)

        assertNull(ModelPricing.publicModelPricing(ModelPricingSettings(), "p", "missing", 0, 8.0))
    }

    // ------------------------------------------------------------------
    // JSON 解析（types.rs::parse_json）
    // ------------------------------------------------------------------

    private fun parse(jsonText: String, idHint: String? = null): ModelPrice? =
        ModelPrice.parseJson(Json.parseToJsonElement(jsonText), idHint)

    @Test
    fun parseJsonAcceptsAliasesAndRejectsNonNumbers() {
        val p = parse("""{"input":1,"cache_read":2,"cacheWrite":3,"cache_write_1h":4}""")
        assertNotNull(p)
        assertEquals(1.0, p!!.input, 0.0)
        assertEquals(2.0, p.cacheRead, 0.0)
        assertEquals(3.0, p.cacheWrite, 0.0)
        assertEquals(4.0, p.cacheWrite1h, 0.0)
        // 字符串数字被忽略
        val stringNumber = parse("""{"input":"5","output":6}""")
        assertNotNull(stringNumber)
        assertEquals(0.0, stringNumber!!.input, 0.0)
        assertEquals(6.0, stringNumber.output, 0.0)
        // 非对象 / 全缺失 → null
        assertNull(parse("\"x\""))
        assertNull(parse("""{"cacheWrite1h":9}"""))
    }

    @Test
    fun parseJsonTiersAndContextOver200kFallback() {
        val p = parse(
            """
            {"input":3,"output":4,"cache_read":3,"cacheWrite":4,
             "context_over_200k":{"input":99},
             "tiers":[
               {"above":0,"input":9},
               {"tier":{"type":"image","size":100000}},
               {"tier":{"type":"context","size":100000},"input":5,"output":6},
               {"tier":{"type":"context","size":0},"input":7}
             ]}
            """.trimIndent(),
        )
        assertNotNull(p)
        assertEquals(1, p!!.tiers.size)
        assertEquals(PriceTier(above = 100_000, input = 5.0, output = 6.0, cacheRead = 3.0, cacheWrite = 4.0), p.tiers.single())

        // tiers 缺失时才回落 context_over_200k
        val fallback = parse("""{"input":2,"output":3,"context_over_200k":{"input":9,"output":10}}""")
        assertNotNull(fallback)
        assertEquals(listOf(PriceTier(above = 200_000, input = 9.0, output = 10.0)), fallback!!.tiers)
    }

    @Test
    fun parseJsonPeakCurrencyAndIdHint() {
        val p = parse("""{"input":1,"peak":" weekdays ","currency":"CNY"}""")
        assertNotNull(p)
        assertEquals("weekdays", p!!.peak)
        assertEquals("cny", p.currency)
        // idHint 触发 Claude 1h 价补全
        val hinted = parse("""{"input":5,"cacheWrite":25}""", "claude-sonnet-4-5")
        assertNotNull(hinted)
        assertEquals(10.0, hinted!!.cacheWrite1h, 0.0)
        val unhinted = parse("""{"input":5,"cacheWrite":25}""")
        assertEquals(0.0, unhinted!!.cacheWrite1h, 0.0)
    }
}
