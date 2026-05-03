package com.kesho.linksync.features.vpn

import android.app.*
import android.content.*
import android.net.VpnService
import android.os.*
import android.util.Log
import androidx.core.app.NotificationCompat
import com.kesho.linksync.core.sync.SyncManager
import kotlinx.coroutines.*

/**
 * ClipSyncVpnService establishes a fake local VPN tunnel to keep the app active
 * and monitors the clipboard for Phone -> PC synchronization.
 */
class ClipSyncVpnService : VpnService() {

    companion object {
        private const val TAG = "ClipSyncVpnService"
        const val NOTIFICATION_ID = 2001
        const val CHANNEL_ID = "linksync_vpn_channel"
        
        const val ACTION_START_VPN = "com.kesho.linksync.START_VPN"
        const val ACTION_STOP_VPN = "com.kesho.linksync.STOP_VPN"
        const val ACTION_UPDATE_STATUS = "com.kesho.linksync.UPDATE_STATUS"
        const val EXTRA_IS_CONNECTED = "is_connected"

        fun start(context: Context) {
            val intent = Intent(context, ClipSyncVpnService::class.java).apply {
                action = ACTION_START_VPN
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, ClipSyncVpnService::class.java).apply {
                action = ACTION_STOP_VPN
            }
            context.startService(intent)
        }

        fun updateStatus(context: Context, isConnected: Boolean) {
            val intent = Intent(context, ClipSyncVpnService::class.java).apply {
                action = ACTION_UPDATE_STATUS
                putExtra(EXTRA_IS_CONNECTED, isConnected)
            }
            context.startService(intent)
        }
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private lateinit var clipboardWatcher: ClipboardWatcher
    private var isConnected = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        clipboardWatcher = ClipboardWatcher(this) { text ->
            scope.launch {
                SyncManager.sendTextToPC(text)
            }
        }
    }

    private var isTunnelEstablished = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        Log.d(TAG, "onStartCommand: action=$action")

        if (action == ACTION_STOP_VPN) {
            Log.i(TAG, "Stopping VPN service...")
            clipboardWatcher.stop()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (action == ACTION_UPDATE_STATUS) {
            isConnected = intent.getBooleanExtra(EXTRA_IS_CONNECTED, false)
            Log.d(TAG, "Status Update: isConnected=$isConnected")
        }

        // 🛡️ CRITICAL FIX: Always re-call startForeground.
        // On some Samsung devices, using only notify() for updates can cause the system 
        // to hide the foreground icon if it deems the updates suspicious or too frequent.
        if (!isTunnelEstablished) {
            Log.i(TAG, "Initializing VPN tunnel...")
            if (establishTunnel()) {
                isTunnelEstablished = true
            }
        }

        val notification = buildNotification(isConnected)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            Log.d(TAG, "✅ startForeground called successfully (Connected=$isConnected)")
        } catch (e: Exception) {
            Log.e(TAG, "❌ Failed to start foreground service: ${e.message}")
        }
        
        clipboardWatcher.start()
        return START_STICKY
    }

    override fun onDestroy() {
        clipboardWatcher.stop()
        scope.cancel()
        super.onDestroy()
    }

    override fun onRevoke() {
        Log.w(TAG, "VPN permission revoked by user")
        clipboardWatcher.stop()
        stopSelf()
    }

    private fun establishTunnel(): Boolean {
        return try {
            val pfd = Builder()
                .addAddress("10.0.0.2", 32)
                .addRoute("10.0.0.0", 32)
                .setSession("LinkSync Clipboard Monitor")
                .setBlocking(false)
                .establish()
            
            if (pfd != null) {
                Log.i(TAG, "Fake VPN tunnel established (10.0.0.2)")
                true
            } else {
                Log.w(TAG, "Failed to establish VPN: Another VPN may be active")
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Establish VPN Error: ${e.message}")
            false
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "LinkSync VPN Status",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                setShowBadge(true)
                description = "Shows if LinkSync is watching for clipboard copies"
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(isConnected: Boolean): Notification {
        val title = if (isConnected) "LinkSync is connected" else "LinkSync"
        val text = if (isConnected) "Clipboard Active" else "Disconnected"
        
        // Use the app's own icon for better stability in the status bar
        val icon = com.kesho.linksync.R.drawable.ic_launcher_foreground

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(icon)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setSilent(false)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(isConnected: Boolean) {
        val notification = buildNotification(isConnected)
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
    }
}
