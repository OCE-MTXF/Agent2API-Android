package com.agent2api.service.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatSseParserTest {

    @Test
    fun parsesContentReasoningAndFinish() {
        val text = buildString {
            append("data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"想\"}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5}}\n\n")
            append("data: [DONE]\n\n")
        }
        val chunks = ChatSseParser.parse(text).chunks
        assertEquals(listOf("你好"), ProviderChunkList.texts(chunks))
        assertEquals(listOf("想"), ProviderChunkList.reasonings(chunks))
        assertTrue(chunks.any { it is com.agent2api.provider.ProviderChunk.Finish && it.reason == "stop" })
        val usage = chunks.filterIsInstance<com.agent2api.provider.ProviderChunk.Usage>().single()
        assertEquals(3, usage.promptTokens)
        assertEquals(2, usage.completionTokens)
        assertEquals(5, usage.totalTokens)
    }

    @Test
    fun toleratesSplitFramesWithoutTrailingDone() {
        val text = "data: {\"choices\":[{\"delta\":{\"content\":\"a\"}}]}\n\ndata: {\"choices\":[{\"delta\":{\"content\":\"b\"}}]}\n"
        val chunks = ChatSseParser.parse(text).chunks
        assertEquals(listOf("a", "b"), ProviderChunkList.texts(chunks))
    }

    @Test
    fun ignoresNonDataLinesAndMalformedPayloads() {
        val text = ": keepalive\n\nevent: ping\n\ndata: not-json\n\n data: {\"choices\":[]}\n\n"
        assertTrue(ChatSseParser.parse(text).chunks.isEmpty())
    }

    @Test
    fun aggregatorBuildsResponseWithToolCalls() {
        val text = buildString {
            append("data: {\"choices\":[{\"delta\":{\"content\":\"答\"}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"function\":{\"name\":\"read\",\"arguments\":\"{\\\"p\\\":\"}}]}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"1}\"}}]}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n")
        }
        val aggregator = ChatAggregator()
        ChatSseParser.parse(text).chunks.forEach(aggregator::accept)
        val response = aggregator.response()
        assertEquals("答", response.content)
        assertEquals(1, response.toolCalls.size)
        assertEquals("call_1", response.toolCalls[0].id)
        assertEquals("read", response.toolCalls[0].name)
        assertEquals("{\"p\":1}", response.toolCalls[0].arguments)
        assertEquals("tool_calls", response.finishReason)
    }

    @Test
    fun aggregatorWithoutContentIsEmptyResponse() {
        assertNull(ChatAggregator().response().content)
        assertNotNull(ChatAggregator().response())
    }
}

/** 小工具：按序取文本片段。 */
private object ProviderChunkList {
    fun texts(chunks: List<com.agent2api.provider.ProviderChunk>): List<String> =
        chunks.filterIsInstance<com.agent2api.provider.ProviderChunk.Text>().map { it.text }

    fun reasonings(chunks: List<com.agent2api.provider.ProviderChunk>): List<String> =
        chunks.filterIsInstance<com.agent2api.provider.ProviderChunk.Reasoning>().map { it.text }
}
