package com.nervtech.sos.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioFramesTest {
    private fun packets(frames: List<ByteArray>, codec: Byte = AudioFrames.OPUS): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        AudioFrames.Batch(codec) { out += it }.apply { frames.forEach(::add) }
        return out
    }

    private fun frame(size: Int, i: Int = 1) = ByteArray(size) { (it + i).toByte() }

    @Test fun roundTrip() {
        val frames = List(16) { frame(20 + it, it) }
        val sent = packets(frames)
        assertEquals(2, sent.size)
        val got = sent.map(AudioFrames::unpack)
        assertTrue(got.all { it.first == AudioFrames.OPUS && it.second.size == 8 })
        got.flatMap { it.second }.forEachIndexed { i, f -> assertArrayEquals(frames[i], f) }
        assertEquals(AudioFrames.AMR, AudioFrames.unpack(packets(List(8) { frame(21) }, AudioFrames.AMR)[0]).first)
    }

    @Test fun largeFramesFlushEarlyAndNeverExceedTheCap() {
        val sent = packets(List(20) { frame(100) })
        assertTrue(sent.all { it.size <= AudioFrames.MAX_BYTES })
        assertEquals(18, sent.sumOf { AudioFrames.unpack(it).second.size }) // 3 per packet, 2 still waiting
        assertTrue("impossible frames are skipped", packets(List(9) { frame(256) } + List(9) { ByteArray(0) }).isEmpty())
    }

    @Test fun truncatedKeepsWholeFrames() {
        val blob = packets(List(8) { frame(30) })[0]
        for (n in 0..blob.size) assertEquals(maxOf(n - 1, 0) / 31, AudioFrames.unpack(blob.copyOf(n)).second.size)
    }

    @Test fun hostileInput() {
        assertTrue(AudioFrames.unpack(ByteArray(0)).second.isEmpty())
        assertTrue(AudioFrames.unpack(byteArrayOf(AudioFrames.OPUS)).second.isEmpty())
        assertTrue("length past the end", AudioFrames.unpack(byteArrayOf(AudioFrames.OPUS, -1, 1, 2)).second.isEmpty())
        assertTrue("zero length", AudioFrames.unpack(byteArrayOf(AudioFrames.OPUS, 0, 1, 2)).second.isEmpty())
        assertTrue("unknown codec", AudioFrames.unpack(byteArrayOf(9, 1, 1)).second.isEmpty())
        val many = byteArrayOf(AudioFrames.OPUS) + ByteArray(4_000) { 1 }
        assertEquals(AudioFrames.PER_PACKET, AudioFrames.unpack(many).second.size)
        val random = java.util.Random(1)
        repeat(2_000) { AudioFrames.unpack(ByteArray(random.nextInt(400)).also(random::nextBytes)) }
    }

    @Test fun opusHeadIsAValidIdentificationHeader() {
        val head = AudioFrames.opusHead(16_000)
        assertEquals(19, head.size)
        assertEquals("OpusHead", String(head, 0, 8))
        assertArrayEquals(byteArrayOf(1, 1, 0, 0, 0x80.toByte(), 0x3E, 0, 0, 0, 0, 0), head.copyOfRange(8, 19))
    }

    private fun page(payload: Int) = "OggS".toByteArray() + ByteArray(22) +
        if (payload == 0) byteArrayOf(0) else byteArrayOf(1, payload.toByte()) + ByteArray(payload)

    @Test fun headerOnlyClipsHaveNoSound() {
        assertFalse(AudioFrames.hasSound(ByteArray(0)))
        assertFalse(AudioFrames.hasSound("#!AMR\n".toByteArray()))
        assertTrue(AudioFrames.hasSound("#!AMR\n".toByteArray() + frame(13)))
        val headers = page(19) + page(40)
        assertFalse(AudioFrames.hasSound(headers))
        assertFalse("empty last page", AudioFrames.hasSound(headers + page(0)))
        assertFalse("cut off", AudioFrames.hasSound(headers + page(50).copyOf(27)))
        assertTrue(AudioFrames.hasSound(headers + page(50)))
    }

    @Test fun oversizeOggClipIsCutAtAPageBoundary() {
        val headers = page(19) + page(40)
        val clip = (1..500).fold(headers) { c, _ -> c + page(40) } // 10 s at 16 kbit/s, one page per frame
        val max = Voice.CHUNK_BYTES * Voice.MAX_CHUNKS
        assertTrue("does not fit as recorded", clip.size > max)
        val cut = AudioFrames.fit(clip, max)
        assertTrue(cut.size <= max && cut.size > max - page(40).size)
        assertEquals(0, (cut.size - headers.size) % page(40).size)
        assertArrayEquals(clip.copyOf(cut.size), cut)
        assertArrayEquals(headers, AudioFrames.fit(headers, max))
        val amr = "#!AMR\n".toByteArray() + frame(100)
        assertArrayEquals(amr, AudioFrames.fit(amr, 50)) // AMR cannot overrun at its bit rate; left alone
    }
}
