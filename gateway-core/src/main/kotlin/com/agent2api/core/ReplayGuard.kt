package com.agent2api.core

/**
 * 请求级禁止重放：真实调用的任务准备与固定消息投递共用同一宿主安全对象。
 *
 * 上游锚点：`desktop-tauri/src-tauri/server/src/server/core/upstream/replay_guard.rs`
 * （Agent2API v3.7.6，415 行）。一份入站请求共享一个 [ReplayGuard]；账号/提供商尝试、
 * 视觉子调用和续写不能重建它。开启调用、撤销调用、准备冻结共用一把短锁，锁内不调用
 * 外部代码或网络。blocked 只表示不得再开调用，不证明创建已发送；进入准备后即使得到
 * NotSent 也不解除。这不是跨入站请求的幂等机制，也不是任务提交/停止许可；后两者仍由
 * 受控执行器裁决。
 *
 * Kotlin 适配（语义不变，机制按 JVM 落地）：
 *  - Rust `Mutex` 中毒会永久关闭准入并返回 [ReplayError.Unavailable]；JVM `synchronized`
 *    不会中毒，因此 [ReplayError.Unavailable] 只保留「调用代次耗尽」这一条路径
 *    （[Long.MAX_VALUE] 之后不再签发新代次）。
 *  - Rust 用 `Drop for CallLease` 同步撤销；Kotlin 没有确定性析构，[CallLease] 实现
 *    [AutoCloseable]，所有者必须在真实调用终止（流式含响应流）时 `close()`，推荐 `use {}`。
 *    故意不提供 `copy`，租约仍是唯一调用所有者。
 *  - Rust 的 `Result<T, ReplayError>` 以密封结果 [CallOpenResult] / 可空返回值表达，
 *    避免用异常做正常控制流。
 */

/**
 * 仅供宿主处理的拒绝原因，不从插件错误码、JSON 或字符串恢复权限。
 *
 * 对应 `replay_guard.rs:17-24`。
 */
enum class ReplayError {
    Blocked,
    CallActive,
    Revoked,

    /** 调用代次耗尽（Rust 侧还有锁中毒路径）；永久关闭准入，不尝试恢复。 */
    Unavailable,
}

/**
 * 仅用于请求详情诊断的不可重放依据：记录触发阶段与宿主判定理由，不影响安全决策。
 *
 * 对应 `replay_guard.rs:27-31`。
 */
data class ReplayBlockDetail(
    val stage: String,
    val basis: String,
)

/**
 * 阶段标签：只用于展示，不参与放行/拦截决策。
 *
 * 对应 `replay_guard.rs:33-46` 的 `stage_label`。
 */
fun stageLabel(stage: String): String = when (stage) {
    "pre_connect" -> "发起请求前"
    "connect_failed" -> "建立上游连接"
    "http_rejected" -> "上游 HTTP 拒收"
    "headers_timeout" -> "等待上游响应头超时"
    "send_or_response_uncertain" -> "发送请求或等待响应"
    "upstream_response" -> "已收到上游响应"
    "response_read" -> "读取上游响应"
    "stream_started" -> "流式输出已开始"
    "lock_poisoned" -> "重放保护异常"
    else -> "提交阶段"
}

/**
 * 仅作早停返回值；是否禁止重放仍须读取宿主安全对象，不能按错误码推断。
 *
 * 对应 `replay_guard.rs:11-14` 的 `blocked_error`：409 + `request_replay_blocked`。
 */
fun replayBlockedError(): GatewayError =
    GatewayError(
        status = 409,
        message = "本次请求已禁止重放，未开启新的对话调用",
        code = "request_replay_blocked",
    )

/**
 * `ReplayGuard` 的可变状态本体。所有读写都在 `synchronized(state)` 内完成，
 * 对应上游 `State`（`replay_guard.rs:53-62`）与其 `Mutex`。
 */
internal class ReplayGuardState {
    var blocked = false
    var permanentBlock = false
    var lastGeneration = 0L
    var activeGeneration: Long? = null
    var frozenGeneration: Long? = null
    var rejectionVerifiedGeneration: Long? = null
    var blockDetail: ReplayBlockDetail? = null
    var lastUnsubmittedStage: String? = null
}

/**
 * 不可序列化的请求安全对象。只保存当前调用和永久禁止位，不保存每轮历史或业务 ID。
 *
 * 对应 `replay_guard.rs:49-79`。
 */
class ReplayGuard {
    internal val state = ReplayGuardState()

    /**
     * 只读判断，不能把 false 当作准入凭证；真正开启调用必须经过 [openCall]。
     *
     * 对应 `replay_guard.rs:83-88`。JVM 锁不会中毒，因此这里不存在「异常即禁止」分支。
     */
    fun blocked(): Boolean = synchronized(state) { state.blocked || state.permanentBlock }

    /** 对应 `replay_guard.rs:90-98`。 */
    fun blockDetail(): ReplayBlockDetail? = synchronized(state) { state.blockDetail }

    /** 对应 `replay_guard.rs:100-102`。 */
    fun lastUnsubmittedStage(): String? = synchronized(state) { state.lastUnsubmittedStage }

    /** 对应 `replay_guard.rs:104-114`。 */
    fun blockedReason(): String {
        val detail = blockDetail()
        return if (detail != null) {
            "已进入不可重放状态（阶段：${stageLabel(detail.stage)}；依据：${detail.basis}），只记录账号状态，不重发不换号"
        } else {
            "已进入不可重放状态，只记录账号状态，不重发不换号"
        }
    }

    /**
     * 同一请求只准一个活动调用；不会自动替换或撤销旧调用。
     * 调用所有者必须先 close，下一轮才能取得新的、不可复用的代次。
     *
     * 对应 `replay_guard.rs:118-138`。
     */
    fun openCall(): CallOpenResult = synchronized(state) {
        if (state.blocked || state.permanentBlock) {
            return@synchronized CallOpenResult.Denied(ReplayError.Blocked)
        }
        if (state.activeGeneration != null) {
            return@synchronized CallOpenResult.Denied(ReplayError.CallActive)
        }
        // Rust `checked_add(1)` 耗尽即永久关闭；JVM Long 会静默回绕，必须显式挡在 MAX_VALUE。
        if (state.lastGeneration == Long.MAX_VALUE) {
            state.blocked = true
            state.permanentBlock = true
            state.activeGeneration = null
            return@synchronized CallOpenResult.Denied(ReplayError.Unavailable)
        }
        val generation = state.lastGeneration + 1
        state.lastGeneration = generation
        state.activeGeneration = generation
        state.frozenGeneration = null
        state.rejectionVerifiedGeneration = null
        state.lastUnsubmittedStage = null
        CallOpenResult.Opened(CallLease(this, generation))
    }

    /** 对应 `replay_guard.rs:140-157`。 */
    internal fun revoke(generation: Long) {
        synchronized(state) {
            if (state.activeGeneration == generation) state.activeGeneration = null
            if (state.frozenGeneration == generation) {
                // 仅在宿主 HTTP 栈亲眼收到「未执行即拒绝」的状态码且无其他不安全事件时放行下一轮尝试；
                // 否则保持永久禁止重放，不从插件侧恢复发送资格。
                if (!state.permanentBlock && state.rejectionVerifiedGeneration == generation) {
                    state.blocked = false
                } else {
                    state.permanentBlock = true
                }
                state.frozenGeneration = null
                state.rejectionVerifiedGeneration = null
            }
        }
    }

    /** 测试与诊断用的只读代次快照，不为验证而暴露可变状态。 */
    internal fun snapshotGeneration(): Long = synchronized(state) { state.lastGeneration }
}

/** `openCall` 的密封结果，对应上游 `Result<CallLease, ReplayError>`（`replay_guard.rs:118`）。 */
sealed class CallOpenResult {
    class Opened(val lease: CallLease) : CallOpenResult()

    class Denied(val error: ReplayError) : CallOpenResult()
}

/**
 * 唯一调用所有者；故意不提供 `copy`，不能把它作为 worker 的共享引用。
 * 所有者应活到真实调用终止（流式含响应流），取消/超时则同步撤销。
 *
 * 对应 `replay_guard.rs:178-200`；Rust 的 `Drop` 撤销由 [close] 承担。
 */
class CallLease internal constructor(
    private val request: ReplayGuard,
    private val generation: Long,
) : AutoCloseable {
    /**
     * worker 只拿这份轻量引用；它不持有租约，不能延缓所有者 close 时的撤销。
     * 签发不是准入完成，freeze 会在同一把锁下重新核对当前活动代次。
     */
    fun preparation(): PreparationRef = PreparationRef(request, generation)

    /**
     * 同步撤销；只更新内存权限，不做网络清理。重复 close 无害（代次核对天然幂等），
     * 与 Rust `close(self)` 消耗租约等价。
     */
    override fun close() {
        request.revoke(generation)
    }
}

/**
 * 只能由调用租约签发的准备引用，没有公开构造入口。
 * 只保留请求安全状态，不保留所有者、遥测、账号材料或远程任务。
 *
 * 对应 `replay_guard.rs:204-305`。
 */
class PreparationRef internal constructor(
    private val request: ReplayGuard,
    private val generation: Long,
) {
    /**
     * 在宿主接受 Preparing、发布预留或启动 worker 之前调用；失败就不得进入准备。
     * 必须在实际准备边界调用，不能缓存一次成功结果供未来任务当作提交许可。
     *
     * freeze 先赢：永久禁止后续调用，原调用仍可继续接收结果及承担停止责任。
     * close 先赢：即使下一代已开启，旧引用仍返回 [ReplayError.Revoked]，不能冻结新调用。
     * 同一仍活跃调用的重复冻结幂等；本接口不代替执行器的一次性创建/停止许可。
     *
     * 对应 `replay_guard.rs:217-236`。返回 null 表示 `Ok(())`。
     */
    fun freeze(): ReplayError? = synchronized(request.state) {
        // 必须先核对代次，不能因为 blocked 已为 true 就放行被撤销的旧引用。
        if (request.state.activeGeneration != generation) return@synchronized ReplayError.Revoked
        if (request.state.frozenGeneration == generation) {
            // 同一活跃代次在首次冻结并锁死重放后，仍需继续完成多阶段提交；
            // 同代幂等放行必须先于 permanent_block 检查。
            request.state.blocked = true
            return@synchronized null
        }
        if (request.state.permanentBlock) return@synchronized ReplayError.Revoked
        request.state.blocked = true
        request.state.frozenGeneration = generation
        request.state.rejectionVerifiedGeneration = null
        null
    }

    /**
     * 仅供宿主 HTTP 层调用：当单次出站明确收到「未开始流、未受理任务」的 HTTP 拒绝状态码，
     * 或确认在写出请求前失败（如建连失败）时标记，允许本轮租约撤销后释放跨账号/重试资格。
     *
     * 对应 `replay_guard.rs:240-242`。
     */
    fun confirmUnsubmittedHttpRejection() {
        confirmUnsubmittedHttpRejectionWithStage("http_rejected")
    }

    /** 对应 `replay_guard.rs:244-254`。 */
    fun confirmUnsubmittedHttpRejectionWithStage(stage: String) {
        synchronized(request.state) {
            if (!request.state.permanentBlock &&
                request.state.activeGeneration == generation &&
                request.state.frozenGeneration == generation
            ) {
                request.state.rejectionVerifiedGeneration = generation
                request.state.lastUnsubmittedStage = stage
            }
        }
    }

    /**
     * 仅供宿主 HTTP 层调用：在同一次对话调用内获准发起下一次受限重发前，
     * 撤销上一轮的「安全拒收」确认标记，避免重发在准备/发送中途失败时仍沿用旧确认放行外层重放。
     *
     * 对应 `replay_guard.rs:258-266`。
     */
    fun revokeUnsubmittedHttpRejection() {
        synchronized(request.state) {
            if (request.state.activeGeneration == generation &&
                request.state.rejectionVerifiedGeneration == generation
            ) {
                request.state.rejectionVerifiedGeneration = null
            }
        }
    }

    /**
     * 永久锁死当前请求的重放资格（收到 2xx、流已开始、或发生结果未确认的网络异常）。
     *
     * 对应 `replay_guard.rs:269-275`。
     */
    fun lockPermanentReplayBlock() {
        synchronized(request.state) {
            request.state.blocked = true
            request.state.permanentBlock = true
            request.state.rejectionVerifiedGeneration = null
        }
    }

    /** 对应 `replay_guard.rs:277-287`；首个 block_detail 不被覆盖。 */
    fun lockPermanentReplayBlockWithDetail(stage: String, basis: String) {
        synchronized(request.state) {
            request.state.blocked = true
            request.state.permanentBlock = true
            request.state.rejectionVerifiedGeneration = null
            request.state.lastUnsubmittedStage = null
            if (request.state.blockDetail == null) {
                request.state.blockDetail = ReplayBlockDetail(stage, basis)
            }
        }
    }

    /**
     * 仅在已永久禁止重放的前提下，补充记录读取响应阶段中断的诊断依据，不改变放行/拦截决策。
     *
     * 对应 `replay_guard.rs:290-304`。
     */
    fun noteResponseReadFailure() {
        synchronized(request.state) {
            if (request.state.permanentBlock &&
                request.state.blockDetail?.stage in setOf<String?>(null, "upstream_response")
            ) {
                request.state.blockDetail = ReplayBlockDetail(
                    stage = "response_read",
                    basis = "请求已提交给上游，读取响应阶段连接中断",
                )
            }
        }
    }
}
