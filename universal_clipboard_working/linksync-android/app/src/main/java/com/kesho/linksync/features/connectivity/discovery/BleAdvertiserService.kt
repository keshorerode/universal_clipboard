package com.kesho.linksync.features.connectivity.discovery

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent.getActivity
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import com.kesho.linksync.core.security.IdentityManager

/**
 * BLE Advertiser for making the Android device discoverable by LinkSync on Windows.
 *
 * This implements the counterpart to Windows' BLE scanner. It broadcasts
 * the LinkSync Service UUID and includes the Device ID in the manufacturer data.
 */
class BleAdvertiserService(private val context: Context, private val identityManager: IdentityManager) {

    companion object {
        private const val TAG = "BleAdvertiser"
        private const val MANUFACTURER_ID = 0x1234 // Example ID, same as Windows side if defined
    }

    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertiseCallback: AdvertiseCallback? = null

    @SuppressLint("MissingPermission")
    fun startAdvertising() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED) {
                Log.e(TAG, "BLUETOOTH_ADVERTISE permission not granted")
                return
            }
        }

        stopAdvertising()

        val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = bluetoothManager?.adapter
        
        if (adapter == null || !adapter.isEnabled) {
            Log.e(TAG, "Bluetooth not available/enabled")
            return
        }

        advertiser = adapter.bluetoothLeAdvertiser
        if (advertiser == null) {
            Log.e(TAG, "BLE Advertising not supported on this device")
            return
        }

        // Optimized for battery: Mode LOW_POWER or BALANCED with timeout
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setConnectable(true)
            .setTimeout(60000) // 60s timeout for discovery bursts
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_LOW)
            .build()

        // Character-safe UTF-8 truncation: take up to 8 bytes without splitting chars
        val fullId = identityManager.getDeviceId()
        var byteCount = 0
        var charCount = 0
        while (charCount < fullId.length) {
            val codePoint = fullId.codePointAt(charCount)
            val charByteSize = String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8).size
            if (byteCount + charByteSize > 8) break
            byteCount += charByteSize
            charCount += Character.charCount(codePoint)
        }
        val deviceIdBytes = fullId.substring(0, charCount).toByteArray(Charsets.UTF_8)
        
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(BleDiscoveryService.LINKSYNC_SERVICE_UUID))
            .addManufacturerData(MANUFACTURER_ID, deviceIdBytes)
            // .setIncludeDeviceName(true) // Removed to save bytes in 31-byte limit
            .build()

        advertiseCallback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                Log.i(TAG, "BLE Advertising started successfully")
            }

            override fun onStartFailure(errorCode: Int) {
                Log.e(TAG, "BLE Advertising failed with error: $errorCode")
            }
        }

        advertiser?.startAdvertising(settings, data, advertiseCallback)
    }

    @SuppressLint("MissingPermission")
    fun stopAdvertising() {
        advertiseCallback?.let {
            advertiser?.stopAdvertising(it)
        }
        advertiseCallback = null
        Log.i(TAG, "BLE Advertising stopped")
    }
}
