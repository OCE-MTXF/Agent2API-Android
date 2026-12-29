package com.agent2api.core

import com.agent2api.provider.ProviderChunk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * usage 字段提取 / 规范化 / 跨帧合并（对照桌面 `core/protocol/usage.rs` v3.7.6）。
 *
 * 分组：cacheRead/cacheCreation 别名口径 → tokenCount 解析 → fromChat 各读数 →
 * absorb / totalTokens → writeChat / normalizeChat / mergeChat →
 * anthropic / gemini / responses 序列化形态。
 */
class UsageFieldsTest {

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

    // ── cacheRead / cacheCreation（既有 API 口径） ──

    @Test
    fun nestedZeroFallsBackToTopLevelAlias() {
        val usage = obj("""{"prompt_tokens_details":{"cached_tokens":0},"cache_read_input_tokens":4800}""")
        assertEquals(4800, UsageFields.cacheRead(usage))
    }

    @Test
    fun nestedPositiveWins() {
        val usage = obj("""{"prompt_tokens_details":{"cached_tokens":33},"cache_read_input_tokens":4800}""")
        assertEquals(33, UsageFields.cacheRead(usage))
    }

    @Test
    fun numericStringsAreAccepted() {
        assertEquals(7, UsageFields.cacheRead(obj("""{"cached_tokens":"7"}""")))
        assertEquals(12, UsageFields.cacheRead(obj("""{"prompt_cache_hit_tokens":"12"}""")))
    }

    @Test
    fun cacheCreationAliases() {
        assertEquals(50, UsageFields.cacheCreation(obj("""{"cache_creation_input_tokens":50}""")))
        assertEquals(9, UsageFields.cacheCreation(obj("""{"input_tokens_details":{"cache_write_tokens":9}}""")))
        assertEquals(0, UsageFields.cacheRead(obj("""{"cache_creation_input_tokens":50}""")))
    }

    @Test
    fun missingUsageYieldsZero() {
        assertEquals(0, UsageFields.cacheRead(obj("{}")))
        assertEquals(0, UsageFields.cacheCreation(obj("{}")))
        assertEquals(0, UsageFields.cacheCreation1h(obj("{}")))
        assertEquals(0, UsageFields.reasoningTokens(obj("{}")))
    }

    @Test
    fun cacheCreationBreakdownFallback() {
        assertEquals(7, UsageFields.cacheCreation(obj("""{"cache_creation":{"ephemeral_5m_input_tokens":3,"ephemeral_1h_input_tokens":4}}""")))
        assertEquals(6, UsageFields.cacheCreation(obj("""{"cache_creation":{"ephemeral_1h_input_tokens":6}}""")))
        // 细分缺一不可时不算报数
        assertEquals(0, UsageFields.cacheCreation(obj("""{"cache_creation":{"ephemeral_5m_input_tokens":"x"}}""")))
    }

    @Test
    fun cacheCreationKeysBeatBreakdown() {
        // 顶层别名正数胜过细分
        assertEquals(9, UsageFields.cacheCreation(obj("""{"cache_creation_input_tokens":9,"cache_creation":{"ephemeral_5m_input_tokens":3}}""")))
        // 顶层是占位 0 时细分仍可补上
        assertEquals(3, UsageFields.cacheCreation(obj("""{"cache_creation_input_tokens":0,"cache_creation":{"ephemeral_5m_input_tokens":3}}""")))
        // 占位 0 且无细分 → 显式 0
        assertEquals(0, UsageFields.cacheCreation(obj("""{"cache_creation_input_tokens":0}""")))
    }

    @Test
    fun cacheReadDottedLiteralKey() {
        // 上游 CACHE_READ_KEYS 含字面量 "prompt_tokens_details.cached_tokens"（有些网关会把路径摊平成键名）
        assertEquals(33, UsageFields.cacheRead(obj("""{"prompt_tokens_details.cached_tokens":33,"cached_tokens":0}""")))
    }

    @Test
    fun cacheReadContainerOrder() {
        assertEquals(
            11,
            UsageFields.cacheRead(obj("""{"prompt_tokens_details":{"cached_tokens":11},"input_tokens_details":{"cached_tokens":22}}""")),
        )
    }

    @Test
    fun cacheReadSkipsNegativeAndPicksNextAlias() {
        assertEquals(2, UsageFields.cacheRead(obj("""{"cached_tokens":-5,"cached_input_tokens":2,"cache_read_input_tokens":9}""")))
    }

    @Test
    fun explicitZeroStillReported() {
        assertEquals(0, UsageFields.cacheRead(obj("""{"prompt_tokens_details":{"cached_tokens":0}}""")))
    }

    @Test
    fun cacheCreation1hAliasPreference() {
        assertEquals(9, UsageFields.cacheCreation1h(obj("""{"cache_creation":{"ephemeral_1h_input_tokens":9},"cache_creation_1h_tokens":4}""")))
        assertEquals(4, UsageFields.cacheCreation1h(obj("""{"cache_creation_1h_tokens":4}""")))
        assertEquals(6, UsageFields.cacheCreation1h(obj("""{"cacheCreation1hTokens":6}""")))
        assertEquals(8, UsageFields.cacheCreation1h(obj("""{"cache_creation":{"ephemeral_1h_input_tokens":0},"cache_creation_1h_tokens":8}""")))
    }

    @Test
    fun cacheCreation1hDirectZeroShortCircuits() {
        // 上游 or_else 链：第一个键报了 0 就不再看第二个键（占位 0 也是「报数」）
        assertEquals(0, UsageFields.cacheCreation1h(obj("""{"cache_creation_1h_tokens":0,"cacheCreation1hTokens":7}""")))
    }

    @Test
    fun mergeUsageCarriesCacheFieldsAndKeepsPreviousWhenAbsent() {
        // 既有 StreamEncoders.mergeUsage 口径回归：新帧带 0，旧帧的 80 不应复活
        val current = com.agent2api.provider.ProviderUsage(promptTokens = 1, completionTokens = 2, cacheReadTokens = 80, cacheCreationTokens = 5)
        val update = ProviderChunk.Usage(promptTokens = 3, completionTokens = 4, totalTokens = 7, cacheReadTokens = 0, cacheCreationTokens = null)
        val merged = mergeUsage(current, update)
        assertEquals(3, merged.promptTokens)
        assertEquals(4, merged.completionTokens)
        assertEquals(7, merged.totalTokens)
        assertEquals(0, merged.cacheReadTokens)
        assertEquals(5, merged.cacheCreationTokens)
    }

    // ── tokenCount 解析 ──

    @Test
    fun tokenCountParsesIntegersAndStrings() {
        assertEquals(42L, UsageFields.tokenCount(JsonPrimitive(42)))
        assertEquals(42L, UsageFields.tokenCount(JsonPrimitive(42L)))
        assertEquals(42L, UsageFields.tokenCount(JsonPrimitive("42")))
        assertEquals(42L, UsageFields.tokenCount(JsonPrimitive("  42  "))) // trim
        assertEquals(7L, UsageFields.tokenCount(JsonPrimitive("+7")))
        assertEquals(0L, UsageFields.tokenCount(JsonPrimitive("0")))
        assertNull(UsageFields.tokenCount(null))
    }

    @Test
    fun tokenCountTruncatesFloatsAndExponents() {
        assertEquals(7L, UsageFields.tokenCount(JsonPrimitive(7.9)))
        assertEquals(7L, UsageFields.tokenCount(JsonPrimitive("7.9")))
        assertEquals(1000L, UsageFields.tokenCount(JsonPrimitive("1e3")))
        assertEquals(7L, UsageFields.tokenCount(JsonPrimitive("7.0")))
    }

    @Test
    fun tokenCountRejectsNonNumeric() {
        assertNull(UsageFields.tokenCount(JsonPrimitive(true)))
        assertNull(UsageFields.tokenCount(JsonPrimitive("abc")))
        assertNull(UsageFields.tokenCount(JsonPrimitive("")))
        assertNull(UsageFields.tokenCount(JsonPrimitive("NaN")))
        assertNull(UsageFields.tokenCount(JsonPrimitive("1d"))) // Java 特有后缀，上游 f64 语法不认
        assertNull(UsageFields.tokenCount(JsonPrimitive("0x10")))
        assertNull(UsageFields.tokenCount(JsonNull))
        assertNull(UsageFields.tokenCount(obj("""{"a":1}""")))
        assertNull(UsageFields.tokenCount(JsonArray(emptyList())))
    }

    @Test
    fun tokenCountRejectsNegative() {
        assertNull(UsageFields.tokenCount(JsonPrimitive(-3)))
        assertNull(UsageFields.tokenCount(JsonPrimitive("-3")))
        assertNull(UsageFields.tokenCount(JsonPrimitive("-0.5")))
    }

    @Test
    fun tokenCountSaturatesHugeValues() {
        // 与 Rust `value as i64` / `parse::<i64>` 失败后 f64 饱和同口径
        assertEquals(Long.MAX_VALUE, UsageFields.tokenCount(JsonPrimitive("1e30")))
        assertEquals(Long.MAX_VALUE, UsageFields.tokenCount(JsonPrimitive(1e30)))
        assertEquals(Long.MAX_VALUE, UsageFields.tokenCount(JsonPrimitive("99999999999999999999")))
    }

    // ── fromChat ──

    @Test
    fun fromChatParsesCanonicalCounts() {
        val usage = UsageFields.fromChat(obj("""{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}"""))!!
        assertEquals(10L, usage.prompt)
        assertEquals(5L, usage.completion)
        assertEquals(15L, usage.total)
        assertNull(usage.cacheRead)
        assertFalse(usage.cacheUnknown)
    }

    @Test
    fun fromChatPromptAndCompletionAliases() {
        val usage = UsageFields.fromChat(obj("""{"input_tokens":11,"promptTokens":3,"outputTokens":7,"totalTokens":18}"""))!!
        assertEquals(11L, usage.prompt)
        assertEquals(7L, usage.completion)
        assertEquals(18L, usage.total)
    }

    @Test
    fun fromChatCacheAliases() {
        val usage = UsageFields.fromChat(obj("""{"cached_tokens":1,"cached_input_tokens":2,"cache_creation_input_tokens":0,"cache_write_tokens":5}"""))!!
        assertEquals(1L, usage.cacheRead)
        assertEquals(5L, usage.cacheCreation)
    }

    @Test
    fun fromChatCacheCreationBreakdownAnd1h() {
        val usage = UsageFields.fromChat(obj("""{"cache_creation":{"ephemeral_5m_input_tokens":3,"ephemeral_1h_input_tokens":4}}"""))!!
        assertEquals(7L, usage.cacheCreation)
        assertEquals(4L, usage.cacheCreation1h)
    }

    @Test
    fun fromChatReasoningDetailContainers() {
        val usage = UsageFields.fromChat(obj("""{"completion_tokens_details":{"reasoning_tokens":0},"output_tokens_details":{"reasoning_tokens":8}}"""))!!
        assertEquals(8L, usage.reasoning)
        // 容器不是对象时跳过，落到顶层别名
        assertEquals(6, UsageFields.reasoningTokens(obj("""{"completion_tokens_details":"x","reasoning_tokens":6}""")))
    }

    @Test
    fun fromChatReasoningTopLevelAliases() {
        assertEquals(4L, UsageFields.fromChat(obj("""{"reasoning_tokens":4}"""))!!.reasoning)
        assertEquals(5L, UsageFields.fromChat(obj("""{"reasoningTokens":5}"""))!!.reasoning)
        assertEquals(6L, UsageFields.fromChat(obj("""{"thoughtsTokenCount":6}"""))!!.reasoning)
    }

    @Test
    fun fromChatReasoningPositiveWinsOverPlaceholderZero() {
        val usage = UsageFields.fromChat(obj("""{"completion_tokens_details":{"reasoning_tokens":0},"reasoning_tokens":6}"""))!!
        assertEquals(6L, usage.reasoning)
    }

    @Test
    fun fromChatDeferredCounts() {
        val usage = UsageFields.fromChat(obj("""{"magpie_deferred":{"prompt_tokens":1,"completion_tokens":2,"cached_tokens":3,"cache_write_tokens":4}}"""))!!
        assertEquals(1L, usage.deferredPrompt)
        assertEquals(2L, usage.deferredCompletion)
        assertEquals(3L, usage.deferredCacheRead)
        assertEquals(4L, usage.deferredCacheWrite)
    }

    @Test
    fun fromChatCacheUnknownFlag() {
        assertTrue(UsageFields.fromChat(obj("""{"magpie_cache_unknown":true}"""))!!.cacheUnknown)
        // 字符串 "true" 不是布尔 true
        assertFalse(UsageFields.fromChat(obj("""{"magpie_cache_unknown":"true"}"""))!!.cacheUnknown)
        assertFalse(UsageFields.fromChat(obj("""{"magpie_cache_unknown":false}"""))!!.cacheUnknown)
        assertFalse(UsageFields.fromChat(obj("{}"))!!.cacheUnknown)
    }

    @Test
    fun fromChatRejectsNonObject() {
        assertNull(UsageFields.fromChat(null))
        assertNull(UsageFields.fromChat(JsonNull))
        assertNull(UsageFields.fromChat(JsonPrimitive("x")))
        assertNull(UsageFields.fromChat(JsonArray(emptyList())))
        // 空对象是合法的「全没报」
        val empty = UsageFields.fromChat(obj("{}"))!!
        assertNull(empty.prompt)
        assertNull(empty.completion)
    }

    @Test
    fun fromChatSkipsNonObjectDetailContainers() {
        val usage = UsageFields.fromChat(obj("""{"prompt_tokens_details":"x","cache_read_input_tokens":9}"""))!!
        assertEquals(9L, usage.cacheRead)
    }

    @Test
    fun fromChatIgnoresNegativeCounts() {
        val usage = UsageFields.fromChat(obj("""{"prompt_tokens":-5,"input_tokens":3,"completion_tokens":-2,"cached_tokens":-1}"""))!!
        assertEquals(3L, usage.prompt)
        assertNull(usage.completion)
        // 唯一读数被忽略后不再有候选：cacheRead 是「没报」而不是 0（坚持以 0 兜底的只有轻量 API）
        assertNull(usage.cacheRead)
        assertEquals(0, UsageFields.cacheRead(obj("""{"cached_tokens":-1}""")))
    }

    // ── absorb / totalTokens ──

    @Test
    fun absorbKeepsPreviousWhenNextOmitsField() {
        val first = UsageFields.TokenUsage(prompt = 10, completion = 5, total = 15, cacheRead = 4, reasoning = 2)
        val merged = first.absorb(UsageFields.TokenUsage(prompt = 20))
        assertEquals(20L, merged.prompt)
        assertEquals(5L, merged.completion)
        assertEquals(4L, merged.cacheRead)
        assertEquals(2L, merged.reasoning)
    }

    @Test
    fun absorbExplicitZeroOverridesPreviousPositive() {
        val merged = UsageFields.TokenUsage(cacheRead = 80, cacheCreation = 9)
            .absorb(UsageFields.TokenUsage(cacheRead = 0))
        assertEquals(0L, merged.cacheRead)
        assertEquals(9L, merged.cacheCreation)
    }

    @Test
    fun absorbRewritesTotalOnlyWhenMainCountsPresent() {
        val first = UsageFields.TokenUsage(prompt = 10, completion = 5, total = 15)
        // 下一帧只报 prompt：total 整组换成下一帧的（null，由 totalTokens 兜底）
        val withPromptOnly = first.absorb(UsageFields.TokenUsage(prompt = 20))
        assertEquals(20L, withPromptOnly.prompt)
        assertNull(withPromptOnly.total)
        // completion 沿用 5，total 缺失时 totalTokens 退回 prompt + completion
        assertEquals(25L, withPromptOnly.totalTokens())
        // 下一帧只报 total：total 也跟着换
        assertEquals(25L, first.absorb(UsageFields.TokenUsage(total = 25)).total)
        // 下一帧什么都没报：total 沿用
        assertEquals(15L, first.absorb(UsageFields.TokenUsage()).total)
    }

    @Test
    fun absorbOrsCacheUnknown() {
        assertTrue(UsageFields.TokenUsage(cacheUnknown = true).absorb(UsageFields.TokenUsage()).cacheUnknown)
        assertTrue(UsageFields.TokenUsage().absorb(UsageFields.TokenUsage(cacheUnknown = true)).cacheUnknown)
        assertFalse(UsageFields.TokenUsage().absorb(UsageFields.TokenUsage()).cacheUnknown)
    }

    @Test
    fun totalTokensPrefersReportedTotalButFloorsAtPromptPlusCompletion() {
        assertEquals(20L, UsageFields.TokenUsage(total = 20, prompt = 10, completion = 2).totalTokens())
        assertEquals(12L, UsageFields.TokenUsage(total = 5, prompt = 10, completion = 2).totalTokens())
        assertEquals(7L, UsageFields.TokenUsage(prompt = 3, completion = 4).totalTokens())
        assertEquals(0L, UsageFields.TokenUsage().totalTokens())
    }

    @Test
    fun totalTokensSaturatesAtLongMax() {
        assertEquals(Long.MAX_VALUE, UsageFields.TokenUsage(prompt = Long.MAX_VALUE, completion = 1).totalTokens())
    }

    // ── writeChat / normalizeChat / mergeChat ──

    @Test
    fun writeChatFillsCanonicalFieldsOnEmptyUsage() {
        val tokens = UsageFields.TokenUsage(prompt = 10, completion = 5, cacheRead = 4, cacheCreation = 2, reasoning = 3)
        val result = tokens.writeChat(obj("{}"))
        assertTrue(result.changed)
        assertEquals(
            obj("""{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15,"prompt_tokens_details":{"cached_tokens":4},"cache_creation_input_tokens":2,"completion_tokens_details":{"reasoning_tokens":3}}"""),
            result.usage,
        )
    }

    @Test
    fun writeChatKeepsForeignFieldsAndExistingValues() {
        val tokens = UsageFields.TokenUsage(prompt = 10, completion = 5)
        val result = tokens.writeChat(obj("""{"input_tokens":7,"custom":"x"}"""))
        assertTrue(result.changed)
        assertEquals(
            obj("""{"input_tokens":7,"custom":"x","prompt_tokens":10,"completion_tokens":5,"total_tokens":15}"""),
            result.usage,
        )
    }

    @Test
    fun writeChatAddsTotalFromPromptPlusCompletion() {
        val result = UsageFields.TokenUsage(prompt = 10, completion = 5).writeChat(obj("{}"))
        assertEquals(15L, (result.usage["total_tokens"] as JsonPrimitive).content.toLong())
    }

    @Test
    fun writeChatNoChangeWhenAlreadyCanonical() {
        val tokens = UsageFields.TokenUsage(prompt = 10, completion = 5, cacheRead = 4, cacheCreation = 2)
        val usage = obj("""{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15,"prompt_tokens_details":{"cached_tokens":4},"cache_creation_input_tokens":2}""")
        val result = tokens.writeChat(usage)
        assertFalse(result.changed)
        assertEquals(usage, result.usage)
    }

    @Test
    fun writeChatDoesNothingWithoutCounts() {
        val result = UsageFields.TokenUsage().writeChat(obj("""{"foo":1}"""))
        assertFalse(result.changed)
        assertEquals(obj("""{"foo":1}"""), result.usage)
        // 不把没上报的缓存伪造成命中
        assertFalse(result.usage.containsKey("prompt_tokens_details"))
        assertFalse(result.usage.containsKey("cache_creation_input_tokens"))
    }

    @Test
    fun writeChatReplacesNonObjectDetailContainer() {
        val result = UsageFields.TokenUsage(cacheRead = 4, reasoning = 3)
            .writeChat(obj("""{"prompt_tokens_details":"x","completion_tokens_details":5}"""))
        assertTrue(result.changed)
        assertEquals(
            obj("""{"prompt_tokens_details":{"cached_tokens":4},"completion_tokens_details":{"reasoning_tokens":3}}"""),
            result.usage,
        )
    }

    @Test
    fun writeChatCarriesDeferredFields() {
        val tokens = UsageFields.TokenUsage(deferredPrompt = 1, deferredCompletion = 2, deferredCacheRead = 3, deferredCacheWrite = 4)
        val result = tokens.writeChat(obj("{}"))
        assertTrue(result.changed)
        assertEquals(
            obj("""{"magpie_deferred":{"prompt_tokens":1,"completion_tokens":2,"cached_tokens":3,"cache_write_tokens":4}}"""),
            result.usage,
        )
    }

    @Test
    fun writeChatOnlyWritesTrueCacheUnknown() {
        // false → true
        assertTrue(UsageFields.TokenUsage(cacheUnknown = true).writeChat(obj("""{"magpie_cache_unknown":false}""")).changed)
        // 字符串 "true" → 布尔 true
        val replaced = UsageFields.TokenUsage(cacheUnknown = true).writeChat(obj("""{"magpie_cache_unknown":"true"}"""))
        assertTrue(replaced.changed)
        assertEquals(JsonPrimitive(true), replaced.usage["magpie_cache_unknown"])
        // 已是 true → 不动
        val untouched = UsageFields.TokenUsage(cacheUnknown = true).writeChat(obj("""{"magpie_cache_unknown":true}"""))
        assertFalse(untouched.changed)
        // 永不主动写 false
        assertFalse(UsageFields.TokenUsage().writeChat(obj("{}")).usage.containsKey("magpie_cache_unknown"))
    }

    @Test
    fun normalizeChatFillsMissingCanonicalFields() {
        val result = UsageFields.normalizeChat(obj("""{"input_tokens":7,"prompt_tokens_details":{"cached_tokens":0},"cache_read_input_tokens":48}"""))!!
        assertTrue(result.changed)
        assertEquals(
            obj("""{"input_tokens":7,"prompt_tokens_details":{"cached_tokens":48},"cache_read_input_tokens":48,"prompt_tokens":7,"total_tokens":7}"""),
            result.usage,
        )
    }

    @Test
    fun normalizeChatLeavesAlreadyCanonicalUsageUntouched() {
        val result = UsageFields.normalizeChat(obj("""{"prompt_tokens":3,"completion_tokens":4,"total_tokens":7}"""))!!
        assertFalse(result.changed)
    }

    @Test
    fun normalizeChatOnEmptyObjectIsANoOp() {
        // 空对象合法（全没报）：解析成功但没有任何可写字段
        val result = UsageFields.normalizeChat(obj("{}"))!!
        assertFalse(result.changed)
        assertEquals(obj("{}"), result.usage)
    }

    @Test
    fun mergeChatInheritsCanonicalFieldsAcrossFrames() {
        // 新帧没带缓存读数 → 沿用旧帧；旧别名正数以规范字段形式继承
        val merged = UsageFields.mergeChat(
            obj("""{"prompt_tokens_details":{"cached_tokens":7}}"""),
            obj("""{"prompt_tokens":2}"""),
        )!!
        assertEquals(
            obj("""{"prompt_tokens":2,"total_tokens":2,"prompt_tokens_details":{"cached_tokens":7}}"""),
            merged,
        )
    }

    @Test
    fun mergeChatExplicitZeroBeatsOldAlias() {
        val merged = UsageFields.mergeChat(
            obj("""{"prompt_tokens_details":{"cached_tokens":80}}"""),
            obj("""{"prompt_tokens_details":{"cached_tokens":0}}"""),
        )!!
        val cached = (merged["prompt_tokens_details"] as JsonObject)["cached_tokens"] as JsonPrimitive
        assertEquals(0L, cached.content.toLong())
    }

    @Test
    fun mergeChatKeepsCurrentWhenUpdateIsNotAnObject() {
        val current = obj("""{"prompt_tokens":1}""")
        assertEquals(current, UsageFields.mergeChat(current, JsonPrimitive("nope")))
        assertNull(UsageFields.mergeChat(null, JsonNull))
    }

    @Test
    fun mergeChatKeepsForeignFieldsFromLatestFrame() {
        val merged = UsageFields.mergeChat(
            obj("""{"prompt_tokens":1}"""),
            obj("""{"prompt_tokens":5,"extra":true}"""),
        )!!
        assertEquals(
            obj("""{"prompt_tokens":5,"total_tokens":5,"extra":true}"""),
            merged,
        )
    }

    // ── Anthropic / Gemini / Responses 形态 ──

    @Test
    fun anthropicSplitsCacheOutOfInput() {
        val tokens = UsageFields.TokenUsage(prompt = 100, completion = 7, cacheRead = 40, cacheCreation = 20)
        assertEquals(
            obj("""{"input_tokens":40,"output_tokens":7,"cache_read_input_tokens":40,"cache_creation_input_tokens":20}"""),
            tokens.anthropic(),
        )
    }

    @Test
    fun anthropicClampsInputAtZero() {
        val tokens = UsageFields.TokenUsage(prompt = 10, cacheCreation = 15)
        assertEquals(
            obj("""{"input_tokens":0,"output_tokens":0,"cache_read_input_tokens":0,"cache_creation_input_tokens":15}"""),
            tokens.anthropic(),
        )
    }

    @Test
    fun fromGeminiParsesAndDerivesCandidates() {
        // usage.rs 同款黄金数据：candidates=30、thoughts=20 → completion=50
        val usage = UsageFields.fromGemini(
            obj("""{"promptTokenCount":100,"candidatesTokenCount":30,"thoughtsTokenCount":20,"totalTokenCount":150,"cachedContentTokenCount":40}"""),
        )!!
        assertEquals(100L, usage.prompt)
        assertEquals(50L, usage.completion)
        assertEquals(20L, usage.reasoning)
        assertEquals(150L, usage.total)
        assertEquals(40L, usage.cacheRead)
        assertEquals(
            obj("""{"promptTokenCount":100,"candidatesTokenCount":30,"totalTokenCount":150,"cachedContentTokenCount":40,"thoughtsTokenCount":20}"""),
            usage.gemini(),
        )
    }

    @Test
    fun fromGeminiDerivesCandidatesWhenMissing() {
        val usage = UsageFields.fromGemini(obj("""{"promptTokenCount":100,"thoughtsTokenCount":20,"totalTokenCount":150}"""))!!
        assertEquals(50L, usage.completion) // 反推 candidates=30 + thoughts=20
        assertEquals(20L, usage.reasoning)
    }

    @Test
    fun fromGeminiFallsBackToThoughtsWhenDerivedZero() {
        // total − prompt − thoughts = 0 → 不虚构 candidates，completion 只有 thoughts
        val usage = UsageFields.fromGemini(obj("""{"promptTokenCount":100,"thoughtsTokenCount":20,"totalTokenCount":120}"""))!!
        assertEquals(20L, usage.completion)
    }

    @Test
    fun fromGeminiKeepsRawCandidatesWhenDerivedZero() {
        val usage = UsageFields.fromGemini(obj("""{"candidatesTokenCount":0,"promptTokenCount":10,"thoughtsTokenCount":1,"totalTokenCount":13}"""))!!
        // 反推 2 > 0 → completion = 2 + 1
        assertEquals(3L, usage.completion)
    }

    @Test
    fun geminiOmitsZeroCacheAndThoughts() {
        val usage = UsageFields.TokenUsage(prompt = 10, completion = 5)
        assertEquals(
            obj("""{"promptTokenCount":10,"candidatesTokenCount":5,"totalTokenCount":15}"""),
            usage.gemini(),
        )
    }

    @Test
    fun geminiSplitsReasoningFromCandidates() {
        val usage = UsageFields.TokenUsage(prompt = 10, completion = 50, reasoning = 20)
        assertEquals(
            obj("""{"promptTokenCount":10,"candidatesTokenCount":30,"totalTokenCount":60,"thoughtsTokenCount":20}"""),
            usage.gemini(),
        )
    }

    @Test
    fun responsesCarriesDetailsAndCreation() {
        val tokens = UsageFields.TokenUsage(prompt = 10, completion = 5, cacheRead = 4, cacheCreation = 2, reasoning = 3)
        assertEquals(
            obj("""{"input_tokens":10,"output_tokens":5,"total_tokens":15,"input_tokens_details":{"cached_tokens":4},"output_tokens_details":{"reasoning_tokens":3},"cache_creation_input_tokens":2}"""),
            tokens.responses(),
        )
    }

    @Test
    fun toChatUsageMatchesWriteChatOnEmptyObject() {
        val tokens = UsageFields.TokenUsage(prompt = 9, completion = 1, cacheRead = 2)
        assertEquals(tokens.writeChat(obj("{}")).usage, UsageFields.toChatUsage(tokens))
    }
}
