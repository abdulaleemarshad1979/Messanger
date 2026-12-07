package com.nervtech.sos

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * Transport B: UDP broadcast on whatever local Wi-Fi this phone is joined to, internet or not.
 * This is what lets an ordinary phone WITHOUT the app sit in the middle: it runs a hotspot,
 * A and C join it, and the hotspot forwards frames between its clients (spec §19 Approach D).
 * Broadcasts never leave the local subnet. Limit: a phone that is itself the hotspot host is not covered.
 */
class LanLink(
    ctx: Context,
    private val onBytes: (ByteArray, String) -> Unit,
    private val log: (String) -> Unit,
    private val onUp: (Boolean) -> Unit,
) {
    private val cm = ctx.getSystemService(ConnectivityManager::class.java)
    private val wifi = ctx.applicationContext.getSystemService(WifiManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    @Volatile private var sock: DatagramSocket? = null
    @Volatile private var targets: List<InetAddress> = emptyList()
    private var lock: WifiManager.MulticastLock? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) = open(n)
        // Link properties may not be ready in onAvailable; add the subnet broadcast once they are.
        override fun onLinkPropertiesChanged(n: Network, lp: LinkProperties) {
            targets = (listOf(ALL) + lp.linkAddresses.filter { it.address is Inet4Address }.map { la ->
                val mask = if (la.prefixLength == 0) 0 else -1 shl (32 - la.prefixLength)
                val bcast = ByteBuffer.wrap(la.address.address).int or mask.inv()
                InetAddress.getByAddress(ByteBuffer.allocate(4).putInt(bcast).array())
            }).distinct()
            main.post { log("LAN broadcasting to ${targets.joinToString { it.hostAddress ?: "?" }}") }
        }
        override fun onLost(n: Network) { close(); targets = emptyList(); main.post { onUp(false); log("LAN: Wi-Fi lost") } }
    }

    fun start() {
        // Many phones drop incoming broadcast frames without this lock.
        lock = wifi.createMulticastLock("nerv-sos").apply { setReferenceCounted(false); acquire() }
        // NetworkRequest defaults to requiring INTERNET; remove it so offline hotspots/APs qualify.
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        cm.registerNetworkCallback(req, callback)
    }

    private fun open(n: Network) {
        close()
        val s = try {
            DatagramSocket(null).apply { reuseAddress = true; broadcast = true; bind(InetSocketAddress(PORT)) }
                .also { n.bindSocket(it) } // Android may not route via a no-internet Wi-Fi unless bound explicitly
        } catch (e: IOException) {
            main.post { log("LAN: socket failed: ${e.message}") }; return
        }
        if (targets.isEmpty()) targets = listOf(ALL)
        sock = s
        main.post { onUp(true); log("LAN up on Wi-Fi network $n") }
        thread(isDaemon = true, name = "lan-rx") {
            val buf = ByteArray(8192)
            while (!s.isClosed) {
                try {
                    val dp = DatagramPacket(buf, buf.size)
                    s.receive(dp)
                    val data = dp.data.copyOf(dp.length)
                    val from = dp.address?.hostAddress
                    main.post { onBytes(data, "LAN from $from") }
                } catch (e: IOException) { break }
            }
        }
    }

    fun send(b: ByteArray) = io.execute {
        val s = sock ?: return@execute
        for (t in targets) try { s.send(DatagramPacket(b, b.size, t, PORT)) } catch (_: IOException) {}
    }

    private fun close() { sock?.close(); sock = null }

    fun stop() {
        runCatching { cm.unregisterNetworkCallback(callback) }
        close()
        lock?.release()
    }

    companion object {
        const val PORT = 47474
        private val ALL: InetAddress = InetAddress.getByAddress(byteArrayOf(-1, -1, -1, -1))
    }
}
