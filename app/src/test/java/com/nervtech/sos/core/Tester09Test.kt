package com.nervtech.sos.core

import com.nervtech.sos.core.Router.Event
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Adversarial tests for 0.9. */
class Tester09Test {
    private val key = "k".toByteArray()
    private val user = Router("AAAAAA", false, key)
    private val relay = Router("BBBBBB", true, key) // an admin in the middle of the path
    private val far = Router("CCCCCC", false, key)

    private fun b(i: Int) = byteArrayOf(i.toByte())
    private fun audio(n: Int) = ByteArray(n) { (it * 7).toByte() }
    private fun AudioIn.feed(seq: Int) = accept(seq, b(seq), if (seq == 0) ByteArray(0) else b(seq - 1)).map { it[0].toInt() }
    private fun pass(p: Packet, at: Long = 1) = (relay.receive(p, "a", at) as Event.Relayed).packet

    @Test fun reorderedPacketsNeverPlayTwice() {
        val rx = AudioIn(0)
        val heard = listOf(0, 2, 1, 1, 3, 3, 5, 4, 6).flatMap { rx.feed(it) }
        assertEquals((0..6).toList(), heard)
    }

    @Test fun burstLossRecoversOnlyTheLastOne() {
        val rx = AudioIn(0)
        assertEquals(listOf(0, 1, 4, 5), listOf(0, 1, 5).flatMap { rx.feed(it) })
        assertEquals(1, rx.recovered)
    }

    @Test fun joiningMidStreamIsNotCountedAsLoss() {
        val rx = AudioIn(0)
        (500 until 531).forEach { rx.accept(it, b(0), b(0)) }
        assertTrue(!rx.weak(5_000, 0))
        (531 until 562).forEach { rx.accept(it, b(0), b(0)) }
        assertTrue(!rx.weak(10_000, 0))
    }

    @Test fun burstsOfThreeTurnTheLinkWeak() {
        val rx = AudioIn(0)
        var seq = 0
        var weak = false
        for (w in 1..2) {
            repeat(31) { if (seq % 10 !in 3..5) rx.accept(seq, b(0), b(0)); seq++ }
            weak = rx.weak(w * 5_000L, 0)
        }
        assertTrue(weak)
    }

    private fun signed(type: String, id: String, msg: String, to: String) = Packet(
        id = id, type = type, sender = "x@AAAAAA", createdAt = 0, expiresAt = 60_000, hops = 5,
        msg = msg, path = listOf("AAAAAA"), to = to,
    ).signed(key)

    @Test fun hostileButSignedPacketsNeverThrow() {
        val rx = Router("CCCCCC", true, key)
        val voice = listOf(
            "v.0" to "", "v.1" to ":", "v.2" to "0:AAAA", "v.3" to "-1:AAAA", "v.4" to "65:AAAA",
            "v.5" to "99999999999:AAAA", "v.6" to "1:!!!", "../x.0" to "1:AAAA", "v.99" to "1:AAAA", "v" to "1:AAAA",
        )
        for ((id, msg) in voice) assertTrue("$id $msg", rx.receive(signed(Packet.VOICE, id, msg, "CCCCCC"), "l", 1) is Event.Drop)
        listOf("", "CCCCCC", "CCCCCC:", "CCCCCC:AAAA", "CCCCCC:!.!", "CCCCCC:AA.AA.AA").forEachIndexed { i, msg ->
            assertTrue(msg, rx.receive(signed(Packet.AUDIO, "c.AAAAAA.$i", msg, "CCCCCC"), "l", 1) is Event.Drop)
        }
        assertTrue(rx.receive(signed(Packet.AUDIO, "c.AAAAAA.x", "CCCCCC:AAAA.AAAA", "CCCCCC"), "l", 1) is Event.Drop)
        assertTrue(rx.receive(signed(Packet.CALL, "c.boom.AAAAAA", "boom:x", "CCCCCC"), "l", 1) is Event.Drop)
    }

    @Test fun amrSplitSurvivesGarbage() {
        val r = Random(1)
        repeat(5_000) {
            val raw = r.nextBytes(r.nextInt(0, 200))
            assertTrue(Amr.split(raw).sumOf { it.size } <= raw.size)
        }
    }

    @Test fun callClipCrossesAnAdminRelayUntouched() {
        val clip = user.newVoice("u@AAAAAA", audio(3_000), 0, target = "CCCCCC", callId = "call1")
        val events = clip.map { far.receive(pass(it), "b", 2) }
        assertEquals("call1", events.filterIsInstance<Event.VoiceForMe>().single().callId)
        clip.forEach { p ->
            val worst = p.copy(path = List(6) { "ABCDEF" }, loc = "17.000000,81.800000,5000,1798000000000")
            assertTrue("${worst.toJson().length}", worst.toJson().toByteArray().size < 1400)
        }
    }

    @Test fun twoInterleavedClipsBothArrive() {
        val one = user.newVoice("u@AAAAAA", audio(2_000), 0, "one", target = "CCCCCC", callId = "call1")
        val two = user.newVoice("u@AAAAAA", audio(1_500), 0, "two", target = "CCCCCC", callId = "call1")
        val mixed = (0 until maxOf(one.size, two.size)).flatMap { listOfNotNull(two.getOrNull(it), one.getOrNull(it)) }
        val done = mixed.map { far.receive(it, "a", 1) }.filterIsInstance<Event.VoiceForMe>()
        assertEquals(setOf("one", "two"), done.map { it.ack.ackFor }.toSet())
        done.forEach { assertTrue(user.receive(it.ack, "b", 2) is Event.AckForMe) }
        assertTrue(user.outbox.isEmpty())
    }

    @Test fun lostAckIsHandedBackByReceiverThenRelay() {
        val clip = user.newVoice("u@AAAAAA", audio(1_000), 0, "v1", target = "CCCCCC", callId = "call1")
        val ack = clip.map { far.receive(pass(it), "b", 1) }.filterIsInstance<Event.VoiceForMe>().single().ack
        // lost between receiver and relay: the relay re-sends its stored chunks
        val again = relay.due(1 + Router.FIRST_RESEND_MS).map { far.receive(it.packet, "b", 5_001) }
        assertTrue(again.all { it is Event.Relayed && it.packet.id == ack.id })
        pass(ack, 5_002) // reaches the relay, then lost on the way to the sender
        assertTrue(relay.outbox.isEmpty())
        val back = relay.receive(user.due(Router.FIRST_RESEND_MS)[0].packet, "a", 5_003) as Event.Relayed
        assertTrue(user.receive(back.packet, "b", 5_004) is Event.AckForMe)
        assertTrue(user.outbox.isEmpty())
    }

    @Test fun lostChunkIsFilledByTheReSend() {
        val clip = user.newVoice("u@AAAAAA", audio(3_000), 0, "v2", target = "CCCCCC", callId = "call1")
        clip.filterIndexed { i, _ -> i != 2 }.forEach { assertTrue(far.receive(pass(it), "b", 1) is Event.Partial) }
        val done = user.due(Router.FIRST_RESEND_MS).mapNotNull { d ->
            (relay.receive(d.packet, "a", 5_001) as? Event.Relayed)?.let { far.receive(it.packet, "b", 5_002) }
        }.filterIsInstance<Event.VoiceForMe>().single()
        assertArrayEquals(audio(3_000), done.audio)
    }

    @Test fun bothSidesSwitchToPttAtOnce() {
        val a = user.newSignal("u@AAAAAA", Router.PTT, "CCCCCC", "call1", 0)
        val c = far.newSignal("c@CCCCCC", Router.PTT, "AAAAAA", "call1", 0)
        assertEquals("AAAAAA", (far.receive(pass(a), "b", 1) as Event.CallSignal).from)
        val atRelay = (relay.receive(c, "b", 1) as Event.Relayed).packet
        assertEquals("CCCCCC", (user.receive(atRelay, "a", 1) as Event.CallSignal).from)
    }

    @Test fun sosGoesFirstAtSenderAndRelayEvenBehindClips() {
        val plain = Router("DDDDDD", false, key)
        val clip = user.newVoice("u@AAAAAA", audio(20_000), 0, target = "CCCCCC", callId = "call1")
        val sos = user.newSos("u@AAAAAA", "help", 0)
        (clip + sos).forEach { plain.receive(it, "a", 1) }
        assertEquals(sos.id, user.due(Router.FIRST_RESEND_MS)[0].packet.id)
        assertEquals(sos.id, plain.due(1 + Router.FIRST_RESEND_MS)[0].packet.id)
        assertEquals(sos.id, plain.pendingFor("new")[0].id)
    }
}
