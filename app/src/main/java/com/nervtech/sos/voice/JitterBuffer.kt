package com.nervtech.sos.voice

import java.util.TreeMap
import java.util.TreeSet

/**
 * Receiving side of one stream. [push] packets as they arrive, [pop] once every 20 ms.
 * Sizes are in 20 ms frames; the defaults are the push-to-talk ones (300 ms target, 1 s cap).
 * Not thread-safe.
 */
class JitterBuffer(private val target: Int = 15, private val cap: Int = 50) {
    private class Slot(val frame: ByteArray, val repeat: Boolean)

    private val slots = TreeMap<Int, Slot>()
    private val ends = TreeSet<Int>() // media time just after a burst's last frame
    private var head = 0              // next media time to play; also the oldest still wanted
    private var playing = false
    private var waited = 0
    private var misses = 0

    var recovered = 0; private set
    var concealed = 0; private set
    var late = 0; private set
    var skipped = 0; private set
    val depth get() = slots.size

    fun push(p: VoicePacket) {
        if (p.frames.isNotEmpty() && p.time + p.frames.size <= head) late++
        p.frames.forEachIndexed { i, f -> if (p.time + i >= head) slots[p.time + i] = Slot(f, false) }
        // The repeat belongs right before this packet; it only fills holes.
        p.prev.forEachIndexed { i, f ->
            val t = p.time - p.prev.size + i
            if (t >= head) slots.putIfAbsent(t, Slot(f, true))
        }
        if (p.end) (p.time + p.frames.size).let { if (it >= head) ends += it }
    }

    /** The frame to decode, [CONCEAL] for a missing one, or null when nothing is to be played. */
    fun pop(): ByteArray? {
        if (!playing) {
            if (slots.isEmpty()) return null
            val first = slots.firstKey()
            val complete = ends.higher(first - 1) != null
            // A burst shorter than the target whose END was lost still starts after the target time.
            if (!complete && slots.lastKey() - first + 1 < target && ++waited < target) return null
            playing = true
            head = maxOf(head, first)
            waited = 0
            misses = 0
        }
        // A stall then a flood: catch up. Counted in buffered audio, so the silence between bursts is not backlog.
        if (slots.size > cap) {
            while (slots.size > target) { slots.pollFirstEntry(); skipped++ }
            head = slots.firstKey()
            ends.headSet(head, true).clear()
        }
        val end = ends.firstOrNull()
        if (end != null && head >= end) {
            ends.remove(end)
            playing = false
            return null
        }
        // Newer audio is here, so frames still missing are lost: pass over the time already concealed while waiting.
        while (misses > 0 && slots.isNotEmpty() && !slots.containsKey(head)) { head++; misses-- }
        val slot = slots.remove(head)
        if (slot == null) {
            if (slots.isNotEmpty() && slots.firstKey() - head > target) { // the next burst: fill up again
                playing = false
                return null
            }
            // Nothing newer either: most likely late, not lost (a reliable link stalls, then floods), so hold position.
            if (slots.isEmpty()) {
                if (++misses >= GIVE_UP) { // END lost, or the link is gone
                    playing = false
                    misses = 0
                    return null
                }
            } else head++
            concealed++
            return CONCEAL
        }
        head++
        misses = 0
        if (slot.repeat) recovered++
        return slot.frame
    }

    companion object {
        val CONCEAL = ByteArray(0)
        const val GIVE_UP = 25 // 500 ms with nothing
    }
}
