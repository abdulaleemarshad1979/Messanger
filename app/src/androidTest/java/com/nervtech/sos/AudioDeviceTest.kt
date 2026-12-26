package com.nervtech.sos

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaPlayer
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.nervtech.sos.core.AudioFrames
import com.nervtech.sos.core.Voice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** Runs the audio code on real codecs and the real microphone. Nothing is sent; test files are deleted. */
@RunWith(AndroidJUnit4::class)
class AudioDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val ctx = instrumentation.targetContext
    private val clipMax = Voice.CHUNK_BYTES * Voice.MAX_CHUNKS

    private fun say(line: String) = instrumentation.sendStatus(0, Bundle().apply { putString("stream", "\n$line") })

    /** Runs [body] with the app's activity in front: Android gives a background app a silent microphone. */
    private fun inFront(body: () -> Unit) {
        assumeTrue(
            "RECORD_AUDIO not granted",
            ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
        )
        val activity: Activity = instrumentation.startActivitySync(
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        try { body() } finally { activity.finish() }
    }

    /** Feeds [input] through a started codec and returns its output buffers; [onFormat] sees the output format. */
    private fun run(c: MediaCodec, input: List<ByteArray>, onFormat: (MediaFormat) -> Unit = {}): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        val info = MediaCodec.BufferInfo()
        var next = 0
        val deadline = System.currentTimeMillis() + 20_000
        while (true) {
            assertTrue("codec stalled", System.currentTimeMillis() < deadline)
            if (next <= input.size) {
                val i = c.dequeueInputBuffer(10_000)
                if (i >= 0) {
                    val frame = input.getOrNull(next)
                    if (frame != null) c.getInputBuffer(i)!!.put(frame)
                    val flags = if (frame == null) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                    c.queueInputBuffer(i, 0, frame?.size ?: 0, next * 20_000L, flags)
                    next++
                }
            }
            val o = c.dequeueOutputBuffer(info, 10_000)
            if (o < 0) continue
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                onFormat(c.getOutputFormat(o))
                out += ByteArray(info.size).also { c.getOutputBuffer(o)!!.apply { position(info.offset) }.get(it) }
            }
            val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            c.releaseOutputBuffer(o, false)
            if (end) return out
        }
    }

    @Test fun opusRoundTrip() {
        val rate = CallAudio.OPUS_RATE
        // 440 Hz 1 s, pause 0.5 s, 1000 Hz 1 s, pause; 152 frames of 20 ms = 19 full packets.
        val pcm = ByteBuffer.allocate(152 * 640).order(ByteOrder.nativeOrder())
        for (n in 0 until 152 * 320) {
            val t = n.toDouble() / rate
            val hz = when { t < 1.0 -> 440; t in 1.5..2.5 -> 1000; else -> 0 }
            pcm.putShort((12000 * sin(2 * PI * hz * t)).toInt().toShort())
        }
        val chunks = pcm.array().toList().chunked(640) { it.toByteArray() }
        val enc = CallAudio.encoder(MediaFormat.MIMETYPE_AUDIO_OPUS, rate, 12_000)
        val frames = try { run(enc, chunks) } finally { enc.release() }

        val blobs = ArrayList<ByteArray>()
        val batch = AudioFrames.Batch(AudioFrames.OPUS) { blobs += it }
        frames.forEach(batch::add)
        val sizes = frames.map { it.size }
        say("round trip: ${chunks.size} x 20 ms in, ${frames.size} frames, size min ${sizes.min()} avg ${sizes.average().toInt()} max ${sizes.max()}; ${blobs.size} blobs, max ${blobs.maxOf { it.size }} bytes")
        assertTrue("frames ${frames.size}", abs(frames.size - chunks.size) <= 2)
        assertTrue(sizes.all { it in 1..255 })
        assertTrue(blobs.all { it.size <= AudioFrames.MAX_BYTES })
        val unpacked = blobs.flatMap { AudioFrames.unpack(it).second }
        assertTrue(unpacked.size >= frames.size - 7)
        unpacked.forEachIndexed { i, f -> assertTrue(f.contentEquals(frames[i])) }

        var outRate = 0
        val dec = CallAudio.decoder(AudioFrames.OPUS)
        val out = try { run(dec, unpacked) { outRate = it.getInteger(MediaFormat.KEY_SAMPLE_RATE) } } finally { dec.release() }
        val bytes = out.sumOf { it.size }
        val all = ByteBuffer.allocate(bytes).also { b -> out.forEach { b.put(it) } }
        all.flip()
        val samples = ShortArray(bytes / 2).also { all.order(ByteOrder.nativeOrder()).asShortBuffer().get(it) }
        val seconds = samples.size.toDouble() / outRate
        fun pitch(from: Double, to: Double): Int {
            var rising = 0
            for (n in (from * outRate).toInt() + 1 until (to * outRate).toInt()) if (samples[n - 1] < 0 && samples[n] >= 0) rising++
            return (rising / (to - from)).toInt()
        }
        val low = pitch(0.2, 0.8)
        val high = pitch(1.7, 2.3)
        say("decoded: $outRate Hz, ${samples.size} samples = ${"%.3f".format(seconds)} s, pitch $low Hz (440) and $high Hz (1000)")
        assertEquals(unpacked.size * 0.02, seconds, 0.1)
        assertEquals(440.0, low.toDouble(), 10.0)
        assertEquals(1000.0, high.toDouble(), 20.0)

        // What a bare decoder does with damage; the call path's handling is asserted in liveLoop.
        val good = unpacked.take(10)
        for ((name, bad) in listOf(
            "truncated" to good[5].copyOf(good[5].size / 2),
            "garbage" to ByteArray(60) { (it * 37 + 11).toByte() },
            "all 0xFF" to ByteArray(200) { -1 },
        )) {
            val d = CallAudio.decoder(AudioFrames.OPUS)
            val result = try {
                runCatching { run(d, good + listOf(bad) + good).size }
                    .fold({ "survived, $it buffers out for 21 frames in" }, { "threw ${it.javaClass.simpleName}: ${it.message}" })
            } finally { d.release() }
            say("bare decoder, $name frame: $result")
        }
    }

    @Test fun liveLoop() = inFront {
        val blobs = CopyOnWriteArrayList<Pair<Long, ByteArray>>()
        val errors = CopyOnWriteArrayList<String>()
        val loop = AtomicReference<CallAudio>()
        val audio = CallAudio(ctx, { blobs += System.nanoTime() to it; loop.get()?.play(it) }, { errors += it })
        loop.set(audio)
        var before = 0L
        var codecs = ""
        var after = 0L
        try {
            Thread.sleep(2500)
            before = audio.decoded
            val real = blobs.last().second
            // A frame cut short (with a matching length byte), garbage, all ones, and a blob cut mid-frame.
            val half = AudioFrames.unpack(real).second.first().let { it.copyOf(maxOf(1, it.size / 2)) }
            for (bad in listOf(
                byteArrayOf(AudioFrames.OPUS, half.size.toByte()) + half,
                byteArrayOf(AudioFrames.OPUS, 60) + ByteArray(60) { (it * 37 + 11).toByte() },
                byteArrayOf(AudioFrames.OPUS, 200.toByte()) + ByteArray(200) { -1 },
                real.copyOf(real.size - 5),
            )) {
                audio.play(bad)
                Thread.sleep(300)
            }
            after = audio.decoded
            Thread.sleep(2000)
            codecs = audio.codecs
            say("live: decoded $before bytes before damage, $after after it, ${audio.decoded} at end; skipped ${audio.dropped}")
            assertTrue("no audio out", before > 0)
            assertTrue("playback stopped after damaged frames", audio.decoded > after)
        } finally {
            loop.set(null)
            audio.stop()
        }
        val rate = (blobs.size - 1) / ((blobs.last().first - blobs.first().first) / 1e9)
        val frames = blobs.flatMap { AudioFrames.unpack(it.second).second }
        say("live: ${blobs.size} packets, ${"%.2f".format(rate)}/s, blob ${blobs.minOf { it.second.size }}..${blobs.maxOf { it.second.size }} bytes, frame ${frames.minOf { it.size }}..${frames.maxOf { it.size }} bytes, $codecs, errors $errors")
        assertEquals(emptyList<String>(), errors.toList())
        assertEquals("codec out Opus in Opus", codecs)
        assertTrue("rate $rate", rate in 5.5..7.5)
        assertTrue(blobs.all { it.second.size <= AudioFrames.MAX_BYTES })
    }

    @Test fun opusClip() = clip(opus = true)

    @Test fun amrClip() = clip(opus = false)

    private fun clip(opus: Boolean) = inFront {
        val raw = File(ctx.cacheDir, "devicetest-clip")
        val played = File(ctx.cacheDir, "devicetest-clip.amr") // the name received clips are stored under
        try {
            val r = Recorder.open(ctx, raw, opus)
            try {
                Thread.sleep(Recorder.MAX_SECONDS * 1000L + 500)
                runCatching { r.stop() } // may throw after the max-duration auto-stop
            } finally {
                r.release()
            }
            val audio = raw.readBytes()
            val fitted = AudioFrames.fit(audio, clipMax)
            played.writeBytes(fitted)
            val p = MediaPlayer()
            val ms = try {
                p.setDataSource(played.absolutePath)
                p.prepare()
                p.duration
            } finally {
                p.release()
            }
            say("${if (opus) "Opus" else "AMR"} clip: ${audio.size} bytes (limit $clipMax), after fit ${fitted.size}, duration $ms ms")
            assertTrue(AudioFrames.hasSound(audio))
            assertTrue("size ${audio.size}", audio.size <= clipMax)
            assertEquals(Recorder.MAX_SECONDS * 1000.0, ms.toDouble(), 1000.0)
        } finally {
            raw.delete()
            played.delete()
        }
    }
}
