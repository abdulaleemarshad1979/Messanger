package com.nervtech.sos

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import com.nervtech.sos.core.Amr
import com.nervtech.sos.core.AudioFrames
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Microphone -> Opus 12 kbit/s, or AMR-NB where there is no Opus encoder (both sent twice) -> [onFrames],
 * and received frames of either codec -> speaker.
 * One capture and one playback thread; both release their own codec. [onFrames] and [onError] run on those threads.
 */
@SuppressLint("MissingPermission") // the call screen asks for RECORD_AUDIO before a call can start
class CallAudio(ctx: Context, private val onFrames: (ByteArray) -> Unit, private val onError: (String) -> Unit) {
    private val am = ctx.getSystemService(AudioManager::class.java)
    private val incoming = LinkedBlockingQueue<ByteArray>(QUEUE)
    @Volatile private var running = true
    @Volatile var dropped = 0; private set
    @Volatile var decoded = 0L; private set // PCM bytes sent to the speaker
    @Volatile private var sending = "?"
    @Volatile private var receiving = "?"
    /** For the call counters: an AMR fallback sounds like a working call, so it has to be visible. */
    val codecs get() = "codec out $sending in $receiving"

    init {
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        speaker(true)
        thread(name = "call-tx") { guard("microphone") { capture() } }
        thread(name = "call-rx") { guard("speaker") { playback() } }
    }

    /** Keeps delay bounded: when playback falls behind, the oldest audio is thrown away. */
    fun play(data: ByteArray) {
        while (!incoming.offer(data)) { incoming.poll(); dropped++ }
    }

    fun stop() {
        running = false
        speaker(false)
        am.mode = AudioManager.MODE_NORMAL
    }

    private fun speaker(on: Boolean) {
        if (Build.VERSION.SDK_INT >= 31) {
            if (!on) am.clearCommunicationDevice()
            else am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                ?.let { am.setCommunicationDevice(it) }
        } else {
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = on
        }
    }

    private fun guard(what: String, body: () -> Unit) {
        runCatching(body).onFailure { if (running) onError("$what failed: ${it.message}") }
    }

    private fun capture() {
        // Android has an Opus encoder only from 10, and not every phone need accept these settings.
        val opus = if (Build.VERSION.SDK_INT < 29) null
        else runCatching { encoder(MediaFormat.MIMETYPE_AUDIO_OPUS, OPUS_RATE, 12_000) }.getOrNull()
        val rate = if (opus != null) OPUS_RATE else AMR_RATE
        val pcm20ms = rate / 50 * 2 // bytes
        sending = if (opus != null) "Opus" else "AMR"
        var enc: MediaCodec? = opus
        var rec: AudioRecord? = null
        try {
            val c = opus ?: encoder(MediaFormat.MIMETYPE_AUDIO_AMR_NB, AMR_RATE, 7_950)
            enc = c
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val mic = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, // this source applies echo cancellation
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, pcm20ms * 10),
            )
            rec = mic
            mic.startRecording()
            val info = MediaCodec.BufferInfo()
            val batch = AudioFrames.Batch(if (opus != null) AudioFrames.OPUS else AudioFrames.AMR) { if (running) onFrames(it) }
            var samples = 0L
            while (running) {
                val i = c.dequeueInputBuffer(10_000)
                if (i >= 0) {
                    val buf = c.getInputBuffer(i)!!
                    val n = mic.read(buf, minOf(pcm20ms, buf.capacity()))
                    check(n >= 0) { "read error $n" }
                    c.queueInputBuffer(i, 0, n, samples * 1_000_000 / rate, 0)
                    samples += n / 2
                }
                var o = c.dequeueOutputBuffer(info, 0)
                while (o != MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (o >= 0) {
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                            val bytes = ByteArray(info.size)
                            c.getOutputBuffer(o)!!.apply { position(info.offset) }.get(bytes)
                            // One Opus buffer is one frame; an AMR buffer may hold several.
                            if (opus != null) batch.add(bytes) else Amr.split(bytes).forEach(batch::add)
                        }
                        c.releaseOutputBuffer(o, false)
                    }
                    o = c.dequeueOutputBuffer(info, 0)
                }
            }
        } finally {
            runCatching { rec?.stop() }
            rec?.release()
            enc?.release()
        }
    }

    private fun track(rate: Int): AudioTrack {
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            )
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
            )
            .setBufferSizeInBytes(maxOf(min, rate / 50 * 2 * AudioFrames.PER_PACKET))
            .build()
    }

    private fun playback() {
        var dec: MediaCodec? = null
        var track: AudioTrack? = null
        try {
            var codec: Byte = 0 // what [dec] decodes; the other phone's choice, known only when audio arrives
            var rate = 0
            var pts = 0L
            var fails = 0
            val info = MediaCodec.BufferInfo()
            fun drain() {
                val c = dec ?: return
                var o = c.dequeueOutputBuffer(info, 0)
                while (o != MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (o >= 0) {
                        // The decoder picks the rate (an Opus one need not put out the rate it was given), so ask it.
                        val r = c.getOutputFormat(o).getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (r != rate) {
                            track?.release()
                            track = track(r).also { it.play() }
                            rate = r
                        }
                        val pcm = ByteArray(info.size)
                        c.getOutputBuffer(o)!!.apply { position(info.offset) }.get(pcm)
                        track?.write(pcm, 0, pcm.size)
                        if (pcm.isNotEmpty()) { decoded += pcm.size; fails = 0 }
                        c.releaseOutputBuffer(o, false)
                    }
                    o = c.dequeueOutputBuffer(info, 0)
                }
            }
            while (running) {
                val data = incoming.poll(40, TimeUnit.MILLISECONDS)
                val (tag, frames) = AudioFrames.unpack(data ?: ByteArray(0))
                // A damaged frame can leave the decoder in its error state: start a new one, do not end the call.
                try {
                    if (frames.isNotEmpty() && tag != codec) {
                        dec?.release()
                        dec = null
                        dec = decoder(tag)
                        codec = tag
                        receiving = if (tag == AudioFrames.OPUS) "Opus" else "AMR"
                    }
                    for (frame in frames) {
                        val c = dec ?: break
                        var i = c.dequeueInputBuffer(10_000)
                        while (i < 0 && running) { drain(); i = c.dequeueInputBuffer(10_000) }
                        if (i < 0) break
                        c.getInputBuffer(i)!!.put(frame)
                        c.queueInputBuffer(i, 0, frame.size, pts, 0)
                        pts += 20_000
                        drain()
                    }
                    drain()
                } catch (e: IllegalStateException) { // MediaCodec.CodecException is one
                    Log.w("CallAudio", "decoder failed, restarting it: ${e.message}")
                    if (++fails > MAX_DECODE_FAILS) throw e
                    dec?.release()
                    dec = null
                    codec = 0
                }
            }
        } finally {
            track?.release()
            dec?.release()
        }
    }

    internal companion object {
        const val AMR_RATE = 8000
        const val OPUS_RATE = 16000
        const val QUEUE = 3 // about 0.5 s of backlog at most
        const val MAX_DECODE_FAILS = 5 // in a row with no audio out: the decoder is broken, not one frame

        fun amrFormat() = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AMR_NB, AMR_RATE, 1)

        fun encoder(mime: String, rate: Int, bitRate: Int): MediaCodec {
            val c = MediaCodec.createEncoderByType(mime)
            try {
                c.configure(
                    MediaFormat.createAudioFormat(mime, rate, 1).apply { setInteger(MediaFormat.KEY_BIT_RATE, bitRate) },
                    null, null, MediaCodec.CONFIGURE_FLAG_ENCODE,
                )
                c.start()
            } catch (e: Exception) {
                c.release()
                throw e
            }
            return c
        }

        fun decoder(codec: Byte): MediaCodec {
            val format = if (codec == AudioFrames.AMR) amrFormat()
            else MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, OPUS_RATE, 1).apply {
                fun nanos(v: Long) = ByteBuffer.wrap(ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(v).array())
                setByteBuffer("csd-0", ByteBuffer.wrap(AudioFrames.opusHead(OPUS_RATE)))
                setByteBuffer("csd-1", nanos(0))          // pre-skip, matching OpusHead
                setByteBuffer("csd-2", nanos(80_000_000)) // seek pre-roll
            }
            val c = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            try {
                c.configure(format, null, null, 0)
                c.start()
            } catch (e: Exception) {
                c.release()
                throw e
            }
            return c
        }
    }
}
