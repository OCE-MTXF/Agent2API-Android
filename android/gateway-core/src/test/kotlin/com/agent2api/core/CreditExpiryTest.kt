package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-logic parity tests for [CreditExpiry], derived from upstream v3.7.6
 * `desktop-tauri/src-tauri/server/src/server/core/credit_expiry.rs`.
 *
 * Upstream `credit_expiry.rs` itself contains no inline `#[cfg(test)]` block; its behaviours are
 * exercised through DB-backed tests in `credit_snapshots.rs`. These tests pin the same rules
 * with injected timestamps and JSON fixtures only: no SQLite, no clock, no network.
 */
class CreditExpiryTest {

    // ---------- constants ----------

    @Test
    fun constantsMatchUpstreamValues() {
        assertEquals(1e-6, CreditExpiry.EPSILON, 0.0)
        assertEquals(3_600_000L, CreditExpiry.SETTLE_LAG_MS)
        assertEquals(1_800_000L, CreditExpiry.MIDNIGHT_SETTLE_MS)
        assertEquals(300_000L, CreditExpiry.CLOCK_SKEW_MS)
        assertEquals(604_800_000L, CreditExpiry.TRACK_HORIZON_MS)
        assertEquals(32, CreditExpiry.MAX_SEEN_EVENTS)
        assertEquals("expiry_split_v1", CreditExpiry.META_MIGRATION_KEY)
        assertEquals(60L * 60 * 1000, CreditExpiry.SETTLE_LAG_MS)
        assertEquals(30L * 60 * 1000, CreditExpiry.MIDNIGHT_SETTLE_MS)
        assertEquals(5L * 60 * 1000, CreditExpiry.CLOCK_SKEW_MS)
        assertEquals(7L * 86_400_000, CreditExpiry.TRACK_HORIZON_MS)
    }

    // ---------- parse_ts_ms ----------

    @Test
    fun parseTsMsSecondsMillisecondsAndInvalid() {
        val u = obj(
            """{"sec":1700000000,"ms":1700000000000,"frac":1700000000.9,"belowEdge":9999999999,"edge":10000000000,"zero":0,"neg":-5,"str":"1700000000","bool":true,"null":null}"""
        )
        assertEquals(1_700_000_000_000L, CreditExpiry.parseTsMs(u["sec"]))
        assertEquals(1_700_000_000_000L, CreditExpiry.parseTsMs(u["ms"]))
        // fractional seconds are truncated to whole seconds before the *1000 scaling
        assertEquals(1_700_000_000_000L, CreditExpiry.parseTsMs(u["frac"]))
        assertEquals(9_999_999_999_000L, CreditExpiry.parseTsMs(u["belowEdge"]))
        // exactly 1e10 is already milliseconds and passes through
        assertEquals(10_000_000_000L, CreditExpiry.parseTsMs(u["edge"]))
        assertNull(CreditExpiry.parseTsMs(u["zero"]))
        assertNull(CreditExpiry.parseTsMs(u["neg"]))
        assertNull(CreditExpiry.parseTsMs(u["str"]))
        assertNull(CreditExpiry.parseTsMs(u["bool"]))
        assertNull(CreditExpiry.parseTsMs(u["null"]))
        assertNull(CreditExpiry.parseTsMs(null))
    }

    // ---------- extract_expiry_ledger_events ----------

    @Test
    fun extractExpiryLedgerEventsRecognisesChineseAndEnglishNames() {
        val usage = obj(
            """
            {"credits":[
              {"name":"积分过期","amount":-200,"at":1700000000},
              {"name":" Credits Expired ","amount":-12.5,"at":1700000000000},
              {"name":"积分到期","amount":-1,"at":1700003600},
              {"name":"EXPIRATION","amount":-2,"at":1700000000000},
              {"name":"使用扣费","amount":-30,"at":1700000000000},
              {"name":"过期","amount":-0.0000005,"at":1700000000000},
              {"name":"过期","amount":-0.000002,"at":1700000000000},
              {"name":"过期","amount":-10},
              {"name":"过期","amount":-10,"at":0},
              {"name":"过期","amount":"-10","at":1700000000000},
              {"name":"过期","amount":10,"at":1700000000000},
              "junk", 5, null
            ]}
            """
        )
        val events = CreditExpiry.extractExpiryLedgerEvents(usage)
        assertEquals(
            listOf(
                ExpiryLedgerEvent("1700000000000:200.0000:积分过期", 1_700_000_000_000L, 200.0),
                ExpiryLedgerEvent("1700000000000:12.5000:Credits Expired", 1_700_000_000_000L, 12.5),
                ExpiryLedgerEvent("1700003600000:1.0000:积分到期", 1_700_003_600_000L, 1.0),
                ExpiryLedgerEvent("1700000000000:2.0000:EXPIRATION", 1_700_000_000_000L, 2.0),
                // -0.0000005 is filtered by `amount < -EPSILON`; -0.000002 passes but its 4-decimal
                // key rounds to 0.0000 (upstream quirk) while the credited amount stays 0.000002
                ExpiryLedgerEvent("1700000000000:0.0000:过期", 1_700_000_000_000L, 0.000002),
            ),
            events,
        )
    }

    @Test
    fun extractExpiryLedgerEventsToleratesMissingOrMalformedUsage() {
        assertTrue(CreditExpiry.extractExpiryLedgerEvents(null).isEmpty())
        assertTrue(CreditExpiry.extractExpiryLedgerEvents(JsonNull).isEmpty())
        assertTrue(CreditExpiry.extractExpiryLedgerEvents(obj("""{"credits":"none"}""")).isEmpty())
        assertTrue(CreditExpiry.extractExpiryLedgerEvents(obj("""{"credits":{}}""")).isEmpty())
        assertTrue(CreditExpiry.extractExpiryLedgerEvents(obj("""{}""")).isEmpty())
    }

    // ---------- extract_expiring_packs ----------

    @Test
    fun extractExpiringPacksCreditsFieldsAndKey() {
        val usage = obj(
            """
            {"credits":[
              {"name":"  Pack A  ","expireAt":${NOW + DAY},"remain":100,"used":20,"total":150,"grantAt":${NOW - DAY}},
              {"name":"Pack B","expiresAt":${(NOW + 2 * DAY) / 1000},"remain":40.5},
              {"name":"BadFirst","expireAt":0,"expiresAt":${NOW + DAY},"remain":5},
              {"name":"MissingRemain","expireAt":${NOW + DAY},"used":1},
              {"name":"StringRemain","expireAt":${NOW + DAY},"remain":"5"},
              {"name":"MissingExpiry","remain":5},
              "junk", 7, null
            ]}
            """
        )
        val packs = CreditExpiry.extractExpiringPacks(usage)
        assertEquals(2, packs.size)
        assertEquals(
            TrackedPack("c:${NOW + DAY}:${NOW - DAY}:150.00:Pack A", NOW + DAY, 100.0, 20.0),
            packs[0],
        )
        // expiresAt seconds are converted to ms; grantAt / total default to 0 / 0.00
        assertEquals(
            TrackedPack("c:${NOW + 2 * DAY}:0:0.00:Pack B", NOW + 2 * DAY, 40.5, null),
            packs[1],
        )
    }

    @Test
    fun extractExpiringPacksSkipsRecordRowsByJsTruthiness() {
        val usage = obj(
            """
            {"credits":[
              {"name":"skip-true","record":true,"expireAt":${NOW + DAY},"remain":10},
              {"name":"skip-one","record":1,"expireAt":${NOW + DAY},"remain":10},
              {"name":"skip-text","record":"x","expireAt":${NOW + DAY},"remain":10},
              {"name":"skip-obj","record":{},"expireAt":${NOW + DAY},"remain":10},
              {"name":"skip-arr","record":[],"expireAt":${NOW + DAY},"remain":10},
              {"name":"keep-false","record":false,"expireAt":${NOW + DAY},"remain":10},
              {"name":"keep-zero","record":0,"expireAt":${NOW + DAY},"remain":10},
              {"name":"keep-empty","record":"","expireAt":${NOW + DAY},"remain":10},
              {"name":"keep-null","record":null,"expireAt":${NOW + DAY},"remain":10}
            ]}
            """
        )
        val names = CreditExpiry.extractExpiringPacks(usage).map { it.key.substringAfterLast(':') }
        assertEquals(listOf("keep-false", "keep-zero", "keep-empty", "keep-null"), names)
    }

    @Test
    fun extractExpiringPacksQuotaSourcesOnlyPositiveAmounts() {
        val usage = obj(
            """
            {"quotaSources":[
              {"id":" q1 ","expiresAt":${NOW + DAY},"expiresAmount":50},
              {"id":"q2","expireAt":${NOW + 2 * DAY},"expiresAmount":12},
              {"id":"q2b","expireAt":${NOW + 2 * DAY},"expiresAmount":0},
              {"id":"q2c","expiresAt":${NOW + 2 * DAY},"expiresAmount":0.0000005},
              {"id":"q3","expiresAt":${NOW + 2 * DAY},"expiresAmount":"50"},
              {"id":"q4","expiresAt":${NOW + 2 * DAY},"expiresAmount":7,"expireAt":0},
              {"expiresAmount":9},
              {"id":"q5","expiresAt":0,"expireAt":${NOW + 3 * DAY},"expiresAmount":9},
              "junk", null
            ]}
            """
        )
        val packs = CreditExpiry.extractExpiringPacks(usage)
        assertEquals(
            listOf(
                TrackedPack("q:q1:${NOW + DAY}", NOW + DAY, 50.0, null),
                TrackedPack("q:q2:${NOW + 2 * DAY}", NOW + 2 * DAY, 12.0, null),
                TrackedPack("q:q4:${NOW + 2 * DAY}", NOW + 2 * DAY, 7.0, null),
            ),
            packs,
        )
        assertTrue(CreditExpiry.extractExpiringPacks(null).isEmpty())
        assertTrue(CreditExpiry.extractExpiringPacks(JsonNull).isEmpty())
        assertTrue(CreditExpiry.extractExpiringPacks(obj("""{"credits":{},"quotaSources":{}}""")).isEmpty())
    }

    // ---------- observe_balance_expiry: explicit expiry ----------

    @Test
    fun explicitLedgerEventCreditedInsideWindowOnly() {
        val prev = NOW - HOUR
        val base = ExpiryTrackState(lastTs = prev)
        val tracker = CreditActivityTracker()

        // strictly after prev and <= now + skew: credited; not writing keeps it pending
        val ok = observe(
            state = base,
            usage = ledgerUsage(NOW - 5 * MINUTE, -30.0),
            nowMs = NOW,
            willWriteSnapshot = false,
            tracker = tracker,
        )
        assertEquals(30.0, ok.state.pendingExpired, 0.0)
        assertEquals(0.0, ok.stamped, 0.0)
        assertEquals(NOW, ok.state.lastTs)
        assertEquals(listOf("${NOW - 5 * MINUTE}:30.0000:积分过期"), ok.state.seenEvents)
        assertEquals(ExpiryPersistAction.SAVE, ok.persistAction)

        // at == prev is not credited, but the key is still remembered
        val atPrev = observe(
            state = base,
            usage = ledgerUsage(prev),
            nowMs = NOW,
            willWriteSnapshot = false,
            tracker = tracker,
        )
        assertEquals(0.0, atPrev.state.pendingExpired, 0.0)
        assertEquals(listOf("$prev:30.0000:积分过期"), atPrev.state.seenEvents)

        // now + skew boundary accepted, one millisecond later rejected
        val upperOk = observe(
            state = base,
            usage = ledgerUsage(NOW + CreditExpiry.CLOCK_SKEW_MS),
            nowMs = NOW,
            willWriteSnapshot = false,
            tracker = tracker,
        )
        assertEquals(30.0, upperOk.state.pendingExpired, 0.0)
        val upperBad = observe(
            state = base,
            usage = ledgerUsage(NOW + CreditExpiry.CLOCK_SKEW_MS + 1),
            nowMs = NOW,
            willWriteSnapshot = false,
            tracker = tracker,
        )
        assertEquals(0.0, upperBad.state.pendingExpired, 0.0)

        // no prev_ts at all: never credited, still remembered
        val noPrev = observe(
            state = ExpiryTrackState(),
            usage = ledgerUsage(NOW - 5 * MINUTE),
            nowMs = NOW,
            willWriteSnapshot = false,
            tracker = tracker,
        )
        assertEquals(0.0, noPrev.state.pendingExpired, 0.0)
        assertEquals(listOf("${NOW - 5 * MINUTE}:30.0000:积分过期"), noPrev.state.seenEvents)
    }

    @Test
    fun previousTimestampFallsBackToLastSampleWhenStateIsFresh() {
        val r = observe(
            state = ExpiryTrackState(),
            usage = ledgerUsage(NOW - 10 * MINUTE),
            nowMs = NOW,
            lastSample = WalletSample(NOW - 20 * MINUTE, 0.0, 500.0),
            currRemaining = 500.0,
            willWriteSnapshot = false,
        )
        assertEquals(30.0, r.state.pendingExpired, 0.0)
        assertEquals(NOW, r.state.lastTs)
    }

    @Test
    fun seenLedgerEventKeysAreDeduplicated() {
        val prev = NOW - HOUR
        // event timestamp sits inside the skew window on both observations, so only the
        // seen-key dedup prevents a second credit
        val at = NOW + CreditExpiry.CLOCK_SKEW_MS
        val usage = ledgerUsage(at, -200.0)
        val first = observe(
            state = ExpiryTrackState(lastTs = prev),
            usage = usage,
            nowMs = NOW,
            willWriteSnapshot = false,
        )
        assertEquals(200.0, first.state.pendingExpired, 0.0)
        assertEquals(1, first.state.seenEvents.size)

        val second = observe(
            state = first.state,
            usage = usage,
            nowMs = NOW + 1_000,
            willWriteSnapshot = false,
        )
        assertEquals(200.0, second.state.pendingExpired, 0.0)
        assertEquals(1, second.state.seenEvents.size)
    }

    @Test
    fun seenLedgerEventKeysRetainNewest32() {
        val items = (0 until 40).joinToString(",") { i ->
            """{"name":"expire-$i","amount":${-(i + 1)},"at":${NOW - 10 * MINUTE + i}}"""
        }
        val usage = obj("""{"credits":[$items]}""")
        val r = observe(
            state = ExpiryTrackState(lastTs = NOW - HOUR),
            usage = usage,
            nowMs = NOW,
            willWriteSnapshot = false,
        )
        assertEquals(820.0, r.state.pendingExpired, 0.0)
        assertEquals(32, r.state.seenEvents.size)
        val expected = (8 until 40).map { i -> "${NOW - 10 * MINUTE + i}:${i + 1}.0000:expire-$i" }
        assertEquals(expected, r.state.seenEvents)
    }

    // ---------- observe_balance_expiry: expiring packs ----------

    @Test
    fun vanishedPackAtExpiryCountsFullRemainAndStateIsDeletedWhenEmpty() {
        val tracker = CreditActivityTracker()
        val prevUsage = obj(
            """{"credits":[{"name":"Pack A","expireAt":${NOW - 10 * MINUTE},"remain":100,"used":20,"total":150,"grantAt":${NOW - 5 * DAY}}]}"""
        )
        val first = observe(
            state = ExpiryTrackState(),
            usage = prevUsage,
            nowMs = NOW - HOUR,
            lastSample = WalletSample(NOW - 2 * HOUR, 10.0, 500.0),
            currRemaining = 500.0,
            willWriteSnapshot = false,
            tracker = tracker,
        )
        assertEquals(1, first.state.trackedPacks.size)
        assertEquals(
            "c:${NOW - 10 * MINUTE}:${NOW - 5 * DAY}:150.00:Pack A",
            first.state.trackedPacks[0].key,
        )
        assertEquals(0.0, first.state.pendingExpired, 0.0)
        assertEquals(ExpiryPersistAction.SAVE, first.persistAction)

        val second = observe(
            state = first.state,
            usage = obj("""{"credits":[]}"""),
            nowMs = NOW,
            lastSample = WalletSample(NOW - HOUR, 10.0, 500.0),
            currRemaining = 400.0,
            sameLocalDay = false,
            willWriteSnapshot = true,
            tracker = tracker,
        )
        assertEquals(100.0, second.stamped, 0.0)
        assertEquals(0.0, second.state.pendingExpired, 0.0)
        assertTrue(second.state.trackedPacks.isEmpty())
        assertEquals(NOW, second.state.lastTs)
        assertEquals(ExpiryPersistAction.DELETE, second.persistAction)
    }

    @Test
    fun packDropExplainedByUsedRiseCountsNoExpiry() {
        val packKey = "c:${NOW - 10 * MINUTE}:${NOW - 5 * DAY}:150.00:Pack A"
        val state = ExpiryTrackState(
            lastTs = NOW - HOUR,
            trackedPacks = listOf(TrackedPack(packKey, NOW - 10 * MINUTE, 100.0, 20.0)),
        )
        val usage = obj(
            """{"credits":[{"name":"Pack A","expireAt":${NOW - 10 * MINUTE},"remain":70,"used":50,"total":150,"grantAt":${NOW - 5 * DAY}}]}"""
        )
        val r = observe(
            state = state,
            usage = usage,
            nowMs = NOW,
            lastSample = WalletSample(NOW - HOUR, 10.0, 500.0),
            currRemaining = 470.0,
            willWriteSnapshot = true,
        )
        assertEquals(0.0, r.state.pendingExpired, 0.0)
        assertEquals(0.0, r.stamped, 0.0)
    }

    @Test
    fun packDropPartiallyExplainedCountsOnlyUnexplained() {
        val packKey = "c:${NOW - 10 * MINUTE}:${NOW - 5 * DAY}:150.00:Pack A"
        val state = ExpiryTrackState(
            lastTs = NOW - HOUR,
            trackedPacks = listOf(TrackedPack(packKey, NOW - 10 * MINUTE, 100.0, 20.0)),
        )
        // remain drops 100 -> 60, used rises 20 -> 40: 40 drop, 20 explained, 20 unexplained
        val usage = obj(
            """{"credits":[{"name":"Pack A","expireAt":${NOW - 10 * MINUTE},"remain":60,"used":40,"total":150,"grantAt":${NOW - 5 * DAY}}]}"""
        )
        val r = observe(
            state = state,
            usage = usage,
            nowMs = NOW,
            lastSample = WalletSample(NOW - HOUR, 10.0, 500.0),
            currRemaining = 460.0,
            willWriteSnapshot = true,
        )
        assertEquals(20.0, r.stamped, 0.0)
        assertEquals(0.0, r.state.pendingExpired, 0.0)
        assertTrue(r.state.trackedPacks.isEmpty())
        assertEquals(ExpiryPersistAction.DELETE, r.persistAction)
    }

    @Test
    fun packDropWithMissingUsedCountsWholeDrop() {
        val packKey = "c:${NOW - 10 * MINUTE}:${NOW - 5 * DAY}:150.00:Pack A"
        val state = ExpiryTrackState(
            lastTs = NOW - HOUR,
            trackedPacks = listOf(TrackedPack(packKey, NOW - 10 * MINUTE, 100.0, 20.0)),
        )
        // current pack omits `used`, so no used rise can be proven: 30 drop is all unexplained
        val usage = obj(
            """{"credits":[{"name":"Pack A","expireAt":${NOW - 10 * MINUTE},"remain":70,"total":150,"grantAt":${NOW - 5 * DAY}}]}"""
        )
        val r = observe(
            state = state,
            usage = usage,
            nowMs = NOW,
            lastSample = WalletSample(NOW - HOUR, 10.0, 500.0),
            currRemaining = 470.0,
            willWriteSnapshot = true,
        )
        assertEquals(30.0, r.stamped, 0.0)
        assertEquals(0.0, r.state.pendingExpired, 0.0)
    }

    @Test
    fun packExpiryCrossingWindowBoundaries() {
        val prev = NOW - HOUR
        val empty = obj("""{"credits":[]}""")

        // lower boundary: expireAt == prev - skew still counts; one ms earlier does not
        val lowerOk = observe(
            state = trackedState(prev - CreditExpiry.CLOCK_SKEW_MS),
            usage = empty,
            nowMs = NOW,
            willWriteSnapshot = false,
        )
        assertEquals(100.0, lowerOk.state.pendingExpired, 0.0)
        val lowerBad = observe(
            state = trackedState(prev - CreditExpiry.CLOCK_SKEW_MS - 1),
            usage = empty,
            nowMs = NOW,
            willWriteSnapshot = false,
        )
        assertEquals(0.0, lowerBad.state.pendingExpired, 0.0)

        // upper boundary: expireAt == now + skew counts; one ms later does not
        val upperOk = observe(
            state = trackedState(NOW + CreditExpiry.CLOCK_SKEW_MS),
            usage = empty,
            nowMs = NOW,
            willWriteSnapshot = false,
        )
        assertEquals(100.0, upperOk.state.pendingExpired, 0.0)
        val upperBad = observe(
            state = trackedState(NOW + CreditExpiry.CLOCK_SKEW_MS + 1),
            usage = empty,
            nowMs = NOW,
            willWriteSnapshot = false,
        )
        assertEquals(0.0, upperBad.state.pendingExpired, 0.0)

        // a tracked pack with no positive remainder is skipped even when it vanished
        val zeroRemain = observe(
            state = trackedState(NOW, remain = 0.0),
            usage = empty,
            nowMs = NOW,
            willWriteSnapshot = false,
        )
        assertEquals(0.0, zeroRemain.state.pendingExpired, 0.0)
        val tinyRemain = observe(
            state = trackedState(NOW, remain = 5e-7),
            usage = empty,
            nowMs = NOW,
            willWriteSnapshot = false,
        )
        assertEquals(0.0, tinyRemain.state.pendingExpired, 0.0)
    }

    @Test
    fun trackedPacksPrunedToRemainPositiveAndSevenDayHorizon() {
        val usage = obj(
            """
            {"credits":[
              {"name":"keep","expireAt":${NOW + DAY},"remain":50},
              {"name":"zero","expireAt":${NOW + DAY},"remain":0},
              {"name":"tiny","expireAt":${NOW + DAY},"remain":0.0000005},
              {"name":"past-edge","expireAt":${NOW - CreditExpiry.CLOCK_SKEW_MS},"remain":10},
              {"name":"past-plus-one","expireAt":${NOW - CreditExpiry.CLOCK_SKEW_MS + 1},"remain":10},
              {"name":"horizon-edge","expireAt":${NOW + CreditExpiry.TRACK_HORIZON_MS},"remain":10},
              {"name":"beyond-horizon","expireAt":${NOW + CreditExpiry.TRACK_HORIZON_MS + 1},"remain":10},
              {"name":"no-remain","expireAt":${NOW + DAY}}
            ]}
            """
        )
        val r = observe(
            state = ExpiryTrackState(lastTs = NOW - HOUR),
            usage = usage,
            nowMs = NOW,
            willWriteSnapshot = false,
        )
        assertEquals(
            listOf(
                "c:${NOW + DAY}:0:0.00:keep",
                "c:${NOW - CreditExpiry.CLOCK_SKEW_MS + 1}:0:0.00:past-plus-one",
                "c:${NOW + CreditExpiry.TRACK_HORIZON_MS}:0:0.00:horizon-edge",
            ),
            r.state.trackedPacks.map { it.key },
        )
        assertEquals(0.0, r.state.pendingExpired, 0.0)
    }

    // ---------- observe_balance_expiry: pending vs stamped ----------

    @Test
    fun pendingExpiryAccumulatesWithoutSnapshotWriteAndResetsOnWrite() {
        val tracker = CreditActivityTracker()
        val usage = ledgerUsage(NOW - 2 * HOUR + MINUTE, -30.0)
        val step1 = observe(
            state = ExpiryTrackState(lastTs = NOW - 2 * HOUR),
            usage = usage,
            nowMs = NOW - HOUR,
            lastSample = WalletSample(NOW - 2 * HOUR, 0.0, 500.0),
            currRemaining = 500.0,
            willWriteSnapshot = false,
            tracker = tracker,
        )
        assertEquals(0.0, step1.stamped, 0.0)
        assertEquals(30.0, step1.state.pendingExpired, 0.0)
        assertEquals(ExpiryPersistAction.SAVE, step1.persistAction)

        // no snapshot written: pending survives even though the balance drop is 40
        val step2 = observe(
            state = step1.state,
            usage = usage,
            nowMs = NOW,
            lastSample = WalletSample(NOW - HOUR, 0.0, 500.0),
            currRemaining = 460.0,
            willWriteSnapshot = false,
            tracker = tracker,
        )
        assertEquals(0.0, step2.stamped, 0.0)
        assertEquals(30.0, step2.state.pendingExpired, 0.0)
        assertEquals(NOW, step2.state.lastTs)

        // real write: stamped is the pending amount capped by the actual drop (10)
        val step3 = observe(
            state = step2.state,
            usage = usage,
            nowMs = NOW + 1_000,
            lastSample = WalletSample(NOW, 0.0, 460.0),
            currRemaining = 450.0,
            willWriteSnapshot = true,
            tracker = tracker,
        )
        assertEquals(10.0, step3.stamped, 0.0)
        assertEquals(0.0, step3.state.pendingExpired, 0.0)
        assertEquals(ExpiryPersistAction.SAVE, step3.persistAction)
        assertEquals(1, step3.state.seenEvents.size)
    }

    @Test
    fun stampedIsCappedByActualBalanceDrop() {
        val r = observe(
            state = ExpiryTrackState(pendingExpired = 25.0),
            usage = null,
            nowMs = NOW,
            lastSample = WalletSample(NOW - HOUR, 0.0, 500.0),
            currRemaining = 420.0,
            willWriteSnapshot = true,
        )
        assertEquals(25.0, r.stamped, 0.0)
        assertEquals(0.0, r.state.pendingExpired, 0.0)
        assertEquals(ExpiryPersistAction.DELETE, r.persistAction)
    }

    @Test
    fun dropSmallerThanPendingStampsDropAndDiscardsRest() {
        val r = observe(
            state = ExpiryTrackState(pendingExpired = 100.0),
            usage = null,
            nowMs = NOW,
            lastSample = WalletSample(NOW - HOUR, 0.0, 500.0),
            currRemaining = 460.0,
            willWriteSnapshot = true,
        )
        assertEquals(40.0, r.stamped, 0.0)
        assertEquals(0.0, r.state.pendingExpired, 0.0)
    }

    @Test
    fun noDropStampsZeroAndStillResetsPendingOnWrite() {
        val flat = observe(
            state = ExpiryTrackState(pendingExpired = 60.0),
            usage = null,
            nowMs = NOW,
            lastSample = WalletSample(NOW - HOUR, 0.0, 500.0),
            currRemaining = 500.0,
            willWriteSnapshot = true,
        )
        assertEquals(0.0, flat.stamped, 0.0)
        assertEquals(0.0, flat.state.pendingExpired, 0.0)

        val risen = observe(
            state = ExpiryTrackState(pendingExpired = 60.0),
            usage = null,
            nowMs = NOW,
            lastSample = WalletSample(NOW - HOUR, 0.0, 500.0),
            currRemaining = 520.0,
            willWriteSnapshot = true,
        )
        assertEquals(0.0, risen.stamped, 0.0)
        assertEquals(0.0, risen.state.pendingExpired, 0.0)
    }

    @Test
    fun noRecentRequestOverridesSameDayUnexplainedDrop() {
        val tracker = CreditActivityTracker()
        tracker.markRuntimeReady(NOW - 5 * HOUR)
        val r = observe(
            state = ExpiryTrackState(),
            usage = null,
            nowMs = NOW,
            lastSample = WalletSample(NOW - HOUR, 0.0, 500.0),
            currRemaining = 400.0,
            sameLocalDay = true,
            willWriteSnapshot = true,
            tracker = tracker,
        )
        assertEquals(100.0, r.stamped, 0.0)
        assertEquals(0.0, r.state.pendingExpired, 0.0)
        assertEquals(ExpiryPersistAction.NONE, r.persistAction)
    }

    @Test
    fun recentRequestInsideSettleWindowKeepsExplicitExpiry() {
        val tracker = CreditActivityTracker()
        tracker.markRuntimeReady(NOW - 5 * HOUR)
        tracker.noteRealRequest(ACCOUNT, NOW - 30 * MINUTE)
        val r = observe(
            state = ExpiryTrackState(pendingExpired = 30.0),
            usage = null,
            nowMs = NOW,
            lastSample = WalletSample(NOW - HOUR, 0.0, 500.0),
            currRemaining = 400.0,
            sameLocalDay = true,
            willWriteSnapshot = true,
            tracker = tracker,
        )
        assertEquals(30.0, r.stamped, 0.0)
    }

    @Test
    fun requestOlderThanSettleWindowStillAllowsExpiryOverride() {
        val tracker = CreditActivityTracker()
        tracker.markRuntimeReady(NOW - 5 * HOUR)
        tracker.noteRealRequest(ACCOUNT, NOW - HOUR - CreditExpiry.SETTLE_LAG_MS - 1)
        val r = observe(
            state = ExpiryTrackState(pendingExpired = 30.0),
            usage = null,
            nowMs = NOW,
            lastSample = WalletSample(NOW - HOUR, 0.0, 500.0),
            currRemaining = 400.0,
            sameLocalDay = true,
            willWriteSnapshot = true,
            tracker = tracker,
        )
        assertEquals(100.0, r.stamped, 0.0)
        assertEquals(0.0, r.state.pendingExpired, 0.0)
    }

    @Test
    fun memoryOverrideRequiresSameLocalDay() {
        val tracker = CreditActivityTracker()
        tracker.markRuntimeReady(NOW - 5 * HOUR)
        val off = observe(
            state = ExpiryTrackState(),
            usage = null,
            nowMs = NOW,
            lastSample = WalletSample(NOW - HOUR, 0.0, 500.0),
            currRemaining = 400.0,
            sameLocalDay = false,
            willWriteSnapshot = true,
            tracker = tracker,
        )
        assertEquals(0.0, off.stamped, 0.0)
        val on = observe(
            state = ExpiryTrackState(),
            usage = null,
            nowMs = NOW,
            lastSample = WalletSample(NOW - HOUR, 0.0, 500.0),
            currRemaining = 400.0,
            sameLocalDay = true,
            willWriteSnapshot = true,
            tracker = tracker,
        )
        assertEquals(100.0, on.stamped, 0.0)
    }

    @Test
    fun nullUsageSkipsExplicitBranchButStillStampsPending() {
        val state = ExpiryTrackState(
            lastTs = 5L,
            pendingExpired = 20.0,
            seenEvents = listOf("k"),
            trackedPacks = listOf(TrackedPack("p", NOW + DAY, 10.0, null)),
        )
        val r = observe(
            state = state,
            usage = null,
            nowMs = NOW,
            lastSample = WalletSample(NOW - HOUR, 0.0, 500.0),
            currRemaining = 490.0,
            willWriteSnapshot = true,
        )
        assertEquals(10.0, r.stamped, 0.0)
        assertEquals(5L, r.state.lastTs)
        assertEquals(listOf("k"), r.state.seenEvents)
        assertEquals(state.trackedPacks, r.state.trackedPacks)
        assertEquals(0.0, r.state.pendingExpired, 0.0)
        assertEquals(ExpiryPersistAction.SAVE, r.persistAction)
    }

    // ---------- in-memory activity tracker ----------

    @Test
    fun hadNoRecentRequestRequiresWholeWindowCoveredByTracker() {
        val ready = NOW - 5 * HOUR
        val fresh = CreditActivityTracker()
        assertFalse(fresh.hadNoRecentRequestInMemory(ACCOUNT, NOW - HOUR, NOW))

        val tracker = CreditActivityTracker()
        tracker.markRuntimeReady(ready)
        assertEquals(ready, tracker.readySince)
        // prev must be >= ready + SETTLE_LAG_MS = NOW - 4h
        assertFalse(tracker.hadNoRecentRequestInMemory(ACCOUNT, ready + CreditExpiry.SETTLE_LAG_MS - 1, NOW))
        assertTrue(tracker.hadNoRecentRequestInMemory(ACCOUNT, ready + CreditExpiry.SETTLE_LAG_MS, NOW))
        // now must be >= prev
        assertFalse(tracker.hadNoRecentRequestInMemory(ACCOUNT, NOW, NOW - 1))
        assertTrue(tracker.hadNoRecentRequestInMemory(ACCOUNT, NOW, NOW))
        // non-positive ready timestamps are ignored
        val zero = CreditActivityTracker()
        zero.markRuntimeReady(0)
        zero.markRuntimeReady(-5)
        assertEquals(0L, zero.readySince)
        assertFalse(zero.hadNoRecentRequestInMemory(ACCOUNT, NOW, NOW))
    }

    @Test
    fun noteRealRequestKeepsLatestNonBlankTimestamp() {
        val ready = NOW - 5 * HOUR
        val prev = NOW - HOUR
        val boundary = prev - CreditExpiry.SETTLE_LAG_MS

        val ordered = CreditActivityTracker()
        ordered.markRuntimeReady(ready)
        // an old request outside the window would allow expiry...
        ordered.noteRealRequest(ACCOUNT, boundary - 5_000)
        // ...but the newer request exactly on the boundary blocks it
        ordered.noteRealRequest(ACCOUNT, boundary)
        assertFalse(ordered.hadNoRecentRequestInMemory(ACCOUNT, prev, NOW))
        // a later call with an older timestamp must not lower the stored maximum
        ordered.noteRealRequest(ACCOUNT, boundary - 10_000)
        assertFalse(ordered.hadNoRecentRequestInMemory(ACCOUNT, prev, NOW))

        // one ms before the boundary does not block
        val older = CreditActivityTracker()
        older.markRuntimeReady(ready)
        older.noteRealRequest(ACCOUNT, boundary - 1)
        assertTrue(older.hadNoRecentRequestInMemory(ACCOUNT, prev, NOW))

        // blank ids and non-positive timestamps are ignored
        val ignored = CreditActivityTracker()
        ignored.markRuntimeReady(ready)
        ignored.noteRealRequest("   ", NOW - 10_000)
        ignored.noteRealRequest(ACCOUNT, 0)
        ignored.noteRealRequest(ACCOUNT, -1)
        assertTrue(ignored.hadNoRecentRequestInMemory(ACCOUNT, prev, NOW))

        // ids are trimmed on write; lookup uses the raw id (upstream behaviour)
        val trimmed = CreditActivityTracker()
        trimmed.markRuntimeReady(ready)
        trimmed.noteRealRequest("  acc-9  ", NOW - 10_000)
        assertFalse(trimmed.hadNoRecentRequestInMemory("acc-9", prev, NOW))
        assertTrue(trimmed.hadNoRecentRequestInMemory("  acc-9  ", prev, NOW))
    }

    // ---------- DayActiveAccounts / daily fallback ----------

    @Test
    fun dayActiveAccountsMidnightSettleWindow() {
        val dayStart = NOW
        val active = DayActiveAccounts(today = setOf("today"), yesterday = setOf("yesterday"))
        assertTrue(active.isActiveAt("today", dayStart - 1, dayStart))
        assertTrue(active.isActiveAt("today", dayStart, dayStart))
        assertTrue(active.isActiveAt("yesterday", dayStart, dayStart))
        assertTrue(active.isActiveAt("yesterday", dayStart + CreditExpiry.MIDNIGHT_SETTLE_MS, dayStart))
        assertFalse(active.isActiveAt("yesterday", dayStart + CreditExpiry.MIDNIGHT_SETTLE_MS + 1, dayStart))
        assertFalse(active.isActiveAt("yesterday", dayStart - 1, dayStart))
        assertFalse(active.isActiveAt("nobody", dayStart, dayStart))

        val defaults = DayActiveAccounts()
        assertTrue(defaults.today.isEmpty())
        assertTrue(defaults.yesterday.isEmpty())
        assertFalse(defaults.isActiveAt("x", dayStart, dayStart))

        val built = DayActiveAccounts.fromStats(
            json("""[{"accountId":"a","requests":1,"successful":1}]""").jsonArray.toList(),
            json("""[{"accountId":"b","requests":1,"tokens":2}]""").jsonArray.toList(),
        )
        assertEquals(setOf("a"), built.today)
        assertEquals(setOf("b"), built.yesterday)
    }

    @Test
    fun activeAccountsFromStatsRequiresRequestAndSuccessOrTokens() {
        val text = """
            [
              {"accountId":"a","requests":3,"successful":1,"tokens":0},
              {"accountId":" b ","requests":2,"successful":0,"tokens":5},
              {"accountId":"c","requests":2,"successful":0,"tokens":0},
              {"accountId":"d","requests":0,"successful":5,"tokens":5},
              {"accountId":"","requests":1,"successful":1},
              {"accountId":"   ","requests":1,"successful":1},
              {"accountId":"e","requests":"3","successful":1},
              {"accountId":"f","requests":3.0,"successful":1},
              {"accountId":"g","requests":1},
              {"accountId":"h","requests":1,"tokens":-1},
              {"accountId":42,"requests":1,"successful":1},
              {"requests":1,"successful":1},
              "junk", null
            ]
        """
        val expected = setOf("a", "b")
        assertEquals(expected, CreditExpiry.activeAccountsFromStatsText(text))
        assertEquals(expected, CreditExpiry.activeAccountsFromStats(json(text).jsonArray.toList()))

        // missing / malformed / non-array columns fall back to an empty set
        assertTrue(CreditExpiry.activeAccountsFromStatsText(null).isEmpty())
        assertTrue(CreditExpiry.activeAccountsFromStatsText("").isEmpty())
        assertTrue(CreditExpiry.activeAccountsFromStatsText("not json").isEmpty())
        assertTrue(CreditExpiry.activeAccountsFromStatsText("""{"accountId":"a"}""").isEmpty())
        assertTrue(CreditExpiry.activeAccountsFromStatsText("[]").isEmpty())
        assertTrue(CreditExpiry.activeAccountsFromStats(emptyList()).isEmpty())
    }

    @Test
    fun classifyPrunedDailyRowsSkipsTotalWalletAndActiveAccounts() {
        val rows = listOf(
            PrunedDailyRow("total", "2026-12-20", 400.0),
            PrunedDailyRow("idle", "2026-12-20", 100.0),
            PrunedDailyRow("active", "2026-12-20", 50.0),
            PrunedDailyRow("idle", "2026-12-21", 25.0),
        )
        val calls = HashMap<String, Int>()
        val result = CreditExpiry.classifyPrunedDailyRows(rows, setOf("total")) { day ->
            calls[day] = (calls[day] ?: 0) + 1
            if (day == "2026-12-20") setOf("active") else emptySet()
        }
        assertEquals(
            listOf(
                ExpiryReclassification("idle", "2026-12-20", 100.0),
                ExpiryReclassification("idle", "2026-12-21", 25.0),
            ),
            result,
        )
        // active-day lookup is memoized per day key (upstream day_cache)
        assertEquals(1, calls["2026-12-20"])
        assertEquals(1, calls["2026-12-21"])

        // total-wallet rows are skipped before any day lookup happens
        val totalCalls = ArrayList<String>()
        val totalOnly = CreditExpiry.classifyPrunedDailyRows(
            listOf(PrunedDailyRow("total", "2026-12-22", 10.0)),
            setOf("total"),
        ) { day ->
            totalCalls.add(day)
            emptySet()
        }
        assertTrue(totalOnly.isEmpty())
        assertTrue(totalCalls.isEmpty())
        assertTrue(CreditExpiry.classifyPrunedDailyRows(emptyList(), emptySet()) { emptySet() }.isEmpty())
    }

    // ---------- state persistence decision ----------

    @Test
    fun persistActionSavesDeletesOrDoesNothing() {
        val pack = TrackedPack("c:1:0:0.00:p", 1L, 5.0, null)
        val default = ExpiryTrackState()

        // unchanged state: no SQL
        assertEquals(ExpiryPersistAction.NONE, CreditExpiry.persistAction(default, default))
        val withEvent = ExpiryTrackState(seenEvents = listOf("k"))
        assertEquals(ExpiryPersistAction.NONE, CreditExpiry.persistAction(withEvent, withEvent.copy()))

        // changed and worthwhile: SAVE
        assertEquals(
            ExpiryPersistAction.SAVE,
            CreditExpiry.persistAction(default, ExpiryTrackState(seenEvents = listOf("k"))),
        )
        assertEquals(
            ExpiryPersistAction.SAVE,
            CreditExpiry.persistAction(default, ExpiryTrackState(trackedPacks = listOf(pack))),
        )
        assertEquals(
            ExpiryPersistAction.SAVE,
            CreditExpiry.persistAction(default, ExpiryTrackState(pendingExpired = 2e-6)),
        )

        // changed, no longer worthwhile, previously stored non-default state: DELETE
        assertEquals(
            ExpiryPersistAction.DELETE,
            CreditExpiry.persistAction(ExpiryTrackState(pendingExpired = 1.0), default),
        )
        assertEquals(
            ExpiryPersistAction.DELETE,
            CreditExpiry.persistAction(ExpiryTrackState(lastTs = 9L), default),
        )
        assertEquals(
            ExpiryPersistAction.DELETE,
            CreditExpiry.persistAction(
                ExpiryTrackState(pendingExpired = 1.0),
                ExpiryTrackState(pendingExpired = 5e-7),
            ),
        )

        // changed, not worthwhile, original was default: nothing to save or delete
        assertEquals(
            ExpiryPersistAction.NONE,
            CreditExpiry.persistAction(default, ExpiryTrackState(lastTs = 9L)),
        )

        assertTrue(CreditExpiry.hasWorthwhileState(ExpiryTrackState(pendingExpired = 2e-6)))
        assertFalse(CreditExpiry.hasWorthwhileState(ExpiryTrackState(pendingExpired = 5e-7)))
        assertFalse(CreditExpiry.hasWorthwhileState(default))
    }

    // ---------- helpers / fixtures ----------

    private fun observe(
        state: ExpiryTrackState = ExpiryTrackState(),
        usage: JsonElement? = null,
        nowMs: Long = NOW,
        lastSample: WalletSample? = null,
        currRemaining: Double = 0.0,
        sameLocalDay: Boolean = false,
        willWriteSnapshot: Boolean = true,
        tracker: CreditActivityTracker = CreditActivityTracker(),
        accountId: String = ACCOUNT,
    ): ExpiryObservation = CreditExpiry.observeBalanceExpiry(
        state = state,
        usage = usage,
        nowMs = nowMs,
        lastSample = lastSample,
        currRemaining = currRemaining,
        sameLocalDay = sameLocalDay,
        willWriteSnapshot = willWriteSnapshot,
        tracker = tracker,
        accountId = accountId,
    )

    private fun ledgerUsage(at: Long, amount: Double = -30.0, name: String = "积分过期"): JsonElement =
        obj("""{"credits":[{"name":"$name","amount":$amount,"at":$at}]}""")

    private fun trackedState(
        expireAt: Long,
        remain: Double = 100.0,
        used: Double? = 20.0,
        lastTs: Long = NOW - HOUR,
    ): ExpiryTrackState = ExpiryTrackState(
        lastTs = lastTs,
        trackedPacks = listOf(
            TrackedPack("c:$expireAt:0:150.00:Pack A", expireAt, remain, used),
        ),
    )

    private companion object {
        const val NOW = 1_700_000_000_000L
        const val MINUTE = 60_000L
        const val HOUR = 3_600_000L
        const val DAY = 86_400_000L
        const val ACCOUNT = "acc-1"

        fun json(text: String): JsonElement = Json.parseToJsonElement(text)

        fun obj(text: String): JsonObject = json(text).jsonObject
    }
}
