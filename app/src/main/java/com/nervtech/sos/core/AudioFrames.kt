package com.nervtech.sos.core

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The audio of one call packet: a codec tag, then each frame behind a one-byte length (Opus frames vary in size).
 * Every blob names its own codec, so the repeated previous packet decodes on its own and the two phones may differ.
 */
object AudioFrames {
    const val OPUS: Byte = 1
    const val AMR: Byte = 2
    const val PER_PACKET = 8    // 160 ms of 20 ms frames
    const val MAX_BYTES = 320   // one blob; it travels twice as base64 and the packet must fit one datagram

    /** Collects encoder frames and hands each full packet to [emit]; flushes early rather than exceed [MAX_BYTES]. */
    class Batch(private val codec: Byte, private val emit: (ByteArray) -> Unit) {
        private val out = ByteArrayOutputStream()
        private var count = 0

        fun add(frame: ByteArray) {
            if (frame.isEmpty() || frame.size > minOf(255, MAX_BYTES - 2)) return // could never be sent
            if (count > 0 && out.size() + 1 + frame.size > MAX_BYTES) flush()
            if (count == 0) out.write(codec.toInt())
            out.write(frame.size)
            out.write(frame)
            if (++count == PER_PACKET) flush()
        }

        private fun flush() {
            emit(out.toByteArray())
            out.reset(); count = 0
        }
    }

    /** Untrusted input: the codec tag and the whole frames before any damage. Empty for an unknown tag. */
    fun unpack(b: ByteArray): Pair<Byte, List<ByteArray>> {
        val codec = b.firstOrNull() ?: return 0.toByte() to emptyList()
        val frames = ArrayList<ByteArray>()
        var at = 1
        while ((codec == OPUS || codec == AMR) && at < b.size && frames.size < PER_PACKET) {
            val size = b[at].toInt() and 255
            if (size == 0 || at + 1 + size > b.size) break
            frames += b.copyOfRange(at + 1, at + 1 + size)
            at += 1 + size
        }
        return codec to frames
    }

    /** OpusHead identification header (RFC 7845): the decoder's csd-0. Mono, no pre-skip for a live stream. */
    fun opusHead(rate: Int): ByteArray = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
        .put("OpusHead".toByteArray()).put(1).put(1).putShort(0).putInt(rate).putShort(0).put(0).array()

    /**
     * True if a recorded clip holds sound and not only its container header. An Ogg header has no fixed size:
     * two pages (OpusHead, OpusTags) come first, so look for a later page with a payload.
     */
    fun hasSound(clip: ByteArray): Boolean {
        if (!clip.startsWith("OggS")) return clip.size > if (clip.startsWith("#!AMR\n")) 6 else 0
        return pages(clip).drop(2).any { (end, payload) -> end <= clip.size && payload > 0 }
    }

    /**
     * Cuts an Ogg clip to its last whole page within [max] bytes. Android writes one page per 20 ms frame,
     * so the headers add about 40 % and a full-length clip can overrun; losing its tail beats losing it all.
     */
    fun fit(clip: ByteArray, max: Int): ByteArray =
        if (clip.size <= max || !clip.startsWith("OggS")) clip
        else clip.copyOf(pages(clip).map { it.first }.takeWhile { it <= max }.lastOrNull() ?: 0)

    /** (end offset, payload size) of each Ogg page whose header is all there; an end may lie past the clip. */
    private fun pages(clip: ByteArray) = sequence {
        var at = 0
        while (at + 27 <= clip.size && String(clip, at, 4) == "OggS") {
            val segments = clip[at + 26].toInt() and 255
            if (at + 27 + segments > clip.size) break
            val payload = (0 until segments).sumOf { clip[at + 27 + it].toInt() and 255 }
            at += 27 + segments + payload
            yield(at to payload)
        }
    }

    private fun ByteArray.startsWith(s: String) = size >= s.length && String(this, 0, s.length) == s
}
