package com.agent2api.core.routing

/**
 * 提供商定向模型名（provider-targeted model suffix）的纯 Kotlin 规则。
 *
 * 上游 v3.7.6 锚点（`android/.scratch/team/repos/upstream/Agent2API-3.7.6/desktop-tauri/src-tauri/server/src`）：
 *  - 解析：`server/core/providers/catalog/routing.rs:19-104`（`split_provider_prefixed_model` /
 *    `_with` / `_from_providers` / `match_provider_token`）；
 *  - 上游单测：`routing.rs:523-575`；
 *  - 开关 `providerPrefixedModels`（默认 `false`）：`server/config/types.rs:1155,1306,1321`，
 *    读取 `server/config/parse.rs:584-587`，路由页读写 `server/api/routing_api.rs:121-128,186`；
 *  - 消费点：`api/pipeline.rs:197`（定向名只允许精确路由组入口）、`:411-434`（Key 模型白名单等价名）、
 *    `core/providers/catalog/routing.rs:183-224,263-283,313-325`（承载家 / 发送侧上游真名）、
 *    `core/providers/catalog/view.rs:139-206,258-281,338-352`（`/v1/models` 广告与 404 判定）、
 *    `core/routing_groups.rs:474-487`、`api/routing_workspace.rs:424-429`、`core/agents/catalog.rs:127-133`。
 *
 * 语义（与上游逐条对齐）：
 *  1. **开关**：只有在 `providerPrefixedModels` 开启时才解析；关闭时原样返回、零行为变化。
 *  2. **后缀优先**：按**最后一道** `/` 拆成 `<模型名>/<供应商名或ID>`；保留模型名自身携带的 `/`
 *     （如 `deepseek-ai/DeepSeek-V3/小浣熊` → 提供商 `raccoon`，模型 `deepseek-ai/DeepSeek-V3`）。
 *  3. **旧前缀兼容**：后缀未命中任何已知提供商时，回退按**第一道** `/` 尝试 `<供应商名或ID>/<模型名>`。
 *  4. ** token 匹配**：先按 `provider_id`（忽略 ASCII 大小写，按提供商列表顺序取第一个），
 *     再按去除首尾空白后的显示名 `label`（忽略 ASCII 大小写）；返回列表中的**规范 id**（保留其拼写）。
 *  5. **两端校验**：拆分出的模型名与 token 均须非空（各自先 trim）；两段都合法才尝试匹配。
 *  6. **兜底**：两端都匹配不到任何已知提供商、或形状非法（`/模型`、`模型/`、无 `/`、空串）时返回 `null`，
 *     调用方按普通模型名走原有路由，**绝不误伤**（不做任何改写）。
 *  7. **空白**：与 Rust `str::trim` 一致（Unicode `White_Space`，含 U+00A0 / U+202F / U+3000，
 *     不含 Java 额外视为空白的 U+001C..U+001F）。
 *  8. **大小写**：与 Rust `eq_ignore_ascii_case` 一致——只折叠 ASCII A–Z；非 ASCII 字符必须逐字相等。
 *
 * 本文件是**纯规则**：不持有全局配置、不读提供商库、不做 HTTP 与选路；提供商候选列表、开关值、
 * 显示名均由调用方传入。它不包含 Android 现有 `ModelCatalog` / `KeyScope` 的接线（见
 * `android/.scratch/team/reports/model-suffix-core.md` 的接线方案）。
 *
 * 上游开关默认 `false`，Android 基线（3.6.11-beta.1）尚无此开关、此解析与任何 `providerPrefixedModels`
 * 设置；接线方必须保持「默认关闭 = 行为不变」。
 */
object ModelSuffix {

    /**
     * 上游设置键名（`config/types.rs:1155`：`KEY_ROUTING_PROVIDER_PREFIXED_MODELS = "providerPrefixedModels"`）。
     * 默认 `false`（`types.rs:1321`）。仅作常量提示；Android 侧落盘键位由接线方决定。
     */
    const val SETTING_KEY: String = "providerPrefixedModels"

    /**
     * 匹配 token 到提供商：上游 `match_provider_token`（`routing.rs:35-51`）。
     *
     * @param token 待匹配的供应商名或 ID（内部会 trim；空白 → `null`）。
     * @param providers 已知提供商列表（顺序 = 上游 `all_provider_ids()` + 追加的自定义提供商 id），
     *   每项 `(id, label)`；`id` 原样比较，`label` 先 trim 再比较；两者都为 ASCII 忽略大小写。
     * @return 命中的**列表内规范 id**；未命中返回 `null`。
     */
    fun matchProvider(token: String, providers: List<ProviderToken>): String? {
        val trimmed = trimWhitespace(token)
        if (trimmed.isEmpty()) return null
        // 先匹配英文 provider_id，再匹配中文显示名（上游 routing.rs:40-49）
        for (provider in providers) {
            if (asciiEqualsIgnoreCase(provider.id, trimmed)) return provider.id
        }
        for (provider in providers) {
            val label = trimWhitespace(provider.label)
            if (label.isNotEmpty() && asciiEqualsIgnoreCase(label, trimmed)) return provider.id
        }
        return null
    }

    /**
     * 不做开关判断的纯拆分：上游 `split_provider_prefixed_model_from_providers`（`routing.rs:53-82`）。
     *
     * 优先按最后一道 `/` 拆后缀，未命中再按第一道 `/` 拆旧前缀；见类注释 2–6。
     * 返回的 [DirectedModel.providerId] 是 [providers] 中的规范 id（不是用户输入的大小写），
     * [DirectedModel.innerModel] 已 trim。
     */
    fun split(model: String, providers: List<ProviderToken>): DirectedModel? {
        val trimmed = trimWhitespace(model)
        if (trimmed.isEmpty()) return null
        // 优先匹配后缀格式 `<模型名>/<供应商名或ID>`（最后一道 `/`，保留模型名里的 `/`）
        val lastSlash = trimmed.lastIndexOf('/')
        if (lastSlash >= 0) {
            val modelPart = trimWhitespace(trimmed.substring(0, lastSlash))
            val suffix = trimWhitespace(trimmed.substring(lastSlash + 1))
            if (modelPart.isNotEmpty() && suffix.isNotEmpty()) {
                matchProvider(suffix, providers)?.let { return DirectedModel(it, modelPart) }
            }
        }
        // 向后兼容旧版前缀格式 `<供应商名或ID>/<模型名>`（第一道 `/`）
        val firstSlash = trimmed.indexOf('/')
        if (firstSlash >= 0) {
            val prefix = trimWhitespace(trimmed.substring(0, firstSlash))
            val rest = trimWhitespace(trimmed.substring(firstSlash + 1))
            if (prefix.isNotEmpty() && rest.isNotEmpty()) {
                matchProvider(prefix, providers)?.let { return DirectedModel(it, rest) }
            }
        }
        return null
    }

    /**
     * 带开关的决策：上游 `split_provider_prefixed_model`（`routing.rs:27-33`）的返回值形态。
     *
     * - [enabled] 为 `false` → [ModelSuffixTarget.Plain] 原样返回 [model]（不做 trim/改写）；
     * - [enabled] 为 `true` 且命中 → [ModelSuffixTarget.Directed]；
     * - [enabled] 为 `true` 但未命中/形状非法 → [ModelSuffixTarget.Plain] 原样返回 [model]。
     */
    fun resolve(model: String, providers: List<ProviderToken>, enabled: Boolean): ModelSuffixTarget {
        if (!enabled) return ModelSuffixTarget.Plain(model)
        val split = split(model, providers) ?: return ModelSuffixTarget.Plain(model)
        return ModelSuffixTarget.Directed(split.providerId, split.innerModel)
    }

    /**
     * 是否「定向模型名」：上游在 `pipeline.rs:197`、`routing_groups.rs:479`、`routing_workspace.rs:424`
     * 用 `split_provider_prefixed_model(model).is_some()` 决定路由组只精确匹配。开关关闭时恒为 `false`。
     */
    fun isDirected(model: String, providers: List<ProviderToken>, enabled: Boolean): Boolean =
        enabled && split(model, providers) != null

    /**
     * Key 模型名单（`KeyScope.allowedModels`）判定用的等价名候选，顺序与上游 `pipeline.rs:411-423` 完全一致：
     * `[requested, "<inner>/<label.trim()>", "<label.trim()>/<inner>", "<inner>/<providerId>", "<providerId>/<inner>"]`。
     *
     * [requestedModel] 是客户端原始请求名（未经 trim 改写），[directed] 是 [split]/[resolve] 的命中结果，
     * [providerLabel] 是命中提供商的显示名（上游 `label_of(providerId)`，未登记 id 时回显 id）。
     * 是否放行由调用方的白/黑名单逻辑决定（Android 已有 `KeyScope.allowsModelEquivalents` / 模块级
     * `allowsModelEquivalents`，见 `KeyScopePolicy.kt:314-325,659-660`）。
     */
    fun scopeEquivalents(requestedModel: String, directed: DirectedModel, providerLabel: String): List<String> {
        val suffix = trimWhitespace(providerLabel)
        val inner = directed.innerModel
        val providerId = directed.providerId
        return listOf(
            requestedModel,
            "$inner/$suffix",
            "$suffix/$inner",
            "$inner/$providerId",
            "$providerId/$inner",
        )
    }

    /**
     * 规范广告 id：上游 `view.rs:344-347` 对定向请求名算出的 `"<inner>/<label.trim()>"`，
     * 用于在广告清单里查找（`advertised_manifest_contains`）。调用方须再做大小写不敏感比较。
     */
    fun canonicalAdvertisedId(innerModel: String, providerLabel: String): String =
        "$innerModel/${trimWhitespace(providerLabel)}"

    /**
     * `/v1/models` 后缀条目的候选名集合：上游 `view.rs:150-169`（`provider_prefixed_items` 的 `push_suffixed`）。
     *
     * 返回 `[ "<rawId>/<label.trim()>", "<label.trim()>/<rawId>", "<rawId>/<providerId>",
     * "<providerId>/<rawId>", "<rawId>" ]`，供 `allows_model_equivalents` 判定；[providerLabel] trim 后为空、
     * 或 [rawModelId] 为空时返回 `null`（上游不生成该后缀条目）。**不含**与已有裸名的去重与
     * 「先到先占」逻辑（`claimed` 集合），那属于目录装配层。
     */
    fun advertisedNames(rawModelId: String, providerId: String, providerLabel: String): List<String>? {
        if (rawModelId.isEmpty()) return null
        val suffix = trimWhitespace(providerLabel)
        if (suffix.isEmpty()) return null
        return listOf(
            "$rawModelId/$suffix",
            "$suffix/$rawModelId",
            "$rawModelId/$providerId",
            "$providerId/$rawModelId",
            "$rawModelId",
        )
    }

    // ── 与 Rust `str::trim` / `eq_ignore_ascii_case` 对齐的基础工具 ──────────────────

    /** Rust `char::is_whitespace`（Unicode `White_Space` 属性）的精确字符集。 */
    private fun isRustWhitespace(ch: Char): Boolean = when (ch) {
        '\u0009', '\u000A', '\u000B', '\u000C', '\u000D', '\u0020', '\u0085', '\u00A0',
        '\u1680', '\u2028', '\u2029', '\u202F', '\u205F', '\u3000' -> true
        else -> ch in '\u2000'..'\u200A'
    }

    /** Rust `str::trim()`：去除首尾 `White_Space` 字符。 */
    private fun trimWhitespace(value: String): String {
        var start = 0
        var end = value.length
        while (start < end && isRustWhitespace(value[start])) start++
        while (end > start && isRustWhitespace(value[end - 1])) end--
        return if (start == 0 && end == value.length) value else value.substring(start, end)
    }

    /** Rust `str::eq_ignore_ascii_case`：只折叠 ASCII A–Z，非 ASCII 字符逐字相等，长度须相同。 */
    private fun asciiEqualsIgnoreCase(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        for (index in a.indices) {
            val x = a[index]
            val y = b[index]
            if (x == y) continue
            if (asciiLower(x) != asciiLower(y)) return false
        }
        return true
    }

    private fun asciiLower(ch: Char): Char = if (ch in 'A'..'Z') (ch.code + 32).toChar() else ch
}

/**
 * 参与后缀匹配的一个提供商条目：`id` = provider_id（规范拼写），`label` = 显示名（上游 `label_of(id)`）。
 * 上游把内置提供商 id 与自定义提供商 id 合并成列表（忽略大小写去重、保留先到者）后逐一构造。
 */
data class ProviderToken(
    val id: String,
    val label: String = "",
)

/** 定向模型名的拆分结果：上游 `Option<(target_provider, inner_model)>` 的 `Some` 分支。 */
data class DirectedModel(
    val providerId: String,
    val innerModel: String,
)

/** [ModelSuffix.resolve] 的决策结果。 */
sealed interface ModelSuffixTarget {
    /** 命中已知提供商：应只路由到 [providerId]，模型名取 [innerModel]。 */
    data class Directed(val providerId: String, val innerModel: String) : ModelSuffixTarget

    /** 开关关闭 / 未命中 / 形状非法：整串按普通模型名原样处理（不 trim、不改写）。 */
    data class Plain(val model: String) : ModelSuffixTarget
}
