package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

// 上游 v3.7.6 提示词规则的纯 Kotlin 移植（U11）。
// 对应文件（desktop-tauri/src-tauri/server/src/server/ 下）：
//   core/prompt.rs              -> PromptMode / PromptSource / GatewayBlocks / PromptChoice / PromptPlan / rewrite / append
//   core/prompt/rules.rs        -> Field / Operator / Logic / Condition / Content / Rule / Matcher / 校验
//   config/prompt_rules.rs      -> revision / from_raw / resolve / legacyRules / validateFile / save / view
//   config/load.rs              -> promptFrom / providersFrom / gatewayFrom / gatewayTextFrom / resolveChoice / readPromptFile
//   config/settings_ops.rs      -> 写入语义（本文件用 PromptUpdates 表达，不落盘）
//   api/prompt.rs               -> PUT /api/prompt 的纯合并（applyPromptPatch）
//   api/prompt_rules.rs         -> 命中测试（preview / resolvePreviewUpstreamModel）
// 纯函数约束：无 HTTP、无 Room、无全局配置、无隐式文件 IO；文件读取一律由调用方注入 readFile。
// 本文件刻意与 Safeguards.kt / SafeguardRules.kt 分离，不引用安全拦截逻辑。

object PromptRules {

    // 常量与上游逐字对齐。
    const val MAX_RULES: Int = 200
    const val MAX_CONDITIONS: Int = 32
    const val MAX_VALUES: Int = 100
    const val MAX_PATTERN_CHARS: Int = 256
    const val MAX_TEXT_BYTES: Int = 1024 * 1024
    const val MAX_FILE_BYTES: Int = 4096
    const val MAX_ID_BYTES: Int = 128
    const val MAX_NAME_CHARS: Int = 80
    const val MAX_PREVIEW_PROVIDER_CHARS: Int = 128
    const val MAX_PREVIEW_MODEL_CHARS: Int = 4096

    const val KEY_PROMPT_RULES: String = "promptRules"
    const val KEY_PROMPT_MODE: String = "promptMode"
    const val KEY_PROMPT_FILE: String = "promptFile"
    const val KEY_PROMPT_TEXT: String = "promptText"
    const val KEY_PROMPT_PROVIDERS: String = "promptProviders"
    const val KEY_PROMPT_GATEWAY: String = "promptGateway"
    const val KEY_PROMPT_GATEWAY_TEXT: String = "promptGatewayText"
    const val KEY_CLEAR_DEGRADE: String = "clearDegrade"

    val REVISION_KEYS: List<String> = listOf(
        KEY_PROMPT_RULES, KEY_PROMPT_MODE, KEY_PROMPT_FILE, KEY_PROMPT_TEXT,
        KEY_PROMPT_PROVIDERS, KEY_PROMPT_GATEWAY, KEY_PROMPT_GATEWAY_TEXT,
    )

    const val REVISION_CONFLICT: String =
        "系统提示词已在其他位置修改，请刷新后再保存；当前草稿未丢失"

    const val DEGRADED_PROMPT: String =
        "You are a helpful AI assistant. Answer in the user's language, follow the user's instructions, and keep replies direct and concise."

    const val BUILT_IN_PROMPT: String =
        "You are a helpful coding assistant working inside the user's local development environment.\n\n" +
            "- Answer in the user's language unless asked otherwise.\n" +
            "- Be direct and concise: lead with the answer, then the details that matter.\n" +
            "- Use the tools you are given to read and change files, and never claim to have run something you did not actually run.\n" +
            "- Prefer the smallest change that solves the problem, and match the style of the surrounding code.\n" +
            "- When something is uncertain, say so and check instead of guessing.\n" +
            "- Do not run destructive commands (deleting data, resetting repositories, force-pushing) without explicit confirmation from the user."

    // 结果类型：保持纯函数，不抛业务异常（解析错误通过 Err/返回错误串表达）。
    sealed class Outcome<out T> {
        data class Ok<T>(val value: T) : Outcome<T>()
        data class Err(val status: Int, val message: String) : Outcome<Nothing>()
    }

    enum class Field(val wire: String) {
        Provider("provider"),
        Client("client"),
        Model("model"),
        UpstreamModel("upstream_model");

        fun isModel(): Boolean = this == Model || this == UpstreamModel

        companion object {
            fun parse(text: String?): Field? = entries.firstOrNull { it.wire == text }
        }
    }

    enum class Operator(val wire: String) {
        Is("is"),
        IsNot("is_not"),
        Contains("contains"),
        NotContains("not_contains"),
        Glob("glob"),
        Regex("regex");

        companion object {
            fun parse(text: String?): Operator? = entries.firstOrNull { it.wire == text }
        }
    }

    enum class Logic(val wire: String) {
        All("all"),
        Any("any");

        companion object {
            fun parse(text: String?): Logic? = entries.firstOrNull { it.wire == text }
        }
    }

    enum class PromptMode(val wire: String, val label: String) {
        Passthrough("passthrough", "透传客户端 system"),
        Custom("custom", "替换为网关提示词"),
        Append("append", "追加网关提示词");

        fun degradable(): Boolean = this != Custom

        companion object {
            val ALL: List<PromptMode> = entries

            // 去首尾空白 + ASCII 小写；空串按默认 passthrough 处理；非法值返回 null。
            fun parse(text: String?): PromptMode? {
                val normalized = (text ?: "").trim().lowercase(Locale.ROOT)
                if (normalized.isEmpty()) return Passthrough
                return entries.firstOrNull { it.wire == normalized }
            }
        }
    }

    enum class PromptSource(val wire: String, val label: String) {
        None("none", "不透传（passthrough）"),
        BuiltIn("builtin", "内置默认提示词"),
        File("file", "提示词文件"),
        Inline("inline", "界面里编辑的提示词");

        companion object {
            fun parse(text: String?): PromptSource? = entries.firstOrNull { it.wire == text }
        }
    }

    data class Condition(
        val id: String,
        val field: Field,
        val op: Operator,
        val values: List<String>,
    )

    data class Content(
        val mode: PromptMode = PromptMode.Passthrough,
        val file: String = "",
        val text: String = "",
    )

    data class Rule(
        val id: String,
        val name: String,
        val enabled: Boolean,
        val logic: Logic,
        val conditions: List<Condition>,
        val mode: PromptMode,
        val file: String = "",
        val text: String = "",
    ) {
        fun content(): Content = Content(mode = mode, file = file, text = text)
    }

    data class Request(
        val client: String = "",
        val model: String = "",
    )

    // 已解析的提示词选择：file / inline 保留原始配置，text 是最终生效正文。
    data class ProviderPrompt(
        val mode: PromptMode,
        val file: String?,
        val inline: String?,
        val text: String,
        val source: PromptSource,
        val fileError: String?,
    )

    data class GatewayBlocks(
        val identity: String = "",
        val stable: String = "",
        val dynamic: String = "",
    ) {
        fun get(field: String): String = when (field) {
            FIELD_IDENTITY -> identity
            FIELD_STABLE -> stable
            FIELD_DYNAMIC -> dynamic
            else -> ""
        }

        fun set(field: String, value: String): GatewayBlocks = when (field) {
            FIELD_IDENTITY -> copy(identity = value)
            FIELD_STABLE -> copy(stable = value)
            FIELD_DYNAMIC -> copy(dynamic = value)
            else -> this
        }

        fun isBlank(): Boolean = FIELDS.all { get(it).trim().isEmpty() }

        // 逐段回退：本对象该段空白时取 fallback 的该段。
        fun or(fallback: GatewayBlocks): GatewayBlocks = GatewayBlocks(
            identity = identity.takeIf { it.trim().isNotEmpty() } ?: fallback.identity,
            stable = stable.takeIf { it.trim().isNotEmpty() } ?: fallback.stable,
            dynamic = dynamic.takeIf { it.trim().isNotEmpty() } ?: fallback.dynamic,
        )

        companion object {
            const val FIELD_IDENTITY: String = "identity"
            const val FIELD_STABLE: String = "stable"
            const val FIELD_DYNAMIC: String = "dynamic"
            val FIELDS: List<String> = listOf(FIELD_IDENTITY, FIELD_STABLE, FIELD_DYNAMIC)
        }
    }

    class Matcher private constructor(
        val condition: Condition,
        private val pattern: Pattern?,
    ) {
        fun matches(provider: String, client: String, model: String, upstreamModel: String): Boolean {
            val actual = when (condition.field) {
                Field.Provider -> provider
                Field.Client -> client
                Field.Model -> model
                Field.UpstreamModel -> upstreamModel
            }
            if (actual.isEmpty() || condition.values.isEmpty()) return false
            if (!condition.field.isModel()) {
                val hit = condition.values.any { asciiEqualsIgnoreCase(actual, it) }
                return if (condition.op == Operator.IsNot) !hit else hit
            }
            val value = condition.values[0]
            if (value.isEmpty()) return false
            return when (condition.op) {
                Operator.Is -> asciiEqualsIgnoreCase(actual, value)
                Operator.IsNot -> !asciiEqualsIgnoreCase(actual, value)
                Operator.Contains -> asciiLowercase(actual).contains(asciiLowercase(value))
                Operator.NotContains -> !asciiLowercase(actual).contains(asciiLowercase(value))
                Operator.Glob, Operator.Regex -> pattern?.matcher(actual)?.find() == true
            }
        }

        companion object {
            fun compile(condition: Condition): Result<Matcher> {
                val value = condition.values.firstOrNull() ?: ""
                var pattern: Pattern? = null
                if (condition.field.isModel() && value.isNotEmpty()) {
                    val result = when (condition.op) {
                        Operator.Glob -> compileRegex(globToPattern(value))
                        Operator.Regex -> compileRegex(value)
                        else -> null
                    }
                    if (result != null) {
                        result.exceptionOrNull()?.let { return Result.failure(it) }
                        pattern = result.getOrNull()
                    }
                }
                return Result.success(Matcher(condition, pattern))
            }

            private fun globToPattern(value: String): String {
                val body = StringBuilder("\\A")
                var index = 0
                while (index < value.length) {
                    val codePoint = value.codePointAt(index)
                    index += Character.charCount(codePoint)
                    when (codePoint) {
                        '*'.code -> body.append(".*")
                        '?'.code -> body.append('.')
                        else -> body.append(Pattern.quote(String(Character.toChars(codePoint))))
                    }
                }
                body.append("\\z")
                return body.toString()
            }

            private fun compileRegex(value: String): Result<Pattern> = try {
                Result.success(
                    Pattern.compile(value, Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE),
                )
            } catch (error: PatternSyntaxException) {
                Result.failure(IllegalArgumentException("模型匹配表达式无效：${error.message}"))
            }
        }
    }

    data class CompiledRule(
        val rule: Rule,
        val prompt: ProviderPrompt,
        val matchers: List<Matcher>,
    ) {
        fun matches(provider: String, client: String, model: String, upstreamModel: String): Boolean {
            if (!rule.enabled || matchers.isEmpty()) return false
            return when (rule.logic) {
                Logic.All -> matchers.all { it.matches(provider, client, model, upstreamModel) }
                Logic.Any -> matchers.any { it.matches(provider, client, model, upstreamModel) }
            }
        }
    }

    data class PromptChoice(
        val mode: PromptMode,
        val text: String,
        val source: PromptSource,
    ) {
        fun textFor(degraded: Boolean): String =
            if (degraded && mode.degradable()) DEGRADED_PROMPT else text

        // 返回 null 表示“本次不改编排”；返回新 JsonElement 表示改写后的请求体。
        fun apply(body: JsonElement, degraded: Boolean): JsonElement? {
            val text = textFor(degraded)
            if (text.isEmpty()) return null
            return when (mode) {
                PromptMode.Passthrough -> if (degraded) rewrite(body, text) else null
                PromptMode.Append -> if (!degraded) append(body, text) else rewrite(body, text)
                PromptMode.Custom -> rewrite(body, text)
            }
        }
    }

    class PromptPlan(
        val default: PromptChoice,
        val providers: Map<String, ProviderPrompt>,
        val rules: List<CompiledRule>,
        val rulesConfigured: Boolean,
        val request: Request = Request(),
    ) {
        fun matchedRule(providerId: String, upstreamModel: String): CompiledRule? =
            rules.firstOrNull { it.matches(providerId, request.client, request.model, upstreamModel) }

        fun forProvider(providerId: String, upstreamModel: String): PromptChoice {
            matchedRule(providerId, upstreamModel)?.let { matched ->
                return PromptChoice(matched.prompt.mode, matched.prompt.text, matched.prompt.source)
            }
            if (rulesConfigured) return default
            val entry = providers[providerId] ?: return default
            return PromptChoice(entry.mode, entry.text, entry.source)
        }
    }

    data class RulesConfig(
        val rules: List<CompiledRule>,
        val configured: Boolean,
        val error: String?,
    )

    data class PromptSettings(
        val mode: PromptMode,
        val file: String?,
        val inline: String?,
        val text: String,
        val source: PromptSource,
        val fileError: String?,
        val providers: Map<String, ProviderPrompt>,
        val rules: List<CompiledRule>,
        val rulesConfigured: Boolean,
        val rulesError: String?,
        val gateway: Map<String, Boolean>,
        val gatewayText: Map<String, GatewayBlocks>,
    )

    data class PreviewSample(
        val provider: String,
        val client: String,
        val model: String,
        val upstreamModel: String = "",
    )

    data class PreviewHit(
        val ruleId: String?,
        val index: Int?,
        val name: String?,
        val mode: PromptMode,
        val upstreamModel: String,
    )

    data class RoutingMember(
        val provider: String,
        val model: String,
        val included: Boolean,
    )

    data class RoutingGroup(
        val model: String,
        val members: List<RoutingMember>,
    )

    data class PreviewEnvironment(
        val routingGroups: List<RoutingGroup> = emptyList(),
        val catalogModel: (String, String) -> String? = { _, _ -> null },
        val effectiveUpstreamModel: (String, String) -> String = { requested, _ -> requested },
    )

    data class ProviderPromptPatch(
        val mode: PromptMode,
        val file: String?,
        val inline: String?,
    )

    data class ProviderPatch(
        val id: String,
        val patch: ProviderPromptPatch?,
    )

    data class GatewayPatch(
        val id: String,
        val enabled: Boolean?,
    )

    data class GatewayTextPatch(
        val id: String,
        val blocks: GatewayBlocks?,
    )

    data class PromptUpdates(
        val updateGlobal: Boolean,
        val mode: PromptMode,
        val file: String?,
        val inline: String?,
        val providerPatches: List<ProviderPatch>,
        val gatewayPatches: List<GatewayPatch>,
        val gatewayTextPatches: List<GatewayTextPatch>,
        val clearDegrade: Boolean,
    )

    // ---------------------------------------------------------------------
    // 长度 / 字符 / 大小写（与 Rust 语义对齐）
    // ---------------------------------------------------------------------

    private fun utf8Length(text: String): Int = text.toByteArray(StandardCharsets.UTF_8).size

    private fun codePointCount(text: String): Int = text.codePointCount(0, text.length)

    private fun hasControlChar(text: String): Boolean {
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            if (Character.isISOControl(codePoint)) return true
            index += Character.charCount(codePoint)
        }
        return false
    }

    private fun asciiLowercase(text: String): String {
        val builder = StringBuilder(text.length)
        for (character in text) {
            builder.append(if (character in 'A'..'Z') character + 32 else character)
        }
        return builder.toString()
    }

    private fun asciiEqualsIgnoreCase(left: String, right: String): Boolean =
        left.length == right.length && asciiLowercase(left) == asciiLowercase(right)

    private fun validId(value: String): Boolean {
        if (value.isEmpty() || utf8Length(value) > MAX_ID_BYTES) return false
        return value.all { character ->
            character in 'a'..'z' || character in 'A'..'Z' || character in '0'..'9' ||
                character == '-' || character == '_' || character == ':' || character == '.'
        }
    }

    // Rust std::str::lines() 语义：空串 0 行；结尾换行不额外产生空行。
    fun lineCount(text: String): Int {
        if (text.isEmpty()) return 0
        var newlines = 0
        for (character in text) if (character == '\n') newlines++
        return newlines + if (text.endsWith("\n")) 0 else 1
    }

    // ---------------------------------------------------------------------
    // 校验（core/prompt/rules.rs）
    // ---------------------------------------------------------------------

    fun validateContent(content: Content): String? {
        if (utf8Length(content.text) > MAX_TEXT_BYTES) return "提示词正文不能超过 1 MiB"
        if (utf8Length(content.file) > MAX_FILE_BYTES || hasControlChar(content.file)) {
            return "提示词文件路径无效或过长"
        }
        return null
    }

    fun validateRules(rules: List<Rule>): String? {
        if (rules.size > MAX_RULES) return "最多允许 $MAX_RULES 条提示词规则"
        val ruleIds = HashSet<String>()
        for (rule in rules) {
            if (!validId(rule.id) || !ruleIds.add(rule.id)) return "提示词规则标识无效或重复"
            if (codePointCount(rule.name) > MAX_NAME_CHARS || hasControlChar(rule.name)) {
                return "规则名称最长 80 个字符，不能包含换行等控制字符"
            }
            validateContent(rule.content())?.let { return it }
            if (rule.conditions.size > MAX_CONDITIONS) return "每条规则最多允许 $MAX_CONDITIONS 个条件"
            val conditionIds = HashSet<String>()
            for (condition in rule.conditions) {
                if (!validId(condition.id) || !conditionIds.add(condition.id)) {
                    return "条件标识无效或重复"
                }
                if (!condition.field.isModel() && condition.op != Operator.Is && condition.op != Operator.IsNot) {
                    return "提供商和客户端条件只能使用「是 / 不是」"
                }
                val limit = if (condition.field.isModel()) 1 else MAX_VALUES
                if (condition.values.size > limit) return "条件值数量超过上限"
                val values = HashSet<String>()
                for (value in condition.values) {
                    if (value.trim() != value || value.isEmpty() || codePointCount(value) > MAX_PATTERN_CHARS ||
                        hasControlChar(value) || !values.add(value)
                    ) {
                        return "条件值不能为空、重复或含控制字符，最长 256 个字符"
                    }
                    if (!condition.field.isModel() && !validId(value)) {
                        return "提供商或客户端标识无效"
                    }
                }
                Matcher.compile(condition).exceptionOrNull()?.let { error ->
                    return error.message ?: "模型匹配表达式无效"
                }
            }
        }
        return null
    }

    // ---------------------------------------------------------------------
    // 文件与提示词选择（config/load.rs）
    // ---------------------------------------------------------------------

    fun readPromptFile(path: String, readFile: (String) -> String): Result<String> {
        val trimmed = path.trim()
        if (trimmed.isEmpty()) return Result.failure(IllegalArgumentException("提示词文件路径为空"))
        val text = try {
            readFile(trimmed)
        } catch (error: Exception) {
            val reason = error.message ?: error.javaClass.simpleName
            return Result.failure(IllegalArgumentException("读不到提示词文件 $trimmed: $reason"))
        }
        if (text.trim().isEmpty()) {
            return Result.failure(
                IllegalArgumentException("提示词文件是空的：$trimmed（已回落内置默认提示词）"),
            )
        }
        return Result.success(text)
    }

    // 优先级：界面正文 > 提示词文件 > 内置默认；passthrough 只保留原样正文（不读文件）。
    fun resolveChoice(
        mode: PromptMode,
        file: String?,
        inline: String?,
        readFile: (String) -> String,
    ): ProviderPrompt {
        if (mode != PromptMode.Custom && mode != PromptMode.Append) {
            val stored = inline?.takeIf { it.trim().isNotEmpty() }
            return ProviderPrompt(
                mode = mode,
                file = file,
                inline = stored,
                text = stored ?: "",
                source = PromptSource.None,
                fileError = null,
            )
        }
        inline?.takeIf { it.trim().isNotEmpty() }?.let { text ->
            return ProviderPrompt(
                mode = mode,
                file = file,
                inline = text,
                text = text,
                source = PromptSource.Inline,
                fileError = null,
            )
        }
        fun builtIn(fileError: String? = null): ProviderPrompt = ProviderPrompt(
            mode = mode,
            file = file,
            inline = null,
            text = BUILT_IN_PROMPT,
            source = PromptSource.BuiltIn,
            fileError = fileError,
        )
        val path = file?.trim()?.takeIf { it.isNotEmpty() } ?: return builtIn()
        val result = readPromptFile(path, readFile)
        return result.fold(
            onSuccess = { text ->
                ProviderPrompt(
                    mode = mode,
                    file = file,
                    inline = null,
                    text = text,
                    source = PromptSource.File,
                    fileError = null,
                )
            },
            onFailure = { error -> builtIn(error.message ?: "读不到提示词文件") },
        )
    }

    fun resolveContent(content: Content, readFile: (String) -> String): ProviderPrompt = resolveChoice(
        mode = content.mode,
        file = content.file.takeIf { it.trim().isNotEmpty() },
        inline = content.text.takeIf { it.trim().isNotEmpty() },
        readFile = readFile,
    )

    fun resolveFallback(settings: PromptSettings): ProviderPrompt = ProviderPrompt(
        mode = settings.mode,
        file = settings.file,
        inline = settings.inline,
        text = settings.text,
        source = settings.source,
        fileError = settings.fileError,
    )

    fun fallbackContent(settings: PromptSettings): Content = Content(
        mode = settings.mode,
        file = settings.file ?: "",
        text = settings.inline ?: "",
    )

    // 旧“按提供商覆盖”到规则的一对一投影；不写库、不改官方提示词开关。
    // providers 使用 BTreeMap 顺序（按 provider id 排序），labelOf 由提供商注册表注入。
    fun legacyRules(
        providers: Map<String, ProviderPrompt>,
        labelOf: (String) -> String,
    ): List<Rule> = providers.keys.sorted().mapIndexed { index, provider ->
        val prompt = providers.getValue(provider)
        Rule(
            id = "legacy-provider-$index",
            name = labelOf(provider),
            enabled = true,
            logic = Logic.All,
            conditions = listOf(
                Condition(
                    id = "legacy-condition-$index",
                    field = Field.Provider,
                    op = Operator.Is,
                    values = listOf(provider),
                ),
            ),
            mode = prompt.mode,
            file = prompt.file ?: "",
            text = prompt.inline ?: "",
        )
    }

    // ---------------------------------------------------------------------
    // 原始 JSON -> 设置（config/load.rs + config/prompt_rules.rs）
    // ---------------------------------------------------------------------

    private fun jsonString(value: JsonElement?): String? =
        (value as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun trimmedField(raw: Map<String, JsonElement>, key: String): String? =
        jsonString(raw[key])?.trim()?.takeIf { it.isNotEmpty() }

    private fun gatewayTextFrom(raw: Map<String, JsonElement>): Map<String, GatewayBlocks> {
        val objectValue = raw[KEY_PROMPT_GATEWAY_TEXT] as? JsonObject ?: return emptyMap()
        val result = LinkedHashMap<String, GatewayBlocks>()
        for ((rawId, value) in objectValue) {
            val id = rawId.trim()
            if (id.isEmpty()) continue
            val entry = value as? JsonObject ?: continue
            var blocks = GatewayBlocks()
            for (field in GatewayBlocks.FIELDS) {
                val text = jsonString(entry[field]) ?: continue
                if (text.trim().isNotEmpty()) blocks = blocks.set(field, text)
            }
            if (!blocks.isBlank()) result[id] = blocks
        }
        return result.toSortedMap()
    }

    private fun gatewayFrom(raw: Map<String, JsonElement>): Map<String, Boolean> {
        val objectValue = raw[KEY_PROMPT_GATEWAY] as? JsonObject ?: return emptyMap()
        val result = LinkedHashMap<String, Boolean>()
        for ((rawId, value) in objectValue) {
            val id = rawId.trim()
            if (id.isEmpty()) continue
            val primitive = value as? JsonPrimitive ?: continue
            if (primitive.isString) continue
            val flag = primitive.booleanOrNull ?: continue
            result[id] = flag
        }
        return result.toSortedMap()
    }

    private fun providersFrom(
        raw: Map<String, JsonElement>,
        readFile: (String) -> String,
    ): Map<String, ProviderPrompt> {
        val objectValue = raw[KEY_PROMPT_PROVIDERS] as? JsonObject ?: return emptyMap()
        val result = LinkedHashMap<String, ProviderPrompt>()
        for ((rawId, value) in objectValue) {
            val id = rawId.trim()
            if (id.isEmpty()) continue
            val entry = value as? JsonObject ?: continue
            val mode = PromptMode.parse(jsonString(entry[KEY_PROMPT_MODE])) ?: PromptMode.Passthrough
            val file = jsonString(entry[KEY_PROMPT_FILE])?.takeIf { it.trim().isNotEmpty() }
            val inline = jsonString(entry[KEY_PROMPT_TEXT])?.takeIf { it.trim().isNotEmpty() }
            result[id] = resolveChoice(mode, file, inline, readFile)
        }
        return result.toSortedMap()
    }

    fun parseRulesConfig(
        raw: Map<String, JsonElement>,
        readFile: (String) -> String,
    ): RulesConfig {
        val value = raw[KEY_PROMPT_RULES] ?: return RulesConfig(emptyList(), false, null)
        val rules = try {
            decodeRules(value)
        } catch (error: RuleParseException) {
            return RulesConfig(emptyList(), true, "提示词规则格式不正确：${error.message}")
        }
        validateRules(rules)?.let { return RulesConfig(emptyList(), true, it) }

        val compiled = ArrayList<CompiledRule>(rules.size)
        for (rule in rules) {
            val matchers = ArrayList<Matcher>(rule.conditions.size)
            for (condition in rule.conditions) {
                val matcher = Matcher.compile(condition).getOrElse { error ->
                    return RulesConfig(emptyList(), true, error.message ?: "模型匹配表达式无效")
                }
                matchers.add(matcher)
            }
            compiled.add(
                CompiledRule(
                    rule = rule,
                    prompt = resolveContent(rule.content(), readFile),
                    matchers = matchers,
                ),
            )
        }
        return RulesConfig(compiled, true, null)
    }

    fun promptFrom(
        raw: Map<String, JsonElement>,
        readFile: (String) -> String,
    ): PromptSettings {
        val mode = PromptMode.parse(jsonString(raw[KEY_PROMPT_MODE])) ?: PromptMode.Passthrough
        val file = trimmedField(raw, KEY_PROMPT_FILE)
        val inline = trimmedField(raw, KEY_PROMPT_TEXT)
        val base = resolveChoice(mode, file, inline, readFile)
        val rules = parseRulesConfig(raw, readFile)
        return PromptSettings(
            mode = base.mode,
            file = base.file,
            inline = base.inline,
            text = base.text,
            source = base.source,
            fileError = base.fileError,
            providers = providersFrom(raw, readFile),
            rules = rules.rules,
            rulesConfigured = rules.configured,
            rulesError = rules.error,
            gateway = gatewayFrom(raw),
            gatewayText = gatewayTextFrom(raw),
        )
    }

    // ---------------------------------------------------------------------
    // 版本号 / 保存（config/prompt_rules.rs）
    // ---------------------------------------------------------------------

    fun revision(raw: Map<String, JsonElement>): String {
        val values = REVISION_KEYS.map { raw[it] ?: JsonNull }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(JsonArray(values).toString().toByteArray(StandardCharsets.UTF_8))
        val builder = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val value = byte.toInt() and 0xFF
            builder.append(HEX[value ushr 4]).append(HEX[value and 0x0F])
        }
        return builder.toString()
    }

    private val HEX: CharArray = "0123456789abcdef".toCharArray()

    private fun validateFile(content: Content, readFile: (String) -> String): Result<Unit> {
        validateContent(content)?.let { return Result.failure(IllegalArgumentException(it)) }
        if (content.mode != PromptMode.Passthrough && content.text.trim().isEmpty() &&
            content.file.trim().isNotEmpty()
        ) {
            val result = readPromptFile(content.file, readFile)
            if (result.isFailure) {
                return Result.failure(result.exceptionOrNull() ?: IllegalArgumentException("读不到提示词文件"))
            }
        }
        return Result.success(Unit)
    }

    // 纯保存计划：校验顺序与上游一致（规则 -> 兜底 -> 启用规则正文 -> revision CAS），
    // 返回更新后的 raw 字段，不落盘。
    fun saveRules(
        rules: List<Rule>,
        fallback: Content,
        expectedRevision: String,
        raw: Map<String, JsonElement>,
        readFile: (String) -> String,
    ): Outcome<Map<String, JsonElement>> {
        validateRules(rules)?.let { return Outcome.Err(400, it) }
        validateFile(fallback, readFile).exceptionOrNull()?.let { error ->
            return Outcome.Err(400, error.message ?: "提示词文件无效")
        }
        for (rule in rules) {
            if (!rule.enabled) continue
            validateFile(rule.content(), readFile).exceptionOrNull()?.let { error ->
                return Outcome.Err(400, error.message ?: "提示词文件无效")
            }
        }
        if (revision(raw) != expectedRevision) return Outcome.Err(409, REVISION_CONFLICT)

        val next = LinkedHashMap<String, JsonElement>(raw)
        next[KEY_PROMPT_RULES] = encodeRules(rules)
        next[KEY_PROMPT_MODE] = JsonPrimitive(fallback.mode.wire)
        if (fallback.file.trim().isEmpty()) {
            next.remove(KEY_PROMPT_FILE)
        } else {
            next[KEY_PROMPT_FILE] = JsonPrimitive(fallback.file)
        }
        if (fallback.text.trim().isEmpty()) {
            next.remove(KEY_PROMPT_TEXT)
        } else {
            next[KEY_PROMPT_TEXT] = JsonPrimitive(fallback.text)
        }
        return Outcome.Ok(next)
    }

    // ---------------------------------------------------------------------
    // 视图（config/prompt_rules.rs）
    // ---------------------------------------------------------------------

    fun viewContent(content: Content, prompt: ProviderPrompt): JsonObject = buildJsonObject {
        put("mode", content.mode.wire)
        put("file", content.file)
        put("text", content.text)
        put("effectiveText", prompt.text)
        put("source", prompt.source.wire)
        put("lines", lineCount(prompt.text))
        put("fileError", prompt.fileError)
    }

    fun viewRule(rule: Rule, prompt: ProviderPrompt): JsonObject = buildJsonObject {
        put("id", rule.id)
        put("name", rule.name)
        put("enabled", rule.enabled)
        put("logic", rule.logic.wire)
        put("conditions", JsonArray(rule.conditions.map { encodeCondition(it) }))
        put("mode", rule.mode.wire)
        put("file", rule.file)
        put("text", rule.text)
        put("effectiveText", prompt.text)
        put("source", prompt.source.wire)
        put("lines", lineCount(prompt.text))
        put("fileError", prompt.fileError)
    }

    // ---------------------------------------------------------------------
    // 命中测试（api/prompt_rules.rs）
    // ---------------------------------------------------------------------

    fun validatePreviewSample(sample: PreviewSample): String? {
        if (utf8Length(sample.provider) > MAX_PREVIEW_PROVIDER_CHARS ||
            utf8Length(sample.client) > MAX_PREVIEW_PROVIDER_CHARS ||
            utf8Length(sample.model) > MAX_PREVIEW_MODEL_CHARS ||
            utf8Length(sample.upstreamModel) > MAX_PREVIEW_MODEL_CHARS ||
            hasControlChar(sample.provider) || hasControlChar(sample.client) ||
            hasControlChar(sample.model) || hasControlChar(sample.upstreamModel)
        ) {
            return "命中测试的请求条件无效或过长"
        }
        return null
    }

    fun resolvePreviewUpstreamModel(
        provider: String,
        model: String,
        explicitUpstream: String,
        environment: PreviewEnvironment = PreviewEnvironment(),
    ): String {
        val explicit = explicitUpstream.trim()
        if (explicit.isNotEmpty()) return explicit
        val requested = model.trim()
        if (requested.isEmpty()) return ""
        val providerId = provider.trim()
        if (providerId.isNotEmpty()) {
            val member = environment.routingGroups
                .firstOrNull { asciiEqualsIgnoreCase(it.model, requested) }
                ?.members
                ?.firstOrNull { it.included && asciiEqualsIgnoreCase(it.provider, providerId) }
            if (member != null) {
                val raw = member.model.trim()
                if (raw.isNotEmpty()) {
                    val catalog = environment.catalogModel(member.provider, raw)
                    return catalog?.takeIf { it.isNotEmpty() } ?: raw
                }
            }
        }
        return environment.effectiveUpstreamModel(requested, providerId)
    }

    fun preview(
        rules: List<Rule>,
        fallback: Content,
        sample: PreviewSample,
        readFile: (String) -> String,
        environment: PreviewEnvironment = PreviewEnvironment(),
    ): Outcome<PreviewHit> {
        validateRules(rules)?.let { return Outcome.Err(400, it) }
        validateContent(fallback)?.let { return Outcome.Err(400, it) }
        validatePreviewSample(sample)?.let { return Outcome.Err(400, it) }

        val upstreamModel = resolvePreviewUpstreamModel(
            provider = sample.provider,
            model = sample.model,
            explicitUpstream = sample.upstreamModel,
            environment = environment,
        )
        for ((index, rule) in rules.withIndex()) {
            if (!rule.enabled || rule.conditions.isEmpty()) continue
            val matchers = ArrayList<Matcher>(rule.conditions.size)
            for (condition in rule.conditions) {
                val matcher = Matcher.compile(condition).getOrElse { error ->
                    return Outcome.Err(400, error.message ?: "模型匹配表达式无效")
                }
                matchers.add(matcher)
            }
            val hit = when (rule.logic) {
                Logic.All -> matchers.all {
                    it.matches(sample.provider, sample.client, sample.model, upstreamModel)
                }
                Logic.Any -> matchers.any {
                    it.matches(sample.provider, sample.client, sample.model, upstreamModel)
                }
            }
            if (hit) {
                return Outcome.Ok(
                    PreviewHit(
                        ruleId = rule.id,
                        index = index,
                        name = rule.name,
                        mode = rule.mode,
                        upstreamModel = upstreamModel,
                    ),
                )
            }
        }
        return Outcome.Ok(
            PreviewHit(
                ruleId = null,
                index = null,
                name = null,
                mode = fallback.mode,
                upstreamModel = upstreamModel,
            ),
        )
    }

    // ---------------------------------------------------------------------
    // PUT /api/prompt 纯合并（api/prompt.rs）
    // ---------------------------------------------------------------------

    fun applyPromptPatch(
        current: PromptSettings,
        payload: JsonElement,
        isKnownProvider: (String) -> Boolean,
        readFile: (String) -> String,
    ): Outcome<PromptUpdates> {
        val objectValue = payload as? JsonObject
            ?: return Outcome.Err(400, "请求体必须是 JSON 对象")

        val updatesGlobal = listOf(KEY_PROMPT_MODE, KEY_PROMPT_FILE, KEY_PROMPT_TEXT).any { key ->
            val value = objectValue[key]
            value != null && value !is JsonNull
        }
        val providersValue = objectValue[KEY_PROMPT_PROVIDERS]
        if (current.rulesConfigured && providersValue is JsonObject && providersValue.isNotEmpty()) {
            return Outcome.Err(409, "已使用多条件提示词规则，请刷新设置页后编辑规则")
        }

        val mode = when (val value = objectValue[KEY_PROMPT_MODE]) {
            null, is JsonNull -> current.mode
            is JsonPrimitive -> {
                if (!value.isString) {
                    return Outcome.Err(400, "$KEY_PROMPT_MODE 必须是字符串（收到: ${display(value)}）")
                }
                PromptMode.parse(value.content) ?: return Outcome.Err(
                    400,
                    "$KEY_PROMPT_MODE 只认 ${allowedModes()}（收到: ${value.content}）",
                )
            }
            else -> return Outcome.Err(400, "$KEY_PROMPT_MODE 必须是字符串（收到: ${display(value)}）")
        }

        val file = when (val value = objectValue[KEY_PROMPT_FILE]) {
            null, is JsonNull -> current.file
            is JsonPrimitive -> {
                if (!value.isString) {
                    return Outcome.Err(
                        400,
                        "$KEY_PROMPT_FILE 必须是字符串或 null（收到: ${display(value)}）",
                    )
                }
                value.content.takeIf { it.trim().isNotEmpty() }
            }
            else -> return Outcome.Err(
                400,
                "$KEY_PROMPT_FILE 必须是字符串或 null（收到: ${display(value)}）",
            )
        }

        val inline = when (val value = objectValue[KEY_PROMPT_TEXT]) {
            null, is JsonNull -> current.inline
            is JsonPrimitive -> {
                if (!value.isString) {
                    return Outcome.Err(
                        400,
                        "$KEY_PROMPT_TEXT 必须是字符串或 null（收到: ${display(value)}）",
                    )
                }
                value.content.takeIf { it.trim().isNotEmpty() }
            }
            else -> return Outcome.Err(
                400,
                "$KEY_PROMPT_TEXT 必须是字符串或 null（收到: ${display(value)}）",
            )
        }

        if (updatesGlobal && (mode == PromptMode.Custom || mode == PromptMode.Append) && inline == null) {
            file?.let { path ->
                readPromptFile(path, readFile).exceptionOrNull()?.let { error ->
                    return Outcome.Err(400, error.message ?: "读不到提示词文件")
                }
            }
        }

        val providerPatches = ArrayList<ProviderPatch>()
        when (providersValue) {
            null, is JsonNull -> Unit
            is JsonObject -> {
                for ((rawId, value) in providersValue) {
                    val id = rawId.trim()
                    if (id.isEmpty()) return Outcome.Err(400, "提供商 id 不能为空串")
                    if (!isKnownProvider(id)) {
                        return Outcome.Err(400, "未知的提供商 id：$id（只能配已登记的提供商）")
                    }
                    if (value is JsonNull) {
                        providerPatches.add(ProviderPatch(id, null))
                        continue
                    }
                    val entry = value as? JsonObject ?: return Outcome.Err(
                        400,
                        "$KEY_PROMPT_PROVIDERS.$id 必须是对象或 null（收到: ${display(value)}）",
                    )
                    val previous = current.providers[id]
                    val entryMode = when (val entryValue = entry[KEY_PROMPT_MODE]) {
                        null, is JsonNull -> previous?.mode ?: current.mode
                        is JsonPrimitive -> {
                            if (!entryValue.isString) {
                                return Outcome.Err(
                                    400,
                                    "$KEY_PROMPT_PROVIDERS.$id.$KEY_PROMPT_MODE 必须是字符串（收到: ${display(entryValue)}）",
                                )
                            }
                            PromptMode.parse(entryValue.content) ?: return Outcome.Err(
                                400,
                                "$KEY_PROMPT_PROVIDERS.$id.$KEY_PROMPT_MODE 只认 ${allowedModes()}（收到: ${entryValue.content}）",
                            )
                        }
                        else -> return Outcome.Err(
                            400,
                            "$KEY_PROMPT_PROVIDERS.$id.$KEY_PROMPT_MODE 必须是字符串（收到: ${display(entryValue)}）",
                        )
                    }
                    val entryFile = when (val entryValue = entry[KEY_PROMPT_FILE]) {
                        null, is JsonNull -> previous?.file
                        is JsonPrimitive -> {
                            if (!entryValue.isString) {
                                return Outcome.Err(
                                    400,
                                    "$KEY_PROMPT_PROVIDERS.$id.$KEY_PROMPT_FILE 必须是字符串或 null（收到: ${display(entryValue)}）",
                                )
                            }
                            entryValue.content.takeIf { it.trim().isNotEmpty() }
                        }
                        else -> return Outcome.Err(
                            400,
                            "$KEY_PROMPT_PROVIDERS.$id.$KEY_PROMPT_FILE 必须是字符串或 null（收到: ${display(entryValue)}）",
                        )
                    }
                    val entryInline = when (val entryValue = entry[KEY_PROMPT_TEXT]) {
                        null, is JsonNull -> previous?.inline
                        is JsonPrimitive -> {
                            if (!entryValue.isString) {
                                return Outcome.Err(
                                    400,
                                    "$KEY_PROMPT_PROVIDERS.$id.$KEY_PROMPT_TEXT 必须是字符串或 null（收到: ${display(entryValue)}）",
                                )
                            }
                            entryValue.content.takeIf { it.trim().isNotEmpty() }
                        }
                        else -> return Outcome.Err(
                            400,
                            "$KEY_PROMPT_PROVIDERS.$id.$KEY_PROMPT_TEXT 必须是字符串或 null（收到: ${display(entryValue)}）",
                        )
                    }
                    if ((entryMode == PromptMode.Custom || entryMode == PromptMode.Append) && entryInline == null) {
                        entryFile?.let { path ->
                            readPromptFile(path, readFile).exceptionOrNull()?.let { error ->
                                return Outcome.Err(400, "$id: ${error.message ?: "读不到提示词文件"}")
                            }
                        }
                    }
                    providerPatches.add(
                        ProviderPatch(id, ProviderPromptPatch(entryMode, entryFile, entryInline)),
                    )
                }
            }
            else -> return Outcome.Err(
                400,
                "$KEY_PROMPT_PROVIDERS 必须是对象或 null（收到: ${display(providersValue)}）",
            )
        }

        val gatewayPatches = ArrayList<GatewayPatch>()
        when (val value = objectValue[KEY_PROMPT_GATEWAY]) {
            null, is JsonNull -> Unit
            is JsonObject -> {
                for ((rawId, entryValue) in value) {
                    val id = rawId.trim()
                    if (id.isEmpty()) return Outcome.Err(400, "提供商 id 不能为空串")
                    if (!isKnownProvider(id)) {
                        return Outcome.Err(400, "未知的提供商 id：$id（只能配已登记的提供商）")
                    }
                    when (entryValue) {
                        is JsonNull -> gatewayPatches.add(GatewayPatch(id, null))
                        is JsonPrimitive -> {
                            val flag = if (entryValue.isString) null else entryValue.booleanOrNull
                            if (flag == null) {
                                return Outcome.Err(
                                    400,
                                    "$KEY_PROMPT_GATEWAY.$id 必须是 true / false / null（收到: ${display(entryValue)}）",
                                )
                            }
                            gatewayPatches.add(GatewayPatch(id, flag))
                        }
                        else -> return Outcome.Err(
                            400,
                            "$KEY_PROMPT_GATEWAY.$id 必须是 true / false / null（收到: ${display(entryValue)}）",
                        )
                    }
                }
            }
            else -> return Outcome.Err(
                400,
                "$KEY_PROMPT_GATEWAY 必须是对象或 null（收到: ${display(value)}）",
            )
        }

        val gatewayTextPatches = ArrayList<GatewayTextPatch>()
        when (val value = objectValue[KEY_PROMPT_GATEWAY_TEXT]) {
            null, is JsonNull -> Unit
            is JsonObject -> {
                for ((rawId, entryValue) in value) {
                    val id = rawId.trim()
                    if (id.isEmpty()) return Outcome.Err(400, "提供商 id 不能为空串")
                    if (!isKnownProvider(id)) {
                        return Outcome.Err(400, "未知的提供商 id：$id（只能配已登记的提供商）")
                    }
                    if (entryValue is JsonNull) {
                        gatewayTextPatches.add(GatewayTextPatch(id, null))
                        continue
                    }
                    val entry = entryValue as? JsonObject ?: return Outcome.Err(
                        400,
                        "$KEY_PROMPT_GATEWAY_TEXT.$id 必须是对象或 null（收到: ${display(entryValue)}）",
                    )
                    var blocks = current.gatewayText[id] ?: GatewayBlocks()
                    for (field in GatewayBlocks.FIELDS) {
                        when (val fieldValue = entry[field]) {
                            null, is JsonNull -> Unit
                            is JsonPrimitive -> {
                                if (!fieldValue.isString) {
                                    return Outcome.Err(
                                        400,
                                        "$KEY_PROMPT_GATEWAY_TEXT.$id.$field 必须是字符串或 null（收到: ${display(fieldValue)}）",
                                    )
                                }
                                blocks = blocks.set(field, fieldValue.content)
                            }
                            else -> return Outcome.Err(
                                400,
                                "$KEY_PROMPT_GATEWAY_TEXT.$id.$field 必须是字符串或 null（收到: ${display(fieldValue)}）",
                            )
                        }
                    }
                    // 与存储层 set_prompt_gateway_text 对齐：全空块等于删除该条目。
                    gatewayTextPatches.add(GatewayTextPatch(id, blocks.takeIf { !it.isBlank() }))
                }
            }
            else -> return Outcome.Err(
                400,
                "$KEY_PROMPT_GATEWAY_TEXT 必须是对象或 null（收到: ${display(value)}）",
            )
        }

        val clearDegrade = (objectValue[KEY_CLEAR_DEGRADE] as? JsonPrimitive)
            ?.takeIf { !it.isString }
            ?.booleanOrNull ?: false

        return Outcome.Ok(
            PromptUpdates(
                updateGlobal = updatesGlobal,
                mode = mode,
                file = file,
                inline = inline,
                providerPatches = providerPatches,
                gatewayPatches = gatewayPatches,
                gatewayTextPatches = gatewayTextPatches,
                clearDegrade = clearDegrade,
            ),
        )
    }

    private fun allowedModes(): String = PromptMode.ALL.joinToString(" / ") { it.wire }

    // ---------------------------------------------------------------------
    // 请求体改写（core/prompt.rs）
    // ---------------------------------------------------------------------

    fun rewrite(body: JsonElement, text: String): JsonElement? {
        if (text.isEmpty()) return null
        val objectValue = body as? JsonObject ?: return null
        val gateway = gatewayMessage(text)
        val next = LinkedHashMap<String, JsonElement>(objectValue)
        val messages = objectValue["messages"] as? JsonArray
        next["messages"] = JsonArray(
            if (messages == null) {
                listOf(gateway)
            } else {
                buildList {
                    add(gateway)
                    messages.forEach { message -> if (!isSystemRole(message)) add(message) }
                }
            },
        )
        return JsonObject(next)
    }

    fun append(body: JsonElement, text: String): JsonElement? {
        if (text.isEmpty()) return null
        val objectValue = body as? JsonObject ?: return null
        val gateway = gatewayMessage(text)
        val next = LinkedHashMap<String, JsonElement>(objectValue)
        val messages = objectValue["messages"] as? JsonArray
        if (messages == null) {
            next["messages"] = JsonArray(listOf(gateway))
        } else {
            var insertAt = 0
            while (insertAt < messages.size && isSystemRole(messages[insertAt])) insertAt++
            val updated = ArrayList<JsonElement>(messages.size + 1)
            updated.addAll(messages.take(insertAt))
            updated.add(gateway)
            updated.addAll(messages.drop(insertAt))
            next["messages"] = JsonArray(updated)
        }
        return JsonObject(next)
    }

    private fun gatewayMessage(text: String): JsonObject = buildJsonObject {
        put("role", "system")
        put("content", text)
    }

    private fun isSystemRole(message: JsonElement): Boolean {
        val role = ((message as? JsonObject)?.get("role") as? JsonPrimitive)
            ?.takeIf { it.isString }?.content
        return role == "system" || role == "developer"
    }

    // ---------------------------------------------------------------------
    // JSON 编解码（serde 兼容的严格解析）
    // ---------------------------------------------------------------------

    private class RuleParseException(message: String) : Exception(message)

    private fun fail(message: String): Nothing = throw RuleParseException(message)

    private fun requiredString(objectValue: JsonObject, key: String, where: String): String {
        if (!objectValue.containsKey(key)) fail("$where 缺少字段 $key")
        val value = objectValue[key]
        if (value !is JsonPrimitive || !value.isString) fail("$where 的字段 $key 必须是字符串")
        return value.content
    }

    private fun optionalString(objectValue: JsonObject, key: String, where: String): String {
        val value = objectValue[key] ?: return ""
        if (value is JsonNull) return ""
        if (value !is JsonPrimitive || !value.isString) fail("$where 的字段 $key 必须是字符串")
        return value.content
    }

    private fun requiredBoolean(objectValue: JsonObject, key: String, where: String): Boolean {
        if (!objectValue.containsKey(key)) fail("$where 缺少字段 $key")
        val value = objectValue[key]
        if (value !is JsonPrimitive || value.isString) fail("$where 的字段 $key 必须是布尔值")
        return value.booleanOrNull ?: fail("$where 的字段 $key 必须是布尔值")
    }

    private fun checkKnownKeys(objectValue: JsonObject, allowed: Set<String>, where: String) {
        for (key in objectValue.keys) {
            if (key !in allowed) fail("$where 含未知字段 $key")
        }
    }

    private fun decodeRules(value: JsonElement): List<Rule> {
        if (value !is JsonArray) fail("提示词规则必须是数组")
        return value.map { decodeRule(it) }
    }

    private fun decodeRule(value: JsonElement): Rule {
        val objectValue = value as? JsonObject ?: fail("规则必须是对象")
        checkKnownKeys(
            objectValue,
            setOf("id", "name", "enabled", "logic", "conditions", "mode", "file", "text"),
            "规则",
        )
        val id = requiredString(objectValue, "id", "规则")
        val name = requiredString(objectValue, "name", "规则")
        val enabled = requiredBoolean(objectValue, "enabled", "规则")
        val logic = Logic.parse(requiredString(objectValue, "logic", "规则"))
            ?: fail("规则的 logic 只能是 all / any")
        val conditionsValue = objectValue["conditions"] ?: fail("规则缺少字段 conditions")
        val conditionsArray = conditionsValue as? JsonArray ?: fail("规则的 conditions 必须是数组")
        val conditions = conditionsArray.map { decodeCondition(it) }
        val mode = PromptMode.parse(requiredString(objectValue, "mode", "规则"))
            ?: fail("规则的 mode 只能是 passthrough / custom / append")
        val file = optionalString(objectValue, "file", "规则")
        val text = optionalString(objectValue, "text", "规则")
        return Rule(
            id = id,
            name = name,
            enabled = enabled,
            logic = logic,
            conditions = conditions,
            mode = mode,
            file = file,
            text = text,
        )
    }

    private fun decodeCondition(value: JsonElement): Condition {
        val objectValue = value as? JsonObject ?: fail("条件必须是对象")
        checkKnownKeys(objectValue, setOf("id", "field", "op", "values"), "条件")
        val id = requiredString(objectValue, "id", "条件")
        val field = Field.parse(requiredString(objectValue, "field", "条件"))
            ?: fail("条件的 field 只能是 provider / client / model / upstream_model")
        val op = Operator.parse(requiredString(objectValue, "op", "条件"))
            ?: fail("条件的 op 只能是 is / is_not / contains / not_contains / glob / regex")
        val valuesValue = objectValue["values"] ?: fail("条件缺少字段 values")
        val valuesArray = valuesValue as? JsonArray ?: fail("条件的 values 必须是字符串数组")
        val values = valuesArray.map { item ->
            if (item !is JsonPrimitive || !item.isString) fail("条件的 values 必须是字符串数组")
            item.content
        }
        return Condition(id = id, field = field, op = op, values = values)
    }

    fun encodeRule(rule: Rule): JsonObject = buildJsonObject {
        put("id", rule.id)
        put("name", rule.name)
        put("enabled", rule.enabled)
        put("logic", rule.logic.wire)
        put("conditions", JsonArray(rule.conditions.map { encodeCondition(it) }))
        put("mode", rule.mode.wire)
        put("file", rule.file)
        put("text", rule.text)
    }

    fun encodeCondition(condition: Condition): JsonObject = buildJsonObject {
        put("id", condition.id)
        put("field", condition.field.wire)
        put("op", condition.op.wire)
        put("values", JsonArray(condition.values.map { JsonPrimitive(it) }))
    }

    fun encodeRules(rules: List<Rule>): JsonArray = JsonArray(rules.map { encodeRule(it) })

    private fun display(value: JsonElement): String = when (value) {
        is JsonNull -> "null"
        is JsonPrimitive -> if (value.isString) JsonPrimitive(value.content).toString() else value.content
        else -> value.toString()
    }
}
