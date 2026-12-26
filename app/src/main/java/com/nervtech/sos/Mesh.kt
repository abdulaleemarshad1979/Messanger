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
import com.nervtech.sos.core.Crypto
import com.nervtech.sos.core.Loc
import com.nervtech.sos.core.Packet
import com.nervtech.sos.core.RelayWire
import com.nervtech.sos.core.Router
import com.nervtech.sos.core.ToAdmin
import com.nervtech.sos.core.SosAdvert
import com.nervtech.sos.core.Voice
import com.nervtech.sos.voice.VoicePacket
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.security.KeyPair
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

    enum class Delivery(val label: String) { SENDING("Sending"), RELAY("Relay has it"), DELIVERED("Delivered"), FAILED("Not delivered") }

    /** A short text, sent ([delivery] set) or received. [id] is the same over both routes. */
    data class Message(val id: String, val peer: String, val text: String, val at: Long, val delivery: Delivery? = null)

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
    private val cleared = ArrayList<Received>() // a late copy of a cleared SOS must not alarm again
    /** Newest first, in memory only. */
    val messages = mutableStateListOf<Message>()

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
    private var ble: BleSos? = null
    private var bleTime = 0L // time field of the advert, in seconds
    private var awaitingFix: Packet? = null // SOS sent without a recent position
    private val myVoices = LinkedHashMap<String, Long>() // voiceId -> createdAt, until acknowledged or expired
    private var lostVoices = 0 // stays on the status line, so a later delivery cannot hide a lost clip
    private var player: MediaPlayer? = null
    private val clips = ArrayDeque<String>() // push-to-talk clips waiting to be played
    private var playing: String? = null
    private val unplayed = HashSet<String>() // clips not yet heard to the end
    /** Id of the last clip received by a user, for replay; admins have a card for each. */
    val lastClip = mutableStateOf<String?>(null)
    private val myTexts = HashMap<String, Packet>() // text id -> mesh packet, until acknowledged or expired
    private val mySosRelayIds = HashSet<String>() // ids of my SOS adverts, as the admin's ACK over a relay names them
    // Holds Ogg Opus or AMR: the player goes by content, and the old name keeps old history cards playing.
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
        prefs.getString("userKeys", "").orEmpty().split(';').filter { '=' in it }
            .forEach { userKeys[it.substringBefore('=')] = it.substringAfter('=') }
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
        clips.clear() // first, so that ending the call does not start the next one
        Call.end("Logged out")
        loggedIn.value = false
        user = ""; role = Role.USER; blocked = emptySet()
        prefs.edit().remove("user").remove("blocked").apply()
        silence()
        stopPlayback()
        unplayed.clear(); lastClip.value = null
        Recorder.cancel()
        received.clear()
        // The new router forgets the hang-up just sent; repeat it so one lost copy does not leave the other end in the call.
        val bye = router?.hangUps().orEmpty()
        if (router != null) newSession()
        for (at in BYE_REPEAT_MS) main.postDelayed({ bye.forEach { send(it) } }, at)
    }

    private val modeName get() = if (loggedIn.value) "${role.name} '$user'" else "relay-only (not logged in)"

    // Radio links stay connected; only the routing role changes.
    private fun newSession() {
        val admin = loggedIn.value && role == Role.ADMIN
        val known = prefs.getString("adminKeys", "").orEmpty().split(';').filter { '=' in it }
            .associateTo(LinkedHashMap()) { it.substringBefore('=') to it.substringAfter('=') }
        router = Router(deviceId, admin, Router.SHARED_KEY, if (admin) Crypto.encode(voiceKeys.public) else "", known)
        heldVoices.clear()
        mySos = null; mySosAcked = false; awaitingFix = null; myVoices.clear(); lostVoices = 0; duplicates.intValue = 0
        myTexts.clear(); mySosRelayIds.clear(); messages.clear()
        ble?.identity(if (loggedIn.value) SosAdvert.phoneId(deviceId) else null, role == Role.ADMIN)
        status.value = "Ready"
        if (loggedIn.value && role == Role.ADMIN) loadHistory()
        log("Mode: $modeName on device $deviceId" + if (blocked.isEmpty()) "" else ", test-aid block list $blocked")
    }

    /** Called by MeshService once it is in the foreground. */
    fun start() {
        if (router != null) return
        prefs.edit().putBoolean("relay", true).apply()
        ble = BleSos(app, Router.SHARED_KEY, ::log).also {
            it.onFrame = ::onRelayFrame
            it.onTaken = { id -> deliveryState(id, Delivery.RELAY) }
        }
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
        clips.clear()
        Call.end("Relay stopped")
        Recorder.cancel()
        main.removeCallbacks(tick)
        main.removeCallbacks(beacon)
        main.removeCallbacks(resend)
        nearby?.stop(); lan?.stop()
        ble?.close(); ble = null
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
                ble?.poll()
                broadcast(s); log("SOS ${s.id.take(8)} re-sent (already active)"); return
            }
        }
        val fix = Gps.current()
        val text = msg.ifBlank { "Emergency - need help" }
        sosKeys.clear()
        sosFix = null
        val p = sealedSos(r, "$user@$deviceId", text, fix)
        sosText = text
        mySos = p; mySosAcked = false
        mySosRelayIds.clear()
        // Never hold an SOS back for GPS: send now, follow up when a recent fix arrives.
        awaitingFix = p.copy(msg = text).takeIf { fix == null || now() - fix.time > STALE_FIX_MS }
        log("SOS generated ${p.id.take(8)} for ${p.to}, location ${fix?.describe(now()) ?: "not available yet"}")
        originate(p)
        bleTime = 0
        relayBroadcast(p, p.expiresAt) // relays refuse an SOS older than this
        // The 20-byte advert has no room for a typed message: it follows as a text once a relay has the SOS.
        if (msg.isNotBlank()) r.voiceAdmin()?.let { // never over a relay in the clear
            relayText(RelayWire.textId(UUID.randomUUID().toString()), RelayWire.ADMIN, msg.trim(), p.createdAt, it.second)
        }
        val n = nearby?.peers() ?: 0
        status.value = if (n == 0 && !lanUp.value)
            "SOS generated - no nearby devices yet; retrying until acknowledged or expired"
        else "Transmission attempted ($n Nearby peer(s), LAN ${if (lanUp.value) "on" else "off"}) - awaiting acknowledgment"
        if (sosKeys.isEmpty()) status.value += ". No admin heard yet: message and location follow when one is."
    }

    /**
     * Admins decrypt voice messages, SOS and texts with this; its public half goes out in their beacons.
     * shortcut: trusted on first hearing, so anyone holding the APK can pose as an admin; pairing fixes that.
     */
    private val voiceKeys: KeyPair by lazy {
        val f = File(app.noBackupFilesDir, "voice.key")
        runCatching { f.readLines().let { KeyPair(Crypto.publicKey(it[1]), Crypto.privateKey(it[0])) } }
            .getOrElse { Crypto.newKeyPair().also { k -> f.writeText("${Crypto.encode(k.private)}\n${Crypto.encode(k.public)}") } }
    }

    // shortcut: recordings waiting for an admin's key live in memory and are lost if the app is closed
    private val heldVoices = ArrayList<ByteArray>()

    private val userKeys = LinkedHashMap<String, String>() // device id -> key an admin encrypts replies to
    private var sosText = "" // of the active SOS
    private var sosFix: Loc? = null // its last position: GPS stops when the screen goes, an admin may be heard later
    private val sosKeys = HashSet<String>() // admin keys the active SOS has been encrypted for
    private const val MAX_ADMINS = 3 // copies of one SOS: each adds about 500 characters

    /** What the screen shows for something that was encrypted for a different phone. */
    fun readable(s: String) = if (Crypto.isSealed(s)) "Encrypted for another admin" else s

    /**
     * The admins to encrypt for: the nearest, then those heard most recently. Their keys come in their beacons.
     * shortcut: trusted on first hearing, so anyone who logs in as an admin can receive and read; pairing fixes that.
     */
    private fun adminKeys(r: Router) =
        (listOfNotNull(r.voiceAdmin()?.second) + r.adminKeys.values.reversed()).distinct().take(MAX_ADMINS)

    private fun learnKey(sender: String, key: String) {
        userKeys[sender.substringAfterLast('@')] = key
        prefs.edit().putString("userKeys", userKeys.entries.joinToString(";") { "${it.key}=${it.value}" }).apply()
    }

    /** Opens what was encrypted for this phone; the rest stays as it is. */
    private fun unseal(r: Received): Received {
        var out = r
        if (Crypto.isSealed(out.msg)) ToAdmin.open(out.msg, voiceKeys.private, "sos:${r.id}")?.let {
            learnKey(r.sender, it.key)
            out = out.copy(msg = it.msg, loc = it.loc)
        }
        if (Crypto.isSealed(out.loc)) Crypto.open(out.loc, voiceKeys.private, "loc:${r.id}")?.let { out = out.copy(loc = it) }
        return out
    }

    /** The text, or [sealed] as it is if it was not encrypted for this phone. Learns the sender's reply key. */
    private fun openText(sealed: String, id: String, sender: String): String {
        if (!Crypto.isSealed(sealed)) return sealed
        if (role == Role.ADMIN) ToAdmin.open(sealed, voiceKeys.private, "text:$id")?.let {
            learnKey(sender, it.key)
            return it.msg
        }
        return Crypto.open(sealed, voiceKeys.private, "text:$id") ?: sealed
    }

    /**
     * Message, position and reply key are encrypted for the admins; none of them travels in the clear.
     * Before any admin has been heard the alarm still goes at once, without them: [sendDetails] follows.
     */
    private fun sealedSos(r: Router, sender: String, text: String, fix: Loc?): Packet {
        val id = UUID.randomUUID().toString()
        val keys = adminKeys(r)
        sosKeys += keys
        if (fix != null) sosFix = fix
        val body = ToAdmin(text, fix?.encode() ?: "", Crypto.encode(voiceKeys.public)).sealFor(keys, "sos:$id")
        return r.newSos(sender, body.ifEmpty { "Emergency - details follow" }, now(), id)
    }

    /** An admin that the active SOS was not encrypted for has been heard: send the details again, for it too. */
    private fun sendDetails() {
        val r = router ?: return
        val s = mySos ?: return
        if (now() > s.expiresAt || adminKeys(r).all { it in sosKeys }) return
        val p = sealedSos(r, s.sender, "Details of SOS sent ${fmt(s.createdAt)}: $sosText", Gps.current() ?: sosFix)
        log("SOS details ${p.id.take(8)} for SOS ${s.id.take(8)}")
        originate(p)
    }

    /** To the nearest admin, or to the other end of a push-to-talk call. */
    fun sendVoice(audio: ByteArray, to: Call.Peer? = null) {
        val r = router ?: return
        val admin = if (to == null) r.voiceAdmin() else null
        if (to == null && admin == null) {
            if (heldVoices.size < MAX_HELD) heldVoices += audio
            status.value = "Voice message waiting: no admin heard yet to encrypt it for. It is sent when one is."
            return log("Voice message held, no admin key yet (${heldVoices.size} waiting)")
        }
        val fix = Gps.current()
        val voiceId = UUID.randomUUID().toString()
        val sealed = if (to != null) Crypto.lock(audio, to.key, "voice:$voiceId")
        else Crypto.lockFor(audio, admin!!.second, "voice:$voiceId") ?: return log("Bad admin key, voice message not sent")
        if (sealed.size > Voice.CHUNK_BYTES * Voice.MAX_CHUNKS) return log("Voice clip too big (${audio.size} bytes), not sent")
        val locKey = if (to == null) admin!!.second else r.adminKeys[to.device] // a user in a call gets no position
        val loc = if (fix == null || locKey == null) ""
        else runCatching { Crypto.seal(fix.encode(), Crypto.publicKey(locKey), "loc:$voiceId") }.getOrDefault("")
        val chunks = r.newVoice(
            "$user@$deviceId", sealed, now(), voiceId, loc, to?.device ?: admin!!.first, to?.callId ?: "",
        )
        myVoices[voiceId] = chunks[0].createdAt
        if (to != null) Call.onClip(to.callId, to.device)
        else awaitingFix = chunks[0].copy(msg = "voice message").takeIf { fix == null || now() - fix.time > STALE_FIX_MS }
        log("Voice ${voiceId.take(8)} generated: ${audio.size} bytes in ${chunks.size} packets")
        chunks.forEach(::originate)
        status.value = "Voice message sending - awaiting acknowledgment"
    }

    /** A tap on a Play button. Only this silences the siren: automatic playback must not clear an alarm. */
    fun playVoice(id: String) {
        silence()
        play(id)
    }

    private fun play(id: String) {
        pausePlayback()
        clips.remove(id)
        val f = voiceFile(id)
        val p = MediaPlayer()
        runCatching {
            // Alarm stream like the SOS siren: the default media stream is often turned down to zero.
            p.setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            )
            p.setDataSource(f.absolutePath)
            p.setOnCompletionListener { stopPlayback(); unplayed -= id; dropClip(id); playNext() }
            p.setOnErrorListener { _, what, extra -> log("Voice playback error $what/$extra"); stopPlayback(); playNext(); true }
            p.prepare()
            p.start()
        }.onSuccess {
            player = p
            playing = id
            log("Playing voice message (${f.length()} bytes, ${p.duration} ms)")
        }.onFailure {
            p.release()
            log("Cannot play voice message: ${it.message}")
            playNext()
        }
    }

    /** Next waiting clip, unless one is playing or the microphone is on. */
    fun playNext() {
        if (player == null && !Recorder.recording.value) clips.removeFirstOrNull()?.let(::play)
    }

    /** Stops playback; a clip not heard to the end goes back to the head of the queue. */
    fun pausePlayback() {
        val id = playing ?: return
        if (id in unplayed) clips.addFirst(id)
        stopPlayback()
        dropClip(id) // a replay of a clip that a newer one has replaced
    }

    private fun stopPlayback() { player?.release(); player = null; playing = null }

    /** A user keeps only the last clip, for replay (admins have a card for each); never one still to be heard. */
    private fun dropClip(id: String) {
        if (role != Role.ADMIN && id != lastClip.value && id != playing && id !in unplayed) voiceFile(id).delete()
    }

    fun sendSignal(action: String, target: String, callId: String, chosen: String = "", publicKey: String = "", voice: Int = 0) {
        val r = router ?: return
        originate(r.newSignal(myName, action, target, callId, now(), chosen, publicKey, voice))
    }

    /** True if [device] is a direct Nearby neighbour: live push-to-talk packets go no further. */
    fun isDirect(device: String) = nearby?.isDirect(device) == true

    fun sendVoicePacket(device: String, packet: ByteArray, failed: (String) -> Unit) {
        nearby?.sendTo(device, packet, failed) ?: failed("relay stopped")
    }

    fun sendAudio(target: String, callId: String, seq: Int, data: ByteArray, prev: ByteArray) {
        val r = router ?: return
        val p = r.newAudio(myName, target, callId, seq, data, now(), prev)
        send(p, r.route(p.to))
    }

    /** Nothing heard from a call partner: stop trusting the route, so audio floods. */
    fun dropRoute(device: String) { router?.dropRoute(device) }

    /** Bytes of UTF-8 a message of mine may have. */
    fun maxText() = RelayWire.maxText(user)

    /** Admin's text answer to the sender of an SOS or voice message. */
    fun sendReply(sender: String, text: String): Boolean = sendText(sender.substringAfterLast('@'), text, sender)

    /** A short text to [to] (a device id or Router.ANY_ADMIN), through nearby phones and through IoT relays. */
    fun sendText(to: String, text: String, peer: String = if (to == Router.ANY_ADMIN) "Admin" else to): Boolean {
        val r = router ?: return false
        val body = RelayWire.fit(text.trim(), maxText())
        if (body.isEmpty()) return false
        val rcv = runCatching { RelayWire.phone(to) }.getOrNull()
            ?: return false.also { log("Bad device id $to, message not sent") }
        // Texts to admins are encrypted for admins, an admin's to the user's own key. Neither is ever sent in the clear.
        val toAdmin = to == Router.ANY_ADMIN || to in r.adminKeys
        val keys = if (to == Router.ANY_ADMIN) adminKeys(r) else listOfNotNull(r.adminKeys[to] ?: userKeys[to])
        if (keys.isEmpty() && (toAdmin || role == Role.ADMIN)) {
            status.value = if (toAdmin) "Not sent: no admin heard yet to encrypt it for. Try again when one is near."
            else "Not sent: no key to encrypt for $peer yet. It arrives with their SOS or message."
            return false.also { log("Text to $peer not sent, no key") }
        }
        val uuid = UUID.randomUUID().toString()
        val id = RelayWire.textId(uuid)
        // shortcut: a text from one user to another has no key exchange yet and goes unencrypted
        val sealed = when {
            keys.isEmpty() -> body
            toAdmin -> ToAdmin(body, "", Crypto.encode(voiceKeys.public)).sealFor(keys, "text:$id")
            else -> runCatching { Crypto.seal(body, Crypto.publicKey(keys[0]), "text:$id") }.getOrDefault("")
        }
        if (sealed.isEmpty()) return false.also { log("Bad key for $peer, message not sent") }
        val p = r.newReply(myName, to, sealed, now(), uuid)
        myTexts[id] = p
        messages.add(0, Message(id, peer, body, now(), Delivery.SENDING))
        if (messages.size > KEPT_MESSAGES) messages.removeAt(messages.lastIndex)
        status.value = "Message to $peer sent - awaiting acknowledgment"
        log("Text ${p.id.take(8)} to $peer")
        originate(p)
        relayText(id, rcv, body, p.createdAt, keys.firstOrNull())
        return true
    }

    private fun relayText(id: String, to: Long, text: String, createdAt: Long, theirs: String?) {
        val link = ble?.link ?: return
        val time = createdAt / 1000
        val plain = RelayWire.textPayload(user, text)
        val payload = if (theirs == null) plain else Crypto.lockFor(plain, theirs, "relay:$id") ?: return
        if (payload.size > RelayWire.MAX_PAYLOAD) return log("Text too long for an IoT relay once encrypted; sent by nearby phones only")
        val from = SosAdvert.phoneId(deviceId)
        link.sendText(id, (time + RelayWire.TTL_S) * 1000) { attempt ->
            checkNotNull(RelayWire.encode(RelayWire.Frame(RelayWire.TEXT, attempt, id, from, to, time, payload), Router.SHARED_KEY))
        }
        ble?.poll()
    }

    /** End-to-end ACK over relays of the text or SOS [ackedId] from the phone [to]. */
    private fun relayAck(ackedId: String, to: Long) {
        val link = ble?.link ?: return
        if (ackedId.length != 16 || !ackedId.all { it in "0123456789abcdef" }) return // from a mesh packet id off the radio
        val time = now() / 1000
        val frameId = RelayWire.textId(UUID.randomUUID().toString())
        val from = SosAdvert.phoneId(deviceId)
        link.sendAck(ackedId, frameId, (time + RelayWire.TTL_S) * 1000) { attempt ->
            val f = RelayWire.Frame(RelayWire.ACK, attempt, frameId, from, to, time, RelayWire.unhex(ackedId))
            checkNotNull(RelayWire.encode(f, Router.SHARED_KEY))
        }
        ble?.poll()
    }

    private fun deliveryState(id: String, to: Delivery) {
        val i = messages.indexOfFirst { it.id == id && it.delivery != null }
        if (i < 0 || messages[i].delivery == Delivery.DELIVERED) return
        messages[i] = messages[i].copy(delivery = to)
    }

    /** An ACK of the text [id] by either route settles both. */
    private fun textDelivered(id: String, by: String) {
        val p = myTexts.remove(id) ?: return
        router?.settle(p.id)
        ble?.link?.acked(id)
        deliveryState(id, Delivery.DELIVERED)
        status.value = "Message delivered to $by at ${fmt(now())}"
        log("Text ${p.id.take(8)} delivered to $by")
    }

    private fun showText(id: String, sender: String, text: String, via: String) {
        messages.add(0, Message(id, sender, text, now()))
        if (messages.size > KEPT_MESSAGES) messages.removeAt(messages.lastIndex)
        status.value = "Message from $sender: ${readable(text)}"
        log("Text from $sender via $via: ${readable(text)}")
        notify(id.hashCode(), "Message from $sender", readable(text))
    }

    private fun onRelayFrame(f: RelayWire.Frame) {
        if (!loggedIn.value) return
        val from = RelayWire.device(f.snd)
        when (f.type) {
            RelayWire.TEXT -> {
                var payload = f.payload
                if ((payload.firstOrNull()?.toInt()?.and(255) ?: return) > RelayWire.MAX_NAME) {
                    val aad = "relay:${f.id}"
                    // No key, no ACK: the sender must not think it was read.
                    payload = Crypto.unlockMine(f.payload, voiceKeys.private, aad)
                        ?: return log("Relay text from $from was encrypted for another phone")
                }
                val (name, text) = RelayWire.parseText(payload) ?: return
                if (ble?.link?.firstSight(f.id) == true) showText(f.id, "$name@$from", text, "IoT relay")
                relayAck(f.id, f.snd) // a repeat is acknowledged again but shown once
            }
            RelayWire.ACK -> {
                if (f.payload.size != 8) return
                val id = RelayWire.hex(f.payload)
                textDelivered(id, from)
                ble?.link?.acked(id) // also the SOS message, which is not in the list
                if (id in mySosRelayIds && !mySosAcked) {
                    mySosAcked = true
                    status.value = "SOS acknowledged by admin $from at ${fmt(now())} (via IoT relay)"
                    log("SOS acknowledged by $from via IoT relay")
                }
            }
            RelayWire.SOS -> if (role == Role.ADMIN) onRelaySos(f, from)
        }
    }

    private fun onRelaySos(f: RelayWire.Frame, from: String) {
        relayAck(f.id, f.snd)
        val id = "relay-${f.id}"
        val hasFix = f.payload.isNotEmpty() && f.payload[0].toInt() and SosAdvert.FLAG_POSITION != 0
        val lat = f.latE6
        val lon = f.lonE6
        val loc = if (hasFix && lat != null && lon != null) Loc(lat / 1e6, lon / 1e6, 0, f.time * 1000).encode() else ""
        // Shown already: this frame again, or the mesh copy (unless only this one knows where the sender is).
        if ((received + cleared).any {
                it.id == id || (!it.id.startsWith("relay-") && it.msg != VOICE_MSG && (it.loc.isNotEmpty() || loc.isEmpty()) &&
                    RelayWire.sameSos(it.sender, it.createdAt, from, f.time))
            }
        ) return
        val rec = Received(id, "relay@$from", "Emergency - SOS via IoT relay", now(), f.time * 1000, 0, from, "IoT relay", loc)
        received.add(0, rec)
        saveHistory(rec)
        log("SOS from $from via IoT relay; ACK sent")
        alert(rec)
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
        // Nobody to encrypt it for yet: a follow-up would carry nothing. [sendDetails] sends it later.
        if (adminKeys(r).isEmpty()) { sosFix = fix; return }
        val p = sealedSos(r, s.sender, "Location for SOS sent ${fmt(s.createdAt)}: ${s.msg}", fix)
        log("Location follow-up ${p.id.take(8)} for SOS ${s.id.take(8)}")
        originate(p)
    }

    /**
     * The same SOS as a BLE advert for IoT relays. It carries no position: 20 bytes have no room to encrypt one.
     * A newer advert must differ in time, or an old confirm would stop it.
     */
    private fun relayBroadcast(p: Packet, deadline: Long) {
        runCatching { // never breaks the SOS itself
            bleTime = maxOf(p.createdAt / 1000, bleTime + 1)
            val advert = SosAdvert.encode(SosAdvert.phoneId(deviceId), bleTime, null, Router.SHARED_KEY)
            mySosRelayIds += RelayWire.sosId(advert, Router.SHARED_KEY)
            ble?.start(advert, deadline)
        }.onFailure { log("Relay broadcast not started: ${it.message}") }
    }

    private fun onBytes(bytes: ByteArray, via: String, link: String) {
        val r = router ?: return
        // A live voice packet is binary and starts with a byte JSON never does. Taken from a direct neighbour only.
        if (bytes.firstOrNull() == VoicePacket.MAGIC) {
            nearby?.device(link)?.let { Call.onVoice(bytes, it) }
            return
        }
        val p = Packet.fromJson(String(bytes)) ?: return log("$via: malformed packet dropped")
        val prevHop = p.path.lastOrNull()
        if (prevHop in blocked) return // test aid: pretend this device is out of range
        if (prevHop == deviceId) return // own UDP broadcast heard back
        r.busy = Call.state.value != Call.State.IDLE
        val event = r.receive(p, link, now())
        if (p.type == Packet.BEACON && event !is Router.Event.Drop) sendDetails()
        when (val e = event) {
            is Router.Event.Drop ->
                if (e.reason == "duplicate") duplicates.intValue++
                else if (p.type != Packet.AUDIO && p.type != Packet.BEACON) log("$via: ${p.type} ${p.id.take(8)} dropped (${e.reason})")
            is Router.Event.SosForAdmin -> {
                val s = e.sos
                // Router memory resets on re-login but history persists: re-ACK without a second alarm/entry.
                if ((received + cleared).any { it.id == s.id }) { answer(e.ack, e.link); return log("SOS ${s.id.take(8)} already in history; ACK re-sent") }
                val rec = unseal(Received(s.id, s.sender, s.msg, now(), s.createdAt, s.path.size - 1, s.path.joinToString(" > "), via, s.loc))
                val device = s.sender.substringAfterLast('@')
                val relayCopy = { it: Received -> it.id.startsWith("relay-") && RelayWire.sameSos(it.sender, it.createdAt, device, s.createdAt / 1000) }
                if (cleared.any(relayCopy)) { answer(e.ack, e.link); return log("SOS ${s.id.take(8)} already cleared; ACK sent") }
                val relayed = received.indexOfFirst(relayCopy)
                if (relayed >= 0) { // already shown and alarmed from the relay copy: keep one entry, with name and message
                    received[relayed] = rec.copy(loc = rec.loc.ifEmpty { received[relayed].loc })
                    rewriteHistory()
                    answer(e.ack, e.link)
                    return log("SOS ${s.id.take(8)} also arrived via $via; ACK sent")
                }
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
                val id = RelayWire.textId(m.id)
                answer(e.ack, e.link)
                if (loggedIn.value) { // over the relay too, so that relays still holding a copy let go of it
                    runCatching { SosAdvert.phoneId(m.path.first()) }.onSuccess { relayAck(id, it) }
                }
                val text = openText(m.msg, id, m.sender) // before firstSight: the reply key is needed either way
                if (ble?.link?.firstSight(id) != false) showText(id, m.sender, text, via)
            }
            is Router.Event.CallAudio -> Call.onAudio(e)
            is Router.Event.Partial -> Unit
            is Router.Event.VoiceForMe -> {
                val s = e.first
                val id = e.ack.ackFor!!
                // Nobody to play it to: keep nothing and let the sender go on retrying.
                if (!loggedIn.value) { r.discardAck(id); return log("Voice ${id.take(8)} not kept: not logged in") }
                if ((received + cleared).any { it.id == id }) { answer(e.ack, e.link); return log("Voice ${id.take(8)} already in history; ACK re-sent") }
                val audio = if (e.callId.isEmpty()) Crypto.unlockMine(e.audio, voiceKeys.private, "voice:$id")
                else Crypto.unlock(e.audio, Call.clipKey(e.callId), "voice:$id")
                if (audio == null) { // no ACK: the sender must not think it was heard
                    r.discardAck(id)
                    status.value = "A voice message from ${s.sender} was refused: not encrypted for this phone"
                    return log("Voice ${id.take(8)} from ${s.sender} refused: not encrypted for this phone (old app version?)")
                }
                // Save before acknowledging: no ACK for a clip that could not be stored.
                val saved = runCatching { voiceFile(id).apply { parentFile?.mkdirs(); writeBytes(audio) } }
                if (saved.isFailure) {
                    r.discardAck(id)
                    return log("Voice ${id.take(8)} could not be saved: ${saved.exceptionOrNull()?.message}")
                }
                val rec = unseal(Received(id, s.sender, VOICE_MSG, now(), s.createdAt, s.path.size - 1, s.path.joinToString(" > "), via, s.loc))
                log("Voice ${id.take(8)} from ${s.sender} via $via (${audio.size} bytes), path ${rec.path}; ACK sent")
                answer(e.ack, e.link)
                val inCall = Call.onClip(e.callId, s.path.first())
                if (inCall || role != Role.ADMIN) unplayed += id
                if (role == Role.ADMIN) {
                    received.add(0, rec)
                    saveHistory(rec)
                    if (!inCall) alert(rec)
                } else {
                    val old = lastClip.value
                    lastClip.value = id
                    old?.let(::dropClip)
                    if (!inCall) notify(id.hashCode(), "Voice message from ${s.sender}", "Open Nerv SOS to play it")
                }
                if (inCall) { clips.addLast(id); playNext() }
            }
            is Router.Event.AckForMe -> {
                val a = e.ack
                a.ackFor?.let { textDelivered(RelayWire.textId(it), a.sender) }
                myVoices.remove(a.ackFor)?.let { sentAt ->
                    val secs = "%.1f".format(Locale.US, (now() - sentAt) / 1000.0)
                    val waiting = if (myVoices.isEmpty()) "" else "; ${myVoices.size} other(s) still unacknowledged"
                    status.value = "Voice message sent ${fmt(sentAt)} delivered to ${a.sender} after ${secs}s$waiting${lostNote()}"
                    log("Voice ${a.ackFor?.take(8)} delivered after ${secs}s")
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
                if (!quiet) log("Relayed ${p.type} ${p.id.take(8)} from ${p.sender} ($via), app relays ${out.path.size - 1}")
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
            val known = r.adminKeys.entries.joinToString(";") { "${it.key}=${it.value}" }
            if (known != prefs.getString("adminKeys", "")) prefs.edit().putString("adminKeys", known).apply()
            if (heldVoices.isNotEmpty() && r.voiceAdmin() != null) {
                heldVoices.toList().also { heldVoices.clear() }.forEach { sendVoice(it) }
            }
            resend.run()
            ble?.poll()
            showLinks()
            ble?.link?.expire()
            myTexts.entries.removeAll { (id, p) ->
                (now > p.expiresAt).also {
                    if (it) {
                        deliveryState(id, Delivery.FAILED)
                        status.value = "Message failed - expired without acknowledgment"
                    }
                }
            }
            mySos?.let { s ->
                if (!mySosAcked && r.isPending(s.id)) {
                    if (now > s.expiresAt) status.value = "Delivery failed - SOS expired without acknowledgment"
                    else if (now - s.createdAt > UNCONFIRMED_AFTER_MS)
                        status.value = "Delivery unconfirmed - no acknowledgment yet; still retrying (${nearby?.peers() ?: 0} Nearby peer(s), LAN ${if (lanUp.value) "on" else "off"})"
                }
            }
            myVoices.entries.removeAll { (id, sentAt) ->
                (now - sentAt > Router.TTL_MS).also {
                    if (it) {
                        lostVoices++
                        log("Voice ${id.take(8)} expired without acknowledgment")
                        status.value = "Voice message sent ${fmt(sentAt)} failed - expired without acknowledgment"
                    }
                }
            }
            myVoices.values.firstOrNull { now - it > UNCONFIRMED_AFTER_MS }?.let {
                status.value = "Voice message sent ${fmt(it)} unconfirmed - still retrying${lostNote()}"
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

    private fun lostNote() = if (lostVoices == 0) "" else "; $lostVoices voice message(s) NOT delivered (expired)"

    private fun radioState(): String {
        val bt = runCatching { app.getSystemService(BluetoothManager::class.java).adapter?.isEnabled == true }.getOrDefault(false)
        val wifi = app.getSystemService(WifiManager::class.java).isWifiEnabled
        return "Bluetooth ${if (bt) "on" else "OFF"}, Wi-Fi ${if (wifi) "on" else "OFF"}"
    }

    private fun alert(rec: Received) {
        alarming.value = true
        // No siren over a live call or, outside push-to-talk, a voice message; the card and notification still appear.
        val free = when (Call.state.value) {
            Call.State.PTT -> true // clips play by themselves here, so they must not mute the siren
            Call.State.IDLE -> player == null
            else -> false
        }
        if (free && ringtone?.isPlaying != true) {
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
            "${readable(rec.msg)} - ${fmt(rec.receivedAt)}" + (Loc.parse(rec.loc)?.let { " @ ${it.lat}, ${it.lon}" } ?: ""),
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

    /** Admin: takes these off the list and out of the saved history, on this phone only. */
    fun clear(gone: List<Received>) {
        val ids = gone.map { it.id }.toSet()
        cleared.removeAll { now() - it.receivedAt > CLEARED_MS }
        cleared += gone
        received.removeAll { it.id in ids }
        rewriteHistory()
        if (playing in ids) stopPlayback()
        clips.removeAll(ids)
        unplayed.removeAll(ids)
        ids.forEach { voiceFile(it).delete(); NotificationManagerCompat.from(app).cancel(it.hashCode()) }
        if (received.isEmpty()) silence() // with others left, the alarm may be for one of them
        log("Cleared ${ids.size} received SOS")
    }

    private fun json(r: Received) =
            JSONObject().put("id", r.id).put("sender", r.sender).put("msg", r.msg).put("receivedAt", r.receivedAt)
                .put("createdAt", r.createdAt).put("appHops", r.appHops).put("path", r.path).put("via", r.via).put("loc", r.loc).toString() + "\n"

    private fun saveHistory(r: Received) = runCatching { historyFile.appendText(json(r)) }

    private fun rewriteHistory() = runCatching { historyFile.writeText(received.asReversed().joinToString("", transform = ::json)) }
        .onFailure { log("SOS history not saved: ${it.message}") }

    private fun loadHistory() {
        received.clear()
        runCatching {
            historyFile.readLines().filter { it.isNotBlank() }.reversed().forEach {
                val o = JSONObject(it)
                received += unseal(Received(o.getString("id"), o.getString("sender"), o.getString("msg"), o.getLong("receivedAt"),
                    o.getLong("createdAt"), o.getInt("appHops"), o.getString("path"), o.getString("via"), o.optString("loc")))
            }
        }
    }

    private fun now() = System.currentTimeMillis()

    const val CH_SERVICE = "mesh"
    const val CH_SOS = "sos"
    private const val CALL_NOTIFICATION = 2
    private const val TICK_MS = 3_000L
    private const val MAX_HELD = 5
    private const val CLEARED_MS = 3_600_000L // longer than any SOS or clip is re-sent
    private const val LAN_REPEAT_MS = 300L
    private val BYE_REPEAT_MS = longArrayOf(1_500, 3_000, 4_500, 6_000)
    private const val LAN = "lan"
    private const val KEPT_MESSAGES = 30
    private const val VOICE_MSG = "Voice message"
    private const val STALE_FIX_MS = 2 * 60_000L
    private const val UNCONFIRMED_AFTER_MS = 60_000L
}
