package com.nervtech.sos

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.nervtech.sos.core.SosAdvert
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Broadcasts a TEST advert with a throwaway key, so no relay or phone can take it for an SOS. Nothing goes to the mesh. */
@RunWith(AndroidJUnit4::class)
class BleSosDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** Needs a second radio answering with the same test key; skipped after 25 s without one. */
    @Test fun broadcastsUntilConfirmed() {
        // In front, as the phone may freeze a background process that has no foreground service.
        val activity: Activity = instrumentation.startActivitySync(
            Intent(instrumentation.targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        try { broadcast() } finally { activity.finish() }
    }

    private fun broadcast() {
        val key = ByteArray(32) { 0x11 }
        val states = mutableListOf<Pair<Long, String>>()
        val t0 = SystemClock.elapsedRealtime()
        lateinit var ble: BleSos
        instrumentation.runOnMainSync {
            ble = BleSos(instrumentation.targetContext, key) { synchronized(states) { states += SystemClock.elapsedRealtime() - t0 to it } }
            ble.start(SosAdvert.encode(0xABCDEF, 12345, 17_003286, 81_766957, SosAdvert.FLAG_POSITION, key), System.currentTimeMillis() + 60_000)
        }
        fun seen(s: String) = synchronized(states) { states.any { it.second == s } }
        while (SystemClock.elapsedRealtime() - t0 < 25_000 && !seen("Relay confirmed")) SystemClock.sleep(50)
        instrumentation.runOnMainSync { ble.stop() }
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "\nstates (ms after start): $states") })
        assertEquals("Broadcasting to relays", synchronized(states) { states.first().second })
        assumeTrue("no test relay answered", seen("Relay confirmed"))
    }
}
