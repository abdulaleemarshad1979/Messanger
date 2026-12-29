package com.nervtech.probe

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.nervtech.sos.voice.Talk
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.*
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * Direct radio link between two phones (Nearby Connections, as Nerv SOS uses): no internet, no shared Wi-Fi.
 * One phone echoes, the other pings and times each packet's return. Echoing means both directions carry the full
 * rate at once, so a pass also covers the radio load of a full-duplex call.
 * role=talk is the live push-to-talk test on both phones; host=true makes one of them the Nearby advertiser.
 * role=loop runs the talk path on one phone: 3 s of microphone through packet and jitter buffer to its speaker.
 * role=caps lists the phone's radio features; role=tx and role=rx compare Bluetooth 1M and Coded PHY (Ble.kt).
 * Extras: role=echo|ping|talk|loop|caps|tx|rx, phy=1m|coded|both, conn=balanced, secs=30, delay=<seconds before measuring, to unplug and walk>.
 */
@SuppressLint("MissingPermission") // run.sh installs with -g, which grants everything
class ProbeActivity : Activity() {
    private lateinit var view: TextView
    private var nearby: ConnectionsClient? = null
    @Volatile private var running = true
    private lateinit var tag: String
    private var quality = "-" // Nearby's own bandwidth class

    private class Run(val first: Int, val sentNs: LongArray, val backNs: LongArray)
    @Volatile private var current: Run? = null

    @Volatile private var talk: Talk? = null // made once the other phone's key is here
    private val session by lazy { Session() }
    @Volatile private var toPeer: ((ByteArray) -> Unit)? = null // set once the link is up
    private val sender = Executors.newSingleThreadExecutor()
    private var stopBle: () -> Unit = {}

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        view = TextView(this).apply { setPadding(32, 96, 32, 32) }
        setContentView(ScrollView(this).apply { addView(view) })
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }

        val role = intent.getStringExtra("role") ?: return say("Start me from probe/run.sh")
        tag = "role=$role"
        if (role == "loop") return run { thread { loopback() } }
        if (role == "caps") return run { radioCaps(this, ::say); say("DONE $tag") }
        if (role == "tx") return run { stopBle = bleAdvertise(this, intent.getStringExtra("phy") ?: "both", ::say) }
        if (role == "rx") return run { stopBle = bleReceive(this, ::say) }
        if (role == "talk") showTalk()
        startNearby(role)
    }

    private fun loopback() {
        lateinit var talker: Talk
        val a = Session()
        val b = Session()
        check(a.accept(b.hello) && b.accept(a.hello))
        val listener = Talk(this, b.sendKey!!, b.receiveKey!!, { talker.receive(it) }, ::say)
        talker = Talk(this, a.sendKey!!, a.receiveKey!!, { listener.receive(it) }, ::say)
        Thread.sleep(500) // decoder and audio mode ready
        talker.press()
        Thread.sleep(3000)
        talker.release()
        Thread.sleep(2000)
        val firstBurst = talker.sent
        val pressed = talker.pressedAt
        val micStarted = talker.micStartedAt
        talker.press()
        Thread.sleep(1000)
        talker.release()
        Thread.sleep(1500)
        say("LOOP second_burst_packets=${talker.sent - firstBurst}")
        fun ms(t: Long) = if (t == 0L) "never" else "${t - pressed} ms"
        say(
            "LOOP packets sent=${talker.sent} opus_frame_bytes=${talker.smallest}..${talker.largest} " +
                "mic_started_after=${ms(micStarted)} first_packet_after=${ms(talker.firstSentAt)} first_audio_after=${ms(listener.firstPlayedAt)} " +
                "frames_decoded=${listener.playedFrames} peak_sample=${listener.peak}",
        )
        say("LOOP ${listener.counters}")
        talker.close()
        listener.close()
        say("DONE $tag")
    }

    @SuppressLint("ClickableViewAccessibility") // hold-to-talk test tool
    private fun showTalk() {
        val counters = TextView(this).apply { setPadding(32, 24, 32, 24) }
        val button = Button(this).apply {
            text = "HOLD TO TALK"
            textSize = 24f
            setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> talk?.press() ?: say("no key from the other phone yet")
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> talk?.release()
                }
                true
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 96, 32, 32)
            addView(button, LinearLayout.LayoutParams(-1, 480))
            addView(counters)
            addView(ScrollView(context).apply { addView(view.also { (it.parent as android.view.ViewGroup).removeView(it) }) })
        })
        counters.post(object : Runnable {
            var last = ""
            override fun run() {
                if (!running) return
                toLink(session.hello)
                val now = (session.theirs?.let { "encrypted. you ${session.mine} / other $it" } ?: "no key yet, not sending audio") +
                    "\n${talk?.counters.orEmpty()}"
                counters.text = now
                if (now != last) Log.i("PROBE", "TALK $now")
                last = now
                counters.postDelayed(this, 1000)
            }
        })
    }

    private fun toLink(data: ByteArray) = sender.execute { runCatching { toPeer?.invoke(data) }.onFailure { say("send failed: $it") } }

    /** The key exchange is the probe's own; [Talk] starts once it is done. Main thread. */
    private fun talkData(data: ByteArray) {
        if (data.firstOrNull() != Session.HELLO) talk?.receive(data)
        else if (session.accept(data) && talk == null) talk = Talk(this, session.sendKey!!, session.receiveKey!!, ::toLink, ::say)
    }

    private fun conditions() =
        "screenOn=${getSystemService(PowerManager::class.java).isInteractive} nearbyQuality=$quality"

    private fun startNearby(role: String) {
        val client = Nearby.getConnectionsClient(this).also { nearby = it }
        val type = if (intent.getStringExtra("conn") == "balanced") ConnectionType.BALANCED else ConnectionType.NON_DISRUPTIVE
        var peer = ""
        val advertise = role == "echo" || intent.getBooleanExtra("host", false)
        val payloads = object : PayloadCallback() {
            override fun onPayloadReceived(id: String, p: Payload) {
                val data = p.asBytes() ?: return
                when (role) {
                    "echo" -> client.sendPayload(id, Payload.fromBytes(data))
                    "talk" -> talkData(data)
                    else -> back(data)
                }
            }
            override fun onPayloadTransferUpdate(id: String, u: PayloadTransferUpdate) {
                if (u.status == PayloadTransferUpdate.Status.FAILURE) say("transfer failed $tag")
            }
        }
        val lifecycle = object : ConnectionLifecycleCallback() {
            override fun onConnectionInitiated(id: String, info: ConnectionInfo) { client.acceptConnection(id, payloads) }
            override fun onConnectionResult(id: String, r: ConnectionResolution) {
                if (!r.status.isSuccess) return say("FAILED $tag connect code ${r.status.statusCode}")
                say("READY $tag ${conditions()}")
                if (role == "echo") return
                client.stopDiscovery()
                client.stopAdvertising()
                if (role == "talk") {
                    toPeer = { client.sendPayload(id, Payload.fromBytes(it)).addOnFailureListener { e -> say("send failed: ${e.message}") } }
                    return
                }
                peer = id
                // The link may still be upgrading just after it connects.
                thread { Thread.sleep(3000); measure { client.sendPayload(peer, Payload.fromBytes(it)) } }
            }
            override fun onDisconnected(id: String) = say("DISCONNECTED $tag")
            override fun onBandwidthChanged(id: String, info: BandwidthInfo) {
                quality = when (info.quality) { 3 -> "high"; 2 -> "medium"; 1 -> "low"; else -> "${info.quality}" }
                say("nearby bandwidth $quality")
            }
        }
        val strategy = Strategy.P2P_CLUSTER // what the app uses
        if (advertise) {
            client.startAdvertising(
                role, SERVICE, lifecycle,
                AdvertisingOptions.Builder().setStrategy(strategy).setConnectionType(type).build(),
            ).addOnSuccessListener { say("advertising $tag") }
                .addOnFailureListener { say("FAILED $tag $it") }
        } else {
            client.startDiscovery(
                SERVICE,
                object : EndpointDiscoveryCallback() {
                    override fun onEndpointFound(id: String, info: DiscoveredEndpointInfo) {
                        client.requestConnection("ping", id, lifecycle, ConnectionOptions.Builder().setConnectionType(type).build())
                            .addOnFailureListener { say("FAILED $tag $it") }
                    }
                    override fun onEndpointLost(id: String) {}
                },
                DiscoveryOptions.Builder().setStrategy(strategy).build(),
            ).addOnSuccessListener { say("searching $tag") }
                .addOnFailureListener { say("FAILED $tag $it") }
        }
    }

    private fun back(data: ByteArray) {
        val now = System.nanoTime()
        if (data.size < 4) return
        val run = current ?: return
        val i = ByteBuffer.wrap(data).int - run.first
        if (i in run.backNs.indices && run.backNs[i] == 0L) run.backNs[i] = now // late echoes of an earlier run fall outside
    }

    private fun measure(send: (ByteArray) -> Unit) {
        val secs = intent.getIntExtra("secs", 30)
        var seq = 0
        val delay = intent.getIntExtra("delay", 0)
        if (delay > 0) {
            say("measuring in $delay s $tag")
            Thread.sleep(delay * 1000L)
        }
        for ((name, bytes, everyMs) in PROFILES) {
            val n = secs * 1000 / everyMs
            val run = Run(seq, LongArray(n), LongArray(n))
            current = run
            val start = System.nanoTime()
            for (i in 0 until n) {
                if (!running) return
                val wait = start + i * everyMs * 1_000_000L - System.nanoTime()
                if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
                val data = ByteArray(bytes)
                ByteBuffer.wrap(data).putInt(seq++)
                run.sentNs[i] = System.nanoTime()
                try {
                    send(data)
                } catch (e: IOException) { /* counts as lost */ }
            }
            Thread.sleep(3000) // stragglers
            current = null
            say("RESULT $tag profile=$name bytes=$bytes every_ms=$everyMs ${summarize(run.sentNs, run.backNs)} ${conditions()}")
        }
        say("DONE $tag")
    }

    private fun say(line: String) {
        Log.i("PROBE", line)
        runOnUiThread { view.append(line + "\n\n") }
    }

    override fun onDestroy() {
        running = false
        talk?.close()
        stopBle()
        sender.shutdownNow()
        nearby?.run { stopAdvertising(); stopDiscovery(); stopAllEndpoints() }
        super.onDestroy()
    }

    private companion object {
        const val SERVICE = "com.nervtech.probe"
        // name, bytes per packet, ms between packets: the proposed binary voice packet, and today's JSON one.
        val PROFILES = listOf(Triple("binary60", 218, 60), Triple("json160", 934, 160))
    }
}
