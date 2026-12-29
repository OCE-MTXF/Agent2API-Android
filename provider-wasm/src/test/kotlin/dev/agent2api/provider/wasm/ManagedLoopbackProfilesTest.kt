package dev.agent2api.provider.wasm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure tests for the v3.7.6 `managed_login` / `custom_loopback_profiles` policy.
 * The first three tests are direct ports of upstream `managed_policy.rs` tests
 * (`custom_loopback_profile_supports_flexible_callback_options_and_enforces_guardrails`,
 * `custom_loopback_allows_migrated_v2_ids_ten_ports_and_blocks_legacy_collisions`).
 */
class ManagedLoopbackProfilesTest {

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text.trimIndent()).jsonObject

    private fun parseOk(text: String): ManagedLoginDeclaration {
        val result = ManagedLoginPolicy.parse(obj(text))
        assertTrue("expected parse success, got $result", result is ManagedLoginParseResult.Success)
        return (result as ManagedLoginParseResult.Success).declaration
    }

    private fun parseFails(text: String) {
        val result = ManagedLoginPolicy.parse(obj(text))
        assertTrue("expected parse failure, got $result", result is ManagedLoginParseResult.Failure)
    }

    private fun custom(
        id: String = "demo.cb.v1",
        method: Long = 0L,
        host: String = "127.0.0.1",
        path: String = "/cb",
        ports: List<Int> = listOf(0),
        origins: List<String> = listOf("https://auth.example.com"),
        callbackMethod: CallbackMethod = CallbackMethod.GET,
        requireState: Boolean = true,
        stateParam: String? = null,
        codeParam: String? = null,
        redirectInQuery: Boolean = true,
        redirectParam: String? = null,
        allowPollCompletion: Boolean = false,
    ) = CustomLoopbackProfile(
        id = id, method = method, host = host, path = path, ports = ports, authorizationOrigins = origins,
        callbackMethod = callbackMethod, requireState = requireState, stateParam = stateParam, codeParam = codeParam,
        redirectInQuery = redirectInQuery, redirectParam = redirectParam, allowPollCompletion = allowPollCompletion,
    )

    private fun decl(
        customs: List<CustomLoopbackProfile> = listOf(custom()),
        methods: List<Long> = listOf(0L),
        loopback: List<String> = emptyList(),
        origins: List<String> = emptyList(),
    ) = ManagedLoginDeclaration(methods = methods, loopbackProfiles = loopback, customLoopbackProfiles = customs, authorizationOrigins = origins)

    private fun assertError(errors: List<String>, expected: String) {
        assertTrue("expected error '$expected' in $errors", errors.any { it == expected })
    }

    private fun originList(prefix: String, count: Int): List<String> = (0 until count).map { "https://$prefix$it.example.com" }

    // ------------------------------------------------------------ upstream test ports

    @Test
    fun upstreamFlexibleCallbackOptionsAndGuardrails() {
        val valid = parseOk(
            """
            {
              "methods": [0],
              "custom_loopback_profiles": [
                {
                  "id": "demo.stateless.v1", "method": 0, "host": "127.0.0.1", "path": "/callback",
                  "ports": [0], "authorization_origins": ["https://auth.example.com"],
                  "require_state": false, "code_param": "ticket", "redirect_in_query": false
                },
                {
                  "id": "demo.post.v1", "method": 0, "host": "127.0.0.1", "path": "/post-cb",
                  "ports": [0], "authorization_origins": ["https://auth.example.com"],
                  "callback_method": "post_form", "state_param": "nonce", "code_param": "token",
                  "redirect_param": "callback", "allow_poll_completion": true
                }
              ]
            }
            """,
        )
        assertEquals(emptyList<String>(), ManagedLoginPolicy.validate(valid, "demo-provider"))

        val p1 = ManagedLoginPolicy.profile(valid, "demo-provider", 0L, "demo.stateless.v1")
        assertNotNull(p1)
        assertEquals(listOf("https://auth.example.com"), p1!!.origins)
        assertEquals(ManagedCallbackKind.GENERIC_OAUTH_CODE, p1.callbackKind)
        val r1 = p1.generic!!
        assertFalse(r1.requireState)
        assertFalse(r1.redirectInQuery)
        assertEquals("ticket", r1.codeParam)
        assertEquals(CallbackMethod.GET, r1.callbackMethod)
        assertFalse(r1.allowPollCompletion)

        val p2 = ManagedLoginPolicy.profile(valid, "demo-provider", 0L, "demo.post.v1")!!
        val r2 = p2.generic!!
        assertEquals(CallbackMethod.POST_FORM, r2.callbackMethod)
        assertTrue(r2.allowPollCompletion)
        assertEquals("nonce", r2.stateParam)
        assertEquals("token", r2.codeParam)
        assertEquals("callback", r2.redirectParam)
        assertEquals(listOf("https://auth.example.com"), ManagedLoginPolicy.origins(valid, "demo-provider", 0L))
    }

    @Test
    fun upstreamGuardrailRejections() {
        // require_state=false with a fixed port is rejected (CSRF guard)
        val fixedStateless = parseOk(
            """
            {"methods":[0],"custom_loopback_profiles":[{
              "id":"demo.bad-port.v1","method":0,"host":"127.0.0.1","path":"/cb","ports":[18432],
              "authorization_origins":["https://auth.example.com"],"require_state":false}]}
            """,
        )
        assertError(
            ManagedLoginPolicy.validate(fixedStateless, "demo-provider"),
            "自定义本地回调关闭 state 校验时必须仅使用随机本机端口（ports: [0]）",
        )

        // state_param declared while require_state=false
        val badStateParam = parseOk(
            """
            {"methods":[0],"custom_loopback_profiles":[{
              "id":"demo.bad-state.v1","method":0,"host":"127.0.0.1","path":"/cb","ports":[0],
              "authorization_origins":["https://auth.example.com"],"require_state":false,"state_param":"s"}]}
            """,
        )
        assertError(
            ManagedLoginPolicy.validate(badStateParam, "demo-provider"),
            "自定义本地回调关闭 state 校验时不能同时声明 state_param",
        )

        // redirect_param declared while redirect_in_query=false
        val badRedirect = parseOk(
            """
            {"methods":[0],"custom_loopback_profiles":[{
              "id":"demo.bad-redir.v1","method":0,"host":"127.0.0.1","path":"/cb","ports":[0],
              "authorization_origins":["https://auth.example.com"],"redirect_in_query":false,"redirect_param":"next"}]}
            """,
        )
        assertError(
            ManagedLoginPolicy.validate(badRedirect, "demo-provider"),
            "自定义本地回调关闭查询串回调地址校验时不能同时声明 redirect_param",
        )
    }

    @Test
    fun upstreamMigratedV2IdsTenPortsAndLegacyCollisions() {
        val valid = parseOk(
            """
            {
              "methods": [0],
              "custom_loopback_profiles": [
                {
                  "id": "trae.pkce.v2", "method": 0, "host": "127.0.0.1", "path": "/authorize",
                  "ports": [0], "authorization_origins": ["https://www.trae.cn"]
                },
                {
                  "id": "kiro.aws.v2", "method": 0, "host": "127.0.0.1", "path": "/oauth/callback",
                  "ports": [3128, 4649, 6588, 8008, 9091, 49153, 50153, 51153, 52153, 53153],
                  "authorization_origins": [
                    "https://oidc.us-east-1.amazonaws.com",
                    "https://oidc.eu-central-1.amazonaws.com",
                    "https://oidc.ap-northeast-1.amazonaws.com",
                    "https://oidc.ap-southeast-1.amazonaws.com",
                    "https://oidc.us-west-2.amazonaws.com"
                  ]
                }
              ]
            }
            """,
        )
        assertEquals(emptyList<String>(), ManagedLoginPolicy.validate(valid, "any-provider"))
        val kiro = ManagedLoginPolicy.profile(valid, "any-provider", 0L, "kiro.aws.v2")!!
        assertEquals(10, kiro.ports.size)
        assertEquals(5, kiro.origins.size)

        for (legacy in ManagedLoginPolicy.LEGACY_BUILTIN_PROFILE_IDS) {
            val collides = parseOk(
                """
                {"methods":[0],"custom_loopback_profiles":[{
                  "id":"$legacy","method":0,"host":"127.0.0.1","path":"/cb","ports":[0],
                  "authorization_origins":["https://auth.example.com"]}]}
                """,
            )
            assertError(ManagedLoginPolicy.validate(collides, "any-provider"), "自定义本地回调配置标识无效或重复")
        }
    }

    @Test
    fun legacyBlockListIsExactSixIdsAndPrefixesAreAllowed() {
        assertEquals(
            listOf(
                "autoclaw-intl.zai.v1", "autoclaw-intl.google.v1", "catpaw.passport.v1",
                "kiro.portal.v1", "kiro.aws.v1", "trae.pkce.v1",
            ),
            ManagedLoginPolicy.LEGACY_BUILTIN_PROFILE_IDS,
        )
        val allowed = listOf(
            "trae.pkce.v2", "trae.pkce.v10", "trae.pkce.v1-x", "kiro.aws.v2", "kiro.portal.v2",
            "catpaw.passport.v2", "autoclaw-intl.google.v2", "autoclaw-intl.zai.v2",
        )
        for (id in allowed) {
            assertTrue("$id should be a valid custom id", ManagedLoginPolicy.isValidCustomProfileId(id))
        }
        val customs = allowed.mapIndexed { i, id -> custom(id = id, path = "/cb$i") }
        assertEquals(emptyList<String>(), ManagedLoginPolicy.validate(decl(customs = customs), "any-provider"))
        // 8 profiles is the boundary
        assertEquals(ManagedLoginPolicy.MAX_CUSTOM_LOOPBACK_PROFILES, customs.size)
    }

    // ------------------------------------------------------------------ legacy built-ins

    @Test
    fun legacyBuiltinProfilesValidateAndResolveForTheirProviderAndMethod() {
        val zai = decl(customs = emptyList(), loopback = listOf("autoclaw-intl.zai.v1"))
        assertEquals(emptyList<String>(), ManagedLoginPolicy.validate(zai, "autoclaw-intl"))
        val zaiProfile = ManagedLoginPolicy.profile(zai, "autoclaw-intl", 0L, "autoclaw-intl.zai.v1")!!
        assertEquals("localhost", zaiProfile.host)
        assertEquals("/auth/callback-zai", zaiProfile.path)
        assertEquals(listOf(18432, 19654, 19723, 53699), zaiProfile.ports)
        assertEquals(emptyList<String>(), zaiProfile.origins)
        assertEquals(ManagedCallbackKind.AUTOCLAW_CODE, zaiProfile.callbackKind)

        val google = decl(
            customs = emptyList(), methods = listOf(0L, 1L),
            loopback = listOf("autoclaw-intl.google.v1"), origins = listOf("https://accounts.google.com"),
        )
        assertEquals(emptyList<String>(), ManagedLoginPolicy.validate(google, "autoclaw-intl"))
        assertNotNull(ManagedLoginPolicy.profile(google, "autoclaw-intl", 1L, "autoclaw-intl.google.v1"))
        assertNull(ManagedLoginPolicy.profile(google, "autoclaw-intl", 0L, "autoclaw-intl.google.v1"))
        assertEquals(listOf("https://accounts.google.com"), ManagedLoginPolicy.origins(google, "autoclaw-intl", 1L))

        val catpaw = decl(customs = emptyList(), loopback = listOf("catpaw.passport.v1"), origins = listOf("https://catpaw.meituan.com"))
        assertEquals(emptyList<String>(), ManagedLoginPolicy.validate(catpaw, "catpaw"))
        assertEquals(ManagedCallbackKind.CATPAW_PASSPORT, ManagedLoginPolicy.profile(catpaw, "catpaw", 0L, "catpaw.passport.v1")!!.callbackKind)

        val trae = decl(customs = emptyList(), loopback = listOf("trae.pkce.v1"), origins = listOf("https://www.trae.cn"))
        assertEquals(emptyList<String>(), ManagedLoginPolicy.validate(trae, "trae"))
        val traeProfile = ManagedLoginPolicy.profile(trae, "trae", 0L, "trae.pkce.v1")!!
        assertEquals(ManagedCallbackKind.TRAE_CODE, traeProfile.callbackKind)
        assertEquals(listOf(0), traeProfile.ports)
        assertEquals("/authorize", traeProfile.path)

        val portal = decl(customs = emptyList(), loopback = listOf("kiro.portal.v1"), origins = listOf("https://app.kiro.dev"))
        assertEquals(emptyList<String>(), ManagedLoginPolicy.validate(portal, "kiro"))
        val portalProfile = ManagedLoginPolicy.profile(portal, "kiro", 0L, "kiro.portal.v1")!!
        assertEquals(ManagedLoginPolicy.KIRO_PORTS, portalProfile.ports)
        assertEquals("/signin/callback", portalProfile.path)
        assertEquals(listOf("https://app.kiro.dev"), ManagedLoginPolicy.origins(portal, "kiro", 0L))
    }

    @Test
    fun legacyBuiltinsApproveOnAnyDeclaredMethod() {
        // Unknown provider / wrong method / method not declared -> not approved
        val demoKiro = decl(customs = emptyList(), loopback = listOf("kiro.portal.v1"), origins = listOf("https://app.kiro.dev"))
        assertError(ManagedLoginPolicy.validate(demoKiro, "demo"), "托管登录回调配置尚未获主程序批准")

        val kiroMethod1 = decl(customs = emptyList(), methods = listOf(0L, 1L), loopback = listOf("kiro.portal.v1"), origins = listOf("https://app.kiro.dev"))
        assertEquals(emptyList<String>(), ManagedLoginPolicy.validate(kiroMethod1, "kiro"))

        val kiroMethodMissing = decl(customs = emptyList(), methods = listOf(1L), loopback = listOf("kiro.portal.v1"), origins = listOf("https://app.kiro.dev"))
        assertError(ManagedLoginPolicy.validate(kiroMethodMissing, "kiro"), "托管登录回调配置尚未获主程序批准")

        val traeOnKiro = decl(customs = emptyList(), loopback = listOf("trae.pkce.v1"), origins = listOf("https://www.trae.cn"))
        assertError(ManagedLoginPolicy.validate(traeOnKiro, "kiro"), "托管登录回调配置尚未获主程序批准")

        // Unknown legacy-like id in loopback_profiles is not approved (exact-match only)
        val unknown = decl(customs = emptyList(), loopback = listOf("trae.pkce.v2"), origins = listOf("https://www.trae.cn"))
        assertError(ManagedLoginPolicy.validate(unknown, "trae"), "托管登录回调配置尚未获主程序批准")
    }

    @Test
    fun legacyBuiltinProfileRequiresTopLevelOrigins() {
        val traeNoOrigin = decl(customs = emptyList(), loopback = listOf("trae.pkce.v1"))
        assertEquals(emptyList<String>(), ManagedLoginPolicy.validate(traeNoOrigin, "trae"))
        assertNull(ManagedLoginPolicy.profile(traeNoOrigin, "trae", 0L, "trae.pkce.v1"))

        val traeWrongOrigin = decl(customs = emptyList(), loopback = listOf("trae.pkce.v1"), origins = listOf("https://www.trae.cn.evil.example"))
        assertError(ManagedLoginPolicy.validate(traeWrongOrigin, "trae"), "托管授权页必须使用主程序批准的精确 HTTPS 来源")

        // Duplicate top-level origins are rejected
        val traeDuplicate = decl(
            customs = emptyList(), loopback = listOf("trae.pkce.v1"),
            origins = listOf("https://www.trae.cn", "https://www.trae.cn"),
        )
        assertError(ManagedLoginPolicy.validate(traeDuplicate, "trae"), "托管授权页必须使用主程序批准的精确 HTTPS 来源")
    }

    @Test
    fun kiroAwsOnlyRequiresFirstTwoOriginsAtProfileTime() {
        val fullTop = ManagedLoginPolicy.KIRO_AWS_ORIGINS
        val all = decl(customs = emptyList(), loopback = listOf("kiro.aws.v1"), origins = fullTop)
        assertEquals(emptyList<String>(), ManagedLoginPolicy.validate(all, "kiro"))
        assertEquals(fullTop, ManagedLoginPolicy.origins(all, "kiro", 0L))
        assertEquals(ManagedCallbackKind.KIRO_AWS, ManagedLoginPolicy.profile(all, "kiro", 0L, "kiro.aws.v1")!!.callbackKind)

        val firstTwoOnly = decl(customs = emptyList(), loopback = listOf("kiro.aws.v1"), origins = fullTop.take(2))
        assertEquals(emptyList<String>(), ManagedLoginPolicy.validate(firstTwoOnly, "kiro"))
        assertNotNull(ManagedLoginPolicy.profile(firstTwoOnly, "kiro", 0L, "kiro.aws.v1"))
        assertEquals(fullTop.take(2), ManagedLoginPolicy.origins(firstTwoOnly, "kiro", 0L))

        // Approved top-level list but missing the second mandatory AWS origin: valid manifest, no profile.
        val missingSecond = decl(
            customs = emptyList(), loopback = listOf("kiro.aws.v1"),
            origins = listOf(fullTop[0], fullTop[5], fullTop[33]),
        )
        assertEquals(emptyList<String>(), ManagedLoginPolicy.validate(missingSecond, "kiro"))
        assertNull(ManagedLoginPolicy.profile(missingSecond, "kiro", 0L, "kiro.aws.v1"))
        assertEquals(emptyList<String>(), ManagedLoginPolicy.origins(missingSecond, "kiro", 0L))

        // Missing the first mandatory AWS origin: also valid manifest, no profile.
        val missingFirst = decl(customs = emptyList(), loopback = listOf("kiro.aws.v1"), origins = listOf(fullTop[1], fullTop[33]))
        assertEquals(emptyList<String>(), ManagedLoginPolicy.validate(missingFirst, "kiro"))
        assertNull(ManagedLoginPolicy.profile(missingFirst, "kiro", 0L, "kiro.aws.v1"))
    }

    // ------------------------------------------------------------------------- limits

    @Test
    fun customProfileCountLimitIsEight() {
        val eight = (0 until 8).map { custom(id = "demo.c$it.v1", path = "/cb$it") }
        assertEquals(emptyList<String>(), ManagedLoginPolicy.validate(decl(customs = eight), "demo"))
        val nine = (0 until 9).map { custom(id = "demo.c$it.v1", path = "/cb$it") }
        assertEquals(listOf("托管登录权限声明无效"), ManagedLoginPolicy.validate(decl(customs = nine), "demo"))
    }

    @Test
    fun methodsBoundaryAndDuplicates() {
        val empty = decl(customs = emptyList(), methods = emptyList())
        assertEquals(listOf("托管登录权限声明无效"), ManagedLoginPolicy.validate(empty, "demo"))
        val sixteen = (0L until 16L).toList()
        assertTrue(ManagedLoginPolicy.validate(decl(customs = emptyList(), methods = sixteen), "demo").isEmpty())
        val seventeen = (0L until 17L).toList()
        assertEquals(listOf("托管登录权限声明无效"), ManagedLoginPolicy.validate(decl(customs = emptyList(), methods = seventeen), "demo"))
        val duplicate = decl(customs = emptyList(), methods = listOf(0L, 0L))
        assertEquals(listOf("托管登录权限声明无效"), ManagedLoginPolicy.validate(duplicate, "demo"))
        val maxBoundary = decl(methods = listOf(ManagedLoginPolicy.MAX_METHOD_INDEX), customs = listOf(custom(method = ManagedLoginPolicy.MAX_METHOD_INDEX)))
        assertTrue(ManagedLoginPolicy.validate(maxBoundary, "demo").isEmpty())
        val tooBig = decl(methods = listOf(ManagedLoginPolicy.MAX_METHOD_INDEX + 1), customs = listOf(custom(method = ManagedLoginPolicy.MAX_METHOD_INDEX + 1)))
        assertEquals(listOf("托管登录权限声明无效"), ManagedLoginPolicy.validate(tooBig, "demo"))
    }

    @Test
    fun portBoundariesAndUniqueness() {
        val sixteenPorts = listOf(0) + (1024..1038).toList() // 16 entries
        assertEquals(16, sixteenPorts.size)
        assertTrue(ManagedLoginPolicy.validate(decl(customs = listOf(custom(ports = sixteenPorts))), "demo").isEmpty())
        val seventeenPorts = listOf(0) + (1024..1039).toList() // 17 entries
        assertEquals(17, seventeenPorts.size)
        assertError(
            ManagedLoginPolicy.validate(decl(customs = listOf(custom(ports = seventeenPorts))), "demo"),
            "自定义本地回调端口列表数量无效（1–16 个）",
        )
        assertError(
            ManagedLoginPolicy.validate(decl(customs = listOf(custom(ports = emptyList()))), "demo"),
            "自定义本地回调端口列表数量无效（1–16 个）",
        )
        val portMessage = "自定义本地回调端口仅允许 0（随机高位端口）或 1024–65535 且不可重复"
        for (badPorts in listOf(listOf(1023), listOf(0, 1023), listOf(65536), listOf(1024, 1024), listOf(0, 0), listOf(-1), listOf(1024, 0, 1024))) {
            assertError(ManagedLoginPolicy.validate(decl(customs = listOf(custom(ports = badPorts))), "demo"), portMessage)
        }
        assertTrue(ManagedLoginPolicy.validate(decl(customs = listOf(custom(ports = listOf(1024)))), "demo").isEmpty())
        assertTrue(ManagedLoginPolicy.validate(decl(customs = listOf(custom(ports = listOf(65535)))), "demo").isEmpty())

        // Out-of-range integer literals and negatives are parse failures (u16 deserialization)
        for (raw in listOf("[65536]", "[-1]", "[1.5]", "[\"1024\"]", "[null]")) {
            parseFails("""{"methods":[0],"custom_loopback_profiles":[{"id":"demo.x.v1","method":0,"host":"127.0.0.1","path":"/cb","ports":$raw,"authorization_origins":["https://auth.example.com"]}]}""")
        }
    }

    @Test
    fun authorizationOriginCountLimits() {
        val fortyEight = originList("a", 48)
        val json48 = """{"methods":[0],"custom_loopback_profiles":[{"id":"demo.big.v1","method":0,"host":"127.0.0.1","path":"/cb","ports":[0],"authorization_origins":${fortyEight.joinToString(",", "[", "]") { "\"$it\"" }}}],"authorization_origins":${fortyEight.joinToString(",", "[", "]") { "\"$it\"" }}}"""
        val parsed48 = parseOk(json48)
        assertEquals(48, parsed48.customLoopbackProfiles[0].authorizationOrigins.size)
        assertEquals(emptyList<String>(), ManagedLoginPolicy.validate(parsed48, "demo"))
        assertEquals(48, ManagedLoginPolicy.origins(parsed48, "demo", 0L).size)

        val fortyNine = originList("a", 49)
        val json49 = """{"methods":[0],"custom_loopback_profiles":[{"id":"demo.big.v1","method":0,"host":"127.0.0.1","path":"/cb","ports":[0],"authorization_origins":${fortyNine.joinToString(",", "[", "]") { "\"$it\"" }}}]}"""
        assertError(
            ManagedLoginPolicy.validate(parseOk(json49), "demo"),
            "自定义本地回调必须声明 1–48 个精确 HTTPS 授权来源",
        )

        assertError(
            ManagedLoginPolicy.validate(decl(customs = listOf(custom(origins = emptyList()))), "demo"),
            "自定义本地回调必须声明 1–48 个精确 HTTPS 授权来源",
        )

        // Duplicate custom origins are counted and tolerated (upstream uses a set for approval, no dup check here)
        val dup = decl(customs = listOf(custom(origins = listOf("https://auth.example.com", "https://auth.example.com"))))
        assertEquals(emptyList<String>(), ManagedLoginPolicy.validate(dup, "demo"))
        assertEquals(listOf("https://auth.example.com"), ManagedLoginPolicy.origins(dup, "demo", 0L))

        // 49 top-level origins trips the declaration guard ("权限声明无效") before anything else
        val top49 = decl(customs = listOf(custom(origins = fortyNine)), origins = fortyNine)
        assertEquals(listOf("托管登录权限声明无效"), ManagedLoginPolicy.validate(top49, "demo"))
    }

    // ------------------------------------------------------------ origin validation

    @Test
    fun publicHttpsOriginAcceptsExactCanonicalPublicOrigins() {
        val accepted = listOf(
            "https://auth.example.com",
            "https://www.trae.cn",
            "https://a.b.example.co.uk",
            "https://oidc.us-east-1.amazonaws.com",
            "https://xn--bcher-kva.example",
            "https://a-b.example.com",
            "https://example.com",
        )
        for (origin in accepted) {
            assertTrue("$origin should be accepted", ManagedLoginPolicy.isValidPublicHttpsOrigin(origin))
        }
    }

    @Test
    fun publicHttpsOriginRejectsNonCanonicalLocalPrivateAndMalformedOrigins() {
        val rejected = listOf(
            // scheme & canonical form
            "http://auth.example.com",
            "HTTPS://auth.example.com",
            "https://Auth.Example.com",
            "https://auth.example.com/",
            "https://auth.example.com:443",
            "https://auth.example.com:443/",
            "https://auth.example.com:8443",
            "https://auth.example.com/callback",
            "https://auth.example.com?x=1",
            "https://auth.example.com#frag",
            "https://user@auth.example.com",
            "https://user:pass@auth.example.com",
            "https://auth.example.com:",
            "https://",
            "auth.example.com",
            "https://auth.example.com ",
            " https://auth.example.com",
            "https://auth..example.com",
            "https://.auth.example.com",
            "https://auth.example.com.",
            "https://-auth.example.com",
            "https://auth-.example.com",
            "https://auth example.com",
            "https://bücher.example",
            // local / non-public names
            "https://localhost",
            "https://app.localhost",
            "https://printer.local",
            "https://service.internal",
            "https://router.home.arpa",
            "https://intranet",
            // IP literals
            "https://127.0.0.1",
            "https://8.8.8.8",
            "https://2130706433",
            "https://127.1",
            "https://[::1]",
            "https://[2001:db8::1]",
        )
        for (origin in rejected) {
            assertFalse("$origin should be rejected", ManagedLoginPolicy.isValidPublicHttpsOrigin(origin))
        }
    }

    @Test
    fun originNormalizationCanonicalizesOnlyHttpsUrls() {
        assertEquals("https://auth.example.com", ManagedLoginPolicy.normalizeHttpsOrigin("https://auth.example.com"))
        assertEquals("https://auth.example.com", ManagedLoginPolicy.normalizeHttpsOrigin("HTTPS://Auth.Example.COM:443/"))
        assertEquals("https://auth.example.com", ManagedLoginPolicy.normalizeHttpsOrigin("https://auth.example.com/some/path?x=1#f"))
        assertEquals("https://localhost", ManagedLoginPolicy.normalizeHttpsOrigin("https://localhost"))
        assertNull(ManagedLoginPolicy.normalizeHttpsOrigin("http://auth.example.com"))
        assertNull(ManagedLoginPolicy.normalizeHttpsOrigin("https://auth.example.com:8443"))
        assertNull(ManagedLoginPolicy.normalizeHttpsOrigin("https://user@auth.example.com"))
        assertNull(ManagedLoginPolicy.normalizeHttpsOrigin("not a url"))

        assertTrue(ManagedLoginPolicy.isExactHttpsOrigin("https://auth.example.com"))
        assertFalse(ManagedLoginPolicy.isExactHttpsOrigin("https://auth.example.com/"))
        assertFalse(ManagedLoginPolicy.isExactHttpsOrigin("https://auth.example.com:443"))
        assertFalse(ManagedLoginPolicy.isExactHttpsOrigin("http://auth.example.com"))
    }

    @Test
    fun numericFinalLabelMustBeAValidIpv4Literal() {
        for (bad in listOf(
            "https://example.123",
            "https://a.0x10",
            "https://example.08",
            "https://a.1.2.3",
            "https://999.1.1.1",
            "https://1.2.3.256",
        )) {
            assertNull("$bad should be rejected by ends_in_a_number", ManagedLoginPolicy.normalizeHttpsOrigin(bad))
            assertFalse(ManagedLoginPolicy.isValidPublicHttpsOrigin(bad))
        }
        for (good in listOf("https://127.0.0.1", "https://1.2.3", "https://0x7f.1", "https://2130706433")) {
            assertNotNull("$good should parse as an IPv4 literal", ManagedLoginPolicy.normalizeHttpsOrigin(good))
        }
    }

    @Test
    fun customOriginMustBePublicHttps() {
        val http = decl(customs = listOf(custom(origins = listOf("http://auth.example.com"))))
        assertError(ManagedLoginPolicy.validate(http, "demo"), "自定义本地回调的授权来源必须是公网精确 HTTPS 来源")
        val localhost = decl(customs = listOf(custom(origins = listOf("https://localhost"))))
        assertError(ManagedLoginPolicy.validate(localhost, "demo"), "自定义本地回调的授权来源必须是公网精确 HTTPS 来源")
        val trailingSlash = decl(customs = listOf(custom(origins = listOf("https://auth.example.com/"))))
        assertError(ManagedLoginPolicy.validate(trailingSlash, "demo"), "自定义本地回调的授权来源必须是公网精确 HTTPS 来源")
        val ip = decl(customs = listOf(custom(origins = listOf("https://127.0.0.1"))))
        assertError(ManagedLoginPolicy.validate(ip, "demo"), "自定义本地回调的授权来源必须是公网精确 HTTPS 来源")
    }

    // ------------------------------------------------------- id / path / param rules

    @Test
    fun customProfileIdRules() {
        assertTrue(ManagedLoginPolicy.isValidCustomProfileId("a"))
        assertTrue(ManagedLoginPolicy.isValidCustomProfileId("0a".let { "a$it" }))
        assertTrue(ManagedLoginPolicy.isValidCustomProfileId("demo.profile_1-test"))
        assertTrue(ManagedLoginPolicy.isValidCustomProfileId("a" + "b".repeat(63))) // 64 chars
        assertFalse(ManagedLoginPolicy.isValidCustomProfileId("a" + "b".repeat(64))) // 65 chars
        val bad = listOf(
            "", "Demo.v1", "1demo", ".demo", "-demo", "_demo", "demo/v1", "demo:v1", "demo v1",
            "demo@v1", "démo.v1", "trae.pkce.v1", "kiro.portal.v1", "kiro.aws.v1", "catpaw.passport.v1",
            "autoclaw-intl.zai.v1", "autoclaw-intl.google.v1",
        )
        for (id in bad) assertFalse("'$id' should be rejected", ManagedLoginPolicy.isValidCustomProfileId(id))
    }

    @Test
    fun customPathRules() {
        val accepted = listOf("/", "/cb", "/authorize", "/a/b-c_d.e~f", "/oauth/callback", "/" + "a".repeat(255))
        for (p in accepted) assertTrue("$p should be accepted", ManagedLoginPolicy.isValidCustomPath(p))
        val rejected = listOf(
            "", "cb", "//", "/a//b", "/.", "/..", "/a/./b", "/a/../b", "/cb/", "/cb?x=1", "/cb#f",
            "/cb%2F..", "/cb x", "/cb\\x", "/café", "/" + "a".repeat(256),
        )
        for (p in rejected) assertFalse("$p should be rejected", ManagedLoginPolicy.isValidCustomPath(p))
    }

    @Test
    fun paramNameRulesAndCrossFieldConstraints() {
        assertTrue(ManagedLoginPolicy.isValidParamName("state"))
        assertTrue(ManagedLoginPolicy.isValidParamName("a_b-c.d"))
        assertTrue(ManagedLoginPolicy.isValidParamName("A1"))
        assertTrue(ManagedLoginPolicy.isValidParamName("a".repeat(64)))
        for (bad in listOf("", "a".repeat(65), "__proto__", "prototype", "constructor", "a b", "a=b", "a/b", "参数", "a&b")) {
            assertFalse("'$bad' should be rejected", ManagedLoginPolicy.isValidParamName(bad))
        }

        // code_param cannot be "error" or collide with state_param when state is required
        assertError(
            ManagedLoginPolicy.validate(decl(customs = listOf(custom(codeParam = "error"))), "demo"),
            "自定义本地回调的 code_param 无效",
        )
        assertError(
            ManagedLoginPolicy.validate(decl(customs = listOf(custom(stateParam = "code"))), "demo"),
            "自定义本地回调的 code_param 与 state_param 不能同名",
        )
        assertError(
            ManagedLoginPolicy.validate(decl(customs = listOf(custom(codeParam = "s", stateParam = "s"))), "demo"),
            "自定义本地回调的 code_param 与 state_param 不能同名",
        )
        assertError(
            ManagedLoginPolicy.validate(decl(customs = listOf(custom(stateParam = "error"))), "demo"),
            "自定义本地回调的 state_param 无效",
        )
        assertError(
            ManagedLoginPolicy.validate(decl(customs = listOf(custom(redirectParam = "s", stateParam = "s"))), "demo"),
            "自定义本地回调的 redirect_param 与 state_param 不能同名",
        )
        assertError(
            ManagedLoginPolicy.validate(decl(customs = listOf(custom(redirectParam = "bad param"))), "demo"),
            "自定义本地回调的 redirect_param 无效",
        )

        // State disabled: defaults do not collide, and redirect_param == "state" is allowed.
        assertTrue(
            ManagedLoginPolicy.validate(
                decl(customs = listOf(custom(requireState = false, codeParam = "ticket", redirectParam = "state"))),
                "demo",
            ).isEmpty(),
        )
        // State enabled: defaults are fine.
        assertTrue(ManagedLoginPolicy.validate(decl(), "demo").isEmpty())
    }

    @Test
    fun hostAndPathConstraints() {
        assertTrue(ManagedLoginPolicy.validate(decl(customs = listOf(custom(host = "localhost"))), "demo").isEmpty())
        assertTrue(ManagedLoginPolicy.validate(decl(customs = listOf(custom(host = "127.0.0.1", path = "/"))), "demo").isEmpty())
        val message = "自定义本地回调仅允许 127.0.0.1 或 localhost 及规范路径"
        for (bad in listOf(
            custom(host = "LOCALHOST"), custom(host = "0.0.0.0"), custom(host = "127.0.0.2"),
            custom(host = "::1"), custom(host = "example.com"), custom(host = "localhost."),
            custom(path = "/cb/../x"), custom(path = "cb"), custom(path = "/cb?x=1"), custom(path = "/cb/"),
        )) {
            assertError(ManagedLoginPolicy.validate(decl(customs = listOf(bad)), "demo"), message)
        }
    }

    @Test
    fun customProfileMustBindToDeclaredMethodAndBeUnique() {
        val badMethod = decl(customs = listOf(custom(method = 1L)), methods = listOf(0L))
        assertError(ManagedLoginPolicy.validate(badMethod, "demo"), "自定义本地回调配置必须绑定已声明的登录方式索引")
        assertNull(ManagedLoginPolicy.profile(badMethod, "demo", 1L, "demo.cb.v1"))
        assertNull(ManagedLoginPolicy.profile(badMethod, "demo", 0L, "demo.cb.v1"))

        val twoMethods = decl(customs = listOf(custom(id = "demo.m0.v1", method = 0L), custom(id = "demo.m1.v1", method = 1L, path = "/cb1")), methods = listOf(0L, 1L))
        assertTrue(ManagedLoginPolicy.validate(twoMethods, "demo").isEmpty())
        assertNotNull(ManagedLoginPolicy.profile(twoMethods, "demo", 0L, "demo.m0.v1"))
        assertNull(ManagedLoginPolicy.profile(twoMethods, "demo", 1L, "demo.m0.v1"))
        assertNotNull(ManagedLoginPolicy.profile(twoMethods, "demo", 1L, "demo.m1.v1"))
        // Undeclared method never resolves
        val methodGap = decl(customs = listOf(custom(method = 2L)), methods = listOf(0L, 2L))
        assertNull(ManagedLoginPolicy.profile(methodGap, "demo", 1L, "demo.cb.v1"))
        // Custom profiles are provider-agnostic (upstream `profile` ignores provider for custom ids).
        assertNotNull(ManagedLoginPolicy.profile(twoMethods, "other", 0L, "demo.m0.v1"))

        // duplicate custom ids
        val dup = decl(customs = listOf(custom(id = "demo.dup.v1"), custom(id = "demo.dup.v1", path = "/cb2")))
        assertError(ManagedLoginPolicy.validate(dup, "demo"), "自定义本地回调配置标识无效或重复")
        // duplicate builtin ids
        val dupBuiltin = decl(customs = emptyList(), loopback = listOf("trae.pkce.v1", "trae.pkce.v1"), origins = listOf("https://www.trae.cn"))
        assertError(ManagedLoginPolicy.validate(dupBuiltin, "trae"), "托管登录回调配置重复")
    }

    // -------------------------------------------------- top-level origins & binding

    @Test
    fun customOriginsBindToTopLevelApprovalList() {
        val a = "https://a.example.com"
        val b = "https://b.example.com"
        val c = "https://c.example.com"

        // Empty top-level: all custom origins are self-approved and usable.
        val emptyTop = decl(customs = listOf(custom(origins = listOf(a, b))))
        assertTrue(ManagedLoginPolicy.validate(emptyTop, "demo").isEmpty())
        assertEquals(listOf(a, b), ManagedLoginPolicy.profile(emptyTop, "demo", 0L, "demo.cb.v1")!!.origins)
        assertEquals(listOf(a, b), ManagedLoginPolicy.origins(emptyTop, "demo", 0L))

        // Non-empty top-level: every top-level origin must be approved by some profile.
        val subsetTop = decl(customs = listOf(custom(origins = listOf(a, b))), origins = listOf(a))
        assertTrue("top-level subset is approved, manifest validates", ManagedLoginPolicy.validate(subsetTop, "demo").isEmpty())
        // ...but the profile itself requires ALL of its origins to be listed at top level.
        assertNull(ManagedLoginPolicy.profile(subsetTop, "demo", 0L, "demo.cb.v1"))
        assertEquals(emptyList<String>(), ManagedLoginPolicy.origins(subsetTop, "demo", 0L))

        val fullTop = decl(customs = listOf(custom(origins = listOf(a, b))), origins = listOf(b, a))
        assertTrue(ManagedLoginPolicy.validate(fullTop, "demo").isEmpty())
        assertEquals(listOf(a, b), ManagedLoginPolicy.profile(fullTop, "demo", 0L, "demo.cb.v1")!!.origins)
        // origins() keeps the profile's declared order, not the top-level order
        assertEquals(listOf(a, b), ManagedLoginPolicy.origins(fullTop, "demo", 0L))

        // Top-level origin that no profile approves is rejected.
        val extraTop = decl(customs = listOf(custom(origins = listOf(a))), origins = listOf(a, c))
        assertError(ManagedLoginPolicy.validate(extraTop, "demo"), "托管授权页必须使用主程序批准的精确 HTTPS 来源")

        // Non-canonical top-level origin is rejected even if it would normalize to an approved one.
        val slashTop = decl(customs = listOf(custom(origins = listOf(a))), origins = listOf("$a/"))
        assertError(ManagedLoginPolicy.validate(slashTop, "demo"), "托管授权页必须使用主程序批准的精确 HTTPS 来源")
        val unparseableTop = decl(customs = listOf(custom(origins = listOf(a))), origins = listOf("not an origin"))
        assertError(ManagedLoginPolicy.validate(unparseableTop, "demo"), "托管授权页来源格式无效")
    }

    @Test
    fun originsDedupeAndOrderAcrossProfiles() {
        val shared = "https://shared.example.com"
        val onlyA = "https://a.example.com"
        val onlyB = "https://b.example.com"
        val declaration = decl(
            customs = listOf(
                custom(id = "demo.first.v1", origins = listOf(shared, onlyA), path = "/first"),
                custom(id = "demo.second.v1", origins = listOf(onlyB, shared), path = "/second"),
            ),
            loopback = listOf("trae.pkce.v1"),
            origins = listOf(shared, onlyA, onlyB, "https://www.trae.cn"),
        )
        assertEquals(
            listOf("https://www.trae.cn", shared, onlyA, onlyB),
            ManagedLoginPolicy.origins(declaration, "trae", 0L),
        )
    }

    // --------------------------------------------------------- manifest capability glue

    @Test
    fun manifestCapabilityPairingRules() {
        val json = obj("""{"methods":[0]}""")
        val noManagedCap = ManagedLoginPolicy.validateManifest(json, "demo", requires = emptyList())
        assertError(noManagedCap.errors, "托管登录必须同时声明能力和受控登录方式")

        val capWithoutDecl = ManagedLoginPolicy.validateManifest(null, "demo", requires = listOf("login.managed.v1"))
        assertError(capWithoutDecl.errors, "托管登录必须同时声明能力和受控登录方式")
        assertNull(capWithoutDecl.declaration)

        // Empty profile lists need no login.loopback.v1
        val ok = ManagedLoginPolicy.validateManifest(
            json, "demo", requires = listOf("login.managed.v1", "login.forms.v1", "state.v1"),
        )
        assertTrue(ok.isValid)
        assertNotNull(ok.declaration)

        val custom = obj("""{"methods":[0],"custom_loopback_profiles":[{"id":"demo.cb.v1","method":0,"host":"127.0.0.1","path":"/cb","ports":[0],"authorization_origins":["https://auth.example.com"]}]}""")
        val noLoopbackCap = ManagedLoginPolicy.validateManifest(custom, "demo", requires = listOf("login.managed.v1"))
        assertError(noLoopbackCap.errors, "托管回调配置缺少 loopback 能力")
        val withCaps = ManagedLoginPolicy.validateManifest(
            custom, "demo",
            requires = listOf("login.managed.v1", "login.forms.v1", "state.v1", "login.loopback.v1"),
        )
        assertTrue(withCaps.isValid)

        val builtinJson = obj("""{"methods":[0],"loopback_profiles":["trae.pkce.v1"],"authorization_origins":["https://www.trae.cn"]}""")
        assertError(
            ManagedLoginPolicy.validateManifest(builtinJson, "trae", requires = listOf("login.managed.v1")).errors,
            "托管回调配置缺少 loopback 能力",
        )
        assertTrue(
            ManagedLoginPolicy.validateManifest(
                builtinJson, "trae",
                requires = listOf("login.managed.v1", "login.forms.v1", "state.v1", "login.loopback.v1"),
            ).isValid,
        )

        // Validation errors from the declaration are surfaced through the manifest path too
        val invalidCustom = obj("""{"methods":[0],"custom_loopback_profiles":[{"id":"trae.pkce.v1","method":0,"host":"127.0.0.1","path":"/cb","ports":[0],"authorization_origins":["https://auth.example.com"]}]}""")
        val invalidResult = ManagedLoginPolicy.validateManifest(
            invalidCustom, "trae",
            requires = listOf("login.managed.v1", "login.forms.v1", "state.v1", "login.loopback.v1"),
        )
        assertError(invalidResult.errors, "自定义本地回调配置标识无效或重复")
    }

    @Test
    fun manifestCapabilityDependenciesAreEnforced() {
        val json = obj("""{"methods":[0]}""")
        val missingForms = ManagedLoginPolicy.validateManifest(
            json, "demo", requires = listOf("login.managed.v1", "state.v1"),
        )
        assertError(missingForms.errors, "Wasm 能力 login.managed.v1 缺少依赖声明")
        val missingState = ManagedLoginPolicy.validateManifest(
            json, "demo", requires = listOf("login.managed.v1", "login.forms.v1"),
        )
        assertError(missingState.errors, "Wasm 能力 login.managed.v1 缺少依赖声明")
        val loopbackWithoutManaged = ManagedLoginPolicy.validateManifest(
            json, "demo", requires = listOf("login.loopback.v1", "login.forms.v1", "state.v1"),
        )
        assertError(loopbackWithoutManaged.errors, "Wasm 能力 login.loopback.v1 缺少依赖声明")
    }

    @Test
    fun parseDefaultsAndOptionalsRoundTrip() {
        val declaration = parseOk(
            """
            {"methods":[0],"custom_loopback_profiles":[{
              "id":"demo.min.v1","method":0,"host":"127.0.0.1","path":"/cb","ports":[0],
              "authorization_origins":["https://auth.example.com"]}]}
            """,
        )
        val profile = declaration.customLoopbackProfiles.single()
        assertEquals(CallbackMethod.GET, profile.callbackMethod)
        assertTrue(profile.requireState)
        assertNull(profile.stateParam)
        assertNull(profile.codeParam)
        assertTrue(profile.redirectInQuery)
        assertNull(profile.redirectParam)
        assertFalse(profile.allowPollCompletion)
        assertEquals(
            GenericCallbackRule(
                callbackMethod = CallbackMethod.GET, requireState = true, stateParam = "state", codeParam = "code",
                redirectInQuery = true, redirectParam = "redirect_uri", allowPollCompletion = false,
            ),
            profile.rule(),
        )

        val full = parseOk(
            """
            {"methods":[0],"loopback_profiles":[],"authorization_origins":[],"custom_loopback_profiles":[{
              "id":"demo.full.v1","method":0,"host":"localhost","path":"/cb","ports":[0,18432],
              "authorization_origins":["https://auth.example.com"],
              "callback_method":"post_form","require_state":true,"state_param":"nonce","code_param":"token",
              "redirect_in_query":true,"redirect_param":"callback","allow_poll_completion":true}]}
            """,
        )
        val p = full.customLoopbackProfiles.single()
        assertEquals("localhost", p.host)
        assertEquals(listOf(0, 18432), p.ports)
        assertEquals(CallbackMethod.POST_FORM, p.callbackMethod)
        assertEquals("nonce", p.stateParam)
        assertEquals("token", p.codeParam)
        assertEquals("callback", p.redirectParam)
        assertTrue(p.allowPollCompletion)
        val rule = p.rule()
        assertEquals(CallbackMethod.POST_FORM, rule.callbackMethod)
        assertEquals("nonce", rule.stateParam)
        assertEquals("token", rule.codeParam)
        assertEquals("callback", rule.redirectParam)
        assertTrue(rule.allowPollCompletion)

        // explicit null optionals behave like absent
        val nulls = parseOk(
            """
            {"methods":[0],"custom_loopback_profiles":[{
              "id":"demo.null.v1","method":0,"host":"127.0.0.1","path":"/cb","ports":[0],
              "authorization_origins":["https://auth.example.com"],
              "state_param":null,"code_param":null,"redirect_param":null}]}
            """,
        )
        assertNull(nulls.customLoopbackProfiles.single().stateParam)
        assertNull(nulls.customLoopbackProfiles.single().codeParam)
        assertNull(nulls.customLoopbackProfiles.single().redirectParam)
    }

    @Test
    fun parseRejectsUnknownFieldsAndWrongTypes() {
        // unknown fields on declaration and custom profile (serde deny_unknown_fields)
        parseFails("""{"methods":[0],"extra":true}""")
        parseFails("""{"methods":[0],"custom_loopback_profiles":[{"id":"demo.x.v1","method":0,"host":"127.0.0.1","path":"/cb","ports":[0],"authorization_origins":["https://a.example.com"],"extra":1}]}""")

        // missing required fields
        parseFails("""{"methods":[0],"custom_loopback_profiles":[{"id":"demo.x.v1","method":0,"host":"127.0.0.1","path":"/cb","ports":[0]}]}""")
        parseFails("""{"custom_loopback_profiles":[]}""")
        parseFails("""{"methods":[0],"custom_loopback_profiles":[{"id":"demo.x.v1","method":0,"host":"127.0.0.1","ports":[0],"authorization_origins":["https://a.example.com"]}]}""")

        // wrong types
        parseFails("""{"methods":"0"}""")
        parseFails("""{"methods":[0.5]}""")
        parseFails("""{"methods":[-1]}""")
        parseFails("""{"methods":[0],"loopback_profiles":"trae.pkce.v1"}""")
        parseFails("""{"methods":[0],"authorization_origins":[1]}""")
        parseFails("""{"methods":[0],"custom_loopback_profiles":{}}""")
        parseFails("""{"methods":[0],"custom_loopback_profiles":["x"]}""")
        parseFails("""{"methods":[0],"custom_loopback_profiles":[{"id":"demo.x.v1","method":true,"host":"127.0.0.1","path":"/cb","ports":[0],"authorization_origins":["https://a.example.com"]}]}""")
        parseFails("""{"methods":[0],"custom_loopback_profiles":[{"id":"demo.x.v1","method":0,"host":"127.0.0.1","path":"/cb","ports":[0],"authorization_origins":["https://a.example.com"],"require_state":"false"}]}""")
        parseFails("""{"methods":[0],"custom_loopback_profiles":[{"id":"demo.x.v1","method":0,"host":"127.0.0.1","path":"/cb","ports":[0],"authorization_origins":["https://a.example.com"],"callback_method":"POST"}]}""")
        parseFails("""{"methods":[0],"custom_loopback_profiles":[{"id":"demo.x.v1","method":0,"host":"127.0.0.1","path":"/cb","ports":[0],"authorization_origins":["https://a.example.com"],"state_param":7}]}""")
        parseFails("""{"methods":[0],"custom_loopback_profiles":[{"id":"demo.x.v1","method":0,"host":7,"path":"/cb","ports":[0],"authorization_origins":["https://a.example.com"]}]}""")

        // programmatic out-of-range values are still rejected by validate
        assertError(
            ManagedLoginPolicy.validate(decl(customs = listOf(custom(method = 1L))), "demo"),
            "自定义本地回调配置必须绑定已声明的登录方式索引",
        )
        assertNull(ManagedLoginPolicy.parseOrNull(obj("""{"methods":"bad"}""")))
        assertNull(ManagedLoginPolicy.parseOrNull(null))
        assertNotNull(ManagedLoginPolicy.parseOrNull(obj("""{"methods":[0]}""")))
    }

    @Test
    fun validateJsonConvenienceReturnsErrorsWithoutCapabilityChecks() {
        val ok = ManagedLoginPolicy.validate(obj("""{"methods":[0]}"""), "demo")
        assertTrue(ok.isValid)
        assertEquals(emptyList<String>(), ok.errors)

        val parsed = ManagedLoginPolicy.validate(obj("""{"methods":[0]}"""), "demo")
        assertEquals(emptyList<String>(), ManagedLoginPolicy.validate(parsed.declaration!!, "demo"))

        val bad = ManagedLoginPolicy.validate(obj("""{"methods":[0],"custom_loopback_profiles":[{"id":"trae.pkce.v1","method":0,"host":"127.0.0.1","path":"/cb","ports":[0],"authorization_origins":["https://auth.example.com"]}]}"""), "trae")
        assertFalse(bad.isValid)
        assertError(bad.errors, "自定义本地回调配置标识无效或重复")
        assertNotNull(bad.declaration) // parsed, but failed validation

        val malformed = ManagedLoginPolicy.validate(obj("""{"methods":"bad"}"""), "demo")
        assertFalse(malformed.isValid)
        assertNull(malformed.declaration)
    }

    @Test
    fun usesLegacyLoopbackProfileReflectsBuiltinIdsOnly() {
        assertTrue(ManagedLoginPolicy.usesLegacyLoopbackProfile(null))
        assertFalse(ManagedLoginPolicy.usesLegacyLoopbackProfile(decl(customs = listOf(custom(id = "trae.pkce.v2")))))
        assertTrue(ManagedLoginPolicy.usesLegacyLoopbackProfile(decl(customs = emptyList(), loopback = listOf("trae.pkce.v1"))))
        assertTrue(ManagedLoginPolicy.usesLegacyLoopbackProfile(decl(customs = emptyList(), loopback = listOf("kiro.aws.v1"))))
        assertFalse(
            ManagedLoginPolicy.usesLegacyLoopbackProfile(
                decl(customs = emptyList(), loopback = listOf("kiro.aws.v1")),
                legacyProfileIds = listOf("trae.pkce.v1"),
            ),
        )
    }
}
