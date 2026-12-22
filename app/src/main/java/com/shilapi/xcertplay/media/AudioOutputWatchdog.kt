package com.shilapi.xcertplay.media

/**
 * Decides when an AudioTrack no longer makes sound and must be replaced. Pure logic: no Android types.
 *
 * Three failures leave CarPlay connected but silent until the iPhone reopens the stream:
 *  - write() returns an error (ERROR_DEAD_OBJECT after an audio-server restart or a route change), or the track
 *    could not be created at all;
 *  - the track reports PLAYING while the car takes nothing from it: every write returns 0 and the head stays put;
 *  - the car stops draining an active track, so one blocking write never returns.
 *
 * The last two follow the evidence DiPlay collected for its MediaTrackStall (issue #1229, GPL-3.0). Unlike there,
 * the number of rebuilds is not capped: they back off instead, and playback progress resets the back-off.
 */
internal class AudioOutputWatchdog {
    enum class Reason { WRITE_ERROR, NO_TRACK, NOT_CONSUMING, WRITE_BLOCKED }

    // Worker thread only.
    private var refusedSinceNs = 0L
    private var lastRefusedNs = 0L
    private var refusedHead = 0
    private var refusedWrites = 0
    private var attempts = 0
    private var lastRebuildNs = 0L

    // Guarded by this: read by the worker, set by the worker or by the receive thread.
    private var pending: Reason? = null
    private var writing = false
    private var blockedSinceNs = 0L
    private var lastArrivalNs = 0L

    @Synchronized
    fun writeStarted() {
        writing = true
        blockedSinceNs = 0L
    }

    @Synchronized
    fun writeEnded() {
        writing = false
    }

    /** Receive thread: runs [unblock] while a write has been stuck for [STALL_NS] although packets keep coming. */
    @Synchronized
    fun packetArrived(nowNs: Long, unblock: () -> Unit) {
        if (!writing || pending != null) return
        if (blockedSinceNs == 0L || nowNs - lastArrivalNs > MAX_EVIDENCE_GAP_NS) blockedSinceNs = nowNs
        lastArrivalNs = nowNs
        if (nowNs - blockedSinceNs < STALL_NS) return
        pending = Reason.WRITE_BLOCKED
        unblock()
    }

    @Synchronized
    fun request(reason: Reason) {
        if (pending == null) pending = reason
    }

    @Synchronized
    fun pendingReason(): Reason? = pending

    /** Worker: the playing track accepted no frames. */
    fun refused(startedNs: Long, endedNs: Long, head: Int) {
        if (refusedWrites == 0 || head != refusedHead || startedNs - lastRefusedNs > MAX_EVIDENCE_GAP_NS) {
            refusedSinceNs = startedNs
            refusedHead = head
            refusedWrites = 0
        }
        refusedWrites++
        lastRefusedNs = endedNs
        if (refusedWrites >= MIN_REFUSED_WRITES && endedNs - refusedSinceNs >= STALL_NS) {
            refusedWrites = 0
            request(Reason.NOT_CONSUMING)
        }
    }

    /** Worker: frames were accepted, or the track is paused on purpose. */
    fun clearRefused() {
        refusedWrites = 0
    }

    /** Worker: the car has really played this much of the current track, so the next fault starts fresh. */
    fun progressed(playedFrames: Long, sampleRate: Int) {
        if (playedFrames >= sampleRate.toLong() * STABLE_SECONDS) attempts = 0
    }

    /** Worker: the reason to rebuild now, or null while healthy or still backing off. */
    fun takeDue(nowNs: Long): Reason? {
        val reason = pendingReason() ?: return null
        if (attempts > 0 && nowNs - lastRebuildNs < BACKOFF_NS[minOf(attempts, BACKOFF_NS.size) - 1]) return null
        attempts++
        lastRebuildNs = nowNs
        refusedWrites = 0
        synchronized(this) { pending = null }
        return reason
    }

    companion object {
        const val STALL_NS = 3_000_000_000L
        /** Wireless CarPlay delivers music in bursts up to ~0.6 s apart; a longer gap is not evidence. */
        const val MAX_EVIDENCE_GAP_NS = 1_000_000_000L
        const val MIN_REFUSED_WRITES = 5
        const val STABLE_SECONDS = 5
        val BACKOFF_NS = longArrayOf(250_000_000L, 1_000_000_000L, 3_000_000_000L, 10_000_000_000L)
    }
}
