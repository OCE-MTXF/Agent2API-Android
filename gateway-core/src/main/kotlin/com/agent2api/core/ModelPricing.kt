package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/**
 * 纯 Kotlin 移植自上游 v3.7.6 `desktop-tauri/src-tauri/server/src/server/core/model_pricing/`
 * 的确定性计价逻辑（types.rs / calc.rs / peak.rs / catalog.rs 的纯函数部分 / cn_prices.rs 的渠道判定 /
 * mod.rs 的 USD 取整），外加 `core/service_tier.rs` 的推理速度档位倍率。
 *
 * 约束与差异（详见 `android/.scratch/team/reports/sub-3f70-model-pricing.md`）：
 * - 本文件不做任何 DB、网络、系统时钟读取；`tsMs`、`fxRate`、`ZoneId` 由调用方显式传入。
 * - 官方价目表（models.dev 索引 / 内嵌快照 / cn_official_prices.json）不在本文件内联，
 *   通过 [PricingCatalog] 由调用方注入；自定义覆盖、同款参考、倍率、分时窗、校验与费用算术为 1:1 移植。
 * - 自定义提供商配置（presetKey/baseUrl）通过 `customProviderLookup` 注入，替代上游 `custom_providers::get`。
 * - Rust `f64::round` 为「四舍五入、半数远离零」，Kotlin `kotlin.math.round` 为银行家舍入；
 *   本文件用 [mpRoundHalfAwayFromZero] 保持与上游一致。
 * - 上游 `chrono::Local` 分时窗口在 Android 无「服务器本地时区」概念：默认 `ZoneId.systemDefault()`，
 *   测试/集成可显式传时区。
 */

// ---------------------------------------------------------------------------
// 数据结构（types.rs）
// ---------------------------------------------------------------------------

/** 阶梯计价档位（按单次请求总输入 token 数 `uncached + cacheRead + cacheWrite` 触发整次计价，严格大于 [above]）。 */
data class PriceTier(
    val above: Long,
    val input: Double = 0.0,
    val output: Double = 0.0,
    val cacheRead: Double = 0.0,
    val cacheWrite: Double = 0.0,
    val cacheWrite1h: Double = 0.0,
)

/** 命中的一档单价（每百万 token）。 */
data class FlatPrice(
    val input: Double,
    val output: Double,
    val cacheRead: Double,
    val cacheWrite: Double,
    val cacheWrite1h: Double,
) {
    /** 1 小时缓存写入价：显式为 0 时回落到 5 分钟缓存写入价。 */
    fun oneHour(): Double = if (cacheWrite1h > 0.0) cacheWrite1h else cacheWrite
}

/**
 * 模型单价（每百万 Token；空或 `"usd"` 表示美元，`"cny"` 表示人民币）。
 *
 * 对应上游 `types.rs::ModelPrice`。与 Rust 可变 `&mut self` 的差异：Kotlin 数据类不可变，
 * [applyOneHourFor] / [times] / [normalized] 返回新实例，不修改接收者。
 */
data class ModelPrice(
    val input: Double = 0.0,
    val output: Double = 0.0,
    val cacheRead: Double = 0.0,
    val cacheWrite: Double = 0.0,
    val cacheWrite1h: Double = 0.0,
    val tiers: List<PriceTier> = emptyList(),
    /** 峰谷定价标记：`"deepseek"` / `"weekdays"` / `"ollama"` / `""`。 */
    val peak: String = "",
    /** 单价币种：`"cny"` 人民币；空或 `"usd"` 美元。 */
    val currency: String = "",
) {
    /**
     * Claude 模型若声明了缓存写入单价但未显式给出 1 小时写入价，按 2 倍输入单价补全
     * （基础价与每个 `cacheWrite > 0` 且 `cacheWrite1h <= 0` 的阶梯）。
     */
    fun applyOneHourFor(modelId: String): ModelPrice {
        if (cacheWrite <= 0.0 ||
            cacheWrite1h > 0.0 ||
            !mpAsciiLowercase(modelId).contains("claude")
        ) {
            return this
        }
        return copy(
            cacheWrite1h = 2.0 * input,
            tiers = tiers.map { tier ->
                if (tier.cacheWrite1h <= 0.0 && tier.cacheWrite > 0.0) {
                    tier.copy(cacheWrite1h = 2.0 * tier.input)
                } else {
                    tier
                }
            },
        )
    }

    /** 全部单价字段乘以 [factor]：保留 `above` / `peak` / `currency`，逐项乘基础价与阶梯价。 */
    fun times(factor: Double): ModelPrice = ModelPrice(
        input = input * factor,
        output = output * factor,
        cacheRead = cacheRead * factor,
        cacheWrite = cacheWrite * factor,
        cacheWrite1h = cacheWrite1h * factor,
        tiers = tiers.map { tier ->
            PriceTier(
                above = tier.above,
                input = tier.input * factor,
                output = tier.output * factor,
                cacheRead = tier.cacheRead * factor,
                cacheWrite = tier.cacheWrite * factor,
                cacheWrite1h = tier.cacheWrite1h * factor,
            )
        },
        peak = peak,
        currency = currency,
    )

    /** 结算币种代码：`"cny"` 或 `"usd"`。 */
    fun currencyCode(): String = if (mpEqualsAsciiIgnoreCase(currency.trim(), "cny")) "cny" else "usd"

    /** 是否所有计价字段均为 0 且无阶梯价（全 0 常表示包月/未公布定价，不等同于官方免费价）。 */
    fun isZero(): Boolean =
        input == 0.0 &&
            output == 0.0 &&
            cacheRead == 0.0 &&
            cacheWrite == 0.0 &&
            cacheWrite1h == 0.0 &&
            tiers.isEmpty()

    /**
     * 按单次请求总输入 token 数选档：顺序遍历 [tiers]，凡 `totalInputTokens > tier.above`
     * 就用该档覆盖当前单价。上游不在此处排序，故列表顺序决定结果（[normalized] 会按 `above` 稳定排序）。
     */
    fun atPrompt(totalInputTokens: Long): FlatPrice {
        var flat = FlatPrice(input, output, cacheRead, cacheWrite, cacheWrite1h)
        for (tier in tiers) {
            if (totalInputTokens > tier.above) {
                flat = FlatPrice(
                    input = tier.input,
                    output = tier.output,
                    cacheRead = tier.cacheRead,
                    cacheWrite = tier.cacheWrite,
                    cacheWrite1h = tier.cacheWrite1h,
                )
            }
        }
        return flat
    }

    /**
     * 原币种费用（未做汇率换算）。负数 token 按 0；`cacheWrite1h` 夹在 `[0, cacheWrite]`，
     * 其余部分按 5 分钟缓存写入价；总输入 token = `uncachedInput + cacheRead + cacheWrite`（饱和加法）。
     */
    fun costSplit(
        uncachedInput: Long,
        output: Long,
        cacheRead: Long,
        cacheWrite: Long,
        cacheWrite1h: Long,
    ): Double {
        val uncached = uncachedInput.coerceAtLeast(0L)
        val outputTokens = output.coerceAtLeast(0L)
        val readTokens = cacheRead.coerceAtLeast(0L)
        val writeTokens = cacheWrite.coerceAtLeast(0L)
        val c1h = cacheWrite1h.coerceIn(0L, writeTokens)
        val c5m = writeTokens - c1h
        val flat = atPrompt(mpSaturatingAdd(mpSaturatingAdd(uncached, readTokens), writeTokens))
        return (uncached.toDouble() * flat.input +
            outputTokens.toDouble() * flat.output +
            readTokens.toDouble() * flat.cacheRead +
            c5m.toDouble() * flat.cacheWrite +
            c1h.toDouble() * flat.oneHour()) / 1_000_000.0
    }

    /**
     * 转 USD 的单次费用：CNY 单价且 [fxRate] 有限且 `> 0` 时除以汇率；否则原样返回原币种费用。
     * 对应上游 `cost_usd`（fx.rs 的汇率快照由调用方传入，离线回退值见 [ModelPricing.FX_FALLBACK]）。
     */
    fun costUsd(
        uncachedInput: Long,
        output: Long,
        cacheRead: Long,
        cacheWrite: Long,
        cacheWrite1h: Long,
        fxRate: Double,
    ): Double {
        val raw = costSplit(uncachedInput, output, cacheRead, cacheWrite, cacheWrite1h)
        return if (currencyCode() == "cny" && fxRate.isFinite() && fxRate > 0.0) raw / fxRate else raw
    }

    /**
     * 配置校验与规范化（对应上游 `ModelPrice::normalized`）。
     * 顺序：先逐个阶梯（阈值 > 0，再输入/输出/缓存读取/缓存写入/1h 缓存写入非负有限），
     * 再基础价五项；阶梯按 `above` 稳定排序；`peak` trim；`currency` 仅保留 `"cny"`（否则空串）。
     * 错误以 [IllegalArgumentException] 携带上游文案返回；`peak` 不校验取值。
     */
    fun normalized(): Result<ModelPrice> {
        val checkedTiers = ArrayList<PriceTier>(tiers.size)
        for (tier in tiers) {
            if (tier.above <= 0L) return mpFail("阶梯阈值 token 数必须大于 0")
            val tInput = mpCheckPriceNumber("阶梯输入", tier.input).getOrElse { return Result.failure(it) }
            val tOutput = mpCheckPriceNumber("阶梯输出", tier.output).getOrElse { return Result.failure(it) }
            val tRead = mpCheckPriceNumber("阶梯缓存读取", tier.cacheRead).getOrElse { return Result.failure(it) }
            val tWrite = mpCheckPriceNumber("阶梯缓存写入", tier.cacheWrite).getOrElse { return Result.failure(it) }
            val t1h = mpCheckPriceNumber("阶梯 1h 缓存写入", tier.cacheWrite1h).getOrElse { return Result.failure(it) }
            checkedTiers.add(PriceTier(tier.above, tInput, tOutput, tRead, tWrite, t1h))
        }
        checkedTiers.sortBy { it.above }
        val nInput = mpCheckPriceNumber("输入", input).getOrElse { return Result.failure(it) }
        val nOutput = mpCheckPriceNumber("输出", output).getOrElse { return Result.failure(it) }
        val nRead = mpCheckPriceNumber("缓存读取", cacheRead).getOrElse { return Result.failure(it) }
        val nWrite = mpCheckPriceNumber("缓存写入", cacheWrite).getOrElse { return Result.failure(it) }
        val n1h = mpCheckPriceNumber("1h 缓存写入", cacheWrite1h).getOrElse { return Result.failure(it) }
        return Result.success(
            ModelPrice(
                input = nInput,
                output = nOutput,
                cacheRead = nRead,
                cacheWrite = nWrite,
                cacheWrite1h = n1h,
                tiers = checkedTiers,
                peak = peak.trim(),
                currency = ModelPricing.normalizePriceCurrency(currency),
            ),
        )
    }

    companion object {
        /**
         * 解析单一模型价格 JSON（对应上游 `ModelPrice::parse_json`），接受 camelCase 与 snake_case 缓存别名、
         * models.dev 风格 `tiers[].tier.{type,size}`、`above` 以及 `context_over_200k` 旧格式。
         *
         * - 仅接受有限且 `>= 0` 的 JSON 数字（字符串/布尔/负数/非有限值忽略并尝试别名或回落默认值）。
         * - `input` / `output` / `cacheRead` / `cacheWrite` 四项全部缺失才返回 `null`（仅 `cacheWrite1h` 不算）。
         * - `tiers` 元素里 `tier.type` 非空且不是 `"context"` 时跳过；`above`/`tier.size` <= 0 跳过；
         *   `tiers` 为空时才回落到 `context_over_200k` 作为 `above = 200_000` 的阶梯。
         * - 阶梯字段缺失或非法时回落到基础价（`cacheWrite1h` 回落 0.0，不回落基础 1h 价）。
         * - [idHint] 非空时按 `apply_one_hour_for` 补全 Claude 1h 缓存写入价。
         */
        fun parseJson(value: JsonElement, idHint: String? = null): ModelPrice? {
            val obj = value as? JsonObject ?: return null
            fun num(keys: List<String>): Double? {
                for (key in keys) {
                    val v = mpJsonNumberOrNull(obj[key]) ?: continue
                    if (v.isFinite() && v >= 0.0) return v
                }
                return null
            }

            val input = num(listOf("input"))
            val output = num(listOf("output"))
            val cacheRead = num(listOf("cacheRead", "cache_read"))
            val cacheWrite = num(listOf("cacheWrite", "cache_write"))
            val cacheWrite1h = num(listOf("cacheWrite1h", "cache_write_1h"))
            if (input == null && output == null && cacheRead == null && cacheWrite == null) return null
            val baseInput = input ?: 0.0
            val baseOutput = output ?: 0.0
            val baseRead = cacheRead ?: 0.0
            val baseWrite = cacheWrite ?: 0.0

            val tiers = ArrayList<PriceTier>()
            val items = obj["tiers"] as? JsonArray
            if (items != null) {
                for (item in items) {
                    val tierObj = item as? JsonObject ?: continue
                    val meta = tierObj["tier"] as? JsonObject
                    val kind = meta?.get("type")?.let { mpJsonStringOrNull(it) }
                    if (kind != null && kind.isNotEmpty() && kind != "context") continue
                    val above = meta?.get("size")?.let { mpJsonLongOrNull(it) }
                        ?: tierObj["above"]?.let { mpJsonLongOrNull(it) }
                        ?: 0L
                    if (above <= 0L) continue
                    tiers.add(mpParseTierObject(tierObj, above, baseInput, baseOutput, baseRead, baseWrite))
                }
            }
            if (tiers.isEmpty()) {
                val over = obj["context_over_200k"] as? JsonObject
                if (over != null) {
                    tiers.add(mpParseTierObject(over, 200_000L, baseInput, baseOutput, baseRead, baseWrite))
                }
            }
            tiers.sortBy { it.above }

            var out = ModelPrice(
                input = baseInput,
                output = baseOutput,
                cacheRead = baseRead,
                cacheWrite = baseWrite,
                cacheWrite1h = cacheWrite1h ?: 0.0,
                tiers = tiers,
                peak = obj["peak"]?.let { mpJsonStringOrNull(it) }?.trim() ?: "",
                currency = ModelPricing.normalizePriceCurrency(
                    obj["currency"]?.let { mpJsonStringOrNull(it) } ?: "",
                ),
            )
            if (idHint != null) out = out.applyOneHourFor(idHint)
            return out
        }
    }
}

/** 提供商分时倍率时段（`days` 取值 0=周日…6=周六；空表示每天）。 */
data class RateWindow(
    val days: List<Int> = emptyList(),
    val start: String,
    val end: String,
    val rate: Double,
)

/** 提供商级计价规则（`priceRate` 仅作用于官方目录价，不作用于自定义覆盖价）。 */
data class ProviderPricingRule(
    val priceRate: Double? = null,
    val rateWindows: List<RateWindow> = emptyList(),
)

/** 完整计价设置（对应上游 `ModelPricingSettings`；键支持精确、提供商通配、模型通配三种写法）。 */
data class ModelPricingSettings(
    val currency: String = "usd",
    val modelPrices: Map<String, ModelPrice> = emptyMap(),
    val modelSameAs: Map<String, String> = emptyMap(),
    val providerPricing: Map<String, ProviderPricingRule> = emptyMap(),
    val modelCreditRates: Map<String, Double> = emptyMap(),
    val modelCostModes: Map<String, String> = emptyMap(),
) {
    /**
     * 校验与规范化（对应上游 `ModelPricingSettings::normalized`）。
     * 迭代顺序按原始键排序（对齐 Rust `BTreeMap`），因此多条非法配置时报出的第一条错误是确定的。
     */
    fun normalized(): Result<ModelPricingSettings> {
        val normCurrency = if (mpEqualsAsciiIgnoreCase(currency.trim(), "cny")) "cny" else "usd"

        val prices = LinkedHashMap<String, ModelPrice>()
        for ((key, price) in modelPrices.entries.sortedBy { it.key }) {
            val trimmed = key.trim()
            if (trimmed.isEmpty() || !trimmed.contains('/')) return mpFail("自定义单价键格式无效: $trimmed")
            val normalizedPrice = price.normalized().getOrElse { return Result.failure(it) }
            prices[trimmed] = normalizedPrice
        }

        val sameAs = LinkedHashMap<String, String>()
        for ((key, target) in modelSameAs.entries.sortedBy { it.key }) {
            val k = key.trim()
            val v = target.trim()
            if (k.isNotEmpty() && v.isNotEmpty()) sameAs[k] = v
        }

        val providerRules = LinkedHashMap<String, ProviderPricingRule>()
        for ((provider, rule) in providerPricing.entries.sortedBy { it.key }) {
            val pid = provider.trim()
            if (pid.isEmpty()) continue
            val normalizedRule = ModelPricing.normalizeProviderRule(rule).getOrElse { return Result.failure(it) }
            if (normalizedRule.priceRate != null || normalizedRule.rateWindows.isNotEmpty()) {
                providerRules[pid] = normalizedRule
            }
        }

        val creditRates = LinkedHashMap<String, Double>()
        for ((key, rate) in modelCreditRates.entries.sortedBy { it.key }) {
            val trimmed = key.trim()
            if (trimmed.isEmpty() || !trimmed.contains('/')) return mpFail("自定义积分倍率键格式无效: $trimmed")
            val normalizedRate = ModelPricing.validateRateValue(rate, true).getOrElse { return Result.failure(it) }
            creditRates[trimmed] = normalizedRate
        }

        val costModes = LinkedHashMap<String, String>()
        for ((key, mode) in modelCostModes.entries.sortedBy { it.key }) {
            val trimmed = key.trim()
            if (trimmed.isEmpty() || !trimmed.contains('/')) return mpFail("成本模式键格式无效: $trimmed")
            val normalizedMode = ModelPricing.normalizeCostMode(mode).getOrElse { return Result.failure(it) }
            if (normalizedMode != null) costModes[trimmed] = normalizedMode
        }

        return Result.success(
            ModelPricingSettings(
                currency = normCurrency,
                modelPrices = prices,
                modelSameAs = sameAs,
                providerPricing = providerRules,
                modelCreditRates = creditRates,
                modelCostModes = costModes,
            ),
        )
    }
}

/** 自定义提供商的最小投影（上游 `custom_providers::get(id)` 里被计价逻辑读取的两个字段）。 */
data class CustomProviderInfo(
    val presetKey: String = "",
    val baseUrl: String = "",
)

/**
 * 官方目录价查询注入点（替代上游 `catalog::ensure_loaded` / `cn_prices::lookup` / `snapshot::lookup`）。
 * 默认实现全部返回 `null`，即「仅自定义覆盖 / sameAs 可解析」；真实集成时由调用方用本地目录/缓存实现。
 */
interface PricingCatalog {
    /** 提供商专属官方列表价（对应上游 `catalog::provider_list_price`）。 */
    fun providerListPrice(providerId: String, modelId: String): ModelPrice? = null

    /** 模型制造方官方基准价（对应上游 `catalog::maker_list_price_for_provider`；`peakProviderHint` 为 null 时不叠加渠道峰谷标记）。 */
    fun makerListPriceForProvider(
        providerId: String?,
        modelId: String,
        peakProviderHint: String?,
    ): ModelPrice? = null

    companion object {
        /** 无官方目录（空目录）时的共享实例。 */
        val NONE: PricingCatalog = object : PricingCatalog {}
    }
}

/** 已解析的生效价目（对应上游 `calc.rs::ResolvedTariff`）。 */
data class ResolvedTariff(
    val price: ModelPrice,
    /** 来源标签：`"custom"` / `"provider_wildcard"` / `"model_wildcard"` / `"official"` / `"same_as"`。 */
    val source: String,
    val sameAs: String?,
    val priceRate: Double?,
    val providerRule: ProviderPricingRule,
) {
    /**
     * `tsMs` 时刻实际生效单价：先在峰谷标记命中时乘 [ModelPricing.PEAK_FACTOR] 并清空 `peak`，
     * 再在提供商分时窗口命中且倍率非 1 时乘窗口倍率。返回新实例，不修改 [price]。
     */
    fun effectiveAt(tsMs: Long, zone: ZoneId = ZoneId.systemDefault()): ModelPrice {
        var out = price
        if (out.peak.isNotEmpty() && ModelPricing.isPeakAt(out.peak, tsMs)) {
            out = out.times(ModelPricing.PEAK_FACTOR)
        }
        out = out.copy(peak = "")
        val rate = ModelPricing.rateWindowAt(providerRule.rateWindows, tsMs, zone)
        if (rate != null && rate > 0.0 && abs(rate - 1.0) > MP_F64_EPSILON) {
            out = out.times(rate)
        }
        return out
    }
}

/** 自定义积分倍率解析结果（对应上游 `calc.rs::ResolvedCreditRate`）。 */
data class ResolvedCreditRate(
    val rate: Double,
    /** 来源标签：`"custom"` / `"provider_wildcard"` / `"model_wildcard"`。 */
    val source: String,
)

/** 单次请求计价结果（对应上游 `calc.rs::RequestCostDetail`）。 */
data class RequestCostDetail(
    val costUsd: Double,
    val source: String,
    val sameAs: String?,
)

/**
 * 对应上游 `calc_request_cost_detail` 的三态返回值 `Option<Option<RequestCostDetail>>`：
 * - [NoTokens]：钳制后 prompt/completion/cacheRead/cacheWrite 全 0（上游 `None`，不记账）。
 * - [NoTariff]：有 token 但解析不到任何价目（上游 `Some(None)`）。
 * - [Priced]：成功计价（上游 `Some(Some(detail))`）。
 */
sealed interface RequestCostOutcome {
    data object NoTokens : RequestCostOutcome
    data object NoTariff : RequestCostOutcome
    data class Priced(val detail: RequestCostDetail) : RequestCostOutcome
}

// ---------------------------------------------------------------------------
// 纯函数层
// ---------------------------------------------------------------------------

object ModelPricing {

    const val KEY_MODEL_PRICING: String = "modelPricing"
    const val RATE_WINDOWS_MAX: Int = 8
    const val PEAK_FACTOR: Double = 2.0
    const val FX_FALLBACK: Double = 7.2
    const val FX_TTL_MS: Long = 12L * 3600L * 1000L
    const val CUSTOM_PROVIDER_ID_PREFIX: String = "custom-"

    /** 2026 年国务院法定节假日日期表（北京时间 `MM-DD`），用于 DeepSeek 工作日峰谷排除（peak.rs）。 */
    private val CN_HOLIDAYS_2026: Set<String> = setOf(
        "01-01", "01-02", "01-03",
        "02-15", "02-16", "02-17", "02-18", "02-19", "02-20", "02-21", "02-22", "02-23",
        "04-04", "04-05", "04-06",
        "05-01", "05-02", "05-03", "05-04", "05-05",
        "06-19", "06-20", "06-21",
        "09-25", "09-26", "09-27",
        "10-01", "10-02", "10-03", "10-04", "10-05", "10-06", "10-07",
    )

    /** 默认以人民币结算的国内渠道（cn_prices.rs）。 */
    private val DOMESTIC_CN_PROVIDERS: Set<String> = setOf(
        "workbuddy", "qoder", "qwenwork", "qwenwork-enterprise", "autoclaw", "zcode", "accio-cn",
        "monkeycode", "modelscope", "tabbit", "minimax-code", "codebuddy", "raccoon", "catpaw",
        "codearts", "trae", "loomy", "kuku", "officeace", "orcaterm", "chatglm", "atomcode",
        "lobsterai", "doubaowork", "wps-lingxi", "mimo-app", "intern-inkstone", "codar", "joycode",
        "kimi-work", "iflow", "iflow-cli", "dumate", "deepseek-web", "zhipuai", "moonshotai-cn",
        "minimax-cn", "alibaba-cn", "volcengine", "baidu", "baidu-qianfan", "stepfun-cn",
        "tencent-tokenhub-cn", "Deepseek-cn", "huawei-maas", "iflytek", "sensenova",
    )

    /** 国内渠道自定义提供商 presetKey 集合（cn_prices.rs）。 */
    private val DOMESTIC_CN_PRESETS: Set<String> = setOf(
        "beichen", "glm-cn", "minimax-cn", "volcengine-ark", "alicode", "xiaomi-tokenplan",
        "moonshot-cn", "stepfun-cn", "tencent-tokenhub-cn", "Deepseek-cn", "sensenova",
    )

    /** 国内渠道自定义提供商 baseUrl 命中片段（cn_prices.rs）。 */
    private val DOMESTIC_CN_DOMAINS: List<String> = listOf(
        ".Deepseek.cn", ".minimaxi.com", ".moonshot.cn", ".volces.com", "dashscope.aliyuncs.com",
        "token-plan-cn.xiaomimimo.com", ".lkeap.cloud.tencent.com", "tokenhub.tencentmaas.com",
        ".sensenova.cn", "api.stepfun.com", ".DeepSeek.cn", "qianfan.baidubce.com",
        "spark-api-open.xf-yun.com", "maas-api.cn-",
    )

    // ----- 配置校验（types.rs） -----

    /** 货币归一：trim 后 ASCII 忽略大小写等于 `cny` 保留 `"cny"`，其余返回空串。 */
    fun normalizePriceCurrency(value: String): String =
        if (mpEqualsAsciiIgnoreCase(value.trim(), "cny")) "cny" else ""

    /** 成本展示模式：`""`/`"auto"` → 成功 null；`"price"`/`"credit"` → 对应值；其余失败并携带上游文案。 */
    fun normalizeCostMode(raw: String): Result<String?> {
        val key = mpAsciiLowercase(raw.trim())
        return when (key) {
            "", "auto" -> Result.success<String?>(null)
            "price" -> Result.success<String?>("price")
            "credit" -> Result.success<String?>("credit")
            else -> mpFail("无效的成本模式: $key")
        }
    }

    /**
     * 解析 `HH:MM` 为当日分钟数（0..1440）。规则与上游一致：按第一个 `:` 分割；
     * 小时非空且最多 2 位、分钟恰 2 位；两者全为 ASCII 数字；小时 ≤ 24、分钟 ≤ 59、总分钟 ≤ 1440。
     * 故 `"24:00"` = 1440 合法，`"0:30"` 合法，`"24:01"`/`"9:5"`/`"09:05:00"` 非法。
     */
    fun parseClockMinutes(raw: String): Int? {
        val trimmed = raw.trim()
        val colon = trimmed.indexOf(':')
        if (colon < 0) return null
        val h = trimmed.substring(0, colon)
        val m = trimmed.substring(colon + 1)
        if (h.isEmpty() || h.length > 2 || m.length != 2) return null
        if (h.any { it !in '0'..'9' } || m.any { it !in '0'..'9' }) return null
        val hh = h.toIntOrNull() ?: return null
        val mm = m.toIntOrNull() ?: return null
        if (hh > 24 || mm > 59) return null
        val total = hh * 60 + mm
        if (total > 1440) return null
        return total
    }

    /**
     * 倍率校验：必须有限、在范围内（`allowZero=false` 时 `(0,1000]`；`true` 时 `[0,1000]`），
     * 且 `rate * 1000` 与最近整数之差 ≤ 1e-6（最多三位小数）；返回四舍五入到三位小数的值。
     */
    fun validateRateValue(rate: Double, allowZero: Boolean): Result<Double> {
        if (!rate.isFinite() ||
            (!allowZero && rate <= 0.0) ||
            (allowZero && rate < 0.0) ||
            rate > 1000.0
        ) {
            return mpFail("倍率必须在 0 到 1000 之间")
        }
        val scaled = rate * 1000.0
        if (abs(scaled - mpRoundHalfAwayFromZero(scaled)) > 1e-6) {
            return mpFail("倍率最多支持三位小数")
        }
        return Result.success(mpRoundHalfAwayFromZero(scaled) / 1000.0)
    }

    /** `HH:MM` 规范化：返回 `"HH:MM"`（两位补零）与分钟数；非法返回 null。 */
    fun normalizeClockStr(raw: String): Pair<String, Int>? {
        val minutes = parseClockMinutes(raw) ?: return null
        val hh = minutes / 60
        val mm = minutes % 60
        val formatted = hh.toString().padStart(2, '0') + ":" + mm.toString().padStart(2, '0')
        return formatted to minutes
    }

    /** 校验并规范化单个提供商的计价规则（开始时间不能 24:00、起止不能相同、星期 0..6 排序去重、倍率三位小数）。 */
    fun normalizeProviderRule(rule: ProviderPricingRule): Result<ProviderPricingRule> {
        val priceRate = if (rule.priceRate != null) {
            validateRateValue(rule.priceRate, false).getOrElse { return Result.failure(it) }
        } else {
            null
        }
        if (rule.rateWindows.size > RATE_WINDOWS_MAX) {
            return mpFail("单个提供商最多配置 $RATE_WINDOWS_MAX 个分时倍率时段")
        }
        val windows = ArrayList<RateWindow>(rule.rateWindows.size)
        for ((idx, window) in rule.rateWindows.withIndex()) {
            val number = idx + 1
            val start = normalizeClockStr(window.start)
                ?: return mpFail("第 $number 个时段的开始时间格式应为 HH:MM")
            val end = normalizeClockStr(window.end)
                ?: return mpFail("第 $number 个时段的结束时间格式应为 HH:MM（可填 24:00）")
            if (start.second >= 1440) return mpFail("第 $number 个时段的开始时间不能是 24:00")
            if (start.second == end.second) return mpFail("第 $number 个时段的开始和结束时间不能相同")
            val days = window.days.sorted().distinct()
            // Rust 的 days 为 Vec<u8>，负数不可表示；此处同时拒绝负数以保持可选域一致。
            if (days.any { it !in 0..6 }) {
                return mpFail("第 $number 个时段的星期取值范围应为 0（周日）到 6（周六）")
            }
            val rate = validateRateValue(window.rate, false).getOrElse { return Result.failure(it) }
            windows.add(RateWindow(days = days, start = start.first, end = end.first, rate = rate))
        }
        return Result.success(ProviderPricingRule(priceRate = priceRate, rateWindows = windows))
    }

    // ----- 峰谷与分时窗口（peak.rs） -----

    /**
     * 提供商是否受官网峰谷倍增影响（peak.rs::peak_kind_for）。自定义提供商仅在 `custom-` 前缀且
     * [customProviderLookup] 返回配置时判定：presetKey 为 `deepseek`（ASCII 忽略大小写）或 baseUrl 含 `api.deepseek.com`。
     */
    fun peakKindFor(
        providerId: String,
        customProviderLookup: (String) -> CustomProviderInfo? = { null },
    ): String {
        val trimmed = providerId.trim()
        when (mpAsciiLowercase(trimmed)) {
            "deepseek" -> return "deepseek"
            "ollama", "ollama-cloud" -> return "ollama"
        }
        if (trimmed.startsWith(CUSTOM_PROVIDER_ID_PREFIX)) {
            val custom = customProviderLookup(trimmed) ?: return ""
            if (mpEqualsAsciiIgnoreCase(custom.presetKey.trim(), "deepseek")) return "deepseek"
            val baseUrl = mpAsciiLowercase(custom.baseUrl.trim())
            if (baseUrl.contains("api.deepseek.com")) return "deepseek"
        }
        return ""
    }

    /**
     * 指定峰谷档在 UTC 毫秒 [tsMs] 是否处于高峰期（peak.rs::is_peak_at）：
     * `tsMs <= 0`、空档、UTC 周六/周日均 false；小时按 UTC 取：
     * `ollama` 12..17；`weekdays` 01..03 与 06..09；`deepseek` 同 weekdays 且北京时间日期不在 2026 法定节假日表内。
     */
    fun isPeakAt(peak: String, tsMs: Long): Boolean {
        if (peak.isEmpty() || tsMs <= 0L) return false
        val utc = Instant.ofEpochMilli(tsMs).atOffset(ZoneOffset.UTC)
        if (utc.dayOfWeek == DayOfWeek.SATURDAY || utc.dayOfWeek == DayOfWeek.SUNDAY) return false
        val hour = utc.hour
        return when (peak) {
            "ollama" -> hour in 12..17
            "weekdays" -> hour in 1..3 || hour in 6..9
            "deepseek" -> (hour in 1..3 || hour in 6..9) && !isCnHoliday2026(tsMs)
            else -> false
        }
    }

    private fun isCnHoliday2026(utcMs: Long): Boolean {
        val cn = Instant.ofEpochMilli(utcMs).atOffset(ZoneOffset.ofHours(8))
        if (cn.year != 2026) return false
        val md = cn.monthValue.toString().padStart(2, '0') + "-" + cn.dayOfMonth.toString().padStart(2, '0')
        return md in CN_HOLIDAYS_2026
    }

    /**
     * 提供商分时倍率窗口（peak.rs::rate_window_at）：按 [zone] 本地时间（默认系统时区，对齐 chrono `Local`），
     * 顺序遍历，第一条命中且 `rate > 0` 的窗口胜出；未命中返回 null。
     * 跨午夜窗口（如 22:00–02:00）以开始时刻所属星期为准（凌晨段 `effectiveDay = (day + 6) % 7`），
     * 因此可要求 `days` 填开始日。`days` 为空表示每天。
     */
    fun rateWindowAt(
        windows: List<RateWindow>,
        tsMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Double? {
        if (windows.isEmpty() || tsMs <= 0L) return null
        val local = Instant.ofEpochMilli(tsMs).atZone(zone)
        val minuteOfDay = local.hour * 60 + local.minute
        val day = local.dayOfWeek.value % 7 // Monday=1..Sunday=7 -> Sunday=0
        for (window in windows) {
            val start = parseClockMinutes(window.start) ?: continue
            val end = parseClockMinutes(window.end) ?: continue
            if (start == end) continue
            val inside: Boolean
            val effectiveDay: Int
            if (start < end) {
                inside = minuteOfDay >= start && minuteOfDay < end
                effectiveDay = day
            } else {
                inside = minuteOfDay >= start || minuteOfDay < end
                effectiveDay = if (minuteOfDay < end) (day + 6) % 7 else day
            }
            if (!inside) continue
            if (window.days.isNotEmpty() && effectiveDay !in window.days) continue
            if (window.rate > 0.0) return window.rate
        }
        return null
    }

    // ----- 官方/国内渠道判定与目录键（catalog.rs / cn_prices.rs / snapshot.rs） -----

    /**
     * 是否默认以人民币结算的国内渠道（cn_prices.rs::is_domestic_cn_provider）：
     * 静态名单精确匹配（ASCII 忽略大小写），或自定义提供商 presetKey 命中名单，或 baseUrl 含国内域名片段。
     */
    fun isDomesticCnProvider(
        providerId: String,
        customProviderLookup: (String) -> CustomProviderInfo? = { null },
    ): Boolean {
        val pid = mpAsciiLowercase(providerId.trim())
        if (pid.isEmpty()) return false
        if (pid in DOMESTIC_CN_PROVIDERS) return true
        val custom = customProviderLookup(providerId.trim()) ?: return false
        val preset = mpAsciiLowercase(custom.presetKey.trim())
        if (preset in DOMESTIC_CN_PRESETS) return true
        val baseUrl = mpAsciiLowercase(custom.baseUrl.trim())
        if (baseUrl.isEmpty()) return false
        return DOMESTIC_CN_DOMAINS.any { baseUrl.contains(it) }
    }

    /** 提取裸 ID：trim → 取最后一个 `/` 之后的部分 → ASCII 小写（catalog.rs::bare_id）。 */
    fun bareId(id: String): String = mpAsciiLowercase(id.trim().substringAfterLast('/'))

    /**
     * 跨厂商一致的模型名键（catalog.rs::same_model_key，对齐 magpie `SameModel`）：
     * 裸 ID 小写；空白/下划线/连字符压成单 `-` 并去掉首尾 `-`；夹在数字之间的 `.` 或 `p` 变 `-`
     * （`4.6`→`4-6`，`v4p1`→`v4-1`）；若最后一个 `-`/`@` 之后是日期快照后缀（8 位 `20` 开头数字，
     * 或 6 位 `yyMMdd` 且 yy 23..39、mm 1..12、dd 1..31）则截掉该后缀。
     */
    fun sameModelKey(id: String): String {
        var k = bareId(id)
        val collapsed = StringBuilder()
        var lastDash = false
        for (ch in k) {
            if (ch == '-' || ch == '_' || ch.isWhitespace()) {
                if (collapsed.isNotEmpty() && !lastDash) {
                    collapsed.append('-')
                    lastDash = true
                }
            } else {
                collapsed.append(ch)
                lastDash = false
            }
        }
        k = collapsed.toString().trim('-')
        if (k.length >= 3) {
            val chars = k.toCharArray()
            for (i in 1 until chars.size - 1) {
                if ((chars[i] == '.' || chars[i] == 'p') &&
                    chars[i - 1] in '0'..'9' &&
                    chars[i + 1] in '0'..'9'
                ) {
                    chars[i] = '-'
                }
            }
            k = String(chars)
        }
        val pos = maxOf(k.lastIndexOf('-'), k.lastIndexOf('@'))
        if (pos >= 0 && isSnapshotDate(k.substring(pos + 1))) {
            k = k.substring(0, pos)
        }
        return k
    }

    /** 对齐 snapshot.rs::key_of：取最后一个 `/` 之后的部分，仅保留 ASCII 字母数字并转小写。 */
    fun snapshotKeyOf(id: String): String {
        val tail = id.substringAfterLast('/')
        val kept = StringBuilder(tail.length)
        for (ch in tail) {
            if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9') kept.append(ch)
        }
        return mpAsciiLowercase(kept.toString())
    }

    /**
     * 官方目录候选键（catalog.rs::candidate_keys）：按上游顺序生成去重后的候选列表：
     * 原始小写 → 裸 ID → 去 `[..]` 修饰 → 去 `(` 后缀 → 去 `:` 后缀 → 去 `(` 后再去 `:`；
     * 再对 [bare, unbracketed, noColon, clean] 各追加「点换连字符」「sameModelKey」「snapshotKeyOf」。
     */
    fun candidateKeys(model: String): List<String> {
        val raw = mpAsciiLowercase(model.trim())
        if (raw.isEmpty()) return emptyList()
        val candidates = ArrayList<String>()
        fun push(item: String) {
            if (item.isNotEmpty() && !candidates.contains(item)) candidates.add(item)
        }
        push(raw)
        val bare = bareId(raw)
        push(bare)
        val unbracketed = stripBrackets(bare)
        push(unbracketed)
        val noParen = cutSuffixChar(unbracketed, '(')
        push(noParen)
        val noColon = cutSuffixChar(unbracketed, ':')
        push(noColon)
        val clean = cutSuffixChar(noParen, ':')
        push(clean)
        for (base in listOf(bare, unbracketed, noColon, clean)) {
            push(base.replace('.', '-'))
            push(sameModelKey(base))
            push(snapshotKeyOf(base))
        }
        return candidates
    }

    // ----- 3 级自定义倍率 / 成本模式（calc.rs） -----

    /** 按 3 级优先级解析用户自定义积分倍率：精确 `provider/model` > 提供商通配 > 模型通配（含裸模型名回退，大小写不敏感）。 */
    fun resolveCreditRate(
        settings: ModelPricingSettings,
        providerId: String,
        modelId: String,
    ): ResolvedCreditRate? {
        val pid = providerId.trim()
        val mid = modelId.trim()
        if (mid.isEmpty() || settings.modelCreditRates.isEmpty()) return null
        for ((key, source) in scopeKeysFor(pid, mid)) {
            val rate = mpFindMapEntry(settings.modelCreditRates, key) ?: continue
            return ResolvedCreditRate(rate, source)
        }
        return null
    }

    /** 按与积分倍率相同的 3 级优先级解析成本展示模式：`"price"` / `"credit"` / `"auto"`（默认）。 */
    fun resolveCostMode(
        settings: ModelPricingSettings,
        providerId: String,
        modelId: String,
    ): String {
        val pid = providerId.trim()
        val mid = modelId.trim()
        if (mid.isEmpty() || settings.modelCostModes.isEmpty()) return "auto"
        for ((key, _) in scopeKeysFor(pid, mid)) {
            val mode = mpFindMapEntry(settings.modelCostModes, key) ?: continue
            if (mpEqualsAsciiIgnoreCase(mode, "price")) return "price"
            if (mpEqualsAsciiIgnoreCase(mode, "credit")) return "credit"
        }
        return "auto"
    }

    // ----- 6 级价目解析（calc.rs::resolve_tariff） -----

    /**
     * 解析某提供商下某模型的基础价目，优先级与上游一致：
     * 1. `<provider>/<model>`（自定义精确覆盖，不乘 `priceRate`，受峰谷/分时窗口缩放）
     * 2. 提供商通配（该提供商全模型覆盖，同上）
     * 3. 模型通配（跨提供商模型覆盖，同上）
     * 4. 提供商专属官方目录价 × `priceRate`
     * 5. 模型制造方官方基准价 × `priceRate`
     * 6. 用户配置的「同款模型计价参考 sameAs」对应官方基准价 × `priceRate`
     *
     * 每一步的缓存别名（裸模型名）按上游 `scope_keys_for` 规则追加；映射键查找先精确再 ASCII 忽略大小写。
     * 自定义覆盖会按 `applyOneHourFor(mid)` 补全 Claude 1h 价，并在提供商命中峰谷档时覆盖 `peak`。
     * `sameAs` 目标用 `makerListPriceForProvider(pid, target, peakProviderHint = null)` 查询（不叠加渠道峰谷标记）。
     * 官方目录查询全部经 [catalog] 注入；空目录下仅自定义覆盖 / sameAs 可用。
     */
    fun resolveTariff(
        settings: ModelPricingSettings,
        providerId: String,
        modelId: String,
        catalog: PricingCatalog = PricingCatalog.NONE,
        customProviderLookup: (String) -> CustomProviderInfo? = { null },
    ): ResolvedTariff? {
        val pid = providerId.trim()
        val mid = modelId.trim()
        if (mid.isEmpty()) return null
        val rule = providerRuleFor(settings, pid)
        val peakHint: String? = if (pid.isNotEmpty()) pid else null

        for ((key, source) in scopeKeysFor(pid, mid)) {
            val custom = mpFindMapEntry(settings.modelPrices, key) ?: continue
            var price = custom.applyOneHourFor(mid)
            if (peakHint != null) {
                val peak = peakKindFor(peakHint, customProviderLookup)
                if (peak.isNotEmpty()) price = price.copy(peak = peak)
            }
            return ResolvedTariff(
                price = price,
                source = source,
                sameAs = null,
                priceRate = null,
                providerRule = rule,
            )
        }

        val rate = rule.priceRate?.takeIf { it > 0.0 }
        if (pid.isNotEmpty()) {
            val official = catalog.providerListPrice(pid, mid)
            if (official != null) {
                val price = if (rate != null) official.times(rate) else official
                return ResolvedTariff(
                    price = price,
                    source = "official",
                    sameAs = null,
                    priceRate = rate,
                    providerRule = rule,
                )
            }
        }

        val pidOpt: String? = if (pid.isNotEmpty()) pid else null
        val maker = catalog.makerListPriceForProvider(pidOpt, mid, peakHint)
        if (maker != null) {
            val price = if (rate != null) maker.times(rate) else maker
            return ResolvedTariff(
                price = price,
                source = "official",
                sameAs = null,
                priceRate = rate,
                providerRule = rule,
            )
        }

        val midLower = mpAsciiLowercase(mid)
        val bareMid = bareId(mid)
        val sameKeys = ArrayList<String>()
        if (pid.isNotEmpty()) {
            sameKeys.add("$pid/$mid")
            if (bareMid != midLower) sameKeys.add("$pid/$bareMid")
        }
        sameKeys.add("*/$mid")
        if (bareMid != midLower) sameKeys.add("*/$bareMid")
        for (key in sameKeys) {
            val target = mpFindMapEntry(settings.modelSameAs, key) ?: continue
            val basePrice = catalog.makerListPriceForProvider(pidOpt, target, null) ?: continue
            val price = if (rate != null) basePrice.times(rate) else basePrice
            return ResolvedTariff(
                price = price,
                source = "same_as",
                sameAs = target,
                priceRate = rate,
                providerRule = rule,
            )
        }
        return null
    }

    // ----- 推理速度档位（core/service_tier.rs） -----

    /**
     * 推理速度档位倍率：`fast`/`priority`（ASCII 忽略大小写、trim）→ 2.0；
     * `ultrafast`/`ultra_fast`/`ultra-fast` → 6.0（[ultrafastPromo] 促销期 3.0）；其余（standard/default/flex/未知）→ 1.0。
     */
    fun serviceTierMultiplier(tier: String, ultrafastPromo: Boolean = false): Double =
        when (mpAsciiLowercase(tier.trim())) {
            "fast", "priority" -> 2.0
            "ultrafast", "ultra_fast", "ultra-fast" -> if (ultrafastPromo) 3.0 else 6.0
            else -> 1.0
        }

    // ----- 单次请求费用（calc.rs::calc_request_cost_detail[_with_tier]） -----

    /**
     * 估算单条请求的 USD 费用与计价来源（对应 `calc_request_cost_detail_with_tier`，`ultrafastPromo=false`）。
     *
     * @param settings 计价设置（通常为 `normalized()` 结果）
     * @param provider 路由提供商 id
     * @param model 请求模型名（上游模型缺失或未定价时的回退）
     * @param upstreamModel 上游实际模型名（优先用于查价）
     * @param tsMs 请求时间戳（UTC 毫秒），用于峰谷与分时窗口
     * @param promptTokens prompt_tokens（含缓存命中的总输入）
     * @param completionTokens 输出 token
     * @param cacheReadTokens 缓存读取 token
     * @param cacheCreationTokens 缓存写入 token（5m + 1h 总量）
     * @param cacheCreation1hTokens 其中 1h 缓存写入量（夹在 `[0, cacheCreationTokens]`）
     * @param serviceTier 推理速度档位（可空；Fast 2× / Ultrafast 6×）
     * @param fxRate USD→CNY 汇率；纯函数不取实时值，默认 [FX_FALLBACK]（离线回退 7.2）
     * @param catalog 官方目录查询注入
     * @param customProviderLookup 自定义提供商配置查询注入
     * @param zone 分时窗口时区（默认系统时区）
     */
    fun calcRequestCostDetail(
        settings: ModelPricingSettings,
        provider: String,
        model: String,
        upstreamModel: String,
        tsMs: Long,
        promptTokens: Long,
        completionTokens: Long,
        cacheReadTokens: Long,
        cacheCreationTokens: Long,
        cacheCreation1hTokens: Long,
        serviceTier: String? = null,
        fxRate: Double = FX_FALLBACK,
        catalog: PricingCatalog = PricingCatalog.NONE,
        customProviderLookup: (String) -> CustomProviderInfo? = { null },
        zone: ZoneId = ZoneId.systemDefault(),
    ): RequestCostOutcome {
        val prompt = promptTokens.coerceAtLeast(0L)
        val completion = completionTokens.coerceAtLeast(0L)
        val cacheRead = cacheReadTokens.coerceAtLeast(0L)
        val cacheWrite = cacheCreationTokens.coerceAtLeast(0L)
        val cacheWrite1h = cacheCreation1hTokens.coerceIn(0L, cacheWrite)
        if (prompt == 0L && completion == 0L && cacheRead == 0L && cacheWrite == 0L) {
            return RequestCostOutcome.NoTokens
        }

        val primaryModel = upstreamModel.trim()
        val fallbackModel = model.trim()
        val effectiveModel = if (primaryModel.isNotEmpty()) primaryModel else fallbackModel
        var tariff = resolveTariff(settings, provider, effectiveModel, catalog, customProviderLookup)
        if (tariff == null && primaryModel.isNotEmpty() && fallbackModel.isNotEmpty() && primaryModel != fallbackModel) {
            tariff = resolveTariff(settings, provider, fallbackModel, catalog, customProviderLookup)
        }
        if (tariff == null) return RequestCostOutcome.NoTariff

        var price = tariff.effectiveAt(tsMs, zone)
        if (serviceTier != null) {
            val factor = serviceTierMultiplier(serviceTier, false)
            if (abs(factor - 1.0) > MP_F64_EPSILON) price = price.times(factor)
        }

        val cachedSum = mpSaturatingAdd(cacheRead, cacheWrite)
        val uncachedInput = if (prompt >= cachedSum) prompt - cachedSum else prompt
        val usd = price.costUsd(uncachedInput, completion, cacheRead, cacheWrite, cacheWrite1h, fxRate)
        val costUsd = if (usd.isFinite() && usd >= 0.0) usd else 0.0
        return RequestCostOutcome.Priced(
            RequestCostDetail(costUsd = costUsd, source = tariff.source, sameAs = tariff.sameAs),
        )
    }

    // ----- USD 取整与公开 pricing 元数据（mod.rs） -----

    /**
     * 对外展示单价取整：非有限或 `<= 0` 归零，否则四舍五入到 6 位小数（对齐 Rust `.round()` 半数远离零）。
     */
    fun roundUsdPrice(value: Double): Double {
        if (!value.isFinite() || value <= 0.0) return 0.0
        return mpRoundHalfAwayFromZero(value * 1_000_000.0) / 1_000_000.0
    }

    /**
     * `/v1/models` 公开条目附带的 `pricing` 元数据（统一折算为 USD / 1M tokens；查不到定价返回 null）。
     * 对应上游 `public_model_pricing_json`：先解析价目并取 [nowMs] 生效价；CNY 单价且 [cnyPerUsd]
     * 有限且 `> 0` 时除以汇率，否则 divisor=1；各字段按 [roundUsdPrice] 取整，
     * `cache_write_1h` 仅在生效价 `> 0` 时输出。返回插入顺序与上游 JSON 字段顺序一致的 Map。
     */
    fun publicModelPricing(
        settings: ModelPricingSettings,
        providerId: String,
        modelId: String,
        nowMs: Long,
        cnyPerUsd: Double,
        catalog: PricingCatalog = PricingCatalog.NONE,
        customProviderLookup: (String) -> CustomProviderInfo? = { null },
        zone: ZoneId = ZoneId.systemDefault(),
    ): Map<String, Double>? {
        val resolved = resolveTariff(settings, providerId, modelId, catalog, customProviderLookup) ?: return null
        val active = resolved.effectiveAt(nowMs, zone)
        val divisor = if (active.currencyCode() == "cny" && cnyPerUsd.isFinite() && cnyPerUsd > 0.0) {
            cnyPerUsd
        } else {
            1.0
        }
        val out = LinkedHashMap<String, Double>()
        out["input"] = roundUsdPrice(active.input / divisor)
        out["output"] = roundUsdPrice(active.output / divisor)
        out["cache_read"] = roundUsdPrice(active.cacheRead / divisor)
        out["cache_write"] = roundUsdPrice(active.cacheWrite / divisor)
        if (active.cacheWrite1h > 0.0) {
            out["cache_write_1h"] = roundUsdPrice(active.cacheWrite1h / divisor)
        }
        return out
    }

    // ----- 内部辅助 -----

    /** 3 级 key 列表：精确 `<pid>/<mid>`、提供商通配、模型通配，以及裸模型名回退变体。 */
    private fun scopeKeysFor(pid: String, mid: String): List<Pair<String, String>> {
        val bareMid = bareId(mid)
        val midLower = mpAsciiLowercase(mid)
        val keys = ArrayList<Pair<String, String>>()
        if (pid.isNotEmpty()) {
            keys.add("$pid/$mid" to "custom")
            if (bareMid != midLower) keys.add("$pid/$bareMid" to "custom")
            keys.add("$pid/*" to "provider_wildcard")
        }
        keys.add("*/$mid" to "model_wildcard")
        if (bareMid != midLower) keys.add("*/$bareMid" to "model_wildcard")
        return keys
    }

    private fun providerRuleFor(settings: ModelPricingSettings, providerId: String): ProviderPricingRule {
        if (providerId.isEmpty()) return ProviderPricingRule()
        return mpFindMapEntry(settings.providerPricing, providerId) ?: ProviderPricingRule()
    }

    private fun stripBrackets(s: String): String {
        val idx = s.indexOf('[')
        if (idx < 0) return s
        return if (s.substring(idx).contains(']')) s.substring(0, idx).trim() else s
    }

    private fun cutSuffixChar(s: String, ch: Char): String {
        val idx = s.indexOf(ch)
        if (idx < 0) return s
        return s.substring(0, idx).trim()
    }

    private fun isSnapshotDate(s: String): Boolean {
        if (s.isEmpty() || s.any { it !in '0'..'9' }) return false
        if (s.length == 8 && s.startsWith("20")) return true
        if (s.length == 6) {
            val yy = s.substring(0, 2).toIntOrNull() ?: return false
            val mm = s.substring(2, 4).toIntOrNull() ?: return false
            val dd = s.substring(4, 6).toIntOrNull() ?: return false
            return yy in 23..39 && mm in 1..12 && dd in 1..31
        }
        return false
    }
}

// ---------------------------------------------------------------------------
// 文件级私有辅助
// ---------------------------------------------------------------------------

/** Rust `f64::EPSILON`（Kotlin `Double.EPSILON` 是最小非零正数，语义不同，不能直接用）。 */
private const val MP_F64_EPSILON: Double = 2.220446049250313e-16

/** 构造携带上游错误文案的失败 `Result`。 */
private fun mpFail(message: String): Result<Nothing> = Result.failure(IllegalArgumentException(message))

/** 仅 ASCII A-Z 转小写（对齐 Rust `to_ascii_lowercase`，避免 Unicode 大小写折叠差异）。 */
private fun mpAsciiLowercase(value: String): String {
    val chars = CharArray(value.length)
    for (i in value.indices) {
        val c = value[i]
        chars[i] = if (c in 'A'..'Z') (c.code + 32).toChar() else c
    }
    return String(chars)
}

/** ASCII 忽略大小写相等（对齐 Rust `eq_ignore_ascii_case`）。 */
private fun mpEqualsAsciiIgnoreCase(a: String, b: String): Boolean = mpAsciiLowercase(a) == mpAsciiLowercase(b)

/** Rust `f64::round`：最近整数，恰好一半时远离零。 */
private fun mpRoundHalfAwayFromZero(value: Double): Double {
    if (!value.isFinite()) return value
    return if (value >= 0.0) floor(value + 0.5) else ceil(value - 0.5)
}

/** Rust `i64::saturating_add`。 */
private fun mpSaturatingAdd(a: Long, b: Long): Long {
    val sum = a + b
    if (((a xor sum) and (b xor sum)) < 0L) {
        return if (a < 0L) Long.MIN_VALUE else Long.MAX_VALUE
    }
    return sum
}

private fun mpCheckPriceNumber(name: String, value: Double): Result<Double> {
    if (!value.isFinite() || value < 0.0) return mpFail("$name 单价不能为负数")
    return Result.success(value)
}

/** 查找映射条目：先精确键，再按键排序（对齐 BTreeMap 迭代顺序）做 ASCII 忽略大小写匹配。 */
private fun <T> mpFindMapEntry(map: Map<String, T>, key: String): T? {
    if (map.containsKey(key)) return map[key]
    val lower = mpAsciiLowercase(key)
    for (entry in map.entries.sortedBy { it.key }) {
        if (mpAsciiLowercase(entry.key) == lower) return entry.value
    }
    return null
}

/** JSON 数字（排除字符串/布尔/null）：对应 serde_json `Value::as_f64` 的数字类型约束。 */
private fun mpJsonNumberOrNull(element: JsonElement?): Double? {
    val primitive = element as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    return primitive.content.toDoubleOrNull()
}

/** JSON 字符串值（排除数字/布尔/null）：对应 `Value::as_str`。 */
private fun mpJsonStringOrNull(element: JsonElement?): String? {
    val primitive = element as? JsonPrimitive ?: return null
    return if (primitive.isString) primitive.content else null
}

/** JSON 整数值（排除字符串/小数/指数非整）：对应 `Value::as_i64`。 */
private fun mpJsonLongOrNull(element: JsonElement?): Long? {
    val primitive = element as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    return primitive.content.toLongOrNull()
}

/** 解析阶梯对象（types.rs::parse_tier_object）：字段缺失或非法非负数字时回落基础价；1h 价回落 0.0。 */
private fun mpParseTierObject(
    obj: JsonObject,
    above: Long,
    baseInput: Double,
    baseOutput: Double,
    baseRead: Double,
    baseWrite: Double,
): PriceTier {
    fun pick(keys: List<String>, fallback: Double): Double {
        for (key in keys) {
            val v = mpJsonNumberOrNull(obj[key]) ?: continue
            if (v.isFinite() && v >= 0.0) return v
        }
        return fallback
    }
    return PriceTier(
        above = above,
        input = pick(listOf("input"), baseInput),
        output = pick(listOf("output"), baseOutput),
        cacheRead = pick(listOf("cacheRead", "cache_read"), baseRead),
        cacheWrite = pick(listOf("cacheWrite", "cache_write"), baseWrite),
        cacheWrite1h = pick(listOf("cacheWrite1h", "cache_write_1h"), 0.0),
    )
}
