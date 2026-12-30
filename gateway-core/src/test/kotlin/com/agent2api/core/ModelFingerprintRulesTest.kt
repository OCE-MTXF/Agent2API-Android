package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.math.ln

// Behavioral tests for the pure-Kotlin port of upstream v3.7.6 core/fingerprint.
// The analyze-flow tests mirror upstream mod.rs tests (test_reference_data /
// valid_probe_output fixtures are ported 1:1).
class ModelFingerprintRulesTest {

    // ------------------------------------------------------------ features

    @Test
    fun parsesLongestNumberRunAndSplitsOnLetters() {
        val text = "Here are 300 numbers: 12, 45, 355, 400, 7, 89, 101. Done 1 2"
        assertEquals(listOf(12, 45, 355, 7, 89, 101), ModelFingerprintRules.parseNumbers(text))
        assertEquals(165L, ModelFingerprintRules.minimumNumbers(300))
        assertEquals(80L, ModelFingerprintRules.minimumNumbers(100))
    }

    @Test
    fun valueEdgesFollowUpstreamSemantics() {
        // 0 / out-of-range are dropped by the parser; leading zeros still decode.
        assertEquals(listOf(42), ModelFingerprintRules.parseNumbers("0 356 1000 0042"))
        assertEquals(2, ModelFingerprintRules.rawOutOfRangeCount("-5 400 ok 7"))
        // Upstream parse_numbers scans digit runs and ignores the surrounding sign
        // (negatives are only counted by raw_out_of_range_count), so "-1 2 3" -> [1, 2, 3].
        assertEquals(listOf(1, 2, 3), ModelFingerprintRules.parseNumbers("-1 2 3"))
        assertEquals(listOf(2, 3), ModelFingerprintRules.requestedNumbers(listOf(2, 3, 4), 2))
        assertEquals(listOf(2, 3), ModelFingerprintRules.requestedNumbers(listOf(2, 3), 5))
    }

    @Test
    fun rejectsSortedAscendingSequenceAsNotModel() {
        val sorted = (1..300).toList()
        val shape = ModelFingerprintRules.sequenceShape(listOf(sorted))
        assertFalse(shape.modelLike)
    }

    @Test
    fun acceptsAlternatingHumanLikeSequence() {
        val text = "1 355 ".repeat(120)
        val numbers = ModelFingerprintRules.parseNumbers(text)
        assertEquals(240, numbers.size)
        val shape = ModelFingerprintRules.sequenceShape(listOf(numbers))
        assertTrue(shape.modelLike)
    }

    @Test
    fun featureDimensionsMatchUpstream() {
        val numbers = ModelFingerprintRules.parseNumbers("1 355 ".repeat(120))
        assertEquals(355, ModelFingerprintRules.hellingerFeature(numbers).size)
        assertEquals(74, ModelFingerprintRules.orderedBlockFeature(numbers).size)
        assertEquals(listOf(355, 74, 102, 220), ModelFingerprintRules.positionalFeatures(numbers).map { it.size })
    }

    // ------------------------------------------------------------- ranker

    @Test
    fun calibrateMatchesSoftmaxWithTemperature() {
        val ranking = listOf(0.0, ln(2.0))
        assertEquals(listOf(1.0 / 3.0, 2.0 / 3.0), ModelFingerprintRules.calibrate(ranking, 1.0))
        assertEquals(listOf(1.0 / 5.0, 4.0 / 5.0), ModelFingerprintRules.calibrate(ranking, 2.0))
    }

    // Ported 1:1 from upstream mod.rs test_reference_data().
    private fun testReferenceData(): ModelFingerprintRules.ReferenceData {
        val models = listOf(
            ModelFingerprintRules.BankModelInfo("model-alpha", "model-alpha", "alpha", "Alpha"),
            ModelFingerprintRules.BankModelInfo("model-beta", "model-beta", "beta", "Beta"),
        )
        val prep = { size: Int ->
            ModelFingerprintRules.Preprocessing(List(size) { 0.0 }, List(size) { 1.0 })
        }
        val bank = { size: Int ->
            ModelFingerprintRules.FeatureBank(
                List(size) { 0.0 },
                List(size) { 1.0 },
                emptyList(),
                listOf(List(size) { 0.0 }, List(size) { 0.0 }),
            )
        }
        val width = 355 + 74
        val posDim = 355 + 74 + 102 + 220
        val ranker = ModelFingerprintRules.Ranker(
            headParams = listOf(prep(355), prep(74)),
            fullParams = listOf(prep(355), prep(74)),
            ldaWeights = listOf(List(width) { 0.0 }, List(width) { 0.0 }),
            ldaBias = listOf(1.5, -1.5),
            references = listOf(
                ModelFingerprintRules.References(width, listOf(List(width) { 0.0 })),
                ModelFingerprintRules.References(width, listOf(List(width) { 0.0 })),
            ),
            hellinger = bank(355),
            ordered = bank(74),
            environmentCentroids = listOf(listOf(List(74) { 0.0 }, List(74) { 0.0 })),
            blendFrequency = 0.5,
            blendPositional = 0.5,
            positional = ModelFingerprintRules.PositionalHead(
                params = listOf(prep(355), prep(74), prep(102), prep(220)),
                weights = listOf(List(posDim) { 0.0 }, List(posDim) { 0.0 }),
                bias = listOf(1.5, -1.5),
            ),
        )
        return ModelFingerprintRules.ReferenceData(
            builtAt = "2026-12-01T00:00:00Z",
            baseSha256 = "",
            detectorSha256 = "",
            models = models,
            ranker = ranker,
            calibration = ModelFingerprintRules.CalibrationInfo(
                method = "temperature", run = "test", tau = 1.0, sha256 = null,
            ) to 1.0,
        )
    }

    private fun validProbeOutput(expectedCount: Long): ModelFingerprintRules.ProbeOutput =
        ModelFingerprintRules.ProbeOutput(text = "1 355 ".repeat(120), expectedCount = expectedCount)

    // Ported from upstream partial_with_invalid_round_keeps_supplement_and_explains_invalid_count.
    @Test
    fun partialWithInvalidRoundKeepsSupplementAndExplainsInvalidCount() {
        val data = testReferenceData()
        val outputs = listOf(
            validProbeOutput(300),
            ModelFingerprintRules.ProbeOutput(text = "1 2 3", expectedCount = 300),
            validProbeOutput(305),
        )
        val analysis = ModelFingerprintRules.scoreWithData(outputs, null, data)
        assertEquals(2, analysis.usedOutputs)
        assertEquals(3, analysis.totalOutputs)
        assertTrue(analysis.canSupplement)
        assertEquals("partial", analysis.decision)
        assertNull(analysis.probability)
        assertTrue(analysis.summary.contains("已测 3 轮（其中 1 轮无效，仅 2 轮有效）"))
        assertTrue(analysis.summary.contains("补测 1 轮"))
    }

    // Ported from upstream supplement_after_three_rounds_unlocks_calibrated_confidence.
    @Test
    fun supplementAfterThreeRoundsUnlocksCalibratedConfidence() {
        val data = testReferenceData()
        val outputs = listOf(
            validProbeOutput(300),
            ModelFingerprintRules.ProbeOutput(text = "", expectedCount = 302),
            validProbeOutput(305),
            validProbeOutput(310),
        )
        val analysis = ModelFingerprintRules.scoreWithData(outputs, null, data)
        assertEquals(3, analysis.usedOutputs)
        assertEquals(4, analysis.totalOutputs)
        assertFalse(analysis.canSupplement)
        assertEquals("scored", analysis.decision)
        assertNotNull(analysis.probability)
        assertTrue(analysis.summary.contains("已凑齐 3 轮有效样本 / 共测 4 轮"))
        assertTrue(analysis.summary.contains("闭集置信度"))
        assertFalse(analysis.diagnostics[1].accepted)
        assertTrue(analysis.diagnostics[3].accepted)
    }

    // Ported from upstream unscorable_and_attempt_limit_respect_max_attempts.
    @Test
    fun unscorableAndAttemptLimitRespectMaxAttempts() {
        val data = testReferenceData()
        val allInvalid = listOf(
            ModelFingerprintRules.ProbeOutput(text = "1 2", expectedCount = 300),
            ModelFingerprintRules.ProbeOutput(text = "3 4", expectedCount = 302),
            ModelFingerprintRules.ProbeOutput(text = "5 6", expectedCount = 304),
        )
        val unscorable = ModelFingerprintRules.scoreWithData(allInvalid, null, data)
        assertEquals(0, unscorable.usedOutputs)
        assertEquals(3, unscorable.totalOutputs)
        assertTrue(unscorable.canSupplement)
        assertTrue(unscorable.summary.contains("已测 3 轮"))

        val cappedOutputs = listOf(
            validProbeOutput(300),
            ModelFingerprintRules.ProbeOutput(text = "", expectedCount = 301),
            ModelFingerprintRules.ProbeOutput(text = "", expectedCount = 302),
            ModelFingerprintRules.ProbeOutput(text = "", expectedCount = 303),
            ModelFingerprintRules.ProbeOutput(text = "", expectedCount = 304),
            validProbeOutput(305),
        )
        val capped = ModelFingerprintRules.scoreWithData(cappedOutputs, null, data)
        assertEquals(2, capped.usedOutputs)
        assertEquals(6, capped.totalOutputs)
        assertFalse(capped.canSupplement)
        assertTrue(capped.summary.contains("已达补测次数上限"))
    }

    // Sequence shape gate rejects program-looking output before ranking happens.
    @Test
    fun sortedSequenceYieldsNotModelDecision() {
        val data = testReferenceData()
        val sortedText = (1..300).joinToString(" ")
        val analysis = ModelFingerprintRules.scoreWithData(
            listOf(ModelFingerprintRules.ProbeOutput(sortedText, 300)), null, data,
        )
        assertEquals("not_model", analysis.decision)
        assertEquals("不像语言模型回答", analysis.predictionName)
        assertFalse(analysis.canSupplement)
        assertEquals("sequence-shape", analysis.evidence.method)
    }

    @Test
    fun analyzeValidatesInputsAndEmptyBank() {
        val data = testReferenceData()
        try {
            ModelFingerprintRules.analyze(emptyList(), null, data)
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("每次指纹分析需提供 1 到"))
        }
        try {
            ModelFingerprintRules.analyze(listOf(validProbeOutput(0)), null, data)
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("expected_count"))
        }
        val seven = (1..7).map { validProbeOutput(300) }
        try {
            ModelFingerprintRules.analyze(seven, null, data)
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("每次指纹分析需提供 1 到"))
        }
        val emptyBank = ModelFingerprintRules.ReferenceData(
            builtAt = "t", baseSha256 = "", detectorSha256 = "",
            models = emptyList(), ranker = data.ranker, calibration = null,
        )
        try {
            ModelFingerprintRules.analyze(listOf(validProbeOutput(300)), null, emptyBank)
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("指纹参考库为空，无法评分", e.message)
        }
    }

    // Verdict paths with a reference model (match branch + uncalibrated complete).
    @Test
    fun referenceMatchAndUncalibratedVerdicts() {
        val data = testReferenceData()
        val outputs = listOf(validProbeOutput(300), validProbeOutput(305), validProbeOutput(310))
        // lda_bias favors model-alpha, so a matching reference yields "match".
        val matched = ModelFingerprintRules.scoreWithData(outputs, "MODEL_ALPHA", data)
        assertEquals("match", matched.verdict)
        assertEquals("scored", matched.decision)
        assertTrue(matched.summary.contains("与对照 MODEL_ALPHA 行为指纹一致"))
        // Without calibration the complete analysis reports unavailable status.
        val noCalData = ModelFingerprintRules.ReferenceData(
            builtAt = data.builtAt, baseSha256 = "", detectorSha256 = "",
            models = data.models, ranker = data.ranker, calibration = null,
        )
        val noCal = ModelFingerprintRules.scoreWithData(outputs, "model-alpha", noCalData)
        assertEquals("scored", noCal.decision)
        assertEquals("unavailable", noCal.probabilityStatus)
        assertNull(noCal.probability)
        assertTrue(noCal.summary.contains("当前指纹库缺少校准参数"))
    }

    @Test
    fun normalizeIdUsesAsciiLowercaseAndDashes() {
        assertEquals("model-x-y", ModelFingerprintRules.normalizeId(" Model_X y "))
        assertTrue(ModelFingerprintRules.modelMatchesReference("MODEL ALPHA", "model-alpha"))
        assertFalse(ModelFingerprintRules.modelMatchesReference("model-beta", "model-alpha"))
        assertFalse(ModelFingerprintRules.modelMatchesReference("", ""))
    }

    // --------------------------------------------------------------- codec

    private fun planeBytes(floats: List<Float>): ByteArray {
        val out = ByteArrayOutputStream()
        for (plane in 0..3) {
            for (f in floats) {
                val bits = java.lang.Float.floatToRawIntBits(f)
                out.write((bits shr (8 * plane)) and 0xFF)
            }
        }
        return out.toByteArray()
    }

    private fun detectorBytes(headerJson: String, floats: List<Float>): ByteArray {
        val header = headerJson.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        val len = header.size
        out.write(len and 0xFF)
        out.write((len shr 8) and 0xFF)
        out.write((len shr 16) and 0xFF)
        out.write((len shr 24) and 0xFF)
        out.write(header)
        val start = ((4 + len + 3) / 4) * 4
        val pad = start - 4 - len
        for (i in 0 until pad) out.write(0)
        out.write(planeBytes(floats))
        return out.toByteArray()
    }

    @Test
    fun decodesHeaderAndBytePlaneFloats() {
        val header = "{\"probe\":{\"\$f32\":0,\"n\":2},\"arr\":[1,2.5,\"x\"],\"empty\":{}}"
        val headerObj = Json.parseToJsonElement(header) as JsonObject
        val decoded = ModelFingerprintRules.decodeDetectorBin(detectorBytes(header, listOf(1.5f, -2.25f)))
        assertNotNull(decoded)
        assertEquals(2, decoded!!.floatCount)
        assertEquals(listOf(1.5, -2.25), decoded.vec(headerObj["probe"]))
        // Inline arrays decode until a non-number element (upstream as_f64 fails).
        assertNull(decoded.vec(headerObj["arr"]))
        // Object without $f32 and not an array is rejected.
        assertNull(decoded.vec(headerObj["empty"]))
    }

    @Test
    fun codecRejectsCorruptInput() {
        // $f32 window past the float area.
        val badWindow = ModelFingerprintRules.decodeDetectorBin(
            detectorBytes("{\"probe\":{\"\$f32\":0,\"n\":2}}", listOf(1.0f)),
        )
        assertNotNull(badWindow)
        assertNull(badWindow!!.vec((badWindow.header as JsonObject)["probe"]))
        // Header is not JSON.
        assertNull(ModelFingerprintRules.decodeDetectorBin(detectorBytes("not json", listOf(1.0f))))
        // Plane byte count not a multiple of 4.
        val good = detectorBytes("{\"probe\":{\"\$f32\":0,\"n\":1}}", listOf(1.0f))
        assertNull(ModelFingerprintRules.decodeDetectorBin(good.copyOfRange(0, good.size - 1)))
        // Too short.
        assertNull(ModelFingerprintRules.decodeDetectorBin(byteArrayOf(1, 2, 3)))
    }

    // ------------------------------------------------- decodeData end-to-end

    // Builds a header that references every weight through $f32 windows and a
    // matching detector byte blob (all weights 1.0 except response_counts / lda_bias).
    private fun buildSyntheticDetector(
        responseCounts: List<Float>,
        ldaBias: List<Float>,
    ): Pair<String, ByteArray> {
        val cursor = intArrayOf(0)
        fun ref(n: Int): JsonObject = buildJsonObject {
            put("\$f32", JsonPrimitive(cursor[0]))
            put("n", JsonPrimitive(n))
            cursor[0] += n
        }
        // Preprocessing blocks are objects with mean/scale windows over the f32 blob.
        fun block(n: Int): JsonObject = buildJsonObject {
            put("mean", ref(n))
            put("scale", ref(n))
        }
        var ldaBiasOffset = -1
        val modelIds = JsonArray(listOf(JsonPrimitive("model-alpha"), JsonPrimitive("model-beta")))
        val header = buildJsonObject {
            put("schema", "shared-detector-v2")
            put("bank_built_at", "2026-12-01T00:00:00Z")
            put("base_sha256", "base-sha")
            put("source_reference_sha256", "reference-sha")
            // Upstream store.rs reads calibration_sha256 from the DETECTOR top-level,
            // not from inside the calibration object.
            put("calibration_sha256", "calibration-sha")
            put("model_ids", modelIds)
            // Allocated first, so response_counts live at floats[0..1].
            put("response_counts", ref(responseCounts.size))
            put("ranker", buildJsonObject {
                put("references", JsonArray(listOf(JsonArray(listOf(ref(429))), JsonArray(listOf(ref(429))))))
                put("positional", buildJsonObject {
                    put("params", JsonArray(listOf(block(355), block(74), block(102), block(220))))
                    put("weights", JsonArray(listOf(ref(751), ref(751))))
                    put("bias", ref(2))
                })
                put("blend", buildJsonObject { put("frequency", 0.5); put("positional", 0.5) })
                put("head_params", JsonArray(listOf(block(355), block(74))))
                put("full_params", JsonArray(listOf(block(355), block(74))))
                put("lda_weights", JsonArray(listOf(ref(429), ref(429))))
                val biasOff = cursor[0]
                ldaBiasOffset = biasOff
                put("lda_bias", buildJsonObject {
                    put("\$f32", JsonPrimitive(biasOff))
                    put("n", JsonPrimitive(ldaBias.size))
                })
                put("bank", buildJsonObject {
                    put("hellinger", buildJsonObject {
                        put("nuisance_basis", JsonArray(emptyList()))
                        put("feature_mean", ref(355))
                        put("feature_scale", ref(355))
                        put("centroids", JsonArray(listOf(ref(355), ref(355))))
                    })
                    put("ordered_blocks", buildJsonObject {
                        put("nuisance_basis", JsonArray(emptyList()))
                        put("feature_mean", ref(74))
                        put("feature_scale", ref(74))
                        put("environment_centroids", JsonArray(listOf(JsonArray(listOf(ref(74), ref(74))))))
                        put("centroids", JsonArray(listOf(ref(74), ref(74))))
                    })
                })
            })
            put("calibration", buildJsonObject {
                put("schema", "shared-confidence-v2")
                put("method", "ranking-temperature")
                put("tau", 1.25)
                put("calibration_run", "test")
                put("binding", buildJsonObject {
                    put("base_sha256", "base-sha")
                    put("reference_sha256", "reference-sha")
                    put("model_ids", modelIds)
                })
            })
        }
        val floats = MutableList(cursor[0]) { 1.0f }
        floats[0] = responseCounts[0]
        floats[1] = responseCounts[1]
        floats[ldaBiasOffset] = ldaBias[0]
        floats[ldaBiasOffset + 1] = ldaBias[1]
        return header.toString() to detectorBytes(header.toString(), floats)
    }

    private fun bundleJson(alphaCount: Int, betaCount: Int): String = buildJsonObject {
        put("schema", "lmfpd-data-v1")
        put("built_at", "2026-12-01T00:00:00Z")
        put("models", JsonArray(listOf(
            buildJsonObject {
                put("id", "model-alpha")
                put("display_name", "model-alpha")
                put("family", "alpha")
                put("family_name", "Alpha")
                put("response_count", JsonPrimitive(alphaCount))
            },
            buildJsonObject {
                put("id", "model-beta")
                put("display_name", "model-beta")
                put("family", "beta")
                put("family_name", "Beta")
                put("response_count", JsonPrimitive(betaCount))
            },
        )))
    }.toString()

    @Test
    fun decodeDataParsesBundleAndDetectorAndCalibration() {
        val (_, detector) = buildSyntheticDetector(listOf(2.0f, 5.0f), listOf(1.5f, -1.5f))
        val data = ModelFingerprintRules.decodeData(
            bundleJson(2, 5).toByteArray(Charsets.UTF_8), detector, "detector-sha",
        )
        assertEquals("2026-12-01T00:00:00Z", data.builtAt)
        assertEquals("base-sha", data.baseSha256)
        assertEquals("detector-sha", data.detectorSha256)
        assertEquals(2, data.models.size)
        assertEquals("model-alpha", data.models[0].id)
        assertEquals(2.0, data.models[0].responseCount, 0.0)
        assertEquals(5.0, data.models[1].responseCount, 0.0)
        assertNotNull(data.calibration)
        assertEquals("ranking-temperature", data.calibration!!.first.method)
        assertEquals(1.25, data.calibration.second, 0.0)
        assertEquals("calibration-sha", data.calibration.first.sha256)
    }

    @Test
    fun decodeDataRejectsHeaderMismatch() {
        val (_, detector) = buildSyntheticDetector(listOf(2.0f, 5.0f), listOf(1.5f, -1.5f))
        try {
            // Bundle response_count disagrees with the detector response_counts plane.
            ModelFingerprintRules.decodeData(
                bundleJson(2, 7).toByteArray(Charsets.UTF_8), detector, "detector-sha",
            )
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("指纹参考库与权重头部不匹配", e.message)
        }
    }

    @Test
    fun analyzeOverDecodedDataProducesCalibratedRanking() {
        val (_, detector) = buildSyntheticDetector(listOf(2.0f, 5.0f), listOf(1.5f, -1.5f))
        val data = ModelFingerprintRules.decodeData(
            bundleJson(2, 5).toByteArray(Charsets.UTF_8), detector, "detector-sha",
        )
        val outputs = listOf(validProbeOutput(300), validProbeOutput(305), validProbeOutput(310))
        val analysis = ModelFingerprintRules.analyze(outputs, null, data)
        assertEquals("scored", analysis.decision)
        assertEquals("reference_calibrated", analysis.probabilityStatus)
        assertNotNull(analysis.probability)
        assertEquals(2, analysis.results.size)
        // lda_bias [1.5, -1.5] with degenerately symmetric weights makes model-alpha
        // win deterministically.
        assertEquals("model-alpha", analysis.prediction)
        assertEquals("model-alpha", analysis.results[0].model)
        assertEquals(
            analysis.results[0].probability!!,
            analysis.results[0].relativeShare,
            0.0,
        )
        assertEquals(1.0, analysis.results.sumOf { it.probability!! }, 1e-9)
        assertTrue(analysis.summary.contains("盲测最接近"))
        assertTrue(analysis.summary.contains("闭集置信度"))
    }

    // -------------------------------------------------------------- records

    @Test
    fun validateRecordTrimsAndNormalizes() {
        val saved = ModelFingerprintRules.validateRecord(
            ModelFingerprintRules.SavedFingerprintRecord(
                provider = " openai ",
                model = " gpt-4o ",
                verdict = " match ",
                topModel = " gpt-4o-mini ",
                probability = Double.NaN,
                summary = " ok ",
                referenceModel = " ",
                bankBuiltAt = " bank ",
                updatedAtMs = 0,
            ),
            nowMs = 1234L,
        )
        assertEquals("openai", saved.provider)
        assertEquals("gpt-4o", saved.model)
        assertEquals("match", saved.verdict)
        assertEquals("gpt-4o-mini", saved.topModel)
        assertNull(saved.probability)
        assertEquals("ok", saved.summary)
        assertNull(saved.referenceModel)
        assertEquals("bank", saved.bankBuiltAt)
        assertEquals(1234L, saved.updatedAtMs)
    }

    @Test
    fun validateRecordRejectsInvalidVerdictAndEmptyKeys() {
        try {
            ModelFingerprintRules.validateRecord(
                ModelFingerprintRules.SavedFingerprintRecord("p", "m", "failed"),
                1L,
            )
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("不支持固化 verdict=failed（失败或超时结果不会覆盖已有指纹标记）", e.message)
        }
        try {
            ModelFingerprintRules.validateRecord(
                ModelFingerprintRules.SavedFingerprintRecord(" ", "m", "match"), 1L,
            )
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("provider 与 model 不能为空", e.message)
        }
    }

    @Test
    fun upsertDeleteListRoundTrip() {
        val map = mutableMapOf<String, ModelFingerprintRules.SavedFingerprintRecord>()
        val first = ModelFingerprintRules.upsertRecord(
            map,
            ModelFingerprintRules.SavedFingerprintRecord("p1", "m1", "blind", updatedAtMs = 10),
            0L,
        )
        assertEquals(10L, first.updatedAtMs)
        ModelFingerprintRules.upsertRecord(
            map,
            ModelFingerprintRules.SavedFingerprintRecord("p2", "m2", "match", probability = 0.75, updatedAtMs = 20),
            0L,
        )
        ModelFingerprintRules.upsertRecord(
            map,
            ModelFingerprintRules.SavedFingerprintRecord("p1", "m1", "match", updatedAtMs = 30),
            0L,
        )
        assertEquals(2, map.size)
        assertEquals("match", map.values.first { it.model == "m1" }.verdict)
        // Newest first, stable order.
        val listed = ModelFingerprintRules.listRecords(map)
        assertEquals(listOf("p1", "p2"), listed.map { it.provider })
        assertEquals("p1\u0001m1", ModelFingerprintRules.recordKey("p1", "m1"))
        assertTrue(ModelFingerprintRules.deleteRecord(map, " p1 ", " m1 "))
        assertFalse(ModelFingerprintRules.deleteRecord(map, "p1", "m1"))
        assertEquals(1, map.size)
        try {
            ModelFingerprintRules.deleteRecord(map, "", "m")
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("provider 与 model 不能为空", e.message)
        }
    }

    @Test
    fun encodeDecodeRecordsRoundTrip() {
        val map = sortedMapOf(
            "b\u0001beta" to ModelFingerprintRules.SavedFingerprintRecord(
                provider = "b", model = "beta", verdict = "drift",
                topModel = "alpha", probability = 0.5, summary = "s",
                referenceModel = "alpha", bankBuiltAt = "bank", updatedAtMs = 5,
            ),
            "a\u0001alpha" to ModelFingerprintRules.SavedFingerprintRecord(
                provider = "a", model = "alpha", verdict = "match", updatedAtMs = 9,
            ),
        )
        val text = ModelFingerprintRules.encodeRecords(map)
        assertTrue(text.contains("updated_at_ms"))
        val decoded = ModelFingerprintRules.decodeRecords(text)
        assertEquals(map, decoded)
        // Null probability survives the round trip.
        assertNull(decoded.values.first { it.model == "alpha" }.probability)
        assertEquals(5L, decoded.values.first { it.model == "beta" }.updatedAtMs)
    }

    @Test
    fun decodeRecordsRejectsCorruptPayload() {
        try {
            ModelFingerprintRules.decodeRecords("not json")
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("解析已保存的指纹记录失败：无效 JSON", e.message)
        }
        try {
            ModelFingerprintRules.decodeRecords("{\"k\":\"text\"}")
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("不是对象"))
        }
        try {
            ModelFingerprintRules.decodeRecords("{\"k\":{}}")
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("缺少字段 `provider`"))
        }
    }

    @Test
    fun allowedVerdictsAndKvKeyMatchUpstream() {
        assertEquals(
            listOf("match", "mismatch", "drift", "blind", "not_model", "unscorable"),
            ModelFingerprintRules.ALLOWED_VERDICTS,
        )
        assertEquals("modelFingerprintRecords", ModelFingerprintRules.MODEL_FINGERPRINT_RECORDS_KV_KEY)
        assertTrue(ModelFingerprintRules.isAllowedVerdict("blind"))
        assertFalse(ModelFingerprintRules.isAllowedVerdict("failed"))
        assertEquals(
            listOf(
                "https://lm.ikale.io/data/",
                "https://cdn.jsdmirror.com/npm/lmfpd-data@latest/",
            ),
            ModelFingerprintRules.DEFAULT_DATA_URLS,
        )
    }

    @Test
    fun sha256HexMatchesKnownVector() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            ModelFingerprintRules.sha256Hex(ByteArray(0)),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            ModelFingerprintRules.sha256Hex("abc".toByteArray(Charsets.UTF_8)),
        )
    }
}
