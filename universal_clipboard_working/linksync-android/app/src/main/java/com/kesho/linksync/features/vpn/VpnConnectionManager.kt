package com.kesho.linksync.features.vpn

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.VpnService
import androidx.activity.result.ActivityResultLauncher
import android.util.Log

/**
 * VpnConnectionManager provides high-level control over the VPN status
 * and handles permission requests.
 */
object VpnConnectionManager {
    private const val TAG = "VpnConnectionManager"

    /**
     * Checks if VPN permission is already granted.
     * Starts the service if granted, otherwise launches permission dialog.
     */
    fun requestVpnPermissionAndStart(
        activity: Activity,
        launcher: ActivityResultLauncher<Intent>
    ) {
        val intent = VpnService.prepare(activity)
        if (intent != null) {
            Log.i(TAG, "VPN Permission required, launching dialog")
            launcher.launch(intent)
        } else {
            Log.i(TAG, "VPN Permission already granted, starting service")
            ClipSyncVpnService.start(activity)
        }
    }

    fun isVpnPermissionGranted(context: Context): Boolean {
        return VpnService.prepare(context) == null
    }

    private var lastStatusUpdate = 0L
    private const val DEBOUNCE_MILLIS = 2000L

    fun onPCConnected(context: Context) {
        val now = System.currentTimeMillis()
        if (now - lastStatusUpdate < DEBOUNCE_MILLIS) return
        
        Log.d(TAG, "PC Connected: Updating VPN status")
        ClipSyncVpnService.updateStatus(context, true)
        lastStatusUpdate = now
    }

    fun onPCDisconnected(context: Context) {
        val now = System.currentTimeMillis()
        if (now - lastStatusUpdate < DEBOUNCE_MILLIS) return

        Log.d(TAG, "PC Disconnected: Updating VPN status")
        ClipSyncVpnService.updateStatus(context, false)
        lastStatusUpdate = now
    }
}
