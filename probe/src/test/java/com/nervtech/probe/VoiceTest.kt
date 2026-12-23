package com.nervtech.probe

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class VoiceTest {
    private val key = ByteArray(16) { it.toByte() }

    private fun frame(t: Int) = ByteArray(30) { t.toByte() }

    /** Packet [n] of a burst of 3-frame packets starting at media time 100, carrying packet n-1 as its repeat. */
    private fun packet(n: Int, end: Boolean = false) = VoicePacket(
        stream = 7, seq = n, time = 100 + 3 * n, frames = List(3) { frame(100 + 3 * n + it) },
        prev = if (n == 0) emptyList() else List(3) { frame(97 + 3 * n + it) }, start = n == 0, end = end,
    )

    /** Pops until the buffer goes quiet: the media time of each frame played, -1 for a concealed one. */
    private fun JitterBuffer.drain(): List<Int> {
        val out = ArrayList<Int>()
        repeat(500) {
            val f = pop()
            if (f != null) out += if (f === JitterBuffer.CONCEAL) -1 else f[0].toInt() and 255
        }
        return out
    }

    private fun buffer(vararg packets: VoicePacket) = JitterBuffer(target = 6).also { b -> packets.forEach(b::push) }

    @Test fun packetRoundTripIs214Bytes() {
        val sealed = packet(1, end = true).seal(key)
        assertEquals(214, sealed.size)
        val p = VoicePacket.open(sealed, key)!!
        assertEquals(listOf(7, 1, 103), listOf(p.stream, p.seq, p.time))
        assertEquals(true to false, p.end to p.start)
        assertArrayEquals(frame(103), p.frames[0])
        assertArrayEquals(frame(102), p.prev[2])
    }

    @Test fun rejectsTamperingButNotARelayLoweringTheHopLimit() {
        val sealed = packet(1).seal(key)
        fun changed(i: Int) = sealed.copyOf().also { it[i] = (it[i] + 1).toByte() }
        assertNotNull(VoicePacket.open(changed(2), key)) // hop
        for (i in listOf(1, 3, 7, 11, 15, 16, sealed.size - 1)) assertNull("byte $i", VoicePacket.open(changed(i), key))
        assertNull(VoicePacket.open(sealed, ByteArray(16)))
        assertNull(VoicePacket.open(sealed.copyOf(20), key))
        assertNull(VoicePacket.open("{}".toByteArray(), key))
    }

    @Test fun reorderedPacketsPlayInOrderAndStopAtEnd() {
        val b = buffer(packet(1), packet(0), packet(2, end = true))
        assertEquals((100..108).toList(), b.drain())
        assertEquals(0, b.concealed + b.recovered)
        b.push(packet(1)) // arrives again after the burst ended
        assertEquals(emptyList<Int>(), b.drain())
        assertEquals(1, b.late)
    }

    @Test fun oneLostPacketComesBackFromTheRepeat() {
        val b = buffer(packet(0), packet(2, end = true))
        assertEquals((100..108).toList(), b.drain())
        assertEquals(3, b.recovered)
    }

    @Test fun twoLostPacketsAreConcealedInPartOnly() {
        val b = buffer(packet(0), packet(3, end = true))
        assertEquals(listOf(100, 101, 102, -1, -1, -1, 106, 107, 108, 109, 110, 111), b.drain())
    }

    @Test fun lostEndGoesQuietAfterHalfASecond() {
        val b = buffer(packet(0), packet(1))
        assertEquals((100..105).toList() + List(JitterBuffer.GIVE_UP - 1) { -1 }, b.drain())
    }

    @Test fun burstShorterThanTheTargetStillPlays() {
        assertEquals((100..102).toList(), buffer(packet(0, end = true)).drain())
        assertEquals((100..102).toList(), buffer(packet(0)).drain().filter { it >= 0 }) // END lost too
    }

    @Test fun aBacklogIsSkippedNotPlayedLate() {
        val b = JitterBuffer(target = 6, cap = 12)
        (0..9).forEach { b.push(packet(it, end = it == 9)) }
        val played = b.drain()
        assertEquals((124..129).toList(), played)
        assertEquals(24, b.skipped)
    }

    @Test fun theNextBurstRefillsInsteadOfConcealingTheSilence() {
        val b = buffer(packet(0), packet(20, end = true))
        val played = b.drain()
        assertEquals((100..102).toList() + (157..162).toList(), played.filter { it != -1 })
        assertEquals(0, b.concealed)
    }
}
