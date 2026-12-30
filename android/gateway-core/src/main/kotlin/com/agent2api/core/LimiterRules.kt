package com.agent2api.core

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Pure-Kotlin port of upstream Agent2API v3.7.6 core/limiter
// (types.rs, sources.rs, groups.rs, counter.rs, evaluate.rs + pure
// surface of limiter.rs). No DB, network, threads, or system clock:
// every time-dependent helper takes `now` and an explicit `localZone`.
//
// Wiring dependencies already present in gateway-core:
// - LimiterSchedule.kt: TimeSchedule/TimeRange/TimeScheduleMode/
//   ScheduleValidation/LimiterSchedule.evaluate/validateSchedule.
// - QuotaSnapshotCache.kt: QuotaSnapshotExtraction.parseSources/
//   extractRemaining/extractUnit (reused by Sources.parse).
// - Json.kt only through kotlinx.serialization.json types.
object LimiterRules {

    const val DEFAULT_PROVIDER_ID: String = "workbuddy"
    const val CODEARTS_PROVIDER_ID: String = "codearts"
    const val MAX_GROUPS: Int = 64
    const val MAX_CONDITIONS: Int = 32
    const val MAX_MODELS: Int = 128
    const val MAX_SOURCE_ID_BYTES: Int = 512
    const val MAX_MODEL_BYTES: Int = 256
    const val LEGACY_MIN_TOKEN_PERIOD_SECONDS: Long = 1800L
    const val LEGACY_MAX_TOKEN_PERIOD_SECONDS: Long = 86400L

    enum class Join { AND, OR }
    enum class Action { SKIP, DEPRIORITIZE, DISABLE }
    enum class Target { MODELS, ACCOUNT }
    enum class Metric { REMAINING, REMAINING_PERCENT, USED, USED_PERCENT, TOKENS, REQUESTS, TIME_WINDOW }
    enum class Comparison { LT, LTE, GTE }
    enum class Reset { FIXED, ROLLING, DAILY, WEEKLY, MONTHLY, TOTAL }

    data class Window(
        val reset: Reset = Reset.FIXED,
        val seconds: Long = 0L,
        val startsAt: Long = 0L,
        val endsAt: Long = 0L,
        val utcOffsetMinutes: Int? = null,
    )

    data class Condition(
        val join: Join = Join.OR,
        val sourceId: String = "",
        val source: QuotaSource? = null,
        val models: List<String> = emptyList(),
        val metric: Metric,
        val comparison: Comparison = Comparison.GTE,
        val threshold: Double = 0.0,
        val window: Window? = null,
        val schedule: TimeSchedule? = null,
    )

    data class Group(
        val enabled: Boolean = true,
        val action: Action = Action.SKIP,
        val target: Target = Target.MODELS,
        val conditions: List<Condition> = emptyList(),
    )

    data class QuotaSource(
        val id: String,
        val label: String,
        val provider: String = "",
        val channel: String = "",
        val planId: String = "",
        val planName: String = "",
        val models: List<String> = emptyList(),
        val unit: String = "",
        val remaining: Double? = null,
        val total: Double? = null,
        val used: Double? = null,
        val remainingPercent: Double? = null,
        val startsAt: Long = 0L,
        val endsAt: Long = 0L,
        val resetsAt: Long = 0L,
        val expiresAt: Long = 0L,
        val expiresAmount: Double? = null,
        val window: Window? = null,
        val unlimited: Boolean = false,
        val localEstimate: Boolean = false,
        val localOnly: Boolean = false,
    ) {
        // Upstream QuotaSource::identity: keep geometry/metadata, drop
        // volatile balance readings and reset timestamps.
        fun identity(): QuotaSource = copy(
            remaining = null,
            total = null,
            used = null,
            remainingPercent = null,
            resetsAt = 0L,
            expiresAt = 0L,
            expiresAmount = null,
        )

        fun liveAt(now: Long): Boolean {
            if (startsAt > 0L && now < startsAt) return false
            if (endsAt > 0L && now >= endsAt) return false
            if (resetsAt > 0L && now >= resetsAt) return false
            return true
        }
    }

    data class Reading(
        val known: Boolean = false,
        val value: Double? = null,
        val hit: Boolean = false,
        val local: Boolean = false,
        val models: List<String> = emptyList(),
        val modelValues: Map<String, Double> = emptyMap(),
        val windowStart: Long = 0L,
        val resetsAt: Long = 0L,
        val reason: String = "",
    )

    data class GroupState(
        val hit: Boolean,
        val account: Boolean,
        val models: List<String>,
        val conditions: List<Reading>,
    )

    data class SourceFacts(
        val sources: List<QuotaSource> = emptyList(),
        val remaining: Double? = null,
        val unlimited: Boolean = false,
        val unit: String = "",
        val queryConfig: String = "",
    )

    enum class LegacyKind { BALANCE, TOKEN }
    enum class LegacyReset { FIXED, DAILY }
    enum class LegacyAction { SKIP, DISABLE }

    data class LegacyRule(
        val kind: LegacyKind,
        val action: LegacyAction = LegacyAction.SKIP,
        val threshold: Double,
        val period: Long = 0L,
        val reset: LegacyReset = LegacyReset.FIXED,
        val enabled: Boolean = true,
    )

    data class ModelCount(
        val tokens: Long = 0L,
        val requests: Long = 0L,
    )

    data class Event(
        val ts: Long,
        val model: String,
        val tokens: Long,
        val requests: Long,
    )

    // Pure in-memory counter bucket. `events` only holds events for
    // rolling windows; `snapshot()` mirrors upstream Clone (no events).
    class Count(
        var tokens: Long = 0L,
        var requests: Long = 0L,
        var start: Long = 0L,
        var end: Long = 0L,
        var watermark: Long = 0L,
        var window: Window = Window(),
        var models: List<String> = emptyList(),
        var channel: String = "",
        val byModel: MutableMap<String, ModelCount> = sortedMapOf(),
        val events: ArrayDeque<Event> = ArrayDeque(),
    ) {
        fun add(event: Event) {
            tokens = satAdd(tokens, event.tokens)
            requests = satAdd(requests, event.requests)
            val key = asciiLowercase(event.model)
            val current = byModel[key] ?: ModelCount()
            byModel[key] = ModelCount(
                tokens = satAdd(current.tokens, event.tokens),
                requests = satAdd(current.requests, event.requests),
            )
            if (window.reset == Reset.ROLLING) {
                val last = events.lastOrNull()
                if (last == null || last.ts <= event.ts) {
                    events.addLast(event)
                } else {
                    var index = 0
                    while (index < events.size && events[index].ts <= event.ts) index++
                    events.add(index, event)
                }
            }
        }

        fun advance(now: Long, localZone: ZoneId = ZoneOffset.UTC) {
            val bounds = Counter.windowBounds(window, now, localZone)
            val boundStart = bounds.first
            val boundEnd = bounds.second
            if (window.reset == Reset.ROLLING) {
                while (true) {
                    val front = events.firstOrNull() ?: break
                    if (front.ts >= boundStart) break
                    events.removeFirst()
                    tokens = maxOf(satSub(tokens, front.tokens), 0L)
                    requests = maxOf(satSub(requests, front.requests), 0L)
                    val key = asciiLowercase(front.model)
                    val existing = byModel[key]
                    if (existing != null) {
                        byModel[key] = ModelCount(
                            tokens = maxOf(satSub(existing.tokens, front.tokens), 0L),
                            requests = maxOf(satSub(existing.requests, front.requests), 0L),
                        )
                    }
                }
            } else if (start != boundStart) {
                tokens = 0L
                requests = 0L
                byModel.clear()
            }
            start = boundStart
            end = boundEnd
        }

        fun snapshot(): Count = Count(
            tokens = tokens,
            requests = requests,
            start = start,
            end = end,
            watermark = watermark,
            window = window,
            models = models.toList(),
            channel = channel,
            byModel = sortedMapOf<String, ModelCount>().apply { putAll(byModel) },
        )
    }

    // ------------------------------------------------------------------
    // Groups (groups.rs + normalization + legacy bridge)
    // ------------------------------------------------------------------
    object Groups {

        private const val PARSE_ERROR = "限制器必须是完整的条件组数组"

        fun normalizeGroups(value: JsonElement?): Result<List<Group>> {
            val array = value as? JsonArray
                ?: return Result.failure(IllegalArgumentException(PARSE_ERROR))
            val parsed = ArrayList<Group>(array.size)
            for (element in array) {
                val group = parseGroup(element)
                    ?: return Result.failure(IllegalArgumentException(PARSE_ERROR))
                parsed.add(group)
            }
            if (parsed.size > MAX_GROUPS) {
                return Result.failure(IllegalArgumentException("最多添加 $MAX_GROUPS 个限制条件组"))
            }
            val groups = ArrayList<Group>(parsed.size)
            for (original in parsed) {
                if (original.conditions.isEmpty() || original.conditions.size > MAX_CONDITIONS) {
                    return Result.failure(IllegalArgumentException("每个条件组必须有 1~$MAX_CONDITIONS 条条件"))
                }
                val conditions = ArrayList<Condition>(original.conditions.size)
                for ((index, condition) in original.conditions.withIndex()) {
                    if (condition.metric == Metric.TIME_WINDOW) {
                        val schedule = condition.schedule
                            ?: return Result.failure(IllegalArgumentException("周期时段条件必须配置时间窗口"))
                        val validated = when (val validation = LimiterSchedule.validateSchedule(schedule)) {
                            is ScheduleValidation.Valid -> validation.schedule
                            is ScheduleValidation.Invalid ->
                                return Result.failure(IllegalArgumentException(validation.error))
                        }
                        conditions.add(
                            Condition(
                                join = if (index == 0) Join.OR else condition.join,
                                sourceId = "schedule",
                                source = null,
                                models = emptyList(),
                                metric = condition.metric,
                                comparison = Comparison.GTE,
                                threshold = 0.0,
                                window = null,
                                schedule = validated,
                            )
                        )
                        continue
                    }
                    val threshold = condition.threshold
                    if (!threshold.isFinite() || threshold < 0.0) {
                        return Result.failure(IllegalArgumentException("限制阈值必须是非负有限数字"))
                    }
                    if (condition.metric == Metric.TOKENS || condition.metric == Metric.REQUESTS) {
                        if (threshold <= 0.0 || threshold % 1.0 != 0.0 || threshold > 9_007_199_254_740_991.0) {
                            return Result.failure(IllegalArgumentException("本地消耗上限必须是大于 0 的安全整数"))
                        }
                    }
                    if ((condition.metric == Metric.REMAINING_PERCENT || condition.metric == Metric.USED_PERCENT) && threshold > 100.0) {
                        return Result.failure(IllegalArgumentException("百分比阈值必须在 0~100 之间"))
                    }
                    val sourceId = condition.sourceId.trim()
                    if (utf8Length(sourceId) > MAX_SOURCE_ID_BYTES || condition.models.size > MAX_MODELS) {
                        return Result.failure(IllegalArgumentException("额度来源或模型范围过大"))
                    }
                    val models = normalizeModelList(condition.models)
                        ?: return Result.failure(IllegalArgumentException("模型标识过长"))
                    val join = if (index == 0) Join.OR else condition.join
                    var source = condition.source
                    if (source != null) {
                        val invalid = source.id != sourceId ||
                            utf8Length(source.label) > 512 ||
                            utf8Length(source.channel) > 128 ||
                            utf8Length(source.provider) > 128 ||
                            utf8Length(source.planId) > 512 ||
                            utf8Length(source.planName) > 512 ||
                            source.models.size > MAX_MODELS ||
                            source.models.any { utf8Length(it) > MAX_MODEL_BYTES } ||
                            source.startsAt < 0L ||
                            source.endsAt < 0L
                        if (invalid) {
                            return Result.failure(IllegalArgumentException("额度来源与所选来源不一致"))
                        }
                        source.window?.let { sourceWindow ->
                            validateWindow(sourceWindow)?.let { error ->
                                return Result.failure(IllegalArgumentException(error))
                            }
                        }
                        if (source.models.isNotEmpty() && models.any { wanted -> source.models.none { asciiEqualsIgnoreCase(wanted, it) } }) {
                            return Result.failure(IllegalArgumentException("所选模型不属于该额度来源"))
                        }
                        source = source.identity()
                    }
                    var window = condition.window
                    if (condition.metric == Metric.TOKENS || condition.metric == Metric.REQUESTS) {
                        val chosen = window ?: source?.window
                            ?: return Result.failure(IllegalArgumentException("本地消耗条件必须选择统计周期"))
                        validateWindow(chosen)?.let { error ->
                            return Result.failure(IllegalArgumentException(error))
                        }
                        window = chosen
                    }
                    window?.let { chosen ->
                        validateWindow(chosen)?.let { error ->
                            return Result.failure(IllegalArgumentException(error))
                        }
                    }
                    conditions.add(
                        Condition(
                            join = join,
                            sourceId = sourceId,
                            source = source,
                            models = models,
                            metric = condition.metric,
                            comparison = condition.comparison,
                            threshold = threshold,
                            window = window,
                            schedule = null,
                        )
                    )
                }
                groups.add(
                    Group(
                        enabled = original.enabled,
                        action = original.action,
                        target = original.target,
                        conditions = conditions,
                    )
                )
            }
            return Result.success(groups)
        }

        fun effectiveGroupsIn(
            fields: JsonObject,
            legacyEffectiveRules: (JsonObject) -> List<LegacyRule> = { emptyList() },
        ): List<Group> {
            if (fields.containsKey("limiterGroups")) {
                return normalizeGroups(fields["limiterGroups"]).getOrElse { emptyList() }
            }
            return groupsFromRules(legacyEffectiveRules(fields))
        }

        fun effectiveGroups(
            account: JsonObject,
            legacyEffectiveRules: (JsonObject) -> List<LegacyRule> = { emptyList() },
        ): List<Group> = effectiveGroupsIn(account, legacyEffectiveRules)

        fun groupsFromRules(rules: List<LegacyRule>): List<Group> = rules.map { rule ->
            val token = rule.kind == LegacyKind.TOKEN
            Group(
                enabled = rule.enabled,
                action = if (rule.action == LegacyAction.DISABLE) Action.DISABLE else Action.SKIP,
                target = Target.ACCOUNT,
                conditions = listOf(
                    Condition(
                        join = Join.OR,
                        sourceId = "",
                        source = null,
                        models = emptyList(),
                        metric = if (token) Metric.TOKENS else Metric.REMAINING,
                        comparison = if (token) Comparison.GTE else Comparison.LT,
                        threshold = rule.threshold,
                        window = if (token) {
                            Window(
                                reset = if (rule.reset == LegacyReset.DAILY) Reset.DAILY else Reset.FIXED,
                                seconds = rule.period,
                            )
                        } else {
                            null
                        },
                        schedule = null,
                    )
                ),
            )
        }

        fun legacyRules(groups: List<Group>): List<LegacyRule> {
            val rules = ArrayList<LegacyRule>()
            for (group in groups) {
                if (group.target != Target.ACCOUNT || group.action == Action.DEPRIORITIZE || group.conditions.size != 1) continue
                val condition = group.conditions[0]
                if (condition.sourceId.isNotEmpty() || condition.models.isNotEmpty() || condition.threshold <= 0.0) continue
                var kind: LegacyKind? = null
                var reset = LegacyReset.FIXED
                var period = 0L
                if (condition.metric == Metric.REMAINING && condition.comparison == Comparison.LT) {
                    kind = LegacyKind.BALANCE
                } else if (condition.metric == Metric.TOKENS && condition.comparison == Comparison.GTE) {
                    val window = condition.window ?: continue
                    when {
                        window.reset == Reset.DAILY && window.utcOffsetMinutes == null -> {
                            kind = LegacyKind.TOKEN
                            reset = LegacyReset.DAILY
                            period = 0L
                        }
                        window.reset == Reset.FIXED && window.seconds in LEGACY_MIN_TOKEN_PERIOD_SECONDS..LEGACY_MAX_TOKEN_PERIOD_SECONDS -> {
                            kind = LegacyKind.TOKEN
                            reset = LegacyReset.FIXED
                            period = window.seconds
                        }
                    }
                }
                val resolved = kind ?: continue
                rules.add(
                    LegacyRule(
                        kind = resolved,
                        action = if (group.action == Action.DISABLE) LegacyAction.DISABLE else LegacyAction.SKIP,
                        threshold = condition.threshold,
                        period = period,
                        reset = reset,
                        enabled = group.enabled,
                    )
                )
            }
            return rules
        }

        fun describeGroups(groups: List<Group>): String {
            if (groups.isEmpty()) return "限制器 → 无条件组（不限制）"
            val enabled = groups.count { it.enabled }
            val conditions = groups.sumOf { it.conditions.size }
            return "限制器 → ${groups.size} 个条件组（$enabled 个启用），$conditions 条条件"
        }

        fun groupsToJson(groups: List<Group>): JsonArray = JsonArray(groups.map { groupToJson(it) })

        private fun groupToJson(group: Group): JsonObject = JsonObject(
            linkedMapOf<String, JsonElement>(
                "enabled" to JsonPrimitive(group.enabled),
                "action" to JsonPrimitive(actionName(group.action)),
                "target" to JsonPrimitive(targetName(group.target)),
                "conditions" to JsonArray(group.conditions.map { conditionToJson(it) }),
            )
        )

        private fun conditionToJson(condition: Condition): JsonObject {
            val fields = LinkedHashMap<String, JsonElement>()
            fields["join"] = JsonPrimitive(joinName(condition.join))
            fields["sourceId"] = JsonPrimitive(condition.sourceId)
            fields["source"] = condition.source?.let { quotaSourceToJson(it) } ?: JsonNull
            fields["models"] = JsonArray(condition.models.map { JsonPrimitive(it) })
            fields["metric"] = JsonPrimitive(metricName(condition.metric))
            fields["comparison"] = JsonPrimitive(comparisonName(condition.comparison))
            fields["threshold"] = JsonPrimitive(condition.threshold)
            fields["window"] = condition.window?.let { windowToJson(it) } ?: JsonNull
            condition.schedule?.let { fields["schedule"] = scheduleToJson(it) }
            return JsonObject(fields)
        }

        private fun scheduleToJson(schedule: TimeSchedule): JsonObject {
            val fields = LinkedHashMap<String, JsonElement>()
            fields["mode"] = JsonPrimitive(timeModeName(schedule.mode))
            fields["days"] = JsonArray(schedule.days.map { JsonPrimitive(it) })
            fields["ranges"] = JsonArray(
                schedule.ranges.map { range ->
                    JsonObject(
                        linkedMapOf<String, JsonElement>(
                            "start" to JsonPrimitive(range.start),
                            "end" to JsonPrimitive(range.end),
                        )
                    )
                }
            )
            schedule.utcOffsetMinutes?.let { fields["utcOffsetMinutes"] = JsonPrimitive(it) }
            return JsonObject(fields)
        }

        private fun parseGroup(element: JsonElement): Group? {
            val fields = element as? JsonObject ?: return null
            val enabled = if (!fields.containsKey("enabled")) {
                true
            } else {
                strictBool(fields["enabled"]) ?: return null
            }
            val action = if (!fields.containsKey("action")) {
                Action.SKIP
            } else {
                parseAction(strictString(fields["action"]) ?: return null) ?: return null
            }
            val target = if (!fields.containsKey("target")) {
                Target.MODELS
            } else {
                parseTarget(strictString(fields["target"]) ?: return null) ?: return null
            }
            val conditionsArray = fields["conditions"] as? JsonArray ?: return null
            val conditions = ArrayList<Condition>(conditionsArray.size)
            for (element in conditionsArray) {
                conditions.add(parseCondition(element) ?: return null)
            }
            return Group(enabled = enabled, action = action, target = target, conditions = conditions)
        }

        private fun parseCondition(element: JsonElement): Condition? {
            val fields = element as? JsonObject ?: return null
            val join = if (!fields.containsKey("join")) {
                Join.OR
            } else {
                parseJoin(strictString(fields["join"]) ?: return null) ?: return null
            }
            val sourceId = if (!fields.containsKey("sourceId")) {
                ""
            } else {
                strictString(fields["sourceId"]) ?: return null
            }
            val sourceElement = fields["source"]
            val source = if (sourceElement == null || sourceElement == JsonNull) {
                null
            } else {
                parseQuotaSource(sourceElement) ?: return null
            }
            val models = if (!fields.containsKey("models")) {
                emptyList()
            } else {
                parseStringList(fields["models"]) ?: return null
            }
            val metric = parseMetric(strictString(fields["metric"]) ?: return null) ?: return null
            val comparison = if (!fields.containsKey("comparison")) {
                Comparison.GTE
            } else {
                parseComparison(strictString(fields["comparison"]) ?: return null) ?: return null
            }
            val threshold = if (!fields.containsKey("threshold")) {
                0.0
            } else {
                strictDouble(fields["threshold"]) ?: return null
            }
            val windowElement = fields["window"]
            val window = if (windowElement == null || windowElement == JsonNull) {
                null
            } else {
                parseWindow(windowElement) ?: return null
            }
            val scheduleElement = fields["schedule"]
            val schedule = if (scheduleElement == null || scheduleElement == JsonNull) {
                null
            } else {
                parseSchedule(scheduleElement) ?: return null
            }
            return Condition(
                join = join,
                sourceId = sourceId,
                source = source,
                models = models,
                metric = metric,
                comparison = comparison,
                threshold = threshold,
                window = window,
                schedule = schedule,
            )
        }

        private fun parseWindow(element: JsonElement): Window? {
            val fields = element as? JsonObject ?: return null
            val reset = if (!fields.containsKey("reset")) {
                Reset.FIXED
            } else {
                parseReset(strictString(fields["reset"]) ?: return null) ?: return null
            }
            val seconds = if (!fields.containsKey("seconds")) {
                0L
            } else {
                strictLong(fields["seconds"]) ?: return null
            }
            val startsAt = if (!fields.containsKey("startsAt")) {
                0L
            } else {
                strictLong(fields["startsAt"]) ?: return null
            }
            val endsAt = if (!fields.containsKey("endsAt")) {
                0L
            } else {
                strictLong(fields["endsAt"]) ?: return null
            }
            val offsetElement = fields["utcOffsetMinutes"]
            val offset = if (offsetElement == null || offsetElement == JsonNull) {
                null
            } else {
                strictInt(offsetElement) ?: return null
            }
            return Window(
                reset = reset,
                seconds = seconds,
                startsAt = startsAt,
                endsAt = endsAt,
                utcOffsetMinutes = offset,
            )
        }

        private fun parseSchedule(element: JsonElement): TimeSchedule? {
            val fields = element as? JsonObject ?: return null
            val mode = if (!fields.containsKey("mode")) {
                TimeScheduleMode.EXCLUDE
            } else {
                when (strictString(fields["mode"]) ?: return null) {
                    "exclude" -> TimeScheduleMode.EXCLUDE
                    "allow" -> TimeScheduleMode.ALLOW
                    else -> return null
                }
            }
            val days = if (!fields.containsKey("days")) {
                emptyList()
            } else {
                val array = fields["days"] as? JsonArray ?: return null
                val out = ArrayList<Int>(array.size)
                for (item in array) out.add(strictInt(item) ?: return null)
                out
            }
            val ranges = if (!fields.containsKey("ranges")) {
                emptyList()
            } else {
                val array = fields["ranges"] as? JsonArray ?: return null
                val out = ArrayList<TimeRange>(array.size)
                for (item in array) {
                    val rangeFields = item as? JsonObject ?: return null
                    val start = strictString(rangeFields["start"]) ?: return null
                    val end = strictString(rangeFields["end"]) ?: return null
                    out.add(TimeRange(start = start, end = end))
                }
                out
            }
            val offsetElement = fields["utcOffsetMinutes"]
            val offset = if (offsetElement == null || offsetElement == JsonNull) {
                null
            } else {
                strictInt(offsetElement) ?: return null
            }
            return TimeSchedule(
                mode = mode,
                days = days,
                ranges = ranges,
                utcOffsetMinutes = offset,
            )
        }

        private fun parseQuotaSource(element: JsonElement): QuotaSource? {
            val fields = element as? JsonObject ?: return null
            val id = strictString(fields["id"]) ?: return null
            val label = strictString(fields["label"]) ?: return null
            val provider = if (!fields.containsKey("provider")) "" else (strictString(fields["provider"]) ?: return null)
            val channel = if (!fields.containsKey("channel")) "" else (strictString(fields["channel"]) ?: return null)
            val planId = if (!fields.containsKey("planId")) "" else (strictString(fields["planId"]) ?: return null)
            val planName = if (!fields.containsKey("planName")) "" else (strictString(fields["planName"]) ?: return null)
            val models = if (!fields.containsKey("models")) emptyList() else (parseStringList(fields["models"]) ?: return null)
            val unit = if (!fields.containsKey("unit")) "" else (strictString(fields["unit"]) ?: return null)
            val remaining = optionalDouble(fields["remaining"]) ?: run {
                if (fields.containsKey("remaining") && fields["remaining"] != JsonNull) return null
                null
            }
            val total = optionalDouble(fields["total"]) ?: run {
                if (fields.containsKey("total") && fields["total"] != JsonNull) return null
                null
            }
            val used = optionalDouble(fields["used"]) ?: run {
                if (fields.containsKey("used") && fields["used"] != JsonNull) return null
                null
            }
            val remainingPercent = optionalDouble(fields["remainingPercent"]) ?: run {
                if (fields.containsKey("remainingPercent") && fields["remainingPercent"] != JsonNull) return null
                null
            }
            val startsAt = if (!fields.containsKey("startsAt")) 0L else (strictLong(fields["startsAt"]) ?: return null)
            val endsAt = if (!fields.containsKey("endsAt")) 0L else (strictLong(fields["endsAt"]) ?: return null)
            val resetsAt = if (!fields.containsKey("resetsAt")) 0L else (strictLong(fields["resetsAt"]) ?: return null)
            val expiresAt = if (!fields.containsKey("expiresAt")) 0L else (strictLong(fields["expiresAt"]) ?: return null)
            val expiresElement = fields["expiresAmount"]
            val expiresAmount = if (expiresElement == null || expiresElement == JsonNull) null else (strictDouble(expiresElement) ?: return null)
            val windowElement = fields["window"]
            val window = if (windowElement == null || windowElement == JsonNull) null else (parseWindow(windowElement) ?: return null)
            val unlimited = if (!fields.containsKey("unlimited")) false else (strictBool(fields["unlimited"]) ?: return null)
            val localEstimate = if (!fields.containsKey("localEstimate")) false else (strictBool(fields["localEstimate"]) ?: return null)
            val localOnly = if (!fields.containsKey("localOnly")) false else (strictBool(fields["localOnly"]) ?: return null)
            return QuotaSource(
                id = id,
                label = label,
                provider = provider,
                channel = channel,
                planId = planId,
                planName = planName,
                models = models,
                unit = unit,
                remaining = remaining,
                total = total,
                used = used,
                remainingPercent = remainingPercent,
                startsAt = startsAt,
                endsAt = endsAt,
                resetsAt = resetsAt,
                expiresAt = expiresAt,
                expiresAmount = expiresAmount,
                window = window,
                unlimited = unlimited,
                localEstimate = localEstimate,
                localOnly = localOnly,
            )
        }
    }

    // ------------------------------------------------------------------
    // Counter (counter.rs pure helpers; DB/global-store layer excluded)
    // ------------------------------------------------------------------
    object Counter {

        fun windowBounds(window: Window, now: Long, localZone: ZoneId = ZoneOffset.UTC): Pair<Long, Long> {
            return when (window.reset) {
                Reset.TOTAL -> window.startsAt to window.endsAt
                Reset.ROLLING -> satSub(now, satMul(window.seconds, 1000L)) to satAdd(now, 1L)
                Reset.FIXED -> {
                    val width = satMul(maxOf(window.seconds, 1L), 1000L)
                    val start = satSub(now, Math.floorMod(satSub(now, window.startsAt), width))
                    start to satAdd(start, width)
                }
                Reset.DAILY, Reset.WEEKLY, Reset.MONTHLY -> calendarBounds(window, now, localZone)
            }
        }

        private fun calendarBounds(window: Window, now: Long, localZone: ZoneId): Pair<Long, Long> {
            val offsetAtNow: Long = if (window.utcOffsetMinutes != null) {
                window.utcOffsetMinutes.toLong() * 60_000L
            } else {
                localZone.rules.getOffset(Instant.ofEpochMilli(now)).totalSeconds.toLong() * 1000L
            }
            val localMillis = try {
                Math.addExact(now, offsetAtNow)
            } catch (e: ArithmeticException) {
                return 0L to 0L
            }
            return try {
                val date = LocalDate.ofEpochDay(Math.floorDiv(localMillis, 86_400_000L))
                val startDate = when (window.reset) {
                    Reset.WEEKLY -> date.minusDays((date.dayOfWeek.value - 1).toLong())
                    Reset.MONTHLY -> date.withDayOfMonth(1)
                    else -> date
                }
                val endDate = when (window.reset) {
                    Reset.WEEKLY -> startDate.plusDays(7)
                    Reset.MONTHLY -> startDate.plusDays(32).withDayOfMonth(1)
                    else -> startDate.plusDays(1)
                }
                stamp(startDate, window.utcOffsetMinutes, offsetAtNow, localZone) to
                    stamp(endDate, window.utcOffsetMinutes, offsetAtNow, localZone)
            } catch (e: DateTimeException) {
                0L to 0L
            } catch (e: ArithmeticException) {
                0L to 0L
            }
        }

        private fun stamp(date: LocalDate, utcOffsetMinutes: Int?, offsetAtNow: Long, localZone: ZoneId): Long {
            val epochDayMillis = Math.multiplyExact(date.toEpochDay(), 86_400_000L)
            if (utcOffsetMinutes != null) return epochDayMillis - offsetAtNow
            val midnight = date.atStartOfDay()
            val zoned = ZonedDateTime.ofLocal(midnight, localZone, null)
            if (zoned.toLocalDateTime() != midnight) {
                // DST gap at midnight: chrono earliest() yields None and the
                // upstream closure falls back to naive UTC midnight - offset.
                return epochDayMillis - offsetAtNow
            }
            return zoned.toInstant().toEpochMilli()
        }

        fun key(condition: Condition): String {
            val fields = LinkedHashMap<String, JsonElement>()
            fields["sourceId"] = JsonPrimitive(condition.sourceId)
            fields["channel"] = JsonPrimitive(condition.source?.channel ?: "")
            fields["models"] = JsonArray(modelsFor(condition).map { JsonPrimitive(it) })
            fields["window"] = windowFor(condition)?.let { windowToJson(it) } ?: JsonNull
            return JsonObject(fields).toString()
        }

        fun modelsFor(condition: Condition): List<String> {
            if (condition.models.isNotEmpty()) return condition.models
            return condition.source?.models ?: emptyList()
        }

        fun windowFor(condition: Condition): Window? = condition.window ?: condition.source?.window

        fun channelOf(account: JsonObject): String {
            val element = account["quotaChannel"] ?: account["zcodePlan"]
            return strictString(element) ?: ""
        }

        fun nextChange(facts: Map<Pair<String, String>, Count>, now: Long): Long? {
            var best: Long? = null
            for (count in facts.values) {
                val candidate: Long? = if (count.window.reset == Reset.ROLLING) {
                    var min: Long? = null
                    for (event in count.events) {
                        val at = satAdd(satAdd(event.ts, satMul(count.window.seconds, 1000L)), 1L)
                        if (at > now && (min == null || at < min)) min = at
                    }
                    min
                } else if (count.end > now) {
                    count.end
                } else {
                    null
                }
                if (candidate != null && (best == null || candidate < best)) best = candidate
            }
            return best
        }

        fun countFromEvents(
            condition: Condition,
            events: List<Event>,
            now: Long,
            watermark: Long = 0L,
            localZone: ZoneId = ZoneOffset.UTC,
        ): Pair<String, Count>? {
            val window = windowFor(condition) ?: return null
            val bounds = windowBounds(window, now, localZone)
            val count = Count(
                start = bounds.first,
                end = bounds.second,
                watermark = watermark,
                window = window,
                models = modelsFor(condition).toList(),
                channel = condition.source?.channel ?: "",
            )
            for (event in events.sortedBy { it.ts }) {
                if (count.models.isEmpty() || count.models.any { asciiEqualsIgnoreCase(it, event.model) }) {
                    count.add(event)
                }
            }
            return key(condition) to count
        }

        fun eventId(accountId: String, requestId: String, model: String, ts: Long): String =
            if (requestId.isEmpty()) "$accountId:$ts:$model" else requestId

        fun updateFacts(
            facts: MutableMap<Pair<String, String>, Count>,
            id: String,
            model: String,
            channel: String,
            tokens: Long,
            ts: Long,
            rowId: Long,
            now: Long,
            localZone: ZoneId = ZoneOffset.UTC,
        ) {
            for ((pair, count) in facts) {
                if (pair.first != id || rowId <= count.watermark) continue
                count.advance(now, localZone)
                if (ts < count.start || (count.end > 0L && ts >= count.end)) continue
                if (count.channel.isNotEmpty() && count.channel != channel) continue
                if (count.models.isNotEmpty() && count.models.none { asciiEqualsIgnoreCase(it, model) }) continue
                count.add(Event(ts = ts, model = model, tokens = maxOf(tokens, 0L), requests = 1L))
            }
        }

        fun snapshot(
            facts: Map<Pair<String, String>, Count>,
            now: Long,
            localZone: ZoneId = ZoneOffset.UTC,
        ): Map<Pair<String, String>, Count> {
            for (count in facts.values) count.advance(now, localZone)
            val out = LinkedHashMap<Pair<String, String>, Count>()
            for ((pair, count) in facts) out[pair] = count.snapshot()
            return out
        }
    }

    // ------------------------------------------------------------------
    // Sources (sources.rs pure parsing / row shaping / model catalog)
    // ------------------------------------------------------------------
    object Sources {

        fun parse(usage: JsonObject?): SourceFacts {
            val sources = ArrayList<QuotaSource>()
            for (snapshot in QuotaSnapshotExtraction.parseSources(usage)) {
                val snapshotWindow = snapshot.window
                val window: Window? = if (snapshotWindow == null) {
                    null
                } else {
                    val reset = parseReset(snapshotWindow.reset) ?: continue
                    Window(
                        reset = reset,
                        seconds = snapshotWindow.seconds,
                        startsAt = snapshotWindow.startsAt,
                        endsAt = snapshotWindow.endsAt,
                        utcOffsetMinutes = snapshotWindow.utcOffsetMinutes,
                    )
                }
                sources.add(
                    QuotaSource(
                        id = snapshot.id,
                        label = snapshot.label,
                        provider = snapshot.provider,
                        channel = snapshot.channel,
                        planId = snapshot.planId,
                        planName = snapshot.planName,
                        models = snapshot.models,
                        unit = snapshot.unit,
                        remaining = snapshot.remaining,
                        total = snapshot.total,
                        used = snapshot.used,
                        remainingPercent = snapshot.remainingPercent,
                        startsAt = snapshot.startsAt,
                        endsAt = snapshot.endsAt,
                        resetsAt = snapshot.resetsAt,
                        expiresAt = snapshot.expiresAt,
                        expiresAmount = snapshot.expiresAmount,
                        window = window,
                        unlimited = snapshot.unlimited,
                        localEstimate = snapshot.localEstimate,
                        localOnly = snapshot.localOnly,
                    )
                )
            }
            val reading = QuotaSnapshotExtraction.extractRemaining(usage)
            val unit = QuotaSnapshotExtraction.extractUnit(usage)
            return SourceFacts(
                sources = sources,
                remaining = reading.remaining,
                unlimited = reading.unlimited,
                unit = unit,
                queryConfig = "",
            )
        }

        fun currentFor(account: JsonObject, facts: SourceFacts): Boolean {
            if (facts.queryConfig.isEmpty()) return true
            val key = strictString(account["usageConfigKey"]) ?: return true
            return key == facts.queryConfig
        }

        fun rowsFor(
            account: JsonObject,
            facts: Map<String, SourceFacts>,
            provider: String,
            supportsUsage: (String) -> Boolean,
            isCodeArts: (String) -> Boolean = { it == CODEARTS_PROVIDER_ID },
        ): JsonArray {
            val id = strictString(account["id"]) ?: ""
            val record = facts[id]?.takeIf { currentFor(account, it) }
            val rows = ArrayList<JsonObject>()
            record?.sources?.forEach { rows.add(quotaSourceToJson(it)) }
            if (supportsUsage(provider)) {
                val primaryUnit = trimmedNonEmpty(record?.sources?.firstOrNull { it.id == "account" }?.unit) ?: ""
                val unit = trimmedNonEmpty(record?.unit) ?: primaryUnit
                val credit = unit == "积分" || asciiEqualsIgnoreCase(unit, "credits")
                val label = if (credit) "总积分" else "账号主额度"
                val existingIndex = rows.indexOfFirst { strictString(it["id"]) == "account" }
                if (existingIndex >= 0) {
                    val merged = LinkedHashMap<String, JsonElement>(rows[existingIndex])
                    if (credit) merged["label"] = JsonPrimitive(label)
                    merged["unit"] = JsonPrimitive(unit)
                    rows[existingIndex] = JsonObject(merged)
                } else {
                    val primary = LinkedHashMap<String, JsonElement>()
                    primary["id"] = JsonPrimitive("account")
                    primary["label"] = JsonPrimitive(label)
                    primary["provider"] = JsonPrimitive(provider)
                    primary["unit"] = JsonPrimitive(unit)
                    primary["remaining"] = record?.remaining?.let { JsonPrimitive(it) } ?: JsonNull
                    primary["unlimited"] = JsonPrimitive(record?.unlimited == true)
                    rows.add(0, JsonObject(primary))
                }
            }
            if (isCodeArts(provider)) {
                val retained = rows.filter { strictString(it["id"]) == "account" || strictString(it["unit"]) == "积分" }
                rows.clear()
                rows.addAll(retained)
            } else {
                rows.add(
                    JsonObject(
                        linkedMapOf<String, JsonElement>(
                            "id" to JsonPrimitive("local"),
                            "label" to JsonPrimitive("本地用量保护"),
                            "provider" to JsonPrimitive(provider),
                            "localOnly" to JsonPrimitive(true),
                            "localEstimate" to JsonPrimitive(true),
                        )
                    )
                )
            }
            return JsonArray(rows)
        }

        fun accountModels(manifest: List<JsonObject>): JsonArray {
            val out = ArrayList<JsonObject>()
            for (entry in manifest) {
                val id = strictString(entry["id"]) ?: continue
                val name = strictString(entry["name"]) ?: id
                out.add(
                    JsonObject(
                        linkedMapOf<String, JsonElement>(
                            "id" to JsonPrimitive(id),
                            "name" to JsonPrimitive(name),
                        )
                    )
                )
            }
            return JsonArray(out)
        }
    }

    // ------------------------------------------------------------------
    // Evaluation (evaluate.rs)
    // ------------------------------------------------------------------

    fun providerOf(account: JsonObject): String =
        strictString(account["provider"]) ?: DEFAULT_PROVIDER_ID

    fun compare(value: Double, condition: Condition): Boolean = when (condition.comparison) {
        Comparison.LT -> value < condition.threshold
        Comparison.LTE -> value <= condition.threshold
        Comparison.GTE -> value >= condition.threshold
    }

    fun isLegacyScriptWindowSourceId(sourceId: String): Boolean {
        if (!sourceId.startsWith("window:script-")) return false
        val suffix = sourceId.substring("window:script-".length)
        return suffix.isNotEmpty() && suffix.all { it in '0'..'9' }
    }

    fun findQuotaSource(record: SourceFacts, condition: Condition): QuotaSource? {
        record.sources.firstOrNull { it.id == condition.sourceId }?.let { return it }
        if (!isLegacyScriptWindowSourceId(condition.sourceId)) return null
        val expectedLabel = condition.source?.label?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val matches = record.sources.filter { source ->
            source.id.startsWith("window:script:") &&
                asciiEqualsIgnoreCase(source.label.trim(), expectedLabel)
        }
        return if (matches.size == 1) matches[0] else null
    }

    fun read(
        account: JsonObject,
        condition: Condition,
        facts: Map<String, SourceFacts>,
        counts: Map<Pair<String, String>, Count>,
        now: Long,
        localZone: ZoneId = ZoneOffset.UTC,
    ): Reading {
        if (condition.metric == Metric.TIME_WINDOW) {
            val schedule = condition.schedule
            val evaluation = if (schedule == null) null else LimiterSchedule.evaluate(schedule, now, localZone)
            return if (evaluation != null) {
                Reading(
                    known = true,
                    hit = evaluation.hit,
                    models = if (evaluation.hit) Counter.modelsFor(condition).toList() else emptyList(),
                    resetsAt = evaluation.nextTransitionMs,
                    reason = evaluation.reason,
                )
            } else {
                Reading(reason = "时段配置无效")
            }
        }
        val accountId = strictString(account["id"]) ?: ""
        val record = facts[accountId]?.takeIf { Sources.currentFor(account, it) }
        val source = record?.let { findQuotaSource(it, condition) }
        val metadata = source ?: condition.source
        if (metadata != null) {
            if (metadata.channel.isNotEmpty() && metadata.channel != Counter.channelOf(account)) {
                return Reading(reason = "此额度不属于账号当前使用的通道")
            }
            if (metadata.startsAt > now || (metadata.endsAt > 0L && now >= metadata.endsAt)) {
                return Reading(reason = "套餐尚未生效或已经到期")
            }
            if (metadata.unlimited && condition.metric != Metric.TOKENS && condition.metric != Metric.REQUESTS) {
                return Reading(reason = "上游额度无上限")
            }
        }
        var value: Double? = null
        var local = false
        val models = ArrayList<String>()
        val modelValues = sortedMapOf<String, Double>()
        var windowStart = 0L
        var resetsAt = 0L
        if (condition.metric == Metric.TOKENS || condition.metric == Metric.REQUESTS) {
            local = true
            val window = Counter.windowFor(condition) ?: return Reading(local = true)
            if (window.startsAt > now || (window.endsAt > 0L && now >= window.endsAt)) {
                return Reading(local = true, reason = "统计周期尚未开始或已经结束")
            }
            val bounds = Counter.windowBounds(window, now, localZone)
            windowStart = bounds.first
            resetsAt = if (window.reset == Reset.ROLLING) 0L else bounds.second
            val count = counts[accountId to Counter.key(condition)]
                ?.takeIf { window.reset == Reset.ROLLING || it.start == bounds.first }
            if (count != null) {
                val scopedModels = Counter.modelsFor(condition)
                if (scopedModels.isNotEmpty()) {
                    for (model in scopedModels) {
                        val entry = count.byModel[asciiLowercase(model)]
                        val perModel = (if (condition.metric == Metric.TOKENS) entry?.tokens else entry?.requests)?.toDouble() ?: 0.0
                        modelValues[model] = perModel
                        if (compare(perModel, condition)) models.add(model)
                    }
                    value = modelValues.values.maxOrNull()
                } else {
                    value = (if (condition.metric == Metric.TOKENS) count.tokens else count.requests).toDouble()
                }
            }
        } else if (condition.sourceId.isEmpty() || condition.sourceId == "account") {
            value = record?.remaining
        } else {
            val resolved = source
            if (resolved != null && resolved.liveAt(now)) {
                resetsAt = resolved.resetsAt
                value = when (condition.metric) {
                    Metric.REMAINING -> resolved.remaining
                    Metric.USED -> resolved.used
                    Metric.REMAINING_PERCENT -> resolved.remainingPercent
                        ?: resolved.remaining?.let { remaining ->
                            resolved.total?.takeIf { it > 0.0 }?.let { total -> remaining / total * 100.0 }
                        }
                    Metric.USED_PERCENT -> resolved.remainingPercent?.let { 100.0 - it }
                        ?: resolved.used?.let { used ->
                            resolved.total?.takeIf { it > 0.0 }?.let { total -> used / total * 100.0 }
                        }
                    else -> null
                }
            }
        }
        val finiteValue = value?.takeIf { it.isFinite() }
        val known = finiteValue != null
        val hit: Boolean
        if (local && Counter.modelsFor(condition).isNotEmpty()) {
            hit = models.isNotEmpty()
        } else {
            hit = finiteValue != null && compare(finiteValue, condition)
        }
        if (!local && hit) {
            models.clear()
            models.addAll(Counter.modelsFor(condition))
        }
        return Reading(
            known = known,
            value = finiteValue,
            hit = hit,
            local = local,
            models = models.toList(),
            modelValues = modelValues,
            windowStart = windowStart,
            resetsAt = resetsAt,
            reason = if (known) "" else "暂无可判定的额度读数",
        )
    }

    fun state(
        account: JsonObject,
        group: Group,
        facts: Map<String, SourceFacts>,
        counts: Map<Pair<String, String>, Count>,
        now: Long,
        localZone: ZoneId = ZoneOffset.UTC,
    ): GroupState = evaluateGroup(account, group, facts, counts, now, localZone).state

    private data class MatchedBranch(
        val accountScope: Boolean,
        val models: List<String>,
        val balanceOnly: Boolean,
        val timeReason: Pair<String, Long>?,
    ) {
        fun covers(model: String): Boolean =
            accountScope || (model.isNotEmpty() && models.any { asciiEqualsIgnoreCase(it, model) })
    }

    private data class GroupOutcome(
        val state: GroupState,
        val branches: List<MatchedBranch>,
    )

    private fun evaluateGroup(
        account: JsonObject,
        group: Group,
        facts: Map<String, SourceFacts>,
        counts: Map<Pair<String, String>, Count>,
        now: Long,
        localZone: ZoneId,
    ): GroupOutcome {
        val readings = group.conditions.map { read(account, it, facts, counts, now, localZone) }
        val branches = ArrayList<ArrayList<Int>>()
        for ((index, condition) in group.conditions.withIndex()) {
            if (index == 0 || condition.join == Join.OR) branches.add(ArrayList())
            branches.lastOrNull()?.add(index)
        }
        var hit = false
        var accountHit = false
        val models = ArrayList<String>()
        val matched = ArrayList<MatchedBranch>()
        if (group.enabled) {
            for (branch in branches) {
                if (!branch.all { readings[it].hit }) continue
                hit = true
                val branchModels = ArrayList<String>()
                var balanceOnly = true
                var timeReason: Pair<String, Long>? = null
                for (index in branch) {
                    val condition = group.conditions[index]
                    val reading = readings[index]
                    if (!exemptableBalanceCondition(account, condition, facts, reading)) balanceOnly = false
                    if (condition.metric == Metric.TIME_WINDOW && reading.reason.isNotEmpty()) {
                        val candidate = reading.reason to reading.resetsAt
                        val previous = timeReason
                        timeReason = if (previous != null && previous.second > 0L && (candidate.second <= 0L || previous.second <= candidate.second)) {
                            previous
                        } else {
                            candidate
                        }
                    }
                    for (model in reading.models) {
                        if (branchModels.none { asciiEqualsIgnoreCase(it, model) }) branchModels.add(model)
                    }
                }
                val accountScope = group.target == Target.ACCOUNT || branchModels.isEmpty()
                if (branchModels.isEmpty()) accountHit = true
                for (model in branchModels) {
                    if (models.none { asciiEqualsIgnoreCase(it, model) }) models.add(model)
                }
                matched.add(
                    MatchedBranch(
                        accountScope = accountScope,
                        models = branchModels.toList(),
                        balanceOnly = balanceOnly,
                        timeReason = timeReason,
                    )
                )
            }
        }
        val state = GroupState(
            hit = hit,
            account = hit && (group.target == Target.ACCOUNT || accountHit),
            models = models.toList(),
            conditions = readings,
        )
        return GroupOutcome(state, matched)
    }

    fun multiplierOf(model: JsonObject): Double? {
        for (key in listOf("billingEffectiveMultiplier", "billingMultiplier", "pointsMultiplier")) {
            if (!model.containsKey(key)) continue
            val numeric = strictNumberOrNull(model[key]) ?: continue
            return nonNegativeFinite(numeric)
        }
        for (key in listOf("credits", "creditMultiplier")) {
            if (!model.containsKey(key)) continue
            val element = model[key]
            val numeric = strictNumberOrNull(element)
            if (numeric != null) return nonNegativeFinite(numeric)
            val text = strictString(element) ?: continue
            val trimmed = text.trim()
            if (trimmed == "免费" || asciiEqualsIgnoreCase(trimmed, "free")) return 0.0
            if (trimmed.isEmpty()) continue
            val withoutPrefix = if (trimmed[0] == 'x' || trimmed[0] == 'X' || trimmed[0] == '×') {
                trimmed.substring(1).trim()
            } else {
                trimmed
            }
            val token = withoutPrefix.split(Regex("\\s+")).firstOrNull { it.isNotEmpty() } ?: continue
            val withoutSuffix = if (token.isNotEmpty() && (token[token.length - 1] == 'x' || token[token.length - 1] == 'X' || token[token.length - 1] == '×')) {
                token.substring(0, token.length - 1)
            } else {
                token
            }
            val parsed = withoutSuffix.toDoubleOrNull() ?: continue
            return nonNegativeFinite(parsed)
        }
        return null
    }

    fun findModelEntry(manifest: List<JsonObject>, model: String): JsonObject? {
        val trimmed = model.trim()
        if (trimmed.isEmpty()) return null
        manifest.firstOrNull { entry -> strictString(entry["id"])?.let { asciiEqualsIgnoreCase(it, trimmed) } == true }?.let { return it }
        return manifest.firstOrNull { entry -> strictString(entry["name"])?.let { asciiEqualsIgnoreCase(it, trimmed) } == true }
    }

    fun isZeroMultiplier(multiplier: Double): Boolean =
        multiplier == 0.0 && !hasNegativeSign(multiplier)

    fun modelMultiplier(provider: String, model: String, manifestLookup: (String) -> List<JsonObject>): Double? {
        if (provider.trim().isEmpty() || model.trim().isEmpty()) return null
        val entry = findModelEntry(manifestLookup(provider), model) ?: return null
        return multiplierOf(entry)
    }

    fun isFreeModel(provider: String, model: String, manifestLookup: (String) -> List<JsonObject>): Boolean {
        val multiplier = modelMultiplier(provider, model, manifestLookup) ?: return false
        return multiplier == 0.0 && !hasNegativeSign(multiplier)
    }

    fun isCreditBalanceUnit(unit: String): Boolean {
        val trimmed = unit.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed == "积分" || trimmed == "点" || trimmed == "点数" || trimmed == "魔粒" || trimmed == "元" || trimmed == "$" || trimmed == "¥") return true
        return asciiEqualsIgnoreCase(trimmed, "credit") ||
            asciiEqualsIgnoreCase(trimmed, "credits") ||
            asciiEqualsIgnoreCase(trimmed, "point") ||
            asciiEqualsIgnoreCase(trimmed, "points") ||
            asciiEqualsIgnoreCase(trimmed, "usd") ||
            asciiEqualsIgnoreCase(trimmed, "cny") ||
            asciiEqualsIgnoreCase(trimmed, "rmb")
    }

    fun exemptableBalanceCondition(
        account: JsonObject,
        condition: Condition,
        facts: Map<String, SourceFacts>,
        reading: Reading,
    ): Boolean {
        if (reading.local || condition.metric == Metric.TIME_WINDOW || Counter.modelsFor(condition).isNotEmpty()) return false
        val accountId = strictString(account["id"]) ?: ""
        val record = facts[accountId]?.takeIf { Sources.currentFor(account, it) }
        if (condition.sourceId.isEmpty() || condition.sourceId == "account") {
            val unit = trimmedNonEmpty(record?.unit)
                ?: trimmedNonEmpty(record?.sources?.firstOrNull { it.id == "account" }?.unit)
                ?: trimmedNonEmpty(condition.source?.unit)
                ?: ""
            if (unit.isEmpty()) {
                return condition.metric != Metric.REMAINING_PERCENT && condition.metric != Metric.USED_PERCENT
            }
            return isCreditBalanceUnit(unit)
        }
        val source = record?.let { findQuotaSource(it, condition) }
        val unit = trimmedNonEmpty(source?.unit) ?: trimmedNonEmpty(condition.source?.unit) ?: ""
        return isCreditBalanceUnit(unit)
    }

    fun mergeOrTimeReason(current: Pair<String, Long>?, candidate: Pair<String, Long>): Pair<String, Long> {
        if (current == null) return candidate
        if (current.second <= 0L) return current
        if (candidate.second <= 0L) return candidate
        return if (candidate.second > current.second) candidate else current
    }

    class FreeModelCache(
        private val manifestLookup: (String) -> List<JsonObject> = { emptyList() },
    ) {
        private val entries = HashMap<Pair<String, String>, Boolean>()

        fun isFreeWith(provider: String, model: String, lookup: (String, String) -> Boolean): Boolean {
            val trimmed = model.trim()
            if (provider.isEmpty() || trimmed.isEmpty()) return false
            val key = asciiLowercase(provider) to asciiLowercase(trimmed)
            entries[key]?.let { return it }
            val free = lookup(provider, trimmed)
            entries[key] = free
            return free
        }

        fun isFree(provider: String, model: String): Boolean =
            isFreeWith(provider, model) { p, m -> isFreeModel(p, m, manifestLookup) }
    }

    fun actionInfoWithLookup(
        account: JsonObject,
        model: String,
        targetAction: Action,
        facts: Map<String, SourceFacts>,
        counts: Map<Pair<String, String>, Count>,
        now: Long,
        localZone: ZoneId = ZoneOffset.UTC,
        lookupFree: (String, String) -> Boolean = { _, _ -> false },
        providerOf: (JsonObject) -> String = { account -> LimiterRules.providerOf(account) },
        legacyEffectiveRules: (JsonObject) -> List<LegacyRule> = { emptyList() },
    ): Pair<String, Long>? {
        val trimmed = model.trim()
        var free: Boolean? = null
        var matched = false
        var bestReason: Pair<String, Long>? = null
        for (group in Groups.effectiveGroups(account, legacyEffectiveRules)) {
            if (group.action != targetAction || !group.enabled) continue
            val outcome = evaluateGroup(account, group, facts, counts, now, localZone)
            var covered = false
            var allBalanceOnly = true
            var groupReason: Pair<String, Long>? = null
            for (branch in outcome.branches) {
                if (!branch.covers(trimmed)) continue
                covered = true
                if (!branch.balanceOnly) allBalanceOnly = false
                branch.timeReason?.let { candidate -> groupReason = mergeOrTimeReason(groupReason, candidate) }
            }
            if (!covered) continue
            if (allBalanceOnly && trimmed.isNotEmpty()) {
                val isFree = free ?: run {
                    val computed = lookupFree(providerOf(account), trimmed)
                    free = computed
                    computed
                }
                if (isFree) continue
            }
            matched = true
            groupReason?.let { candidate -> bestReason = mergeOrTimeReason(bestReason, candidate) }
        }
        if (!matched) return null
        return bestReason ?: ("" to 0L)
    }

    fun blockedWithLookup(
        account: JsonObject,
        model: String,
        facts: Map<String, SourceFacts>,
        counts: Map<Pair<String, String>, Count>,
        now: Long,
        localZone: ZoneId = ZoneOffset.UTC,
        lookupFree: (String, String) -> Boolean = { _, _ -> false },
        providerOf: (JsonObject) -> String = { account -> LimiterRules.providerOf(account) },
        legacyEffectiveRules: (JsonObject) -> List<LegacyRule> = { emptyList() },
    ): Boolean = actionInfoWithLookup(
        account = account,
        model = model,
        targetAction = Action.SKIP,
        facts = facts,
        counts = counts,
        now = now,
        localZone = localZone,
        lookupFree = lookupFree,
        providerOf = providerOf,
        legacyEffectiveRules = legacyEffectiveRules,
    ) != null

    fun blockInfoCached(
        account: JsonObject,
        model: String,
        facts: Map<String, SourceFacts>,
        counts: Map<Pair<String, String>, Count>,
        now: Long,
        cache: FreeModelCache,
        localZone: ZoneId = ZoneOffset.UTC,
        providerOf: (JsonObject) -> String = { account -> LimiterRules.providerOf(account) },
        legacyEffectiveRules: (JsonObject) -> List<LegacyRule> = { emptyList() },
    ): Pair<String, Long>? = actionInfoWithLookup(
        account = account,
        model = model,
        targetAction = Action.SKIP,
        facts = facts,
        counts = counts,
        now = now,
        localZone = localZone,
        lookupFree = { provider, requested -> cache.isFree(provider, requested) },
        providerOf = providerOf,
        legacyEffectiveRules = legacyEffectiveRules,
    )

    fun deprioritizedInfoCached(
        account: JsonObject,
        model: String,
        facts: Map<String, SourceFacts>,
        counts: Map<Pair<String, String>, Count>,
        now: Long,
        cache: FreeModelCache,
        localZone: ZoneId = ZoneOffset.UTC,
        providerOf: (JsonObject) -> String = { account -> LimiterRules.providerOf(account) },
        legacyEffectiveRules: (JsonObject) -> List<LegacyRule> = { emptyList() },
    ): Pair<String, Long>? = actionInfoWithLookup(
        account = account,
        model = model,
        targetAction = Action.DEPRIORITIZE,
        facts = facts,
        counts = counts,
        now = now,
        localZone = localZone,
        lookupFree = { provider, requested -> cache.isFree(provider, requested) },
        providerOf = providerOf,
        legacyEffectiveRules = legacyEffectiveRules,
    )

    fun blockedCached(
        account: JsonObject,
        model: String,
        facts: Map<String, SourceFacts>,
        counts: Map<Pair<String, String>, Count>,
        now: Long,
        cache: FreeModelCache,
        localZone: ZoneId = ZoneOffset.UTC,
        providerOf: (JsonObject) -> String = { account -> LimiterRules.providerOf(account) },
        legacyEffectiveRules: (JsonObject) -> List<LegacyRule> = { emptyList() },
    ): Boolean = blockInfoCached(
        account = account,
        model = model,
        facts = facts,
        counts = counts,
        now = now,
        cache = cache,
        localZone = localZone,
        providerOf = providerOf,
        legacyEffectiveRules = legacyEffectiveRules,
    ) != null

    fun blocked(
        account: JsonObject,
        model: String,
        facts: Map<String, SourceFacts>,
        counts: Map<Pair<String, String>, Count>,
        now: Long,
        manifestLookup: (String) -> List<JsonObject>,
        localZone: ZoneId = ZoneOffset.UTC,
        providerOf: (JsonObject) -> String = { account -> LimiterRules.providerOf(account) },
        legacyEffectiveRules: (JsonObject) -> List<LegacyRule> = { emptyList() },
    ): Boolean = blockedCached(
        account = account,
        model = model,
        facts = facts,
        counts = counts,
        now = now,
        cache = FreeModelCache(manifestLookup),
        localZone = localZone,
        providerOf = providerOf,
        legacyEffectiveRules = legacyEffectiveRules,
    )

    fun disableHit(
        account: JsonObject,
        facts: Map<String, SourceFacts>,
        counts: Map<Pair<String, String>, Count>,
        now: Long,
        localZone: ZoneId = ZoneOffset.UTC,
        legacyEffectiveRules: (JsonObject) -> List<LegacyRule> = { emptyList() },
    ): Boolean = Groups.effectiveGroups(account, legacyEffectiveRules).any { group ->
        group.action == Action.DISABLE && state(account, group, facts, counts, now, localZone).hit
    }

    fun states(
        account: JsonObject,
        facts: Map<String, SourceFacts>,
        counts: Map<Pair<String, String>, Count>,
        now: Long,
        localZone: ZoneId = ZoneOffset.UTC,
        legacyEffectiveRules: (JsonObject) -> List<LegacyRule> = { emptyList() },
    ): List<GroupState> = Groups.effectiveGroups(account, legacyEffectiveRules).map { group ->
        state(account, group, facts, counts, now, localZone)
    }

    // ------------------------------------------------------------------
    // Shared helpers (strict serde-like JSON readers, enum names, bytes)
    // ------------------------------------------------------------------

    private fun strictString(element: JsonElement?): String? {
        val primitive = element as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        return primitive.content
    }

    private fun strictLong(element: JsonElement?): Long? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.content.toLongOrNull()
    }

    private fun strictInt(element: JsonElement?): Int? =
        strictLong(element)?.takeIf { it >= Int.MIN_VALUE && it <= Int.MAX_VALUE }?.toInt()

    private fun strictDouble(element: JsonElement?): Double? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.content.toDoubleOrNull()
    }

    private fun strictNumberOrNull(element: JsonElement?): Double? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.content.toDoubleOrNull()
    }

    private fun strictBool(element: JsonElement?): Boolean? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.content.toBooleanStrictOrNull()
    }

    private fun optionalDouble(element: JsonElement?): Double? {
        if (element == null || element == JsonNull) return null
        return strictDouble(element)
    }

    private fun parseStringList(element: JsonElement?): List<String>? {
        val array = element as? JsonArray ?: return null
        val out = ArrayList<String>(array.size)
        for (item in array) out.add(strictString(item) ?: return null)
        return out
    }

    private fun normalizeModelList(models: List<String>): List<String>? {
        val out = ArrayList<String>()
        for (raw in models) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            if (utf8Length(trimmed) > MAX_MODEL_BYTES) return null
            out.add(trimmed)
        }
        out.sort()
        val deduped = ArrayList<String>(out.size)
        for (model in out) {
            if (deduped.isEmpty() || deduped[deduped.size - 1] != model) deduped.add(model)
        }
        return deduped
    }

    private fun validateWindow(window: Window): String? {
        if ((window.reset == Reset.FIXED || window.reset == Reset.ROLLING) && window.seconds !in 60L..2_678_400L) {
            return "统计窗口必须是 1 分钟~31 天"
        }
        if (window.startsAt < 0L || window.endsAt < 0L || (window.endsAt > 0L && window.endsAt <= window.startsAt)) {
            return "统计结束时间必须晚于开始时间"
        }
        val offset = window.utcOffsetMinutes
        if (offset != null && (offset < -720 || offset > 840)) return "重置时区偏移无效"
        return null
    }

    private fun nonNegativeFinite(value: Double): Double? =
        if (value.isFinite() && value >= 0.0 && !hasNegativeSign(value)) value else null

    // True when the IEEE-754 sign bit is set (negative values, -0.0, and signed NaN).
    // Kotlin's Double has no isSignNegative() member; raw bits keep the -0.0 distinction.
    private fun hasNegativeSign(value: Double): Boolean = value.toRawBits() < 0L

    private fun trimmedNonEmpty(value: String?): String? = value?.trim()?.takeIf { it.isNotEmpty() }

    private fun utf8Length(value: String): Int = value.toByteArray(Charsets.UTF_8).size

    private fun asciiLowercase(value: String): String {
        val chars = CharArray(value.length)
        for (index in value.indices) {
            val c = value[index]
            chars[index] = if (c in 'A'..'Z') (c.code + 32).toChar() else c
        }
        return String(chars)
    }

    private fun asciiEqualsIgnoreCase(left: String, right: String): Boolean {
        if (left.length != right.length) return false
        for (index in left.indices) {
            if (asciiLowercaseChar(left[index]) != asciiLowercaseChar(right[index])) return false
        }
        return true
    }

    private fun asciiLowercaseChar(c: Char): Char = if (c in 'A'..'Z') (c.code + 32).toChar() else c

    private fun satAdd(left: Long, right: Long): Long {
        val result = left + right
        if (((left xor result) and (right xor result)) < 0L) {
            return if (left < 0L) Long.MIN_VALUE else Long.MAX_VALUE
        }
        return result
    }

    private fun satSub(left: Long, right: Long): Long {
        val result = left - right
        if (((left xor right) and (left xor result)) < 0L) {
            return if (left < 0L) Long.MIN_VALUE else Long.MAX_VALUE
        }
        return result
    }

    private fun satMul(left: Long, right: Long): Long {
        if (left == 0L || right == 0L) return 0L
        val result = left * right
        if (result / right != left) {
            return if ((left < 0L) != (right < 0L)) Long.MIN_VALUE else Long.MAX_VALUE
        }
        return result
    }

    private fun actionName(action: Action): String = when (action) {
        Action.SKIP -> "skip"
        Action.DEPRIORITIZE -> "deprioritize"
        Action.DISABLE -> "disable"
    }

    private fun targetName(target: Target): String = when (target) {
        Target.MODELS -> "models"
        Target.ACCOUNT -> "account"
    }

    private fun joinName(join: Join): String = when (join) {
        Join.AND -> "and"
        Join.OR -> "or"
    }

    private fun metricName(metric: Metric): String = when (metric) {
        Metric.REMAINING -> "remaining"
        Metric.REMAINING_PERCENT -> "remaining_percent"
        Metric.USED -> "used"
        Metric.USED_PERCENT -> "used_percent"
        Metric.TOKENS -> "tokens"
        Metric.REQUESTS -> "requests"
        Metric.TIME_WINDOW -> "time_window"
    }

    private fun comparisonName(comparison: Comparison): String = when (comparison) {
        Comparison.LT -> "lt"
        Comparison.LTE -> "lte"
        Comparison.GTE -> "gte"
    }

    private fun resetName(reset: Reset): String = when (reset) {
        Reset.FIXED -> "fixed"
        Reset.ROLLING -> "rolling"
        Reset.DAILY -> "daily"
        Reset.WEEKLY -> "weekly"
        Reset.MONTHLY -> "monthly"
        Reset.TOTAL -> "total"
    }

    private fun timeModeName(mode: TimeScheduleMode): String = when (mode) {
        TimeScheduleMode.EXCLUDE -> "exclude"
        TimeScheduleMode.ALLOW -> "allow"
    }

    private fun parseAction(value: String): Action? = when (value) {
        "skip" -> Action.SKIP
        "deprioritize" -> Action.DEPRIORITIZE
        "disable" -> Action.DISABLE
        else -> null
    }

    private fun parseTarget(value: String): Target? = when (value) {
        "models" -> Target.MODELS
        "account" -> Target.ACCOUNT
        else -> null
    }

    private fun parseJoin(value: String): Join? = when (value) {
        "and" -> Join.AND
        "or" -> Join.OR
        else -> null
    }

    private fun parseMetric(value: String): Metric? = when (value) {
        "remaining" -> Metric.REMAINING
        "remaining_percent" -> Metric.REMAINING_PERCENT
        "used" -> Metric.USED
        "used_percent" -> Metric.USED_PERCENT
        "tokens" -> Metric.TOKENS
        "requests" -> Metric.REQUESTS
        "time_window" -> Metric.TIME_WINDOW
        else -> null
    }

    private fun parseComparison(value: String): Comparison? = when (value) {
        "lt" -> Comparison.LT
        "lte" -> Comparison.LTE
        "gte" -> Comparison.GTE
        else -> null
    }

    private fun parseReset(value: String): Reset? = when (value) {
        "fixed" -> Reset.FIXED
        "rolling" -> Reset.ROLLING
        "daily" -> Reset.DAILY
        "weekly" -> Reset.WEEKLY
        "monthly" -> Reset.MONTHLY
        "total" -> Reset.TOTAL
        else -> null
    }

    private fun windowToJson(window: Window): JsonObject {
        val fields = LinkedHashMap<String, JsonElement>()
        fields["reset"] = JsonPrimitive(resetName(window.reset))
        fields["seconds"] = JsonPrimitive(window.seconds)
        fields["startsAt"] = JsonPrimitive(window.startsAt)
        fields["endsAt"] = JsonPrimitive(window.endsAt)
        fields["utcOffsetMinutes"] = window.utcOffsetMinutes?.let { JsonPrimitive(it) } ?: JsonNull
        return JsonObject(fields)
    }

    internal fun quotaSourceToJson(source: QuotaSource): JsonObject {
        val fields = LinkedHashMap<String, JsonElement>()
        fields["id"] = JsonPrimitive(source.id)
        fields["label"] = JsonPrimitive(source.label)
        fields["provider"] = JsonPrimitive(source.provider)
        fields["channel"] = JsonPrimitive(source.channel)
        fields["planId"] = JsonPrimitive(source.planId)
        fields["planName"] = JsonPrimitive(source.planName)
        fields["models"] = JsonArray(source.models.map { JsonPrimitive(it) })
        fields["unit"] = JsonPrimitive(source.unit)
        fields["remaining"] = source.remaining?.let { JsonPrimitive(it) } ?: JsonNull
        fields["total"] = source.total?.let { JsonPrimitive(it) } ?: JsonNull
        fields["used"] = source.used?.let { JsonPrimitive(it) } ?: JsonNull
        fields["remainingPercent"] = source.remainingPercent?.let { JsonPrimitive(it) } ?: JsonNull
        fields["startsAt"] = JsonPrimitive(source.startsAt)
        fields["endsAt"] = JsonPrimitive(source.endsAt)
        fields["resetsAt"] = JsonPrimitive(source.resetsAt)
        if (source.expiresAt != 0L) fields["expiresAt"] = JsonPrimitive(source.expiresAt)
        source.expiresAmount?.let { fields["expiresAmount"] = JsonPrimitive(it) }
        fields["window"] = source.window?.let { windowToJson(it) } ?: JsonNull
        fields["unlimited"] = JsonPrimitive(source.unlimited)
        fields["localEstimate"] = JsonPrimitive(source.localEstimate)
        fields["localOnly"] = JsonPrimitive(source.localOnly)
        return JsonObject(fields)
    }
}
