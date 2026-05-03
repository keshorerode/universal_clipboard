package com.kesho.linksync.core.sync

import android.util.Log
import com.kesho.linksync.network.TcpClient
import com.kesho.linksync.network.BluetoothClient
import com.kesho.linksync.network.ClipboardUpdateParams
import com.kesho.linksync.network.ConnectionState
import kotlinx.coroutines.*
import java.security.MessageDigest
import java.util.UUID

/**
 * SyncManager handles the Phone -> PC transmission queue.
 * It ensures that text copied while disconnected is buffered and sent on reconnect.
 */
object SyncManager {
    private const val TAG = "SyncManager"
    private const val MAX_QUEUE_SIZE = 50

    private var tcpClient: TcpClient? = null
    private var bluetoothClient: BluetoothClient? = null
    private var deviceId: String = "self"
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    
    private val pendingQueue = mutableListOf<String>()
    private val queueLock = Any()

    fun initialize(tcp: TcpClient, ble: BluetoothClient, id: String) {
        this.tcpClient = tcp
        this.bluetoothClient = ble
        this.deviceId = id
        Log.i(TAG, "SyncManager initialized with TCP and BLE clients (deviceId=$id)")
    }

    /**
     * Call when a connection is restored to flush pending items.
     */
    fun onConnectionRestored() {
        scope.launch {
            flushQueue()
        }
    }

    suspend fun sendTextToPC(text: String) {
        val hash = sha256(text)
        val params = ClipboardUpdateParams(
            content = text,
            hash = hash,
            timestamp = System.currentTimeMillis(),
            mime = "text/plain",
            origin_device = deviceId
        )

        val isConnected = (tcpClient?.connectionState?.value is ConnectionState.Connected) ||
                          (bluetoothClient?.connectionState?.value is ConnectionState.Connected)

        if (isConnected) {
            transmit(params)
        } else {
            Log.i(TAG, "📋 Queuing clipboard text (disconnected): ${hash.take(8)}")
            synchronized(queueLock) {
                if (pendingQueue.size >= MAX_QUEUE_SIZE) {
                    pendingQueue.removeAt(0)
                }
                pendingQueue.add(text)
            }
        }
    }

    private suspend fun flushQueue() {
        val items = synchronized(queueLock) {
            val copy = pendingQueue.toList()
            pendingQueue.clear()
            copy
        }

        if (items.isNotEmpty()) {
            Log.i(TAG, "🔄 Flushing ${items.size} queued items to PC")
            items.forEach { text ->
                val params = ClipboardUpdateParams(
                    content = text,
                    hash = sha256(text),
                    timestamp = System.currentTimeMillis(),
                    mime = "text/plain",
                    origin_device = deviceId
                )
                transmit(params)
                delay(200) // Small gap to avoid flooding
            }
        }
    }

    private suspend fun transmit(params: ClipboardUpdateParams) {
        var success = false
        
        // Priority 1: Wi-Fi (TCP)
        if (tcpClient?.connectionState?.value is ConnectionState.Connected) {
            try {
                tcpClient?.sendClipboardUpdate(params)
                Log.d(TAG, "✅ [SYNC-OUT] Sent via TCP")
                success = true
            } catch (e: Exception) {
                Log.w(TAG, "⚠️ TCP transmission failed, attempting fallback to Bluetooth: ${e.message}")
            }
        } 
        
        // Priority 2: Bluetooth (Try if TCP failed or is disconnected)
        if (!success && bluetoothClient?.connectionState?.value is ConnectionState.Connected) {
            try {
                bluetoothClient?.sendClipboardUpdate(params)
                Log.d(TAG, "✅ [SYNC-OUT] Sent via Bluetooth (Reliability Fallback)")
                success = true
            } catch (e: Exception) {
                Log.e(TAG, "❌ Bluetooth fallback failed: ${e.message}")
            }
        }

        if (!success) {
            // Re-queue if everything failed
            Log.w(TAG, "⌛ Both TCP and BT failed. Re-queuing clipboard item.")
            synchronized(queueLock) {
                pendingQueue.add(params.content)
            }
        }
    }

    private fun sha256(text: String): String {
        return MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }
}
