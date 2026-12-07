package com.nervtech.sos.core

import java.security.KeyFactory
import java.security.KeyPairGenerator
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
 * End-to-end encryption of the SOS body to the authority (officer) public key:
 * ECIES = ephemeral ECDH P-256 + HKDF-SHA256 + AES-256-GCM. Relays carry ciphertext they cannot read.
 * Format: "enc1:" + b64(ephemeralPub) + "." + b64(nonce) + "." + b64(ciphertext+tag)
 */
object Crypto {
    private const val PREFIX = "enc1:"
    private val b64 = Base64.getEncoder()
    private val unb64 = Base64.getDecoder()
    private val rnd = SecureRandom()

    fun isSealed(s: String) = s.startsWith(PREFIX)

    fun seal(plain: String, authority: PublicKey, aad: String): String {
        val eph = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val key = derive(eph.private, authority, aad)
        val nonce = ByteArray(12).also(rnd::nextBytes)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(aad.toByteArray())
        val ct = c.doFinal(plain.toByteArray())
        return PREFIX + listOf(eph.public.encoded, nonce, ct).joinToString(".") { b64.encodeToString(it) }
    }

    /** Returns null on wrong key, tampering or malformed input. */
    fun open(sealed: String, authority: PrivateKey, aad: String): String? = runCatching {
        val (pub, nonce, ct) = sealed.removePrefix(PREFIX).split(".").map { unb64.decode(it) }
        val eph = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(pub))
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(derive(authority, eph, aad), "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(aad.toByteArray())
        String(c.doFinal(ct))
    }.getOrNull()

    fun publicKey(b64Der: String): PublicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(unb64.decode(b64Der.trim())))
    fun privateKey(b64Der: String): PrivateKey = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(unb64.decode(b64Der.trim())))

    // HKDF-SHA256 (RFC 5869), one 32-byte block; salt binds the key to this packet.
    private fun derive(mine: PrivateKey, theirs: PublicKey, salt: String): ByteArray {
        val shared = KeyAgreement.getInstance("ECDH").run { init(mine); doPhase(theirs, true); generateSecret() }
        val prk = hmac(salt.toByteArray(), shared)
        return hmac(prk, "nerv-sos-v1".toByteArray() + 1.toByte())
    }

    private fun hmac(k: ByteArray, d: ByteArray) =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(k, "HmacSHA256")); doFinal(d) }
}
