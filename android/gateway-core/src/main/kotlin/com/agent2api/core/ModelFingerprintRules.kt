package com.agent2api.core

import java.security.MessageDigest
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.sqrt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// Pure-Kotlin port of upstream v3.7.6 core/fingerprint/{codec,records,ranker,features}.rs
// plus the static scoring parts of mod.rs and the static parse parts of store.rs
// (decode_data / parse_calibration). Based on the Ikaleio/lm-detector MIT algorithm
// (Copyright (c) 2026 xqy2006), ported 1:1 where feasible.
//
// Out of scope (documented omissions, see reports/model-fingerprint-pure.md):
//   - challenge.rs (cross-language probe prompt generation, network free but UI-facing)
//   - store.rs network refresh / zstd decompress / disk cache (Android uses its own storage)
//   - records.rs SQLite kv persistence (Android storage layer owns persistence; this file
//     provides the pure validation / merge / ordering / JSON codec parts)
// Reduction loops keep strict left-to-right order to stay aligned with the upstream
// TypeScript / Rust reference implementations (error < 1e-9).

object ModelFingerprintRules {

    const val MAX_SAFE_INTEGER: Long = (1L shl 53) - 1
    const val TOP_K_RESULTS: Int = 8
    const val TARGET_VALID_ROUNDS: Int = 3
    const val MAX_PROBE_ATTEMPTS: Int = 6

    const val MODEL_FINGERPRINT_RECORDS_KV_KEY: String = "modelFingerprintRecords"

    val ALLOWED_VERDICTS: List<String> = listOf(
        "match", "mismatch", "drift", "blind", "not_model", "unscorable",
    )

    val DEFAULT_DATA_URLS: List<String> = listOf(
        "https://lm.ikale.io/data/",
        "https://cdn.jsdmirror.com/npm/lmfpd-data@latest/",
    )

    private const val VALUE_MAX = 355
    private const val DIMENSION = 355
    private const val ALPHA = 0.5
    private val LAGS = intArrayOf(1, 2, 3, 5, 8, 13, 21, 34)
    private val LETTER = Regex("\\p{L}")

    private const val HELLINGER_DIM = 355
    private const val ORDERED_DIM = 74
    private val POSITIONAL_SIZES = listOf(355, 74, 102, 220)
    private const val POSITIONAL_DIM = 355 + 74 + 102 + 220
    private val POSITIONAL_WEIGHTS = doubleArrayOf(0.6, 0.15, 0.125, 0.125)
    private const val AUTOCORRELATION_LIMIT = -0.23
    private const val SMALL_STEP_SHARE_LIMIT = 0.05
    private const val NEARBY_PAIR_SHARE_LIMIT = 0.07
    private const val NEIGHBOURS = 7

    private const val DETECTOR_SCHEMA = "shared-detector-v2"

    // ---------------------------------------------------------------- features

    private fun value(digits: String): Int? {
        val trimmed = digits.trimStart('0')
        if (trimmed.length > 3) return null
        var acc = 0
        for (c in trimmed) acc = acc * 10 + (c - '0')
        return if (acc in 1..VALUE_MAX) acc else null
    }

    private inline fun digitRuns(text: String, body: (Int, Int) -> Unit) {
        var i = 0
        while (i < text.length) {
            while (i < text.length && text[i] !in '0'..'9') i++
            if (i == text.length) return
            val start = i
            while (i < text.length && text[i] in '0'..'9') i++
            body(start, i)
        }
    }

    // Extracts the longest contiguous digit run, splitting runs when letters appear
    // between numbers; only 1..=355 integers count.
    fun parseNumbers(text: String): List<Int> {
        var best: MutableList<Int> = mutableListOf()
        var current: MutableList<Int> = mutableListOf()
        var previousEnd = 0
        digitRuns(text) { start, end ->
            if (current.isNotEmpty() && previousEnd < start &&
                LETTER.containsMatchIn(text.substring(previousEnd, start))
            ) {
                if (current.size > best.size) {
                    best = current
                    current = mutableListOf()
                } else {
                    current.clear()
                }
            }
            value(text.substring(start, end))?.let { current.add(it) }
            previousEnd = end
        }
        return if (current.size > best.size) current else best
    }

    fun rawOutOfRangeCount(text: String): Int {
        var hits = 0
        digitRuns(text) { start, end ->
            if ((start > 0 && text[start - 1] == '-') || value(text.substring(start, end)) == null) {
                hits++
            }
        }
        return hits
    }

    fun minimumNumbers(expected: Long): Long =
        maxOf(80L, ceil(expected.toDouble() * 0.55).toLong())

    fun requestedNumbers(numbers: List<Int>, expected: Long): List<Int> =
        if (expected > 0 && numbers.size.toLong() > expected) {
            numbers.subList(0, expected.toInt())
        } else {
            numbers
        }

    // Upstream indexes counts[number - 1] and would panic on values outside 1..=355
    // (parse_numbers guarantees the range); the Kotlin port silently drops such values.
    private fun validNumbers(numbers: List<Int>): List<Int> =
        numbers.filter { it in 1..DIMENSION }

    private fun hellingerCounts(nums: List<Int>): DoubleArray {
        val counts = DoubleArray(DIMENSION)
        for (v in nums) counts[v - 1] += 1.0
        return counts
    }

    fun hellingerFeature(numbers: List<Int>): List<Double> {
        val counts = hellingerCounts(validNumbers(numbers))
        val total = counts.sum() + ALPHA * DIMENSION
        return counts.map { sqrt((it + ALPHA) / total) }
    }

    fun orderedBlockFeature(numbers: List<Int>): List<Double> {
        val nums = validNumbers(numbers)
        val pieces = ArrayList<Double>(4 * 16 + 10)
        val base = nums.size / 4
        val remainder = nums.size % 4
        var start = 0
        for (index in 0 until 4) {
            val size = base + if (index < remainder) 1 else 0
            val bins = DoubleArray(16) { 0.5 }
            for (k in start until start + size) {
                val v = nums[k]
                val idx = minOf(15, ((v - 1.0) / 355.0 * 16.0).toInt())
                bins[idx] += 1.0
            }
            val total = bins.sum()
            for (b in bins) pieces.add(sqrt(b / total))
            start += size
        }
        val lastDigits = DoubleArray(10) { 0.5 }
        for (v in nums) lastDigits[v % 10] += 1.0
        val total = lastDigits.sum()
        for (b in lastDigits) pieces.add(sqrt(b / total))
        return pieces
    }

    private fun positionKernel(numbers: List<Int>): List<Double> {
        val out = DoubleArray(34 * 3)
        val n = numbers.size.toDouble()
        for ((position, v0) in numbers.withIndex()) {
            val t = (position + 0.5) * 2.0 / n - 1.0
            val b0 = t
            val b1 = 0.5 * (3.0 * t * t - 1.0)
            val b2 = 0.5 * (5.0 * t * t * t - 3.0 * t)
            val v = v0.toDouble()
            for (k in 0 until 24) {
                val centre = 1.0 + k * 354.0 / 23.0
                val d = (v - centre) / 20.0
                val weight = exp(-0.5 * (d * d))
                out[k * 3] += weight * b0 / n
                out[k * 3 + 1] += weight * b1 / n
                out[k * 3 + 2] += weight * b2 / n
            }
            val k2 = 24 + (v0 % 10)
            out[k2 * 3] += b0 / n
            out[k2 * 3 + 1] += b1 / n
            out[k2 * 3 + 2] += b2 / n
        }
        return out.toList()
    }

    private fun centredTransitions(symbols: List<Int>, bins: Int, out: MutableList<Double>) {
        val joint = DoubleArray(bins * bins) { 0.5 }
        val total = maxOf(0, symbols.size - 1).toDouble() + 0.5 * (bins * bins)
        for (i in 0 until symbols.size - 1) {
            joint[symbols[i] * bins + symbols[i + 1]] += 1.0
        }
        for (i in joint.indices) joint[i] /= total
        val rowSums = DoubleArray(bins)
        for (r in 0 until bins) {
            var t = 0.0
            for (c in 0 until bins) t += joint[r * bins + c]
            rowSums[r] = t
        }
        val columnSums = DoubleArray(bins)
        for (b in 0 until bins) {
            var t = 0.0
            for (a in 0 until bins) t += joint[a * bins + b]
            columnSums[b] = t
        }
        for (i in joint.indices) out.add(joint[i] - rowSums[i / bins] * columnSums[i % bins])
    }

    private inline fun fraction(length: Int, test: (Int) -> Boolean): Double {
        var hits = 0
        for (i in 0 until length) if (test(i)) hits++
        return hits.toDouble() / length.toDouble()
    }

    private fun sign(v: Double): Int = if (v > 0.0) 1 else if (v < 0.0) -1 else 0

    private fun sequenceFeatures(numbers: List<Int>): List<Double> {
        val nums = validNumbers(numbers)
        val x = nums.map { it.toDouble() }
        val n = x.size
        val m = mean(x)
        val squaresSum = x.fold(0.0) { acc, v -> acc + (v - m) * (v - m) }
        val sd = rustMax(sqrt(squaresSum / n), 1.0)
        val s = x.map { (it - m) / sd }
        val out = ArrayList<Double>(220)
        for (lag in LAGS) {
            val count = maxOf(0, n - lag)
            val d = DoubleArray(count) { i -> x[i + lag] - x[i] }
            val products = DoubleArray(count) { i -> s[i + lag] * s[i] }
            val absolute = DoubleArray(count) { i -> abs(d[i]) }
            out.add(products.sum() / count)
            out.add(absolute.sum() / 355.0)
            out.add(fraction(count) { d[it] > 0.0 })
            out.add(fraction(count) { d[it] == 0.0 })
            out.add(fraction(count) { abs(d[it]) <= 5.0 })
            out.add(fraction(count) { abs(d[it]) <= 20.0 })
        }
        val octets = nums.map { minOf(7, (it - 1) * 8 / 355) }
        centredTransitions(octets, 8, out)
        val digits = nums.map { it % 10 }
        centredTransitions(digits, 10, out)
        val steps1 = maxOf(0, n - 1)
        val difference = DoubleArray(steps1) { i -> x[i + 1] - x[i] }
        val zStep = DoubleArray(steps1) { i -> abs(s[i + 1] - s[i]) }
        val steps2 = maxOf(0, n - 2)
        out.add(fraction(steps2) { sign(difference[it + 1]) == sign(difference[it]) })
        out.add(fraction(steps2) { difference[it + 1] == difference[it] })
        out.add(fraction(steps1) { nums[it] % 10 == nums[it + 1] % 10 })
        out.add(fraction(steps1) { zStep[it] > 1.0 })
        out.add(fraction(steps1) { zStep[it] > 2.0 })
        val buckets = nums.map { minOf(15, (it - 1) * 16 / 355) }
        for (width in intArrayOf(4, 8, 16)) {
            var total = 0.0
            for (w in 0 until maxOf(0, buckets.size - width + 1)) {
                var seen = 0
                for (k in w until w + width) seen = seen or (1 shl buckets[k])
                total += seen.countOneBits() / width.toDouble()
            }
            out.add(total / maxOf(0, n - width + 1).toDouble())
        }
        return out
    }

    fun positionalFeatures(numbers: List<Int>): List<List<Double>> = listOf(
        hellingerFeature(numbers),
        orderedBlockFeature(numbers),
        positionKernel(numbers),
        sequenceFeatures(numbers),
    )

    // ------------------------------------------------------------------ math

    private fun dot(a: List<Double>, b: List<Double>): Double {
        var total = 0.0
        val n = minOf(a.size, b.size)
        for (i in 0 until n) total += a[i] * b[i]
        return total
    }

    private fun mean(values: List<Double>): Double = values.sum() / values.size

    // Rust f64::max returns the other operand when one side is NaN.
    private fun rustMax(a: Double, b: Double): Double = when {
        a.isNaN() -> b
        b.isNaN() -> a
        else -> if (a >= b) a else b
    }

    private fun jsMax(values: List<Double>): Double {
        var best = Double.NEGATIVE_INFINITY
        for (v in values) if (v.isNaN() || v > best) best = v
        return best
    }

    private fun norm(values: List<Double>): List<Double> {
        val n = rustMax(sqrt(dot(values, values)), 1e-12)
        return values.map { it / n }
    }

    private fun z(values: List<Double>): List<Double> {
        val m = mean(values)
        val variance = values.fold(0.0) { acc, v -> acc + (v - m) * (v - m) } / values.size
        val s = rustMax(sqrt(variance), 1e-12)
        return values.map { (it - m) / s }
    }

    private fun columnMean(rows: List<List<Double>>): List<Double> {
        if (rows.isEmpty()) return emptyList()
        val width = rows[0].size
        return (0 until width).map { i ->
            var t = 0.0
            for (row in rows) t += row[i]
            t / rows.size
        }
    }

    private fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val i = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[i] else (sorted[i - 1] + sorted[i]) / 2.0
    }

    // Bit-level ordering identical to Rust f64::total_cmp (for canonical NaN patterns).
    private fun totalCompare(a: Double, b: Double): Int {
        val la0 = java.lang.Double.doubleToLongBits(a)
        val lb0 = java.lang.Double.doubleToLongBits(b)
        val la = la0 xor ((la0 shr 63) and Long.MAX_VALUE)
        val lb = lb0 xor ((lb0 shr 63) and Long.MAX_VALUE)
        return la.compareTo(lb)
    }

    // Iterator::max_by keeps the LAST maximum on ties; NaN sorts greatest.
    private fun argMaxTotal(values: List<Double>): Int? {
        var best = -1
        var bestScore = Double.NEGATIVE_INFINITY
        for (i in values.indices) {
            if (best == -1 || totalCompare(values[i], bestScore) >= 0) {
                best = i
                bestScore = values[i]
            }
        }
        return if (best == -1) null else best
    }

    // ----------------------------------------------------------- ranker types

    class Preprocessing(val mean: List<Double>, val scale: List<Double>)

    class FeatureBank(
        val featureMean: List<Double>,
        val featureScale: List<Double>,
        val nuisanceBasis: List<List<Double>>,
        val centroids: List<List<Double>>,
    )

    class References(val width: Int, rows: List<List<Double>>) {
        private val storedRows: List<List<Double>> = rows
        private val norms: List<Double> = rows.map { row -> dot(row, row) }

        internal fun nearest(x: List<Double>, xx: Double, distances: MutableList<Double>): Double {
            distances.clear()
            for ((i, row) in storedRows.withIndex()) {
                val d = xx + norms[i] - 2.0 * dot(x, row)
                distances.add(rustMax(d, 0.0))
            }
            distances.sort()
            val take = minOf(NEIGHBOURS, distances.size)
            var total = 0.0
            for (i in 0 until take) total += distances[i]
            return total / take
        }
    }

    class PositionalHead(
        val params: List<Preprocessing>,
        val weights: List<List<Double>>,
        val bias: List<Double>,
    )

    class SequenceShape(
        val autocorrelation: Double,
        val smallStepShare: Double,
        val modelLike: Boolean,
    )

    class Ranker(
        val headParams: List<Preprocessing>,
        val fullParams: List<Preprocessing>,
        val ldaWeights: List<List<Double>>,
        val ldaBias: List<Double>,
        val references: List<References>,
        val hellinger: FeatureBank,
        val ordered: FeatureBank,
        val environmentCentroids: List<List<List<Double>>>,
        val blendFrequency: Double,
        val blendPositional: Double,
        val positional: PositionalHead,
    ) {
        private fun transform(blocks: List<List<Double>>, params: List<Preprocessing>): List<Double> {
            val out = ArrayList<Double>(blocks[0].size + blocks[1].size)
            for (j in params.indices) {
                val block = blocks[j]
                val p = params[j]
                val scaled = ArrayList<Double>(block.size)
                val lim = minOf(block.size, p.mean.size, p.scale.size)
                for (i in 0 until lim) scaled.add((block[i] - p.mean[i]) / p.scale[i])
                val weight = sqrt(if (j == 0) 0.75 else 0.25)
                for (v in norm(scaled)) out.add(v * weight)
            }
            return out
        }

        private fun centered(values: List<Double>, bank: FeatureBank): List<Double> {
            val out = ArrayList<Double>(values.size)
            val lim = minOf(values.size, bank.featureMean.size, bank.featureScale.size)
            for (i in 0 until lim) out.add((values[i] - bank.featureMean[i]) / bank.featureScale[i])
            return out
        }

        private fun subtract(values: List<Double>, basis: List<List<Double>>): List<Double> {
            val coefficients = basis.map { row -> dot(values, row) }
            return values.indices.map { i ->
                var s = 0.0
                for ((j, row) in basis.withIndex()) s += coefficients[j] * row[i]
                values[i] - s
            }
        }

        private fun baseline(hellingerValues: List<Double>, orderedValues: List<Double>): List<Double> {
            val h = hellinger
            val o = ordered
            val hUnit = norm(subtract(centered(hellingerValues, h), h.nuisanceBasis))
            val marginal = h.centroids.map { row -> dot(hUnit, row) }
            val oCentered = centered(orderedValues, o)
            val projected = norm(subtract(oCentered, o.nuisanceBasis))
            val raw = norm(oCentered)
            val templates = (0 until o.centroids.size).map { i ->
                jsMax(environmentCentroids.map { rows -> dot(raw, rows[i]) })
            }
            val nuisance = o.centroids.map { row -> dot(projected, row) }
            val tz = z(templates)
            val nz = z(nuisance)
            val orderedZ = z((0 until minOf(tz.size, nz.size)).map { 0.5 * tz[it] + 0.5 * nz[it] })
            val marginalZ = z(marginal)
            return (0 until minOf(marginalZ.size, orderedZ.size)).map {
                0.5 * marginalZ[it] + 0.5 * orderedZ[it]
            }
        }

        private fun positionalDecision(numbers: List<Int>): List<Double> {
            val head = positional
            val x = ArrayList<Double>(head.weights[0].size)
            val blocks = positionalFeatures(numbers)
            for (j in 0 until minOf(head.params.size, blocks.size)) {
                val block = blocks[j]
                val p = head.params[j]
                val scaled = ArrayList<Double>(block.size)
                val lim = minOf(block.size, p.mean.size, p.scale.size)
                for (i in 0 until lim) scaled.add((block[i] - p.mean[i]) / p.scale[i])
                val length = rustMax(sqrt(dot(scaled, scaled)), 1e-12)
                val weight = sqrt(POSITIONAL_WEIGHTS[j])
                for (v in scaled) x.add(v / length * weight)
            }
            val out = ArrayList<Double>(minOf(head.weights.size, head.bias.size))
            for (i in 0 until minOf(head.weights.size, head.bias.size)) {
                val row = head.weights[i]
                var acc = head.bias[i]
                val lim = minOf(row.size, x.size)
                for (k in 0 until lim) acc += row[k] * x[k]
                out.add(acc)
            }
            return out
        }

        // Returns null when the computation produces non-finite values (mirrors upstream).
        fun rank(numbers: List<List<Int>>): List<Double>? {
            if (numbers.isEmpty()) return null
            val full = numbers.map { n -> listOf(hellingerFeature(n), orderedBlockFeature(n)) }
            val ax = full.map { pair -> transform(pair, fullParams) }
            val lda = numbers.map { n ->
                val head = n.subList(0, minOf(n.size, 128))
                val x = transform(listOf(hellingerFeature(head), orderedBlockFeature(head)), headParams)
                val lim = minOf(ldaWeights.size, ldaBias.size)
                val scores = ArrayList<Double>(lim)
                for (i in 0 until lim) scores.add(dot(ldaWeights[i], x) + ldaBias[i])
                z(scores)
            }
            val l = z(columnMean(lda))
            val norms = ax.map { x -> dot(x, x) }
            val distances = ArrayList<Double>()
            val negatives = ArrayList<Double>(ax.size)
            val near = z(references.map { ref ->
                negatives.clear()
                for ((i, x) in ax.withIndex()) negatives.add(-ref.nearest(x, norms[i], distances))
                median(negatives)
            })
            val baselines = full.map { pair -> baseline(pair[0], pair[1]) }
            val base = z(columnMean(baselines))
            val frequency = z((0 until minOf(l.size, near.size, base.size)).map {
                0.5 * l[it] + 0.25 * near[it] + 0.25 * base[it]
            })
            val decisions = numbers.map { n -> z(positionalDecision(n)) }
            val positionalScore = z(columnMean(decisions))
            val ranking = (0 until minOf(frequency.size, positionalScore.size)).map {
                blendFrequency * frequency[it] + blendPositional * positionalScore[it]
            }
            return if (ranking.all { it.isFinite() }) ranking else null
        }
    }

    fun calibrate(ranking: List<Double>, tau: Double): List<Double> {
        val logits = ranking.map { score -> tau * score }
        val maximum = jsMax(logits)
        val weights = logits.map { v -> exp(v - maximum) }
        val total = weights.sum()
        return weights.map { it / total }
    }

    private fun nearbyPairShare(numbers: List<Int>): Double {
        var close = 0
        var pairs = 0
        for (lag in 1..3) {
            for (i in lag until numbers.size) {
                if (abs(numbers[i].toLong() - numbers[i - lag].toLong()) <= 20) close++
                pairs++
            }
        }
        if (pairs == 0) return 1.0
        return close.toDouble() / pairs
    }

    fun sequenceShape(numbers: List<List<Int>>): SequenceShape {
        val autocorrelations = ArrayList<Double>(numbers.size)
        val smallSteps = ArrayList<Double>(numbers.size)
        for (n in numbers) {
            val x = n.map { it.toDouble() }
            val m = mean(x)
            val variance = x.fold(0.0) { acc, v -> acc + (v - m) * (v - m) } / x.size
            val steps = maxOf(0, x.size - 1)
            if (steps == 0) {
                autocorrelations.add(1.0)
                smallSteps.add(1.0)
                continue
            }
            var ac = 0.0
            for (i in 0 until steps) ac += (x[i + 1] - m) * (x[i] - m)
            ac = if (variance != 0.0) ac / steps / variance else 1.0
            var small = 0.0
            for (i in 0 until steps) if (abs(x[i + 1] - x[i]) <= 20.0) small += 1.0
            small /= steps
            autocorrelations.add(ac)
            smallSteps.add(small)
        }
        val autocorrelation = median(autocorrelations)
        val smallStepShare = median(smallSteps)
        val nearbyPair = median(numbers.map { n -> nearbyPairShare(n) })
        return SequenceShape(
            autocorrelation = autocorrelation,
            smallStepShare = smallStepShare,
            modelLike = autocorrelation <= AUTOCORRELATION_LIMIT ||
                smallStepShare <= SMALL_STEP_SHARE_LIMIT ||
                nearbyPair <= NEARBY_PAIR_SHARE_LIMIT,
        )
    }

    // ------------------------------------------------------------------ codec

    // shared_detector.bin: u32 LE header length + UTF-8 JSON header + 4-byte aligned
    // padding + float32 weights grouped by byte plane.
    class Decoded(val header: JsonElement, floats: List<Float>) {
        private val floats: List<Double> = floats.map { it.toDouble() }

        val floatCount: Int get() = floats.size

        fun vec(value: JsonElement?): List<Double>? {
            val obj = value as? JsonObject
            if (obj != null && obj.containsKey("\$f32")) {
                val offset = obj.jsonU64Raw("\$f32") ?: return null
                val n = obj.jsonU64Raw("n") ?: return null
                if (offset < 0 || n < 0 || offset > Long.MAX_VALUE - n) return null
                val end = offset + n
                if (end > floats.size) return null
                return floats.subList(offset.toInt(), end.toInt())
            }
            val arr = value as? JsonArray ?: return null
            return arr.map { el -> el.jsonF64Raw() ?: return null }
        }

        private fun mat(value: JsonElement?): List<List<Double>>? {
            val arr = value as? JsonArray ?: return null
            return arr.map { row -> vec(row) ?: return null }
        }

        private fun rows(value: JsonElement?, rows: Int, columns: Int): List<List<Double>>? {
            val matrix = mat(value) ?: return null
            if (matrix.size != rows) return null
            if (matrix.any { row -> row.size != columns }) return null
            return matrix
        }

        private fun sized(value: JsonElement?, length: Int): List<Double>? {
            val v = vec(value) ?: return null
            return if (v.size == length) v else null
        }

        private fun preprocessing(value: JsonElement?, sizes: List<Int>): List<Preprocessing>? {
            val blocks = value as? JsonArray ?: return null
            if (blocks.size != sizes.size) return null
            val out = ArrayList<Preprocessing>(blocks.size)
            for ((index, block) in blocks.withIndex()) {
                val size = sizes[index]
                val mean = sized(field(block, "mean"), size) ?: return null
                val scale = sized(field(block, "scale"), size) ?: return null
                out.add(Preprocessing(mean, scale))
            }
            return out
        }

        private fun featureBank(value: JsonElement?, models: Int, size: Int): FeatureBank? {
            val nuisanceBasis = mat(field(value, "nuisance_basis")) ?: return null
            if (nuisanceBasis.any { row -> row.size != size }) return null
            val featureMean = sized(field(value, "feature_mean"), size) ?: return null
            val featureScale = sized(field(value, "feature_scale"), size) ?: return null
            val centroids = rows(field(value, "centroids"), models, size) ?: return null
            return FeatureBank(featureMean, featureScale, nuisanceBasis, centroids)
        }

        fun ranker(models: Int): Ranker? {
            if (models <= 0) return null
            val ranker = field(header, "ranker")
            val bank = field(ranker, "bank")
            val width = HELLINGER_DIM + ORDERED_DIM
            val references = (field(ranker, "references") as? JsonArray)?.map { own ->
                val rowsList = mat(own) ?: return null
                if (rowsList.isEmpty() || rowsList.any { row -> row.size != width }) return null
                References(width, rowsList)
            } ?: return null
            val orderedBlocks = field(bank, "ordered_blocks")
            val environmentCentroids =
                (field(orderedBlocks, "environment_centroids") as? JsonArray)?.map { rowsJson ->
                    rows(rowsJson, models, ORDERED_DIM) ?: return null
                } ?: return null
            val positional = field(ranker, "positional")
            val blend = field(ranker, "blend")
            if (references.size != models || environmentCentroids.isEmpty()) return null
            val blendFrequency = field(blend, "frequency")?.jsonF64Raw() ?: return null
            val blendPositional = field(blend, "positional")?.jsonF64Raw() ?: return null
            val headParams = preprocessing(field(ranker, "head_params"), listOf(HELLINGER_DIM, ORDERED_DIM)) ?: return null
            val fullParams = preprocessing(field(ranker, "full_params"), listOf(HELLINGER_DIM, ORDERED_DIM)) ?: return null
            val ldaWeights = rows(field(ranker, "lda_weights"), models, width) ?: return null
            val ldaBias = sized(field(ranker, "lda_bias"), models) ?: return null
            val hellingerBank = featureBank(field(bank, "hellinger"), models, HELLINGER_DIM) ?: return null
            val orderedBank = featureBank(orderedBlocks, models, ORDERED_DIM) ?: return null
            val positionalParams = preprocessing(field(positional, "params"), POSITIONAL_SIZES) ?: return null
            val positionalWeights = rows(field(positional, "weights"), models, POSITIONAL_DIM) ?: return null
            val positionalBias = sized(field(positional, "bias"), models) ?: return null
            return Ranker(
                headParams = headParams,
                fullParams = fullParams,
                ldaWeights = ldaWeights,
                ldaBias = ldaBias,
                references = references,
                hellinger = hellingerBank,
                ordered = orderedBank,
                environmentCentroids = environmentCentroids,
                blendFrequency = blendFrequency,
                blendPositional = blendPositional,
                positional = PositionalHead(positionalParams, positionalWeights, positionalBias),
            )
        }
    }

    fun decodeDetectorBin(data: ByteArray): Decoded? {
        if (data.size < 4) return null
        val length = (
            (data[0].toInt() and 0xFF) or
                ((data[1].toInt() and 0xFF) shl 8) or
                ((data[2].toInt() and 0xFF) shl 16) or
                ((data[3].toInt() and 0xFF) shl 24)
            ).toLong() and 0xFFFFFFFFL
        val headerEnd = 4L + length
        if (headerEnd > data.size || headerEnd > Int.MAX_VALUE) return null
        val headerText = runCatching {
            data.decodeToString(4, headerEnd.toInt(), throwOnInvalidSequence = true)
        }.getOrNull() ?: return null
        val header = runCatching { Json.parseToJsonElement(headerText) }.getOrNull() ?: return null
        val start = ((headerEnd + 3) / 4) * 4
        if (start > data.size) return null
        val startInt = start.toInt()
        val planesLen = data.size - startInt
        if (planesLen < 0 || planesLen % 4 != 0) return null
        val count = planesLen / 4
        val floats = ArrayList<Float>(count)
        for (i in 0 until count) {
            val b0 = data[startInt + i].toInt() and 0xFF
            val b1 = data[startInt + count + i].toInt() and 0xFF
            val b2 = data[startInt + 2 * count + i].toInt() and 0xFF
            val b3 = data[startInt + 3 * count + i].toInt() and 0xFF
            floats.add(Float.fromBits(b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)))
        }
        return Decoded(header, floats)
    }

    private fun field(value: JsonElement?, key: String): JsonElement? =
        (value as? JsonObject)?.get(key)

    private fun JsonElement.jsonF64Raw(): Double? =
        (this as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toDoubleOrNull()

    private fun JsonObject.jsonF64Raw(key: String): Double? = get(key)?.jsonF64Raw()

    // serde Value::as_u64 only accepts non-negative integral JSON numbers.
    private fun JsonObject.jsonU64Raw(key: String): Long? =
        (get(key) as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toLongOrNull()?.takeIf { it >= 0 }

    private fun JsonObject.jsonStr(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.jsonStrings(key: String): List<String>? {
        val arr = get(key) as? JsonArray ?: return null
        return arr.map { el -> (el as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null }
    }

    // ------------------------------------------------- reference data + decode

    class BankModelInfo(
        val id: String,
        val displayName: String,
        val family: String,
        val familyName: String,
        val responseCount: Double = 0.0,
    )

    class CalibrationInfo(
        val method: String,
        val run: String,
        val tau: Double,
        val sha256: String?,
    )

    class ReferenceData(
        val builtAt: String,
        val baseSha256: String,
        val detectorSha256: String,
        val models: List<BankModelInfo>,
        val ranker: Ranker,
        val calibration: Pair<CalibrationInfo, Double>?,
    )

    private fun parseCalibration(header: JsonObject, modelIds: List<String>): Pair<CalibrationInfo, Double>? {
        val head = header["calibration"] as? JsonObject ?: return null
        val binding = head["binding"] as? JsonObject ?: return null
        val tau = head.jsonF64Raw("tau") ?: return null
        val valid = head.jsonStr("schema") == "shared-confidence-v2" &&
            head.jsonStr("method") == "ranking-temperature" &&
            tau.isFinite() &&
            tau in 0.001..1000.0 &&
            binding.jsonStr("base_sha256") != null &&
            binding.jsonStr("base_sha256") == header.jsonStr("base_sha256") &&
            binding.jsonStr("reference_sha256") != null &&
            binding.jsonStr("reference_sha256") == header.jsonStr("source_reference_sha256") &&
            binding.jsonStrings("model_ids") == modelIds
        if (!valid) return null
        val info = CalibrationInfo(
            method = "ranking-temperature",
            run = head.jsonStr("calibration_run") ?: "",
            tau = tau,
            sha256 = header.jsonStr("calibration_sha256"),
        )
        return info to tau
    }

    // Static port of store.rs decode_data: bundle.json + shared_detector.bin bytes
    // (already decompressed) -> ReferenceData. Throws IllegalArgumentException with the
    // upstream error messages.
    fun decodeData(bundleBytes: ByteArray, detectorBytes: ByteArray, detectorSha256: String): ReferenceData {
        val bundle = runCatching {
            Json.parseToJsonElement(bundleBytes.decodeToString()) as? JsonObject
        }.getOrNull() ?: throw IllegalArgumentException("指纹库元数据解析失败：无效 JSON")
        val builtAt = bundle.jsonStr("built_at")
        val rawModels = bundle["models"] as? JsonArray
            ?: throw IllegalArgumentException("指纹库元数据解析失败：missing field `models`")
        val models = rawModels.mapIndexed { index, el ->
            val m = el as? JsonObject
                ?: throw IllegalArgumentException("指纹库元数据解析失败：models[$index] 不是对象")
            BankModelInfo(
                id = m.jsonStr("id")
                    ?: throw IllegalArgumentException("指纹库元数据解析失败：models[$index] 缺少字段 `id`"),
                displayName = m.jsonStr("display_name")
                    ?: throw IllegalArgumentException("指纹库元数据解析失败：models[$index] 缺少字段 `display_name`"),
                family = m.jsonStr("family")
                    ?: throw IllegalArgumentException("指纹库元数据解析失败：models[$index] 缺少字段 `family`"),
                familyName = m.jsonStr("family_name")
                    ?: throw IllegalArgumentException("指纹库元数据解析失败：models[$index] 缺少字段 `family_name`"),
                responseCount = m.jsonF64Raw("response_count")
                    ?: throw IllegalArgumentException("指纹库元数据解析失败：models[$index] 缺少字段 `response_count`"),
            )
        }
        val decoded = decodeDetectorBin(detectorBytes)
            ?: throw IllegalArgumentException("指纹权重文件格式损坏或版本不兼容")
        val header = decoded.header as? JsonObject
            ?: throw IllegalArgumentException("指纹权重文件格式损坏或版本不兼容")
        val modelIds = header.jsonStrings("model_ids") ?: emptyList()
        val responseCounts = header["response_counts"]?.let { decoded.vec(it) } ?: emptyList()
        val matches = header.jsonStr("schema") == DETECTOR_SCHEMA &&
            builtAt != null &&
            builtAt == header.jsonStr("bank_built_at") &&
            models.size == modelIds.size &&
            responseCounts.size == modelIds.size &&
            models.indices.all { i ->
                models[i].id == modelIds[i] && models[i].responseCount == responseCounts[i]
            }
        if (!matches) throw IllegalArgumentException("指纹参考库与权重头部不匹配")
        val ranker = decoded.ranker(modelIds.size)
            ?: throw IllegalArgumentException("指纹排序器矩阵维度校验失败")
        val calibration = parseCalibration(header, modelIds)
        val baseSha256 = header.jsonStr("base_sha256")
            ?: throw IllegalArgumentException("指纹权重缺少 base_sha256")
        return ReferenceData(
            builtAt = builtAt,
            baseSha256 = baseSha256,
            detectorSha256 = detectorSha256,
            models = models,
            ranker = ranker,
            calibration = calibration,
        )
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = StringBuilder(64)
        for (b in digest) out.append("%02x".format(Locale.ROOT, b.toInt() and 0xFF))
        return out.toString()
    }

    // --------------------------------------------------------- records (pure)

    data class SavedFingerprintRecord(
        val provider: String,
        val model: String,
        val verdict: String,
        val topModel: String = "",
        val probability: Double? = null,
        val summary: String = "",
        val referenceModel: String? = null,
        val bankBuiltAt: String = "",
        val updatedAtMs: Long = 0,
    )

    fun isAllowedVerdict(verdict: String): Boolean = verdict in ALLOWED_VERDICTS

    fun recordKey(provider: String, model: String): String =
        provider.trim() + "\u0001" + model.trim()

    // Mirrors records.rs upsert validation: trims fields, rejects invalid verdicts so
    // failed / timed-out probes never overwrite existing marks, normalizes probability
    // and timestamps. Throws IllegalArgumentException with the upstream messages.
    fun validateRecord(record: SavedFingerprintRecord, nowMs: Long): SavedFingerprintRecord {
        val provider = record.provider.trim()
        val model = record.model.trim()
        val verdict = record.verdict.trim()
        val topModel = record.topModel.trim()
        val summary = record.summary.trim()
        val bankBuiltAt = record.bankBuiltAt.trim()
        val referenceModel = record.referenceModel?.trim()?.takeIf { it.isNotEmpty() }
        if (provider.isEmpty() || model.isEmpty()) {
            throw IllegalArgumentException("provider 与 model 不能为空")
        }
        if (!ALLOWED_VERDICTS.contains(verdict)) {
            throw IllegalArgumentException(
                "不支持固化 verdict=$verdict（失败或超时结果不会覆盖已有指纹标记）"
            )
        }
        var probability = record.probability
        if (probability != null && !probability.isFinite()) probability = null
        var updatedAtMs = record.updatedAtMs
        if (updatedAtMs <= 0) updatedAtMs = nowMs
        return SavedFingerprintRecord(
            provider = provider,
            model = model,
            verdict = verdict,
            topModel = topModel,
            probability = probability,
            summary = summary,
            referenceModel = referenceModel,
            bankBuiltAt = bankBuiltAt,
            updatedAtMs = updatedAtMs,
        )
    }

    fun upsertRecord(
        map: MutableMap<String, SavedFingerprintRecord>,
        record: SavedFingerprintRecord,
        nowMs: Long,
    ): SavedFingerprintRecord {
        val saved = validateRecord(record, nowMs)
        map[recordKey(saved.provider, saved.model)] = saved
        return saved
    }

    fun deleteRecord(map: MutableMap<String, SavedFingerprintRecord>, provider: String, model: String): Boolean {
        val p = provider.trim()
        val m = model.trim()
        if (p.isEmpty() || m.isEmpty()) {
            throw IllegalArgumentException("provider 与 model 不能为空")
        }
        return map.remove(recordKey(p, m)) != null
    }

    // All persisted marks, newest first (stable sort, mirrors upstream).
    fun listRecords(map: Map<String, SavedFingerprintRecord>): List<SavedFingerprintRecord> =
        map.values.sortedByDescending { it.updatedAtMs }

    fun encodeRecords(map: Map<String, SavedFingerprintRecord>): String {
        val obj = buildJsonObject {
            for ((key, record) in map.toSortedMap()) put(key, record.toJson())
        }
        return obj.toString()
    }

    fun decodeRecords(text: String): Map<String, SavedFingerprintRecord> {
        val obj = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
            ?: throw IllegalStateException("解析已保存的指纹记录失败：无效 JSON")
        return obj.entries.associate { (key, el) ->
            val record = el as? JsonObject
                ?: throw IllegalStateException("解析已保存的指纹记录失败：$key 不是对象")
            key to recordFromJson(record, key)
        }
    }

    private fun SavedFingerprintRecord.toJson(): JsonObject = buildJsonObject {
        put("provider", JsonPrimitive(provider))
        put("model", JsonPrimitive(model))
        put("verdict", JsonPrimitive(verdict))
        put("top_model", JsonPrimitive(topModel))
        put("probability", probability?.let { JsonPrimitive(it) } ?: JsonNull)
        put("summary", JsonPrimitive(summary))
        put("reference_model", referenceModel?.let { JsonPrimitive(it) } ?: JsonNull)
        put("bank_built_at", JsonPrimitive(bankBuiltAt))
        put("updated_at_ms", JsonPrimitive(updatedAtMs))
    }

    private fun recordFromJson(obj: JsonObject, key: String): SavedFingerprintRecord {
        val provider = obj.jsonStr("provider")
            ?: throw IllegalStateException("解析已保存的指纹记录失败：$key 缺少字段 `provider`")
        val model = obj.jsonStr("model")
            ?: throw IllegalStateException("解析已保存的指纹记录失败：$key 缺少字段 `model`")
        val verdict = obj.jsonStr("verdict")
            ?: throw IllegalStateException("解析已保存的指纹记录失败：$key 缺少字段 `verdict`")
        return SavedFingerprintRecord(
            provider = provider,
            model = model,
            verdict = verdict,
            topModel = obj.jsonStr("top_model") ?: "",
            probability = obj.jsonF64Raw("probability"),
            summary = obj.jsonStr("summary") ?: "",
            referenceModel = obj.jsonStr("reference_model"),
            bankBuiltAt = obj.jsonStr("bank_built_at") ?: "",
            updatedAtMs = (obj["updated_at_ms"] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toLongOrNull() ?: 0L,
        )
    }

    // ----------------------------------------------------- analysis structures

    data class ProbeOutput(val text: String, val expectedCount: Long)

    data class ProbeDiagnostic(
        val index: Int,
        val parsedNumbers: Int,
        val minimumNumbers: Long,
        val accepted: Boolean,
        val rawOutOfRangeCount: Int,
        var roundTopModel: String? = null,
        var roundTopName: String? = null,
    )

    data class CandidateResult(
        val model: String,
        val displayName: String,
        val family: String,
        val familyName: String,
        val score: Double,
        val probability: Double?,
        val relativeShare: Double,
    )

    data class EvidenceInfo(val label: String, val reason: String, val method: String)

    data class FingerprintAnalysis(
        val decision: String,
        val verdict: String,
        val prediction: String,
        val predictionName: String,
        val familyPrediction: String,
        val familyPredictionName: String,
        val referenceModel: String?,
        val rankingScore: Double?,
        val probability: Double?,
        val probabilityStatus: String,
        val calibration: CalibrationInfo?,
        val canSupplement: Boolean,
        val usedOutputs: Int,
        val totalOutputs: Int,
        val diagnostics: List<ProbeDiagnostic>,
        val sequence: SequenceShape?,
        val results: List<CandidateResult>,
        val evidence: EvidenceInfo,
        val summary: String,
        val bankBuiltAt: String,
        val bankModelCount: Int,
    )

    fun normalizeId(raw: String): String {
        val lowered = StringBuilder(raw.length)
        for (c in raw.trim()) {
            lowered.append(if (c in 'A'..'Z') (c.code + 32).toChar() else c)
        }
        return lowered.toString().replace('_', '-').replace(' ', '-')
    }

    fun modelMatchesReference(candidate: String, reference: String): Boolean {
        val a = normalizeId(candidate)
        val b = normalizeId(reference)
        return a.isNotEmpty() && a == b
    }

    // Pure replacement of upstream async analyze(): validation + scoreWithData.
    // Throws IllegalArgumentException on invalid inputs (upstream returns Err(String)),
    // IllegalStateException when the ranking computation is non-finite.
    fun analyze(outputs: List<ProbeOutput>, referenceModel: String?, data: ReferenceData): FingerprintAnalysis {
        if (outputs.isEmpty() ||
            outputs.size > MAX_PROBE_ATTEMPTS ||
            outputs.any { it.expectedCount == 0L || it.expectedCount > MAX_SAFE_INTEGER }
        ) {
            throw IllegalArgumentException(
                "每次指纹分析需提供 1 到 $MAX_PROBE_ATTEMPTS 条带有效期望数量（expected_count）的探针回答"
            )
        }
        if (data.models.isEmpty()) {
            throw IllegalArgumentException("指纹参考库为空，无法评分")
        }
        val refOpt = referenceModel?.trim()?.takeIf { it.isNotEmpty() }
        return scoreWithData(outputs, refOpt, data)
    }

    internal fun scoreWithData(
        outputs: List<ProbeOutput>,
        referenceModel: String?,
        data: ReferenceData,
    ): FingerprintAnalysis {
        val parsed = outputs.map { out -> parseNumbers(out.text) }
        val diagnostics = outputs.mapIndexed { index, out ->
            val numbers = parsed[index]
            val minimum = minimumNumbers(out.expectedCount)
            ProbeDiagnostic(
                index = index,
                parsedNumbers = numbers.size,
                minimumNumbers = minimum,
                accepted = numbers.size.toLong() >= minimum,
                rawOutOfRangeCount = rawOutOfRangeCount(out.text),
            )
        }
        val scored = parsed.mapIndexed { index, numbers ->
            requestedNumbers(numbers, outputs[index].expectedCount)
        }
        val accepted = scored.zip(diagnostics)
            .filter { (_, d) -> d.accepted }
            .map { (n, _) -> n }
            .take(TARGET_VALID_ROUNDS)
        val total = outputs.size
        val used = accepted.size
        val invalid = diagnostics.count { !it.accepted }
        val sequence = if (used > 0) sequenceShape(accepted) else null
        val modelLike = sequence?.modelLike == true

        val refOpt = referenceModel
        val bankBuiltAt = data.builtAt
        val bankModelCount = data.models.size

        if (used == 0) {
            val canSupplement = total < MAX_PROBE_ATTEMPTS
            val (reason, summary) = if (total == 1) {
                "模型回复中提取到的 1–355 有效整数不足最低门槛（需至少达到期望数量的 55% 且 ≥ 80 个），可能触发了请求失败、拒答、格式异常或输出截断。" to
                    "未提取到足够数量的有效整数，无法生成指纹排名。"
            } else {
                "已测 $total 轮，均未提取到足够数量的 1–355 有效整数（每轮需达到期望数量的 55% 且 ≥ 80 个），可能触发了请求失败、拒答、格式异常或输出截断。" to
                    "已测 $total 轮，均未提取到足够数量的有效整数，无法生成指纹排名。"
            }
            return FingerprintAnalysis(
                decision = "unscorable",
                verdict = "unscorable",
                prediction = "",
                predictionName = "暂不可评分",
                familyPrediction = "",
                familyPredictionName = "",
                referenceModel = refOpt,
                rankingScore = null,
                probability = null,
                probabilityStatus = "unavailable",
                calibration = null,
                canSupplement = canSupplement,
                usedOutputs = 0,
                totalOutputs = total,
                diagnostics = diagnostics,
                sequence = sequence,
                results = emptyList(),
                evidence = EvidenceInfo(
                    label = "有效数字不足",
                    reason = reason,
                    method = "minimum-number-check",
                ),
                summary = summary,
                bankBuiltAt = bankBuiltAt,
                bankModelCount = bankModelCount,
            )
        }

        if (!modelLike) {
            return FingerprintAnalysis(
                decision = "not_model",
                verdict = "not_model",
                prediction = "",
                predictionName = "不像语言模型回答",
                familyPrediction = "",
                familyPredictionName = "",
                referenceModel = refOpt,
                rankingScore = null,
                probability = null,
                probabilityStatus = "unavailable",
                calibration = null,
                canSupplement = false,
                usedOutputs = used,
                totalOutputs = total,
                diagnostics = diagnostics,
                sequence = sequence,
                results = emptyList(),
                evidence = EvidenceInfo(
                    label = "不像语言模型回答",
                    reason = "相邻数字的分布规律与语言模型直觉输出显著不同，常见于上游调用了代码执行器、伪随机数工具，或输出了排序/规律序列。",
                    method = "sequence-shape",
                ),
                summary = "序列分布疑似程序生成或存在强规律，已拒绝排序。",
                bankBuiltAt = bankBuiltAt,
                bankModelCount = bankModelCount,
            )
        }

        for (idx in diagnostics.indices) {
            val diag = diagnostics[idx]
            if (diag.accepted) {
                val singleRank = data.ranker.rank(listOf(scored[idx]))
                if (singleRank != null) {
                    val bestI = argMaxTotal(singleRank)
                    if (bestI != null) {
                        diag.roundTopModel = data.models[bestI].id
                        diag.roundTopName = data.models[bestI].displayName
                    }
                }
            }
        }

        val isComplete = used == TARGET_VALID_ROUNDS
        val ranking = data.ranker.rank(accepted)
            ?: throw IllegalStateException("指纹排序计算异常（产生非有限值）")

        val tauForVisual = data.calibration?.second ?: 1.5
        val visualShares = calibrate(ranking, tauForVisual)
        val calibratedProbs = if (isComplete) {
            data.calibration?.let { (_, tau) -> calibrate(ranking, tau) }
        } else {
            null
        }

        val order = ranking.indices.sortedWith { i, j -> totalCompare(ranking[j], ranking[i]) }

        val topIndices = order.take(TOP_K_RESULTS).toMutableList()
        val referenceModelIndex = referenceModel?.let { refM ->
            data.models.indices.firstOrNull { modelMatchesReference(data.models[it].id, refM) }
        }
        if (referenceModelIndex != null && !topIndices.contains(referenceModelIndex)) {
            topIndices.add(referenceModelIndex)
        }

        val results = topIndices.map { i ->
            val model = data.models[i]
            CandidateResult(
                model = model.id,
                displayName = model.displayName,
                family = model.family,
                familyName = model.familyName,
                score = ranking[i],
                probability = calibratedProbs?.get(i),
                relativeShare = visualShares[i],
            )
        }

        val firstIdx = order[0]
        val first = data.models[firstIdx]
        val topProb = calibratedProbs?.get(firstIdx)
        val secondShare = order.getOrNull(1)?.let { visualShares[it] } ?: 0.0
        val topShare = visualShares[firstIdx]
        val scoreGap = order.getOrNull(1)?.let { ranking[firstIdx] - ranking[it] } ?: 9.9

        val canSupplement = used < TARGET_VALID_ROUNDS && total < MAX_PROBE_ATTEMPTS
        val refInTop2 = referenceModel?.let { refM ->
            order.take(2).any { modelMatchesReference(data.models[it].id, refM) }
        } == true

        val (verdict, summary) = buildVerdictAndSummary(
            referenceModel = referenceModel,
            firstId = first.id,
            firstName = first.displayName,
            refInTop2 = refInTop2,
            total = total,
            used = used,
            invalid = invalid,
            isComplete = isComplete,
            canSupplement = canSupplement,
            topProb = topProb,
            topShare = topShare,
            secondShare = secondShare,
            scoreGap = scoreGap,
        )

        val (decision, probabilityStatus, calibration, evidence) = if (isComplete) {
            val cal = data.calibration
            if (cal != null) {
                listOf(
                    "scored",
                    "reference_calibrated",
                    cal.first,
                    EvidenceInfo(
                        label = "闭集校准排名",
                        reason = "置信度为参考库内的闭集相对概率，不包含参考库之外的新模型或微调模型。",
                        method = "reference-calibrated-ranking",
                    ),
                )
            } else {
                listOf(
                    "scored",
                    "unavailable",
                    null,
                    EvidenceInfo(
                        label = "未校准排名",
                        reason = "当前权重缺少匹配的校准参数，仅按排序分展示候选顺序。",
                        method = "uncalibrated-ranking",
                    ),
                )
            }
        } else {
            val reason = if (invalid > 0) {
                "已发送 $total 轮探针，其中 $invalid 轮请求失败或有效数字不足，当前仅 $used/$TARGET_VALID_ROUNDS 轮有效；需凑齐 $TARGET_VALID_ROUNDS 轮有效探针后才可计算闭集校准置信度。"
            } else {
                "已使用 $used/$TARGET_VALID_ROUNDS 轮有效探针生成候选排序；补齐 $TARGET_VALID_ROUNDS 轮有效探针后可计算闭集校准置信度。"
            }
            listOf(
                "partial",
                "unavailable",
                null,
                EvidenceInfo(
                    label = "部分样本排名",
                    reason = reason,
                    method = "partial-sample-ranking",
                ),
            )
        }

        return FingerprintAnalysis(
            decision = decision as String,
            verdict = verdict,
            prediction = first.id,
            predictionName = first.displayName,
            familyPrediction = first.family,
            familyPredictionName = first.familyName,
            referenceModel = refOpt,
            rankingScore = ranking[firstIdx],
            probability = topProb,
            probabilityStatus = probabilityStatus as String,
            calibration = calibration as CalibrationInfo?,
            canSupplement = canSupplement,
            usedOutputs = used,
            totalOutputs = total,
            diagnostics = diagnostics,
            sequence = sequence,
            results = results,
            evidence = evidence as EvidenceInfo,
            summary = summary,
            bankBuiltAt = bankBuiltAt,
            bankModelCount = bankModelCount,
        )
    }

    private fun partialSupplementTail(canSupplement: Boolean): String =
        if (canSupplement) {
            "，可点击「补测 1 轮」补齐 $TARGET_VALID_ROUNDS 轮有效样本"
        } else {
            "，已达补测次数上限，仅作排序参考"
        }

    private fun buildVerdictAndSummary(
        referenceModel: String?,
        firstId: String,
        firstName: String,
        refInTop2: Boolean,
        total: Int,
        used: Int,
        invalid: Int,
        isComplete: Boolean,
        canSupplement: Boolean,
        topProb: Double?,
        topShare: Double,
        secondShare: Double,
        scoreGap: Double,
    ): Pair<String, String> {
        val tail = partialSupplementTail(canSupplement)
        val refM = referenceModel ?: run {
            val summary = if (isComplete) {
                if (topProb != null) {
                    if (invalid == 0) {
                        "盲测最接近 $firstName（闭集置信度 ${formatPct(topProb)}）。"
                    } else {
                        "盲测最接近 $firstName（已凑齐 $used 轮有效样本 / 共测 $total 轮，闭集置信度 ${formatPct(topProb)}）。"
                    }
                } else if (invalid == 0) {
                    "已完成 $used 轮盲测，最接近 $firstName（当前指纹库缺少校准参数，仅展示排序）。"
                } else {
                    "盲测最接近 $firstName（已凑齐 $used 轮有效样本 / 共测 $total 轮；当前指纹库缺少校准参数，仅展示排序）。"
                }
            } else if (invalid == 0) {
                "当前已测 $used/$TARGET_VALID_ROUNDS 轮，盲测暂排首位为 $firstName（补齐 $TARGET_VALID_ROUNDS 轮可解锁闭集校准置信度）。"
            } else {
                "已测 $total 轮（其中 $invalid 轮无效，仅 $used 轮有效），盲测暂排首位为 $firstName$tail。"
            }
            return "blind" to summary
        }

        if (modelMatchesReference(firstId, refM)) {
            val summary = if (isComplete) {
                if (topProb != null) {
                    if (invalid == 0) {
                        "与对照 $refM 行为指纹一致（闭集置信度 ${formatPct(topProb)}）。"
                    } else {
                        "与对照 $refM 行为指纹一致（已凑齐 $used 轮有效样本 / 共测 $total 轮，闭集置信度 ${formatPct(topProb)}）。"
                    }
                } else if (invalid == 0) {
                    "已完成 $used 轮有效探测，排序首位与对照 $refM 一致（当前指纹库缺少校准参数，仅展示排序）。"
                } else {
                    "排序首位与对照 $refM 一致（已凑齐 $used 轮有效样本 / 共测 $total 轮；当前指纹库缺少校准参数，仅展示排序）。"
                }
            } else if (invalid == 0) {
                "当前已测 $used/$TARGET_VALID_ROUNDS 轮，排序首位与对照 $refM 一致（补齐 $TARGET_VALID_ROUNDS 轮可计算校准置信度）。"
            } else {
                "已测 $total 轮（其中 $invalid 轮无效，仅 $used 轮有效），排序首位与对照 $refM 一致$tail。"
            }
            return "match" to summary
        }

        val isDrift = (refInTop2 && (!isComplete || scoreGap < 0.8)) ||
            (topProb != null && topProb < 0.6 && topShare - secondShare < 0.25)
        if (isDrift) {
            val summary = if (isComplete) {
                if (invalid == 0) {
                    "最接近 $firstName，但与对照 $refM 分差较近，可能受思考档位或邻近版本影响。"
                } else {
                    "最接近 $firstName（已凑齐 $used 轮有效样本 / 共测 $total 轮），但与对照 $refM 分差较近，可能受思考档位或邻近版本影响。"
                }
            } else if (invalid == 0) {
                "最接近 $firstName，但与对照 $refM 分差较近，建议补测 1 轮进一步收敛。"
            } else {
                "已测 $total 轮（其中 $invalid 轮无效，仅 $used 轮有效），当前最接近 $firstName，与对照 $refM 分差较近$tail。"
            }
            return "drift" to summary
        }

        val summary = if (isComplete) {
            if (topProb != null) {
                if (invalid == 0) {
                    "最接近 $firstName（闭集置信度 ${formatPct(topProb)}），与对照 $refM 存在明显差异。"
                } else {
                    "最接近 $firstName（已凑齐 $used 轮有效样本 / 共测 $total 轮，闭集置信度 ${formatPct(topProb)}），与对照 $refM 存在明显差异。"
                }
            } else if (invalid == 0) {
                "已完成 $used 轮有效探测，最接近 $firstName，与对照 $refM 存在明显差异（当前指纹库缺少校准参数，仅展示排序）。"
            } else {
                "最接近 $firstName（已凑齐 $used 轮有效样本 / 共测 $total 轮；当前指纹库缺少校准参数），与对照 $refM 存在明显差异。"
            }
        } else if (invalid == 0) {
            "当前已测 $used/$TARGET_VALID_ROUNDS 轮，最接近 $firstName，与对照 $refM 不一致（可补测至 $TARGET_VALID_ROUNDS 轮确认）。"
        } else {
            "已测 $total 轮（其中 $invalid 轮无效，仅 $used 轮有效），当前最接近 $firstName，与对照 $refM 不一致$tail。"
        }
        return "mismatch" to summary
    }

    // Rust `{:.1}` rounding; Java HALF_UP may differ from Rust banker's rounding at
    // exact .x5 binary ties (documented deviation).
    private fun formatPct(value: Double): String =
        String.format(Locale.ROOT, "%.1f", value * 100.0)
}
