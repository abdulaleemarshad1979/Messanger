package com.nervtech.sos.core

import com.nervtech.sos.voice.VoicePacket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Live voice through relay phones: real Router, VoiceRelay, VoicePath and VoicePacket over links held in memory. */
class VoiceRelayTest {
    private class Phone(val id: String, val old: Boolean = false) {
        val router = Router(id, false, "k".toByteArray())
        val links = LinkedHashMap<String, Phone>() // my link name -> neighbour
        val signals = ArrayList<Router.Event.CallSignal>()
        var path: VoicePath? = null
        val audio = ArrayList<VoicePacket>()
        var binarySeen = 0
        var key = ByteArray(0)
    }

    private var now = 1L
    private val queue = ArrayDeque<() -> Unit>()

    private fun connect(vararg chain: Phone) = chain.toList().zipWithNext().forEach { (a, b) -> a.links["n:${b.id}"] = b; b.links["n:${a.id}"] = a }
    private fun cut(a: Phone, b: Phone) {
        a.links.remove("n:${b.id}"); b.links.remove("n:${a.id}")
        a.router.linkDown("n:${b.id}"); b.router.linkDown("n:${a.id}")
    }

    private fun run() { while (queue.isNotEmpty()) queue.removeFirst()() }

    private fun signal(from: Phone, p: Packet, to: String?, except: String = "") {
        from.links.filterKeys { if (to != null) it == to else it != except }.values.forEach { next ->
            queue += { onSignal(next, Packet.fromJson(p.toJson())!!, "n:${from.id}") }
        }
    }

    private fun onSignal(at: Phone, p: Packet, from: String) {
        // 0.19 and earlier drop a CALL action they do not know.
        if (at.old && p.msg.startsWith("${Router.PROBE}:")) return
        when (val e = at.router.receive(p, from, now)) {
            is Router.Event.Relayed -> signal(at, e.packet, e.to, from)
            is Router.Event.CallSignal -> at.signals += e
            else -> Unit
        }
    }

    private fun voice(from: Phone, data: ByteArray, link: String) {
        val next = from.links[link] ?: return
        queue += { onVoice(next, data, "n:${from.id}") }
    }

    private fun onVoice(at: Phone, data: ByteArray, from: String) {
        at.binarySeen++
        if (at.old) return // 0.19 hands it to its own call only, never to another link
        at.router.voice.forward(data, from)?.let { return voice(at, data, it) }
        val path = at.path ?: return
        val reply = path.receive(data, from, now) ?: return
        VoicePacket.open(data, at.key)?.takeIf { it.type == VoicePacket.AUDIO }?.let { at.audio += it }
        if (reply.isNotEmpty()) voice(at, reply, from)
    }

    /** What Call does when [callee] presses accept, up to the answer of the check. */
    private fun check(caller: Phone, callee: Phone, call: String = "call1") {
        val a = Crypto.newKeyPair()
        val c = Crypto.newKeyPair()
        signal(caller, caller.router.newSignal("u@${caller.id}", Router.RING, callee.id, call, now, publicKey = Crypto.encode(a.public), voice = 2), null)
        run()
        val ring = callee.signals.single { it.action == Router.RING }
        val ck = Crypto.callKeys(c, ring.publicKey, call)!!
        callee.key = ck.receive
        callee.path = VoicePath(call, false, ck.send, ck.receive, callee.router.voice.toCaller(call)!!)
        val probe = callee.router.newSignal("c@${callee.id}", Router.PROBE, caller.id, call, now, publicKey = Crypto.encode(c.public))
        signal(callee, probe, callee.router.route(caller.id))
        run()
        caller.signals.firstOrNull { it.action == Router.PROBE }?.let {
            val ak = Crypto.callKeys(a, it.publicKey, call)!!
            caller.key = ak.receive
            caller.path = VoicePath(call, true, ak.send, ak.receive)
        }
        voice(callee, callee.path!!.ping(), callee.path!!.link)
        run()
    }

    private fun speak(from: Phone, seq: Int): ByteArray {
        val path = from.path!!
        val other = VoicePacket(path.stream, seq, seq * 3, listOf(byteArrayOf(seq.toByte())))
        return other.seal(path.sendKey)
    }

    private val a = Phone("AAAAAA")
    private val b = Phone("BBBBBB")
    private val c = Phone("CCCCCC")
    private val d = Phone("DDDDDD")
    private val e = Phone("EEEEEE")

    private fun talkBothWays(caller: Phone, callee: Phone) {
        voice(caller, speak(caller, 0), caller.path!!.link)
        voice(callee, speak(callee, 0), callee.path!!.link)
        run()
        assertArrayEquals(byteArrayOf(0), callee.audio.single().frames.single())
        assertArrayEquals(byteArrayOf(0), caller.audio.single().frames.single())
    }

    @Test fun threePhoneChainCarriesVoiceTheRelayCannotRead() {
        connect(a, b, c)
        check(a, c)
        assertTrue(c.path!!.answered)
        talkBothWays(a, c)
        assertNull(b.path) // the relay holds no key
        assertNull(VoicePacket.open(speak(a, 1), ByteArray(32)))
    }

    @Test fun fourPhoneChain() {
        connect(a, b, d, c)
        check(a, c)
        assertTrue(c.path!!.answered)
        talkBothWays(a, c)
    }

    @Test fun oldRelayInTheMiddleFailsTheCheck() {
        val old = Phone("BBBBBB", old = true)
        connect(a, old, c)
        check(a, c)
        assertNull("the probe is not passed on", a.path)
        assertTrue(!c.path!!.answered)
        // the call itself still gets through it
        signal(c, c.router.newSignal("c@CCCCCC", Router.ACCEPT, a.id, "call1", now), c.router.route(a.id))
        run()
        assertNotNull(a.signals.singleOrNull { it.action == Router.ACCEPT })
    }

    @Test fun aRelayThatDisconnectsIsNoticedAtBothEnds() {
        connect(a, b, c)
        check(a, c)
        cut(b, c)
        now += VoicePath.LOST_MS + 1
        voice(a, a.path!!.ping(), a.path!!.link)
        voice(c, c.path!!.ping(), c.path!!.link)
        run()
        assertTrue(a.path!!.lost(now) && c.path!!.lost(now))
    }

    @Test fun pingsKeepTheLivePathAlive() {
        connect(a, b, c)
        check(a, c)
        now += VoicePath.LOST_MS + 1
        voice(a, a.path!!.ping(), a.path!!.link)
        voice(c, c.path!!.ping(), c.path!!.link)
        run()
        assertTrue(!a.path!!.lost(now) && !c.path!!.lost(now))
    }

    @Test fun duplicatesAreForwardedOnceAndNeverFlooded() {
        connect(a, b, c)
        connect(b, e) // a third neighbour of the relay, not on the path
        check(a, c)
        val atE = e.binarySeen
        val atC = c.binarySeen
        val packet = speak(a, 0)
        repeat(3) { voice(a, packet, "n:BBBBBB") }
        run()
        assertEquals(atC + 1, c.binarySeen)
        assertEquals("never to a neighbour off the path", atE, e.binarySeen)
        assertNull("wrong way in", b.router.voice.forward(speak(a, 1), "n:EEEEEE"))
        assertNull("unknown stream", b.router.voice.forward(VoicePacket(12345, 0, 0, emptyList()).seal(ByteArray(32)), "n:AAAAAA"))
        assertNull("noise", b.router.voice.forward(byteArrayOf(VoicePacket.MAGIC, 1, 2), "n:AAAAAA"))
    }

    @Test fun aReplayedPacketDoesNotProveThePathIsStillThere() {
        connect(a, b, c)
        check(a, c)
        val ping = a.path!!.ping()
        assertNotNull(c.path!!.receive(ping, "n:BBBBBB", now))
        c.path!!.receive(ping, "n:BBBBBB", now + 60_000)
        assertTrue(c.path!!.lost(now + 60_000))
    }

    @Test fun relayForgetsOldCallsSoMemoryStaysBounded() {
        val relay = VoiceRelay()
        repeat(VoiceRelay.MAX_CALLS + 1) { relay.ring("call$it", "n:x") }
        assertNull(relay.toCaller("call0"))
        assertEquals("n:x", relay.toCaller("call1"))
    }

    @Test fun aRingOverWifiTeachesNoVoicePath() {
        val ring = a.router.newSignal("u@AAAAAA", Router.RING, c.id, "call1", now)
        c.router.receive(ring, Router.LAN_LINK, now)
        assertNull(c.router.voice.toCaller("call1"))
        c.router.receive(ring, "n:BBBBBB", now) // the same ring over Nearby, a duplicate for everything else
        assertEquals("n:BBBBBB", c.router.voice.toCaller("call1"))
    }
}
