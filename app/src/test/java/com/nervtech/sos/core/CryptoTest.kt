package com.nervtech.sos.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class CryptoTest {
    private fun keys() = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val authority = keys()

    @Test fun `round trip, ciphertext hides plaintext`() {
        val sealed = Crypto.seal("""{"sender":"user@A","msg":"help at ghat 3"}""", authority.public, "id-1")
        assertTrue(Crypto.isSealed(sealed))
        assertFalse(sealed.contains("ghat"))
        assertEquals("""{"sender":"user@A","msg":"help at ghat 3"}""", Crypto.open(sealed, authority.private, "id-1"))
    }

    @Test fun `wrong key, wrong packet id, tampering, garbage all fail`() {
        val sealed = Crypto.seal("help", authority.public, "id-1")
        assertNull(Crypto.open(sealed, keys().private, "id-1"))
        assertNull(Crypto.open(sealed, authority.private, "id-2")) // ciphertext moved to another packet
        val flipped = sealed.dropLast(3) + (if (sealed[sealed.length - 3] == 'A') "B" else "A") + sealed.takeLast(2)
        assertNull(Crypto.open(flipped, authority.private, "id-1"))
        assertNull(Crypto.open("enc1:garbage", authority.private, "id-1"))
    }

    @Test fun `keys load from base64 DER`() {
        val enc = Base64.getEncoder()
        val pub = Crypto.publicKey(enc.encodeToString(authority.public.encoded))
        val priv = Crypto.privateKey(enc.encodeToString(authority.private.encoded))
        assertEquals("x", Crypto.open(Crypto.seal("x", pub, "i"), priv, "i"))
    }

    @Test fun `sealed SOS survives relay through packet JSON`() {
        val a = Router("A", false, Router.SHARED_KEY)
        val c = Router("C", true, Router.SHARED_KEY)
        val body = Crypto.seal("x".repeat(200), authority.public, "fixed-id")
        val sos = a.newSos("A", body, 0, id = "fixed-id")
        val got = c.receive(Packet.fromJson(sos.toJson())!!, "l", 0) as Router.Event.SosForAdmin
        assertEquals("x".repeat(200), Crypto.open(got.sos.msg, authority.private, got.sos.id))
    }
}
