package com.agent2api.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SmsLoginChallenge] 的纯 JVM 单测（JDK17 + Kotlin 2.1.0 + JUnit4；无 Android / Gradle 依赖）。
 *
 * 用例逐条对应上游 v3.7.8 `core/login/` 的短信登录策略（行号见 `SmsLoginChallenge.kt` 的文件注释）：
 *  - 1–5：`SmsConfig.validate` 的范围、区号、初始人机验证三段校验；
 *  - 6–7：手机号 / 验证码归一化（UTF-8 字节长度语义）；
 *  - 8–13：11 种人机验证的 `validate` / `check` / `kindName` / `supportsInitial` / 能力映射；
 *  - 14–23：发送限制表（冷却、5 次尝试、15 分钟窗口、4096 条目、challengeReady 只释放自己的预约）；
 *  - 24–31：会话状态机（send / sendAccepted / sendCaptcha / sendRejected / verify / verifyCaptcha /
 *    changePhone / snapshot / deadline / cancel）；
 *  - 32–33：输入长度守卫与 UTF-8/码点计数、自包含 SHA-256 的已知向量。
 * 顶层辅助函数统一 `sms` 前缀，避免与同包其它测试文件的顶层声明冲突。
 */
class SmsLoginChallengeTest {

    // ------------------------------------------------------------------
    // 1. 声明校验：上游基础配置应当被接受
    // ------------------------------------------------------------------

    @Test
    fun smsConfigAcceptsUpstreamBaseConfig() {
        val config = smsBaseConfig()
        val validated = config.validate()
        assertTrue(validated.isSuccess)
        assertEquals(config, validated.getOrNull())

        assertEquals(1, SMS_MIN_PHONE_LENGTH)
        assertEquals(32, SMS_MAX_PHONE_LENGTH)
        assertEquals(1L, SMS_MIN_RESEND_SECONDS)
        assertEquals(3600L, SMS_MAX_RESEND_SECONDS)
        assertEquals(30L, SMS_MIN_EXPIRES_SECONDS)
        assertEquals(900L, SMS_MAX_EXPIRES_SECONDS)
        assertEquals(5, SMS_MAX_VERIFY_ATTEMPTS)
        assertEquals(300_000L, SMS_LOGIN_TIMEOUT_MS)
        assertEquals(900_000L, SMS_LIMITS_WINDOW_MS)
        assertEquals(4096, SMS_LIMITS_MAX_ENTRIES)
        assertEquals("bb7f810ecc9f6d21dcf72bcae120c8c5", ALICOM4_CODAR_CAPTCHA_ID)
    }

    // ------------------------------------------------------------------
    // 2. 声明校验：越界字段一律 502
    // ------------------------------------------------------------------

    @Test
    fun smsConfigRejectsOutOfRangeBounds() {
        val label = "插件返回的短信登录声明无效"
        assertSmsFailure(smsBaseConfig().copy(phoneMinLength = 0).validate(), 502, label)
        assertSmsFailure(smsBaseConfig().copy(phoneMinLength = 33).validate(), 502, label)
        assertSmsFailure(smsBaseConfig().copy(phoneMaxLength = 33).validate(), 502, label)
        assertSmsFailure(smsBaseConfig().copy(phoneMaxLength = 10).validate(), 502, label)
        assertSmsFailure(smsBaseConfig().copy(codeMinLength = 0).validate(), 502, label)
        assertSmsFailure(smsBaseConfig().copy(codeMaxLength = 17).validate(), 502, label)
        assertSmsFailure(smsBaseConfig().copy(codeMaxLength = 3).validate(), 502, label)
        assertSmsFailure(smsBaseConfig().copy(resendAfterSeconds = 0).validate(), 502, label)
        assertSmsFailure(smsBaseConfig().copy(resendAfterSeconds = 3601).validate(), 502, label)
        assertSmsFailure(smsBaseConfig().copy(expiresAfterSeconds = 29).validate(), 502, label)
        assertSmsFailure(smsBaseConfig().copy(expiresAfterSeconds = 901).validate(), 502, label)
        assertSmsFailure(smsBaseConfig().copy(phoneLabel = "   ").validate(), 502, label)
        assertSmsFailure(smsBaseConfig().copy(phoneLabel = "手机号\u0000").validate(), 502, label)
        assertSmsFailure(smsBaseConfig().copy(phonePlaceholder = "x".repeat(257)).validate(), 502, label)
        val tooMany = (0..256).map { SmsCountryCode(it.toString(), "区号") }
        assertSmsFailure(smsBaseConfig().copy(countryCodes = tooMany).validate(), 502, label)

        // 边界值本身可接受
        assertTrue(smsBaseConfig().copy(resendAfterSeconds = 3600).validate().isSuccess)
        assertTrue(smsBaseConfig().copy(expiresAfterSeconds = 30).validate().isSuccess)
        assertTrue(smsBaseConfig().copy(expiresAfterSeconds = 900).validate().isSuccess)
    }

    // ------------------------------------------------------------------
    // 3. 声明校验：长度按 UTF-8 字节数（Rust `len()`），不是字符数
    // ------------------------------------------------------------------

    @Test
    fun smsConfigMeasuresLengthsInUtf8Bytes() {
        // 85 个汉字 = 255 字节，能过 256 字节上限；90 个 = 270 字节，超限。
        assertTrue(smsBaseConfig().copy(phoneLabel = "手".repeat(85)).validate().isSuccess)
        assertSmsFailure(
            smsBaseConfig().copy(phoneLabel = "手".repeat(90)).validate(),
            502,
            "插件返回的短信登录声明无效",
        )
        // 区号 label 上限 128 字节：42 个汉字 = 126 字节通过，43 个 = 129 字节失败。
        val ok = SmsCountryCode("86", "区".repeat(42))
        assertTrue(smsBaseConfig().copy(countryCodes = listOf(ok)).validate().isSuccess)
        val tooLong = SmsCountryCode("86", "区".repeat(43))
        assertSmsFailure(
            smsBaseConfig().copy(countryCodes = listOf(tooLong)).validate(),
            502,
            "插件返回的手机区号声明无效",
        )
        // 手机号长度同样按字节：11 位数字 = 11 字节
        assertEquals(11, smsUtf8Length("13800000000"))
        assertEquals(9, smsUtf8Length("手机号"))
        assertEquals(3, smsCodePointCount("手机号"))
    }

    // ------------------------------------------------------------------
    // 4. 声明校验：区号声明
    // ------------------------------------------------------------------

    @Test
    fun smsConfigRejectsInvalidCountryCodes() {
        val message = "插件返回的手机区号声明无效"
        assertSmsFailure(
            smsBaseConfig().copy(countryCodes = listOf(SmsCountryCode("86", "中国大陆"), SmsCountryCode("86", "重复")))
                .validate(),
            502,
            message,
        )
        assertSmsFailure(
            smsBaseConfig().copy(countryCodes = listOf(SmsCountryCode("8a", "x"))).validate(),
            502,
            message,
        )
        assertSmsFailure(
            smsBaseConfig().copy(countryCodes = listOf(SmsCountryCode("", "x"))).validate(),
            502,
            message,
        )
        assertSmsFailure(
            smsBaseConfig().copy(countryCodes = listOf(SmsCountryCode("1234567", "x"))).validate(),
            502,
            message,
        )
        assertSmsFailure(
            smsBaseConfig().copy(countryCodes = listOf(SmsCountryCode("86", " "))).validate(),
            502,
            message,
        )
        assertTrue(
            smsBaseConfig().copy(countryCodes = listOf(SmsCountryCode("86", "中国大陆"), SmsCountryCode("1", "美国")))
                .validate()
                .isSuccess,
        )
    }

    // ------------------------------------------------------------------
    // 5. 初始人机验证：只允许 supports_initial 且 validate 通过的引擎
    // ------------------------------------------------------------------

    @Test
    fun smsConfigAcceptsAlicom4AndAliyunInitialChallenges() {
        assertTrue(smsBaseConfig(SmsChallenge.Alicom4(ALICOM4_CODAR_CAPTCHA_ID)).validate().isSuccess)
        assertTrue(smsBaseConfig(SmsChallenge.Alicom4("custom_captcha_id-01")).validate().isSuccess)
        assertSmsFailure(
            smsBaseConfig(SmsChallenge.Alicom4("invalid id!")).validate(),
            502,
            "插件返回的人机验证信息无效",
        )
        val aliyun = SmsChallenge.Aliyun(protocol = "v3", prefix = "abc123", sceneId = "scene_01", region = "cn")
        assertTrue(smsBaseConfig(aliyun).validate().isSuccess)
        assertSmsFailure(
            smsBaseConfig(SmsChallenge.External("https://example.com")).validate(),
            502,
            "插件返回的短信初始人机验证不支持",
        )
        assertSmsFailure(
            smsBaseConfig(SmsChallenge.Geetest(gt = "gt1", challenge = "abc")).validate(),
            502,
            "插件返回的短信初始人机验证不支持",
        )
        assertTrue(smsBaseConfig(SmsChallenge.Turnstile("0x4AAAAAAA_site_key")).validate().isSuccess)
    }

    // ------------------------------------------------------------------
    // 6. 手机号归一化（`sms_contract.rs:62-75`）
    // ------------------------------------------------------------------

    @Test
    fun smsConfigNormalizesPhone() {
        val config = smsBaseConfig()
        assertEquals("13800000000", config.phone("  13800000000 ", "86").getOrNull())
        assertSmsFailure(config.phone("1380000000", "86"), 400, "请填写正确的手机号")
        assertSmsFailure(config.phone("13800000000", "86 "), 400, "请选择有效的手机区号")
        assertSmsFailure(config.phone("1380000000a", "86"), 400, "请填写正确的手机号")
        assertSmsFailure(config.phone("13800000000", "1"), 400, "请选择有效的手机区号")

        // 声明里没有区号时，请求也不能带区号（上游 `country_codes.is_empty() && !country.is_empty()`）
        val noCountry = smsBaseConfig().copy(countryCodes = emptyList())
        assertEquals("13800000000", noCountry.phone("13800000000", "").getOrNull())
        assertSmsFailure(noCountry.phone("13800000000", "86"), 400, "请选择有效的手机区号")
    }

    // ------------------------------------------------------------------
    // 7. 验证码归一化（`sms_contract.rs:77-85`）
    // ------------------------------------------------------------------

    @Test
    fun smsConfigNormalizesCode() {
        val config = smsBaseConfig()
        assertEquals("1234", config.code(" 1234 ").getOrNull())
        assertSmsFailure(config.code("123"), 400, "请填写正确的验证码")
        assertSmsFailure(config.code("123456789"), 400, "请填写正确的验证码")
        assertSmsFailure(config.code("12a4"), 400, "请填写正确的验证码")
        assertSmsFailure(config.code(""), 400, "请填写正确的验证码")
    }

    // ------------------------------------------------------------------
    // 8. alicom4 应答必须是严格 4 字段对象（上游同名单测）
    // ------------------------------------------------------------------

    @Test
    fun alicom4ChallengeChecksExactFields() {
        val challenge = SmsChallenge.Alicom4(ALICOM4_CODAR_CAPTCHA_ID)
        assertTrue(
            challenge.check(
                SmsCaptchaReply.Fields(
                    "lot_number" to "a",
                    "captcha_output" to "b",
                    "pass_token" to "c",
                    "gen_time" to "1700000000",
                ),
            ).isSuccess,
        )
        assertSmsFailure(challenge.check(SmsCaptchaReply.Null), 400, "请完成当前步骤的人机验证")
        assertSmsFailure(challenge.check(SmsCaptchaReply.NotAnObject), 400, "请完成当前步骤的人机验证")
        assertSmsFailure(
            challenge.check(
                SmsCaptchaReply.Fields(
                    "lot_number" to "a",
                    "captcha_output" to "b",
                    "pass_token" to "c",
                    "gen_time" to "1700000000",
                    "extra" to "x",
                ),
            ),
            400,
            "请完成当前步骤的人机验证",
        )
        assertSmsFailure(
            challenge.check(
                SmsCaptchaReply.Fields(
                    "lot_number" to "a",
                    "captcha_output" to "b",
                    "pass_token" to "c",
                ),
            ),
            400,
            "请完成当前步骤的人机验证",
        )
        assertSmsFailure(
            challenge.check(
                SmsCaptchaReply.Fields(
                    "lot_number" to "a",
                    "captcha_output" to "b",
                    "pass_token" to "c",
                    "gen_time" to 1700000000,
                ),
            ),
            400,
            "请完成当前步骤的人机验证",
        )
        // 8192 字节上限
        assertSmsFailure(
            challenge.check(
                SmsCaptchaReply.Fields(
                    "lot_number" to "a",
                    "captcha_output" to "b",
                    "pass_token" to "x".repeat(8193),
                    "gen_time" to "1",
                ),
            ),
            400,
            "请完成当前步骤的人机验证",
        )
        // Alice4 的每个字段都不允许控制字符
        assertSmsFailure(
            challenge.check(
                SmsCaptchaReply.Fields(
                    "lot_number" to "a\n",
                    "captcha_output" to "b",
                    "pass_token" to "c",
                    "gen_time" to "1",
                ),
            ),
            400,
            "请完成当前步骤的人机验证",
        )
    }

    // ------------------------------------------------------------------
    // 9. 各引擎声明校验通过 + kindName / supportsInitial
    // ------------------------------------------------------------------

    @Test
    fun challengeValidateAcceptsAllEngines() {
        val tcaptcha = SmsChallenge.Tcaptcha(appId = "190012345", aidEncrypted = "enc_payload_01", region = "global")
        val geetest4 = SmsChallenge.Geetest4(captchaId = "gt4_id_01", riskType = "slide")
        val yidun = SmsChallenge.Yidun(captchaId = "yd_id_01", mode = "popup")
        val dingxiang = SmsChallenge.Dingxiang(appId = "dx_app_01", style = "popup")
        val turnstile = SmsChallenge.Turnstile(siteKey = "0x4AAAAAAA_site_key", action = "sms_login", cData = "sess_01")
        val recaptcha = SmsChallenge.Recaptcha(siteKey = "6Lc_site_key", mirror = "recaptcha.net", size = "normal")
        val hcaptcha = SmsChallenge.Hcaptcha(siteKey = "10000000-ffff-ffff-ffff-000000000001", size = "compact")
        val aliyun = SmsChallenge.Aliyun(protocol = "v2", prefix = "abc123", sceneId = "scene_01", region = "cn")
        val alicom4 = SmsChallenge.Alicom4(ALICOM4_CODAR_CAPTCHA_ID)
        val geetest = SmsChallenge.Geetest(gt = "gt1", challenge = "abc")
        val external = SmsChallenge.External("https://example.com/login")

        for (challenge in listOf(tcaptcha, geetest4, yidun, dingxiang, turnstile, recaptcha, hcaptcha, aliyun, alicom4)) {
            assertTrue("${challenge.kindName} 应当通过声明校验", challenge.validate().isSuccess)
            assertTrue("${challenge.kindName} 应当可作为初始验证", challenge.supportsInitial)
        }
        assertTrue(geetest.validate().isSuccess)
        assertFalse(geetest.supportsInitial)
        assertTrue(external.validate().isSuccess)
        assertFalse(external.supportsInitial)

        assertEquals("geetest", geetest.kindName)
        assertEquals("alicom4", alicom4.kindName)
        assertEquals("aliyun", aliyun.kindName)
        assertEquals("tcaptcha", tcaptcha.kindName)
        assertEquals("geetest4", geetest4.kindName)
        assertEquals("yidun", yidun.kindName)
        assertEquals("dingxiang", dingxiang.kindName)
        assertEquals("turnstile", turnstile.kindName)
        assertEquals("recaptcha", recaptcha.kindName)
        assertEquals("hcaptcha", hcaptcha.kindName)
        assertEquals("external", external.kindName)
    }

    // ------------------------------------------------------------------
    // 10. 各引擎声明校验的拒绝路径
    // ------------------------------------------------------------------

    @Test
    fun challengeValidateRejectsInvalidConfigs() {
        val message = "插件返回的人机验证信息无效"
        val bad = listOf(
            SmsChallenge.Tcaptcha(appId = "bad id!"),
            SmsChallenge.Tcaptcha(appId = "190012345", region = "us"),
            SmsChallenge.Tcaptcha(appId = "190012345", aidEncrypted = "has space"),
            SmsChallenge.Geetest4(captchaId = "gt4_id_01", riskType = "bogus"),
            SmsChallenge.Yidun(captchaId = "yd_id_01", mode = "bogus"),
            SmsChallenge.Dingxiang(appId = "dx_app_01", style = "bogus"),
            SmsChallenge.Turnstile(siteKey = "0x4AAAAAAA_site_key", action = "has space"),
            SmsChallenge.Recaptcha(siteKey = "6Lc_site_key", mirror = "evil.example"),
            SmsChallenge.Recaptcha(siteKey = "6Lc_site_key", size = "huge"),
            SmsChallenge.Hcaptcha(siteKey = "site", size = "huge"),
            SmsChallenge.Aliyun(protocol = "v1", prefix = "abc123", sceneId = "scene_01", region = "cn"),
            SmsChallenge.Aliyun(prefix = "abc 123", sceneId = "scene_01", region = "cn"),
            SmsChallenge.Alicom4("id!"),
            SmsChallenge.Alicom4(""),
            SmsChallenge.Geetest(gt = "", challenge = "abc"),
            SmsChallenge.Geetest(gt = "gt1", challenge = ""),
            SmsChallenge.External("http://example.com"),
            SmsChallenge.External("https://"),
            SmsChallenge.External("https://user:pass@example.com"),
            SmsChallenge.External("https://example.com/a b"),
            SmsChallenge.External("https://example.com/" + "a".repeat(8192)),
        )
        for (challenge in bad) {
            assertSmsFailure(challenge.validate(), 502, message)
        }
    }

    // ------------------------------------------------------------------
    // 11. 各引擎应答校验（对照上游 `sms_config_and_responses_accept_all_new_captcha_engines`）
    // ------------------------------------------------------------------

    @Test
    fun challengeCheckAcceptsWellFormedReplies() {
        val cases: List<Triple<SmsChallenge, SmsCaptchaReply, SmsCaptchaReply>> = listOf(
            Triple(
                SmsChallenge.Tcaptcha(appId = "190012345", aidEncrypted = "enc_payload_01", region = "global"),
                SmsCaptchaReply.Fields("ticket" to "t03_ticket_abc", "randstr" to "@abc"),
                SmsCaptchaReply.Fields("ticket" to "only_ticket"),
            ),
            Triple(
                SmsChallenge.Geetest4(captchaId = "gt4_id_01", riskType = "slide"),
                SmsCaptchaReply.Fields(
                    "lot_number" to "lot",
                    "captcha_output" to "out",
                    "pass_token" to "pass",
                    "gen_time" to "1700000001",
                ),
                SmsCaptchaReply.Fields("lot_number" to "lot"),
            ),
            Triple(
                SmsChallenge.Yidun(captchaId = "yd_id_01", mode = "popup"),
                SmsCaptchaReply.Fields("validate" to "yd_validate_abc", "token" to "yd_tok"),
                SmsCaptchaReply.Fields("token" to "missing_validate"),
            ),
            Triple(
                SmsChallenge.Dingxiang(appId = "dx_app_01", style = "popup"),
                SmsCaptchaReply.Fields("token" to "dx_token_xyz"),
                SmsCaptchaReply.Fields("token" to ""),
            ),
            Triple(
                SmsChallenge.Turnstile(siteKey = "0x4AAAAAAA_site_key"),
                SmsCaptchaReply.Fields("token" to "cf_turnstile_tok"),
                SmsCaptchaReply.Fields("token" to "ok", "extra" to 1),
            ),
            Triple(
                SmsChallenge.Recaptcha(siteKey = "6Lc_site_key"),
                SmsCaptchaReply.Fields("token" to "g_recaptcha_tok"),
                SmsCaptchaReply.Fields(),
            ),
            Triple(
                SmsChallenge.Hcaptcha(siteKey = "10000000-ffff-ffff-ffff-000000000001"),
                SmsCaptchaReply.Fields("token" to "P1_hcaptcha_tok"),
                SmsCaptchaReply.Fields("token" to "bad\nline"),
            ),
            Triple(
                SmsChallenge.Aliyun(prefix = "abc123", sceneId = "scene_01", region = "cn"),
                SmsCaptchaReply.Fields("engine" to "aliyun", "param" to "param_payload"),
                SmsCaptchaReply.Fields("engine" to "aliyun", "param" to " leading"),
            ),
        )
        for ((challenge, good, bad) in cases) {
            assertTrue("${challenge.kindName} 的有效应答应通过", challenge.check(good).isSuccess)
            assertSmsFailure(challenge.check(bad), 400, "请完成当前步骤的人机验证")
        }
    }

    // ------------------------------------------------------------------
    // 12. 易盾：token 可缺省，但出现时必须是合法字符串
    // ------------------------------------------------------------------

    @Test
    fun yidunAllowsTokenlessReply() {
        val yidun = SmsChallenge.Yidun(captchaId = "yd_id_01")
        assertTrue(yidun.check(SmsCaptchaReply.Fields("validate" to "ok")).isSuccess)
        assertSmsFailure(
            yidun.check(SmsCaptchaReply.Fields("validate" to "ok", "token" to 42)),
            400,
            "请完成当前步骤的人机验证",
        )
        assertSmsFailure(
            yidun.check(SmsCaptchaReply.Fields("validate" to "ok", "other" to "x")),
            400,
            "请完成当前步骤的人机验证",
        )
        assertSmsFailure(
            yidun.check(SmsCaptchaReply.Fields("validate" to "" )),
            400,
            "请完成当前步骤的人机验证",
        )
    }

    // ------------------------------------------------------------------
    // 13. 能力映射 + 极验 3 代应答（前缀匹配）
    // ------------------------------------------------------------------

    @Test
    fun captchaTypeCapabilityMapping() {
        val geetestCaps = setOf("login.captcha.geetest.v1")
        assertTrue(smsCaptchaTypeAllowed("geetest", geetestCaps::contains))
        assertFalse(smsCaptchaTypeAllowed("alicom4", geetestCaps::contains))
        assertTrue(smsCaptchaTypeAllowed("alicom4", setOf("login.sms.alicom4.v1")::contains))
        assertTrue(smsCaptchaTypeAllowed("alicom4", setOf("login.captcha.alicom4.v1")::contains))
        assertFalse(smsCaptchaTypeAllowed("bogus", { true }))
        assertFalse(smsCaptchaTypeAllowed("external", { true }))

        val yidun = SmsChallenge.Yidun(captchaId = "yd_id_01")
        assertTrue(yidun.allowedBy(setOf("login.captcha.yidun.v1")::contains))
        assertFalse(yidun.allowedBy(setOf("login.captcha.geetest.v1")::contains))

        val geetest = SmsChallenge.Geetest(gt = "gt1", challenge = "abc")
        assertTrue(
            geetest.check(
                SmsCaptchaReply.Fields(
                    "geetest_challenge" to "abcdef",
                    "geetest_validate" to "v",
                    "geetest_seccode" to "s",
                ),
            ).isSuccess,
        )
        assertSmsFailure(
            geetest.check(
                SmsCaptchaReply.Fields(
                    "geetest_challenge" to "zzz",
                    "geetest_validate" to "v",
                    "geetest_seccode" to "s",
                ),
            ),
            400,
            "请完成当前步骤的人机验证",
        )
        assertSmsFailure(
            geetest.check(
                SmsCaptchaReply.Fields(
                    "geetest_challenge" to "abcdef",
                    "geetest_validate" to "v",
                    "geetest_seccode" to "s",
                    "extra" to "x",
                ),
            ),
            400,
            "请完成当前步骤的人机验证",
        )
    }

    // ------------------------------------------------------------------
    // 14. 发送限制：冷却与 5 次尝试
    // ------------------------------------------------------------------

    @Test
    fun limitsReserveEnforcesCooldownAndAttemptCap() {
        val limits = SmsSendLimits()
        val first = limits.reserve("codar", "86", "13800000000", 60, 1_000_000).getOrThrow()
        assertTrue(first.allowed)
        assertEquals(1_060_000L, first.retryAt)
        assertEquals(1, limits.trackedEntryCount())

        val tooSoon = limits.reserve("codar", "86", "13800000000", 60, 1_000_000).getOrThrow()
        assertFalse(tooSoon.allowed)
        assertEquals(1_060_000L, tooSoon.retryAt)

        // 冷却到点后可再发，尝试次数累加
        val second = limits.reserve("codar", "86", "13800000000", 60, 1_060_000).getOrThrow()
        assertTrue(second.allowed)
        assertEquals(1_120_000L, second.retryAt)

        assertTrue(limits.reserve("codar", "86", "13800000000", 60, 1_120_000).getOrThrow().allowed)
        assertTrue(limits.reserve("codar", "86", "13800000000", 60, 1_180_000).getOrThrow().allowed)
        assertTrue(limits.reserve("codar", "86", "13800000000", 60, 1_240_000).getOrThrow().allowed)

        // 第 6 次：窗口（1_000_000 + 900_000）内已用满 5 次 → 拒绝，retryAt 指向窗口结束
        val capped = limits.reserve("codar", "86", "13800000000", 60, 1_300_000).getOrThrow()
        assertFalse(capped.allowed)
        assertEquals(1_900_000L, capped.retryAt)
    }

    // ------------------------------------------------------------------
    // 15. 发送限制：不同提供方/区号/手机号互不影响，窗口过期后重新计数
    // ------------------------------------------------------------------

    @Test
    fun limitsIsolateKeysAndResetAfterWindow() {
        val limits = SmsSendLimits()
        assertTrue(limits.reserve("codar", "86", "13800000000", 60, 1_000_000).getOrThrow().allowed)
        assertTrue(limits.reserve("codar", "86", "13900000000", 60, 1_000_000).getOrThrow().allowed)
        assertTrue(limits.reserve("other", "86", "13800000000", 60, 1_000_000).getOrThrow().allowed)
        assertTrue(limits.reserve("codar", "1", "13800000000", 60, 1_000_000).getOrThrow().allowed)
        assertEquals(4, limits.trackedEntryCount())

        // 窗口结束（900s）且冷却已过 → 条目被剔除，重新从 1 开始计数
        val after = limits.reserve("codar", "86", "13800000000", 60, 1_900_000).getOrThrow()
        assertTrue(after.allowed)
        assertEquals(1_960_000L, after.retryAt)
    }

    // ------------------------------------------------------------------
    // 16. 发送限制：4096 条目上限（新键 429，已有键仍可命中冷却）
    // ------------------------------------------------------------------

    @Test
    fun limitsRejectsNewKeysWhenTableIsFull() {
        val limits = SmsSendLimits()
        for (index in 0 until 4096) {
            val result = limits.reserve("p", "86", "phone-$index", 60, 1_000_000)
            assertTrue("第 $index 个键应当被接受", result.getOrThrow().allowed)
        }
        assertEquals(4096, limits.trackedEntryCount())

        assertSmsFailure(
            limits.reserve("p", "86", "phone-new", 60, 1_000_000),
            429,
            "短信发送请求过多，请稍后重试",
        )
        // 已存在的键不受容量限制影响
        val existing = limits.reserve("p", "86", "phone-0", 60, 1_000_000).getOrThrow()
        assertFalse(existing.allowed)
        assertEquals(1_060_000L, existing.retryAt)
    }

    // ------------------------------------------------------------------
    // 17. challengeReady 只释放本次预约，并保留窗口内的次数上限
    // ------------------------------------------------------------------

    @Test
    fun limitsChallengeReadyReleasesOnlyOwnReservation() {
        val limits = SmsSendLimits()
        val plan = limits.reserve("codar", "86", "13800000000", 60, 1_000_000).getOrThrow()
        val ready = limits.challengeReady("codar", "86", "13800000000", plan.retryAt, 1_000_500)
        assertEquals(1_000_500L, ready)
        // 预约已释放 → 立刻可以重发（尝试次数 +1）
        val again = limits.reserve("codar", "86", "13800000000", 60, 1_000_500).getOrThrow()
        assertTrue(again.allowed)

        // 不匹配的 reservedUntil 不会释放冷却
        val stale = limits.challengeReady("codar", "86", "13800000000", plan.retryAt, 1_000_600)
        assertEquals(again.retryAt, stale)

        // 未知键原样返回
        assertEquals(777L, limits.challengeReady("codar", "86", "unknown", 777L, 1_000_600))
    }

    @Test
    fun limitsChallengeReadyKeepsWindowCapWhenAttemptsExhausted() {
        val limits = SmsSendLimits()
        var retryAt = 0L
        var now = 1_000_000L
        for (index in 0 until 5) {
            val result = limits.reserve("codar", "86", "13800000000", 60, now).getOrThrow()
            assertTrue(result.allowed)
            retryAt = result.retryAt
            now += 60_000
        }
        // 用满 5 次后：释放预约但 retryAt 仍被窗口结束时间压住
        val ready = limits.challengeReady("codar", "86", "13800000000", retryAt, now)
        assertEquals(1_900_000L, ready)
    }

    // ------------------------------------------------------------------
    // 18. extend / resetRetry
    // ------------------------------------------------------------------

    @Test
    fun limitsExtendAndResetRetry() {
        val limits = SmsSendLimits()
        val plan = limits.reserve("codar", "86", "13800000000", 60, 1_000_000).getOrThrow()
        limits.extend("codar", "86", "13800000000", 1_200_000)
        assertEquals(1_200_000L, limits.reserve("codar", "86", "13800000000", 60, 1_100_000).getOrThrow().retryAt)
        // extend 不会缩短冷却
        limits.extend("codar", "86", "13800000000", plan.retryAt)
        assertEquals(1_200_000L, limits.reserve("codar", "86", "13800000000", 60, 1_100_000).getOrThrow().retryAt)

        limits.resetRetry("codar", "86", "13800000000", 1_100_000)
        val afterReset = limits.reserve("codar", "86", "13800000000", 60, 1_100_000).getOrThrow()
        assertTrue(afterReset.allowed)
        assertEquals(1_160_000L, afterReset.retryAt)

        // 未知键的 extend / resetRetry 是空操作
        limits.extend("codar", "86", "unknown", 5L)
        limits.resetRetry("codar", "86", "unknown", 5L)
        assertEquals(1, limits.trackedEntryCount())
    }

    // ------------------------------------------------------------------
    // 19. 限制表键 = sha256(provider\0country\0phone) 的十六进制
    // ------------------------------------------------------------------

    @Test
    fun limitsKeyMatchesRustSha256Triple() {
        assertEquals(
            "44224b15d7754e957f1887870f535ca181ef76393e057eb00a10ea7b46021529",
            smsLimitsKey("codar", "86", "13800000000"),
        )
        assertEquals(
            "99e9c6a9d4c62c22a80ff7439c5b271ad81281e2a62187a265dd78a4bbcd3126",
            smsLimitsKey("p", "", "1"),
        )
        assertEquals(
            "7648b4b50227c064ff12ff6beade5618f24581ff7c6b9ace2310eb17702687e2",
            smsLimitsKey("k".repeat(200), "", ""),
        )
        assertEquals(64, smsLimitsKey("a", "b", "c").length)
    }

    // ------------------------------------------------------------------
    // 20. 会话：send 的冷却与手机号一致性
    // ------------------------------------------------------------------

    @Test
    fun sessionSendRespectsCooldownAndPhoneStability() {
        val session = smsSession()
        val plan = session.send("13800000000", "86", SmsCaptchaReply.Null, SMS_T0).getOrThrow()
        assertEquals("13800000000", plan.phone)
        assertEquals("86", plan.countryCode)
        assertEquals(1_060_000L, plan.reservedUntil)
        assertNull(plan.ticket)
        assertFalse(session.sent)
        assertEquals("13800000000", session.phone)

        assertSmsFailure(
            session.send("13800000000", "86", SmsCaptchaReply.Null, SMS_T0 + 1),
            400,
            "请等待重发倒计时结束，或先修改手机号",
        )
        assertSmsFailure(
            session.send("13900000000", "86", SmsCaptchaReply.Null, SMS_T0 + 2),
            400,
            "请等待重发倒计时结束，或先修改手机号",
        )
        // 冷却结束后可以重发
        val again = session.send("13800000000", "86", SmsCaptchaReply.Null, 1_060_000).getOrThrow()
        assertEquals(1_120_000L, again.reservedUntil)
    }

    // ------------------------------------------------------------------
    // 21. 会话：当前步骤要求/不接受人机验证
    // ------------------------------------------------------------------

    @Test
    fun sessionSendRequiresCaptchaExactlyWhenConfigured() {
        val withCaptcha = smsSession(config = smsBaseConfig(smsAlimcom4()))
        assertSmsFailure(
            withCaptcha.send("13800000000", "86", SmsCaptchaReply.Null, SMS_T0),
            400,
            "请完成当前步骤的人机验证",
        )
        assertEquals(0, withCaptcha.verifyAttempts)
        val plan = withCaptcha.send("13800000000", "86", smsCaptchaReply(), SMS_T0).getOrThrow()
        assertEquals(smsCaptchaReply(), plan.captcha)

        val withoutCaptcha = smsSession()
        assertSmsFailure(
            withoutCaptcha.send("13800000000", "86", smsCaptchaReply(), SMS_T0),
            400,
            "当前登录步骤不接受人机验证结果",
        )
        assertTrue(withoutCaptcha.send("13800000000", "86", SmsCaptchaReply.Null, SMS_T0).isSuccess)
    }

    // ------------------------------------------------------------------
    // 22. 会话：sendAccepted 的钳制与非法区间
    // ------------------------------------------------------------------

    @Test
    fun sessionSendAcceptedClampsRetryAndExpiry() {
        val session = smsSession()
        session.send("13800000000", "86", SmsCaptchaReply.Null, SMS_T0).getOrThrow()
        session.sendAccepted(mapOf("ticket" to "t1"), 30, 120, "step-2", SMS_T0).getOrThrow()

        assertTrue(session.sent)
        assertEquals("step-2", session.step)
        assertEquals(0, session.verifyAttempts)
        assertEquals(SMS_T0 + 60_000, session.retryAt) // max(30, 声明 60)
        assertEquals(SMS_T0 + 120_000, session.expiresAt) // min(120, 声明 300)

        val snapshot = session.snapshot(SMS_T0)
        assertEquals(60L, snapshot.retryAfterSeconds)
        assertEquals(120L, snapshot.expiresAfterSeconds)
        assertFalse(snapshot.expired)
        assertEquals("step-2", snapshot.step)
        assertEquals("86", snapshot.countryCode)

        // expiresAfterSeconds 超过声明值 → 取声明值；再与 deadline 取小
        val clamped = smsSession()
        clamped.send("13800000000", "86", SmsCaptchaReply.Null, SMS_T0).getOrThrow()
        clamped.sendAccepted(mapOf("t" to 1), 60, 900, "step-2", SMS_T0).getOrThrow()
        // deadline = SMS_T0 + 300_000 与 min(900, 声明 300) 相同，两者取小仍是 300 秒
        assertEquals(SMS_T0 + 300_000, clamped.expiresAt)
        assertEquals(300L, clamped.snapshot(SMS_T0).expiresAfterSeconds)

        // 非法区间 → 502，且状态不变
        val fresh = smsSession()
        fresh.send("13800000000", "86", SmsCaptchaReply.Null, SMS_T0).getOrThrow()
        assertSmsFailure(
            fresh.sendAccepted(mapOf("t" to 1), 0, 300, "step-2", SMS_T0),
            502,
            "插件返回的短信有效时间无效",
        )
        assertSmsFailure(
            fresh.sendAccepted(mapOf("t" to 1), 3601, 300, "step-2", SMS_T0),
            502,
            "插件返回的短信有效时间无效",
        )
        assertSmsFailure(
            fresh.sendAccepted(mapOf("t" to 1), 60, 29, "step-2", SMS_T0),
            502,
            "插件返回的短信有效时间无效",
        )
        assertSmsFailure(
            fresh.sendAccepted(mapOf("t" to 1), 60, 901, "step-2", SMS_T0),
            502,
            "插件返回的短信有效时间无效",
        )
        assertFalse(fresh.sent)
    }

    // ------------------------------------------------------------------
    // 23. 会话：ticket 必须是对象且序列化后 ≤ 64 KiB
    // ------------------------------------------------------------------

    @Test
    fun sessionRejectsInvalidTicket() {
        val session = smsSession()
        session.send("13800000000", "86", SmsCaptchaReply.Null, SMS_T0).getOrThrow()
        assertSmsFailure(
            session.sendAccepted(null, 60, 300, "step-2", SMS_T0),
            502,
            "插件返回的短信关联信息无效",
        )
        assertSmsFailure(
            session.sendAccepted(mapOf("blob" to "x".repeat(70_000)), 60, 300, "step-2", SMS_T0),
            502,
            "插件返回的短信关联信息无效",
        )
        assertFalse(session.sent)
        // 嵌套对象按紧凑 JSON 计长：{"a":[1,2],"b":true} = 2 + (2+1+1+6) + (2+1+1+4) = 20
        assertEquals(20, smsJsonLength(mapOf("a" to listOf(1, 2), "b" to true)))
    }

    // ------------------------------------------------------------------
    // 24. 会话：verify 的准入顺序
    // ------------------------------------------------------------------

    @Test
    fun sessionVerifyChecksExpiryStepAndFormat() {
        val session = smsSession()
        assertSmsFailure(
            session.verify("1234", "", "", SmsCaptchaReply.Null, SMS_T0),
            400,
            "验证码已过期，请重新获取",
        )

        session.send("13800000000", "86", SmsCaptchaReply.Null, SMS_T0).getOrThrow()
        session.sendAccepted(mapOf("t" to 1), 60, 120, "step-2", SMS_T0).getOrThrow()

        val plan = session.verify(" 1234 ", "", "", SmsCaptchaReply.Null, SMS_T0 + 1).getOrThrow()
        assertEquals("1234", plan.code)
        assertEquals("13800000000", plan.phone)
        assertEquals("86", plan.countryCode)
        assertEquals(1, session.verifyAttempts)

        // 手机号/区号/人机验证与当前步骤不符
        assertSmsFailure(
            session.verify("1234", "13900000000", "", SmsCaptchaReply.Null, SMS_T0 + 2),
            400,
            "验证码不属于当前登录步骤",
        )
        assertSmsFailure(
            session.verify("1234", "", "1", SmsCaptchaReply.Null, SMS_T0 + 2),
            400,
            "验证码不属于当前登录步骤",
        )
        assertSmsFailure(
            session.verify("1234", "", "", smsCaptchaReply(), SMS_T0 + 2),
            400,
            "验证码不属于当前登录步骤",
        )
        assertEquals(1, session.verifyAttempts)

        // 格式错误先于次数检查，且不消耗次数
        assertSmsFailure(
            session.verify("12a4", "", "", SmsCaptchaReply.Null, SMS_T0 + 3),
            400,
            "请填写正确的验证码",
        )
        assertEquals(1, session.verifyAttempts)

        // 过期边界：expiresAt <= now 即过期
        assertSmsFailure(
            session.verify("1234", "", "", SmsCaptchaReply.Null, SMS_T0 + 120_000),
            400,
            "验证码已过期，请重新获取",
        )
    }

    // ------------------------------------------------------------------
    // 25. 会话：5 次尝试上限
    // ------------------------------------------------------------------

    @Test
    fun sessionVerifyStopsAfterFiveAttempts() {
        val session = smsSession()
        session.send("13800000000", "86", SmsCaptchaReply.Null, SMS_T0).getOrThrow()
        session.sendAccepted(mapOf("t" to 1), 60, 300, "step-2", SMS_T0).getOrThrow()

        for (attempt in 1..5) {
            assertTrue(session.verify("1234", "", "", SmsCaptchaReply.Null, SMS_T0 + attempt).isSuccess)
        }
        assertEquals(5, session.verifyAttempts)
        assertSmsFailure(
            session.verify("1234", "", "", SmsCaptchaReply.Null, SMS_T0 + 6),
            429,
            "验证码尝试次数过多，请重新获取",
        )
        assertEquals(5, session.verifyAttempts)
        assertTrue(session.snapshot(SMS_T0 + 6).expired)
    }

    // ------------------------------------------------------------------
    // 26. 会话：sendRejected 的两种修正
    // ------------------------------------------------------------------

    @Test
    fun sessionSendRejectedAdjustsRetry() {
        val session = smsSession()
        val plan = session.send("13800000000", "86", SmsCaptchaReply.Null, SMS_T0).getOrThrow()

        // 插件给出 retry_after → 冷却被延长，手机号保留
        assertFalse(session.sendRejected(120, 429, plan.reservedUntil, SMS_T0))
        assertEquals(SMS_T0 + 120_000, session.retryAt)
        assertEquals("13800000000", session.phone)

        // 无 retry_after 且不是 429 → 释放预约并清空手机号（本轮既未发码也无 ticket）
        val fresh = smsSession()
        val freshPlan = fresh.send("13800000000", "86", SmsCaptchaReply.Null, SMS_T0).getOrThrow()
        assertTrue(fresh.sendRejected(null, 500, freshPlan.reservedUntil, SMS_T0))
        assertEquals("", fresh.phone)
        assertEquals(SMS_T0, fresh.retryAt)
        assertTrue(fresh.send("13800000000", "86", SmsCaptchaReply.Null, SMS_T0).isSuccess)

        // 已经发过码则保留手机号
        val sentSession = smsSession()
        sentSession.send("13800000000", "86", SmsCaptchaReply.Null, SMS_T0).getOrThrow()
        sentSession.sendAccepted(mapOf("t" to 1), 60, 300, "step-2", SMS_T0).getOrThrow()
        assertFalse(sentSession.sendRejected(null, 500, 0L, SMS_T0))
        assertEquals("13800000000", sentSession.phone)

        // 429 且无 retry_after → 不动状态
        val rateLimited = smsSession()
        val limitedPlan = rateLimited.send("13800000000", "86", SmsCaptchaReply.Null, SMS_T0).getOrThrow()
        assertFalse(rateLimited.sendRejected(null, 429, limitedPlan.reservedUntil, SMS_T0))
        assertEquals(limitedPlan.reservedUntil, rateLimited.retryAt)
    }

    // ------------------------------------------------------------------
    // 27. 会话：sendCaptcha 释放预约并切换挑战
    // ------------------------------------------------------------------

    @Test
    fun sessionSendCaptchaSwitchesChallenge() {
        val limits = SmsSendLimits()
        val session = smsSession(limits = limits)
        val plan = session.send("13800000000", "86", SmsCaptchaReply.Null, SMS_T0).getOrThrow()

        session.sendCaptcha(mapOf("t" to 1), smsAlimcom4(), "step-2", plan.reservedUntil, SMS_T0 + 1).getOrThrow()
        assertEquals(smsAlimcom4(), session.challenge)
        assertFalse(session.sent)
        assertEquals(0L, session.expiresAt)
        assertEquals(SMS_T0 + 1, session.retryAt)
        assertEquals("step-2", session.step)

        // 预约已释放 → 立刻能重发
        val again = session.send("13800000000", "86", smsCaptchaReply(), SMS_T0 + 2).getOrThrow()
        assertTrue(again.reservedUntil > SMS_T0 + 2)

        // 非法 ticket / 非法挑战声明
        val other = smsSession()
        val otherPlan = other.send("13800000000", "86", SmsCaptchaReply.Null, SMS_T0).getOrThrow()
        assertSmsFailure(
            other.sendCaptcha(null, smsAlimcom4(), "step-2", otherPlan.reservedUntil, SMS_T0),
            502,
            "插件返回的短信关联信息无效",
        )
        assertSmsFailure(
            other.sendCaptcha(mapOf("t" to 1), SmsChallenge.Alicom4("bad id!"), "step-2", otherPlan.reservedUntil, SMS_T0),
            502,
            "插件返回的人机验证信息无效",
        )
    }

    // ------------------------------------------------------------------
    // 28. 会话：change_phone 清空本轮状态
    // ------------------------------------------------------------------

    @Test
    fun sessionChangePhoneClearsState() {
        val config = smsBaseConfig()
        val session = smsSession(config = config)
        session.send("13800000000", "86", SmsCaptchaReply.Null, SMS_T0).getOrThrow()
        session.sendAccepted(mapOf("t" to 1), 60, 300, "step-2", SMS_T0).getOrThrow()
        session.changePhone("step-3", SMS_T0 + 10).getOrThrow()

        assertEquals("step-3", session.step)
        assertEquals("", session.phone)
        assertEquals("86", session.countryCode)
        assertNull(session.ticket)
        assertEquals(config.challenge, session.challenge)
        assertEquals("", session.message)
        assertFalse(session.sent)
        assertEquals(0L, session.retryAt)
        assertEquals(0L, session.expiresAt)
        assertEquals(0, session.verifyAttempts)
    }

    // ------------------------------------------------------------------
    // 29. 会话：deadline 与 cancel
    // ------------------------------------------------------------------

    @Test
    fun sessionExpiresAtDeadlineOrCancel() {
        val session = smsSession()
        assertTrue(session.isAvailable(SMS_T0))
        assertEquals(SMS_T0 + SMS_LOGIN_TIMEOUT_MS, session.deadlineMs)
        assertSmsFailure(
            session.send("13800000000", "86", SmsCaptchaReply.Null, SMS_T0 + SMS_LOGIN_TIMEOUT_MS),
            409,
            "短信登录已结束，请重新发起",
        )
        assertFalse(session.isAvailable(SMS_T0 + SMS_LOGIN_TIMEOUT_MS))

        val canceled = smsSession()
        canceled.cancel()
        assertTrue(canceled.canceled)
        assertSmsFailure(
            canceled.changePhone("step-2", SMS_T0),
            409,
            "短信登录已结束，请重新发起",
        )
        assertSmsFailure(
            canceled.sendAccepted(mapOf("t" to 1), 60, 300, "step-2", SMS_T0),
            409,
            "短信登录已结束，请重新发起",
        )
        assertSmsFailure(
            canceled.verify("1234", "", "", SmsCaptchaReply.Null, SMS_T0),
            409,
            "短信登录已结束，请重新发起",
        )
    }

    // ------------------------------------------------------------------
    // 30. 会话：snapshot 的秒数向上取整
    // ------------------------------------------------------------------

    @Test
    fun sessionSnapshotRoundsUpSeconds() {
        val session = smsSession()
        session.send("13800000000", "86", SmsCaptchaReply.Null, SMS_T0).getOrThrow()
        session.sendAccepted(mapOf("t" to 1), 60, 120, "step-2", SMS_T0).getOrThrow()

        // retryAt = T0+60_000，expiresAt = T0+120_000（plugins 120 < 声明 300）
        assertEquals(1L, session.snapshot(SMS_T0 + 59_001).retryAfterSeconds)
        assertEquals(0L, session.snapshot(SMS_T0 + 60_001).retryAfterSeconds)
        assertEquals(1L, session.snapshot(SMS_T0 + 119_999).expiresAfterSeconds)
        assertFalse(session.snapshot(SMS_T0 + 119_999).expired)
        assertTrue(session.snapshot(SMS_T0 + 120_000).expired)
        assertEquals(0L, session.snapshot(SMS_T0 + 120_000).expiresAfterSeconds)
        // now 早于 retryAt 时仍按向上取整（retryAt = T0+60_000，now = T0-5_000 → 65 秒）
        assertEquals(65L, session.snapshot(SMS_T0 - 5_000).retryAfterSeconds)
        // now 晚于 retryAt 时按 0 处理（不会出现负数）
        assertEquals(0L, session.snapshot(SMS_T0 + 60_500).retryAfterSeconds)
        // 未发送过的会话 retryAt = 0，now 为正 → 0
        assertEquals(0L, smsSession().snapshot(SMS_T0).retryAfterSeconds)
    }

    // ------------------------------------------------------------------
    // 31. 会话：登录后二次人机 + 短信验证
    // ------------------------------------------------------------------

    @Test
    fun sessionVerifyCaptchaResetsStateAndRequiresCodar() {
        val limits = SmsSendLimits()
        val session = smsSession(limits = limits, providerId = "codar")
        val plan = session.send("13800000000", "86", SmsCaptchaReply.Null, SMS_T0).getOrThrow()
        session.sendAccepted(mapOf("t" to 1), 60, 300, "step-2", SMS_T0).getOrThrow()
        session.verify("1234", "", "", SmsCaptchaReply.Null, SMS_T0 + 1).getOrThrow()

        session.verifyCaptcha(mapOf("t2" to 2), smsAlimcom4(), "请完成二次验证", "step-3", SMS_T0 + 2).getOrThrow()
        assertEquals("请完成二次验证", session.message)
        assertEquals(smsAlimcom4(), session.challenge)
        assertFalse(session.sent)
        assertEquals(0L, session.retryAt)
        assertEquals(0L, session.expiresAt)
        assertEquals(0, session.verifyAttempts)
        assertEquals("step-3", session.step)
        // reset_retry → 立刻可以重发
        assertTrue(limits.reserve("codar", "86", "13800000000", 60, SMS_T0 + 3).getOrThrow().allowed)

        val other = smsSession(providerId = "other")
        val otherPlan = other.send("13800000000", "86", SmsCaptchaReply.Null, SMS_T0).getOrThrow()
        assertSmsFailure(
            other.verifyCaptcha(mapOf("t2" to 2), smsAlimcom4(), "", "step-3", SMS_T0 + 1),
            502,
            "当前提供商不支持短信人机验证",
        )
        assertNull(other.ticket)
        assertNotNull(otherPlan)

        val messageTooLong = "提".repeat(683) // 2049 字节
        assertSmsFailure(
            session.verifyCaptcha(mapOf("t2" to 2), smsAlimcom4(), messageTooLong, "step-3", SMS_T0 + 4),
            502,
            "插件返回的验证提示语无效",
        )
        assertSmsFailure(
            session.verifyCaptcha(mapOf("t2" to 2), smsAlimcom4(), "a\u0000b", "step-3", SMS_T0 + 4),
            502,
            "插件返回的验证提示语无效",
        )
    }

    // ------------------------------------------------------------------
    // 32. 输入长度守卫（`sms.rs:191-195`）
    // ------------------------------------------------------------------

    @Test
    fun inputSizeGuardsMatchUpstreamLimits() {
        assertTrue(smsValidateLoginInputSizes("", "", "", "").isSuccess)
        assertTrue(smsValidateLoginInputSizes("1".repeat(32), "123456", "1".repeat(16), "名".repeat(100)).isSuccess)
        assertSmsFailure(
            smsValidateLoginInputSizes("1".repeat(33), "", "", ""),
            400,
            "短信登录输入超过限制",
        )
        assertSmsFailure(
            smsValidateLoginInputSizes("", "1234567", "", ""),
            400,
            "短信登录输入超过限制",
        )
        assertSmsFailure(
            smsValidateLoginInputSizes("", "", "1".repeat(17), ""),
            400,
            "短信登录输入超过限制",
        )
        assertSmsFailure(
            smsValidateLoginInputSizes("", "", "", "名".repeat(101)),
            400,
            "短信登录输入超过限制",
        )
        assertSmsFailure(
            smsValidateLoginInputSizes("", "", "", "a\u0000b"),
            400,
            "短信登录输入超过限制",
        )
    }

    // ------------------------------------------------------------------
    // 32b. Unicode 空白：与 Rust `char::is_whitespace` 对齐（NBSP / 全角空格）
    // ------------------------------------------------------------------

    @Test
    fun smsWhitespaceMatchesRustUnicodeWhitespace() {
        // Java `Character.isWhitespace` 不含 NBSP(U+00A0) 与全角空格(U+3000)，需配合 isSpaceChar；
        // 以下全部经由公开 API 间接验证（trim 语义 + compact/非控制文本校验）。
        // 若 smsIsWhitespace 缺少 isSpaceChar，NBSP/全角空格不会被 trim 掉，下面的用例会失败。

        // trim 语义：NBSP / 全角空格包裹的标签、手机号、验证码都按 Rust `trim()` 处理
        assertSmsFailure(smsBaseConfig().copy(phoneLabel = "\u00A0").validate(), 502, "插件返回的短信登录声明无效")
        assertSmsFailure(
            smsBaseConfig().copy(phoneLabel = "\u3000\u00A0\u3000").validate(),
            502,
            "插件返回的短信登录声明无效",
        )
        assertTrue(smsBaseConfig().copy(phoneLabel = "\u3000手机号\u00A0").validate().isSuccess)
        assertSmsFailure(
            smsBaseConfig().copy(countryCodes = listOf(SmsCountryCode("86", "\u3000"))).validate(),
            502,
            "插件返回的手机区号声明无效",
        )
        val config = smsBaseConfig()
        assertEquals("13800000000", config.phone("\u00A013800000000\u3000", "86").getOrNull())
        assertEquals("1234", config.code("\u30001234\u00A0").getOrNull())

        // compact / 非控制文本校验同样拒绝 NBSP 与全角空格（不再被 trim 掉或放行）
        assertSmsFailure(
            SmsChallenge.Tcaptcha(appId = "190012345", aidEncrypted = "a\u00A0b").validate(),
            502,
            "插件返回的人机验证信息无效",
        )
        assertSmsFailure(
            SmsChallenge.Tcaptcha(appId = "190012345", aidEncrypted = "a\u3000b").validate(),
            502,
            "插件返回的人机验证信息无效",
        )
        assertSmsFailure(
            SmsChallenge.External("https://example.com/a\u00A0b").validate(),
            502,
            "插件返回的人机验证信息无效",
        )
        // Upstream challenge.rs:233-236 Geetest only checks non-empty and byte length; it does NOT trim,
        // so a full-width-space challenge is valid (unlike compact text/URL fields validated above).
        assertTrue(SmsChallenge.Geetest(gt = "gt1", challenge = "\u3000").validate().isSuccess)
    }

    // ------------------------------------------------------------------
    // 33. UTF-8 长度 / 码点数 / 自包含 SHA-256 向量
    // ------------------------------------------------------------------

    @Test
    fun utf8AndSha256HelpersMatchReferenceVectors() {
        assertEquals(0, smsUtf8Length(""))
        assertEquals(4, smsUtf8Length("😀"))
        assertEquals(1, smsCodePointCount("😀"))
        assertEquals(3, smsUtf8Length("€")) // 3 字节
        assertEquals(8, smsUtf8Length("a€😀")) // 1 + 3 + 4

        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            smsSha256Hex(""),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            smsSha256Hex("abc"),
        )
        assertEquals(
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
            smsSha256Hex("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"),
        )
        assertEquals(
            "44224b15d7754e957f1887870f535ca181ef76393e057eb00a10ea7b46021529",
            smsSha256Hex("codar\u0000" + "86" + "\u0000" + "13800000000"),
        )
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private companion object {
        const val SMS_T0: Long = 1_000_000L

        fun smsAlimcom4(): SmsChallenge = SmsChallenge.Alicom4(ALICOM4_CODAR_CAPTCHA_ID)

        fun smsCaptchaReply(): SmsCaptchaReply = SmsCaptchaReply.Fields(
            "lot_number" to "lot",
            "captcha_output" to "out",
            "pass_token" to "pass",
            "gen_time" to "1700000000",
        )

        fun smsBaseConfig(challenge: SmsChallenge? = null): SmsConfig = SmsConfig(
            phoneLabel = "手机号",
            phonePlaceholder = "11 位手机号",
            countryCodes = listOf(SmsCountryCode("86", "+86 中国大陆")),
            phoneMinLength = 11,
            phoneMaxLength = 11,
            codeMinLength = 4,
            codeMaxLength = 8,
            resendAfterSeconds = 60,
            expiresAfterSeconds = 300,
            challenge = challenge,
        )

        fun smsSession(
            config: SmsConfig = smsBaseConfig(),
            limits: SmsSendLimits = SmsSendLimits(),
            providerId: String = "codar",
        ): SmsLoginSession = SmsLoginSession.started(
            flow = "sms_flow",
            config = config,
            providerId = providerId,
            nowMs = SMS_T0,
            step = "step-1",
            limits = limits,
        )

        fun assertSmsFailure(result: Result<*>, status: Int, message: String) {
            val error = result.exceptionOrNull()
            if (error !is SmsLoginError) {
                throw AssertionError("期望 SmsLoginError，实际为 $error")
            }
            assertEquals(message, error.message)
            assertEquals(status, error.status)
        }
    }
}
