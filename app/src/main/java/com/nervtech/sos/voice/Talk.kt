package com.nervtech.sos.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Build
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * Live push-to-talk: microphone -> Opus -> [VoicePacket] -> [send], and [receive] -> [JitterBuffer] -> speaker.
 * One instance per call: the keys come from the caller's key exchange and must not be used by a second instance.
 * Compiled by the app and by the probe.
 */
@SuppressLint("MissingPermission") // the app asks for RECORD_AUDIO before a call; probe/run.sh installs with -g
class Talk(
    ctx: Context,
    private val sendKey: ByteArray,
    private val receiveKey: ByteArray,
    private val send: (ByteArray) -> Unit,       // on the capture thread; reports its own failures
    private val log: (String) -> Unit,
    private val onError: (String) -> Unit = log, // microphone or speaker failed, on an audio thread
    private val onFloorLost: () -> Unit = {},    // the peer won a collision, on the thread that called [receive]
    streamId: Int? = null,                       // set when relays have to know it; else random
) {
    private val am = ctx.getSystemService(AudioManager::class.java)
    private val stream = streamId ?: SecureRandom().nextInt()
    private val born = SystemClock.elapsedRealtime()
    private var seq = 0
    private var nextTime = 0
    private var capture: Thread? = null
    private val floor = Floor(stream)
    private var tone: ToneGenerator? = null // one per call: each holds a native audio track
    @Volatile private var open = true
    @Volatile var sent = 0; private set
    @Volatile var got = 0; private set

    // For the loopback test: clock times in ms (0 = not yet), Opus frame sizes and the loudest decoded sample.
    @Volatile var pressedAt = 0L; private set
    @Volatile var micStartedAt = 0L; private set
    @Volatile var firstSentAt = 0L; private set
    @Volatile var firstPlayedAt = 0L; private set
    @Volatile var smallest = 0; private set
    @Volatile var largest = 0; private set
    @Volatile var peak = 0; private set
    @Volatile var playedFrames = 0; private set

    private val lock = Any()
    private var jitter = JitterBuffer()
    private var remote = 0

    val counters get() = synchronized(lock) {
        "sent $sent  received $got  recovered ${jitter.recovered}  concealed ${jitter.concealed}  " +
            "late ${jitter.late}  skipped ${jitter.skipped}  buffered ${jitter.depth * 20} ms"
    }

    // Made once and reused: building them on every press delayed the start of each burst.
    private val encoder by lazy {
        MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).apply { // Android 10 and later
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, RATE, 1)
            // The direct link is reliable (measured: nothing concealed), so no frame is sent twice.
            format.setInteger(MediaFormat.KEY_BIT_RATE, 12_000)
            // Constant size: with variable bit rate the packet lengths hint at what is said, encrypted or not.
            format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
    }
    private val mic by lazy {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(min, PCM_20MS * 10),
        )
    }

    private val player: Thread

    init {
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        if (Build.VERSION.SDK_INT >= 31) {
            am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                ?.let { am.setCommunicationDevice(it) }
        } else @Suppress("DEPRECATION") { am.isSpeakerphoneOn = true }
        player = thread(name = "talk-play") { guard("speaker") { play() } }
        guard("microphone") { encoder; mic } // opens nothing: recording starts on press
    }

    /** False, with a tone when the peer holds the floor, if I may not talk now. */
    fun press(): Boolean {
        if (!open || capture?.isAlive == true) return false
        if (!synchronized(lock) { floor.press(SystemClock.elapsedRealtime(), jitter.depth > 0) }) {
            beep()
            return false
        }
        pressedAt = SystemClock.elapsedRealtime()
        capture = thread(name = "talk-mic") { guard("microphone") { record() } }
        return true
    }

    fun release() = floor.release()

    /** Untrusted bytes from the link: whatever is not sealed with [receiveKey] is ignored. */
    fun receive(data: ByteArray) {
        val p = VoicePacket.open(data, receiveKey) ?: return
        if (p.stream == stream || p.type != VoicePacket.AUDIO) return
        val lost = synchronized(lock) {
            if (p.stream != remote) { remote = p.stream; jitter = JitterBuffer() }
            jitter.push(p)
            got++
            floor.heard(p.stream, p.seq, p.end, SystemClock.elapsedRealtime())
        }
        if (lost) {
            beep()
            onFloorLost()
        }
    }

    private fun beep() {
        runCatching {
            (tone ?: ToneGenerator(AudioManager.STREAM_VOICE_CALL, 80).also { tone = it }).startTone(ToneGenerator.TONE_PROP_NACK)
        }
    }

    fun close() {
        floor.release()
        open = false
        capture?.join(1000)
        player.join(1000)
        runCatching { mic.release() }
        runCatching { encoder.release() }
        tone?.release()
        if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
        am.mode = AudioManager.MODE_NORMAL
    }

    private fun guard(what: String, body: () -> Unit) {
        runCatching(body).onFailure { floor.release(); if (open) onError("FAILED $what: $it") }
    }

    private fun record() {
        val enc = encoder
        val rec = mic
        try {
            rec.startRecording()
            micStartedAt = SystemClock.elapsedRealtime()

            // Media time follows the clock, so silence between bursts is visible to the receiver.
            var time = maxOf(((SystemClock.elapsedRealtime() - born) / 20).toInt(), nextTime)
            val frames = ArrayList<ByteArray>()
            var first = true
            fun emit(end: Boolean) {
                val packet = VoicePacket(stream, seq++, time, frames.toList(), start = first, end = end)
                if (firstSentAt == 0L) firstSentAt = SystemClock.elapsedRealtime()
                send(packet.seal(sendKey))
                sent++
                first = false
                time += frames.size
                frames.clear()
            }

            val info = MediaCodec.BufferInfo()
            var samples = 0L
            var eosQueued = false
            var done = false
            while (!done) {
                if (!eosQueued) {
                    val i = enc.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val more = floor.talking && open
                        val n = if (more) rec.read(enc.getInputBuffer(i)!!, PCM_20MS) else 0
                        check(n >= 0) { "read error $n" }
                        enc.queueInputBuffer(i, 0, n, samples * 1_000_000 / RATE, if (more) 0 else MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        samples += n / 2
                        eosQueued = !more
                    }
                }
                var o = enc.dequeueOutputBuffer(info, if (eosQueued) 10_000 else 0)
                while (o >= 0 || o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (o >= 0) {
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size in 1..255) {
                            if (frames.size == PER_PACKET) emit(false) // held back so the last packet can carry END
                            frames += ByteArray(info.size).also { enc.getOutputBuffer(o)!!.apply { position(info.offset) }.get(it) }
                            if (smallest == 0 || info.size < smallest) smallest = info.size
                            if (info.size > largest) largest = info.size
                        }
                        done = done || info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        enc.releaseOutputBuffer(o, false)
                    }
                    o = enc.dequeueOutputBuffer(info, 0)
                }
            }
            emit(true)
            nextTime = time
        } finally {
            runCatching { rec.stop() }
            runCatching { enc.flush() } // ready for the next burst
        }
    }

    private fun decoder(): MediaCodec {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, RATE, 1)
        // OpusHead (RFC 7845): version 1, mono, no pre-skip. csd-1 and csd-2 are pre-skip and seek pre-roll in ns.
        val head = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
            .put("OpusHead".toByteArray()).put(1).put(1).putShort(0).putInt(RATE).putShort(0).put(0).array()
        fun nanos(v: Long) = ByteBuffer.wrap(ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(v).array())
        format.setByteBuffer("csd-0", ByteBuffer.wrap(head))
        format.setByteBuffer("csd-1", nanos(0))
        format.setByteBuffer("csd-2", nanos(80_000_000))
        return MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).apply { configure(format, null, null, 0); start() }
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
            .setBufferSizeInBytes(maxOf(min, rate / 50 * 2 * PER_PACKET))
            .build()
    }

    private fun play() {
        val dec = decoder()
        var track: AudioTrack? = null
        try {
            val info = MediaCodec.BufferInfo()
            var rate = 0
            var last = ByteArray(0) // last decoded audio, to cover a hole
            var holes = 0
            var pts = 0L
            var due = System.nanoTime()
            while (open) {
                due += 20_000_000
                val wait = due - System.nanoTime()
                if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
                else if (wait < -200_000_000) due = System.nanoTime()
                val frame = synchronized(lock) { jitter.pop() } ?: continue
                if (floor.talking) continue // the microphone is open: dropped, not kept for later
                if (frame === JitterBuffer.CONCEAL) {
                    track?.write(fade(last, ++holes), 0, last.size)
                    continue
                }
                holes = 0
                val i = dec.dequeueInputBuffer(10_000)
                if (i >= 0) {
                    dec.getInputBuffer(i)!!.put(frame)
                    dec.queueInputBuffer(i, 0, frame.size, pts, 0)
                    pts += 20_000
                }
                var o = dec.dequeueOutputBuffer(info, 10_000)
                while (o >= 0 || o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (o >= 0) {
                        // The decoder picks the output rate, so ask it, once.
                        if (rate == 0) rate = dec.getOutputFormat(o).getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (track == null) track = track(rate).also { it.play() }
                        last = ByteArray(info.size).also { dec.getOutputBuffer(o)!!.apply { position(info.offset) }.get(it) }
                        track?.write(last, 0, last.size)
                        if (last.isNotEmpty()) {
                            if (firstPlayedAt == 0L) firstPlayedAt = SystemClock.elapsedRealtime()
                            playedFrames++
                            val pcm = ByteBuffer.wrap(last).order(ByteOrder.nativeOrder()).asShortBuffer()
                            for (n in 0 until pcm.limit()) peak = maxOf(peak, kotlin.math.abs(pcm[n].toInt()))
                        }
                        dec.releaseOutputBuffer(o, false)
                    }
                    else { rate = 0; track?.release(); track = null } // format changed: read the rate again
                    o = dec.dequeueOutputBuffer(info, 0)
                }
            }
        } finally {
            track?.release()
            dec.release()
        }
    }

    /** The [n]th missing frame: the last one again, quieter each time, silent from the third. */
    private fun fade(pcm: ByteArray, n: Int): ByteArray {
        val gain = maxOf(0f, 1f - n / 3f)
        val out = ByteBuffer.wrap(pcm.copyOf()).order(ByteOrder.nativeOrder()).asShortBuffer()
        val bytes = ByteArray(pcm.size)
        val view = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).asShortBuffer()
        for (i in 0 until out.limit()) view.put(i, (out[i] * gain).toInt().toShort())
        return bytes
    }

    private companion object {
        const val RATE = 16000
        const val PCM_20MS = 640 // bytes
        const val PER_PACKET = 3
    }
}
