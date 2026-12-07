package com.nervtech.sos.core

import java.util.Base64

/**
 * A voice clip travels as many small VOICE packets so each fits one UDP datagram (no IP fragmentation).
 * Chunk id = "<voiceId>.<index>", msg = "<total>:<base64>". One ACK with ackFor = voiceId covers them all.
 */
object Voice {
    const val CHUNK_BYTES = 525
    const val MAX_CHUNKS = 64 // ~33 KB; a 10 s AMR-NB clip is 8-16 KB

    private val ID = Regex("([A-Za-z0-9-]{1,40})\\.(\\d{1,2})") // the voiceId becomes a file name on the admin

    data class Chunk(val voiceId: String, val index: Int, val total: Int, val data: ByteArray)

    fun split(audio: ByteArray): List<String> {
        val parts = audio.asList().chunked(CHUNK_BYTES)
        require(parts.size in 1..MAX_CHUNKS) { "clip empty or too long" }
        return parts.map { "${parts.size}:${Base64.getEncoder().encodeToString(it.toByteArray())}" }
    }

    fun parse(p: Packet): Chunk? = runCatching {
        val (voiceId, index) = ID.matchEntire(p.id)!!.destructured
        val total = p.msg.substringBefore(':').toInt()
        val data = Base64.getDecoder().decode(p.msg.substringAfter(':'))
        Chunk(voiceId, index.toInt(), total, data).takeIf { total in 1..MAX_CHUNKS && it.index < total }
    }.getOrNull()
}
