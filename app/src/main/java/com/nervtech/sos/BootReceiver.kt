package com.nervtech.sos

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/**
 * Restarts relaying after a reboot or app update, so nobody has to open the app again.
 * Android sends nothing to an app that was never opened or was force-stopped.
 * connectedDevice is one of the foreground service types Android 15 still allows from boot.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        Mesh.init(ctx)
        if (!Mesh.relayEnabled) return
        runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, MeshService::class.java)) }
            .onFailure { Mesh.log("Could not restart relay: ${it.message}") }
    }
}
