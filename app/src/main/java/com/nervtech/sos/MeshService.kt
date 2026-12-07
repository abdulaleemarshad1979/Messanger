package com.nervtech.sos

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/** Keeps the radios and relay running with the screen off or the app closed, logged in or not. */
class MeshService : Service() {
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Mesh.init(this)
        val n = NotificationCompat.Builder(this, Mesh.CH_SERVICE)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Nerv SOS active")
            .setContentText(
                when {
                    !Mesh.loggedIn.value -> "Relaying SOS for nearby phones"
                    Mesh.role == Mesh.Role.ADMIN -> "Listening for SOS and relaying"
                    else -> "Ready to send and relay SOS"
                }
            )
            .setOngoing(true)
            .setContentIntent(openApp(this))
            .build()
        // Android 12+ may refuse this when the system restarts a killed service: stop cleanly instead of crashing.
        runCatching {
            ServiceCompat.startForeground(
                this, 1, n, if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
            )
        }.onFailure {
            Mesh.log("Relay could not restart: ${it.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        // Measured cost goes into the battery column of the experiment sheet (spec §20).
        if (wake == null) wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nerv:mesh").apply { acquire() }
        Mesh.start()
        return START_STICKY
    }

    override fun onDestroy() {
        Mesh.stop()
        wake?.release(); wake = null
        super.onDestroy()
    }

    companion object {
        fun openApp(ctx: Context): PendingIntent = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
