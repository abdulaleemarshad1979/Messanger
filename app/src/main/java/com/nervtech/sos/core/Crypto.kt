package com.nervtech.sos.core

import java.security.Key
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import org.json.JSONObject
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end encryption of the SOS and of texts to a public key:
 * ECIES = ephemeral ECDH P-256 + HKDF-SHA256 + AES-256-GCM. Relays carry ciphertext they cannot read.
 * Format: "enc1:" + b64(ephemeralPub) + "." + b64(nonce) + "." + b64(ciphertext+tag)
 */
object Crypto {
    private const val PREFIX = "enc1:"
    private val b64 = Base64.getEncoder()
    private val unb64 = Base64.getDecoder()
    private val rnd = SecureRandom()

    fun isSealed(s: String) = s.startsWith(PREFIX)

    fun seal(plain: String, theirs: PublicKey, aad: String): String {
        val eph = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val key = derive(eph.private, theirs, aad)
        val nonce = ByteArray(12).also(rnd::nextBytes)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(aad.toByteArray())
        val ct = c.doFinal(plain.toByteArray())
        return PREFIX + listOf(eph.public.encoded, nonce, ct).joinToString(".") { b64.encodeToString(it) }
    }

    /** Returns null on wrong key, tampering or malformed input. */
    fun open(sealed: String, mine: PrivateKey, aad: String): String? = runCatching {
        val (pub, nonce, ct) = sealed.removePrefix(PREFIX).split(".").map { unb64.decode(it) }
        val eph = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(pub))
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(derive(mine, eph, aad), "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(aad.toByteArray())
        String(c.doFinal(ct))
    }.getOrNull()

    fun publicKey(b64Der: String): PublicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(unb64.decode(b64Der.trim())))
    fun privateKey(b64Der: String): PrivateKey = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(unb64.decode(b64Der.trim())))

    // --- audio: nothing is sent unless one of these encrypted it

    /** More than [lockFor] adds: a length byte, a 91-byte public key, a 12-byte nonce and a 16-byte tag. */
    const val OVERHEAD = 128

    /** One key per direction, and a code both ends show: a middleman would make the two codes differ. */
    class CallKeys(val send: ByteArray, val receive: ByteArray, val code: String)

    fun newKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    fun encode(key: Key): String = b64.encodeToString(key.encoded)

    /** Null if [theirs] is not a usable key, for instance from an app too old to send one. */
    fun callKeys(mine: KeyPair, theirs: String, callId: String): CallKeys? = runCatching {
        val other = publicKey(theirs)
        val a = mine.public.encoded
        val b = other.encoded
        require(!a.contentEquals(b))
        val base = derive(mine.private, other, "call:$callId")
        val both = listOf(a, b).sortedBy { b64.encodeToString(it) }
        val code = MessageDigest.getInstance("SHA-256").digest(both[0] + both[1])
            .take(8).joinToString("") { "%02x".format(it) }.chunked(4).joinToString(" ")
        CallKeys(hmac(base, a + b), hmac(base, b + a), code)
    }.getOrNull()

    /** AES-256-GCM: a random 12-byte nonce, then ciphertext and tag. [aad] ties it to its place in the call. */
    fun lock(data: ByteArray, key: ByteArray, aad: String): ByteArray {
        val nonce = ByteArray(12).also(rnd::nextBytes)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(aad.toByteArray())
        return nonce + c.doFinal(data)
    }

    /** Null without the right key, after tampering, and for data that was never encrypted. */
    fun unlock(data: ByteArray, key: ByteArray?, aad: String): ByteArray? = runCatching {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key!!, "AES"), GCMParameterSpec(128, data.copyOf(12)))
        c.updateAAD(aad.toByteArray())
        c.doFinal(data, 12, data.size - 12)
    }.getOrNull()

    /** Readable only by the holder of the private key behind [theirs]. */
    fun lockFor(data: ByteArray, theirs: String, aad: String): ByteArray? = runCatching {
        val eph = newKeyPair()
        val pub = eph.public.encoded
        byteArrayOf(pub.size.toByte()) + pub + lock(data, derive(eph.private, publicKey(theirs), aad), aad)
    }.getOrNull()

    fun unlockMine(data: ByteArray, mine: PrivateKey, aad: String): ByteArray? = runCatching {
        val end = 1 + (data[0].toInt() and 255)
        val eph = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(data.copyOfRange(1, end)))
        unlock(data.copyOfRange(end, data.size), derive(mine, eph, aad), aad)
    }.getOrNull()

    // HKDF-SHA256 (RFC 5869), one 32-byte block; salt binds the key to this packet.
    private fun derive(mine: PrivateKey, theirs: PublicKey, salt: String): ByteArray {
        val shared = KeyAgreement.getInstance("ECDH").run { init(mine); doPhase(theirs, true); generateSecret() }
        val prk = hmac(salt.toByteArray(), shared)
        return hmac(prk, "nerv-sos-v1".toByteArray() + 1.toByte())
    }

    private fun hmac(k: ByteArray, d: ByteArray) =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(k, "HmacSHA256")); doFinal(d) }
}

/**
 * What a phone sends to an admin, readable only by that admin phone. [key] is where to encrypt the reply.
 * shortcut: anyone holding the shared signing key can still forge one, [key] included; per-device signing keys fix that.
 */
data class ToAdmin(val msg: String, val loc: String, val key: String) {
    fun seal(admin: PublicKey, aad: String) =
        Crypto.seal(JSONObject().put("m", msg).put("l", loc).put("k", key).toString(), admin, aad)

    /** One copy for each admin, so that whichever of them gets it can read it. A bad key is left out. */
    fun sealFor(admins: List<String>, aad: String) =
        admins.mapNotNull { k -> runCatching { seal(Crypto.publicKey(k), aad) }.getOrNull() }.joinToString(";")

    companion object {
        /** The copy made for [mine], or null if there is none. */
        fun open(sealed: String, mine: PrivateKey, aad: String): ToAdmin? = sealed.split(';').firstNotNullOfOrNull { copy ->
            Crypto.open(copy, mine, aad)?.let {
                runCatching { JSONObject(it).run { ToAdmin(getString("m"), getString("l"), getString("k")) } }.getOrNull()
            }
        }
    }
}
