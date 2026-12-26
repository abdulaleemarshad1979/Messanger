package com.nervtech.sos.core

import java.util.Locale

/** Sender position carried with an SOS as "lat,lon,accuracyMetres,fixTimeMillis". */
data class Loc(val lat: Double, val lon: Double, val accuracy: Int, val time: Long) {
    fun encode(): String = String.format(Locale.US, "%.6f,%.6f,%d,%d", lat, lon, accuracy, time)

    // accuracy 0: not known (an SOS from an IoT relay carries none)
    fun describe(now: Long) = String.format(
        Locale.US, "%.6f, %.6f (%sfix %d s old)", lat, lon, if (accuracy > 0) "±$accuracy m, " else "",
        ((now - time) / 1000).coerceAtLeast(0),
    )

    companion object {
        /** Comes off the radio: anything malformed or out of range is null. */
        fun parse(s: String): Loc? = runCatching {
            val (a, b, c, d) = s.split(",")
            Loc(a.toDouble(), b.toDouble(), c.toInt(), d.toLong()).takeIf { it.lat in -90.0..90.0 && it.lon in -180.0..180.0 }
        }.getOrNull()
    }
}
