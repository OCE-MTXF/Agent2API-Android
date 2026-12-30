package com.agent2api.core

/*
 * Pure port of upstream v3.7.8 `server/plugin_captcha.rs` (75 lines) and the deterministic
 * contract of its six sibling HTML frames (`server/plugin_captcha/{dingxiang,hcaptcha,
 * recaptcha,tcaptcha,turnstile,yidun}.html`).
 *
 * What this module owns (all deterministic, no Android / no I/O):
 *  - the engine registry (`tcaptcha`, `yidun`, `dingxiang`, `turnstile`, `recaptcha`,
 *    `hcaptcha`) and the exact-ASCII path-segment match that decides frame vs 404;
 *  - the response header set of a frame (content type, no-store, no-referrer, nosniff, CSP);
 *  - each engine's Content-Security-Policy string, byte-for-byte from the Rust source, plus a
 *    structural analyser (`CaptchaContentSecurity`) that re-checks the "locked down" invariants;
 *  - each frame's static CSS and the DOM element id its script renders into;
 *  - the per-engine option objects the frame script hands to the vendor SDK (required config
 *    field, defaults for enum-ish options, language and theme mapping, script URL selection);
 *  - the `agent2api-plugin-captcha-connect` MessagePort handshake guard and the terminal
 *    outcome vocabulary (`ready` / `verified` / `close` / `error`), including error-code
 *    truncation, first-outcome-wins settlement and pagehide teardown actions;
 *  - the escaping / query-encoding helpers an Android WebView needs because it cannot rely on
 *    a Rust `include_str!` response body.
 *
 * What is deliberately NOT ported here (documented, deferred): the six frame HTML documents
 * themselves. Their bodies are ~19.6 KiB of vendor-specific JavaScript bound to a DOM +
 * `MessagePort` runtime, which the Android gateway does not serve yet (see the class docs of
 * [CaptchaFrames] and `reports/sub-3f70-captcha-frames-v378.md`). Everything the body must
 * obey is expressed here as data so an asset-backed port can be verified against it.
 */

/** Route prefix of the frame endpoint: `GET /plugin-captcha/frame/{engine}`. */
const val CAPTCHA_FRAME_ROUTE_PREFIX: String = "/plugin-captcha/frame/"

/** Upstream asset directory that holds the (deferred) frame HTML bodies. */
const val CAPTCHA_FRAME_ASSET_DIR: String = "plugin_captcha"

/** `Window.postMessage` type the parent must use to hand the `MessagePort` to a frame. */
const val CAPTCHA_FRAME_CONNECT_TYPE: String = "agent2api-plugin-captcha-connect"

/** Query parameter that binds a frame instance to its parent's channel token. */
const val CAPTCHA_FRAME_CHANNEL_PARAM: String = "channel"

/** Vendor script load budget inside the frame, in milliseconds. */
const val CAPTCHA_FRAME_SCRIPT_TIMEOUT_MS: Int = 25_000

/** Maximum error-code length a frame reports back, in UTF-16 code units (upstream `.slice(0, 32)`). */
const val CAPTCHA_FRAME_MAX_EVENT_CODE_LENGTH: Int = 32

/** Response `content-type` of every frame. */
const val CAPTCHA_FRAME_CONTENT_TYPE: String = "text/html; charset=utf-8"

/** Response `cache-control` of every frame. */
const val CAPTCHA_FRAME_CACHE_CONTROL: String = "no-store"

/** Response `referrer-policy` of every frame. */
const val CAPTCHA_FRAME_REFERRER_POLICY: String = "no-referrer"

/** Response `x-content-type-options` of every frame. */
const val CAPTCHA_FRAME_CONTENT_TYPE_OPTIONS: String = "nosniff"

/**
 * Hosted captcha engines, in upstream `frame_spec` match-arm order.
 *
 * [wireName] is the only accepted path segment (`/plugin-captcha/frame/tcaptcha`). Matching is
 * exact, case-sensitive and whitespace-sensitive, exactly like the Rust `match engine` on the
 * extracted `Path<String>`; anything else is a 404 and never reaches a template.
 */
enum class CaptchaEngine(val wireName: String) {
    TCAPTCHA("tcaptcha"),
    YIDUN("yidun"),
    DINGXIANG("dingxiang"),
    TURNSTILE("turnstile"),
    RECAPTCHA("recaptcha"),
    HCAPTCHA("hcaptcha"),
    ;

    /** Upstream HTML asset name, e.g. `plugin_captcha/tcaptcha.html`. */
    val assetName: String get() = "$CAPTCHA_FRAME_ASSET_DIR/$wireName.html"

    /**
     * Container DOM id the frame script renders the widget into (`#captcha` or `#widget`), or
     * `null` for `tcaptcha`, whose HTML has no container element: the Tencent SDK mounts its own
     * full-viewport popup on `document.body` when `instance.show()` is called.
     */
    val elementId: String?
        get() = when (this) {
            TCAPTCHA -> null
            YIDUN, DINGXIANG -> "captcha"
            TURNSTILE, RECAPTCHA, HCAPTCHA -> "widget"
        }

    companion object {
        /** All engines in upstream declaration order. */
        val ALL: List<CaptchaEngine> = entries.toList()

        /**
         * Resolve a raw path segment. Returns `null` for anything that is not an exact engine
         * name — including `""`, mixed case, padded names and traversal payloads such as
         * `../etc/passwd`, mirroring upstream `frame_spec(...) -> None` -> 404.
         */
        fun fromWireName(segment: String): CaptchaEngine? = ALL.firstOrNull { it.wireName == segment }
    }
}

/**
 * Bit-for-bit port of the `FrameSpec` struct returned by upstream `frame_spec`:
 * the CSP string plus the static parts of the HTML document that precede the frame script.
 *
 * The JS body is deferred, so [csp], [css], [elementId] and [engine] are the whole spec surface
 * an Android asset-backed frame has to honour.
 */
data class CaptchaFrameSpec(
    val engine: CaptchaEngine,
    val csp: String,
    val css: String,
) {
    /** Container DOM id the frame renders into, or `null` for tcaptcha (see [CaptchaEngine.elementId]). */
    val elementId: String? get() = engine.elementId

    /** Upstream asset name of the deferred HTML body. */
    val assetName: String get() = engine.assetName

    /**
     * Ordered response headers of a served frame, exactly as upstream emits them:
     * `content-type`, `cache-control`, `referrer-policy`, `x-content-type-options`,
     * `content-security-policy`.
     */
    fun responseHeaders(): List<Pair<String, String>> = listOf(
        "content-type" to CAPTCHA_FRAME_CONTENT_TYPE,
        "cache-control" to CAPTCHA_FRAME_CACHE_CONTROL,
        "referrer-policy" to CAPTCHA_FRAME_REFERRER_POLICY,
        "x-content-type-options" to CAPTCHA_FRAME_CONTENT_TYPE_OPTIONS,
        "content-security-policy" to csp,
    )
}

/** Result of resolving `/plugin-captcha/frame/{engine}`. */
sealed interface CaptchaFrameResponse {
    /** Known engine: serve [spec]'s HTML with [CaptchaFrameSpec.responseHeaders]. */
    data class Frame(val spec: CaptchaFrameSpec) : CaptchaFrameResponse {
        /** Ordered response headers (see [CaptchaFrameSpec.responseHeaders]). */
        val headers: List<Pair<String, String>> get() = spec.responseHeaders()
    }

    /** Unknown engine: upstream returns a bare `404` with no body and no frame headers. */
    data object NotFound : CaptchaFrameResponse
}

/**
 * Engine registry and frame resolution.
 *
 * Deferred: the HTML documents under `plugin_captcha/<engine>.html` are not embedded here. Upstream
 * serves them with `include_str!`, which has no Android equivalent in a pure Kotlin module; the
 * frame bodies are vendor-specific JS bound to `MessagePort`. An Android implementation would
 * ship them as WebView assets and load them with the channel token injected (see
 * [captchaFramePath] and [captchaJsStringLiteral]). Everything the body must satisfy — handshake
 * type, timeout, element id, option payloads, outcome vocabulary, CSP — is exposed here so that
 * port can be validated without a running server.
 */
object CaptchaFrames {
    /** The six specs, keyed by engine, in upstream declaration order. */
    private val SPECS: Map<CaptchaEngine, CaptchaFrameSpec> = linkedMapOf(
        CaptchaEngine.TCAPTCHA to CaptchaFrameSpec(
            engine = CaptchaEngine.TCAPTCHA,
            csp = "default-src 'none'; script-src 'unsafe-inline' https://turing.captcha.qcloud.com https://ca.turing.captcha.qcloud.com https://*.captcha.qcloud.com https://*.gtimg.com; frame-src https://*.captcha.qcloud.com https://*.captcha.gtimg.com https://*.gtimg.com; connect-src https://*.captcha.qcloud.com https://*.qcloud.com https://*.gtimg.com; img-src data: blob: https://*.captcha.qcloud.com https://*.qcloud.com https://*.gtimg.com; style-src 'unsafe-inline' https://*.captcha.qcloud.com https://*.gtimg.com; font-src data: https://*.gtimg.com https://*.captcha.qcloud.com; base-uri 'none'; form-action 'none'; object-src 'none'",
            css = CAPTCHA_CSS_BASE,
        ),
        CaptchaEngine.YIDUN to CaptchaFrameSpec(
            engine = CaptchaEngine.YIDUN,
            csp = "default-src 'none'; script-src 'unsafe-inline' https://cstaticdun.126.net https://*.dun.163.com https://*.126.net; frame-src https://*.dun.163.com https://*.126.net; connect-src https://*.dun.163.com https://*.126.net; img-src data: blob: https://*.dun.163.com https://*.126.net https://*.nosdn.127.net https://*.nos-jd.163yun.com; style-src 'unsafe-inline' https://*.dun.163.com https://*.126.net; font-src data: https://*.126.net https://*.dun.163.com; base-uri 'none'; form-action 'none'; object-src 'none'",
            css = CAPTCHA_CSS_BASE + CAPTCHA_CSS_CENTERED_CAPTCHA,
        ),
        CaptchaEngine.DINGXIANG to CaptchaFrameSpec(
            engine = CaptchaEngine.DINGXIANG,
            csp = "default-src 'none'; script-src 'unsafe-inline' https://cdn.dingxiang-inc.com https://*.dingxiang-inc.com; frame-src https://*.dingxiang-inc.com; connect-src https://*.dingxiang-inc.com; img-src data: blob: https://*.dingxiang-inc.com; style-src 'unsafe-inline' https://*.dingxiang-inc.com; font-src data: https://*.dingxiang-inc.com; base-uri 'none'; form-action 'none'; object-src 'none'",
            css = CAPTCHA_CSS_BASE + CAPTCHA_CSS_CENTERED_CAPTCHA,
        ),
        CaptchaEngine.TURNSTILE to CaptchaFrameSpec(
            engine = CaptchaEngine.TURNSTILE,
            csp = "default-src 'none'; script-src 'unsafe-inline' https://challenges.cloudflare.com; frame-src https://challenges.cloudflare.com; connect-src https://challenges.cloudflare.com; img-src data: https://challenges.cloudflare.com; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'; object-src 'none'",
            css = CAPTCHA_CSS_BASE + CAPTCHA_CSS_CENTERED_WIDGET_PADDED_16,
        ),
        CaptchaEngine.RECAPTCHA to CaptchaFrameSpec(
            engine = CaptchaEngine.RECAPTCHA,
            csp = "default-src 'none'; script-src 'unsafe-inline' https://www.recaptcha.net https://www.google.com https://www.gstatic.com; frame-src https://www.recaptcha.net https://www.google.com; connect-src https://www.recaptcha.net https://www.google.com https://www.gstatic.com; img-src data: https://www.recaptcha.net https://www.google.com https://www.gstatic.com; style-src 'unsafe-inline' https://www.recaptcha.net https://www.google.com https://www.gstatic.com; base-uri 'none'; form-action 'none'; object-src 'none'",
            css = CAPTCHA_CSS_BASE + CAPTCHA_CSS_CENTERED_WIDGET_PADDED_12,
        ),
        CaptchaEngine.HCAPTCHA to CaptchaFrameSpec(
            engine = CaptchaEngine.HCAPTCHA,
            csp = "default-src 'none'; script-src 'unsafe-inline' https://js.hcaptcha.com https://*.hcaptcha.com; frame-src https://hcaptcha.com https://*.hcaptcha.com; connect-src https://*.hcaptcha.com; img-src data: https://*.hcaptcha.com; style-src 'unsafe-inline' https://hcaptcha.com https://*.hcaptcha.com; base-uri 'none'; form-action 'none'; object-src 'none'",
            css = CAPTCHA_CSS_BASE + CAPTCHA_CSS_CENTERED_WIDGET_PADDED_12,
        ),
    )

    /** Every frame spec in upstream declaration order. */
    fun all(): List<CaptchaFrameSpec> = CaptchaEngine.ALL.map(SPECS::getValue)

    /** Spec for a known engine. */
    fun spec(engine: CaptchaEngine): CaptchaFrameSpec = SPECS.getValue(engine)

    /**
     * Resolve a raw path segment exactly like upstream `frame(Path(engine))`:
     * known engine -> [CaptchaFrameResponse.Frame], anything else -> [CaptchaFrameResponse.NotFound].
     */
    fun frame(segment: String): CaptchaFrameResponse {
        val engine = CaptchaEngine.fromWireName(segment) ?: return CaptchaFrameResponse.NotFound
        return CaptchaFrameResponse.Frame(SPECS.getValue(engine))
    }

    /** `true` iff [segment] names a hosted engine (i.e. `frame` does not 404). */
    fun supports(segment: String): Boolean = CaptchaEngine.fromWireName(segment) != null
}

/**
 * Inputs a parent window hands to a frame: the plugin's `config` object plus the UI language and
 * theme. Upstream reads only string-valued fields, so untrusted non-string values degrade to
 * "absent" instead of throwing.
 */
data class CaptchaFrameRequest(
    val config: Map<String, String> = emptyMap(),
    val language: String? = null,
    val theme: String? = null,
)

/** Result of building one engine's vendor option object. */
sealed interface CaptchaOptionsResult {
    /**
     * Options to pass to the vendor SDK, in upstream insertion order. Booleans are stringified
     * (`"false"`) because this map is carried to the frame as JSON strings over the bridge.
     */
    data class Ok(val options: Map<String, String>) : CaptchaOptionsResult

    /**
     * A required config field was absent or blank. Upstream throws `Error('config')`; the
     * offending [field] is kept for diagnostics only, the wire code stays [CaptchaFailures.CONFIG].
     */
    data class MissingRequiredConfig(val field: String) : CaptchaOptionsResult
}

/** Failure / terminal codes a frame reports over the port. All are upstream literals. */
object CaptchaFailures {
    /** Required config missing or blank. */
    const val CONFIG: String = "config"

    /** Vendor script failed to load, or the expected global is absent after load. */
    const val SCRIPT: String = "script"

    /** Vendor script did not load within [CAPTCHA_FRAME_SCRIPT_TIMEOUT_MS]. */
    const val TIMEOUT: String = "timeout"

    /** Turnstile only: browser unsupported. */
    const val UNSUPPORTED: String = "unsupported"

    /** reCAPTCHA only: `error-callback` fires. */
    const val CHALLENGE: String = "challenge"

    /** Dingxiang only: success callback fired without a token. */
    const val EMPTY: String = "empty"

    /** Dingxiang only: `fail` callback. */
    const val FAIL: String = "fail"

    /** Dingxiang only: popup could not be opened. */
    const val OPEN: String = "open"

    /** Yidun only: init error without a vendor code. */
    const val INIT: String = "init"

    /** Fallback for a thrown value that is not an `Error`. */
    const val LOAD: String = "load"
}

/** Required `config` field per engine, or `null` when the engine needs none. */
fun captchaRequiredConfigField(engine: CaptchaEngine): String = when (engine) {
    CaptchaEngine.TCAPTCHA -> "appId"
    CaptchaEngine.YIDUN -> "captchaId"
    CaptchaEngine.DINGXIANG -> "appId"
    CaptchaEngine.TURNSTILE -> "siteKey"
    CaptchaEngine.RECAPTCHA -> "siteKey"
    CaptchaEngine.HCAPTCHA -> "siteKey"
}

/**
 * Theme value fed to a vendor SDK for a requested theme.
 *
 * Engine differences are upstream behaviour, not choices:
 *  - `tcaptcha` uses the boolean-ish `enableDarkMode: 'force' | false` (stringified);
 *  - `yidun` / `recaptcha` / `hcaptcha` accept only `dark` | `light`;
 *  - `turnstile` accepts `dark` | `light` | `auto`;
 *  - `dingxiang` never receives a theme at all (`null`).
 */
fun captchaThemeOption(engine: CaptchaEngine, theme: String?): String? = when (engine) {
    CaptchaEngine.TCAPTCHA -> if (theme == "dark") "force" else "false"
    CaptchaEngine.YIDUN -> if (theme == "dark") "dark" else "light"
    CaptchaEngine.DINGXIANG -> null
    CaptchaEngine.TURNSTILE -> if (theme == "dark" || theme == "light") theme else "auto"
    CaptchaEngine.RECAPTCHA, CaptchaEngine.HCAPTCHA -> if (theme == "dark") "dark" else "light"
}

/** Languages every frame passes through unchanged (`en`, both Chinese tags, `ja`, `ko`, `pt-BR`). */
private val CAPTCHA_PASSTHROUGH_LANGUAGES: Set<String> = setOf("en", "zh-CN", "zh-TW", "ja", "ko", "pt-BR")

/**
 * Language tag handed to a vendor SDK for a requested UI language.
 *
 * Each engine has its own mapping (upstream `mapLang` / inline ternaries), including their
 * differing defaults:
 *  - `tcaptcha`: `zh-Hant -> zh-hk`, `pt-BR -> pt`, default `zh-cn` (lower case);
 *  - `yidun`: `zh-Hant -> zh-TW`, `pt-BR -> pt`, default `zh-CN`;
 *  - `dingxiang`: `zh-Hant -> zh-TW`, any other `zh* -> zh-CN`, otherwise `en` (no ja/ko/pt);
 *  - `turnstile`: `zh-Hans -> zh-CN`, `zh-Hant -> zh-TW`, pass-through set, default `auto`;
 *  - `recaptcha` / `hcaptcha`: `zh-Hans -> zh-CN`, `zh-Hant -> zh-TW`, pass-through set,
 *    default `zh-CN`.
 */
fun captchaLanguageOption(engine: CaptchaEngine, language: String?): String = when (engine) {
    CaptchaEngine.TCAPTCHA -> when (language) {
        "zh-Hant" -> "zh-hk"
        "en" -> "en"
        "ja" -> "ja"
        "ko" -> "ko"
        "pt-BR" -> "pt"
        else -> "zh-cn"
    }

    CaptchaEngine.YIDUN -> when (language) {
        "zh-Hant" -> "zh-TW"
        "en" -> "en"
        "ja" -> "ja"
        "ko" -> "ko"
        "pt-BR" -> "pt"
        else -> "zh-CN"
    }

    CaptchaEngine.DINGXIANG -> when {
        language == "zh-Hant" -> "zh-TW"
        language != null && language.startsWith("zh") -> "zh-CN"
        else -> "en"
    }

    CaptchaEngine.TURNSTILE -> when {
        language == "zh-Hans" -> "zh-CN"
        language == "zh-Hant" -> "zh-TW"
        language != null && language in CAPTCHA_PASSTHROUGH_LANGUAGES -> language
        else -> "auto"
    }

    CaptchaEngine.RECAPTCHA, CaptchaEngine.HCAPTCHA -> when {
        language == "zh-Hans" -> "zh-CN"
        language == "zh-Hant" -> "zh-TW"
        language != null && language in CAPTCHA_PASSTHROUGH_LANGUAGES -> language
        else -> "zh-CN"
    }
}

/**
 * Build the vendor option object for [engine], mirroring each frame's `run({ config, language,
 * theme })` body.
 *
 * Faithful details worth keeping:
 *  - `appId` / `captchaId` / `siteKey` and the optional `aidEncrypted` / `action` / `cData`
 *    are trimmed before the emptiness test, so `"  "` counts as missing;
 *  - enum-ish options (`mode`, `style`, `size`, `region`, `mirror`) are compared **untrimmed**
 *    and case-sensitively, falling back to the upstream default;
 *  - `dingxiang` gets `width: "320px"` and `protocol: "https"` hard-coded and no theme;
 *  - `turnstile` gets `size: "flexible"`, `response-field: "false"`, `retry: "never"`,
 *    `refresh-expired: "auto"`;
 *  - `hcaptcha` / `recaptcha` map `size: "compact"` else `"normal"`.
 */
fun captchaOptions(engine: CaptchaEngine, request: CaptchaFrameRequest): CaptchaOptionsResult {
    val config = request.config
    fun value(key: String): String? = config[key]
    fun trimmed(key: String): String = config[key]?.trim().orEmpty()
    val language = captchaLanguageOption(engine, request.language)

    return when (engine) {
        CaptchaEngine.TCAPTCHA -> {
            val appId = trimmed("appId")
            if (appId.isEmpty()) return CaptchaOptionsResult.MissingRequiredConfig("appId")
            val options = linkedMapOf(
                "userLanguage" to language,
                "enableDarkMode" to (captchaThemeOption(engine, request.theme) ?: "false"),
                "needFeedBack" to "false",
            )
            val aidEncrypted = trimmed("aidEncrypted")
            if (aidEncrypted.isNotEmpty()) options["aidEncrypted"] = aidEncrypted
            CaptchaOptionsResult.Ok(options)
        }

        CaptchaEngine.YIDUN -> {
            val captchaId = trimmed("captchaId")
            if (captchaId.isEmpty()) return CaptchaOptionsResult.MissingRequiredConfig("captchaId")
            val mode = value("mode")?.takeIf { it in CAPTCHA_YIDUN_MODES } ?: "popup"
            CaptchaOptionsResult.Ok(
                linkedMapOf(
                    "captchaId" to captchaId,
                    "element" to "#captcha",
                    "mode" to mode,
                    "width" to "320px",
                    "protocol" to "https",
                    "lang" to language,
                    "theme" to (captchaThemeOption(engine, request.theme) ?: "light"),
                ),
            )
        }

        CaptchaEngine.DINGXIANG -> {
            val appId = trimmed("appId")
            if (appId.isEmpty()) return CaptchaOptionsResult.MissingRequiredConfig("appId")
            val style = value("style")?.takeIf { it in CAPTCHA_DINGXIANG_STYLES } ?: "popup"
            CaptchaOptionsResult.Ok(
                linkedMapOf(
                    "appId" to appId,
                    "style" to style,
                    "language" to language,
                ),
            )
        }

        CaptchaEngine.TURNSTILE -> {
            val siteKey = trimmed("siteKey")
            if (siteKey.isEmpty()) return CaptchaOptionsResult.MissingRequiredConfig("siteKey")
            val options = linkedMapOf(
                "sitekey" to siteKey,
                "theme" to (captchaThemeOption(engine, request.theme) ?: "auto"),
                "language" to language,
                "size" to "flexible",
                "response-field" to "false",
                "retry" to "never",
                "refresh-expired" to "auto",
            )
            val action = trimmed("action")
            if (action.isNotEmpty()) options["action"] = action
            val cData = trimmed("cData")
            if (cData.isNotEmpty()) options["cData"] = cData
            CaptchaOptionsResult.Ok(options)
        }

        CaptchaEngine.RECAPTCHA -> {
            val siteKey = trimmed("siteKey")
            if (siteKey.isEmpty()) return CaptchaOptionsResult.MissingRequiredConfig("siteKey")
            CaptchaOptionsResult.Ok(
                linkedMapOf(
                    "sitekey" to siteKey,
                    "theme" to (captchaThemeOption(engine, request.theme) ?: "light"),
                    "size" to if (value("size") == "compact") "compact" else "normal",
                ),
            )
        }

        CaptchaEngine.HCAPTCHA -> {
            val siteKey = trimmed("siteKey")
            if (siteKey.isEmpty()) return CaptchaOptionsResult.MissingRequiredConfig("siteKey")
            CaptchaOptionsResult.Ok(
                linkedMapOf(
                    "sitekey" to siteKey,
                    "theme" to (captchaThemeOption(engine, request.theme) ?: "light"),
                    "size" to if (value("size") == "compact") "compact" else "normal",
                ),
            )
        }
    }
}

private val CAPTCHA_YIDUN_MODES: Set<String> = setOf("popup", "embed", "float", "bind")
private val CAPTCHA_DINGXIANG_STYLES: Set<String> = setOf("popup", "embed", "inline", "oneclick")

/**
 * Vendor script URL a frame loads, including the query parameters the frame appends.
 *
 * `hl` is percent-encoded with [encodeCaptchaQueryParam]; for the closed language set produced by
 * [captchaLanguageOption] every character is unreserved, so this matches upstream
 * `encodeURIComponent` byte-for-byte.
 */
fun captchaScriptUrl(
    engine: CaptchaEngine,
    request: CaptchaFrameRequest = CaptchaFrameRequest(),
): String = when (engine) {
    CaptchaEngine.TCAPTCHA ->
        if (request.config["region"] == "global") {
            "https://ca.turing.captcha.qcloud.com/TJCaptcha-global.js"
        } else {
            "https://turing.captcha.qcloud.com/TJCaptcha.js"
        }

    CaptchaEngine.YIDUN -> "https://cstaticdun.126.net/load.min.js"
    CaptchaEngine.DINGXIANG -> "https://cdn.dingxiang-inc.com/ctu-group/captcha-ui/index.js"
    CaptchaEngine.TURNSTILE -> "https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit"

    CaptchaEngine.RECAPTCHA -> {
        val host = if (request.config["mirror"] == "google") "https://www.google.com" else "https://www.recaptcha.net"
        val language = captchaLanguageOption(engine, request.language)
        "$host/recaptcha/api.js?render=explicit&onload=__a2aRecaptchaReady&hl=${encodeCaptchaQueryParam(language)}"
    }

    CaptchaEngine.HCAPTCHA -> {
        val language = captchaLanguageOption(engine, request.language)
        "https://js.hcaptcha.com/1/api.js?render=explicit&onload=__a2aHcaptchaReady&hl=${encodeCaptchaQueryParam(language)}"
    }
}

/**
 * Terminal outcome a frame reports over its `MessagePort`.
 *
 * `ready` is not terminal but shares the wire vocabulary, so it lives here too. Exactly one
 * terminal outcome is ever delivered; see [CaptchaSettlement].
 */
sealed interface CaptchaOutcome {
    /** Widget constructed and shown; more events may follow. */
    data object Ready : CaptchaOutcome

    /** Verification succeeded. [fields] are the exact payload keys the parent expects. */
    data class Verified(val fields: Map<String, String>) : CaptchaOutcome

    /** User dismissed the challenge. */
    data object Closed : CaptchaOutcome

    /** Failure. [code] is already truncated by [captchaEventCode]. */
    data class Failed(val code: String) : CaptchaOutcome
}

/** `verified` payload for the token-only engines (turnstile, recaptcha, hcaptcha, dingxiang). */
fun captchaVerifiedToken(token: String): CaptchaOutcome.Verified =
    CaptchaOutcome.Verified(mapOf("token" to token))

/**
 * tcaptcha result mapping (`TencentCaptcha` callback):
 * `ret == 0` with a truthy `ticket` and `randstr` -> verified `{ticket, randstr}`; `ret == 2` ->
 * closed; anything else (including a `null` result) -> failed with the optional vendor
 * `errorCode`. JS truthiness means only absent/empty strings are rejected: a whitespace-only
 * string is still accepted upstream, so it is here too.
 */
fun captchaTcaptchaOutcome(
    ret: Int?,
    ticket: String?,
    randstr: String?,
    errorCode: String? = null,
): CaptchaOutcome = when {
    ret == 0 && !ticket.isNullOrEmpty() && !randstr.isNullOrEmpty() ->
        CaptchaOutcome.Verified(mapOf("ticket" to ticket, "randstr" to randstr))

    ret == 2 -> CaptchaOutcome.Closed
    else -> CaptchaOutcome.Failed(captchaEventCode(errorCode))
}

/**
 * Yidun `onVerify(err, data)`: a verification error is swallowed upstream (no event, the frame
 * stays pending until close/timeout), a blank `validate` likewise produces nothing. `token` is
 * only included when it is a non-empty string.
 */
fun captchaYidunVerified(validate: String?, token: String?, hasError: Boolean = false): CaptchaOutcome.Verified? {
    if (hasError) return null
    if (validate.isNullOrEmpty()) return null
    val fields = LinkedHashMap<String, String>()
    fields["validate"] = validate
    if (!token.isNullOrEmpty()) fields["token"] = token
    return CaptchaOutcome.Verified(fields)
}

/**
 * Dingxiang `success(token)`: absent/empty token -> `error: empty`, otherwise verified `{token}`.
 * Upstream tests `typeof token === 'string' && token`, so only the empty string is falsy and a
 * whitespace-only token is forwarded as-is.
 */
fun captchaDingxiangSuccess(token: String?): CaptchaOutcome =
    if (token.isNullOrEmpty()) CaptchaOutcome.Failed(CaptchaFailures.EMPTY) else captchaVerifiedToken(token)

/**
 * First-outcome-wins latch that mirrors the frames' `settled` flag: every callback checks it and
 * the first terminal outcome wins, so a late error can never overwrite an earlier verification
 * (and vice versa). [Ready] is not gated by this latch.
 */
class CaptchaSettlement {
    /** `true` once a terminal outcome has been accepted. */
    var isSettled: Boolean = false
        private set

    /**
     * Accept a terminal [outcome] unless one was already accepted.
     * @return [outcome] when accepted, `null` when the frame was already settled.
     * @throws IllegalArgumentException if [outcome] is [CaptchaOutcome.Ready]; readiness is posted
     *   independently and must never latch the frame.
     */
    fun accept(outcome: CaptchaOutcome): CaptchaOutcome? {
        require(outcome !is CaptchaOutcome.Ready) { "ready is not a terminal outcome" }
        if (isSettled) return null
        isSettled = true
        return outcome
    }
}

/**
 * The `agent2api-plugin-captcha-connect` handshake and event vocabulary shared by all six frames.
 *
 * Every frame guards its listener identically:
 * `if (started || event.source !== parent || event.data?.type !== '...' || !channel ||
 *  event.data.channel !== channel || !event.ports[0]) return;`
 */
object CaptchaFrameProtocol {
    /** Wire value of the connect message type. */
    const val CONNECT_TYPE: String = CAPTCHA_FRAME_CONNECT_TYPE

    /** Query parameter carrying the channel token. */
    const val CHANNEL_PARAM: String = CAPTCHA_FRAME_CHANNEL_PARAM

    /** Vendor script load budget, milliseconds. */
    const val SCRIPT_TIMEOUT_MS: Int = CAPTCHA_FRAME_SCRIPT_TIMEOUT_MS

    /** Maximum reported error-code length, UTF-16 code units. */
    const val MAX_EVENT_CODE_LENGTH: Int = CAPTCHA_FRAME_MAX_EVENT_CODE_LENGTH

    /** Event types a frame posts. */
    enum class EventType(val wireValue: String) {
        READY("ready"),
        VERIFIED("verified"),
        CLOSE("close"),
        ERROR("error"),
    }

    /**
     * Whether a `message` event may take over the frame. All six conditions are upstream's:
     * the handshake must not have started, the source must be the parent window, the type must
     * be [CONNECT_TYPE], the frame must have a channel from its URL, the message channel must
     * equal it, and a `MessagePort` must be transferred.
     *
     * @param started `true` once a connect message was already accepted (single-shot).
     * @param fromParent `true` iff `event.source === parent`.
     * @param messageType payload `type`, `null` when absent.
     * @param messageChannel payload `channel`, `null` when absent.
     * @param frameChannel channel from the frame URL, `null`/empty when missing (falsy upstream).
     * @param hasPort `true` iff `event.ports[0]` exists.
     */
    fun acceptsConnect(
        started: Boolean,
        fromParent: Boolean,
        messageType: String?,
        messageChannel: String?,
        frameChannel: String?,
        hasPort: Boolean,
    ): Boolean {
        if (started) return false
        if (!fromParent) return false
        if (messageType != CONNECT_TYPE) return false
        if (frameChannel.isNullOrEmpty()) return false
        if (messageChannel != frameChannel) return false
        return hasPort
    }

    /**
     * Truncate an error code to [MAX_EVENT_CODE_LENGTH] the way upstream `String(code).slice(0, 32)`
     * does, with one deliberate deviation: when the cut would split a surrogate pair the result
     * backs off one code unit instead of emitting a lone surrogate, which cannot be encoded to
     * UTF-8 by the Android side. `null` becomes `""` (upstream `String(null)` would say `"null"`,
     * but every call site guards with `code ? ... : ''`).
     */
    fun eventCode(raw: String?): String {
        if (raw == null) return ""
        if (raw.length <= MAX_EVENT_CODE_LENGTH) return raw
        var end = MAX_EVENT_CODE_LENGTH
        if (Character.isHighSurrogate(raw[end - 1])) end -= 1
        return raw.substring(0, end)
    }
}

/** Top-level alias of [CaptchaFrameProtocol.eventCode]. */
fun captchaEventCode(raw: String?): String = CaptchaFrameProtocol.eventCode(raw)

/**
 * Teardown a frame performs on `pagehide`, per engine. Upstream closes the port unconditionally
 * and additionally destroys/removes/hides the widget where the vendor SDK allows it.
 */
enum class CaptchaTeardown {
    /** `instance.destroy()` then close the port (tcaptcha, yidun). */
    DESTROY_INSTANCE,

    /** `turnstile.remove(widgetId)` then close the port. */
    REMOVE_WIDGET,

    /** `instance.hide()` then close the port. */
    HIDE_INSTANCE,

    /** Nothing to release; only close the port (recaptcha, hcaptcha). */
    CLOSE_PORT,
    ;

    companion object {
        /** Teardown upstream performs for [engine]. */
        fun forEngine(engine: CaptchaEngine): CaptchaTeardown = when (engine) {
            CaptchaEngine.TCAPTCHA, CaptchaEngine.YIDUN -> DESTROY_INSTANCE
            CaptchaEngine.TURNSTILE -> REMOVE_WIDGET
            CaptchaEngine.DINGXIANG -> HIDE_INSTANCE
            CaptchaEngine.RECAPTCHA, CaptchaEngine.HCAPTCHA -> CLOSE_PORT
        }
    }
}

/**
 * Escaping / URL helpers for the Android side, which has no server-side template and must build
 * the frame URL (or, for `loadDataWithBaseURL`, inject the channel into the document) itself.
 */

/** Escape text for an HTML text node: `& < > " '`. */
fun escapeCaptchaHtmlText(value: String): String = buildString(value.length + 8) {
    for (ch in value) {
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&#39;")
            else -> append(ch)
        }
    }
}

/**
 * Escape text for a quoted HTML attribute. Uses the same entity set as
 * [escapeCaptchaHtmlText], which already covers both quote styles and therefore round-trips
 * inside single- or double-quoted attributes.
 */
fun escapeCaptchaHtmlAttribute(value: String): String = escapeCaptchaHtmlText(value)

/**
 * Render [value] as a double-quoted JavaScript string literal, safe inside an inline `<script>`.
 *
 * `"` `\` and the C0/C1 control characters are escaped; `<`, `>` and `&` become `\x3C`, `\x3E`,
 * `\x26` so the literal can never terminate the surrounding script element (`</script>`); the
 * line separators U+2028/U+2029 are escaped because older JS engines treat them as line breaks.
 * The returned literal includes both quotes.
 */
fun captchaJsStringLiteral(value: String): String {
    val out = StringBuilder(value.length + 2)
    out.append('"')
    var index = 0
    while (index < value.length) {
        val cp = value.codePointAt(index)
        index += Character.charCount(cp)
        when {
            cp == '"'.code -> out.append("\\\"")
            cp == '\\'.code -> out.append("\\\\")
            cp == '<'.code -> out.append("\\x3C")
            cp == '>'.code -> out.append("\\x3E")
            cp == '&'.code -> out.append("\\x26")
            cp == '\n'.code -> out.append("\\n")
            cp == '\r'.code -> out.append("\\r")
            cp == '\t'.code -> out.append("\\t")
            cp == 0x2028 -> out.append("\\u2028")
            cp == 0x2029 -> out.append("\\u2029")
            cp < 0x20 || cp == 0x7F -> out.append("\\u").append(cp.toString(16).padStart(4, '0'))
            else -> out.appendCodePoint(cp)
        }
    }
    out.append('"')
    return out.toString()
}

private const val CAPTCHA_PERCENT_HEX: String = "0123456789ABCDEF"

/**
 * Percent-encode a value for use as a query parameter: RFC 3986 unreserved characters
 * (`A-Z a-z 0-9 - _ . ~`) stay literal, everything else becomes uppercase `%HH` of its UTF-8
 * bytes. Unlike `java.net.URLEncoder` a space becomes `%20`, not `+`, which is what a URL path
 * consumer expects.
 */
fun encodeCaptchaQueryParam(value: String): String {
    val bytes = value.toByteArray(Charsets.UTF_8)
    val out = StringBuilder(bytes.size)
    for (byte in bytes) {
        val code = byte.toInt() and 0xFF
        val ch = code.toChar()
        val unreserved = ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
            ch == '-' || ch == '_' || ch == '.' || ch == '~'
        if (unreserved) {
            out.append(ch)
        } else {
            out.append('%').append(CAPTCHA_PERCENT_HEX[code shr 4]).append(CAPTCHA_PERCENT_HEX[code and 0x0F])
        }
    }
    return out.toString()
}

/**
 * Path + query of a frame document for [engine], with the channel token encoded:
 * `/plugin-captcha/frame/tcaptcha?channel=<encoded>`.
 */
fun captchaFramePath(engine: CaptchaEngine, channel: String): String =
    CAPTCHA_FRAME_ROUTE_PREFIX + engine.wireName + "?" + CAPTCHA_FRAME_CHANNEL_PARAM + "=" +
        encodeCaptchaQueryParam(channel)

/**
 * Decode a frame's `location.search` the way `new URLSearchParams(location.search).get('channel')`
 * does: `+` is a space, `%HH` is percent-decoded, the first matching key wins, a present but
 * empty value yields `""` (which the handshake guard treats as missing), and a missing key
 * yields `null`. Malformed escapes are kept literally.
 */
fun captchaChannelFromQuery(query: String?): String? {
    if (query.isNullOrEmpty()) return null
    val body = if (query.startsWith("?")) query.substring(1) else query
    for (pair in body.split('&')) {
        if (pair.isEmpty()) continue
        val equals = pair.indexOf('=')
        val rawName = if (equals < 0) pair else pair.substring(0, equals)
        if (decodeCaptchaFormComponent(rawName) != CAPTCHA_FRAME_CHANNEL_PARAM) continue
        return if (equals < 0) "" else decodeCaptchaFormComponent(pair.substring(equals + 1))
    }
    return null
}

private fun decodeCaptchaFormComponent(raw: String): String {
    if (raw.indexOf('%') < 0 && raw.indexOf('+') < 0) return raw
    val bytes = java.io.ByteArrayOutputStream(raw.length)
    var index = 0
    while (index < raw.length) {
        val ch = raw[index]
        if (ch == '+') {
            bytes.write(' '.code)
            index += 1
            continue
        }
        if (ch == '%' && index + 2 < raw.length) {
            val high = Character.digit(raw[index + 1], 16)
            val low = Character.digit(raw[index + 2], 16)
            if (high >= 0 && low >= 0) {
                bytes.write((high shl 4) or low)
                index += 3
                continue
            }
        }
        val cp = raw.codePointAt(index)
        val width = Character.charCount(cp)
        bytes.write(raw.substring(index, index + width).toByteArray(Charsets.UTF_8))
        index += width
    }
    return String(bytes.toByteArray(), Charsets.UTF_8)
}

/**
 * Structural analyser for a frame CSP. Upstream's own test asserts the same invariants by hand
 * (`default-src 'none'`, `base-uri 'none'`, `form-action 'none'`, `object-src 'none'`, no
 * `'self'`); this makes them re-checkable on any CSP string, including a future one added for a
 * new engine.
 */
object CaptchaContentSecurity {
    /** Directives that must exist and must contain exactly `'none'`. */
    private val LOCKED_DIRECTIVES: List<String> = listOf("default-src", "base-uri", "form-action", "object-src")

    /** Parse a CSP into directive name -> source list (order preserved, names lower-cased). */
    fun directives(csp: String): Map<String, List<String>> {
        val out = LinkedHashMap<String, MutableList<String>>()
        for (directive in csp.split(';')) {
            val parts = directive.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (parts.isEmpty()) continue
            out.getOrPut(parts.first().lowercase()) { mutableListOf() }.addAll(parts.drop(1))
        }
        return out.mapValues { it.value.toList() }
    }

    /** Sources of one directive, or an empty list when absent. */
    fun sources(csp: String, directive: String): List<String> =
        directives(csp)[directive.lowercase()].orEmpty()

    /**
     * Invariants a hosted frame CSP must keep. Returns the violated ones in a fixed order:
     * `"<directive>-missing-none"`, `"grants-self"`, `"allows-unsafe-eval"`, `"wildcard-source"`.
     * An empty list means the CSP satisfies the lockdown contract.
     */
    fun violations(csp: String): List<String> {
        val parsed = directives(csp)
        val out = mutableListOf<String>()
        for (name in LOCKED_DIRECTIVES) {
            val sources = parsed[name]
            if (sources == null || sources.none { it == "'none'" }) out += "$name-missing-none"
        }
        val allSources = parsed.values.flatten()
        if (allSources.any { it == "'self'" }) out += "grants-self"
        if (allSources.any { it == "'unsafe-eval'" }) out += "allows-unsafe-eval"
        if (allSources.any { it == "*" }) out += "wildcard-source"
        return out
    }
}

/** Base style shared by every frame: transparent, edge-to-edge, no scrollbars. */
private const val CAPTCHA_CSS_BASE: String =
    "html,body{margin:0;padding:0;width:100%;height:100%;overflow:hidden;background:transparent}"

/** yidun / dingxiang: centred `#captcha` block. */
private const val CAPTCHA_CSS_CENTERED_CAPTCHA: String =
    "body{display:flex;align-items:center;justify-content:center}" +
        "#captcha{display:flex;align-items:center;justify-content:center;width:100%;min-height:60px}"

/** turnstile: centred flexible `#widget` with 16px padding. */
private const val CAPTCHA_CSS_CENTERED_WIDGET_PADDED_16: String =
    "body{display:flex;align-items:center;justify-content:center;padding:16px;box-sizing:border-box}" +
        "#widget{width:100%;max-width:360px;min-height:65px;display:flex;align-items:center;justify-content:center}"

/** recaptcha / hcaptcha: centred `#widget` with 12px padding. */
private const val CAPTCHA_CSS_CENTERED_WIDGET_PADDED_12: String =
    "body{display:flex;align-items:center;justify-content:center;padding:12px;box-sizing:border-box}" +
        "#widget{display:flex;align-items:center;justify-content:center}"
