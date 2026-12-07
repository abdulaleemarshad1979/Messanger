package com.nervtech.sos

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.nervtech.sos.core.Loc
import com.nervtech.sos.core.Packet
import com.nervtech.sos.core.Router
import com.nervtech.sos.core.Voice
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** App-wide state + glue between Router and transports. Everything here runs on the main thread. */
@SuppressLint("StaticFieldLeak") // holds applicationContext only
object Mesh {
    enum class Role { USER, ADMIN }

    data class Received(
        val id: String, val sender: String, val msg: String, val receivedAt: Long,
        val createdAt: Long, val appHops: Int, val path: String, val via: String, val loc: String = "",
    )

    // shortcut: predefined local credentials (spec §11); replace with verified officer accounts (spec §23)
    val ACCOUNTS = mapOf("user" to ("user123" to Role.USER), "admin" to ("admin123" to Role.ADMIN))

    val loggedIn = mutableStateOf(false)
    val peers = mutableIntStateOf(0)
    val lanUp = mutableStateOf(false)
    val radios = mutableStateOf("")
    val locationOn = mutableStateOf(true)
    val backgroundLocation = mutableStateOf(true)
    val nearbyState = mutableStateOf("")
    val links = mutableStateOf("") // who is connected, who is only seen, and the closest admin
    val status = mutableStateOf("Ready")
    val alarming = mutableStateOf(false)
    val duplicates = mutableIntStateOf(0)
    val log = mutableStateListOf<String>()
    val received = mutableStateListOf<Received>()

    var deviceId = ""; private set
    var user = ""; private set
    var role = Role.USER; private set
    private var blocked = emptySet<String>()

    private lateinit var app: Context
    internal val context get() = app
    private val myName get() = "$user@$deviceId"
    private val prefs get() = app.getSharedPreferences("nerv", Context.MODE_PRIVATE)
    /** True once the service has run: from then on it is restarted after boot. */
    val relayEnabled get() = prefs.getBoolean("relay", false)
    private val main = Handler(Looper.getMainLooper())
    private var router: Router? = null
    private var nearby: NearbyLink? = null
    private var lan: LanLink? = null
    private var ringtone: Ringtone? = null
    private var mySos: Packet? = null
    private var mySosAcked = false
    private var awaitingFix: Packet? = null // SOS sent without a recent position
    private var myVoice: Pair<String, Long>? = null // voiceId to createdAt, until acknowledged
    private var player: MediaPlayer? = null
    private val myReplies = HashMap<String, Pair<Packet, String>>() // replyId -> reply, user; until acknowledged
    fun voiceFile(id: String) = File(app.filesDir, "voice/$id.amr")

    private val time = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val logTime = SimpleDateFormat("HH:mm:ss.SSS", Locale.US) // ms, so latency can be read from comm_log.txt
    fun fmt(t: Long): String = time.format(Date(t))
    private val historyFile get() = File(app.filesDir, "sos_history.jsonl")
    private val logFile get() = File(app.filesDir, "comm_log.txt")

    fun init(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext
        Gps.onFix = ::onFix
        // The session survives reboot and process death, so an admin keeps receiving without opening the app.
        prefs.getString("user", null)?.let { saved -> ACCOUNTS[saved]?.let { user = saved; role = it.second; loggedIn.value = true } }
        blocked = prefs.getStringSet("blocked", emptySet()).orEmpty()
        deviceId = prefs.getString("deviceId", null)
            ?: UUID.randomUUID().toString().take(6).uppercase().also { prefs.edit().putString("deviceId", it).apply() }
        app.getSystemService(NotificationManager::class.java).apply {
            createNotificationChannel(NotificationChannel(CH_SERVICE, "Mesh service", NotificationManager.IMPORTANCE_LOW))
            createNotificationChannel(NotificationChannel(CH_SOS, "Incoming SOS", NotificationManager.IMPORTANCE_HIGH))
        }
    }

    fun login(name: String, pass: String, blockList: String): String? {
        val acct = ACCOUNTS[name.trim().lowercase()]
        if (acct == null || acct.first != pass) return "Invalid username or password"
        user = name.trim().lowercase(); role = acct.second
        blocked = blockList.split(',', ' ').map { it.trim().uppercase() }.filter { it.isNotEmpty() }.toSet()
        loggedIn.value = true
        prefs.edit().putString("user", user).putStringSet("blocked", blocked).apply()
        if (router != null) newSession()
        return null
    }

    /** Logging out does not stop the relay: the phone goes back to relay-only. */
    fun logout() {
        Call.end("Logged out")
        loggedIn.value = false
        user = ""; role = Role.USER; blocked = emptySet()
        prefs.edit().remove("user").remove("blocked").apply()
        silence()
        stopPlayback()
        received.clear()
        if (router != null) newSession()
    }

    private val modeName get() = if (loggedIn.value) "${role.name} '$user'" else "relay-only (not logged in)"

    // Radio links stay connected; only the routing role changes.
    private fun newSession() {
        router = Router(deviceId, loggedIn.value && role == Role.ADMIN, Router.SHARED_KEY)
        mySos = null; mySosAcked = false; awaitingFix = null; myVoice = null; duplicates.intValue = 0
        myReplies.clear()
        status.value = "Ready"
        if (loggedIn.value && role == Role.ADMIN) loadHistory()
        log("Mode: $modeName on device $deviceId" + if (blocked.isEmpty()) "" else ", test-aid block list $blocked")
    }

    /** Called by MeshService once it is in the foreground. */
    fun start() {
        if (router != null) return
        prefs.edit().putBoolean("relay", true).apply()
        newSession()
        // A new link gets the active packets at once instead of waiting for their next re-send.
        nearby = NearbyLink(app, deviceId, { blocked }, ::onBytes, ::log, { count, link ->
            peers.intValue = count
            if (link != null) welcome(link)
            showLinks()
        }, { router?.linkDown(it) }).also { it.start() }
        lan = LanLink(app, { b, via -> onBytes(b, via, LAN) }, ::log) {
            lanUp.value = it
            if (it) welcome(LAN) else router?.linkDown(LAN)
        }.also { it.start() }
        main.post(tick)
        main.post(beacon)
    }

    fun stop() {
        Call.end("Relay stopped")
        main.removeCallbacks(tick)
        main.removeCallbacks(beacon)
        main.removeCallbacks(resend)
        nearby?.stop(); lan?.stop()
        nearby = null; lan = null; router = null; awaitingFix = null
        peers.intValue = 0; lanUp.value = false; links.value = ""
        silence()
        log("Stopped")
    }

    fun sendSos(msg: String) {
        val r = router ?: return
        mySos?.let { s ->
            // One SOS at a time: repeated presses re-send the active one instead of flooding new ids.
            if (!mySosAcked && r.isPending(s.id) && now() < s.expiresAt) {
                broadcast(s); log("SOS ${s.id.take(8)} re-sent (already active)"); return
            }
        }
        val fix = Gps.current()
        val p = r.newSos("$user@$deviceId", msg.ifBlank { "Emergency - need help" }, now(), loc = fix?.encode() ?: "")
        mySos = p; mySosAcked = false
        // Never hold an SOS back for GPS: send now, follow up when a recent fix arrives.
        awaitingFix = p.takeIf { fix == null || now() - fix.time > STALE_FIX_MS }
        log("SOS generated ${p.id.take(8)} for ${p.to}, location ${fix?.describe(now()) ?: "not available yet"}")
        originate(p)
        val n = nearby?.peers() ?: 0
        status.value = if (n == 0 && !lanUp.value)
            "SOS generated - no nearby devices yet; retrying until acknowledged or expired"
        else "Transmission attempted ($n Nearby peer(s), LAN ${if (lanUp.value) "on" else "off"}) - awaiting acknowledgment"
    }

    fun sendVoice(audio: ByteArray) {
        val r = router ?: return
        if (audio.size > Voice.CHUNK_BYTES * Voice.MAX_CHUNKS) return log("Voice clip too big (${audio.size} bytes), not sent")
        val fix = Gps.current()
        val voiceId = UUID.randomUUID().toString()
        val chunks = r.newVoice("$user@$deviceId", audio, now(), voiceId, fix?.encode() ?: "")
        myVoice = voiceId to chunks[0].createdAt
        awaitingFix = chunks[0].copy(msg = "voice message").takeIf { fix == null || now() - fix.time > STALE_FIX_MS }
        log("Voice ${voiceId.take(8)} generated: ${audio.size} bytes in ${chunks.size} packets")
        chunks.forEach(::originate)
        status.value = "Voice message sending - awaiting acknowledgment"
    }

    fun playVoice(id: String) {
        silence()
        stopPlayback()
        val f = voiceFile(id)
        val p = MediaPlayer()
        runCatching {
            // Alarm stream like the SOS siren: the default media stream is often turned down to zero.
            p.setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            )
            p.setDataSource(f.absolutePath)
            p.setOnCompletionListener { stopPlayback() }
            p.setOnErrorListener { _, what, extra -> log("Voice playback error $what/$extra"); stopPlayback(); true }
            p.prepare()
            p.start()
        }.onSuccess {
            player = p
            log("Playing voice message (${f.length()} bytes, ${p.duration} ms)")
        }.onFailure {
            p.release()
            log("Cannot play voice message: ${it.message}")
        }
    }

    private fun stopPlayback() { player?.release(); player = null }

    fun sendSignal(action: String, target: String, callId: String, chosen: String = "") {
        val r = router ?: return
        originate(r.newSignal(myName, action, target, callId, now(), chosen))
    }

    fun sendAudio(target: String, callId: String, seq: Int, data: ByteArray) {
        val r = router ?: return
        val p = r.newAudio(myName, target, callId, seq, data, now())
        send(p, r.route(p.to))
    }

    /** Nothing heard from a call partner: stop trusting the route, so audio floods. */
    fun dropRoute(device: String) { router?.dropRoute(device) }

    /** Admin's text answer to the sender of an SOS or voice message. */
    fun sendReply(sender: String, text: String) {
        val r = router ?: return
        if (text.isBlank()) return
        val p = r.newReply(myName, sender.substringAfterLast('@'), text.trim().take(MAX_REPLY), now())
        myReplies[p.id] = p to sender
        status.value = "Reply to $sender sent - awaiting acknowledgment"
        log("Reply ${p.id.take(8)} to $sender")
        originate(p)
    }

    fun notifyCall(title: String) = notify(CALL_NOTIFICATION, title, "Open Nerv SOS to answer")

    fun cancelCallNotification() = NotificationManagerCompat.from(app).cancel(CALL_NOTIFICATION)

    @SuppressLint("MissingPermission") // checked on the first line
    private fun notify(id: Int, title: String, text: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val n = NotificationCompat.Builder(app, CH_SOS)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(MeshService.openApp(app))
            .setAutoCancel(true).build()
        NotificationManagerCompat.from(app).notify(id, n)
    }

    private fun onFix(fix: Loc) {
        val r = router ?: return
        val s = awaitingFix ?: return
        if (now() - fix.time > STALE_FIX_MS) return
        awaitingFix = null
        if (now() > s.expiresAt) return
        val p = r.newSos(s.sender, "Location for SOS sent ${fmt(s.createdAt)}: ${s.msg}", now(), loc = fix.encode())
        log("Location follow-up ${p.id.take(8)} for SOS ${s.id.take(8)}")
        originate(p)
    }

    private fun onBytes(bytes: ByteArray, via: String, link: String) {
        val r = router ?: return
        val p = Packet.fromJson(String(bytes)) ?: return log("$via: malformed packet dropped")
        val prevHop = p.path.lastOrNull()
        if (prevHop in blocked) return // test aid: pretend this device is out of range
        if (prevHop == deviceId) return // own UDP broadcast heard back
        r.busy = Call.state.value != Call.State.IDLE
        when (val e = r.receive(p, link, now())) {
            is Router.Event.Drop ->
                if (e.reason == "duplicate") duplicates.intValue++
                else if (p.type != Packet.AUDIO && p.type != Packet.BEACON) log("$via: ${p.type} ${p.id.take(8)} dropped (${e.reason})")
            is Router.Event.SosForAdmin -> {
                val s = e.sos
                // Router memory resets on re-login but history persists: re-ACK without a second alarm/entry.
                if (received.any { it.id == s.id }) { answer(e.ack, e.link); return log("SOS ${s.id.take(8)} already in history; ACK re-sent") }
                val rec = Received(s.id, s.sender, s.msg, now(), s.createdAt, s.path.size - 1, s.path.joinToString(" > "), via, s.loc)
                received.add(0, rec)
                saveHistory(rec)
                log("SOS ${s.id.take(8)} from ${s.sender} via $via, app-relay hops ${rec.appHops}, path ${rec.path}; ACK sent")
                answer(e.ack, e.link)
                alert(rec)
            }
            is Router.Event.CallSignal -> {
                e.relay?.let { broadcast(it.packet, it.to, link) }
                e.ack?.let { answer(it, e.link) }
                if (loggedIn.value) Call.onSignal(e)
            }
            is Router.Event.ReplyForMe -> {
                val m = e.reply
                answer(e.ack, e.link)
                status.value = "Reply from ${m.sender}: ${m.msg}"
                log("Reply ${m.id.take(8)} from ${m.sender} via $via: ${m.msg}")
                notify(m.id.hashCode(), "Reply from ${m.sender}", m.msg)
            }
            is Router.Event.CallAudio -> Call.onAudio(e)
            is Router.Event.Partial -> Unit
            is Router.Event.VoiceForAdmin -> {
                val s = e.first
                val id = e.ack.ackFor!!
                if (received.any { it.id == id }) { answer(e.ack, e.link); return log("Voice ${id.take(8)} already in history; ACK re-sent") }
                // Save before acknowledging: no ACK for a clip that could not be stored.
                val saved = runCatching { voiceFile(id).apply { parentFile?.mkdirs(); writeBytes(e.audio) } }
                if (saved.isFailure) {
                    r.discardAck(id)
                    return log("Voice ${id.take(8)} could not be saved: ${saved.exceptionOrNull()?.message}")
                }
                val rec = Received(id, s.sender, "Voice message", now(), s.createdAt, s.path.size - 1, s.path.joinToString(" > "), via, s.loc)
                received.add(0, rec)
                saveHistory(rec)
                log("Voice ${id.take(8)} from ${s.sender} via $via (${e.audio.size} bytes), path ${rec.path}; ACK sent")
                answer(e.ack, e.link)
                alert(rec)
            }
            is Router.Event.AckForMe -> {
                val a = e.ack
                myReplies.remove(a.ackFor)?.let { (_, to) -> status.value = "Reply delivered to $to at ${fmt(now())}" }
                myVoice?.takeIf { it.first == a.ackFor }?.let { (_, sentAt) ->
                    myVoice = null
                    val secs = "%.1f".format(Locale.US, (now() - sentAt) / 1000.0)
                    status.value = "Voice message delivered to ${a.sender} after ${secs}s"
                }
                log("ACK for ${a.ackFor?.take(8)} from ${a.sender} via $via, path ${a.path.joinToString(" > ")}")
                if (a.ackFor == mySos?.id) {
                    mySosAcked = true
                    val secs = "%.1f".format(Locale.US, (now() - mySos!!.createdAt) / 1000.0)
                    log("Round trip ${secs}s for SOS ${a.ackFor?.take(8)}")
                    status.value = "Delivery acknowledged by ${a.sender} at ${fmt(now())} after ${secs}s " +
                        "(ACK path ${a.path.joinToString(" > ")}, received $via)"
                }
            }
            is Router.Event.Relayed -> {
                val out = e.packet
                // A cached ACK goes straight back to a phone that is still sending; no log line per copy.
                val quiet = out.type != p.type || p.type == Packet.AUDIO || p.type == Packet.BEACON ||
                    (p.type == Packet.VOICE && !p.id.endsWith(".0"))
                if (!quiet) log("Relayed ${p.type} ${p.id.take(8)} from ${p.sender} ($via), hops left ${out.hops}")
                if (out.type == Packet.AUDIO || out.type == Packet.BEACON) send(out, e.to, link) // once
                else broadcast(out, e.to, if (out.type == p.type) link else "")
            }
        }
    }

    /** First send of a packet made here: along the route if one is known, else everywhere. */
    private fun originate(p: Packet) {
        broadcast(p, router?.route(p.to))
        main.postDelayed(resend, Router.FIRST_RESEND_MS + 50) // not left waiting for the next tick
    }

    private fun answer(ack: Packet, link: String) = broadcast(ack, link)

    private fun broadcast(p: Packet, to: String? = null, except: String = "") {
        val b = send(p, to, except)
        // UDP broadcast is lossy: one quick repeat saves waiting for the next re-send after a lost datagram.
        if (usesLan(to, except)) main.postDelayed({ lan?.send(b) }, LAN_REPEAT_MS)
    }

    private fun usesLan(to: String?, except: String) = if (to == null) except != LAN else to == LAN

    /** To link [to], or to every link except [except]. */
    private fun send(p: Packet, to: String? = null, except: String = ""): ByteArray =
        p.toJson().toByteArray().also {
            nearby?.send(it, to, except)
            if (usesLan(to, except)) lan?.send(it)
        }

    private fun welcome(link: String) {
        val r = router ?: return
        r.pendingFor(link).forEach { send(it, link) }
        r.newBeacon(now())?.let { send(it, link) }
    }

    private val resend = Runnable { router?.due(now())?.forEach { send(it.packet, except = it.except) } }

    private val beacon = object : Runnable {
        override fun run() {
            router?.newBeacon(now())?.let { send(it) }
            main.postDelayed(this, Router.BEACON_MS)
        }
    }

    private fun showLinks() {
        val up = nearby?.connectedIds().orEmpty()
        val seen = nearby?.waitingIds().orEmpty()
        val admin = router?.nearestAdmin()
        links.value = "Connected: ${up.joinToString().ifEmpty { "none" }}\n" +
            "Found, not connected: ${seen.joinToString().ifEmpty { "none" }}\n" +
            when {
                loggedIn.value && role == Role.ADMIN -> "This phone is an admin"
                admin != null -> "Nearest admin: ${admin.first}, ${admin.second} hop(s)"
                else -> "Nearest admin: no admin seen"
            }
    }

    // Re-sends what is due (backoff): covers lost packets, broken routes and unanswered SOS.
    private val tick = object : Runnable {
        override fun run() {
            val r = router ?: return
            val now = now()
            r.prune(now)
            resend.run()
            showLinks()
            myReplies.values.removeAll { (reply, to) ->
                (now > reply.expiresAt).also { if (it) status.value = "Reply to $to failed - expired without acknowledgment" }
            }
            mySos?.let { s ->
                if (!mySosAcked && r.isPending(s.id)) {
                    if (now > s.expiresAt) status.value = "Delivery failed - SOS expired without acknowledgment"
                    else if (now - s.createdAt > UNCONFIRMED_AFTER_MS)
                        status.value = "Delivery unconfirmed - no acknowledgment yet; still retrying (${nearby?.peers() ?: 0} Nearby peer(s), LAN ${if (lanUp.value) "on" else "off"})"
                }
            }
            myVoice?.let { (_, sentAt) ->
                if (now - sentAt > Router.TTL_MS) { status.value = "Voice message failed - expired without acknowledgment"; myVoice = null }
                else if (now - sentAt > UNCONFIRMED_AFTER_MS) status.value = "Voice message unconfirmed - still retrying"
            }
            radios.value = radioState()
            locationOn.value = LocationManagerCompat.isLocationEnabled(app.getSystemService(LocationManager::class.java))
            backgroundLocation.value = Build.VERSION.SDK_INT < 29 ||
                ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
            nearby?.let { n ->
                n.start() // no-op while running; retries after a failure
                nearbyState.value = when {
                    n.discoverError == null || n.advertiseError == null -> "starting"
                    n.discoverError!!.isNotEmpty() -> "search failed: ${n.discoverError}"
                    n.advertiseError!!.isNotEmpty() -> "advertising failed: ${n.advertiseError}"
                    else -> "searching"
                }
            }
            main.postDelayed(this, TICK_MS)
        }
    }

    private fun radioState(): String {
        val bt = runCatching { app.getSystemService(BluetoothManager::class.java).adapter?.isEnabled == true }.getOrDefault(false)
        val wifi = app.getSystemService(WifiManager::class.java).isWifiEnabled
        return "Bluetooth ${if (bt) "on" else "OFF"}, Wi-Fi ${if (wifi) "on" else "OFF"}"
    }

    private fun alert(rec: Received) {
        alarming.value = true
        // No siren over a voice message or a live call; the card and notification still appear.
        if (player == null && Call.state.value == Call.State.IDLE && ringtone?.isPlaying != true) {
            ringtone = (RingtoneManager.getRingtone(app, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM))
                ?: RingtoneManager.getRingtone(app, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)))
                ?.apply {
                    // alarm stream: still audible when the phone is on silent/vibrate
                    audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
                    if (Build.VERSION.SDK_INT >= 28) isLooping = true
                    play()
                }
        }
        notify(
            rec.id.hashCode(), "SOS from ${rec.sender}",
            "${rec.msg} - ${fmt(rec.receivedAt)}" + (Loc.parse(rec.loc)?.let { " @ ${it.lat}, ${it.lon}" } ?: ""),
        )
    }

    fun silence() { ringtone?.stop(); ringtone = null; alarming.value = false }

    fun log(msg: String) {
        val line = "${logTime.format(Date(now()))} $msg"
        log.add(0, line)
        if (log.size > 300) log.removeRange(300, log.size)
        runCatching {
            // The relay now runs for weeks: keep at most two 1 MB log files.
            if (logFile.length() > 1_000_000) logFile.renameTo(File(app.filesDir, "comm_log.old.txt"))
            logFile.appendText("$deviceId $line\n")
        }
    }

    private fun saveHistory(r: Received) = runCatching {
        historyFile.appendText(
            JSONObject().put("id", r.id).put("sender", r.sender).put("msg", r.msg).put("receivedAt", r.receivedAt)
                .put("createdAt", r.createdAt).put("appHops", r.appHops).put("path", r.path).put("via", r.via).put("loc", r.loc).toString() + "\n"
        )
    }

    private fun loadHistory() {
        received.clear()
        runCatching {
            historyFile.readLines().filter { it.isNotBlank() }.reversed().forEach {
                val o = JSONObject(it)
                received += Received(o.getString("id"), o.getString("sender"), o.getString("msg"), o.getLong("receivedAt"),
                    o.getLong("createdAt"), o.getInt("appHops"), o.getString("path"), o.getString("via"), o.optString("loc"))
            }
        }
    }

    private fun now() = System.currentTimeMillis()

    const val CH_SERVICE = "mesh"
    const val CH_SOS = "sos"
    private const val CALL_NOTIFICATION = 2
    private const val TICK_MS = 3_000L
    private const val LAN_REPEAT_MS = 300L
    private const val LAN = "lan"
    private const val MAX_REPLY = 200
    private const val STALE_FIX_MS = 2 * 60_000L
    private const val UNCONFIRMED_AFTER_MS = 60_000L
}
