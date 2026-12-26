package com.nervtech.sos.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vectors printed by a C++ program calling relay/core/packet.h with the shared key. */
class RelayTest {
    private val key = Router.SHARED_KEY
    private val id = "efcdab8967452301"
    private val text = "1406000000efcdab8967452301c3b2a100ffffffff00d2496b0475736572686920e0b0a8fe8643f71618e9d5"
    private val retry = "1436000000efcdab8967452301c3b2a100ffffffff00d2496b0475736572686920e0b0a8175479202cb18da6"
    private val ack = "1606000000887766554433221107000001c3b2a10000d2496befcdab89674523015c7608efca526143"
    private val sosFrame = "13060000001032547698badcfec3b2a100ffffffff00d2496b0034fbfd5445030901b9d986dc58074c11"
    private val presence = "5ec3b2a10000d2496b01a2695e6c3bb7"
    private val confirm = "5fefcdab8967452301100ff4fe73b9"
    private val sos = "5bc3b2a10000d2b42e983725ba01a65f656bcdd8"

    private fun bytes(h: String) = RelayWire.unhex(h)
    private fun frame(attempt: Int) = RelayWire.Frame(
        RelayWire.TEXT, attempt, id, 0xA1B2C3, RelayWire.ADMIN, 1_800_000_000, RelayWire.textPayload("user", "hi న"),
    )

    @Test fun encodesByteForByte() {
        assertArrayEquals(bytes(text), RelayWire.encode(frame(0), key))
        assertArrayEquals(bytes(retry), RelayWire.encode(frame(3), key))
        val a = RelayWire.Frame(RelayWire.ACK, 0, "8877665544332211", 0x01000007, 0xA1B2C3, 1_800_000_000, bytes(id))
        assertArrayEquals(bytes(ack), RelayWire.encode(a, key))
        assertArrayEquals(bytes(presence), RelayWire.presence(0xA1B2C3, 1_800_000_000, true, key))
    }

    @Test fun decodesWhatARelaySends() {
        val t = RelayWire.decode(bytes(text), key)!!
        assertEquals(id, t.id)
        assertEquals(0xA1B2C3L, t.snd)
        assertEquals(RelayWire.ADMIN, t.rcv)
        assertEquals("user" to "hi న", RelayWire.parseText(t.payload))
        val s = RelayWire.decode(bytes(sosFrame), key)!!
        assertEquals(RelayWire.SOS, s.type)
        assertEquals(-33_868_800, s.latE6)
        assertEquals(151_209_300, s.lonE6)
        assertEquals(id, RelayWire.confirmedId(bytes(confirm), key))
        assertEquals("f5a00f0f58e51628", RelayWire.sosId(bytes(sos), key))
    }

    @Test fun damagedIsRejected() {
        for (i in bytes(text).indices) {
            val b = bytes(text).also { it[i] = (it[i].toInt() xor 1).toByte() }
            assertNull("byte $i", RelayWire.decode(b, key))
        }
        assertNull(RelayWire.decode(bytes(text).copyOf(32), key))
        assertNull(RelayWire.confirmedId(bytes(confirm).also { it[3] = 0 }, key))
        assertNull(RelayWire.parseText(byteArrayOf(17) + ByteArray(20)))
        assertNull(RelayWire.parseText(byteArrayOf(5, 1)))
    }

    @Test fun piecesJoinInAnyOrderWithRepeats() {
        val whole = bytes(text)
        val pieces = RelayWire.pieces(whole)
        assertTrue(pieces.all { it.size <= 24 })
        val j = RelayWire.Joiner()
        val shuffled = pieces.reversed()
        shuffled.dropLast(1).forEach { assertNull(j.add(it)); assertNull(j.add(it)) }
        assertArrayEquals(whole, j.add(shuffled.last()))
        assertNull(j.add(byteArrayOf(RelayWire.TYPE_PIECE, 1, 2, 3, 4, 9, 2, 0)))
    }

    @Test fun textLimitIsInBytesAtCharacterBoundaries() {
        assertEquals(202, RelayWire.maxText("user"))
        assertEquals(201, RelayWire.maxText("admin"))
        val full = RelayWire.textPayload("user", "x".repeat(202))
        assertNotNull(RelayWire.encode(RelayWire.Frame(2, 0, id, 1, 2, 3, full), key))
        assertEquals(240, RelayWire.encode(RelayWire.Frame(2, 0, id, 1, 2, 3, full), key)!!.size)
        assertEquals(202, RelayWire.fit("x".repeat(203), 202).length)
        assertEquals(67, RelayWire.fit("న".repeat(100), 202).length)
        assertEquals("ab", RelayWire.fit("ab😀", 5))
    }

    @Test fun receiverIdsAndBothRouteSos() {
        assertEquals(Router.ANY_ADMIN, RelayWire.parseTo(" Admin ", "AAAAAA"))
        assertEquals("00BEEF", RelayWire.parseTo("00beef", "AAAAAA"))
        assertNull(RelayWire.parseTo("12345", "AAAAAA"))
        assertNull(RelayWire.parseTo("12345G", "AAAAAA"))
        assertNull(RelayWire.parseTo("AAAAAA", "AAAAAA"))
        assertEquals("000007", RelayWire.device(SosAdvert.phoneId("000007")))
        assertEquals("0123456789abcdef", RelayWire.textId("01234567-89AB-CDEF-0000-000000000000"))
        assertTrue(RelayWire.sameSos("user@A1B2C3", 10_999, "A1B2C3", 12))
        assertFalse(RelayWire.sameSos("user@A1B2C3", 10_999, "A1B2C3", 13))
        assertFalse(RelayWire.sameSos("user@A1B2C4", 10_999, "A1B2C3", 10))
    }

    @Test fun routerDeliversATextForAnyAdminAndSettles() {
        val user = Router("AAAAAA", false, key)
        val admin = Router("BBBBBB", true, key)
        val p = user.newReply("user@AAAAAA", Router.ANY_ADMIN, "hi", 1000)
        assertTrue(admin.receive(p, "lan", 1000) is Router.Event.ReplyForMe)
        assertTrue(user.isPending(p.id))
        user.settle(p.id)
        assertFalse(user.isPending(p.id))
        assertTrue(user.due(1_000_000).isEmpty())
    }

    // --- sending rules, on a fake clock

    private var clock = 0L
    private val link = RelayLink({ clock }, { 0.0 })
    private fun sendText(name: String = "t", ttl: Long = 900_000) = link.sendText(name, ttl) { byteArrayOf(it.toByte(), name[0].code.toByte()) }
    private fun sendAck(of: String, frameId: String) = link.sendAck(of, frameId, clock + 900_000) { byteArrayOf(9) }
    private fun at(ms: Long): String? {
        clock = ms
        return link.current()?.let { if (it.size == 1) "ack" else "${it[1].toInt().toChar()}${it[0]}" }
    }

    @Test fun retriesWithDoublingPauses() {
        sendText()
        assertEquals("t0", at(0))
        assertEquals("t0", at(4_999))
        assertNull(at(5_000))       // 10 s pause
        assertNull(at(14_999))
        assertEquals("t0", at(15_000))
        assertNull(at(20_000))      // 20 s
        assertEquals("t0", at(40_000))
        assertNull(at(45_000))      // 40 s
        assertEquals("t0", at(85_000))
        assertNull(at(90_000))      // 60 s, the cap
        assertEquals("t0", at(150_000))
        assertNull(at(155_000))
        assertEquals("t0", at(215_000))
    }

    @Test fun confirmThenWaitsForTheEndToEndAck() {
        sendText()
        at(0)
        assertEquals("t", link.confirmed("t"))
        assertNull(link.confirmed("t"))
        assertNull(at(59_999))
        assertEquals("t1", at(60_000))  // a new attempt
        assertTrue(link.acked("t"))
        assertFalse(link.acked("t"))
        assertNull(at(60_001))
        assertTrue(link.idle)
    }

    @Test fun ackBeforeTextOneAtATimeAndSosInterrupts() {
        sendText("a"); sendText("b")
        sendAck("x", "f1")
        assertEquals("ack", at(0))
        assertEquals("ack", at(1_000))
        link.confirmed("f1")
        assertEquals("a0", at(1_100))
        link.interrupt()                    // SOS on air
        clock = 30_000; link.interrupt()
        assertEquals("a0", at(31_000))      // still due, no penalty
        sendAck("y", "f2")
        assertEquals("a0", at(32_000))      // the burst on air finishes
        assertEquals("ack", at(36_000))
    }

    @Test fun expiryNamesTheTextsNotDelivered() {
        sendText("t", 20_000)
        sendAck("x", "f")
        clock = 19_999
        assertTrue(link.expire().isEmpty())
        clock = 20_000
        assertEquals(listOf("t"), link.expire())
        assertNull(at(1_000_000))
    }

    @Test fun duplicatesAreSeenOnceAndAcksAreThrottled() {
        assertTrue(link.firstSight("m"))
        assertFalse(link.firstSight("m"))
        sendAck("m", "f1")
        sendAck("m", "f2")                  // one is queued already
        at(0)
        link.confirmed("f2")
        assertFalse(link.idle)
        link.confirmed("f1")
        assertTrue(link.idle)
        clock = 2_999; sendAck("m", "f3")
        assertTrue(link.idle)
        clock = 3_000; sendAck("m", "f4")   // shown again: acknowledged again
        assertFalse(link.idle)
    }
}
