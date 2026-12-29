package com.agent2api.core

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 上游 v3.7.6 `server/core/plugin_host/wasm/verification/lease.rs` 的纯 Kotlin 状态机。
 *
 * 用途：`verification.claim.v1` 的领取等待租约（`verification.lease.open/check/close`）需要一份
 * 跨调用共享的登记表；安卓现有的 `WasmVerificationLeases` 是随单次调用释放的占位实现，
 * 状态词表、owner 归属、TTL 预算与上游都不一致。本类只做纯逻辑，不依赖 Android/网络/存储，
 * 由宿主在拿到 claim 上下文后接线（见 `reports/wasm-claim-lease-pure.md` 的 Later wiring）。
 *
 * 与上游逐条对齐的语义（file:line 指 `.../wasm/verification/lease.rs`）：
 * - `MAX_WAIT_MS = 50_000`、`MAX_PENDING = 128`（:21-22）；
 * - 只有领取调用（claim owner）能创建租约（:79-80、:248、:254），owner 用 [LeaseOwner.id] 标识；
 * - open 入参 `planId`/`configId`/`ttlMs`/`state{conversation,key,schema}`（:240-244、:127-133）；
 * - 预算 `min(ttlMs, 50s, owner 剩余时间)`，为 0 时 unavailable（:264-267）；
 * - 同一 provider+account 已有绑定不同的旧租约时先移除（:278-281）；
 * - 同一 owner 或同一 provider+account 只允许一个租约，队列满 128 → 429 `verification_busy`（:282-285）；
 * - check 返回 `{valid,status:waiting|submitted,clientId,expiresAt,remainingMs}`，未知租约 → `invalid`（:173-177、:236）；
 * - close 只有原 owner 能关（:304-322），未知租约 wire 回 `{closed:false}`；
 * - 凭据/身份变化时移除旧租约并回 409 `verification_account_changed`（:329-359）；
 * - 轮询就绪才把 clientId 绑到租约（transaction.rs:196-198），回传必须匹配 clientId/planId/configId（:204-214）；
 * - verified 回传把租约留在 `SUBMITTED`，cancelled/timeout/failed 直接移除（transaction.rs:31-37、:217-231）；
 * - 同一凭据重复使用 → 428 `verification_replayed`，已用凭据保留 120 秒、最多 128 条（transaction.rs:56-62、:220-228）。
 *
 * 有意保留的差异（纯层无法复刻桌面宿主）：
 * - owner 的 `host/shared/generation` 存活判断被折算为 [LeaseOwner.alive]（active/canceled/deadline）；
 *   租约的 deadline 在 open 时已夹到 owner deadline，之后 owner 失活即等价于租约到期；
 * - 文本长度按 Kotlin `String.length`（UTF-16）而非 Rust 字节数，与 `WasmHostAbi` 的既有做法一致；
 * - 已关闭/已过期租约不保留墓碑：上游同样在 `prune` 后把它们当 `invalid`，本类用
 *   [LeaseTerminalState] 只在操作结果里区分 CLOSED/EXPIRED/INVALID，查询仍与上游一致；
 * - 已用凭据（consumed）上游存在会话状态槽里，本类按 binding+slot 单独保存，跨租约关闭/重开仍生效，
 *   过期时间与条数上限与上游一致；
 * - 所有公开方法按插入顺序遍历等待队列（上游 HashMap 无序），便于确定性测试与稳定 UI 顺序。
 */
class WasmClaimLeaseRegistry(
    private val now: () -> Long = System::currentTimeMillis,
    private val newRequestId: () -> String = ::randomRequestId,
    private val maxPending: Int = DEFAULT_MAX_PENDING,
) {

    // ── 输入模型 ────────────────────────────────────────────────────────────

    /** 账号快照绑定：身份与凭据摘要都参与“账号是否变化”的判定（lease.rs:24-49）。 */
    data class LeaseBinding(
        val provider: String,
        val account: String,
        /** 账号 identity；缺省按上游用 account 兜底。 */
        val identity: String? = null,
        /** 调用方计算的凭据摘要（上游为 SHA-256；这里只做不透明字符串相等比较）。 */
        val credentialDigest: String,
    )

    /** 领取调用的 owner（Upstream `Owner`/`Life`，lease.rs:51-91）。 */
    data class LeaseOwner(
        val id: Long,
        val provider: String,
        val account: String,
        val identity: String? = null,
        /** owner 调用自身的截止时间（毫秒时间戳）；租约 deadline 不会超过它。 */
        val deadlineMs: Long,
        val active: Boolean = true,
        val canceled: Boolean = false,
    ) {
        fun alive(at: Long): Boolean = active && !canceled && at < deadlineMs
    }

    /** 领取验证绑定的状态槽（lease.rs:122-133）。 */
    data class LeaseSlot(
        val conversation: String,
        val key: String,
        /** 上游 u32 且必须 > 0。 */
        val schema: Long,
    )

    /** `verification.lease.open` 的入参（lease.rs:238-240）。 */
    data class LeaseOpen(
        val planId: String,
        val configId: String,
        val ttlMs: Long,
        val slot: LeaseSlot,
    )

    /** 领取任务配置（transaction.rs:68-91 的 `config` 字段子集）。 */
    data class LeaseTaskConfig(
        val prefix: String,
        val sceneId: String,
        val region: String,
        val skipModelRequest: Boolean,
        /** 可选 `v2`/`v3`，缺省不参与校验。 */
        val protocol: String? = null,
        /** 上游要求 `engine == "aliyun"`。 */
        val engine: String = "aliyun",
    )

    /** 领取任务元数据（transaction.rs:68-91；`clientId`/`reply` 不在此阶段公开）。 */
    data class LeaseTaskRequest(
        val requestId: String,
        val provider: String,
        val accountId: String,
        val planId: String,
        val planName: String,
        val configId: String,
        val config: LeaseTaskConfig,
        val expiresAt: Long,
    )

    /** check 的调用方：领取 owner 或绑定到同一账号的领取验证调用（lease.rs:165-172、:329-340）。 */
    sealed interface LeaseCaller {
        data class Owner(val ownerId: Long) : LeaseCaller
        data class ClaimBinding(val binding: LeaseBinding) : LeaseCaller
    }

    // ── 输出模型 ────────────────────────────────────────────────────────────

    /** 上游 `proto::WireError` 的纯数据形态：status + code + message。 */
    data class LeaseError(val status: Int, val code: String, val message: String) {
        companion object {
            fun badParams(message: String) = LeaseError(400, "bad_params", message)

            fun forbidden(message: String) = LeaseError(403, "forbidden", message)

            fun accountChanged(message: String) =
                LeaseError(409, "verification_account_changed", message)

            fun busy() = LeaseError(
                429,
                "verification_busy",
                "当前账号已有领取等待验证，或等待队列已满",
            )

            fun unavailable() =
                LeaseError(503, "plugin_unavailable", "验证码执行体当前不可用，请稍后重试")

            fun replayed() =
                LeaseError(428, "verification_replayed", "这份领取验证已经使用，请重新验证")
        }
    }

    /** 租约持久阶段；上游只持久 waiting/submitted（lease.rs:140-157）。 */
    enum class LeasePhase { WAITING, SUBMITTED }

    /** 租约终止原因；关闭/过期后条目被移除，查询会按上游返回 invalid。 */
    enum class LeaseTerminalState { CLOSED, EXPIRED, INVALID }

    sealed interface LeaseOpenResult {
        data class Opened(
            val requestId: String,
            val expiresAt: Long,
            val remainingMs: Long,
        ) : LeaseOpenResult

        data class Rejected(val error: LeaseError) : LeaseOpenResult
    }

    sealed interface LeasePublishResult {
        data object Published : LeasePublishResult

        data object Unchanged : LeasePublishResult

        data class Rejected(val error: LeaseError) : LeasePublishResult
    }

    sealed interface LeaseClaimResult {
        /** 本次轮询把 clientId 绑定到租约（transaction.rs:196-198）。 */
        data object Assigned : LeaseClaimResult

        /** ready=false 的普通轮询，或同一 clientId 重复就绪。 */
        data object Unchanged : LeaseClaimResult

        data class Rejected(val error: LeaseError) : LeaseClaimResult
    }

    sealed interface LeaseSubmitResult {
        /** verified 回传：租约保留在 SUBMITTED（transaction.rs:31-33）。 */
        data class Accepted(val phase: LeasePhase) : LeaseSubmitResult

        /** cancelled/timeout/failed：租约移除（transaction.rs:32）。 */
        data object Terminated : LeaseSubmitResult

        /** 已提交过的租约再次回传（project(): `already_submitted`）。 */
        data object AlreadySubmitted : LeaseSubmitResult

        /** 租约不存在；terminal 区分过期与从未存在（project(): `expired`）。 */
        data class Unknown(val terminal: LeaseTerminalState) : LeaseSubmitResult

        data class Rejected(val error: LeaseError) : LeaseSubmitResult
    }

    sealed interface LeaseCheck {
        data class Active(
            val phase: LeasePhase,
            val clientId: String?,
            val expiresAt: Long,
            val remainingMs: Long,
        ) : LeaseCheck

        /** 未知/已移除/已过期（lease.rs:236、:313-315）。 */
        data object Invalid : LeaseCheck

        data class Rejected(val error: LeaseError) : LeaseCheck
    }

    sealed interface LeaseCloseResult {
        /** 条目被移除，wire 回 `{closed:true}`（lease.rs:317-321）。 */
        data object Closed : LeaseCloseResult

        /** 未移除；wire 回 `{closed:false}`（lease.rs:313-315）。 */
        data class NotClosed(val terminal: LeaseTerminalState) : LeaseCloseResult

        data class Rejected(val error: LeaseError) : LeaseCloseResult
    }

    /** 等待任务视图；`remainingMs` 与上游 `Entry::status` 一致（lease.rs:173-177）。 */
    data class LeaseEntryView(
        val requestId: String,
        val provider: String,
        val accountId: String,
        val planId: String,
        val configId: String,
        val clientId: String?,
        val phase: LeasePhase,
        val expiresAt: Long,
        val remainingMs: Long,
    )

    /** `waiting_targets()` 的去重目标（lease.rs:187-204）。 */
    data class LeaseTarget(val provider: String, val accountId: String)

    // ── 内部状态 ────────────────────────────────────────────────────────────

    private class Entry(
        val ownerId: Long,
        val binding: LeaseBinding,
        val slot: LeaseSlot,
        val planId: String,
        val configId: String,
        val deadlineMs: Long,
        val expiresAt: Long,
    ) {
        var phase: LeasePhase = LeasePhase.WAITING
        var clientId: String? = null
        var task: LeaseTaskRequest? = null

        fun alive(at: Long): Boolean = at < deadlineMs && at < expiresAt
    }

    private data class SlotKey(
        val provider: String,
        val account: String,
        val identity: String,
        val conversation: String,
        val key: String,
    )

    private data class ConsumedProof(val hash: String, val at: Long)

    private val lock = ReentrantLock()
    private val entries = LinkedHashMap<String, Entry>()
    private val consumed = HashMap<SlotKey, MutableList<ConsumedProof>>()

    // ── 生命周期操作 ───────────────────────────────────────────────────────

    /**
     * 创建租约（lease.rs:250-303）。
     *
     * [owner] 为空表示当前调用不是领取调用，回 403；[binding] 是 owner 刚刚读到的账号快照，
     * provider/account/identity 必须与 owner 一致，否则回 409 `verification_account_changed`。
     */
    fun open(open: LeaseOpen, owner: LeaseOwner?, binding: LeaseBinding): LeaseOpenResult =
        lock.withLock {
            val at = now()
            owner ?: return LeaseOpenResult.Rejected(
                LeaseError.forbidden("只有当前领取调用可以创建验证租约"),
            )
            if (!owner.alive(at)) return LeaseOpenResult.Rejected(LeaseError.unavailable())

            slotProblem(open.slot)?.let { return LeaseOpenResult.Rejected(it) }
            if (!validText(open.planId, MAX_PLAN_ID) || !validText(open.configId, MAX_PLAN_ID)) {
                return LeaseOpenResult.Rejected(LeaseError.badParams("领取验证租约参数无效"))
            }
            if (open.ttlMs <= 0) {
                return LeaseOpenResult.Rejected(LeaseError.badParams("领取验证等待时间无效"))
            }
            bindingProblem(binding)?.let { return LeaseOpenResult.Rejected(it) }
            if (!validText(owner.provider, MAX_PROVIDER) || !validText(owner.account, MAX_ACCOUNT) ||
                owner.identity?.let { !validOptionalText(it, MAX_ACCOUNT) } == true
            ) {
                return LeaseOpenResult.Rejected(LeaseError.badParams("领取验证租约参数无效"))
            }
            if (binding.provider != owner.provider || binding.account != owner.account ||
                normalizedIdentity(binding) != normalizedIdentity(owner.provider, owner.account, owner.identity)
            ) {
                return LeaseOpenResult.Rejected(
                    LeaseError.accountChanged("领取账号上下文已变化"),
                )
            }

            val ownerRemaining = owner.deadlineMs - at
            val budget = minOf(open.ttlMs, MAX_WAIT_MS, ownerRemaining)
            if (budget <= 0) return LeaseOpenResult.Rejected(LeaseError.unavailable())

            pruneLocked(at)
            if (!owner.alive(at)) return LeaseOpenResult.Rejected(LeaseError.unavailable())

            // 绑定了同账号但凭据/身份已变化的旧租约，先移除（lease.rs:278-281）。
            entries.entries.removeAll { (_, entry) ->
                entry.binding.provider == binding.provider &&
                    entry.binding.account == binding.account &&
                    entry.binding != binding
            }
            val busy = entries.size >= maxPending ||
                entries.values.any { entry ->
                    entry.ownerId == owner.id ||
                        (entry.binding.provider == binding.provider && entry.binding.account == binding.account)
                }
            if (busy) return LeaseOpenResult.Rejected(LeaseError.busy())

            val id = newRequestId()
            if (!validText(id, MAX_REQUEST_ID) || entries.containsKey(id)) {
                return LeaseOpenResult.Rejected(LeaseError.unavailable())
            }
            val expiresAt = at + budget
            val deadline = minOf(owner.deadlineMs, at + budget)
            entries[id] = Entry(
                ownerId = owner.id,
                binding = binding,
                slot = open.slot,
                planId = open.planId,
                configId = open.configId,
                deadlineMs = deadline,
                expiresAt = expiresAt,
            )
            LeaseOpenResult.Opened(id, expiresAt, deadline - at)
        }

    /**
     * 发布领取任务元数据（transaction.rs:169-181 `Change::Publish`）。
     *
     * `waiting_targets()` / `has_waiting_tasks()` 只统计已发布任务的等待租约（lease.rs:180-214）。
     * 相同元数据重复发布按上游视为无操作；不同内容回 403。
     */
    fun publish(
        requestId: String,
        owner: LeaseOwner,
        request: LeaseTaskRequest,
    ): LeasePublishResult = lock.withLock {
        val at = now()
        if (!owner.alive(at)) return LeasePublishResult.Rejected(LeaseError.unavailable())
        pruneLocked(at)
        val entry = entries[requestId] ?: return LeasePublishResult.Rejected(denied())
        if (entry.ownerId != owner.id || !entry.alive(at)) {
            return LeasePublishResult.Rejected(denied())
        }
        taskProblem(requestId, entry, request)?.let { return LeasePublishResult.Rejected(it) }
        val existing = entry.task
        if (existing != null) {
            return if (existing == request) LeasePublishResult.Unchanged
            else LeasePublishResult.Rejected(denied())
        }
        entry.task = request
        return LeasePublishResult.Published
    }

    /**
     * 领取轮询：`ready=true` 时把 clientId 绑定到租约（transaction.rs:192-199）。
     *
     * 已绑定同一 client 视为无变化；绑定别的 client 或租约已提交回 403；
     * [caller] 必须与租约的账号绑定完全一致。
     */
    fun claim(
        requestId: String,
        clientId: String,
        ready: Boolean,
        caller: LeaseBinding,
    ): LeaseClaimResult = lock.withLock {
        val at = now()
        if (!validText(clientId, MAX_CLIENT_ID)) {
            return LeaseClaimResult.Rejected(
                LeaseError.badParams("验证码提交缺少有效的账号或配置标识"),
            )
        }
        pruneLocked(at)
        val entry = entries[requestId] ?: return LeaseClaimResult.Rejected(denied())
        if (entry.binding != caller) return LeaseClaimResult.Rejected(denied())
        val current = entry.clientId
        if (current == clientId) return LeaseClaimResult.Unchanged
        if (!ready) {
            // transaction.rs:195 的“已绑定 client 再普通轮询”属于冲突；未绑定时保持无操作。
            if (current != null) return LeaseClaimResult.Rejected(denied())
            return LeaseClaimResult.Unchanged
        }
        if (entry.phase != LeasePhase.WAITING) return LeaseClaimResult.Rejected(denied())
        if (current != null) return LeaseClaimResult.Rejected(denied())
        entry.clientId = clientId
        return LeaseClaimResult.Assigned
    }

    /**
     * 领取验证回传（transaction.rs:200-231）：`verified=true` 保留 SUBMITTED，其余状态移除租约。
     *
     * 调用方必须是绑定到该账号的领取验证调用（[caller]），且 clientId/planId/configId 与租约一致；
     * verified 的 proof 不能与 128 秒内使用过的摘要重复（428 `verification_replayed`）。
     */
    fun submit(
        requestId: String,
        clientId: String,
        planId: String,
        configId: String,
        verified: Boolean,
        proof: String?,
        caller: LeaseBinding,
    ): LeaseSubmitResult = lock.withLock {
        val at = now()
        val existed = entries.containsKey(requestId)
        pruneLocked(at)
        pruneConsumedLocked(at)
        val entry = entries[requestId]
            ?: return LeaseSubmitResult.Unknown(
                if (existed) LeaseTerminalState.EXPIRED else LeaseTerminalState.INVALID,
            )
        val deniedError = LeaseError.forbidden("领取验证结果与租约绑定不一致")
        if (entry.binding != caller) return LeaseSubmitResult.Rejected(deniedError)
        if (entry.clientId == null || entry.clientId != clientId) {
            return LeaseSubmitResult.Rejected(deniedError)
        }
        if (entry.planId != planId || entry.configId != configId) {
            return LeaseSubmitResult.Rejected(deniedError)
        }
        if (entry.phase == LeasePhase.SUBMITTED) return LeaseSubmitResult.AlreadySubmitted
        val task = entry.task ?: return LeaseSubmitResult.Rejected(denied())

        if (verified) {
            if (proof == null || !validProof(proof)) {
                return LeaseSubmitResult.Rejected(
                    LeaseError.badParams("领取验证回传状态或凭据格式无效"),
                )
            }
            val key = slotKey(entry)
            val hash = proofHash(proof)
            val used = consumed.getOrPut(key) { mutableListOf() }
            if (used.any { it.hash == hash }) {
                return LeaseSubmitResult.Rejected(LeaseError.replayed())
            }
            used.add(ConsumedProof(hash, at))
            while (used.size > MAX_CONSUMED) used.removeAt(0)
            entry.phase = LeasePhase.SUBMITTED
            return LeaseSubmitResult.Accepted(LeasePhase.SUBMITTED)
        }

        // cancelled / timeout / failed：终态，直接移除（transaction.rs:31-33）。
        entries.remove(requestId)
        return LeaseSubmitResult.Terminated
    }

    /**
     * 查询租约（lease.rs:173-177、:304-323）。未知/已移除/已过期都按上游回 `invalid`。
     *
     * [caller] 为空或不匹配回 403；[currentBinding] 非空时先做账号变化校验：
     * 同账号的租约绑定与当前快照不一致会被移除并回 409 `verification_account_changed`。
     */
    fun check(
        requestId: String,
        caller: LeaseCaller?,
        currentBinding: LeaseBinding? = null,
    ): LeaseCheck = lock.withLock {
        val at = now()
        if (currentBinding != null) {
            val changed = entries.entries.removeAll { (_, entry) ->
                entry.binding.provider == currentBinding.provider &&
                    entry.binding.account == currentBinding.account &&
                    entry.binding != currentBinding
            }
            if (changed) {
                return LeaseCheck.Rejected(
                    LeaseError.accountChanged("领取账号凭据已变化，验证租约已取消"),
                )
            }
        }
        pruneLocked(at)
        val entry = entries[requestId] ?: return LeaseCheck.Invalid
        val allowed = when (caller) {
            is LeaseCaller.Owner -> entry.ownerId == caller.ownerId
            is LeaseCaller.ClaimBinding -> entry.binding == caller.binding
            null -> false
        }
        if (!allowed) {
            return LeaseCheck.Rejected(
                LeaseError.forbidden("领取租约不属于当前调用或账号"),
            )
        }
        return LeaseCheck.Active(
            phase = entry.phase,
            clientId = entry.clientId,
            expiresAt = entry.expiresAt,
            remainingMs = (entry.deadlineMs - at).coerceAtLeast(0L),
        )
    }

    /**
     * 关闭租约（lease.rs:304-323）：只有原 owner 能关闭；未知租约 wire 回 `{closed:false}`。
     */
    fun close(requestId: String, owner: LeaseOwner): LeaseCloseResult = lock.withLock {
        val at = now()
        val existed = entries.containsKey(requestId)
        pruneLocked(at)
        val entry = entries[requestId]
            ?: return LeaseCloseResult.NotClosed(
                if (existed) LeaseTerminalState.EXPIRED else LeaseTerminalState.INVALID,
            )
        if (entry.ownerId != owner.id) {
            return LeaseCloseResult.Rejected(
                LeaseError.forbidden("只有原领取调用可以关闭租约"),
            )
        }
        entries.remove(requestId)
        return LeaseCloseResult.Closed
    }

    // ── 失效 / 过期 / 查询 ─────────────────────────────────────────────────

    /**
     * 账号凭据或身份变化时移除租约（lease.rs:329-359）。[currentBinding] 为空表示该账号已不可用，
     * 移除其全部租约。返回移除条数；调用方据此决定是否回 409。
     */
    fun invalidateAccount(
        provider: String,
        account: String,
        currentBinding: LeaseBinding?,
    ): Int = lock.withLock {
        pruneLocked(now())
        val before = entries.size
        entries.entries.removeAll { (_, entry) ->
            entry.binding.provider == provider && entry.binding.account == account &&
                (currentBinding == null || entry.binding != currentBinding)
        }
        before - entries.size
    }

    /** 插件卸载/重载时清掉该 provider 的全部租约（lease.rs:230-233 `forget`）。 */
    fun invalidateProvider(provider: String): Int = lock.withLock {
        val before = entries.size
        entries.entries.removeAll { (_, entry) -> entry.binding.provider == provider }
        before - entries.size
    }

    /** 主动清理过期租约（上游在每个入口 `prune`）；返回移除条数。 */
    fun expire(): Int = lock.withLock {
        val at = now()
        val removed = pruneLocked(at)
        pruneConsumedLocked(at)
        removed
    }

    /** 等待中的租约（已发布任务、phase=WAITING），按插入顺序（lease.rs:180-214）。 */
    fun waitingEntries(): List<LeaseEntryView> = lock.withLock {
        val at = now()
        pruneLocked(at)
        entries.mapNotNull { (id, entry) ->
            if (entry.phase != LeasePhase.WAITING || !entry.alive(at) || entry.task == null) {
                return@mapNotNull null
            }
            LeaseEntryView(
                requestId = id,
                provider = entry.binding.provider,
                accountId = entry.binding.account,
                planId = entry.planId,
                configId = entry.configId,
                clientId = entry.clientId,
                phase = entry.phase,
                expiresAt = entry.expiresAt,
                remainingMs = (entry.deadlineMs - at).coerceAtLeast(0L),
            )
        }
    }

    /** 等待目标去重（provider+account），保持插入顺序（lease.rs:187-204）。 */
    fun waitingTargets(): List<LeaseTarget> {
        val seen = HashSet<Pair<String, String>>()
        val targets = ArrayList<LeaseTarget>()
        for (view in waitingEntries()) {
            if (seen.add(view.provider to view.accountId)) {
                targets += LeaseTarget(view.provider, view.accountId)
            }
        }
        return targets
    }

    /** 是否存在等待中的领取验证（lease.rs:206-214）。 */
    fun hasWaitingTasks(): Boolean = waitingEntries().isNotEmpty()

    /** 当前租约条数（已清理过期项）。 */
    fun size(): Int = lock.withLock {
        pruneLocked(now())
        entries.size
    }

    // ── 校验辅助 ───────────────────────────────────────────────────────────

    private fun pruneLocked(at: Long): Int {
        val before = entries.size
        entries.entries.removeAll { (_, entry) -> !entry.alive(at) }
        return before - entries.size
    }

    private fun pruneConsumedLocked(at: Long) {
        consumed.entries.removeAll { (_, proofs) ->
            proofs.removeAll { proof -> proof.at <= 0 || proof.at > at || at - proof.at >= CONSUMED_FRESH_MS }
            proofs.isEmpty()
        }
    }

    private fun slotProblem(slot: LeaseSlot): LeaseError? = when {
        !validText(slot.conversation, MAX_CONVERSATION) -> LeaseError.badParams("领取验证状态位置无效")
        !validText(slot.key, MAX_STATE_KEY) -> LeaseError.badParams("领取验证状态位置无效")
        slot.schema <= 0 || slot.schema > MAX_SCHEMA -> LeaseError.badParams("领取验证状态位置无效")
        else -> null
    }

    private fun bindingProblem(binding: LeaseBinding): LeaseError? = when {
        !validText(binding.provider, MAX_PROVIDER) -> LeaseError.badParams("验证码提交缺少有效的账号或配置标识")
        !validText(binding.account, MAX_ACCOUNT) -> LeaseError.badParams("验证码提交缺少有效的账号或配置标识")
        binding.identity != null && !validOptionalText(binding.identity, MAX_ACCOUNT) ->
            LeaseError.badParams("验证码提交缺少有效的账号或配置标识")
        !validText(binding.credentialDigest, MAX_DIGEST) ->
            LeaseError.badParams("验证码提交缺少有效的账号或配置标识")
        else -> null
    }

    private fun taskProblem(requestId: String, entry: Entry, request: LeaseTaskRequest): LeaseError? {
        val denied = LeaseError.forbidden("领取验证状态与宿主租约不匹配")
        if (request.requestId != requestId) return denied
        if (request.provider != entry.binding.provider ||
            request.accountId != entry.binding.account ||
            request.planId != entry.planId ||
            request.configId != entry.configId ||
            request.expiresAt != entry.expiresAt
        ) {
            return denied
        }
        if (!validOptionalText(request.planName, MAX_PLAN_NAME)) return denied
        val config = request.config
        if (config.engine != "aliyun" || config.protocol != null && config.protocol !in setOf("v2", "v3")) {
            return denied
        }
        if (!validText(config.prefix, MAX_PLAN_ID) || !validText(config.sceneId, MAX_PLAN_ID) ||
            !validText(config.region, MAX_PLAN_ID)
        ) {
            return LeaseError.badParams("验证码提交缺少有效的账号或配置标识")
        }
        return null
    }

    private fun normalizedIdentity(binding: LeaseBinding): String =
        normalizedIdentity(binding.provider, binding.account, binding.identity)

    private fun normalizedIdentity(provider: String, account: String, identity: String?): String =
        identity ?: account

    private fun slotKey(entry: Entry): SlotKey = SlotKey(
        provider = entry.binding.provider,
        account = entry.binding.account,
        identity = normalizedIdentity(entry.binding),
        conversation = entry.slot.conversation,
        key = entry.slot.key,
    )

    private fun denied() = LeaseError.forbidden("领取验证状态与宿主租约不匹配")

    private fun validText(value: String?, limit: Int): Boolean =
        value != null && value.isNotBlank() && value.length <= limit &&
            value.none { it.isISOControl() }

    /** 上游身份/planName 允许空字符串，但仍然拒绝控制字符与超长。 */
    private fun validOptionalText(value: String?, limit: Int): Boolean =
        value != null && value.length <= limit &&
            value.none { it.isISOControl() }

    private fun validProof(proof: String): Boolean =
        proof.isNotBlank() && proof.length <= MAX_PROOF &&
            !proof.contains('\r') && !proof.contains('\n') && !proof.contains('\u0000')

    companion object {
        /** lease.rs:21 `MAX_WAIT_MS`。 */
        const val MAX_WAIT_MS: Long = 50_000L

        /** lease.rs:22 `MAX_PENDING`。 */
        const val DEFAULT_MAX_PENDING: Int = 128

        private const val CONSUMED_FRESH_MS: Long = 120_000L
        private const val MAX_CONSUMED: Int = 128

        private const val MAX_REQUEST_ID = 128
        private const val MAX_CLIENT_ID = 128
        private const val MAX_PROVIDER = 128
        private const val MAX_ACCOUNT = 512
        private const val MAX_PLAN_ID = 256
        private const val MAX_PLAN_NAME = 512
        private const val MAX_CONVERSATION = 256
        private const val MAX_STATE_KEY = 128
        private const val MAX_DIGEST = 128
        private const val MAX_PROOF = 16_384
        private const val MAX_SCHEMA: Long = 0xFFFF_FFFFL

        /** 上游 `vclaim_{32 random bytes hex}`（lease.rs:269-271）。 */
        fun randomRequestId(): String {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            return "vclaim_" + bytes.joinToString("") { "%02x".format(it) }
        }

        /** 上游 `format!("{:x}", Sha256::digest(proof))[..32]`（transaction.rs:222-223）。 */
        fun proofHash(proof: String): String =
            MessageDigest.getInstance("SHA-256").digest(proof.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
                .take(32)
    }
}
