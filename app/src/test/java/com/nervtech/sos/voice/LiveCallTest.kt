package com.nervtech.sos.voice

import com.nervtech.sos.core.Crypto
import com.nervtech.sos.core.Packet
import com.nervtech.sos.core.Router
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LiveCallTest {
    private val key = "k".toByteArray()
    private val user = Router("AAAAAA", false, key)
    private val admin = Router("CCCCCC", true, key)

    private fun ring(publicKey: String, voice: Int): Router.Event.CallSignal {
        val p = user.newSignal("user@AAAAAA", Router.RING, "CCCCCC", "call$voice$publicKey".take(12), 0, publicKey = publicKey, voice = voice)
        return admin.receive(Packet.fromJson(p.toJson())!!, "l", 1) as Router.Event.CallSignal
    }

    @Test fun voiceVersionTravelsAndAnOlderRingHasNone() {
        val offered = ring("QUJD+/8=", 1)
        assertEquals("QUJD+/8=" to 1, offered.publicKey to offered.voice)
        val old = ring("WFla", 0) // the three fields an app without live voice sends
        assertEquals("WFla" to 0, old.publicKey to old.voice)
    }

    @Test fun callKeysSealAtOneEndAndOpenAtTheOther() {
        val a = Crypto.newKeyPair()
        val b = Crypto.newKeyPair()
        val mine = Crypto.callKeys(a, Crypto.encode(b.public), "call1")!!
        val theirs = Crypto.callKeys(b, Crypto.encode(a.public), "call1")!!
        val frame = ByteArray(30) { 7 }
        val sealed = VoicePacket(1, 0, 0, listOf(frame)).seal(mine.send)
        assertArrayEquals(frame, VoicePacket.open(sealed, theirs.receive)!!.frames[0])
        assertNull("not by the sender's own receive key", VoicePacket.open(sealed, mine.receive))
    }

    @Test fun garbageThatLooksLikeVoiceIsIgnored() {
        val k = ByteArray(32)
        for (n in listOf(1, 2, 16, 31, 32, 218)) assertNull(VoicePacket.open(ByteArray(n) { VoicePacket.MAGIC }, k))
    }
}
