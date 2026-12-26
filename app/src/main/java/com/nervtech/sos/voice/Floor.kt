package com.nervtech.sos.voice

/**
 * Who may talk, between two phones with no floor server (docs/VOICE_PROTOCOL.md section 4): only the peer's audio
 * packets tell. [now] is in ms on any monotonic clock. Callers serialise [press] and [heard].
 */
class Floor(private val mine: Int) {
    @Volatile var talking = false; private set
    private var newest = -1 // highest seq heard: an older or replayed packet says nothing about the floor
    private var theirsUntil = Long.MIN_VALUE

    /** True if I may talk now. [queued]: some of the peer's audio is still to be played. */
    fun press(now: Long, queued: Boolean): Boolean {
        if (!queued && now >= theirsUntil) talking = true
        return talking
    }

    fun release() { talking = false }

    /** An authenticated audio packet of the peer's. True if it takes the floor from me. */
    fun heard(stream: Int, seq: Int, end: Boolean, now: Long): Boolean {
        if (seq <= newest) return false
        newest = seq
        theirsUntil = if (end) now else now + SILENCE_MS
        // Both talking at once: the lower stream id keeps the floor.
        if (!talking || end || Integer.compareUnsigned(stream, mine) > 0) return false
        talking = false
        return true
    }

    companion object { const val SILENCE_MS = 500L } // a lost END must not hold the floor for ever
}
