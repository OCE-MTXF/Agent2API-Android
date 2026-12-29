package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Chat 出站请求体顶层 `stop` 字段形态归一化。
 *
 * OpenAI Chat Completions 允许 `stop` 为单个字符串或字符串数组，但部分严格上游
 * （如腾讯 WorkBuddy / WorkBuddy 国际版的 Go 结构体 `Request.Stop []string`）
 * 只接受数组，收到单字符串会稳定返回 HTTP 400。
 *
 * 归一规则（仅作用于 Chat 形态请求体，不影响 Anthropic `stop_sequences` 或
 * Gemini `stopSequences`；移植自上游 v3.7.6 `core/upstream/stop_normalize.rs`）：
 * - 非空字符串 `s`（保留空白，不做 trim，如 `"\n\n"`）→ `[s]`；
 * - 空字符串 `""` 或空数组 `[]` → 移除 `stop` 字段；
 * - 含空字符串的数组 → 只过滤掉空字符串，过滤后为空则移除 `stop` 字段；
 * - 非空且不含空字符串的数组、`null`、缺失或其它类型 → 原样透传。
 */
object StopNormalize {

    /** 判断顶层 `stop` 是否需要改写；无需改写时可复用原对象。 */
    fun needsNormalize(body: JsonObject): Boolean {
        val stop = body["stop"] ?: return false
        return when (stop) {
            is JsonPrimitive -> stop.isString
            is JsonArray -> stop.isEmpty() || stop.any(::isEmptyStopString)
            else -> false
        }
    }

    /**
     * 返回顶层 `stop` 归一后的新对象；无需改写时返回 `null`，调用方可直接复用原对象。
     * 输入对象不会被修改。
     */
    fun normalize(body: JsonObject): JsonObject? {
        if (!needsNormalize(body)) return null
        val next = body.toMutableMap()
        normalizeInPlace(next)
        return JsonObject(next)
    }

    /**
     * 原地归一化顶层 `stop`，返回是否发生改写。
     * 仅供 [normalize] 使用；拆出此函数便于将来需要零分配改写的调用方。
     */
    internal fun normalizeInPlace(body: MutableMap<String, JsonElement>): Boolean {
        val stop = body["stop"] ?: return false
        when (stop) {
            is JsonPrimitive -> {
                if (!stop.isString) return false
                if (stop.content.isEmpty()) {
                    body.remove("stop")
                } else {
                    body["stop"] = JsonArray(listOf(JsonPrimitive(stop.content)))
                }
                return true
            }

            is JsonArray -> {
                if (stop.isEmpty()) {
                    body.remove("stop")
                    return true
                }
                if (stop.none(::isEmptyStopString)) return false
                val filtered = stop.filterNot(::isEmptyStopString)
                if (filtered.isEmpty()) {
                    body.remove("stop")
                } else {
                    body["stop"] = JsonArray(filtered)
                }
                return true
            }

            else -> return false
        }
    }

    private fun isEmptyStopString(element: JsonElement): Boolean =
        element is JsonPrimitive && element.isString && element.content.isEmpty()
}
