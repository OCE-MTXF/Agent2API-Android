package com.agent2api.service.plugin

import dev.agent2api.provider.wasm.PluginCallException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `crypto.pow.solve` 宿主分发的行为测试：求解结果原样透传，PowSolver 的结构化错误码
 * 必须无损映射到插件 ABI 的 `WireError.code`（上游 wasm/rpc.rs 按 code 决定 HTTP 状态）。
 */
class PowDispatchTest {
    private val granted = setOf("crypto.pow.v1")

    private fun params(json: String): JsonObject = Json.parseToJsonElement(json) as JsonObject

    @Test
    fun missingCapabilityMapsToForbiddenWireCode() {
        val error = assertThrows(PluginCallException::class.java) {
            PowDispatch.solve(emptySet(), params("""{"algorithm":"cap_sha256","token":"t","c":1,"s":8,"d":1}"""))
        }.error
        assertEquals("forbidden", error.code)
        assertEquals("插件未获此能力授权", error.message)
        assertEquals(null, error.status)
    }

    @Test
    fun malformedParamsAndExpiredChallengeKeepStructuredPowCodes() {
        val bad = assertThrows(PluginCallException::class.java) {
            PowDispatch.solve(granted, params("""{"algorithm":"unknown"}"""))
        }.error
        assertEquals("bad_params", bad.code)

        val expired = assertThrows(PluginCallException::class.java) {
            PowDispatch.solve(
                granted,
                params("""{"algorithm":"cap_sha256","token":"0123456789abcdef","c":1,"s":8,"d":1,"expires":1}"""),
            )
        }.error
        assertEquals("pow_expired", expired.code)
        assertEquals("算力挑战已过期或有效期无效", expired.message)
    }

    @Test
    fun capSha256SolutionsAreReturnedAsJsonArray() {
        val result = PowDispatch.solve(
            granted,
            params("""{"algorithm":"cap_sha256","token":"0123456789abcdef","c":2,"s":8,"d":2}"""),
        ) as JsonObject
        assertEquals(listOf(781L, 2L), (result["solutions"] as JsonArray).map { it.toString().toLong() })
        assertTrue("answer" !in result)
    }

    @Test
    fun sha256PrefixSolutionIsReturnedAsLongArray() {
        val result = PowDispatch.solve(
            granted,
            params("""{"algorithm":"sha256_prefix","items":[{"prefix":"test-prefix:","target_hex":"bb9","max_nonce":1000}]}"""),
        ) as JsonObject
        assertEquals(listOf(42L), (result["solutions"] as JsonArray).map { it.toString().toLong() })
    }

    @Test
    fun keccakAliasReturnsAnswerScalar() {
        val expected = "4a05605e91737bac4a75b6a79048299a71ebc54b4ee94e06b6d33e407597dcd6"
        val result = PowDispatch.solve(
            granted,
            params("""{"algorithm":"deepseek_hash_v1","prefix":"salt_1700000000_","expected_hex":"$expected","max_answer":1000}"""),
        ) as JsonObject
        assertEquals(123L, result["answer"]?.toString()?.toLong())
        assertTrue("solutions" !in result)
    }

    @Test
    fun sha256PrefixUnsolvedMapsToPowUnsolved() {
        val error = assertThrows(PluginCallException::class.java) {
            PowDispatch.solve(
                granted,
                params("""{"algorithm":"sha256_prefix","items":[{"prefix":"x","target_hex":"00000000","max_nonce":16}]}"""),
            )
        }.error
        assertEquals("pow_unsolved", error.code)
        assertEquals("在预算范围内未找到有效解", error.message)
    }
}
