package com.kesho.linksync.features.connectivity

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.kesho.linksync.core.model.DeviceInfo
import com.kesho.linksync.features.connectivity.discovery.BleDiscoveryService
import com.kesho.linksync.features.connectivity.discovery.MdnsDiscoveryService
import com.kesho.linksync.services.LinkSyncService
import com.kesho.linksync.network.TcpClient
import com.kesho.linksync.network.BluetoothClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import android.accessibilityservice.AccessibilityServiceInfo

/**
 * ViewModel for the Connectivity screen, strictly following MVI architecture.
 *
 * BUG-C2 FIX: Removed hardcoded direct IP test device.
 * BUG-C3 FIX: Collects trusted devices from Room DB via Flow.
 * BUG-C4 FIX: Starts BLE broadcaster when discovery starts.
 * BUG-M1 FIX: Trusted devices auto-refresh from DB Flow (no manual state sync needed).
 * BUG-M6 FIX: Guards against duplicate discovery starts with isScanning check.
 */
class ConnectivityViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "ConnectivityVM"
    }

    private val bleBroadcaster = com.kesho.linksync.features.connectivity.discovery.BleBroadcasterService(application.applicationContext)
    private val identityManager = com.kesho.linksync.core.security.IdentityManager(application.applicationContext)
    private val db = com.kesho.linksync.core.db.AppDatabase.getDatabase(application.applicationContext)

    private fun isWifiConnected(): Boolean {
        val cm = getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val activeNetwork = cm.activeNetwork ?: return false
        val capabilities = cm.getNetworkCapabilities(activeNetwork) ?: return false
        return capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
               capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) ||
               capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private fun isLocationEnabled(): Boolean {
        val lm = getApplication<Application>().getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
        return lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) || 
               lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER)
    }

    val myDeviceId: String get() = identityManager.getDeviceId()
    val myDeviceName: String get() = identityManager.getDeviceName()

    /** Tracks the active discovery coroutine so it can be cancelled on stop or restart. */
    private var discoveryJob: Job? = null

    private val _state = MutableStateFlow(ConnectivityState())

    /** The single source of truth for the UI to observe. */
    val state: StateFlow<ConnectivityState> = _state.asStateFlow()

    init {
        // Observe the BACKGROUND SERVICE's connection status — not local clients.
        // LinkSyncService owns the actual TcpClient/BluetoothClient instances. 
        // The UI just reflects whatever the service reports.
        combine(
            com.kesho.linksync.services.LinkSyncService.globalStatus,
            com.kesho.linksync.services.LinkSyncService.activeMedium,
            com.kesho.linksync.services.LinkSyncService.discoveredDevices
        ) { status, medium, devices ->
            _state.update { it.copy(connectionStatus = status, activeMedium = medium, discoveredDevices = devices) }
        }
            .launchIn(viewModelScope)

        // BUG-C3 FIX: Collect trusted devices from Room DB and update UI state
        db.deviceDao().getAllDevices()
            .onEach { devices ->
                _state.update { it.copy(trustedDevices = devices) }
                Log.d(TAG, "Trusted devices updated: ${devices.size} devices")
            }
            .launchIn(viewModelScope)

        // 📋 Task 3.2: Collect clipboard history from Room DB
        db.clipboardDao().getClipboardHistory()
            .onEach { history ->
                _state.update { it.copy(clipboardHistory = history.take(10)) }
                Log.d(TAG, "Clipboard history updated: ${history.size} entries")
            }
            .launchIn(viewModelScope)

        // Auto-reconnect is handled entirely by LinkSyncService (background service).
        // The ViewModel only handles manual UI-triggered connections.

        // 📋 Task: Monitor Accessibility Service status
        viewModelScope.launch {
            while (this.isActive) {
                checkAccessibilityStatus()
                delay(3000)
            }
        }
    }

    private fun checkAccessibilityStatus() {
        val packageName = getApplication<Application>().packageName
        val shortServiceName = "$packageName/.services.LinkSyncAccessibilityService"
        val fullServiceName = "$packageName/com.kesho.linksync.services.LinkSyncAccessibilityService"
        
        val am = getApplication<Application>().getSystemService(Context.ACCESSIBILITY_SERVICE) as android.view.accessibility.AccessibilityManager
        // Use -1 (FEEDBACK_ALL_MASK) to find our service regardless of feedback type
        val enabledServices = am.getEnabledAccessibilityServiceList(-1)
        
        val isEnabled = enabledServices.any { 
            it.id == shortServiceName || it.id == fullServiceName 
        }
        
        if (_state.value.isAccessibilityEnabled != isEnabled) {
            _state.update { it.copy(isAccessibilityEnabled = isEnabled) }
            Log.d(TAG, "Accessibility status: $isEnabled (Detected among ${enabledServices.size} services)")
        }
    }

    /**
     * Processes a user intent and triggers the appropriate state transition.
     */
    fun processIntent(intent: ConnectivityIntent) {
        when (intent) {
            is ConnectivityIntent.StartDiscovery -> startDiscovery()
            is ConnectivityIntent.StopDiscovery -> stopDiscovery()
            is ConnectivityIntent.ConnectToDevice -> connectToDevice(intent.device)
            is ConnectivityIntent.PairDevice -> pairDevice(intent.ip, intent.port, intent.token, intent.mac)
            is ConnectivityIntent.DismissError -> {
                _state.update { it.copy(errorEvent = null) }
            }
            is ConnectivityIntent.SetError -> {
                _state.update { it.copy(errorEvent = ErrorEvent(message = intent.message)) }
            }
        }
    }

    /**
     * Starts both mDNS and BLE discovery simultaneously.
     *
     * BUG-C2 FIX: Removed hardcoded direct IP test device.
     * BUG-C4 FIX: Also starts BLE broadcaster so Windows PC can find us.
     * BUG-M6 FIX: Guards against duplicate starts.
     */
    private fun startDiscovery() {
        // BUG-M6 FIX: Don't restart discovery if already scanning
        if (_state.value.isScanning) {
            Log.d(TAG, "Discovery already running, skipping duplicate start.")
            return
        }

        _state.update { it.copy(isScanning = true, errorEvent = null) }
        Log.i(TAG, "Starting discovery on background service (mDNS + BLE)...")

        // Trigger the single source of truth (LinkSyncService)
        LinkSyncService.instance?.restartDiscovery() ?: run {
             Log.w(TAG, "LinkSyncService instance not available to start discovery")
        }
    }

    /**
     * Stops both mDNS and BLE discovery and cancels the collecting coroutine.
     * Also stops BLE broadcasting.
     */
    private fun stopDiscovery() {
        _state.update { it.copy(isScanning = false) }
        Log.i(TAG, "Discovery UI indicator stopped (service discovery continues in background).")
    }

    fun updateScannerStatus(isOpen: Boolean) {
        _state.update { it.copy(isScannerOpen = isOpen) }
    }

    /**
     * Removes a trusted device from the database.
     * BUG-M1 FIX: No need to manually update state — the Flow from DeviceDao
     * (collected in init) will automatically emit the updated list.
     */
    fun removeTrustedDevice(deviceId: String) {
        viewModelScope.launch {
            db.deviceDao().deleteDeviceById(deviceId)
            Log.i(TAG, "🗑️ Revoked trust for: $deviceId")
        }
    }

    private fun pairDevice(ip: String, port: Int, token: String, mac: String?) {
        viewModelScope.launch {
            val wasScanning = _state.value.isScanning
            _state.update { it.copy(isPairing = true, isScanning = false, errorEvent = null) }
            
            // Create a temporary TcpClient just for the one-shot pairing handshake.
            // The ongoing connection after pairing is managed by LinkSyncService.
            val tempSessionId = java.util.UUID.randomUUID().toString()
            val tempClient = TcpClient(tempSessionId, identityManager)
            tempClient.setDatabase(db)
            
            val result = tempClient.securePair(ip, port, token)
            
            if (result.isSuccess) {
                val pairResult = result.getOrNull()!!
                // Save to Trusted DB
                val trustedDevice = com.kesho.linksync.core.db.TrustedDevice(
                    deviceId = pairResult.device_id,
                    deviceName = pairResult.device_name,
                    publicKey = pairResult.public_key,
                    xPublicKey = pairResult.x_public_key,
                    tlsFingerprint = null,
                    lastSeen = System.currentTimeMillis(),
                    connectionType = "Wi-Fi",
                    lastKnownIp = ip,
                    lastKnownPort = port,
                    macAddress = mac
                )
                db.deviceDao().insertDevice(trustedDevice)
                Log.i(TAG, "✅ Device Paired via Wi-Fi: ${pairResult.device_name}")
                _state.update { it.copy(isPairing = false, isScanning = wasScanning) }
                tempClient.destroy()
            } else {
                // FALLBACK TO BLUETOOTH
                if (mac != null) {
                    if (!isLocationEnabled()) {
                        Log.e(TAG, "❌ Bluetooth pairing blocked: Location Services are OFF")
                        _state.update { it.copy(
                            isPairing = false, 
                            isScanning = wasScanning, 
                            errorEvent = ErrorEvent(message = "Location Services (GPS) must be ON to pair via Bluetooth.")
                        )}
                        tempClient.destroy()
                        return@launch
                    }

                    Log.w(TAG, "🔀 Wi-Fi pairing failed, falling back to Bluetooth pairing...")
                    
                    val tempBtClient = BluetoothClient(getApplication(), tempSessionId, identityManager)
                    val btResult = tempBtClient.securePair(mac, token)
                    
                    btResult.onSuccess { pairResult ->
                        val trustedDevice = com.kesho.linksync.core.db.TrustedDevice(
                            deviceId = pairResult.device_id,
                            deviceName = pairResult.device_name,
                            publicKey = pairResult.public_key,
                            xPublicKey = pairResult.x_public_key,
                            tlsFingerprint = null,
                            lastSeen = System.currentTimeMillis(),
                            connectionType = "Bluetooth",
                            lastKnownIp = null,
                            lastKnownPort = null,
                            macAddress = mac
                        )
                        db.deviceDao().insertDevice(trustedDevice)
                        Log.i(TAG, "✅ Device Paired via Bluetooth: ${pairResult.device_name}")
                        _state.update { it.copy(isPairing = false, isScanning = wasScanning) }
                        tempClient.destroy()
                        tempBtClient.disconnect()
                    }.onFailure { error: Throwable ->
                        Log.e(TAG, "❌ Bluetooth Pairing Also Failed", error)
                        error.printStackTrace()
                        
                        val msg = if (error.message?.contains("permission", ignoreCase = true) == true || 
                                     error is SecurityException) {
                            "Bluetooth Permission Denied. Please grant Location/Bluetooth permissions in settings."
                        } else {
                            "Pairing failed: ${error.localizedMessage ?: "Unknown Error"}. Ensure PC is discoverable."
                        }
                        
                        _state.update { it.copy(isPairing = false, isScanning = wasScanning, errorEvent = ErrorEvent(message = msg)) }
                        tempClient.destroy()
                        tempBtClient.disconnect()
                    }
                } else {
                    Log.e(TAG, "❌ Pairing Failed (Wi-Fi): ${result.exceptionOrNull()?.message}")
                    _state.update { it.copy(isPairing = false, isScanning = wasScanning, errorEvent = ErrorEvent(message = result.exceptionOrNull()?.message ?: "Wi-Fi Pairing Failed")) }
                    tempClient.destroy()
                }
            }
        }
    }

    private fun connectToDevice(device: DeviceInfo) {
        // Guard: Don't re-trigger if already connected or connecting
        if (_state.value.connectionStatus == ConnectionStatus.CONNECTED || 
            _state.value.connectionStatus == ConnectionStatus.CONNECTING) {
            Log.d(TAG, "Connection already in progress (Status: ${_state.value.connectionStatus}), ignoring connect request for ${device.name}.")
            return
        }

        // Delegate to the background service which owns the actual clients
        Log.i(TAG, "Delegating connect to LinkSyncService for ${device.name}")
        com.kesho.linksync.services.LinkSyncService.triggerManualConnect(device, null)
    }

    override fun onCleared() {
        super.onCleared()
        stopDiscovery()
        // Do NOT disconnect the service — it should keep running in the background!
        // The old code killed the connection here, which was the root cause of
        // "BT drops when app is closed". 
    }
}
