package com.nervtech.sos.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EncryptedVoiceTest {
    private val audio = ByteArray(300) { it.toByte() }

    @Test fun bothEndsOfACallAgreeAndOnlyTheyCanRead() {
        val a = Crypto.newKeyPair()
        val b = Crypto.newKeyPair()
        val ka = Crypto.callKeys(a, Crypto.encode(b.public), "c1")!!
        val kb = Crypto.callKeys(b, Crypto.encode(a.public), "c1")!!
        assertEquals(ka.code, kb.code)
        assertArrayEquals(ka.send, kb.receive)
        assertArrayEquals(ka.receive, kb.send)
        assertTrue(!ka.send.contentEquals(ka.receive))
        val sealed = Crypto.lock(audio, ka.send, "c1:4")
        assertArrayEquals(audio, Crypto.unlock(sealed, kb.receive, "c1:4"))
        assertNull(Crypto.unlock(sealed, kb.receive, "c1:5")) // moved to another place
        assertNull(Crypto.unlock(sealed, kb.send, "c1:4"))
        assertNull(Crypto.unlock(audio, kb.receive, "c1:4")) // never encrypted
        assertNull(Crypto.unlock(ByteArray(0), kb.receive, "c1:4"))
        assertNull(Crypto.callKeys(a, "", "c1")) // an old app sends no key
        val middle = Crypto.newKeyPair()
        assertNotEquals(ka.code, Crypto.callKeys(b, Crypto.encode(middle.public), "c1")!!.code)
    }

    @Test fun aVoiceMessageOpensOnlyOnTheAdminItIsFor() {
        val admin = Crypto.newKeyPair()
        val sealed = Crypto.lockFor(audio, Crypto.encode(admin.public), "voice:v1")!!
        assertTrue(sealed.size - audio.size <= Crypto.OVERHEAD)
        assertArrayEquals(audio, Crypto.unlockMine(sealed, admin.private, "voice:v1"))
        assertNull(Crypto.unlockMine(sealed, Crypto.newKeyPair().private, "voice:v1"))
        assertNull(Crypto.unlockMine(audio, admin.private, "voice:v1"))
    }

    @Test fun theBiggestAudioPacketStillFitsOneDatagram() {
        val full = Crypto.lock(ByteArray(AudioFrames.MAX_BYTES), ByteArray(32), "c:1")
        val p = Router("AAAAAA", false, Router.SHARED_KEY)
            .newAudio("username@AAAAAA", "CCCCCC", "abcdef12", 999_999, full, System.currentTimeMillis(), full)
        val relayed = p.copy(path = List(Router.MAX_HOPS + 1) { "AAAAAA" })
        assertTrue(relayed.toJson().toByteArray().size <= 1472)
    }

    @Test fun beaconsTeachTheAdminKeyAndRingsCarryTheCallKey() {
        val user = Router("AAAAAA", false, Router.SHARED_KEY)
        val admin = Router("CCCCCC", true, Router.SHARED_KEY, "ADMINKEY")
        val other = Router("DDDDDD", true, Router.SHARED_KEY, "OTHERKEY")
        fun wire(p: Packet) = Packet.fromJson(p.toJson())!!

        assertNull(user.voiceAdmin())
        user.receive(wire(admin.newBeacon(0)!!), "toC", 0)
        assertEquals("CCCCCC" to "ADMINKEY", user.voiceAdmin())

        val ring = user.newSignal("user@AAAAAA", Router.RING, "CCCCCC", "call1", 1, publicKey = "CALLKEY+/=")
        val got = admin.receive(wire(ring), "toA", 1) as Router.Event.CallSignal
        assertEquals("CALLKEY+/=", got.publicKey)

        val clip = user.newVoice("user@AAAAAA", ByteArray(10), 2, "v1", target = "CCCCCC")[0]
        assertTrue(other.receive(wire(clip), "toA", 2) is Router.Event.Relayed) // not its to open
        assertTrue(admin.receive(wire(clip), "toA", 2) is Router.Event.VoiceForMe)
    }
}
