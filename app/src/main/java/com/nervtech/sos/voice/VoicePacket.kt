package com.nervtech.sos.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * docs/VOICE_PROTOCOL.md section 3. Little endian:
 *   0 0xA1 | 1 type(bits 0-2) START(3) END(4) | 2 hop | 3 stream(4) | 7 seq(4) | 11 time(4) | 15 codec(0-2) n(3-6)
 *   16 frames as [length][bytes], n new ones then the previous packet's, encrypted | tag(16)
 * AES-256-GCM (the key length decides) with a 128-bit tag authenticates every header byte except hop, which is unused.
 */
class VoicePacket(
    val stream: Int,            // random per talker per call
    val seq: Int,               // one counter per stream and type
    val time: Int,              // media time of frames[0], in 20 ms units
    val frames: List<ByteArray>,
    val prev: List<ByteArray> = emptyList(),
    val start: Boolean = false,
    val end: Boolean = false,
    val type: Int = AUDIO,
    val codec: Int = OPUS,
    val hop: Int = 5,
) {
    fun seal(key: ByteArray): ByteArray {
        require(key.size == 32) { "AES-256 only" }
        require(frames.size <= 15 && (frames + prev).all { it.size in 1..255 }) { "bad frames" }
        val header = ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN)
            .put(MAGIC).put((type or (if (start) 8 else 0) or (if (end) 16 else 0)).toByte()).put(hop.toByte())
            .putInt(stream).putInt(seq).putInt(time).put((codec or (frames.size shl 3)).toByte()).array()
        val body = ByteBuffer.allocate((frames + prev).sumOf { it.size + 1 })
        (frames + prev).forEach { body.put(it.size.toByte()).put(it) }
        return header + cipher(Cipher.ENCRYPT_MODE, key, header).doFinal(body.array())
    }

    companion object {
        const val MAGIC = 0xA1.toByte() // never '{', so it cannot be taken for the app's JSON packets
        const val AUDIO = 1
        const val PING = 2 // no frames: keeps a relayed path checked
        const val PONG = 3
        const val OPUS = 1
        const val HEADER = 16
        private const val TAG = 16

        private fun cipher(mode: Int, key: ByteArray, header: ByteArray): Cipher {
            // Nonce = stream, type, seq: unique per key as long as each type keeps its own counter.
            val nonce = ByteArray(12)
            header.copyInto(nonce, 0, 3, 7)
            nonce[4] = (header[1].toInt() and 7).toByte()
            header.copyInto(nonce, 8, 7, 11)
            return Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG * 8, nonce))
                updateAAD(header, 0, 2)
                updateAAD(header, 3, HEADER - 3)
            }
        }

        /** Untrusted input from the radio: anything malformed or not sealed with [key] is null. */
        fun open(b: ByteArray, key: ByteArray): VoicePacket? {
            if (b.size < HEADER + TAG || b[0] != MAGIC) return null
            val header = b.copyOf(HEADER)
            val body = runCatching { cipher(Cipher.DECRYPT_MODE, key, header).doFinal(b, HEADER, b.size - HEADER) }
                .getOrNull() ?: return null
            val all = ArrayList<ByteArray>()
            var at = 0
            while (at < body.size) {
                val n = body[at].toInt() and 255
                if (n == 0 || at + 1 + n > body.size) return null
                all += body.copyOfRange(at + 1, at + 1 + n)
                at += 1 + n
            }
            val h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val flags = header[1].toInt()
            val count = (header[15].toInt() shr 3) and 15
            if (count > all.size) return null
            return VoicePacket(
                h.getInt(3), h.getInt(7), h.getInt(11), all.subList(0, count), all.subList(count, all.size),
                start = flags and 8 != 0, end = flags and 16 != 0, type = flags and 7,
                codec = header[15].toInt() and 7, hop = header[2].toInt() and 255,
            )
        }
    }
}
