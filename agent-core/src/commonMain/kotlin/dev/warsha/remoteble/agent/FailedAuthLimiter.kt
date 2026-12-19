package dev.warsha.remoteble.agent

import kotlin.time.TimeSource
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * Fixed-memory failed-auth limiter for WebSocket upgrades. It deliberately tracks only a bounded
 * number of peers and evicts the least-recently-seen entry, so arbitrary source addresses cannot
 * turn rejected handshakes into an unbounded map. The return value also tells the caller when a
 * rate-limit log is due, keeping denial floods out of the operational log.
 *
 * A caller asks [admit] **before** checking a credential and [recordFailure] after a wrong one.
 * Asking only after a failure would refuse wrong guesses while still accepting the right one, so a
 * peer over its budget could keep guessing at full speed. The cost is that a peer over its budget,
 * or every peer off this host while the global budget is spent, is refused even with the right
 * credential until the window passes; sessions already open are unaffected.
 *
 * The global budget does not bind a loopback peer. It bounds guessing spread over many addresses,
 * and anyone on the network can spend it; bound by it, the clients on the agent's own host would
 * be locked out by a stranger. A loopback peer still has its own budget, and its wrong guesses
 * still count toward the global one.
 */
internal class FailedAuthLimiter(
    private val maxPeers: Int = MAX_TRACKED_PEERS,
    private val maxFailuresPerPeer: Int = MAX_FAILURES_PER_PEER,
    private val maxFailuresGlobal: Int = MAX_FAILURES_GLOBAL,
    private val windowMillis: Long = WINDOW_MILLIS,
    // Monotonic, not the wall clock: a clock set back would hold the window open, and with it
    // every lockout, right credentials included, until the clock caught up again.
    private val now: () -> Long = monotonicMillis(),
) {
    init {
        require(maxPeers > 0 && maxFailuresPerPeer > 0 && maxFailuresGlobal > 0 && windowMillis > 0)
    }

    data class Decision(val allowed: Boolean, val shouldLog: Boolean)

    private data class Peer(var failures: Int, var lastSeen: Long, var lastLimitedLog: Long?)

    private val lock = SynchronizedObject()
    private val peers = mutableMapOf<String, Peer>()
    private var windowStarted = now()
    private var globalFailures = 0
    private var globalLastLimitedLog: Long? = null

    /**
     * Whether [peer] may try a credential at all. Records nothing: a refusal here is not a guess,
     * because the credential is never looked at.
     */
    fun admit(peer: String): Decision = synchronized(lock) {
        val current = now()
        rollWindow(current)
        val state = peers[peer]
        if (!globallyLimited(peer) && (state?.failures ?: 0) < maxFailuresPerPeer) {
            return@synchronized Decision(allowed = true, shouldLog = false)
        }
        val lastLog = state?.lastLimitedLog ?: globalLastLimitedLog
        val shouldLog = lastLog?.let { current - it >= windowMillis } ?: true
        if (shouldLog) {
            if (state != null) state.lastLimitedLog = current else globalLastLimitedLog = current
        }
        Decision(allowed = false, shouldLog = shouldLog)
    }

    fun recordFailure(peer: String): Decision = synchronized(lock) {
        val current = now()
        rollWindow(current)
        val state = peers[peer] ?: run {
            if (peers.size >= maxPeers) {
                peers.minByOrNull { it.value.lastSeen }?.key?.let { peers.remove(it) }
            }
            Peer(failures = 0, lastSeen = current, lastLimitedLog = null).also { peers[peer] = it }
        }
        state.lastSeen = current
        if (globallyLimited(peer) || state.failures >= maxFailuresPerPeer) {
            val shouldLog = state.lastLimitedLog?.let { current - it >= windowMillis } ?: true
            if (shouldLog) state.lastLimitedLog = current
            return@synchronized Decision(allowed = false, shouldLog = shouldLog)
        }
        state.failures++
        globalFailures++
        Decision(allowed = true, shouldLog = true)
    }

    // Caller holds [lock].
    private fun globallyLimited(peer: String): Boolean = globalFailures >= maxFailuresGlobal && !peer.isLoopback()

    private fun rollWindow(current: Long) {
        if (current - windowStarted >= windowMillis) {
            windowStarted = current
            globalFailures = 0
            peers.entries.removeAll { (_, state) -> current - state.lastSeen >= windowMillis }
        }
    }

    private companion object {
        const val MAX_TRACKED_PEERS = 256
        const val MAX_FAILURES_PER_PEER = 5
        const val MAX_FAILURES_GLOBAL = 64
        const val WINDOW_MILLIS = 60_000L

        fun monotonicMillis(): () -> Long {
            val started = TimeSource.Monotonic.markNow()
            return { started.elapsedNow().inWholeMilliseconds }
        }
    }
}
