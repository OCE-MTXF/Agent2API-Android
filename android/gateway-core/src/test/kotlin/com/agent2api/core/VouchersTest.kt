package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Upstream v3.7.6 partner voucher pure behavior port.
 *
 * Covers `ui-shared/checkin-voucher.ts` (view builder, HTTPS/image allowlist, partner ids)
 * and `server/api/vouchers.rs` (record parsing, enrichment, history ordering, claim merge,
 * client id generation). Fixtures use `@` as a readable placeholder for `$`.
 */
class VouchersTest {

    private fun json(raw: String): JsonObject =
        Json.parseToJsonElement(raw.replace('@', '$')) as JsonObject

    private fun campaign(
        id: String = "beichen-default",
        sponsorName: String = "北辰 API",
        headline: String = "限时送体验额度",
        description: String = "领取后去兑换",
        inviteUrl: String = "https://beichenapi.com/register?aff=QWJJYF7PT8SY",
        imageUrl: String = "https://agent2api.dev/ad-assets/beichen.png",
        imageDarkUrl: String = "",
        revision: Long = 7L,
    ): VoucherCampaign = VoucherCampaign(
        id, sponsorName, headline, description, inviteUrl, imageUrl, imageDarkUrl, revision,
    )

    private fun claimed(
        campaignId: String = "beichen-default",
        code: String = "CODE-123",
        inviteUrl: String = "https://beichenapi.com/register?aff=QWJJYF7PT8SY",
        claimedAt: Long = 1000L,
        sponsorName: String = "北辰 API",
        headline: String = "限时送体验额度",
        description: String = "领取后去兑换",
        imageUrl: String = "https://agent2api.dev/ad-assets/beichen.png",
        imageDarkUrl: String = "",
    ): ClaimedRecord = ClaimedRecord(
        campaignId, code, inviteUrl, claimedAt, sponsorName, headline, description, imageUrl, imageDarkUrl,
    )

    // ───────────────────────────── partner id / view model ─────────────────────────────

    @Test
    fun partnerProviderIdRoundTrips() {
        assertEquals("partner:camp-1", partnerProviderId("camp-1"))
        assertTrue(isPartnerProviderId("partner:camp-1"))
        assertEquals("camp-1", extractPartnerCampaignId("partner:camp-1"))

        assertFalse(isPartnerProviderId("openai"))
        assertEquals("", extractPartnerCampaignId("openai"))
        assertTrue(isPartnerProviderId("partner:"))
        assertEquals("", extractPartnerCampaignId("partner:"))
        assertEquals("", extractPartnerCampaignId("xpartner:camp-1"))
    }

    @Test
    fun buildPartnerVoucherItemsReturnsEmptyForNullOrNoData() {
        assertTrue(buildPartnerVoucherItems(null).isEmpty())
        assertTrue(buildPartnerVoucherItems(ActiveVoucherPayload()).isEmpty())
        assertTrue(
            buildPartnerVoucherItems(ActiveVoucherPayload(active = false, campaign = campaign())).isEmpty(),
        )
    }

    @Test
    fun buildPartnerVoucherItemsUsesActiveCampaignAndRepairsClaimed() {
        val activeCampaign = campaign(
            id = "camp-1",
            sponsorName = "",
            headline = "",
            inviteUrl = "https://agent2api.dev/invite?x=1",
        )
        val activeClaimed = claimed(
            campaignId = "",
            code = " RAW-CODE ",
            inviteUrl = "http://unsafe.example/x",
        )
        val duplicateHistory = claimed(campaignId = "camp-1", code = "DUP", claimedAt = 99)
        val secondHistory = claimed(
            campaignId = "camp-2",
            code = "SECOND",
            sponsorName = "第二家",
            headline = "第二标题",
            claimedAt = 88,
        )
        val payload = ActiveVoucherPayload(
            active = true,
            campaign = activeCampaign,
            claimed = activeClaimed,
            history = listOf(duplicateHistory, secondHistory),
        )

        val items = buildPartnerVoucherItems(payload)
        assertEquals(2, items.size)
        val first = items[0]
        assertEquals("camp-1", first.id)
        assertEquals("合作福利", first.sponsorName)
        assertEquals("专属兑换码", first.headline)
        assertEquals("领取后去兑换", first.description)
        assertEquals("https://agent2api.dev/invite?x=1", first.inviteUrl)
        assertTrue(first.active)
        assertNotNull(first.claimed)
        assertEquals("camp-1", first.claimed!!.campaignId)
        assertEquals(" RAW-CODE ", first.claimed!!.code)
        assertEquals("https://agent2api.dev/invite?x=1", first.claimed!!.inviteUrl)
        assertTrue("active campaign id must suppress duplicate history", first.claimed!!.claimedAt == activeClaimed.claimedAt)

        val second = items[1]
        assertEquals("camp-2", second.id)
        assertEquals("第二家", second.sponsorName)
        assertEquals("第二标题", second.headline)
        assertFalse(second.active)
        assertEquals("SECOND", second.claimed!!.code)
    }

    @Test
    fun buildPartnerVoucherItemsSkipsActiveCardWithUnsafeCampaignLink() {
        // active=true but campaign invite is not safe HTTPS: no active card; claimed is not promoted.
        val payload = ActiveVoucherPayload(
            active = true,
            campaign = campaign(inviteUrl = "http://agent2api.dev/invite"),
            claimed = claimed(),
            history = listOf(claimed(campaignId = "camp-old", code = "OLD-CODE", claimedAt = 10)),
        )
        val items = buildPartnerVoucherItems(payload)
        assertEquals(1, items.size)
        assertEquals("camp-old", items[0].id)
        assertFalse(items[0].active)
        assertEquals("OLD-CODE", items[0].claimed!!.code)
    }

    @Test
    fun buildPartnerVoucherItemsTrimsAndSanitizesHistoryEntries() {
        val rawFirst = claimed(
            campaignId = " camp-1 ",
            code = " abcdefghi ",
            inviteUrl = "javascript:alert(1)",
            claimedAt = 300,
            sponsorName = " 北辰 ",
            headline = "   ",
            description = " 说明 ",
            imageUrl = " https://agent2api.dev/ad-assets/beichen.png ",
            imageDarkUrl = "  ",
        )
        val payload = ActiveVoucherPayload(
            active = false,
            history = listOf(
                rawFirst,
                claimed(
                    campaignId = "",
                    code = "1234567890",
                    inviteUrl = "",
                    sponsorName = "",
                    headline = "",
                    description = "",
                    imageUrl = "",
                    imageDarkUrl = "",
                ),
                claimed(campaignId = "camp-1", code = "DUPLICATE", claimedAt = 1),
                claimed(campaignId = "blank-code", code = "   ", claimedAt = 1),
                claimed(campaignId = "", code = "12345678EXTRA", claimedAt = 1),
            ),
        )

        val items = buildPartnerVoucherItems(payload)
        assertEquals(2, items.size)
        val first = items[0]
        assertEquals("camp-1", first.id)
        assertEquals("北辰", first.sponsorName)
        assertEquals("专属兑换码", first.headline)
        assertEquals("说明", first.description)
        assertEquals("", first.inviteUrl)
        assertEquals("https://agent2api.dev/ad-assets/beichen.png", first.imageUrl)
        assertEquals("", first.imageDarkUrl)
        assertFalse(first.active)
        val firstClaimed = first.claimed!!
        assertEquals("camp-1", firstClaimed.campaignId)
        assertEquals("abcdefghi", firstClaimed.code)
        assertEquals("", firstClaimed.inviteUrl)
        // TS spreads the raw record for `claimed`, so the display-only trimming does NOT
        // retroactively trim claimed metadata (sponsorName/headline retain raw values).
        assertEquals(" 北辰 ", firstClaimed.sponsorName)
        assertEquals("   ", firstClaimed.headline)
        assertEquals(" 说明 ", firstClaimed.description)

        val second = items[1]
        assertEquals("claimed-12345678", second.id)
        assertEquals("合作福利", second.sponsorName)
        assertEquals("专属兑换码", second.headline)
        assertEquals("", second.description)
        assertEquals("", second.inviteUrl)
        assertEquals("1234567890", second.claimed!!.code)
        assertEquals("claimed-12345678", second.claimed!!.campaignId)
    }

    @Test
    fun buildPartnerVoucherItemsAcceptsActiveClaimedWithWhitespaceCodeLikeTs() {
        val payload = ActiveVoucherPayload(
            active = true,
            campaign = campaign(inviteUrl = "https://agent2api.dev/invite"),
            claimed = claimed(code = " "),
        )
        val items = buildPartnerVoucherItems(payload)
        assertEquals(1, items.size)
        assertNotNull("non-empty JS string is truthy", items[0].claimed)
        assertEquals(" ", items[0].claimed!!.code)
    }

    // ───────────────────────────── URL allowlists ─────────────────────────────

    @Test
    fun isSafeVoucherHttpsAcceptsOnlyHttpsWithoutCredentials() {
        assertTrue(isSafeVoucherHttps("https://agent2api.dev/invite?x=1"))
        assertTrue(isSafeVoucherHttps(" https://beichenapi.com/register?aff=QWJJYF7PT8SY "))
        assertTrue(isSafeVoucherHttps("HTTPS://Example.COM/path"))
        assertTrue(isSafeVoucherHttps("https://agent2api.dev:443/invite"))

        assertFalse(isSafeVoucherHttps(""))
        assertFalse(isSafeVoucherHttps("   "))
        assertFalse(isSafeVoucherHttps("http://agent2api.dev/invite"))
        assertFalse(isSafeVoucherHttps("javascript:alert(1)"))
        assertFalse(isSafeVoucherHttps("data:text/html,hi"))
        assertFalse(isSafeVoucherHttps("/relative/path"))
        assertFalse(isSafeVoucherHttps("https://"))
        // Node v24 / WHATWG: new URL("https:///path") normalizes to https://path/ (valid, no credentials).
        assertTrue(isSafeVoucherHttps("https:///path"))
        assertFalse(isSafeVoucherHttps("https://user:pass@agent2api.dev/invite"))
        assertFalse(isSafeVoucherHttps("https://user@agent2api.dev/invite"))
    }

    @Test
    fun safeVoucherImageAllowsOnlyBundledAssetShapes() {
        assertEquals("assets/beichen.png", safeVoucherImage("assets/beichen.png"))
        assertEquals("assets/foo/bar_1.webp", safeVoucherImage(" assets/foo/bar_1.webp "))
        assertEquals("assets/a-b/c-d.jpg", safeVoucherImage("assets/a-b/c-d.jpg"))
        assertEquals("assets/x.jpeg", safeVoucherImage("assets/x.jpeg"))

        assertEquals("", safeVoucherImage(""))
        assertEquals("", safeVoucherImage("   "))
        assertEquals("", safeVoucherImage("./assets/x.png"))
        assertEquals("", safeVoucherImage("/assets/x.png"))
        assertEquals("", safeVoucherImage("assets/../x.png"))
        assertEquals("", safeVoucherImage("assets/foo//x.png"))
        assertEquals("", safeVoucherImage("assets/foo bar/x.png"))
        assertEquals("", safeVoucherImage("assets/x.gif"))
        assertEquals("", safeVoucherImage("assets/x.PNG"))
        assertEquals("", safeVoucherImage("assets/x.png?x=1"))
        assertEquals("", safeVoucherImage("assets/x.png#frag"))
    }

    @Test
    fun safeVoucherImageAllowsOnlyAllowlistedHttpsHostsAndPaths() {
        val allowed = listOf(
            "https://agent2api.dev/ad-assets/beichen.png",
            "https://agent2api.dev/ad-assets/a-b_1.webp",
            "https://agent2api.dev/api/media/a1b2-c3.png",
            "https://agent2api.dev/api/media/-.jpg",
            "https://cdn.agent2api.dev/advertisements/promo.jpg",
            " HTTPS://AGENT2API.DEV/ad-assets/beichen.png ",
            "https://agent2api.dev:443/ad-assets/beichen.png",
            "https://agent2api.dev/ad-assets/beichen.png?",
            "https://agent2api.dev/ad-assets/beichen.png#",
        )
        for (url in allowed) {
            assertEquals("expected allowed: $url", url.trim(), safeVoucherImage(url))
        }

        val rejected = listOf(
            "http://agent2api.dev/ad-assets/beichen.png",
            "https://evil.example/ad-assets/beichen.png",
            "https://agent2api.dev.evil.example/ad-assets/beichen.png",
            "https://cdn.agent2api.dev/ad-assets/beichen.png",
            "https://agent2api.dev/advertisements/promo.jpg",
            "https://cdn.agent2api.dev/api/media/a1b2.png",
            "https://agent2api.dev/api/media/ABC123.png",
            "https://agent2api.dev/api/media/a1b2.gif",
            "https://agent2api.dev/ad-assets/x.gif",
            "https://agent2api.dev/ad-assets/x.PNG",
            "https://agent2api.dev/ad-assets/nested/x.png",
            "https://agent2api.dev/ad-assets/x.png?v=1",
            "https://agent2api.dev/ad-assets/x.png#frag",
            "https://agent2api.dev:444/ad-assets/x.png",
            "https://agent2api.dev./ad-assets/x.png",
            "//agent2api.dev/ad-assets/x.png",
            "not a url",
        )
        for (url in rejected) {
            assertEquals("expected rejected: $url", "", safeVoucherImage(url))
        }
    }

    @Test
    fun voucherDismissStorageKeyMatchesUpstreamPrefix() {
        assertEquals("wb:voucher:dismissed:camp-1", voucherDismissStorageKey("camp-1"))
    }

    // ───────────────────────────── JSON models ─────────────────────────────

    @Test
    fun voucherCampaignJsonDefaultsAndRoundTrip() {
        val full = json(
            """{"id":"c1","sponsorName":"赞助","headline":"标题","description":"描述",
                "inviteUrl":"https://example.com/i","imageUrl":"https://agent2api.dev/ad-assets/a.png",
                "imageDarkUrl":"https://agent2api.dev/ad-assets/b.png","revision":3,"unknown":true}""",
        )
        val parsed = VoucherCampaign.fromJson(full)
        assertEquals("c1", parsed.id)
        assertEquals("赞助", parsed.sponsorName)
        assertEquals(3L, parsed.revision)

        val defaults = VoucherCampaign.fromJson(json("""{"id":"only-id","revision":"9"}"""))
        assertEquals("only-id", defaults.id)
        assertEquals("", defaults.sponsorName)
        assertEquals(0L, defaults.revision)

        val encoded = parsed.toJson()
        assertEquals(
            setOf("id", "sponsorName", "headline", "description", "inviteUrl", "imageUrl", "imageDarkUrl", "revision"),
            encoded.keys,
        )
        assertFalse(encoded.containsKey("unknown"))
        val decoded = VoucherCampaign.fromJson(encoded)
        assertEquals(parsed, decoded)
    }

    @Test
    fun claimedRecordJsonIsStrictLikeSerde() {
        val minimal = ClaimedRecord.fromJson(json("""{"code":"C","inviteUrl":"https://x/i","claimedAt":123}"""))
        assertNotNull(minimal)
        assertEquals("", minimal!!.campaignId)
        assertEquals("C", minimal.code)
        assertEquals(123L, minimal.claimedAt)
        assertEquals("", minimal.sponsorName)

        val full = json(
            """{"campaignId":"c1","code":"C","inviteUrl":"https://x/i","claimedAt":123,
                "sponsorName":"s","headline":"h","description":"d","imageUrl":"u","imageDarkUrl":"d2","extra":1}""",
        )
        val parsed = ClaimedRecord.fromJson(full)!!
        assertEquals(claimed("c1", "C", "https://x/i", 123, "s", "h", "d", "u", "d2"), parsed)
        assertEquals(parsed, ClaimedRecord.fromJson(parsed.toJson()))

        val invalid = listOf(
            """{"inviteUrl":"https://x/i","claimedAt":1}""",
            """{"code":"C","claimedAt":1}""",
            """{"code":"C","inviteUrl":"https://x/i"}""",
            """{"code":"C","inviteUrl":"https://x/i","claimedAt":"1"}""",
            """{"code":"C","inviteUrl":"https://x/i","claimedAt":1.5}""",
            """{"code":"C","inviteUrl":"https://x/i","claimedAt":1,"sponsorName":3}""",
            """{"code":"C","inviteUrl":"https://x/i","claimedAt":1,"headline":null}""",
            """{"code":3,"inviteUrl":"https://x/i","claimedAt":1}""",
        )
        for (raw in invalid) {
            assertNull("expected invalid: $raw", ClaimedRecord.fromJson(json(raw)))
        }
    }

    @Test
    fun activeVoucherPayloadJsonShapesRoundTrip() {
        val inactive = json(
            """{"active":false,"history":[
                {"code":"C1","inviteUrl":"https://x/i","claimedAt":10,"campaignId":"c1"},
                {"code":"","inviteUrl":"https://x/i","claimedAt":20},
                {"code":"C2","inviteUrl":"https://x/i","claimedAt":"bad"},
                null
            ]}""",
        )
        val parsed = ActiveVoucherPayload.fromJson(inactive)
        assertFalse(parsed.active)
        assertNull(parsed.campaign)
        assertNull(parsed.claimed)
        // `fromJson` mirrors the TS payload shape (raw entries keep an empty code);
        // only malformed records are dropped here. The view builder drops blank codes.
        assertEquals(2, parsed.history.size)
        assertEquals("C1", parsed.history[0].code)
        assertEquals("", parsed.history[1].code)
        assertEquals(setOf("active", "history"), parsed.toJson().keys)

        val activeRaw = json(
            """{"active":true,"campaign":{"id":"c1","inviteUrl":"https://x/i"},
                "claimed":null,"history":[]}""",
        )
        val active = ActiveVoucherPayload.fromJson(activeRaw)
        assertTrue(active.active)
        assertEquals("c1", active.campaign!!.id)
        assertNull(active.claimed)
        val activeEncoded = active.toJson()
        assertEquals(setOf("active", "campaign", "claimed", "history"), activeEncoded.keys)
        assertTrue(activeEncoded["claimed"] is JsonNull)

        val missing = ActiveVoucherPayload.fromJson(json("""{}"""))
        assertEquals(ActiveVoucherPayload(), missing)
        assertEquals(setOf("active", "history"), missing.toJson().keys)
        // `history` of the wrong type / absent is treated as empty, not a parse failure.
        assertEquals(ActiveVoucherPayload(active = true), ActiveVoucherPayload.fromJson(json("""{"active":true,"history":"nope"}""")))
    }

    @Test
    fun claimVoucherPayloadRoundTripsOptionalFields() {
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
            setOf("claimed", "alreadyClaimed", "soldOut", "code", "campaignId", "inviteUrl", "claimedAt", "message"),
            parsed.toJson().keys,
        )
        assertEquals(parsed, ClaimVoucherPayload.fromJson(parsed.toJson()))

        val empty = ClaimVoucherPayload.fromJson(json("""{"claimed":false,"code":5,"claimedAt":"99"}"""))
        assertEquals(false, empty.claimed)
        assertNull(empty.code)
        assertNull(empty.claimedAt)
        assertEquals(setOf("claimed"), empty.toJson().keys)
    }

    // ───────────────────── server record parsing / enrichment / sorting ─────────────────────

    @Test
    fun enrichBackfillsLegacyClaimedRecord() {
        val legacy = json(
            """{"code":"ee0324b47f00cf52100804645e59aaff",
                "inviteUrl":"https://beichenapi.com/register?aff=QWJJYF7PT8SY","claimedAt":1766733000000}""",
        )
        val parsed = parseClaimedRecord("beichen-default", legacy)!!
        assertEquals("beichen-default", parsed.campaignId)
        assertEquals("", parsed.sponsorName)

        val camp = json(
            """{"id":"beichen-default","sponsorName":"北辰 API","headline":"限时送体验额度",
                "description":"领取后去兑换","inviteUrl":"https://beichenapi.com/register?aff=QWJJYF7PT8SY",
                "imageUrl":"https://agent2api.dev/ad-assets/beichen.png","imageDarkUrl":""}""",
        )
        val first = enrichRecordFromCampaign(parsed, VoucherCampaign.fromJson(camp))
        assertTrue(first.changed)
        assertEquals("北辰 API", first.record.sponsorName)
        assertEquals("限时送体验额度", first.record.headline)
        assertEquals("https://agent2api.dev/ad-assets/beichen.png", first.record.imageUrl)
        assertEquals("beichen-default", first.record.campaignId)
        // The original local invite URL is never overwritten by a non-empty campaign value.
        assertEquals("https://beichenapi.com/register?aff=QWJJYF7PT8SY", first.record.inviteUrl)
        val second = enrichRecordFromCampaign(first.record, VoucherCampaign.fromJson(camp))
        assertFalse(second.changed)
        assertEquals(first.record, second.record)
    }

    @Test
    fun enrichRejectsMismatchedCampaignAndDoesNotClearWithBlanks() {
        val record = claimed(
            campaignId = "beichen-default",
            code = "CODE",
            sponsorName = "旧赞助",
            headline = "旧标题",
            description = "旧说明",
            imageUrl = "old-img",
            imageDarkUrl = "old-dark",
            inviteUrl = "https://old.example/i",
        )
        val mismatch = campaign(id = "other", sponsorName = "新")
        assertFalse(enrichRecordFromCampaign(record, mismatch).changed)
        assertFalse(enrichRecordFromCampaign(record, campaign(id = "  ")).changed)
        assertFalse(
            enrichRecordFromCampaign(record, campaign(sponsorName = " ", headline = "", description = "", imageUrl = "", imageDarkUrl = "", inviteUrl = "")).changed,
        )

        val updated = enrichRecordFromCampaign(
            record,
            campaign(
                id = "beichen-default",
                sponsorName = " 新赞助 ",
                headline = "新标题",
                description = "",
                imageUrl = " new-img ",
                imageDarkUrl = "",
                inviteUrl = "https://new.example/i",
            ),
        )
        assertTrue(updated.changed)
        assertEquals("新赞助", updated.record.sponsorName)
        assertEquals("新标题", updated.record.headline)
        assertEquals("旧说明", updated.record.description)
        assertEquals("new-img", updated.record.imageUrl)
        assertEquals("old-dark", updated.record.imageDarkUrl)
        assertEquals("https://old.example/i", updated.record.inviteUrl)

        val blankInvite = record.copy(campaignId = "", inviteUrl = "")
        val filled = enrichRecordFromCampaign(blankInvite, campaign(id = "beichen-default", inviteUrl = " https://new.example/i "))
        assertTrue(filled.changed)
        assertEquals("beichen-default", filled.record.campaignId)
        assertEquals("https://new.example/i", filled.record.inviteUrl)
    }

    @Test
    fun parseClaimedRecordTrimsCodeAndFillsCampaignIdFromMapKey() {
        val parsed = parseClaimedRecord(" key-1 ", json("""{"code":"  C-1  ","inviteUrl":"https://x/i","claimedAt":42}"""))!!
        assertEquals("C-1", parsed.code)
        assertEquals("key-1", parsed.campaignId)
        assertEquals(42L, parsed.claimedAt)

        val prefilled = parseClaimedRecord("key-2", json("""{"campaignId":"own-camp","code":"C","inviteUrl":"https://x/i","claimedAt":1}"""))!!
        assertEquals("own-camp", prefilled.campaignId)

        // Rust only replaces a whitespace-only campaignId; otherwise it preserves the value.
        val whitespacePrefilled = parseClaimedRecord("key-3", json("""{"campaignId":"  own  ","code":"C","inviteUrl":"https://x/i","claimedAt":1}"""))!!
        assertEquals("  own  ", whitespacePrefilled.campaignId)

        val invalid = listOf(
            JsonNull,
            JsonPrimitive("x"),
            Json.parseToJsonElement("[]"),
            json("""{"code":"   ","inviteUrl":"https://x/i","claimedAt":1}"""),
            json("""{"code":"C","inviteUrl":"https://x/i","claimedAt":"1"}"""),
            json("""{"code":"C","claimedAt":1}"""),
        )
        for (value in invalid) {
            assertNull("expected dropped: $value", parseClaimedRecord("key", value))
        }
    }

    @Test
    fun readClaimedHistorySortsNewestFirstWithUtf8TieBreakAndDropsMalformed() {
        val map = linkedMapOf<String, kotlinx.serialization.json.JsonElement>(
            "old" to json("""{"campaignId":"old","code":"OLD","inviteUrl":"https://x/o","claimedAt":1000}"""),
            "new" to json("""{"campaignId":"new","code":"NEW","inviteUrl":"https://x/n","claimedAt":2000}"""),
            "key-b" to json("""{"campaignId":"b","code":"B","inviteUrl":"https://x/b","claimedAt":2000}"""),
            "key-a" to json("""{"campaignId":"a","code":"A","inviteUrl":"https://x/a","claimedAt":2000}"""),
            "bad" to json("""{"code":"BAD","claimedAt":"oops"}"""),
            "empty" to json("""{"code":"  ","inviteUrl":"https://x/e","claimedAt":9999}"""),
            "null" to JsonNull,
        )
        val history = readClaimedHistoryFromMap(map)
        // claimedAt desc, then campaignId UTF-8 byte order asc ("a" < "b" < "new").
        assertEquals(listOf("A", "B", "NEW", "OLD"), history.map { it.code })
        assertEquals(listOf("a", "b", "new", "old"), history.map { it.campaignId })

        // Without an explicit campaignId field the map key fills it, including before sorting.
        val keyFilled = readClaimedHistoryFromMap(
            mapOf("k-late" to json("""{"code":"LATE","inviteUrl":"https://x/l","claimedAt":50}""")),
        )
        assertEquals("k-late", keyFilled.single().campaignId)
    }

    @Test
    fun claimedMapKvParsingUpsertAndEncodingRoundTrip() {
        assertTrue(parseVoucherClaimedMap(null).isEmpty())
        assertTrue(parseVoucherClaimedMap("  ").isEmpty())
        assertTrue(parseVoucherClaimedMap("not json").isEmpty())
        assertTrue(parseVoucherClaimedMap("[1,2]").isEmpty())

        val initial = json(
            """{"a":{"campaignId":"a","code":"A1","inviteUrl":"https://x/a","claimedAt":10},
                "b":{"campaignId":"b","code":"B1","inviteUrl":"https://x/b","claimedAt":20}}""",
        )
        val updated = upsertClaimedRecord(initial, "a", claimed(campaignId = "a", code = "A2", claimedAt = 30))
        assertEquals(listOf("a", "b"), updated.keys.toList())
        assertEquals("A2", parseClaimedRecord("a", updated["a"]!!)!!.code)

        val appended = upsertClaimedRecord(updated, "c", claimed(campaignId = "c", code = "C1", claimedAt = 40))
        assertEquals(listOf("a", "b", "c"), appended.keys.toList())
        val encoded = encodeVoucherClaimedMap(appended)
        val reparsed = parseVoucherClaimedMap(encoded)
        assertEquals(listOf("a", "b", "c"), reparsed.keys.toList())
        assertEquals(listOf("C1", "A2", "B1"), readClaimedHistoryFromKv(encoded).map { it.code })
        assertEquals(listOf("C1", "A2", "B1"), readClaimedHistoryFromKv(encoded).map { it.code })
    }

    // ───────────────────────────── claim merge ─────────────────────────────

    @Test
    fun mergeFirstClaimNormalizesRecordEnrichesAndUsesNow() {
        val data = json(
            """{"claimed":true,"code":"  NEW-CODE  ","campaignId":"  camp-1  ",
                "inviteUrl":"  https://invite.example/x  ","claimedAt":123,"message":"ok"}""",
        )
        val record = mergeClaimVoucher(
            requestedCampaignId = " camp-1 ",
            data = data,
            existing = null,
            cachedCampaign = campaign(id = "camp-1", sponsorName = "赞助商", headline = "标题", description = "说明", inviteUrl = "https://campaign.example/i"),
            nowMs = 5000L,
        )!!
        assertEquals("camp-1", record.campaignId)
        assertEquals("NEW-CODE", record.code)
        assertEquals("https://invite.example/x", record.inviteUrl)
        assertEquals(5000L, record.claimedAt)
        assertEquals("赞助商", record.sponsorName)
        assertEquals("标题", record.headline)
        assertEquals("说明", record.description)
        assertEquals("https://agent2api.dev/ad-assets/beichen.png", record.imageUrl)
    }

    @Test
    fun mergeRepeatClaimKeepsFirstTimestampAndOldMetadataThenEnriches() {
        val existing = claimed(
            campaignId = "camp-1",
            code = "OLD",
            claimedAt = 1000L,
            sponsorName = "旧赞助",
            headline = "旧标题",
            description = "旧说明",
            imageUrl = "",
            imageDarkUrl = "",
            inviteUrl = "https://old.example/i",
        )
        val data = json(
            """{"claimed":true,"code":" NEW ","campaignId":"camp-1","inviteUrl":"",
                "claimedAt":9999}""",
        )
        val record = mergeClaimVoucher(
            requestedCampaignId = "ignored",
            data = data,
            existing = existing,
            cachedCampaign = campaign(
                id = "camp-1",
                sponsorName = "新赞助",
                headline = "",
                description = "",
                imageUrl = "https://agent2api.dev/ad-assets/new.png",
                inviteUrl = "https://campaign.example/i",
                imageDarkUrl = "",
            ),
            nowMs = 5000L,
        )!!
        assertEquals(1000L, record.claimedAt)
        assertEquals("NEW", record.code)
        assertEquals("camp-1", record.campaignId)
        // Upstream builds the new record from website's inviteUrl (trimmed), not existing;
        // empty record invite is then filled from the matching campaign.
        assertEquals("https://campaign.example/i", record.inviteUrl)
        assertEquals("新赞助", record.sponsorName)
        assertEquals("旧标题", record.headline)
        assertEquals("旧说明", record.description)
        assertEquals("https://agent2api.dev/ad-assets/new.png", record.imageUrl)
    }

    @Test
    fun mergeClaimWithoutCachedCampaignUsesExistingAndDataOnly() {
        val existing = claimed(campaignId = "camp-x", code = "OLD", claimedAt = 0L, sponsorName = "旧赞助", headline = "旧标题", imageUrl = "old")
        val data = json(
            """{"claimed":true,"code":"NEW","campaignId":"camp-x","inviteUrl":"https://new.example/i"}""",
        )
        val record = mergeClaimVoucher("ignored", data, existing, null, 7000L)!!
        assertEquals(7000L, record.claimedAt)
        assertEquals("OLD".replace("OLD", "NEW"), record.code)
        assertEquals("https://new.example/i", record.inviteUrl)
        assertEquals("旧赞助", record.sponsorName)
        assertEquals("旧标题", record.headline)
        assertEquals("old", record.imageUrl)
    }

    @Test
    fun mergeClaimFallsBackToRequestedCampaignIdAndRejectsIncompleteClaims() {
        val data = json("""{"claimed":true,"code":"C","inviteUrl":"https://x/i"}""")
        val record = mergeClaimVoucher(" req-camp ", data, null, null, 100L)!!
        assertEquals("req-camp", record.campaignId)
        assertEquals("C", record.code)
        assertEquals(100L, record.claimedAt)

        // Non-string campaignId is ignored by serde/as_str, falling back to the request value.
        val numericCid = json("""{"claimed":true,"code":"C","campaignId":123,"inviteUrl":""}""")
        assertEquals("req-camp", mergeClaimVoucher(" req-camp ", numericCid, null, null, 100L)!!.campaignId)

        assertNull(mergeClaimVoucher("req", json("""{"claimed":false,"code":"C"}"""), null, null, 1L))
        assertNull(mergeClaimVoucher("req", json("""{"code":"C"}"""), null, null, 1L))
        assertNull(mergeClaimVoucher("req", json("""{"claimed":true,"code":"   "}"""), null, null, 1L))
        assertNull(mergeClaimVoucher("  ", json("""{"claimed":true,"code":"C","campaignId":""}"""), null, null, 1L))
    }

    // ───────────────────────────── client id ─────────────────────────────

    @Test
    fun formatAndGenerateVoucherClientId() {
        val bytes = ByteArray(16) { it.toByte() }
        assertEquals("a2a-000102030405060708090a0b0c0d0e0f", formatVoucherClientId(bytes))
        assertEquals("a2a-000102030405060708090a0b0c0d0e0f", generateVoucherClientId({ bytes }, { 999L }))

        val fallback = "a2a-08070605040302010000000000000000"
        assertEquals(fallback, fallbackVoucherClientId(0x0102030405060708L))
        assertEquals(
            "fallback must be used when random source throws",
            fallback,
            generateVoucherClientId({ error("rng unavailable") }, { 0x0102030405060708L }),
        )
        assertEquals(
            "fallback must be used when random source returns wrong size",
            fallback,
            generateVoucherClientId({ ByteArray(8) }, { 0x0102030405060708L }),
        )

        val generated = generateVoucherClientId()
        assertTrue(Regex("""a2a-[0-9a-f]{32}""").matches(generated))
        assertTrue(Regex("""a2a-[0-9a-f]{32}""").matches(generateVoucherClientId()))
    }

    @Test
    fun normalizeVoucherClientIdReusesTrimmedIdsOfAtLeastEightUtf8Bytes() {
        assertEquals("abcdefgh", normalizeVoucherClientId("  abcdefgh  ") { error("must reuse") })
        // Rust measures UTF-8 bytes: four CJK chars are 12 bytes, so reuse them.
        assertEquals("签到中心", normalizeVoucherClientId(" 签到中心 ") { error("must reuse") })
        assertEquals("a2a-000102030405060708090a0b0c0d0e0f",
            normalizeVoucherClientId("  short ") { "a2a-000102030405060708090a0b0c0d0e0f" })
        assertEquals("a2a-000102030405060708090a0b0c0d0e0f",
            normalizeVoucherClientId(null) { "a2a-000102030405060708090a0b0c0d0e0f" })
        assertEquals("a2a-000102030405060708090a0b0c0d0e0f",
            normalizeVoucherClientId("   ") { "a2a-000102030405060708090a0b0c0d0e0f" })
    }
}
