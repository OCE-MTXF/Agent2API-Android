package com.agent2api.core

import kotlinx.serialization.json.JsonObject

/**
 * 「未注入思考档位」出站归一的接线适配层（T11 I-REASONING-WIRING）。
 *
 * 上游 v3.7.6 的发送侧顺序（`core/upstream/payload.rs::send_body`）：
 * 1. `rewrite_model`（改写为承载家真名）；
 * 2. `apply_reasoning_outcome`：映射绑定的思考档位经 `clear_reasoning_controls` 清理副本后
 *    交给 `ProviderAdapter::reasoning_patch` 翻译；`Set` 成功 = `injected`，`Skip`/未绑定 = 未注入；
 * 3. `normalize_uninjected_reasoning`：**仅当未注入**时对出站请求体调
 *    `model_rules::normalize_conflicting_thinking_effort`（issue #928），避免小浣熊等插件
 *    对冲突组合直接 400 并触发换号降级；注入成功则绝不改写（上游测试
 *    `object_injected_reasoning_is_marked_injected_and_not_renormalized`）。
 *
 * Android 现状：没有映射级思考档位绑定（`RouteTarget` 只有 provider + upstreamModel），
 * 也没有 `reasoning_patch` 注入通道，因此**每个请求都是「未注入」**。本文件把上游那条
 * 「未注入才归一」的闸门做成显式的纯函数，供各发送侧接缝（provider `buildChatRequest`、
 * WASM 插件 `open`、流水线统一入口）按需调用；接线点本身仍归属各文件的所有者
 * （见 `android/.scratch/team/reports/reasoning-wiring.md` 的 patch 计划）。
 *
 * 接线契约（对齐上游，防误用）：
 * - 只允许 [normalizeUninjected] / [normalizeOutgoing]（`normalize_conflicting_thinking_effort`
 *   的语义：只清理语义冲突的档位键，保留 `thinking`、`enable_thinking`、`chat_mode`、
 *   `thinking_budget`、`output_config.effort` 等非档位字段）；
 * - [ReasoningRules.clearReasoningControls] 是「注入前清副本」的语义（上游
 *   `clear_reasoning_controls`），**不得**对即将发出的原始请求体调用；
 * - `injected == true` 时零改动，供将来引入注入通道后保持上游「注入优先于归一」的次序；
 * - 请求日志展示用下游档位读取沿用 [ReasoningRules.readClientLevel]（只展示、不参与转发）。
 */
object ReasoningWire {

    /**
     * 对应上游 `normalize_uninjected_reasoning(body, provider_id, wire_model, outcome)`：
     * [injected] 表示本次发送已经由映射绑定注入了思考档位（上游 `ReasoningOutcome.injected`）。
     * 返回 null = 不改写（注入成功，或无可用开关/无冲突，调用方零拷贝复用原请求体）；
     * 否则返回清理后的新对象与 reason 文案（输入对象不被修改）。
     */
    fun normalizeUninjected(body: JsonObject, injected: Boolean): ReasoningRules.Normalized? {
        if (injected) return null
        return ReasoningRules.normalizeConflictingThinkingEffort(body)
    }

    /**
     * Android 当前唯一实际形态：所有请求都未注入，等价 `normalizeUninjected(body, false)`。
     * provider/插件接缝在没有注入通道前应使用本函数。
     */
    fun normalizeOutgoing(body: JsonObject): ReasoningRules.Normalized? =
        normalizeUninjected(body, injected = false)

    /**
     * 请求日志展示用下游档位读取（上游 `read_client_level`，并集链、只服务显示）。
     * 返回 null = 请求体里没有可显示的档位。
     */
    fun displayClientLevel(body: JsonObject): String? = ReasoningRules.readClientLevel(body)
}
