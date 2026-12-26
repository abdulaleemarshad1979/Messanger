package com.nervtech.sos

import android.annotation.SuppressLint
import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import com.nervtech.sos.core.AudioFrames
import com.nervtech.sos.core.Crypto
import com.nervtech.sos.core.Voice
import java.io.File

/** Records one short low-bitrate clip (Opus, or AMR-NB below Android 10), small enough for a slow radio link. */
@SuppressLint("StaticFieldLeak") // holds no context beyond the recording
object Recorder {
    const val MAX_SECONDS = 10
    val recording = mutableStateOf(false)
    private const val SILENT_PEAK = 100 // of 32767; speech peaks in the thousands
    private var rec: MediaRecorder? = null
    private val main = Handler(Looper.getMainLooper())
    private var peak = -1 // loudest level seen, -1 until measured
    private var file: File? = null
    private var to: Call.Peer? = null // who the clip is for, fixed when recording starts; null = nearest admin

    fun start(ctx: Context) {
        if (rec != null) return
        Mesh.pausePlayback() // the microphone would pick it up
        val f = File(ctx.cacheDir, "clip")
        runCatching {
            if (Build.VERSION.SDK_INT < 29) open(ctx, f, opus = false)
            else runCatching { open(ctx, f, opus = true) }
                .getOrElse { Mesh.log("Opus recording failed (${it.message}), using AMR"); open(ctx, f, opus = false) }
        }.onSuccess { rec = it; file = f; to = Call.clipPeer(); recording.value = true; peak = -1; main.postDelayed(meter, 300) }
            .onFailure { Mesh.log("Cannot record: ${it.message}"); Mesh.playNext() }
    }

    internal fun open(ctx: Context, f: File, opus: Boolean): MediaRecorder {
        f.delete() // never send a previous clip
        @Suppress("DEPRECATION")
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(ctx.applicationContext) else MediaRecorder()
        try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            if (opus && Build.VERSION.SDK_INT >= 29) {
                r.setOutputFormat(MediaRecorder.OutputFormat.OGG)
                r.setAudioEncoder(MediaRecorder.AudioEncoder.OPUS)
                r.setAudioSamplingRate(16_000)
                r.setAudioChannels(1)
                r.setAudioEncodingBitRate(12_000) // 10 s must fit 33 600 bytes
            } else {
                r.setOutputFormat(MediaRecorder.OutputFormat.AMR_NB)
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AMR_NB)
                r.setAudioEncodingBitRate(5_900)
            }
            r.setMaxDuration(MAX_SECONDS * 1000)
            r.setOutputFile(f.absolutePath)
            r.setOnInfoListener { _, what, _ -> if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) finish() }
            r.prepare()
            r.start()
            r.maxAmplitude // the first call only starts the measurement
        } catch (e: Exception) {
            r.release()
            throw e
        }
        return r
    }

    private val meter = object : Runnable {
        override fun run() {
            val r = rec ?: return
            runCatching { peak = maxOf(peak, r.maxAmplitude) }
            main.postDelayed(this, 300)
        }
    }

    /** Stops and throws the clip away; with [callId], only one being recorded for that call. True if one was. */
    fun cancel(callId: String? = null): Boolean {
        val r = rec ?: return false
        if (callId != null && to?.callId != callId) return false
        rec = null; recording.value = false
        main.removeCallbacks(meter)
        runCatching { r.stop() }
        r.release()
        file?.delete()
        return true
    }

    /** Stops and sends. Safe to call when not recording. */
    fun finish() {
        val r = rec ?: return
        rec = null; recording.value = false
        main.removeCallbacks(meter)
        runCatching { if (peak >= 0) peak = maxOf(peak, r.maxAmplitude) }
        // stop() can throw after the max-duration auto-stop as well as on an empty clip, so judge by the file.
        runCatching { r.stop() }
        r.release()
        val audio = file?.takeIf { it.exists() }?.readBytes()?.takeIf(AudioFrames::hasSound)
            ?.let { AudioFrames.fit(it, Voice.CHUNK_BYTES * Voice.MAX_CHUNKS - Crypto.OVERHEAD) }
        file?.delete()
        when {
            audio == null -> Mesh.log("Recording too short, nothing sent")
            peak in 0 until SILENT_PEAK -> {
                Mesh.status.value = "Microphone picked up nothing - voice message NOT sent, try again"
                Mesh.log("Silent recording (peak $peak), not sent")
            }
            else -> Mesh.sendVoice(audio, to)
        }
        Mesh.playNext() // clips that arrived while the microphone was on
    }
}
