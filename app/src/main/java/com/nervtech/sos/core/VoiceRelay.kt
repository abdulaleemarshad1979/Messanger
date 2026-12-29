package com.nervtech.sos.core

import com.nervtech.sos.voice.VoicePacket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Live voice through relay phones (docs/VOICE_PROTOCOL.md section 3). A relay holds no key: it passes a binary voice
 * packet on by its stream id, along the way the call's ring came, and to nobody else. There is no hop limit; a packet
 * seen before is dropped. Not thread-safe: call from one thread.
 */
class VoiceRelay {
    /** [toCallee] is learned from the first packet coming back: the callee may be "any admin" when the ring passes. */
    private class Ends(val toCaller: String, var toCallee: String? = null)

    private data class Seen(val stream: Int, val type: Int, val seq: Int)

    private val calls = object : LinkedHashMap<Int, Ends>() {
        override fun removeEldestEntry(eldest: Map.Entry<Int, Ends>) = size > MAX_CALLS
    }
    private val seen = object : LinkedHashMap<Seen, Unit>() {
        override fun removeEldestEntry(eldest: Map.Entry<Seen, Unit>) = size > MAX_SEEN
    }

    /** Someone else's ring for [callId] came in on link [from]. The first one stays. */
    fun ring(callId: String, from: String) {
        calls.getOrPut(stream(callId, caller = false)) { Ends(from) }
    }

    fun toCaller(callId: String): String? = calls[stream(callId, caller = false)]?.toCaller

    fun linkDown(link: String) {
        calls.values.removeAll { it.toCaller == link }
        calls.values.forEach { if (it.toCallee == link) it.toCallee = null }
    }

    /** The link to pass [b], received on [from], on to. Null: not for passing on. */
    fun forward(b: ByteArray, from: String): String? {
        if (b.size !in VoicePacket.HEADER..MAX_BYTES || b[0] != VoicePacket.MAGIC) return null
        val header = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        val stream = header.getInt(3)
        val ends = calls[stream or 1] ?: return null
        val to = if (stream and 1 == 0) { // the caller's voice
            ends.toCallee.takeIf { from == ends.toCaller }
        } else {
            if (from == ends.toCaller) return null
            if (ends.toCallee == null) ends.toCallee = from
            ends.toCaller.takeIf { from == ends.toCallee }
        } ?: return null
        return to.takeIf { seen.put(Seen(stream, b[1].toInt() and 7, header.getInt(7)), Unit) == null }
    }

    companion object {
        const val MAX_CALLS = 32
        private const val MAX_SEEN = 1024
        private const val MAX_BYTES = 1024

        /** Both ends and every relay work out the two stream ids of a call from its id: even = caller, odd = callee. */
        fun stream(callId: String, caller: Boolean): Int {
            val odd = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(callId.toByteArray())).int or 1
            return if (caller) odd - 1 else odd
        }
    }
}
