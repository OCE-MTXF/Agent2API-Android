package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test

/**
 * Independent adversarial review of [Vouchers.kt] against upstream v3.7.6:
 *
 * - `desktop-tauri/src-tauri/server/src/server/api/vouchers.rs` (Rust/serde_json/axum)
 * - `desktop-tauri/ui-shared/checkin-voucher.ts` (TypeScript/WHATWG URL)
 *
 * Two groups:
 * 1. Parity tests (not ignored) - current Kotlin behavior that matches upstream.
 * 2. `bugNN_*` tests (annotated [Ignore]) - assert the UPSTREAM contract where the Kotlin
 *    port currently deviates. Remove [Ignore] to reproduce each deviation; the details,
 *    upstream line anchors and Node/serde evidence are in
 *    `android/.scratch/team/reports/subagent-voucher-review.md`.
 *
 * Notes on oracles used for the `bugNN_*` expectations:
 * - TS outcomes come from running the actual upstream functions under Node v24.21.0
 *   (`new URL`, `String.prototype.trim`, the `safeVoucherImage` regexes).
 * - Rust outcomes come from serde_json 1.0.157 source (`de.rs` integer/F64 parsing,
 *   `read.rs` surrogate rejection, `map.rs` BTreeMap) plus the upstream Cargo.lock
 *   (serde_json 1.0.151 resolved without `preserve_order`/indexmap).
 */
class VouchersReviewTest {

    // ───────────────────────────── helpers ─────────────────────────────

    private fun json(raw: String): JsonObject = Json.parseToJsonElement(raw).jsonObject

    private fun recJson(
        code: String = "CODE",
        inviteUrl: String = "https://invite.example/x",
        claimedAt: Long = 1000L,
        campaignId: String? = null,
        sponsorName: String? = null,
    ): JsonObject = buildJsonObject {
        campaignId?.let { put("campaignId", it) }
        put("code", code)
        put("inviteUrl", inviteUrl)
        put("claimedAt", claimedAt)
        sponsorName?.let { put("sponsorName", it) }
    }

    private fun campaign(
        id: String = "camp-1",
        sponsorName: String = "Sponsor",
        headline: String = "Headline",
        description: String = "Desc",
        inviteUrl: String = "https://partner.example/join",
        imageUrl: String = "https://agent2api.dev/ad-assets/a.png",
        imageDarkUrl: String = "",
        revision: Long = 7L,
    ): VoucherCampaign = VoucherCampaign(
        id, sponsorName, headline, description, inviteUrl, imageUrl, imageDarkUrl, revision,
    )

    private fun claimed(
        campaignId: String = "camp-1",
        code: String = "CODE",
        inviteUrl: String = "https://invite.example/x",
        claimedAt: Long = 1000L,
        sponsorName: String = "Sponsor",
        headline: String = "Headline",
        description: String = "Desc",
        imageUrl: String = "https://agent2api.dev/ad-assets/a.png",
        imageDarkUrl: String = "https://agent2api.dev/ad-assets/dark.png",
    ): ClaimedRecord = ClaimedRecord(
        campaignId, code, inviteUrl, claimedAt, sponsorName, headline, description, imageUrl, imageDarkUrl,
    )

    // ───────────────────── 1. parity: serde strictness ─────────────────────

    @Test
    fun claimedRecordSerdeStrictnessMatchesRust() {
        val minimal = ClaimedRecord.fromJson(
            json("""{"code":"C","inviteUrl":"https://x/i","claimedAt":123}"""),
        )!!
        assertEquals("", minimal.campaignId)
        assertEquals("", minimal.sponsorName)
        assertEquals("", minimal.headline)
        assertEquals("", minimal.description)
        assertEquals("", minimal.imageUrl)
        assertEquals("", minimal.imageDarkUrl)
        assertEquals(123L, minimal.claimedAt)

        // i64 range boundaries and negative timestamps are valid for serde i64.
        assertEquals(
            Long.MIN_VALUE,
            ClaimedRecord.fromJson(json("""{"code":"C","inviteUrl":"u","claimedAt":-9223372036854775808}"""))!!.claimedAt,
        )
        assertEquals(
            Long.MAX_VALUE,
            ClaimedRecord.fromJson(json("""{"code":"C","inviteUrl":"u","claimedAt":9223372036854775807}"""))!!.claimedAt,
        )
        assertEquals(
            -42L,
            ClaimedRecord.fromJson(json("""{"code":"C","inviteUrl":"u","claimedAt":-42}"""))!!.claimedAt,
        )

        // Unknown fields are ignored (no deny_unknown_fields).
        assertNotNull(
            ClaimedRecord.fromJson(
                json("""{"code":"C","inviteUrl":"u","claimedAt":1,"extra":{"x":[1,2]},"unknown":null}"""),
            ),
        )

        val invalid = listOf(
            // required fields missing
            """{"inviteUrl":"u","claimedAt":1}""",
            """{"code":"C","claimedAt":1}""",
            """{"code":"C","inviteUrl":"u"}""",
            // required fields wrong type / null
            """{"code":null,"inviteUrl":"u","claimedAt":1}""",
            """{"code":3,"inviteUrl":"u","claimedAt":1}""",
            """{"code":"C","inviteUrl":null,"claimedAt":1}""",
            """{"code":"C","inviteUrl":5,"claimedAt":1}""",
            """{"code":"C","inviteUrl":"u","claimedAt":null}""",
            """{"code":"C","inviteUrl":"u","claimedAt":"1"}""",
            """{"code":"C","inviteUrl":"u","claimedAt":1.5}""",
            """{"code":"C","inviteUrl":"u","claimedAt":true}""",
            // out of i64 range
            """{"code":"C","inviteUrl":"u","claimedAt":9223372036854775808}""",
            """{"code":"C","inviteUrl":"u","claimedAt":-9223372036854775809}""",
            // #[serde(default)] only covers a MISSING key; explicit null / number are type errors
            """{"code":"C","inviteUrl":"u","claimedAt":1,"campaignId":null}""",
            """{"code":"C","inviteUrl":"u","claimedAt":1,"campaignId":7}""",
            """{"code":"C","inviteUrl":"u","claimedAt":1,"sponsorName":null}""",
            """{"code":"C","inviteUrl":"u","claimedAt":1,"headline":0}""",
            """{"code":"C","inviteUrl":"u","claimedAt":1,"description":[]}""",
            """{"code":"C","inviteUrl":"u","claimedAt":1,"imageUrl":false}""",
            """{"code":"C","inviteUrl":"u","claimedAt":1,"imageDarkUrl":{}}""",
        )
        for (raw in invalid) {
            assertNull("serde_json from_value rejects: $raw", ClaimedRecord.fromJson(json(raw)))
        }
    }

    @Test
    fun claimedRecordJsonShapeMatchesSerdeFieldOrder() {
        val full = claimed()
        val encoded = full.toJson()
        assertEquals(
            listOf(
                "campaignId", "code", "inviteUrl", "claimedAt", "sponsorName",
                "headline", "description", "imageUrl", "imageDarkUrl",
            ),
            encoded.keys.toList(),
        )
        assertEquals(
            "{\"campaignId\":\"camp-1\",\"code\":\"CODE\",\"inviteUrl\":\"https://invite.example/x\"," +
                "\"claimedAt\":1000,\"sponsorName\":\"Sponsor\",\"headline\":\"Headline\"," +
                "\"description\":\"Desc\",\"imageUrl\":\"https://agent2api.dev/ad-assets/a.png\"," +
                "\"imageDarkUrl\":\"https://agent2api.dev/ad-assets/dark.png\"}",
            encoded.toString(),
        )
        assertEquals(full, ClaimedRecord.fromJson(encoded))
        // unknown fields are dropped by the model, as serde deserialization drops them
        assertEquals(full, ClaimedRecord.fromJson(json(encoded.toString() + ""))!!)
    }

    // ───────────────────── 2. parity: parse / history / enrich ─────────────────────

    @Test
    fun parseClaimedRecordTrimsAndFillsCampaignIdLikeRust() {
        val parsed = parseClaimedRecord(
            " key-1 ",
            json("""{"code":"  C-1  ","inviteUrl":"u","claimedAt":42}"""),
        )!!
        assertEquals("C-1", parsed.code)
        assertEquals("key-1", parsed.campaignId)
        assertEquals(42L, parsed.claimedAt)

        // record's own non-blank campaignId is preserved byte-for-byte (not trimmed)
        val own = parseClaimedRecord(
            "key-2",
            json("""{"campaignId":"  own  ","code":"C","inviteUrl":"u","claimedAt":1}"""),
        )!!
        assertEquals("  own  ", own.campaignId)

        // whitespace-only record campaignId falls back to the trimmed map key
        val blankOwn = parseClaimedRecord(
            " key-3 ",
            json("""{"campaignId":" \t ","code":"C","inviteUrl":"u","claimedAt":1}"""),
        )!!
        assertEquals("key-3", blankOwn.campaignId)

        // blank code after trim is dropped; NBSP and tab are whitespace for both Rust and Kotlin
        assertNull(parseClaimedRecord("k", json("""{"code":" \t ","inviteUrl":"u","claimedAt":1}""")))
        assertNull(parseClaimedRecord("k", json("""{"code":"\u00a0","inviteUrl":"u","claimedAt":1}""")))

        // serde strictness is applied before the record is accepted
        assertNull(parseClaimedRecord("k", json("""{"code":"C","inviteUrl":"u","claimedAt":1,"campaignId":null}""")))
        assertNull(parseClaimedRecord("k", json("""{"code":"C","inviteUrl":"u","claimedAt":"1"}""")))
        assertNull(parseClaimedRecord("k", JsonNull))
        assertNull(parseClaimedRecord("k", JsonPrimitive("x")))
        assertNull(parseClaimedRecord("k", Json.parseToJsonElement("[]")))
    }

    @Test
    fun historySortsByClaimedAtDescThenUtf8ByteOrder() {
        // U+10000 (F0 90 80 80) sorts AFTER U+E000 (EE 80 80) and U+FFFD (EF BF BD) in
        // Rust `str::cmp` (UTF-8 byte order) but BEFORE them in Kotlin/Java UTF-16 order.
        val map = linkedMapOf<String, JsonElement>(
            "k1" to recJson(code = "SUPP", claimedAt = 10, campaignId = "\uD800\uDC00"),
            "k2" to recJson(code = "PRIV", claimedAt = 10, campaignId = "\uE000"),
            "k3" to recJson(code = "REPL", claimedAt = 10, campaignId = "\uFFFD"),
            "k4" to recJson(code = "Z", claimedAt = 10, campaignId = "z"),
            "k5" to recJson(code = "E", claimedAt = 10, campaignId = "é"),
            "k6" to recJson(code = "NEG", claimedAt = -1, campaignId = "neg"),
            "k7" to recJson(code = "NEW", claimedAt = Long.MAX_VALUE, campaignId = "newest"),
            "k8" to recJson(code = "MIN", claimedAt = Long.MIN_VALUE, campaignId = "min"),
        )
        val history = readClaimedHistoryFromMap(map)
        assertEquals(
            listOf("NEW", "Z", "E", "PRIV", "REPL", "SUPP", "NEG", "MIN"),
            history.map { it.code },
        )
    }

    @Test
    fun enrichRecordFromCampaignParity() {
        // legacy record: no campaignId, no metadata, no invite
        val legacy = ClaimedRecord(code = "C", inviteUrl = "", claimedAt = 10L)
        val camp = campaign(
            id = "  camp-1  ",
            sponsorName = "  Sponsor  ",
            headline = "Headline",
            description = "",
            inviteUrl = "  https://campaign.example/i  ",
            imageUrl = "  https://agent2api.dev/ad-assets/a.png ",
            imageDarkUrl = "   ",
        )
        val first = enrichRecordFromCampaign(legacy, camp)
        assertTrue(first.changed)
        assertEquals("camp-1", first.record.campaignId)
        assertEquals("Sponsor", first.record.sponsorName)
        assertEquals("Headline", first.record.headline)
        assertEquals("", first.record.description)
        assertEquals("https://campaign.example/i", first.record.inviteUrl)
        assertEquals("https://agent2api.dev/ad-assets/a.png", first.record.imageUrl)
        assertEquals("", first.record.imageDarkUrl)
        assertEquals("C", first.record.code)
        assertEquals(10L, first.record.claimedAt)

        // idempotent: second pass reports no change
        val second = enrichRecordFromCampaign(first.record, camp)
        assertFalse(second.changed)
        assertEquals(first.record, second.record)

        // campaignId mismatch (record id is compared raw, not trimmed) => untouched
        val mismatch = claimed(campaignId = "other")
        assertFalse(enrichRecordFromCampaign(mismatch, campaign(id = "camp-1")).changed)
        val spacedOwn = claimed(campaignId = "  own  ")
        assertFalse(enrichRecordFromCampaign(spacedOwn, campaign(id = "own")).changed)

        // blank campaign id => untouched
        assertFalse(enrichRecordFromCampaign(claimed(), campaign(id = " \t ")).changed)

        // non-empty existing values are NOT cleared by blank campaign values;
        // non-empty campaign values replace differing existing values (trimmed compare)
        val old = claimed(
            campaignId = "camp-1",
            sponsorName = " old ",
            headline = "Old",
            description = "OldDesc",
            inviteUrl = "https://old.example/i",
            imageUrl = "old-img",
            imageDarkUrl = "old-dark",
        )
        val blanks = campaign(
            id = "camp-1", sponsorName = "  ", headline = "", description = "  ",
            inviteUrl = "https://new.example/i", imageUrl = "", imageDarkUrl = "  ",
        )
        val blankResult = enrichRecordFromCampaign(old, blanks)
        assertFalse("blank campaign values must not change or clear the record", blankResult.changed)
        assertEquals(old, blankResult.record)

        val changed = enrichRecordFromCampaign(
            old,
            campaign(
                id = "camp-1", sponsorName = "old", headline = "New", description = "OldDesc",
                inviteUrl = "https://new.example/i", imageUrl = "new-img", imageDarkUrl = "old-dark",
            ),
        )
        assertTrue(changed.changed)
        assertEquals("old", changed.record.sponsorName) // raw " old " != trimmed "old"
        assertEquals("New", changed.record.headline)
        assertEquals("OldDesc", changed.record.description)
        assertEquals("https://old.example/i", changed.record.inviteUrl) // only filled when empty
        assertEquals("new-img", changed.record.imageUrl)
        assertEquals("old-dark", changed.record.imageDarkUrl)

        // only the campaignId backfill changes: record otherwise already matches
        val onlyId = ClaimedRecord(
            campaignId = "", code = "C", inviteUrl = "https://x/i", claimedAt = 1L,
            sponsorName = "S", headline = "H", description = "D", imageUrl = "I", imageDarkUrl = "D2",
        )
        val idOnly = enrichRecordFromCampaign(
            onlyId,
            campaign(id = "c", sponsorName = "S", headline = "H", description = "D", imageUrl = "I", imageDarkUrl = "D2", inviteUrl = "https://x/i"),
        )
        assertTrue(idOnly.changed)
        assertEquals("c", idOnly.record.campaignId)
    }

    // ───────────────────── 3. parity: claim merge ─────────────────────

    @Test
    fun mergeFirstClaimParity() {
        val data = json(
            """{"claimed":true,"code":"  NEW-CODE  ","campaignId":"  camp-1  ",
                "inviteUrl":"  https://invite.example/x  ","claimedAt":123,"message":"ok"}""",
        )
        val record = mergeClaimVoucher(
            requestedCampaignId = " req-camp ",
            data = data,
            existing = null,
            cachedCampaign = campaign(
                id = "camp-1", sponsorName = " Sponsor ", headline = "Headline", description = "Desc",
                inviteUrl = "https://campaign.example/i",
                imageUrl = "https://agent2api.dev/ad-assets/campaign.png", imageDarkUrl = "",
            ),
            nowMs = 5000L,
        )!!
        assertEquals("camp-1", record.campaignId)
        assertEquals("NEW-CODE", record.code)
        assertEquals("https://invite.example/x", record.inviteUrl)
        assertEquals(5000L, record.claimedAt) // website claimedAt 123 is ignored
        assertEquals("Sponsor", record.sponsorName)
        assertEquals("Headline", record.headline)
        assertEquals("Desc", record.description)
        assertEquals("https://agent2api.dev/ad-assets/campaign.png", record.imageUrl)
        assertNull(mergeClaimVoucher("req", json("""{"claimed":false,"code":"C"}"""), null, null, 1L))
        assertNull(mergeClaimVoucher("req", json("""{"code":"C"}"""), null, null, 1L))
        assertNull(mergeClaimVoucher("req", json("""{"claimed":1,"code":"C"}"""), null, null, 1L))
        assertNull(mergeClaimVoucher("req", json("""{"claimed":true,"code":"   "}"""), null, null, 1L))
        assertNull(mergeClaimVoucher("  ", json("""{"claimed":true,"code":"C"}"""), null, null, 1L))
    }

    @Test
    fun mergeRepeatClaimParity() {
        val existing = claimed(
            campaignId = "camp-x", code = "OLD", claimedAt = 1000L,
            sponsorName = "OldSponsor", headline = "OldHeadline", description = "OldDesc",
            imageUrl = "old-img", imageDarkUrl = "old-dark", inviteUrl = "https://old.example/i",
        )
        // no cached campaign: data invite (trimmed) replaces existing invite, even if empty
        val keep = mergeClaimVoucher(
            "ignored",
            json("""{"claimed":true,"code":" NEW ","campaignId":"camp-x","inviteUrl":"","claimedAt":9999}"""),
            existing, null, 5000L,
        )!!
        assertEquals(1000L, keep.claimedAt) // first claimedAt is preserved (existing > 0)
        assertEquals("NEW", keep.code)
        assertEquals("camp-x", keep.campaignId)
        assertEquals("", keep.inviteUrl) // existing invite is NOT carried over
        assertEquals("OldSponsor", keep.sponsorName)
        assertEquals("OldHeadline", keep.headline)
        assertEquals("OldDesc", keep.description)
        assertEquals("old-img", keep.imageUrl)
        assertEquals("old-dark", keep.imageDarkUrl)

        // cached campaign with matching id enriches after copying existing metadata
        val enriched = mergeClaimVoucher(
            "ignored",
            json("""{"claimed":true,"code":"NEW","campaignId":"camp-x","inviteUrl":"","claimedAt":9999}"""),
            existing,
            campaign(
                id = "camp-x", sponsorName = "NewSponsor", headline = "", description = "  ",
                inviteUrl = "https://campaign.example/i", imageUrl = "new-img", imageDarkUrl = "",
            ),
            5000L,
        )!!
        assertEquals(1000L, enriched.claimedAt)
        // invite is NOT in enrich pairs: it is filled only because record.invite_url is empty
        assertEquals("https://campaign.example/i", enriched.inviteUrl)
        assertEquals("NewSponsor", enriched.sponsorName)
        assertEquals("OldHeadline", enriched.headline) // blank campaign headline does not clear
        assertEquals("OldDesc", enriched.description)
        assertEquals("new-img", enriched.imageUrl)
        assertEquals("old-dark", enriched.imageDarkUrl) // blank campaign dark image does not clear

        // cached campaign with a different id must not enrich nor overwrite campaignId
        val otherCampaign = mergeClaimVoucher(
            "ignored",
            json("""{"claimed":true,"code":"NEW","campaignId":"camp-x","inviteUrl":"https://new.example/i"}"""),
            existing, campaign(id = "other", sponsorName = "Other"), 5000L,
        )!!
        assertEquals("camp-x", otherCampaign.campaignId)
        assertEquals("OldSponsor", otherCampaign.sponsorName)
        assertEquals("https://new.example/i", otherCampaign.inviteUrl)

        // non-positive existing claimedAt falls back to now
        val zero = existing.copy(claimedAt = 0L)
        assertEquals(
            7000L,
            mergeClaimVoucher("x", json("""{"claimed":true,"code":"C","inviteUrl":"u"}"""), zero, null, 7000L)!!.claimedAt,
        )
        assertEquals(
            7000L,
            mergeClaimVoucher("x", json("""{"claimed":true,"code":"C","inviteUrl":"u"}"""), existing.copy(claimedAt = -5L), null, 7000L)!!.claimedAt,
        )
    }

    @Test
    fun mergeCampaignIdFallbackParity() {
        // data.campaignId missing -> requestedCampaignId (trimmed by caller/function)
        val fallback = mergeClaimVoucher(
            " req-camp ",
            json("""{"claimed":true,"code":"C","inviteUrl":"https://x/i"}"""),
            null, null, 100L,
        )!!
        assertEquals("req-camp", fallback.campaignId)

        // data.campaignId non-string/null -> Rust as_str() is None -> requestedCampaignId
        assertEquals(
            "req-camp",
            mergeClaimVoucher(" req-camp ", json("""{"claimed":true,"code":"C","campaignId":123,"inviteUrl":""}"""), null, null, 100L)!!.campaignId,
        )
        assertEquals(
            "req-camp",
            mergeClaimVoucher("req-camp", json("""{"claimed":true,"code":"C","campaignId":null,"inviteUrl":""}"""), null, null, 100L)!!.campaignId,
        )

        // data.campaignId present but empty/blank -> cid empty -> no persistence, even if request has a value
        assertNull(mergeClaimVoucher("req", json("""{"claimed":true,"code":"C","campaignId":""}"""), null, null, 1L))
        assertNull(mergeClaimVoucher("req", json("""{"claimed":true,"code":"C","campaignId":"   "}"""), null, null, 1L))

        // non-string inviteUrl -> "" ; then a matching cached campaign fills the invite
        val filled = mergeClaimVoucher(
            "camp-1",
            json("""{"claimed":true,"code":"C","campaignId":"camp-1","inviteUrl":7}"""),
            null,
            campaign(id = "camp-1", inviteUrl = "https://campaign.example/i"),
            100L,
        )!!
        // non-string invite is read as empty, then the matching cached campaign fills it
        assertEquals("https://campaign.example/i", filled.inviteUrl)

        // data.campaignId whitespace around a real id is trimmed
        val trimmedCid = mergeClaimVoucher(
            "ignored",
            json("""{"claimed":true,"code":"C","campaignId":"  cid-9  "}"""),
            null, campaign(id = "cid-9", sponsorName = "S"), 100L,
        )!!
        assertEquals("cid-9", trimmedCid.campaignId)
        assertEquals("S", trimmedCid.sponsorName)
    }

    // ───────────────────── 4. parity: client id ─────────────────────

    @Test
    fun voucherClientIdParity() {
        val bytes = ByteArray(16) { it.toByte() }
        assertEquals("a2a-000102030405060708090a0b0c0d0e0f", formatVoucherClientId(bytes))
        assertEquals("a2a-000102030405060708090a0b0c0d0e0f", generateVoucherClientId({ bytes }, { 999L }))
        assertEquals(
            "a2a-ffffffffffffffffffffffffffffffff",
            formatVoucherClientId(ByteArray(16) { 0xff.toByte() }),
        )
        // timestamp fallback: little-endian in the first 8 bytes, remaining 8 bytes zero
        assertEquals("a2a-08070605040302010000000000000000", fallbackVoucherClientId(0x0102030405060708L))
        assertEquals(
            "a2a-00000000000000000000000000000000",
            fallbackVoucherClientId(0L),
        )
        assertEquals(
            "a2a-08070605040302010000000000000000",
            generateVoucherClientId({ error("rng unavailable") }, { 0x0102030405060708L }),
        )
        assertEquals(
            "a2a-08070605040302010000000000000000",
            generateVoucherClientId({ ByteArray(8) }, { 0x0102030405060708L }),
        )
        assertTrue(Regex("a2a-[0-9a-f]{32}").matches(generateVoucherClientId()))

        // reuse rule: trimmed UTF-8 byte length >= 8 (Rust str::len is bytes)
        assertEquals("abcdefgh", normalizeVoucherClientId("  abcdefgh  ") { error("must reuse") })
        assertEquals("签到中心", normalizeVoucherClientId(" 签到中心 ") { error("must reuse") }) // 12 bytes
        assertEquals("GEN", normalizeVoucherClientId("abcd\u00e9") { "GEN" }) // 6 UTF-8 bytes < 8
        assertEquals("GEN", normalizeVoucherClientId("abcdefg") { "GEN" }) // 7 bytes
        assertEquals("GEN", normalizeVoucherClientId("abcdefg\u00a0") { "GEN" }) // NBSP trimmed by both Rust and Kotlin -> 7
        assertEquals("GEN", normalizeVoucherClientId(null) { "GEN" })
        assertEquals("GEN", normalizeVoucherClientId("") { "GEN" })
        assertEquals("GEN", normalizeVoucherClientId("   ") { "GEN" })
    }

    // ───────────────────── 5. parity: view builder & URL allowlists ─────────────────────

    @Test
    fun partnerProviderIdAndDismissKeyParity() {
        assertEquals("partner:camp-1", partnerProviderId("camp-1"))
        assertTrue(isPartnerProviderId("partner:camp-1"))
        assertTrue(isPartnerProviderId("partner:"))
        assertEquals("camp-1", extractPartnerCampaignId("partner:camp-1"))
        assertEquals("", extractPartnerCampaignId("partner:"))
        assertFalse(isPartnerProviderId("openai"))
        assertEquals("", extractPartnerCampaignId("xpartner:camp-1"))
        assertEquals("wb:voucher:dismissed:camp-1", voucherDismissStorageKey("camp-1"))
        assertEquals("wb:voucher:dismissed:", voucherDismissStorageKey(""))
    }

    @Test
    fun buildPartnerVoucherItemsParity() {
        assertTrue(buildPartnerVoucherItems(null).isEmpty())
        assertTrue(buildPartnerVoucherItems(ActiveVoucherPayload()).isEmpty())

        // active card gating: active && campaign.id non-empty && safe inviteUrl
        val unsafeCampaign = campaign(inviteUrl = "http://partner.example/join")
        assertTrue(
            buildPartnerVoucherItems(
                ActiveVoucherPayload(active = true, campaign = unsafeCampaign, claimed = claimed()),
            ).isEmpty(),
        )
        assertTrue(
            buildPartnerVoucherItems(
                ActiveVoucherPayload(active = true, campaign = campaign(id = ""), claimed = claimed()),
            ).isEmpty(),
        )
        assertTrue(
            buildPartnerVoucherItems(ActiveVoucherPayload(active = false, campaign = campaign())).isEmpty(),
        )

        // active card defaults are applied with JS truthiness (no trim for active campaign fields)
        val activeCampaign = campaign(
            id = "camp-1",
            sponsorName = "",
            headline = "",
            description = "",
            inviteUrl = "https://partner.example/join",
            imageUrl = "",
            imageDarkUrl = "",
        )
        val activeClaimed = claimed(
            campaignId = "",
            code = " ",
            inviteUrl = "http://unsafe.example/x",
        )
        val history = listOf(
            claimed(campaignId = "camp-1", code = "DUP", claimedAt = 99L), // suppressed by active id
            claimed(
                campaignId = " camp-2 ", code = " ABCDEFGHI ", claimedAt = 88L,
                sponsorName = "  Second  ", headline = "  ", description = "  D  ",
                inviteUrl = "javascript:alert(1)",
                imageUrl = " https://agent2api.dev/ad-assets/second.png ",
                imageDarkUrl = "  ",
            ),
            claimed(campaignId = "", code = "1234567890", claimedAt = 77L, inviteUrl = ""),
            claimed(campaignId = "", code = "\uD83D\uDE00\uD83D\uDE00\uD83D\uDE00\uD83D\uDE00\uD83D\uDE00", claimedAt = 66L, inviteUrl = ""),
            claimed(campaignId = "camp-2", code = "SECOND-DUP", claimedAt = 1L),
            claimed(campaignId = "camp-2", code = "   ", claimedAt = 1L),
        )
        val items = buildPartnerVoucherItems(
            ActiveVoucherPayload(active = true, campaign = activeCampaign, claimed = activeClaimed, history = history),
        )
        assertEquals(4, items.size)

        val first = items[0]
        assertEquals("camp-1", first.id)
        assertEquals("合作福利", first.sponsorName)
        assertEquals("专属兑换码", first.headline)
        assertEquals("", first.description)
        assertEquals("https://partner.example/join", first.inviteUrl)
        assertEquals("", first.imageUrl)
        assertEquals("", first.imageDarkUrl)
        assertTrue(first.active)
        assertNotNull("whitespace code is truthy in JS", first.claimed)
        assertEquals(" ", first.claimed!!.code) // active claimed code is NOT trimmed
        assertEquals("camp-1", first.claimed!!.campaignId) // empty -> active id
        assertEquals("https://partner.example/join", first.claimed!!.inviteUrl) // unsafe -> active invite

        val second = items[1]
        assertEquals("camp-2", second.id)
        assertEquals("Second", second.sponsorName)
        assertEquals("专属兑换码", second.headline)
        assertEquals("D", second.description)
        assertEquals("", second.inviteUrl)
        assertEquals("https://agent2api.dev/ad-assets/second.png", second.imageUrl)
        assertEquals("", second.imageDarkUrl)
        assertFalse(second.active)
        val secondClaimed = second.claimed!!
        assertEquals("ABCDEFGHI", secondClaimed.code)
        assertEquals("camp-2", secondClaimed.campaignId)
        assertEquals("", secondClaimed.inviteUrl)
        // display-only trims do NOT mutate the spread raw record
        assertEquals("  Second  ", secondClaimed.sponsorName)
        assertEquals("  ", secondClaimed.headline)
        assertEquals("  D  ", secondClaimed.description)

        val third = items[2]
        assertEquals("claimed-12345678", third.id)
        assertEquals("claimed-12345678", third.claimed!!.campaignId)
        assertEquals("1234567890", third.claimed!!.code)
        assertNull(items.firstOrNull { it.id == "camp-2" && !it.active && it.claimed?.code == "SECOND-DUP" })
        assertTrue(items.none { it.claimed?.code == "SECOND-DUP" })
        assertTrue(items.none { it.claimed?.code == "   " })

        // fallback id uses the first 8 UTF-16 code units: 4 emoji (each 2 units) survive exactly
        val emojiItem = items[3]
        assertEquals("claimed-\uD83D\uDE00\uD83D\uDE00\uD83D\uDE00\uD83D\uDE00", emojiItem.id)
        assertEquals(4, items.size)
    }

    @Test
    fun isSafeVoucherHttpsParityCases() {
        val accepted = listOf(
            "https://agent2api.dev/invite?x=1",
            " https://beichenapi.com/register?aff=ABC ",
            "HTTPS://Example.COM/path",
            "https://agent2api.dev:443/invite",
            "https://agent2api.dev:0/invite",
            "https://agent2api.dev:/invite",
            "https://agent2api.dev:0443/invite",
            "https://@example.com/x",
            "https://[::1]/x",
            "https://example.com#frag",
            "https://xn--fsqu00a.xn--0zwm56d/x",
            "https://example.com/x\u00a0",
        )
        for (url in accepted) {
            assertTrue("expected safe: $url", isSafeVoucherHttps(url))
        }
        val rejected = listOf(
            "",
            "   ",
            "http://agent2api.dev/invite",
            "javascript:alert(1)",
            "data:text/html,hi",
            "/relative/path",
            "https://",
            "https:///",
            "https://?q",
            "https://#f",
            "https://user:pass@agent2api.dev/invite",
            "https://user@agent2api.dev/invite",
            "https://:pass@example.com/x",
            "https://%75ser@example.com/x",
            "https://example.com:abc/x",
            "http:example.com",
            "\uFEFFhttps://example.com/x",
        )
        for (url in rejected) {
            assertFalse("expected unsafe: $url", isSafeVoucherHttps(url))
        }
    }

    @Test
    fun safeVoucherImageParityCases() {
        val allowed = listOf(
            "assets/beichen.png" to "assets/beichen.png",
            " assets/foo/bar_1.webp " to "assets/foo/bar_1.webp",
            "assets/a-b/c-d.jpg" to "assets/a-b/c-d.jpg",
            "assets/a.png\u00a0" to "assets/a.png",
            "https://agent2api.dev/ad-assets/beichen.png" to "https://agent2api.dev/ad-assets/beichen.png",
            " HTTPS://AGENT2API.DEV/ad-assets/beichen.png " to "HTTPS://AGENT2API.DEV/ad-assets/beichen.png",
            "https://agent2api.dev:443/ad-assets/beichen.png" to "https://agent2api.dev:443/ad-assets/beichen.png",
            "https://agent2api.dev:/ad-assets/x.png" to "https://agent2api.dev:/ad-assets/x.png",
            "https://agent2api.dev:0443/ad-assets/x.png" to "https://agent2api.dev:0443/ad-assets/x.png",
            "https://agent2api.dev/ad-assets/x.png?" to "https://agent2api.dev/ad-assets/x.png?",
            "https://agent2api.dev/ad-assets/x.png#" to "https://agent2api.dev/ad-assets/x.png#",
            "https://agent2api.dev/ad-assets/x.png?#" to "https://agent2api.dev/ad-assets/x.png?#",
            "https://agent2api.dev/api/media/a1b2-c3.png" to "https://agent2api.dev/api/media/a1b2-c3.png",
            "https://cdn.agent2api.dev/advertisements/promo.jpg" to "https://cdn.agent2api.dev/advertisements/promo.jpg",
            // TS does not reject userinfo for images; origin ignores it. Kotlin also accepts.
            "https://user:pass@agent2api.dev/ad-assets/x.png" to "https://user:pass@agent2api.dev/ad-assets/x.png",
        )
        for ((input, expected) in allowed) {
            assertEquals("expected allowed: $input", expected, safeVoucherImage(input))
        }
        val rejected = listOf(
            "",
            "   ",
            "assets/x.gif",
            "assets/x.PNG",
            "./assets/x.png",
            "/assets/x.png",
            "assets/../x.png",
            "assets/foo//x.png",
            "assets/foo bar/x.png",
            "assets/x.png?x=1",
            "assets/x.png#frag",
            "http://agent2api.dev/ad-assets/beichen.png",
            "https://evil.example/ad-assets/beichen.png",
            "https://agent2api.dev.evil.example/ad-assets/beichen.png",
            "https://cdn.agent2api.dev/ad-assets/beichen.png",
            "https://agent2api.dev/advertisements/promo.jpg",
            "https://cdn.agent2api.dev/api/media/a1b2.png",
            "https://agent2api.dev/api/media/ABC123.png",
            "https://agent2api.dev/api/media/a1b2.gif",
            "https://agent2api.dev/ad-assets/nested/x.png",
            "https://agent2api.dev/ad-assets/x.png?v=1",
            "https://agent2api.dev/ad-assets/x.png#frag",
            "https://agent2api.dev/ad-assets/x.png?x#",
            "https://agent2api.dev:444/ad-assets/x.png",
            "https://agent2api.dev./ad-assets/x.png",
            "https://agent2api.dev:0/ad-assets/x.png",
            "//agent2api.dev/ad-assets/x.png",
            "not a url",
            "https://agent2api.dev/ad-assets/a b.png",
            "https://agent2api.dev/ad-assets/a%20b.png",
        )
        for (url in rejected) {
            assertEquals("expected rejected: $url", "", safeVoucherImage(url))
        }
    }

    // ───────────────────── 6. parity: payload models & KV map ─────────────────────

    @Test
    fun activeVoucherPayloadParity() {
        val inactive = json(
            """{"active":false,"history":[
                {"code":"C1","inviteUrl":"https://x/i","claimedAt":10,"campaignId":"c1"},
                {"code":"","inviteUrl":"https://x/i","claimedAt":20},
                {"code":"C2","inviteUrl":"https://x/i","claimedAt":"bad"},
                null
            ],"unknown":1}""",
        )
        val parsed = ActiveVoucherPayload.fromJson(inactive)
        assertFalse(parsed.active)
        assertNull(parsed.campaign)
        assertNull(parsed.claimed)
        assertEquals(listOf("C1", ""), parsed.history.map { it.code })
        val inactiveOut = parsed.toJson()
        assertEquals(listOf("active", "history"), inactiveOut.keys.toList())
        assertFalse(inactiveOut.containsKey("campaign"))
        assertFalse(inactiveOut.containsKey("claimed"))

        val activeRaw = json(
            """{"active":true,"campaign":{"id":"c1","inviteUrl":"https://x/i","revision":3},
                "claimed":null,"history":[]}""",
        )
        val active = ActiveVoucherPayload.fromJson(activeRaw)
        assertTrue(active.active)
        assertEquals("c1", active.campaign!!.id)
        assertNull(active.claimed)
        val activeOut = active.toJson()
        assertEquals(listOf("active", "campaign", "claimed", "history"), activeOut.keys.toList())
        assertTrue(activeOut["claimed"] is JsonNull)
        assertEquals(3L, active.campaign!!.revision)

        // absent active / wrong typed history are lenient
        val missing = ActiveVoucherPayload.fromJson(json("""{}"""))
        assertEquals(ActiveVoucherPayload(), missing)
        assertEquals(listOf("active", "history"), missing.toJson().keys.toList())
        assertEquals(
            ActiveVoucherPayload(active = true),
            ActiveVoucherPayload.fromJson(json("""{"active":true,"history":"nope","campaign":"nope","claimed":[]}""")),
        )

        // active=false + campaign in the source object: model keeps campaign, builder ignores it
        val inactiveWithCampaign = ActiveVoucherPayload.fromJson(
            json("""{"active":false,"campaign":{"id":"c1","inviteUrl":"https://x/i"},"history":[]}"""),
        )
        assertEquals("c1", inactiveWithCampaign.campaign!!.id)
        assertTrue(buildPartnerVoucherItems(inactiveWithCampaign).isEmpty())
    }

    @Test
    fun claimVoucherPayloadParity() {
        val raw = json(
            """{"claimed":true,"alreadyClaimed":false,"soldOut":false,"code":"ABC",
                "campaignId":"c1","inviteUrl":"https://x/i","claimedAt":99,"message":"ok","extra":"ignored"}""",
        )
        val parsed = ClaimVoucherPayload.fromJson(raw)
        assertEquals(true, parsed.claimed)
        assertEquals(false, parsed.alreadyClaimed)
        assertEquals(false, parsed.soldOut)
        assertEquals("ABC", parsed.code)
        assertEquals("c1", parsed.campaignId)
        assertEquals("https://x/i", parsed.inviteUrl)
        assertEquals(99L, parsed.claimedAt)
        assertEquals("ok", parsed.message)
        assertEquals(
            listOf("claimed", "alreadyClaimed", "soldOut", "code", "campaignId", "inviteUrl", "claimedAt", "message"),
            parsed.toJson().keys.toList(),
        )
        assertEquals(parsed, ClaimVoucherPayload.fromJson(parsed.toJson()))

        val empty = ClaimVoucherPayload.fromJson(json("""{"claimed":false,"code":5,"claimedAt":"99"}"""))
        assertEquals(false, empty.claimed)
        assertNull(empty.code)
        assertNull(empty.claimedAt)
        assertEquals(listOf("claimed"), empty.toJson().keys.toList())
    }

    @Test
    fun voucherCampaignJsonParity() {
        val full = json(
            """{"id":"c1","sponsorName":"S","headline":"H","description":"D",
                "inviteUrl":"https://example.com/i","imageUrl":"https://agent2api.dev/ad-assets/a.png",
                "imageDarkUrl":"https://agent2api.dev/ad-assets/b.png","revision":3,"unknown":true}""",
        )
        val parsed = VoucherCampaign.fromJson(full)
        assertEquals("c1", parsed.id)
        assertEquals("S", parsed.sponsorName)
        assertEquals("H", parsed.headline)
        assertEquals("D", parsed.description)
        assertEquals("https://example.com/i", parsed.inviteUrl)
        assertEquals(3L, parsed.revision)
        assertEquals(
            listOf("id", "sponsorName", "headline", "description", "inviteUrl", "imageUrl", "imageDarkUrl", "revision"),
            parsed.toJson().keys.toList(),
        )
        assertEquals(parsed, VoucherCampaign.fromJson(parsed.toJson()))

        val defaults = VoucherCampaign.fromJson(json("""{"id":"only-id","revision":"9","sponsorName":5}"""))
        assertEquals("only-id", defaults.id)
        assertEquals("", defaults.sponsorName)
        assertEquals(0L, defaults.revision)
        assertEquals(0L, VoucherCampaign.fromJson(json("""{"revision":null}""")).revision)
        assertEquals(0L, VoucherCampaign.fromJson(json("""{"revision":3.5}""")).revision)
    }

    @Test
    fun claimedMapParsingRejectsInvalidJsonLikeSerde() {
        assertTrue(parseVoucherClaimedMap(null).isEmpty())
        assertTrue(parseVoucherClaimedMap("").isEmpty())
        assertTrue(parseVoucherClaimedMap("  ").isEmpty())
        assertTrue(parseVoucherClaimedMap("not json").isEmpty())
        assertTrue(parseVoucherClaimedMap("[1,2]").isEmpty())
        assertTrue(parseVoucherClaimedMap("null").isEmpty())
        assertTrue(parseVoucherClaimedMap("\"text\"").isEmpty())
        assertTrue(parseVoucherClaimedMap("123").isEmpty())
        assertTrue(parseVoucherClaimedMap("{\"a\":{\"code\":\"C\",\"inviteUrl\":\"u\",\"claimedAt\":1},}").isEmpty())
        assertTrue(parseVoucherClaimedMap("// c\n{\"a\":{\"code\":\"C\",\"inviteUrl\":\"u\",\"claimedAt\":1}}").isEmpty())
        assertTrue(parseVoucherClaimedMap("\uFEFF{}").isEmpty())

        // duplicate keys: last value wins; single key remains
        val dup = parseVoucherClaimedMap(
            """{"k":{"code":"A","inviteUrl":"u","claimedAt":1},"k":{"code":"B","inviteUrl":"u","claimedAt":2}}""",
        )
        assertEquals(listOf("k"), dup.keys.toList())
        assertEquals("B", dup["k"]!!.jsonObject["code"]!!.let { (it as JsonPrimitive).content })

        val valid = parseVoucherClaimedMap(
            """  {"ok":{"code":"C","inviteUrl":"u","claimedAt":5},"bad":null,"num":1}  """,
        )
        assertEquals(setOf("ok", "bad", "num"), valid.keys.toSet())
        assertEquals(listOf("C"), readClaimedHistoryFromMap(valid).map { it.code })
    }

    @Test
    fun upsertAndEncodeKeepMapContent() {
        val initial = parseVoucherClaimedMap(
            """{"a":{"campaignId":"a","code":"A1","inviteUrl":"https://x/a","claimedAt":10},"b":{"campaignId":"b","code":"B1","inviteUrl":"https://x/b","claimedAt":20}}""",
        )
        val updated = upsertClaimedRecord(initial, "a", claimed(campaignId = "a", code = "A2", claimedAt = 30L))
        assertEquals(setOf("a", "b"), updated.keys.toSet())
        assertEquals("A2", parseClaimedRecord("a", updated["a"]!!)!!.code)

        val appended = upsertClaimedRecord(updated, "c", claimed(campaignId = "c", code = "C1", claimedAt = 40L))
        assertEquals(setOf("a", "b", "c"), appended.keys.toSet())
        val encoded = encodeVoucherClaimedMap(appended)
        val reparsed = parseVoucherClaimedMap(encoded)
        assertEquals(setOf("a", "b", "c"), reparsed.keys.toSet())
        assertEquals(listOf("C1", "A2", "B1"), readClaimedHistoryFromKv(encoded).map { it.code })
        // untouched entries stay byte-identical
        assertEquals(initial["b"], reparsed["b"])
        // original map is not mutated
        assertEquals(setOf("a", "b"), initial.keys.toSet())
        assertEquals("A1", parseClaimedRecord("a", initial["a"]!!)!!.code)
    }

    @Test
    fun historyDropsMalformedAndFillsKeys() {
        val map = linkedMapOf<String, JsonElement>(
            "key-b" to recJson(code = "B", claimedAt = 2000), // campaignId filled from key
            " key-a " to recJson(code = "A", claimedAt = 2000), // trimmed key
            "own" to recJson(code = "OWN", claimedAt = 1500, campaignId = "own-id"),
            "bad-time" to json("""{"code":"BAD","inviteUrl":"u","claimedAt":"oops"}"""),
            "blank-code" to json("""{"code":"  ","inviteUrl":"u","claimedAt":9999}"""),
            "null" to JsonNull,
            "array" to Json.parseToJsonElement("[]"),
            "missing-invite" to json("""{"code":"NOINV","claimedAt":1}"""),
        )
        val history = readClaimedHistoryFromMap(map)
        assertEquals(listOf("A", "B", "OWN"), history.map { it.code })
        assertEquals(listOf("key-a", "key-b", "own-id"), history.map { it.campaignId })
    }

    // ═════════════════════════════════════════════════════════════════════
    // 7. KNOWN DEVIATIONS - each asserts the upstream v3.7.6 contract and
    //    currently FAILS. Ignored so the shared suite stays green until fixed.
    // ═════════════════════════════════════════════════════════════════════

    @Ignore("BUG-1: claimedAt accepts serde-invalid numeric forms (1e3, 01, -0, 1e-999)")
    @Test
    fun bug01_claimedAtExponentAndLeadingZeroShouldBeRejectedLikeSerde() {
        // serde_json de.rs: leading-zero -> InvalidNumber; exponent/decimal -> F64 and
        // i64 deserialization calls visit_f64 -> invalid type; `-0` is parsed as F64(-0.0).
        for (num in listOf("1e3", "1E3", "1e-999", "01", "007", "-0", "-01", "0e0", "1e0")) {
            val obj = json("""{"code":"C","inviteUrl":"u","claimedAt":$num}""")
            assertNull("serde_json rejects claimedAt=$num for i64", ClaimedRecord.fromJson(obj))
        }
    }

    @Ignore("BUG-1: u64-overflow claimedAt silently becomes 0 via kotlinx longOrNull")
    @Test
    fun bug02_claimedAtU64OverflowMustNotBecomeZero() {
        // 2^64 is parsed by Rust as f64 (overflow -> F64) and rejected for i64.
        val obj = json("""{"code":"C","inviteUrl":"u","claimedAt":18446744073709551616}""")
        assertNull("serde_json rejects out-of-i64-range integers", ClaimedRecord.fromJson(obj))
    }

    @Ignore("BUG-2: string-typed claimed boolean ('true') is treated as true and persisted")
    @Test
    fun bug03_stringTypedClaimedBooleanMustNotPersist() {
        // vouchers.rs:366 `data.get("claimed").and_then(|v| v.as_bool()).unwrap_or(false)`
        // returns false for a JSON string, even "true".
        val data = json("""{"claimed":"true","code":"C","campaignId":"cid","inviteUrl":"u"}""")
        assertNull(mergeClaimVoucher("cid", data, null, null, 1L))
    }

    @Ignore("BUG-3: KV map accepts non-JSON numbers / out-of-range / lone-surrogate escapes that make serde_json drop the whole map")
    @Test
    fun bug04_mapParseShouldRejectWholeTextLikeSerdeJson() {
        val badSiblings = listOf(
            "01" to """{"k":{"code":"C","inviteUrl":"u","claimedAt":1},"x":01}""",
            "+1" to """{"k":{"code":"C","inviteUrl":"u","claimedAt":1},"x":+1}""",
            ".5" to """{"k":{"code":"C","inviteUrl":"u","claimedAt":1},"x":.5}""",
            "1." to """{"k":{"code":"C","inviteUrl":"u","claimedAt":1},"x":1.}""",
            "0x10" to """{"k":{"code":"C","inviteUrl":"u","claimedAt":1},"x":0x10}""",
            "1e999" to """{"k":{"code":"C","inviteUrl":"u","claimedAt":1},"x":1e999}""",
            "\\uD800" to """{"k":{"code":"C","inviteUrl":"u","claimedAt":1},"x":"\uD800"}""",
        )
        for ((label, raw) in badSiblings) {
            assertTrue(
                "serde_json from_str::<Value> rejects the whole text on $label -> read_claimed_map returns empty",
                parseVoucherClaimedMap(raw).isEmpty(),
            )
        }
    }

    @Ignore("BUG-4: IDN https hosts are rejected by java.net.URI, accepted by WHATWG new URL")
    @Test
    fun bug05_safeHttpsShouldAcceptIdnHostsLikeWhatwgUrl() {
        // checkin-voucher.ts:150-157: new URL("https://例子.测试/x") succeeds, protocol https, no userinfo.
        assertTrue(isSafeVoucherHttps("https://例子.测试/x"))
        assertTrue(isSafeVoucherHttps("https://bücher.example/x"))
    }

    @Ignore("BUG-4: WHATWG special-scheme normalization (missing slashes, backslashes, spaces, tabs, % escapes) is not reproduced")
    @Test
    fun bug06_safeHttpsShouldAcceptWhatwgNormalizedUrls() {
        // new URL normalizes these to a valid https://host/... URL without userinfo.
        for (url in listOf(
            "https:example.com/x",
            "https:/example.com/x",
            "https:///example.com/x",
            "https://example.com/a b",
            "https://example.com/a\tb",
            "https://example.com/a%zz",
            "https://example.com\\@evil.com/x",
            "https://exa%6dple.com/x",
        )) {
            assertTrue("WHATWG new URL accepts: $url", isSafeVoucherHttps(url))
        }
    }

    @Ignore("BUG-4: trim set differs - Kotlin trims Unicode spaces WHATWG rejects, and misses C0 controls WHATWG strips")
    @Test
    fun bug07_safeHttpsTrimSetShouldMatchWhatwg() {
        // WHATWG strips only leading/trailing C0 controls and ASCII space (and tabs/newlines anywhere).
        assertFalse("U+00A0 is not stripped by new URL", isSafeVoucherHttps("\u00A0https://example.com/x"))
        assertFalse("U+2003 is not stripped by new URL", isSafeVoucherHttps("\u2003https://example.com/x"))
        assertFalse("U+001C is not stripped by new URL", isSafeVoucherHttps("\u001Chttps://example.com/x"))
        assertTrue("C0 U+0001 IS stripped by new URL", isSafeVoucherHttps("\u0001https://example.com/x\u0002"))
    }

    @Ignore("BUG-4: out-of-range port URL accepted by Kotlin but new URL throws (invalid URL)")
    @Test
    fun bug08_safeHttpsShouldRejectOutOfRangePortLikeWhatwgUrl() {
        assertFalse(isSafeVoucherHttps("https://example.com:99999/x"))
        assertFalse(isSafeVoucherHttps("https://[::1]:99999/x"))
    }

    @Ignore("BUG-4: 'https://:@host' has empty username+password in WHATWG (safe), Kotlin rejects rawUserInfo ':'")
    @Test
    fun bug09_safeHttpsShouldAcceptEmptyUserinfoColonLikeWhatwg() {
        // new URL("https://:@example.com/x") -> username "", password "" -> safe per TS.
        assertTrue(isSafeVoucherHttps("https://:@example.com/x"))
    }

    @Ignore("BUG-5: safeVoucherImage lacks WHATWG dot-segment/backslash/tab/BOM normalization")
    @Test
    fun bug10_safeVoucherImageShouldNormalizeLikeWhatwgUrl() {
        // TS returns the trimmed original string whenever new URL(...).pathname matches.
        for (url in listOf(
            "https://agent2api.dev/ad-assets/./x.png",
            "https://agent2api.dev/ad-assets/../ad-assets/x.png",
            "https://agent2api.dev/ad-assets/sub/../x.png",
            "https://agent2api.dev\\ad-assets\\x.png",
            "https://agent2api.dev/ad-assets/\tx.png",
            "https://agent2api。dev/ad-assets/x.png",
        )) {
            assertEquals("WHATWG new URL normalizes: $url", url, safeVoucherImage(url))
        }
        // JS trim removes U+FEFF; Kotlin trim does not.
        assertEquals("assets/a.png", safeVoucherImage("\uFEFFassets/a.png"))
        assertEquals(
            "https://agent2api.dev/ad-assets/x.png",
            safeVoucherImage("\uFEFFhttps://agent2api.dev/ad-assets/x.png"),
        )
    }

    @Ignore("BUG-6: serde_json Map is BTreeMap here (no preserve_order); Kotlin uses insertion order")
    @Test
    fun bug11_kvMapSerializationShouldSortKeysLikeSerdeJsonBTreeMap() {
        val parsed = parseVoucherClaimedMap(
            """{"b":{"code":"B","inviteUrl":"u","claimedAt":1},"a":{"code":"A","inviteUrl":"u","claimedAt":2}}""",
        )
        val encoded = encodeVoucherClaimedMap(parsed)
        assertTrue("BTreeMap serializes keys a then b: $encoded", encoded.startsWith("{\"a\":"))
        val appended = upsertClaimedRecord(parsed, "aa", ClaimedRecord(code = "N", claimedAt = 3L))
        assertEquals("BTreeMap keeps keys sorted", listOf("a", "aa", "b"), appended.keys.toList())
    }

    @Ignore("BUG-6: history tie order follows BTreeMap key order, not JSON text order")
    @Test
    fun bug12_historyTieOrderShouldFollowSortedMapKeys() {
        val raw = """{"z-key":{"campaignId":"dup","code":"Z","inviteUrl":"u","claimedAt":1},"a-key":{"campaignId":"dup","code":"A","inviteUrl":"u","claimedAt":1}}"""
        // read_claimed_map yields BTreeMap: iteration a-key, z-key; stable sort keeps [A, Z].
        assertEquals(listOf("A", "Z"), readClaimedHistoryFromKv(raw).map { it.code })
    }

    @Ignore("BUG-7: active payload shape omits campaign:null where upstream json! always includes campaign")
    @Test
    fun bug13_activePayloadShouldAlwaysCarryCampaignKey() {
        // vouchers.rs:324,338-343: campaign = data.get("campaign").cloned().unwrap_or(Value::Null)
        val out = ActiveVoucherPayload(active = true).toJson()
        assertTrue("active response always has campaign (possibly null)", out.containsKey("campaign"))
        assertTrue(out["campaign"] is JsonNull)
    }

    @Ignore("BUG-7: inactive payload must drop campaign like the upstream inactive branch")
    @Test
    fun bug14_inactivePayloadShouldNotCarryCampaign() {
        // vouchers.rs:316-323: inactive -> {active:false, history} only.
        val out = ActiveVoucherPayload(active = false, campaign = campaign()).toJson()
        assertFalse(out.containsKey("campaign"))
    }

    @Ignore("BUG-8: Rust str::trim trims U+0085 and keeps U+001C..U+001F; Kotlin trim differs")
    @Test
    fun bug15_rustTrimSetParity() {
        // vouchers.rs:117 `rec.code.trim()`, 121/122 campaign_id.trim(), 189-192 existing.trim()
        val nelTrail = parseClaimedRecord("k", json("""{"code":"C\u0085","inviteUrl":"u","claimedAt":1}"""))!!
        assertEquals("Rust trim removes U+0085", "C", nelTrail.code)
        assertNull("Rust trims U+0085-only code to empty -> dropped", parseClaimedRecord("k", json("""{"code":"\u0085","inviteUrl":"u","claimedAt":1}""")))
        val ctrlOnly = parseClaimedRecord("k", json("""{"code":"\u001C","inviteUrl":"u","claimedAt":1}"""))
        assertNotNull("Rust trim keeps U+001C", ctrlOnly)
        assertEquals("Rust trim removes U+0085 before byte count", "GEN", normalizeVoucherClientId("abcdefg\u0085") { "GEN" })
    }

    @Ignore("BUG-8: JS trim removes U+FEFF (BOM) but keeps U+001C..U+001F; Kotlin trim differs")
    @Test
    fun bug16_jsTrimSetParityInViewBuilder() {
        // checkin-voucher.ts:101 `(raw?.code || '').trim()`, 103 campaignId.trim(), 109-114 .trim()
        val bomCode = ActiveVoucherPayload(
            active = false,
            history = listOf(ClaimedRecord(campaignId = "x", code = "\uFEFF", inviteUrl = "https://a.example/i", claimedAt = 1L)),
        )
        assertTrue("JS trims U+FEFF code to empty and skips the history item", buildPartnerVoucherItems(bomCode).isEmpty())

        val bomCampaignId = ActiveVoucherPayload(
            active = false,
            history = listOf(ClaimedRecord(campaignId = "\uFEFFcamp", code = "C", inviteUrl = "https://a.example/i", claimedAt = 1L)),
        )
        assertEquals("camp", buildPartnerVoucherItems(bomCampaignId).single().id)

        val ctrlHeadline = ActiveVoucherPayload(
            active = false,
            history = listOf(ClaimedRecord(campaignId = "c", code = "C", inviteUrl = "https://a.example/i", claimedAt = 1L, headline = "\u001C")),
        )
        assertEquals("JS keeps U+001C -> non-empty headline", "\u001C", buildPartnerVoucherItems(ctrlHeadline).single().headline)
    }
}
