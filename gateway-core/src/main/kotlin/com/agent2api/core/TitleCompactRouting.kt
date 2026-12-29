package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import java.security.MessageDigest

// TitleCompactRouting.kt — 标题生成 / 上下文压缩路由的纯 Kotlin 移植（上游 v3.7.6）。
//
// 上游锚点（`android/.scratch/team/repos/upstream/Agent2API-3.7.6/desktop-tauri/src-tauri/server/src/server/`）：
//  - `core/title_routing/mod.rs`            → `TitleCompactRouting`（标题判据 + 改写痕迹 + 参数收口）；
//  - `core/compact_routing/mod.rs`          → `TitleCompactRouting`（压缩模板判据）；
//  - `core/compact_routing/parameters.rs`   → `TitleCompactRouting.clearSourceReasoning` / `capOutput`；
//  - `config/title_routes.rs`               → `TitleRoutesConfig`（配置形状 / 校验 / 匹配 / 快照）；
//  - `config/compact_routes.rs`             → `CompactRoutesConfig`；
//  - `api/title_routes.rs` / `api/compact_routes.rs` → 两个 Config 对象里的 `validateModelsAgainstCatalog`
//    （模型可用性校验的纯规则部分；HTTP 壳不在此文件，见报告接线说明）。
//  - `core/protocol/gemini/mod.rs:387-404` `clear_thinking_config` → 内联进 `clearSourceReasoning`。
//
// 本文件是纯规则：不持有全局 CONFIG、不读库、不做 HTTP 与选路。运行期配置快照由调用方注入
// （提供内存版 `RoutesStore` 供测试与未接线期使用）；判据所需的 headers 用
// `Map<String, String>` 表示（大小写不敏感查找，对应 axum `HeaderMap::get`）。

/** 标题模型不可用时的回退策略（上游 `config/title_routes.rs` `Fallback`，snake_case 序列化）。 */
enum class TitleFallback(val wireValue: String) {
    ORIGINAL("original"),
    ERROR("error");

    companion object {
        fun fromWire(value: String?): TitleFallback? = when (value) {
            "original" -> ORIGINAL
            "error" -> ERROR
            else -> null
        }
    }
}

/** 标题生成的一条规则（上游 `TitleRule`，camelCase 字段、拒绝未知字段）。 */
data class TitleRule(
    val enabled: Boolean = false,
    val clients: List<String>,
    val model: String,
    val fallback: TitleFallback = TitleFallback.ORIGINAL,
)

/** 标题生成路由配置（上游 `TitleRoutes`）。默认 `enabled = true`。 */
data class TitleRoutes(
    val enabled: Boolean = true,
    val rules: List<TitleRule> = emptyList(),
)

/** 压缩路由的一条规则（上游 `CompactRoute`）。 */
data class CompactRoute(
    val client: String,
    val source: String,
    val target: String,
    val enabled: Boolean,
)

/** 压缩路由配置（上游 `CompactRoutes`）。默认 `enabled = true`。 */
data class CompactRoutes(
    val enabled: Boolean = true,
    val rules: List<CompactRoute> = emptyList(),
)

/** 运行期配置快照（上游 `*RoutesSnapshot`：settings 允许失败 + 修订号）。 */
data class RoutesSnapshot<T>(val settings: Result<T>, val revision: String)

/** 修订号被其他写入方抢先时抛出（调用方映射为 409）。 */
class RoutesConflictException(message: String) : RuntimeException(message)

/** 压缩请求的协议形态（上游 `compact_routing::RequestFormat`）。 */
enum class CompactRequestFormat { CHAT, RESPONSES, ANTHROPIC }

/** 配置读取/保存的纯接口（对应上游 `config::current()` + `config::save()`）。 */
interface RoutesStore<T> {
    fun current(): RoutesSnapshot<T>

    /** 校验失败抛 `IllegalArgumentException`（调用方映射 400）；修订号不符抛 `RoutesConflictException`（409）。 */
    fun save(settings: T, expectedRevision: String): RoutesSnapshot<T>
}

// ─────────────────── 文件私有共享助手 ───────────────────

/** 修订号：SHA-256 hex（上游 `revision()`，输入为该键的 JSON 紧凑文本；缺键按 `null`）。 */
private fun revisionOf(value: JsonElement?): String {
    val text = (value ?: JsonNull).toString()
    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}

/** Rust 风格的 Unicode 标量字符计数（非 UTF-16 代码单元）。 */
private fun charCount(text: String): Int = text.codePointCount(0, text.length)

/** 上游 `char::is_control`（Unicode Cc 类别）。 */
private fun hasControlChar(text: String): Boolean = text.any { it.isISOControl() }

private fun asObject(element: JsonElement, context: String): JsonObject =
    element as? JsonObject ?: throw IllegalArgumentException("$context：期望 JSON 对象")

private fun checkUnknownKeys(obj: JsonObject, allowed: Set<String>, context: String) {
    val unknown = obj.keys.firstOrNull { it !in allowed } ?: return
    throw IllegalArgumentException("$context：未知字段「$unknown」，允许字段：${allowed.joinToString("、")}")
}

private fun boolField(element: JsonElement, key: String, context: String): Boolean {
    val primitive = element as? JsonPrimitive
    val value = primitive?.booleanOrNull
        ?: throw IllegalArgumentException("$context：字段「$key」必须是布尔值")
    return value
}

private fun stringField(element: JsonElement, key: String, context: String): String {
    val primitive = element as? JsonPrimitive
    val value = primitive?.takeIf { it.isString }?.content
        ?: throw IllegalArgumentException("$context：字段「$key」必须是字符串")
    return value
}

private fun stringArrayField(element: JsonElement, key: String, context: String): List<String> {
    val array = element as? JsonArray
        ?: throw IllegalArgumentException("$context：字段「$key」必须是字符串数组")
    return array.mapIndexed { index, item ->
        val primitive = item as? JsonPrimitive
        primitive?.takeIf { it.isString }?.content
            ?: throw IllegalArgumentException("$context：字段「$key」第 ${index + 1} 项必须是字符串")
    }
}

/** 压缩换模型后的发送参数纯助手（上游 `core/compact_routing/parameters.rs`）。 */
object CompactRoutingParameters {

    /**
     * 换模型后清除来源模型的思考档位（上游 `clear_source_reasoning`）。
     *
     * 移除 reasoning_effort / reasoningEffort / effort / reasoning / thinking /
     * enable_thinking / thinking_budget 七个键；`output_config` 只移除 `effort`
     * 并在清空后移除整个对象；最后按上游 `gemini::clear_thinking_config`
     * （`core/protocol/gemini/mod.rs:387-404`）清除 generationConfig / generation_config
     * 里的 thinkingConfig / thinking_config，父对象清空时一并移除。
     */
    fun clearSourceReasoning(body: JsonObject): JsonObject {
        var obj = body.without(
            "reasoning_effort", "reasoningEffort", "effort",
            "reasoning", "thinking", "enable_thinking", "thinking_budget",
        )
        val output = obj.obj("output_config")
        if (output != null) {
            val cleaned = output.without("effort")
            obj = if (cleaned.isEmpty()) obj.without("output_config") else obj.copyWith("output_config", cleaned)
        }
        for (key in listOf("generationConfig", "generation_config")) {
            val config = obj.obj(key) ?: continue
            val cleaned = config.without("thinkingConfig", "thinking_config")
            obj = if (cleaned.isEmpty()) obj.without(key) else obj.copyWith(key, cleaned)
        }
        return obj
    }

    /**
     * 按实际承载模型的已知上限收口输出长度（上游 `cap_output`）。
     *
     * [maxOutputTokens] 来自模型目录元数据 `maxOutputTokens`（接线方用
     * `routing_groups::catalog_model(provider, model)` 解析后传入）；`null` 或 `<= 0`
     * 表示不收口。仅当请求值是无符号数字且大于上限时替换。
     */
    fun capOutput(body: JsonObject, maxOutputTokens: Long?): JsonObject {
        val limit = maxOutputTokens ?: return body
        if (limit <= 0) return body
        var out = body
        for (key in listOf("max_tokens", "max_completion_tokens")) {
            val requested = unsignedLong(out, key)
            if (requested != null && requested > limit) {
                out = out.copyWith(key, JsonPrimitive(limit))
            }
        }
        return out
    }

    private fun unsignedLong(obj: JsonObject, key: String): Long? =
        (obj[key] as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }?.content?.toLongOrNull()
}

/** 标题生成路由配置（上游 `config/title_routes.rs` 的形状 / 校验 / 匹配 / 快照部分）。 */
object TitleRoutesConfig {

    const val KEY_TITLE_ROUTES: String = "titleModelRoutes"
    const val MAX_CLIENTS: Int = 32
    const val MAX_RULES: Int = 32
    const val CLIENT_ZCODE: String = "zcode"
    const val CLIENT_CLAUDE_CODE: String = "claude-code"
    const val CLIENT_CODEX: String = "codex"

    /** 支持识别的客户端 `(配置 id, 展示名)`；新增客户端必须同时在判据里补实现。 */
    val TITLE_CLIENTS: List<Pair<String, String>> = listOf(
        CLIENT_ZCODE to "ZCode",
        CLIENT_CLAUDE_CODE to "Claude Code",
        CLIENT_CODEX to "Codex",
    )

    private const val PARSE_PREFIX: String = "标题生成路由配置格式不正确"
    private val TOP_KEYS: Set<String> = setOf("enabled", "rules", "clients", "model", "fallback")
    private val RULE_KEYS: Set<String> = setOf("enabled", "clients", "model", "fallback")

    /** 上游 `model_key`：trim + 小写折叠。 */
    fun modelKey(model: String): String = model.trim().lowercase()

    /** 上游 `client_label`：配置 id → 展示名；未知 id 返回 `null`。 */
    fun clientLabel(id: String): String? = TITLE_CLIENTS.firstOrNull { it.first == id }?.second

    /**
     * 上游 `canonical_client`：行为归类名（"Codex" / "ZCode" / "Claude Code"）与
     * 配置 id（"codex" / "zcode" / "claude-code"）是两套词汇；比较前把两侧折叠成
     * 小写并把空白、下划线折成连字符。
     */
    fun canonicalClient(client: String): String =
        client.trim().lowercase().replace(' ', '-').replace('_', '-')

    /**
     * 读时形状解析（上游 `Deserialize for TitleRoutes`）：同时认新形状（`rules`）与
     * 旧形状（`clients` + `model` + `fallback`，折叠成一条 `enabled = true` 的规则）。
     * 顶层缺失时返回默认配置（`enabled = true`）；键存在但形状非法时抛
     * `IllegalArgumentException`，消息带 [PARSE_PREFIX] 前缀。
     */
    fun parse(value: JsonElement?): TitleRoutes {
        if (value == null || value is JsonNull) return TitleRoutes()
        val obj = asObject(value, PARSE_PREFIX)
        checkUnknownKeys(obj, TOP_KEYS, PARSE_PREFIX)
        val enabled = (obj["enabled"]?.let { boolField(it, "enabled", PARSE_PREFIX) }) ?: false
        // Option 字段的 null 与缺省同为 None（serde 语义）；bool 字段的 null 仍是类型错误。
        val rulesElement = obj["rules"]?.takeIf { it !is JsonNull }
        if (rulesElement != null) {
            val array = rulesElement as? JsonArray
                ?: throw IllegalArgumentException("$PARSE_PREFIX：字段「rules」必须是规则数组")
            return TitleRoutes(enabled, array.map { parseRule(it) })
        }
        val clientsElement = obj["clients"]?.takeIf { it !is JsonNull }
        val modelElement = obj["model"]?.takeIf { it !is JsonNull }
        if (clientsElement != null || modelElement != null) {
            val clients = clientsElement?.let { stringArrayField(it, "clients", PARSE_PREFIX) } ?: emptyList()
            val model = modelElement?.let { stringField(it, "model", PARSE_PREFIX) } ?: ""
            val fallback = obj["fallback"]?.takeIf { it !is JsonNull }?.let { parseFallback(it) }
                ?: TitleFallback.ORIGINAL
            return TitleRoutes(enabled, listOf(TitleRule(enabled = true, clients = clients, model = model, fallback = fallback)))
        }
        return TitleRoutes(enabled, emptyList())
    }

    private fun parseRule(element: JsonElement): TitleRule {
        val obj = asObject(element, PARSE_PREFIX)
        checkUnknownKeys(obj, RULE_KEYS, PARSE_PREFIX)
        val clients = obj["clients"]?.let { stringArrayField(it, "clients", PARSE_PREFIX) }
            ?: throw IllegalArgumentException("$PARSE_PREFIX：缺少字段「clients」")
        val model = obj["model"]?.let { stringField(it, "model", PARSE_PREFIX) }
            ?: throw IllegalArgumentException("$PARSE_PREFIX：缺少字段「model」")
        val fallback = obj["fallback"]?.takeIf { it !is JsonNull }?.let { parseFallback(it) }
            ?: TitleFallback.ORIGINAL
        val enabled = (obj["enabled"]?.let { boolField(it, "enabled", PARSE_PREFIX) }) ?: false
        return TitleRule(enabled = enabled, clients = clients, model = model, fallback = fallback)
    }

    private fun parseFallback(element: JsonElement): TitleFallback {
        val value = stringField(element, "fallback", PARSE_PREFIX)
        return TitleFallback.fromWire(value)
            ?: throw IllegalArgumentException("$PARSE_PREFIX：字段「fallback」取值无效「$value」，预期 original 或 error")
    }

    /** 上游 `validate`：错误消息逐条对齐；通过返回 `null`。 */
    fun validate(settings: TitleRoutes): String? {
        if (settings.rules.size > MAX_RULES) return "标题生成路由最多支持 $MAX_RULES 条规则"
        settings.rules.forEachIndexed { index, rule ->
            val at = index + 1
            if (rule.clients.size > MAX_CLIENTS) {
                return "标题生成路由第 $at 条规则最多支持 $MAX_CLIENTS 个客户端"
            }
            val seen = HashSet<String>()
            for (client in rule.clients) {
                if (clientLabel(client) == null) return "标题生成路由不支持客户端「$client」"
                if (!seen.add(client)) return "第 $at 条规则里「${clientLabel(client) ?: client}」重复出现"
            }
            // 只有真的启用时才要求配全：关掉以后保留半截配置不该变成非法文件。
            val live = settings.enabled && rule.enabled
            if (live && rule.clients.isEmpty()) return "启用标题生成路由第 $at 条规则前请先选择客户端"
            val model = rule.model
            if (model.trim().isEmpty()) {
                if (live) return "启用标题生成路由第 $at 条规则前请先选择标题模型"
                return@forEachIndexed
            }
            if (model.trim() != model || charCount(model) > 256 || hasControlChar(model)) {
                return "第 $at 条规则的标题模型 ID 不能超过 256 个字符、不能含控制字符或首尾空格"
            }
        }
        return null
    }

    /** 上游 `effective`：这条规则此刻是否真的会命中（自己开着、勾了客户端、配了模型）。 */
    fun effective(rule: TitleRule): Boolean =
        rule.enabled && rule.clients.isNotEmpty() && rule.model.trim().isNotEmpty()

    /**
     * 上游 `active`：当前生效的配置 —— 总开关打开、且至少有一条真会命中的规则；
     * 快照解析失败返回 `null`。
     */
    fun active(snapshot: RoutesSnapshot<TitleRoutes>): TitleRoutes? {
        val settings = snapshot.settings.getOrNull() ?: return null
        if (!settings.enabled || settings.rules.none { effective(it) }) return null
        return settings
    }

    /**
     * 上游 `match_rule`：这次请求该走哪条规则 —— 按列表顺序取第一条命中的
     * （顺序即优先级）；不生效的规则被跳过。
     */
    fun matchRule(settings: TitleRoutes, client: String): TitleRule? {
        val wanted = canonicalClient(client)
        return settings.rules.asSequence()
            .filter { effective(it) }
            .firstOrNull { rule -> rule.clients.any { canonicalClient(it) == wanted } }
    }

    /** 上游 `from_value` → `TitleRoutesSnapshot`：解析或校验失败进 `settings` 的失败分支。 */
    fun snapshot(value: JsonElement?): RoutesSnapshot<TitleRoutes> {
        val settings = try {
            val parsed = parse(value)
            val invalid = validate(parsed)
            if (invalid != null) throw IllegalArgumentException(invalid)
            parsed
        } catch (error: RuntimeException) {
            return RoutesSnapshot(Result.failure(error), revisionOf(value))
        }
        return RoutesSnapshot(Result.success(settings), revisionOf(value))
    }

    /** 保存用的新形状序列化（上游 `serde_json::to_value(settings)`，camelCase）。 */
    fun routesToJson(settings: TitleRoutes): JsonObject = buildJsonObject {
        put("enabled", JsonPrimitive(settings.enabled))
        put("rules", buildJsonArray { settings.rules.forEach { add(ruleToJson(it)) } })
    }

    private fun ruleToJson(rule: TitleRule): JsonObject = buildJsonObject {
        put("enabled", JsonPrimitive(rule.enabled))
        put("clients", buildJsonArray { rule.clients.forEach { add(JsonPrimitive(it)) } })
        put("model", JsonPrimitive(rule.model))
        put("fallback", JsonPrimitive(rule.fallback.wireValue))
    }

    /** 管理接口视图里的客户端名单（上游 `api/title_routes.rs` view，三家都有判据）。 */
    fun clientsViewJson(): JsonArray = buildJsonArray {
        TITLE_CLIENTS.forEach { (id, label) ->
            add(jsonObject("id" to jsonString(id), "label" to jsonString(label), "supported" to jsonBool(true)))
        }
    }

    /**
     * 上游 `api/title_routes.rs` `validate_model` 的纯规则部分：已保存过同一个失效
     * 模型时允许原样保存（否则用户连「关掉」都存不下去）。
     *
     * @param availableModels 可选模型 id 列表（目录里过滤掉 image / embedding / rerank / decision 后的 id）。
     * @param previousRuleModels 上一次已保存配置里各规则的模型名（来自当前快照的 rules）。
     */
    fun validateModelsAgainstCatalog(
        settings: TitleRoutes,
        availableModels: List<String>,
        previousRuleModels: List<String>,
    ): String? {
        val before = previousRuleModels.map { modelKey(it) }
        settings.rules.forEachIndexed { index, rule ->
            val model = rule.model.trim()
            if (model.isEmpty()) return@forEachIndexed
            val available = availableModels.any { modelKey(it) == modelKey(model) }
            if (available || before.contains(modelKey(model))) return@forEachIndexed
            return "第 ${index + 1} 条规则的标题模型「$model」当前不可用，请刷新模型列表后重试"
        }
        return null
    }

    /** 内存版运行期配置存储（对应上游 `CONFIG` 里 title_routes 快照 + save 的 CAS 语义）。 */
    fun inMemoryStore(initial: JsonElement? = null): RoutesStore<TitleRoutes> = InMemoryRoutesStore(
        serialize = { routesToJson(it) },
        validate = { validate(it) },
        snapshotOf = { snapshot(it) },
        conflictMessage = "标题生成路由已在其他位置修改，请重新读取后再保存；当前草稿未丢失",
        initial = initial,
    )
}

/** 压缩路由配置（上游 `config/compact_routes.rs`）。 */
object CompactRoutesConfig {

    const val KEY_COMPACT_ROUTES: String = "compactModelRoutes"
    const val MAX_COMPACT_ROUTES: Int = 200
    const val CLIENT_ZCODE: String = "zcode"

    private const val PARSE_PREFIX: String = "压缩路由配置格式不正确"
    private val TOP_KEYS: Set<String> = setOf("enabled", "rules")
    private val RULE_KEYS: Set<String> = setOf("client", "source", "target", "enabled")

    /** 上游 `model_key`：trim + 小写折叠。 */
    fun modelKey(model: String): String = model.trim().lowercase()

    /** 上游 `validate`：错误消息逐条对齐；通过返回 `null`。 */
    fun validate(settings: CompactRoutes): String? {
        if (settings.rules.size > MAX_COMPACT_ROUTES) return "压缩路由最多允许 $MAX_COMPACT_ROUTES 条规则"
        val sources = HashSet<Pair<String, String>>()
        for (rule in settings.rules) {
            if (rule.client != CLIENT_ZCODE) return "压缩路由目前只支持 ZCode 客户端"
            for (model in listOf(rule.source, rule.target)) {
                if (model.trim().isEmpty() || model.trim() != model ||
                    charCount(model) > 256 || hasControlChar(model)
                ) {
                    return "来源模型和压缩模型必须完整填写，模型 ID 不能超过 256 个字符或含控制字符"
                }
            }
            val source = modelKey(rule.source)
            if (source == modelKey(rule.target)) return "来源模型和压缩模型不能相同"
            if (!sources.add(rule.client to source)) {
                return "同一客户端的来源模型不能重复：${rule.source}"
            }
        }
        return null
    }

    /**
     * 读时形状解析（上游 `from_value`）。键缺失时返回默认配置（`enabled = true`）；
     * 键存在时 `enabled` / `rules` 均为必填（serde 无 default），形状非法抛
     * `IllegalArgumentException`，消息带 [PARSE_PREFIX] 前缀。
     */
    fun parse(value: JsonElement?): CompactRoutes {
        if (value == null || value is JsonNull) return CompactRoutes()
        val obj = asObject(value, PARSE_PREFIX)
        checkUnknownKeys(obj, TOP_KEYS, PARSE_PREFIX)
        val enabledElement = obj["enabled"]
            ?: throw IllegalArgumentException("$PARSE_PREFIX：缺少字段「enabled」")
        val enabled = boolField(enabledElement, "enabled", PARSE_PREFIX)
        val rulesElement = obj["rules"]
            ?: throw IllegalArgumentException("$PARSE_PREFIX：缺少字段「rules」")
        val array = rulesElement as? JsonArray
            ?: throw IllegalArgumentException("$PARSE_PREFIX：字段「rules」必须是规则数组")
        return CompactRoutes(enabled, array.map { parseRoute(it) })
    }

    private fun parseRoute(element: JsonElement): CompactRoute {
        val obj = asObject(element, PARSE_PREFIX)
        checkUnknownKeys(obj, RULE_KEYS, PARSE_PREFIX)
        val client = obj["client"]?.let { stringField(it, "client", PARSE_PREFIX) }
            ?: throw IllegalArgumentException("$PARSE_PREFIX：缺少字段「client」")
        val source = obj["source"]?.let { stringField(it, "source", PARSE_PREFIX) }
            ?: throw IllegalArgumentException("$PARSE_PREFIX：缺少字段「source」")
        val target = obj["target"]?.let { stringField(it, "target", PARSE_PREFIX) }
            ?: throw IllegalArgumentException("$PARSE_PREFIX：缺少字段「target」")
        val enabledElement = obj["enabled"]
            ?: throw IllegalArgumentException("$PARSE_PREFIX：缺少字段「enabled」")
        val enabled = boolField(enabledElement, "enabled", PARSE_PREFIX)
        return CompactRoute(client = client, source = source, target = target, enabled = enabled)
    }

    /** 上游 `from_value` → `CompactRoutesSnapshot`。 */
    fun snapshot(value: JsonElement?): RoutesSnapshot<CompactRoutes> {
        val settings = try {
            val parsed = parse(value)
            val invalid = validate(parsed)
            if (invalid != null) throw IllegalArgumentException(invalid)
            parsed
        } catch (error: RuntimeException) {
            return RoutesSnapshot(Result.failure(error), revisionOf(value))
        }
        return RoutesSnapshot(Result.success(settings), revisionOf(value))
    }

    /** 保存用序列化（camelCase，拒绝未知字段由解析端保证）。 */
    fun routesToJson(settings: CompactRoutes): JsonObject = buildJsonObject {
        put("enabled", JsonPrimitive(settings.enabled))
        put("rules", buildJsonArray {
            settings.rules.forEach { rule ->
                add(buildJsonObject {
                    put("client", JsonPrimitive(rule.client))
                    put("source", JsonPrimitive(rule.source))
                    put("target", JsonPrimitive(rule.target))
                    put("enabled", JsonPrimitive(rule.enabled))
                })
            }
        })
    }

    /** 管理接口视图里的客户端名单（上游 `api/compact_routes.rs` view，仅 ZCode）。 */
    fun clientsViewJson(): JsonArray = buildJsonArray {
        add(jsonObject("id" to jsonString(CLIENT_ZCODE), "label" to jsonString("ZCode")))
    }

    /**
     * 上游 `api/compact_routes.rs` `validate_models` 的纯规则部分：已失效的旧规则
     * 允许保留、关闭或删除，但不能把失效目标当作新选择或重新启用。
     */
    fun validateModelsAgainstCatalog(
        settings: CompactRoutes,
        availableModels: List<String>,
        previousSettings: CompactRoutes?,
    ): String? {
        fun available(name: String) = availableModels.any { modelKey(it) == modelKey(name) }
        for (rule in settings.rules) {
            val existing = previousSettings?.rules?.firstOrNull { old ->
                old.client == rule.client && modelKey(old.source) == modelKey(rule.source)
            }
            if (!available(rule.source) && existing == null) {
                return "来源模型「${rule.source}」当前不可用，请刷新模型列表后重试"
            }
            val preserveUnavailable = existing != null &&
                modelKey(existing.target) == modelKey(rule.target) &&
                (!settings.enabled || !rule.enabled ||
                    (existing.enabled && previousSettings?.enabled == true))
            if (!available(rule.target) && !preserveUnavailable) {
                return "压缩模型「${rule.target}」当前不可用，请重新选择或关闭该规则"
            }
        }
        return null
    }

    /** 内存版运行期配置存储（对应上游 `CONFIG` 里 compact_routes 快照 + save 的 CAS 语义）。 */
    fun inMemoryStore(initial: JsonElement? = null): RoutesStore<CompactRoutes> = InMemoryRoutesStore(
        serialize = { routesToJson(it) },
        validate = { validate(it) },
        snapshotOf = { snapshot(it) },
        conflictMessage = "压缩路由已在其他位置修改，请重新读取后再保存；当前草稿未丢失",
        initial = initial,
    )
}

/**
 * 通用内存配置存储：对应上游 `try_update_raw_field` 的「校验 → 修订号 CAS → 落盘 →
 * 立即发布运行期快照」顺序。
 */
class InMemoryRoutesStore<T>(
    private val serialize: (T) -> JsonObject,
    private val validate: (T) -> String?,
    private val snapshotOf: (JsonElement?) -> RoutesSnapshot<T>,
    private val conflictMessage: String,
    initial: JsonElement? = null,
) : RoutesStore<T> {
    @Volatile private var raw: JsonElement? = initial
    @Volatile private var snapshot: RoutesSnapshot<T> = snapshotOf(initial)

    override fun current(): RoutesSnapshot<T> = snapshot

    @Synchronized
    override fun save(settings: T, expectedRevision: String): RoutesSnapshot<T> {
        val invalid = validate(settings)
        if (invalid != null) throw IllegalArgumentException(invalid)
        val value = serialize(settings)
        // 缺键时更新入口按 Null 计算修订号，与读取端的初始修订号一致。
        if (revisionOf(raw) != expectedRevision) throw RoutesConflictException(conflictMessage)
        raw = value
        snapshot = RoutesSnapshot(Result.success(settings), revisionOf(value))
        return snapshot
    }
}

/**
 * 标题 / 压缩请求识别与改写痕迹（上游 `core/title_routing/mod.rs` 与
 * `core/compact_routing/mod.rs`、`core/compact_routing/parameters.rs`）。
 */
object TitleCompactRouting {

    /** 标题改写痕迹字段（上游 `title_routing::ROUTE_FIELD`）。 */
    const val TITLE_ROUTE_FIELD: String = "_wb_title_route"

    /** 压缩改写痕迹字段（上游 `compact_routing::ROUTE_FIELD`）。 */
    const val COMPACT_ROUTE_FIELD: String = "_wb_compact_route"

    /** ZCode 标题 sidecar 的 system 提示词首句（取首句便于客户端改版容错）。 */
    private const val ZCODE_TITLE_PREAMBLE: String = "Generate a concise title for this coding session."

    /** Claude Code 的标题请求开头（`5-10` 与 `5–10` 两种连字符都出现过）。 */
    private val CLAUDE_TITLE_PREFIXES: List<String> = listOf(
        "Please write a 5-10 word title",
        "Please write a 5–10 word title",
    )

    /** Codex 用来标记标题请求的取值（x-openai-subagent / thread_source）。 */
    private val CODEX_TITLE_KINDS: List<String> = listOf(
        "thread_title",
        "thread_title_reconsideration",
        "title_generation",
    )

    // 来源：ZCode core/compact/prompt.ts。HTTP 没有专用端点或用途头，只能靠完整模板。
    private const val ZCODE_PREAMBLE: String =
        "CRITICAL: Respond with TEXT ONLY. Do NOT call any tools.\n\n" +
            "- Do NOT use Read, Bash, Grep, Glob, Edit, Write, or ANY other tool.\n" +
            "- You already have all the context you need in the conversation above.\n" +
            "- Tool calls will be REJECTED and will waste your only turn — you will fail the task.\n" +
            "- Your entire response must be plain text: an <analysis> block followed by a <summary> block.\n\n"

    private const val ZCODE_TASK: String =
        "Your task is to create a detailed summary of the conversation so far, " +
            "paying close attention to the user's explicit requests and your previous actions."

    private const val ZCODE_TRAILER: String =
        "\n\nREMINDER: Do NOT call any tools. Respond with plain text only — an <analysis> block " +
            "followed by a <summary> block. Tool calls will be rejected and you will fail the task."

    /** 固定段必须顺序出现；用户的 Additional Instructions 允许变化，不参与特征选择。 */
    private val ZCODE_STRUCTURE: List<String> = listOf(
        "This summary should be thorough in capturing technical details, code patterns, and architectural decisions",
        "Before providing your final summary, wrap your analysis in <analysis> tags",
        "Your summary should include the following sections:",
        "1. Primary Request and Intent:",
        "6. All user messages:",
        "9. Optional Next Step:",
        "Here's an example of how your output should be structured:",
        "</summary>\n</example>",
        "Please provide your summary based on the conversation so far, following this structure",
    )

    // ─────────────────── 标题请求识别 ───────────────────

    /**
     * 判定这次请求属于哪家客户端的标题生成（上游 `title_routing::client_for_request`）。
     *
     * @param client 行为客户端标识（`pipeline::request_source` 的 `behavior_client`，
     *   即 `core::client::classify()` 的归类名，如 "Codex"）。
     * @param headers 请求头（键大小写不敏感）。
     * @param activeSettings 已解析的生效配置（调用方用 `TitleRoutesConfig.active(store.current())` 算出）。
     * @return 命中的客户端配置 id（`zcode` / `claude-code` / `codex`），未命中返回 `null`。
     */
    fun titleClientForRequest(
        client: String,
        headers: Map<String, String>,
        body: JsonObject,
        responses: Boolean,
        activeSettings: TitleRoutes?,
    ): String? {
        val settings = activeSettings ?: return null
        val normalized = TitleRoutesConfig.canonicalClient(client)
        // 这家客户端得有一条真会命中的规则才值得往下判 —— 提示词判据要遍历消息结构。
        if (TitleRoutesConfig.matchRule(settings, client) == null) return null

        // Codex 的判据是请求头，不需要看消息结构，先判它（省一次遍历）。
        if (normalized == TitleRoutesConfig.CLIENT_CODEX) {
            return if (codexTitle(headers, body)) TitleRoutesConfig.CLIENT_CODEX else null
        }

        val messages = (if (responses) body.arr("input") else body.arr("messages")) ?: return null
        if (responses) {
            if (responsesHasTools(body)) return null
        } else if (hasTools(body)) {
            return null
        }
        val matched = when (normalized) {
            TitleRoutesConfig.CLIENT_ZCODE -> zcodeTitle(messages)
            TitleRoutesConfig.CLIENT_CLAUDE_CODE -> claudeTitle(messages)
            else -> false
        }
        if (!matched) return null
        // 返回配置 id 常量：调用方会把它带进改写痕迹与日志，不能是配置里的临时字符串。
        return TitleRoutesConfig.TITLE_CLIENTS.firstOrNull { it.first == normalized }?.first
    }

    /** 归一化：统一换行、去掉首尾空白，便于做前缀匹配。 */
    private fun normalized(text: String): String =
        if (text.contains('\r')) text.replace("\r\n", "\n") else text

    /** Anthropic 的 text 块与 Responses 的 input_text 块同形：按 `\n` 拼接各块文本。 */
    private fun textOfContent(content: JsonElement?): String? {
        if (content is JsonPrimitive && content.isString) return content.content
        val parts = content as? JsonArray ?: return null
        val joined = StringBuilder()
        for (part in parts) {
            val text = (part as? JsonObject)?.str("text") ?: continue
            if (joined.isNotEmpty()) joined.append('\n')
            joined.append(text)
        }
        return joined.toString().takeIf { it.isNotEmpty() }
    }

    private fun roleText(messages: JsonArray, role: String): String? {
        val joined = StringBuilder()
        for (message in messages) {
            val obj = message as? JsonObject ?: continue
            if (obj.str("role") != role) continue
            val text = textOfContent(obj["content"]) ?: continue
            if (joined.isNotEmpty()) joined.append('\n')
            joined.append(text)
        }
        return joined.toString().takeIf { it.isNotEmpty() }
    }

    /** 请求是否携带工具（含工具结果）。带工具的一律不当作提示词类标题请求。 */
    private fun hasTools(body: JsonObject): Boolean {
        if (body.arr("tools")?.isNotEmpty() == true) return true
        if (body.containsKey("tool_choice")) return true
        val messages = body.arr("messages") ?: return false
        return messages.any { message ->
            val obj = message as? JsonObject
            obj?.str("role") == "tool" || obj?.str("role") == "function" ||
                obj?.arr("tool_calls")?.isNotEmpty() == true
        }
    }

    /** Responses 协议的 `input` 数组里也可能带 function_call 项。 */
    private fun responsesHasTools(body: JsonObject): Boolean =
        hasTools(body) || body.arr("input")?.any { item ->
            val type = (item as? JsonObject)?.str("type")
            type == "function_call" || type == "function_call_output" || type == "custom_tool_call"
        } == true

    private fun isCodexTitleKind(kind: String): Boolean = kind in CODEX_TITLE_KINDS

    /** 从 `x-codex-turn-metadata` 里读 `thread_source`（Codex 自己的 JSON 结构）。 */
    private fun threadSource(metadata: String): String? {
        if (!metadata.contains("thread_source")) return null
        val parsed = try {
            GatewayJson.parseToJsonElement(metadata)
        } catch (error: Exception) {
            return null
        }
        val source = (parsed as? JsonObject)?.str("thread_source")?.trim() ?: return null
        return when (source) {
            "", "user", "subagent" -> null
            else -> source
        }
    }

    /** axum `HeaderMap::get` 的大小写不敏感语义 + `HeaderValue::to_str` 后 trim。 */
    private fun headerValue(headers: Map<String, String>, name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.trim()

    private fun pointer(body: JsonObject, path: String): JsonElement? {
        var current: JsonElement = body
        for (segment in path.split('/')) {
            current = (current as? JsonObject)?.get(segment) ?: return null
        }
        return current
    }

    /**
     * Codex 是否明确标注了这次请求是标题生成（上游 `codex_title`）。四个来源依次看：
     * `x-openai-subagent`、body `client_metadata` 的 `x-codex-turn-metadata`、同名请求头、
     * 以及平铺的 `thread_source`（旧版客户端）。
     */
    private fun codexTitle(headers: Map<String, String>, body: JsonObject): Boolean {
        // ① 直接声明「这不是对话轮次，是 subagent 调用」。非标题 kind 时立即返回 false，
        //   不再落回后续判据。
        headerValue(headers, "x-openai-subagent")?.takeIf { it.isNotEmpty() }?.let { kind ->
            return isCodexTitleKind(kind)
        }
        // ② body 里的 client_metadata（Codex 的规范传输）。成员可能是 JSON 字符串，也可能已是对象。
        pointer(body, "client_metadata/x-codex-turn-metadata")?.let { metadata ->
            val text = if (metadata is JsonPrimitive && metadata.isString) metadata.content else metadata.toString()
            val source = threadSource(text)
            if (source != null) return isCodexTitleKind(source)
        }
        // ③ 头部投影的 turn metadata。
        headerValue(headers, "x-codex-turn-metadata")?.let { text ->
            val source = threadSource(text)
            if (source != null) return isCodexTitleKind(source)
        }
        // ④ 没有元数据时，退回 client_metadata 里平铺的 thread_source（旧版客户端）。
        (pointer(body, "client_metadata/thread_source") as? JsonPrimitive)
            ?.takeIf { it.isString }?.content?.trim()?.let { source ->
                if (source != "" && source != "user" && source != "subagent") {
                    return isCodexTitleKind(source)
                }
            }
        return false
    }

    /**
     * ZCode：system 提示词以固定首句开头、固定两条消息（system + 一段素材）、
     * 且必须带 user 素材；更多轮次说明这是正常对话。
     */
    private fun zcodeTitle(messages: JsonArray): Boolean {
        val system = roleText(messages, "system") ?: return false
        if (!normalized(system).trimStart().startsWith(ZCODE_TITLE_PREAMBLE)) return false
        if (messages.size > 2) return false
        return roleText(messages, "user") != null
    }

    /** Claude Code：user 消息以「Please write a 5-10 word title」开头（两种连字符）。 */
    private fun claudeTitle(messages: JsonArray): Boolean {
        val user = roleText(messages, "user") ?: return false
        val trimmed = normalized(user).trimStart()
        return CLAUDE_TITLE_PREFIXES.any { trimmed.startsWith(it) }
    }

    // ─────────────────── 压缩请求识别 ───────────────────

    /**
     * 只匹配当前请求末尾的完整模板，不搜索历史里的关键词（上游 `compact_routing::template_matches`）。
     * 公开给测试与调用方复用。
     */
    fun compactTemplateMatches(text: String): Boolean {
        val normalized = if (text.contains('\r')) text.replace("\r\n", "\n") else text
        val trimmed = normalized.trim()
        if (!trimmed.startsWith(ZCODE_PREAMBLE)) return false
        val rest = trimmed.substring(ZCODE_PREAMBLE.length)
        if (!rest.startsWith(ZCODE_TASK) || !rest.endsWith(ZCODE_TRAILER)) return false
        var remaining = rest
        for (marker in ZCODE_STRUCTURE) {
            val index = remaining.indexOf(marker)
            if (index < 0) return false
            remaining = remaining.substring(index + marker.length)
        }
        return true
    }

    /**
     * 判定这次请求是不是 ZCode 的会话压缩（上游 `compact_routing::client_for_request`）。
     *
     * @param compactSettings 当前压缩配置快照（配置解析失败时与上游一致：不拦、继续判）。
     * @return 命中返回 `zcode`，未命中返回 `null`。
     */
    fun compactClientForRequest(
        client: String,
        body: JsonObject,
        format: CompactRequestFormat,
        compactSettings: RoutesSnapshot<CompactRoutes>,
    ): String? {
        if (client != "ZCode") return null
        val config = compactSettings.settings.getOrNull()
        if (config != null && (!config.enabled || config.rules.isEmpty())) return null
        val messages = body.arr(if (format == CompactRequestFormat.RESPONSES) "input" else "messages") ?: return null
        val last = messages.lastOrNull() as? JsonObject ?: return null
        if (last.str("role") != "user") return null
        // 前文至少有一次助手响应；孤立粘贴模板不是已发生的会话压缩。
        val hasAssistant = messages.subList(0, messages.size - 1).any { message ->
            val obj = message as? JsonObject
            obj?.str("role") == "assistant" ||
                (format == CompactRequestFormat.RESPONSES && obj?.str("type") == "function_call")
        }
        if (!hasAssistant) return null
        val content = last["content"] ?: return null
        if (content is JsonPrimitive && content.isString) {
            return compactTemplateMatches(content.content)
                .takeIf { it }?.let { CompactRoutesConfig.CLIENT_ZCODE }
        }
        // 必须在协议翻译前读：Anthropic 的连续 user 会合并为内容块，翻成 Chat 后
        // 纯文本块会被拼成一个字符串。
        val parts = content as? JsonArray ?: return null
        val part = parts.lastOrNull() as? JsonObject ?: return null
        val textType = if (format == CompactRequestFormat.RESPONSES) "input_text" else "text"
        if (part.str("type") != textType) return null
        val text = part.str("text") ?: return null
        return compactTemplateMatches(text).takeIf { it }?.let { CompactRoutesConfig.CLIENT_ZCODE }
    }

    // ─────────────────── 改写痕迹 ───────────────────

    /** 写入改写痕迹字段（上游 `mark_routed`）：随请求体带到转发层取出后写进请求记录。 */
    fun markRouted(
        body: JsonObject,
        field: String,
        source: String,
        target: String,
        client: String,
    ): JsonObject = body.copyWith(
        field,
        jsonObject(
            "source" to jsonString(source),
            "target" to jsonString(target),
            "client" to jsonString(client),
        ),
    )

    /** 取出并移除改写痕迹字段（上游 `take_route`）：返回新请求体与痕迹值。 */
    fun takeRoute(body: JsonObject, field: String): Pair<JsonObject, JsonElement>? {
        val element = body[field] ?: return null
        return body.without(field) to element
    }
}
