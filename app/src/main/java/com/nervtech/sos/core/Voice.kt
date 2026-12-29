package com.nervtech.sos.core

import java.util.Base64

/**
 * A voice clip travels as many small VOICE packets so each fits one UDP datagram (no IP fragmentation).
 * Chunk id = "<voiceId>.<index>", msg = "<total>:<base64>", or "<total>/<callId>:<base64>" for a clip that belongs
 * to a call and is meant for one phone only. One ACK with ackFor = voiceId covers them all.
 */
object Voice {
    const val CHUNK_BYTES = 525
    const val MAX_CHUNKS = 64 // ~33 KB; a 10 s clip is about 8 KB of AMR or 34 KB of Ogg Opus (cut to fit)

    private val ID = Regex("([A-Za-z0-9-]{1,40})\\.(\\d{1,2})") // the voiceId becomes a file name on the admin

    data class Chunk(val voiceId: String, val index: Int, val total: Int, val data: ByteArray, val callId: String)

    fun split(audio: ByteArray, callId: String = ""): List<String> {
        val count = (audio.size + CHUNK_BYTES - 1) / CHUNK_BYTES
        require(count in 1..MAX_CHUNKS) { "clip empty or too long" }
        val head = "$count${if (callId.isEmpty()) "" else "/$callId"}:"
        return List(count) {
            val chunk = audio.copyOfRange(it * CHUNK_BYTES, minOf((it + 1) * CHUNK_BYTES, audio.size))
            head + Base64.getEncoder().encodeToString(chunk)
        }
    }

    fun parse(p: Packet): Chunk? = runCatching {
        val (voiceId, index) = ID.matchEntire(p.id)!!.destructured
        val head = p.msg.substringBefore(':')
        val total = head.substringBefore('/').toInt()
        val data = Base64.getDecoder().decode(p.msg.substringAfter(':'))
        Chunk(voiceId, index.toInt(), total, data, head.substringAfter('/', "")).takeIf { total in 1..MAX_CHUNKS && it.index < total }
    }.getOrNull()
}
