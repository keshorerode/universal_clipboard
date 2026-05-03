package com.kesho.linksync

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.kesho.linksync.features.vpn.VpnConnectionManager
import com.kesho.linksync.features.vpn.ClipSyncVpnService
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.kesho.linksync.features.connectivity.ConnectivityScreen
import com.kesho.linksync.features.connectivity.ConnectivityViewModel
import com.kesho.linksync.services.LinkSyncService
import com.kesho.linksync.ui.theme.LinkSyncTheme

/**
 * Main entry point for the LinkSync Android app.
 *
 * This Activity hosts the root Compose UI and provides the ViewModel
 * to the ConnectivityScreen. It follows the single-Activity architecture
 * pattern recommended by Google for Jetpack Compose apps.
 */
class MainActivity : ComponentActivity() {

    private val connectivityViewModel: ConnectivityViewModel by viewModels()
    
    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            ClipSyncVpnService.start(this)
        } else {
            Toast.makeText(this, "VPN permission needed for reliable clipboard sync icon", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Start the background services so connections persist even when the UI is closed.
        // BootReceiver only fires on device reboot, so we must also start them here on first launch.
        
        // 1. Core Connection Service (Handles networking and clipboard sync together now)
        val serviceIntent = Intent(this, LinkSyncService::class.java)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }

        // 🛡️ Request VPN Permission for the status icon and persistence
        VpnConnectionManager.requestVpnPermissionAndStart(this, vpnPermissionLauncher)

        setContent {
            LinkSyncTheme {
                ConnectivityScreen(viewModel = connectivityViewModel)
            }
        }
    }
}
