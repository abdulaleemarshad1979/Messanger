package com.nervtech.sos.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceTest {
    private val key = "k".toByteArray()
    private val user = Router("AAAAAA", false, key)
    private val relay = Router("BBBBBB", false, key)
    private val admin = Router("CCCCCC", true, key)
    private val audio = ByteArray(5_000) { (it * 31).toByte() }
    private fun send() = user.newVoice("user@AAAAAA", audio, 0, loc = "17.000000,81.800000,5,0")

    @Test fun reassemblesOutOfOrderWithDuplicates() {
        val chunks = send()
        assertTrue(chunks.size > 1)
        val events = chunks.reversed().flatMap { c -> listOf(admin.receive(c, "l", 1), admin.receive(c, "l", 1)) }
        val done = events.filterIsInstance<Router.Event.VoiceForMe>().single()
        assertArrayEquals(audio, done.audio)
        assertEquals(chunks[0].loc, done.first.loc)
        assertEquals(done.first.id.substringBefore('.'), done.ack.ackFor)
    }

    @Test fun missingChunkMeansNoAck() {
        send().drop(1).forEach { assertTrue(admin.receive(it, "l", 1) is Router.Event.Partial) }
        assertTrue(admin.outbox.isEmpty())
    }

    @Test fun oneAckClearsEveryChunkAndLateChunksAreNotForwarded() {
        val chunks = send()
        chunks.dropLast(1).forEach { relay.receive(it, "l", 1) }
        val ack = chunks.map { admin.receive(it, "l", 1) }.filterIsInstance<Router.Event.VoiceForMe>().single().ack
        val atRelay = (relay.receive(ack, "l", 2) as Router.Event.Relayed).packet
        assertTrue(relay.outbox.isEmpty())
        assertEquals(ack.id, (relay.receive(chunks.last(), "l", 3) as Router.Event.Relayed).packet.id)
        assertTrue(user.receive(atRelay, "l", 3) is Router.Event.AckForMe)
        assertTrue(user.outbox.isEmpty())
    }

    @Test fun packetsStayUnderOneDatagram() {
        val p = send()[0].copy(path = List(Router.MAX_HOPS + 1) { "ABCDEF" })
        assertTrue("${p.toJson().length}", p.toJson().toByteArray().size < 1400)
    }

    @Test fun rejectsHostileChunkIds() {
        val bad = send()[0].copy(id = "../../x.0").signed(key)
        assertEquals("bad voice chunk", (admin.receive(bad, "l", 1) as Router.Event.Drop).reason)
    }

    @Test fun callClipReachesOnlyTheOtherEnd() {
        val clip = admin.newVoice("admin@CCCCCC", audio, 0, target = "AAAAAA", callId = "call1")
        val other = Router("DDDDDD", true, key)
        assertTrue("another admin only passes it on", other.receive(clip[0], "l", 1) is Router.Event.Relayed)
        val relayed = clip.map { (relay.receive(it, "l", 1) as Router.Event.Relayed).packet }
        val got = relayed.map { user.receive(it, "l", 1) }.filterIsInstance<Router.Event.VoiceForMe>().single()
        assertEquals("call1", got.callId)
        assertArrayEquals(audio, got.audio)
        val ack = (relay.receive(got.ack, "l", 2) as Router.Event.Relayed).packet
        assertTrue(admin.receive(ack, "l", 2) is Router.Event.AckForMe)
        assertTrue(admin.outbox.isEmpty() && relay.outbox.isEmpty())
    }

    @Test fun sosIsReSentBeforeAWaitingClip() {
        send()
        val sos = user.newSos("user@AAAAAA", "help", 0)
        assertEquals(sos.id, user.due(Router.FIRST_RESEND_MS)[0].packet.id)
        assertEquals(sos.id, user.pendingFor("new")[0].id)
    }
}
