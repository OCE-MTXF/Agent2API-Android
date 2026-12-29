package dev.agent2api.provider.wasm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/**
 * 纯数据模型 / 解析校验层：上游 v3.7.6 的插件 `wasm.json` 静态关键词替换声明
 * （`sanitize_rules`，`core/sanitize/rules.rs` + `core/plugin_host/wasm/manifest.rs:60,290-299`）
 * 以及关键词替换的全局开关 / 提供商范围（`config/sanitize_config.rs`）。
 *
 * 本文件只做：schema 解析、编译期校验与归一化、按全局开关和提供商给出“哪份规则集生效”的判定。
 * **不包含**出站请求改写引擎、内置词表、插件规则用户覆盖（`sanitizePluginOverrides`）与设置 UI。
 *
 * 与上游的已知差异（详见 `reports/team-sanitize-parser.md`）：
 * - 正则编译使用 JVM [Pattern]（回溯引擎），不是 Rust regex 的线性时间引擎；[Pattern] 没有
 *   `size_limit(1 MiB)`，超时/步数控制需由后续执行引擎负责。
 * - Java 接受而 Rust regex 拒绝的语法（前瞻/后顾/反向引用/原子组/条件组/占有量词）在
 *   [SanitizeRules.compilePluginRules] 中会被显式拒绝；Rust regex 支持而 Java 不支持的写法
 *   （例如 `(?mR:$)`、`\u{200b}`）会被 Java 编译报错拒绝，报错文案也来自 JVM。
 * - 字符长度按 Unicode 码点计（等价于 Rust `chars().count()`）；`trim` 按 Rust 的
 *   `char::is_whitespace` 空白集合实现（含 NBSP 等），避免 Kotlin 默认 trim 的偏差。
 * - 解析不校验整个 `wasm.json` 的其它字段；未知的顶层字段不会导致失败（交给现有清单解析）。
 */
open class SanitizeException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

/** 规则 schema 或编译校验失败；`message` 尽量沿用上游中文文案。 */
class SanitizeRuleException(message: String, cause: Throwable? = null) : SanitizeException(message, cause)

/** `matchType`：serde `rename_all = "lowercase"`，默认 `literal`。 */
enum class SanitizeMatchType(val wire: String) {
    LITERAL("literal"),
    REGEX("regex");

    companion object {
        fun fromWire(value: String): SanitizeMatchType? = entries.firstOrNull { it.wire == value }
    }
}

/** `roles`：serde `rename_all = "lowercase"`；枚举顺序即上游 `Ord` 的排序顺序。 */
enum class SanitizeRole(val wire: String) {
    SYSTEM("system"),
    DEVELOPER("developer"),
    USER("user"),
    ASSISTANT("assistant"),
    TOOL("tool"),
    FUNCTION("function");

    companion object {
        val ALL: List<SanitizeRole> = entries

        fun fromWire(value: String): SanitizeRole? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * 一条关键词替换规则，对应上游 `SanitizeRule`（`#[serde(rename_all = "camelCase", deny_unknown_fields)]`）。
 *
 * 字段默认值：`enabled = true`（缺省为 true）、`matchType = literal`、`replacement = ""`、
 * `repeat = false`、`roles = []`。`id` / `name` / `pattern` 在 JSON 中是必填字段。
 */
data class SanitizeRule(
    val id: String,
    val name: String,
    val enabled: Boolean = true,
    val matchType: SanitizeMatchType = SanitizeMatchType.LITERAL,
    val pattern: String,
    val replacement: String = "",
    val repeat: Boolean = false,
    val roles: List<SanitizeRole> = emptyList(),
) {
    /**
     * 上游 `SanitizeRule::applies_to(role, content)`：
     * - `roles` 为空 → 对任意角色、任意文本位点生效（沿用旧规则的全字段行为）；
     * - `roles` 非空 → 只对指定角色的消息正文（`content = true`）生效，
     *   `reasoning_content` / `tool_calls.function.arguments` 等辅助位点不生效。
     */
    fun appliesTo(role: SanitizeRole?, content: Boolean): Boolean =
        roles.isEmpty() || (content && role != null && roles.contains(role))
}

/** 编译后的单条规则；`regex == null` 表示字面量匹配。仅启用规则进入 [SanitizeRuleSet.activeRules]。 */
data class CompiledSanitizeRule(
    val rule: SanitizeRule,
    val regex: Pattern?,
)

/**
 * 校验、归一化并编译后的规则集（对应上游 `RuleSet`）。
 *
 * [entries]：全部规则（含 `enabled = false`），按声明顺序；`name` 已 trim，`roles` 已排序去重。
 * [activeRules]：仅 `enabled = true` 的规则，顺序不变；空即上游 `RuleSet::is_empty()`。
 */
class SanitizeRuleSet internal constructor(
    entries: List<SanitizeRule>,
    activeRules: List<CompiledSanitizeRule>,
) {
    val entries: List<SanitizeRule> = entries.toList()
    val activeRules: List<CompiledSanitizeRule> = activeRules.toList()

    /** 与上游 `RuleSet::is_empty()` 一致：没有任何启用规则时为 true。 */
    val isEmpty: Boolean get() = activeRules.isEmpty()

    val isActive: Boolean get() = activeRules.isNotEmpty()

    val activeEntries: List<SanitizeRule> get() = activeRules.map { it.rule }

    companion object {
        val EMPTY = SanitizeRuleSet(emptyList(), emptyList())
    }
}

/**
 * 关键词替换的全局开关与全局规则的提供商范围（`config/sanitize_config.rs`）。
 *
 * 语义对齐上游 `SanitizeSettings::{applies_to, effective_plugin_rules}`：
 * - 全局开关（配置键 `sanitizeBlacklistFingerprints`，缺省 true）关闭时，全局规则与插件规则都不生效；
 * - 全局规则只对 `sanitizeFingerprintProviders` 选中的提供商生效（默认仅 WorkBuddy 国内/国际版，
 *   显式空数组表示全部提供商）；
 * - 插件在 `wasm.json` 声明的规则只属于该插件自己的提供商，**不受**全局提供商范围过滤，
 *   但仍受全局开关控制。
 */
class SanitizePolicy(
    val enabled: Boolean = true,
    providers: List<String> = DEFAULT_PROVIDERS,
) {
    /** 归一化后的全局规则提供商范围（小写、去空白项、排序去重）；空列表表示全部提供商。 */
    val providers: List<String> = normalizeProviders(providers)

    /** 上游 `SanitizeSettings::applies_to`：开关开启且（范围为空或命中提供商，ASCII 忽略大小写）。 */
    fun appliesTo(providerId: String): Boolean =
        enabled && (providers.isEmpty() || providers.any { asciiEqualsIgnoreCase(it, providerId) })

    /** 某提供商当前生效的全局规则集；未启用 / 不在范围 / 无启用规则时返回 null。 */
    fun globalRulesFor(providerId: String, globalRules: SanitizeRuleSet): SanitizeRuleSet? =
        if (appliesTo(providerId) && !globalRules.isEmpty) globalRules else null

    /** 插件声明的规则集当前是否生效：只看全局开关与是否有启用规则，不看全局提供商范围。 */
    fun pluginRulesFor(pluginRules: SanitizeRuleSet): SanitizeRuleSet? =
        if (enabled && !pluginRules.isEmpty) pluginRules else null

    companion object {
        /** 全局开关（上游 `KEY_SANITIZE_FINGERPRINTS`，历史命名，不是规则列表）。 */
        const val KEY_ENABLED = "sanitizeBlacklistFingerprints"

        /** 全局关键词替换规则数组。 */
        const val KEY_RULES = "sanitizeFingerprintRules"

        /** 全局规则应用的提供商范围。 */
        const val KEY_PROVIDERS = "sanitizeFingerprintProviders"

        /** 用户对插件声明规则的删改覆盖记录（本模块不解析，见报告）。 */
        const val KEY_PLUGIN_OVERRIDES = "sanitizePluginOverrides"

        /** 上游 `MAX_SANITIZE_PROVIDERS`（`sanitize_config.rs:14`）。 */
        const val MAX_SANITIZE_PROVIDERS = 200

        /** 上游 `DEFAULT_SANITIZE_PROVIDERS`（`sanitize_config.rs:15`）。 */
        val DEFAULT_PROVIDERS: List<String> = listOf("workbuddy", "workbuddy-intl")

        /**
         * 按上游 `sanitize_config.rs::from_raw` 从配置原始对象读取开关与提供商范围：
         * - 开关缺失或不是布尔 → true；
         * - 提供商缺失 / 非数组 / null → 默认范围；
         * - 空数组 → 空列表（全部提供商）；
         * - 非空数组 → 过滤非字符串项，trim + ASCII 小写，去空项，排序去重；
         *   过滤后为空 → 回退默认范围。
         */
        fun fromRaw(raw: Map<String, JsonElement>): SanitizePolicy {
            val enabled = booleanOrNull(raw[KEY_ENABLED]) ?: true
            return SanitizePolicy(enabled, parseProvidersRaw(raw[KEY_PROVIDERS]))
        }

        /** 读取原始配置里的提供商范围（容错，语义见 [fromRaw]）。 */
        fun parseProvidersRaw(value: JsonElement?): List<String> {
            if (value !is JsonArray) return DEFAULT_PROVIDERS
            if (value.isEmpty()) return emptyList()
            val selected = value.mapNotNull { element ->
                val primitive = element as? JsonPrimitive
                if (primitive == null || !primitive.isString) null else primitive.content
            }.map { asciiLowercase(rustTrim(it)) }.filter { it.isNotEmpty() }.sorted().distinct()
            return selected.ifEmpty { DEFAULT_PROVIDERS }
        }

        /**
         * 严格解析 `PUT /api/sanitize` 的 `sanitizeFingerprintProviders`（上游 `api/sanitize.rs::parse_providers`）：
         * 必须是字符串数组、最多 200 项、每项经 trim + ASCII 小写后非空，排序去重。
         *
         * “是否为已知提供商”依赖宿主注册表与旧配置，纯层通过 [isKnownProvider] /
         * [previousProviders] 注入：未知且不在旧列表中时报 `未知的提供商：<id>`（与上游一致）。
         */
        fun parseProvidersStrict(
            value: JsonElement,
            isKnownProvider: (String) -> Boolean = { false },
            previousProviders: Collection<String> = emptyList(),
        ): Result<List<String>> {
            val items = value as? JsonArray
                ?: return Result.failure(SanitizeException("$KEY_PROVIDERS 必须是字符串数组"))
            if (items.size > MAX_SANITIZE_PROVIDERS) {
                return Result.failure(SanitizeException("应用提供商最多 $MAX_SANITIZE_PROVIDERS 个"))
            }
            val selected = ArrayList<String>(items.size)
            for (item in items) {
                val primitive = item as? JsonPrimitive
                if (primitive == null || !primitive.isString) {
                    return Result.failure(SanitizeException("应用提供商的元素必须是字符串"))
                }
                val id = asciiLowercase(rustTrim(primitive.content))
                if (id.isEmpty()) {
                    return Result.failure(SanitizeException("应用提供商 id 不能为空"))
                }
                if (!isKnownProvider(id) && !previousProviders.contains(id)) {
                    return Result.failure(SanitizeException("未知的提供商：$id"))
                }
                selected.add(id)
            }
            return Result.success(selected.sorted().distinct())
        }

        /**
         * 严格解析 `PUT /api/sanitize` 的全局开关（上游 `api/sanitize.rs::parse_patch` 第 80-87 行）：
         * 必须是 JSON 布尔 true/false；字符串 `"true"`、数字等一律拒绝。
         */
        fun parseToggleStrict(value: JsonElement): Result<Boolean> {
            val parsed = booleanOrNull(value)
                ?: return Result.failure(SanitizeException("$KEY_ENABLED 必须是 true 或 false"))
            return Result.success(parsed)
        }
    }
}

/**
 * 上游 `sanitize_rules` 的解析与编译校验。
 *
 * 调用顺序对齐上游 `manifest.rs::read_bytes`：
 * 1. [parseDeclared]：解析 `wasm.json` 里的 `sanitize_rules`（字段缺失 → 空列表；规则对象严格校验字段）。
 * 2. [compilePluginRules]：按插件上限校验、归一化并编译（上限 32 条 / pattern 1024 / replacement 1024）。
 * 3. [parseManifest]：把两步合起来，并套用上游对外错误文案：
 *    schema 错误 → `Wasm 权限清单格式无效`；编译错误 → `Wasm 关键词替换规则声明无效：<原因>`。
 */
object SanitizeRules {
    /** 全局规则上限（`MAX_RULES`）。 */
    const val MAX_RULES = 200

    /** 规则名称最大字符数（Unicode 码点，`MAX_NAME_CHARS`）。 */
    const val MAX_NAME_CHARS = 128

    /** 全局规则 pattern 最大字符数（`MAX_PATTERN_CHARS`）。 */
    const val MAX_PATTERN_CHARS = 4096

    /** 全局规则 replacement 最大字符数（`MAX_REPLACEMENT_CHARS`）。 */
    const val MAX_REPLACEMENT_CHARS = 4096

    /** 单插件最多规则数（`MAX_PLUGIN_RULES`）。 */
    const val MAX_PLUGIN_RULES = 32

    /** 插件规则 pattern 最大字符数（`MAX_PLUGIN_PATTERN_CHARS`）。 */
    const val MAX_PLUGIN_PATTERN_CHARS = 1024

    /** 插件规则 replacement 最大字符数（`MAX_PLUGIN_REPLACEMENT_CHARS`）。 */
    const val MAX_PLUGIN_REPLACEMENT_CHARS = 1024

    /** `wasm.json` 字段名。 */
    const val MANIFEST_FIELD = "sanitize_rules"

    private val RULE_FIELDS = setOf("id", "name", "enabled", "matchType", "pattern", "replacement", "repeat", "roles")

    private data class Limits(
        val maxRules: Int,
        val maxPatternChars: Int,
        val maxReplacementChars: Int,
    )

    private val PLUGIN_LIMITS = Limits(MAX_PLUGIN_RULES, MAX_PLUGIN_PATTERN_CHARS, MAX_PLUGIN_REPLACEMENT_CHARS)
    private val GLOBAL_LIMITS = Limits(MAX_RULES, MAX_PATTERN_CHARS, MAX_REPLACEMENT_CHARS)

    /**
     * 仅按 schema 解析 `wasm.json` 的 `sanitize_rules`，不做长度/重复/正则等编译校验（由 [compilePluginRules] 做）。
     *
     * - 字段缺失 → 空列表（上游 `#[serde(default)]`）。
     * - `null` / 非数组 → 失败（serde 对 `Vec<T>` 不接受 null）。
     * - 规则对象：未知字段（`deny_unknown_fields`）、缺失 `id`/`name`/`pattern`、类型不符、未知
     *   `matchType` 或 `roles` 元素都会失败；失败信息带 `第 N 条替换规则` 定位。
     */
    fun parseDeclared(manifest: JsonObject): Result<List<SanitizeRule>> {
        val value = manifest[MANIFEST_FIELD] ?: return Result.success(emptyList())
        if (value !is JsonArray) {
            return Result.failure(SanitizeRuleException("$MANIFEST_FIELD 必须是数组"))
        }
        return try {
            Result.success(value.mapIndexed { index, element -> parseRule(element, index) })
        } catch (error: SanitizeRuleException) {
            Result.failure(error)
        }
    }

    /** 按插件上限（32 / 1024 / 1024）校验、归一化并编译。 */
    fun compilePluginRules(entries: List<SanitizeRule>): Result<SanitizeRuleSet> =
        compileWithLimits(entries, PLUGIN_LIMITS)

    /** 按全局上限（200 / 4096 / 4096）校验、归一化并编译（供全局规则表使用）。 */
    fun compileGlobalRules(entries: List<SanitizeRule>): Result<SanitizeRuleSet> =
        compileWithLimits(entries, GLOBAL_LIMITS)

    /**
     * 一步完成 `wasm.json` 的 `sanitize_rules` 解析 + 编译，错误文案与上游 `manifest.rs::read_bytes`
     * 对齐：schema 失败为 `Wasm 权限清单格式无效`，编译失败为
     * `Wasm 关键词替换规则声明无效：<compile error>`。原始细节保留在异常 `cause` 中。
     */
    fun parseManifest(manifest: JsonObject): Result<SanitizeRuleSet> {
        val declared = parseDeclared(manifest).getOrElse { error ->
            return Result.failure(SanitizeRuleException("Wasm 权限清单格式无效", error))
        }
        return compilePluginRules(declared).fold(
            onSuccess = { Result.success(it) },
            onFailure = { error ->
                Result.failure(
                    SanitizeRuleException("Wasm 关键词替换规则声明无效：${error.message ?: ""}", error),
                )
            },
        )
    }

    private fun parseRule(element: JsonElement, index: Int): SanitizeRule {
        val prefix = "第 ${index + 1} 条替换规则"
        val obj = element as? JsonObject
            ?: throw SanitizeRuleException("${prefix}格式无效：必须是对象")
        for (key in obj.keys) {
            if (key !in RULE_FIELDS) {
                throw SanitizeRuleException("${prefix}格式无效：未知字段 $key")
            }
        }
        val id = obj.requiredString("id", prefix)
        val name = obj.requiredString("name", prefix)
        val pattern = obj.requiredString("pattern", prefix)
        val enabled = obj.optionalBoolean("enabled", true, prefix)
        val matchType = when (val raw = obj.optionalString("matchType", prefix)) {
            null -> SanitizeMatchType.LITERAL
            else -> SanitizeMatchType.fromWire(raw)
                ?: throw SanitizeRuleException("${prefix}的 matchType 必须是 literal 或 regex")
        }
        val replacement = obj.optionalString("replacement", prefix) ?: ""
        val repeat = obj.optionalBoolean("repeat", false, prefix)
        val roles = parseRoles(obj["roles"], prefix)
        return SanitizeRule(
            id = id,
            name = name,
            enabled = enabled,
            matchType = matchType,
            pattern = pattern,
            replacement = replacement,
            repeat = repeat,
            roles = roles,
        )
    }

    private fun parseRoles(element: JsonElement?, prefix: String): List<SanitizeRole> {
        if (element == null) return emptyList()
        val array = element as? JsonArray
            ?: throw SanitizeRuleException("${prefix}的 roles 必须是字符串数组")
        return array.map { item ->
            val primitive = item as? JsonPrimitive
            if (primitive == null || !primitive.isString) {
                throw SanitizeRuleException("${prefix}的 roles 必须是字符串数组")
            }
            SanitizeRole.fromWire(primitive.content)
                ?: throw SanitizeRuleException("${prefix}的 roles 包含未知角色：${primitive.content}")
        }
    }

    private fun JsonObject.requiredString(key: String, prefix: String): String {
        val value = this[key] ?: throw SanitizeRuleException("${prefix}缺少必填字段 $key")
        val primitive = value as? JsonPrimitive
        if (primitive == null || !primitive.isString) {
            throw SanitizeRuleException("${prefix}的 $key 必须是字符串")
        }
        return primitive.content
    }

    private fun JsonObject.optionalString(key: String, prefix: String): String? {
        val value = this[key] ?: return null
        val primitive = value as? JsonPrimitive
        if (primitive == null || !primitive.isString) {
            throw SanitizeRuleException("${prefix}的 $key 必须是字符串")
        }
        return primitive.content
    }

    private fun JsonObject.optionalBoolean(key: String, default: Boolean, prefix: String): Boolean {
        val value = this[key] ?: return default
        val primitive = value as? JsonPrimitive
        if (primitive == null || primitive.isString) {
            throw SanitizeRuleException("${prefix}的 $key 必须是布尔值")
        }
        return primitive.booleanOrNull ?: throw SanitizeRuleException("${prefix}的 $key 必须是布尔值")
    }

    private fun compileWithLimits(entries: List<SanitizeRule>, limits: Limits): Result<SanitizeRuleSet> {
        if (entries.size > limits.maxRules) {
            return Result.failure(SanitizeRuleException("替换规则最多 ${limits.maxRules} 条"))
        }
        val ids = HashSet<String>(entries.size)
        val normalizedEntries = ArrayList<SanitizeRule>(entries.size)
        val activeRules = ArrayList<CompiledSanitizeRule>(entries.size)
        for ((index, rule) in entries.withIndex()) {
            val prefix = "第 ${index + 1} 条替换规则"
            if (rule.id.isEmpty() || rule.id.length > MAX_ID_CHARS || rule.id.any { !isIdChar(it) }) {
                return Result.failure(
                    SanitizeRuleException("${prefix}的 id 必须是 1–64 位字母、数字、连字符或下划线"),
                )
            }
            if (!ids.add(rule.id)) {
                return Result.failure(SanitizeRuleException("替换规则 id 重复：${rule.id}"))
            }
            val trimmedName = rustTrim(rule.name)
            if (trimmedName.isEmpty() || codePointCount(trimmedName) > MAX_NAME_CHARS) {
                return Result.failure(
                    SanitizeRuleException("${prefix}的名称必须是 1–$MAX_NAME_CHARS 个字符"),
                )
            }
            if (rustTrim(rule.pattern).isEmpty() || codePointCount(rule.pattern) > limits.maxPatternChars) {
                return Result.failure(
                    SanitizeRuleException(
                        "${prefix}的匹配内容不能为空，且最多 ${limits.maxPatternChars} 个字符",
                    ),
                )
            }
            if (codePointCount(rule.replacement) > limits.maxReplacementChars) {
                return Result.failure(
                    SanitizeRuleException("${prefix}的替换内容最多 ${limits.maxReplacementChars} 个字符"),
                )
            }
            val sortedRoles = rule.roles.sorted().distinct()
            // 重复执行只允许删除，否则规则可能不断扩张文本而无法收敛（上游 rules.rs:164-168）。
            if (rule.repeat && (rule.matchType != SanitizeMatchType.REGEX || rule.replacement.isNotEmpty())) {
                return Result.failure(
                    SanitizeRuleException("${prefix}只有正则删除规则可以启用重复清理"),
                )
            }
            val regex: Pattern? = when (rule.matchType) {
                SanitizeMatchType.LITERAL -> null
                SanitizeMatchType.REGEX -> {
                    unsupportedRustConstruct(rule.pattern)?.let { feature ->
                        return Result.failure(
                            SanitizeRuleException(
                                "${prefix}的正则表达式无效：不支持的语法（$feature）",
                            ),
                        )
                    }
                    try {
                        Pattern.compile(rule.pattern)
                    } catch (error: PatternSyntaxException) {
                        return Result.failure(
                            SanitizeRuleException(
                                "${prefix}的正则表达式无效：${error.description ?: "语法错误"}",
                                error,
                            ),
                        )
                    } catch (error: StackOverflowError) {
                        return Result.failure(
                            SanitizeRuleException("${prefix}的正则表达式无效：正则嵌套过深", error),
                        )
                    }
                }
            }
            val normalized = rule.copy(name = trimmedName, roles = sortedRoles)
            normalizedEntries.add(normalized)
            // 与上游一致：禁用规则同样要过正则编译，只是不进入 compiled()。
            if (normalized.enabled) {
                activeRules.add(CompiledSanitizeRule(normalized, regex))
            }
        }
        return Result.success(SanitizeRuleSet(normalizedEntries, activeRules))
    }

    private const val MAX_ID_CHARS = 64

    private fun isIdChar(ch: Char): Boolean =
        ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' || ch == '_'

    /**
     * 拒绝 JVM 接受但 Rust regex 不支持的构造，避免 Android 放行上游会拒绝的插件清单。
     * 覆盖：前瞻 `(?=`/`(?!`、后顾 `(?<=`/`(?<!`、原子组 `(?>`、条件组 `(?(`、
     * 反向引用/八进制 `\0`–`\9`、Java 专有转义（`\R`/`\h`/`\k`/`\p{java*}`/`\Q…\E` 等）。
     * 字符类按嵌套深度扫描；Rust 合法但 Java 解读不同的 stacked quantifier（如 `a++`）不拒绝。
     * Rust 支持但 JVM 不支持的写法仍由 [Pattern.compile] 拒绝（见 KDoc 差异说明）。
     */
    private fun unsupportedRustConstruct(pattern: String): String? {
        var i = 0
        var classDepth = 0
        while (i < pattern.length) {
            val ch = pattern[i]
            if (ch == '\\') {
                if (i + 1 >= pattern.length) return null
                val next = pattern[i + 1]
                if (next in '0'..'9') return "反向引用"
                if (next in "RhHVXGZkQEeNc") return "不支持的正则转义"
                if ((next == 'p' || next == 'P') && pattern.startsWith("{java", i + 2)) {
                    return "不支持的 Unicode 属性"
                }
                i += 2
                continue
            }
            if (classDepth > 0) {
                if (ch == '[') {
                    classDepth++
                    i++
                    if (i < pattern.length && pattern[i] == '^') i++
                    if (i < pattern.length && pattern[i] == ']') i++
                    continue
                }
                if (ch == ']') classDepth--
                i++
                continue
            }
            if (ch == '[') {
                classDepth = 1
                i++
                if (i < pattern.length && pattern[i] == '^') i++
                // Java 允许字符类首字符直接是 ] 字面量。
                if (i < pattern.length && pattern[i] == ']') i++
                continue
            }
            if (ch == '(' && i + 1 < pattern.length && pattern[i + 1] == '?') {
                val rest = pattern.substring(i + 2)
                when {
                    rest.startsWith("<=") || rest.startsWith("<!") -> return "后顾"
                    rest.startsWith("=") || rest.startsWith("!") -> return "前瞻"
                    rest.startsWith(">") -> return "原子组"
                    rest.startsWith("(") -> return "条件组"
                }
            }
            i++
        }
        return null
    }
}

// ---------------------------------------------------------------------------
// Unicode / ASCII 辅助：对齐 Rust 的 trim、ASCII 小写与 chars().count()。
// ---------------------------------------------------------------------------

private fun codePointCount(text: String): Int = text.codePointCount(0, text.length)

/** Rust `char::is_whitespace`（Unicode White_Space 属性）。 */
private fun isRustWhitespace(ch: Char): Boolean = when (ch) {
    in '\u0009'..'\u000D', '\u0020', '\u0085', '\u00A0', '\u1680',
    in '\u2000'..'\u200A', '\u2028', '\u2029', '\u202F', '\u205F', '\u3000' -> true
    else -> false
}

private fun rustTrim(text: String): String = text.trim(::isRustWhitespace)

private fun asciiLowercase(text: String): String {
    val chars = CharArray(text.length)
    for (i in text.indices) {
        val ch = text[i]
        chars[i] = if (ch in 'A'..'Z') (ch.code + 32).toChar() else ch
    }
    return String(chars)
}

private fun asciiEqualsIgnoreCase(left: String, right: String): Boolean {
    if (left.length != right.length) return false
    for (i in left.indices) {
        val a = left[i]
        val b = right[i]
        val lowerA = if (a in 'A'..'Z') (a.code + 32).toChar() else a
        val lowerB = if (b in 'A'..'Z') (b.code + 32).toChar() else b
        if (lowerA != lowerB) return false
    }
    return true
}

private fun normalizeProviders(providers: List<String>): List<String> {
    val selected = providers.map { asciiLowercase(rustTrim(it)) }.filter { it.isNotEmpty() }
    if (selected.isEmpty()) {
        // 显式空数组 = 全部提供商；非空但全是空白项时回退默认范围（上游 from_raw）。
        return if (providers.isEmpty()) emptyList() else SanitizePolicy.DEFAULT_PROVIDERS
    }
    return selected.sorted().distinct()
}

private fun booleanOrNull(element: JsonElement?): Boolean? {
    val primitive = element as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    return primitive.booleanOrNull
}
