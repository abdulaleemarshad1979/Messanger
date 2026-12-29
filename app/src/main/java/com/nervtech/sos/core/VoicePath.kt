package com.nervtech.sos.core

import com.nervtech.sos.voice.VoicePacket

/**
 * One end of a live voice path through relay phones: the check before it is used, and the pings that show it still
 * carries. [sendKey] is shared with this end's `Talk`, which is safe because each packet type counts for itself.
 * One instance per key.
 */
class VoicePath(
    callId: String,
    caller: Boolean,
    val sendKey: ByteArray,
    private val receiveKey: ByteArray,
    var link: String = "", // the neighbour the peer is reached through
) {
    val stream = VoiceRelay.stream(callId, caller)
    private val theirs = VoiceRelay.stream(callId, !caller)
    var heardAt = 0L
    /** A ping of mine came back answered: the path carries both ways. */
    var answered = false
        private set
    private var pings = 0
    private var pongs = 0
    private val newest = IntArray(8) { -1 } // by packet type

    fun ping() = packet(VoicePacket.PING, pings++)

    private fun packet(type: Int, seq: Int) = VoicePacket(stream, seq, 0, emptyList(), type = type).seal(sendKey)

    /** Untrusted bytes from link [from]. Null: not the peer's. Otherwise what to send back there, often nothing. */
    fun receive(data: ByteArray, from: String, now: Long): ByteArray? {
        val p = VoicePacket.open(data, receiveKey)?.takeIf { it.stream == theirs } ?: return null
        if (p.seq <= newest[p.type]) return ByteArray(0) // late or replayed: no proof the path carries now
        newest[p.type] = p.seq
        heardAt = now
        link = from
        if (p.type == VoicePacket.PONG) answered = true
        return if (p.type == VoicePacket.PING) packet(VoicePacket.PONG, pongs++) else ByteArray(0)
    }

    fun lost(now: Long) = now - heardAt > LOST_MS

    companion object { const val LOST_MS = 8_000L }
}
