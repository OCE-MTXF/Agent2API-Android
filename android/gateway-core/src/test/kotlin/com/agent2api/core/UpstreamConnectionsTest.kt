package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Upstream v3.7.6 `core/upstream/{connections,continuation,conversation_ids}.rs` behavior port.
 *
 * Every assertion is deterministic: time, id generators and routing keys are injected;
 * no network, no task-state persistence, no Gradle.
 */
class UpstreamConnectionsTest {

    // ── connections.rs ────────────────────────────────────────────

    @Test
    fun guardCountsRebindsAndReleasesWithoutGoingNegative() {
        var changed = 0
        var panel = 0
        val connections = Connections({ changed++ }, { panel++ })
        val guard = connections.acquire()

        assertEquals(emptyList<Pair<String, Long>>(), connections.snapshot())
        guard.rebind("alpha")
        assertEquals(listOf("alpha" to 1L), connections.snapshot())
        assertEquals(0, changed)
        assertEquals(1, panel)

        guard.rebind("alpha")
        assertEquals(listOf("alpha" to 1L), connections.snapshot())
        assertEquals(0, changed)
        assertEquals(1, panel)

        guard.rebind("beta")
        assertEquals(listOf("beta" to 1L), connections.snapshot())
        assertEquals(1, changed)
        assertEquals(3, panel)

        guard.close()
        assertEquals(emptyList<Pair<String, Long>>(), connections.snapshot())
        assertEquals(2, changed)
        assertEquals(4, panel)

        guard.close()
        assertEquals(2, changed)
        assertEquals(4, panel)
    }

    @Test
    fun tryRebindRejectsAtTheLimitWithoutTouchingCounts() {
        val connections = Connections()
        val first = connections.acquire()
        first.rebind("alpha")
        val second = connections.acquire()
        second.rebind("beta")

        assertFalse(second.tryRebind("alpha", 1L))
        assertEquals(listOf("alpha" to 1L, "beta" to 1L), connections.snapshot())
        assertEquals("beta", second.accountId)

        assertTrue(second.tryRebind("alpha", 2L))
        assertEquals(listOf("alpha" to 2L), connections.snapshot())
        assertEquals("alpha", second.accountId)
        assertTrue(second.tryRebind("alpha", 2L))
        assertEquals(listOf("alpha" to 2L), connections.snapshot())
        assertTrue(second.tryRebind("", 0L))
        assertEquals(listOf("alpha" to 1L), connections.snapshot())
        assertNull(second.accountId)
    }

    @Test
    fun handoffTransfersTheCountWithoutDoublingIt() {
        var panel = 0
        val connections = Connections(onPanelEvent = { panel++ })
        val guard = connections.acquire()
        guard.rebind("alpha")
        assertEquals(1, panel)

        val handed = guard.handoff()
        assertNull(guard.accountId)
        guard.close()
        assertEquals(listOf("alpha" to 1L), connections.snapshot())
        assertEquals(1, panel)

        handed.close()
        assertEquals(emptyList<Pair<String, Long>>(), connections.snapshot())
        assertEquals(2, panel)
    }

    @Test
    fun emptyAccountIdsAreNotCounted() {
        val connections = Connections()
        val guard = connections.acquire()
        guard.rebind("")
        assertNull(guard.accountId)
        assertEquals(emptyList<Pair<String, Long>>(), connections.snapshot())
        guard.rebind("alpha")
        guard.rebind("")
        assertEquals(emptyList<Pair<String, Long>>(), connections.snapshot())
    }

    // ── continuation.rs：六条判据与停机闸 ──────────────────────────

    private fun parts(
        text: String = "",
        reasoning: String = "",
        finish: String? = null,
        toolCalls: Boolean = false,
    ): UpstreamContinuation.TurnParts = UpstreamContinuation.TurnParts(
        text = text,
        reasoning = reasoning,
        hasToolCalls = toolCalls,
        finish = finish,
    )

    @Test
    fun completeAnswersAreNotFlagged() {
        for (text in listOf(
            "答案是 42。",
            "Totals: 3 items, 2 shipped, 1 returned.",
            "```rust\nfn main() {}\n```",
            "配置在 `~/.qoder-cn/settings.json`，改完重启即可",
            "- 第一步：打开面板\n- 第二步：点「刷新模型」",
        )) {
            assertFalse(
                "正常答复被判成截断（会重复输出并白花一轮配额）：$text",
                UpstreamContinuation.looksTruncated(parts(text, finish = "stop")),
            )
        }
    }

    @Test
    fun toolCallTurnsAreNeverContinued() {
        assertFalse(
            UpstreamContinuation.looksTruncated(parts("我把文件读完之后", finish = "length", toolCalls = true)),
        )
        assertTrue(
            UpstreamContinuation.looksTruncated(parts("我把文件读完之后", finish = "length")),
        )
    }

    @Test
    fun everyLengthAliasCountsAsTruncation() {
        for (alias in UpstreamContinuation.LENGTH_FINISH_ALIASES) {
            assertTrue("length 别名没认出来: $alias", UpstreamContinuation.isLengthFinish(alias))
            assertTrue("length 别名没点亮: $alias", UpstreamContinuation.looksTruncated(parts("就这样", finish = alias)))
        }
        assertTrue(UpstreamContinuation.isLengthFinish("LENGTH"))
        assertFalse(UpstreamContinuation.isLengthFinish("tool_calls"))
        assertFalse(UpstreamContinuation.isLengthFinish("content_filter"))
    }

    @Test
    fun emptyVisibleTextDependsOnTheReasoningChannel() {
        assertTrue(UpstreamContinuation.looksTruncated(parts(reasoning = "先分析题目，再考虑边界情况。")))
        assertFalse(UpstreamContinuation.looksTruncated(parts("   ")))
        assertTrue(UpstreamContinuation.looksTruncated(parts(reasoning = "思考", finish = "content_filter")))
    }

    @Test
    fun anUnclosedCodeFenceIsHardEvidence() {
        assertTrue(UpstreamContinuation.looksTruncated(parts("看这段：\n```python\ndef f():\n    return 1")))
        assertFalse(
            UpstreamContinuation.looksTruncated(parts("看这段：\n```python\ndef f():\n    return 1\n```")),
        )
    }

    @Test
    fun bracketChecksEndWithAnOpenGroupNotWithAStrayCloser() {
        assertFalse(UpstreamContinuation.looksTruncated(parts("先跑 (npm test) 再提交")))
        assertTrue(UpstreamContinuation.looksTruncated(parts("返回 {a: [1, 2}")))
        assertTrue(UpstreamContinuation.looksTruncated(parts("调用 compute(a, b")))
        assertFalse(UpstreamContinuation.looksTruncated(parts("这里有个坑) 以及另一个)")))
        assertTrue(UpstreamContinuation.looksTruncated(parts("嵌套 ( ( ( 还没关")))
    }

    @Test
    fun danglingTailsAreFlaggedButAPeriodIsNot() {
        for (text in listOf("总价包括：", "第一行 |", "等等...", "路径是 src\\", "注释 #", "下一项 -", "结果是 :", "表格单元 ｜")) {
            assertTrue("悬挂尾部没抓到: $text", UpstreamContinuation.looksTruncated(parts(text)))
        }
        assertFalse(UpstreamContinuation.looksTruncated(parts("结果是 42.")))
    }

    @Test
    fun aLongThinkWithAStoppedFragmentNeedsOneMoreRound() {
        val thinking = "分".repeat(200)
        assertTrue(UpstreamContinuation.looksTruncated(parts("好的", thinking)))
        assertFalse(UpstreamContinuation.looksTruncated(parts("好的，".repeat(20), thinking)))
        assertFalse(UpstreamContinuation.looksTruncated(parts("好的", "短思考")))
        assertFalse(UpstreamContinuation.looksTruncated(parts("收到。", thinking)))
    }

    @Test
    fun theVerdictReadsTheStitchedAnswerNotTheLastRound() {
        val first = parts("示例代码：\n```python\ndef solve():\n    return 42\n", finish = "stop")
        assertTrue(UpstreamContinuation.looksTruncated(first))
        val second = parts("```\n上面的函数返回 42。", finish = "stop")
        assertTrue(UpstreamContinuation.looksTruncated(second))

        val stitched = UpstreamContinuation.verdictOf(first.text + second.text, "", false, second)
        assertFalse(UpstreamContinuation.looksTruncated(stitched))

        val opening = UpstreamContinuation.verdictOf(first.text, "", false, first)
        assertTrue(UpstreamContinuation.looksTruncated(opening))
    }

    @Test
    fun aToolCallInTheCurrentRoundStopsTheChain() {
        val current = parts("接着写", finish = "stop", toolCalls = true)
        val verdict = UpstreamContinuation.verdictOf("前面已经写好的整段答案", "", false, current)
        assertTrue(verdict.hasToolCalls)
        assertFalse(UpstreamContinuation.looksTruncated(verdict))
    }

    @Test
    fun theRepeatGateIsStrictlyAboveHalf() {
        assertEquals(1.0, UpstreamContinuation.similarity("abcd", "abcd"), 1e-9)
        assertEquals(0.0, UpstreamContinuation.similarity("", "abcd"), 1e-9)
        assertTrue(UpstreamContinuation.isRepeat("接着写", "接着写下去"))
        assertFalse(UpstreamContinuation.isRepeat("abcd", "abxy"))
        assertEquals(0.5, UpstreamContinuation.similarity("abcd", "abxy"), 1e-9)
    }

    @Test
    fun similarityCountsCodePointsNotUtf16Units() {
        // 一个 emoji 在 Rust 里是一个 char；若按 UTF-16 单元算会把 1 个字符拆成 2 个。
        assertEquals(1.0, UpstreamContinuation.similarity("😀ab", "😀ab"), 1e-9)
        assertEquals(1.0 / 3.0, UpstreamContinuation.similarity("😀ab", "😀xy"), 1e-9)
    }

    @Test
    fun continuationAppendsThePartialThenTheInstruction() {
        val body = obj("""{"messages":[{"role":"user","content":"写一首诗"}]}""")
        val next = UpstreamContinuation.appendContinuation(body, "床前明月光，")!!
        val messages = next["messages"] as JsonArray
        assertEquals(3, messages.size)
        assertEquals("assistant", stringOf((messages[1] as JsonObject)["role"]))
        assertEquals("床前明月光，", stringOf((messages[1] as JsonObject)["content"]))
        assertEquals("user", stringOf((messages[2] as JsonObject)["role"]))
        assertEquals(UpstreamContinuation.CONTINUE_INSTRUCTION, stringOf((messages[2] as JsonObject)["content"]))
        // 输入不变
        assertEquals(1, (body["messages"] as JsonArray).size)
    }

    @Test
    fun anEmptyPartialDoesNotCreateAnEmptyAssistantTurn() {
        val body = obj("""{"messages":[{"role":"user","content":"继续"}]}""")
        val next = UpstreamContinuation.appendContinuation(body, "   ", reasoningOnly = true)!!
        val messages = next["messages"] as JsonArray
        assertEquals(2, messages.size)
        assertEquals(UpstreamContinuation.REASONING_ONLY_INSTRUCTION, stringOf((messages[1] as JsonObject)["content"]))

        assertNull(UpstreamContinuation.appendContinuation(obj("""{"prompt":"裸 prompt"}"""), "半截"))
    }

    @Test
    fun completionPartsReadTheAggregatedShape() {
        val body = obj(
            """{"choices":[{"message":{"role":"assistant","content":"半截","reasoning_content":"想了很久"},"finish_reason":"length"}]}""",
        )
        val parsed = UpstreamContinuation.partsOfCompletion(body)!!
        assertEquals("半截", parsed.text)
        assertEquals("想了很久", parsed.reasoning)
        assertEquals("length", parsed.finish)
        assertFalse(parsed.hasToolCalls)

        val alternative = obj("""{"choices":[{"message":{"content":"","reasoning":"思考"}}]}""")
        assertEquals("思考", UpstreamContinuation.partsOfCompletion(alternative)!!.reasoning)

        val withCalls = obj("""{"choices":[{"message":{"tool_calls":[{"id":"1"}]}}]}""")
        assertTrue(UpstreamContinuation.partsOfCompletion(withCalls)!!.hasToolCalls)
        assertNull(UpstreamContinuation.partsOfCompletion(obj("""{"choices":[]}""")))
    }

    @Test
    fun theStreamAccumulatorReadsDownstreamFrames() {
        val accumulator = UpstreamContinuation.TurnAccumulator()
        assertFalse(accumulator.pushFrame(frame("""{"choices":[{"delta":{"content":"前半"}}]}""")))
        assertFalse(accumulator.pushFrame(frame("""{"choices":[{"delta":{"content":"，后半"}}]}""")))
        assertFalse(accumulator.pushFrame(frame("""{"choices":[{"delta":{"reasoning_content":"思考"}}]}""")))
        assertFalse(accumulator.pushFrame(frame("""{"choices":[{"delta":{"tool_calls":[{"index":0}]}}]}""")))
        assertEquals("前半，后半", accumulator.parts().text)
        assertEquals("思考", accumulator.parts().reasoning)
        assertTrue(accumulator.parts().hasToolCalls)
        assertFalse(accumulator.sawError())

        assertTrue(accumulator.pushFrame(frame("""{"choices":[{"delta":{},"finish_reason":"length"}]}""")))
        assertEquals("length", accumulator.parts().finish)
        assertTrue(accumulator.sawFinishFrame())
        assertTrue(accumulator.pushFrame("data: [DONE]\n\n"))
        assertTrue(accumulator.sawDone())
    }

    @Test
    fun errorCommentAndUnparsableFramesAreClassified() {
        val error = UpstreamContinuation.TurnAccumulator()
        assertTrue(error.pushFrame(frame("""{"error":{"message":"上游断了","type":"proxy_error"}}""")))
        assertTrue(error.sawError())
        assertFalse(error.sawDone())

        val noisy = UpstreamContinuation.TurnAccumulator()
        assertFalse(noisy.pushFrame(": keepalive\n\n"))
        assertFalse(noisy.pushFrame("data: not json\n\n"))
        assertFalse(noisy.pushFrame(frame("""{"choices":[{"delta":{"content":"A"}}],"x":1}""")))
        assertEquals("A", noisy.parts().text)
    }

    @Test
    fun usageIsLastWinsPerRoundAndSummedAcrossRounds() {
        val accumulator = UpstreamContinuation.TurnAccumulator()
        accumulator.pushFrame(frame("""{"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":2}}"""))
        accumulator.pushFrame(
            frame("""{"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":9,"total_tokens":19}}"""),
        )
        assertEquals(9L, accumulator.tokens().completion)

        val rounds = listOf(
            UpstreamContinuation.UsageTokens(prompt = 10, completion = 9, total = 19, cacheRead = 4, credit = 0.25),
            UpstreamContinuation.UsageTokens(prompt = 20, completion = 5, total = 25, credit = 0.5),
        )
        val merged = UpstreamContinuation.sumTokens(rounds)
        assertEquals(30L, merged.prompt)
        assertEquals(14L, merged.completion)
        assertEquals(44L, merged.total)
        assertEquals(4L, merged.cacheRead)
        assertEquals(0.75, merged.credit!!, 1e-9)

        val usage = UpstreamContinuation.usageJson(merged)
        assertEquals(merged, UpstreamContinuation.extractUsage(usage))
        assertEquals(44L, UpstreamContinuation.tokensOfCompletion(obj("""{"usage":$usage}""")).total)
    }

    @Test
    fun usageExtractionUsesFirstPositiveAliasesAndKeepsExplicitZeroCredit() {
        val usage = obj(
            """{"prompt_tokens":0,"input_tokens":"10","completion_tokens":5,"cache_read_input_tokens":7,""" +
                """"cache_creation_input_tokens":3,"completion_tokens_details":{"reasoning_tokens":2},"credit":0}""",
        )
        val tokens = UpstreamContinuation.extractUsage(usage)!!
        assertEquals(10L, tokens.prompt)
        assertEquals(5L, tokens.completion)
        assertEquals(15L, tokens.total)
        assertEquals(7L, tokens.cacheRead)
        assertEquals(3L, tokens.cacheCreation)
        assertEquals(2L, tokens.reasoning)
        assertEquals(0.0, tokens.credit!!, 1e-9)

        assertNull(UpstreamContinuation.extractUsage(obj("""{"credit":-1}"""))!!.credit)
        assertNull(UpstreamContinuation.extractUsage(JsonPrimitive("nope")))
    }

    @Test
    fun roundsAreJoinedWithoutSeparators() {
        assertEquals("abc", UpstreamContinuation.joinText(listOf("ab", "c")))
        assertEquals("x", UpstreamContinuation.joinText(listOf("x")))
        assertEquals("", UpstreamContinuation.joinText(emptyList()))
    }

    @Test
    fun configuredContinuationCountBecomesRoundsIncludingTheFirst() {
        assertEquals(2, UpstreamContinuation.totalRoundsOf(1L))
        assertEquals(4, UpstreamContinuation.totalRoundsOf(3L))
        assertEquals(9, UpstreamContinuation.totalRoundsOf(8L))
        assertEquals(2, UpstreamContinuation.totalRoundsOf(0L))
        assertEquals(2, UpstreamContinuation.totalRoundsOf(-5L))
        assertEquals(1001, UpstreamContinuation.totalRoundsOf(5_000L))
        assertNull(UpstreamContinuation.plan(enabled = false, configuredContinuations = 3L))
        assertEquals(4, UpstreamContinuation.plan(enabled = true, configuredContinuations = 3L))
    }

    // ── conversation_ids.rs ──────────────────────────────────────

    @Test
    fun applyReplacesSameNameHeadersCaseInsensitively() {
        val ids = UpstreamConversationIds.ConversationIds("c", "t", "r")
        val headers = mutableListOf(
            "X-Conversation-ID" to "old",
            "x-conversation-id" to "old2",
            "Accept" to "json",
        )

        ids.apply(headers)

        assertEquals(
            listOf(
                "Accept" to "json",
                "X-Conversation-ID" to "c",
                "X-Conversation-Request-ID" to "t",
                "X-Root-Request-ID" to "r",
            ),
            headers,
        )
        assertEquals(headers, ids.applied(listOf("Accept" to "json")))
    }

    @Test
    fun resolveCreatesConversationAndTurnIdsFromInjectedGenerators() {
        var conversationIds = 0
        var messageIds = 0
        val body = obj("""{"model":"m","messages":[{"role":"user","content":"hi"}]}""")

        val result = UpstreamConversationIds.resolve(
            state = null,
            headers = emptyMap(),
            body = body,
            routingKey = "",
            nowMs = 1_000L,
            newConversationId = { conversationIds++; "conv-1" },
            newMessageId = { messageIds++; "msg-1" },
        )

        assertNull(result.error)
        val ids = result.ids!!
        assertEquals("conv-1", ids.conversation)
        assertEquals("msg-1", ids.turn)
        assertEquals("msg-1", ids.root)
        assertEquals(1, conversationIds)
        assertEquals(1, messageIds)

        val conversationRows = result.state["conversations"] as JsonArray
        assertEquals(1, conversationRows.size)
        val row = conversationRows[0] as JsonObject
        assertEquals("conv-1", stringOf(row["id"]))
        assertEquals(1_000L, (row["at"] as JsonPrimitive).content.toLong())
    }

    @Test
    fun resolveIsStableForTheSameRequestAndSeparatesTurnsForNewMessages() {
        val body = obj("""{"messages":[{"role":"user","content":"hi"}]}""")
        val next = obj("""{"messages":[{"role":"user","content":"hi"},{"role":"assistant","content":"hello"},{"role":"user","content":"again"}]}""")

        fun resolve(body: JsonObject) = UpstreamConversationIds.resolve(
            state = null,
            headers = emptyMap(),
            body = body,
            routingKey = "id:thread-1",
            nowMs = 10L,
            newConversationId = { "c" },
            newMessageId = { "m" },
        )

        val first = resolve(body)
        val same = resolve(body)
        assertEquals(first.ids, same.ids)
        assertEquals(
            keysOf(first.state, "conversations"),
            keysOf(same.state, "conversations"),
        )

        val second = resolve(next)
        assertEquals("同一会话（routing id）", first.ids!!.conversation, second.ids!!.conversation)
        assertEquals(keysOf(first.state, "conversations"), keysOf(second.state, "conversations"))
        assertNotEquals("新一轮消息应有新的轮次键", keysOf(first.state, "turns"), keysOf(second.state, "turns"))
    }

    @Test
    fun explicitHeadersWinAndSkipEveryGenerator() {
        var conversationIds = 0
        var messageIds = 0
        val headers = mapOf(
            "X-Conversation-ID" to "  conv-explicit ",
            "X-Conversation-Request-ID" to "turn-explicit",
            "X-Root-Request-ID" to "root-explicit",
        )
        val result = UpstreamConversationIds.resolve(
            state = null,
            headers = headers,
            body = obj("""{"messages":[{"role":"user","content":"hi"}]}"""),
            routingKey = "",
            nowMs = 5L,
            newConversationId = { conversationIds++; "generated" },
            newMessageId = { messageIds++; "generated" },
        )

        assertEquals("conv-explicit", result.ids!!.conversation)
        assertEquals("turn-explicit", result.ids!!.turn)
        assertEquals("root-explicit", result.ids!!.root)
        assertEquals(0, conversationIds)
        assertEquals(0, messageIds)
    }

    @Test
    fun invalidExplicitHeadersFallBackToTheContentHash() {
        for (invalid in listOf("bad\u0001id", "é", "x".repeat(257), "   ")) {
            val result = UpstreamConversationIds.resolve(
                state = null,
                headers = mapOf("x-conversation-id" to invalid),
                body = obj("""{"messages":[{"role":"user","content":"hi"}]}"""),
                routingKey = "",
                nowMs = 1L,
                newConversationId = { "fallback-conv" },
                newMessageId = { "fallback-msg" },
            )
            assertEquals("fallback-conv", result.ids!!.conversation)
        }
        assertNull(UpstreamConversationIds.headerText(mapOf("x-conversation-id" to "   "), "x-conversation-id"))
        assertEquals("ok", UpstreamConversationIds.headerText(mapOf("X-Conversation-ID" to " ok "), "x-conversation-id"))
    }

    @Test
    fun touchEvictsExpiredRowsAndEnforcesTheCapacity() {
        val bodyOne = obj("""{"messages":[{"role":"user","content":"one"}]}""")
        val bodyTwo = obj("""{"messages":[{"role":"user","content":"two"}]}""")
        val first = UpstreamConversationIds.resolve(
            null, emptyMap(), bodyOne, "", 0L, { "c1" }, { "m1" },
        )
        val second = UpstreamConversationIds.resolve(
            first.state, emptyMap(), bodyTwo, "", UpstreamConversationIds.CONVERSATION_TTL_MS + 1L, { "c2" }, { "m2" },
        )
        val rows = second.state["conversations"] as JsonArray
        assertEquals(1, rows.size)
        assertEquals("c2", stringOf((rows[0] as JsonObject)["id"]))

        var state = buildJsonObject { putJsonArray("conversations") {} }
        for (key in listOf("k1", "k2", "k3")) {
            state = UpstreamConversationIds.touch(
                state, "conversations", key, null, 0L,
                UpstreamConversationIds.CONVERSATION_TTL_MS, 2,
            ) { "id-$key" }
        }
        val capped = (state["conversations"] as JsonArray).map { stringOf((it as JsonObject)["key"]) }
        assertEquals(listOf("k2", "k3"), capped)
    }

    @Test
    fun aMalformedStoredRowIsReportedAsTheUpstreamTurnError() {
        val body = obj("""{"messages":[{"role":"user","content":"hi"}]}""")
        val created = UpstreamConversationIds.resolve(
            null, emptyMap(), body, "", 1L, { "c1" }, { "m1" },
        )
        val withoutId = ((created.state["turns"] as JsonArray)[0] as JsonObject)
            .filterKeys { it != "id" }
        val brokenState = JsonObject(created.state + ("turns" to JsonArray(listOf(JsonObject(withoutId)))))

        val again = UpstreamConversationIds.resolve(
            brokenState, emptyMap(), body, "", 2L, { "c2" }, { "m2" },
        )
        assertNull(again.ids)
        assertEquals("上游轮次标识保存失败", again.error)
    }

    @Test
    fun canonicalJsonSortsKeysAndEscapesLikeSerdeJson() {
        assertEquals(
            """{"a":1,"b":[true,null,"x"]}""",
            UpstreamConversationIds.canonicalJson(obj("""{"b":[true,null,"x"],"a":1}""")),
        )
        assertEquals(
            "\"line\\nquote\\\"\\\\\"",
            UpstreamConversationIds.canonicalJson(JsonPrimitive("line\nquote\"\\")),
        )
    }

    // ── helpers ─────────────────────────────────────────────────

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

    private fun frame(payload: String): String = "data: $payload\n\n"

    private fun stringOf(element: JsonElement?): String? =
        (element as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun keysOf(state: JsonObject, list: String): List<String> =
        (state[list] as JsonArray).map { stringOf((it as JsonObject)["key"]) ?: "" }
}
