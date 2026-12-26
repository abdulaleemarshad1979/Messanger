package com.nervtech.sos.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vectors printed by a C++ program calling encodeSos of relay/core/packet.h; confirms built as relay.h does. */
class SosAdvertTest {
    private class V(val phone: Long, val time: Long, val lat: Int, val lon: Int, val flags: Int, val sos: String, val confirm: String)

    private val key = Router.SHARED_KEY
    private val vectors = listOf(
        V(0x00A1B2C3, 1766400000, 17003286, 81766957, 1, "5bc3b2a1000020b42e983725ba010d0739fce644", "5cc3b2a100002055416df77a1a"),
        V(0x01000007, 1766400001, -33868800, -151209300, 0xFF, "5b070000010120bed44f2f7914ff5ee90979308e", "5c07000001012017cf8c903a92"),
        V(300, 1766400002, 0, 0, 0, "5b2c0100000220ffff7fffff7f00202dd86caf5b", "5c2c010000022027a081d1db9a"),
        V(0x00FFFFFF, 0x12345678, -90000000, -180000000, 1, "5bffffff00785600000000000001b0fe01076f73", "5cffffff0078568999802eb54c"),
        V(0x00FFFFFF, 0x1234FFFF, 90000000, 180000000, 1, "5bffffff00ffffffffffffffff01abbea893c89e", "5cffffff00ffffaf9698da3d4b"),
    )

    private fun bytes(h: String) = h.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun matchesRelayByteForByte() = vectors.forEach {
        assertArrayEquals(it.sos, bytes(it.sos), SosAdvert.encode(it.phone, it.time, it.lat, it.lon, it.flags, key))
    }

    @Test fun decodesNegativeCoordinates() {
        val v = vectors[1]
        val s = SosAdvert.decode(bytes(v.sos), key)!!
        assertEquals(v.phone, s.phone)
        assertEquals((v.time and 0xFFFF).toInt(), s.time16)
        assertEquals(v.lat.toDouble(), s.latE6.toDouble(), 25.0) // 24 bits: about 11 units of 1e-6 degree
        assertEquals(v.lon.toDouble(), s.lonE6.toDouble(), 25.0)
        assertEquals(v.flags, s.flags)
    }

    @Test fun positionFromLocAndWithout() {
        val v = vectors[0]
        assertArrayEquals(bytes(v.sos), SosAdvert.encode(v.phone, v.time, Loc(17.003286, 81.766957, 5, 0), key))
        assertArrayEquals(bytes(vectors[2].sos), SosAdvert.encode(300, vectors[2].time, null, key))
    }

    @Test fun damagedIsRejected() {
        val good = bytes(vectors[0].sos)
        for (i in good.indices) {
            val bad = good.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() }
            assertNull("byte $i", SosAdvert.decode(bad, key))
        }
        assertNull(SosAdvert.decode(good.copyOf(19), key))
        assertNull(SosAdvert.decode(good, ByteArray(32)))
    }

    @Test fun confirmMatchAndMismatch() {
        vectors.forEach { assertTrue(SosAdvert.confirms(bytes(it.confirm), bytes(it.sos), key)) }
        val sos = bytes(vectors[0].sos)
        val good = bytes(vectors[0].confirm)
        for (i in good.indices) {
            val bad = good.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() }
            assertFalse("byte $i", SosAdvert.confirms(bad, sos, key))
        }
        assertFalse(SosAdvert.confirms(bytes(vectors[1].confirm), sos, key)) // another phone's
        assertFalse(SosAdvert.confirms(good.copyOf(12), sos, key))
        assertFalse(SosAdvert.confirms(good, sos, ByteArray(32)))
    }

    @Test fun phoneIdIsAlwaysAcceptedByRelays() {
        assertEquals(0xA1B2C3L, SosAdvert.phoneId("A1B2C3"))
        assertEquals(0x01000007L, SosAdvert.phoneId("000007"))
        assertEquals(256L, SosAdvert.phoneId("000100"))
    }
}
