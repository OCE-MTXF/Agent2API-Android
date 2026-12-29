package com.agent2api.core

import com.agent2api.provider.AccountErrorSemantic
import java.util.TreeMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 错误类型（源 `config/error_policy_types.rs::ErrorKind`，wire 名为 snake_case）。
 */
enum class ErrorKind(val wireName: String) {
    RATE_LIMIT("rate_limit"),
    QUOTA("quota"),
    AUTH("auth"),
    BALANCE("balance"),
    TRANSIENT("transient"),
    UNSUPPORTED("unsupported"),
    BAD_REQUEST("bad_request"),
    CONTENT("content"),
    UNKNOWN("unknown"),
    ;

    companion object {
        /** 严格解析 snake_case 名；大小写、空白、未知值一律返回 null。 */
        fun parse(raw: String): ErrorKind? = values().firstOrNull { it.wireName == raw }
    }
}

/** 错误处理动作（源 `ErrorAction`）。 */
enum class ErrorAction(val wireName: String) {
    SWITCH_ACCOUNT("switch_account"),
    RETRY_THEN_SWITCH("retry_then_switch"),
    REFRESH_THEN_SWITCH("refresh_then_switch"),
    SWITCH_PROVIDER("switch_provider"),
    RETURN_ERROR("return_error"),
    ;

    companion object {
        fun parse(raw: String): ErrorAction? = values().firstOrNull { it.wireName == raw }
    }
}

/** 冷却模式（源 `CooldownMode`）。 */
enum class CooldownMode(val wireName: String) {
    UPSTREAM("upstream"),
    FIXED("fixed"),
    PROTECTION("protection"),
    DEPRIORITIZE("deprioritize"),
    NONE("none"),
    ;

    companion object {
        fun parse(raw: String): CooldownMode? = values().firstOrNull { it.wireName == raw }
    }
}

/** 冷却作用域（源 `CooldownScope`）。 */
enum class CooldownScope(val wireName: String) {
    AUTO("auto"),
    MODEL("model"),
    ACCOUNT("account"),
    PROVIDER("provider"),
    ;

    companion object {
        fun parse(raw: String): CooldownScope? = values().firstOrNull { it.wireName == raw }
    }
}

/** 生效规则的来源（源 `RuleSource`）。 */
enum class RuleSource(val wireName: String) {
    OVERRIDE("override"),
    PLUGIN("plugin"),
    GLOBAL("global"),
    ;

    companion object {
        fun parse(raw: String): RuleSource? = values().firstOrNull { it.wireName == raw }
    }
}

/**
 * 一条错误处理规则（源 `ErrorRule`，camelCase 线上形态）。
 *
 * 插件清单声明的规则经 [ErrorRules.parse] 归一化后总是满足：
 *  - [id] = `plugin:<provider>:<local id>`，[provider] 为去掉首尾空白的清单 provider id；
 *  - [resends] / [intervalSeconds] 恒为 null（插件清单不能单独覆盖重发条件）；
 *  - [fallbackSeconds] ∈ 1..86400，[fallbackCapSeconds] ∈ [fallbackSeconds]..86400；
 *  - [statuses] 均在 400..599，最多 50 项；
 *  - 仅 [ErrorKind.AUTH] 可以使用 [ErrorAction.REFRESH_THEN_SWITCH]。
 */
data class ErrorRule(
    val id: String,
    val name: String,
    val kind: ErrorKind,
    val extraKinds: List<ErrorKind> = emptyList(),
    val statuses: List<Int> = emptyList(),
    val code: String = "",
    val provider: String = "*",
    val model: String = "",
    val enabled: Boolean = true,
    val action: ErrorAction,
    val resends: Long? = null,
    val intervalSeconds: Long? = null,
    val cooldown: CooldownMode,
    val fallbackSeconds: Long,
    val exponential: Boolean = false,
    val fallbackCapSeconds: Long,
    val scope: CooldownScope,
) {
    /** 主类型或任一附加类型命中即匹配（源 `ErrorRule::matches_kind`）。 */
    fun matchesKind(kind: ErrorKind): Boolean = this.kind == kind || extraKinds.contains(kind)
}

/** 插件声明的一条默认错误处理例外（源 `PluginErrorRule`）。 */
data class PluginErrorRule(
    val rule: ErrorRule,
    val pluginRuleId: String,
    val reason: String = "",
)

/** 插件声明的错误分类映射（源 `PluginErrorClassification`）。 */
data class PluginErrorClassification(
    val kind: ErrorKind,
    val statuses: List<Int> = emptyList(),
    val codes: List<String> = emptyList(),
    val scope: CooldownScope? = null,
    val hardStop: Boolean = false,
)

/** 插件声明的账户错误语义映射（源 `PluginErrorSemantic`）。 */
data class PluginErrorSemantic(
    val semantic: AccountErrorSemantic,
    val codes: List<String>,
)

/** 一个 provider 在握手清单里申报的全部错误策略（源 `DeclaredErrorPolicy`）。 */
data class DeclaredErrorPolicy(
    val rules: List<PluginErrorRule> = emptyList(),
    val classifications: List<PluginErrorClassification> = emptyList(),
    val semantics: List<PluginErrorSemantic> = emptyList(),
) {
    companion object {
        val EMPTY = DeclaredErrorPolicy()
    }
}

/** [ErrorRules.selectDeclaredRule] 的命中结果；来源可能是覆盖规则或插件例外规则。 */
data class SelectedDeclaredRule(
    val rule: ErrorRule,
    val source: RuleSource,
    val pluginRuleId: String? = null,
    val reason: String = "",
)

/**
 * 插件声明错误策略的纯解析 / 校验 / 匹配实现。
 *
 * 源文件：`desktop-tauri/src-tauri/server/src/server/core/plugin_host/error_rules.rs`（v3.7.6）。
 * 另从 `core/upstream/error_policy_evidence.rs` 引入声明策略相关的两个纯函数
 * （[candidateCodes] / [machineCode] / [matchClassification]），以及从
 * `config/error_policy_types.rs` 引入声明规则的匹配部分（[matchesCondition] /
 * [selectDeclaredRule] / [inferDeclaredExceptionKind]）。
 *
 * 设计约束（与上游一致）：
 *  - 只消费受信任的插件握手 JSON；单个插件声明格式有误时只跳过无效条目，不影响插件正常装载；
 *    完全不做 I/O、不依赖 Android；
 *  - 条目按「原始顺序先截断到条数上限，再逐条校验、跳过非法项」处理（因此非法条目也占上限名额）；
 *  - 所有文本先 trim、剔除 Unicode Cc 控制字符、再按 Unicode 标量（code point）截断；
 *  - 未知字段静默忽略（对应 serde 默认行为），但已知字段类型不符时整条跳过；
 *  - 别名（camelCase / snake_case）同时出现按重复字段处理，整条跳过。
 *
 * 不在本文件范围内（由后续接线 / 其他模块负责）：
 *  - `evidence::kind` 的内建状态码 / 业务码兜底分类与 `balance_message_signal`、`scope(body)`、
 *    `reset(body, now)`、`hard_stop(status, code, codes)` 等上游 `error_policy.rs` / `error_policy_evidence.rs`
 *    的完整决策流程；
 *  - 全局 [ErrorSettings] 的 9 条默认规则、覆盖规则校验与冷却存储。
 */
object ErrorRules {
    const val MAX_RULES_PER_PROVIDER = 32
    const val MAX_CLASSIFICATIONS_PER_PROVIDER = 64
    const val MAX_SEMANTICS_PER_PROVIDER = 32
    const val MAX_SEMANTIC_CODES_PER_ENTRY = 64
    const val MAX_SEMANTIC_CODE_LEN = 128

    const val MAX_CLASSIFICATION_STATUSES = 32
    const val MAX_CLASSIFICATION_CODES = 64
    const val MAX_CLASSIFICATION_CODE_LEN = 128

    const val MAX_RULE_STATUSES = 50
    const val MAX_RULE_ID_LOCAL_LEN = 64
    const val MAX_RULE_ID_LEN = 128
    const val MAX_RULE_NAME_LEN = 100
    const val MAX_RULE_CODE_LEN = 256
    const val MAX_RULE_MODEL_LEN = 256
    const val MAX_RULE_REASON_LEN = 240
    const val MAX_PROVIDER_ID_LEN = 128

    const val DEFAULT_FALLBACK_SECONDS = 60L
    const val DEFAULT_FALLBACK_CAP_SECONDS = 1800L
    const val MAX_COOLDOWN_SECONDS = 86_400L
    const val LEGACY_SDK_BALANCE_CAP_SECONDS = 21_600L

    private const val MAX_CANDIDATE_CODE_BYTES = 256

    private val CANDIDATE_CODE_KEYS = arrayOf(
        "providerCode",
        "provider_code",
        "code",
        "upstreamCode",
        "upstream_code",
        "type",
    )

    private val UNSIGNED_INTEGER = Regex("^(0|[1-9][0-9]*)$")
    private val SIGNED_INTEGER = Regex("^-?(0|[1-9][0-9]*)$")

    /**
     * 解析握手清单里全部 provider 的声明（源 `parse`）。
     *
     * 输入必须是 JSON 数组；非数组返回空表。每个元素取 `id`（字符串、trim 后非空且 UTF-8 字节数 ≤ 128）；
     * 仅当至少解析出一条 rule / classification / semantic 时才进入结果表；同一 `id` 重复出现时后者覆盖前者
     * （但后者没有任何有效声明时不覆盖）。结果按 UTF-8 字节序排序（对齐 Rust `BTreeMap<String, _>`）。
     */
    fun parse(value: JsonElement): Map<String, DeclaredErrorPolicy> {
        val items = value as? JsonArray ?: return emptyMap()
        val out = TreeMap<String, DeclaredErrorPolicy>(UTF8_ORDER)
        for (item in items) {
            val obj = item as? JsonObject ?: continue
            val id = jsonString(obj["id"])?.let(::trimRust)?.takeIf {
                it.isNotEmpty() && utf8Len(it) <= MAX_PROVIDER_ID_LEN
            } ?: continue
            val declared = parseProvider(id, obj)
            if (declared.rules.isNotEmpty() || declared.classifications.isNotEmpty() || declared.semantics.isNotEmpty()) {
                out[id] = declared
            }
        }
        return out
    }

    /** 解析原始 JSON 文本的便捷入口；非法 JSON 视为没有任何声明（返回空表）。 */
    fun parseManifest(raw: String): Map<String, DeclaredErrorPolicy> {
        val element = try {
            Json.parseToJsonElement(raw)
        } catch (_: Exception) {
            return emptyMap()
        }
        return parse(element)
    }

    /** 取某个 provider 的声明；没有声明时返回 [DeclaredErrorPolicy.EMPTY]（源 `for_provider`）。 */
    fun forProvider(policies: Map<String, DeclaredErrorPolicy>, provider: String): DeclaredErrorPolicy =
        policies[provider] ?: DeclaredErrorPolicy.EMPTY

    /** 所有 provider 的例外规则，按 provider 表顺序拼接（源 `all_provider_rules`）。 */
    fun allProviderRules(policies: Map<String, DeclaredErrorPolicy>): List<PluginErrorRule> =
        policies.values.flatMap { it.rules }

    /**
     * 指定 provider 下按错误码查账户语义（源 `semantic_for`）：`provider` / `code` 任意为空即不命中；
     * 同一条码出现在多条语义声明里时取声明顺序中的第一条；精确字符串比较，不 trim、不忽略大小写。
     */
    fun semanticFor(
        policies: Map<String, DeclaredErrorPolicy>,
        provider: String,
        code: String,
    ): AccountErrorSemantic? {
        if (provider.isEmpty() || code.isEmpty()) return null
        val policy = policies[provider] ?: return null
        return policy.semantics.firstOrNull { entry -> entry.codes.any { it == code } }?.semantic
    }

    /**
     * 跨 provider 按错误码查语义（源 `semantic_for_any`）：按 provider 表顺序找到第一条命中的声明。
     * 上游遍历的是已安装插件顺序；本实现按解析结果的排序表顺序确定性地遍历。
     */
    fun semanticForAny(policies: Map<String, DeclaredErrorPolicy>, code: String): AccountErrorSemantic? {
        if (code.isEmpty()) return null
        for ((provider, _) in policies) {
            semanticFor(policies, provider, code)?.let { return it }
        }
        return null
    }

    /**
     * 生成 [AccountErrorSemantics.semanticForCode] / [AccountErrorSemantics.semanticForError] 需要的
     * 声明语义查询回调：有 provider 前缀时按该 provider 查，`null` 时跨插件查。
     */
    fun declaredSemanticLookup(policies: Map<String, DeclaredErrorPolicy>): DeclaredSemanticLookup =
        { provider, code ->
            if (provider == null) semanticForAny(policies, code) else semanticFor(policies, provider, code)
        }

    /**
     * 从上游错误体里按上游顺序抽取候选业务码（源 `evidence::candidate_codes`）。
     *
     * 依次扫描 body、body.error、body.detail 三个对象上的
     * `providerCode` / `provider_code` / `code` / `upstreamCode` / `upstream_code` / `type`：
     * 字符串要求非空、UTF-8 ≤ 256 字节且不含 Cc 控制字符；整数（i64）转成十进制字符串。
     * 结果按首次出现去重。`error` / `detail` 不是对象时忽略（与 serde 对 Null 的取值一致）。
     */
    fun candidateCodes(body: JsonElement): List<String> {
        val root = body as? JsonObject ?: return emptyList()
        val containers: List<JsonObject?> = listOf(root, root["error"] as? JsonObject, root["detail"] as? JsonObject)
        val codes = ArrayList<String>()
        for (key in CANDIDATE_CODE_KEYS) {
            for (container in containers) {
                if (container == null) continue
                val value = container[key] ?: continue
                val text = jsonString(value)?.takeIf {
                    it.isNotEmpty() && utf8Len(it) <= MAX_CANDIDATE_CODE_BYTES && it.none { ch -> Character.isISOControl(ch) }
                } ?: jsonI64(value)?.toString()
                if (text != null && codes.none { it == text }) codes.add(text)
            }
        }
        return codes
    }

    /** 首个候选业务码；没有任何候选时为空串（源 `evidence::machine_code`）。 */
    fun machineCode(body: JsonElement): String = candidateCodes(body).firstOrNull() ?: ""

    /**
     * 在插件声明的错误分类映射里挑最具体的一条（源 `evidence::match_classification`）。
     *
     * 命中条件：声明的 `codes` 为空或与任一候选码精确相等，且 `statuses` 为空或包含该状态码。
     * 打分 `(codes 非空, statuses 非空)` 按字典序比较；同分取声明顺序靠前者。
     */
    fun matchClassification(
        classifications: List<PluginErrorClassification>,
        status: Int,
        codes: List<String>,
    ): PluginErrorClassification? {
        var best: PluginErrorClassification? = null
        var bestScore: Pair<Boolean, Boolean>? = null
        for (item in classifications) {
            val codeOk = item.codes.isEmpty() || item.codes.any { declared -> codes.any { it == declared } }
            val statusOk = item.statuses.isEmpty() || item.statuses.contains(status)
            if (!codeOk || !statusOk) continue
            val score = item.codes.isNotEmpty() to item.statuses.isNotEmpty()
            if (bestScore == null ||
                score.first > bestScore.first ||
                (score.first == bestScore.first && score.second > bestScore.second)
            ) {
                best = item
                bestScore = score
            }
        }
        return best
    }

    /**
     * 规则条件匹配（源 `error_policy_types.rs::matches_condition`）：
     * 启用 && provider 通配或相等 && model 为空或相等 && code 为空或出现在候选码里 && statuses 为空或包含该状态码。
     */
    fun matchesCondition(
        rule: ErrorRule,
        status: Int,
        codes: List<String>,
        provider: String,
        model: String,
    ): Boolean =
        rule.enabled &&
            (rule.provider == "*" || rule.provider == provider) &&
            (rule.model.isEmpty() || rule.model == model) &&
            (rule.code.isEmpty() || codes.any { it == rule.code }) &&
            (rule.statuses.isEmpty() || rule.statuses.contains(status))

    /**
     * 覆盖规则 → 插件例外规则 的声明部分解析（源 `ErrorSettings::resolve_with` 去掉全局规则兜底）。
     *
     * 1. 先在 [overrides] 里找第一条 `matchesKind(kind) && matchesCondition(...)` 的规则并返回（[RuleSource.OVERRIDE]）；
     * 2. 否则在插件规则里筛命中项，排除被覆盖的规则（同 `id`，或覆盖规则 `provider == 规则 provider` 且 `id == pluginRuleId`）；
     * 3. 按 `(model 非空, code 非空, statuses 非空)` 三元组取最大者，同分取先声明者；
     * 4. 无命中返回 null，由调用方回落到全局规则（[RuleSource.GLOBAL]）。
     *
     * 注意：上游若连覆盖规则也未命中，会回落到 `settings.rules` 的全局规则；本函数不持有全局规则表，
     * 由接线层在返回 null 时自行查 `ErrorSettings`。
     */
    fun selectDeclaredRule(
        rules: List<PluginErrorRule>,
        overrides: List<ErrorRule>,
        kind: ErrorKind,
        status: Int,
        codes: List<String>,
        provider: String,
        model: String,
    ): SelectedDeclaredRule? {
        overrides.firstOrNull { rule ->
            rule.matchesKind(kind) && matchesCondition(rule, status, codes, provider, model)
        }?.let { rule ->
            return SelectedDeclaredRule(rule = rule, source = RuleSource.OVERRIDE)
        }
        var best: PluginErrorRule? = null
        var bestScore: Triple<Boolean, Boolean, Boolean>? = null
        for (item in rules) {
            val rule = item.rule
            if (!rule.matchesKind(kind) || !matchesCondition(rule, status, codes, provider, model)) continue
            if (overrides.any { over -> over.id == rule.id || (over.provider == rule.provider && over.id == item.pluginRuleId) }) continue
            val score = Triple(rule.model.isNotEmpty(), rule.code.isNotEmpty(), rule.statuses.isNotEmpty())
            if (bestScore == null ||
                score.first > bestScore.first ||
                (score.first == bestScore.first && score.second > bestScore.second) ||
                (score.first == bestScore.first && score.second == bestScore.second && score.third > bestScore.third)
            ) {
                best = item
                bestScore = score
            }
        }
        return best?.let { SelectedDeclaredRule(rule = it.rule, source = RuleSource.PLUGIN, pluginRuleId = it.pluginRuleId, reason = it.reason) }
    }

    /**
     * 按插件例外规则 / 覆盖规则把 Unknown（以及 400/403/409 下的 BadRequest）错误反推成更具体的类型
     * （源 `ErrorSettings::infer_exception_kind`）。
     *
     * 只有声明了 `code` 或 `statuses` 的例外规则参与反推；覆盖规则要求 `provider` 精确相等；
     * 插件规则要求 `provider` 精确相等并同样排除被覆盖项；按 `(model 非空, code 非空, statuses 非空)` 取最优。
     */
    fun inferDeclaredExceptionKind(
        rules: List<PluginErrorRule>,
        overrides: List<ErrorRule>,
        status: Int,
        codes: List<String>,
        provider: String,
        model: String,
    ): ErrorKind? {
        overrides.firstOrNull { rule ->
            rule.provider == provider &&
                (rule.code.isNotEmpty() || rule.statuses.isNotEmpty()) &&
                matchesCondition(rule, status, codes, provider, model)
        }?.let { return it.kind }
        var best: PluginErrorRule? = null
        var bestScore: Triple<Boolean, Boolean, Boolean>? = null
        for (item in rules) {
            val rule = item.rule
            if (rule.provider != provider || (rule.code.isEmpty() && rule.statuses.isEmpty())) continue
            if (!matchesCondition(rule, status, codes, provider, model)) continue
            if (overrides.any { over -> over.id == rule.id || (over.provider == rule.provider && over.id == item.pluginRuleId) }) continue
            val score = Triple(rule.model.isNotEmpty(), rule.code.isNotEmpty(), rule.statuses.isNotEmpty())
            if (bestScore == null ||
                score.first > bestScore.first ||
                (score.first == bestScore.first && score.second > bestScore.second) ||
                (score.first == bestScore.first && score.second == bestScore.second && score.third > bestScore.third)
            ) {
                best = item
                bestScore = score
            }
        }
        return best?.rule?.kind
    }

    /**
     * 清洗文本（源 `clean_text`）：先去首尾空白（Unicode White_Space），再剔除 Cc 控制字符，
     * 最后按 Unicode 标量（而非 UTF-16 码元）截断到 [maxChars] 个字符。
     */
    fun cleanText(raw: String, maxChars: Int): String {
        val trimmed = trimRust(raw)
        if (maxChars <= 0 || trimmed.isEmpty()) return ""
        val sb = StringBuilder()
        var count = 0
        var index = 0
        while (index < trimmed.length && count < maxChars) {
            val cp = trimmed.codePointAt(index)
            index += Character.charCount(cp)
            if (!Character.isISOControl(cp)) {
                sb.appendCodePoint(cp)
                count++
            }
        }
        return sb.toString()
    }

    /**
     * 规范化插件本地规则 id（源 `canonical_id`）：trim → 仅保留 ASCII 字母数字与 `- _ .` → 截断到 64 个字符；
     * 结果为空返回 null；完整 id `plugin:<provider>:<local>` 的 UTF-8 字节数超过 128 时返回 null。
     */
    fun canonicalId(provider: String, localId: String): String? {
        val trimmed = trimRust(localId)
        val sb = StringBuilder()
        var count = 0
        for (ch in trimmed) {
            if (count >= MAX_RULE_ID_LOCAL_LEN) break
            if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' || ch == '_' || ch == '.') {
                sb.append(ch)
                count++
            }
        }
        if (sb.isEmpty()) return null
        val full = "plugin:$provider:$sb"
        return full.takeIf { utf8Len(it) <= MAX_RULE_ID_LEN }
    }

    // ---------------------------------------------------------------- parsing internals

    /** 解析结果中间态：即使 name 为空也要保留 [fullId] 以占用去重位（对齐上游先 insert 再校验 name）。 */
    private class RuleCandidate(val fullId: String, val localId: String, val rule: PluginErrorRule?)

    private fun parseProvider(provider: String, item: JsonObject): DeclaredErrorPolicy {
        val rules = ArrayList<PluginErrorRule>()
        val classifications = ArrayList<PluginErrorClassification>()
        val semantics = ArrayList<PluginErrorSemantic>()

        // 上游顺序：先 error_classifications，再 error_rules，最后 error_semantics。
        firstArray(item, "error_classifications", "errorClassifications")?.let { items ->
            val limit = minOf(items.size, MAX_CLASSIFICATIONS_PER_PROVIDER)
            for (index in 0 until limit) {
                parseClassification(items[index])?.let(classifications::add)
            }
        }
        firstArray(item, "error_rules", "errorRules")?.let { items ->
            val seen = HashSet<String>()
            val limit = minOf(items.size, MAX_RULES_PER_PROVIDER)
            for (index in 0 until limit) {
                val candidate = parseRuleCandidate(provider, items[index]) ?: continue
                if (!seen.add(candidate.fullId)) continue
                val rule = candidate.rule ?: continue
                rules.add(rule)
            }
        }
        firstArray(item, "error_semantics", "errorSemantics")?.let { items ->
            val limit = minOf(items.size, MAX_SEMANTICS_PER_PROVIDER)
            for (index in 0 until limit) {
                parseSemantic(items[index])?.let(semantics::add)
            }
        }
        return DeclaredErrorPolicy(rules = rules, classifications = classifications, semantics = semantics)
    }

    /**
     * 取 snake_case 优先、camelCase 兜底的数组字段：主键「存在」但类型不是数组时直接视为无声明，
     * 不再回退到 camelCase（对齐上游 `get(primary).or_else(|| get(camel)).and_then(as_array)`）。
     */
    private fun firstArray(obj: JsonObject, primary: String, camel: String): JsonArray? {
        if (obj.containsKey(primary)) return obj[primary] as? JsonArray
        return obj[camel] as? JsonArray
    }

    private fun parseClassification(raw: JsonElement): PluginErrorClassification? {
        val obj = raw as? JsonObject ?: return null
        val kind = jsonString(obj["kind"])?.let(ErrorKind::parse) ?: return null
        val statuses = parseStatusArray(obj["statuses"]) ?: return null
        val codes = parseStringArray(obj["codes"]) ?: return null
        val scopeEl = obj["scope"]
        val scope: CooldownScope? = when {
            scopeEl == null || scopeEl is JsonNull -> null
            else -> jsonString(scopeEl)?.let(CooldownScope::parse) ?: return null
        }
        val hardStopValues = aliasValues(obj, "hardStop", "hard_stop")
        if (hardStopValues.size > 1) return null
        val hardStop = if (hardStopValues.isEmpty()) false else (jsonBool(hardStopValues[0]) ?: return null)

        val filteredStatuses = statuses.filter { it in 400 until 600 }.take(MAX_CLASSIFICATION_STATUSES)
        val cleanedCodes = codes
            .map { cleanText(it, MAX_CLASSIFICATION_CODE_LEN) }
            .filter { it.isNotEmpty() }
            .take(MAX_CLASSIFICATION_CODES)
        if (filteredStatuses.isEmpty() && cleanedCodes.isEmpty()) return null
        return PluginErrorClassification(
            kind = kind,
            statuses = filteredStatuses,
            codes = cleanedCodes,
            scope = scope,
            hardStop = hardStop,
        )
    }

    private fun parseSemantic(raw: JsonElement): PluginErrorSemantic? {
        val obj = raw as? JsonObject ?: return null
        val semanticRaw = jsonString(obj["semantic"]) ?: return null
        val semantic = AccountErrorSemantic.parse(semanticRaw) ?: return null
        val rawCodes = parseStringArray(obj["codes"]) ?: return null
        val codes = rawCodes
            .map { cleanText(it, MAX_SEMANTIC_CODE_LEN) }
            .filter { it.isNotEmpty() && utf8Len(it) <= MAX_SEMANTIC_CODE_LEN }
            .take(MAX_SEMANTIC_CODES_PER_ENTRY)
        if (codes.isEmpty()) return null
        return PluginErrorSemantic(semantic = semantic, codes = codes)
    }

    private fun parseRuleCandidate(provider: String, raw: JsonElement): RuleCandidate? {
        val obj = raw as? JsonObject ?: return null
        // 原始字段必须齐全且类型正确，否则整条跳过（对应 serde 反序列化失败）。
        val idRaw = jsonString(obj["id"]) ?: return null
        val nameRaw = jsonString(obj["name"]) ?: return null
        val reasonRaw = optionalString(obj, "reason", "") ?: return null
        val kind = jsonString(obj["kind"])?.let(ErrorKind::parse) ?: return null
        val statuses = parseStatusArray(obj["statuses"]) ?: return null
        val codeRaw = optionalString(obj, "code", "") ?: return null
        val modelRaw = optionalString(obj, "model", "") ?: return null
        val enabled = optionalBool(obj, "enabled", true) ?: return null
        val actionRaw = jsonString(obj["action"])?.let(ErrorAction::parse) ?: return null
        val cooldown = jsonString(obj["cooldown"])?.let(CooldownMode::parse) ?: return null
        val fallbackRaw = aliasedU64(obj, DEFAULT_FALLBACK_SECONDS.toULong(), "fallbackSeconds", "fallback_seconds") ?: return null
        val exponential = optionalBool(obj, "exponential", false) ?: return null
        val capRaw = aliasedU64(obj, DEFAULT_FALLBACK_CAP_SECONDS.toULong(), "fallbackCapSeconds", "fallback_cap_seconds") ?: return null
        val scopeEl = obj["scope"]
        val scope: CooldownScope = when {
            scopeEl == null -> CooldownScope.AUTO
            scopeEl is JsonNull -> return null
            else -> jsonString(scopeEl)?.let(CooldownScope::parse) ?: return null
        }

        val localId = cleanText(idRaw, MAX_RULE_ID_LOCAL_LEN)
        val fullId = canonicalId(provider, localId) ?: return null
        val name = cleanText(nameRaw, MAX_RULE_NAME_LEN)
        if (name.isEmpty()) return RuleCandidate(fullId, localId, null)

        // 仅 Auth 可以使用续期动作；其余类型声明 refresh_then_switch 时降级为直接换号。
        val action = if (kind != ErrorKind.AUTH && actionRaw == ErrorAction.REFRESH_THEN_SWITCH) {
            ErrorAction.SWITCH_ACCOUNT
        } else {
            actionRaw
        }
        val fallbackSeconds = clampCooldown(fallbackRaw, 1u, MAX_COOLDOWN_SECONDS.toULong())
        val fallbackCapSeconds = clampCooldown(capRaw, fallbackSeconds.toULong(), MAX_COOLDOWN_SECONDS.toULong())
        val filteredStatuses = statuses.filter { it in 400 until 600 }.take(MAX_RULE_STATUSES)
        val code = cleanText(codeRaw, MAX_RULE_CODE_LEN)
        val model = cleanText(modelRaw, MAX_RULE_MODEL_LEN)
        val reason = cleanText(reasonRaw, MAX_RULE_REASON_LEN)

        // 旧 SDK 内置 balance 规则的兼容升级：满足全部旧默认特征时改为指数冷却、上限 6h、去掉 402 限定。
        val legacySdkBalance = localId == "balance" &&
            kind == ErrorKind.BALANCE &&
            action == ErrorAction.SWITCH_ACCOUNT &&
            cooldown == CooldownMode.UPSTREAM &&
            fallbackSeconds == 600L &&
            !exponential &&
            fallbackCapSeconds == 1800L &&
            scope == CooldownScope.ACCOUNT &&
            code.isEmpty() &&
            model.isEmpty() &&
            filteredStatuses == listOf(402)
        val effectiveExponential = if (legacySdkBalance) true else exponential
        val effectiveCap = if (legacySdkBalance) LEGACY_SDK_BALANCE_CAP_SECONDS else fallbackCapSeconds
        val effectiveStatuses = if (legacySdkBalance) emptyList() else filteredStatuses

        val rule = ErrorRule(
            id = fullId,
            name = name,
            kind = kind,
            extraKinds = emptyList(),
            statuses = effectiveStatuses,
            code = code,
            provider = provider,
            model = model,
            enabled = enabled,
            action = action,
            resends = null,
            intervalSeconds = null,
            cooldown = cooldown,
            fallbackSeconds = fallbackSeconds,
            exponential = effectiveExponential,
            fallbackCapSeconds = effectiveCap,
            scope = scope,
        )
        return RuleCandidate(fullId, localId, PluginErrorRule(rule = rule, pluginRuleId = localId, reason = reason))
    }

    private fun clampCooldown(value: ULong, min: ULong, max: ULong): Long =
        value.coerceIn(min, max).toLong()

    private fun aliasedU64(obj: JsonObject, default: ULong, vararg keys: String): ULong? {
        val values = aliasValues(obj, *keys)
        if (values.size > 1) return null
        if (values.isEmpty()) return default
        return jsonU64(values[0])
    }

    private fun aliasValues(obj: JsonObject, vararg keys: String): List<JsonElement> {
        val out = ArrayList<JsonElement>(keys.size)
        for (key in keys) {
            if (obj.containsKey(key)) obj[key]?.let(out::add)
        }
        return out
    }

    private fun optionalString(obj: JsonObject, key: String, default: String): String? {
        if (!obj.containsKey(key)) return default
        return jsonString(obj[key])
    }

    private fun optionalBool(obj: JsonObject, key: String, default: Boolean): Boolean? {
        if (!obj.containsKey(key)) return default
        return jsonBool(obj[key])
    }

    /** `statuses`：缺省为空；出现但不是数组，或任一元素不是 u16 整数时返回 null（整条无效）。 */
    private fun parseStatusArray(el: JsonElement?): List<Int>? {
        if (el == null) return emptyList()
        val array = el as? JsonArray ?: return null
        val out = ArrayList<Int>(array.size)
        for (item in array) out.add(jsonU16(item) ?: return null)
        return out
    }

    /** `codes`：缺省为空；出现但不是数组，或任一元素不是 JSON 字符串时返回 null（整条无效）。 */
    private fun parseStringArray(el: JsonElement?): List<String>? {
        if (el == null) return emptyList()
        val array = el as? JsonArray ?: return null
        val out = ArrayList<String>(array.size)
        for (item in array) out.add(jsonString(item) ?: return null)
        return out
    }

    private fun numericContent(el: JsonElement?): String? {
        val primitive = el as? JsonPrimitive ?: return null
        if (primitive is JsonNull || primitive.isString) return null
        return primitive.content
    }

    private fun jsonString(el: JsonElement?): String? {
        val primitive = el as? JsonPrimitive ?: return null
        if (primitive is JsonNull || !primitive.isString) return null
        return primitive.content
    }

    private fun jsonBool(el: JsonElement?): Boolean? {
        val primitive = el as? JsonPrimitive ?: return null
        if (primitive is JsonNull || primitive.isString) return null
        return when (primitive.content) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }

    private fun jsonU64(el: JsonElement?): ULong? {
        val content = numericContent(el) ?: return null
        if (!UNSIGNED_INTEGER.matches(content)) return null
        return content.toULongOrNull()
    }

    private fun jsonU16(el: JsonElement?): Int? {
        val content = numericContent(el) ?: return null
        if (!UNSIGNED_INTEGER.matches(content)) return null
        return content.toIntOrNull()?.takeIf { it in 0..65535 }
    }

    private fun jsonI64(el: JsonElement?): Long? {
        val content = numericContent(el) ?: return null
        if (!SIGNED_INTEGER.matches(content)) return null
        return content.toLongOrNull()
    }

    // ---------------------------------------------------------------- text helpers

    private fun utf8Len(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    /** Unicode White_Space（Rust `char::is_whitespace` / `str::trim` 的精确集合）。 */
    private fun isRustWhitespace(cp: Int): Boolean = when (cp) {
        0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x20, 0x85, 0xA0, 0x1680,
        0x2000, 0x2001, 0x2002, 0x2003, 0x2004, 0x2005, 0x2006, 0x2007, 0x2008, 0x2009, 0x200A,
        0x2028, 0x2029, 0x202F, 0x205F, 0x3000 -> true
        else -> false
    }

    /** 等价于 Rust `str::trim()`。 */
    private fun trimRust(text: String): String {
        var start = 0
        var end = text.length
        while (start < end) {
            val cp = text.codePointAt(start)
            if (!isRustWhitespace(cp)) break
            start += Character.charCount(cp)
        }
        while (end > start) {
            val cp = text.codePointBefore(end)
            if (!isRustWhitespace(cp)) break
            end -= Character.charCount(cp)
        }
        return text.substring(start, end)
    }

    /** 按 UTF-8 字节序比较，对齐 Rust `str` 的 `Ord` 与 `BTreeMap<String, _>` 顺序。 */
    private val UTF8_ORDER: Comparator<String> = Comparator { a, b ->
        val left = a.toByteArray(Charsets.UTF_8)
        val right = b.toByteArray(Charsets.UTF_8)
        val common = minOf(left.size, right.size)
        var diff = 0
        for (index in 0 until common) {
            diff = (left[index].toInt() and 0xFF) - (right[index].toInt() and 0xFF)
            if (diff != 0) break
        }
        if (diff != 0) diff else left.size - right.size
    }
}
