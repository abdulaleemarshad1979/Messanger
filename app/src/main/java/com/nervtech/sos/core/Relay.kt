package com.nervtech.sos.core

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

/**
 * Frames and adverts between phones and IoT relays, byte for byte relay/core/packet.h (little endian),
 * see docs/RELAY_BLE.md. Ids are the 8 bytes on the wire as 16 hex characters. The 20-byte SOS is [SosAdvert].
 */
object RelayWire {
    const val SOS = 1
    const val TEXT = 2
    const val ACK = 3
    const val ADMIN = 0xFFFFFFFFL
    const val PIECE = 17
    const val TTL_S = 900L
    const val TYPE_PIECE = 0x5D.toByte()
    const val TYPE_PRESENCE = 0x5E.toByte()
    const val TYPE_FRAME_CONFIRM = 0x5F.toByte()
    private const val HEADER = 25
    private const val TAG = 8
    private const val ADV_TAG = 6
    private const val PHONE_FRAME = 240 // what a phone sends; relays may send up to 255
    private const val MAX_FRAME = 255
    const val MAX_NAME = 16
    /** Most payload a phone's frame holds. An encrypted text starts with a byte above [MAX_NAME]. */
    const val MAX_PAYLOAD = PHONE_FRAME - HEADER - TAG

    class Frame(
        val type: Int, val attempt: Int, val id: String, val snd: Long, val rcv: Long, val time: Long,
        val payload: ByteArray, val latE6: Int? = null, val lonE6: Int? = null,
    )

    /** Null if it does not fit. */
    fun encode(f: Frame, key: ByteArray): ByteArray? {
        val pos = f.latE6 != null && f.lonE6 != null
        val o = HEADER + if (pos) 8 else 0
        if (o + f.payload.size + TAG > PHONE_FRAME) return null
        val b = ByteArray(o + f.payload.size + TAG)
        b[0] = (0x10 or (f.type shl 1) or if (pos) 1 else 0).toByte()
        b[1] = ((f.attempt shl 4) or 6).toByte() // low bits unused (no hop limit); via, next and home stay 0
        unhex(f.id).copyInto(b, 5)
        put(b, 13, f.snd, 4); put(b, 17, f.rcv, 4); put(b, 21, f.time, 4)
        if (pos) { put(b, 25, f.latE6!!.toLong(), 4); put(b, 29, f.lonE6!!.toLong(), 4) }
        f.payload.copyInto(b, o)
        tag(b, b.size - TAG, TAG, key).copyInto(b, b.size - TAG)
        return b
    }

    /** Null for anything malformed or not tagged with [key]. */
    fun decode(b: ByteArray, key: ByteArray): Frame? {
        if (b.size < HEADER + TAG || b.size > MAX_FRAME || (b[0].toInt() and 0xF0) != 0x10) return null
        val type = (b[0].toInt() shr 1) and 7
        val pos = b[0].toInt() and 1 == 1
        val o = HEADER + if (pos) 8 else 0
        if (type < SOS || b.size < o + TAG || !tagged(b, b.size - TAG, TAG, key)) return null
        return Frame(
            type, (b[1].toInt() and 0xFF) shr 4, hex(b.copyOfRange(5, 13)), get(b, 13, 4), get(b, 17, 4), get(b, 21, 4),
            b.copyOfRange(o, b.size - TAG),
            if (pos) get(b, 25, 4).toInt() else null, if (pos) get(b, 29, 4).toInt() else null,
        )
    }

    fun presence(phone: Long, timeSec: Long, admin: Boolean, key: ByteArray): ByteArray {
        val b = ByteArray(16)
        b[0] = TYPE_PRESENCE
        put(b, 1, phone, 4); put(b, 5, timeSec, 4)
        b[9] = if (admin) 1 else 0
        tag(b, 10, ADV_TAG, key).copyInto(b, 10)
        return b
    }

    /** The frame id a relay says it has taken, or null. */
    fun confirmedId(b: ByteArray, key: ByteArray): String? =
        if (b.size != 15 || b[0] != TYPE_FRAME_CONFIRM || !tagged(b, 9, ADV_TAG, key)) null else hex(b.copyOfRange(1, 9))

    /** Id of a 20-byte SOS advert: the admin's ACK carries it. */
    fun sosId(advert: ByteArray, key: ByteArray) = hex(mac(advert, 14, key).copyOfRange(8, 16))

    /** For phones without extended advertising: the frame in adverts of at most 24 bytes, keyed by its own tag. */
    fun pieces(frame: ByteArray): List<ByteArray> {
        val count = (frame.size + PIECE - 1) / PIECE
        return (0 until count).map {
            byteArrayOf(TYPE_PIECE) + frame.copyOfRange(frame.size - TAG, frame.size - TAG + 4) +
                byteArrayOf(it.toByte(), count.toByte()) + frame.copyOfRange(it * PIECE, minOf(frame.size, (it + 1) * PIECE))
        }
    }

    /** Puts pieces back together, in any order; the frame's own tag is checked by [decode]. */
    class Joiner {
        private val parts = LinkedHashMap<String, Array<ByteArray?>>()

        fun add(b: ByteArray): ByteArray? {
            if (b.size <= 7 || b.size > 7 + PIECE || b[0] != TYPE_PIECE) return null
            val index = b[5].toInt() and 0xFF
            val count = b[6].toInt() and 0xFF
            if (count < 1 || count > MAX_FRAME / PIECE || index >= count || (index + 1 < count && b.size != 7 + PIECE)) return null
            val key = hex(b.copyOfRange(1, 5)) + count
            val p = parts.getOrPut(key) { arrayOfNulls(count) }
            if (parts.size > 16) parts.remove(parts.keys.first())
            p[index] = b.copyOfRange(7, b.size)
            if (p.any { it == null }) return null
            parts.remove(key)
            return p.fold(ByteArray(0)) { all, part -> all + part!! }
        }
    }

    /** The id of a TEXT: the first 8 bytes of the mesh packet's UUID, so both copies are recognised. */
    fun textId(uuid: String) = uuid.replace("-", "").take(16).lowercase()

    /** [s] cut at a character boundary to at most [max] bytes of UTF-8. */
    fun fit(s: String, max: Int): String {
        var used = 0
        var i = 0
        while (i < s.length) {
            val c = s.codePointAt(i)
            used += if (c < 0x80) 1 else if (c < 0x800) 2 else if (c < 0x10000) 3 else 4
            if (used > max) break
            i += Character.charCount(c)
        }
        return s.substring(0, i)
    }

    /** Bytes of UTF-8 left for the text of a TEXT sent by [name]. */
    fun maxText(name: String) = PHONE_FRAME - HEADER - TAG - 1 - fit(name, MAX_NAME).toByteArray().size

    fun textPayload(name: String, text: String): ByteArray {
        val n = fit(name, MAX_NAME).toByteArray()
        return byteArrayOf(n.size.toByte()) + n + fit(text, maxText(name)).toByteArray()
    }

    /** Name and text, or null. */
    fun parseText(p: ByteArray): Pair<String, String>? {
        val n = p.getOrNull(0)?.toInt() ?: return null
        if (n < 0 || n > MAX_NAME || 1 + n > p.size) return null
        return String(p, 1, n) to String(p, 1 + n, p.size - 1 - n)
    }

    /** The receiver a user typed: empty or "admin" means any admin. Null if it is neither that nor a device id. */
    fun parseTo(input: String, me: String): String? {
        val s = input.trim()
        if (s.isEmpty() || s.equals("admin", ignoreCase = true)) return Router.ANY_ADMIN
        val id = s.uppercase()
        return id.takeIf { it.length == 6 && it.all { c -> c in "0123456789ABCDEF" } && it != me }
    }

    fun phone(to: String) = if (to == Router.ANY_ADMIN) ADMIN else SosAdvert.phoneId(to)

    fun device(phone: Long) = "%06X".format(phone and 0xFFFFFF)

    /** The same SOS over both routes: same sender, time within 2 s. */
    fun sameSos(sender: String, createdAtMs: Long, device: String, timeSec: Long) =
        sender.substringAfterLast('@') == device && abs(createdAtMs / 1000 - timeSec) <= 2

    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    private fun put(b: ByteArray, at: Int, v: Long, n: Int) {
        for (i in 0 until n) b[at + i] = (v shr (8 * i)).toByte()
    }

    private fun get(b: ByteArray, at: Int, n: Int) = (0 until n).fold(0L) { v, i -> v or ((b[at + i].toLong() and 0xFF) shl (8 * i)) }

    private fun mac(b: ByteArray, n: Int, key: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        update(b, 0, n)
        doFinal()
    }

    private fun tag(b: ByteArray, n: Int, size: Int, key: ByteArray) = mac(b, n, key).copyOf(size)

    private fun tagged(b: ByteArray, n: Int, size: Int, key: ByteArray) =
        MessageDigest.isEqual(tag(b, n, size, key), b.copyOfRange(n, n + size))
}
