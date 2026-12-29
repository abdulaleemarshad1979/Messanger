package com.nervtech.probe

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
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
import android.content.pm.PackageManager
import android.net.wifi.aware.WifiAwareManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.nio.ByteBuffer

// Bluetooth 1M against Coded (long range) PHY, by advertising only: no connection, so it can be walked apart.

private const val COMPANY = 0xFFFF // the id set aside for testing
private const val MAGIC = 0x4E.toByte()
private const val SEQ_MS = 200L // each number is on air for about two 100 ms adverts
private const val WINDOW_MS = 5000L

private fun adapter(ctx: Context) = ctx.getSystemService(BluetoothManager::class.java).adapter

/** What this phone says it can do. A "true" for Coded PHY still has to be proven by [bleReceive]. */
fun radioCaps(ctx: Context, say: (String) -> Unit) {
    fun line(name: String, value: () -> Any?) = say("CAPS $name=" + runCatching { value() }.getOrElse { "error: $it" })
    val bt = adapter(ctx)
    val pm = ctx.packageManager
    line("phone") { "${Build.MANUFACTURER} ${Build.MODEL} sdk=${Build.VERSION.SDK_INT}" }
    // These answer false while Bluetooth is off.
    line("bluetooth_on") { bt?.isEnabled }
    line("coded_phy") { bt?.isLeCodedPhySupported }
    line("phy_2m") { bt?.isLe2MPhySupported }
    line("extended_advertising") { bt?.isLeExtendedAdvertisingSupported }
    line("max_advert_bytes") { bt?.leMaximumAdvertisingDataLength }
    line("several_advert_sets") { bt?.isMultipleAdvertisementSupported }
    line("wifi_aware") { pm.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE) }
    line("wifi_aware_available_now") { ctx.getSystemService(WifiAwareManager::class.java)?.isAvailable ?: false }
    if (Build.VERSION.SDK_INT >= 28) line("wifi_rtt") { pm.hasSystemFeature(PackageManager.FEATURE_WIFI_RTT) }
}

/** Advertises numbered packets on each of [phy] ("1m", "coded" or "both"). Returns how to stop. */
@SuppressLint("MissingPermission")
fun bleAdvertise(ctx: Context, phy: String, say: (String) -> Unit): () -> Unit {
    val bt = adapter(ctx)
    val advertiser = bt?.bluetoothLeAdvertiser
    if (advertiser == null || !bt.isLeExtendedAdvertisingSupported) {
        say("FAILED no extended advertising here (or Bluetooth is off)")
        return {}
    }
    // 4 bytes go to the length, type and company of the data field.
    val size = minOf(200, bt.leMaximumAdvertisingDataLength - 4)
    val handler = Handler(Looper.getMainLooper())
    val started = SystemClock.elapsedRealtime()
    fun data(): AdvertiseData {
        val seq = ((SystemClock.elapsedRealtime() - started) / SEQ_MS).toInt()
        val bytes = ByteArray(size).also { ByteBuffer.wrap(it).put(MAGIC).putInt(seq) }
        return AdvertiseData.Builder().addManufacturerData(COMPANY, bytes).build()
    }
    val sets = ArrayList<AdvertisingSet>()
    val callbacks = ArrayList<AdvertisingSetCallback>()
    val wanted = listOf("1m" to BluetoothDevice.PHY_LE_1M, "coded" to BluetoothDevice.PHY_LE_CODED)
        .filter { phy == "both" || phy == it.first }
    for ((name, value) in wanted) {
        if (value == BluetoothDevice.PHY_LE_CODED && !bt.isLeCodedPhySupported) {
            say("FAILED coded: this phone says it has no Coded PHY")
            continue
        }
        val callback = object : AdvertisingSetCallback() {
            override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) {
                if (set == null || status != ADVERTISE_SUCCESS) return say("FAILED $name advertising, status $status")
                sets += set
                say("BLE sending phy=$name bytes=$size tx_power_dbm=$txPower")
            }
        }
        val parameters = AdvertisingSetParameters.Builder()
            .setLegacyMode(false).setConnectable(false).setScannable(false)
            .setPrimaryPhy(value).setSecondaryPhy(value)
            .setInterval(AdvertisingSetParameters.INTERVAL_LOW)
            .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH)
            .build()
        advertiser.startAdvertisingSet(parameters, data(), null, null, null, callback, handler)
        callbacks += callback
    }
    handler.post(object : Runnable {
        override fun run() {
            sets.forEach { it.setAdvertisingData(data()) }
            handler.postDelayed(this, SEQ_MS)
        }
    })
    return {
        handler.removeCallbacksAndMessages(null)
        callbacks.forEach { runCatching { advertiser.stopAdvertisingSet(it) } }
    }
}

/** Counts what arrives from [bleAdvertise] and reports each PHY every 5 s. Returns how to stop. */
@SuppressLint("MissingPermission")
fun bleReceive(ctx: Context, say: (String) -> Unit): () -> Unit {
    val bt = adapter(ctx)
    val scanner = bt?.bluetoothLeScanner
    if (scanner == null) {
        say("FAILED Bluetooth is off")
        return {}
    }
    if (!bt.isLeCodedPhySupported) say("FAILED coded: this phone says it cannot hear Coded PHY")
    val handler = Handler(Looper.getMainLooper())
    val started = SystemClock.elapsedRealtime()
    val heard = mapOf("1m" to PhyWindow(), "coded" to PhyWindow())
    val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val bytes = result.scanRecord?.getManufacturerSpecificData(COMPANY) ?: return
            if (bytes.size < 5 || bytes[0] != MAGIC) return
            val name = if (result.primaryPhy == BluetoothDevice.PHY_LE_CODED) "coded" else "1m"
            heard.getValue(name).add(ByteBuffer.wrap(bytes, 1, 4).int, result.rssi, SystemClock.elapsedRealtime())
        }
        override fun onScanFailed(errorCode: Int) = say("FAILED scan, code $errorCode")
    }
    val filter = ScanFilter.Builder().setManufacturerData(COMPANY, byteArrayOf(MAGIC)).build()
    val settings = ScanSettings.Builder()
        .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
        .setLegacy(false).setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED)
        .build()
    scanner.startScan(listOf(filter), settings, callback)
    handler.postDelayed(object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            heard.forEach { (name, w) -> say("BLE t=${(now - started) / 1000}s phy=$name ${w.report(now, (WINDOW_MS / SEQ_MS).toInt())}") }
            handler.postDelayed(this, WINDOW_MS)
        }
    }, WINDOW_MS)
    return {
        handler.removeCallbacksAndMessages(null)
        runCatching { scanner.stopScan(callback) }
    }
}
