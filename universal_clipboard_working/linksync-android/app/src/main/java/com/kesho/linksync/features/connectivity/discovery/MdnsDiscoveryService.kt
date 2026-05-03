package com.kesho.linksync.features.connectivity.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.kesho.linksync.core.model.DeviceInfo
import com.kesho.linksync.core.model.DiscoverySource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * mDNS (Network Service Discovery) scanner for finding LinkSync PCs on the local Wi-Fi.
 *
 * This is Ashwin's Task 1.1. It uses Android's built-in [NsdManager] to discover
 * services advertised as `_linksync._tcp.` on the LAN. When Keshore's Windows
 * Rust server broadcasts its mDNS service (Task 1.3), this scanner will detect
 * it and extract the IP address, port, and TXT record metadata.
 *
 * **Design Decision:** We use the native `NsdManager` instead of a third-party
 * library like `dns-sd-kt` because it's built into Android (zero deps) and is
 * sufficient for our use case of discovering a single service type.
 *
 * **Integration Note (Task 1.4):** The discovered [DeviceInfo.ipAddress] from
 * this scanner is what Keshore's [TcpClient] needs. When the user taps a
 * discovered device, the ViewModel will pass this IP into `connectAndPing()`.
 *
 * @param context Application context for accessing [NsdManager] system service.
 */
class MdnsDiscoveryService(private val context: Context) {

    companion object {
        private const val TAG = "MdnsDiscovery"

        /**
         * The mDNS service type defined in TDD_Module_0.md Section 2.1.
         * NsdManager uses the format without `.local` — Android appends it internally.
         */
        private const val SERVICE_TYPE = "_linksync._tcp"
    }

    private var nsdManager: NsdManager? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: android.net.wifi.WifiManager.MulticastLock? = null
    @Volatile private var isSearching = false

    /** Thread-safe map of discovered devices, keyed by service name for deduplication. */
    private val discoveredDevicesMap = ConcurrentHashMap<String, DeviceInfo>()

    /** StateFlow emitting the latest list of discovered devices. */
    private val _devices = MutableStateFlow<List<DeviceInfo>>(emptyList())

    /** Maps mDNS service names to device IDs for cleanup onServiceLost. */
    private val serviceToIdMap = ConcurrentHashMap<String, String>()

    // BUG-M5 FIX: Queue resolve calls to avoid NsdManager concurrent resolve limitation
    private val resolveQueue = ConcurrentLinkedQueue<NsdServiceInfo>()
    @Volatile private var isResolving = false

    /**
     * Starts mDNS service discovery on the local Wi-Fi network.
     *
     * Returns a [Flow] that emits updated device lists whenever a new
     * LinkSync service is found or lost. The flow will continue emitting
     * until [stopDiscovery] is called.
     *
     * @return A cold Flow of discovered [DeviceInfo] lists.
     */
    fun startDiscovery(): Flow<List<DeviceInfo>> {
        // Stop any existing discovery to avoid leaking the previous listener
        stopDiscovery()

        nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        val manager = nsdManager ?: run {
            Log.e(TAG, "NsdManager not available on this device")
            return _devices.asStateFlow()
        }

        discoveredDevicesMap.clear()
        _devices.value = emptyList()

        discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                Log.i(TAG, "Discovery started for: $serviceType")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                Log.i(TAG, "Service found: ${serviceInfo.serviceName}")
                // BUG-M5 FIX: Queue resolves to avoid concurrent resolve failures
                resolveQueue.add(serviceInfo)
                processResolveQueue(manager)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                Log.w(TAG, "Service lost: ${serviceInfo.serviceName}")
                val deviceId = serviceToIdMap.remove(serviceInfo.serviceName)
                if (deviceId != null) {
                    discoveredDevicesMap.remove(deviceId)
                    _devices.value = discoveredDevicesMap.values.toList()
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Log.i(TAG, "Discovery stopped for: $serviceType")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.e(TAG, "Discovery start FAILED (error $errorCode) for: $serviceType")
                isSearching = false
                stopDiscovery()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.e(TAG, "Discovery stop FAILED (error $errorCode) for: $serviceType")
            }
        }

        // Acquire MulticastLock to ensure we can receive mDNS packets
        try {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
            multicastLock = wifiManager.createMulticastLock("LinkSyncMdnsLock").apply {
                setReferenceCounted(true)
                acquire()
            }
            Log.d(TAG, "MulticastLock ACQUIRED")
        } catch (e: Exception) {
            Log.w(TAG, "Could not acquire MulticastLock: ${e.message}")
        }

        // Verify it isn't already searching
        if (isSearching) {
            Log.d(TAG, "Discovery already in progress, skipping start request")
            return _devices.asStateFlow()
        }

        try {
            isSearching = true
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start discovery: ${e.message}")
            isSearching = false
            stopDiscovery()
        }
        return _devices.asStateFlow()
    }

    /**
     * BUG-M5 FIX: Processes the resolve queue one service at a time.
     * NsdManager on some Android versions can only handle one concurrent resolve.
     */
    @Synchronized
    private fun processResolveQueue(manager: NsdManager) {
        if (!isSearching || isResolving) return
        val next = resolveQueue.poll() ?: return
        isResolving = true
        resolveService(manager, next)
    }

    /**
     * Resolves a discovered NSD service to extract its host IP, port, and TXT records.
     */
    private fun resolveService(manager: NsdManager, serviceInfo: NsdServiceInfo) {
        manager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "Resolve FAILED for ${serviceInfo.serviceName} (error $errorCode)")
                // Common errors: 3 (FAILURE_ALREADY_ACTIVE), 4 (FAILURE_MAX_LIMIT)
                if (errorCode == 3) {
                    Log.w(TAG, "Resolve already active, re-queueing ${serviceInfo.serviceName}")
                    resolveQueue.add(serviceInfo)
                }
                isResolving = false
                processResolveQueue(manager)
            }

            override fun onServiceResolved(resolvedInfo: NsdServiceInfo) {
                val attributes = resolvedInfo.attributes
                val txtIp = attributes["ip"]?.decodeToString()
                
                val hostAddress = txtIp ?: resolvedInfo.host?.hostAddress ?: run {
                    isResolving = false
                    processResolveQueue(manager)
                    return
                }
                val port = resolvedInfo.port

                // Parse TXT records as defined in TDD_Module_0.md Section 2.1
                val deviceId = attributes["id"]?.decodeToString() ?: resolvedInfo.serviceName
                val deviceName = attributes["name"]?.decodeToString() ?: "LinkSync Device"
                val deviceOs = attributes["os"]?.decodeToString() ?: "unknown"
                val deviceVersion = attributes["version"]?.decodeToString() ?: "1.0"
                val certFingerprint = attributes["cert"]?.decodeToString()

                val device = DeviceInfo(
                    id = deviceId,
                    name = deviceName,
                    ipAddress = hostAddress,
                    port = port,
                    os = deviceOs,
                    version = deviceVersion,
                    certFingerprint = certFingerprint,
                    source = DiscoverySource.MDNS,
                )

                Log.i(TAG, "✅ Resolved: $deviceName @ $hostAddress:$port (id=$deviceId)")

                serviceToIdMap[resolvedInfo.serviceName] = deviceId
                discoveredDevicesMap[deviceId] = device
                _devices.value = discoveredDevicesMap.values.toList()

                // BUG-M5 FIX: Continue processing the queue after success
                isResolving = false
                processResolveQueue(manager)
            }
        })
    }

    /**
     * Stops mDNS discovery and releases the NsdManager listener.
     * Also releases the MulticastLock immediately to save power.
     */
    fun stopDiscovery() {
        // Release MulticastLock FIRST to save power immediately
        multicastLock?.let {
            try {
                if (it.isHeld) {
                    it.release()
                    Log.v(TAG, "MulticastLock RELEASED")
                }
            } catch (e: Exception) {
                Log.w(TAG, "MulticastLock release error: ${e.message}")
            }
        }
        multicastLock = null

        try {
            discoveryListener?.let { listener ->
                nsdManager?.stopServiceDiscovery(listener)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Discovery stop error: ${e.message}")
        }
        
        discoveryListener = null
        nsdManager = null
        resolveQueue.clear()
        isSearching = false
        isResolving = false
        Log.i(TAG, "mDNS discovery fully stopped and cleaned up")
    }
}
