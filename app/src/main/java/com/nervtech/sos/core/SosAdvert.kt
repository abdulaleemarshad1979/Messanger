package com.nervtech.sos.core

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.roundToInt

/** Connectionless SOS for IoT relays: byte for byte the advert of relay/core/packet.h (little endian). */
object SosAdvert {
    const val SIZE = 20
    const val CONFIRM_SIZE = 13
    const val TYPE_SOS = 0x5B.toByte()
    const val TYPE_CONFIRM = 0x5C.toByte()
    /** Flags bit 0: lat/lon are real. packet.h gives the flags no meaning; without this bit they are 0,0. */
    const val FLAG_POSITION = 1
    private const val TAG = 6

    class Sos(val phone: Long, val time16: Int, val latE6: Int, val lonE6: Int, val flags: Int)

    /** 6 hex digit device id as the 32-bit phone id. Relays drop ids below 256, so those get bit 24 set. */
    fun phoneId(deviceId: String): Long {
        val n = deviceId.toLong(16)
        return if (n < 256) n or 0x01000000 else n
    }

    fun encode(phone: Long, timeSec: Long, loc: Loc?, key: ByteArray) = encode(
        phone, timeSec, loc?.let { (it.lat * 1e6).roundToInt() } ?: 0, loc?.let { (it.lon * 1e6).roundToInt() } ?: 0,
        if (loc != null) FLAG_POSITION else 0, key,
    )

    fun encode(phone: Long, timeSec: Long, latE6: Int, lonE6: Int, flags: Int, key: ByteArray): ByteArray {
        val b = ByteArray(SIZE)
        b[0] = TYPE_SOS
        put(b, 1, phone, 4)
        put(b, 5, timeSec, 2)
        put(b, 7, (latE6 + 90_000_000L) * 0xFFFFFF / 180_000_000, 3)
        put(b, 10, (lonE6 + 180_000_000L) * 0xFFFFFF / 360_000_000, 3)
        b[13] = flags.toByte()
        tag(b, 14, key).copyInto(b, 14)
        return b
    }

    /** Null for anything that is not an SOS advert tagged with [key]. */
    fun decode(b: ByteArray, key: ByteArray): Sos? {
        if (b.size != SIZE || b[0] != TYPE_SOS || !tagged(b, 14, key)) return null
        return Sos(
            get(b, 1, 4), get(b, 5, 2).toInt(),
            (get(b, 7, 3) * 180_000_000 / 0xFFFFFF - 90_000_000).toInt(),
            (get(b, 10, 3) * 360_000_000 / 0xFFFFFF - 180_000_000).toInt(),
            b[13].toInt() and 0xFF,
        )
    }

    /** A relay's confirmation of [sos]: same phone and time, tagged with [key]. */
    fun confirms(b: ByteArray, sos: ByteArray, key: ByteArray) =
        b.size == CONFIRM_SIZE && b[0] == TYPE_CONFIRM && (1 until 7).all { b[it] == sos[it] } && tagged(b, 7, key)

    private fun put(b: ByteArray, at: Int, v: Long, n: Int) {
        for (i in 0 until n) b[at + i] = (v shr (8 * i)).toByte()
    }

    private fun get(b: ByteArray, at: Int, n: Int) = (0 until n).fold(0L) { v, i -> v or ((b[at + i].toLong() and 0xFF) shl (8 * i)) }

    private fun tag(b: ByteArray, n: Int, key: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        update(b, 0, n)
        doFinal().copyOf(TAG)
    }

    private fun tagged(b: ByteArray, n: Int, key: ByteArray) = MessageDigest.isEqual(tag(b, n, key), b.copyOfRange(n, n + TAG))
}
