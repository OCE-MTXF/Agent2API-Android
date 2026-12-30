package com.agent2api.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val WAIT_REASON = "本地并发排队"

private class ManualClock(startNanos: Long = 5_000_000_000L) : QueueMonotonicClock {
    var nowNanos: Long = startNanos
    override fun nowNanos(): Long = nowNanos

    fun advanceMillis(millis: Long) {
        nowNanos += millis * 1_000_000L
    }

    fun advanceNanos(nanos: Long) {
        nowNanos += nanos
    }
}

private class QueueFixture {
    val clock = ManualClock()
    val wakes = mutableListOf<Long>()
    val directory = AccountQueueLiveDirectory()
    val queue = AccountQueue(
        clock = clock,
        wakeObserver = QueueWakeObserver { wakes.add(it) },
        liveDirectory = directory,
    )
}

private fun accepted(result: AccountQueue.EnqueueResult): QueueTicket = when (result) {
    is AccountQueue.EnqueueResult.Accepted -> result.ticket
    is AccountQueue.EnqueueResult.Rejected -> throw AssertionError("预期入队成功，实际被拒绝：$result")
}

private fun assertRejected(result: AccountQueue.EnqueueResult, expectedWaiting: Int) {
    assertTrue("预期被拒绝，实际为 $result", result is AccountQueue.EnqueueResult.Rejected)
    val rejected = result as AccountQueue.EnqueueResult.Rejected
    assertEquals(expectedWaiting, rejected.waitingCount)
}

private fun QueueFixture.admit(
    requestId: String,
    candidates: Set<String>,
    maxRequests: Int = 64,
    reason: String = WAIT_REASON,
): QueueTicket = accepted(queue.enqueue(requestId, candidates, reason, maxRequests))

private fun QueueFixture.snap(requestId: String): LiveQueueSnapshot {
    val snapshot = directory.liveState(requestId)
    assertNotNull("缺少 $requestId 的实时快照", snapshot)
    return snapshot!!
}

class UpstreamAccountQueueTest {

    @Test
    fun enqueueAssignsStrictlyIncreasingSequencesAndTracksWaitingOrder() {
        val f = QueueFixture()
        val first = f.admit("r1", setOf("a"), maxRequests = 8)
        val second = f.admit("r2", setOf("a"), maxRequests = 8)
        val third = f.admit("r3", setOf("b"), maxRequests = 8)

        assertEquals(1L, first.seq)
        assertEquals(2L, second.seq)
        assertEquals(3L, third.seq)
        assertEquals("r1", first.requestId)
        assertTrue(first.isActive)
        assertTrue(second.isActive)
        assertTrue(third.isActive)
        assertEquals(3, f.queue.waitingCount())
        assertEquals(listOf(1L, 2L, 3L), f.queue.waitingSeqs())
    }

    @Test
    fun fullQueueRejectsWithCurrentWaitingCountAndDoesNotConsumeSequence() {
        val f = QueueFixture()
        f.admit("r1", setOf("a"), maxRequests = 2)
        f.admit("r2", setOf("a"), maxRequests = 2)

        val rejected = f.queue.enqueue("overflow", setOf("a"), WAIT_REASON, 2)
        assertTrue(rejected is AccountQueue.EnqueueResult.Rejected)
        assertRejected(rejected, 2)
        assertEquals(2, f.queue.waitingCount())
        assertEquals(listOf(1L, 2L), f.queue.waitingSeqs())
        assertNull(f.directory.liveState("overflow"))

        val third = f.admit("r3", setOf("a"), maxRequests = 3)
        assertEquals(3L, third.seq)
        assertEquals(listOf(1L, 2L, 3L), f.queue.waitingSeqs())
    }

    @Test
    fun zeroAndNegativeCapacityDisableAdmissionWithoutConsumingSequence() {
        val f = QueueFixture()

        val zero = f.queue.enqueue("zero", setOf("a"), WAIT_REASON, 0)
        val negative = f.queue.enqueue("negative", setOf("a"), WAIT_REASON, -7)
        assertRejected(zero, 0)
        assertRejected(negative, 0)
        assertEquals(0, f.queue.waitingCount())
        assertTrue(f.queue.waitingSeqs().isEmpty())
        assertNull(f.directory.liveState("zero"))
        assertNull(f.directory.liveState("negative"))

        val fresh = f.admit("fresh", setOf("a"), maxRequests = 2)
        assertEquals(1L, fresh.seq)
    }

    @Test
    fun requestIdIsTrimmedForTicketAndLiveLookupWhileBlankIdIsNotRegistered() {
        val f = QueueFixture()
        val ticket = f.admit(" \t req-trim \n ", setOf("a"))
        assertEquals("req-trim", ticket.requestId)

        val direct = f.snap("req-trim")
        assertEquals(1, direct.position)
        assertEquals(1, direct.total)
        assertEquals(WAIT_REASON, direct.reason)
        val padded = f.directory.liveState("  req-trim  ")
        assertNotNull(padded)
        assertEquals(direct, padded)
        assertNull(f.directory.liveState("missing"))
        assertNull(f.directory.liveState("   "))

        val blank = f.admit(" \t\n ", setOf("a"))
        assertEquals("", blank.requestId)
        assertEquals(2L, blank.seq)
        assertEquals("", blank.requestId.trim())
        assertNull(f.directory.liveState(""))
        assertNull(f.directory.liveState(" \t\n "))
        assertEquals(2, f.queue.waitingCount())
    }

    @Test
    fun liveSnapshotReportsFifoPositionTotalReasonAndElapsedMilliseconds() {
        val f = QueueFixture()
        f.admit("r1", setOf("a"))
        f.clock.advanceMillis(500)
        f.admit("r2", setOf("a"))
        f.admit("r3", setOf("a"))
        f.clock.advanceMillis(1_000)

        val s1 = f.snap("r1")
        assertEquals(1, s1.position)
        assertEquals(3, s1.total)
        assertEquals(1_500L, s1.waitedMs)
        assertEquals(WAIT_REASON, s1.reason)

        val s2 = f.snap("r2")
        assertEquals(2, s2.position)
        assertEquals(3, s2.total)
        assertEquals(1_000L, s2.waitedMs)

        val s3 = f.snap("r3")
        assertEquals(3, s3.position)
        assertEquals(3, s3.total)
        assertEquals(1_000L, s3.waitedMs)
        assertEquals(WAIT_REASON, s3.reason)
        assertEquals(LiveQueueSnapshot(1, 3, 1_500L, WAIT_REASON), s1)
    }

    @Test
    fun candidateIntersectionControlsSnapshotPositionTotalAndWildcardCounts() {
        val f = QueueFixture()
        f.admit("r1", setOf("a"))
        f.admit("r2", setOf("b"))
        f.admit("r3", setOf("a", "b"))
        f.admit("r4", emptySet())

        val s1 = f.snap("r1")
        assertEquals(1, s1.position)
        assertEquals(3, s1.total)

        val s2 = f.snap("r2")
        assertEquals(1, s2.position)
        assertEquals(3, s2.total)

        val s3 = f.snap("r3")
        assertEquals(3, s3.position)
        assertEquals(4, s3.total)

        val s4 = f.snap("r4")
        assertEquals(4, s4.position)
        assertEquals(4, s4.total)
    }

    @Test
    fun liveLookupReturnsNullForUnknownBlankAndSettledTickets() {
        val f = QueueFixture()
        val r1 = f.admit("r1", setOf("a"))
        val r2 = f.admit("r2", setOf("a"))
        assertNotNull(f.directory.liveState("r1"))
        assertNotNull(f.directory.liveState("r2"))

        assertTrue(r1.cancel())
        assertNull(f.directory.liveState("r1"))
        assertFalse(r1.cancel())
        assertEquals(1, f.queue.waitingCount())
        assertNotNull(f.directory.liveState("r2"))

        assertEquals(0L, r2.finishClaimed("a", true))
        assertNull(f.directory.liveState("r2"))
        assertNull(f.directory.liveState("unknown"))
        assertNull(f.directory.liveState(""))
        assertEquals(0, f.queue.waitingCount())
    }

    @Test
    fun mutableCandidateSetsAreDefensivelyCopiedAtEnqueueAndUpdate() {
        val f = QueueFixture()
        val original = mutableSetOf("a")
        val ticket = f.admit("r1", original)
        original.add("b")
        original.remove("a")

        assertTrue(f.queue.hasEarlierWaiterFor("a", null))
        assertFalse(f.queue.hasEarlierWaiterFor("b", null))
        val s1 = f.snap("r1")
        assertEquals(1, s1.position)
        assertEquals(1, s1.total)

        val replacement = mutableSetOf("b", "c")
        ticket.update(replacement, "第二版")
        assertTrue(f.wakes.isEmpty())
        replacement.add("d")
        replacement.remove("b")

        assertTrue(f.queue.hasEarlierWaiterFor("b", null))
        assertTrue(f.queue.hasEarlierWaiterFor("c", null))
        assertFalse(f.queue.hasEarlierWaiterFor("d", null))
        val s2 = f.snap("r1")
        assertEquals("第二版", s2.reason)
        assertEquals(1, s2.total)
    }

    @Test
    fun wildcardWaiterBlocksAnyAccountWhileScopedWaitersOnlyBlockTheirCandidates() {
        val f = QueueFixture()
        val wild = f.admit("wild", emptySet())
        f.admit("scoped", setOf("a"))
        f.admit("other", setOf("b"))

        assertTrue(f.queue.hasEarlierWaiterFor("a", null))
        assertTrue(f.queue.hasEarlierWaiterFor("b", null))
        assertTrue(f.queue.hasEarlierWaiterFor("z", null))
        assertFalse(f.queue.hasEarlierWaiterFor("", null))
        assertFalse(f.queue.hasEarlierWaiterFor("a", wild.seq))
        assertTrue(f.queue.hasEarlierWaiterFor("a", 2L))

        assertTrue(wild.cancel())
        assertEquals(listOf(2L), f.wakes)
        assertEquals(listOf(2L, 3L), f.queue.waitingSeqs())

        assertTrue(f.queue.hasEarlierWaiterFor("a", null))
        assertTrue(f.queue.hasEarlierWaiterFor("b", null))
        assertFalse(f.queue.hasEarlierWaiterFor("z", null))
        assertFalse(f.queue.hasEarlierWaiterFor("", null))
        assertFalse(f.queue.hasEarlierWaiterFor("a", 2L))
        assertTrue(f.queue.hasEarlierWaiterFor("a", 3L))
        assertFalse(f.queue.hasEarlierWaiterFor("b", 2L))
        assertFalse(f.queue.hasEarlierWaiterFor("b", 3L))
        assertFalse(f.queue.hasEarlierWaiterFor("z", 3L))
    }

    @Test
    fun notifyAccountAvailableWakesOnlyTheFirstMatchingWaiterForThatAccount() {
        val f = QueueFixture()
        val w1 = f.admit("r1", setOf("b"))
        val w2 = f.admit("r2", setOf("a"))
        val w3 = f.admit("r3", setOf("a", "b"))

        f.queue.notifyAccountAvailable("a")
        assertEquals(listOf(2L), f.wakes)
        assertFalse(w1.hasPendingWake())
        assertTrue(w2.hasPendingWake())
        assertFalse(w3.hasPendingWake())

        f.queue.notifyAccountAvailable("c")
        assertEquals(listOf(2L), f.wakes)
        assertFalse(w3.hasPendingWake())

        f.queue.notifyAccountAvailable("b")
        assertEquals(listOf(2L, 1L), f.wakes)
        assertTrue(w1.hasPendingWake())
        assertFalse(w3.hasPendingWake())

        f.queue.notifyAccountAvailable("")
        assertEquals(listOf(2L, 1L), f.wakes)
        assertTrue(w2.takeWakePermit())
        assertFalse(w2.takeWakePermit())
        assertTrue(w1.takeWakePermit())
        assertFalse(w1.takeWakePermit())
        assertFalse(w3.takeWakePermit())
        assertFalse(w3.hasPendingWake())
    }

    @Test
    fun sameAccountWaitersAreWokenSequentiallyAcrossNotifyFinishAndCancel() {
        val f = QueueFixture()
        val w1 = f.admit("r1", setOf("a"))
        val w2 = f.admit("r2", setOf("a"))
        val w3 = f.admit("r3", setOf("a"))
        f.clock.advanceMillis(200)

        f.queue.notifyAccountAvailable("a")
        assertEquals(listOf(1L), f.wakes)
        assertEquals(listOf(1L, 2L, 3L), f.queue.waitingSeqs())
        assertTrue(w1.hasPendingWake())
        assertFalse(w2.hasPendingWake())
        assertFalse(w3.hasPendingWake())

        assertEquals(200L, w1.finishClaimed("a", true))
        assertEquals(listOf(1L, 2L), f.wakes)
        assertFalse(w1.hasPendingWake())
        assertTrue(w2.hasPendingWake())
        assertFalse(w3.hasPendingWake())
        assertEquals(listOf(2L, 3L), f.queue.waitingSeqs())

        assertTrue(w2.cancel())
        assertEquals(listOf(1L, 2L, 3L), f.wakes)
        assertFalse(w2.hasPendingWake())
        assertTrue(w3.hasPendingWake())
        assertEquals(listOf(3L), f.queue.waitingSeqs())

        assertEquals(200L, w3.finishClaimed("a", false))
        assertEquals(listOf(1L, 2L, 3L), f.wakes)
        assertEquals(0, f.queue.waitingCount())
        assertFalse(w3.isActive)
        assertFalse(w3.hasPendingWake())
    }

    @Test
    fun wildcardNotifyCoalescesPermitsAndCancelRelaysToNextGlobalHead() {
        val f = QueueFixture()
        val w1 = f.admit("wild", emptySet())
        val w2 = f.admit("r2", setOf("a"))

        f.queue.notifyAccountAvailable("x")
        assertEquals(listOf(1L), f.wakes)
        assertTrue(w1.hasPendingWake())
        assertFalse(w2.hasPendingWake())

        f.queue.notifyAccountAvailable("a")
        assertEquals(listOf(1L, 1L), f.wakes)
        assertTrue(w1.hasPendingWake())
        assertFalse(w2.hasPendingWake())
        assertTrue(w1.takeWakePermit())
        assertFalse(w1.takeWakePermit())
        assertFalse(w2.takeWakePermit())

        assertTrue(w1.cancel())
        assertEquals(listOf(1L, 1L, 2L), f.wakes)
        assertTrue(w2.hasPendingWake())
        assertFalse(w1.hasPendingWake())
        assertFalse(w1.takeWakePermit())
        assertTrue(w2.takeWakePermit())
        assertFalse(w2.takeWakePermit())
        assertEquals(listOf(2L), f.queue.waitingSeqs())
    }

    @Test
    fun emptyCandidateUpdateOnlyChangesReasonAndRetainsCandidateScope() {
        val f = QueueFixture()
        val ticket = f.admit("r1", setOf("a"), reason = "R1")
        f.clock.advanceMillis(100)

        ticket.update(emptySet(), "R2")
        assertTrue(f.wakes.isEmpty())
        val s1 = f.snap("r1")
        assertEquals("R2", s1.reason)
        assertEquals(100L, s1.waitedMs)
        assertEquals(1, s1.total)
        assertTrue(f.queue.hasEarlierWaiterFor("a", 99L))
        assertFalse(f.queue.hasEarlierWaiterFor("b", 99L))

        f.clock.advanceMillis(50)
        ticket.update(setOf("a", "b"), "R3")
        assertTrue(f.wakes.isEmpty())
        assertTrue(f.queue.hasEarlierWaiterFor("b", 99L))
        val s2 = f.snap("r1")
        assertEquals("R3", s2.reason)
        assertEquals(150L, s2.waitedMs)

        ticket.update(setOf("a", "b"), "R4")
        assertTrue(f.wakes.isEmpty())
        assertEquals("R4", f.snap("r1").reason)
        assertEquals(1, f.queue.waitingCount())
    }

    @Test
    fun removingCandidatesWakesHeadsOfReleasedAccountsOnly() {
        val f = QueueFixture()
        val w1 = f.admit("r1", setOf("a", "b"))
        val w2 = f.admit("r2", setOf("a"))
        val w3 = f.admit("r3", setOf("b"))
        val w4 = f.admit("r4", setOf("c"))

        w1.update(setOf("b", "c"), "now-bc")
        assertEquals(listOf(2L), f.wakes)
        assertTrue(w2.hasPendingWake())
        assertFalse(w1.hasPendingWake())
        assertFalse(w3.hasPendingWake())
        assertFalse(w4.hasPendingWake())
        assertTrue(f.queue.hasEarlierWaiterFor("b", 2L))
        assertTrue(f.queue.hasEarlierWaiterFor("c", 2L))
        val afterFirst = f.snap("r1")
        assertEquals(1, afterFirst.position)
        assertEquals(3, afterFirst.total)

        w1.update(setOf("b"), "now-b")
        assertEquals(listOf(2L, 4L), f.wakes)
        assertFalse(f.queue.hasEarlierWaiterFor("c", 2L))
        assertFalse(f.queue.hasEarlierWaiterFor("c", 3L))
        assertTrue(f.queue.hasEarlierWaiterFor("b", 2L))
        assertTrue(w4.hasPendingWake())
        assertTrue(w2.hasPendingWake())
        assertFalse(w3.hasPendingWake())
        val afterSecond = f.snap("r1")
        assertEquals(1, afterSecond.position)
        assertEquals(2, afterSecond.total)

        w1.update(setOf("b"), "same-scope")
        assertEquals(listOf(2L, 4L), f.wakes)
        assertEquals("same-scope", f.snap("r1").reason)
    }

    @Test
    fun finishWithoutMoreSlotsSkipsClaimedAccountAndWakesOtherCandidateHeads() {
        val f = QueueFixture()
        val w1 = f.admit("r1", setOf("a", "b"))
        val w2 = f.admit("r2", setOf("a"))
        val w3 = f.admit("r3", setOf("b"))
        val w4 = f.admit("r4", setOf("a"))

        assertEquals(0L, w1.finishClaimed("a", false))
        assertEquals(listOf(3L), f.wakes)
        assertFalse(w1.isActive)
        assertFalse(w1.hasPendingWake())
        assertFalse(w2.hasPendingWake())
        assertTrue(w3.hasPendingWake())
        assertFalse(w4.hasPendingWake())
        assertEquals(listOf(2L, 3L, 4L), f.queue.waitingSeqs())

        val s2 = f.snap("r2")
        assertEquals(1, s2.position)
        assertEquals(2, s2.total)
        assertEquals(WAIT_REASON, s2.reason)
        assertEquals(1, f.snap("r3").total)
        val s4 = f.snap("r4")
        assertEquals(2, s4.position)
        assertEquals(2, s4.total)

        assertEquals(0L, w1.finishClaimed("a", false))
        assertEquals(listOf(3L), f.wakes)
        assertEquals(3, f.queue.waitingCount())
        assertNull(f.directory.liveState("r1"))
    }

    @Test
    fun finishWithNullClaimedAccountDoesNotSkipAndDeduplicatesTargets() {
        val f = QueueFixture()
        val w1 = f.admit("r1", setOf("a", "b"))
        val w2 = f.admit("r2", emptySet())
        val w3 = f.admit("r3", setOf("a"))
        val w4 = f.admit("r4", setOf("b"))

        w1.finishClaimed(null, false)
        assertEquals(listOf(2L), f.wakes)
        assertTrue(w2.hasPendingWake())
        assertFalse(w3.hasPendingWake())
        assertFalse(w4.hasPendingWake())
        assertEquals(1, f.wakes.count { it == 2L })
        assertEquals(listOf(2L, 3L, 4L), f.queue.waitingSeqs())
    }

    @Test
    fun finishFromWildcardWaiterWakesGlobalHeadAndIgnoresClaimedAccountSkip() {
        val f = QueueFixture()
        val w1 = f.admit("r1", emptySet())
        val w2 = f.admit("r2", emptySet())
        val w3 = f.admit("r3", setOf("a"))

        w1.finishClaimed("a", false)
        assertEquals(listOf(2L), f.wakes)
        assertTrue(w2.hasPendingWake())
        assertFalse(w3.hasPendingWake())
        assertEquals(listOf(2L, 3L), f.queue.waitingSeqs())
        val s2 = f.snap("r2")
        assertEquals(1, s2.position)
        assertEquals(2, s2.total)
        val s3 = f.snap("r3")
        assertEquals(2, s3.position)
        assertEquals(2, s3.total)
        assertNull(f.directory.liveState("r1"))
    }

    @Test
    fun cancelRemovesTicketClearsPendingPermitAndWakesReleasedHeads() {
        val f = QueueFixture()
        val w1 = f.admit("r1", setOf("a", "b"))
        val w2 = f.admit("r2", setOf("a"))
        val w3 = f.admit("r3", setOf("b"))

        f.queue.notifyAccountAvailable("a")
        assertEquals(listOf(1L), f.wakes)
        assertTrue(w1.hasPendingWake())
        f.clock.advanceMillis(700)

        assertTrue(w1.cancel())
        assertEquals(listOf(1L, 2L, 3L), f.wakes)
        assertFalse(w1.hasPendingWake())
        assertFalse(w1.takeWakePermit())
        assertFalse(w1.isActive)
        assertFalse(w1.cancel())
        assertNull(f.directory.liveState("r1"))
        assertEquals(2, f.queue.waitingCount())
        assertEquals(listOf(2L, 3L), f.queue.waitingSeqs())
        assertTrue(w2.hasPendingWake())
        assertTrue(w3.hasPendingWake())

        w1.update(setOf("z"), "late-update")
        assertEquals(700L, w1.finishClaimed("a", true))
        assertEquals(listOf(1L, 2L, 3L), f.wakes)
        f.clock.advanceMillis(900)
        assertEquals(700L, w1.waitedMs())
        assertEquals(2, f.queue.waitingCount())
        assertEquals(WAIT_REASON, f.snap("r2").reason)
        assertEquals(1, f.snap("r2").position)
        assertEquals(1, f.snap("r3").position)
    }

    @Test
    fun closeCancelsTicketAndWakesReleasedCandidateHead() {
        val f = QueueFixture()
        val w1 = f.admit("r1", setOf("a"))
        val w2 = f.admit("r2", setOf("a"))
        f.clock.advanceMillis(25)
        var activeInsideBlock = false

        w1.use { ticket ->
            activeInsideBlock = ticket.isActive
            assertEquals(25L, ticket.waitedMs())
        }

        assertTrue(activeInsideBlock)
        assertFalse(w1.isActive)
        assertFalse(w1.cancel())
        assertEquals(25L, w1.waitedMs())
        assertEquals(listOf(2L), f.wakes)
        assertTrue(w2.hasPendingWake())
        assertNull(f.directory.liveState("r1"))
        assertEquals(listOf(2L), f.queue.waitingSeqs())
        assertEquals(1, f.queue.waitingCount())
    }

    @Test
    fun cancellingMiddleWaiterWakesCurrentQueueHeadRatherThanNextTicket() {
        val f = QueueFixture()
        val w1 = f.admit("r1", setOf("a"))
        val w2 = f.admit("r2", setOf("a"))
        val w3 = f.admit("r3", setOf("a"))

        assertTrue(w2.cancel())
        assertEquals(listOf(1L), f.wakes)
        assertTrue(w1.hasPendingWake())
        assertFalse(w3.hasPendingWake())
        assertFalse(w2.hasPendingWake())
        assertFalse(w2.isActive)
        assertEquals(listOf(1L, 3L), f.queue.waitingSeqs())

        assertEquals(0L, w1.finishClaimed("a", true))
        assertEquals(listOf(1L, 3L), f.wakes)
        assertTrue(w3.hasPendingWake())
        assertEquals(listOf(3L), f.queue.waitingSeqs())
    }

    @Test
    fun waitingTimeFloorsToWholeMillisecondsAndNeverGoesNegative() {
        val f = QueueFixture()
        val start = f.clock.nowNanos
        val ticket = f.admit("r1", setOf("a"))

        f.clock.advanceNanos(999_999)
        assertEquals(0L, f.snap("r1").waitedMs)
        f.clock.advanceNanos(1)
        assertEquals(1L, f.snap("r1").waitedMs)
        f.clock.advanceNanos(1_500_000)
        assertEquals(2L, f.snap("r1").waitedMs)

        f.clock.nowNanos = start - 4_000_000L
        assertEquals(0L, f.snap("r1").waitedMs)
        assertEquals(0L, ticket.waitedMs())

        f.clock.nowNanos = start + 6_000_000L
        assertEquals(6L, f.snap("r1").waitedMs)
        assertEquals(6L, ticket.finishClaimed("a", true))
        f.clock.advanceMillis(10)
        assertEquals(6L, ticket.waitedMs())
    }

    @Test
    fun sharedDirectoryTracksReusedRequestIdAndSeqGuardPreservesReplacement() {
        val directory = AccountQueueLiveDirectory()
        val clock = ManualClock()
        val q1 = AccountQueue(clock = clock, liveDirectory = directory)
        val q2 = AccountQueue(clock = clock, liveDirectory = directory)

        val pad = accepted(q2.enqueue("q2-pad", setOf("a"), WAIT_REASON, 8))
        assertEquals(1L, pad.seq)
        val old = accepted(q1.enqueue("same-id", setOf("a"), WAIT_REASON, 8))
        assertEquals(1L, old.seq)
        val oldSnap = directory.liveState("same-id")
        assertNotNull(oldSnap)
        assertEquals(1, oldSnap!!.position)
        assertEquals(1, oldSnap.total)

        val replacement = accepted(q2.enqueue("same-id", setOf("a"), WAIT_REASON, 8))
        assertEquals(2L, replacement.seq)
        val replacedSnap = directory.liveState("same-id")
        assertNotNull(replacedSnap)
        assertEquals(2, replacedSnap!!.position)
        assertEquals(2, replacedSnap.total)

        assertTrue(old.cancel())
        val afterOldCancel = directory.liveState("same-id")
        assertNotNull(afterOldCancel)
        assertEquals(2, afterOldCancel!!.position)
        assertEquals(2, afterOldCancel.total)
        assertNotNull(directory.liveState("q2-pad"))

        assertTrue(replacement.cancel())
        assertNull(directory.liveState("same-id"))
        val padSnap = directory.liveState("q2-pad")
        assertNotNull(padSnap)
        assertEquals(1, padSnap!!.position)
        assertEquals(1, padSnap.total)

        assertTrue(pad.cancel())
        assertNull(directory.liveState("q2-pad"))
    }

    @Test
    fun defaultQueueUsesSharedDirectoryForCompanionLiveLookup() {
        val queue = AccountQueue()
        val id = "global-v378-account-queue-probe-7c3a"
        val ticket = accepted(queue.enqueue(id, setOf("g"), WAIT_REASON, 4))

        val snapshot = AccountQueue.liveQueueState("  $id  ")
        assertNotNull(snapshot)
        assertEquals(1, snapshot!!.position)
        assertEquals(1, snapshot.total)
        assertEquals(0L, snapshot.waitedMs)
        assertEquals(WAIT_REASON, snapshot.reason)
        assertNull(AccountQueue.liveQueueState("missing-$id"))

        assertTrue(ticket.cancel())
        assertNull(AccountQueue.liveQueueState(id))
        assertNull(AccountQueue.liveQueueState(" $id "))
    }

    @Test
    fun freshArrivalCanUseIdleCandidateButCannotJumpEarlierWaiterOnSameAccount() {
        val f = QueueFixture()
        val old = f.admit("old", setOf("a"))
        f.clock.advanceMillis(100)

        assertTrue(f.queue.hasEarlierWaiterFor("a", null))
        assertFalse(f.queue.hasEarlierWaiterFor("b", null))
        f.queue.notifyAccountAvailable("b")
        assertTrue(f.wakes.isEmpty())
        assertFalse(old.hasPendingWake())

        val newcomer = f.admit("newcomer", setOf("a"))
        assertEquals(2L, newcomer.seq)
        assertTrue(f.queue.hasEarlierWaiterFor("a", newcomer.seq))
        assertFalse(f.queue.hasEarlierWaiterFor("b", newcomer.seq))
        assertEquals(listOf(1L, 2L), f.queue.waitingSeqs())
    }
}
