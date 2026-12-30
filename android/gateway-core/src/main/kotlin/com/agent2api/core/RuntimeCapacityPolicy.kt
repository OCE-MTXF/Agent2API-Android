package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Pure port of upstream Agent2API v3.7.6 runtime capacity and admission rules.
// No HTTP, no persistence, no threads, no timers. All state transitions are explicit.

enum class CapacityMode {
    AUTO,
    MANUAL,
}

enum class CapacityClass {
    CONVERSATION,
    INTERACTIVE,
    BACKGROUND,
    IMAGE,
    NETWORK,
    REQUEST,
    IMAGE_REQUEST;

    val index: Int
        get() = when (this) {
            CONVERSATION -> 0
            INTERACTIVE -> 1
            BACKGROUND -> 2
            IMAGE -> 3
            NETWORK -> 4
            REQUEST -> 5
            IMAGE_REQUEST -> 6
        }

    companion object {
        const val COUNT: Int = 7
    }
}

enum class RejectReason {
    MEMORY_PRESSURE,
    MEMORY_CEILING,
    CPU_PRESSURE,
    CONCURRENCY_LIMIT,
    PROVIDER_LIMIT,
    QUEUE_FULL,
    QUEUE_MEMORY_FULL,
    PLUGIN_SLOT_LIMIT,
    QUEUE_TIMEOUT;

    val index: Int
        get() = when (this) {
            MEMORY_PRESSURE -> 0
            MEMORY_CEILING -> 1
            CPU_PRESSURE -> 2
            CONCURRENCY_LIMIT -> 3
            PROVIDER_LIMIT -> 4
            QUEUE_FULL -> 5
            QUEUE_MEMORY_FULL -> 6
            PLUGIN_SLOT_LIMIT -> 7
            QUEUE_TIMEOUT -> 8
        }

    fun code(): String = when (this) {
        MEMORY_PRESSURE -> "memory_pressure"
        MEMORY_CEILING -> "memory_ceiling"
        CPU_PRESSURE -> "cpu_pressure"
        CONCURRENCY_LIMIT -> "concurrency_limit"
        PROVIDER_LIMIT -> "provider_limit"
        QUEUE_FULL -> "queue_full"
        QUEUE_MEMORY_FULL -> "queue_memory_full"
        PLUGIN_SLOT_LIMIT -> "plugin_slot_limit"
        QUEUE_TIMEOUT -> "queue_timeout"
    }

    fun label(): String = when (this) {
        MEMORY_PRESSURE -> "系统内存压力过大"
        MEMORY_CEILING -> "进程或容器内存已达上限"
        CPU_PRESSURE -> "系统CPU负载过高"
        CONCURRENCY_LIMIT -> "并发数已达上限"
        PROVIDER_LIMIT -> "提供商并发已达上限"
        QUEUE_FULL -> "排队请求数已达上限"
        QUEUE_MEMORY_FULL -> "排队内存预算已达上限"
        PLUGIN_SLOT_LIMIT -> "插件执行槽位已满"
        QUEUE_TIMEOUT -> "容量排队等待超时"
    }

    fun clientMessage(capacityClass: CapacityClass): String = when (this) {
        MEMORY_PRESSURE -> "系统内存压力过大，暂缓接收后台或图片任务，请稍后重试"
        MEMORY_CEILING -> "网关进程或容器内存占用已接近上限，排队等待已结束，请稍后重试"
        CPU_PRESSURE -> "系统 CPU 负载过高，暂缓接收后台或图片任务，请稍后重试"
        CONCURRENCY_LIMIT -> {
            if (capacityClass == CapacityClass.REQUEST || capacityClass == CapacityClass.IMAGE_REQUEST) {
                "网关并发请求数已满，排队等待已结束，请稍后重试"
            } else {
                "插件运行并发数已满，排队等待已结束，请稍后重试"
            }
        }
        PROVIDER_LIMIT -> "当前提供商并发数已达上限，排队等待已结束，请稍后重试"
        QUEUE_FULL -> "网关排队请求数已达上限，请稍后重试"
        QUEUE_MEMORY_FULL -> "网关排队内存预算已达上限，请稍后重试"
        PLUGIN_SLOT_LIMIT -> "当前插件并发执行槽位已满，排队等待已结束，请稍后重试"
        QUEUE_TIMEOUT -> "运行容量排队等待超时，请稍后重试"
    }

    fun retryAfterSeconds(): Long = when (this) {
        MEMORY_PRESSURE, MEMORY_CEILING, CPU_PRESSURE, QUEUE_FULL, QUEUE_MEMORY_FULL -> 2L
        CONCURRENCY_LIMIT, PROVIDER_LIMIT, PLUGIN_SLOT_LIMIT, QUEUE_TIMEOUT -> 1L
    }

    companion object {
        val ALL: List<RejectReason> = listOf(
            MEMORY_PRESSURE,
            MEMORY_CEILING,
            CPU_PRESSURE,
            CONCURRENCY_LIMIT,
            PROVIDER_LIMIT,
            QUEUE_FULL,
            QUEUE_MEMORY_FULL,
            PLUGIN_SLOT_LIMIT,
            QUEUE_TIMEOUT,
        )
    }
}

data class CapacitySettings(
    val mode: CapacityMode = CapacityMode.AUTO,
    val maxConversations: Int = 1024,
    val maxInteractive: Int = 64,
    val maxBackground: Int = 32,
    val backgroundPerProvider: Int = 8,
    val maxImages: Int = 16,
    val maxConnections: Int = 4096,
    val memoryMib: Int = 0,
    val queueRequests: Int = 2048,
    val queueMemoryMib: Int = 512,
    val queueWaitSeconds: Long = 10L,
    val providerLimits: Map<String, Int> = emptyMap(),
) {
    fun validate(): String? {
        rangeError("对话并发", maxConversations, 1, RuntimeCapacityPolicy.MAX_EXECUTIONS)?.let { return it }
        rangeError("交互并发", maxInteractive, 4, 256)?.let { return it }
        rangeError("后台并发", maxBackground, 1, 256)?.let { return it }
        rangeError("单提供商后台并发", backgroundPerProvider, 1, 64)?.let { return it }
        rangeError("图片并发", maxImages, 1, 128)?.let { return it }
        rangeError("网络连接", maxConnections, 64, 32768)?.let { return it }
        rangeError("排队请求", queueRequests, 1, 16384)?.let { return it }
        rangeError("排队内存", queueMemoryMib, 8, 4096)?.let { return it }
        if (memoryMib != 0 && (memoryMib < 128 || memoryMib > 262144)) {
            return "运行内存必须为自动，或在 128～262144 MiB 之间"
        }
        if (queueWaitSeconds < 1L || queueWaitSeconds > 120L) {
            return "排队等待必须在 1～120 秒之间"
        }
        if (providerLimits.size > 256) return "提供商并发设置无效"
        for ((id, limit) in providerLimits) {
            val bytes = id.toByteArray(Charsets.UTF_8).size
            if (id.isEmpty() || bytes > 128 || id.any { it.isISOControl() } || limit < 1 || limit > RuntimeCapacityPolicy.MAX_EXECUTIONS) {
                return "提供商并发设置无效"
            }
        }
        return null
    }
}

data class CapacityResources(
    val totalBytes: Long = 1024L * 1024L * 1024L,
    val availableBytes: Long = 512L * 1024L * 1024L,
    val processBytes: Long = 0L,
    val containerBytes: Long? = null,
    val cpuPercent: Double = 0.0,
    val cores: Int = 1,
    val connectionCeiling: Int = 32768,
    val osPressureLevel: Int? = null,
    val commitTotalBytes: Long? = null,
    val commitLimitBytes: Long? = null,
    val commitAvailableBytes: Long? = null,
) {
    companion object {
        // Platform sampling (sysinfo, Mach, Windows GlobalMemoryStatusEx, cgroups) is omitted.
        fun fallback(cores: Int = 1, connectionCeiling: Int = 32768): CapacityResources = CapacityResources(
            totalBytes = 1024L * 1024L * 1024L,
            availableBytes = 512L * 1024L * 1024L,
            processBytes = 0L,
            cores = maxOf(cores, 1),
            connectionCeiling = connectionCeiling,
        )
    }
}

data class CapacityLimits(
    val conversations: Int,
    val interactive: Int,
    val background: Int,
    val backgroundPerProvider: Int,
    val images: Int,
    val connections: Int,
    val memoryBytes: Long,
    val queueRequests: Int,
    val queueBytes: Long,
    val queueWaitSeconds: Long,
    val cpuPressure: Boolean,
    val memoryPressure: Boolean,
    val virtualMemoryPressure: Boolean,
    val memoryCeiling: Boolean,
) {
    fun forClass(capacityClass: CapacityClass): Int = when (capacityClass) {
        CapacityClass.CONVERSATION, CapacityClass.REQUEST -> conversations
        CapacityClass.INTERACTIVE -> interactive
        CapacityClass.BACKGROUND -> background
        CapacityClass.IMAGE, CapacityClass.IMAGE_REQUEST -> images
        CapacityClass.NETWORK -> connections
    }
}

data class ActiveWorkCounts(
    val requests: Int,
    val connections: Int,
    val plugins: Int,
) {
    fun total(): Int = satAddInt(satAddInt(requests, connections), plugins)
}

data class CapacityUsage(
    val conversations: Int,
    val interactive: Int,
    val background: Int,
    val images: Int,
    val connections: Int,
    val memoryBytes: Long,
    val queued: Int,
    val queueBytes: Long,
    val requests: Int,
    val imageRequests: Int,
)

data class ClassifiedBusyMessage(
    val message: String,
    val reasonCode: String,
    val retryAfterSeconds: Long,
)

data class CapacityWireError(
    val message: String,
    val code: String,
)

internal data class ScopedKey(
    val classIndex: Int,
    val name: String,
)

class CapacityWaiter internal constructor(
    val id: Long,
    val capacityClass: CapacityClass,
    val provider: String,
    val caller: String,
    val bytes: Long,
    val deadlineMillis: Long,
    val startedMillis: Long,
) {
    var lastReason: RejectReason? = null
        internal set

    override fun toString(): String {
        return "CapacityWaiter(id=$id, class=$capacityClass, provider=$provider, caller=$caller, bytes=$bytes)"
    }
}

class CapacityTicket internal constructor(
    internal val state: CapacityState,
    val capacityClass: CapacityClass,
    val provider: String,
    val caller: String,
) {
    private var released = false

    val isReleased: Boolean
        get() = released

    fun release() {
        if (released) return
        released = true
        RuntimeCapacityPolicy.releaseTicket(this)
    }

    override fun toString(): String {
        return "CapacityTicket(class=$capacityClass, provider=$provider, caller=$caller, released=$released)"
    }
}

class CapacityState {
    internal val active: IntArray = IntArray(CapacityClass.COUNT)
    internal var memory: Long = 0L
    internal val waiters: MutableList<CapacityWaiter> = mutableListOf()
    internal var queueBytesTotal: Long = 0L
    internal var rejectedTotal: Long = 0L
    internal val reasonCounts: LongArray = LongArray(RejectReason.ALL.size)
    internal var sequenceCounter: Long = 0L
    internal val providers: MutableMap<ScopedKey, Int> = mutableMapOf()
    internal val callers: MutableMap<ScopedKey, Int> = mutableMapOf()

    fun activeCount(capacityClass: CapacityClass): Int = active[capacityClass.index]

    val memoryBytes: Long
        get() = memory

    val queued: Int
        get() = waiters.size

    val queueBytes: Long
        get() = queueBytesTotal

    val rejected: Long
        get() = rejectedTotal

    val sequence: Long
        get() = sequenceCounter

    fun rejectCount(reason: RejectReason): Long = reasonCounts[reason.index]

    fun providerCount(capacityClass: CapacityClass, provider: String): Int =
        providers[ScopedKey(capacityClass.index, provider)] ?: 0

    fun callerCount(capacityClass: CapacityClass, caller: String): Int =
        callers[ScopedKey(capacityClass.index, caller)] ?: 0

    fun waitersSnapshot(): List<CapacityWaiter> = waiters.toList()
}

data class CapacityRejection(
    val reason: RejectReason,
    val capacityClass: CapacityClass,
    val waitedMillis: Long,
    val active: Int,
    val limit: Int,
    val queued: Int,
    val queueLimit: Int,
    val queueBytes: Long,
    val queueBytesLimit: Long,
    val availableBytes: Long,
    val totalBytes: Long,
    val usedBytes: Long,
    val osPressureLevel: Int?,
    val commitAvailableBytes: Long?,
    val commitLimitBytes: Long?,
) {
    fun message(): String = reason.clientMessage(capacityClass)

    fun retryAfterSeconds(): Long = reason.retryAfterSeconds()

    fun describe(): String {
        val text = StringBuilder()
        text.append("原因=").append(reason.label()).append("(").append(reason.code()).append(")")
        text.append(" 等待=").append(waitedMillis).append("ms")
        text.append(" 并发=").append(active).append("/").append(limit)
        text.append(" 排队=").append(queued).append("/").append(queueLimit)
        text.append(" 排队内存=").append(RuntimeCapacityPolicy.bytesToMib(queueBytes))
        text.append("/").append(RuntimeCapacityPolicy.bytesToMib(queueBytesLimit)).append("MiB")
        text.append(" 内存占用=").append(RuntimeCapacityPolicy.bytesToMib(usedBytes))
        text.append("/").append(RuntimeCapacityPolicy.bytesToMib(totalBytes)).append("MiB")
        text.append(" 可用=").append(RuntimeCapacityPolicy.bytesToMib(availableBytes)).append("MiB")
        if (osPressureLevel != null) {
            text.append(" 内核压力=").append(osPressureLevel)
        }
        if (commitAvailableBytes != null && commitLimitBytes != null) {
            text.append(" 虚拟内存可用=").append(RuntimeCapacityPolicy.bytesToMib(commitAvailableBytes))
            text.append("/").append(RuntimeCapacityPolicy.bytesToMib(commitLimitBytes)).append("MiB")
        }
        return text.toString()
    }

    fun toWireError(): CapacityWireError = CapacityWireError(message(), "plugin_busy")
}

sealed interface TryAcquireResult {
    data class Admitted(val ticket: CapacityTicket) : TryAcquireResult

    data class Rejected(val rejection: CapacityRejection) : TryAcquireResult {
        fun wireError(): CapacityWireError = rejection.toWireError()
    }
}

sealed interface AcquireStep {
    data class Admitted(val ticket: CapacityTicket) : AcquireStep

    data class Queued(
        val waiter: CapacityWaiter,
        val lastReason: RejectReason?,
    ) : AcquireStep

    data class Rejected(val rejection: CapacityRejection) : AcquireStep

    data object Cancelled : AcquireStep
}

sealed interface WaiterPollResult {
    data object Waiting : WaiterPollResult

    data class Admitted(val ticket: CapacityTicket) : WaiterPollResult

    data class Rejected(val rejection: CapacityRejection) : WaiterPollResult

    data object Cancelled : WaiterPollResult
}

class MemoryBudget(
    private val state: CapacityState,
) {
    var bytes: Long = 0L
        private set

    fun grow(additional: Long, limits: CapacityLimits): CapacityWireError? {
        val next = satAddLong(state.memory, additional)
        if (next > limits.memoryBytes) return RuntimeCapacityPolicy.exhausted()
        state.memory = next
        bytes = satAddLong(bytes, additional)
        return null
    }

    fun resize(newBytes: Long, limits: CapacityLimits): CapacityWireError? {
        val total = satAddLong(satSubLong(state.memory, bytes), newBytes)
        val reserved = minOf(limits.memoryBytes / 16L, 64L * RuntimeCapacityPolicy.MIB)
        if (newBytes > bytes && total > satSubLong(limits.memoryBytes, reserved)) {
            return RuntimeCapacityPolicy.exhausted()
        }
        state.memory = total
        bytes = newBytes
        return null
    }

    fun shrink(amount: Long) {
        val removed = minOf(amount.coerceAtLeast(0L), bytes)
        bytes -= removed
        state.memory = satSubLong(state.memory, removed)
    }

    fun release() {
        state.memory = satSubLong(state.memory, bytes)
        bytes = 0L
    }
}

class Allocation private constructor(
    private val budget: MemoryBudget,
) {
    fun bytes(): Long = budget.bytes

    fun shrinkTo(newBytes: Long) {
        budget.shrink(budget.bytes - newBytes)
    }

    fun release() {
        budget.release()
    }

    companion object {
        fun create(state: CapacityState, bytes: Long, limits: CapacityLimits): Allocation? {
            val budget = MemoryBudget(state)
            if (budget.grow(bytes, limits) != null) {
                budget.release()
                return null
            }
            return Allocation(budget)
        }
    }
}

object RuntimeCapacityPolicy {
    const val MIB: Long = 1024L * 1024L
    const val MAX_EXECUTIONS: Int = 4096
    const val POOL_EXECUTIONS: Int = MAX_EXECUTIONS + 256 + 256 + 128
    const val COMMIT_LOW_MIN_BYTES: Long = 256L * MIB
    const val COMMIT_LOW_MAX_BYTES: Long = 2048L * MIB
    const val LOW_MEMORY_WARN_INTERVAL_MILLIS: Long = 300_000L
    const val QUEUE_POLL_INTERVAL_MILLIS: Long = 250L
    const val DEFAULT_CALLER: String = "internal"
    const val CPU_PRESSURE_PERCENT: Double = 90.0
    const val BUSY_CODE: String = "plugin_busy"
    const val CANCELLED_CODE: String = "ABORTED"
    const val RESOURCE_LIMIT_CODE: String = "plugin_resource_limit"

    fun retryAfterSeconds(): Long = 1L

    fun bytesToMib(bytes: Long): Long = bytes / MIB

    fun exhausted(): CapacityWireError = CapacityWireError("运行内存预算不足，未继续分配资源", RESOURCE_LIMIT_CODE)

    fun cancelledWireError(): CapacityWireError = CapacityWireError("容量等待已取消", CANCELLED_CODE)

    fun virtualMemoryThreshold(limitBytes: Long): Long {
        if (limitBytes < COMMIT_LOW_MIN_BYTES) return maxOf(limitBytes / 10L, 1L)
        return (limitBytes / 10L).coerceIn(COMMIT_LOW_MIN_BYTES, COMMIT_LOW_MAX_BYTES)
    }

    fun virtualMemoryPressure(resources: CapacityResources): Boolean {
        val limit = resources.commitLimitBytes ?: return false
        val available = resources.commitAvailableBytes ?: return false
        if (limit <= 0L) return false
        return available < virtualMemoryThreshold(limit)
    }

    fun effective(settings: CapacitySettings, resources: CapacityResources): CapacityLimits {
        val automatic = settings.mode == CapacityMode.AUTO
        val autoMemory = resources.totalBytes / 2L
        val memoryBytes = if (settings.memoryMib == 0) {
            maxOf(autoMemory, 16L * MIB)
        } else {
            val overrideBytes = satMulLong(settings.memoryMib.toLong(), MIB)
            val ceiling = satMulLong(resources.totalBytes, 3L) / 4L
            maxOf(minOf(overrideBytes, ceiling), 16L * MIB)
        }
        val processCeiling = satMulLong(resources.totalBytes, 9L) / 10L
        val usedOverall = resources.containerBytes ?: resources.processBytes
        val memoryCeiling = usedOverall >= processCeiling
        val virtualMemoryPressure = virtualMemoryPressure(resources)
        val hostMemoryPressure = (resources.osPressureLevel?.let { it >= 4 } == true) || virtualMemoryPressure
        val memoryPressure = hostMemoryPressure || memoryCeiling
        val cpuPressure = resources.cpuPercent >= CPU_PRESSURE_PERCENT

        val conversations = if (automatic) {
            minOf(settings.maxConversations.toLong(), maxOf(memoryBytes / (4L * MIB), 8L)).toInt()
        } else {
            settings.maxConversations
        }
        val background = if (cpuPressure || memoryPressure) {
            0
        } else if (automatic) {
            minOf(settings.maxBackground.toLong(), maxOf(satMulInt(resources.cores, 4).toLong(), 2L)).toInt()
        } else {
            settings.maxBackground
        }
        val images = if (cpuPressure || memoryPressure) {
            0
        } else if (automatic) {
            minOf(settings.maxImages.toLong(), maxOf(memoryBytes / (64L * MIB), 1L)).toInt()
        } else {
            settings.maxImages
        }
        val queueBytes = maxOf(minOf(satMulLong(settings.queueMemoryMib.toLong(), MIB), memoryBytes / 4L), 8L * MIB)

        return CapacityLimits(
            conversations = conversations,
            interactive = settings.maxInteractive,
            background = background,
            backgroundPerProvider = settings.backgroundPerProvider,
            images = images,
            connections = minOf(settings.maxConnections, resources.connectionCeiling),
            memoryBytes = memoryBytes,
            queueRequests = settings.queueRequests,
            queueBytes = queueBytes,
            queueWaitSeconds = settings.queueWaitSeconds,
            cpuPressure = cpuPressure,
            memoryPressure = memoryPressure,
            virtualMemoryPressure = virtualMemoryPressure,
            memoryCeiling = memoryCeiling,
        )
    }

    fun lowMemoryBlockReason(limits: CapacityLimits, resources: CapacityResources): String? {
        if (limits.virtualMemoryPressure) {
            val available = resources.commitAvailableBytes
            val limit = resources.commitLimitBytes
            if (available != null && limit != null) {
                return "系统虚拟内存（提交内存）不足（剩余 ${bytesToMib(available)} MiB / 上限 ${bytesToMib(limit)} MiB），已暂停新启动脚本插件；请关闭部分高内存程序或调大 Windows 页面文件后再试"
            }
        }
        if (limits.memoryCeiling) {
            val used = resources.containerBytes ?: resources.processBytes
            return "当前进程内存占用过高（${bytesToMib(used)} MiB / ${bytesToMib(resources.totalBytes)} MiB），已暂停新启动脚本插件以防崩溃"
        }
        if (limits.memoryPressure) return "系统内存压力过高，已暂停新启动脚本插件以防崩溃"
        return null
    }

    fun shouldWarnLowMemory(lastWarnAtMillis: Long?, nowMillis: Long): Boolean {
        if (lastWarnAtMillis == null) return true
        val elapsed = if (nowMillis >= lastWarnAtMillis) nowMillis - lastWarnAtMillis else 0L
        return elapsed >= LOW_MEMORY_WARN_INTERVAL_MILLIS
    }

    fun valueBytes(value: JsonElement?): Long = when (value) {
        null -> 32L
        is JsonPrimitive -> if (value is JsonNull || !value.isString) 32L else satAddLong(satMulLong(value.content.toByteArray(Charsets.UTF_8).size.toLong(), 2L), 64L)
        is JsonArray -> value.fold(64L) { total, item -> satAddLong(total, valueBytes(item)) }
        is JsonObject -> value.entries.fold(64L) { total, entry ->
            satAddLong(total, satAddLong(entry.key.toByteArray(Charsets.UTF_8).size.toLong(), satAddLong(64L, valueBytes(entry.value))))
        }
        else -> 32L
    }

    fun classifyBusyMessage(message: String): ClassifiedBusyMessage {
        for (reason in RejectReason.ALL) {
            for (capacityClass in listOf(CapacityClass.CONVERSATION, CapacityClass.REQUEST)) {
                if (message == reason.clientMessage(capacityClass)) {
                    return ClassifiedBusyMessage(message, reason.code(), reason.retryAfterSeconds())
                }
            }
        }
        if (message == "当前账号还有其他操作，等待账号锁超时，请稍后重试") {
            return ClassifiedBusyMessage(message, "account_lock", 1L)
        }
        return ClassifiedBusyMessage("插件正在处理其他操作，等待超时，请稍后重试", "plugin_busy", 1L)
    }

    fun isGeminiRequest(method: String, path: String): Boolean {
        if (method != "POST" || !path.startsWith("/v1beta/models/")) return false
        val suffixes = listOf(
            ":generateContent",
            ":streamGenerateContent",
            ":countTokens",
            "%3AgenerateContent",
            "%3agenerateContent",
            "%3AstreamGenerateContent",
            "%3astreamGenerateContent",
            "%3AcountTokens",
            "%3acountTokens",
        )
        return suffixes.any { path.endsWith(it) }
    }

    fun admissionClass(method: String, path: String): CapacityClass? {
        if (method == "GET" && path == "/v1/responses") return null
        if (isGeminiRequest(method, path)) return CapacityClass.REQUEST
        return when (path) {
            "/v1/chat/completions",
            "/v1/responses",
            "/v1/messages",
            "/claude-desktop/v1/messages",
            "/v1/messages/count_tokens",
            "/claude-desktop/v1/messages/count_tokens",
            "/skill/web-search/search",
            "/skill/web-search/fetch",
            "/api/web-search/search",
            "/api/web-search/fetch",
            "/mcp/web-search",
            -> CapacityClass.REQUEST
            "/v1/images/generations",
            "/v1/images/edits",
            -> CapacityClass.IMAGE_REQUEST
            else -> null
        }
    }

    fun estimatedRequestBytes(bodyBytes: Long): Long = maxOf(bodyBytes, 64L * 1024L)

    fun bodyReservation(bodyBytes: Long): Long = satMulLong(bodyBytes, 4L)

    fun deadlineFrom(nowMillis: Long, queueWaitSeconds: Long): Long =
        satAddLong(nowMillis, satMulLong(maxOf(queueWaitSeconds, 0L), 1000L))

    fun newDeadline(nowMillis: Long, limits: CapacityLimits): Long = deadlineFrom(nowMillis, limits.queueWaitSeconds)

    fun blockReason(
        state: CapacityState,
        capacityClass: CapacityClass,
        provider: String,
        limits: CapacityLimits,
        providerLimits: Map<String, Int> = emptyMap(),
    ): RejectReason? {
        val memoryBlockedClass = when (capacityClass) {
            CapacityClass.CONVERSATION, CapacityClass.IMAGE, CapacityClass.BACKGROUND, CapacityClass.REQUEST, CapacityClass.IMAGE_REQUEST -> true
            else -> false
        }
        if (limits.memoryCeiling && memoryBlockedClass) return RejectReason.MEMORY_CEILING
        val pressureClass = when (capacityClass) {
            CapacityClass.IMAGE, CapacityClass.BACKGROUND, CapacityClass.IMAGE_REQUEST -> true
            else -> false
        }
        if (limits.memoryPressure && pressureClass && limits.forClass(capacityClass) == 0) return RejectReason.MEMORY_PRESSURE
        if (limits.cpuPressure && pressureClass && limits.forClass(capacityClass) == 0) return RejectReason.CPU_PRESSURE
        val index = capacityClass.index
        if (state.active[index] >= limits.forClass(capacityClass)) return RejectReason.CONCURRENCY_LIMIT
        val count = state.providers[ScopedKey(index, provider)] ?: 0
        if (capacityClass == CapacityClass.BACKGROUND && count >= limits.backgroundPerProvider) {
            return RejectReason.PROVIDER_LIMIT
        }
        if (capacityClass == CapacityClass.CONVERSATION || capacityClass == CapacityClass.IMAGE) {
            val configured = providerLimits[provider]
            if (configured != null && count >= configured) return RejectReason.PROVIDER_LIMIT
        }
        return null
    }

    fun selectedWaiterId(
        state: CapacityState,
        capacityClass: CapacityClass,
        limits: CapacityLimits,
        nowMillis: Long,
        providerLimits: Map<String, Int> = emptyMap(),
    ): Long? {
        var best: CapacityWaiter? = null
        var bestCallerCount = 0
        for (waiter in state.waiters) {
            if (waiter.capacityClass != capacityClass) continue
            if (waiter.deadlineMillis <= nowMillis) continue
            if (blockReason(state, capacityClass, waiter.provider, limits, providerLimits) != null) continue
            val callerCount = state.callers[ScopedKey(capacityClass.index, waiter.caller)] ?: 0
            val currentBest = best
            if (currentBest == null || callerCount < bestCallerCount || (callerCount == bestCallerCount && waiter.id < currentBest.id)) {
                best = waiter
                bestCallerCount = callerCount
            }
        }
        return best?.id
    }

    fun tryAcquire(
        state: CapacityState,
        capacityClass: CapacityClass,
        provider: String,
        limits: CapacityLimits,
        resources: CapacityResources,
        caller: String = DEFAULT_CALLER,
        providerLimits: Map<String, Int> = emptyMap(),
    ): TryAcquireResult {
        val reason = blockReason(state, capacityClass, provider, limits, providerLimits)
        if (reason != null) {
            val rejection = recordRejection(state, reason, capacityClass, 0L, limits, resources)
            return TryAcquireResult.Rejected(rejection)
        }
        return TryAcquireResult.Admitted(enter(state, capacityClass, provider, caller))
    }

    fun startAcquire(
        state: CapacityState,
        capacityClass: CapacityClass,
        provider: String,
        caller: String,
        bytes: Long,
        nowMillis: Long,
        deadlineMillis: Long,
        cancelled: Boolean,
        limits: CapacityLimits,
        resources: CapacityResources,
        providerLimits: Map<String, Int> = emptyMap(),
    ): AcquireStep {
        if (cancelled) return AcquireStep.Cancelled
        if (nowMillis >= deadlineMillis) {
            val reason = blockReason(state, capacityClass, provider, limits, providerLimits) ?: RejectReason.QUEUE_TIMEOUT
            return AcquireStep.Rejected(recordRejection(state, reason, capacityClass, 0L, limits, resources))
        }
        if (cancelled) return AcquireStep.Cancelled
        val blocked = blockReason(state, capacityClass, provider, limits, providerLimits)
        if (blocked == null && selectedWaiterId(state, capacityClass, limits, nowMillis, providerLimits) == null) {
            return AcquireStep.Admitted(enter(state, capacityClass, provider, caller))
        }
        val reservation = queueReservation(bytes, provider, caller)
        val queueReason = when {
            state.waiters.size >= limits.queueRequests -> RejectReason.QUEUE_FULL
            satAddLong(state.queueBytesTotal, reservation) > limits.queueBytes -> RejectReason.QUEUE_MEMORY_FULL
            else -> null
        }
        if (queueReason != null) {
            return AcquireStep.Rejected(recordRejection(state, queueReason, capacityClass, 0L, limits, resources))
        }
        state.sequenceCounter = state.sequenceCounter + 1L
        val id = state.sequenceCounter
        val waiter = CapacityWaiter(
            id = id,
            capacityClass = capacityClass,
            provider = provider,
            caller = caller,
            bytes = reservation,
            deadlineMillis = deadlineMillis,
            startedMillis = nowMillis,
        )
        waiter.lastReason = blocked
        state.waiters.add(waiter)
        state.queueBytesTotal = satAddLong(state.queueBytesTotal, reservation)
        return AcquireStep.Queued(waiter, blocked)
    }

    fun pollWaiter(
        state: CapacityState,
        waiterId: Long,
        nowMillis: Long,
        cancelled: Boolean,
        limits: CapacityLimits,
        resources: CapacityResources,
        providerLimits: Map<String, Int> = emptyMap(),
    ): WaiterPollResult {
        val index = state.waiters.indexOfFirst { it.id == waiterId }
        if (index < 0) return WaiterPollResult.Cancelled
        val waiter = state.waiters[index]
        val blocked = blockReason(state, waiter.capacityClass, waiter.provider, limits, providerLimits)
        if (blocked != null) waiter.lastReason = blocked
        if (nowMillis >= waiter.deadlineMillis) {
            val reason = blocked ?: waiter.lastReason ?: RejectReason.QUEUE_TIMEOUT
            val rejection = recordRejection(
                state,
                reason,
                waiter.capacityClass,
                nowMillis - waiter.startedMillis,
                limits,
                resources,
            )
            state.waiters.removeAt(index)
            state.queueBytesTotal = satSubLong(state.queueBytesTotal, waiter.bytes)
            return WaiterPollResult.Rejected(rejection)
        }
        if (!cancelled && selectedWaiterId(state, waiter.capacityClass, limits, nowMillis, providerLimits) == waiterId) {
            state.waiters.removeAt(index)
            state.queueBytesTotal = satSubLong(state.queueBytesTotal, waiter.bytes)
            return WaiterPollResult.Admitted(enter(state, waiter.capacityClass, waiter.provider, waiter.caller))
        }
        if (cancelled) {
            state.waiters.removeAt(index)
            state.queueBytesTotal = satSubLong(state.queueBytesTotal, waiter.bytes)
            return WaiterPollResult.Cancelled
        }
        return WaiterPollResult.Waiting
    }

    fun abandonWaiter(state: CapacityState, waiterId: Long): Boolean {
        val index = state.waiters.indexOfFirst { it.id == waiterId }
        if (index < 0) return false
        val waiter = state.waiters.removeAt(index)
        state.queueBytesTotal = satSubLong(state.queueBytesTotal, waiter.bytes)
        return true
    }

    fun releaseTicket(ticket: CapacityTicket) {
        val state = ticket.state
        val index = ticket.capacityClass.index
        state.active[index] = satSubInt(state.active[index], 1)
        decrement(state.providers, ScopedKey(index, ticket.provider))
        decrement(state.callers, ScopedKey(index, ticket.caller))
    }

    fun recordRejection(
        state: CapacityState,
        reason: RejectReason,
        capacityClass: CapacityClass,
        waitedMillis: Long,
        limits: CapacityLimits,
        resources: CapacityResources,
    ): CapacityRejection {
        state.rejectedTotal = satAddLong(state.rejectedTotal, 1L)
        state.reasonCounts[reason.index] = satAddLong(state.reasonCounts[reason.index], 1L)
        return CapacityRejection(
            reason = reason,
            capacityClass = capacityClass,
            waitedMillis = waitedMillis.coerceAtLeast(0L),
            active = state.active[capacityClass.index],
            limit = limits.forClass(capacityClass),
            queued = state.waiters.size,
            queueLimit = limits.queueRequests,
            queueBytes = state.queueBytesTotal,
            queueBytesLimit = limits.queueBytes,
            availableBytes = resources.availableBytes,
            totalBytes = resources.totalBytes,
            usedBytes = resources.containerBytes ?: resources.processBytes,
            osPressureLevel = resources.osPressureLevel,
            commitAvailableBytes = resources.commitAvailableBytes,
            commitLimitBytes = resources.commitLimitBytes,
        )
    }

    fun recordSlotRejection(
        state: CapacityState,
        capacityClass: CapacityClass,
        waitedMillis: Long,
        limits: CapacityLimits,
        resources: CapacityResources,
    ): CapacityRejection =
        recordRejection(state, RejectReason.PLUGIN_SLOT_LIMIT, capacityClass, waitedMillis, limits, resources)

    fun usage(state: CapacityState): CapacityUsage = CapacityUsage(
        conversations = state.active[CapacityClass.CONVERSATION.index],
        interactive = state.active[CapacityClass.INTERACTIVE.index],
        background = state.active[CapacityClass.BACKGROUND.index],
        images = state.active[CapacityClass.IMAGE.index],
        connections = state.active[CapacityClass.NETWORK.index],
        memoryBytes = state.memory,
        queued = state.waiters.size,
        queueBytes = state.queueBytesTotal,
        requests = state.active[CapacityClass.REQUEST.index],
        imageRequests = state.active[CapacityClass.IMAGE_REQUEST.index],
    )

    fun activeWorkCounts(state: CapacityState): ActiveWorkCounts = ActiveWorkCounts(
        requests = satAddInt(satAddInt(state.active[CapacityClass.REQUEST.index], state.active[CapacityClass.IMAGE_REQUEST.index]), state.waiters.size),
        connections = state.active[CapacityClass.NETWORK.index],
        plugins = satAddInt(
            satAddInt(state.active[CapacityClass.CONVERSATION.index], state.active[CapacityClass.INTERACTIVE.index]),
            satAddInt(state.active[CapacityClass.BACKGROUND.index], state.active[CapacityClass.IMAGE.index]),
        ),
    )

    fun rejectCounts(state: CapacityState): Map<String, Long> {
        val result = LinkedHashMap<String, Long>(RejectReason.ALL.size)
        for (reason in RejectReason.ALL) result[reason.code()] = state.reasonCounts[reason.index]
        return result
    }

    fun rejectionCount(state: CapacityState, reason: RejectReason): Long = state.reasonCounts[reason.index]

    private fun enter(
        state: CapacityState,
        capacityClass: CapacityClass,
        provider: String,
        caller: String,
    ): CapacityTicket {
        val index = capacityClass.index
        state.active[index] = satAddInt(state.active[index], 1)
        increment(state.providers, ScopedKey(index, provider))
        increment(state.callers, ScopedKey(index, caller))
        return CapacityTicket(state, capacityClass, provider, caller)
    }

    private fun increment(table: MutableMap<ScopedKey, Int>, key: ScopedKey) {
        table[key] = satAddInt(table[key] ?: 0, 1)
    }

    private fun decrement(table: MutableMap<ScopedKey, Int>, key: ScopedKey) {
        val current = table[key] ?: return
        val next = satSubInt(current, 1)
        if (next == 0) table.remove(key) else table[key] = next
    }

    private fun queueReservation(bytes: Long, provider: String, caller: String): Long {
        val providerBytes = provider.toByteArray(Charsets.UTF_8).size.toLong()
        val callerBytes = caller.toByteArray(Charsets.UTF_8).size.toLong()
        return satAddLong(satAddLong(satAddLong(bytes, providerBytes), callerBytes), 256L)
    }
}

private fun rangeError(label: String, value: Int, min: Int, max: Int): String? {
    if (value < min || value > max) return "${label}必须在 ${min}～${max} 之间"
    return null
}

private fun satAddInt(a: Int, b: Int): Int {
    val sum = a.toLong() + b.toLong()
    return if (sum > Int.MAX_VALUE) Int.MAX_VALUE else sum.toInt()
}

private fun satSubInt(a: Int, b: Int): Int = if (b >= a) 0 else a - b

private fun satMulInt(a: Int, b: Int): Int {
    if (a <= 0 || b <= 0) return 0
    val product = a.toLong() * b.toLong()
    return if (product > Int.MAX_VALUE) Int.MAX_VALUE else product.toInt()
}

private fun satAddLong(a: Long, b: Long): Long {
    if (b > 0L && a > Long.MAX_VALUE - b) return Long.MAX_VALUE
    return a + b
}

private fun satSubLong(a: Long, b: Long): Long = if (b >= a) 0L else a - b

private fun satMulLong(a: Long, b: Long): Long {
    if (a <= 0L || b <= 0L) return 0L
    if (a > Long.MAX_VALUE / b) return Long.MAX_VALUE
    return a * b
}
