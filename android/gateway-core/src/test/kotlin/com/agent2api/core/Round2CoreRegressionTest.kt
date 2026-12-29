package com.agent2api.core

import com.agent2api.provider.AccountErrorSemantic
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第二轮核心管线的黑盒回归：把 `StopNormalize`、`ToolSchemaDeref` 与账户语义判定
 * 当成对外可见的纯函数组合来验证。角度与单模块测试不同——这里只断言「组合后的
 * 可观察结果」，用于在组装顺序或副作用回归时报警。
 *
 * `$ref` 只能解析当前工具 `parameters` 根对象下的 `$defs` / `definitions`，因此 fixture
 * 里的定义都放在 parameters 内（与真实客户端生成的 schema 一致）。
 * 原始 JSON 用 `@` 代替 `$`，避免 Kotlin 字符串模板插值。
 */
class Round2CoreRegressionTest {

    private fun json(raw: String): JsonObject = Json.parseToJsonElement(raw.replace('@', '$')) as JsonObject

    /** 生产入口返回包装对象；测试只关心新请求体。 */
    private fun deref(body: JsonObject): JsonObject? = ToolSchemaDeref.derefToolsInBody(body)?.body

    private fun parametersOf(body: JsonObject): JsonObject =
        body["tools"]!!.jsonArray.single().jsonObject["function"]!!
            .jsonObject["parameters"]!!.jsonObject

    @Test
    fun derefThenStopEqualsStopThenDerefForNestedRefs() {
        val body = json(
            """{"model":"m","stop":"END",
               "messages":[{"role":"user","content":"hi"}],
               "tools":[{"type":"function","function":{"name":"lookup","parameters":{
                 "type":"object",
                 "@defs":{
                   "Outer":{"type":"object","properties":{"inner":{"@ref":"#/@defs/Inner"}}},
                   "Inner":{"type":"string"}
                 },
                 "properties":{"outer":{"@ref":"#/@defs/Outer"}}}}}],
               "definitions":{"ignored":{"type":"null"}}}""",
        )

        val derefFirst = deref(body)!!.let { StopNormalize.normalize(it)!! }
        val stopFirst = StopNormalize.normalize(body)!!.let { deref(it)!! }

        assertEquals("两种处理顺序应产生相同的可观察 JSON", derefFirst, stopFirst)
        val params = parametersOf(derefFirst)
        val outer = params["properties"]!!.jsonObject["outer"]!!.jsonObject
        val inner = outer["properties"]!!.jsonObject["inner"]!!.jsonObject
        assertEquals("嵌套引用应被传递展开", "string", inner["type"]!!.jsonPrimitive.content)
        assertNull("展开后不应保留下发用的定义容器", params["\$defs"])
        assertFalse(derefFirst.toString().contains("\$ref"))
        assertEquals("END", derefFirst["stop"]!!.jsonArray.single().jsonPrimitive.content)
        assertTrue("请求体其它字段应原样保留", derefFirst.containsKey("definitions"))
    }

    @Test
    fun bothTransformsAreIdempotentAfterFirstApplication() {
        val withDefs = json(
            """{"model":"m","stop":"S","tools":[{"type":"function","function":{"name":"lookup",
                "parameters":{"type":"object","@defs":{"X":{"type":"string"}},
                  "properties":{"x":{"@ref":"#/@defs/X"}}}}}],
               "@defs":{"TopLevel":{"type":"boolean"}}}""",
        )

        val derefOnce = deref(withDefs)!!
        assertNull("已无引用时再次展开应返回 null（无变化）", deref(derefOnce))

        val stopOnce = StopNormalize.normalize(withDefs)!!
        assertNull("已是数组后再次归一化应返回 null（无变化）", StopNormalize.normalize(stopOnce))
        assertTrue(stopOnce["stop"] is JsonArray)
        assertEquals("S", stopOnce["stop"]!!.jsonArray.single().jsonPrimitive.content)
    }

    @Test
    fun transformsDoNotLeakIntoMessagesOrSchemaPropertiesNamedStop() {
        val body = json(
            """{"model":"m","stop":"END",
               "messages":[{"role":"user","content":"x","stop":"nested-should-stay"}],
               "tools":[{"type":"function","function":{"name":"f","parameters":
                 {"type":"object","@defs":{"X":{"type":"integer"}},
                  "properties":{"stop":{"type":"string"},"x":{"@ref":"#/@defs/X"}}}}}]
               }""",
        )

        val result = StopNormalize.normalize(body)!!.let { deref(it)!! }

        assertEquals(
            "消息内部的 stop 字段不应被改写",
            "nested-should-stay",
            result["messages"]!!.jsonArray.single().jsonObject["stop"]!!.jsonPrimitive.content,
        )
        val properties = parametersOf(result)["properties"]!!.jsonObject
        assertEquals(
            "schema 里名为 stop 的属性应保持对象",
            "string",
            properties["stop"]!!.jsonObject["type"]!!.jsonPrimitive.content,
        )
        assertEquals(
            "schema 属性 x 应展开为 @defs/X 声明的类型",
            "integer",
            properties["x"]!!.jsonObject["type"]!!.jsonPrimitive.content,
        )
        assertEquals("END", result["stop"]!!.jsonArray.single().jsonPrimitive.content)
    }

    @Test
    fun unresolvedCircularRefIsPreservedAndCombinationStillNormalizesStop() {
        val body = json(
            """{"model":"m","stop":["A",""],
               "tools":[{"type":"function","function":{"name":"f","parameters":
                 {"type":"object","@defs":{"Node":{"type":"object",
                    "properties":{"next":{"@ref":"#/@defs/Node"}}}},
                  "properties":{"node":{"@ref":"#/@defs/Node"}}}}}]
               }""",
        )

        val result = deref(body)!!.let { StopNormalize.normalize(it)!! }

        val node = parametersOf(result)["properties"]!!.jsonObject["node"]!!.jsonObject
        assertEquals("object", node["type"]!!.jsonPrimitive.content)
        assertTrue(
            "自引用应被保留而不是无限展开",
            node.toString().contains("\$ref") ||
                node["properties"]!!.jsonObject.containsKey("next"),
        )
        assertEquals("空字符串 stop 应被过滤", 1, result["stop"]!!.jsonArray.size)
        assertEquals("A", result["stop"]!!.jsonArray.single().jsonPrimitive.content)
    }

    @Test
    fun noOpBodyStaysNullForBothTransforms() {
        val body = json("""{"model":"m","messages":[{"role":"user","content":"hi"}]}""")
        assertNull(deref(body))
        assertNull(StopNormalize.normalize(body))
        assertEquals(
            "纯函数不应改写输入",
            """{"model":"m","messages":[{"role":"user","content":"hi"}]}""",
            body.toString(),
        )
    }

    @Test
    fun explicitAccountSemanticBeatsDeclaredLookupAndCodeTable() {
        val declared: DeclaredSemanticLookup = { _, code ->
            if (code == "prov_scoped") AccountErrorSemantic.VERIFICATION_REQUIRED else null
        }
        val error = GatewayError(
            status = 403,
            message = "denied",
            code = "prov_scoped",
            accountSemantic = AccountErrorSemantic.QUOTA_EXHAUSTED,
        )

        assertEquals(AccountErrorSemantic.QUOTA_EXHAUSTED, AccountErrorSemantics.semanticForError("p", error, declared))
        assertFalse(AccountErrorSemantics.isReloginRequired("p", error, declared))

        val declaredOnly = error.copy(accountSemantic = null)
        assertEquals(
            AccountErrorSemantic.VERIFICATION_REQUIRED,
            AccountErrorSemantics.semanticForError("p", declaredOnly, declared),
        )
        assertTrue(AccountErrorSemantics.isVerificationRequired("p", "prov_scoped", declared))
    }

    @Test
    fun errorProvesAuthAliveRequires403AndExplicitOrUsageUnavailableSemantic() {
        assertTrue(
            "403 + usage_unavailable（无显式语义）证明登录态存活",
            AccountErrorSemantics.errorProvesAuthAlive(
                "p",
                GatewayError(status = 403, message = "x", code = "usage_unavailable"),
            ),
        )
        assertTrue(
            "403 + 声明待验证证明登录态存活",
            AccountErrorSemantics.errorProvesAuthAlive(
                "p",
                GatewayError(
                    status = 403,
                    message = "x",
                    code = "anything",
                    accountSemantic = AccountErrorSemantic.VERIFICATION_REQUIRED,
                ),
            ),
        )
        assertFalse(
            "显式语义非空时不再回落 usage_unavailable",
            AccountErrorSemantics.errorProvesAuthAlive(
                "p",
                GatewayError(
                    status = 403,
                    message = "x",
                    code = "usage_unavailable",
                    accountSemantic = AccountErrorSemantic.QUOTA_EXHAUSTED,
                ),
            ),
        )
        assertFalse(
            "401 即使语义是待验证也不能证明存活",
            AccountErrorSemantics.errorProvesAuthAlive(
                "p",
                GatewayError(
                    status = 401,
                    message = "x",
                    code = "usage_unavailable",
                    accountSemantic = AccountErrorSemantic.VERIFICATION_REQUIRED,
                ),
            ),
        )
        assertTrue(
            "403 + 声明无资格也应视为存活",
            AccountErrorSemantics.errorProvesAuthAlive(
                "p",
                GatewayError(status = 403, message = "x", code = "scoped"),
                declared = { _, _ -> AccountErrorSemantic.ACCOUNT_INELIGIBLE },
            ),
        )
    }

    @Test
    fun fromErrorBodyPrefersErrorObjectThenRootAndStopsOnInvalidValue() {
        assertEquals(
            AccountErrorSemantic.RELOGIN_REQUIRED,
            AccountErrorSemantics.fromErrorBody("""{"account_semantic":"relogin_required"}"""),
        )
        assertEquals(
            "error 对象没有语义时应继续读根对象",
            AccountErrorSemantic.NO_USAGE_RETRY,
            AccountErrorSemantics.fromErrorBody(
                """{"accountSemantic":"no_usage_retry","error":{"message":"boom"}}""",
            ),
        )
        assertNull(
            "error 对象里的非法语义应终止解析，不回落根对象",
            AccountErrorSemantics.fromErrorBody(
                """{"accountSemantic":"relogin_required","error":{"accountSemantic":"not-a-semantic"}}""",
            ),
        )
        assertNull(AccountErrorSemantics.fromErrorBody("""{"accountSemantic":"Relogin_Required"}"""))
        assertNull(AccountErrorSemantics.fromErrorBody(""))
        assertNull(AccountErrorSemantics.fromErrorBody("not-json"))
    }

    @Test
    fun gatewayErrorPayloadOmitsInternalSemanticButKeepsQuotaFields() {
        val error = GatewayError(
            status = 429,
            message = "quota",
            retryAfterSeconds = 30,
            resetAt = 1_700_000_120_000,
            accountSemantic = AccountErrorSemantic.QUOTA_EXHAUSTED,
        )
        val payload = error.payload(nowMs = 1_700_000_000_000)
        val inner = payload["error"]!!.jsonObject
        assertFalse("账户语义属于内部字段", inner.containsKey("accountSemantic"))
        assertFalse(inner.containsKey("account_semantic"))
        assertEquals("rate_limit_exceeded", inner["type"]!!.jsonPrimitive.content)
        assertEquals(1_700_000_120_000L, inner["reset_at"]!!.jsonPrimitive.content.toLong())
        assertEquals("quota", inner["message"]!!.jsonPrimitive.content)
        // 上游 account_error_semantics.rs:304 明确 QUOTA_EXHAUSTED 不属于 is_no_usage_retry；
        // 配额耗尽仍允许走用量查询/冷却，而 usage_not_configured 等语义才跳过用量重试。
        assertFalse(AccountErrorSemantics.isNoUsageRetry("p", "quota_exhausted"))
        assertTrue(AccountErrorSemantics.isNoUsageRetry("p", "usage_not_configured"))
    }
}
