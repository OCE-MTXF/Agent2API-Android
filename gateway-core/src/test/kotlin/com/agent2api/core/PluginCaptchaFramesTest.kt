package com.agent2api.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Parity tests for the pure port of upstream v3.7.8 `plugin_captcha.rs` and the deterministic
 * contract of its six HTML frames. Every expectation below is either copied from the Rust
 * `frame_spec` table, from a frame's `mapLang` / option object, or from the frames' shared
 * `settled` / connect-guard logic.
 */
class PluginCaptchaFramesTest {

    // ---------------------------------------------------------------------------------------
    // Engine registry and routing (upstream `frame_spec` match arms + `frame` handler)
    // ---------------------------------------------------------------------------------------

    @Test
    fun resolvesEveryHostedEngineInUpstreamOrder() {
        val expected = listOf("tcaptcha", "yidun", "dingxiang", "turnstile", "recaptcha", "hcaptcha")
        assertEquals(expected, CaptchaEngine.ALL.map { it.wireName })
        for (name in expected) {
            val response = CaptchaFrames.frame(name)
            assertTrue("$name must resolve", response is CaptchaFrameResponse.Frame)
            assertEquals(name, (response as CaptchaFrameResponse.Frame).spec.engine.wireName)
        }
    }

    @Test
    fun unknownEngineSegmentsAreNotFound() {
        val rejected = listOf(
            "",
            "unknown",
            "Tcaptcha",
            " tcaptcha",
            "tcaptcha ",
            "../etc/passwd",
            "tcaptcha/../../etc/passwd",
            "dingxiang.html",
            "tcaptcha%2Fx",
            "challenge",
        )
        for (segment in rejected) {
            assertEquals(
                "segment [$segment] must 404",
                CaptchaFrameResponse.NotFound,
                CaptchaFrames.frame(segment),
            )
            assertFalse(CaptchaFrames.supports(segment))
        }
    }

    @Test
    fun notFoundPathCarriesNoFrameHeaders() {
        // Upstream returns `StatusCode::NOT_FOUND.into_response()`: an empty body and none of the
        // five frame headers, so a client cannot mistake it for a usable frame.
        assertEquals(CaptchaFrameResponse.NotFound, CaptchaFrames.frame("nope"))
    }

    @Test
    fun frameHeadersAreExactAndOrdered() {
        val headers = (CaptchaFrames.frame("tcaptcha") as CaptchaFrameResponse.Frame).headers
        assertEquals(
            listOf(
                "content-type",
                "cache-control",
                "referrer-policy",
                "x-content-type-options",
                "content-security-policy",
            ),
            headers.map { it.first },
        )
        assertEquals("text/html; charset=utf-8", headers[0].second)
        assertEquals("no-store", headers[1].second)
        assertEquals("no-referrer", headers[2].second)
        assertEquals("nosniff", headers[3].second)
        assertEquals(CaptchaFrames.spec(CaptchaEngine.TCAPTCHA).csp, headers[4].second)
    }

    @Test
    fun allEnginesShareTheSameNonCspHeaderSet() {
        for (spec in CaptchaFrames.all()) {
            val headers = spec.responseHeaders()
            assertEquals(5, headers.size)
            assertEquals(CAPTCHA_FRAME_CONTENT_TYPE, headers[0].second)
            assertEquals(CAPTCHA_FRAME_CACHE_CONTROL, headers[1].second)
            assertEquals(CAPTCHA_FRAME_REFERRER_POLICY, headers[2].second)
            assertEquals(CAPTCHA_FRAME_CONTENT_TYPE_OPTIONS, headers[3].second)
            assertEquals(spec.csp, headers[4].second)
        }
        assertEquals("text/html; charset=utf-8", CAPTCHA_FRAME_CONTENT_TYPE)
        assertEquals("no-store", CAPTCHA_FRAME_CACHE_CONTROL)
        assertEquals("no-referrer", CAPTCHA_FRAME_REFERRER_POLICY)
        assertEquals("nosniff", CAPTCHA_FRAME_CONTENT_TYPE_OPTIONS)
    }

    @Test
    fun frameAssetsAndDomIdsMatchUpstreamTemplates() {
        for (spec in CaptchaFrames.all()) {
            assertEquals("plugin_captcha/${spec.engine.wireName}.html", spec.assetName)
        }
        // tcaptcha.html has no container div at all: the SDK mounts its own full-viewport popup.
        assertNull(CaptchaFrames.spec(CaptchaEngine.TCAPTCHA).elementId)
        assertEquals("captcha", CaptchaFrames.spec(CaptchaEngine.YIDUN).elementId)
        assertEquals("captcha", CaptchaFrames.spec(CaptchaEngine.DINGXIANG).elementId)
        assertEquals("widget", CaptchaFrames.spec(CaptchaEngine.TURNSTILE).elementId)
        assertEquals("widget", CaptchaFrames.spec(CaptchaEngine.RECAPTCHA).elementId)
        assertEquals("widget", CaptchaFrames.spec(CaptchaEngine.HCAPTCHA).elementId)
    }

    // ---------------------------------------------------------------------------------------
    // CSP: byte-level parity plus the lockdown invariants upstream asserts by hand
    // ---------------------------------------------------------------------------------------

    @Test
    fun everyCspKeepsTheLockdownContract() {
        for (spec in CaptchaFrames.all()) {
            val name = spec.engine.wireName
            assertTrue("$name default-src", spec.csp.startsWith("default-src 'none';"))
            assertTrue("$name base-uri", spec.csp.contains("base-uri 'none'"))
            assertTrue("$name form-action", spec.csp.contains("form-action 'none'"))
            assertTrue("$name object-src", spec.csp.contains("object-src 'none'"))
            assertFalse("$name must not grant 'self'", spec.csp.contains("'self'"))
            assertFalse("$name must not allow eval", spec.csp.contains("'unsafe-eval'"))
            assertEquals("$name violations", emptyList<String>(), CaptchaContentSecurity.violations(spec.csp))
        }
    }

    @Test
    fun cspDirectiveSetsMatchUpstreamPerEngine() {
        val withFont = listOf(
            "default-src", "script-src", "frame-src", "connect-src",
            "img-src", "style-src", "font-src", "base-uri", "form-action", "object-src",
        )
        val withoutFont = listOf(
            "default-src", "script-src", "frame-src", "connect-src",
            "img-src", "style-src", "base-uri", "form-action", "object-src",
        )
        assertEquals(withFont, CaptchaContentSecurity.directives(CaptchaFrames.spec(CaptchaEngine.TCAPTCHA).csp).keys.toList())
        assertEquals(withFont, CaptchaContentSecurity.directives(CaptchaFrames.spec(CaptchaEngine.YIDUN).csp).keys.toList())
        assertEquals(withFont, CaptchaContentSecurity.directives(CaptchaFrames.spec(CaptchaEngine.DINGXIANG).csp).keys.toList())
        // turnstile / recaptcha / hcaptcha ship no font-src directive at all.
        assertEquals(withoutFont, CaptchaContentSecurity.directives(CaptchaFrames.spec(CaptchaEngine.TURNSTILE).csp).keys.toList())
        assertEquals(withoutFont, CaptchaContentSecurity.directives(CaptchaFrames.spec(CaptchaEngine.RECAPTCHA).csp).keys.toList())
        assertEquals(withoutFont, CaptchaContentSecurity.directives(CaptchaFrames.spec(CaptchaEngine.HCAPTCHA).csp).keys.toList())
    }

    @Test
    fun scriptSourcesAreExactlyTheVendorOrigins() {
        fun scriptSources(engine: CaptchaEngine) =
            CaptchaContentSecurity.sources(CaptchaFrames.spec(engine).csp, "script-src")

        assertEquals(
            listOf(
                "'unsafe-inline'",
                "https://turing.captcha.qcloud.com",
                "https://ca.turing.captcha.qcloud.com",
                "https://*.captcha.qcloud.com",
                "https://*.gtimg.com",
            ),
            scriptSources(CaptchaEngine.TCAPTCHA),
        )
        assertEquals(
            listOf(
                "'unsafe-inline'",
                "https://cstaticdun.126.net",
                "https://*.dun.163.com",
                "https://*.126.net",
            ),
            scriptSources(CaptchaEngine.YIDUN),
        )
        assertEquals(
            listOf(
                "'unsafe-inline'",
                "https://cdn.dingxiang-inc.com",
                "https://*.dingxiang-inc.com",
            ),
            scriptSources(CaptchaEngine.DINGXIANG),
        )
        assertEquals(
            listOf("'unsafe-inline'", "https://challenges.cloudflare.com"),
            scriptSources(CaptchaEngine.TURNSTILE),
        )
        assertEquals(
            listOf(
                "'unsafe-inline'",
                "https://www.recaptcha.net",
                "https://www.google.com",
                "https://www.gstatic.com",
            ),
            scriptSources(CaptchaEngine.RECAPTCHA),
        )
        assertEquals(
            listOf("'unsafe-inline'", "https://js.hcaptcha.com", "https://*.hcaptcha.com"),
            scriptSources(CaptchaEngine.HCAPTCHA),
        )
    }

    @Test
    fun imageSourcesKeepBlobOnlyWhereUpstreamAllowsIt() {
        // tcaptcha / yidun / dingxiang allow `blob:` for the vendor's canvas work; the three
        // global vendors do not, so `data:` is their only inline source.
        for (engine in listOf(CaptchaEngine.TCAPTCHA, CaptchaEngine.YIDUN, CaptchaEngine.DINGXIANG)) {
            val sources = CaptchaContentSecurity.sources(CaptchaFrames.spec(engine).csp, "img-src")
            assertTrue("${engine.wireName} img-src data:", sources.contains("data:"))
            assertTrue("${engine.wireName} img-src blob:", sources.contains("blob:"))
        }
        for (engine in listOf(CaptchaEngine.TURNSTILE, CaptchaEngine.RECAPTCHA, CaptchaEngine.HCAPTCHA)) {
            val sources = CaptchaContentSecurity.sources(CaptchaFrames.spec(engine).csp, "img-src")
            assertFalse("${engine.wireName} must not allow blob:", sources.contains("blob:"))
        }
        assertEquals(
            listOf("data:", "https://challenges.cloudflare.com"),
            CaptchaContentSecurity.sources(CaptchaFrames.spec(CaptchaEngine.TURNSTILE).csp, "img-src"),
        )
        assertEquals(
            listOf(
                "data:",
                "https://www.recaptcha.net",
                "https://www.google.com",
                "https://www.gstatic.com",
            ),
            CaptchaContentSecurity.sources(CaptchaFrames.spec(CaptchaEngine.RECAPTCHA).csp, "img-src"),
        )
        assertEquals(
            listOf("data:", "https://*.hcaptcha.com"),
            CaptchaContentSecurity.sources(CaptchaFrames.spec(CaptchaEngine.HCAPTCHA).csp, "img-src"),
        )
    }

    @Test
    fun violationsReportMissingDirectivesSelfAndWildcards() {
        val insecure = "default-src *; script-src 'self' 'unsafe-eval'"
        assertEquals(
            listOf(
                "default-src-missing-none",
                "base-uri-missing-none",
                "form-action-missing-none",
                "object-src-missing-none",
                "grants-self",
                "allows-unsafe-eval",
                "wildcard-source",
            ),
            CaptchaContentSecurity.violations(insecure),
        )
        // A policy that only misses object-src reports exactly that.
        assertEquals(
            listOf("object-src-missing-none"),
            CaptchaContentSecurity.violations(
                "default-src 'none'; base-uri 'none'; form-action 'none'",
            ),
        )
    }

    // ---------------------------------------------------------------------------------------
    // Static frame CSS (the deferred HTML's <style> blocks, byte-exact)
    // ---------------------------------------------------------------------------------------

    @Test
    fun staticFrameCssMatchesUpstreamTemplates() {
        val base = "html,body{margin:0;padding:0;width:100%;height:100%;overflow:hidden;background:transparent}"
        assertEquals(base, CaptchaFrames.spec(CaptchaEngine.TCAPTCHA).css)
        assertTrue(CaptchaFrames.spec(CaptchaEngine.TCAPTCHA).css.isNotEmpty())

        val centeredCaptcha = base +
            "body{display:flex;align-items:center;justify-content:center}" +
            "#captcha{display:flex;align-items:center;justify-content:center;width:100%;min-height:60px}"
        assertEquals(centeredCaptcha, CaptchaFrames.spec(CaptchaEngine.YIDUN).css)
        assertEquals(centeredCaptcha, CaptchaFrames.spec(CaptchaEngine.DINGXIANG).css)

        val turnstile = base +
            "body{display:flex;align-items:center;justify-content:center;padding:16px;box-sizing:border-box}" +
            "#widget{width:100%;max-width:360px;min-height:65px;display:flex;align-items:center;justify-content:center}"
        assertEquals(turnstile, CaptchaFrames.spec(CaptchaEngine.TURNSTILE).css)

        val padded12 = base +
            "body{display:flex;align-items:center;justify-content:center;padding:12px;box-sizing:border-box}" +
            "#widget{display:flex;align-items:center;justify-content:center}"
        assertEquals(padded12, CaptchaFrames.spec(CaptchaEngine.RECAPTCHA).css)
        assertEquals(padded12, CaptchaFrames.spec(CaptchaEngine.HCAPTCHA).css)
    }

    // ---------------------------------------------------------------------------------------
    // Per-engine option objects
    // ---------------------------------------------------------------------------------------

    @Test
    fun requiredConfigFieldIsEngineSpecific() {
        assertEquals("appId", captchaRequiredConfigField(CaptchaEngine.TCAPTCHA))
        assertEquals("captchaId", captchaRequiredConfigField(CaptchaEngine.YIDUN))
        assertEquals("appId", captchaRequiredConfigField(CaptchaEngine.DINGXIANG))
        assertEquals("siteKey", captchaRequiredConfigField(CaptchaEngine.TURNSTILE))
        assertEquals("siteKey", captchaRequiredConfigField(CaptchaEngine.RECAPTCHA))
        assertEquals("siteKey", captchaRequiredConfigField(CaptchaEngine.HCAPTCHA))
    }

    @Test
    fun blankRequiredConfigIsRejectedAsMissing() {
        val request = CaptchaFrameRequest(config = mapOf("appId" to "   "))
        val result = captchaOptions(CaptchaEngine.TCAPTCHA, request)
        assertEquals(CaptchaOptionsResult.MissingRequiredConfig("appId"), result)

        // Absent key, and a different engine's key must not satisfy it.
        assertEquals(
            CaptchaOptionsResult.MissingRequiredConfig("captchaId"),
            captchaOptions(CaptchaEngine.YIDUN, CaptchaFrameRequest()),
        )
        assertEquals(
            CaptchaOptionsResult.MissingRequiredConfig("siteKey"),
            captchaOptions(CaptchaEngine.RECAPTCHA, CaptchaFrameRequest(config = mapOf("appId" to "x"))),
        )
        // The diagnostic field never changes the wire code.
        assertEquals("config", CaptchaFailures.CONFIG)
    }

    @Test
    fun tcaptchaOptionsMatchTemplateDefaults() {
        val ok = captchaOptions(
            CaptchaEngine.TCAPTCHA,
            CaptchaFrameRequest(
                config = mapOf("appId" to "  app-1  ", "aidEncrypted" to "  enc-1  "),
                language = "zh-Hant",
                theme = "dark",
            ),
        ) as CaptchaOptionsResult.Ok
        assertEquals(
            listOf("userLanguage", "enableDarkMode", "needFeedBack", "aidEncrypted"),
            ok.options.keys.toList(),
        )
        assertEquals("zh-hk", ok.options["userLanguage"])
        assertEquals("force", ok.options["enableDarkMode"])
        assertEquals("false", ok.options["needFeedBack"])
        assertEquals("enc-1", ok.options["aidEncrypted"])
        // appId is consumed as the constructor argument, never forwarded inside the option bag.
        assertFalse(ok.options.containsKey("appId"))

        // Light/default theme and absent aidEncrypted drop the optional key entirely.
        val light = captchaOptions(
            CaptchaEngine.TCAPTCHA,
            CaptchaFrameRequest(config = mapOf("appId" to "app-1"), language = "en", theme = "light"),
        ) as CaptchaOptionsResult.Ok
        assertEquals(listOf("userLanguage", "enableDarkMode", "needFeedBack"), light.options.keys.toList())
        assertEquals("false", light.options["enableDarkMode"])
        assertEquals("en", light.options["userLanguage"])
        assertFalse(light.options.containsKey("aidEncrypted"))
    }

    @Test
    fun tcaptchaLanguageAndScriptUrlFollowRegion() {
        assertEquals("zh-cn", captchaLanguageOption(CaptchaEngine.TCAPTCHA, null))
        assertEquals("zh-cn", captchaLanguageOption(CaptchaEngine.TCAPTCHA, "zh-Hans"))
        assertEquals("zh-hk", captchaLanguageOption(CaptchaEngine.TCAPTCHA, "zh-Hant"))
        assertEquals("pt", captchaLanguageOption(CaptchaEngine.TCAPTCHA, "pt-BR"))
        assertEquals("ja", captchaLanguageOption(CaptchaEngine.TCAPTCHA, "ja"))
        // Unknown / non-string languages collapse to the mainland default.
        assertEquals("zh-cn", captchaLanguageOption(CaptchaEngine.TCAPTCHA, "de"))

        assertEquals(
            "https://turing.captcha.qcloud.com/TJCaptcha.js",
            captchaScriptUrl(CaptchaEngine.TCAPTCHA),
        )
        assertEquals(
            "https://ca.turing.captcha.qcloud.com/TJCaptcha-global.js",
            captchaScriptUrl(CaptchaEngine.TCAPTCHA, CaptchaFrameRequest(config = mapOf("region" to "global"))),
        )
        // The region comparison is exact and untrimmed upstream.
        assertEquals(
            "https://turing.captcha.qcloud.com/TJCaptcha.js",
            captchaScriptUrl(CaptchaEngine.TCAPTCHA, CaptchaFrameRequest(config = mapOf("region" to "GLOBAL"))),
        )
    }

    @Test
    fun yidunOptionsDefaultModeAndLanguage() {
        val ok = captchaOptions(
            CaptchaEngine.YIDUN,
            CaptchaFrameRequest(config = mapOf("captchaId" to "cid"), language = null, theme = null),
        ) as CaptchaOptionsResult.Ok
        assertEquals(
            listOf("captchaId", "element", "mode", "width", "protocol", "lang", "theme"),
            ok.options.keys.toList(),
        )
        assertEquals("cid", ok.options["captchaId"])
        assertEquals("#captcha", ok.options["element"])
        assertEquals("popup", ok.options["mode"])
        assertEquals("320px", ok.options["width"])
        assertEquals("https", ok.options["protocol"])
        assertEquals("zh-CN", ok.options["lang"])
        assertEquals("light", ok.options["theme"])

        // Every documented mode passes through; anything else (including mis-cased or padded
        // values, which upstream does not trim) falls back to popup.
        for (mode in listOf("popup", "embed", "float", "bind")) {
            val result = captchaOptions(
                CaptchaEngine.YIDUN,
                CaptchaFrameRequest(config = mapOf("captchaId" to "cid", "mode" to mode)),
            ) as CaptchaOptionsResult.Ok
            assertEquals(mode, result.options["mode"])
        }
        for (mode in listOf("Float", " popup", "dialog")) {
            val result = captchaOptions(
                CaptchaEngine.YIDUN,
                CaptchaFrameRequest(config = mapOf("captchaId" to "cid", "mode" to mode)),
            ) as CaptchaOptionsResult.Ok
            assertEquals("popup", result.options["mode"])
        }

        assertEquals("zh-TW", captchaLanguageOption(CaptchaEngine.YIDUN, "zh-Hant"))
        assertEquals("pt", captchaLanguageOption(CaptchaEngine.YIDUN, "pt-BR"))
        assertEquals("zh-CN", captchaLanguageOption(CaptchaEngine.YIDUN, "zh-Hant-TW"))
        assertEquals("https://cstaticdun.126.net/load.min.js", captchaScriptUrl(CaptchaEngine.YIDUN))
    }

    @Test
    fun dingxiangOptionsCarryNoThemeAndUseEnglishOutsideChinese() {
        val ok = captchaOptions(
            CaptchaEngine.DINGXIANG,
            CaptchaFrameRequest(config = mapOf("appId" to "dx", "style" to "oneclick"), theme = "dark"),
        ) as CaptchaOptionsResult.Ok
        assertEquals(listOf("appId", "style", "language"), ok.options.keys.toList())
        assertEquals("dx", ok.options["appId"])
        assertEquals("oneclick", ok.options["style"])
        // dingxiang never receives a theme option, even when the host asks for dark.
        assertFalse(ok.options.containsKey("theme"))
        assertNull(captchaThemeOption(CaptchaEngine.DINGXIANG, "dark"))

        for (style in listOf("popup", "embed", "inline", "oneclick")) {
            val result = captchaOptions(
                CaptchaEngine.DINGXIANG,
                CaptchaFrameRequest(config = mapOf("appId" to "dx", "style" to style)),
            ) as CaptchaOptionsResult.Ok
            assertEquals(style, result.options["style"])
        }
        val fallback = captchaOptions(
            CaptchaEngine.DINGXIANG,
            CaptchaFrameRequest(config = mapOf("appId" to "dx", "style" to "slider")),
        ) as CaptchaOptionsResult.Ok
        assertEquals("popup", fallback.options["style"])

        // dingxiang's mapLang has no ja/ko/pt branches: everything non-Chinese is en.
        assertEquals("zh-TW", captchaLanguageOption(CaptchaEngine.DINGXIANG, "zh-Hant"))
        assertEquals("zh-CN", captchaLanguageOption(CaptchaEngine.DINGXIANG, "zh-Hans"))
        assertEquals("en", captchaLanguageOption(CaptchaEngine.DINGXIANG, "ja"))
        assertEquals("en", captchaLanguageOption(CaptchaEngine.DINGXIANG, "pt-BR"))
        assertEquals("en", captchaLanguageOption(CaptchaEngine.DINGXIANG, ""))
        assertEquals(
            "https://cdn.dingxiang-inc.com/ctu-group/captcha-ui/index.js",
            captchaScriptUrl(CaptchaEngine.DINGXIANG),
        )
    }

    @Test
    fun turnstileOptionsAreFixedExceptThemeLanguageAndOptionalFields() {
        val ok = captchaOptions(
            CaptchaEngine.TURNSTILE,
            CaptchaFrameRequest(
                config = mapOf("siteKey" to " sk ", "action" to " login ", "cData" to " cd "),
                language = "zh-Hant",
                theme = "light",
            ),
        ) as CaptchaOptionsResult.Ok
        assertEquals(
            listOf(
                "sitekey", "theme", "language", "size", "response-field", "retry", "refresh-expired",
                "action", "cData",
            ),
            ok.options.keys.toList(),
        )
        assertEquals("sk", ok.options["sitekey"])
        assertEquals("light", ok.options["theme"])
        assertEquals("zh-TW", ok.options["language"])
        assertEquals("flexible", ok.options["size"])
        assertEquals("false", ok.options["response-field"])
        assertEquals("never", ok.options["retry"])
        assertEquals("auto", ok.options["refresh-expired"])
        assertEquals("login", ok.options["action"])
        assertEquals("cd", ok.options["cData"])

        // No action / cData, and an unknown theme -> auto language -> auto.
        val minimal = captchaOptions(
            CaptchaEngine.TURNSTILE,
            CaptchaFrameRequest(config = mapOf("siteKey" to "sk"), theme = "sepia"),
        ) as CaptchaOptionsResult.Ok
        assertEquals(listOf("sitekey", "theme", "language", "size", "response-field", "retry", "refresh-expired"), minimal.options.keys.toList())
        assertEquals("auto", minimal.options["theme"])
        assertEquals("auto", minimal.options["language"])
        assertEquals(
            "https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit",
            captchaScriptUrl(CaptchaEngine.TURNSTILE),
        )
    }

    @Test
    fun recaptchaAndHcaptchaShareSizeAndThemeRules() {
        for (engine in listOf(CaptchaEngine.RECAPTCHA, CaptchaEngine.HCAPTCHA)) {
            val compact = captchaOptions(
                engine,
                CaptchaFrameRequest(config = mapOf("siteKey" to "k", "size" to "compact"), theme = "dark"),
            ) as CaptchaOptionsResult.Ok
            assertEquals(listOf("sitekey", "theme", "size"), compact.options.keys.toList())
            assertEquals("k", compact.options["sitekey"])
            assertEquals("dark", compact.options["theme"])
            assertEquals("compact", compact.options["size"])

            val normal = captchaOptions(
                engine,
                CaptchaFrameRequest(config = mapOf("siteKey" to "k", "size" to "COMPACT"), theme = null),
            ) as CaptchaOptionsResult.Ok
            assertEquals("normal", normal.options["size"])
            assertEquals("light", normal.options["theme"])
        }
    }

    @Test
    fun recaptchaAndHcaptchaScriptUrlsCarryTheirOwnOnloadCallback() {
        assertEquals(
            "https://www.recaptcha.net/recaptcha/api.js?render=explicit&onload=__a2aRecaptchaReady&hl=ja",
            captchaScriptUrl(CaptchaEngine.RECAPTCHA, CaptchaFrameRequest(language = "ja")),
        )
        assertEquals(
            "https://www.google.com/recaptcha/api.js?render=explicit&onload=__a2aRecaptchaReady&hl=zh-CN",
            captchaScriptUrl(
                CaptchaEngine.RECAPTCHA,
                CaptchaFrameRequest(config = mapOf("mirror" to "google"), language = "zh-Hans"),
            ),
        )
        // `mirror` is compared exactly; anything but "google" keeps the recaptcha.net host.
        assertEquals(
            "https://www.recaptcha.net/recaptcha/api.js?render=explicit&onload=__a2aRecaptchaReady&hl=zh-CN",
            captchaScriptUrl(
                CaptchaEngine.RECAPTCHA,
                CaptchaFrameRequest(config = mapOf("mirror" to "Google"), language = "zh-Hans"),
            ),
        )
        assertEquals(
            "https://js.hcaptcha.com/1/api.js?render=explicit&onload=__a2aHcaptchaReady&hl=pt-BR",
            captchaScriptUrl(CaptchaEngine.HCAPTCHA, CaptchaFrameRequest(language = "pt-BR")),
        )
        assertEquals("zh-CN", captchaLanguageOption(CaptchaEngine.HCAPTCHA, "de"))
        assertEquals("auto", captchaLanguageOption(CaptchaEngine.TURNSTILE, "de"))
    }

    @Test
    fun themeOptionTableMatchesEveryTemplate() {
        assertEquals("force", captchaThemeOption(CaptchaEngine.TCAPTCHA, "dark"))
        assertEquals("false", captchaThemeOption(CaptchaEngine.TCAPTCHA, "light"))
        assertEquals("false", captchaThemeOption(CaptchaEngine.TCAPTCHA, null))
        assertEquals("dark", captchaThemeOption(CaptchaEngine.YIDUN, "dark"))
        assertEquals("light", captchaThemeOption(CaptchaEngine.YIDUN, "auto"))
        assertNull(captchaThemeOption(CaptchaEngine.DINGXIANG, "dark"))
        assertEquals("auto", captchaThemeOption(CaptchaEngine.TURNSTILE, "auto"))
        assertEquals("dark", captchaThemeOption(CaptchaEngine.TURNSTILE, "dark"))
        assertEquals("dark", captchaThemeOption(CaptchaEngine.RECAPTCHA, "dark"))
        assertEquals("light", captchaThemeOption(CaptchaEngine.HCAPTCHA, "darkish"))
    }

    // ---------------------------------------------------------------------------------------
    // Terminal outcomes
    // ---------------------------------------------------------------------------------------

    @Test
    fun tcaptchaOutcomeMapsRetCodes() {
        assertEquals(
            CaptchaOutcome.Verified(mapOf("ticket" to "t-1", "randstr" to "r-1")),
            captchaTcaptchaOutcome(ret = 0, ticket = "t-1", randstr = "r-1"),
        )
        assertEquals(CaptchaOutcome.Closed, captchaTcaptchaOutcome(ret = 2, ticket = null, randstr = null))
        // ret != 0 / 2 -> error carrying the vendor code (blank when absent).
        assertEquals(CaptchaOutcome.Failed(""), captchaTcaptchaOutcome(ret = 1, ticket = "t", randstr = "r"))
        assertEquals(CaptchaOutcome.Failed(""), captchaTcaptchaOutcome(ret = null, ticket = null, randstr = null))
        assertEquals(
            CaptchaOutcome.Failed("1001"),
            captchaTcaptchaOutcome(ret = 1, ticket = null, randstr = null, errorCode = "1001"),
        )
        // JS truthiness: "" is falsy (no verification), but a whitespace-only string is truthy,
        // so upstream still treats it as a verification result.
        assertEquals(CaptchaOutcome.Failed(""), captchaTcaptchaOutcome(ret = 0, ticket = "", randstr = "r"))
        assertEquals(CaptchaOutcome.Failed(""), captchaTcaptchaOutcome(ret = 0, ticket = "t", randstr = ""))
        assertEquals(
            CaptchaOutcome.Verified(mapOf("ticket" to "t", "randstr" to "  ")),
            captchaTcaptchaOutcome(ret = 0, ticket = "t", randstr = "  "),
        )
        assertEquals(
            CaptchaOutcome.Verified(mapOf("ticket" to " ", "randstr" to "r")),
            captchaTcaptchaOutcome(ret = 0, ticket = " ", randstr = "r"),
        )
    }

    @Test
    fun yidunVerifiedOmitsBlankTokenAndIgnoresErrors() {
        assertEquals(
            CaptchaOutcome.Verified(mapOf("validate" to "v-1", "token" to "tok")),
            captchaYidunVerified(validate = "v-1", token = "tok"),
        )
        assertEquals(
            CaptchaOutcome.Verified(mapOf("validate" to "v-1")),
            captchaYidunVerified(validate = "v-1", token = ""),
        )
        assertEquals(
            CaptchaOutcome.Verified(mapOf("validate" to "v-1")),
            captchaYidunVerified(validate = "v-1", token = null),
        )
        // onVerify(err, ...) and a blank validate produce no event at all: the frame stays pending.
        assertNull(captchaYidunVerified(validate = "v-1", token = "tok", hasError = true))
        assertNull(captchaYidunVerified(validate = "", token = "tok"))
        assertNull(captchaYidunVerified(validate = null, token = null))
    }

    @Test
    fun dingxiangAndTokenEnginesProduceSingleFieldPayloads() {
        assertEquals(CaptchaOutcome.Verified(mapOf("token" to "t")), captchaDingxiangSuccess("t"))
        assertEquals(CaptchaOutcome.Failed("empty"), captchaDingxiangSuccess(""))
        assertEquals(CaptchaOutcome.Failed("empty"), captchaDingxiangSuccess(null))
        // typeof token === 'string' && token: whitespace-only is truthy in JS.
        assertEquals(CaptchaOutcome.Verified(mapOf("token" to "   ")), captchaDingxiangSuccess("   "))
        assertEquals(CaptchaOutcome.Verified(mapOf("token" to "tk")), captchaVerifiedToken("tk"))
        // Empty strings are still forwarded by the token engines (no falsy check upstream).
        assertEquals(CaptchaOutcome.Verified(mapOf("token" to "")), captchaVerifiedToken(""))
    }

    @Test
    fun settlementLatchKeepsTheFirstTerminalOutcome() {
        val settlement = CaptchaSettlement()
        assertFalse(settlement.isSettled)
        assertEquals(CaptchaOutcome.Verified(mapOf("token" to "a")), settlement.accept(captchaVerifiedToken("a")))
        assertTrue(settlement.isSettled)
        // A late error after verification is dropped...
        assertNull(settlement.accept(CaptchaOutcome.Failed("late")))
        // ...and so is a second verification.
        assertNull(settlement.accept(captchaVerifiedToken("b")))

        val other = CaptchaSettlement()
        assertEquals(CaptchaOutcome.Failed("script"), other.accept(CaptchaOutcome.Failed("script")))
        assertNull(other.accept(CaptchaOutcome.Closed))

        try {
            CaptchaSettlement().accept(CaptchaOutcome.Ready)
            fail("ready must not be accepted as a terminal outcome")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("ready"))
        }
    }

    // ---------------------------------------------------------------------------------------
    // MessagePort handshake, error codes, teardown
    // ---------------------------------------------------------------------------------------

    @Test
    fun connectHandshakeAcceptsOnlyTheParentPortMessage() {
        val base = CaptchaFrameProtocol.acceptsConnect(
            started = false,
            fromParent = true,
            messageType = "agent2api-plugin-captcha-connect",
            messageChannel = "ch-1",
            frameChannel = "ch-1",
            hasPort = true,
        )
        assertTrue(base)
        assertEquals("agent2api-plugin-captcha-connect", CAPTCHA_FRAME_CONNECT_TYPE)
        assertEquals("channel", CAPTCHA_FRAME_CHANNEL_PARAM)
        assertEquals(25_000, CAPTCHA_FRAME_SCRIPT_TIMEOUT_MS)
        assertEquals(25_000, CaptchaFrameProtocol.SCRIPT_TIMEOUT_MS)

        fun rejected(
            started: Boolean = false,
            fromParent: Boolean = true,
            messageType: String? = CAPTCHA_FRAME_CONNECT_TYPE,
            messageChannel: String? = "ch-1",
            frameChannel: String? = "ch-1",
            hasPort: Boolean = true,
        ) = !CaptchaFrameProtocol.acceptsConnect(
            started, fromParent, messageType, messageChannel, frameChannel, hasPort,
        )

        assertTrue("second connect", rejected(started = true))
        assertTrue("not parent", rejected(fromParent = false))
        assertTrue("wrong type", rejected(messageType = "agent2api-plugin-captcha"))
        assertTrue("absent type", rejected(messageType = null))
        assertTrue("no channel in url", rejected(frameChannel = null))
        assertTrue("empty channel in url", rejected(frameChannel = ""))
        assertTrue("channel mismatch", rejected(messageChannel = "ch-2"))
        assertTrue("absent message channel", rejected(messageChannel = null))
        assertTrue("no transferred port", rejected(hasPort = false))
    }

    @Test
    fun eventCodesAreTruncatedTo32UnitsWithoutSplittingSurrogates() {
        assertEquals(32, CAPTCHA_FRAME_MAX_EVENT_CODE_LENGTH)
        assertEquals("x".repeat(32), CaptchaFrameProtocol.eventCode("x".repeat(32)))
        assertEquals("x".repeat(32), CaptchaFrameProtocol.eventCode("x".repeat(80)))
        assertEquals("", CaptchaFrameProtocol.eventCode(null))
        assertEquals("", CaptchaFrameProtocol.eventCode(""))
        // 31 ASCII units + a surrogate pair would cut between the halves at 32; back off to 31.
        val pair = "a".repeat(31) + "\uD83D\uDE00"
        assertEquals("a".repeat(31), CaptchaFrameProtocol.eventCode(pair))
        // Same pair one unit later fits: the cut lands between whole characters.
        assertEquals("a".repeat(32), CaptchaFrameProtocol.eventCode("a".repeat(32) + "\uD83D\uDE00"))
        assertEquals(CaptchaFrameProtocol.eventCode("y".repeat(40)), captchaEventCode("y".repeat(40)))
    }

    @Test
    fun teardownActionIsChosenPerEngine() {
        assertEquals(CaptchaTeardown.DESTROY_INSTANCE, CaptchaTeardown.forEngine(CaptchaEngine.TCAPTCHA))
        assertEquals(CaptchaTeardown.DESTROY_INSTANCE, CaptchaTeardown.forEngine(CaptchaEngine.YIDUN))
        assertEquals(CaptchaTeardown.REMOVE_WIDGET, CaptchaTeardown.forEngine(CaptchaEngine.TURNSTILE))
        assertEquals(CaptchaTeardown.HIDE_INSTANCE, CaptchaTeardown.forEngine(CaptchaEngine.DINGXIANG))
        assertEquals(CaptchaTeardown.CLOSE_PORT, CaptchaTeardown.forEngine(CaptchaEngine.RECAPTCHA))
        assertEquals(CaptchaTeardown.CLOSE_PORT, CaptchaTeardown.forEngine(CaptchaEngine.HCAPTCHA))
        assertEquals(listOf("ready", "verified", "close", "error"), CaptchaFrameProtocol.EventType.entries.map { it.wireValue })
    }

    @Test
    fun failureCodesUseTheUpstreamLiterals() {
        assertEquals("config", CaptchaFailures.CONFIG)
        assertEquals("script", CaptchaFailures.SCRIPT)
        assertEquals("timeout", CaptchaFailures.TIMEOUT)
        assertEquals("unsupported", CaptchaFailures.UNSUPPORTED)
        assertEquals("challenge", CaptchaFailures.CHALLENGE)
        assertEquals("empty", CaptchaFailures.EMPTY)
        assertEquals("fail", CaptchaFailures.FAIL)
        assertEquals("open", CaptchaFailures.OPEN)
        assertEquals("init", CaptchaFailures.INIT)
        assertEquals("load", CaptchaFailures.LOAD)
    }

    // ---------------------------------------------------------------------------------------
    // Escaping / URL helpers for the Android (asset-backed) frame path
    // ---------------------------------------------------------------------------------------

    @Test
    fun htmlEscapingCoversTextAndAttributeContexts() {
        assertEquals("&lt;b&gt;&quot;x&quot;&amp;&#39;y&#39;", escapeCaptchaHtmlText("<b>\"x\"&'y'"))
        assertEquals(escapeCaptchaHtmlText("<i>"), escapeCaptchaHtmlAttribute("<i>"))
        assertEquals("plain", escapeCaptchaHtmlText("plain"))
        assertEquals("&#39;&quot;", escapeCaptchaHtmlAttribute("'\""))
    }

    @Test
    fun jsStringLiteralCannotTerminateTheScriptElement() {
        val literal = captchaJsStringLiteral("</script><img src=x onerror=alert(1)>")
        assertTrue(literal.startsWith("\""))
        assertTrue(literal.endsWith("\""))
        assertFalse(literal.contains("</script>"))
        assertTrue(literal.contains("\\x3C"))
        assertTrue(literal.contains("\\x3E"))
        assertEquals("\"a\\\"b\"", captchaJsStringLiteral("a\"b"))
        assertEquals("\"c\\\\d\"", captchaJsStringLiteral("c\\d"))
        assertTrue(captchaJsStringLiteral("l1\nl2").contains("\\n"))
        assertTrue(captchaJsStringLiteral("s\u2028e").contains("\\u2028"))
        assertTrue(captchaJsStringLiteral("s\u2029e").contains("\\u2029"))
        assertEquals("\"\\u0007\"", captchaJsStringLiteral("\u0007"))
        assertEquals("\"\u4E2D\"", captchaJsStringLiteral("\u4E2D"))
    }

    @Test
    fun queryEncodingKeepsOnlyUnreservedCharactersLiteral() {
        assertEquals("a%20b%2Fc%3Fd%26e%3D%E4%B8%AD", encodeCaptchaQueryParam("a b/c?d&e=中"))
        assertEquals("A-Z_a.b~0", encodeCaptchaQueryParam("A-Z_a.b~0"))
        assertEquals("", encodeCaptchaQueryParam(""))
        assertEquals("%2B", encodeCaptchaQueryParam("+"))
        assertEquals(
            "/plugin-captcha/frame/tcaptcha?channel=ch%2F1",
            captchaFramePath(CaptchaEngine.TCAPTCHA, "ch/1"),
        )
        assertEquals(CAPTCHA_FRAME_ROUTE_PREFIX, "/plugin-captcha/frame/")
    }

    @Test
    fun channelQueryParsingMatchesUrlSearchParams() {
        assertEquals("abc", captchaChannelFromQuery("?channel=abc"))
        assertEquals("abc", captchaChannelFromQuery("channel=abc"))
        assertEquals("a b", captchaChannelFromQuery("?channel=a%20b"))
        assertEquals("a b", captchaChannelFromQuery("?channel=a+b"))
        assertEquals("v1", captchaChannelFromQuery("?x=1&channel=v1&channel=v2"))
        assertEquals("", captchaChannelFromQuery("?channel="))
        assertEquals("zz", captchaChannelFromQuery("?chan%6Eel=zz"))
        assertEquals("中", captchaChannelFromQuery("?channel=%E4%B8%AD"))
        assertNull(captchaChannelFromQuery("?foo=1"))
        assertNull(captchaChannelFromQuery(null))
        assertNull(captchaChannelFromQuery(""))
        // A malformed escape is kept literally rather than dropping the value.
        assertEquals("100%", captchaChannelFromQuery("?channel=100%"))
    }

    @Test
    fun framePathRoundTripsThroughQueryParsing() {
        val channels = listOf("ch-1", "a b", "水/火", "x&y=z", "\uD83D\uDE00")
        for (channel in channels) {
            val path = captchaFramePath(CaptchaEngine.HCAPTCHA, channel)
            assertTrue(path.startsWith("/plugin-captcha/frame/hcaptcha?channel="))
            assertEquals(channel, captchaChannelFromQuery(path.substringAfter("/hcaptcha")))
        }
    }
}
