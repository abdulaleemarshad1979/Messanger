package com.nervtech.sos

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionOptions
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionType
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import kotlin.random.Random

/**
 * Transport A: Google Nearby Connections (BT/BLE/Wi-Fi, no internet). Every app instance both advertises
 * and discovers, P2P_CLUSTER = many-to-many. Needs the app on both ends. Callbacks arrive on the main thread.
 */
class NearbyLink(
    ctx: Context,
    private val me: String,
    private val blocked: () -> Set<String>,
    private val onBytes: (ByteArray, String, String) -> Unit, // bytes, description, link
    private val log: (String) -> Unit,
    private val onPeers: (Int, String?) -> Unit,              // peer count, link that just connected
    private val onLinkDown: (String) -> Unit,
) {
    private val client = Nearby.getConnectionsClient(ctx)
    private val main = Handler(Looper.getMainLooper())
    private val found = HashMap<String, String>()     // endpointId -> device id, currently discoverable
    private val pending = HashMap<String, String>()   // endpointId -> device id, handshake in progress
    private val connected = HashMap<String, String>() // endpointId -> device id
    private val strategy = Strategy.P2P_CLUSTER

    // Concurrent connection requests fail on many phones, so they are queued: one in flight.
    private val queue = LinkedHashSet<String>()       // endpointIds ready to dial
    private var dialing: String? = null
    private val timers = HashMap<String, Runnable>()  // endpointId -> delayed dial
    private val backoff = HashMap<String, Long>()     // device id (endpoint ids change) -> next retry delay
    private val dialTimeout = Runnable {
        val id = dialing ?: return@Runnable
        log("Nearby request to ${found[id] ?: id} timed out")
        client.disconnectFromEndpoint(id)
        pending -= id
        release(id)
        retry(id)
    }

    private val payloads = object : PayloadCallback() {
        override fun onPayloadReceived(id: String, p: Payload) {
            p.asBytes()?.let { onBytes(it, "Nearby from ${connected[id] ?: id}", link(id)) }
        }
        override fun onPayloadTransferUpdate(id: String, u: PayloadTransferUpdate) {
            if (u.status == PayloadTransferUpdate.Status.FAILURE) logOnce("Nearby transfer to or from ${connected[id] ?: id} failed")
        }
    }

    private val lifecycle = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(id: String, info: ConnectionInfo) {
            if (info.endpointName in blocked()) { client.rejectConnection(id); return }
            pending[id] = info.endpointName
            client.acceptConnection(id, payloads)
        }
        override fun onConnectionResult(id: String, r: ConnectionResolution) {
            val name = pending.remove(id) ?: id
            if (r.status.isSuccess) {
                connected[id] = name
                backoff -= name
                queue -= id
                log("Nearby connected to $name")
                onPeers(connected.size, link(id))
                release(id)
            } else {
                log("Nearby connection to $name failed (code ${r.status.statusCode}); retrying")
                release(id)
                retry(id)
            }
        }
        override fun onDisconnected(id: String) {
            log("Nearby disconnected from ${connected.remove(id) ?: id}")
            onLinkDown(link(id))
            onPeers(connected.size, null)
            release(id)
            retry(id)
        }
    }

    private val discovery = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(id: String, info: DiscoveredEndpointInfo) {
            val name = info.endpointName
            if (name in blocked()) { log("Nearby ignoring $name (test-aid block list)"); return }
            log("Nearby found $name" + if (me < name) ", connecting" else ", waiting for it to connect to us")
            found[id] = name
            dialLater(id, if (me < name) 0 else fallbackDelay())
        }
        override fun onEndpointLost(id: String) { found -= id; queue -= id }
    }

    // The lower device id dials at once. If both dial together, Nearby detects a collision and drops both
    // (seen on POCO + iQOO), so the higher one waits: it only covers the case where the lower never sees it.
    private fun fallbackDelay() = Random.nextLong(8_000, 12_001)

    private fun dialLater(id: String, delay: Long) {
        timers.remove(id)?.let(main::removeCallbacks)
        val r = Runnable {
            timers -= id
            if (id in found && id !in connected && id !in pending) { queue += id; pump() }
        }
        timers[id] = r
        main.postDelayed(r, delay)
    }

    private fun retry(id: String) {
        val name = found[id] ?: return
        val delay = backoff[name] ?: FIRST_RETRY_MS
        backoff[name] = minOf(delay * 2, MAX_RETRY_MS)
        dialLater(id, if (me < name) delay else maxOf(delay, fallbackDelay()))
    }

    private fun pump() {
        while (dialing == null) {
            val id = queue.firstOrNull() ?: return
            queue -= id
            if (id !in found || id in connected || id in pending) continue
            dialing = id
            main.postDelayed(dialTimeout, DIAL_TIMEOUT_MS)
            val options = ConnectionOptions.Builder().setConnectionType(CONNECTION_TYPE).build()
            client.requestConnection(me, id, lifecycle, options).addOnFailureListener {
                log("Nearby request to ${found[id] ?: id} failed: ${it.message}")
                release(id)
                retry(id)
            }
        }
    }

    /** Frees the in-flight slot if [id] holds it. */
    private fun release(id: String) {
        if (dialing != id) return
        dialing = null
        main.removeCallbacks(dialTimeout)
        pump()
    }

    // null = not started, "" = running, else last error. Retried from Mesh.tick, so turning Location on
    // or granting a permission later recovers without logging out.
    var advertiseError: String? = null; private set
    var discoverError: String? = null; private set
    private var lastLogged: String? = null
    private fun logOnce(msg: String) { if (msg != lastLogged) log(msg); lastLogged = msg }

    fun start() {
        if (advertiseError != "") {
            advertiseError = ""
            client.startAdvertising(
                me, SERVICE_ID, lifecycle,
                AdvertisingOptions.Builder().setStrategy(strategy).setConnectionType(CONNECTION_TYPE).build(),
            )
                .addOnFailureListener { e -> logOnce("Nearby advertising failed: ${e.message}"); advertiseError = e.message ?: "error" }
        }
        if (discoverError != "") {
            discoverError = ""
            client.startDiscovery(SERVICE_ID, discovery, DiscoveryOptions.Builder().setStrategy(strategy).build())
                .addOnFailureListener { e -> logOnce("Nearby discovery failed: ${e.message}"); discoverError = e.message ?: "error" }
        }
    }

    fun peers() = connected.size
    fun connectedIds(): List<String> = connected.values.distinct()
    /** Seen but without a connection. */
    fun waitingIds(): List<String> = (found.values + pending.values).distinct() - connected.values.toSet()

    private fun link(id: String) = "$PREFIX$id"

    /** To the neighbour behind link [to], or to every neighbour except link [except]. */
    fun send(b: ByteArray, to: String? = null, except: String = "") {
        val ids = connected.keys.filter { if (to != null) link(it) == to else link(it) != except }
        if (ids.isNotEmpty()) client.sendPayload(ids, Payload.fromBytes(b))
            .addOnFailureListener { logOnce("Nearby send failed: ${it.message}") }
    }

    /** The device behind [link], if that is a direct connection of mine. */
    fun device(link: String): String? = connected[link.removePrefix(PREFIX)].takeIf { link.startsWith(PREFIX) }

    fun isDirect(device: String) = device in connected.values

    /** To the neighbour [device] and nobody else, for live voice. [failed] runs if the packet cannot go. */
    fun sendTo(device: String, b: ByteArray, failed: (String) -> Unit) =
        sendVoice(connected.filterValues { it == device }.keys.toList(), b, failed)

    /** Live voice on one link, for a path through relay phones. */
    fun sendOn(link: String, b: ByteArray, failed: (String) -> Unit) =
        sendVoice(connected.keys.filter { link(it) == link }, b, failed)

    private fun sendVoice(ids: List<String>, b: ByteArray, failed: (String) -> Unit) {
        if (ids.isEmpty()) return failed("no direct link")
        client.sendPayload(ids, Payload.fromBytes(b)).addOnFailureListener { failed(it.message ?: "refused") }
    }

    fun stop() {
        main.removeCallbacksAndMessages(null)
        client.stopAdvertising(); client.stopDiscovery(); client.stopAllEndpoints()
        found.clear(); pending.clear(); connected.clear()
        queue.clear(); timers.clear(); backoff.clear(); dialing = null
    }

    companion object {
        const val SERVICE_ID = "com.nervtech.sos.v5"
        const val PREFIX = "n:"
        // NON_DISRUPTIVE never moves the phone to a faster radio, which would drop its other links (needed to
        // relay); the price is Bluetooth speed only. Change to ConnectionType.BALANCED to compare.
        private const val CONNECTION_TYPE = ConnectionType.NON_DISRUPTIVE
        private const val FIRST_RETRY_MS = 2_000L
        private const val MAX_RETRY_MS = 60_000L
        private const val DIAL_TIMEOUT_MS = 20_000L
    }
}
