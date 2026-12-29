package com.agent2api.http

import com.agent2api.core.GatewayJson
import com.agent2api.core.SseFrame
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.toByteArray
import io.ktor.utils.io.writeFully
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * g8-stream 传输层回归：SseWriter 帧格式/心跳/异常传播、请求体上限（含 chunked）、
 * `/v1/responses` WebSocket 边收边发与流中断错误帧。
 */
class G8StreamTransportTest {

    @Test
    fun writeSseFormatsEventAndMultilineDataFrames() = runBlocking {
        val channel = ByteChannel(autoFlush = true)
        launch {
            channel.writeSse(
                flowOf(SseFrame(null, """{"a":1}"""), SseFrame("ping", "x\ny")),
                keepaliveMillis = 0L,
            )
            channel.flushAndClose()
        }
        assertEquals(
            "data: {\"a\":1}\n\nevent: ping\ndata: x\ndata: y\n\n",
            channel.toByteArray().toString(Charsets.UTF_8),
        )
    }

    @Test
    fun writeSseEmitsKeepaliveCommentsWhileWaitingForFrames() = runBlocking {
        val channel = ByteChannel(autoFlush = true)
        launch {
            channel.writeSse(
                flow {
                    delay(80)
                    emit(SseFrame(null, """{"ok":true}"""))
                },
                keepaliveMillis = 10L,
            )
            channel.flushAndClose()
        }
        val text = channel.toByteArray().toString(Charsets.UTF_8)
        assertTrue(text.contains(": keepalive\n\n"))
        assertTrue(text.endsWith("data: {\"ok\":true}\n\n"))
    }

    @Test
    fun writeSsePropagatesProducerFailureWithoutKeepalive() = runBlocking {
        val channel = ByteChannel(autoFlush = true)
        val failure = runCatching {
            channel.writeSse(
                flow {
                    emit(SseFrame(null, """{"a":1}"""))
                    throw IllegalStateException("boom")
                },
                keepaliveMillis = 0L,
            )
        }.exceptionOrNull()
        assertTrue("期望生产者异常原样抛出，实际 $failure", failure is IllegalStateException)
        assertEquals("boom", failure?.message)
    }

    @Test
    fun writeSsePropagatesProducerFailureInKeepaliveMode() = runBlocking {
        val channel = ByteChannel(autoFlush = true)
        val failure = runCatching {
            channel.writeSse(
                flow {
                    delay(30)
                    throw IllegalStateException("boom")
                },
                keepaliveMillis = 10L,
            )
        }.exceptionOrNull()
        assertTrue("期望心跳分支下生产者异常也原样抛出，实际 $failure", failure is IllegalStateException)
    }

    @Test
    fun writeJsonArrayFormatsEmptyAndNonEmptyStreams() = runBlocking {
        val empty = ByteChannel(autoFlush = true)
        empty.writeJsonArray(flowOf())
        empty.flushAndClose()
        assertEquals("[]\n", empty.toByteArray().toString(Charsets.UTF_8))

        val two = ByteChannel(autoFlush = true)
        two.writeJsonArray(flowOf(SseFrame(null, """{"a":1}"""), SseFrame("ignored", """{"b":2}""")))
        two.flushAndClose()
        assertEquals("[\n{\"a\":1},\n{\"b\":2}\n]\n", two.toByteArray().toString(Charsets.UTF_8))
    }

    @Test
    fun writeJsonArrayPropagatesProducerFailure() = runBlocking {
        val channel = ByteChannel(autoFlush = true)
        val failure = runCatching {
            channel.writeJsonArray(flow {
                emit(SseFrame(null, """{"a":1}"""))
                throw IllegalStateException("boom")
            })
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
    }

    @Test
    fun oversizedChunkedBodyIsRejectedWith413InsteadOfBuffering() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig(maxBodyBytes = 64)) }
        val big = "{\"model\":\"gpt-test\",\"messages\":[{\"role\":\"user\",\"content\":\"" +
            "x".repeat(200) + "\"}]}"
        val response = client.post("/v1/chat/completions") {
            header(HttpHeaders.Authorization, "Bearer sk-test")
            setBody(object : OutgoingContent.WriteChannelContent() {
                override val contentType: ContentType = ContentType.Application.Json
                override suspend fun writeTo(channel: ByteWriteChannel) {
                    channel.writeFully(big.toByteArray(Charsets.UTF_8))
                }
            })
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
        assertTrue(response.bodyAsText().contains("请求体过大"))
    }

    @Test
    fun webSocketTurnStreamsFramesIncrementally() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }
        val client = createClient { install(WebSockets) }
        val types = ArrayList<String>()
        client.webSocket(
            urlString = "/v1/responses",
            request = { header(HttpHeaders.Authorization, "Bearer sk-test") },
        ) {
            send(Frame.Text("""{"type":"response.create","model":"gpt-test","input":"hi"}"""))
            withTimeout(5_000) {
                for (frame in incoming) {
                    if (frame !is Frame.Text) continue
                    val obj = GatewayJson.parseToJsonElement(frame.readText()) as? JsonObject ?: continue
                    val type = (obj["type"] as? JsonPrimitive)?.content ?: ""
                    types += type
                    if (type == "response.completed") break
                }
            }
        }
        assertTrue("首帧 response.created 应在 completed 之前到达，实际 $types", types.contains("response.created"))
        assertTrue(types.contains("response.completed"))
        assertFalse(types.contains("error"))
    }

    @Test
    fun webSocketTurnSendsErrorFrameWhenUpstreamBreaksMidStream() = testApplication {
        val provider = FakeProvider().apply { streamFailure = IllegalStateException("upstream reset") }
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }
        val client = createClient { install(WebSockets) }
        val types = ArrayList<String>()
        client.webSocket(
            urlString = "/v1/responses",
            request = { header(HttpHeaders.Authorization, "Bearer sk-test") },
        ) {
            send(Frame.Text("""{"type":"response.create","model":"gpt-test","input":"hi"}"""))
            withTimeout(5_000) {
                for (frame in incoming) {
                    if (frame !is Frame.Text) continue
                    val obj = GatewayJson.parseToJsonElement(frame.readText()) as? JsonObject ?: continue
                    val type = (obj["type"] as? JsonPrimitive)?.content ?: ""
                    types += type
                    if (type == "error" || type == "response.failed") break
                }
            }
        }
        assertTrue("上游中途失败应下发 error 事件，实际 $types", types.contains("error"))
    }
}