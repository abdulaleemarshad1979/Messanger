package com.nervtech.sos.core

import com.nervtech.sos.core.Router.Event
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RouterTest {
    private val k = Router.SHARED_KEY
    private val t0 = 1_000_000L

    // JSON round-trip like a real radio hop
    private fun wire(p: Packet) = Packet.fromJson(p.toJson())!!

    @Test fun `A to relay B to admin C, ACK back`() {
        val a = Router("A", isAdmin = false, key = k)
        val b = Router("B", isAdmin = false, key = k)
        val c = Router("C", isAdmin = true, key = k)

        val sos = a.newSos("user@A", "help", t0)
        val relayed = b.receive(wire(sos), "l", t0) as Event.Relayed
        assertEquals(listOf("A", "B"), relayed.packet.path)

        val atAdmin = c.receive(wire(relayed.packet), "l", t0) as Event.SosForAdmin
        assertEquals(sos.id, atAdmin.ack.ackFor)

        // ACK travels back through B; B stops re-broadcasting the SOS
        val ackRelayed = b.receive(wire(atAdmin.ack), "l", t0) as Event.Relayed
        assertFalse(b.outbox.containsKey(sos.key))
        assertTrue("ACKs are never re-sent on a timer", b.outbox.isEmpty() && c.outbox.isEmpty())
        assertTrue(a.isPending(sos.id))
        assertTrue(a.receive(wire(ackRelayed.packet), "l", t0) is Event.AckForMe)
        assertFalse(a.isPending(sos.id))
    }

    @Test fun `no hop limit`() {
        val chain = (0..30).map { Router("N$it", it == 30, k) }
        var p = chain[0].newSos("user@N0", "help", t0)
        for (r in chain.subList(1, 30)) p = (r.receive(wire(p), "l", t0) as Event.Relayed).packet
        assertTrue(chain[30].receive(wire(p), "l", t0) is Event.SosForAdmin)
    }

    @Test fun `duplicates and own echoes dropped`() {
        val a = Router("A", false, k)
        val b = Router("B", false, k)
        val sos = a.newSos("user@A", "help", t0)
        assertEquals(Event.Drop("duplicate"), a.receive(wire(sos), "l", t0))
        b.receive(wire(sos), "l", t0)
        assertEquals(Event.Drop("duplicate"), b.receive(wire(sos), "l", t0))
    }

    @Test fun `expiry, tampering`() {
        val a = Router("A", false, k)
        val b = Router("B", false, k)
        val sos = a.newSos("user@A", "help", t0)
        val c = Router("C", false, k)
        assertEquals(Event.Drop("expired"), c.receive(wire(sos), "l", sos.expiresAt + Router.CLOCK_SKEW_MS + 1))

        val d = Router("D", false, k)
        assertEquals(Event.Drop("bad signature"), d.receive(wire(sos.copy(msg = "forged")), "l", t0))
        assertEquals(Event.Drop("bad signature"), Router("E", false, "other".toByteArray()).receive(wire(sos), "l", t0))
    }

    @Test fun `malformed input rejected`() {
        assertNull(Packet.fromJson("not json"))
        assertNull(Packet.fromJson("""{"v":1}"""))
        val sos = Router("A", false, k).newSos("u@A", "x", t0)
        assertNull(Packet.fromJson(sos.copy(type = "CHAT").toJson()))
    }

    @Test fun `duplicate of an acknowledged SOS gets the cached ACK back on its link`() {
        val b = Router("B", false, k)
        val c = Router("C", true, k)
        val sos = Router("A", false, k).newSos("user@A", "help", t0)
        val fwd = (b.receive(wire(sos), "toA", t0) as Event.Relayed).packet
        val ack = (c.receive(wire(fwd), "toB", t0) as Event.SosForAdmin).ack
        assertEquals(Event.Relayed(ack, "x"), c.receive(wire(fwd), "x", t0))
        val back = b.receive(wire(ack), "toC", t0) as Event.Relayed
        assertEquals("toA", back.to)
        assertEquals(Event.Relayed(back.packet, "toA"), b.receive(wire(sos), "toA", t0))
    }

    @Test fun `re-sends back off and never go back where they came from`() {
        val b = Router("B", false, k)
        b.receive(wire(Router("A", false, k).newSos("user@A", "help", t0)), "toA", t0)
        val times = (0..200).filter { s -> b.due(t0 + s * 1000L).onEach { assertEquals("toA", it.except) }.isNotEmpty() }
        assertEquals(listOf(5, 8, 14, 26, 50, 110, 170), times)
    }

    @Test fun `SOS is routed to the nearest admin heard by beacon`() {
        val a = Router("A", false, k)
        val near = Router("N", true, k)
        val far = Router("F", true, k)
        val relay = Router("R", false, k)
        a.receive(wire((relay.receive(wire(far.newBeacon(t0)!!), "f", t0) as Event.Relayed).packet), "viaR", t0)
        assertEquals("F" to 2, a.nearestAdmin())
        a.receive(wire(near.newBeacon(t0)!!), "toN", t0)
        assertEquals("N" to 1, a.nearestAdmin())
        val sos = a.newSos("user@A", "help", t0)
        assertEquals("N", sos.to)
        assertEquals("toN", a.route(sos.to))
        a.linkDown("toN")
        assertEquals("F" to 2, a.nearestAdmin())
        a.prune(t0 + Router.ROUTE_MS + 1)
        assertNull(a.nearestAdmin())
    }

    @Test fun `audio moves to a longer path when the short one goes silent`() {
        val a = Router("A", false, k)
        val b = Router("B", false, k)
        a.receive(wire(b.newAudio("user@B", "A", "c", 0, byteArrayOf(1), t0)), "short", t0)
        val long = b.newAudio("user@B", "A", "c", 1, byteArrayOf(1), t0 + 4000).copy(path = listOf("B", "T", "S"))
        a.receive(long, "long", t0 + 4000)
        assertEquals("long", a.route("B"))
    }

    @Test fun `reply reaches the user once, is ACKed and stops re-sending`() {
        val admin = Router("C", true, k)
        val user = Router("A", false, k)
        val reply = admin.newReply("admin@C", "A", "coming", t0)
        val got = user.receive(wire(reply), "l", t0) as Event.ReplyForMe
        assertEquals(Event.Relayed(got.ack, "l"), user.receive(wire(reply), "l", t0))
        assertTrue(admin.receive(wire(got.ack), "l", t0) is Event.AckForMe)
        assertTrue(admin.outbox.isEmpty())
    }

    @Test fun `a newly heard admin gets the waiting SOS without sitting out the backoff`() {
        val a = Router("A", false, k)
        a.newSos("user@A", "help", t0)
        a.receive(wire(Router("C", true, k).newBeacon(t0)!!), "lan", t0 + 1000)
        assertEquals(1, a.due(t0 + 1000).size)
    }

    @Test fun `prune removes expired outbox entries`() {
        val a = Router("A", false, k)
        a.newSos("u@A", "x", t0)
        a.prune(t0 + Router.TTL_MS + 1)
        assertEquals(1, a.outbox.size) // an SOS outlives everything else
        a.prune(t0 + Router.SOS_TTL_MS + 1)
        assertTrue(a.outbox.isEmpty())
    }
}
