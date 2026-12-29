package dev.agent2api.provider.wasm

import dev.agent2api.provider.wasm.OriginPolicy.AccountOriginScope
import dev.agent2api.provider.wasm.OriginPolicy.OriginCheckResult
import dev.agent2api.provider.wasm.OriginPolicy.OriginEntryResult
import dev.agent2api.provider.wasm.OriginPolicy.OriginIpAddress
import dev.agent2api.provider.wasm.OriginPolicy.OriginMatch
import dev.agent2api.provider.wasm.OriginPolicy.WildcardBaseResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JUnit4 tests for [OriginPolicy], the pure port of upstream
 * `core/plugin_host/wasm/origin_policy.rs` (v3.7.6).
 */
class OriginPolicyTest {
    private fun assertValidEntry(origin: String) {
        val result = OriginPolicy.validateOriginEntry(origin)
        assertTrue("expected valid origin entry: $origin -> $result", result is OriginEntryResult.Valid)
    }

    private fun assertInvalidEntry(origin: String) {
        val result = OriginPolicy.validateOriginEntry(origin)
        assertTrue("expected invalid origin entry: $origin -> $result", result is OriginEntryResult.Invalid)
        assertTrue((result as OriginEntryResult.Invalid).message.isNotEmpty())
        assertEquals(false, result.isValid)
    }

    private fun assertAllowedExact(origins: List<String>, value: String, websocket: Boolean = false) {
        val result = OriginPolicy.checkUrl(origins, value, websocket)
        assertTrue("expected exact allow: $value -> $result", result is OriginCheckResult.Allowed)
        assertEquals(OriginMatch.Exact, (result as OriginCheckResult.Allowed).match)
        assertTrue(result.isAllowed)
    }

    private fun assertAllowedWildcard(origins: List<String>, value: String, websocket: Boolean = false) {
        val result = OriginPolicy.checkUrl(origins, value, websocket)
        assertTrue("expected wildcard allow: $value -> $result", result is OriginCheckResult.Allowed)
        assertEquals(OriginMatch.WildcardSubdomain, (result as OriginCheckResult.Allowed).match)
    }

    private fun assertDenied(
        origins: List<String>,
        value: String,
        websocket: Boolean = false,
        code: String = OriginPolicy.CODE_FORBIDDEN,
    ) {
        val result = OriginPolicy.checkUrl(origins, value, websocket)
        assertTrue("expected denial: $value -> $result", result is OriginCheckResult.Denied)
        val denied = result as OriginCheckResult.Denied
        assertEquals(code, denied.error.code)
        assertNotNull(denied.error.message)
        assertTrue(denied.error.message.isNotEmpty())
        assertFalse(denied.isAllowed)
    }

    private fun ip(text: String): OriginIpAddress =
        OriginPolicy.parseIpAddress(text) ?: throw AssertionError("expected IP literal: $text")

    @Test
    fun validatesExactAndSingleLabelWildcardOrigins() {
        for (valid in listOf(
            "https://gateway.qwenwork.ai",
            "https://*.qwenwork.ai",
            "https://*.qwenwork.cn",
            "https://*.service.example-corp.co.uk",
        )) {
            assertValidEntry(valid)
        }

        // Mirrors the upstream rejection matrix (origin_policy.rs:434-461).
        for (bad in listOf(
            "http://*.qwenwork.ai",
            "https://*.ai",
            "https://*.com.cn",
            "https://*.co.uk",
            "https://*.org.cn",
            "https://*.co.jp",
            "https://*.eu.org",
            "https://*.localhost",
            "https://*.local",
            "https://*.internal",
            "https://*.home.arpa",
            "https://*.github.io",
            "https://*.workers.dev",
            "https://*.pages.dev",
            "https://*.vercel.app",
            "https://*.amazonaws.com",
            "https://*.s3.amazonaws.com",
            "https://*.aliyuncs.com",
            "https://*.myhuaweicloud.com",
            "https://*.qwenwork.ai:8443",
            "https://*.qwenwork.ai/",
            "https://*.qwenwork.ai/v1",
            "https://*.*.qwenwork.ai",
            "https://api*.qwenwork.ai",
            "https://*.127.0.0.1",
            "https://*.QwenWork.ai",
        )) {
            assertInvalidEntry(bad)
        }
    }

    @Test
    fun rejectsNonCanonicalPathsPortsAndNonHttpsExactOrigins() {
        for (bad in listOf(
            "http://gateway.qwenwork.ai",
            "https://gateway.qwenwork.ai/",
            "https://gateway.qwenwork.ai/v1",
            "https://gateway.qwenwork.ai?x=1",
            "https://gateway.qwenwork.ai#frag",
            "https://gateway.qwenwork.ai:443",
            "https://gateway.qwenwork.ai:0443",
            "https://gateway.qwenwork.ai:8443/",
            "https://gateway.qwenwork.ai:8443?x=1",
            "https://gateway.qwenwork.ai:99999",
            "https://gateway.qwenwork.ai:abc",
            "https://Gateway.qwenwork.ai",
            "HTTPS://gateway.qwenwork.ai",
            "https://user@gateway.qwenwork.ai",
            "https://user:pass@gateway.qwenwork.ai",
            "https://134744072",
            "https://0x08080808",
            "https://[2001:4860:4860:0:0:0:0:8888]",
            "https://gateway.qwenwork.ai\\path",
            "not a url",
        )) {
            assertInvalidEntry(bad)
        }
        assertEquals(
            "Wasm network address format is invalid",
            (OriginPolicy.validateOriginEntry("not a url") as OriginEntryResult.Invalid).message,
        )
    }

    @Test
    fun acceptsCanonicalExactOriginsWithPortsAndIpLiterals() {
        for (valid in listOf(
            "https://gateway.qwenwork.ai",
            "https://gateway.qwenwork.ai:8443",
            "https://127.0.0.1",
            "https://8.8.8.8",
            "https://[::1]",
            "https://[2001:4860:4860::8888]",
            "https://[::ffff:808:808]",
            "https://xn--bcher-kva.example",
            "https://a_b.example.com",
        )) {
            assertValidEntry(valid)
        }
    }

    @Test
    fun parseWildcardBaseSeparatesExactInvalidAndWildcardForms() {
        assertTrue(OriginPolicy.parseWildcardBase("https://gateway.qwenwork.ai") is WildcardBaseResult.NotWildcard)
        assertTrue(OriginPolicy.parseWildcardBase("http://*.qwenwork.ai") is WildcardBaseResult.NotWildcard)
        assertTrue(OriginPolicy.parseWildcardBase("https://api*.qwenwork.ai") is WildcardBaseResult.NotWildcard)
        assertTrue(OriginPolicy.parseWildcardBase("HTTPS://*.qwenwork.ai") is WildcardBaseResult.NotWildcard)

        val valid = OriginPolicy.parseWildcardBase("https://*.qwenwork.ai")
        assertEquals("qwenwork.ai", (valid as WildcardBaseResult.Valid).base)
        val nested = OriginPolicy.parseWildcardBase("https://*.service.example-corp.co.uk")
        assertEquals("service.example-corp.co.uk", (nested as WildcardBaseResult.Valid).base)

        for (bad in listOf(
            "https://*.",
            "https://*.ai",
            "https://*.com.cn",
            "https://*.co.uk",
            "https://*.eu.org",
            "https://*.github.io",
            "https://*.amazonaws.com",
            "https://*.s3.amazonaws.com",
            "https://*.qwenwork.ai:8443",
            "https://*.qwenwork.ai/",
            "https://*.*.qwenwork.ai",
            "https://*.127.0.0.1",
            "https://*.QwenWork.ai",
            "https://*.home.arpa",
        )) {
            val result = OriginPolicy.parseWildcardBase(bad)
            assertTrue("expected invalid wildcard: $bad -> $result", result is WildcardBaseResult.Invalid)
            assertTrue((result as WildcardBaseResult.Invalid).message.isNotEmpty())
        }
    }

    @Test
    fun sharedHostingRegionRulesMatchUpstreamLabelDepth() {
        for (bad in listOf(
            "https://*.foo.s3.amazonaws.com",
            "https://*.bucket.s3.amazonaws.com",
            "https://*.oss-cn-hangzhou.aliyuncs.com",
            "https://*.storage.googleapis.com",
            "https://*.blob.core.windows.net",
            "https://*.region.aliyuncs.com",
            "https://*.github.io",
            "https://*.appspot.com",
            "https://*.run.app",
            "https://*.tencentcloudapi.com",
        )) {
            val result = OriginPolicy.parseWildcardBase(bad)
            assertTrue("expected shared-hosting rejection: $bad -> $result", result is WildcardBaseResult.Invalid)
        }

        // Upstream extends the regional-cloud rule only to bases of at most four labels
        // (origin_policy.rs:179-190); pin that exact depth behavior.
        assertTrue(OriginPolicy.parseWildcardBase("https://*.amazonaws.com") is WildcardBaseResult.Invalid)
        assertTrue(OriginPolicy.parseWildcardBase("https://*.s3.amazonaws.com") is WildcardBaseResult.Invalid)
        assertTrue(OriginPolicy.parseWildcardBase("https://*.bucket.s3.amazonaws.com") is WildcardBaseResult.Invalid)
        assertTrue(OriginPolicy.parseWildcardBase("https://*.deep.bucket.s3.amazonaws.com") is WildcardBaseResult.Valid)
    }

    @Test
    fun matchesSingleLabelSubdomainsOnly() {
        val origins = listOf("https://gateway.qwenwork.ai", "https://*.qwenwork.ai")

        assertAllowedExact(origins, "https://gateway.qwenwork.ai/api/desktop-sessions")
        assertAllowedWildcard(origins, "https://api1.qwenwork.ai/v1/chat/completions")
        assertAllowedWildcard(origins, "https://api2-us.qwenwork.ai/v1/messages")
        assertAllowedWildcard(origins, "wss://ws1.qwenwork.ai/stream", websocket = true)

        // Mirrors upstream blocked URL matrix (origin_policy.rs:494-508).
        for (blocked in listOf(
            "https://qwenwork.ai/v1/chat/completions",
            "https://a.b.qwenwork.ai/v1/chat/completions",
            "https://api1.qwenwork.ai:8443/v1/chat/completions",
            "https://evil-qwenwork.ai/v1/chat/completions",
            "https://api1.qwenwork.ai.evil.com/v1/chat/completions",
            "http://api1.qwenwork.ai/v1/chat/completions",
            "https://user:pass@api1.qwenwork.ai/v1/chat/completions",
            "https://api1.qwenwork.ai/v1/chat/completions#frag",
        )) {
            assertDenied(origins, blocked)
        }

        assertTrue(OriginPolicy.matchesSingleLabelSubdomain("api1.qwenwork.ai", "qwenwork.ai"))
        assertTrue(OriginPolicy.matchesSingleLabelSubdomain("api-2.qwenwork.ai", "qwenwork.ai"))
        assertFalse(OriginPolicy.matchesSingleLabelSubdomain("qwenwork.ai", "qwenwork.ai"))
        assertFalse(OriginPolicy.matchesSingleLabelSubdomain("a.b.qwenwork.ai", "qwenwork.ai"))
        assertFalse(OriginPolicy.matchesSingleLabelSubdomain("evil-qwenwork.ai", "qwenwork.ai"))
        assertFalse(OriginPolicy.matchesSingleLabelSubdomain("api1_qwenwork.ai", "qwenwork.ai"))
        assertFalse(OriginPolicy.matchesSingleLabelSubdomain("API1.qwenwork.ai", "qwenwork.ai"))
        assertFalse(OriginPolicy.matchesSingleLabelSubdomain("api1.qwenwork.ai.", "qwenwork.ai"))
    }

    @Test
    fun exactOriginAllowsPathAndQueryButRejectsFragmentAndCredentials() {
        val origins = listOf("https://gateway.qwenwork.ai")

        assertAllowedExact(origins, "https://gateway.qwenwork.ai/api/desktop-sessions?x=1")
        assertAllowedExact(origins, "https://gateway.qwenwork.ai?x=1")
        assertAllowedExact(origins, "https://gateway.qwenwork.ai:443/x")
        assertAllowedExact(origins, "https://@gateway.qwenwork.ai/x")

        assertDenied(origins, "https://gateway.qwenwork.ai#frag")
        assertDenied(origins, "https://gateway.qwenwork.ai#")
        assertDenied(origins, "https://user@gateway.qwenwork.ai/x")
        assertDenied(origins, "https://user:pass@gateway.qwenwork.ai/x")
        assertDenied(origins, "http://gateway.qwenwork.ai/x")
        assertDenied(origins, "https://gateway.qwenwork.ai.evil.com/x")
    }

    @Test
    fun normalizesSchemeAndHostInRequestUrls() {
        val origins = listOf("https://gateway.qwenwork.ai", "https://*.qwenwork.ai")

        assertAllowedExact(origins, "HTTPS://GATEWAY.QWENWORK.AI/api")
        assertAllowedWildcard(origins, "https://API1.QWENWORK.AI/v1")
        assertAllowedExact(origins, "https://gateway.qwenwork.ai\\api")
        assertDenied(origins, "https://api1.qwenwork.ai%2Eevil.com/x")
    }

    @Test
    fun malformedRequestUrlsReturnInternalDenial() {
        val origins = listOf("https://gateway.qwenwork.ai", "https://*.qwenwork.ai")

        for (bad in listOf(
            "",
            "not a url",
            "https://",
            "https://[::1",
            "https://api1.qwenwork.ai:99999/x",
            "https://api1.qwenwork.ai:abc/x",
            "https://api1.qwenwork.ai:1:2/x",
        )) {
            assertDenied(origins, bad, code = OriginPolicy.CODE_INTERNAL)
        }
        val result = OriginPolicy.checkUrl(origins, "not a url", false) as OriginCheckResult.Denied
        assertEquals("Plugin request URL is invalid", result.error.message)
    }

    @Test
    fun nonHttpsSchemesAreForbiddenEvenWhenWellFormed() {
        val origins = listOf("https://gateway.qwenwork.ai")

        for (url in listOf(
            "http://gateway.qwenwork.ai/x",
            "ftp://gateway.qwenwork.ai/x",
            "ws://gateway.qwenwork.ai/x",
            "wss://gateway.qwenwork.ai/x",
            "file:///etc/passwd",
            "data:text/plain,hello",
        )) {
            assertDenied(origins, url)
        }

        // wss is accepted only when the caller explicitly asks for a WebSocket authorization.
        assertAllowedExact(origins, "wss://gateway.qwenwork.ai/x", websocket = true)
    }

    @Test
    fun explicitDefaultPortIsNormalizedBeforeMatching() {
        val origins = listOf(
            "https://gateway.qwenwork.ai",
            "https://*.qwenwork.ai",
            "https://api1.qwenwork.ai:8443",
        )

        assertAllowedExact(origins, "https://gateway.qwenwork.ai:443/x")
        assertAllowedWildcard(origins, "https://api1.qwenwork.ai:443/x")
        assertAllowedWildcard(origins, "https://api1.qwenwork.ai:/x")
        assertAllowedExact(origins, "https://api1.qwenwork.ai:8443/x")
        assertAllowedExact(origins, "https://api1.qwenwork.ai:08443/x")

        assertDenied(origins, "https://api1.qwenwork.ai:8444/x")
        assertDenied(origins, "https://api1.qwenwork.ai:0/x")
        assertDenied(listOf("https://gateway.qwenwork.ai:8443"), "https://gateway.qwenwork.ai/x")
    }

    @Test
    fun websocketUpgradeOnlyForWssOnDefaultOrExactPort() {
        val origins = listOf("https://*.qwenwork.ai", "https://gateway.qwenwork.ai:8443")

        assertAllowedWildcard(origins, "wss://ws1.qwenwork.ai/stream", websocket = true)
        assertAllowedWildcard(origins, "wss://ws1.qwenwork.ai:443/stream", websocket = true)
        assertAllowedExact(origins, "wss://gateway.qwenwork.ai:8443/stream", websocket = true)

        assertDenied(origins, "wss://ws1.qwenwork.ai/stream")
        assertDenied(origins, "wss://gateway.qwenwork.ai:8443/stream", websocket = false)
        assertDenied(origins, "ws://ws1.qwenwork.ai/stream", websocket = true)
        assertDenied(origins, "wss://ws1.qwenwork.ai:8443/stream", websocket = true)
    }

    @Test
    fun publicOriginFilterAcceptsPublicHttpsAndControlledWildcards() {
        for (good in listOf(
            "https://gateway.qwenwork.ai",
            "https://*.qwenwork.ai",
            "https://gateway.qwenwork.ai:8443",
            "https://8.8.8.8",
            "https://[2001:4860:4860::8888]",
            "https://[::ffff:808:808]",
            "https://example.test",
            "https://xn--bcher-kva.example",
        )) {
            assertTrue("expected public origin: $good", OriginPolicy.isValidPublicOriginEntry(good))
        }
    }

    @Test
    fun publicOriginFilterRejectsLocalInternalPrivateAndReservedTargets() {
        for (bad in listOf(
            "https://localhost",
            "https://api.localhost",
            "https://api.local",
            "https://api.internal",
            "https://api.lan",
            "https://api.home.arpa",
            "https://127.0.0.1",
            "https://10.0.0.1",
            "https://172.16.0.1",
            "https://172.31.255.255",
            "https://192.168.1.1",
            "https://169.254.1.1",
            "https://100.64.0.1",
            "https://100.127.255.255",
            "https://192.0.0.1",
            "https://192.0.2.1",
            "https://198.51.100.1",
            "https://203.0.113.1",
            "https://192.88.99.1",
            "https://0.0.0.0",
            "https://224.0.0.1",
            "https://255.255.255.255",
            "https://198.18.0.1",
            "https://198.19.255.255",
            "https://[::1]",
            "https://[::]",
            "https://[::ffff:7f00:1]",
            "https://[::ffff:c612:101]",
            "https://[fe80::1]",
            "https://[fc00::1]",
            "https://[fd00::1]",
            "https://[2001:db8::1]",
            "https://[2002::1]",
            "https://[3ffe::1]",
        )) {
            assertFalse("expected non-public origin: $bad", OriginPolicy.isValidPublicOriginEntry(bad))
        }
    }

    @Test
    fun publicOriginFilterRejectsInvalidAndSharedWildcardEntries() {
        for (bad in listOf(
            "http://gateway.qwenwork.ai",
            "https://gateway.qwenwork.ai/",
            "https://gateway.qwenwork.ai/v1",
            "https://gateway.qwenwork.ai?x=1",
            "https://gateway.qwenwork.ai#x",
            "https://user@gateway.qwenwork.ai",
            "https://gateway.qwenwork.ai:443",
            "https://*.github.io",
            "https://*.amazonaws.com",
            "https://*.com.cn",
            "https://*.localhost",
            "https://134744072",
            "not a url",
        )) {
            assertFalse("expected rejected public origin: $bad", OriginPolicy.isValidPublicOriginEntry(bad))
        }
    }

    @Test
    fun fakeIpRangeMatchesOnly198_18And198_19PlusMappedV4() {
        assertTrue(OriginPolicy.isFakeIp(ip("198.18.0.0")))
        assertTrue(OriginPolicy.isFakeIp(ip("198.18.255.255")))
        assertTrue(OriginPolicy.isFakeIp(ip("198.19.0.0")))
        assertTrue(OriginPolicy.isFakeIp(ip("198.19.255.255")))
        assertTrue(OriginPolicy.isFakeIp(ip("::ffff:198.18.1.1")))
        assertFalse(OriginPolicy.isFakeIp(ip("198.17.255.255")))
        assertFalse(OriginPolicy.isFakeIp(ip("198.20.0.0")))
        assertFalse(OriginPolicy.isFakeIp(ip("::ffff:8.8.8.8")))
        // FakeIP is not a forbidden direct address; the caller checks it separately.
        assertFalse(OriginPolicy.isForbiddenDirectIp(ip("198.18.0.1")))
        assertFalse(OriginPolicy.isForbiddenDirectIp(ip("198.19.255.254")))
    }

    @Test
    fun forbiddenDirectIpCoversIpv4LocalPrivateLinkLocalCGNatAndDocumentationRanges() {
        for (bad in listOf(
            "0.0.0.0",
            "0.1.2.3",
            "10.0.0.1",
            "10.255.255.255",
            "100.64.0.1",
            "100.127.255.255",
            "127.0.0.1",
            "127.255.255.255",
            "169.254.0.1",
            "169.254.255.255",
            "172.16.0.1",
            "172.31.255.255",
            "192.0.0.1",
            "192.0.2.255",
            "192.88.99.1",
            "192.168.0.1",
            "192.168.255.255",
            "198.51.100.1",
            "203.0.113.1",
            "224.0.0.1",
            "239.255.255.255",
            "240.0.0.1",
            "255.255.255.255",
        )) {
            assertTrue("expected forbidden direct IPv4: $bad", OriginPolicy.isForbiddenDirectIp(ip(bad)))
        }
        for (good in listOf(
            "1.1.1.1",
            "8.8.8.8",
            "9.9.9.9",
            "100.63.255.255",
            "100.128.0.1",
            "169.253.255.255",
            "169.255.0.1",
            "172.15.255.255",
            "172.32.0.1",
            "192.0.1.1",
            "192.167.255.255",
            "198.51.99.255",
            "198.18.0.1",
            "198.19.255.254",
            "203.0.114.1",
            "223.255.255.255",
        )) {
            assertFalse("expected public direct IPv4: $good", OriginPolicy.isForbiddenDirectIp(ip(good)))
        }
    }

    @Test
    fun forbiddenDirectIpCoversIpv6SpecialRangesAndMappedIpv4() {
        for (bad in listOf(
            "::",
            "::1",
            "::ffff:10.0.0.1",
            "::ffff:127.0.0.1",
            "64:ff9b::1",
            "100::1",
            "2001::1",
            "2001:db8::1",
            "2001:db8:1::1",
            "2002::1",
            "3ffe::1",
            "3fff::1",
            "3fff:0fff::1",
            "fc00::1",
            "fd12:3456::1",
            "fe80::1",
            "ff02::1",
        )) {
            assertTrue("expected forbidden direct IPv6: $bad", OriginPolicy.isForbiddenDirectIp(ip(bad)))
        }
        for (good in listOf(
            "2001:200::1",
            "2001:4860:4860::8888",
            "2400::1",
            "2606:4700:4700::1111",
            "3fff:1000::1",
            "::ffff:8.8.8.8",
            "::ffff:1.1.1.1",
        )) {
            assertFalse("expected public direct IPv6: $good", OriginPolicy.isForbiddenDirectIp(ip(good)))
        }
    }

    @Test
    fun ipParserAcceptsStrictRustIpLiteralFormsOnly() {
        assertEquals(OriginIpAddress.V4(127, 0, 0, 1), OriginPolicy.parseIpAddress("127.0.0.1"))
        assertEquals(OriginIpAddress.V4(255, 255, 255, 255), OriginPolicy.parseIpAddress("255.255.255.255"))
        assertEquals(OriginIpAddress.V6(listOf(0, 0, 0, 0, 0, 0, 0, 0)), OriginPolicy.parseIpAddress("::"))
        assertEquals(OriginIpAddress.V6(listOf(0, 0, 0, 0, 0, 0, 0, 1)), OriginPolicy.parseIpAddress("::1"))
        assertEquals(
            OriginIpAddress.V6(listOf(0x2001, 0x0db8, 0, 0, 0, 0, 0, 1)),
            OriginPolicy.parseIpAddress("2001:0db8::1"),
        )
        assertEquals(
            OriginIpAddress.V6(listOf(0, 0, 0, 0, 0, 0xffff, 0x7f00, 0x0001)),
            OriginPolicy.parseIpAddress("::ffff:127.0.0.1"),
        )
        assertEquals(
            OriginIpAddress.V6(listOf(0x2001, 0x0db8, 0, 0, 1, 0, 0, 1)),
            OriginPolicy.parseIpAddress("2001:db8:0:0:1:0:0:1"),
        )

        for (bad in listOf(
            "",
            "127.1",
            "127.0.0",
            "1.2.3.4.5",
            "01.2.3.4",
            "256.0.0.1",
            "1.2.3.-1",
            ":::",
            "1::2::3",
            "2001:db8::1::2",
            "12345::",
            "gggg::1",
            "fe80::1%eth0",
            "1:2:3:4:5:6:7",
            "1:2:3:4:5:6:7:8:9",
            "::ffff:1.2.3",
            ":1:2:3:4:5:6:7",
            "1:2:3:4:5:6:7:",
        )) {
            assertNull("expected invalid IP literal: $bad", OriginPolicy.parseIpAddress(bad))
        }
    }

    @Test
    fun accountOriginScopeOverlapCoversExactAndWildcardIntersections() {
        val bare = "officeace.cn-southwest-2.huaweicloud-agentarts.com"
        val scope = AccountOriginScope(".$bare")

        assertTrue(OriginPolicy.overlapsAccountOrigin("https://api.$bare", scope))
        assertTrue(OriginPolicy.overlapsAccountOrigin("https://a.b.$bare:8443", scope))
        assertFalse(OriginPolicy.overlapsAccountOrigin("https://$bare", scope))
        assertFalse(OriginPolicy.overlapsAccountOrigin("https://api.example.com", scope))

        assertTrue(OriginPolicy.overlapsAccountOrigin("https://*.$bare", scope))
        // Wildcard base is an ancestor of the delegated suffix.
        assertTrue(
            OriginPolicy.overlapsAccountOrigin(
                "https://*.$bare",
                AccountOriginScope(".api.$bare"),
            ),
        )
        // Wildcard base is a descendant of the delegated suffix.
        assertTrue(OriginPolicy.overlapsAccountOrigin("https://*.api.$bare", scope))
        assertFalse(OriginPolicy.overlapsAccountOrigin("https://*.qwenwork.ai", scope))
        assertFalse(OriginPolicy.overlapsAccountOrigin("https://*.github.io", AccountOriginScope(".github.io")))
        assertFalse(OriginPolicy.overlapsAccountOrigin("not a url", scope))
    }

    @Test
    fun manifestOriginLimitIs32ByDefaultAnd42ForKiro() {
        val defaultList = (0 until 32).map { "https://h$it.example.com" }
        assertTrue(OriginPolicy.validateManifestOrigins(defaultList, "qwenwork") is OriginEntryResult.Valid)

        val tooMany = OriginPolicy.validateManifestOrigins(
            (0 until 33).map { "https://h$it.example.com" },
            "qwenwork",
        )
        assertTrue(tooMany is OriginEntryResult.Invalid)
        assertEquals(
            "Wasm network origin declaration count exceeds the limit",
            (tooMany as OriginEntryResult.Invalid).message,
        )

        // The count check runs before per-entry validation, as in manifest.rs:276-278.
        val junk = OriginPolicy.validateManifestOrigins(List(33) { "not an origin" }, "qwenwork")
        assertEquals(
            "Wasm network origin declaration count exceeds the limit",
            (junk as OriginEntryResult.Invalid).message,
        )

        val kiroList = (0 until 42).map { "https://h$it.example.com" }
        assertTrue(OriginPolicy.validateManifestOrigins(kiroList, "kiro") is OriginEntryResult.Valid)
        assertTrue(
            OriginPolicy.validateManifestOrigins(kiroList + "https://extra.example.com", "kiro") is
                OriginEntryResult.Invalid,
        )
        assertTrue(
            OriginPolicy.validateManifestOrigins(kiroList + "https://extra.example.com", "kiro-intl") is
                OriginEntryResult.Invalid,
        )

        assertEquals(32, OriginPolicy.DEFAULT_MAX_ORIGINS)
        assertEquals(34, OriginPolicy.AWS_OIDC_ORIGIN_COUNT)
        assertEquals(42, OriginPolicy.KIRO_MAX_ORIGINS)
        assertEquals(32, OriginPolicy.maxOriginsFor("qwenwork"))
        assertEquals(42, OriginPolicy.maxOriginsFor("kiro"))
    }

    @Test
    fun manifestOriginsPropagateEntryViolationsAndRejectAccountOverlap() {
        assertTrue(
            OriginPolicy.validateManifestOrigins(
                listOf("https://gateway.qwenwork.ai", "https://*.qwenwork.ai"),
                "qwenwork",
            ) is OriginEntryResult.Valid,
        )

        val expectedEntryMessage =
            (OriginPolicy.validateOriginEntry("https://*.github.io") as OriginEntryResult.Invalid).message
        val badEntry = OriginPolicy.validateManifestOrigins(
            listOf("https://gateway.qwenwork.ai", "https://*.github.io"),
            "qwenwork",
        )
        assertEquals(expectedEntryMessage, (badEntry as OriginEntryResult.Invalid).message)

        val scope = AccountOriginScope(".example.com")
        val overlap = OriginPolicy.validateManifestOrigins(
            listOf("https://gateway.qwenwork.ai", "https://api.example.com"),
            "qwenwork",
            scope,
        )
        assertTrue(overlap is OriginEntryResult.Invalid)
        assertTrue((overlap as OriginEntryResult.Invalid).message.contains("Account delegated domain"))

        val overlapWildcard = OriginPolicy.validateManifestOrigins(
            listOf("https://*.sub.example.com"),
            "qwenwork",
            scope,
        )
        assertTrue(overlapWildcard is OriginEntryResult.Invalid)
        assertTrue((overlapWildcard as OriginEntryResult.Invalid).message.contains("Account delegated domain"))

        // Per-entry format validation runs before the account-origin overlap check.
        val ordering = OriginPolicy.validateManifestOrigins(
            listOf("https://api.example.com/"),
            "qwenwork",
            scope,
        )
        assertEquals(
            (OriginPolicy.validateOriginEntry("https://api.example.com/") as OriginEntryResult.Invalid).message,
            (ordering as OriginEntryResult.Invalid).message,
        )
    }

    @Test
    fun manifestOriginIntersectionKeepsOnlyCoveredTargets() {
        val manifest = listOf("https://chat.deepseek.com", "https://*.example.com")

        assertTrue(OriginPolicy.manifestCoversOrigin(manifest, "https://chat.deepseek.com"))
        assertTrue(OriginPolicy.manifestCoversOrigin(manifest, "https://api.example.com"))
        assertFalse(OriginPolicy.manifestCoversOrigin(manifest, "https://example.com"))
        assertFalse(OriginPolicy.manifestCoversOrigin(manifest, "https://a.b.example.com"))
        assertFalse(OriginPolicy.manifestCoversOrigin(manifest, "https://api.example.com:8443"))
        assertFalse(OriginPolicy.manifestCoversOrigin(manifest, "https://chat.deepseek.com.evil.com"))
        assertFalse(OriginPolicy.manifestCoversOrigin(manifest, "http://chat.deepseek.com"))

        val requested = listOf(
            "https://chat.deepseek.com",
            "https://api.example.com",
            "https://evil.test",
            "https://a.b.example.com",
            "https://chat.deepseek.com",
        )
        assertEquals(
            listOf("https://chat.deepseek.com", "https://api.example.com", "https://chat.deepseek.com"),
            OriginPolicy.intersectManifestOrigins(manifest, requested),
        )
    }
}