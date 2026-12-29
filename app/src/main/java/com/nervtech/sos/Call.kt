package com.nervtech.sos

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import com.nervtech.sos.core.AudioIn
import com.nervtech.sos.core.Crypto
import com.nervtech.sos.core.Router
import com.nervtech.sos.core.VoicePath
import com.nervtech.sos.voice.Talk
import java.security.KeyPair
import java.util.UUID

/** One live two-way call: ring, accept, audio, hang up. Everything here runs on the main thread. */
@SuppressLint("StaticFieldLeak") // holds nothing beyond the current call
object Call {
    enum class State { IDLE, CALLING, RINGING, ACTIVE, PTT }

    /** The other end of a call that goes on with recorded clips. */
    class Peer(val device: String, val callId: String, val key: ByteArray)

    val state = mutableStateOf(State.IDLE)
    val peerName = mutableStateOf("")
    val info = mutableStateOf("") // live counters in a call, otherwise why the last call ended
    val code = mutableStateOf("") // the same on both ends of a call unless someone sits in the middle
    val live = mutableStateOf(false) // this call was agreed as hold-to-talk on the binary protocol
    val talking = mutableStateOf(false) // and I hold the floor

    private val main = Handler(Looper.getMainLooper())
    private var id = ""
    private var peer = ""
    private var audio: CallAudio? = null
    private var talk: Talk? = null // one per call, never made again: its packet counter starts at 0
    private var unsent = 0 // live voice packets that could not go
    private var theirVoice = 0 // the protocol version the caller offered
    private var path: VoicePath? = null // live voice through relay phones: agreed, or for the callee being checked
    private val checks = HashMap<String, VoicePath>() // caller: callees checking their path to me
    private var myPublic = ""
    private var ringtone: Ringtone? = null
    private var since = 0L
    private var lastHeard = 0L
    private var sent = 0
    private var heard: AudioIn? = null
    private var seeking = false // this phone rang "any admin"
    private var myKeys: KeyPair? = null // fresh for each call
    private var theirKey = ""
    private var keys: Crypto.CallKeys? = null
    private val clipKeys = HashMap<String, ByteArray>() // callId to key: a re-sent clip may arrive after the call

    /** [target] is a device id, or [Router.ANY_ADMIN]. */
    fun start(target: String) {
        if (state.value != State.IDLE) return
        id = UUID.randomUUID().toString().take(8)
        peer = target
        seeking = target == Router.ANY_ADMIN
        peerName.value = if (target == Router.ANY_ADMIN) "admin" else target
        enter(State.CALLING)
        info.value = ""
        val mine = Crypto.newKeyPair().also { myKeys = it }
        Mesh.sendSignal(Router.RING, peer, id, publicKey = Crypto.encode(mine.public), voice = myVoice)
        Mesh.log("Calling ${peerName.value}")
    }

    fun accept() {
        if (state.value != State.RINGING || path != null) return
        stopRinging()
        val mine = Crypto.newKeyPair()
        keys = Crypto.callKeys(mine, theirKey, id) ?: return end(CANNOT_ENCRYPT)
        myPublic = Crypto.encode(mine.public)
        // The callee decides for both, and the accept says which.
        val direct = Mesh.isDirect(peer)
        val link = Mesh.voiceLink(id)
        Mesh.log("Voice mode: theirs=$theirVoice mine=$myVoice direct=$direct")
        if (!direct && theirVoice >= RELAYED && myVoice != 0 && link != null) check(link)
        else answer(if (direct && theirVoice >= VOICE && myVoice != 0) VOICE else 0)
    }

    private fun answer(voice: Int) {
        live.value = voice != 0
        Mesh.sendSignal(Router.ACCEPT, peer, id, publicKey = myPublic, voice = voice)
        connect()
    }

    /** Before answering: does a live voice packet get to the caller and back through the phones in between? */
    private fun check(link: String) {
        val secret = keys ?: return
        path = VoicePath(id, false, secret.send, secret.receive, link)
        since = now()
        info.value = "Connecting..."
        Mesh.sendSignal(Router.PROBE, peer, id, publicKey = myPublic)
        checking.run()
    }

    private val checking: Runnable = object : Runnable {
        override fun run() {
            val p = path ?: return
            if (state.value != State.RINGING) return
            if (now() - since < CHECK_MS) {
                Mesh.sendVoiceOn(p.link, p.ping()) {}
                main.postDelayed(this, CHECK_EVERY_MS)
            } else { // an older app on the way: the call as it was before
                path = null
                Mesh.log("No live voice path through the relays")
                info.value = ""
                answer(0)
            }
        }
    }

    /** Hang up, cancel or decline. */
    fun end(reason: String = "Call ended") {
        if (state.value == State.IDLE) return
        Mesh.sendSignal(Router.END, peer, id)
        finish(reason)
    }

    /** The microphone is only used while the app is on screen. */
    fun onAppHidden() {
        if (state.value == State.CALLING || state.value == State.ACTIVE || path != null) end("Call ended: app left the screen")
    }

    fun onSignal(e: Router.Event.CallSignal) {
        when (e.action) {
            Router.RING -> when {
                // Not answered with a hang-up, which would also stop the ring on other admins.
                e.publicKey.isEmpty() -> {
                    Mesh.log("Call from ${e.sender} not shown: their app is too old to encrypt")
                    if (state.value == State.IDLE) info.value = "${e.sender} tried to call. $CANNOT_ENCRYPT"
                }
                state.value == State.IDLE -> {
                    id = e.callId; peer = e.from; peerName.value = e.sender; theirKey = e.publicKey; theirVoice = e.voice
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
                keys = myKeys?.let { Crypto.callKeys(it, e.publicKey, id) }
                live.value = e.voice != 0 && myVoice != 0
                path = if (e.voice == RELAYED) checks[e.from] else null
                checks.clear()
                if (keys == null) end(CANNOT_ENCRYPT) else connect()
            }
            Router.END -> if (e.callId == id && state.value != State.IDLE) {
                when {
                    e.from == peer -> finish("Call ended by ${e.sender}")
                    // One admin declined an unanswered call: hang up so any other ringing admin stops too.
                    peer == Router.ANY_ADMIN -> end("Call ended by ${e.sender}")
                }
            }
            Router.PROBE -> if (e.callId == id && state.value == State.CALLING && myVoice != 0 &&
                (peer == Router.ANY_ADMIN || e.from == peer) && e.from !in checks
            ) {
                val secret = myKeys?.let { Crypto.callKeys(it, e.publicKey, id) } ?: return
                checks[e.from] = VoicePath(id, true, secret.send, secret.receive)
                since = now() // answering: not "No answer" now
            }
            Router.PTT -> if (e.callId == id && e.from == peer && state.value == State.ACTIVE) pushToTalk()
            // Not end(): a hang-up from here must not reach the caller, who is talking to someone else.
            Router.TAKEN -> if (e.callId == id && state.value != State.IDLE && !seeking && e.chosen != Mesh.deviceId) {
                finish("Call answered by another admin")
            }
        }
    }

    fun onAudio(e: Router.Event.CallAudio) {
        if (state.value != State.ACTIVE || live.value || e.callId != id || e.from != peer) return
        val key = keys?.receive ?: return
        val data = Crypto.unlock(e.data, key, "$id:${e.seq}") ?: return // unencrypted or forged: never played
        val prev = Crypto.unlock(e.prev, key, "$id:${e.seq - 1}") ?: ByteArray(0)
        lastHeard = now()
        heard?.accept(e.seq, data, prev)?.forEach { audio?.play(it) }
    }

    /** A binary voice packet from the direct neighbour [from] on [link]; through relays, only its key says whose. */
    fun onVoice(packet: ByteArray, from: String, link: String) {
        val paths = path?.let { listOf(it) } ?: checks.values.toList()
        if (paths.isEmpty()) {
            if (state.value == State.ACTIVE && from == peer) talk?.receive(packet)
            return
        }
        for (p in paths) {
            val reply = p.receive(packet, link, now()) ?: continue
            if (reply.isNotEmpty()) Mesh.sendVoiceOn(link, reply) {}
            if (state.value == State.ACTIVE) talk?.receive(packet)
            else if (state.value == State.RINGING && p.answered) {
                main.removeCallbacks(checking)
                info.value = ""
                answer(RELAYED)
            }
            return
        }
    }

    /** The talk button, pressed or let go. */
    fun talk(on: Boolean) {
        if (on) talking.value = talk?.press() == true
        else {
            talk?.release()
            talking.value = false
        }
    }

    fun clipPeer() = keys?.takeIf { state.value == State.PTT }?.let { Peer(peer, id, it.send) }

    fun clipKey(callId: String) = clipKeys[callId]

    /** A clip went out or came in for [callId]. True if that is the current push-to-talk call. */
    fun onClip(callId: String, from: String): Boolean {
        if (callId.isEmpty() || callId != id || from != peer) return false
        if (state.value == State.ACTIVE) pushToTalk() // the clip overtook the switch signal
        if (state.value != State.PTT) return false
        lastHeard = now()
        return true
    }

    /** Clips are stored, re-sent and acknowledged, so they survive a link that live audio does not. */
    private fun pushToTalk() {
        val summary = counters() // reads the audio about to be dropped
        stopAudio()
        Mesh.log("Weak link, switched to push-to-talk ($summary)")
        enter(State.PTT)
        lastHeard = now()
        info.value = "Weak link: live audio stopped. Record a message; it is re-sent until it arrives."
    }

    private fun stopAudio() {
        audio?.stop(); audio = null
        talk?.close(); talk = null
        talking.value = false
        main.removeCallbacks(checking)
        path = null
        checks.clear()
    }

    private fun counters() = talk?.let { "${it.counters}  not sent $unsent" }
        ?: "audio packets sent $sent, received ${heard?.got ?: 0}, recovered ${heard?.recovered ?: 0}, late ${heard?.late ?: 0}, skipped ${audio?.dropped ?: 0}${audio?.let { ", ${it.codecs}" } ?: ""}"

    private fun connect() {
        val secret = keys ?: return end(CANNOT_ENCRYPT)
        clipKeys[id] = secret.receive
        code.value = secret.code
        enter(State.ACTIVE)
        lastHeard = now()
        sent = 0; heard = AudioIn(now())
        Recorder.finish()
        val callId = id
        val to = peer
        if (live.value) return connectTalk(secret, callId, to)
        var seq = 0
        var prev = ByteArray(0)
        audio = runCatching {
            CallAudio(
                Mesh.context,
                { data ->
                    main.post {
                        if (state.value != State.ACTIVE || id != callId) return@post
                        val locked = Crypto.lock(data, secret.send, "$callId:$seq")
                        Mesh.sendAudio(to, callId, seq++, locked, prev)
                        prev = locked // the repeat is the same ciphertext
                        sent++
                    }
                },
                { error -> main.post { if (id == callId) end("Call ended: $error") } },
            )
        }.onFailure { end("Call ended: ${it.message}") }.getOrNull()
        Mesh.log("In call with ${peerName.value}")
    }

    /** Live push-to-talk: the binary packet, straight to the other phone. Audio and link callbacks come back to main. */
    private fun connectTalk(secret: Crypto.CallKeys, callId: String, to: String) {
        unsent = 0
        fun current() = state.value == State.ACTIVE && id == callId
        val relayed = path
        if (relayed == null && !Mesh.isDirect(to)) return stopLive("no direct link")
        relayed?.heardAt = now()
        talk = runCatching {
            Talk(
                Mesh.context, secret.send, secret.receive,
                send = { packet ->
                    main.post {
                        if (!current()) return@post
                        val failed = { why: String ->
                            if (current() && unsent++ == 0) Mesh.log("Voice packet not sent: $why")
                        }
                        if (relayed == null) Mesh.sendVoicePacket(to, packet, failed)
                        else Mesh.sendVoiceOn(relayed.link, packet, failed)
                    }
                },
                log = { line -> main.post { Mesh.log(line) } },
                onError = { error -> main.post { if (current()) stopLive(error) } },
                onFloorLost = { talking.value = false }, // already on main: that is where packets arrive
                streamId = relayed?.stream,
            )
        }.getOrElse { return stopLive("${it.message}") }
        Mesh.log("In call with ${peerName.value} (hold to talk${if (relayed != null) ", through relay phones" else ""})")
    }

    /** Live push-to-talk cannot go on: recorded clips take over on both ends, for the rest of the call. */
    private fun stopLive(why: String) {
        Mesh.log("Live voice stopped: $why")
        Mesh.sendSignal(Router.PTT, peer, id)
        pushToTalk()
    }

    private fun finish(reason: String) {
        stopRinging()
        val summary = if (heard != null) "$reason (${counters()})" else reason
        stopAudio()
        main.removeCallbacks(watch)
        state.value = State.IDLE
        info.value = reason
        Mesh.log(summary)
        heard = null
        keys = null; myKeys = null; theirKey = ""; code.value = ""
        live.value = false; theirVoice = 0
        // A clip being recorded for this call has nobody to go to any more.
        if (Recorder.cancel(id)) {
            Mesh.status.value = "Voice message NOT sent - the call ended"
            Mesh.playNext()
        }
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
                State.ACTIVE -> if (live.value) {
                    // Nobody talking is normal here, so the silence and weak-link rules below do not apply.
                    val relayed = path
                    if (relayed == null) {
                        if (!Mesh.isDirect(peer)) return stopLive("direct link lost")
                    } else {
                        if (relayed.lost(now())) return stopLive("path through the relays lost")
                        Mesh.sendVoiceOn(relayed.link, relayed.ping()) {}
                    }
                    info.value = counters().replaceFirstChar(Char::uppercase)
                } else {
                    if (now() - lastHeard > SILENT_LINK_MS || heard?.weak(now(), audio?.dropped ?: 0) == true) {
                        Mesh.sendSignal(Router.PTT, peer, id)
                        return pushToTalk()
                    }
                    if (now() - lastHeard > REROUTE_MS) Mesh.dropRoute(peer)
                    info.value = counters().replaceFirstChar(Char::uppercase)
                }
                // The other end may be gone for good, and a phone in a call passes new rings on.
                State.PTT -> if (now() - lastHeard > PTT_IDLE_MS) return end("Call ended: no message for 2 minutes")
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
    private const val VOICE = 1 // binary live voice protocol version, between direct neighbours
    private const val RELAYED = 2 // offered: can also go through relay phones; accepted: does
    private val myVoice = if (Build.VERSION.SDK_INT >= 29) RELAYED else 0 // Android has an Opus encoder from 10
    private const val CHECK_MS = 3_000L
    private const val CHECK_EVERY_MS = 500L
    private const val CANNOT_ENCRYPT = "Their app cannot encrypt, so there is no voice call. Ask them to update."
    private const val SILENT_LINK_MS = 8_000L
    private const val REROUTE_MS = 2_500L
    private const val PTT_IDLE_MS = 2 * 60_000L
}
