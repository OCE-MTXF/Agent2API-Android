package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val MIB = 1024L * 1024L

private fun limits(
    conversations: Int = 10,
    interactive: Int = 10,
    background: Int = 10,
    backgroundPerProvider: Int = 10,
    images: Int = 10,
    connections: Int = 100,
    memoryBytes: Long = 1024L * MIB,
    queueRequests: Int = 16,
    queueBytes: Long = 1024L * MIB,
    queueWaitSeconds: Long = 10L,
    cpuPressure: Boolean = false,
    memoryPressure: Boolean = false,
    virtualMemoryPressure: Boolean = false,
    memoryCeiling: Boolean = false,
): CapacityLimits = CapacityLimits(
    conversations = conversations,
    interactive = interactive,
    background = background,
    backgroundPerProvider = backgroundPerProvider,
    images = images,
    connections = connections,
    memoryBytes = memoryBytes,
    queueRequests = queueRequests,
    queueBytes = queueBytes,
    queueWaitSeconds = queueWaitSeconds,
    cpuPressure = cpuPressure,
    memoryPressure = memoryPressure,
    virtualMemoryPressure = virtualMemoryPressure,
    memoryCeiling = memoryCeiling,
)

private fun resources(
    totalMib: Long = 32_768L,
    availableMib: Long = 8_192L,
    processMib: Long = 512L,
    containerMib: Long? = null,
    cpuPercent: Double = 10.0,
    cores: Int = 8,
    connectionCeiling: Int = 32_768,
    osPressureLevel: Int? = null,
    commitTotalMib: Long? = null,
    commitLimitMib: Long? = null,
    commitAvailableMib: Long? = null,
): CapacityResources = CapacityResources(
    totalBytes = totalMib * MIB,
    availableBytes = availableMib * MIB,
    processBytes = processMib * MIB,
    containerBytes = containerMib?.let { it * MIB },
    cpuPercent = cpuPercent,
    cores = cores,
    connectionCeiling = connectionCeiling,
    osPressureLevel = osPressureLevel,
    commitTotalBytes = commitTotalMib?.let { it * MIB },
    commitLimitBytes = commitLimitMib?.let { it * MIB },
    commitAvailableBytes = commitAvailableMib?.let { it * MIB },
)

private fun admit(
    state: CapacityState,
    capacityClass: CapacityClass,
    provider: String,
    limits: CapacityLimits,
    resources: CapacityResources,
    caller: String = RuntimeCapacityPolicy.DEFAULT_CALLER,
): CapacityTicket {
    val result = RuntimeCapacityPolicy.tryAcquire(state, capacityClass, provider, limits, resources, caller)
    assertTrue(result is TryAcquireResult.Admitted)
    return (result as TryAcquireResult.Admitted).ticket
}

class RuntimeCapacityPolicyTest {

    @Test
    fun defaultSettingsAndFallbackResourcesAreValid() {
        val settings = CapacitySettings()
        assertNull(settings.validate())
        assertEquals(CapacityMode.AUTO, settings.mode)
        assertEquals(1024, settings.maxConversations)
        assertEquals(64, settings.maxInteractive)
        assertEquals(32, settings.maxBackground)
        assertEquals(8, settings.backgroundPerProvider)
        assertEquals(16, settings.maxImages)
        assertEquals(4096, settings.maxConnections)
        assertEquals(0, settings.memoryMib)
        assertEquals(2048, settings.queueRequests)
        assertEquals(512, settings.queueMemoryMib)
        assertEquals(10L, settings.queueWaitSeconds)
        assertTrue(settings.providerLimits.isEmpty())

        val fallback = CapacityResources.fallback()
        assertEquals(1024L * MIB, fallback.totalBytes)
        assertEquals(512L * MIB, fallback.availableBytes)
        assertEquals(0L, fallback.processBytes)
        assertNull(fallback.containerBytes)
        assertEquals(0.0, fallback.cpuPercent, 0.0)
        assertEquals(1, fallback.cores)
        assertEquals(32768, fallback.connectionCeiling)
        assertNull(fallback.osPressureLevel)
        assertNull(fallback.commitTotalBytes)
        assertNull(fallback.commitLimitBytes)
        assertNull(fallback.commitAvailableBytes)

        val clamped = CapacityResources.fallback(cores = 0, connectionCeiling = 1024)
        assertEquals(1, clamped.cores)
        assertEquals(1024, clamped.connectionCeiling)
    }

    @Test
    fun settingsRangeBoundaries() {
        assertNull(CapacitySettings(maxConversations = 1).validate())
        assertNull(CapacitySettings(maxConversations = 4096).validate())
        assertEquals("对话并发必须在 1～4096 之间", CapacitySettings(maxConversations = 0).validate())
        assertEquals("对话并发必须在 1～4096 之间", CapacitySettings(maxConversations = 4097).validate())

        assertNull(CapacitySettings(maxInteractive = 4).validate())
        assertNull(CapacitySettings(maxInteractive = 256).validate())
        assertEquals("交互并发必须在 4～256 之间", CapacitySettings(maxInteractive = 3).validate())
        assertEquals("交互并发必须在 4～256 之间", CapacitySettings(maxInteractive = 257).validate())

        assertEquals("后台并发必须在 1～256 之间", CapacitySettings(maxBackground = 0).validate())
        assertEquals("后台并发必须在 1～256 之间", CapacitySettings(maxBackground = 257).validate())
        assertEquals("单提供商后台并发必须在 1～64 之间", CapacitySettings(backgroundPerProvider = 0).validate())
        assertEquals("单提供商后台并发必须在 1～64 之间", CapacitySettings(backgroundPerProvider = 65).validate())
        assertEquals("图片并发必须在 1～128 之间", CapacitySettings(maxImages = 0).validate())
        assertEquals("图片并发必须在 1～128 之间", CapacitySettings(maxImages = 129).validate())
        assertEquals("网络连接必须在 64～32768 之间", CapacitySettings(maxConnections = 63).validate())
        assertEquals("网络连接必须在 64～32768 之间", CapacitySettings(maxConnections = 32769).validate())
        assertEquals("排队请求必须在 1～16384 之间", CapacitySettings(queueRequests = 0).validate())
        assertEquals("排队请求必须在 1～16384 之间", CapacitySettings(queueRequests = 16385).validate())
        assertNull(CapacitySettings(queueMemoryMib = 8).validate())
        assertNull(CapacitySettings(queueMemoryMib = 4096).validate())
        assertEquals("排队内存必须在 8～4096 之间", CapacitySettings(queueMemoryMib = 7).validate())
        assertEquals("排队内存必须在 8～4096 之间", CapacitySettings(queueMemoryMib = 4097).validate())
    }

    @Test
    fun memoryAndQueueWaitValidation() {
        assertNull(CapacitySettings(memoryMib = 0).validate())
        assertNull(CapacitySettings(memoryMib = 128).validate())
        assertNull(CapacitySettings(memoryMib = 262144).validate())
        assertEquals("运行内存必须为自动，或在 128～262144 MiB 之间", CapacitySettings(memoryMib = 127).validate())
        assertEquals("运行内存必须为自动，或在 128～262144 MiB 之间", CapacitySettings(memoryMib = -1).validate())
        assertEquals("运行内存必须为自动，或在 128～262144 MiB 之间", CapacitySettings(memoryMib = 262145).validate())

        assertNull(CapacitySettings(queueWaitSeconds = 1L).validate())
        assertNull(CapacitySettings(queueWaitSeconds = 120L).validate())
        assertEquals("排队等待必须在 1～120 秒之间", CapacitySettings(queueWaitSeconds = 0L).validate())
        assertEquals("排队等待必须在 1～120 秒之间", CapacitySettings(queueWaitSeconds = 121L).validate())
    }

    @Test
    fun providerLimitsValidation() {
        assertNull(CapacitySettings(providerLimits = mapOf("p" to 1)).validate())
        assertNull(CapacitySettings(providerLimits = mapOf("p" to 4096)).validate())
        assertEquals("提供商并发设置无效", CapacitySettings(providerLimits = mapOf("" to 1)).validate())
        assertEquals("提供商并发设置无效", CapacitySettings(providerLimits = mapOf("p" to 0)).validate())
        assertEquals("提供商并发设置无效", CapacitySettings(providerLimits = mapOf("p" to 4097)).validate())
        assertEquals("提供商并发设置无效", CapacitySettings(providerLimits = mapOf("bad\nid" to 1)).validate())
        assertNull(CapacitySettings(providerLimits = mapOf("x".repeat(128) to 1)).validate())
        assertEquals("提供商并发设置无效", CapacitySettings(providerLimits = mapOf("x".repeat(129) to 1)).validate())
        assertNull(CapacitySettings(providerLimits = mapOf("中".repeat(42) to 1)).validate())
        assertEquals("提供商并发设置无效", CapacitySettings(providerLimits = mapOf("中".repeat(43) to 1)).validate())
        assertNull(CapacitySettings(providerLimits = (1..256).associate { "p$it" to 1 }).validate())
        assertEquals("提供商并发设置无效", CapacitySettings(providerLimits = (1..257).associate { "p$it" to 1 }).validate())
    }

    @Test
    fun virtualMemoryThresholdClamps() {
        assertEquals(1L, RuntimeCapacityPolicy.virtualMemoryThreshold(0L))
        assertEquals(1L, RuntimeCapacityPolicy.virtualMemoryThreshold(9L))
        assertEquals(1L, RuntimeCapacityPolicy.virtualMemoryThreshold(10L))
        assertEquals(10L * MIB, RuntimeCapacityPolicy.virtualMemoryThreshold(100L * MIB))
        assertEquals(25L * MIB, RuntimeCapacityPolicy.virtualMemoryThreshold(250L * MIB))
        assertEquals(256L * MIB, RuntimeCapacityPolicy.virtualMemoryThreshold(256L * MIB))
        assertEquals(256L * MIB, RuntimeCapacityPolicy.virtualMemoryThreshold(2_000L * MIB))
        assertEquals(256L * MIB, RuntimeCapacityPolicy.virtualMemoryThreshold(2_560L * MIB))
        assertEquals(300L * MIB, RuntimeCapacityPolicy.virtualMemoryThreshold(3_000L * MIB))
        assertEquals(2048L * MIB, RuntimeCapacityPolicy.virtualMemoryThreshold(20_480L * MIB))
        assertEquals(2048L * MIB, RuntimeCapacityPolicy.virtualMemoryThreshold(30_000L * MIB))
        assertEquals(4096L * MIB / 10L, RuntimeCapacityPolicy.virtualMemoryThreshold(4096L * MIB))
    }

    @Test
    fun virtualMemoryPressureRules() {
        val limit = 2_560L * MIB
        val threshold = 256L * MIB
        assertEquals(threshold, RuntimeCapacityPolicy.virtualMemoryThreshold(limit))
        assertFalse(RuntimeCapacityPolicy.virtualMemoryPressure(CapacityResources(commitLimitBytes = limit, commitAvailableBytes = threshold)))
        assertTrue(RuntimeCapacityPolicy.virtualMemoryPressure(CapacityResources(commitLimitBytes = limit, commitAvailableBytes = threshold - 1L)))
        assertFalse(RuntimeCapacityPolicy.virtualMemoryPressure(CapacityResources(commitLimitBytes = null, commitAvailableBytes = 1L)))
        assertFalse(RuntimeCapacityPolicy.virtualMemoryPressure(CapacityResources(commitLimitBytes = limit, commitAvailableBytes = null)))
        assertFalse(RuntimeCapacityPolicy.virtualMemoryPressure(CapacityResources(commitLimitBytes = 0L, commitAvailableBytes = 0L)))
        assertTrue(RuntimeCapacityPolicy.virtualMemoryPressure(resources(commitLimitMib = 4096, commitAvailableMib = 400)))
        assertFalse(RuntimeCapacityPolicy.virtualMemoryPressure(resources(commitLimitMib = 4096, commitAvailableMib = 512)))
    }

    @Test
    fun effectiveAutoDefaults() {
        val effective = RuntimeCapacityPolicy.effective(CapacitySettings(), resources())
        assertEquals(16_384L * MIB, effective.memoryBytes)
        assertEquals(1024, effective.conversations)
        assertEquals(64, effective.interactive)
        assertEquals(32, effective.background)
        assertEquals(8, effective.backgroundPerProvider)
        assertEquals(16, effective.images)
        assertEquals(4096, effective.connections)
        assertEquals(2048, effective.queueRequests)
        assertEquals(512L * MIB, effective.queueBytes)
        assertEquals(10L, effective.queueWaitSeconds)
        assertFalse(effective.cpuPressure)
        assertFalse(effective.memoryPressure)
        assertFalse(effective.virtualMemoryPressure)
        assertFalse(effective.memoryCeiling)
    }

    @Test
    fun effectiveAutoScalesWithMemoryAndCores() {
        val oneGiB = RuntimeCapacityPolicy.effective(CapacitySettings(), resources(totalMib = 1_024L, cores = 10))
        assertEquals(512L * MIB, oneGiB.memoryBytes)
        assertEquals(128, oneGiB.conversations)
        assertEquals(32, oneGiB.background)
        assertEquals(8, oneGiB.images)
        assertEquals(128L * MIB, oneGiB.queueBytes)

        val oneCore = RuntimeCapacityPolicy.effective(CapacitySettings(), resources(totalMib = 1_024L, cores = 1))
        assertEquals(4, oneCore.background)

        val halfGiB = RuntimeCapacityPolicy.effective(
            CapacitySettings(),
            resources(totalMib = 512L, cores = 8, processMib = 16L),
        )
        assertEquals(256L * MIB, halfGiB.memoryBytes)
        assertEquals(64, halfGiB.conversations)
        assertEquals(32, halfGiB.background)
        assertEquals(4, halfGiB.images)
        assertEquals(64L * MIB, halfGiB.queueBytes)

        val tiny = RuntimeCapacityPolicy.effective(
            CapacitySettings(),
            resources(totalMib = 8L, cores = 8, processMib = 1L),
        )
        assertEquals(16L * MIB, tiny.memoryBytes)
        assertEquals(8, tiny.conversations)
        assertEquals(1, tiny.images)
        assertEquals(8L * MIB, tiny.queueBytes)

        val huge = RuntimeCapacityPolicy.effective(CapacitySettings(), resources(totalMib = 102_400L, cores = 8))
        assertEquals(50L * 1024L * MIB, huge.memoryBytes)
        assertEquals(1024, huge.conversations)
        assertEquals(16, huge.images)
        assertEquals(512L * MIB, huge.queueBytes)
    }

    @Test
    fun effectiveMemoryOverrideAndCeiling() {
        val fourGiB = RuntimeCapacityPolicy.effective(CapacitySettings(memoryMib = 4096), resources())
        assertEquals(4096L * MIB, fourGiB.memoryBytes)
        assertEquals(512L * MIB, fourGiB.queueBytes)

        val oneGiB = RuntimeCapacityPolicy.effective(CapacitySettings(memoryMib = 1024), resources())
        assertEquals(1024L * MIB, oneGiB.memoryBytes)
        assertEquals(256L * MIB, oneGiB.queueBytes)

        val floored = RuntimeCapacityPolicy.effective(CapacitySettings(memoryMib = 10), resources())
        assertEquals(16L * MIB, floored.memoryBytes)
        assertEquals(8L * MIB, floored.queueBytes)

        val capped = RuntimeCapacityPolicy.effective(CapacitySettings(memoryMib = 262144), resources())
        assertEquals(24L * 1024L * MIB, capped.memoryBytes)

        val smallHost = RuntimeCapacityPolicy.effective(CapacitySettings(memoryMib = 128), resources(totalMib = 1024L))
        assertEquals(128L * MIB, smallHost.memoryBytes)
        assertEquals(32L * MIB, smallHost.queueBytes)
    }

    @Test
    fun effectivePressureZeroesBackgroundAndImages() {
        val cpu = RuntimeCapacityPolicy.effective(CapacitySettings(), resources(cpuPercent = 90.0))
        assertTrue(cpu.cpuPressure)
        assertEquals(0, cpu.background)
        assertEquals(0, cpu.images)
        assertEquals(1024, cpu.conversations)

        val almostCpu = RuntimeCapacityPolicy.effective(CapacitySettings(), resources(cpuPercent = 89.99))
        assertFalse(almostCpu.cpuPressure)
        assertEquals(32, almostCpu.background)
        assertEquals(16, almostCpu.images)

        val ceiling = RuntimeCapacityPolicy.effective(CapacitySettings(), resources(processMib = 29_492L))
        assertTrue(ceiling.memoryCeiling)
        assertTrue(ceiling.memoryPressure)
        assertEquals(0, ceiling.background)
        assertEquals(0, ceiling.images)

        val belowCeiling = RuntimeCapacityPolicy.effective(CapacitySettings(), resources(processMib = 29_491L))
        assertFalse(belowCeiling.memoryCeiling)

        val container = RuntimeCapacityPolicy.effective(CapacitySettings(), resources(containerMib = 29_492L))
        assertTrue(container.memoryCeiling)

        val osPressure = RuntimeCapacityPolicy.effective(CapacitySettings(), resources(osPressureLevel = 4))
        assertTrue(osPressure.memoryPressure)
        assertFalse(osPressure.virtualMemoryPressure)
        assertEquals(0, osPressure.background)
        assertEquals(0, osPressure.images)

        val mildPressure = RuntimeCapacityPolicy.effective(CapacitySettings(), resources(osPressureLevel = 3))
        assertFalse(mildPressure.memoryPressure)

        val virtualPressure = RuntimeCapacityPolicy.effective(
            CapacitySettings(),
            resources(commitLimitMib = 4096, commitAvailableMib = 400),
        )
        assertTrue(virtualPressure.virtualMemoryPressure)
        assertTrue(virtualPressure.memoryPressure)
        assertEquals(0, virtualPressure.background)
        assertEquals(0, virtualPressure.images)

        val virtualAtThreshold = RuntimeCapacityPolicy.effective(
            CapacitySettings(),
            resources(commitLimitMib = 3_000, commitAvailableMib = 300),
        )
        assertFalse(virtualAtThreshold.virtualMemoryPressure)

        val manualPressure = RuntimeCapacityPolicy.effective(
            CapacitySettings(mode = CapacityMode.MANUAL),
            resources(cpuPercent = 95.0),
        )
        assertEquals(1024, manualPressure.conversations)
        assertEquals(0, manualPressure.background)
        assertEquals(0, manualPressure.images)
    }

    @Test
    fun effectiveConnectionAndQueueClamps() {
        val clamped = RuntimeCapacityPolicy.effective(CapacitySettings(), resources(connectionCeiling = 1000))
        assertEquals(1000, clamped.connections)

        val lower = RuntimeCapacityPolicy.effective(CapacitySettings(maxConnections = 64), resources())
        assertEquals(64, lower.connections)

        val queueFloor = RuntimeCapacityPolicy.effective(
            CapacitySettings(queueMemoryMib = 8),
            resources(),
        )
        assertEquals(8L * MIB, queueFloor.queueBytes)
    }

    @Test
    fun limitsForClassMapping() {
        val value = limits(conversations = 1, interactive = 2, background = 3, images = 4, connections = 5)
        assertEquals(1, value.forClass(CapacityClass.CONVERSATION))
        assertEquals(1, value.forClass(CapacityClass.REQUEST))
        assertEquals(2, value.forClass(CapacityClass.INTERACTIVE))
        assertEquals(3, value.forClass(CapacityClass.BACKGROUND))
        assertEquals(4, value.forClass(CapacityClass.IMAGE))
        assertEquals(4, value.forClass(CapacityClass.IMAGE_REQUEST))
        assertEquals(5, value.forClass(CapacityClass.NETWORK))
    }

    @Test
    fun lowMemoryBlockReasonPriorityAndText() {
        val healthy = resources()
        assertNull(RuntimeCapacityPolicy.lowMemoryBlockReason(limits(), healthy))

        val ceilingResources = resources(processMib = 29_492L)
        val ceilingLimits = RuntimeCapacityPolicy.effective(CapacitySettings(mode = CapacityMode.MANUAL), ceilingResources)
        assertTrue(ceilingLimits.memoryCeiling)
        assertEquals(
            "当前进程内存占用过高（29492 MiB / 32768 MiB），已暂停新启动脚本插件以防崩溃",
            RuntimeCapacityPolicy.lowMemoryBlockReason(ceilingLimits, ceilingResources),
        )

        val containerResources = resources(containerMib = 29_492L)
        val containerLimits = RuntimeCapacityPolicy.effective(CapacitySettings(mode = CapacityMode.MANUAL), containerResources)
        assertEquals(
            "当前进程内存占用过高（29492 MiB / 32768 MiB），已暂停新启动脚本插件以防崩溃",
            RuntimeCapacityPolicy.lowMemoryBlockReason(containerLimits, containerResources),
        )

        val virtualResources = resources(commitLimitMib = 4096, commitAvailableMib = 400)
        val virtualLimits = RuntimeCapacityPolicy.effective(CapacitySettings(mode = CapacityMode.MANUAL), virtualResources)
        assertEquals(
            "系统虚拟内存（提交内存）不足（剩余 400 MiB / 上限 4096 MiB），已暂停新启动脚本插件；请关闭部分高内存程序或调大 Windows 页面文件后再试",
            RuntimeCapacityPolicy.lowMemoryBlockReason(virtualLimits, virtualResources),
        )

        val both = resources(processMib = 29_492L, commitLimitMib = 4096, commitAvailableMib = 400)
        val bothLimits = RuntimeCapacityPolicy.effective(CapacitySettings(mode = CapacityMode.MANUAL), both)
        val bothMessage = RuntimeCapacityPolicy.lowMemoryBlockReason(bothLimits, both)
        assertNotNull(bothMessage)
        assertTrue(bothMessage!!.startsWith("系统虚拟内存"))

        val osPressureResources = resources(osPressureLevel = 4)
        val osPressureLimits = RuntimeCapacityPolicy.effective(CapacitySettings(mode = CapacityMode.MANUAL), osPressureResources)
        assertEquals(
            "系统内存压力过高，已暂停新启动脚本插件以防崩溃",
            RuntimeCapacityPolicy.lowMemoryBlockReason(osPressureLimits, osPressureResources),
        )
    }

    @Test
    fun lowMemoryWarningThrottle() {
        assertTrue(RuntimeCapacityPolicy.shouldWarnLowMemory(null, 1_000L))
        assertFalse(RuntimeCapacityPolicy.shouldWarnLowMemory(1_000L, 300_999L))
        assertTrue(RuntimeCapacityPolicy.shouldWarnLowMemory(1_000L, 301_000L))
        assertFalse(RuntimeCapacityPolicy.shouldWarnLowMemory(2_000L, 1_000L))
        assertTrue(RuntimeCapacityPolicy.shouldWarnLowMemory(2_000L, 302_000L))
    }

    @Test
    fun rejectReasonCodesLabelsAndRetry() {
        assertEquals(9, RejectReason.ALL.size)
        val expected = listOf(
            Triple(RejectReason.MEMORY_PRESSURE, "memory_pressure", "系统内存压力过大"),
            Triple(RejectReason.MEMORY_CEILING, "memory_ceiling", "进程或容器内存已达上限"),
            Triple(RejectReason.CPU_PRESSURE, "cpu_pressure", "系统CPU负载过高"),
            Triple(RejectReason.CONCURRENCY_LIMIT, "concurrency_limit", "并发数已达上限"),
            Triple(RejectReason.PROVIDER_LIMIT, "provider_limit", "提供商并发已达上限"),
            Triple(RejectReason.QUEUE_FULL, "queue_full", "排队请求数已达上限"),
            Triple(RejectReason.QUEUE_MEMORY_FULL, "queue_memory_full", "排队内存预算已达上限"),
            Triple(RejectReason.PLUGIN_SLOT_LIMIT, "plugin_slot_limit", "插件执行槽位已满"),
            Triple(RejectReason.QUEUE_TIMEOUT, "queue_timeout", "容量排队等待超时"),
        )
        for ((index, item) in expected.withIndex()) {
            val (reason, code, label) = item
            assertEquals(index, reason.index)
            assertEquals(code, reason.code())
            assertEquals(label, reason.label())
            assertEquals(reason, RejectReason.ALL[index])
        }
        assertEquals(2L, RejectReason.MEMORY_PRESSURE.retryAfterSeconds())
        assertEquals(2L, RejectReason.MEMORY_CEILING.retryAfterSeconds())
        assertEquals(2L, RejectReason.CPU_PRESSURE.retryAfterSeconds())
        assertEquals(2L, RejectReason.QUEUE_FULL.retryAfterSeconds())
        assertEquals(2L, RejectReason.QUEUE_MEMORY_FULL.retryAfterSeconds())
        assertEquals(1L, RejectReason.CONCURRENCY_LIMIT.retryAfterSeconds())
        assertEquals(1L, RejectReason.PROVIDER_LIMIT.retryAfterSeconds())
        assertEquals(1L, RejectReason.PLUGIN_SLOT_LIMIT.retryAfterSeconds())
        assertEquals(1L, RejectReason.QUEUE_TIMEOUT.retryAfterSeconds())
    }

    @Test
    fun rejectReasonClientMessages() {
        assertEquals("系统内存压力过大，暂缓接收后台或图片任务，请稍后重试", RejectReason.MEMORY_PRESSURE.clientMessage(CapacityClass.CONVERSATION))
        assertEquals("网关进程或容器内存占用已接近上限，排队等待已结束，请稍后重试", RejectReason.MEMORY_CEILING.clientMessage(CapacityClass.CONVERSATION))
        assertEquals("系统 CPU 负载过高，暂缓接收后台或图片任务，请稍后重试", RejectReason.CPU_PRESSURE.clientMessage(CapacityClass.BACKGROUND))
        assertEquals("网关并发请求数已满，排队等待已结束，请稍后重试", RejectReason.CONCURRENCY_LIMIT.clientMessage(CapacityClass.REQUEST))
        assertEquals("网关并发请求数已满，排队等待已结束，请稍后重试", RejectReason.CONCURRENCY_LIMIT.clientMessage(CapacityClass.IMAGE_REQUEST))
        assertEquals("插件运行并发数已满，排队等待已结束，请稍后重试", RejectReason.CONCURRENCY_LIMIT.clientMessage(CapacityClass.CONVERSATION))
        assertEquals("插件运行并发数已满，排队等待已结束，请稍后重试", RejectReason.CONCURRENCY_LIMIT.clientMessage(CapacityClass.NETWORK))
        assertEquals("当前提供商并发数已达上限，排队等待已结束，请稍后重试", RejectReason.PROVIDER_LIMIT.clientMessage(CapacityClass.CONVERSATION))
        assertEquals("网关排队请求数已达上限，请稍后重试", RejectReason.QUEUE_FULL.clientMessage(CapacityClass.CONVERSATION))
        assertEquals("网关排队内存预算已达上限，请稍后重试", RejectReason.QUEUE_MEMORY_FULL.clientMessage(CapacityClass.CONVERSATION))
        assertEquals("当前插件并发执行槽位已满，排队等待已结束，请稍后重试", RejectReason.PLUGIN_SLOT_LIMIT.clientMessage(CapacityClass.CONVERSATION))
        assertEquals("运行容量排队等待超时，请稍后重试", RejectReason.QUEUE_TIMEOUT.clientMessage(CapacityClass.CONVERSATION))
    }

    @Test
    fun classifyBusyMessageCoversEveryReasonAndFallback() {
        for (reason in RejectReason.ALL) {
            for (capacityClass in listOf(CapacityClass.CONVERSATION, CapacityClass.REQUEST)) {
                val message = reason.clientMessage(capacityClass)
                val classified = RuntimeCapacityPolicy.classifyBusyMessage(message)
                assertEquals(message, classified.message)
                assertEquals(reason.code(), classified.reasonCode)
                assertEquals(reason.retryAfterSeconds(), classified.retryAfterSeconds)
            }
        }
        val account = RuntimeCapacityPolicy.classifyBusyMessage("当前账号还有其他操作，等待账号锁超时，请稍后重试")
        assertEquals("当前账号还有其他操作，等待账号锁超时，请稍后重试", account.message)
        assertEquals("account_lock", account.reasonCode)
        assertEquals(1L, account.retryAfterSeconds)

        val fallback = RuntimeCapacityPolicy.classifyBusyMessage("something else")
        assertEquals("插件正在处理其他操作，等待超时，请稍后重试", fallback.message)
        assertEquals("plugin_busy", fallback.reasonCode)
        assertEquals(1L, fallback.retryAfterSeconds)
    }

    @Test
    fun valueBytesRules() {
        assertEquals(32L, RuntimeCapacityPolicy.valueBytes(null))
        assertEquals(32L, RuntimeCapacityPolicy.valueBytes(JsonNull))
        assertEquals(32L, RuntimeCapacityPolicy.valueBytes(JsonPrimitive(1)))
        assertEquals(32L, RuntimeCapacityPolicy.valueBytes(JsonPrimitive(true)))
        assertEquals(70L, RuntimeCapacityPolicy.valueBytes(JsonPrimitive("abc")))
        assertEquals(70L, RuntimeCapacityPolicy.valueBytes(JsonPrimitive("中")))
        assertEquals(64L, RuntimeCapacityPolicy.valueBytes(JsonArray(emptyList())))
        assertEquals(128L, RuntimeCapacityPolicy.valueBytes(JsonArray(listOf(JsonPrimitive(1), JsonNull))))
        assertEquals(64L, RuntimeCapacityPolicy.valueBytes(JsonObject(emptyMap())))
        assertEquals(161L, RuntimeCapacityPolicy.valueBytes(JsonObject(mapOf("a" to JsonPrimitive(1)))))
        assertEquals(64L + 2L + 64L + 70L, RuntimeCapacityPolicy.valueBytes(JsonObject(mapOf("ab" to JsonPrimitive("abc")))))
        assertEquals(192L, RuntimeCapacityPolicy.valueBytes(JsonArray(listOf(JsonArray(listOf(JsonPrimitive(1), JsonNull))))))
        assertEquals(200L * 2L + 64L, RuntimeCapacityPolicy.valueBytes(JsonPrimitive("x".repeat(200))))
    }

    @Test
    fun admissionRouteClassification() {
        assertEquals(CapacityClass.REQUEST, RuntimeCapacityPolicy.admissionClass("POST", "/v1/chat/completions"))
        assertEquals(CapacityClass.REQUEST, RuntimeCapacityPolicy.admissionClass("GET", "/v1/chat/completions"))
        assertEquals(CapacityClass.REQUEST, RuntimeCapacityPolicy.admissionClass("POST", "/v1/responses"))
        assertNull(RuntimeCapacityPolicy.admissionClass("GET", "/v1/responses"))
        assertEquals(CapacityClass.REQUEST, RuntimeCapacityPolicy.admissionClass("POST", "/v1/messages"))
        assertEquals(CapacityClass.REQUEST, RuntimeCapacityPolicy.admissionClass("POST", "/claude-desktop/v1/messages"))
        assertEquals(CapacityClass.REQUEST, RuntimeCapacityPolicy.admissionClass("POST", "/v1/messages/count_tokens"))
        assertEquals(CapacityClass.REQUEST, RuntimeCapacityPolicy.admissionClass("POST", "/claude-desktop/v1/messages/count_tokens"))
        assertEquals(CapacityClass.REQUEST, RuntimeCapacityPolicy.admissionClass("POST", "/skill/web-search/search"))
        assertEquals(CapacityClass.REQUEST, RuntimeCapacityPolicy.admissionClass("POST", "/skill/web-search/fetch"))
        assertEquals(CapacityClass.REQUEST, RuntimeCapacityPolicy.admissionClass("POST", "/api/web-search/search"))
        assertEquals(CapacityClass.REQUEST, RuntimeCapacityPolicy.admissionClass("POST", "/api/web-search/fetch"))
        assertEquals(CapacityClass.REQUEST, RuntimeCapacityPolicy.admissionClass("POST", "/mcp/web-search"))
        assertEquals(CapacityClass.IMAGE_REQUEST, RuntimeCapacityPolicy.admissionClass("POST", "/v1/images/generations"))
        assertEquals(CapacityClass.IMAGE_REQUEST, RuntimeCapacityPolicy.admissionClass("POST", "/v1/images/edits"))
        assertNull(RuntimeCapacityPolicy.admissionClass("POST", "/v1/unknown"))
        assertNull(RuntimeCapacityPolicy.admissionClass("POST", "/v1beta/models/x:generateContentExtra"))
        assertNull(RuntimeCapacityPolicy.admissionClass("GET", "/v1beta/models/x:generateContent"))
        assertNull(RuntimeCapacityPolicy.admissionClass("POST", "/v1beta/other/x:generateContent"))

        val geminiSuffixes = listOf(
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
        for (suffix in geminiSuffixes) {
            val path = "/v1beta/models/gemini-2.0$suffix"
            assertTrue(RuntimeCapacityPolicy.isGeminiRequest("POST", path))
            assertEquals(CapacityClass.REQUEST, RuntimeCapacityPolicy.admissionClass("POST", path))
        }
        assertFalse(RuntimeCapacityPolicy.isGeminiRequest("GET", "/v1beta/models/x:generateContent"))
        assertFalse(RuntimeCapacityPolicy.isGeminiRequest("POST", "/v1beta/models/x"))
    }

    @Test
    fun requestReservationHelpers() {
        assertEquals(64L * 1024L, RuntimeCapacityPolicy.estimatedRequestBytes(0L))
        assertEquals(64L * 1024L, RuntimeCapacityPolicy.estimatedRequestBytes(64L * 1024L))
        assertEquals(64L * 1024L + 1L, RuntimeCapacityPolicy.estimatedRequestBytes(64L * 1024L + 1L))
        assertEquals(4_000L, RuntimeCapacityPolicy.bodyReservation(1_000L))
        assertEquals(0L, RuntimeCapacityPolicy.bodyReservation(0L))
        assertEquals(1_000_000L, RuntimeCapacityPolicy.deadlineFrom(1_000L, 999L))
        assertEquals(Long.MAX_VALUE, RuntimeCapacityPolicy.deadlineFrom(Long.MAX_VALUE - 5L, 10L))
        assertEquals(10_000L, RuntimeCapacityPolicy.newDeadline(1_000L, limits(queueWaitSeconds = 9L)))
        assertEquals(1L, RuntimeCapacityPolicy.retryAfterSeconds())
        assertEquals(3L, RuntimeCapacityPolicy.bytesToMib(3L * MIB + 5L))
    }

    @Test
    fun blockReasonMemoryMatrix() {
        val state = CapacityState()
        val ceiling = limits(memoryCeiling = true)
        for (capacityClass in listOf(
            CapacityClass.CONVERSATION,
            CapacityClass.IMAGE,
            CapacityClass.BACKGROUND,
            CapacityClass.REQUEST,
            CapacityClass.IMAGE_REQUEST,
        )) {
            assertEquals(RejectReason.MEMORY_CEILING, RuntimeCapacityPolicy.blockReason(state, capacityClass, "p", ceiling))
        }
        assertNull(RuntimeCapacityPolicy.blockReason(state, CapacityClass.INTERACTIVE, "p", ceiling))
        assertNull(RuntimeCapacityPolicy.blockReason(state, CapacityClass.NETWORK, "p", ceiling))

        val pressure = limits(memoryPressure = true, background = 0, images = 0)
        assertEquals(RejectReason.MEMORY_PRESSURE, RuntimeCapacityPolicy.blockReason(state, CapacityClass.BACKGROUND, "p", pressure))
        assertEquals(RejectReason.MEMORY_PRESSURE, RuntimeCapacityPolicy.blockReason(state, CapacityClass.IMAGE, "p", pressure))
        assertEquals(RejectReason.MEMORY_PRESSURE, RuntimeCapacityPolicy.blockReason(state, CapacityClass.IMAGE_REQUEST, "p", pressure))
        assertNull(RuntimeCapacityPolicy.blockReason(state, CapacityClass.CONVERSATION, "p", pressure))
        assertNull(RuntimeCapacityPolicy.blockReason(state, CapacityClass.INTERACTIVE, "p", pressure))
        assertNull(RuntimeCapacityPolicy.blockReason(state, CapacityClass.NETWORK, "p", pressure))
        assertNull(RuntimeCapacityPolicy.blockReason(state, CapacityClass.REQUEST, "p", pressure))

        val pressureWithRoom = limits(memoryPressure = true, background = 5, images = 5)
        assertNull(RuntimeCapacityPolicy.blockReason(state, CapacityClass.BACKGROUND, "p", pressureWithRoom))
        assertNull(RuntimeCapacityPolicy.blockReason(state, CapacityClass.IMAGE, "p", pressureWithRoom))

        val cpu = limits(cpuPressure = true, background = 0, images = 0)
        assertEquals(RejectReason.CPU_PRESSURE, RuntimeCapacityPolicy.blockReason(state, CapacityClass.IMAGE, "p", cpu))

        val both = limits(memoryPressure = true, cpuPressure = true, background = 0, images = 0)
        assertEquals(RejectReason.MEMORY_PRESSURE, RuntimeCapacityPolicy.blockReason(state, CapacityClass.BACKGROUND, "p", both))
    }

    @Test
    fun blockReasonConcurrencyAndProviderOrder() {
        val state = CapacityState()
        val value = limits(
            conversations = 2,
            background = 10,
            backgroundPerProvider = 1,
            images = 10,
        )
        val providerLimits = mapOf("p" to 1)
        admit(state, CapacityClass.CONVERSATION, "p", value, resources())
        admit(state, CapacityClass.CONVERSATION, "p", value, resources())
        assertEquals(
            RejectReason.CONCURRENCY_LIMIT,
            RuntimeCapacityPolicy.blockReason(state, CapacityClass.CONVERSATION, "q", value, providerLimits),
        )

        val backgroundState = CapacityState()
        admit(backgroundState, CapacityClass.BACKGROUND, "p", value, resources())
        assertEquals(
            RejectReason.PROVIDER_LIMIT,
            RuntimeCapacityPolicy.blockReason(backgroundState, CapacityClass.BACKGROUND, "p", value, providerLimits),
        )
        assertNull(RuntimeCapacityPolicy.blockReason(backgroundState, CapacityClass.BACKGROUND, "q", value, providerLimits))

        val providerState = CapacityState()
        admit(providerState, CapacityClass.CONVERSATION, "p", value, resources())
        assertEquals(
            RejectReason.PROVIDER_LIMIT,
            RuntimeCapacityPolicy.blockReason(providerState, CapacityClass.CONVERSATION, "p", value, providerLimits),
        )
        assertNull(RuntimeCapacityPolicy.blockReason(providerState, CapacityClass.CONVERSATION, "q", value, providerLimits))

        val imageState = CapacityState()
        admit(imageState, CapacityClass.IMAGE, "p", value, resources())
        assertEquals(
            RejectReason.PROVIDER_LIMIT,
            RuntimeCapacityPolicy.blockReason(imageState, CapacityClass.IMAGE, "p", value, providerLimits),
        )

        val requestState = CapacityState()
        admit(requestState, CapacityClass.REQUEST, "p", value, resources())
        assertNull(RuntimeCapacityPolicy.blockReason(requestState, CapacityClass.REQUEST, "p", value, providerLimits))

        val ceilingAndConcurrency = limits(memoryCeiling = true, conversations = 1)
        val concurrencyState = CapacityState()
        admit(concurrencyState, CapacityClass.CONVERSATION, "p", limits(conversations = 1), resources())
        assertEquals(
            RejectReason.MEMORY_CEILING,
            RuntimeCapacityPolicy.blockReason(concurrencyState, CapacityClass.CONVERSATION, "p", ceilingAndConcurrency),
        )

        val providerBehindConcurrency = limits(conversations = 1)
        val orderState = CapacityState()
        admit(orderState, CapacityClass.CONVERSATION, "p", providerBehindConcurrency, resources())
        assertEquals(
            RejectReason.CONCURRENCY_LIMIT,
            RuntimeCapacityPolicy.blockReason(orderState, CapacityClass.CONVERSATION, "p", providerBehindConcurrency, providerLimits),
        )
    }

    @Test
    fun tryAcquireTracksCountersAndReleaseIsIdempotent() {
        val state = CapacityState()
        val value = limits(conversations = 4)
        val ticketA = admit(state, CapacityClass.CONVERSATION, "p", value, resources(), "a")
        val ticketB = admit(state, CapacityClass.CONVERSATION, "p", value, resources(), "b")
        assertEquals(2, state.activeCount(CapacityClass.CONVERSATION))
        assertEquals(2, state.providerCount(CapacityClass.CONVERSATION, "p"))
        assertEquals(1, state.callerCount(CapacityClass.CONVERSATION, "a"))
        assertEquals(1, state.callerCount(CapacityClass.CONVERSATION, "b"))
        assertFalse(ticketA.isReleased)

        val usage = RuntimeCapacityPolicy.usage(state)
        assertEquals(2, usage.conversations)
        assertEquals(0, usage.interactive)
        assertEquals(0, usage.connections)

        ticketA.release()
        assertTrue(ticketA.isReleased)
        assertEquals(1, state.activeCount(CapacityClass.CONVERSATION))
        assertEquals(1, state.providerCount(CapacityClass.CONVERSATION, "p"))
        assertEquals(0, state.callerCount(CapacityClass.CONVERSATION, "a"))
        assertEquals(1, state.callerCount(CapacityClass.CONVERSATION, "b"))

        ticketA.release()
        assertEquals(1, state.activeCount(CapacityClass.CONVERSATION))

        ticketB.release()
        assertEquals(0, state.activeCount(CapacityClass.CONVERSATION))
        assertEquals(0, state.providerCount(CapacityClass.CONVERSATION, "p"))
        assertEquals(0, state.callerCount(CapacityClass.CONVERSATION, "b"))
    }

    @Test
    fun tryAcquireRejectionRecordsSnapshot() {
        val state = CapacityState()
        val value = limits(conversations = 1)
        val res = resources(
            availableMib = 8_000L,
            totalMib = 32_000L,
            processMib = 500L,
            osPressureLevel = 2,
            commitTotalMib = 4096,
            commitLimitMib = 4096,
            commitAvailableMib = 2048,
        )
        admit(state, CapacityClass.CONVERSATION, "p", value, res)
        val result = RuntimeCapacityPolicy.tryAcquire(state, CapacityClass.CONVERSATION, "p", value, res)
        assertTrue(result is TryAcquireResult.Rejected)
        val rejection = (result as TryAcquireResult.Rejected).rejection
        assertEquals(RejectReason.CONCURRENCY_LIMIT, rejection.reason)
        assertEquals(CapacityClass.CONVERSATION, rejection.capacityClass)
        assertEquals(0L, rejection.waitedMillis)
        assertEquals(1, rejection.active)
        assertEquals(1, rejection.limit)
        assertEquals(0, rejection.queued)
        assertEquals(16, rejection.queueLimit)
        assertEquals(0L, rejection.queueBytes)
        assertEquals(1024L * MIB, rejection.queueBytesLimit)
        assertEquals(8_000L * MIB, rejection.availableBytes)
        assertEquals(32_000L * MIB, rejection.totalBytes)
        assertEquals(500L * MIB, rejection.usedBytes)
        assertEquals(2, rejection.osPressureLevel)
        assertEquals(2048L * MIB, rejection.commitAvailableBytes)
        assertEquals(4096L * MIB, rejection.commitLimitBytes)
        assertEquals(1L, state.rejected)
        assertEquals(1L, state.rejectCount(RejectReason.CONCURRENCY_LIMIT))
        assertEquals(1L, RuntimeCapacityPolicy.rejectCounts(state)["concurrency_limit"])
        assertEquals("插件运行并发数已满，排队等待已结束，请稍后重试", rejection.message())
        val wire = (result as TryAcquireResult.Rejected).wireError()
        assertEquals("plugin_busy", wire.code)
        assertEquals(rejection.message(), wire.message)
    }

    @Test
    fun describeAndWireFormatting() {
        val state = CapacityState()
        val value = limits(
            conversations = 1,
            queueRequests = 4,
            queueBytes = 100L * MIB,
            queueWaitSeconds = 3L,
            background = 0,
            images = 0,
            memoryPressure = true,
            cpuPressure = true,
        )
        val res = resources(
            availableMib = 700L,
            totalMib = 1024L,
            processMib = 300L,
            osPressureLevel = 5,
            commitTotalMib = 2048,
            commitLimitMib = 2048,
            commitAvailableMib = 512,
        )
        val rejection = RuntimeCapacityPolicy.recordRejection(
            state,
            RejectReason.CONCURRENCY_LIMIT,
            CapacityClass.REQUEST,
            1500L,
            value,
            res,
        )
        assertEquals(
            "原因=并发数已达上限(concurrency_limit) 等待=1500ms 并发=0/1 排队=0/4 排队内存=0/100MiB 内存占用=300/1024MiB 可用=700MiB 内核压力=5 虚拟内存可用=512/2048MiB",
            rejection.describe(),
        )
        val plain = rejection.copy(osPressureLevel = null, commitAvailableBytes = null, commitLimitBytes = null)
        assertEquals(
            "原因=并发数已达上限(concurrency_limit) 等待=1500ms 并发=0/1 排队=0/4 排队内存=0/100MiB 内存占用=300/1024MiB 可用=700MiB",
            plain.describe(),
        )
        assertEquals("网关并发请求数已满，排队等待已结束，请稍后重试", rejection.message())
        assertEquals(1L, rejection.retryAfterSeconds())
        assertEquals("plugin_busy", rejection.toWireError().code)

        val slot = RuntimeCapacityPolicy.recordSlotRejection(state, CapacityClass.CONVERSATION, 1234L, value, res)
        assertEquals(RejectReason.PLUGIN_SLOT_LIMIT, slot.reason)
        assertEquals(1234L, slot.waitedMillis)
        assertEquals(2L, state.rejected)
        assertEquals(1L, state.rejectCount(RejectReason.PLUGIN_SLOT_LIMIT))
        assertEquals("当前插件并发执行槽位已满，排队等待已结束，请稍后重试", slot.message())
        assertEquals("运行内存预算不足，未继续分配资源", RuntimeCapacityPolicy.exhausted().message)
        assertEquals("plugin_resource_limit", RuntimeCapacityPolicy.exhausted().code)
        assertEquals("容量等待已取消", RuntimeCapacityPolicy.cancelledWireError().message)
        assertEquals("ABORTED", RuntimeCapacityPolicy.cancelledWireError().code)
    }

    @Test
    fun startAcquireImmediateAdmission() {
        val state = CapacityState()
        val value = limits(conversations = 2)
        val step = RuntimeCapacityPolicy.startAcquire(
            state,
            CapacityClass.CONVERSATION,
            "p",
            "c1",
            1_000L,
            5_000L,
            9_000L,
            false,
            value,
            resources(),
        )
        assertTrue(step is AcquireStep.Admitted)
        val ticket = (step as AcquireStep.Admitted).ticket
        assertEquals(1, state.activeCount(CapacityClass.CONVERSATION))
        assertEquals("c1", ticket.caller)
        assertEquals(0, state.queued)
        ticket.release()
        assertEquals(0, state.activeCount(CapacityClass.CONVERSATION))
    }

    @Test
    fun startAcquireCancelledAndExpired() {
        val state = CapacityState()
        val value = limits(conversations = 1)
        val cancelled = RuntimeCapacityPolicy.startAcquire(
            state, CapacityClass.CONVERSATION, "p", "c1", 1_000L, 5_000L, 9_000L, true, value, resources(),
        )
        assertTrue(cancelled is AcquireStep.Cancelled)
        assertEquals(0, state.queued)
        assertEquals(0L, state.rejected)

        val expired = RuntimeCapacityPolicy.startAcquire(
            state, CapacityClass.CONVERSATION, "p", "c1", 1_000L, 5_000L, 5_000L, false, value, resources(),
        )
        assertTrue(expired is AcquireStep.Rejected)
        assertEquals(RejectReason.QUEUE_TIMEOUT, (expired as AcquireStep.Rejected).rejection.reason)
        assertEquals(1L, state.rejected)

        val ticket = admit(state, CapacityClass.CONVERSATION, "p", value, resources())
        val blockedExpired = RuntimeCapacityPolicy.startAcquire(
            state, CapacityClass.CONVERSATION, "p", "c1", 1_000L, 5_000L, 5_000L, false, value, resources(),
        )
        assertTrue(blockedExpired is AcquireStep.Rejected)
        assertEquals(RejectReason.CONCURRENCY_LIMIT, (blockedExpired as AcquireStep.Rejected).rejection.reason)

        val ceilingValue = limits(conversations = 2, memoryCeiling = true)
        val ceilingExpired = RuntimeCapacityPolicy.startAcquire(
            state, CapacityClass.CONVERSATION, "p", "c1", 1_000L, 5_000L, 5_000L, false, ceilingValue, resources(),
        )
        assertTrue(ceilingExpired is AcquireStep.Rejected)
        assertEquals(RejectReason.MEMORY_CEILING, (ceilingExpired as AcquireStep.Rejected).rejection.reason)
        ticket.release()
    }

    @Test
    fun startAcquireQueuesWhenBlocked() {
        val state = CapacityState()
        val value = limits(conversations = 1, queueRequests = 4, queueBytes = 100L * MIB)
        val res = resources()
        val ticket = admit(state, CapacityClass.CONVERSATION, "p", value, res)
        val step = RuntimeCapacityPolicy.startAcquire(
            state, CapacityClass.CONVERSATION, "p", "c1", 1_000L, 5_000L, 9_000L, false, value, res,
        )
        assertTrue(step is AcquireStep.Queued)
        val queued = step as AcquireStep.Queued
        assertEquals(RejectReason.CONCURRENCY_LIMIT, queued.lastReason)
        assertEquals(1L, queued.waiter.id)
        assertEquals(CapacityClass.CONVERSATION, queued.waiter.capacityClass)
        assertEquals("p", queued.waiter.provider)
        assertEquals("c1", queued.waiter.caller)
        val expectedReservation = 1_000L + 1L + 2L + 256L
        assertEquals(expectedReservation, queued.waiter.bytes)
        assertEquals(5_000L, queued.waiter.startedMillis)
        assertEquals(9_000L, queued.waiter.deadlineMillis)
        assertEquals(1, state.queued)
        assertEquals(expectedReservation, state.queueBytes)
        assertEquals(1, state.waitersSnapshot().size)
        assertEquals(1, state.activeCount(CapacityClass.CONVERSATION))
        ticket.release()
    }

    @Test
    fun startAcquireQueuesBehindEarlierWaiterEvenWhenFree() {
        val state = CapacityState()
        val value = limits(conversations = 1, queueRequests = 4)
        val res = resources()
        val ticket = admit(state, CapacityClass.CONVERSATION, "p", value, res)
        val first = RuntimeCapacityPolicy.startAcquire(
            state, CapacityClass.CONVERSATION, "p", "c1", 1_000L, 5_000L, 9_000L, false, value, res,
        )
        assertEquals(1L, (first as AcquireStep.Queued).waiter.id)
        ticket.release()
        val second = RuntimeCapacityPolicy.startAcquire(
            state, CapacityClass.CONVERSATION, "p", "c2", 1_000L, 6_000L, 9_000L, false, value, res,
        )
        assertTrue(second is AcquireStep.Queued)
        val queued = second as AcquireStep.Queued
        assertNull(queued.lastReason)
        assertEquals(2L, queued.waiter.id)
        assertEquals(2, state.queued)
    }

    @Test
    fun startAcquireQueueLimitsAndReservation() {
        val state = CapacityState()
        val value = limits(conversations = 1, queueRequests = 1, queueBytes = 100L * MIB)
        val res = resources()
        val ticket = admit(state, CapacityClass.CONVERSATION, "p", value, res)
        val first = RuntimeCapacityPolicy.startAcquire(
            state, CapacityClass.CONVERSATION, "p", "c1", 1_000L, 5_000L, 9_000L, false, value, res,
        )
        assertTrue(first is AcquireStep.Queued)
        val full = RuntimeCapacityPolicy.startAcquire(
            state, CapacityClass.CONVERSATION, "p", "c2", 1_000L, 6_000L, 9_000L, false, value, res,
        )
        assertTrue(full is AcquireStep.Rejected)
        val fullRejection = (full as AcquireStep.Rejected).rejection
        assertEquals(RejectReason.QUEUE_FULL, fullRejection.reason)
        assertEquals(1, fullRejection.queued)
        assertEquals(1, fullRejection.queueLimit)
        assertEquals(1, state.queued)

        val memoryState = CapacityState()
        val memoryValue = limits(conversations = 1, queueRequests = 16, queueBytes = 100L)
        val memoryTicket = admit(memoryState, CapacityClass.CONVERSATION, "p", memoryValue, res)
        val memoryFull = RuntimeCapacityPolicy.startAcquire(
            memoryState, CapacityClass.CONVERSATION, "p", "c1", 1_000L, 5_000L, 9_000L, false, memoryValue, res,
        )
        assertTrue(memoryFull is AcquireStep.Rejected)
        val memoryRejection = (memoryFull as AcquireStep.Rejected).rejection
        assertEquals(RejectReason.QUEUE_MEMORY_FULL, memoryRejection.reason)
        assertEquals(0, memoryRejection.queued)
        assertEquals(0L, memoryRejection.queueBytes)
        assertEquals(100L, memoryRejection.queueBytesLimit)
        assertEquals(0, memoryState.queued)
        assertEquals(0L, memoryState.queueBytes)

        val exactState = CapacityState()
        val exactValue = limits(conversations = 1, queueRequests = 16, queueBytes = 359L)
        val exactTicket = admit(exactState, CapacityClass.CONVERSATION, "p", exactValue, res)
        val exact = RuntimeCapacityPolicy.startAcquire(
            exactState, CapacityClass.CONVERSATION, "p", "c1", 100L, 5_000L, 9_000L, false, exactValue, res,
        )
        assertTrue(exact is AcquireStep.Queued)
        assertEquals(359L, (exact as AcquireStep.Queued).waiter.bytes)
        assertEquals(359L, exactState.queueBytes)

        val unicodeState = CapacityState()
        val unicodeValue = limits(conversations = 1, queueRequests = 16, queueBytes = 10L * MIB)
        val unicodeTicket = admit(unicodeState, CapacityClass.CONVERSATION, "提", unicodeValue, res)
        val unicode = RuntimeCapacityPolicy.startAcquire(
            unicodeState, CapacityClass.CONVERSATION, "提", "调", 10L, 5_000L, 9_000L, false, unicodeValue, res,
        )
        assertTrue(unicode is AcquireStep.Queued)
        assertEquals(272L, (unicode as AcquireStep.Queued).waiter.bytes)
        ticket.release()
        memoryTicket.release()
        exactTicket.release()
        unicodeTicket.release()
    }

    @Test
    fun pollWaiterWaitsThenAdmits() {
        val state = CapacityState()
        val value = limits(conversations = 1, queueRequests = 4)
        val res = resources()
        val ticket = admit(state, CapacityClass.CONVERSATION, "p", value, res)
        val queued = RuntimeCapacityPolicy.startAcquire(
            state, CapacityClass.CONVERSATION, "p", "c1", 1_000L, 5_000L, 9_000L, false, value, res,
        ) as AcquireStep.Queued
        val waiting = RuntimeCapacityPolicy.pollWaiter(state, queued.waiter.id, 6_000L, false, value, res)
        assertTrue(waiting is WaiterPollResult.Waiting)
        assertEquals(1, state.queued)
        ticket.release()
        val admitted = RuntimeCapacityPolicy.pollWaiter(state, queued.waiter.id, 7_000L, false, value, res)
        assertTrue(admitted is WaiterPollResult.Admitted)
        val admittedTicket = (admitted as WaiterPollResult.Admitted).ticket
        assertEquals("c1", admittedTicket.caller)
        assertEquals("p", admittedTicket.provider)
        assertEquals(1, state.activeCount(CapacityClass.CONVERSATION))
        assertEquals(0, state.queued)
        assertEquals(0L, state.queueBytes)
        assertEquals(1, state.callerCount(CapacityClass.CONVERSATION, "c1"))
        val after = RuntimeCapacityPolicy.pollWaiter(state, queued.waiter.id, 8_000L, false, value, res)
        assertTrue(after is WaiterPollResult.Cancelled)
        admittedTicket.release()
    }

    @Test
    fun pollWaiterDeadlineUsesBlockedReason() {
        val state = CapacityState()
        val value = limits(conversations = 1, queueRequests = 4)
        val res = resources()
        val ticket = admit(state, CapacityClass.CONVERSATION, "p", value, res)
        val queued = RuntimeCapacityPolicy.startAcquire(
            state, CapacityClass.CONVERSATION, "p", "c1", 1_000L, 5_000L, 9_000L, false, value, res,
        ) as AcquireStep.Queued
        val rejected = RuntimeCapacityPolicy.pollWaiter(state, queued.waiter.id, 9_000L, false, value, res)
        assertTrue(rejected is WaiterPollResult.Rejected)
        val rejection = (rejected as WaiterPollResult.Rejected).rejection
        assertEquals(RejectReason.CONCURRENCY_LIMIT, rejection.reason)
        assertEquals(4_000L, rejection.waitedMillis)
        assertEquals(1, rejection.queued)
        assertEquals(1, rejection.active)
        assertEquals(1, rejection.limit)
        assertEquals(0, state.queued)
        assertEquals(0L, state.queueBytes)
        assertEquals(1L, state.rejected)
        ticket.release()
    }

    @Test
    fun pollWaiterQueueTimeoutAndLastReasonRetention() {
        val state = CapacityState()
        val value = limits(conversations = 1, queueRequests = 4)
        val res = resources()
        val ticket = admit(state, CapacityClass.CONVERSATION, "p", value, res)
        val first = RuntimeCapacityPolicy.startAcquire(
            state, CapacityClass.CONVERSATION, "p", "c1", 1_000L, 5_000L, 9_000L, false, value, res,
        ) as AcquireStep.Queued
        ticket.release()
        val second = RuntimeCapacityPolicy.startAcquire(
            state, CapacityClass.CONVERSATION, "p", "c2", 1_000L, 5_000L, 9_000L, false, value, res,
        )
        assertTrue(second is AcquireStep.Queued)
        val secondQueued = second as AcquireStep.Queued
        assertNull(secondQueued.lastReason)
        val waiting = RuntimeCapacityPolicy.pollWaiter(state, secondQueued.waiter.id, 8_000L, false, value, res)
        assertTrue(waiting is WaiterPollResult.Waiting)
        val timeout = RuntimeCapacityPolicy.pollWaiter(state, secondQueued.waiter.id, 9_000L, false, value, res)
        assertTrue(timeout is WaiterPollResult.Rejected)
        assertEquals(RejectReason.QUEUE_TIMEOUT, (timeout as WaiterPollResult.Rejected).rejection.reason)
        assertEquals(1, state.queued)
        assertEquals(1L, state.rejected)

        val retentionState = CapacityState()
        val retentionTicket = admit(retentionState, CapacityClass.CONVERSATION, "p", value, res)
        val queued = RuntimeCapacityPolicy.startAcquire(
            retentionState, CapacityClass.CONVERSATION, "p", "c1", 1_000L, 5_000L, 9_000L, false, value, res,
        ) as AcquireStep.Queued
        retentionTicket.release()
        val retained = RuntimeCapacityPolicy.pollWaiter(retentionState, queued.waiter.id, 9_000L, false, value, res)
        assertTrue(retained is WaiterPollResult.Rejected)
        assertEquals(RejectReason.CONCURRENCY_LIMIT, (retained as WaiterPollResult.Rejected).rejection.reason)
        assertEquals(0, retentionState.queued)
        assertEquals(1L, first.waiter.id)
    }

    @Test
    fun pollWaiterCancelAndAbandon() {
        val state = CapacityState()
        val value = limits(conversations = 1, queueRequests = 4)
        val res = resources()
        val ticket = admit(state, CapacityClass.CONVERSATION, "p", value, res)
        val queued = RuntimeCapacityPolicy.startAcquire(
            state, CapacityClass.CONVERSATION, "p", "c1", 1_000L, 5_000L, 9_000L, false, value, res,
        ) as AcquireStep.Queued
        val cancelled = RuntimeCapacityPolicy.pollWaiter(state, queued.waiter.id, 6_000L, true, value, res)
        assertTrue(cancelled is WaiterPollResult.Cancelled)
        assertEquals(0, state.queued)
        assertEquals(0L, state.queueBytes)
        assertEquals(1, state.activeCount(CapacityClass.CONVERSATION))
        assertEquals(0L, state.rejected)

        val abandon = RuntimeCapacityPolicy.startAcquire(
            state, CapacityClass.CONVERSATION, "p", "c2", 1_000L, 5_000L, 9_000L, false, value, res,
        ) as AcquireStep.Queued
        assertTrue(state.queued == 1)
        assertTrue(RuntimeCapacityPolicy.abandonWaiter(state, abandon.waiter.id))
        assertEquals(0, state.queued)
        assertEquals(0L, state.queueBytes)
        assertFalse(RuntimeCapacityPolicy.abandonWaiter(state, abandon.waiter.id))
        val afterAbandon = RuntimeCapacityPolicy.pollWaiter(state, abandon.waiter.id, 6_000L, false, value, res)
        assertTrue(afterAbandon is WaiterPollResult.Cancelled)
        val unknown = RuntimeCapacityPolicy.pollWaiter(state, 99_999L, 6_000L, false, value, res)
        assertTrue(unknown is WaiterPollResult.Cancelled)
        ticket.release()
    }

    @Test
    fun waiterSelectionUsesCallerFairnessAndIdTieBreak() {
        val state = CapacityState()
        val value = limits(conversations = 2, queueRequests = 8, queueBytes = 10L * MIB)
        val res = resources()
        val ticketC = admit(state, CapacityClass.CONVERSATION, "p", value, res, "c")
        val ticketA = admit(state, CapacityClass.CONVERSATION, "p", value, res, "a")
        val first = RuntimeCapacityPolicy.startAcquire(
            state, CapacityClass.CONVERSATION, "p", "a", 1_000L, 5_000L, 9_000L, false, value, res,
        ) as AcquireStep.Queued
        val second = RuntimeCapacityPolicy.startAcquire(
            state, CapacityClass.CONVERSATION, "p", "b", 1_000L, 5_000L, 9_000L, false, value, res,
        ) as AcquireStep.Queued
        assertEquals(1L, first.waiter.id)
        assertEquals(2L, second.waiter.id)
        assertNull(RuntimeCapacityPolicy.selectedWaiterId(state, CapacityClass.CONVERSATION, value, 6_000L))

        ticketC.release()
        assertEquals(2L, RuntimeCapacityPolicy.selectedWaiterId(state, CapacityClass.CONVERSATION, value, 6_000L))
        val waitingFirst = RuntimeCapacityPolicy.pollWaiter(state, first.waiter.id, 6_000L, false, value, res)
        assertTrue(waitingFirst is WaiterPollResult.Waiting)
        val admittedSecond = RuntimeCapacityPolicy.pollWaiter(state, second.waiter.id, 6_000L, false, value, res)
        assertTrue(admittedSecond is WaiterPollResult.Admitted)
        assertEquals(2, state.activeCount(CapacityClass.CONVERSATION))
        ticketA.release()
        val admittedFirst = RuntimeCapacityPolicy.pollWaiter(state, first.waiter.id, 7_000L, false, value, res)
        assertTrue(admittedFirst is WaiterPollResult.Admitted)
        assertEquals(1, state.callerCount(CapacityClass.CONVERSATION, "a"))
        assertEquals(1, state.callerCount(CapacityClass.CONVERSATION, "b"))
        (admittedSecond as WaiterPollResult.Admitted).ticket.release()
        (admittedFirst as WaiterPollResult.Admitted).ticket.release()

        val tieState = CapacityState()
        val tieValue = limits(conversations = 1, queueRequests = 4)
        val tieTicket = admit(tieState, CapacityClass.CONVERSATION, "p", tieValue, res)
        val tieFirst = RuntimeCapacityPolicy.startAcquire(
            tieState, CapacityClass.CONVERSATION, "p", "x", 1_000L, 5_000L, 9_000L, false, tieValue, res,
        ) as AcquireStep.Queued
        val tieSecond = RuntimeCapacityPolicy.startAcquire(
            tieState, CapacityClass.CONVERSATION, "p", "x", 1_000L, 5_000L, 10_000L, false, tieValue, res,
        ) as AcquireStep.Queued
        assertNull(RuntimeCapacityPolicy.selectedWaiterId(tieState, CapacityClass.CONVERSATION, tieValue, 5_500L))
        tieTicket.release()
        val tieSelected = RuntimeCapacityPolicy.selectedWaiterId(tieState, CapacityClass.CONVERSATION, tieValue, 5_500L)
        assertNotNull(tieSelected)
        assertEquals(tieFirst.waiter.id, tieSelected!!)
        val later = RuntimeCapacityPolicy.pollWaiter(tieState, tieSecond.waiter.id, 5_500L, false, tieValue, res)
        assertTrue(later is WaiterPollResult.Waiting)
        val tieAdmitted = RuntimeCapacityPolicy.pollWaiter(tieState, tieFirst.waiter.id, 5_600L, false, tieValue, res)
        assertTrue(tieAdmitted is WaiterPollResult.Admitted)
        (tieAdmitted as WaiterPollResult.Admitted).ticket.release()
    }

    @Test
    fun waiterSelectionSkipsExpiredWaiters() {
        val state = CapacityState()
        val value = limits(conversations = 1, queueRequests = 4)
        val res = resources()
        val ticket = admit(state, CapacityClass.CONVERSATION, "p", value, res)
        val expired = RuntimeCapacityPolicy.startAcquire(
            state, CapacityClass.CONVERSATION, "p", "x", 1_000L, 5_000L, 9_000L, false, value, res,
        ) as AcquireStep.Queued
        ticket.release()
        val live = RuntimeCapacityPolicy.startAcquire(
            state, CapacityClass.CONVERSATION, "p", "y", 1_000L, 5_000L, 10_000L, false, value, res,
        ) as AcquireStep.Queued
        val selected = RuntimeCapacityPolicy.selectedWaiterId(state, CapacityClass.CONVERSATION, value, 9_000L)
        assertNotNull(selected)
        assertEquals(live.waiter.id, selected!!)
        assertEquals(expired.waiter.id, expired.waiter.id)
        val admitted = RuntimeCapacityPolicy.pollWaiter(state, live.waiter.id, 9_000L, false, value, res)
        assertTrue(admitted is WaiterPollResult.Admitted)
        (admitted as WaiterPollResult.Admitted).ticket.release()
    }

    @Test
    fun usageActiveWorkAndRejectCounts() {
        val state = CapacityState()
        val value = limits(conversations = 10, interactive = 10, background = 10, backgroundPerProvider = 10, images = 10, connections = 100)
        val res = resources()
        val classes = listOf(
            CapacityClass.CONVERSATION,
            CapacityClass.INTERACTIVE,
            CapacityClass.BACKGROUND,
            CapacityClass.IMAGE,
            CapacityClass.NETWORK,
            CapacityClass.REQUEST,
            CapacityClass.IMAGE_REQUEST,
        )
        val tickets = classes.map { admit(state, it, "p", value, res) }
        val usage = RuntimeCapacityPolicy.usage(state)
        assertEquals(1, usage.conversations)
        assertEquals(1, usage.interactive)
        assertEquals(1, usage.background)
        assertEquals(1, usage.images)
        assertEquals(1, usage.connections)
        assertEquals(1, usage.requests)
        assertEquals(1, usage.imageRequests)
        assertEquals(0L, usage.memoryBytes)
        assertEquals(0, usage.queued)
        assertEquals(0L, usage.queueBytes)

        val work = RuntimeCapacityPolicy.activeWorkCounts(state)
        assertEquals(2, work.requests)
        assertEquals(1, work.connections)
        assertEquals(4, work.plugins)
        assertEquals(7, work.total())

        val narrow = limits(conversations = 1)
        val queued = RuntimeCapacityPolicy.startAcquire(
            state, CapacityClass.CONVERSATION, "p", "c1", 1_000L, 5_000L, 9_000L, false, narrow, res,
        ) as AcquireStep.Queued
        val queuedWork = RuntimeCapacityPolicy.activeWorkCounts(state)
        assertEquals(3, queuedWork.requests)
        assertEquals(8, queuedWork.total())
        assertEquals(1, RuntimeCapacityPolicy.usage(state).queued)

        RuntimeCapacityPolicy.recordRejection(state, RejectReason.MEMORY_CEILING, CapacityClass.CONVERSATION, 0L, narrow, res)
        val counts = RuntimeCapacityPolicy.rejectCounts(state)
        assertEquals(RejectReason.ALL.size, counts.size)
        assertEquals(RejectReason.ALL.map { it.code() }, counts.keys.toList())
        assertEquals(1L, counts["memory_ceiling"])
        assertEquals(1L, RuntimeCapacityPolicy.rejectionCount(state, RejectReason.MEMORY_CEILING))
        assertEquals(1L, state.rejected)

        RuntimeCapacityPolicy.abandonWaiter(state, queued.waiter.id)
        tickets.forEach { it.release() }
        assertEquals(0, RuntimeCapacityPolicy.usage(state).conversations)
        assertEquals(0, state.activeCount(CapacityClass.CONVERSATION))
        assertEquals(0, state.providerCount(CapacityClass.CONVERSATION, "p"))
    }

    @Test
    fun memoryBudgetGrowResizeShrinkRelease() {
        val state = CapacityState()
        val value = limits(memoryBytes = 1024L * MIB)
        val budget = MemoryBudget(state)
        assertNull(budget.grow(400L * MIB, value))
        assertEquals(400L * MIB, budget.bytes)
        assertEquals(400L * MIB, state.memoryBytes)
        assertNull(budget.grow(100L * MIB, value))
        assertEquals(500L * MIB, budget.bytes)
        assertEquals(500L * MIB, state.memoryBytes)
        val error = budget.grow(600L * MIB, value)
        assertNotNull(error)
        assertEquals("plugin_resource_limit", error!!.code)
        assertEquals("运行内存预算不足，未继续分配资源", error.message)
        assertEquals(500L * MIB, budget.bytes)
        assertEquals(500L * MIB, state.memoryBytes)
        budget.shrink(200L * MIB)
        assertEquals(300L * MIB, budget.bytes)
        assertEquals(300L * MIB, state.memoryBytes)
        budget.shrink(1_000L * MIB)
        assertEquals(0L, budget.bytes)
        assertEquals(0L, state.memoryBytes)
        budget.release()
        assertEquals(0L, state.memoryBytes)

        val exactState = CapacityState()
        val exact = MemoryBudget(exactState)
        assertNull(exact.grow(1024L * MIB, value))
        assertEquals(1024L * MIB, exactState.memoryBytes)
        exact.release()

        val resizeState = CapacityState()
        val resizeBudget = MemoryBudget(resizeState)
        assertNull(resizeBudget.grow(100L * MIB, value))
        assertNull(resizeBudget.resize(900L * MIB, value))
        assertEquals(900L * MIB, resizeState.memoryBytes)
        assertEquals(900L * MIB, resizeBudget.bytes)
        val resizeError = resizeBudget.resize(970L * MIB, value)
        assertNotNull(resizeError)
        assertEquals(900L * MIB, resizeState.memoryBytes)
        assertEquals(900L * MIB, resizeBudget.bytes)
        assertNull(resizeBudget.resize(950L * MIB, value))
        assertEquals(950L * MIB, resizeState.memoryBytes)
        assertNull(resizeBudget.resize(100L * MIB, value))
        assertEquals(100L * MIB, resizeState.memoryBytes)

        val boundaryState = CapacityState()
        val boundary = MemoryBudget(boundaryState)
        assertNull(boundary.resize(960L * MIB, value))
        assertEquals(960L * MIB, boundaryState.memoryBytes)
        val boundaryError = boundary.resize(960L * MIB + 1L, value)
        assertNotNull(boundaryError)
        assertEquals(960L * MIB, boundaryState.memoryBytes)
        boundary.release()
    }

    @Test
    fun memoryBudgetIsSharedAcrossBudgetsAndAllocation() {
        val state = CapacityState()
        val value = limits(memoryBytes = 1024L * MIB)
        val first = MemoryBudget(state)
        val second = MemoryBudget(state)
        assertNull(first.grow(600L * MIB, value))
        assertNull(second.grow(400L * MIB, value))
        assertEquals(1000L * MIB, state.memoryBytes)
        val error = second.grow(25L * MIB, value)
        assertNotNull(error)
        assertEquals(400L * MIB, second.bytes)
        assertEquals(1000L * MIB, state.memoryBytes)
        first.release()
        assertEquals(400L * MIB, state.memoryBytes)
        assertEquals(0L, first.bytes)
        first.release()
        assertEquals(400L * MIB, state.memoryBytes)
        second.release()
        assertEquals(0L, state.memoryBytes)

        val allocationState = CapacityState()
        val allocationLimits = limits(memoryBytes = 200L * MIB)
        val allocation = Allocation.create(allocationState, 150L * MIB, allocationLimits)
        assertNotNull(allocation)
        assertEquals(150L * MIB, allocationState.memoryBytes)
        assertEquals(150L * MIB, allocation!!.bytes())
        allocation.shrinkTo(200L * MIB)
        assertEquals(150L * MIB, allocationState.memoryBytes)
        allocation.shrinkTo(50L * MIB)
        assertEquals(50L * MIB, allocationState.memoryBytes)
        assertEquals(50L * MIB, allocation.bytes())
        allocation.release()
        assertEquals(0L, allocationState.memoryBytes)
        assertEquals(0L, allocation.bytes())
        assertNull(Allocation.create(allocationState, 201L * MIB, allocationLimits))
        assertEquals(0L, allocationState.memoryBytes)
    }

    @Test
    fun constantsAndCapacityClassIndexes() {
        assertEquals(4096, RuntimeCapacityPolicy.MAX_EXECUTIONS)
        assertEquals(4736, RuntimeCapacityPolicy.POOL_EXECUTIONS)
        assertEquals(256L * MIB, RuntimeCapacityPolicy.COMMIT_LOW_MIN_BYTES)
        assertEquals(2048L * MIB, RuntimeCapacityPolicy.COMMIT_LOW_MAX_BYTES)
        assertEquals(300_000L, RuntimeCapacityPolicy.LOW_MEMORY_WARN_INTERVAL_MILLIS)
        assertEquals(250L, RuntimeCapacityPolicy.QUEUE_POLL_INTERVAL_MILLIS)
        assertEquals("internal", RuntimeCapacityPolicy.DEFAULT_CALLER)
        assertEquals(1024L * 1024L, RuntimeCapacityPolicy.MIB)
        assertEquals(7, CapacityClass.COUNT)
        assertEquals(0, CapacityClass.CONVERSATION.index)
        assertEquals(1, CapacityClass.INTERACTIVE.index)
        assertEquals(2, CapacityClass.BACKGROUND.index)
        assertEquals(3, CapacityClass.IMAGE.index)
        assertEquals(4, CapacityClass.NETWORK.index)
        assertEquals(5, CapacityClass.REQUEST.index)
        assertEquals(6, CapacityClass.IMAGE_REQUEST.index)
    }
}
