package com.kesho.linksync.features.connectivity.discovery

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.ParcelUuid
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.charset.StandardCharsets

/**
 * BLE (Bluetooth Low Energy) broadcaster for advertising the Android device to nearby PCs.
 *
 * This implements the "Flipped BLE Architecture". Because many Windows PCs lack
 * Peripheral Role support, the Android phone acts as the Broadcaster (Peripheral),
 * and the Windows PC acts as the Scanner (Central).
 */
class BleBroadcasterService(private val context: Context) {

    companion object {
        private const val TAG = "BleBroadcaster"
    }

    private var bleAdvertiser: BluetoothLeAdvertiser? = null
    private var advertiseCallback: AdvertiseCallback? = null

    private val _isBroadcasting = MutableStateFlow(false)
    val isBroadcasting: StateFlow<Boolean> = _isBroadcasting.asStateFlow()

    /**
     * Starts BLE advertising with the LinkSync Service UUID.
     *
     * The [deviceId] prefix is embedded in **Service Data** keyed by the LinkSync UUID,
     * so the PC scanner can extract it without requiring a registered manufacturer ID.
     *
     * @param deviceId The unique ID of this Android device.
     */
    @SuppressLint("MissingPermission")
    fun startBroadcasting(deviceId: String) {
        if (_isBroadcasting.value) return

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            if (androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_ADVERTISE) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                Log.w(TAG, "❌ Missing BLUETOOTH_ADVERTISE permission. Cannot start broadcaster.")
                return
            }
        }

        val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = bluetoothManager?.adapter

        if (adapter == null) {
            Log.e(TAG, "❌ Bluetooth hardware NOT AVAILABLE")
            return
        }

        if (!adapter.isEnabled) {
            Log.w(TAG, "⚠️ Bluetooth is DISABLED. Enable it to start BLE broadcasting.")
            return
        }

        if (!adapter.isMultipleAdvertisementSupported) {
            Log.e(TAG, "❌ BLE Advertising is NOT SUPPORTED on this device hardware")
            return
        }

        bleAdvertiser = adapter.bluetoothLeAdvertiser
        if (bleAdvertiser == null) {
            Log.e(TAG, "BluetoothLeAdvertiser not available")
            return
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(false) // We only broadcast discovery info; actual connection is over Wi-Fi
            .build()

        val parcelUuid = ParcelUuid(BleDiscoveryService.LINKSYNC_SERVICE_UUID)

        // BLE advertisements have a strict 31-byte limit per packet.
        // A 128-bit UUID takes ~18 bytes with AD type overhead.
        // We put the UUID in the main ad, and the device ID in the scan response.
        // Truncate by UTF-8 bytes (not characters) to stay within BLE budget.
        val maxIdBytes = 8
        val idBytes = run {
            val buffer = mutableListOf<Byte>()
            for (char in deviceId) {
                val charBytes = char.toString().toByteArray(StandardCharsets.UTF_8)
                if (buffer.size + charBytes.size > maxIdBytes) break
                buffer.addAll(charBytes.toList())
            }
            buffer.toByteArray()
        }

        // Main advertisement: just the service UUID for filtering
        val advertiseData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(parcelUuid)
            .build()

        // Scan response: carries the device ID as service data
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceData(parcelUuid, idBytes)
            .build()

        advertiseCallback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                Log.i(TAG, "BLE Broadcaster started successfully with UUID: ${BleDiscoveryService.LINKSYNC_SERVICE_UUID}")
                _isBroadcasting.value = true
            }

            override fun onStartFailure(errorCode: Int) {
                Log.e(TAG, "BLE Broadcaster failed to start. Error code: $errorCode")
                _isBroadcasting.value = false
                advertiseCallback = null
            }
        }

        try {
            bleAdvertiser?.startAdvertising(settings, advertiseData, scanResponse, advertiseCallback)
        } catch (e: SecurityException) {
            Log.e(TAG, "❌ BLE Advertising Security Error: ${e.message}")
            _isBroadcasting.value = false
            advertiseCallback = null
        } catch (e: Exception) {
            Log.e(TAG, "❌ BLE Advertising start failed: ${e.message}")
            _isBroadcasting.value = false
            advertiseCallback = null
        }
    }

    /**
     * Stops BLE advertising. Attempts to stop whenever the advertiser and callback
     * are non-null, regardless of whether onStartSuccess has fired yet.
     */
    @SuppressLint("MissingPermission")
    fun stopBroadcasting() {
        val callback = advertiseCallback ?: return
        val advertiser = bleAdvertiser ?: return

        try {
            advertiser.stopAdvertising(callback)
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping BLE broadcaster: ${e.message}")
        } finally {
            advertiseCallback = null
            _isBroadcasting.value = false
            Log.i(TAG, "BLE Broadcaster stopped")
        }
    }
}
