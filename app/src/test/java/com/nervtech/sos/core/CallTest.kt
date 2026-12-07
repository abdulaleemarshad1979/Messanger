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

    @Test fun audioPacketFitsOneDatagram() {
        val p = user.newAudio("user@AAAAAA", "CCCCCC", "call1234", 99999, ByteArray(8 * 32), 0)
        assertTrue(p.copy(path = List(6) { "ABCDEF" }).toJson().toByteArray().size < 1400)
    }

    @Test fun splitsAmrFrames() {
        val frame = ByteArray(32).also { it[0] = 0x3C } // type 7, 12.2 kbit/s
        assertEquals(3, Amr.split(frame + frame + frame).size)
        assertEquals(1, Amr.split(frame + frame.copyOf(10)).size)
    }
}
