package com.kesho.linksync

import android.app.Application
import com.kesho.linksync.core.security.IdentityManager
import java.util.UUID

/**
 * Application class for LinkSync.
 *
 * Serves as the entry point for application-wide initialization.
 * Future modules (Room database, dependency injection, background
 * services) will be initialized here to ensure they are available
 * before any Activity or Service starts.
 */
class LinkSyncApp : Application() {

    // Global singleton for the identity and session
    lateinit var identityManager: IdentityManager
    private val runtimeSessionId = UUID.randomUUID().toString()

    // Global singleton for the network engine
    lateinit var tcpClient: com.kesho.linksync.network.TcpClient
    lateinit var bluetoothClient: com.kesho.linksync.network.BluetoothClient

    override fun onCreate() {
        super.onCreate()
        identityManager = IdentityManager(this)
        tcpClient = com.kesho.linksync.network.TcpClient(runtimeSessionId, identityManager)
        bluetoothClient = com.kesho.linksync.network.BluetoothClient(this, runtimeSessionId, identityManager)
        
        // Future Phase 2: Initialize Room database (sqlx equivalent on Android)
        // Future Phase 2: Initialize DI framework
    }
}
