package com.agent2api.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test

/**
 * 独立复核：`CheckinBatchControl.kt` 相对上游 v3.7.6 `core/billing/checkin/batch.rs`、
 * `billing/checkin/summary.rs::failure_of`、`account_store/checkin_state.rs::checked_in_today`
 * 的边界行为。只覆盖现有 `CheckinBatchControlTest.kt` 没覆盖、且确实能区分实现正确性的点：
 *
 * 1. Rust `str::trim()` 的空白集合（`textOrNull` 用 Kotlin `String.trim()`，两者对
 *    U+001C–U+001F / U+0085 的判定相反）——见 [failureOfUsesRustWhitespaceNotKotlinStringTrim]；
 * 2. `deferred` 只认严格 JSON 布尔；
 * 3. `withStopFields` 对同名键的覆盖顺序；
 * 4. `step` 抛异常时不产生半截汇总、进度只计已完成账号；
 * 5. 负预算按立即到期处理（Kotlin 适配）；
 * 6. 三键优先级是字典序且同键稳定；
 * 7. Rust/Kotlin 都视为空白的 Unicode 错误文本不应算失败（用于界定 1 的偏差范围）。
 *
 * 上游锚点：
 * - `batch.rs:146-148` `is_deferred`：`row.get("deferred").and_then(Value::as_bool) == Some(true)`
 * - `batch.rs:163-171` `stop_fields`
 * - `batch.rs:177-210` `step_through`（异常向上传播，无半截汇总）
 * - `batch.rs:213-222` `with_stop_fields`（字段覆盖同名键）
 * - `batch.rs:240-256` `prioritize_targets` 的三键 `sort_by_key`
 * - `checkin/batch.rs:99-105` `within` / `batch.rs:126-134` `stop_reason`
 * - `checkin/summary.rs:5-10` `text()` 使用 `str::trim()`；`summary.rs:12-28` `failure_of`
 */
class CheckinBatchControlReviewTest {

    private fun json(raw: String): JsonObject =
        Json.parseToJsonElement(raw.trimIndent()) as JsonObject

    private fun stringOrNull(element: JsonElement?): String? =
        (element as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun ids(rows: List<JsonObject>): List<String?> = rows.map { stringOrNull(it["id"]) }

    private fun targets(count: Int): List<JsonObject> =
        (0 until count).map { index -> buildJsonObject { put("id", "a$index") } }

    private fun successRow(account: JsonObject): JsonObject = buildJsonObject {
        put("id", account.getValue("id"))
        put(
            "claim",
            buildJsonObject { put("success", true) },
        )
    }

    /**
     * **已确认偏差（暂以 @Ignore 钉住预期，待 owner 修复 `textOrNull` 后去掉 @Ignore）。**
     *
     * 上游 `summary.rs::text` 是 `str::trim()`，按 Unicode `White_Space` 去除首尾空白。
     * Kotlin `String.trim()` 的集合与它有两个方向相反：
     * - U+001C..U+001F（FILE/GROUP/RECORD/UNIT SEPARATOR）Kotlin 当空白、Rust 不当空白；
     * - U+0085（NEL）Rust 当空白、Kotlin 不当空白。
     *
     * 因此当前 `failureOf` 会对含这些字符的 `error`/`name`/`claim.error` 给出不同结果：
     * - `error="\u001C"`：上游失败文案是 `a（\u001C）`，Kotlin 得到 `a（签到未完成）`；
     * - `error="\u0085"` 且 claim 已完成：上游视为无错误并返回 null，Kotlin 判失败；
     * - `claim.error="\u001C"` 且 `success=true`：上游仍算失败，Kotlin 算今天已完成（返回 null）。
     *
     * 独立探针（2026-12-27 19:03）已实测旧实现的输出，证据在
     * `reports/subagent-pure-module-review.md`。2026-12-29 已将 `textOrNull`
     * 改为显式复现 Rust `str::trim()` 的 Unicode White_Space 集合，故解除忽略。
     */
    @Test
    fun failureOfUsesRustWhitespaceNotKotlinStringTrim() {
        // Rust 不把 U+001C..U+001F 当空白 -> 错误文本保留。
        assertEquals("a（\u001C）", failureOf(json("""{"id":"a","error":"\u001C"}""")))
        assertEquals("a（\u001Cboom）", failureOf(json("""{"id":"a","error":"\u001Cboom"}""")))
        // 账号名同理：U+001C 不是空白，不该回退到 id。
        assertEquals("\u001C（boom）", failureOf(json("""{"id":"a","name":"\u001C","error":"boom"}""")))
        // Rust 把 U+0085 当空白 -> error 视为空，claim 已完成 -> 不算失败。
        assertNull(
            failureOf(json("""{"id":"a","error":"\u0085","claim":{"success":true}}""")),
        )
        // claim.error 非空即失败（U+001C 保留），不能因为 success=true 就当成已完成。
        assertEquals(
            "a（\u001C）",
            failureOf(json("""{"id":"a","claim":{"error":"\u001C","success":true}}""")),
        )
    }

    /**
     * 偏差范围的对照：Rust 与 Kotlin 都当空白的字符（NBSP、全角空格、制表符）走同一分支，
     * 说明上面不是“所有 Unicode 空白都错”，而是两套空白集合的具体差集。
     */
    @Test
    fun failureOfTreatsSharedUnicodeWhiteSpaceOnlyErrorAsBlank() {
        assertNull(
            failureOf(json("""{"id":"a","error":"\u00A0\u3000\t","claim":{"success":true}}""")),
        )
    }

    /**
     * 上游 `is_deferred` 只认严格 JSON 布尔 `true`；字符串 `"true"`、数字 1、布尔 false
     * 都不算暂缓，必须留在 `executed()` 里。现有测试只覆盖布尔 true/false。
     */
    @Test
    fun deferredFlagIsStrictJsonBooleanInExecuted() = runBlocking {
        val run = stepThrough(targets(4), BatchControl.default()) { account ->
            val id = stringOrNull(account["id"])
            buildJsonObject {
                put("id", id)
                when (id) {
                    "a0" -> put("deferred", true)
                    "a1" -> put("deferred", "true")
                    "a2" -> put("deferred", 1)
                    else -> put("deferred", false)
                }
            }
        }

        assertEquals(listOf("a0", "a1", "a2", "a3"), ids(run.done))
        // 只有严格 true 被排除；字符串 / 数字 / false 都算真的打出去了。
        assertEquals(listOf("a1", "a2", "a3"), ids(run.executed()))
        assertNull(run.stopped)
    }

    /**
     * 上游 `with_stop_fields` 用字段对象覆盖应答里的同名键（`object.insert`），
     * 不是“只在缺失时补”。现有测试只验证新增键与保留原键，没验证覆盖。
     */
    @Test
    fun withStopFieldsOverlaysExistingKeysAndLeavesCompletedRunAlone() {
        val stopped = BatchRun(
            remaining = listOf(json("""{"id":"x"}""")),
            stopped = StopReason.DEADLINE,
        )
        assertEquals(
            json("""{"stopped":"deadline","remaining":1,"total":1}"""),
            withStopFields(
                json("""{"stopped":"old","remaining":9,"total":1}"""),
                stopped.stopFields(),
            ),
        )

        // 没停：stopFields 是空对象，原应答一个键都不多。
        assertEquals(
            json("""{"total":3}"""),
            withStopFields(json("""{"total":3}"""), BatchRun().stopFields()),
        )
    }

    /**
     * 上游 `step_through` 不捕获 `step` 的 panic/异常，异常原样抛出且没有半截 `BatchRun`；
     * 进度只对正常返回的行 `advance`。现有测试没有覆盖异常路径。
     */
    @Test
    fun stepFailurePropagatesAndProgressCountsOnlyFinishedRows() = runBlocking {
        val progress = Progress()
        val boom = IllegalStateException("boom")
        var thrown: Throwable? = null
        try {
            stepThrough(
                targets(3),
                BatchControl.default().reporting(progress),
            ) { account ->
                if (stringOrNull(account["id"]) == "a1") throw boom else successRow(account)
            }
        } catch (error: IllegalStateException) {
            thrown = error
        }

        assertSame(boom, thrown)
        // begin(3) 已执行；a0 正常返回并 advance；a1 抛异常，没有 advance，也没有 BatchRun。
        assertEquals(ProgressSnapshot(3, 1, 0), progress.snapshot())
    }

    /**
     * Kotlin 适配：上游 `Duration` 不能为负，`within` 只接受非负预算；Kotlin 显式把
     * 零/负预算折成立即到期。负预算未在现有测试里覆盖，这里锁住“一个账号都不开”。
     */
    @Test
    fun negativeBudgetIsTreatedAsImmediatelyExpired() = runBlocking {
        var invoked = false
        val run = stepThrough(targets(2), BatchControl.within(-5)) { account ->
            invoked = true
            successRow(account)
        }

        assertEquals(StopReason.DEADLINE, run.stopped)
        assertTrue(run.rows.isEmpty())
        assertEquals(2, run.remaining.size)
        assertFalse(invoked)
        assertEquals(
            json("""{"stopped":"deadline","remaining":2}"""),
            run.stopFields(),
        )
    }

    /**
     * **低危适配差异（待 owner 复核，暂时 @Ignore 钉住预期）。**
     *
     * 上游 `account_store/checkin_state.rs:89-96` 的 `checked_in_today` 经
     * `beijing::date_key_of_ms`（`beijing.rs:40-42,56-58`）调用
     * `DateTime::from_timestamp_millis(ms)`；毫秒时间戳超出 chrono 可表示范围时返回
     * `None`，于是“不算今天已签”。当前 Kotlin 的 `beijingDateKey`（L382-383）用
     * `Instant.ofEpochMilli(ms)`，整个 Long 范围都能格式化。
     *
     * 实测（2026-12-27 20:07 探针 RangeProbe）：`checkinAt=Long.MAX_VALUE`、
     * `nowMillis=Long.MAX_VALUE-1000`（同一北京时间日）时 Kotlin 返回 `true`，按上游
     * `date_key_of_ms` 语义应为 `false`。上游 `checked_in_today` 没有 now 参数，真实调用
     * 的 now 来自系统时钟（必在 chrono 范围内），因此**生产路径不会触发**；只有在测试
     * 或调用方注入越界的 `nowMillis` 时才会与上游口径不同。修复方向：`beijingDateKey`
     * 对超出 chrono 范围的毫秒返回 null，并让 `checkedInToday` 判 false。
     */
    @Ignore(
        "Low-risk adapter difference: beijingDateKey uses Instant.ofEpochMilli (whole Long range); " +
            "Rust date_key_of_ms uses chrono DateTime::from_timestamp_millis which is None out of range. " +
            "Only reachable when an out-of-range nowMillis is injected.",
    )
    @Test
    fun checkedInTodayTreatsOutOfChronoRangeTimestampsAsNotToday() {
        val at = Long.MAX_VALUE
        val sameDayNow = Long.MAX_VALUE - 1_000L
        assertEquals(false, checkedInToday(json("""{"checkinAt":$at}"""), sameDayNow))
    }

    /**
     * 上游 `prioritize_targets` 是 `(done_today, interactive, prior_captcha)` 元组的
     * `sort_by_key`：前面的键永远压过后面的键，键完全相同时保持原顺序。现有测试覆盖了
     * 主 fixture，但没有单独验证“第一键压过第二/第三键”和同键稳定性。
     */
    @Test
    fun priorityTupleIsLexicographicAndStableForEqualKeys() {
        val accounts = listOf(
            // 已签今天：即使 provider 自动化、没有 captcha，也沉底。
            json("""{"id":"done-today","provider":"workbuddy","checkedInToday":true}"""),
            // 未签 + 交互式 + 有 captcha。
            json("""{"id":"interactive-captcha","provider":"raccoon"}"""),
            // 未签 + 自动化 + 有 captcha。
            json("""{"id":"automated-captcha","provider":"workbuddy"}"""),
            // 未签 + 自动化 + 无 captcha，两个同键账号保持输入顺序。
            json("""{"id":"automated-clean-1","provider":"workbuddy"}"""),
            json("""{"id":"automated-clean-2","provider":"workbuddy"}"""),
        )

        val sorted = prioritizeTargets(
            accounts,
            interactiveProviders = listOf("RACCOON"),
            deferCaptcha = { account ->
                stringOrNull(account["id"])?.let {
                    it.startsWith("interactive") || it.startsWith("automated-captcha")
                } == true
            },
        )

        assertEquals(
            listOf(
                "automated-clean-1",
                "automated-clean-2",
                "automated-captcha",
                "interactive-captcha",
                "done-today",
            ),
            ids(sorted),
        )
        // 输入列表不被修改（稳定排序返回新列表，与上游原地排序的行为等价）。
        assertEquals(
            listOf(
                "done-today",
                "interactive-captcha",
                "automated-captcha",
                "automated-clean-1",
                "automated-clean-2",
            ),
            ids(accounts),
        )
    }
}
