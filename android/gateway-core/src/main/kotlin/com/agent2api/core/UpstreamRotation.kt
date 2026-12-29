package com.agent2api.core

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/**
 * 上游选路的**纯函数内核** —— `core/upstream/rotate.rs` 与 `core/routing.rs`
 * 里不碰存储 / 运行态 / 限流事实的那一层。
 *
 * ── 为什么单独成文件 ────────────────────────────────────────────
 * 源项目里这些逻辑与 `UpstreamService`（`store` / `limiter` / `route` /
 * `connections`）混在一个大文件里，测试只能靠 `select_target_account_sync`
 * 的副作用路径间接触达。这里把它们抽成**不读不写任何状态**的函数：
 * 调用方先把账号 / 计划 / 快照投影成下面的数据类，函数只做判定与排序。
 * 这样 Android 端可以在不接存储与限流事实的前提下先锁死语义，后续接
 * 运行态时只替换「事实从哪来」，不重写判定。
 *
 * ── 来源对照（Agent2API-3.7.6）───────────────────────────────────
 * `desktop-tauri/src-tauri/server/src/server/core/upstream/rotate.rs`：
 *   - :149 `declared_max_input_tokens` → [declaredMaxInputTokens]
 *   - :161 `declared_max_input_tokens_for_target` → [declaredMaxInputTokensForTarget]
 *   - :184 `rerank_for_context_failover_with` → [rerankForContextFailoverWith]
 *   - :215 `rerank_for_context_failover` → [rerankForContextFailover]
 *   - :913 `with_proxy_notice`（文案部分）→ [proxyNoticeFor] / [withPicked]
 *   - :1056 `earliest_limit_reset_at_in` → [earliestLimitResetAtIn]
 *   - :1079 `request_connection_counts` → [requestConnectionCounts]
 *   - :1090 `allows_route_skip` → [allowsRouteSkip]
 *   - :1167 `decision_json` → [buildDecision] / [Decision.toJson]
 *   - :1205 `summarize_blocked` → [summarizeBlocked]
 *   - :1299 `report_limit_event`（data 载荷）→ [limitEventPayload]
 *   - :1329-1465 单测 → `UpstreamRotationTest`（用例名逐一保留）
 * `desktop-tauri/src-tauri/server/src/server/core/routing.rs`：
 *   - :74-144 `CooldownKeys` → [CooldownKeys]
 *   - :152/162 `is_rate_limited` / `rate_limit_reset_at` → [isRateLimited] / [rateLimitResetAt]
 *   - :172 `account_usability` → [accountUsability]
 *   - :204/212/228 `max_concurrent_of` / `max_rpm_of` / `at_rpm_limit` → [maxConcurrentOf] / [maxRpmOf] / [atRpmLimit]
 *   - :284 `at_concurrency_limit` → [atConcurrencyLimit]
 * `routing_groups.rs`：:127-133 `candidate_key` / `account_key` / `attempt_key` /
 * `candidate_model` → [accountKey] / [attemptKey] / [CooldownKeys.forAccount]
 *
 * ── 明确不在本文件（需运行态 / 副作用，留给接入层）──────────────
 * 1. **选路三级主流程**（rotate.rs `select_target_account_sync` :259-635）：
 *    候选池来自 `scoped_accounts`（store 读盘 + 策略 + 就绪门），一级选路走
 *    `routing::plan_route`（轮转游标 / 沉底 / 休息 / 熔断 / 粘性快照），
 *    二级「兜底等恢复」要查会话（`get_session_by_id`），三级「并发挤占」
 *    依赖准入队列（`account_admission`）。本文件只保留其中纯判定片段：
 *    [pickBestEffortAccount]（兜底挑最早恢复 + 并发/RPM 过滤）、[allowsRouteSkip]。
 * 2. **限制器软剔除** `filter_limiter_blocked` (:1241)：读余额 / Token 事实表与
 *    10 秒心跳缓存，属运行态事实，整段延后；只保留它对 `decision_json` 与
 *    503 归因的输出形状（`blocked_ids` / `blocked_reasons` / `deprioritized`）。
 * 3. **限额写入** `mark_account_limited` (:961)、`account_limit_reset_at` (:999)、
 *    `earliest_limit_reset_at` (:1035)：写 store / 读 store，延后。
 * 4. **计划构建** `plan_parallel_candidates` (:646)、`accounts_in_providers`
 *    (:855)、`scoped_accounts` (:871)：store + 策略服务，延后。
 * 5. **换号顺延** `pick_next_account_with_floor` (:1117)：内部调 `plan_route`，
 *    延后；其中纯门闸 `tried.last` 的 `allowRouteSkip == false` 由
 *    [allowsRouteSkip] 保留。排序本身若接入 `plan_route`，追加
 *    [rerankForContextFailover] 即可（源顺序一致）。
 * 6. **代理解析** `with_proxy_notice` 的 `ResolvedProxy::from_json` 与
 *    `RouteTarget` 组装：需要账号会话与代理 JSON，延后；文案合成保留在
 *    [proxyNoticeFor]，决策打标保留在 [withPicked]。
 * 7. **日志落盘** `report_limit_event` 的 `logging::log_event`：延后；纯 data
 *    载荷保留在 [limitEventPayload]。
 * 8. **429 文案**（`routing_cooldown` 等 `GatewayError`）属接入层：源语义为
 *    「当前路由对象处于冷却期，最早 {format_reset_at_text(at)} 恢复；未提前重发」，
 *    状态 429，`retryAfterSeconds = (at-now).max(0)/1000 + 1`；本文件不出错、
 *    只回事实（[earliestLimitResetAtIn]）。
 *
 * 本文件只依赖 `kotlinx.serialization.json` 与 [GatewayError.formatResetAtText]，
 * 不依赖 `Routing.kt` / `Models.kt` / 存储实现；测试见 `UpstreamRotationTest`。
 */
object UpstreamRotation {

    /** 计划里的状态码（与 `routing::PlanEntry::state` 同字面量）。 */
    const val STATE_USABLE = "usable"
    const val STATE_TRIED = "tried"
    const val STATE_DISABLED = "disabled"
    const val STATE_COOLDOWN = "cooldown"
    const val STATE_CONCURRENCY = "concurrency"
    const val STATE_RATE_LIMIT = "rate-limit"
    const val STATE_LIMITER = "limiter"
    const val STATE_NO_CREDENTIALS = "no-credentials"

    /** `decision_json` 对排序清单与被跳过者的截断长度（`take(12)`）。 */
    const val DECISION_LIMIT = 12

    /** `routing_groups::candidate_key` 的成员 / 账号分隔符。 */
    const val KEY_SEPARATOR = '\u0000'

    /** 上下文超限顺延的追加原因前缀（`rerank_for_context_failover_with`）。 */
    const val CONTEXT_FAILOVER_NOTE = "上下文超限顺延，优先尝试更大窗口"

    // ── 冷却键（`routing::CooldownKeys`）──────────────────────────────

    /**
     * 请求名 → 各家上游真名 的解析结果。
     *
     * 源 `CooldownKeys` 在 Rust 侧持有 `Mutex<HashMap>` 缓存；纯内核把「已解析
     * 的表」直接注入，语义不变：真名缺失时原样返回请求名（与转发侧
     * `wire_target_for_provider` 的兜底同一口径 —— 那时发出去的就是请求名）。
     *
     * @param requestModel 客户端请求名（原始形态，未解析）
     * @param resolvedByProvider provider id → 该家上游真名（由调用方解析好传入）
     */
    class CooldownKeys(
        val requestModel: String,
        private val resolvedByProvider: Map<String, String> = emptyMap(),
    ) {
        /** 该家实际收到的上游模型名（冷却键）。 */
        fun forProvider(provider: String): String {
            if (requestModel.isEmpty() || provider.isEmpty()) return requestModel
            return resolvedByProvider[provider] ?: requestModel
        }

        /**
         * 某条账号记录的冷却键：账号上有 `routingModel` 就用它，否则按所属家解析。
         *
         * 对应 `CooldownKeys::for_account`：`candidate_model(account)` 存在即覆盖，
         * 空串也不回落（源 `if let Some(model)` 口径）。
         */
        fun forAccount(provider: String, candidateModel: String? = null): String =
            candidateModel ?: forProvider(provider)
    }

    /**
     * 账号对某模型是否处于限额冷却期（`routing::is_rate_limited`）。
     *
     * `rateLimits` 记录存在但时刻已过 = 未限额 —— 冷却自然结束，不必清理。
     */
    fun isRateLimited(account: RotationAccount, keys: CooldownKeys, now: Long): Boolean =
        rateLimitResetAt(account, keys, now) > 0

    /**
     * 限额恢复时间（未限额返回 0）。
     *
     * 对应 `routing::rate_limit_reset_at`：三个来源取**未来**时刻的最大值 ——
     * `routingCooldowns["@account"].resetAt`、`providerCooldown.resetAt`、
     * `rateLimits[真名].resetAt`。0 在选路里表示「当前可用」，不是「立刻恢复」。
     */
    fun rateLimitResetAt(account: RotationAccount, keys: CooldownKeys, now: Long): Long {
        val key = keys.forAccount(account.provider, account.model)
        val candidates = listOfNotNull(
            account.routingCooldownResetAt,
            account.providerCooldownResetAt,
            account.rateLimitsResetAt[key],
        )
        return candidates.filter { it > now }.maxOrNull() ?: 0L
    }

    // ── 账号可用性 / 并发 / RPM（`routing.rs`）──────────────────────

    /**
     * 账号是否可用于转发（`routing::account_usability` 的纯投影）。
     *
     * 返回 `disabled` / `needs-relogin` / `rate-limited` / `usable`。
     * 源里还有一条 `account-model-unavailable`（WASM 目录路由门），依赖插件宿主
     * 目录，延后；接入层可在此函数外包一层再追加。
     */
    fun accountUsability(account: RotationAccount, keys: CooldownKeys, now: Long): String {
        if (!account.enabled) return STATE_DISABLED
        if (account.needsRelogin) return "needs-relogin"
        if (isRateLimited(account, keys, now)) return STATE_RATE_LIMIT
        return STATE_USABLE
    }

    /** 单账号同时在途请求上限（0 = 不限，`routing::max_concurrent_of`）。 */
    fun maxConcurrentOf(account: RotationAccount): Int =
        if (account.maxConcurrent > 0) account.maxConcurrent else 0

    /** 单账号每分钟请求上限（0 = 不限，`routing::max_rpm_of`）。 */
    fun maxRpmOf(account: RotationAccount): Int =
        if (account.maxRpm > 0) account.maxRpm else 0

    /** 在途数是否已达并发上限（`routing::at_concurrency_limit`；缺键按 0）。 */
    fun atConcurrencyLimit(
        account: RotationAccount,
        counts: Map<String, Int> = emptyMap(),
    ): Boolean {
        val limit = maxConcurrentOf(account)
        return limit > 0 && (counts[account.id] ?: 0) >= limit
    }

    /** 最近一分钟计数是否已达 RPM 上限（`routing::at_rpm_limit`；0 恒 false）。 */
    fun atRpmLimit(account: RotationAccount, rpmUsed: Map<String, Int> = emptyMap()): Boolean {
        val limit = maxRpmOf(account)
        return limit > 0 && (rpmUsed[account.id] ?: 0) >= limit
    }

    // ── 尝试键 / 账号键（`routing_groups.rs`）─────────────────────────

    /**
     * 尝试键：`routingCandidateId` 优先，缺失回账号 id（`routing_groups::attempt_key`）。
     *
     * `tried_ids` 与冷却写入都用它；计划条目的 `candidateId` 缺省时同样回 [id]。
     */
    fun attemptKey(candidateId: String?, id: String): String = candidateId ?: id

    /**
     * 从候选键取出账号 id（`routing_groups::account_key`）。
     *
     * 键形如 `成员\0账号`；不含分隔符时原样返回。
     */
    fun accountKey(key: String): String = key.substringAfter(KEY_SEPARATOR, key)

    // ── 兜底选号（`select_target_account_sync` :551-579 的纯片段）──────

    /**
     * 「兜底等恢复」：在候选池里挑**最早恢复**的账号，跳过已尝试 / 并发满 /
     * RPM 满的账号；并列取候选池里靠前者（源 `reset < best_reset` 严格小于）。
     *
     * 前置条件：`accounts` 是已按启用 + 路由范围过滤后的池（源 `enabled` 列表）。
     * 钉住测试（`pinned`）不跳过 `needsRelogin` —— 测试要的是那个账号的真实反应。
     * 都在冷却且没有余量时返回 null（源交由准入队列等待 / 报 429）。
     *
     * @param triedKeys 本次请求已尝试的**尝试键**（`attempt_key`），不是账号 id
     */
    fun pickBestEffortAccount(
        accounts: List<RotationAccount>,
        keys: CooldownKeys,
        connectionCounts: Map<String, Int> = emptyMap(),
        rpmUsed: Map<String, Int> = emptyMap(),
        triedKeys: List<String> = emptyList(),
        pinned: Boolean = false,
        now: Long,
    ): RotationAccount? {
        var best: RotationAccount? = null
        var bestReset = Double.POSITIVE_INFINITY
        for (account in accounts) {
            if (!pinned && account.needsRelogin) continue
            if (triedKeys.any { it == attemptKey(account.candidateId, account.id) }) continue
            val limit = maxConcurrentOf(account)
            if (limit > 0 && (connectionCounts[account.id] ?: 0) >= limit) continue
            if (atRpmLimit(account, rpmUsed)) continue
            val reset = rateLimitResetAt(account, keys, now)
            val effective = if (reset > 0) reset.toDouble() else Double.POSITIVE_INFINITY
            if (effective < bestReset) {
                bestReset = effective
                best = account
            }
        }
        return best
    }

    // ── 上下文超限顺延重排 ───────────────────────────────────────────

    /**
     * 声明窗口查询：`maxInputTokens` 有效（> 0）才返回，未知或无效回 null
     * （`declared_max_input_tokens`）。
     *
     * @param lookup `(provider, model) -> 目录声明的 maxInputTokens`；本文件不读目录
     */
    fun declaredMaxInputTokens(
        provider: String,
        model: String,
        lookup: (provider: String, model: String) -> Long?,
    ): Long? {
        if (provider.isEmpty() || model.isEmpty()) return null
        return lookup(provider, model)?.takeIf { it > 0 }
    }

    /**
     * 本次尝试目标的有效上下文上限：先查上游真名，缺失时回落请求名
     * （`declared_max_input_tokens_for_target`）。
     *
     * 真名 == 请求名（ASCII 忽略大小写）时不回落，避免重复查同一条。
     */
    fun declaredMaxInputTokensForTarget(
        keys: CooldownKeys,
        provider: String,
        accountModel: String? = null,
        lookup: (provider: String, model: String) -> Long?,
    ): Long? {
        val wire = keys.forAccount(provider, accountModel)
        declaredMaxInputTokens(provider, wire, lookup)?.let { return it }
        val request = keys.requestModel
        if (!asciiEqualsIgnoreCase(request, wire)) {
            return declaredMaxInputTokens(provider, request, lookup)
        }
        return null
    }

    /**
     * 上下文超限顺延重排（`rerank_for_context_failover_with`）：不硬过滤任何
     * 候选（反代元数据可能不准或缺失），只按声明窗口分三档稳定排序：
     *
     *   0. 窗口严格大于 `floor`：按窗口从大到小，同值保持原路由顺序；
     *   1. 未声明窗口：保持原路由顺序；
     *   2. 窗口 `<= floor`：垫底（按窗口从大到小），防目录标低误杀。
     *
     * 并发 / 速率已满的队尾条目（`concurrency` / `rate-limit`）保持在队尾。
     * 窗口大于 `floor` 且状态可用的条目，原因追加
     * 「；上下文超限顺延，优先尝试更大窗口（窗口值）」——只有 reason 变，
     * 其他字段原样。
     *
     * @param capOf 每条候选的声明窗口；null = 未声明
     */
    fun rerankForContextFailoverWith(
        ordered: List<PlanEntry>,
        floor: Long,
        capOf: (PlanEntry) -> Long?,
    ): List<PlanEntry> {
        val caps = ordered.map(capOf)
        val busyRank = ordered.map { if (isBusyTail(it)) 1 else 0 }
        val tierOf = ordered.indices.map { idx ->
            val cap = caps[idx]
            when {
                cap != null && cap > floor -> 0
                cap == null -> 1
                else -> 2
            }
        }
        val order = ordered.indices.sortedWith(Comparator { a, b ->
            var cmp = busyRank[a].compareTo(busyRank[b])
            if (cmp == 0) cmp = tierOf[a].compareTo(tierOf[b])
            if (cmp == 0) {
                // Reverse(cap)：窗口大的在前；未声明按 0 比较（源 `Reverse(0)`）
                cmp = (caps[b] ?: 0L).compareTo(caps[a] ?: 0L)
            }
            cmp
        })
        return order.map { idx ->
            val entry = ordered[idx]
            val cap = caps[idx]
            if (cap != null && cap > floor && entry.state == STATE_USABLE) {
                entry.copy(reason = "${entry.reason}；$CONTEXT_FAILOVER_NOTE（$cap）")
            } else {
                entry
            }
        }
    }

    /**
     * 上下文超限顺延重排（带冷却键解析与「真名缺失回落请求名」缓存，
     * `rerank_for_context_failover`）。
     *
     * 缓存键是 `(provider, 真名)` —— 与源一致：同一家多个账号时只查一次目录。
     */
    fun rerankForContextFailover(
        ordered: List<PlanEntry>,
        floor: Long,
        keys: CooldownKeys,
        maxInputTokensOf: (provider: String, model: String) -> Long?,
    ): List<PlanEntry> {
        val cache = HashMap<Pair<String, String>, Long?>()
        fun resolve(provider: String, wire: String): Long? {
            val cacheKey = provider to wire
            if (cache.containsKey(cacheKey)) return cache[cacheKey]
            val value = declaredMaxInputTokens(provider, wire, maxInputTokensOf)
                ?: run {
                    val request = keys.requestModel
                    if (!asciiEqualsIgnoreCase(request, wire)) {
                        declaredMaxInputTokens(provider, request, maxInputTokensOf)
                    } else {
                        null
                    }
                }
            cache[cacheKey] = value
            return value
        }
        return rerankForContextFailoverWith(ordered, floor) { entry ->
            resolve(entry.provider, keys.forAccount(entry.provider, entry.model))
        }
    }

    // ── 决策快照（`decision_json`）───────────────────────────────────

    /**
     * 选路决策快照（请求日志「路由回放」的数据源）。
     *
     * 有界：排序清单与被跳过者各最多 [DECISION_LIMIT] 条 —— 账号几十个时全带
     * 只会让每条请求日志膨胀，前 12 位已足以回答「为什么是它、为什么不是那个」。
     *
     * `picked` 取 `ordered` 里**第一个 `usable`** 条目的 id，没有则为空串；
     * `blockedByReason` 只统计 `plan.blocked`（按状态字典序），与
     * [summarizeBlocked] 的统计口径不同（后者还含排队条目）。
     */
    fun buildDecision(plan: Plan, settings: RoutingSettings): Decision {
        val byReason = sortedMapOf<String, Int>()
        for (entry in plan.blocked) {
            byReason[entry.state] = (byReason[entry.state] ?: 0) + 1
        }
        return Decision(
            strategy = settings.strategy,
            sticky = settings.sticky,
            priority = settings.priority,
            stickyHit = plan.stickyHit,
            picked = plan.ordered.firstOrNull { it.state == STATE_USABLE }?.id ?: "",
            ordered = plan.ordered.take(DECISION_LIMIT).map { it.toDecisionEntry() },
            blocked = plan.blocked.take(DECISION_LIMIT).map { it.toDecisionEntry() },
            blockedByReason = byReason,
            queuedTotal = plan.ordered.count { it.state == STATE_CONCURRENCY },
            orderedTotal = plan.ordered.size,
            blockedTotal = plan.blocked.size,
        )
    }

    /**
     * 把被拦截和并发排队的候选聚成可读摘要（`summarize_blocked`），供路由
     * 收尾文案明确指出真实原因。
     *
     * 统计 = `plan.blocked` + `ordered` 里非 `usable` 的条目，按状态字典序；
     * 每个状态取**第一条**原因作代表，格式 `原因（N 个）`（全角括号、个前有空格）。
     */
    fun summarizeBlocked(plan: Plan): List<String> {
        val counts = sortedMapOf<String, Pair<Int, String>>()
        val queued = plan.ordered.filter { it.state != STATE_USABLE }
        for (entry in plan.blocked + queued) {
            val slot = counts[entry.state]
            counts[entry.state] = if (slot == null) {
                1 to entry.reason
            } else {
                (slot.first + 1) to slot.second
            }
        }
        return counts.values.map { (count, reason) -> "$reason（$count 个）" }
    }

    // ── 连接计数 / 换号门闸 ──────────────────────────────────────────

    /**
     * 本次选路用的在途计数快照（`request_connection_counts`）。
     *
     * 顺延时当前请求还持有前一轮连接：同账号的另一模型不能被这一个槽位挡住，
     * 所以 `group` 为真时把已尝试链**最后一环**的账号计数减一（饱和到 0）。
     * 计数缺失不补键（与源 `get_mut` 一致），返回新表不改入参。
     */
    fun requestConnectionCounts(
        counts: Map<String, Int>,
        tried: List<String> = emptyList(),
        group: Boolean = false,
    ): Map<String, Int> {
        val out = LinkedHashMap(counts)
        if (group) {
            val last = tried.lastOrNull() ?: return out
            val id = accountKey(last)
            val count = out[id] ?: return out
            out[id] = (count - 1).coerceAtLeast(0)
        }
        return out
    }

    /**
     * 换号顺延是否允许（`allows_route_skip`）：账号显式 `allowRouteSkip == false`
     * 时禁止，缺失 / 其他值都允许。
     */
    fun allowsRouteSkip(allowRouteSkip: Boolean?): Boolean = allowRouteSkip != false

    // ── 代理提示 / 决策打标（`with_proxy_notice` 的纯片段）────────────

    /**
     * 代理解析失败时挂进选路结果的提示（本次回退直连）。
     *
     * 两个来源合成一条：账号存储里记的 `proxyError`（上次失败原因）与本次
     * 现场解析失败的原因。**后者优先** —— 它说明「这次为什么直连」，前者可能
     * 是更早的旧状态。两者都没有则返回 null（不带提示）。
     */
    fun proxyNoticeFor(
        display: String,
        proxyError: String? = null,
        proxyResolutionError: String? = null,
    ): String? {
        val base = proxyError?.let { "账号「$display」代理不可用，本次直连: $it" }
        return proxyResolutionError?.let { "账号代理不可用（$it），本次回退直连" } ?: base
    }

    /**
     * 把最终选中的账号写进决策快照（`with_proxy_notice` 的 decision 打标）：
     * `picked` = 账号 id，`pickedCandidate` = 尝试键。传入 null 原样返回 null。
     */
    fun withPicked(decision: JsonObject?, accountId: String, candidateId: String): JsonObject? {
        if (decision == null) return null
        return decision
            .copyWith("picked", jsonString(accountId))
            .copyWith("pickedCandidate", jsonString(candidateId))
    }

    // ── 限额事件 payload（`report_limit_event` 的 data）──────────────

    /**
     * 429 限额事件的结构化 data（对照源 `report_limit_event`）。
     *
     * 前端 logs-panel 读 `data.from` / `data.to` / `data.resetAtText` 展示
     * 「账号 A → 账号 B」的切换链路与恢复时间。`priority` 是**目标账号**的
     * 优先级（源在其他分支传 null）；`status` 缺省（0）按 429 记。
     * 落盘时机与级别由接入层决定，本函数只产数据。
     */
    fun limitEventPayload(
        model: String,
        provider: String,
        from: String? = null,
        to: String? = null,
        priority: Int? = null,
        statusCode: Int = 0,
        code: Int? = null,
        resetAt: Long = 0,
        formatResetText: (Long) -> String = { GatewayError.formatResetAtText(it) },
    ): JsonObject = jsonObject(
        "model" to jsonString(model),
        "provider" to jsonString(provider),
        "from" to jsonString(from ?: ""),
        "to" to jsonString(to ?: ""),
        "priority" to (priority?.let { jsonNumber(it) } ?: JsonNull),
        "status" to jsonNumber(if (statusCode == 0) 429 else statusCode),
        "code" to (code?.let { jsonNumber(it) } ?: JsonNull),
        "resetAt" to jsonNumber(resetAt),
        "resetAtText" to jsonString(if (resetAt > 0) formatResetText(resetAt) else ""),
    )

    // ── 数据投影 ────────────────────────────────────────────────────

    /**
     * 选路计划里的一条候选（`routing::PlanEntry` 的纯投影）。
     *
     * `account` 字段在源里是完整账号 JSON；这里只保留决策与判定要用的字段，
     * 账号本身由接入层持有。`model` = `routingModel`（同时是账号级冷却键覆盖，
     * 见 [CooldownKeys.forAccount]）；`candidateId` = `routingCandidateId`
     * （尝试键优先取它，见 [attemptKey]）。
     */
    data class PlanEntry(
        val id: String,
        val provider: String,
        val state: String,
        val reason: String,
        val name: String = id,
        val resetAt: Long = 0,
        val candidateId: String? = null,
        val memberId: String? = null,
        val model: String? = null,
    ) {
        /** 尝试键（`attempt_key`）。 */
        fun attemptKey(): String = UpstreamRotation.attemptKey(candidateId, id)

        fun toDecisionEntry(): DecisionEntry = DecisionEntry(
            id = id,
            name = name,
            provider = provider,
            candidateId = attemptKey(),
            memberId = memberId,
            model = model,
            state = state,
            reason = reason,
        )
    }

    /** 一份选路计划（`routing::RoutePlan`）：排好序的可用候选 + 被跳过者。 */
    data class Plan(
        val ordered: List<PlanEntry> = emptyList(),
        val blocked: List<PlanEntry> = emptyList(),
        val stickyHit: Boolean = false,
    )

    /** 路由设置里决定决策快照文案的三项（源 `config::RoutingSettings` 投影）。 */
    data class RoutingSettings(
        val strategy: String,
        val sticky: String,
        val priority: String,
    )

    /** 决策快照里的一条（`entry_json`）。 */
    data class DecisionEntry(
        val id: String,
        val name: String,
        val provider: String,
        val candidateId: String,
        val memberId: String? = null,
        val model: String? = null,
        val state: String,
        val reason: String,
    ) {
        fun toJson(): JsonObject = jsonObject(
            "id" to jsonString(id),
            "name" to jsonString(name),
            "provider" to jsonString(provider),
            "candidateId" to jsonString(candidateId),
            "memberId" to (memberId?.let { jsonString(it) } ?: JsonNull),
            "model" to (model?.let { jsonString(it) } ?: JsonNull),
            "state" to jsonString(state),
            "reason" to jsonString(reason),
        )
    }

    /** 决策快照（`decision_json` 的强类型形态；[toJson] 出与原函数同形 JSON）。 */
    data class Decision(
        val strategy: String,
        val sticky: String,
        val priority: String,
        val stickyHit: Boolean,
        val picked: String,
        val ordered: List<DecisionEntry>,
        val blocked: List<DecisionEntry>,
        val blockedByReason: Map<String, Int>,
        val queuedTotal: Int,
        val orderedTotal: Int,
        val blockedTotal: Int,
    ) {
        fun toJson(): JsonObject {
            val byReason = jsonObjectBuilder {
                blockedByReason.forEach { (state, count) -> put(state, jsonNumber(count)) }
            }
            return jsonObject(
                "strategy" to jsonString(strategy),
                "sticky" to jsonString(sticky),
                "priority" to jsonString(priority),
                "stickyHit" to jsonBool(stickyHit),
                "picked" to jsonString(picked),
                "ordered" to jsonArrayOf(ordered.map { it.toJson() }),
                "blocked" to jsonArrayOf(blocked.map { it.toJson() }),
                "blockedByReason" to byReason,
                "queuedTotal" to jsonNumber(queuedTotal),
                "orderedTotal" to jsonNumber(orderedTotal),
                "blockedTotal" to jsonNumber(blockedTotal),
            )
        }
    }

    /**
     * 账号记录的纯投影（源里是公开形态 JSON）。
     *
     * 字段与源键一一对应：
     * - `enabled` ← `enabled === false` 才禁用（缺失视为启用）；
     * - `needsRelogin` ← `needsRelogin === true`；
     * - `model` / `candidateId` / `memberId` ← `routingModel` / `routingCandidateId` / `routingMemberId`；
     * - `routingCooldownResetAt` ← `routingCooldowns["@account"].resetAt`；
     * - `providerCooldownResetAt` ← `providerCooldown.resetAt`；
     * - `rateLimitsResetAt` ← `rateLimits[真名].resetAt` 的 `模型 → 时刻` 投影；
     * - `maxConcurrent` / `maxRpm` / `allowRouteSkip` 同名字段。
     */
    data class RotationAccount(
        val id: String,
        val provider: String,
        val name: String? = null,
        val enabled: Boolean = true,
        val needsRelogin: Boolean = false,
        val model: String? = null,
        val candidateId: String? = null,
        val memberId: String? = null,
        val maxConcurrent: Int = 0,
        val maxRpm: Int = 0,
        val allowRouteSkip: Boolean? = null,
        val routingCooldownResetAt: Long? = null,
        val providerCooldownResetAt: Long? = null,
        val rateLimitsResetAt: Map<String, Long> = emptyMap(),
    )

    // ── 内部工具 ────────────────────────────────────────────────────

    internal fun isBusyTail(entry: PlanEntry): Boolean =
        entry.state == STATE_CONCURRENCY || entry.state == STATE_RATE_LIMIT

    /**
     * ASCII 忽略大小写比较（对齐 Rust `eq_ignore_ascii_case`；不用 Unicode 折叠，
     * 避免把非 ASCII 字符也折叠出差异）。
     */
    internal fun asciiEqualsIgnoreCase(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        for (i in a.indices) {
            if (asciiLower(a[i]) != asciiLower(b[i])) return false
        }
        return true
    }

    private fun asciiLower(c: Char): Char = if (c in 'A'..'Z') (c.code + 32).toChar() else c

    /** 空账号清单时兜底返回 0（与源 `unwrap_or(0)` 一致）。 */
    fun earliestLimitResetAtIn(
        accounts: List<RotationAccount>,
        keys: CooldownKeys,
        now: Long,
    ): Long = accounts
        .map { rateLimitResetAt(it, keys, now) }
        .filter { it > 0 }
        .minOrNull() ?: 0L
}
