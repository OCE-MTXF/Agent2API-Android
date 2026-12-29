package dev.agent2api.provider.wasm

/**
 * Pure port of upstream `server/core/plugin_host/wasm/origin_policy.rs` (Agent2API v3.7.6).
 *
 * Models the HTTPS origin allow-list used to gate WASM plugin network access:
 *  - canonical exact origins (`https://host[:port]`);
 *  - controlled single-label wildcard origins (`https://` + `*.<registrable-domain>`) on default port 443 only;
 *  - wildcard-base rejection for reserved/internal, public-suffix, and shared-hosting/cloud domains;
 *  - request URL origin matching (`check_url`), including the `wss` -> `https` WebSocket authorization path;
 *  - account-origin overlap detection and manifest origin-list validation/intersection;
 *  - pure IP classification used by the direct-egress DNS path.
 *
 * This file is intentionally standalone and deterministic: no DNS, sockets, process, or Android
 * APIs are used. IDNA/punycode generation and the async DNS resolver of `resolve_direct_wildcard`
 * are not ported (see `reports/6095-origin-policy.md` for upstream line references).
 */
object OriginPolicy {
    /** Upstream `manifest.rs:276`: most providers may declare at most 32 origins. */
    const val DEFAULT_MAX_ORIGINS: Int = 32

    /** Length of upstream `aws_oidc::ORIGINS`, used by the `kiro` origin limit. */
    const val AWS_OIDC_ORIGIN_COUNT: Int = 34

    /** Upstream `manifest.rs:276`: `kiro` may declare `aws_oidc::ORIGINS.len() + 8` origins. */
    const val KIRO_MAX_ORIGINS: Int = AWS_OIDC_ORIGIN_COUNT + 8

    /** Upstream `origin_policy.rs:139` (`base.len() > 251`). */
    const val MAX_WILDCARD_BASE_LENGTH: Int = 251

    /** Upstream `origin_policy.rs:125` (`valid_dns_label`, `label.len() <= 63`). */
    const val MAX_DNS_LABEL_LENGTH: Int = 63

    /** Upstream `origin_policy.rs:413` (runtime resolver cap; retained for the future resolver). */
    const val MAX_DIRECT_RESOLVED_ADDRESSES: Int = 64

    /** Upstream `proto::WireError::INTERNAL`. */
    const val CODE_INTERNAL: String = "internal"

    /** Upstream `proto::WireError::with_code(..., "forbidden")`. */
    const val CODE_FORBIDDEN: String = "forbidden"

    private const val WILDCARD_PREFIX: String = "https://*."

    // ASCII English renderings of the upstream user-facing Chinese messages. Branches, ordering,
    // and WireError codes match origin_policy.rs / manifest.rs; see the report for the exact mapping.
    private const val MSG_INVALID_URL: String = "Plugin request URL is invalid"
    private const val MSG_NOT_AUTHORIZED: String = "Plugin request URL is not authorized by the network allow-list"
    private const val MSG_WILDCARD_SHAPE: String =
        "Invalid Wasm single-label subdomain permission: only https://*.<registrable-domain> is allowed"
    private const val MSG_WILDCARD_DOMAIN: String =
        "Wasm single-label subdomain permission must target a valid registrable domain; ports, paths, and multiple wildcards are not allowed"
    private const val MSG_WILDCARD_TLD: String =
        "Wasm single-label subdomain permission has an invalid top-level domain"
    private const val MSG_WILDCARD_RESERVED: String =
        "Wasm single-label subdomain permission may not target local, internal, or reserved domains"
    private const val MSG_WILDCARD_PUBLIC_SUFFIX: String =
        "Wasm single-label subdomain permission may not use an overly broad public suffix"
    private const val MSG_WILDCARD_SHARED_HOSTING: String =
        "Wasm single-label subdomain permission may not cover shared multi-tenant hosting or cloud service domains"
    private const val MSG_WILDCARD_FORMAT: String =
        "Wasm network permission only supports exact HTTPS origins or controlled single-label subdomain wildcards (https://*.<domain>)"
    private const val MSG_ORIGIN_FORMAT: String = "Wasm network address format is invalid"
    private const val MSG_ORIGIN_REQUIRED: String =
        "Wasm network permission must be an explicit HTTPS origin (or controlled single-label subdomain https://*.<domain>); paths and broad wildcards are not allowed"
    private const val MSG_TOO_MANY_ORIGINS: String = "Wasm network origin declaration count exceeds the limit"
    private const val MSG_ACCOUNT_OVERLAP: String =
        "Account delegated domain cannot also be declared as a static network origin; use the controlled account-origin entry point instead"

    private const val PORT_DEFAULT: Int = -1
    private const val PORT_INVALID: Int = -2

    private val RESERVED_TLDS: Set<String> = setOf(
        "local", "localhost", "internal", "invalid", "test", "example", "onion",
        "corp", "lan", "arpa", "localdomain", "home",
    )

    private val COMMON_PUBLIC_SECOND_LEVELS: Set<String> = setOf(
        "ac", "ad", "biz", "co", "com", "ed", "edu", "firm", "gen", "go", "gob", "gouv", "gov", "gr", "id",
        "ind", "info", "lg", "mil", "mod", "ne", "net", "nhs", "nic", "nom", "or", "org", "police", "priv",
        "pro", "sch", "web",
    )

    private val EXTRA_PUBLIC_SUFFIXES: Set<String> = setOf(
        "eu.org", "uk.com", "us.com", "de.com", "cn.com", "jpn.com", "gb.com", "br.com", "ru.com", "sa.com",
        "za.com", "qc.com", "no.com", "se.com", "hu.com", "uy.com", "ar.com", "kr.com",
    )

    private val SHARED_HOSTING_SUFFIXES: Set<String> = setOf(
        "github.io", "githubusercontent.com", "gitlab.io", "bitbucket.io", "workers.dev", "pages.dev", "r2.dev",
        "trycloudflare.com", "vercel.app", "netlify.app", "herokuapp.com", "onrender.com", "fly.dev",
        "railway.app", "deno.dev", "zeabur.app", "koyeb.app", "hf.space", "huggingface.co", "glitch.me",
        "repl.co", "pythonanywhere.com", "surge.sh", "appspot.com", "web.app", "firebaseapp.com",
        "googleapis.com", "run.app", "cloudfunctions.net", "amazonaws.com", "cloudfront.net",
        "azurewebsites.net", "azureedge.net", "windows.net", "cloudapp.net", "aliyuncs.com",
        "myhuaweicloud.com", "huaweicloud-agentarts.com", "myqcloud.com", "tencentcloudapi.com", "ngrok.io",
        "ngrok-free.app", "localtunnel.me", "nip.io", "sslip.io", "xip.io", "b-cdn.net", "fastly.net",
        "akamaized.net", "edgekey.net", "cloudflare.net",
    )

    /** Upstream `origin_policy.rs:179-186`: regional/service subdomains of these providers are shared too. */
    private val REGION_SHARED_HOSTING_SUFFIXES: Set<String> = setOf(
        "amazonaws.com", "googleapis.com", "windows.net", "aliyuncs.com", "myhuaweicloud.com", "myqcloud.com",
    )

    /** Upstream `OriginMatch` (`origin_policy.rs:117-121`). */
    enum class OriginMatch { Exact, WildcardSubdomain }

    /** Result of upstream `parse_wildcard_base` (`origin_policy.rs:134-170`). */
    sealed class WildcardBaseResult {
        /** Entry is not in the `https://` + `*.` wildcard namespace at all. */
        object NotWildcard : WildcardBaseResult()

        /** Entry is a valid controlled wildcard; [base] is the normalized registrable base. */
        data class Valid(val base: String) : WildcardBaseResult()

        /** Entry starts with the `https://` + `*.` wildcard prefix but is rejected; [message] explains why. */
        data class Invalid(val message: String) : WildcardBaseResult()
    }

    /** Result of upstream `validate_origin_entry` / manifest origin validation (`Result<(), String>`). */
    sealed class OriginEntryResult {
        object Valid : OriginEntryResult()
        data class Invalid(val message: String) : OriginEntryResult()

        val isValid: Boolean get() = this is Valid
    }

    /** Result of upstream `check_url` (`Result<OriginMatch, proto::WireError>`). */
    sealed class OriginCheckResult {
        data class Allowed(val match: OriginMatch) : OriginCheckResult()
        data class Denied(val error: WireError) : OriginCheckResult()

        val isAllowed: Boolean get() = this is Allowed
    }

    /**
     * Host-suffix subset of upstream `account_origin::Declaration` needed for overlap checks.
     *
     * [hostSuffix] must come from a validated declaration: it starts with `.` and is a normalized
     * lower-case suffix (upstream `account_origin.rs:57-88`). Grant storage, digests, routes,
     * secret fields, and the request-time source binding stay outside this pure origin slice.
     */
    data class AccountOriginScope(val hostSuffix: String) {
        /** Upstream `account_origin::Declaration::contains_host` (`account_origin.rs:86-88`). */
        fun containsHost(host: String): Boolean =
            host.endsWith(hostSuffix) && host.length > hostSuffix.length
    }

    /** Pure equivalent of `std::net::IpAddr` literals produced by Rust's strict literal parsers. */
    sealed class OriginIpAddress {
        data class V4(val a: Int, val b: Int, val c: Int, val d: Int) : OriginIpAddress()

        /** [segments] always has eight network-order 16-bit groups when produced by [parseIpAddress]. */
        data class V6(val segments: List<Int>) : OriginIpAddress() {
            /** Equivalent of `Ipv6Addr::to_ipv4_mapped` (IPv4-mapped `::ffff:a.b.c.d` only). */
            fun toIpv4Mapped(): V4? {
                if (segments.size != 8) return null
                if (segments[0] != 0 || segments[1] != 0 || segments[2] != 0 || segments[3] != 0 ||
                    segments[4] != 0 || segments[5] != 0xffff
                ) {
                    return null
                }
                val hi = segments[6]
                val lo = segments[7]
                return V4((hi ushr 8) and 0xff, hi and 0xff, (lo ushr 8) and 0xff, lo and 0xff)
            }
        }
    }

    /**
     * Parses a normalized wildcard declaration, mirroring upstream `parse_wildcard_base`.
     *
     * Only entries with the `https://` + `*.<base>` prefix (case-sensitive) enter the wildcard namespace. The base must
     * be lower-case ASCII DNS labels with at least two labels, a lowercase alpha TLD of at least two
     * characters, not a reserved/internal suffix, not a broad public suffix, and not a shared
     * hosting/cloud suffix (including regional subdomains of six cloud providers up to four labels).
     */
    fun parseWildcardBase(entry: String): WildcardBaseResult {
        if (!entry.startsWith(WILDCARD_PREFIX)) return WildcardBaseResult.NotWildcard
        val base = entry.substring(WILDCARD_PREFIX.length)
        if (base.isEmpty() ||
            utf8Length(base) > MAX_WILDCARD_BASE_LENGTH ||
            base.startsWith('.') ||
            base.endsWith('.') ||
            base.contains('*') ||
            parseIpAddress(base) != null
        ) {
            return WildcardBaseResult.Invalid(MSG_WILDCARD_SHAPE)
        }
        val labels = base.split('.')
        if (labels.size < 2 || labels.any { !validDnsLabel(it) }) {
            return WildcardBaseResult.Invalid(MSG_WILDCARD_DOMAIN)
        }
        val tld = labels[labels.size - 1]
        if (tld.length < 2 || !tld.all { it in 'a'..'z' }) {
            return WildcardBaseResult.Invalid(MSG_WILDCARD_TLD)
        }
        if (tld in RESERVED_TLDS || base.endsWith(".home.arpa")) {
            return WildcardBaseResult.Invalid(MSG_WILDCARD_RESERVED)
        }
        if (labels.size == 2) {
            val second = labels[0]
            if ((tld.length == 2 && second in COMMON_PUBLIC_SECOND_LEVELS) || base in EXTRA_PUBLIC_SUFFIXES) {
                return WildcardBaseResult.Invalid(MSG_WILDCARD_PUBLIC_SUFFIX)
            }
        }
        if (isSharedHostingBase(base, labels)) {
            return WildcardBaseResult.Invalid(MSG_WILDCARD_SHARED_HOSTING)
        }
        return WildcardBaseResult.Valid(base)
    }

    /**
     * Validates one `wasm.json` `origins` entry, mirroring upstream `validate_origin_entry`.
     *
     * Exact entries must be canonical HTTPS origins: lower-case scheme/host, no userinfo, query,
     * fragment, or path, and the serialized origin must equal the input byte-for-byte (so a trailing
     * `/`, an explicit default `:443`, uppercase host, or non-canonical numeric IP are rejected).
     * Non-default explicit ports are allowed.
     */
    fun validateOriginEntry(origin: String): OriginEntryResult {
        when (val wildcard = parseWildcardBase(origin)) {
            is WildcardBaseResult.Valid -> return OriginEntryResult.Valid
            is WildcardBaseResult.Invalid -> return OriginEntryResult.Invalid(wildcard.message)
            WildcardBaseResult.NotWildcard -> Unit
        }
        if (origin.contains('*')) return OriginEntryResult.Invalid(MSG_WILDCARD_FORMAT)
        val parsed = parseUrl(origin) ?: return OriginEntryResult.Invalid(MSG_ORIGIN_FORMAT)
        if (!parsed.special ||
            parsed.scheme != "https" ||
            parsed.host.isEmpty() ||
            parsed.credentials ||
            parsed.fragment ||
            parsed.origin != origin
        ) {
            return OriginEntryResult.Invalid(MSG_ORIGIN_REQUIRED)
        }
        return OriginEntryResult.Valid
    }

    /**
     * Mirrors upstream `is_valid_public_origin_entry` (`origin_policy.rs:220-249`), used by the
     * third-party catalog normalizer: a valid controlled wildcard, or a valid exact origin whose
     * host is not local/internal and whose IP literal is neither a forbidden direct address nor a
     * TUN FakeIP (`198.18.0.0/15`, including IPv4-mapped IPv6).
     */
    fun isValidPublicOriginEntry(origin: String): Boolean {
        when (parseWildcardBase(origin)) {
            is WildcardBaseResult.Valid -> return true
            is WildcardBaseResult.Invalid -> return false
            WildcardBaseResult.NotWildcard -> Unit
        }
        if (!validateOriginEntry(origin).isValid) return false
        val parsed = parseUrl(origin) ?: return false
        val lower = asciiLower(parsed.host)
        if (lower == "localhost" ||
            lower.endsWith(".localhost") ||
            lower.endsWith(".local") ||
            lower.endsWith(".internal") ||
            lower.endsWith(".lan") ||
            lower.endsWith(".home.arpa")
        ) {
            return false
        }
        val hostText = lower.trim { it == '[' || it == ']' }
        val ip = parseIpAddress(hostText)
        if (ip != null && (isForbiddenDirectIp(ip) || isFakeIp(ip))) return false
        return true
    }

    /**
     * Mirrors upstream `overlaps_account_origin` (`origin_policy.rs:252-263`): whether an
     * `origins` entry overlaps the domain scope delegated by an `account_origin` declaration.
     */
    fun overlapsAccountOrigin(origin: String, scope: AccountOriginScope): Boolean {
        val wildcard = parseWildcardBase(origin)
        if (wildcard is WildcardBaseResult.Valid) {
            val dotted = "." + wildcard.base
            return scope.hostSuffix == dotted ||
                scope.containsHost(wildcard.base) ||
                scope.hostSuffix.endsWith(dotted)
        }
        val parsed = parseUrl(origin) ?: return false
        if (parsed.host.isEmpty()) return false
        return scope.containsHost(parsed.host)
    }

    /**
     * Mirrors upstream `check_url` (`origin_policy.rs:266-308`).
     *
     * Parses [value], optionally rewrites `wss` to `https` for WebSocket calls, requires scheme
     * `https` without userinfo or fragment, then matches the serialized origin:
     *  1. exact string equality against [origins] (`OriginMatch.Exact`);
     *  2. single-label subdomain wildcard, only when the request has no effective non-default port
     *     and the host is not an IP literal (`OriginMatch.WildcardSubdomain`).
     *
     * Path and query do not participate. Explicit default `:443` is normalized away. Parse failures
     * yield `Denied` with code [CODE_INTERNAL]; unauthorized URLs yield `Denied` with code
     * [CODE_FORBIDDEN], matching upstream's error/forbidden split.
     */
    fun checkUrl(origins: List<String>, value: String, websocket: Boolean): OriginCheckResult {
        val parsed = parseUrl(value) ?: return denied(MSG_INVALID_URL, CODE_INTERNAL)
        if (!parsed.special) return denied(MSG_NOT_AUTHORIZED, CODE_FORBIDDEN)
        val scheme = if (websocket && parsed.scheme == "wss") "https" else parsed.scheme
        val port = parsed.port
        if (scheme != "https" || parsed.credentials || parsed.fragment) {
            return denied(MSG_NOT_AUTHORIZED, CODE_FORBIDDEN)
        }
        val serialized = "https://" + parsed.host + (port?.let { ":" + it.toString() } ?: "")
        if (origins.any { it == serialized }) return OriginCheckResult.Allowed(OriginMatch.Exact)
        if (port == null) {
            val lower = asciiLower(parsed.host)
            // Upstream compares host_str() (IPv6 keeps brackets, so it never matches a DNS base);
            // IPv4 literals short-circuit the wildcard loop exactly as in origin_policy.rs:293.
            if (parseIpAddress(lower) == null) {
                for (origin in origins) {
                    val wildcard = parseWildcardBase(origin)
                    if (wildcard is WildcardBaseResult.Valid && matchesSingleLabelSubdomain(lower, wildcard.base)) {
                        return OriginCheckResult.Allowed(OriginMatch.WildcardSubdomain)
                    }
                }
            }
        }
        return denied(MSG_NOT_AUTHORIZED, CODE_FORBIDDEN)
    }

    /**
     * Mirrors upstream `matches_single_label_subdomain` (`origin_policy.rs:310-318`).
     * [host] is expected lower-case (as produced by `check_url`); [base] is a validated wildcard base.
     */
    fun matchesSingleLabelSubdomain(host: String, base: String): Boolean {
        if (!host.endsWith(base)) return false
        val prefix = host.substring(0, host.length - base.length)
        if (!prefix.endsWith(".")) return false
        val label = prefix.substring(0, prefix.length - 1)
        return !label.contains('.') && validDnsLabel(label)
    }

    /**
     * Manifest-origin intersection used by `webview_capture` target validation
     * (`webview_capture.rs:184-187`): a target origin is covered iff `check_url(manifest_origins,
     * target, false)` allows it as an exact or controlled wildcard origin.
     */
    fun manifestCoversOrigin(manifestOrigins: List<String>, targetOrigin: String): Boolean =
        checkUrl(manifestOrigins, targetOrigin, false) is OriginCheckResult.Allowed

    /**
     * Intersects requested origins with the manifest allow-list, preserving request order and
     * duplicates and dropping every target not covered by [manifestOrigins].
     */
    fun intersectManifestOrigins(manifestOrigins: List<String>, requestedOrigins: List<String>): List<String> =
        requestedOrigins.filter { manifestCoversOrigin(manifestOrigins, it) }

    /**
     * Reproduces the origins portion of upstream manifest validation (`manifest.rs:276-283`):
     *  1. declaration count must not exceed [maxOriginsFor] the primary provider id;
     *  2. each entry must pass [validateOriginEntry], preserving its exact violation message;
     *  3. no entry (exact or wildcard) may overlap the declared [accountOrigin] scope.
     *
     * The rest of manifest validation (capabilities, resources, helpers, webview_capture rules,
     * sanitize rules, entry file) is intentionally out of this slice.
     */
    fun validateManifestOrigins(
        origins: List<String>,
        providerId: String,
        accountOrigin: AccountOriginScope? = null,
    ): OriginEntryResult {
        if (origins.size > maxOriginsFor(providerId)) {
            return OriginEntryResult.Invalid(MSG_TOO_MANY_ORIGINS)
        }
        for (origin in origins) {
            val validation = validateOriginEntry(origin)
            if (validation is OriginEntryResult.Invalid) return validation
            if (accountOrigin != null && overlapsAccountOrigin(origin, accountOrigin)) {
                return OriginEntryResult.Invalid(MSG_ACCOUNT_OVERLAP)
            }
        }
        return OriginEntryResult.Valid
    }

    /** Upstream `manifest.rs:276-277`: `kiro` gets `ORIGINS.len() + 8`, every other provider 32. */
    fun maxOriginsFor(providerId: String): Int =
        if (providerId == "kiro") KIRO_MAX_ORIGINS else DEFAULT_MAX_ORIGINS

    /**
     * Strict IP literal parser equivalent to Rust `str::parse::<IpAddr>()` for the literals the
     * policy needs: dotted-quad IPv4 without leading zeros, and RFC 4291 IPv6 with at most one
     * `::` compression and an optional embedded dotted-quad tail. Zone ids are rejected.
     */
    fun parseIpAddress(text: String): OriginIpAddress? {
        if (text.isEmpty()) return null
        return if (text.contains(':')) parseIpv6(text) else parseIpv4Strict(text)
    }

    /** Mirrors upstream `is_fake_ip` (`origin_policy.rs:320-330`): `198.18.0.0/15` and mapped IPv6. */
    fun isFakeIp(address: OriginIpAddress): Boolean = when (address) {
        is OriginIpAddress.V4 -> address.a == 198 && (address.b == 18 || address.b == 19)
        is OriginIpAddress.V6 -> {
            val mapped = address.toIpv4Mapped()
            mapped != null && isFakeIp(mapped)
        }
    }

    /**
     * Mirrors upstream `is_forbidden_direct_ip` (`origin_policy.rs:332-366`): loopback, private,
     * link-local, CGNAT, documentation, multicast/reserved/broadcast IPv4, mapped IPv4, and every
     * IPv6 literal outside global unicast (except the TUN FakeIP range, which is classified
     * separately by [isFakeIp]).
     */
    fun isForbiddenDirectIp(address: OriginIpAddress): Boolean = when (address) {
        is OriginIpAddress.V4 -> isForbiddenDirectV4(address)
        is OriginIpAddress.V6 -> {
            val mapped = address.toIpv4Mapped()
            if (mapped != null) {
                isForbiddenDirectV4(mapped)
            } else {
                val p = address.segments
                p.size != 8 ||
                    !((p[0] and 0xe000) == 0x2000 &&
                        p[0] != 0x2002 &&
                        !(p[0] == 0x2001 && (p[1] < 0x0200 || p[1] == 0x0db8)) &&
                        p[0] != 0x3ffe &&
                        !(p[0] == 0x3fff && (p[1] and 0xf000) == 0))
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Private helpers
    // ---------------------------------------------------------------------------------------

    private fun denied(message: String, code: String): OriginCheckResult =
        OriginCheckResult.Denied(WireError(message = message, code = code))

    private fun isAsciiAlpha(ch: Char): Boolean = ch in 'a'..'z' || ch in 'A'..'Z'

    private fun isAsciiDigit(ch: Char): Boolean = ch in '0'..'9'

    private fun asciiLower(text: String): String = buildString(text.length) {
        for (ch in text) {
            append(if (ch in 'A'..'Z') (ch - 'A' + 'a'.code).toChar() else ch)
        }
    }

    private fun utf8Length(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    private fun validDnsLabel(label: String): Boolean {
        if (label.isEmpty() || label.length > MAX_DNS_LABEL_LENGTH) return false
        if (label.first() == '-' || label.last() == '-') return false
        return label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
    }

    private fun isSharedHostingBase(base: String, labels: List<String>): Boolean {
        for (suffix in SHARED_HOSTING_SUFFIXES) {
            if (base == suffix) return true
            // Regional/service-level subdomains of large clouds are shared namespaces too
            // (upstream origin_policy.rs:177-191). Upstream applies the label cap to the whole
            // base, so bases deeper than four labels are not matched by this clause.
            if (suffix in REGION_SHARED_HOSTING_SUFFIXES &&
                labels.size <= 4 &&
                base.endsWith(".$suffix")
            ) {
                return true
            }
        }
        return false
    }

    private fun isForbiddenDirectV4(ip: OriginIpAddress.V4): Boolean {
        val a = ip.a
        val b = ip.b
        val c = ip.c
        val d = ip.d
        val privateRange = a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
        val loopback = a == 127
        val linkLocal = a == 169 && b == 254
        val multicast = a in 224..239
        val broadcast = a == 255 && b == 255 && c == 255 && d == 255
        val documentation = (a == 192 && b == 0 && c == 2) ||
            (a == 198 && b == 51 && c == 100) ||
            (a == 203 && b == 0 && c == 113)
        val unspecified = a == 0 && b == 0 && c == 0 && d == 0
        return privateRange ||
            loopback ||
            linkLocal ||
            multicast ||
            broadcast ||
            documentation ||
            unspecified ||
            a == 0 ||
            a >= 224 ||
            (a == 100 && b in 64..127) ||
            (a == 192 && b == 0 && c == 0) ||
            (a == 192 && b == 88 && c == 99)
    }

    private fun parseIpv4Strict(text: String): OriginIpAddress.V4? {
        val parts = text.split('.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3) return null
            if (!part.all { it in '0'..'9' }) return null
            if (part.length > 1 && part[0] == '0') return null
            val value = part.toInt()
            if (value !in 0..255) return null
            octets[i] = value
        }
        return OriginIpAddress.V4(octets[0], octets[1], octets[2], octets[3])
    }

    private fun parseHexGroup(token: String): Int? {
        if (token.isEmpty() || token.length > 4) return null
        var value = 0
        for (ch in token) {
            val digit = when (ch) {
                in '0'..'9' -> ch - '0'
                in 'a'..'f' -> ch - 'a' + 10
                in 'A'..'F' -> ch - 'A' + 10
                else -> return null
            }
            value = (value shl 4) or digit
        }
        return value
    }

    private fun parseIpv6(text: String): OriginIpAddress.V6? {
        if (text.isEmpty() || text.contains('%')) return null
        val compression = text.indexOf("::")
        if (compression < 0) {
            val tokens = text.split(':')
            if (tokens.any { it.isEmpty() }) return null
            val groups = ArrayList<Int>(8)
            for ((index, token) in tokens.withIndex()) {
                if (token.contains('.')) {
                    if (index != tokens.size - 1) return null
                    val v4 = parseIpv4Strict(token) ?: return null
                    groups.add((v4.a shl 8) or v4.b)
                    groups.add((v4.c shl 8) or v4.d)
                } else {
                    groups.add(parseHexGroup(token) ?: return null)
                }
            }
            if (groups.size != 8) return null
            return OriginIpAddress.V6(groups.toList())
        }
        if (text.indexOf("::", compression + 1) >= 0) return null
        val leftText = text.substring(0, compression)
        val rightText = text.substring(compression + 2)
        val left: List<String> = if (leftText.isEmpty()) emptyList() else leftText.split(':')
        val right: List<String> = if (rightText.isEmpty()) emptyList() else rightText.split(':')
        if (left.any { it.isEmpty() } || right.any { it.isEmpty() }) return null
        val groups = ArrayList<Int>(8)
        for (token in left) {
            if (token.contains('.')) return null
            groups.add(parseHexGroup(token) ?: return null)
        }
        val rightGroups = ArrayList<Int>(8)
        for ((index, token) in right.withIndex()) {
            if (token.contains('.')) {
                if (index != right.size - 1) return null
                val v4 = parseIpv4Strict(token) ?: return null
                rightGroups.add((v4.a shl 8) or v4.b)
                rightGroups.add((v4.c shl 8) or v4.d)
            } else {
                rightGroups.add(parseHexGroup(token) ?: return null)
            }
        }
        if (groups.size + rightGroups.size >= 8) return null
        repeat(8 - groups.size - rightGroups.size) { groups.add(0) }
        groups.addAll(rightGroups)
        return OriginIpAddress.V6(groups.toList())
    }

    /** RFC 5952 / WHATWG IPv6 serialization: longest run of zero groups (length > 1, first wins). */
    private fun serializeIpv6(segments: List<Int>): String {
        var bestStart = -1
        var bestLength = 0
        var i = 0
        while (i < 8) {
            if (segments[i] == 0) {
                var j = i
                while (j < 8 && segments[j] == 0) j++
                val length = j - i
                if (length > 1 && length > bestLength) {
                    bestLength = length
                    bestStart = i
                }
                i = j
            } else {
                i++
            }
        }
        val out = StringBuilder()
        var k = 0
        while (k < 8) {
            if (k == bestStart) {
                out.append("::")
                k += bestLength
                continue
            }
            if (k > 0 && k != bestStart + bestLength) out.append(':')
            out.append(segments[k].toString(16))
            k++
        }
        return out.toString()
    }

    private fun hexDigit(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> -1
    }

    /** WHATWG host percent-decoding restricted to ASCII; non-ASCII (IDNA) is rejected. */
    private fun percentDecodeAscii(raw: String): String? {
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '%') {
                if (i + 2 >= raw.length) return null
                val hi = hexDigit(raw[i + 1])
                val lo = hexDigit(raw[i + 2])
                if (hi < 0 || lo < 0) return null
                val value = (hi shl 4) or lo
                if (value >= 0x80) return null
                out.append(value.toChar())
                i += 3
            } else {
                if (ch.code >= 0x80) return null
                out.append(ch)
                i++
            }
        }
        return out.toString()
    }

    private fun defaultPort(scheme: String): Int = when (scheme) {
        "http", "ws" -> 80
        "https", "wss" -> 443
        else -> PORT_DEFAULT
    }

    /** Returns [PORT_DEFAULT] for absent/empty/default port, [PORT_INVALID] on parse failure. */
    private fun parsePort(text: String?, scheme: String): Int {
        if (text == null || text.isEmpty()) return PORT_DEFAULT
        if (!text.all { it in '0'..'9' }) return PORT_INVALID
        var value = 0L
        for (ch in text) {
            value = value * 10 + (ch - '0')
            if (value > 65535L) return PORT_INVALID
        }
        val port = value.toInt()
        return if (port == defaultPort(scheme)) PORT_DEFAULT else port
    }

    /** WHATWG "ends in a number" check used to decide whether a host goes through IPv4 parsing. */
    private fun endsInNumber(host: String): Boolean {
        val parts = host.split('.').toMutableList()
        if (parts.size > 1 && parts.last().isEmpty()) parts.removeAt(parts.size - 1)
        val last = parts.lastOrNull() ?: return false
        return parseIpv4Number(last) != null
    }

    private fun parseIpv4Number(label: String): Long? {
        if (label.isEmpty()) return null
        var text = label
        var radix = 10
        if (text.length >= 2 && text[0] == '0' && (text[1] == 'x' || text[1] == 'X')) {
            radix = 16
            text = text.substring(2)
        } else if (text.length >= 2 && text[0] == '0') {
            radix = 8
            text = text.substring(1)
        }
        if (text.isEmpty()) return 0L
        var value = 0L
        for (ch in text) {
            val digit = when {
                ch in '0'..'9' -> ch - '0'
                ch in 'a'..'f' -> ch - 'a' + 10
                ch in 'A'..'F' -> ch - 'A' + 10
                else -> return null
            }
            if (digit >= radix) return null
            value = value * radix + digit
            if (value > 0xFFFFFFFFL) return null
        }
        return value
    }

    /** WHATWG IPv4 parser: supports 1-4 parts, hex/octal/decimal numbers, canonical dotted-quad output. */
    private fun parseWhatwgIpv4(host: String): String? {
        val parts = host.split('.').toMutableList()
        if (parts.size > 1 && parts.last().isEmpty()) parts.removeAt(parts.size - 1)
        if (parts.isEmpty() || parts.size > 4) return null
        val numbers = ArrayList<Long>(parts.size)
        for (part in parts) {
            numbers.add(parseIpv4Number(part) ?: return null)
        }
        for (i in 0 until numbers.size - 1) {
            if (numbers[i] > 255L) return null
        }
        val last = numbers[numbers.size - 1]
        if (last >= (1L shl (8 * (5 - numbers.size)))) return null
        var ipv4 = last
        for (i in 0 until numbers.size - 1) {
            ipv4 += numbers[i] shl (8 * (3 - i))
        }
        if (ipv4 > 0xFFFFFFFFL) return null
        val a = (ipv4 ushr 24) and 0xff
        val b = (ipv4 ushr 16) and 0xff
        val c = (ipv4 ushr 8) and 0xff
        val d = ipv4 and 0xff
        return "$a.$b.$c.$d"
    }

    /** Canonicalizes a non-IPv6 URL host: percent-decode, lower-case, IPv4-if-numeric, else domain. */
    private fun parseHost(rawHost: String): String? {
        if (rawHost.isEmpty()) return null
        val decoded = percentDecodeAscii(rawHost) ?: return null
        val lower = asciiLower(decoded)
        if (endsInNumber(lower)) {
            return parseWhatwgIpv4(lower)
        }
        for (ch in lower) {
            if (!(ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '_' || ch == '.')) return null
        }
        val core = if (lower.endsWith(".")) lower.dropLast(1) else lower
        if (core.isEmpty() || core.length > 253) return null
        for (label in core.split('.')) {
            if (label.isEmpty() || label.length > 63) return null
            if (label.first() == '-' || label.last() == '-') return null
        }
        return lower
    }

    private class ParsedUrl(
        val scheme: String,
        val host: String,
        val port: Int?,
        val credentials: Boolean,
        val fragment: Boolean,
        val special: Boolean,
    ) {
        val origin: String
            get() = scheme + "://" + host + (port?.let { ":" + it.toString() } ?: "")
    }

    /**
     * Deterministic subset of WHATWG URL parsing needed by the origin policy: https/wss/http/ws
     * authority URLs are parsed fully enough to normalize scheme, host, port, credentials, and
     * fragment; other schemes are classified as valid non-authorized URLs (never allowed).
     * Returns null only for inputs upstream `url::Url::parse` would reject (or IDNA-only hosts).
     */
    private fun parseUrl(raw: String): ParsedUrl? {
        val cleaned = buildString(raw.length) {
            for (ch in raw) {
                if (ch != '\t' && ch != '\n' && ch != '\r') append(ch)
            }
        }.trim { it.code <= 0x20 }
        if (cleaned.isEmpty()) return null
        val colon = cleaned.indexOf(':')
        if (colon <= 0) return null
        val rawScheme = cleaned.substring(0, colon)
        if (!isAsciiAlpha(rawScheme[0])) return null
        for (ch in rawScheme) {
            if (!isAsciiAlpha(ch) && !isAsciiDigit(ch) && ch != '+' && ch != '-' && ch != '.') return null
        }
        val scheme = asciiLower(rawScheme)
        if (scheme != "https" && scheme != "wss" && scheme != "http" && scheme != "ws") {
            val special = scheme == "ftp" || scheme == "file"
            return ParsedUrl(
                scheme = scheme,
                host = "",
                port = null,
                credentials = false,
                fragment = cleaned.contains('#'),
                special = special,
            )
        }
        var rest = cleaned.substring(colon + 1)
        var skip = 0
        while (skip < rest.length && (rest[skip] == '/' || rest[skip] == '\\')) skip++
        rest = rest.substring(skip)
        var end = 0
        while (end < rest.length && rest[end] != '/' && rest[end] != '\\' && rest[end] != '?' && rest[end] != '#') end++
        val authority = rest.substring(0, end)
        val tail = rest.substring(end)
        if (authority.isEmpty()) return null
        val fragment = tail.contains('#')
        val at = authority.lastIndexOf('@')
        val userinfo = if (at >= 0) authority.substring(0, at) else ""
        val hostPort = if (at >= 0) authority.substring(at + 1) else authority
        val credentials = userinfo.isNotEmpty()
        var host: String
        var portText: String? = null
        if (hostPort.startsWith("[")) {
            val close = hostPort.indexOf(']')
            if (close < 0) return null
            val v6 = parseIpv6(hostPort.substring(1, close)) ?: return null
            host = "[" + serializeIpv6(v6.segments) + "]"
            val remaining = hostPort.substring(close + 1)
            if (remaining.isNotEmpty()) {
                if (remaining[0] != ':') return null
                portText = remaining.substring(1)
            }
        } else {
            val portColon = hostPort.lastIndexOf(':')
            val rawHost: String
            if (portColon >= 0) {
                rawHost = hostPort.substring(0, portColon)
                portText = hostPort.substring(portColon + 1)
                if (rawHost.contains(':') || rawHost.contains('[') || rawHost.contains(']')) return null
            } else {
                rawHost = hostPort
            }
            host = parseHost(rawHost) ?: return null
        }
        val parsedPort = parsePort(portText, scheme)
        if (parsedPort == PORT_INVALID) return null
        val port: Int? = if (parsedPort == PORT_DEFAULT) null else parsedPort
        return ParsedUrl(
            scheme = scheme,
            host = host,
            port = port,
            credentials = credentials,
            fragment = fragment,
            special = true,
        )
    }
}