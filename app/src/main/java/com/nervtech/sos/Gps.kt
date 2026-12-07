package com.nervtech.sos

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import com.nervtech.sos.core.Loc

/**
 * Warms up a position while the user screen is visible, so an SOS never waits for a fix.
 * GPS works without internet; a cold start offline can take a minute or more, and indoors may fail.
 */
@SuppressLint("StaticFieldLeak", "MissingPermission") // application context only; every call is wrapped for a denied permission
object Gps {
    private var lm: LocationManager? = null
    private var best: Location? = null
    var onFix: (Loc) -> Unit = {}

    private val listener = object : LocationListener {
        override fun onLocationChanged(l: Location) = offer(l)
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("needed below API 29") override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    fun start(ctx: Context) {
        if (lm != null) return
        val m = ctx.applicationContext.getSystemService(LocationManager::class.java)
        var any = false
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            runCatching {
                m.getLastKnownLocation(p)?.let(::offer)
                m.requestLocationUpdates(p, 5_000L, 0f, listener)
                any = true
            }
        }
        if (any) lm = m // otherwise (no permission yet) the next start() retries
    }

    fun stop() {
        lm?.removeUpdates(listener)
        lm = null
    }

    fun current(): Loc? = best?.let(::toLoc)

    // Newer wins unless it is much less accurate than a still-recent fix (network fix replacing GPS).
    private fun offer(l: Location) {
        val b = best
        if (b != null && (l.time < b.time || (l.accuracy > b.accuracy * 3 && l.time - b.time < 30_000))) return
        best = l
        onFix(toLoc(l))
    }

    private fun toLoc(l: Location) = Loc(l.latitude, l.longitude, l.accuracy.toInt(), l.time)
}
