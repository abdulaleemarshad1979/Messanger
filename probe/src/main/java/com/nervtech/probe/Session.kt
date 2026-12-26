package com.nervtech.probe

import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * A fresh ECDH P-256 key per run. Each phone keeps sending [hello]; once it has the other's, both hold one
 * AES-256 key per direction. Nothing proves who sent a hello, so the owners compare [mine] and [theirs]:
 * someone in the middle changes them.
 */
class Session {
    private val pair = KeyPairGenerator.getInstance("EC")
        .apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private var peer: ByteArray? = null

    val hello = byteArrayOf(HELLO) + pair.public.encoded
    val mine = fingerprint(pair.public.encoded)
    @Volatile var theirs: String? = null; private set
    @Volatile var sendKey: ByteArray? = null; private set
    @Volatile var receiveKey: ByteArray? = null; private set

    /** Untrusted input. The first peer key is kept until the app restarts; any other is refused. */
    @Synchronized
    fun accept(b: ByteArray): Boolean {
        if (b.size < 2 || b[0] != HELLO) return false
        val other = b.copyOfRange(1, b.size)
        peer?.let { return it.contentEquals(other) }
        val own = pair.public.encoded
        if (other.contentEquals(own)) return false
        val secret = runCatching {
            val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(other))
            KeyAgreement.getInstance("ECDH").run { init(pair.private); doPhase(key, true); generateSecret() }
        }.getOrNull() ?: return false
        // HKDF-SHA256, one 32-byte block per direction.
        val prk = hmac("nvp1".toByteArray(), secret)
        sendKey = hmac(prk, own + other + 1)
        receiveKey = hmac(prk, other + own + 1)
        theirs = fingerprint(other)
        peer = other
        return true
    }

    private fun hmac(key: ByteArray, data: ByteArray) =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }

    /** 80 bits of SHA-256, as five groups of four hex digits. */
    private fun fingerprint(key: ByteArray) = MessageDigest.getInstance("SHA-256").digest(key)
        .take(10).joinToString("") { "%02x".format(it) }.chunked(4).joinToString(" ")

    companion object {
        const val HELLO = 0xA2.toByte() // not VoicePacket.MAGIC
    }
}
