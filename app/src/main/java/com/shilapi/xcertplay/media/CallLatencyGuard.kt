package com.shilapi.xcertplay.media

/**
 * Keeps a live call live. AudioTrack plays in real time, so whatever piles up during a Wi-Fi stall is heard late
 * for the rest of the call: every later word waits behind it, and each new stall adds more.
 *
 * The smallest backlog seen in a window is delay that never served as jitter cushion. When it stays above
 * [KEEP_MS], frames are left out until the backlog is back at [TARGET_MS]: pauses in speech first, and any frame
 * once the delay itself makes people talk over each other.
 */
internal class CallLatencyGuard {
    private var windowStartMs = Long.MIN_VALUE
    private var windowMinMs = Int.MAX_VALUE
    private var catchingUp = false
    private var keepNext = false
    var droppedMs = 0L
        private set

    /** Whether to leave out this decoded frame. [backlogMs] is everything received but not yet heard. */
    fun shouldDrop(nowMs: Long, backlogMs: Int, frameMs: Int, quiet: Boolean): Boolean {
        if (windowStartMs == Long.MIN_VALUE) windowStartMs = nowMs
        windowMinMs = minOf(windowMinMs, backlogMs)
        if (nowMs - windowStartMs >= WINDOW_MS) {
            if (windowMinMs > KEEP_MS) catchingUp = true
            windowStartMs = nowMs
            windowMinMs = Int.MAX_VALUE
        }
        if (backlogMs >= SEVERE_MS) catchingUp = true
        if (!catchingUp) return false
        if (backlogMs <= TARGET_MS) {
            catchingUp = false
            return false
        }
        // Speech stays intelligible when every other frame goes; a pause can go entirely.
        val drop = quiet || (backlogMs >= URGENT_MS && !keepNext)
        keepNext = drop && !quiet
        if (drop) droppedMs += frameMs
        return drop
    }

    companion object {
        const val TARGET_MS = 140
        const val KEEP_MS = 220
        const val URGENT_MS = 350
        const val SEVERE_MS = 700
        const val WINDOW_MS = 1_000L
        private const val QUIET_PEAK = 400

        fun isQuiet(pcm: ByteArray, offset: Int, length: Int): Boolean {
            var i = offset
            while (i + 1 < offset + length) {
                val sample = (pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xff)
                if (sample > QUIET_PEAK || sample < -QUIET_PEAK) return false
                i += 2
            }
            return true
        }
    }
}
