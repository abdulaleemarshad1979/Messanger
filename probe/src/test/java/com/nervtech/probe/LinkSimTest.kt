package com.nervtech.probe

import org.junit.Assert.assertEquals
import com.nervtech.sos.voice.JitterBuffer
import com.nervtech.sos.voice.VoicePacket
import org.junit.Test
import java.nio.ByteBuffer
import java.util.PriorityQueue
import kotlin.random.Random

/**
 * The real packet, encryption and jitter buffer over simulated links, on a virtual clock. No radio, no codec, no audio
 * hardware: link delays, loss and stalls are assumptions. Gates are the push-to-talk ones of docs/VOICE_PROTOCOL.md 5.
 */
class LinkSimTest {
    private val a = Session()
    private val b = Session()

    init { check(a.accept(b.hello) && b.accept(a.hello)) }

    /** Arrival times of a packet sent at [at] (none = lost, two = duplicated). */
    private fun interface Link { fun arrivals(at: Long, packet: Int): List<Long> }

    private class Burst(val start: Long, val ms: Long)

    /** [linkGap]: the longest run of packets the link itself lost, in ms of speech. */
    private class Result(val unheard: Double, val longestGap: Long, val p95: Long, val linkGap: Long = 0) {
        val passes get() = unheard <= 10.0 && longestGap <= 1000 && p95 <= 1000
    }

    private fun run(link: Link, bursts: List<Burst> = (0 until 20).map { Burst(it * 4000L, 3000) }): Result {
        class Flight(val at: Long, val order: Int, val bytes: ByteArray)
        val air = PriorityQueue<Flight>(compareBy<Flight> { it.at }.thenBy { it.order })
        val sent = ArrayList<Int>()
        var seq = 0
        var order = 0
        var lost = 0
        var linkLost = 0
        // Sender, as Talk does it: 3 frames a packet, held until the next frame so the last can carry END.
        for (burst in bursts) {
            val first = (burst.start / 20).toInt()
            val packets = (first until first + (burst.ms / 20).toInt()).chunked(3)
            var prev = emptyList<ByteArray>()
            packets.forEachIndexed { i, times ->
                val frames = times.map { ByteBuffer.allocate(30).putInt(it).array() }
                val end = i == packets.lastIndex
                val at = (times.last() + if (end) 1 else 2) * 20L
                val bytes = VoicePacket(1, seq, times.first(), frames, prev, start = i == 0, end = end).seal(a.sendKey!!)
                val arrivals = link.arrivals(at, seq)
                lost = if (arrivals.isEmpty()) lost + 1 else 0
                linkLost = maxOf(linkLost, lost)
                arrivals.forEach { air += Flight(it, order++, bytes) }
                prev = frames
                sent += times
                seq++
            }
        }
        val jitter = JitterBuffer()
        val played = HashMap<Int, Long>()
        var now = 0L
        val until = bursts.last().let { it.start + it.ms } + 20_000
        while (now < until) {
            while (air.isNotEmpty() && air.peek()!!.at <= now) jitter.push(VoicePacket.open(air.poll()!!.bytes, b.receiveKey!!)!!)
            if (now % 20 == 0L) jitter.pop()?.takeIf { it !== JitterBuffer.CONCEAL }?.let {
                val t = ByteBuffer.wrap(it).int
                check(played.put(t, now - t * 20L) == null) { "frame $t played twice" }
            }
            now++
        }
        var gap = 0
        var longest = 0
        sent.forEach { if (it in played) gap = 0 else longest = maxOf(longest, ++gap) }
        val delays = played.values.sorted()
        return Result(
            100.0 * sent.count { it !in played } / sent.size, longest * 20L,
            if (delays.isEmpty()) Long.MAX_VALUE else delays[(delays.size * 95 + 99) / 100 - 1],
            linkLost * 60L,
        )
    }

    /** [hops] radio hops, each losing [loss] of packets and taking 40-80 ms. */
    private fun random(loss: Double, hops: Int, rnd: Random) = Link { at, _ ->
        var t = at
        for (h in 1..hops) {
            if (rnd.nextDouble() < loss) return@Link emptyList()
            t += 40 + rnd.nextLong(40)
        }
        listOf(t)
    }

    /** Losses come in runs of [mean] packets on average; [loss] of all packets in total. */
    private fun bursty(loss: Double, mean: Double, rnd: Random): Link {
        var bad = false
        return Link { at, _ ->
            bad = rnd.nextDouble() < if (bad) 1 - 1 / mean else loss / (mean * (1 - loss))
            if (bad) emptyList() else listOf(at + 40 + rnd.nextLong(40))
        }
    }

    /** What Nearby BYTES does: nothing lost or reordered, but every [every] ms it holds everything for [stall] ms. */
    private fun stalling(stall: Long, every: Long, phase: Long): Link {
        var last = 0L
        return Link { at, _ ->
            val into = (at + phase) % every
            val t = maxOf(last, at + 50 + if (into < stall) stall - into else 0)
            last = t
            listOf(t)
        }
    }

    private fun jumbled(spread: Long, rnd: Random) = Link { at, _ ->
        val t = at + 40 + rnd.nextLong(spread)
        if (rnd.nextDouble() < 0.05) listOf(t, t + 30) else listOf(t)
    }

    @Test fun pushToTalkOverBadLinks() {
        val failed = ArrayList<String>()
        fun report(name: String, gated: Boolean, make: (Random) -> Link) {
            val runs = (1..20).map { run(make(Random(it))) }
            val worst = Result(runs.map { it.unheard }.average(), runs.maxOf { it.longestGap }, runs.maxOf { it.p95 }, runs.maxOf { it.linkGap })
            println(
                "SIM %-34s unheard=%5.1f%% longest_gap=%5dms link_lost_run=%5dms delay_p95=%5dms %s".format(
                    java.util.Locale.US, name, worst.unheard, worst.longestGap, worst.linkGap, worst.p95,
                    if (worst.passes) "PASS" else if (gated) "FAIL" else "fail (not gated)",
                )
            )
            if (gated && !worst.passes) failed += name
        }
        for (hops in 1..3) for (p in listOf(0, 2, 5, 10, 20)) // 20 % a hop is past the 10 % gate by definition
            report("$hops hop, $p% random loss each", p * hops <= 10) { random(p / 100.0, hops, it) }
        // Not gated: the channel's own worst dropout is over 1 s, and a repeat cannot bring back a run of packets.
        for (p in listOf(5, 10)) report("$p% loss in runs of 3", false) { bursty(p / 100.0, 3.0, it) }
        for (s in listOf(200L, 500L, 1000L, 2000L))
            report("reliable link, ${s} ms stall / 5 s", s <= 500) { stalling(s, 5000, it.nextLong(5000)) }
        // Nothing is lost on such a link, so up to the 1 s cap nothing may go unheard.
        assertEquals(0.0, (1..20).maxOf { run(stalling(500, 5000, Random(it).nextLong(5000))).unheard }, 0.0)
        report("reorder 0-250 ms, 5% duplicates", true) { jumbled(250, it) }
        assertEquals(emptyList<String>(), failed)
    }

    @Test fun lostStartOrEndDoesNotEatTheNextBurst() {
        // Release, press again 200 ms later. 3 s bursts are 50 packets each: 0, 49 and 50 are START, END, START.
        val quick = listOf(Burst(0, 3000), Burst(3200, 3000))
        for (dropped in listOf(0, 49, 50)) {
            val r = run({ at, i -> if (i == dropped) emptyList() else listOf(at + 50) }, quick)
            println("SIM lost packet $dropped, quick re-press: unheard=%.1f%% longest_gap=${r.longestGap}ms".format(java.util.Locale.US, r.unheard))
            // The repeat covers any single packet but a burst's last one, whose 3 frames (1 % here) are gone.
            assertEquals("dropping packet $dropped", if (dropped == 49) 1.0 else 0.0, r.unheard, 0.0)
        }
    }
}
