package com.nervtech.sos

import android.annotation.SuppressLint
import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import java.io.File

/** Records one short low-bitrate clip (AMR-NB, so it stays small enough for a slow radio link). */
@SuppressLint("StaticFieldLeak") // holds no context beyond the recording
object Recorder {
    const val MAX_SECONDS = 10
    private const val AMR_HEADER_BYTES = 6
    val recording = mutableStateOf(false)
    private const val SILENT_PEAK = 100 // of 32767; speech peaks in the thousands
    private var rec: MediaRecorder? = null
    private val main = Handler(Looper.getMainLooper())
    private var peak = -1 // loudest level seen, -1 until measured
    private var file: File? = null

    fun start(ctx: Context) {
        if (rec != null) return
        val f = File(ctx.cacheDir, "clip.amr").also { it.delete() } // never send a previous clip
        @Suppress("DEPRECATION")
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(ctx.applicationContext) else MediaRecorder()
        runCatching {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.AMR_NB)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AMR_NB)
            r.setAudioEncodingBitRate(5_900)
            r.setMaxDuration(MAX_SECONDS * 1000)
            r.setOutputFile(f.absolutePath)
            r.setOnInfoListener { _, what, _ -> if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) finish() }
            r.prepare()
            r.start()
            r.maxAmplitude // the first call only starts the measurement
        }.onSuccess { rec = r; file = f; recording.value = true; peak = -1; main.postDelayed(meter, 300) }
            .onFailure { r.release(); Mesh.log("Cannot record: ${it.message}") }
    }

    private val meter = object : Runnable {
        override fun run() {
            val r = rec ?: return
            runCatching { peak = maxOf(peak, r.maxAmplitude) }
            main.postDelayed(this, 300)
        }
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
        val audio = file?.takeIf { it.length() > AMR_HEADER_BYTES }?.readBytes()
        file?.delete()
        when {
            audio == null -> Mesh.log("Recording too short, nothing sent")
            peak in 0 until SILENT_PEAK -> {
                Mesh.status.value = "Microphone picked up nothing - voice message NOT sent, try again"
                Mesh.log("Silent recording (peak $peak), not sent")
            }
            else -> Mesh.sendVoice(audio)
        }
    }
}
