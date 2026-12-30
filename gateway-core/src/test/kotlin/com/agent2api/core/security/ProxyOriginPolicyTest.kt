package com.agent2api.core.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ProxyOriginPolicy 的独立 JUnit 4 单测（无 Android / 无 Gradle）。
 *
 * 前四个「与上游同名」的测试逐条覆盖 v3.7.7
 * `desktop-tauri/src-tauri/server/src/server/trusted_proxies.rs:530-620` 与
 * `api/tool_runtime.rs:431-474` 的断言；其余为移植引入的边界与安全回归。
 */
class ProxyOriginPolicyTest {

    private fun popHeaders(vararg entries: Pair<String, String>): ProxyOriginHeaders =
        ProxyOriginHeaders.of(*entries)

    private fun popTrusted(raw: String): ProxyOriginTrustedProxies =
        ProxyOriginTrustedProxies.parse(raw).trusted

    private fun popPeer(text: String): ProxyOriginAddress =
        ProxyOriginPolicy.parseAddress(text)!!

    @Test
    fun `normalize_ip_folds_ipv4_mapped_addresses`() {
        val v4 = popPeer("192.168.1.10")
        assertEquals(v4, ProxyOriginPolicy.normalize(popPeer("::ffff:192.168.1.10")))
        assertEquals(v4, ProxyOriginPolicy.normalize(popPeer("::ffff:c0a8:010a")))
        assertEquals(v4, ProxyOriginPolicy.normalize(v4))
        assertEquals(popPeer("2001:db8::1"), ProxyOriginPolicy.normalize(popPeer("2001:db8::1")))
        assertEquals(popPeer("::1"), ProxyOriginPolicy.normalize(popPeer("::1")))
        assertNull(ProxyOriginPolicy.parseAddress("not-an-ip"))
    }

    @Test
    fun `trusted_proxies_parse_reports_invalid_entries`() {
        val (trusted, invalid) = ProxyOriginTrustedProxies.parse(
            "127.0.0.1, ::1, 192.168.1.99/24, 2001:db8::/32, " +
                "bad-cidr, 10.0.0.1/33, ::1/129, 10.0.0.1/+8",
        )
        assertEquals(4, trusted.size)
        assertEquals(4, trusted.cidrs.size)
        assertEquals(
            listOf("bad-cidr", "10.0.0.1/33", "::1/129", "10.0.0.1/+8"),
            invalid,
        )
    }

    @Test
    fun `trusted_proxy_wildcards_cover_both_families`() {
        val trusted = popTrusted("0.0.0.0/0, ::/0")
        assertEquals(2, trusted.size)
        assertTrue(trusted.contains(popPeer("192.168.1.1")))
        assertTrue(trusted.contains(popPeer("10.0.0.1")))
        assertTrue(trusted.contains(popPeer("::1")))
        assertTrue(trusted.contains(popPeer("2001:db8::1")))
        assertTrue(trusted.contains(popPeer("::ffff:192.168.1.77")))
        assertNull(ProxyOriginPolicy.parseAddress("10.0.0.256"))
    }

    @Test
    fun `trusted_proxies_empty_never_trusts`() {
        val empty = ProxyOriginTrustedProxies.EMPTY
        assertTrue(empty.isEmpty)
        assertEquals(0, empty.size)
        assertFalse(empty.contains(popPeer("127.0.0.1")))
        assertFalse(ProxyOriginPolicy.isTrustedPeer(popPeer("127.0.0.1"), empty))
        assertFalse(ProxyOriginPolicy.isTrustedPeer(popPeer("::1"), empty))

        val parsed = popTrusted("   ,;  \t\n ")
        assertTrue(parsed.isEmpty)
    }

    @Test
    fun `trusted_proxies_parse_splits_on_commas_semicolons_and_whitespace`() {
        val (trusted, invalid) = ProxyOriginTrustedProxies.parse(
            " 10.0.0.1 ; 10.0.0.2\t10.0.0.3,,\n 10.0.0.4  bogus  ",
        )
        assertEquals(4, trusted.size)
        assertEquals(listOf("bogus"), invalid)
        assertTrue(trusted.contains(popPeer("10.0.0.1")))
        assertTrue(trusted.contains(popPeer("10.0.0.2")))
        assertTrue(trusted.contains(popPeer("10.0.0.3")))
        assertTrue(trusted.contains(popPeer("10.0.0.4")))
        assertFalse(trusted.contains(popPeer("10.0.0.5")))
    }

    @Test
    fun `trusted_cidrs_match_only_their_own_address_family`() {
        val trusted = popTrusted("10.0.0.0/8, 2001:db8::/32")
        assertTrue(trusted.contains(popPeer("10.1.2.3")))
        assertTrue(trusted.contains(popPeer("::ffff:10.1.2.3")))
        assertFalse(trusted.contains(popPeer("11.0.0.1")))
        assertTrue(trusted.contains(popPeer("2001:db8:abcd::1")))
        assertFalse(trusted.contains(popPeer("2001:db9::1")))
        assertFalse(trusted.contains(popPeer("::1")))

        val onlyV4 = popTrusted("10.0.0.0/8")
        assertFalse(onlyV4.contains(popPeer("::a00:1")))
        assertFalse(onlyV4.contains(popPeer("::1")))

        val onlyV6 = popTrusted("::ffff:10.0.0.0/104")
        assertTrue(onlyV6.contains(popPeer("10.1.2.3")))
        assertFalse(onlyV6.contains(popPeer("11.0.0.1")))
        assertTrue(onlyV6.contains(popPeer("::ffff:10.9.9.9")))

        val boundary = popTrusted("192.168.1.99/24")
        assertTrue(boundary.contains(popPeer("192.168.1.0")))
        assertTrue(boundary.contains(popPeer("192.168.1.255")))
        assertFalse(boundary.contains(popPeer("192.168.2.1")))
    }

    @Test
    fun `mapped_ipv6_trusted_peer_and_cidr_prefix_fold_to_ipv4`() {
        val trusted = popTrusted("127.0.0.1/32")
        assertTrue(ProxyOriginPolicy.isTrustedPeer(popPeer("::ffff:127.0.0.1"), trusted))
        assertEquals(1, trusted.cidrs.size)
        val cidr = trusted.cidrs.single()
        assertTrue(cidr is ProxyOriginCidr.V4)
        assertEquals(0x7F000001L, (cidr as ProxyOriginCidr.V4).network)
        assertEquals(0xFFFFFFFFL, cidr.mask)

        val mappedNetwork = popTrusted("::ffff:192.168.1.0/120")
        assertTrue(mappedNetwork.contains(popPeer("192.168.1.200")))
        assertFalse(mappedNetwork.contains(popPeer("192.168.2.1")))

        val wideMapped = popTrusted("::ffff:0.0.0.0/96")
        assertTrue(wideMapped.contains(popPeer("203.0.113.7")))

        // 前缀 < 96 的 mapped CIDR 保持 IPv6 语义，不折叠。
        val v6 = popTrusted("::ffff:0:0/80")
        assertEquals(1, v6.size)
        assertTrue(v6.cidrs.single() is ProxyOriginCidr.V6)
    }

    @Test
    fun `cidr_prefix_validation_rejects_overflow`() {
        val (trusted, invalid) = ProxyOriginTrustedProxies.parse(
            "10.0.0.0/33, ::/129, 10.0.0.0/32, ::/128, 10.0.0.0/255, 10.0.0.0/256, 10.0.0.0/-1, 10.0.0.0/",
        )
        assertEquals(2, trusted.size)
        assertEquals(
            listOf(
                "10.0.0.0/33", "::/129", "10.0.0.0/255", "10.0.0.0/256",
                "10.0.0.0/-1", "10.0.0.0/",
            ),
            invalid,
        )
        assertTrue(trusted.contains(popPeer("10.0.0.0")))
        assertFalse(trusted.contains(popPeer("10.0.0.1")))
        assertTrue(trusted.contains(popPeer("::")))
        assertFalse(trusted.contains(popPeer("::1")))
    }

    @Test
    fun `headers_view_is_case_insensitive_and_returns_first_value`() {
        val headers = ProxyOriginHeaders.of(
            "Host" to "api.example.com",
            "X-Forwarded-Proto" to "https",
            "X-Forwarded-Proto" to "http",
            "X-Forwarded-Host" to "a.example.com",
            "X-Forwarded-Host" to "b.example.com",
        )
        assertFalse(headers.isEmpty)
        assertEquals("api.example.com", headers.firstValue("host"))
        assertEquals("api.example.com", headers.firstValue("HOST"))
        assertEquals("https", headers.firstValue("x-forwarded-proto"))
        assertEquals(listOf("https", "http"), headers.allValues("X-FORWARDED-PROTO"))
        assertEquals(listOf("a.example.com", "b.example.com"), headers.allValues("x-forwarded-host"))
        assertNull(headers.firstValue("missing"))

        assertTrue(ProxyOriginHeaders.EMPTY.isEmpty)
        assertEquals("", ProxyOriginHeaders.of("x-empty" to "").firstValue("X-Empty"))
    }

    @Test
    fun `address_parsing_is_strict_and_formats_canonically`() {
        assertEquals("192.168.1.10", popPeer("192.168.1.10").toString())
        assertEquals("0.0.0.0", popPeer("0.0.0.0").toString())
        assertEquals("255.255.255.255", popPeer("255.255.255.255").toString())
        assertNull(ProxyOriginPolicy.parseAddress("192.168.01.10"))
        assertNull(ProxyOriginPolicy.parseAddress("256.1.1.1"))
        assertNull(ProxyOriginPolicy.parseAddress("1.2.3"))
        assertNull(ProxyOriginPolicy.parseAddress("1.2.3.4.5"))
        assertNull(ProxyOriginPolicy.parseAddress(""))
        assertNull(ProxyOriginPolicy.parseAddress(" 192.168.1.10"))

        assertNull(ProxyOriginPolicy.parseAddress("fe80::1%eth0"))
        assertNull(ProxyOriginPolicy.parseAddress("2001:db8::1/64"))
        assertNull(ProxyOriginPolicy.parseAddress("1::2::3"))
        assertNull(ProxyOriginPolicy.parseAddress("1:2:3:4:5:6:7"))
        assertNull(ProxyOriginPolicy.parseAddress("1:2:3:4:5:6:7:8:9"))
        assertNull(ProxyOriginPolicy.parseAddress("12345::1"))
        assertNull(ProxyOriginPolicy.parseAddress(":::"))
        assertEquals("2001:db8::1", popPeer("2001:0DB8:0000:0000:0000:0000:0000:0001").toString())
        assertEquals("::", popPeer("::").toString())
        assertEquals("::1", popPeer("0:0:0:0:0:0:0:1").toString())
        assertEquals("2001:db8::", popPeer("2001:db8::").toString())
        assertEquals("2001:db8::1", popPeer("2001:db8::1").toString())

        assertNull(ProxyOriginPolicy.parseAddress("::ffff:999.1.1.1"))
        assertEquals(popPeer("192.0.2.1"), ProxyOriginPolicy.normalize(popPeer("::ffff:192.0.2.1")))
    }

    @Test
    fun `resolve_request_scheme_respects_native_tls_and_trusted_proxies`() {
        val trusted = popTrusted("127.0.0.1/32, 10.0.0.0/8")
        val spoofed = popHeaders("x-forwarded-proto" to "https")

        // 未配置可信代理：任何转发头都不采信，包括来自回环地址的请求。
        assertEquals(
            "http",
            ProxyOriginPolicy.resolveRequestScheme(
                popPeer("127.0.0.1"), spoofed, false, ProxyOriginTrustedProxies.EMPTY,
            ),
        )
        assertFalse(ProxyOriginPolicy.isTrustedPeer(popPeer("127.0.0.1"), ProxyOriginTrustedProxies.EMPTY))

        // 原生 TLS 标记优先于一切请求头（无 peer、不可信 peer、甚至 xfp=http 时仍是 https）。
        assertEquals(
            "https",
            ProxyOriginPolicy.resolveRequestScheme(
                null, spoofed, true, ProxyOriginTrustedProxies.EMPTY,
            ),
        )
        assertEquals(
            "https",
            ProxyOriginPolicy.resolveRequestScheme(
                popPeer("203.0.113.9"),
                popHeaders("x-forwarded-proto" to "http"),
                true,
                trusted,
            ),
        )
        assertEquals(
            "https",
            ProxyOriginPolicy.resolveRequestScheme(
                popPeer("127.0.0.1"),
                popHeaders("x-forwarded-proto" to "http"),
                true,
                trusted,
            ),
        )

        // 可信反代：只有首段（忽略大小写 / 首尾空白）等于 https 才升级。
        assertEquals(
            "https",
            ProxyOriginPolicy.resolveRequestScheme(popPeer("127.0.0.1"), spoofed, false, trusted),
        )
        assertEquals(
            "https",
            ProxyOriginPolicy.resolveRequestScheme(
                popPeer("10.1.2.3"),
                popHeaders("x-forwarded-proto" to " HTTPS, http"),
                false,
                trusted,
            ),
        )
        assertEquals(
            "http",
            ProxyOriginPolicy.resolveRequestScheme(
                popPeer("127.0.0.1"),
                popHeaders("x-forwarded-proto" to "http, https"),
                false,
                trusted,
            ),
        )

        // is_trusted_peer 预览：未配置时全 false；配置后按 CIDR 匹配。
        assertFalse(ProxyOriginPolicy.isTrustedPeer(popPeer("203.0.113.9"), trusted))
        assertTrue(ProxyOriginPolicy.isTrustedPeer(popPeer("127.0.0.1"), trusted))
        assertTrue(ProxyOriginPolicy.isTrustedPeer(popPeer("10.9.8.7"), trusted))
        assertTrue(ProxyOriginPolicy.isTrustedPeer(popPeer("::ffff:10.9.8.7"), trusted))

        // 不可信 peer / 无 peer：即使配置了可信代理也忽略 xfp。
        assertEquals(
            "http",
            ProxyOriginPolicy.resolveRequestScheme(
                popPeer("203.0.113.9"), spoofed, false, trusted,
            ),
        )
        assertEquals(
            "http",
            ProxyOriginPolicy.resolveRequestScheme(null, spoofed, false, trusted),
        )

        // 非 https 首段一律回落 http。
        val nonHttpsTokens = listOf("h2", "", "   ", "https://", "wss", "httpsx", "xhttps", "on")
        for (token in nonHttpsTokens) {
            assertEquals(
                "token=$token",
                "http",
                ProxyOriginPolicy.resolveRequestScheme(
                    popPeer("127.0.0.1"),
                    popHeaders("x-forwarded-proto" to token),
                    false,
                    trusted,
                ),
            )
        }
    }

    @Test
    fun `scheme_uses_first_forwarded_proto_segment_and_first_header_line`() {
        val trusted = popTrusted("127.0.0.1/32")
        val peer = popPeer("127.0.0.1")
        val twoHeaderLines = ProxyOriginHeaders.of(
            "x-forwarded-proto" to "http",
            "x-forwarded-proto" to "https",
        )
        assertEquals(
            "http",
            ProxyOriginPolicy.resolveRequestScheme(peer, twoHeaderLines, false, trusted),
        )
        assertEquals(
            "http",
            ProxyOriginPolicy.resolveRequestScheme(
                peer, popHeaders("x-forwarded-proto" to "http, https"), false, trusted,
            ),
        )
        assertEquals(
            "https",
            ProxyOriginPolicy.resolveRequestScheme(
                peer, popHeaders("x-forwarded-proto" to "https, http"), false, trusted,
            ),
        )
    }

    @Test
    fun `resolve_request_host_guards_forwarded_host_and_preserves_host`() {
        val trusted = popTrusted("127.0.0.1/32")
        val headers = popHeaders(
            "host" to "internal.local:3065",
            "x-forwarded-host" to "panel.example.com:8443, proxy.local",
        )

        assertEquals(
            "panel.example.com:8443",
            ProxyOriginPolicy.resolveRequestHost(popPeer("127.0.0.1"), headers, 3065, true, trusted),
        )
        assertEquals(
            "internal.local:3065",
            ProxyOriginPolicy.resolveRequestHost(popPeer("127.0.0.1"), headers, 3065, false, trusted),
        )
        assertEquals(
            "internal.local:3065",
            ProxyOriginPolicy.resolveRequestHost(popPeer("198.51.100.5"), headers, 3065, true, trusted),
        )
        assertEquals(
            "internal.local:3065",
            ProxyOriginPolicy.resolveRequestHost(null, headers, 3065, true, trusted),
        )
        assertEquals(
            "internal.local:3065",
            ProxyOriginPolicy.resolveRequestHost(popPeer("127.0.0.1"), headers, 3065, true, ProxyOriginTrustedProxies.EMPTY),
        )

        // 非法 X-Forwarded-Host 整体忽略，回落到 Host，而不是拼出畸形 origin。
        val badHosts = listOf("evil.com/path", "user@evil.com", "evil.com bad", "evil.com\r\nX-Injected: 1")
        for ((index, bad) in badHosts.withIndex()) {
            val badHeaders = popHeaders("host" to "safe.local:8080", "x-forwarded-host" to bad)
            assertEquals(
                "case=$index",
                "safe.local:8080",
                ProxyOriginPolicy.resolveRequestHost(popPeer("127.0.0.1"), badHeaders, 4099, true, trusted),
            )
        }

        // 直连 / 透传 Host：原样保留（trim 后）包括端口与 IPv6 字面量，不注入网关端口。
        assertEquals(
            "gateway.local:3065",
            ProxyOriginPolicy.resolveRequestHost(
                null, popHeaders("host" to "  gateway.local:3065  "), 4099, true, ProxyOriginTrustedProxies.EMPTY,
            ),
        )
        assertEquals(
            "gateway.local:3065",
            ProxyOriginPolicy.resolveRequestHost(
                null, popHeaders("host" to "gateway.local:3065"), 4099, true, ProxyOriginTrustedProxies.EMPTY,
            ),
        )
        assertEquals(
            "192.168.1.10:3065",
            ProxyOriginPolicy.resolveRequestHost(
                null, popHeaders("host" to "192.168.1.10:3065"), 3065, true, ProxyOriginTrustedProxies.EMPTY,
            ),
        )
        assertEquals(
            "[::1]:3065",
            ProxyOriginPolicy.resolveRequestHost(
                null, popHeaders("host" to "[::1]:3065"), 3065, true, ProxyOriginTrustedProxies.EMPTY,
            ),
        )
        assertEquals(
            "api.example.com",
            ProxyOriginPolicy.resolveRequestHost(
                null, popHeaders("host" to "api.example.com"), 3065, true, ProxyOriginTrustedProxies.EMPTY,
            ),
        )

        // Host 缺失 / 全空白：回落到 127.0.0.1:{fallbackPort}。
        assertEquals(
            "127.0.0.1:4099",
            ProxyOriginPolicy.resolveRequestHost(popPeer("127.0.0.1"), ProxyOriginHeaders.EMPTY, 4099, true, trusted),
        )
        assertEquals(
            "127.0.0.1:4099",
            ProxyOriginPolicy.resolveRequestHost(null, popHeaders("host" to "   "), 4099, true, trusted),
        )
        assertEquals(
            "127.0.0.1:4099",
            ProxyOriginPolicy.resolveRequestHost(null, popHeaders("host" to ""), 4099, true, trusted),
        )

        // 合法 forwarded host 原样透传大小写 / 端口（与上游 return forwarded.to_string() 一致）。
        assertEquals(
            "Panel.Example.COM:8443",
            ProxyOriginPolicy.resolveRequestHost(
                popPeer("127.0.0.1"),
                popHeaders("host" to "internal.local", "x-forwarded-host" to "  Panel.Example.COM:8443  "),
                3065,
                true,
                trusted,
            ),
        )
    }

    @Test
    fun `host_rejects_malformed_forwarded_host_candidates`() {
        val trusted = popTrusted("127.0.0.1/32")
        val badCandidates = listOf(
            "evil.com:99999", "evil.com:", "evil.com:abc", "evil.com:80:90",
            "[::1", "[::1]x", "[not-v6]:80", "::1",
            "evil.com?x=1", "evil.com#frag", "http://evil.com",
            "evil.com\tbad", "evil.com\\bad", "evil.com%2f", "evil.com|bad", "",
        )
        for ((index, bad) in badCandidates.withIndex()) {
            val headers = popHeaders("host" to "safe.local:8080", "x-forwarded-host" to bad)
            assertEquals(
                "case=$index",
                "safe.local:8080",
                ProxyOriginPolicy.resolveRequestHost(popPeer("127.0.0.1"), headers, 3065, true, trusted),
            )
            assertFalse("case=$index", ProxyOriginPolicy.isValidForwardedHost(bad))
        }
    }

    @Test
    fun `host_uses_first_header_line_and_comma_segment`() {
        val trusted = popTrusted("127.0.0.1/32")
        val peer = popPeer("127.0.0.1")

        val twoHeaderLines = ProxyOriginHeaders.of(
            "host" to "internal.local:3065",
            "x-forwarded-host" to "first.example.com",
            "x-forwarded-host" to "second.example.com",
        )
        assertEquals(
            "first.example.com",
            ProxyOriginPolicy.resolveRequestHost(peer, twoHeaderLines, 3065, true, trusted),
        )

        val validThenBad = popHeaders(
            "host" to "internal.local:3065",
            "x-forwarded-host" to "panel.example.com:8443, bad host",
        )
        assertEquals(
            "panel.example.com:8443",
            ProxyOriginPolicy.resolveRequestHost(peer, validThenBad, 3065, true, trusted),
        )

        val badThenValid = popHeaders(
            "host" to "internal.local:3065",
            "x-forwarded-host" to "bad host, panel.example.com",
        )
        assertEquals(
            "internal.local:3065",
            ProxyOriginPolicy.resolveRequestHost(peer, badThenValid, 3065, true, trusted),
        )

        val padded = popHeaders(
            "host" to "internal.local:3065",
            "x-forwarded-host" to "  first.example.com  , second.example.com",
        )
        assertEquals(
            "first.example.com",
            ProxyOriginPolicy.resolveRequestHost(peer, padded, 3065, true, trusted),
        )
    }

    @Test
    fun `forwarded_host_validation_accepts_hosts_ports_and_bracketed_ipv6`() {
        val valid = listOf(
            "panel.example.com",
            "panel.example.com:8443",
            "Panel.Example.COM",
            "192.168.1.10:3065",
            "localhost",
            "[::1]",
            "[::1]:8443",
            "[2001:db8::1]",
            "panel.example.com:0",
        )
        for (host in valid) assertTrue("host=$host", ProxyOriginPolicy.isValidForwardedHost(host))

        val invalid = listOf(
            "", " ", "evil.com/path", "user@evil.com", "evil.com bad",
            "evil.com\r\nX-Injected: 1", "[::1", "[::1]:99999", "[::1]:",
            "panel.example.com:", "panel.example.com:65536", "a:b:c",
        )
        for ((index, host) in invalid.withIndex()) {
            assertFalse("case=$index", ProxyOriginPolicy.isValidForwardedHost(host))
        }
    }

    @Test
    fun `fallback_port_must_fit_u16`() {
        val trusted = popTrusted("127.0.0.1/32")
        assertEquals(
            "127.0.0.1:65535",
            ProxyOriginPolicy.resolveRequestHost(null, ProxyOriginHeaders.EMPTY, 65535, true, trusted),
        )
        assertEquals(
            "127.0.0.1:0",
            ProxyOriginPolicy.resolveRequestHost(null, ProxyOriginHeaders.EMPTY, 0, true, trusted),
        )
        assertThrows(IllegalArgumentException::class.java) {
            ProxyOriginPolicy.resolveRequestHost(null, ProxyOriginHeaders.EMPTY, 65536, true, trusted)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ProxyOriginPolicy.resolveRequestHost(null, ProxyOriginHeaders.EMPTY, -1, true, trusted)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ProxyOriginPolicy.baseUrl(null, ProxyOriginHeaders.EMPTY, false, 65536, trusted)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ProxyOriginPolicy.inferRequestOrigin(null, ProxyOriginHeaders.EMPTY, false, -1, trusted)
        }
    }

    @Test
    fun `base_url_preserves_reverse_proxy_host_without_injecting_gateway_port`() {
        val trusted = popTrusted("127.0.0.1/32")
        val peer = popPeer("127.0.0.1")

        assertEquals(
            "https://api.example.com",
            ProxyOriginPolicy.baseUrl(
                peer, popHeaders("host" to "api.example.com", "x-forwarded-proto" to "https"), false, 3065, trusted,
            ),
        )
        assertEquals(
            "https://api.example.com",
            ProxyOriginPolicy.baseUrl(
                peer, popHeaders("host" to "api.example.com", "x-forwarded-proto" to "HTTPS, http"), false, 3065, trusted,
            ),
        )
        assertEquals(
            "https://api.example.com:8443",
            ProxyOriginPolicy.baseUrl(
                peer, popHeaders("host" to "api.example.com:8443", "x-forwarded-proto" to "https"), false, 3065, trusted,
            ),
        )
        assertEquals(
            "http://api.example.com:8443",
            ProxyOriginPolicy.baseUrl(
                popPeer("203.0.113.5"),
                popHeaders("host" to "api.example.com:8443", "x-forwarded-proto" to "https"),
                false,
                3065,
                trusted,
            ),
        )
        assertEquals(
            "https://api.example.com:8443",
            ProxyOriginPolicy.baseUrl(
                peer, popHeaders("host" to "api.example.com:8443", "x-forwarded-proto" to "http"), true, 3065, trusted,
            ),
        )
    }

    @Test
    fun `base_url_preserves_direct_host_and_falls_back_when_missing`() {
        val untrusted = ProxyOriginTrustedProxies.EMPTY

        assertEquals(
            "http://192.168.1.10:3065",
            ProxyOriginPolicy.baseUrl(
                null, popHeaders("host" to "192.168.1.10:3065"), false, 3065, untrusted,
            ),
        )
        assertEquals(
            "http://[::1]:3065",
            ProxyOriginPolicy.baseUrl(
                null, popHeaders("host" to "[::1]:3065"), false, 3065, untrusted,
            ),
        )
        assertEquals(
            "http://127.0.0.1:3065",
            ProxyOriginPolicy.baseUrl(null, ProxyOriginHeaders.EMPTY, false, 3065, untrusted),
        )
        assertEquals(
            "http://127.0.0.1:3065",
            ProxyOriginPolicy.baseUrl(
                null, popHeaders("host" to "   "), false, 3065, untrusted,
            ),
        )
        assertEquals(
            "http://127.0.0.1:4099",
            ProxyOriginPolicy.baseUrl(null, ProxyOriginHeaders.EMPTY, false, 4099, untrusted),
        )
        assertEquals(
            "https://127.0.0.1:3065",
            ProxyOriginPolicy.baseUrl(null, ProxyOriginHeaders.EMPTY, true, 3065, untrusted),
        )
    }

    @Test
    fun `base_url_ignores_forwarded_host_even_from_trusted_peer`() {
        val trusted = popTrusted("127.0.0.1/32")
        val headers = popHeaders(
            "host" to "internal.local:3065",
            "x-forwarded-proto" to "https",
            "x-forwarded-host" to "panel.example.com:8443",
        )
        assertEquals(
            "https://internal.local:3065",
            ProxyOriginPolicy.baseUrl(popPeer("127.0.0.1"), headers, false, 3065, trusted),
        )
        assertEquals(
            "https://internal.local:3065",
            ProxyOriginPolicy.baseUrl(popPeer("127.0.0.1"), headers, true, 3065, trusted),
        )
    }

    @Test
    fun `validate_explicit_origin_normalizes_valid_origins`() {
        val cases = listOf(
            "https://panel.example.com" to "https://panel.example.com",
            " https://panel.example.com/ " to "https://panel.example.com",
            "HTTPS://Panel.Example.COM:443" to "https://panel.example.com",
            "HTTP://PANEL.EXAMPLE.COM" to "http://panel.example.com",
            "http://panel.example.com:80" to "http://panel.example.com",
            "http://panel.example.com:8080" to "http://panel.example.com:8080",
            "https://panel.example.com:0443" to "https://panel.example.com",
            "http://192.168.1.10:3065" to "http://192.168.1.10:3065",
            "https://[2001:0DB8::1]:8443" to "https://[2001:db8::1]:8443",
            "https://[::1]/" to "https://[::1]",
            "https://panel.example.com:443/" to "https://panel.example.com",
        )
        for ((input, expected) in cases) {
            assertEquals("input=$input", expected, ProxyOriginPolicy.validateExplicitOrigin(input))
        }
    }

    @Test
    fun `validate_explicit_origin_rejects_unsafe_values`() {
        val invalid = listOf(
            "", "   ", "javascript:alert(1)", "ftp://example.com", "//example.com",
            "example.com", "http:/example.com", "https://", "https:///path",
            "https://example.com/path", "https://example.com?x=1", "https://example.com#frag",
            "https://user:pass@example.com", "https://user@example.com",
            "https://example.com bad", "https://exa\nmple.com",
            "https://example.com\r\nX-Injected: y", "https://example.com//",
            "https://example.com:99999", "https://example.com:abc",
            "https://exa%6dple.com", "https://例子.测试", "https://[::1",
            "https://[]", "https://example.com\u0000",
        )
        for ((index, input) in invalid.withIndex()) {
            assertNull("case=$index", ProxyOriginPolicy.validateExplicitOrigin(input))
        }
    }

    @Test
    fun `infer_request_origin_prefers_valid_explicit_origin`() {
        val trusted = popTrusted("127.0.0.1/32")
        val headers = popHeaders(
            "host" to "internal.local:3065",
            "x-forwarded-proto" to "https",
            "x-forwarded-host" to "panel.example.com:8443",
        )
        assertEquals(
            "https://public.example.com:9443",
            ProxyOriginPolicy.inferRequestOrigin(
                popPeer("127.0.0.1"), headers, false, 3065, trusted,
                " https://Public.Example.com:9443/ ",
            ),
        )
        assertEquals(
            "http://public.example.com",
            ProxyOriginPolicy.inferRequestOrigin(
                popPeer("127.0.0.1"), headers, false, 3065, trusted, "http://public.example.com:80",
            ),
        )
        // 显式 origin 不受 peer / 可信代理 / 请求头影响。
        assertEquals(
            "https://public.example.com",
            ProxyOriginPolicy.inferRequestOrigin(
                null, ProxyOriginHeaders.EMPTY, false, 3065, ProxyOriginTrustedProxies.EMPTY,
                "https://public.example.com",
            ),
        )
    }

    @Test
    fun `infer_request_origin_falls_back_to_forwarded_origin`() {
        val trusted = popTrusted("127.0.0.1/32")
        val headers = popHeaders(
            "host" to "internal.local:3065",
            "x-forwarded-proto" to "https",
            "x-forwarded-host" to "panel.example.com:8443",
        )
        val peer = popPeer("127.0.0.1")

        assertEquals(
            "https://panel.example.com:8443",
            ProxyOriginPolicy.inferRequestOrigin(peer, headers, false, 3065, trusted),
        )
        // 非法显式 origin 视为未提供，回落到可信反代推导。
        assertEquals(
            "https://panel.example.com:8443",
            ProxyOriginPolicy.inferRequestOrigin(peer, headers, false, 3065, trusted, "javascript:alert(1)"),
        )
        assertEquals(
            "https://panel.example.com:8443",
            ProxyOriginPolicy.inferRequestOrigin(
                peer, headers, false, 3065, trusted, "https://evil.example.com/path",
            ),
        )
        // 原生 TLS 优先、xff 缺失也能升级 https。
        assertEquals(
            "https://internal.local:3065",
            ProxyOriginPolicy.inferRequestOrigin(
                peer, popHeaders("host" to "internal.local:3065"), true, 3065, trusted,
            ),
        )
    }

    @Test
    fun `infer_request_origin_ignores_forwarded_host_without_trust`() {
        val trusted = popTrusted("127.0.0.1/32")
        val headers = popHeaders(
            "host" to "internal.local:3065",
            "x-forwarded-proto" to "https",
            "x-forwarded-host" to "panel.example.com:8443",
        )
        assertEquals(
            "http://internal.local:3065",
            ProxyOriginPolicy.inferRequestOrigin(popPeer("203.0.113.5"), headers, false, 3065, trusted),
        )
        assertEquals(
            "http://internal.local:3065",
            ProxyOriginPolicy.inferRequestOrigin(null, headers, false, 3065, trusted),
        )
        assertEquals(
            "http://internal.local:3065",
            ProxyOriginPolicy.inferRequestOrigin(
                popPeer("127.0.0.1"), headers, false, 3065, ProxyOriginTrustedProxies.EMPTY,
            ),
        )
        assertEquals(
            "https://internal.local:3065",
            ProxyOriginPolicy.inferRequestOrigin(popPeer("203.0.113.5"), headers, true, 3065, trusted),
        )
        assertEquals(
            "http://127.0.0.1:3065",
            ProxyOriginPolicy.inferRequestOrigin(
                popPeer("127.0.0.1"), ProxyOriginHeaders.EMPTY, false, 3065, trusted,
            ),
        )
    }

    @Test
    fun `assemble_origin_handles_scheme_host_port_combinations`() {
        val cases = listOf(
            Triple("http", "panel.example.com", null) to "http://panel.example.com",
            Triple("https", "panel.example.com", 443) to "https://panel.example.com",
            Triple("http", "panel.example.com", 80) to "http://panel.example.com",
            Triple("HTTPS", "Panel.Example.COM", 8443) to "https://panel.example.com:8443",
            Triple("http", "[::1]", 3065) to "http://[::1]:3065",
            Triple("https", "[2001:0DB8::1]", 443) to "https://[2001:db8::1]",
            Triple("http", "192.168.1.10", 3065) to "http://192.168.1.10:3065",
            Triple("http", "panel.example.com", 0) to "http://panel.example.com:0",
            Triple("https", "[::1]", 80) to "https://[::1]:80",
        )
        for ((parts, expected) in cases) {
            val (scheme, host, port) = parts
            assertEquals(
                "$scheme|$host|$port",
                expected,
                ProxyOriginPolicy.assembleOrigin(scheme, host, port),
            )
        }
    }

    @Test
    fun `assemble_origin_rejects_invalid_parts`() {
        val invalid = listOf(
            Triple("ftp", "example.com", null),
            Triple("", "example.com", null),
            Triple("https ", "example.com", null),
            Triple("http", "", null),
            Triple("http", "exa mple.com", null),
            Triple("http", "user@example.com", null),
            Triple("http", "example.com/path", null),
            Triple("http", "::1", null),
            Triple("http", "[::1", null),
            Triple("http", "[::1]x", null),
            Triple("http", "[not-v6]", null),
            Triple("http", "example.com:80", null),
            Triple("http", "example.com", -1),
            Triple("http", "example.com", 65536),
        )
        for ((index, parts) in invalid.withIndex()) {
            val (scheme, host, port) = parts
            assertNull(
                "case=$index $scheme|$host|$port",
                ProxyOriginPolicy.assembleOrigin(scheme, host, port),
            )
        }
    }
}