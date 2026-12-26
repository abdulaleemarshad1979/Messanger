package com.nervtech.sos.core

/**
 * Receiving side of one live call. Every packet also carries the previous packet's audio, so a single lost
 * packet is replaced from the next one. Also decides when the link is too weak for live audio.
 */
class AudioIn(private var windowStart: Long) {
    var got = 0; private set
    var recovered = 0; private set
    var late = 0; private set
    private var lastSeq = -1
    private var windowSeq = -1 // lastSeq when the window began
    private var played = 0     // in this window
    private var droppedBefore = 0
    private var weakWindows = 0

    /** What to play now, in order. */
    fun accept(seq: Int, data: ByteArray, prev: ByteArray): List<ByteArray> {
        if (seq <= lastSeq) { late++; return emptyList() }
        val fill = lastSeq >= 0 && seq > lastSeq + 1 && prev.isNotEmpty()
        if (lastSeq < 0) windowSeq = seq - 1 // joined mid-stream: earlier packets were never expected
        lastSeq = seq
        got++
        if (fill) recovered++
        return (if (fill) listOf(prev, data) else listOf(data)).also { played += it.size }
    }

    /**
     * True once more than [MAX_LOSS] of the audio went unheard in [WEAK_WINDOWS] windows running.
     * [dropped]: packets thrown away so far because they came too late to play. Nearby links do not lose
     * packets, they stall and then deliver a burst, so that is where their losses show.
     */
    fun weak(now: Long, dropped: Int): Boolean {
        if (now - windowStart >= WINDOW_MS) {
            val expected = lastSeq - windowSeq
            val heard = played - (dropped - droppedBefore)
            weakWindows = if (expected <= 0 || heard < expected * (1 - MAX_LOSS)) weakWindows + 1 else 0
            windowStart = now; windowSeq = lastSeq; played = 0; droppedBefore = dropped
        }
        return weakWindows >= WEAK_WINDOWS
    }

    companion object {
        const val WINDOW_MS = 5_000L
        const val WEAK_WINDOWS = 2
        const val MAX_LOSS = 0.10
    }
}
