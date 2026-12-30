package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * `DebugTrafficRedact` 的规格测试。
 *
 * 覆盖 v3.7.8 `debug_traffic/redact.rs` + `debug_traffic.rs` 的纯脱敏策略：
 * 敏感 header/query/body 字段掩码、嵌套 URL 与 form 编码、凭据/Cookie 记录、
 * URL 与 JSON 深度上限、文本标记类与 JSON `Content-Type` 判定、SSE 行边界、
 * 响应隐藏端点（CodeArts 换证 / kuku / passport / catx）、条目级处理顺序与只读性、
 * 以及「不按大小截断正文」的留存口径。
 *
 * 说明：kotlinx `Json.parseToJsonElement` 对顶层裸字面量比 `serde_json` 宽松，
 * 生产代码里已用严格入口收紧；其中一条测试专门锁住「裸字面量不得进入 JSON 分支」。
 */
class DebugTrafficRedactTest {

    private val r = DebugTrafficRedact

    // ------------------------------------------------------------------
    // 测试辅助
    // ------------------------------------------------------------------

    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    private fun jobj(vararg pairs: Pair<String, JsonElement>): JsonObject =
        JsonObject(linkedMapOf(*pairs))

    private fun headers(vararg pairs: Pair<String, String>): JsonObject =
        JsonObject(linkedMapOf(*pairs.map { it.first to JsonPrimitive(it.second) }.toTypedArray()))

    private fun JsonElement.asText(): String = (this as JsonPrimitive).content

    private fun redactJsonText(text: String): String = r.redactJson(json(text)).toString()

    /** 取出脱敏后 URL 里 `redirect` 查询参数（解码一次），用于逐层剥开嵌套 URL。 */
    private fun unwrapRedirect(redactedUrl: String): String? {
        val query = redactedUrl.substringAfter('?', "")
        for (segment in query.split('&')) {
            if (segment.substringBefore('=') == "redirect" && segment.contains('=')) {
                return URLDecoder.decode(segment.substringAfter('='), "UTF-8")
            }
        }
        return null
    }

    /** 构造 `depth` 层 `redirect=` 嵌套 URL，最内层带一个明文 token。 */
    private fun nestedRedirectChain(depth: Int): String {
        var url = "https://z.test/ok?token=SECRET"
        repeat(depth) {
            url = "https://l.test/r?redirect=" + URLEncoder.encode(url, "UTF-8")
        }
        return url
    }

    /** 构造 `depth` 层 `{"a": ...}` 包裹的 JSON，最内层为字符串 `"x"`。 */
    private fun nestedObject(depth: Int): String = "{\"a\":".repeat(depth) + "\"x\"" + "}".repeat(depth)

    private fun valueAtPath(element: JsonElement, depth: Int): JsonElement {
        var cur = element
        repeat(depth) { cur = (cur as JsonObject)["a"]!! }
        return cur
    }

    // ------------------------------------------------------------------
    // 名称判定
    // ------------------------------------------------------------------

    /** 上游 `redact.rs:466-473` 的 gemini 用例：header 名单与查询参数 `key`。 */
    @Test
    fun geminiApiKeyHeaderAndQueryParamAreRedacted() {
        assertTrue(r.isSensitiveHeader("x-goog-api-key"))
        assertTrue(r.isSensitiveHeader("X-Goog-Api-Key"))
        val redacted = r.redactUrl(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse&key=AIzaSySecretKey123",
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse&key=%5Bredacted%5D",
            redacted,
        )
        assertFalse(redacted.contains("AIzaSySecretKey123"))
        assertTrue(redacted.contains("alt=sse"))
    }

    /** 归一化只保留 ASCII 字母数字并小写；通用敏感名单全量命中、普通字段不误伤。 */
    @Test
    fun normalizedNameAndSensitiveCatalog() {
        assertEquals("xapikey", r.normalizedName("X-API-Key"))
        assertEquals("accesstoken", r.normalizedName("access_token"))
        assertEquals("token", r.normalizedName("密钥 token"))
        assertEquals("", r.normalizedName("---"))

        val sensitive = listOf(
            "Authorization", "Proxy-Authorization", "Cookie", "CookieHeader", "Set-Cookie", "sgcookie",
            "BDUSS", "bduss_bfess", "STOKEN", "stoken_bfess", "stoken_list", "pToken", "pToken_bfess",
            "BDSTOKEN", "uinfo", "jsToken", "BAIDUID", "baiduid_bfess", "token", "access_token",
            "refresh_token", "id_token", "authToken", "oauth_token", "oauthAccessToken", "securityToken",
            "sessionToken", "sessionKey", "uploadAuthToken", "deviceToken", "sid", "sessionId",
            "sessionIdSS", "personalToken", "personalAccessToken", "pat", "apiKey", "accessKey",
            "accessKeyId", "access", "secret", "secretKey", "apiSecret", "clientSecret", "modelAppKey",
            "modelAppSecret", "password", "passwd", "credential", "credentials",
            "codeartsProviderCredential", "oauthContext", "pkcePair", "dpopKeyPair", "privateKeyJwk",
            "publicKeyJwk", "jwk", "dpop", "proof", "ticketId", "codeChallenge", "codeVerifier",
            "verifier", "authorizationCode", "smsCode", "verificationCode", "captchaVerifyParam",
            "aliCaptchaVerifyParam", "authCode", "authCodeInfo", "officialState", "state",
            "geetestValidate", "geetestSecCode", "lotNumber", "captchaOutput", "passToken",
            "captchaTicket", "randstr", "turnstileResponse", "cfTurnstileResponse", "hcaptchaResponse",
            "grecaptchaResponse", "jwt", "privateKey", "devicePrivateKey", "devicePublicKey", "deviceInfo",
            "deviceId", "webid", "fp", "fingerprint", "svWebId", "teaUuid", "webTabId", "decision",
            "machineId", "deviceIdentifier", "deviceMid", "signingKey", "secretAccessKey",
            "accessKeySecret", "xAmzCredential", "xAmzSignature", "xAmzSecurityToken", "cookies",
        )
        for (name in sensitive) {
            assertTrue("应判定为敏感字段：$name", r.isSensitiveField(name))
        }

        val ordinary = listOf(
            "model", "messages", "content", "temperature", "max_tokens", "stream", "prompt", "role",
            "user", "api_version", "user-agent", "x-request-id", "traceparent", "alt", "callback",
            "url", "redirect", "grant_type", "keep", "data", "name", "value", "code", "key", "sig",
            "signature", "AuthorizationX", "tokenCount",
        )
        for (name in ordinary) {
            assertFalse("不应判定为敏感字段：$name", r.isSensitiveField(name))
        }
    }

    /** 请求头补充名单、查询参数补充名单与嵌套 URL 字段名单各自独立。 */
    @Test
    fun headerQueryAndNestedUrlNameSensitivity() {
        // 通用名单没有这些归一化名，只能靠 header/query 补充名单命中。
        assertTrue(r.isSensitiveHeader("x-goog-api-key"))
        assertFalse(r.isSensitiveField("x-goog-api-key"))
        assertFalse(r.isSensitiveQueryParam("x-goog-api-key"))
        assertTrue(r.isSensitiveHeader("x-authorization"))
        assertTrue(r.isSensitiveHeader("x-device-proof"))
        assertTrue(r.isSensitiveHeader("X-CloudIDE-Token"))
        assertTrue(r.isSensitiveHeader("cosyMachineCode"))
        assertFalse(r.isSensitiveHeader("x-custom-metadata"))

        assertTrue(r.isSensitiveQueryParam("code"))
        assertTrue(r.isSensitiveQueryParam("key"))
        assertTrue(r.isSensitiveQueryParam("sig"))
        assertTrue(r.isSensitiveQueryParam("signature"))
        assertTrue(r.isSensitiveQueryParam("state"))
        assertFalse(r.isSensitiveQueryParam("alt"))
        assertFalse(r.isSensitiveQueryParam("model"))
        assertFalse(r.isSensitiveField("code"))
        assertFalse(r.isSensitiveField("signature"))

        assertTrue(r.isNestedUrlField("url"))
        assertTrue(r.isNestedUrlField("redirect_uri"))
        assertTrue(r.isNestedUrlField("returnUrl"))
        assertTrue(r.isNestedUrlField("callback-url"))
        assertTrue(r.isNestedUrlField("oauthURL"))
        assertTrue(r.isNestedUrlField("navigateUri"))
        assertFalse(r.isNestedUrlField("model"))
        assertFalse(r.isNestedUrlField("redirect_count"))
        assertFalse(r.isSensitiveField("redirect"))
    }

    // ------------------------------------------------------------------
    // URL 脱敏
    // ------------------------------------------------------------------

    @Test
    fun urlRedactsUserInfoAndFragment() {
        assertEquals("https://api.example.com/v1/chat", r.redactUrl("https://user:pass@api.example.com/v1/chat"))
        assertEquals("https://api.example.com/cb#[redacted]", r.redactUrl("https://api.example.com/cb#access_token=abc"))
        assertEquals("https://api.example.com/cb#[redacted]", r.redactUrl("https://api.example.com/cb#"))
        val out = r.redactUrl("https://api.example.com/cb#id_token=FRAGSECRET")
        assertFalse(out.contains("FRAGSECRET"))
        assertFalse(out.contains("id_token"))
    }

    @Test
    fun urlHidesPathSegmentAfterSecretPrefix() {
        assertEquals(
            "https://api.example.com/api/token/[redacted]/rest",
            r.redactUrl("https://api.example.com/api/token/secret123/rest"),
        )
        assertEquals(
            "https://api.example.com/v1/copy/[redacted]/rest",
            r.redactUrl("https://api.example.com/v1/copy/SECRET/rest"),
        )
        assertEquals("https://api.example.com/v1/TOKEN/[redacted]", r.redactUrl("https://api.example.com/v1/TOKEN/abc"))
        assertEquals("https://api.example.com/apiKey/[redacted]", r.redactUrl("https://api.example.com/apiKey/x"))
        assertEquals(
            "https://api.example.com/secretKey/[redacted]/next",
            r.redactUrl("https://api.example.com/secretKey/zz/next"),
        )
        // token 之后的空段不替换；前缀必须是完整一段（tokens 不匹配 token）。
        assertEquals("https://api.example.com/token/", r.redactUrl("https://api.example.com/token/"))
        assertEquals("https://api.example.com/v1/tokens/abc", r.redactUrl("https://api.example.com/v1/tokens/abc"))
        // 被替换段之后的下一段只看它前一段（"[redacted]"），不再继续吞。
        assertEquals(
            "https://api.example.com/token/[redacted]/visible/token",
            r.redactUrl("https://api.example.com/token/secret/visible/token"),
        )
    }

    @Test
    fun urlMasksSensitiveQueryParametersAndKeepsOthers() {
        val out = r.redactUrl(
            "https://api.example.com/v1/chat?api_key=abc&key=def&sig=ghi&access_token=jkl&code=xyz&state=st&model=gemini&alt=sse",
        )
        assertEquals(
            "https://api.example.com/v1/chat?api_key=%5Bredacted%5D&key=%5Bredacted%5D&sig=%5Bredacted%5D" +
                "&access_token=%5Bredacted%5D&code=%5Bredacted%5D&state=%5Bredacted%5D&model=gemini&alt=sse",
            out,
        )
        for (secret in listOf("abc", "def", "ghi", "jkl", "xyz", "st")) {
            assertFalse("参数值 $secret 不应残留", out.contains("=$secret"))
        }
        // 敏感键的重复出现同样被盖掉；非敏感键保持原值。
        assertEquals(
            "https://api.example.com/cb?token=%5Bredacted%5D&token=%5Bredacted%5D&model=m",
            r.redactUrl("https://api.example.com/cb?token=A&token=B&model=m"),
        )
    }

    @Test
    fun urlNormalizesAndEncodesQueryPairs() {
        assertEquals(
            "http://example.com/Path/Token/[redacted]?Token=%5Bredacted%5D#[redacted]",
            r.redactUrl("HTTP://Example.COM:80/Path/Token/AbC?Token=Q#frag"),
        )
        assertEquals("https://api.example.com/v1/chat?x=1", r.redactUrl("https://api.example.com:443/v1/chat?x=1"))
        // 空值对、无 `=` 的键都会补成 `key=`；`+`/`%20` 解码为空格后再统一编码成 `+`。
        assertEquals("https://api.example.com/v1/chat?flag=&empty=", r.redactUrl("https://api.example.com/v1/chat?flag&empty="))
        assertEquals("https://api.example.com/v1/chat?x=a+b+c", r.redactUrl("https://api.example.com/v1/chat?x=a+b%20c"))
        // 空查询串保留 `?`；非默认端口保留。
        assertEquals("https://api.example.com/v1/chat?", r.redactUrl("https://api.example.com/v1/chat?"))
        assertEquals("https://api.example.com:8443/v1/chat", r.redactUrl("https://api.example.com:8443/v1/chat"))
        // 不含查询/片段时不做任何重编码。
        assertEquals("https://api.example.com/v1/chat", r.redactUrl("https://api.example.com/v1/chat"))
    }

    @Test
    fun urlNestedRedirectIsRedactedThenEncoded() {
        val out = r.redactUrl(
            "https://api.example.com/cb?redirect=https%3A%2F%2Fcb.example%2Fcb%3Ftoken%3DS2%26ok%3D1&model=gemini",
        )
        // 嵌套 URL 先在内部脱敏，再作为外层查询值被 form 编码一次（%5B → %255B）。
        assertEquals(
            "https://api.example.com/cb?redirect=https%3A%2F%2Fcb.example%2Fcb%3Ftoken%3D%255Bredacted%255D%26ok%3D1&model=gemini",
            out,
        )
        assertFalse(out.contains("S2"))
        assertFalse(out.contains("S2".let { URLEncoder.encode(it, "UTF-8") }))
        assertEquals("https://cb.example/cb?token=%5Bredacted%5D&ok=1", unwrapRedirect(out))
    }

    /** 上游 `redact_url` 的深度上限：第 5 层嵌套（depth 5 > 4）整段替换为 `[redacted]`。 */
    @Test
    fun urlNestedRedirectDepthBoundary() {
        val outer4 = r.redactUrl(nestedRedirectChain(4))
        assertFalse(outer4.contains("SECRET"))
        var at4 = outer4
        var steps = 0
        while (at4.contains("redirect=")) {
            at4 = unwrapRedirect(at4)!!
            steps++
        }
        assertEquals(4, steps)
        assertEquals("https://z.test/ok?token=%5Bredacted%5D", at4)
        assertFalse(at4.contains("SECRET"))

        val outer5 = r.redactUrl(nestedRedirectChain(5))
        assertFalse(outer5.contains("SECRET"))
        var at5 = outer5
        var steps5 = 0
        while (at5.contains("redirect=")) {
            at5 = unwrapRedirect(at5)!!
            steps5++
        }
        assertEquals(5, steps5)
        assertEquals(r.REDACTED, at5)
        assertFalse(at5.contains("SECRET"))
    }

    @Test
    fun urlMalformedRelativeOrEmptyHandling() {
        assertEquals("", r.redactUrl(""))
        val malformed = listOf(
            "not a url",
            "/relative/path?token=1",
            "https://exa mple.com/",
            "https://",
            "://x",
            "http:///path",
            "http://host:abc/",
            "https://host:99999/path",
            "https://host\\evil/path",
            "token=abc",
        )
        for (raw in malformed) {
            assertEquals("畸形/相对地址应整段隐藏：$raw", r.REDACTED, r.redactUrl(raw))
        }
        // 非 `//` 的 opaque URL 仍按 scheme:path?query#fragment 处理，查询与片段规则不变。
        assertEquals("mailto:user@example.com?subject=hi", r.redactUrl("mailto:user@example.com?subject=hi"))
        assertEquals(
            "data:text/plain;base64,abc?token=%5Bredacted%5D#[redacted]",
            r.redactUrl("data:text/plain;base64,abc?token=SECRET#frag"),
        )
        // 首尾空白按 WHATWG 裁掉后再解析。
        assertEquals("https://api.example.com/v1/chat", r.redactUrl("  https://api.example.com/v1/chat  "))
    }

    // ------------------------------------------------------------------
    // JSON 脱敏
    // ------------------------------------------------------------------

    @Test
    fun jsonMasksSensitiveFieldsRecursively() {
        val out = redactJsonText(
            """{"model":"gpt","messages":[{"role":"user","content":"hi","token":"T","nested":{"password":"P","ok":true}}],"headers":{"Authorization":"Bearer x"}}""",
        )
        assertEquals(
            """{"model":"gpt","messages":[{"role":"user","content":"hi","token":"[redacted]","nested":{"password":"[redacted]","ok":true}}],"headers":{"Authorization":"[redacted]"}}""",
            out,
        )
        assertFalse(out.contains("\"T\""))
        assertFalse(out.contains("\"P\""))
        assertFalse(out.contains("Bearer x"))
        // 键名用分隔符/大小写变体同样命中归一化名单；但 header 专属名单（如 x-api-key）
        // 不作用于 JSON 正文键（上游 `value` 只认通用敏感名单）。
        assertEquals(
            """{"apiKey":"[redacted]","access_token":"[redacted]","model":"m"}""",
            redactJsonText("""{"apiKey":"k","access_token":"t","model":"m"}"""),
        )
        assertEquals("""{"x-api-key":"k"}""", redactJsonText("""{"x-api-key":"k"}"""))
    }

    @Test
    fun codeFieldMaskedOnlyWhenString() {
        assertEquals("""{"code":"[redacted]","keep":1}""", redactJsonText("""{"code":"abc","keep":1}"""))
        assertEquals("""{"code":0,"keep":1}""", redactJsonText("""{"code":0,"keep":1}"""))
        assertEquals("""{"code":200,"data":"ok"}""", redactJsonText("""{"code":200,"data":"ok"}"""))
        assertEquals(
            """{"error":{"code":"[redacted]","message":"m"}}""",
            redactJsonText("""{"error":{"code":"E1","message":"m"}}"""),
        )
    }

    @Test
    fun credentialRecordAndCookieRecords() {
        // name 本身命中敏感名单（authorization / SID）→ 成对记录隐藏 value，其它键保留。
        assertEquals(
            """{"name":"authorization","value":"[redacted]","other":"o"}""",
            redactJsonText("""{"name":"authorization","value":"Bearer x","other":"o"}"""),
        )
        assertEquals(
            """{"name":"SID","value":"[redacted]"}""",
            redactJsonText("""{"name":"SID","value":"s3"}"""),
        )
        // name 不敏感且没有 Cookie 属性 → 原样保留。
        assertEquals("""{"name":"pref","value":"dark"}""", redactJsonText("""{"name":"pref","value":"dark"}"""))
        // 只要带 domain/path/httpOnly/secure/expires/expirationDate 任一字段，即按 Cookie 记录隐藏 value。
        assertEquals(
            """{"name":"pref","value":"[redacted]","path":"/"}""",
            redactJsonText("""{"name":"pref","value":"dark","path":"/"}"""),
        )
        assertEquals(
            """{"a":{"name":"myKey","value":"[redacted]","httpOnly":true}}""",
            redactJsonText("""{"a":{"name":"myKey","value":"v","httpOnly":true}}"""),
        )
        assertEquals(
            """{"record":{"name":"pref","value":"[redacted]","expires":"2026-01-01","domain":".x.test"}}""",
            redactJsonText("""{"record":{"name":"pref","value":"v","expires":"2026-01-01","domain":".x.test"}}"""),
        )
        // JWK 容器整体隐藏：私钥参数 d 与公钥参数 x/y 都不留下。
        assertEquals("""{"jwk":"[redacted]"}""", redactJsonText("""{"jwk":{"kty":"EC","d":"PRIVATE-D","x":"PUB-X"}}"""))
        assertEquals(
            """{"credentials":"[redacted]","proof":"[redacted]"}""",
            redactJsonText("""{"credentials":{"accessKeyId":"AK","secretAccessKey":"SK"},"proof":{"jwt":"eyJ"}}"""),
        )
    }

    @Test
    fun jsonEncodedStringFieldsAreParsedAndRedacted() {
        assertEquals(
            """{"payload":"{\"token\":\"[redacted]\",\"keep\":1}"}""",
            redactJsonText("""{"payload":"{\"token\":\"S\",\"keep\":1}"}"""),
        )
        // 顶层 JSON 字符串值：仍保持为字符串，内部 JSON 被压紧并脱敏。
        val top = r.redactJson(JsonPrimitive("""{"password":"x","keep":1}"""))
        assertTrue(top is JsonPrimitive && top.isString)
        assertEquals("""{"password":"[redacted]","keep":1}""", top.asText())
        assertEquals(
            """[{"token":"[redacted]"}]""",
            r.redactJson(JsonPrimitive("""[{"token":"a"}]""")).asText(),
        )
        // 两层嵌套的 JSON 字符串同样逐层解析。
        val inner2 = JsonPrimitive("""{"token":"DEEP"}""")
        val inner1 = JsonPrimitive("{\"b\":" + inner2.toString() + "}")
        val outer = r.redactJson(jobj("a" to inner1))
        val first = ((outer as JsonObject)["a"] as JsonPrimitive).asText()
        val second = ((json(first) as JsonObject)["b"] as JsonPrimitive).asText()
        assertEquals("""{"token":"[redacted]"}""", second)
        assertFalse(outer.toString().contains("DEEP"))
    }

    @Test
    fun jsonNestedUrlFields() {
        assertEquals(
            """{"url":"https://h.test/cb?token=%5Bredacted%5D&ok=1"}""",
            redactJsonText("""{"url":"https://h.test/cb?token=1&ok=1"}"""),
        )
        assertEquals(
            """{"endpoint":{"authorizeUrl":"https://idp.test/authorize?state=%5Bredacted%5D&client_id=c","token":"[redacted]"}}""",
            redactJsonText("""{"endpoint":{"authorizeUrl":"https://idp.test/authorize?state=S&client_id=c","token":"t"}}"""),
        )
        // 嵌套 URL 键的值不是字符串时递归脱敏，而不是整段替换。
        assertEquals(
            """{"redirect":{"href":"x","token":"[redacted]"}}""",
            redactJsonText("""{"redirect":{"href":"x","token":"t"}}"""),
        )
        // 非嵌套 URL 键里的 URL 值不会被 URL 规则处理；但其中若内嵌 JSON 仍会解析。
        assertEquals(
            """{"note":"https://h.test/cb?token=plain"}""",
            redactJsonText("""{"note":"https://h.test/cb?token=plain"}"""),
        )
        // 畸形嵌套 URL 整段替换（上游：无法可靠检查时隐藏）。
        assertEquals("""{"redirect":"[redacted]"}""", redactJsonText("""{"redirect":"/relative?token=1"}"""))
    }

    @Test
    fun jsonArraysAndScalarTypes() {
        assertEquals(
            """["a",{"apiKey":"[redacted]"},"{\"secret\":\"[redacted]\"}"]""",
            redactJsonText("""["a",{"apiKey":"k"},"{\"secret\":\"s\"}"]"""),
        )
        assertEquals(
            """{"n":1,"b":true,"nil":null,"token":"[redacted]"}""",
            redactJsonText("""{"n":1,"b":true,"nil":null,"token":"x"}"""),
        )
        assertEquals("""[1,2,{"token":"[redacted]"},"tail"]""", redactJsonText("""[1,2,{"token":"T"},"tail"]"""))
        // 数字/布尔/空值/数字字符串原样保留。
        assertEquals("[1,2,3]", r.redactJson(json("[1,2,3]")).toString())
        assertEquals("true", r.redactJson(JsonPrimitive(true)).toString())
    }

    /** 上游 `redact_value`：`depth > 64` 时当前值替换为 `[redacted]`；64 层仍正常处理。 */
    @Test
    fun jsonDepthBoundary() {
        assertEquals("\"x\"", valueAtPath(r.redactJson(json(nestedObject(63))), 63).toString())
        assertEquals("\"x\"", valueAtPath(r.redactJson(json(nestedObject(64))), 64).toString())
        assertEquals("\"[redacted]\"", valueAtPath(r.redactJson(json(nestedObject(65))), 65).toString())
        // 深层里的敏感键在到达上限前一律被盖掉。
        val deepSecret = "{\"a\":".repeat(60) + "{\"token\":\"DEEP-SECRET\"}" + "}".repeat(60)
        val out = r.redactJson(json(deepSecret)).toString()
        assertFalse(out.contains("DEEP-SECRET"))
        assertTrue(out.contains("\"token\":\"[redacted]\""))
        // 上限处即使值是对象/数组也整体替换为字符串占位符。
        val atLimit = "{\"a\":".repeat(65) + "{\"token\":\"T\"}" + "}".repeat(65)
        val leaf = valueAtPath(r.redactJson(json(atLimit)), 65)
        assertEquals("\"[redacted]\"", leaf.toString())
    }

    @Test
    fun jsonInertStringsAndMalformedValuesUntouched() {
        // 不是 `{`/`[` 开头、或解析失败的字符串没有可脱敏结构，原样保留。
        assertEquals("   ", r.redactJson(JsonPrimitive("   ")).asText())
        assertEquals("{broken", r.redactJson(JsonPrimitive("{broken")).asText())
        assertEquals("[DONE]", r.redactJson(JsonPrimitive("[DONE]")).asText())
        assertEquals("plain text with token=abc", r.redactJson(JsonPrimitive("plain text with token=abc")).asText())
        assertEquals(JsonNull, r.redactJson(JsonNull))
        assertEquals("""{"note":"{broken"}""", redactJsonText("""{"note":"{broken"}"""))
    }

    // ------------------------------------------------------------------
    // 文本 / 表单 / JSON Content-Type
    // ------------------------------------------------------------------

    @Test
    fun textMarkupByContentTypeOrAnglePrefix() {
        assertEquals(r.REDACTED, r.redactText("<html>token</html>", "text/plain"))
        assertEquals(r.REDACTED, r.redactText("\uFEFF  <script>x</script>", "application/json"))
        assertEquals(r.REDACTED, r.redactText("hello", "text/html; charset=utf-8"))
        assertEquals(r.REDACTED, r.redactText("var t = 'x';", "TEXT/JAVASCRIPT"))
        assertEquals(r.REDACTED, r.redactText("x", "application/xhtml+xml"))
        assertEquals(r.REDACTED, r.redactText("x", "text/ecmascript"))
        assertEquals(r.REDACTED, r.redactText("x", "application/ecmascript; charset=utf-8"))
        // 只有前缀是 `<` 才按标记处理；纯文本中间的 `<` 不触发。
        assertEquals("hello <b>", r.redactText("hello <b>", "text/plain"))
        assertEquals("plain text with token=abc", r.redactText("plain text with token=abc", "text/plain"))
    }

    @Test
    fun textJsonContentTypeMasksUnparseableBody() {
        assertEquals(r.REDACTED, r.redactText("{broken", "application/json"))
        assertEquals(r.REDACTED, r.redactText("{broken", "application/json; charset=utf-8"))
        assertEquals(r.REDACTED, r.redactText("{broken", "application/problem+json"))
        assertEquals(r.REDACTED, r.redactText("", "application/json"))
        // 未声明 JSON（或声明的不是 JSON）时无法解析的正文按普通文本/SSE 处理。
        assertEquals("{broken", r.redactText("{broken", "text/plain"))
        assertEquals("{broken", r.redactText("{broken", null))
        assertEquals("text/event-stream", r.redactText("text/event-stream", "text/plain"))
    }

    @Test
    fun textJsonBodyParsedWithoutContentType() {
        assertEquals("""{"token":"[redacted]","x":1}""", r.redactText("""{"token":"S","x":1}""", null))
        assertEquals("""{"token":"[redacted]","n":1}""", r.redactText("  {\"token\": \"S\", \"n\": 1}  ", null))
        assertEquals("""{"token":"[redacted]","x":1}""", r.redactText("""{"token":"S","x":1}""", "text/plain"))
        assertEquals("\"hello\"", r.redactText("\"hello\"", "text/plain"))
        assertEquals("true", r.redactText("true", "text/plain"))
        // 裸字面量不是 JSON：不能被 kotlinx 的宽松解析吞掉，更不能借 JSON 分支绕过后续规则。
        assertEquals("01", r.redactText("01", "text/plain"))
        assertEquals("access_token=S1&model=gpt", r.redactText("access_token=S1&model=gpt", "text/plain"))
    }

    @Test
    fun textFormUrlEncodedMasksSensitiveAndNested() {
        val raw = "access_token=S1&redirect=https%3A%2F%2Fcb.test%2F%3Ftoken%3DS2&model=gpt"
        val out = r.redactText(raw, "application/x-www-form-urlencoded; charset=utf-8")
        assertEquals(
            "access_token=%5Bredacted%5D&redirect=https%3A%2F%2Fcb.test%2F%3Ftoken%3D%255Bredacted%255D&model=gpt",
            out,
        )
        assertFalse(out.contains("S1"))
        assertFalse(out.contains("S2"))
        // 查询专用敏感名 `code` 在表单里同样命中；值里的 authorization_code 不受影响。
        assertEquals(
            "code=%5Bredacted%5D&grant_type=authorization_code&model=x",
            r.redactText("code=abc&grant_type=authorization_code&model=x", "application/x-www-form-urlencoded"),
        )
        // 表单中的非敏感键原样重编码（空格→`+`）。
        assertEquals("q=hello+world&keep=1", r.redactText("q=hello%20world&keep=1", "application/x-www-form-urlencoded"))
        assertEquals("", r.redactText("", "application/x-www-form-urlencoded"))
    }

    @Test
    fun textFormContentTypeWithJsonBodyUsesJsonBranch() {
        // 上游顺序：JSON 解析在 form-urlencoded 判定之前。
        assertEquals(
            """{"token":"[redacted]","model":"m"}""",
            r.redactText("""{"token":"S","model":"m"}""", "application/x-www-form-urlencoded"),
        )
        // form 声明 + 不可解析正文 → 走按键脱敏而不是整段隐藏。
        assertEquals(
            "token=%5Bredacted%5D&x=%7Bbroken",
            r.redactText("token=SECRET&x={broken", "application/x-www-form-urlencoded"),
        )
    }

    // ------------------------------------------------------------------
    // SSE 行边界
    // ------------------------------------------------------------------

    @Test
    fun sseRedactsDataJsonLinesAndKeepsFraming() {
        val raw = "event: message\n" +
            "data: {\"token\":\"S\",\"choices\":[{\"delta\":{\"content\":\"hello\"}}]}\n" +
            "\n" +
            "data: [DONE]\n" +
            "\n"
        val expected = "event: message\n" +
            "data: {\"token\":\"[redacted]\",\"choices\":[{\"delta\":{\"content\":\"hello\"}}]}\n" +
            "\n" +
            "data: [DONE]\n" +
            "\n"
        assertEquals(expected, r.redactText(raw, "text/event-stream"))
        assertFalse(r.redactText(raw, "text/event-stream").contains("\"S\""))
    }

    /** JSON 正文里 `key` 不是敏感字段（只有查询/表单才敏感）；`url` 嵌套字段仍按 URL 规则脱敏。 */
    @Test
    fun sseOnlyQuerySensitiveNamesStayInJsonBody() {
        assertEquals("data: {\"key\":\"S\"}\n", r.redactText("data: {\"key\":\"S\"}\n", "text/event-stream"))
        assertEquals(
            "data: {\"token\":\"[redacted]\"}\n",
            r.redactText("data: {\"token\":\"S\"}\n", "text/event-stream"),
        )
        assertEquals(
            "data: {\"url\":\"https://h.test/cb?token=%5Bredacted%5D\"}\n",
            r.redactText("data: {\"url\":\"https://h.test/cb?token=Q\"}\n", "text/event-stream"),
        )
    }

    @Test
    fun sseCrlfAndNoTrailingNewline() {
        assertEquals(
            "data: {\"token\":\"[redacted]\"}\r\n",
            r.redactText("data: {\"token\":\"S\"}\r\n", "text/event-stream"),
        )
        assertEquals(
            "data: {\"token\":\"[redacted]\"}",
            r.redactText("data: {\"token\":\"S\"}", "text/event-stream"),
        )
        assertEquals(
            "data: {\"token\":\"[redacted]\"}\r\n\r\n",
            r.redactText("data: {\"token\":\"S\"}\r\n\r\n", "text/event-stream"),
        )
        assertEquals(
            "data: {\"token\":\"[redacted]\"}\r\ndata: {\"token\":\"[redacted]\"}\n",
            r.redactText("data: {\"token\":\"A\"}\r\ndata: {\"token\":\"B\"}\n", "text/event-stream"),
        )
    }

    @Test
    fun sseLeadingWhitespacePreservedAndMalformedDataKept() {
        assertEquals(
            "data:   {\"token\":\"[redacted]\"}\n",
            r.redactText("data:   {\"token\":\"S\"}\n", "text/event-stream"),
        )
        assertEquals(
            "data:{\"token\":\"[redacted]\"}\n",
            r.redactText("data:{\"token\":\"S\"}\n", "text/event-stream"),
        )
        // 非 JSON 的 `data:` 行与上游一致按原文保留。
        assertEquals(
            "data: {broken\ndata:[DONE]\ndata: [DONE]\n",
            r.redactText("data: {broken\ndata:[DONE]\ndata: [DONE]\n", "text/event-stream"),
        )
        // data 后只有空白 → trim 后为空、解析失败 → 原样保留。
        assertEquals("data:   \n", r.redactText("data:   \n", "text/event-stream"))
        assertEquals("data:\n", r.redactText("data:\n", "text/event-stream"))
    }

    @Test
    fun sseBareJsonLinesRedactedOtherTextPreserved() {
        val raw = "{\"token\":\"S\"}\n" +
            "plain text line\n" +
            "{\"key\":\"v\"}\n" +
            "  {\"token\":\"S\"}  \n"
        val expected = "{\"token\":\"[redacted]\"}\n" +
            "plain text line\n" +
            "{\"key\":\"v\"}\n" +
            "{\"token\":\"[redacted]\"}\n"
        assertEquals(expected, r.redactText(raw, "text/event-stream"))
    }

    @Test
    fun sseEmptyWhitespaceAndPrefixPositionBoundaries() {
        assertEquals("", r.redactText("", "text/event-stream"))
        assertEquals("\n\n", r.redactText("\n\n", "text/event-stream"))
        // `data:` 必须位于行首；前面有空格或其它字符的行不算 SSE data 行。
        assertEquals("xdata: {\"token\":\"S\"}\n", r.redactText("xdata: {\"token\":\"S\"}\n", "text/event-stream"))
        assertEquals(" data: {\"token\":\"S\"}\n", r.redactText(" data: {\"token\":\"S\"}\n", "text/event-stream"))
        assertEquals("datax: {\"token\":\"S\"}\n", r.redactText("datax: {\"token\":\"S\"}\n", "text/event-stream"))
        // 仅 `\r` 行尾不当作换行分隔（上游按 `\n` 切行）：整段 `data:` 行的 \r 被 JSON trim 掉后仍照常脱敏，
        // 且尾部 \r 不再输出；而普通文本行的 \r 原样保留。
        assertEquals("data: {\"token\":\"[redacted]\"}", r.redactText("data: {\"token\":\"S\"}\r", "text/event-stream"))
        assertEquals("xdata: {\"token\":\"S\"}\r", r.redactText("xdata: {\"token\":\"S\"}\r", "text/event-stream"))
        // SSE Content-Type 下，顶层是完整 JSON 时仍先走 JSON 分支并压紧。
        assertEquals("{\"token\":\"[redacted]\"}", r.redactText("{\"token\":\"S\"}", "text/event-stream"))
    }

    /**
     * 截断 / 残缺行的上游现状（见实现 KDoc 与报告「遗留风险」）：
     *  - SSE 声明下，不完整或非 JSON 的 `data:` 行按原文保留（上游 `redact.rs:387` 的 `Err(_) => output.push_str(body)`）；
     *  - 声明为 JSON 的残缺正文无法解析，整段替换为 `[redacted]`。
     * 已完整的 `data:` 行不受影响，仍被脱敏。
     */
    @Test
    fun sseMalformedTruncatedDataLinePreservedUpstreamParity() {
        val truncated = "data: {\"token\":\"S1\",\"content\":\"abc"
        assertEquals(truncated, r.redactText(truncated, "text/event-stream"))
        assertEquals(r.REDACTED, r.redactText(truncated, "application/json"))

        val mixed = "data: {\"token\":\"S1\"}\n\ndata: {\"content\":\"partial"
        assertEquals(
            "data: {\"token\":\"[redacted]\"}\n\ndata: {\"content\":\"partial",
            r.redactText(mixed, "text/event-stream"),
        )
        // 不完整行里的明文 token 是本测试锁住的「与上游一致」现状；若上游收紧，这里与 KDoc 一起改。
        assertTrue(r.redactText(mixed, "text/event-stream").contains("partial"))
        assertFalse(r.redactText(mixed, "text/event-stream").contains("\"S1\""))
    }

    // ------------------------------------------------------------------
    // 请求头
    // ------------------------------------------------------------------

    @Test
    fun redactHeadersLowercasesKeysAndMasksCredentials() {
        val out = r.redactHeaders(
            mapOf(
                "Authorization" to "Bearer x",
                "X-Goog-Api-Key" to "AIza",
                "Location" to "https://h.test/cb?token=1&ok=1",
                "Referer" to "https://h.test/r?token=2",
                "Content-Type" to "application/json",
                "X-Trace" to "abc",
                "X-IDE-Token" to "ide",
                "cookie2" to "c2",
            ),
        )
        assertEquals(
            mapOf(
                "authorization" to "[redacted]",
                "x-goog-api-key" to "[redacted]",
                "location" to "https://h.test/cb?token=%5Bredacted%5D&ok=1",
                "referer" to "https://h.test/r?token=%5Bredacted%5D",
                "content-type" to "application/json",
                "x-trace" to "abc",
                "x-ide-token" to "[redacted]",
                "cookie2" to "[redacted]",
            ),
            out,
        )
        // 同名（忽略大小写）后到覆盖。
        assertEquals(mapOf("x-trace" to "2"), r.redactHeaders(mapOf("X-Trace" to "1", "x-trace" to "2")))
        assertEquals(mapOf("authorization" to "[redacted]"), r.redactHeaders(mapOf("Authorization" to "a", "authorization" to "b")))
        // 非敏感头里的 URL 不按 URL 规则改写（只有 location/referer 才改写）。
        assertEquals(
            mapOf("x-origin-url" to "https://h.test/cb?token=PLAIN"),
            r.redactHeaders(mapOf("X-Origin-Url" to "https://h.test/cb?token=PLAIN")),
        )
    }

    @Test
    fun redactHeaderObjectPreservesCaseAndMasksNonString() {
        val input = jobj(
            "Location" to JsonPrimitive("https://h.test/cb?token=1&ok=1"),
            "X-Api-Key" to JsonPrimitive(123),
            "Content-Type" to JsonPrimitive("application/json"),
            "X-Trace" to JsonPrimitive(7),
        )
        val out = r.redactHeaderObject(input)
        assertEquals(
            """{"Location":"https://h.test/cb?token=%5Bredacted%5D&ok=1","X-Api-Key":"[redacted]","Content-Type":"application/json","X-Trace":7}""",
            out.toString(),
        )
        // 入参不被修改。
        assertEquals(123, (input["X-Api-Key"] as JsonPrimitive).content.toInt())
        // 非字符串的 location 无法检查，原样保留（上游 `if let Some(raw) = value.as_str()`）。
        assertEquals("""{"Location":7}""", r.redactHeaderObject(jobj("Location" to JsonPrimitive(7))).toString())
    }

    @Test
    fun headerVariantsAndContentTypeLookup() {
        // 归一化名单能识别分隔符变体；SENSITIVE_HEADERS 按原始小写名精确匹配（上游同口径）。
        assertEquals(mapOf("x_goog_api_key" to "[redacted]"), r.redactHeaders(mapOf("X_Goog_Api_Key" to "k")))
        assertEquals(mapOf("x-workbuddy-token" to "[redacted]"), r.redactHeaders(mapOf("X-WorkBuddy-Token" to "t")))
        assertEquals(mapOf("x-ide-token" to "[redacted]"), r.redactHeaders(mapOf("X-IDE-Token" to "t")))
        assertEquals(mapOf("x_ide_auth" to "ida"), r.redactHeaders(mapOf("X_Ide_Auth" to "ida")))
        assertEquals(mapOf("x_ide_token" to "idt"), r.redactHeaders(mapOf("X_Ide_Token" to "idt")))

        assertEquals("application/json; charset=utf-8", r.contentType(headers("Content-Type" to "application/json; charset=utf-8")))
        assertEquals("text/event-stream", r.contentType(headers("content-type" to "text/event-stream")))
        assertEquals("application/problem+json", r.contentType(jobj("CONTENT-TYPE" to JsonPrimitive("application/problem+json"))))
        assertNull(r.contentType(null))
        assertNull(r.contentType(headers("X-Content-Type" to "application/json")))
        assertNull(r.contentType(jobj("Content-Type" to JsonPrimitive(123))))
        // 首个 content-type 值不是字符串时继续向后找（上游 find_map 语义）。
        assertEquals(
            "application/problem+json",
            r.contentType(jobj("Content-Type" to JsonPrimitive(123), "content-type" to JsonPrimitive("application/problem+json"))),
        )
    }

    // ------------------------------------------------------------------
    // 响应隐藏判定
    // ------------------------------------------------------------------

    @Test
    fun hideResponsePartsMarkupContentTypes() {
        for (ct in listOf(
            "text/html",
            "text/html; charset=utf-8",
            "TEXT/HTML ; charset=UTF-8",
            "application/xhtml+xml",
            "TEXT/JAVASCRIPT",
            "application/javascript; charset=UTF-8",
            "text/ecmascript",
            "application/ecmascript",
        )) {
            assertTrue("应隐藏标记类响应：$ct", r.hideResponseParts("https://anything.example/x", headers("Content-Type" to ct)))
        }
        for (ct in listOf(
            "text/plain",
            "application/json",
            "text/event-stream",
            "text/html-ish",
            "application/x-javascript",
            "application/javascript2",
        )) {
            assertFalse("不应隐藏：$ct", r.hideResponseParts("https://anything.example/x", headers("Content-Type" to ct)))
        }
        assertFalse(r.hideResponseParts("https://anything.example/x", headers("X-Other" to "text/html")))
        assertFalse(r.hideResponseParts("https://anything.example/x", null))
    }

    @Test
    fun hideResponsePartsCodeartsCredentialEndpoints() {
        // 换证端点：必须 https 且默认 443 端口（未写端口或显式 :443）。
        assertTrue(r.hideResponseParts("https://sts.cn-north-4.myhuaweicloud.com/v1/oauth2/tokens", null))
        assertTrue(r.hideResponseParts("https://sts.cn-north-4.myhuaweicloud.com:443/v1/oauth2/tokens/", null))
        assertTrue(r.hideResponseParts("https://sts.cn-north-4.myhuaweicloud.com/v1/oauth2/tokens?x=1", headers("Content-Type" to "application/json")))
        assertTrue(r.hideResponseParts("HTTPS://STS.CN-NORTH-4.MYHUAWEICLOUD.COM/v1/oauth2/tokens", null))
        assertTrue(r.hideResponseParts("https://snap-access.cn-north-4.myhuaweicloud.com/snap-manager/v1/login/ticket", null))
        assertTrue(r.hideResponseParts("https://snap-access.cn-north-4.myhuaweicloud.com/snap-manager/v1/login/ticket/", null))

        assertFalse(r.hideResponseParts("http://sts.cn-north-4.myhuaweicloud.com/v1/oauth2/tokens", null))
        assertFalse(r.hideResponseParts("https://sts.cn-north-4.myhuaweicloud.com:8443/v1/oauth2/tokens", null))
        assertFalse(r.hideResponseParts("https://sts.cn-north-4.myhuaweicloud.com/v1/oauth2/token", null))
        assertFalse(r.hideResponseParts("https://sts.cn-north-4.myhuaweicloud.com/v1/oauth2/tokens/extra", null))
        assertFalse(r.hideResponseParts("https://sts.cn-north-4.myhuaweicloud.evil.test/v1/oauth2/tokens", null))
        assertFalse(r.hideResponseParts("https://snap-access.cn-north-4.myhuaweicloud.com/snap-manager/v1/login/tickets", null))
        assertFalse(r.hideResponseParts("not a url", null))
    }

    @Test
    fun hideResponsePartsKukuPassportCatxEndpoints() {
        assertTrue(r.hideResponseParts("https://kuku.baidu.com/operation/activitys/kukuPcSignAct/main?x=1", null))
        assertTrue(r.hideResponseParts("https://kuku.baidu.com/operation/activitys/api/getJsToken/", null))
        assertTrue(r.hideResponseParts("https://KUKU.BAIDU.COM/operation/activitys/kukuPcSignAct/main", null))
        assertTrue(r.hideResponseParts("https://passport.baidu.com/v3/login/api/auth/", null))
        assertTrue(r.hideResponseParts("https://passport.baidu.com/v3/login/api/auth", headers("Content-Type" to "application/json")))
        assertTrue(r.hideResponseParts("https://catx.nocode.cn/api/gateway/passport/poll-token", null))

        assertFalse(r.hideResponseParts("https://catx.nocode.cn/api/gateway/passport/poll-tokenX", null))
        assertFalse(r.hideResponseParts("https://kuku.baidu.com/operation/activitys/api/getJsToken2", null))
        assertFalse(r.hideResponseParts("https://kuku.baidu.com/", null))
        assertFalse(r.hideResponseParts("https://passport.baidu.com/v3/login/api/authx", null))
        assertFalse(r.hideResponseParts("https://evil.passport.baidu.com/v3/login/api/auth", null))
        assertFalse(r.hideResponseParts("https://catx.nocode.cn/api/gateway/passport/poll-token/extra", null))
        // 非 CodeArts 端点只按 (host, path) 匹配，不要求 https/443（上游 `hide_response_parts` 第二支）。
        assertTrue(r.hideResponseParts("http://passport.baidu.com/v3/login/api/auth", headers("Content-Type" to "text/plain")))
        assertTrue(r.hideResponseParts("https://passport.baidu.com:8443/v3/login/api/auth", null))
        assertFalse(r.hideResponseParts("http://passport.baidu.com/v3/login/api/oauth", null))
    }

    @Test
    fun hideResponsePartsMalformedUrlOnlyHiddenByMarkup() {
        assertEquals(false, r.hideResponseParts("not a url", null))
        assertEquals(false, r.hideResponseParts("not a url", headers("Content-Type" to "text/plain")))
        assertEquals(false, r.hideResponseParts("/relative/operation/activitys/kukuPcSignAct/main", null))
        // 标记类 Content-Type 的判定先于 URL 解析：畸形 URL 也会隐藏。
        assertEquals(true, r.hideResponseParts("not a url", headers("Content-Type" to "text/html; charset=utf-8")))
    }

    // ------------------------------------------------------------------
    // 条目级脱敏
    // ------------------------------------------------------------------

    @Test
    fun entryRedactsAllPartsAndPreservesMetadata() {
        val entry = DebugTrafficEntry(
            id = "req-1",
            ts = 1_700_000_000_000L,
            url = "https://user:pw@generativelanguage.googleapis.com/v1beta/models/gemini:streamGenerateContent?alt=sse&key=AIzaSECRET",
            provider = "gemini",
            requestHeaders = headers(
                "Authorization" to "Bearer REQHEADERSECRET",
                "X-Goog-Api-Key" to "AIzaKEY",
                "Content-Type" to "application/json",
                "X-Trace-Id" to "trace-1",
            ),
            requestBody = json(
                """{"model":"gemini","contents":[{"text":"hi"}],"api_key":"KEY","system":"{\"token\":\"INNER\"}"}""",
            ),
            status = 200,
            responseHeaders = headers(
                "Content-Type" to "text/event-stream",
                "Set-Cookie" to "SESSION=COOKIESECRET",
                "X-Request-Id" to "r-1",
            ),
            responseBody = "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}],\"access_token\":\"STREAMSECRET\"}\n\ndata: [DONE]\n\n",
            truncated = true,
            captureMode = "errors_only",
        )

        val out = r.redactEntry(entry)

        // 不参与脱敏的元数据与遗留截断标记原样带回。
        assertEquals("req-1", out.id)
        assertEquals(1_700_000_000_000L, out.ts)
        assertEquals("gemini", out.provider)
        assertEquals(200, out.status)
        assertEquals(true, out.truncated)
        assertEquals("errors_only", out.captureMode)

        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini:streamGenerateContent?alt=sse&key=%5Bredacted%5D",
            out.url,
        )
        assertEquals("[redacted]", out.requestHeaders["Authorization"]!!.asText())
        assertEquals("[redacted]", out.requestHeaders["X-Goog-Api-Key"]!!.asText())
        assertEquals("application/json", out.requestHeaders["Content-Type"]!!.asText())
        assertEquals("trace-1", out.requestHeaders["X-Trace-Id"]!!.asText())

        assertEquals(
            """{"model":"gemini","contents":[{"text":"hi"}],"api_key":"[redacted]","system":"{\"token\":\"[redacted]\"}"}""",
            out.requestBody.toString(),
        )
        assertEquals("text/event-stream", out.responseHeaders!!["Content-Type"]!!.asText())
        assertEquals("[redacted]", out.responseHeaders!!["Set-Cookie"]!!.asText())
        assertEquals("r-1", out.responseHeaders!!["X-Request-Id"]!!.asText())
        assertEquals(
            "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}],\"access_token\":\"[redacted]\"}\n\ndata: [DONE]\n\n",
            out.responseBody,
        )
        assertFalse(out.responseBody!!.contains("STREAMSECRET"))

        // 入参保持原样（纯函数、不就地修改）。
        assertTrue(entry.url.contains("AIzaSECRET"))
        assertEquals("Bearer REQHEADERSECRET", entry.requestHeaders["Authorization"]!!.asText())
        assertTrue(entry.requestBody.toString().contains("\"KEY\""))
        assertTrue(entry.responseBody!!.contains("STREAMSECRET"))
        assertEquals("SESSION=COOKIESECRET", entry.responseHeaders!!["Set-Cookie"]!!.asText())
    }

    @Test
    fun entryHidesMarkupAndCredentialResponses() {
        val markup = DebugTrafficEntry(
            url = "https://api.example.com/v1/login",
            responseHeaders = headers("Content-Type" to "text/html; charset=utf-8"),
            responseBody = "<html><body>token=HTMLSECRET</body></html>",
        )
        assertEquals(r.REDACTED, r.redactEntry(markup).responseBody)

        // CodeArts 换证响应即使声明 JSON 且字段名不在敏感名单（accessKeyId/secretAccessKey 其实在，但这里用 ak/sk），
        // 也按端点整体隐藏，不依赖键名猜测。
        val codearts = DebugTrafficEntry(
            url = "https://sts.cn-north-4.myhuaweicloud.com:443/v1/oauth2/tokens",
            requestHeaders = headers("Content-Type" to "application/x-www-form-urlencoded"),
            requestBody = JsonPrimitive("grant_type=client_credentials&client_secret=CSECRET"),
            responseHeaders = headers("Content-Type" to "application/json"),
            responseBody = """{"ak":"AKSECRET","sk":"SKSECRET","sts":"STSECRET"}""",
        )
        val codeartsOut = r.redactEntry(codearts)
        assertEquals("https://sts.cn-north-4.myhuaweicloud.com/v1/oauth2/tokens", codeartsOut.url)
        assertEquals(
            "grant_type=client_credentials&client_secret=%5Bredacted%5D",
            (codeartsOut.requestBody as JsonPrimitive).content,
        )
        assertEquals(r.REDACTED, codeartsOut.responseBody)
        assertFalse(codeartsOut.responseBody!!.contains("AKSECRET"))

        val kuku = DebugTrafficEntry(
            url = "https://kuku.baidu.com/operation/activitys/kukuPcSignAct/main",
            responseHeaders = headers("Content-Type" to "application/json"),
            responseBody = """{"token":"KUKUTOEN","cookie":"KUKUCOOKIE"}""",
        )
        assertEquals(r.REDACTED, r.redactEntry(kuku).responseBody)

        // 普通 JSON 响应按字段脱敏；无响应头时仍按正文规则处理。
        val jsonResponse = DebugTrafficEntry(
            url = "https://api.example.com/v1/chat",
            responseHeaders = headers("Content-Type" to "application/json; charset=utf-8"),
            responseBody = """{"result":{"access_token":"RTOK","user":"u"}}""",
        )
        assertEquals("""{"result":{"access_token":"[redacted]","user":"u"}}""", r.redactEntry(jsonResponse).responseBody)

        val noHeaders = DebugTrafficEntry(
            url = "https://api.example.com/v1/chat",
            responseHeaders = null,
            responseBody = """{"token":"T"}""",
        )
        assertEquals("""{"token":"[redacted]"}""", r.redactEntry(noHeaders).responseBody)
    }

    @Test
    fun entryRequestFormBodyUsesRequestContentType() {
        val entry = DebugTrafficEntry(
            url = "https://api.example.com/oauth/token",
            requestHeaders = headers("Content-Type" to "application/x-www-form-urlencoded; charset=utf-8"),
            requestBody = JsonPrimitive("access_token=S1&model=gpt&redirect=https%3A%2F%2Fa.test%2F%3Ftoken%3DS2"),
            responseHeaders = headers("Content-Type" to "application/json"),
            responseBody = """{"token":"R1","ok":true}""",
        )
        val out = r.redactEntry(entry)
        assertEquals(
            "access_token=%5Bredacted%5D&model=gpt&redirect=https%3A%2F%2Fa.test%2F%3Ftoken%3D%255Bredacted%255D",
            (out.requestBody as JsonPrimitive).content,
        )
        val formBody = out.requestBody
        assertTrue(formBody is JsonPrimitive && formBody.isString)
        assertEquals("""{"token":"[redacted]","ok":true}""", out.responseBody)

        // 请求体是非字符串 JSON 时走 `value(&value)`，不受 Content-Type 影响。
        val structured = DebugTrafficEntry(
            requestHeaders = headers("Content-Type" to "application/x-www-form-urlencoded"),
            requestBody = json("""{"token":"S","model":"m"}"""),
        )
        assertEquals("""{"token":"[redacted]","model":"m"}""", r.redactEntry(structured).requestBody.toString())
    }

    @Test
    fun entryResponseBodyNullStaysNull() {
        val entry = DebugTrafficEntry(
            id = "req-null",
            url = "https://api.example.com/v1/chat",
            requestHeaders = headers("Authorization" to "Bearer T", "Content-Type" to "application/json"),
            requestBody = json("""{"token":"X"}"""),
            responseHeaders = null,
            responseBody = null,
            truncated = false,
            errorAttempts = emptyList(),
        )
        val out = r.redactEntry(entry)
        assertNull(out.responseHeaders)
        assertNull(out.responseBody)
        assertTrue(out.errorAttempts.isEmpty())
        assertEquals("[redacted]", out.requestHeaders["Authorization"]!!.asText())
        assertEquals("""{"token":"[redacted]"}""", out.requestBody.toString())
    }

    @Test
    fun entryErrorAttemptsRedactedIndependently() {
        val attempt0 = DebugTrafficErrorAttempt(
            url = "https://api.example.com/v1/chat?api_key=secret123",
            requestHeaders = headers("x-api-key" to "secret-xyz", "Content-Type" to "application/json"),
            requestBody = json("""{"model":"gemini-3","token":"T1"}"""),
            responseHeaders = headers("Content-Type" to "application/json"),
            responseBody = """{"error":{"message":"invalid schema","token":"E1"}}""",
        )
        val attempt1 = DebugTrafficErrorAttempt(
            url = "https://sts.cn-north-4.myhuaweicloud.com/v1/oauth2/tokens",
            requestHeaders = headers("Content-Type" to "application/x-www-form-urlencoded"),
            requestBody = JsonPrimitive("grant_type=x&client_secret=CS1"),
            responseHeaders = headers("Content-Type" to "application/json"),
            responseBody = """{"error":"invalid","sk":"SK1"}""",
        )
        val entry = DebugTrafficEntry(
            id = "req-attempts",
            url = "https://api.ok.example.com/v1/chat",
            requestHeaders = headers("Content-Type" to "application/json"),
            requestBody = json("""{"token":"P"}"""),
            responseHeaders = headers("Content-Type" to "text/event-stream"),
            responseBody = "data: {\"token\":\"P\"}\n",
            errorAttempts = listOf(attempt0, attempt1),
        )

        val out = r.redactEntry(entry)
        assertEquals(2, out.errorAttempts.size)

        val first = out.errorAttempts[0]
        assertEquals("https://api.example.com/v1/chat?api_key=%5Bredacted%5D", first.url)
        assertEquals("[redacted]", first.requestHeaders["x-api-key"]!!.asText())
        assertEquals("""{"model":"gemini-3","token":"[redacted]"}""", first.requestBody.toString())
        assertEquals("""{"error":{"message":"invalid schema","token":"[redacted]"}}""", first.responseBody)
        assertFalse(first.url.contains("secret123"))

        val second = out.errorAttempts[1]
        assertEquals("https://sts.cn-north-4.myhuaweicloud.com/v1/oauth2/tokens", second.url)
        assertEquals("grant_type=x&client_secret=%5Bredacted%5D", (second.requestBody as JsonPrimitive).content)
        assertEquals(r.REDACTED, second.responseBody)
        assertFalse(second.responseBody!!.contains("SK1"))

        // 单条函数与条目内结果一致（纯函数）；原尝试对象不被就地修改。
        assertEquals(first, r.redactErrorAttempt(attempt0))
        assertEquals(second, r.redactErrorAttempt(attempt1))
        assertEquals("https://api.example.com/v1/chat?api_key=secret123", attempt0.url)
        assertEquals("secret-xyz", attempt0.requestHeaders["x-api-key"]!!.asText())
        assertEquals("application/json", attempt1.responseHeaders!!["Content-Type"]!!.asText())
        // 原响应体保持明文（整段隐藏只发生在 attempt 级、依赖 URL 判定；单独按 JSON 文本脱敏不会隐藏 sk 键）。
        assertEquals("""{"error":"invalid","sk":"SK1"}""", attempt1.responseBody)
        assertEquals("""{"error":"invalid","sk":"SK1"}""", r.redactText(attempt1.responseBody!!, "application/json"))
    }

    // ------------------------------------------------------------------
    // 常量、留存口径
    // ------------------------------------------------------------------

    @Test
    fun constantsMirrorUpstream() {
        assertEquals("[redacted]", r.REDACTED)
        assertEquals(500, r.MAX_ENTRIES)
        assertEquals(16, r.MAX_ERROR_ATTEMPTS_PER_REQUEST)
        assertEquals(4, r.MAX_URL_NESTING_DEPTH)
        assertEquals(64, r.MAX_VALUE_NESTING_DEPTH)
        assertEquals(
            listOf(
                "authorization", "proxy-authorization", "cookie", "cookie2", "set-cookie", "x-api-key",
                "x-goog-api-key", "api-key", "x-auth-token", "x-access-token", "x-refresh-token",
                "x-ide-token", "x-ide-auth", "x-workbuddy-token", "x-raccoon-token", "x-cline-token",
                "x-qoder-token", "x-catpaw-cookie", "x-autoclaw-token", "sgcookie", "x-authorization",
                "x-security-token", "x-acs-security-token", "dpop",
            ),
            r.SENSITIVE_HEADER_NAMES.toList(),
        )
    }

    /** 上游 v3.7.8 不按大小截断单条正文；`truncated` 只是透传的历史标记。 */
    @Test
    fun bodiesAreNotTruncatedBySize() {
        val bigContent = "y".repeat(200_000)
        val plain = "x".repeat(200_000)
        assertEquals(plain, r.redactText(plain, "text/plain"))

        val bigJson = """{"content":"$bigContent","token":"BIGTOKEN"}"""
        val out = r.redactJson(json(bigJson))
        val obj = out as JsonObject
        assertEquals(200_000, (obj["content"] as JsonPrimitive).content.length)
        assertEquals("[redacted]", (obj["token"] as JsonPrimitive).content)

        val sseBody = "data: {\"content\":\"$bigContent\",\"token\":\"S\"}\n"
        val sseOut = r.redactText(sseBody, "text/event-stream")
        assertTrue(sseOut.contains(bigContent))
        assertFalse(sseOut.contains("\"S\""))

        val entry = DebugTrafficEntry(
            url = "https://api.example.com/v1/chat",
            requestBody = JsonPrimitive(bigJson),
            responseBody = sseBody,
            truncated = true,
        )
        val outEntry = r.redactEntry(entry)
        assertTrue(outEntry.truncated)
        assertTrue((outEntry.requestBody as JsonPrimitive).content.length > 200_000)
        assertTrue(outEntry.responseBody!!.contains(bigContent))
    }
}