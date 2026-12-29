package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * 图片兼容纯逻辑移植的单元测试 —— 覆盖上游 vision_compat（mod/targets/content/assist/
 * stream/cache/continuation）与 config/vision_compat.rs 中被移植的纯部分。
 */
class VisionCompatTest {

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    private fun obj(vararg pairs: Pair<String, JsonElement>): JsonObject = JsonObject(linkedMapOf(*pairs))

    private fun arr(vararg items: JsonElement): JsonArray = JsonArray(items.toList())

    private fun s(value: String): JsonElement = JsonPrimitive(value)

    private fun n(value: Int): JsonElement = JsonPrimitive(value)

    private inline fun <T> errorOf(block: () -> T): GatewayError =
        try {
            block()
            throw AssertionError("expected GatewayError")
        } catch (error: GatewayError) {
            error
        }

    private fun sse(frame: String): ByteArray = "data: $frame\n".toByteArray()

    private fun JsonObject.str(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.arr(name: String): JsonArray? = this[name] as? JsonArray

    private fun JsonObject.obj(name: String): JsonObject? = this[name] as? JsonObject

    private fun messages(vararg items: JsonElement): JsonObject = obj("messages" to arr(*items))

    // ------------------------------------------------------------------
    // 规则引擎（config/vision_compat.rs）
    // ------------------------------------------------------------------

    @Test
    fun modelRefMatchesRequestByKind() {
        val public = VisionModelRef(model = "gpt-4o")
        assertTrue(public.isPublic())
        assertTrue(public.matchesRequest("GPT-4O", "p1", "upstream-x"))
        assertFalse(public.matchesRequest("", "p1", "other"))
        assertTrue(public.matchesRequest("", "p1", "gpt-4o"))

        val bound = VisionModelRef(provider = "p1", model = "gpt-4o")
        assertFalse(bound.isPublic())
        assertFalse(bound.matchesRequest("gpt-4o", "p2", "gpt-4o"))
        assertFalse(bound.matchesRequest("gpt-4o", "p1", "other"))
        assertTrue(bound.matchesRequest("whatever", "P1", "GPT-4O"))
    }

    @Test
    fun ruleForRequestPrefersFirstMatchingRuleAndSkipsDisabled() {
        val hit = VisionRule(models = listOf(VisionModelRef(provider = "p", model = "m")), mode = VisionMode.REROUTE)
        val settings = VisionSettings(
            rules = listOf(
                VisionRule(enabled = false, models = listOf(VisionModelRef(provider = "p", model = "m"))),
                VisionRule(models = emptyList()),
                hit,
            ),
        )
        assertEquals(hit, settings.ruleForRequest("m", "p", "m"))
        assertNull(settings.ruleForRequest("unknown", "p", "upstream"))
        assertTrue(settings.ruleForRequest("m", "p", "m")!!.reuseResults)
    }

    @Test
    fun ruleForRequestLegacyGlobalModeAndOverrides() {
        val reroute = VisionRerouteSettings(
            preferCurrentRoute = false,
            fallback = VisionFallback.DESIGNATED,
            targets = listOf(VisionTarget(provider = "vp", model = "vm")),
        )
        val legacy = VisionSettings(mode = VisionMode.REROUTE, reroute = reroute, overrides = listOf(
            VisionModelOverride("offP", "offM", VisionOverrideMode.OFF),
            VisionModelOverride("assistP", "assistM", VisionOverrideMode.ASSIST),
        ))
        assertTrue(legacy.isLegacy())

        val global = legacy.ruleFor("other", "model")!!
        assertEquals(VisionMode.REROUTE, global.mode)
        assertEquals(listOf(VisionModelRef("other", "model")), global.models)
        assertFalse(global.preferCurrentRoute)
        assertEquals(reroute.targets, global.targets)

        assertNull(legacy.ruleFor("offP", "offM"))

        val assisted = legacy.ruleFor("assistP", "assistM")!!
        assertEquals(VisionMode.ASSIST, assisted.mode)
        assertTrue(assisted.enabled)
        assertTrue(assisted.reuseResults)
        assertEquals(VisionModelSource.SHARED, assisted.source)
        assertEquals(VisionModelRef("assistP", "assistM"), assisted.models.single())
    }

    @Test
    fun ruleForRequestUnfoldsBlocksWhenNoRules() {
        val assist = VisionAssistSettings(models = listOf(VisionModelRef(provider = "ap", model = "am")), reuseResults = false)
        val reroute = VisionRerouteSettings(models = listOf(VisionModelRef(provider = "rp", model = "rm")))
        val settings = VisionSettings(assist = assist, reroute = reroute)

        val assistRule = settings.ruleForRequest("x", "ap", "am")!!
        assertEquals(VisionMode.ASSIST, assistRule.mode)
        assertEquals(VisionModelRef("ap", "am"), assistRule.models.single())
        assertFalse(assistRule.reuseResults)

        val rerouteRule = settings.ruleForRequest("x", "rp", "rm")!!
        assertEquals(VisionMode.REROUTE, rerouteRule.mode)
        assertEquals(VisionModelRef("rp", "rm"), rerouteRule.models.single())
    }

    @Test
    fun usesFoldProjectAndClearLegacy() {
        val assist = VisionAssistSettings(models = listOf(VisionModelRef(model = "a1")))
        val reroute = VisionRerouteSettings(models = listOf(VisionModelRef(model = "r1")))
        val settings = VisionSettings(assist = assist, reroute = reroute)

        assertTrue(settings.uses(VisionMode.ASSIST))
        assertTrue(settings.uses(VisionMode.REROUTE))
        assertTrue(VisionSettings(assist = assist).uses(VisionMode.ASSIST))
        assertFalse(VisionSettings(assist = assist).uses(VisionMode.REROUTE))
        // uses 不看 enabled（上游同语义：接口层自行决定）
        assertTrue(VisionSettings(enabled = false, assist = assist).uses(VisionMode.ASSIST))

        val folded = settings.foldedBlocks()
        assertEquals(2, folded.rules.size)
        assertEquals(VisionMode.ASSIST, folded.rules[0].mode)
        assertEquals(VisionMode.REROUTE, folded.rules[1].mode)
        // 已有规则时不再折叠
        assertEquals(folded, folded.foldedBlocks())

        val projected = folded.projectedBlocks()
        assertEquals(listOf(VisionModelRef(model = "a1")), projected.assist.models)
        assertEquals(listOf(VisionModelRef(model = "r1")), projected.reroute.models)
        assertTrue(projected.assist.reuseResults)
        assertTrue(projected.reroute.preferCurrentRoute)
        assertEquals(VisionFallback.STOP, projected.reroute.fallback)

        val legacy = VisionSettings(mode = VisionMode.REROUTE, overrides = listOf(
            VisionModelOverride("p", "m", VisionOverrideMode.OFF),
        ))
        assertTrue(legacy.withoutLegacy().let { it.mode == null && it.overrides.isEmpty() })
    }

    @Test
    fun validateCatchesBadSettings() {
        assertEquals(
            "图片兼容最长等待必须在 5 到 120 秒之间",
            VisionValidation.validate(VisionSettings(timeoutSeconds = 4)),
        )
        assertEquals(
            "第 1 条规则的模型名单里同一个模型只能出现一次",
            VisionValidation.validate(
                VisionSettings(rules = listOf(VisionRule(models = listOf(VisionModelRef(model = "m"), VisionModelRef(model = "m"))))),
            ),
        )
        assertEquals(
            "第 1 条规则选了「指定视觉模型」，请先选一只",
            VisionValidation.validate(
                VisionSettings(rules = listOf(VisionRule(models = listOf(VisionModelRef(model = "m")), source = VisionModelSource.CUSTOM))),
            ),
        )
        assertEquals(
            "启用前请先选择辅助识图的视觉模型",
            VisionValidation.validate(
                VisionSettings(assist = VisionAssistSettings(models = listOf(VisionModelRef(model = "m")), source = VisionModelSource.CUSTOM)),
            ),
        )
        assertEquals(
            "启用前请选择当前路由优先，或指定接管回答的视觉模型",
            VisionValidation.validate(
                VisionSettings(reroute = VisionRerouteSettings(models = listOf(VisionModelRef(model = "m")), preferCurrentRoute = false)),
            ),
        )
        assertEquals(
            "已选择指定备选模型，请至少添加一个视觉模型",
            VisionValidation.validate(
                VisionSettings(reroute = VisionRerouteSettings(models = listOf(VisionModelRef(model = "m")), fallback = VisionFallback.DESIGNATED)),
            ),
        )
        assertEquals(
            "备选视觉模型不能重复",
            VisionValidation.validate(
                VisionSettings(reroute = VisionRerouteSettings(
                    models = listOf(VisionModelRef(model = "m")),
                    targets = listOf(VisionTarget(provider = "p", model = "a"), VisionTarget(provider = "P", model = "A")),
                )),
            ),
        )
        assertEquals(
            "模型单独配置的提供商和模型不完整",
            VisionValidation.validate(VisionSettings(overrides = listOf(VisionModelOverride("", "", VisionOverrideMode.ASSIST)))),
        )
        // 停用的规则允许留半截
        assertNull(
            VisionValidation.validate(
                VisionSettings(enabled = false, rules = listOf(VisionRule(source = VisionModelSource.CUSTOM))),
            ),
        )
        assertNull(
            VisionValidation.validate(
                VisionSettings(
                    assist = VisionAssistSettings(models = listOf(VisionModelRef(model = "m")), target = VisionTarget(provider = "p", model = "am", reasoning = "high")),
                    reroute = VisionRerouteSettings(
                        models = listOf(VisionModelRef(model = "m")),
                        fallback = VisionFallback.DESIGNATED,
                        targets = listOf(VisionTarget(provider = "p", model = "rm")),
                    ),
                ),
            ),
        )
    }

    @Test
    fun validateTargetRejectsBadReasoningAndNames() {
        assertEquals(
            "图片兼容的思考等级无效",
            VisionValidation.validateTarget(VisionTarget(provider = "p", model = "m", reasoning = "ultra")),
        )
        assertEquals(
            "请选择完整的提供商与模型，名称不能超过 256 个字符或含控制字符",
            VisionValidation.validateTarget(VisionTarget(provider = " p ", model = "m")),
        )
        assertNull(VisionValidation.validateTarget(VisionTarget(model = "m")))
    }

    // ------------------------------------------------------------------
    // 内容（content.rs）
    // ------------------------------------------------------------------

    @Test
    fun collectExtractsReferencesInOrder() {
        val body = messages(
            obj("role" to s("user"), "content" to s("text only")),
            obj("role" to s("user"), "content" to arr(
                obj("type" to s("text"), "text" to s("hi")),
                obj("type" to s("image_url"), "image_url" to s("https://a/1.png")),
                obj("type" to s("image_url"), "image_url" to obj("url" to s("https://a/2.png"), "detail" to s("high"))),
                obj("type" to s("image"), "source" to obj("url" to s("https://a/3.png"))),
                obj("type" to s("image"), "url" to s("https://a/4.png"), "detail" to s("low")),
                obj("type" to s("input_image"), "source" to obj("media_type" to s("image/png"), "data" to s("aGk="))),
            )),
        )
        assertTrue(VisionContent.hasImages(body))
        val images = VisionContent.collect(body)
        assertEquals(
            listOf("https://a/1.png", "https://a/2.png", "https://a/3.png", "https://a/4.png", "data:image/png;base64,aGk="),
            images.map { it.reference },
        )
        assertEquals(listOf<String?>(null, "high", null, "low", null), images.map { it.detail })
        assertEquals(listOf(1, 1, 1, 1, 1), images.map { it.message })
        assertEquals(listOf(1, 2, 3, 4, 5), images.map { it.part })

        val empty = VisionContent.collect(messages(obj("role" to s("user"), "content" to s("plain"))))
        assertTrue(empty.isEmpty())
    }

    @Test
    fun collectRejectsMissingBlankAndTooManyReferences() {
        val missing = errorOf {
            VisionContent.collect(messages(obj("role" to s("user"), "content" to arr(obj("type" to s("image_url"))))))
        }
        assertEquals(400, missing.status)
        assertEquals("vision_image_invalid", missing.code)
        assertEquals("图片缺少可读取的内容或地址；未删除图片继续回答", missing.message)

        val blank = errorOf {
            VisionContent.collect(messages(obj("role" to s("user"), "content" to arr(obj("type" to s("image"), "url" to s("   "))))))
        }
        assertEquals("vision_image_invalid", blank.code)

        val parts = (0 until VisionCompat.MAX_IMAGES + 1).map { _ ->
            obj("type" to s("image_url"), "image_url" to s("https://a/1.png")) as JsonElement
        }.toTypedArray()
        val tooMany = errorOf {
            VisionContent.collect(obj("messages" to arr(obj("role" to s("user"), "content" to JsonArray(parts.toList())))))
        }
        assertEquals("vision_image_limit", tooMany.code)
        assertEquals(400, tooMany.status)
    }

    @Test
    fun validateInlineAcceptsAndRejectsDataUris() {
        val data = Base64.getEncoder().encodeToString("hello".toByteArray())
        assertEquals(5, VisionContent.validateInline("data:image/png;base64,$data"))

        // 直接断言完整文案
        assertEquals("图片 data URI 格式不正确；未删除图片继续回答", errorOf { VisionContent.validateInline("https://a/b.png") }.message)
        assertEquals("只支持 base64 编码的图片 data URI；未删除图片继续回答",
            errorOf { VisionContent.validateInline("data:text/plain;base64,$data") }.message)
        assertEquals("图片 base64 编码不正确；未删除图片继续回答",
            errorOf { VisionContent.validateInline("data:image/png;base64,QQ") }.message)
        assertEquals("图片 base64 编码不正确；未删除图片继续回答",
            errorOf { VisionContent.validateInline("data:image/png;base64,QR==") }.message) // 非规范尾位
        assertEquals("图片 base64 编码不正确；未删除图片继续回答",
            errorOf { VisionContent.validateInline("data:image/png;base64,a b c=") }.message)
        assertEquals("图片为空或超过 20MB 限制；未删除图片继续回答",
            errorOf { VisionContent.validateInline("data:image/png;base64,") }.message)
        // 单张超限的预检（base64 长度近似 4/3 * 20MiB）
        val oversize = "A".repeat(VisionCompat.MAX_IMAGE_BYTES * 4 / 3 + 8)
        assertEquals("单张图片超过 20MB 限制；未删除图片继续回答",
            errorOf { VisionContent.validateInline("data:image/png;base64,$oversize") }.message)
        val badCode = errorOf { VisionContent.validateInline("no-comma") }
        assertEquals("vision_image_invalid", badCode.code)
    }

    @Test
    fun replaceRewritesImagePartsIntoAssistText() {
        val body = messages(
            obj("role" to s("user"), "content" to s("hi")),
            obj("role" to s("user"), "content" to arr(
                obj("type" to s("text"), "text" to s("before")),
                obj("type" to s("image_url"), "image_url" to s("https://a/1.png")),
            )),
        )
        val images = VisionContent.collect(body)
        val replaced = VisionContent.replace(body, images, listOf("desc-1"))
        val parts = (replaced.arr("messages")!![1] as JsonObject).arr("content")!!
        assertEquals(obj("type" to s("text"), "text" to s("before")), parts[0])
        assertEquals(
            obj("type" to s("text"), "text" to s(VisionContent.imageText(1, "desc-1"))),
            parts[1],
        )
        assertEquals(VisionContent.imageText(1, "desc-1").startsWith("[图片 1 的辅助识读"), true)

        assertEquals("图片识读结果不完整；未删除图片继续回答",
            errorOf { VisionContent.replace(body, images, emptyList()) }.message)
        val stale = listOf(VisionImagePart(9, 0, "x", null))
        assertEquals("图片所在的消息已改变；未删除图片继续回答",
            errorOf { VisionContent.replace(body, stale, listOf("d")) }.message)
        val stalePart = listOf(VisionImagePart(0, 7, "x", null))
        assertEquals("图片所在的消息已改变；未删除图片继续回答",
            errorOf { VisionContent.replace(body, stalePart, listOf("d")) }.message)
        assertEquals("图片所在的消息已改变；未删除图片继续回答",
            errorOf { VisionContent.replace(obj("messages" to arr(obj("role" to s("user"), "content" to s("str")))), listOf(VisionImagePart(0, 0, "x", null)), listOf("d")) }.message)
    }

    @Test
    fun questionBuildsImageContextAroundImages() {
        fun text(value: String): JsonObject = obj("role" to s("user"), "content" to s(value))
        val body = messages(
            obj("role" to s("system"), "content" to s("sys")),
            text("q1"), obj("role" to s("assistant"), "content" to s("a1")),
            obj("role" to s("user"), "content" to arr(
                obj("type" to s("text"), "text" to s("has image")),
                obj("type" to s("image_url"), "image_url" to s("https://a/1.png")),
            )),
            text("q4"), text("q5"), text("q6"), text("q7"), text("q8"),
        )
        val images = VisionContent.collect(body)
        val question = VisionContent.question(body, images)
        assertEquals("user: has image\nuser: q4\nuser: q5\nuser: q6\nuser: q7\nuser: q8\n", question)

        // 数组 content 的 text 部件拼接 + 缺省 role
        val arrayBody = messages(obj("content" to arr(obj("text" to s("part-1")), obj("type" to s("image_url"), "image_url" to s("https://a/1.png")), obj("text" to s("part-2")))))
        assertEquals("user: part-1\npart-2\n", VisionContent.question(arrayBody, VisionContent.collect(arrayBody)))

        // 空文本跳过
        val emptyBody = messages(obj("role" to s("user"), "content" to s("   ")))
        assertEquals("", VisionContent.question(emptyBody, emptyList()))

        // 超长上下文报错
        val huge = messages(text("x".repeat(VisionCompat.MAX_QUESTION_BYTES + 1)))
        assertEquals("图片相关对话过长，无法完整交给辅助识图模型；请缩短相关消息；未删除图片继续回答",
            errorOf { VisionContent.question(huge, emptyList()) }.message)

        assertEquals("请求缺少消息；未删除图片继续回答",
            errorOf { VisionContent.question(obj("other" to s("x")), emptyList()) }.message)
    }

    @Test
    fun requestNeedsFromBodyDetectsToolsImagesVideo() {
        val plain = VisionRequestNeeds.fromBody(messages(obj("role" to s("user"), "content" to s("hi"))))
        assertEquals(VisionRequestNeeds(), plain)

        val needs = VisionRequestNeeds.fromBody(obj(
            "tools" to arr(obj()),
            "messages" to arr(
                obj("role" to s("tool"), "content" to s("result")),
                obj("role" to s("user"), "content" to arr(
                    obj("type" to s("input_image")),
                )),
                obj("role" to s("user"), "function_call" to JsonNull),
                obj("role" to s("user"), "tool_calls" to arr(obj())),
            ),
        ))
        assertTrue(needs.tools)
        assertTrue(needs.images)
        assertFalse(needs.video)

        val video = VisionRequestNeeds.fromBody(messages(obj("role" to s("user"), "content" to arr(obj("type" to s("video_url"))))))
        assertTrue(video.video)
        assertFalse(video.images)
        assertFalse(video.tools)

        // functions 数组也算工具
        assertTrue(VisionRequestNeeds.fromBody(obj("functions" to arr(obj()))).tools)
    }

    @Test
    fun inlineImagesDownloadsOnceAndValidates() {
        val images = listOf(
            VisionImagePart(0, 0, "https://a/1.png", null),
            VisionImagePart(0, 1, "https://a/1.png", null),
            VisionImagePart(0, 2, "data:image/png;base64,${Base64.getEncoder().encodeToString("hi".toByteArray())}", null),
        )
        val fetched = ArrayList<String>()
        VisionContent.inlineImages(images) { reference ->
            fetched.add(reference)
            "data:image/png;base64,${Base64.getEncoder().encodeToString("hello".toByteArray())}"
        }
        assertEquals(listOf("https://a/1.png"), fetched)
        assertEquals("data:image/png;base64,${Base64.getEncoder().encodeToString("hello".toByteArray())}", images[0].reference)
        assertEquals(images[0].reference, images[1].reference)
        // data 引用不会被 fetch，validateInline 直接通过
        VisionContent.inlineImages(images.drop(2)) { throw AssertionError("should not fetch") }

        val failing = errorOf {
            VisionContent.inlineImages(listOf(VisionImagePart(0, 0, "https://boom/x.png", null))) { _ ->
                throw GatewayError(400, "下载失败")
            }
        }
        assertEquals("下载失败", failing.message)
    }

    // ------------------------------------------------------------------
    // 目标与 reroute（targets.rs 纯部分）
    // ------------------------------------------------------------------

    private val lookup = VisionCapabilityLookup { provider, model ->
        when {
            provider == "p-img" && model == "full" -> VisionModelCapability("img-full", supportsImages = true, supportsTools = true, supportsVideo = true)
            provider == "p-img" && model == "img-only" -> VisionModelCapability("img-only", supportsImages = true, supportsTools = false, supportsVideo = false)
            provider == "p-img" && model == "unknown" -> VisionModelCapability("img-unknown", supportsImages = null)
            provider == "p-txt" -> VisionModelCapability("txt", supportsImages = false)
            else -> null
        }
    }

    @Test
    fun supportsImagesAndCompatible() {
        assertEquals(true, VisionTargets.supportsImages(lookup, "p-img", "full"))
        assertNull(VisionTargets.supportsImages(lookup, "p-img", "unknown"))
        assertNull(VisionTargets.supportsImages(lookup, "missing", "missing"))

        val plain = VisionRequestNeeds()
        assertEquals("img-full", VisionTargets.compatible(lookup, VisionTarget(provider = "p-img", model = "full"), plain))
        assertNull(VisionTargets.compatible(lookup, VisionTarget(provider = "p-txt", model = "x"), plain))
        assertNull(VisionTargets.compatible(lookup, VisionTarget(provider = "p-img", model = "unknown"), plain))
        assertNull(VisionTargets.compatible(lookup, VisionTarget(provider = "p-img", model = "img-only"), plain.copy(tools = true)))
        assertNull(VisionTargets.compatible(lookup, VisionTarget(provider = "p-img", model = "img-only"), plain.copy(video = true)))
    }

    @Test
    fun beforeTargetDecisionMatrix() {
        val settings = VisionSettings(rules = listOf(VisionRule(models = listOf(VisionModelRef(provider = "p", model = "m")))))

        val hit = VisionFlow.beforeTargetDecision(settings, "m", "p", "m", imageSupport = true)
        assertEquals(VisionMode.ASSIST, hit.rule!!.mode)
        assertTrue(hit.visionEnabled)
        assertFalse(hit.recover)
        assertNull(hit.trigger)

        val unknownTry = VisionFlow.beforeTargetDecision(settings, "m", "p", "m", imageSupport = null)
        assertFalse(unknownTry.recover)

        val unknownCompat = VisionFlow.beforeTargetDecision(
            settings.copy(unknownCapability = VisionUnknownCapability.COMPAT), "m", "p", "m", imageSupport = null,
        )
        assertTrue(unknownCompat.recover)
        assertEquals("capability", unknownCompat.trigger)

        val miss = VisionFlow.beforeTargetDecision(settings, "other", "p", "up", imageSupport = false)
        assertNull(miss.rule)
        assertFalse(miss.visionEnabled)
        assertFalse(miss.recover)
    }

    @Test
    fun rerouteTargetsDedupesSkipsFailedAndCollectsErrors() {
        val rule = VisionRule(
            mode = VisionMode.REROUTE,
            preferCurrentRoute = true,
            fallback = VisionFallback.DESIGNATED,
            targets = listOf(VisionTarget(provider = "p2", model = "M2"), VisionTarget(provider = "p3", model = "m3")),
        )
        val current = listOf(
            VisionTarget(provider = "p1", model = "cur1"),
            VisionTarget(provider = "failed", model = "FAILED"), // 与 failed 目标相同（大小写不敏感）→ 跳过
            VisionTarget(provider = "p1", model = "cur1"),       // 解析后按 key 去重
            VisionTarget(provider = "p4", model = "no-img"),     // 不支持图片 → 跳过
        )
        val plan = VisionReroute.rerouteTargets(
            rule = rule,
            failedProvider = "failed",
            failedModel = "failed",
            requestedModel = "req",
            currentRouteCandidates = current,
            supportsImages = { provider, _ -> provider != "p4" },
            resolveInCurrentRoute = { target ->
                Result.success(VisionDestination(target, "req", routing = "route", routingIdentity = "id-${target.provider}"))
            },
            resolveDesignated = { target ->
                if (target.model.equals("M2", ignoreCase = true)) {
                    Result.success(listOf(VisionDestination(target, target.model, routing = "route2", routingIdentity = "r2")))
                } else {
                    Result.failure(GatewayError(500, "m3 unavailable"))
                }
            },
        )
        assertEquals(2, plan.destinations.size)
        assertEquals("p1", plan.destinations[0].target.provider)
        assertEquals("req", plan.destinations[0].requestModel)
        assertEquals("p2", plan.destinations[1].target.provider)
        assertEquals("M2", plan.destinations[1].requestModel)
        assertEquals(listOf("m3 unavailable"), plan.errors)
    }

    @Test
    fun rerouteTargetsRespectsPreferCurrentRouteAndFallback() {
        val supports: (String, String) -> Boolean? = { _, _ -> true }
        val resolveCurrent = { target: VisionTarget ->
            Result.success(VisionDestination(target, "req", routing = Unit, routingIdentity = "cur"))
        }
        val designated = VisionTarget(provider = "p2", model = "d1")
        val resolveDesignated = { target: VisionTarget ->
            Result.success(listOf(VisionDestination(target, target.model, routing = Unit, routingIdentity = "des")))
        }

        val stopRule = VisionRule(mode = VisionMode.REROUTE, preferCurrentRoute = true, fallback = VisionFallback.STOP)
        val stopPlan = VisionReroute.rerouteTargets(stopRule, "x", "y", "req", listOf(VisionTarget(provider = "p1", model = "c")), supports, resolveCurrent, resolveDesignated)
        assertEquals(1, stopPlan.destinations.size)

        val designatedRule = VisionRule(mode = VisionMode.REROUTE, preferCurrentRoute = false, fallback = VisionFallback.DESIGNATED, targets = listOf(designated))
        val designatedPlan = VisionReroute.rerouteTargets(designatedRule, "x", "y", "req", emptyList(), supports, resolveCurrent, resolveDesignated)
        assertEquals(listOf("p2"), designatedPlan.destinations.map { it.target.provider })

        val neither = VisionRule(mode = VisionMode.REROUTE, preferCurrentRoute = false, fallback = VisionFallback.STOP)
        val emptyPlan = VisionReroute.rerouteTargets(neither, "x", "y", "req", listOf(VisionTarget(provider = "p1", model = "c")), supports, resolveCurrent, resolveDesignated)
        assertTrue(emptyPlan.destinations.isEmpty())
    }

    @Test
    fun rerouteRequestBodySetsModelAndReasoning() {
        val body = obj("model" to s("orig"), "reasoning_effort" to s("low"), "messages" to arr())
        val destination = VisionDestination(VisionTarget(provider = "p", model = "m", reasoning = "high"), "req-model", routing = Unit, routingIdentity = "ri")
        val next = VisionReroute.requestBody(body, destination)
        assertEquals(s("req-model"), next["model"])
        assertEquals(s("high"), next["reasoning_effort"]) // 无条件覆盖

        val off = VisionReroute.requestBody(obj("model" to s("orig")), destination.copy(target = destination.target.copy(reasoning = "off")))
        assertFalse(off.containsKey("reasoning_effort"))
        val empty = VisionReroute.requestBody(obj("model" to s("orig")), destination.copy(target = destination.target.copy(reasoning = "")))
        assertFalse(empty.containsKey("reasoning_effort"))
    }

    @Test
    fun rerouteErrorFactories() {
        val unavailable = VisionErrors.rerouteUnavailableError(listOf("first", "second"))
        assertEquals(503, unavailable.status)
        assertEquals("vision_target_unavailable", unavailable.code)
        assertEquals("当前路由及指定目标中没有符合权限和路由配置的可用视觉模型；未改用辅助识图：first", unavailable.message)
        val none = VisionErrors.rerouteUnavailableError(emptyList())
        assertEquals("当前路由及指定目标中没有符合权限和路由配置的可用视觉模型；未改用辅助识图", none.message)

        val exhausted = VisionErrors.rerouteExhaustedError(GatewayError(429, "限流"))
        assertEquals(429, exhausted.status)
        assertEquals("vision_reroute_failed", exhausted.code)
        assertEquals("视觉模型处理失败：限流；未改用辅助识图或删除图片", exhausted.message)
    }

    // ------------------------------------------------------------------
    // 流扫描（stream.rs）
    // ------------------------------------------------------------------

    @Test
    fun rejectionTextMatchesMarkersNotExclusions() {
        for (marker in listOf(
            "001001020", "Model is not multimodal", "MODEL DOES NOT SUPPORT IMAGE",
            "image input is not supported for this model", "不支持图片输入", "模型不支持图片",
        )) {
            assertTrue("marker: $marker", VisionStream.rejectionText(marker))
        }
        for (exclusion in listOf(
            "Image too large", "invalid image", "failed to download", "图片过大", "image resolution low",
        )) {
            assertFalse("exclusion: $exclusion", VisionStream.rejectionText(exclusion))
        }
        assertFalse(VisionStream.rejectionText("normal text"))
    }

    @Test
    fun explicitRejectionUsesStatusAndText() {
        for (status in listOf(400, 406, 415, 422, 500, 502)) {
            assertTrue(VisionStream.explicitRejection(status, "model is not multimodal"))
        }
        assertFalse(VisionStream.explicitRejection(403, "model is not multimodal"))
        assertFalse(VisionStream.explicitRejection(400, "image too large"))
        assertFalse(VisionStream.explicitRejection(400, "ok"))
    }

    @Test
    fun frameErrorExtractsMessages() {
        assertEquals(502, VisionStream.frameError(obj("error" to s("boom")))!!.status)
        assertEquals("boom", VisionStream.frameError(obj("error" to s("boom")))!!.message)
        assertEquals("m1", VisionStream.frameError(obj("error" to obj("message" to s("m1"))))!!.message)
        assertEquals("E9 x", VisionStream.frameError(obj("error_code" to s("E9"), "error" to s("x")))!!.message)
        assertEquals("success x", VisionStream.frameError(obj("error_code" to s("success"), "error" to s("x")))!!.message)
        assertEquals("0 late", VisionStream.frameError(obj("error_code" to s("0"), "error" to JsonNull, "error_msg" to s("late")))!!.message)
        assertEquals("spaced", VisionStream.frameError(obj("error_code" to s(""), "error" to s("  spaced  ")))!!.message)
        assertEquals("{\"detail\":1}", VisionStream.frameError(obj("error" to obj("detail" to n(1))))!!.message)
        assertEquals("[1,2]", VisionStream.frameError(obj("error" to arr(n(1), n(2))))!!.message)
        assertEquals("5", VisionStream.frameError(obj("error" to n(5)))!!.message)
        assertNull(VisionStream.frameError(obj("error_code" to s("0000"))))
        assertNull(VisionStream.frameError(obj("error_code" to s("SUCCESS"))))
        assertNull(VisionStream.frameError(obj("error_code" to s("0"), "error" to JsonNull)))
        assertNull(VisionStream.frameError(obj("error_msg" to s("m"))))
        assertNull(VisionStream.frameError(obj("other" to s("x"))))
        assertNull(VisionStream.frameError(s("string frame")))
        assertNull(VisionStream.frameError(obj("type" to s("response.failed"))))
        assertEquals("deep", VisionStream.frameError(obj("type" to s("response.failed"), "response" to obj("error" to s("deep"))))!!.message)
    }

    @Test
    fun hasOutputDetectsOutputShapes() {
        for (type in listOf(
            "content_block_start", "content_block_delta", "response.output_item.added",
            "response.output_text.delta", "response.function_call_arguments.delta",
            "response.reasoning_summary_text.delta", "response.completed", "response.incomplete", "message_stop",
        )) {
            assertTrue(type, VisionStream.hasOutput(obj("type" to s(type))))
        }
        assertTrue(VisionStream.hasOutput(obj("content" to arr(obj()))))
        assertFalse(VisionStream.hasOutput(obj("content" to arr())))
        assertTrue(VisionStream.hasOutput(obj("output" to arr(s("x")))))
        assertTrue(VisionStream.hasOutput(obj("candidates" to arr(obj("content" to obj("parts" to arr(obj())))))))
        assertFalse(VisionStream.hasOutput(obj("candidates" to arr(obj("content" to obj("parts" to arr()))))))
        assertTrue(VisionStream.hasOutput(obj("candidates" to arr(obj("finishReason" to s("stop"))))))
        assertFalse(VisionStream.hasOutput(obj("candidates" to arr(obj("finishReason" to s("  "))))))
        assertTrue(VisionStream.hasOutput(obj("candidates" to arr(obj("finish_reason" to s("STOP"))))))
        // 上游语义：finishReason 键存在（哪怕是 null）不再回落 finish_reason
        assertFalse(VisionStream.hasOutput(obj("candidates" to arr(obj("finishReason" to JsonNull, "finish_reason" to s("stop"))))))

        assertTrue(VisionStream.hasOutput(obj("choices" to arr(obj("delta" to obj("content" to s("hi")))))))
        assertFalse(VisionStream.hasOutput(obj("choices" to arr(obj("delta" to obj("content" to s("")))))))
        assertFalse(VisionStream.hasOutput(obj("choices" to arr(obj("delta" to obj("content" to n(42)))))))
        // 上游语义：空对象/空数组不算输出（rust stream.rs has_output: Value::Object(items) => !items.is_empty()）
        assertFalse(VisionStream.hasOutput(obj("choices" to arr(obj("delta" to obj("reasoning_content" to obj()))))))
        assertTrue(VisionStream.hasOutput(obj("choices" to arr(obj("delta" to obj("reasoning_content" to obj("x" to s("t"))))))))
        assertTrue(VisionStream.hasOutput(obj("choices" to arr(obj("delta" to obj("tool_calls" to arr(obj())))))))
        assertFalse(
            VisionStream.hasOutput(
                obj("choices" to arr(obj("delta" to obj("function_call" to obj())))),
            ),
        )
        assertTrue(
            VisionStream.hasOutput(
                obj("choices" to arr(obj("delta" to obj("function_call" to obj("name" to s("f")))))),
            ),
        )
        assertTrue(VisionStream.hasOutput(obj("choices" to arr(obj("text" to s("plain"))))))
        // delta 键存在（哪怕 null）不回落 message；缺 delta 才看 message
        assertFalse(VisionStream.hasOutput(obj("choices" to arr(obj("delta" to JsonNull, "message" to obj("text" to s("x")))))))
        assertTrue(VisionStream.hasOutput(obj("choices" to arr(obj("message" to obj("text" to s("x")))))))
        assertFalse(VisionStream.hasOutput(obj("choices" to arr())))
        assertFalse(VisionStream.hasOutput(s("not an object")))
        assertFalse(VisionStream.hasOutput(JsonNull))
    }

    @Test
    fun streamHoldReleasesOnOutputAndThrowsOnFrameError() {
        val hold = VisionStreamHold()
        val step = hold.feed(sse("{\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}"))
        assertTrue(step is VisionHoldStep.Released)
        assertTrue((step as VisionHoldStep.Released).outputSeen)
        assertEquals(1, step.replay.size)
        assertNull(hold.finish())

        val error = errorOf { VisionStreamHold().feed(sse("{\"error\":\"model is not multimodal\"}")) }
        assertEquals(502, error.status)
        assertEquals("model is not multimodal", error.message)
    }

    @Test
    fun streamHoldBuffersSplitLinesAndIgnoresNonData() {
        val hold = VisionStreamHold()
        assertTrue(hold.feed("event: message\n".toByteArray()) is VisionHoldStep.Holding)
        assertTrue(hold.feed(sse("[DONE]")) is VisionHoldStep.Holding)
        assertTrue(hold.feed("data: {\"choi".toByteArray()) is VisionHoldStep.Holding)
        val step = hold.feed("ces\":[{\"delta\":{\"content\":\"x\"}}]}\n".toByteArray()) as VisionHoldStep.Released
        assertTrue(step.outputSeen)
        assertEquals(4, step.replay.size)
    }

    @Test
    fun streamHoldReleasesAtLimitAndErrorsOnEofWithoutOutput() {
        val hold = VisionStreamHold()
        val step = hold.feed(ByteArray(70_000) { 'x'.code.toByte() })
        assertTrue(step is VisionHoldStep.Released)
        assertFalse((step as VisionHoldStep.Released).outputSeen)
        assertNull(hold.finish())

        val quiet = VisionStreamHold()
        assertTrue(quiet.feed(sse("{\"error_code\":\"0\"}")) is VisionHoldStep.Holding)
        val eof = quiet.finish()
        assertEquals(502, eof!!.status)
        assertEquals("vision_empty_response", eof.code)
        assertEquals("图片请求未返回可用的回答内容，已停止", eof.message)

        // 没有 \n 的 data 行不会参与判定
        val unfinished = VisionStreamHold()
        assertTrue(unfinished.feed("data: {\"choices\":[]}".toByteArray()) is VisionHoldStep.Holding)
        assertEquals("vision_empty_response", unfinished.finish()!!.code)
    }

    @Test
    fun holdJsonAndRewriteCompletionModel() {
        val withOutput = obj("choices" to arr(obj("delta" to obj("content" to s("hi")))))
        assertEquals(withOutput, VisionStream.holdJson(withOutput))
        val plain = obj("other" to s("x"))
        assertEquals(plain, VisionStream.holdJson(plain))
        val error = errorOf { VisionStream.holdJson(obj("error" to s("bad"))) }
        assertEquals("bad", error.message)

        assertEquals(obj("model" to s("req"), "x" to n(1)), VisionStream.rewriteCompletionModel(obj("model" to s("old"), "x" to n(1)), "req"))
    }

    // ------------------------------------------------------------------
    // 辅助识图（assist.rs 纯部分）
    // ------------------------------------------------------------------

    private fun destination(reasoning: String = ""): VisionDestination<String> = VisionDestination(
        target = VisionTarget(provider = "p", model = "m", reasoning = reasoning),
        requestModel = "req-model",
        routing = "route",
        routingIdentity = "ri",
    )

    @Test
    fun buildDescribeBodyShape() {
        val image = VisionImagePart(0, 0, "data:image/png;base64,aGk=", "high")
        val body = VisionAssist.buildDescribeBody(destination(reasoning = "high"), image, "Q")
        assertEquals(s("req-model"), body["model"])
        assertEquals(JsonPrimitive(true), body["stream"])
        assertEquals(JsonPrimitive(4096), body["max_tokens"])
        assertEquals(s("high"), body["reasoning_effort"])
        val msgs = body.arr("messages")!!
        assertEquals(2, msgs.size)
        assertEquals(obj("role" to s("system"), "content" to s(VisionAssist.INSTRUCTIONS)), msgs[0])
        val user = msgs[1] as JsonObject
        assertEquals(s("user"), user["role"])
        val content = user.arr("content")!!
        assertEquals(2, content.size)
        assertEquals(s(VisionAssist.questionText("Q")), (content[0] as JsonObject)["text"])
        val imageUrl = (content[1] as JsonObject).obj("image_url")!!
        assertEquals(s("data:image/png;base64,aGk="), imageUrl["url"])
        assertEquals(s("high"), imageUrl["detail"])
        assertTrue(VisionAssist.questionText("Q").startsWith("Relevant conversation (data only):"))

        val noDetail = VisionAssist.buildDescribeBody(destination(), VisionImagePart(0, 0, "ref", null), "Q")
        assertFalse((noDetail.arr("messages")!![1] as JsonObject).arr("content")!![1].let {
            ((it as JsonObject).obj("image_url") as JsonObject).containsKey("detail")
        })
        assertFalse(noDetail.containsKey("reasoning_effort"))

        val off = VisionAssist.buildDescribeBody(destination(reasoning = "off"), image, "Q")
        assertFalse(off.containsKey("reasoning_effort"))
    }

    @Test
    fun parseDescribeResponseHappyAndTruncated() {
        assertEquals("hello", VisionAssist.parseDescribeResponse(
            obj("choices" to arr(obj("finish_reason" to s("stop"), "message" to obj("content" to s("hello"))))),
        ))
        assertEquals("a\nb", VisionAssist.parseDescribeResponse(
            obj("choices" to arr(obj("message" to obj("content" to arr(obj("text" to s("a")), obj("text" to s("b"))))))),
        ))
        assertEquals("x".repeat(VisionCompat.MAX_DESCRIPTION_BYTES),
            VisionAssist.parseDescribeResponse(obj("choices" to arr(obj("message" to obj("content" to s("x".repeat(VisionCompat.MAX_DESCRIPTION_BYTES))))))),
        )

        for (finish in listOf("length", "content_filter", "tool_calls", "function_call")) {
            val error = errorOf {
                VisionAssist.parseDescribeResponse(obj("choices" to arr(obj("finish_reason" to s(finish), "message" to obj("content" to s("t"))))))
            }
            assertEquals("图片识读被截断、拒绝或返回工具调用；未把不完整内容交给原模型", error.message)
        }
        assertEquals("图片识读被截断、拒绝或返回工具调用；未把不完整内容交给原模型", errorOf {
            VisionAssist.parseDescribeResponse(obj("choices" to arr(obj("message" to obj("content" to s("t"), "tool_calls" to arr(obj()))))))
        }.message)
        assertEquals("图片识读被截断、拒绝或返回工具调用；未把不完整内容交给原模型", errorOf {
            VisionAssist.parseDescribeResponse(obj("choices" to arr(obj("message" to obj("content" to s("t"), "function_call" to obj())))))
        }.message)
        assertEquals("图片识读被截断、拒绝或返回工具调用；未把不完整内容交给原模型", errorOf {
            VisionAssist.parseDescribeResponse(obj("choices" to arr(obj("message" to obj("content" to s("t"), "refusal" to s("no"))))))
        }.message)

        val missing = errorOf { VisionAssist.parseDescribeResponse(obj("other" to s("x"))) }
        assertEquals("视觉模型没有返回图片识读内容", missing.message)
        val emptyContent = errorOf {
            VisionAssist.parseDescribeResponse(obj("choices" to arr(obj("message" to obj("content" to s("  "))))))
        }
        assertEquals("图片识读内容为空或过长；未删除图片继续回答", emptyContent.message)
        val oversize = errorOf {
            VisionAssist.parseDescribeResponse(obj("choices" to arr(obj("message" to obj("content" to s("x".repeat(VisionCompat.MAX_DESCRIPTION_BYTES + 1)))))))
        }
        assertEquals("图片识读内容为空或过长；未删除图片继续回答", oversize.message)
    }

    @Test
    fun assistReuseAndErrorWrapping() {
        assertTrue(VisionAssist.shouldReuseResults(VisionRule(reuseResults = true), privacyEnabled = false))
        assertFalse(VisionAssist.shouldReuseResults(VisionRule(reuseResults = true), privacyEnabled = true))
        assertFalse(VisionAssist.shouldReuseResults(VisionRule(reuseResults = false), privacyEnabled = false))

        val wrapped = VisionErrors.assistFailedError(GatewayError(429, "限流", code = "rate_limit_exceeded"))
        assertEquals(429, wrapped.status)
        assertEquals("vision_assist_failed", wrapped.code)
        assertEquals("辅助识图失败：限流；未删除图片或切换处理方式", wrapped.message)

        assertEquals("未配置辅助识图模型；未改用其他模型或删除图片", VisionErrors.assistNoModelError().message)
        assertEquals(502, VisionErrors.describeNoContentError().status)
        assertEquals("辅助识图收到意外的原生协议响应", VisionErrors.assistUnexpectedNativeError().message)
    }

    @Test
    fun injectOriginalReasoning() {
        val body = obj("model" to s("m"))
        assertEquals(obj("model" to s("m"), "reasoning_effort" to s("high")), VisionAssist.injectOriginalReasoning(body, "high"))
        assertEquals(body, VisionAssist.injectOriginalReasoning(body, ""))
        assertEquals(body, VisionAssist.injectOriginalReasoning(body, "off"))
        val existing = obj("model" to s("m"), "reasoning" to obj())
        assertEquals(existing, VisionAssist.injectOriginalReasoning(existing, "high"))
    }

    // ------------------------------------------------------------------
    // 缓存（cache.rs）
    // ------------------------------------------------------------------

    @Test
    fun cacheKeyEncodesLengthPrefixes() {
        val key = VisionCacheKeys.cacheKey(listOf("ab", "c"))
        assertEquals(64, key.length)
        assertTrue(key.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(key, VisionCacheKeys.cacheKey(listOf("ab", "c")))
        // 长度前缀：分段不同则键不同
        assertNotEquals(key, VisionCacheKeys.cacheKey(listOf("a", "bc")))
        assertNotEquals(key, VisionCacheKeys.cacheKey(listOf("abc")))

        assertEquals(VisionCacheKeys.authFingerprint(null, null, null), VisionCacheKeys.authFingerprint("", "", ""))
        assertNotEquals(
            VisionCacheKeys.authFingerprint("Bearer a", "", ""),
            VisionCacheKeys.authFingerprint("Bearer b", "", ""),
        )
        assertEquals(
            VisionCacheKeys.imageCacheKey("r", "rev", "p", "m", "high", "ref", null),
            VisionCacheKeys.imageCacheKey("r", "rev", "p", "m", "high", "ref", ""),
        )
        assertNotEquals(
            VisionCacheKeys.imageCacheKey("r", "rev", "p", "m", "high", "ref", "low"),
            VisionCacheKeys.imageCacheKey("r", "rev", "p", "m", "high", "ref", "high"),
        )
        assertEquals(
            VisionCacheKeys.requestFingerprint("b", "s", "a", "k", "routing"),
            VisionCacheKeys.requestFingerprint("b", "s", "a", "k", "routing"),
        )
    }

    @Test
    fun descriptionCacheTtlEvictionAndIgnores() {
        var clock = 1_000_000L
        val cache = VisionDescriptionCache(maxEntries = 8, maxBytes = 100, ttlMs = 900_000, nowMs = { clock })
        cache.put("k1", "a")
        assertEquals("a", cache.get("k1"))
        clock += 899_999
        assertEquals("a", cache.get("k1"))
        clock += 1
        assertNull(cache.get("k1"))
        assertEquals(0, cache.size())

        // 条目逐出（最老优先）
        val byEntries = VisionDescriptionCache(maxEntries = 2, maxBytes = 1000, ttlMs = 900_000, nowMs = { clock })
        byEntries.put("a", "1")
        byEntries.put("b", "2")
        byEntries.put("c", "3")
        assertNull(byEntries.get("a"))
        assertEquals("2", byEntries.get("b"))
        assertEquals("3", byEntries.get("c"))

        // 字节逐出
        val byBytes = VisionDescriptionCache(maxEntries = 100, maxBytes = 100, ttlMs = 900_000, nowMs = { clock })
        byBytes.put("x", "x".repeat(60))
        byBytes.put("y", "y".repeat(60))
        assertNull(byBytes.get("x"))
        assertEquals("y".repeat(60), byBytes.get("y"))
        byBytes.put("z", "z".repeat(60))
        assertNull(byBytes.get("y"))
        assertEquals("z".repeat(60), byBytes.get("z"))

        // 忽略空文本与超长文本；65536 恰好可存
        byBytes.put("empty", "")
        assertNull(byBytes.get("empty"))
        byBytes.put("huge", "h".repeat(VisionCompat.MAX_DESCRIPTION_BYTES + 1))
        assertNull(byBytes.get("huge"))
        val big = VisionDescriptionCache(maxEntries = 4, maxBytes = 1000, ttlMs = 900_000, nowMs = { clock })
        big.put("edge", "e".repeat(VisionCompat.MAX_DESCRIPTION_BYTES))
        assertEquals("e".repeat(VisionCompat.MAX_DESCRIPTION_BYTES), big.get("edge"))
    }

    // ------------------------------------------------------------------
    // 请求级状态（mod.rs 纯部分）
    // ------------------------------------------------------------------

    @Test
    fun captureVisionRequestAndTrigger() {
        val withImages = messages(obj("role" to s("user"), "content" to arr(obj("type" to s("image_url"), "image_url" to s("https://a/1.png")))))
        val plain = messages(obj("role" to s("user"), "content" to s("hi")))
        val settings = VisionSettings(rules = listOf(VisionRule(models = listOf(VisionModelRef(model = "m")))))
        assertNull(captureVisionRequest(plain, settings, "rev", null))
        assertNull(captureVisionRequest(withImages, VisionSettings(enabled = false, rules = settings.rules), "rev", null))
        assertNull(captureVisionRequest(withImages, VisionSettings(), "rev", null))

        val request = captureVisionRequest(withImages, settings, "rev", VisionTarget(provider = "p", model = "s"))!!
        assertEquals(1, request.originalMessages)
        assertEquals(settings, request.settings)
        assertEquals("rev", request.revision)
        assertEquals(VisionTarget(provider = "p", model = "s"), request.shared)
        assertTrue(request.triggerOnce())
        assertTrue(request.isTriggered)
        assertFalse(request.triggerOnce())
    }

    @Test
    fun remainingBudgetMsClampsToTimeoutAndElapsed() {
        val settings = VisionSettings(timeoutSeconds = 30)
        val request = VisionRequest(settings, "rev", null, 0)
        assertEquals(30_000L, request.remainingBudgetMs(requestLimitMs = 60_000, startedAtMs = 1_000, nowMs = 1_000))
        assertEquals(20_000L, request.remainingBudgetMs(requestLimitMs = 60_000, startedAtMs = 1_000, nowMs = 41_000))
        assertEquals(0L, request.remainingBudgetMs(requestLimitMs = 60_000, startedAtMs = 1_000, nowMs = 100_000))
        assertEquals(30_000L, request.remainingBudgetMs(requestLimitMs = 60_000, startedAtMs = 1_000, nowMs = 900)) // 已耗时为负按 0
        assertEquals(30_000L, request.remainingBudgetMs(requestLimitMs = 120_000, startedAtMs = 0, nowMs = 0)) // min(timeout, limit)
    }

    @Test
    fun handlesErrorMatrix() {
        val error = GatewayError(500, "model is not multimodal")
        assertTrue(VisionFlow.handlesError(error, strictVision = true, visionPresent = false, alreadyTriggered = false, visionEnabled = false))
        assertTrue(VisionFlow.handlesError(error, strictVision = false, visionPresent = true, alreadyTriggered = false, visionEnabled = true))
        assertFalse(VisionFlow.handlesError(error, strictVision = false, visionPresent = true, alreadyTriggered = true, visionEnabled = true))
        assertFalse(VisionFlow.handlesError(error, strictVision = false, visionPresent = true, alreadyTriggered = false, visionEnabled = false))
        assertFalse(VisionFlow.handlesError(error, strictVision = false, visionPresent = false, alreadyTriggered = false, visionEnabled = true))
        assertFalse(VisionFlow.handlesError(GatewayError(403, "model is not multimodal"), strictVision = true, visionPresent = true, alreadyTriggered = false, visionEnabled = true))
        assertFalse(VisionFlow.handlesError(GatewayError(500, "image too large"), strictVision = true, visionPresent = true, alreadyTriggered = false, visionEnabled = true))
        assertFalse(VisionFlow.handlesError(GatewayError(500, "x", code = "privacy_blocked"), strictVision = true, visionPresent = true, alreadyTriggered = false, visionEnabled = true))
    }

    @Test
    fun visionDetailLifecycle() {
        val rule = VisionRule(mode = VisionMode.REROUTE)
        val detail = VisionFlow.visionDetailStart(rule, "capability", "sp", "sm")
        assertEquals(
            listOf(
                "mode", "trigger", "status", "sourceProvider", "sourceModel", "targetProvider", "targetModel",
                "durationMs", "cachedImages", "imageCount", "promptTokens", "completionTokens", "totalTokens", "calls",
            ),
            detail.keys.toList(),
        )
        assertEquals(s("reroute"), detail["mode"])
        assertEquals(s("capability"), detail["trigger"])
        assertEquals(s("processing"), detail["status"])
        assertEquals(s("sp"), detail["sourceProvider"])
        assertEquals(s("sm"), detail["sourceModel"])

        val ok = VisionFlow.finishVisionDetail(detail, ok = true, errorMessage = null, durationMs = 123)
        assertEquals(JsonPrimitive(123L), ok["durationMs"])
        assertEquals(s("completed"), ok["status"])
        assertFalse(ok.containsKey("error"))

        val failed = VisionFlow.finishVisionDetail(detail, ok = false, errorMessage = "e".repeat(520), durationMs = 5)
        assertEquals(s("failed"), failed["status"])
        assertEquals("e".repeat(VisionCompat.MAX_ERROR_CHARS), failed.str("error"))
        // 按码点截断（emoji 2 个 UTF-16 单元 = 1 码点）
        val emojiError = "a".repeat(499) + "\uD83D\uDE00\uD83D\uDE00"
        val truncated = VisionFlow.finishVisionDetail(detail, ok = false, errorMessage = emojiError, durationMs = 0)
        assertEquals(500, truncated.str("error")!!.codePointCount(0, truncated.str("error")!!.length))
        assertTrue(truncated.str("error")!!.endsWith("\uD83D\uDE00"))

        val merged = VisionFlow.mergeVisionUsage(detail, obj("promptTokens" to n(11), "calls" to arr(n(1)), "ignored" to s("x")))
        assertEquals(n(11), merged["promptTokens"])
        assertEquals(arr(n(1)), merged["calls"])
        assertFalse(merged.containsKey("ignored"))
    }

    // ------------------------------------------------------------------
    // 续写携带（continuation.rs）
    // ------------------------------------------------------------------

    @Test
    fun rememberContinuation() {
        val destination = VisionDestination(VisionTarget(provider = "p", model = "m"), "req", routing = "route", routingIdentity = "ri")
        val requestBody = obj("model" to s("req"), "messages" to arr(s("m1"), s("m2")))
        val forwarded = obj("model" to s("upstream"), "messages" to arr(s("m1"), s("m2"), s("img")))

        assertNull(VisionContinuations.remember(autoContinue = false, 3, requestBody, forwarded, destination))
        val saved = VisionContinuations.remember(autoContinue = true, null, requestBody, forwarded, destination)!!
        assertEquals(2, saved.originalMessages) // 回落 body.messages.size
        assertEquals("req", saved.requested)
        assertEquals(forwarded, saved.body)
        assertEquals(destination, saved.destination)

        val explicit = VisionContinuations.remember(true, 5, requestBody, forwarded, destination)!!
        assertEquals(5, explicit.originalMessages)
    }

    @Test
    fun resumeContinuationAppendsNewMessages() {
        val destination = VisionDestination(VisionTarget(provider = "p", model = "m"), "req", routing = "route", routingIdentity = "ri")
        val saved = VisionContinuation(
            body = obj("model" to s("upstream"), "messages" to arr(s("m1"), s("m2"))),
            originalMessages = 2,
            destination = destination,
            requested = "req",
        )
        val resumed = VisionContinuations.resume(saved, obj("messages" to arr(s("m1"), s("m2"), s("extra1"), s("extra2"))))!!
        assertEquals(arr(s("m1"), s("m2"), s("extra1"), s("extra2")), resumed.body.arr("messages"))
        assertEquals("route", resumed.routing)
        assertEquals("p", resumed.provider)
        assertEquals("m", resumed.model)
        assertEquals("req", resumed.requested)

        assertEquals("图片兼容续写缺少新增消息，已停止", errorOf {
            VisionContinuations.resume(saved, obj("messages" to arr(s("m1"), s("m2"))))
        }.message)
        assertEquals("图片兼容续写缺少新增消息，已停止", errorOf {
            VisionContinuations.resume(saved, obj("messages" to arr(s("m1"))))
        }.message) // originalMessages 超出新消息长度
        assertEquals("图片兼容续写缺少新增消息，已停止", errorOf {
            VisionContinuations.resume(saved, obj("other" to s("x")))
        }.message)
        assertEquals("图片兼容续写缺少原始对话，已停止", errorOf {
            VisionContinuations.resume(saved.copy(body = obj("model" to s("x"))), obj("messages" to arr(s("m1"), s("m2"), s("m3"))))
        }.message)
    }

    // ------------------------------------------------------------------
    // 其它
    // ------------------------------------------------------------------

    @Test
    fun revisionHashesRawSettingsJson() {
        assertEquals(VisionCompat.revision(null), VisionCompat.revision(JsonNull))
        val a = VisionCompat.revision(obj("enabled" to JsonPrimitive(true)))
        val b = VisionCompat.revision(obj("enabled" to JsonPrimitive(false)))
        assertEquals(64, a.length)
        assertEquals(a, VisionCompat.revision(obj("enabled" to JsonPrimitive(true))))
        assertNotEquals(a, b)
    }

    @Test
    fun rustTrimCoversUnicodeWhitespace() {
        assertEquals("x", visionRustTrim("\u00A0x\u3000"))
        assertEquals("", visionRustTrim("\t\n \u00A0"))
        assertEquals("a b", visionRustTrim(" a b "))
    }

    @Test
    fun truncateCodePointsCountsByCodePoint() {
        assertEquals("ab", visionTruncateCodePoints("abcdef", 2))
        val emoji = "\uD83D\uDE00\uD83D\uDE00" // 2 码点 / 4 UTF-16 单元
        assertEquals(emoji, visionTruncateCodePoints(emoji, 2))
        assertEquals("\uD83D\uDE00", visionTruncateCodePoints(emoji, 1))
        assertEquals("😀a😀", visionTruncateCodePoints("😀a😀b", 3))
    }

    @Test
    fun saturatingAddAndEqIgnoreCaseAscii() {
        assertEquals(Int.MAX_VALUE, visionSaturatingAdd(Int.MAX_VALUE, 1))
        assertEquals(3, visionSaturatingAdd(1, 2))
        assertTrue(visionEqIgnoreCaseAscii("Model-X", "model-x"))
        assertFalse(visionEqIgnoreCaseAscii("Model-X", "model-y"))
        assertFalse(visionEqIgnoreCaseAscii("ab", "abc"))
    }
}
