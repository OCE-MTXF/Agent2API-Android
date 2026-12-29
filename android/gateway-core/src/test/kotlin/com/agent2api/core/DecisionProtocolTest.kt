package com.agent2api.core

import com.agent2api.provider.DecisionProtocol
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 决策协议：入站校验、Decisions↔System One 双向请求与响应翻译。 */
class DecisionProtocolTest {

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

    private val decisionsBody = json(
        """{"model":"gpt-test","input":{"messages":[{"role":"user","content":"今天天气"}]},""" +
            """"questions":[{"name":"pick_skill","type":"choice","instructions":"选择要执行的技能",""" +
            """"choices":[{"value":"search_web","label":"联网搜索"},{"value":"calc","label":"计算"}]},""" +
            """{"name":"use_web","type":"predicate","instructions":"是否需要联网"}]}""",
    )

    private val systemOneBody = json(
        """{"model":"gpt-test","state":{"messages":[{"role":"user","content":"今天天气"}]},""" +
            """"questions":{"pick_skill":{"type":"choice","instructions":"选择技能","criteria":["search_web","calc"]},""" +
            """"use_web":{"type":"noul","instructions":"是否需要联网"}}}""",
    )

    @Test
    fun decisionsToSystemOneTranslatesStateAndQuestions() {
        val out = DecisionProtocolCodec.translateRequest(
            decisionsBody,
            DecisionProtocol.DECISIONS,
            DecisionProtocol.SYSTEM_ONE,
            "gpt-upstream",
        )

        assertEquals("gpt-upstream", out.payload["model"]?.jsonPrimitive?.content)
        assertNotNull(out.payload["state"])
        val questions = out.payload["questions"]?.jsonObject
        assertNotNull(questions)
        assertEquals(setOf("pick_skill", "use_web"), questions!!.keys)
        assertEquals("choice", questions["pick_skill"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
        assertEquals("noul", questions["use_web"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
    }

    @Test
    fun systemOneToDecisionsTranslatesQuestionsArray() {
        val out = DecisionProtocolCodec.translateRequest(
            systemOneBody,
            DecisionProtocol.SYSTEM_ONE,
            DecisionProtocol.DECISIONS,
            "gpt-upstream",
        )

        assertEquals("gpt-upstream", out.payload["model"]?.jsonPrimitive?.content)
        assertNotNull(out.payload["input"])
        val questions = out.payload["questions"]?.jsonArray
        assertNotNull(questions)
        assertEquals(2, questions!!.size)
    }

    @Test
    fun passthroughResponseRewritesRequestedModel() {
        val body = json(
            """{"model":"gpt-upstream","answers":[{"type":"choice","name":"pick_skill","choice":"search_web"}],""" +
                """"usage":{"input_tokens":7,"output_tokens":2}}""",
        )
        val out = DecisionProtocolCodec.translateResponse(
            body,
            DecisionContext.passthrough(DecisionProtocol.DECISIONS),
            "gpt-test",
        )
        assertEquals("gpt-test", out["model"]?.jsonPrimitive?.content)
        assertTrue(out["answers"] != null)
    }

    @Test
    fun decisionsResponseToSystemOneAnswers() {
        val body = json(
            """{"answers":[{"type":"choice","name":"pick_skill","choice":"search_web","confidence":0.87},""" +
                """{"type":"predicate","name":"use_web","probability":0.42}]}""",
        )
        val context = DecisionContext(DecisionProtocol.SYSTEM_ONE, DecisionProtocol.DECISIONS)
        val out = DecisionProtocolCodec.translateResponse(body, context, "gpt-test")
        val answers = out["answers"]?.jsonObject
        assertNotNull(answers)
        assertEquals("choice", answers!!["pick_skill"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
        assertEquals(0.42, answers["use_web"]?.jsonObject?.get("noul")?.jsonPrimitive?.content?.toDouble() ?: -1.0, 0.0001)
    }

    @Test
    fun rejectsPayloadsWithUnknownQuestionTypes() {
        val bad = json(
            """{"model":"m","input":{"messages":[{"role":"user","content":"x"}]},""" +
                """"questions":[{"name":"q","type":"mystery","instructions":"x"}]}""",
        )
        try {
            DecisionProtocolCodec.validate(DecisionProtocol.DECISIONS, bad)
            fail("应当拒绝未知题型")
        } catch (expected: DecisionProtocolException) {
            assertTrue(expected.message!!.contains("type"))
        }
    }

    /** 源实现按 `model.chars().count()` 编码点计数，emoji 等 astral 字符不能按 UTF-16 length 算成 2。 */
    @Test
    fun modelLengthIsCountedInUnicodeCodePoints() {
        val emojiModel = "🙂".repeat(256)
        val ok = json(
            """{"model":"$emojiModel","input":"hi",""" +
                """"questions":[{"name":"q","type":"predicate","instructions":"x"}]}""",
        )
        val normalized = DecisionProtocolCodec.validate(DecisionProtocol.DECISIONS, ok)
        assertEquals(emojiModel, normalized["model"]?.jsonPrimitive?.content)

        val tooLong = json(
            """{"model":"${"🙂".repeat(257)}","input":"hi",""" +
                """"questions":[{"name":"q","type":"predicate","instructions":"x"}]}""",
        )
        try {
            DecisionProtocolCodec.validate(DecisionProtocol.DECISIONS, tooLong)
            fail("应当拒绝超过 256 个码点的模型名")
        } catch (expected: DecisionProtocolException) {
            assertTrue(expected.message!!.contains("256"))
        }
    }

    /** 对齐源 `state_to_decisions_input`：非字符串 state 序列化为 JSON 文本。 */
    @Test
    fun systemOneToDecisionsStringifiesNonStringState() {
        val numeric = json(
            """{"model":"m","state":123,"questions":{"q":{"type":"noul","instructions":"i"}}}""",
        )
        val out = DecisionProtocolCodec.translateRequest(
            numeric,
            DecisionProtocol.SYSTEM_ONE,
            DecisionProtocol.DECISIONS,
            "gpt-upstream",
        )
        val input = out.payload["input"]!!
        assertTrue(input.jsonPrimitive.isString)
        assertEquals("123", input.jsonPrimitive.content)

        val boolean = json(
            """{"model":"m","state":true,"questions":{"q":{"type":"noul","instructions":"i"}}}""",
        )
        val boolOut = DecisionProtocolCodec.translateRequest(
            boolean,
            DecisionProtocol.SYSTEM_ONE,
            DecisionProtocol.DECISIONS,
            "gpt-upstream",
        )
        assertEquals("true", boolOut.payload["input"]?.jsonPrimitive?.content)

        val text = json(
            """{"model":"m","state":"hello","questions":{"q":{"type":"noul","instructions":"i"}}}""",
        )
        val textOut = DecisionProtocolCodec.translateRequest(
            text,
            DecisionProtocol.SYSTEM_ONE,
            DecisionProtocol.DECISIONS,
            "gpt-upstream",
        )
        assertEquals("hello", textOut.payload["input"]?.jsonPrimitive?.content)
    }

    /** box 题型无法转换到 Decisions 协议时必须报协议错误，用于端点映射 400。 */
    @Test
    fun systemOneBoxQuestionCannotTranslateToDecisions() {
        val box = json(
            """{"model":"m","state":"s","questions":{"q":{"type":"box","instructions":"i"}}}""",
        )
        try {
            DecisionProtocolCodec.translateRequest(
                box,
                DecisionProtocol.SYSTEM_ONE,
                DecisionProtocol.DECISIONS,
                "gpt-upstream",
            )
            fail("box 题型无法转换到 Decisions 协议")
        } catch (expected: DecisionProtocolException) {
            assertTrue(expected.message!!.contains("box"))
        }
    }
}
