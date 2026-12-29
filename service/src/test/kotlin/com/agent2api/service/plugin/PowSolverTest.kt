package com.agent2api.service.plugin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PowSolverTest {
    private val allowed = setOf(PowSolver.CAPABILITY)
    private val now = 1_700_000_000_000L

    private fun solve(
        json: String,
        capabilities: Set<String> = allowed,
        nowMs: Long = now,
        deadlineMs: Long? = null,
        cancelled: () -> Boolean = { false },
    ): JsonObject = PowSolver.solve(
        capabilities = capabilities,
        params = Json.parseToJsonElement(json),
        nowMs = nowMs,
        deadlineMs = deadlineMs,
        cancelled = cancelled,
    )

    private fun JsonObject.solutions(): List<Long> =
        (this["solutions"] as JsonArray).map { (it as JsonPrimitive).content.toLong() }

    private fun JsonObject.answer(): Long = (this["answer"] as JsonPrimitive).content.toLong()

    private fun assertPowError(expectedMessage: String, expectedCode: String, block: () -> Unit) {
        var thrown: PowSolver.PowException? = null
        try {
            block()
        } catch (error: PowSolver.PowException) {
            thrown = error
        }
        assertNotNull("expected PowException: $expectedMessage", thrown)
        assertEquals(expectedMessage, thrown!!.message)
        assertEquals(expectedCode, thrown.code)
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    @Test
    fun contractMatchesUpstreamShape() {
        val contract = PowSolver.contract()
        assertEquals("crypto.pow.v1", contract["capability"]?.let { (it as JsonPrimitive).content })
        assertEquals("crypto.pow.solve", contract["method"]?.let { (it as JsonPrimitive).content })
        assertEquals(
            listOf("cap_sha256", "sha256_prefix", "keccak256_match", "deepseek_hash_v1"),
            (contract["algorithms"] as JsonArray).map { (it as JsonPrimitive).content },
        )
        val limits = contract["limits"] as JsonObject
        val expected = mapOf(
            "maxConcurrent" to 4L,
            "maxSeconds" to 60L,
            "maxHashes" to 8_000_000L,
            "maxDifficulty" to 2_000_000L,
            "maxItems" to 100L,
            "maxPrefixBytes" to 512L,
            "maxHexPrefixNibbles" to 8L,
            "maxNoncePerItem" to 4_000_000L,
        )
        assertEquals(expected.keys, limits.keys)
        for ((key, value) in expected) {
            assertEquals(key, value, (limits[key] as JsonPrimitive).content.toLong())
        }
    }

    @Test
    fun prngMatchesUpstreamFnvAndXorshiftVectors() {
        assertEquals("40832e47", PowSolver.prng("ab1", 8))
        assertEquals(
            "948dea2910d3076d77ed7132e0a0e73774895b94a0857949fa278d7f7a857fdb",
            PowSolver.prng("x", 64),
        )
    }

    @Test
    fun capSha256MatchesIndependentVectors() {
        val result = solve(
            """{"algorithm":"cap_sha256","token":"0123456789abcdef","c":2,"s":8,"d":2}""",
        )
        assertEquals(listOf(781L, 2L), result.solutions())
    }

    @Test
    fun capSha256NestedChallengeAndTopLevelPrecedence() {
        val nested = solve(
            """{"algorithm":"cap_sha256","token":"deadbeef","challenge":{"c":1,"s":16,"d":1}}""",
        )
        assertEquals(listOf(31L), nested.solutions())

        // A present top-level value wins over the nested challenge and is not replaced on failure.
        assertPowError("cap_sha256 挑战数量 c 必须在 1–100 之间", PowSolver.CODE_BAD_PARAMS) {
            solve(
                """{"algorithm":"cap_sha256","token":"deadbeef","c":0,"challenge":{"c":1,"s":16,"d":1}}""",
            )
        }
        assertPowError("cap_sha256 盐长度 s 必须在 1–64 之间", PowSolver.CODE_BAD_PARAMS) {
            solve(
                """{"algorithm":"cap_sha256","token":"deadbeef","challenge":{"c":1,"s":0,"d":1}}""",
            )
        }
        assertPowError("cap_sha256 难度 d 必须在 1–4 之间", PowSolver.CODE_BAD_PARAMS) {
            solve(
                """{"algorithm":"cap_sha256","token":"deadbeef","challenge":{"c":1,"s":16,"d":5}}""",
            )
        }
    }

    @Test
    fun prefixSha256MatchesIndependentVectors() {
        val result = solve(
            """{"algorithm":"sha256_prefix","items":[{"prefix":"test-prefix:","target_hex":"bb9","max_nonce":1000}]}""",
        )
        assertEquals(listOf(42L), result.solutions())

        val uppercase = solve(
            """{"algorithm":"sha256_prefix","items":[{"prefix":"test-prefix:","target_hex":"BB9","max_nonce":1000}]}""",
        )
        assertEquals(listOf(42L), uppercase.solutions())
    }

    @Test
    fun prefixSha256SupportsEmptyPrefixUnicodeAndMultipleItems() {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val unicodePrefix = "中文前缀:"
        val unicodeTarget = digest.digest((unicodePrefix + "555").toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(5)
        val result = solve(
            """
            {"algorithm":"sha256_prefix","items":[
              {"prefix":"","target_hex":"59944","max_nonce":12346},
              {"prefix":"中文前缀:","target_hex":"$unicodeTarget","max_nonce":1000},
              {"prefix":"a","target_hex":"20377"}
            ]}
            """.trimIndent(),
        )
        assertEquals(listOf(12345L, 555L, 7L), result.solutions())
    }

    @Test
    fun prefixSha256UnsolvedIsReported() {
        assertPowError("在预算范围内未找到有效解", PowSolver.CODE_UNSOLVED) {
            solve(
                """{"algorithm":"sha256_prefix","items":[{"prefix":"pow-unsolved:","target_hex":"ffffffff","max_nonce":1000}]}""",
            )
        }
    }

    @Test
    fun keccak23MatchesIndependentVectorsAtBlockBoundaries() {
        assertEquals(
            "e594808bc5b7151ac160c6d39a02e0a8e261ed588578403099e3561dc40c26b3",
            hex(PowSolver.keccak23Hash(ByteArray(0))),
        )
        assertEquals(
            "f841106c601ce9be9bc38525e90d4178d47f21dd8eb9f238fc55ffaa4ca94506",
            hex(PowSolver.keccak23Hash("abc".toByteArray(Charsets.UTF_8))),
        )
        assertEquals(
            "83b37f61450bade766525ba50e2989c301c7a6e1dea2a3b75a7ea76c95d220ab",
            hex(PowSolver.keccak23Hash(ByteArray(135) { 'x'.code.toByte() })),
        )
        assertEquals(
            "d64717c313c6ddbabebdfc6de1c25ba66f04ff0b9d8f95ad0b1c7acb8fb9e564",
            hex(PowSolver.keccak23Hash(ByteArray(136) { 'y'.code.toByte() })),
        )
        assertEquals(
            "99b41bd1ea50dbb2434d524ec949ae7e2d70c4ebd2b8735d5106ac4cfc37edc2",
            hex(PowSolver.keccak23Hash(ByteArray(137) { 'z'.code.toByte() })),
        )
    }

    @Test
    fun keccak256MatchSolvesUpstreamVectorAndAlias() {
        val expected = "4a05605e91737bac4a75b6a79048299a71ebc54b4ee94e06b6d33e407597dcd6"
        val match = solve(
            """{"algorithm":"keccak256_match","prefix":"salt_1700000000_","expected_hex":"$expected","max_answer":1000}""",
        )
        assertEquals(123L, match.answer())
        val alias = solve(
            """{"algorithm":"deepseek_hash_v1","prefix":"salt_1700000000_","expected_hex":"$expected","max_answer":1000}""",
        )
        assertEquals(123L, alias.answer())
    }

    @Test
    fun keccak256MatchUnsolvedAndUppercaseHex() {
        val expected = "4A05605E91737BAC4A75B6A79048299A71EBC54B4EE94E06B6D33E407597DCD6"
        assertEquals(
            123L,
            solve(
                """{"algorithm":"keccak256_match","prefix":"salt_1700000000_","expected_hex":"$expected","max_answer":200}""",
            ).answer(),
        )
        assertPowError("在预算范围内未找到有效解", PowSolver.CODE_UNSOLVED) {
            solve(
                """{"algorithm":"keccak256_match","prefix":"a_","expected_hex":"${"0".repeat(64)}","max_answer":100}""",
            )
        }
    }

    @Test
    fun missingCapabilityIsForbiddenBeforeParsing() {
        assertPowError("插件未获此能力授权", PowSolver.CODE_FORBIDDEN) {
            solve("""{"algorithm":"not-an-algorithm"}""", capabilities = emptySet())
        }
        assertPowError("插件未获此能力授权", PowSolver.CODE_FORBIDDEN) {
            PowSolver.solve(emptySet(), Json.parseToJsonElement("[]"), nowMs = now)
        }
    }

    @Test
    fun malformedTopLevelParamsMatchUpstreamMessages() {
        assertPowError("算力参数必须是 JSON 对象", PowSolver.CODE_BAD_PARAMS) {
            solve("[]")
        }
        assertPowError("算力参数必须是 JSON 对象", PowSolver.CODE_BAD_PARAMS) {
            solve("null")
        }
        assertPowError("缺少 algorithm 字段", PowSolver.CODE_BAD_PARAMS) {
            solve("{}")
        }
        assertPowError("缺少 algorithm 字段", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":123}""")
        }
        assertPowError("不支持的算力算法", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"sha256"}""")
        }
        assertPowError("expires 必须是毫秒时间戳整数", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"keccak256_match","expires":"1000"}""")
        }
        assertPowError("expires 必须是毫秒时间戳整数", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"keccak256_match","expires":1.5}""")
        }
        // `expires` is parsed before algorithm-specific fields, just like upstream.
        assertPowError("expires 必须是毫秒时间戳整数", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"cap_sha256","expires":true}""")
        }
    }

    @Test
    fun capSha256ValidationMessages() {
        assertPowError("cap_sha256 token 无效", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"cap_sha256","token":"","c":1,"s":1,"d":1}""")
        }
        assertPowError("cap_sha256 token 无效", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"cap_sha256","token":"xyz","c":1,"s":1,"d":1}""")
        }
        assertPowError("cap_sha256 token 无效", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"cap_sha256","token":"${"a".repeat(257)}","c":1,"s":1,"d":1}""")
        }
        assertPowError("cap_sha256 挑战数量 c 必须在 1–100 之间", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"cap_sha256","token":"ab","c":101,"s":1,"d":1}""")
        }
        assertPowError("cap_sha256 盐长度 s 必须在 1–64 之间", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"cap_sha256","token":"ab","c":1,"s":65,"d":1}""")
        }
        assertPowError("cap_sha256 难度 d 必须在 1–4 之间", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"cap_sha256","token":"ab","c":1,"s":1,"d":0}""")
        }
        // Strings, floats and negatives are not JSON u64 integers.
        assertPowError("cap_sha256 挑战数量 c 必须在 1–100 之间", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"cap_sha256","token":"ab","c":"1","s":1,"d":1}""")
        }
        assertPowError("cap_sha256 挑战数量 c 必须在 1–100 之间", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"cap_sha256","token":"ab","c":1.0,"s":1,"d":1}""")
        }
    }

    @Test
    fun prefixSha256ValidationMessages() {
        assertPowError("sha256_prefix items 数量必须在 1–100 之间", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"sha256_prefix","items":[]}""")
        }
        assertPowError("sha256_prefix items 数量必须在 1–100 之间", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"sha256_prefix","items":{}}""")
        }
        assertPowError("sha256_prefix item.prefix 无效或过长", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"sha256_prefix","items":[{"prefix":"a\u0000b","target_hex":"0"}]}""")
        }
        assertPowError("sha256_prefix item.prefix 无效或过长", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"sha256_prefix","items":[{"prefix":"${"x".repeat(513)}","target_hex":"0"}]}""")
        }
        assertPowError("sha256_prefix item.prefix 无效或过长", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"sha256_prefix","items":[42]}""")
        }
        assertPowError("sha256_prefix item.target_hex 缺失", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"sha256_prefix","items":[{"prefix":"a"}]}""")
        }
        assertPowError("target_hex 长度必须在 1–8 之间", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"sha256_prefix","items":[{"prefix":"a","target_hex":""}]}""")
        }
        assertPowError("target_hex 长度必须在 1–8 之间", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"sha256_prefix","items":[{"prefix":"a","target_hex":"012345678"}]}""")
        }
        assertPowError("target_hex 只能包含十六进制字符", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"sha256_prefix","items":[{"prefix":"a","target_hex":"xyz"}]}""")
        }
        assertPowError("sha256_prefix item.max_nonce 超出范围", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"sha256_prefix","items":[{"prefix":"a","target_hex":"0","max_nonce":0}]}""")
        }
        assertPowError("sha256_prefix item.max_nonce 超出范围", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"sha256_prefix","items":[{"prefix":"a","target_hex":"0","max_nonce":4000001}]}""")
        }
    }

    @Test
    fun keccak256MatchValidationMessages() {
        assertPowError("keccak256_match prefix 无效或过长", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"keccak256_match","prefix":"a\nb","expected_hex":"${"0".repeat(64)}","max_answer":1}""")
        }
        assertPowError("缺少 expected_hex 字段", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"keccak256_match","prefix":"a","max_answer":1}""")
        }
        assertPowError("expected_hex 必须是 64 位十六进制摘要", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"keccak256_match","prefix":"a","expected_hex":"abcd","max_answer":1}""")
        }
        assertPowError("expected_hex 必须是 64 位十六进制摘要", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"keccak256_match","prefix":"a","expected_hex":"${"g".repeat(64)}","max_answer":1}""")
        }
        assertPowError("max_answer 必须在 1–2000000 之间", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"keccak256_match","prefix":"a","expected_hex":"${"0".repeat(64)}","max_answer":0}""")
        }
        assertPowError("max_answer 必须在 1–2000000 之间", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"keccak256_match","prefix":"a","expected_hex":"${"0".repeat(64)}","max_answer":2000001}""")
        }
    }

    @Test
    fun expiresWindowIsOneToSixHundredSeconds() {
        val expected = "4a05605e91737bac4a75b6a79048299a71ebc54b4ee94e06b6d33e407597dcd6"
        val json = """{"algorithm":"keccak256_match","prefix":"salt_1700000000_","expected_hex":"$expected","max_answer":1000,"expires":${now + 600_000}}"""
        assertEquals(123L, solve(json).answer())

        assertPowError("算力挑战已过期或有效期无效", PowSolver.CODE_EXPIRED) {
            solve(json.replace((now + 600_000).toString(), (now + 600_001).toString()))
        }
        assertPowError("算力挑战已过期或有效期无效", PowSolver.CODE_EXPIRED) {
            solve(json.replace((now + 600_000).toString(), (now + 1_000).toString()), nowMs = now + 1_000)
        }
        // Expiry is checked after algorithm-specific parsing but before cancellation.
        assertPowError("算力挑战已过期或有效期无效", PowSolver.CODE_EXPIRED) {
            solve("""{"algorithm":"keccak256_match","prefix":"a","expected_hex":"${"0".repeat(64)}","max_answer":1,"expires":${now - 1}}""", cancelled = { true })
        }
        // Algorithm-specific fields are parsed before the expiry window is evaluated.
        assertPowError("keccak256_match prefix 无效或过长", PowSolver.CODE_BAD_PARAMS) {
            solve("""{"algorithm":"keccak256_match","expires":${now - 1}}""", cancelled = { true })
        }
    }

    @Test
    fun cancellationAndDeadlineUseUpstreamCodes() {
        val expectedJson =
            """{"algorithm":"keccak256_match","prefix":"salt_1700000000_","expected_hex":"4a05605e91737bac4a75b6a79048299a71ebc54b4ee94e06b6d33e407597dcd6","max_answer":1000}"""
        assertPowError("算力计算已取消", PowSolver.CODE_ABORTED) {
            solve(expectedJson, cancelled = { true })
        }
        assertPowError("算力计算超时", PowSolver.CODE_TIMEOUT) {
            solve(expectedJson, deadlineMs = now)
        }
        // Cancellation wins over an expired host deadline once the deadline budget is computed.
        assertPowError("算力计算已取消", PowSolver.CODE_ABORTED) {
            solve(expectedJson, deadlineMs = now - 1, cancelled = { true })
        }

        var checks = 0
        assertPowError("算力计算已取消", PowSolver.CODE_ABORTED) {
            solve(
                """{"algorithm":"sha256_prefix","items":[{"prefix":"pow-unsolved:","target_hex":"ffffffff","max_nonce":1000}]}""",
                cancelled = { checks += 1; checks >= 2 },
            )
        }
        assertTrue(checks >= 2)
    }

    @Test
    fun sha256PrefixMaxNonceIsExclusiveAndExplicitNullUsesDefault() {
        // The known solution 42 is outside max_nonce=42, so it must remain unsolved.
        assertPowError("在预算范围内未找到有效解", PowSolver.CODE_UNSOLVED) {
            solve(
                """{"algorithm":"sha256_prefix","items":[{"prefix":"test-prefix:","target_hex":"bb9","max_nonce":42}]}""",
            )
        }
        // max_nonce=43 includes nonce 42. null follows the upstream "default 4_000_000" branch.
        assertEquals(
            listOf(42L),
            solve(
                """{"algorithm":"sha256_prefix","items":[{"prefix":"test-prefix:","target_hex":"bb9","max_nonce":43}]}""",
            ).solutions(),
        )
        assertEquals(
            listOf(42L),
            solve(
                """{"algorithm":"sha256_prefix","items":[{"prefix":"test-prefix:","target_hex":"bb9","max_nonce":null}]}""",
            ).solutions(),
        )
    }
}
