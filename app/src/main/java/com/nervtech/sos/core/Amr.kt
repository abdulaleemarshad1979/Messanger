package com.nervtech.sos.core

/** AMR-NB frames as they come from the encoder: one header byte (frame type) plus a fixed-size body. */
object Amr {
    private val BODY = intArrayOf(12, 13, 15, 17, 19, 20, 26, 31, 5) // frame types 0..8; 15 = no data

    /** Splits concatenated frames; stops at the first damaged or truncated one. */
    fun split(b: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var at = 0
        while (at < b.size) {
            val type = (b[at].toInt() shr 3) and 15
            val size = 1 + when { type < BODY.size -> BODY[type]; type == 15 -> 0; else -> return out }
            if (at + size > b.size) break
            out += b.copyOfRange(at, at + size)
            at += size
        }
        return out
    }
}
