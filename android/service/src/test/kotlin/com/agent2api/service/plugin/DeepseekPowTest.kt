package com.agent2api.service.plugin

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class DeepseekPowTest {
    private val chatPath = "/api/v0/chat/completion"
    private val uploadPath = "/api/v0/file/upload_file"
    private val zeroTarget = "00".repeat(32)

    // 23 轮 Keccak-256 向量，与 PowSolverTest / 桌面端一致。
    private val emptyHash = "e594808bc5b7151ac160c6d39a02e0a8e261ed588578403099e3561dc40c26b3"
    private val abcHash = "f841106c601ce9be9bc38525e90d4178d47f21dd8eb9f238fc55ffaa4ca94506"
    private val saltVectorTarget = "4a05605e91737bac4a75b6a79048299a71ebc54b4ee94e06b6d33e407597dcd6"

    // 独立参考实现验证过的附加向量：前缀 s_1_ + "0"/"1"/"2"。
    private val zeroAnswerTarget = "1649806a0ce507929db14b62ad1bcd9c4c2c5571f43a005ed23182cab8189ee8"
    private val oneAnswerTarget = "dc2889f731b2b72af3e83d31ccc76b6819b27706de50ae259ed101c55b5029c6"
    private val twoAnswerTarget = "53f7503aa30ada2d3d7231ea52a9a3879b3d1041ab5a628cba2a8d374588bbe3"

    @Test
    fun keccak23MatchesUpstreamAndPaddingBoundaryVectors() {
        assertEquals(emptyHash, hex(PowSolver.keccak23Hash(ByteArray(0))))
        assertEquals(abcHash, hex(PowSolver.keccak23Hash("abc".toByteArray())))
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
        assertEquals(saltVectorTarget, hex(PowSolver.keccak23Hash("salt_1700000000_123".toByteArray())))
        assertEquals(zeroAnswerTarget, hex(PowSolver.keccak23Hash("s_1_0".toByteArray())))
        assertEquals(oneAnswerTarget, hex(PowSolver.keccak23Hash("s_1_1".toByteArray())))
        assertEquals(twoAnswerTarget, hex(PowSolver.keccak23Hash("s_1_2".toByteArray())))
    }

    @Test
    fun constantsMatchLegacyDesktopContract() {
        assertEquals("crypto.deepseek-pow.v1", DeepseekPow.CAPABILITY)
        assertEquals("crypto.deepseek.pow.solve", DeepseekPow.METHOD)
        assertEquals("deepseek-web", DeepseekPow.PROVIDER)
        assertEquals(20L, DeepseekPow.MAX_SECONDS)
        assertEquals(4, DeepseekPow.MAX_CONCURRENT_SOLVERS)
    }

    @Test
    fun solvesKnownVectorAndEmitsExactUpstreamProof() {
        val result = runSolve(
            params = paramsJson(
                challengeJson(
                    target = saltVectorTarget,
                    difficulty = 123,
                    salt = "salt",
                    signature = "sig",
                    expiry = 1_700_000_000L,
                ),
            ),
        )

        assertEquals(setOf("response"), result.keys)
        val expected = """{"algorithm":"DeepSeekHashV1","answer":123,"challenge":"$saltVectorTarget","salt":"salt","signature":"sig","target_path":"$chatPath"}"""
        val encoded = (result["response"] as JsonPrimitive).content
        assertEquals(expected, decodeProof(encoded))
        assertEquals(
            Base64.getEncoder().encodeToString(expected.toByteArray(Charsets.UTF_8)),
            encoded,
        )
    }

    @Test
    fun solvesAnswerZeroWithLiteralExpiryPrefixAndExactProof() {
        val result = runSolve(
            params = paramsJson(
                challengeJson(
                    target = zeroAnswerTarget,
                    difficulty = 1,
                    salt = "s",
                    signature = "sig",
                    expiry = 1,
                ),
            ),
        )

        val expected = """{"algorithm":"DeepSeekHashV1","answer":0,"challenge":"$zeroAnswerTarget","salt":"s","signature":"sig","target_path":"$chatPath"}"""
        assertEquals(expected, decodeProof((result["response"] as JsonPrimitive).content))
    }

    @Test
    fun acceptsUpperBoundAnswerAndRejectsOneBeyondDifficulty() {
        val answerOne = runSolve(
            params = paramsJson(
                challengeJson(target = oneAnswerTarget, difficulty = 1, salt = "s", expiry = 1),
            ),
        )
        assertTrue(decodeProof((answerOne["response"] as JsonPrimitive).content).contains("\"answer\":1,"))

        val error = expectError {
            runSolve(
                params = paramsJson(
                    challengeJson(target = twoAnswerTarget, difficulty = 1, salt = "s", expiry = 1),
                ),
            )
        }
        assertHttpError(
            error,
            502,
            "deepseek_pow_unsolved",
            "DeepSeek 网页验证没有找到有效答案，未提交对应请求",
        )
    }

    @Test
    fun acceptsMaximumDifficultyAndStopsAtTheKnownAnswer() {
        val result = runSolve(
            params = paramsJson(
                challengeJson(
                    target = zeroAnswerTarget,
                    difficulty = 2_000_000,
                    salt = "s",
                    expiry = 1,
                ),
            ),
        )
        assertTrue(decodeProof((result["response"] as JsonPrimitive).content).contains("\"answer\":0,"))
    }

    @Test
    fun rejectsDifficultyOutsideOneToTwoMillionAndNonIntegerForms() {
        val cases = listOf(
            "zero" to JsonPrimitive(0),
            "negative" to JsonPrimitive(-1),
            "above maximum" to JsonPrimitive(2_000_001),
            "string" to JsonPrimitive("1"),
            "float" to JsonPrimitive(1.5),
            "whole float" to JsonPrimitive(1.0),
            "boolean" to JsonPrimitive(true),
            "null" to JsonNull,
        )
        for ((name, value) in cases) {
            val error = expectError {
                runSolve(params = paramsJson(challengeWith("difficulty", value)))
            }
            assertEquals("difficulty case: $name", 502, statusOf(error))
            assertEquals("difficulty case: $name", "DeepSeek 验证难度过高或无效", error.message)
        }
    }

    @Test
    fun acceptsSaltAndSignatureAtByteLimitsAndRejectsOneByteMore() {
        val salt256 = "a".repeat(256)
        val salt257 = "a".repeat(257)
        assertParsedThenTimedOut(
            challengeJson(target = zeroAnswerTarget, salt = salt256, expiry = 1),
        )
        assertHttpError(
            expectError { runSolve(params = paramsJson(challengeJson(salt = salt257))) },
            502,
            null,
            "DeepSeek 验证盐无效",
        )

        val signature8192 = "b".repeat(8192)
        val signature8193 = "b".repeat(8193)
        assertParsedThenTimedOut(
            challengeJson(target = zeroAnswerTarget, signature = signature8192, expiry = 1),
        )
        assertHttpError(
            expectError { runSolve(params = paramsJson(challengeJson(signature = signature8193))) },
            502,
            null,
            "DeepSeek 验证签名缺失或无效",
        )
    }

    @Test
    fun countsUtf8BytesForSaltAndSignatureLimits() {
        val salt256 = "\u00e9".repeat(128)
        val salt258 = "\u00e9".repeat(129)
        assertParsedThenTimedOut(
            challengeJson(target = zeroAnswerTarget, salt = salt256, expiry = 1),
        )
        assertHttpError(
            expectError { runSolve(params = paramsJson(challengeJson(salt = salt258))) },
            502,
            null,
            "DeepSeek 验证盐无效",
        )

        val signature8192 = "\u00e9".repeat(4096)
        val signature8194 = "\u00e9".repeat(4097)
        assertParsedThenTimedOut(
            challengeJson(target = zeroAnswerTarget, signature = signature8192, expiry = 1),
        )
        assertHttpError(
            expectError { runSolve(params = paramsJson(challengeJson(signature = signature8194))) },
            502,
            null,
            "DeepSeek 验证签名缺失或无效",
        )
    }

    @Test
    fun rejectsEmptyOrControlCharacterSaltAndSignature() {
        val saltCases = listOf("", "a\u0000b", "a\nb", "\u007f")
        for (salt in saltCases) {
            val error = expectError { runSolve(params = paramsJson(challengeJson(salt = salt))) }
            assertEquals(502, statusOf(error))
            assertEquals("DeepSeek 验证盐无效", error.message)
        }
        val signatureCases = listOf("", "a\u0000b", "a\rb", "\u001f")
        for (signature in signatureCases) {
            val error = expectError { runSolve(params = paramsJson(challengeJson(signature = signature))) }
            assertEquals(502, statusOf(error))
            assertEquals("DeepSeek 验证签名缺失或无效", error.message)
        }
    }

    @Test
    fun rejectsNonStringSaltAndSignature() {
        for (value in listOf(JsonPrimitive(1), JsonNull, JsonArray(emptyList()))) {
            assertHttpError(
                expectError { runSolve(params = paramsJson(challengeWith("salt", value))) },
                502,
                null,
                "DeepSeek 验证盐无效",
            )
            assertHttpError(
                expectError { runSolve(params = paramsJson(challengeWith("signature", value))) },
                502,
                null,
                "DeepSeek 验证签名缺失或无效",
            )
        }
    }

    @Test
    fun acceptsAbsentTargetPathAndEqualTargetPathForBothAllowedPaths() {
        val absent = runSolve(
            params = paramsJson(
                challengeJson(target = zeroAnswerTarget, salt = "s", expiry = 1),
            ),
        )
        assertTrue(decodeProof((absent["response"] as JsonPrimitive).content).contains("\"answer\":0,"))

        val equalChat = runSolve(
            params = paramsJson(
                challengeJson(
                    target = zeroAnswerTarget,
                    salt = "s",
                    expiry = 1,
                    targetPath = JsonPrimitive(chatPath),
                ),
            ),
        )
        assertEquals(
            chatPath,
            proofField((equalChat["response"] as JsonPrimitive).content, "target_path"),
        )

        val equalUpload = runSolve(
            params = paramsJson(
                challengeJson(
                    target = zeroAnswerTarget,
                    salt = "s",
                    expiry = 1,
                    targetPath = JsonPrimitive(uploadPath),
                ),
                path = uploadPath,
            ),
        )
        assertEquals(
            uploadPath,
            proofField((equalUpload["response"] as JsonPrimitive).content, "target_path"),
        )
    }

    @Test
    fun rejectsTargetPathThatIsMissingFromOrDifferentFromTheRequestPath() {
        val mismatches = listOf<JsonElement>(
            JsonPrimitive(uploadPath),
            JsonPrimitive(chatPath),
            JsonPrimitive(""),
            JsonPrimitive(1),
            JsonNull,
        )
        for (value in mismatches) {
            val error = expectError {
                runSolve(
                    params = paramsJson(
                        challengeJson(targetPath = value),
                        path = if (value == JsonPrimitive(uploadPath)) chatPath else uploadPath,
                    ),
                )
            }
            assertHttpError(
                error,
                502,
                null,
                "DeepSeek 验证挑战不属于本次目标路径",
            )
        }
    }

    @Test
    fun acceptsUnknownChallengeKeysButNotUnknownTopLevelKeys() {
        val result = runSolve(
            params = paramsJson(
                challengeJson(
                    target = zeroAnswerTarget,
                    salt = "s",
                    expiry = 1,
                    extra = mapOf("unknown" to JsonPrimitive("ignored")),
                ),
            ),
        )
        assertTrue(decodeProof((result["response"] as JsonPrimitive).content).contains("\"answer\":0,"))

        val topLevelExtra = buildJsonObject {
            put("challenge", challengeJson(target = zeroAnswerTarget, salt = "s", expiry = 1))
            put("path", chatPath)
            put("extra", true)
        }
        assertHttpError(
            expectError { runSolve(params = topLevelExtra) },
            400,
            "bad_params",
            "DeepSeek 验证参数无效",
        )
    }

    @Test
    fun rejectsMissingOrInvalidExpiry() {
        val missing = challengeJson().toMutableMap().apply { remove("expire_at") }
        val cases = listOf(
            "missing" to JsonObject(missing),
            "zero" to challengeWith("expire_at", JsonPrimitive(0)),
            "negative" to challengeWith("expire_at", JsonPrimitive(-1)),
            "string" to challengeWith("expire_at", JsonPrimitive("1700000000")),
            "float" to challengeWith("expire_at", JsonPrimitive(1.0)),
            "boolean" to challengeWith("expire_at", JsonPrimitive(true)),
            "null" to challengeWith("expire_at", JsonNull),
        )
        for ((name, challenge) in cases) {
            val error = expectError { runSolve(params = paramsJson(challenge)) }
            assertEquals("expiry case: $name", 502, statusOf(error))
            assertEquals("expiry case: $name", "DeepSeek 验证缺少有效期", error.message)
        }
    }

    @Test
    fun rejectsMalformedChallengeObjectAndFields() {
        val nonObjectChallenge = listOf<JsonElement>(
            JsonPrimitive("challenge"),
            JsonArray(emptyList()),
            JsonNull,
        )
        for (value in nonObjectChallenge) {
            assertHttpError(
                expectError { runSolve(params = paramsJson(value)) },
                502,
                null,
                "DeepSeek 没有返回有效的验证挑战",
            )
        }

        for (algorithm in listOf(JsonPrimitive("DeepSeekHashV2"), JsonNull)) {
            assertHttpError(
                expectError { runSolve(params = paramsJson(challengeWith("algorithm", algorithm))) },
                502,
                null,
                "DeepSeek 网页验证算法已变化，请更新插件",
            )
        }

        val badTargets = listOf(
            JsonPrimitive("0".repeat(63)),
            JsonPrimitive("0".repeat(65)),
            JsonPrimitive("g".repeat(64)),
            JsonPrimitive("\u00e9".repeat(64)),
            JsonPrimitive(1),
            JsonNull,
        )
        for (target in badTargets) {
            assertHttpError(
                expectError { runSolve(params = paramsJson(challengeWith("challenge", target))) },
                502,
                null,
                "DeepSeek 验证摘要无效",
            )
        }
    }

    @Test
    fun acceptsUppercaseHexDigestAndEchoesItVerbatim() {
        val upper = zeroAnswerTarget.uppercase()
        val result = runSolve(
            params = paramsJson(
                challengeJson(target = upper, difficulty = 1, salt = "s", expiry = 1),
            ),
        )
        assertEquals(upper, proofField((result["response"] as JsonPrimitive).content, "challenge"))
    }

    @Test
    fun rejectsMalformedParamsShapeAndPathBeforeChallengeParsing() {
        val malformed = listOf<JsonElement>(
            JsonPrimitive("not-an-object"),
            JsonArray(emptyList()),
            JsonNull,
            buildJsonObject { put("challenge", challengeJson()) },
            buildJsonObject { put("path", chatPath) },
            buildJsonObject {
                put("challenge", challengeJson())
                put("path", chatPath)
                put("extra", JsonPrimitive(1))
            },
        )
        for (params in malformed) {
            assertHttpError(
                expectError { runSolve(params = params) },
                400,
                "bad_params",
                "DeepSeek 验证参数无效",
            )
        }

        val badPaths = listOf<JsonElement>(
            JsonPrimitive(""),
            JsonPrimitive("/api/v0/other"),
            JsonPrimitive("https://api.deepseek.com/api/v0/chat/completion"),
            JsonPrimitive(1),
            JsonNull,
        )
        for (path in badPaths) {
            assertHttpError(
                expectError {
                    runSolve(
                        params = buildJsonObject {
                            put("challenge", JsonPrimitive("not-an-object"))
                            put("path", path)
                        },
                    )
                },
                400,
                null,
                "DeepSeek 验证目标路径无效",
            )
        }
    }

    @Test
    fun followsUpstreamFieldValidationOrder() {
        val algorithmVsDigest = challengeJson(target = "bad").toMutableMap().apply {
            put("algorithm", JsonPrimitive("DeepSeekHashV2"))
        }
        assertEquals(
            "DeepSeek 网页验证算法已变化，请更新插件",
            expectError { runSolve(params = paramsJson(JsonObject(algorithmVsDigest))) }.message,
        )
        assertEquals(
            "DeepSeek 验证摘要无效",
            expectError {
                runSolve(
                    params = paramsJson(
                        JsonObject(
                            challengeJson(target = "bad").toMutableMap().apply {
                                put("difficulty", JsonPrimitive(0))
                            },
                        ),
                    ),
                )
            }.message,
        )
        assertEquals(
            "DeepSeek 验证难度过高或无效",
            expectError {
                runSolve(
                    params = paramsJson(
                        JsonObject(
                            challengeJson(salt = "").toMutableMap().apply {
                                put("difficulty", JsonPrimitive(0))
                            },
                        ),
                    ),
                )
            }.message,
        )
        assertEquals(
            "DeepSeek 验证盐无效",
            expectError {
                runSolve(
                    params = paramsJson(
                        JsonObject(
                            challengeJson(signature = "").toMutableMap().apply {
                                put("salt", JsonPrimitive(""))
                            },
                        ),
                    ),
                )
            }.message,
        )
        assertEquals(
            "DeepSeek 验证签名缺失或无效",
            expectError {
                runSolve(
                    params = paramsJson(
                        JsonObject(
                            challengeJson(targetPath = JsonPrimitive(uploadPath)).toMutableMap().apply {
                                put("signature", JsonPrimitive(""))
                            },
                        ),
                        path = chatPath,
                    ),
                )
            }.message,
        )
        val targetPathVsExpiry = challengeJson(targetPath = JsonPrimitive(uploadPath))
            .toMutableMap()
            .apply { remove("expire_at") }
        assertEquals(
            "DeepSeek 验证挑战不属于本次目标路径",
            expectError {
                runSolve(params = paramsJson(JsonObject(targetPathVsExpiry), path = chatPath))
            }.message,
        )
    }

    @Test
    fun enforcesCapabilityProviderAndConversationGates() {
        val noCapability = expectError {
            runSolve(params = JsonPrimitive("bad"), capabilities = emptySet())
        }
        assertWireError(noCapability, "forbidden", "插件未获此能力授权")

        val wrongProvider = expectError {
            runSolve(params = JsonPrimitive("bad"), providerId = "openai-web")
        }
        assertWireError(
            wrongProvider,
            "forbidden",
            "DeepSeek 网页验证计算能力不能跨提供商使用",
        )

        val noConversation = expectError {
            runSolve(params = JsonPrimitive("bad"), hasConversation = false)
        }
        assertWireError(
            noConversation,
            "forbidden",
            "DeepSeek 网页验证计算只能在真实对话调用中执行",
        )
    }

    @Test
    fun validatesAccountContextBeforeParsingAndAgainAfterSolving() {
        var calls = 0
        val parseError = expectError {
            runSolve(params = JsonPrimitive("bad"), validateContext = { calls += 1 })
        }
        assertEquals(400, statusOf(parseError))
        assertEquals(1, calls)

        var successCalls = 0
        runSolve(
            params = paramsJson(
                challengeJson(target = zeroAnswerTarget, salt = "s", expiry = 1),
            ),
            validateContext = { successCalls += 1 },
        )
        assertEquals(2, successCalls)

        var gateCalls = 0
        val gateError = expectError {
            runSolve(
                capabilities = emptySet(),
                validateContext = { gateCalls += 1 },
            )
        }
        assertEquals("插件未获此能力授权", gateError.message)
        assertEquals(0, gateCalls)

        var preCalls = 0
        val thrown = try {
            runSolve(params = JsonPrimitive("bad"), validateContext = {
                preCalls += 1
                throw IllegalStateException("account switched")
            })
            null
        } catch (error: IllegalStateException) {
            error
        }
        assertNotNull(thrown)
        assertEquals(1, preCalls)

        var postCalls = 0
        val postThrown = try {
            runSolve(
                params = paramsJson(
                    challengeJson(target = zeroAnswerTarget, salt = "s", expiry = 1),
                ),
                validateContext = {
                    postCalls += 1
                    if (postCalls == 2) throw IllegalStateException("account switched")
                },
            )
            null
        } catch (error: IllegalStateException) {
            error
        }
        assertNotNull(postThrown)
        assertEquals(2, postCalls)
    }

    @Test
    fun cancellationFlagsAndTimeoutFollowWirePriority() {
        val allTrue = expectError {
            runSolve(
                params = paramsJson(challengeJson(target = zeroAnswerTarget, salt = "s", expiry = 1)),
                pluginCancelled = { true },
                conversationEnded = { true },
                requestCancelled = { true },
            )
        }
        assertWireError(allTrue, "plugin_unavailable", "Wasm 插件已关闭")

        val conversationBeforeRequest = expectError {
            runSolve(
                params = paramsJson(challengeJson(target = zeroAnswerTarget, salt = "s", expiry = 1)),
                conversationEnded = { true },
                requestCancelled = { true },
            )
        }
        assertWireError(conversationBeforeRequest, "aborted", "Wasm 对话调用已结束")

        val requestBeforeDeadline = expectError {
            runSolve(
                params = paramsJson(challengeJson(target = zeroAnswerTarget, salt = "s", expiry = 1)),
                nowMs = 5_000,
                deadlineMs = 5_000,
                requestCancelled = { true },
            )
        }
        assertWireError(requestBeforeDeadline, "aborted", "DeepSeek 网页验证计算已取消")
    }

    @Test
    fun expiresBeforeHashingAndHonorsCallDeadline() {
        assertHttpError(
            expectError {
                runSolve(
                    params = paramsJson(challengeJson(target = zeroAnswerTarget, salt = "s", expiry = 1)),
                    nowMs = 5_000,
                    deadlineMs = 5_000,
                )
            },
            504,
            "deepseek_pow_timeout",
            "DeepSeek 网页验证计算超时，未提交对应请求",
        )
        assertHttpError(
            expectError {
                runSolve(
                    params = paramsJson(challengeJson(target = zeroAnswerTarget, salt = "s", expiry = 1)),
                    nowMs = 6_000,
                    deadlineMs = 5_000,
                )
            },
            504,
            "deepseek_pow_timeout",
            "DeepSeek 网页验证计算超时，未提交对应请求",
        )

        // 参数解析先于截止时间，坏参数仍应返回 400。
        assertHttpError(
            expectError {
                runSolve(params = JsonPrimitive("bad"), nowMs = 5_000, deadlineMs = 5_000)
            },
            400,
            "bad_params",
            "DeepSeek 验证参数无效",
        )
    }

    @Test
    fun cancelsDuringComputeBeforeReturningTheProof() {
        var requestChecks = 0
        val requestError = expectError {
            runSolve(
                params = paramsJson(
                    challengeJson(
                        target = saltVectorTarget,
                        difficulty = 123,
                        salt = "salt",
                        expiry = 1_700_000_000L,
                    ),
                ),
                requestCancelled = {
                    requestChecks += 1
                    requestChecks >= 3
                },
            )
        }
        assertWireError(requestError, "aborted", "DeepSeek 网页验证计算已取消")

        var pluginChecks = 0
        val pluginError = expectError {
            runSolve(
                params = paramsJson(
                    challengeJson(
                        target = saltVectorTarget,
                        difficulty = 123,
                        salt = "salt",
                        expiry = 1_700_000_000L,
                    ),
                ),
                pluginCancelled = {
                    pluginChecks += 1
                    pluginChecks >= 3
                },
            )
        }
        assertWireError(pluginError, "plugin_unavailable", "Wasm 插件已关闭")
    }

    @Test
    fun timesOutDuringComputeAfterACheckpointSleep() {
        var checks = 0
        val error = expectError {
            runSolve(
                params = paramsJson(
                    challengeJson(
                        target = zeroTarget,
                        difficulty = 2_000_000,
                        salt = "s",
                        expiry = 1,
                    ),
                ),
                nowMs = System.currentTimeMillis(),
                deadlineMs = System.currentTimeMillis() + 2,
                pluginCancelled = {
                    checks += 1
                    if (checks >= 2) Thread.sleep(10)
                    false
                },
            )
        }
        assertHttpError(
            error,
            504,
            "deepseek_pow_timeout",
            "DeepSeek 网页验证计算超时，未提交对应请求",
        )
    }

    @Test
    fun interruptedWorkerMapsToUnavailable() {
        try {
            Thread.currentThread().interrupt()
            val error = expectError {
                runSolve(
                    params = paramsJson(
                        challengeJson(
                            target = zeroAnswerTarget,
                            difficulty = 2_000_000,
                            salt = "s",
                            expiry = 1,
                        ),
                    ),
                )
            }
            assertHttpError(
                error,
                502,
                "deepseek_pow_unavailable",
                "DeepSeek 网页验证计算任务已中断",
            )
        } finally {
            Thread.interrupted()
        }
    }

    private fun runSolve(
        params: JsonElement = paramsJson(
            challengeJson(target = zeroAnswerTarget, salt = "s", expiry = 1),
        ),
        capabilities: Set<String> = setOf(DeepseekPow.CAPABILITY),
        providerId: String = DeepseekPow.PROVIDER,
        hasConversation: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
        deadlineMs: Long? = null,
        pluginCancelled: () -> Boolean = { false },
        conversationEnded: () -> Boolean = { false },
        requestCancelled: () -> Boolean = { false },
        validateContext: () -> Unit = {},
    ): JsonObject = DeepseekPow.solve(
        capabilities = capabilities,
        providerId = providerId,
        hasConversation = hasConversation,
        params = params,
        nowMs = nowMs,
        deadlineMs = deadlineMs,
        pluginCancelled = pluginCancelled,
        conversationEnded = conversationEnded,
        requestCancelled = requestCancelled,
        validateContext = validateContext,
    )

    private fun challengeJson(
        target: String = zeroTarget,
        difficulty: Long = 1,
        salt: String = "s",
        signature: String = "sig",
        expiry: Long? = 1,
        algorithm: String = "DeepSeekHashV1",
        targetPath: JsonElement? = null,
        extra: Map<String, JsonElement> = emptyMap(),
    ): JsonObject = buildJsonObject {
        put("algorithm", algorithm)
        put("challenge", target)
        put("difficulty", difficulty)
        put("salt", salt)
        put("signature", signature)
        if (expiry != null) put("expire_at", expiry)
        if (targetPath != null) put("target_path", targetPath)
        extra.forEach { (key, value) -> put(key, value) }
    }

    private fun challengeWith(field: String, value: JsonElement): JsonObject {
        val fields = challengeJson().toMutableMap()
        fields[field] = value
        return JsonObject(fields)
    }

    private fun paramsJson(
        challenge: JsonElement = challengeJson(),
        path: String = chatPath,
    ): JsonObject = buildJsonObject {
        put("challenge", challenge)
        put("path", path)
    }

    private fun expectError(block: () -> Unit): DeepseekPow.DeepseekPowException {
        try {
            block()
        } catch (error: DeepseekPow.DeepseekPowException) {
            return error
        }
        throw AssertionError("expected DeepseekPowException")
    }

    private fun assertWireError(
        error: DeepseekPow.DeepseekPowException,
        code: String,
        message: String,
    ) {
        assertEquals(message, error.message)
        assertEquals(code, error.code)
    }

    private fun assertHttpError(
        error: DeepseekPow.DeepseekPowException,
        status: Int,
        code: String?,
        message: String,
    ) {
        assertEquals(message, error.message)
        val codeJson = if (code == null) "null" else "\"$code\""
        assertEquals("""provider_http:{"code":$codeJson,"status":$status}""", error.code)
    }

    private fun assertParsedThenTimedOut(challenge: JsonObject) {
        assertHttpError(
            expectError {
                runSolve(
                    params = paramsJson(challenge),
                    nowMs = 5_000,
                    deadlineMs = 5_000,
                )
            },
            504,
            "deepseek_pow_timeout",
            "DeepSeek 网页验证计算超时，未提交对应请求",
        )
    }

    private fun statusOf(error: DeepseekPow.DeepseekPowException): Int {
        val prefix = "provider_http:{\"code\":"
        assertTrue("expected provider_http code, got ${error.code}", error.code.startsWith(prefix))
        val statusPart = error.code.substringAfter("\"status\":").removeSuffix("}")
        return statusPart.toInt()
    }

    private fun decodeProof(encoded: String): String =
        String(Base64.getDecoder().decode(encoded), Charsets.UTF_8)

    private fun proofField(encoded: String, field: String): String {
        val proof = decodeProof(encoded)
        return kotlinx.serialization.json.Json
            .parseToJsonElement(proof)
            .let { it as JsonObject }
            .let { (it[field] as JsonPrimitive).content }
    }

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
