package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * SSE reasoning 帧合并（移植自上游 v3.7.8
 * `server/core/upstream/sse.rs`，1141 行；对照 Node 版
 * `workbuddy-upstream-client.mjs` 的 `createReasoningCoalescingStream`）。
 *
 * ── 为什么需要它 ────────────────────────────────────────────
 * 上游把思考（`reasoning_content`）拆成 1-2 个词一帧的小分片，部分客户端按 SSE
 * 帧渲染思考块，会把一句思考碎成几十个小块。透传时把相邻 reasoning 帧攒到
 * ≥ [SseFrameCoalescer.REASONING_COALESCE_CHARS]，或由外层转发流在等待超过
 * [SseFrameCoalescer.REASONING_COALESCE_MAX_WAIT_MS] 后定时冲刷（或遇到非
 * reasoning 事件 / 流结束）再下发，**只影响分帧粒度，不改变任何内容**。
 *
 * ── 契约（逐条对照 Rust 状态机）───────────────────────────────
 *  - 按 `\n` 切行，**跨 chunk 的半行留在 tail 里**（网络分片不会按行对齐，没有
 *    tail 缓冲就会把一帧 JSON 截成两半，两边各自解析失败）
 *  - 空行跳过；非 `data:` 行**原样 + `\n\n`** 透传（上游也是这样补的，虽然会改变
 *    原始帧边界，但这是既有行为，保持一致）
 *  - `data: [DONE]` → 先冲刷累积的 reasoning 帧，再原样发 `data: [DONE]\n\n`
 *  - `data:` 里不是合法 JSON → 原样透传（不吞掉上游的异常帧）
 *  - 合法 JSON：记录帧元数据（`id` / `model` / `created`，取**最近一帧**的有效值）
 *  - 纯 reasoning 增量（有 `reasoning_content` 且没有 `content` / `tool_calls` /
 *    `function_call`）→ 只累积，攒够阈值才发一帧
 *  - 其余事件 → 先把累积的 reasoning 冲刷成一帧，再原样透传该事件
 *  - 流结束时（[ReasoningCoalescer.finish]）冲刷剩余的 reasoning
 *
 * ── v3.7.8 的唯一行为增量：`done_seen` ─────────────────────────
 * `[DONE]` 之后上游若继续发纯 SSE 心跳注释行（`": keepalive"`），v3.7.7 及以前会
 * 照旧透传，客户端读到一个「已经结束却还在涨」的流；v3.7.8 记录 `done_seen` 并
 * 丢弃其后的注释行（见 [ReasoningCoalescer.doneSeen]）。只丢**注释行**，`[DONE]`
 * 之后的非注释行（例如上游多补的一帧 `data:`）仍然照常下发。
 *
 * ── 丢弃「整片只有换行」的 content 分片 ──────────────────────
 * WorkBuddy（copilot.tencent.com）与 AutoClaw 两条上游会在相邻两个正文分片之间
 * 插一帧 `delta.content` 只含换行的分片 —— 那是它们的保活节拍（同一个流里
 * `: heartbeat` 注释行也在发），不是模型写的正文。判定见
 * [SseFrameRules.isNewlineKeepalive]，开关见 [FramePolicy.stripNewlineChunks]。
 * **默认关闭**：关着时帧的字节与接入前逐字一致。
 *
 * ── usage 旁路提取 ─────────────────────────────────────────
 * 本状态机是 SSE 逐行解析的**唯一入口**，所以 usage 提取挂在这里：只读一眼 JSON
 * 的 `usage` 成员并交给 [UsageObserver]，完全不参与帧的构造 —— 帧内容与不接钩子时
 * 逐字节一致。
 *
 * ── model 名回写 / 非法 `finish_reason` 归一 ───────────────────
 * 小浣熊上游会把响应 chunk 的 `model` 换成它自己的内部名，而客户端认的是自己请求时
 * 给的名字；同时 `finish_reason: ""` 在 OpenAI 协议里是非法值（nullable enum），严格
 * 校验的客户端会整轮报错中断。两项改写都在 [ReasoningCoalescer] 的唯一出口上做，
 * **默认关闭**：[FramePolicy.rewrite] 为 null 且没有空 `finish_reason` 时逐字节透传。
 */
object SseFrameCoalescer {

    /** 思考（`reasoning_content`）帧合并的字符阈值：兼顾防客户端碎块渲染与流式顺滑度。 */
    const val REASONING_COALESCE_CHARS: Int = 20

    /** 思考帧合并的最大等待时间（毫秒）：未攒满字符阈值时到期即冲刷，避免顿挫。 */
    const val REASONING_COALESCE_MAX_WAIT_MS: Long = 180L

    /**
     * 单行字节上限：与上游 `server/core/protocol.rs` 的 `MAX_LINE_BYTES` 一致
     * （8 MiB）。跨 chunk 滞留的半行超过它就把这条流判定为失败，见
     * [ReasoningCoalescer.overflowed]。
     */
    const val LINE_BYTE_LIMIT: Int = 8 * 1024 * 1024

    /** 一帧 SSE：`data: <JSON>\n\n`（Node 版 `sseFrame`）。 */
    fun sseFrame(value: JsonElement): String = "data: ${compactJson(value)}\n\n"

    /** 非 `data:` 行的透传形态：原样 + `\n\n`（Node 版 `line + '\n\n'`）。 */
    fun plainFrame(line: String): String = "$line\n\n"

    /**
     * 紧凑 JSON 编码（无空格），与 Rust `serde_json::to_string` / Node
     * `JSON.stringify` 同形。
     *
     * **不能复用 [GatewayJson]**：它带 `explicitNulls = false`，编码时会把
     * `"finish_reason": null` 整键删掉 —— 那是本模块要产出的合法形态
     * （OpenAI 的 nullable enum），删掉等于又造出一种非法帧。
     */
    internal fun compactJson(value: JsonElement): String = COMPACT_JSON.encodeToString(JsonElement.serializer(), value)

    private val COMPACT_JSON: Json = Json {
        // 显式声明：序列化必须保留 null 成员（见上面的说明），这是与 GatewayJson 的分水岭
        explicitNulls = true
        encodeDefaults = true
    }
}

/**
 * 帧形状判据（上游 `sse.rs` 的四个纯函数）。
 *
 * 这些判据是「按帧整体吞掉」两条路径（保活丢弃、reasoning 累积）的**唯一**依据，
 * 所以单独成对象、逐条可测：2026-10 那次事故（OfficeAce 的收尾帧带一个空
 * `reasoning_content`，被 reasoning 累积分支整帧吞掉，客户端永远等不到 stop
 * reason）的成因就是同一份判据散成两处、只有一处补齐了守卫。
 */
object SseFrameRules {

    /** 真值判定（Node 里 `if (chunkObj.id)` 那一串都是真值判定）。 */
    fun isTruthy(value: JsonElement?): Boolean = when (value) {
        null, is JsonNull -> false
        is JsonArray, is JsonObject -> true
        is JsonPrimitive -> when {
            value.isString -> value.content.isNotEmpty()
            else -> value.booleanOrNull ?: (value.content.toDoubleOrNull()?.let { it != 0.0 } ?: false)
        }
        else -> false
    }

    /**
     * `delta.function_call` 是否携带有效调用信息。
     *
     * WorkBuddy 等上游在无工具调用的流式帧里会下发空对象
     * `{"arguments":"","name":""}` 而非 `null`，下游严格客户端会把非空对象误判为
     * 工具调用；而 [isTruthy] 对任意 `JsonObject` 恒为真，也会导致 reasoning 攒批
     * 和保活换行丢弃全部失效。所以对象形态要逐个成员看真值。
     */
    fun hasFunctionCall(value: JsonElement?): Boolean = when (value) {
        null, is JsonNull -> false
        is JsonObject -> value.values.any { isTruthy(it) }
        else -> isTruthy(value)
    }

    /**
     * `delta` 中应省略的空噪音字段（避免污染严格遵循 OpenAI 流式语义的客户端）。
     *
     * 只认四个键：`function_call`（无有效调用）、`tool_calls`（null / 空数组）、
     * `refusal`（null / 空串）、`extra_fields`（null）。其余键一律保留。
     */
    fun isEmptyDeltaNoise(key: String, value: JsonElement?): Boolean = when (key) {
        "function_call" -> !hasFunctionCall(value)
        "tool_calls" -> value == null || value is JsonNull || (value is JsonArray && value.isEmpty())
        "refusal" -> value == null || value is JsonNull || (value is JsonPrimitive && value.isString && value.content.isEmpty())
        "extra_fields" -> value == null || value is JsonNull
        else -> false
    }

    /**
     * 这一帧是否**带着客户端只能从它拿到的信息**：顶层 `error`（键在即算）、顶层
     * `usage` 有内容（非 null）、或 `choices[0].finish_reason` 为真值。
     *
     * 用途是「按帧整体吞掉」的两条路径（保活丢弃、reasoning 累积）都必须先问它：
     * 一帧可以既有噪声载荷、又是唯一的收尾/统计/错误载体，按载荷形状丢帧就会把它们
     * 一起丢掉，而这三样客户端**只能**从这一帧拿到（`finish_reason` 缺了，以它作为
     * 「这一轮结束了」契约的客户端会判流不完整；`error` 缺了，故障被静默）。
     */
    fun carriesTerminalSignal(chunk: JsonElement?): Boolean {
        val obj = chunk as? JsonObject ?: return false
        if (obj.containsKey("error")) return true
        val usage = obj["usage"]
        if (usage != null && usage !is JsonNull) return true
        val choice = (obj["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return false
        return isTruthy(choice["finish_reason"])
    }

    /**
     * 这一帧是不是「整片只有换行」的保活分片（判据全部是**宁可不丢**的方向）。
     *
     * 命中要同时满足下面每一条：
     *  - `choices[0].delta.content` 是非空、且**只由换行符组成**的字符串；
     *  - 同一个 delta 里没有别的有效载荷：`reasoning_content` 为空/缺失、
     *    `tool_calls` 空数组、`function_call` 假值 —— 一帧里只要还有别的真东西，
     *    它就不只是节拍，不能丢；
     *  - 顶层没有收尾/统计/错误载体（统一走 [carriesTerminalSignal]，不在这里再抄
     *    一份判据）。
     *
     * `delta.role` 存在**不影响**判定：AutoClaw 的每一帧都带 `role:"assistant"`，
     * 把它算进「有别的东西」就等于一条都丢不掉。
     */
    fun isNewlineKeepalive(chunk: JsonElement?): Boolean {
        if (carriesTerminalSignal(chunk)) return false
        val obj = chunk as? JsonObject ?: return false
        val choice = (obj["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return false
        val delta = choice["delta"] as? JsonObject ?: return false
        val content = (delta["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return false
        val newlineOnly = content.isNotEmpty() && content.all { it == '\n' || it == '\r' }
        if (!newlineOnly) return false
        val carriesReasoning = (delta["reasoning_content"] as? JsonPrimitive)
            ?.takeIf { it.isString }?.content?.isNotEmpty() == true
        val carriesToolCalls = (delta["tool_calls"] as? JsonArray)?.isNotEmpty() == true
        val carriesFunctionCall = delta.containsKey("function_call") && hasFunctionCall(delta["function_call"])
        return !(carriesReasoning || carriesToolCalls || carriesFunctionCall)
    }
}

/** model 名回写的参数（只有声明了 `sse_model_rewrite()` 的适配器才有）。 */
data class ModelRewrite(
    /** 客户端请求的模型名（回写值）。 */
    val requested: String,
)

/**
 * 下发帧的两项改写开关：都由**适配器**回答，通用层（本状态机）只执行，不在那里
 * 出现 provider 分支。
 *
 * 把两项打包成一个结构而不是各加一个位置参数：它们在链路上**永远同源**（都来自
 * 同一次适配器查询 + 同一个请求的模型名），拆成两个参数会让调用点上根本读不出那个
 * `true` 是哪一项。
 */
data class FramePolicy(
    /** model 名回写（null = 原样透传上游的 `model`）。 */
    val rewrite: ModelRewrite? = null,
    /** 丢弃「整片只有换行」的 content 分片（见 [SseFrameRules.isNewlineKeepalive]）。 */
    val stripNewlineChunks: Boolean = false,
    /**
     * 本次请求声明的原生（服务端执行）工具名。
     *
     * 上游用它装配 `native_tools::Repair`（响应侧 DSML 通道修复）。本移植**未接线**
     * 该修复器：它是一条独立的 273 行状态机，与帧合并只有「同在一个出口上」这一层
     * 耦合。字段保留是为了与上游的 [FramePolicy] 同形，取值目前是惰性的（见
     * [ReasoningCoalescer.withPolicy] 的 `repair` 参数）。
     */
    val nativeTools: List<String> = emptyList(),
) {
    companion object {
        /**
         * 只带 model 回写、其余按默认（自定义家的转发路径用它：那家的保活形态没有
         * 实测过，不去动它的字节）。
         */
        fun withRewrite(rewrite: ModelRewrite?): FramePolicy = FramePolicy(rewrite = rewrite)

        /**
         * 由**能力位 × 全局开关**装配（转发链上唯一的生产入口）。
         *
         * 两者的**顺序**是有意的：能力位在前、开关在后 ⇒ 这个开关只能**收窄**
         * （关掉它，一家本来就声明了能力位的提供商退回逐字节透传），不能**扩张**
         * （开了它，也不会替一家没实测过的上游凭空开始丢帧）。反过来的话，
         * 「改一个部署参数」就能动到任意一家的下发字节 —— 那正是本仓拒绝的形态：
         * 丢帧的依据只覆盖实测过的 WorkBuddy / AutoClaw 两家。
         *
         * 默认关：开着才会吃掉模型真·单独成片的那个换行 —— 少一个换行的外观损失
         * 换掉整屏断句，值不值由用户判。
         */
        fun assembled(rewrite: ModelRewrite?, declared: Boolean, switchOn: Boolean): FramePolicy =
            FramePolicy(rewrite = rewrite, stripNewlineChunks = declared && switchOn)
    }
}

/** usage 旁路槽：拿到上游 chunk 里的 `usage` 成员（可以是 null，照上游口径上报）。 */
fun interface UsageObserver {
    fun onUsage(usage: JsonElement)
}

/**
 * 原生工具响应的通道修复器（上游 `native_tools::Repair`）。
 *
 * 本移植留出的接线口：装上之后，非 reasoning 事件会先经 [transform] 拆成若干帧，
 * 流结束 / `[DONE]` / 解析失败时调用 [flush] 补一帧。**当前由调用方自行提供实现**
 * —— 上游那条 273 行的 DSML 状态机没有跟着这次移植进来（见报告「未接线项」）。
 */
interface NativeToolRepair {
    fun enabled(): Boolean
    fun transform(chunk: JsonElement): List<JsonElement>
    fun flush(meta: JsonObject): JsonElement?
}

/**
 * reasoning 合并状态机（上游 `sse.rs` 的 `ReasoningCoalescer`）。
 *
 * 用法：`ReasoningCoalescer().withPolicy(FramePolicy(...))`，然后按上游字节流
 * 逐段 [push]，把返回的帧按序写给客户端；流结束时调 [finish]。
 *
 * 线程模型：非线程安全（与上游一致，一个响应流一个实例）。
 */
class ReasoningCoalescer(
    /**
     * 时钟（毫秒）：只用于合成帧的 `id` / `created` 兜底值。可注入，测试因此确定。
     */
    private val nowMs: () -> Long = System::currentTimeMillis,
    /** usage 旁路槽；null = 不统计（帧字节与装着时完全一致）。 */
    private val usageObserver: UsageObserver? = null,
) {

    private val acc = StringBuilder()

    /**
     * 每次 [acc] 从空变为非空时递增，供外层转发流识别「是否是同一批待冲刷的思考」。
     *
     * 同一批里继续追加字符**不**递增 —— 外层据此不重置定时冲刷的倒计时。
     */
    private var reasoningBatchId: Long = 0L

    /** 帧元数据（对应 Node 的 `meta = { id, model, created }`）。 */
    private var metaId: JsonElement? = null
    private var metaModel: JsonElement? = null
    private var metaCreated: JsonElement? = null

    /**
     * 跨 chunk 的半行缓冲（网络分片不会按行对齐）。
     *
     * 缓冲的是**字节**而不是 String：思考内容里中文字符占大头，而 TCP 分片完全可能
     * 把一个 3 字节的汉字切成两半。Node 版是 `tail += chunk.toString('utf8')`，分片
     * 落在字符中间时那一半会被解码成 U+FFFD —— 属于上游分片碰巧导致的内容损坏。
     * 这里按字节缓冲、只在完整行上解码，行为上更正确；对「正常分片」的输出与 Node
     * 完全一致。
     */
    private var tail: ByteArray = EMPTY_BYTES

    /**
     * 单行字节上限（默认 [SseFrameCoalescer.LINE_BYTE_LIMIT]）。
     *
     * 上游是编译期常量；这里做成实例级是为了让边界测试用小上限验证「恰好等于上限
     * 仍可用 / 超一字节即失败」，而不必真的分配 8 MiB。
     */
    private var lineByteLimit: Int = SseFrameCoalescer.LINE_BYTE_LIMIT

    /** 滞留的半行已超过单行上限（见 [overflowed]）。 */
    private var overflowedFlag: Boolean = false

    /** model 名回写参数（null = 原样透传上游的 `model` 字段）。 */
    private var rewrite: ModelRewrite? = null

    /** 丢弃保活换行分片（见 [SseFrameRules.isNewlineKeepalive]）。 */
    private var stripNewlineChunks: Boolean = false

    /** 是否已收到并下发过 `data: [DONE]` 终结帧（v3.7.8 新增）。 */
    private var doneSeenFlag: Boolean = false

    /** 原生工具名声明（惰性；见 [FramePolicy.nativeTools]）。 */
    private var nativeToolNames: List<String> = emptyList()

    /** 原生工具响应修复器（默认未接线，见 [NativeToolRepair]）。 */
    private var repair: NativeToolRepair? = null

    /** 本次请求声明的原生工具名（惰性字段的只读投影，供诊断/接线检查）。 */
    val declaredNativeTools: List<String> get() = nativeToolNames

    /**
     * 装上帧改写策略（model 名回写 + 保活换行的丢弃；见 [FramePolicy]）。
     *
     * 未被调用时行为与接入前**逐字节一致**。返回 `this` 以便链式构造（对齐上游
     * `new().with_policy(policy)` 的写法）。
     *
     * @param repair 可选的响应侧修复器；不传时 [FramePolicy.nativeTools] 不生效。
     */
    fun withPolicy(policy: FramePolicy, repair: NativeToolRepair? = null): ReasoningCoalescer {
        this.rewrite = policy.rewrite
        this.stripNewlineChunks = policy.stripNewlineChunks
        this.nativeToolNames = policy.nativeTools
        this.repair = repair
        return this
    }

    /**
     * 吃一段上游字节，吐出要下发给客户端的帧（0..n 个）。
     *
     * 只处理到最后一个 `\n` 为止，剩下的半行留在 tail 里；已超限的流不再缓冲任何
     * 字节（返回空列表）。
     */
    fun push(chunk: ByteArray): List<String> {
        val out = ArrayList<String>()
        // 已超限的流不再缓冲任何字节（见 push 末尾超限处的说明）
        if (overflowedFlag) return out
        tail = if (tail.isEmpty()) chunk.copyOf() else tail + chunk
        var start = 0
        while (true) {
            val offset = indexOfNewline(tail, start)
            if (offset < 0) break
            // String(ByteArray, offset, count, UTF_8) 对非法序列替换成 U+FFFD，
            // 与 Rust 的 from_utf8_lossy 同口径
            val line = String(tail, start, offset - start, Charsets.UTF_8)
            handleLine(line, out)
            start = offset + 1
        }
        if (start > 0) tail = if (start >= tail.size) EMPTY_BYTES else tail.copyOfRange(start, tail.size)
        // 滞留的半行超过上限：上游一直不发换行，再收下去内存就没有上界。丢弃这一截并
        // 判定这条流失败 —— 既不整行透传、也不截断后继续解析。判据放在消费完整行
        // **之后**：一个分片里可以有很多条完整的短行，只有剩下没见到换行的那一截才
        // 占着内存。与非流式聚合器同一口径（断流收尾由转发层做）。
        if (tail.size > lineByteLimit) {
            tail = EMPTY_BYTES
            overflowedFlag = true
        }
        return out
    }

    /** [push] 的字符串重载（按 UTF-8 编码；测试与文本上游用）。 */
    fun push(text: String): List<String> = push(text.toByteArray(Charsets.UTF_8))

    /**
     * 滞留的半行是否已超过单行上限。
     *
     * 置位后 [push] 不再产出任何帧（后续字节不再缓冲）。转发层据此**断流收尾**
     * （错误帧 + `[DONE]`），不要按「流正常结束」收尾 —— 那会把一次已知的截断报成
     * 成功的补全。
     */
    val overflowed: Boolean get() = overflowedFlag

    /** 是否已收到并下发过 `data: [DONE]` 终结帧（v3.7.8 新增）。 */
    val doneSeen: Boolean get() = doneSeenFlag

    /**
     * 当前是否有滞留的思考文本待下发；若有，返回该批次号。
     *
     * 外层流式转发器据此武装/撤销定时冲刷，且同一批次追加字符时不重置倒计时。
     */
    fun pendingReasoningBatch(): Long? = if (acc.isEmpty()) null else reasoningBatchId

    /**
     * 主动冲刷当前已累积的思考文本（定时冲刷到期时由外层转发流调用）。
     *
     * @return 一帧（累积为空时返回 null）。
     */
    fun flushReasoning(): String? {
        if (acc.isEmpty()) return null
        val frame = coalescedFrame()
        acc.setLength(0)
        return frame
    }

    /**
     * 流结束：冲刷累积的 reasoning（并让修复器补最后一帧）。
     *
     * ── 为什么不冲刷 tail（与 Node 一致，且更安全）────────────────
     * tail 里只剩「不以 `\n` 结尾的半行」。两种情形：
     *  a. 上游把最后一个事件发完却没有收尾换行 → 那半行其实是一条完整帧；
     *  b. 上游在帧中间被切断 → 那半行是残缺 JSON。
     * Node 的 flush 只冲刷 acc、**不动 tail**，于是 (b) 被丢掉、(a) 也被丢掉。这里
     * 保持同一行为：把残缺帧当普通行透传会送出一条非法 `data:` 行，客户端解析器
     * 大概率直接报错；宁可少一帧（且上游正常都以 `\n\n` 收尾，这条路径实际不会
     * 走到），也不要制造一次客户端侧解析失败。
     */
    fun finish(): List<String> {
        val out = ArrayList<String>()
        if (acc.isNotEmpty()) {
            out.add(coalescedFrame())
            acc.setLength(0)
        }
        repair?.flush(metaEnvelope())?.let { out.add(SseFrameCoalescer.sseFrame(it)) }
        return out
    }

    // ------------------------------------------------------------------
    // 内部：逐行状态机
    // ------------------------------------------------------------------

    /** 处理一行（行尾的 `\r` 在这里剥掉，与上游 `strip_suffix('\r')` 一致）。 */
    private fun handleLine(raw: String, out: MutableList<String>) {
        val line = if (raw.endsWith('\r')) raw.dropLast(1) else raw
        if (line.isBlank()) return
        // v3.7.8：`[DONE]` 之后上游若继续发纯 SSE 心跳注释行，不再向客户端转发
        if (doneSeenFlag && line.startsWith(":")) return
        if (!line.startsWith("data:")) {
            out.add(SseFrameCoalescer.plainFrame(line))
            return
        }
        val data = line.substring(5).trim()
        if (data == "[DONE]") {
            doneSeenFlag = true
            if (acc.isNotEmpty()) {
                out.add(coalescedFrame())
                acc.setLength(0)
            }
            repair?.flush(metaEnvelope())?.let { out.add(SseFrameCoalescer.sseFrame(it)) }
            out.add(DONE_FRAME)
            return
        }
        val chunk = runCatching { Json.parseToJsonElement(data) }.getOrNull()
        if (chunk == null) {
            repair?.flush(metaEnvelope())?.let { out.add(SseFrameCoalescer.sseFrame(it)) }
            // 解析失败的行原样透传：上游的异常帧不能被我们吞掉
            out.add(SseFrameCoalescer.plainFrame(line))
            return
        }
        if (chunk is JsonObject) {
            // ── usage 旁路提取 ────────────────────────────────────
            // 位置放在「已确定这是合法 JSON 对象」之后、「本行还没被改写」之前。
            // 为什么**不会影响透传**：这里只读 chunk 的一个成员并把它交给另一个
            // 对象，既不修改 chunk 也不参与下面 out 的构造 —— 无论命中与否，本函数
            // 吐出的帧都与不接这个钩子时逐字节一致。
            usageObserver?.let { observer -> chunk["usage"]?.let { observer.onUsage(it) } }
            // 元数据取上游最近一帧的有效值（Node: `if (chunkObj.id) meta.id = ...`）
            if (SseFrameRules.isTruthy(chunk["id"])) metaId = chunk["id"]
            if (SseFrameRules.isTruthy(chunk["model"])) metaModel = chunk["model"]
            if (SseFrameRules.isTruthy(chunk["created"])) metaCreated = chunk["created"]
        }
        // ── 保活换行分片的丢弃 ───────────────────────────────────
        // 位置在 usage 旁路与元数据记录**之后**：这一帧带的 usage / id / model /
        // created 照常进统计与合并帧的元数据，丢的只是「把这一帧下发出去」这个动作。
        // 这里**不冲刷 acc** —— 一帧纯噪声不该把攒了一半的思考提前结掉，否则
        // 「开启丢弃」会顺带改变 reasoning 的分帧粒度（那是另一件事）。
        if (stripNewlineChunks && SseFrameRules.isNewlineKeepalive(chunk)) return

        val delta = (((chunk as? JsonObject)?.get("choices") as? JsonArray)?.firstOrNull() as? JsonObject)
            ?.get("delta") as? JsonObject
        val reasoning = (delta?.get("reasoning_content") as? JsonPrimitive)
            ?.takeIf { it.isString }?.content
        // Node: `typeof content === 'string' && content.length > 0 || tool_calls?.length || function_call`
        val otherDelta = delta != null && (
            (delta["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.isNotEmpty() == true ||
                (delta["tool_calls"] as? JsonArray)?.isNotEmpty() == true ||
                // `delta.function_call` 需排除 WorkBuddy 等上游返回的空对象 `{"name":"","arguments":""}`
                (delta.containsKey("function_call") && SseFrameRules.hasFunctionCall(delta["function_call"]))
            )

        // ── reasoning 累积：只吞「纯思考增量」────────────────────────
        // 判据用 `reasoning != null`（键在就算是字符串），所以 OfficeAce 那种
        // `delta:{content:"", reasoning_content:""} + finish_reason + usage` 的**收尾帧**
        // 也会落进这里 —— 空串攒不出任何东西、acc 仍为空，于是这一帧被整帧吞掉、
        // 连 [DONE] 处的冲刷都补不回来。客户端因此永远等不到 stop reason。守卫在
        // [SseFrameRules.carriesTerminalSignal]。
        if (reasoning != null && !otherDelta && !SseFrameRules.carriesTerminalSignal(chunk)) {
            if (reasoning.isNotEmpty()) {
                if (acc.isEmpty()) reasoningBatchId = reasoningBatchId + 1L
                acc.append(reasoning)
            }
            if (acc.codePointCount() >= SseFrameCoalescer.REASONING_COALESCE_CHARS) {
                out.add(coalescedFrame())
                acc.setLength(0)
            }
            return
        }
        // 非纯 reasoning 事件：先冲刷累积，再透传（可回写 model，见模块头）
        if (acc.isNotEmpty()) {
            out.add(coalescedFrame())
            acc.setLength(0)
        }
        val activeRepair = repair
        if (activeRepair == null || !activeRepair.enabled()) {
            out.add(rewrittenFrame(line, chunk))
            return
        }
        for (next in activeRepair.transform(chunk)) {
            val serialized = runCatching { "data: " + SseFrameCoalescer.compactJson(next) }.getOrNull()
            out.add(rewrittenFrame(serialized ?: line, next))
        }
    }

    /**
     * 透传一帧，必要时把 `model` 改写成客户端请求的名字，并把非法的
     * `choices[].finish_reason == ""` 归一为 OpenAI 规范要求的 `null`，同时剔掉
     * delta 里的空噪音字段。
     *
     * 其余字段一律原样透传；都不需要改写时返回**原行的字节**，零开销逐字节不变。
     *
     * 序列化用紧凑 JSON，与源实现 `JSON.stringify(parsed)` 同形；失败时退回原行
     * （宁可少一次改写，也不要下发一条拼坏的帧）。
     */
    private fun rewrittenFrame(line: String, chunk: JsonElement): String {
        val obj = chunk as? JsonObject ?: return SseFrameCoalescer.plainFrame(line)
        // 上游没带 model 时**不补**：源实现同样只在 `'model' in parsed` 时才改写
        // （补一个客户端自己会填的字段没有意义，反而给「上游到底回了什么」加噪音）
        val currentRewrite = rewrite
        val needModelRewrite = currentRewrite != null &&
            obj.containsKey("model") &&
            ((obj["model"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "") != currentRewrite.requested
        val choices = obj["choices"] as? JsonArray
        val needFinishReasonFix = choices?.any { choice ->
            val reason = ((choice as? JsonObject)?.get("finish_reason") as? JsonPrimitive)
            reason != null && reason.isString && reason.content.isEmpty()
        } == true
        val needDeltaCleanup = choices?.any { choice ->
            val delta = (choice as? JsonObject)?.get("delta") as? JsonObject
            delta != null && delta.entries.any { (key, value) -> SseFrameRules.isEmptyDeltaNoise(key, value) }
        } == true
        if (!needModelRewrite && !needFinishReasonFix && !needDeltaCleanup) {
            return SseFrameCoalescer.plainFrame(line)
        }
        val next = LinkedHashMap<String, JsonElement>(obj)
        if (needModelRewrite) {
            next["model"] = JsonPrimitive(currentRewrite?.requested ?: "")
        }
        if (choices != null && (needFinishReasonFix || needDeltaCleanup)) {
            next["choices"] = JsonArray(
                choices.map { choice ->
                    val choiceObj = (choice as? JsonObject) ?: return@map choice
                    val choiceMap = LinkedHashMap<String, JsonElement>(choiceObj)
                    if (needFinishReasonFix) {
                        val reason = (choiceMap["finish_reason"] as? JsonPrimitive)
                        if (reason != null && reason.isString && reason.content.isEmpty()) {
                            choiceMap["finish_reason"] = JsonNull
                        }
                    }
                    if (needDeltaCleanup) {
                        val delta = choiceMap["delta"] as? JsonObject
                        if (delta != null) {
                            choiceMap["delta"] = JsonObject(
                                LinkedHashMap(delta.filterNot { (key, value) ->
                                    SseFrameRules.isEmptyDeltaNoise(key, value)
                                }),
                            )
                        }
                    }
                    JsonObject(choiceMap)
                },
            )
        }
        val text = runCatching { SseFrameCoalescer.compactJson(JsonObject(next)) }.getOrNull()
            ?: return SseFrameCoalescer.plainFrame(line)
        return "data: $text\n\n"
    }

    /**
     * 合并帧：`{id, object:'chat.completion.chunk', created, model, choices:[...]}`
     *
     * `id` / `created` 的兜底文案照抄 Node（`wb-coalesce-<毫秒>` / 当前秒）。
     *
     * ── 为什么手写 JSON 文本而不是先建对象再序列化 ──────────────
     * 这是**我们自己拼出来的帧**（不同于透传帧 —— 那些是上游原始字节，逐字节
     * 不变），成员顺序完全可以与 Node 的 `JSON.stringify` 书写顺序一致。既然做得到，
     * 就让「相同输入 → 相同字节输出」成立，客户端/测试做字节比对时不会出现假阳性
     * 差异。各值仍逐个做 JSON 编码（字符串带引号并转义），拼出的仍是合法 JSON。
     */
    private fun coalescedFrame(): String {
        val id = if (SseFrameRules.isTruthy(metaId)) {
            metaId!!
        } else {
            JsonPrimitive("wb-coalesce-${nowMs()}")
        }
        val created = if (SseFrameRules.isTruthy(metaCreated)) {
            metaCreated!!
        } else {
            JsonPrimitive(nowMs() / 1000L)
        }
        val model = when {
            // 配置了回写时，合并帧也用客户端请求的名字（源实现 takeFrame 就是用
            // requestedModel 拼这一帧）；未配置回写时沿用上游最近一帧的值
            rewrite != null -> JsonPrimitive(rewrite?.requested ?: "")
            SseFrameRules.isTruthy(metaModel) -> metaModel!!
            else -> JsonPrimitive("")
        }
        val text = buildString {
            append("{\"id\":").append(SseFrameCoalescer.compactJson(id))
            append(",\"object\":\"chat.completion.chunk\"")
            append(",\"created\":").append(SseFrameCoalescer.compactJson(created))
            append(",\"model\":").append(SseFrameCoalescer.compactJson(model))
            append(",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":")
            append(SseFrameCoalescer.compactJson(JsonPrimitive(acc.toString())))
            append("},\"finish_reason\":null}]}")
        }
        return "data: $text\n\n"
    }

    /** 修复器 / `finish` 用的元数据信封（缺失成员显式为 null，与上游 `json!` 一致）。 */
    private fun metaEnvelope(): JsonObject = JsonObject(
        linkedMapOf(
            "id" to (metaId ?: JsonNull),
            "model" to (metaModel ?: JsonNull),
            "created" to (metaCreated ?: JsonNull),
            "object" to JsonPrimitive("chat.completion.chunk"),
        ),
    )

    /** 仅供测试：改写单行上限（上游是编译期常量，这里为了可测性留了口子）。 */
    internal fun withLineByteLimitForTest(limit: Int): ReasoningCoalescer = apply { lineByteLimit = limit }

    private companion object {
        val EMPTY_BYTES = ByteArray(0)
        const val DONE_FRAME = "data: [DONE]\n\n"

        fun indexOfNewline(bytes: ByteArray, from: Int): Int {
            var i = from
            while (i < bytes.size) {
                if (bytes[i] == 0x0A.toByte()) return i
                i++
            }
            return -1
        }
    }
}

/**
 * 按 Unicode 码点计数（Rust `str::chars().count()` 的口径）。
 *
 * Kotlin 的 `String.length` 是 UTF-16 码元数：一个 emoji（代理对）算 2 —— 用它做
 * 「攒够 20 个字符」的判据会让含 emoji 的思考帧提前一字符合批。上游按 `char`
 * （码点）计数，这里对齐。
 */
private fun StringBuilder.codePointCount(): Int {
    var count = 0
    var i = 0
    while (i < length) {
        val high = this[i]
        if (high.isHighSurrogate() && i + 1 < length && this[i + 1].isLowSurrogate()) {
            i += 2
        } else {
            i += 1
        }
        count++
    }
    return count
}
