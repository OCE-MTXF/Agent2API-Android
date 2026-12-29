package com.agent2api.core

import com.agent2api.core.UpstreamRotation.CooldownKeys
import com.agent2api.core.UpstreamRotation.Plan
import com.agent2api.core.UpstreamRotation.PlanEntry
import com.agent2api.core.UpstreamRotation.RotationAccount
import com.agent2api.core.UpstreamRotation.RoutingSettings
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 上游选路纯内核测试（对照源 `core/upstream/rotate.rs` 与 `core/routing.rs`）。
 *
 * 前 7 条是 `rotate.rs::tests`（:1329-1465）的逐条移植，用例名转 CamelCase；
 * 其余为本端口补齐的边界：决策快照形状 / 摘要聚合 / 三来源冷却取最大 /
 * 回落请求名的 ASCII 忽略大小写 / 缓存的真名解析 / 连接计数饱和等。
 */
class UpstreamRotationTest {

    // ── 源测试同名夹具（rotate.rs :1335-1420）────────────────────────

    /** 造一条带限额冷却的账号记录（形状与 `mark_rate_limited` 落盘的一致） */
    private fun limited(id: String, provider: String, model: String, resetAt: Long) = RotationAccount(
        id = id,
        provider = provider,
        enabled = true,
        rateLimitsResetAt = mapOf(model to resetAt),
    )

    private fun unlimited(id: String, provider: String) = RotationAccount(
        id = id,
        provider = provider,
        enabled = true,
    )

    private fun planEntry(
        id: String,
        provider: String,
        state: String = UpstreamRotation.STATE_USABLE,
        reason: String = "顺序优先",
    ) = PlanEntry(id = id, provider = provider, state = state, reason = reason)

    private val settings = RoutingSettings(strategy = "rotate", sticky = "sticky", priority = "priority")

    // ── rotate.rs::tests 逐条移植 ─────────────────────────────────────

    /** 取**最早**的恢复时刻（不是最晚）：客户端该睡到第一个可能恢复的点 */
    @Test
    fun theEarliestResetWins() {
        val keys = CooldownKeys("Qwen/Qwen3.8-Flash-Next")
        val now = 1_000_000L
        val accounts = listOf(
            limited("a", "modelscope", "Qwen/Qwen3.8-Flash-Next", now + 600_000),
            limited("b", "modelscope", "Qwen/Qwen3.8-Flash-Next", now + 60_000),
            limited("c", "modelscope", "Qwen/Qwen3.8-Flash-Next", now + 300_000),
        )
        assertEquals(now + 60_000, UpstreamRotation.earliestLimitResetAtIn(accounts, keys, now))
    }

    /** 没有处在冷却期的账号 → 0（调用方据此退回原句，不拼「最早…恢复」） */
    @Test
    fun noFutureResetReportsZero() {
        val keys = CooldownKeys("m")
        val now = 1_000_000L
        assertEquals(0L, UpstreamRotation.earliestLimitResetAtIn(emptyList(), keys, now))
        assertEquals(0L, UpstreamRotation.earliestLimitResetAtIn(listOf(unlimited("a", "modelscope")), keys, now))
    }

    /** **已过期**的冷却不算数（记录还在但时刻已过 = 未限额，与 `rate_limit_reset_at` 的口径一致） */
    @Test
    fun anExpiredCooldownIsNotCounted() {
        val keys = CooldownKeys("m")
        val now = 1_000_000L
        val accounts = listOf(
            limited("a", "modelscope", "m", now - 1),
            limited("b", "modelscope", "m", now),
        )
        assertEquals(0L, UpstreamRotation.earliestLimitResetAtIn(accounts, keys, now))
    }

    /** 冷却**按模型**分键：别的模型的冷却不该影响本模型的「还要等多久」 */
    @Test
    fun anotherModelsCooldownIsIgnored() {
        val keys = CooldownKeys("m")
        val now = 1_000_000L
        val accounts = listOf(limited("a", "modelscope", "other-model", now + 600_000))
        assertEquals(0L, UpstreamRotation.earliestLimitResetAtIn(accounts, keys, now))
    }

    /** 多账号时取全体最早（这条覆盖的是「取 min 而不是取第一个」） */
    @Test
    fun theMinimumSpansAllAccounts() {
        val keys = CooldownKeys("m")
        val now = 1_000_000L
        val accounts = listOf(
            limited("a", "modelscope", "m", now + 900_000),
            unlimited("b", "modelscope"),
            limited("c", "modelscope", "m", now + 120_000),
            limited("d", "modelscope-intl", "m", now + 500_000),
        )
        assertEquals(now + 120_000, UpstreamRotation.earliestLimitResetAtIn(accounts, keys, now))
    }

    @Test
    fun contextFailoverReranksLargerWindowFirstThenUnknownThenSmallerAndKeepsBusyTail() {
        val ordered = listOf(
            planEntry("acc-small", "p-131k", "usable"),
            planEntry("acc-unknown-1", "p-unknown-1", "usable"),
            planEntry("acc-mid", "p-512k", "usable"),
            planEntry("acc-big", "p-1m", "usable"),
            planEntry("acc-unknown-2", "p-unknown-2", "usable"),
            planEntry("acc-busy-big", "p-2m-busy", "concurrency"),
        )
        val result = UpstreamRotation.rerankForContextFailoverWith(ordered, 272_000) { entry ->
            when (entry.provider) {
                "p-131k" -> 131_072L
                "p-512k" -> 524_288L
                "p-1m" -> 1_048_576L
                "p-2m-busy" -> 2_097_152L
                else -> null
            }
        }
        val ids = result.map { it.id }
        assertEquals(
            listOf(
                "acc-big",
                "acc-mid",
                "acc-unknown-1",
                "acc-unknown-2",
                "acc-small",
                "acc-busy-big",
            ),
            ids,
        )
        assertTrue(result[0].reason.contains("上下文超限顺延"))
        assertFalse(result[2].reason.contains("上下文超限顺延"))
        // 只有 reason 追加后缀，其余字段原样；调用方入参不被改写（纯函数）。
        assertEquals("顺序优先；上下文超限顺延，优先尝试更大窗口（1048576）", result[0].reason)
        assertEquals("顺序优先", result[2].reason)
        assertEquals("acc-busy-big", result[5].id)
        assertEquals("顺序优先", ordered[0].reason)
    }

    @Test
    fun contextFailoverPreservesOriginalOrderWhenWindowsTie() {
        val ordered = listOf(
            planEntry("acc-a", "p-a", "usable"),
            planEntry("acc-b", "p-b", "usable"),
        )
        val result = UpstreamRotation.rerankForContextFailoverWith(ordered, 272_000) { 1_000_000L }
        assertEquals(listOf("acc-a", "acc-b"), result.map { it.id })
        // 两者窗口都 > floor 且可用 → 两条原因都追加后缀（源按 caps[idx] 判定，不看是否真的移动）。
        assertTrue(result[0].reason.contains("上下文超限顺延"))
        assertTrue(result[1].reason.contains("上下文超限顺延"))
    }

    // ── 冷却键与三来源冷却（routing.rs :74-168）──────────────────────

    @Test
    fun cooldownKeyPrefersAccountModelThenProviderResolution() {
        val keys = CooldownKeys("alias", mapOf("ms" to "wire-ms", "other" to "wire-other"))
        assertEquals("wire-ms", keys.forProvider("ms"))
        assertEquals("wire-other", keys.forProvider("other"))
        assertEquals("alias", keys.forProvider("unknown"))
        assertEquals("alias", keys.forProvider(""))
        assertEquals("wire-ms", keys.forAccount("ms", null))
        // 账号上带 routingModel 时覆盖按家解析的结果（candidate_model 口径）。
        assertEquals("acc-model", keys.forAccount("ms", "acc-model"))
        // 请求名为空时按来源原样返回（for_provider 的第一道短路）。
        assertEquals("", CooldownKeys("", mapOf("ms" to "wire-ms")).forProvider("ms"))
        assertEquals("m", CooldownKeys("m").forAccount("", null))
    }

    @Test
    fun rateLimitResetAtTakesMaxFutureAcrossThreeSourcesAndUsesResolvedKey() {
        val keys = CooldownKeys("alias", mapOf("p" to "wire-p"))
        val now = 1_000_000L
        val account = RotationAccount(
            id = "a",
            provider = "p",
            routingCooldownResetAt = now + 1_000,
            providerCooldownResetAt = now + 5_000,
            rateLimitsResetAt = mapOf("wire-p" to now + 3_000, "alias" to now + 9_000),
        )
        assertEquals(now + 5_000, UpstreamRotation.rateLimitResetAt(account, keys, now))
        assertTrue(UpstreamRotation.isRateLimited(account, keys, now))

        // 全部已过期（含恰等于 now）→ 0（当前可用）。
        val expired = RotationAccount(
            id = "a",
            provider = "p",
            routingCooldownResetAt = now,
            providerCooldownResetAt = now - 1,
            rateLimitsResetAt = mapOf("wire-p" to now - 5),
        )
        assertEquals(0L, UpstreamRotation.rateLimitResetAt(expired, keys, now))
        assertFalse(UpstreamRotation.isRateLimited(expired, keys, now))

        // 账号级 routingModel 覆盖：冷却键查 "acc-model" 而不是按家解析的 "wire-p"。
        val overridden = RotationAccount(
            id = "a",
            provider = "p",
            model = "acc-model",
            rateLimitsResetAt = mapOf("acc-model" to now + 7_000, "wire-p" to now + 9_000),
        )
        assertEquals(now + 7_000, UpstreamRotation.rateLimitResetAt(overridden, keys, now))
    }

    // ── 可用性 / 并发 / RPM（routing.rs :172-287）────────────────────

    @Test
    fun accountUsabilityChecksDisabledReloginThenRateLimitInOrder() {
        val keys = CooldownKeys("m")
        val now = 1_000_000L
        val disabledAndRelogin = RotationAccount(id = "a", provider = "p", enabled = false, needsRelogin = true)
        assertEquals("disabled", UpstreamRotation.accountUsability(disabledAndRelogin, keys, now))

        val reloginAndLimited = RotationAccount(
            id = "a", provider = "p", needsRelogin = true, rateLimitsResetAt = mapOf("m" to now + 1_000),
        )
        assertEquals("needs-relogin", UpstreamRotation.accountUsability(reloginAndLimited, keys, now))

        val limitedAccount = RotationAccount(
            id = "a", provider = "p", rateLimitsResetAt = mapOf("m" to now + 1_000),
        )
        assertEquals("rate-limit", UpstreamRotation.accountUsability(limitedAccount, keys, now))

        assertEquals("usable", UpstreamRotation.accountUsability(unlimited("a", "p"), keys, now))
    }

    @Test
    fun concurrencyAndRpmLimitsTreatZeroAsUnlimitedAndMissingCountAsIdle() {
        val unlimitedConcurrency = RotationAccount(id = "a", provider = "p", maxConcurrent = 0)
        assertFalse(UpstreamRotation.atConcurrencyLimit(unlimitedConcurrency, mapOf("a" to 99)))
        assertFalse(UpstreamRotation.atConcurrencyLimit(RotationAccount(id = "a", provider = "p", maxConcurrent = 2), emptyMap()))

        val capped = RotationAccount(id = "a", provider = "p", maxConcurrent = 2)
        assertFalse(UpstreamRotation.atConcurrencyLimit(capped, mapOf("a" to 1)))
        assertTrue(UpstreamRotation.atConcurrencyLimit(capped, mapOf("a" to 2)))
        assertTrue(UpstreamRotation.atConcurrencyLimit(capped, mapOf("a" to 3)))

        val rpmCapped = RotationAccount(id = "a", provider = "p", maxRpm = 3)
        assertFalse(UpstreamRotation.atRpmLimit(RotationAccount(id = "a", provider = "p", maxRpm = 0), mapOf("a" to 99)))
        assertFalse(UpstreamRotation.atRpmLimit(rpmCapped, mapOf("a" to 2)))
        assertTrue(UpstreamRotation.atRpmLimit(rpmCapped, mapOf("a" to 3)))
        assertTrue(UpstreamRotation.atRpmLimit(rpmCapped, mapOf("a" to 4)))
    }

    // ── 尝试键 / 账号键（routing_groups.rs :127-133）─────────────────

    @Test
    fun attemptKeyPrefersCandidateIdAndAccountKeySplitsMemberPrefix() {
        assertEquals("cand-1", UpstreamRotation.attemptKey("cand-1", "acc-1"))
        assertEquals("acc-1", UpstreamRotation.attemptKey(null, "acc-1"))
        assertEquals("acc-1", UpstreamRotation.accountKey("member-1\u0000acc-1"))
        assertEquals("plain", UpstreamRotation.accountKey("plain"))
        val entry = PlanEntry(id = "acc-1", provider = "p", state = "usable", reason = "r", candidateId = "cand-1")
        assertEquals("cand-1", entry.attemptKey())
        assertEquals("acc-2", PlanEntry(id = "acc-2", provider = "p", state = "usable", reason = "r").attemptKey())
    }

    // ── 兜底选号（select_target_account_sync :551-579）───────────────

    @Test
    fun pickBestEffortAccountSkipsTriedReloginBusyAndRpmLimitedAndTakesEarliestReset() {
        val keys = CooldownKeys("m")
        val now = 1_000_000L
        val pool = listOf(
            RotationAccount(id = "tried", provider = "p", candidateId = "cand-tried", rateLimitsResetAt = mapOf("m" to now + 1)),
            RotationAccount(id = "relogin", provider = "p", needsRelogin = true, rateLimitsResetAt = mapOf("m" to now + 2)),
            RotationAccount(id = "full", provider = "p", maxConcurrent = 1, rateLimitsResetAt = mapOf("m" to now + 3)),
            RotationAccount(id = "rpm", provider = "p", maxRpm = 1, rateLimitsResetAt = mapOf("m" to now + 4)),
            limited("late", "p", "m", now + 5_000),
            limited("early", "p", "m", now + 2_000),
            unlimited("idle-a", "p"),
            unlimited("idle-b", "p"),
        )
        val picked = UpstreamRotation.pickBestEffortAccount(
            accounts = pool,
            keys = keys,
            connectionCounts = mapOf("full" to 1),
            rpmUsed = mapOf("rpm" to 1),
            triedKeys = listOf("cand-tried"),
            now = now,
        )
        assertEquals("early", picked?.id)

        // 并列取候选池里靠前者（源 `reset < best_reset` 严格小于）。
        // 并列必须用**有限**恢复时刻：未限额账号在源里折算成 f64::INFINITY。
        val tie = UpstreamRotation.pickBestEffortAccount(
            accounts = listOf(
                limited("first", "p", "m", now + 7_000),
                limited("second", "p", "m", now + 7_000),
            ),
            keys = keys,
            now = now,
        )
        assertEquals("first", tie?.id)

        // 未限额（reset == 0）→ +∞，`+∞ < +∞` 不成立：兜底只挑「正在冷却、
        // 最早恢复」的账号；健康账号由一级选路负责，不归兜底。
        assertNull(
            UpstreamRotation.pickBestEffortAccount(
                accounts = listOf(unlimited("idle-a", "p"), unlimited("idle-b", "p")),
                keys = keys,
                now = now,
            ),
        )

        // 无候选 / 全被跳过 → null。
        assertNull(UpstreamRotation.pickBestEffortAccount(emptyList(), keys, now = now))
        assertNull(
            UpstreamRotation.pickBestEffortAccount(
                accounts = listOf(RotationAccount(id = "x", provider = "p", needsRelogin = true)),
                keys = keys,
                now = now,
            ),
        )
    }

    @Test
    fun pickBestEffortAccountKeepsReloginAccountOnlyWhenPinned() {
        val keys = CooldownKeys("m")
        val now = 1_000_000L
        val pool = listOf(
            RotationAccount(id = "relogin", provider = "p", needsRelogin = true, rateLimitsResetAt = mapOf("m" to now + 1_000)),
            unlimited("idle", "p"),
        )
        // 未钉住：needsRelogin 被跳过，而 "idle" 未限额（+∞）不参与兜底 → null。
        assertNull(UpstreamRotation.pickBestEffortAccount(pool, keys, now = now))
        // 钉住：不再跳过 needsRelogin，且它是唯一有限恢复时刻的账号 → 选它。
        assertEquals("relogin", UpstreamRotation.pickBestEffortAccount(pool, keys, pinned = true, now = now)?.id)
    }

    // ── 上下文窗口读取与回落（rotate.rs :149-233）────────────────────

    @Test
    fun declaredMaxInputTokensRejectsUnknownAndNonPositiveAndFallsBackToRequestName() {
        val maxInputTokens = mapOf(
            "p/alias" to 128_000L,
            "p/wire-1" to 0L, // 无效值 → 当缺失，触发回落请求名
            "p/wire-2" to 200_000L,
            "p/alias-2" to 0L,
        )
        val lookup: (String, String) -> Long? = { provider, model -> maxInputTokens["$provider/$model"] }

        assertEquals(128_000L, UpstreamRotation.declaredMaxInputTokens("p", "alias", lookup))
        assertNull(UpstreamRotation.declaredMaxInputTokens("", "alias", lookup))
        assertNull(UpstreamRotation.declaredMaxInputTokens("p", "", lookup))
        assertNull(UpstreamRotation.declaredMaxInputTokens("p", "unknown", lookup))
        assertNull(UpstreamRotation.declaredMaxInputTokens("p", "wire-1", lookup))
        assertEquals(200_000L, UpstreamRotation.declaredMaxInputTokensForTarget(CooldownKeys("alias", mapOf("p" to "wire-2")), "p", null, lookup))
        // 真名无效 → 回落请求名。
        assertEquals(128_000L, UpstreamRotation.declaredMaxInputTokensForTarget(CooldownKeys("alias", mapOf("p" to "wire-1")), "p", null, lookup))

        // 账号级 routingModel 覆盖（此时不再按家解析）。
        val keys = CooldownKeys("alias", mapOf("p" to "wire-1"))
        assertEquals(200_000L, UpstreamRotation.declaredMaxInputTokensForTarget(keys, "p", "wire-2", lookup))

        // 真名与请求名仅 ASCII 大小写不同 → 视为同名，不回落（不重复查同一条）。
        val sameNameLookups = mutableListOf<Pair<String, String>>()
        val sameName = CooldownKeys("Alias-2", mapOf("p" to "alias-2"))
        assertNull(
            UpstreamRotation.declaredMaxInputTokensForTarget(sameName, "p", null) { provider, model ->
                sameNameLookups += provider to model
                // 真名记为无效；若错误地回落请求名会查到 777。
                if (model == "Alias-2") 777L else 0L
            },
        )
        assertEquals(listOf("p" to "alias-2"), sameNameLookups)
    }

    @Test
    fun rerankForContextFailoverResolvesWireFallbackAndCachesPerProviderWire() {
        val keys = CooldownKeys("alias", mapOf("p" to "wire-alias"))
        val calls = mutableListOf<Pair<String, String>>()
        val lookup: (String, String) -> Long? = { provider, model ->
            calls += provider to model
            when (provider to model) {
                "p" to "wire-alias" -> 0L           // 真名无效 → 回落 "alias"
                "p" to "alias" -> 400_000L
                "p" to "wire-b" -> 1_000_000L
                else -> null
            }
        }
        val entries = listOf(
            planEntry("a1", "p", "usable"),
            PlanEntry(id = "b", provider = "p", state = "usable", reason = "顺序优先", model = "wire-b"),
            planEntry("a2", "p", "usable"),
            planEntry("busy", "p", "rate-limit"),
        )
        val result = UpstreamRotation.rerankForContextFailover(entries, 272_000, keys, lookup)

        assertEquals(listOf("b", "a1", "a2", "busy"), result.map { it.id })
        assertTrue(result[0].reason.contains("（1000000）"))
        assertTrue(result[1].reason.contains("（400000）"))
        assertTrue(result[2].reason.contains("（400000）"))

        // 缓存键 = (provider, wire)：a1/a2/busy 共用 (p, wire-alias)，只查一次（真名 + 回落请求名各一次）。
        assertEquals(1, calls.count { it == ("p" to "wire-alias") })
        assertEquals(1, calls.count { it == ("p" to "alias") })
        // b 自带 routingModel="wire-b"：直接命中，不回落。
        assertEquals(1, calls.count { it == ("p" to "wire-b") })
        assertEquals(3, calls.size)
    }

    // ── 决策快照（rotate.rs :1167-1202）───────────────────────────────

    @Test
    fun decisionSnapshotCarriesOrderBlockedReasonCountsAndTotalCounts() {
        val ordered = listOf(
            PlanEntry(
                id = "acc-a",
                name = "账号A",
                provider = "p1",
                state = "usable",
                reason = "顺序优先",
                candidateId = "cand-a",
                memberId = "member-1",
                model = "wire-a",
            ),
            planEntry("acc-b", "p2", "concurrency", "并发已满，排队等待"),
        )
        val blocked = listOf(
            planEntry("acc-c", "p3", "disabled", "账号已禁用"),
            planEntry("acc-d", "p4", "disabled", "账号已禁用"),
            planEntry("acc-e", "p5", "cooldown", "限额冷却中"),
        )
        val decision = UpstreamRotation.buildDecision(
            Plan(ordered = ordered, blocked = blocked, stickyHit = true),
            settings,
        )
        assertEquals("acc-a", decision.picked)
        assertEquals(true, decision.stickyHit)
        assertEquals(2, decision.orderedTotal)
        assertEquals(3, decision.blockedTotal)
        assertEquals(1, decision.queuedTotal)
        // blockedByReason 只统计 blocked，按状态字典序。
        assertEquals(listOf("cooldown", "disabled"), decision.blockedByReason.keys.toList())
        assertEquals(mapOf("cooldown" to 1, "disabled" to 2), decision.blockedByReason)

        val json = decision.toJson()
        assertEquals("rotate", json.str("strategy"))
        assertEquals("sticky", json.str("sticky"))
        assertEquals("priority", json.str("priority"))
        assertEquals(jsonBool(true), json["stickyHit"])
        assertEquals("acc-a", json.str("picked"))
        assertEquals(1L, json.long("queuedTotal"))
        assertEquals(2L, json.long("orderedTotal"))
        assertEquals(3L, json.long("blockedTotal"))

        val orderedJson = json.arr("ordered")!!
        val first = orderedJson[0] as JsonObject
        assertEquals("acc-a", first.str("id"))
        assertEquals("账号A", first.str("name"))
        assertEquals("p1", first.str("provider"))
        assertEquals("cand-a", first.str("candidateId"))
        assertEquals("member-1", first.str("memberId"))
        assertEquals("wire-a", first.str("model"))
        assertEquals("usable", first.str("state"))
        assertEquals("顺序优先", first.str("reason"))
        val second = orderedJson[1] as JsonObject
        assertEquals("acc-b", second.str("candidateId"))
        // 缺失字段序列化为 null（源 Option 的 None → Value::Null）。
        assertEquals(JsonNull, second["memberId"])
        assertEquals(JsonNull, second["model"])
        assertEquals(3, json.arr("blocked")!!.size)
        val byReason = json.obj("blockedByReason")!!
        assertEquals(listOf("cooldown", "disabled"), byReason.keys.toList())
        assertEquals(1L, byReason.long("cooldown"))
        assertEquals(2L, byReason.long("disabled"))
    }

    @Test
    fun decisionTruncatesOrderedAndBlockedToTwelveButKeepsTotalsAndEmptyPicked() {
        val ordered = (1..13).map { planEntry("o$it", "p", "usable") }
        val blocked = (1..14).map { planEntry("b$it", "p", "disabled", "账号已禁用") }
        val decision = UpstreamRotation.buildDecision(Plan(ordered = ordered, blocked = blocked), settings)
        assertEquals(12, decision.ordered.size)
        assertEquals(12, decision.blocked.size)
        assertEquals(13, decision.orderedTotal)
        assertEquals(14, decision.blockedTotal)
        assertEquals("o1", decision.picked)

        // 没有 usable 条目 → picked 为空串（源 unwrap_or_default）。
        val noneUsable = UpstreamRotation.buildDecision(
            Plan(ordered = listOf(planEntry("q", "p", "concurrency", "并发已满，排队等待"))),
            settings,
        )
        assertEquals("", noneUsable.picked)
        assertEquals(1, noneUsable.queuedTotal) // queuedTotal 仍统计排队条目
        assertEquals("", noneUsable.toJson().str("picked"))
    }

    // ── 摘要聚合（rotate.rs :1205-1216）───────────────────────────────

    @Test
    fun summarizeBlockedAggregatesBlockedAndQueuedByStateInSortedOrder() {
        val plan = Plan(
            ordered = listOf(
                planEntry("ok", "p", "usable"),
                planEntry("q1", "p", "rate-limit", "速率已满，排队等待"),
                planEntry("q2", "p", "concurrency", "并发已满，排队等待"),
            ),
            blocked = listOf(
                planEntry("d1", "p", "disabled", "账号已禁用"),
                planEntry("d2", "p", "disabled", "另一条原因不采用"),
                planEntry("c1", "p", "cooldown", "限额冷却中"),
            ),
        )
        val summary = UpstreamRotation.summarizeBlocked(plan)
        assertEquals(
            listOf(
                "并发已满，排队等待（1 个）",
                "限额冷却中（1 个）",
                "账号已禁用（2 个）",
                "速率已满，排队等待（1 个）",
            ),
            summary,
        )
    }

    // ── 连接计数 / 换号门闸（rotate.rs :1079-1093）────────────────────

    @Test
    fun requestConnectionCountsSubtractsOnlyLastTriedGroupSlotAndSaturatesAtZero() {
        val keys = listOf("member-1\u0000acc-a", "member-2\u0000acc-b")
        val counts = mapOf("acc-a" to 2, "acc-b" to 1, "acc-c" to 0)

        // group=false：原样返回。
        assertEquals(counts, UpstreamRotation.requestConnectionCounts(counts, keys, group = false))
        // tried 为空：原样返回。
        assertEquals(counts, UpstreamRotation.requestConnectionCounts(counts, emptyList(), group = true))
        // 只动最后一环（acc-b），不碰 acc-a。
        val adjusted = UpstreamRotation.requestConnectionCounts(counts, keys, group = true)
        assertEquals(2, adjusted["acc-a"])
        assertEquals(0, adjusted["acc-b"])
        assertEquals(0, adjusted["acc-c"])
        // 入参不被修改，返回新表。
        assertEquals(1, counts["acc-b"])

        // 饱和到 0：计数为 0 不出现负数；计数缺失不补键。
        val zero = UpstreamRotation.requestConnectionCounts(mapOf("acc-b" to 0), listOf("m\u0000acc-b"), true)
        assertEquals(0, zero["acc-b"])
        val missing = UpstreamRotation.requestConnectionCounts(mapOf("acc-a" to 2), listOf("m\u0000acc-b"), true)
        assertFalse(missing.containsKey("acc-b"))
        assertEquals(2, missing["acc-a"])
        // 无分隔符的尝试键按账号 id 原样处理。
        assertEquals(1, UpstreamRotation.requestConnectionCounts(mapOf("acc-a" to 2), listOf("acc-a"), true)["acc-a"])
    }

    @Test
    fun allowsRouteSkipIsFalseOnlyWhenExplicitlyDisabled() {
        assertTrue(UpstreamRotation.allowsRouteSkip(null))
        assertTrue(UpstreamRotation.allowsRouteSkip(true))
        assertFalse(UpstreamRotation.allowsRouteSkip(false))
    }

    // ── 代理提示 / 决策打标（rotate.rs :913-951）──────────────────────

    @Test
    fun proxyNoticeMergesStoredErrorAndResolutionErrorWithResolutionPriority() {
        assertEquals(
            "账号「账号A」代理不可用，本次直连: timeout",
            UpstreamRotation.proxyNoticeFor("账号A", proxyError = "timeout"),
        )
        // 现场解析失败优先于存储里的旧 error。
        assertEquals(
            "账号代理不可用（bad proxy url），本次回退直连",
            UpstreamRotation.proxyNoticeFor("账号A", proxyError = "timeout", proxyResolutionError = "bad proxy url"),
        )
        assertEquals(
            "账号代理不可用（bad proxy url），本次回退直连",
            UpstreamRotation.proxyNoticeFor("账号A", proxyError = null, proxyResolutionError = "bad proxy url"),
        )
        assertNull(UpstreamRotation.proxyNoticeFor("账号A"))
    }

    @Test
    fun withPickedWritesPickedAndPickedCandidateIntoDecisionCopy() {
        val decision = UpstreamRotation.buildDecision(
            Plan(ordered = listOf(planEntry("acc-a", "p"))),
            settings,
        ).toJson()
        assertEquals("acc-a", decision.str("picked"))
        assertNull(decision.str("pickedCandidate"))

        val rawTagged = UpstreamRotation.withPicked(decision, "acc-a", "member-1\u0000acc-a")
        assertNotNull(rawTagged)
        val tagged = rawTagged!!
        assertEquals("acc-a", tagged.str("picked"))
        assertEquals("member-1\u0000acc-a", tagged.str("pickedCandidate"))
        // 原快照不被改写。
        assertNull(decision.str("pickedCandidate"))
        assertNull(UpstreamRotation.withPicked(null, "acc-a", "cand-a"))
    }

    // ── 限额事件载荷（rotate.rs :1299-1327）───────────────────────────

    @Test
    fun limitEventPayloadDefaultsStatusTo429AndNullsOptionalFields() {
        val payload = UpstreamRotation.limitEventPayload(
            model = "m",
            provider = "modelscope",
            from = "acc-a",
            to = null,
            priority = null,
            statusCode = 0,
            code = null,
            resetAt = 1_000_500L,
            formatResetText = { "fmt:$it" },
        )
        assertEquals("m", payload.str("model"))
        assertEquals("modelscope", payload.str("provider"))
        assertEquals("acc-a", payload.str("from"))
        assertEquals("", payload.str("to"))
        assertEquals(JsonNull, payload["priority"])
        assertEquals(429L, payload.long("status"))
        assertEquals(JsonNull, payload["code"])
        assertEquals(1_000_500L, payload.long("resetAt"))
        assertEquals("fmt:1000500", payload.str("resetAtText"))

        val explicit = UpstreamRotation.limitEventPayload(
            model = "m",
            provider = "p",
            from = null,
            to = "acc-b",
            priority = 2,
            statusCode = 503,
            code = 1234,
            resetAt = 0,
            formatResetText = { error("resetAt == 0 不应调用格式化") },
        )
        assertEquals("", explicit.str("from"))
        assertEquals("acc-b", explicit.str("to"))
        assertEquals(2L, explicit.long("priority"))
        assertEquals(503L, explicit.long("status"))
        assertEquals(1234L, explicit.long("code"))
        assertEquals(0L, explicit.long("resetAt"))
        assertEquals("", explicit.str("resetAtText"))

        // 默认格式化走 GatewayError.formatResetAtText。
        val defaultFormat = UpstreamRotation.limitEventPayload(model = "m", provider = "p", resetAt = 1_000_000L)
        assertEquals(GatewayError.formatResetAtText(1_000_000L), defaultFormat.str("resetAtText"))
    }
}
