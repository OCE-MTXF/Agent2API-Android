package com.agent2api.core

import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * 账号在途请求计数 + 计数凭证（纯内存状态，无网络/无 I/O）。
 *
 * 移植自上游 v3.7.6 `core/upstream/connections.rs`，供 Android 网关按账号做并发上限、
 * 面板上的「在途请求」读数与轮换时改绑。与桌面端的差异只在**释放时机**：
 * Rust 靠 `Drop`，本移植用 [ConnectionGuard.close]（`AutoCloseable`，可 `use {}`）显式释放；
 * 调用方必须保证错误分支也走到 `close`，等价于上游由 `Drop` 兜底的那条路径。
 *
 * 两个观察者回调对应上游两条通知链，默认空实现：
 * - [onCountChanged]：对应 `Connections.changed`（`tokio::sync::Notify`），只在
 *   [sub] 与成功的 [ConnectionGuard.tryRebind] 后触发，用于唤醒等待计数的任务；
 * - [onPanelEvent]：对应 `panel_events::notify(Change::Connections)`，在每次计数变化后触发。
 *
 * 上游 `Connections::new` 是 `Arc` 共享体；本类线程安全（内部 `synchronized`），
 * 直接在进程内复用同一实例即可，不需要额外的共享包装。
 */
class Connections(
    private val onCountChanged: () -> Unit = {},
    private val onPanelEvent: () -> Unit = {},
) {
    private val lock = Any()
    private val counts = HashMap<String, Long>()

    /** 快照：只含计数 > 0 的账号，按账号 id 升序（与上游 `snapshot()` 同口径）。 */
    fun snapshot(): List<Pair<String, Long>> = synchronized(lock) {
        counts.entries
            .filter { it.value > 0L }
            .sortedBy { it.key }
            .map { it.key to it.value }
    }

    /** 创建一个尚未绑定账号的凭证（等价上游 `ConnectionGuard::new`）。 */
    fun acquire(): ConnectionGuard = ConnectionGuard(this)

    /** 计数 +1；空 id = 没有账号的转发，不计数也不通知。 */
    internal fun add(accountId: String) {
        if (accountId.isEmpty()) return
        synchronized(lock) { counts[accountId] = (counts[accountId] ?: 0L) + 1L }
        onPanelEvent()
    }

    /**
     * 计数 -1，减到 0 删项；无记录时是**空操作但照样通知**。
     *
     * 上游在 `None` 分支之后仍会 `notify_waiters` + panel notify（幂等释放），
     * 所以这里不能因为「没找到」就提前返回 —— 那会让等待方错过一次唤醒。
     */
    internal fun sub(accountId: String) {
        if (accountId.isEmpty()) return
        synchronized(lock) {
            val count = counts[accountId]
            when {
                count == null -> Unit
                count <= 1L -> counts.remove(accountId)
                else -> counts[accountId] = count - 1L
            }
        }
        onCountChanged()
        onPanelEvent()
    }

    /**
     * 带并发上限的原子改绑：目标账号已达上限时**一个字节都不改**并返回 false。
     *
     * 与 [ConnectionGuard.rebind] 的差别只有「上限闸」：上游 `try_rebind` 在锁内
     * 先查上限、再搬计数，避免两个并发改绑同时越过上限。
     */
    internal fun tryMove(previous: String?, next: String?, limit: Long): Boolean = synchronized(lock) {
        if (next != null && limit > 0L && (counts[next] ?: 0L) >= limit) return false
        if (previous != null) {
            val count = counts[previous]
            if (count != null) {
                if (count <= 1L) counts.remove(previous) else counts[previous] = count - 1L
            }
        }
        if (next != null) counts[next] = (counts[next] ?: 0L) + 1L
        true
    }

    /** 改绑成功后的通知链（上游在放开计数锁之后才 notify）。 */
    internal fun notifyMoved() {
        onCountChanged()
        onPanelEvent()
    }
}

/**
 * 一条在途请求的计数凭证：持有哪个账号，就为该账号占一个计数。
 *
 * - [rebind]：先放旧账号、再给新账号 +1（同一账号不动）；
 * - [tryRebind]：同上，但目标账号达到上限时整体回退并返回 false；
 * - [handoff]：把计数**转移**给新凭证，自身变空（流式响应要活到字节下发完时用）；
 * - [close]：释放当前账号；幂等，重复调用不会把计数减成负数。
 *
 * 空字符串与 `null` 都表示「没有指定账号」，与上游归一化一致。
 */
class ConnectionGuard internal constructor(
    private val connections: Connections,
    boundAccountId: String? = null,
) : AutoCloseable {
    private var current: String? = normalizeAccountId(boundAccountId)

    /** 当前占用的账号；`null` = 这次尝试没有账号（环境变量旁路等）。 */
    val accountId: String?
        get() = current

    /** 改绑（无上限版）：`rebind(routeTarget.accountId)` 可直接传，空串按无账号处理。 */
    fun rebind(accountId: String?) {
        val next = normalizeAccountId(accountId)
        if (current == next) return
        current?.let(connections::sub)
        next?.let(connections::add)
        current = next
    }

    /**
     * 改绑（带上限）：目标账号已在途数 `>= limit` 时返回 false 且不改任何状态；
     * `limit <= 0` 表示不限。同一账号直接返回 true（不通知，与上游一致）。
     */
    fun tryRebind(accountId: String?, limit: Long): Boolean {
        val next = normalizeAccountId(accountId)
        if (current == next) return true
        if (!connections.tryMove(current, next, limit)) return false
        current = next
        connections.notifyMoved()
        return true
    }

    /**
     * 把当前账号的计数移交给新凭证，自身转为已释放（不再占用、`close` 变空操作）。
     *
     * 不是 clone：同一个账号被两份凭证各 +1 会让计数翻倍。
     */
    fun handoff(): ConnectionGuard {
        val handed = current
        current = null
        return ConnectionGuard(connections, handed)
    }

    /** 释放当前账号；幂等。 */
    override fun close() {
        current?.let(connections::sub)
        current = null
    }
}

private fun normalizeAccountId(value: String?): String? = value?.takeIf { it.isNotEmpty() }

/**
 * 长度截断自动续写的**纯判据与纯工具**（不含转发循环）。
 *
 * 移植自上游 v3.7.6 `core/upstream/continuation.rs`。上游的 `Continuation::complete` /
 * `stream` 会重新打上游（网络）并且是 `async` 流包装，不在本移植范围内；这里只保留
 * 两条链路共用的、可以单元测试的部分：
 *
 * - 六条截断判据 [looksTruncated]（工具轮优先、length 别名、正文空有思考、未闭合围栏、
 *   末段括号失衡、悬挂尾部 / 长思考短正文）；
 * - 复读停机闸 [similarity] / [isRepeat]（严格大于 0.5）；
 * - 续写请求体改写 [appendContinuation]（半截答案回放 + 续写指令）；
 * - 非流式体读数 [partsOfCompletion]、流式帧累积 [TurnAccumulator]；
 * - 跨轮 usage 合并 [sumTokens] / [usageJson] / [extractUsage]；
 * - 配置口径换算 [totalRoundsOf] / [plan]（续写次数 → 含首轮总轮数）。
 *
 * 与 ReplayGuard（`replay_guard.rs`，由 sc-replay-guard 独立移植）的边界：上游续写
 * 循环里会读 `telemetry.replay_guard().blocked()`，本对象**不**复制该类型；调用方的
 * 续写循环（尚未落地）应在每轮之前自行检查 ReplayGuard，语义与
 * `!telemetry.replay_guard().blocked()` 一致。
 */
object UpstreamContinuation {

    /** 上游声明「输出预算用尽」的全部写法（逐字对应上游 `LENGTH_FINISH_ALIASES`）。 */
    val LENGTH_FINISH_ALIASES: List<String> = listOf(
        "length",
        "max_tokens",
        "max_output_tokens",
        "max_token",
        "token_limit",
        "model_context_window_exceeded",
        "context_window_exceeded",
        "context_length_exceeded",
    )

    private val DANGLING_ENDING_CHARS: Set<Char> =
        setOf(',', '|', '｜', '\\', '/', '#', '-', '–', '—', ':', '：')

    private val SENTENCE_ENDING_CHARS: Set<Char> = setOf(
        '.', '!', '?', '。', '！', '？', ']', ')', '}', '`', '"', '\'', '”', '’', '』', '」',
    )

    private const val TAIL_SCAN_CHARS = 100

    /** 「极短正文」上限（上游 `_FRAGMENT_TEXT_LIMIT`）。 */
    private const val FRAGMENT_TEXT_MAX_CHARS = 40

    /** 「长思考」下限（上游 `_FRAGMENT_REASONING_MIN`）。 */
    private const val FRAGMENT_REASONING_MIN_CHARS = 200

    /**
     * 思考 / 正文的倍数（上游 `_FRAGMENT_REASONING_RATIO`）。
     *
     * 按当前两条常量永远点不亮（正文上限 40 ⇒ 门槛最高 160，而思考下限已是 200）；
     * 保留它是判据定义的一部分：改任何一条常量都会让它重新承重。
     */
    private const val FRAGMENT_REASONING_RATIO = 4

    /** 相似度停机阈值：严格大于才判复读（正好 0.5 继续）。 */
    const val SIMILARITY_STOP: Double = 0.5

    /**
     * 终止帧之后最多压住多少字节（上游 `MAX_HELD_BYTES`）。
     *
     * 上游流式包装用它在保住帧序的同时挡住「终止帧之后刷流」的上游；本移植不包装流，
     * 但把同一个上限暴露给未来的调用方正合适。
     */
    const val MAX_HELD_BYTES: Int = 1024 * 1024

    /** 续写指令（逐字照抄上游 `CONTINUE_INSTRUCTION`）。 */
    const val CONTINUE_INSTRUCTION: String =
        "请继续输出，从你中断的地方继续，不要重复已经写过的内容，不要重新开始。"

    /** 整轮只有思考、正文为空时用的指令（逐字照抄上游 `REASONING_ONLY_INSTRUCTION`）。 */
    const val REASONING_ONLY_INSTRUCTION: String = "Your previous response contained only " +
        "thinking/reasoning with no actual output. Provide the actual response now - either " +
        "text content or a tool call."

    /** 一轮上游答复的判据输入：可见正文、思考、是否出现工具调用、finish_reason。 */
    data class TurnParts(
        val text: String = "",
        val reasoning: String = "",
        val hasToolCalls: Boolean = false,
        val finish: String? = null,
    )

    /** 一次上报的用量（字段与上游 `usage::UsageTokens` 对齐）。 */
    data class UsageTokens(
        val prompt: Long = 0L,
        val completion: Long = 0L,
        val total: Long = 0L,
        val cacheRead: Long = 0L,
        val cacheCreation: Long = 0L,
        val cacheCreation1h: Long = 0L,
        val reasoning: Long = 0L,
        val credit: Double? = null,
    )

    /** `finish_reason` 是否属于「输出预算用尽」一族（大小写不敏感）。 */
    fun isLengthFinish(finish: String): Boolean =
        LENGTH_FINISH_ALIASES.any { it.equals(finish, ignoreCase = true) }

    /** 这一轮像不像说到一半就停了（六条判据，顺序与上游逐条对应）。 */
    fun looksTruncated(parts: TurnParts): Boolean {
        // 1. 工具轮永不续（在 length 判定之前）
        if (parts.hasToolCalls) return false
        // 2. 上游自己说「预算用尽」
        if (parts.finish?.let(::isLengthFinish) == true) return true
        val body = parts.text
        if (body.trim().isEmpty()) {
            // 3. 正文为空：有思考就再问一次；两者都空交给空答复兜底链
            return parts.reasoning.trim().isNotEmpty()
        }
        // 4. 代码围栏未闭合（数整篇）
        if (unclosedCodeFence(body)) return true
        val tail = lastChars(body, TAIL_SCAN_CHARS)
        // 5. 末段括号失衡（只认「走完仍未闭合」）
        if (unbalancedBrackets(tail)) return true
        // 6a. 悬挂尾部
        if (danglingTail(tail)) return true
        // 6b. 长思考 + 极短正文且不以句末符号收尾
        return stoppedAfterThinking(body, parts.reasoning)
    }

    /** 整轮只有思考、没有可见正文（决定追哪一条指令用）。 */
    fun looksReasoningOnly(parts: TurnParts): Boolean =
        !parts.hasToolCalls && parts.text.trim().isEmpty() && parts.reasoning.trim().isNotEmpty()

    /**
     * 逐字符**位置**相似度：取较短长度做窗口，数同一位置字符相同的比例。
     *
     * 按 Unicode 码点比较（与 Rust `chars()` 一致；emoji 算一个字符而不是两个 UTF-16 单元）。
     * 换度量等于换停机条件，不要顺手改用编辑距离。
     */
    fun similarity(left: String, right: String): Double {
        val a = left.codePoints().toArray()
        val b = right.codePoints().toArray()
        val overlap = minOf(a.size, b.size)
        if (overlap == 0) return 0.0
        var same = 0
        for (index in 0 until overlap) if (a[index] == b[index]) same++
        return same.toDouble() / overlap.toDouble()
    }

    /** 续出来的这一轮是不是上一轮的复读（严格大于 [SIMILARITY_STOP]）。 */
    fun isRepeat(previous: String, next: String): Boolean = similarity(previous, next) > SIMILARITY_STOP

    /**
     * 把请求体改写成「续写这一轮」的形状：半截答案当 assistant 回合回放，再追一句 user 指令。
     *
     * 回放用**原文**（不 trim），判据才用 trim 后的形状。没有 `messages` 数组、
     * 或它不是数组时返回 `null`（调用侧据此不续）。
     */
    fun appendContinuation(
        body: JsonObject,
        partial: String,
        reasoningOnly: Boolean = false,
    ): JsonObject? {
        val messages = body["messages"] as? JsonArray ?: return null
        val next = messages.toMutableList()
        if (partial.trim().isNotEmpty()) {
            next.add(
                buildJsonObject {
                    put("role", "assistant")
                    put("content", partial)
                },
            )
        }
        next.add(
            buildJsonObject {
                put("role", "user")
                put("content", if (reasoningOnly) REASONING_ONLY_INSTRUCTION else CONTINUE_INSTRUCTION)
            },
        )
        val map = body.toMutableMap()
        map["messages"] = JsonArray(next)
        return JsonObject(map)
    }

    /**
     * 从非流式 chat 完成体里读判据输入（`choices[0].message` 那一层）。
     *
     * `content` 允许为 null/缺失（按空串），`reasoning_content` 缺席时退回 `reasoning`
     * （只在前者缺席时取后者，避免同一份思考数两遍），`finish_reason` 空串视为没有。
     */
    fun partsOfCompletion(body: JsonObject): TurnParts? {
        val choice = (body["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return null
        val message = choice["message"] as? JsonObject ?: return null
        var parts = TurnParts(
            text = connectionStringField(message, "content") ?: "",
            reasoning = connectionStringField(message, "reasoning_content") ?: "",
            hasToolCalls = (message["tool_calls"] as? JsonArray)?.isNotEmpty() == true,
            finish = connectionStringField(choice, "finish_reason")?.takeIf { it.isNotEmpty() },
        )
        if (parts.reasoning.isEmpty()) {
            parts = parts.copy(reasoning = connectionStringField(message, "reasoning") ?: "")
        }
        return parts
    }

    /** 各轮可见正文直接拼接（上游被腰斩处没有换行，插分隔符会改坏 markdown/代码块）。 */
    fun joinText(rounds: List<String>): String = rounds.joinToString("")

    /**
     * 把「到目前为止客户端会看到的整体」组装成判据输入。
     *
     * 结构性判据问的是「答案写完了没有」，而答案是跨轮拼接的整体（上一轮留开的
     * ``` 正是这一轮关掉的），所以文本/思考读累积，`finish` 与 `has_tool_calls`
     * 读本轮（`finish_reason: length` 说的是这一轮，工具调用也是这一轮发起的）。
     */
    fun verdictOf(
        accumulatedText: String,
        accumulatedReasoning: String,
        anyToolCalls: Boolean,
        current: TurnParts,
    ): TurnParts = TurnParts(
        text = accumulatedText,
        reasoning = accumulatedReasoning,
        hasToolCalls = anyToolCalls || current.hasToolCalls,
        finish = current.finish,
    )

    /**
     * 多轮 usage 合并：token 四项与积分全部求和（每轮都是一次真实上游往返，
     * prompt_tokens 含前几轮历史）。`credit` 只要有一轮上报就算数，全部没上报才是 null。
     */
    fun sumTokens(rounds: List<UsageTokens>): UsageTokens {
        var prompt = 0L
        var completion = 0L
        var total = 0L
        var cacheRead = 0L
        var cacheCreation = 0L
        var cacheCreation1h = 0L
        var reasoning = 0L
        var credit: Double? = null
        for (round in rounds) {
            prompt += round.prompt
            completion += round.completion
            total += round.total
            cacheRead += round.cacheRead
            cacheCreation += round.cacheCreation
            cacheCreation1h += round.cacheCreation1h
            reasoning += round.reasoning
            credit = when {
                credit == null && round.credit == null -> null
                else -> (credit ?: 0.0) + (round.credit ?: 0.0)
            }
        }
        return UsageTokens(
            prompt = prompt,
            completion = completion,
            total = total,
            cacheRead = cacheRead,
            cacheCreation = cacheCreation,
            cacheCreation1h = cacheCreation1h,
            reasoning = reasoning,
            credit = credit,
        )
    }

    /**
     * 合并后的 token 数 → 规范 OpenAI 形状的 usage 对象（只在真的续写过、≥2 轮时使用）。
     *
     * 缺省项不写（`cache_creation_*` / reasoning / credit 为 0 或 null 时留键缺席），
     * 避免下游把「没有值」与「报了 0」混起来。
     */
    fun usageJson(tokens: UsageTokens): JsonObject = buildJsonObject {
        put("prompt_tokens", tokens.prompt)
        put("completion_tokens", tokens.completion)
        put("total_tokens", tokens.total)
        putJsonObject("prompt_tokens_details") { put("cached_tokens", tokens.cacheRead) }
        if (tokens.cacheCreation > 0L) put("cache_creation_input_tokens", tokens.cacheCreation)
        if (tokens.cacheCreation1h > 0L) put("cache_creation_1h_tokens", tokens.cacheCreation1h)
        if (tokens.reasoning > 0L) {
            putJsonObject("completion_tokens_details") { put("reasoning_tokens", tokens.reasoning) }
        }
        tokens.credit?.let { put("credit", it) }
    }

    /** 从一份 chat 完成体里取 token 数（缺失/非对象都按全 0）。 */
    fun tokensOfCompletion(body: JsonObject): UsageTokens =
        extractUsage(body["usage"]) ?: UsageTokens()

    /**
     * 从 usage 对象提取读数（上游 `usage::extract_usage` 的纯移植）。
     *
     * 口径：别名表取**第一个正数**；`total` 兜底 prompt+completion；`credit` 取第一个
     * 正数、负数丢弃、显式 0 保留（「报了 0」与「这家不给读数」是两件事）；
     * `magpie_deferred` 的延迟计数并入对应字段。
     *
     * 返回 null 只有一种情况：`usage` 不是对象。
     */
    fun extractUsage(usage: JsonElement?): UsageTokens? {
        val objectMap = usage as? JsonObject ?: return null
        val parsed = ChatUsage.fromChat(objectMap)
        return UsageTokens(
            prompt = saturatingAdd(parsed.prompt ?: 0L, parsed.deferredPrompt ?: 0L),
            completion = saturatingAdd(parsed.completion ?: 0L, parsed.deferredCompletion ?: 0L),
            total = saturatingAdd(
                saturatingAdd(parsed.totalTokens(), parsed.deferredPrompt ?: 0L),
                parsed.deferredCompletion ?: 0L,
            ),
            cacheRead = saturatingAdd(parsed.cacheRead ?: 0L, parsed.deferredCacheRead ?: 0L),
            cacheCreation = saturatingAdd(parsed.cacheCreation ?: 0L, parsed.deferredCacheWrite ?: 0L),
            cacheCreation1h = parsed.cacheCreation1h ?: 0L,
            reasoning = parsed.reasoning ?: 0L,
            credit = firstAmount(objectMap),
        )
    }

    /**
     * 配置口径 → 总轮数（**含首轮**）：设 1 = 续 1 轮（总 2 轮），设 3 = 续 3 轮（总 4 轮）。
     *
     * 上游这里曾经把「续写次数」与「总轮数」当成同一个口径（设 3 只续 2 轮、设 1 直接
     * 关掉功能），所以算术单独抽成纯函数并钉住。`0` / 负数走夹紧，等价于续 1 轮；
     * 想关闭请用 [plan] 的 enabled=false，不要用数字表达关闭。
     */
    fun totalRoundsOf(continuations: Long): Int =
        continuations.coerceIn(1L, 1_000L).toInt() + 1

    /**
     * 开关 + 配置值 → 总轮数；关闭时返回 `null`（调用侧连包装都不做）。
     *
     * 纯函数版 `plan()`：读全局配置留给调用方，避免并发用例互踩全局状态。
     */
    fun plan(enabled: Boolean, configuredContinuations: Long): Int? =
        if (!enabled) null else totalRoundsOf(configuredContinuations)

    // ── 流式判据累积 ─────────────────────────────────────────────

    /**
     * 从**下发帧**（已过思考合帧/保活帧剥离的 `data: …\n\n`）里攒出一轮的 [TurnParts]。
     *
     * 读整段而不是做 O(1) 增量：围栏奇偶要全文、相似度闸要整段文本；内存代价是
     * 「本轮正文一份拷贝」，与下游录制流同量级。
     */
    class TurnAccumulator {
        private var currentParts = TurnParts()
        private var sawFinishFrame = false
        private var sawDoneFrame = false
        private var sawErrorFrame = false
        private var mergedUsage: JsonObject? = null

        /**
         * 吃一帧，返回这一帧**是不是**终止类帧（终帧 / `[DONE]` / 错误帧）——
         * 调用侧据此决定压住还是照常下发。解析失败的帧按普通帧放行（fail-open）。
         */
        fun pushFrame(frame: ByteArray): Boolean = pushFrame(String(frame, Charsets.UTF_8))

        /** [pushFrame] 的字符串版（集成层通常已经按 UTF-8 解好帧）。 */
        fun pushFrame(frame: String): Boolean {
            if (frameIsDone(frame)) {
                sawDoneFrame = true
                return true
            }
            val payload = firstJsonPayload(frame) ?: return false
            // usage 旁路抄一份；权威采集点仍在流适配器，不在这里
            (payload["usage"] as? JsonObject)?.let { mergedUsage = mergeChat(mergedUsage, it) }
            if (payload.containsKey("error")) {
                sawErrorFrame = true
                return true
            }
            val choices = payload["choices"] as? JsonArray ?: return false
            var terminal = false
            for (choiceElement in choices) {
                val choice = choiceElement as? JsonObject ?: continue
                connectionStringField(choice, "finish_reason")?.takeIf { it.isNotEmpty() }?.let { reason ->
                    currentParts = currentParts.copy(finish = reason)
                    sawFinishFrame = true
                    terminal = true
                }
                val delta = choice["delta"] as? JsonObject ?: continue
                connectionStringField(delta, "content")?.let { content ->
                    currentParts = currentParts.copy(text = currentParts.text + content)
                }
                for (key in REASONING_KEYS) {
                    connectionStringField(delta, key)?.let { thinking ->
                        currentParts = currentParts.copy(reasoning = currentParts.reasoning + thinking)
                    }
                }
                val calls = delta["tool_calls"] as? JsonArray
                if (calls != null && calls.isNotEmpty()) {
                    currentParts = currentParts.copy(hasToolCalls = true)
                }
            }
            return terminal
        }

        /** 本轮的判据输入（不可变快照）。 */
        fun parts(): TurnParts = currentParts

        /** 本轮是否已经看到 `[DONE]`。 */
        fun sawDone(): Boolean = sawDoneFrame

        /** 本轮是否出现过流内错误帧。 */
        fun sawError(): Boolean = sawErrorFrame

        /** 本轮是否已经看到带非 null `finish_reason` 的终帧（供集成层观察）。 */
        fun sawFinishFrame(): Boolean = sawFinishFrame

        /** 本轮 token 数（没有 usage 帧时全 0：宁可不记也不猜）。 */
        fun tokens(): UsageTokens = mergedUsage?.let { extractUsage(it) } ?: UsageTokens()
    }

    private val REASONING_KEYS = listOf("reasoning_content", "reasoning")

    // ── 截断判据的内部实现 ───────────────────────────────────────

    private fun unclosedCodeFence(text: String): Boolean {
        var count = 0
        var index = text.indexOf("```")
        while (index >= 0) {
            count++
            index = text.indexOf("```", index + 3)
        }
        return count % 2 == 1
    }

    /** 末尾至多 n 个**码点**（中文/emoji 不能按 UTF-16 单元切）。 */
    private fun lastChars(text: String, n: Int): String {
        val codePoints = text.codePoints().toArray()
        val start = maxOf(0, codePoints.size - n)
        val out = StringBuilder()
        var index = start
        while (index < codePoints.size) {
            out.appendCodePoint(codePoints[index])
            index++
        }
        return out.toString()
    }

    /**
     * 末段括号：先计数差（开 > 闭 + 2），再做配对走查。
     *
     * 与上游参考实现**故意不同**：落单的闭合符按噪声跳过，只有「走完仍有未闭合的开括号」
     * 才判截断。窗口左边界切在一对括号中间时，结尾的 `}` 会变成落单闭合符 ——
     * 照抄会把完整答案判成半截、白花一轮配额。
     */
    private fun unbalancedBrackets(tail: String): Boolean {
        var opens = 0
        var closes = 0
        for (c in tail) {
            when (c) {
                '[', '{', '(' -> opens++
                ']', '}', ')' -> closes++
                else -> Unit
            }
        }
        if (opens > closes + 2) return true
        val stack = ArrayDeque<Char>()
        for (c in tail) {
            when (c) {
                '[', '{', '(' -> stack.addLast(c)
                ')', ']', '}' -> if (matchingOpener(c)?.let { stack.lastOrNull() == it } == true) {
                    stack.removeLast()
                }
                else -> Unit
            }
        }
        return stack.isNotEmpty()
    }

    private fun matchingOpener(closer: Char): Char? = when (closer) {
        ')' -> '('
        ']' -> '['
        '}' -> '{'
        else -> null
    }

    private fun danglingTail(tail: String): Boolean {
        val trimmed = tail.trimEnd()
        if (trimmed.endsWith("...")) return true
        val last = trimmed.codePoints().toArray().lastOrNull() ?: return false
        return last <= Char.MAX_VALUE.code && DANGLING_ENDING_CHARS.contains(last.toChar())
    }

    private fun stoppedAfterThinking(text: String, reasoning: String): Boolean {
        val visible = text.trim()
        val thinking = reasoning.trim()
        val visibleChars = visible.codePoints().toArray().size
        if (visibleChars == 0 || visibleChars > FRAGMENT_TEXT_MAX_CHARS) return false
        val thinkingChars = thinking.codePoints().toArray().size
        if (thinkingChars < FRAGMENT_REASONING_MIN_CHARS) return false
        if (thinkingChars < visibleChars * FRAGMENT_REASONING_RATIO) return false
        return !endsWithSentenceMark(visible)
    }

    private fun endsWithSentenceMark(visible: String): Boolean {
        val last = visible.codePoints().toArray().lastOrNull() ?: return false
        return last <= Char.MAX_VALUE.code && SENTENCE_ENDING_CHARS.contains(last.toChar())
    }

    // ── 帧/usage 的内部实现 ──────────────────────────────────────

    private fun frameIsDone(text: String): Boolean = text.lineSequence().any { line ->
        line.startsWith("data:") && line.substring(5).trim() == "[DONE]"
    }

    /** 取一帧里第一个能解析成 JSON 对象的 `data:` 载荷（切帧口径同 `refusal::frame_payloads`）。 */
    private fun firstJsonPayload(text: String): JsonObject? {
        for (block in text.split("\n\n")) {
            for (line in block.lineSequence()) {
                if (!line.startsWith("data:")) continue
                val data = line.substring(5).trim()
                if (data.isEmpty() || data == "[DONE]" || !data.startsWith("{")) continue
                val parsed = runCatching { Json.parseToJsonElement(data) }.getOrNull()
                if (parsed is JsonObject) return parsed
            }
        }
        return null
    }

    /**
     * 同一轮多帧 usage 的合并（上游 `protocol::usage::merge_chat`）：
     * 后到帧显式给出的值覆盖旧值，缺席字段保留旧值；同帧别名取第一个正数。
     */
    private fun mergeChat(current: JsonObject?, update: JsonObject): JsonObject {
        val tokens = current
            ?.let { ChatUsage.fromChat(it).absorb(ChatUsage.fromChat(update)) }
            ?: ChatUsage.fromChat(update)
        val merged = update.toMutableMap()
        tokens.writeChat(merged)
        return JsonObject(merged)
    }

    private val PROMPT_KEYS = listOf("prompt_tokens", "input_tokens", "promptTokens", "inputTokens")
    private val COMPLETION_KEYS =
        listOf("completion_tokens", "output_tokens", "completionTokens", "outputTokens")
    private val TOTAL_KEYS = listOf("total_tokens", "totalTokens")
    private val CACHE_CONTAINERS = listOf("prompt_tokens_details", "input_tokens_details")
    private val CACHE_READ_KEYS = listOf(
        "cached_tokens",
        "cached_input_tokens",
        "cache_read_tokens",
        "cache_read_input_tokens",
        "cacheReadTokens",
        "cacheReadInputTokens",
        "cachedInputTokens",
        "prompt_cache_hit_tokens",
        "prompt_tokens_details.cached_tokens",
    )
    private val CACHE_CREATION_KEYS = listOf(
        "cache_creation_input_tokens",
        "cache_creation_tokens",
        "cache_write_tokens",
        "cached_creation_tokens",
        "cache_write_input_tokens",
        "cacheCreationInputTokens",
        "cacheCreationTokens",
        "cacheWriteTokens",
        "cacheWriteInputTokens",
    )
    private val CREDIT_KEYS = listOf(
        "credit",
        "credits",
        "credit_used",
        "creditUsed",
        "credits_used",
        "creditsUsed",
        "credit_cost",
        "creditCost",
        "credit_consumed",
        "creditConsumed",
        "points_consumed",
        "pointsConsumed",
        "points_used",
        "pointsUsed",
        "cost",
    )

    /** `protocol::usage::TokenUsage` 的纯移植：可空读数 + 同帧正数优先 + 跨帧覆盖。 */
    private class ChatUsage(
        var prompt: Long? = null,
        var completion: Long? = null,
        var total: Long? = null,
        var cacheRead: Long? = null,
        var cacheCreation: Long? = null,
        var cacheCreation1h: Long? = null,
        var reasoning: Long? = null,
        var deferredPrompt: Long? = null,
        var deferredCompletion: Long? = null,
        var deferredCacheRead: Long? = null,
        var deferredCacheWrite: Long? = null,
        var cacheUnknown: Boolean = false,
    ) {
        fun absorb(next: ChatUsage): ChatUsage {
            if (next.prompt != null || next.completion != null || next.total != null) total = next.total
            prompt = next.prompt ?: prompt
            completion = next.completion ?: completion
            cacheRead = next.cacheRead ?: cacheRead
            cacheCreation = next.cacheCreation ?: cacheCreation
            cacheCreation1h = next.cacheCreation1h ?: cacheCreation1h
            reasoning = next.reasoning ?: reasoning
            deferredPrompt = next.deferredPrompt ?: deferredPrompt
            deferredCompletion = next.deferredCompletion ?: deferredCompletion
            deferredCacheRead = next.deferredCacheRead ?: deferredCacheRead
            deferredCacheWrite = next.deferredCacheWrite ?: deferredCacheWrite
            cacheUnknown = cacheUnknown || next.cacheUnknown
            return this
        }

        fun totalTokens(): Long =
            maxOf(total ?: 0L, saturatingAdd(prompt ?: 0L, completion ?: 0L))

        fun writeChat(target: MutableMap<String, JsonElement>) {
            setCount(target, "prompt_tokens", prompt)
            setCount(target, "completion_tokens", completion)
            if (total != null || prompt != null || completion != null) {
                setCount(target, "total_tokens", totalTokens())
            }
            setDetail(target, "prompt_tokens_details", "cached_tokens", cacheRead)
            setCount(target, "cache_creation_input_tokens", cacheCreation)
            setDetail(target, "completion_tokens_details", "reasoning_tokens", reasoning)
            for ((key, count) in listOf(
                "prompt_tokens" to deferredPrompt,
                "completion_tokens" to deferredCompletion,
                "cached_tokens" to deferredCacheRead,
                "cache_write_tokens" to deferredCacheWrite,
            )) {
                setDetail(target, "magpie_deferred", key, count)
            }
            if (cacheUnknown && target["magpie_cache_unknown"] != JsonPrimitive(true)) {
                target["magpie_cache_unknown"] = JsonPrimitive(true)
            }
        }

        companion object {
            fun fromChat(objectMap: JsonObject): ChatUsage = ChatUsage(
                prompt = firstCount(objectMap, PROMPT_KEYS),
                completion = firstCount(objectMap, COMPLETION_KEYS),
                total = firstCount(objectMap, TOTAL_KEYS),
                cacheRead = cacheCount(objectMap, CACHE_READ_KEYS),
                cacheCreation = preferredCount(
                    listOf(cacheCount(objectMap, CACHE_CREATION_KEYS), creationBreakdown(objectMap)),
                ),
                cacheCreation1h = creation1hCount(objectMap),
                reasoning = preferredCount(
                    listOf(
                        tokenCount(jsonPointer(objectMap, "/completion_tokens_details/reasoning_tokens")),
                        tokenCount(jsonPointer(objectMap, "/output_tokens_details/reasoning_tokens")),
                        tokenCount(objectMap["reasoning_tokens"]),
                        tokenCount(objectMap["reasoningTokens"]),
                        tokenCount(objectMap["thoughtsTokenCount"]),
                    ),
                ),
                deferredPrompt = tokenCount(jsonPointer(objectMap, "/magpie_deferred/prompt_tokens")),
                deferredCompletion = tokenCount(jsonPointer(objectMap, "/magpie_deferred/completion_tokens")),
                deferredCacheRead = tokenCount(jsonPointer(objectMap, "/magpie_deferred/cached_tokens")),
                deferredCacheWrite = tokenCount(jsonPointer(objectMap, "/magpie_deferred/cache_write_tokens")),
                cacheUnknown = (objectMap["magpie_cache_unknown"] as? JsonPrimitive)
                    ?.let { !it.isString && it.content == "true" } == true,
            )

            private fun setCount(target: MutableMap<String, JsonElement>, key: String, count: Long?) {
                if (count == null) return
                if (target[key] != JsonPrimitive(count)) target[key] = JsonPrimitive(count)
            }

            private fun setDetail(
                target: MutableMap<String, JsonElement>,
                container: String,
                key: String,
                count: Long?,
            ) {
                if (count == null) return
                val current = (target[container] as? JsonObject) ?: JsonObject(emptyMap())
                if (current[key] == JsonPrimitive(count)) return
                val next = current.toMutableMap()
                next[key] = JsonPrimitive(count)
                target[container] = JsonObject(next)
            }
        }
    }

    /** 别名表取第一个正数；没有任何读数返回 null；显式 0 返回 0。 */
    private fun preferredCount(values: List<Long?>): Long? {
        var zero: Long? = null
        for (value in values) {
            if (value == null) continue
            if (value > 0L) return value
            zero = 0L
        }
        return zero
    }

    private fun firstCount(objectMap: JsonObject, keys: List<String>): Long? =
        preferredCount(keys.map { tokenCount(objectMap[it]) })

    private fun cacheCount(objectMap: JsonObject, keys: List<String>): Long? =
        preferredCount(
            CACHE_CONTAINERS.map { container ->
                (objectMap[container] as? JsonObject)?.let { firstCount(it, keys) }
            } + firstCount(objectMap, keys),
        )

    private fun creationBreakdown(objectMap: JsonObject): Long? {
        val details = objectMap["cache_creation"] as? JsonObject ?: return null
        val short = tokenCount(details["ephemeral_5m_input_tokens"])
        val long = tokenCount(details["ephemeral_1h_input_tokens"])
        if (short == null && long == null) return null
        return saturatingAdd(short ?: 0L, long ?: 0L)
    }

    private fun creation1hCount(objectMap: JsonObject): Long? {
        val direct = tokenCount(objectMap["cache_creation_1h_tokens"])
            ?: tokenCount(objectMap["cacheCreation1hTokens"])
        val detail = (objectMap["cache_creation"] as? JsonObject)
            ?.let { tokenCount(it["ephemeral_1h_input_tokens"]) }
        return preferredCount(listOf(detail, direct))
    }

    private fun tokenCount(element: JsonElement?): Long? {
        val primitive = element as? JsonPrimitive ?: return null
        if (element is JsonNull) return null
        val text = primitive.content.trim()
        return text.toLongOrNull()?.takeIf { it >= 0L }
            ?: text.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }?.toLong()
    }

    private fun firstAmount(objectMap: JsonObject): Double? {
        var zero: Double? = null
        for (key in CREDIT_KEYS) {
            val amount = amountField(objectMap[key]) ?: continue
            if (amount > 0.0) return amount
            zero = 0.0
        }
        return zero
    }

    private fun amountField(element: JsonElement?): Double? {
        val primitive = element as? JsonPrimitive ?: return null
        if (element is JsonNull) return null
        val raw = if (primitive.isString) primitive.content.trim() else primitive.content
        val number = raw.toDoubleOrNull() ?: return null
        return number.takeIf { it.isFinite() && it >= 0.0 }
    }

    /** 只支持本模块用到的 `/user`、`/completion_tokens_details/...` 形态的 JSON Pointer。 */
    private fun jsonPointer(root: JsonElement, pointer: String): JsonElement? {
        if (pointer.isEmpty()) return root
        if (!pointer.startsWith("/")) return null
        var current: JsonElement = root
        for (rawToken in pointer.substring(1).split("/")) {
            val token = rawToken.replace("~1", "/").replace("~0", "~")
            current = when (current) {
                is JsonObject -> current[token] ?: return null
                is JsonArray -> token.toIntOrNull()?.let { current.getOrNull(it) } ?: return null
                else -> return null
            }
        }
        return current
    }

    private fun saturatingAdd(left: Long, right: Long): Long = try {
        Math.addExact(left, right)
    } catch (_: ArithmeticException) {
        if (right > 0L) Long.MAX_VALUE else Long.MIN_VALUE
    }
}

/** 取对象里的字符串字段；非对象、缺失、非字符串（含 JSON null）都返回 null。 */
private fun connectionStringField(element: JsonElement?, key: String): String? {
    val objectMap = element as? JsonObject ?: return null
    val primitive = objectMap[key] as? JsonPrimitive ?: return null
    return if (primitive.isString) primitive.content else null
}

/**
 * 上游会话/轮次标识（纯键计算 + 纯状态变换）。
 *
 * 移植自上游 v3.7.6 `core/upstream/conversation_ids.rs`。桌面端把标识存进全局
 * `task_state`（落盘）并在这里读写；本移植把「落盘」这一层留在边界之外，只提供：
 *
 * - [resolve]：给定当前状态，算出 `X-Conversation-ID` / `X-Conversation-Request-ID` /
 *   `X-Root-Request-ID`，并返回**更新后的状态**。调用方负责持久化；持久化失败时应
 *   返回上游同款 503（「无法保存上游会话标识，未发送请求」）。
 * - [ConversationIds.apply]：把三个头写进出站头列表（同名先删后加）。
 * - [touch]：TTL 过期清理 + 容量上限 + 显式 id 覆盖的纯状态变换。
 *
 * 可注入项（上游读全局的地方）：`nowMs`、`newConversationId` / `newMessageId`、
 * 以及 `routingKey`（上游 `RouteState::conversation_key` 的结果，`"id:…"` 前缀表示
 * 显式会话 id）。不传 routingKey 时按内容哈希/首条用户消息回退。
 */
object UpstreamConversationIds {

    /** 落盘状态键（上游 `STATE_KEY`，供状态适配层使用）。 */
    const val STATE_KEY: String = "upstreamConversationIds"

    /** 会话标识 TTL：7 天。 */
    const val CONVERSATION_TTL_MS: Long = 7L * 24 * 60 * 60 * 1000

    /** 轮次标识 TTL：24 小时。 */
    const val TURN_TTL_MS: Long = 24L * 60 * 60 * 1000

    /** 会话表容量上限（超出时丢最旧的）。 */
    const val MAX_CONVERSATIONS: Int = 512

    /** 轮次表容量上限。 */
    const val MAX_TURNS: Int = 2048

    /** 一个客户端会话的三个上游标识；[apply] 会覆盖同名头。 */
    data class ConversationIds(
        val conversation: String,
        val turn: String,
        val root: String,
    ) {
        /**
         * 写进出站头：先按大小写不敏感删掉同名头，再依次追加三个头（顺序与上游一致）。
         */
        fun apply(headers: MutableList<Pair<String, String>>) {
            for ((name, value) in listOf(
                "X-Conversation-ID" to conversation,
                "X-Conversation-Request-ID" to turn,
                "X-Root-Request-ID" to root,
            )) {
                headers.removeAll { it.first.equals(name, ignoreCase = true) }
                headers.add(name to value)
            }
        }

        /** 不可变版 [apply]（返回新列表，输入不动）。 */
        fun applied(headers: List<Pair<String, String>>): List<Pair<String, String>> =
            headers.toMutableList().also { apply(it) }
    }

    /**
     * [resolve] 的结果。
     *
     * - [ids] 非 null = 成功；[state] 是**必须落盘**的新状态；
     * - [ids] 为 null 时 [error] 是上游同款错误文案（「上游轮次/会话标识保存失败」），
     *   对应桌面端的 `GatewayError`；纯逻辑只在状态行缺 id 时触发，正常新状态不会失败。
     */
    data class Resolution(
        val ids: ConversationIds?,
        val state: JsonObject,
        val error: String?,
    )

    /**
     * 解析一次请求的上游会话标识。
     *
     * `scope` = SHA-256(凭证头 + /user)；会话键 = SHA-256(scope + 显式 id / 路由 id /
     * 首条 user 消息 / 新 message id)；轮次键 = SHA-256(会话键 + 到首条 user 为止的
     * 消息序列，或整份请求体)。哈希输入用 [canonicalJson]（键排序、紧凑）模拟
     * `serde_json::Value::to_string`。
     */
    fun resolve(
        state: JsonElement?,
        headers: Map<String, String>,
        body: JsonObject,
        routingKey: String,
        nowMs: Long,
        newConversationId: () -> String,
        newMessageId: () -> String,
    ): Resolution {
        val scope = scopeHash(headers, body)
        val explicit = headerText(headers, "x-conversation-id")

        val conversationMaterial = when {
            explicit != null -> explicit
            routingKey.startsWith("id:") -> routingKey
            else -> {
                val firstUser = (body["messages"] as? JsonArray)?.firstOrNull {
                    connectionStringField(it, "role") == "user"
                }
                if (firstUser != null) canonicalJson(firstUser) else newMessageId()
            }
        }
        val conversationKey = sha256Hex(scope + conversationMaterial)

        val turnDigest = MessageDigest.getInstance("SHA-256")
        turnDigest.update(conversationKey.toByteArray(Charsets.UTF_8))
        val messages = body["messages"] as? JsonArray
        if (messages != null) {
            val end = messages.indices.lastOrNull { connectionStringField(messages[it], "role") == "user" }
            if (end != null) {
                for (index in 0..end) {
                    turnDigest.update(canonicalJson(messages[index]).toByteArray(Charsets.UTF_8))
                    turnDigest.update(byteArrayOf(0))
                }
            } else {
                turnDigest.update(canonicalJson(body).toByteArray(Charsets.UTF_8))
            }
        } else {
            turnDigest.update(canonicalJson(body).toByteArray(Charsets.UTF_8))
        }
        val turnKey = hex(turnDigest.digest())

        val explicitRoot = headerText(headers, "x-root-request-id")
        val explicitTurn = headerText(headers, "x-conversation-request-id") ?: explicitRoot

        var nextState = normalizeState(state)
        nextState = touch(
            nextState, "conversations", conversationKey, explicit, nowMs,
            CONVERSATION_TTL_MS, MAX_CONVERSATIONS, newConversationId,
        )
        nextState = touch(
            nextState, "turns", turnKey, explicitTurn, nowMs,
            TURN_TTL_MS, MAX_TURNS, newMessageId,
        )

        val turn = explicitTurn ?: storedId(nextState, "turns", turnKey)
        if (turn == null) {
            return Resolution(ids = null, state = nextState, error = "上游轮次标识保存失败")
        }
        val conversation = explicit ?: storedId(nextState, "conversations", conversationKey)
        if (conversation == null) {
            return Resolution(ids = null, state = nextState, error = "上游会话标识保存失败")
        }
        return Resolution(
            ids = ConversationIds(
                conversation = conversation,
                turn = turn,
                root = explicitRoot ?: turn,
            ),
            state = nextState,
            error = null,
        )
    }

    /**
     * 单表 TTL 清理 + 命中更新 + 容量上限；纯函数，返回新状态。
     *
     * - 保留 `at <= now && now - at < ttl` 的行（缺失/非整数 `at` 一律丢弃）；
     * - 命中 `key`：更新 `at`，有显式 id 时覆盖 `id`；
     * - 未命中：超容量先丢最旧，再追加 `{key, id: 显式或生成, at}`。
     */
    fun touch(
        state: JsonObject,
        field: String,
        key: String,
        explicit: String?,
        nowMs: Long,
        ttlMs: Long,
        cap: Int,
        generate: () -> String,
    ): JsonObject {
        val next = state.toMutableMap()
        val rows = (next[field] as? JsonArray)?.toMutableList() ?: mutableListOf()
        rows.removeAll { row ->
            val at = ((row as? JsonObject)?.get("at") as? JsonPrimitive)
                ?.takeIf { !it.isString }?.content?.toLongOrNull()
            at == null || at > nowMs || saturatingSub(nowMs, at) >= ttlMs
        }
        val index = rows.indexOfFirst { row ->
            row is JsonObject && connectionStringField(row, "key") == key
        }
        if (index >= 0) {
            val row = (rows[index] as JsonObject).toMutableMap()
            row["at"] = JsonPrimitive(nowMs)
            if (explicit != null) row["id"] = JsonPrimitive(explicit)
            rows[index] = JsonObject(row)
        } else {
            while (rows.size >= cap) rows.removeAt(0)
            rows.add(
                buildJsonObject {
                    put("key", key)
                    put("id", explicit ?: generate())
                    put("at", nowMs)
                },
            )
        }
        next[field] = JsonArray(rows)
        return JsonObject(next)
    }

    /**
     * `serde_json::Value::to_string` 的等价物：紧凑 JSON，对象键按字节序排序。
     *
     * 键排序是 `serde_json` 默认（未开 `preserve_order`）的行为；哈希输入必须与
     * 桌面端同形，否则同一段会话在两端会得到两个不同的键。非 ASCII 字符原样输出，
     * 控制字符按 `\u00xx` 转义（与 serde_json 一致）。
     */
    fun canonicalJson(element: JsonElement): String = buildString { appendCanonical(element, this) }

    private fun normalizeState(state: JsonElement?): JsonObject {
        val objectState = state as? JsonObject
        if (objectState == null) {
            return buildJsonObject {
                putJsonArray("conversations") {}
                putJsonArray("turns") {}
            }
        }
        return objectState
    }

    private fun storedId(state: JsonObject, list: String, key: String): String? =
        (state[list] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.firstOrNull { connectionStringField(it, "key") == key }
            ?.let { connectionStringField(it, "id") }

    private fun scopeHash(headers: Map<String, String>, body: JsonObject): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (name in listOf("authorization", "x-api-key", "x-client-id", "user-agent")) {
            digest.update(name.toByteArray(Charsets.UTF_8))
            rawHeader(headers, name)?.let { digest.update(it.toByteArray(Charsets.UTF_8)) }
            digest.update(byteArrayOf(0))
        }
        for (pointer in listOf("/user")) {
            digest.update(pointer.toByteArray(Charsets.UTF_8))
            jsonPointer(body, pointer)?.let {
                digest.update(canonicalJson(it).toByteArray(Charsets.UTF_8))
            }
            digest.update(byteArrayOf(0))
        }
        return hex(digest.digest())
    }

    /**
     * 头部文本值校验（上游 `text`）：trim 后非空、≤256 字节、全 ASCII 可打印。
     *
     * 不合格时按「没有显式标识」处理，回落到内容哈希。
     */
    fun headerText(headers: Map<String, String>, name: String): String? {
        val raw = rawHeader(headers, name) ?: return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > 256) return null
        if (trimmed.any { it.code < 0x21 || it.code > 0x7E }) return null
        return trimmed
    }

    private fun rawHeader(headers: Map<String, String>, name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    private fun jsonPointer(root: JsonElement, pointer: String): JsonElement? {
        if (pointer.isEmpty()) return root
        if (!pointer.startsWith("/")) return null
        var current: JsonElement = root
        for (rawToken in pointer.substring(1).split("/")) {
            val token = rawToken.replace("~1", "/").replace("~0", "~")
            current = when (current) {
                is JsonObject -> current[token] ?: return null
                is JsonArray -> token.toIntOrNull()?.let { current.getOrNull(it) } ?: return null
                else -> return null
            }
        }
        return current
    }

    private fun appendCanonical(element: JsonElement, out: StringBuilder) {
        when (element) {
            is JsonObject -> {
                out.append('{')
                element.keys.sorted().forEachIndexed { index, key ->
                    if (index > 0) out.append(',')
                    appendJsonString(key, out)
                    out.append(':')
                    appendCanonical(element.getValue(key), out)
                }
                out.append('}')
            }
            is JsonArray -> {
                out.append('[')
                element.forEachIndexed { index, item ->
                    if (index > 0) out.append(',')
                    appendCanonical(item, out)
                }
                out.append(']')
            }
            is JsonPrimitive -> if (element.isString) {
                appendJsonString(element.content, out)
            } else {
                out.append(if (element is JsonNull) "null" else element.content)
            }
            else -> out.append("null")
        }
    }

    private fun appendJsonString(text: String, out: StringBuilder) {
        out.append('"')
        for (c in text) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (c < ' ') out.append("\\u%04x".format(c.code)) else out.append(c)
            }
        }
        out.append('"')
    }

    private const val HEX = "0123456789abcdef"

    private fun hex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            out.append(HEX[value ushr 4]).append(HEX[value and 0x0F])
        }
        return out.toString()
    }

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(text.toByteArray(Charsets.UTF_8))
        return hex(digest.digest())
    }

    private fun saturatingSub(left: Long, right: Long): Long = try {
        Math.subtractExact(left, right)
    } catch (_: ArithmeticException) {
        if (right > 0L) Long.MIN_VALUE else Long.MAX_VALUE
    }
}
