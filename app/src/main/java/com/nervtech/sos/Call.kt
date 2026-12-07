package com.nervtech.sos

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import com.nervtech.sos.core.Router
import java.util.UUID

/** One live two-way call: ring, accept, audio, hang up. Everything here runs on the main thread. */
@SuppressLint("StaticFieldLeak") // holds nothing beyond the current call
object Call {
    enum class State { IDLE, CALLING, RINGING, ACTIVE }

    val state = mutableStateOf(State.IDLE)
    val peerName = mutableStateOf("")
    val info = mutableStateOf("") // live counters in a call, otherwise why the last call ended

    private val main = Handler(Looper.getMainLooper())
    private var id = ""
    private var peer = ""
    private var audio: CallAudio? = null
    private var ringtone: Ringtone? = null
    private var since = 0L
    private var lastHeard = 0L
    private var sent = 0
    private var got = 0
    private var late = 0
    private var lastSeq = -1
    private var seeking = false // this phone rang "any admin"

    /** [target] is a device id, or [Router.ANY_ADMIN]. */
    fun start(target: String) {
        if (state.value != State.IDLE) return
        id = UUID.randomUUID().toString().take(8)
        peer = target
        seeking = target == Router.ANY_ADMIN
        peerName.value = if (target == Router.ANY_ADMIN) "admin" else target
        enter(State.CALLING)
        info.value = ""
        Mesh.sendSignal(Router.RING, peer, id)
        Mesh.log("Calling ${peerName.value}")
    }

    fun accept() {
        if (state.value != State.RINGING) return
        stopRinging()
        Mesh.sendSignal(Router.ACCEPT, peer, id)
        connect()
    }

    /** Hang up, cancel or decline. */
    fun end(reason: String = "Call ended") {
        if (state.value == State.IDLE) return
        Mesh.sendSignal(Router.END, peer, id)
        finish(reason)
    }

    /** The microphone is only used while the app is on screen. */
    fun onAppHidden() {
        if (state.value == State.CALLING || state.value == State.ACTIVE) end("Call ended: app left the screen")
    }

    fun onSignal(e: Router.Event.CallSignal) {
        when (e.action) {
            Router.RING -> when {
                state.value == State.IDLE -> {
                    id = e.callId; peer = e.from; peerName.value = e.sender
                    seeking = false
                    enter(State.RINGING)
                    info.value = ""
                    ring()
                    Mesh.log("Incoming call from ${e.sender}")
                }
                e.callId != id -> Mesh.sendSignal(Router.END, e.from, e.callId) // busy
            }
            Router.ACCEPT -> if (e.callId == id && state.value == State.CALLING) {
                peer = e.from; peerName.value = e.sender // first admin to answer an "any admin" call
                if (seeking) Mesh.sendSignal(Router.TAKEN, Router.ANY_ADMIN, id, peer) // others stop ringing
                connect()
            }
            Router.END -> if (e.callId == id && state.value != State.IDLE) {
                when {
                    e.from == peer -> finish("Call ended by ${e.sender}")
                    // One admin declined an unanswered call: hang up so any other ringing admin stops too.
                    peer == Router.ANY_ADMIN -> end("Call ended by ${e.sender}")
                }
            }
            // Not end(): a hang-up from here must not reach the caller, who is talking to someone else.
            Router.TAKEN -> if (e.callId == id && state.value != State.IDLE && !seeking && e.chosen != Mesh.deviceId) {
                finish("Call answered by another admin")
            }
        }
    }

    fun onAudio(e: Router.Event.CallAudio) {
        if (state.value != State.ACTIVE || e.callId != id || e.from != peer) return
        lastHeard = now()
        if (e.seq <= lastSeq) { late++; return }
        lastSeq = e.seq
        got++
        audio?.play(e.data)
    }

    private fun connect() {
        enter(State.ACTIVE)
        lastHeard = now()
        sent = 0; got = 0; late = 0; lastSeq = -1
        Recorder.finish()
        val callId = id
        val to = peer
        var seq = 0
        audio = runCatching {
            CallAudio(
                Mesh.context,
                { data -> main.post { if (state.value == State.ACTIVE && id == callId) { Mesh.sendAudio(to, callId, seq++, data); sent++ } } },
                { error -> main.post { if (id == callId) end("Call ended: $error") } },
            )
        }.onFailure { end("Call ended: ${it.message}") }.getOrNull()
        Mesh.log("In call with ${peerName.value}")
    }

    private fun finish(reason: String) {
        stopRinging()
        audio?.stop(); audio = null
        main.removeCallbacks(watch)
        state.value = State.IDLE
        info.value = reason
        Mesh.log(if (sent + got > 0) "$reason (audio packets sent $sent, received $got, late $late)" else reason)
        sent = 0; got = 0
    }

    private fun enter(s: State) {
        state.value = s
        since = now()
        main.removeCallbacks(watch)
        main.postDelayed(watch, 1000)
    }

    private val watch = object : Runnable {
        override fun run() {
            when (state.value) {
                State.IDLE -> return
                State.CALLING -> if (now() - since > Router.CALL_TTL_MS) return end("No answer")
                State.RINGING -> if (now() - since > Router.CALL_TTL_MS) return end("Missed call from ${peerName.value}")
                State.ACTIVE -> {
                    if (now() - lastHeard > SILENT_LINK_MS) return end("Call ended: connection lost")
                    if (now() - lastHeard > REROUTE_MS) Mesh.dropRoute(peer)
                    info.value = "Audio packets sent $sent, received $got, late ${late}, skipped ${audio?.dropped ?: 0}"
                }
            }
            main.postDelayed(this, 1000)
        }
    }

    private fun ring() {
        ringtone = RingtoneManager.getRingtone(Mesh.context, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))?.apply {
            audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build()
            if (Build.VERSION.SDK_INT >= 28) isLooping = true
            play()
        }
        Mesh.notifyCall("Incoming call from ${peerName.value}")
    }

    private fun stopRinging() {
        ringtone?.stop(); ringtone = null
        Mesh.cancelCallNotification()
    }

    private fun now() = System.currentTimeMillis()
    private const val SILENT_LINK_MS = 8_000L
    private const val REROUTE_MS = 2_500L
}
