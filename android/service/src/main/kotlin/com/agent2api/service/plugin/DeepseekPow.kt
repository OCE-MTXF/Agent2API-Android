package com.agent2api.service.plugin

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Base64
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * 旧版 `crypto.deepseek-pow.v1` / `crypto.deepseek.pow.solve`：DeepSeek 网页版
 * DeepSeekHashV1 工作量证明的受控宿主计算。
 *
 * 逐行对齐桌面端 `plugin_host/wasm/deepseek_pow.rs`：
 * - 能力校验 → 提供商必须为 `deepseek-web` → 必须来自真实对话调用 → 账号上下文校验；
 * - 参数只能是 `{ "challenge": {...}, "path": "..." }` 两个键，`path` 仅接受
 *   `/api/v0/chat/completion` 与 `/api/v0/file/upload_file`；
 * - 挑战算法必须是 `DeepSeekHashV1`，摘要必须是 64 位十六进制，难度 1..2,000,000，
 *   盐非空且 UTF-8 不超过 256 字节、签名非空且不超过 8192 字节，两者都不允许控制字符；
 *   `target_path` 若出现必须与参数 `path` 相同，`expire_at` 必须是正毫秒时间戳；
 * - 哈希前缀逐字使用 `"{salt}_{expire_at}_"`，在 `0..=difficulty` 内枚举十进制答案并计算
 *   23 轮 Keccak-256（复用 [PowSolver.keccak23Hash]），命中后按桌面端 BTreeMap 的字母序
 *   序列化证明 JSON，再做标准 Base64；
 * - 全局最多 [MAX_CONCURRENT_SOLVERS] 个并发求解（复用 [PowSolver] 的 4 个名额语义），
 *   单次硬上限 [MAX_SECONDS] 秒，并与宿主截止时间取最早。
 *
 * 合并接缝：本文件只复用 [PowSolver] 的哈希与上限，不修改 `PowSolver.kt`；若以后把旧版
 * DeepSeek 服务并入通用 `crypto.pow.solve` 入口，只需把 [calculate] 的结果映射为
 * `{"response": ...}`，参数/错误语义保持不变。
 *
 * 线程模型：桌面端在阻塞线程池中计算并用 `tokio::select!` 优先响应插件关闭、对话结束、
 * 请求取消与超时。这里是纯同步实现，在每个预算检查点按同样的优先级轮询四个条件；
 * 调用方仍需在成功后执行自己的账号上下文复核（通过 [solve] 的 `validateContext`）。
 */
object DeepseekPow {
    const val CAPABILITY = "crypto.deepseek-pow.v1"
    const val METHOD = "crypto.deepseek.pow.solve"
    const val PROVIDER = "deepseek-web"
    const val MAX_SECONDS = 20L

    internal const val MAX_DIFFICULTY = PowSolver.MAX_DIFFICULTY
    internal const val MAX_CONCURRENT_SOLVERS = PowSolver.MAX_CONCURRENT_SOLVERS

    private const val ALGORITHM = "DeepSeekHashV1"
    private const val MAX_SALT_BYTES = 256
    private const val MAX_SIGNATURE_BYTES = 8192
    private const val SLOT_POLL_NANOS = 2_000_000L

    private val TARGET_PATHS = setOf(
        "/api/v0/chat/completion",
        "/api/v0/file/upload_file",
    )

    private const val MSG_CAPABILITY = "插件未获此能力授权"
    private const val MSG_CROSS_PROVIDER = "DeepSeek 网页验证计算能力不能跨提供商使用"
    private const val MSG_NO_CONVERSATION = "DeepSeek 网页验证计算只能在真实对话调用中执行"
    private const val MSG_BAD_PARAMS = "DeepSeek 验证参数无效"
    private const val MSG_BAD_PATH = "DeepSeek 验证目标路径无效"
    private const val MSG_BAD_CHALLENGE = "DeepSeek 没有返回有效的验证挑战"
    private const val MSG_ALGORITHM = "DeepSeek 网页验证算法已变化，请更新插件"
    private const val MSG_DIGEST = "DeepSeek 验证摘要无效"
    private const val MSG_DIFFICULTY = "DeepSeek 验证难度过高或无效"
    private const val MSG_SALT = "DeepSeek 验证盐无效"
    private const val MSG_SIGNATURE = "DeepSeek 验证签名缺失或无效"
    private const val MSG_TARGET_PATH = "DeepSeek 验证挑战不属于本次目标路径"
    private const val MSG_EXPIRY = "DeepSeek 验证缺少有效期"
    private const val MSG_PLUGIN_CLOSED = "Wasm 插件已关闭"
    private const val MSG_CALL_ENDED = "Wasm 对话调用已结束"
    private const val MSG_REQUEST_CANCELLED = "DeepSeek 网页验证计算已取消"
    private const val MSG_TIMEOUT = "DeepSeek 网页验证计算超时，未提交对应请求"
    private const val MSG_UNSOLVED = "DeepSeek 网页验证没有找到有效答案，未提交对应请求"
    private const val MSG_TASK_INTERRUPTED = "DeepSeek 网页验证计算任务已中断"

    private const val CODE_BAD_PARAMS = "bad_params"
    private const val CODE_PLUGIN_UNAVAILABLE = "plugin_unavailable"
    private const val CODE_DEEPSEEK_POW_UNAVAILABLE = "deepseek_pow_unavailable"
    private const val CODE_DEEPSEEK_POW_TIMEOUT = "deepseek_pow_timeout"
    private const val CODE_DEEPSEEK_POW_UNSOLVED = "deepseek_pow_unsolved"

    /** 与桌面端 `proto::WireError` 同形状：message + 可选机器码。 */
    class DeepseekPowException(message: String, val code: String) : Exception(message)

    private val slots = Semaphore(MAX_CONCURRENT_SOLVERS, true)

    /**
     * 求解一次 DeepSeekHashV1 挑战并返回 `{ "response": "<base64>" }`。
     *
     * @param capabilities 插件 `requires` 声明的能力集合
     * @param providerId 当前插件提供商；必须为 [PROVIDER]
     * @param hasConversation 当前调用是否携带真实对话上下文
     * @param params `{ "challenge": {...}, "path": "..." }`
     * @param nowMs 当前墙钟时间（测试可注入）
     * @param deadlineMs 宿主调用截止时间；与「当前 + 20 秒」取最早
     * @param pluginCancelled 插件关闭标记（最高优先级）
     * @param conversationEnded 对话调用结束标记
     * @param requestCancelled 本次请求取消标记
     * @param validateContext 账号上下文校验；解析前与成功计算后各执行一次
     */
    fun solve(
        capabilities: Set<String>,
        providerId: String,
        hasConversation: Boolean,
        params: JsonElement,
        nowMs: Long = System.currentTimeMillis(),
        deadlineMs: Long? = null,
        pluginCancelled: () -> Boolean = { false },
        conversationEnded: () -> Boolean = { false },
        requestCancelled: () -> Boolean = { false },
        validateContext: () -> Unit = {},
    ): JsonObject {
        if (CAPABILITY !in capabilities) {
            throw DeepseekPowException(MSG_CAPABILITY, PowSolver.CODE_FORBIDDEN)
        }
        if (providerId != PROVIDER) {
            throw DeepseekPowException(MSG_CROSS_PROVIDER, PowSolver.CODE_FORBIDDEN)
        }
        if (!hasConversation) {
            throw DeepseekPowException(MSG_NO_CONVERSATION, PowSolver.CODE_FORBIDDEN)
        }
        // 桌面端在解析挑战前先校验账号上下文，成功返回前再校验一次（防止计算期间换号）。
        validateContext()

        val challenge = parseChallenge(params)
        val callBudgetMs = deadlineMs?.let { deadline ->
            runCatching { Math.subtractExact(deadline, nowMs) }.getOrNull()
                ?.takeIf { it > 0L }
                ?: 0L
        }
        val budgetMs = minOf(MAX_SECONDS * 1_000L, callBudgetMs ?: Long.MAX_VALUE)
        val deadlineNanos = System.nanoTime() + budgetMs * 1_000_000L

        acquireSlot(deadlineNanos, pluginCancelled, conversationEnded, requestCancelled)
        val encoded = try {
            calculate(challenge, deadlineNanos, pluginCancelled, conversationEnded, requestCancelled)
        } finally {
            slots.release()
        }
        validateContext()
        return buildJsonObject { put("response", JsonPrimitive(encoded)) }
    }

    private data class Challenge(
        val path: String,
        val target: String,
        val expected: ByteArray,
        val difficulty: Long,
        val salt: String,
        val signature: String,
        val expiry: Long,
    )

    private fun parseChallenge(params: JsonElement): Challenge {
        val fields = params as? JsonObject
        if (fields == null ||
            fields.size != 2 ||
            !fields.containsKey("challenge") ||
            !fields.containsKey("path")
        ) {
            throw httpError(400, CODE_BAD_PARAMS, MSG_BAD_PARAMS)
        }
        val path = fields["path"].stringOrNull()?.takeIf { it in TARGET_PATHS }
            ?: throw httpError(400, null, MSG_BAD_PATH)
        val challenge = fields["challenge"] as? JsonObject
            ?: throw httpError(502, null, MSG_BAD_CHALLENGE)
        if (challenge["algorithm"].stringOrNull() != ALGORITHM) {
            throw httpError(502, null, MSG_ALGORITHM)
        }
        val target = challenge["challenge"].stringOrNull()
            ?.takeIf { it.length == 64 && it.all { char -> char.isAsciiHexDigit() } }
            ?: throw httpError(502, null, MSG_DIGEST)
        val expected = ByteArray(32) { index ->
            ((target[index * 2].hexNibble() shl 4) or target[index * 2 + 1].hexNibble()).toByte()
        }
        val difficulty = challenge["difficulty"].strictInteger()
            ?.takeIf { it in 1L..MAX_DIFFICULTY }
            ?: throw httpError(502, null, MSG_DIFFICULTY)
        val salt = challenge["salt"].stringOrNull()
            ?.takeIf {
                it.isNotEmpty() &&
                    it.toByteArray(Charsets.UTF_8).size <= MAX_SALT_BYTES &&
                    it.none { char -> char.isISOControl() }
            }
            ?: throw httpError(502, null, MSG_SALT)
        val signature = challenge["signature"].stringOrNull()
            ?.takeIf {
                it.isNotEmpty() &&
                    it.toByteArray(Charsets.UTF_8).size <= MAX_SIGNATURE_BYTES &&
                    it.none { char -> char.isISOControl() }
            }
            ?: throw httpError(502, null, MSG_SIGNATURE)
        if (challenge.containsKey("target_path") && challenge["target_path"].stringOrNull() != path) {
            throw httpError(502, null, MSG_TARGET_PATH)
        }
        val expiry = challenge["expire_at"].strictInteger()
            ?.takeIf { it > 0L }
            ?: throw httpError(502, null, MSG_EXPIRY)
        return Challenge(path, target, expected, difficulty, salt, signature, expiry)
    }

    private fun acquireSlot(
        deadlineNanos: Long,
        pluginCancelled: () -> Boolean,
        conversationEnded: () -> Boolean,
        requestCancelled: () -> Boolean,
    ) {
        while (true) {
            checkOuter(deadlineNanos, pluginCancelled, conversationEnded, requestCancelled)
            val remaining = deadlineNanos - System.nanoTime()
            if (remaining <= 0L) throw timeout()
            val acquired = try {
                slots.tryAcquire(minOf(remaining, SLOT_POLL_NANOS), TimeUnit.NANOSECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw taskInterrupted()
            }
            if (acquired) return
        }
    }

    /** 与桌面端 `tokio::select!` 的 biased 顺序一致：插件关闭 → 对话结束 → 请求取消 → 超时。 */
    private fun checkOuter(
        deadlineNanos: Long,
        pluginCancelled: () -> Boolean,
        conversationEnded: () -> Boolean,
        requestCancelled: () -> Boolean,
    ) {
        if (pluginCancelled()) throw pluginClosed()
        if (conversationEnded()) throw callEnded()
        if (requestCancelled()) throw requestCancelledError()
        if (System.nanoTime() >= deadlineNanos) throw timeout()
    }

    private fun calculate(
        challenge: Challenge,
        deadlineNanos: Long,
        pluginCancelled: () -> Boolean,
        conversationEnded: () -> Boolean,
        requestCancelled: () -> Boolean,
    ): String {
        if (challenge.difficulty !in 1L..MAX_DIFFICULTY) throw unsolved()
        // expire_at 逐字进入前缀；不猜单位，不把它改写成另一时间戳。
        val prefix = challenge.salt + "_" + challenge.expiry + "_"
        val answer = solveKeccak(
            prefix.toByteArray(Charsets.UTF_8),
            challenge.expected,
            challenge.difficulty,
            deadlineNanos,
            pluginCancelled,
            conversationEnded,
            requestCancelled,
        )
        return encodeProof(challenge, answer)
    }

    private fun solveKeccak(
        prefix: ByteArray,
        expected: ByteArray,
        maxAnswer: Long,
        deadlineNanos: Long,
        pluginCancelled: () -> Boolean,
        conversationEnded: () -> Boolean,
        requestCancelled: () -> Boolean,
    ): Long {
        for (answer in 0L..maxAnswer) {
            if (answer % PowSolver.CHECK_INTERVAL == 0L) {
                checkOuter(deadlineNanos, pluginCancelled, conversationEnded, requestCancelled)
            }
            val nonce = answer.toString().toByteArray(Charsets.US_ASCII)
            val candidate = ByteArray(prefix.size + nonce.size)
            prefix.copyInto(candidate)
            nonce.copyInto(candidate, prefix.size)
            if (PowSolver.keccak23Hash(candidate).contentEquals(expected)) {
                checkOuter(deadlineNanos, pluginCancelled, conversationEnded, requestCancelled)
                return answer
            }
        }
        throw unsolved()
    }

    /**
     * 桌面端 `serde_json::Value::to_string()` 默认使用 BTreeMap，键按字母序输出：
     * algorithm、answer、challenge、salt、signature、target_path。
     */
    private fun encodeProof(challenge: Challenge, answer: Long): String {
        val payload = buildJsonObject {
            put("algorithm", JsonPrimitive(ALGORITHM))
            put("answer", JsonPrimitive(answer))
            put("challenge", JsonPrimitive(challenge.target))
            put("salt", JsonPrimitive(challenge.salt))
            put("signature", JsonPrimitive(challenge.signature))
            put("target_path", JsonPrimitive(challenge.path))
        }
        return Base64.getEncoder().encodeToString(payload.toString().toByteArray(Charsets.UTF_8))
    }

    private fun httpError(status: Int, code: String?, message: String): DeepseekPowException {
        val detail = buildJsonObject {
            put("code", if (code == null) JsonNull else JsonPrimitive(code))
            put("status", JsonPrimitive(status))
        }
        return DeepseekPowException(message, "provider_http:$detail")
    }

    private fun pluginClosed() = DeepseekPowException(MSG_PLUGIN_CLOSED, CODE_PLUGIN_UNAVAILABLE)

    private fun callEnded() = DeepseekPowException(MSG_CALL_ENDED, PowSolver.CODE_ABORTED)

    private fun requestCancelledError() =
        DeepseekPowException(MSG_REQUEST_CANCELLED, PowSolver.CODE_ABORTED)

    private fun timeout() =
        httpError(504, CODE_DEEPSEEK_POW_TIMEOUT, MSG_TIMEOUT)

    private fun unsolved() =
        httpError(502, CODE_DEEPSEEK_POW_UNSOLVED, MSG_UNSOLVED)

    private fun taskInterrupted() =
        httpError(502, CODE_DEEPSEEK_POW_UNAVAILABLE, MSG_TASK_INTERRUPTED)

    private fun JsonElement?.stringOrNull(): String? =
        (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** Rust `as_u64` / `as_i64`：必须是 JSON 整数，字符串、浮点、布尔与 null 都不算。 */
    private fun JsonElement?.strictInteger(): Long? =
        (this as? JsonPrimitive)
            ?.takeIf { !it.isString }
            ?.content
            ?.toLongOrNull()

    private fun Char.isAsciiHexDigit(): Boolean =
        this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    private fun Char.hexNibble(): Int = when (this) {
        in '0'..'9' -> this - '0'
        in 'a'..'f' -> this - 'a' + 10
        else -> this - 'A' + 10
    }
}
