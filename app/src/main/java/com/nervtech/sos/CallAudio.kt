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
import com.nervtech.sos.core.Amr
import java.io.ByteArrayOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Microphone -> AMR-NB (~1.6 KB/s) -> [onFrames], and received frames -> speaker.
 * One capture and one playback thread; both release their own codec. [onFrames] and [onError] run on those threads.
 */
@SuppressLint("MissingPermission") // the call screen asks for RECORD_AUDIO before a call can start
class CallAudio(ctx: Context, private val onFrames: (ByteArray) -> Unit, private val onError: (String) -> Unit) {
    private val am = ctx.getSystemService(AudioManager::class.java)
    private val incoming = LinkedBlockingQueue<ByteArray>(QUEUE)
    @Volatile private var running = true
    @Volatile var dropped = 0; private set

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

    private fun format() = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AMR_NB, RATE, 1)

    private fun capture() {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, // this source applies echo cancellation
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, PCM_20MS * 10),
        )
        var enc: MediaCodec? = null
        try {
            val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AMR_NB)
            enc = c
            c.configure(format().apply { setInteger(MediaFormat.KEY_BIT_RATE, 12_200) }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            c.start()
            rec.startRecording()
            val info = MediaCodec.BufferInfo()
            val batch = ByteArrayOutputStream()
            var frames = 0
            var samples = 0L
            while (running) {
                val i = c.dequeueInputBuffer(10_000)
                if (i >= 0) {
                    val buf = c.getInputBuffer(i)!!
                    val n = rec.read(buf, minOf(PCM_20MS, buf.capacity()))
                    check(n >= 0) { "read error $n" }
                    c.queueInputBuffer(i, 0, n, samples * 1_000_000 / RATE, 0)
                    samples += n / 2
                }
                var o = c.dequeueOutputBuffer(info, 0)
                while (o != MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (o >= 0) {
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                            val bytes = ByteArray(info.size)
                            c.getOutputBuffer(o)!!.apply { position(info.offset) }.get(bytes)
                            batch.write(bytes)
                            frames += Amr.split(bytes).size
                        }
                        c.releaseOutputBuffer(o, false)
                    }
                    o = c.dequeueOutputBuffer(info, 0)
                }
                if (frames >= FRAMES_PER_PACKET) {
                    if (running) onFrames(batch.toByteArray())
                    batch.reset(); frames = 0
                }
            }
        } finally {
            runCatching { rec.stop() }
            rec.release()
            enc?.release()
        }
    }

    private fun playback() {
        val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            )
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
            )
            .setBufferSizeInBytes(maxOf(min, PCM_20MS * FRAMES_PER_PACKET))
            .build()
        var dec: MediaCodec? = null
        try {
            val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AMR_NB)
            dec = c
            c.configure(format(), null, null, 0)
            c.start()
            track.play()
            val info = MediaCodec.BufferInfo()
            fun drain() {
                var o = c.dequeueOutputBuffer(info, 0)
                while (o != MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (o >= 0) {
                        val pcm = ByteArray(info.size)
                        c.getOutputBuffer(o)!!.apply { position(info.offset) }.get(pcm)
                        track.write(pcm, 0, pcm.size)
                        c.releaseOutputBuffer(o, false)
                    }
                    o = c.dequeueOutputBuffer(info, 0)
                }
            }
            while (running) {
                val data = incoming.poll(40, TimeUnit.MILLISECONDS)
                if (data != null) for (frame in Amr.split(data)) {
                    var i = c.dequeueInputBuffer(10_000)
                    while (i < 0 && running) { drain(); i = c.dequeueInputBuffer(10_000) }
                    if (i < 0) break
                    c.getInputBuffer(i)!!.put(frame)
                    c.queueInputBuffer(i, 0, frame.size, 0, 0)
                    drain()
                }
                drain()
            }
        } finally {
            track.release()
            dec?.release()
        }
    }

    private companion object {
        const val RATE = 8000
        const val PCM_20MS = 320 // bytes
        const val FRAMES_PER_PACKET = 8 // 160 ms, one datagram
        const val QUEUE = 3 // about 0.5 s of backlog at most
    }
}
