package com.agent2api.service.plugin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Adversarial contract tests for [PowSolver], written against the upstream
 * `pow.rs` semantics (Agent2API 3.7.6) rather than against the implementation.
 *
 * Expected digests / solutions were computed independently with a Node.js
 * implementation of the upstream PRNG / SHA-256 nonce search / 23-round
 * Keccak-256, not with [PowSolver].
 *
 * Determinism note: the "impossible" targets used for timeout / cancellation
 * mid-search tests (`ffffffff` with prefix `pow-unsolved:`, and the all-`f`
 * 64-hex digest for prefix `a_`) have no matching nonce inside the bounded
 * search ranges used here, so those tests terminate by budget / cancellation,
 * never by finding a solution.
 */
class PowSolverEdgeTest {

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private fun solve(
        params: JsonElement,
        capabilities: Set<String> = ALLOWED,
        nowMs: Long = NOW,
        deadlineMs: Long? = null,
        cancelled: () -> Boolean = { false },
    ): JsonObject = PowSolver.solve(capabilities, params, nowMs, deadlineMs, cancelled)

    private fun solveJson(
        text: String,
        capabilities: Set<String> = ALLOWED,
        nowMs: Long = NOW,
        deadlineMs: Long? = null,
        cancelled: () -> Boolean = { false },
    ): JsonObject = solve(Json.parseToJsonElement(text), capabilities, nowMs, deadlineMs, cancelled)

    private fun expectPowError(
        expectedMessage: String,
        expectedCode: String = PowSolver.CODE_BAD_PARAMS,
        context: String = "",
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (expected: PowSolver.PowException) {
            assertEquals("code ($context)", expectedCode, expected.code)
            assertEquals("message ($context)", expectedMessage, expected.message)
            return
        }
        fail("expected PowException($expectedCode, $expectedMessage) but the call succeeded ($context)")
    }

    private fun JsonObject.solutions(): List<Long> {
        val array = this["solutions"] as? JsonArray
            ?: throw AssertionError("missing solutions array: $this")
        return array.map { element ->
            val primitive = element as? JsonPrimitive
                ?: throw AssertionError("solution is not a primitive: $element")
            assertFalse("solution must be a JSON number, not a string: $element", primitive.isString)
            primitive.content.toLongOrNull() ?: throw AssertionError("solution is not an integer: $element")
        }
    }

    private fun JsonObject.answer(): Long {
        val primitive = this["answer"] as? JsonPrimitive
            ?: throw AssertionError("missing answer number: $this")
        assertFalse("answer must be a JSON number, not a string: $primitive", primitive.isString)
        return primitive.content.toLongOrNull() ?: throw AssertionError("answer is not an integer: $primitive")
    }

    private fun assertSolutions(expected: List<Long>, result: JsonObject) {
        assertEquals("unexpected result keys: $result", setOf("solutions"), result.keys)
        assertEquals(expected, result.solutions())
    }

    private fun assertAnswer(expected: Long, result: JsonObject) {
        assertEquals("unexpected result keys: $result", setOf("answer"), result.keys)
        assertEquals(expected, result.answer())
    }

    private fun capRequest(token: String, c: Long, s: Long, d: Long, expires: Long? = null): JsonObject =
        buildJsonObject {
            put("algorithm", "cap_sha256")
            put("token", token)
            put("c", c)
            put("s", s)
            put("d", d)
            if (expires != null) put("expires", expires)
        }

    private fun prefixItem(prefix: String, targetHex: String, maxNonce: Long? = null): JsonObject =
        buildJsonObject {
            put("prefix", prefix)
            put("target_hex", targetHex)
            if (maxNonce != null) put("max_nonce", maxNonce)
        }

    private fun prefixRequest(items: List<JsonElement>, expires: Long? = null): JsonObject =
        buildJsonObject {
            put("algorithm", "sha256_prefix")
            put("items", JsonArray(items))
            if (expires != null) put("expires", expires)
        }

    private fun keccakRequest(
        prefix: String,
        expectedHex: String,
        maxAnswer: Long,
        algorithm: String = "keccak256_match",
        expires: Long? = null,
    ): JsonObject = buildJsonObject {
        put("algorithm", algorithm)
        put("prefix", prefix)
        put("expected_hex", expectedHex)
        put("max_answer", maxAnswer)
        if (expires != null) put("expires", expires)
    }

    // ---------------------------------------------------------------------
    // Contract surface
    // ---------------------------------------------------------------------

    @Test
    fun contractMatchesUpstreamShapeAndReturnsFreshObjects() {
        val first = PowSolver.contract()
        assertEquals(setOf("capability", "method", "algorithms", "limits"), first.keys)
        assertEquals(PowSolver.CAPABILITY, (first["capability"] as JsonPrimitive).content)
        assertEquals(PowSolver.METHOD, (first["method"] as JsonPrimitive).content)
        assertEquals("crypto.pow.v1", (first["capability"] as JsonPrimitive).content)
        assertEquals("crypto.pow.solve", (first["method"] as JsonPrimitive).content)
        assertEquals(
            listOf("cap_sha256", "sha256_prefix", "keccak256_match", "deepseek_hash_v1"),
            (first["algorithms"] as JsonArray).map { (it as JsonPrimitive).content },
        )
        val limits = first["limits"] as JsonObject
        assertEquals(
            setOf(
                "maxConcurrent", "maxSeconds", "maxHashes", "maxDifficulty",
                "maxItems", "maxPrefixBytes", "maxHexPrefixNibbles", "maxNoncePerItem",
            ),
            limits.keys,
        )
        val expectedLimits = mapOf(
            "maxConcurrent" to 4L,
            "maxSeconds" to 60L,
            "maxHashes" to 8_000_000L,
            "maxDifficulty" to 2_000_000L,
            "maxItems" to 100L,
            "maxPrefixBytes" to 512L,
            "maxHexPrefixNibbles" to 8L,
            "maxNoncePerItem" to 4_000_000L,
        )
        for ((key, expected) in expectedLimits) {
            val primitive = limits[key] as JsonPrimitive
            assertFalse("$key must be a JSON number, not a string", primitive.isString)
            assertEquals("limit $key", expected, primitive.content.toLong())
        }

        val second = PowSolver.contract()
        assertEquals(first, second)
        assertNotSame(first, second)
        assertNotSame(first["limits"], second["limits"])
        assertNotSame(first["algorithms"], second["algorithms"])

        // A caller-built modified copy must not be able to poison later contract calls.
        val tampered = JsonObject(first + ("capability" to JsonPrimitive("mutated")))
        assertEquals("mutated", (tampered["capability"] as JsonPrimitive).content)
        assertEquals(PowSolver.CAPABILITY, (PowSolver.contract()["capability"] as JsonPrimitive).content)
    }

    @Test
    fun errorCodesMatchUpstreamWireValues() {
        assertEquals("bad_params", PowSolver.CODE_BAD_PARAMS)
        assertEquals("forbidden", PowSolver.CODE_FORBIDDEN)
        assertEquals("pow_expired", PowSolver.CODE_EXPIRED)
        assertEquals("aborted", PowSolver.CODE_ABORTED)
        assertEquals("pow_timeout", PowSolver.CODE_TIMEOUT)
        assertEquals("pow_unsolved", PowSolver.CODE_UNSOLVED)
        assertEquals("pow_unavailable", PowSolver.CODE_UNAVAILABLE)
    }

    @Test
    fun powExceptionCarriesMessageCodeAndIsChecked() {
        val error = PowSolver.PowException("message", "code")
        assertEquals("message", error.message)
        assertEquals("code", error.code)
        // Exact class: PowException is a checked Exception, not a RuntimeException subclass wrapping a failure.
        assertEquals(PowSolver.PowException::class.java, error.javaClass)
        assertNull(error.cause)
    }

    // ---------------------------------------------------------------------
    // Permission precedence
    // ---------------------------------------------------------------------

    @Test
    fun missingCapabilityWinsOverMalformedExpiredAndCancelledInputs() {
        val inputs = listOf<JsonElement>(
            JsonNull,
            JsonPrimitive("not-an-object"),
            EMPTY_ARRAY,
            Json.parseToJsonElement("{}"),
            Json.parseToJsonElement("""{"algorithm":"no-such-algorithm","expires":"bad"}"""),
            keccakRequest("", K0, 1, expires = NOW - 1),
            keccakRequest("", K0, 1),
        )
        for (params in inputs) {
            expectPowError(FORBIDDEN, PowSolver.CODE_FORBIDDEN, "empty capabilities / $params") {
                solve(params, capabilities = emptySet(), cancelled = { true }, deadlineMs = NOW)
            }
        }
        expectPowError(FORBIDDEN, PowSolver.CODE_FORBIDDEN, "expired + deadline in past + cancelled") {
            solve(
                keccakRequest("", K0, 1, expires = NOW - 1_000),
                capabilities = emptySet(),
                deadlineMs = NOW - 1_000,
                cancelled = { true },
            )
        }
    }

    @Test
    fun capabilityMatchIsExactCaseSensitiveAndNotAPrefix() {
        val nearMisses = listOf(
            "crypto.pow.v2",
            "CRYPTO.POW.V1",
            "Crypto.Pow.v1",
            "crypto.Pow.v1",
            "crypto.pow.V1",
            "crypto.pow.v1 ",
            " crypto.pow.v1",
            "crypto.pow.v1.extra",
            "crypto.pow",
            "crypto.pow.v10",
            "crypto.pow.solve",
            "crypto_pow_v1",
            "crypto.pow.v1\u0000",
        )
        for (wrong in nearMisses) {
            expectPowError(FORBIDDEN, PowSolver.CODE_FORBIDDEN, "capability '$wrong'") {
                solve(keccakRequest("", K0, 1), capabilities = setOf(wrong))
            }
        }
        val acceptedSets = listOf(
            setOf(PowSolver.CAPABILITY),
            setOf("other", PowSolver.CAPABILITY),
            setOf(PowSolver.CAPABILITY, "crypto.pow.v2"),
        )
        for (caps in acceptedSets) {
            assertAnswer(0, solve(keccakRequest("", K0, 1), capabilities = caps))
        }
    }

    @Test
    fun permissionCheckRunsBeforeParamShapeParsing() {
        val inputs = listOf<JsonElement>(
            JsonNull,
            JsonPrimitive(7),
            JsonPrimitive(true),
            JsonArray(listOf(JsonPrimitive(1))),
        )
        for (params in inputs) {
            expectPowError(FORBIDDEN, PowSolver.CODE_FORBIDDEN, "empty capabilities / $params") {
                solve(params, capabilities = emptySet())
            }
        }
    }

    // ---------------------------------------------------------------------
    // Generic parameter shape, algorithm and expires parsing
    // ---------------------------------------------------------------------

    @Test
    fun nonObjectParamsReportBadParamsEvenWhenCancelled() {
        val inputs = listOf<JsonElement>(
            JsonNull,
            JsonPrimitive("x"),
            JsonPrimitive(1),
            JsonPrimitive(1.5),
            JsonPrimitive(true),
            EMPTY_ARRAY,
            JsonArray(listOf(JsonPrimitive(1))),
        )
        for (params in inputs) {
            expectPowError(MSG_NOT_OBJECT, PowSolver.CODE_BAD_PARAMS, "params $params") {
                solve(params, cancelled = { true }, deadlineMs = NOW - 1)
            }
        }
    }

    @Test
    fun algorithmMustBeAJsonStringAndMissingOrNonStringUsesMissingAlgorithmMessage() {
        val missing = listOf(
            "{}",
            """{"expires":123}""",
            """{"algorithm":null}""",
            """{"algorithm":123}""",
            """{"algorithm":1.0}""",
            """{"algorithm":true}""",
            """{"algorithm":[]}""",
            """{"algorithm":{}}""",
        )
        for (json in missing) {
            expectPowError(MSG_MISSING_ALGORITHM, PowSolver.CODE_BAD_PARAMS, "json $json") {
                solveJson(json, cancelled = { true }, deadlineMs = NOW - 1)
            }
        }
    }

    @Test
    fun unknownAndNonCanonicalAlgorithmNamesAreRejected() {
        val names = listOf(
            "",
            "cap_sha256 ",
            " cap_sha256",
            "CAP_SHA256",
            "Sha256_Prefix",
            "SHA256_PREFIX",
            "KECCAK256_MATCH",
            "deepseek_hash",
            "keccak256",
            "crypto.pow.solve",
            "cap_sha256\u0000",
        )
        for (name in names) {
            // Otherwise valid keccak fields, so only algorithm dispatch can fail.
            val params = buildJsonObject {
                put("algorithm", name)
                put("prefix", "")
                put("expected_hex", K0)
                put("max_answer", 1L)
            }
            expectPowError(MSG_UNSUPPORTED_ALGORITHM, PowSolver.CODE_BAD_PARAMS, "algorithm '$name'") {
                solve(params)
            }
        }
    }

    @Test
    fun algorithmPresenceIsCheckedBeforeExpiresButExpiresIsCheckedBeforeAlgorithmDispatch() {
        // `algorithm` is read before `expires`: a missing/non-string algorithm wins over a bad expires.
        expectPowError(MSG_MISSING_ALGORITHM, PowSolver.CODE_BAD_PARAMS, "bad expires without algorithm") {
            solveJson("""{"expires":"bad"}""")
        }
        expectPowError(MSG_MISSING_ALGORITHM, PowSolver.CODE_BAD_PARAMS, "non-string algorithm with bad expires") {
            solveJson("""{"algorithm":42,"expires":"bad"}""")
        }
        // `expires` type is validated before algorithm dispatch: bad expires wins over unknown algorithm.
        expectPowError(MSG_BAD_EXPIRES, PowSolver.CODE_BAD_PARAMS, "bad expires with unknown algorithm") {
            solveJson("""{"algorithm":"unknown","expires":"bad"}""")
        }
        // With a well-typed expires, dispatch happens before expiry lifetime is enforced.
        expectPowError(MSG_UNSUPPORTED_ALGORITHM, PowSolver.CODE_BAD_PARAMS, "unknown algorithm with null expires") {
            solveJson("""{"algorithm":"unknown","expires":null}""")
        }
        expectPowError(MSG_UNSUPPORTED_ALGORITHM, PowSolver.CODE_BAD_PARAMS, "unknown algorithm with past expires") {
            solveJson("""{"algorithm":"unknown","expires":${NOW - 1}}""")
        }
    }

    @Test
    fun expiresRejectsStringsFloatsBooleansContainersAndOverflow() {
        val rawExpires = listOf(
            "\"1000\"", "1.5", "1.0", "1e3", "true", "false", "[]", "{}",
            "9223372036854775808", "-9223372036854775809",
        )
        for (raw in rawExpires) {
            val json = """{"algorithm":"cap_sha256","token":"deadbeef","c":2,"s":4,"d":2,"expires":$raw}"""
            expectPowError(MSG_BAD_EXPIRES, PowSolver.CODE_BAD_PARAMS, "expires $raw") {
                solveJson(json, cancelled = { true }, deadlineMs = NOW - 1)
            }
        }
        // Same cap body without a bad expires is a valid challenge.
        assertSolutions(listOf(766L, 392L), solve(capRequest("deadbeef", 2, 4, 2, expires = NOW + 1_000)))
    }

    @Test
    fun expiresTypeIsValidatedBeforeAlgorithmSpecificFields() {
        expectPowError(MSG_BAD_EXPIRES, PowSolver.CODE_BAD_PARAMS, "cap bad token + bad expires") {
            solveJson("""{"algorithm":"cap_sha256","token":"zz","c":0,"s":0,"d":0,"expires":"x"}""")
        }
        expectPowError(MSG_BAD_EXPIRES, PowSolver.CODE_BAD_PARAMS, "prefix empty items + bad expires") {
            solveJson("""{"algorithm":"sha256_prefix","items":[],"expires":1.5}""")
        }
        expectPowError(MSG_BAD_EXPIRES, PowSolver.CODE_BAD_PARAMS, "keccak missing fields + bad expires") {
            solveJson("""{"algorithm":"keccak256_match","expires":true}""")
        }
        expectPowError(MSG_BAD_EXPIRES, PowSolver.CODE_BAD_PARAMS, "prefix control char + bad expires") {
            solve(
                buildJsonObject {
                    put("algorithm", "sha256_prefix")
                    put("expires", "x")
                    put("items", JsonArray(listOf(prefixItem("\u0000", "0", 1))))
                },
            )
        }
    }

    @Test
    fun algorithmSpecificParseErrorsBeatExpiryCancellationAndDeadline() {
        val expiredNow = NOW - 1
        val cases: List<Pair<String, JsonObject>> = listOf(
            MSG_BAD_TOKEN to buildJsonObject {
                put("algorithm", "cap_sha256"); put("token", "zz"); put("c", 1L); put("s", 1L); put("d", 1L); put("expires", expiredNow)
            },
            MSG_CAP_C to buildJsonObject {
                put("algorithm", "cap_sha256"); put("token", "ab"); put("c", 0L); put("s", 1L); put("d", 1L); put("expires", expiredNow)
            },
            MSG_CAP_S to buildJsonObject {
                put("algorithm", "cap_sha256"); put("token", "ab"); put("c", 1L); put("s", 65L); put("d", 1L); put("expires", expiredNow)
            },
            MSG_CAP_D to buildJsonObject {
                put("algorithm", "cap_sha256"); put("token", "ab"); put("c", 1L); put("s", 1L); put("d", 0L); put("expires", expiredNow)
            },
            MSG_PREFIX_ITEMS to buildJsonObject {
                put("algorithm", "sha256_prefix"); put("items", EMPTY_ARRAY); put("expires", expiredNow)
            },
            MSG_PREFIX_PREFIX to prefixRequest(listOf(prefixItem("bad\u0000prefix", "0", 1)), expires = expiredNow),
            MSG_TARGET_MISSING to prefixRequest(
                listOf(buildJsonObject { put("prefix", ""); put("max_nonce", 1L) }),
                expires = expiredNow,
            ),
            MSG_TARGET_LEN to prefixRequest(listOf(prefixItem("", "0123456789", 1)), expires = expiredNow),
            MSG_TARGET_CHARS to prefixRequest(listOf(prefixItem("", "zz", 1)), expires = expiredNow),
            MSG_MAX_NONCE to prefixRequest(listOf(prefixItem("", "0", 0)), expires = expiredNow),
            MSG_KECCAK_PREFIX to keccakRequest("a\u0000b", "0".repeat(64), 1, expires = expiredNow),
            MSG_EXPECTED_MISSING to buildJsonObject {
                put("algorithm", "deepseek_hash_v1"); put("prefix", ""); put("max_answer", 1L); put("expires", expiredNow)
            },
            MSG_EXPECTED_BAD to keccakRequest("", "abc", 1, algorithm = "deepseek_hash_v1", expires = expiredNow),
            MSG_MAX_ANSWER to keccakRequest("", "0".repeat(64), 0, expires = expiredNow),
        )
        for ((message, params) in cases) {
            expectPowError(message, PowSolver.CODE_BAD_PARAMS, "case $message") {
                solve(params, cancelled = { true }, deadlineMs = NOW - 1_000)
            }
        }
    }

    // ---------------------------------------------------------------------
    // Expires window
    // ---------------------------------------------------------------------

    @Test
    fun expiryWindowIsOneToSixHundredThousandMilliseconds() {
        fun validAt(expires: Long): JsonObject = keccakRequest("", K0, 1, expires = expires)

        assertAnswer(0, solve(validAt(NOW + 1), nowMs = NOW))
        assertAnswer(0, solve(validAt(NOW + 600_000), nowMs = NOW))

        for (expires in listOf(NOW + 600_001, NOW, NOW - 1, NOW - 600_000, 0L, -1L, Long.MIN_VALUE)) {
            expectPowError(MSG_EXPIRED, PowSolver.CODE_EXPIRED, "expires=$expires") {
                solve(validAt(expires), nowMs = NOW)
            }
        }
        // Expiry is enforced before cancellation and deadline.
        expectPowError(MSG_EXPIRED, PowSolver.CODE_EXPIRED, "expired beats cancel/deadline") {
            solve(validAt(NOW - 1), nowMs = NOW, deadlineMs = NOW - 1, cancelled = { true })
        }
    }

    @Test
    fun expiryArithmeticIsOverflowSafeAtLongExtremes() {
        fun validAt(nowMs: Long, expires: Long): JsonObject = keccakRequest("", K0, 1, expires = expires)

        val expiredCases = listOf(
            Triple(NOW, Long.MAX_VALUE, "expires=MAX with normal now"),
            Triple(NOW, Long.MIN_VALUE, "expires=MIN with normal now"),
            Triple(Long.MIN_VALUE, Long.MAX_VALUE, "now=MIN expires=MAX"),
            Triple(Long.MAX_VALUE, Long.MAX_VALUE, "now=MAX expires=MAX"),
            Triple(Long.MAX_VALUE, Long.MIN_VALUE, "now=MAX expires=MIN"),
        )
        for ((nowMs, expires, label) in expiredCases) {
            expectPowError(MSG_EXPIRED, PowSolver.CODE_EXPIRED, label) {
                solve(validAt(nowMs, expires), nowMs = nowMs)
            }
        }

        assertAnswer(0, solve(validAt(Long.MIN_VALUE, Long.MIN_VALUE + 600_000), nowMs = Long.MIN_VALUE))
        assertAnswer(0, solve(validAt(Long.MIN_VALUE, Long.MIN_VALUE + 1), nowMs = Long.MIN_VALUE))
        expectPowError(MSG_EXPIRED, PowSolver.CODE_EXPIRED, "now=MIN expires=MIN+600001") {
            solve(validAt(Long.MIN_VALUE, Long.MIN_VALUE + 600_001), nowMs = Long.MIN_VALUE)
        }
        expectPowError(MSG_EXPIRED, PowSolver.CODE_EXPIRED, "overflow expiry wins over cancel") {
            solve(validAt(NOW, Long.MAX_VALUE), nowMs = NOW, cancelled = { true }, deadlineMs = NOW)
        }
    }

    @Test
    fun missingOrNullExpiresMeansNoLifetimeClamp() {
        assertAnswer(0, solve(keccakRequest("", K0, 1)))
        val nullExpires = buildJsonObject {
            put("algorithm", "keccak256_match")
            put("prefix", "")
            put("expected_hex", K0)
            put("max_answer", 1L)
            put("expires", JsonNull)
        }
        assertAnswer(0, solve(nullExpires, deadlineMs = NOW + 5_000))
        assertAnswer(0, solve(keccakRequest("", K0, 1), deadlineMs = NOW + 5_000))
    }

    // ---------------------------------------------------------------------
    // cap_sha256
    // ---------------------------------------------------------------------

    @Test
    fun capValidationRunsTokenThenCountThenSizeThenDifficulty() {
        expectPowError(MSG_BAD_TOKEN, PowSolver.CODE_BAD_PARAMS, "all missing") {
            solveJson("""{"algorithm":"cap_sha256"}""")
        }
        expectPowError(MSG_BAD_TOKEN, PowSolver.CODE_BAD_PARAMS, "bad token + all bounds bad") {
            solveJson("""{"algorithm":"cap_sha256","token":"","c":0,"s":0,"d":0}""")
        }
        expectPowError(MSG_BAD_TOKEN, PowSolver.CODE_BAD_PARAMS, "bad token + c too large") {
            solveJson("""{"algorithm":"cap_sha256","token":"0xzz","c":101,"s":1,"d":1}""")
        }
        expectPowError(MSG_CAP_C, PowSolver.CODE_BAD_PARAMS, "bad c + bad s,d") {
            solveJson("""{"algorithm":"cap_sha256","token":"ab","c":0,"s":0,"d":0}""")
        }
        expectPowError(MSG_CAP_C, PowSolver.CODE_BAD_PARAMS, "c=101 + bad s,d") {
            solveJson("""{"algorithm":"cap_sha256","token":"ab","c":101,"s":0,"d":0}""")
        }
        expectPowError(MSG_CAP_S, PowSolver.CODE_BAD_PARAMS, "good c + bad s,d") {
            solveJson("""{"algorithm":"cap_sha256","token":"ab","c":1,"s":0,"d":0}""")
        }
        expectPowError(MSG_CAP_S, PowSolver.CODE_BAD_PARAMS, "s=65 + bad d") {
            solveJson("""{"algorithm":"cap_sha256","token":"ab","c":1,"s":65,"d":0}""")
        }
        expectPowError(MSG_CAP_D, PowSolver.CODE_BAD_PARAMS, "good c,s + bad d=0") {
            solveJson("""{"algorithm":"cap_sha256","token":"ab","c":1,"s":1,"d":0}""")
        }
        expectPowError(MSG_CAP_D, PowSolver.CODE_BAD_PARAMS, "good c,s + bad d=5") {
            solveJson("""{"algorithm":"cap_sha256","token":"ab","c":1,"s":1,"d":5}""")
        }
    }

    @Test
    fun capTokenMustBeOneToTwoHundredFiftySixAsciiHexCharacters() {
        val invalidPrimitives = listOf<JsonElement>(
            JsonNull, JsonPrimitive(123), JsonPrimitive(true), JsonPrimitive(1.5),
            EMPTY_ARRAY, EMPTY_OBJECT, JsonPrimitive(""),
        )
        for (token in invalidPrimitives) {
            val params = buildJsonObject {
                put("algorithm", "cap_sha256")
                put("token", token)
                put("c", 1L)
                put("s", 1L)
                put("d", 1L)
            }
            expectPowError(MSG_BAD_TOKEN, PowSolver.CODE_BAD_PARAMS, "token $token") { solve(params) }
        }
        val invalidStrings = listOf(
            "0x12", " 12", "12 ", "12\n", "12\t", "é", "１２", "gg", "-1", "ab cd", "ab:cd",
            "a".repeat(257),
            "0".repeat(255) + "g",
            "１２".repeat(128),
        )
        for (token in invalidStrings) {
            expectPowError(MSG_BAD_TOKEN, PowSolver.CODE_BAD_PARAMS, "token length=${token.length} '$token'") {
                solve(capRequest(token, 1, 1, 1))
            }
        }
        // 256 hex characters is the inclusive maximum.
        assertSolutions(listOf(15L), solve(capRequest("a".repeat(256), 1, 1, 1)))
        // Uppercase hex digits are valid.
        assertSolutions(listOf(4L), solve(capRequest("ABCDEF", 1, 1, 1)))
    }

    @Test
    fun capCountSizeAndDifficultyBoundsAreInclusive() {
        assertSolutions(listOf(0L), solve(capRequest("00", 1, 1, 1)))
        assertSolutions(listOf(6L), solve(capRequest("00", 1, 64, 1)))
        assertSolutions(listOf(8801L), solve(capRequest("00ff", 1, 64, 4)))
        assertSolutions(CAP_100, solve(capRequest("00", 100, 1, 1)))

        expectPowError(MSG_CAP_C, PowSolver.CODE_BAD_PARAMS, "c=0") { solve(capRequest("00", 0, 1, 1)) }
        expectPowError(MSG_CAP_C, PowSolver.CODE_BAD_PARAMS, "c=101") { solve(capRequest("00", 101, 1, 1)) }
        expectPowError(MSG_CAP_S, PowSolver.CODE_BAD_PARAMS, "s=0") { solve(capRequest("00", 1, 0, 1)) }
        expectPowError(MSG_CAP_S, PowSolver.CODE_BAD_PARAMS, "s=65") { solve(capRequest("00", 1, 65, 1)) }
        expectPowError(MSG_CAP_D, PowSolver.CODE_BAD_PARAMS, "d=0") { solve(capRequest("00", 1, 1, 0)) }
        expectPowError(MSG_CAP_D, PowSolver.CODE_BAD_PARAMS, "d=5") { solve(capRequest("00", 1, 1, 5)) }
    }

    @Test
    fun capNumericFieldsAcceptOnlyNonNegativeJsonIntegers() {
        val expectedMessage = mapOf("c" to MSG_CAP_C, "s" to MSG_CAP_S, "d" to MSG_CAP_D)
        val raws = listOf(
            "\"1\"", "1.0", "1.5", "1e0", "-1", "-9223372036854775808",
            "true", "false", "[]", "{}", "null", "9223372036854775808",
        )
        for (key in listOf("c", "s", "d")) {
            val validOthers = mapOf("c" to "1", "s" to "1", "d" to "1") - key
            for (raw in raws) {
                val fields = (validOthers + (key to raw)).entries.joinToString(",") { (k, v) -> "\"$k\":$v" }
                val json = """{"algorithm":"cap_sha256","token":"00",$fields}"""
                expectPowError(expectedMessage.getValue(key), PowSolver.CODE_BAD_PARAMS, "$key=$raw") {
                    solveJson(json, cancelled = { true }, deadlineMs = NOW - 1)
                }
            }
        }
        expectPowError(MSG_CAP_C, PowSolver.CODE_BAD_PARAMS, "c=Long.MAX_VALUE") {
            solve(capRequest("00", Long.MAX_VALUE, 1, 1))
        }
        expectPowError(MSG_CAP_D, PowSolver.CODE_BAD_PARAMS, "d=Long.MAX_VALUE") {
            solve(capRequest("00", 1, 1, Long.MAX_VALUE))
        }
    }

    @Test
    fun capFieldsFallBackToChallengeOnlyWhenTopLevelKeyIsAbsent() {
        // Nested-only legacy shape.
        assertSolutions(
            listOf(766L, 392L),
            solveJson("""{"algorithm":"cap_sha256","token":"deadbeef","challenge":{"c":2,"s":4,"d":2}}"""),
        )
        // Mixed: top-level c, nested s and d.
        assertSolutions(
            listOf(766L, 392L),
            solveJson("""{"algorithm":"cap_sha256","token":"deadbeef","c":2,"challenge":{"s":4,"d":2}}"""),
        )
        // Top-level values win over a bogus nested challenge object.
        assertSolutions(
            listOf(766L, 392L),
            solveJson("""{"algorithm":"cap_sha256","token":"deadbeef","c":2,"s":4,"d":2,"challenge":{"c":0,"s":0,"d":0}}"""),
        )
        // Top-level c plus nested s and d as a second mixed shape.
        assertSolutions(
            listOf(31L),
            solveJson("""{"algorithm":"cap_sha256","token":"deadbeef","c":1,"challenge":{"c":99,"s":16,"d":1}}"""),
        )
    }

    @Test
    fun capTopLevelNullOrWrongTypeNeverFallsBackToNestedChallenge() {
        expectPowError(MSG_CAP_C, PowSolver.CODE_BAD_PARAMS, "c null + valid nested") {
            solveJson("""{"algorithm":"cap_sha256","token":"deadbeef","c":null,"challenge":{"c":2,"s":4,"d":2}}""")
        }
        expectPowError(MSG_CAP_C, PowSolver.CODE_BAD_PARAMS, "c string + valid nested") {
            solveJson("""{"algorithm":"cap_sha256","token":"deadbeef","c":"2","challenge":{"c":2,"s":4,"d":2}}""")
        }
        expectPowError(MSG_CAP_C, PowSolver.CODE_BAD_PARAMS, "c float + valid nested") {
            solveJson("""{"algorithm":"cap_sha256","token":"deadbeef","c":2.0,"challenge":{"c":2,"s":4,"d":2}}""")
        }
        expectPowError(MSG_CAP_S, PowSolver.CODE_BAD_PARAMS, "s null + valid nested") {
            solveJson("""{"algorithm":"cap_sha256","token":"deadbeef","c":2,"s":null,"challenge":{"c":2,"s":4,"d":2}}""")
        }
        expectPowError(MSG_CAP_S, PowSolver.CODE_BAD_PARAMS, "s bool + valid nested") {
            solveJson("""{"algorithm":"cap_sha256","token":"deadbeef","c":2,"s":true,"challenge":{"c":2,"s":4,"d":2}}""")
        }
        expectPowError(MSG_CAP_D, PowSolver.CODE_BAD_PARAMS, "d null + valid nested") {
            solveJson("""{"algorithm":"cap_sha256","token":"deadbeef","c":2,"s":4,"d":null,"challenge":{"c":2,"s":4,"d":2}}""")
        }
        expectPowError(MSG_CAP_D, PowSolver.CODE_BAD_PARAMS, "d array + valid nested") {
            solveJson("""{"algorithm":"cap_sha256","token":"deadbeef","c":2,"s":4,"d":[2],"challenge":{"c":2,"s":4,"d":2}}""")
        }
    }

    @Test
    fun capChallengeMustBeAnObjectWithValidInBoundsFieldsWhenUsed() {
        for (challenge in listOf("null", "[]", "\"x\"", "5", "true", "{}")) {
            expectPowError(MSG_CAP_C, PowSolver.CODE_BAD_PARAMS, "challenge=$challenge") {
                solveJson("""{"algorithm":"cap_sha256","token":"deadbeef","challenge":$challenge}""")
            }
        }
        val invalidNested = listOf(
            """{"c":0,"s":4,"d":2}""" to MSG_CAP_C,
            """{"c":101,"s":4,"d":2}""" to MSG_CAP_C,
            """{"c":"2","s":4,"d":2}""" to MSG_CAP_C,
            """{"s":4,"d":2}""" to MSG_CAP_C,
            """{"c":2,"s":0,"d":2}""" to MSG_CAP_S,
            """{"c":2,"s":65,"d":2}""" to MSG_CAP_S,
            """{"c":2,"s":4,"d":0}""" to MSG_CAP_D,
            """{"c":2,"s":4,"d":5}""" to MSG_CAP_D,
        )
        for ((nested, message) in invalidNested) {
            expectPowError(message, PowSolver.CODE_BAD_PARAMS, "nested $nested") {
                solveJson("""{"algorithm":"cap_sha256","token":"deadbeef","challenge":$nested}""")
            }
        }
        // Mixed sources still apply the token -> c -> s -> d order: top-level c valid, nested s invalid.
        expectPowError(MSG_CAP_S, PowSolver.CODE_BAD_PARAMS, "mixed: top-level c=2, nested s=0") {
            solveJson("""{"algorithm":"cap_sha256","token":"deadbeef","c":2,"challenge":{"s":0,"d":2}}""")
        }
        expectPowError(MSG_CAP_D, PowSolver.CODE_BAD_PARAMS, "mixed: top-level c,s, nested d=5") {
            solveJson("""{"algorithm":"cap_sha256","token":"deadbeef","c":2,"s":4,"challenge":{"s":4,"d":5}}""")
        }
        // Top-level values fully win over an invalid nested challenge field.
        assertSolutions(
            listOf(766L, 392L),
            solveJson("""{"algorithm":"cap_sha256","token":"deadbeef","c":2,"s":4,"d":2,"challenge":{"d":5}}"""),
        )
    }

    // ---------------------------------------------------------------------
    // sha256_prefix
    // ---------------------------------------------------------------------

    @Test
    fun prefixItemValidationOrderIsPrefixThenTargetThenMaxNonce() {
        fun request(vararg items: JsonElement): JsonObject = prefixRequest(items.toList())

        expectPowError(MSG_PREFIX_PREFIX, PowSolver.CODE_BAD_PARAMS, "control prefix + missing target + bad max_nonce") {
            solve(request(buildJsonObject { put("prefix", "bad\u0000prefix"); put("max_nonce", 0L) }))
        }
        expectPowError(MSG_TARGET_MISSING, PowSolver.CODE_BAD_PARAMS, "valid prefix + missing target + bad max_nonce") {
            solve(request(buildJsonObject { put("prefix", ""); put("max_nonce", 0L) }))
        }
        expectPowError(MSG_TARGET_LEN, PowSolver.CODE_BAD_PARAMS, "empty target + bad max_nonce") {
            solve(request(prefixItem("", "", 0)))
        }
        expectPowError(MSG_TARGET_LEN, PowSolver.CODE_BAD_PARAMS, "too-long nonhex target before char check") {
            solve(request(prefixItem("", "01234567z", 0)))
        }
        expectPowError(MSG_TARGET_CHARS, PowSolver.CODE_BAD_PARAMS, "nonhex target + bad max_nonce") {
            solve(request(prefixItem("", "xyz", 0)))
        }
        expectPowError(MSG_MAX_NONCE, PowSolver.CODE_BAD_PARAMS, "valid prefix/target + bad max_nonce") {
            solve(request(prefixItem("", "0", 0)))
        }
    }

    @Test
    fun prefixItemsFieldMustBeAnArrayOfOneToHundredItems() {
        val missing = listOf(
            """{"algorithm":"sha256_prefix"}""",
            """{"algorithm":"sha256_prefix","items":null}""",
            """{"algorithm":"sha256_prefix","items":{}}""",
            """{"algorithm":"sha256_prefix","items":"x"}""",
            """{"algorithm":"sha256_prefix","items":5}""",
            """{"algorithm":"sha256_prefix","items":true}""",
            """{"algorithm":"sha256_prefix","items":[]}""",
            """{"algorithm":"sha256_prefix","items":42}""",
        )
        for (json in missing) {
            expectPowError(MSG_PREFIX_ITEMS, PowSolver.CODE_BAD_PARAMS, "json $json") {
                solveJson(json, cancelled = { true }, deadlineMs = NOW - 1)
            }
        }
        expectPowError(MSG_PREFIX_ITEMS, PowSolver.CODE_BAD_PARAMS, "101 valid items") {
            solve(prefixRequest(List(101) { prefixItem("test-prefix:", "bb9", 43) }), cancelled = { true })
        }
        // Count check precedes per-item parsing: 101 items with a garbage first element is still an items error.
        val tooManyWithGarbage = listOf<JsonElement>(JsonPrimitive(42)) + List(100) { prefixItem("test-prefix:", "bb9", 43) }
        expectPowError(MSG_PREFIX_ITEMS, PowSolver.CODE_BAD_PARAMS, "101 items where first is garbage") {
            solve(prefixRequest(tooManyWithGarbage))
        }
        // Exactly 100 items is accepted and all of them are solved in order.
        assertSolutions(List(100) { 42L }, solve(prefixRequest(List(100) { prefixItem("test-prefix:", "bb9", 43) })))
    }

    @Test
    fun prefixItemMustBeAnObjectAndPrefixMustBeAValidString() {
        val badItems = listOf<JsonElement>(
            JsonNull, JsonPrimitive(42), JsonPrimitive("text"), JsonPrimitive(true), EMPTY_ARRAY,
            JsonArray(listOf(JsonPrimitive("p"))),
        )
        for (badItem in badItems) {
            expectPowError(MSG_PREFIX_PREFIX, PowSolver.CODE_BAD_PARAMS, "item $badItem") {
                solve(prefixRequest(listOf(badItem)))
            }
        }
        val badPrefixValues = listOf<JsonElement>(
            JsonNull, JsonPrimitive(42), JsonPrimitive(true), JsonPrimitive(1.5), EMPTY_ARRAY, EMPTY_OBJECT,
        )
        for (prefixValue in badPrefixValues) {
            val item = buildJsonObject {
                put("prefix", prefixValue)
                put("target_hex", "0")
                put("max_nonce", 1L)
            }
            expectPowError(MSG_PREFIX_PREFIX, PowSolver.CODE_BAD_PARAMS, "prefix $prefixValue") {
                solve(prefixRequest(listOf(item)))
            }
        }
        expectPowError(MSG_PREFIX_PREFIX, PowSolver.CODE_BAD_PARAMS, "item without prefix key") {
            solve(prefixRequest(listOf(buildJsonObject { put("target_hex", "0"); put("max_nonce", 1L) })))
        }
    }

    @Test
    fun prefixRejectsEveryUnicodeControlCharacterClass() {
        val controls = listOf(
            "\u0000", "a\u0000b", "\u0001", "\u0008", "\t", "\n", "\r", "\u001f", "line\u001fend",
            "\u007f", "del\u007fchar",
            "\u0080", "a\u0080b", "\u0085", "a\u0085b", "\u009f", "a\u009fb",
        )
        for (control in controls) {
            expectPowError(MSG_PREFIX_PREFIX, PowSolver.CODE_BAD_PARAMS, "sha256 prefix codes=${control.map { it.code }}") {
                solve(prefixRequest(listOf(prefixItem(control, "0", 1))))
            }
        }
    }

    @Test
    fun prefixLengthIsMeasuredInUtf8BytesNotCharacters() {
        val e256 = "é".repeat(256) // 256 chars, 512 UTF-8 bytes
        assertEquals(256, e256.length)
        assertEquals(512, e256.toByteArray(Charsets.UTF_8).size)
        assertSolutions(listOf(0L), solve(prefixRequest(listOf(prefixItem(e256, "745618b7", 1)))))
        val e255a = "é".repeat(255) + "a" // 511 UTF-8 bytes
        assertEquals(511, e255a.toByteArray(Charsets.UTF_8).size)
        assertSolutions(listOf(2L), solve(prefixRequest(listOf(prefixItem(e255a, "383ef2e7", 3)))))

        val tooLongPrefixes = listOf(
            "é".repeat(256) + "a", // 513 bytes, 257 chars
            "é".repeat(257),       // 514 bytes, 257 chars
            "中".repeat(171),      // 513 bytes, 171 chars
            "🔒".repeat(129),      // 516 bytes, 129 chars
            "a".repeat(513),       // 513 bytes
        )
        for (prefix in tooLongPrefixes) {
            val byteLen = prefix.toByteArray(Charsets.UTF_8).size
            expectPowError(
                MSG_PREFIX_PREFIX,
                PowSolver.CODE_BAD_PARAMS,
                "prefix charLen=${prefix.length} byteLen=$byteLen",
            ) {
                solve(prefixRequest(listOf(prefixItem(prefix, "0", 1))))
            }
        }
        // 512 bytes built from 510 ASCII bytes + one 2-byte char is accepted; the bounded search itself is unsolved.
        val mixed512 = "a".repeat(510) + "é"
        assertEquals(512, mixed512.toByteArray(Charsets.UTF_8).size)
        expectPowError(MSG_UNSOLVED, PowSolver.CODE_UNSOLVED, "mixed 512-byte prefix parses and searches") {
            solve(prefixRequest(listOf(prefixItem(mixed512, "ffffffff", 8))), deadlineMs = NOW + 5_000)
        }
    }

    @Test
    fun prefixTargetHexChecksUtf8LengthBeforeHexCharacters() {
        // Missing key.
        expectPowError(MSG_TARGET_MISSING, PowSolver.CODE_BAD_PARAMS, "target absent") {
            solve(prefixRequest(listOf(buildJsonObject { put("prefix", ""); put("max_nonce", 1L) })))
        }
        // Non-string values.
        val badTargetValues = listOf<JsonElement>(
            JsonNull, JsonPrimitive(123), JsonPrimitive(true), EMPTY_ARRAY, EMPTY_OBJECT, JsonPrimitive(1.5),
        )
        for (target in badTargetValues) {
            val item = buildJsonObject {
                put("prefix", "")
                put("target_hex", target)
                put("max_nonce", 1L)
            }
            expectPowError(MSG_TARGET_MISSING, PowSolver.CODE_BAD_PARAMS, "target $target") {
                solve(prefixRequest(listOf(item)))
            }
        }
        // Length is checked in UTF-8 bytes before hex characters: 9+ chars that also contain non-hex -> length error.
        for (target in listOf("", "0123456789", "01234567z", "ééééé", "🔒🔒🔒")) {
            expectPowError(MSG_TARGET_LEN, PowSolver.CODE_BAD_PARAMS, "target '$target' chars=${target.length}") {
                solve(prefixRequest(listOf(prefixItem("", target, 1))))
            }
        }
        // Four 'é' = 4 chars but 8 UTF-8 bytes: passes the byte-length check, fails the hex-character check.
        val badChars = listOf("éééé", "zz", "g", "0 ", " 0", "0x12", "-1", "\u00a0", "１２", "0\u00851")
        for (target in badChars) {
            val byteLen = target.toByteArray(Charsets.UTF_8).size
            expectPowError(
                MSG_TARGET_CHARS,
                PowSolver.CODE_BAD_PARAMS,
                "target '$target' chars=${target.length} bytes=$byteLen",
            ) {
                solve(prefixRequest(listOf(prefixItem("", target, 1))))
            }
        }
    }

    @Test
    fun prefixTargetAcceptsOddNibbleCountsAndAnyHexCase() {
        assertSolutions(listOf(0L), solve(prefixRequest(listOf(prefixItem("", "5feceb66", 1)))))
        assertSolutions(listOf(1L), solve(prefixRequest(listOf(prefixItem("p0:", "d", 2)))))
        assertSolutions(listOf(1L), solve(prefixRequest(listOf(prefixItem("p0:", "D", 2)))))
        assertSolutions(listOf(1L), solve(prefixRequest(listOf(prefixItem("p0:", "daa", 2)))))
        assertSolutions(listOf(1L), solve(prefixRequest(listOf(prefixItem("p0:", "DAA", 2)))))
        assertSolutions(listOf(1L), solve(prefixRequest(listOf(prefixItem("p0:", "dAa", 2)))))
        assertSolutions(listOf(1L), solve(prefixRequest(listOf(prefixItem("p0:", "daa6b", 2)))))
        assertSolutions(listOf(42L), solve(prefixRequest(listOf(prefixItem("test-prefix:", "bb96e8c4", 43)))))
        assertSolutions(listOf(42L), solve(prefixRequest(listOf(prefixItem("test-prefix:", "bb96e8c", 43)))))
        assertSolutions(listOf(42L), solve(prefixRequest(listOf(prefixItem("test-prefix:", "BB96E8C4", 43)))))
        assertSolutions(listOf(42L), solve(prefixRequest(listOf(prefixItem("test-prefix:", "Bb96E8c4", 43)))))
    }

    @Test
    fun prefixMaxNonceDefaultsToFourMillionOnlyWhenAbsentOrNull() {
        // Absent: defaults to 4_000_000, so nonce 42 is found.
        assertSolutions(
            listOf(42L),
            solve(prefixRequest(listOf(buildJsonObject { put("prefix", "test-prefix:"); put("target_hex", "bb9") }))),
        )
        // JSON null: also defaults to 4_000_000.
        assertSolutions(
            listOf(42L),
            solve(
                prefixRequest(
                    listOf(
                        buildJsonObject {
                            put("prefix", "test-prefix:")
                            put("target_hex", "bb9")
                            put("max_nonce", JsonNull)
                        },
                    ),
                ),
            ),
        )
        // Inclusive boundaries 1 and 4_000_000.
        assertSolutions(listOf(0L), solve(prefixRequest(listOf(prefixItem("", "5feceb66", 1)))))
        assertSolutions(listOf(42L), solve(prefixRequest(listOf(prefixItem("test-prefix:", "bb9", 4_000_000)))))

        val invalidValues = listOf<JsonElement>(
            JsonPrimitive(0), JsonPrimitive(-1), JsonPrimitive(4_000_001), JsonPrimitive(Long.MAX_VALUE),
            JsonPrimitive("100"), JsonPrimitive("4"), JsonPrimitive(100.0), JsonPrimitive(1.5),
            JsonPrimitive(true), EMPTY_ARRAY, EMPTY_OBJECT,
        )
        for (raw in invalidValues) {
            val item = buildJsonObject {
                put("prefix", "")
                put("target_hex", "0")
                put("max_nonce", raw)
            }
            expectPowError(MSG_MAX_NONCE, PowSolver.CODE_BAD_PARAMS, "max_nonce $raw") {
                solve(prefixRequest(listOf(item)))
            }
        }
        expectPowError(MSG_MAX_NONCE, PowSolver.CODE_BAD_PARAMS, "max_nonce overflow literal") {
            solveJson("""{"algorithm":"sha256_prefix","items":[{"prefix":"","target_hex":"0","max_nonce":9223372036854775808}]}""")
        }
    }

    @Test
    fun prefixMaxNonceUpperBoundIsExclusiveAndItemsPreserveOrder() {
        expectPowError(MSG_UNSOLVED, PowSolver.CODE_UNSOLVED, "p0: target d with max_nonce=1 excludes nonce 1") {
            solve(prefixRequest(listOf(prefixItem("p0:", "d", 1))), deadlineMs = NOW + 5_000)
        }
        assertSolutions(listOf(1L), solve(prefixRequest(listOf(prefixItem("p0:", "d", 2)))))

        expectPowError(MSG_UNSOLVED, PowSolver.CODE_UNSOLVED, "test-prefix bb9 with max_nonce=42 excludes nonce 42") {
            solve(prefixRequest(listOf(prefixItem("test-prefix:", "bb9", 42))), deadlineMs = NOW + 5_000)
        }
        assertSolutions(listOf(42L), solve(prefixRequest(listOf(prefixItem("test-prefix:", "bb9", 43)))))

        val ordered = prefixRequest(
            listOf(
                prefixItem("p0:", "d", 2),
                prefixItem("", "5fec", 1),
                prefixItem("test-prefix:", "BB9", 43),
                prefixItem("中文é\u00a0\u200b", "8138e", 4),
            ),
        )
        assertSolutions(listOf(1L, 0L, 42L, 3L), solve(ordered))
    }

    @Test
    fun prefixValidatesEveryItemBeforeSearchingAndReportsTheFirstInvalidItem() {
        val solvableFirst = prefixItem("p0:", "d", 2)

        expectPowError(MSG_MAX_NONCE, PowSolver.CODE_BAD_PARAMS, "solvable first, max_nonce=0 second") {
            solve(prefixRequest(listOf(solvableFirst, prefixItem("", "0", 0))))
        }
        expectPowError(MSG_TARGET_MISSING, PowSolver.CODE_BAD_PARAMS, "solvable first, missing target second") {
            solve(prefixRequest(listOf(solvableFirst, buildJsonObject { put("prefix", ""); put("max_nonce", 1L) })))
        }
        expectPowError(MSG_PREFIX_PREFIX, PowSolver.CODE_BAD_PARAMS, "solvable first, control prefix second") {
            solve(prefixRequest(listOf(solvableFirst, prefixItem("bad\u0000prefix", "0", 1))))
        }
        // The first invalid item determines the error; later, different errors do not mask it.
        expectPowError(MSG_MAX_NONCE, PowSolver.CODE_BAD_PARAMS, "invalid max_nonce first, control prefix second") {
            solve(prefixRequest(listOf(prefixItem("", "0", 0), prefixItem("bad\u0000prefix", "0", 1))))
        }
        expectPowError(MSG_TARGET_LEN, PowSolver.CODE_BAD_PARAMS, "invalid target length first, invalid prefix second") {
            solve(prefixRequest(listOf(prefixItem("", "xyz123456", 1), prefixItem("bad\u0000prefix", "0", 1))))
        }
        expectPowError(MSG_TARGET_CHARS, PowSolver.CODE_BAD_PARAMS, "invalid target chars first, invalid max_nonce second") {
            solve(prefixRequest(listOf(prefixItem("", "zz", 1), prefixItem("", "0", 0))))
        }
    }

    @Test
    fun prefixAllowsNonControlUnicodeAndSolvesInMultiByteUtf8() {
        val result = solve(
            prefixRequest(
                listOf(
                    prefixItem("中文é\u00a0\u200b", "8138e", 4),
                    prefixItem("é".repeat(256), "745618b7", 1),
                    prefixItem("é".repeat(255) + "a", "383ef2e7", 3),
                    prefixItem("test-prefix:", "bb96e8c4", 43),
                    prefixItem("", "5feceb66", 1),
                    prefixItem("p0:", "d", 2),
                ),
            ),
        )
        assertSolutions(listOf(3L, 0L, 2L, 42L, 0L, 1L), result)
    }

    // ---------------------------------------------------------------------
    // keccak256_match / deepseek_hash_v1
    // ---------------------------------------------------------------------

    @Test
    fun keccakValidationOrderIsPrefixThenExpectedThenMaxAnswer() {
        expectPowError(MSG_KECCAK_PREFIX, PowSolver.CODE_BAD_PARAMS, "all missing") {
            solveJson("""{"algorithm":"keccak256_match"}""")
        }
        expectPowError(MSG_KECCAK_PREFIX, PowSolver.CODE_BAD_PARAMS, "bad prefix + missing expected + bad max_answer") {
            solve(keccakRequest("a\u0000b", "", 0))
        }
        expectPowError(MSG_EXPECTED_MISSING, PowSolver.CODE_BAD_PARAMS, "valid prefix + missing expected + bad max_answer") {
            solve(buildJsonObject { put("algorithm", "keccak256_match"); put("prefix", ""); put("max_answer", 0L) })
        }
        expectPowError(MSG_EXPECTED_BAD, PowSolver.CODE_BAD_PARAMS, "valid prefix + short expected + bad max_answer") {
            solve(keccakRequest("", "0".repeat(63), 0))
        }
        expectPowError(MSG_MAX_ANSWER, PowSolver.CODE_BAD_PARAMS, "valid prefix + expected + bad max_answer") {
            solve(keccakRequest("", K0, 0))
        }

        // The alias uses the canonical keccak256_match messages for shared fields.
        expectPowError(MSG_KECCAK_PREFIX, PowSolver.CODE_BAD_PARAMS, "alias bad prefix") {
            solve(keccakRequest("a\u0000b", "0".repeat(64), 1, algorithm = "deepseek_hash_v1"))
        }
        expectPowError(MSG_EXPECTED_MISSING, PowSolver.CODE_BAD_PARAMS, "alias missing expected") {
            solve(buildJsonObject { put("algorithm", "deepseek_hash_v1"); put("prefix", ""); put("max_answer", 1L) })
        }
        expectPowError(MSG_EXPECTED_BAD, PowSolver.CODE_BAD_PARAMS, "alias bad expected") {
            solve(keccakRequest("", "zz", 1, algorithm = "deepseek_hash_v1"))
        }
        expectPowError(MSG_MAX_ANSWER, PowSolver.CODE_BAD_PARAMS, "alias bad max_answer") {
            solve(keccakRequest("", "0".repeat(64), 2_000_001, algorithm = "deepseek_hash_v1"))
        }
    }

    @Test
    fun keccakPrefixAcceptsNonControlUnicodeAndRejectsControlsAndOverlongUtf8() {
        val controls = listOf(
            "\u0000", "a\u0000b", "\u0008", "\t", "\n", "\r", "\u001f", "x\u001fy", "\u007f",
            "\u0080", "a\u0080b", "\u0085", "a\u0085b", "\u009f", "a\u009fb",
        )
        for (control in controls) {
            expectPowError(MSG_KECCAK_PREFIX, PowSolver.CODE_BAD_PARAMS, "keccak prefix codes=${control.map { it.code }}") {
                solve(keccakRequest(control, K0, 1))
            }
        }
        expectPowError(MSG_KECCAK_PREFIX, PowSolver.CODE_BAD_PARAMS, "prefix absent") {
            solve(buildJsonObject { put("algorithm", "keccak256_match"); put("expected_hex", K0); put("max_answer", 1L) })
        }
        val badPrefixValues = listOf<JsonElement>(
            JsonNull, JsonPrimitive(42), JsonPrimitive(true), JsonPrimitive(1.5), EMPTY_ARRAY, EMPTY_OBJECT,
        )
        for (prefixValue in badPrefixValues) {
            val params = buildJsonObject {
                put("algorithm", "keccak256_match")
                put("prefix", prefixValue)
                put("expected_hex", K0)
                put("max_answer", 1L)
            }
            expectPowError(MSG_KECCAK_PREFIX, PowSolver.CODE_BAD_PARAMS, "prefix $prefixValue") { solve(params) }
        }
        val overlong = listOf(
            "🔒".repeat(128) + "a", // 513 bytes
            "中".repeat(171),       // 513 bytes
            "é".repeat(256) + "a",  // 513 bytes
            "a".repeat(513),
        )
        for (prefix in overlong) {
            val byteLen = prefix.toByteArray(Charsets.UTF_8).size
            expectPowError(MSG_KECCAK_PREFIX, PowSolver.CODE_BAD_PARAMS, "prefix charLen=${prefix.length} byteLen=$byteLen") {
                solve(keccakRequest(prefix, K0, 1))
            }
        }
        // Same message set for the alias: shared prefix bounds are checked with the keccak256_match text.
        expectPowError(MSG_KECCAK_PREFIX, PowSolver.CODE_BAD_PARAMS, "alias overlong emoji prefix") {
            solve(keccakRequest("🔒".repeat(128) + "a", K0, 1, algorithm = "deepseek_hash_v1"))
        }
        expectPowError(MSG_KECCAK_PREFIX, PowSolver.CODE_BAD_PARAMS, "alias control prefix") {
            solve(keccakRequest("a\u0085b", K0, 1, algorithm = "deepseek_hash_v1"))
        }
    }

    @Test
    fun keccakExpectedHexMustBeExactlySixtyFourAsciiHexCharacters() {
        expectPowError(MSG_EXPECTED_MISSING, PowSolver.CODE_BAD_PARAMS, "expected absent") {
            solve(buildJsonObject { put("algorithm", "keccak256_match"); put("prefix", ""); put("max_answer", 1L) })
        }
        val badExpectedValues = listOf<JsonElement>(
            JsonNull, JsonPrimitive(123), JsonPrimitive(123L), JsonPrimitive(true), JsonPrimitive(1.5), EMPTY_ARRAY, EMPTY_OBJECT,
        )
        for (expected in badExpectedValues) {
            val params = buildJsonObject {
                put("algorithm", "keccak256_match")
                put("prefix", "")
                put("expected_hex", expected)
                put("max_answer", 1L)
            }
            expectPowError(MSG_EXPECTED_MISSING, PowSolver.CODE_BAD_PARAMS, "expected $expected") { solve(params) }
        }
        val bad = listOf(
            "",
            "0".repeat(63),
            K0 + "0",
            "0".repeat(64) + "z",
            "g" + "0".repeat(63),
            "0".repeat(63) + "g",
            "0".repeat(63) + " ",
            " 0".repeat(32),
            "0x" + "0".repeat(62),
            "-" + "0".repeat(63),
            "é".repeat(32),                       // 32 chars but 64 UTF-8 bytes: not 64 ASCII hex chars
            "１２".repeat(32),                     // fullwidth digits
            "０".repeat(64),                      // fullwidth zeros
            "0".repeat(32) + "\u0085" + "0".repeat(31),
        )
        for (expected in bad) {
            expectPowError(MSG_EXPECTED_BAD, PowSolver.CODE_BAD_PARAMS, "expected '$expected' chars=${expected.length}") {
                solve(keccakRequest("", expected, 1))
            }
        }
    }

    @Test
    fun keccakMaxAnswerMustBeAnIntegerInInclusiveRangeOneToTwoMillion() {
        assertAnswer(1, solve(keccakRequest("pq", K_PQ1, 1)))
        assertAnswer(0, solve(keccakRequest("", K0, 2_000_000)))

        expectPowError(MSG_MAX_ANSWER, PowSolver.CODE_BAD_PARAMS, "max_answer absent") {
            solve(buildJsonObject { put("algorithm", "keccak256_match"); put("prefix", ""); put("expected_hex", K0) })
        }
        val invalidValues = listOf<JsonElement>(
            JsonNull, JsonPrimitive(0), JsonPrimitive(-1), JsonPrimitive(2_000_001), JsonPrimitive(4_000_000),
            JsonPrimitive(Long.MAX_VALUE), JsonPrimitive("100"), JsonPrimitive("1"), JsonPrimitive(100.0),
            JsonPrimitive(1.5), JsonPrimitive(true), EMPTY_ARRAY, EMPTY_OBJECT,
        )
        for (raw in invalidValues) {
            val params = buildJsonObject {
                put("algorithm", "keccak256_match")
                put("prefix", "")
                put("expected_hex", K0)
                put("max_answer", raw)
            }
            expectPowError(MSG_MAX_ANSWER, PowSolver.CODE_BAD_PARAMS, "max_answer $raw") { solve(params) }
        }
        expectPowError(MSG_MAX_ANSWER, PowSolver.CODE_BAD_PARAMS, "max_answer overflow literal") {
            solveJson("""{"algorithm":"keccak256_match","prefix":"","expected_hex":"$K0","max_answer":9223372036854775808}""")
        }
        expectPowError(MSG_MAX_ANSWER, PowSolver.CODE_BAD_PARAMS, "max_answer exponent literal") {
            solveJson("""{"algorithm":"deepseek_hash_v1","prefix":"","expected_hex":"$K0","max_answer":1e3}""")
        }
    }

    @Test
    fun keccakReportsUnsolvedWhenNoAnswerWithinBudget() {
        val impossible = "f".repeat(64)
        for (algorithm in listOf("keccak256_match", "deepseek_hash_v1")) {
            expectPowError(MSG_UNSOLVED, PowSolver.CODE_UNSOLVED, "$algorithm impossible prefix a_") {
                solve(keccakRequest("a_", impossible, 3, algorithm = algorithm), deadlineMs = NOW + 5_000)
            }
        }
        // max_answer is inclusive at the lower end too: answer 0 works when the cap is exactly 1.
        assertAnswer(0, solve(keccakRequest("", K0, 1)))
        assertAnswer(1, solve(keccakRequest("pq", K_PQ1, 1, algorithm = "deepseek_hash_v1")))
    }

    @Test
    fun keccakAndAliasPositiveVectorsIncludeBoundariesCaseAndUnicode() {
        val canonical = "salt_1700000000_"
        val canonicalExpected = "4a05605e91737bac4a75b6a79048299a71ebc54b4ee94e06b6d33e407597dcd6"
        for (algorithm in listOf("keccak256_match", "deepseek_hash_v1")) {
            assertAnswer(123, solve(keccakRequest(canonical, canonicalExpected, 1_000, algorithm = algorithm)))
            assertAnswer(0, solve(keccakRequest("", K0, 1, algorithm = algorithm)))
            assertAnswer(1, solve(keccakRequest("pq", K_PQ1, 1, algorithm = algorithm)))
        }
        assertAnswer(7, solve(keccakRequest("μ", K_ALIAS7, 7)))
        assertAnswer(7, solve(keccakRequest("μ", K_ALIAS7, 2_000_000, algorithm = "deepseek_hash_v1")))
        // Hex comparison is by value: uppercase and mixed-case expected digests match.
        assertAnswer(1, solve(keccakRequest("pq", K_PQ1.uppercase(), 1)))
        assertAnswer(1, solve(keccakRequest("pq", K_PQ1_MIXED, 1, algorithm = "deepseek_hash_v1")))
        // UTF-8 prefix boundary: 512 bytes accepted for emoji and CJK.
        assertAnswer(2, solve(keccakRequest("🔒".repeat(128), K_EMOJI512_A2, 2)))
        assertAnswer(0, solve(keccakRequest("中".repeat(170) + "ab", K_CJK512_A0, 2_000_000)))
        // U+00A0, U+200B and U+2028 are not control characters.
        assertAnswer(4, solve(keccakRequest("a\u00a0b\u200bc", K_NBSP_A4, 4)))
        assertAnswer(5, solve(keccakRequest("a\u2028b", K_LINESEP_A5, 5)))
        // 511-byte prefix accepted too.
        assertAnswer(0, solve(keccakRequest("é".repeat(255) + "a", K_E255_A0, 1)))
    }

    // ---------------------------------------------------------------------
    // Deadlines, cancellation and unsolvable inputs
    // ---------------------------------------------------------------------

    @Test
    fun zeroOrPastDeadlineBudgetTimesOutBeforeHashing() {
        val fastKeccak = keccakRequest("", K0, 1)
        val fastPrefix = prefixRequest(listOf(prefixItem("", "5feceb66", 1)))
        val fastCap = capRequest("00", 1, 1, 1)
        for (params in listOf(fastKeccak, fastPrefix, fastCap)) {
            for (deadline in listOf(NOW, NOW - 1, NOW - 600_000, Long.MIN_VALUE)) {
                expectPowError(MSG_TIMEOUT, PowSolver.CODE_TIMEOUT, "deadline=$deadline params=$params") {
                    solve(params, deadlineMs = deadline)
                }
            }
        }
        // A positive remaining budget lets the same fast vectors solve.
        assertAnswer(0, solve(fastKeccak, deadlineMs = NOW + 5_000))
        assertSolutions(listOf(0L), solve(fastPrefix, deadlineMs = NOW + 5_000))
        assertSolutions(listOf(0L), solve(fastCap, deadlineMs = NOW + 5_000))
    }

    @Test
    fun deadlineArithmeticIsOverflowSafe() {
        // nowMs far in the negative with a positive deadline overflows the difference -> zero budget.
        expectPowError(MSG_TIMEOUT, PowSolver.CODE_TIMEOUT, "now=MIN deadline=MAX") {
            solve(keccakRequest("", K0, 1), nowMs = Long.MIN_VALUE, deadlineMs = Long.MAX_VALUE)
        }
        // Negative clock with a 10 s budget solves normally.
        assertAnswer(0, solve(keccakRequest("", K0, 1), nowMs = Long.MIN_VALUE, deadlineMs = Long.MIN_VALUE + 10_000))
        // A huge positive deadline is clamped to the 60 s cap and still solves.
        assertAnswer(0, solve(keccakRequest("", K0, 1), deadlineMs = Long.MAX_VALUE))
        // Long.MIN_VALUE deadline with a normal clock overflows -> zero budget.
        expectPowError(MSG_TIMEOUT, PowSolver.CODE_TIMEOUT, "deadline=Long.MIN_VALUE") {
            solve(keccakRequest("", K0, 1), deadlineMs = Long.MIN_VALUE)
        }
        // now == deadline at Long.MAX_VALUE -> zero budget.
        expectPowError(MSG_TIMEOUT, PowSolver.CODE_TIMEOUT, "now=MAX deadline=MAX") {
            solve(keccakRequest("", K0, 1), nowMs = Long.MAX_VALUE, deadlineMs = Long.MAX_VALUE)
        }
    }

    @Test
    fun cancellationBeatsTimeoutButLosesToPermissionParsingAndExpiry() {
        val fast = keccakRequest("", K0, 1)
        for (deadline in listOf(NOW, NOW - 1, Long.MIN_VALUE)) {
            expectPowError(MSG_ABORTED, PowSolver.CODE_ABORTED, "cancelled + deadline=$deadline") {
                solve(fast, deadlineMs = deadline, cancelled = { true })
            }
        }
        expectPowError(MSG_ABORTED, PowSolver.CODE_ABORTED, "cancelled + future deadline") {
            solve(fast, deadlineMs = NOW + 5_000, cancelled = { true })
        }
        expectPowError(MSG_EXPIRED, PowSolver.CODE_EXPIRED, "cancelled + expired + deadline in past") {
            solve(
                keccakRequest("", K0, 1, expires = NOW - 1),
                deadlineMs = NOW - 1,
                cancelled = { true },
            )
        }
        expectPowError(MSG_EXPIRED, PowSolver.CODE_EXPIRED, "cancelled + expires==now") {
            solve(keccakRequest("", K0, 1, expires = NOW), cancelled = { true })
        }
        expectPowError(MSG_BAD_TOKEN, PowSolver.CODE_BAD_PARAMS, "cancelled + bad cap token") {
            solveJson(
                """{"algorithm":"cap_sha256","token":"zz","c":1,"s":1,"d":1}""",
                cancelled = { true },
                deadlineMs = NOW - 1,
            )
        }
        expectPowError(FORBIDDEN, PowSolver.CODE_FORBIDDEN, "cancelled + missing capability") {
            solve(fast, capabilities = emptySet(), cancelled = { true }, deadlineMs = NOW)
        }
    }

    @Test
    fun cancellationCallbackIsPolledAtAcquireAndAtEachBudgetCheck() {
        // Keccak: poll 1 in acquireSlot, poll 2 at the first candidate (answer 0) check -> abort.
        var keccakCalls = 0
        expectPowError(MSG_ABORTED, PowSolver.CODE_ABORTED, "keccak cancelled on second poll") {
            solve(keccakRequest("pq", K_PQ1, 1), cancelled = { keccakCalls++; keccakCalls >= 2 })
        }
        assertEquals(2, keccakCalls)

        // Prefix: poll 1 acquire, poll 2 at hash 1, poll 3 in the end-of-items check after the match.
        var prefixCalls = 0
        expectPowError(MSG_ABORTED, PowSolver.CODE_ABORTED, "prefix cancelled on third poll") {
            solve(prefixRequest(listOf(prefixItem("p0:", "d", 2))), cancelled = { prefixCalls++; prefixCalls >= 3 })
        }
        assertEquals(3, prefixCalls)

        // Cap: poll 1 acquire, poll 2 at the first candidate (hash 1) check -> abort.
        var capCalls = 0
        expectPowError(MSG_ABORTED, PowSolver.CODE_ABORTED, "cap cancelled on second poll") {
            solve(capRequest("00", 1, 1, 1), cancelled = { capCalls++; capCalls >= 2 })
        }
        assertEquals(2, capCalls)

        // A callback that never cancels still gets polled at acquire and at each budget check.
        var neverCancelCalls = 0
        assertAnswer(0, solve(keccakRequest("", K0, 1), cancelled = { neverCancelCalls++; false }))
        assertTrue("expected at least acquire + budget polls, got $neverCancelCalls", neverCancelCalls >= 2)
        var prefixNeverCalls = 0
        assertSolutions(listOf(0L), solve(prefixRequest(listOf(prefixItem("", "5feceb66", 1))), cancelled = { prefixNeverCalls++; false }))
        assertTrue("expected at least acquire + budget polls, got $prefixNeverCalls", prefixNeverCalls >= 2)
    }

    @Test
    fun cancellationAndDeadlineAlsoInterruptLongRunningSearches() {
        // Prefix polls: acquire (1), hash 1 (2), hash 4097 (3), hash 8193 (4) -> abort at the fourth poll.
        var prefixCalls = 0
        expectPowError(MSG_ABORTED, PowSolver.CODE_ABORTED, "prefix cancelled mid-search") {
            solve(
                prefixRequest(listOf(prefixItem("pow-unsolved:", "ffffffff", 20_000))),
                cancelled = { prefixCalls++; prefixCalls >= 4 },
                deadlineMs = NOW + 5_000,
            )
        }
        assertEquals(4, prefixCalls)

        // Keccak polls: acquire (1), answer 0 (2), answer 1024 (3) -> abort at the third poll.
        var keccakCalls = 0
        expectPowError(MSG_ABORTED, PowSolver.CODE_ABORTED, "keccak cancelled mid-search") {
            solve(
                keccakRequest("a_", "f".repeat(64), 5_000),
                cancelled = { keccakCalls++; keccakCalls >= 3 },
                deadlineMs = NOW + 5_000,
            )
        }
        assertEquals(3, keccakCalls)

        // Budget expiry during the actual search loop (SHA-256 and 23-round Keccak searches cannot
        // exhaust their bounded spaces within 15 ms; cap is excluded because its 6,400-hash worst
        // case can finish inside a 15 ms budget on a fast JVM, which would make this timing-racy).
        expectPowError(MSG_TIMEOUT, PowSolver.CODE_TIMEOUT, "prefix hits deadline mid-search") {
            solve(prefixRequest(listOf(prefixItem("pow-unsolved:", "ffffffff", 4_000_000))), deadlineMs = NOW + 15)
        }
        expectPowError(MSG_TIMEOUT, PowSolver.CODE_TIMEOUT, "keccak hits deadline mid-search") {
            solve(keccakRequest("a_", "f".repeat(64), 2_000_000), deadlineMs = NOW + 15)
        }
    }

    @Test
    fun unsolvedPrefixSearchesReportPowUnsolved() {
        expectPowError(MSG_UNSOLVED, PowSolver.CODE_UNSOLVED, "prefix target ffffffff max_nonce=1000") {
            solve(prefixRequest(listOf(prefixItem("pow-unsolved:", "ffffffff", 1_000))), deadlineMs = NOW + 5_000)
        }
        expectPowError(MSG_UNSOLVED, PowSolver.CODE_UNSOLVED, "prefix p0: target d max_nonce=1") {
            solve(prefixRequest(listOf(prefixItem("p0:", "d", 1))), deadlineMs = NOW + 5_000)
        }
        expectPowError(MSG_UNSOLVED, PowSolver.CODE_UNSOLVED, "prefix test-prefix bb9 max_nonce=42") {
            solve(prefixRequest(listOf(prefixItem("test-prefix:", "bb9", 42))), deadlineMs = NOW + 5_000)
        }
    }

    @Test
    fun failedSearchesReleaseConcurrencySlots() {
        // Generous for the tiny unsolved/aborted calls so a GC pause can never turn UNSOLVED into TIMEOUT;
        // the timeout rounds use a zero budget (NOW) and never depend on wall-clock speed.
        val relaxedDeadline = NOW + 5_000
        for (round in 1..8) {
            expectPowError(MSG_UNSOLVED, PowSolver.CODE_UNSOLVED, "unsolved round $round") {
                solve(prefixRequest(listOf(prefixItem("pow-unsolved:", "ffffffff", 50))), deadlineMs = relaxedDeadline)
            }
            expectPowError(MSG_TIMEOUT, PowSolver.CODE_TIMEOUT, "timeout round $round") {
                solve(keccakRequest("", K0, 1), deadlineMs = NOW)
            }
            expectPowError(MSG_ABORTED, PowSolver.CODE_ABORTED, "aborted round $round") {
                solve(keccakRequest("pq", K_PQ1, 1), cancelled = { true }, deadlineMs = relaxedDeadline)
            }
        }
        // After 8 unsolved + 8 timed-out + 8 cancelled calls, all four slots must still be usable.
        assertAnswer(0, solve(keccakRequest("", K0, 1), deadlineMs = NOW + 1_000))
        assertSolutions(listOf(0L), solve(prefixRequest(listOf(prefixItem("", "5feceb66", 1))), deadlineMs = NOW + 1_000))
        assertSolutions(listOf(0L), solve(capRequest("00", 1, 1, 1), deadlineMs = NOW + 1_000))
    }

    @Test
    fun eightConcurrentSolvesShareFourSlotsAndAllSucceed() {
        val pool = Executors.newFixedThreadPool(8)
        try {
            val tasks: List<Callable<Pair<String, JsonObject>>> = listOf(
                Callable {
                    "keccak123" to solve(
                        keccakRequest("salt_1700000000_", "4a05605e91737bac4a75b6a79048299a71ebc54b4ee94e06b6d33e407597dcd6", 1_000),
                        deadlineMs = NOW + 20_000,
                    )
                },
                Callable {
                    "alias7" to solve(
                        keccakRequest("μ", K_ALIAS7, 7, algorithm = "deepseek_hash_v1"),
                        deadlineMs = NOW + 20_000,
                    )
                },
                Callable {
                    "cap" to solve(capRequest("00ff", 1, 64, 4), deadlineMs = NOW + 20_000)
                },
                Callable {
                    "prefix" to solve(
                        prefixRequest(listOf(prefixItem("中文é\u00a0\u200b", "8138e", 4))),
                        deadlineMs = NOW + 20_000,
                    )
                },
                Callable {
                    "keccak0" to solve(keccakRequest("", K0, 1), deadlineMs = NOW + 20_000)
                },
                Callable {
                    "capRoot" to solve(capRequest("deadbeef", 2, 4, 2), deadlineMs = NOW + 20_000)
                },
                Callable {
                    "prefixRoot" to solve(
                        prefixRequest(listOf(prefixItem("test-prefix:", "bb9", 43))),
                        deadlineMs = NOW + 20_000,
                    )
                },
                Callable {
                    "keccak1" to solve(keccakRequest("pq", K_PQ1, 1), deadlineMs = NOW + 20_000)
                },
            )
            val futures = tasks.map { pool.submit(it) }
            val results = futures.map { it.get(30, TimeUnit.SECONDS) }.toMap()
            assertAnswer(123, results.getValue("keccak123"))
            assertAnswer(7, results.getValue("alias7"))
            assertSolutions(listOf(8801L), results.getValue("cap"))
            assertSolutions(listOf(3L), results.getValue("prefix"))
            assertAnswer(0, results.getValue("keccak0"))
            assertSolutions(listOf(766L, 392L), results.getValue("capRoot"))
            assertSolutions(listOf(42L), results.getValue("prefixRoot"))
            assertAnswer(1, results.getValue("keccak1"))
        } finally {
            pool.shutdownNow()
            assertTrue("thread pool did not terminate", pool.awaitTermination(10, TimeUnit.SECONDS))
        }
    }

    private companion object {
        const val NOW = 1_700_000_000_000L

        val ALLOWED: Set<String> = setOf(PowSolver.CAPABILITY)
        val EMPTY_ARRAY = JsonArray(emptyList())
        val EMPTY_OBJECT = JsonObject(emptyMap())

        // Exact upstream error messages.
        const val FORBIDDEN = "插件未获此能力授权"
        const val MSG_NOT_OBJECT = "算力参数必须是 JSON 对象"
        const val MSG_MISSING_ALGORITHM = "缺少 algorithm 字段"
        const val MSG_UNSUPPORTED_ALGORITHM = "不支持的算力算法"
        const val MSG_BAD_EXPIRES = "expires 必须是毫秒时间戳整数"
        const val MSG_EXPIRED = "算力挑战已过期或有效期无效"
        const val MSG_ABORTED = "算力计算已取消"
        const val MSG_TIMEOUT = "算力计算超时"
        const val MSG_UNSOLVED = "在预算范围内未找到有效解"
        const val MSG_BAD_TOKEN = "cap_sha256 token 无效"
        const val MSG_CAP_C = "cap_sha256 挑战数量 c 必须在 1–100 之间"
        const val MSG_CAP_S = "cap_sha256 盐长度 s 必须在 1–64 之间"
        const val MSG_CAP_D = "cap_sha256 难度 d 必须在 1–4 之间"
        const val MSG_PREFIX_ITEMS = "sha256_prefix items 数量必须在 1–100 之间"
        const val MSG_PREFIX_PREFIX = "sha256_prefix item.prefix 无效或过长"
        const val MSG_TARGET_MISSING = "sha256_prefix item.target_hex 缺失"
        const val MSG_TARGET_LEN = "target_hex 长度必须在 1–8 之间"
        const val MSG_TARGET_CHARS = "target_hex 只能包含十六进制字符"
        const val MSG_MAX_NONCE = "sha256_prefix item.max_nonce 超出范围"
        const val MSG_KECCAK_PREFIX = "keccak256_match prefix 无效或过长"
        const val MSG_EXPECTED_MISSING = "缺少 expected_hex 字段"
        const val MSG_EXPECTED_BAD = "expected_hex 必须是 64 位十六进制摘要"
        const val MSG_MAX_ANSWER = "max_answer 必须在 1–2000000 之间"

        // Independently computed vectors (see file KDoc).
        const val K0 = "5f6176ce62563cb9559e52639ff73c0bd001bc731e6d1b9e9c2776bbb802b7a0"
        const val K_PQ1 = "53d6f8ed3a5deb3e47bc568cc7111a5334675f1555a9cef77e18b03a438f880b"
        const val K_PQ1_MIXED = "53D6F8ED3A5DEB3E47BC568CC7111A5334675f1555a9cef77e18b03a438f880b"
        const val K_ALIAS7 = "5022b6b30156bda0b97e449db503764c838a6d2a4e700efb169b8317bfe8c010"
        const val K_EMOJI512_A2 = "6b9773f26e15fc15021da14207dcb89d67a78eb3cef6f5f2f8e73ae2f2fc44e1"
        const val K_CJK512_A0 = "4820e55beb0e7865c8fc3fdff18cf4b674691e0746e888446897835097211729"
        const val K_NBSP_A4 = "5f40d95c8ad3e6b2d66a2486adc0980fde1dfe35390878e16a0b1c69eef7caaf"
        const val K_LINESEP_A5 = "4d2e96861fd59509550fb1908adacd767d427f81e560bf9078a690e32b05d68f"
        const val K_E255_A0 = "c8e52d871958a024ea3f0b1ff421defb445f4277f4c3b0469184f5a72e90a126"

        val CAP_100: List<Long> = listOf(
            0L, 15L, 36L, 14L, 2L, 10L, 39L, 18L, 8L, 9L, 19L, 13L, 2L, 23L, 3L, 1L, 1L, 5L, 17L, 45L,
            58L, 5L, 6L, 1L, 14L, 4L, 3L, 5L, 24L, 51L, 18L, 0L, 9L, 12L, 2L, 14L, 25L, 26L, 57L, 9L,
            11L, 7L, 8L, 5L, 3L, 1L, 9L, 14L, 3L, 3L, 50L, 25L, 8L, 1L, 10L, 4L, 25L, 0L, 5L, 29L,
            11L, 50L, 10L, 16L, 13L, 38L, 2L, 15L, 77L, 3L, 2L, 64L, 15L, 14L, 2L, 22L, 3L, 4L, 0L, 5L,
            20L, 8L, 2L, 2L, 9L, 7L, 11L, 18L, 10L, 7L, 6L, 41L, 36L, 0L, 18L, 27L, 12L, 10L, 8L, 1L,
        )
    }
}
