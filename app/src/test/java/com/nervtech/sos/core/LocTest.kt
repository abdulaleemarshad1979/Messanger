package com.nervtech.sos.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocTest {
    private val key = "k".toByteArray()

    @Test fun roundTrips() {
        val l = Loc(17.000512, 81.804012, 12, 1_000L)
        assertEquals(l, Loc.parse(l.encode()))
    }

    @Test fun rejectsGarbage() {
        listOf("", "a,b,c,d", "91,0,1,1", "0,181,1,1", "1,2,3", "NaN,0,1,1").forEach { assertNull(it, Loc.parse(it)) }
    }

    @Test fun locationReachesAdminAndCannotBeAltered() {
        val user = Router("AAA", false, key)
        val admin = Router("CCC", true, key)
        val sos = user.newSos("u@AAA", "help", 0, loc = "17.0,81.8,5,0")
        val wire = Packet.fromJson(sos.toJson())!!
        assertEquals("bad signature", (admin.receive(wire.copy(loc = "0.0,0.0,5,0"), "l", 1) as Router.Event.Drop).reason)
        assertEquals(sos.loc, (admin.receive(wire, "l", 1) as Router.Event.SosForAdmin).sos.loc)
    }
}
