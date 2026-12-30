package com.agent2api.core

/**
 * 短信验证码登录「挑战 / 校验 / 过期 / 重发 / 尝试次数」策略的纯 Kotlin 内核（v3.7.8 移植）。
 *
 * 逐条对齐上游 `desktop-tauri/src-tauri/server/src/server/core/login/` 下的纯策略部分：
 *  - `sms_contract.rs:30-85`：`SmsConfig::validate` / `phone` / `code`（声明校验与手机号、验证码归一化）；
 *  - `sms/challenge.rs:8-74`：`valid_id_token` / `valid_compact_text` / `valid_non_control_text` 与
 *    11 种人机验证的声明校验；
 *  - `sms/challenge.rs:76-126`：各验证引擎的应答校验（`check_*_response`）；
 *  - `sms/challenge.rs:128-142`：`captcha_type_allowed` 的插件能力映射；
 *  - `sms/challenge.rs:144-283`：`Challenge` 枚举的 `supports_initial` / `kind_name` / `validate` / `check`；
 *  - `sms/limits.rs:15-68`：`reserve` / `challenge_ready` / `extend` / `reset_retry`（15 分钟窗口、5 次尝试、
 *    4096 条目上限、`sha256(provider\0country\0phone)` 键）；
 *  - `sms.rs:175-186`：`snapshot` 的 `expired` / `retryAfterSeconds` / `expiresAfterSeconds` 取整；
 *  - `sms.rs:188-410`：`submit` 的 `change_phone` / `send` / `verify` 三条状态转移；
 *  - `sms.rs:412-417`：`check_ticket`（对象 + 序列化后 ≤ 64 KiB）。
 *
 * 纯 Kotlin：无 I/O、无网络、无数据库、无 Android 依赖、**不读系统时钟**。「现在」一律由调用方以
 * `nowMs` 显式传入，同一调用序列恒得同一结果；需要随机量的地方（`nonce()` 生成的 `step`/`flow`）改为
 * 调用方注入，从而可独立单测。本文件不依赖 kotlinx.serialization，因此插件 JSON 用
 * [SmsCaptchaReply] / `Map<String, Any?>` 建模（见 `SmsLoginError` 与报告 `sub-3f70-sms-challenge-v378.md`
 * 「未接线项」）。
 *
 * 与 Rust 的差异均集中在「无法在纯 Kotlin 里复刻的运行时外壳」，逐项记在
 * `android/.scratch/team/reports/sub-3f70-sms-challenge-v378.md`：
 *  - `GatewayError` → [SmsLoginError]（同样的 status + 中文文案，接线处一行 `GatewayError(status, message)` 即可）；
 *  - 全局静态 `table()` + `Mutex` + `try_acquire_owned` 并发槽（64）→ 每个 [SmsSendLimits] 实例自持表，
 *    并发由调用方同步；`Semaphore` 的 429「正在等待的短信登录过多」属运行时资源，未移植；
 *  - `CancellationToken` / `Cleanup` / `tokio::spawn` 超时任务 → 只保留 [SmsLoginSession.deadlineMs] 与
 *    [SmsLoginSession.cancel] 两个纯状态位；
 *  - `getrandom` 随机 nonce → 调用方传入 `newStep`（本文件不做随机）。
 *
 * 字符串长度语义与 Rust 一致：`.len()` 是 **UTF-8 字节数**（用 [smsUtf8Length] 复刻），只有
 * `inputs.name.chars().count()` 是字符数（用 [smsCodePointCount] 复刻）。`trim()` 也按 Rust 的
 * Unicode White_Space 近似（[smsTrim]，额外去掉 Java `isSpaceChar` 覆盖的 NBSP 等）。
 */

// ----------------------------------------------------------------------
// 常量（上游同名字面量）
// ----------------------------------------------------------------------

/** Codar 提供商的默认 alicom4 验证 id（`sms/challenge.rs:6`）。 */
const val ALICOM4_CODAR_CAPTCHA_ID: String = "bb7f810ecc9f6d21dcf72bcae120c8c5"

/** 单次登录会话的存活上限（`core/login.rs:51` `LOGIN_TIMEOUT_MS = 5 * 60 * 1000`）。 */
const val SMS_LOGIN_TIMEOUT_MS: Long = 300_000L

/** 验证码最多可尝试次数（`sms.rs:340` 与 `sms.rs:180` 的 `>= 5`）。 */
const val SMS_MAX_VERIFY_ATTEMPTS: Int = 5

/** 发送限制的滑动窗口长度（`sms/limits.rs:34` `now + 900_000`）。 */
const val SMS_LIMITS_WINDOW_MS: Long = 900_000L

/** 发送限制表最多跟踪的三元组数（`sms/limits.rs:31` `table.len() >= 4096`）。 */
const val SMS_LIMITS_MAX_ENTRIES: Int = 4096

/** 同一窗口内允许的发送/挑战次数（`sms/limits.rs:37/:49` `attempts >= 5`）。 */
const val SMS_LIMITS_MAX_ATTEMPTS: Int = 5

/** 插件返回 ticket 的序列化字节上限（`sms.rs:413` `64 * 1024`）。 */
const val SMS_MAX_TICKET_BYTES: Int = 64 * 1024

/** `sms_contract.rs:34-40` 的声明范围。 */
const val SMS_MIN_PHONE_LENGTH: Int = 1
const val SMS_MAX_PHONE_LENGTH: Int = 32
const val SMS_MIN_CODE_LENGTH: Int = 1
const val SMS_MAX_CODE_LENGTH: Int = 16
const val SMS_MIN_RESEND_SECONDS: Long = 1L
const val SMS_MAX_RESEND_SECONDS: Long = 3_600L
const val SMS_MIN_EXPIRES_SECONDS: Long = 30L
const val SMS_MAX_EXPIRES_SECONDS: Long = 900L
const val SMS_MAX_COUNTRY_CODES: Int = 256

/** 单次提交的输入长度上限（`sms.rs:191-195`）。 */
const val SMS_MAX_PHONE_INPUT_BYTES: Int = 32
const val SMS_MAX_COUNTRY_INPUT_BYTES: Int = 6
const val SMS_MAX_CODE_INPUT_BYTES: Int = 16
const val SMS_MAX_NAME_CODE_POINTS: Int = 100

// ----------------------------------------------------------------------
// 错误类型
// ----------------------------------------------------------------------

/**
 * 短信登录策略错误，携带与上游 `GatewayError::with_status` 完全一致的 HTTP 状态码与中文文案。
 *
 * 上游返回 `Result<_, GatewayError>`；本文件返回 `Result.failure(SmsLoginError)`，
 * 接线层用 `GatewayError(status, message)` 一比一转换即可（文案已逐字对齐上游）。
 */
class SmsLoginError(
    val status: Int,
    message: String,
) : Exception(message) {
    companion object {
        fun badRequest(message: String): SmsLoginError = SmsLoginError(400, message)

        fun conflict(message: String): SmsLoginError = SmsLoginError(409, message)

        fun tooMany(message: String): SmsLoginError = SmsLoginError(429, message)

        /** 插件声明/返回值无效（上游大量 `with_status(502, ...)`）。 */
        fun upstream(message: String): SmsLoginError = SmsLoginError(502, message)
    }
}

// ----------------------------------------------------------------------
// 人机验证应答（插件回传的 `serde_json::Value`）
// ----------------------------------------------------------------------

/**
 * 插件回传的人机验证结果，对应上游 `serde_json::Value` 中本契约会用到的三类形态。
 *
 * `as_str()` 语义：只有 [Fields] 里值为 [String] 的字段才算字符串；数字/布尔/null 一律视为「不是字符串」。
 */
sealed interface SmsCaptchaReply {
    /** JSON `null`（`sms.rs:210/:243` 用 `is_null()` 判断「没有提交验证结果」）。 */
    data object Null : SmsCaptchaReply

    /** JSON 对象。 */
    data class Fields(val values: Map<String, Any?>) : SmsCaptchaReply {
        constructor(vararg pairs: Pair<String, Any?>) : this(pairs.toMap())
    }

    /** 数组 / 数字 / 字符串 / 布尔等「非对象也非 null」的值；所有按对象校验的引擎都会失败。 */
    data object NotAnObject : SmsCaptchaReply
}

// ----------------------------------------------------------------------
// Challenge（`sms/challenge.rs:144-283`）
// ----------------------------------------------------------------------

/**
 * 短信登录用的人机验证声明，等价上游 `Challenge` 枚举（`sms/challenge.rs:144-206`）。
 *
 * 字段名与序列化名保持一致：`captchaId` / `sceneId` / `appId` / `aidEncrypted` / `riskType` /
 * `siteKey` / `cData` 在 Kotlin 侧写成 camelCase 属性，接线解析 JSON 时直接用这些名字。
 */
sealed interface SmsChallenge {
    /** 上游 `kind_name()`（`sms/challenge.rs:213-227`）。 */
    val kindName: String
        get() = when (this) {
            is Geetest -> "geetest"
            is Alicom4 -> "alicom4"
            is Aliyun -> "aliyun"
            is Tcaptcha -> "tcaptcha"
            is Geetest4 -> "geetest4"
            is Yidun -> "yidun"
            is Dingxiang -> "dingxiang"
            is Turnstile -> "turnstile"
            is Recaptcha -> "recaptcha"
            is Hcaptcha -> "hcaptcha"
            is External -> "external"
        }

    /**
     * 上游 `supports_initial()`（`sms/challenge.rs:209-211`）：`geetest` 与 `external` 不能作为
     * 短信发送前的人机验证（前者需要先拿到 `gt`/`challenge`，后者由插件自行跳转）。
     */
    val supportsInitial: Boolean
        get() = this !is Geetest && this !is External

    /**
     * 上游 `allowed_by()`（`sms/challenge.rs:229-231`）：按插件声明的能力集合判断是否被允许。
     * `has` 即 `wasm::has_capability(provider, cap)`。
     */
    fun allowedBy(has: (String) -> Boolean): Boolean = smsCaptchaTypeAllowed(kindName, has)

    /**
     * 上游 `validate()`（`sms/challenge.rs:233-262`）：校验插件声明的**配置**字段；
     * 不合法时返回 502「插件返回的人机验证信息无效」。
     */
    fun validate(): Result<Unit> {
        val valid = when (this) {
            is Geetest -> !gt.isEmpty() && smsUtf8Length(gt) <= 128 &&
                !challenge.isEmpty() && smsUtf8Length(challenge) <= 256
            is Alicom4 -> smsValidIdToken(captchaId, 128)
            is Aliyun -> (protocol == null || protocol == "v2" || protocol == "v3") &&
                smsValidCompactText(prefix, 256) &&
                smsValidCompactText(sceneId, 256) &&
                smsValidCompactText(region, 32)
            is Tcaptcha -> smsValidIdToken(appId, 64) &&
                (aidEncrypted == null || smsValidCompactText(aidEncrypted, 2048)) &&
                (region == null || region == "cn" || region == "global")
            is Geetest4 -> smsValidIdToken(captchaId, 128) &&
                (riskType == null || riskType in setOf("slide", "word", "icon", "space", "ai", "match"))
            is Yidun -> smsValidIdToken(captchaId, 128) &&
                (mode == null || mode in setOf("popup", "embed", "float", "bind"))
            is Dingxiang -> smsValidIdToken(appId, 128) &&
                (style == null || style in setOf("popup", "embed", "inline", "oneclick"))
            is Turnstile -> smsValidIdToken(siteKey, 256) &&
                (action == null || smsValidIdToken(action, 64)) &&
                (cData == null || smsValidIdToken(cData, 255))
            is Recaptcha -> smsValidIdToken(siteKey, 256) &&
                (mirror == null || mirror == "recaptcha.net" || mirror == "google") &&
                (size == null || size == "normal" || size == "compact")
            is Hcaptcha -> smsValidIdToken(siteKey, 256) &&
                (size == null || size == "normal" || size == "compact")
            is External -> smsValidExternalUrl(url)
        }
        return if (valid) {
            Result.success(Unit)
        } else {
            Result.failure(SmsLoginError.upstream("插件返回的人机验证信息无效"))
        }
    }

    /**
     * 上游 `check()`（`sms/challenge.rs:264-283`）：校验插件**回传**的验证结果；
     * 不合法时返回 400「请完成当前步骤的人机验证」。
     */
    fun check(reply: SmsCaptchaReply): Result<Unit> {
        val valid = when (this) {
            is External -> reply is SmsCaptchaReply.Null
            is Alicom4 -> smsCheckAlicom4Response(reply)
            is Geetest4 -> smsCheckAlicom4Response(reply)
            is Aliyun -> smsCheckAliyunResponse(reply)
            is Tcaptcha -> smsCheckTcaptchaResponse(reply)
            is Yidun -> smsCheckYidunResponse(reply)
            is Dingxiang -> smsCheckTokenResponse(reply, 4096)
            is Turnstile -> smsCheckTokenResponse(reply, 4096)
            is Recaptcha -> smsCheckTokenResponse(reply, 8192)
            is Hcaptcha -> smsCheckTokenResponse(reply, 8192)
            is Geetest -> smsCheckGeetestResponse(reply, expectedChallenge = challenge)
        }
        return if (valid) {
            Result.success(Unit)
        } else {
            Result.failure(SmsLoginError.badRequest("请完成当前步骤的人机验证"))
        }
    }

    /** 极验 3 代（`gt` + `challenge` 由插件下发）。 */
    data class Geetest(
        val gt: String,
        val challenge: String,
        val success: Boolean = false,
        val newCaptcha: Boolean = false,
    ) : SmsChallenge

    /** 阿里云验证码 2.0（codar）。 */
    data class Alicom4(val captchaId: String) : SmsChallenge

    /** 阿里云「无痕验证」：`prefix` / `sceneId` / `region`，`protocol` 可选 `v2`/`v3`。 */
    data class Aliyun(
        val protocol: String? = null,
        val prefix: String,
        val sceneId: String,
        val region: String,
    ) : SmsChallenge

    /** 腾讯天御。 */
    data class Tcaptcha(
        val appId: String,
        val aidEncrypted: String? = null,
        val region: String? = null,
    ) : SmsChallenge

    /** 极验 4 代。 */
    data class Geetest4(
        val captchaId: String,
        val riskType: String? = null,
    ) : SmsChallenge

    /** 网易易盾。 */
    data class Yidun(
        val captchaId: String,
        val mode: String? = null,
    ) : SmsChallenge

    /** 顶象。 */
    data class Dingxiang(
        val appId: String,
        val style: String? = null,
    ) : SmsChallenge

    /** Cloudflare Turnstile。 */
    data class Turnstile(
        val siteKey: String,
        val action: String? = null,
        val cData: String? = null,
    ) : SmsChallenge

    /** Google reCAPTCHA。 */
    data class Recaptcha(
        val siteKey: String,
        val mirror: String? = null,
        val size: String? = null,
    ) : SmsChallenge

    /** hCaptcha。 */
    data class Hcaptcha(
        val siteKey: String,
        val size: String? = null,
    ) : SmsChallenge

    /** 外部跳转型：插件自己完成验证，短信步骤不接受 payload（`check` 只接受 JSON null）。 */
    data class External(val url: String) : SmsChallenge
}

/** 上游 `captcha_type_allowed`（`sms/challenge.rs:128-142`）。 */
fun smsCaptchaTypeAllowed(kind: String, has: (String) -> Boolean): Boolean = when (kind) {
    "geetest" -> has("login.captcha.geetest.v1")
    "alicom4" -> has("login.sms.alicom4.v1") || has("login.captcha.alicom4.v1")
    "aliyun" -> has("login.captcha.aliyun.v1")
    "tcaptcha" -> has("login.captcha.tcaptcha.v1")
    "geetest4" -> has("login.captcha.geetest4.v1")
    "yidun" -> has("login.captcha.yidun.v1")
    "dingxiang" -> has("login.captcha.dingxiang.v1")
    "turnstile" -> has("login.captcha.turnstile.v1")
    "recaptcha" -> has("login.captcha.recaptcha.v1")
    "hcaptcha" -> has("login.captcha.hcaptcha.v1")
    else -> false
}

// ----------------------------------------------------------------------
// SmsConfig（`sms_contract.rs`）
// ----------------------------------------------------------------------

/** 一个手机区号选项（`sms_contract.rs:23-28`）。 */
data class SmsCountryCode(
    val value: String,
    val label: String,
)

/**
 * 插件声明的短信登录配置（`sms_contract.rs:5-21`，字段名即上游序列化名）。
 *
 * 与上游一致，`validate()` 的顺序是：整体范围检查 → 逐个区号检查 → 初始人机验证检查，
 * 前三处失败文案分别是 502「插件返回的短信登录声明无效」/「插件返回的手机区号声明无效」/
 * 「插件返回的短信初始人机验证不支持」。
 */
data class SmsConfig(
    val phoneLabel: String,
    val phonePlaceholder: String = "",
    val countryCodes: List<SmsCountryCode> = emptyList(),
    val phoneMinLength: Int,
    val phoneMaxLength: Int,
    val codeMinLength: Int,
    val codeMaxLength: Int,
    val resendAfterSeconds: Long,
    val expiresAfterSeconds: Long,
    val challenge: SmsChallenge? = null,
) {
    /** 上游 `SmsConfig::validate`（`sms_contract.rs:31-60`）。 */
    fun validate(): Result<SmsConfig> {
        val label = smsTrim(phoneLabel)
        val invalid = label.isEmpty() || smsUtf8Length(phoneLabel) > 256 || phoneLabel.contains('\u0000') ||
            smsUtf8Length(phonePlaceholder) > 256 || phonePlaceholder.contains('\u0000') ||
            phoneMinLength !in SMS_MIN_PHONE_LENGTH..SMS_MAX_PHONE_LENGTH ||
            phoneMaxLength !in phoneMinLength..SMS_MAX_PHONE_LENGTH ||
            codeMinLength !in SMS_MIN_CODE_LENGTH..SMS_MAX_CODE_LENGTH ||
            codeMaxLength !in codeMinLength..SMS_MAX_CODE_LENGTH ||
            resendAfterSeconds !in SMS_MIN_RESEND_SECONDS..SMS_MAX_RESEND_SECONDS ||
            expiresAfterSeconds !in SMS_MIN_EXPIRES_SECONDS..SMS_MAX_EXPIRES_SECONDS ||
            countryCodes.size > SMS_MAX_COUNTRY_CODES
        if (invalid) return Result.failure(SmsLoginError.upstream("插件返回的短信登录声明无效"))

        val seen = HashSet<String>()
        for (code in countryCodes) {
            val duplicate = !seen.add(code.value)
            val bad = code.value.isEmpty() || smsUtf8Length(code.value) > 6 ||
                !code.value.all { it in '0'..'9' } || duplicate ||
                smsTrim(code.label).isEmpty() || smsUtf8Length(code.label) > 128 ||
                code.label.contains('\u0000')
            if (bad) return Result.failure(SmsLoginError.upstream("插件返回的手机区号声明无效"))
        }

        val challenge = challenge
        if (challenge != null) {
            if (!challenge.supportsInitial) {
                return Result.failure(SmsLoginError.upstream("插件返回的短信初始人机验证不支持"))
            }
            challenge.validate().exceptionOrNull()?.let { return Result.failure(it) }
        }
        return Result.success(this)
    }

    /**
     * 上游 `SmsConfig::phone`（`sms_contract.rs:62-75`）：trim 后按字节长度与纯数字校验手机号，
     * 再按声明校验区号（声明为空时要求请求里的区号也为空）。返回 trim 后的手机号。
     */
    fun phone(rawPhone: String, countryCode: String): Result<String> {
        val phone = smsTrim(rawPhone)
        if (smsUtf8Length(phone) !in phoneMinLength..phoneMaxLength || !phone.all { it in '0'..'9' }) {
            return Result.failure(SmsLoginError.badRequest("请填写正确的手机号"))
        }
        val countryOk = if (countryCodes.isEmpty()) {
            countryCode.isEmpty()
        } else {
            countryCodes.any { it.value == countryCode }
        }
        if (!countryOk) return Result.failure(SmsLoginError.badRequest("请选择有效的手机区号"))
        return Result.success(phone)
    }

    /** 上游 `SmsConfig::code`（`sms_contract.rs:77-85`）：trim 后按字节长度与纯数字校验。 */
    fun code(rawCode: String): Result<String> {
        val code = smsTrim(rawCode)
        if (smsUtf8Length(code) !in codeMinLength..codeMaxLength || !code.all { it in '0'..'9' }) {
            return Result.failure(SmsLoginError.badRequest("请填写正确的验证码"))
        }
        return Result.success(code)
    }
}

// ----------------------------------------------------------------------
// 发送限制（`sms/limits.rs`）
// ----------------------------------------------------------------------

/** 一次发送预约的结果：`allowed = false` 时 `retryAt` 是允许重发的时间戳。 */
data class SmsReservation(
    val allowed: Boolean,
    val retryAt: Long,
)

/**
 * 短信发送限制表（`sms/limits.rs:15-68` 的纯状态机端口）。
 *
 * 语义完全对齐上游：
 *  - 每次 [reserve] 先剔除「窗口已过且冷却已过」的条目，再按
 *    `sha256(provider\0country\0phone)` 的十六进制键取值；
 *  - 表满 [maxEntries] 且是新键 → 429「短信发送请求过多，请稍后重试」；
 *  - 冷却中 → `(false, retryAt)`（不动尝试次数）；
 *  - 窗口过期 → 重置 `windowUntil` 与 `attempts`；
 *  - 窗口内已用满 [maxAttempts] 次 → `(false, windowUntil)`；
 *  - 否则 `attempts++`、`retryAt = now + cooldown * 1000`、返回 `(true, retryAt)`。
 *
 * 与上游的差异：上游是全局 `static Mutex<HashMap>` + `Semaphore(64)` 并发槽位，
 * 这里每个实例自持一张表（调用方负责同步），并发槽位属运行时资源，未移植。
 */
class SmsSendLimits(
    private val maxEntries: Int = SMS_LIMITS_MAX_ENTRIES,
    private val windowMs: Long = SMS_LIMITS_WINDOW_MS,
    private val maxAttempts: Int = SMS_LIMITS_MAX_ATTEMPTS,
) {
    private class Entry(
        var retryAt: Long,
        var windowUntil: Long,
        var attempts: Int,
    )

    private val table = LinkedHashMap<String, Entry>()

    /** 上游 `limits::reserve`（`sms/limits.rs:26-41`）。 */
    fun reserve(
        provider: String,
        country: String,
        phone: String,
        cooldownSeconds: Long,
        nowMs: Long,
    ): Result<SmsReservation> {
        val iterator = table.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            if (entry.windowUntil <= nowMs && entry.retryAt <= nowMs) iterator.remove()
        }
        val key = smsLimitsKey(provider, country, phone)
        if (table.size >= maxEntries && !table.containsKey(key)) {
            return Result.failure(SmsLoginError.tooMany("短信发送请求过多，请稍后重试"))
        }
        val entry = table.getOrPut(key) { Entry(retryAt = 0L, windowUntil = nowMs + windowMs, attempts = 0) }
        if (entry.retryAt > nowMs) return Result.success(SmsReservation(false, entry.retryAt))
        if (entry.windowUntil <= nowMs) {
            entry.windowUntil = nowMs + windowMs
            entry.attempts = 0
        }
        if (entry.attempts >= maxAttempts) return Result.success(SmsReservation(false, entry.windowUntil))
        entry.attempts += 1
        entry.retryAt = nowMs + cooldownSeconds * 1_000L
        return Result.success(SmsReservation(true, entry.retryAt))
    }

    /**
     * 上游 `limits::challenge_ready`（`sms/limits.rs:43-51`）：插件要求先做人机验证时，只释放
     * **本次尚未发码的预约**（`retryAt == reservedUntil`），并保留「窗口内已用满次数」的冷却。
     */
    fun challengeReady(
        provider: String,
        country: String,
        phone: String,
        reservedUntil: Long,
        nowMs: Long,
    ): Long {
        val entry = table[smsLimitsKey(provider, country, phone)] ?: return reservedUntil
        if (entry.retryAt == reservedUntil) entry.retryAt = nowMs
        return if (entry.attempts >= maxAttempts && entry.windowUntil > nowMs) {
            maxOf(entry.retryAt, entry.windowUntil)
        } else {
            entry.retryAt
        }
    }

    /** 上游 `limits::extend`（`sms/limits.rs:53-59`）：把冷却时间往后推，不缩短。 */
    fun extend(provider: String, country: String, phone: String, retryAt: Long) {
        val entry = table[smsLimitsKey(provider, country, phone)] ?: return
        entry.retryAt = maxOf(entry.retryAt, retryAt)
    }

    /** 上游 `limits::reset_retry`（`sms/limits.rs:61-68`）：登录后二次验证时清掉冷却。 */
    fun resetRetry(provider: String, country: String, phone: String, nowMs: Long) {
        val entry = table[smsLimitsKey(provider, country, phone)] ?: return
        entry.retryAt = nowMs
    }

    /** 诊断用：当前跟踪的条目数（上游无公开接口）。 */
    fun trackedEntryCount(): Int = table.size
}

/**
 * 上游 `limits::key`（`sms/limits.rs:22-24`）：
 * `format!("{:x}", Sha256::digest(format!("{provider}\0{country}\0{phone}")))`。
 */
fun smsLimitsKey(provider: String, country: String, phone: String): String =
    smsSha256Hex("$provider\u0000$country\u0000$phone")

// ----------------------------------------------------------------------
// 登录会话状态机（`sms.rs`）
// ----------------------------------------------------------------------

/** [SmsLoginSession.send] 的成功结果，等价上游塞进 `params` 的字段。 */
data class SmsSendPlan(
    val phone: String,
    val countryCode: String,
    /** 当前轮次的 ticket（尚未发过码时为 null，对应上游 `Value::Null`）。 */
    val ticket: Map<String, Any?>?,
    val captcha: SmsCaptchaReply,
    /** 本次预约的冷却截止时间；后续 [SmsLoginSession.sendCaptcha] 必须原样回传。 */
    val reservedUntil: Long,
)

/** [SmsLoginSession.verify] 的成功结果，等价上游塞进 `params` 的字段。 */
data class SmsVerifyPlan(
    val phone: String,
    val countryCode: String,
    val code: String,
    val ticket: Map<String, Any?>?,
)

/** [SmsLoginSession.snapshot] 的返回值，对应上游 `snapshot` 里的 `sms` 对象（`sms.rs:178-184`）。 */
data class SmsLoginSnapshot(
    val step: String,
    val phone: String,
    val countryCode: String,
    val sent: Boolean,
    /** `sent && (expiresAt <= now || verifyAttempts >= 5)`。 */
    val expired: Boolean,
    /** `((retryAt - now).max(0) + 999) / 1000`。 */
    val retryAfterSeconds: Long,
    /** `((expiresAt - now).max(0) + 999) / 1000`。 */
    val expiresAfterSeconds: Long,
    val message: String,
    val challenge: SmsChallenge?,
    val config: SmsConfig,
    /** 诊断用（上游只把它用于 `expired` 计算，不回显）。 */
    val verifyAttempts: Int,
)

/**
 * 一次短信登录会话的纯状态机（对应上游 `sms.rs:21-38` 的 `Session` 去掉运行时字段）。
 *
 * 所有方法都以 `nowMs` 作为「现在」，先把上游 `with_session` 的可用性判断做完
 * （未取消、未过 [deadlineMs]），再执行状态转移；顺序与上游 `submit`（`sms.rs:188-410`）逐行对应，
 * 因此错误优先级也一致（例如 `verify` 里「已过期」先于「手机号不匹配」，尝试次数检查在验证码格式之后）。
 *
 * 线程安全：与上游 `Mutex<Session>` 对应，本类不加锁，调用方负责串行化（接线层在一个 mutex 内调用即可）。
 */
class SmsLoginSession(
    val flow: String,
    val config: SmsConfig,
    val providerId: String,
    /** 会话存活上限（上游 `logging::now_ms() + LOGIN_TIMEOUT_MS`）。 */
    val deadlineMs: Long,
    initialStep: String,
    private val limits: SmsSendLimits = SmsSendLimits(),
) {
    /** 当前交互步骤标识（上游 `nonce()` 生成；本类由调用方注入）。 */
    var step: String = initialStep
        private set

    var phone: String = ""
        private set

    var countryCode: String = config.countryCodes.firstOrNull()?.value ?: ""
        private set

    var ticket: Map<String, Any?>? = null
        private set

    var challenge: SmsChallenge? = config.challenge
        private set

    var message: String = ""
        private set

    var sent: Boolean = false
        private set

    var retryAt: Long = 0L
        private set

    var expiresAt: Long = 0L
        private set

    var verifyAttempts: Int = 0
        private set

    /** 上游 `session.cancel`（`CancellationToken`）的纯状态位。 */
    var canceled: Boolean = false
        private set

    /** 会话当前是否仍可用（未取消且未过 deadline）。 */
    fun isAvailable(nowMs: Long): Boolean = !canceled && nowMs < deadlineMs

    /** 对应上游 `interrupt`：只置取消位，后续所有操作返回 409。 */
    fun cancel() {
        canceled = true
    }

    /**
     * `change_phone`（`sms.rs:208-229`）：换手机号并清空本轮全部插件侧状态
     * （`cleanup.clear()` 属运行时资源，见报告「未接线项」）。
     */
    fun changePhone(newStep: String, nowMs: Long): Result<Unit> {
        ensureAlive(nowMs).exceptionOrNull()?.let { return Result.failure(it) }
        step = newStep
        phone = ""
        ticket = null
        challenge = config.challenge
        message = ""
        sent = false
        retryAt = 0L
        expiresAt = 0L
        verifyAttempts = 0
        return Result.success(Unit)
    }

    /**
     * `send`（`sms.rs:230-261`）：校验手机号/区号、重发冷却、当前步骤是否要求人机验证，
     * 然后按 [config] 的 `resendAfterSeconds` 向 [SmsSendLimits] 预约。
     *
     * 与上游一致：**即使被限流拒绝，也会先写入 `retryAt` / `phone` / `countryCode`**，
     * 然后才返回 429「短信发送过于频繁，请等待倒计时结束」。
     */
    fun send(
        phoneInput: String,
        countryInput: String,
        captcha: SmsCaptchaReply,
        nowMs: Long,
    ): Result<SmsSendPlan> {
        ensureAlive(nowMs).exceptionOrNull()?.let { return Result.failure(it) }
        val country = smsTrim(countryInput)
        val normalized = config.phone(phoneInput, country).getOrElse { return Result.failure(it) }
        if ((phone.isNotEmpty() && (phone != normalized || countryCode != country)) || retryAt > nowMs) {
            return Result.failure(SmsLoginError.badRequest("请等待重发倒计时结束，或先修改手机号"))
        }
        val required = challenge
        if (required != null) {
            required.check(captcha).exceptionOrNull()?.let { return Result.failure(it) }
        } else if (captcha !is SmsCaptchaReply.Null) {
            return Result.failure(SmsLoginError.badRequest("当前登录步骤不接受人机验证结果"))
        }

        val reservation = limits
            .reserve(providerId, country, normalized, config.resendAfterSeconds, nowMs)
            .getOrElse { return Result.failure(it) }
        retryAt = reservation.retryAt
        phone = normalized
        countryCode = country
        if (reservation.allowed) {
            sent = false
            expiresAt = 0L
        }
        if (!reservation.allowed) {
            return Result.failure(SmsLoginError(429, "短信发送过于频繁，请等待倒计时结束"))
        }
        return Result.success(
            SmsSendPlan(
                phone = normalized,
                countryCode = country,
                ticket = ticket,
                captcha = captcha,
                reservedUntil = reservation.retryAt,
            ),
        )
    }

    /**
     * `SendResult::Sent` 分支（`sms.rs:294-307`）：插件已发码。
     *
     * 规则：`retryAfterSeconds` 必须落在 1–3600、`expiresAfterSeconds` 必须在 30–900，否则 502
     * 「插件返回的短信有效时间无效」；冷却取 `max(retryAfter, resendAfter)`；有效期取
     * `min(expiresAfter, 声明有效期)` 并再与 [deadlineMs] 取小。
     */
    fun sendAccepted(
        ticket: Map<String, Any?>?,
        retryAfterSeconds: Long,
        expiresAfterSeconds: Long,
        newStep: String,
        nowMs: Long,
    ): Result<Unit> {
        ensureAlive(nowMs).exceptionOrNull()?.let { return Result.failure(it) }
        smsCheckTicket(ticket).exceptionOrNull()?.let { return Result.failure(it) }
        if (retryAfterSeconds !in SMS_MIN_RESEND_SECONDS..SMS_MAX_RESEND_SECONDS ||
            expiresAfterSeconds !in SMS_MIN_EXPIRES_SECONDS..SMS_MAX_EXPIRES_SECONDS
        ) {
            return Result.failure(SmsLoginError.upstream("插件返回的短信有效时间无效"))
        }
        this.ticket = ticket
        this.challenge = config.challenge
        this.sent = true
        this.retryAt = nowMs + maxOf(retryAfterSeconds, config.resendAfterSeconds) * 1_000L
        this.expiresAt = minOf(
            nowMs + minOf(expiresAfterSeconds, config.expiresAfterSeconds) * 1_000L,
            deadlineMs,
        )
        limits.extend(providerId, countryCode, phone, this.retryAt)
        this.step = newStep
        this.verifyAttempts = 0
        return Result.success(Unit)
    }

    /**
     * `SendResult::Captcha` 分支（`sms.rs:308-317`）：发码前先要求完成人机验证。
     *
     * `reservedUntil` 必须回传 [SmsSendPlan.reservedUntil]，[SmsSendLimits.challengeReady]
     * 才会释放本次预约（并保留窗口内的尝试次数）。
     */
    fun sendCaptcha(
        ticket: Map<String, Any?>?,
        nextChallenge: SmsChallenge,
        newStep: String,
        reservedUntil: Long,
        nowMs: Long,
    ): Result<Unit> {
        ensureAlive(nowMs).exceptionOrNull()?.let { return Result.failure(it) }
        smsCheckTicket(ticket).exceptionOrNull()?.let { return Result.failure(it) }
        nextChallenge.validate().exceptionOrNull()?.let { return Result.failure(it) }
        this.retryAt = limits.challengeReady(providerId, countryCode, phone, reservedUntil, nowMs)
        this.ticket = ticket
        this.challenge = nextChallenge
        this.sent = false
        this.expiresAt = 0L
        this.step = newStep
        this.verifyAttempts = 0
        return Result.success(Unit)
    }

    /**
     * `login.sms.send` 失败后的状态修正（`sms.rs:264-279`）。
     *
     *  - 插件给了正数 `retryAfterSeconds`：`until = now + min(seconds, 86400) * 1000`，
     *    延长限制表冷却并把 `retryAt` 抬到 `until`；
     *  - 否则（且状态码不是 429）：释放本次预约（`challengeReady`），
     *    若这一轮既未发码也没有 ticket，则清空手机号（上游 `session.phone.clear()`）。
     *
     * 上游在此处吞掉错误并原样返回插件错误；本方法只做状态修正，返回本次是否清空了手机号。
     */
    fun sendRejected(
        retryAfterSeconds: Long?,
        statusCode: Int,
        reservedUntil: Long,
        nowMs: Long,
    ): Boolean {
        if (retryAfterSeconds != null && retryAfterSeconds > 0) {
            val until = nowMs + minOf(retryAfterSeconds, 86_400L) * 1_000L
            limits.extend(providerId, countryCode, phone, until)
            retryAt = maxOf(retryAt, until)
            return false
        }
        if (statusCode == 429) return false
        val ready = limits.challengeReady(providerId, countryCode, phone, reservedUntil, nowMs)
        retryAt = ready
        if (!sent && ticket == null) {
            phone = ""
            return true
        }
        return false
    }

    /**
     * `verify`（`sms.rs:326-346`）的准入检查。
     *
     * 顺序与上游一致：未发码或已过期 → 400「验证码已过期，请重新获取」；
     * 手机号/区号/人机验证与当前步骤不符 → 400「验证码不属于当前登录步骤」；
     * 验证码格式非法 → 400「请填写正确的验证码」；尝试次数已满 → 429「验证码尝试次数过多，请重新获取」；
     * 最后才 `verifyAttempts++`。
     */
    fun verify(
        codeInput: String,
        phoneInput: String,
        countryInput: String,
        captcha: SmsCaptchaReply,
        nowMs: Long,
    ): Result<SmsVerifyPlan> {
        ensureAlive(nowMs).exceptionOrNull()?.let { return Result.failure(it) }
        if (!sent || expiresAt <= nowMs) {
            return Result.failure(SmsLoginError.badRequest("验证码已过期，请重新获取"))
        }
        if ((phoneInput.isNotEmpty() && phoneInput != phone) ||
            (countryInput.isNotEmpty() && countryInput != countryCode) ||
            captcha !is SmsCaptchaReply.Null
        ) {
            return Result.failure(SmsLoginError.badRequest("验证码不属于当前登录步骤"))
        }
        val code = config.code(codeInput).getOrElse { return Result.failure(it) }
        if (verifyAttempts >= SMS_MAX_VERIFY_ATTEMPTS) {
            return Result.failure(SmsLoginError(429, "验证码尝试次数过多，请重新获取"))
        }
        verifyAttempts += 1
        return Result.success(SmsVerifyPlan(phone = phone, countryCode = countryCode, code = code, ticket = ticket))
    }

    /**
     * 登录后二次人机 + 短信验证（`sms.rs:360-394`）。
     *
     * 附加规则：`alicom4` 只允许 `codar` 提供商（否则 502「当前提供商不支持短信人机验证」）；
     * `message` 超过 2048 字节或含 NUL → 502「插件返回的验证提示语无效」。
     * 成功后重置发码/过期/尝试次数，并清掉限制表的冷却（`reset_retry`）。
     */
    fun verifyCaptcha(
        ticket: Map<String, Any?>?,
        nextChallenge: SmsChallenge,
        message: String,
        newStep: String,
        nowMs: Long,
    ): Result<Unit> {
        ensureAlive(nowMs).exceptionOrNull()?.let { return Result.failure(it) }
        smsCheckTicket(ticket).exceptionOrNull()?.let { return Result.failure(it) }
        nextChallenge.validate().exceptionOrNull()?.let { return Result.failure(it) }
        if (nextChallenge is SmsChallenge.Alicom4 && providerId != "codar") {
            return Result.failure(SmsLoginError.upstream("当前提供商不支持短信人机验证"))
        }
        if (smsUtf8Length(message) > 2048 || message.contains('\u0000')) {
            return Result.failure(SmsLoginError.upstream("插件返回的验证提示语无效"))
        }
        this.ticket = ticket
        this.challenge = nextChallenge
        this.message = message
        this.sent = false
        this.retryAt = 0L
        this.expiresAt = 0L
        this.verifyAttempts = 0
        this.step = newStep
        limits.resetRetry(providerId, countryCode, phone, nowMs)
        return Result.success(Unit)
    }

    /** 上游 `snapshot` 的 `sms` 对象（`sms.rs:175-186`）。 */
    fun snapshot(nowMs: Long): SmsLoginSnapshot = SmsLoginSnapshot(
        step = step,
        phone = phone,
        countryCode = countryCode,
        sent = sent,
        expired = sent && (expiresAt <= nowMs || verifyAttempts >= SMS_MAX_VERIFY_ATTEMPTS),
        retryAfterSeconds = smsCeilSeconds(retryAt - nowMs),
        expiresAfterSeconds = smsCeilSeconds(expiresAt - nowMs),
        message = message,
        challenge = challenge,
        config = config,
        verifyAttempts = verifyAttempts,
    )

    /** 上游 `with_session` 的 409「短信登录已结束，请重新发起」。 */
    private fun ensureAlive(nowMs: Long): Result<Unit> =
        if (isAvailable(nowMs)) {
            Result.success(Unit)
        } else {
            Result.failure(SmsLoginError.conflict("短信登录已结束，请重新发起"))
        }

    companion object {
        /** 上游 `start`（`sms.rs:110-116`）：`deadline = now + LOGIN_TIMEOUT_MS`。 */
        fun started(
            flow: String,
            config: SmsConfig,
            providerId: String,
            nowMs: Long,
            step: String,
            limits: SmsSendLimits = SmsSendLimits(),
        ): SmsLoginSession = SmsLoginSession(
            flow = flow,
            config = config,
            providerId = providerId,
            deadlineMs = nowMs + SMS_LOGIN_TIMEOUT_MS,
            initialStep = step,
            limits = limits,
        )
    }
}

// ----------------------------------------------------------------------
// 提交输入的纯校验（`sms.rs:189-199`）
// ----------------------------------------------------------------------

/**
 * 上游 `submit` 的输入长度守卫（`sms.rs:191-195`）：手机号/区号/验证码按**字节**，
 * 姓名按**字符数**，且姓名不得含 NUL；越界返回 400「短信登录输入超过限制」。
 */
fun smsValidateLoginInputSizes(
    phone: String,
    countryCode: String,
    code: String,
    name: String,
): Result<Unit> {
    if (smsUtf8Length(phone) > SMS_MAX_PHONE_INPUT_BYTES ||
        smsUtf8Length(countryCode) > SMS_MAX_COUNTRY_INPUT_BYTES ||
        smsUtf8Length(code) > SMS_MAX_CODE_INPUT_BYTES ||
        smsCodePointCount(name) > SMS_MAX_NAME_CODE_POINTS ||
        name.contains('\u0000')
    ) {
        return Result.failure(SmsLoginError.badRequest("短信登录输入超过限制"))
    }
    return Result.success(Unit)
}

// ----------------------------------------------------------------------
// 文本与 JSON 工具（`sms/challenge.rs:8-25`、`sms.rs:412-417`）
// ----------------------------------------------------------------------

/** 上游 `valid_id_token`（`sms/challenge.rs:8-12`）：非空、≤ max 字节、仅 ASCII 字母数字与 `-_`。 */
private fun smsValidIdToken(id: String, maxLen: Int): Boolean {
    if (id.isEmpty() || smsUtf8Length(id) > maxLen) return false
    return id.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }
}

/** 上游 `valid_compact_text`（`sms/challenge.rs:14-18`）：非空、≤ max 字节、无控制字符与空白。 */
private fun smsValidCompactText(value: String, maxLen: Int): Boolean {
    if (value.isEmpty() || smsUtf8Length(value) > maxLen) return false
    return value.none { it.isISOControl() || smsIsWhitespace(it) }
}

/** 上游 `valid_non_control_text`（`sms/challenge.rs:20-25`）：非空、≤ max 字节、首尾无空白、无控制字符。 */
private fun smsValidNonControlText(value: String, maxLen: Int): Boolean {
    if (value.isEmpty() || smsUtf8Length(value) > maxLen) return false
    if (value != smsTrim(value)) return false
    return value.none { it.isISOControl() }
}

/**
 * 上游 `url::Url::parse` 在本契约里真正用到的断言（`sms/challenge.rs:256-259`）：
 * 长度 ≤ 8192、无控制/空白、`https` scheme、有 host、无用户名、无密码。
 * 这是保守子集（不做百分号规范化），比上游更严格的方向只会拒绝更多非法值。
 */
private fun smsValidExternalUrl(url: String): Boolean {
    if (url.isEmpty() || smsUtf8Length(url) > 8192) return false
    if (url.any { it.isISOControl() || smsIsWhitespace(it) }) return false
    val schemeEnd = url.indexOf("://")
    if (schemeEnd <= 0 || !url.substring(0, schemeEnd).equals("https", ignoreCase = true)) return false
    val remainder = url.substring(schemeEnd + 3)
    val authority = remainder.substringBefore('/').substringBefore('?').substringBefore('#')
    if (authority.isEmpty()) return false
    // 上游要求 username 为空且 password 为 none，即 authority 里不能出现 userinfo（`@`）。
    if (authority.contains('@')) return false
    val host = if (authority.startsWith("[")) {
        val end = authority.indexOf(']')
        if (end <= 1) return false
        authority.substring(1, end)
    } else {
        authority.substringBefore(':')
    }
    return host.isNotEmpty()
}

/** 上游 `check_aliyun_response`（`sms/challenge.rs:76-81`）。 */
private fun smsCheckAliyunResponse(reply: SmsCaptchaReply): Boolean {
    val fields = smsReplyFields(reply) ?: return false
    if (fields.size != 2) return false
    if (fields["engine"] as? String != "aliyun") return false
    val param = fields["param"] as? String ?: return false
    return smsValidNonControlText(param, 32 * 1024)
}

/** 上游 `check_alicom4_response`（`sms/challenge.rs:83-93`，`geetest4` 复用同一实现）。 */
private fun smsCheckAlicom4Response(reply: SmsCaptchaReply): Boolean {
    val fields = smsReplyFields(reply) ?: return false
    val keys = listOf("lot_number", "captcha_output", "pass_token", "gen_time")
    if (fields.size != keys.size) return false
    return fields.all { (key, value) ->
        keys.contains(key) && value is String &&
            value.isNotEmpty() && smsUtf8Length(value) <= 8192 &&
            value.none { it.isISOControl() }
    }
}

/** 上游 `check_tcaptcha_response`（`sms/challenge.rs:99-104`）。 */
private fun smsCheckTcaptchaResponse(reply: SmsCaptchaReply): Boolean {
    val fields = smsReplyFields(reply) ?: return false
    if (fields.size != 2) return false
    val ticket = fields["ticket"] as? String ?: return false
    val randstr = fields["randstr"] as? String ?: return false
    return smsValidNonControlText(ticket, 4096) && smsValidNonControlText(randstr, 256)
}

/** 上游 `check_yidun_response`（`sms/challenge.rs:106-117`）。 */
private fun smsCheckYidunResponse(reply: SmsCaptchaReply): Boolean {
    val fields = smsReplyFields(reply) ?: return false
    if (!fields.keys.all { it == "validate" || it == "token" }) return false
    val validate = fields["validate"] as? String ?: return false
    if (!smsValidNonControlText(validate, 4096)) return false
    if (!fields.containsKey("token")) return true
    val token = fields["token"] as? String ?: return false
    return smsValidNonControlText(token, 2048)
}

/** 上游 `check_token_response`（`sms/challenge.rs:119-126`）：整对象只能有一个 `token` 字段。 */
private fun smsCheckTokenResponse(reply: SmsCaptchaReply, maxLen: Int): Boolean {
    val fields = smsReplyFields(reply) ?: return false
    if (fields.size != 1) return false
    val token = fields["token"] as? String ?: return false
    return smsValidNonControlText(token, maxLen)
}

/**
 * 上游 `Challenge::Geetest` 的 `check`（`sms/challenge.rs:276-280`）：
 * `geetest_challenge` 必须以下发的 challenge 为前缀且 ≤512 字节，
 * `geetest_validate` / `geetest_seccode` 非空且 ≤1024 字节（不查控制字符），对象恰好 3 个字段。
 */
private fun smsCheckGeetestResponse(reply: SmsCaptchaReply, expectedChallenge: String): Boolean {
    val fields = smsReplyFields(reply) ?: return false
    val challenge = fields["geetest_challenge"] as? String ?: return false
    if (challenge.isEmpty() || smsUtf8Length(challenge) > 512) return false
    if (!challenge.startsWith(expectedChallenge)) return false
    for (key in listOf("geetest_validate", "geetest_seccode")) {
        val text = fields[key] as? String ?: return false
        if (text.isEmpty() || smsUtf8Length(text) > 1024) return false
    }
    return fields.size == 3
}

private fun smsReplyFields(reply: SmsCaptchaReply): Map<String, Any?>? =
    if (reply is SmsCaptchaReply.Fields) reply.values else null

/** 上游 `check_ticket`（`sms.rs:412-417`）：必须是对象，且序列化后不超过 64 KiB。 */
private fun smsCheckTicket(ticket: Map<String, Any?>?): Result<Unit> {
    if (ticket == null) return Result.failure(SmsLoginError.upstream("插件返回的短信关联信息无效"))
    if (smsJsonLength(ticket) > SMS_MAX_TICKET_BYTES) {
        return Result.failure(SmsLoginError.upstream("插件返回的短信关联信息无效"))
    }
    return Result.success(Unit)
}

/** 上游 `((millis).max(0) + 999) / 1000`（`sms.rs:181-182`）。 */
private fun smsCeilSeconds(millis: Long): Long = (millis.coerceAtLeast(0L) + 999L) / 1_000L

/** Rust `str::len()`：UTF-8 字节数（不是 UTF-16 长度）。 */
internal fun smsUtf8Length(text: String): Int {
    var bytes = 0
    var index = 0
    while (index < text.length) {
        val ch = text[index]
        when {
            ch.code < 0x80 -> bytes += 1
            ch.code < 0x800 -> bytes += 2
            ch.isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate() -> {
                bytes += 4
                index += 1
            }
            else -> bytes += 3
        }
        index += 1
    }
    return bytes
}

/** Rust `chars().count()`：Unicode 标量数。 */
internal fun smsCodePointCount(text: String): Int {
    var count = 0
    var index = 0
    while (index < text.length) {
        if (text[index].isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate()) index += 1
        count += 1
        index += 1
    }
    return count
}

/** Rust `char::is_whitespace` 的近似（Java 的 `isWhitespace` 与 `isSpaceChar` 取并集，覆盖 NBSP 等）。 */
private fun smsIsWhitespace(ch: Char): Boolean = ch.isWhitespace() || Character.isSpaceChar(ch)

/** Rust `str::trim` 的近似：去掉首尾 White_Space（含 NBSP / 全角空格）。 */
private fun smsTrim(text: String): String = text.trim { smsIsWhitespace(it) }

/**
 * 紧凑 JSON 的 UTF-8 字节长度，用于 `check_ticket` 的 64 KiB 上限。
 *
 * 只覆盖 `Map` / `List` / `String` / 数字 / 布尔 / null 这些会出现在插件 ticket 里的形状；
 * 其它类型按 `toString()` 计长（保守上界）。与 serde_json 的精确字节数可能有细微差异，
 * 但只在 64 KiB 边界上才有可观察影响，见报告「偏差」。
 */
internal fun smsJsonLength(value: Any?): Int = when (value) {
    null -> 4
    is String -> 2 + smsUtf8Length(smsJsonEscape(value))
    is Boolean -> if (value) 4 else 5
    is Number -> value.toString().length
    is Map<*, *> -> {
        var total = 2
        var first = true
        for ((key, item) in value) {
            if (!first) total += 1
            first = false
            total += 2 + smsUtf8Length(smsJsonEscape(key.toString())) + 1 + smsJsonLength(item)
        }
        total
    }
    is Iterable<*> -> {
        var total = 2
        var first = true
        for (item in value) {
            if (!first) total += 1
            first = false
            total += smsJsonLength(item)
        }
        total
    }
    else -> 2 + smsUtf8Length(smsJsonEscape(value.toString()))
}

private fun smsJsonEscape(text: String): String {
    val builder = StringBuilder(text.length + 8)
    for (ch in text) {
        when {
            ch == '"' -> builder.append("\\\"")
            ch == '\\' -> builder.append("\\\\")
            ch.code < 0x20 -> builder.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
            else -> builder.append(ch)
        }
    }
    return builder.toString()
}

// ----------------------------------------------------------------------
// SHA-256（自包含端口；上游只用它算限制表键 `sms/limits.rs:22-24`）
// ----------------------------------------------------------------------

private val SMS_SHA256_K = longArrayOf(
    0x428a2f98L, 0x71374491L, 0xb5c0fbcfL, 0xe9b5dba5L, 0x3956c25bL, 0x59f111f1L, 0x923f82a4L, 0xab1c5ed5L,
    0xd807aa98L, 0x12835b01L, 0x243185beL, 0x550c7dc3L, 0x72be5d74L, 0x80deb1feL, 0x9bdc06a7L, 0xc19bf174L,
    0xe49b69c1L, 0xefbe4786L, 0x0fc19dc6L, 0x240ca1ccL, 0x2de92c6fL, 0x4a7484aaL, 0x5cb0a9dcL, 0x76f988daL,
    0x983e5152L, 0xa831c66dL, 0xb00327c8L, 0xbf597fc7L, 0xc6e00bf3L, 0xd5a79147L, 0x06ca6351L, 0x14292967L,
    0x27b70a85L, 0x2e1b2138L, 0x4d2c6dfcL, 0x53380d13L, 0x650a7354L, 0x766a0abbL, 0x81c2c92eL, 0x92722c85L,
    0xa2bfe8a1L, 0xa81a664bL, 0xc24b8b70L, 0xc76c51a3L, 0xd192e819L, 0xd6990624L, 0xf40e3585L, 0x106aa070L,
    0x19a4c116L, 0x1e376c08L, 0x2748774cL, 0x34b0bcb5L, 0x391c0cb3L, 0x4ed8aa4aL, 0x5b9cca4fL, 0x682e6ff3L,
    0x748f82eeL, 0x78a5636fL, 0x84c87814L, 0x8cc70208L, 0x90befffaL, 0xa4506cebL, 0xbef9a3f7L, 0xc67178f2L,
)

/** 纯 Kotlin SHA-256，输出小写十六进制（与 Rust `format!("{:x}", Sha256::digest(..))` 一致）。 */
internal fun smsSha256Hex(text: String): String {
    val message = text.toByteArray(Charsets.UTF_8)
    val bitLength = message.size.toLong() * 8L
    val paddedSize = ((message.size + 9 + 63) / 64) * 64
    val block = ByteArray(paddedSize)
    message.copyInto(block)
    block[message.size] = 0x80.toByte()
    for (index in 0 until 8) {
        block[paddedSize - 1 - index] = ((bitLength ushr (8 * index)) and 0xffL).toByte()
    }
    val hash = intArrayOf(
        0x6a09e667, 0xbb67ae85.toInt(), 0x3c6ef372, 0xa54ff53a.toInt(),
        0x510e527f, 0x9b05688c.toInt(), 0x1f83d9ab, 0x5be0cd19,
    )
    val schedule = IntArray(64)
    var offset = 0
    while (offset < paddedSize) {
        for (index in 0 until 16) {
            val base = offset + index * 4
            schedule[index] =
                ((block[base].toInt() and 0xff) shl 24) or
                    ((block[base + 1].toInt() and 0xff) shl 16) or
                    ((block[base + 2].toInt() and 0xff) shl 8) or
                    (block[base + 3].toInt() and 0xff)
        }
        for (index in 16 until 64) {
            val previous = schedule[index - 15]
            val recent = schedule[index - 2]
            val s0 = previous.rotateRight(7) xor previous.rotateRight(18) xor (previous ushr 3)
            val s1 = recent.rotateRight(17) xor recent.rotateRight(19) xor (recent ushr 10)
            schedule[index] = schedule[index - 16] + s0 + schedule[index - 7] + s1
        }
        var a = hash[0]
        var b = hash[1]
        var c = hash[2]
        var d = hash[3]
        var e = hash[4]
        var f = hash[5]
        var g = hash[6]
        var h = hash[7]
        for (index in 0 until 64) {
            val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
            val ch = (e and f) xor (e.inv() and g)
            val temp1 = h + s1 + ch + SMS_SHA256_K[index].toInt() + schedule[index]
            val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
            val maj = (a and b) xor (a and c) xor (b and c)
            val temp2 = s0 + maj
            h = g
            g = f
            f = e
            e = d + temp1
            d = c
            c = b
            b = a
            a = temp1 + temp2
        }
        hash[0] += a
        hash[1] += b
        hash[2] += c
        hash[3] += d
        hash[4] += e
        hash[5] += f
        hash[6] += g
        hash[7] += h
        offset += 64
    }
    val builder = StringBuilder(64)
    for (word in hash) {
        val text = (word.toLong() and 0xffffffffL).toString(16)
        builder.append("0".repeat(8 - text.length)).append(text)
    }
    return builder.toString()
}

private fun Int.rotateRight(bits: Int): Int = (this ushr bits) or (this shl (32 - bits))
