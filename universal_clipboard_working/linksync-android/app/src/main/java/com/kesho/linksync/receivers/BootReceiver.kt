package com.kesho.linksync.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.kesho.linksync.services.LinkSyncService

class BootReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "BootReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || 
            intent.action == "android.intent.action.QUICKBOOT_POWERON") {
            
            Log.i(TAG, "Device booted, starting LinkSync background service (integrated sync)...")
            
            val serviceIntent = Intent(context, LinkSyncService::class.java)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }

            // 🛡️ Also restart the VPN service if permission is granted
            if (com.kesho.linksync.features.vpn.VpnConnectionManager.isVpnPermissionGranted(context)) {
                Log.i(TAG, "VPN permission granted, auto-starting ClipSyncVpnService...")
                com.kesho.linksync.features.vpn.ClipSyncVpnService.start(context)
            }
        }
    }
}
