package com.nervtech.sos.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CallTest {
    private val key = "k".toByteArray()
    private val user = Router("AAAAAA", false, key)
    private val relay = Router("BBBBBB", false, key)
    private val admin = Router("CCCCCC", true, key)

    private fun forward(p: Packet) = (relay.receive(p, "l", 1) as Router.Event.Relayed).packet

    @Test fun ringCrossesRelayToAdminAndAcceptComesBack() {
        val ring = user.newSignal("user@AAAAAA", Router.RING, Router.ANY_ADMIN, "call1", 0)
        val got = admin.receive(forward(ring), "l", 1) as Router.Event.CallSignal
        assertEquals("call1" to Router.RING, got.callId to got.action)
        assertEquals("AAAAAA", got.from)
        val accept = admin.newSignal("admin@CCCCCC", Router.ACCEPT, got.from, "call1", 1)
        assertEquals(Router.ACCEPT, (user.receive(forward(accept), "l", 2) as Router.Event.CallSignal).action)
        assertTrue("answered ring stops repeating", relay.outbox.keys.none { it.contains("call1.${Router.RING}") })
    }

    @Test fun oneAdminDecliningDoesNotCutTheAnsweredCall() {
        val other = Router("DDDDDD", true, key)
        val ring = user.newSignal("user@AAAAAA", Router.RING, Router.ANY_ADMIN, "call1", 0)
        val got = other.receive(forward(ring), "l", 1) as Router.Event.CallSignal
        assertEquals(ring.id, got.ack!!.ackFor)
        forward(other.newSignal("admin@DDDDDD", Router.END, "AAAAAA", "call1", 1))
        assertTrue(forward(user.newAudio("user@AAAAAA", "CCCCCC", "call1", 0, byteArrayOf(1), 2)).path.size == 2)
        val taken = user.newSignal("user@AAAAAA", Router.TAKEN, Router.ANY_ADMIN, "call1", 3, "CCCCCC")
        val at = other.receive(forward(taken), "l", 3) as Router.Event.CallSignal
        assertEquals(Router.TAKEN to "CCCCCC", at.action to at.chosen)
    }

    @Test fun busyAdminPassesTheRingOn() {
        admin.busy = true
        val ring = user.newSignal("user@AAAAAA", Router.RING, Router.ANY_ADMIN, "call1", 0)
        assertTrue(admin.receive(ring, "l", 1) is Router.Event.Relayed)
    }

    @Test fun audioIsForwardedOnceAndNeverStored() {
        val audio = user.newAudio("user@AAAAAA", "CCCCCC", "call1", 0, byteArrayOf(1, 2, 3), 0)
        val fwd = forward(audio)
        assertEquals("duplicate", (relay.receive(audio, "l", 1) as Router.Event.Drop).reason)
        val got = admin.receive(fwd, "l", 1) as Router.Event.CallAudio
        assertArrayEquals(byteArrayOf(1, 2, 3), got.data)
        assertEquals(0, got.seq)
        assertTrue(user.outbox.isEmpty() && relay.outbox.isEmpty() && admin.outbox.isEmpty())
    }

    @Test fun hangUpStopsAudioAndRingEverywhere() {
        forward(user.newSignal("user@AAAAAA", Router.RING, "CCCCCC", "call1", 0))
        val end = user.newSignal("user@AAAAAA", Router.END, "CCCCCC", "call1", 1)
        forward(end)
        assertEquals(listOf(end.key), relay.outbox.keys.toList())
        assertEquals(listOf(end.key), user.outbox.keys.toList())
        val late = user.newAudio("user@AAAAAA", "CCCCCC", "call1", 9, byteArrayOf(1), 2)
        assertEquals("call ended", (relay.receive(late, "l", 2) as Router.Event.Drop).reason)
    }

    @Test fun ownHangUpsCanBeRepeatedAfterLogout() {
        user.newSignal("user@AAAAAA", Router.RING, "CCCCCC", "call1", 0)
        val end = user.newSignal("user@AAAAAA", Router.END, "CCCCCC", "call1", 1)
        forward(end)
        assertEquals(listOf(end), user.hangUps())
        assertTrue("a relay does not repeat another phone's hang-up as its own", relay.hangUps().isEmpty())
    }

    @Test fun clipNotKeptIsHandledAgainWhenResent() {
        val chunks = user.newVoice("user@AAAAAA", ByteArray(10), 0, "v1", target = "CCCCCC", callId = "call1")
        fun deliver() = chunks.map { admin.receive(it, "l", 1) }.last()
        assertTrue(deliver() is Router.Event.VoiceForMe)
        admin.discardAck("v1")
        assertTrue(deliver() is Router.Event.VoiceForMe)
    }

    @Test fun audioPacketFitsOneDatagram() {
        val full = ByteArray(AudioFrames.MAX_BYTES) { -1 } // base64 of this is all '/', which Android's JSON escapes
        val p = user.newAudio("a-rather-long-user-name@AAAAAA", "CCCCCC", "call1234", 99999, full, 1_798_000_000_000, full)
        val escapes = p.msg.count { it == '/' } / 32 // the JVM's JSON does not; real audio is about 1 '/' in 64
        assertTrue(p.copy(path = List(6) { "ABCDEF" }).toJson().toByteArray().size + escapes < 1400)
    }

    @Test fun splitsAmrFrames() {
        val frame = ByteArray(32).also { it[0] = 0x3C } // type 7, 12.2 kbit/s
        assertEquals(3, Amr.split(frame + frame + frame).size)
        assertEquals(1, Amr.split(frame + frame.copyOf(10)).size)
    }

    private fun b(i: Int) = byteArrayOf(i.toByte())
    /** Plays packets 0 until [n], except those [lost]; returns what was heard. */
    private fun play(rx: AudioIn, n: Int, lost: (Int) -> Boolean) =
        (0 until n).filterNot(lost).flatMap { rx.accept(it, b(it), if (it == 0) b(0).copyOf(0) else b(it - 1)) }.map { it[0].toInt() }

    @Test fun singleLostPacketsAreRecoveredInOrder() {
        val rx = AudioIn(0)
        assertEquals((0 until 40).toList(), play(rx, 40) { it % 4 == 2 })
        assertEquals(10, rx.recovered)
        assertTrue("a late copy is not played", rx.accept(3, b(3), b(2)).isEmpty())
    }

    @Test fun previousAudioSurvivesTheWire() {
        val p = Packet.fromJson(user.newAudio("user@AAAAAA", "CCCCCC", "call1", 1, b(8), 0, b(7)).toJson())!!
        assertArrayEquals(b(7), (admin.receive(p, "l", 1) as Router.Event.CallAudio).prev)
    }

    @Test fun weakLinkNeedsTwoBadWindows() {
        fun feed(rx: AudioIn, from: Int, lost: (Int) -> Boolean) =
            (from until from + 31).filterNot(lost).forEach { rx.accept(it, b(0), b(0)) }
        val good = AudioIn(0)
        feed(good, 0) { it % 5 == 2 } // 20 % lost, all single: nothing unheard
        assertTrue(!good.weak(5_000, 0))
        feed(good, 31) { it % 31 in 10..20 } // one bad window is forgiven
        assertTrue(!good.weak(10_000, 0))
        feed(good, 62) { false }
        assertTrue(!good.weak(15_000, 0))
        val stalled = AudioIn(0) // a reliable link: nothing missing, but much came too late to play
        feed(stalled, 0) { false }; assertTrue(!stalled.weak(5_000, 8))
        feed(stalled, 31) { false }; assertTrue(stalled.weak(10_000, 16))
        val dead = AudioIn(0)
        assertTrue(!dead.weak(5_000, 0))
        assertTrue("nothing heard at all", dead.weak(10_000, 0))
    }

    @Test fun switchToPushToTalkReachesTheOtherEnd() {
        val sig = user.newSignal("user@AAAAAA", Router.PTT, "CCCCCC", "call1", 0)
        assertEquals(Router.PTT, (admin.receive(forward(sig), "l", 1) as Router.Event.CallSignal).action)
    }
}
