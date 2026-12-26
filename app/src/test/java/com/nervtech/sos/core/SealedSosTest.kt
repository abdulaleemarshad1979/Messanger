package com.nervtech.sos.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SealedSosTest {
    private val authority = Crypto.newKeyPair()

    @Test fun `a relay phone cannot read an SOS and the admin can`() {
        val user = Router("AAAAAA", false, Router.SHARED_KEY)
        val relay = Router("BBBBBB", false, Router.SHARED_KEY)
        val admin = Router("CCCCCC", true, Router.SHARED_KEY)
        val body = ToAdmin("help at ghat 3", "17.000000,81.000000,12,1", "replykey")
        val sos = user.newSos("user@AAAAAA", body.seal(authority.public, "sos:id1"), 1, "id1")
        val relayed = (relay.receive(Packet.fromJson(sos.toJson())!!, "l", 1) as Router.Event.Relayed).packet
        assertFalse(relayed.toJson().contains("ghat"))
        assertFalse(relayed.toJson().contains("17.000000"))
        val got = (admin.receive(Packet.fromJson(relayed.toJson())!!, "l", 1) as Router.Event.SosForAdmin).sos
        assertEquals(body, ToAdmin.open(got.msg, authority.private, "sos:${got.id}"))
        assertNull(ToAdmin.open(got.msg, Crypto.newKeyPair().private, "sos:${got.id}"))
    }

    @Test fun `sealed voice position survives the wire`() {
        val sealed = Crypto.seal("-89.999999,-179.999999,9999,1766000000000", authority.public, "loc:v")
        val p = Router("AAAAAA", false, Router.SHARED_KEY).newSos("u@AAAAAA", "x", 1, loc = sealed)
        assertEquals(sealed, Packet.fromJson(p.toJson())!!.loc)
    }

    @Test fun `short text fits an IoT relay frame once encrypted`() {
        val locked = Crypto.lockFor(RelayWire.textPayload("user", "water rising, 4 people on roof"), Crypto.encode(authority.public), "relay:1")!!
        assertTrue(locked.size <= RelayWire.MAX_PAYLOAD)
        assertTrue((locked[0].toInt() and 255) > RelayWire.MAX_NAME)
    }

    @Test fun `the built-in authority key parses`() {
        assertNotNull(Crypto.publicKey(Crypto.AUTHORITY_PUBLIC))
    }
}
