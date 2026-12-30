package com.agent2api.core

import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 实时排队快照，对应上游 `LiveQueueSnapshot`。
 *
 * [position] 为 1 起始的位置，只在有候选交集的 waiter 之间计算；[total] 至少为 1。
 * [waitedMs] 为从入队到查询时刻的单调等待毫秒数（向下取整，不小于 0）。
 */
data class LiveQueueSnapshot(
    val position: Int,
    val total: Int,
    val waitedMs: Long,
    val reason: String,
)

/**
 * 队列使用的单调时钟。默认取 [System.nanoTime]，测试与回放可注入手动时钟。
 * 只允许往前走的纳秒读数；即使读数回退，对外等待时间也会钳制为 0。
 */
fun interface QueueMonotonicClock {
    fun nowNanos(): Long

    companion object {
        val SYSTEM: QueueMonotonicClock = QueueMonotonicClock { System.nanoTime() }
    }
}

/**
 * `notify_one` 的确定性观察口，便于运行时桥接协程等待者以及纯单测断言“定向唤醒”。
 * 回调在队列内部监视器释放之后触发，每次对一个 waiter 调用一次 notify_one 就回调一次；
 * 等待许可本身仍按 Tokio Notify 的单许可语义合并。
 */
fun interface QueueWakeObserver {
    fun onWake(waiterSeq: Long)
}

/**
 * 进程级（默认 [SHARED]）或隔离的实时队列查询目录。
 *
 * 对应上游全局 `LIVE_QUEUES`：`request_id`（trim 后非空）映射到弱引用的队列和该 ticket 的 seq。
 * 目录只保存弱引用，队列被回收后查询返回 null；测试可传入独立目录，避免跨用例共享全局状态。
 */
class AccountQueueLiveDirectory {
    private val monitor = Any()
    private val entries = HashMap<String, QueueLiveEntry>()

    internal fun register(requestId: String, queue: AccountQueue, seq: Long) {
        synchronized(monitor) {
            entries[requestId] = QueueLiveEntry(WeakReference(queue), seq)
        }
    }

    internal fun unregisterIfSeq(requestId: String, seq: Long) {
        if (requestId.isEmpty()) return
        synchronized(monitor) {
            val existing = entries[requestId]
            if (existing != null && existing.seq == seq) {
                entries.remove(requestId)
            }
        }
    }

    internal fun lookup(requestId: String): Pair<AccountQueue, Long>? {
        val id = requestId.trim()
        if (id.isEmpty()) return null
        return synchronized(monitor) {
            val entry = entries[id]
            if (entry == null) {
                null
            } else {
                val queue = entry.queue.get()
                if (queue == null) {
                    // 上游会返回 None；这里顺手清掉已失效的弱引用条目，查询语义不变。
                    entries.remove(id)
                    null
                } else {
                    queue to entry.seq
                }
            }
        }
    }

    /** 查询请求当前的实时排队快照；未知、空白或已结束的请求返回 null。 */
    fun liveState(requestId: String): LiveQueueSnapshot? {
        val (queue, seq) = lookup(requestId) ?: return null
        return queue.snapshotFor(seq)
    }

    companion object {
        val SHARED: AccountQueueLiveDirectory = AccountQueueLiveDirectory()
    }
}

private class QueueWaiter(
    val seq: Long,
    var candidates: Set<String>,
    val startedAtNanos: Long,
    var reason: String,
    val wake: AccountQueue.WakeLatch,
)

private class QueueLiveEntry(
    val queue: WeakReference<AccountQueue>,
    val seq: Long,
)

private fun waiterSharesCandidate(first: Set<String>, second: Set<String>): Boolean =
    first.isEmpty() || second.isEmpty() || first.any(second::contains)

private fun queueElapsedMillis(startedAtNanos: Long, nowNanos: Long): Long =
    (nowNanos - startedAtNanos).coerceAtLeast(0L) / 1_000_000L

/**
 * 上游 `core/upstream/account_queue.rs` 的纯 Kotlin 确定性移植：
 * - 先到先得（FIFO）的本地排队、按候选集共享判定冲突的实时位置；
 * - 候选集为空表示“任意账号都可唤醒”的通配 waiter；
 * - 定向唤醒各账号的队首 waiter，removed/released 的候选只唤醒受影响账号的队首；
 * - 准入检查（[hasEarlierWaiterFor]）、完成释放（[QueueTicket.finishClaimed]）与
 *   取消/超时/断开（[QueueTicket.cancel] / [QueueTicket.close]）的无广播语义。
 *
 * 本类不包含网络、数据库、Tokio/live registry 的运行时接入，也不做任何休眠/轮询；
 * `panel_events` 通知、tokio Notify 到协程的桥接、以及偶发清理均在运行时接线层完成。
 *
 * 线程安全由两个独立监视器保证：队列状态用本类私有 monitor（所有状态读写都在锁内），
 * 实时目录用自己的 monitor（短暂持有），唤醒许可用原子布尔。所有唤醒与 [QueueWakeObserver]
 * 回调都在队列 monitor 释放后触发，避免在持锁时执行外部代码。
 *
 * 与上游的 Kotlin 适配点：
 * 1. `max_requests` 是 `Int`；`<= 0` 一律视为禁用（上游 `usize` 只会有 0），拒绝时返回当前等待数；
 * 2. `Drop` 没有确定性析构，由 [QueueTicket.cancel]/[AutoCloseable.close] 显式等价；
 * 3. 多候选账号在同一轮中的通知顺序按 waiter seq 升序确定化（上游 HashSet 顺序不确定，但目标集合相同）。
 */
class AccountQueue(
    private val clock: QueueMonotonicClock = QueueMonotonicClock.SYSTEM,
    private val wakeObserver: QueueWakeObserver? = null,
    private val liveDirectory: AccountQueueLiveDirectory = AccountQueueLiveDirectory.SHARED,
) {
    private val monitor = Any()
    private var nextSeq: Long = 0L
    private val waiters = ArrayList<QueueWaiter>()

    /** 单个 waiter 的 Tokio `Notify` 等价物：至多存一个许可，重复 notify_one 会合并。 */
    internal class WakeLatch {
        private val pending = AtomicBoolean(false)

        fun notifyOne() {
            pending.set(true)
        }

        fun tryConsume(): Boolean = pending.getAndSet(false)

        fun isPending(): Boolean = pending.get()

        fun clear() {
            pending.set(false)
        }
    }

    /** 入队结果；[Rejected] 携带当前等待数（队列禁用或已满）。 */
    sealed interface EnqueueResult {
        data class Accepted(val ticket: QueueTicket) : EnqueueResult
        data class Rejected(val waitingCount: Int) : EnqueueResult
    }

    /**
     * 尝试把请求放入本地等待队列。容量满或禁用时不会消耗序号、也不会写入实时目录。
     * 新请求入队本身不会唤醒任何 waiter。
     */
    fun enqueue(
        requestId: String,
        candidates: Set<String>,
        reason: String,
        maxRequests: Int,
    ): EnqueueResult {
        val trimmedRequestId = requestId.trim()
        val admission: Pair<QueueWaiter?, Int> = synchronized(monitor) {
            if (maxRequests <= 0 || waiters.size >= maxRequests) {
                null to waiters.size
            } else {
                // 对应 next_seq.wrapping_add(1).max(1)：Long.MAX_VALUE 折回后落到 1。
                nextSeq = (nextSeq + 1L).coerceAtLeast(1L)
                val created = QueueWaiter(
                    seq = nextSeq,
                    candidates = candidates.toSet(),
                    startedAtNanos = clock.nowNanos(),
                    reason = reason,
                    wake = WakeLatch(),
                )
                waiters.add(created)
                created to waiters.size
            }
        }
        val waiter = admission.first ?: return EnqueueResult.Rejected(admission.second)
        if (trimmedRequestId.isNotEmpty()) {
            liveDirectory.register(trimmedRequestId, this, waiter.seq)
        }
        return EnqueueResult.Accepted(
            QueueTicket(this, waiter.seq, trimmedRequestId, waiter.startedAtNanos, waiter.wake),
        )
    }

    /**
     * 是否已有更早的 waiter 覆盖该账号（或为空候选的通配 waiter）。
     * [mySeq] 为 null 表示按“新到达请求”判断：队列中任一匹配 waiter 都算更早；
     * 传入自己的 seq 时只检查 seq 更小的 waiter。空账号恒返回 false（与上游早退一致）。
     */
    fun hasEarlierWaiterFor(accountId: String, mySeq: Long? = null): Boolean {
        if (accountId.isEmpty()) return false
        synchronized(monitor) {
            for (waiter in waiters) {
                val arrivedEarlier = mySeq == null || waiter.seq < mySeq
                if (arrivedEarlier &&
                    (waiter.candidates.isEmpty() || waiter.candidates.contains(accountId))
                ) {
                    return true
                }
            }
            return false
        }
    }

    /**
     * 某账号出现可用槽位：只唤醒队列中第一个候选匹配的 waiter（通配 waiter 也匹配）。
     * 不会出队、不会广播，也不会碰同账号后面的 waiter。空账号是 no-op。
     */
    fun notifyAccountAvailable(accountId: String) {
        if (accountId.isEmpty()) return
        val target: Pair<Long, WakeLatch>? = synchronized(monitor) {
            waiters.firstOrNull { it.candidates.isEmpty() || it.candidates.contains(accountId) }
                ?.let { it.seq to it.wake }
        }
        if (target != null) {
            notifyWaiter(target.first, target.second)
        }
    }

    /** 当前仍在排队的 waiter 数量（只读诊断；上游为 cfg(test) 的 len）。 */
    fun waitingCount(): Int = synchronized(monitor) { waiters.size }

    /** 当前 waiter 的到达顺序快照（只读诊断，仅用于测试/观测）。 */
    fun waitingSeqs(): List<Long> = synchronized(monitor) { waiters.map { it.seq } }

    internal fun elapsedMillisSince(startedAtNanos: Long): Long =
        queueElapsedMillis(startedAtNanos, clock.nowNanos())

    /**
     * 更新 waiter 的候选与原因。空候选更新只改 reason（保留原候选、不唤醒）；
     * 非空更新把旧候选里被移除的账号释放出来，并在锁外唤醒这些账号当前的队首。
     * 返回 null 表示该 seq 已不在队列（例如已 finish/cancel）。
     */
    internal fun updateEntry(seq: Long, newCandidates: Set<String>, reason: String): Set<String>? {
        synchronized(monitor) {
            val entry = waiters.firstOrNull { it.seq == seq } ?: return null
            entry.reason = reason
            if (newCandidates.isEmpty()) return emptySet()
            val replacement = newCandidates.toSet()
            val released = entry.candidates.filterTo(LinkedHashSet()) { it !in replacement }
            entry.candidates = replacement
            return released
        }
    }

    /**
     * 从队列移除 waiter 并在实时目录中做带 seq 守卫的注销；返回被移除 waiter 的候选集。
     * 与上游相同：即使队列里找不到 waiter，也仍会按 requestId + seq 尝试注销目录条目。
     */
    internal fun removeEntry(seq: Long, requestId: String): Set<String>? {
        val removed: Set<String>? = synchronized(monitor) {
            val index = waiters.indexOfFirst { it.seq == seq }
            if (index >= 0) waiters.removeAt(index).candidates else null
        }
        if (requestId.isNotEmpty()) {
            liveDirectory.unregisterIfSeq(requestId, seq)
        }
        return removed
    }

    /**
     * 释放某 waiter 曾占用的候选：对每个未跳过的账号找当前队首并通知。
     * 候选集合为空（通配 waiter）时等价上游早退：只唤醒全局第一个 waiter，忽略 skipAccount。
     * 同 seq 只通知一次（多账号命中的去重）；通知顺序按 seq 升序，锁外执行。
     */
    internal fun wakeHeadsFor(accountIds: Set<String>, skipAccount: String?) {
        val targets: List<Pair<Long, WakeLatch>> = synchronized(monitor) {
            if (accountIds.isEmpty()) {
                val head = waiters.firstOrNull()
                if (head == null) emptyList() else listOf(head.seq to head.wake)
            } else {
                val picked = LinkedHashMap<Long, WakeLatch>()
                for (accountId in accountIds) {
                    if (skipAccount != null && accountId == skipAccount) continue
                    val head = waiters.firstOrNull { waiter ->
                        waiter.candidates.isEmpty() || waiter.candidates.contains(accountId)
                    }
                    if (head != null) picked[head.seq] = head.wake
                }
                picked.entries.sortedBy { it.key }.map { it.key to it.value }
            }
        }
        for ((seq, latch) in targets) {
            notifyWaiter(seq, latch)
        }
    }

    private fun notifyWaiter(seq: Long, latch: WakeLatch) {
        latch.notifyOne()
        wakeObserver?.onWake(seq)
    }

    /** 按 seq 计算实时排队快照（调用方在目录锁外调用，这里只锁队列 monitor）。 */
    internal fun snapshotFor(seq: Long): LiveQueueSnapshot? {
        synchronized(monitor) {
            val me = waiters.firstOrNull { it.seq == seq } ?: return null
            var total = 0
            var earlier = 0
            for (other in waiters) {
                if (waiterSharesCandidate(me.candidates, other.candidates)) {
                    total += 1
                    if (other.seq < me.seq) earlier += 1
                }
            }
            return LiveQueueSnapshot(
                position = earlier + 1,
                total = maxOf(total, 1),
                waitedMs = queueElapsedMillis(me.startedAtNanos, clock.nowNanos()),
                reason = me.reason,
            )
        }
    }

    companion object {
        /** 查询默认进程级目录；对应上游自由函数 `live_queue_state(request_id)`。 */
        fun liveQueueState(requestId: String): LiveQueueSnapshot? =
            AccountQueueLiveDirectory.SHARED.liveState(requestId)
    }
}

/**
 * 一次成功入队后的等待票据，对应上游 `QueueTicket`。
 *
 * 正常拿到账号后必须调用 [finishClaimed]；等待超时、客户端断开、切账号或上层取消时调用
 * [cancel]（或 `use { }` 的 [close]）。Kotlin 没有确定性 Drop，运行时接线层必须在 `finally`
 * 中保证 [close]，否则 waiter 会滞留在队列中并继续阻塞后续请求。
 *
 * 结算（finish/cancel）是幂等的：只有第一次调用会移除 waiter、清掉挂起许可并触发释放唤醒；
 * 之后重复调用不会再唤醒，[waitedMs] 固定为结算时刻的等待时间。
 */
class QueueTicket internal constructor(
    private val owner: AccountQueue,
    val seq: Long,
    val requestId: String,
    private val startedAtNanos: Long,
    private val wake: AccountQueue.WakeLatch,
) : AutoCloseable {
    private val lifecycle = Any()
    private var settled = false
    private var settledWaitedMs = 0L

    /** 尚未 finish/cancel。 */
    val isActive: Boolean
        get() = synchronized(lifecycle) { !settled }

    /** 当前已等待毫秒数；结算后返回结算时冻结的值。 */
    fun waitedMs(): Long = synchronized(lifecycle) {
        if (settled) settledWaitedMs else owner.elapsedMillisSince(startedAtNanos)
    }

    /** 是否有尚未取走的唤醒许可；结算后恒为 false。 */
    fun hasPendingWake(): Boolean = synchronized(lifecycle) {
        !settled && wake.isPending()
    }

    /** 取走一个已存唤醒许可；返回 true 表示此前确实被 notify 过。结算后恒为 false。 */
    fun takeWakePermit(): Boolean = synchronized(lifecycle) {
        if (settled) false else wake.tryConsume()
    }

    /**
     * 更新候选账号集合与展示原因，对应上游 `QueueTicket::update`。
     * 新候选集为空时只更新 reason、保留旧候选且不唤醒；否则计算旧候选减去新候选，
     * 先更新队列中的候选，再唤醒被释放账号当前的队首。已结算的 ticket 为 no-op。
     */
    fun update(candidates: Set<String>, reason: String) {
        val released = owner.updateEntry(seq, candidates, reason) ?: return
        if (released.isNotEmpty()) {
            owner.wakeHeadsFor(released, null)
        }
    }

    /**
     * 正常获得一个账号槽位后结束等待，对应上游 `finish_claimed`。
     *
     * [claimedAccountId] 为本次实际拿到的账号（上游 `Option<&str>`）；[claimedHasMoreSlots]
     * 表示该账号是否还有剩余并发槽位。移除 waiter 后释放其候选：
     * - 还有槽位：skip=null，被释放的候选账号（包括刚拿到的账号）都唤醒各自队首；
     * - 没有槽位：skip=claimedAccountId，不唤醒刚拿到的账号，只唤醒其他被释放候选的队首。
     *
     * @return 从入队到本次结算的等待毫秒数（冻结值）。
     */
    fun finishClaimed(claimedAccountId: String?, claimedHasMoreSlots: Boolean): Long {
        val waited: Long = synchronized(lifecycle) {
            if (settled) return settledWaitedMs
            settled = true
            val current = owner.elapsedMillisSince(startedAtNanos)
            settledWaitedMs = current
            wake.clear()
            current
        }
        val candidates = owner.removeEntry(seq, requestId)
        if (candidates != null) {
            val skipAccount = if (claimedHasMoreSlots) null else claimedAccountId
            owner.wakeHeadsFor(candidates, skipAccount)
        }
        return waited
    }

    /**
     * 取消等待（超时/断开/切账号），对应上游 `Drop for QueueTicket`：移除 waiter、清掉挂起许可，
     * 并唤醒受影响候选账号的当前队首。返回 true 表示本次调用完成了结算；已结算返回 false。
     */
    fun cancel(): Boolean {
        synchronized(lifecycle) {
            if (settled) return false
            settled = true
            settledWaitedMs = owner.elapsedMillisSince(startedAtNanos)
            wake.clear()
        }
        val candidates = owner.removeEntry(seq, requestId)
        if (candidates != null) {
            owner.wakeHeadsFor(candidates, null)
        }
        return true
    }

    /** AutoCloseable 入口，便于 `use { ticket -> ... }`；等价于 [cancel]。 */
    override fun close() {
        cancel()
    }
}
