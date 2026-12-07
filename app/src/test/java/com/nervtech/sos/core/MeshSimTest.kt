package com.nervtech.sos.core

import com.nervtech.sos.core.Router.Event
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val T0 = 1_000_000L // multiple of 1 s, so 1 s steps hit the exact re-send times
private val KEY = Router.SHARED_KEY

/**
 * In-memory mesh of Router nodes joined by named bidirectional links. Delivery follows Mesh.kt:
 * Relayed goes to its route link or floods except the source link, and every frame crosses as JSON.
 * [run] steps a fake clock 1 s at a time: prune, re-send what is due, beacon every 10 s.
 * [cutLink] loses frames silently: the routers are not told.
 */
private class Sim {
    class Hit(val node: String, val kind: String, val id: String, val at: Long, val payload: Any? = null)

    var now = T0
    val routers = HashMap<String, Router>()
    val log = ArrayList<Hit>()
    /** Non-beacon frames put on air, including ones lost on a cut link. */
    var transmissions = 0
    /** "from>to:TYPE" -> send attempts. */
    val attempts = HashMap<String, Int>()
    /** "node:TYPE" -> frames delivered to node. */
    val arrivals = HashMap<String, Int>()

    private val adj = HashMap<String, MutableSet<String>>()
    private val cut = HashSet<Set<String>>()
    private val wire = ArrayDeque<Triple<String, String, String>>() // to, from, json
    private var lastBeacon = T0

    fun node(name: String, admin: Boolean = false) {
        routers[name] = Router(name, admin, KEY)
        adj[name] = mutableSetOf()
    }

    fun link(a: String, b: String) {
        adj.getValue(a).add(b)
        adj.getValue(b).add(a)
    }

    fun cutLink(a: String, b: String) { cut.add(setOf(a, b)) }

    fun hits(node: String, kind: String) = log.filter { it.node == node && it.kind == kind }

    fun arrived(node: String, type: String) = arrivals["$node:$type"] ?: 0

    private fun hit(node: String, kind: String, id: String, payload: Any? = null) {
        log.add(Hit(node, kind, id, now, payload))
    }

    private fun transmit(from: String, to: String, p: Packet) {
        if (p.type != Packet.BEACON) transmissions++
        attempts.merge("$from>$to:${p.type}", 1, Int::plus)
        if (setOf(from, to) in cut) return
        wire.addLast(Triple(to, from, p.toJson()))
    }

    /** Mesh.send: to one link, or to every link except [except]. */
    private fun send(from: String, p: Packet, to: String? = null, except: String = "") {
        if (to != null) transmit(from, to, p)
        else adj.getValue(from).filter { it != except }.forEach { transmit(from, it, p) }
    }

    /** Mesh.onBytes for one frame. */
    private fun deliver(node: String, from: String, json: String) {
        val p = Packet.fromJson(json)!!
        if (p.path.last() == node) return // own broadcast heard back
        arrivals.merge("$node:${p.type}", 1, Int::plus)
        when (val e = routers.getValue(node).receive(p, from, now)) {
            is Event.Drop, is Event.Partial -> Unit
            is Event.SosForAdmin -> { hit(node, "sos", p.id, p); send(node, e.ack, from) }
            is Event.AckForMe -> hit(node, "ack", e.ack.ackFor!!)
            is Event.Relayed -> {
                val out = e.packet
                if (out.type == Packet.AUDIO || out.type == Packet.BEACON) send(node, out, e.to, from)
                else send(node, out, e.to, if (out.type == p.type) from else "")
            }
            is Event.VoiceForAdmin -> { hit(node, "voice", e.ack.ackFor!!, e.audio); send(node, e.ack, from) }
            is Event.ReplyForMe -> { hit(node, "reply", e.reply.id, e.reply); send(node, e.ack, from) }
            is Event.CallSignal -> {
                e.relay?.let { send(node, it.packet, it.to, from) }
                e.ack?.let { send(node, it, from) }
                hit(node, e.action, e.callId)
            }
            is Event.CallAudio -> hit(node, "audio", e.callId, e.data)
        }
    }

    private fun pump() {
        while (wire.isNotEmpty()) {
            val (to, from, json) = wire.removeFirst()
            deliver(to, from, json)
        }
    }

    private fun beaconAll() {
        lastBeacon = now
        for ((name, r) in routers) r.newBeacon(now)?.let { send(name, it) }
    }

    /** Admins announce themselves; delivers until quiet. */
    fun boot() {
        beaconAll()
        pump()
    }

    /** Sends an SOS from [from] along its route, or floods if no route is known. */
    fun sos(from: String): Packet {
        val r = routers.getValue(from)
        val p = r.newSos("user@$from", "help", now)
        send(from, p, r.route(p.to))
        pump()
        return p
    }

    /** Sends a voice clip from [from]; returns its voice id. */
    fun voice(from: String, audio: ByteArray): String {
        val r = routers.getValue(from)
        val chunks = r.newVoice("user@$from", audio, now)
        for (c in chunks) send(from, c, r.route(c.to))
        pump()
        return chunks[0].id.substringBefore('.')
    }

    /** Admin [from] answers the phone [to]. */
    fun reply(from: String, to: String, text: String): Packet {
        val r = routers.getValue(from)
        val p = r.newReply("admin@$from", to, text, now)
        send(from, p, r.route(p.to))
        pump()
        return p
    }

    /** Call signal (ring, accept, end) from [from]. */
    fun signal(from: String, action: String, target: String, callId: String) {
        val r = routers.getValue(from)
        val p = r.newSignal("$from@$from", action, target, callId, now)
        send(from, p, r.route(p.to))
        pump()
    }

    /** Live call audio, unicast on the route to [target] (flooded if none). */
    fun audio(from: String, target: String, callId: String, seq: Int, data: ByteArray) {
        val r = routers.getValue(from)
        val p = r.newAudio("$from@$from", target, callId, seq, data, now)
        send(from, p, r.route(p.to))
        pump()
    }

    /** Steps the clock 1 s at a time: prune, re-send what is due, beacon every 10 s, deliver. */
    fun run(ms: Long) {
        repeat((ms / 1000).toInt()) {
            now += 1000
            for ((name, r) in routers) {
                r.prune(now)
                for (d in r.due(now)) send(name, d.packet, except = d.except)
            }
            if (now - lastBeacon >= Router.BEACON_MS) beaconAll()
            pump()
        }
    }
}

/** U-R1-R2-R3-ADM, booted. */
private fun line(): Sim {
    val s = Sim()
    listOf("U", "R1", "R2", "R3").forEach { s.node(it) }
    s.node("ADM", admin = true)
    s.link("U", "R1"); s.link("R1", "R2"); s.link("R2", "R3"); s.link("R3", "ADM")
    s.boot()
    return s
}

class MeshSimTest {

    @Test fun `1 line of five - SOS reaches admin and ACK returns to user`() {
        val s = line()
        val sos = s.sos("U")
        assertEquals(listOf(sos.id), s.hits("ADM", "sos").map { it.id })
        assertEquals(listOf("U", "R1", "R2", "R3"), (s.hits("ADM", "sos").single().payload as Packet).path)
        assertEquals(listOf(sos.id), s.hits("U", "ack").map { it.id })
        assertFalse(s.routers.getValue("U").isPending(sos.id))
    }

    @Test fun `two admins at different distances - only the nearer gets SOS and RING`() {
        val s = Sim()
        listOf("U", "R1", "R2").forEach { s.node(it) }
        s.node("N", admin = true)
        s.node("F", admin = true)
        s.link("U", "R1"); s.link("R1", "N"); s.link("R1", "R2"); s.link("R2", "F")
        s.boot()
        val sos = s.sos("U")
        s.signal("U", Router.RING, Router.ANY_ADMIN, "c1")
        assertEquals(listOf(sos.id), s.hits("N", "sos").map { it.id })
        assertEquals(1, s.hits("N", Router.RING).size)
        assertTrue(s.hits("F", "sos").isEmpty())
        assertTrue(s.hits("F", Router.RING).isEmpty())
        assertEquals(0, s.arrived("F", Packet.SOS))
        assertEquals(0, s.arrived("F", Packet.CALL))
        assertEquals(0, s.attempts["R1>R2:SOS"] ?: 0)
    }

    @Test fun `two paths to admin - SOS uses only the shorter next hop`() {
        // U-A-N is 2 hops, U-B-C-N is 3
        val s = Sim()
        listOf("U", "A", "B", "C").forEach { s.node(it) }
        s.node("N", admin = true)
        s.link("U", "A"); s.link("A", "N"); s.link("U", "B"); s.link("B", "C"); s.link("C", "N")
        s.boot()
        val sos = s.sos("U")
        assertEquals(listOf("U", "A"), (s.hits("N", "sos").single().payload as Packet).path)
        assertEquals(0, s.attempts["U>B:SOS"] ?: 0)
        assertEquals(0, s.arrived("B", Packet.SOS))
        assertEquals(listOf(sos.id), s.hits("U", "ack").map { it.id })
    }

    @Test fun `link on route drops silently - SOS arrives via other path after 5 s fallback`() {
        val s = Sim()
        listOf("U", "A", "B", "C").forEach { s.node(it) }
        s.node("N", admin = true)
        s.link("U", "A"); s.link("A", "N"); s.link("U", "B"); s.link("B", "C"); s.link("C", "N")
        s.boot()
        s.cutLink("A", "N") // routers still believe A-N is the way
        val t0 = s.now
        val sos = s.sos("U")
        assertTrue(s.hits("N", "sos").isEmpty())
        s.run(10_000)
        val atAdmin = s.hits("N", "sos").single()
        assertEquals(sos.id, atAdmin.id)
        assertTrue("re-send before 5 s: ${atAdmin.at - t0}", atAdmin.at - t0 >= 5_000)
        assertEquals(listOf(sos.id), s.hits("U", "ack").map { it.id })
        assertFalse(s.routers.getValue("U").isPending(sos.id))
    }

    @Test fun `admin text reply reaches the right user through relays and is acknowledged`() {
        // U1-R1-ADM-R2-U2
        val s = Sim()
        listOf("U1", "R1", "R2", "U2").forEach { s.node(it) }
        s.node("ADM", admin = true)
        s.link("U1", "R1"); s.link("R1", "ADM"); s.link("ADM", "R2"); s.link("R2", "U2")
        s.boot()
        s.sos("U1")
        s.sos("U2")
        val reply = s.reply("ADM", "U1", "coming")
        assertEquals(listOf(reply.id), s.hits("U1", "reply").map { it.id })
        assertEquals("coming", (s.hits("U1", "reply").single().payload as Packet).msg)
        assertTrue(s.hits("U2", "reply").isEmpty())
        assertEquals(0, s.attempts["ADM>R2:REPLY"] ?: 0)
        assertEquals(listOf(reply.id), s.hits("ADM", "ack").map { it.id })
        assertTrue(s.routers.getValue("ADM").outbox.isEmpty())
    }

    @Test fun `call - ring, accept, audio both ways over two relays, not to unrelated branches`() {
        // U-R1-R2-ADM, with idle branches X off R1 and Y off R2
        val s = Sim()
        listOf("U", "R1", "R2", "X", "Y").forEach { s.node(it) }
        s.node("ADM", admin = true)
        s.link("U", "R1"); s.link("R1", "R2"); s.link("R2", "ADM"); s.link("R1", "X"); s.link("R2", "Y")
        s.boot()
        s.signal("U", Router.RING, Router.ANY_ADMIN, "c1")
        assertEquals(1, s.hits("ADM", Router.RING).size)
        s.signal("ADM", Router.ACCEPT, "U", "c1")
        assertEquals(1, s.hits("U", Router.ACCEPT).size)
        val data = { seq: Int -> byteArrayOf(seq.toByte(), 1, 2) }
        for (seq in 0 until 5) {
            s.audio("U", "ADM", "c1", seq, data(seq))
            s.audio("ADM", "U", "c1", seq, data(seq))
        }
        assertEquals(5, s.hits("ADM", "audio").size)
        assertEquals(5, s.hits("U", "audio").size)
        assertArrayEquals(data(3), s.hits("ADM", "audio")[3].payload as ByteArray)
        assertEquals(0, s.arrived("X", Packet.AUDIO))
        assertEquals(0, s.arrived("Y", Packet.AUDIO))
    }

    @Test fun `voice message - all chunks reach one admin and are acknowledged`() {
        // U-R-ADM1 is 2 hops, R-R2-F is the far admin
        val s = Sim()
        listOf("U", "R", "R2").forEach { s.node(it) }
        s.node("ADM1", admin = true)
        s.node("F", admin = true)
        s.link("U", "R"); s.link("R", "ADM1"); s.link("R", "R2"); s.link("R2", "F")
        s.boot()
        val audio = ByteArray(1200) { (it * 7).toByte() } // 3 chunks of 525 bytes
        val id = s.voice("U", audio)
        assertEquals(3, s.arrived("ADM1", Packet.VOICE))
        assertEquals(0, s.arrived("F", Packet.VOICE))
        val got = s.hits("ADM1", "voice").single()
        assertEquals(id, got.id)
        assertArrayEquals(audio, got.payload as ByteArray)
        assertEquals(listOf(id), s.hits("U", "ack").map { it.id })
        assertTrue(s.routers.getValue("U").outbox.isEmpty())
    }

    @Test fun `after delivery, two minutes of ticks put no more non-beacon transmissions on air`() {
        val s = line()
        s.sos("U")
        assertEquals(1, s.hits("U", "ack").size)
        val before = s.transmissions
        assertTrue(before > 0)
        s.run(120_000)
        assertEquals(before, s.transmissions)
        s.routers.values.forEach { assertTrue(it.outbox.isEmpty()) }
    }
}
