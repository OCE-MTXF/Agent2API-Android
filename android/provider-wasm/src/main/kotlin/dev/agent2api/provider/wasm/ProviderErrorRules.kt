package dev.agent2api.provider.wasm

import com.agent2api.core.DeclaredErrorPolicy
import com.agent2api.core.DeclaredSemanticLookup
import com.agent2api.core.ErrorRules
import com.agent2api.core.PluginErrorRule
import com.agent2api.provider.AccountErrorSemantic
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * WASM 插件握手（`provider.info`）里错误声明的宿主侧查询面，对应上游
 * `core/plugin_host/error_rules.rs` 暴露给宿主的只读 API：
 * `for_provider` / `semantic_for` / `semantic_for_any` / `all_provider_rules`。
 *
 * 解析与校验规则（32 条 `error_semantics`、每条 64 个码、单码 ≤128 字节、
 * `error_rules` 的 id 规范化与冷却裁剪、`error_classifications` 过滤等）由
 * `com.agent2api.core.ErrorRules` 完整实现；本类只做插件宿主侧的持有与转发，
 * 避免在 provider-wasm 里出现第二套会与上游漂移的解析实现。
 *
 * [policies] 与 `ErrorRules.parse` 返回的 `TreeMap` 使用同一个 UTF-8 字节序，
 * 因此 [providers] / [allProviderRules] / [semanticForAny] 的遍历顺序与上游
 * `installed_ids()`（按 id 升序排列）一致；上游会跳过已停用的插件，纯模块无法
 * 得知停用状态，由调用方只装载已启用插件的声明。
 */
class ProviderErrorRules private constructor(
    /** 按 provider id 的 UTF-8 字节序排列的已声明错误策略；无声明时不入表。 */
    val policies: Map<String, DeclaredErrorPolicy>,
) {
    /** 已声明错误策略的 provider id（UTF-8 字节序）。 */
    val providers: Set<String> get() = policies.keys

    val isEmpty: Boolean get() = policies.isEmpty()

    /** 未声明的 provider 返回 [DeclaredErrorPolicy.EMPTY]，与上游 `for_provider` 一致。 */
    fun forProvider(provider: String): DeclaredErrorPolicy =
        ErrorRules.forProvider(policies, provider)

    /**
     * 在指定 provider 声明里按错误码精确查语义；[provider] 或 [code] 为空时返回 null。
     *
     * 与上游 `semantic_for` 一致：命中第一条包含该码的声明，不做 trim、不做去重。
     */
    fun semanticFor(provider: String, code: String): AccountErrorSemantic? =
        ErrorRules.semanticFor(policies, provider, code)

    /**
     * 跨插件按错误码查语义；遍历顺序为 provider id 升序（上游 `semantic_for_any`）。
     *
     * [code] 为空时返回 null。
     */
    fun semanticForAny(code: String): AccountErrorSemantic? =
        ErrorRules.semanticForAny(policies, code)

    /**
     * 适配 `com.agent2api.core.AccountErrorSemantics.semanticForCode` 的
     * [DeclaredSemanticLookup] 回调；等价于上游 `semantic_for_code`：
     * provider/code 先 trim，空 code 返回 null，provider 为 null/空/纯空白时跨插件匹配。
     */
    fun lookup(provider: String?, code: String): AccountErrorSemantic? {
        val trimmedProvider = provider?.trim()?.takeIf { it.isNotEmpty() }
        val trimmedCode = code.trim()
        if (trimmedCode.isEmpty()) return null
        return if (trimmedProvider == null) semanticForAny(trimmedCode) else semanticFor(trimmedProvider, trimmedCode)
    }

    /** 与 [lookup] 相同的回调视图，可直接传给 `AccountErrorSemantics` 的 `declared` 参数。 */
    fun asDeclaredLookup(): DeclaredSemanticLookup =
        ErrorRules.declaredSemanticLookup(policies)

    /** 所有 provider 的插件规则，按 provider id 升序拼接（上游 `all_provider_rules`）。 */
    fun allProviderRules(): List<PluginErrorRule> =
        ErrorRules.allProviderRules(policies)

    companion object {
        val EMPTY = ProviderErrorRules(emptyMap())

        /**
         * 解析一次握手回包（`init` 的 result），对应上游 `error_rules::parse(&value)`。
         *
         * 上游只接受 provider 信息数组；非数组（含 null、对象、字符串）一律视为无声明。
         */
        fun parse(handshakeReply: JsonElement?): ProviderErrorRules =
            if (handshakeReply == null) EMPTY
            else ProviderErrorRules(ErrorRules.parse(handshakeReply))

        /** 文本便捷入口；非法 JSON 视为无声明，不抛异常（上游对无效握手同样只跳过条目）。 */
        fun parseJson(raw: String?): ProviderErrorRules {
            val text = raw?.takeIf { it.isNotBlank() } ?: return EMPTY
            val value = runCatching { Json.parseToJsonElement(text) }.getOrNull() ?: return EMPTY
            return ProviderErrorRules(ErrorRules.parse(value))
        }
    }
}
