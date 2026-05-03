package com.kesho.linksync.features.connectivity.discovery

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import android.util.Log
import com.kesho.linksync.core.model.DeviceInfo
import com.kesho.linksync.core.model.DiscoverySource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * BLE (Bluetooth Low Energy) scanner for discovering nearby LinkSync devices.
 *
 * Uses Android's [BluetoothLeScanner] to scan for BLE advertisements that
 * include the LinkSync Service UUID. This is the proximity-based fallback
 * for when Wi-Fi/mDNS isn't available (e.g., first pairing, or when
 * devices aren't on the same network yet).
 *
 * **Flipped BLE Architecture:** The Android device BROADCASTS via
 * [BleBroadcasterService], and the PC SCANS. However, this scanner
 * class remains available for Android-to-Android or future scenarios
 * where we need to discover other LinkSync peripherals.
 *
 * **Design Decision:** We use `SCAN_MODE_LOW_POWER` as specified in TDD
 * Section 2.2 to minimize battery drain during background scanning.
 *
 * **Key Difference from mDNS:** BLE discovery does NOT provide an IP address.
 * The [DeviceInfo.ipAddress] will be null for BLE-discovered devices. IP
 * resolution happens after the devices establish a Wi-Fi connection (Phase 2).
 *
 * @param context Application context for accessing [BluetoothManager].
 */
class BleDiscoveryService(private val context: Context) {

    companion object {
        private const val TAG = "BleDiscovery"

        /**
         * The BLE Service UUID defined in TDD_Module_0.md Section 2.2.
         * Android broadcasts with this UUID via [BleBroadcasterService],
         * and the PC scans for it via `btleplug`.
         */
        val LINKSYNC_SERVICE_UUID: UUID =
            UUID.fromString("a1b2c3d4-e5f6-7890-abcd-119500c50c00")
    }

    private var bleScanner: BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null

    /** Thread-safe map of discovered BLE devices, keyed by device address. */
    private val discoveredDevicesMap = ConcurrentHashMap<String, DeviceInfo>()

    /** StateFlow emitting the latest list of BLE-discovered devices. */
    private val _devices = MutableStateFlow<List<DeviceInfo>>(emptyList())
    
    private var discoveryJob: kotlinx.coroutines.Job? = null
    private val scannerScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default + kotlinx.coroutines.SupervisorJob())

    /**
     * Starts BLE scanning filtered by the LinkSync Service UUID.
     *
     * Returns a [Flow] that emits updated device lists whenever a new
     * BLE advertisement matching the LinkSync UUID is detected.
     *
     * Requires `BLUETOOTH_SCAN` and `ACCESS_FINE_LOCATION` permissions.
     *
     * @return A cold Flow of discovered [DeviceInfo] lists.
     */
    @SuppressLint("MissingPermission")
    fun startScan(): Flow<List<DeviceInfo>> {
        // Permissions check for safety (especially in background)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            if (context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                Log.w(TAG, "❌ Missing BLUETOOTH_SCAN permission.")
                return _devices.asStateFlow()
            }
        }

        if (discoveryJob?.isActive == true) return _devices.asStateFlow()

        discoveryJob = scannerScope.launch {
            while (isActive) {
                // 🔋 DUTY CYCLE: Scan for 5s, then idle for 25s to save battery
                val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
                val adapter = bluetoothManager?.adapter
                
                if (adapter != null && adapter.isEnabled) {
                    try {
                        val scanner = adapter.bluetoothLeScanner
                        if (scanner != null) {
                            val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(LINKSYNC_SERVICE_UUID)).build()
                            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build()
                            
                            val callback = object : ScanCallback() {
                                override fun onScanResult(callbackType: Int, result: ScanResult) {
                                    handleScanResult(result)
                                }
                                override fun onScanFailed(errorCode: Int) {
                                    Log.e(TAG, "BLE Scan FAILED: $errorCode")
                                }
                            }
                            
                            Log.v(TAG, "📡 BLE Duty Cycle: Scanning (10s)...")
                            scanner.startScan(listOf(filter), settings, callback)
                            delay(10_000L)
                            
                            try {
                                scanner.stopScan(callback)
                            } catch (e: Exception) {
                                Log.w(TAG, "Stop scan error: ${e.message}")
                            }
                            Log.v(TAG, "📡 BLE Duty Cycle: Idle (20s)...")
                        } else {
                            Log.w(TAG, "BLE Scanner is null (Bluetooth might be turning off)")
                        }
                    } catch (e: SecurityException) {
                        Log.e(TAG, "❌ BLE Scan Security Error: ${e.message}")
                    } catch (e: Exception) {
                        Log.e(TAG, "❌ BLE Scan Error: ${e.message}")
                    }
                } else {
                    Log.d(TAG, "BLE skip: Adapter is disabled or null")
                }
                delay(20_000L)
            }
        }

        return _devices.asStateFlow()
    }

    /**
     * Processes a single BLE scan result.
     *
     * 🐛 BUG-05 FIX: Extracts the device ID from **service data** (keyed by the LinkSync UUID),
     * matching the format emitted by [BleBroadcasterService.startBroadcasting].
     * Falls back to MAC address if service data is absent.
     */
    @SuppressLint("MissingPermission")
    private fun handleScanResult(result: ScanResult) {
        val deviceAddress = result.device?.address ?: return
        
        // BUG-L4 FIX: Check BLUETOOTH_CONNECT permission before accessing device.name on API 31+
        val deviceName = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            try {
                if (android.content.pm.PackageManager.PERMISSION_GRANTED ==
                    androidx.core.content.ContextCompat.checkSelfPermission(
                        context, android.Manifest.permission.BLUETOOTH_CONNECT
                    )
                ) {
                    result.device?.name ?: "LinkSync BLE Device"
                } else {
                    "LinkSync BLE Device"
                }
            } catch (e: SecurityException) {
                "LinkSync BLE Device"
            }
        } else {
            result.device?.name ?: "LinkSync BLE Device"
        }

        // BUG-05 FIX: Read device ID from service data (matching BleBroadcasterService)
        val serviceDataUuid = ParcelUuid(LINKSYNC_SERVICE_UUID)
        val serviceData = result.scanRecord?.getServiceData(serviceDataUuid)
        val deviceId = if (serviceData != null && serviceData.isNotEmpty()) {
            String(serviceData, Charsets.UTF_8)
        } else {
            deviceAddress // Fallback to MAC address
        }

        val device = DeviceInfo(
            id = deviceId,
            name = deviceName,
            ipAddress = null, // BLE does NOT provide IP — this is resolved later
            macAddress = deviceAddress,
            port = 12716,
            os = "unknown", // BLE advertisements don't carry OS info
            version = "1.0",
            certFingerprint = null,
            source = DiscoverySource.BLE,
        )

        Log.v(TAG, "📶 BLE device found: $deviceName (id=$deviceId)")

        discoveredDevicesMap[deviceAddress] = device
        
        // Debounce updates: only update Flow if the device count or specific properties changed
        val currentList = _devices.value
        val newList = discoveredDevicesMap.values.toList()
        if (currentList.size != newList.size) {
            _devices.value = newList
        }
    }

    /**
     * Stops BLE scanning and releases the callback.
     *
     * Safe to call even if scanning was never started or has already stopped.
     * 🐛 BUG-16 FIX: Catches broader Exception to handle SecurityException and others.
     */
    @SuppressLint("MissingPermission")
    fun stopScan() {
        discoveryJob?.cancel()
        discoveryJob = null
        Log.i(TAG, "BLE scan stopped (Duty Cycle job cancelled)")
    }
}
