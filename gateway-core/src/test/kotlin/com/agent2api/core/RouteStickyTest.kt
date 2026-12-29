package com.agent2api.core

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话粘滞（对照上游 v3.7.6 `upstream/route_sticky.rs` 全部测试、
 * `route_state.rs` 的会话键测试、`core/routing.rs` 的粘性置顶测试）。
 */
class RouteStickyTest {

    private val TTL = 60_000L

    private fun ttlFor(@Suppress("UNUSED_PARAMETER") model: String): Long = TTL

    // ── 上游 route_sticky.rs 测试移植 ─────────────────────────────

    /** 上游 `forget_removes_only_matching_candidate_in_current_generation`。 */
    @Test
    fun forgetRemovesOnlyMatchingCandidateInCurrentGeneration() {
        val sticky = StickySessions()
        val gen = sticky.generation()
        sticky.bind("k1", "m1", "a1", "test", null, null, 1000, TTL, gen)
        // 候选不匹配时不解绑（避免覆盖新成功绑定的候选）
        sticky.forget("k1", "m1", "a2", gen)
        assertEquals("a1", sticky.lookup("k1", "m1", 1001, TTL))
        // 世代过期时不解绑
        sticky.forget("k1", "m1", "a1", gen + 1)
        assertEquals("a1", sticky.lookup("k1", "m1", 1002, TTL))
        // 匹配候选且同世代时立即解绑
        sticky.forget("k1", "m1", "a1", gen)
        assertNull(sticky.lookup("k1", "m1", 1003, TTL))
    }

    /** 上游 `bind_records_api_key_metadata_in_get_and_list`。 */
    @Test
    fun bindRecordsApiKeyMetadataInGetAndList() {
        val sticky = StickySessions()
        val gen = sticky.generation()
        sticky.bind("k1", "deepseek-v4.1-flash", "acc-1", "header", "key-123", "生产 Key", 1000, TTL, gen)
        val id = stickyEntryId("k1", "deepseek-v4.1-flash")
        val info = sticky.get(id, 1500, ::ttlFor)!!
        assertEquals("key-123", info.apiKeyId)
        assertEquals("生产 Key", info.apiKeyName)
        val listed = sticky.list(null, 1500, ::ttlFor)
        assertEquals(1, listed.size)
        assertEquals("key-123", listed[0].apiKeyId)
        assertEquals("生产 Key", listed[0].apiKeyName)
    }

    /** 上游 `rebind_updates_candidate_and_prevents_stale_generation_clobber`。 */
    @Test
    fun rebindUpdatesCandidateAndPreventsStaleGenerationClobber() {
        val sticky = StickySessions()
        val genBefore = sticky.generation()
        sticky.bind("k1", "m1", "a1", "test", "key-1", "主 Key", 1000, TTL, genBefore)
        val id = stickyEntryId("k1", "m1")
        val rebound = sticky.rebind(id, "a2", 2000, ::ttlFor)!!
        assertEquals("a2", rebound.accountId)
        assertEquals("key-1", rebound.apiKeyId)
        assertNotEquals(genBefore, sticky.generation())
        // 旧世代的在途请求不得覆写或清除新绑定
        sticky.bind("k1", "m1", "a1", "test", "key-1", "主 Key", 2100, TTL, genBefore)
        sticky.forget("k1", "m1", "a2", genBefore)
        assertEquals("a2", sticky.lookup("k1", "m1", 2200, TTL))
    }

    // ── 上游 route_state.rs 会话键测试移植 ────────────────────────

    private fun chatBody() = buildJsonObject {
        put("model", "m")
        put("messages", kotlinx.serialization.json.buildJsonArray {
            add(buildJsonObject {
                put("role", "user")
                put("content", "hello")
            })
        })
    }

    /** 上游 `an_explicit_id_beats_the_content_hash`。 */
    @Test
    fun anExplicitIdBeatsTheContentHash() {
        val body = chatBody()
        val keyed = conversationKey(mapOf("AH-Thread-Id" to "thread-abc"), body)
        val hashed = conversationKey(emptyMap(), body)
        assertEquals("id:thread-abc", keyed)
        assertNotEquals(keyed, hashed)
        assertEquals(16, hashed.length)
        assertTrue(hashed.all(::stickyIsAsciiHexDigit))
    }

    /** 上游 `an_axonhub_trace_id_is_not_a_session_key`。 */
    @Test
    fun anAxonhubTraceIdIsNotASessionKey() {
        val body = chatBody()
        val key = conversationKey(mapOf("AH-Trace-Id" to "at-abc"), body)
        assertEquals(16, key.length)
        assertTrue(key.all(::stickyIsAsciiHexDigit))
        assertEquals("id:thread-abc", conversationKey(mapOf("AH-Thread-Id" to "thread-abc"), body))
        assertEquals("content-hash", conversationSource(mapOf("AH-Trace-Id" to "at-abc"), body))
    }

    /** 上游 `every_source_of_an_explicit_id_is_recognised`（五段提取链，顺序即优先级）。 */
    @Test
    fun everySourceOfAnExplicitIdIsRecognised() {
        val body = chatBody()
        val cases: List<Triple<Map<String, String>, kotlinx.serialization.json.JsonObject, String>> = listOf(
            Triple(mapOf("ah-thread-id" to "thread-abc"), body, "id:thread-abc"),
            Triple(mapOf("x-opencode-session" to "sess-opencode"), body, "id:sess-opencode"),
            Triple(mapOf("x-session-id" to "sess-x"), body, "id:sess-x"),
            Triple(mapOf("x-session-affinity" to "sess-affinity"), body, "id:sess-affinity"),
            Triple(mapOf("session-id" to "sess-codex"), body, "id:sess-codex"),
            Triple(mapOf("x-codex-turn-metadata" to "{\"session_id\":\"sess-turn\"}"), body, "id:sess-turn"),
            Triple(emptyMap(), buildJsonObject { put("prompt_cache_key", "sess-cache") }, "id:sess-cache"),
            Triple(
                emptyMap(),
                buildJsonObject { put("metadata", buildJsonObject { put("user_id", "{\"session_id\":\"sess-claude\"}") }) },
                "id:sess-claude",
            ),
        )
        for ((headers, caseBody, expected) in cases) {
            assertEquals(expected, conversationKey(headers, caseBody))
        }
    }

    /** 上游 `a_malformed_claude_user_id_falls_back_to_the_content_hash`。 */
    @Test
    fun aMalformedClaudeUserIdFallsBackToTheContentHash() {
        val body = buildJsonObject {
            put("model", "m")
            put("messages", kotlinx.serialization.json.buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", "hello")
                })
            })
            put("metadata", buildJsonObject { put("user_id", "随便一个串") })
        }
        val key = conversationKey(emptyMap(), body)
        assertFalse(key.startsWith("id:"))
        assertEquals(16, key.length)
    }

    // ── 上游 routing.rs 置顶测试移植 ──────────────────────────────

    /** 上游 `sticky_pinning_survives_the_base_order_sort`：置顶发生在基础排序之后。 */
    @Test
    fun stickyPinningSurvivesTheBaseOrderSort() {
        // 基础序（Order 策略、按优先级）已把 a3 排最后
        val base = listOf("a1", "a2", "a3")
        val arrangement = arrangeStickyCandidates(base, stickyCandidateId = "a3", stickyBeatsOrder = true)
        assertEquals(listOf("a3", "a1", "a2"), arrangement.ordered)
        assertTrue(arrangement.stickyHit)
        assertEquals(StickyOrderDecision.PINNED, arrangement.decision)
        assertEquals(1, arrangement.hitPosition)
    }

    /** 上游 `sticky_pinning_survives_under_the_provider_strategy`：粘性压过家的优先级。 */
    @Test
    fun stickyPinningSurvivesUnderTheProviderStrategy() {
        // 家内轮询（A 游标=1）：基础序 = a2, a1, b1
        val base = listOf("a2", "a1", "b1")
        val arrangement = arrangeStickyCandidates(base, stickyCandidateId = "b1", stickyBeatsOrder = true)
        assertEquals(listOf("b1", "a2", "a1"), arrangement.ordered)
        assertTrue(arrangement.stickyHit)
    }

    /** 上游 `consumption_priority_yields_sticky_when_another_account_ranks_first`。 */
    @Test
    fun consumptionPriorityYieldsStickyWhenAnotherAccountRanksFirst() {
        // 场景 1：a2 粘住但 a1 排消耗顺序第 1 位 → 不置顶，切到 a1
        val demoted = arrangeStickyCandidates(listOf("a1", "a2"), stickyCandidateId = "a2", stickyBeatsOrder = false)
        assertEquals(listOf("a1", "a2"), demoted.ordered)
        assertFalse(demoted.stickyHit)
        assertEquals(StickyOrderDecision.DEMOTED, demoted.decision)
        assertEquals(2, demoted.hitPosition)
        // 场景 2：a1 本身就是消耗顺序第 1 位 → 粘性继续生效
        val top = arrangeStickyCandidates(listOf("a1", "a2"), stickyCandidateId = "a1", stickyBeatsOrder = false)
        assertEquals(listOf("a1", "a2"), top.ordered)
        assertTrue(top.stickyHit)
        assertEquals(StickyOrderDecision.ALREADY_FIRST, top.decision)
    }

    // ── 边界补充（上游未覆盖的边角）──────────────────────────────

    @Test
    fun entryIdIsDeterministicAsciiCaseInsensitiveForModelOnly() {
        // 模型名 ASCII 大小写不敏感、trim；会话键原样参与
        assertEquals(stickyEntryId("k", "M1"), stickyEntryId("k", " m1 "))
        assertNotEquals(stickyEntryId("k", "m1"), stickyEntryId("K", "m1"))
        assertNotEquals(stickyEntryId("k", "m1"), stickyEntryId("k", "m2"))
        assertEquals(64, stickyEntryId("k", "m1").length)
        assertTrue(isStickyEntryIdFormat(stickyEntryId("k", "m1")))
        assertFalse(isStickyEntryIdFormat("abc"))
    }

    @Test
    fun lookupRequiresNonEmptyKeyAndPositiveTtl() {
        val sticky = StickySessions()
        val gen = sticky.generation()
        sticky.bind("k1", "m1", "a1", "test", null, null, 1000, TTL, gen)
        assertNull(sticky.lookup("", "m1", 1001, TTL))
        assertNull(sticky.lookup("k1", "m1", 1001, 0))
        assertNull(sticky.lookup("k1", "m1", 1001, -1))
        assertEquals("a1", sticky.lookup("k1", "m1", 1001, TTL))
    }

    @Test
    fun bindRejectsEmptyKeyCandidateOrNonPositiveTtl() {
        val sticky = StickySessions()
        val gen = sticky.generation()
        sticky.bind("", "m1", "a1", "test", null, null, 1000, TTL, gen)
        sticky.bind("k1", "m1", "", "test", null, null, 1000, TTL, gen)
        sticky.bind("k1", "m1", "a1", "test", null, null, 1000, 0, gen)
        assertTrue(sticky.list(null, 1001, ::ttlFor).isEmpty())
    }

    @Test
    fun staleGenerationBindIsIgnoredButCurrentGenerationOverwrites() {
        val sticky = StickySessions()
        val oldGen = sticky.generation()
        sticky.bind("k1", "m1", "a1", "test", null, null, 1000, TTL, oldGen)
        sticky.rebind(stickyEntryId("k1", "m1"), "a2", 1100, ::ttlFor)
        val newGen = sticky.generation()
        // 旧世代在途请求不得覆写
        sticky.bind("k1", "m1", "a1", "test", null, null, 1200, TTL, oldGen)
        assertEquals("a2", sticky.lookup("k1", "m1", 1300, TTL))
        // 新世代可以正常续写
        sticky.bind("k1", "m1", "a2", "test", null, null, 1400, TTL, newGen)
        assertEquals("a2", sticky.lookup("k1", "m1", 1500, TTL))
    }

    @Test
    fun lookupRefreshesLastSeenTtlAndHits() {
        val sticky = StickySessions()
        val gen = sticky.generation()
        sticky.bind("k1", "m1", "a1", "test", null, null, 1000, TTL, gen)
        assertEquals("a1", sticky.lookup("k1", "m1", 2000, TTL))
        val info = sticky.get(stickyEntryId("k1", "m1"), 2100, ::ttlFor)!!
        assertEquals(2000L, info.lastSeen)
        assertEquals(1000L, info.createdAt)
        assertEquals(1L, info.hits)
        // 第二次命中 hits 继续 +1
        sticky.lookup("k1", "m1", 2200, TTL)
        assertEquals(2L, sticky.get(stickyEntryId("k1", "m1"), 2300, ::ttlFor)!!.hits)
    }

    @Test
    fun lookupExpiresByStoredTtlAndRebindExpiresByConfiguredTtl() {
        val sticky = StickySessions()
        val gen = sticky.generation()
        sticky.bind("k1", "m1", "a1", "test", null, null, 1000, TTL, gen)
        // 超过记录 TTL → 到期
        assertNull(sticky.lookup("k1", "m1", 1000 + TTL + 1, TTL))
        // rebind 对不存在的条目返回 null 且不动世代
        val before = sticky.generation()
        assertNull(sticky.rebind(stickyEntryId("k1", "m1"), "a2", 3000, ::ttlFor))
        assertEquals(before, sticky.generation())
        // get/list/rebind 按「配置 TTL 与记录 TTL 取小」到期
        sticky.bind("k2", "m1", "a2", "test", null, null, 1000, 60_000, gen)
        assertNull(sticky.get(stickyEntryId("k2", "m1"), 1000 + 5_000 + 1) { 5_000 })
        sticky.bind("k3", "m1", "a3", "test", null, null, 1000, 60_000, gen)
        assertTrue(sticky.list("m1", 3000) { 0 }.isEmpty())
        val rebindable = sticky.rebind(stickyEntryId("k3", "m1"), "a4", 3000) { 0 }
        assertNull(rebindable)
    }

    @Test
    fun rebindAdoptsConfiguredTtlEvenWhenItExtendsTheEntry() {
        val sticky = StickySessions()
        val gen = sticky.generation()
        sticky.bind("k1", "m1", "a1", "test", null, null, 1000, 10_000, gen)
        val rebound = sticky.rebind(stickyEntryId("k1", "m1"), "a2", 2000) { 60_000 }!!
        assertEquals(60_000L, rebound.ttlMs)
        // 新 TTL 下 lookup 不提前到期
        assertEquals("a2", sticky.lookup("k1", "m1", 2000 + 30_000, 60_000))
    }

    @Test
    fun bindWithEmptyApiKeyMetadataKeepsPreviousMetadata() {
        val sticky = StickySessions()
        val gen = sticky.generation()
        sticky.bind("k1", "m1", "a1", "test", "key-1", "主 Key", 1000, TTL, gen)
        // 不带 key 元数据续写 → 保留旧值（上游：key_id 非空才覆盖）
        sticky.bind("k1", "m1", "a1", "test", null, null, 2000, TTL, gen)
        assertEquals("key-1", sticky.get(stickyEntryId("k1", "m1"), 2100, ::ttlFor)!!.apiKeyId)
        // 带 key id 但不带名字 → id 与名字一起被覆盖（上游原样）
        sticky.bind("k1", "m1", "a1", "test", "key-2", null, 2200, TTL, gen)
        val info = sticky.get(stickyEntryId("k1", "m1"), 2300, ::ttlFor)!!
        assertEquals("key-2", info.apiKeyId)
        assertNull(info.apiKeyName)
    }

    @Test
    fun rebindKeepsSourceCreatedAtAndHitsButMovesCandidate() {
        val sticky = StickySessions()
        val gen = sticky.generation()
        sticky.bind("k1", "m1", "a1", "header", null, null, 1000, TTL, gen)
        sticky.lookup("k1", "m1", 1500, TTL)
        val rebound = sticky.rebind(stickyEntryId("k1", "m1"), "a2", 2000, ::ttlFor)!!
        assertEquals("a2", rebound.accountId)
        assertEquals("header", rebound.source)
        assertEquals(1000L, rebound.createdAt)
        assertEquals(1L, rebound.hits)
        assertEquals(2000L, rebound.lastSeen)
    }

    @Test
    fun clearFiltersByIdAndModelAsciiCaseInsensitiveAndAlwaysBumpsGeneration() {
        val sticky = StickySessions()
        val gen = sticky.generation()
        sticky.bind("k1", "M1", "a1", "test", null, null, 1000, TTL, gen)
        sticky.bind("k2", "m1", "a2", "test", null, null, 1000, TTL, gen)
        sticky.bind("k3", "m2", "a3", "test", null, null, 1000, TTL, gen)
        // 按模型过滤：ASCII 大小写不敏感（修正大小写后整条过滤查表语义不变）→ M1 与 m1 都被清掉
        assertEquals(2, sticky.clear(null, "m1"))
        assertNull(sticky.lookup("k1", "M1", 1100, TTL))
        assertNull(sticky.lookup("k2", "m1", 1100, TTL))
        assertEquals("a3", sticky.lookup("k3", "m2", 1100, TTL))
        // 按 id 精确清除：不匹配的 id 不动表
        assertEquals(0, sticky.clear(stickyEntryId("k1", "M1"), null))
        assertEquals(1, sticky.clear(stickyEntryId("k3", "m2"), null))
        assertNull(sticky.lookup("k3", "m2", 1200, TTL))
        // 空表再清也是 0，但世代照样 +1（上游原样）
        val before = sticky.generation()
        assertEquals(0, sticky.clear(null, null))
        assertNotEquals(before, sticky.generation())
    }

    @Test
    fun forgetAndBindNoopOnEmptyInputs() {
        val sticky = StickySessions()
        val gen = sticky.generation()
        sticky.bind("k1", "m1", "a1", "test", null, null, 1000, TTL, gen)
        sticky.forget("", "m1", "a1", gen)
        sticky.forget("k1", "m1", "", gen)
        assertEquals("a1", sticky.lookup("k1", "m1", 1100, TTL))
        assertNull(sticky.rebind("", "a2", 1200, ::ttlFor))
        assertNull(sticky.rebind(stickyEntryId("k1", "m1"), "", 1200, ::ttlFor))
        assertNull(sticky.get("", 1200, ::ttlFor))
    }

    @Test
    fun listSortsByLastSeenDescendingAndFiltersModelAsciiCaseInsensitive() {
        val sticky = StickySessions()
        val gen = sticky.generation()
        sticky.bind("k1", "M1", "a1", "test", null, null, 1000, TTL, gen)
        sticky.bind("k2", "m1", "a2", "test", null, null, 1000, TTL, gen)
        sticky.bind("k3", "m2", "a3", "test", null, null, 1000, TTL, gen)
        sticky.lookup("k1", "M1", 2000, TTL)
        sticky.lookup("k2", "m1", 3000, TTL)
        val listed = sticky.list("m1", 3100, ::ttlFor)
        assertEquals(listOf("a2", "a1"), listed.map { it.accountId })
        // 全量：lastSeen 新的在前（k2 3000 > k1 2000 > k3 1000）
        assertEquals(listOf("a2", "a1", "a3"), sticky.list(null, 3100, ::ttlFor).map { it.accountId })
    }

    @Test
    fun bindOverwritesExistingEntryWithoutGrowingTheTable() {
        val sticky = StickySessions()
        val gen = sticky.generation()
        sticky.bind("old", "m", "a-old", "test", null, null, 1000, TTL, gen)
        sticky.bind("mid", "m", "a-mid", "test", null, null, 2000, TTL, gen)
        // 同键重复 bind 不产生第二条（容量与驱逐见 MAX_ENTRIES，全量灌表放全模块跑批）
        sticky.bind("old", "m", "a-old-2", "test", null, null, 4000, TTL, gen)
        assertEquals("a-old-2", sticky.lookup("old", "m", 4100, TTL))
        assertEquals(2, sticky.list(null, 4200, ::ttlFor).size)
        assertEquals(10_000, StickySessions.MAX_ENTRIES)
    }

    @Test
    fun ttlModeConversionMatchesUpstream() {
        assertEquals(5L * 60 * 1000, stickyTtlMs(StickyMode.AUTO))
        assertEquals(6L * 60 * 60 * 1000, stickyTtlMs(StickyMode.SESSION))
        assertEquals(0L, stickyTtlMs(StickyMode.OFF))
        assertEquals(0L, stickyTtlMs(StickyMode.TURN))
        assertEquals(StickyMode.AUTO, StickyMode.fromId("auto"))
        assertEquals(StickyMode.SESSION, StickyMode.fromId("session"))
        assertEquals(StickyMode.TURN, StickyMode.fromId("turn"))
        assertEquals(StickyMode.OFF, StickyMode.fromId("off"))
        assertEquals(StickyMode.AUTO, StickyMode.fromId("unknown"))
        assertTrue(StickyPriority.fromId("sticky").stickyBeatsOrder)
        assertFalse(StickyPriority.fromId("consumption").stickyBeatsOrder)
        assertTrue(StickyPriority.fromId("unknown").stickyBeatsOrder)
    }

    @Test
    fun ttlHelpersExposeExpiryMath() {
        val sticky = StickySessions()
        sticky.bind("k1", "m1", "a1", "test", null, null, 1000, 60_000, sticky.generation())
        val info = sticky.get(stickyEntryId("k1", "m1"), 1000, ::ttlFor)!!
        assertEquals(61_000L, stickyExpiresAt(info, 60_000))
        assertEquals(30_000L, stickyRemainingMs(info, nowMs = 31_000, effectiveTtlMs = 60_000))
        assertEquals(0L, stickyRemainingMs(info, nowMs = 70_000, effectiveTtlMs = 60_000))
        assertEquals(60_000L, stickyEffectiveTtlMs(info) { 60_000 })
        assertEquals(5_000L, stickyEffectiveTtlMs(info) { 5_000 })
    }

    @Test
    fun rotationDecisionSuppressesRotationOnlyWhenStickyLandsFirst() {
        // 无命中 + 想轮转 → 先推进一格
        assertEquals(
            StickyRotationDecision(advanceBeforePlan = true, advanceAfterPlan = false, stickyFirst = false),
            stickyRotationDecision(wantsRotation = true, stickyLookupHit = null, plannedFirstCandidateId = "a1"),
        )
        // 不轮转 → 都不推进
        assertEquals(
            StickyRotationDecision(advanceBeforePlan = false, advanceAfterPlan = false, stickyFirst = false),
            stickyRotationDecision(wantsRotation = false, stickyLookupHit = null, plannedFirstCandidateId = null),
        )
        // 命中且真的排到第 1 位 → 不轮换
        assertTrue(stickyRotationDecision(true, "a2", "a2").stickyFirst)
        assertFalse(stickyRotationDecision(true, "a2", "a2").advanceAfterPlan)
        // 命中但没排到第 1 位（不可用 / 被垫底 / 让位）→ 照常轮换重排
        val fallback = stickyRotationDecision(true, "a2", "a1")
        assertFalse(fallback.stickyFirst)
        assertTrue(fallback.advanceAfterPlan)
        // 命中但计划为空 → 同样回退到轮换
        assertTrue(stickyRotationDecision(true, "a2", null).advanceAfterPlan)
    }

    @Test
    fun arrangementFallsBackWhenStickyCandidateIsNotEligible() {
        val base = listOf("a1", "a2")
        // 命中的候选被冷却 / 禁用 / 已试过而不可用 → 清单不动，照常选路
        val arrangement = arrangeStickyCandidates(base, stickyCandidateId = "a3", stickyBeatsOrder = true)
        assertEquals(base, arrangement.ordered)
        assertFalse(arrangement.stickyHit)
        assertEquals(StickyOrderDecision.NONE, arrangement.decision)
        assertNull(arrangement.hitPosition)
        // 空命中 / 空候选同样不动
        assertEquals(StickyOrderDecision.NONE, arrangeStickyCandidates(base, null, true).decision)
        assertEquals(StickyOrderDecision.NONE, arrangeStickyCandidates(base, "", true).decision)
    }

    @Test
    fun explicitIdLengthGateFallsBackToContentHash() {
        val longId = "x".repeat(257) // 超过 256 码点 → 当「没有显式标识」
        val body = chatBody()
        val key = conversationKey(mapOf("AH-Thread-Id" to longId), body)
        assertEquals(16, key.length)
        assertFalse(key.startsWith("id:"))
        assertEquals("content-hash", conversationSource(mapOf("AH-Thread-Id" to longId), body))
        // 恰好 256 码点可用（上游用 chars().count() 计数）
        val exact = "y".repeat(256)
        assertEquals("id:$exact", conversationKey(mapOf("AH-Thread-Id" to exact), body))
        // 多码点 emoji 算 1 个码点，但头值含非 ASCII 时先被当「没有」（HTTP 头限制），回落内容哈希
        val emoji = "\uD83D\uDE00".repeat(129)
        assertContentHashFallback(conversationKey(mapOf("AH-Thread-Id" to emoji), body))
        assertEquals("content-hash", conversationSource(mapOf("AH-Thread-Id" to emoji), body))
    }

    @Test
    fun nonAsciiOrControlHeaderValuesAreTreatedAsAbsent() {
        val body = chatBody()
        // 非 ASCII 头值（中文）→ 该头当「没有」，回落内容哈希
        assertContentHashFallback(conversationKey(mapOf("AH-Thread-Id" to "中文值"), body))
        assertEquals("content-hash", conversationSource(mapOf("AH-Thread-Id" to "中文值"), body))
        // 制表符不在可见 ASCII 内 → 同样当「没有」
        assertContentHashFallback(conversationKey(mapOf("ah-thread-id" to "a\tb"), body))
        assertEquals("content-hash", conversationSource(mapOf("ah-thread-id" to "a\tb"), body))
        // 空白 trim 后非空 → 可用；头名大小写不敏感
        assertEquals("id:thread", conversationKey(mapOf("Ah-Thread-Id" to "  thread  "), body))
        // 只有空白 → 当「没有」
        assertContentHashFallback(conversationKey(mapOf("AH-Thread-Id" to "   "), body))
        assertEquals("content-hash", conversationSource(mapOf("AH-Thread-Id" to "   "), body))
    }

    @Test
    fun contentHashIsStableAcrossRoundsAndSensitiveToFirstUserMessage() {
        val body1 = chatBody()
        val body2 = buildJsonObject {
            put("model", "m")
            put("messages", kotlinx.serialization.json.buildJsonArray {
                add(buildJsonObject { put("role", "system"); put("content", "sys") })
                add(buildJsonObject { put("role", "user"); put("content", "hello") })
                add(buildJsonObject { put("role", "user"); put("content", "later") })
            })
        }
        // 后续轮次尾部追加，首条用户消息不变 → 同键（粘性的核心假设）
        assertEquals(conversationKey(emptyMap(), body1), conversationKey(emptyMap(), body2))
        // 首条用户消息被改写 → 换键
        val body3 = buildJsonObject {
            put("model", "m")
            put("messages", kotlinx.serialization.json.buildJsonArray {
                add(buildJsonObject { put("role", "user"); put("content", "hello edited") })
            })
        }
        assertNotEquals(conversationKey(emptyMap(), body1), conversationKey(emptyMap(), body3))
        // 换模型 → 换键
        val body4 = buildJsonObject {
            put("model", "m2")
            put("messages", kotlinx.serialization.json.buildJsonArray {
                add(buildJsonObject { put("role", "user"); put("content", "hello") })
            })
        }
        assertNotEquals(conversationKey(emptyMap(), body1), conversationKey(emptyMap(), body4))
    }

    @Test
    fun contentHashTruncatesLongFirstUserMessageAtUtf8Boundary() {
        // 4KB 边界内的中文（每字 3 字节）：1366 字 = 4098 字节，最后一个字起点 < 4096 → 全保留
        val cjk = "汉".repeat(1366)
        val keyA = conversationKey(emptyMap(), bodyWithUserContent(cjk))
        val keyB = conversationKey(emptyMap(), bodyWithUserContent(cjk + "尾"))
        // 截断发生在码点边界：4098 字节处截断后，追加的「尾」落在截断点之后 → 同键
        assertEquals(keyA, keyB)
        // ASCII 场景：截断在码点边界，4096 字节整不截、第 4097 字节丢弃
        val ascii = "a".repeat(4096)
        val keyC = conversationKey(emptyMap(), bodyWithUserContent(ascii))
        assertEquals(keyC, conversationKey(emptyMap(), bodyWithUserContent(ascii)))
        assertEquals(keyC, conversationKey(emptyMap(), bodyWithUserContent(ascii + "b")))
        // 4095 字节时下一个字符起点 < 4096，被保留 → 多一个字节就换键
        val short = "a".repeat(4095)
        val keyE = conversationKey(emptyMap(), bodyWithUserContent(short))
        val keyF = conversationKey(emptyMap(), bodyWithUserContent(short + "b"))
        assertNotEquals(keyE, keyF)
    }

    private fun bodyWithUserContent(content: String): kotlinx.serialization.json.JsonObject = buildJsonObject {
        put("model", "m")
        put("messages", kotlinx.serialization.json.buildJsonArray {
            add(buildJsonObject { put("role", "user"); put("content", content) })
        })
    }

    @Test
    fun claudeCodeLegacyUserIdShapeIsRecognised() {
        val uuid = "123e4567-e89b-12d3-a456-426614174000"
        val legacy = "user_" + "a".repeat(64) + "_account__session_" + uuid
        assertEquals("id:$uuid", conversationKey(emptyMap(), bodyWithMetadataUserId(legacy)))
        // device 不是 64 hex → 不认
        val badDevice = "user_" + "g".repeat(64) + "_account__session_" + uuid
        assertEquals(16, conversationKey(emptyMap(), bodyWithMetadataUserId(badDevice)).length)
        // tail 不是 UUID 形状 → 不认
        assertEquals(16, conversationKey(emptyMap(), bodyWithMetadataUserId("user_" + "a".repeat(64) + "_account__session_not-uuid")).length)
        // v2 JSON：session_id 空串 → 不认
        val emptySession = "{\"device_id\":\"d\",\"session_id\":\"\"}"
        assertEquals(16, conversationKey(emptyMap(), bodyWithMetadataUserId(emptySession)).length)
        // 坏 JSON → 不认
        assertEquals(16, conversationKey(emptyMap(), bodyWithMetadataUserId("{not json")).length)
        // v2 JSON 里的 session_id 带空白 → trim 后可用
        assertEquals("id:sess", conversationKey(emptyMap(), bodyWithMetadataUserId("{\"session_id\":\" sess \"}")))
    }

    private fun bodyWithMetadataUserId(raw: String): kotlinx.serialization.json.JsonObject = buildJsonObject {
        // 与 chatBody 同形：带 model + 用户消息，回落内容哈希时才有可哈希的会话特征
        put("model", "m")
        put("messages", kotlinx.serialization.json.buildJsonArray {
            add(buildJsonObject {
                put("role", "user")
                put("content", "hello")
            })
        })
        put("metadata", buildJsonObject { put("user_id", raw) })
    }

    /** 内容哈希回落：`id:` 前缀不出现、恰好 16 个小写十六进制字符（上游 `{:016x}`）。 */
    private fun assertContentHashFallback(key: String) {
        assertFalse(key.startsWith("id:"))
        assertEquals(16, key.length)
        assertTrue(key.all(::stickyIsAsciiHexDigit))
    }

    @Test
    fun codexTurnMetadataRequiresWellFormedJsonWithSessionId() {
        val body = chatBody()
        assertEquals(
            "id:sess-turn",
            conversationKey(mapOf("x-codex-turn-metadata" to "{\"session_id\":\"sess-turn\"}"), body),
        )
        // 坏 JSON → 落到下一段（session_id 头）再落内容哈希
        assertEquals(16, conversationKey(mapOf("x-codex-turn-metadata" to "{bad"), body).length)
        // JSON 里没有 session_id → 同样回落
        assertEquals(16, conversationKey(mapOf("x-codex-turn-metadata" to "{\"other\":1}"), body).length)
    }

    @Test
    fun promptCacheKeyMustBeNonEmptyString() {
        assertEquals("id:sess", conversationKey(emptyMap(), buildJsonObject { put("prompt_cache_key", " sess ") }))
        val blankKeyBody = chatBodyWithCacheKey("   ")
        assertEquals(16, conversationKey(emptyMap(), blankKeyBody).length)
        val numericKeyBody = buildJsonObject {
            put("model", "m")
            put("messages", kotlinx.serialization.json.buildJsonArray {
                add(buildJsonObject { put("role", "user"); put("content", "hello") })
            })
            put("prompt_cache_key", 42)
        }
        assertEquals(16, conversationKey(emptyMap(), numericKeyBody).length)
    }

    private fun chatBodyWithCacheKey(value: String) = buildJsonObject {
        put("model", "m")
        put("messages", kotlinx.serialization.json.buildJsonArray {
            add(buildJsonObject { put("role", "user"); put("content", "hello") })
        })
        put("prompt_cache_key", value)
    }

    @Test
    fun contentHashFallsBackToEmptyStringWithoutUserMessage() {
        // 没有 messages / 没有用户消息 → 空键（调用方按「不粘」处理）
        assertEquals("", conversationKey(emptyMap(), buildJsonObject { put("model", "m") }))
        assertEquals("", conversationKey(emptyMap(), buildJsonObject {
            put("model", "m")
            put("messages", kotlinx.serialization.json.buildJsonArray {
                add(buildJsonObject { put("role", "system"); put("content", "sys") })
            })
        }))
        // 有用户消息但 content 缺失 → material = "null"（JsonNull 的字符串形态），仍有键
        val key = conversationKey(emptyMap(), buildJsonObject {
            put("model", "m")
            put("messages", kotlinx.serialization.json.buildJsonArray {
                add(buildJsonObject { put("role", "user") })
            })
        })
        assertEquals(16, key.length)
        // 非 JSON 对象的 message 形态不参与（role 读不出来）
        assertEquals("", conversationKey(emptyMap(), buildJsonObject {
            put("model", "m")
            put("messages", kotlinx.serialization.json.buildJsonArray {
                add(kotlinx.serialization.json.JsonPrimitive("just a string"))
            })
        }))
    }

    @Test
    fun conversationSourceLabelsMatchExtractionChain() {
        val body = chatBody()
        assertEquals("AH-Thread-Id", conversationSource(mapOf("AH-Thread-Id" to "t"), body))
        assertEquals("X-Opencode-Session", conversationSource(mapOf("X-Opencode-Session" to "t"), body))
        assertEquals("X-Session-Id", conversationSource(mapOf("X-Session-Id" to "t"), body))
        assertEquals("X-Session-Affinity", conversationSource(mapOf("X-Session-Affinity" to "t"), body))
        assertEquals("prompt_cache_key", conversationSource(emptyMap(), buildJsonObject {
            put("prompt_cache_key", "k")
            put("messages", kotlinx.serialization.json.buildJsonArray {
                add(buildJsonObject { put("role", "user"); put("content", "hi") })
            })
        }))
        assertEquals("Claude Code", conversationSource(emptyMap(), bodyWithMetadataUserId("{\"session_id\":\"s\"}")))
        assertEquals("Codex", conversationSource(mapOf("session_id" to "s"), body))
        assertEquals("content-hash", conversationSource(emptyMap(), body))
    }
}
