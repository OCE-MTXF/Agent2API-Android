package com.agent2api.service.plugin

import dev.agent2api.provider.wasm.PluginCallException
import dev.agent2api.provider.wasm.WireError
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 一次托管登录的宿主上下文，对应插件 SDK 的 `login.context`。
 */
data class PluginManagedLoginFlow(
    val provider: String,
    val flow: String,
    val methodIndex: Long,
    val interaction: String,
    val expiresAt: Long,
    val authorizationOrigins: List<String> = emptyList(),
)

/**
 * 托管登录（`login.managed.v1`）与本机回调（`login.loopback.v1`）的宿主侧实现。
 *
 * 与桌面不同的是，这里没有浏览器自动化：宿主只负责
 * 1. 起一个 `127.0.0.1` 上的临时 HTTP 监听收集回调（手机浏览器直连本机回环同样可达）；
 * 2. 保管一次性用户材料，供插件 `login.input.take` 取走；
 * 3. 保存插件发布的登录步骤（授权链接、提示文案），交给 UI 展示。
 *
 * 插件自己负责授权码/设备码的换取与续期；这些私有流程仍由插件实现。
 */
object PluginLoginHost {

    class Lease(
        val leaseId: String,
        val callbackUrl: String,
        val expected: String,
        val expiresAt: Long,
        internal val server: ServerSocket,
    )

    private class State {
        @Volatile
        var flow: PluginManagedLoginFlow? = null
        val input = AtomicReference<JsonElement?>(null)
        @Volatile
        var step: JsonObject? = null
        val leases = ConcurrentHashMap<String, Lease>()
        val arrived = ConcurrentHashMap<String, AtomicReference<String?>>()
        val signals = ConcurrentHashMap<String, CountDownLatch>()
    }

    private val states = ConcurrentHashMap<String, State>()

    private fun state(provider: String): State = states.getOrPut(provider) { State() }

    fun begin(flow: PluginManagedLoginFlow) {
        val state = state(flow.provider)
        state.flow = flow
        state.input.set(null)
        state.step = null
    }

    fun end(provider: String) {
        val state = states[provider] ?: return
        state.flow = null
        state.input.set(null)
        state.step = null
        state.leases.values.forEach { runCatching { it.server.close() } }
        state.leases.clear()
        state.arrived.clear()
        state.signals.clear()
    }

    /** 插件发布的登录步骤，供 UI 轮询。 */
    fun step(provider: String): JsonObject? = states[provider]?.step

    fun active(provider: String): PluginManagedLoginFlow? = states[provider]?.flow

    fun context(provider: String): JsonElement {
        val flow = state(provider).flow
            ?: throw PluginCallException(WireError("当前没有进行中的托管登录", code = "unsupported"))
        return buildJsonObject {
            put("provider", flow.provider)
            put("flow", flow.flow)
            put("methodIndex", flow.methodIndex)
            put("interaction", flow.interaction)
            put("expiresAt", flow.expiresAt)
            put("remainingMs", (flow.expiresAt - System.currentTimeMillis()).coerceAtLeast(0))
            put("authorizationOrigins", JsonArray(flow.authorizationOrigins.map { JsonPrimitive(it) }))
        }
    }

    fun offerInput(provider: String, input: JsonElement) {
        state(provider).input.set(input)
    }

    fun takeInput(provider: String): JsonElement {
        val state = state(provider)
        state.flow ?: throw PluginCallException(WireError("当前没有进行中的托管登录", code = "unsupported"))
        return state.input.getAndSet(null)
            ?: throw PluginCallException(WireError("当前登录输入已被读取，不能重复使用", code = "conflict", status = 409))
    }

    fun publishStep(provider: String, step: JsonObject) {
        state(provider).step = step
    }

    fun openLoopback(provider: String, profile: String, expected: String): Lease {
        val state = state(provider)
        state.flow ?: throw PluginCallException(WireError("当前没有进行中的托管登录", code = "unsupported"))
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val leaseId = Base64.getUrlEncoder().withoutPadding().encodeToString(
            (provider + ":" + profile + ":" + expected + ":" + System.nanoTime()).toByteArray(),
        ).take(22)
        val lease = Lease(
            leaseId = leaseId,
            callbackUrl = "http://127.0.0.1:${server.localPort}/callback",
            expected = expected,
            expiresAt = System.currentTimeMillis() + LOOPBACK_TTL_MS,
            server = server,
        )
        val arrived = AtomicReference<String?>(null)
        val signal = CountDownLatch(1)
        state.leases[leaseId] = lease
        state.arrived[leaseId] = arrived
        state.signals[leaseId] = signal
        Thread({ serve(lease, arrived, signal) }, "a2a-login-loopback-$leaseId").apply { isDaemon = true }.start()
        return lease
    }

    fun closeLoopback(leaseId: String): Boolean {
        var closed = false
        states.values.forEach { state ->
            state.leases.remove(leaseId)?.let { lease ->
                runCatching { lease.server.close() }
                closed = true
            }
            state.arrived.remove(leaseId)
            state.signals.remove(leaseId)?.let { it.countDown() }
        }
        return closed
    }

    fun awaitCallback(provider: String, leaseId: String, timeoutMs: Long): String? {
        val state = state(provider) ?: return null
        val signal = state.signals[leaseId] ?: return null
        signal.await(timeoutMs, TimeUnit.MILLISECONDS)
        return state.arrived[leaseId]?.get()
    }

    /** 取消某家的全部回调租约（UI 关闭对话框时调用）。 */
    fun cancel(provider: String) = end(provider)

    private fun serve(lease: Lease, arrived: AtomicReference<String?>, signal: CountDownLatch) {
        try {
            lease.server.soTimeout = 60_000
            while (!lease.server.isClosed) {
                val socket = runCatching { lease.server.accept() }.getOrNull() ?: break
                val url = socket.use { client ->
                    val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
                    val requestLine = reader.readLine().orEmpty()
                    drainHeaders(reader)
                    val resolved = resolveCallback(lease, requestLine)
                    respond(client.getOutputStream(), if (resolved != null) 200 else 400)
                    resolved
                }
                if (url != null) {
                    arrived.set(url)
                    signal.countDown()
                    break
                }
            }
        } finally {
            runCatching { lease.server.close() }
        }
    }

    private fun resolveCallback(lease: Lease, requestLine: String): String? {
        val parts = requestLine.split(' ')
        if (parts.size < 2 || !parts[0].equals("GET", ignoreCase = true)) return null
        val target = parts[1]
        if (!target.startsWith("/callback")) return null
        val query = target.substringAfter('?', "")
        val state = query.split('&').firstOrNull { it.startsWith("state=") }
            ?.substringAfter('=')?.let { URLDecoder.decode(it, "UTF-8") }
        if (lease.expected.isNotEmpty() && state != lease.expected) return null
        return lease.callbackUrl + (if (query.isEmpty()) "" else "?$query")
    }

    private fun drainHeaders(reader: BufferedReader) {
        while (true) {
            val line = reader.readLine() ?: return
            if (line.isEmpty()) return
        }
    }

    private fun respond(stream: OutputStream, status: Int) {
        val body = if (status == 200) {
            "<!doctype html><meta charset=\"utf-8\"><title>登录完成</title><p>登录已完成，请返回 Agent2API。"
        } else {
            "<!doctype html><meta charset=\"utf-8\"><title>登录失败</title><p>回调参数无效，请重新登录。"
        }
        val head = "HTTP/1.1 $status ${if (status == 200) "OK" else "Bad Request"}\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n" +
            "Connection: close\r\n\r\n"
        stream.write(head.toByteArray(Charsets.UTF_8))
        stream.write(body.toByteArray(Charsets.UTF_8))
        stream.flush()
    }

    private const val LOOPBACK_TTL_MS = 10 * 60 * 1000L
}
