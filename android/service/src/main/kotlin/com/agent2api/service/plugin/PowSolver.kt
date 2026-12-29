package com.agent2api.service.plugin

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

private fun badParams(message: String): Nothing = throw PowSolver.PowException(message, PowSolver.CODE_BAD_PARAMS)

private val JsonElement?.strictU64: Long?
    get() = (this as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toLongOrNull()?.takeIf { it >= 0L }

private val Char.isHexDigit: Boolean
    get() = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

private val Char.hexNibble: Int
    get() = when (this) {
        in '0'..'9' -> this - '0'
        in 'a'..'f' -> this - 'a' + 10
        else -> this - 'A' + 10
    }

private fun ByteArray.leLong(offset: Int): Long {
    var value = 0L
    for (index in 0 until 8) {
        value = value or ((this[offset + index].toLong() and 0xFFL) shl (index * 8))
    }
    return value
}

private fun writeLeLong(target: ByteArray, offset: Int, value: Long) {
    for (index in 0 until 8) {
        target[offset + index] = ((value shr (index * 8)) and 0xFFL).toByte()
    }
}

private sealed interface PowTask {
    val expires: Long?

    data class Cap(
        val token: String,
        val count: Int,
        val size: Int,
        val difficulty: Int,
        override val expires: Long?,
    ) : PowTask

    data class Prefix(val items: List<PrefixItem>, override val expires: Long?) : PowTask

    data class Keccak(
        val prefix: String,
        val expected: ByteArray,
        val maxAnswer: Long,
        override val expires: Long?,
    ) : PowTask
}

private data class PrefixItem(val prefix: ByteArray, val target: IntArray, val maxNonce: Long)

object PowSolver {
    const val CAPABILITY = "crypto.pow.v1"
    const val METHOD = "crypto.pow.solve"

    const val CODE_BAD_PARAMS = "bad_params"
    const val CODE_FORBIDDEN = "forbidden"
    const val CODE_EXPIRED = "pow_expired"
    const val CODE_ABORTED = "aborted"
    const val CODE_TIMEOUT = "pow_timeout"
    const val CODE_UNSOLVED = "pow_unsolved"
    const val CODE_UNAVAILABLE = "pow_unavailable"

    internal const val MAX_CONCURRENT_SOLVERS = 4
    internal const val MAX_SECONDS = 60L
    internal const val MAX_HASHES = 8_000_000L
    internal const val MAX_DIFFICULTY = 2_000_000L
    internal const val MAX_ITEMS = 100
    internal const val MAX_PREFIX_BYTES = 512
    internal const val MAX_CAP_SIZE = 64
    internal const val MAX_CAP_DIFFICULTY = 4
    internal const val MAX_HEX_PREFIX_BYTES = 8
    internal const val MAX_NONCE_PER_ITEM = 4_000_000L
    internal const val CHECK_INTERVAL = 1024L
    internal const val MAX_LIFETIME_MS = 600_000L
    internal const val MAX_TOKEN_BYTES = 256

    private val MSG_EXPIRED = "算力挑战已过期或有效期无效"
    private val MSG_ABORTED = "算力计算已取消"
    private val MSG_TIMEOUT = "算力计算超时"
    private val MSG_UNSOLVED = "在预算范围内未找到有效解"
    private val MSG_INTERRUPTED = "算力计算任务已中断"

    private val KECCAK_ROUND = longArrayOf(
        0x1L,
        0x8082L,
        0x800000000000808aUL.toLong(),
        0x8000000080008000UL.toLong(),
        0x808bL,
        0x80000001UL.toLong(),
        0x8000000080008081UL.toLong(),
        0x8000000000008009UL.toLong(),
        0x8aL,
        0x88L,
        0x80008009UL.toLong(),
        0x8000000aUL.toLong(),
        0x8000808bUL.toLong(),
        0x800000000000008bUL.toLong(),
        0x8000000000008089UL.toLong(),
        0x8000000000008003UL.toLong(),
        0x8000000000008002UL.toLong(),
        0x8000000000000080UL.toLong(),
        0x800aL,
        0x800000008000000aUL.toLong(),
        0x8000000080008081UL.toLong(),
        0x8000000000008080UL.toLong(),
        0x80000001UL.toLong(),
        0x8000000080008008UL.toLong(),
    )

    private val KECCAK_ROTATION = arrayOf(
        intArrayOf(0, 36, 3, 41, 18),
        intArrayOf(1, 44, 10, 45, 2),
        intArrayOf(62, 6, 43, 15, 61),
        intArrayOf(28, 55, 25, 21, 56),
        intArrayOf(27, 20, 39, 8, 14),
    )

    private val slots = Semaphore(MAX_CONCURRENT_SOLVERS, true)

    class PowException(message: String, val code: String) : Exception(message)

    fun contract(): JsonObject = buildJsonObject {
        put("capability", CAPABILITY)
        put("method", METHOD)
        put(
            "algorithms",
            JsonArray(
                listOf("cap_sha256", "sha256_prefix", "keccak256_match", "deepseek_hash_v1")
                    .map { JsonPrimitive(it) },
            ),
        )
        put(
            "limits",
            buildJsonObject {
                put("maxConcurrent", MAX_CONCURRENT_SOLVERS)
                put("maxSeconds", MAX_SECONDS)
                put("maxHashes", MAX_HASHES)
                put("maxDifficulty", MAX_DIFFICULTY)
                put("maxItems", MAX_ITEMS)
                put("maxPrefixBytes", MAX_PREFIX_BYTES)
                put("maxHexPrefixNibbles", MAX_HEX_PREFIX_BYTES)
                put("maxNoncePerItem", MAX_NONCE_PER_ITEM)
            },
        )
    }

    fun solve(
        capabilities: Set<String>,
        params: JsonElement,
        nowMs: Long = System.currentTimeMillis(),
        deadlineMs: Long? = null,
        cancelled: () -> Boolean = { false },
    ): JsonObject {
        if (CAPABILITY !in capabilities) {
            throw PowException("插件未获此能力授权", CODE_FORBIDDEN)
        }
        val task = parseTask(params)
        val lifetime = task.expires?.let { expires ->
            val remaining = runCatching { Math.subtractExact(expires, nowMs) }.getOrNull()
                ?.takeIf { it in 1L..MAX_LIFETIME_MS }
                ?: throw PowException(MSG_EXPIRED, CODE_EXPIRED)
            remaining
        }
        val deadlineBudgetMs = deadlineMs?.let { deadline ->
            runCatching { Math.subtractExact(deadline, nowMs) }.getOrNull()
                ?.takeIf { it > 0L }
                ?: 0L
        }
        val budgetMs = minOf(
            MAX_SECONDS * 1_000L,
            lifetime ?: Long.MAX_VALUE,
            deadlineBudgetMs ?: Long.MAX_VALUE,
        )
        val deadlineNanos = System.nanoTime() + Math.multiplyExact(budgetMs, 1_000_000L)
        acquireSlot(deadlineNanos, cancelled)
        try {
            return when (task) {
                is PowTask.Cap -> solveCap(task, deadlineNanos, cancelled)
                is PowTask.Prefix -> solvePrefix(task, deadlineNanos, cancelled)
                is PowTask.Keccak -> solveKeccak(task, deadlineNanos, cancelled)
            }
        } finally {
            slots.release()
        }
    }

    private fun parseTask(params: JsonElement): PowTask {
        val fields = params as? JsonObject ?: badParams("算力参数必须是 JSON 对象")
        val algorithm = (fields["algorithm"] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?: badParams("缺少 algorithm 字段")
        val expires = fields["expires"]?.let { raw ->
            if (raw == JsonNull) {
                null
            } else {
                (raw as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toLongOrNull()
                    ?: badParams("expires 必须是毫秒时间戳整数")
            }
        }
        return when (algorithm) {
            "cap_sha256" -> parseCap(fields, expires)
            "sha256_prefix" -> parsePrefix(fields, expires)
            "keccak256_match", "deepseek_hash_v1" -> parseKeccak(fields, expires)
            else -> badParams("不支持的算力算法")
        }
    }

    private fun parseCap(fields: JsonObject, expires: Long?): PowTask {
        val token = (fields["token"] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?.takeIf {
                it.isNotEmpty() &&
                    it.toByteArray(Charsets.UTF_8).size <= MAX_TOKEN_BYTES &&
                    it.all { char -> char.isHexDigit }
            }
            ?: badParams("cap_sha256 token 无效")
        val nested = fields["challenge"] as? JsonObject

        fun readValue(key: String): JsonElement? {
            return if (fields.containsKey(key)) {
                fields[key]
            } else {
                nested?.get(key)
            }
        }

        val count = readValue("c").strictU64
            ?.takeIf { it in 1L..100L }
            ?.toInt()
            ?: badParams("cap_sha256 挑战数量 c 必须在 1–100 之间")
        val size = readValue("s").strictU64
            ?.takeIf { it in 1L..MAX_CAP_SIZE.toLong() }
            ?.toInt()
            ?: badParams("cap_sha256 盐长度 s 必须在 1–64 之间")
        val difficulty = readValue("d").strictU64
            ?.takeIf { it in 1L..MAX_CAP_DIFFICULTY.toLong() }
            ?.toInt()
            ?: badParams("cap_sha256 难度 d 必须在 1–4 之间")
        return PowTask.Cap(token, count, size, difficulty, expires)
    }

    private fun parsePrefix(fields: JsonObject, expires: Long?): PowTask {
        val rawItems = fields["items"] as? JsonArray
        val items = rawItems
            ?.takeIf { it.isNotEmpty() && it.size <= MAX_ITEMS }
            ?.mapIndexed { _, element ->
                val item = element as? JsonObject
                val prefixValue = (item?.get("prefix") as? JsonPrimitive)
                    ?.takeIf { it.isString }
                    ?.content
                val prefix = prefixValue
                    ?.takeIf {
                        it.toByteArray(Charsets.UTF_8).size <= MAX_PREFIX_BYTES &&
                            it.none { char -> char.isISOControl() }
                    }
                    ?: badParams("sha256_prefix item.prefix 无效或过长")
                val targetHex = (item?.get("target_hex") as? JsonPrimitive)
                    ?.takeIf { it.isString }
                    ?.content
                    ?: badParams("sha256_prefix item.target_hex 缺失")
                val target = parseNibbles(targetHex)
                val maxNonce = if (!item.containsKey("max_nonce") || item["max_nonce"] == JsonNull) {
                    MAX_NONCE_PER_ITEM
                } else {
                    item["max_nonce"].strictU64
                        ?.takeIf { it in 1L..MAX_NONCE_PER_ITEM }
                        ?: badParams("sha256_prefix item.max_nonce 超出范围")
                }
                PrefixItem(prefix.toByteArray(Charsets.UTF_8), target, maxNonce)
            }
            ?: badParams("sha256_prefix items 数量必须在 1–100 之间")
        return PowTask.Prefix(items, expires)
    }

    private fun parseKeccak(fields: JsonObject, expires: Long?): PowTask {
        val prefix = (fields["prefix"] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?.takeIf {
                it.toByteArray(Charsets.UTF_8).size <= MAX_PREFIX_BYTES &&
                    it.none { char -> char.isISOControl() }
            }
            ?: badParams("keccak256_match prefix 无效或过长")
        val expectedHex = (fields["expected_hex"] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?: badParams("缺少 expected_hex 字段")
        if (expectedHex.toByteArray(Charsets.UTF_8).size != 64 || expectedHex.any { !it.isHexDigit }) {
            badParams("expected_hex 必须是 64 位十六进制摘要")
        }
        val expected = ByteArray(32)
        for (index in 0 until 32) {
            expected[index] =
                ((expectedHex[index * 2].hexNibble shl 4) or expectedHex[index * 2 + 1].hexNibble).toByte()
        }
        val maxAnswer = fields["max_answer"].strictU64
            ?.takeIf { it in 1L..MAX_DIFFICULTY }
            ?: badParams("max_answer 必须在 1–2000000 之间")
        return PowTask.Keccak(prefix, expected, maxAnswer, expires)
    }

    private fun parseNibbles(hex: String): IntArray {
        if (hex.isEmpty() || hex.toByteArray(Charsets.UTF_8).size > MAX_HEX_PREFIX_BYTES) {
            badParams("target_hex 长度必须在 1–8 之间")
        }
        if (hex.any { !it.isHexDigit }) {
            badParams("target_hex 只能包含十六进制字符")
        }
        return IntArray(hex.length) { hex[it].hexNibble }
    }

    private fun acquireSlot(deadlineNanos: Long, cancelled: () -> Boolean) {
        while (true) {
            if (cancelled()) throw PowException(MSG_ABORTED, CODE_ABORTED)
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0L) throw PowException(MSG_TIMEOUT, CODE_TIMEOUT)
            val acquired = try {
                slots.tryAcquire(minOf(remainingNanos, 2_000_000L), TimeUnit.NANOSECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw PowException(MSG_INTERRUPTED, CODE_UNAVAILABLE)
            }
            if (acquired) return
        }
    }

    private fun checkBudget(deadlineNanos: Long, cancelled: () -> Boolean) {
        if (cancelled()) throw PowException(MSG_ABORTED, CODE_ABORTED)
        if (System.nanoTime() >= deadlineNanos) throw PowException(MSG_TIMEOUT, CODE_TIMEOUT)
    }

    private fun solveCap(task: PowTask.Cap, deadlineNanos: Long, cancelled: () -> Boolean): JsonObject {
        if (task.count !in 1..MAX_ITEMS ||
            task.size !in 1..MAX_CAP_SIZE ||
            task.difficulty !in 1..MAX_CAP_DIFFICULTY
        ) {
            badParams("cap_sha256 参数超出允许范围")
        }
        val items = ArrayList<PrefixItem>(task.count)
        for (index in 1L..task.count.toLong()) {
            val seed = task.token + index
            val prefix = prng(seed, task.size).toByteArray(Charsets.UTF_8)
            val targetHex = prng(seed + "d", task.difficulty)
            val target = IntArray(targetHex.length) { targetHex[it].hexNibble }
            items += PrefixItem(prefix, target, MAX_NONCE_PER_ITEM)
        }
        val solutions = solvePrefixItems(items, deadlineNanos, cancelled)
        return buildJsonObject { put("solutions", JsonArray(solutions.map { JsonPrimitive(it) })) }
    }

    private fun solvePrefix(task: PowTask.Prefix, deadlineNanos: Long, cancelled: () -> Boolean): JsonObject {
        val solutions = solvePrefixItems(task.items, deadlineNanos, cancelled)
        return buildJsonObject { put("solutions", JsonArray(solutions.map { JsonPrimitive(it) })) }
    }

    private fun solvePrefixItems(
        items: List<PrefixItem>,
        deadlineNanos: Long,
        cancelled: () -> Boolean,
    ): List<Long> {
        val digest = MessageDigest.getInstance("SHA-256")
        val solutions = ArrayList<Long>(items.size)
        var hashes = 0L
        for (item in items) {
            var solution: Long? = null
            var nonce = 0L
            while (nonce < item.maxNonce) {
                hashes += 1L
                if (hashes > MAX_HASHES) throw PowException(MSG_UNSOLVED, CODE_UNSOLVED)
                if (hashes % 4096L == 1L) checkBudget(deadlineNanos, cancelled)
                digest.update(item.prefix)
                digest.update(nonce.toString().toByteArray(Charsets.US_ASCII))
                val output = digest.digest()
                var matched = true
                for (index in item.target.indices) {
                    val actual = if (index % 2 == 0) {
                        (output[index / 2].toInt() shr 4) and 0x0F
                    } else {
                        output[index / 2].toInt() and 0x0F
                    }
                    if (actual != item.target[index]) {
                        matched = false
                        break
                    }
                }
                if (matched) {
                    solution = nonce
                    break
                }
                nonce += 1L
            }
            solutions += solution ?: throw PowException(MSG_UNSOLVED, CODE_UNSOLVED)
        }
        checkBudget(deadlineNanos, cancelled)
        return solutions
    }

    private fun solveKeccak(
        task: PowTask.Keccak,
        deadlineNanos: Long,
        cancelled: () -> Boolean,
    ): JsonObject {
        if (task.maxAnswer == 0L || task.maxAnswer > MAX_DIFFICULTY) {
            badParams("max_answer 超出允许范围")
        }
        val prefixBytes = task.prefix.toByteArray(Charsets.UTF_8)
        val answer = solveKeccakItems(prefixBytes, task.expected, task.maxAnswer, deadlineNanos, cancelled)
        return buildJsonObject { put("answer", JsonPrimitive(answer)) }
    }

    private fun solveKeccakItems(
        prefixBytes: ByteArray,
        expected: ByteArray,
        maxAnswer: Long,
        deadlineNanos: Long,
        cancelled: () -> Boolean,
    ): Long {
        for (answer in 0L..maxAnswer) {
            if (answer % CHECK_INTERVAL == 0L) checkBudget(deadlineNanos, cancelled)
            val nonceBytes = answer.toString().toByteArray(Charsets.US_ASCII)
            val candidate = ByteArray(prefixBytes.size + nonceBytes.size)
            prefixBytes.copyInto(candidate)
            nonceBytes.copyInto(candidate, prefixBytes.size)
            if (keccak23Hash(candidate).contentEquals(expected)) {
                checkBudget(deadlineNanos, cancelled)
                return answer
            }
        }
        throw PowException(MSG_UNSOLVED, CODE_UNSOLVED)
    }

    internal fun keccak23Hash(data: ByteArray): ByteArray {
        val state = LongArray(25)
        val rate = 136
        var offset = 0
        while (offset + rate <= data.size) {
            for (index in 0 until rate / 8) {
                state[index] = state[index] xor data.leLong(offset + index * 8)
            }
            keccakF23(state)
            offset += rate
        }
        val remainder = data.size - offset
        val last = ByteArray(rate)
        System.arraycopy(data, offset, last, 0, remainder)
        last[remainder] = 0x06
        last[rate - 1] = (last[rate - 1].toInt() xor 0x80).toByte()
        for (index in 0 until rate / 8) {
            state[index] = state[index] xor last.leLong(index * 8)
        }
        keccakF23(state)
        val output = ByteArray(32)
        for (index in 0 until 4) {
            writeLeLong(output, index * 8, state[index])
        }
        return output
    }

    private fun keccakF23(state: LongArray) {
        val columnParity = LongArray(5)
        val theta = LongArray(5)
        val rotated = LongArray(25)
        for (round in 1 until KECCAK_ROUND.size) {
            for (x in 0 until 5) {
                var parity = 0L
                for (y in 0 until 5) {
                    parity = parity xor state[x + 5 * y]
                }
                columnParity[x] = parity
            }
            for (x in 0 until 5) {
                theta[x] = columnParity[(x + 4) % 5] xor java.lang.Long.rotateLeft(columnParity[(x + 1) % 5], 1)
                for (y in 0 until 5) {
                    state[x + 5 * y] = state[x + 5 * y] xor theta[x]
                }
            }
            for (x in 0 until 5) {
                for (y in 0 until 5) {
                    rotated[y + 5 * ((2 * x + 3 * y) % 5)] =
                        java.lang.Long.rotateLeft(state[x + 5 * y], KECCAK_ROTATION[x][y])
                }
            }
            for (x in 0 until 5) {
                for (y in 0 until 5) {
                    state[x + 5 * y] = rotated[x + 5 * y] xor
                        (rotated[((x + 1) % 5) + 5 * y].inv() and rotated[((x + 2) % 5) + 5 * y])
                }
            }
            state[0] = state[0] xor KECCAK_ROUND[round]
        }
    }

    internal fun prng(seed: String, size: Int): String {
        var state = 2_166_136_261L
        for (byte in seed.toByteArray(Charsets.UTF_8)) {
            state = ((state xor (byte.toLong() and 0xFFL)) * 16_777_619L) and 0xFFFFFFFFL
        }
        val output = StringBuilder()
        while (output.length < size) {
            state = (state xor (state shl 13)) and 0xFFFFFFFFL
            state = state xor (state ushr 17)
            state = (state xor (state shl 5)) and 0xFFFFFFFFL
            output.append(state.toString(16).padStart(8, '0'))
        }
        return output.substring(0, size)
    }
}
