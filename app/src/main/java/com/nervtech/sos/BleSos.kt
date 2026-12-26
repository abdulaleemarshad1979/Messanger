package com.nervtech.sos

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import androidx.compose.runtime.mutableStateOf
import com.nervtech.sos.core.RelayLink
import com.nervtech.sos.core.RelayWire
import com.nervtech.sos.core.SosAdvert

/**
 * Everything said to and heard from IoT relays without connecting (docs/RELAY_BLE.md): the one scan, the presence
 * advert, and one more advert carrying the SOS or a frame of [link]. Every failure just shows in [state] or [problem]
 * and is retried: the mesh never depends on this. Main thread only.
 */
@SuppressLint("MissingPermission", "StaticFieldLeak") // SecurityException is caught; holds applicationContext only
class BleSos(private val ctx: Context, private val key: ByteArray, private val log: (String) -> Unit) {
    /** Frames waiting to be sent: add to it, then [poll]. */
    val link = RelayLink(System::currentTimeMillis)
    /** A frame addressed to this phone. */
    var onFrame: (RelayWire.Frame) -> Unit = {}
    /** A relay has taken the TEXT with this id. */
    var onTaken: (String) -> Unit = {}

    private var me: Long? = null // phone id while logged in: presence is advertised
    private var admin = false
    private var presence: ByteArray? = null
    private var presenceAt = 0L

    private var sos: ByteArray? = null
    private var until = 0L

    /** One advertising set. */
    private inner class Advert {
        private var callback: AdvertisingSetCallback? = null
        private var set: AdvertisingSet? = null
        private var data: ByteArray? = null
        private var legacy = true
        private var retryAt = 0L
        var failed = false

        fun show(adapter: BluetoothAdapter, bytes: ByteArray?, isLegacy: Boolean, interval: Int) {
            if (bytes == null) return stop()
            if (callback != null && legacy == isLegacy) {
                if (data.contentEquals(bytes)) return
                if (isLegacy) { // pieces rotate inside the running set
                    set?.let { it.setAdvertisingData(advertiseData(bytes)); data = bytes }
                    return
                }
            }
            stop()
            if (SystemClock.elapsedRealtime() < retryAt) return
            val advertiser = adapter.bluetoothLeAdvertiser ?: return trouble("Relay broadcast not supported on this phone")
            val cb = object : AdvertisingSetCallback() {
                override fun onAdvertisingSetStarted(advertisingSet: AdvertisingSet?, txPower: Int, status: Int) {
                    if (callback !== this) return
                    if (status == ADVERTISE_SUCCESS) {
                        set = advertisingSet
                        failed = false
                        problem.value = ""
                        if (sos != null && this@Advert === talk) set("Broadcasting to relays")
                        return
                    }
                    stop()
                    failed = true
                    if (!isLegacy) noExtended = true // fall back to pieces at once
                    else {
                        retryAt = SystemClock.elapsedRealtime() + RETRY_MS
                        trouble("Relay broadcast failed (code $status), retrying")
                    }
                }
            }
            val parameters = AdvertisingSetParameters.Builder()
                .setLegacyMode(isLegacy)
                .setConnectable(false)
                .setScannable(false)
                .setInterval(interval)
                .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH)
                .build()
            advertiser.startAdvertisingSet(parameters, advertiseData(bytes), null, null, null, cb, main)
            callback = cb
            data = bytes
            legacy = isLegacy
        }

        fun stop() {
            // Stopping throws when Bluetooth is already off.
            callback?.let { cb ->
                runCatching { ctx.getSystemService(BluetoothManager::class.java).adapter?.bluetoothLeAdvertiser?.stopAdvertisingSet(cb) }
            }
            callback = null
            set = null
            data = null
        }

        private fun advertiseData(bytes: ByteArray) = AdvertiseData.Builder().addServiceData(SERVICE, bytes).build()
    }

    private val beacon = Advert()
    private val talk = Advert()
    private var noExtended = false
    private var scanning: ScanCallback? = null
    private var scanMode = 0
    private var scanStarted = -SCAN_GAP_MS // elapsed time; Android blocks an app that starts scans too often
    private var scanRetryAt = 0L
    private val joiner = RelayWire.Joiner()
    private val main = Handler(Looper.getMainLooper())
    private val loop = Runnable { poll() }

    /** [phone] while logged in, else null. Forgets what was waiting to be sent. */
    fun identity(phone: Long?, isAdmin: Boolean) {
        stop()
        link.clear()
        me = phone
        admin = isAdmin
        presence = null
        poll()
    }

    /** Broadcast the SOS advert [data] until confirmed, [stop] or [deadline]. */
    fun start(data: ByteArray, deadline: Long) {
        sos = data
        until = deadline
        state.value = ""
        talk.stop()
        poll()
    }

    /** Ends the SOS broadcast; presence and messages go on. */
    fun stop() {
        sos = null
        state.value = ""
        talk.stop()
        poll()
    }

    fun close() {
        me = null
        sos = null
        link.clear()
        state.value = ""
        halt()
        main.removeCallbacks(loop)
    }

    /** Called every few seconds, and by its own faster timer while there is something to do. */
    fun poll() {
        if (sos != null && System.currentTimeMillis() > until) {
            sos = null
            set("Relay broadcast ended - no relay confirmed")
        }
        if (me == null && sos == null && link.idle) {
            halt()
            main.removeCallbacks(loop)
            problem.value = ""
            return
        }
        runCatching {
            val adapter: BluetoothAdapter? = ctx.getSystemService(BluetoothManager::class.java).adapter
            if (adapter == null || !adapter.isEnabled) {
                halt()
                trouble("Relay broadcast waiting - Bluetooth is off")
            } else {
                scan(adapter)
                advertise(adapter)
            }
        }.onFailure {
            scanRetryAt = SystemClock.elapsedRealtime() + RETRY_MS
            trouble(if (it is SecurityException) "Relay broadcast blocked - Bluetooth permission missing" else "Relay broadcast failed: ${it.message}")
        }
        main.removeCallbacks(loop)
        main.postDelayed(loop, if (sos == null && link.idle) IDLE_STEP_MS else STEP_MS)
    }

    private fun advertise(adapter: BluetoothAdapter) {
        val data = sos
        if (data != null) {
            link.interrupt()
            talk.show(adapter, data, true, AdvertisingSetParameters.INTERVAL_LOW)
        } else {
            val frame = link.current()
            val extended = frame != null && !noExtended && adapter.isLeExtendedAdvertisingSupported &&
                adapter.leMaximumAdvertisingDataLength >= frame.size + AD_HEADER
            val bytes = if (frame == null || extended) frame else RelayWire.pieces(frame).let {
                it[(SystemClock.elapsedRealtime() / PIECE_MS % it.size).toInt()]
            }
            talk.show(adapter, bytes, !extended, AdvertisingSetParameters.INTERVAL_LOW)
        }
        // Few phones have many advertising sets to spare: the SOS or message goes before presence.
        if (talk.failed && (data != null || !link.idle)) return beacon.stop()
        val phone = me ?: return beacon.stop()
        val now = SystemClock.elapsedRealtime()
        if (presence == null || now - presenceAt > PRESENCE_REFRESH_MS) {
            presence = RelayWire.presence(phone, System.currentTimeMillis() / 1000, admin, key)
            presenceAt = now
        }
        beacon.show(adapter, presence, true, PRESENCE_INTERVAL)
    }

    private fun scan(adapter: BluetoothAdapter) {
        val now = SystemClock.elapsedRealtime()
        val mode = if (sos == null && link.idle) ScanSettings.SCAN_MODE_BALANCED else ScanSettings.SCAN_MODE_LOW_LATENCY
        // Android quietly slows a scan that runs for long, so it is restarted now and then.
        if (scanning != null && scanMode == mode && now - scanStarted < SCAN_RENEW_MS) return
        if (now - scanStarted < SCAN_GAP_MS || now < scanRetryAt) return
        val scanner = adapter.bluetoothLeScanner ?: return
        stopScan()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                result.scanRecord?.getServiceData(SERVICE)?.let(::heard)
            }
            override fun onScanFailed(errorCode: Int) {
                if (scanning !== this) return
                scanning = null
                scanRetryAt = SystemClock.elapsedRealtime() + RETRY_MS
                log("Relay scan failed (code $errorCode)")
            }
        }
        // Only what relays say. setServiceUuid would not match an advert that carries only service data.
        fun filter(type: Int, mask: Int) = ScanFilter.Builder()
            .setServiceData(SERVICE, byteArrayOf(type.toByte()), byteArrayOf(mask.toByte())).build()
        val filters = listOf(
            filter(SosAdvert.TYPE_CONFIRM.toInt(), 0xFF), filter(RelayWire.TYPE_FRAME_CONFIRM.toInt(), 0xFF),
            filter(RelayWire.TYPE_PIECE.toInt(), 0xFF), filter(0x10, 0xF0),
        )
        // Not legacy only: whole frames come in extended adverts.
        val settings = ScanSettings.Builder().setScanMode(mode).setLegacy(false).setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED).build()
        scanStarted = now
        scanner.startScan(filters, settings, cb)
        scanning = cb
        scanMode = mode
    }

    /** Untrusted: every kind is checked against its tag. */
    private fun heard(b: ByteArray) {
        val first = b.firstOrNull() ?: return
        when (first) {
            SosAdvert.TYPE_CONFIRM -> {
                val mine = sos ?: return
                if (!SosAdvert.confirms(b, mine, key)) return
                stop()
                set("Relay confirmed")
            }
            RelayWire.TYPE_FRAME_CONFIRM -> {
                val id = RelayWire.confirmedId(b, key) ?: return
                link.confirmed(id)?.let { onTaken(it) }
                poll()
            }
            RelayWire.TYPE_PIECE -> joiner.add(b)?.let(::frame)
            else -> frame(b)
        }
    }

    private fun frame(b: ByteArray) {
        val phone = me ?: return
        val f = RelayWire.decode(b, key) ?: return
        val now = System.currentTimeMillis() / 1000
        if (f.snd == phone || f.time > now + CLOCK_SKEW_S || now > f.time + RelayWire.TTL_S + CLOCK_SKEW_S) return
        if (f.rcv != phone && !(admin && f.rcv == RelayWire.ADMIN)) return
        onFrame(f)
        poll()
    }

    private fun stopScan() {
        scanning?.let { cb ->
            runCatching { ctx.getSystemService(BluetoothManager::class.java).adapter?.bluetoothLeScanner?.stopScan(cb) }
        }
        scanning = null
    }

    private fun halt() {
        beacon.stop()
        talk.stop()
        stopScan()
    }

    /** Shown with the SOS while one is active, otherwise with the messages. */
    private fun trouble(s: String) {
        if (sos != null) set(s)
        if (problem.value == s) return
        problem.value = s
        log(s)
    }

    private fun set(s: String) {
        if (state.value == s) return
        state.value = s
        log(s)
    }

    companion object {
        /** Shown under the SOS status; empty when there is nothing to say. */
        val state = mutableStateOf("")
        /** Why messages cannot go through relays right now; usually empty. */
        val problem = mutableStateOf("")
        // Not assigned by the Bluetooth SIG; the relay's BLE driver must use the same one.
        private val SERVICE = ParcelUuid.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
        private const val AD_HEADER = 4 // length, type and the 16-bit UUID before the service data
        private const val PRESENCE_INTERVAL = 8000 // units of 0.625 ms: 5 s
        private const val PRESENCE_REFRESH_MS = 5 * 60_000L
        private const val PIECE_MS = 300L
        private const val STEP_MS = 250L
        private const val IDLE_STEP_MS = 3_000L
        private const val RETRY_MS = 30_000L
        private const val SCAN_GAP_MS = 7_000L // at most 5 scan starts in 30 s are allowed
        private const val SCAN_RENEW_MS = 9 * 60_000L
        private const val CLOCK_SKEW_S = 120L
    }
}
