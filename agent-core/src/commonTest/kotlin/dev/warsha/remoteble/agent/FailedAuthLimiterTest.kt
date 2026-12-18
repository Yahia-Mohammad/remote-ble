package dev.warsha.remoteble.agent

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FailedAuthLimiterTest {

    @Test
    fun capsAPeerAndRateLimitsItsDenialLogs() {
        val limiter = FailedAuthLimiter(maxFailuresPerPeer = 5, maxFailuresGlobal = 64)
        val peer = "10.0.0.1"

        repeat(5) { assertTrue(limiter.recordFailure(peer).allowed) }

        val limited = limiter.recordFailure(peer)
        assertFalse(limited.allowed, "the sixth failure must be rate limited")
        assertTrue(limited.shouldLog, "the first denial should log")
        assertFalse(limiter.recordFailure(peer).shouldLog, "subsequent denials in the window are silent")
    }

    @Test
    fun globalCeilingLimitsAcrossDistinctPeers() {
        val limiter = FailedAuthLimiter(maxFailuresPerPeer = 1000, maxFailuresGlobal = 3)

        repeat(3) { index -> assertTrue(limiter.recordFailure("peer-$index").allowed) }
        assertFalse(limiter.recordFailure("peer-new").allowed, "the global ceiling caps unique peers too")
    }

    @Test
    fun trackedPeerMapStaysBounded() {
        val limiter = FailedAuthLimiter(maxPeers = 4, maxFailuresPerPeer = 1, maxFailuresGlobal = 1_000_000)
        // Far more distinct source addresses than the tracked-peer capacity: the map must never grow
        // past maxPeers (least-recently-seen eviction), so spoofed sources can't exhaust memory.
        repeat(1000) { index -> limiter.recordFailure("peer-$index") }
        // Nothing to assert on internal size directly; the guarantee is that this completes without
        // unbounded growth. A previously evicted peer is treated as new (its budget resets).
        assertTrue(limiter.recordFailure("peer-0").allowed)
    }

    @Test
    fun admitRefusesAPeerOverItsBudgetWithoutCountingTheRefusal() {
        val limiter = FailedAuthLimiter(maxFailuresPerPeer = 2, maxFailuresGlobal = 64)
        val peer = "10.0.0.1"

        assertTrue(limiter.admit(peer).allowed, "a peer with no failures may try")
        repeat(2) { limiter.recordFailure(peer) }
        val refused = limiter.admit(peer)
        assertFalse(refused.allowed, "a peer over its budget is refused before its credential is read")
        assertTrue(refused.shouldLog)
        assertFalse(limiter.admit(peer).shouldLog, "repeat refusals in the window are silent")
        assertTrue(limiter.admit("10.0.0.2").allowed, "other peers are unaffected")
    }

    @Test
    fun aRefusalDoesNotExtendTheLockoutButACountedFailureDoes() {
        // What callers rely on when they skip recordFailure for an attempt admit refused: a client
        // retrying with the right credential gets back in once the window passes, however often it
        // retried meanwhile. Counting those retries would hold it out for as long as it kept trying.
        var clock = 0L
        val limiter = FailedAuthLimiter(maxFailuresPerPeer = 2, windowMillis = 1_000, now = { clock })
        repeat(2) { limiter.recordFailure("patient") }
        repeat(2) { limiter.recordFailure("hammering") }

        clock = 600
        assertFalse(limiter.admit("patient").allowed)
        assertFalse(limiter.recordFailure("hammering").allowed)

        clock = 1_000
        assertTrue(limiter.admit("patient").allowed, "the window passed since this peer's last counted failure")
        assertFalse(limiter.admit("hammering").allowed, "a peer still guessing stays out")
    }

    @Test
    fun admitRefusesEveryPeerOnceTheGlobalBudgetIsSpent() {
        val limiter = FailedAuthLimiter(maxFailuresPerPeer = 1000, maxFailuresGlobal = 3)

        repeat(3) { index -> limiter.recordFailure("peer-$index") }
        assertFalse(limiter.admit("peer-new").allowed, "a fresh address must not bypass the global ceiling")
    }
}
